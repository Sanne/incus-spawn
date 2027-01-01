package dev.incusspawn.proxy;

import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.BuildInfo;
import dev.incusspawn.Environment;
import dev.incusspawn.Platform;
import dev.incusspawn.util.Subprocess;


import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.http.ServerWebSocket;
import io.vertx.core.http.ServerWebSocketHandshake;
import io.vertx.core.http.UpgradeRejectedException;
import io.vertx.core.http.WebSocket;
import io.vertx.core.http.WebSocketConnectOptions;

import java.net.InetAddress;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * TLS-terminating MITM proxy for transparent credential injection.
 * <p>
 * Containers resolve intercepted domains (api.anthropic.com, github.com, etc.)
 * to the Incus bridge gateway IP via bridge-level dnsmasq. This proxy listens on port 443
 * on the gateway IP, terminates TLS using per-domain certificates signed by a
 * custom CA, injects authentication headers, and forwards to the real upstream.
 * <p>
 * Credentials never enter containers in any form. Tools (curl, git, gh, claude)
 * work completely unmodified inside containers.
 * <p>
 * Internally uses Vert.x for non-blocking I/O, connection pooling, and
 * zero-copy file serving.
 */
public class MitmProxy {

    private static final Set<String> ANTHROPIC_DOMAINS = ProxyConfig.ANTHROPIC_DOMAINS;

    private final String bindAddress;
    private final int requestedMitmPort;
    private final int requestedHealthPort;

    // The Vertex SDK's @date model suffix in a URL, which the global endpoint rejects
    private static final java.util.regex.Pattern VERTEX_DATE_SUFFIX = java.util.regex.Pattern.compile("@\\d{8}(?=:)");

    // Dropped top-level fields already logged, so each is logged once; bounded, since an instance names them
    private static final int MAX_LOGGED_DROPPED_FIELDS = 256;
    private final Set<String> loggedStrippedFields = ConcurrentHashMap.newKeySet();

    // What Vertex model calls' bodies may hold, in heap and on disk (#1315). Package-private for tests.
    SpoolBudget spoolBudget = new SpoolBudget(SpoolBudget.DEFAULT_LIMIT);
    SpoolStore spoolStore;

    // Cached GCP access token for Vertex AI (tokens last ~60 min, refresh at ~50 min).
    // Single-flight: concurrent callers share one in-flight gcloud invocation via the
    // resolving entry, mirroring the DnsEntry pattern used by resolveHost().
    private static final long VERTEX_TOKEN_TTL_MS = 50 * 60 * 1000L;
    record VertexTokenEntry(String token, long expiresAt, Future<String> inflight) {
        static VertexTokenEntry resolving(Future<String> f) { return new VertexTokenEntry(null, 0, f); }
        static VertexTokenEntry resolved(String token) {
            return new VertexTokenEntry(token, System.currentTimeMillis() + VERTEX_TOKEN_TTL_MS, null);
        }
        boolean isValid() { return token != null && System.currentTimeMillis() < expiresAt; }
        boolean isResolving() { return inflight != null; }
    }
    final AtomicReference<VertexTokenEntry> vertexToken = new AtomicReference<>();

    private final Vertx vertx;
    // Volatile: replaced on each bind attempt while stop() may read them from a shutdown hook.
    private volatile HttpServer mitmServer;
    private volatile HttpServer healthHttpServer;
    /** The certificates the MITM server serves; guarded by {@code this}, as reload() is. */
    private InterceptedCertOptions mitmCertOptions;
    // Set once each listen has succeeded: Vert.x's actualPort() reports a fixed port before the
    // bind and after a failed one, so it cannot say whether a server is listening.
    private volatile int boundMitmPort;
    private volatile int boundHealthPort;
    /** The upstream side: clients, DNS, backoff, relay, and the helpers the caches share. */
    final Upstream upstream;
    /** Registry, npm and Maven/Gradle caching; built from {@link #upstream}, never given credentials. */
    final ArtifactCacheHandler artifactCache;
    // The confirm-every-serve cache of config.yaml's confirmed-cache: domains (#2518)
    final ConfirmedCacheHandler confirmedCache;
    /** Created once, so a {@link #stop()} that comes before {@link #start} is not lost (#966). */
    private final CountDownLatch stopLatch = new CountDownLatch(1);
    // stopLatch drops only once stop() has closed everything, too late for a start() still
    // binding to see it. So stop() sets stopping first, and start() gets ready only while it is
    // unset, both under lifecycleLock: a start that a stop overlaps never runs onReady (#1219).
    private final Object lifecycleLock = new Object();
    private volatile boolean stopping;

    private ApiTrafficLog debugLog;
    // CA fingerprint computed at startup for the health endpoint
    private String caFingerprint = "";
    private volatile boolean dnsConfigured;
    private final Object authLock = new Object();
    volatile String authError;
    // Remediation hint for the current authError, so the health endpoint knows
    // whether the failure is one it can re-check on its own (gcloud) or one that
    // needs the user to paste a fresh token (OAuth, ProxyHealthCheck.OAUTH_AUTH_HINT).
    private String authErrorHint;
    private long authNotificationSentMs;
    private long authRevalidatedMs;
    private boolean authRevalidateInFlight;

    private final String healthBindAddress;

    private record ToolProxyRouting(
            Map<String, List<ResolvedToolProxy>> exactDomain,
            List<Map.Entry<String, List<ResolvedToolProxy>>> wildcardSuffixes,
            Set<String> allInterceptedDomains,
            List<String> suffixes
    ) {}
    /** What {@code config.yaml} and the tool definitions looked like when the running config was read. */
    private volatile ConfigFingerprint configFingerprint;
    private java.util.function.Consumer<java.util.Set<String>> bridgeDnsWriter;

    /**
     * Source address → instance → pinned accounts. Null until {@link #setIncusClient} runs,
     * in which case every caller gets the configured defaults -- which is exactly the
     * behaviour before per-instance selection existed.
     */
    private volatile InstanceRegistry instanceRegistry;

    /**
     * Each instance's model calls and all its traffic, for {@code /activity} (#898, #935).
     * Replaced only by a test, before any request, to give it a clock of its own.
     */
    ApiActivity apiActivity = describingActivity();

    /** ChatGPT sessions held on the host for Codex in instances (#1332). */
    final ChatGptRoute chatGpt;
    /** Google sign-ins held on the host for Antigravity CLI in instances (#2443). */
    final GoogleAuthRoute googleAuth;

    /** {@code isx mcp} for coordinator instances, at {@link ProxyConfig#MCP_DOMAIN} (#915). */
    private volatile McpBridge mcpBridge;
    /** The workshop server for {@code isx workshop} instances, at {@link ProxyConfig#MCP_DOMAIN}'s {@code /workshop} (#3337). */
    private volatile McpBridge workshopBridge;
    /** The names of {@code host-routes:}, forwarded to controllers on this host (#936). */
    private final HostRouteRelay hostRouteRelay;
    /** {@code exposed-host-ports:}, relayed raw to this host's loopback (#2117). */
    private final HostPortRelay hostPortRelay;
    /** The ports {@code exposed-host-ports:} lists as of the last config read; none by default. */
    private volatile List<Integer> exposedHostPorts = List.of();
    /** {@code rex:} of the config last read, for the Rex bridge (#3393). */
    private volatile dev.incusspawn.config.RexConfig rexConfig = dev.incusspawn.config.RexConfig.DEFAULT;
    /**
     * Each running {@code rex} instance's Rex at the host's Tailscale address (#3393); null until
     * {@link #setIncusClient}. Only its lifecycle is reached from here: nothing that routes a
     * request holds it ({@code RexBridgeExecGateTest}).
     */
    private volatile RexTailscaleBridge rexBridge;
    /** What serves one instance's MCP session; tests replace the {@code isx} it runs. */
    private java.util.function.Function<String, List<String>> mcpCommand = McpBridge::isxMcp;

    /** Tests only: serve MCP sessions with {@code command} instead of {@code isx mcp}. */
    void useMcpCommand(java.util.function.Function<String, List<String>> command) {
        this.mcpCommand = command;
    }

    /** What serves one workshop instance's session; tests replace the {@code isx} it runs. */
    private java.util.function.Function<String, List<String>> workshopCommand = McpBridge::isxWorkshop;

    /** Tests only: serve workshop sessions with {@code command} instead of {@code isx mcp --workshop}. */
    void useWorkshopCommand(java.util.function.Function<String, List<String>> command) {
        this.workshopCommand = command;
    }

    /** Tests only: handed each MCP session once its process has started. */
    private java.util.function.Consumer<McpBridge.Session> mcpSessionStarted = session -> {};

    /** Tests only: see each MCP session's process, which may end before it can say it started. */
    void observeMcpSessions(java.util.function.Consumer<McpBridge.Session> observer) {
        this.mcpSessionStarted = observer;
        var bridge = mcpBridge;
        if (bridge != null) bridge.sessionStarted = observer;
        var workshop = workshopBridge;
        if (workshop != null) workshop.sessionStarted = observer;
    }

    /** Tests only: run the workshop bridge's keepalive tick now, on the event loop. */
    Future<Void> sweepWorkshopSessions() {
        var bridge = workshopBridge;
        var done = io.vertx.core.Promise.<Void>promise();
        vertx.runOnContext(v -> {
            if (bridge != null) bridge.sweep();
            done.complete();
        });
        return done.future();
    }

    /**
     * What an {@link InheritedProof.Swap} is built from besides the config: the parent's seed and
     * the namespaces to swap. Both belong in the key: a request given another namespace's swap
     * leaves with its own instance's proof, which the parent's proxy does not accept.
     */
    private record SwapKey(String secret, List<String> namespaces) {}

    /** The most swaps {@code ConfigState.inheritedSwaps} holds; past it they are built per request. */
    private static final int MAX_CACHED_SWAPS = 256;

    /**
     * Everything derived from one read of the config: the default account's credentials and
     * routing, and what a pinned instance's request needs. Published whole, in one write, and
     * replaced -- never mutated -- by a reload, so a request never mixes two configs. The caches live inside it: a request that read the old state and finishes
     * after a reload writes into the old state's caches, which nothing reads any more, so a
     * rotated token or a changed default is never put back (#837).
     *
     * <p>Built eagerly, off the event loop, from the config ProxyMain or reload() already
     * read, never from a later read: discovering tool setups scans the filesystem, and a
     * later read of config.yaml would escape the fingerprint taken ahead of that one. (Tool
     * YAMLs under configured search paths are not fingerprinted yet -- see #890.)
     *
     * @param routing                credentials from the default account, but the intercepted
     *                               domain set from every configured account. The two differ on
     *                               purpose: which domains are intercepted drives certificate
     *                               minting and bridge DNS, which cannot vary per caller, so a
     *                               tool whose credential exists only under a named account must
     *                               still have its domains intercepted -- otherwise a pinned
     *                               instance's request is relayed with nothing injected. A pinned
     *                               caller gets its own routing from {@link #contextFor}
     * @param configTree             {@code config} serialized, once per config read: every
     *                               selection resolves against it
     * @param credentialsBySelection keyed by the selection itself, so two instances pinned the
     *                               same way share one entry, and holding a selection's refusal
     *                               as well as its credentials, so a dangling pin is not
     *                               resolved again on every request it sends
     * @param signInBySelection      per selection, the sign-in accounts it resolves to
     *                               ({@code AccountSelection.signInAccountsForSelection}), so a
     *                               proven request does not walk the config tree; read only
     *                               while {@code signInAccounts}
     * @param mismatchesByInstance   per instance, the credentials it cannot be served because
     *                               its build does not match the account it would get (a Claude
     *                               auth mode) -- see {@code AccountSelection.servingMismatches}.
     *                               Keyed by the registry record, so a re-pinned or rebuilt
     *                               instance is looked up afresh
     * @param inheritedSwaps         the swaps built for inheriting requests (#1110), only those of
     *                               the parent's newest seed once one is built for it
     * @param hostRoutes             {@code host-routes:} as served (#936), by name, each with the
     *                               secret its controller checks; their names
     *                               are in the routing's intercepted domains, for certificates
     *                               and bridge DNS, and nowhere in its credential lookups
     * @param placeholders           each namespace's placeholders, one per prefix: the proofs
     *                               an instance inheriting it has swapped (#1110)
     * @param nested                 whether this machine was an isx instance when the domains
     *                               were decided: inside one, they include every domain whose
     *                               credential can be inherited ({@link #refreshNesting})
     * @param signInAccounts         whether some account holds its credential outside
     *                               config.yaml, by its namespace's shape (a Google or ChatGPT
     *                               sign-in today), so a proven
     *                               request is checked against the instance's account
     */
    private record ConfigState(
            dev.incusspawn.config.SpawnConfig config,
            io.hyperfoil.tools.jjq.value.JqValue configTree,
            Map<String, dev.incusspawn.tool.ToolSetup> toolSetups,
            ProxyCredentials credentials,
            ToolProxyRouting routing,
            Map<String, dev.incusspawn.tool.ToolSetup> setupsByNamespace,
            dev.incusspawn.config.AccountSelection.DomainNamespaces namespacesByDomain,
            Map<Map<String, String>, AccountBundle> credentialsBySelection,
            Map<Map<String, String>, Map<String, String>> signInBySelection,
            Map<InstanceRegistry.InstanceAccounts, Map<String, String>> mismatchesByInstance,
            Map<SwapKey, InheritedProof.Swap> inheritedSwaps,
            Map<String, HostRouteRelay.Served> hostRoutes,
            Map<String, List<ProofToken.Placeholder>> placeholders,
            ProofCarriers proofCarriers, boolean nested, boolean signInAccounts) {

        /** @param alsoIntercepted domains a built-in handler serves without a tool proxy, such as ChatGPT's */
        ConfigState(dev.incusspawn.config.SpawnConfig config,
                    io.hyperfoil.tools.jjq.value.JqValue configTree,
                    Map<String, dev.incusspawn.tool.ToolSetup> toolSetups,
                    ProxyCredentials credentials,
                    List<ResolvedToolProxy> proxiesAcrossAccounts,
                    Map<String, HostRouteRelay.Served> hostRoutes,
                    boolean nested,
                    Set<String> alsoIntercepted) {
            this(config, configTree, toolSetups, credentials,
                    alsoIntercepting(buildRouting(credentials.toolProxies(), proxiesAcrossAccounts, true),
                            hostRoutes.keySet(), alsoIntercepted),
                    dev.incusspawn.config.AccountSelection.byNamespace(toolSetups),
                    dev.incusspawn.config.AccountSelection.namespacesByDomain(toolSetups, proxiesAcrossAccounts),
                    new ConcurrentHashMap<>(), new ConcurrentHashMap<>(), new ConcurrentHashMap<>(),
                    new ConcurrentHashMap<>(), hostRoutes,
                    InheritedProof.byNamespace(ProofToken.declaredBy(toolSetups.values())),
                    new ProofCarriers(toolSetups.values(), proxiesAcrossAccounts), nested,
                    dev.incusspawn.config.AccountSelection.anySignInAccount(configTree,
                            dev.incusspawn.config.AccountSelection.byNamespace(toolSetups)));
            proofCarriers.warnings().forEach(ProxyLog::warn);
        }
    }

    /**
     * {@code routing}, intercepting {@code names} as well: the host routes' names, and the domains
     * a built-in handler such as ChatGPT's serves without a tool proxy.
     */
    private static ToolProxyRouting alsoIntercepting(ToolProxyRouting routing, Set<String> routeNames,
                                                     Set<String> handlerDomains) {
        if (routeNames.isEmpty() && handlerDomains.isEmpty()) return routing;
        var all = new HashSet<>(routing.allInterceptedDomains());
        all.addAll(routeNames);
        all.addAll(handlerDomains);
        return new ToolProxyRouting(routing.exactDomain(), routing.wildcardSuffixes(), Set.copyOf(all),
                routing.suffixes());
    }

    private volatile ConfigState configState;

