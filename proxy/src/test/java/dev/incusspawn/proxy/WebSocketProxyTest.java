package dev.incusspawn.proxy;

import java.time.Duration;
import dev.incusspawn.DerEncoder;
import dev.incusspawn.tool.ToolDef;

import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.dns.AddressResolverOptions;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketClientOptions;
import io.vertx.core.http.WebSocketConnectOptions;
import io.vertx.core.net.PemKeyCertOptions;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import dev.incusspawn.util.Eventually;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

class WebSocketProxyTest {

    @TempDir
    static Path tempHome;

    // How long to wait for something that should happen. Idle, a close takes a few ms; on
    // a loaded box it took over 2 s (#1887). Waiting longer costs only a test that fails.
    private static final long WAIT_SECONDS = 30;

    static String origHome;
    static Vertx serverVertx;
    static Vertx clientVertx;
    // Every WebSocket of the test client is opened, written to and closed on this one
    // context, never from the test thread: driving the client from the test thread is
    // the pattern that corrupted ArtifactCacheProxyTest's client TLS stream under
    // load (#880).
    static Context clientContext;
    static MitmProxy proxy;
    static int mitmPort;
    static HttpServer mockUpstream;

    static final ConcurrentLinkedQueue<String> capturedAuthHeaders = new ConcurrentLinkedQueue<>();
    // Per path: a test that leaves its socket to close late must not satisfy another's wait
    static final Map<String, AtomicInteger> upstreamCloses = new ConcurrentHashMap<>();
    // Every upstream dial the proxy starts, with the options it dials with
    static final ConcurrentLinkedQueue<WebSocketConnectOptions> upstreamDials = new ConcurrentLinkedQueue<>();

    /** Holds a name lookup open, and says whether it runs on an event loop. */
    record HeldLookup(CompletableFuture<Boolean> onEventLoop, CountDownLatch release) {}

    static volatile HeldLookup heldLookup;

    // The relay's backpressure: a peer that reads slowly holds the writer back
    static final int CHUNK = 32 * 1024;
    // Far above what the sockets' and the write queues' buffers hold between the two peers
    static final long PUMP_LIMIT = 128L * 1024 * 1024;
    static final java.util.concurrent.atomic.AtomicLong slowReaderReceived = new java.util.concurrent.atomic.AtomicLong();
    static volatile CompletableFuture<io.vertx.core.http.ServerWebSocket> slowReader = new CompletableFuture<>();
    static final java.util.concurrent.atomic.AtomicLong firehoseSent = new java.util.concurrent.atomic.AtomicLong();

    /**
     * Writes binary frames to {@code ws} until {@link #PUMP_LIMIT}, waiting whenever its write queue
     * is full. A few frames per event-loop turn: Vert.x sees a full socket only between turns.
     */
    static void pump(io.vertx.core.http.WebSocketBase ws, java.util.concurrent.atomic.AtomicLong sent) {
        var chunk = Buffer.buffer(new byte[CHUNK]);
        for (int i = 0; i < 4 && sent.get() < PUMP_LIMIT && !ws.isClosed(); i++) {
            ws.writeBinaryMessage(chunk);
            sent.addAndGet(CHUNK);
            if (ws.writeQueueFull()) {
                ws.drainHandler(v -> pump(ws, sent));
                return;
            }
        }
        if (sent.get() < PUMP_LIMIT && !ws.isClosed()) Vertx.currentContext().runOnContext(v -> pump(ws, sent));
    }

    /** Waits until {@code sent} stops growing, and gives where it stopped. */
    private static long stalled(java.util.concurrent.atomic.AtomicLong sent) throws Exception {
        return Eventually.poll("the writer stops", Duration.ofSeconds(WAIT_SECONDS), () -> {
            long before = sent.get();
            // pause is the test: a writer held back makes no progress over it
            Thread.sleep(500);
            return before > 0 && sent.get() == before ? before : null;
        });
    }

    @BeforeAll
    static void startProxy() throws Exception {
        origHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());
        Files.createDirectories(tempHome.resolve(".config/incus-spawn"));

        // Generate the test CA (writes to tempHome/.config/incus-spawn/ca.{crt,key}).
        var ca = CertificateAuthority.loadOrCreate();

