package dev.incusspawn.proxy;

import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.util.Eventually;
import io.hyperfoil.tools.jjq.value.JqValues;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.HttpServerRequest;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The proxy side of Antigravity CLI's Google sign-in on the host (#2443), against a stub of
 * Google's token endpoint, userinfo and the Code Assist backend: a sign-in that becomes the
 * account's session, what a claimed request must prove, what it may do, and what a refresh may
 * write. The stub records every request, so "never relayed" and "no real token in the guest" are
 * checked, not assumed. The requests are those agy 1.5.12 and 1.6.4 sent in probes against a stub.
 */
class GoogleAuthRouteTest {

    private static final String ACCOUNT = "home";
    private static final String INSTANCE = "worker";
    private static final String SECRET = "11".repeat(32);
    private static final String OTHER_SECRET = "22".repeat(32);
    private static final String CLIENT_SECRET = "GOCSPX-stub-secret";

    @TempDir
    static Path home;
    static String originalHome;
    static Vertx vertx;
    static HttpServer stub;
    static MitmProxy proxy;
    static int mitmPort;
    static GoogleSessionStore store;

    /** Every request the stub saw: "METHOD host path | authorization". */
    static final ConcurrentLinkedQueue<String> seen = new ConcurrentLinkedQueue<>();
    static final ConcurrentLinkedQueue<String> tokenBodies = new ConcurrentLinkedQueue<>();
    static final AtomicInteger tokenRequests = new AtomicInteger();
    static volatile String tokenError;
    static volatile int tokenErrorStatus = 400;
    static volatile boolean backendRefuses;
    static volatile String mintedEmail = "user@example.invalid";
    static volatile long mintedTtlSeconds = 3599;
    static final String LEGACY_SCOPE = "openid https://www.googleapis.com/auth/cloud-platform";
    static volatile String mintedScope = LEGACY_SCOPE;
    static volatile boolean mintRefreshToken = true;
    static volatile boolean dropTokenConnection;
    static volatile boolean oversizedTokenAnswer;
    static volatile boolean stallTokenAnswer;
    /** While true, the stub holds each backend answer here until the test lets it go, as a 401. */
    static volatile boolean holdBackendAnswers;
    static final ConcurrentLinkedQueue<Runnable> heldBackendAnswers = new ConcurrentLinkedQueue<>();
    /** While true, the stub holds its refusal of a refresh with a wrong client secret here until the test lets it go. */
    static volatile boolean holdClientRefusals;
    static final ConcurrentLinkedQueue<Runnable> heldClientRefusals = new ConcurrentLinkedQueue<>();

    /**
     * The proxy's clock, and its registry's: a refused proof waits for the next listing, up to a
     * second, which every test here passes at once rather than waiting out (#3425).
     */
    static final AdvancingClock CLOCK = new AdvancingClock();

    @BeforeAll
    static void start() throws Exception {
        originalHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        var configDir = Files.createDirectories(home.resolve(".config/incus-spawn"));
        Files.writeString(configDir.resolve("config.yaml"), """
                gemini:
                  accounts:
                    home:
                      type: google
                    office:
                      type: google
                    work:
                      apiKey: "gemini-real-key"
                  default: home
                """);
        store = new GoogleSessionStore(() -> configDir.resolve("gemini"));

        vertx = Vertx.vertx(new io.vertx.core.VertxOptions().setAddressResolverOptions(
                new io.vertx.core.dns.AddressResolverOptions().setHostsValue(Buffer.buffer(
                        "127.0.0.1 oauth2.googleapis.com www.googleapis.com sts.googleapis.com daily-cloudcode-pa.googleapis.com cloudcode-pa.googleapis.com businessaicode.googleapis.com\n"))));
        var ca = CertificateAuthority.loadOrCreate();
        stub = vertx.createHttpServer(new HttpServerOptions().setSsl(true)
                        .setKeyCertOptions(NpmCacheProxyTest.keyCert(ca, GoogleAccounts.BACKEND)))
                .requestHandler(GoogleAuthRouteTest::answer);
        int stubPort = NpmCacheProxyTest.listen(stub);

        proxy = new MitmProxy(vertx, "127.0.0.1", 0, 0, "127.0.0.1", ConfigFingerprint.load());
        proxy.upstream.upstreamTrustAll = true;
        proxy.upstream.clock = CLOCK;
        for (var host : GoogleAccounts.DOMAINS) proxy.overrideUpstream(host, "127.0.0.1", stubPort);
        ContainerTls.startInBackground(proxy);
        mitmPort = proxy.mitmPort();
    }

    @AfterAll
    static void stop() throws Exception {
        try {
            if (proxy != null) proxy.stop();
            if (vertx != null) vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        } finally {
            System.setProperty("user.home", originalHome);
        }
    }

    @BeforeEach
    void fresh() {
        CLOCK.forget();
        CLOCK.passListingWaitsUpTo(java.time.Duration.ofMillis(InstanceRegistry.MISS_REFRESH_INTERVAL_MS + 1));
        seen.clear();
        tokenBodies.clear();
        tokenRequests.set(0);
        tokenError = null;
        tokenErrorStatus = 400;
        backendRefuses = false;
        mintedEmail = "user@example.invalid";
        mintedTtlSeconds = 3599;
        mintedScope = LEGACY_SCOPE;
        mintRefreshToken = true;
        dropTokenConnection = false;
        oversizedTokenAnswer = false;
        stallTokenAnswer = false;
        holdBackendAnswers = false;
        heldBackendAnswers.clear();
        holdClientRefusals = false;
        heldClientRefusals.clear();
        proxy.clearAuthError();
        proxy.googleAuth.forgetMinted();
        proxy.googleAuth.forgetRefusedRequests();
        proxy.proofIdentifies = (remote, local) -> false;
        store.remove(ACCOUNT);
        store.remove("office");
        bind(SECRET, SECRET);
    }

    // --- Fixtures ---

    static GoogleSessionStore.Tokens real(long ttlSeconds) {
        var now = System.currentTimeMillis() / 1000;
        return new GoogleSessionStore.Tokens("ya29.real-" + java.util.UUID.randomUUID(), "1//real-" + java.util.UUID.randomUUID(),
                now + ttlSeconds, "user@example.invalid", GoogleAccounts.LEGACY_CLIENT_ID);
    }

    static String digest() {
        return ProofToken.derive(SECRET, GoogleAccounts.NAMESPACE);
    }

    static String otherDigest() {
        return ProofToken.derive(OTHER_SECRET, GoogleAccounts.NAMESPACE);
    }

    /** Lists the worker at the test client's address, its gemini proof derived from {@code secret}. */
    static void bind(String secret, String currentSecret) {
        bind(secret, currentSecret, null);
    }

    /** @param pin the worker's gemini account pin, or null for the default */
    static void bind(String secret, String currentSecret, String pin) {
        useListing("[" + listed(INSTANCE, "127.0.0.1", secret, currentSecret, pin) + "]");
    }

    /** One instance as Incus lists it: {@code secret}'s gemini proof stamped, {@code pin} its gemini account or null. */
    static String listed(String name, String address, String secret, String currentSecret, String pin) {
        var proofs = ProofVerifier.stamp(secret, java.util.List.of(
                new ProofToken.Placeholder("GEMINI_API_KEY", "gemini-", GoogleAccounts.NAMESPACE)));
        return """
                {"name":"%s","created_at":"2026-10-01T00:00:00Z","status":"Running","config":{
                  "user.incus-spawn.static-ip":"%s",
                  %s
                  "user.incus-spawn.instance-proof-id":"%s",
                  "user.incus-spawn.instance-proof-sha256":"%s",
                  "user.incus-spawn.instance-secret-sha256":"%s"}}
                """.formatted(name, address, pin == null ? "" : "\"user.incus-spawn.account.gemini\":\"" + pin + "\",",
                "33".repeat(32), proofs.replace("\n", "\\n"), InstanceSecret.sha256(currentSecret));
    }

    /** macOS (#1582): the caller's address names no instance, and a proof alone identifies it. */
    static void macOs(String... instances) {
        proxy.proofIdentifies = (remote, local) -> true;
        useListing("[" + String.join(",", instances) + "]");
    }

    static void useListing(String listed) {
        listing = listed;
        var registry = new InstanceRegistry(new IncusClient() {
            @Override
            public io.hyperfoil.tools.jjq.value.JqValue listJsonConfig() {
                return JqValues.parse(listing);
            }
        }, CLOCK::epochMillis);
        registry.refresh();
        proxy.useInstanceRegistry(registry);
    }

    static volatile String listing;

    static String idToken(String email) {
        var enc = Base64.getUrlEncoder().withoutPadding();
        return enc.encodeToString("{\"alg\":\"RS256\",\"kid\":\"stub\"}".getBytes()) + "."
                + enc.encodeToString(("{\"iss\":\"https://accounts.google.com\",\"sub\":\"1234567890\",\"email\":\"" + email
                + "\",\"email_verified\":true}").getBytes()) + ".c2lnbmF0dXJl";
    }

    // --- The stub ---

    static void answer(HttpServerRequest req) {
        req.body().onSuccess(body -> {
            var host = req.getHeader("Host");
            seen.add(req.method() + " " + host + " " + req.uri() + " | " + req.getHeader("Authorization"));
            var resp = req.response().putHeader("Content-Type", "application/json");
            if (GoogleAccounts.TOKEN.equals(host) && req.path().equals("/token")) {
                tokenRequests.incrementAndGet();
                tokenBodies.add(body.toString());
                if (dropTokenConnection) {
                    req.connection().close();
                    return;
                }
                if (stallTokenAnswer) {
                    return;
                }
                if (tokenError != null) {
                    resp.setStatusCode(tokenErrorStatus).end("{\"error\":\"" + tokenError + "\",\"error_description\":\"stub\"}");
                    return;
                }
                var sent = GoogleAuthRoute.parseForm(body);
                var secret = sent.getOrDefault("client_secret", "");
                if ("refresh_token".equals(sent.get("grant_type")) && !CLIENT_SECRET.equals(secret)) {
                    // RFC 6749 5.2: a missing secret is a malformed request, a wrong one an unknown client
                    Runnable refusal = () -> resp.setStatusCode(secret.isEmpty() ? 400 : 401)
                            .end("{\"error\":\"" + (secret.isEmpty() ? "invalid_request" : "invalid_client") + "\"}");
                    if (holdClientRefusals) {
                        var context = Vertx.currentContext();
                        heldClientRefusals.add(() -> context.runOnContext(v -> refusal.run()));
                    } else {
                        refusal.run();
                    }
                    return;
                }
                var minted = real(mintedTtlSeconds);
                // A valid answer, padded past the route's bound when the test asks for an oversized one
                resp.end("{\"access_token\":\"" + minted.accessToken() + "\",\"expires_in\":" + mintedTtlSeconds
                        + (mintRefreshToken ? ",\"refresh_token\":\"" + minted.refreshToken() + "\"" : "")
                        + ",\"scope\":\"" + mintedScope + "\",\"token_type\":\"Bearer\""
                        + ",\"id_token\":\"" + idToken(mintedEmail) + "\""
                        + (oversizedTokenAnswer ? ",\"pad\":\"" + "x".repeat(96 * 1024) + "\"" : "") + "}");
                return;
            }
            if (GoogleAccounts.TOKEN.equals(host) && req.path().equals("/revoke")) {
                resp.end("{}");
                return;
            }
            if (GoogleAccounts.USERINFO.equals(host)) {
                resp.setStatusCode(backendRefuses ? 401 : 200).end("{\"email\":\"" + mintedEmail + "\"}");
                return;
            }
            if (holdBackendAnswers) {
                var context = Vertx.currentContext();
                heldBackendAnswers.add(() -> context.runOnContext(v -> resp.setStatusCode(401).end("{}")));
                return;
            }
            resp.setStatusCode(backendRefuses ? 401 : 200).end("{\"ok\":true}");
        });
    }