    private final java.util.concurrent.atomic.AtomicBoolean registryRefreshInFlight =
            new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * What a single request needs to know about who asked and which credentials answer.
     *
     * @param caller the instance that asked, with its incarnation as the same listing has it
     *               (for {@link ApiActivity}); null for any other caller
     * @param flow   the request's traffic in {@link ApiActivity}, which a model call ends with;
     *               null where nothing counts it
     * @param proven the namespaces whose proofs the request carried and verified; an entry is
     *               injected only when they include all of its own (#1423)
     * @param carriers what those proofs were read with; null where none was looked for
     */
    record RequestContext(String domain, InstanceRegistry.Caller caller,
                          ProxyCredentials creds, ToolProxyRouting routing,
                          boolean usesDefaultCredentials, ApiActivity.Flow flow,
                          InheritedProof.Swap inherited, Set<String> proven, ProofCarriers carriers) {

        boolean authorized() {
            return !proven.isEmpty();
        }

        /** Whether the request proved every namespace {@code entry} spends. */
        boolean proves(ResolvedToolProxy entry) {
            return !entry.namespaces().isEmpty() && proven.containsAll(entry.namespaces());
        }
    }

    /** A caller {@link #authorize} verified, with the namespaces its proofs verified for. */
    private record Proof(InstanceRegistry.Caller caller, Set<String> namespaces) {}

    /**
     * Credentials plus the routing that indexes them, cached together per selection; or, for
     * a selection naming an account that is not configured, the refusal to raise instead.
     */
    private record AccountBundle(ProxyCredentials creds, ToolProxyRouting routing,
                                 dev.incusspawn.config.AccountResolver.UnknownAccountException unknown) {
        static AccountBundle of(ProxyCredentials creds) {
            return new AccountBundle(creds, buildRouting(creds.toolProxies(), creds.toolProxies(), false), null);
        }

        static AccountBundle refused(dev.incusspawn.config.AccountResolver.UnknownAccountException unknown) {
            return new AccountBundle(null, null, unknown);
        }
    }

    // Overridable for tests: upstream WebSocket connections default to port 443 + TLS
    int upstreamWsPort = 443;
    boolean upstreamWsSsl = true;
    static final int MITM_IDLE_TIMEOUT_SECONDS = 120;
    /** How often a relayed WebSocket pings both legs, well under {@link #MITM_IDLE_TIMEOUT_SECONDS}. */
    static final long WS_KEEPALIVE_MILLIS = 30_000;
    // Overridable for tests, which would otherwise wait 30 s for the first ping
    volatile long wsKeepaliveMillis = WS_KEEPALIVE_MILLIS;

    void overrideUpstream(String host, String ip, int port) {
        upstream.overrideUpstream(host, ip, port);
    }

    /** Trust a stub's certificate for upstream connections, alongside the system CAs. Set before start(). */
    void trustUpstreamCertificate(String pemPath) {
        upstream.trustUpstreamCertificate(pemPath);
    }

    /**
     * The proxy as {@code isx-proxy} runs it: credentials, routing and the per-account state
     * are all derived from {@code loaded}, the same way {@link #reload()} derives them.
     */
    public MitmProxy(Vertx vertx, String bindAddress, int mitmPort, int healthPort,
                     String healthBindAddress, ConfigFingerprint.Loaded loaded) {
        this(vertx, bindAddress, mitmPort, healthPort, healthBindAddress, loaded.fingerprint());
        useConfig(loaded.config());
    }

    /**
     * Tests only: a proxy that serves {@code credentials} with no config behind them. The
     * default account's entries stand in for the across-accounts domain set, and there is no
     * config read to capture ahead of. Per-account selection is not modelled: there are no
     * accounts and no tool setups, so a pinned Claude account fails closed but a pin in any
     * other namespace gets no credential at all. Tests of pinning build a config and use the
     * {@link ConfigFingerprint.Loaded} constructor.
     */
    public MitmProxy(Vertx vertx, String bindAddress, int mitmPort, int healthPort,
                     String healthBindAddress, ProxyCredentials credentials) {
        this(vertx, bindAddress, mitmPort, healthPort, healthBindAddress, ConfigFingerprint.capture());
        var noConfig = new dev.incusspawn.config.SpawnConfig();
        this.initialNoConfig = noConfig;
        this.configState = new ConfigState(noConfig, noConfig.tree(),
                ToolProxyResolver.proxyToolSetups(noConfig, dev.incusspawn.tool.ToolDefLoader.withoutProjectTools(noConfig.getSearchPaths())), credentials,
                credentials.toolProxies(), Map.of(), false, Set.of());
    }

    /** Set only for a proxy built from credentials alone: empty, and never compared on its first reload. */
    private dev.incusspawn.config.SpawnConfig initialNoConfig;

    private MitmProxy(Vertx vertx, String bindAddress, int mitmPort, int healthPort,
                      String healthBindAddress, ConfigFingerprint configFingerprint) {
        this.vertx = vertx;
        this.bindAddress = bindAddress;
        this.healthBindAddress = healthBindAddress;
        this.requestedMitmPort = mitmPort;
        this.requestedHealthPort = healthPort;
        // Null would compare unequal to every capture: permanent drift, a restart per command.
        this.configFingerprint = java.util.Objects.requireNonNull(configFingerprint, "configFingerprint");
        this.upstream = new Upstream(vertx, this::lookupHost);
        this.upstream.namedByClient = this::isNamedByClient;
        this.artifactCache = new ArtifactCacheHandler(vertx, upstream);
        this.confirmedCache = new ConfirmedCacheHandler(vertx, upstream);
        this.hostRouteRelay = new HostRouteRelay(vertx, () -> instanceRegistry, upstream);
        this.hostPortRelay = new HostPortRelay(bindAddress);
        this.chatGpt = new ChatGptRoute(this, vertx, new ChatGptSessionStore());
        this.googleAuth = new GoogleAuthRoute(this, vertx, new GoogleSessionStore());
    }

    public void setDnsConfigured(boolean configured) {
        this.dnsConfigured = configured;
    }

    private ApiActivity describingActivity() {
        var activity = new ApiActivity();
        activity.describeWith(name -> {
            var registry = instanceRegistry;
            return registry == null ? null : registry.description(name);
        });
        return activity;
    }

    /** The registry callers are identified by, or null before {@link #setIncusClient}. */
    InstanceRegistry instanceRegistry() {
        return instanceRegistry;
    }

    /** Tests only: serve callers from {@code registry}, populated by the caller, without Vert.x. */
    void useInstanceRegistry(InstanceRegistry registry) {
        this.instanceRegistry = registry;
    }

    /**
     * What rewrites the bridge DNS block for a set of intercepted domains on reload, pointing it
     * wherever the proxy was started to serve; none by default.
     */
    public void setBridgeDnsWriter(java.util.function.Consumer<java.util.Set<String>> bridgeDnsWriter) {
        this.bridgeDnsWriter = bridgeDnsWriter;
    }

    public void setIncusClient(dev.incusspawn.incus.IncusClient incusClient) {
        var registry = new InstanceRegistry(incusClient);
        this.instanceRegistry = registry;
        var rex = RexTailscaleBridge.forHost(incusClient, registry);
        rex.configure(rexConfig);
        this.rexBridge = rex;
        // Populate before serving: an empty snapshot cannot authorize any instance.
        // Off the event loop -- this runs during
        // startup, but keep the blocking call explicit so it stays that way.
        vertx.executeBlocking(() -> { registry.refresh(); return null; }, false)
                .onFailure(e -> ProxyLog.warn("Initial instance registry load failed: " + e.getMessage()));
    }

    /**
     * Account resolution in isolation, for tests: the context proves nothing, so it injects
     * nothing. A null caller selects the configured defaults here; live request handlers use {@link #authorize} before calling the private overload,
     * and never reach account resolution for an unknown address or an unproven request.
     *
     * <p>Never blocks: reads the registry snapshot and schedules a refresh when it is stale.
     */
    RequestContext contextFor(String domain, String sourceAddress) {
        return contextFor(configState, domain, callerAt(sourceAddress), Set.of(), null);
    }

    /** The registry's {@link InstanceRegistry#nextListing} as a request arrives, 0 with no registry. Non-blocking. */
    private long listingOnArrival() {
        var registry = instanceRegistry;
        return registry == null ? 0 : registry.nextListing();
    }

    /**
     * The instance at {@code sourceAddress} as the registry has it, null for none (or no
     * registry). Used for traffic attribution. Credential authorization obtains its own caller
     * from the same immutable listing that verified its proofs.
     */
    private InstanceRegistry.Caller callerAt(String sourceAddress) {
        var registry = instanceRegistry;
        if (registry == null) return null;
        var caller = registry.resolve(sourceAddress);
        // A miss is the case worth refreshing for: a branch that happened since the last
        // snapshot. isx signals the proxy on branch, so this is only the backstop -- and it is
        // rate-limited, because host-side traffic has no static IP and so misses every time.
        if (caller == null ? registry.wantsMissRefresh() : registry.isStale()) {
            scheduleRegistryRefresh(registry);
        }
        return caller;
    }

    private RequestContext contextFor(ConfigState state, String domain, InstanceRegistry.Caller caller,
                                      Set<String> proven, ApiActivity.Flow flow) {
        var instance = caller == null ? null : caller.accounts();

        if (instance != null && !instance.bakedIdentities().isEmpty()) {
            refuseIfUnservable(state, instance, domain);
        }
        if (instance != null && !proven.isEmpty() && state.signInAccounts()) {
            // A sign-in account holds no credential to put in place of the proof (#2443, #1332);
            // only while one is configured, so every other proven request pays one field read.
            // Read from the state that verified the proofs, so a reload cannot skip it
            var pins = instance.accountsByNamespace();
            var signIns = state.signInBySelection().get(pins);
            if (signIns == null) {
                signIns = dev.incusspawn.config.AccountSelection.signInAccountsForSelection(
                        state.configTree(), state.setupsByNamespace(), pins);
                state.signInBySelection().putIfAbsent(pins, signIns);
            }
            if (!signIns.isEmpty()) {
                dev.incusspawn.config.AccountSelection.refuseSignInAccount(state.setupsByNamespace(),
                        instance.instanceName(), signIns,
                        state.namespacesByDomain().forDomain(domain), proven);
            }
        }
        if (instance == null || instance.usesDefaults()) {
            return new RequestContext(domain, caller, state.credentials(), state.routing(), true, flow,
                    inheritedProofs(state, state.credentials(), domain, proven), proven, state.proofCarriers());
        }
        var selection = instance.accountsByNamespace();
        // Plain get() first: this runs on the event loop for every intercepted request, and
        // computeIfAbsent would allocate a capturing lambda even on a hit. The map is an
        // immutable copy, so it is a sound key -- content-based and order-independent.
        var bundle = state.credentialsBySelection().get(selection);
        if (bundle == null) {
            try {
                bundle = AccountBundle.of(ProxyCredentials.forAccounts(state.config(), state.configTree(),
                        selection, state.toolSetups()));
            } catch (dev.incusspawn.config.AccountResolver.UnknownAccountException e) {
                bundle = AccountBundle.refused(e);
            }
            state.credentialsBySelection().putIfAbsent(selection, bundle);
        }
        if (bundle.unknown() != null) throw bundle.unknown();
        return new RequestContext(domain, caller, bundle.creds(), bundle.routing(), false, flow,
                inheritedProofs(state, bundle.creds(), domain, proven), proven, state.proofCarriers());
    }

    /**
     * The swap that presents the parent instance's proofs for the namespaces {@code creds}
     * inherit, a request to {@code domain} spends and the caller {@code proven} (#1110), or null
     * for none. The parent's
     * secret is the one read last, off the event loop ({@link #parentSecret}). Without one this
     * isx is not running nested, and the request is refused as for a missing account.
     */
    private InheritedProof.Swap inheritedProofs(ConfigState state, ProxyCredentials creds, String domain,
                                                Set<String> proven) {
        var inherited = creds.inheritedNamespaces();
        if (inherited.isEmpty()) return null;
        var namespaces = state.namespacesByDomain().forDomain(domain)
                .stream().filter(inherited::contains).filter(proven::contains).toList();
        if (namespaces.isEmpty()) return null;
        var secretState = parentSecretState();
        if (secretState.secret() == null) {
            throw new dev.incusspawn.config.AccountResolver.UnknownAccountException(namespaces.getFirst(),
                    dev.incusspawn.config.AccountResolver.INHERIT,
                    InheritedProof.notNestedMessage(namespaces.getFirst(), secretState.filePresent(), secretState.file()));
        }
        // Never a namespace the caller did not prove: its own proof is what the parent's replaces.
        var secret = secretState.secret();
        var key = new SwapKey(secret, namespaces);
        var cache = state.inheritedSwaps();
        var cached = cache.get(key);
        if (cached != null) return cached;
        var swap = InheritedProof.Swap.of(secret, namespaces, state.placeholders());
        // A superseded seed's swaps are never looked up again
        cache.keySet().removeIf(k -> !k.secret().equals(secret));
        if (cache.size() < MAX_CACHED_SWAPS) cache.putIfAbsent(key, swap);
        return swap;
    }

    /** For tests: how many inherited swaps the current config's cache holds. */
    int cachedInheritedSwaps() {
        return configState.inheritedSwaps().size();
    }

    /** Why a request was refused for {@code e}, for the log: inheriting is never a missing account. */
    static String refusal(RuntimeException e) {
        if (e instanceof dev.incusspawn.config.AccountResolver.UnknownAccountException unknown
                && !dev.incusspawn.config.AccountResolver.INHERIT.equals(unknown.accountName())) {
            return ", pinned to missing " + unknown.namespace() + " account '" + unknown.accountName() + "'";
        }
        if (e instanceof dev.incusspawn.config.AccountResolver.UnknownAccountException
                || e instanceof dev.incusspawn.config.AccountSelection.UnservableAccountException) {
            return ": " + e.getMessage();
        }
        // Header-validation exceptions can include authentication values in their messages.
        return ": " + e.getClass().getSimpleName();
    }

    /**
     * The parent instance's secret as last read: with every config read, by the config watcher
     * every second, and by a request that finds it older than {@link #PARENT_SECRET_MAX_AGE_NANOS}
     * -- never on the event loop. It changes on every start of the parent, which restarts this
     * proxy too, and when {@code isx shell} gives a running VM a new one (#1024).
     */
    private volatile InheritedProof.ParentSecret parentSecret =
            InheritedProof.ParentSecret.absent(java.nio.file.Path.of(CredentialProof.GUEST_PATH));
    private volatile long parentSecretReadAt;
    private final java.util.concurrent.atomic.AtomicBoolean parentSecretReadInFlight =
            new java.util.concurrent.atomic.AtomicBoolean();
    private static final long PARENT_SECRET_MAX_AGE_NANOS = TimeUnit.SECONDS.toNanos(1);
    /** Set when the nesting changed, cleared once a reload has completed: what the watcher retries. */
    private volatile boolean nestingReloadDue;

    private final Object parentSecretLock = new Object();

    /** Blocking: the parent's secret, read again. */
    private void readParentSecret() {
        readParentSecret(InheritedProof::readParentSecret);
    }

    /**
     * Reads with {@code read} and stores the result, one read at a time: a read that enters while
     * another is in flight waits and then reads the file again, so the held secret is the content
     * of the read that ran last and never moves back to older file content (#2327).
     * The lock is held across a read of a tmpfs file, about once a second, always off the event loop.
     * The seam is the test's.
     */
    void readParentSecret(Supplier<InheritedProof.ParentSecret> read) {
        synchronized (parentSecretLock) {
            parentSecret = read.get();
            parentSecretReadAt = upstream.clock.nanoTime();
        }
    }

    /** The held secret as it is, without the background read {@link #parentSecretState()} may start. */
    String heldParentSecret() {
        return parentSecret.secret();
    }

    /**
     * {@link #parentSecret}, reading it again in the background when it is old: the request that
     * finds it so uses it as it is, the next ones the new one. Not the watcher's alone, which a
     * proxy started some other way, or a watcher that ended, would leave never refreshed.
     */
    private InheritedProof.ParentSecret parentSecretState() {
        if (upstream.clock.nanoTime() - parentSecretReadAt > PARENT_SECRET_MAX_AGE_NANOS
                && vertx != null && parentSecretReadInFlight.compareAndSet(false, true)) {
            vertx.executeBlocking(() -> { readParentSecret(); return null; }, false)
                    .onComplete(ar -> parentSecretReadInFlight.set(false));
        }
        return parentSecret;
    }

    /**
     * Reads the parent instance's secret again, and says whether a reload is due because this
     * machine became, or stopped being, an isx instance since the domains were decided -- until
     * one completes, so a reload that fails is retried. A proxy started at boot, before the
     * parent's isx delivered its secret, would otherwise never intercept what an instance can
     * inherit. Blocking: the config watcher calls it.
     */
    boolean refreshNesting() {
        readParentSecret();
        if (configState.nested() != InheritedProof.nested()) nestingReloadDue = true;
        return nestingReloadDue;
    }

    /**
     * Fail a request closed when the credential it spends is one the instance was not built
     * for -- typically because the global default it follows moved to another Claude auth mode.
     * Scoped to that credential's domains: the instance's other services keep working.
     */
    /** The most instance records {@code ConfigState.mismatchesByInstance} holds before it starts again. */
    static final int MAX_CACHED_MISMATCHES = 1024;

    /** For tests: {@link #refuseIfUnservable} against the current config. */
    void refuseIfUnservable(InstanceRegistry.InstanceAccounts instance, String domain) {
        refuseIfUnservable(configState, instance, domain);
    }

    /** For tests: how many instance records the current config's mismatch cache holds. */
    int cachedMismatches() {
        return configState.mismatchesByInstance().size();
    }

    private void refuseIfUnservable(ConfigState state, InstanceRegistry.InstanceAccounts instance,
                                    String domain) {
        var mismatches = state.mismatchesByInstance().get(instance);
        if (mismatches == null) {
            mismatches = dev.incusspawn.config.AccountSelection.servingMismatches(state.config(),
                    state.setupsByNamespace(), instance.instanceName(),
                    instance.accountsByNamespace(), instance.bakedIdentities());
            // A record per instance, and per pin and build of it: destroyed instances and old pins
            // would stay until the next reload, so a full cache starts again
            if (state.mismatchesByInstance().size() >= MAX_CACHED_MISMATCHES) state.mismatchesByInstance().clear();
            state.mismatchesByInstance().put(instance, mismatches);
        }
        if (mismatches.isEmpty()) return;
        for (var namespace : state.namespacesByDomain().forDomain(domain)) {
            var message = mismatches.get(namespace);
            if (message != null) {
                throw new dev.incusspawn.config.AccountSelection.UnservableAccountException(namespace, message);
            }
        }
    }

    /**
     * Take on config.yaml and the tool definitions as a new {@link ConfigState}: the one path
     * construction and every reload go through. Returns the state it replaced.
     */
    private ConfigState useConfig(dev.incusspawn.config.SpawnConfig config) {
        var setups = ToolProxyResolver.proxyToolSetups(config, dev.incusspawn.tool.ToolDefLoader.withoutProjectTools(config.getSearchPaths()));
        var tree = config.tree();
        var previous = configState;
        var nested = InheritedProof.nested();
        readParentSecret();
        // The default selection is resolved once, and seeds the across-accounts set.
        var credentials = ProxyCredentials.forAccounts(config, tree, Map.of(), setups);
        var acrossAccounts = ToolProxyResolver.resolveAcrossAccounts(tree, setups, credentials.toolProxies(), nested);
        var byNamespace = dev.incusspawn.config.AccountSelection.byNamespace(setups);
        var openai = byNamespace.get(ChatGptAccounts.NAMESPACE);
        chatGpt.useConfig(tree, openai == null ? null : openai.accountShape());
        var gemini = byNamespace.get(GoogleAccounts.NAMESPACE);
        googleAuth.useConfig(tree, gemini == null ? null : gemini.accountShape());
        configState = new ConfigState(config, tree, setups, credentials, acrossAccounts,
                HostRouteRelay.served(ToolProxyResolver.hostRoutes(config, acrossAccounts, ProxyLog::warn),
                        name -> HostRouteSecret.loadOrCreate(name, ProxyLog::warn)), nested,
                ToolProxyResolver.handlerDomains(config, acrossAccounts));
        artifactCache.artifactCacheTiers = ArtifactCacheTiers.configured(config);
        artifactCache.useRepositories(CachedRepository.withMirrors(CachedRepository.withConfigured(
                config.mavenRepositories().cached(ToolProxyResolver.repositoryDomainsTaken(config, acrossAccounts),
                        ProxyLog::warn),
                acrossAccounts, ProxyLog::warn), config.mavenMirrors().entries(ProxyLog::warn), ProxyLog::warn));
        confirmedCache.useConfig(ToolProxyResolver.servedConfirmedCacheDomains(config, acrossAccounts, ProxyLog::warn),
                config.confirmedCache().maxSize(ProxyLog::warn));
        exposedHostPorts = withoutOwnPorts(config.exposedHostPorts().ports(ProxyLog::warn));
        rexConfig = config.rex(ProxyLog::warn);
        var rex = rexBridge;
        if (rex != null) rex.configure(rexConfig);
        return previous;
    }

    /**
     * {@code ports} less the ones this proxy was started on, which {@code ExposedHostPorts}
     * refuses only at their defaults: a relay on a non-default health port would hand guests a
     * loopback caller on the host-only health endpoint (macOS, where it listens on loopback).
     */
    private List<Integer> withoutOwnPorts(List<Integer> ports) {
        var kept = new java.util.ArrayList<Integer>();
        for (var port : ports) {
            if (port == requestedMitmPort || port == requestedHealthPort) {
                ProxyLog.warn("Ignoring exposed host port " + port + " in config.yaml: this proxy serves it");
            } else {
                kept.add(port);
            }
        }
        return List.copyOf(kept);
    }

    /**
     * The ports {@code exposed-host-ports:} lists, as of the last config read: what bridge DNS
     * gives {@link dev.incusspawn.config.ExposedHostPorts#HOST_NAME} for, while there is one.
     */
    public List<Integer> exposedHostPorts() {
        return exposedHostPorts;
    }

    /** The default account's credentials, as of the last config read. */
    ProxyCredentials credentials() {
        return configState.credentials();
    }

    /** The tool setups resolved from the last config read. */
    Map<String, dev.incusspawn.tool.ToolSetup> toolSetups() {
        return configState.toolSetups();
    }

    /** The last config read, serialized: read it rather than serializing the config again. */
    io.hyperfoil.tools.jjq.value.JqValue configTree() {
        return configState.configTree();
    }

    private void scheduleRegistryRefresh(InstanceRegistry registry) {
        if (registryRefreshInFlight.compareAndSet(false, true)) {
            // A listing that started after this call and has ended is the refresh this call wants.
            // The worker may run after a request's proof check already listed (#3156)
            var wanted = registry.nextListing();
            vertx.executeBlocking(() -> { registry.refreshUnlessListedFrom(wanted); return null; }, false)
                    .onComplete(r -> registryRefreshInFlight.set(false));
        }
    }

    /** Re-read instance pinning now, e.g. after {@code isx account set} signals the proxy. */
    public void refreshInstanceRegistry() {
        var registry = instanceRegistry;
        if (registry != null) registry.refreshAfterNow(CallerCheck.REFRESH_WAIT_MILLIS);
    }

    /** Vertex endpoint for one request's account -- the region is part of the account. */
    private static String vertexHost(ProxyCredentials creds) {
        return ProxyConfig.vertexHost(creds.vertexRegion());
    }

    public void setDebugLog(ApiTrafficLog debugLog) {
        this.debugLog = debugLog;
    }

    /**
     * Index a resolved tool proxy list for lookup: exact domains, then wildcard suffixes
     * longest-first.
     *
     * <p>Pure, so the same construction serves both the global routing table and the
     * per-account-selection one. Domains never vary by account -- only the credential does --
     * so {@code warn} is set only for the global build; repeating collision warnings once per
     * selection would say nothing new.
     */
    private static ToolProxyRouting buildRouting(List<ResolvedToolProxy> proxies,
                                                 List<ResolvedToolProxy> domainProxies,
                                                 boolean warn) {
        var exact = new java.util.LinkedHashMap<String, List<ResolvedToolProxy>>();
        var wildcardsBySuffix = new java.util.LinkedHashMap<String, List<ResolvedToolProxy>>();
        var extraDomains = new HashSet<String>();
        var suffixSet = new java.util.LinkedHashSet<String>();

        for (var tp : domainProxies) {
            if (tp.auth() != null && "anthropic".equals(tp.auth().getType())) continue;
            var domain = tp.domain();
            if (domain.startsWith("*.")) {
                suffixSet.add(domain.substring(1));
                extraDomains.add(domain.substring(2));
            } else {
                extraDomains.add(domain);
            }
        }

        for (var tp : proxies) {
            if (tp.auth() != null && "anthropic".equals(tp.auth().getType())) continue;

            var domain = tp.domain();
            boolean isPathScoped = tp.auth() != null && !tp.auth().getPaths().isEmpty();
            if (domain.startsWith("*.")) {
                var suffix = domain.substring(1); // ".example.com"
                var candidates = wildcardsBySuffix.computeIfAbsent(suffix, k -> new ArrayList<>());
                if (!isPathScoped) {
                    var existingUnscoped = candidates.stream()
                            .filter(c -> c.auth() == null || c.auth().getPaths().isEmpty())
                            .findFirst().orElse(null);
                    if (existingUnscoped != null) {
                        if (warn && !existingUnscoped.toolName().equals(tp.toolName())) {
                            ProxyLog.warn("Tool '" + tp.toolName() + "' claims wildcard '" + domain
                                    + "' already registered by tool '" + existingUnscoped.toolName()
                                    + "' — first match wins");
                        }
                        continue;
                    }
                }
                candidates.add(tp);
            } else {
                var candidates = exact.computeIfAbsent(domain, k -> new ArrayList<>());
                if (!isPathScoped) {
                    var existingUnscoped = candidates.stream()
                            .filter(c -> c.auth() == null || c.auth().getPaths().isEmpty())
                            .findFirst().orElse(null);
                    if (existingUnscoped != null) {
                        if (warn && !existingUnscoped.toolName().equals(tp.toolName())) {
                            ProxyLog.warn("Tool '" + tp.toolName() + "' claims domain '" + domain
                                    + "' already registered by tool '" + existingUnscoped.toolName()
                                    + "' — skipping");
                        }
                        continue;
                    }
                }
                candidates.add(tp);
            }
        }

        var wildcards = new ArrayList<Map.Entry<String, List<ResolvedToolProxy>>>();
        for (var e : wildcardsBySuffix.entrySet()) {
            wildcards.add(Map.entry(e.getKey(), List.copyOf(e.getValue())));
        }
        wildcards.sort(Comparator.<Map.Entry<String, List<ResolvedToolProxy>>, Integer>comparing(
                e -> e.getKey().length()).reversed());

        var immutableExact = new java.util.LinkedHashMap<String, List<ResolvedToolProxy>>();
        for (var e : exact.entrySet()) {
            immutableExact.put(e.getKey(), List.copyOf(e.getValue()));
        }

        return new ToolProxyRouting(
                Map.copyOf(immutableExact),
                List.copyOf(wildcards),
                ProxyConfig.interceptedDomains(extraDomains),
                List.copyOf(suffixSet));
    }

    ResolvedToolProxy findToolProxy(String domain) {
        return findAnyToolProxy(configState.routing(), domain);
    }

    ResolvedToolProxy findToolProxy(String domain, String requestUri) {
        return findToolProxy(configState.routing(), domain, requestUri);
    }

    /**
     * The tool proxy serving a domain and request path. Path-scoped entries are tried first
     * (they are more specific), then unscoped entries. Routing is global (which domains are
     * intercepted never depends on the account) but the credential inside the entry is not,
     * so a pinned instance looks this up in its own routing.
     */
    private static ResolvedToolProxy findToolProxy(ToolProxyRouting routing, String domain,
                                                   String requestUri) {
        var candidates = routing.exactDomain().get(domain);
        if (candidates != null) {
            var match = selectByPath(candidates, requestUri);
            if (match != null) return match;
        }
        for (var entry : routing.wildcardSuffixes()) {
            if (domain.endsWith(entry.getKey())) {
                var match = selectByPath(entry.getValue(), requestUri);
                if (match != null) return match;
            }
        }
        return null;
    }

    private static ResolvedToolProxy findAnyToolProxy(ToolProxyRouting routing, String domain) {
        var candidates = routing.exactDomain().get(domain);
        if (candidates != null && !candidates.isEmpty()) return candidates.get(0);
        for (var entry : routing.wildcardSuffixes()) {
            if (domain.endsWith(entry.getKey()) && !entry.getValue().isEmpty()) {
                return entry.getValue().get(0);
            }
        }
        return null;
    }

    private static ResolvedToolProxy selectByPath(List<ResolvedToolProxy> candidates,
                                                  String requestUri) {
        // The longest matching prefix, then the first loaded: a path-scoped entry matches with at
        // least 1, so it wins over an unscoped one, which matches with 0.
        ResolvedToolProxy best = null;
        int longest = -1;
        for (var tp : candidates) {
            var length = tp.pathMatchLength(requestUri);
            if (length > longest) {
                best = tp;
                longest = length;
            }
        }
        return best;
    }

    public Set<String> allInterceptedDomains() {
        return configState.routing().allInterceptedDomains();
    }

    /**
     * Whether a request to {@code domain} is served as a credential domain: every domain the
     * proxy intercepts, as bridge DNS and certificates have it, not only those the default
     * account has a credential for -- an instance pinned to an account whose entry the default
     * lacks would otherwise be relayed as a stray subdomain, with nothing injected. What is
     * injected still comes from the caller's own routing.
     */
    private boolean isInterceptedDomain(String domain) {
        var routing = configState.routing();
        return ProxyConfig.isInterceptedDomain(domain,
                routing.allInterceptedDomains(), routing.suffixes());
    }

    /**
     * Whether {@code domain} is an intercepted domain or a name under one, by the same test the
     * TLS handshake applies to the SNI name. A {@code Host} that fails it is never relayed (421),
     * even on a connection whose SNI was accepted: the client chooses both, so the SNI check alone
     * would let a {@code --proxy-only} instance make the proxy dial any host.
     */
    private boolean isUnderInterceptedDomain(String domain) {
        return InterceptedCertOptions.certNameFor(domain, configState.routing().allInterceptedDomains()) != null;
    }

    /**
     * Whether {@code host} is a name some client made up: under an intercepted domain, but not one.
     * A spelling of an intercepted domain in other letters counts too, since each is looked up anew.
     */
    private boolean isNamedByClient(String host) {
        return !configState.routing().allInterceptedDomains().contains(host) && isUnderInterceptedDomain(host);
    }

    // --- Lifecycle ---

    /**
     * The MITM server's certificates for the current intercepted domains, signed by the
     * current CA. Reuses persisted certs when they are still valid; re-mints against the
     * new CA on rotation. Also updates {@link #caFingerprint}.
     */
    private InterceptedCertOptions buildKeyCertOptions() throws Exception {
        var ca = CertificateAuthority.loadOrCreate();
        caFingerprint = ca.caFingerprint();
        return new InterceptedCertOptions(ca, configState.routing().allInterceptedDomains());
    }

    /**
     * Say which instances a change of a global default moves. An edit of config.yaml cannot
     * ask first the way {@code isx init} does, so this is where it becomes visible: every
     * instance not pinned for that credential switches on its next request -- and one that was
     * built for another auth mode is refused instead, which is said here too.
     */
    private void logDefaultChanges(ConfigState oldState, ConfigState newState) {
        var registry = instanceRegistry;
        var oldTree = oldState.config().tree();
        var newTree = newState.config().tree();
        newState.setupsByNamespace().forEach((namespace, setup) -> {
            var shape = setup.accountShape();
            String before;
            String after;
            try {
                before = dev.incusspawn.config.AccountResolver.effectiveAccount(oldTree, namespace, shape, null);
                after = dev.incusspawn.config.AccountResolver.effectiveAccount(newTree, namespace, shape, null);
            } catch (RuntimeException e) {
                return;
            }
            if (before.equals(after)) return;
            var followers = new java.util.ArrayList<String>();
            if (registry != null) {
                for (var instance : registry.instances()) {
                    if (instance.accountsByNamespace().containsKey(namespace)) continue;
                    followers.add(instance.instanceName());
                    var refused = dev.incusspawn.config.AccountSelection.servingMismatches(newState.config(), newState.setupsByNamespace(),
                            instance.instanceName(), instance.accountsByNamespace(), instance.bakedIdentities())
                            .get(namespace);
                    if (refused != null) ProxyLog.warn("Refusing " + namespace + " requests: " + refused);
                }
            }
            ProxyLog.info("Global " + namespace + " default changed from '" + before + "' to '" + after + "'"
                    + (followers.isEmpty() ? "; no instance follows it"
                            : "; instances following it switch on their next request: " + String.join(", ", followers)));
        });
    }

    /**
     * Reload configuration and certificates from disk. Re-reads {@code config.yaml}
     * for credential changes and re-loads the CA (re-minting leaf certs if the CA key
     * changed). Thread-safe: in-flight requests complete with the old state; new
     * connections pick up the new certs and credentials.
     */
    public synchronized void reload() {
        ProxyLog.info("Reloading configuration and certificates");
        try {
            var loaded = ConfigFingerprint.load();
            // Warnings from re-reading the definitions (a project-local proxy tool, a broken
            // file) apply to this load too: report them again rather than once per process.
            dev.incusspawn.Warnings.forgetReported();
            var oldState = useConfig(loaded.config());
            // A proxy built from credentials alone had no config to compare against.
            if (oldState.config() != initialNoConfig) logDefaultChanges(oldState, configState);
            invalidateVertexToken();
            // Account pinning is instance state, not config state, but a reload is the one
            // moment isx reliably signals -- so take the opportunity to re-read it too.
            refreshInstanceRegistry();
            var keyCertOptions = buildKeyCertOptions();
            mitmCertOptions = keyCertOptions;
            if (mitmServer != null) {
                // From the options the server listens with, not a bare ServerSSLOptions: the
                // update takes client auth, protocols and cipher suites (SNI, ALPN and the
                // handshake timeout stay as at listen), so a fresh object would quietly reset
                // any of those the server sets. Vert.x only rebuilds when the key/cert options
                // differ by equals(), which a fresh InterceptedCertOptions always does. The
                // engine options live on TCPSSLOptions, so the update leaves them as start() set them.
                var sslOptions = mitmServerOptions().setKeyCertOptions(keyCertOptions).getSslOptions();
                mitmServer.updateSSLOptions(sslOptions)
                        .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            }
            // Only once start() has bound its own ports: before that, start() binds these too.
            if (mitmServer != null) hostPortRelay.listen(exposedHostPorts);
            // Before start() is ready too: the writer is also what notices the bridge moved (#966).
            if (bridgeDnsWriter != null) {
                try {
                    bridgeDnsWriter.accept(configState.routing().allInterceptedDomains());
                } catch (Exception dnsEx) {
                    ProxyLog.warn("DNS override update failed during reload: " + dnsEx.getMessage());
                }
            }
            // The writer stops the proxy when the bridge has moved (#966): this reload ends with it.
            if (stopLatch.getCount() == 0) return;
            // Last, not in useConfig(): a reload that fails part-way keeps the old fingerprint,
            // so /health reports drift and the next command restarts the proxy.
            configFingerprint = loaded.fingerprint();
            nestingReloadDue = false;
            ProxyLog.info("Configuration reloaded (CA fingerprint: " + caFingerprint + ")");
        } catch (Exception e) {
            ProxyLog.error("Configuration reload failed: " + e.getMessage(), e);
        }
    }

    /**
     * The port the MITM server listens on: the one it was given, or the one the kernel picked
     * when that was 0. Read it once {@code onReady} has run.
     *
     * @throws IllegalStateException if the server is not listening yet
     */
    public int mitmPort() {
        return boundPort(boundMitmPort, "MITM");
    }

    /** The health server's port, as {@link #mitmPort()} is the MITM server's. */
    public int healthPort() {
        return boundPort(boundHealthPort, "health");
    }

    private static int boundPort(int port, String name) {
        if (port == 0) {
            throw new IllegalStateException("The " + name + " server is not listening yet:"
                    + " read its port once start() has called onReady");
        }
        return port;
    }

    /**
     * The MITM TLS server's options, without its address, which {@link #start} adds, or its
     * certificates, which {@link #mitmCertOptions} chooses per SNI name. {@link #start} listens
     * with them and {@link #reload} rebuilds its SSL options from them, so the two cannot drift
     * apart.
     * <p>
     * The SSL engine runs its delegated tasks on worker threads, because the SNI lookup can mint
     * a leaf (an RSA key generation and a file write). Vert.x 4 ran that lookup on a worker
     * regardless; Vert.x 5 runs it wherever the engine's delegated tasks run, which is the event
     * loop unless {@code useWorkerThread} is set. {@code MitmTlsTest} pins the flag, and checks
     * that the lookup runs off the event loop.
     */
    static HttpServerOptions mitmServerOptions() {
        return new HttpServerOptions()
                .setSsl(true)
                .setSni(true)
                .setSslEngineOptions(new io.vertx.core.net.JdkSSLEngineOptions().setUseWorkerThread(true))
                .setIdleTimeout(MITM_IDLE_TIMEOUT_SECONDS)
                .setIdleTimeoutUnit(TimeUnit.SECONDS)
                .setAlpnVersions(List.of(HttpVersion.HTTP_1_1))
                .setMaxWebSocketFrameSize(1024 * 1024)
                .setMaxWebSocketMessageSize(16 * 1024 * 1024);
    }

    /**
     * Start the MITM proxy and health server. Blocks until {@link #stop()} is called.
     *
     * @param onReady called after both servers are listening, before blocking on the stop latch.
     *                Use this to enable DNS overrides so they are never visible without a healthy proxy.
     */
    public void start(Runnable onReady) throws Exception {
        // A reload may already have stopped it, e.g. on finding the bridge moved.
        if (stopping) {
            stopLatch.await();
            return;
        }

        // Per-domain certs chosen by SNI, with wildcards (*.domain) pre-minted so
        // subdomains resolved via dnsmasq address= overrides get a valid cert (e.g.
        // cdn01.quay.io); deeper names get a leaf minted on demand (#783). Reuses persisted leaf certs across restarts so their notBefore stays
        // stable (minted while clocks were in sync); only mint on miss/expiry/CA
        // rotation. See CertStore for why per-start re-minting broke validation
        // on hosts whose container clock lags (e.g. macOS VM after resume).
        synchronized (this) {
            mitmCertOptions = buildKeyCertOptions();
        }
        if (spoolStore == null) {
            try {
                spoolStore = new SpoolStore.OnDisk(vertx, Environment.proxySpoolDir());
            } catch (IOException | RuntimeException e) {
                ProxyLog.warn("No spool for Vertex request bodies (" + Environment.proxySpoolDir() + "): " + e.getMessage());
                spoolStore = new SpoolStore.Unavailable(e.getMessage());
            }
        }

        // Until swept, below, a cache root's requests are relayed uncached (#3225)
        ArtifactCacheHandler.holdUnsweptRoots();

        // MITM TLS server with SNI
        var serverOptions = mitmServerOptions().setHost(bindAddress).setPort(requestedMitmPort);

        synchronized (lifecycleLock) {
            // Under the lock, so a stop() that reads none of these has made start() return here.
            if (!stopping) {
                upstream.createClients();
                if (mcpBridge == null) {
                    mcpBridge = new McpBridge(vertx, () -> instanceRegistry, mcpCommand);
                    mcpBridge.sessionStarted = mcpSessionStarted;
                    mcpBridge.clock = upstream.clock;
                    mcpBridge.start();
                }
                if (workshopBridge == null) {
                    workshopBridge = new McpBridge(vertx, McpBridge.Route.WORKSHOP, () -> instanceRegistry, workshopCommand);
                    workshopBridge.sessionStarted = mcpSessionStarted;
                    workshopBridge.clock = upstream.clock;
                    workshopBridge.start();
                }
            }
        }

        try {
            if (!stopping) boundMitmPort = bindWaitingForOldProxy(() -> bindMitmServer(serverOptions), requestedMitmPort, "Port");
            if (!stopping) {
                boundHealthPort = bindWaitingForOldProxy(this::bindHealthServer, requestedHealthPort, "Health port");
            }
        } catch (Exception e) {
            // Nothing serves without a health endpoint: free the MITM port for whoever comes next.
            closeListening();
            throw e;
        }

        // Before onReady, which points bridge DNS at them. A port that cannot be bound is said
        // and skipped: it never stops the proxy.
        if (!stopping) hostPortRelay.listen(exposedHostPorts);
        // Its listeners are on the host's Tailscale addresses, which nothing else here binds
        var rex = rexBridge;
        if (!stopping && rex != null) rex.start();

        // Once the ports are this proxy's, so an older one no longer writes to the caches, and
        // before onReady, so a test or a new instance meets the caches swept
        var caseFoldedTrash = stopping ? List.<java.nio.file.Path>of() : ArtifactCacheHandler.takeOutCaseFoldedLegacyEntries();

        boolean ready;
        synchronized (lifecycleLock) {
            ready = !stopping;
        }
        if (!ready) {
            // A stop() that began while a bind waited may have read a server before it was set.
            // Return as a stopped proxy does, once stop() is done.
            closeListening();
            stopLatch.await();
            return;
        }
        // Outside the lock, so a stop() is never held up by its DNS write; one from here on
        // stops a ready proxy.
        if (onReady != null) onReady.run();

        ProxyLog.info("Listening on " + bindAddress + ":" + mitmPort());
        ProxyLog.info("Health endpoint on " + healthBindAddress + ":" + healthPort());
        ProxyLog.stdout("MITM proxy listening on " + bindAddress + ":" + mitmPort());
        ProxyLog.stdout("Health endpoint on " + healthBindAddress + ":" + healthPort() + "/health");
        ProxyLog.stdout("Intercepted domains: " + configState.routing().allInterceptedDomains());
        if (!exposedHostPorts.isEmpty()) {
            var bound = hostPortRelay.bound().stream().sorted().map(String::valueOf)
                    .collect(java.util.stream.Collectors.joining(", "));
            ProxyLog.field("Exposed host ports", (bound.isEmpty() ? "none could be bound" : bound)
                    + " (at " + dev.incusspawn.config.ExposedHostPorts.HOST_NAME + ")");
        }
        artifactCache.start();
        artifactCache.deleteTrash(caseFoldedTrash);
        if (!confirmedCache.domains().isEmpty()) {
            ProxyLog.stdout("Confirmed cache: " + ConfirmedCacheStore.dir() + " (domains: " + confirmedCache.domains()
                    + "; every serve confirmed with upstream)");
        }
        var credentials = configState.credentials();
        if (credentials.useVertex()) {
            ProxyLog.stdout("Vertex AI mode: translating api.anthropic.com requests" +
                    " to " + vertexHost(credentials) +
                    " (region: " + credentials.vertexRegion() + ", project: " + credentials.vertexProjectId() + ")");
        } else if (!credentials.oauthToken().isBlank()) {
            ProxyLog.stdout("OAuth mode: injecting Bearer token for api.anthropic.com");
        }
        ProxyLog.stdout("");
        ProxyLog.stdout("Press Ctrl+C to stop.");

        stopLatch.await();
    }

    private static final int BIND_RETRIES = 30;

    /**
     * Bind a server to {@code port}, waiting while an older proxy that holds it still answers
     * on this proxy's health port. A stopping proxy frees its MITM port first and its health
     * port last (#1219): that order is what makes the probe meaningful for the MITM port, and
     * what leaves the health port to be waited on once the MITM port is free. Returns 0 when
     * {@link #stop()} ends the wait.
     */
    private int bindWaitingForOldProxy(java.util.concurrent.Callable<Integer> bind, int port, String what)
            throws Exception {
        for (int attempt = 1; ; attempt++) {
            try {
                return bind.call();
            } catch (Exception e) {
                // A stop() may have closed the server mid-listen: no failure, the start just ends.
                if (stopping) return 0;
                // A port the kernel picks cannot be held by an earlier proxy: nothing to wait for.
                if (attempt >= BIND_RETRIES || port == 0 || !isBindException(e)) throw e;
                // Freed between the bind and the probe, or held by something that is not a
                // proxy: one more bind tells them apart.
                var answering = ProxyHealthCheck.fetchProxyInfo(healthBindAddress, requestedHealthPort, 500);
                if (answering == null) {
                    try {
                        return bind.call();
                    } catch (Exception again) {
                        ProxyLog.warn(what + " " + port + " is held by something that does not answer"
                                + " as an isx proxy on port " + requestedHealthPort + ": not waiting for it");
                        throw again;
                    }
                }
                // Named, so the log says whose proxy it is (#1570). Another user's never stops
                // for this proxy or its service, so waiting for it only delays the same failure.
                var holder = ProxyHolder.answering(answering);
                if (holder != null && holder.otherUser()) {
                    throw new java.net.BindException(what + " " + port + " is held by " + holder.describe()
                            + ", another user's proxy, which this one cannot wait out: " + holder.remedy());
                }
                ProxyLog.warn(what + " " + port + " in use, " + (holder == null ? "previous proxy still running"
                        : "held by " + holder.describe()) + " (" + attempt + "/" + BIND_RETRIES + ")");
                Thread.sleep(200);
            }
        }
    }

    private void closeListening() {
        var deadline = stopDeadline();
        awaitClose("MITM listener", mitmServer, deadline);
        awaitClose("Health listener", healthHttpServer, healthDeadline(deadline));
        boundMitmPort = 0;
        boundHealthPort = 0;
    }

    /**
     * How long {@link #stop()} waits, all closes together, for its listeners and upstream clients
     * to close. A close takes milliseconds when idle but 1.5 s was measured under a 10% CPU quota
     * (#1887, #1894), so this leaves room for a loaded host. With {@link #HEALTH_CLOSE_FLOOR_SECONDS}
     * it stays under {@link ProxyService#STOP_FORCE_EXIT_SECONDS}, after which {@code ProxyMain}'s shutdown
     * hook halts the process.
     */
    static final long STOP_BUDGET_SECONDS = 8;

    /** What the health listener, closed last, still gets when the closes before it used the budget up. */
    private static final long HEALTH_CLOSE_FLOOR_SECONDS = 1;

    /**
     * {@link #STOP_BUDGET_SECONDS} and {@link #HEALTH_CLOSE_FLOOR_SECONDS}, which a test of a close
     * that outlasts them lowers, so it does not wait out production's budget (#3425).
     */
    volatile long stopBudgetMillis = TimeUnit.SECONDS.toMillis(STOP_BUDGET_SECONDS);
    volatile long healthCloseFloorMillis = TimeUnit.SECONDS.toMillis(HEALTH_CLOSE_FLOOR_SECONDS);

    /** How {@link #stop()} waits for one close, for at most that long. */
    interface CloseWait {
        void await(java.util.concurrent.CompletableFuture<?> closing, long nanos)
                throws InterruptedException, java.util.concurrent.ExecutionException, java.util.concurrent.TimeoutException;
    }

    /** Replaced by a test of a slow close, which takes the time it is given into account rather than passing it (#3788). */
    volatile CloseWait closeWait = (closing, nanos) -> closing.get(nanos, TimeUnit.NANOSECONDS);

    private long stopDeadline() {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(stopBudgetMillis);
    }

    private long healthDeadline(long deadline) {
        return Math.max(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(healthCloseFloorMillis));
    }

    private void awaitClose(String what, HttpServer server, long deadline) {
        if (server != null) awaitClose(what, closing(server), deadline);
    }

    /** {@code server.close()}, or a completed future when Vert.x can no longer schedule it (see {@link #awaitClose}). */
    private static Future<?> closing(HttpServer server) {
        try {
            return server.close();
        } catch (java.util.concurrent.RejectedExecutionException e) {
            return Future.succeededFuture();
        }
    }

    /** One step of {@link #stop()}: a failure is said and never keeps the steps after it from running. */
    private static void stopStep(String what, Runnable step) {
        try {
            step.run();
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // Its event loop is gone: nothing of it is left to stop (#1953)
        } catch (RuntimeException e) {
            ProxyLog.warn(what + " failed to stop (" + e + "), so something it held may still be open");
        }
    }

    /**
     * Waits for {@code closing} until {@code deadline} ({@link System#nanoTime()}), and says so when
     * it does not complete: a listener still closing once the wait is over is a port a restart may
     * find bound (#1219). A close Vert.x can no longer schedule, once it is closed, is passed over.
     */
    private void awaitClose(String what, Future<?> closing, long deadline) {
        try {
            closeWait.await(closing.toCompletionStage().toCompletableFuture(), Math.max(0, deadline - System.nanoTime()));
        } catch (java.util.concurrent.TimeoutException e) {
            ProxyLog.warn(what + " did not close in the time the stop allows: its port or connections may still be bound");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            ProxyLog.warn(what + " did not close: the stop was interrupted, so its port or connections may still be bound");
        } catch (java.util.concurrent.ExecutionException e) {
            // The rejection below, reported through the future instead
            if (e.getCause() instanceof java.util.concurrent.RejectedExecutionException) return;
            ProxyLog.warn(what + " failed to close (" + e.getCause() + "): its port or connections may still be bound");
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // Its event loop is gone: Vert.x was closed first, which closed what it ran, as Quarkus
            // does before the shutdown hook stops a proxy whose start failed (#1953). Nothing is bound.
        }
    }

    /**
     * A fresh server on each bind: one whose bind failed is not bound again. Synchronized with
     * {@link #reload()}, so a reload during the wait reaches the server that binds: it updates
     * this one, or this one is made with the certificates it installed.
     */
    private synchronized int bindMitmServer(HttpServerOptions serverOptions) throws Exception {
        mitmServer = vertx.createHttpServer(new HttpServerOptions(serverOptions).setKeyCertOptions(mitmCertOptions));
        mitmServer.exceptionHandler(err -> {
            if (isBenignConnectionError(err)) {
                // Clients (containers) drop connections abruptly all the time —
                // process exit, timeouts, TLS aborts. A full stack trace per RST
                // is pure noise, so log concisely without one.
                ProxyLog.info("MITM connection closed: " + err.getMessage());
                return;
            }
            var rejection = certificateRejection(err);
            if (rejection != null) {
                // The client's own verdict on our leaf, not a proxy fault. Vert.x does
                // not say which connection failed, so the instance and domain are unknown.
                ProxyLog.warn("A client rejected the proxy's certificate (" + rejection
                        + "): something in an instance does not trust the isx CA");
                return;
            }
            // A connection's failure is a trace: on the console, which proxy.log copies, not a lifecycle warning
            ProxyLog.trace("MITM server error: " + err.getMessage(), err);
        });
        mitmServer.requestHandler(this::routeRequest);
        mitmServer.webSocketHandshakeHandler(this::routeWebSocket);
        return listenOrClose(mitmServer, mitmServer.listen());
    }

    /** The plain-HTTP health server, fresh on each bind as {@link #bindMitmServer} is. */
    private int bindHealthServer() throws Exception {
        healthHttpServer = vertx.createHttpServer().requestHandler(this::routeHealth);
        return listenOrClose(healthHttpServer, healthHttpServer.listen(requestedHealthPort, healthBindAddress));
    }

    /** The bound port; a server whose listen failed is closed, since each attempt makes a new one. */
    private static int listenOrClose(HttpServer server, io.vertx.core.Future<HttpServer> listening) throws Exception {
        try {
            return listening.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS).actualPort();
        } catch (Exception e) {
            // Not waited for: a failed listen holds no port, and one that timed out may still bind
            // later, which only this close releases, whenever it completes
            server.close();
            throw e;
        }
    }