        // Mint a leaf cert for api.openai.com signed by the test CA — the mock
        // upstream serves this, exercising the full TLS+SNI WebSocket path.
        var leaf = ca.generateDomainCert("api.openai.com");
        var leafCertPem = DerEncoder.toPem("CERTIFICATE", leaf.cert().getEncoded());
        var leafKeyPem = DerEncoder.toPem("PRIVATE KEY", leaf.key().getEncoded());

        // Resolve api.openai.com to loopback for both the proxy's upstream
        // client and the test client.
        var resolver = new AddressResolverOptions()
                .setHostsValue(Buffer.buffer("127.0.0.1 api.openai.com\n"));

        serverVertx = Vertx.vertx(new VertxOptions().setAddressResolverOptions(resolver));

        // TLS mock upstream with a cert signed by the test CA.
        var keyCert = new PemKeyCertOptions()
                .setKeyValue(Buffer.buffer(leafKeyPem))
                .setCertValue(Buffer.buffer(leafCertPem));
        var serverOpts = new HttpServerOptions()
                .setSsl(true)
                .setKeyCertOptions(keyCert);
        mockUpstream = serverVertx.createHttpServer(serverOpts);
        mockUpstream.webSocketHandler(ws -> {
            var auth = ws.headers().get("Authorization");
            if (auth != null) capturedAuthHeaders.add(auth);
            if (ws.path().startsWith("/v1/greet")) {
                // Speaks first, in the handshake's own event-loop turn: the proxy must
                // not lose a frame that reaches it before it has wired the relay
                ws.writeTextMessage("greeting");
            }
            if (ws.path().startsWith("/v1/slow-reader")) {
                // Reads nothing until the test lets it, as a peer that cannot keep up
                ws.pause();
                ws.binaryMessageHandler(buf -> slowReaderReceived.addAndGet(buf.length()));
                slowReader.complete(ws);
                return;
            }
            if (ws.path().startsWith("/v1/firehose")) {
                // Writes as fast as the proxy takes it
                pump(ws, firehoseSent);
                return;
            }
            ws.textMessageHandler(msg -> {
                if ("close-with-4008".equals(msg)) {
                    ws.close((short) 4008, "quota_exceeded");
                } else {
                    ws.writeTextMessage("echo:" + msg);
                }
            });
            ws.binaryMessageHandler(buf ->
                    ws.writeBinaryMessage(Buffer.buffer("echo:").appendBuffer(buf)));
            var path = ws.path();
            ws.closeHandler(v -> upstreamCloses.computeIfAbsent(path, p -> new AtomicInteger()).incrementAndGet());
        });
        int mockPort = await(mockUpstream.listen(0, "127.0.0.1")).actualPort();

        var openaiAuth = new ToolDef.AuthDef();
        openaiAuth.setType("bearer");
        openaiAuth.setToken("${token}");
        var toolProxies = List.of(new ResolvedToolProxy(
                "codex", "api.openai.com", openaiAuth, Map.of("token", "sk-real-openai-key"), java.util.Set.of("openai")));
        var credentials = new ProxyCredentials(
                "", "", false, "", "", toolProxies);
        proxy = new MitmProxy(serverVertx, "127.0.0.1", 0, 0,
                "127.0.0.1", credentials) {
            @Override
            List<String> lookupHost(String host) throws Exception {
                var held = heldLookup;
                if (held != null) {
                    held.onEventLoop().complete(Context.isOnEventLoopThread());
                    assertTrue(held.release().await(WAIT_SECONDS, TimeUnit.SECONDS), "lookup was never released");
                }
                return List.of("127.0.0.1");
            }

            @Override
            Future<WebSocket> connectUpstreamWebSocket(WebSocketConnectOptions options) {
                upstreamDials.add(options);
                return super.connectUpstreamWebSocket(options);
            }
        };
        proxy.upstreamWsPort = mockPort;
        proxy.upstreamWsSsl = true;
        proxy.upstream.upstreamTrustAll = true;

        ContainerTls.startInBackground(proxy);
        ProofTestSupport.register(proxy);
        mitmPort = proxy.mitmPort();

