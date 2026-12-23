package dev.incusspawn.command;

import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.Environment;
import dev.incusspawn.Platform;
import dev.incusspawn.RuntimeServices;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusDiagnostics;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.lifecycle.InstanceDestroyer;
import dev.incusspawn.lifecycle.InstanceLifecycle;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.vm.VmManager;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Argument;
import org.aesh.command.option.Option;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;
import static dev.incusspawn.util.TerminalText.literal;

// Registered only on macOS (see IncusSpawn): the appliance VM hosts the Incus daemon there,
// whereas on Linux Incus runs natively and there is no VM to manage — so `isx vm` does not
// exist on Linux at all.
@CommandDefinition(
        name = "vm",
        description = "Manage the VM that runs Incus on macOS",
        generateHelp = true,
        groupCommands = {
                VmCommand.Start.class,
                VmCommand.Stop.class,
                VmCommand.Restart.class,
                VmCommand.Status.class,
                VmCommand.Resize.class,
                VmCommand.Reset.class,
                VmCommand.Console.class,
                VmCommand.CheckVersion.class
        }
)
public class VmCommand extends BaseCommand {

    @Override
    protected CommandResult doExecute() throws Exception {
        BuildOutput.results().println(commandInvocation.getHelpInfo());
        return CommandResult.SUCCESS;
    }

    @CommandDefinition(
            name = "start",
            description = "Start the VM, creating its disk image on the first run",
            generateHelp = true
    )
    public static class Start extends BaseCommand {
        @Override
        protected CommandResult doExecute() throws Exception {
            if (!Platform.isMacOS()) return CommandResult.FAILURE;
            try (var ignored = BuildOutput.header("Starting VM")) {
                return VmManager.start() ? CommandResult.SUCCESS : CommandResult.valueOf(1);
            }
        }
    }

    @CommandDefinition(
            name = "stop",
            description = "Stop the VM, shutting its guest down cleanly",
            generateHelp = true
    )
    public static class Stop extends BaseCommand {
        /** {@code --require-clean}'s exit status: stopped, but with signals, not shut down. */
        static final int EXIT_SIGNALLED = 4;

        @Option(name = "require-clean", hasValue = false,
                description = "Also exit " + EXIT_SIGNALLED + " if the guest did not shut down and the VM was stopped with signals (a stop that fails exits 1 without it too)")
        boolean requireClean;

        @Override
        protected CommandResult doExecute() throws Exception {
            if (!Platform.isMacOS()) return CommandResult.FAILURE;
            try (var ignored = BuildOutput.header("Stopping VM")) {
                return CommandResult.valueOf(exitCode(VmManager.stop(), requireClean));
            }
        }

        /** A failed stop exits 1 always; a signalled one exits {@value #EXIT_SIGNALLED} only with --require-clean. */
        static int exitCode(VmManager.StopResult result, boolean requireClean) {
            return switch (result) {
                case FAILED -> 1;
                case SIGNALLED -> requireClean ? EXIT_SIGNALLED : 0;
                case NOT_RUNNING, SHUT_DOWN -> 0;
            };
        }
    }

    @CommandDefinition(
            name = "restart",
            description = "Stop and restart the VM, or start it if it is not running: running instances stop, every instance is kept, and a pending appliance or isx-vm launcher update is applied",
            generateHelp = true
    )
    public static class Restart extends BaseCommand {
        @Option(name = "yes", shortName = 'y', hasValue = false,
                description = "Skip the confirmation prompt")
        boolean yes;

        @Override
        protected CommandResult doExecute() throws Exception {
            if (!Platform.isMacOS()) return CommandResult.FAILURE;
            // As systemctl restart: a VM that is not running is started, so the command always
            // ends with the VM up. A VM whose pid file was lost counts as running, and is
            // restarted (#2031).
            if (!VmManager.runningOrAdopted()) {
                try (var ignored = BuildOutput.header("Starting VM")) {
                    BuildOutput.note("The VM was not running, so restart starts it.");
                    return VmManager.start() ? CommandResult.SUCCESS : CommandResult.valueOf(1);
                }
            }
            for (var reason : VmManager.restartReasons()) {
                switch (reason) {
                    case VmManager.ApplianceSkew skew -> BuildOutput.step(
                            format("Appliance update pending (%s → %s).", line(skew.running()), line(skew.installed())));
                    case VmManager.LauncherSkew ignored ->
                            BuildOutput.step("Launcher update pending (the VM runs another isx-vm than the one installed).");
                }
            }
            BuildOutput.step("Running instances will be stopped.");
            if (!confirm("Restart the VM?", yes)) {
                return CommandResult.SUCCESS;
            }
            try (var ignored = BuildOutput.header("Restarting VM")) {
                return VmManager.restart() ? CommandResult.SUCCESS : CommandResult.valueOf(1);
            }
        }
    }

