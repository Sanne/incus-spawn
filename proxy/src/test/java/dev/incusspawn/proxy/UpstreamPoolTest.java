package dev.incusspawn.proxy;

import dev.incusspawn.util.Eventually;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.RequestOptions;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The upstream client's HTTP/1.1 pool, which every streamed model call and cache download takes a
 * connection from for as long as it lasts. The stub answers each request's head and then holds its
 * body open, as a streamed model call does.
 */
class UpstreamPoolTest {

    static final String HOST = "api.anthropic.com";

    @TempDir
    static Path tempHome;

    static String origHome;
    static Vertx vertx;
    static HttpServer server;
    static int port;
    /** The requests the stub is holding open. */
    static final Queue<HttpServerRequest> streaming = new ConcurrentLinkedQueue<>();

    Upstream upstream;
    final AtomicInteger lookups = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        origHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());
        Files.createDirectories(tempHome.resolve(".config/incus-spawn"));
        var ca = CertificateAuthority.loadOrCreate();
        vertx = Vertx.vertx();
        server = vertx.createHttpServer(new HttpServerOptions().setSsl(true)
                        .setKeyCertOptions(NpmCacheProxyTest.keyCert(ca, HOST)))
                .requestHandler(req -> {
                    streaming.add(req);
                    req.response().setChunked(true).putHeader("Content-Type", "text/event-stream")
                            .write("event: message_start\n\n");
                });
        port = NpmCacheProxyTest.listen(server);
    }

    @AfterAll
    static void stop() throws Exception {
        try {
            if (vertx != null) vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        } finally {
            System.setProperty("user.home", origHome);
        }
    }

    @BeforeEach
    void createUpstream() {
        upstream = new Upstream(vertx, host -> {
            lookups.incrementAndGet();
            return List.of("127.0.0.1");
        });
        upstream.upstreamTrustAll = true;
    }

    @AfterEach
    void endStreams() throws Exception {
        HttpServerRequest req;
        while ((req = streaming.poll()) != null) {
            var held = req;
            vertx.runOnContext(v -> held.response().end());
        }
        for (var closing : upstream.closeClients().values()) await(closing);
    }

    private static <T> T await(Future<T> f) throws Exception {
        return f.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    private RequestOptions options(int port) {
        return new RequestOptions().setMethod(HttpMethod.POST).setHost(HOST).setPort(port).setURI("/v1/messages");
    }

    /** Starts a streamed call and gives its response once the head has come. */
    private Future<HttpClientResponse> stream(RequestOptions options) {
        // The clients close with the streams still open: each would log its HttpClosedException unhandled
        return upstream.requestWithAsyncDns(options).compose(HttpClientRequest::send)
                .onSuccess(resp -> resp.exceptionHandler(ignored -> {}));
    }

    @Test
    void manyMoreStreamsThanTwentyToOneHostAllGetTheirAnswer() throws Exception {
        upstream.createClients();
        int calls = 60;
        var heads = new ArrayList<Future<HttpClientResponse>>();
        for (int i = 0; i < calls; i++) heads.add(stream(options(port)));

        Eventually.await("every one of " + calls + " streams has its answer's head", Eventually.DEFAULT_TIMEOUT,
                () -> heads.stream().filter(Future::succeeded).count() == calls,
                () -> heads.stream().filter(Future::succeeded).count() + " answered, "
                        + streaming.size() + " reached the stub");
        assertEquals(calls, upstream.openConnections("127.0.0.1", port, HOST),
                "Each stream holds a connection of its own");
    }

    @Test
    void aWaitForAFullPoolKeepsTheAddress() throws Exception {
        upstream.http1PoolSize = 2;
        upstream.connectTimeoutMillis = 500;
        upstream.createClients();
        // No wait limit on the two that fill the pool: a cold TLS handshake may take longer than 500 ms
        await(stream(options(port)));
        await(stream(options(port)));
        assertEquals(1, lookups.get());

        var waited = stream(options(port).setConnectTimeout(500));
        var failure = assertThrows(Exception.class, () -> await(waited));
        assertInstanceOf(java.util.concurrent.TimeoutException.class, failure.getCause(),
                "Vert.x gives up the wait for a connection with a timeout");

        await(upstream.resolveHost(HOST));
        assertEquals(1, lookups.get(), "A busy host is still at its address: nothing is resolved again");
    }

    @Test
    void aWaitForAFullPoolStartsNoBackoff() throws Exception {
        upstream.http1PoolSize = 2;
        upstream.connectTimeoutMillis = 500;
        upstream.backoffDomains = java.util.Set.of(HOST);
        upstream.overrideUpstream(HOST, "127.0.0.1", port);
        upstream.createClients();
        await(stream(options(443)));
        await(stream(options(443)));

        assertThrows(Exception.class, () -> await(stream(options(443).setConnectTimeout(500))));
        assertEquals(Duration.ZERO, upstream.backoffLeft(HOST),
                "Every connection to the host answered, so it is busy, not out of reach");
    }

    @Test
    void aConnectionThatClosesLeavesTheCount() throws Exception {
        upstream.createClients();
        await(stream(options(port)));
        assertEquals(1, upstream.openConnections("127.0.0.1", port, HOST));

        var req = streaming.poll();
        vertx.runOnContext(v -> req.connection().close());
        Eventually.await("the closed connection is no longer counted",
                () -> upstream.openConnections("127.0.0.1", port, HOST) == 0);
    }
}
