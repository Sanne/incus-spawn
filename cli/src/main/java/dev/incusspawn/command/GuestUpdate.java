package dev.incusspawn.command;

import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.GuestExec;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.lifecycle.DnfCacheDevice;
import dev.incusspawn.util.BuildOutput;

import java.util.List;
import java.util.regex.Pattern;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;

/**
 * The network wait, system update and git fetch steps shared by {@code isx update-all} and
 * {@code isx project update}. Each returns false, after reporting it, when the step failed.
 */
final class GuestUpdate {

    /**
     * Fetches every git repository directly under agentuser's home. Exits non-zero, naming each
     * repository, when any fetch failed. Nothing may prompt (there is nobody to answer), and
     * fetches are quiet so stderr holds only what went wrong.
     */
    static final String GIT_FETCH_SCRIPT = gitScript("");

    /**
     * {@link #GIT_FETCH_SCRIPT}, then fast-forwards each clone that can move safely to the branch
     * it tracks (#3285): one on a branch with an upstream, not shallow, with no change to a tracked
     * file, and whose commit the upstream contains. A clone on a tag or a detached commit and one
     * cloned with a {@code depth} stay where they are, as their template pinned them. One with
     * local changes, one whose branch diverged and one Git refuses to move (an untracked file in
     * the way) stay too, each named on a {@link #KEPT} line, so neither fails the update. Run only
     * when the update re-runs the primes, so sources and what the primes built move together.
     */
    static final String GIT_FAST_FORWARD_SCRIPT = gitScript(
            " if [ \"$(git -C \"$d\" rev-parse --is-shallow-repository)\" = false ]"
            + " && git -C \"$d\" rev-parse --verify --quiet '@{upstream}' >/dev/null 2>&1; then"
            + " if [ -n \"$(git -C \"$d\" status --porcelain --untracked-files=no)\" ]; then echo \"isx-kept changes $d\";"
            + " elif ! git -C \"$d\" merge-base --is-ancestor HEAD '@{upstream}'; then echo \"isx-kept diverged $d\";"
            + " elif ! git -C \"$d\" merge --ff-only --quiet '@{upstream}' >/dev/null 2>&1; then echo \"isx-kept refused $d\"; fi; fi;");

    /** The prefix of a line of {@link #GIT_FAST_FORWARD_SCRIPT} that names a clone it left in place, after its reason. */
    static final String KEPT = "isx-kept ";

    /**
     * The loop over agentuser's clones: fetches each, and runs {@code afterFetch} in one that fetched.
     * Their directory is absolute, as the build cloned them: the login shell's profile may change {@code HOME}.
     */
    private static String gitScript(String afterFetch) {
        return "export GIT_TERMINAL_PROMPT=0 GIT_SSH_COMMAND='ssh -o BatchMode=yes';"
                + " failed=0; for d in " + GuestProvisioning.AGENTUSER_HOME + "/*/; do if [ -d \"$d/.git\" ]; then"
                + " echo \"  Fetching $d\"; if git -C \"$d\" fetch --all --quiet; then" + afterFetch
                + " :; else echo \"git fetch failed in $d\" >&2; failed=1; fi; fi; done; exit $failed";
    }

    /**
     * Empties /tmp and /var/tmp, hidden files included, of a template about to be saved: /tmp is
     * on disk (#1561), so what a step left there would reach every branch. {@code -xdev} keeps
     * it on their own filesystem (isx mounts nothing there: host resources may not target /tmp).
     */
    static final String EMPTY_TMP_SCRIPT = "find /tmp /var/tmp -xdev -mindepth 1 -delete";

    /**
     * Removes any DNF cache that landed on the template's own rootfs (when the shared cache volume
     * was unavailable or dropped at start) and empties /tmp and /var/tmp. Refuses to touch
     * {@link GuestProvisioning#DNF_CACHE_PATH} while it is a mount point so a still-mounted shared
     * volume is never wiped.
     */
    static final String CLEAN_CACHES_SCRIPT =
            "if mountpoint -q " + GuestProvisioning.DNF_CACHE_PATH + "; then "
                    + "echo 'Warning: DNF cache volume still mounted, not cleaning it' >&2; "
                    + "else dnf clean all; rm -rf " + GuestProvisioning.DNF_CACHE_PATH + "; fi; "
                    + EMPTY_TMP_SCRIPT;

    private GuestUpdate() {
    }

    /**
     * Waits for the started template's network ({@link GuestNetwork}). It boots on DHCP, so its
     * lease may not be in place yet, and every later step needs the network (#1734).
     */
    static boolean network(IncusClient incus, String name, MachineType machineType) {
        BuildOutput.stepStart("Waiting for network");
        var failure = GuestNetwork.waitUntilOnline(incus, name, machineType);
        if (failure != null) {
            BuildOutput.stepFail(lines(failure));
            return false;
        }
        BuildOutput.stepDone();
        return true;
    }

