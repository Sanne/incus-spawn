package dev.incusspawn.proxy;

import dev.incusspawn.DerEncoder;
import dev.incusspawn.tool.DownloadCache;
import dev.incusspawn.util.DeniedChainTrustManager;
import dev.incusspawn.util.MacKeychainTrust;
import dev.incusspawn.util.SystemTrust;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.WorkerExecutor;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpClosedException;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpHeaders;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.http.WebSocketClient;
import io.vertx.core.http.WebSocketClientOptions;
import io.vertx.core.net.SocketAddress;

import java.io.IOException;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.security.cert.CertificateEncodingException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiFunction;

/**
 * The proxy's side towards upstream, shared by {@link MitmProxy} and its caches: the upstream
 * clients, async DNS, the per-domain backoff, the client's silence budget, the plain
 * relay, and the helpers that copy headers, pipe a response and answer with an error.
 * <p>
 * It holds no credentials and never injects any: whatever needs them stays in {@link MitmProxy}.
 */
class Upstream {

    /** The blocking lookup behind {@link #resolveHost}: every address, in the resolver's order. */
    interface HostLookup {
        List<String> lookupHost(String host) throws Exception;
    }

    private final Vertx vertx;
    private final HostLookup hostLookup;

    /** The most lookups that run at once, of names isx's configuration or an upstream's redirect gives. */
    static final int LOOKUPS_AT_ONCE = 16;
    /**
     * The most lookups that run at once, of every instance, for names {@link #namedByClient} says a
     * client chose and DNS has not answered for yet: any of those may be made up.
     */
    static final int CLIENT_NAMED_LOOKUPS_AT_ONCE = 4;
    /**
     * Where lookups run: threads of their own, never the shared worker pool, since a resolver that
     * does not answer holds one until it gives up, and a client can ask for any number of names
     * (design/proxy.md "What may hold a shared worker"). Null only in a test without Vert.x.
     */
    private final WorkerExecutor lookupPool;
    private final WorkerExecutor clientNamedLookupPool;
    private final SingleFlight<LookupKey, List<String>> lookups = new SingleFlight<>();
    /** A lookup is shared only by callers of its own pool, so a given host never waits for a made-up name's turn. */
    private record LookupKey(String host, boolean mayBeMadeUp) {}
    /** Whether a client chose this name freely, under an intercepted domain; {@link MitmProxy} sets it. */
    java.util.function.Predicate<String> namedByClient = host -> false;
    /**
     * The names DNS has answered for, the most recently looked up {@link #maxDnsHosts} of them: real
     * hosts under an intercepted domain, such as api.github.com, whose later lookups do not wait behind
     * made-up names. Apart from {@link #dns}, which forgets a host whose refresh failed.
     */
    private final Map<String, Boolean> answered = Collections.synchronizedMap(new LinkedHashMap<>(32, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
            return size() > maxDnsHosts;
        }
    });

    /** What upstream's 429s have cost the host, per domain (#2303), for {@code /activity}. */
    final Throttles throttles = new Throttles();

    /** Where this class and the caches built on it read the time and set their timers (#3425); tests move it on. */
    volatile ProxyClock clock = ProxyClock.SYSTEM; // system clock: the production default, which a test replaces

    HttpClient upstreamClient;
    // Cache confirmations (HEADs, sidecars) get their own pool, so a cache hit never
    // queues behind large downloads on upstreamClient's
    HttpClient probeClient;
    WebSocketClient wsUpstreamClient;

    // Overridable for tests
    long dnsCacheTtlMillis = 60_000;
    // While resolving, keep is the expired entry's address, which the lookup keeps if DNS still lists it
    // and mayBeMadeUp says whether that lookup may wait behind names clients made up
    private record DnsEntry(String ip, long expiresAtNanos, Future<String> inflight, AtomicReference<String> keep,
                            boolean mayBeMadeUp) {
        static DnsEntry resolving(Future<String> f, String previous, boolean mayBeMadeUp) {
            return new DnsEntry(null, 0, f, new AtomicReference<>(previous), mayBeMadeUp);
        }
        boolean isValid(long now) { return ip != null && expiresAtNanos - now > 0; }
        boolean isResolving() { return inflight != null; }
        /** Whether a caller may wait for this lookup: one for a given host never joins a made-up name's. */
        boolean isJoinable(boolean byMadeUp) { return isResolving() && (byMadeUp || !mayBeMadeUp); }
        /** The address a lookup that replaces this entry keeps if DNS still lists it. */
        String previous() { return isResolving() ? keep.get() : ip; }
    }
    private final ConcurrentHashMap<String, DnsEntry> dns = new ConcurrentHashMap<>();

    /**
     * The most hosts {@link #dns} holds. The names come from the clients' {@code Host} headers
     * under intercepted domains, wildcards included, so an instance can ask for any number of them;
     * past this many, {@link #pruneDns} drops entries before another is added. Overridable for tests.
     */
    static final int MAX_DNS_HOSTS = 1024;
    int maxDnsHosts = MAX_DNS_HOSTS;

    /** For tests: how many hosts the DNS cache holds. */
    int dnsHosts() {
        return dns.size();
    }

    /**
     * Brings {@link #dns} down to half its bound, so a burst of new names prunes once per half
     * rather than once per name: expired answers first, then any other answer. A lookup in flight
     * stays, since callers wait on it. A dropped host is looked up again when next asked.
     */
    private void pruneDns() {
        int target = maxDnsHosts / 2;
        dns.entrySet().removeIf(e -> !e.getValue().isResolving() && !e.getValue().isValid(clock.nanoTime()));
        if (dns.size() <= target) return;
        for (var e : dns.entrySet()) {
            if (dns.size() <= target) return;
            if (!e.getValue().isResolving()) dns.remove(e.getKey(), e.getValue());
        }
    }

    private DnsEntry resolved(String ip) {
        return new DnsEntry(ip, clock.nanoTime() + TimeUnit.MILLISECONDS.toNanos(dnsCacheTtlMillis), null, null, false);
    }

    // Overridable for tests
    boolean upstreamTrustAll = false;
    // Overridable for tests: see sendProbe()
    int probeReadIdleSeconds = 15;
    // Per probeClient connection, when an exchange on it last read something (sendProbe()).
    // Stored on the Netty channel for real Vert.x connections (zero global map, zero boxing);
    // weak fallback only for non-Vert.x connections in tests.
    private static final io.netty.util.AttributeKey<java.util.concurrent.atomic.AtomicLong> PROBE_LAST_READ =
            io.netty.util.AttributeKey.valueOf(Upstream.class, "probeLastRead");
    private final Map<HttpConnection, java.util.concurrent.atomic.AtomicLong> probeLastReadFallback =
            Collections.synchronizedMap(new WeakHashMap<>());
    // How long a client fetching into the cache may go without a byte from us. Below the MITM
    // server's idle timeout, which drops the client silently, with the upstream read still
    // pending: the upstream client's read-idle timeout (300s) outlasts it. Waiting for a
    // response head and every resume get only what is left of it. In milliseconds, so a test of a
    // real connection's silence can lower it below a second (#3425).
    long clientSilenceBudgetMillis = TimeUnit.SECONDS.toMillis(MitmProxy.MITM_IDLE_TIMEOUT_SECONDS - 10);
    // How long the rest of a body the proxy answered without reading may pause, and take in all,
    // before its connection closes without it (LingeringClose). Package-private for tests.
    volatile long lingerMillis = 5000;
    volatile long lingerCapMillis = 30_000;
    /** When such a rest was last read, by {@link #clock}; only tests read it. */
    final java.util.concurrent.atomic.AtomicLong lingerReadAt = new java.util.concurrent.atomic.AtomicLong(clock.nanoTime());
    // For the benchmark (bench/run.sh's stubbed loads, via ISX_BENCH_UPSTREAM) and tests:
    // send a host's upstream connections to a local stub. The HTTP clients keep the real
    // host in the Host header and SNI; a WebSocket dial puts the override's address in SNI
    // and keeps the real host in Host (MitmProxy.handleWebSocketUpgrade). Set before start().
    private final Map<String, SocketAddress> upstreamOverrides = new ConcurrentHashMap<>();
    private volatile String extraUpstreamTrustPem;

    void overrideUpstream(String host, String ip, int port) {
        upstreamOverrides.put(host, SocketAddress.inetSocketAddress(port, ip));
    }

    SocketAddress upstreamOverride(String host) {
        return upstreamOverrides.get(host);
    }

    /** For tests: drop an override, so the host is dialled as it resolves again. */
    void clearUpstreamOverride(String host) {
        upstreamOverrides.remove(host);
    }

    /** Trust a stub's certificate for upstream connections, alongside the system CAs. Set before start(). */
    void trustUpstreamCertificate(String pemPath) {
        extraUpstreamTrustPem = pemPath;
    }

    void overrideDns(String host, String ip) {
        dns.put(host, resolved(ip));
    }

    /**
     * The domains that keep a backoff, started by a refused connect or a 429, during which cached
     * copies are served without asking: the npm registry, and every cached repository whose
     * copies may be served unconfirmed (not a private one, whose 429 is one account's, nor one
     * that serves only confirmed copies). Set by {@link ArtifactCacheHandler#useRepositories}.
     */
    volatile Set<String> backoffDomains = ArtifactCacheHandler.backoffDomains(CachedRepository.BUILT_IN);

    /**
     * The domains of every cached repository, private ones and those that serve only confirmed
     * copies included, and the npm registry: where a relayed 404 with a {@code Retry-After} is the
     * throttle {@link #status} reads (#2422), backoff or not. Set by {@link ArtifactCacheHandler#useRepositories}.
     */
    volatile Set<String> cacheDomains = ArtifactCacheHandler.cacheDomains(CachedRepository.BUILT_IN);

    void clearBackoffs() {
        backoffs.clear();
    }

    Upstream(Vertx vertx, HostLookup hostLookup) {
        this.vertx = vertx;
        this.hostLookup = hostLookup;
        this.lookupPool = vertx == null ? null : vertx.createSharedWorkerExecutor("isx-lookup", LOOKUPS_AT_ONCE);
        this.clientNamedLookupPool = vertx == null ? null
                : vertx.createSharedWorkerExecutor("isx-lookup-client-named", CLIENT_NAMED_LOOKUPS_AT_ONCE);
    }

    /** Whether a client chose {@code host} and DNS has not answered for it yet. */
    private boolean mayBeMadeUp(String host) {
        return namedByClient.test(host) && answered.get(host) == null;
    }

    /** How many times a relay stopped reading its source because the other side read too slowly; only tests read it. */
    final java.util.concurrent.atomic.AtomicLong sourceHolds = new java.util.concurrent.atomic.AtomicLong();

    /** How many responses are held back now for a client that reads too slowly, one it left while held included; only tests read it. */
    final java.util.concurrent.atomic.AtomicLong responsesHeld = new java.util.concurrent.atomic.AtomicLong();

    /** Closes {@code clientReq}'s connection once the rest of its body is read and dropped ({@link LingeringClose}). */
    void lingeringClose(HttpServerRequest clientReq, boolean bodyComing, Runnable close) {
        LingeringClose.after(vertx, clock, clientReq, bodyComing, close, lingerMillis, lingerCapMillis, lingerReadAt);
    }

    /** Creates the upstream clients; {@link MitmProxy#start} calls it before it listens. */
    void createClients() {
        // Upstream HTTPS client with connection pooling.
        // GraalVM native images don't embed the build-time trust store reliably
        // when built via container, so point Vert.x at the system PEM CA bundle.
        var clientOptions = new HttpClientOptions()
                .setSsl(true)
                .setVerifyHost(!upstreamTrustAll)
                .setTrustAll(upstreamTrustAll)
                // JSSE leaves SNI out for a name of one label, such as a mirror at https://nas:8443/
                // (#2681); a frontend that routes by it would not find the mirror
                .setForceSni(true)
                .setKeepAliveTimeout(30)
                .setConnectTimeout(connectTimeoutMillis)
                // Outlasts the MITM server's idle timeout: a stalled relay or wait for the cache is
                // ended by clientSilenceBudgetMillis instead (RelayWatchdog, CachingDownload). Not
                // lowered for everything: an upload gets no bytes back for as long as it sends.
                .setReadIdleTimeout(300);
        var upstreamTrust = upstreamTrust();
        if (upstreamTrust != null) clientOptions.setTrustOptions(upstreamTrust);
        // One pool per resolved address and host, and a streamed model call holds its connection for as
        // long as it streams: design/proxy.md "How many connections one host may have" says why this many
        upstreamClient = vertx.httpClientBuilder()
                .with(clientOptions)
                .with(new PoolOptions().setHttp1MaxSize(http1PoolSize))
                .withConnectHandler(this::countOpen)
                .build();

        // Every cache hit waits on one of these: h2 (via ALPN) shares a connection.
        // No read-idle timeout: Netty's ticks from the connection's last read, so it would
        // cut a pooled connection just after a request went out on it; sendProbe() times
        // the dead-connection check from the request instead.
        // A few h2 connections per host (PoolOptions.setHttp2MaxSize), so a burst to a host
        // that falls back to HTTP/1.1, or does not answer at all, is not handled one connect at a time.
        var probeOptions = new HttpClientOptions()
                .setSsl(true)
                .setVerifyHost(!upstreamTrustAll)
                .setTrustAll(upstreamTrustAll)
                .setForceSni(true)
                .setProtocolVersion(HttpVersion.HTTP_2)
                .setUseAlpn(true)
                .setHttp2KeepAliveTimeout(PROBE_KEEP_ALIVE_SECONDS)
                .setKeepAliveTimeout(PROBE_KEEP_ALIVE_SECONDS)
                .setConnectTimeout(10_000);
        if (upstreamTrust != null) probeOptions.setTrustOptions(upstreamTrust);
        probeClient = vertx.createHttpClient(probeOptions,
                new PoolOptions().setHttp2MaxSize(4).setHttp1MaxSize(32));

        // Separate client for WebSocket: no read-idle timeout (WebSocket
        // connections are long-lived and may be idle between prompts) and
        // no connection pooling (each WebSocket is its own connection).
        // A WebSocketClient: HttpClient.webSocket() is deprecated in Vert.x 4.5 and gone in 5.
        var wsClientOptions = new WebSocketClientOptions()
                // Vert.x's own limit is lower, and a dial past it waits, its client already accepted,
                // until another session to the host ends
                .setMaxConnections(http1PoolSize)
                .setSsl(true)
                .setVerifyHost(!upstreamTrustAll)
                .setTrustAll(upstreamTrustAll)
                .setConnectTimeout(30_000)
                .setReadIdleTimeout(0)
                .setMaxFrameSize(1024 * 1024)
                .setMaxMessageSize(16 * 1024 * 1024);
        if (upstreamTrust != null) wsClientOptions.setTrustOptions(upstreamTrust);
        wsUpstreamClient = vertx.createWebSocketClient(wsClientOptions);
    }

    /** One client's close, left out when it is absent or Vert.x can no longer schedule it. */
    private static void closeOne(Map<String, Future<Void>> into, String what, java.util.function.Supplier<Future<Void>> close) {
        if (close == null) return;
        try {
            into.put(what, close.get());
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // Its event loop is gone, so nothing is left open
        }
    }

    /** Starts closing the upstream clients, as {@link MitmProxy#stop} does, and gives each close by name. */
    Map<String, Future<Void>> closeClients() {
        var closing = new LinkedHashMap<String, Future<Void>>();
        // Each on its own: one that can no longer be scheduled (Vert.x already closed) leaves the rest to close
        closeOne(closing, "Upstream client", upstreamClient == null ? null : upstreamClient::close);
        closeOne(closing, "Upstream probe client", probeClient == null ? null : probeClient::close);
        closeOne(closing, "Upstream WebSocket client", wsUpstreamClient == null ? null : wsUpstreamClient::close);
        return closing;
    }

    /**
     * The name a request is booked under in {@link #throttles}: its host, with the port when it is
     * not its scheme's own, so two servers on one host, such as two mirrors, are tallied apart (#2681, #3188).
     */
    static String tallied(HttpClientRequest req) {
        var asked = req.authority();
        // The scheme from the request, fixed when it was made, as a resume reads it
        return dev.incusspawn.util.Authority.of(asked.host(), asked.port(), req.absoluteURI().startsWith("https://"));
    }

    /**
     * Sends a request made on {@link #probeClient} and hands its response to {@code exchange}, which
     * calls the {@code Runnable} it is given on every read of the response's body.
     * <p>
     * Closes the connection once nothing has been read on it for {@link #probeReadIdleSeconds},
     * counted from the request (#1007): shorter than the exchange's own timeout, this evicts a
     * silently dead connection, and fails what waits on it as broken rather than timed out, before
     * any exchange times out on it. A timed-out exchange would reset only its own stream.
     */
    <T> Future<T> sendProbe(HttpClientRequest req,
                            BiFunction<HttpClientResponse, Runnable, Future<T>> exchange) {
        var connection = req.connection();
        long sent = clock.nanoTime();
        var lastRead = probeLastReadOf(connection, sent);
        Runnable read = () -> lastRead.set(clock.nanoTime());
        long idleNanos = TimeUnit.SECONDS.toNanos(probeReadIdleSeconds);
        // Over when the response has ended, not when the exchange has: it may go on to follow a redirect.
        // Cancels its active timer immediately so completed probes do not stay pinned in HashedWheelTimer.
        var idleTimer = new ProbeIdleTimer(vertx, clock, connection, lastRead, sent, idleNanos);
        var result = req.send().compose(resp -> {
            throttles.answered(tallied(req), status(resp));
            read.run();
            resp.end().onComplete(r -> idleTimer.cancel());
            return exchange.apply(resp, read);
        });
        result.onComplete(r -> idleTimer.cancel());
        idleTimer.schedule(idleNanos);
        return result;
    }

    private java.util.concurrent.atomic.AtomicLong probeLastReadOf(HttpConnection connection, long initialNanos) {
        if (connection instanceof io.vertx.core.http.impl.HttpClientConnection conn) {
            var attr = conn.channelHandlerContext().channel().attr(PROBE_LAST_READ);
            var existing = attr.get();
            if (existing != null) return existing;
            var created = new java.util.concurrent.atomic.AtomicLong(initialNanos);
            var prev = attr.setIfAbsent(created);
            return prev != null ? prev : created;
        }
        synchronized (probeLastReadFallback) {
            return probeLastReadFallback.computeIfAbsent(connection,
                    k -> new java.util.concurrent.atomic.AtomicLong(initialNanos));
        }
    }

    private static final class ProbeIdleTimer {
        private static final long UNSCHEDULED = -1L;

        private final Vertx vertx;
        private final ProxyClock clock;
        private final HttpConnection connection;
        private final java.util.concurrent.atomic.AtomicLong lastRead;
        private final long sent;
        private final long idleNanos;
        // Guarded by this: UNSCHEDULED or the active Vert.x timer id (>= 0; Vert.x ids start at 0)
        private long timerId = UNSCHEDULED;
        private boolean cancelled;

        ProbeIdleTimer(Vertx vertx, ProxyClock clock, HttpConnection connection, java.util.concurrent.atomic.AtomicLong lastRead,
                       long sent, long idleNanos) {
            this.vertx = vertx;
            this.clock = clock;
            this.connection = connection;
            this.lastRead = lastRead;
            this.sent = sent;
            this.idleNanos = idleNanos;
        }

        synchronized void schedule(long delayNanos) {
            if (cancelled) return;
            timerId = clock.setTimer(vertx, Math.max(1, TimeUnit.NANOSECONDS.toMillis(delayNanos)), this::onTick);
        }

        void cancel() {
            long id;
            synchronized (this) {
                if (cancelled) return;
                cancelled = true;
                id = timerId;
                timerId = UNSCHEDULED;
            }
            if (id >= 0) clock.cancelTimer(vertx, id);
        }

        private void onTick(long firedId) {
            synchronized (this) {
                if (cancelled || timerId != firedId) return;
                timerId = UNSCHEDULED;
            }
            long last = lastRead.get();
            long ref = last - sent < 0 ? sent : last;
            long idle = clock.nanoTime() - ref;
            if (idle >= idleNanos) connection.close();
            else schedule(idleNanos - idle);
        }
    }

    Future<HttpClientRequest> requestWithAsyncDns(RequestOptions options) {
        return requestWithAsyncDns(upstreamClient, options);
    }

    Future<HttpClientRequest> requestWithAsyncDns(HttpClient client, RequestOptions options) {
        return requestWithAsyncDns(client, options, mayBeMadeUp(options.getHost()));
    }

    /**
     * {@link #requestWithAsyncDns(HttpClient, RequestOptions)} to a host that an upstream's redirect or
     * isx's configuration names: its lookup does not wait behind names clients made up, even when it is
     * under an intercepted domain, as quay.io's redirects to cdn01.quay.io are, or a client
     * has asked for the same host and still waits.
     */
    Future<HttpClientRequest> requestToGivenHost(HttpClient client, RequestOptions options) {
        return requestWithAsyncDns(client, options, false);
    }

    private Future<HttpClientRequest> requestWithAsyncDns(HttpClient client, RequestOptions options, boolean mayBeMadeUp) {
        var host = options.getHost();
        // Cut to fit what a waiting client has left, a connect timeout says nothing about the domain
        var cutShort = options.getConnectTimeout() > 0 && options.getConnectTimeout() < connectTimeoutMillis;
        var override = upstreamOverrides.get(host);
        // Judged once, as the request fails: a connection closing between two readings would keep the
        // address yet start the backoff
        var busy = new java.util.concurrent.atomic.AtomicReference<Boolean>();
        java.util.function.Predicate<Throwable> waitedForAFullPool = e -> {
            if (busy.get() == null) busy.set(waitedForAFullPool(client, options, e));
            return busy.get();
        };
        Future<HttpClientRequest> connected;
        if (override != null) {
            // Host header and SNI still name the real host; only the connection moves
            options.setServer(override);
            warnIfWaitingForAFullPool(client, options);
            // The same full-pool judgement the resolve path makes; overrides exist only for ISX_BENCH_UPSTREAM and tests
            connected = client.request(options).onFailure(waitedForAFullPool::test);
        } else {
            connected = resolveHost(host, mayBeMadeUp).compose(ip -> {
                options.setServer(SocketAddress.inetSocketAddress(options.getPort(), ip));
                warnIfWaitingForAFullPool(client, options);
                return client.request(options).onFailure(e -> {
                    if (!waitedForAFullPool.test(e) && !(cutShort && isTimeout(e))) forgetAddress(host, ip);
                });
            });
        }
        // A backoff is a cached repository's, on 443: another port of its host is another server,
        // such as a mirror, whose refusals say nothing about it (#2681)
        if (options.getPort() != 443 || !backoffDomains.contains(host)) return connected;
        var sent = clock.nanoTime();
        // Every request to a caching domain that keeps one, whatever its purpose, keeps its backoff current: a
        // failed connect or a 429 starts it, and only another answer or its end ends it, since a request on a
        // pooled connection is handed out without any network I/O.
        return connected.andThen(ar -> {
            if (ar.succeeded()) {
                ar.result().response().onSuccess(resp -> {
                    if (status(resp) == 429) throttled(host, resp, sent);
                    else endBackoff(host, sent);
                });
            } else if (waitedForAFullPool.test(ar.cause()) || cutShort && isTimeout(ar.cause())) {
                return;
            } else if (startBackoff(host, Duration.ofSeconds(UNREACHABLE_BACKOFF_SECONDS))) {
                ProxyLog.warn("Cannot reach " + host + " (" + ar.cause().getMessage() + "); "
                        + servingUnconfirmed(host, UNREACHABLE_BACKOFF_SECONDS));
            }
        });
    }

    /**
     * A 429 from a domain that keeps a backoff: as long as its {@code Retry-After} says, within
     * {@link DownloadCache#retryAfter}'s bound, else {@link #UNREACHABLE_BACKOFF_SECONDS}. A
     * {@code Retry-After} of 0 starts none, and is an answer like any other. Repeated 429s each
     * start it again, at the same length, so a lasting rate limit costs one refused request per
     * backoff.
     */
    private void throttled(String host, HttpClientResponse resp, long sent) {
        var retryAfter = resp.getHeader("Retry-After");
        var given = DownloadCache.retryAfter(retryAfter);
        var length = given != null ? given : Duration.ofSeconds(UNREACHABLE_BACKOFF_SECONDS);
        if (length.isZero()) {
            endBackoff(host, sent);
        } else if (startBackoff(host, length)) {
            ProxyLog.warn(host + " answered " + resp.statusCode() + (given != null ? " (Retry-After " + retryAfter.trim() + ")" : "")
                    + "; " + servingUnconfirmed(host, length.toSeconds()));
        }
    }

    private static String servingUnconfirmed(String host, long seconds) {
        return "serving cached copies unconfirmed for " + seconds + "s";
    }

    /**
     * Start the domain's backoff, or extend it to last at least {@code length} from now: a shorter
     * one never cuts a longer one short. A running one counts as begun now, so only an answer to a
     * request sent after the latest failure or 429 ends it. Whether none was on before, which is
     * when it is logged.
     */
    boolean startBackoff(String host, Duration length) {
        var now = clock.nanoTime();
        var until = now + length.toNanos();
        var started = new boolean[1];
        backoffs.compute(host, (h, previous) -> {
            started[0] = previous == null || previous.until() - now <= 0;
            // Begun now either way: an answer to a request sent before this failure or 429
            // says no more about the domain now than one sent before the first did
            return new Backoff(now, started[0] || previous.until() - until < 0 ? until : previous.until());
        });
        return started[0];
    }

    /**
     * An answer to a request sent at {@code sent} ends the domain's backoff, unless the backoff
     * began after it was sent: an answer to a request already in flight then says nothing about now.
     */
    private void endBackoff(String host, long sent) {
        backoffs.computeIfPresent(host, (h, backoff) -> backoff.since() - sent > 0 ? backoff : null);
    }

    /** Whether the domain's backoff is on: a request with a cached copy is then served it without asking. */
    boolean inBackoff(String domain) {
        var backoff = backoffs.get(domain);
        if (backoff == null) return false;
        if (backoff.until() - clock.nanoTime() > 0) return true;
        backoffs.remove(domain, backoff);
        return false;
    }

    /** For tests: how long the domain's backoff has left, zero when it is off. */
    Duration backoffLeft(String domain) {
        var backoff = backoffs.get(domain);
        return backoff == null ? Duration.ZERO : Duration.ofNanos(Math.max(0, backoff.until() - clock.nanoTime()));
    }

    private static boolean isTimeout(Throwable e) {
        return e instanceof java.util.concurrent.TimeoutException || e instanceof io.netty.channel.ConnectTimeoutException;
    }

    /**
     * The connections {@link #upstreamClient} holds open, per address and host: its pool's own key.
     * An entry goes when its last connection closes, so this holds only what is open.
     */
    private final Map<String, java.util.concurrent.atomic.AtomicInteger> openConnections = new ConcurrentHashMap<>();
    /** How often at most the proxy logs that every connection of a pool was in use. */
    static final long POOL_WARNING_INTERVAL_NANOS = TimeUnit.MINUTES.toNanos(1);
    // When the last pool-wait warning was logged (clock.nanoTime), so a burst logs once per interval
    private final java.util.concurrent.atomic.AtomicLong lastPoolWarning = new java.util.concurrent.atomic.AtomicLong(clock.nanoTime() - POOL_WARNING_INTERVAL_NANOS);

    private static String poolKey(String address, int port, String host) {
        return address + ":" + port + "/" + host;
    }

    private static String addressOf(SocketAddress address) {
        return address.hostAddress() != null ? address.hostAddress() : address.host();
    }

    private void countOpen(HttpConnection connection) {
        if (!(connection instanceof io.vertx.core.http.impl.HttpClientConnection conn) || conn.authority() == null) return;
        var remote = connection.remoteAddress();
        // A connection already closed has no address, and no close is left to take it off again
        if (remote == null) return;
        var key = poolKey(addressOf(remote), remote.port(), conn.authority().host());
        // Counted inside the map's lock: a close on another event loop may remove the entry at any moment
        openConnections.compute(key, (k, open) -> {
            if (open == null) open = new java.util.concurrent.atomic.AtomicInteger();
            open.incrementAndGet();
            return open;
        });
        connection.closeHandler(v -> openConnections.computeIfPresent(key, (k, open) -> open.decrementAndGet() > 0 ? open : null));
    }

    /** For tests: the connections {@link #upstreamClient} holds open to {@code host} at {@code address}. */
    int openConnections(String address, int port, String host) {
        var open = openConnections.get(poolKey(address, port, host));
        return open == null ? 0 : open.get();
    }

    /**
     * Whether {@code failure} is Vert.x giving up on a free connection while every one of the pool's
     * to that address was open: the host answered each of them, so it is busy, not out of reach.
     * Vert.x times the wait for a pooled connection with the request's connect timeout, and fails it
     * with the same {@code TimeoutException} as a connect that hangs during its TLS handshake.
     */
    private boolean waitedForAFullPool(HttpClient client, RequestOptions options, Throwable failure) {
        if (!(failure instanceof java.util.concurrent.TimeoutException) || !poolFull(client, options)) return false;
        warnPoolFull("All " + http1PoolSize + " connections to " + options.getHost()
                + " are in use; a request waited " + options.getConnectTimeout() + " ms for one and failed");
        return true;
    }

    /**
     * Logs when a request with no connect timeout, such as a model call, finds every connection of its
     * pool open (some may be idle, kept alive): Vert.x never times out its wait, so the relay's 502 would otherwise have no cause in the log.
     */
    private void warnIfWaitingForAFullPool(HttpClient client, RequestOptions options) {
        if (options.getConnectTimeout() > 0 || !poolFull(client, options)) return;
        warnPoolFull("All " + http1PoolSize + " connections to " + options.getHost()
                + " are open; a request with no connect timeout waits for one unless one is idle");
    }

    private boolean poolFull(HttpClient client, RequestOptions options) {
        return client == upstreamClient && options.getServer() instanceof SocketAddress address
                && openConnections(addressOf(address), address.port(), options.getHost()) >= http1PoolSize;
    }

    /** Logs {@code message}, at most once per {@link #POOL_WARNING_INTERVAL_NANOS} with any other pool warning. */
    private void warnPoolFull(String message) {
        long now = clock.nanoTime();
        long last = lastPoolWarning.get();
        if (now - last >= POOL_WARNING_INTERVAL_NANOS && lastPoolWarning.compareAndSet(last, now)) ProxyLog.warn(message);
    }

    /**
     * Every address of {@code host}, asked of the JVM's resolver, which blocks (Quarkus
     * use-async-dns=false), off the event loop and off the shared workers. Callers for one host share
     * one lookup. The JVM keeps an answer for a while, so an {@code InetAddress} lookup of the same
     * name made right after this one ends does not wait.
     */
    Future<List<String>> lookUp(String host) {
        return lookUp(host, mayBeMadeUp(host));
    }

    private Future<List<String>> lookUp(String host, boolean mayBeMadeUp) {
        return lookups.join(new LookupKey(host, mayBeMadeUp), () -> {
            var asked = clock.nanoTime();
            return (mayBeMadeUp ? clientNamedLookupPool : lookupPool).executeBlocking(() -> {
                // A burst of names that hang must not keep the names asked after it waiting for each of them
                if (mayBeMadeUp && clock.nanoTime() - asked > TimeUnit.MILLISECONDS.toNanos(connectTimeoutMillis)) {
                    throw new IOException("Too many name lookups are waiting; " + host + " was not looked up");
                }
                var all = hostLookup.lookupHost(host);
                if (all.isEmpty()) throw new UnknownHostException(host);
                answered.put(host, true);
                return all;
            }, false);
        });
    }

    // compute() only claims the host with an inflight entry, so concurrent callers share one
    // lookup. The lookup itself starts after compute() returns: one that finishes before its
    // callback is attached runs that callback synchronously, and the callback's write to
    // this map from inside compute() throws "Recursive update".
    // A refresh keeps the expired entry's address while the answer still lists it: upstream
    // connections are pooled per address, and CDNs reorder their answers on every lookup (#862).
    Future<String> resolveHost(String host) {
        return resolveHost(host, mayBeMadeUp(host));
    }

    private Future<String> resolveHost(String host, boolean mayBeMadeUp) {
        var cached = dns.get(host);
        if (cached != null) {
            if (cached.isValid(clock.nanoTime())) return Future.succeededFuture(cached.ip());
            if (cached.isJoinable(mayBeMadeUp)) return cached.inflight();
        }
        if (cached == null && dns.size() >= maxDnsHosts) pruneDns();
        var claimed = new AtomicReference<Promise<String>>();
        var entry = dns.compute(host, (h, existing) -> {
            if (existing != null && (existing.isValid(clock.nanoTime()) || existing.isJoinable(mayBeMadeUp)))
                return existing;
            var promise = Promise.<String>promise();
            claimed.set(promise);
            return DnsEntry.resolving(promise.future(), existing == null ? null : existing.previous(), mayBeMadeUp);
        });
        var promise = claimed.get();
        if (promise != null) {
            lookUp(host, mayBeMadeUp).onComplete(ar -> {
                // Update the cache before waking waiters, so none of them re-resolves.
                // Only replace our own inflight entry: one written meanwhile (overrideDns, a given host's lookup)
                // is newer than this lookup and must not be overwritten or dropped.
                if (ar.failed()) {
                    dns.remove(host, entry);
                    promise.fail(ar.cause());
                    return;
                }
                // Chosen under the map's lock for the host, so a forgetAddress racing this
                // either clears keep before it is read or drops the entry written here
                var chosen = new AtomicReference<String>();
                dns.compute(host, (h, current) -> {
                    var kept = entry.keep().get();
                    chosen.set(kept != null && ar.result().contains(kept) ? kept : ar.result().get(0));
                    return current == entry ? resolved(chosen.get()) : current;
                });
                promise.complete(chosen.get());
            });
        }
        return entry.isValid(clock.nanoTime())
                ? Future.succeededFuture(entry.ip())
                : entry.inflight();
    }

    // resolveHost keeps an address while DNS lists it, so one that failed to connect is dropped:
    // the next request resolves again instead of staying on a dead address. A refresh still in
    // flight is told not to keep it.
    void forgetAddress(String host, String ip) {
        dns.computeIfPresent(host, (h, cached) -> {
            if (ip.equals(cached.ip())) return null;
            if (cached.isResolving()) cached.keep().compareAndSet(ip, null);
            return cached;
        });
    }

    /** What is left of the client's silence budget, counted from {@code since}. */
    long silenceLeftMillis(long since) {
        return clientSilenceBudgetMillis
                - TimeUnit.NANOSECONDS.toMillis(clock.nanoTime() - since);
    }

    /** The client's silence budget as a log line says it: whole seconds, or milliseconds a test set. */
    String clientSilenceBudgetText() {
        return clientSilenceBudgetMillis % 1000 == 0 ? clientSilenceBudgetMillis / 1000 + "s" : clientSilenceBudgetMillis + "ms";
    }

    /** {@link #silenceLeftMillis} as a timeout, which must be positive. */
    long timeoutLeftMillis(long since) {
        return Math.max(1, silenceLeftMillis(since));
    }

    static final int UPSTREAM_CONNECT_TIMEOUT_MILLIS = 30_000;

    // Overridable for tests, before createClients(): the upstream client's connect timeout, the
    // longest a caller passes, so a shorter one was cut to fit a client's budget
    int connectTimeoutMillis = UPSTREAM_CONNECT_TIMEOUT_MILLIS;

    /**
     * The most HTTP/1.1 connections {@link #upstreamClient} opens to one host at one address.
     * Overridable for tests, before createClients().
     */
    static final int UPSTREAM_HTTP1_POOL_SIZE = 128;
    int http1PoolSize = UPSTREAM_HTTP1_POOL_SIZE;

    static final long UNREACHABLE_BACKOFF_SECONDS = 30;

    // How long probeClient keeps an idle connection; design/proxy.md says why not longer
    private static final int PROBE_KEEP_ALIVE_SECONDS = 60;

    // Per caching domain, its backoff (clock.nanoTime): a failed connect or a 429
    // starts it (requestWithAsyncDns keeps this). While it lasts, a request with a cached copy to fall
    // back on uses it at once instead of each waiting out a connect timeout or being refused again.
    final Map<String, Backoff> backoffs = new ConcurrentHashMap<>();

    /** A domain's backoff: when it began and until when it lasts, both {@code clock.nanoTime()}. */
    record Backoff(long since, long until) {}

    // --- Generic relay (non-cacheable) ---

    /**
     * Relay a non-cacheable request transparently to upstream, counting the client's silence from
     * {@code since}, when the client last heard from us: a request relayed after lookups of its own
     * has waited through them too (#1059).
     */
    void relayRequest(HttpServerRequest clientReq, String domain, long since) {
        relayRequest(clientReq, domain, plainHooks(clientReq, domain, null), since);
    }

    /**
     * Relay a request to upstream with an optional response callback.
     * When {@code responseCallback} is non-null it fires after the upstream
     * response headers arrive but before the body is piped to the client.
     * A body is paused here and streamed upstream once the connection is ready ({@link #pipeRequest}),
     * so an upload is never held whole in memory (#1175); a request with one is relayed before
     * anything waits, and the caching handlers, which wait, only ever get requests without one.
     */
    void relayRequest(HttpServerRequest clientReq, String domain, long since,
                               java.util.function.Consumer<HttpClientResponse> responseCallback) {
        relayRequest(clientReq, domain, plainHooks(clientReq, domain, responseCallback), since);
    }

    /** A plain relay's: the client's head as it is, and no taps. */
    private RelayHooks plainHooks(HttpServerRequest clientReq, String domain,
                                  java.util.function.Consumer<HttpClientResponse> responseCallback) {
        return new RelayHooks(upReq -> {
            copyRequestHeaders(clientReq, upReq, domain);
            return Future.succeededFuture(true);
        }, responseCallback, null, null);
    }

    /**
     * What a relay leaves to its caller. {@code prepare} sets the upstream request's head, before any
     * of it leaves, and completes false when it has answered the client itself. The taps see each
     * chunk of the request and of the response as it passes; any of the last three may be null.
     */
    record RelayHooks(java.util.function.Function<HttpClientRequest, Future<Boolean>> prepare,
                      java.util.function.Consumer<HttpClientResponse> responseCallback,
                      java.util.function.Consumer<Buffer> requestTap,
                      java.util.function.Consumer<Buffer> responseTap) {}

    /** As above, with the head and the taps left to {@code hooks}: the credential-injecting relay (#1315). */
    void relayRequest(HttpServerRequest clientReq, String domain, RelayHooks hooks, long since) {
        relayRequest(clientReq, domain, clientReq.uri(), hooks, since);
    }

    /** As above, to {@code domain} at {@code uri}, which may be other than the client named. */
    void relayRequest(HttpServerRequest clientReq, String domain, String uri, RelayHooks hooks, long since) {
        var streaming = hasBody(clientReq);
        // At once, before anything waits: Vert.x queues a paused body, but drops one that arrives
        // with nothing reading it, and then refuses to read the request at all (#1164)
        if (streaming) clientReq.pause();
        var options = new RequestOptions()
                .setMethod(clientReq.method())
                .setHost(domain)
                .setPort(443)
                .setURI(uri);
        var watchdog = new RelayWatchdog(clientReq, domain, streaming, since, null, null);
        // Lookups before the relay spent the budget (check() has sent the 502), or the client left
        if (watchdog.gone()) return;
        relay(clientReq, domain, options, streaming, watchdog, hooks, mayResend(clientReq, streaming));
    }

    /** One attempt at the relay; {@code resend} lets {@link #send} make one more on a new request. */
    private void relay(HttpServerRequest clientReq, String domain, RequestOptions options, boolean streaming,
                       RelayWatchdog watchdog, RelayHooks hooks, boolean resend) {
        requestWithAsyncDns(options).onSuccess(upReq -> {
            // A client that left while its body was paused has no handler yet to say so
            if (!watchdog.adopt(upReq)) return;
            Future<Boolean> head;
            try {
                head = hooks.prepare().apply(upReq);
            } catch (RuntimeException e) {
                // A header Vert.x refuses (a credential with a line break): fail now, not at the budget
                head = Future.failedFuture(e);
            }
            head.onComplete(prepared -> {
                if (prepared.succeeded() && prepared.result() && !watchdog.gone()) {
                    send(clientReq, domain, options, upReq, streaming, watchdog, hooks, resend);
                    return;
                }
                // Nothing of the request has left: let the connection go back to the pool
                upReq.reset();
                if (prepared.failed() && !watchdog.gone()) {
                    ProxyLog.trace("Relay error (" + domain + "): " + prepared.cause().getMessage());
                    sendError(clientReq.response(), 502, "Proxy error");
                }
            });
        }).onFailure(err -> {
            if (watchdog.cut) return;
            ProxyLog.trace("Relay connect error (" + domain + "): " + err.getMessage());
            sendError(clientReq.response(), 502, "Upstream connection failed");
        });
    }

    /** Sends the request whose head {@code hooks} has set, and relays its answer. */
    private void send(HttpServerRequest clientReq, String domain, RequestOptions options, HttpClientRequest upReq,
                      boolean streaming, RelayWatchdog watchdog, RelayHooks hooks, boolean resend) {
        upReq.response().onSuccess(upResp -> {
            if (watchdog.cut) return;
            throttles.answered(domain, relayedStatus(domain, upResp));
            if (hooks.responseCallback() != null) {
                hooks.responseCallback().accept(upResp);
            }
            var clientResp = clientReq.response();
            copyRelayedHead(domain, upResp, clientResp);
            // Upstream answered before the upload ended: the rest of it is dropped (RelayWatchdog)
            if (watchdog.uploadUnread()) clientResp.putHeader("Connection", "close");
            pipeResponse(upResp, clientResp, watchdog, hooks.responseTap());
        }).onFailure(err -> {
            // A client that left mid-upload resets the request itself
            if (watchdog.gone()) return;
            if (resend && closedUnanswered(err)) {
                // A pooled connection upstream closed as the request went out on it (#1914)
                ProxyLog.trace("Relay upstream closed (" + domain + "), sending again: " + err.getMessage());
                relay(clientReq, domain, options, streaming, watchdog, hooks, false);
                return;
            }
            ProxyLog.trace("Relay upstream error (" + domain + "): " + err.getMessage());
            sendError(clientReq.response(), 502, "Upstream error");
        });
        if (streaming) pipeRequest(clientReq, upReq, watchdog, hooks.requestTap());
        else upReq.end();
    }

    /**
     * A safe request without a body may be sent again when its connection closes before any answer
     * (RFC 9110 9.2.2): an upstream may close an idle keep-alive connection just as the relay sends
     * on it, and then the request failed through no fault of its own (#1914). Sent again once, as
     * curl and browsers do. Never one with a body: the body has gone and is not held to send again.
     */
    static boolean mayResend(HttpServerRequest clientReq, boolean streaming) {
        var method = clientReq.method();
        return !streaming && (method == HttpMethod.GET || method == HttpMethod.HEAD || method == HttpMethod.OPTIONS);
    }

    /**
     * The connection failed under the request: closed, or reset or broken by an I/O error. Only ever
     * asked of the response's failure, which comes before any of the answer did. The one rule for
     * the relay and the cache-miss fetch (#1923), so the two resend the same failures.
     */
    static boolean closedUnanswered(Throwable err) {
        return err instanceof HttpClosedException || err instanceof java.io.IOException;
    }

    /**
     * Streams the client's paused request body to upstream as it arrives, pausing the client while
     * upstream's write queue is full. While the client sends, the relay is never cut; while upstream
     * holds the body back, that is upstream's time. A client that leaves mid-upload resets the
     * request, which gives its connection back to the pool instead of holding it for good.
     */
    private static void pipeRequest(HttpServerRequest clientReq, HttpClientRequest upReq, RelayWatchdog watchdog,
                                    java.util.function.Consumer<Buffer> tap) {
        if (clientReq.getHeader("Content-Length") == null) upReq.setChunked(true);
        io.vertx.core.Handler<Buffer> pump = chunk -> {
            if (tap != null) tap.accept(chunk);
            upReq.write(chunk);
            watchdog.touch();
            if (upReq.writeQueueFull()) {
                clientReq.pause();
                watchdog.uploading(false);
                upReq.drainHandler(v -> {
                    upReq.drainHandler(null);
                    watchdog.uploading(true);
                    clientReq.resume();
                });
            }
        };
        if (expectsContinue(clientReq)) {
            // The client sends no body until it is told to: send upstream the head now, and relay its
            // 100. Waiting for that is upstream's time; the client's starts with its first byte
            upReq.continueHandler(v -> {
                watchdog.bodyAsked = true;
                clientReq.response().writeContinue();
            });
            upReq.writeHead();
            clientReq.handler(first -> {
                // Sent without a 100 too, once the client's own wait for one is over
                watchdog.bodyAsked = true;
                watchdog.uploading(true);
                clientReq.handler(pump);
                pump.handle(first);
            });
        } else {
            watchdog.uploading(true);
            clientReq.handler(pump);
        }
        clientReq.endHandler(v -> {
            upReq.end();
            watchdog.uploading(false);
        });
        clientReq.exceptionHandler(err -> upReq.reset());
        clientReq.resume();
    }

    /** The client sends no body until it is told to. */
    static boolean expectsContinue(HttpServerRequest clientReq) {
        return "100-continue".equalsIgnoreCase(clientReq.getHeader("Expect"));
    }

    /**
     * Ends a relay whose client has gone {@link #clientSilenceBudgetMillis} without a byte either
     * way, with a line and a 502, or a reset once the head was sent (#929). Just short of the MITM
     * server's idle timeout, which would drop the client silently with the upstream read still
     * pending (the upstream client's read-idle timeout outlasts it), so it cuts nothing that
     * would have lived: an upload counts as the client's bytes while it streams. Not while
     * upstream is paused because the client holds the response back. An early answer streams while
     * the upload still does, so each direction keeps its own wait: neither ends the other's.
     * <p>
     * A response that ends, an error included, before the upload it answers was read closes the
     * client's connection once the rest has been read and dropped, or has stopped coming
     * ({@link LingeringClose}, #1623): closed with some of it unread, the connection is reset, and a
     * client still sending loses the answer. The wait is capped, since the rest could be gigabytes
     * (#1175), and the connection is not kept: its next request would wait behind the upload.
     */
    final class RelayWatchdog {
        private final HttpServerRequest clientReq;
        private final String domain;
        private final boolean streaming;
        private HttpClientRequest upReq;
        // The response in hand, once there is one
        ResponseHold upResp;
        boolean cut;
        // The request body streams; not while the DNS lookup and connect wait, nor while a paused
        // body does, nor while upstream holds it back: that is upstream's time
        private boolean uploading;
        // The client holds the response back
        private boolean holdingResponse;
        // The client sends the body: it did not wait for a 100 Continue, has had it, or sent anyway
        boolean bodyAsked;
        private boolean over;
        private long clientActive;
        // Vert.x numbers timers from 0: cancelling 0 before one is set would cancel another's
        private long timer = -1;

        /**
         * Counting the client's silence from {@code since}: its request, or the last byte it got.
         * {@code upResp} is the response already in hand, if any, for the budget may be spent by now.
         * {@code onEnd}, if any, runs too when the client's response ends or closes: this takes the
         * response's end and close handlers, and a handler set later replaces the earlier.
         */
        RelayWatchdog(HttpServerRequest clientReq, String domain, boolean streaming, long since,
                      ResponseHold upResp, io.vertx.core.Handler<Void> onEnd) {
            this.clientReq = clientReq;
            this.domain = domain;
            this.streaming = streaming;
            bodyAsked = !expectsContinue(clientReq);
            this.clientActive = since;
            this.upResp = upResp;
            if (upResp != null) upReq = upResp.response().request();
            var clientResp = clientReq.response();
            io.vertx.core.Handler<Void> ended = v -> {
                stop();
                if (onEnd != null) onEnd.handle(null);
            };
            clientResp.endHandler(v -> {
                ended.handle(null);
                if (uploadUnread()) {
                    // An upstream that answered early may read no more: a half-sent request would
                    // hold its pooled connection until the read-idle timeout
                    if (upReq != null) upReq.reset();
                    // A client cut for its silence sends nothing more
                    lingeringClose(clientReq, bodyAsked && !cut, clientReq.connection()::close);
                }
            });
            clientResp.closeHandler(v -> {
                ended.handle(null);
                // The client left before its answer ended: upstream would go on generating it, and
                // a model call billing for it, until it ends or the read-idle timeout fires (#1448)
                if (!clientResp.ended()) letUpstreamGo();
            });
            // It may have left during the lookups before the relay, with no handler yet to tell
            if (clientResp.closed()) stop();
            check();
        }

        /**
         * Takes the request this relay sends upstream; resets it and answers false when the client
         * has gone already. Its errors are left to the response it fails, which logs and answers:
         * without a handler, Vert.x would log them again, unprefixed, and a reset from
         * {@link #letUpstreamGo} may come at any time, while the head is prepared too.
         */
        boolean adopt(HttpClientRequest upReq) {
            upReq.exceptionHandler(ignored -> {});
            if (gone()) {
                upReq.reset();
                return false;
            }
            this.upReq = upReq;
            return true;
        }

        /** Cut, or the client has left: nothing is to be sent to it any more. */
        boolean gone() {
            return cut || clientReq.response().closed();
        }

        /** The request has a body that has not all been read. */
        boolean uploadUnread() {
            return streaming && !clientReq.isEnded();
        }

        void touch() {
            clientActive = clock.nanoTime();
        }

        void uploading(boolean uploading) {
            this.uploading = uploading;
            touch();
        }

        void holdingResponse(boolean holding) {
            holdingResponse = holding;
            touch();
        }

        private void stop() {
            over = true;
            clock.cancelTimer(vertx, timer);
        }

        private void check() {
            if (over) return;
            // Not a stall: either the client is uploading, or a sink (client or cache disk) holds upstream back
            if (uploading || holdingResponse || (upResp != null && upResp.isHeld())) touch();
            var left = silenceLeftMillis(clientActive);
            if (left > 0) {
                timer = clock.setTimer(vertx, left, id -> check());
                return;
            }
            stop();
            cut = true;
            var clientResp = clientReq.response();
            ProxyLog.warn("Relay cut (" + domain + clientReq.path() + "): "
                    // A head in hand is an answer, though Vert.x only writes it with the first chunk
                    + (clientResp.headWritten() || upResp != null ? "no data from upstream" : "no answer from upstream")
                    + " for the client in " + clientSilenceBudgetText());
            sendError(clientResp, 502, "Upstream timed out");
            letUpstreamGo();
        }

        /** Ends the upstream request, and hears no more of its answer: nothing is to be relayed. */
        private void letUpstreamGo() {
            if (upResp != null) upResp.letGo();
            // A plain reset: an ended request refuses a new exception handler. One still sending has
            // adopt()'s; one ended, as a response in hand's is, fails only its silenced response
            if (upReq != null) upReq.reset();
        }
    }

    // --- SSL trust ---

    /**
     * The system CA bundle, plus a benchmark stub's certificate when one is configured. On macOS
     * the Keychain's admin-trusted certificates join the bundle's, less what the Keychain denied
     * ({@link SystemTrust#upstreamAnchors}, #1467), and a chain holding a denied certificate is
     * refused ({@link #refusingDenied}); they are read once, so a Keychain change takes a proxy
     * restart, as a bundle change does.
     */
    private io.vertx.core.net.TrustOptions upstreamTrust() {
        var keychain = SystemTrust.keychain();
        return refusingDenied(vertx, upstreamTrust(SystemTrust.findBundle(), keychain, extraUpstreamTrustPem), keychain);
    }

    /**
     * {@code anchors} as they are when the Keychain denies nothing; otherwise a trust manager over
     * them that also refuses a chain holding a denied certificate, an intermediate or a leaf, which
     * removing it from the anchors cannot (#1552).
     */
    static io.vertx.core.net.TrustOptions refusingDenied(Vertx vertx, io.vertx.core.net.PemTrustOptions anchors,
                                                         MacKeychainTrust.Trust keychain) {
        if (anchors == null || keychain.denied().isEmpty()) return anchors;
        try {
            var managers = DeniedChainTrustManager.wrap(anchors.getTrustManagerFactory(vertx).getTrustManagers(), keychain);
            // The PKIX factory makes exactly one
            return io.vertx.core.net.TrustOptions.wrap(managers[0]);
        } catch (Exception e) {
            throw new IllegalStateException("No upstream trust: " + e.getMessage(), e);
        }
    }

    /** With nothing from the Keychain, the bundle as a file, as always; otherwise its certificates with the Keychain's. */
    static io.vertx.core.net.PemTrustOptions upstreamTrust(Path systemCaBundle, MacKeychainTrust.Trust keychain,
                                                          String extraUpstreamTrustPem) {
        var trust = new io.vertx.core.net.PemTrustOptions();
        if (keychain.isEmpty()) {
            if (systemCaBundle != null) trust.addCertPath(systemCaBundle.toString());
        } else {
            try {
                for (var cert : SystemTrust.upstreamAnchors(systemCaBundle, keychain)) trust.addCertValue(pem(cert));
            } catch (java.security.GeneralSecurityException e) {
                throw new IllegalStateException("No upstream trust: " + e.getMessage(), e);
            }
        }
        if (extraUpstreamTrustPem != null) trust.addCertPath(extraUpstreamTrustPem);
        return trust.getCertPaths().isEmpty() && trust.getCertValues().isEmpty() ? null : trust;
    }

    private static Buffer pem(X509Certificate cert) {
        try {
            return Buffer.buffer(DerEncoder.toPem("CERTIFICATE", cert.getEncoded()));
        } catch (CertificateEncodingException e) {
            throw new IllegalStateException(e);
        }
    }

    // --- Vert.x helpers ---

    /** Hop-by-hop request headers (RFC 9110 7.6.1), and Proxy-Authorization, which is for us (11.7.2). */
    private static final CharSequence[] HOP_BY_HOP = {
            HttpHeaders.CONNECTION,
            HttpHeaders.KEEP_ALIVE,
            HttpHeaders.createOptimized("Proxy-Connection"),
            HttpHeaders.PROXY_AUTHORIZATION,
            HttpHeaders.createOptimized("TE"),
            HttpHeaders.TRANSFER_ENCODING,
            HttpHeaders.UPGRADE,
    };

    void copyRequestHeaders(HttpServerRequest clientReq, HttpClientRequest upReq,
                                    String domain) {
        var headers = upReq.headers();
        var clientHeaders = clientReq.headers();
        headers.setAll(clientHeaders);
        // What Connection names is hop-by-hop for this message alone
        if (clientHeaders.contains(HttpHeaders.CONNECTION)) {
            for (var value : clientHeaders.getAll(HttpHeaders.CONNECTION)) {
                if ("keep-alive".equalsIgnoreCase(value) || "close".equalsIgnoreCase(value)) continue;
                int start = 0;
                int len = value.length();
                while (start <= len) {
                    int comma = value.indexOf(',', start);
                    int end = comma < 0 ? len : comma;
                    var name = value.substring(start, end).strip();
                    if (!name.isEmpty()
                            && !"Content-Length".equalsIgnoreCase(name)
                            && !"Expect".equalsIgnoreCase(name)) {
                        headers.remove(name);
                    }
                    if (comma < 0) break;
                    start = comma + 1;
                }
            }
        }
        for (var hop : HOP_BY_HOP) headers.remove(hop);
        headers.set(HttpHeaders.HOST, domain);
    }

    /** Relays a request whose body has already been read, as it came. */
    void relayBuffered(HttpServerRequest clientReq, String domain, Buffer body) {
        var watchdog = watch(clientReq, domain, null);
        if (watchdog.gone()) return;
        var options = new RequestOptions().setMethod(clientReq.method()).setHost(domain).setPort(443)
                .setURI(clientReq.uri());
        requestWithAsyncDns(options).onSuccess(upReq -> {
            if (!watchdog.adopt(upReq)) return;
            try {
                copyBufferedRequestHeaders(clientReq, upReq, domain);
                upReq.putHeader("Content-Length", String.valueOf(body.length()));
            } catch (RuntimeException e) {
                upReq.reset();
                if (!watchdog.gone()) {
                    ProxyLog.warn("Upstream relay header error (" + domain + "): " + e.getMessage());
                    sendError(clientReq.response(), 502, "Proxy error");
                }
                return;
            }
            upReq.send(body).onSuccess(upResp -> {
                if (watchdog.cut) return;
                throttles.answered(domain, relayedStatus(domain, upResp));
                copyRelayedHead(domain, upResp, clientReq.response());
                pipeResponse(upResp, clientReq.response(), watchdog);
            }).onFailure(e -> {
                if (watchdog.gone()) return;
                ProxyLog.warn("Upstream send error (" + domain + "): " + e.getMessage());
                sendError(clientReq.response(), 502, "Upstream error");
            });
        }).onFailure(e -> {
            if (watchdog.cut) return;
            ProxyLog.warn("Upstream connect error (" + domain + "): " + e.getMessage());
            sendError(clientReq.response(), 502, "Upstream connection failed");
        });
    }

    /** Reads an upstream response body up to {@code maxBytes}, failing and resetting past that. */
    static Future<Buffer> readBoundedBody(HttpClientResponse resp, int maxBytes) {
        var promise = Promise.<Buffer>promise();
        var body = Buffer.buffer();
        resp.handler(chunk -> {
            if (body.length() + chunk.length() > maxBytes) {
                resp.handler(null);
                promise.tryFail(new java.io.IOException("Upstream response exceeded " + maxBytes + " bytes"));
                resp.request().reset();
                return;
            }
            body.appendBuffer(chunk);
        });
        resp.endHandler(v -> promise.tryComplete(body));
        resp.exceptionHandler(promise::tryFail);
        return promise.future();
    }

    /**
     * {@link #copyRequestHeaders}, for a request whose body was read here and goes upstream at
     * once: its {@code Expect} was answered here, and upstream must not wait to send a 100.
     */
    void copyBufferedRequestHeaders(HttpServerRequest clientReq, HttpClientRequest upReq, String domain) {
        copyRequestHeaders(clientReq, upReq, domain);
        upReq.headers().remove(HttpHeaders.EXPECT);
    }

    /**
     * Upstream's status as a cache reads it: a 404 that says when to ask again is a rate limit, which
     * Maven Central's edge sends a throttled host in place of a 429 (#2422), so it reads as 429. A 404
     * for a missing artifact carries no {@code Retry-After}, and keeps its meaning.
     */
    static int status(HttpClientResponse resp) {
        var status = resp.statusCode();
        // A wait of none, or one that cannot be read, asks for nothing: a missing artifact, as a plain 404
        return status == 404 && ArtifactCacheHandler.retryAfterMillis(resp.getHeader("Retry-After")) > 0 ? 429 : status;
    }

    /**
     * Upstream's status on a relayed request: as a cache reads it ({@link #status}) on a cache's domain,
     * whose metadata and SNAPSHOT requests are relayed, not cached; as it came on any other domain.
     * A private repository's domain is one too: it keeps no backoff, but Maven still records its 404.
     */
    int relayedStatus(String domain, HttpClientResponse resp) {
        return cacheDomains.contains(domain) ? status(resp) : resp.statusCode();
    }

    /**
     * {@link #copyResponseHead}, with a throttle a cache's domain sent as a 404 relayed as the 429 it
     * is (#2422): Maven records a 404 for metadata as missing, until its update policy asks again.
     */
    private void copyRelayedHead(String domain, HttpClientResponse upResp, HttpServerResponse clientResp) {
        copyResponseHead(upResp, clientResp);
        if (relayedStatus(domain, upResp) != upResp.statusCode()) asThrottle(clientResp);
    }

    private static void asThrottle(HttpServerResponse clientResp) {
        clientResp.setStatusCode(429).setStatusMessage("Too Many Requests");
    }

    /** Upstream's status and headers, for a response relayed as it is. */
    void copyResponseHead(HttpClientResponse upResp, HttpServerResponse clientResp) {
        clientResp.setStatusCode(upResp.statusCode());
        clientResp.setStatusMessage(upResp.statusMessage());
        var out = clientResp.headers();
        out.setAll(upResp.headers());
        out.remove(HttpHeaders.CONNECTION);
        out.remove(HttpHeaders.TRANSFER_ENCODING);
    }

    /**
     * The headers that tell a client when to try again ({@code Retry-After}, {@code RateLimit*},
     * {@code X-RateLimit-*}), copied out of {@code headers}, for an answer the proxy writes itself
     * with upstream's status: a client that does not see them retries too early or gives up (#2309).
     * An immutable copy, so one answer can be shared by every request that joined it.
     */
    static List<Map.Entry<String, String>> retryHeaders(io.vertx.core.MultiMap headers) {
        var kept = new java.util.ArrayList<Map.Entry<String, String>>();
        for (var header : headers) {
            var name = header.getKey();
            if (name.equalsIgnoreCase("Retry-After") || startsWithIgnoreCase(name, "RateLimit")
                    || startsWithIgnoreCase(name, "X-RateLimit")) {
                kept.add(Map.entry(name, header.getValue()));
            }
        }
        return List.copyOf(kept);
    }

    private static boolean startsWithIgnoreCase(String name, String prefix) {
        return name.regionMatches(true, 0, prefix, 0, prefix.length());
    }

    static boolean hasBody(HttpServerRequest clientReq) {
        var cl = clientReq.getHeader(HttpHeaders.CONTENT_LENGTH);
        if (cl != null && !"0".equals(cl)) return true;
        var te = clientReq.getHeader(HttpHeaders.TRANSFER_ENCODING);
        return te != null && containsIgnoreCase(te, "chunked");
    }

    private static boolean containsIgnoreCase(String haystack, String needle) {
        int nLen = needle.length();
        int max = haystack.length() - nLen;
        for (int i = 0; i <= max; i++) {
            if (haystack.regionMatches(true, i, needle, 0, nLen)) return true;
        }
        return false;
    }

    /** Relays upstream's response, head and body, as {@link #relayBody} does the body. */
    void relayResponse(HttpServerRequest clientReq, String domain, HttpClientResponse upResp, long since) {
        copyResponseHead(upResp, clientReq.response());
        // A rate limit, never "not found": Maven would remember that the artifact does not exist
        if (status(upResp) != upResp.statusCode()) asThrottle(clientReq.response());
        relayBody(clientReq, domain, new ResponseHold(upResp), since);
    }

    /**
     * Relays upstream's response as it is, head and body, showing each chunk of the body to
     * {@code tap} as it passes and running {@code onEnd} once the client's response ends or closes,
     * or at once when the client has already gone (#2518).
     */
    void relayResponse(HttpServerRequest clientReq, String domain, ResponseHold upResp, long since,
                       java.util.function.Consumer<Buffer> tap, io.vertx.core.Handler<Void> onEnd) {
        copyResponseHead(upResp.response(), clientReq.response());
        var watchdog = new RelayWatchdog(clientReq, domain, false, since, upResp, onEnd);
        if (watchdog.gone()) {
            upResp.reset();
            onEnd.handle(null);
            return;
        }
        pipeResponse(upResp, clientReq.response(), watchdog, tap);
        upResp.release();
    }

    /**
     * Pipes a response's body under the head already set on {@code clientReq}'s response, with a
     * {@link RelayWatchdog} counting from {@code since}, when the client last heard from us (#1192).
     */
    void relayBody(HttpServerRequest clientReq, String domain, ResponseHold upResp, long since) {
        var watchdog = new RelayWatchdog(clientReq, domain, false, since, upResp, null);
        // The budget was spent before the response came (check() has let it go and sent the 502), or
        // the client left. Without a handler, the reset's error would be logged by Vert.x, unprefixed
        if (watchdog.gone()) {
            upResp.reset();
            return;
        }
        pipeResponse(upResp, clientReq.response(), watchdog, null);
        // A response held back, as CachingDownload's is
        upResp.release();
    }

    /**
     * A {@link RelayWatchdog} for a relay its caller sends itself, once the client's body is all in:
     * counting from now, through the wait for upstream's answer and its body (#1059).
     */
    RelayWatchdog watch(HttpServerRequest clientReq, String domain, io.vertx.core.Handler<Void> onEnd) {
        return new RelayWatchdog(clientReq, domain, false, clock.nanoTime(), null, onEnd);
    }

    void pipeResponse(HttpClientResponse upResp, HttpServerResponse clientResp, RelayWatchdog watchdog) {
        pipeResponse(upResp, clientResp, watchdog, null);
    }

    /** As above, showing each chunk to {@code tap} too, when there is one. */
    void pipeResponse(HttpClientResponse upResp, HttpServerResponse clientResp, RelayWatchdog watchdog,
                              java.util.function.Consumer<Buffer> tap) {
        pipeResponse(new ResponseHold(upResp), clientResp, watchdog, tap);
    }

    /** Held back while the client's write queue is full, never paused in Vert.x ({@link ResponseHold}). */
    private void pipeResponse(ResponseHold upResp, HttpServerResponse clientResp, RelayWatchdog watchdog,
                              java.util.function.Consumer<Buffer> tap) {
        if (watchdog != null) watchdog.upResp = upResp;
        int status = clientResp.getStatusCode();
        if (upResp.response().getHeader("Content-Length") == null
                && status != 204 && status != 304 && (status < 100 || status >= 200)) {
            clientResp.setChunked(true);
        }
        var clientHold = upResp.newLease();
        upResp.handler(chunk -> {
            if (tap != null) tap.accept(chunk);
            clientResp.write(chunk);
            if (watchdog != null) watchdog.touch();
            if (clientResp.writeQueueFull()) {
                clientHold.hold();
                sourceHolds.incrementAndGet();
                responsesHeld.incrementAndGet();
                if (watchdog != null) watchdog.holdingResponse(true);
                clientResp.drainHandler(v -> {
                    if (watchdog != null) watchdog.holdingResponse(false);
                    // A queue that fills and drains within one write calls this with nothing held
                    if (clientHold.isHeld()) responsesHeld.decrementAndGet();
                    clientHold.release();
                });
            }
        });
        upResp.endHandler(v -> clientResp.end());
        upResp.exceptionHandler(err -> {
            ProxyLog.warn("Relay stream error: " + err.getMessage());
            sendError(clientResp, 502, "Upstream stream error");
        });
    }

    void sendError(HttpServerResponse resp, int statusCode, String message) {
        try {
            if (!resp.ended() && !resp.closed()) {
                if (resp.headWritten()) {
                    resp.reset();
                } else {
                    // Whatever was set for the answer that failed (copied from upstream, or an
                    // artifact's type and checksum) would describe the error as that answer
                    resp.headers().clear();
                    resp.setStatusCode(statusCode).end(message);
                }
            }
        } catch (Exception e) {
            ProxyLog.warn("Failed to send error response: " + e.getMessage());
        }
    }
}
