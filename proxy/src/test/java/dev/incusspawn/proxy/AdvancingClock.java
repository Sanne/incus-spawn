package dev.incusspawn.proxy;

import dev.incusspawn.util.Eventually;
import io.vertx.core.Context;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * A {@link ProxyClock} that runs with the system clock and that a test moves forward (#3425).
 * {@link #advance} adds to every later monotonic reading and fires at once each timer it brings due,
 * on the context that set it, so a test waits out a backoff or a budget without the wall-clock wait.
 * Until a test advances it, it reads and fires as {@link ProxyClock#SYSTEM} does, so code that
 * shares it with real sockets still sees time pass.
 * A clock shared by a test class never moves back, so each test starts with {@link #forget}: an
 * advance then fires only the timers that test's code set, never one left by an earlier test, such
 * as an hour-long summary timer.
 */
final class AdvancingClock implements ProxyClock {

    /** A timer set through this clock: when it is due on this clock, and the delay the code asked for. */
    record Timer(Vertx vertx, Context context, long dueNanos, long delayMillis, Handler<Long> handler) {}

    private final AtomicLong offsetNanos = new AtomicLong();
    /** The longest wait for a listing that fires at once, moving the clock by its delay; 0 while none does. */
    private volatile long passesMillis;
    private final Map<Long, Timer> pending = new ConcurrentHashMap<>();
    /** Every timer set since the last {@link #forget}, fired or not. */
    private final List<Timer> set = new CopyOnWriteArrayList<>();

    @Override
    public long nanoTime() {
        return System.nanoTime() + offsetNanos.get();
    }

    /**
     * The real wall clock, which {@link #advance} does not move: the caches' confirmation times are
     * file times, which {@link VerifiedArtifactStore} compares with the real time.
     */
    @Override
    public Instant now() {
        return Instant.now(); // system clock: see above
    }

    /**
     * The wall clock in epoch milliseconds, moved by {@link #advance} as {@link #nanoTime} is: what
     * a test hands an {@link InstanceRegistry} as its clock, so a listing's age grows with the waits
     * this clock passes. Unlike {@link #now}, which the caches compare with file times.
     */
    long epochMillis() {
        return System.currentTimeMillis() + TimeUnit.NANOSECONDS.toMillis(offsetNanos.get()); // system clock: moved on by the offset
    }

    /**
     * From now on, a refused caller's wait for the next listing ({@link #setListingWait}) of up to
     * {@code longest} fires as soon as it is set, the clock moved forward by its delay, as if that
     * wait had passed at once (#3425): for a class that sends many refused proofs and does not check
     * how long each waits. Every other timer, and a longer wait, still runs in real time, or until
     * {@link #advance}. {@link #forget} ends it.
     */
    void passListingWaitsUpTo(Duration longest) {
        passesMillis = longest.toMillis();
    }

    @Override
    public long setTimer(Vertx vertx, long delayMillis, Handler<Long> handler) {
        var timer = new Timer(vertx, vertx.getOrCreateContext(),
                nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMillis), delayMillis, handler);
        long id = vertx.setTimer(delayMillis, fired -> {
            pending.remove(fired);
            handler.handle(fired);
        });
        pending.put(id, timer);
        set.add(timer);
        return id;
    }

    @Override
    public long setListingWait(Vertx vertx, long delayMillis, Handler<Long> handler) {
        var id = setTimer(vertx, delayMillis, handler);
        if (delayMillis <= passesMillis) advance(Duration.ofMillis(delayMillis));
        return id;
    }

    @Override
    public boolean cancelTimer(Vertx vertx, long id) {
        pending.remove(id);
        return vertx.cancelTimer(id);
    }

    /**
     * Leaves every timer set so far to the system clock alone: {@link #advance} no longer fires it,
     * and ends {@link #passListingWaitsUpTo}. A test sharing this clock with earlier ones calls it first.
     */
    void forget() {
        passesMillis = 0;
        pending.clear();
        set.clear();
    }

    /**
     * Moves time forward by {@code by}, and fires every timer then due, earliest first.
     * A timer the code cancelled, or that fired already, is not fired again: Vert.x's
     * {@code cancelTimer} answers whether it was still pending.
     * Returns once those timers' handlers have run (#3947): a handler still running when the next
     * advance came could read the time before it and set its next timer after it, late by that whole
     * advance. Called on a Vert.x context it does not wait, since a handler may need that same thread.
     */
    void advance(Duration by) {
        offsetNanos.addAndGet(by.toNanos());
        var now = nanoTime();
        var fired = new ArrayList<CompletableFuture<Void>>();
        pending.entrySet().stream()
                .filter(e -> e.getValue().dueNanos() - now <= 0)
                .sorted(Comparator.comparingLong(e -> e.getValue().dueNanos()))
                .toList()
                .forEach(e -> {
                    var id = e.getKey();
                    var timer = e.getValue();
                    if (pending.remove(id, timer) && timer.vertx().cancelTimer(id)) {
                        var ran = new CompletableFuture<Void>();
                        fired.add(ran);
                        timer.context().runOnContext(v -> {
                            try {
                                timer.handler().handle(id);
                            } finally {
                                ran.complete(null);
                            }
                        });
                    }
                });
        if (Vertx.currentContext() != null) return;
        CompletableFuture.allOf(fired.toArray(CompletableFuture[]::new)).orTimeout(10, TimeUnit.SECONDS).join();
    }

    /** Whether {@code timer} asked for {@code delay}, or up to a second less, as a wait counted from an earlier start does. */
    private static boolean asked(Timer timer, Duration delay) {
        return timer.delayMillis() <= delay.toMillis() && timer.delayMillis() > delay.toMillis() - 1_000;
    }

    /** Whether a pending timer asked for {@code delay}, or up to a second less. */
    boolean waits(Duration delay) {
        return pending.values().stream().anyMatch(t -> asked(t, delay));
    }

    /**
     * Moves time just past the earliest pending timer that asked for {@code delay}, or up to a
     * second less, so it fires; false, with time left as it was, when none is pending.
     */
    boolean advanceIfWaiting(Duration delay) {
        return advanceIfWaiting(t -> asked(t, delay));
    }

    private boolean advanceIfWaiting(java.util.function.Predicate<Timer> asked) {
        var now = nanoTime();
        var left = pending.values().stream().filter(asked).mapToLong(t -> t.dueNanos() - now).min();
        if (left.isEmpty()) return false;
        advance(Duration.ofNanos(Math.max(0, left.getAsLong())).plusMillis(1));
        return true;
    }

    /**
     * Waits until the code has set a timer of {@code delay}, which says it is waiting, then moves
     * time just past it, so it fires. A timer is matched by the delay it asked for, never by the
     * time it has left, which real time shortens.
     */
    void advancePastTimer(String what, Duration delay) throws Exception {
        Eventually.await(what, () -> advanceIfWaiting(delay));
    }

    /**
     * As {@link #advancePastTimer}, but moves time only while {@code state} holds, read on the event
     * loop of the code that set the timer (#3918). What changes that state on the same loop comes
     * wholly before the move, or after it, when the time it reads is already the later one: never
     * between the two, where the code would count the whole move as passed in the new state.
     */
    void advancePastTimerWhile(String what, Duration delay, BooleanSupplier state) throws Exception {
        Eventually.await(what, () -> {
            var timer = pending.values().stream().filter(t -> asked(t, delay)).findFirst();
            if (timer.isEmpty()) return false;
            var moved = new CompletableFuture<Boolean>();
            timer.get().context().runOnContext(v -> moved.complete(state.getAsBoolean() && advanceIfWaiting(delay)));
            return moved.get(10, TimeUnit.SECONDS);
        });
    }

    /**
     * As {@link #advancePastTimer}, for a timer that asked for anything from {@code shortest} to
     * {@code longest}: a deadline counted from before a wait this clock may or may not have passed.
     */
    void advancePastTimerBetween(String what, Duration shortest, Duration longest) throws Exception {
        Eventually.await(what, () -> advanceIfWaiting(
                t -> t.delayMillis() >= shortest.toMillis() && t.delayMillis() <= longest.toMillis()));
    }

    /**
     * When each timer set since the last {@link #forget} that asked for {@code from} to {@code to}
     * is due on this clock, earliest first, whether it fired or not.
     */
    List<Long> dueTimes(Duration from, Duration to) {
        return set.stream().filter(t -> t.delayMillis() >= from.toMillis() && t.delayMillis() <= to.toMillis())
                .map(Timer::dueNanos).sorted().toList();
    }
}