    // --- A container's client ---

    static ChatGptRouteTest.Reply send(String host, String rawHead, String body) throws Exception {
        return ChatGptRouteTest.sendTo(mitmPort, host, host, rawHead, body);
    }

    static ChatGptRouteTest.Reply backend(String host, String method, String target, String bearer) throws Exception {
        return send(host, method + " " + target + " HTTP/1.1\r\nHost: " + host + "\r\n"
                + (bearer == null ? "" : "Authorization: Bearer " + bearer + "\r\n")
                + "User-Agent: antigravity/cli/1.5.12 (aidev_client)\r\nContent-Type: application/json\r\n",
                method.equals("POST") ? "{\"project\":\"stub-project\"}" : "");
    }

    static String form(Map<String, String> pairs) {
        var out = new StringBuilder();
        pairs.forEach((k, v) -> out.append(out.isEmpty() ? "" : "&").append(k).append('=')
                .append(URLEncoder.encode(v, StandardCharsets.UTF_8)));
        return out.toString();
    }

    static Map<String, String> exchangeForm(String code) {
        var form = new java.util.LinkedHashMap<String, String>();
        form.put("client_id", GoogleAccounts.LEGACY_CLIENT_ID);
        form.put("client_secret", CLIENT_SECRET);
        form.put("code", code);
        form.put("code_verifier", "verifier-" + code);
        form.put("grant_type", "authorization_code");
        form.put("redirect_uri", GoogleAuthRoute.AGY_REDIRECT_URI);
        return form;
    }

    static Map<String, String> refreshForm(String refreshToken) {
        var form = new java.util.LinkedHashMap<String, String>();
        form.put("client_id", GoogleAccounts.LEGACY_CLIENT_ID);
        form.put("client_secret", CLIENT_SECRET);
        form.put("grant_type", "refresh_token");
        form.put("refresh_token", refreshToken);
        return form;
    }

    private static final String AUTH = "https://www.googleapis.com/auth/";
    /** What agy 1.6.4 names in its code exchange, right after it, and at every later start. */
    static final String UNIFIED_EXCHANGE_SCOPE = "openid " + AUTH + "userinfo.email";
    static final String UNIFIED_FIRST_SCOPE = AUTH + "cloud-platform " + AUTH + "userinfo.email " + AUTH + "userinfo.profile "
            + AUTH + "cclog " + AUTH + "experimentsandconfigs";
    static final String UNIFIED_SCOPE = UNIFIED_FIRST_SCOPE + " " + AUTH + "aicode";

    /** {@code form} as agy 1.6.4 sends it: its other client, and a scope unless {@code scope} is null. */
    static Map<String, String> unified(Map<String, String> form, String scope) {
        form.put("client_id", GoogleAccounts.UNIFIED_CLIENT_ID);
        if (scope != null) form.put("scope", scope);
        return form;
    }

    static ChatGptRouteTest.Reply token(String body) throws Exception {
        return send(GoogleAccounts.TOKEN, "POST /token HTTP/1.1\r\nHost: oauth2.googleapis.com\r\n"
                + "Content-Type: application/x-www-form-urlencoded\r\nUser-Agent: Go-http-client/1.1\r\n", body);
    }

    static java.util.List<String> seenOn(String host) {
        return seen.stream().filter(s -> s.contains(" " + host + " ")).toList();
    }

    static io.hyperfoil.tools.jjq.value.JqValue json(ChatGptRouteTest.Reply reply) {
        return JqValues.parseStrict(reply.body());
    }

    // --- Sign-in ---

    @Test
    void aSignInFromAnInstanceOnAGoogleAccountBecomesItsSessionAndTheGuestGetsPlaceholders() throws Exception {
        var reply = token(form(exchangeForm("4/0Acode")));

        assertEquals(200, reply.status(), reply.body());
        assertEquals(1, tokenRequests.get());
        assertEquals(form(exchangeForm("4/0Acode")), tokenBodies.peek(), "agy's exchange goes to Google as it came");
        var session = store.read(ACCOUNT);
        assertNotNull(session, "the account signed in");
        assertEquals("user@example.invalid", session.tokens().email());
        assertTrue(session.tokens().accessToken().startsWith("ya29.real-"));
        assertTrue(session.tokens().refreshToken().startsWith("1//real-"));
        var answer = json(reply);
        var access = answer.pathText("access_token", "");
        var refresh = answer.pathText("refresh_token", "");
        assertTrue(access.startsWith("ya29.isx_"), access);
        assertTrue(refresh.startsWith("1//isx_"), refresh);
        var minted = GooglePlaceholders.digestOf(access);
        assertEquals(minted, GooglePlaceholders.digestOf(refresh));
        assertNotEquals(digest(), minted, "the proxy cannot mint the instance's own proof");
        assertTrue(proxy.googleAuth.mintedDigests().contains(minted));
        assertEquals("user@example.invalid", GooglePlaceholders.emailOf(answer.pathText("id_token", "")));
        assertTrue(answer.path("expires_in").asLong(0) > 3500);
        assertFalse(reply.body().contains(session.tokens().accessToken()) || reply.body().contains(session.tokens().refreshToken()),
                "nothing real reaches the guest: " + reply.body());

        // The run that signed in works on the minted digest, and so does the instance's own proof
        assertEquals(200, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist", access).status());
        assertEquals(200, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist",
                GooglePlaceholders.accessToken(digest())).status());
        var upstream = seenOn(GoogleAccounts.BACKEND);
        assertEquals(2, upstream.size(), seen.toString());
        upstream.forEach(line -> assertTrue(line.endsWith("| Bearer " + session.tokens().accessToken()), line));
    }

    /** agy 1.6.4 (#3805): its exchange brings a token that only names the user, and its next refresh the backend's. */
    @Test
    void aUnifiedSignInIsKeptAndItsFirstRefreshBringsTheBackendsToken() throws Exception {
        mintedScope = UNIFIED_EXCHANGE_SCOPE;
        var reply = token(form(unified(exchangeForm("4/0Aunified"), UNIFIED_EXCHANGE_SCOPE)));

        assertEquals(200, reply.status(), reply.body());
        var signedIn = store.read(ACCOUNT);
        assertNotNull(signedIn, "the account signed in: " + reply.body());
        assertFalse(reply.body().contains(signedIn.tokens().accessToken()) || reply.body().contains(signedIn.tokens().refreshToken()),
                "nothing real reaches the guest: " + reply.body());
        assertTrue(json(reply).path("expires_in").asLong(0) > 3500, "agy is told the token's own time");
        var refreshToken = json(reply).pathText("refresh_token", "");
        assertEquals(401, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist",
                GooglePlaceholders.accessToken(digest())).status(), "an instance whose look-alike is current is told to refresh");
        assertTrue(seenOn(GoogleAccounts.BACKEND).isEmpty(), "the token that only names the user stays off the backend");
        mintedScope = UNIFIED_FIRST_SCOPE;

        var first = token(form(unified(refreshForm(refreshToken), UNIFIED_FIRST_SCOPE)));