    public void stop() {
        // First, so a start() still binding never gets ready (see lifecycleLock).
        boolean again;
        synchronized (lifecycleLock) {
            again = stopping;
            stopping = true;
        }
        if (again) {
            // Once is enough: a stop after an earlier one, such as the shutdown hook's after an
            // exit for a moved gateway, finds Vert.x closed, where closing the listeners again
            // never completes, so it would wait out the whole budget (#3425)
            awaitStopped();
            return;
        }
        ProxyLog.info("Stopping proxy");
        try {
            stopStep("Cache statistics", artifactCache::logCacheStats);
            var deadline = stopDeadline();
            // The upstream clients close beside the MITM listener; the health listener closes once
            // the MITM port is free, since a new proxy waits only while the health port answers (#1219)
            var mitm = mitmServer;
            var mitmClosing = mitm == null ? null : closing(mitm);
            var clientsClosing = new java.util.LinkedHashMap<String, Future<Void>>();
            stopStep("Upstream clients", () -> clientsClosing.putAll(upstream.closeClients()));
            if (mitmClosing != null) awaitClose("MITM listener", mitmClosing, deadline);
            clientsClosing.forEach((what, closing) -> awaitClose(what, closing, deadline));
            var bridge = mcpBridge;
            if (bridge != null) stopStep("MCP bridge", bridge::stop);
            var workshop = workshopBridge;
            if (workshop != null) stopStep("Workshop bridge", workshop::stop);
            stopStep("Host route relay", hostRouteRelay::stop);
            stopStep("Host port relay", hostPortRelay::stop);
            var rex = rexBridge;
            if (rex != null) stopStep("Rex bridge", rex::stop);
            stopStep("Event log", () -> apiActivity.closeEvents(deadline));
            awaitClose("Health listener", healthHttpServer, healthDeadline(deadline));
        } finally {
            // Guarantee stopLatch is always counted down, even if an unexpected exception occurs
            stopLatch.countDown();
        }
    }