    /**
     * The flushes of an update's copy, dropped by {@link #system} and given back by
     * {@link #restoreFlushes} (#3207): the copy replaces the template only once every step
     * succeeded ({@link TemplateUpdate}), so one that fails is thrown away as a failed build is.
     */
    static GuestFlushes flushes(IncusClient incus, String name, MachineType machineType) {
        return new GuestFlushes(incus, Container.forBuildSteps(incus, name), machineType);
    }

    /**
     * The {@code dnf update} command line, sharing the build's download/cache options but not its
     * {@code nodocs}, which would delete the docs of every package it upgrades.
     */
    static String[] systemUpdateCommand() {
        return BuildProgress.dnfUpdateCommand("update", "-y");
    }

    /**
     * Drops the copy's flushes for every command isx runs in it as root from here to
     * {@link #restoreFlushes}, then runs the system update. A preparation that throws is a failed
     * step, so {@code update-all} goes on to its other templates, and never one run with the
     * flushes assumed kept: its preload may have reached Incus, and the discarded copy takes it.
     */
    static boolean system(IncusClient incus, String name, GuestFlushes flushes) {
        try {
            flushes.beforeTransaction();
        } catch (RuntimeException e) {
            BuildOutput.stepFail(format("Could not prepare package installs: %s", lines(e.getMessage())));
            return false;
        }
        BuildOutput.stepStart("Running system updates");
        var command = systemUpdateCommand();
        var result = asRoot(incus, name, command);
        if (!result.success() && !mayHaveChangedPackages(result)) {
            // The shared volume's metadata outlives a discarded copy, so a stale one would fail every
            // re-run too: drop it and retry once, as a build's dnf steps do
            BuildOutput.stepProgress("retrying with --refresh");
            asRoot(incus, name, "sh", "-c", BuildProgress.DNF_CLEAN_METADATA);
            result = asRoot(incus, name, BuildProgress.refreshing(command));
        }
        return finish(result, "dnf update -y");
    }

    /**
     * What dnf5 prints once its rpm transaction began. A long output loses its middle, so each of the
     * transaction's own progress lines counts, unlike a download's, which starts with the package.
     */
    private static final Pattern TRANSACTION_BEGAN = Pattern.compile("(?m)^Running transaction"
            + "|^\\[ *\\d+/\\d+] (?:Verify package files|Prepare transaction|Upgrading |Installing |Reinstalling "
            + "|Downgrading |Removing |Replacing |Cleanup )");

    /**
     * Whether a failed {@code dnf update} may have left the packages half updated: its transaction
     * began, or how it ended is unknown. A retry could then find nothing to do and pass, and the
     * damaged copy would replace the template.
     */
    private static boolean mayHaveChangedPackages(IncusClient.ExecResult failed) {
        return failed.exitCode() < 0
                || TRANSACTION_BEGAN.matcher(failed.stdout().forParsing()).find()
                || TRANSACTION_BEGAN.matcher(failed.stderr().forParsing()).find();
    }

    private static IncusClient.ExecResult asRoot(IncusClient incus, String name, String... command) {
        return GuestExec.in(incus, name).unbounded(GuestExec.BUILD_STEP).root(command).captureEnds().orThrow();
    }

    /**
     * Attaches the shared DNF cache volume to a stopped update copy before it starts, warning when
     * it is unavailable. Even then the device may be on the copy, so every update detaches it. A
     * copy that runs {@code untrusted} code never gets it ({@link GuestProvisioning#attachDnfCache}).
     */
    static void attachDnfCache(IncusClient incus, InstanceName copy, boolean untrusted) {
        GuestProvisioning.warnDnfCacheUnavailable(new GuestProvisioning(incus).attachDnfCache(copy.value(), untrusted));
    }

