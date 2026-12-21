package dev.incusspawn.proxy;

import io.vertx.core.Handler;
import io.vertx.core.Vertx;

import java.time.Instant;

/**
 * Where the proxy's time-dependent code reads the time and sets its timers (#3425).
 * Backoffs, {@code Retry-After} waits, stall budgets and retry loops ask it rather than
 * {@code System.nanoTime()} or {@code vertx.setTimer}, so a test moves time forward instead of
 * waiting it out. Production uses {@link #SYSTEM}; {@code ClockGateTest} keeps the classes that moved
 * to it from reading the system clock directly.
 */
interface ProxyClock {

    /** A monotonic reading in nanoseconds, as {@link System#nanoTime()}: only differences mean anything. */
    long nanoTime();

    /** The wall clock, as {@link Instant#now()}. */
    Instant now();

    /** Runs {@code handler} on the caller's context once {@code delayMillis} have passed, as {@link Vertx#setTimer}. */
    long setTimer(Vertx vertx, long delayMillis, Handler<Long> handler);

    /**
     * {@link #setTimer} for a refused caller's wait for the next instance listing, the one wait a
     * test may pass at once: it does not check how long that is (#3425).
     */
    default long setListingWait(Vertx vertx, long delayMillis, Handler<Long> handler) {
        return setTimer(vertx, delayMillis, handler);
    }

    /** Cancels a timer {@link #setTimer} set, as {@link Vertx#cancelTimer}: whether it was still pending. */
    boolean cancelTimer(Vertx vertx, long id);

    ProxyClock SYSTEM = new ProxyClock() {
        @Override
        public long nanoTime() {
            return System.nanoTime(); // system clock: this is the system clock
        }

        @Override
        public Instant now() {
            return Instant.now(); // system clock: this is the system clock
        }

        @Override
        public long setTimer(Vertx vertx, long delayMillis, Handler<Long> handler) {
            return vertx.setTimer(delayMillis, handler); // system clock: this is the system clock
        }

        @Override
        public boolean cancelTimer(Vertx vertx, long id) {
            return vertx.cancelTimer(id);
        }
    };
}
