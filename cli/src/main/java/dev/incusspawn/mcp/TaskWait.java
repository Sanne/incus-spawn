package dev.incusspawn.mcp;

import java.io.InputStream;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * One wait until any of several tasks ends (#3745). Each instance gets one exec that blocks in the
 * guest until one of its tasks ends, and the first to end ends the others. An instance that cannot
 * block (no {@code waitpid}, a cancel under way, no slot left, silent since an earlier wait) is
 * polled every {@link #POLL_MS}.
 *
 * <p>It only reads: what the session records of a task that ended comes from the status read that
 * follows, which also knows its exit code.
 */
final class TaskWait {

    /** How long an instance that could not block is left before it is asked again. */
    static final long POLL_MS = 2000;
    /**
     * How long the other instances may take to answer once a task ended: one that does not answer
     * holds up that news for no longer. When the time ran out instead there is no news to hold up,
     * and they get {@link Tasks#READ_LIMIT}, as long as any read of task states.
     */
    static final long ANSWER_GRACE_MS = 5000;

    static final String DONE = "done";
    static final String UNKNOWN = "unknown";

    /** What a wait asks of the instances. States are {@code running}, {@link #DONE} or {@link #UNKNOWN}. */
    interface Guest {
        /**
         * Read the tasks' states, and if all run, block until one ends, {@code seconds} have
         * passed or {@code hold} is released, and read them again. Each reading is handed over
         * as it arrives.
         */
        void untilOneEnds(String instance, List<String> ids, int seconds, Hold hold, Consumer<Map<String, String>> reading);

        /** Read the tasks' states once. */
        Map<String, String> states(String instance, List<String> ids);

        /**
         * The instance could not be asked: the state all its tasks then have, or null to leave it
         * alone for the rest of the wait. Throwing ends the wait with that failure.
         */
        String failed(String instance, RuntimeException e);
    }

    /**
     * The stdin of an exec that blocks: it carries nothing, and its end is what tells the guest to
     * stop. It also ends when this process does, so no blocked command outlives isx.
     */
    static final class Hold extends InputStream {
        private final CountDownLatch released = new CountDownLatch(1);

        void release() {
            released.countDown();
        }

        @Override
        public int read() {
            try {
                released.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return -1;
        }
    }

    /** The blocked execs all of a session's waits may hold together. */
    static final class Slots {
        final Semaphore free;
        /**
         * Execs of waits that are over whose instance did not answer, with that instance. A paused
         * guest does not see its stdin end, so its exec keeps its slot until its time limit: until
         * then the instance is polled, or each new wait would take one more slot for it.
         */
        private final Map<Hold, String> silent = new ConcurrentHashMap<>();

        Slots(int count) {
            free = new Semaphore(count);
        }

        private boolean tryAcquire(String instance) {
            return !silent.containsValue(instance) && free.tryAcquire();
        }
    }

    private final Guest guest;
    private final Map<String, List<String>> byInstance;
    private final Slots blocking;
    private final Semaphore polling = new Semaphore(Tasks.MAX_CONCURRENT_PROBES);
    private final long deadline;
    private final Map<String, String> states = new ConcurrentHashMap<>();
    /** The instances whose newest question was answered, a failure other than a timeout included. */
    private final Set<String> answered = ConcurrentHashMap.newKeySet();
    /** What holds each blocked exec still open, with its instance. */
    private final Map<Hold, String> holds = new ConcurrentHashMap<>();
    private final CountDownLatch over = new CountDownLatch(1);
    /** One count per instance: down once nothing it may still say is worth waiting for. */
    private final CountDownLatch settled;
    private final Set<String> settledInstances = ConcurrentHashMap.newKeySet();
    /** Shortened in tests. */
    long answerGraceMs = ANSWER_GRACE_MS;
    private volatile boolean cancelled;
    private volatile Throwable failure;

    TaskWait(Guest guest, Map<String, List<String>> byInstance, Slots blocking, long millis) {
        this.guest = guest;
        this.byInstance = byInstance;
        this.blocking = blocking;
        this.deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        this.settled = new CountDownLatch(byInstance.size());
    }

    /**
     * Wait until a task ended, the time is up, or {@link #end} or {@link #cancel} was called, with
     * {@code progress} run every {@link #POLL_MS} meanwhile. Returns each task's last known state,
     * {@link #UNKNOWN} in an instance that did not answer when it was last asked ({@link #answered}).
     */
    Map<String, String> await(Runnable progress) throws InterruptedException {
        var ended = false;
        try {
            byInstance.forEach((instance, ids) -> Thread.ofVirtual().name("isx-mcp-wait-" + instance)
                    .start(() -> watch(instance, ids)));
            long left;
            while ((left = millisLeft()) > 0 && !(ended = over.await(Math.min(POLL_MS, left), TimeUnit.MILLISECONDS))) {
                progress.run();
            }
        } finally {
            end();
        }
        // Two tasks may have ended together, and with no time to wait nobody has answered yet.
        settled.await(ended ? answerGraceMs : Tasks.READ_LIMIT.toMillis(), TimeUnit.MILLISECONDS);
        answered.retainAll(settledInstances);
        holds.forEach((hold, instance) -> {
            if (settledInstances.contains(instance)) return;
            blocking.silent.put(hold, instance);
            // Its exec returned meanwhile: ask() may have looked before the line above.
            if (!holds.containsKey(hold)) blocking.silent.remove(hold);
        });
        if (failure instanceof Error error) throw error;
        if (failure instanceof RuntimeException e) throw e;
        var result = new java.util.HashMap<String, String>();
        byInstance.forEach((instance, ids) -> ids.forEach(id ->
                result.put(id, answered(instance) ? states.getOrDefault(id, UNKNOWN) : UNKNOWN)));
        return result;
    }

    /** Whether {@code instance} answered when it was last asked, in time. */
    boolean answered(String instance) {
        return answered.contains(instance);
    }

    /** End the wait now: every blocked exec is told to stop, and what the instances then say still counts. */
    void end() {
        over.countDown();
        holds.keySet().forEach(Hold::release);
    }

    /** {@link #end}, without waiting for what the instances say. */
    void cancel() {
        cancelled = true;
        end();
        for (var i = settled.getCount(); i > 0; i--) settled.countDown();
    }

    private boolean isOver() {
        return over.getCount() == 0;
    }

    private long millisLeft() {
        return TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
    }

    /** One instance's part of the wait. */
    private void watch(String instance, List<String> ids) {
        Runnable settle = () -> {
            if (settledInstances.add(instance)) settled.countDown();
        };
        Consumer<Map<String, String>> reading = read -> {
            states.putAll(read);
            answered.add(instance);
            if (read.containsValue(DONE)) end();
            // Once the wait is over any reading is the answer: a slow guest may take as long again for its next.
            if (isOver()) settle.run();
        };
        try {
            for (var last = false; !cancelled; ) {
                try {
                    ask(instance, ids, reading);
                } catch (RuntimeException e) {
                    var state = guest.failed(instance, e);
                    if (state == null) return;
                    var all = new java.util.HashMap<String, String>();
                    ids.forEach(id -> all.put(id, state));
                    if (DONE.equals(state)) {
                        // One that is gone did not answer either, but its tasks are known to be over.
                        reading.accept(all);
                    } else {
                        states.putAll(all);
                        if (Tasks.timedOut(e)) answered.remove(instance);
                        else answered.add(instance);
                    }
                }
                if (last || isOver()) return;
                if (!over.await(POLL_MS, TimeUnit.MILLISECONDS)) continue;
                // The time ran out in the pause: a task may have ended in it, so its states are read once more.
                if (millisLeft() > 0) return;
                last = true;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (RuntimeException | Error e) {
            failure = e;
            end();
        } finally {
            settle.run();
        }
    }

    /** Block in the instance if a slot is free and the wait goes on, else read its states once. */
    private void ask(String instance, List<String> ids, Consumer<Map<String, String>> reading) throws InterruptedException {
        if (!isOver() && blocking.tryAcquire(instance)) {
            var hold = new Hold();
            holds.put(hold, instance);
            try {
                // Ended since: end() may have gone through the holds before this one was there.
                if (isOver()) hold.release();
                guest.untilOneEnds(instance, ids, (int) Math.max(1, millisLeft() / 1000 + 1), hold, reading);
                return;
            } catch (RuntimeException e) {
                // It gave its last answer before it failed.
                if (settledInstances.contains(instance)) return;
                // Past the wait's end by more than anyone waits for an answer.
                if (isOver() && Tasks.timedOut(e)) {
                    answered.remove(instance);
                    return;
                }
                // An exec with a stdin is not tried again when it could not attach; a plain read is. So is one
                // that failed as the wait ended: what it said before it blocked may be long out of date.
            } finally {
                hold.release();
                holds.remove(hold);
                blocking.silent.remove(hold);
                blocking.free.release();
            }
        }
        polling.acquire();
        try {
            if (!cancelled) reading.accept(guest.states(instance, ids));
        } finally {
            polling.release();
        }
    }
}