    /** Waits, for at most the stop's own budget, until the stop under way has closed what it could. */
    private void awaitStopped() {
        try {
            stopLatch.await(stopBudgetMillis + healthCloseFloorMillis, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** {@code EADDRINUSE}: 98 on Linux, 48 on macOS and the BSDs. */
    private static final int EADDRINUSE = Platform.isMacOS() ? 48 : 98;
    /** {@code ECONNRESET}: 104 on Linux, 54 on macOS. */
    static final int ECONNRESET = Platform.isMacOS() ? 54 : 104;
    /** {@code EPIPE}: 32 on Linux and macOS. */
    static final int EPIPE = 32;

    /**
     * Whether a bind failed because the port is in use. Java NIO says so with a
     * {@link java.net.BindException}; Netty's native transports, which the proxy runs on
     * (#475), with their own {@code NativeIoException} carrying the negated errno.
     */
    private static boolean isBindException(Throwable e) {
        Throwable cause = e;
        while (cause != null) {
            if (cause instanceof java.net.BindException) return true;
            if (cause instanceof io.netty.channel.unix.Errors.NativeIoException nativeError
                    && nativeError.expectedErr() == -EADDRINUSE) return true;
            cause = cause.getCause();
        }
        return false;
    }

    /**
     * Whether a server-level exception is an expected connection teardown rather
     * than a real fault. Containers close connections abruptly (RST, half-close,
     * TLS abort) on process exit or timeout, which Netty surfaces here as an
     * {@link java.io.IOException} saying "Connection reset" or "Broken pipe" (a
     * {@link java.net.SocketException} on NIO; on epoll a {@code NativeIoException}, matched by
     * its errno, #475) or a closed-channel error. These carry no useful stack trace.
     */
    static boolean isBenignConnectionError(Throwable err) {
        Throwable cause = err;
        while (cause != null) {
            if (cause instanceof java.nio.channels.ClosedChannelException) return true;
            // On epoll the message is strerror's, which a non-English locale translates:
            // match the errno instead (#475).
            if (cause instanceof io.netty.channel.unix.Errors.NativeIoException nativeError
                    && (nativeError.expectedErr() == -ECONNRESET || nativeError.expectedErr() == -EPIPE)) {
                return true;
            }
            var msg = cause.getMessage();
            if (msg != null) {
                var m = msg.toLowerCase(java.util.Locale.ROOT);
                if (cause instanceof java.io.IOException) {
                    if (m.contains("connection reset") || m.contains("broken pipe")) {
                        return true;
                    }
                }
                // Vert.x wraps transport errors in VertxException (not IOException)
                // when a WebSocket operation hits a closed connection.
                if (m.contains("connection was closed")
                        || m.contains("connection or outbound has closed")) {
                    return true;
                }
                // InterceptedCertOptions refusing a handshake (off-domain or missing SNI):
                // it has already logged the name and why.
                if (cause instanceof javax.net.ssl.SSLHandshakeException
                        && m.contains("no available authentication scheme")) {
                    return true;
                }
            }
            cause = cause.getCause();
        }
        return false;
    }

    /** TLS alerts a client sends when it refuses the certificate it was shown. */
    private static final Set<String> CERTIFICATE_REJECTION_ALERTS = Set.of(
            "bad_certificate", "unknown_ca", "certificate_unknown", "certificate_expired",
            "unsupported_certificate", "certificate_revoked");

    private static final Pattern RECEIVED_ALERT = Pattern.compile("Received fatal alert: (\\w+)");

    /**
     * The alert name when {@code err} is a client refusing the proxy's certificate
     * (e.g. {@code bad_certificate}, which Go sends for an unknown CA), otherwise null.
     */
    static String certificateRejection(Throwable err) {
        for (var cause = err; cause != null; cause = cause.getCause()) {
            if (cause instanceof javax.net.ssl.SSLHandshakeException && cause.getMessage() != null) {
                var m = RECEIVED_ALERT.matcher(cause.getMessage());
                if (m.find() && CERTIFICATE_REJECTION_ALERTS.contains(m.group(1))) return m.group(1);
            }
        }
        return null;
    }

    // --- Request routing ---

    private void routeRequest(HttpServerRequest clientReq) {
        // When the client last heard from us, for waits that must end before its idle timeout
        var started = upstream.clock.nanoTime();
        try {
            var domain = extractDomain(clientReq);
            var host = CallerCheck.hostOf(clientReq);
            var sni = CallerCheck.sniOf(clientReq);
            var address = sourceAddressOf(clientReq);
            // Before callerAt, which may start a listing for this request: that one counts as fresh
            var arrived = listingOnArrival();
            var caller = callerAt(address);
            var routes = configState.hostRoutes();
            // The route, decided once: which branch authorizes also decides how the flow is counted
            var hostRoute = domain != null
                    && (HostRouteRelay.claims(routes, host, sni) || HostRouteRelay.claimsName(routes, domain));
            // By its name as extractDomain reads it too: a Host whose port Vert.x cannot parse has
            // no authority, and isx mcp then answers it 421 rather than it being relayed
            var mcp = McpBridge.claims(host, sni) || ProxyConfig.MCP_DOMAIN.equals(domain);
            var artifactCacheHandler = domain == null || hostRoute || mcp ? null : artifactCache.cacheHandler(domain, started);
            var confirmedCacheRoute = domain != null && !hostRoute && !mcp && artifactCacheHandler == null
                    && confirmedCache.handles(domain);
            var cached = artifactCacheHandler != null || confirmedCacheRoute;
            var authorizes = domain != null && !hostRoute && !mcp && !cached && isInterceptedDomain(domain);
            // Secret alone for a host route or isx mcp, proof alone for an intercepted domain
            var byTokenAlone = caller == null
                    && proofIdentifiesCaller(clientReq.remoteAddress(), clientReq.localAddress());
            var byProofAlone = authorizes && byTokenAlone;
            // A caller only its proof or secret can name is counted once that has been checked
            var chatGptRoute = domain != null && !hostRoute && !mcp && chatGpt.handles(domain);
            var googleAuthRoute = domain != null && !hostRoute && !mcp && !chatGptRoute && googleAuth.handles(domain);
            // isx mcp's, whichever name claimed it: one claimed by its TLS name alone ends in a 421
            var counted = mcp ? ProxyConfig.MCP_DOMAIN : domain;
            var flow = countTraffic(clientReq, byTokenAlone && (authorizes || hostRoute || mcp || chatGptRoute || googleAuthRoute)
                    ? apiActivity.proofFlow(trafficDomain(counted)) : trafficFlow(caller, counted));
            if (domain == null && !mcp) {
                sendError(clientReq.response(), 502, "Unknown domain");
                return;
            }
            // Before every route that relays; host routes and isx mcp judge the target themselves
            if (!hostRoute && !mcp && CallerCheck.targetsAnotherHost(clientReq.uri(), domain)) {
                ProxyLog.warn("Refusing request to " + domain + " for " + describeCaller(address)
                        + ": its target names another host");
                CallerCheck.refuse(clientReq, 400, "the request's target names a host other than " + domain);
                return;
            }

            if (hostRoute) {
                // First, by Host or SNI: neither half of a route's connection reaches credentials
                hostRouteRelay.handle(clientReq, address, byTokenAlone, routes, identified -> begin(flow, identified));
            } else if (mcp) {
                // Answered here, never relayed: it names no host outside this machine. Checked
                // by Host or SNI before provider routes so a mismatched SNI cannot reach them.
                // Each route has its bridge, whose own stamp admits a caller (#3337)
                var bridge = McpBridge.WORKSHOP_PATH.equals(clientReq.path()) ? workshopBridge : mcpBridge;
                bridge.handle(clientReq, address, byTokenAlone, identified -> begin(flow, identified));
            } else if (chatGptRoute) {
                // ChatGPT's own route (#1332): it identifies its caller by address and proof itself, by proof alone on macOS (#2497)
                // On macOS its flow is the instance's the proof names, counted once it does
                chatGpt.handle(clientReq, domain, address, byTokenAlone, identified -> begin(flow, identified), started);
            } else if (googleAuthRoute) {
                // Google sign-ins (#2443): likewise, by address and the digest a placeholder carries;
                // on macOS its flow is the instance's the proof names, counted once it does
                googleAuth.handle(clientReq, domain, address, byTokenAlone, identified -> begin(flow, identified), started);
            } else if (cached) {
                if (hasBody(clientReq)) {
                    // An upload or a query (npm audit, a registry push): never from a cache, keyed by
                    // path alone, and relayed now, since a cache handler waits before it relays (#1164)
                    relayRequest(clientReq, domain, started);
                } else if (artifactCacheHandler != null) {
                    artifactCacheHandler.accept(clientReq);
                } else {
                    confirmedCache.handle(clientReq, started, domain);
                }
            } else if (authorizes) {
                clientReq.pause();
                var state = configState;
                authorize(state, domain, address, byProofAlone, clientReq.headers(), arrived).onComplete(result -> {
                    var proven = result.succeeded() ? result.result() : null;
                    begin(flow, proven == null ? caller : proven.caller());
                    if (proven == null) {
                        handleApiRequest(clientReq, passthroughContext(domain, caller, flow), started);
                    } else {
                        serveProvenRequest(state, clientReq, domain, proven, flow, started);
                    }
                });
            } else if (isUnderInterceptedDomain(domain)) {
                // Subdomain of an intercepted domain (e.g. cdn01.quay.io) reached us
                // via dnsmasq wildcard — relay transparently without auth injection.
                relayRequest(clientReq, domain, started);
            } else {
                ProxyLog.warn("Refusing request to " + domain + " for " + describeCaller(address)
                        + ": not under any intercepted domain");
                CallerCheck.refuse(clientReq, 421, "not an intercepted domain: " + domain);
            }
        } catch (Exception e) {
            var domain = extractDomain(clientReq);
            var path = clientReq.path();
            ProxyLog.trace("Unexpected error handling request to " + domain + path + ": " + e.getMessage(), e);
            sendError(clientReq.response(), 502, "Internal proxy error");
        }
    }

    private void serveProvenRequest(ConfigState state, HttpServerRequest clientReq, String domain,
                                     Proof proof, ApiActivity.Flow flow, long started) {
        try {
            var ctx = contextFor(state, domain, proof.caller(), proof.namespaces(), flow);
            var credential = privateRepositoryCredential(clientReq, ctx);
            var taken = credential == null ? null : artifactCache.privateTarget(clientReq, domain, credential);
            if (taken != null) {
                // Paused for authorize; a GET with no body, as every cache handler sees it
                clientReq.resume();
                artifactCache.servePrivate(clientReq, started, domain, taken);
                return;
            }
            handleApiRequest(clientReq, ctx, started);
        } catch (dev.incusspawn.config.AccountSelection.SignInAccountException e) {
            ProxyLog.warn("Refusing " + domain + " for " + describe(proof.caller()) + refusal(e));
            refuseAsApi(clientReq, 403, "PERMISSION_DENIED", e.getMessage());
        } catch (dev.incusspawn.config.AccountResolver.UnknownAccountException
                 | dev.incusspawn.config.AccountSelection.UnservableAccountException e) {
            ProxyLog.warn("Refusing " + domain + " for " + describe(proof.caller()) + refusal(e));
            CallerCheck.refuse(clientReq, 502, e.getMessage());
        } catch (RuntimeException e) {
            ProxyLog.error("Refusing " + domain + " for " + describe(proof.caller()) + refusal(e));
            CallerCheck.refuse(clientReq, 502, "Internal proxy error");
        }
    }

    /**
     * Refuses a request in the error shape the model APIs share ({@code error.message}, with
     * Google's {@code code} and {@code status}), so the tool that sent it shows the reason rather
     * than a bare status. Nothing was sent upstream.
     */
    private static void refuseAsApi(HttpServerRequest req, int status, String reason, String message) {
        req.resume();
        var resp = req.response();
        if (resp.ended() || resp.closed()) return;
        var body = io.hyperfoil.tools.jjq.value.JqObject.builder(1).put("error",
                io.hyperfoil.tools.jjq.value.JqObject.builder(3)
                        .put("code", status).put("message", message).put("status", reason).build()).build();
        try {
            resp.setStatusCode(status).putHeader("Content-Type", "application/json; charset=utf-8")
                    .end(io.hyperfoil.tools.jjq.value.JqValues.toPrettyJsonString(body) + "\n");
        } catch (IllegalStateException ignored) {
            // the client went away meanwhile
        }
    }

    /**
     * The credential a proven request to a private Maven repository (#2312) would be sent with, for
     * the cache to send in its place, or null when the cache does not take the request: it has a
     * body, no private repository holds its path, or it did not prove the namespace the repository
     * names. Only the entry the relay would inject, of that namespace, and never an inherited one,
     * whose real credential is the parent's to send.
     */
    private ArtifactCacheHandler.Credential privateRepositoryCredential(HttpServerRequest clientReq, RequestContext ctx) {
        var domain = ctx.domain();
        var repository = artifactCache.privateRepository(domain, clientReq.path());
        if (repository == null || hasBody(clientReq)) return null;
        var namespace = repository.credentials();
        if (!ctx.proven().contains(namespace) || ctx.creds().inheritedNamespaces().contains(namespace)) return null;
        var tp = findToolProxy(ctx.routing(), domain, clientReq.uri());
        if (tp == null || !tp.namespaces().contains(namespace) || !ctx.proves(tp)) return null;
        var header = tp.headerName();
        var value = tp.computeHeaderValue();
        return header == null || value == null || value.isBlank() ? null
                : new ArtifactCacheHandler.Credential(namespace, header, value);
    }

    private final WarningWindow refusedProofWarnings = new WarningWindow();
    private final java.util.concurrent.atomic.AtomicLong refusedInjections = new java.util.concurrent.atomic.AtomicLong();
    /** Claimed proofs refused after a check, and from an address no instance has, for {@code /activity} (#1586). */
    private final java.util.concurrent.atomic.AtomicLong refusedProofs = new java.util.concurrent.atomic.AtomicLong();
    private final java.util.concurrent.atomic.AtomicLong refusedAddressMisses = new java.util.concurrent.atomic.AtomicLong();
    /** Epoch millis of the last of {@link #refusedAddressMisses}, 0 before one. */
    private final java.util.concurrent.atomic.AtomicLong lastAddressMissAt = new java.util.concurrent.atomic.AtomicLong();

    /**
     * The only entry to account-dependent handling, shared by HTTP and WebSockets. Every proof
     * the request carries for the domain must verify, but it need not carry one for every
     * namespace there: injection then checks the entry it selects against those it proved
     * ({@link RequestContext#proves}), so tools sharing a domain under different path scopes
     * each need only their own (#1423). Claude's domains still need all of theirs.
     */
    private Future<Proof> authorize(ConfigState state, String domain, String address, boolean byProofAlone,
                                    io.vertx.core.MultiMap headers, long arrived) {
        var registry = instanceRegistry;
        var presented = state.proofCarriers().read(domain, headers::getAll);
        var digests = presented.digests();
        if (digests.isEmpty()) return Future.succeededFuture(null);
        Map<String, List<String>> offered;
        boolean anyEmpty = false;
        if (ANTHROPIC_DOMAINS.contains(domain)) {
            offered = digests;
            for (var list : digests.values()) {
                if (list.isEmpty()) {
                    anyEmpty = true;
                    break;
                }
            }
        } else {
            boolean hasEmpty = false;
            for (var list : digests.values()) {
                if (list.isEmpty()) {
                    hasEmpty = true;
                    break;
                }
            }
            if (!hasEmpty) {
                offered = digests;
            } else {
                var filtered = new java.util.LinkedHashMap<String, List<String>>();
                for (var e : digests.entrySet()) {
                    if (!e.getValue().isEmpty()) filtered.put(e.getKey(), e.getValue());
                }
                offered = filtered;
            }
        }
        if (registry == null || offered.isEmpty() || anyEmpty) {
            // Nothing here refreshes: an address a stale listing does not have may be one it has not caught up with
            var maybeBehind = registry != null && registry.isStale() && !byProofAlone && registry.lookup(address) == null;
            refusedProof(address, byProofAlone, presented, registry != null && !maybeBehind);
            return Future.succeededFuture(null);
        }
        var caller = provenNow(registry, address, byProofAlone, offered);
        if (caller != null) return Future.succeededFuture(new Proof(caller, offered.keySet()));
        var wanted = arrived > 0 ? arrived : registry.nextListing();
        var deadline = upstream.clock.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
                InstanceRegistry.MISS_REFRESH_INTERVAL_MS + CallerCheck.REFRESH_WAIT_MILLIS);
        return awaitListing(registry, wanted, deadline, () -> provenNow(registry, address, byProofAlone, offered) != null)
                .map(done -> provenOrWarn(registry, address, byProofAlone, presented, offered, wanted))
                .recover(error -> {
                    // The wait itself failed: the snapshot may lack the caller's proofs
                    refusedProof(address, byProofAlone, presented, false);
                    return Future.succeededFuture(null);
                });
    }

    /** The caller the snapshot proves, or null: never from a stale one, which may hold a revoked proof. */
    private static InstanceRegistry.Caller provenNow(InstanceRegistry registry, String address, boolean byProofAlone,
                                                     Map<String, List<String>> offered) {
        return registry.isStale() ? null : registry.prove(address, offered, byProofAlone);
    }

    /**
     * Completes once the snapshot answers a request whose proof it did not know: {@code proven}
     * holds, a listing numbered {@code wanted} or later has ended, or {@code deadline} has passed.
     * {@code wanted} is the number the request took when it arrived ({@link #listingOnArrival}): a
     * listing numbered that or later started after the request did. Taken then, not here, since
     * {@link #callerAt} starts a listing for a stale snapshot first, and a number taken after that
     * would wait it out and list a second time.
     *
     * <p>A listing already under way may predate the proof, but most often it does prove the
     * caller, so it is waited for first and another is asked for only when it did not, no sooner
     * than the interval between two listings. The requests share the listings and their one worker
     * job ({@link ListingWait}), including requests on different event loops, but never a
     * deadline: one that runs out refuses only its own request.
     */
    private Future<Void> awaitListing(InstanceRegistry registry, long wanted, long deadline,
                                      java.util.function.BooleanSupplier proven) {
        // Read before the check below: a listing that ends after it still counts as under way, and
        // the request looks again at once rather than after the interval between two listings
        var lastStarted = registry.nextListing() - 1;
        var underWay = !registry.listedFrom(lastStarted);
        if (registry.listedFrom(wanted) || proven.getAsBoolean()) return Future.succeededFuture();
        var left = java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline - upstream.clock.nanoTime());
        if (left <= 0) return Future.succeededFuture();
        if (!underWay) {
            var delay = registry.missRefreshDelayMillis();
            if (delay >= left) return Future.succeededFuture();
            if (delay > 0) {
                var due = io.vertx.core.Promise.<Void>promise();
                upstream.clock.setListingWait(vertx, delay, ignored -> due.complete());
                return due.future().compose(done -> awaitListing(registry, wanted, deadline, proven));
            }
        }
        var next = underWay ? Math.min(lastStarted, wanted) : wanted;
        // Not listed: the deadline passed, or the job could not run (Vert.x closing) and never will
        return ListingWait.from(vertx, upstream.clock, registry, next, left).compose(done ->
                registry.listedFrom(next) ? awaitListing(registry, wanted, deadline, proven) : Future.succeededFuture());
    }

    /**
     * A refusal counts on {@code /activity} only when a listing numbered {@code wanted} or later
     * has ended: at its deadline a request is refused by a snapshot that may lack its new proof.
     */
    private Proof provenOrWarn(InstanceRegistry registry, String address, boolean byProofAlone,
                               ProofCarriers.Presented presented, Map<String, List<String>> offered, long wanted) {
        // Before the check: a listing that ends after it did not answer this request
        var current = registry.listedFrom(wanted) && !registry.isStale();
        var caller = provenNow(registry, address, byProofAlone, offered);
        if (caller == null) {
            refusedProof(address, byProofAlone, presented, current);
            return null;
        }
        return new Proof(caller, offered.keySet());
    }

    /**
     * Whether {@code entry} may be injected into {@code ctx}'s request: only when it proved the
     * entry's own namespaces. Otherwise the request is relayed with its own authentication, as
     * for a missing proof: another namespace's proof never spends this one's credential.
     */
    private boolean provesOrWarn(RequestContext ctx, ResolvedToolProxy entry) {
        if (ctx.proves(entry)) return true;
        refusedInjections.incrementAndGet();
        var caller = ctx.caller() == null ? "an unknown caller" : "instance '" + ctx.caller().accounts().instanceName() + "'";
        if (refusedProofWarnings.shouldLog(caller + ":" + entry.toolName(), System.nanoTime())) {
            ProxyLog.warn(entry.namespaces().isEmpty()
                    ? "Tool '" + entry.toolName() + "' references no configuration on " + ctx.domain()
                            + ", so no proof can authorize its credential; relaying unchanged for " + caller + "."
                    : "Credential proof for tool '" + entry.toolName() + "' (" + String.join(", ", entry.namespaces())
                            + ") missing from " + caller + " on " + ctx.domain() + "; relaying unchanged."
                            + " Send that tool's credential variable with the requests it serves;"
                            + " a tool without proxy.placeholders cannot.");
        }
        return false;
    }

    /**
     * Counts a refused proof, and warns once a window. Which warning says whose problem it is: a
     * proof from an address that is no known instance was never checked, and nothing inside an
     * instance fixes that; one that was checked and does not match is the instance's to renew.
     * {@code /activity} counts the two apart (#1586), but neither when the refusal came from a
     * snapshot that may lack the caller's proofs: not {@code current} (no registry, a wait
     * that ended with no listing started since the request arrived, or the snapshot was stale), or
     * the last listing failed, which {@code registry_stale} says.
     * Such a refusal is no instance's to renew.
     */
    private void refusedProof(String address, boolean byProofAlone, ProofCarriers.Presented presented, boolean current) {
        refusedInjections.incrementAndGet();
        if (!presented.claimsProof()) return;
        var registry = instanceRegistry;
        var unchecked = !byProofAlone && (registry == null || registry.lookup(address) == null);
        if (current && registry != null && !registry.listingUnavailable()) {
            if (unchecked) {
                refusedAddressMisses.incrementAndGet();
                lastAddressMissAt.set(System.currentTimeMillis());
            } else {
                refusedProofs.incrementAndGet();
            }
        }
        var namespaces = presented.digests().keySet();
        // On macOS every instance shares the VM's address: one's refusal must not silence another's
        var key = address + ":" + namespaces + (byProofAlone ? ":" + presented.digests().hashCode() : "");
        if (refusedProofWarnings.shouldLog(key, System.nanoTime())) {
            ProxyLog.warn("Credential proof refused for " + describeCaller(address) + " ("
                    + String.join(", ", namespaces) + "); relaying unchanged. " + (unchecked
                    ? "That address is no instance the proxy knows, so the proof was not checked."
                            + " Host-side traffic must bring its own credentials; an instance's traffic arriving"
                            + " from another address is the proxy's problem, which isx doctor inside it cannot fix."
                    : "It matches no current proof. Open a new login shell;"
                            + " if needed, run isx shell on the host, then isx doctor inside the instance."
                            + " Old API-key Claude images may need rebuilding."));
        }
    }

    /**
     * Counts a request in {@link #apiActivity}'s traffic (#935), ending it however its response
     * finishes. Not by the response's end and close handlers: the relay, the cache and
     * {@link #beginModelCall} each set their own, and a handler set later replaces the earlier.
     * An HTTP/1.1 connection answers one request at a time, so its close ends this one.
     */
    private ApiActivity.Flow countTraffic(HttpServerRequest clientReq, ApiActivity.Flow flow) {
        var resp = clientReq.response();
        var conn = clientReq.connection();
        io.vertx.core.Handler<Void> ended = v -> flow.end(clientReq.bytesRead(), resp.bytesWritten());
        resp.bodyEndHandler(v -> {
            ended.handle(null);
            conn.closeHandler(null);
        });
        conn.closeHandler(ended);
        return flow;
    }

    /** A request or WebSocket to {@code domain} begins, from {@code caller} (null: no known instance). */
    private ApiActivity.Flow trafficFlow(InstanceRegistry.Caller caller, String domain) {
        return begin(apiActivity.pendingFlow(trafficDomain(domain)), caller);
    }

    private String trafficDomain(String domain) {
        return ApiActivity.trafficDomain(domain, configState.routing().allInterceptedDomains());
    }

    /** Counts a pending {@code flow} as {@code caller}'s, null for no known instance; a begun one stays as it is. */
    private static ApiActivity.Flow begin(ApiActivity.Flow flow, InstanceRegistry.Caller caller) {
        if (caller == null) flow.begin(null, null, 0);
        else flow.begin(caller.accounts().instanceName(), caller.incarnation(), caller.view());
        return flow;
    }

    /**
     * Whether a caller whose address is no known instance may be identified by its credential
     * proof alone (#1582), or for {@code isx mcp} and host routes by its per-start secret alone
     * (#1583): on macOS, where every container arrives from the VM's address, so the address
     * identifies nothing, and never for the host's own traffic. Linux keeps the address check.
     * Overridable for tests, which cannot send from an address that is not the host's.
     */
    java.util.function.BiPredicate<String, String> proofIdentifies =
            (remote, local) -> proofMayIdentify(dev.incusspawn.Platform.isMacOS(), remote, local);

    static boolean proofMayIdentify(boolean macOS, String remote, String local) {
        return macOS && remote != null && !isHostCaller(remote, local);
    }

    private boolean proofIdentifiesCaller(io.vertx.core.net.SocketAddress remote, io.vertx.core.net.SocketAddress local) {
        return proofIdentifies.test(hostAddressOf(remote), hostAddressOf(local));
    }

    private static String hostAddressOf(io.vertx.core.net.SocketAddress address) {
        return address == null ? null : address.hostAddress();
    }

    /**
     * The address the request came from. iptables REDIRECT preserves the container's source
     * address, so on the bridge this is the instance's own static IP. Not on macOS, where it is
     * the VM's ({@link #proofMayIdentify}).
     */
    private static String sourceAddressOf(HttpServerRequest req) {
        return hostAddressOf(req.remoteAddress());
    }

    private static String sourceAddressOf(ServerWebSocketHandshake ws) {
        return hostAddressOf(ws.remoteAddress());
    }

    /** Name a caller {@link #authorize} identified, for a log line. */
    private static String describe(InstanceRegistry.Caller caller) {
        return "instance '" + caller.accounts().instanceName() + "'";
    }

    /** Name {@code caller} if known, else whoever is at {@code sourceAddress}. */
    private String describe(InstanceRegistry.Caller caller, String sourceAddress) {
        return caller != null ? describe(caller) : describeCaller(sourceAddress);
    }

    /** Name the caller for a log line: the instance if the registry knows it, else its address. */
    String describeCaller(String sourceAddress) {
        var registry = instanceRegistry;
        var instance = registry == null ? null : registry.lookup(sourceAddress);
        if (instance != null) return "instance '" + instance.instanceName() + "'";
        return sourceAddress == null ? "an unknown caller" : "caller " + sourceAddress;
    }

    private String extractDomain(HttpServerRequest req) {
        return CallerCheck.domainOf(req);
    }

    // --- WebSocket passthrough ---

    /**
     * Decides the handshake once the caller's account is resolved, and dials upstream only once
     * Netty has accepted it. Every path must {@code accept()} or {@code reject()}: Vert.x 5 leaves
     * an undecided handshake (one whose handler threw, say) hanging until the MITM server's idle
     * timeout, where Vert.x 4 completed it when the handler returned.
     */
    private void routeWebSocket(ServerWebSocketHandshake handshake) {
        var status = Promise.<Integer>promise();
        var flowRef = new AtomicReference<ApiActivity.Flow>();
        var context = new AtomicReference<RequestContext>();
        // Who authorize found: on macOS the proof's instance, which the address does not name
        var who = new AtomicReference<InstanceRegistry.Caller>();
        var address = sourceAddressOf(handshake);
        var domainRef = new AtomicReference<String>();
        status.future().onComplete(decided -> {
            var flow = flowRef.get();
            int code = decided.succeeded() ? decided.result() : 502;
            if (code != 101) {
                // Ended first: a reject() that throws must not leave the instance counted busy
                if (flow != null) flow.end();
                handshake.reject(code);
                return;
            }
            // accept() fails when Netty refuses the handshake (Vert.x has then answered 400) or the
            // 101 cannot be written because the client left. Nothing of ours is allocated yet.
            handshake.accept().onComplete(accepted -> {
                if (accepted.failed()) {
                    if (ProxyLog.isDebugEnabled()) {
                        ProxyLog.debug("WebSocket handshake to " + domainRef.get() + " failed for "
                                + describe(who.get(), address) + ": " + accepted.cause());
                    }
                    flow.end();
                    return;
                }
                var clientWs = accepted.result();
                // First thing: an accepted ServerWebSocket starts flowing, and a frame delivered
                // before the relay is wired would be dropped. Vert.x 4 handed us the socket before
                // writing the 101, so pausing anywhere in the handler was early enough; Vert.x 5
                // hands it over only once accept() completes. When the 101 is written at once, as
                // it is in practice, that is the same event-loop turn as the accept, so no read
                // comes before this. Should the write complete later, Vert.x completes the future
                // in a queued task and a read could slip in first; there is no API to pause before
                // accept(), so that window is Vert.x's to close. A frame pipelined with the upgrade
                // request itself fails accept() in Vert.x 5.2.3, so it never gets here (RFC 6455
                // 4.1 forbids sending one).
                clientWs.pause();
                clientWs.closeHandler(v -> flow.end());
                try {
                    var ctx = context.get();
                    handleWebSocketUpgrade(clientWs, ctx.domain(), flow, options -> {
                        injectWebSocketAuth(options, ctx);
                        presentInheritedProofs(options.getHeaders(), ctx);
                    }, upstreamRefused -> {});
                } catch (RuntimeException e) {
                    ProxyLog.error("WebSocket relay setup failed for " + domainRef.get() + " for "
                            + describe(who.get(), address) + refusal(e));
                    if (!clientWs.isClosed()) clientWs.close((short) 1011, "Proxy error");
                    flow.end();
                }
            });
        });
        int decidedStatus = 0;
        try {
            var host = handshake.headers().get("Host");
            var colon = host == null ? -1 : host.indexOf(':');
            var domain = CallerCheck.hostName(colon > 0 ? host.substring(0, colon) : host);
            domainRef.set(domain);
            var arrived = listingOnArrival();
            var caller = callerAt(address);
            var mcp = McpBridge.claims(handshake) || ProxyConfig.MCP_DOMAIN.equals(domain);
            var routes = configState.hostRoutes();
            var hostOrMcp = mcp || HostRouteRelay.claims(routes, handshake) || HostRouteRelay.claimsName(routes, domain);
            var strayTarget = !hostOrMcp && domain != null && CallerCheck.targetsAnotherHost(handshake.uri(), domain);
            if (!strayTarget && !hostOrMcp && domain != null && chatGpt.handles(domain)) {
                // ChatGPT's own route (#1332): it rejects a claimed handshake itself, or relays it
                var byProof = caller == null && proofIdentifiesCaller(handshake.remoteAddress(), handshake.localAddress());
                var chatGptFlow = byProof ? apiActivity.proofFlow(trafficDomain(domain)) : trafficFlow(caller, domain);
                var accepted = false;
                try {
                    accepted = chatGpt.handleWebSocket(handshake, domain, address, byProof,
                            identified -> begin(chatGptFlow, identified), chatGptFlow);
                } catch (RuntimeException e) {
                    // Handled here, not below: the route may have decided the handshake already
                    ProxyLog.error("Refusing WebSocket to " + domain + " for " + describeCaller(address) + refusal(e));
                    rejectIfUndecided(handshake, 502);
                } finally {
                    // Until the handshake's outcome takes the flow over, every way out ends it
                    if (!accepted) chatGptFlow.end();
                }
                return;
            }
            if (strayTarget) {
                // As routeRequest refuses it: relayed, it would reach a host the proxy never judged
                ProxyLog.warn("Refusing WebSocket to " + domain + " for " + describeCaller(address)
                        + ": its target names another host");
                flowRef.set(trafficFlow(caller, domain));
                decidedStatus = 400;
            } else if (!hostOrMcp && domain != null && googleAuth.handles(domain)) {
                // Google sign-ins (#2443) are served over HTTP alone, and agy opens no WebSocket:
                // relayed, one could carry a look-alike anywhere, in its query as in a header.
                // Counted as its caller's, as every other refused handshake is
                flowRef.set(trafficFlow(caller, domain));
                decidedStatus = 403;
            } else {
                var authorizes = domain != null && !hostOrMcp && isInterceptedDomain(domain);
                var byProofAlone = authorizes && caller == null
                        && proofIdentifiesCaller(handshake.remoteAddress(), handshake.localAddress());
                // A caller only its proof can name is counted once authorize has checked it;
                // isx mcp's, whichever name claimed it, as routeRequest counts it
                var counted = mcp ? ProxyConfig.MCP_DOMAIN : domain;
                var flow = byProofAlone ? apiActivity.proofFlow(trafficDomain(counted)) : trafficFlow(caller, counted);
                flowRef.set(flow);
                if (domain == null) {
                    decidedStatus = 400;
                } else if (hostOrMcp) {
                    decidedStatus = 404;
                } else if (!authorizes) {
                    if (isUnderInterceptedDomain(domain)) {
                        // Subdomain of an intercepted domain: relay transparently
                        // without authorization or auth injection, matching routeRequest.
                        who.set(caller);
                        context.set(passthroughContext(domain, caller, flow));
                        decidedStatus = 101;
                    } else {
                        ProxyLog.warn("Refusing WebSocket to " + domain + " for " + describeCaller(address)
                                + ": not under any intercepted domain");
                        decidedStatus = 421;
                    }
                } else {
                    var state = configState;
                    authorize(state, domain, address, byProofAlone, handshake.headers(), arrived).onComplete(result -> {
                        int decided;
                        try {
                            var proven = result.succeeded() ? result.result() : null;
                            who.set(proven == null ? caller : proven.caller());
                            begin(flow, who.get());
                            context.set(proven == null ? passthroughContext(domain, caller, flow)
                                    : contextFor(state, domain, proven.caller(), proven.namespaces(), flow));
                            decided = 101;
                        } catch (dev.incusspawn.config.AccountSelection.SignInAccountException e) {
                            ProxyLog.warn("Refusing WebSocket to " + domain + " for " + describe(who.get(), address) + refusal(e));
                            decided = 403;
                        } catch (dev.incusspawn.config.AccountResolver.UnknownAccountException
                                 | dev.incusspawn.config.AccountSelection.UnservableAccountException e) {
                            ProxyLog.warn("Refusing WebSocket to " + domain + " for " + describe(who.get(), address) + refusal(e));
                            decided = 502;
                        } catch (RuntimeException e) {
                            ProxyLog.error("Refusing WebSocket to " + domain + " for " + describe(who.get(), address) + refusal(e));
                            decided = 502;
                        }
                        // Outside the try: completing runs accept() or reject() here, and what they
                        // throw is no refusal of ours
                        status.tryComplete(decided);
                    });
                }
            }
        } catch (RuntimeException e) {
            ProxyLog.error("Refusing WebSocket to " + domainRef.get() + " for " + describeCaller(address) + refusal(e));
            decidedStatus = 502;
        }
        if (decidedStatus != 0) status.tryComplete(decidedStatus);
    }

    /** Rejects {@code handshake} with {@code status} unless it was accepted or rejected already. */
    static void rejectIfUndecided(ServerWebSocketHandshake handshake, int status) {
        try {
            handshake.reject(status);
        } catch (IllegalStateException alreadyDecided) {
            // Vert.x throws once a handshake is decided: its answer has gone out
        }
    }

    private static final ProxyCredentials EMPTY_CREDENTIALS =
            new ProxyCredentials("", "", false, "", "", List.of());
    private static final ToolProxyRouting EMPTY_ROUTING =
            buildRouting(List.of(), List.of(), false);

    private RequestContext passthroughContext(String domain, InstanceRegistry.Caller caller, ApiActivity.Flow flow) {
        return new RequestContext(domain, caller, EMPTY_CREDENTIALS,
                EMPTY_ROUTING, false, flow, null, Set.of(), null);
    }

    /**
     * Accepts the client's handshake and relays it upstream with whatever {@code auth} adds to
     * the upstream handshake, once it is known; a failed {@code auth} closes the socket before
     * anything is dialled. {@code upstreamRefused} hears the status upstream refused its
     * handshake with, if it did. Returns whether the handshake was accepted, so that its
     * outcome ends {@code flow}. ChatGPT's route (#1332) relays through here.
     */
    boolean relayWebSocketWith(ServerWebSocketHandshake handshake, String domain, ApiActivity.Flow flow,
                               Future<Consumer<WebSocketConnectOptions>> auth, IntConsumer upstreamRefused) {
        handshake.accept().onComplete(accepted -> {
            if (accepted.failed()) {
                if (ProxyLog.isDebugEnabled()) {
                    ProxyLog.debug("WebSocket handshake to " + domain + " failed: " + accepted.cause());
                }
                flow.end();
                return;
            }
            var clientWs = accepted.result();
            // First thing, as in routeWebSocket: the accepted socket starts flowing
            clientWs.pause();
            // Until the relay is up, and on its way to a failure; the relay's own replaces it
            clientWs.closeHandler(v -> flow.end());
            auth.onComplete(ar -> {
                try {
                    if (ar.failed()) throw new IllegalStateException(ar.cause().getMessage(), ar.cause());
                    handleWebSocketUpgrade(clientWs, domain, flow, ar.result(), upstreamRefused);
                } catch (RuntimeException e) {
                    // The 101 has gone out, so a refusal can only be a close
                    ProxyLog.warn("WebSocket relay setup failed (" + domain + "): " + e.getMessage());
                    if (!clientWs.isClosed()) clientWs.close((short) 1011, "Proxy error");
                    flow.end();
                }
            });
        });
        return true;
    }

    private void handleWebSocketUpgrade(ServerWebSocket clientWs, String domain, ApiActivity.Flow flow,
                                        Consumer<WebSocketConnectOptions> auth, IntConsumer upstreamRefused) {
        var wsOptions = new WebSocketConnectOptions()
                .setHost(domain)
                .setPort(upstreamWsPort)
                .setSsl(upstreamWsSsl)
                .setURI(clientWs.uri());

        for (var entry : clientWs.headers()) {
            var key = entry.getKey().toLowerCase(java.util.Locale.ROOT);
            if (!key.startsWith("sec-websocket") && !key.equals("connection")
                    && !key.equals("upgrade") && !key.equals("host")) {
                wsOptions.addHeader(entry.getKey(), entry.getValue());
            }
        }

        var protocols = clientWs.headers().get("Sec-WebSocket-Protocol");
        if (protocols != null && !protocols.isBlank()) {
            for (var p : protocols.split(",")) {
                wsOptions.addSubProtocol(p.trim());
            }
        }

        // The benchmark's loopback stub (ISX_BENCH_UPSTREAM). The HTTP clients dial it with the
        // real host in SNI and Host, but a WebSocket dials the host it names (WebSocketClient
        // reads setServer only when no host is set), so it names the stub's address, which the
        // stub's certificate carries; the Host header still names the real host. The one place
        // the dial names an address.
        var override = upstream.upstreamOverride(domain);
        if (override != null) {
            wsOptions.setHost(override.host()).setPort(override.port()).putHeader("Host", domain);
        }

        auth.accept(wsOptions);

        // The client socket stays paused (see routeWebSocket) until the upstream
        // connection is ready, so frames sent meanwhile are buffered, not dropped.
        //
        // Vert.x resolves the name again as it dials, on this event loop, with the JVM's blocking
        // resolver: a name that hangs there would stop every connection of the proxy. So the name
        // is looked up first, off the loop, and the dial finds the JVM's cached answer (Upstream.lookUp).
        // Unlike HTTP requests, WebSocketClient dials host:port and
        // reads setServer() only as a fallback when no host is set (Vert.x 5
        // WebSocketClientImpl.getHost/getPort), so it cannot pin the address the way
        // the HTTP path does; manual resolveHost() + setHost(ip) would break TLS SNI (the
        // benchmark override above is the exception: its stub expects that).
        // Uses wsUpstreamClient which has no read-idle timeout (WebSocket
        // sessions can be idle between prompts for minutes).
        var lookedUp = override != null ? Future.succeededFuture() : upstream.lookUp(domain).mapEmpty();
        lookedUp.compose(v -> connectUpstreamWebSocket(wsOptions)).onSuccess(upstreamWs -> {
            if (clientWs.isClosed()) {
                upstreamWs.close();
                return;
            }

            if (ProxyLog.isDebugEnabled()) {
                ProxyLog.debug("WebSocket connected: " + domain + clientWs.uri());
            }

            // Periodic pings on both legs to prevent idle timeouts.
            // Upstream pings prevent NAT/firewall timeouts during long AI
            // thinking phases; client pings prevent the MITM server's own
            // idle timeout (120s) from killing the connection when no data
            // flows on the client leg (e.g. while the model is reasoning).
            long keepaliveMillis = wsKeepaliveMillis;
            var keepaliveTimer = vertx.setPeriodic(keepaliveMillis, id -> {
                if (!upstreamWs.isClosed()) {
                    upstreamWs.writePing(Buffer.buffer(WS_KEEPALIVE_BYTES));
                }
                if (!clientWs.isClosed()) {
                    clientWs.writePing(Buffer.buffer(WS_KEEPALIVE_BYTES));
                }
            });

            relayFrames(clientWs, upstreamWs, flow::addRequestBytes);
            relayFrames(upstreamWs, clientWs, flow::addResponseBytes);

            clientWs.closeHandler(v -> {
                flow.end();
                vertx.cancelTimer(keepaliveTimer);
                if (!upstreamWs.isClosed()) {
                    var code = clientWs.closeStatusCode();
                    if (code != null) {
                        upstreamWs.close(code, clientWs.closeReason() != null ? clientWs.closeReason() : "");
                    } else {
                        upstreamWs.close();
                    }
                }
            });
            upstreamWs.closeHandler(v -> {
                vertx.cancelTimer(keepaliveTimer);
                if (!clientWs.isClosed()) {
                    var code = upstreamWs.closeStatusCode();
                    if (code != null) {
                        clientWs.close(code, upstreamWs.closeReason() != null ? upstreamWs.closeReason() : "");
                    } else {
                        clientWs.close();
                    }
                }
            });

            clientWs.exceptionHandler(err -> {
                vertx.cancelTimer(keepaliveTimer);
                if (!isBenignConnectionError(err)) {
                    ProxyLog.trace("WebSocket client error (" + domain + "): " + err.getMessage());
                }
                if (!upstreamWs.isClosed()) upstreamWs.close();
            });
            upstreamWs.exceptionHandler(err -> {
                vertx.cancelTimer(keepaliveTimer);
                if (!isBenignConnectionError(err)) {
                    ProxyLog.trace("WebSocket upstream error (" + domain + "): " + err.getMessage());
                }
                if (!clientWs.isClosed()) clientWs.close();
            });

            clientWs.resume();
        }).onFailure(err -> {
            ProxyLog.trace("WebSocket upstream connect failed (" + domain + "): " + err.getMessage());
            if (err instanceof UpgradeRejectedException rejected) {
                upstream.throttles.answered(domain, rejected.getStatus());
                upstreamRefused.accept(rejected.getStatus());
            }
            if (!clientWs.isClosed()) clientWs.close((short) 1011, "Upstream connection failed");
        });
    }

    /**
     * Writes each data frame {@code from} reads to {@code to}, in order, fragments included, and
     * pauses {@code from} while {@code to}'s write queue is full, until it drains: a side that
     * reads slowly holds the other back, and the proxy never queues more than a write queue of
     * frames for it. Pings, pongs and closes are each side's own and are not relayed.
     */
    private void relayFrames(io.vertx.core.http.WebSocketBase from, io.vertx.core.http.WebSocketBase to,
                             java.util.function.LongConsumer counted) {
        from.frameHandler(frame -> {
            if ((frame.isText() || frame.isBinary() || frame.isContinuation()) && !to.isClosed()) {
                counted.accept(frame.binaryData().length());
                to.writeFrame(frame);
                // Both throw once the socket is closed, and its close handler closes the other
                if (!to.isClosed() && to.writeQueueFull()) {
                    from.pause();
                    upstream.sourceHolds.incrementAndGet();
                    to.drainHandler(v -> {
                        if (!from.isClosed()) from.resume();
                    });
                }
            }
        });
    }

    /** Opens the upstream leg of a relayed WebSocket; overridable so tests can see every dial. */
    Future<WebSocket> connectUpstreamWebSocket(WebSocketConnectOptions options) {
        return upstream.wsUpstreamClient.connect(options);
    }

    private void injectWebSocketAuth(WebSocketConnectOptions options, RequestContext ctx) {
        if (!ctx.authorized()) return;
        var domain = ctx.domain();
        var credentials = ctx.creds();
        if (servesGeminiOnVertex(ctx)) {
            // Only model calls are served there (relayGeminiOnVertex); the proof never leaves either way
            options.removeHeader("x-goog-api-key");
        } else if (ANTHROPIC_DOMAINS.contains(domain)) {
            // Never null: an authorized request carried its proof in a header, copied here
            injectAnthropicAuth(options.getHeaders(), ctx);
        } else {
            var tp = findToolProxy(ctx.routing(), domain, options.getURI());
            if (tp != null && provesOrWarn(ctx, tp)) {
                var headerName = tp.headerName();
                var headerValue = tp.computeHeaderValue();
                if (headerName != null && headerValue != null) {
                    options.putHeader(headerName, headerValue);
                }
            }
        }
    }

    // --- API requests (Anthropic, GitHub) ---

    /**
     * A request to a credential-injecting domain. Streamed upstream as it arrives, unless it is a
     * Vertex model call: its URL depends on its body, which may be translated, and it is sent again on
     * a 401, so its body is held in a {@link BodySpool} until it has been sent for good (#1315).
     */
    private void handleApiRequest(HttpServerRequest clientReq, RequestContext ctx, long started) {
        if (servesGeminiOnVertex(ctx)) {
            relayGeminiOnVertex(clientReq, ctx);
            return;
        }
        if (!isVertexModelRequest(clientReq, ctx)) {
            streamApiRequest(clientReq, ctx, started);
            return;
        }
        var path = clientReq.path();
        // Appended only to a call already in Vertex's format
        var query = clientReq.query() == null ? "" : "?" + clientReq.query();
        if (ctx.authorized() && isVertexFormat(path)) {
            // The host's gcloud token signs it: decided before its body is read (#1921)
            var credentials = ctx.creds();
            if (credentials.vertexProjectId().isBlank() || credentials.vertexRegion().isBlank()) {
                refuseOnVertex(clientReq, ctx, "claude-on-vertex", 502, "Claude Code's Vertex calls need a Vertex AI"
                        + " Claude account with a project and region; this instance's Claude account has none");
                return;
            }
            path = ClaudeOnVertex.projectPath(clientReq.method(), path, credentials.vertexProjectId(), credentials.vertexRegion());
            if (path == null) {
                refuseOnVertex(clientReq, ctx, "claude-on-vertex", 403, ONLY_CLAUDE_MODEL_CALLS);
                return;
            }
            query = clientReq.query() == null ? "" : GeminiOnVertex.responseFormat(clientReq.query());
        } else if (ctx.authorized() && !isTranslatedModelCall(clientReq)) {
            // Only a translation is signed: the guest's own path never reaches Vertex with the host's token
            refuseOnVertex(clientReq, ctx, "claude-on-vertex", 403, ONLY_CLAUDE_MODEL_CALLS);
            return;
        }
        retainVertexRequest(clientReq, ctx, path, query);
    }

    /**
     * Whether the request is Pi's google-vertex call on this instance's own Claude account (#1114):
     * the claude proof itself verified, not merely some other namespace's proof for the same domain,
     * and not inherited, where the parent's proxy serves it instead.
     */
    private static boolean servesGeminiOnVertex(RequestContext ctx) {
        var claude = dev.incusspawn.config.SpawnConfig.ClaudeConfig.NAMESPACE;
        return ProxyConfig.GOOGLE_VERTEX_DOMAINS.contains(ctx.domain()) && ctx.proven().contains(claude)
                && !ctx.creds().inheritedNamespaces().contains(claude);
    }

    private static final String ONLY_CLAUDE_MODEL_CALLS = "isx did not send this request: with a Vertex AI account, the proxy sends only Claude model calls";

    /** Whether a call in the standard API's format is one the proxy translates for Vertex: {@code POST} to a messages route it serves. */
    private static boolean isTranslatedModelCall(HttpServerRequest clientReq) {
        var path = clientReq.path();
        return io.vertx.core.http.HttpMethod.POST.equals(clientReq.method())
                && ("/v1/messages".equals(path) || VertexBodyRewriter.COUNT_TOKENS_PATH.equals(path));
    }

    private static boolean isVertexModelRequest(HttpServerRequest clientReq, RequestContext ctx) {
        var path = clientReq.path();
        return ctx.creds().useVertex() && ANTHROPIC_DOMAINS.contains(ctx.domain()) && path != null
                && (isVertexFormat(path) || path.startsWith("/v1/messages"));
    }

    /**
     * Relays the request as {@link Upstream#relayRequest} relays any other, with the credential set
     * on its head before any of it leaves: the body is never held, nor needed, since every credential
     * is a header.
     */
    private void streamApiRequest(HttpServerRequest clientReq, RequestContext ctx, long started) {
        var domain = ctx.domain();
        var exchange = beginModelCall(clientReq, ctx);
        var github = beginGitHubCall(clientReq, ctx);
        var debug = debugExchange(clientReq, null);
        upstream.relayRequest(clientReq, domain, new Upstream.RelayHooks(
                upReq -> prepareApiHead(clientReq, upReq, ctx, domain, false,
                        exchange != null || github != null),
                upResp -> {
                    if (github != null) github.respond(upResp.statusCode());
                    onApiResponse(ctx, upResp, exchange, debug);
                },
                tap(github == null ? null : github::request, debug == null ? null : chunk -> capture(debug.original, chunk)),
                tap(github == null ? null : github::response, responseTap(exchange, debug))),
                started);
    }

    /**
     * Sets the upstream head: the client's, with the credential for {@code upstreamHost} put in.
     * Completes false, having answered the client, when the credential could not be had.
     */
    Future<Boolean> prepareApiHead(HttpServerRequest clientReq, HttpClientRequest upReq, RequestContext ctx,
                                   String upstreamHost, boolean isVertexRequest, boolean readsAnswer) {
        copyRequestHeaders(clientReq, upReq, ctx.domain());
        // A compressed answer would hide what the proxy reads of it (token usage, a pull request's number, a push's report)
        if (readsAnswer) upReq.putHeader("Accept-Encoding", "identity");
        return injectHeaders(upReq, ctx, upstreamHost, isVertexRequest).map(ok -> {
            if (ok) {
                presentInheritedProofs(upReq.headers(), ctx);
            } else {
                var err = authError;
                sendError(clientReq.response(), 502, err != null ? err : "Failed to obtain upstream credentials");
            }
            return ok;
        });
    }

    /**
     * A Gemini call from Pi's google-vertex provider whose key was the instance's claude proof
     * (#1114): sent in the Vertex account's project and region, signed with the host's gcloud token
     * as Claude's Vertex calls are ({@link GeminiOnVertex}). Its body is held as theirs is, and sent
     * only once {@link GeminiBodyCheck} has admitted all of it (#1925), so a refusal sends nothing
     * upstream and a 401 sends it again.
     */
    private void relayGeminiOnVertex(HttpServerRequest clientReq, RequestContext ctx) {
        var credentials = ctx.creds();
        if (!credentials.useVertex() || credentials.vertexProjectId().isBlank() || credentials.vertexRegion().isBlank()) {
            refuseOnVertex(clientReq, ctx, "gemini-on-vertex", 502, "Pi's google-vertex provider needs a Vertex AI Claude account"
                    + " with a project and region; this instance's Claude account is not one");
            return;
        }
        var uri = GeminiOnVertex.projectUri(clientReq.method(), clientReq.uri(),
                credentials.vertexProjectId(), credentials.vertexRegion());
        if (uri == null) {
            refuseOnVertex(clientReq, ctx, "gemini-on-vertex", 403, "isx did not send this request: with a Vertex AI account, the proxy sends only Gemini model calls");
            return;
        }
        if (clientReq.headers().contains("Content-Encoding")) {
            // The check cannot read an encoded body, whatever the coding claims to be
            refuseOnVertex(clientReq, ctx, "gemini-on-vertex", 403, "isx did not send this request: a Gemini call on a Vertex AI account"
                    + " must not have a Content-Encoding, since the proxy cannot check an encoded body");
            return;
        }
        if (!isJson(clientReq.headers().getAll("Content-Type"))) {
            // Vertex may read an untyped, protobuf (application/x-protobuf, json+protobuf) or non-UTF-8 body
            // as another format or text than the check does
            refuseOnVertex(clientReq, ctx, "gemini-on-vertex", 403, "isx did not send this request: a Gemini call on a Vertex AI account"
                    + " must have a JSON body in UTF-8 (Content-Type: application/json)");
            return;
        }
        holdVertexRequest(clientReq, ctx, clientReq.path(), (sink, debug) -> {
            var check = new GeminiBodyCheck(sink);
            return new HeldBody() {
                @Override public void accept(Buffer chunk) throws Exception {
                    check.accept(chunk);
                }

                @Override public String end() throws Exception {
                    check.end();
                    return uri;
                }
            };
        });
    }

    /**
     * Whether the request's Content-Type headers are one, naming JSON in UTF-8: {@code application/json}
     * with no parameter or with {@code charset=utf-8} alone, since {@link GeminiBodyCheck} reads UTF-8,
     * and a reader honouring another charset (UTF-7's {@code +ACI-} is a quote) would see other JSON.
     */
    static boolean isJson(List<String> contentTypes) {
        if (contentTypes.size() != 1) return false;
        var parts = contentTypes.get(0).split(";", -1);
        if (!parts[0].strip().equalsIgnoreCase("application/json")) return false;
        if (parts.length == 1) return true;
        if (parts.length > 2) return false;
        var parameter = parts[1].strip();
        return parameter.equalsIgnoreCase("charset=utf-8") || parameter.equalsIgnoreCase("charset=\"utf-8\"");
    }

    /** Refuses a proven call the Vertex AI account does not serve on {@code route}, warning once in a while per caller. */
    private void refuseOnVertex(HttpServerRequest clientReq, RequestContext ctx, String route, int status, String message) {
        warnRefusedOnVertex(clientReq, ctx, route, status, message);
        CallerCheck.refuse(clientReq, status, message);
    }

    /** Warns of a refused proven call on {@code route}, once in a while per caller. */
    private void warnRefusedOnVertex(HttpServerRequest clientReq, RequestContext ctx, String route, int status, String message) {
        var caller = ctx.caller() == null ? "an unknown caller" : "instance '" + ctx.caller().accounts().instanceName() + "'";
        if (refusedProofWarnings.shouldLog(caller + ":" + route + ":" + status, System.nanoTime())) {
            ProxyLog.warn("Refusing " + clientReq.method() + " " + ctx.domain() + clientReq.path() + " for " + caller
                    + ": " + message);
        }
    }

    /** What the proxy notes of an upstream answer's head, before relaying it. */
    private void onApiResponse(RequestContext ctx, HttpClientResponse upResp, ApiActivity.Exchange exchange,
                               DebugExchange debug) {
        noteAuthStatus(ctx, upResp);
        noteSubscriptionRefusal(ctx, upResp);
        if (exchange != null) {
            exchange.respond(upResp.statusCode(), upResp.getHeader("Content-Type"), upResp.getHeader("Content-Encoding"));
        }
        if (debug != null) debug.logAtEnd(upResp);
    }

    /**
     * A Vertex model call: its body is rewritten as it arrives, translated if it is in the standard API's
     * format and otherwise only rid of each tool's {@code strict} (#1568), unless it is encoded
     * ({@link #isEncodedVertexFormat}); and held until it has been sent for good ({@link #holdVertexRequest}),
     * since the URL is known only at its end. A call already in Vertex's format goes to {@code path},
     * with {@code query} (empty, or from its {@code ?}).
     */
    private void retainVertexRequest(HttpServerRequest clientReq, RequestContext ctx, String path, String query) {
        holdVertexRequest(clientReq, ctx, path, (sink, debug) -> {
            if (isEncodedVertexFormat(clientReq)) {
                return new HeldBody() {
                    @Override public void accept(Buffer chunk) {
                        sink.accept(chunk);
                    }

                    @Override public String end() {
                        return vertexFormatPath(path) + query;
                    }
                };
            }
            if (debug != null) debug.forwarded = new ApiTrafficLog.Capture();
            var rewriter = vertexRewriter(path, ctx.creds(), debug == null ? sink : chunk -> {
                capture(debug.forwarded, chunk);
                sink.accept(chunk);
            });
            return new HeldBody() {
                @Override public void accept(Buffer chunk) throws Exception {
                    rewriter.accept(chunk);
                }

                @Override public String end() throws Exception {
                    var result = rewriter.end();
                    logDroppedFields(result.droppedFields());
                    var uri = result.path();
                    if (ctx.authorized() && !isVertexFormat(path) && !isVertexFormat(uri)) {
                        // Not translated (no body, or no JSON object): the guest's path is never signed (#1921)
                        refuseOnVertex(clientReq, ctx, "claude-on-vertex", 403, "isx did not send this request: a Claude model"
                                + " call on a Vertex AI account needs a JSON object for its body");
                        return null;
                    }
                    // A request already in Vertex's format keeps its query (#1576); a translation's URI is its own
                    return isVertexFormat(path) ? uri + query : uri;
                }
            };
        });
    }

    /** A held Vertex body, read as it arrives and sent, once it has ended, where {@link #end} says. */
    private interface HeldBody {
        /** Reads a chunk, and writes what is to be sent to the spool. */
        void accept(Buffer chunk) throws Exception;

        /** Where the body goes; null when the request was refused, and answered, instead. */
        String end() throws Exception;
    }

    /**
     * Holds a Vertex model call's body in a {@link BodySpool}, read by the {@link HeldBody} {@code reader}
     * makes for the spool's sink and the debug record, until it has been sent for good, since a 401
     * sends it again. Paused here, before anything waits (#1164). {@code path} names it in the log.
     */
    private void holdVertexRequest(HttpServerRequest clientReq, RequestContext ctx, String path,
                                   java.util.function.BiFunction<Consumer<Buffer>, DebugExchange, HeldBody> reader) {
        clientReq.pause();
        var clientResp = clientReq.response();
        // It may have left while authorize waited: a handler set on a closed response never runs
        if (clientResp.closed()) return;
        var credentials = ctx.creds();
        var upstreamHost = vertexHost(credentials);
        var exchange = beginModelCall(clientReq, ctx);
        var debug = debugExchange(clientReq, null);
        var store = spoolStore;
        var spool = new BodySpool(spoolBudget, store, vertx.getOrCreateContext());
        // The exchange ends however the client's response does; so do its count and its spool
        io.vertx.core.Handler<Void> ended = v -> {
            if (exchange != null) exchange.end();
            spool.close();
        };
        clientResp.endHandler(ended);
        clientResp.closeHandler(ended);

        var body = reader.apply(spool::write, debug);
        var refused = new boolean[1];
        var expectsContinue = Upstream.expectsContinue(clientReq);
        java.util.function.BiConsumer<Integer, String> refuse = (status, message) -> {
            if (refused[0]) return;
            refused[0] = true;
            refuseUnread(clientReq, status, message, true);
        };
        // Checked before the client is told to send a body that may not fit in memory: one that does
        // never reaches the disk, so the disk's state is no reason to refuse it
        if (mayNeedDisk(clientReq) && !store.hasRoom()) {
            ProxyLog.warn("Refusing a Vertex request (" + path + "): " + store.refusal());
            // A client that awaits 100 Continue sends no body: it is never told to
            refuseUnread(clientReq, 507, "isx-proxy: " + store.refusal() + "; this request could not be held", !expectsContinue);
            return;
        }
        spool.failureHandler(err -> {
            var full = err instanceof BodySpool.SpoolFull;
            ProxyLog.warn("Could not hold a Vertex request (" + path + "): " + err.getMessage());
            refuse.accept(full ? 507 : 502, full ? "isx-proxy: " + err.getMessage() + "; this request could not be held"
                    : "Proxy error");
        });
        // Upstream cannot be asked before the body is in: the proxy answers for it (RFC 9110 10.1.1)
        if (expectsContinue) clientResp.writeContinue();

        clientReq.handler(chunk -> {
            if (debug != null) capture(debug.original, chunk);
            try {
                body.accept(chunk);
            } catch (Exception e) {
                // Anything unexpected too: the client gets an answer, and the spool is closed with it
                refuseBody(clientReq, ctx, path, e, refuse);
                return;
            }
            // Refused by this very chunk: the rest is read and dropped, and the spool gives no drain
            if (refused[0]) return;
            if (spool.writeQueueFull()) {
                clientReq.pause();
                spool.drainHandler(clientReq::resume);
            }
        });
        clientReq.exceptionHandler(err -> spool.close());
        clientReq.endHandler(v -> {
            if (refused[0]) return;
            String uri;
            try {
                uri = body.end();
            } catch (Exception e) {
                refuseBody(clientReq, ctx, path, e, refuse);
                return;
            }
            if (uri == null) return;
            var requestOptions = new RequestOptions()
                    .setMethod(clientReq.method())
                    .setPort(443)
                    .setHost(upstreamHost)
                    .setURI(uri);
            // The client has sent all it will: from here it hears only from us, until the idle timeout
            var watchdog = upstream.watch(clientReq, ctx.domain(), ended);
            spool.end().onSuccess(done ->
                    sendVertexRequest(clientReq, requestOptions, ctx, spool, false, exchange, debug, watchdog));
        });
        clientReq.resume();
    }

    /**
     * Answers a request whose body was not all read, and closes its connection once the rest has been
     * read and dropped ({@link LingeringClose}, #1617). A client not yet told to send its body
     * ({@code bodyComing} false) sends nothing more.
     */
    private void refuseUnread(HttpServerRequest clientReq, int status, String message, boolean bodyComing) {
        if (!clientReq.isEnded()) clientReq.handler(ignored -> {});
        var resp = clientReq.response();
        if (resp.ended() || resp.closed()) return;
        if (resp.headWritten()) {
            resp.reset();
            return;
        }
        resp.headers().clear();
        resp.putHeader("Connection", "close");
        var answered = resp.setStatusCode(status).end(message);
        var connection = clientReq.connection();
        upstream.lingeringClose(clientReq, bodyComing, () -> answered.onComplete(v -> connection.close()));
    }

    /**
     * Answers a body the route would not send: a Gemini body outside its allowlist as
     * {@link GeminiBodyCheck.Refused} says; for Claude, invalid JSON as before, with a 502, a refused
     * one with a 400; and anything unexpected with a 502, as the handler's catch-all always did.
     */
    private void refuseBody(HttpServerRequest clientReq, RequestContext ctx, String path, Exception e,
                            java.util.function.BiConsumer<Integer, String> answer) {
        if (e instanceof GeminiBodyCheck.Refused refusal) {
            warnRefusedOnVertex(clientReq, ctx, "gemini-on-vertex", refusal.status(), refusal.getMessage());
            answer.accept(refusal.status(), "isx-proxy: " + refusal.getMessage());
        } else if (e instanceof VertexBodyRewriter.InvalidBody) {
            ProxyLog.trace("Failed to rewrite a request body for Vertex: " + e.getMessage());
            answer.accept(502, "Proxy error");
        } else if (e instanceof VertexBodyRewriter.RefusedBody) {
            ProxyLog.warn("Refusing a Vertex request (" + path + "): " + e.getMessage());
            answer.accept(400, "isx-proxy: " + e.getMessage());
        } else {
            ProxyLog.trace("Vertex request error (" + path + "): " + e, e);
            answer.accept(502, "Proxy error");
        }
    }

    /** Whether a body may outgrow what the spool keeps in memory: unknown length, or more than half the budget. */
    private boolean mayNeedDisk(HttpServerRequest clientReq) {
        var length = clientReq.getHeader("Content-Length");
        if (length == null) return true;
        try {
            return Long.parseLong(length.strip()) > spoolBudget.limit() / 2;
        } catch (NumberFormatException e) {
            return true;
        }
    }

    /**
     * The rewrite of a Vertex request's body: a translation from the standard API's format, or, for
     * one already in Vertex's, the drop of each tool's {@code strict} (#1568); overridable so tests can
     * make it fail.
     */
    VertexBodyRewriter vertexRewriter(String path, ProxyCredentials credentials, Consumer<Buffer> output) {
        if (isVertexFormat(path)) return VertexBodyRewriter.vertexFormat(vertexFormatPath(path), output);
        return new VertexBodyRewriter(path, credentials.vertexProjectId(), credentials.vertexRegion(), output);
    }

    /** Whether a model call is already in Vertex's format, rather than the standard API's. */
    private static boolean isVertexFormat(String path) {
        return path.startsWith("/v1/projects/");
    }

    /**
     * Where a request already in Vertex's format (container running in Vertex mode with
     * ANTHROPIC_VERTEX_BASE_URL pointing here) goes: its own path, but for the @date suffix the
     * Vertex SDK uses (a model ID with an @date suffix), which the global endpoint rejects.
     */
    private static String vertexFormatPath(String path) {
        return VERTEX_DATE_SUFFIX.matcher(path).replaceFirst("");
    }

    /**
     * Whether a request in Vertex's format has an encoded body (gzip, say), which the rewriter cannot
     * read: it is forwarded unchanged, encoding and all, as before #1568, for Vertex to judge.
     */
    private static boolean isEncodedVertexFormat(HttpServerRequest clientReq) {
        // Every coding of every Content-Encoding header: identity, once or in a list, alone is no coding
        return isVertexFormat(clientReq.path())
                && !dev.incusspawn.util.HttpValidator.codings(clientReq.headers().getAll("Content-Encoding")).isEmpty();
    }

    private void logDroppedFields(List<String> dropped) {
        if (dropped.isEmpty() || loggedStrippedFields.size() >= MAX_LOGGED_DROPPED_FIELDS) return;
        var fresh = dropped.stream().filter(loggedStrippedFields::add).toList();
        if (!fresh.isEmpty()) ProxyLog.trace("Vertex rewrite: stripped unsupported fields: " + fresh);
        if (loggedStrippedFields.size() >= MAX_LOGGED_DROPPED_FIELDS) {
            ProxyLog.trace("Vertex rewrite: " + MAX_LOGGED_DROPPED_FIELDS + " field names logged; no more will be");
        }
    }

    /**
     * Counts a model call from a known instance in {@link #apiActivity}, ending it however the
     * client's response finishes; null for any other request.
     */
    private ApiActivity.Exchange beginModelCall(HttpServerRequest clientReq, RequestContext ctx) {
        var caller = ctx.caller();
        if (caller == null || !ANTHROPIC_DOMAINS.contains(ctx.domain())
                || !ApiActivity.isModelCall(clientReq.path())) {
            return null;
        }
        var exchange = apiActivity.begin(caller.accounts().instanceName(), caller.incarnation(), caller.view())
                .to(ctx.domain());
        if (ctx.flow() != null) ctx.flow().carries(exchange);
        // The flow ends it first; these stay as the backstop where nothing replaces them (on a
        // streamed request, the relay's watchdog sets the response's own end and close handlers)
        clientReq.response().endHandler(v -> exchange.end());
        clientReq.response().closeHandler(v -> exchange.end());
        return exchange;
    }

    /**
     * A push or a pull request opened by a known instance, for the event log (#2241), ended with the
     * request's flow; null for any other request. It reads at most the head of the body and of the answer.
     */
    private GitHubCall beginGitHubCall(HttpServerRequest clientReq, RequestContext ctx) {
        var caller = ctx.caller();
        if (caller == null) return null;
        var encoded = clientReq.getHeader("Content-Encoding") != null;
        var call = apiActivity.beginGitHub(caller.accounts().instanceName(), caller.incarnation(), ctx.domain(),
                clientReq.method().name(), clientReq.path(), encoded);
        if (call != null && ctx.flow() != null) ctx.flow().carries(call);
        return call;
    }

    /** The two taps as one, either of which may be null. */
    private static java.util.function.Consumer<Buffer> tap(java.util.function.Consumer<Buffer> a,
                                                            java.util.function.Consumer<Buffer> b) {
        if (a == null) return b;
        if (b == null) return a;
        return chunk -> {
            a.accept(chunk);
            b.accept(chunk);
        };
    }

    private Future<HttpClientRequest> requestWithAsyncDns(RequestOptions options) {
        return upstream.requestWithAsyncDns(options);
    }

    /** The blocking lookup behind {@link Upstream#resolveHost}; overridable so tests can hold it open. */
    List<String> lookupHost(String host) throws Exception {
        return Arrays.stream(InetAddress.getAllByName(host)).map(InetAddress::getHostAddress).toList();
    }

    /**
     * Sends the held body upstream with the GCP token; a 401 invalidates the token and sends it once
     * more, replayed from the same spool, which is released once an answer other than a 401 has come and
     * the body has all gone, or the exchange ends.
     */
    private void sendVertexRequest(HttpServerRequest clientReq, RequestOptions requestOptions, RequestContext ctx,
                                   BodySpool spool, boolean isRetry, ApiActivity.Exchange exchange, DebugExchange debug,
                                   Upstream.RelayWatchdog watchdog) {
        var domain = ctx.domain();
        var clientResp = clientReq.response();
        if (watchdog.gone()) return;
        requestWithAsyncDns(requestOptions).onSuccess(upReq -> {
            // The token may take seconds, and a cut or a client that leaves resets the request then
            if (!watchdog.adopt(upReq)) return;
            Future<Boolean> head;
            try {
                head = prepareApiHead(clientReq, upReq, ctx, requestOptions.getHost(), true, exchange != null);
            } catch (RuntimeException e) {
                // A header Vert.x refuses: answer now, as the relay does, not at the idle timeout
                head = Future.failedFuture(e);
            }
            head.onComplete(prepared -> {
                // The token may take seconds: the client may have left, and its spool with it
                if (!prepared.succeeded() || !prepared.result() || watchdog.gone()) {
                    upReq.reset();
                    if (prepared.failed() && !watchdog.gone()) {
                        ProxyLog.trace("Vertex request error (" + domain + "): " + prepared.cause().getMessage());
                        sendError(clientResp, 502, "Proxy error");
                    }
                    return;
                }
                // The proxy answered the client's expectation itself; upstream gets the whole body at once
                upReq.headers().remove("Expect");
                upReq.putHeader("Content-Length", String.valueOf(spool.size()));
                upReq.response().onSuccess(upResp -> {
                    if (watchdog.cut) return;
                    upstream.throttles.answered(requestOptions.getHost(), upResp.statusCode());
                    if (!isRetry && upResp.statusCode() == 401) {
                        ProxyLog.trace("Vertex 401: invalidating cached token and retrying");
                        invalidateVertexToken();
                        spool.stopReplay();
                        upReq.reset();
                        sendVertexRequest(clientReq, requestOptions, ctx, spool, true, exchange, debug, watchdog);
                        return;
                    }
                    // No send follows this answer: the body goes as soon as it has all gone upstream
                    spool.closeOnceSent();
                    onApiResponse(ctx, upResp, exchange, debug);
                    upstream.copyResponseHead(upResp, clientResp);
                    upstream.pipeResponse(upResp, clientResp, watchdog, responseTap(exchange, debug));
                }).onFailure(err -> {
                    // A cut resets the request itself
                    if (watchdog.gone()) return;
                    ProxyLog.trace("Upstream send error (" + domain + "): " + err.getMessage());
                    sendError(clientResp, 502, "Upstream error");
                });
                spool.replay(upReq).onComplete(sent -> {
                    if (sent.succeeded()) upReq.end();
                    else upReq.reset();
                });
            });
        }).onFailure(err -> {
            if (watchdog.cut) return;
            ProxyLog.trace("Upstream connect error (" + domain + "): " + err.getMessage());
            sendError(clientResp, 502, "Upstream connection failed");
        });
    }

    /**
     * Only the default credentials drive the host's auth status. A pinned instance's broken token is
     * reported to that instance (it sees the 401) but must not tell the user their own default
     * credential has failed -- nor clear a real default-account error by succeeding.
     */
    private void noteAuthStatus(RequestContext ctx, HttpClientResponse upResp) {
        if (ctx.usesDefaultCredentials()
                && !ctx.creds().oauthToken().isBlank() && ANTHROPIC_DOMAINS.contains(ctx.domain())) {
            if (upResp.statusCode() == 401) {
                setAuthError("Claude OAuth token rejected (HTTP 401). "
                        + "The token may have expired — run '" + ProxyHealthCheck.OAUTH_AUTH_HINT + "' to refresh.",
                        ProxyHealthCheck.OAUTH_AUTH_HINT);
            } else {
                clearAuthError();
            }
        }
    }

    /**
     * Says in the log what a 429 on a Claude subscription may mean: Anthropic answers one, whose
     * message is only "Error", to a program other than Claude Code. The answer itself is relayed
     * as it came, since the proxy cannot tell that from a real rate limit.
     */
    private void noteSubscriptionRefusal(RequestContext ctx, HttpClientResponse upResp) {
        if (upResp.statusCode() != 429 || !ctx.authorized() || ctx.creds().useVertex()
                || ctx.creds().oauthToken().isBlank() || !ANTHROPIC_DOMAINS.contains(ctx.domain())) return;
        var caller = ctx.caller() == null ? "an unknown caller" : "instance '" + ctx.caller().accounts().instanceName() + "'";
        if (subscriptionRefusalWarnings.shouldLog(caller, System.nanoTime())) {
            warnOfSubscriptionRefusal("Anthropic answered 429 to " + caller + ", which uses a Claude subscription."
                    + " If the request came from a program other than Claude Code, such as opencode or Pi, Anthropic may have"
                    + " refused it for that reason: use an API key account for that program");
        }
    }

    private final WarningWindow subscriptionRefusalWarnings = new WarningWindow();

    /** Logs {@code message}; overridden by tests, which collect it. */
    void warnOfSubscriptionRefusal(String message) {
        ProxyLog.warn(message);
    }

    // --- Debug log (--debug) ---

    private static final byte[] WS_KEEPALIVE_BYTES = "keepalive".getBytes(java.nio.charset.StandardCharsets.US_ASCII);

    /**
     * What {@code --debug} logs of one exchange: the client's head, and a prefix of each body taken as
     * it passed, so logging never holds a body back nor whole (#1315).
     */
    private static final class DebugExchange {
        private final Vertx vertx;
        private final ApiTrafficLog log;
        private final String originalDump;
        final ApiTrafficLog.Capture original;
        /** The body as translated, when it was. */
        ApiTrafficLog.Capture forwarded;
        final ApiTrafficLog.Capture response = new ApiTrafficLog.Capture();

        DebugExchange(Vertx vertx, ApiTrafficLog log, String originalDump, ApiTrafficLog.Capture original) {
            this.vertx = vertx;
            this.log = log;
            this.originalDump = originalDump;
            this.original = original;
        }

        /** Logs the exchange once the response has ended, or failed, off the event loop. */
        void logAtEnd(HttpClientResponse upResp) {
            var responseDump = dumpResponse(upResp);
            upResp.end().onComplete(ignored -> {
                // Copied here: the request may still be uploading, its captures fed on this event loop
                var originalNow = original.snapshot();
                var forwardedNow = forwarded == null ? null : forwarded.snapshot();
                var responseNow = response.snapshot();
                vertx.executeBlocking(() -> {
                    log.logExchange(originalDump, originalNow, null, forwardedNow, responseDump, responseNow);
                    return null;
                }, false);
            });
        }
    }

    /**
     * The exchange's debug record, or null when {@code --debug} is off; {@code body} is the request's
     * when it was read whole, else null and it is captured as it passes.
     */
    private DebugExchange debugExchange(HttpServerRequest clientReq, byte[] body) {
        var log = debugLog;
        if (log == null) return null;
        return new DebugExchange(vertx, log, dumpRequest(clientReq),
                body == null ? new ApiTrafficLog.Capture() : ApiTrafficLog.Capture.of(body));
    }

    private static void capture(ApiTrafficLog.Capture capture, Buffer chunk) {
        capture.accept(chunk.length(), chunk::getBytes);
    }

    /** What sees each chunk of the response: the model-call count and the debug log, or null for neither. */
    private static java.util.function.Consumer<Buffer> responseTap(ApiActivity.Exchange exchange, DebugExchange debug) {
        if (debug == null) return exchange == null ? null : exchange::accept;
        return chunk -> {
            if (exchange != null) exchange.accept(chunk);
            capture(debug.response, chunk);
        };
    }

    // --- Upstream helpers the credential path uses ---

    private void relayRequest(HttpServerRequest clientReq, String domain, long since) {
        upstream.relayRequest(clientReq, domain, since);
    }

    private static boolean hasBody(HttpServerRequest clientReq) {
        return Upstream.hasBody(clientReq);
    }

    private void copyRequestHeaders(HttpServerRequest clientReq, HttpClientRequest upReq,
                                    String domain) {
        upstream.copyRequestHeaders(clientReq, upReq, domain);
    }

    private void sendError(HttpServerResponse resp, int statusCode, String message) {
        upstream.sendError(resp, statusCode, message);
    }

    // --- Header injection ---

    /**
     * Inject real credentials into the upstream request.
     * Returns a future resolving to false if a required token could not be obtained
     * (caller should 502). The Vertex path is async — token acquisition runs on a
     * worker thread via {@link #acquireVertexAccessToken()}, so the event loop is
     * never blocked by a {@code gcloud} fork.
     */
    private Future<Boolean> injectHeaders(HttpClientRequest upReq, RequestContext ctx,
                               String upstreamHost, boolean isVertexRequest) {
        if (!ctx.authorized()) return Future.succeededFuture(true);
        var domain = ctx.domain();
        var credentials = ctx.creds();
        upReq.putHeader("Host", upstreamHost);

        if (isVertexRequest) {
            // The token itself is host-wide: 'gcloud auth print-access-token' returns the
            // gcloud *user* credential, independent of project, so one cache serves every
            // Vertex account. Only the project and region differ, and those come off
            // ctx.creds() above. See the Vertex notes in .claude/rules/proxy.md.
            return acquireVertexAccessToken()
                    .map(token -> {
                        if (ctx.usesDefaultCredentials()) clearAuthError();
                        upReq.putHeader("Authorization", "Bearer " + token);
                        upReq.headers().remove("x-api-key");
                        // Pi's google-vertex provider carries its proof here (#1114)
                        upReq.headers().remove("x-goog-api-key");
                        // Only the account names the project the token is charged to (#1921)
                        GeminiOnVertex.CLIENT_OVERRIDES.forEach(upReq.headers()::remove);
                        upReq.headers().remove("anthropic-beta");
                        upReq.headers().remove("anthropic-version");
                        upReq.headers().remove("anthropic-dangerous-direct-browser-access");
                        return true;
                    })
                    .recover(e -> {
                        // An interrupted fetch says nothing about the login: it records no auth error
                        if (ctx.usesDefaultCredentials() && !interruptedFetch(e)) setAuthError(e.getMessage(), VERTEX_AUTH_HINT);
                        return Future.succeededFuture(false);
                    });
        } else if (ANTHROPIC_DOMAINS.contains(domain)) {
            injectAnthropicAuth(upReq.headers(), ctx);
        } else {
            var tp = findToolProxy(ctx.routing(), domain, upReq.getURI());
            if (tp != null && provesOrWarn(ctx, tp)) {
                var headerName = tp.headerName();
                var headerValue = tp.computeHeaderValue();
                if (headerName != null && headerValue != null) {
                    upReq.putHeader(headerName, headerValue);
                }
            }
        }
        return Future.succeededFuture(true);
    }

    /** The account's credential on an authorized call to Claude's own API, HTTP or WebSocket alike. */
    private static void injectAnthropicAuth(io.vertx.core.MultiMap headers, RequestContext ctx) {
        var credentials = ctx.creds();
        if (!credentials.oauthToken().isBlank()) {
            headers.set("Authorization", "Bearer " + credentials.oauthToken());
            headers.remove("x-api-key");
        } else if (!credentials.anthropicApiKey().isBlank()) {
            headers.set("x-api-key", credentials.anthropicApiKey());
            headers.remove("Authorization");
        } else if (!credentials.inheritedNamespaces().contains(dev.incusspawn.config.SpawnConfig.ClaudeConfig.NAMESPACE)) {
            // Inherited, they carry the proof presentInheritedProofs swaps
            // Only a value holding the proof: any other is a credential of the guest's own (#3641)
            for (var name : List.of("Authorization", "x-api-key")) {
                var sent = headers.getAll(name);
                var own = sent.stream().filter(value -> !ctx.carriers().holdsProof(ctx.domain(), name, value)).toList();
                if (own.size() < sent.size()) {
                    headers.remove(name);
                    own.forEach(value -> headers.add(name, value));
                }
            }
        }
    }

    /**
     * Every proof the request carries for a namespace it inherits, swapped for the parent
     * instance's (#1110), in place: the same header and prefix, so it reaches the outer proxy as
     * the parent's own tool would send it. Anything else -- a static placeholder, a caller's own
     * token -- is left as it is.
     */
    private static void presentInheritedProofs(io.vertx.core.MultiMap headers, RequestContext ctx) {
        var swap = ctx.inherited();
        if (!ctx.authorized() || swap == null || headers == null) return;
        List<String> modified = null;
        for (var entry : headers) {
            var value = entry.getValue();
            if (value == null) continue;
            if (!swap.apply(value).equals(value)) {
                if (modified == null) modified = new java.util.ArrayList<>(2);
                if (!modified.contains(entry.getKey())) modified.add(entry.getKey());
            }
        }
        if (modified == null) return;
        for (var name : modified) {
            var values = headers.getAll(name);
            var swapped = new java.util.ArrayList<String>(values.size());
            for (var value : values) swapped.add(swap.apply(value));
            headers.set(name, swapped);
        }
    }

    // --- GCP access token ---

    private static final long GCLOUD_TIMEOUT_SECONDS = 15;
    /** The most of each of gcloud's streams kept: a token, or an error of a few lines. */
    private static final int GCLOUD_OUTPUT = 64 * 1024;

    /**
     * Acquire a GCP access token asynchronously, returning a cached value when valid.
     * Single-flight: concurrent callers share one in-flight {@code gcloud} invocation
     * via a CAS loop on {@link #vertexToken}, mirroring the {@link Upstream#resolveHost} pattern.
     * The {@code gcloud} fork runs on a Vert.x worker thread, so this never blocks
     * the event loop.
     */
    private Future<String> acquireVertexAccessToken() {
        while (true) {
            var existing = vertexToken.get();
            if (existing != null && existing.isValid()) {
                return Future.succeededFuture(existing.token());
            }
            if (existing != null && existing.isResolving()) {
                return existing.inflight();
            }
            var promise = Promise.<String>promise();
            var entry = VertexTokenEntry.resolving(promise.future());
            if (vertexToken.compareAndSet(existing, entry)) {
                vertx.<String>executeBlocking(() -> fetchGcloudToken(), false)
                        .onComplete(ar -> {
                            if (ar.succeeded()) {
                                vertexToken.compareAndSet(entry, VertexTokenEntry.resolved(ar.result()));
                                promise.complete(ar.result());
                            } else {
                                vertexToken.compareAndSet(entry, null);
                                promise.fail(ar.cause());
                            }
                        });
                return promise.future();
            }
        }
    }

    /** The token from {@code gcloud}; overridable so tests need none. */
    String fetchGcloudToken() {
        var outcome = Subprocess.command(List.of("gcloud", "auth", "print-access-token"))
                .timeout(java.time.Duration.ofSeconds(GCLOUD_TIMEOUT_SECONDS)).noInput()
                .capture(GCLOUD_OUTPUT, GCLOUD_OUTPUT).run();
        var exited = switch (outcome) {
            case Subprocess.Outcome.Exited e -> e;
            case Subprocess.Outcome.TimedOut t -> throw new RuntimeException(
                    "gcloud auth print-access-token timed out after " + GCLOUD_TIMEOUT_SECONDS + "s");
            // Interrupted, not refused: gcloud is stopped and its login is not blamed
            case Subprocess.Outcome.Interrupted i -> throw new RuntimeException(
                    "Interrupted while waiting for gcloud auth print-access-token", new InterruptedException());
            case Subprocess.Outcome.Cancelled c -> throw new RuntimeException(
                    "gcloud auth print-access-token was cancelled");
            case Subprocess.Outcome.FailedToStart f -> throw new RuntimeException(
                    "Failed to obtain GCP access token: " + f.cause().getMessage()
                            + ". Ensure 'gcloud' is installed and 'gcloud auth login' has been run.", f.cause());
        };
        var stdout = exited.out().stdout().forParsing().strip();
        if (exited.code() != 0) {
            throw new RuntimeException("gcloud auth print-access-token failed (exit " + exited.code() + "): "
                    + exited.out().stderr());
        }
        if (stdout.isBlank()) {
            throw new RuntimeException("gcloud auth print-access-token returned an empty token");
        }
        // Only the tail of a longer stdout is kept, which is not the token
        if (exited.out().stdoutBytes() > GCLOUD_OUTPUT) {
            throw new RuntimeException("gcloud auth print-access-token printed more than " + GCLOUD_OUTPUT + " bytes");
        }
        return stdout;
    }

    /** Whether {@code e} is a token fetch that was interrupted, not one gcloud refused. */
    static boolean interruptedFetch(Throwable e) {
        for (var cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof InterruptedException) return true;
        }
        return false;
    }

