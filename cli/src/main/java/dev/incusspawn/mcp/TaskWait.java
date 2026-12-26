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
 * block (no {@code waitpid}, a cancel under way, no slot left) is polled every {@link #POLL_MS}.
 *
 * <p>It only reads: what the session records of a task that ended comes from the status read that
 * follows, which also knows its exit code.
 */
final class TaskWait {

    /** How long an instance that could not block is left before it is asked again. */
    static final long POLL_MS = 2000;
    /** How long the instances asked last may take to answer once the wait is over. */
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

    private final Guest guest;
    private final Map<String, List<String>> byInstance;
    /** The blocked execs all of a session's waits may hold together. */
    private final Semaphore blocking;
    private final Semaphore polling = new Semaphore(Tasks.MAX_CONCURRENT_PROBES);
    private final long deadline;
    private final Map<String, String> states = new ConcurrentHashMap<>();
    private final Set<Hold> holds = ConcurrentHashMap.newKeySet();
    private final CountDownLatch over = new CountDownLatch(1);
    /** One count per instance: down once nothing it may still say is worth waiting for. */
    private final CountDownLatch settled;
    private volatile boolean cancelled;
    private volatile Throwable failure;

    TaskWait(Guest guest, Map<String, List<String>> byInstance, Semaphore blocking, long millis) {
        this.guest = guest;
        this.byInstance = byInstance;
        this.blocking = blocking;
        this.deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        this.settled = new CountDownLatch(byInstance.size());
    }

    /**
     * Wait until a task ended, the time is up, or {@link #end} or {@link #cancel} was called, with
     * {@code progress} run every {@link #POLL_MS} meanwhile. Returns each task's last known state.
     */
    Map<String, String> await(Runnable progress) throws InterruptedException {
        try {
            byInstance.forEach((instance, ids) -> Thread.ofVirtual().name("isx-mcp-wait-" + instance)
                    .start(() -> watch(instance, ids)));
            long left;
            while ((left = millisLeft()) > 0 && !over.await(Math.min(POLL_MS, left), TimeUnit.MILLISECONDS)) {
                progress.run();
            }
        } finally {
            end();
        }
        // Two tasks may have ended together, and with no time to wait nobody has answered yet.
        settled.await(ANSWER_GRACE_MS, TimeUnit.MILLISECONDS);
        if (failure instanceof Error error) throw error;
        if (failure instanceof RuntimeException e) throw e;
        var result = new java.util.HashMap<String, String>();
        byInstance.values().forEach(ids -> ids.forEach(id -> result.put(id, states.getOrDefault(id, UNKNOWN))));
        return result;
    }

    /** End the wait now: every blocked exec is told to stop, and what the instances then say still counts. */
    void end() {
        over.countDown();
        holds.forEach(Hold::release);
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
        var settledOnce = new java.util.concurrent.atomic.AtomicBoolean();
        Runnable settle = () -> {
            if (settledOnce.compareAndSet(false, true)) settled.countDown();
        };
        Consumer<Map<String, String>> reading = read -> {
            states.putAll(read);
            if (!read.containsValue(DONE)) return;
            settle.run();
            end();
        };
        try {
            do {
                if (cancelled) return;
                try {
                    ask(instance, ids, reading);
                } catch (RuntimeException e) {
                    var state = guest.failed(instance, e);
                    if (state == null) return;
                    var all = new java.util.HashMap<String, String>();
                    ids.forEach(id -> all.put(id, state));
                    reading.accept(all);
                }
            } while (!over.await(POLL_MS, TimeUnit.MILLISECONDS));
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
        if (!isOver() && blocking.tryAcquire()) {
            var hold = new Hold();
            holds.add(hold);
            try {
                // Ended since: end() may have gone through the holds before this one was there.
                if (isOver()) hold.release();
                guest.untilOneEnds(instance, ids, (int) Math.max(1, millisLeft() / 1000 + 1), hold, reading);
                return;
            } catch (RuntimeException e) {
                // An exec with a stdin is not tried again when it could not attach; a plain read is.
                if (isOver() && states.keySet().containsAll(ids)) return;
            } finally {
                hold.release();
                holds.remove(hold);
                blocking.release();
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
