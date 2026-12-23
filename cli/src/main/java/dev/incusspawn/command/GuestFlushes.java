package dev.incusspawn.command;

import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.OutputFormat;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;

/**
 * A build's package installs without the guest's disk flushes, and the flush that replaces them
 * before the build counts as built (#2861, design/templates.md "Guest flushes in a template build").
 *
 * <p>Before the build's first dnf transaction, {@link #beforeTransaction} installs Fedora's
 * {@value #PACKAGE} when the guest lacks it and sets {@value #PRELOAD_KEY} on the build instance,
 * so every command isx runs in it as root from then on has its flushes return at once. Only
 * commands isx execs get it: a container's init and its services started before it do not, and
 * {@code su -} starts from a clean environment, so the build's clones run as the user keep theirs.
 * {@link #restore} unsets the key, removes the package when this build installed it and the template does not ask for it, and flushes
 * the guest's filesystem from a command without the preload, so what the build wrote is on disk
 * before its stop, its metadata and its swap. Every way a build ends without {@link #restore},
 * a failure kept as an instance included, goes through {@link #clearPreload}, so no instance a
 * person uses inherits the key.
 *
 * <p>A template update's system update drops them the same way ({@link GuestUpdate#system}, #3207).
 */
final class GuestFlushes {

    /** The instance config key that puts the library into every command isx execs in it. */
    static final String PRELOAD_KEY = "environment.LD_PRELOAD";
    /** The library, by the name the loader finds in the guest's default path on every arch. */
    static final String LIBRARY = "libeatmydata.so";
    /** Fedora's package that ships {@link #LIBRARY}. */
    static final String PACKAGE = "libeatmydata";

    /** Whether the guest's loader preloads {@link #LIBRARY}: it prints an error when it does not. */
    static final String LOAD_CHECK = "LD_PRELOAD=" + LIBRARY + " /bin/true";

    /** What {@link #INSTALL} prints first when dnf failed, before dnf's own output. */
    static final String DNF_FAILED = "dnf-failed";

    /**
     * Probe and install in one exec: prints {@code present} or {@code installed}, {@value #DNF_FAILED}
     * and dnf's output when the install failed, or nothing when the loader refused the library.
     */
    static final String INSTALL = "if rpm -q --quiet " + PACKAGE + "; then s=present; "
            + "elif out=$(" + String.join(" ", BuildProgress.dnfStaticCommand("install", "-y", "-q",
                    // Without its weak dependency, the eatmydata script, which would keep it from being removed
                    "--setopt=install_weak_deps=False", PACKAGE))
            + " 2>&1); then s=installed; else echo " + DNF_FAILED + "; printf '%s\\n' \"$out\"; exit 0; fi; "
            // A library the loader cannot preload would print its error into every command's output
            + "if [ -z \"$(" + LOAD_CHECK + " 2>&1)\" ]; then echo \"$s\"; "
            + "elif [ \"$s\" = installed ]; then rpm -e --quiet " + PACKAGE + " 2>/dev/null; fi; true";

    /** A build that runs its package installs with their flushes, for tests of what runs them. */
    static final GuestFlushes KEPT = new GuestFlushes(null, null, null);

    private final IncusClient incus;
    private final Container container;
    private final MachineType machineType;
    private boolean tried;
    private boolean dropped;
    private boolean installed;

    GuestFlushes(IncusClient incus, Container container, MachineType machineType) {
        this.incus = incus;
        this.container = container;
        this.machineType = machineType;
    }

    /**
     * Drop the guest's flushes before the build's first dnf transaction. Once per build: a later
     * call does nothing. When the library cannot be had the build goes on with its flushes.
     */
    void beforeTransaction() {
        if (container == null || tried) return;
        tried = true;
        // A live step of its own: the guest's first dnf command also loads the package metadata
        BuildOutput.stepStart("Preparing package installs");
        var probe = container.sh(INSTALL);
        var state = probe.success() ? probe.stdout().forParsing().strip() : "";
        if (!state.equals("present") && !state.equals("installed")) {
            BuildOutput.stepDone();
            BuildOutput.note(format("Package installs flush to disk as usual: %s.", lines(whyKept(probe, state))));
            return;
        }
        installed = state.equals("installed");
        incus.configSet(container.name(), PRELOAD_KEY, LIBRARY);
        dropped = true;
        BuildOutput.stepDone();
    }

