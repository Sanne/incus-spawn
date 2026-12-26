package dev.incusspawn.command;

import dev.incusspawn.RuntimeServices;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.git.HostRepoRefresh;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.BuildAccounts;
import dev.incusspawn.lifecycle.DnfCacheDevice;
import dev.incusspawn.lifecycle.HostSideStart;
import dev.incusspawn.lifecycle.InstanceLifecycle;
import dev.incusspawn.proxy.InstanceSecret;
import dev.incusspawn.proxy.ProxyService;
import dev.incusspawn.lifecycle.InstanceNetwork;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.TerminalText;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Option;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.guest;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;

@CommandDefinition(
        name = "update-all",
        description = "Update every template's system packages, npm globals and repositories, without rebuilding it;"
                + " 'isx build' rebuilds a template from its definition",
        generateHelp = true
)
public class UpdateAllCommand extends BaseCommand {

    /** What a template that did not take its pinned address names, and how to retry it. */
    static final InstanceNetwork.AddressUse UPDATE_ADDRESS = new InstanceNetwork.AddressUse("Template", "'isx update-all'");

    @Option(name = "prime", hasValue = false, description = "Also move each repository on to the branch it tracks and re-run its prime command, such as 'mvn install -DskipTests'")
    boolean prime;

    @Override
    protected CommandResult doExecute() throws Exception {
        if (!InitCommand.requireInit()) return CommandResult.valueOf(1);
        return CommandResult.valueOf(updateAll(RuntimeServices.incus()));
    }

    /** Refreshes the host repos the templates use, updates every template and returns the command's exit code. */
    int updateAll(IncusClient incus) {
        var instances = incus.list();
        var templates = new ArrayList<String>();
        var profileByName = new java.util.HashMap<String, String>();

        // Collect base images first, then project images (order matters for dependencies)
        for (var instance : instances) {
            var name = instance.get("name");
            // A build's or an update's copy, which the update of its template deletes (#1760)
            if (name.endsWith(BuildCommand.REBUILDING_SUFFIX)) continue;
            var type = instance.get("isx-type"); // the listing carries type and profile: no request per instance
            if (Metadata.TYPE_BASE.equals(type)) {
                templates.add(0, name); // bases first
                profileByName.put(name, instance.getOrDefault("isx-profile", ""));
            } else if (Metadata.TYPE_PROJECT.equals(type)) {
                templates.add(name);
                profileByName.put(name, instance.getOrDefault("isx-profile", ""));
            }
        }

        if (templates.isEmpty()) {
            BuildOutput.error("No templates found. Run 'isx build' first.");
            return 1;
        }

        var defs = ImageDef.loadAll();
        var resolved = new LinkedHashMap<String, ImageDef>();
        for (var name : templates) {
            var profile = profileByName.getOrDefault(name, "");
            var templateName = !profile.isEmpty() ? profile : name;
            resolved.put(name, defs.get(templateName));
        }

        refreshHostRepos(resolved, defs);

        return updateTemplates(incus, resolved, defs);
    }

    /**
     * Updates each template in {@code resolved} and returns the command's exit code; {@code defs}
     * holds the definitions their parents are looked up in.
     */
    int updateTemplates(IncusClient incus, Map<String, ImageDef> resolved, Map<String, ImageDef> defs) {
        try (var section = BuildOutput.section(format("Updating %s template(s).", TerminalText.number(resolved.size())))) {
            boolean primesSkipped = false;
            boolean refused = false;
            var failedSteps = new LinkedHashSet<String>();
            for (var entry : resolved.entrySet()) {
                try (var ignored = BuildOutput.header(format("Updating %s", line(entry.getKey())))) {
                    var result = updateImage(incus, InstanceName.of(entry.getKey()), entry.getValue(), defs);
                    primesSkipped |= result.primesSkipped();
                    refused |= result.refused();
                    failedSteps.addAll(result.failedSteps());
                }
            }

            if (!failedSteps.isEmpty()) {
                BuildOutput.warn(format(prime ? "Some %s failed; re-run 'isx update-all --prime' to retry them."
                        : "Some %s failed; re-run 'isx update-all' to retry them.", line(String.join(", ", failedSteps))));
            }
            // A re-run is refused the same way: each refused template was reported on its own
            if (!failedSteps.isEmpty() || refused) return 1;
            section.success("All templates updated");
            if (primesSkipped) {
                BuildOutput.note("Use --prime to re-run prime commands.");
            }
            return 0;
        }
    }

