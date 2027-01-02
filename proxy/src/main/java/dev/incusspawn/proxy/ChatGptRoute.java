package dev.incusspawn.proxy;

import dev.incusspawn.config.AccountResolver;
import dev.incusspawn.config.AccountShape;
import dev.incusspawn.config.Jjq;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.http.ServerWebSocketHandshake;
import io.vertx.core.http.WebSocketConnectOptions;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * A ChatGPT session's requests from Codex in an instance (#1332): the real session stays on the
 * host ({@link ChatGptSessionStore}), the guest holds proof-bearing placeholders
 * ({@link ChatGptProof}, {@link ChatGptPlaceholders}), and this is where one becomes the other.
 *
 * <h3>Which requests</h3>
 * Only requests that <em>claim</em> to be isx's -- an isx access placeholder as the bearer, or an
 * isx refresh placeholder in a token request -- are handled here; everything else to these hosts is
 * relayed untouched, so a browser or a user's own {@code codex login} sees a transparent proxy.
 * A claimed request then has to pass, in this order, each failure answered here and never relayed:
 * <ol>
 *   <li>its shape: one {@code Authorization}, one {@code Host} that is the TLS name, no encoded or
 *       dot segments, nothing that could make the allowlist and upstream read a path differently
 *       (400);</li>
 *   <li>the allowlist, {@link Operation}: method and exact path, nothing else (403);</li>
 *   <li>the caller: the instance at the source address, bound to the account it is served, and
 *       the proof it presents matching that binding's verifier (401);</li>
 *   <li>the session: still the one the binding was made for, so a sign-in again invalidates every
 *       proof made before it, and a refresh never upgrades one (401).</li>
 * </ol>
 *
 * <h3>Refresh</h3>
 * Codex refreshes when its access token is about to expire or a request was refused. The guest's
 * request is relayed with the real refresh token in place of the placeholder, only when the real
 * token needs it -- within {@link #REFRESH_WINDOW_SECONDS} of expiry, or after a 401 from the
 * backend -- and otherwise answered here from the current session. Concurrent refreshes of one
 * session share one upstream call. The result is committed only to the session it started from
 * ({@link ChatGptSessionStore#commit}); one the account signed in again or was removed since is
 * discarded, its new refresh token revoked, and the request fails.
 *
 * <p>At most one refresh of a session goes upstream per {@link #MIN_UPSTREAM_INTERVAL_MILLIS}, so no
 * guest can turn its requests into a stream of refreshes at OpenAI.
 *
 * <p>This is an experimental compatibility mechanism built from Codex's source: it shows that isx
 * works with the tested client, not that OpenAI supports the integration.
 */
final class ChatGptRoute {

    static final String CHATGPT = ChatGptAccounts.CHATGPT;
    static final String AUTH = ChatGptAccounts.AUTH;
    /** Codex's OAuth client id (codex-rs {@code CLIENT_ID}): a refresh naming another is not Codex's. */
    static final String CODEX_CLIENT_ID = ChatGptAccounts.CODEX_CLIENT_ID;
    /** Codex refreshes 5 minutes before expiry; the real token is refreshed in the same window. */
    static final long REFRESH_WINDOW_SECONDS = 300;
    /**
     * At most one refresh of a session goes upstream in this long; any other is answered here. A
     * guest asks whenever its token looks close to expiry, and a short-lived real token (or one the
     * backend keeps refusing) would otherwise turn every request into a refresh at OpenAI.
     */
    static final long MIN_UPSTREAM_INTERVAL_MILLIS = 30_000;
    private static final int MAX_AUTH_BODY = 64 * 1024;
    private static final String HINT = " (isx, #1332)";
    /** The only query {@link Operation#MODELS} may carry. */
    private static final Pattern MODELS_QUERY = Pattern.compile("client_version=[0-9A-Za-z.+-]{1,64}");
    /** An OAuth error code as OpenAI sends it; anything else counts as no code. */
    private static final Pattern ERROR_CODE = Pattern.compile("[A-Za-z0-9_.-]{1,64}");

    /** What a claimed request may do. Nothing else is relayed with a credential. */
    enum Operation {
        RESPONSES(CHATGPT, HttpMethod.POST, "/backend-api/codex/responses", null),
        RESPONSES_WEBSOCKET(CHATGPT, HttpMethod.GET, "/backend-api/codex/responses", null),
        MODELS(CHATGPT, HttpMethod.GET, "/backend-api/codex/models", MODELS_QUERY),
        /** Workspace discovery, which Codex needs before a turn: allowed on #1332, no query. */
        ACCOUNTS_CHECK(CHATGPT, HttpMethod.GET, "/backend-api/wham/accounts/check", null),
        /**
         * The workspace's managed policies, which an Enterprise plan's Codex must load before it
         * starts (codex-rs cloud-config {@code plan_requires_managed_config}: the failure is
         * fatal, unlike its other refused calls). The answer is relayed as it came -- the
         * workspace's own policies, delivered to the account it belongs to.
         */
        CONFIG_BUNDLE(CHATGPT, HttpMethod.GET, "/backend-api/wham/config/bundle", null),
        REFRESH(AUTH, HttpMethod.POST, "/oauth/token", null),
        REVOKE(AUTH, HttpMethod.POST, "/oauth/revoke", null);

        final String host;
        final HttpMethod method;
        final String path;
        /** The whole query this operation may carry, or null for none. */
        final Pattern query;

        Operation(String host, HttpMethod method, String path, Pattern query) {
            this.host = host;
            this.method = method;
            this.path = path;
            this.query = query;
        }

        private static final Operation[] ALL = values();

        /**
         * The operation a request target names, or null. {@code target} has already passed
         * {@link #safeTarget}, so plain string comparison is what upstream will see too.
         */
        static Operation of(String host, HttpMethod method, String target, boolean webSocket) {
            var q = target.indexOf('?');
            var path = q < 0 ? target : target.substring(0, q);
            var query = q < 0 ? null : target.substring(q + 1);
            for (var op : ALL) {
                if (!op.host.equals(host) || !op.method.equals(method) || !op.path.equals(path)) continue;
                if ((op == RESPONSES_WEBSOCKET) != webSocket) continue;
                if (query == null || (op.query != null && op.query.matcher(query).matches())) return op;
            }
            return null;
        }
    }

    /**
     * Whether a request target is safe to match against the allowlist as plain text: origin-form,
     * only unreserved characters, no percent-encoding, no empty or dot segments. Anything a server
     * might decode or normalise into another path is refused, never normalised here.
     */
    static boolean safeTarget(String target) {
        return safeTarget(target, SAFE_TARGET);
    }

    /** As {@link #safeTarget(String)}, with {@code allowed} as the characters a target may hold. */
    static boolean safeTarget(String target, Pattern allowed) {
        if (target == null || target.isEmpty() || target.charAt(0) != '/') return false;
        if (!allowed.matcher(target).matches()) return false;
        int q = target.indexOf('?');
        int pathEnd = q < 0 ? target.length() : q;
        int segStart = 1;
        while (true) {
            int slash = target.indexOf('/', segStart);
            int segEnd = slash < 0 || slash >= pathEnd ? pathEnd : slash;
            int len = segEnd - segStart;
            if (len == 0
                    || (len == 1 && target.charAt(segStart) == '.')
                    || (len == 2 && target.charAt(segStart) == '.' && target.charAt(segStart + 1) == '.')) {
                return false;
            }
            if (segEnd == pathEnd) return true;
            segStart = segEnd + 1;
        }
    }

    private static final Pattern SAFE_TARGET = Pattern.compile("[A-Za-z0-9/._~+=&?-]{1,512}");
    /** Headers a claimed request may carry at most once: a second copy could be read either way. */
    private static final List<String> SINGLE_HEADERS = List.of("Authorization", "ChatGPT-Account-Id", "Host",
            "Content-Length", "Transfer-Encoding");

    private final MitmProxy proxy;
    private final Vertx vertx;
    private final ChatGptSessionStore store;
    /** One upstream refresh per session and generation at a time. */
    final SingleFlight<String, Refreshed> refreshes = new SingleFlight<>();
    /**
     * The tokens the backend refused, by session ({@link #sessionKey}) and generation: their session
     * may refresh now. Per generation, so a late 401 for a token a refresh has already replaced
     * marks nothing current.
     */
    private final Map<String, Set<Long>> refused = new ConcurrentHashMap<>();
    /** When each session last refreshed upstream, for {@link #MIN_UPSTREAM_INTERVAL_MILLIS}. */
    private final Map<String, Long> lastUpstream = new ConcurrentHashMap<>();
    /** Refusals already logged: each operation off the allowlist, each caller's wrong proof, once. */
    private final Set<String> loggedRefusals = ConcurrentHashMap.newKeySet();

    private volatile JqValue configTree = JqValues.parse("{}");
    private volatile AccountShape shape = AccountShape.UNDECLARED;
    private volatile boolean enabled;

    ChatGptRoute(MitmProxy proxy, Vertx vertx, ChatGptSessionStore store) {
        this.proxy = proxy;
        this.vertx = vertx;
        this.store = store;
    }

    /** Takes on a config: the route is active only while some {@code openai} account is a ChatGPT one. */
    void useConfig(JqValue tree, AccountShape openaiShape) {
        configTree = tree;
        shape = openaiShape == null ? AccountShape.UNDECLARED : openaiShape;
        enabled = ChatGptAccounts.enabledBy(tree);
    }

    boolean handles(String domain) {
        return enabled && ChatGptAccounts.DOMAINS.contains(domain);
    }

    // --- HTTP ---

    /**
     * @param byProofAlone whether a caller at an address that names no instance may be identified
     *                     by the proof it presents (macOS, #2497)
     * @param identified told the instance a proof named, so its flow is counted as that instance's
     * @param started when the client last heard from the proxy, as {@code Upstream.relayRequest} counts it
     */
    void handle(HttpServerRequest req, String domain, String sourceAddress, boolean byProofAlone,
                java.util.function.Consumer<InstanceRegistry.Caller> identified, long started) {
        if (domain.equals(AUTH) && req.method() == HttpMethod.POST
                && (Operation.REFRESH.path.equals(req.path()) || Operation.REVOKE.path.equals(req.path()))) {
            // The claim is in the body: read it, bounded, before deciding. A body too large to be
            // a token request is nobody's placeholder, and streams through untouched.
            if (declaredLength(req) > MAX_AUTH_BODY) {
                proxy.upstream.relayRequest(req, domain, started);
                return;
            }
            readTokenRequest(req).onSuccess(body -> {
                if (!body.toString().contains(ChatGptProof.MARKER)) {
                    proxy.upstream.relayBuffered(req, domain, body);
                    return;
                }
                var op = allowed(req, domain, sourceAddress);
                if (op == Operation.REFRESH) {
                    refresh(req, body, sourceAddress, byProofAlone, identified);
                } else if (op == Operation.REVOKE) {
                    // A guest's 'codex logout' must never end the host's session: answered here, to
                    // an instance bound to a session, whatever token it names (it holds no real one)
                    var token = revokedToken(body);
                    var digest = ChatGptProof.refreshDigestOf(token);
                    if (digest == null) digest = ChatGptProof.accessDigestOf(token);
                    var named = digest;
                    // Without a proof, the address alone names the caller; on macOS nothing does
                    proven(req, sourceAddress, byProofAlone, identified, op, named == null ? List.of() : List.of(named), binding -> true, binding -> {
                        ProxyLog.info("Answering a ChatGPT token revocation from " + describe(sourceAddress)
                                + " locally; the host session is untouched");
                        req.response().putHeader("Content-Type", "application/json").end("{}");
                    });
                }
            });
            return;
        }
        if (!claims(req.headers())) {
            proxy.upstream.relayRequest(req, domain, started);
            return;
        }
        // Everything a claimed backend request is judged on is in its head: its body is not read
        // until the caller has proved it may send one, and then it streams, never held whole
        var op = allowed(req, domain, sourceAddress);
        if (op == null) {
            stopReading(req);
            return;
        }
        if (Upstream.hasBody(req)) req.pause();
        var digest = ChatGptProof.accessDigestOf(bearer(req.getHeader("Authorization")));
        proven(req, sourceAddress, byProofAlone, identified, op, java.util.Collections.singletonList(digest), binding -> ChatGptProof.matches(digest, binding.accessSha256()),
                binding -> forwardBackend(req, binding, op, sourceAddress, started));
    }

    static long declaredLength(HttpServerRequest req) {
        try {
            var length = req.getHeader("Content-Length");
            return length == null ? -1 : Long.parseLong(length.strip());
        } catch (NumberFormatException e) {
            return Long.MAX_VALUE;
        }
    }

    /**
     * A token request's body, read into memory only up to {@link #MAX_AUTH_BODY}: past that it is
     * answered 413 and no more of it is read, so a guest cannot make the shared proxy hold more.
     * A client that waits for {@code 100 Continue} is sent one first. The returned future
     * completes only with a whole body; every failure is answered here.
     */
    static Future<Buffer> readTokenRequest(HttpServerRequest req) {
        var promise = Promise.<Buffer>promise();
        if ("100-continue".equalsIgnoreCase(req.getHeader("Expect"))) req.response().writeContinue();
        var body = Buffer.buffer();
        req.handler(chunk -> {
            // A chunked body has no length to judge up front: it is counted as it arrives
            if (body.length() + chunk.length() > MAX_AUTH_BODY) {
                tooLarge(req);
                return;
            }
            body.appendBuffer(chunk);
        });
        req.exceptionHandler(e -> { if (!req.response().ended()) req.response().setStatusCode(400).end(); });
        req.endHandler(v -> { if (!req.response().ended()) promise.tryComplete(body); });
        return promise.future();
    }

    static void tooLarge(HttpServerRequest req) {
        var resp = req.response();
        if (resp.ended() || resp.closed()) return;
        resp.setStatusCode(413).putHeader("Connection", "close").end();
        stopReading(req);
    }

    /**
     * After an answer that leaves the rest of the body unread: stop reading it. Paused, the
     * connection pushes back on the sender rather than have the proxy drain it, and it is not
     * reused; the client or the idle timeout ends it. Closing it at once instead could reset it
     * before the answer was read, while the client still sends.
     */
    static void stopReading(HttpServerRequest req) {
        if (!req.isEnded()) req.pause();
    }

    /** The {@code token} a revocation names, or "" when the body is no JSON object holding one. */
    private static String revokedToken(Buffer body) {
        try {
            return Jjq.parseForeign(body.getBytes(), "the guest's revocation").pathText("token", "");
        } catch (RuntimeException e) {
            return "";
        }
    }

    /** Whether a request's headers claim an isx access placeholder. */
    private static boolean claims(MultiMap headers) {
        for (var value : headers.getAll("Authorization")) {
            if (ChatGptProof.claimsAccess(bearer(value))) return true;
        }
        return false;
    }

    /**
     * Checks a claimed request's shape (400) and the allowlist (403), both read off its head.
     * Returns the operation, or null after answering a refusal.
     */
    private Operation allowed(HttpServerRequest req, String domain, String sourceAddress) {
        var resp = req.response();
        if (!req.isEnded()) {
            // A refusal leaves the body unread (see stopReading): the connection is not reused
            resp.putHeader("Connection", "close");
        }
        var shapeProblem = shapeProblem(req.headers(), domain, req.uri(), CallerCheck.rawSni(req));
        if (shapeProblem != null) {
            refuse(resp, 400, "invalid_request", shapeProblem);
            return null;
        }
        var op = Operation.of(domain, req.method(), req.uri(), false);
        if (op == null) {
            var what = req.method() + " " + req.path();
            warnOnce("Refusing " + domain + " " + what + " for " + describe(sourceAddress)
                    + ": not an operation ChatGPT sessions allow (#1332)");
            refuse(resp, 403, "forbidden", "isx did not send " + what + ": with a ChatGPT account, the proxy sends only the requests Codex makes");
            return null;
        }
        return op;
    }

    /**
     * Hands {@code then} the caller's binding, if the instance at {@code sourceAddress} is bound
     * to the account it is served and {@code proof} holds for it; otherwise answers 401. A refusal
     * right after a start may come from a registry snapshot that predates it, so it gets
     * {@link CallerCheck}'s one throttled refresh and one more try, as {@code isx mcp} and host
     * routes do.
     */
    private void proven(HttpServerRequest req, String sourceAddress, boolean byProofAlone,
                        java.util.function.Consumer<InstanceRegistry.Caller> identified, Operation op,
                        java.util.Collection<String> digests,
                        java.util.function.Predicate<InstanceRegistry.ChatGptBinding> proof,
                        java.util.function.Consumer<InstanceRegistry.ChatGptBinding> then) {
        var registry = proxy.instanceRegistry();
        if (registry == null) {
            refuseProof(req.response(), op, sourceAddress, "no ChatGPT session is bound to this instance");
            return;
        }
        CallerCheck.identify(vertx, proxy.upstream.clock, req, registry, r -> {
            var named = named(r, sourceAddress, byProofAlone, digests);
            return named != null && proof.test(named.binding()) ? named : null;
        }, named -> {
            if (named != null) {
                identified.accept(named.caller());
                then.accept(named.binding());
            } else {
                refuseProof(req.response(), op, sourceAddress, named(registry, sourceAddress, byProofAlone, digests) == null
                        ? (byProofAlone ? "no running instance's current ChatGPT binding holds this proof"
                                : "no ChatGPT session is bound to this instance")
                        : "the proof is not this instance's current one");
            }
        });
    }

    /**
     * Why a claimed request's shape is refused, or null. Upstream must see exactly what the
     * allowlist matched: one of each header that names the credential or frames the body, a Host
     * that is the TLS name, and a target that no server decodes into another path.
     */
    static String shapeProblem(MultiMap headers, String domain, String target, String sni) {
        return shapeProblem(headers, domain, target, sni, SAFE_TARGET);
    }

    /** As above, with {@code safeTarget} as the characters a target may hold ({@link GoogleAuthRoute}'s paths hold ':'). */
    static String shapeProblem(MultiMap headers, String domain, String target, String sni, Pattern safeTarget) {
        for (var name : SINGLE_HEADERS) {
            var values = headers.getAll(name);
            if (values.size() > 1 || (values.size() == 1 && values.getFirst().indexOf(',') >= 0)) {
                return "more than one " + name;
            }
        }
        if (headers.contains("Content-Length") && headers.contains("Transfer-Encoding")) {
            return "both Content-Length and Transfer-Encoding";
        }
        var host = headers.get("Host");
        if (host == null || !(host.equals(domain) || host.equals(domain + ":443"))) return "a Host that is not " + domain;
        // Fails closed: a claimed request with no TLS name is one this check cannot judge
        if (sni == null || !sni.equals(domain)) return "a TLS name that is not " + domain;
        if (!safeTarget(target, safeTarget)) return "a request target isx does not relay with a credential";
        return null;
    }

    // --- Backend ---

    /**
     * Relays a proven backend request, streaming its body, with the session's real token in place
     * of the guest's placeholder; a session that changed since the binding answers 401 instead.
     */
    private void forwardBackend(HttpServerRequest req, InstanceRegistry.ChatGptBinding binding, Operation op,
                                String sourceAddress, long started) {
        // The session first, so a request it refuses opens no upstream connection, and is refused
        // with its body still paused; one that cannot be read is no session to serve
        currentSession(binding).otherwise((SessionStore.Session<ChatGptSessionStore.Tokens>) null).onSuccess(session -> {
            if (session == null) {
                refuseProof(req.response(), op, sourceAddress, SESSION_CHANGED);
                return;
            }
            proxy.upstream.relayRequest(req, CHATGPT, new Upstream.RelayHooks(upReq -> {
                proxy.upstream.copyRequestHeaders(req, upReq, CHATGPT);
                upReq.putHeader("Authorization", "Bearer " + session.tokens().accessToken());
                upReq.putHeader("ChatGPT-Account-Id", session.tokens().accountId());
                return Future.succeededFuture(true);
            }, upResp -> { if (upResp.statusCode() == 401) markRefused(session); }, null, null), started);
        });
    }

    // --- Refresh ---

    /**
     * A refresh's outcome: the session's tokens after it, or why the caller gets none.
     * {@code retryHeaders}: when to try again, upstream's with its 429, or the throttle's own (#2309).
     */
    record Refreshed(ChatGptSessionStore.Tokens tokens, String sessionId, int status, String code,
                             String message, List<Map.Entry<String, String>> retryHeaders) {
        static final String NOT_THIS_SESSION =
                "the ChatGPT session is not the one this instance's proofs were made for, or the refresh was refused";

        static Refreshed ok(SessionStore.Session<ChatGptSessionStore.Tokens> session) {
            return new Refreshed(session.tokens(), session.sessionId(), 200, null, null, List.of());
        }

        static Refreshed refused(int status, String code) {
            return refused(status, code, NOT_THIS_SESSION);
        }

        static Refreshed refused(int status, String code, String message) {
            return new Refreshed(null, null, status, code, message, List.of());
        }
    }

    private void refresh(HttpServerRequest req, Buffer body, String sourceAddress, boolean byProofAlone,
                         java.util.function.Consumer<InstanceRegistry.Caller> identified) {
        var resp = req.response();
        JqValue parsed;
        try {
            parsed = "application/x-www-form-urlencoded".equals(req.getHeader("Content-Type"))
                    ? piRefresh(body.toString())
                    : Jjq.parseForeign(body.getBytes(), "the guest's token request");
        } catch (RuntimeException e) {
            parsed = null;
        }
        if (!(parsed instanceof JqObject request) || !isCodexRefresh(request)
                || !"refresh_token".equals(request.pathText("grant_type", ""))
                || !CODEX_CLIENT_ID.equals(request.pathText("client_id", ""))) {
            // Not the request the tested Codex sends: fail closed rather than guess what it means
            warnOnce("Refusing a ChatGPT token request from " + describe(sourceAddress)
                    + ": not the refresh request isx recognises (#1332)");
            refuse(resp, 400, "invalid_request", "unrecognised token request");
            return;
        }
        var digest = ChatGptProof.refreshDigestOf(request.pathText("refresh_token", ""));
        proven(req, sourceAddress, byProofAlone, identified, Operation.REFRESH, java.util.Collections.singletonList(digest), binding -> ChatGptProof.matches(digest, binding.refreshSha256()),
                binding -> refresh(req, request, binding, digest));
    }

    // Pi sends these three URL-safe fields in this order. Never forward guest form data.
    private static JqObject piRefresh(String body) {
        String prefix = "grant_type=refresh_token&refresh_token=";
        String suffix = "&client_id=" + CODEX_CLIENT_ID;
        if (!body.startsWith(prefix) || !body.endsWith(suffix)) return null;
        String token = body.substring(prefix.length(), body.length() - suffix.length());
        if (ChatGptProof.refreshDigestOf(token) == null) return null;
        return JqObject.builder(3)
                .put("grant_type", JqString.of("refresh_token"))
                .put("refresh_token", JqString.of(token))
                .put("client_id", JqString.of(CODEX_CLIENT_ID)).build();
    }

    /** The keys Codex's refresh body holds; see {@link #REFRESH_REASONS} for the optional one. */
    private static final Set<String> REFRESH_KEYS = Set.of("client_id", "grant_type", "refresh_token");

    /**
     * The values of the optional {@code refresh_reason} Codex 0.166 adds to its refresh body, a
     * diagnostic it reports to OpenAI (rust-v0.166.0, {@code codex-rs/login/src/oauth/client.rs}).
     * Relayed as the guest sent it; any other value is no request isx recognises.
     */
    private static final Set<String> REFRESH_REASONS =
            Set.of("proactive_expiry", "scheduled", "unauthorized_recovery", "forced");

    /** Whether {@code request} has exactly the keys of a Codex refresh, with a known reason if any. */
    private static boolean isCodexRefresh(JqObject request) {
        var keys = request.keys();
        if (keys.equals(REFRESH_KEYS)) return true;
        var reason = request.path("refresh_reason");
        return keys.size() == REFRESH_KEYS.size() + 1 && keys.containsAll(REFRESH_KEYS)
                && reason.isString() && REFRESH_REASONS.contains(reason.asText());
    }

    /** A recognised refresh from a caller that proved it may make it. */
    private void refresh(HttpServerRequest req, JqObject request, InstanceRegistry.ChatGptBinding binding,
                         String digest) {
        var resp = req.response();
        var proofs = new ChatGptProof.Proofs(ChatGptProof.accessFromRefresh(digest), digest);
        currentSession(binding).compose(session -> {
            if (session == null) return Future.succeededFuture(Refreshed.refused(401, "invalid_grant"));
            var key = sessionKey(session);
            var expiresIn = secondsLeft(session);
            var tokenRefused = isRefused(session);
            var due = expiresIn <= REFRESH_WINDOW_SECONDS || tokenRefused;
            if (!due) return Future.succeededFuture(Refreshed.ok(session));
            var usable = works(expiresIn, tokenRefused);
            var tokenKey = tokenKey(session);
            // A token that no longer works waits for a refresh already upstream for it, whatever
            // the throttle would say; one that still works is never made to share its failure
            if (usable) {
                if (refreshes.isInFlight(tokenKey)) return Future.succeededFuture(Refreshed.ok(session));
            } else {
                // Joined only, never started here: a refresh that ended since leaves the throttle to decide
                var running = refreshes.joinRunning(tokenKey);
                if (running != null) return running;
            }
            var last = lastUpstream.get(key);
            var waitMillis = last == null ? 0 : MIN_UPSTREAM_INTERVAL_MILLIS - (System.currentTimeMillis() - last);
            if (waitMillis > 0) {
                // Throttled: a token that still works is answered with. One that has expired, or
                // that the backend has just refused, would only send Codex round a refresh-and-401
                // loop with a bearer known to be bad: it gets a refresh that committed since this
                // caller read the session, if there is one, and otherwise is told to try again later
                return usable ? Future.succeededFuture(Refreshed.ok(session))
                        : vertx.executeBlocking(() -> newerOrLater(session, waitMillis), false);
            }
            if (!usable) return refreshes.join(tokenKey, () -> upstreamRefresh(req, session, request));
            // Started only, never joined: one another caller started since stays its alone
            var started = refreshes.startIfIdle(tokenKey, () -> upstreamRefresh(req, session, request));
            return started != null ? started : Future.succeededFuture(Refreshed.ok(session));
        }).onComplete(ar -> {
            if (ar.failed()) {
                ProxyLog.warn("ChatGPT refresh failed: " + ar.cause().getMessage());
                refuse(resp, 502, "server_error", "the refresh could not be completed");
                return;
            }
            var outcome = ar.result();
            // Only for the session this caller's proofs were made for: never upgrade them to another
            if (outcome.status() != 200 || !binding.sessionId().equals(outcome.sessionId())) {
                refuse(resp, outcome.status() == 200 ? 401 : outcome.status(),
                        outcome.code() == null ? "invalid_grant" : outcome.code(),
                        outcome.message() == null ? Refreshed.NOT_THIS_SESSION : outcome.message(),
                        outcome.retryHeaders());
                return;
            }
            String answer;
            try {
                answer = ChatGptPlaceholders.refreshResponse(outcome.tokens(), proofs);
            } catch (RuntimeException e) {
                // A stored token that is no JWT: say so, rather than leave the guest waiting
                ProxyLog.warn("Cannot answer a ChatGPT refresh for account '" + binding.account() + "': " + e.getMessage());
                refuse(resp, 502, "server_error", "the session's tokens could not be read");
                return;
            }
            resp.putHeader("Content-Type", "application/json").end(answer);
        });
    }

    /** One refresh of {@code session} upstream, with the guest's request as its template. */
    private Future<Refreshed> upstreamRefresh(HttpServerRequest req, SessionStore.Session<ChatGptSessionStore.Tokens> session,
                                              JqObject guestRequest) {
        var key = sessionKey(session);
        return vertx.executeBlocking(() -> store.beginRefresh(session), false).compose(begun -> {
            // Another refresh of the session landed first: answer from it, if it is still this session
            if (!begun) return vertx.executeBlocking(() -> current(session), false);
            pruneOtherSessions(session.account(), key);
            lastUpstream.put(key, System.currentTimeMillis());
            // The guest's body, key for key, with the one substitution
            var substituted = JqObject.builder(3);
            guestRequest.forEach((k, v) -> substituted.put(k,
                    k.equals("refresh_token") ? JqString.of(session.tokens().refreshToken()) : v));
            var body = Buffer.buffer(substituted.build().toJsonString());
            var options = new RequestOptions().setMethod(HttpMethod.POST).setHost(AUTH).setPort(443).setURI("/oauth/token")
                    .setIdleTimeout(TOKEN_TIMEOUT_MILLIS);
            return proxy.upstream.requestWithAsyncDns(options).compose(upReq -> {
                proxy.upstream.copyBufferedRequestHeaders(req, upReq, AUTH);
                upReq.headers().remove("Authorization");
                // The answer is parsed here, and the upstream client does not decompress
                upReq.putHeader("Accept-Encoding", "identity");
                upReq.putHeader("Content-Type", "application/json");
                upReq.putHeader("Content-Length", String.valueOf(body.length()));
                return upReq.send(body).compose(upResp -> {
                            proxy.upstream.throttles.answered(AUTH, upResp.statusCode());
                            return Upstream.readBoundedBody(upResp, MAX_AUTH_RESPONSE_BYTES)
                                    // A refusal is settled by its status, however large its page: it rotated nothing
                                    .recover(e -> upResp.statusCode() == 200 ? Future.failedFuture(e)
                                            : Future.succeededFuture(Buffer.buffer()))
                                    .map(b -> new RefreshAnswer(upResp.statusCode(), b,
                                            upResp.statusCode() == 429 ? Upstream.retryHeaders(upResp.headers()) : List.of()));
                        })
                        .compose(answer -> vertx.executeBlocking(() -> settle(session, answer), false),
                                // Sent but its answer lost: OpenAI may have rotated the token. The record of
                                // the attempt stays, and the next refresh says so if it is refused.
                                e -> {
                                    ProxyLog.warn("ChatGPT refresh for account '" + session.account()
                                            + "' got no answer: " + e.getMessage());
                                    return Future.failedFuture(e);
                                });
            }, e -> vertx.executeBlocking(() -> {
                // Never sent: nothing can have rotated, so the attempt is not left on record
                store.abandonRefresh(session);
                return (Refreshed) null;
            }, false).transform(ignored -> Future.failedFuture(e)));
        });
    }

    /** OpenAI's answer to a refresh, with the headers that say when to try again. */
    private record RefreshAnswer(int status, Buffer body, List<Map.Entry<String, String>> retryHeaders) {}

    /** Commits or discards what OpenAI answered a refresh of {@code session} with. Blocks. */
    private Refreshed settle(SessionStore.Session<ChatGptSessionStore.Tokens> session, RefreshAnswer refreshAnswer) {
        var status = refreshAnswer.status();
        var answer = refreshAnswer.body();
        if (status != 200) {
            store.abandonRefresh(session);
            var code = errorCode(answer);
            ProxyLog.warn("ChatGPT refresh for account '" + session.account() + "' refused upstream: HTTP "
                    + status + (code == null ? "" : " " + code));
            if (status != 400 && status != 401) {
                // Rate limits and server errors say nothing about the token: Codex may retry, when OpenAI
                // said it may. Its body is not passed on: it answered a request bearing the host's token
                return status == 429
                        ? new Refreshed(null, null, 429, "server_error", NOT_NOW, refreshAnswer.retryHeaders())
                        : Refreshed.refused(502, "server_error", NOT_NOW);
            }
            if (code != null && (code.startsWith("refresh_token_") || code.equals("invalid_grant"))
                    && isDefaultAccount(session.account())) {
                proxy.setAuthError(authErrorPrefix(session.account())
                        + "can no longer be refreshed (" + code + ")"
                        + (session.refreshing() != null ? ", after a refresh that was interrupted at "
                                + session.refreshing() : "") + ". Sign in again.", "isx init");
            }
            return Refreshed.refused(status, code == null ? "invalid_grant" : code);
        }
        JqValue tokens;
        try {
            tokens = Jjq.parseForeign(answer.getBytes(), "OpenAI's refresh answer");
        } catch (RuntimeException e) {
            tokens = JqValues.parse("{}");
        }
        var refreshed = new ChatGptSessionStore.Tokens(
                tokens.pathText("id_token", session.tokens().idToken()),
                tokens.pathText("access_token", ""),
                tokens.pathText("refresh_token", ""),
                session.tokens().accountId());
        if (refreshed.accessToken().isEmpty() || refreshed.refreshToken().isEmpty()) {
            // OpenAI said yes, so it may have rotated the token: the record of the attempt stays
            ProxyLog.warn("ChatGPT refresh for account '" + session.account() + "' answered without tokens");
            return Refreshed.refused(502, "server_error", NOT_NOW);
        }
        var commit = store.commit(session, refreshed);
        if (commit != SessionStore.Commit.COMMITTED) {
            ProxyLog.warn("Discarding a ChatGPT refresh for account '" + session.account() + "': the session "
                    + (commit == SessionStore.Commit.GONE ? "was removed" : "changed") + " while it ran");
            revoke(refreshed.refreshToken());
            return current(session);
        }
        // Committed: no earlier token of the session matters any more, late 401s for it included.
        // Only here: an answer taken from another write's tokens refreshed nothing
        refused.remove(sessionKey(session));
        // Only an error this account raised: a working ChatGPT session says nothing about Claude's
        proxy.clearAuthErrorStartingWith(authErrorPrefix(session.account()));
        return new Refreshed(refreshed, session.sessionId(), 200, null, null, List.of());
    }

    /** How an error about {@code account}'s session begins, so that only its own success clears it. */
    private static String authErrorPrefix(String account) {
        return "The ChatGPT session of openai account '" + account + "' ";
    }

    /**
     * Whether {@code account} is the {@code openai} account the host itself is served: like
     * {@code MitmProxy}'s {@code usesDefaultCredentials()}, only that one may raise the host-wide
     * "sign in again". A pinned instance's broken session is reported to that instance.
     */
    private boolean isDefaultAccount(String account) {
        return account.equals(effectiveAccount(null));
    }

    /** The {@code openai} account served for {@code pinned} (null: none), or null when none can be. */
    private String effectiveAccount(String pinned) {
        try {
            return AccountResolver.effectiveAccount(configTree, ChatGptAccounts.NAMESPACE, shape, pinned);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static final int MAX_AUTH_RESPONSE_BYTES = 64 * 1024;
    private static final long TOKEN_TIMEOUT_MILLIS = 30_000;

    /** Best effort: the refresh token of a chain nobody holds any more. */
    private void revoke(String refreshToken) {
        var body = Buffer.buffer(JqObject.builder(3)
                .put("token", JqString.of(refreshToken))
                .put("token_type_hint", JqString.of("refresh_token"))
                .put("client_id", JqString.of(CODEX_CLIENT_ID))
                .build().toJsonString());
        var options = new RequestOptions().setMethod(HttpMethod.POST).setHost(AUTH).setPort(443).setURI("/oauth/revoke")
                .setIdleTimeout(TOKEN_TIMEOUT_MILLIS);
        proxy.upstream.requestWithAsyncDns(options)
                .compose(upReq -> upReq.putHeader("Content-Type", "application/json").send(body))
                .onSuccess(upResp -> proxy.upstream.throttles.answered(AUTH, upResp.statusCode()))
                .onFailure(e -> ProxyLog.warn("Could not revoke a discarded ChatGPT refresh token: " + e.getMessage()));
    }

    private static String errorCode(Buffer answer) {
        try {
            var root = Jjq.parseForeign(answer.getBytes(), "OpenAI's refresh error");
            var error = root.path("error");
            var code = error.isString() ? error.asText() : error.pathText("code", "");
            if (code.isEmpty()) code = root.pathText("code", "");
            return ERROR_CODE.matcher(code).matches() ? code : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    // --- WebSocket ---

    /**
     * A WebSocket to one of these hosts; returns whether it took {@code flow} over, as
     * {@code MitmProxy.relayWebSocketWith} does: accepted, or its caller still being decided, when
     * a later refusal ends the flow here. Unclaimed sockets go back to the ordinary relay.
     */
    boolean handleWebSocket(ServerWebSocketHandshake ws, String domain, String sourceAddress, boolean byProofAlone,
                            java.util.function.Consumer<InstanceRegistry.Caller> identified, ApiActivity.Flow flow) {
        if (!claims(ws.headers())) return proxy.relayWebSocketWith(ws, domain, flow, Future.succeededFuture(options -> {}), status -> {});
        var problem = shapeProblem(ws.headers(), domain, ws.uri(), CallerCheck.rawSni(ws));
        if (problem != null) {
            warnOnce("Refusing a ChatGPT WebSocket from " + describe(sourceAddress) + ": " + problem);
            ws.reject(400);
            return false;
        }
        var op = Operation.of(domain, HttpMethod.GET, ws.uri(), true);
        if (op == null) {
            warnOnce("Refusing WebSocket " + domain + ws.path() + " for " + describe(sourceAddress)
                    + ": not an operation ChatGPT sessions allow (#1332)");
            ws.reject(403);
            return false;
        }
        var digest = ChatGptProof.accessDigestOf(bearer(ws.headers().get("Authorization")));
        var registry = proxy.instanceRegistry();
        if (registry == null) {
            warnOnce("Refusing a ChatGPT WebSocket from " + describe(sourceAddress) + ": no valid proof");
            ws.reject(401);
            return false;
        }
        // Decided like an HTTP call (#1800): a snapshot from before the instance's start is
        // listed again, so from here this method owns the flow and ends it on every refusal
        CallerCheck.identify(vertx, proxy.upstream.clock, registry, r -> validAccessCaller(r, sourceAddress, byProofAlone, digest), named -> {
            if (named == null) {
                warnOnce("Refusing a ChatGPT WebSocket from " + describe(sourceAddress) + ": no valid proof");
                flow.end();
                MitmProxy.rejectIfUndecided(ws, 401);
                return;
            }
            var accepted = false;
            try {
                accepted = relayAuthenticatedWebSocket(ws, domain, named, identified, flow);
            } finally {
                if (!accepted) flow.end();
            }
        }, e -> {
            ProxyLog.error("Refusing WebSocket to " + domain + " for " + describe(sourceAddress) + ": " + e.getClass().getSimpleName());
            flow.end();
            MitmProxy.rejectIfUndecided(ws, 502);
        });
        return true;
    }

    private InstanceRegistry.ChatGptCaller validAccessCaller(InstanceRegistry registry, String sourceAddress,
                                                             boolean byProofAlone, String digest) {
        var named = named(registry, sourceAddress, byProofAlone, java.util.Collections.singletonList(digest));
        var binding = named == null ? null : named.binding();
        return binding != null && ChatGptProof.matches(digest, binding.accessSha256()) ? named : null;
    }

    private boolean relayAuthenticatedWebSocket(ServerWebSocketHandshake ws, String domain,
                                                InstanceRegistry.ChatGptCaller named,
                                                java.util.function.Consumer<InstanceRegistry.Caller> identified,
                                                ApiActivity.Flow flow) {
        identified.accept(named.caller());
        var dialled = new java.util.concurrent.atomic.AtomicReference<SessionStore.Session<ChatGptSessionStore.Tokens>>();
        return proxy.relayWebSocketWith(ws, domain, flow, currentSession(named.binding()).map(session -> {
            if (session == null) throw new IllegalStateException(SESSION_CHANGED);
            dialled.set(session);
            return (java.util.function.Consumer<WebSocketConnectOptions>) options -> {
                options.putHeader("Authorization", "Bearer " + session.tokens().accessToken());
                options.putHeader("ChatGPT-Account-Id", session.tokens().accountId());
            };
        }), status -> {
            // Refused like an HTTP request would be: the session may refresh upstream now
            if (status == 401 && dialled.get() != null) markRefused(dialled.get());
        });
    }

    // --- Shared ---

    /**
     * The caller's binding, if the instance at {@code sourceAddress} (on macOS, the one the presented
     * {@code digests} name, #2497) is bound to a ChatGPT account that is the {@code openai} account it is served now. Non-blocking.
     */
    private InstanceRegistry.ChatGptCaller named(InstanceRegistry registry, String sourceAddress, boolean byProofAlone,
                                                 java.util.Collection<String> digests) {
        var named = registry == null ? null : registry.chatGptCaller(sourceAddress, digests, byProofAlone);
        if (named == null) return null;
        var binding = named.binding();
        var caller = named.accounts();
        if (!caller.instanceName().equals(binding.instanceName())) return null;
        var account = effectiveAccount(caller.accountsByNamespace().get(ChatGptAccounts.NAMESPACE));
        if (account == null || !account.equals(binding.account())
                || !ChatGptAccounts.isChatGpt(configTree.path(ChatGptAccounts.NAMESPACE).path("accounts").path(account))) return null;
        return named;
    }

    /** The account's session, read now, if it is still the one {@code binding} was made for; else null. */
    private Future<SessionStore.Session<ChatGptSessionStore.Tokens>> currentSession(InstanceRegistry.ChatGptBinding binding) {
        return vertx.executeBlocking(() -> {
            var session = store.read(binding.account());
            return session != null && session.sessionId().equals(binding.sessionId()) ? session : null;
        }, false);
    }

    private static final String SESSION_CHANGED =
            "the ChatGPT session changed or is gone; start a new login shell once isx has delivered new credentials";

    private static final String NOT_NOW = "OpenAI could not refresh the session just now; try again shortly";

    /**
     * What a throttled refresh of {@code session}, whose token no longer works, answers with: a
     * generation of the same session committed since the caller read it, if its token works, else
     * a 503 whose {@code Retry-After} is the rest of the throttle, {@code waitMillis} in whole seconds
     * rounded up, so a client that waits as told is not throttled again; a 401 once the account's
     * session is another. Blocks; package-private for tests.
     */
    Refreshed newerOrLater(SessionStore.Session<ChatGptSessionStore.Tokens> session, long waitMillis) {
        var now = store.read(session.account());
        if (now == null || !now.sessionId().equals(session.sessionId())) return forget(session);
        // A newer token the backend has refused, or that has expired, is no better than the caller's
        if (now.generation() > session.generation() && works(now)) {
            return Refreshed.ok(now);
        }
        var retryAfter = String.valueOf(Math.max(1, (waitMillis + 999) / 1000));
        return new Refreshed(null, null, 503, "temporarily_unavailable",
                "a refresh of the session went upstream moments ago and left no token that works yet; try again shortly",
                List.of(Map.entry("Retry-After", retryAfter)));
    }

    /**
     * What a refresh of {@code session} that another write overtook answers with: the account's
     * current tokens if it is still the same session at a later generation, else a refusal. Never
     * another session's: a sign-in again does not upgrade old proofs. Blocks.
     */
    private Refreshed current(SessionStore.Session<ChatGptSessionStore.Tokens> session) {
        var now = store.read(session.account());
        if (now != null && now.sessionId().equals(session.sessionId())) return Refreshed.ok(now);
        return forget(session);
    }

    /** {@code session} is no longer the account's: drop what is kept about it, and refuse. */
    private Refreshed forget(SessionStore.Session<ChatGptSessionStore.Tokens> session) {
        refused.remove(sessionKey(session));
        lastUpstream.remove(sessionKey(session));
        return Refreshed.refused(401, "invalid_grant");
    }

    /** Seconds until {@code session}'s access token expires; negative once it has. */
    private static long secondsLeft(SessionStore.Session<ChatGptSessionStore.Tokens> session) {
        return ChatGptPlaceholders.expiry(session.tokens().accessToken()) - System.currentTimeMillis() / 1000;
    }

    /** Whether {@code session}'s token can still be used: the backend has not refused it, and it has not expired. */
    private boolean works(SessionStore.Session<ChatGptSessionStore.Tokens> session) {
        return works(secondsLeft(session), isRefused(session));
    }

    private static boolean works(long secondsLeft, boolean refused) {
        return secondsLeft > 0 && !refused;
    }

    /** Whether the backend has refused {@code session}'s token at its generation. */
    private boolean isRefused(SessionStore.Session<ChatGptSessionStore.Tokens> session) {
        return refused.getOrDefault(sessionKey(session), Set.of()).contains(session.generation());
    }

    private static String sessionKey(SessionStore.Session<ChatGptSessionStore.Tokens> session) {
        return sessionKey(session.account(), session.sessionId());
    }

    private static String sessionKey(String account, String sessionId) {
        return account + ":" + sessionId;
    }

    /** One token of a session: the session at one generation. */
    private static String tokenKey(SessionStore.Session<ChatGptSessionStore.Tokens> session) {
        return sessionKey(session) + "@" + session.generation();
    }

    /** Tests only: whether any token of the account's session {@code sessionId} is recorded as refused. */
    boolean refuses(String account, String sessionId) {
        return refused.containsKey(sessionKey(account, sessionId));
    }

    /**
     * The backend refused {@code session}'s token at its generation. One atomic update of an
     * immutable set: a concurrent clear can never leave the mark in a set the map no longer holds.
     */
    private void markRefused(SessionStore.Session<ChatGptSessionStore.Tokens> session) {
        refused.compute(sessionKey(session), (k, generations) -> {
            var marked = new java.util.HashSet<>(generations == null ? Set.of() : generations);
            marked.add(session.generation());
            return Set.copyOf(marked);
        });
    }

    /**
     * Drops state for superseded session IDs of {@code account}, e.g. after external {@code isx init}.
     * Only a refresh calls it, once {@code beginRefresh} confirmed {@code activeKey} is the current
     * session: a late 401 for an old session must never clear the live one's marks or throttle.
     */
    private void pruneOtherSessions(String account, String activeKey) {
        var prefix = account + ":";
        refused.keySet().removeIf(k -> k.startsWith(prefix) && !k.equals(activeKey));
        lastUpstream.keySet().removeIf(k -> k.startsWith(prefix) && !k.equals(activeKey));
    }

    private void warnOnce(String message) {
        // Bounded: a guest chooses the paths it is refused for
        if (loggedRefusals.size() > 1024) loggedRefusals.clear();
        if (loggedRefusals.add(message)) ProxyLog.warn(message);
    }

    private void refuseProof(HttpServerResponse resp, Operation op, String sourceAddress, String why) {
        // Once per caller and reason: a guest can send wrong proofs as fast as it likes
        warnOnce("Refusing a ChatGPT " + op.path + " request from " + describe(sourceAddress) + ": " + why);
        refuse(resp, 401, op == Operation.REFRESH ? "invalid_grant" : "unauthorized", why);
    }

    /** An answer in the shape OpenAI's errors take, so Codex classifies it as it would theirs. */
    private static void refuse(HttpServerResponse resp, int status, String code, String message) {
        refuse(resp, status, code, message, List.of());
    }

    /** {@code retryHeaders}: upstream's, with the 429 they came with. */
    private static void refuse(HttpServerResponse resp, int status, String code, String message,
                               List<Map.Entry<String, String>> retryHeaders) {
        if (resp.ended() || resp.closed()) return;
        retryHeaders.forEach(header -> resp.headers().add(header.getKey(), header.getValue()));
        resp.setStatusCode(status).putHeader("Content-Type", "application/json")
                .end(JqObject.builder(1).put("error", JqObject.builder(2)
                        .put("code", JqString.of(code))
                        .put("message", JqString.of(message + HINT)).build()).build().toJsonString());
    }

    private String describe(String sourceAddress) {
        return proxy.describeCaller(sourceAddress);
    }

    static String bearer(String authorization) {
        if (authorization == null) return null;
        return authorization.regionMatches(true, 0, "Bearer ", 0, 7) ? authorization.substring(7).strip() : null;
    }
}
