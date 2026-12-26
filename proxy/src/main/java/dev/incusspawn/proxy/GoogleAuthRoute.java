package dev.incusspawn.proxy;

import dev.incusspawn.config.AccountResolver;
import dev.incusspawn.config.AccountShape;
import dev.incusspawn.config.Jjq;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.vertx.core.Future;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.RequestOptions;

import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Antigravity CLI's Google sign-in for an instance whose {@code gemini} account is
 * {@code type: google} (#2443): the session stays on the host ({@link GoogleSessionStore}), the
 * guest holds look-alikes carrying a digest the proxy can verify ({@link GooglePlaceholders}),
 * and this route is where a look-alike becomes the session's token, as {@link ChatGptRoute} is
 * for Codex.
 *
 * <h3>Which requests</h3>
 * Only requests that <em>claim</em> to be isx's -- an isx access placeholder as the bearer, or
 * an isx refresh placeholder in a token request -- are served, plus the one request that creates
 * a session: agy's exchange of the code the user pasted after signing in, from an instance on
 * such an account. Any other sign-in from such an instance is refused, at each host that issues
 * Google tokens ({@link #isTokenRequest}, #2715): relayed, Google's real tokens would land in the
 * guest. Everything else to these hosts is relayed untouched, so a sign-in in an
 * instance whose account is an API key sees a transparent proxy. A claimed request has to pass,
 * each failure answered here and never relayed: its shape ({@link ChatGptRoute#shapeProblem},
 * 400); its path, {@code /v1internal...} on the Code Assist hosts and {@code /oauth2/v2/userinfo}
 * on {@code www.googleapis.com}, nothing on the other hosts (403); and its caller, the instance the digest proves
 * ({@link InstanceRegistry#prove}) or the run the proxy minted it for, whose {@code gemini}
 * account is a Google one with a session (401).
 *
 * <h3>The host is the boundary at the backend, not a method list</h3>
 * agy calls dozens of {@code /v1internal} methods, and a release adds more; every one reaches the
 * user's own Antigravity data, at the two hosts whose TLS name the request must match. The
 * session's token has the {@code cloud-platform} scope, so what matters is that the proxy sends
 * it to those hosts and nowhere else.
 *
 * <h3>Sign-in</h3>
 * agy exchanges the pasted code at {@code oauth2.googleapis.com/token} with its own client id and
 * secret, so isx holds neither. The exchange is relayed as sent when the caller is an instance on
 * a Google account, and Google's answer becomes that account's session, replacing an earlier one.
 * On macOS the address names no instance, so the sign-in is held to the one instance that proved
 * itself and was told to sign in moments before ({@link #signInAccount}); an exchange the proxy
 * cannot attribute is refused, never relayed. So is an oversized token request.
 * The guest gets placeholders carrying a digest minted for this run: the proxy holds no
 * credential seed, so it cannot mint the instance's own proof, and the next login's script
 * ({@code AntigravitySetup.LOGIN_SCRIPT}) replaces it with that proof. A minted digest lives in
 * memory for {@link #PENDING_DIGEST_TTL_MILLIS}, bound to the caller's address where there is one.
 *
 * <h3>Refresh</h3>
 * agy refreshes when its token has expired, which the look-alikes' times make it do when the real
 * one has. The guest's request is relayed with the real refresh token in place of the placeholder
 * only when the real token needs it, within {@link #REFRESH_WINDOW_SECONDS} of expiry or after a
 * 401 from the backend, and otherwise answered from the session. Google does not rotate the
 * refresh token, so a lost answer costs nothing, but one refresh per session goes upstream at a
 * time and at most one per {@link #MIN_UPSTREAM_INTERVAL_MILLIS}, as for ChatGPT. One that Google
 * refuses for what the guest wrote, such as its client secret, is that request's alone (#3853):
 * only its instance waits, and a caller that had joined it goes again with its own.
 *
 * <h3>Two sign-ins</h3>
 * Since 1.5.30 agy signs in with another OAuth client and names a {@code scope} in both requests (#3805).
 * Its refresh token can mint more scopes than agy asks for, so {@link KeptClient} lists the exact
 * scopes each client's requests name and any other request is refused. The token its code exchange
 * answers with only names the user, so the session keeps it as expired and agy's next refresh, which
 * follows at once, brings the one the backend takes. Google refreshes a token for the client it was
 * issued to alone, so a refresh by the other client is answered from the session or refused here.
 *
 * <p>Built from probes of agy 1.5.12 and 1.6.4 against a stub of Google's endpoints: they show that
 * isx works with the tested clients, not that Google supports the integration.
 */
final class GoogleAuthRoute {

    static final String TOKEN = GoogleAccounts.TOKEN;
    static final String USERINFO = GoogleAccounts.USERINFO;
    static final String STS = GoogleAccounts.STS;

    /**
     * An OAuth client whose sign-in isx keeps on the host, and the scopes its requests name.
     *
     * @param exchange the scopes of its code exchange; empty when it sends no {@code scope}
     * @param refresh  each set of scopes a refresh of its may name; empty when it sends no {@code scope}
     */
    record KeptClient(Set<String> exchange, Set<Set<String>> refresh) {}

    private static final String CLOUD_PLATFORM = "https://www.googleapis.com/auth/cloud-platform";
    private static final String USERINFO_EMAIL = "https://www.googleapis.com/auth/userinfo.email";
    private static final String USERINFO_PROFILE = "https://www.googleapis.com/auth/userinfo.profile";
    private static final String CCLOG = "https://www.googleapis.com/auth/cclog";
    private static final String EXPERIMENTS = "https://www.googleapis.com/auth/experimentsandconfigs";
    private static final String AICODE = "https://www.googleapis.com/auth/aicode";
    /** agy's clients by id, public in every sign-in URL it prints: a request naming another is not agy's. */
    private static final Map<String, KeptClient> KEPT_CLIENTS = Map.of(
            GoogleAccounts.LEGACY_CLIENT_ID, new KeptClient(Set.of(), Set.of()),
            GoogleAccounts.UNIFIED_CLIENT_ID, new KeptClient(Set.of("openid", USERINFO_EMAIL), Set.of(
                    Set.of(CLOUD_PLATFORM, USERINFO_EMAIL, USERINFO_PROFILE, CCLOG, EXPERIMENTS),
                    Set.of(CLOUD_PLATFORM, USERINFO_EMAIL, USERINFO_PROFILE, CCLOG, EXPERIMENTS, AICODE))));
    static final Set<String> KEPT_CLIENT_IDS = KEPT_CLIENTS.keySet();
    /** Where agy's sign-in sends the browser; the code shown there is what the user pastes. */
    static final String AGY_REDIRECT_URI = "https://antigravity.google/oauth-callback";
    static final long REFRESH_WINDOW_SECONDS = 300;
    static final long MIN_UPSTREAM_INTERVAL_MILLIS = 30_000;
    /** How long a digest minted at sign-in is honoured: the run that signed in, until a login replaces it. */
    static final long PENDING_DIGEST_TTL_MILLIS = 24L * 60 * 60 * 1000;
    /** How many minted digests the proxy keeps at once. */
    static final int MAX_PENDING = 64;
    private static final int MAX_TOKEN_BODY = 64 * 1024;
    private static final String HINT = " (isx, #2443)";
    /** The characters a target may hold here: {@link ChatGptRoute}'s, and ':' for {@code /v1internal:method}. */
    private static final Pattern SAFE_TARGET = Pattern.compile("[A-Za-z0-9/._~+=&?:-]{1,512}");
    /** The Code Assist API: one of its methods, or a resource under it. */
    private static final Pattern BACKEND_PATH = Pattern.compile("/v1internal(:[A-Za-z0-9]+|/[A-Za-z0-9/._-]+)");
    private static final Set<String> USERINFO_PATHS = Set.of("/oauth2/v1/userinfo", "/oauth2/v2/userinfo", "/oauth2/v3/userinfo");
    /** Where each host issues tokens, as written: Workload Identity's {@code /v1/token} on {@link #STS} is not judged. */
    private static final Map<String, Set<String>> TOKEN_PATHS = Map.of(TOKEN, Set.of("/token"),
            USERINFO, Set.of("/oauth2/v3/token", "/oauth2/v4/token"), STS, Set.of("/v1/oauthtoken"));
    /** The header that makes Google run a request as the method it names (checked live, #2715); no client isx keeps sends it. */
    private static final String METHOD_OVERRIDE = "X-HTTP-Method-Override";
    private static final String DEVICE_CODE_PATH = "/device/code";
    private static final Set<HttpMethod> BACKEND_METHODS = Set.of(HttpMethod.GET, HttpMethod.POST, HttpMethod.PUT,
            HttpMethod.PATCH, HttpMethod.DELETE);
    /** The form agy's code exchange and refresh send, key for key, beside the {@code scope} of a client that names one. */
    private static final Set<String> EXCHANGE_KEYS = Set.of("client_id", "client_secret", "code", "code_verifier",
            "grant_type", "redirect_uri");
    private static final Set<String> REFRESH_KEYS = Set.of("client_id", "client_secret", "grant_type", "refresh_token");
    private static final Pattern ERROR_CODE = Pattern.compile("[A-Za-z0-9_.-]{1,64}");

    /** How long an instance that was told to sign in may complete the sign-in: the browser step takes a while. */
    static final long SIGN_IN_WINDOW_MILLIS = 15L * 60 * 1000;

    /**
     * A digest minted at sign-in: whose account, instance, address (null where the address named
     * no instance) and incarnation it stands for, until when.
     */
    private record Pending(String account, String instance, String address, String incarnation, long expiresAt) {}

    /** The caller a claimed request was verified as: its instance and account, the digest it presented, and its registry identity. */
    record Binding(String account, String digest, String instance, InstanceRegistry.Caller caller) {}

    /** An instance that proved itself and found its Google account without a session it can use: the one a sign-in may be for. */
    private record SigningIn(String account, String incarnation, long expiresAt) {}

    private final MitmProxy proxy;
    private final io.vertx.core.Vertx vertx;
    private final GoogleSessionStore store;
    /** One upstream refresh per session and generation at a time. */
    final SingleFlight<String, Refreshed> refreshes = new SingleFlight<>();
    /** The sessions whose token the backend refused, by {@link #sessionKey} and generation. */
    private final Map<String, Set<Long>> refused = new ConcurrentHashMap<>();
    private final Map<String, Long> lastUpstream = new ConcurrentHashMap<>();
    /** By instance name: when Google last refused a refresh for what that instance sent ({@link #refusesTheRequest}). */
    private final Map<String, Long> lastRefusedRequest = new ConcurrentHashMap<>();
    private final Map<String, Pending> pending = new ConcurrentHashMap<>();
    /** By instance name: those told to sign in ({@link #toldToSignIn}) within {@link #SIGN_IN_WINDOW_MILLIS}. */
    private final Map<String, SigningIn> signingIn = new ConcurrentHashMap<>();
    private final Set<String> loggedRefusals = ConcurrentHashMap.newKeySet();

    private volatile JqValue configTree = JqValues.parse("{}");
    private volatile AccountShape shape = AccountShape.UNDECLARED;
    private volatile boolean enabled;

    GoogleAuthRoute(MitmProxy proxy, io.vertx.core.Vertx vertx, GoogleSessionStore store) {
        this.proxy = proxy;
        this.vertx = vertx;
        this.store = store;
    }

    /** Takes on a config: the route is active only while some {@code gemini} account is a Google one. */
    void useConfig(JqValue tree, AccountShape geminiShape) {
        configTree = tree;
        shape = geminiShape == null ? AccountShape.UNDECLARED : geminiShape;
        enabled = GoogleAccounts.enabledBy(tree);
    }

    boolean handles(String domain) {
        return enabled && GoogleAccounts.DOMAINS.contains(domain);
    }

    /**
     * @param byProofAlone whether a caller at this address may be identified by what it presents
     *                     alone (macOS, #1582), as {@code MitmProxy.routeRequest} decides it
     * @param identified   told the instance a proof or sign-in named, so its flow is counted as that instance's
     * @param started      when the client last heard from the proxy, as {@code Upstream.relayRequest} counts it
     */
    void handle(HttpServerRequest req, String domain, String sourceAddress, boolean byProofAlone,
                Consumer<InstanceRegistry.Caller> identified, long started) {
        if (claimsBearer(req)) {
            handleClaimed(req, domain, sourceAddress, byProofAlone, identified, started);
            return;
        }
        if (isTokenRequest(req, domain)) {
            Runnable relay = () -> proxy.upstream.relayRequest(req, domain, started);
            if (domain.equals(TOKEN) && DEVICE_CODE_PATH.equals(req.path())) {
                refuseForGoogleCaller(req, domain, sourceAddress, byProofAlone, identified, null, relay);
                return;
            }
            var odd = unreadableTokenRequest(req, domain);
            if (odd != null) {
                refuseForGoogleCaller(req, domain, sourceAddress, byProofAlone, identified, odd, relay);
                return;
            }
            // A token request is never this large; one relayed unread would be the one way an
            // instance on a Google account could get Google's real tokens into its own files
            if (ChatGptRoute.declaredLength(req) > MAX_TOKEN_BODY) {
                warnOnce("Refusing an oversized Google token request from " + describe(sourceAddress) + " (#2443)");
                ChatGptRoute.tooLarge(req);
                return;
            }
            ChatGptRoute.readTokenRequest(req).onSuccess(body -> handleTokenRequest(req, domain, body, sourceAddress, byProofAlone, identified));
            return;
        }
        proxy.upstream.relayRequest(req, domain, started);
    }

    /** A request whose bearer claims to be isx's: served with the session's token, or answered here. */
    private void handleClaimed(HttpServerRequest req, String domain, String sourceAddress, boolean byProofAlone,
                               Consumer<InstanceRegistry.Caller> identified, long started) {
        var digest = GooglePlaceholders.digestOf(ChatGptRoute.bearer(req.getHeader("Authorization")));
        // Everything a claimed request is judged on is in its head: its body is not read until
        // the caller has proved it may send one, and then it streams, never held whole
        if (!allowed(req, domain, sourceAddress)) {
            ChatGptRoute.stopReading(req);
            return;
        }
        if (Upstream.hasBody(req)) req.pause();
        proven(req, sourceAddress, byProofAlone, identified, digest, binding -> forward(req, domain, binding, sourceAddress, started));
    }

    /** Whether any {@code Authorization} header claims an isx placeholder, well-formed or not. */
    private static boolean claimsBearer(HttpServerRequest req) {
        for (var value : req.headers().getAll("Authorization")) {
            if (GooglePlaceholders.claims(ChatGptRoute.bearer(value))) return true;
        }
        return false;
    }

    /** Checks a claimed request's shape (400) and its path (403), both read off its head. */
    private boolean allowed(HttpServerRequest req, String domain, String sourceAddress) {
        var resp = req.response();
        if (!req.isEnded()) resp.putHeader("Connection", "close");
        var problem = ChatGptRoute.shapeProblem(req.headers(), domain, req.uri(), CallerCheck.rawSni(req), SAFE_TARGET);
        if (problem != null) {
            refuse(resp, 400, "invalid_request", problem);
            return false;
        }
        // Each host by name: the session's token has the cloud-platform scope, so a host this
        // does not name (the token hosts) must never be sent it, whatever the path
        var ok = GoogleAccounts.BACKENDS.contains(domain)
                ? BACKEND_METHODS.contains(req.method()) && BACKEND_PATH.matcher(req.path()).matches()
                : domain.equals(USERINFO) && req.method() == HttpMethod.GET && USERINFO_PATHS.contains(req.path());
        if (!ok) {
            var what = req.method() + " " + req.path();
            warnOnce("Refusing " + domain + " " + what + " for " + describe(sourceAddress)
                    + ": not a request Google sign-ins allow (#2443)");
            refuse(resp, 403, "forbidden", "isx did not send " + what + ": with a Google account, the proxy sends only the requests Antigravity CLI makes");
        }
        return ok;
    }

    // --- The caller ---

    /**
     * Hands {@code then} the caller's account, if {@code digest} is a proof of the instance at
     * {@code sourceAddress} or a digest minted for a sign-in from there, and that instance's
     * {@code gemini} account is a Google one; otherwise answers 401. A refusal right after a start
     * may come from a registry listing that predates it, so it gets {@link CallerCheck}'s one
     * throttled refresh and one more try.
     */
    private void proven(HttpServerRequest req, String sourceAddress, boolean byProofAlone,
                        Consumer<InstanceRegistry.Caller> identified, String digest,
                        Consumer<Binding> then) {
        var resp = req.response();
        if (digest == null) {
            refuseProof(resp, sourceAddress, "the placeholder is malformed");
            return;
        }
        var registry = proxy.instanceRegistry();
        if (registry == null) {
            refuseProof(resp, sourceAddress, "no instance is known to the proxy");
            return;
        }
        CallerCheck.identify(vertx, proxy.upstream.clock, req, registry, r -> provenBinding(r, sourceAddress, digest, byProofAlone), binding -> {
            if (binding != null) {
                identified.accept(binding.caller());
                then.accept(binding);
            } else {
                refuseProof(resp, sourceAddress, "the proof is not this instance's current one, or its gemini account is not a Google one");
            }
        });
    }

    /** The instance {@code digest} proves at {@code sourceAddress} and its Google account, or null. Non-blocking. */
    private Binding provenBinding(InstanceRegistry registry, String sourceAddress, String digest, boolean byProofAlone) {
        var minted = pending.get(digest);
        // A failed listing keeps the attribution the minted check reads but no proofs, so a minted
        // digest waits for a listing too; a merely slow one still serves it, as prove serves known proofs
        if (minted != null && !registry.listingFailed()) {
            if (minted.expiresAt() < System.currentTimeMillis()) {
                pending.remove(digest);
            } else if (minted.address() == null || minted.address().equals(sourceAddress)) {
                // Held to the instance that signed in: at an address the registry names, that
                // instance on that account and incarnation (a later instance given the address is
                // not the run that signed in); at an address it does not name (macOS, only with
                // byProofAlone), that running instance on that same account and incarnation.
                var resolved = registry.resolve(sourceAddress);
                if (resolved != null) {
                    var known = resolved.accounts();
                    if (known.instanceName().equals(minted.instance())
                            && sameRun(resolved.incarnation(), minted.incarnation())
                            && minted.account().equals(googleAccountOf(known))) {
                        return new Binding(minted.account(), digest, minted.instance(), resolved);
                    }
                } else if (byProofAlone) {
                    var running = registry.runningCaller(minted.instance());
                    if (running != null
                            && sameRun(running.incarnation(), minted.incarnation())
                            && minted.account().equals(googleAccountOf(running.accounts()))) {
                        return new Binding(minted.account(), digest, minted.instance(), running);
                    }
                }
            }
        }
        var caller = registry.prove(sourceAddress, Map.of(GoogleAccounts.NAMESPACE, List.of(digest)), byProofAlone);
        var account = caller == null ? null : googleAccountOf(caller.accounts());
        return account == null ? null : new Binding(account, digest, caller.accounts().instanceName(), caller);
    }

    /**
     * Whether two incarnations name the same run: an empty one, from a listing that lacked
     * {@code created_at}, cannot tell a recreated instance from the one before it, so it never matches.
     */
    private static boolean sameRun(String current, String recorded) {
        return !current.isEmpty() && current.equals(recorded);
    }

    /**
     * {@code instance}'s effective {@code gemini} account when it is a Google one, else null. Null
     * too for a pin that names no usable account: where that must not pass for a key account, ask
     * {@link #standingOf}.
     */
    private String googleAccountOf(InstanceRegistry.InstanceAccounts instance) {
        if (instance == null) return null;
        try {
            return googleAccount(instance);
        } catch (AccountResolver.UnknownAccountException e) {
            return null;
        }
    }

    private String googleAccount(InstanceRegistry.InstanceAccounts instance) {
        var tree = configTree;
        var account = AccountResolver.effectiveAccount(tree, GoogleAccounts.NAMESPACE, shape,
                instance.accountsByNamespace().get(GoogleAccounts.NAMESPACE));
        return GoogleAccounts.isGoogleAccount(tree, account) ? account : null;
    }

    /** What a caller is to a sign-in isx does not keep: only {@link #OTHER}'s is relayed. */
    private enum Standing {
        /** An instance on a key account: its Google sign-ins are its own. */
        OTHER,
        /** An instance on a Google account. */
        GOOGLE,
        /** An instance whose pinned account is gone or incomplete, which may have been a Google one. */
        UNUSABLE_PIN,
        /** On macOS, any instance, while one that is not {@link #OTHER} runs. */
        PERHAPS_GOOGLE,
        /** Nobody the proxy can judge: the instances could not be listed. */
        UNLISTED
    }

    /** @param caller the instance at the address, or null when the address names none */
    private record Judged(Standing standing, InstanceRegistry.Caller caller) {}

    private Standing standingOf(InstanceRegistry.InstanceAccounts instance) {
        try {
            return googleAccount(instance) == null ? Standing.OTHER : Standing.GOOGLE;
        } catch (AccountResolver.UnknownAccountException e) {
            return Standing.UNUSABLE_PIN;
        }
    }

    /**
     * Who sends a token request isx will not keep. Null, which {@link #placeCaller} takes
     * to list the instances once more, for an address the registry does not name: on Linux at
     * once, and where a proof alone may identify (macOS), where every instance has that address,
     * only while no running instance could be on a Google account.
     */
    private Judged judge(InstanceRegistry registry, String sourceAddress, boolean byProofAlone) {
        // Read first: were it read after the accounts, a listing that succeeds in between would vouch for old ones
        var listingFailed = registry.listingFailed();
        var resolved = registry.resolve(sourceAddress);
        if (resolved != null) {
            var standing = standingOf(resolved.accounts());
            // After a failed listing these are the earlier accounts: the instance may be on a Google one by now
            return new Judged(standing == Standing.OTHER && listingFailed ? Standing.UNLISTED : standing, resolved);
        }
        if (!byProofAlone) return null;
        var running = registry.runningInstances();
        if (!running.listed()) return new Judged(Standing.UNLISTED, null);
        return running.instances().stream().allMatch(i -> standingOf(i) == Standing.OTHER) ? null
                : new Judged(Standing.PERHAPS_GOOGLE, null);
    }

    /**
     * Hands {@code then} what {@code judge} says of the caller. A null from it, for a caller it
     * does not know, becomes {@code nobodys} only once a listing that started after the request
     * succeeded and {@code judge} was asked again from it: a listing can end after
     * {@link CallerCheck#identify} last asked. Without one it is {@code unlisted}, since a listing
     * that failed or hung may have missed an instance on a Google account.
     */
    <T> void placeCaller(HttpServerRequest req, InstanceRegistry registry, Function<InstanceRegistry, T> judge,
                         T unlisted, T nobodys, Consumer<T> then) {
        var wanted = registry.nextListing();
        CallerCheck.identify(vertx, proxy.upstream.clock, req, registry, judge, found -> {
            if (found == null) {
                found = registry.listedFrom(wanted) && registry.runningInstances().listed() ? judge.apply(registry) : unlisted;
            }
            then.accept(found == null ? nobodys : found);
        });
    }

    // --- Backend and userinfo ---

    /** Relays a proven request, streaming its body, with the session's token in place of the placeholder. */
    private void forward(HttpServerRequest req, String domain, Binding binding, String sourceAddress, long started) {
        currentSession(binding.account()).otherwise((SessionStore.Session<GoogleSessionStore.Tokens>) null).onSuccess(session -> {
            if (session == null) {
                toldToSignIn(binding);
                refuseProof(req.response(), sourceAddress, NOT_SIGNED_IN);
                return;
            }
            var backend = GoogleAccounts.BACKENDS.contains(domain);
            if (backend && session.tokens().expiry() == 0) {
                // The token only names the user until a refresh brings the backend's (#3805). Another
                // instance's look-alike may still be current, and Google's 403 would not make its agy refresh
                refuseProof(req.response(), sourceAddress, NOT_REFRESHED);
                return;
            }
            proxy.upstream.relayRequest(req, domain, new Upstream.RelayHooks(upReq -> {
                proxy.upstream.copyRequestHeaders(req, upReq, domain);
                upReq.putHeader("Authorization", "Bearer " + session.tokens().accessToken());
                return Future.succeededFuture(true);
            }, upResp -> { if (backend && upResp.statusCode() == 401) markRefused(session); }, null, null), started);
        });
    }

    // --- Token requests ---

    /**
     * Whether {@code req} may be asking Google for tokens, and so is read and judged: every POST
     * to {@link #TOKEN}; every POST under {@code /oauth2/} on {@link #USERINFO}, which serves
     * Drive, Cloud Storage and other APIs too; and on {@link #STS} every POST but Workload
     * Identity's {@code /v1/token}, which exchanges a credential the guest already holds, and
     * {@code /v1/introspect}, which describes a token it holds and issues none. A request
     * with a {@link #METHOD_OVERRIDE} counts as a POST whatever its method, since Google runs it as one.
     */
    private static boolean isTokenRequest(HttpServerRequest req, String domain) {
        if (req.method() != HttpMethod.POST && !req.headers().contains(METHOD_OVERRIDE)) return false;
        if (domain.equals(TOKEN)) return true;
        var uri = req.uri();
        if (domain.equals(STS)) {
            return !"/v1/token".equals(uri) && !uri.startsWith("/v1/token?") && !"/v1/introspect".equals(uri);
        }
        return domain.equals(USERINFO) && isUnderOauth2(uri);
    }

    /**
     * Whether a server could read {@code uri}'s path as one under {@code /oauth2/}: as written, or
     * once percent-decoded (more than once too), its slashes merged or not, its dot segments
     * resolved. Google answers paths spelled in such ways, as {@link #unreadableTokenRequest} says.
     */
    static boolean isUnderOauth2(String uri) {
        var path = uri;
        for (var i = 0; i < path.length(); i++) {
            if (path.charAt(i) == '?' || path.charAt(i) == '#') {
                path = path.substring(0, i);
                break;
            }
        }
        if (!path.startsWith("/")) {
            // Absolute form, http://host/path, which a server must accept too
            var scheme = path.indexOf("://");
            var start = scheme < 0 ? 0 : path.indexOf('/', scheme + 3);
            path = start < 0 ? "/" : path.substring(start);
        }
        for (var round = 0; round < 4; round++) {
            var plain = path.replace('\\', '/').toLowerCase(java.util.Locale.ROOT);
            if (plain.startsWith("/oauth2/") || resolveDots(plain, false).startsWith("/oauth2/")
                    || resolveDots(plain, true).startsWith("/oauth2/")) return true;
            var decoded = percentDecode(path);
            if (decoded.equals(path)) return false;
            path = decoded;
        }
        // Still encoded after this many rounds: no client writes a path so, and it is not judged safe
        return true;
    }

    /** {@code path} without its dot segments and {@code ;parameters}, and with {@code merge} without empty segments. */
    private static String resolveDots(String path, boolean merge) {
        var kept = new java.util.ArrayList<String>();
        var segments = path.split("/", -1);
        for (var i = 1; i < segments.length; i++) {
            var semicolon = segments[i].indexOf(';');
            var segment = semicolon < 0 ? segments[i] : segments[i].substring(0, semicolon);
            if (segment.equals("..")) {
                if (!kept.isEmpty()) kept.removeLast();
            } else if (!segment.equals(".") && !(merge && segment.isEmpty() && i < segments.length - 1)) {
                kept.add(segment);
            }
        }
        return "/" + String.join("/", kept);
    }

    /** {@code path} with each valid percent escape decoded once, and an invalid one left as it is. */
    private static String percentDecode(String path) {
        if (path.indexOf('%') < 0) return path;
        var out = new StringBuilder(path.length());
        for (var i = 0; i < path.length(); i++) {
            if (path.charAt(i) == '%' && i + 2 < path.length()
                    && HexFormat.isHexDigit(path.charAt(i + 1)) && HexFormat.isHexDigit(path.charAt(i + 2))) {
                out.append((char) HexFormat.fromHexDigits(path, i + 1, i + 3));
                i += 2;
            } else {
                out.append(path.charAt(i));
            }
        }
        return out.toString();
    }

    /**
     * Why the proxy could not read a token request as the form it judges, or null when it
     * can: a path other than the host's {@link #TOKEN_PATHS} or {@code /revoke} as written (Google
     * also answers {@code //token} and {@code /%74oken}), a query on a token path, a method
     * other than POST ({@link #METHOD_OVERRIDE}), a {@code Content-Encoding}, or a body that is not one form. Any of them could carry a code
     * exchange past {@link #handleTokenRequest}, or a revocation's look-alike, and with it the
     * instance's proof, to Google.
     */
    private static String unreadableTokenRequest(HttpServerRequest req, String domain) {
        var uri = req.uri();
        var isToken = TOKEN_PATHS.get(domain).contains(uri);
        var isRevoke = domain.equals(TOKEN) && (uri.equals("/revoke") || uri.startsWith("/revoke?"));
        if (!isToken && !isRevoke) return "unrecognised token endpoint request";
        if (req.method() != HttpMethod.POST) return "token request must be a POST";
        if (!req.headers().getAll("Content-Encoding").isEmpty()) return "encoded token request is not allowed";
        if (isToken || Upstream.hasBody(req)) {
            var contentTypes = req.headers().getAll("Content-Type");
            if (contentTypes.size() != 1 || !isFormUrlEncoded(contentTypes.getFirst())) {
                return "token request must be application/x-www-form-urlencoded";
            }
        }
        return null;
    }

    /**
     * A token request isx does not keep: refused for a caller on a Google account, and for one
     * that could be or that the proxy cannot place, since relayed it could bring Google's real
     * tokens into that guest (#2715). Relayed untouched, by {@code relay}, for any other caller
     * (an instance on a key account, a host process), whose request it is.
     *
     * @param unreadable why the proxy could not read the request, answered with a 400; null for
     *                   one it read, or need not read, as a sign-in isx does not keep, a 403
     */
    private void refuseForGoogleCaller(HttpServerRequest req, String domain, String sourceAddress, boolean byProofAlone,
                                       Consumer<InstanceRegistry.Caller> identified, String unreadable, Runnable relay) {
        var registry = proxy.instanceRegistry();
        if (registry == null) {
            refuseUnread(req, 403, "forbidden", NOT_LISTED);
            return;
        }
        // Paused before anything waits, as Upstream.relayRequest needs a body it may yet relay
        if (!req.isEnded()) req.pause();
        placeCaller(req, registry, r -> judge(r, sourceAddress, byProofAlone), new Judged(Standing.UNLISTED, null),
                new Judged(Standing.OTHER, null), judged -> {
            if (judged.standing() == Standing.OTHER) {
                relay.run();
                return;
            }
            if (judged.caller() != null) identified.accept(judged.caller());
            warnOnce("Refusing a Google token request to " + domain + req.path() + " from " + describe(sourceAddress) + ": "
                    + (unreadable == null ? "a sign-in isx does not keep" : unreadable) + ", and " + switch (judged.standing()) {
                        case GOOGLE -> "the instance's gemini account is a Google one";
                        case UNUSABLE_PIN -> "the gemini account the instance is pinned to is missing or incomplete";
                        case PERHAPS_GOOGLE -> "a running instance uses a Google account, or a gemini account that is missing or incomplete";
                        default -> "the proxy could not list the instances";
                    } + " (#2715)");
            if (judged.standing() == Standing.UNLISTED) {
                refuseUnread(req, 403, "forbidden", NOT_LISTED);
            } else if (unreadable != null) {
                refuseUnread(req, 400, "invalid_request", unreadable);
            } else {
                refuseUnread(req, 403, "forbidden", judged.standing() == Standing.PERHAPS_GOOGLE ? PERHAPS_GOOGLE_REFUSAL
                        : signInRefusal(judged.standing(), judged.caller().accounts().instanceName()));
            }
        });
    }

    private static final String NOT_LISTED = "the proxy could not list the instances; try again in a few seconds";
    private static final String PERHAPS_GOOGLE_REFUSAL = "isx did not send this sign-in to Google: a running instance uses"
            + " a Google account, or a gemini account that is missing or incomplete, and on macOS the proxy cannot tell which"
            + " instance sent the sign-in. Stop that instance, or move it to a Gemini API key account, then sign in again."
            + " 'isx account list' shows the accounts";

    private static String signInRefusal(Standing standing, String instance) {
        return "isx did not send this sign-in to Google: " + (standing == Standing.UNUSABLE_PIN
                ? "the gemini account instance '" + instance + "' is pinned to is missing or incomplete. Choose another"
                        + " on the host: isx account set " + instance + " gemini=<account>"
                : "instance '" + instance + "' uses a Google account, whose sign-in stays on the host, and isx keeps only"
                        + " Antigravity CLI's sign-in there. To use another Google login in this instance, first move it off"
                        + " the Google account, for example to a Gemini API key account: isx account set " + instance
                        + " gemini=<an API key account>");
    }

    /** Refuses {@code req}, leaving the rest of its body unread and its connection to close. */
    private static void refuseUnread(HttpServerRequest req, int status, String code, String message) {
        if (!req.isEnded()) req.response().putHeader("Connection", "close");
        ChatGptRoute.stopReading(req);
        refuse(req.response(), status, code, message);
    }

    private static boolean isFormUrlEncoded(String contentType) {
        if (contentType == null) return false;
        var parts = contentType.split(";", -1);
        if (!"application/x-www-form-urlencoded".equalsIgnoreCase(parts[0].strip())) return false;
        // The proxy reads the body as UTF-8; a charset Google could decode differently is not that form
        for (var i = 1; i < parts.length; i++) {
            var param = parts[i].strip();
            var eq = param.indexOf('=');
            if (eq < 0 || !"charset".equalsIgnoreCase(param.substring(0, eq).strip())) continue;
            var charset = param.substring(eq + 1).strip().replace("\"", "");
            if (!"utf-8".equalsIgnoreCase(charset) && !"us-ascii".equalsIgnoreCase(charset)) return false;
        }
        return true;
    }

    /** Whether {@code form} is the code exchange one of agy's clients sends, its scopes included. */
    private static boolean isKeptExchange(Map<String, String> form) {
        var client = KEPT_CLIENTS.get(form.getOrDefault("client_id", ""));
        return client != null && hasShape(form, EXCHANGE_KEYS, client.exchange().isEmpty() ? Set.of() : Set.of(client.exchange()));
    }

    /**
     * Whether {@code form} is a refresh one of agy's clients sends. Its scopes decide what the
     * session's token can do for every instance on the account, so a guest never chooses them: fewer
     * would break the others' sign-in, and others could reach what agy does not ask for.
     */
    private static boolean isKeptRefresh(Map<String, String> form) {
        var client = KEPT_CLIENTS.get(form.getOrDefault("client_id", ""));
        return client != null && hasShape(form, REFRESH_KEYS, client.refresh());
    }

    /** Whether {@code form} has exactly {@code keys}, and a {@code scope} naming one of {@code scopes} when there are any. */
    private static boolean hasShape(Map<String, String> form, Set<String> keys, Set<Set<String>> scopes) {
        var present = new java.util.HashSet<>(form.keySet());
        var named = present.remove("scope");
        return present.equals(keys) && (scopes.isEmpty() ? !named : named && scopes.contains(scopeSet(form.get("scope"))));
    }

    /** The scopes of a space-separated {@code scope} value. */
    private static Set<String> scopeSet(String scope) {
        return Set.copyOf(List.of(scope.split(" ")));
    }

    /** What a token request that claims no placeholder asks for: the one place that decides which sign-ins isx keeps. */
    private enum Grant {
        /** A code exchange of a client isx keeps the sign-in of ({@link #KEPT_CLIENT_IDS}). */
        KEPT_SIGN_IN,
        /** Tokens for a secret the guest already holds, so the answer gives it nothing isx withholds. */
        GUEST_SECRET,
        /** Anything else: another client's code exchange, a device code, a grant isx does not know. */
        OTHER;

        private static final Set<String> GUEST_SECRETS = Set.of("refresh_token",
                "urn:ietf:params:oauth:grant-type:jwt-bearer", "urn:ietf:params:oauth:grant-type:token-exchange");

        static Grant of(String domain, Map<String, String> form) {
            var type = form.getOrDefault("grant_type", "");
            if (GUEST_SECRETS.contains(type)) return GUEST_SECRET;
            return domain.equals(TOKEN) && type.equals("authorization_code")
                    && KEPT_CLIENT_IDS.contains(form.getOrDefault("client_id", "")) ? KEPT_SIGN_IN : OTHER;
        }
    }

    /** A token request whose body is read: a claimed refresh or revocation, a sign-in to keep or refuse, or somebody else's, relayed. */
    private void handleTokenRequest(HttpServerRequest req, String domain, Buffer body, String sourceAddress, boolean byProofAlone,
                                    Consumer<InstanceRegistry.Caller> identified) {
        Runnable relay = () -> proxy.upstream.relayBuffered(req, domain, body);
        var form = parseForm(body);
        var revoke = domain.equals(TOKEN) && "/revoke".equals(req.path());
        // A revocation may name its token in the query alone; any other empty form is unreadable
        if (form.isEmpty() && (!revoke || body.length() > 0)) {
            refuseForGoogleCaller(req, domain, sourceAddress, byProofAlone, identified, "malformed token request", relay);
            return;
        }
        if (revoke) {
            var token = form.getOrDefault("token", queryValue(req, "token"));
            if (!GooglePlaceholders.claims(token)) {
                relay.run();
                return;
            }
            // A guest's sign-out must never end the host's session: answered here, whatever it names
            ProxyLog.info("Answering a Google token revocation from " + describe(sourceAddress)
                    + " locally; the host session is untouched");
            req.response().putHeader("Content-Type", "application/json").end("{}");
            return;
        }
        if (GooglePlaceholders.claims(form.get("refresh_token"))) {
            claimedRefresh(req, domain, form, sourceAddress, byProofAlone, identified);
            return;
        }
        switch (Grant.of(domain, form)) {
            case KEPT_SIGN_IN -> signIn(req, domain, body, form, sourceAddress, byProofAlone, identified);
            case GUEST_SECRET -> {
                // Nothing here could be a sign-in, so a caller the registry does not name is not waited for
                var registry = proxy.instanceRegistry();
                var caller = registry == null ? null : registry.resolve(sourceAddress);
                if (caller != null && standingOf(caller.accounts()) == Standing.UNUSABLE_PIN) {
                    refuseForGoogleCaller(req, domain, sourceAddress, byProofAlone, identified, null, relay);
                } else {
                    relay.run();
                }
            }
            case OTHER -> refuseForGoogleCaller(req, domain, sourceAddress, byProofAlone, identified, null, relay);
        }
    }

    /** A refresh naming an isx placeholder: served as agy's own at {@link #TOKEN}, refused as any other, never relayed. */
    private void claimedRefresh(HttpServerRequest req, String domain, Map<String, String> form, String sourceAddress,
                                boolean byProofAlone, Consumer<InstanceRegistry.Caller> identified) {
        var resp = req.response();
        if (!domain.equals(TOKEN) || !"refresh_token".equals(form.get("grant_type")) || !isKeptRefresh(form)) {
            warnOnce("Refusing a Google token request to " + domain + " from " + describe(sourceAddress)
                    + ": not the refresh request isx recognises (#2443)");
            refuse(resp, 400, "invalid_request", "unrecognised token request");
            return;
        }
        var problem = ChatGptRoute.shapeProblem(req.headers(), domain, req.uri(), CallerCheck.rawSni(req), SAFE_TARGET);
        if (problem != null) {
            refuse(resp, 400, "invalid_request", problem);
            return;
        }
        var digest = GooglePlaceholders.digestOf(form.get("refresh_token"));
        proven(req, sourceAddress, byProofAlone, identified, digest, binding -> refresh(req, form, binding));
    }

    /**
     * agy's exchange of the code the user pasted: relayed as sent for an instance on a Google
     * account, whose session Google's answer becomes; relayed untouched for any other caller, whose
     * own sign-in this is.
     */
    private void signIn(HttpServerRequest req, String domain, Buffer body, Map<String, String> form, String sourceAddress,
                        boolean byProofAlone, Consumer<InstanceRegistry.Caller> identified) {
        var registry = proxy.instanceRegistry();
        if (registry == null) {
            // As proven() does: with nobody to tell a Google-account instance from another, a
            // relayed exchange could hand one real tokens
            refuse(req.response(), 403, "forbidden", NOT_LISTED);
            return;
        }
        placeCaller(req, registry, r -> signInAccount(r, sourceAddress, byProofAlone), SignIn.refused(NOT_LISTED), RELAY, signIn -> {
            if (signIn.account() == null) {
                proxy.upstream.relayBuffered(req, domain, body);
                return;
            }
            var account = signIn.account();
            if (account.isEmpty()) {
                warnOnce("Refusing a Google sign-in from " + describe(sourceAddress) + ": " + signIn.why() + " (#2443)");
                refuse(req.response(), 403, "forbidden", signIn.why());
                return;
            }
            identified.accept(signIn.caller());
            // agy's exchange from an instance on a Google account is kept here or refused, never
            // relayed: relayed, Google's real tokens would land in the guest, which is what the
            // account exists to prevent. A shape this release of isx does not know is refused.
            if (!isKeptExchange(form) || !AGY_REDIRECT_URI.equals(form.get("redirect_uri"))) {
                warnOnce("Refusing a Google sign-in from " + describe(sourceAddress)
                        + ": not the code exchange isx recognises, and the instance's gemini account is a Google one (#2443)");
                refuse(req.response(), 400, "invalid_request", "unrecognised code exchange");
                return;
            }
            var problem = ChatGptRoute.shapeProblem(req.headers(), domain, req.uri(), CallerCheck.rawSni(req), SAFE_TARGET);
            if (problem != null) {
                refuse(req.response(), 400, "invalid_request", problem);
                return;
            }
            exchange(req, body, form.get("client_id"), account, signIn.instance(), signIn.address(), signIn.caller().incarnation());
        });
    }

    /**
     * What a sign-in is to the proxy: whose session it becomes and which instance signs in, "" with
     * {@code why} when it is refused, or {@link #RELAY nobody's}. Null, which
     * {@link #placeCaller} takes as a caller the registry may not have listed yet, is kept
     * for an address it does not know on Linux: a known instance on a key account is relayed at
     * once, not after a registry refresh.
     */
    private record SignIn(String account, String instance, String address, InstanceRegistry.Caller caller, String why) {
        static SignIn refused(String why) { return new SignIn("", null, null, null, why); }
    }

    private static final SignIn RELAY = new SignIn(null, null, null, null, null);

    /**
     * The account a sign-in from {@code sourceAddress} is for. At an address the registry names:
     * that instance's Google account, or {@link #RELAY} for an instance on a key account, whose
     * sign-in is its own, unless the last listing failed and the account may be out of date; one whose pin
     * names no usable account is refused, since that account may have been a Google one. At an address it does not name, where a proof alone may identify (macOS):
     * the one instance that proved itself and was told to sign in within
     * {@link #SIGN_IN_WINDOW_MILLIS} (agy's first request on a seeded token file is a refresh with
     * the proof, refused with {@link #NOT_SIGNED_IN} when the account has no session, or with
     * {@link #OTHER_CLIENT} when only agy's other client can renew the one it has). No such
     * instance, or several, is a refusal, never a relay: a relayed exchange would put Google's real
     * tokens into whichever instance sent it, and on macOS the proxy cannot tell which one that was.
     */
    private SignIn signInAccount(InstanceRegistry registry, String sourceAddress, boolean byProofAlone) {
        var known = judge(registry, sourceAddress, false);
        if (known != null) {
            var accounts = known.caller().accounts();
            return switch (known.standing()) {
                case OTHER -> RELAY;
                case GOOGLE -> {
                    // Null when config.yaml was reloaded since judge read the accounts: passed on, it would relay the exchange
                    var account = googleAccountOf(accounts);
                    yield account == null ? SignIn.refused("the gemini accounts changed during this sign-in; sign in again")
                            : new SignIn(account, accounts.instanceName(), sourceAddress, known.caller(), null);
                }
                case UNUSABLE_PIN -> SignIn.refused(signInRefusal(Standing.UNUSABLE_PIN, accounts.instanceName()));
                default -> SignIn.refused(NOT_LISTED);
            };
        }
        if (!byProofAlone) return null;
        var now = System.currentTimeMillis();
        signingIn.values().removeIf(s -> s.expiresAt() < now);
        var asked = new java.util.ArrayList<SignIn>();
        for (var entry : signingIn.entrySet()) {
            var running = registry.runningCaller(entry.getKey());
            if (running != null
                    && sameRun(running.incarnation(), entry.getValue().incarnation())
                    && entry.getValue().account().equals(googleAccountOf(running.accounts()))) {
                asked.add(new SignIn(entry.getValue().account(), entry.getKey(), null, running, null));
            }
        }
        if (asked.isEmpty()) {
            return SignIn.refused("the proxy cannot tell which instance this sign-in is for: open a new login shell in"
                    + " the instance, start agy again there, and sign in from it");
        }
        if (asked.size() > 1) {
            return SignIn.refused("several instances asked to sign in at once (" + asked.stream().map(SignIn::instance)
                    .sorted().collect(java.util.stream.Collectors.joining(", ")) + "); sign in from one at a time");
        }
        return asked.getFirst();
    }

    /** {@code binding}'s instance proved itself and its account has no session its agy can use: a sign-in from it may follow. */
    private void toldToSignIn(Binding binding) {
        var now = System.currentTimeMillis();
        signingIn.values().removeIf(s -> s.expiresAt() < now);
        signingIn.put(binding.instance(), new SigningIn(binding.account(), binding.caller().incarnation(),
                now + SIGN_IN_WINDOW_MILLIS));
    }

    /** Sends agy's exchange to Google as it came, keeps the answer as {@code account}'s session, and answers with placeholders. */
    private void exchange(HttpServerRequest req, Buffer body, String clientId, String account, String instance, String address, String incarnation) {
        var resp = req.response();
        send(req, body).compose(answer -> vertx.executeBlocking(() -> {
            if (answer.status() != 200) return answer;
            var tokens = Jjq.parseForeign(answer.body().getBytes(), "Google's token answer");
            var issued = sessionTokens(tokens, null, clientId);
            if (issued == null) {
                ProxyLog.warn("Google answered a sign-in for gemini account '" + account + "' without tokens");
                return new Answer(502, Buffer.buffer(errorJson("server_error", "Google's answer held no tokens" + HINT)), List.of());
            }
            var scope = tokens.pathText("scope", "");
            // An answer that names no scope granted what was asked for (RFC 6749, 5.1), which for the older
            // client, whose exchange names none, is the backend's token
            var forBackend = scope.isEmpty() ? KEPT_CLIENTS.get(clientId).exchange().isEmpty()
                    : scopeSet(scope).contains(CLOUD_PLATFORM);
            if (issued.refreshToken().isEmpty()) {
                if (!forBackend) {
                    // Nothing here can ever reach the backend: an earlier session that may still work is kept
                    ProxyLog.warn("Google's sign-in for gemini account '" + account + "' came with no refresh token"
                            + " and only names the user; no session was kept from it");
                    return new Answer(502, Buffer.buffer(errorJson("server_error",
                            "Google's answer held no refresh token; sign in again" + HINT)), List.of());
                }
                ProxyLog.warn("Google's sign-in for gemini account '" + account + "' came with no refresh token:"
                        + " the session ends when its access token expires");
            }
            var previous = store.read(account);
            // Without cloud-platform the token only names the user (#3805): kept as expired, so agy's
            // refresh goes upstream for the backend's token instead of being answered with this one
            store.create(account, forBackend ? issued
                    : new GoogleSessionStore.Tokens(issued.accessToken(), issued.refreshToken(), 0, issued.email(), clientId));
            if (previous != null) forgetSession(previous);
            ProxyLog.info("Kept a Google sign-in" + (issued.email().isEmpty() ? "" : " as " + issued.email())
                    + " as gemini account '" + account + "'" + (previous == null ? "" : ", replacing its earlier session"));
            proxy.clearAuthErrorStartingWith(authErrorPrefix(account));
            signingIn.remove(instance);
            // A refusal before this sign-in must not hold back the refresh that brings the backend's token
            lastRefusedRequest.remove(instance);
            var digest = mint(account, instance, address, incarnation);
            return new Answer(200, Buffer.buffer(GooglePlaceholders.tokenResponse(issued, digest, scope)), List.of());
        }, false)).onComplete(ar -> {
            if (ar.failed()) {
                ProxyLog.warn("Google sign-in failed: " + ar.cause().getMessage());
                refuse(resp, 502, "server_error", "the sign-in could not be completed");
                return;
            }
            var answer = ar.result();
            answer.retryHeaders().forEach(h -> resp.headers().add(h.getKey(), h.getValue()));
            resp.setStatusCode(answer.status()).putHeader("Content-Type", "application/json").end(answer.body());
        });
    }

    /** A digest for the run that signed in, honoured until a login replaces it or it expires. */
    private String mint(String account, String instance, String address, String incarnation) {
        var now = System.currentTimeMillis();
        pending.values().removeIf(p -> p.expiresAt() < now);
        while (pending.size() >= MAX_PENDING) {
            var oldest = pending.entrySet().stream().min(Map.Entry.comparingByValue(
                    java.util.Comparator.comparingLong(Pending::expiresAt))).map(Map.Entry::getKey).orElse(null);
            if (oldest == null) break;
            pending.remove(oldest);
        }
        var bytes = new byte[ProofToken.DIGEST_HEX_CHARS / 2];
        // Not a static field: build-time initialization would put it in the native image heap
        new SecureRandom().nextBytes(bytes);
        var digest = HexFormat.of().formatHex(bytes);
        pending.put(digest, new Pending(account, instance, address, incarnation, now + PENDING_DIGEST_TTL_MILLIS));
        return digest;
    }

    /** Tests only: the digests minted at sign-in that are still honoured. */
    Set<String> mintedDigests() {
        return Set.copyOf(pending.keySet());
    }

    /** Tests only: forgets every minted digest and every instance told to sign in, as a proxy restart does. */
    void forgetMinted() {
        pending.clear();
        signingIn.clear();
    }

    /** Tests only: lets every instance whose own refresh Google refused ask again at once. */
    void forgetRefusedRequests() {
        lastRefusedRequest.clear();
    }

    /**
     * The session tokens Google's token answer {@code tokens} names, on top of {@code current}
     * for a refresh (which keeps its refresh token and email where the answer names none, and its
     * client); null when the answer holds no access token.
     *
     * @param clientId the client that signed in; read only without {@code current}
     */
    static GoogleSessionStore.Tokens sessionTokens(JqValue tokens, GoogleSessionStore.Tokens current, String clientId) {
        var access = tokens.pathText("access_token", "");
        if (access.isEmpty()) return null;
        var expiresIn = tokens.path("expires_in").asLong(0);
        var expiry = System.currentTimeMillis() / 1000 + Math.max(0, expiresIn);
        var email = GooglePlaceholders.emailOf(tokens.pathText("id_token", ""));
        var refresh = tokens.pathText("refresh_token", "");
        return current == null ? new GoogleSessionStore.Tokens(access, refresh, expiry, email, clientId)
                : current.refreshed(access, refresh, expiry, email);
    }

    /** Google's answer to a token request the proxy sent: its status, body and the headers that say when to try again. */
    private record Answer(int status, Buffer body, List<Map.Entry<String, String>> retryHeaders) {}

    private static final int MAX_AUTH_RESPONSE_BYTES = 64 * 1024;
    private static final long TOKEN_TIMEOUT_MILLIS = 30_000;

    /** Sends {@code body} to Google's token endpoint as the guest's request, less its credential headers. */
    private Future<Answer> send(HttpServerRequest req, Buffer body) {
        var options = new RequestOptions().setMethod(HttpMethod.POST).setHost(TOKEN).setPort(443).setURI("/token")
                .setIdleTimeout(TOKEN_TIMEOUT_MILLIS);
        return proxy.upstream.requestWithAsyncDns(options).compose(upReq -> {
            proxy.upstream.copyBufferedRequestHeaders(req, upReq, TOKEN);
            upReq.headers().remove("Authorization");
            upReq.putHeader("Accept-Encoding", "identity");
            upReq.putHeader("Content-Type", "application/x-www-form-urlencoded");
            upReq.putHeader("Content-Length", String.valueOf(body.length()));
            return upReq.send(body).compose(upResp -> {
                proxy.upstream.throttles.answered(TOKEN, upResp.statusCode());
                return Upstream.readBoundedBody(upResp, MAX_AUTH_RESPONSE_BYTES)
                        // A refusal is settled by its status, however large its page
                        .recover(e -> upResp.statusCode() == 200 ? Future.failedFuture(e)
                                : Future.succeededFuture(Buffer.buffer()))
                        .map(b -> new Answer(upResp.statusCode(), b,
                                upResp.statusCode() == 429 ? Upstream.retryHeaders(upResp.headers()) : List.of()));
            });
        });
    }

    // --- Refresh ---

    /**
     * A refresh's outcome: the session's tokens after it, or why the caller gets none.
     *
     * @param refusedRequest the request Google refused for what it held, so the outcome is that
     *                       request's alone; null when it is every caller's that shared the refresh
     */
    record Refreshed(GoogleSessionStore.Tokens tokens, int status, String code, String message,
                     List<Map.Entry<String, String>> retryHeaders, HttpServerRequest refusedRequest) {
        Refreshed(GoogleSessionStore.Tokens tokens, int status, String code, String message,
                  List<Map.Entry<String, String>> retryHeaders) {
            this(tokens, status, code, message, retryHeaders, null);
        }

        static Refreshed ok(SessionStore.Session<GoogleSessionStore.Tokens> session) {
            return new Refreshed(session.tokens(), 200, null, null, List.of());
        }

        static Refreshed refused(int status, String code, String message) {
            return new Refreshed(null, status, code, message, List.of());
        }
    }

    private static final String NOT_SIGNED_IN =
            "this gemini account has no Google session yet; run agy in the instance and sign in";
    private static final String REQUEST_REFUSED = "Google refused the refresh request this instance sent, and isx kept"
            + " the account's session; if it happens again, update agy in the instance";
    private static final String NOT_REFRESHED =
            "this gemini account just signed in, and its session has no token for this request until agy refreshes it";
    private static final String OTHER_CLIENT =
            "another version of agy signed this gemini account in, and only that version can renew the session;"
                    + " run agy in the instance and sign in again";
    private static final String NOT_NOW = "Google could not refresh the session just now; try again shortly";

    /** A recognised refresh from a caller that proved it may make it. */
    private void refresh(HttpServerRequest req, Map<String, String> form, Binding binding) {
        var resp = req.response();
        currentSession(binding.account()).compose(session -> refreshed(req, form, binding, session)).onComplete(ar -> {
            if (ar.failed()) {
                ProxyLog.warn("Google refresh failed: " + ar.cause().getMessage());
                refuse(resp, 502, "server_error", "the refresh could not be completed");
                return;
            }
            var outcome = ar.result();
            if (outcome.status() != 200) {
                refuse(resp, outcome.status(), outcome.code() == null ? "invalid_grant" : outcome.code(),
                        outcome.message() == null ? NOT_SIGNED_IN : outcome.message(), outcome.retryHeaders());
                return;
            }
            resp.putHeader("Content-Type", "application/json")
                    .end(GooglePlaceholders.tokenResponse(outcome.tokens(), binding.digest(), ""));
        });
    }

    /** What a refresh from {@code binding}'s caller gets, going by {@code session} as it was just read; null for none. */
    Future<Refreshed> refreshed(HttpServerRequest req, Map<String, String> form, Binding binding,
                                SessionStore.Session<GoogleSessionStore.Tokens> session) {
        if (session == null) {
            toldToSignIn(binding);
            return Future.succeededFuture(Refreshed.refused(401, "invalid_grant", NOT_SIGNED_IN));
        }
        var key = sessionKey(session);
        var secondsLeft = session.tokens().expiry() - System.currentTimeMillis() / 1000;
        var tokenRefused = isRefused(session);
        if (secondsLeft > REFRESH_WINDOW_SECONDS && !tokenRefused) return Future.succeededFuture(Refreshed.ok(session));
        var usable = secondsLeft > 0 && !tokenRefused;
        var tokenKey = tokenKey(session);
        if (usable) {
            if (refreshes.isInFlight(tokenKey)) return Future.succeededFuture(Refreshed.ok(session));
        } else {
            // Joined only, never started here: a refresh that ended since leaves the throttle to decide
            var running = refreshes.joinRunning(tokenKey);
            if (running != null) return unlessAnothers(running, req, form, binding);
        }
        if (!session.tokens().clientId().equals(form.get("client_id"))) {
            // Google would refuse it, and that refusal would read as the end of a session that still works
            if (usable) return Future.succeededFuture(Refreshed.ok(session));
            return currentSession(binding.account()).compose(now -> {
                // Its own client may have renewed it, or a sign-in replaced it, since it was read
                if (now == null || !tokenKey(now).equals(tokenKey)) return refreshed(req, form, binding, now);
                // Or its own client may have started to renew it during that read
                var renewing = refreshes.joinRunning(tokenKey);
                if (renewing != null) return unlessAnothers(renewing, req, form, binding);
                toldToSignIn(binding);
                return Future.succeededFuture(Refreshed.refused(401, "invalid_grant", OTHER_CLIENT));
            });
        }
        var waitMillis = Math.max(waitMillis(lastUpstream.get(key)), waitMillis(lastRefusedRequest.get(binding.instance())));
        if (waitMillis > 0) {
            return usable ? Future.succeededFuture(Refreshed.ok(session))
                    : vertx.executeBlocking(() -> newerOrLater(session, waitMillis), false);
        }
        if (!usable) {
            return unlessAnothers(refreshes.join(tokenKey, () -> upstreamRefresh(req, session, form, binding.instance())),
                    req, form, binding);
        }
        // Started only, never joined: one another caller started since stays its alone
        var started = refreshes.startIfIdle(tokenKey, () -> upstreamRefresh(req, session, form, binding.instance()));
        return started != null ? started : Future.succeededFuture(Refreshed.ok(session));
    }

    /**
     * {@code shared}'s outcome, unless Google refused another caller's request for what that one
     * held: then {@code req} is judged afresh. It ends, since the refused instance now waits
     * before it may send another.
     */
    private Future<Refreshed> unlessAnothers(Future<Refreshed> shared, HttpServerRequest req, Map<String, String> form,
                                             Binding binding) {
        return shared.compose(outcome -> outcome.refusedRequest() == null || outcome.refusedRequest() == req
                ? Future.succeededFuture(outcome)
                : currentSession(binding.account()).compose(now -> refreshed(req, form, binding, now)));
    }

    /** How long after {@code last}, null for never, a refresh still has to wait; not positive when it need not. */
    private static long waitMillis(Long last) {
        return last == null ? 0 : MIN_UPSTREAM_INTERVAL_MILLIS - (System.currentTimeMillis() - last);
    }

    /** One refresh of {@code session} upstream, with the guest's form as its template and the real refresh token in it. */
    private Future<Refreshed> upstreamRefresh(HttpServerRequest req, SessionStore.Session<GoogleSessionStore.Tokens> session,
                                              Map<String, String> guestForm, String instance) {
        var key = sessionKey(session);
        return vertx.executeBlocking(() -> store.beginRefresh(session), false).compose(begun -> {
            if (!begun) return vertx.executeBlocking(() -> current(session), false);
            pruneOtherSessions(session.account(), key);
            lastUpstream.put(key, System.currentTimeMillis());
            var substituted = new LinkedHashMap<>(guestForm);
            substituted.put("refresh_token", session.tokens().refreshToken());
            var body = Buffer.buffer(encodeForm(substituted));
            return send(req, body)
                    .compose(answer -> vertx.executeBlocking(() -> settle(session, answer, req, instance), false),
                            e -> {
                                ProxyLog.warn("Google refresh for gemini account '" + session.account()
                                        + "' got no answer: " + e.getMessage());
                                // Google does not rotate refresh tokens, so a failed or unanswered
                                // request leaves nothing half-rotated: clear the refreshing marker.
                                return vertx.executeBlocking(() -> {
                                    store.abandonRefresh(session);
                                    return (Refreshed) null;
                                }, false).transform(ignored -> Future.failedFuture(e));
                            });
        });
    }

    /**
     * Whether Google's refusal of a refresh judges the request, which the guest wrote but for the
     * refresh token, rather than the session: of a token error's codes only {@code invalid_grant}
     * is about the token (RFC 6749, 5.2). A 429 is Google's limit, not the request's fault.
     */
    private static boolean refusesTheRequest(int status, String code) {
        return status >= 400 && status < 500 && status != 429 && !"invalid_grant".equals(code);
    }

    /** Commits or discards what Google answered {@code instance}'s refresh of {@code session} with. Blocks. */
    private Refreshed settle(SessionStore.Session<GoogleSessionStore.Tokens> session, Answer answer,
                             HttpServerRequest req, String instance) {
        var status = answer.status();
        if (status != 200) {
            store.abandonRefresh(session);
            var code = errorCode(answer.body());
            ProxyLog.warn("Google refresh for gemini account '" + session.account() + "' refused upstream: HTTP "
                    + status + (code == null ? "" : " " + code) + ", sent by instance '" + instance + "'");
            if (refusesTheRequest(status, code)) {
                var now = System.currentTimeMillis();
                lastRefusedRequest.values().removeIf(at -> now - at >= MIN_UPSTREAM_INTERVAL_MILLIS);
                lastRefusedRequest.put(instance, now);
                // Before the refresh ends, so that whoever comes next may send its own at once
                lastUpstream.remove(sessionKey(session));
                return new Refreshed(null, status, code == null ? "invalid_request" : code, REQUEST_REFUSED, List.of(), req);
            }
            if (status == 429 || status < 400 || status >= 500) {
                return status == 429
                        ? new Refreshed(null, 429, "server_error", NOT_NOW, answer.retryHeaders())
                        : Refreshed.refused(502, "server_error", NOT_NOW);
            }
            if (isDefaultAccount(session.account())) {
                proxy.setAuthError(authErrorPrefix(session.account()) + "can no longer be refreshed"
                        + " (invalid_grant). Run agy in an instance and sign in again.", "agy");
            }
            return Refreshed.refused(401, "invalid_grant",
                    "the Google session can no longer be refreshed; run agy in the instance and sign in again");
        }
        JqValue tokens;
        try {
            tokens = Jjq.parseForeign(answer.body().getBytes(), "Google's refresh answer");
        } catch (RuntimeException e) {
            tokens = JqValues.parse("{}");
        }
        var refreshed = sessionTokens(tokens, session.tokens(), session.tokens().clientId());
        if (refreshed == null) {
            store.abandonRefresh(session);
            ProxyLog.warn("Google refresh for gemini account '" + session.account() + "' answered without tokens");
            return Refreshed.refused(502, "server_error", NOT_NOW);
        }
        var commit = store.commit(session, refreshed);
        if (commit != SessionStore.Commit.COMMITTED) {
            ProxyLog.warn("Discarding a Google refresh for gemini account '" + session.account() + "': the session "
                    + (commit == SessionStore.Commit.GONE ? "was removed" : "changed") + " while it ran");
            return current(session);
        }
        refused.remove(key(session));
        proxy.clearAuthErrorStartingWith(authErrorPrefix(session.account()));
        return new Refreshed(refreshed, 200, null, null, List.of());
    }

    /** Package-private for tests: what a throttled refresh whose token no longer works answers with. Blocks. */
    Refreshed newerOrLater(SessionStore.Session<GoogleSessionStore.Tokens> session, long waitMillis) {
        var now = store.read(session.account());
        if (now == null || !now.sessionId().equals(session.sessionId())) return forget(session);
        if (now.generation() > session.generation() && works(now)) return Refreshed.ok(now);
        var retryAfter = String.valueOf(Math.max(1, (waitMillis + 999) / 1000));
        return new Refreshed(null, 503, "temporarily_unavailable",
                "a refresh of the session went upstream moments ago and left no token that works yet; try again shortly",
                List.of(Map.entry("Retry-After", retryAfter)));
    }

    /** The account's current tokens if it is still the same session, else a refusal. Blocks. */
    private Refreshed current(SessionStore.Session<GoogleSessionStore.Tokens> session) {
        var now = store.read(session.account());
        if (now != null && now.sessionId().equals(session.sessionId())) return Refreshed.ok(now);
        return forget(session);
    }

    private Refreshed forget(SessionStore.Session<GoogleSessionStore.Tokens> session) {
        forgetSession(session);
        return Refreshed.refused(401, "invalid_grant", NOT_SIGNED_IN);
    }

    /** Drops what is kept about {@code session}: it is no longer the account's, so nothing will ask after it. */
    private void forgetSession(SessionStore.Session<GoogleSessionStore.Tokens> session) {
        refused.remove(key(session));
        lastUpstream.remove(key(session));
    }

    private boolean works(SessionStore.Session<GoogleSessionStore.Tokens> session) {
        return session.tokens().expiry() > System.currentTimeMillis() / 1000 && !isRefused(session);
    }

    private boolean isRefused(SessionStore.Session<GoogleSessionStore.Tokens> session) {
        return refused.getOrDefault(key(session), Set.of()).contains(session.generation());
    }

    private void markRefused(SessionStore.Session<GoogleSessionStore.Tokens> session) {
        refused.compute(key(session), (k, generations) -> {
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

    /** Tests only: whether any token of {@code account}'s session is recorded as refused. */
    boolean refuses(String account, String sessionId) {
        return refused.containsKey(account + ":" + sessionId);
    }

    // --- Shared ---

    /** {@code account}'s session, read now, or null when it has none or cannot be read. */
    private Future<SessionStore.Session<GoogleSessionStore.Tokens>> currentSession(String account) {
        return vertx.executeBlocking(() -> {
            try {
                return store.read(account);
            } catch (RuntimeException e) {
                ProxyLog.warn("Cannot read the Google session of gemini account '" + account + "': " + e.getMessage());
                return null;
            }
        }, false);
    }

    private static String sessionKey(SessionStore.Session<GoogleSessionStore.Tokens> session) {
        return key(session);
    }

    private static String key(SessionStore.Session<GoogleSessionStore.Tokens> session) {
        return session.account() + ":" + session.sessionId();
    }

    private static String tokenKey(SessionStore.Session<GoogleSessionStore.Tokens> session) {
        return key(session) + "@" + session.generation();
    }

    private boolean isDefaultAccount(String account) {
        try {
            return account.equals(AccountResolver.effectiveAccount(configTree, GoogleAccounts.NAMESPACE, shape, null));
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static String authErrorPrefix(String account) {
        return "The Google sign-in of gemini account '" + account + "' ";
    }

    /**
     * The {@code application/x-www-form-urlencoded} pairs of {@code body}, or none when it is
     * malformed or repeats a key: Google may read a repeated key's first value where the proxy
     * would read another, so such a body is nobody's request.
     */
    static Map<String, String> parseForm(Buffer body) {
        var form = new LinkedHashMap<String, String>();
        if (body == null || body.length() == 0) return form;
        for (var pair : body.toString(StandardCharsets.UTF_8).split("&")) {
            if (pair.isEmpty()) continue;
            var eq = pair.indexOf('=');
            try {
                var key = URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq), StandardCharsets.UTF_8);
                var value = eq < 0 ? "" : URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8);
                if (form.put(key, value) != null) return new LinkedHashMap<>();
            } catch (IllegalArgumentException malformed) {
                return new LinkedHashMap<>();
            }
        }
        return form;
    }

    static String encodeForm(Map<String, String> form) {
        var out = new StringBuilder();
        form.forEach((key, value) -> {
            if (!out.isEmpty()) out.append('&');
            out.append(URLEncoder.encode(key, StandardCharsets.UTF_8)).append('=')
                    .append(URLEncoder.encode(value, StandardCharsets.UTF_8));
        });
        return out.toString();
    }

    private static String queryValue(HttpServerRequest req, String name) {
        var value = req.getParam(name);
        return value == null ? "" : value;
    }

    /** The {@code error} code of a Google token error, or null. */
    private static String errorCode(Buffer body) {
        try {
            var code = Jjq.parseForeign(body.getBytes(), "Google's error").pathText("error", "");
            return ERROR_CODE.matcher(code).matches() ? code : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private void warnOnce(String message) {
        if (loggedRefusals.size() > 1024) loggedRefusals.clear();
        if (loggedRefusals.add(message)) ProxyLog.warn(message);
    }

    private void refuseProof(HttpServerResponse resp, String sourceAddress, String why) {
        warnOnce("Refusing a Google sign-in request from " + describe(sourceAddress) + ": " + why);
        refuse(resp, 401, "invalid_grant", why);
    }

    private static void refuse(HttpServerResponse resp, int status, String code, String message) {
        refuse(resp, status, code, message, List.of());
    }

    /** An answer in the shape Google's token errors take ({@code error}, {@code error_description}). */
    private static void refuse(HttpServerResponse resp, int status, String code, String message,
                               List<Map.Entry<String, String>> retryHeaders) {
        if (resp.ended() || resp.closed()) return;
        retryHeaders.forEach(header -> resp.headers().add(header.getKey(), header.getValue()));
        resp.setStatusCode(status).putHeader("Content-Type", "application/json").end(errorJson(code, message + HINT));
    }

    private static String errorJson(String code, String description) {
        return JqObject.builder(2).put("error", JqString.of(code))
                .put("error_description", JqString.of(description)).build().toJsonString();
    }

    private String describe(String sourceAddress) {
        return proxy.describeCaller(sourceAddress);
    }
}