    boolean hasFreshVertexToken() {
        var entry = vertexToken.get();
        return entry != null && entry.isValid();
    }

    private void invalidateVertexToken() {
        vertexToken.set(null);
    }

    private static final long AUTH_NOTIFICATION_COOLDOWN_MS = 5 * 60 * 1000L;

    /** Remediation for a Vertex token failure: the proxy shells out to
     *  {@code gcloud auth print-access-token}, which uses the gcloud user
     *  credential — not application-default credentials. */
    static final String VERTEX_AUTH_HINT = "gcloud auth login";

    /**
     * An auth failure with no usable message must never be stored as null or blank:
     * {@code /health} omits the field entirely in that case, so a real failure would
     * render as a healthy proxy. It may quote gcloud, so it is scrubbed: {@code /health} shows it.
     */
    private static String authDetail(String msg, String fallback) {
        return (msg == null || msg.isBlank()) ? fallback : SecretRedactor.scrubOwnText(msg);
    }

    void setAuthError(String msg, String hint) {
        var detail = authDetail(msg, "Credential injection failed");
        boolean notify = false;
        synchronized (authLock) {
            if (authError == null) {
                ProxyLog.trace(VERTEX_AUTH_HINT.equals(hint)
                        ? "Failed to get Vertex token: " + detail : detail);
            }
            authError = detail;
            authErrorHint = hint;
            long now = System.currentTimeMillis();
            if (now - authNotificationSentMs >= AUTH_NOTIFICATION_COOLDOWN_MS) {
                authNotificationSentMs = now;
                notify = true;
            }
        }
        if (notify) {
            // Subprocess fork must stay off the event loop and outside authLock
            vertx.executeBlocking(() -> {
                Platform.sendNotification("isx: Authentication expired",
                        "Run '" + hint + "' to re-authenticate.");
                return null;
            }, false);
        }
    }

