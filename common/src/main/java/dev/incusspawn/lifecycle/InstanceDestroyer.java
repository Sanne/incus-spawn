package dev.incusspawn.lifecycle;

import io.hyperfoil.tools.jjq.value.JqValue;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Output;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.proxy.ProxyService;

import java.util.List;
import java.util.Optional;
import java.util.function.Predicate;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;

/**
 * Deleting an instance and everything isx set up for it on the host. The caller holds the
 * instance's lock ({@code InstanceLockManager}). {@code isx destroy}, its bulk variants and
 * {@code isx mcp}'s {@code destroy_instance} delete through {@link #deleteHeld}; the {@code isx mcp}
 * orphan sweep, which must not delete what an adoption took meanwhile, through
 * {@link #deleteHeldIf}. The TUI, which refreshes its view between marking and deleting, does
 * the same steps itself and calls {@link #refreshProxy()} after.
 */
public final class InstanceDestroyer {

    private InstanceDestroyer() {}

    /**
     * Mark the instance as being deleted, delete it and remove its host integration. On failure
     * the pending-operation mark is cleared again and the exception propagates. Does not signal
     * the proxy: a caller deleting several instances calls {@link #refreshProxy()} once after.
     * Returns the host tools it was removed from, for the caller to say after its step
     * ({@link #saidRemoved}).
     */
    public static List<String> deleteHeld(IncusClient incus, InstanceName name) {
        incus.setPendingOperation(name.value(), Metadata.OP_DELETING);
        return deleteMarked(incus, name, null);
    }

    /**
     * Say which host tools an instance was removed from, under a block whose header already names
     * the instance: each tool gets an {@code ok} line after the delete step ends.
     */
    public static void saidRemoved(List<String> removedFrom, Output out) {
        for (var tool : removedFrom) out.ok(format("Removed from %s", line(tool)));
    }

    /**
     * Say which host tools an instance was removed from under a per-instance live step (such as a
     * bulk destroy): each tool sits as a {@code stepNote} nested under that step.
     */
    public static void saidRemovedUnderStep(List<String> removedFrom, Output out) {
        for (var tool : removedFrom) out.stepNote(format("Removed from %s", line(tool)));
    }

    /**
     * Say which host tools {@code name} was removed from under a block that covers several
     * instances without per-instance steps (such as {@code isx vm reset}).
     */
    public static void saidRemoved(InstanceName name, List<String> removedFrom, Output out) {
        var shown = name.shown();
        for (var tool : removedFrom) out.ok(format("Removed %s from %s", shown, line(tool)));
    }

    /**
     * {@link #deleteHeld}, but only if {@code stillWanted} holds for the instance (its config, status) as
     * read <em>after</em> the {@link Metadata#OP_DELETING} mark is written: a writer that
     * changes the instance before the mark is seen here, and one that reads the mark after
     * writing sees it. Otherwise the mark is taken back and nothing is deleted. The mark is
     * written strictly -- one that did not land could not be seen, so a mark Incus refuses,
     * as it does for an instance already gone, throws. A failed read takes the mark back and
     * fails the delete; so does taking it back, strictly, since a mark left behind would leave
     * the instance busy for good. Returns empty when the instance was not deleted, else the
     * host tools it was removed from, as {@link #deleteHeld} does.
     */
    public static Optional<List<String>> deleteHeldIf(IncusClient incus, InstanceName name, Predicate<JqValue> stillWanted) {
        var instance = markIfRead(incus, name.value(), Metadata.OP_DELETING, stillWanted);
        if (instance == null) return Optional.empty();
        return Optional.of(deleteMarked(incus, name, instance));
    }

    /**
     * Mark the instance with {@code operation}, strictly, then read it and test {@code stillWanted}:
     * true leaves the mark for the caller to act under and clear; false (or an instance gone)
     * takes it back strictly and returns false. A failed read takes the mark back and throws.
     * The guard {@link #deleteHeldIf} and the {@code isx mcp} orphan sweep's stop share.
     */
    public static boolean markIf(IncusClient incus, String name, String operation, Predicate<JqValue> stillWanted) {
        return markIfRead(incus, name, operation, stillWanted) != null;
    }