    private void refreshHostRepos(Map<String, ImageDef> resolved, Map<String, ImageDef> defs) {
        var config = SpawnConfig.load();
        if (config.getHostPaths().isEmpty() && config.getRepoPaths().isEmpty()) return;

        var repos = new ArrayList<ImageDef.RepoEntry>();
        for (var imageDef : resolved.values()) {
            if (imageDef != null) {
                repos.addAll(HostRepoRefresh.collectAllRepos(imageDef, defs));
            }
        }
        if (repos.isEmpty()) return;

        HostRepoRefresh.refresh(repos, HostRepoRefresh.hostDepths(defs), config);
    }

    private record PrimeResult(boolean skipped, boolean failed) {
        static final PrimeResult NONE = new PrimeResult(false, false);
    }

    /**
     * {@code failedSteps} names each failed step in plural, for one summary line; {@code refused}
     * is a template that was refused before its update began (not stopped, or {@link TemplateUpdate.Result#REFUSED}), which a re-run cannot retry.
     */
    private record UpdateResult(boolean primesSkipped, Set<String> failedSteps, boolean refused) {}

    /**
     * Updates {@code name} in a copy that replaces it only once every step succeeded (#1760): one
     * that fails leaves the template as it was ({@link TemplateUpdate}).
     */
    private UpdateResult updateImage(IncusClient incus, InstanceName name, ImageDef imageDef, Map<String, ImageDef> defs) {
        var read = incus.readInstance(name.value());
        var failedSteps = new LinkedHashSet<String>();
        var primesSkipped = new boolean[1];
        var result = TemplateUpdate.run(incus, name, read, copy -> {
            // The definition too: a project's own may share the template's name, and its primes run here (#3744)
            boolean untrusted = !DnfCacheDevice.allowedFor(read.metadata())
                    || (imageDef != null && ImageDef.anyProjectLocal(imageDef, defs));
            boolean stopped = runSteps(incus, InstanceName.of(copy), imageDef, defs, untrusted, failedSteps, primesSkipped);
            if (!stopped) failedSteps.add("stops");
            return failedSteps.isEmpty();
        });
        // A refusal (not a stopped template, among others) was reported on its own: a re-run meets it again
        if (result == TemplateUpdate.Result.REFUSED) return new UpdateResult(false, Set.of(), true);
        if (result == TemplateUpdate.Result.DISCARDED && failedSteps.isEmpty()) failedSteps.add("template replacements");
        return new UpdateResult(primesSkipped[0], failedSteps, false);
    }

    /**
     * Runs the update's steps in {@code copy}, adding each that failed to {@code failedSteps}, and
     * stops it however they end. An {@code untrusted} one runs without the shared DNF cache.
     *
     * @return whether {@code copy} is stopped
     */
    private boolean runSteps(IncusClient incus, InstanceName copy, ImageDef imageDef, Map<String, ImageDef> defs,
                             boolean untrusted, Set<String> failedSteps, boolean[] primesSkipped) {
        // Attach the shared DNF cache before reading the copy so startTemplate sees the current ETag
        GuestUpdate.attachDnfCache(incus, copy, untrusted);
        boolean cacheDetached = false;
        var read = incus.readInstance(copy.value());
        var machineType = IncusClient.machineType(read.metadata());
        // Stopped however the update ends, even when its start failed: only a stopped copy is swapped in
        boolean stopped;
        boolean answered = false;
        var flushes = GuestUpdate.flushes(incus, copy.value(), machineType);
        try {
            // Pinned, filtered and granted its accounts as a build is, since it runs the same prime commands (#1743)
            var started = InstanceLifecycle.startTemplate(incus, copy, read, BuildOutput.bound());
            HostSideStart.retryOnce(incus, copy, BuildOutput.bound(), () -> incus.waitForReady(copy.value(), machineType,
                    InstanceSecret.GUEST_SCRIPT, started.guestEnv()));
            answered = true;

            // Every step below needs the network: without one, each would only fail the same way
            if (!holdsItsAddress(incus, copy.value(), started.address())) {
                failedSteps.add("address checks");
            } else if (!GuestUpdate.network(incus, copy.value(), machineType)) {
                failedSteps.add("network waits");
            } else {
                if (!GuestUpdate.system(incus, copy.value(), flushes)) failedSteps.add("system updates");
                // Update globally installed npm packages (coding tools, etc.)
                if (!NpmUpdate.run(incus, copy.value())) failedSteps.add("npm updates");
                // Fetch every clone; move each on only when its prime re-runs too, so sources and what it built agree (#3285)
                if (!GuestUpdate.gitRepos(incus, copy.value(), prime)) failedSteps.add(prime ? "git updates" : "git fetches");
                var primeResult = handlePrimeCommands(incus, copy, chainPrimes(imageDef, defs));
                if (primeResult.failed) failedSteps.add("prime commands");
                primesSkipped[0] = primeResult.skipped;
            }
            cacheDetached = GuestUpdate.detachDnfCache(incus, copy, machineType);
            GuestUpdate.cleanCaches(incus, copy);
            // The last command in the guest before its cleanup: what the update wrote is on disk before the swap
            if (failedSteps.isEmpty() && !GuestUpdate.restoreFlushes(flushes)) failedSteps.add("flushes to disk");
        } finally {
            // Before the stop, and whether or not the grant reached Incus: its write may have
            failedSteps.addAll(revokeGrant(incus, copy, answered));
            stopped = stop(incus, copy);
            // Only once stopped, and even after a failed claim: its write may have reached Incus
            if (stopped) {
                if (!cacheDetached && !GuestUpdate.detachDnfCacheOnceStopped(incus, copy)) failedSteps.add("DNF cache detaches");
                InstanceNetwork.releaseBuildAddressOrWarn(incus, copy, BuildOutput.bound());
            }
        }
        return stopped;
    }