        assertEquals(200, first.status(), first.body());
        assertEquals(form(unified(refreshForm(signedIn.tokens().refreshToken()), UNIFIED_FIRST_SCOPE)),
                java.util.List.copyOf(tokenBodies).get(1), "agy's refresh, with the real refresh token");
        var upgraded = store.read(ACCOUNT);
        assertNotEquals(signedIn.tokens().accessToken(), upgraded.tokens().accessToken());
        assertEquals(200, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist",
                json(first).pathText("access_token", "")).status());
        assertTrue(seenOn(GoogleAccounts.BACKEND).getFirst().endsWith("| Bearer " + upgraded.tokens().accessToken()));

        // A new branch starts with its own proof and no sign-in, and is answered from the session
        assertEquals(200, token(form(unified(refreshForm(GooglePlaceholders.refreshToken(digest())), UNIFIED_SCOPE))).status());
        assertEquals(2, tokenRequests.get(), tokenBodies.toString());
    }

    /** The older client's exchange names no scope, so an answer that names none either still brings the backend's token. */
    @Test
    void anOlderClientsSignInWhoseAnswerNamesNoScopeWorksAtOnce() throws Exception {
        mintedScope = "";
        var reply = token(form(exchangeForm("4/0Anoscope")));

        assertEquals(200, reply.status(), reply.body());
        assertEquals(200, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist",
                json(reply).pathText("access_token", "")).status());
    }

    /** The first refresh after a unified sign-in brings the backend's token, so an earlier refusal must not delay it. */
    @Test
    void aSignInEndsTheWaitOfAnEarlierRefusedRefresh() throws Exception {
        store.create(ACCOUNT, unifiedSession(-10));
        var wrongSecret = unified(refreshForm(GooglePlaceholders.refreshToken(digest())), UNIFIED_SCOPE);
        wrongSecret.put("client_secret", "x");
        assertEquals(401, token(form(wrongSecret)).status());
        mintedScope = UNIFIED_EXCHANGE_SCOPE;
        var signedIn = token(form(unified(exchangeForm("4/0Aagain"), UNIFIED_EXCHANGE_SCOPE)));
        assertEquals(200, signedIn.status(), signedIn.body());

        var first = token(form(unified(refreshForm(json(signedIn).pathText("refresh_token", "")), UNIFIED_FIRST_SCOPE)));

        assertEquals(200, first.status(), first.body());
    }

    /** A token that only names the user, with no refresh token to get the backend's, must not replace a session that works. */
    @Test
    void aUnifiedSignInWithNoRefreshTokenKeepsTheEarlierSession() throws Exception {
        var earlier = store.create(ACCOUNT, unifiedSession(3000));
        mintedScope = UNIFIED_EXCHANGE_SCOPE;
        mintRefreshToken = false;

        var reply = token(form(unified(exchangeForm("4/0Anorefresh"), UNIFIED_EXCHANGE_SCOPE)));

        assertEquals(502, reply.status(), reply.body());
        assertFalse(reply.body().contains("ya29."), "nothing real reaches the guest: " + reply.body());
        assertEquals(earlier.sessionId(), store.read(ACCOUNT).sessionId());
    }

    /** The unified refresh token can mint any scope Google granted it, so a guest's own choice never reaches Google. */
    @Test
    void aScopeAgyDoesNotAskForIsRefusedNeverRelayed() throws Exception {
        var refresh = GooglePlaceholders.refreshToken(digest());
        store.create(ACCOUNT, unifiedSession(-10));
        for (var scope : new String[]{null, "", UNIFIED_EXCHANGE_SCOPE, AUTH + "flexible-api", UNIFIED_SCOPE + " " + AUTH + "drive",
                UNIFIED_SCOPE.replace(" ", "\t")}) {
            assertEquals(400, token(form(unified(refreshForm(refresh), scope))).status(), "refresh for " + scope);
        }
        for (var scope : new String[]{null, UNIFIED_SCOPE, UNIFIED_EXCHANGE_SCOPE + " " + AUTH + "flexible-api"}) {
            assertEquals(400, token(form(unified(exchangeForm("4/0Ascope"), scope))).status(), "exchange for " + scope);
        }
        // The older client names none
        var legacy = refreshForm(refresh);
        legacy.put("scope", UNIFIED_SCOPE);
        assertEquals(400, token(form(legacy)).status());
        assertEquals(0, tokenRequests.get(), tokenBodies.toString());
    }

    /** Google refreshes a token only for the client it was issued to (#3805). */
    @Test
    void aRefreshByAnotherClientThanTheSessionsIsAnsweredFromItOrRefusedNeverRelayed() throws Exception {
        var refresh = form(unified(refreshForm(GooglePlaceholders.refreshToken(digest())), UNIFIED_SCOPE));
        store.create(ACCOUNT, real(3000));
        assertEquals(200, token(refresh).status(), "the token still works");
        store.create(ACCOUNT, real(60));
        assertEquals(200, token(refresh).status(), "due, but it still works");

        store.create(ACCOUNT, real(-10));
        var refused = token(refresh);
        assertEquals(401, refused.status(), refused.body());
        assertEquals("invalid_grant", json(refused).pathText("error", ""));
        assertTrue(refused.body().contains("sign in again"), refused.body());
        assertEquals(0, tokenRequests.get(), tokenBodies.toString());

        store.create(ACCOUNT, unifiedSession(-10));
        assertEquals(401, token(form(refreshForm(GooglePlaceholders.refreshToken(digest())))).status());
        assertEquals(0, tokenRequests.get(), tokenBodies.toString());
    }

    /** macOS: agy 1.6.4's refused first refresh opens the sign-in window, with no session or another client's. */
    @Test
    void onMacOsAUnifiedRefreshThatNeedsASignInLetsThatInstanceSignIn() throws Exception {
        macOs(listed(INSTANCE, "10.166.11.2", SECRET, SECRET, null));
        var refresh = form(unified(refreshForm(GooglePlaceholders.refreshToken(digest())), UNIFIED_SCOPE));
        var exchange = form(unified(exchangeForm("4/0Amac"), UNIFIED_EXCHANGE_SCOPE));
        mintedScope = UNIFIED_EXCHANGE_SCOPE;
        assertEquals(403, token(exchange).status(), "nobody asked yet");

        assertEquals(401, token(refresh).status());
        assertEquals(200, token(exchange).status());
        assertEquals(GoogleAccounts.UNIFIED_CLIENT_ID, store.read(ACCOUNT).tokens().clientId());

        store.create(ACCOUNT, real(-10));
        assertEquals(403, token(exchange).status(), "the window closed with the sign-in");
        assertEquals(401, token(refresh).status());
        assertEquals(200, token(exchange).status());
    }

    /** A session agy 1.6.4 signed in to. */
    static GoogleSessionStore.Tokens unifiedSession(long ttlSeconds) {
        var tokens = real(ttlSeconds);
        return new GoogleSessionStore.Tokens(tokens.accessToken(), tokens.refreshToken(), tokens.expiry(), tokens.email(),
                GoogleAccounts.UNIFIED_CLIENT_ID);
    }

    /** The session's token and the instance's proof stay off the hosts that serve neither (#3805). */
    @Test
    void aLookAlikeIsRefusedAtAHostThatTakesNoSessionToken() throws Exception {
        store.create(ACCOUNT, real(3000));
        var lookAlike = GooglePlaceholders.accessToken(digest());
        assertEquals(403, backend(GoogleAccounts.BUSINESS, "GET", "/v1beta:fetchLicenses", lookAlike).status());
        assertEquals(403, backend(GoogleAccounts.BUSINESS, "POST", "/v1internal:loadCodeAssist", lookAlike).status());
        assertEquals(403, backend(GoogleAccounts.TOKEN, "GET", "/v1internal:loadCodeAssist", lookAlike).status());
        assertTrue(seen.isEmpty(), seen.toString());

        assertEquals(200, backend(GoogleAccounts.BUSINESS, "GET", "/v1beta:fetchLicenses", "ya29.a-guests-own").status());
        assertEquals(1, seenOn(GoogleAccounts.BUSINESS).size(), "a request that claims nothing is the guest's own");
    }

    @Test
    void aSignInAgainReplacesTheSessionAndAnEarlierMintedDigestStopsWorking() throws Exception {
        var first = json(token(form(exchangeForm("4/0Afirst"))));
        var firstDigest = GooglePlaceholders.digestOf(first.pathText("access_token", ""));
        var before = store.read(ACCOUNT);
        mintedEmail = "second@example.invalid";

        var second = json(token(form(exchangeForm("4/0Asecond"))));

        var after = store.read(ACCOUNT);
        assertNotEquals(before.sessionId(), after.sessionId());
        assertEquals("second@example.invalid", after.tokens().email());
        // The earlier digest still names the account: the session is the account's, not a run's
        assertEquals(200, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist",
                GooglePlaceholders.accessToken(firstDigest)).status());
        assertTrue(seenOn(GoogleAccounts.BACKEND).getFirst().endsWith("| Bearer " + after.tokens().accessToken()));
        assertNotEquals(firstDigest, GooglePlaceholders.digestOf(second.pathText("access_token", "")));
    }

    @Test
    void aMintedDigestIsForgottenByARestartAndTheInstancesProofStillWorks() throws Exception {
        var minted = json(token(form(exchangeForm("4/0Acode")))).pathText("access_token", "");
        proxy.googleAuth.forgetMinted();
        assertEquals(401, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist", minted).status());
        assertEquals(200, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist",
                GooglePlaceholders.accessToken(digest())).status(), "what the next login's script writes");
    }

    @Test
    void aSignInFromAnInstanceOnAKeyAccountIsItsOwnAndRelayedUntouched() throws Exception {
        bind(SECRET, SECRET, "work");
        var reply = token(form(exchangeForm("4/0Amine")));

        assertEquals(200, reply.status(), reply.body());
        assertTrue(json(reply).pathText("access_token", "").startsWith("ya29.real-"), "Google's own answer, as it came");
        assertNull(store.read(ACCOUNT), "no session was kept for anyone");
        assertTrue(proxy.googleAuth.mintedDigests().isEmpty());
    }

    @Test
    void anOversizedTokenRequestIsRefusedNeverRelayed() throws Exception {
        var padded = form(exchangeForm("4/0Apadded")) + "&pad=" + "x".repeat(70_000);
        var declared = token(padded);
        assertEquals(413, declared.status());
        var chunked = send(GoogleAccounts.TOKEN, "POST /token HTTP/1.1\r\nHost: oauth2.googleapis.com\r\n"
                + "Content-Type: application/x-www-form-urlencoded\r\nTransfer-Encoding: chunked\r\n",
                Integer.toHexString(padded.length()) + "\r\n" + padded + "\r\n0\r\n\r\n");
        assertEquals(413, chunked.status());
        assertEquals(0, tokenRequests.get(), "nothing reaches Google: " + tokenBodies);
        assertNull(store.read(ACCOUNT));
    }

    /** macOS: the address names no instance, so the sign-in is held to the instance that proved itself and was told to sign in. */
    @Test
    void onMacOsASignInIsKeptOnlyForTheInstanceThatWasToldToSignIn() throws Exception {
        var worker = listed(INSTANCE, "10.166.11.2", SECRET, SECRET, null);
        var keyed = listed("keyed", "10.166.11.3", OTHER_SECRET, OTHER_SECRET, "work");
        macOs(worker, keyed);

        // Nobody asked yet: refused, never relayed, so an API-key instance's sign-in cannot become the Google account's
        var unasked = token(form(exchangeForm("4/0Aunasked")));
        assertEquals(403, unasked.status(), unasked.body());
        assertTrue(unasked.body().contains("cannot tell which instance this sign-in is for"), unasked.body());
        assertEquals(0, tokenRequests.get());
        assertNull(store.read(ACCOUNT));

        // agy's first request on the seeded file: a refresh with the worker's proof, told to sign in
        var refresh = token(form(refreshForm(GooglePlaceholders.refreshToken(digest()))));
        assertEquals(401, refresh.status());
        assertTrue(refresh.body().contains("no Google session yet"), refresh.body());
        var kept = token(form(exchangeForm("4/0Aasked")));
        assertEquals(200, kept.status(), kept.body());
        var session = store.read(ACCOUNT);
        assertNotNull(session);
        var minted = GooglePlaceholders.digestOf(json(kept).pathText("access_token", ""));
        assertTrue(proxy.googleAuth.mintedDigests().contains(minted));
        assertFalse(kept.body().contains(session.tokens().accessToken()));

        // The minted digest serves the run that signed in while its instance runs, and no longer once it is gone
        assertEquals(200, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist", GooglePlaceholders.accessToken(minted)).status());
        assertTrue(seenOn(GoogleAccounts.BACKEND).getFirst().endsWith("| Bearer " + session.tokens().accessToken()));
        macOs(keyed);
        assertEquals(401, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist", GooglePlaceholders.accessToken(minted)).status());

        // A second sign-in with nobody asked again is refused: the window closed with the exchange
        macOs(worker, keyed);
        assertEquals(403, token(form(exchangeForm("4/0Aagain"))).status());
    }

    @Test
    void onMacOsAMintedDigestStopsWorkingWhenTheInstanceChangesAccountOrIncarnation() throws Exception {
        var worker = listed(INSTANCE, "10.166.11.2", SECRET, SECRET, null);
        macOs(worker);

        assertEquals(401, token(form(refreshForm(GooglePlaceholders.refreshToken(digest())))).status());
        var kept = token(form(exchangeForm("4/0Amacos-bound")));
        assertEquals(200, kept.status(), kept.body());
        var minted = GooglePlaceholders.accessToken(GooglePlaceholders.digestOf(json(kept).pathText("access_token", "")));
        assertEquals(200, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist", minted).status());

        // Re-pinning the instance to a key account invalidates the minted digest even while it stays running
        macOs(listed(INSTANCE, "10.166.11.2", SECRET, SECRET, "work"));
        assertEquals(401, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist", minted).status());

        // A new incarnation with the same name and account is not the run that signed in
        var recreated = worker.replace("2026-10-01T00:00:00Z", "2026-10-02T00:00:00Z");
        macOs(recreated);
        assertEquals(401, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist", minted).status());

        // On Linux (byProofAlone false), an unresolved source address never matches a macOS-minted digest
        proxy.proofIdentifies = (remote, local) -> false;
        useListing("[" + worker + "]");
        assertEquals(401, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist", minted).status());
    }

    @Test
    void onMacOsASignInIsRefusedWhenTheInstanceToldToSignInWasRecreatedBeforeTheExchange() throws Exception {
        var worker = listed(INSTANCE, "10.166.11.2", SECRET, SECRET, null);
        macOs(worker);
        assertEquals(401, token(form(refreshForm(GooglePlaceholders.refreshToken(digest())))).status());

        // Same name, same account, a new run: not the one that was told to sign in
        macOs(worker.replace("2026-10-01T00:00:00Z", "2026-10-02T00:00:00Z"));
        var refused = token(form(exchangeForm("4/0Arecreated")));
        assertEquals(403, refused.status(), refused.body());
        assertTrue(refused.body().contains("cannot tell which instance this sign-in is for"), refused.body());
        assertEquals(0, tokenRequests.get());
        assertNull(store.read(ACCOUNT));
    }

    @Test
    void onMacOsASignInIsRefusedWhenTheInstanceToldToSignInWasMovedToAnotherAccountBeforeTheExchange() throws Exception {
        macOs(listed(INSTANCE, "10.166.11.2", SECRET, SECRET, null));
        assertEquals(401, token(form(refreshForm(GooglePlaceholders.refreshToken(digest())))).status());

        // Moved to another Google account: its sign-in must not become the session of the account it was told about
        macOs(listed(INSTANCE, "10.166.11.2", SECRET, SECRET, "office"));
        var refused = token(form(exchangeForm("4/0Amoved")));
        assertEquals(403, refused.status(), refused.body());
        assertTrue(refused.body().contains("cannot tell which instance this sign-in is for"), refused.body());
        assertEquals(0, tokenRequests.get());
        assertNull(store.read(ACCOUNT));
        assertNull(store.read("office"));
    }

    @Test
    void onLinuxAMintedDigestStopsWorkingWhenTheInstanceIsRecreatedAtTheSameAddress() throws Exception {
        var kept = token(form(exchangeForm("4/0Alinux-bound")));
        assertEquals(200, kept.status(), kept.body());
        var minted = GooglePlaceholders.accessToken(GooglePlaceholders.digestOf(json(kept).pathText("access_token", "")));
        assertEquals(200, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist", minted).status());

        var recreated = listed(INSTANCE, "127.0.0.1", SECRET, SECRET, null)
                .replace("2026-10-01T00:00:00Z", "2026-10-02T00:00:00Z");
        useListing("[" + recreated + "]");
        assertEquals(401, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist", minted).status());
    }

    private static ProxyActivity activityNow() {
        var incarnations = proxy.instanceRegistry().incarnations();
        return proxy.apiActivity.snapshot(incarnations.byName(), incarnations.view());
    }

    @Test
    void onMacOsTheTrafficOfAProvenCallerIsCountedAsItsInstancesNotAsNobodys() throws Exception {
        macOs(listed(INSTANCE, "10.166.11.2", SECRET, SECRET, null));
        var before = activityNow();
        var workerBefore = before.instances().get(INSTANCE);
        var servedBefore = workerBefore == null ? 0 : workerBefore.traffic().total().requests();

        // 1. Proven refresh before sign-in (401 NOT_SIGNED_IN, still identifies worker)
        assertEquals(401, token(form(refreshForm(GooglePlaceholders.refreshToken(digest())))).status());
        // 2. Sign-in code exchange (200, attributed to worker)
        var kept = token(form(exchangeForm("4/0Aflow")));
        assertEquals(200, kept.status(), kept.body());
        var minted = GooglePlaceholders.digestOf(json(kept).pathText("access_token", ""));
        // 3. Backend call using minted digest (200, attributed to worker)
        assertEquals(200, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist",
                GooglePlaceholders.accessToken(minted)).status());
        // 4. Backend call using instance proof (200, attributed to worker)
        assertEquals(200, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist",
                GooglePlaceholders.accessToken(digest())).status());
        // 5. Refused call with unknown proof (401, unattributed)
        assertEquals(401, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist",
                GooglePlaceholders.accessToken(otherDigest())).status());

        var refusedCounted = before.unattributed().total().requests() + 1;
        Eventually.await("the refused request counted", Duration.ofSeconds(5),
                () -> activityNow().unattributed().total().requests() >= refusedCounted,
                () -> activityNow().unattributed().toString());
        var activity = activityNow();
        var worker = activity.instances().get(INSTANCE);
        assertNotNull(worker, activity.toString());
        assertEquals(servedBefore + 4, worker.traffic().total().requests(),
                "refresh, sign-in, minted backend, and proven backend: " + worker);
        assertTrue(worker.identifiedByProof(), worker.toString());
        assertEquals(refusedCounted, activity.unattributed().total().requests(),
                "only the refused one: " + activity.unattributed());
    }

    @Test
    void onMacOsTwoInstancesToldToSignInAtOnceAreRefusedUntilOneSignsIn() throws Exception {
        var worker = listed(INSTANCE, "10.166.11.2", SECRET, SECRET, null);
        var other = listed("other", "10.166.11.3", OTHER_SECRET, OTHER_SECRET, null);
        macOs(worker, other);
        assertEquals(401, token(form(refreshForm(GooglePlaceholders.refreshToken(digest())))).status());
        assertEquals(401, token(form(refreshForm(GooglePlaceholders.refreshToken(otherDigest())))).status());
        var ambiguous = token(form(exchangeForm("4/0Awhich")));
        assertEquals(403, ambiguous.status(), ambiguous.body());
        assertTrue(ambiguous.body().contains("several instances"), ambiguous.body());
        assertEquals(0, tokenRequests.get());
    }

    @Test
    void aUserinfoRefusalIsNoBackendRefusal() throws Exception {
        var session = store.create(ACCOUNT, real(3600));
        backendRefuses = true;
        assertEquals(401, backend(GoogleAccounts.USERINFO, "GET", "/oauth2/v2/userinfo", GooglePlaceholders.accessToken(digest())).status());
        assertFalse(proxy.googleAuth.refuses(ACCOUNT, session.sessionId()), "only the Code Assist hosts judge the token");
        backendRefuses = false;
        assertEquals(200, token(form(refreshForm(GooglePlaceholders.refreshToken(digest())))).status());
        assertEquals(0, tokenRequests.get(), "the token still had time left and nothing refused it");
    }

    @Test
    void aSignInFromNobodyIsRelayedUntouchedOnLinux() throws Exception {
        useListing("[]");
        var reply = token(form(exchangeForm("4/0Astranger")));

        assertEquals(200, reply.status(), reply.body());
        assertTrue(json(reply).pathText("access_token", "").startsWith("ya29.real-"));
        assertNull(store.read(ACCOUNT));
    }

    /** agy's exchange from an instance on a Google account is never relayed: a shape isx does not know is refused, so no real token lands in the guest. */
    @Test
    void anAgyExchangeOfAnUnknownShapeFromAGoogleAccountInstanceIsRefusedNotRelayed() throws Exception {
        var form = exchangeForm("4/0Anew");
        form.put("scope", "openid");
        var reply = token(form(form));

        assertEquals(400, reply.status(), reply.body());
        assertEquals(0, tokenRequests.get(), "never relayed");
        assertNull(store.read(ACCOUNT));
        assertTrue(proxy.googleAuth.mintedDigests().isEmpty());
    }

    /**
     * The Antigravity app's server in an instance signs in with agy's client id and a loopback
     * redirect (design/proxy.md "The Antigravity app over SSH puts its Google sign-in in the
     * instance"): on a Google account that exchange is refused, so its real tokens stay out of the guest.
     */
    @Test
    void anAgyExchangeWithALoopbackRedirectFromAGoogleAccountInstanceIsRefusedNotRelayed() throws Exception {
        var form = exchangeForm("4/0Aloopback");
        form.put("redirect_uri", "http://localhost:43117/auth/callback");
        var reply = token(form(form));

        assertEquals(400, reply.status(), reply.body());
        assertEquals(0, tokenRequests.get(), "never relayed");
        assertNull(store.read(ACCOUNT));
        assertTrue(proxy.googleAuth.mintedDigests().isEmpty());
    }

    /** JSON, query-string, Content-Encoded, and non-canonical-path token requests must never bypass sign-in interception. */
    @Test
    void alternativeEncodingsAndPathsOnTokenEndpointAreRefusedNotRelayed() throws Exception {
        var jsonBody = "{\"grant_type\":\"authorization_code\",\"client_id\":\"" + GoogleAccounts.LEGACY_CLIENT_ID
                + "\",\"code\":\"4/0Ajson\",\"redirect_uri\":\"" + GoogleAuthRoute.AGY_REDIRECT_URI + "\"}";
        var jsonReply = send(GoogleAccounts.TOKEN, "POST /token HTTP/1.1\r\nHost: oauth2.googleapis.com\r\n"
                + "Content-Type: application/json\r\n", jsonBody);
        assertEquals(400, jsonReply.status(), jsonReply.body());
        assertEquals("close", jsonReply.headers().get("connection"), "the unread body leaves the connection unusable");

        var queryReply = send(GoogleAccounts.TOKEN, "POST /token?" + form(exchangeForm("4/0Aquery"))
                + " HTTP/1.1\r\nHost: oauth2.googleapis.com\r\n"
                + "Content-Type: application/x-www-form-urlencoded\r\n", "");
        assertEquals(400, queryReply.status(), queryReply.body());

        var encodedReply = send(GoogleAccounts.TOKEN, "POST /token HTTP/1.1\r\nHost: oauth2.googleapis.com\r\n"
                + "Content-Type: application/x-www-form-urlencoded\r\nContent-Encoding: gzip\r\n",
                form(exchangeForm("4/0Agzip")));
        assertEquals(400, encodedReply.status(), encodedReply.body());

        for (var path : new String[]{"//token", "/./token", "/%74oken"}) {
            var pathReply = send(GoogleAccounts.TOKEN, "POST " + path + " HTTP/1.1\r\nHost: oauth2.googleapis.com\r\n"
                    + "Content-Type: application/x-www-form-urlencoded\r\n", form(exchangeForm("4/0Apath")));
            assertEquals(400, pathReply.status(), path + " -> " + pathReply.body());
        }

        var utf16Reply = send(GoogleAccounts.TOKEN, "POST /token HTTP/1.1\r\nHost: oauth2.googleapis.com\r\n"
                + "Content-Type: application/x-www-form-urlencoded; charset=UTF-16\r\n", form(exchangeForm("4/0Autf16")));
        assertEquals(400, utf16Reply.status(), utf16Reply.body());

        var repeated = form(exchangeForm("4/0Arepeat")) + "&grant_type=other";
        var repeatedReply = send(GoogleAccounts.TOKEN, "POST /token HTTP/1.1\r\nHost: oauth2.googleapis.com\r\n"
                + "Content-Type: application/x-www-form-urlencoded\r\n", repeated);
        assertEquals(400, repeatedReply.status(), repeatedReply.body());

        // A revocation in JSON would carry the look-alike, and with it the instance's proof, to Google
        var jsonRevoke = send(GoogleAccounts.TOKEN, "POST /revoke HTTP/1.1\r\nHost: oauth2.googleapis.com\r\n"
                + "Content-Type: application/json\r\n", "{\"token\":\"" + GooglePlaceholders.accessToken(digest()) + "\"}");
        assertEquals(400, jsonRevoke.status(), jsonRevoke.body());

        assertEquals(0, tokenRequests.get(), "none of the bypass shapes may reach Google");
        assertTrue(seenOn(GoogleAccounts.TOKEN).isEmpty(), "nothing relayed to oauth2.googleapis.com: " + seen);
        assertNull(store.read(ACCOUNT));
    }

    /** The shapes refused for a Google account are an API-key instance's own requests, relayed as they came. */
    @Test
    void aKeyAccountInstancesTokenRequestsInOtherShapesAreRelayedUntouched() throws Exception {
        bind(SECRET, SECRET, "work");
        var jsonBody = "{\"grant_type\":\"authorization_code\",\"client_id\":\"" + GoogleAccounts.LEGACY_CLIENT_ID
                + "\",\"code\":\"4/0Akeyjson\",\"redirect_uri\":\"" + GoogleAuthRoute.AGY_REDIRECT_URI + "\"}";
        var jsonReply = send(GoogleAccounts.TOKEN, "POST /token HTTP/1.1\r\nHost: oauth2.googleapis.com\r\n"
                + "Content-Type: application/json\r\n", jsonBody);
        assertEquals(200, jsonReply.status(), jsonReply.body());
        assertTrue(json(jsonReply).pathText("access_token", "").startsWith("ya29.real-"), jsonReply.body());
        assertEquals(java.util.List.of(jsonBody), java.util.List.copyOf(tokenBodies), "the body reaches Google as it came");

        var infoReply = send(GoogleAccounts.TOKEN, "POST /tokeninfo HTTP/1.1\r\nHost: oauth2.googleapis.com\r\n"
                + "Content-Type: application/x-www-form-urlencoded\r\n", "access_token=ya29.someone-elses");
        assertEquals(200, infoReply.status(), infoReply.body());
        assertTrue(seenOn(GoogleAccounts.TOKEN).stream().anyMatch(line -> line.startsWith("POST ") && line.contains(" /tokeninfo ")),
                seen.toString());
        assertNull(store.read(ACCOUNT));
        assertNull(store.read("work"));
    }

    // --- Sign-ins isx does not keep (#2715) ---

    private static final String FORM = "Content-Type: application/x-www-form-urlencoded\r\n";
    private static final String JSON = "Content-Type: application/json\r\n";
    private static final String STS_EXCHANGE = "/v1/oauthtoken";

    static ChatGptRouteTest.Reply post(String host, String target, String headers, String body) throws Exception {
        return send(host, "POST " + target + " HTTP/1.1\r\nHost: " + host + "\r\n" + headers, body);
    }

    static Map<String, String> othersExchange() {
        var form = exchangeForm("4/0Aother");
        form.put("client_id", "another-client.apps.googleusercontent.com");
        return form;
    }

    static String grant(String type) {
        return form(Map.of("grant_type", type, "client_id", "another-client", "device_code", "AH-1"));
    }

    /** Every request that asks Google for tokens isx does not keep: host, target, headers, body. */
    static java.util.List<String[]> signInsNotKept() {
        var others = form(othersExchange());
        var list = new java.util.ArrayList<String[]>();
        list.add(new String[]{GoogleAccounts.TOKEN, "/token", FORM, others});
        for (var target : new String[]{"/oauth2/v3/token", "/oauth2/v4/token"}) {
            list.add(new String[]{GoogleAccounts.USERINFO, target, FORM, others});
            list.add(new String[]{GoogleAccounts.USERINFO, target, FORM, form(exchangeForm("4/0Aagy"))});
        }
        list.add(new String[]{GoogleAccounts.STS, STS_EXCHANGE, FORM, others});
        for (var type : new String[]{"urn:ietf:params:oauth:grant-type:device_code", "http://oauth.net/grant_type/device/1.0",
                "a-grant-isx-does-not-know", ""}) {
            list.add(new String[]{GoogleAccounts.TOKEN, "/token", FORM, grant(type)});
        }
        list.add(new String[]{GoogleAccounts.TOKEN, "/device/code", FORM, "client_id=another-client&scope=openid"});
        return list;
    }

    /** Token requests the proxy cannot read as the form it judges, on the hosts #2941 did not cover. */
    static java.util.List<String[]> unreadable() {
        var others = form(othersExchange());
        var json = "{\"grant_type\":\"authorization_code\",\"code\":\"4/0Ajson\"}";
        var list = new java.util.ArrayList<String[]>();
        for (var target : new String[]{"//oauth2/v4/token", "/./oauth2/v4/token", "/oauth2/%764/token", "/foo/../oauth2/v4/token",
                "/oauth2/v4/token?alt=json", "/%6fauth2/v4/token", "/oauth2%2Fv4%2Ftoken", "https://www.googleapis.com/oauth2/v4/token"}) {
            list.add(new String[]{GoogleAccounts.USERINFO, target, FORM, others});
        }
        list.add(new String[]{GoogleAccounts.USERINFO, "/oauth2/v4/token", JSON, json});
        list.add(new String[]{GoogleAccounts.USERINFO, "/oauth2/v4/token", FORM + "Content-Encoding: gzip\r\n", others});
        list.add(new String[]{GoogleAccounts.STS, STS_EXCHANGE, JSON, json});
        list.add(new String[]{GoogleAccounts.STS, "/" + STS_EXCHANGE, FORM, others});
        list.add(new String[]{GoogleAccounts.STS, "//v1/token", FORM, others});
        return list;
    }

    /** Google runs a request with {@code X-HTTP-Method-Override: POST} as a POST, a GET with its form in the query included. */
    @Test
    void aTokenRequestSentAsAnotherMethodIsJudgedAsThePostGoogleRunsItAs() throws Exception {
        var others = form(othersExchange());
        var targets = new String[][]{{GoogleAccounts.TOKEN, "/token"}, {GoogleAccounts.USERINFO, "/oauth2/v4/token"},
                {GoogleAccounts.STS, STS_EXCHANGE}, {GoogleAccounts.TOKEN, "/device/code"}};
        for (var pin : new String[]{ACCOUNT, "work"}) {
            bind(SECRET, SECRET, pin);
            for (var t : targets) {
                var refused = t[1].equals("/device/code") ? 403 : 400;
                for (var method : new String[]{"PUT", "PATCH", "DELETE", "GET"}) {
                    seen.clear();
                    var inQuery = method.equals("GET");
                    var reply = send(t[0], method + " " + t[1] + (inQuery ? "?" + others : "") + " HTTP/1.1\r\nHost: " + t[0]
                            + "\r\nX-HTTP-Method-Override: POST\r\n" + (inQuery ? "" : FORM), inQuery ? "" : others);
                    var what = pin + " " + method + " " + t[0] + t[1] + " -> " + reply.status() + " " + reply.body();
                    assertEquals(pin.equals(ACCOUNT) ? refused : 200, reply.status(), what);
                    assertEquals(pin.equals(ACCOUNT) ? 0 : 1, seen.size(), what);
                }
            }
        }
        // Without the header Google serves no token to these methods, and other APIs keep theirs
        bind(SECRET, SECRET);
        assertEquals(200, send(GoogleAccounts.USERINFO, "GET /drive/v3/files HTTP/1.1\r\nHost: " + GoogleAccounts.USERINFO
                + "\r\nX-HTTP-Method-Override: POST\r\n", "").status());
        assertNull(store.read(ACCOUNT));
    }

    /** Google serves the host an absolute target names, whatever {@code Host} says, so no host may relay another's. */
    @Test
    void aTargetNamingAnotherHostIsRefusedForEveryCallerAtEveryHost() throws Exception {
        var others = form(othersExchange());
        for (var pin : new String[]{ACCOUNT, "work"}) {
            bind(SECRET, SECRET, pin);
            for (var host : new String[]{GoogleAccounts.USERINFO, GoogleAccounts.STS, GoogleAccounts.BACKEND, "generativelanguage.googleapis.com"}) {
                for (var target : new String[]{"https://oauth2.googleapis.com/token", "oauth2.googleapis.com/token", "https://accounts.google.com/o/oauth2/token",
                        "HTTPS://oauth2.googleapis.com/token", "https://" + host + "@oauth2.googleapis.com/token",
                        "https://" + host + ":443@oauth2.googleapis.com/token"}) {
                    var reply = post(host, target, FORM, others);
                    assertEquals(400, reply.status(), host + " " + target + " -> " + reply.body());
                }
            }
        }
        var upgrade = send(GoogleAccounts.BACKEND, "GET https://oauth2.googleapis.com/x HTTP/1.1\r\nHost: " + GoogleAccounts.BACKEND
                + "\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n", "");
        assertEquals(400, upgrade.status());
        assertTrue(seen.isEmpty(), "nothing reaches Google: " + seen);
    }

    @Test
    void onlyATargetOfTheHostARequestIsRoutedByIsItsOwn() {
        for (var own : new String[]{"/token", "//other.example/x", "*", "https://a.example/x", "http://a.example", "https://A.example.:443?q"}) {
            assertFalse(CallerCheck.targetsAnotherHost(own, "a.example"), own);
        }
        for (var other : new String[]{"https://b.example/x", "https://a.example.b.example/", "https://a.example\\\\@b.example/", "b.example:443",
                "a.example/x", "x?y=https://a.example/", "https:/b.example/", "https://a.example:80443/", ""}) {
            assertTrue(CallerCheck.targetsAnotherHost(other, "a.example"), other);
        }
    }

    private static void assertAll(java.util.List<String[]> requests, int status, boolean relayed) throws Exception {
        for (var r : requests) {
            seen.clear();
            var reply = post(r[0], r[1], r[2], r[3]);
            var what = r[0] + " " + r[1] + " " + r[3];
            assertEquals(status, reply.status(), what + " -> " + reply.body());
            assertEquals(relayed ? 1 : 0, seen.size(), what + " -> " + seen);
        }
        assertNull(store.read(ACCOUNT));
    }

    @Test
    void aSignInIsxDoesNotKeepIsRefusedOnAGoogleAccountAndRelayedOnAKeyAccount() throws Exception {
        assertAll(signInsNotKept(), 403, false);
        var refusal = json(post(GoogleAccounts.TOKEN, "/token", FORM, form(othersExchange()))).pathText("error_description", "");
        assertTrue(refusal.contains("instance 'worker' uses a Google account") && refusal.contains("isx account set worker gemini="), refusal);
        bind(SECRET, SECRET, "work");
        assertAll(signInsNotKept(), 200, true);
    }

    @Test
    void aTokenRequestTheProxyCannotReadIsRefusedAtEveryTokenHostOnAGoogleAccountOnly() throws Exception {
        assertAll(unreadable(), 400, false);
        bind(SECRET, SECRET, "work");
        assertAll(unreadable(), 200, true);
    }

    @Test
    void anOversizedTokenRequestIsRefusedAtEveryTokenHost() throws Exception {
        var padded = form(othersExchange()) + "&pad=" + "x".repeat(70_000);
        assertEquals(413, post(GoogleAccounts.USERINFO, "/oauth2/v4/token", FORM, padded).status());
        assertEquals(413, post(GoogleAccounts.STS, STS_EXCHANGE, FORM, padded).status());
        assertTrue(seen.isEmpty(), seen.toString());
    }

    @Test
    void anInstanceOnAGoogleAccountStillReachesGooglesOtherApis() throws Exception {
        var relayed = new java.util.ArrayList<String[]>();
        relayed.add(new String[]{GoogleAccounts.USERINFO, "/drive/v3/files", JSON, "{\"name\":\"notes\"}"});
        relayed.add(new String[]{GoogleAccounts.USERINFO, "/upload/storage/v1/b/bucket/o?name=oauth2/v4/token", JSON,
                "{\"pad\":\"" + "x".repeat(70_000) + "\"}"});
        // Workload Identity Federation exchanges a credential the guest already holds
        relayed.add(new String[]{GoogleAccounts.STS, "/v1/token", JSON, "{\"subjectToken\":\"mine\"}"});
        // gcloud auth login --cred-file asks right after whose the token is
        relayed.add(new String[]{GoogleAccounts.STS, "/v1/introspect", FORM, "token=mine"});
        for (var host : new String[][]{{GoogleAccounts.TOKEN, "/token"}, {GoogleAccounts.USERINFO, "/oauth2/v4/token"}}) {
            relayed.add(new String[]{host[0], host[1], FORM, form(refreshForm("1//my-own"))});
            for (var type : new String[]{"jwt-bearer", "token-exchange"}) {
                relayed.add(new String[]{host[0], host[1], FORM, grant("urn:ietf:params:oauth:grant-type:" + type)});
            }
        }
        assertAll(relayed, 200, true);
    }

    @Test
    void aPlaceholderIsNeverTakenOrRelayedByAHostThatDoesNotServeIt() throws Exception {
        var session = store.create(ACCOUNT, real(3600));
        var bearer = GooglePlaceholders.accessToken(digest());
        for (var r : new String[][]{{GoogleAccounts.TOKEN, "GET", "/v1internal:foo"}, {GoogleAccounts.TOKEN, "POST", "/token"},
                {GoogleAccounts.STS, "POST", "/v1internal:foo"}, {GoogleAccounts.STS, "POST", "/v1/token"}}) {
            assertEquals(403, backend(r[0], r[1], r[2], bearer).status(), String.join(" ", r));
        }
        var refresh = form(refreshForm(GooglePlaceholders.refreshToken(digest())));
        for (var pin : new String[]{null, "work"}) {
            bind(SECRET, SECRET, pin);
            assertEquals(400, post(GoogleAccounts.USERINFO, "/oauth2/v4/token", FORM, refresh).status());
            assertEquals(400, post(GoogleAccounts.STS, STS_EXCHANGE, FORM, refresh).status());
        }
        assertTrue(seen.isEmpty(), "neither the proof nor the real token leaves: " + seen);
        assertEquals(session, store.read(ACCOUNT));
    }

    @Test
    void aPinToAnAccountThatIsGoneIsRefusedNotTakenForAKeyAccount() throws Exception {
        bind(SECRET, SECRET, "removed");
        assertAll(signInsNotKept(), 403, false);
        assertAll(unreadable(), 400, false);
        assertAll(java.util.List.<String[]>of(new String[]{GoogleAccounts.TOKEN, "/token", FORM, form(exchangeForm("4/0Agone"))},
                new String[]{GoogleAccounts.TOKEN, "/token", FORM, form(refreshForm("1//my-own"))}), 403, false);
    }

    /** macOS: every instance has one address, so what runs beside the caller decides. */
    @Test
    void onMacOsASignInIsxDoesNotKeepIsRelayedOnlyWhileNoInstanceOnAGoogleAccountRuns() throws Exception {
        var keyed = listed("keyed", "10.166.11.3", OTHER_SECRET, OTHER_SECRET, "work");
        for (var pin : new String[]{ACCOUNT, "removed"}) {
            var worker = listed(INSTANCE, "10.166.11.2", SECRET, SECRET, pin);
            macOs(worker, keyed);
            assertAll(signInsNotKept(), 403, false);
            assertAll(unreadable(), 400, false);

            macOs(worker.replace("\"Running\"", "\"Stopped\""), keyed);
            assertAll(java.util.List.<String[]>of(signInsNotKept().getFirst(), signInsNotKept().getLast()), 200, true);
            assertAll(java.util.List.<String[]>of(unreadable().getFirst()), 200, true);
        }
    }

    @Test
    void onMacOsAnInstanceStartedSinceTheLastListingIsSeenBeforeASignInIsRelayed() throws Exception {
        var keyed = listed("keyed", "10.166.11.3", OTHER_SECRET, OTHER_SECRET, "work");
        for (var request : java.util.List.<String[]>of(signInsNotKept().getFirst(), unreadable().getFirst())) {
            macOs(keyed);
            listing = "[" + keyed + "," + listed(INSTANCE, "10.166.11.2", SECRET, SECRET, null) + "]";
            var reply = post(request[0], request[1], request[2], request[3]);
            assertTrue(reply.status() == 403 || reply.status() == 400, reply.status() + " " + reply.body());
            assertTrue(seen.isEmpty(), seen.toString());
        }
    }

    /** With no good listing the proxy cannot say that no Google-account instance sent it, on macOS or at an unknown address on Linux. */
    @Test
    void aSignInIsRefusedWhileTheInstancesCannotBeListed() throws Exception {
        var fail = new java.util.concurrent.atomic.AtomicBoolean(true);
        for (var macOs : new boolean[]{true, false}) {
            proxy.proofIdentifies = (remote, local) -> macOs;
            for (var listedBefore : new boolean[]{false, true}) {
                var registry = new InstanceRegistry(new IncusClient() {
                    @Override
                    public io.hyperfoil.tools.jjq.value.JqValue listJsonConfig() {
                        if (fail.get()) throw new dev.incusspawn.incus.IncusException("incus unreachable");
                        return JqValues.parse("[]");
                    }
                }, CLOCK::epochMillis);
                fail.set(!listedBefore);
                registry.refresh();
                fail.set(true);
                proxy.useInstanceRegistry(registry);
                assertAll(java.util.List.<String[]>of(signInsNotKept().getFirst(), unreadable().getFirst(),
                        new String[]{GoogleAccounts.TOKEN, "/token", FORM, form(exchangeForm("4/0Aunlisted"))}), 403, false);
            }
        }
    }

    @Test
    void aSignInFromAKnownInstanceIsRefusedWhileItsAccountsAreAFailedListings() throws Exception {
        var fail = new java.util.concurrent.atomic.AtomicBoolean();
        listing = "[" + listed(INSTANCE, "127.0.0.1", SECRET, SECRET, "work") + "]";
        var registry = new InstanceRegistry(new IncusClient() {
            @Override
            public io.hyperfoil.tools.jjq.value.JqValue listJsonConfig() {
                if (fail.get()) throw new dev.incusspawn.incus.IncusException("incus unreachable");
                return JqValues.parse(listing);
            }
        }, CLOCK::epochMillis);
        assertTrue(registry.refresh());
        proxy.useInstanceRegistry(registry);
        var signIns = java.util.List.<String[]>of(signInsNotKept().getFirst(),
                new String[]{GoogleAccounts.TOKEN, "/token", FORM, form(exchangeForm("4/0Amoved"))});
        assertAll(signIns, 200, true);

        // Moved to the Google account, which the proxy cannot see: it still has the key account
        listing = "[" + listed(INSTANCE, "127.0.0.1", SECRET, SECRET, ACCOUNT) + "]";
        fail.set(true);
        assertFalse(registry.refresh());
        assertAll(signIns, 403, false);
        assertAll(java.util.List.<String[]>of(unreadable().getFirst()), 403, false);
    }

    @Test
    void aCallerListedJustAfterItWasLastAskedForIsAskedForOnceMore() throws Exception {
        var registry = proxy.instanceRegistry();
        var wanted = registry.nextListing();
        var asked = new java.util.concurrent.atomic.AtomicInteger();
        var placed = new java.util.concurrent.CompletableFuture<String>();
        // Known only from the second question after the listing, as when another ends just after the first
        proxy.googleAuth.placeCaller(null, registry, r -> r.listedFrom(wanted) && asked.incrementAndGet() > 1 ? "google" : null,
                "unlisted", "nobody's", placed::complete);
        assertEquals("google", placed.get(10, java.util.concurrent.TimeUnit.SECONDS));
    }

    @Test
    void aPathIsUnderOauth2HoweverAServerCouldReadIt() {
        for (var under : new String[]{"/oauth2/v4/token", "/a/%2e%2e/oauth2/v4/token", "/%252fa/../..//oauth2/x", "/.//oauth2//../oauth2/x",
                "/./oauth2//../v4/token", "\\\\oauth2/v4/token", "/oauth2;a=b/v4/token", "http://www.googleapis.com//oauth2/v4/token#x"}) {
            assertTrue(GoogleAuthRoute.isUnderOauth2(under), under);
        }
        for (var other : new String[]{"/drive/v3/files", "/storage/v1/b/oauth2/o", "/x?/../oauth2/v4/token", "/oauth2x/token", "/a%zz%", "*",
                "http://www.googleapis.com", "/upload/a%20b%2Fc"}) {
            assertFalse(GoogleAuthRoute.isUnderOauth2(other), other);
        }
    }

    @Test
    void googlesRefusalOfASignInReachesTheGuestAndKeepsNoSession() throws Exception {
        tokenError = "invalid_grant";
        var reply = token(form(exchangeForm("4/0Abad")));

        assertEquals(400, reply.status());
        assertEquals("invalid_grant", json(reply).pathText("error", ""));
        assertNull(store.read(ACCOUNT));
        assertTrue(proxy.googleAuth.mintedDigests().isEmpty());
    }

    // --- Injection ---

    @Test
    void anAllowedRequestWithTheInstancesProofCarriesTheSessionsTokenAndNothingOfTheGuests() throws Exception {
        var session = store.create(ACCOUNT, real(3600));
        for (var target : new String[]{"POST /v1internal:streamGenerateContent?alt=sse", "POST /v1internal:loadCodeAssist",
                "GET /v1internal/cascadeNuxes?page_size=1000"}) {
            seen.clear();
            var parts = target.split(" ");
            var reply = backend(GoogleAccounts.BACKEND, parts[0], parts[1], GooglePlaceholders.accessToken(digest()));
            assertEquals(200, reply.status(), target + ": " + reply.body());
            var upstream = seenOn(GoogleAccounts.BACKEND);
            assertEquals(1, upstream.size(), seen.toString());
            assertTrue(upstream.getFirst().contains(" " + parts[1] + " | Bearer " + session.tokens().accessToken()), upstream.toString());
            assertFalse(upstream.getFirst().contains(ProofToken.MARKER));
        }
        assertEquals(200, backend(GoogleAccounts.BACKEND_PROD, "POST", "/v1internal:loadCodeAssist",
                GooglePlaceholders.accessToken(digest())).status(), "the production host too");
        assertEquals(200, backend(GoogleAccounts.USERINFO, "GET", "/oauth2/v2/userinfo",
                GooglePlaceholders.accessToken(digest())).status());
        assertTrue(seenOn(GoogleAccounts.USERINFO).getFirst().endsWith("| Bearer " + session.tokens().accessToken()));
    }

    @Test
    void aRequestOffTheCodeAssistApiOrOffUserinfoIsRefusedWithACredential() throws Exception {
        store.create(ACCOUNT, real(3600));
        for (var refused : new String[][]{
                {GoogleAccounts.BACKEND, "POST", "/v1/projects/mine/locations/us/datasets"},
                {GoogleAccounts.BACKEND, "POST", "/v1internal"},
                {GoogleAccounts.BACKEND, "POST", "/v1internalx:loadCodeAssist"},
                {GoogleAccounts.BACKEND, "POST", "/v1internal:load%41ssist"},
                {GoogleAccounts.BACKEND, "POST", "/v1internal/../v1/other"},
                {GoogleAccounts.USERINFO, "GET", "/drive/v3/files"},
                {GoogleAccounts.USERINFO, "POST", "/oauth2/v2/userinfo"}}) {
            seen.clear();
            var reply = backend(refused[0], refused[1], refused[2], GooglePlaceholders.accessToken(digest()));
            assertTrue(reply.status() == 403 || reply.status() == 400, String.join(" ", refused) + ": " + reply.status());
            assertTrue(seen.isEmpty(), "never relayed: " + seen);
        }
    }

    @Test
    void aRequestWithoutAClaimIsRelayedUntouched() throws Exception {
        store.create(ACCOUNT, real(3600));
        var reply = backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist", "ya29.my-own-token");
        assertEquals(200, reply.status());
        assertTrue(seenOn(GoogleAccounts.BACKEND).getFirst().endsWith("| Bearer ya29.my-own-token"));
        var other = backend(GoogleAccounts.BACKEND, "GET", "/v1/anything", null);
        assertEquals(200, other.status());
    }

    @Test
    void aWrongProofAnotherInstancesOrAnInstanceOnAKeyAccountGetsNothing() throws Exception {
        var session = store.create(ACCOUNT, real(3600));
        for (var bearer : new String[]{GooglePlaceholders.accessToken(otherDigest()), "ya29.isx_short",
                GooglePlaceholders.accessToken("ab".repeat(16))}) {
            seen.clear();
            var reply = backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist", bearer);
            assertEquals(401, reply.status(), bearer + ": " + reply.body());
            assertTrue(seen.isEmpty(), seen.toString());
        }
        // A copy, which lists the proofs with a secret that is no longer its own, still proves by the seed
        bind(SECRET, OTHER_SECRET);
        assertEquals(200, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist",
                GooglePlaceholders.accessToken(digest())).status(), "the proof is the seed's, not the secret's");
        // The instance pinned to the key account: its proof verifies, but its account is no Google one
        bind(SECRET, SECRET, "work");
        seen.clear();
        var keyed = backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist", GooglePlaceholders.accessToken(digest()));
        assertEquals(401, keyed.status(), keyed.body());
        assertTrue(seen.isEmpty());
        assertFalse(seen.toString().contains(session.tokens().accessToken()));
    }

    @Test
    void aProofOfAnAccountThatHasNotSignedInIsToldSo() throws Exception {
        var reply = backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist", GooglePlaceholders.accessToken(digest()));
        assertEquals(401, reply.status());
        assertTrue(reply.body().contains("no Google session yet"), reply.body());
        assertTrue(seen.isEmpty());
    }

    @Test
    void aMalformedClaimedRequestIsRefusedBeforeAnythingLeaves() throws Exception {
        store.create(ACCOUNT, real(3600));
        var twoAuth = send(GoogleAccounts.BACKEND, "POST /v1internal:loadCodeAssist HTTP/1.1\r\nHost: daily-cloudcode-pa.googleapis.com\r\n"
                + "Authorization: Bearer " + GooglePlaceholders.accessToken(digest()) + "\r\nAuthorization: Bearer other\r\n", "{}");
        assertEquals(400, twoAuth.status());
        var wrongHost = send(GoogleAccounts.BACKEND, "POST /v1internal:loadCodeAssist HTTP/1.1\r\nHost: cloudcode-pa.googleapis.com\r\n"
                + "Authorization: Bearer " + GooglePlaceholders.accessToken(digest()) + "\r\n", "{}");
        assertEquals(400, wrongHost.status());
        assertTrue(seen.isEmpty(), seen.toString());
    }

    // --- Refresh ---

    @Test
    void aRefreshOfATokenWithTimeLeftIsAnsweredFromTheSessionWithoutAskingGoogle() throws Exception {
        var session = store.create(ACCOUNT, real(3600));
        var reply = token(form(refreshForm(GooglePlaceholders.refreshToken(digest()))));

        assertEquals(200, reply.status(), reply.body());
        assertEquals(0, tokenRequests.get(), "Google was not asked");
        var answer = json(reply);
        assertEquals(GooglePlaceholders.accessToken(digest()), answer.pathText("access_token", ""));
        assertEquals(GooglePlaceholders.refreshToken(digest()), answer.pathText("refresh_token", ""));
        assertEquals("user@example.invalid", GooglePlaceholders.emailOf(answer.pathText("id_token", "")));
        assertTrue(answer.path("expires_in").asLong(0) > 3500);
        assertFalse(reply.body().contains(session.tokens().refreshToken()));
    }

    @Test
    void aRefreshOfAnExpiredTokenGoesToGoogleWithTheRealRefreshTokenAndIsCommitted() throws Exception {
        var session = store.create(ACCOUNT, real(-10));
        mintedEmail = "renamed@example.invalid";
        var reply = token(form(refreshForm(GooglePlaceholders.refreshToken(digest()))));

        assertEquals(200, reply.status(), reply.body());
        assertEquals(1, tokenRequests.get());
        var sent = tokenBodies.peek();
        assertTrue(sent.contains("refresh_token=" + URLEncoder.encode(session.tokens().refreshToken(), StandardCharsets.UTF_8)), sent);
        assertTrue(sent.contains("client_secret=" + CLIENT_SECRET) && sent.contains("client_id=" + GoogleAccounts.LEGACY_CLIENT_ID), sent);
        assertFalse(sent.contains(ProofToken.MARKER), "no placeholder goes to Google: " + sent);
        var after = store.read(ACCOUNT);
        assertEquals(session.generation() + 1, after.generation());
        assertNotEquals(session.tokens().accessToken(), after.tokens().accessToken());
        assertEquals("renamed@example.invalid", after.tokens().email(), "the id token's email is kept current");
        assertTrue(after.tokens().expiry() > System.currentTimeMillis() / 1000 + 3500);
        var answer = json(reply);
        assertEquals(GooglePlaceholders.accessToken(digest()), answer.pathText("access_token", ""));
        assertEquals("renamed@example.invalid", GooglePlaceholders.emailOf(answer.pathText("id_token", "")));
        assertFalse(reply.body().contains(after.tokens().accessToken()));
    }

    @Test
    void aRefreshAnswerWithoutARefreshTokenKeepsTheSessions() throws Exception {
        var session = store.create(ACCOUNT, real(-10));
        mintRefreshToken = false;
        assertEquals(200, token(form(refreshForm(GooglePlaceholders.refreshToken(digest())))).status());
        assertEquals(session.tokens().refreshToken(), store.read(ACCOUNT).tokens().refreshToken());
    }

    @Test
    void aRefreshGoogleRefusesEndsTheSessionsUseAndSaysToSignInAgain() throws Exception {
        store.create(ACCOUNT, real(-10));
        tokenError = "invalid_grant";
        var reply = token(form(refreshForm(GooglePlaceholders.refreshToken(digest()))));

        assertEquals(401, reply.status(), reply.body());
        assertEquals("invalid_grant", json(reply).pathText("error", ""));
        assertTrue(reply.body().contains("sign in again"), reply.body());
        assertNotNull(proxy.authError, "the default account's standing error is reported");
        assertTrue(proxy.authError.contains("gemini account 'home'"), proxy.authError);
        assertNull(store.read(ACCOUNT).refreshing(), "the abandoned attempt leaves no record");
    }

    /** A refresh carrying {@code secret} as agy's client secret, from the instance {@code digest} proves. */
    private static ChatGptRouteTest.Reply refreshWith(String secret, String digest) throws Exception {
        var form = refreshForm(GooglePlaceholders.refreshToken(digest));
        form.put("client_secret", secret);
        return token(form(form));
    }

    /** Two running instances on the account, told apart by their proofs since the test client has one address. */
    private static void twoInstances() {
        macOs(listed(INSTANCE, "10.0.0.2", SECRET, SECRET, null),
                listed("other", "10.0.0.3", OTHER_SECRET, OTHER_SECRET, null));
    }

    @Test
    void aRefreshRefusedForItsOwnClientSecretFailsAloneAndMakesOnlyItsInstanceWait() throws Exception {
        for (var secret : java.util.List.of("x", "")) {
            fresh();
            twoInstances();
            store.create(ACCOUNT, real(-10));

            var refused = refreshWith(secret, digest());
            assertEquals(secret.isEmpty() ? 400 : 401, refused.status(), refused.body());
            assertEquals(secret.isEmpty() ? "invalid_request" : "invalid_client", json(refused).pathText("error", ""));
            assertFalse(refused.body().contains("sign in again"), refused.body());
            assertNull(proxy.authError, "the account's session is not reported as ended");
            assertNull(store.read(ACCOUNT).refreshing());

            assertEquals(503, refreshWith(secret, digest()).status());
            assertEquals(1, tokenRequests.get(), "the refused instance waits before it reaches Google again");

            var renewed = refreshWith(CLIENT_SECRET, otherDigest());
            assertEquals(200, renewed.status(), renewed.body());
            assertEquals(2, tokenRequests.get());
        }
    }

    @Test
    void aRefreshThatJoinedOneRefusedForItsClientSecretIsSentItself() throws Exception {
        twoInstances();
        store.create(ACCOUNT, real(-10));
        holdClientRefusals = true;
        var joinedBefore = proxy.googleAuth.refreshes.joined();
        var bad = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                return refreshWith("x", digest());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        Eventually.await("the wrong secret reached Google", Duration.ofSeconds(5), () -> !heldClientRefusals.isEmpty());
        var good = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                return refreshWith(CLIENT_SECRET, otherDigest());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        Eventually.await("the other instance joined that refresh", Duration.ofSeconds(5),
                () -> proxy.googleAuth.refreshes.joined() > joinedBefore);
        heldClientRefusals.poll().run();

        assertEquals(401, bad.get(5, TimeUnit.SECONDS).status());
        var renewed = good.get(5, TimeUnit.SECONDS);
        assertEquals(200, renewed.status(), renewed.body());
        assertEquals(2, tokenRequests.get());
        assertNull(proxy.authError);
    }

    /** The session's own client renewed it after this refresh read it: the new token is served and no sign-in window opens. */
    @Test
    void aRefreshByTheOtherClientSeesARenewalThatLandedSinceItReadTheSession() throws Exception {
        macOs(listed(INSTANCE, "10.166.11.2", SECRET, SECRET, null));
        store.create(ACCOUNT, unifiedSession(-10));
        var stale = store.read(ACCOUNT);
        assertTrue(store.beginRefresh(stale));
        var renewed = unifiedSession(3000);
        assertEquals(SessionStore.Commit.COMMITTED, store.commit(stale, renewed));

        var refresh = refreshForm(GooglePlaceholders.refreshToken(digest()));
        var binding = new GoogleAuthRoute.Binding(ACCOUNT, digest(), INSTANCE, new InstanceRegistry.Caller(null, "run", 0));
        var outcome = proxy.googleAuth.refreshed(null, refresh, binding, stale)
                .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);

        assertEquals(200, outcome.status(), outcome.message());
        assertEquals(renewed.accessToken(), outcome.tokens().accessToken());
        assertEquals(403, token(form(exchangeForm("4/0Anobody-asked"))).status(), "no sign-in window opened");
    }

    @Test
    void aFailedUpstreamSendAbandonsTheRefreshingMarker() throws Exception {
        store.create(ACCOUNT, real(-10));
        dropTokenConnection = true;
        var reply = token(form(refreshForm(GooglePlaceholders.refreshToken(digest()))));

        assertEquals(502, reply.status(), reply.body());
        assertNull(store.read(ACCOUNT).refreshing(), "send failure must clear the refreshing marker");
    }

    @Test
    void aRefusedBackendTokenMakesTheNextRefreshGoUpstream() throws Exception {
        var session = store.create(ACCOUNT, real(3600));
        backendRefuses = true;
        assertEquals(401, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist",
                GooglePlaceholders.accessToken(digest())).status());
        assertTrue(proxy.googleAuth.refuses(ACCOUNT, session.sessionId()));
        backendRefuses = false;

        assertEquals(200, token(form(refreshForm(GooglePlaceholders.refreshToken(digest())))).status());
        assertEquals(1, tokenRequests.get(), "the token still had time left, but the backend refused it");
        assertFalse(proxy.googleAuth.refuses(ACCOUNT, session.sessionId()));
    }

    @Test
    void aLate401ForASupersededSessionLeavesTheNewSessionsThrottle() throws Exception {
        var old = store.create(ACCOUNT, real(3600));
        holdBackendAnswers = true;
        var call = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                return backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist",
                        GooglePlaceholders.accessToken(digest())).status();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        Eventually.await("the old session's call reached the backend", Duration.ofSeconds(5),
                () -> !heldBackendAnswers.isEmpty());

        // Signed in again while that call is in flight; the new session refreshes once, and its
        // answer leaves it inside the refresh window, so only the throttle keeps it off Google
        var current = store.create(ACCOUNT, real(-10));
        assertNotEquals(old.sessionId(), current.sessionId());
        mintedTtlSeconds = 60;
        assertEquals(200, token(form(refreshForm(GooglePlaceholders.refreshToken(digest())))).status());
        assertEquals(1, tokenRequests.get());

        heldBackendAnswers.poll().run();
        assertEquals(401, call.get(5, TimeUnit.SECONDS));
        Eventually.await("the old session's refusal was recorded", Duration.ofSeconds(5),
                () -> proxy.googleAuth.refuses(ACCOUNT, old.sessionId()));

        assertEquals(200, token(form(refreshForm(GooglePlaceholders.refreshToken(digest())))).status());
        assertEquals(1, tokenRequests.get(), "the old session's 401 left the new session's throttle in place");
    }

    @Test
    void aRefreshRequestThatIsNotAgysOrCarriesAnotherProofIsRefusedAndNeverRelayed() throws Exception {
        store.create(ACCOUNT, real(-10));
        var wrongProof = token(form(refreshForm(GooglePlaceholders.refreshToken(otherDigest()))));
        assertEquals(401, wrongProof.status());
        var form = refreshForm(GooglePlaceholders.refreshToken(digest()));
        form.put("client_id", "another-client");
        assertEquals(400, token(form(form)).status());
        var extra = refreshForm(GooglePlaceholders.refreshToken(digest()));
        extra.put("scope", "https://www.googleapis.com/auth/drive");
        assertEquals(400, token(form(extra)).status());
        assertEquals(0, tokenRequests.get(), tokenBodies.toString());
    }

    @Test
    void aRefreshWithARealTokenIsSomebodyElsesAndRelayedUntouched() throws Exception {
        var reply = token(form(refreshForm("1//somebody-elses")));
        assertEquals(200, reply.status());
        assertEquals(1, tokenRequests.get());
        assertTrue(tokenBodies.peek().contains("somebody-elses"));
    }

    @Test
    void aGuestsSignOutNeverEndsTheHostsSession() throws Exception {
        var session = store.create(ACCOUNT, real(3600));
        var reply = send(GoogleAccounts.TOKEN, "POST /revoke HTTP/1.1\r\nHost: oauth2.googleapis.com\r\n"
                + "Content-Type: application/x-www-form-urlencoded\r\n", "token=" + URLEncoder.encode(
                GooglePlaceholders.refreshToken(digest()), StandardCharsets.UTF_8));
        assertEquals(200, reply.status());
        assertTrue(seen.isEmpty(), "answered here: " + seen);
        assertEquals(session, store.read(ACCOUNT));
        var theirs = send(GoogleAccounts.TOKEN, "POST /revoke HTTP/1.1\r\nHost: oauth2.googleapis.com\r\n"
                + "Content-Type: application/x-www-form-urlencoded\r\n", "token=1%2F%2Ftheirs");
        assertEquals(200, theirs.status());
        assertEquals(1, seenOn(GoogleAccounts.TOKEN).size(), "somebody else's revocation is relayed");
    }

    @Test
    void theFormIsParsedAndEncodedRoundTrip() {
        var form = GoogleAuthRoute.parseForm(Buffer.buffer("a=1%2F%2Fx&b=y+z&c"));
        assertEquals(Map.of("a", "1//x", "b", "y z", "c", ""), form);
        assertEquals("a=1%2F%2Fx&b=y+z&c=", GoogleAuthRoute.encodeForm(form));
        assertTrue(GoogleAuthRoute.parseForm(Buffer.buffer("a=%zz")).isEmpty(), "a malformed body is nobody's request");
        assertTrue(GoogleAuthRoute.parseForm(Buffer.buffer("a=1&a=2")).isEmpty(),
                "a repeated key, which Google may read otherwise, is nobody's request");
    }

    @Test
    void aMintedDigestFailsClosedWhileTheInstanceListingFailed() throws Exception {
        var fail = new java.util.concurrent.atomic.AtomicBoolean();
        listing = "[" + listed(INSTANCE, "127.0.0.1", SECRET, SECRET, null) + "]";
        var registry = new InstanceRegistry(new IncusClient() {
            @Override
            public io.hyperfoil.tools.jjq.value.JqValue listJsonConfig() {
                if (fail.get()) throw new dev.incusspawn.incus.IncusException("incus unreachable");
                return JqValues.parse(listing);
            }
        }, CLOCK::epochMillis);
        assertTrue(registry.refresh());
        proxy.useInstanceRegistry(registry);

        var exchange = token(form(exchangeForm("4/0Aoutage")));
        assertEquals(200, exchange.status(), exchange.body());
        var minted = GooglePlaceholders.digestOf(json(exchange).pathText("access_token", ""));
        assertNotNull(minted);
        assertEquals(200, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist",
                GooglePlaceholders.accessToken(minted)).status());

        // While Incus cannot be listed, the minted digest must not authorize requests on stale registry state.
        fail.set(true);
        assertFalse(registry.refresh());
        assertEquals(401, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist",
                GooglePlaceholders.accessToken(minted)).status());

        // Once Incus recovers, the same minted digest works again.
        fail.set(false);
        assertTrue(registry.refresh());
        assertEquals(200, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist",
                GooglePlaceholders.accessToken(minted)).status());
    }

    @Test
    void aHungListingStillServesAKnownProofAndAMintedDigest() throws Exception {
        var now = new java.util.concurrent.atomic.AtomicLong(1_000_000);
        var hang = new java.util.concurrent.atomic.AtomicBoolean();
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        listing = "[" + listed(INSTANCE, "127.0.0.1", SECRET, SECRET, null) + "]";
        var registry = new InstanceRegistry(new IncusClient() {
            @Override
            public io.hyperfoil.tools.jjq.value.JqValue listJsonConfig() {
                if (hang.get()) {
                    started.countDown();
                    try {
                        release.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                return JqValues.parse(listing);
            }
        }, now::get);
        assertTrue(registry.refresh());
        proxy.useInstanceRegistry(registry);

        var exchange = token(form(exchangeForm("4/0Ahung")));
        assertEquals(200, exchange.status(), exchange.body());
        var minted = GooglePlaceholders.digestOf(json(exchange).pathText("access_token", ""));
        assertNotNull(minted);

        // A listing that hangs throws nothing: the snapshot keeps its proofs, as on every other route
        hang.set(true);
        var lister = new Thread(registry::refresh);
        lister.start();
        try {
            assertTrue(started.await(10, java.util.concurrent.TimeUnit.SECONDS));
            now.addAndGet(InstanceRegistry.LISTING_HUNG_AFTER_MS + 1);
            assertTrue(registry.listingUnavailable(), "the listing under way has hung");
            assertEquals(200, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist",
                    GooglePlaceholders.accessToken(digest())).status(), "a known proof");
            assertEquals(200, backend(GoogleAccounts.BACKEND, "POST", "/v1internal:loadCodeAssist",
                    GooglePlaceholders.accessToken(minted)).status(), "a minted digest");
        } finally {
            release.countDown();
            lister.join(10_000);
        }
    }

    @Test
    void everyWebSocketToTheSignInHostsIsRefused() throws Exception {
        // The sign-in hosts are served over HTTP alone: a socket would carry a proof past every
        // check, in a second header or in its query as well as in its first header
        var upgrade = "Upgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\n"
                + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n";
        var proof = GooglePlaceholders.accessToken(digest());
        var secondHeader = "GET /v1internal:streamGenerateContent HTTP/1.1\r\nHost: " + GoogleAccounts.BACKEND + "\r\n"
                + upgrade + "Authorization: Bearer unrelated\r\nAuthorization: Bearer " + proof + "\r\n";
        var inQuery = "GET /v1internal:streamGenerateContent?access_token=" + proof + " HTTP/1.1\r\nHost: "
                + GoogleAccounts.BACKEND + "\r\n" + upgrade;

        assertEquals(403, send(GoogleAccounts.BACKEND, secondHeader, "").status());
        assertEquals(403, send(GoogleAccounts.BACKEND, inQuery, "").status());
        assertEquals(java.util.List.of(), seenOn(GoogleAccounts.BACKEND), "nothing was dialled");
    }

    @Test
    void oversizedUpstreamTokenAnswerIsRejectedWith502() throws Exception {
        oversizedTokenAnswer = true;
        var reply = token(form(exchangeForm("4/0Abig")));
        assertEquals(502, reply.status(), reply.body());
        assertNull(store.read(ACCOUNT), "an oversized answer does not store a session");
    }

    @Test
    void stalledBufferedRelayIsCutByWatchdog() throws Exception {
        long savedBudget = proxy.upstream.clientSilenceBudgetMillis;
        proxy.upstream.clientSilenceBudgetMillis = 1_000;
        try {
            stallTokenAnswer = true;
            // Independent refresh token (not a placeholder) takes Upstream.relayBuffered
            var reply = token(form(Map.of("grant_type", "refresh_token", "refresh_token", "1//own-token")));
            assertEquals(502, reply.status(), "RelayWatchdog cuts a stalled buffered relay");
        } finally {
            proxy.upstream.clientSilenceBudgetMillis = savedBudget;
        }
    }
}
