package dev.incusspawn.proxy;

import dev.incusspawn.incus.IncusClient;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ListingWaitTest {

    /** The shared job already waits for the next listing when a caller joins that wants the one under way. */
    @Test
    void aCallerOfTheListingUnderWayIsNotHeldForTheNextOne() throws Exception {
        var vertx = Vertx.vertx();
        var entered = List.of(new CompletableFuture<Void>(), new CompletableFuture<Void>());
        var release = List.of(new CompletableFuture<Void>(), new CompletableFuture<Void>());
        var listings = new AtomicInteger();
        var registry = new InstanceRegistry(new IncusClient() {
            @Override public JqValue listJsonConfig() {
                var i = listings.getAndIncrement();
                entered.get(i).complete(null);
                release.get(i).join();
                return JqValues.parse("[]");
            }
        });
        try {
            var underWay = registry.nextListing();
            // Started by something else than a waiting caller, as a reload does
            var reload = CompletableFuture.runAsync(registry::refresh);
            entered.get(0).get(5, TimeUnit.SECONDS);
            // Longer than the test waits, so no caller is answered by its own deadline
            var deadline = TimeUnit.MINUTES.toMillis(1);
            var ofNext = ListingWait.from(vertx, ProxyClock.SYSTEM, registry, underWay + 1, deadline);
            var ofUnderWay = ListingWait.from(vertx, ProxyClock.SYSTEM, registry, underWay, deadline);

            release.get(0).complete(null);
            entered.get(1).get(5, TimeUnit.SECONDS);
            ofUnderWay.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertFalse(ofNext.isComplete(), "the next listing has not ended");
            release.get(1).complete(null);
            ofNext.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertTrue(registry.listedFrom(underWay + 1));
            reload.get(5, TimeUnit.SECONDS);
        } finally {
            release.forEach(r -> r.complete(null));
            vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    /** As above, but the listing under way ends while the shared job still waits for a worker. */
    @Test
    void aCallerWhoseListingEndedBeforeTheJobRanIsNotHeldForTheNextOne() throws Exception {
        var vertx = Vertx.vertx(new VertxOptions().setWorkerPoolSize(1));
        var entered = List.of(new CompletableFuture<Void>(), new CompletableFuture<Void>());
        var release = List.of(new CompletableFuture<Void>(), new CompletableFuture<Void>());
        var listings = new AtomicInteger();
        var registry = new InstanceRegistry(new IncusClient() {
            @Override public JqValue listJsonConfig() {
                var i = listings.getAndIncrement();
                entered.get(i).complete(null);
                release.get(i).join();
                return JqValues.parse("[]");
            }
        });
        var busy = new CompletableFuture<Void>();
        try {
            vertx.executeBlocking(busy::join, false);
            var underWay = registry.nextListing();
            var reload = CompletableFuture.runAsync(registry::refresh);
            entered.get(0).get(5, TimeUnit.SECONDS);
            var deadline = TimeUnit.MINUTES.toMillis(1);
            var ofNext = ListingWait.from(vertx, ProxyClock.SYSTEM, registry, underWay + 1, deadline);
            var ofUnderWay = ListingWait.from(vertx, ProxyClock.SYSTEM, registry, underWay, deadline);
            release.get(0).complete(null);
            reload.get(5, TimeUnit.SECONDS);

            busy.complete(null);
            ofUnderWay.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertFalse(ofNext.isComplete(), "the next listing has not ended");
            release.get(1).complete(null);
            ofNext.toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        } finally {
            busy.complete(null);
            release.forEach(r -> r.complete(null));
            vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }
}