    /**
     * Revoke the proofs {@link InstanceLifecycle#startTemplate} granted, and clear what the guest
     * cached of them from the rootfs its branches copy, as a build does before it publishes
     * ({@link BuildAccounts#clearGuestProofs}): only once the guest answered, since it receives
     * them in the readiness exec. Never throws, for the same reason as {@link #stop}.
     *
     * @return the failed steps, each warned about here
     */
    private static Set<String> revokeGrant(IncusClient incus, InstanceName name, boolean answered) {
        var failed = new LinkedHashSet<String>();
        try {
            BuildAccounts.revoke(incus, name.value());
            ProxyService.signalAccountRefresh();
        } catch (RuntimeException e) {
            BuildOutput.warn(format("Could not revoke %s's update credentials: %s", name, lines(e.getMessage())),
                    TerminalText.literal("The update is discarded, and its copy with them."));
            failed.add("credential revocations");
        }
        if (!answered) return failed;
        try {
            BuildAccounts.clearGuestProofs(incus, name.value());
        } catch (RuntimeException e) {
            BuildOutput.warn(format("Could not clear %s's update credentials from the guest: %s", name, lines(e.getMessage())),
                    TerminalText.literal("The update is discarded, so no branch copies them."));
            failed.add("proof cache cleanups");
        }
        return failed;
    }

    /**
     * Whether the template's guest took the address it was pinned to; reported as a failed step
     * when it did not, since filtering drops all its traffic, so the next template still updates.
     */
    private static boolean holdsItsAddress(IncusClient incus, String name, String address) {
        try {
            InstanceNetwork.requireBuildAddress(incus, name, address, UPDATE_ADDRESS);
            return true;
        } catch (IncusException e) {
            BuildOutput.stepFail(lines(e.getMessage()));
            return false;
        }
    }

    /**
     * Stop the update's copy, forcing it when its guest ignores the shutdown, as one whose agent never
     * answered may. One that died on its own is already stopped, which Incus refuses to stop again.
     * Never throws: from a {@code finally}, that would replace why the update failed.
     *
     * @return whether the copy is stopped
     */
    private static boolean stop(IncusClient incus, InstanceName name) {
        try {
            incus.stop(name.value());
            return true;
        } catch (RuntimeException e) {
            if (isStoppedOrGone(incus, name.value())) return true;
            try {
                incus.forceStop(name.value());
                BuildOutput.warn(format("Force-stopped %s: it did not shut down when asked.", name));
                return true;
            } catch (RuntimeException forced) {
                BuildOutput.warn(format("Could not stop %s: %s; forcing it: %s", name, lines(e.getMessage()),
                                lines(forced.getMessage())),
                        TerminalText.literal("The update is discarded; a running copy cannot replace the template."));
                return false;
            }
        }
    }