    @CommandDefinition(
            name = "status",
            description = "Show VM status and system diagnostics",
            generateHelp = true
    )
    public static class Status extends BaseCommand {

        // Output for scripts (#1036): see OutputFormat for what plain and json promise.
        @Option(name = "format", completer = Completers.Format.class, description = "Output format: table (default), plain or json")
        String format;

        @Override
        protected CommandResult doExecute() throws Exception {
            if (!Platform.isMacOS()) return CommandResult.FAILURE;
            var outputFormat = OutputFormat.parse(format);
            if (outputFormat != OutputFormat.TABLE) {
                var state = VmManager.state();
                var connError = RuntimeServices.incus().checkConnectivity();
                outputFormat.printOne(BuildOutput.results(), record(state, connError));
                return CommandResult.valueOf(exitCode(connError));
            }
            return CommandResult.valueOf(report(VmManager.status(), RuntimeServices.incus(), BuildOutput.bound()));
        }

        /**
         * Report the VM's status and Incus's diagnostics as results, the diagnostics as guest text;
         * 1, with the reason an error, when Incus is unreachable.
         */
        static int report(String vmStatus, IncusClient incus, Output output) {
            var out = output.results();
            out.println(vmStatus);
            var connError = incus.checkConnectivity();
            if (connError != null) {
                output.error(format("Incus not reachable: %s", lines(connError)));
                return exitCode(connError);
            }
            var pool = incus.findCowPool();
            out.println();
            // The kernel log and uptime are what a running instance's root printed (#3159)
            out.println(SecretRedactor.scrubGuest(new IncusDiagnostics(incus).getSystemDiagnostics(pool)).text());
            out.println("(full VM log at " + Environment.vmLogFile() + ")");
            return exitCode(connError);
        }

        /** The exit code of every format: 1 when Incus did not answer ({@code incusError} says why), else 0. */
        static int exitCode(String incusError) {
            return incusError == null ? 0 : 1;
        }

        /**
         * The fields of {@code isx vm status --format=plain|json}, in order: add to the end, never
         * rename. What the VM does not report is {@code null}; {@code appliance_pending} is the
         * installed appliance a restart would apply, {@code null} when it is the one running;
         * {@code incus_error} says why Incus did not answer, which also makes the command exit 1;
         * {@code vsock_connections_high} is the table's warning that the in-VM forwarder may be
         * leaking streams ({@code isx vm restart} clears them). {@code rest_api} is always
         * {@code null} since the launcher replaced vfkit (#2031); {@code launcher} names the program
         * running the VM ({@code isx-vm}) and
         * {@code control_socket} the launcher's control socket. {@code launcher_pending} is the
         * real path of the installed {@code isx-vm} a restart would start in place of the running
         * one, {@code null} when it is the one running or that is not known. {@code memory_mib}
         * is the memory the running VM has, and {@code memory_configured_mib} what its next start
         * gives it.
         */
        static Map<String, Object> record(VmManager.State state, String incusError) {
            var record = new LinkedHashMap<String, Object>();
            record.put("running", state.running());
            record.put("pid", state.pid() < 0 ? null : state.pid());
            record.put("rest_api", null);
            record.put("log", state.log());
            record.put("appliance", state.appliance());
            record.put("appliance_pending", state.applianceInstalled());
            record.put("vsock_connections", state.vsockConnections() < 0 ? null : state.vsockConnections());
            record.put("incus_reachable", incusError == null);
            record.put("incus_error", incusError);
            record.put("vsock_connections_high", state.vsockConnections() < 0 ? null
                    : state.vsockConnections() > VmManager.VSOCK_CONN_WARN_THRESHOLD);
            record.put("launcher", state.launcher());
            record.put("control_socket", state.controlSocket());
            record.put("launcher_pending", state.launcherInstalled());
            record.put("memory_mib", state.memoryMiB() < 0 ? null : state.memoryMiB());
            record.put("memory_configured_mib", state.configuredMemoryMiB());
            return record;
        }
    }

