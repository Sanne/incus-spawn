package dev.incusspawn.proxy;

import dev.incusspawn.util.Eventually;
import io.vertx.core.Vertx;
import io.vertx.core.internal.VertxInternal;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Events of the proxy's and a test's event loops that a test waits for instead of pausing (#3788). */
final class EventLoops {

    private EventLoops() {}

    /** Returns once every event loop of {@code all} has done what it had to do: a task queued behind it ran. */
    static void turn(Vertx... all) throws Exception {
        for (var vertx : all) {
            for (var loop : ((VertxInternal) vertx).nettyEventLoopGroup()) loop.submit(() -> {}).get(10, TimeUnit.SECONDS);
        }
    }

    /**
     * Returns once a relay has held its source back since {@code holds} read {@code before}, and holds it still:
     * the count stays the same over turns of every loop the bytes pass, where a relay that let go would hold again.
     */
    static void awaitHeldBack(AtomicLong holds, long before, Vertx... all) throws Exception {
        Eventually.await("the relay to hold its source back", () -> {
            long now = holds.get();
            if (now == before) return false;
            for (int i = 0; i < 3; i++) turn(all);
            return holds.get() == now;
        });
    }
}
