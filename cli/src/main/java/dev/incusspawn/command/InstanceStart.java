package dev.incusspawn.command;

import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tui.InstanceLockManager;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;

import java.time.Duration;

/**
 * Starting an existing instance for use without opening a shell: {@code isx start} and
 * {@code isx ssh-proxy --start} (#1720). It is {@code isx shell}'s preparation
 * ({@link InstancePrep#prepare}): the proxy check, the repairs, the start, and the per-start
 * secret and credential proofs, without which an agent in the instance would find its
 * placeholders empty. A bare Incus start would skip all of that.
 *
 * <p>Under the instance's {@code starting} lock, as {@code isx mcp}'s {@code start_instance}. A
 * caller that finds it taken (another connection starting it, a stop under way) waits for it, where
 * {@code start_instance} answers busy, and
 * then prepares the instance itself rather than taking {@code Running} for ready: an instance is
 * running before its start has delivered the proofs. A caller may pass a check of its own for after
 * such a wait, as {@code isx ssh-proxy --start} does: several connections an IDE opens at once then
 * each read the instance once more rather than prepare it again, one after another
 * (docs/dev/PERFORMANCE-NOTES.md "Parallel ssh-proxy connections to a stopped instance").
 */
public final class InstanceStart {

    /** How long a start waits for another isx process holding the instance. */
    static final Duration WAIT = Duration.ofMinutes(2);
    /** Each try costs about 0.1 ms, against the half poll a waiter loses on average after a start ends. */
    private static final Duration POLL = Duration.ofMillis(50);

    /** The preparation itself; {@link InstancePrep#prepare} but in tests. */
    @FunctionalInterface
    interface Preparer {
        void prepare(IncusClient incus, InstanceName name, Output out);

        /** {@code isx shell}'s: the preparation, then the GUI passthrough's health (#1720). */
        Preparer FOR_USE = (incus, name, out) -> {
            var prepared = InstancePrep.prepareWithInstance(incus, name, out);
            dev.incusspawn.lifecycle.GuiPassthrough.checkGuiHealth(prepared.instance(), name, out);
        };
    }

    /** Whether the holder this start waited for left the instance ready, so it needs no preparation. */
    @FunctionalInterface
    interface ReadyCheck {
        boolean ready(IncusClient incus, InstanceName name);
    }

    /**
     * What to do when another isx process holds an instance's lock: a command, the TUI or an
     * {@code isx mcp} session, while it starts, stops, restarts or destroys the instance, or the
     * TUI clears a mark an interrupted one left.
     */
    public static final String BUSY_ADVICE = "That process (an isx command, the TUI or an agent's isx mcp) is changing its state,"
            + " for example starting or stopping it. Try again when it is done.";

    private InstanceStart() {}

    /** {@code 2 minutes}, {@code 30 seconds}: how long a wait was, in the unit a person reads it in. */
    static String span(Duration wait) {
        var minutes = wait.toSeconds() >= 60 && wait.toSeconds() % 60 == 0;
        var n = minutes ? wait.toMinutes() : wait.toSeconds();
        return n + (minutes ? " minute" : " second") + (n == 1 ? "" : "s");
    }

    /**
     * Prepare {@code name} for use under its lock, waiting up to {@code wait} for another holder,
     * and saying once that it waits. Throws {@link InstancePrep.Refused} when the preparation
     * refuses or the lock stays taken.
     */
    static void start(IncusClient incus, InstanceLockManager locks, InstanceName name, Output out,
                      Preparer preparer, Duration wait) throws InterruptedException {
        start(incus, locks, name, out, preparer, null, wait);
    }

    /**
     * {@link #start(IncusClient, InstanceLockManager, InstanceName, Output, Preparer, Duration)}, asking
     * {@code readyAfterWait} first when it waited for another holder, and preparing the instance
     * only when that says it is not ready. A start that took the lock at once asks nothing, so it
     * repeats no read.
     */
    static void start(IncusClient incus, InstanceLockManager locks, InstanceName name, Output out,
                      Preparer preparer, ReadyCheck readyAfterWait, Duration wait) throws InterruptedException {
        var waited = new boolean[1];
        try (var held = lock(locks, name, Metadata.OP_STARTING, out, wait, waited)) {
            if (waited[0] && readyAfterWait != null && readyAfterWait.ready(incus, name)) return;
            preparer.prepare(incus, name, out);
        }
    }

    /**
     * The instance's lock for {@code operation}, waiting up to {@code wait} for another holder and
     * saying once that it waits; {@code isx stop} takes its lock the same way. Throws
     * {@link InstancePrep.Refused} when it stays taken.
     */
    static InstanceLockManager.LockHandle lock(InstanceLockManager locks, InstanceName name, String operation,
                                               Output out, Duration wait) throws InterruptedException {
        return lock(locks, name, operation, out, wait, new boolean[1]);
    }

    /** {@link #lock(InstanceLockManager, InstanceName, String, Output, Duration)}, setting {@code waited[0]} when it waited. */
    private static InstanceLockManager.LockHandle lock(InstanceLockManager locks, InstanceName name, String operation,
                                                       Output out, Duration wait, boolean[] waited) throws InterruptedException {
        var deadline = System.nanoTime() + wait.toNanos();
        var said = false;
        try {
            while (true) {
                var lock = locks.tryAcquire(name.value(), operation);
                if (lock.isPresent()) {
                    if (said) out.stepDone();
                    return lock.get();
                }
                if (System.nanoTime() >= deadline) {
                    throw new InstancePrep.Refused("'" + name + "' is still in use by another isx process after "
                            + span(wait) + ".\n" + BUSY_ADVICE, false);
                }
                if (!said) {
                    out.stepStart(TerminalText.format("Waiting for another isx process using %s", name));
                    said = true;
                    waited[0] = true;
                }
                Thread.sleep(POLL.toMillis());
            }
        } catch (InterruptedException | RuntimeException e) {
            // The wait ends with its ✗ however it ends, an interrupt included
            if (said) out.abandonStep();
            throw e;
        }
    }
}
