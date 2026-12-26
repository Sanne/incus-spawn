package dev.incusspawn.proxy;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Callers that wait for a listing numbered {@link InstanceRegistry#nextListing} or later, sharing
 * one worker job per registry. A worker blocked on a hung Incus is held until the listing answers,
 * so a job per refused request would hold one worker each and starve the pool that TLS handshakes,
 * cache disk work and the proxy's other blocking jobs share. Each caller's wait is bounded by a
 * Vert.x timer of its own, never by a worker.
 */
final class ListingWait {

    /**
     * One per registry: the waiters of a registry must share its job. Weak, so a registry replaced
     * or dropped by a test leaves nothing behind; nothing here holds the registry itself.
     */
    private static final Map<InstanceRegistry, ListingWait> BY_REGISTRY = Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * A caller, with the context it was refused on: the job ends on the loop of whoever started it,
     * so a waiter is answered back on its own, where its route's request lives. Its timer is
     * cancelled when the job answers it first.
     */
    private static final class Waiter {
        final long wanted;
        final Vertx vertx;
        final ProxyClock clock;
        final Context context;
        final Promise<Void> promise = Promise.promise();
        long timer;

        Waiter(long wanted, Vertx vertx, ProxyClock clock, Context context) {
            this.wanted = wanted;
            this.vertx = vertx;
            this.clock = clock;
            this.context = context;
        }

        /**
         * Goes on on its own context. Its timer is cancelled only when the listing answered it: a
         * job that could not run means Vert.x may be closing, where either one may be dropped, so
         * both stay armed and the first to run answers.
         */
        void answer(boolean listed) {
            if (listed) clock.cancelTimer(vertx, timer);
            context.runOnContext(v -> promise.tryComplete());
        }
    }

    private final List<Waiter> waiting = new ArrayList<>();
    /** Whether a worker job is running or about to; guarded by {@link #waiting}. */
    private boolean working;

    private ListingWait() {}

    /**
     * Completes once a listing numbered {@code wanted} or later has ended, listed or failed, or once
     * {@code timeoutMillis} have passed, whichever is first; it never fails. At most one worker job
     * runs for {@code registry} at a time, however many callers wait and however long Incus hangs.
     * {@code clock} sets each caller's timer.
     */
    static Future<Void> from(Vertx vertx, ProxyClock clock, InstanceRegistry registry, long wanted, long timeoutMillis) {
        if (registry.listedFrom(wanted)) return Future.succeededFuture();
        return BY_REGISTRY.computeIfAbsent(registry, r -> new ListingWait()).await(vertx, clock, registry, wanted, timeoutMillis);
    }

    private Future<Void> await(Vertx vertx, ProxyClock clock, InstanceRegistry registry, long wanted, long timeoutMillis) {
        var waiter = new Waiter(wanted, vertx, clock, vertx.getOrCreateContext());
        // Set on the caller's own context, so the timer answers it there; set before the waiter is
        // listed, so a job that answers it at once cancels it rather than leaving it to run out
        waiter.timer = clock.setTimer(vertx, timeoutMillis, id -> {
            synchronized (waiting) {
                waiting.remove(waiter);
            }
            waiter.promise.tryComplete();
        });
        boolean start;
        synchronized (waiting) {
            waiting.add(waiter);
            start = !working;
            working = true;
        }
        if (start) {
            work(vertx, registry);
        } else if (registry.listedFrom(wanted)) {
            // Its listing ended before the waiter was listed, and the job may be on a later one already
            boolean unanswered;
            synchronized (waiting) {
                unanswered = waiting.remove(waiter);
            }
            if (unanswered) waiter.answer(true);
        }
        return waiter.promise.future();
    }

    /**
     * One worker job, for the oldest listing any caller waits for, then another if one still waits:
     * each caller is answered as soon as its own listing ends, never held for a later one. So a job
     * whose callers all want the listing after the one under way ends with that one too: a caller
     * that joins meanwhile may wait for it ({@code MitmProxy.awaitListing}).
     */
    private void work(Vertx vertx, InstanceRegistry registry) {
        long wanted = Long.MAX_VALUE;
        synchronized (waiting) {
            for (var waiter : waiting) wanted = Math.min(wanted, waiter.wanted);
            if (wanted == Long.MAX_VALUE) {
                working = false;
                return;
            }
        }
        var oldest = wanted;
        vertx.executeBlocking(() -> {
            var next = oldest;
            // Read again: a caller may have joined, and its listing ended, before a worker was free.
            // One that joins after this lock is released checks by itself whether its listing ended
            synchronized (waiting) {
                for (var waiter : waiting) next = Math.min(next, waiter.wanted);
                var lastStarted = registry.nextListing() - 1;
                if (!registry.listedFrom(lastStarted)) next = Math.min(next, lastStarted);
            }
            registry.refreshFrom(next, CallerCheck.REFRESH_WAIT_MILLIS);
            return null;
        }, false).onComplete(job -> {
            var answered = new ArrayList<Waiter>();
            synchronized (waiting) {
                for (var it = waiting.iterator(); it.hasNext(); ) {
                    var waiter = it.next();
                    // A job that could not run (Vert.x closing, the pool refusing it) answers
                    // everyone now: another would fail the same way, and a closing Vert.x may
                    // never fire their timers
                    if (job.failed() || registry.listedFrom(waiter.wanted)) {
                        answered.add(waiter);
                        it.remove();
                    }
                }
                if (job.failed()) working = false;
            }
            for (var waiter : answered) waiter.answer(!job.failed());
            if (job.failed()) return;
            // A caller refused while this job's listing ran wants a later one; one whose own timer
            // has not ended yet, while Incus still hangs, keeps this job's place for the next
            work(vertx, registry);
        });
    }
}