    @CommandDefinition(
            name = "resize",
            description = "Grow the VM data disk that backs the storage pool",
            generateHelp = true
    )
    public static class Resize extends BaseCommand {

        @Argument(description = "The new size, such as 100G, larger than the current one",
                required = true)
        String size;

        @Option(name = "yes", shortName = 'y', hasValue = false,
                description = "Skip the confirmation prompt")
        boolean yes;

        @Override
        protected CommandResult doExecute() throws Exception {
            if (!Platform.isMacOS()) return CommandResult.FAILURE;
            // Validate the requested size and read the current disk size before touching anything.
            long target = VmManager.parseDiskSize(size);
            long current = VmManager.dataDiskSizeBytes();
            if (current < 0) {
                BuildOutput.error("No data disk found. Run 'isx vm start' once to create it before resizing.");
                return CommandResult.valueOf(1);
            }
            if (target <= current) {
                BuildOutput.error(format("New size (%s) must be larger than the current size (%s). Shrinking is not supported.",
                        line(VmManager.humanSize(target)), line(VmManager.humanSize(current))));
                return CommandResult.valueOf(1);
            }

            // Advisory: the image is sparse, but the host must still be able to hold the extra
            // blocks as the pool fills. Warn (don't block) if the growth exceeds host free space.
            try {
                long usable = Files.getFileStore(Environment.vmDataImage()).getUsableSpace();
                if (target - current > usable) {
                    BuildOutput.warn(format("Growing by %s exceeds the %s free on the host.",
                            line(VmManager.humanSize(target - current)), line(VmManager.humanSize(usable))),
                            literal("The disk is thin-provisioned, but writes will fail once the host runs out of space."));
                }
            } catch (IOException ignored) {}

            boolean wasRunning = VmManager.runningOrAdopted();
            BuildOutput.step(format("Grow the storage pool's data disk from %s to %s?",
                    line(VmManager.humanSize(current)), line(VmManager.humanSize(target))));
            if (wasRunning) {
                BuildOutput.step("The VM will be restarted; running instances will be interrupted.");
            }
            if (!confirm("Continue?", yes)) {
                return CommandResult.SUCCESS;
            }

            var currentH = line(VmManager.humanSize(current));
            var targetH = line(VmManager.humanSize(target));
            try (var block = BuildOutput.header(literal("Resizing VM data disk"), format("%s → %s", currentH, targetH))) {
                if (wasRunning && VmManager.stop() == VmManager.StopResult.FAILED) {
                    // stop() has already printed why as an error.
                    return CommandResult.valueOf(1);
                }

                BuildOutput.stepStart(format("Growing disk image to %s (sparse)", targetH));
                VmManager.resizeDataDisk(size);
                BuildOutput.stepDone();

                // start() prints its own steps (root-disk replacement, launch, readiness); the boot is
                // only needed so the guest can expand btrfs and we can verify. Wrap in try/finally so a
                // previously-stopped VM is restored even when start fails after launching (readiness timeout).
                try {
                    if (!VmManager.start()) {
                        BuildOutput.error("Failed to start VM after resize.");
                        return CommandResult.valueOf(1);
                    }
                    // Verify the guest actually grew the pool to fill the larger device.
                    var incus = RuntimeServices.incus();
                    var pool = incus.findUsablePool();
                    var usage = pool == null ? null : incus.getPoolUsageBytes(pool);
                    if (usage != null && usage.totalBytes() > 0) {
                        // btrfs reports a total somewhat below the raw device size (fs overhead), so
                        // don't compare against the requested `target` directly. A pool that grew sits
                        // near `target`; one that didn't sits near `current`. The midpoint separates the
                        // two cleanly and is immune to that overhead.
                        if (usage.totalBytes() >= (current + target) / 2) {
                            block.success(format("Storage pool is now %s (%s%% used)",
                                    line(VmManager.humanSize(usage.totalBytes())), line(usage.percent())));
                        } else {
                            BuildOutput.warn("The data disk image was grown, but the storage pool did not expand.",
                                    "Your appliance may predate automatic data-disk expansion.",
                                    "Upgrade isx (so it re-downloads the appliance) to pick up the change.");
                        }
                    }
                    return CommandResult.SUCCESS;
                } finally {
                    // Best-effort: the resize already succeeded, so a stop failure must not mask it.
                    if (!wasRunning) {
                        BuildOutput.note("VM was stopped before the resize — stopping it again.");
                        if (VmManager.stop() == VmManager.StopResult.FAILED) {
                            BuildOutput.warn("Could not stop the VM again.",
                                    "The resize succeeded; stop it manually with 'isx vm stop'.");
                        }
                    }
                }
            }
        }
    }

