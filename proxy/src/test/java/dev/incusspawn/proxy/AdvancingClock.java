package dev.incusspawn.proxy;

import dev.incusspawn.util.Eventually;
import io.vertx.core.Context;
import io.vertx.core.Handler;
import io.vertx.core.Vertx;

import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * A {@link ProxyClock} that runs with the system clock and that a test moves forward (#3425).
 * {@link #advance} adds to every later reading and fires at once each timer it brings due, on the
 * context that set it, so a test waits out a backoff or a budget without the wall-clock wait.
 * Until a test advances it, it reads and fires as {@link ProxyClock#SYSTEM} does, so code that
 * shares it with real sockets still sees time pass.
 */
final class AdvancingClock implements ProxyClock {

    private record Pending(Vertx vertx, Context context, long dueNanos, Handler<Long> handler) {}

    private final AtomicLong offsetNanos = new AtomicLong();
    private final Map<Long, Pending> pending = new ConcurrentHashMap<>();

    @Override
    public long nanoTime() {
        return System.nanoTime() + offsetNanos.get();
    }

    @Override
    public Instant now() {
        return Instant.now().plusNanos(offsetNanos.get());
    }

    @Override
    public long setTimer(Vertx vertx, long delayMillis, Handler<Long> handler) {
        var context = vertx.getOrCreateContext();
        var due = nanoTime() + TimeUnit.MILLISECONDS.toNanos(delayMillis);
        long id = vertx.setTimer(delayMillis, fired -> {
            pending.remove(fired);
            handler.handle(fired);
        });
        pending.put(id, new Pending(vertx, context, due, handler));
        return id;
    }

    @Override
    public boolean cancelTimer(Vertx vertx, long id) {
        pending.remove(id);
        return vertx.cancelTimer(id);
    }

    /**
     * Moves time forward by {@code by}, and fires every timer then due, earliest first.
     * A timer the code cancelled, or that fired already, is not fired again: Vert.x's
     * {@code cancelTimer} answers whether it was still pending.
     */
    void advance(Duration by) {
        offsetNanos.addAndGet(by.toNanos());
        var now = nanoTime();
        pending.entrySet().stream()
                .filter(e -> e.getValue().dueNanos() - now <= 0)
                .sorted(Comparator.comparingLong(e -> e.getValue().dueNanos()))
                .toList()
                .forEach(e -> {
                    var id = e.getKey();
                    var timer = e.getValue();
                    if (pending.remove(id, timer) && timer.vertx().cancelTimer(id)) {
                        timer.context().runOnContext(v -> timer.handler().handle(id));
                    }
                });
    }

    /** How long until a timer of {@code delay} is due, or null when none is set: one set within the last second. */
    private Duration untilTimer(Duration delay) {
        var now = nanoTime();
        var latest = delay.toNanos();
        var earliest = latest - TimeUnit.SECONDS.toNanos(1);
        return pending.values().stream().mapToLong(t -> t.dueNanos() - now).filter(left -> left > earliest && left <= latest)
                .min().stream().mapToObj(Duration::ofNanos).findFirst().orElse(null);
    }

    /**
     * Waits until the code has set a timer of {@code delay}, which says it is waiting, then moves
     * time just past it, so it fires. Only a timer set within the last second matches, so a longer
     * one set earlier, such as a budget's, is not taken for it.
     */
    void advancePastTimer(String what, Duration delay) throws Exception {
        var left = Eventually.poll(what, () -> untilTimer(delay));
        advance(left.plusMillis(1));
    }
}
