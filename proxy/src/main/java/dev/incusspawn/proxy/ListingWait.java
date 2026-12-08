package dev.incusspawn.proxy;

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
 * so a job per refused request would hold one worker each and starve the pool that DNS lookups,
 * cache disk work and the proxy's other blocking jobs share. Each caller's wait is bounded by a
 * Vert.x timer of its own, never by a worker.
 */
final class ListingWait {

    /**
     * One per registry: the waiters of a registry must share its job. Weak, so a registry replaced
     * or dropped by a test leaves nothing behind; nothing here holds the registry itself.
     */
    private static final Map<InstanceRegistry, ListingWait> BY_REGISTRY = Collections.synchronizedMap(new WeakHashMap<>());

    private record Waiter(long wanted, Promise<Void> promise) {}

    private final List<Waiter> waiting = new ArrayList<>();
    /** Whether a worker job is running or about to; guarded by {@link #waiting}. */
    private boolean working;

    private ListingWait() {}

    /**
     * Completes once a listing numbered {@code wanted} or later has ended, listed or failed, or once
     * {@code timeoutMillis} have passed, whichever is first; it never fails. At most one worker job
     * runs for {@code registry} at a time, however many callers wait and however long Incus hangs.
     */
    static Future<Void> from(Vertx vertx, InstanceRegistry registry, long wanted, long timeoutMillis) {
        if (registry.listedFrom(wanted)) return Future.succeededFuture();
        return BY_REGISTRY.computeIfAbsent(registry, r -> new ListingWait()).await(vertx, registry, wanted, timeoutMillis);
    }

    private Future<Void> await(Vertx vertx, InstanceRegistry registry, long wanted, long timeoutMillis) {
        var waiter = new Waiter(wanted, Promise.promise());
        boolean start;
        synchronized (waiting) {
            waiting.add(waiter);
            start = !working;
            working = true;
        }
        vertx.setTimer(timeoutMillis, id -> {
            synchronized (waiting) {
                waiting.remove(waiter);
            }
            waiter.promise().tryComplete();
        });
        if (start) work(vertx, registry);
        return waiter.promise().future();
    }

    /** One worker job, for the newest listing any caller waits for, then another if one still waits. */
    private void work(Vertx vertx, InstanceRegistry registry) {
        long wanted = 0;
        synchronized (waiting) {
            for (var waiter : waiting) wanted = Math.max(wanted, waiter.wanted());
            if (wanted == 0) {
                working = false;
                return;
            }
        }
        var newest = wanted;
        vertx.executeBlocking(() -> {
            registry.refreshFrom(newest, CallerCheck.REFRESH_WAIT_MILLIS);
            return null;
        }, false).onComplete(ignored -> {
            var answered = new ArrayList<Waiter>();
            synchronized (waiting) {
                for (var it = waiting.iterator(); it.hasNext(); ) {
                    var waiter = it.next();
                    if (registry.listedFrom(waiter.wanted())) {
                        answered.add(waiter);
                        it.remove();
                    }
                }
            }
            for (var waiter : answered) waiter.promise().tryComplete();
            // A caller refused while this job's listing ran wants a later one; one whose own timer
            // has not ended yet, while Incus still hangs, keeps this job's place for the next
            work(vertx, registry);
        });
    }
}
