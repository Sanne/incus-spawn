package dev.incusspawn.tui;

import dev.incusspawn.util.UiThread;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Background work that runs at most once at a time, and the flag that says it runs (#3663).
 * <p>
 * It owns the flag so that no caller can leave it set: whatever ends the work, an {@link Error}
 * such as running out of memory included, or keeps it from starting, clears it. A flag left set
 * stops that work until the TUI is restarted. What the work failed with is the work's own to
 * report: nothing is caught here.
 */
final class InFlight {

    private final AtomicBoolean running = new AtomicBoolean();

    /** Whether the work runs now, or was handed to a runner that has not begun it. */
    boolean running() {
        return running.get();
    }

    /** {@link #start(Consumer, Runnable, Runnable)} with nothing to do after. */
    boolean start(Consumer<Runnable> runner, Runnable work) {
        return start(runner, work, () -> {});
    }

    /**
     * Hands {@code work} to {@code runner}, off the UI thread, unless it already runs: false then.
     * {@code after} follows once the flag is clear, however the work ended, so what it wakes sees
     * the work as over.
     */
    boolean start(Consumer<Runnable> runner, Runnable work, Runnable after) {
        if (!running.compareAndSet(false, true)) return false;
        try {
            runner.accept(UiThread.leaving(() -> {
                try {
                    work.run();
                } finally {
                    running.set(false);
                    after.run();
                }
            }));
        } catch (Throwable e) {
            // The runner could not start it
            running.set(false);
            throw e;
        }
        return true;
    }
}
