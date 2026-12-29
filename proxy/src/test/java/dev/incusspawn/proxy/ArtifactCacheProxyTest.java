package dev.incusspawn.proxy;

import dev.incusspawn.DerEncoder;
import dev.incusspawn.Environment;
import dev.incusspawn.FileTrees;
import dev.incusspawn.Platform;

import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.PemKeyCertOptions;
import io.vertx.core.net.SocketAddress;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import dev.incusspawn.util.Eventually;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.ConnectException;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The Maven/Gradle artifact cache end to end: a client talking to the proxy,
 * the proxy talking to a mock upstream standing in for every repository domain.
 */
class ArtifactCacheProxyTest {

    static final String CENTRAL = "repo.maven.apache.org";
    static final String PORTAL = "plugins.gradle.org";
    static final String GRADLE = "services.gradle.org";
    static final String GRADLE_DOWNLOADS = "downloads.gradle.org";
    /** A repository config.yaml declares (#2312), not one isx caches by itself. */
    static final String DECLARED = "maven.example.com";
    static final String DECLARED_JAR = "/repo/org/example/lib/1.0/lib-1.0.jar";
    /** A repository isx caches by default (#3152), as config.yaml declares one. */
    static final String WELL_KNOWN = "build.shibboleth.net";
    static final String WELL_KNOWN_JAR = "/maven/releases/org/example/lib/1.0/lib-1.0.jar";
    static final List<String> REPOSITORY_HOSTS = List.of(CENTRAL, PORTAL, GRADLE, GRADLE_DOWNLOADS, DECLARED, WELL_KNOWN);
    static final String JAR = "/maven2/org/example/lib/1.0/lib-1.0.jar";
    static final String PLUGIN_JAR = "/m2/org/example/plugin/1.0/plugin-1.0.jar";
    static final String DIST = "/distributions/gradle-9.0-bin.zip";

    @TempDir
    static Path tempHome;

    static String origHome;
    static Vertx vertx;
    static MitmProxy proxy;
    /** The proxy's clock, which a test moves on rather than waiting out a backoff or a {@code Retry-After}. */
    static final AdvancingClock CLOCK = new AdvancingClock();
    static HttpServer upstream;
    /** The same routes on a listener without ALPN, like an upstream that only speaks HTTP/1.1. */
    static HttpServer h1Upstream;
    static HttpClient client;
    // Every request of the test client goes out from this one context. Issued from the
    // test thread instead, each got a context of its own, and under load responses lost
    // their bodies: reproduced by running this class repeatedly in one JVM on two CPUs.
    // The bad_record_mac failures seen alongside, on every TLS hop here, were the JIT
    // (#940): see the argLine in the root pom.
    static io.vertx.core.Context clientContext;
    static int mitmPort;
    static int upstreamPort;
    static int h1UpstreamPort;
    /** The upstreams' certificate, for one a test starts itself. */
    static PemKeyCertOptions keyCert;
    /**
     * A loopback port nothing holds: taken from the kernel and closed again at once, so a connect
     * to it is refused on every platform (#1008). Not 127.0.0.2, which only Linux refuses (macOS
     * does not answer it), and not a socket held bound but never listening: macOS drops a SYN to
     * that one too. Either way each connect waited out the 10 s connect timeout there.
     */
    static InetSocketAddress refused;

    /** A reply status that closes the connection instead of answering. */
    static final int DROP = -2;

    record Reply(int status, byte[] body, String location, String checksumHeader, Map<String, String> headers) {
        Reply(int status, byte[] body, String location) {
            this(status, body, location, null);
        }

        Reply(int status, byte[] body, String location, String checksumHeader) {
            this(status, body, location, checksumHeader, Map.of());
        }
    }

    /** Keyed by "host path"; anything else is a 404. Hits are keyed by "METHOD host path". */
    static final Map<String, Reply> routes = new ConcurrentHashMap<>();
    static final Map<String, AtomicInteger> hits = new ConcurrentHashMap<>();
    /** The protocols and connections HEADs arrived on. */
    static final Set<HttpVersion> headVersions = ConcurrentHashMap.newKeySet();
    static final Set<HttpConnection> headConnections = ConcurrentHashMap.newKeySet();
    /** The connection the last HEAD arrived on, and the one the first stalled HEAD was left waiting on. */
    static volatile HttpConnection lastHeadConnection;
    static volatile HttpConnection stalledConnection;
    /** Every connection a request was left waiting on: a stalled HEAD, an ignored GET, a cut or stalled body. */
    static final Set<HttpConnection> heldConnections = ConcurrentHashMap.newKeySet();
    /** HEADs left to receive but never answer, like a connection that died silently. */
    static final AtomicInteger headsToStall = new AtomicInteger();
    /** When set, the next redirect sends its head and is handed over here, for the test to write its body. */
    static volatile CompletableFuture<HttpServerResponse> redirectToTrickle;
    static final AtomicInteger headsAnswered = new AtomicInteger();
    /** GETs left to cut off halfway through their body: stalled, or closed when {@link #cutByClosing}. */
    static final AtomicInteger getsToCut = new AtomicInteger();
    /** How much of the file upstream had sent at each stall so far: {@link #getThroughStalls}. */
    static final List<Integer> stalledAt = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** What the rest of a cut body waits for, when set: the test, or {@link #openGates} after it. */
    static volatile CompletableFuture<Void> cutGate;
    static volatile boolean cutByClosing;
    /** Whether a Range request gets its 206, as from the real repositories and registries. */
    static volatile boolean honourRange;
    /** Whether that 206 comes whatever If-Range says, as from GitHub's asset store (#900). */
    static volatile boolean ignoreIfRange;
    /** The Content-Encoding a 206 claims, if any, its bytes unchanged. */
    static volatile String rangeEncoding;
    /** The Content-Encoding GETs claim, if any, their bytes unchanged. */
    static volatile String encoding;
    /** Whether a 200 to a GET claims the coding {@link NegotiatedCoding} chooses for it, its bytes unchanged. */
    static volatile boolean negotiates;
    /** Each GET's path with the Accept-Encoding it came with, if any. */
    static final List<String> acceptEncodings = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** Whether a whole 200 GET goes out chunked, in a few writes and with no Content-Length. */
    static volatile boolean chunkedBodies;
    /** Bytes a 206 sends past the end of the file, its Content-Range still right. */
    static volatile int rangeExtraBytes;
    static final List<String> rangesAsked = new java.util.concurrent.CopyOnWriteArrayList<>();
    static final List<String> ifRangesAsked = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** Each GET's path with the Connection header it came with, if any. */
    static final List<String> getConnections = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** The ETag GETs answer with, if any; with {@link #changeOnCut} a cut changes it (or Last-Modified) and the bytes, as a republish would. */
    static volatile String etag;
    static volatile String lastModified;
    /** The Date GETs answer with, if any: what makes Last-Modified a strong validator or not. */
    static volatile String date;
    /** The {@code Retry-After} a 429 is sent with, or none. */
    static volatile String retryAfter;
    /** Range answers left to end short, as if the connection closed early without an error. */
    static final AtomicInteger rangesToShorten = new AtomicInteger();
    static volatile boolean changeOnCut;
    /** GETs left to receive but never answer. */
    static final AtomicInteger getsToIgnore = new AtomicInteger();
    /** Whether a cut comes before any of the body. */
    static volatile boolean cutBeforeBody;
    /** How many connections a cut GET was answered on have closed. */
    static final AtomicInteger cutConnectionsClosed = new AtomicInteger();
    /**
     * Range requests left to drop by closing their connection unanswered, as a server does whose
     * keep-alive timeout fired just as the request reached it; counted in {@link #rangesDropped}.
     */
    static final AtomicInteger rangesToDrop = new AtomicInteger();
    static final AtomicInteger rangesDropped = new AtomicInteger();
    /** Range requests left to answer 503, like an overloaded CDN. */
    static final AtomicInteger rangesToRefuse = new AtomicInteger();
    /** GETs left to answer 429, with {@link #throttleRetryAfter} when set, as a rate-limited Central does (#2302). */
    static final AtomicInteger getsToThrottle = new AtomicInteger();
    static volatile String throttleRetryAfter;
    /** When each throttled GET was answered (nanoTime). */
    static final List<Long> throttledAt = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** Error answers (4xx, 5xx) left to stall halfway through their body. */
    static final AtomicInteger errorsToStall = new AtomicInteger();
    /**
     * Requests held until their gate opens, keyed like {@link #hits}, then answered as their route is
     * by then. Opened by {@link #openGates} before every drain, so none outlives its test.
     */
    static final Map<String, CompletableFuture<Void>> gates = new ConcurrentHashMap<>();
    /** As {@link #gates}, but answered as their route was when they arrived. */
    static final Map<String, CompletableFuture<Void>> arrivalGates = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() throws Exception {
        origHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());
        Files.createDirectories(tempHome.resolve(".config/incus-spawn"));
        for (var legacy : Environment.unverifiedLegacyCacheDirs()) {
            Files.createDirectories(legacy.resolve("repo.maven.apache.org/stale"));
            Files.writeString(legacy.resolve("repo.maven.apache.org/stale/x.jar"), "unverified");
        }

        var ca = CertificateAuthority.loadOrCreate();
        var leaf = ca.generateDomainCert(CENTRAL);
        vertx = Vertx.vertx();
        keyCert = new PemKeyCertOptions()
                .setCertValue(Buffer.buffer(DerEncoder.toPem("CERTIFICATE", leaf.cert().getEncoded())))
                .setKeyValue(Buffer.buffer(DerEncoder.toPem("PRIVATE KEY", leaf.key().getEncoded())));
        // Offers h2 like the real repositories do, so confirmations run over HTTP/2
        upstream = vertx.createHttpServer(new HttpServerOptions().setSsl(true).setUseAlpn(true).setKeyCertOptions(keyCert))
                .requestHandler(ArtifactCacheProxyTest::answer);
        upstreamPort = upstream.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture()
                .get(5, TimeUnit.SECONDS).actualPort();
        h1Upstream = vertx.createHttpServer(new HttpServerOptions().setSsl(true).setKeyCertOptions(keyCert))
                .requestHandler(ArtifactCacheProxyTest::answer);
        h1UpstreamPort = h1Upstream.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture()
                .get(5, TimeUnit.SECONDS).actualPort();

        proxy = new MitmProxy(vertx, "127.0.0.1", 0, 0, "127.0.0.1",
                new ProxyCredentials("", "", false, "", "", java.util.List.of()));
        proxy.upstream.upstreamTrustAll = true;
        proxy.upstream.clock = CLOCK;
        proxy.upstream.probeReadIdleSeconds = 1;
        // Tests read the hit counts themselves; a summary logged meanwhile would drain them
        proxy.artifactCache.cacheStatsIntervalMs = TimeUnit.HOURS.toMillis(1);
        ContainerTls.startInBackground(proxy);
        mitmPort = proxy.mitmPort();
        // Only once every listener of the class is up, and never one of their ports: a listener
        // that took it after the pick would answer the offline tests instead of refusing them.
        refused = refusedLoopback(Set.of(upstreamPort, h1UpstreamPort, mitmPort, proxy.healthPort()));

        clientContext = vertx.getOrCreateContext();
        client = vertx.createHttpClient(new HttpClientOptions()
                .setSsl(true).setTrustAll(true).setVerifyHost(false).setKeepAlive(false),
                new PoolOptions().setHttp1MaxSize(16));
    }

    static void answer(HttpServerRequest req) {
        var host = req.authority().host();
        var key = host + " " + req.path();
        hits.computeIfAbsent(req.method() + " " + key, k -> new AtomicInteger()).incrementAndGet();
        if (req.method() == HttpMethod.GET) {
            getConnections.add(req.path() + " " + req.getHeader("Connection"));
            acceptEncodings.add(req.path() + " " + req.getHeader("Accept-Encoding"));
        }
        if (req.method() == HttpMethod.HEAD) {
            headVersions.add(req.version());
            headConnections.add(req.connection());
            lastHeadConnection = req.connection();
        }
        var arrivalGate = arrivalGates.get(req.method() + " " + key);
        if (arrivalGate != null && !arrivalGate.isDone()) {
            var context = vertx.getOrCreateContext();
            var held = routes.get(key);
            arrivalGate.thenRun(() -> context.runOnContext(v -> reply(req, key, held)));
            return;
        }
        var gate = gates.get(req.method() + " " + key);
        if (gate != null && !gate.isDone()) {
            var context = vertx.getOrCreateContext();
            gate.thenRun(() -> context.runOnContext(v -> reply(req, key)));
            return;
        }
        if (req.method() == HttpMethod.HEAD && hold(headsToStall, req)) {
            if (stalledConnection == null) stalledConnection = req.connection();
            return;
        }
        if (req.method() == HttpMethod.GET && req.getHeader("Range") == null
                && getsToThrottle.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            throttledAt.add(CLOCK.nanoTime());
            var throttle = req.response().setStatusCode(429);
            if (throttleRetryAfter != null) throttle.putHeader("Retry-After", throttleRetryAfter);
            throttle.end();
            return;
        }
        if (req.method() == HttpMethod.GET && hold(getsToIgnore, req)) {
            return;
        }
        if (req.getHeader("Range") != null && rangesToDrop.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            rangesDropped.incrementAndGet();
            req.connection().close();
            return;
        }
        reply(req, key);
    }

    /** Whether {@code req} is one of the {@code budget} left to hold, its connection then closed before the drain. */
    static boolean hold(AtomicInteger budget, HttpServerRequest req) {
        if (budget.getAndUpdate(n -> Math.max(0, n - 1)) == 0) return false;
        heldConnections.add(req.connection());
        return true;
    }

    static void reply(HttpServerRequest req, String key) {
        reply(req, key, routes.get(key));
    }

    static void reply(HttpServerRequest req, String key, Reply reply) {
        if (req.method() == HttpMethod.HEAD) headsAnswered.incrementAndGet();
        var resp = req.response();
        if (reply == null) {
            resp.setStatusCode(404).end("not found");
            return;
        }
        if (reply.status() == DROP) {
            req.connection().close();
            return;
        }
        if (reply.status() == 304 && (reply.headers().get("ETag") == null
                || !reply.headers().get("ETag").equals(req.getHeader("If-None-Match")))) {
            // Only a request that names the copy's ETag is answered Not Modified, as by a real server
            resp.setStatusCode(400).end("not a conditional request for " + reply.headers().get("ETag"));
            return;
        }
        resp.setStatusCode(reply.status());
        var currentRetryAfter = retryAfter;
        if (currentRetryAfter != null && reply.status() == 429) resp.putHeader("Retry-After", currentRetryAfter);
        if (reply.location() != null) resp.putHeader("Location", reply.location());
        var trickled = redirectToTrickle;
        if (trickled != null && reply.location() != null) {
            redirectToTrickle = null;
            resp.setChunked(true).writeHead().onComplete(sent -> trickled.complete(resp));
            return;
        }
        if (reply.checksumHeader() != null) resp.putHeader("X-Checksum-SHA1", reply.checksumHeader());
        reply.headers().forEach(resp::putHeader);
        var body = reply.body() == null ? new byte[0] : reply.body();
        var currentEtag = etag;
        if (currentEtag != null && reply.status() == 200) resp.putHeader("ETag", currentEtag);
        var currentLastModified = lastModified;
        if (currentLastModified != null && reply.status() == 200) resp.putHeader("Last-Modified", currentLastModified);
        var currentEncoding = encoding;
        if (currentEncoding != null && reply.status() == 200) resp.putHeader("Content-Encoding", currentEncoding);
        var negotiated = negotiates && req.method() == HttpMethod.GET ? NegotiatedCoding.chosen(req) : null;
        if (negotiated != null && reply.status() == 200) resp.putHeader("Content-Encoding", negotiated);
        var currentDate = date;
        if (currentDate != null) resp.putHeader("Date", currentDate);
        var range = req.getHeader("Range");
        if (range != null) rangesAsked.add(range);
        var ifRange = req.getHeader("If-Range");
        if (ifRange != null) ifRangesAsked.add(ifRange);
        if (range != null && rangesToRefuse.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            resp.setStatusCode(503).end();
            return;
        }
        if (range != null && honourRange && reply.status() == 200
                && (ignoreIfRange || ifRange == null || ifRange.equals(currentEtag) || ifRange.equals(currentLastModified))) {
            var from = Integer.parseInt(range.substring("bytes=".length(), range.length() - 1));
            var rest = java.util.Arrays.copyOfRange(body, from, body.length);
            resp.setStatusCode(206)
                    .putHeader("Content-Range", "bytes " + from + "-" + (body.length - 1) + "/" + body.length);
            if (rangeEncoding != null) resp.putHeader("Content-Encoding", rangeEncoding);
            if (rangeExtraBytes > 0) rest = java.util.Arrays.copyOf(rest, rest.length + rangeExtraBytes);
            if (hold(getsToCut, req)) {
                // Stalls again, halfway through the rest
                resp.putHeader("Content-Length", String.valueOf(rest.length))
                        .write(Buffer.buffer(java.util.Arrays.copyOf(rest, rest.length / 2)));
                stalledAt.add(from + rest.length / 2);
                return;
            }
            if (rangesToShorten.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
                // The whole rest announced, half of it sent
                resp.putHeader("Content-Length", String.valueOf(rest.length));
                rest = java.util.Arrays.copyOf(rest, rest.length / 2);
                stalledAt.add(from + rest.length);
            }
            resp.end(Buffer.buffer(rest));
            return;
        }
        if (req.method() == HttpMethod.GET && reply.status() >= 400
                && hold(errorsToStall, req)) {
            resp.putHeader("Content-Length", String.valueOf(body.length))
                    .write(Buffer.buffer(java.util.Arrays.copyOf(body, body.length / 2)));
            return;
        }
        if (req.method() == HttpMethod.GET && reply.status() == 200
                && getsToCut.getAndUpdate(n -> Math.max(0, n - 1)) > 0) {
            resp.putHeader("Content-Length", String.valueOf(body.length));
            if (changeOnCut) {
                if (etag != null) etag = "\"changed\"";
                if (lastModified != null) lastModified = "Tue, 29 Sep 2026 08:11:30 GMT";
                var changed = new byte[body.length];
                for (int i = 0; i < body.length; i++) changed[i] = body[body.length - 1 - i];
                routes.put(key, new Reply(200, changed, reply.location(), reply.checksumHeader()));
            }
            var cutAt = cutBeforeBody ? 0 : body.length / 2;
            var resumed = cutGate;
            req.connection().closeHandler(v -> cutConnectionsClosed.incrementAndGet());
            // Held only if neither closed nor resumed
            if (!cutByClosing && resumed == null) heldConnections.add(req.connection());
            resp.write(Buffer.buffer(java.util.Arrays.copyOf(body, cutAt)))
                    .onComplete(written -> {
                        if (cutByClosing) req.connection().close();
                    });
            if (!cutByClosing) stalledAt.add(cutAt);
            if (resumed != null) {
                var context = vertx.getOrCreateContext();
                resumed.thenRun(() -> context.runOnContext(
                        v -> resp.end(Buffer.buffer(java.util.Arrays.copyOfRange(body, cutAt, body.length)))));
            }
            return;
        }
        if (chunkedBodies && req.method() == HttpMethod.GET && reply.status() == 200) {
            resp.setChunked(true);
            var piece = Math.max(1, body.length / 8);
            for (int at = 0; at < body.length; at += piece) {
                resp.write(Buffer.buffer(java.util.Arrays.copyOfRange(body, at, Math.min(body.length, at + piece))));
            }
            resp.end();
            return;
        }
        resp.end(Buffer.buffer(body));
    }

    @AfterAll
    static void stop() throws Exception {
        try {
            if (proxy != null) proxy.stop();
            if (vertx != null) vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        } finally {
            System.setProperty("user.home", origHome);
        }
    }

    @BeforeEach
    void reset() throws Exception {
        CLOCK.forget();
        routes.clear();
        hits.clear();
        headVersions.clear();
        headConnections.clear();
        lastHeadConnection = null;
        stalledConnection = null;
        resetHoldBudgets();
        redirectToTrickle = null;
        headsAnswered.set(0);
        cutByClosing = false;
        honourRange = true;
        rangesAsked.clear();
        ifRangesAsked.clear();
        getConnections.clear();
        etag = null;
        lastModified = null;
        date = null;
        retryAfter = null;
        rangesToShorten.set(0);
        changeOnCut = false;
        ignoreIfRange = false;
        rangeEncoding = null;
        encoding = null;
        negotiates = false;
        acceptEncodings.clear();
        rangeExtraBytes = 0;
        proxy.upstream.probeReadIdleSeconds = 1;
        cutBeforeBody = false;
        cutGate = null;
        stalledAt.clear();
        cutConnectionsClosed.set(0);
        rangesToRefuse.set(0);
        rangesToDrop.set(0);
        rangesDropped.set(0);
        proxy.artifactCache.downloadIdleSeconds = 20;
        proxy.upstream.clientSilenceBudgetMillis = 110_000;
        proxy.artifactCache.maxBackgroundConfirmations = 16;
        // Most tests are about confirming a hit; the tiers that skip it have tests of their own
        proxy.artifactCache.artifactCacheTiers = ArtifactCacheTiers.CONFIRM_EVERY_HIT;
        proxy.artifactCache.logCacheStats();
        proxy.artifactCache.useRepositories(CachedRepository.BUILT_IN);
        proxy.artifactCache.warnedHeaderless.clear();
        proxy.artifactCache.warnedOverExpanding.clear();
        proxy.artifactCache.diskReserve = null;
        chunkedBodies = false;
        online();
        for (var dir : new Path[] {Environment.mavenCacheDir(), Environment.gradleCacheDir(),
                Environment.m2Repository()}) {
            // user.home is JVM-global: never let a stray value point this at a real ~/.m2
            assertTrue(dir.startsWith(tempHome), dir + " is outside the test home");
            await(dir + " to be deleted", () -> deleteOnceIdle(dir));
        }
    }

    /**
     * A test's own await can end before its confirmation leaves the set; left there, its key makes the next
     * test's confirmation of the same path a no-op (#1499). Drained against this test's own fixture, and
     * charged to it if it never ends. The drain releases every held request each time it checks. Nothing is left
     * to hold a retry, so a test that fails while one is held reports that failure, not this drain's timeout as well.
     * The drain sees only keys in the set. In a backoff a confirmation completes at once, its add and remove one
     * synchronous call, so its key is there only while the serving callback runs; one that callback has yet to
     * queue is not waited for.
     */
    @AfterEach
    void drainBackgroundConfirmations() throws Exception {
        resetHoldBudgets();
        openGates();
        // Closed and removed in one pass, on every check: the event loop can still add a cut it began serving,
        // which a clear() after a snapshot, or a single pass, would leave open to hold this drain until it times out
        awaitBackgroundConfirmations(proxy, () -> {
            for (var held = heldConnections.iterator(); held.hasNext(); ) {
                held.next().close();
                held.remove();
            }
        });
    }

    /** Every request held at a gate is answered, a body cut at {@link #cutGate} goes on, and none is held again. */
    static void openGates() {
        gates.values().forEach(gate -> gate.complete(null));
        gates.clear();
        arrivalGates.values().forEach(gate -> gate.complete(null));
        arrivalGates.clear();
        var cut = cutGate;
        cutGate = null;
        if (cut != null) cut.complete(null);
    }

    /** No request is left to hold: what {@link #hold} counts down. */
    static void resetHoldBudgets() {
        headsToStall.set(0);
        getsToIgnore.set(0);
        getsToThrottle.set(0);
        throttleRetryAfter = null;
        throttledAt.clear();
        getsToCut.set(0);
        errorsToStall.set(0);
    }

    /** Every background confirmation queued or in flight has finished, for a class sharing one proxy. */
    static void awaitBackgroundConfirmations(MitmProxy proxy) throws Exception {
        awaitBackgroundConfirmations(proxy, () -> {});
    }

    /** As {@link #awaitBackgroundConfirmations(MitmProxy)}, running {@code release} before every check. */
    static void awaitBackgroundConfirmations(MitmProxy proxy, Runnable release) throws Exception {
        await("this test's background confirmations to finish", () -> {
            release.run();
            var cache = proxy.artifactCache;
            // Joined lookups too: one left in flight would answer the next test's request from this one's routes.
            // And commits: one moves its download into place before writing the sidecar, so with no temp file
            // left the next test's reset deletes the directory under it and counts its failure as that test's
            return cache.backgroundConfirmations.isEmpty() && cache.confirmations.isEmpty()
                    && cache.sidecarSettles.isEmpty() && cache.hostImports.isEmpty() && cache.npmLookups.isEmpty()
                    && cache.committing.isEmpty();
        });
    }

    /**
     * A download is committed after its response ends, so the previous test can leave one
     * running; deleting under it fails the walk (DirectoryNotEmpty) or lets it write into
     * the next test. Each in-flight store holds a {@code .tmp} beside its target until it
     * moves the download into place, so wait for none to be left, and retry if one still races
     * the walk. A commit still writing its sidecar after that move holds no temp file yet; the
     * previous test's {@link #awaitBackgroundConfirmations} drain waits for those.
     */
    static boolean deleteOnceIdle(Path dir) {
        try {
            if (!noDownloadInFlight(dir)) return false;
            FileTrees.delete(dir);
        } catch (IOException | UncheckedIOException e) {
            return false;
        }
        return !Files.exists(dir);
    }

    /**
     * Whether no download (or sidecar write) has a temp file under {@code dir}: each one ends by renaming or
     * deleting it. A file that vanishes mid-walk means something is still moving there, so that answers no
     * (ask again) rather than failing.
     */
    static boolean noDownloadInFlight(Path dir) throws IOException {
        if (!Files.isDirectory(dir)) return true;
        try (var files = Files.walk(dir)) {
            return files.noneMatch(f -> f.getFileName().toString().endsWith(".tmp"));
        } catch (NoSuchFileException e) {
            return false;
        } catch (UncheckedIOException e) {
            if (e.getCause() instanceof NoSuchFileException) return false;
            throw e;
        }
    }

    // --- helpers ---

    /** Every repository host goes to the mock, through the same hook the benchmark uses. */
    static void online() {
        proxy.upstream.clearBackoffs();
        for (var host : REPOSITORY_HOSTS) {
            online(host);
        }
    }

    static void online(String host) {
        assertTrue(ProxyMain.applyBenchUpstream(proxy, host + "=127.0.0.1:" + upstreamPort, ""));
    }

    /** Every repository host goes to {@link #refused}, so every connection is refused. */
    static void offline() {
        for (var host : REPOSITORY_HOSTS) {
            proxy.overrideUpstream(host, refused.getHostString(), refused.getPort());
        }
    }

    record Response(int status, byte[] body, String checksumHeader, io.vertx.core.MultiMap headers) {
        String text() {
            return new String(body, StandardCharsets.UTF_8);
        }
    }

    static Response get(String host, String path) throws Exception {
        return getAsync(host, path).toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    /** The answer to a request sent with {@link #getAsync}. */
    static Response answerTo(Future<Response> sent) throws Exception {
        return sent.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    static Future<Response> getAsync(String host, String path) {
        return sendAsync(host, path, resp -> resp.body().map(b -> new Response(resp.statusCode(), b.getBytes(),
                resp.getHeader("X-Checksum-SHA1"), resp.headers())));
    }

    /** A GET through the proxy that sends {@code Accept-Encoding: <accepted>}. */
    static Response getAccepting(String host, String path, String accepted) throws Exception {
        return requestAsync(host, path, req -> req.putHeader("Accept-Encoding", accepted).send()
                        .compose(resp -> resp.body().map(b -> new Response(resp.statusCode(), b.getBytes(),
                                resp.getHeader("X-Checksum-SHA1"), resp.headers()))))
                .toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    /** A GET through the proxy, its response handled by {@code read}, all on the client's context. */
    static <T> Future<T> sendAsync(String host, String path,
                                   Function<io.vertx.core.http.HttpClientResponse, Future<T>> read) {
        return requestAsync(host, path, req -> req.send().compose(read));
    }

    /** A GET through the proxy, sent (or not) by {@code send}, on the client's context. */
    static <T> Future<T> requestAsync(String host, String path, Function<HttpClientRequest, Future<T>> send) {
        return requestAsync(client, host, path, send);
    }

    /** As above, through {@code through} rather than the class's own client. */
    static <T> Future<T> requestAsync(HttpClient through, String host, String path,
                                      Function<HttpClientRequest, Future<T>> send) {
        var options = new RequestOptions()
                .setMethod(HttpMethod.GET)
                .setServer(SocketAddress.inetSocketAddress(mitmPort, "127.0.0.1"))
                .setHost(host)
                .setPort(443)
                .setURI(path);
        return onClientContext(() -> through.request(options).compose(send));
    }

    static void publish(String host, String path, String content, String algorithm, String extension)
            throws Exception {
        var bytes = content.getBytes(StandardCharsets.UTF_8);
        routes.put(host + " " + path, new Reply(200, bytes, null));
        routes.put(host + " " + path + extension, new Reply(200, hex(algorithm, bytes).getBytes(), null));
    }

    /** Like the real repositories: Central also sends X-Checksum-SHA1, the plugin portal doesn't. */
    static void publishJar(String host, String path, String content) throws Exception {
        publish(host, path, content, "SHA-1", ".sha1");
        if (host.equals(CENTRAL)) {
            var bytes = content.getBytes(StandardCharsets.UTF_8);
            routes.put(host + " " + path, new Reply(200, bytes, null, hex("SHA-1", bytes)));
        }
    }

    static String hex(String algorithm, byte[] content) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance(algorithm).digest(content));
    }

    static int hitsOn(String host, String path) {
        return count("GET", host, path);
    }

    static int headsOn(String host, String path) {
        return count("HEAD", host, path);
    }

    static int count(String method, String host, String path) {
        var n = hits.get(method + " " + host + " " + path);
        return n == null ? 0 : n.get();
    }

    static Path cached(String host, String path) {
        return Environment.mavenCacheDir().resolve(host).resolve(path.substring(1));
    }

    @FunctionalInterface
    interface Condition {
        boolean holds() throws Exception;
    }

    /** Samples often ({@link Eventually}), so a wait lasts barely longer than the condition takes. */
    static void await(String what, Condition condition) throws Exception {
        awaitOr(what, condition, () -> null);
    }

    /** As {@link #await}, a timeout also reporting {@code state}, read when it happens. */
    static void awaitOr(String what, Condition condition, Supplier<String> state) throws Exception {
        Eventually.await(what, AWAIT, condition::holds, state);
    }

    static final Duration AWAIT = Duration.ofSeconds(5);

    /** Commits happen after the response ends, on a worker thread. */
    static void awaitFile(Path file, String content) throws Exception {
        Eventually.await(file + " to hold " + content, AWAIT,
                () -> Files.isRegularFile(file) && Files.readString(file).equals(content));
    }

    /**
     * A checksum sidecar lands just after its artifact (VerifiedArtifactStore commits it last,
     * for crash safety), so seeing the artifact does not mean the sidecar is there yet.
     */
    static void awaitSidecar(Path file) throws Exception {
        await(file + " to exist", () -> Files.isRegularFile(file));
    }

    /**
     * A jar cached with its stored .sha1, for a test whose premise is that stored copy:
     * {@link #awaitFile} alone can return before the sidecar lands (see {@link #awaitSidecar}).
     */
    static void awaitStoredJar(String host, String path, String content) throws Exception {
        awaitFile(cached(host, path), content);
        awaitSidecar(Sidecar.SHA1.storedFile(cached(host, path)));
    }

    /**
     * Returns once every download into {@code dir} whose answer a client has whole is committed or dropped.
     * With a {@code Content-Length} the client has the body before the entry in {@code committing} is made,
     * so an empty map alone can mean the commit has not begun. The temp file is there from before the first
     * byte until the commit, which has made its entry by then, takes it: so it is looked for first.
     */
    static void awaitDownloadsSettled(MitmProxy proxy, Path dir) throws Exception {
        await("the downloads into " + dir + " to be committed or dropped",
                () -> noDownloadInFlight(dir) && proxy.artifactCache.committing.isEmpty());
    }

    static void assertStaysPresent(Path file, String content) throws Exception {
        awaitDownloadsSettled(proxy, file.getParent());
        assertEquals(content, Files.readString(file), file + " should have stayed cached");
    }

    static void assertStaysAbsent(Path file) throws Exception {
        awaitDownloadsSettled(proxy, file.getParent());
        assertFalse(Files.exists(file), file + " should not have been cached");
    }

    // --- tests ---

    /** Declare {@link #DECLARED} in config.yaml as {@code entry} describes it, and reload, as the watcher would. */
    static void declare(String entry) throws Exception {
        Files.writeString(tempHome.resolve(".config/incus-spawn/config.yaml"), "maven-repositories:\n"
                + "  - url: https://" + DECLARED + "/repo/\n" + entry.indent(4));
        proxy.reload();
        proxy.artifactCache.artifactCacheTiers = ArtifactCacheTiers.CONFIRM_EVERY_HIT;
    }

    /** A jar on {@link #DECLARED}, with the checksum header Artifactory sends. */
    static void publishDeclared(String content) throws Exception {
        publish(DECLARED, DECLARED_JAR, content, "SHA-1", ".sha1");
        var bytes = content.getBytes(StandardCharsets.UTF_8);
        routes.put(DECLARED + " " + DECLARED_JAR, new Reply(200, bytes, null, hex("SHA-1", bytes)));
    }

    @Test
    void aDeclaredRepositoryIsCachedAndConfirmedAsItsEntrySays() throws Exception {
        declare("""
                access: public
                confirm: checksum-header
                replaces-releases: false
                """);
        publishDeclared("v1");
        assertEquals("v1", get(DECLARED, DECLARED_JAR).text());
        awaitFile(cached(DECLARED, DECLARED_JAR), "v1");

        hits.clear();
        var hit = get(DECLARED, DECLARED_JAR);
        assertEquals("v1", hit.text());
        assertEquals(1, headsOn(DECLARED, DECLARED_JAR), "its tiers default to 0, so the hit is confirmed first");
        assertEquals(0, hitsOn(DECLARED, DECLARED_JAR), "served from the cache");
    }

    @Test
    void aWellKnownRepositoryIsCachedWithNothingInConfigYaml() throws Exception {
        Files.writeString(tempHome.resolve(".config/incus-spawn/config.yaml"), "");
        proxy.reload();
        proxy.artifactCache.artifactCacheTiers = ArtifactCacheTiers.CONFIRM_EVERY_HIT;
        publish(WELL_KNOWN, WELL_KNOWN_JAR, "v1", "SHA-1", ".sha1");
        assertEquals("v1", get(WELL_KNOWN, WELL_KNOWN_JAR).text());
        awaitStoredJar(WELL_KNOWN, WELL_KNOWN_JAR, "v1");

        hits.clear();
        assertEquals("v1", get(WELL_KNOWN, WELL_KNOWN_JAR).text());
        assertEquals(0, hitsOn(WELL_KNOWN, WELL_KNOWN_JAR), "served from the cache");
        assertEquals(1, hitsOn(WELL_KNOWN, WELL_KNOWN_JAR + ".sha1"), "confirmed by its sidecar first, as a declared entry's tiers say");
    }

    @Test
    void aDeclaredRepositorysOwnTiersOutrankTheConfiguredOnes() throws Exception {
        declare("""
                access: public
                confirm: checksum-header
                replaces-releases: false
                fresh: 1d
                max-stale: 7d
                """);
        publishDeclared("v1");
        get(DECLARED, DECLARED_JAR);
        awaitStoredJar(DECLARED, DECLARED_JAR, "v1");

        hits.clear();
        assertEquals("v1", get(DECLARED, DECLARED_JAR).text());
        assertEquals(0, headsOn(DECLARED, DECLARED_JAR), "fresh for a day, whatever artifact-cache: says");
    }

    @Test
    void aPathOutsideTheDeclaredPrefixIsRelayedUncached() throws Exception {
        declare("""
                access: public
                confirm: checksum-header
                replaces-releases: false
                """);
        var outside = "/other/org/example/lib/1.0/lib-1.0.jar";
        routes.put(DECLARED + " " + outside, new Reply(200, "x".getBytes(), null, hex("SHA-1", "x".getBytes())));
        assertEquals("x", get(DECLARED, outside).text());
        get(DECLARED, outside);
        assertEquals(2, hitsOn(DECLARED, outside));
        assertFalse(Files.exists(cached(DECLARED, outside)));
    }

    @Test
    void aRepositoryThatReplacesReleasesIsNeverServedOffline() throws Exception {
        declare("""
                access: public
                confirm: checksum-header
                replaces-releases: true
                """);
        publishDeclared("v1");
        get(DECLARED, DECLARED_JAR);
        awaitFile(cached(DECLARED, DECLARED_JAR), "v1");

        offline();
        var answer = get(DECLARED, DECLARED_JAR);
        assertNotEquals(200, answer.status(), "a copy it may have replaced is not served on a past confirmation");
        assertNotEquals("v1", answer.text());
    }

    @Test
    void aDeclaredChecksumHeaderThatNeverComesIsNamedAndNothingUnsoundIsCached() throws Exception {
        declare("""
                access: public
                confirm: checksum-header
                replaces-releases: true
                """);
        // As Nexus 3 answers: the .sha1 beside the jar, no X-Checksum-SHA1 header
        publish(DECLARED, DECLARED_JAR, "v1", "SHA-1", ".sha1");
        assertEquals("v1", get(DECLARED, DECLARED_JAR).text());
        // Named once the download is verified, which may end after the client has the body
        await("the declaration to be named in the log", () -> proxy.artifactCache.warnedHeaderless.contains("https://" + DECLARED + "/repo/"));
        assertFalse(Files.exists(cached(DECLARED, DECLARED_JAR)),
                "a sidecar is no sound check where releases are replaced, so nothing is cached");
        assertEquals(0, hitsOn(DECLARED, DECLARED_JAR + ".sha1"));
    }

    @Test
    void aRequestWithItsOwnCredentialToADeclaredPublicRepositoryIsNeverCached() throws Exception {
        declare("""
                access: public
                confirm: checksum-header
                replaces-releases: false
                """);
        publishDeclared("v1");
        var answer = requestAsync(DECLARED, DECLARED_JAR, req -> req.putHeader("Authorization", "Basic dXNlcjpwYXNz")
                .send().compose(resp -> resp.body().map(b -> resp.statusCode())))
                .toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
        assertEquals(200, answer);
        // The relay has ended once the client has the body; nothing was stored on the way
        assertFalse(Files.exists(cached(DECLARED, DECLARED_JAR)),
                "what a credential reads may be private, and the cache is every instance's");
    }

    @Test
    void centralMissIsOneGetVerifiedAgainstItsOwnChecksumHeader() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        var miss = get(CENTRAL, JAR);
        assertEquals("v1", miss.text());
        assertEquals(hex("SHA-1", "v1".getBytes()), miss.checksumHeader(), "upstream's header is passed on");
        awaitStoredJar(CENTRAL, JAR, "v1");
        assertEquals(1, hitsOn(CENTRAL, JAR));
        assertEquals(0, headsOn(CENTRAL, JAR), "no HEAD when nothing is cached");
        assertEquals(0, hitsOn(CENTRAL, JAR + ".sha1"));
    }

    @Test
    void centralHitIsConfirmedWithOneHead() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitFile(cached(CENTRAL, JAR), "v1");

        hits.clear();
        var hit = get(CENTRAL, JAR);
        assertEquals("v1", hit.text());
        assertEquals(hex("SHA-1", "v1".getBytes()), hit.checksumHeader(),
                "the fresh upstream checksum lets Maven skip its .sha1 request");
        assertEquals(1, headsOn(CENTRAL, JAR));
        assertEquals(0, hitsOn(CENTRAL, JAR));
        assertEquals(0, hitsOn(CENTRAL, JAR + ".sha1"));
    }