    void clearAuthError() {
        if (authError == null) return;
        synchronized (authLock) {
            authError = null;
            authErrorHint = null;
            authNotificationSentMs = 0;
        }
    }

    /**
     * Clears the standing error only if it is the caller's: it begins with {@code prefix}, compared
     * redacted as the error was stored, since an account's name may look like a key.
     */
    void clearAuthErrorStartingWith(String prefix) {
        if (authError == null) return;
        var shown = SecretRedactor.scrubOwnText(prefix);
        synchronized (authLock) {
            if (authError != null && authError.startsWith(shown)) {
                authError = null;
                authErrorHint = null;
                authNotificationSentMs = 0;
            }
        }
    }

    /**
     * Record a failure found by the health-endpoint re-check.
     * <p>
     * Unlike {@link #setAuthError} this never notifies: the re-check runs on every
     * status poll, and a desktop notification per poll would be noise. The
     * notification belongs to the traffic path, where a failure actually blocks the
     * user. The console line is still printed on the first transition, so the log
     * shows when the proxy noticed.
     */
    void recordProbeAuthError(String msg) {
        var detail = authDetail(msg, "Vertex authentication check failed");
        synchronized (authLock) {
            if (authError == null) {
                ProxyLog.trace("Failed to get Vertex token: " + detail);
            }
            authError = detail;
            authErrorHint = VERTEX_AUTH_HINT;
        }
    }

