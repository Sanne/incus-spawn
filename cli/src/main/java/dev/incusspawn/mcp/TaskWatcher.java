package dev.incusspawn.mcp;

import io.hyperfoil.tools.jjq.value.JqValue;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Tells a client that opted in ({@link #CAPABILITY}) whenever one of the session's tasks changes
 * state: {@code running}, {@code finished}, {@code lost}, {@code attached}, or {@code released}
 * (another session adopted its instance). It remembers what it last reported per task, and the
 * paths that learn a task's state at no extra cost feed it, so a transition is reported once
 * however it was seen. A poller fills in the rest: a round as soon as a task last reported running
 * ends ({@link TaskWait}), and every {@link #SLOW_EVERY} intervals of {@link #INTERVAL_MS} a slow
 * one, which also looks at finished agents (a person may join their conversation) and whether the
 * session still holds each instance: no process exit tells it either.
 *
 * <p>Nothing is polled or sent for a client that did not opt in: Claude Code would pay an exec
 * held in each instance for messages it drops.
 */
final class TaskWatcher {

    static final String CAPABILITY = "isx/task_changed";
    static final String METHOD = "notifications/isx/task_changed";
    static final String RUNNING = "running";
    static final String LOST = "lost";
    static final String RELEASED = "released";
    /** The states a person joining or leaving an agent's conversation moves between. */
    static final java.util.Set<String> ATTACHABLE = java.util.Set.of("finished", "attached");
    static final long INTERVAL_MS = 2000;
    static final int SLOW_EVERY = 5;

    /** {@code forgotten}: the tombstone {@link #forget} leaves, which no later reading replaces. */
    private record Reported(String state, int run, Integer exit, boolean forgotten) {
        Reported(String state, int run, Integer exit) {
            this(state, run, exit, false);
        }
    }

    static final int MAX_TOMBSTONES = 1024;

    private final Consumer<Boolean> poll;
    private final Waiter waiter;
    /**
     * What was last reported per task. A forgotten task keeps a tombstone (marked, since
     * {@code lost} is also an ordinary state a later run moves on from): a reading taken before
     * it, arriving after, would tell the client the session still has the task. Until
     * {@link #revive}d, or evicted once more than {@link #MAX_TOMBSTONES} tombstones accumulate.
     */
    private final Map<String, Reported> last = new LinkedHashMap<>();
    private int tombstoneCount;
    /** How many changes {@link #last} has taken: what tells the loop that a round got somewhere. */
    private long changes;
    private volatile BiConsumer<String, JqValue> sink;
    private volatile boolean enabled;
    private Thread poller;
    /** False in tests, which run each round themselves. */
    volatile boolean autoPoll = true;
    /** What the rounds are timed by, in nanoseconds. Moved in tests, which set it before {@link #start}. */
    LongSupplier clock = System::nanoTime;

    /** Waits until there may be something to report, true, or for {@code millis}, false. */
    interface Waiter {
        boolean untilOneEnds(long millis) throws InterruptedException;
    }

    /** {@code poll} runs one round; its argument says whether it is a slow one. {@code waiter} waits between them. */
    TaskWatcher(Consumer<Boolean> poll, Waiter waiter) {
        this.poll = poll;
        this.waiter = waiter;
    }

    /** Where notifications go: the method and its params. */
    void sendTo(BiConsumer<String, JqValue> sink) {
        this.sink = sink;
    }

    boolean enabled() {
        return enabled;
    }

    /** The client opted in: report from now on, and start polling. */
    synchronized void start() {
        if (enabled) return;
        enabled = true;
        if (autoPoll) poller = Thread.ofVirtual().name("isx-mcp-task-watch").start(this::loop);
    }

    synchronized void stop() {
        enabled = false;
        if (poller != null) poller.interrupt();
        poller = null;
    }

    /**
     * Run a round whenever a task ended, and a slow one every {@link #SLOW_EVERY} intervals, until
     * stopped; the first is slow, one interval after the start.
     */
    private void loop() {
        var interval = Duration.ofMillis(INTERVAL_MS).toNanos();
        var nextSlow = clock.getAsLong() + interval;
        var lastEarly = clock.getAsLong();
        // Whether the last early round changed nothing: a task that reads as ended and cannot be
        // reported (its round's exec failed, say) would end every wait at once, and must not spin.
        var stuck = false;
        while (enabled) {
            try {
                // Before the wait: a task_status may report the end first, and the round then has nothing left to say.
                var before = changes();
                var early = waiter.untilOneEnds(Math.max(0, (nextSlow - clock.getAsLong()) / 1_000_000L));
                if (early) {
                    if (stuck) Thread.sleep(Duration.ofNanos(Math.max(0, lastEarly + interval - clock.getAsLong())));
                    lastEarly = clock.getAsLong();
                }
                if (!enabled) return;
                var slow = clock.getAsLong() - nextSlow >= 0;
                try {
                    poll.accept(slow);
                } finally {
                    // From its end: one that waits out a silent instance may take longer than the intervals,
                    // and counted from its start the next would be due at once, for good.
                    if (slow) nextSlow = clock.getAsLong() + SLOW_EVERY * interval;
                }
                if (early) stuck = changes() == before;
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                McpLog.log("watching tasks: " + e.getMessage());
                lastEarly = clock.getAsLong();
                stuck = true;
            }
        }
    }

    private synchronized long changes() {
        return changes;
    }

    /** What was last reported for the task, or null if nothing has been. */
    synchronized String lastState(String taskId) {
        var r = last.get(taskId);
        return r == null ? null : r.state();
    }

    /**
     * The task was seen in {@code state}; reported if that differs from what was last reported.
     * {@code unknown} says nothing about the task and is never reported.
     */
    synchronized void observe(String taskId, String instance, int run, String state, Integer exit) {
        if (!enabled || "unknown".equals(state)) return;
        var was = last.get(taskId);
        if (was != null && was.forgotten()) return;
        // A run never starts again once it ended: a reading saying so came from before it did.
        if (was != null && (run < was.run()
                || run == was.run() && RUNNING.equals(state) && was.state() != null && !RUNNING.equals(was.state()))) {
            return;
        }
        var now = new Reported(state, run, exit);
        if (now.equals(last.put(taskId, now))) return;
        changes++;
        send(taskId, instance, now);
    }

    /**
     * Run {@code run} may have started or not: nothing is reported, but the task is polled until a
     * reading says, whatever was last reported of the run before.
     */
    synchronized void expect(String taskId, int run) {
        last.computeIfPresent(taskId, (k, r) -> r.forgotten() || r.run() >= run ? r : new Reported(null, run, null));
    }

    /**
     * The session no longer has the task: its instance is gone ({@link #LOST}, reported only if
     * it was running: a finished task lost nothing) or another session took it ({@link #RELEASED}).
     */
    synchronized void forget(String taskId, String instance, String reason) {
        if (!enabled) return;
        var was = last.remove(taskId);
        if (was != null && was.forgotten()) tombstoneCount--;
        var tombstone = new Reported(reason, was == null ? 0 : was.run(), null, true);
        last.put(taskId, tombstone);
        tombstoneCount++;
        changes++;
        evictOldestTombstones();
        if (was == null || was.forgotten()) return;
        if (RELEASED.equals(reason) || RUNNING.equals(was.state())) send(taskId, instance, tombstone);
    }

    /** The task is this session's again (its instance was adopted back): report it from now on. */
    synchronized void revive(String taskId) {
        // Keep only the run, as a floor: a reading of an earlier one, taken before the forget, is
        // still stale, but whatever the task does now is news (and with no state it is polled).
        last.computeIfPresent(taskId, (k, r) -> {
            if (r.forgotten()) tombstoneCount--;
            return new Reported(null, r.run(), null);
        });
    }

    private void evictOldestTombstones() {
        if (tombstoneCount <= MAX_TOMBSTONES) return;
        var it = last.entrySet().iterator();
        while (tombstoneCount > MAX_TOMBSTONES && it.hasNext()) {
            if (it.next().getValue().forgotten()) {
                it.remove();
                tombstoneCount--;
            }
        }
    }

    synchronized int trackedCount() {
        return last.size();
    }

    private void send(String taskId, String instance, Reported r) {
        var s = sink;
        if (s == null) return;
        var builder = io.hyperfoil.tools.jjq.value.JqObject.builder(5)
                .put("task_id", taskId)
                .put("instance", instance)
                .put("run", (long) r.run())
                .put("state", r.state());
        if (r.exit() != null) builder.put("exit_code", (long) r.exit());
        s.accept(METHOD, builder.build());
    }
}
