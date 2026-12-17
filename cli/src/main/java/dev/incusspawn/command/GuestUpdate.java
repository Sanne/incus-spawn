package dev.incusspawn.command;

import dev.incusspawn.util.TerminalText;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.GuestExec;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.util.BuildOutput;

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
    static final String GIT_FETCH_SCRIPT = "export GIT_TERMINAL_PROMPT=0 GIT_SSH_COMMAND='ssh -o BatchMode=yes';"
            + " failed=0; for d in ~/*/; do if [ -d \"$d/.git\" ]; then"
            + " echo \"  Fetching $d\"; git -C \"$d\" fetch --all --quiet"
            + " || { echo \"git fetch failed in $d\" >&2; failed=1; }; fi; done; exit $failed";

    /**
     * Empties /tmp and /var/tmp, hidden files included, of a template about to be saved: /tmp is
     * on disk (#1561), so what a step left there would reach every branch. {@code -xdev} keeps
     * it on their own filesystem (isx mounts nothing there: host resources may not target /tmp).
     */
    static final String EMPTY_TMP_SCRIPT = "find /tmp /var/tmp -xdev -mindepth 1 -delete";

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
        return finish(GuestExec.in(incus, name).unbounded(GuestExec.BUILD_STEP).root("dnf", "update", "-y").captureEnds().orThrow(), "dnf update -y");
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
    static void emptyTmp(IncusClient incus, String name) {
        try {
            var result = GuestExec.in(incus, name).unbounded(GuestExec.BUILD_STEP).root("sh", "-c", EMPTY_TMP_SCRIPT).captureEnds().orThrow();
            if (!result.success()) {
                BuildOutput.warn(format("Could not empty /tmp in %s; what is left there stays in the template.", line(name)),
                        TerminalText.guest(result.stderr().strip()));
            }
        } catch (RuntimeException e) {
            BuildOutput.warn(format("Could not empty /tmp in %s; what is left there stays in the template.", line(name)),
                    lines(e.getMessage()));
        }
    }

    static boolean gitRepos(IncusClient incus, String name) {
        BuildOutput.stepStart("Updating git repositories");
        return finish(GuestExec.in(incus, name).unbounded(GuestExec.BUILD_STEP).loginShell("agentuser", GIT_FETCH_SCRIPT).captureEnds().orThrow(), "git fetch");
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
            for (var stream : new String[] {result.stdout(), result.stderr()}) {
                if (!stream.isBlank()) output = format("%s\n%s", output, TerminalText.guest(BuildOutput.lastLines(stream, TAIL_LINES)));
            }
            BuildOutput.stepFail(output);
            return false;
        }
        BuildOutput.stepDone();
        return true;
    }
}