    @CommandDefinition(
            name = "reset",
            description = "Wipe the VM data disk: deletes every instance, template and cached image",
            generateHelp = true
    )
    public static class Reset extends BaseCommand {
        @Option(name = "yes", shortName = 'y', hasValue = false,
                description = "Skip the confirmation prompt")
        boolean yes;

        @Override
        protected CommandResult doExecute() throws Exception {
            if (!Platform.isMacOS()) return CommandResult.FAILURE;
            var incus = RuntimeServices.incus();
            // Only Incus can say which instances are on the disk, and the host keeps state for
            // each (SSH config, git remotes) that the reset must remove: a stopped VM is booted to
            // ask. Booting it is also the reset's own last step, so this costs a boot, not a risk.
            if (!VmManager.isRunning()) {
                BuildOutput.note("The VM is not running: starting it to list what the reset deletes.");
                VmManager.start();
            }
            var lost = survey(incus);

            try (var ignored = BuildOutput.section(format("This deletes the VM's data disk (%s),"
                    + " which holds everything Incus knows: its database, the storage pool and all it contains.",
                    line(Environment.vmDataImage())))) {
                BuildOutput.note("The appliance itself is kept, so nothing needs to be downloaded again.");
                if (lost == null) {
                    BuildOutput.warn("Incus is not reachable, so what is on the disk cannot be listed.");
                } else {
                    lost.print();
                }
                if (!confirmDestructive("Wipe the data disk?", yes, "--yes")) {
                    return CommandResult.SUCCESS;
                }
            }

            try (var block = BuildOutput.header("Resetting VM data disk")) {
                var result = VmManager.resetDataDisk();
                if (result == VmManager.ResetResult.NOT_RESET) {
                    BuildOutput.error("The data disk was not reset; nothing was deleted.");
                    return CommandResult.valueOf(1);
                }
                // The instances are gone with the disk, whether or not the VM came back: drop what the
                // host keeps for them and let the proxy forget their addresses.
                var gone = lost == null ? List.<String>of() : lost.all();
                for (var name : gone) {
                    try {
                        var instance = InstanceName.of(name);
                        InstanceDestroyer.saidRemoved(instance, InstanceLifecycle.removeHostIntegration(instance, BuildOutput.bound()),
                                BuildOutput.bound());
                    } catch (Exception e) {
                        BuildOutput.warn(format("Could not remove host integration for %s: %s", line(name), lines(e.getMessage())));
                    }
                }
                if (!gone.isEmpty()) InstanceDestroyer.refreshProxy();
                if (lost == null) {
                    BuildOutput.warn("The instances on the old disk could not be listed, so the host still"
                            + " holds their SSH config entries and git remotes.", "Remove those by hand if they get in the way.");
                }
                if (result == VmManager.ResetResult.VM_DOWN) {
                    BuildOutput.error("The data disk was reset, but the VM did not come back.", "Check 'isx vm console'.");
                    return CommandResult.valueOf(1);
                }

                var problem = verifyEmpty(incus);
                if (problem != null) {
                    BuildOutput.error(format("The VM restarted, but %s.", line(problem)), literal("Check 'isx vm status'."));
                    return CommandResult.valueOf(1);
                }
                block.success("Data disk reset: Incus is up and its storage pool is empty");
                BuildOutput.step("Recreate your templates with: isx build --all");
                return CommandResult.SUCCESS;
            }
        }

        record Survey(List<String> instances, List<String> templates, List<String> others,
                      int images, String poolUsage) {
            List<String> all() {
                var all = new ArrayList<String>(instances);
                all.addAll(templates);
                all.addAll(others);
                return all;
            }

            /** What the reset deletes: each kind of instance a group of names, then the images and the pool. */
            void print() {
                groupOfSteps(instances.size() + " instance(s), which cannot be rebuilt", instances);
                groupOfSteps(templates.size() + " template(s), which 'isx build' can recreate", templates);
                groupOfSteps(others.size() + " other instance(s), such as failed builds", others);
                BuildOutput.step(format("%s cached image(s)", line(images)));
                if (poolUsage != null) BuildOutput.step(format("Storage pool: %s", line(poolUsage)));
            }
        }