    /**
     * Unmounts and removes the shared DNF cache device from a running copy; nothing to do when it
     * has none. A failure is not reported, since a stopped instance accepts a removal that a
     * running one can refuse (#2817): the caller then tries {@link #detachDnfCacheOnceStopped}.
     *
     * @return whether the copy no longer has the device
     */
    static boolean detachDnfCache(IncusClient incus, InstanceName copy, MachineType machineType) {
        try {
            new GuestProvisioning(incus).unmountDnfCache(copy.value(), machineType);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Removes the shared DNF cache device from a stopped copy that {@link #detachDnfCache} did not
     * free of it. A failure is a failed step, so no template is published with the device: its
     * branches would copy it, and hold the volume against {@code isx clean dnf}.
     */
    static boolean detachDnfCacheOnceStopped(IncusClient incus, InstanceName copy) {
        try {
            incus.deviceRemove(copy.value(), DnfCacheDevice.NAME);
            return true;
        } catch (RuntimeException e) {
            BuildOutput.warn(format("Could not detach the shared DNF cache from %s: %s", copy, lines(e.getMessage())),
                    TerminalText.literal("The update is discarded, so the template does not keep the cache attached."));
            return false;
        }
    }

    /**
     * Cleans any rootfs DNF cache (when the shared cache volume is not mounted) and empties /tmp
     * and /var/tmp. Not a step that fails: a leftover it cannot remove is no reason to keep the
     * old template, so it is only warned about.
     */
    static void cleanCaches(IncusClient incus, InstanceName name) {
        try {
            var result = GuestExec.in(incus, name.value()).unbounded(GuestExec.BUILD_STEP).root("sh", "-c", CLEAN_CACHES_SCRIPT).captureEnds().orThrow();
            if (!result.success()) {
                BuildOutput.warn(format("Could not clean caches in %s; what is left there stays in the template.", name),
                        TerminalText.guest(result.stderr().scrubbed().strip()));
            }
        } catch (RuntimeException e) {
            BuildOutput.warn(format("Could not clean caches in %s; what is left there stays in the template.", name),
                    lines(e.getMessage()));
        }
    }

    /**
     * Gives the copy its flushes back and flushes what the update wrote, as its last command in
     * the guest ({@link GuestFlushes#restore}). Only for an update whose every step succeeded: a
     * failed one is discarded, preload and all. The update's copy asks for no package of its own,
     * so the library goes when this update installed it, which leaves the template as it had it.
     */
    static boolean restoreFlushes(GuestFlushes flushes) {
        try {
            flushes.restore(java.util.Set.of(), "update");
            return true;
        } catch (RuntimeException e) {
            BuildOutput.stepFail(lines(e.getMessage()));
            return false;
        }
    }

    /**
     * Not a step that fails: a leftover it cannot remove is no reason to keep the old template,
     * so it is only warned about.
     */
    static void emptyTmp(IncusClient incus, InstanceName name) {
        try {
            var result = GuestExec.in(incus, name.value()).unbounded(GuestExec.BUILD_STEP).root("sh", "-c", EMPTY_TMP_SCRIPT).captureEnds().orThrow();
            if (!result.success()) {
                BuildOutput.warn(format("Could not empty /tmp in %s; what is left there stays in the template.", name),
                        TerminalText.guest(result.stderr().scrubbed().strip()));
            }
        } catch (RuntimeException e) {
            BuildOutput.warn(format("Could not empty /tmp in %s; what is left there stays in the template.", name),
                    lines(e.getMessage()));
        }
    }

    /**
     * Fetches the copy's clones, and with {@code fastForward} moves them on as well
     * ({@link #GIT_FAST_FORWARD_SCRIPT}).
     */
    static boolean gitRepos(IncusClient incus, String name, boolean fastForward) {
        BuildOutput.stepStart("Updating git repositories");
        var script = fastForward ? GIT_FAST_FORWARD_SCRIPT : GIT_FETCH_SCRIPT;
        var result = GuestExec.in(incus, name).unbounded(GuestExec.BUILD_STEP).loginShell("agentuser", script).captureEnds().orThrow();
        if (!finish(result, fastForward ? "git fetch and fast-forward" : "git fetch")) return false;
        for (var kept : result.stdout().forParsing().lines().filter(l -> l.startsWith(KEPT)).toList()) {
            var reasonAndDir = kept.substring(KEPT.length()).split(" ", 2);
            if (reasonAndDir.length < 2) continue;
            var why = switch (reasonAndDir[0]) {
                case "changes" -> TerminalText.literal("it has local changes");
                case "diverged" -> TerminalText.literal("its branch diverged from the one it tracks");
                default -> TerminalText.literal("Git refused to fast-forward it, an untracked file may be in the way");
            };
            BuildOutput.note(format("Kept %s at its commit: %s", TerminalText.guest(SecretRedactor.scrubGuest(reasonAndDir[1])), why));
        }
        return true;
    }

    /** Lines of a failed step's stdout, and of its stderr, shown. */
    private static final int TAIL_LINES = 30;

    /**
     * Ends the step started for {@code what}: done, or failed with its exit code and the tails of
     * its stdout (build tools such as {@code mvn -q} and {@code npm ci} report errors there) and stderr.
     */
    static boolean finish(IncusClient.ExecResult result, String what) {
        if (!result.success()) {
            var output = format("%s failed (exit code %s)", line(what), TerminalText.number(result.exitCode()));
            for (var stream : List.of(result.stdout(), result.stderr())) {
                if (!stream.isBlank()) output = format("%s\n%s", output, TerminalText.guest(stream.scrubbed().lastLines(TAIL_LINES)));
            }
            BuildOutput.stepFail(output);
            return false;
        }
        BuildOutput.stepDone();
        return true;
    }
}
