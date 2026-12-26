package dev.incusspawn.proxy;

import dev.incusspawn.incus.IncusClient;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import dev.incusspawn.util.Eventually;
import io.vertx.core.internal.VertxInternal;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class CallerCheckTest {

    @Test
    void refusedCallersWhileIncusHangsShareOneWorkerAndEachIsAnsweredAtItsDeadline() throws Exception {
        // Two workers: one is held by the hung listing, and the other must stay free
        var vertx = Vertx.vertx(new VertxOptions().setWorkerPoolSize(2));
        var release = new CompletableFuture<Void>();
        var entered = new CompletableFuture<Void>();
        var listings = new AtomicInteger();
        // Each caller's deadline is a timer of this clock, which the test moves past (#3425)
        var clock = new AdvancingClock();
        var registry = new InstanceRegistry(new IncusClient() {
            @Override public JqValue listJsonConfig() {
                listings.incrementAndGet();
                entered.complete(null);
                release.join();
                return JqValues.parse("[]");
            }
        });
        try {
            var answers = new ArrayList<CompletableFuture<Object>>();
            for (int i = 0; i < 8; i++) {
                var answer = new CompletableFuture<Object>();
                answers.add(answer);
                vertx.runOnContext(v -> CallerCheck.identify(vertx, clock, registry, r -> null,
                        answer::complete, answer::completeExceptionally));
            }
            entered.get(3, TimeUnit.SECONDS);
            // TLS handshakes and cache disk work share the pool: a blocking job still runs at once
            var other = vertx.executeBlocking(() -> "ran", false).toCompletionStage().toCompletableFuture();
            assertEquals("ran", other.get(2, TimeUnit.SECONDS));
            var deadline = Duration.ofMillis(CallerCheck.REFRESH_WAIT_MILLIS);
            Eventually.await("every caller waits for its deadline", () -> clock.dueTimes(deadline, deadline).size() == 8);
            clock.advance(deadline.plusSeconds(1));
            for (var answer : answers) assertNull(answer.get(10, TimeUnit.SECONDS), "nobody passes");
            assertEquals(1, listings.get(), "the callers share one listing");
        } finally {
            release.complete(null);
            vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void callersAnsweredByTheSharedListingGoOnOnTheirOwnEventLoop() throws Exception {
        // One worker, held until every caller is refused, so all four want the same listing
        var vertx = Vertx.vertx(new VertxOptions().setWorkerPoolSize(1).setEventLoopPoolSize(4));
        var listings = new AtomicInteger();
        var registry = new InstanceRegistry(new IncusClient() {
            @Override public JqValue listJsonConfig() {
                listings.incrementAndGet();
                return JqValues.parse("[]");
            }
        });
        var hold = new CompletableFuture<Void>();
        try {
            var held = new CompletableFuture<Void>();
            vertx.executeBlocking(() -> {
                held.complete(null);
                return hold.join();
            }, false);
            held.get(3, TimeUnit.SECONDS);
            var refused = new CountDownLatch(4);
            var loops = new HashSet<Thread>();
            var answers = new ArrayList<CompletableFuture<Thread[]>>();
            for (int i = 0; i < 4; i++) {
                var answer = new CompletableFuture<Thread[]>();
                answers.add(answer);
                // A context of its own, round robin over the loops, as each accepted connection gets
                ((VertxInternal) vertx).createEventLoopContext().runOnContext(v -> {
                    var own = Thread.currentThread();
                    CallerCheck.identify(vertx, ProxyClock.SYSTEM, registry, r -> null,
                            caller -> answer.complete(new Thread[] {own, Thread.currentThread()}),
                            answer::completeExceptionally);
                    refused.countDown();
                });
            }
            assertEquals(true, refused.await(3, TimeUnit.SECONDS));
            hold.complete(null);
            for (var answer : answers) {
                // Well inside the 5 s deadline, so the listing answered it, not its timer
                var threads = answer.get(3, TimeUnit.SECONDS);
                assertSame(threads[0], threads[1], "its route goes on on the loop it was refused on");
                loops.add(threads[0]);
            }
            assertEquals(4, loops.size(), "each caller on a loop of its own");
            assertEquals(1, listings.get(), "the callers share one listing");
        } finally {
            hold.complete(null);
            vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }
}