    /** Whether Incus says the copy is stopped or no longer there; a read that fails says neither. */
    private static boolean isStoppedOrGone(IncusClient incus, String name) {
        try {
            var instance = incus.instanceMetadataOrThrow(name);
            return instance == null || "Stopped".equalsIgnoreCase(instance.pathText("status", ""));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Every repo entry of the chain of {@code imageDef} with prime commands, in the order a build
     * from scratch runs them: layer by layer, root-first, each layer's own clones and then the
     * commands it adds to inherited ones (#3288). An update has no parent copy whose primes already
     * ran, as a build's layer has: each template is updated in a copy of its own, so what its
     * parent's update built never reaches it.
     */
    static List<ImageDef.RepoEntry> chainPrimes(ImageDef imageDef, Map<String, ImageDef> defs) {
        if (imageDef == null) return List.of();
        var clones = ImageDef.chainRepos(imageDef, defs);
        var added = ImageDef.addedPrimes(imageDef, defs);
        var primes = new ArrayList<ImageDef.RepoEntry>();
        for (var layer : ImageDef.chain(imageDef, defs)) {
            for (var clone : clones) {
                if (java.util.Objects.equals(clone.template(), layer.getName()) && clone.repo().hasPrime()) primes.add(clone.repo());
            }
            for (var adds : added) {
                if (java.util.Objects.equals(adds.template(), layer.getName())) primes.add(adds.repo());
            }
        }
        return primes;
    }

    private PrimeResult handlePrimeCommands(IncusClient incus, InstanceName name, List<ImageDef.RepoEntry> primes) {
        if (primes.isEmpty()) return PrimeResult.NONE;

        boolean skipped = false;
        boolean failed = false;
        for (var repo : primes) {
            if (prime) {
                BuildOutput.stepStart(format("Priming %s", line(repo.getPath())));
                var run = RepoCloner.runPrime(Container.forBuildSteps(incus, name.value()), repo,
                        () -> BuildOutput.stepProgress("binding new runtimes to the isx CA, priming again"));
                if (run.success()) {
                    BuildOutput.stepDone();
                } else {
                    var failure = format("Prime command failed for %s: %s", line(repo.getPath()),
                            guest(RepoCloner.commandText(run.command())));
                    if (run.retried()) failure = TerminalText.concat(failure, format("; %s", lines(run.label())));
                    // update-all shows no prime output: the advice goes on the line itself.
                    if (run.stillUntrusted()) {
                        failure = TerminalText.concat(failure, TerminalText.literal(". " + RepoCloner.UNTRUSTED_AFTER_BIND));
                    }
                    BuildOutput.stepFail(failure);
                    failed = true;
                }
            } else {
                BuildOutput.note(format("Skipping prime for %s: %s", line(repo.getPath()), guest(RepoCloner.commandText(repo.primeText()))));
                skipped = true;
            }
        }
        if (prime) bindDownloadedRuntimes(incus, name);
        return new PrimeResult(skipped, failed);
    }

    /**
     * A runtime a prime downloaded (a Gradle toolchain, a mise JDK) would keep its own roots in
     * every later branch: the path units do not settle before the stop. Bind it, as a build's
     * bindTrustStores does. A template built before isx-trust has no helper, and nothing to bind;
     * a bind that fails otherwise warns rather than failing primes that passed. A runtime the
     * helper left unbound is named as such: the build may have left it, not the primes (#3097).
     */
    private static void bindDownloadedRuntimes(IncusClient incus, InstanceName name) {
        TerminalText why;
        try {
            var runs = GuestProvisioning.runTrustHelper(Container.forBuildSteps(incus, name.value()));
            var unbound = runs.stream().filter(r -> r.exitCode() == GuestProvisioning.TRUST_LEFT_UNBOUND)
                    .flatMap(r -> GuestProvisioning.leftUnbound(r).stream()).toList();
            if (!unbound.isEmpty()) GuestProvisioning.warnLeftUnbound("in " + name, unbound,
                    "run isx update-all --prime again or rebuild the template");
            why = runs.stream()
                    .filter(r -> !r.success() && r.exitCode() != RepoCloner.COMMAND_NOT_FOUND
                            && r.exitCode() != GuestProvisioning.TRUST_LEFT_UNBOUND)
                    .map(r -> guest(BuildProgress.lastNonEmptyLine(BuildProgress.combinedOutput(r))))
                    .findFirst().orElse(null);
        } catch (RuntimeException e) {
            why = lines(e.getMessage());
        }
        if (why != null) {
            BuildOutput.warn(format("Could not bind the runtimes the primes downloaded in %s: %s", name, why),
                    TerminalText.literal("A JDK they downloaded may not trust the isx CA in later branches; run isx-trust in one."));
        }
    }

}
