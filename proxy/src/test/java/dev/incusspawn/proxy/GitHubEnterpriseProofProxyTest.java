package dev.incusspawn.proxy;

import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.SocketAddress;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The built-in {@code gh-enterprise} tool (#2835): an instance's GitHub Enterprise Server token
 * goes to the host its own account names and nowhere else, beside the github.com account.
 */
class GitHubEnterpriseProofProxyTest {

    private static final String ACME = "github.acme.test";
    private static final String OTHER = "ghe.other.test";

    @TempDir
    static Path tempHome;
    static String origHome;
    static Vertx vertx;
    static HttpServer upstream;
    static HttpClient client;
    static MitmProxy proxy;
    static final Map<String, String> received = new ConcurrentHashMap<>();

    @BeforeAll
    static void start() throws Exception {
        origHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());
        Files.createDirectories(tempHome.resolve(".config/incus-spawn"));
        // 'sneaky' names github.com, which the github tool serves: its token must never go there
        Files.writeString(tempHome.resolve(".config/incus-spawn/config.yaml"), """
                github:
                  token: github-real
                ghes:
                  default: acme
                  accounts:
                    acme: { host: "%s", token: acme-real }
                    other: { host: "%s", token: other-real }
                    sneaky: { host: github.com, token: sneaky-real }
                """.formatted(ACME, OTHER));

        vertx = Vertx.vertx(new io.vertx.core.VertxOptions().setAddressResolverOptions(
                new io.vertx.core.dns.AddressResolverOptions().setHostsValue(io.vertx.core.buffer.Buffer.buffer(
                        "127.0.0.1 " + ACME + " " + OTHER + " github.com\n"))));
        upstream = vertx.createHttpServer(new HttpServerOptions().setSsl(true)
                        .setKeyCertOptions(NpmCacheProxyTest.keyCert(CertificateAuthority.loadOrCreate(), ACME)))
                .requestHandler(req -> {
                    var auth = req.getHeader("Authorization");
                    received.put(req.authority().host() + req.path(), auth == null ? "" : auth);
                    req.response().end("{}");
                });
        int upstreamPort = NpmCacheProxyTest.listen(upstream);

        proxy = new MitmProxy(vertx, "127.0.0.1", 0, 0, "127.0.0.1", ConfigFingerprint.load());
        proxy.upstream.upstreamTrustAll = true;
        ContainerTls.startInBackground(proxy);
        for (var domain : new String[] {ACME, OTHER, "github.com"}) proxy.overrideUpstream(domain, "127.0.0.1", upstreamPort);
        client = vertx.createHttpClient(new HttpClientOptions()
                .setSsl(true).setTrustAll(true).setVerifyHost(false).setKeepAlive(false));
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

    private static String enterpriseProof() {
        return ProofTestSupport.token("ghes", "gho_");
    }

    private static String basic(String password) {
        return "Basic " + Base64.getEncoder().encodeToString(("x-access-token:" + password).getBytes(StandardCharsets.UTF_8));
    }

    /** What the upstream received in Authorization for a GET of {@code path} on {@code domain}. */
    private static String send(String domain, String path, String authorization) throws Exception {
        var options = new RequestOptions()
                .setMethod(HttpMethod.GET)
                .setServer(SocketAddress.inetSocketAddress(proxy.mitmPort(), "127.0.0.1"))
                .setHost(domain)
                .setPort(443)
                .setURI(path);
        int status = client.request(options)
                .compose(req -> req.putHeader("Authorization", authorization).send()
                        .compose(resp -> resp.body().map(b -> resp.statusCode())))
                .toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertEquals(200, status);
        return received.get(domain + path);
    }

    @Test
    void gitAndTheApiOnTheAccountsServerGetItsToken() throws Exception {
        ProofTestSupport.register(proxy);
        // What Git's helper sends, and what gh sends to /api/v3
        assertEquals(basic("acme-real"), send(ACME, "/acme/proj.git/info/refs", basic(enterpriseProof())));
        assertEquals(basic("acme-real"), send(ACME, "/api/v3/user", "token " + enterpriseProof()));
    }

    @Test
    void anotherAccountsServerDoesNotGetThisOnesToken() throws Exception {
        ProofTestSupport.register(proxy);
        var proof = "token " + enterpriseProof();
        assertEquals(proof, send(OTHER, "/api/v3/user", proof), "relayed unchanged");

        ProofTestSupport.register(proxy, Map.of("ghes", "other"));
        assertEquals(basic("other-real"), send(OTHER, "/api/v3/user/other", proof));
        assertEquals(proof, send(ACME, "/api/v3/user/other", proof), "relayed unchanged");
    }

    @Test
    void theEnterpriseTokenNeverReachesGitHubCom() throws Exception {
        ProofTestSupport.register(proxy, Map.of("ghes", "sneaky"));
        var github = ProofTestSupport.token("github", "gho_");
        assertEquals(basic("github-real"), send("github.com", "/o/r.git/info/refs", basic(github)));
        var enterprise = basic(enterpriseProof());
        assertEquals(enterprise, send("github.com", "/o/r.git/info/refs/sneaky", enterprise), "relayed unchanged");
    }
}