    // --- Health check ---

    /**
     * How often a health check may re-run gcloud while an auth error stands.
     * The TUI and 'isx doctor' poll this endpoint, so an unthrottled re-check
     * would fork a gcloud process per poll.
     */
    // Overridable for tests
    long authRevalidateIntervalMs = 10_000;

    private void handleHealthCheck(HttpServerRequest req) {
        // Credential state is otherwise only learned from real Vertex traffic, so a
        // status view can be wrong in both directions: reporting a failure the user
        // has already fixed, or reporting nothing at all because no request has been
        // made yet. Verify the token here so the answer reflects the present.
        if (!claimAuthRevalidation()) {
            sendHealthResponse(req);
            return;
        }
        acquireVertexAccessToken()
                .onSuccess(token -> clearAuthError())
                .onFailure(e -> {
                    if (!interruptedFetch(e)) recordProbeAuthError(e.getMessage());
                })
                .onComplete(ar -> {
                    releaseAuthRevalidation();
                    sendHealthResponse(req);
                });
    }

    /**
     * Returns true if this health check should verify the Vertex token, claiming the
     * right to do so. Declines when:
     * <ul>
     *   <li>Vertex is not in use — a non-Vertex setup must never fork gcloud at all;</li>
     *   <li>the standing error is an OAuth rejection (hint {@link ProxyHealthCheck#OAUTH_AUTH_HINT}), which
     *       only the user can resolve — running gcloud would prove nothing;</li>
     *   <li>nothing is wrong and the cached token is still valid, so a check would
     *       learn nothing (this is the steady state: it keeps the healthy path free,
     *       leaving roughly one gcloud call per token lifetime);</li>
     *   <li>a check ran recently or is in flight — status views poll this endpoint,
     *       and a failing credential caches nothing, so every poll would otherwise
     *       fork a fresh gcloud.</li>
     * </ul>
     */
    boolean claimAuthRevalidation() {
        if (!configState.credentials().useVertex()) return false;
        // Lock-free: hasFreshVertexToken() reads an AtomicReference, no monitor.
        var tokenFresh = hasFreshVertexToken();
        synchronized (authLock) {
            if (authError != null && !VERTEX_AUTH_HINT.equals(authErrorHint)) return false;
            if (authError == null && tokenFresh) return false;
            var now = System.currentTimeMillis();
            if (authRevalidateInFlight || now - authRevalidatedMs < authRevalidateIntervalMs) {
                return false;
            }
            authRevalidatedMs = now;
            authRevalidateInFlight = true;
            return true;
        }
    }

