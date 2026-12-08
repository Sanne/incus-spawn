package dev.incusspawn.proxy;

import dev.incusspawn.incus.IncusClient;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class CallerCheckTest {

    @Test
    void refusedCallersWhileIncusHangsShareOneWorkerAndEachIsAnsweredAtItsDeadline() throws Exception {
        // Two workers: one is held by the hung listing, and the other must stay free
        var vertx = Vertx.vertx(new VertxOptions().setWorkerPoolSize(2));
        var release = new CompletableFuture<Void>();
        var entered = new CompletableFuture<Void>();
        var listings = new AtomicInteger();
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
                vertx.runOnContext(v -> CallerCheck.identify(vertx, registry, r -> null,
                        answer::complete, answer::completeExceptionally));
            }
            entered.get(3, TimeUnit.SECONDS);
            // DNS lookups and cache disk work share the pool: a blocking job still runs at once
            var other = vertx.executeBlocking(() -> "ran", false).toCompletionStage().toCompletableFuture();
            assertEquals("ran", other.get(2, TimeUnit.SECONDS));
            for (var answer : answers) assertNull(answer.get(10, TimeUnit.SECONDS), "nobody passes");
            assertEquals(1, listings.get(), "the callers share one listing");
        } finally {
            release.complete(null);
            vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }
}
