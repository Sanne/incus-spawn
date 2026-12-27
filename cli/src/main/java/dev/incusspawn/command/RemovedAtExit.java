package dev.incusspawn.command;

import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;

import java.time.Duration;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.lines;

/**
 * Something isx makes in Incus and removes when it exits before the work is done: Ctrl+C, SIGTERM
 * and a closed terminal end the JVM without running a {@code finally}, so an exit hook does it.
 *
 * <p>The hook runs beside the thread doing the work, whose requests may still be under way, so it
 * tries again when that thread undid a step. {@link #release} settles which of the two has the
 * thing before the work goes past the point where an exit may remove it.
 */
abstract class RemovedAtExit implements AutoCloseable {

    /** How long the exit waits for the removal: a wedged Incus must not hold it longer. */
    static final Duration LIMIT = Duration.ofSeconds(30);
    private static final Duration RETRY_PAUSE = Duration.ofMillis(500);

    /** How the exit hook is registered: the JVM's, or a test's recorder. */
    interface ExitHooks {
        /** Throws {@link IllegalStateException} once the JVM is shutting down. */
        void add(Thread hook);
    }

    /** That isx is exiting, so the work stops: nothing went wrong, and the hook has said what it does. */
    static final class Exiting extends IllegalStateException {
        Exiting() {
            super("isx is exiting");
        }
    }

    /** Why {@link #attempt} leaves what was made alone for good: another pass would find the same, so none is made. */
    static final class LeftAlone extends IllegalStateException {
        LeftAlone(String why) {
            super(why);
        }
    }

    static ExitHooks exitHooks = hook -> Runtime.getRuntime().addShutdownHook(hook);

    /** What is removed, as the last warning names it. */
    private final TerminalText shown;
    private final String threadName;
    private final Thread hook;
    /** Set before the hook waits for this object's monitor, so the work goes no further meanwhile. */
    private volatile boolean exiting;
    /** The hook has nothing to remove any more. Guarded by this. */
    private boolean released;
    /** What silences the work's thread once the hook removes the thing under it. Guarded by this. */
    private BuildOutput.Binding silenced;

    RemovedAtExit(TerminalText shown, String threadName) {
        this.shown = shown;
        this.threadName = threadName;
        this.hook = Thread.ofPlatform().name(threadName).unstarted(this::removeAtExit);
    }

    /**
     * Registers the exit hook, before anything is made.
     *
     * @throws Exiting if isx is already exiting: no hook would remove it
     */
    final void register() {
        try {
            exitHooks.add(hook);
        } catch (IllegalStateException shuttingDown) {
            throw new Exiting();
        }
    }

    // ── what each kind says and does; called holding this object's monitor ──

    /** Whether there is anything to remove. */
    abstract boolean made();

    /** Says that isx was interrupted, and what it removes. */
    abstract void sayRemoving(Output out);

    /**
     * One pass over what was made.
     *
     * @return why it may still be there; null once it is gone
     */
    abstract RuntimeException attempt();

    /** Says that all of it is gone. */
    void sayRemoved(Output out) {}

    /** Warns that it may still be there because of {@code why}, and how to remove it. Called without the monitor too. */
    abstract void warnLeft(Output out, TerminalText why);

    // ── the hook and the work ────────────────────────────────────────────────

    /**
     * Takes the thing from the hook, for the work to go on with.
     *
     * @throws Exiting if isx is exiting: the hook removes it
     */
    synchronized void release() {
        requireNotExiting();
        released = true;
    }

    /**
     * Ends the hook's part, once the work's thread has dealt with the thing itself. An exit that
     * begins after this took the thing leaves it, and one before it has the thing: decided under
     * the monitor, so never neither.
     *
     * @throws Exiting if the hook has it, once the hook is done, so the work does not go on
     */
    @Override
    public void close() {
        boolean hookHasIt;
        synchronized (this) {
            hookHasIt = exiting;
            if (!hookHasIt) released = true;
        }
        if (hookHasIt) {
            // Its removal may not have the monitor yet, so not released here
            awaitHook();
            synchronized (this) {
                released = true;
                if (silenced != null) silenced.close();
                silenced = null;
            }
            throw new Exiting();
        }
        try {
            Runtime.getRuntime().removeShutdownHook(hook);
        } catch (IllegalStateException shuttingDown) {
            // The hooks run already: this one finds nothing left to do
        }
    }

    /** Waits for the hook, which {@link #LIMIT} bounds. */
    private void awaitHook() {
        try {
            hook.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    final void requireNotExiting() {
        if (exiting) throw new Exiting();
    }

    /** The hook: removes the thing on a thread of its own, so that {@link #LIMIT} bounds every step. */
    private void removeAtExit() {
        exiting = true;
        // Itself, not whatever is bound later: the removal silences that
        var out = BuildOutput.current();
        var removal = Thread.ofPlatform().daemon().name(threadName + "-removal").start(() -> remove(out));
        try {
            if (removal.join(LIMIT)) return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        warnLeft(out, format("isx is exiting before it could delete %s.", shown));
    }

    private synchronized void remove(Output out) {
        if (released || !made()) return;
        // Every step the work's thread still tries now fails on what is removed under it
        out.abandonStep();
        silenced = BuildOutput.bind(Output.diagnosticsTo(ignored -> {}));
        sayRemoving(out);
        long deadline = System.nanoTime() + LIMIT.toNanos();
        while (true) {
            RuntimeException failure;
            try {
                failure = attempt();
            } catch (RuntimeException e) {
                failure = e;
            }
            if (failure == null) {
                sayRemoved(out);
                return;
            }
            if (failure instanceof LeftAlone || System.nanoTime() - deadline + RETRY_PAUSE.toNanos() * 2 > 0) {
                warnLeft(out, format("Could not delete %s: %s", shown, lines(BaseCommand.failure(failure))));
                return;
            }
            try {
                Thread.sleep(RETRY_PAUSE);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }
}
