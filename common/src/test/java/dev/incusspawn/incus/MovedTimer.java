package dev.incusspawn.incus;

import dev.incusspawn.util.Eventually;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** A timer whose time only a test moves (#3788): a task runs, on the thread that moves it, once it is due. */
final class MovedTimer extends ScheduledThreadPoolExecutor {

    private record Task(Runnable command, long due) {}

    private final Map<ScheduledFuture<?>, Task> pending = new ConcurrentHashMap<>();
    private final AtomicInteger set = new AtomicInteger();
    private long now;

    MovedTimer() {
        super(1);
    }

    @Override
    public synchronized ScheduledFuture<?> schedule(Runnable command, long delay, TimeUnit unit) {
        // Never due in real time, so what it returns only says whether it was cancelled
        var future = super.schedule(() -> {}, 1, TimeUnit.DAYS);
        pending.put(future, new Task(command, now + unit.toNanos(delay)));
        set.incrementAndGet();
        return future;
    }

    /** How many tasks were ever set. */
    int timesSet() {
        return set.get();
    }

    /** Returns once more than {@code before} tasks were set, or after a while without. */
    void awaitSetSince(int before) {
        try {
            Eventually.holdsWithin(Duration.ofSeconds(5), () -> timesSet() > before);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * Moves time on by {@code by} and runs what is then due. Returns {@link #timesSet} as time moved, so a
     * task counted after that was set with the later time.
     */
    int advance(Duration by) {
        var due = new java.util.ArrayList<Runnable>();
        int setBefore;
        synchronized (this) {
            setBefore = set.get();
            now += by.toNanos();
            pending.forEach((future, task) -> {
                if (task.due() - now > 0) return;
                pending.remove(future);
                if (future.cancel(false)) due.add(task.command());
            });
        }
        due.forEach(Runnable::run);
        return setBefore;
    }

    @Override
    public void close() {
        shutdownNow();
    }
}