    private static JqValue markIfRead(IncusClient incus, String name, String operation, Predicate<JqValue> stillWanted) {
        incus.configSet(name, Metadata.PENDING_OP, operation);
        JqValue instance;
        boolean wanted;
        try {
            instance = incus.instanceMetadataOrThrow(name);
            if (instance == null) return null;
            wanted = stillWanted.test(instance);
        } catch (RuntimeException e) {
            incus.clearPendingOperation(name);
            throw e;
        }
        if (!wanted) {
            incus.configUnset(name, Metadata.PENDING_OP);
            return null;
        }
        return instance;
    }

    /**
     * Stop the instance under the {@link Metadata#OP_STOPPING} mark if {@code stillWanted} holds once
     * it is marked ({@link #markIf}), clearing the mark after; the caller holds the instance's lock.
     * {@code beforeStop} runs under the mark first, and {@code onFailure} after a stop that failed,
     * before the mark is cleared and the failure rethrown. Returns whether it stopped: {@code isx
     * stop} and {@code isx mcp}'s stop of a held instance share it.
     */
    public static boolean stopMarkedIf(IncusClient incus, String name, Predicate<JqValue> stillWanted,
                                       Runnable beforeStop, Runnable onFailure) {
        if (!markIf(incus, name, Metadata.OP_STOPPING, stillWanted)) return false;
        try {
            beforeStop.run();
            incus.stop(name);
        } catch (RuntimeException e) {
            onFailure.run();
            incus.clearPendingOperation(name);
            throw e;
        }
        incus.configUnset(name, Metadata.PENDING_OP);
        return true;
    }

    /**
     * {@link #stopMarkedIf} without asking the guest to shut down, for {@code isx stop --force}, which
     * a person asks for (#3902). The mark is only tried: after a shutdown the guest did not finish,
     * Incus keeps that stop open and refuses every config write until the instance has stopped, but
     * still takes a forced stop. The mark that shutdown left behind is cleared once this one is done.
     * So an instance already gone is not refused by the mark, but throws at the read. That shutdown may
     * also end while this one is asked for, which Incus answers as a failure: stopped is what was wanted.
     */
    public static boolean forceStopIf(IncusClient incus, String name, Predicate<JqValue> stillWanted,
                                      Runnable beforeStop, Runnable onFailure) {
        incus.setPendingOperation(name, Metadata.OP_STOPPING);
        try {
            var instance = incus.instanceMetadataOrThrow(name);
            if (instance == null) throw new IncusException("it no longer exists");
            if (!stillWanted.test(instance)) {
                incus.clearPendingOperation(name);
                return false;
            }
            beforeStop.run();
            try {
                incus.forceStop(name);
            } catch (RuntimeException e) {
                if (!isStopped(incus, name)) {
                    onFailure.run();
                    throw e;
                }
            }
        } catch (RuntimeException e) {
            incus.clearPendingOperation(name);
            throw e;
        }
        try {
            incus.configUnset(name, Metadata.PENDING_OP);
        } catch (RuntimeException e) {
            // It did stop, so no failure; but isx mcp takes a marked instance for busy
            BuildOutput.bound().warn(format("%s stopped, but isx still has it marked as stopping", line(name)),
                    format("Run 'isx stop --force %s' again to clear the mark.", line(name)));
        }
        return true;
    }

    /** Whether the instance is stopped; false when it cannot be read. */
    private static boolean isStopped(IncusClient incus, String name) {
        try {
            var instance = incus.instanceMetadataOrThrow(name);
            return instance != null && "Stopped".equals(instance.path("status").asText(""));
        } catch (RuntimeException unread) {
            return false;
        }
    }

    private static List<String> deleteMarked(IncusClient incus, InstanceName name, JqValue meta) {
        try {
            incus.delete(name.value(), true, meta);
            return InstanceLifecycle.removeHostIntegration(name, BuildOutput.bound());
        } catch (RuntimeException e) {
            incus.clearPendingOperation(name.value());
            throw e;
        }
    }

    /**
     * The freed static IP is the lowest free address, so the next branch usually reuses it.
     * Until the proxy re-reads the instance list, that address still maps to the deleted
     * instance -- and the new one would inherit its credential account. Tell the proxy now
     * rather than leaving a window.
     */
    public static void refreshProxy() {
        ProxyService.signalAccountRefresh();
    }
}