    /** Why the build keeps its flushes, from what {@link #INSTALL} printed: dnf's own reason when it failed. */
    private static String whyKept(IncusClient.ExecResult probe, String state) {
        if (!probe.success()) return "isx could not run the check for " + PACKAGE;
        if (!state.startsWith(DNF_FAILED)) return "the loader refused " + LIBRARY;
        var reason = BuildProgress.dnfFailureLine(state.substring(DNF_FAILED.length()));
        // dnfFailureLine scrubbed it already
        var said = OutputFormat.oneLine(reason).strip();
        if (said.startsWith(DNF_ERROR)) said = said.substring(DNF_ERROR.length());
        if (said.endsWith(".")) said = said.substring(0, said.length() - 1);
        return PACKAGE + " could not be installed" + (said.isEmpty() ? "" : " (" + said + ")");
    }

    /** How dnf starts the line that says why it failed, which the note already says in its own words. */
    private static final String DNF_ERROR = "Error: ";

    /**
     * Whether any of {@code requested} may name the library or the script that needs it: by name,
     * with an arch or version, by a glob, a path or a provide. Keeping it when unsure costs a small
     * inert package; removing it would take one the template asked for.
     */
    static boolean asksForLibrary(java.util.Set<String> requested) {
        for (var spec : requested) {
            if (spec.contains("eatmydata")) return true;
        }
        return false;
    }

    /**
     * Give the guest its flushes back and flush what the build wrote, before the build counts as
     * built. Fails the build when either fails, since a template must not keep the preload, nor
     * count as built with writes that may not have reached the disk.
     */
    void restore(java.util.Set<String> requested) {
        restore(requested, "build");
    }

    /**
     * {@link #restore(java.util.Set)} for {@code work}, the word the step and its failure call
     * what wrote: {@code build}, or {@code update} for a template update's copy (#3207).
     */
    void restore(java.util.Set<String> requested, String work) {
        if (!dropped) return;
        BuildOutput.stepStart(format("Flushing the %s to disk", line(work)));
        incus.configUnset(container.name(), PRELOAD_KEY);
        dropped = false;
        // A new exec, so without the preload. In a container, syncfs on its root reaches the
        // pool's filesystem; in a VM, the guest kernel's sync ends in a flush of its disks.
        // A package the template asks for stays, though this build installed it first
        var remove = installed && !asksForLibrary(requested);
        // With the copy dnf kept of it: an update's cache is the template's own (#3207), never the
        // build's shared volume, left alone should a VM's unmount not have happened yet
        var script = (remove ? "rpm -e --quiet " + PACKAGE + " 2>/dev/null; mountpoint -q "
                + GuestProvisioning.DNF_CACHE_PATH + " || rm -f "
                + GuestProvisioning.DNF_CACHE_PATH + "/*/packages/" + PACKAGE + "-*.rpm; " : "")
                + (machineType == MachineType.VM ? "sync" : "sync -f /");
        container.sh(script).assertSuccess("Failed to flush the " + work + " to disk");
        BuildOutput.stepDone();
    }

    /** Take the preload off {@code instance}, which a failed build left on it, without failing. */
    static void clearPreload(IncusClient incus, InstanceName instance) {
        try {
            incus.configUnset(instance.value(), PRELOAD_KEY);
        } catch (RuntimeException e) {
            var shown = instance.shown();
            BuildOutput.warn(format("The instance %s still skips disk flushes in the"
                    + " commands isx runs in it, so a host crash can lose what they write.", shown),
                    format("'isx destroy %s' deletes it.", shown));
        }
    }
}
