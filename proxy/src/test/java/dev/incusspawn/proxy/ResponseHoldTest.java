package dev.incusspawn.proxy;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpVersion;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ResponseHoldTest {

    @Test
    void http2LeasesPauseOnceAndResumeOnlyWhenAllLeasesRelease() {
        var pauses = new AtomicInteger();
        var resumes = new AtomicInteger();
        var response = (HttpClientResponse) Proxy.newProxyInstance(
                HttpClientResponse.class.getClassLoader(),
                new Class<?>[]{HttpClientResponse.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "version" -> HttpVersion.HTTP_2;
                    case "pause" -> {
                        pauses.incrementAndGet();
                        yield proxy;
                    }
                    case "resume" -> {
                        resumes.incrementAndGet();
                        yield proxy;
                    }
                    case "handler", "endHandler", "exceptionHandler" -> proxy;
                    default -> null;
                });

        var hold = new ResponseHold(response);
        var client = hold.newLease();
        var disk = hold.newLease();

        assertFalse(hold.isHeld());
        client.hold();
        client.hold(); // idempotent on the same lease
        assertTrue(hold.isHeld());
        assertEquals(1, pauses.get());
        assertEquals(0, resumes.get());

        disk.hold();
        assertTrue(hold.isHeld());
        assertEquals(1, pauses.get());

        // Releasing client while disk is still full must not resume upstream.
        client.release();
        assertTrue(hold.isHeld());
        assertEquals(0, resumes.get());

        // Releasing disk drops the last active lease and resumes upstream once.
        disk.release();
        disk.release(); // idempotent
        assertFalse(hold.isHeld());
        assertEquals(1, resumes.get());
    }

    /**
     * Defensive: Vert.x queues an HTTP/2 stream's data and end while it is paused, so they do not reach
     * {@code arrived()} today. The reachable bug is the stream error below, which bypasses that queue.
     */
    @Test
    @SuppressWarnings("unchecked")
    void http2DeliversChunksAndEndBufferedWhileHeldWithoutNullChannelNpe() {
        var chunkHandler = new AtomicReference<io.vertx.core.Handler<io.vertx.core.buffer.Buffer>>();
        var endHandler = new AtomicReference<io.vertx.core.Handler<Void>>();
        var pauses = new AtomicInteger();
        var resumes = new AtomicInteger();
        var response = (HttpClientResponse) Proxy.newProxyInstance(
                HttpClientResponse.class.getClassLoader(),
                new Class<?>[]{HttpClientResponse.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "version" -> HttpVersion.HTTP_2;
                    case "pause" -> {
                        pauses.incrementAndGet();
                        yield proxy;
                    }
                    case "resume" -> {
                        resumes.incrementAndGet();
                        yield proxy;
                    }
                    case "handler" -> {
                        chunkHandler.set((io.vertx.core.Handler<io.vertx.core.buffer.Buffer>) args[0]);
                        yield proxy;
                    }
                    case "endHandler" -> {
                        endHandler.set((io.vertx.core.Handler<Void>) args[0]);
                        yield proxy;
                    }
                    case "exceptionHandler" -> proxy;
                    default -> null;
                });

        var hold = new ResponseHold(response);
        var received = new StringBuilder();
        var ended = new AtomicBoolean();
        var reheld = new AtomicBoolean();
        hold.handler(buf -> {
            received.append(buf.toString(StandardCharsets.UTF_8));
            if (reheld.compareAndSet(false, true)) {
                hold.hold();
            }
        });
        hold.endHandler(v -> ended.set(true));

        hold.hold();
        // Chunks and end arriving while paused must buffer cleanly without dereferencing a null channel.
        chunkHandler.get().handle(io.vertx.core.buffer.Buffer.buffer("first-"));
        chunkHandler.get().handle(io.vertx.core.buffer.Buffer.buffer("second"));
        endHandler.get().handle(null);
        assertEquals("", received.toString());
        assertFalse(ended.get());

        // First release delivers "first-", whose handler re-acquires the hold; second chunk and end stay held.
        hold.release();
        assertEquals("first-", received.toString());
        assertFalse(ended.get());
        assertEquals(0, resumes.get(), "response must not resume while handler re-held it");
        assertEquals(2, pauses.get());

        // Second release drains the remaining chunk, delivers end, and resumes the stream.
        hold.release();
        assertEquals("first-second", received.toString());
        assertTrue(ended.get());
        assertEquals(1, resumes.get());
    }

    @Test
    @SuppressWarnings("unchecked")
    void http2StreamErrorWhileHeldIsHandedOnAtRelease() {
        var errorHandler = new AtomicReference<io.vertx.core.Handler<Throwable>>();
        var resumes = new AtomicInteger();
        var response = (HttpClientResponse) Proxy.newProxyInstance(
                HttpClientResponse.class.getClassLoader(),
                new Class<?>[]{HttpClientResponse.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "version" -> HttpVersion.HTTP_2;
                    case "resume" -> {
                        resumes.incrementAndGet();
                        yield proxy;
                    }
                    case "exceptionHandler" -> {
                        errorHandler.set((io.vertx.core.Handler<Throwable>) args[0]);
                        yield proxy;
                    }
                    case "handler", "endHandler", "pause" -> proxy;
                    default -> null;
                });

        var hold = new ResponseHold(response);
        var failure = new AtomicReference<Throwable>();
        hold.exceptionHandler(failure::set);

        hold.hold();
        var error = new java.io.IOException("stream reset");
        errorHandler.get().handle(error);
        assertEquals(null, failure.get(), "the failure waits while the response is held");

        hold.release();
        assertEquals(error, failure.get(), "release hands the failure on");
        assertEquals(1, resumes.get());
    }

    @Test
    void http1LeasesKeepBodyHeldUntilEveryLeaseReleases() throws Exception {
        var vertx = Vertx.vertx();
        try {
            var body = "a".repeat(32 * 1024) + "b".repeat(32 * 1024);
            var sent = new CompletableFuture<Void>();
            var server = vertx.createHttpServer().requestHandler(req ->
                    req.response().putHeader("Connection", "close").end(body).onSuccess(sent::complete));
            var port = server.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture()
                    .get(10, TimeUnit.SECONDS).actualPort();
            var client = vertx.createHttpClient();
            var received = new StringBuilder();
            var done = new CompletableFuture<Void>();
            var deliveredWhileHeld = new AtomicBoolean();
            var holdRef = new AtomicReference<ResponseHold>();
            var clientLeaseRef = new AtomicReference<ResponseHold.Lease>();
            var diskLeaseRef = new AtomicReference<ResponseHold.Lease>();
            var context = new CompletableFuture<io.vertx.core.Context>();

            // Wired on the event loop, so the response's handlers are set as it arrives (#2824).
            // From this thread, a response that came first would reach onSuccess only as a later
            // task, after Vert.x had dropped its body and end for want of a handler.
            vertx.runOnContext(start -> client.request(HttpMethod.GET, port, "127.0.0.1", "/")
                    .compose(req -> req.send())
                    .onSuccess(resp -> {
                        var hold = new ResponseHold(resp);
                        var clientLease = hold.newLease();
                        var diskLease = hold.newLease();
                        holdRef.set(hold);
                        clientLeaseRef.set(clientLease);
                        diskLeaseRef.set(diskLease);
                        // Hold both leases before delivering anything.
                        clientLease.hold();
                        diskLease.hold();
                        hold.handler(chunk -> {
                            if (diskLease.isHeld() || clientLease.isHeld()) {
                                deliveredWhileHeld.set(true);
                            }
                            received.append(chunk.toString(StandardCharsets.UTF_8));
                        });
                        hold.endHandler(v -> done.complete(null));
                        hold.exceptionHandler(done::completeExceptionally);

                        // Releasing only the client lease must keep the response held while diskLease is active.
                        clientLease.release();
                        if (!hold.isHeld()) {
                            var resumed = new AssertionError("released client lease resumed the response");
                            context.completeExceptionally(resumed);
                            done.completeExceptionally(resumed);
                            return;
                        }
                        context.complete(vertx.getOrCreateContext());
                    })
                    .onFailure(err -> {
                        context.completeExceptionally(err);
                        done.completeExceptionally(err);
                    }));

            // The whole body is sent, and every loop has handed on what it would have
            var onLoop = context.get(10, TimeUnit.SECONDS);
            sent.get(10, TimeUnit.SECONDS);
            for (int i = 0; i < 3; i++) EventLoops.turn(vertx);
            onLoop.runOnContext(v -> {
                try {
                    assertTrue(holdRef.get().isHeld());
                    assertEquals(0, received.length(), "nothing delivered while disk lease is held");
                } catch (AssertionError e) {
                    done.completeExceptionally(e);
                }
                diskLeaseRef.get().release();
            });
            done.get(10, TimeUnit.SECONDS);
            assertFalse(deliveredWhileHeld.get(), "chunks must not be delivered while any lease is held");
            assertEquals(body, received.toString());
            assertFalse(holdRef.get().isHeld());
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }
}
