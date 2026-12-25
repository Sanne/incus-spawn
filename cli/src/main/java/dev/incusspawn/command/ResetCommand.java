package dev.incusspawn.command;

import dev.incusspawn.Platform;
import dev.incusspawn.RuntimeServices;
import dev.incusspawn.Environment;
import dev.incusspawn.lifecycle.ProxyOnlyAcl;
import dev.incusspawn.proxy.ProxyConfig;
import dev.incusspawn.proxy.ProxyService;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.Report;
import dev.incusspawn.vm.VmManager;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Option;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;

import static dev.incusspawn.util.TerminalText.each;
import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;
import static dev.incusspawn.util.TerminalText.literal;
import static dev.incusspawn.util.TerminalText.number;

@CommandDefinition(
        name = "reset",
        description = "Remove what isx set up: every instance and template, the VM on macOS, the proxy service and its routing rules, caches and configuration; Git checkouts and search paths stay",
        generateHelp = true
)
public class ResetCommand extends BaseCommand {

    @Option(name = "skip-confirmation", hasValue = false,
            description = "Skip the confirmation prompt")
    boolean skipConfirmation;

    @Option(name = "no-backup", hasValue = false,
            description = "Do not write a backup of the deleted configuration to the current directory")
    boolean noBackup;

    @Override
    protected CommandResult doExecute() throws Exception {
        var incus = RuntimeServices.incus();

        // --- Survey what exists ---

        // Incus may be unreachable (e.g. macOS VM is stopped), so tolerate failures
        // in the Incus-dependent survey and still proceed with host-side cleanup.
        List<String> clones = List.of();
        List<String> builtTemplates = List.of();
        boolean hasPoolArtifacts = false;
        boolean incusReachable = true;
        try {
            clones = DestroyCommand.listClones(incus);
            builtTemplates = DestroyCommand.listBuiltTemplates(incus);
            var poolScan = CleanCommand.scanPool(incus);
            hasPoolArtifacts = poolScan != null &&
                    (!poolScan.failedBuilds().isEmpty() || !poolScan.unusedImages().isEmpty()
                            || !poolScan.baseImages().isEmpty() || poolScan.dnfCacheExists());
        } catch (Exception e) {
            incusReachable = false;
            BuildOutput.warn(format("Could not reach Incus: %s", lines(e.getMessage())),
                    "The reset leaves what Incus holds in place: instances, templates and the storage pool.");
        }

        boolean proxyInstalled = ProxyService.isInstalled();

        boolean vmRunning = Platform.isMacOS() && VmManager.runningOrAdopted();
        boolean vmDisksExist = Platform.isMacOS() && (
                Files.exists(Environment.vmDiskImage()) || Files.exists(Environment.vmDataImage()));

        var hostDirs = List.of(
                Environment.cacheDir(),
                Environment.vmStateDir(),
                Environment.dataDir(),
                Environment.configDir());
        // What a person wrote in them stays, and the rest of the config directory is archived first (#2666)
        var kept = KeptPaths.in(hostDirs);
        var keep = new ArrayList<>(KeptPaths.paths(kept));
        keep.addAll(CacheUse.lockFiles(hostDirs));
        var hostDirInfos = CleanCommand.collectInfo(hostDirs, keep);
        // Planned before the plan is shown, so a directory that cannot take it stops the reset unasked
        var archive = noBackup || hostDirInfos.isEmpty() ? null : ConfigBackup.plan(hostDirs, keep);

        boolean hasAnything = !incusReachable || !clones.isEmpty() || !builtTemplates.isEmpty()
                || hasPoolArtifacts || proxyInstalled || vmRunning || vmDisksExist
                || !hostDirInfos.isEmpty();

        if (!hasAnything) {
            BuildOutput.step("Nothing to reset — no incus-spawn data found.");
            return CommandResult.SUCCESS;
        }

        // Before the plan: the reset would destroy the templates being built as well as their cache
        CacheUse.refuseWhileInUse(hostDirs);

        // --- Show the plan ---

        // On macOS whatever Incus holds, the overrides included, lives in the VM's state, on its
        // data disk if anywhere, which the reset deletes
        var overridesLiveInTheVm = Platform.isMacOS();

        try (var plan = BuildOutput.header("Reset plan")) {
            if (!incusReachable && overridesLiveInTheVm) {
                BuildOutput.step("(Incus daemon unreachable — its containers, templates, pool and bridge DNS overrides"
                        + " go with the VM's data disk, which the reset deletes)");
            } else if (!incusReachable) {
                BuildOutput.step("(Incus daemon unreachable — containers, templates, and pool will be skipped;"
                        + " its bridge DNS overrides cannot be cleared, so the reset fails for them)");
            }

            groupOfSteps("Destroy " + clones.size() + " instance(s)", clones);
            groupOfSteps("Destroy " + builtTemplates.size() + " built template(s)", builtTemplates);

            if (hasPoolArtifacts) {
                BuildOutput.step("Clean storage pool artifacts (failed builds, unused and cached base images, DNF cache)");
            }

            if (proxyInstalled) {
                BuildOutput.step("Uninstall proxy service, DNS overrides, and redirect rules");
            } else {
                BuildOutput.step("Clear any remaining DNS overrides and redirect rules");
            }

            if (vmRunning) {
                BuildOutput.step("Stop the running VM appliance");
            }
            if (vmDisksExist) {
                long diskSize = 0;
                try {
                    if (Files.exists(Environment.vmDiskImage()))
                        diskSize += Files.size(Environment.vmDiskImage());
                    if (Files.exists(Environment.vmDataImage()))
                        diskSize += Files.size(Environment.vmDataImage());
                } catch (Exception ignored) {}
                BuildOutput.step(format("DELETE VM disk images (%s) — the VM will need to be recreated from scratch",
                        line(CleanCommand.formatSize(diskSize))));
            }

            var hostData = Report.fields().rightValue();
            hostDirInfos.forEach(info -> hostData.entry(info.path().toString(), CleanCommand.formatSize(info.size())));
            groupOfSteps("Remove host data", hostData.lines());
            CleanCommand.sayKept(kept);
            KeptPaths.warnIfSearchPathsUnknown(hostDirs);
            if (archive != null) archive.announce();
        }

        try (var reset = BuildOutput.section("This returns incus-spawn to a freshly-installed state. Run 'isx init' afterwards to set up again.")) {
            if (!confirmDestructive("This will destroy all containers, built templates, VM disk images and configuration listed above. Proceed?",
                    skipConfirmation, "--skip-confirmation")) {
                return CommandResult.SUCCESS;
            }

            // --- Execute ---

            // A build may have started while the question stood
            CacheUse.refuseWhileInUse(hostDirs);

            // Before anything is destroyed: a backup that could not be written whole stops the reset here
            if (archive != null) archive.write();

            boolean failed = false;

            // 1. Instances first (they depend on templates)
            if (!clones.isEmpty()) {
                try (var ignored = BuildOutput.header("Destroying instances")) {
                    var dr = DestroyCommand.destroyNames(incus, clones);
                    if (dr.failed() > 0 || dr.skipped() > 0) failed = true;
                }
            }

            // 2. Templates (reverse order, derived first)
            if (!builtTemplates.isEmpty()) {
                try (var ignored = BuildOutput.header("Destroying templates")) {
                    var dr = DestroyCommand.destroyNames(incus, builtTemplates);
                    if (dr.failed() > 0 || dr.skipped() > 0) failed = true;
                }
            }

            // 3. Pool artifacts
            if (hasPoolArtifacts) {
                try (var ignored = BuildOutput.header("Cleaning storage pool")) {
                    var result = CleanCommand.cleanPool(incus);
                    if (result != null) {
                        if (result.failedBuildsDeleted() > 0)
                            BuildOutput.step(format("Removed %s failed build(s)", number(result.failedBuildsDeleted())));
                        if (result.unusedImagesDeleted() > 0)
                            BuildOutput.step(format("Removed %s unused image(s)", number(result.unusedImagesDeleted())));
                        if (result.baseImagesDeleted() > 0)
                            BuildOutput.step(format("Removed %s cached base image(s)", number(result.baseImagesDeleted())));
                        if (result.dnfCacheDeleted())
                            BuildOutput.step("Removed DNF cache volume");
                        if (!result.warnings().isEmpty()) {
                            BuildOutput.warn(literal("Some of what isx left in the storage pool is still there:"), each(result.warnings().toArray(String[]::new)));
                            failed = true;
                        }
                    }
                }
            }

            // 4. Proxy service, DNS overrides, and redirect rules
            try (var ignored = BuildOutput.header(proxyInstalled
                    ? "Uninstalling proxy service"
                    : "Clearing DNS overrides and redirect rules")) {
                if (proxyInstalled) {
                    try {
                        if (!ProxyService.uninstallService()) failed = true;
                    } catch (Exception e) {
                        BuildOutput.warn(format("Could not remove the proxy service: %s", lines(e.getMessage())));
                        failed = true;
                    }
                }
                // Whatever became of the service: `isx proxy uninstall` keeps them for one that stays,
                // but reset goes on to delete the CA and config it runs on, and nothing later would
                // remove them.
                if (!clearProxyRouting(incusReachable, overridesLiveInTheVm,
                        () -> ProxyConfig.clearBridgeDns(incus), ProxyConfig::clearRedirectRules)) {
                    failed = true;
                }
                // The proxy-only ACL (#1137); Incus keeps it while an instance that was not reset uses it
                if (incusReachable && !incus.deleteNetworkAcl(ProxyOnlyAcl.NAME)) {
                    BuildOutput.note("Network ACL " + ProxyOnlyAcl.NAME + " could not be removed;"
                            + " Incus keeps it while a proxy-only instance that was not reset uses it.");
                }
            }

            // 5. Stop the VM (must happen before host dir deletion removes disk images)
            // VmManager.stop() swallows VmException internally, so check isRunning() afterward
            boolean vmStillRunning = false;
            if (vmRunning) {
                try (var ignored = BuildOutput.header("Stopping VM appliance")) {
                    VmManager.stopToDelete();
                    if (VmManager.isRunning()) {
                        BuildOutput.warn("The VM is still running after isx asked it to stop.");
                        vmStillRunning = true;
                        failed = true;
                    }
                }
            }

            // 6. Host directories (skip vmStateDir if the VM is still running)
            if (!hostDirInfos.isEmpty()) {
                try (var ignored = BuildOutput.header("Removing host data")) {
                    // Read now, after the destroys: an instance that survived them still runs on its zmx directory (#2926)
                    var zmxKept = CleanCommand.zmxInUse(hostDirs, Platform.isMacOS() ? null : incus);
                    CleanCommand.sayKept(zmxKept);
                    // What still runs, or an Incus that could not say, leaves host data behind
                    if (!zmxKept.isEmpty()) failed = true;
                    var keepNow = new ArrayList<>(keep);
                    keepNow.addAll(KeptPaths.paths(zmxKept));
                    for (var info : hostDirInfos) {
                        if (vmStillRunning && info.path().equals(Environment.vmStateDir())) {
                            BuildOutput.warn(format("Kept %s: the VM is still running, so its disks cannot be deleted safely.", line(info.path())));
                            continue;
                        }
                        BuildOutput.stepStart(format("Deleting %s", line(info.path())));
                        try {
                            HostFile.delete(info.path()).insideOwnDirectory().treeGivingOwnerWrite(keepNow);
                            BuildOutput.stepDone();
                        } catch (Exception e) {
                            BuildOutput.stepFail(lines(e.getMessage()));
                            failed = true;
                        }
                    }
                }
            }

            // Their disk deleted, the overrides an unreachable Incus could not clear are gone too
            // A VM that would not stop already failed the reset, its state skipped with it
            if (!incusReachable && overridesLiveInTheVm && !vmStillRunning && overridesStayOn(Environment.vmDataImage())) {
                failed = true;
            }

            if (failed) {
                BuildOutput.error("Reset did not remove everything.",
                        "The warnings above say what is left.");
            } else {
                reset.success("Reset complete: isx is back to how it was when installed");
                BuildOutput.note("Run 'isx init' to set up again.");
            }

            return failed ? CommandResult.valueOf(1) : CommandResult.SUCCESS;
        }
    }