    /** Cache the jars, then confirm them all at once: no HEAD is answered before {@code together} have arrived. */
    static void confirmConcurrently(List<String> jars, int together) throws Exception {
        for (var jar : jars) {
            publishJar(CENTRAL, jar, jar);
            get(CENTRAL, jar);
            awaitFile(cached(CENTRAL, jar), jar);
        }
        proxy.upstream.probeReadIdleSeconds = 20; // the first HEAD waits for the others, on a loaded host too
        var enoughArrived = new CompletableFuture<Void>();
        for (var jar : jars) gates.put("HEAD " + CENTRAL + " " + jar, enoughArrived);
        var sent = Future.all(jars.stream().map(jar -> getAsync(CENTRAL, jar)).toList());
        await(together + " HEADs to be waiting at once",
                () -> jars.stream().filter(jar -> headsOn(CENTRAL, jar) == 1).count() >= together);
        enoughArrived.complete(null);
        var responses = sent.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
        for (int i = 0; i < jars.size(); i++) {
            assertEquals(jars.get(i), responses.<Response>resultAt(i).text());
            assertNotNull(responses.<Response>resultAt(i).checksumHeader(), "confirmed by upstream");
        }
    }

    static List<String> jars(int n) {
        return java.util.stream.IntStream.range(0, n)
                .mapToObj(i -> "/maven2/org/example/lib" + i + "/1.0/lib" + i + "-1.0.jar").toList();
    }

    @Test
    void concurrentConfirmationsShareHttp2Connections() throws Exception {
        // One confirmation first, so the burst finds the connection already open
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitFile(cached(CENTRAL, JAR), "v1");
        get(CENTRAL, JAR);

        var jars = jars(6);
        confirmConcurrently(jars, jars.size());
        assertEquals(Set.of(HttpVersion.HTTP_2), headVersions);
        // Over HTTP/1.1 each concurrent HEAD needs a connection of its own. The pool may still
        // hold connections from earlier tests, so this asserts sharing, not an exact count.
        assertTrue(headConnections.size() < jars.size(),
                jars.size() + " concurrent HEADs on " + headConnections.size() + " connections");
    }

    @Test
    void confirmationsToAnHttp1UpstreamRunInParallel() throws Exception {
        assertTrue(ProxyMain.applyBenchUpstream(proxy, CENTRAL + "=127.0.0.1:" + h1UpstreamPort, ""));
        // One at a time, the first HEAD would wait for the others for ever. Not all 8: the pool opens as many
        // connections at first as it may over HTTP/2, which is 4, and further ones as it finds them to be HTTP/1.1
        confirmConcurrently(jars(8), 4);
        assertEquals(Set.of(HttpVersion.HTTP_1_1), headVersions);
        assertTrue(headConnections.size() > 1, "HEADs spread over " + headConnections.size() + " connection(s)");
    }

    @Test
    void silentlyDeadConnectionIsReplacedBeforeTheHitTimesOut() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitFile(cached(CENTRAL, JAR), "v1");
        get(CENTRAL, JAR);

