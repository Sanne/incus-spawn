package dev.incusspawn.proxy;

import dev.incusspawn.util.Eventually;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertTrue;

class AdvancingClockTest {

    /**
     * A handler an advance fired has run when that advance returns, so the next one cannot come between
     * its read of the time and the timer it sets from it (#3947). The handler here goes on until the
     * test waits for it, which an advance that only queues it never does.
     */
    @Test
    void anAdvanceReturnsOnceTheHandlersItFiredHaveRun() throws Exception {
        var clock = new AdvancingClock();
        var vertx = Vertx.vertx();
        try {
            var test = Thread.currentThread();
            var ran = new AtomicBoolean();
            clock.setTimer(vertx, 60_000, id -> {
                try {
                    ran.set(Eventually.holdsWithin(Duration.ofSeconds(5),
                            () -> test.getState() == Thread.State.TIMED_WAITING || test.getState() == Thread.State.WAITING));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            clock.advance(Duration.ofSeconds(61));
            assertTrue(ran.get(), "the advance returned while the handler it fired was still to run");
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }
}