    /**
     * Clears what routes instances to the proxy: the bridge DNS overrides and the 443 redirect,
     * each tried whatever became of the other; false when either stays. An Incus that is not
     * reachable cannot clear its overrides, so they may stay, and the reset fails for it as
     * {@code isx proxy uninstall} does, saying so, rather than skipping them unseen; unless
     * {@code overridesLiveInTheVm}: on macOS they can only be on the VM's data disk, which the
     * reset deletes, so they count as cleared here and the caller asks {@link #overridesStayOn}
     * once the disk should be gone.
     */
    static boolean clearProxyRouting(boolean incusReachable, boolean overridesLiveInTheVm,
                                     BooleanSupplier bridgeDns, BooleanSupplier redirectRules) {
        var dnsCleared = incusReachable ? bridgeDns.getAsBoolean() : overridesLiveInTheVm;
        if (!incusReachable && !overridesLiveInTheVm) {
            BuildOutput.warn("Could not clear the bridge DNS overrides: Incus is not reachable.", OVERRIDES_STAY);
        }
        return redirectRules.getAsBoolean() && dnsCleared;
    }

    /**
     * Whether the VM's data disk, which holds the bridge DNS overrides an unreachable Incus could
     * not clear, is still there after the reset deleted the VM's state; says so when it is.
     */
    static boolean overridesStayOn(Path dataDisk) {
        if (!Files.exists(dataDisk)) return false;
        BuildOutput.warn(format("Could not clear the bridge DNS overrides: Incus is not reachable, and the VM's data disk"
                + " that holds them was not deleted (%s).", line(dataDisk)), OVERRIDES_STAY);
        return true;
    }

    private static final String OVERRIDES_STAY = "They stay until a reset or 'isx proxy uninstall' runs with Incus up.";
}