        headsToStall.set(1);
        long start = System.nanoTime();
        var hit = get(CENTRAL, JAR);
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertEquals("v1", hit.text());
        assertNotNull(hit.checksumHeader(), "confirmed on a new connection, not served unconfirmed");
        assertNotNull(stalledConnection, "a HEAD was stalled");
        assertNotSame(stalledConnection, lastHeadConnection, "the retry went to another connection");
        assertTrue(ms < 10_000, "took " + ms + "ms");
    }

    @Test
    void aHealthyPooledConnectionIdleForLongIsNotClosedUnderAnAnswer() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        assertNotEquals(ArtifactCacheHandler.SidecarAnswer.UNREACHABLE, confirm());
        var pooled = lastHeadConnection;

        // Idle for 1.6 read-idle periods, then an answer that takes 0.6 of one: well inside the
        // period counted from the HEAD, across the one counted from the connection's last read (#1007)
        proxy.upstream.probeReadIdleSeconds = 15;
        CLOCK.advance(Duration.ofSeconds(24));
        var heads = headsAnswered.get();
        var arrived = headsOn(CENTRAL, JAR);
        var answer = new CompletableFuture<Void>();
        gates.put("HEAD " + CENTRAL + " " + JAR, answer);
        var confirming = confirmAsync();
        Eventually.await("the HEAD to reach upstream", () -> headsOn(CENTRAL, JAR) > arrived);
        CLOCK.advance(Duration.ofSeconds(9));
        EventLoops.turn(vertx); // a close that this made due has happened before the answer
        answer.complete(null);
        assertNotEquals(ArtifactCacheHandler.SidecarAnswer.UNREACHABLE,
                confirming.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS));
        assertEquals(heads + 1, headsAnswered.get(), "one HEAD, not retried");
        assertSame(pooled, lastHeadConnection, "on the pooled connection");
    }

    @Test
    void aRedirectBodyThatTricklesInDoesNotCloseTheConnection() throws Exception {
        var zip = "zip".getBytes(StandardCharsets.UTF_8);
        routes.put(GRADLE + " " + DIST + ".sha256",
                new Reply(301, null, "https://" + GRADLE_DOWNLOADS + DIST + ".sha256"));
        routes.put(GRADLE_DOWNLOADS + " " + DIST + ".sha256", new Reply(200, hex("SHA-256", zip).getBytes(), null));
        var redirect = new CompletableFuture<HttpServerResponse>();
        redirectToTrickle = redirect;
        proxy.upstream.probeReadIdleSeconds = 15;

        // The body takes 2.4 periods, each chunk well inside one: reads count, not the time since the request (#1007)
        var fetching = onClientContext(() -> proxy.artifactCache.fetchSidecar(GRADLE, DIST + ".sha256"));
        var body = redirect.get(10, TimeUnit.SECONDS);
        for (int chunk = 0; chunk < 6; chunk++) {
            body.write("x").toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            for (int i = 0; i < 3; i++) EventLoops.turn(vertx); // the proxy has read it
            CLOCK.advance(Duration.ofSeconds(6));
            EventLoops.turn(vertx); // a close that this made due has happened
        }
        assertFalse(body.closed(), "the connection was closed under a body still coming");
        body.end();
        var answer = fetching.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
        assertEquals(200, answer.status());
        assertEquals(1, hitsOn(GRADLE, DIST + ".sha256"), "not retried");
    }

    // --- confirmation tiers (artifact-cache: fresh / max-stale) ---

    /**
     * Switch to the default tiers and cache {@code content} at {@code path}, as a first
     * request would. Returns the stored checksum, whose mtime is the confirmation time.
     */
    static Path cacheJar(String host, String path, String content) throws Exception {
        proxy.artifactCache.artifactCacheTiers = ArtifactCacheTiers.DEFAULT;
        publishJar(host, path, content);
        get(host, path);
        awaitStoredJar(host, path, content);
        return Sidecar.SHA1.storedFile(cached(host, path));
    }

    /** A loopback address a connect is refused at ({@link #refused}), on none of the ports in {@code avoid}. */
    static InetSocketAddress refusedLoopback(Set<Integer> avoid) throws Exception {
        InetSocketAddress address;
        do {
            try (var closed = new Socket()) {
                closed.bind(new InetSocketAddress("127.0.0.1", 0));
                address = (InetSocketAddress) closed.getLocalSocketAddress();
            }
        } while (avoid.contains(address.getPort()));
        return address;
    }

    /** Make an artifact look last confirmed {@code age} ago. */
    static void confirmedAgo(Path storedChecksum, Duration age) throws Exception {
        Files.setLastModifiedTime(storedChecksum, FileTime.from(Instant.now().minus(age)));
    }

    @Test
    void freshHitIsServedWithoutAskingUpstream() throws Exception {
        cacheJar(CENTRAL, JAR, "v1");

        // Even a republish goes unseen while the confirmation is fresh: that is the trade
        publishJar(CENTRAL, JAR, "v2");
        hits.clear();
        var hit = get(CENTRAL, JAR);
        assertEquals("v1", hit.text());
        assertEquals(hex("SHA-1", "v1".getBytes()), hit.checksumHeader(),
                "the stored checksum goes out, so Maven skips its .sha1 request");
        assertEquals(0, headsOn(CENTRAL, JAR));
        assertEquals(0, hitsOn(CENTRAL, JAR));
        assertTrue(proxy.artifactCache.cacheStats.drain().contains("(1 served on a fresh confirmation)"));
    }

    /**
     * A hit served on a trusted confirmation and one confirmed first both open the copy on a
     * worker, never on the event loop that every instance's connections share, and the proxy
     * closes it once it is sent.
     */
    @Test
    void hitsAreOpenedOffTheEventLoopAndClosed() throws Exception {
        var stored = cacheJar(CENTRAL, JAR, "v1");
        var trustedHeader = hex("SHA-1", "v1".getBytes());

        try (var opener = RecordingOpener.install()) {
            var trusted = get(CENTRAL, JAR);
            confirmedAgo(stored, Duration.ofDays(8));
            var confirmed = get(CENTRAL, JAR);

            assertEquals("v1", trusted.text());
            assertEquals(trustedHeader, trusted.checksumHeader());
            assertEquals("v1", confirmed.text());
            assertEquals(1, headsOn(CENTRAL, JAR), "past max-stale the copy is confirmed first");
            assertEquals(2, opener.opened.size(), opener.opened.toString());
            assertTrue(opener.opened.stream().allMatch(o -> o.file().equals(cached(CENTRAL, JAR))), opener.opened.toString());
            Eventually.await("each copy opened off the event loop and closed after its send",
                    opener::allOffTheEventLoopAndClosed);
        }
    }

    /**
     * A copy that cannot be opened is not served on its trusted confirmation: it goes through the
     * confirm-first path, and when it still cannot be read upstream serves the artifact, as it does
     * an npm tarball that cannot be read (#3166).
     */
    @Test
    void aCopyThatCannotBeOpenedIsConfirmedFirstThenFetched() throws Exception {
        cacheJar(CENTRAL, JAR, "v1");
        hits.clear();

        try (var opener = RecordingOpener.install()) {
            opener.failWith = new java.nio.file.AccessDeniedException(JAR);
            var answer = get(CENTRAL, JAR);

            assertEquals("200 v1", answer.status() + " " + answer.text());
            assertEquals(hex("SHA-1", answer.body()), answer.checksumHeader(), "upstream's header for upstream's bytes");
            assertEquals(1, headsOn(CENTRAL, JAR), "the copy was not confirmed before the second open");
            assertEquals(1, hitsOn(CENTRAL, JAR), "upstream serves it in place of the copy");
            assertEquals(2, opener.opened.size(), opener.opened.toString());
        }
        assertEquals("v1", get(CENTRAL, JAR).text(), "the copy is served again once it opens");
    }

    @Test
    void hitSummaryIsLoggedOnceTheIntervalPasses() throws Exception {
        cacheJar(CENTRAL, JAR, "v1");
        var interval = proxy.artifactCache.cacheStatsIntervalMs;
        proxy.artifactCache.cacheStatsIntervalMs = 200;
        try {
            // Nothing is pending after reset(), so this hit schedules the summary
            get(CENTRAL, JAR);
            assertEquals(1, proxy.artifactCache.cacheStats.pending());
            await("the summary to drain the counts", () -> proxy.artifactCache.cacheStats.pending() == 0);
            // And the next hit schedules another one
            get(CENTRAL, JAR);
            await("the next summary", () -> proxy.artifactCache.cacheStats.pending() == 0);
        } finally {
            proxy.artifactCache.cacheStatsIntervalMs = interval;
        }
    }

    @Test
    void freshSidecarIsServedFromTheStore() throws Exception {
        cacheJar(CENTRAL, JAR, "v1");

        hits.clear();
        var sidecar = get(CENTRAL, JAR + ".sha1");
        assertEquals(200, sidecar.status());
        assertEquals(hex("SHA-1", "v1".getBytes()), sidecar.text());
        assertEquals(0, hitsOn(CENTRAL, JAR + ".sha1"));
        assertEquals(0, headsOn(CENTRAL, JAR));
    }

    @Test
    void staleHitIsServedAtOnceAndConfirmedInTheBackground() throws Exception {
        var stored = cacheJar(CENTRAL, JAR, "v1");
        confirmedAgo(stored, Duration.ofHours(3));

        hits.clear();
        proxy.upstream.probeReadIdleSeconds = 20; // so the held HEAD is not asked again
        var answer = new CompletableFuture<Void>();
        gates.put("HEAD " + CENTRAL + " " + JAR, answer);
        var hit = get(CENTRAL, JAR);
        assertEquals("v1", hit.text());
        assertEquals(0, headsAnswered.get(), "served before its HEAD was answered");
        assertTrue(proxy.artifactCache.cacheStats.drain().contains("(1 served while confirming again)"));

        answer.complete(null);
        await("the confirmation to be renewed", () -> Duration.between(
                Files.getLastModifiedTime(stored).toInstant(), Instant.now()).toMinutes() < 1);
        assertEquals(1, headsOn(CENTRAL, JAR));
        get(CENTRAL, JAR);
        assertEquals(1, headsOn(CENTRAL, JAR), "renewed, so fresh again");
    }

    @Test
    void mavenCentralCopyIsTrustedLongerWhileArtifactCacheIsUnset() throws Exception {
        var stored = cacheJar(CENTRAL, JAR, "v1");
        proxy.artifactCache.artifactCacheTiers = null;
        confirmedAgo(stored, Duration.ofHours(3));

        publishJar(CENTRAL, JAR, "v2");
        hits.clear();
        assertEquals("v1", get(CENTRAL, JAR).text(), "within Central's own fresh, past the default's");
        assertTrue(proxy.artifactCache.cacheStats.drain().contains("(1 served on a fresh confirmation)"),
                "no confirmation, not even in the background");
        assertEquals(0, headsOn(CENTRAL, JAR));

        confirmedAgo(stored, Duration.ofHours(13));
        assertEquals("v1", get(CENTRAL, JAR).text(), "the stale tier serves before it checks");
        await("the background confirmation", () -> headsOn(CENTRAL, JAR) >= 1);
    }

    @Test
    void aConfiguredArtifactCacheReplacesCentralsLongerTiers() throws Exception {
        var stored = cacheJar(CENTRAL, JAR, "v1");
        // Only max-stale set: Central's longer fresh must not raise it
        proxy.artifactCache.artifactCacheTiers = ArtifactCacheTiers.configured(
                dev.incusspawn.config.Jjq.spawnConfig("artifact-cache: {max-stale: 1h}"));
        confirmedAgo(stored, Duration.ofHours(3));

        publishJar(CENTRAL, JAR, "v2");
        hits.clear();
        assertEquals("v2", get(CENTRAL, JAR).text(), "past the configured tiers the change is seen first");
        assertEquals(1, headsOn(CENTRAL, JAR));
    }

    @Test
    void staleHitThatChangedIsEvictedForTheNextRequest() throws Exception {
        var stored = cacheJar(CENTRAL, JAR, "v1");
        confirmedAgo(stored, Duration.ofDays(2));

        publishJar(CENTRAL, JAR, "v2");
        assertEquals("v1", get(CENTRAL, JAR).text(), "the stale tier serves before it checks");
        await("the eviction", () -> !Files.exists(cached(CENTRAL, JAR)));
        assertEquals("v2", get(CENTRAL, JAR).text());
        awaitFile(cached(CENTRAL, JAR), "v2");
    }

    @Test
    void expiredHitIsConfirmedBeforeServing() throws Exception {
        var stored = cacheJar(CENTRAL, JAR, "v1");
        confirmedAgo(stored, Duration.ofDays(8));

        publishJar(CENTRAL, JAR, "v2");
        hits.clear();
        assertEquals("v2", get(CENTRAL, JAR).text(), "past max-stale the change is seen first");
        assertEquals(1, headsOn(CENTRAL, JAR));
        assertNull(proxy.artifactCache.cacheStats.drain(), "an evicted hit is a download, not a cache hit");
    }

    @Test
    void pluginPortalHitsAreAlwaysConfirmedFirst() throws Exception {
        // The Portal can delete a version, so a past confirmation never stands in for one
        cacheJar(PORTAL, PLUGIN_JAR, "p1");

        hits.clear();
        assertEquals("p1", get(PORTAL, PLUGIN_JAR).text());
        assertEquals(1, hitsOn(PORTAL, PLUGIN_JAR + ".sha1"));
        assertTrue(proxy.artifactCache.cacheStats.drain().contains("(1 confirmed first)"));
    }

    @Test
    void aCopyEvictedAfterItsConfirmationIsFetchedAgain() throws Exception {
        // Another request's confirmation may evict the copy between this one's confirmation and its open (#3126)
        cacheJar(PORTAL, PLUGIN_JAR, "p1");
        var copy = cached(PORTAL, PLUGIN_JAR);
        proxy.artifactCache.cacheStats.drain();
        var evicted = evictBeforeItsFirstOpen(copy);
        try {
            hits.clear();
            var hit = get(PORTAL, PLUGIN_JAR);
            assertEquals("200 p1", hit.status() + " " + hit.text());
        } finally {
            CachedFile.opener = CachedFile.READ;
        }
        assertTrue(evicted.get(), "the copy was confirmed, then evicted before its open");
        assertEquals(1, hitsOn(PORTAL, PLUGIN_JAR), "upstream serves it in place of the copy");
        assertNull(proxy.artifactCache.cacheStats.drain(), "an evicted copy is a download, not a cache hit");
        awaitFile(copy, "p1");
    }

    @Test
    void aHostCopyEvictedAfterItsImportIsFetchedAgain() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        var m2 = Environment.m2Repository().resolve("org/example/lib/1.0/lib-1.0.jar");
        Files.createDirectories(m2.getParent());
        Files.writeString(m2, "v1");
        proxy.artifactCache.cacheStats.drain();
        var evicted = evictBeforeItsFirstOpen(cached(CENTRAL, JAR));
        try {
            hits.clear();
            var hit = get(CENTRAL, JAR);
            assertEquals("200 v1", hit.status() + " " + hit.text());
        } finally {
            CachedFile.opener = CachedFile.READ;
        }
        assertTrue(evicted.get(), "the copy was imported, then evicted before its open");
        assertEquals(1, hitsOn(CENTRAL, JAR), "upstream serves it in place of the imported copy");
        assertNull(proxy.artifactCache.cacheStats.drain(), "an evicted copy is a download, not a cache hit");
    }

    @Test
    void aCopyEvictedDuringABackoffIsFetchedLikeAColdMiss() throws Exception {
        // In a backoff the confirmation asks upstream nothing, so a copy gone at its open must be asked for as a miss is
        var stored = cacheJar(CENTRAL, JAR, "v1");
        confirmedAgo(stored, Duration.ofDays(8));
        offline();
        get(CENTRAL, JAR + ".sha1");
        online(CENTRAL);
        assertTrue(proxy.artifactCache.inBackoff(CENTRAL), "a refused connect starts the backoff");
        proxy.artifactCache.cacheStats.drain();

        var evicted = evictBeforeItsFirstOpen(cached(CENTRAL, JAR));
        try {
            hits.clear();
            var hit = get(CENTRAL, JAR);
            assertEquals("200 v1", hit.status() + " " + hit.text());
        } finally {
            CachedFile.opener = CachedFile.READ;
        }
        assertTrue(evicted.get(), "the copy was settled unconfirmed, then evicted before its open");
        assertEquals(1, hitsOn(CENTRAL, JAR), "upstream serves it, backoff or not");
        assertNull(proxy.artifactCache.cacheStats.drain(), "an evicted copy is a download, not a cache hit");
    }

    @Test
    void aCopyReplacedAfterItsConfirmationIsNotServedUnderItsHeader() throws Exception {
        // Another request's download may commit new bytes between this one's confirmation and its open (#3165)
        var stored = cacheJar(CENTRAL, JAR, "v1");
        confirmedAgo(stored, Duration.ofDays(8));
        var copy = cached(CENTRAL, JAR);
        var v2 = hex("SHA-1", "v2".getBytes()).getBytes();
        var replaced = new java.util.concurrent.atomic.AtomicBoolean();
        CachedFile.opener = file -> {
            if (file.equals(copy) && replaced.compareAndSet(false, true)) {
                var download = Files.createTempFile(copy.getParent(), "race-", ".tmp");
                Files.writeString(download, "v2");
                VerifiedArtifactStore.verifyAndCommit(download, copy, Sidecar.SHA1, v2, true, Instant.now());
            }
            return CachedFile.READ.open(file);
        };
        try {
            var hit = get(CENTRAL, JAR);
            assertTrue(replaced.get(), "the copy was confirmed, then replaced before its open");
            assertEquals(200, hit.status());
            assertEquals(hex("SHA-1", hit.body()), hit.checksumHeader(), "the header describes the bytes served");
        } finally {
            CachedFile.opener = CachedFile.READ;
        }
    }

    @Test
    void aCopyReplacedDuringABackoffServesTheNewCopyUnconfirmed() throws Exception {
        // A trusted copy replaced before its open is confirmed first; upstream cannot be asked, so the
        // verified copy cached by then is served, with no checksum header
        cacheJar(CENTRAL, JAR, "v1");
        offline();
        get(CENTRAL, "/org/example/other/1.0/other-1.0.jar");
        online(CENTRAL);
        assertTrue(proxy.artifactCache.inBackoff(CENTRAL), "a refused connect starts the backoff");

        var copy = cached(CENTRAL, JAR);
        var v2 = hex("SHA-1", "v2".getBytes()).getBytes();
        var replaced = new java.util.concurrent.atomic.AtomicBoolean();
        CachedFile.opener = file -> {
            if (file.equals(copy) && replaced.compareAndSet(false, true)) {
                var download = Files.createTempFile(copy.getParent(), "race-", ".tmp");
                Files.writeString(download, "v2");
                VerifiedArtifactStore.verifyAndCommit(download, copy, Sidecar.SHA1, v2, true, Instant.now());
            }
            return CachedFile.READ.open(file);
        };
        try {
            hits.clear();
            var hit = get(CENTRAL, JAR);
            assertTrue(replaced.get(), "the trusted copy was replaced before its open");
            assertEquals("200 v2", hit.status() + " " + hit.text());
            assertNull(hit.checksumHeader(), "an unconfirmed copy goes out with no checksum header");
            assertEquals(0, hitsOn(CENTRAL, JAR), "nothing was asked of upstream during its backoff");
        } finally {
            CachedFile.opener = CachedFile.READ;
        }
    }

    /** Has the proxy's opener delete {@code copy} just before its first open, as a concurrent eviction would. */
    static java.util.concurrent.atomic.AtomicBoolean evictBeforeItsFirstOpen(Path copy) {
        var evicted = new java.util.concurrent.atomic.AtomicBoolean();
        CachedFile.opener = file -> {
            if (file.equals(copy) && evicted.compareAndSet(false, true)) Files.delete(file);
            return CachedFile.READ.open(file);
        };
        return evicted;
    }

    /** Cache the Gradle distribution under the default tiers; returns its stored checksum. */
    static Path cacheDist() throws Exception {
        proxy.artifactCache.artifactCacheTiers = ArtifactCacheTiers.DEFAULT;
        var zip = "gradle-zip".getBytes();
        routes.put(GRADLE + " " + DIST, new Reply(200, zip, null));
        var downloads = "https://" + GRADLE_DOWNLOADS + DIST + ".sha256";
        routes.put(GRADLE + " " + DIST + ".sha256", new Reply(301, null, downloads));
        routes.put(GRADLE_DOWNLOADS + " " + DIST + ".sha256", new Reply(200, hex("SHA-256", zip).getBytes(), null));
        get(GRADLE, DIST);
        var cached = Environment.gradleCacheDir().resolve("gradle-9.0-bin.zip");
        awaitFile(cached, "gradle-zip");
        var stored = Sidecar.SHA256.storedFile(cached);
        awaitSidecar(stored);
        return stored;
    }

    @Test
    void freshHitOnSidecarOnlyDomainAsksNothing() throws Exception {
        cacheDist();

        hits.clear();
        var hit = get(GRADLE, DIST);
        assertEquals("gradle-zip", hit.text());
        assertNull(hit.checksumHeader(), "Gradle sends no checksum header, so none is made up");
        assertEquals(0, hitsOn(GRADLE, DIST + ".sha256"));
        assertEquals(0, hitsOn(GRADLE_DOWNLOADS, DIST + ".sha256"));
    }

    @Test
    void staleSidecarOnlyDomainIsConfirmedInTheBackground() throws Exception {
        confirmedAgo(cacheDist(), Duration.ofHours(3));

        hits.clear();
        assertEquals("gradle-zip", get(GRADLE, DIST).text());
        await("the background .sha256 fetch", () -> hitsOn(GRADLE_DOWNLOADS, DIST + ".sha256") == 1);
    }

    @Test
    void inconclusiveBackgroundConfirmationExpiresTheCopy() throws Exception {
        var stored = cacheJar(CENTRAL, JAR, "v1");
        confirmedAgo(stored, Duration.ofHours(3));

        // A 403 says nothing about the artifact: neither renew nor evict, but stop trusting it
        routes.put(CENTRAL + " " + JAR, new Reply(403, null, null));
        assertEquals("v1", get(CENTRAL, JAR).text());
        await("the confirmation to expire",
                () -> Files.getLastModifiedTime(stored).toInstant().equals(Instant.EPOCH));
        assertTrue(Files.exists(cached(CENTRAL, JAR)), "not evicted");
    }

    @Test
    void backgroundConfirmationsPastTheLimitWaitTheirTurn() throws Exception {
        proxy.artifactCache.maxBackgroundConfirmations = 1;
        var jars = List.of(JAR, "/maven2/org/example/b/1.0/b-1.0.jar", "/maven2/org/example/c/1.0/c-1.0.jar");
        for (var jar : jars) confirmedAgo(cacheJar(CENTRAL, jar, jar), Duration.ofHours(3));

        hits.clear();
        // The first HEAD is held until the other two are seen queued behind it: no timing decides the order.
        // Held past the read-idle check, its connection would be closed and the HEAD retried.
        proxy.upstream.probeReadIdleSeconds = 30;
        var gate = new CompletableFuture<Void>();
        gates.put("HEAD " + CENTRAL + " " + JAR, gate);
        for (var jar : jars) assertEquals(jar, get(CENTRAL, jar).text());
        await("the first background HEAD", () -> headsOn(CENTRAL, JAR) == 1);
        // Awaited, not read once: a GET's reply can reach the client before its confirmation is queued
        awaitOr("the other two queued behind it", () -> proxy.artifactCache.backgroundQueue().equals("1 in flight, 2 queued"),
                proxy.artifactCache::backgroundQueue);
        assertEquals(0, headsOn(CENTRAL, jars.get(1)) + headsOn(CENTRAL, jars.get(2)), "past the limit nothing went out");

        gate.complete(null);
        for (var jar : jars) {
            // Says which of the two ways the turn can fail to come (#1951): still queued, or run without a HEAD
            awaitOr("the background HEAD of " + jar, () -> headsOn(CENTRAL, jar) >= 1,
                    () -> proxy.artifactCache.backgroundQueue() + ", upstream backoff " + proxy.upstream.backoffs
                            + ", HEADs " + hits.keySet().stream().filter(k -> k.startsWith("HEAD ")).sorted().toList());
        }
    }

    @Test
    void aClientsOwnSha1RequestDoesNotRenewTrustOnCentral() throws Exception {
        // On Central the checksum header outranks a separately uploaded .sha1, so a
        // matching .sha1 must not restart the window in which hits skip the HEAD
        var stored = cacheJar(CENTRAL, JAR, "v1");
        confirmedAgo(stored, Duration.ofDays(8));
        var before = Files.getLastModifiedTime(stored);

        assertEquals(200, get(CENTRAL, JAR + ".sha1").status());
        assertEquals(before, Files.getLastModifiedTime(stored));
    }

    @Test
    void offlineIsRefusedOnEveryPlatform() throws Exception {
        offline();
        for (var host : REPOSITORY_HOSTS) {
            var target = proxy.upstream.upstreamOverride(host);
            var address = new InetSocketAddress(target.host(), target.port());
            assertNotNull(NetworkInterface.getByInetAddress(address.getAddress()), host
                    + ": an address no interface holds is refused on Linux but hangs until the timeout on macOS");
            try (var socket = new Socket()) {
                // Far below the proxy's 10 s connect timeout: refused, not waited out
                assertThrows(ConnectException.class, () -> socket.connect(address, 2000), host);
            }
        }
    }

    @Test
    void staleHitWhileUpstreamIsUnreachableIsStillServed() throws Exception {
        var stored = cacheJar(CENTRAL, JAR, "v1");
        confirmedAgo(stored, Duration.ofHours(3));
        var before = Files.getLastModifiedTime(stored);

        offline();
        assertEquals("v1", get(CENTRAL, JAR).text());
        // Queued after the serve, so its refused connect is waited for before its end
        await("the background confirmation to find upstream unreachable", () -> proxy.artifactCache.inBackoff(CENTRAL));
        awaitBackgroundConfirmations(proxy);
        assertStaysPresent(cached(CENTRAL, JAR), "v1");
        assertEquals(before, Files.getLastModifiedTime(stored), "an unreachable upstream confirms nothing");
    }

    @Test
    void aPooledConnectionDoesNotEndTheBackoffUntilItAnswers() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        confirm();
        var pooled = lastHeadConnection;

        offline();
        assertEquals(ArtifactCacheHandler.SidecarAnswer.UNREACHABLE, confirm());
        assertTrue(proxy.artifactCache.inBackoff(CENTRAL), "a refused connect starts the backoff");

        // Back to the address the pooled connection was made to: acquiring it needs no network I/O.
        // The stalled connection is closed and the HEAD retried on a new one. The retry stalls too,
        // or its answer could end the backoff before it is checked (#1005).
        online(CENTRAL);
        headsToStall.set(2);
        var stalled = confirmAsync();
        await("the HEAD to arrive", () -> stalledConnection != null);
        assertSame(pooled, stalledConnection, "the HEAD went out on the pooled connection");
        assertTrue(proxy.artifactCache.inBackoff(CENTRAL), "a pooled connection proves nothing until it answers");
        assertEquals(ArtifactCacheHandler.SidecarAnswer.UNREACHABLE,
                stalled.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS));
        assertEquals(0, headsToStall.get(), "the HEAD was retried");
        assertNotSame(pooled, lastHeadConnection, "on another connection");
        assertTrue(proxy.artifactCache.inBackoff(CENTRAL), "nor does the retry's connection, until it answers");

        assertNotEquals(ArtifactCacheHandler.SidecarAnswer.UNREACHABLE, confirm());
        assertFalse(proxy.artifactCache.inBackoff(CENTRAL), "an answer ends the backoff");
    }

    /** Confirm the cached JAR with Central's checksum header, as a hit does. */
    static ArtifactCacheHandler.SidecarAnswer confirm() throws Exception {
        return confirmAsync().toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    static Future<ArtifactCacheHandler.SidecarAnswer> confirmAsync() {
        return onClientContext(() -> proxy.artifactCache.fetchChecksumHeader(CENTRAL, JAR, Revalidation.HEAD_CHECKSUM));
    }

    static <T> Future<T> onClientContext(java.util.function.Supplier<Future<T>> action) {
        var result = io.vertx.core.Promise.<T>promise();
        clientContext.runOnContext(v -> action.get().onComplete(result));
        return result.future();
    }

    @Test
    void centralChangeIsSeenBeforeServing() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitFile(cached(CENTRAL, JAR), "v1");

        publishJar(CENTRAL, JAR, "v2");
        assertEquals("v2", get(CENTRAL, JAR).text(), "the stale copy is never served");
        awaitFile(cached(CENTRAL, JAR), "v2");
    }

    @Test
    void centralDeletionIsSeenBeforeServing() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitFile(cached(CENTRAL, JAR), "v1");

        routes.clear();
        assertEquals(404, get(CENTRAL, JAR).status());
        assertFalse(Files.exists(cached(CENTRAL, JAR)));
    }

    @Test
    void centralWithoutChecksumHeaderFallsBackToSidecar() throws Exception {
        publish(CENTRAL, JAR, "v1", "SHA-1", ".sha1");
        var miss = get(CENTRAL, JAR);
        assertEquals("v1", miss.text());
        assertNull(miss.checksumHeader());
        awaitFile(cached(CENTRAL, JAR), "v1");
        assertEquals(1, hitsOn(CENTRAL, JAR + ".sha1"), "fetched once the download is done");

        hits.clear();
        var hit = get(CENTRAL, JAR);
        assertEquals("v1", hit.text());
        assertEquals(1, headsOn(CENTRAL, JAR));
        assertEquals(1, hitsOn(CENTRAL, JAR + ".sha1"));
        assertEquals(hex("SHA-1", "v1".getBytes()), hit.checksumHeader());
    }

    @Test
    void downloadNotMatchingItsChecksumHeaderIsServedButNotCached() throws Exception {
        routes.put(CENTRAL + " " + JAR, new Reply(200, "corrupt".getBytes(), null, hex("SHA-1", "v1".getBytes())));
        assertEquals("corrupt", get(CENTRAL, JAR).text(), "the client sees what upstream sent");
        assertStaysAbsent(cached(CENTRAL, JAR));
    }

    @Test
    void downloadNotMatchingItsChecksumIsServedButNotCached() throws Exception {
        routes.put(CENTRAL + " " + JAR, new Reply(200, "corrupt".getBytes(), null));
        routes.put(CENTRAL + " " + JAR + ".sha1", new Reply(200, hex("SHA-1", "v1".getBytes()).getBytes(), null));
        assertEquals("corrupt", get(CENTRAL, JAR).text(), "the client sees what upstream sent");
        assertStaysAbsent(cached(CENTRAL, JAR));
        await("the mismatch to be counted", () -> proxy.artifactCache.cacheStats.pending() == 1);
        assertEquals("Cache: 1 download not cached (1 checksum mismatch)",
                proxy.artifactCache.cacheStats.drainDeclined());
    }

    @Test
    void downloadWithNoChecksumIsServedButNotCachedAndCounted() throws Exception {
        routes.put(CENTRAL + " " + JAR, new Reply(200, "v1".getBytes(), null));
        assertEquals("v1", get(CENTRAL, JAR).text());
        await("the download to be counted", () -> proxy.artifactCache.cacheStats.pending() == 1);
        assertStaysAbsent(cached(CENTRAL, JAR));
        assertEquals("Cache: 1 download not cached (1 no usable checksum)",
                proxy.artifactCache.cacheStats.drainDeclined());
    }

    /** Text that does not repeat, so a resume from the wrong offset cannot look right. */
    static String randomText(int length) {
        var random = new java.util.Random(length);
        var text = new StringBuilder(length);
        for (int i = 0; i < length; i++) text.append((char) ('a' + random.nextInt(26)));
        return text.toString();
    }

    static final String ETAG = "\"v1\"";

    /** Publishes a jar, with a strong ETag, whose first download is cut off halfway. */
    static String publishCutJar(boolean byClosing) throws Exception {
        var content = randomText(128 * 1024);
        publishJar(CENTRAL, JAR, content);
        etag = ETAG;
        getsToCut.set(1);
        cutByClosing = byClosing;
        return content;
    }

    /** A GET that adds the bytes of its body to {@code received} as the client reads them. */
    static Future<Response> getCounting(String path, java.util.concurrent.atomic.AtomicLong received) {
        return sendAsync(CENTRAL, path, resp -> {
            var buffer = Buffer.buffer();
            var whole = io.vertx.core.Promise.<Response>promise();
            resp.handler(chunk -> {
                buffer.appendBuffer(chunk);
                received.addAndGet(chunk.length());
            });
            resp.endHandler(end -> whole.complete(new Response(resp.statusCode(), buffer.getBytes(),
                    resp.getHeader("X-Checksum-SHA1"), resp.headers())));
            resp.exceptionHandler(whole::tryFail);
            return whole.future();
        });
    }

    /**
     * A GET of {@link #JAR} whose download stalls {@code stalls} times: each time, once the client
     * has read all upstream sent before the stall, moves the clock past the stall check, so the
     * proxy resumes at that byte. Not before then: the clock would cut a download still arriving.
     */
    static Future<Response> getThroughStalls(int stalls) throws Exception {
        var received = new java.util.concurrent.atomic.AtomicLong();
        var sent = getCounting(JAR, received);
        for (int i = 0; i < stalls; i++) {
            var stall = i;
            await("the client to have what came before stall " + (i + 1),
                    () -> stalledAt.size() > stall && received.get() == stalledAt.get(stall));
            assertFalse(sent.isComplete(), "answered during stall " + (i + 1));
            CLOCK.advance(Duration.ofSeconds(proxy.artifactCache.downloadIdleSeconds));
        }
        return sent;
    }

    /** Waits for the pause of exactly {@code seconds} after a failed resume, and moves the clock past it. */
    static void passResumeBackoff(int seconds) throws Exception {
        var backoff = Duration.ofSeconds(seconds);
        CLOCK.advancePastTimerBetween("the " + seconds + " s pause after a failed resume", backoff, backoff);
    }

    @Test
    void downloadThatStallsMidwayIsResumedWhereItStopped() throws Exception {
        // npm drops an optional platform package whose download breaks (#925)
        var content = publishCutJar(false);

        assertEquals(content, answerTo(getThroughStalls(1)).text(), "the client sees one unbroken download");
        assertEquals(List.of("bytes=" + content.length() / 2 + "-"), rangesAsked);
        assertEquals(List.of(ETAG), ifRangesAsked, "only the same file may continue");
        awaitFile(cached(CENTRAL, JAR), content);
    }

    @Test
    void downloadThatKeepsStallingIsResumedAsLongAsItGetsFurther() throws Exception {
        var content = publishCutJar(false);
        // The first GET and the next four resumes each stall halfway through
        getsToCut.set(5);

        assertEquals(content, answerTo(getThroughStalls(5)).text(), "the client sees one unbroken download");
        assertEquals(5, rangesAsked.size(), rangesAsked.toString());
        awaitFile(cached(CENTRAL, JAR), content);
    }

    @Test
    void downloadWhoseConnectionDropsMidwayIsResumedWhereItStopped() throws Exception {
        var content = publishCutJar(true);

        // From half, or from 0 when the close overtakes the bytes before the proxy writes them
        assertEquals(content, get(CENTRAL, JAR).text(), "the client sees one unbroken download");
        assertEquals(1, rangesAsked.size(), rangesAsked.toString());
        awaitFile(cached(CENTRAL, JAR), content);
    }

    /** A reset connection, or a 502 if nothing had been sent yet: never a body that looks whole. */
    static void assertDownloadFails() throws Exception {
        assertDownloadFails(20);
    }

    static void assertDownloadFails(int timeoutSeconds) throws Exception {
        try {
            var response = getAsync(CENTRAL, JAR).toCompletionStage().toCompletableFuture()
                    .get(timeoutSeconds, TimeUnit.SECONDS);
            assertEquals(502, response.status(), "got " + response.body().length + " bytes");
        } catch (java.util.concurrent.ExecutionException e) {
            // reset mid-body
        }
    }

    @Test
    void downloadIsNotResumedFromAnUpstreamThatIgnoresRange() throws Exception {
        publishCutJar(true);
        honourRange = false;

        assertDownloadFails();
        assertEquals(1, rangesAsked.size(), rangesAsked.toString());
        assertStaysAbsent(cached(CENTRAL, JAR));
    }

    @Test
    void downloadOfAFileThatChangedIsNotSplicedOntoTheOldOne() throws Exception {
        publishCutJar(true);
        changeOnCut = true;

        assertDownloadFails();
        assertEquals(List.of(ETAG), ifRangesAsked);
        assertStaysAbsent(cached(CENTRAL, JAR));
    }

    @Test
    void changedFileIsNotSplicedOntoTheOldOneByAnUpstreamThatIgnoresIfRange() throws Exception {
        // GitHub's asset store answers 206 to a mismatched If-Range (#900): only the 206's own
        // validator tells that the rest belongs to another file
        publishCutJar(true);
        changeOnCut = true;
        ignoreIfRange = true;

        assertDownloadFails();
        assertEquals(List.of(ETAG), ifRangesAsked);
        assertStaysAbsent(cached(CENTRAL, JAR));
    }

    @Test
    void changedFileWithOnlyLastModifiedIsNotSplicedOntoTheOldOneByAnUpstreamThatIgnoresIfRange() throws Exception {
        publishCutJar(true);
        etag = null;
        lastModified = "Tue, 29 Sep 2026 08:10:59 GMT";
        date = "Wed, 30 Sep 2026 09:00:00 GMT";
        changeOnCut = true;
        ignoreIfRange = true;

        assertDownloadFails();
        assertEquals(List.of("Tue, 29 Sep 2026 08:10:59 GMT"), ifRangesAsked);
        assertStaysAbsent(cached(CENTRAL, JAR));
    }

    @Test
    void encodedRangeIsNotSplicedOntoThePlainBytes() throws Exception {
        publishCutJar(true);
        rangeEncoding = "br";

        assertDownloadFails();
        assertEquals(1, rangesAsked.size(), rangesAsked.toString());
        assertStaysAbsent(cached(CENTRAL, JAR));
    }

    @Test
    void encodedDownloadIsNotResumed() throws Exception {
        // Compressed on the fly, the same file need not give the same bytes twice: not only gzip
        publishCutJar(true);
        encoding = "br";

        assertDownloadFails();
        assertEquals(List.of(), rangesAsked, "not even tried");
        assertStaysAbsent(cached(CENTRAL, JAR));
    }

    @Test
    void identityEncodedDownloadIsResumed() throws Exception {
        // identity is no coding: the body is as stored, on the first response and on the 206
        var content = publishCutJar(false);
        encoding = "identity";
        rangeEncoding = "identity";

        assertEquals(content, answerTo(getThroughStalls(1)).text(), "the client sees one unbroken download");
        assertEquals(List.of("bytes=" + content.length() / 2 + "-"), rangesAsked);
        awaitFile(cached(CENTRAL, JAR), content);
    }

    @Test
    void encodedDownloadThatIsNotCachedStopsWhenTheClientLeaves() throws Exception {
        // Nothing would keep it, so upstream is not read to the end for nobody
        publishCutJar(false);
        encoding = "br";
        cutGate = new CompletableFuture<>(); // the rest never comes while the test runs

        sendAsync(CENTRAL, JAR, resp -> {
            resp.handler(b -> resp.request().connection().close());
            return Future.succeededFuture();
        });

        await("the upstream connection to close", () -> cutConnectionsClosed.get() > 0);
        assertTrue(noDownloadInFlight(cached(CENTRAL, JAR).getParent()), "no temp file");
        assertStaysAbsent(cached(CENTRAL, JAR));
    }

    @Test
    void missAsksUpstreamForTheStoredBytesWhateverTheClientAccepts() throws Exception {
        // An upstream that compresses whenever the request lets it: without Accept-Encoding, any coding (#2963)
        var plain = "plain jar payload, never compressed on the way";
        publish(CENTRAL, JAR, plain, "SHA-1", ".sha1");
        negotiates = true;

        var miss = getAccepting(CENTRAL, JAR, "br");

        assertEquals(200, miss.status());
        assertNull(miss.headers().get("Content-Encoding"), "the client got a coding upstream chose");
        assertEquals(plain, miss.text());
        assertTrue(acceptEncodings.contains(JAR + " identity"), acceptEncodings.toString());
        awaitFile(cached(CENTRAL, JAR), plain);
        assertTrue(acceptEncodings.contains(JAR + ".sha1 identity"), "the sidecar too: " + acceptEncodings);
    }

    @Test
    void redirectTargetIsAskedForTheStoredBytes() throws Exception {
        var plain = "plain jar payload behind a redirect";
        var bytes = plain.getBytes(StandardCharsets.UTF_8);
        var cdnPath = "/cdn/lib-1.0.jar";
        routes.put(CENTRAL + " " + JAR, new Reply(302, null, "https://" + CENTRAL + cdnPath));
        routes.put(CENTRAL + " " + cdnPath, new Reply(200, bytes, null, hex("SHA-1", bytes)));
        negotiates = true;

        var miss = getAccepting(CENTRAL, JAR, "br");

        assertNull(miss.headers().get("Content-Encoding"), "the client got a coding the redirect target chose");
        assertEquals(plain, miss.text());
        assertTrue(acceptEncodings.contains(cdnPath + " identity"), acceptEncodings.toString());
        awaitFile(cached(CENTRAL, JAR), plain);
    }

    @Test
    void gzipEncodedDownloadForwardsHeaderAndCachesUncompressed() throws Exception {
        var plain = "plain jar payload for gzip caching test";
        var plainBytes = plain.getBytes(StandardCharsets.UTF_8);
        var gzBytes = RelayRequestBodyTest.gzip(plain);
        routes.put(CENTRAL + " " + JAR, new Reply(200, gzBytes, null));
        routes.put(CENTRAL + " " + JAR + ".sha1", new Reply(200, hex("SHA-1", plainBytes).getBytes(), null));
        encoding = "gzip";

        var miss = get(CENTRAL, JAR);
        assertEquals(200, miss.status());
        assertEquals("gzip", miss.headers().get("Content-Encoding"));
        assertArrayEquals(gzBytes, miss.body());

        awaitFile(cached(CENTRAL, JAR), plain);
        var hit = get(CENTRAL, JAR);
        assertEquals(200, hit.status());
        assertNull(hit.headers().get("Content-Encoding"));
        assertEquals(plain, hit.text());
    }

    /** The checksum taken while expanding is of the expanded bytes: the compressed ones' does not pass. */
    @Test
    void gzipEncodedDownloadWhoseExpandedBytesMissTheChecksumIsNotCached() throws Exception {
        var plain = "plain jar payload whose checksum names the compressed bytes";
        var gzBytes = RelayRequestBodyTest.gzip(plain);
        routes.put(CENTRAL + " " + JAR, new Reply(200, gzBytes, null));
        routes.put(CENTRAL + " " + JAR + ".sha1", new Reply(200, hex("SHA-1", gzBytes).getBytes(), null));
        encoding = "gzip";

        var miss = get(CENTRAL, JAR);
        assertEquals(200, miss.status());
        assertArrayEquals(gzBytes, miss.body());

        await("temp files to be cleaned up after a rejected gzip", () -> noDownloadInFlight(cached(CENTRAL, JAR).getParent()));
        assertStaysAbsent(cached(CENTRAL, JAR));
    }

    @Test
    void gunzipLimitIsTheFloorUntilTheRatioPassesIt() {
        var floor = ArtifactCacheHandler.GUNZIP_FLOOR;
        var ratio = ArtifactCacheHandler.GUNZIP_RATIO;
        assertEquals(floor, ArtifactCacheHandler.gunzipLimit(0));
        assertEquals(floor, ArtifactCacheHandler.gunzipLimit(floor / ratio));
        // Above the floor, a body may expand to the ratio times its size, and no further
        assertEquals(10 * floor, ArtifactCacheHandler.gunzipLimit(10 * floor / ratio));
        assertEquals(Long.MAX_VALUE, ArtifactCacheHandler.gunzipLimit(Long.MAX_VALUE / 2));
    }

    @Test
    void gzipEncodedDownloadExpandingPastTheBoundIsServedButNotCached() throws Exception {
        // Zeros compress about a thousandfold: a small body that would fill the cache's disk
        var plainBytes = new byte[(int) (2 * ArtifactCacheHandler.GUNZIP_FLOOR)];
        var buffer = new java.io.ByteArrayOutputStream();
        try (var gz = new java.util.zip.GZIPOutputStream(buffer)) {
            gz.write(plainBytes);
        }
        var gzBytes = buffer.toByteArray();
        assertTrue(plainBytes.length > ArtifactCacheHandler.gunzipLimit(gzBytes.length));
        routes.put(CENTRAL + " " + JAR, new Reply(200, gzBytes, null));
        // Its checksum matches: only the bound keeps it out
        routes.put(CENTRAL + " " + JAR + ".sha1", new Reply(200, hex("SHA-1", plainBytes).getBytes(), null));
        encoding = "gzip";

        var resp = get(CENTRAL, JAR);
        assertEquals(200, resp.status());
        assertEquals("gzip", resp.headers().get("Content-Encoding"));
        assertArrayEquals(gzBytes, resp.body());

        await("temp files to be cleaned up after an oversized gzip", () -> noDownloadInFlight(cached(CENTRAL, JAR).getParent()));
        assertStaysAbsent(cached(CENTRAL, JAR));
        assertEquals(1, proxy.artifactCache.warnedOverExpanding.size());
        assertEquals("Cache: 1 download not cached (1 past the gzip bound)",
                proxy.artifactCache.cacheStats.drainDeclined());

        // Downloaded again on every request, so the user is told, but once
        assertArrayEquals(gzBytes, get(CENTRAL, JAR).body());
        await("the second download to be cleaned up", () -> noDownloadInFlight(cached(CENTRAL, JAR).getParent()));
        assertStaysAbsent(cached(CENTRAL, JAR));
        assertEquals(1, proxy.artifactCache.warnedOverExpanding.size());
    }

    private static final long MIB = BodySpoolTest.MIB;

    /** A disk with {@code room} bytes free past what the caches leave free, for the cache to use. */
    private DiskReserve diskWithRoom(long room) throws Exception {
        var disk = new BodySpoolTest.Disk(DiskReserve.keepFree(20 * BodySpoolTest.GIB) + DiskReserve.SPOOL_SHARE + room, 20 * BodySpoolTest.GIB);
        var reserve = new DiskReserve("the artifact cache", disk, Runnable::run, () -> 0L);
        proxy.artifactCache.diskReserve = reserve;
        return reserve;
    }

    /** Every reservation was written or given back. */
    private static boolean settled(DiskReserve reserve) {
        return reserve.pending() == 0;
    }

    @Test
    void missWithNoDiskRoomIsServedButNotCached() throws Exception {
        var reserve = diskWithRoom(MIB);
        var bytes = new byte[(int) (2 * MIB)];
        new java.util.Random(1).nextBytes(bytes);
        routes.put(CENTRAL + " " + JAR, new Reply(200, bytes, null));
        routes.put(CENTRAL + " " + JAR + ".sha1", new Reply(200, hex("SHA-1", bytes).getBytes(), null));

        var resp = get(CENTRAL, JAR);
        assertEquals(200, resp.status());
        assertArrayEquals(bytes, resp.body());
        await("the refused miss to settle", () -> settled(reserve) && noDownloadInFlight(cached(CENTRAL, JAR).getParent()));
        assertStaysAbsent(cached(CENTRAL, JAR));
        assertTrue(reserve.refusing(), "the reserve says it stopped storing");
        assertEquals("Cache: 1 download not cached (1 no disk room)",
                proxy.artifactCache.cacheStats.drainDeclined());
    }

    @Test
    void missOfUnknownLengthRunningOutOfDiskRoomIsServedWholeButNotCached() throws Exception {
        // Room for two of the cache's steps, and a body of six
        var reserve = diskWithRoom(2 * ArtifactCacheHandler.CLAIM_STEP);
        var bytes = new byte[(int) (6 * ArtifactCacheHandler.CLAIM_STEP)];
        new java.util.Random(2).nextBytes(bytes);
        routes.put(CENTRAL + " " + JAR, new Reply(200, bytes, null));
        routes.put(CENTRAL + " " + JAR + ".sha1", new Reply(200, hex("SHA-1", bytes).getBytes(), null));
        chunkedBodies = true;

        var resp = get(CENTRAL, JAR);
        assertEquals(200, resp.status());
        assertArrayEquals(bytes, resp.body());
        await("the abandoned temp file to be deleted", () -> settled(reserve) && noDownloadInFlight(cached(CENTRAL, JAR).getParent()));
        assertStaysAbsent(cached(CENTRAL, JAR));
        assertEquals("Cache: 1 download not cached (1 no disk room)",
                proxy.artifactCache.cacheStats.drainDeclined());

        // With room again it is cached
        diskWithRoom(64 * MIB);
        assertArrayEquals(bytes, get(CENTRAL, JAR).body());
        await("the download to be cached", () -> Files.exists(cached(CENTRAL, JAR)));
    }

    @Test
    void gzipMissWithNoDiskRoomToExpandIsServedButNotCached() throws Exception {
        var reserve = diskWithRoom(2 * ArtifactCacheHandler.CLAIM_STEP);
        var plainBytes = new byte[(int) (8 * ArtifactCacheHandler.CLAIM_STEP)];
        var buffer = new java.io.ByteArrayOutputStream();
        try (var gz = new java.util.zip.GZIPOutputStream(buffer)) {
            gz.write(plainBytes);
        }
        var gzBytes = buffer.toByteArray();
        // Within the gzip bound: only the disk keeps it out
        assertTrue(plainBytes.length < ArtifactCacheHandler.gunzipLimit(gzBytes.length));
        routes.put(CENTRAL + " " + JAR, new Reply(200, gzBytes, null));
        routes.put(CENTRAL + " " + JAR + ".sha1", new Reply(200, hex("SHA-1", plainBytes).getBytes(), null));
        encoding = "gzip";

        var resp = get(CENTRAL, JAR);
        assertEquals(200, resp.status());
        assertArrayEquals(gzBytes, resp.body());
        await("the expansion to be given up", () -> settled(reserve) && noDownloadInFlight(cached(CENTRAL, JAR).getParent()));
        assertStaysAbsent(cached(CENTRAL, JAR));
        assertEquals("Cache: 1 download not cached (1 no disk room)",
                proxy.artifactCache.cacheStats.drainDeclined());
    }

    @Test
    void corruptGzipEncodedDownloadDeletesTempFiles() throws Exception {
        var bogus = "not valid gzip bytes".getBytes(StandardCharsets.UTF_8);
        routes.put(CENTRAL + " " + JAR, new Reply(200, bogus, null));
        routes.put(CENTRAL + " " + JAR + ".sha1", new Reply(200, hex("SHA-1", bogus).getBytes(), null));
        encoding = "gzip";

        var resp = get(CENTRAL, JAR);
        assertEquals(200, resp.status());
        assertEquals("gzip", resp.headers().get("Content-Encoding"));
        assertArrayEquals(bogus, resp.body());

        await("temp files to be cleaned up after corrupt gzip", () -> noDownloadInFlight(cached(CENTRAL, JAR).getParent()));
        assertFalse(Files.exists(cached(CENTRAL, JAR)));
        // Downloaded again on every run, so the summary says why
        await("the failure to be counted", () -> proxy.artifactCache.cacheStats.pending() == 1);
        assertEquals("Cache: 1 download not cached (1 failed to store)", proxy.artifactCache.cacheStats.drainDeclined());
    }

    @Test
    void unsupportedContentEncodingForwardsHeaderAndDoesNotCache() throws Exception {
        var brBytes = "brotli-encoded-bytes".getBytes(StandardCharsets.UTF_8);
        routes.put(CENTRAL + " " + JAR, new Reply(200, brBytes, null));
        routes.put(CENTRAL + " " + JAR + ".sha1", new Reply(200, hex("SHA-1", brBytes).getBytes(), null));
        encoding = "br";

        var resp = get(CENTRAL, JAR);
        assertEquals(200, resp.status());
        assertEquals("br", resp.headers().get("Content-Encoding"));
        assertArrayEquals(brBytes, resp.body());

        await("temp files to be cleaned up for unsupported encoding", () -> noDownloadInFlight(cached(CENTRAL, JAR).getParent()));
        assertStaysAbsent(cached(CENTRAL, JAR));
    }

    @Test
    void unsupportedContentEncodingDoesNotCancelVertxTimerZero() throws Exception {
        var freshVertx = Vertx.vertx();
        MitmProxy freshProxy = null;
        HttpClient freshClient = null;
        try {
            long timerId = CLOCK.setTimer(freshVertx, TimeUnit.DAYS.toMillis(1), id -> {});
            assertEquals(0L, timerId, "the first Vert.x timer has ID 0");

            freshProxy = new MitmProxy(freshVertx, "127.0.0.1", 0, 0, "127.0.0.1",
                    new ProxyCredentials("", "", false, "", "", List.of()));
            freshProxy.upstream.upstreamTrustAll = true;
            freshProxy.upstream.overrideUpstream(CENTRAL, "127.0.0.1", upstreamPort);
            ContainerTls.startInBackground(freshProxy);

            var brBytes = "brotli-encoded-bytes".getBytes(StandardCharsets.UTF_8);
            routes.put(CENTRAL + " " + JAR, new Reply(200, brBytes, null));
            routes.put(CENTRAL + " " + JAR + ".sha1", new Reply(200, hex("SHA-1", brBytes).getBytes(), null));
            encoding = "br";

            int port = freshProxy.mitmPort();
            // Held, not chained: Vert.x closes a client the GC finds unreferenced, and its
            // pool with it, so a collection mid-request failed this with "Pool closed"
            freshClient = freshVertx.createHttpClient(new HttpClientOptions()
                    .setSsl(true).setTrustAll(true).setVerifyHost(false).setKeepAlive(false));
            var body = freshClient
                    .request(new RequestOptions()
                            .setMethod(HttpMethod.GET)
                            .setServer(io.vertx.core.net.SocketAddress.inetSocketAddress(port, "127.0.0.1"))
                            .setHost(CENTRAL).setPort(443)
                            .setURI(JAR))
                    .compose(req -> req.send().compose(resp -> resp.body().map(b -> resp.statusCode() + ":" + b.toString())))
                    .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            assertEquals("200:brotli-encoded-bytes", body);

            assertTrue(CLOCK.cancelTimer(freshVertx, timerId), "the download cancelled timer 0, which is not its own");
        } finally {
            if (freshClient != null) freshClient.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            if (freshProxy != null) freshProxy.stop();
            freshVertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void identityEncodingIsNoCodingAndIsNotForwarded() throws Exception {
        var plain = "plain jar payload labelled identity";
        var plainBytes = plain.getBytes(StandardCharsets.UTF_8);
        routes.put(CENTRAL + " " + JAR, new Reply(200, plainBytes, null));
        routes.put(CENTRAL + " " + JAR + ".sha1", new Reply(200, hex("SHA-1", plainBytes).getBytes(), null));
        encoding = "Identity";

        var miss = get(CENTRAL, JAR);
        assertEquals(200, miss.status());
        assertNull(miss.headers().get("Content-Encoding"));
        assertEquals(plain, miss.text());

        awaitFile(cached(CENTRAL, JAR), plain);
    }

    @Test
    void rangeLongerThanTheRestOfTheFileIsNotSpliced() throws Exception {
        // Content-Range says the rest, Content-Length says more: not the rest of this file
        publishCutJar(true);
        rangeExtraBytes = 16;

        assertDownloadFails();
        assertEquals(1, rangesAsked.size(), rangesAsked.toString());
        assertStaysAbsent(cached(CENTRAL, JAR));
    }

    @Test
    void downloadWithOnlyLastModifiedResumesAgainstIt() throws Exception {
        var content = publishCutJar(false);
        etag = null;
        lastModified = "Tue, 29 Sep 2026 08:10:59 GMT";
        date = "Wed, 30 Sep 2026 09:00:00 GMT";

        assertEquals(content, answerTo(getThroughStalls(1)).text());
        assertEquals(List.of(lastModified), ifRangesAsked);
        awaitFile(cached(CENTRAL, JAR), content);
    }

    @Test
    void downloadWhoseLastModifiedIsNotAStrongValidatorIsNotResumed() throws Exception {
        // Modified in the second it was sent: a change later that second keeps the same date
        publishCutJar(true);
        etag = null;
        lastModified = "Wed, 30 Sep 2026 09:00:00 GMT";
        date = lastModified;

        assertDownloadFails();
        assertEquals(List.of(), rangesAsked, "not even tried");
        assertStaysAbsent(cached(CENTRAL, JAR));
    }

    @Test
    void downloadWithOnlyAWeakEtagIsNotResumed() throws Exception {
        // A server ignores a weak If-Range and answers the whole file, and with an ETag
        // present, Last-Modified may not stand in for it (RFC 9110 13.1.5)
        publishCutJar(true);
        etag = "W/\"v1\"";
        lastModified = "Tue, 29 Sep 2026 08:10:59 GMT";

        assertDownloadFails();
        assertEquals(List.of(), rangesAsked, "not even tried");
        assertStaysAbsent(cached(CENTRAL, JAR));
    }

    @Test
    void resumeAnsweredWithAServerErrorIsTriedAgain() throws Exception {
        // A stall is often an overloaded CDN, which is as likely to answer the Range with a 503
        var content = publishCutJar(false);
        rangesToRefuse.set(1);

        var sent = getThroughStalls(1);
        passResumeBackoff(1);
        assertEquals(content, answerTo(sent).text(), "the client sees one unbroken download");
        assertEquals(2, rangesAsked.size(), rangesAsked.toString());
        awaitFile(cached(CENTRAL, JAR), content);
    }

    @Test
    void resumeWhoseConnectionClosesUnderItIsSentAgainWithoutCountingAsAFailedResume() throws Exception {
        // Its connection returns to the pool (#2087), and a server with a shorter keep-alive than
        // the pool's may close it just as the resume goes out on it (#2094). Sent again at once,
        // that costs no resume: of three dropped in a row, only the one dropped again on its resend
        // counts, so it still finishes, where counted as failed resumes they would use up all three.
        var content = publishCutJar(false);
        rangesToDrop.set(3);

        var sent = getThroughStalls(1);
        passResumeBackoff(1);
        assertEquals(content, answerTo(sent).text(), "the client sees one unbroken download");
        assertEquals(3, rangesDropped.get());
        assertEquals(1, rangesAsked.size(), rangesAsked.toString());
        awaitFile(cached(CENTRAL, JAR), content);
    }

    @Test
    void resumeIsSentAgainOnlyOnce() throws Exception {
        // An upstream that closes every connection under a Range: each of the three resumes is
        // sent twice, never more, and then the download gives up
        publishCutJar(false);
        rangesToDrop.set(Integer.MAX_VALUE);

        var sent = getThroughStalls(1);
        passResumeBackoff(1);
        passResumeBackoff(2);
        assertThrows(java.util.concurrent.ExecutionException.class, () -> answerTo(sent), "reset mid-body");
        assertEquals(6, rangesDropped.get());
    }

    @Test
    void rangeThatEndsShortIsResumedAgain() throws Exception {
        var content = publishCutJar(false);
        rangesToShorten.set(1);

        assertEquals(content, answerTo(getThroughStalls(2)).text());
        assertEquals(2, rangesAsked.size(), rangesAsked.toString());
        awaitFile(cached(CENTRAL, JAR), content);
    }

    @Test
    void redirectedDownloadIsResumedAtItsTarget() throws Exception {
        var content = randomText(128 * 1024);
        var bytes = content.getBytes(StandardCharsets.UTF_8);
        var cdnPath = "/cdn/lib-1.0.jar";
        routes.put(CENTRAL + " " + JAR, new Reply(302, null, "https://" + CENTRAL + cdnPath));
        routes.put(CENTRAL + " " + cdnPath, new Reply(200, bytes, null, hex("SHA-1", bytes)));
        etag = ETAG;
        getsToCut.set(1);

        assertEquals(content, answerTo(getThroughStalls(1)).text());
        assertEquals(1, hitsOn(CENTRAL, JAR), "the redirect is not followed again");
        assertEquals(2, hitsOn(CENTRAL, cdnPath));
        awaitFile(cached(CENTRAL, JAR), content);
    }

    @Test
    void downloadNeverAsksUpstreamToCloseItsConnection() throws Exception {
        // Kept open, the connection is pooled again (#2082). Before ResponseHold, a close also cut
        // the tail off a download paused on backpressure (#2088)
        var content = randomText(128 * 1024);
        var bytes = content.getBytes(StandardCharsets.UTF_8);
        var cdnPath = "/cdn/lib-1.0.jar";
        routes.put(CENTRAL + " " + JAR, new Reply(302, null, "https://" + CENTRAL + cdnPath));
        routes.put(CENTRAL + " " + cdnPath, new Reply(200, bytes, null, hex("SHA-1", bytes)));
        etag = ETAG;
        getsToCut.set(1);
        cutByClosing = true;

        assertEquals(content, get(CENTRAL, JAR).text());
        assertEquals(1, rangesAsked.size(), "resumed once");
        awaitFile(cached(CENTRAL, JAR), content);
        // The first fetch, the redirect's and the resume
        assertEquals(List.of(JAR + " null", cdnPath + " null", cdnPath + " null"), getConnections);
    }

    @Test
    void relativeRedirectIsFollowedAndResumedOnTheHostItCameFrom() throws Exception {
        // A relative Location resolves against the request's authority: the domain and port the
        // request named, never the address it was sent to (requestWithAsyncDns pins an IP)
        var content = randomText(128 * 1024);
        var bytes = content.getBytes(StandardCharsets.UTF_8);
        var cdnPath = "/cdn/lib-1.0.jar";
        routes.put(CENTRAL + " " + JAR, new Reply(302, null, cdnPath));
        routes.put(CENTRAL + " " + cdnPath, new Reply(200, bytes, null, hex("SHA-1", bytes)));
        etag = ETAG;
        getsToCut.set(1);

        assertEquals(content, answerTo(getThroughStalls(1)).text());
        assertEquals(1, hitsOn(CENTRAL, JAR));
        assertEquals(2, hitsOn(CENTRAL, cdnPath), "the resume goes to the redirect target's host");
        awaitFile(cached(CENTRAL, JAR), content);
    }

    @Test
    void bodyHeldBackArrivesWholeWhenUpstreamClosesAfterIt() throws Exception {
        // An HTTP/1.1 server that closes once its answer is out, its body in many small chunks
        // that arrive with the close, while the download still holds upstream back for its temp
        // file. A paused Vert.x connection dropped what it had queued when the close came (#2088)
        var content = new StringBuilder();
        var wire = new StringBuilder();
        for (int i = 0; i < 20; i++) {
            var chunk = "chunk " + i + ";";
            content.append(chunk);
            wire.append(Integer.toHexString(chunk.length())).append("\r\n").append(chunk).append("\r\n");
        }
        var answer = "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n" + wire + "0\r\n\r\n";
        try (var closing = closingUpstream(CENTRAL, Buffer.buffer(answer))) {
            for (int i = 0; i < 5; i++) {
                var response = get(CENTRAL, JAR);
                assertEquals(200, response.status(), "attempt " + i + ": " + response.text());
                assertEquals(content.toString(), response.text(), "attempt " + i);
            }
        }
    }

    @Test
    void relayHeldBackByTheClientArrivesWholeWhenUpstreamClosesAfterIt() throws Exception {
        // An error answer is relayed while the client reads a few chunks at a time, so the proxy
        // holds upstream back. Upstream can only close once the rest of its answer fits in the
        // socket buffers, which on macOS needs the proxy to read on: the client trickles until
        // the close, so the close comes while the proxy holds the rest (#2088). Not a
        // reproduction: on NIO the paused connection had mostly stopped reading before the close,
        // so this guards the hold itself
        // More than the proxy's socket to the client takes, which Linux grows to 4 MB
        var body = new byte[16 << 20];
        new java.util.Random(2088).nextBytes(body);
        var answer = Buffer.buffer("HTTP/1.1 404 Not Found\r\nContent-Length: " + body.length + "\r\n\r\n")
                .appendBytes(body);
        // Kept alive: a client that asks for Connection: close is closed on once the body is
        // sent, and the test client's own paused connection would drop its tail then too
        var keepAlive = slowReader(true);
        var holds = proxy.upstream.sourceHolds.get();
        try (var closing = closingUpstream(CENTRAL, answer)) {
            var response = new CompletableFuture<HttpClientResponse>();
            var received = Buffer.buffer();
            var read = new java.util.concurrent.atomic.AtomicLong();
            var chunks = new AtomicInteger();
            var got = requestAsync(keepAlive, CENTRAL, JAR, req -> req.send().compose(resp -> {
                var done = io.vertx.core.Promise.<Buffer>promise();
                resp.pause();
                resp.handler(chunk -> {
                    received.appendBuffer(chunk);
                    read.addAndGet(chunk.length());
                    chunks.incrementAndGet();
                });
                resp.endHandler(v -> done.tryComplete(received));
                resp.exceptionHandler(done::tryFail);
                response.complete(resp);
                return done.future();
            }));
            var resp = response.get(10, TimeUnit.SECONDS);
            await("the proxy to hold upstream back", () -> proxy.upstream.sourceHolds.get() > holds);
            // A chunk at a time, and only once every loop has passed on what it could, so the sockets
            // stay full; never the last of it, which fits in them, so upstream closes without it
            while (closing.closed.get() == 0 && body.length - read.get() > 128 * 1024) {
                int before = chunks.get();
                clientContext.runOnContext(v -> resp.fetch(1));
                await("the next chunk", () -> chunks.get() > before);
                EventLoops.turn(vertx);
            }
            await("upstream to close", () -> closing.closed.get() > 0);
            assertTrue(read.get() < body.length, "the client had read it all when upstream closed");
            clientContext.runOnContext(v -> resp.resume());
            var whole = got.toCompletionStage().toCompletableFuture().get(30, TimeUnit.SECONDS);
            assertArrayEquals(body, whole.getBytes());
        } finally {
            keepAlive.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void upstreamResponsesRunOnTheirConnectionsEventLoop() throws Exception {
        // Concurrent guests, each on a connection of its own, download from an HTTP/1.1 upstream
        // and leave its connections pooled for the next round. A response handled off its
        // connection's event loop lets Vert.x pause the connection itself, which loses the tail
        // when upstream closes (#2176): the proxy avoids that only by serving every guest on one loop
        assertTrue(ProxyMain.applyBenchUpstream(proxy, CENTRAL + "=127.0.0.1:" + h1UpstreamPort, ""));
        long before = ResponseHold.offLoop();
        long checkedBefore = ResponseHold.checked();
        var jars = jars(24);
        for (var jar : jars) publishJar(CENTRAL, jar, jar);
        for (int from = 0; from < jars.size(); from += 8) {
            var batch = jars.subList(from, from + 8);
            var responses = Future.all(batch.stream().map(jar -> getAsync(CENTRAL, jar)).toList())
                    .toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
            for (int i = 0; i < batch.size(); i++) {
                assertEquals(batch.get(i), responses.<Response>resultAt(i).text());
            }
        }
        assertTrue(ResponseHold.checked() - checkedBefore >= jars.size(),
                "every download's loop was checked: " + (ResponseHold.checked() - checkedBefore));
        assertEquals(0, ResponseHold.offLoop() - before, "upstream responses handled off their connection's event loop");
    }

    /**
     * A client for a test that reads slowly, or not at all for a while. Its socket takes little unread: left to
     * itself Linux grows it to {@code tcp_rmem}'s limit, which on some hosts is more than the whole body.
     */
    static HttpClient slowReader(boolean keepAlive) {
        return vertx.createHttpClient(new HttpClientOptions()
                .setSsl(true).setTrustAll(true).setVerifyHost(false).setKeepAlive(keepAlive).setReceiveBufferSize(64 * 1024));
    }

    /** An HTTP/1.1 upstream for {@code host} that answers {@link #JAR} with {@code answer} and closes, anything else 404. */
    static ClosingUpstream closingUpstream(String host, Buffer answer) throws Exception {
        var closed = new AtomicInteger();
        var server = vertx.createNetServer(new io.vertx.core.net.NetServerOptions().setSsl(true).setKeyCertOptions(keyCert))
                .connectHandler(socket -> {
                    var request = Buffer.buffer();
                    socket.handler(data -> {
                        request.appendBuffer(data);
                        var head = request.toString(StandardCharsets.ISO_8859_1);
                        if (!head.contains("\r\n\r\n")) return;
                        socket.handler(null);
                        if (head.startsWith("GET " + JAR + " ")) {
                            socket.write(answer).onComplete(written -> {
                                closed.incrementAndGet();
                                socket.close();
                            });
                        } else {
                            socket.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n");
                        }
                    });
                });
        int port = server.listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture()
                .get(5, TimeUnit.SECONDS).actualPort();
        assertTrue(ProxyMain.applyBenchUpstream(proxy, host + "=127.0.0.1:" + port, ""));
        return new ClosingUpstream(server, closed);
    }

    record ClosingUpstream(io.vertx.core.net.NetServer server, AtomicInteger closed) implements AutoCloseable {
        @Override
        public void close() throws Exception {
            server.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void downloadGoesOnIntoTheCacheWhenTheClientLeaves() throws Exception {
        var content = randomText(64 * 1024).repeat(256);
        publishJar(CENTRAL, JAR, content);

        sendAsync(CENTRAL, JAR, resp -> {
            var got = new java.util.concurrent.atomic.AtomicLong();
            resp.handler(b -> {
                if (got.addAndGet(b.length()) > 1_000_000) resp.request().connection().close();
            });
            return Future.succeededFuture();
        });

        // The next client, maybe the same one retrying, gets a hit
        await(JAR + " to be cached", () -> Files.isRegularFile(cached(CENTRAL, JAR)));
    }

    @Test
    void downloadWithoutAValidatorIsNotResumed() throws Exception {
        // Without If-Range, a file changed meanwhile would continue the old one's bytes
        publishCutJar(true);
        etag = null;

        assertDownloadFails();
        assertEquals(List.of(), rangesAsked, "not even tried");
        assertStaysAbsent(cached(CENTRAL, JAR));
    }

    @Test
    void downloadThatCannotBeResumedIsNotCutWhenItPauses() throws Exception {
        // Cutting it could only fail it; before resumes, it carried on after the pause
        var content = publishCutJar(false);
        etag = null;
        cutGate = new CompletableFuture<>();

        var sent = getThroughStalls(1);
        cutGate.complete(null);
        assertEquals(content, answerTo(sent).text());
        assertEquals(List.of(), rangesAsked);
        awaitFile(cached(CENTRAL, JAR), content);
    }

    @Test
    void downloadThatCannotBeResumedIsCutAtTheClientsBudget() throws Exception {
        // A stall it never recovers from ends with a line, not a silent drop at 120s
        publishCutJar(false);
        etag = null;
        proxy.artifactCache.downloadIdleSeconds = 20;

        // A reset (bytes were sent) long before a stall check would come
        try {
            var response = answerTo(getPastTheBudget(JAR));
            assertEquals(502, response.status(), "got " + response.body().length + " bytes");
        } catch (java.util.concurrent.ExecutionException e) {
            // reset mid-body
        }
        assertStaysAbsent(cached(CENTRAL, JAR));
    }

    // A query string keeps a request out of the cache: relayed as it is
    static final String RELAYED_JAR = JAR + "?relayed";

    /** Cut by the client's budget: reset mid-body, well before the MITM server's 120s. */
    static void assertCutAtTheBudget(String path) throws Exception {
        var sent = getPastTheBudget(path);
        try {
            var response = answerTo(sent);
            fail("got " + response.status() + " with " + response.body().length + " bytes");
        } catch (java.util.concurrent.ExecutionException e) {
            // reset mid-body
        }
    }

    /**
     * A GET whose answer stops partway: once the client has read part of its body, and so the
     * client's budget counts from that last byte, moves the clock past the budget. Not answered
     * before then, so a failure of its own, which would come at once, does not pass for the cut.
     */
    static Future<Response> getPastTheBudget(String path) throws Exception {
        var received = new java.util.concurrent.atomic.AtomicLong();
        var sent = getCounting(path, received);
        await("part of the body to reach the client", () -> received.get() > 0);
        assertFalse(sent.isComplete(), "answered before the budget");
        passTheBudget(sent);
        return sent;
    }

    /**
     * Moves the clock past the client's budget, again each time the watchdog waits a whole budget
     * once more: it does while upstream's answer is held back, which is not a stall.
     */
    static void passTheBudget(Future<?> sent) throws Exception {
        var budget = Duration.ofMillis(proxy.upstream.clientSilenceBudgetMillis);
        CLOCK.advancePastTimer("the watchdog to wait out the client's budget", budget);
        await("the client's budget to end its request", () -> {
            if (!sent.isComplete()) CLOCK.advanceIfWaiting(budget);
            return sent.isComplete();
        });
    }

    @Test
    void relayThatStallsMidBodyIsCutAtTheClientsBudget() throws Exception {
        // Not left to the MITM server's idle timeout, which drops the client silently at 120s (#929)
        publishCutJar(false);

        assertCutAtTheBudget(RELAYED_JAR);
        assertEquals(0, rangesAsked.size(), "a relay is not resumed");
    }

    @Test
    void cacheMissAnsweredWithAStallingErrorIsCutAtTheClientsBudget() throws Exception {
        // An error is relayed, not cached; its body stalls like any other (#1192)
        routes.put(CENTRAL + " " + JAR, new Reply(403, randomText(64 * 1024).getBytes(StandardCharsets.UTF_8), null));
        errorsToStall.set(1);

        assertCutAtTheBudget(JAR);
    }

    @Test
    void redirectAnsweredWithAStallingErrorIsCutAtTheClientsBudget() throws Exception {
        var cdnPath = "/cdn/lib-1.0.jar";
        routes.put(CENTRAL + " " + JAR, new Reply(302, null, "https://" + CENTRAL + cdnPath));
        routes.put(CENTRAL + " " + cdnPath, new Reply(403, randomText(64 * 1024).getBytes(StandardCharsets.UTF_8), null));
        errorsToStall.set(1);

        assertCutAtTheBudget(JAR);
        assertEquals(1, hitsOn(CENTRAL, cdnPath));
    }

    @Test
    void downloadRelayedUncachedAfterACacheWriteErrorIsCutAtTheClientsBudget() throws Exception {
        publishCutJar(false);
        // No temp file can be made beside the artifact: the download is relayed uncached
        var dir = cached(CENTRAL, JAR).getParent();
        Files.createDirectories(dir);
        var perms = Files.getPosixFilePermissions(dir);
        Files.setPosixFilePermissions(dir, java.nio.file.attribute.PosixFilePermissions.fromString("r-xr-xr-x"));
        try {
            assumeFalse(Files.isWritable(dir), "needs a directory this user cannot write to (not root)");
            assertCutAtTheBudget(JAR);
            assertEquals(List.of(), rangesAsked, "an uncached relay is not resumed");
        } finally {
            Files.setPosixFilePermissions(dir, perms);
        }
    }

    @Test
    void relayWithNoAnswerIsA502AtTheClientsBudget() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        getsToIgnore.set(1);

        var sent = getAsync(CENTRAL, RELAYED_JAR);
        await("the GET to reach upstream", () -> hitsOn(CENTRAL, JAR) == 1);
        assertFalse(sent.isComplete(), "answered before the budget");
        passTheBudget(sent);
        assertEquals(502, answerTo(sent).status());
    }

    @Test
    void relayStillConnectingIsA502AtTheClientsBudget() throws Exception {
        // A GET has no body to wait for: the connect is upstream's time, not the client's
        assumeTrue(Platform.isLinux(),
                "needs Linux's full-accept-queue behaviour to make a connect time out");
        try (var blackHole = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress());
             var first = new java.net.Socket();
             var second = new java.net.Socket()) {
            first.connect(blackHole.getLocalSocketAddress());
            second.connect(blackHole.getLocalSocketAddress());
            proxy.overrideUpstream(CENTRAL, "127.0.0.1", blackHole.getLocalPort());
            proxy.upstream.clientSilenceBudgetMillis = 2_000;

            assertEquals(502, getAsync(CENTRAL, RELAYED_JAR).toCompletionStage().toCompletableFuture()
                    .get(8, TimeUnit.SECONDS).status());
        }
        // The relay's connect is still pending (its timeout is 30 s), and the closed black hole
        // refuses it: that backs Central off. Let it land here, where reset() clears it, rather
        // than in the middle of the next test, whose hits it would serve unconfirmed (#1066)
        await("the connect the relay left behind to be refused", () -> proxy.artifactCache.inBackoff(CENTRAL));
    }

    @Test
    void relayIsNotCutWhileEverySilenceIsWithinTheBudget() throws Exception {
        // Longer than the budget in all, but each byte the client gets starts it again
        var content = publishCutJar(false);
        cutGate = new CompletableFuture<>();
        var head = new CompletableFuture<Void>();
        gates.put("GET " + CENTRAL + " " + JAR, head);
        var silence = Duration.ofMillis(proxy.upstream.clientSilenceBudgetMillis * 2 / 3);

        var received = new java.util.concurrent.atomic.AtomicLong();
        var sent = getCounting(RELAYED_JAR, received);
        await("the GET to reach upstream", () -> hitsOn(CENTRAL, JAR) == 1);
        CLOCK.advance(silence);
        head.complete(null);
        await("half of the body to reach the client", () -> received.get() == content.length() / 2);
        CLOCK.advance(silence);
        cutGate.complete(null);
        assertEquals(content, answerTo(sent).text());
    }

    @Test
    void downloadGoesOnIntoTheCacheWhenTheClientLeftBeforeItsHead() throws Exception {
        // Left while the head was awaited: no budget for anyone, so the stall is resumed
        var content = publishCutJar(false);
        cutBeforeBody = true;
        proxy.artifactCache.downloadIdleSeconds = 10;
        // Once the head is there, less of the budget is left than a stall check and a resume need
        proxy.upstream.clientSilenceBudgetMillis = 40_000;
        var head = new CompletableFuture<Void>();
        arrivalGates.put("GET " + CENTRAL + " " + JAR, head);

        var connection = new CompletableFuture<HttpConnection>();
        requestAsync(CENTRAL, JAR, req -> {
            req.send();
            connection.complete(req.connection());
            return Future.succeededFuture();
        });
        await("the GET to reach upstream", () -> hitsOn(CENTRAL, JAR) == 1);
        connection.get(10, TimeUnit.SECONDS).close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        for (int i = 0; i < 3; i++) EventLoops.turn(vertx); // the proxy has seen the client leave
        CLOCK.advance(Duration.ofSeconds(30));
        head.complete(null);
        var stallCheck = Duration.ofSeconds(proxy.artifactCache.downloadIdleSeconds);
        // The first is set with the head, the one that counts once the file to write to is open
        await("the stall check", () -> CLOCK.dueTimes(stallCheck.minusSeconds(1), stallCheck).size() == 2);
        CLOCK.advance(stallCheck);

        awaitFile(cached(CENTRAL, JAR), content);
    }

    @Test
    void connectCutShortByTheClientsBudgetDoesNotStartTheBackoff() throws Exception {
        // A listener whose accept queue is full drops further SYNs: the connect times out.
        // That is how Linux behaves; macOS completes or resets connections past the backlog, so
        // there the connect does not time out and this would be testing something else.
        assumeTrue(Platform.isLinux(),
                "needs Linux's full-accept-queue behaviour to make a connect time out");
        publishJar(CENTRAL, JAR, "v1");
        try (var blackHole = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress());
             var first = new java.net.Socket();
             var second = new java.net.Socket()) {
            first.connect(blackHole.getLocalSocketAddress());
            second.connect(blackHole.getLocalSocketAddress());
            proxy.overrideUpstream(CENTRAL, "127.0.0.1", blackHole.getLocalPort());
            proxy.upstream.clientSilenceBudgetMillis = 2_000;

            assertEquals(502, get(CENTRAL, JAR).status());
            assertFalse(proxy.artifactCache.inBackoff(CENTRAL), "our own short timeout says nothing about the domain");
        }
    }

    @Test
    void clientThatStopsReadingIsNotTakenForAStalledUpstream() throws Exception {
        // More than the sockets between here and upstream take, so upstream is paused
        var content = randomText(64 * 1024).repeat(256);
        publishJar(CENTRAL, JAR, content);
        etag = ETAG;
        // The real time upstream has to go on once let go of: TCP backs off its probes of a window held
        // at zero, so it may take a while, and a cut would then be the watchdog's job (#1116)
        proxy.artifactCache.downloadIdleSeconds = 20;
        var holds = proxy.upstream.sourceHolds.get();
        var paused = new CompletableFuture<HttpClientResponse>();

        Buffer body;
        var reader = slowReader(false);
        try {
            var receiving = requestAsync(reader, CENTRAL, JAR, req -> req.send().compose(resp -> {
                var received = io.vertx.core.Promise.<Buffer>promise();
                var buffer = Buffer.buffer(content.length());
                resp.pause();
                resp.handler(buffer::appendBuffer);
                resp.endHandler(end -> received.complete(buffer));
                resp.exceptionHandler(received::tryFail);
                paused.complete(resp);
                return received.future();
            }));
            var resp = paused.get(10, TimeUnit.SECONDS);
            // Held for the disk, it would soon read on by itself
            await("the download to wait for the client", () -> {
                EventLoops.awaitHeldBack(proxy.upstream.sourceHolds, holds, vertx);
                return proxy.artifactCache.waitsForClient;
            });
            assertFalse(noDownloadInFlight(cached(CENTRAL, JAR).getParent()), "the client's side took it all, so nothing was paused");
            for (int check = 0; check < 2; check++) {
                CLOCK.advance(Duration.ofSeconds(25)); // past a stall check
                EventLoops.turn(vertx); // which has run
            }
            // Checked again as soon as upstream is let go of: an idle clock the pause left running cuts it then
            clientContext.runOnContext(v -> resp.resume());
            body = receiving.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
        } finally {
            reader.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        }

        assertEquals(content.length(), body.length());
        assertEquals(hex("SHA-1", content.getBytes()), hex("SHA-1", body.getBytes()));
        assertEquals(List.of(), rangesAsked, "a healthy upstream was cut, while the client was paused or as it went on");
    }

    @Test
    void cacheMissThrottledIsAskedAgainAfterRetryAfter() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        getsToThrottle.set(1);
        throttleRetryAfter = "1";

        var sent = getAsync(CENTRAL, JAR);
        CLOCK.advancePastTimer("the wait Retry-After asks for", Duration.ofSeconds(1));
        var response = answerTo(sent);

        assertEquals(200, response.status());
        assertEquals("v1", response.text());
        assertEquals(1, throttledAt.size());
        awaitFile(cached(CENTRAL, JAR), "v1");
    }

    @Test
    void retryAfterIsReadAsSecondsOrDate() {
        assertEquals(3_000, ArtifactCacheHandler.retryAfterMillis(" 3 "));
        assertEquals(-1, ArtifactCacheHandler.retryAfterMillis(null));
        assertEquals(-1, ArtifactCacheHandler.retryAfterMillis("soon"));
        assertEquals(0, ArtifactCacheHandler.retryAfterMillis("Wed, 21 Oct 2015 07:28:00 GMT"));
        assertTrue(ArtifactCacheHandler.retryAfterMillis("99999999999999") > 1_000_000_000L);
    }

    @Test
    void cacheMissThrottledWithoutRetryAfterBacksOff() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        getsToThrottle.set(1);

        var sent = getAsync(CENTRAL, JAR);
        CLOCK.advancePastTimer("the base backoff", Duration.ofSeconds(2));
        assertEquals("v1", answerTo(sent).text());
    }

    @Test
    void cacheMissThrottledPastAGradleTimeoutRelaysTheRetryAfter() throws Exception {
        // 26s fits the silence budget (110s) but not Gradle's 30s socket timeout with 5s to spare
        publishJar(CENTRAL, JAR, "v1");
        getsToThrottle.set(1);
        throttleRetryAfter = "26";

        var answer = sendAsync(CENTRAL, JAR, resp -> Future.succeededFuture(
                resp.statusCode() + " " + resp.getHeader("Retry-After")))
                .toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);

        assertEquals("429 26", answer);
    }

    @Test
    void overflowingRetryAfterIsNotGivenTheDomainsNextSlot() {
        // With a slot already reserved, its nanoseconds wrapped negative and took the next one, asking again at once
        var cache = proxy.artifactCache;
        var domain = "overflow.example";
        assertTrue(cache.throttleDelay(domain, CLOCK.nanoTime(), "1", 0) >= 0, "a wait that fits is scheduled");

        assertEquals(-1, cache.throttleDelay(domain, CLOCK.nanoTime(), "99999999999999", 0));
    }

    @Test
    void cacheMissThrottledBeyondTheBudgetRelaysTheRetryAfter() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        getsToThrottle.set(5);
        throttleRetryAfter = "600";

        var answer = sendAsync(CENTRAL, JAR, resp -> Future.succeededFuture(
                resp.statusCode() + " " + resp.getHeader("Retry-After")))
                .toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);

        assertEquals("429 600", answer);
        assertEquals(1, throttledAt.size(), "not asked again, the wait cannot fit");
    }

    static int jarGets() {
        return hits.entrySet().stream().filter(e -> e.getKey().startsWith("GET")).mapToInt(e -> e.getValue().get()).sum();
    }

    @Test
    void throttledMissesOfOneDomainAreSpacedApart() throws Exception {
        for (var i = 0; i < 3; i++) publishJar(CENTRAL, "/maven2/g/a" + i + "/1/a" + i + "-1.jar", "v" + i);
        getsToThrottle.set(3);
        throttleRetryAfter = "1";
        // So that no probe's idle timer, of the same second, is taken for a slot
        proxy.upstream.probeReadIdleSeconds = 15;

        var all = new java.util.ArrayList<Future<Response>>();
        for (var i = 0; i < 3; i++) all.add(getAsync(CENTRAL, "/maven2/g/a" + i + "/1/a" + i + "-1.jar"));
        var slots = Eventually.poll("the three throttled to wait", () -> {
            var due = CLOCK.dueTimes(Duration.ofMillis(1), Duration.ofMillis(1_500));
            return throttledAt.size() == 3 && due.size() == 3 ? due : null;
        });

        // 3 throttled, then 3 asked again, one slot after the other: Retry-After, then two
        // spacings of 250ms, not all at once after 1s. The clock dates a timer when it is set, a
        // moment after its slot was computed, and its delay is rounded down to the ms: the gaps it
        // reads are near 250ms, not exactly it, and a slow runner widens the difference (#3442)
        assertTrue(slots.get(1) - slots.get(0) >= TimeUnit.MILLISECONDS.toNanos(200), "spaced: " + slots);
        assertTrue(slots.get(2) - slots.get(1) >= TimeUnit.MILLISECONDS.toNanos(200), "spaced: " + slots);
        CLOCK.advance(Duration.ofMillis(1_501));
        for (var f : all) assertEquals(200, answerTo(f).status());
        assertEquals(6, jarGets());
    }

    @Test
    void headThatNeverComesIsAnErrorBeforeTheClientIsDropped() throws Exception {
        // Otherwise the MITM server's idle timeout drops the client, silently (#925)
        publishJar(CENTRAL, JAR, "v1");
        getsToIgnore.set(1);
        proxy.upstream.clientSilenceBudgetMillis = 1_000;

        assertEquals(502, get(CENTRAL, JAR).status());
    }

    @Test
    void lateHeadWhoseBodyStallsIsAnsweredWithinTheClientsBudget() throws Exception {
        // The head takes most of the budget (an npm shasum lookup before it counts too), then
        // no body follows. A stall check a whole downloadIdleSeconds away came after the MITM
        // server had dropped the client, silently (#925)
        publishCutJar(false);
        cutBeforeBody = true;
        // The check lands where the budget leaves too little to resume, or a resume is refused:
        // a 502 either way, not a timing race between the two
        honourRange = false;
        var head = new CompletableFuture<Void>();
        gates.put("GET " + CENTRAL + " " + JAR, head);
        var left = Duration.ofSeconds(10); // of the client's budget, half a stall check

        // What is under test is the timeout: the proxy answers before the MITM server would
        // drop the client (10s past the budget in production), not a stall check 20s away
        var sent = getAsync(CENTRAL, JAR);
        await("the GET to reach upstream", () -> hitsOn(CENTRAL, JAR) == 1);
        CLOCK.advance(Duration.ofMillis(proxy.upstream.clientSilenceBudgetMillis).minus(left));
        head.complete(null);
        CLOCK.advancePastTimerBetween("a check within what is left of the budget", Duration.ofSeconds(1), left);
        var response = answerTo(sent);
        assertEquals(502, response.status(), "an error the client retries");
        assertNull(response.checksumHeader(), "the error does not describe itself as the artifact");
    }

    @Test
    void artifactWithoutChecksumIsRelayedUncached() throws Exception {
        routes.put(CENTRAL + " " + JAR, new Reply(200, "v1".getBytes(), null));
        assertEquals("v1", get(CENTRAL, JAR).text());
        assertStaysAbsent(cached(CENTRAL, JAR));
    }

    @Test
    void changedChecksumEvictsAndNextRequestRefetches() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitFile(cached(CENTRAL, JAR), "v1");

        publishJar(CENTRAL, JAR, "v2");
        assertEquals(hex("SHA-1", "v2".getBytes()), get(CENTRAL, JAR + ".sha1").text());
        assertFalse(Files.exists(cached(CENTRAL, JAR)));

        assertEquals("v2", get(CENTRAL, JAR).text());
        awaitFile(cached(CENTRAL, JAR), "v2");
    }

    @Test
    void withdrawnReleaseIsEvicted() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitFile(cached(CENTRAL, JAR), "v1");

        routes.clear();
        assertEquals(404, get(CENTRAL, JAR + ".sha1").status());
        assertFalse(Files.exists(cached(CENTRAL, JAR)));
        assertEquals(404, get(CENTRAL, JAR).status());
    }

    @Test
    void sidecarsAreAlwaysFetchedFresh() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitFile(cached(CENTRAL, JAR), "v1");
        hits.clear();

        get(CENTRAL, JAR + ".sha1");
        get(CENTRAL, JAR + ".sha1");
        assertEquals(2, hitsOn(CENTRAL, JAR + ".sha1"));
    }

    /**
     * Cache {@code v1}, then ask for its {@code sidecar} and commit {@code v2}, looked up after that ask,
     * while upstream's answer to it is held (#1542). Upstream answers then with the route as it was
     * when asked; {@code whileHeld} runs once the ask arrived, before the commit.
     */
    static Future<Response> sidecarAskedBeforeANewerCopy(String sidecar, Runnable whileHeld) throws Exception {
        get(CENTRAL, JAR);
        var artifact = cached(CENTRAL, JAR);
        awaitFile(artifact, "v1");
        VerifiedArtifactStore.expireConfirmation(artifact, Sidecar.SHA1);
        hits.clear();

        // Held by a gate opened after the commit, never a timer, so load cannot reorder them (#2695).
        // Held past the class's 1 s probe timeout, the probe would be retried and miss the race
        proxy.upstream.probeReadIdleSeconds = 15;
        var held = new CompletableFuture<Void>();
        arrivalGates.put("GET " + CENTRAL + " " + JAR + sidecar, held);
        var response = getAsync(CENTRAL, JAR + sidecar);
        await("the sidecar fetch", () -> hitsOn(CENTRAL, JAR + sidecar) == 1);
        whileHeld.run();
        commitV2(artifact, Instant.now());
        held.complete(null);
        return response;
    }

    /** Commit "v2" as the cached copy, as a download looked up at {@code lookedUp} would. */
    static void commitV2(Path artifact, Instant lookedUp) throws Exception {
        var download = Files.createTempFile(artifact.getParent(), "dl-", ".tmp");
        Files.writeString(download, "v2");
        assertEquals(VerifiedArtifactStore.Commit.COMMITTED, VerifiedArtifactStore.verifyAndCommit(download, artifact,
                Sidecar.SHA1, hex("SHA-1", V2).getBytes(StandardCharsets.US_ASCII), true, lookedUp));
    }

    static final byte[] V2 = "v2".getBytes(StandardCharsets.UTF_8);

    @Test
    void sidecarFromAProbeBeforeTheCopysConfirmationServesTheCopysOwn() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        var response = sidecarAskedBeforeANewerCopy(".sha1", () -> {});

        var answer = response.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
        assertEquals(200, answer.status());
        assertEquals(hex("SHA-1", V2), answer.text(), "the older answer's checksum describes other bytes than the cache serves");
        assertEquals("v2", Files.readString(cached(CENTRAL, JAR)));
    }

    @Test
    void sidecarTheCopyDoesNotStoreIsAskedAgainAfterItsConfirmation() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        var md5 = CENTRAL + " " + JAR + ".md5";
        routes.put(md5, new Reply(200, hex("MD5", "v1".getBytes(StandardCharsets.UTF_8)).getBytes(), null));
        var v2Md5 = new Reply(200, hex("MD5", V2).getBytes(), null);
        var response = sidecarAskedBeforeANewerCopy(".md5", () -> routes.put(md5, v2Md5));

        var answer = response.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
        assertEquals(200, answer.status());
        assertEquals(hex("MD5", V2), answer.text(), "the older answer's checksum describes other bytes than the cache serves");
        assertEquals(2, hitsOn(CENTRAL, JAR + ".md5"), "asked again, once");
        assertEquals("v2", Files.readString(cached(CENTRAL, JAR)));
    }

    @Test
    void offlineServesCachedArtifactAndStoredSidecars() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        routes.put(CENTRAL + " " + JAR + ".md5", new Reply(200, hex("MD5", "v1".getBytes()).getBytes(), null));
        routes.put(CENTRAL + " " + JAR + ".asc", new Reply(200, "signature".getBytes(), null));
        get(CENTRAL, JAR);
        awaitStoredJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR + ".md5");
        get(CENTRAL, JAR + ".asc");

        offline();
        assertEquals("v1", get(CENTRAL, JAR).text());
        var sha1 = get(CENTRAL, JAR + ".sha1");
        assertEquals(200, sha1.status());
        assertEquals(hex("SHA-1", "v1".getBytes()), sha1.text());
        assertEquals(hex("MD5", "v1".getBytes()), get(CENTRAL, JAR + ".md5").text());
        assertEquals("signature", get(CENTRAL, JAR + ".asc").text());
        assertEquals(502, get(CENTRAL, JAR + ".sha512").status(), "never stored, so nothing to serve");
    }

    @Test
    void backoffAnswersFromStoredCopiesWithoutRetrying() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitStoredJar(CENTRAL, JAR, "v1");

        offline();
        get(CENTRAL, JAR + ".sha1");
        online(CENTRAL);
        hits.clear();
        publishJar(CENTRAL, JAR, "v2");

        assertEquals(hex("SHA-1", "v1".getBytes()), get(CENTRAL, JAR + ".sha1").text(),
                "within the backoff the stored copy answers");
        assertEquals("v1", get(CENTRAL, JAR).text());
        assertEquals(0, hitsOn(CENTRAL, JAR + ".sha1"));
        assertEquals(0, headsOn(CENTRAL, JAR));
    }

    @Test
    void backoffNeverTurnsAnAnswerableRequestIntoAnError() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitStoredJar(CENTRAL, JAR, "v1");
        offline();
        get(CENTRAL, JAR + ".sha1");
        online(CENTRAL);

        // Nothing stored to fall back on, so upstream is asked despite the backoff
        var other = "/maven2/org/example/other/1.0/other-1.0.jar";
        publishJar(CENTRAL, other, "o1");
        assertEquals(hex("SHA-1", "o1".getBytes()), get(CENTRAL, other + ".sha1").text());

        // ...and that answer ended the backoff: the cached jar is confirmed again
        publishJar(CENTRAL, JAR, "v2");
        assertEquals("v2", get(CENTRAL, JAR).text());
    }

    @Test
    void unusableAnswerConfirmsNothing() throws Exception {
        publishJar(PORTAL, PLUGIN_JAR, "p1");
        get(PORTAL, PLUGIN_JAR);
        awaitFile(cached(PORTAL, PLUGIN_JAR), "p1");

        // Upstream is reachable but its answer cannot be used: not a reason to serve unconfirmed
        routes.put(PORTAL + " " + PLUGIN_JAR + ".sha1", new Reply(302, null, "ftp://" + PORTAL + "/x.sha1"));
        routes.put(PORTAL + " " + PLUGIN_JAR, new Reply(200, "p2".getBytes(), null));
        hits.clear();
        assertEquals("p2", get(PORTAL, PLUGIN_JAR).text());
        assertEquals(1, hitsOn(PORTAL, PLUGIN_JAR), "upstream answered, not the cache");

        // ...and it is not mistaken for an outage either
        routes.put(PORTAL + " " + PLUGIN_JAR + ".sha1", new Reply(200, hex("SHA-1", "p2".getBytes()).getBytes(), null));
        assertEquals(hex("SHA-1", "p2".getBytes()), get(PORTAL, PLUGIN_JAR + ".sha1").text());
    }

    @Test
    void centralSidecarThatContradictsTheHeaderDoesNotEvict() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        routes.put(CENTRAL + " " + JAR + ".asc", new Reply(200, "sig-1".getBytes(), null));
        get(CENTRAL, JAR);
        awaitFile(cached(CENTRAL, JAR), "v1");
        get(CENTRAL, JAR + ".asc");

        // An old artifact whose .sha1 file is wrong, while the server-computed header is right
        var wrong = hex("SHA-1", "something else".getBytes());
        routes.put(CENTRAL + " " + JAR + ".sha1", new Reply(200, wrong.getBytes(), null));
        assertEquals(wrong, get(CENTRAL, JAR + ".sha1").text(), "the client still sees upstream's file");
        assertTrue(Files.exists(cached(CENTRAL, JAR)), "the HEAD confirmed the artifact");

        // A re-signed artifact: the header still confirms it, so the new signature is kept
        routes.put(CENTRAL + " " + JAR + ".asc", new Reply(200, "sig-2".getBytes(), null));
        get(CENTRAL, JAR + ".asc");
        assertTrue(Files.exists(cached(CENTRAL, JAR)));
        assertEquals("sig-2", Files.readString(Sidecar.ASC.storedFile(cached(CENTRAL, JAR))));
    }

    /**
     * A signature request on Central whose answer disagrees with the stored "sig-1", so the checksum
     * header settles it, while a newer copy "v2" with its own "sig-2" is committed during that
     * header's HEAD (#1555). The commit's lookup comes after the sidecar's, but before the HEAD's,
     * so the header matches the new copy; the sidecar answer, which described the old one, must not
     * change what is stored beside it. Returns the stored signature once the client has its answer.
     */
    static Path signatureSettledAcrossANewerCopy(Reply ascAnswer) throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        var asc = CENTRAL + " " + JAR + ".asc";
        routes.put(asc, new Reply(200, "sig-1".getBytes(), null));
        get(CENTRAL, JAR);
        var artifact = cached(CENTRAL, JAR);
        awaitStoredJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR + ".asc");
        var storedAsc = Sidecar.ASC.storedFile(artifact);
        awaitFile(storedAsc, "sig-1");
        VerifiedArtifactStore.expireConfirmation(artifact, Sidecar.SHA1);
        if (ascAnswer == null) routes.remove(asc); else routes.put(asc, ascAnswer);
        hits.clear();

        // Each step is held by a gate the test opens, never a timer, so load cannot reorder them (#2695).
        // Held past the class's 1 s probe timeout, the HEAD would be retried and miss the race
        proxy.upstream.probeReadIdleSeconds = 15;
        var sidecarHeld = new CompletableFuture<Void>();
        var headHeld = new CompletableFuture<Void>();
        gates.put("GET " + asc, sidecarHeld);
        gates.put("HEAD " + CENTRAL + " " + JAR, headHeld);
        var response = getAsync(CENTRAL, JAR + ".asc");
        await("the sidecar fetch", () -> hitsOn(CENTRAL, JAR + ".asc") == 1);
        // Before the sidecar's answer, so before the header's lookup, which follows that answer
        var committedLookup = Instant.now();
        sidecarHeld.complete(null);
        await("the header's HEAD", () -> headsOn(CENTRAL, JAR) == 1);
        publishJar(CENTRAL, JAR, "v2");
        commitV2(artifact, committedLookup);
        Files.writeString(storedAsc, "sig-2");
        // Answered as the routes are now: the header describes "v2"
        headHeld.complete(null);

        var answer = response.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
        assertEquals(1, headsOn(CENTRAL, JAR), "settled by the header");
        assertEquals("v2", Files.readString(artifact));
        assertEquals(200, answer.status());
        assertEquals("sig-2", answer.text(), "the copy's own signature, not the answer about the old one");
        return storedAsc;
    }

    @Test
    void withdrawnSignatureOfAnOlderCopyKeepsTheNewerCopysOwn() throws Exception {
        var storedAsc = signatureSettledAcrossANewerCopy(null);
        assertTrue(Files.exists(storedAsc), "the 404 was about the old copy, not the one now cached");
        assertEquals("sig-2", Files.readString(storedAsc));
    }

    @Test
    void signatureOfAnOlderCopyIsNotStoredBesideANewerOne() throws Exception {
        var storedAsc = signatureSettledAcrossANewerCopy(new Reply(200, "sig-0".getBytes(), null));
        assertEquals("sig-2", Files.readString(storedAsc), "sig-0 was fetched before the copy it would describe");
    }

    /**
     * Two requests for one signature on Central, the second sent while the first one's sidecar GET is
     * held, where the answer disagrees with the stored copy so the header settles it (#1567). Asked
     * twice, the answer settled last overwrote or dropped what the other stored; the second request
     * joins the first and gets its answer instead.
     */
    @Test
    void overlappingRequestsForOneSignatureShareOneLookup() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        var asc = CENTRAL + " " + JAR + ".asc";
        routes.put(asc, new Reply(200, "sig-1".getBytes(), null));
        get(CENTRAL, JAR);
        var artifact = cached(CENTRAL, JAR);
        awaitStoredJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR + ".asc");
        var storedAsc = Sidecar.ASC.storedFile(artifact);
        awaitFile(storedAsc, "sig-1");
        routes.put(asc, new Reply(200, "sig-2".getBytes(), null));
        hits.clear();

        var gate = new CompletableFuture<Void>();
        gates.put("GET " + asc, gate);
        var first = getAsync(CENTRAL, JAR + ".asc");
        await("the first sidecar fetch", () -> hitsOn(CENTRAL, JAR + ".asc") == 1);
        var second = joinedOrAskedAgain(proxy.artifactCache.sidecarSettles,
                () -> getAsync(CENTRAL, JAR + ".asc"), () -> hitsOn(CENTRAL, JAR + ".asc") == 2);
        gate.complete(null);

        for (var answer : List.of(first, second)) {
            var response = answer.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
            assertEquals(200, response.status());
            assertEquals("sig-2", response.text());
        }
        assertEquals(1, hitsOn(CENTRAL, JAR + ".asc"), "the second request joined the first one's lookup");
        assertEquals(1, headsOn(CENTRAL, JAR), "settled by one header");
        assertEquals("sig-2", Files.readString(storedAsc));
    }

    /** Two requests for an artifact whose confirmation has expired share one probe (#1567). */
    @Test
    void overlappingConfirmationsOfOneCopyShareOneProbe() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitStoredJar(CENTRAL, JAR, "v1");
        hits.clear();

        var gate = new CompletableFuture<Void>();
        gates.put("HEAD " + CENTRAL + " " + JAR, gate);
        var first = getAsync(CENTRAL, JAR);
        await("the first probe", () -> headsOn(CENTRAL, JAR) == 1);
        var second = joinedOrAskedAgain(proxy.artifactCache.confirmations,
                () -> getAsync(CENTRAL, JAR), () -> headsOn(CENTRAL, JAR) == 2);
        gate.complete(null);

        var responses = List.of(first.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS),
                second.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS));
        assertEquals(1, headsOn(CENTRAL, JAR), "the second request joined the first one's probe");
        for (var response : responses) {
            assertEquals(200, response.status());
            assertEquals("v1", response.text());
            // Probed twice, the later renewal superseded the other answer, which then went out without it
            assertEquals(hex("SHA-1", "v1".getBytes()), response.checksumHeader(), "confirmed by upstream's header");
        }
        assertEquals(0, hitsOn(CENTRAL, JAR), "served from the cache");
    }

    /**
     * Send a request while another one's lookup is held, and wait until it either joined that lookup or
     * asked upstream itself ({@code askedAgain}), so the test releases the held one only after either.
     */
    static <T> Future<T> joinedOrAskedAgain(SingleFlight<?, ?> lookups, Supplier<Future<T>> request,
                                            Condition askedAgain) throws Exception {
        var joinedBefore = lookups.joined();
        var sent = request.get();
        await("the second request to join or ask", () -> lookups.joined() > joinedBefore || askedAgain.holds());
        return sent;
    }

    @Test
    void requestWithQueryIsRelayedUncached() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        assertEquals("v1", get(CENTRAL, JAR + "?x=1").text());
        assertStaysAbsent(cached(CENTRAL, JAR));
    }

    @Test
    void backoffStillDownloadsWhatIsOnlyInM2() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitStoredJar(CENTRAL, JAR, "v1");
        offline();
        get(CENTRAL, JAR + ".sha1");
        online(CENTRAL);

        var other = "/maven2/org/example/other/1.0/other-1.0.jar";
        publishJar(CENTRAL, other, "o1");
        var m2 = Environment.m2Repository().resolve("org/example/other/1.0/other-1.0.jar");
        Files.createDirectories(m2.getParent());
        Files.writeString(m2, "o1");
        assertEquals("o1", get(CENTRAL, other).text(), "a ~/.m2 copy is no fallback, so upstream is asked");
    }

    @Test
    void droppedConnectionServesTheCachedCopy() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitFile(cached(CENTRAL, JAR), "v1");

        var jar = routes.get(CENTRAL + " " + JAR);
        routes.put(CENTRAL + " " + JAR, new Reply(DROP, null, null));
        hits.clear();
        assertEquals("v1", get(CENTRAL, JAR).text());
        assertEquals(2, headsOn(CENTRAL, JAR), "retried once before treating it as an outage");
        routes.put(CENTRAL + " " + JAR, jar);
    }

    @Test
    void throttledProbeServesTheCachedCopy() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitFile(cached(CENTRAL, JAR), "v1");

        routes.put(CENTRAL + " " + JAR, new Reply(429, null, null));
        hits.clear();
        assertEquals("v1", get(CENTRAL, JAR).text());
        assertEquals(1, headsOn(CENTRAL, JAR));
        assertEquals(0, hitsOn(CENTRAL, JAR + ".sha1"), "a 429 is not answered by asking again");
        assertEquals(0, hitsOn(CENTRAL, JAR));
    }

    /** A throttled answer, as Maven Central's edge sends one: what a client needs to wait it out. */
    static Reply throttled(String body) {
        return new Reply(429, body.getBytes(), null, null, Map.of("Retry-After", "17",
                "X-RateLimit-Remaining", "0", "Content-Type", "application/json"));
    }

    static void assertThrottledAsUpstreamSent(Response response, String body) {
        assertEquals(429, response.status());
        assertEquals("17", response.headers().get("Retry-After"), "the client decides how long to wait from it");
        assertEquals("0", response.headers().get("X-RateLimit-Remaining"));
        assertEquals("application/json", response.headers().get("Content-Type"));
        assertEquals(body, response.text());
    }

    @Test
    void throttledSidecarWithNothingStoredIsUpstreamsAnswer() throws Exception {
        routes.put(CENTRAL + " " + JAR + ".sha1", throttled("{\"slow\":\"down\"}"));
        assertThrottledAsUpstreamSent(get(CENTRAL, JAR + ".sha1"), "{\"slow\":\"down\"}");
    }

    @Test
    void failingSidecarWithNothingStoredIsUpstreamsAnswer() throws Exception {
        routes.put(CENTRAL + " " + JAR + ".sha1", new Reply(503, "down".getBytes(), null, null, Map.of("Retry-After", "17")));
        var response = get(CENTRAL, JAR + ".sha1");
        assertEquals(503, response.status());
        assertEquals("17", response.headers().get("Retry-After"));
        assertEquals("down", response.text());
    }

    @Test
    void throttledSignatureBesideAStoredArtifactIsUpstreamsAnswer() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitStoredJar(CENTRAL, JAR, "v1");
        // A signature the proxy never stored: nothing stands in for upstream's answer
        routes.put(CENTRAL + " " + JAR + ".asc", throttled("later"));
        assertThrottledAsUpstreamSent(get(CENTRAL, JAR + ".asc"), "later");
    }

    @Test
    void throttledMissIsUpstreamsAnswer() throws Exception {
        routes.put(CENTRAL + " " + JAR, throttled("later"));
        var sent = getAsync(CENTRAL, JAR);
        // Waited out once; the second wait would not leave the client its read timeout
        CLOCK.advancePastTimer("the wait for the first Retry-After", Duration.ofSeconds(17));
        assertThrottledAsUpstreamSent(answerTo(sent), "later");
    }

    /**
     * Maven Central's edge answers a rate-limited client 404 with a {@code Retry-After} (#2422), where
     * an artifact it does not have gets no {@code Retry-After}: a throttle, as a 429 is.
     */
    static Reply throttledAsNotFound(String body) {
        return new Reply(404, body.getBytes(), null, null, Map.of("Retry-After", "17",
                "X-RateLimit-Remaining", "0", "Content-Type", "application/json"));
    }

    @Test
    void notFoundWithRetryAfterOnAMissReachesTheClientAsA429() throws Exception {
        routes.put(CENTRAL + " " + JAR, throttledAsNotFound("later"));
        var before = proxy.upstream.throttles.snapshot().get(CENTRAL);
        var refusals = before == null ? 0 : before.refusals();

        // A 404 would tell Maven the artifact does not exist, and it would remember that
        var sent = getAsync(CENTRAL, JAR);
        CLOCK.advancePastTimer("the wait for the first Retry-After", Duration.ofSeconds(17));
        assertThrottledAsUpstreamSent(answerTo(sent), "later");
        assertTrue(proxy.upstream.throttles.snapshot().get(CENTRAL).refusals() > refusals,
                "counted as the refusal it is");
    }

    @Test
    void notFoundWithRetryAfterOnRelayedMetadataReachesTheClientAsA429() throws Exception {
        // Metadata is relayed, not cached: Maven records a 404 for it as missing for the day
        var metadata = "/maven2/org/example/lib/maven-metadata.xml";
        routes.put(CENTRAL + " " + metadata, throttledAsNotFound("later"));
        var before = proxy.upstream.throttles.snapshot().get(CENTRAL);
        var refusals = before == null ? 0 : before.refusals();

        assertThrottledAsUpstreamSent(get(CENTRAL, metadata), "later");
        assertTrue(proxy.upstream.throttles.snapshot().get(CENTRAL).refusals() > refusals,
                "counted as the refusal the backoff also took it for");
    }

    @Test
    void notFoundWithARetryAfterOfNoWaitIsAMissingArtifact() throws Exception {
        routes.put(CENTRAL + " " + JAR, new Reply(404, "no".getBytes(), null, null, Map.of("Retry-After", "0")));
        assertEquals(404, get(CENTRAL, JAR).status());
        assertFalse(proxy.artifactCache.inBackoff(CENTRAL));
    }

    @Test
    void notFoundWithRetryAfterOnASidecarReachesTheClientAsA429() throws Exception {
        routes.put(CENTRAL + " " + JAR + ".sha1", throttledAsNotFound("{\"slow\":\"down\"}"));
        assertThrottledAsUpstreamSent(get(CENTRAL, JAR + ".sha1"), "{\"slow\":\"down\"}");
    }

    @Test
    void notFoundWithRetryAfterAtARedirectTargetReachesTheClientAsA429() throws Exception {
        var plugin = "/m2/org/example/redirected/1.0/redirected-1.0.pom";
        var target = "/maven2/org/example/redirected/1.0/redirected-1.0.pom";
        routes.put(PORTAL + " " + plugin, new Reply(302, null, "https://" + CENTRAL + target));
        routes.put(CENTRAL + " " + target, throttledAsNotFound("later"));
        assertEquals(429, get(PORTAL, plugin).status());
    }

    @Test
    void notFoundWithRetryAfterOnAProbeServesTheCachedCopyAndStartsTheBackoff() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitStoredJar(CENTRAL, JAR, "v1");

        routes.put(CENTRAL + " " + JAR, throttledAsNotFound(""));
        hits.clear();
        assertEquals("v1", get(CENTRAL, JAR).text());
        assertEquals(1, headsOn(CENTRAL, JAR));
        assertTrue(Files.exists(cached(CENTRAL, JAR)), "a throttle says nothing of a withdrawal");
        assertTrue(proxy.artifactCache.inBackoff(CENTRAL), "it starts the backoff a 429 starts");
    }

    @Test
    void notFoundWithRetryAfterOnASidecarDoesNotEvictTheCachedCopy() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitStoredJar(CENTRAL, JAR, "v1");

        routes.put(CENTRAL + " " + JAR + ".sha1", throttledAsNotFound(""));
        routes.put(CENTRAL + " " + JAR, throttledAsNotFound(""));
        get(CENTRAL, JAR + ".sha1");
        assertTrue(Files.exists(cached(CENTRAL, JAR)), "a throttle is not a withdrawal");
    }

    @Test
    void throttledProbeStartsTheBackoff() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitStoredJar(CENTRAL, JAR, "v1");
        var other = "/maven2/org/example/other/1.0/other-1.0.jar";
        publishJar(CENTRAL, other, "o1");
        get(CENTRAL, other);
        awaitStoredJar(CENTRAL, other, "o1");

        routes.put(CENTRAL + " " + JAR, new Reply(429, null, null));
        hits.clear();
        assertEquals("v1", get(CENTRAL, JAR).text());
        assertTrue(proxy.artifactCache.inBackoff(CENTRAL), "a 429 starts the backoff");
        assertBackoffLeft(Upstream.UNREACHABLE_BACKOFF_SECONDS, "without Retry-After, the same 30s");

        // Neither the throttled artifact nor another one asks a domain that is refusing requests
        assertEquals("v1", get(CENTRAL, JAR).text());
        assertEquals("o1", get(CENTRAL, other).text());
        assertEquals(1, headsOn(CENTRAL, JAR));
        assertEquals(0, headsOn(CENTRAL, other));
    }

    @Test
    void throttledBackoffLastsAsLongAsRetryAfterWithinItsBound() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitStoredJar(CENTRAL, JAR, "v1");
        routes.put(CENTRAL + " " + JAR, new Reply(429, null, null));

        retryAfter = "45";
        get(CENTRAL, JAR);
        assertBackoffLeft(45, "as long as upstream asked");

        proxy.upstream.clearBackoffs();
        retryAfter = "3600";
        get(CENTRAL, JAR);
        assertBackoffLeft(60, "no longer than the bound isx's own downloads honour");

        proxy.upstream.clearBackoffs();
        retryAfter = "0";
        get(CENTRAL, JAR);
        assertFalse(proxy.artifactCache.inBackoff(CENTRAL), "upstream asked to be asked again at once");
    }

    @Test
    void throttledBackoffEndsOnAnAnswerThatIsNotA429() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitStoredJar(CENTRAL, JAR, "v1");
        routes.put(CENTRAL + " " + JAR, new Reply(429, null, null));
        get(CENTRAL, JAR);

        // Nothing stored to fall back on, so upstream is asked despite the backoff: a 429 keeps it on...
        var other = "/maven2/org/example/other/1.0/other-1.0.jar";
        routes.put(CENTRAL + " " + other, new Reply(429, null, null));
        var sent = getAsync(CENTRAL, other);
        // Waited out after 2s, 4s and 8s; the next wait would not leave the client its read timeout
        for (var wait : new int[] {2, 4, 8}) {
            CLOCK.advancePastTimer("the " + wait + "s wait after a 429", Duration.ofSeconds(wait));
        }
        assertEquals(429, answerTo(sent).status());
        assertTrue(proxy.artifactCache.inBackoff(CENTRAL), "a 429 does not end it");

        // ...and any other answer ends it
        publishJar(CENTRAL, other, "o1");
        assertEquals("o1", get(CENTRAL, other).text());
        assertFalse(proxy.artifactCache.inBackoff(CENTRAL), "an answer that is not a 429 ends it");
    }

    @Test
    void anAnswerSentBeforeTheBackoffBeganDoesNotEndIt() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitStoredJar(CENTRAL, JAR, "v1");
        var other = "/maven2/org/example/other/1.0/other-1.0.jar";
        publishJar(CENTRAL, other, "o1");
        hits.clear();

        // A download already in flight when the domain starts refusing requests...
        var gate = new CompletableFuture<Void>();
        gates.put("GET " + CENTRAL + " " + other, gate);
        var inFlight = getAsync(CENTRAL, other);
        await("the download in flight", () -> hitsOn(CENTRAL, other) == 1);
        routes.put(CENTRAL + " " + JAR, new Reply(429, null, null));
        get(CENTRAL, JAR);
        assertTrue(proxy.artifactCache.inBackoff(CENTRAL));

        // ...is answered, but that says nothing about the domain since
        gate.complete(null);
        assertEquals("o1", inFlight.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS).text());
        assertTrue(proxy.artifactCache.inBackoff(CENTRAL), "an answer to a request sent before it does not end it");
    }

    @Test
    void anAnswerSentBeforeALater429DoesNotEndTheBackoffItExtended() throws Exception {
        var other = "/maven2/org/example/other/1.0/other-1.0.jar";
        publishJar(CENTRAL, other, "o1");
        var third = "/maven2/org/example/third/1.0/third-1.0.jar";
        routes.put(CENTRAL + " " + third, new Reply(429, null, null));
        hits.clear();

        // A refused connect starts the backoff; a download with no copy to fall back on still goes out...
        proxy.upstream.startBackoff(CENTRAL, Duration.ofSeconds(Upstream.UNREACHABLE_BACKOFF_SECONDS));
        var gate = new CompletableFuture<Void>();
        gates.put("GET " + CENTRAL + " " + other, gate);
        var inFlight = getAsync(CENTRAL, other);
        await("the download in flight", () -> hitsOn(CENTRAL, other) == 1);

        // ...then a 429 asks for a longer quiet
        retryAfter = "60";
        assertEquals(429, get(CENTRAL, third).status());
        assertBackoffLeft(60, "extended by the 429");

        // The download's answer was on its way before that 429, so it does not end the backoff
        gate.complete(null);
        assertEquals("o1", inFlight.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS).text());
        assertTrue(proxy.artifactCache.inBackoff(CENTRAL), "an answer to a request sent before the 429 does not end it");
    }

    static void assertBackoffLeft(long seconds, String why) {
        var left = proxy.upstream.backoffLeft(CENTRAL);
        assertTrue(left.compareTo(Duration.ofSeconds(seconds)) <= 0 && left.compareTo(Duration.ofSeconds(seconds - 5)) > 0,
                why + ": " + left);
    }

    /** #2303: a 429 is counted for the host, as is the copy served unconfirmed for it, until the domain answers again. */
    @Test
    void throttleIsCountedUntilTheDomainAnswersAgain() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitFile(cached(CENTRAL, JAR), "v1");
        var before = proxy.upstream.throttles.snapshot().get(CENTRAL);
        var refusals = before == null ? 0 : before.refusals();
        var unconfirmed = before == null ? 0 : before.servedUnconfirmed();

        var jar = routes.get(CENTRAL + " " + JAR);
        routes.put(CENTRAL + " " + JAR, new Reply(429, null, null));
        assertEquals("v1", get(CENTRAL, JAR).text());
        var limited = proxy.upstream.throttles.snapshot().get(CENTRAL);
        assertEquals(refusals + 1, limited.refusals());
        assertEquals(unconfirmed + 1, limited.servedUnconfirmed());
        assertTrue(limited.refusing());

        // While the 429's backoff (#2301) lasts, the copy is served without asking: still refusing
        assertEquals("v1", get(CENTRAL, JAR).text());
        assertTrue(proxy.upstream.throttles.snapshot().get(CENTRAL).refusing());
        assertEquals(unconfirmed + 2, proxy.upstream.throttles.snapshot().get(CENTRAL).servedUnconfirmed(),
                "a copy served in the backoff is unconfirmed because of the 429 too");
        proxy.upstream.clearBackoffs();
        routes.put(CENTRAL + " " + JAR, jar);
        assertEquals("v1", get(CENTRAL, JAR).text());
        assertFalse(proxy.upstream.throttles.snapshot().get(CENTRAL).refusing(), "answering again");
        assertEquals(refusals + 1, proxy.upstream.throttles.snapshot().get(CENTRAL).refusals());
    }

    /** #2303: a redirect target's 429 is its own, and its 200 ends it; the domain that redirected never refused. */
    @Test
    void redirectTargetsThrottleIsBookedUnderItsOwnNameAndEndsOnItsAnswer() throws Exception {
        var jar = "/maven2/org/example/redirected/1.0/redirected-1.0.jar";
        var target = "/cdn/redirected-1.0.jar";
        var bytes = "r1".getBytes(StandardCharsets.UTF_8);
        routes.put(CENTRAL + " " + jar, new Reply(302, null, "https://" + GRADLE_DOWNLOADS + target));
        routes.put(GRADLE_DOWNLOADS + " " + target, new Reply(429, null, null));
        var before = proxy.upstream.throttles.snapshot().get(GRADLE_DOWNLOADS);
        var refusals = before == null ? 0 : before.refusals();

        assertEquals(429, get(CENTRAL, jar).status());
        var limited = proxy.upstream.throttles.snapshot().get(GRADLE_DOWNLOADS);
        assertEquals(refusals + 1, limited.refusals());
        assertTrue(limited.refusing());
        var central = proxy.upstream.throttles.snapshot().get(CENTRAL);
        assertTrue(central == null || !central.refusing(), "the domain that redirected answered");

        routes.put(GRADLE_DOWNLOADS + " " + target, new Reply(200, bytes, null, hex("SHA-1", bytes)));
        assertEquals("r1", get(CENTRAL, jar).text());
        assertFalse(proxy.upstream.throttles.snapshot().get(GRADLE_DOWNLOADS).refusing(), "the target answered again");
    }

    @Test
    void headerlessHeadNeverLetsTheSidecarEvictOnCentral() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        get(CENTRAL, JAR);
        awaitFile(cached(CENTRAL, JAR), "v1");

        // An edge that omits the header, beside an old artifact's wrong .sha1 file
        routes.put(CENTRAL + " " + JAR, new Reply(200, "v1".getBytes(), null));
        routes.put(CENTRAL + " " + JAR + ".sha1", new Reply(200, hex("SHA-1", "wrong".getBytes()).getBytes(), null));
        assertEquals("v1", get(CENTRAL, JAR).text());
        assertStaysPresent(cached(CENTRAL, JAR), "v1");
    }

    @Test
    void withdrawnSignatureIsDroppedNotReplacedByTheErrorPage() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        routes.put(CENTRAL + " " + JAR + ".asc", new Reply(200, "sig".getBytes(), null));
        get(CENTRAL, JAR);
        awaitFile(cached(CENTRAL, JAR), "v1");
        get(CENTRAL, JAR + ".asc");
        var storedAsc = Sidecar.ASC.storedFile(cached(CENTRAL, JAR));
        assertTrue(Files.exists(storedAsc));

        routes.remove(CENTRAL + " " + JAR + ".asc");
        assertEquals(404, get(CENTRAL, JAR + ".asc").status());
        assertTrue(Files.exists(cached(CENTRAL, JAR)), "the HEAD still confirms the artifact");
        assertFalse(Files.exists(storedAsc), "offline, nothing upstream no longer has is served");
    }

    @Test
    void largeErrorPageIsStillThatError() throws Exception {
        routes.put(CENTRAL + " " + JAR + ".asc", new Reply(404, new byte[200 * 1024], null));
        assertEquals(404, get(CENTRAL, JAR + ".asc").status());
    }

    @Test
    void malformedBenchUpstreamIsRefused() {
        assertTrue(ProxyMain.applyBenchUpstream(proxy, "", ""), "unset means no override");
        assertFalse(ProxyMain.applyBenchUpstream(proxy, "repo1.maven.org", ""));
        assertFalse(ProxyMain.applyBenchUpstream(proxy, "repo1.maven.org=127.0.0.1", ""));
        assertFalse(ProxyMain.applyBenchUpstream(proxy, "repo1.maven.org=127.0.0.1:1,oops", ""));
    }

    @Test
    void redirectTargetsKeepTheRawUri() {
        assertEquals("https://h.example/a%20b/x.sha1?q=1",
                ArtifactCacheHandler.redirectTarget("h.example", 443, "/a%20b/x", "x.sha1?q=1").toString());
        assertEquals("https://other.example/y", ArtifactCacheHandler.redirectTarget("h.example", 443, "/a", "https://other.example/y").toString());
        assertEquals("https://h.example:8443/p/z", ArtifactCacheHandler.redirectTarget("h.example", 8443, "/p/q", "z").toString());
        assertEquals("https://h.example/a", ArtifactCacheHandler.redirectTarget("h.example", 443, "/a", "http://h.example/a").toString(),
                "upstream connections are TLS, so http is followed over https");
        assertNull(ArtifactCacheHandler.redirectTarget("h.example", 443, "/a", "ftp://h.example/a"));
        assertNull(ArtifactCacheHandler.redirectTarget("h.example", 443, "/a", "ht tp://bad"));
        assertEquals("https://cdn.example/b", ArtifactCacheHandler.redirectTarget("h.example", 443, "/a|b{c}", "https://cdn.example/b").toString(),
                "an absolute Location does not depend on parsing the request URI");
    }

    @Test
    void aPlainHttpMirrorsRedirectStaysPlainOnlyOnItsOwnServer() {
        // A mirror the person wrote as http:// (#3188)
        assertEquals("http://nas:8080/s/x.sha1", ArtifactCacheHandler.redirectTarget("nas", 8080, false, "/m/x.sha1", "/s/x.sha1").toString());
        assertEquals("http://nas/s", ArtifactCacheHandler.redirectTarget("nas", 80, false, "/m", "http://nas/s").toString());
        assertEquals("http://nas:443/s", ArtifactCacheHandler.redirectTarget("nas", 443, false, "/m", "s").toString(),
                "port 443 written out, so it is not read as http's 80");
        assertEquals("https://nas:8443/s", ArtifactCacheHandler.redirectTarget("nas", 8080, false, "/m", "http://nas:8443/s").toString(),
                "another port is another server: https, as from any request");
        assertEquals("https://cdn.example/s", ArtifactCacheHandler.redirectTarget("nas", 8080, false, "/m", "http://cdn.example/s").toString());
        assertEquals("https://cdn.example/s", ArtifactCacheHandler.redirectTarget("nas", 8080, false, "/m", "https://cdn.example/s").toString());
        // From an https request nothing changes: http is still followed over https, on the same server too
        assertEquals("https://nas:8080/s", ArtifactCacheHandler.redirectTarget("nas", 8080, true, "/m", "http://nas:8080/s").toString());
    }

    @Test
    void pluginPortalHitsAreRevalidated() throws Exception {
        publishJar(PORTAL, PLUGIN_JAR, "p1");
        get(PORTAL, PLUGIN_JAR);
        awaitFile(cached(PORTAL, PLUGIN_JAR), "p1");

        hits.clear();
        assertEquals("p1", get(PORTAL, PLUGIN_JAR).text());
        assertEquals(1, hitsOn(PORTAL, PLUGIN_JAR + ".sha1"));
        assertEquals(0, hitsOn(PORTAL, PLUGIN_JAR));

        // Deleted and republished under the same number
        publishJar(PORTAL, PLUGIN_JAR, "p2");
        assertEquals("p2", get(PORTAL, PLUGIN_JAR).text());
        awaitFile(cached(PORTAL, PLUGIN_JAR), "p2");
    }

    @Test
    void pluginPortalDeletionIsSeenOnTheNextHit() throws Exception {
        publishJar(PORTAL, PLUGIN_JAR, "p1");
        get(PORTAL, PLUGIN_JAR);
        awaitFile(cached(PORTAL, PLUGIN_JAR), "p1");

        routes.clear();
        assertEquals(404, get(PORTAL, PLUGIN_JAR).status());
        assertFalse(Files.exists(cached(PORTAL, PLUGIN_JAR)));
    }

    @Test
    void pluginPortalHitIsServedWhenOffline() throws Exception {
        publishJar(PORTAL, PLUGIN_JAR, "p1");
        get(PORTAL, PLUGIN_JAR);
        awaitFile(cached(PORTAL, PLUGIN_JAR), "p1");

        offline();
        assertEquals("p1", get(PORTAL, PLUGIN_JAR).text());
    }

    @Test
    void gradleDistributionIsVerifiedThroughRedirectedChecksum() throws Exception {
        var zip = "gradle-zip".getBytes();
        routes.put(GRADLE + " " + DIST, new Reply(200, zip, null));
        var downloads = "https://" + GRADLE_DOWNLOADS + DIST + ".sha256";
        routes.put(GRADLE + " " + DIST + ".sha256", new Reply(301, null, downloads));
        routes.put(GRADLE_DOWNLOADS + " " + DIST + ".sha256", new Reply(200, hex("SHA-256", zip).getBytes(), null));

        assertEquals("gradle-zip", get(GRADLE, DIST).text());
        var cached = Environment.gradleCacheDir().resolve("gradle-9.0-bin.zip");
        awaitFile(cached, "gradle-zip");
        awaitSidecar(Sidecar.SHA256.storedFile(cached));

        hits.clear();
        assertEquals("gradle-zip", get(GRADLE, DIST).text());
        assertEquals(0, hitsOn(GRADLE, DIST));
        assertEquals(1, hitsOn(GRADLE_DOWNLOADS, DIST + ".sha256"), "the hit was confirmed first");
    }

    @Test
    void hostM2CopyIsImportedWhenItMatchesUpstream() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        var m2 = Environment.m2Repository().resolve("org/example/lib/1.0/lib-1.0.jar");
        Files.createDirectories(m2.getParent());
        Files.writeString(m2, "v1");

        var response = get(CENTRAL, JAR);
        assertEquals("v1", response.text());
        assertEquals(0, hitsOn(CENTRAL, JAR), "served from ~/.m2, not downloaded");
        assertEquals(1, headsOn(CENTRAL, JAR), "its checksum is needed before deciding");
        assertEquals(hex("SHA-1", "v1".getBytes()), response.checksumHeader());
        assertFalse(Files.isSameFile(m2, cached(CENTRAL, JAR)));
    }

    /**
     * Two misses for an artifact with a ~/.m2 copy share one probe and import (#1567). Probed apart, the
     * import settled second was superseded by the first, and its request downloaded the whole artifact.
     */
    @Test
    void overlappingMissesWithAHostM2CopyShareOneImport() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        var m2 = Environment.m2Repository().resolve("org/example/lib/1.0/lib-1.0.jar");
        Files.createDirectories(m2.getParent());
        Files.writeString(m2, "v1");

        var gate = new CompletableFuture<Void>();
        gates.put("HEAD " + CENTRAL + " " + JAR, gate);
        var first = getAsync(CENTRAL, JAR);
        await("the first probe", () -> headsOn(CENTRAL, JAR) == 1);
        var second = joinedOrAskedAgain(proxy.artifactCache.hostImports,
                () -> getAsync(CENTRAL, JAR), () -> headsOn(CENTRAL, JAR) == 2);
        gate.complete(null);

        var responses = List.of(first.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS),
                second.toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS));
        assertEquals(1, headsOn(CENTRAL, JAR), "the second miss joined the first one's probe");
        assertEquals(0, hitsOn(CENTRAL, JAR), "both served from the imported copy, not downloaded");
        for (var response : responses) {
            assertEquals("v1", response.text());
            assertEquals(hex("SHA-1", "v1".getBytes()), response.checksumHeader());
        }
    }

    @Test
    void hostM2CopyDifferingFromUpstreamIsIgnored() throws Exception {
        publishJar(CENTRAL, JAR, "v1");
        var m2 = Environment.m2Repository().resolve("org/example/lib/1.0/lib-1.0.jar");
        Files.createDirectories(m2.getParent());
        Files.writeString(m2, "locally built");

        assertEquals("v1", get(CENTRAL, JAR).text());
        assertEquals(1, hitsOn(CENTRAL, JAR));
        awaitFile(cached(CENTRAL, JAR), "v1");
    }

    @Test
    void snapshotsAndMetadataAreNeverCached() throws Exception {
        var snapshot = "/maven2/org/example/lib/1.1-SNAPSHOT/lib-1.1-SNAPSHOT.jar";
        publishJar(CENTRAL, snapshot, "s");
        get(CENTRAL, snapshot);
        var metadata = "/maven2/org/example/lib/maven-metadata.xml";
        routes.put(CENTRAL + " " + metadata, new Reply(200, "<metadata/>".getBytes(), null));
        get(CENTRAL, metadata);

        assertStaysAbsent(cached(CENTRAL, snapshot));
        assertFalse(Files.exists(cached(CENTRAL, metadata)));
    }

    @Test
    void unverifiedLegacyCachesAreDeleted() throws Exception {
        for (var legacy : Environment.unverifiedLegacyCacheDirs()) {
            await(legacy + " to be deleted on start", () -> !Files.exists(legacy));
        }
    }

    @Test
    void notModified304IsRelayedInsteadOfTurningInto502() throws Exception {
        routes.put(CENTRAL + " " + JAR, new Reply(304, new byte[0], null, null, Map.of("ETag", "\"v1\"")));

        var resp = requestAsync(CENTRAL, JAR, req -> req.putHeader("If-None-Match", "\"v1\"").send()
                .compose(r -> r.body().map(b -> new Response(r.statusCode(), b.getBytes(), null, r.headers()))))
                .toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
        assertEquals(304, resp.status());
        assertEquals("\"v1\"", resp.headers().get("ETag"));
        assertStaysAbsent(cached(CENTRAL, JAR));
    }
}