        clientVertx = Vertx.vertx(new VertxOptions().setAddressResolverOptions(resolver));
        clientContext = clientVertx.getOrCreateContext();
    }

    @AfterAll
    static void stopProxy() throws Exception {
        try {
            if (proxy != null) proxy.stop();
            if (mockUpstream != null) await(mockUpstream.close());
            if (clientVertx != null) await(clientVertx.close());
            if (serverVertx != null) await(serverVertx.close());
        } finally {
            System.setProperty("user.home", origHome);
        }
    }

    @BeforeEach
    void clearCaptured() {
        ProofTestSupport.register(proxy);
        capturedAuthHeaders.clear();
        upstreamDials.clear();
    }

    private WebSocketConnectOptions connectOptions(String path) {
        return new WebSocketConnectOptions()
                .setHost("api.openai.com")
                .setPort(mitmPort)
                .setSsl(true)
                .setURI(path);
    }

    private WebSocketClient createClient() {
        return clientVertx.createWebSocketClient(new WebSocketClientOptions()
                .setSsl(true).setTrustAll(true).setVerifyHost(false));
    }

    /** Runs {@code action} on {@link #clientContext}, completing with the future it returns. */
    private static <T> Future<T> onClient(Supplier<Future<T>> action) {
        var result = Promise.<T>promise();
        clientContext.runOnContext(v -> {
            try {
                action.get().onComplete(result);
            } catch (RuntimeException e) {
                result.fail(e);
            }
        });
        return result.future();
    }

    private static <T> T await(Future<T> future) throws Exception {
        return future.toCompletionStage().toCompletableFuture().get(WAIT_SECONDS, TimeUnit.SECONDS);
    }

    /** Polls {@code done} until it holds or {@link #WAIT_SECONDS} pass, whichever is first. */
    private static void waitUntil(BooleanSupplier done) throws InterruptedException {
        try {
            Eventually.holdsWithin(Duration.ofSeconds(WAIT_SECONDS), done::getAsBoolean);
        } catch (InterruptedException e) {
            throw e;
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    /**
     * Opens a WebSocket and runs {@code setup} on it in the same event-loop turn, so its
     * handlers are in place before any frame can arrive.
     */
    private static WebSocket connect(WebSocketClient client, WebSocketConnectOptions options,
            Consumer<WebSocket> setup) throws Exception {
        return await(onClient(() -> client.connect(options).map(ws -> {
            setup.accept(ws);
            return ws;
        })));
    }

    private static void close(WebSocketClient client) throws Exception {
        await(onClient(client::close));
    }

    @Test
    void textFramesAreRelayed() throws Exception {
        var client = createClient();
        var result = new CompletableFuture<String>();

        connect(client, connectOptions("/v1/realtime"), ws -> {
            ws.textMessageHandler(result::complete);
            ws.writeTextMessage("hello-ws");
        });

        assertEquals("echo:hello-ws", result.get(WAIT_SECONDS, TimeUnit.SECONDS));
        close(client);
    }

    @Test
    void aBenchmarkUpstreamOverrideIsDialedForWebSocketsToo() throws Exception {
        // bench/run.sh --load=websocket points api.openai.com at a loopback stub through
        // ISX_BENCH_UPSTREAM; with the port it would otherwise dial left unreachable, only the
        // override can answer
        var port = proxy.upstreamWsPort;
        proxy.overrideUpstream("api.openai.com", "127.0.0.1", port);
        proxy.upstreamWsPort = 9;
        try {
            var client = createClient();
            var result = new CompletableFuture<String>();
            connect(client, connectOptions("/v1/bench-override"), ws -> {
                ws.textMessageHandler(result::complete);
                ws.writeTextMessage("via-override");
            });
            assertEquals("echo:via-override", result.get(WAIT_SECONDS, TimeUnit.SECONDS));
            var dial = upstreamDials.stream().filter(o -> "/v1/bench-override".equals(o.getURI())).findFirst().orElseThrow();
            assertEquals("127.0.0.1", dial.getHost(), "dialled at the override's address");
            assertEquals("api.openai.com", dial.getHeaders().get("Host"), "the Host header still names the real host");
            close(client);
        } finally {
            proxy.upstreamWsPort = port;
            proxy.upstream.clearUpstreamOverride("api.openai.com");
        }
    }

    /**
     * Every instance's sessions to one host share a limit, and a session lasts for hours: one past
     * Vert.x's default was accepted from the client and then never reached upstream.
     */
    @Test
    void moreSessionsThanVertxAllowsByDefaultReachUpstream() throws Exception {
        int sessions = WebSocketClientOptions.DEFAULT_MAX_CONNECTIONS + 1;
        var client = clientVertx.createWebSocketClient(new WebSocketClientOptions()
                .setSsl(true).setTrustAll(true).setVerifyHost(false).setMaxConnections(sessions));
        try {
            CompletableFuture<String> last = null;
            for (int i = 0; i < sessions; i++) {
                var echoed = last = new CompletableFuture<>();
                connect(client, connectOptions("/v1/many"), ws -> {
                    ws.textMessageHandler(echoed::complete);
                    ws.writeTextMessage("hello");
                });
            }
            assertEquals("echo:hello", last.get(WAIT_SECONDS, TimeUnit.SECONDS));
        } finally {
            close(client);
        }
    }

    /**
     * Vert.x resolves a WebSocket's host on the event loop, with the JVM's blocking resolver in the
     * shipped proxy: a name server that does not answer would stop every connection (#3644). So the
     * dial waits for a lookup made elsewhere, whose answer the JVM then has.
     */
    @Test
    void theUpstreamHostIsLookedUpOffTheEventLoopBeforeItIsDialled() throws Exception {
        var held = new HeldLookup(new CompletableFuture<>(), new CountDownLatch(1));
        heldLookup = held;
        try {
            var client = createClient();
            var result = new CompletableFuture<String>();
            connect(client, connectOptions("/v1/held-lookup"), ws -> {
                ws.textMessageHandler(result::complete);
                ws.writeTextMessage("after-lookup");
            });
            assertFalse(held.onEventLoop().get(WAIT_SECONDS, TimeUnit.SECONDS));
            assertTrue(upstreamDials.isEmpty(), "nothing is dialled while the name is looked up");
            held.release().countDown();
            assertEquals("echo:after-lookup", result.get(WAIT_SECONDS, TimeUnit.SECONDS));
            close(client);
        } finally {
            heldLookup = null;
            held.release().countDown();
        }
    }

    @Test
    void anUpstreamThatReadsSlowlyHoldsTheClientBack() throws Exception {
        slowReader = new CompletableFuture<>();
        slowReaderReceived.set(0);
        var client = createClient();
        var sent = new java.util.concurrent.atomic.AtomicLong();
        connect(client, connectOptions("/v1/slow-reader"), ws -> pump(ws, sent));
        var upstreamWs = slowReader.get(WAIT_SECONDS, TimeUnit.SECONDS);

        long held = stalled(sent);
        assertTrue(held < PUMP_LIMIT, "The proxy stops reading the client while upstream's write queue is full, "
                + "rather than queueing all " + PUMP_LIMIT + " bytes; the client sent " + held);

        serverVertx.runOnContext(v -> upstreamWs.resume());
        waitUntil(() -> slowReaderReceived.get() == PUMP_LIMIT);
        assertEquals(PUMP_LIMIT, slowReaderReceived.get(), "Once upstream reads again, every byte arrives");
        close(client);
    }

    @Test
    void aClientThatReadsSlowlyHoldsUpstreamBack() throws Exception {
        firehoseSent.set(0);
        var client = createClient();
        var received = new java.util.concurrent.atomic.AtomicLong();
        var clientWs = connect(client, connectOptions("/v1/firehose"), ws -> {
            ws.pause();
            ws.binaryMessageHandler(buf -> received.addAndGet(buf.length()));
        });

        long held = stalled(firehoseSent);
        assertTrue(held < PUMP_LIMIT, "The proxy stops reading upstream while the client's write queue is full, "
                + "rather than queueing all " + PUMP_LIMIT + " bytes; upstream sent " + held);

        clientContext.runOnContext(v -> clientWs.resume());
        waitUntil(() -> received.get() == PUMP_LIMIT);
        assertEquals(PUMP_LIMIT, received.get(), "Once the client reads again, every byte arrives");
        close(client);
    }

    @Test
    void binaryFramesAreRelayed() throws Exception {
        var client = createClient();
        var result = new CompletableFuture<Buffer>();

        connect(client, connectOptions("/v1/data"), ws -> {
            ws.binaryMessageHandler(result::complete);
            ws.writeBinaryMessage(Buffer.buffer(new byte[]{0x01, 0x02, 0x03}));
        });

        var expected = Buffer.buffer("echo:").appendBytes(new byte[]{0x01, 0x02, 0x03});
        assertEquals(expected, result.get(WAIT_SECONDS, TimeUnit.SECONDS));
        close(client);
    }

    @Test
    void authHeaderIsInjected() throws Exception {
        var client = createClient();
        var result = new CompletableFuture<String>();
        var opts = connectOptions("/v1/realtime");
        opts.addHeader("Authorization", "Bearer " + ProofTestSupport.token("openai", "sk-"));

        connect(client, opts, ws -> {
            ws.textMessageHandler(result::complete);
            ws.writeTextMessage("ping");
        });

        result.get(WAIT_SECONDS, TimeUnit.SECONDS);

        assertFalse(capturedAuthHeaders.isEmpty(),
                "Mock upstream should have received an auth header");
        assertEquals("Bearer sk-real-openai-key", capturedAuthHeaders.peek(),
                "Proxy should inject real API key, not the placeholder");
        close(client);
    }

    /** Registers the loopback caller as an instance called {@code name}, and gives what is counted of it from now on. */
    private static Supplier<ProxyActivity.Traffic> trafficOfNewCaller(String name) {
        var registry = new InstanceRegistry(new dev.incusspawn.incus.IncusClient() {
            @Override
            public io.hyperfoil.tools.jjq.value.JqValue listJsonConfig() {
                return io.hyperfoil.tools.jjq.value.JqValues.parse("""
                        [{"name":"%s","created_at":"2026-10-01T09:00:00Z","config":{"user.incus-spawn.static-ip":"127.0.0.1"}}]
                        """.formatted(name));
            }
        });
        registry.refresh();
        proxy.useInstanceRegistry(registry);
        return () -> {
            var known = registry.incarnations();
            return proxy.apiActivity.snapshot(known.byName(), known.view()).of(name).traffic();
        };
    }

    @Test
    void anOpenWebSocketIsInFlightAndCountsItsFramesOnceClosed() throws Exception {
        // #935: an instance holding a socket open is working, whatever it last sent. Only this
        // test's socket comes from the instance: another's late close is unattributed
        var traffic = trafficOfNewCaller("ws-box");
        try {
            var client = createClient();
            var echo = new CompletableFuture<String>();
            var ws = connect(client, connectOptions("/v1/counted"), socket -> {
                socket.textMessageHandler(echo::complete);
                socket.writeTextMessage("hello-ws");
            });
            assertEquals("echo:hello-ws", echo.get(WAIT_SECONDS, TimeUnit.SECONDS));

            var open = traffic.get();
            assertEquals(1, open.total().requests());
            assertEquals(1, open.total().inFlight());
            assertEquals(1, open.byDomain().get("api.openai.com").inFlight());

            await(onClient(ws::close));
            waitUntil(() -> traffic.get().total().inFlight() == 0);
            var closed = traffic.get().total();
            assertEquals(0, closed.inFlight());
            assertEquals("hello-ws".length(), closed.requestBytes());
            assertEquals("echo:hello-ws".length(), closed.responseBytes());
            close(client);
        } finally {
            proxy.useInstanceRegistry(null);
        }
    }

    @Test
    void clientClosePropagatesUpstream() throws Exception {
        var path = "/v1/close-test";
        var closes = upstreamCloses.computeIfAbsent(path, p -> new AtomicInteger());
        var countBefore = closes.get();
        var client = createClient();

        var echo = new CompletableFuture<String>();
        var ws = connect(client, connectOptions(path), socket -> {
            socket.textMessageHandler(echo::complete);
            socket.writeTextMessage("hi");
        });
        assertEquals("echo:hi", echo.get(WAIT_SECONDS, TimeUnit.SECONDS));

        await(onClient(ws::close));

        waitUntil(() -> closes.get() > countBefore);
        assertTrue(closes.get() > countBefore,
                "Upstream WebSocket should close when client disconnects");
        close(client);
    }

    @Test
    void upstreamCloseCodeIsPropagated() throws Exception {
        var client = createClient();
        var closeCode = new CompletableFuture<Short>();

        connect(client, connectOptions("/v1/close-code-test"), ws -> {
            ws.closeHandler(v -> closeCode.complete(ws.closeStatusCode()));
            ws.writeTextMessage("close-with-4008");
        });

        assertEquals((short) 4008, closeCode.get(WAIT_SECONDS, TimeUnit.SECONDS),
                "Upstream close status code should propagate through the proxy");
        close(client);
    }

    @Test
    void upstreamCloseDoesNotLogClientError() throws Exception {
        var client = createClient();
        var stderrCapture = new java.io.ByteArrayOutputStream();
        var origStderr = System.err;
        var captureErr = new java.io.PrintStream(stderrCapture);

        var traffic = trafficOfNewCaller("close-box");
        var closed = new CompletableFuture<Void>();
        var ws = connect(client, connectOptions("/v1/close-quiet-test"),
                socket -> socket.closeHandler(v -> closed.complete(null)));

        System.setErr(captureErr);
        try {
            await(onClient(() -> ws.writeTextMessage("close-with-4008")));
            closed.get(WAIT_SECONDS, TimeUnit.SECONDS);
            // The proxy's side of the connection ended too, which its exception handler comes before
            Eventually.await("the proxy to end the connection", () -> traffic.get().total().inFlight() == 0);
        } finally {
            System.setErr(origStderr);
        }

        captureErr.flush();
        var captured = stderrCapture.toString(java.nio.charset.StandardCharsets.UTF_8);
        assertFalse(captured.contains("WebSocket client error"),
                "Normal upstream close should not log a client error, got: " + captured);
        close(client);
    }

    @Test
    void proxySendsKeepalivePingsToClient() throws Exception {
        assertTrue(MitmProxy.WS_KEEPALIVE_MILLIS * 2 <= MitmProxy.MITM_IDLE_TIMEOUT_SECONDS * 1000L,
                "keepalive must stay well under the MITM server's idle timeout");
        // Ping every 200 ms rather than waiting 30 s for the first: the interval is read when
        // the relay is wired, so other tests' connections keep the default.
        proxy.wsKeepaliveMillis = 200;
        var client = createClient();
        try {
            var pingReceived = new CompletableFuture<Void>();

            // Detect the proxy's keepalive ping via raw frame handler since
            // Vert.x handles ping/pong at the protocol level automatically.
            var ws = connect(client, connectOptions("/v1/ping-test"), socket -> socket.frameHandler(frame -> {
                if (frame.isPing()) {
                    pingReceived.complete(null);
                }
            }));

            // Well short of the default interval, so a relay that ignores the override fails
            pingReceived.get(10, TimeUnit.SECONDS);
            await(onClient(ws::close));
        } finally {
            proxy.wsKeepaliveMillis = MitmProxy.WS_KEEPALIVE_MILLIS;
            close(client);
        }
    }

    /**
     * Frames a client sends the moment its handshake completes must reach upstream. The
     * proxy only wires the relay once its own upstream WebSocket is open, so until then
     * the client's socket is paused and its frames buffered; a frame delivered to an
     * unwired socket would be dropped. Many sockets at once, each writing in the turn
     * its handshake completed, to give that window a chance.
     * <p>
     * On Vert.x 4 the existing relay tests already failed when that window was mishandled;
     * this one and {@link #upstreamFrameSentRightAfterTheHandshakeIsNotLost} guard that window
     * on Vert.x 5, which hands over the accepted socket later and already flowing.
     */
    @Test
    void framesSentRightAfterTheHandshakeAreNotLost() throws Exception {
        var client = createClient();
        try {
            int sockets = 40;
            var echoes = new ConcurrentLinkedQueue<String>();
            var allEchoed = new CountDownLatch(sockets);
            var opened = new ArrayList<Future<WebSocket>>();
            var expected = new ArrayList<String>();
            for (int i = 0; i < sockets; i++) {
                var message = "burst-" + i;
                expected.add(message + " <- echo:" + message);
                opened.add(onClient(() -> client.connect(connectOptions("/v1/burst")).map(ws -> {
                    ws.textMessageHandler(msg -> {
                        echoes.add(message + " <- " + msg);
                        allEchoed.countDown();
                    });
                    ws.writeTextMessage(message);
                    return ws;
                })));
            }
            for (var f : opened) await(f);
            assertTrue(allEchoed.await(WAIT_SECONDS, TimeUnit.SECONDS),
                    "Every frame sent right after the handshake should be relayed, got " + echoes);
            // Each socket got its own echo: nothing cross-routed or dropped
            assertEquals(expected.stream().sorted().toList(), echoes.stream().sorted().toList());
        } finally {
            // 40 open relays would otherwise run on into the following tests
            close(client);
        }
    }

    /**
     * Upstream speaking first, in the same turn its handshake completes, must reach the client.
     * A Vert.x 5 canary, like {@link #framesSentRightAfterTheHandshakeAreNotLost}.
     */
    @Test
    void upstreamFrameSentRightAfterTheHandshakeIsNotLost() throws Exception {
        var client = createClient();
        var greeting = new CompletableFuture<String>();

        connect(client, connectOptions("/v1/greet"), ws -> ws.textMessageHandler(greeting::complete));

        assertEquals("greeting", greeting.get(WAIT_SECONDS, TimeUnit.SECONDS));
        close(client);
    }

    /**
     * Upgrade requests that Netty refuses: no key; a {@code Connection} header without the
     * {@code Upgrade} token, which Vert.x's substring check lets through; no version and no
     * {@code Origin}, which Netty takes for a Hixie-76 request.
     */
    static Stream<Arguments> refusedUpgrades() {
        // RFC 6455's sample nonce, encoded here so a secret scanner does not mistake it for a key
        var key = Base64.getEncoder().encodeToString("the sample nonce".getBytes(StandardCharsets.US_ASCII));
        return Stream.of(
                Arguments.of("/v1/no-key", "Connection: Upgrade\r\nSec-WebSocket-Version: 13\r\n"),
                Arguments.of("/v1/no-upgrade-token", "Connection: x-upgrade\r\nSec-WebSocket-Version: 13\r\n"
                        + "Sec-WebSocket-Key: " + key + "\r\n"),
                Arguments.of("/v1/no-version", "Connection: Upgrade\r\nSec-WebSocket-Key: " + key + "\r\n"));
    }

    /**
     * A refused upgrade is answered with a 400, not left hanging, and never reaches upstream:
     * no credential is injected and no upstream socket is opened for it (#972). A dial would
     * start in the event-loop turn that answers the request, before the 400 is written, so
     * once the 400 has arrived any dial is already recorded.
     */
    @ParameterizedTest
    @MethodSource("refusedUpgrades")
    void refusedUpgradeIsAnswered400AndNeverDialled(String path, String headers) throws Exception {
        var log = dev.incusspawn.Environment.proxyLifecycleLogFile();
        long logStart = Files.exists(log) ? Files.size(log) : 0;
        var proof = ProofTestSupport.token("openai", "sk-");
        var debugWas = ProxyLog.isDebugEnabled();
        ProxyLog.setDebugEnabled(true);
        // Restored only after the poll: Vert.x fails accept() once the 400 is written, so the proxy
        // may check the flag after the client has already read the response
        try {
            try (var socket = openTls()) {
                var out = socket.getOutputStream();
                out.write(("GET " + path + " HTTP/1.1\r\n"
                        + "Host: api.openai.com\r\n"
                        + "Authorization: Bearer " + proof + "\r\n"
                        + "Upgrade: websocket\r\n"
                        + headers + "\r\n")
                        .getBytes(StandardCharsets.US_ASCII));
                out.flush();
                var head = readHead(socket.getInputStream());
                assertTrue(head.startsWith("HTTP/1.1 400"), "Expected a 400, got: " + head);
            }
            // Vert.x 5 reports Netty's refusal as a failed accept(): the proxy says so instead of dropping it
            var failed = "WebSocket handshake to api.openai.com failed";
            var loggedNow = new String[] {""};
            dev.incusspawn.util.Eventually.holdsWithin(java.time.Duration.ofSeconds(5), () -> {
                if (Files.exists(log)) {
                    // logStart counts bytes: cut the bytes, then decode
                    var bytes = Files.readAllBytes(log);
                    // A log truncated meanwhile is read whole
                    int from = logStart <= bytes.length ? (int) logStart : 0;
                    loggedNow[0] = new String(bytes, from, bytes.length - from, StandardCharsets.UTF_8);
                }
                return loggedNow[0].contains(failed);
            });
            String logged = loggedNow[0];
            assertTrue(logged.contains(failed), "The failed accept should be logged, log was: " + logged);
            assertFalse(logged.contains(proof), "The failed accept's diagnostic must never include the proof");
        } finally {
            ProxyLog.setDebugEnabled(debugWas);
        }
        var dials = upstreamDials.stream()
                .filter(o -> o.getURI().equals(path))
                .map(o -> o.getURI() + " " + o.getHeaders())
                .toList();
        assertEquals(List.of(), dials, "A refused upgrade must not be dialled upstream");
    }

    /**
     * A frame pipelined in the same write as the upgrade request closes the connection, and
     * nothing is dialled upstream for it. RFC 6455 4.1 says a client waits for the 101 first;
     * the Vert.x 4 proxy relayed such a frame anyway, buffered like any other early one.
     * <p>
     * Vert.x 5.2.2 dropped the frame inside the HTTP connection, leaking its buffer, and still
     * handed the proxy an accepted socket (V-W1 in docs/dev/QUARKUS-4.md). Vert.x 5.2.3
     * (eclipse-vertx/vert.x#6490) releases it and fails {@code accept()} after the 101, closing
     * the connection, so the proxy never relays the upgrade. This pins that: a Vert.x that went
     * back to accepting the socket would fail here.
     */
    @Test
    void framePipelinedWithTheUpgradeRequestClosesTheConnectionAndIsNeverDialled() throws Exception {
        try (var socket = openTls()) {
            // RFC 6455's sample nonce, encoded here so a secret scanner does not mistake it for a key
            var key = Base64.getEncoder().encodeToString("the sample nonce".getBytes(StandardCharsets.US_ASCII));
            var request = ("GET /v1/pipelined HTTP/1.1\r\n"
                    + "Host: api.openai.com\r\n"
                    + "Upgrade: websocket\r\n"
                    + "Connection: Upgrade\r\n"
                    + "Sec-WebSocket-Key: " + key + "\r\n"
                    + "Sec-WebSocket-Version: 13\r\n\r\n")
                    .getBytes(StandardCharsets.US_ASCII);
            // One masked text frame, as a client must send it
            var payload = "pipelined".getBytes(StandardCharsets.UTF_8);
            var all = new ByteArrayOutputStream();
            all.write(request);
            all.write(0x81);
            all.write(0x80 | payload.length);
            byte[] mask = {1, 2, 3, 4};
            all.write(mask);
            for (int i = 0; i < payload.length; i++) all.write(payload[i] ^ mask[i % 4]);
            var out = socket.getOutputStream();
            out.write(all.toByteArray());
            out.flush();

            var in = socket.getInputStream();
            var head = readHead(in);
            // Vert.x 5.2.3 writes the 101 and then fails accept(): a refusal of ours would be a 4xx or 5xx
            assertTrue(head.startsWith("HTTP/1.1 101"), "Expected a 101 before the close, got: " + head);
            int next;
            try {
                next = in.read();
            } catch (java.net.SocketException e) {
                next = -1; // closed abruptly, as Vert.x does: a reset reads the same
            }
            assertEquals(-1, next, "Expected the connection closed, not a relayed frame");
        }
        var dials = upstreamDials.stream()
                .filter(o -> o.getURI().equals("/v1/pipelined"))
                .map(o -> o.getURI() + " " + o.getHeaders())
                .toList();
        assertEquals(List.of(), dials, "A pipelined upgrade must not be dialled upstream");
    }

    /** A raw TLS connection to the proxy as {@code api.openai.com}, for requests no WebSocket client would send. */
    private SSLSocket openTls() throws Exception {
        var trustAll = new X509TrustManager() {
            public void checkClientTrusted(X509Certificate[] c, String a) {}
            public void checkServerTrusted(X509Certificate[] c, String a) {}
            public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }
        };
        var ssl = SSLContext.getInstance("TLS");
        ssl.init(null, new TrustManager[]{trustAll}, null);
        var socket = (SSLSocket) ssl.getSocketFactory().createSocket("127.0.0.1", mitmPort);
        var params = socket.getSSLParameters();
        params.setServerNames(List.of(new SNIHostName("api.openai.com")));
        socket.setSSLParameters(params);
        socket.setSoTimeout((int) TimeUnit.SECONDS.toMillis(WAIT_SECONDS));
        socket.startHandshake();
        return socket;
    }

    /** Reads an HTTP response head up to and including the blank line, byte by byte. */
    private static String readHead(InputStream in) throws IOException {
        var head = new StringBuilder();
        while (!head.toString().endsWith("\r\n\r\n")) {
            int b = in.read();
            if (b < 0) break;
            head.append((char) b);
        }
        return head.toString();
    }
}