        /** What the reset will delete, or null when Incus cannot be asked. */
        static Survey survey(IncusClient incus) {
            if (!VmManager.isRunning() || incus.checkConnectivity() != null) return null;
            try {
                // The same notion of instance and template as 'isx reset' and 'isx destroy'.
                var instances = DestroyCommand.listClones(incus);
                var templates = DestroyCommand.listBuiltTemplates(incus);
                var others = new ArrayList<String>();
                for (var inst : incus.list()) {
                    var name = inst.get("name");
                    if (!instances.contains(name) && !templates.contains(name)) others.add(name);
                }
                String usage = null;
                var pool = incus.findCowPool();
                var bytes = pool == null ? null : incus.getPoolUsageBytes(pool);
                if (bytes != null && bytes.totalBytes() > 0) {
                    usage = VmManager.humanSize(bytes.usedBytes()) + " used of "
                            + VmManager.humanSize(bytes.totalBytes());
                }
                return new Survey(instances, templates, others, incus.listImages().size(), usage);
            } catch (Exception e) {
                return null;
            }
        }

        /** Null when Incus answers with a CoW pool and nothing in it, else what is wrong. */
        static String verifyEmpty(IncusClient incus) {
            try {
                var connError = incus.checkConnectivity();
                if (connError != null) return "Incus is not reachable (" + connError + ")";
                if (incus.findCowPool() == null) return "Incus has no copy-on-write storage pool";
                if (!incus.list().isEmpty()) return "Incus still lists instances";
                if (!incus.listImages().isEmpty()) return "Incus still lists images";
                return null;
            } catch (Exception e) {
                return "Incus could not be checked (" + e.getMessage() + ")";
            }
        }
    }

    @CommandDefinition(
            name = "console",
            description = "Follow VM serial console output",
            generateHelp = true
    )
    public static class Console extends BaseCommand {
        @Override
        protected CommandResult doExecute() throws Exception {
            if (!Platform.isMacOS()) return CommandResult.FAILURE;
            var logFile = Environment.vmLogFile();
            if (!Files.exists(logFile)) {
                BuildOutput.error(format("No VM log file found at %s", line(logFile)), literal("Start the VM first: isx vm start"));
                return CommandResult.valueOf(1);
            }
            return LogFollower.follow(List.of("tail", "-f", logFile.toString()), "Failed to tail log file");
        }
    }

    @CommandDefinition(
            name = "check-version",
            description = "Check whether the VM runs the installed appliance and isx-vm launcher",
            generateHelp = true
    )
    public static class CheckVersion extends BaseCommand {
        @Option(name = "quiet", shortName = 'q', hasValue = false,
                description = "Print only when a restart would change the appliance or the launcher (what install.sh asks)")
        boolean quiet;

        @Override
        protected CommandResult doExecute() throws Exception {
            if (!Platform.isMacOS()) return CommandResult.FAILURE;
            boolean running = VmManager.isRunning();
            // Read once: the line below shows the version the skew was decided on.
            var version = running ? VmManager.runningApplianceVersion() : null;
            var skew = VmManager.applianceSkew(version);
            // The launcher an install just replaced keeps running the VM until it restarts.
            var launcher = running ? VmManager.launcherSkew() : null;
            var line = line(quiet, running, version, skew, launcher != null);
            // install.sh reads it: the command's answer
            if (line != null) BuildOutput.results().println(line);
            if (launcher != null) BuildOutput.results().println(launcher.message());
            return CommandResult.SUCCESS;
        }

        /** What to print, or {@code null} for nothing: {@code --quiet} keeps only the skew. */
        static String line(boolean quiet, boolean running, String runningVersion, VmManager.ApplianceSkew skew,
                           boolean launcherPending) {
            return quiet && skew == null ? null : verdict(running, runningVersion, skew, launcherPending);
        }

        /**
         * One line in every case: a check that prints nothing reads as one that did not run (#1391).
         * With {@code launcherPending} the launcher's hint follows, so a current appliance is said
         * to be the installed one, never that a restart would change nothing.
         */
        static String verdict(boolean running, String runningVersion, VmManager.ApplianceSkew skew,
                              boolean launcherPending) {
            if (!running) return "The VM is not running: there is no running appliance to check.";
            if (skew != null) return skew.message();
            if (runningVersion == null) return "Could not read the running appliance's version.";
            if (launcherPending) return "The VM is running appliance " + runningVersion + ", the installed one.";
            return "The VM is running appliance " + runningVersion + "; a restart would not change it.";
        }
    }
}