    void releaseAuthRevalidation() {
        synchronized (authLock) {
            authRevalidateInFlight = false;
        }
    }

    private void sendHealthResponse(HttpServerRequest req) {
        if (vertx == null) {
            writeHealthResponse(req, hasConfigChangedSinceLoad());
            return;
        }
        var context = Vertx.currentContext();
        driftCheck().onComplete(ar -> {
            var drifted = ar.succeeded() && Boolean.TRUE.equals(ar.result());
            // A shared check completes on the context that started it: answer on this request's own
            if (context == null || Vertx.currentContext() == context) writeHealthResponse(req, drifted);
            else context.runOnContext(v -> writeHealthResponse(req, drifted));
        });
    }

    // At most one drift check runs and one waits behind it. A request joins only a check that has
    // not started yet, so its answer always reads the files after it arrived: one asked right after
    // an edit sees it. A flood of /health then keeps two scans on the worker pool, not one each.
    private final Object driftLock = new Object();
    private Future<Boolean> driftRunning;
    private Promise<Boolean> driftNext;
    private final java.util.concurrent.atomic.AtomicBoolean driftCheckFailing = new java.util.concurrent.atomic.AtomicBoolean();

    Future<Boolean> driftCheck() {
        synchronized (driftLock) {
            if (driftRunning != null) {
                if (driftNext == null) driftNext = Promise.promise();
                return driftNext.future();
            }
            var promise = Promise.<Boolean>promise();
            driftRunning = promise.future();
            startDriftCheck(promise);
            return promise.future();
        }
    }

    private void startDriftCheck(Promise<Boolean> promise) {
        vertx.executeBlocking(this::hasConfigChangedSinceLoad, false).onComplete(ar -> {
            if (ar.failed()) {
                // Once per run of failures: the CLI polls /health, and drift is then reported as none
                if (driftCheckFailing.compareAndSet(false, true)) {
                    ProxyLog.warn("Could not check whether config.yaml changed since it was read, so /health"
                            + " reports no change: " + ar.cause());
                }
            } else {
                driftCheckFailing.set(false);
            }
            Promise<Boolean> next;
            synchronized (driftLock) {
                next = driftNext;
                driftNext = null;
                driftRunning = next == null ? null : next.future();
                if (next != null) startDriftCheck(next);
            }
            promise.handle(ar);
        });
    }

    private void writeHealthResponse(HttpServerRequest req, boolean configDrifted) {
        var resp = req.response();
        if (resp.ended() || resp.closed()) return;
        var info = BuildInfo.instance();
        var err = authError;
        var hostCaller = isHostCaller(req);
        var body = "{\"status\":\"ok\""
                + ",\"version\":\"" + info.version() + "\""
                + ",\"displayVersion\":\"" + escapeJson(info.displayVersion()) + "\""
                + ",\"gitSha\":\"" + info.gitSha() + "\""
                + ",\"runtime\":\"" + escapeJson(info.runtime()) + "\""
                + ",\"caFingerprint\":\"" + caFingerprint + "\""
                + ",\"configDrifted\":" + configDrifted
                + ",\"dnsConfigured\":" + dnsConfigured
                + (err != null ? ",\"authError\":\"" + escapeJson(err) + "\"" : "")
                // Lets the CLI signal this process (SIGUSR1: re-read the instance list)
                // without fuser scanning every process on the host to find it.
                + (hostCaller ? ",\"pid\":" + ProcessHandle.current().pid() : "")
                // Host-only too: which exposed ports something else holds is the host's business
                + (hostCaller ? unboundHostPortsJson() : "")
                // Host-only: the reason names host paths, such as the VM's vsock socket
                + (hostCaller ? incusErrorJson() : "")
                // Host-only: why config.yaml could not be read, so the proxy serves without it (#2848)
                + (hostCaller ? configUnreadableJson() : "")
                + "}";
        resp.putHeader("Content-Type", "application/json")
                .end(body);
    }

    /** {@code ,"configUnreadable":"..."}: why the config.yaml in use could not be read, or nothing. */
    private String configUnreadableJson() {
        var reason = configState.config().unreadableReason();
        return reason == null ? "" : ",\"configUnreadable\":\"" + escapeJson(reason) + "\"";
    }

    /**
     * {@code ,"incusError":"..."}: why the instance list cannot be read from Incus, which refuses
     * every credential proof until it can (#2386), or nothing.
     */
    private String incusErrorJson() {
        var registry = instanceRegistry;
        var problem = registry == null ? null : registry.listingProblem();
        if (problem == null) return "";
        // Without instance traffic nothing lists again, so the next status would repeat a
        // failure Incus has since recovered from; rate-limited like a miss, never waited for
        if (registry.wantsMissRefresh()) scheduleRegistryRefresh(registry);
        return ",\"incusError\":\"" + escapeJson(problem) + "\"";
    }

    /** {@code ,"unboundHostPorts":[...]}: the listed exposed ports the relay could not bind, or nothing. */
    private String unboundHostPortsJson() {
        var unbound = hostPortRelay.unbound();
        if (unbound.isEmpty()) return "";
        return unbound.keySet().stream().sorted().map(String::valueOf)
                .collect(java.util.stream.Collectors.joining(",", ",\"unboundHostPorts\":[", "]"));
    }

    /** What the health server answers a request with. */
    enum HealthRoute { HEALTH, ACTIVITY, CREDENTIAL_PROOFS, NOT_FOUND, METHOD_NOT_ALLOWED }

    /**
     * The health server's routing. It only reads: a write to the proxy's state is never one
     * address check away from the bridge, which every container reaches (design/proxy.md "The proxy
     * holds no configuration of its own", #935). {@code /activity} is the host's only: a
     * container gets the 404 of an unknown path, since what its neighbours do is none of its
     * business, whatever the method.
     */
    static HealthRoute healthRoute(io.vertx.core.http.HttpMethod method, String path,
                                   java.util.function.BooleanSupplier hostCaller) {
        var route = switch (path) {
            case "/health" -> HealthRoute.HEALTH;
            case "/activity" -> hostCaller.getAsBoolean() ? HealthRoute.ACTIVITY : HealthRoute.NOT_FOUND;
            case "/credential-proofs" -> hostCaller.getAsBoolean() ? HealthRoute.CREDENTIAL_PROOFS : HealthRoute.NOT_FOUND;
            case null, default -> HealthRoute.NOT_FOUND;
        };
        return route == HealthRoute.NOT_FOUND || method == io.vertx.core.http.HttpMethod.GET
                || method == io.vertx.core.http.HttpMethod.HEAD ? route : HealthRoute.METHOD_NOT_ALLOWED;
    }

    private void routeHealth(HttpServerRequest req) {
        switch (healthRoute(req.method(), req.path(), () -> isHostCaller(req))) {
            case HEALTH -> handleHealthCheck(req);
            case ACTIVITY -> sendActivity(req);
            case CREDENTIAL_PROOFS -> {
                var registry = instanceRegistry;
                var name = req.getParam("instance");
                var state = registry == null || name == null ? null : registry.proofState(name);
                if (state == null) req.response().setStatusCode(404).end();
                else req.response().putHeader("Content-Type", "application/json").end(
                        "{\"generation\":\"" + escapeJson(state.generation()) + "\",\"verifierHash\":\""
                                + escapeJson(state.verifierHash()) + "\"}");
            }
            case NOT_FOUND -> req.response().setStatusCode(404).end();
            case METHOD_NOT_ALLOWED -> req.response().setStatusCode(405).putHeader("Allow", "GET, HEAD").end();
        }
    }

    /**
     * Each instance's model calls and traffic ({@link ApiActivity}), and how well the proxy tells
     * them apart (#1586); {@link #healthRoute} keeps it the host's.
     */
    private void sendActivity(HttpServerRequest req) {
        var registry = instanceRegistry;
        var known = registry == null ? new InstanceRegistry.Incarnations(Map.of(), 0, java.util.Set.of()) : registry.incarnations();
        var activity = apiActivity.snapshot(known.byName(), known.view());
        var unplaced = known.running().stream()
                .filter(name -> activity.of(name).traffic().total().requests() == 0).sorted().toList();
        var lastMiss = lastAddressMissAt.get();
        var placement = new ProxyActivity.Placement(refusedProofs.get(), refusedAddressMisses.get(),
                registry != null && registry.listingUnavailable(), unplaced, lastMiss == 0 ? null : java.time.Instant.ofEpochMilli(lastMiss));
        req.response()
                .putHeader("Content-Type", "application/json")
                .end(activity.placed(placement).throttledBy(upstream.throttles.snapshot()).toJson(refusedInjections.get()));
    }

    private static boolean isHostCaller(HttpServerRequest req) {
        return isHostCaller(hostAddressOf(req.remoteAddress()), hostAddressOf(req.localAddress()));
    }

    /**
     * Whether a health request comes from the host rather than a container. Containers reach
     * this endpoint too (it listens on the bridge address), so host-only details such as the
     * PID are withheld from them. The host reaches it over loopback (macOS) or from the bridge
     * address itself; a container's source address is its own, which
     * {@code security.ipv4_filtering} stops it from spoofing.
     */
    static boolean isHostCaller(String remote, String local) {
        if (remote == null || remote.isEmpty()) return false;
        if (remote.equals(local) || "127.0.0.1".equals(remote) || "::1".equals(remote)) return true;
        try {
            return java.net.InetAddress.ofLiteral(remote).isLoopbackAddress();
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    boolean hasConfigChangedSinceLoad() {
        return !configFingerprint.isCurrent();
    }

    /** The directories of tool definitions the running config was read from, for the watcher. */
    java.util.List<java.nio.file.Path> toolDirs() {
        return configFingerprint.toolDirs();
    }

    /** {@code s} as the inside of a JSON string; every control character escaped, which strict JSON requires. */
    static String escapeJson(String s) {
        var out = new StringBuilder(s.length() + 8);
        for (int i = 0; i < s.length(); i++) {
            var c = s.charAt(i);
            switch (c) {
                case '\\' -> out.append("\\\\");
                case '"' -> out.append("\\\"");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }
        return out.toString();
    }


    // --- Debug logging helpers ---

    private static String dumpRequest(HttpServerRequest req) {
        var sb = new StringBuilder();
        sb.append(req.method()).append(' ').append(req.uri())
                .append(' ').append(req.version() == HttpVersion.HTTP_1_1 ? "HTTP/1.1" : "HTTP/1.0")
                .append('\n');
        for (var entry : req.headers()) {
            sb.append(entry.getKey()).append(": ").append(entry.getValue()).append('\n');
        }
        return sb.toString();
    }

    private static String dumpResponse(HttpClientResponse resp) {
        var sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(resp.statusCode())
                .append(' ').append(resp.statusMessage()).append('\n');
        for (var entry : resp.headers()) {
            sb.append(entry.getKey()).append(": ").append(entry.getValue()).append('\n');
        }
        return sb.toString();
    }
}
