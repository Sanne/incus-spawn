package dev.incusspawn.proxy;

import dev.incusspawn.tool.ToolDef;
import dev.incusspawn.tool.ToolDefLoader;

import io.vertx.core.Vertx;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static dev.incusspawn.proxy.ContainerTls.assertServerRefuses;
import static dev.incusspawn.proxy.ContainerTls.startInBackground;
import static org.junit.jupiter.api.Assertions.*;

/**
 * dnsmasq sends every name under an intercepted domain to the proxy, at any depth, so the
 * proxy must present a certificate that verifies for each of them (#783).
 */
class InterceptedCertOptionsTest {

    @TempDir
    static Path tempHome;

    static String origHome;
    static Vertx vertx;
    static MitmProxy proxy;
    static int mitmPort;
    static X509Certificate caCert;

    @BeforeAll
    static void startProxy() throws Exception {
        origHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());
        Files.createDirectories(tempHome.resolve(".config/incus-spawn"));
        caCert = CertificateAuthority.loadOrCreate().caCert();

        var auth = new ToolDef.AuthDef();
        auth.setType("bearer");
        auth.setToken("${token}");
        var credentials = new ProxyCredentials("", "", false, "", "", List.of(
                new ResolvedToolProxy("gh", "*.githubusercontent.com", auth, Map.of("token", "t"))));
        vertx = Vertx.vertx();
        proxy = new MitmProxy(vertx, "127.0.0.1", 0, 0, "127.0.0.1", credentials);
        startInBackground(proxy);
        mitmPort = proxy.mitmPort();
    }

    @AfterAll
    static void stopProxy() throws Exception {
        try {
            if (proxy != null) proxy.stop();
            if (vertx != null) vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        } finally {
            System.setProperty("user.home", origHome);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "githubusercontent.com",
            "raw.githubusercontent.com",
            "results-receiver.actions.githubusercontent.com", // the name from #783
            "a.b.c.githubusercontent.com",
            "cdn01.quay.io",
            "x.y.repo1.maven.org",
    })
    void handshakeVerifiesForEveryDepthUnderAnInterceptedDomain(String host) throws Exception {
        var peer = ContainerTls.handshake(mitmPort, host, caCert).leaf();
        assertEquals("CN=incus-spawn MITM CA", peer.getIssuerX500Principal().getName());
    }

    @Test
    void nameOutsideEveryInterceptedDomainFailsTheHandshakeInsteadOfGettingAnUnrelatedCert() {
        // Before #783 this got whichever keystore entry came first -- a cert for some other
        // intercepted domain, which is how GitHub hosts ended up offered *.api.openai.com.
        assertServerRefuses(mitmPort, "not-intercepted.example", caCert, "not-intercepted.example");
        assertServerRefuses(mitmPort, "evilgithubusercontent.com", caCert, "evilgithubusercontent.com");
    }

    @Test
    void clientWithoutSniIsRefusedRatherThanGivenAnArbitraryCert() {
        assertServerRefuses(mitmPort, null, caCert, "a client sending no SNI");
    }

    /**
     * The rule behind the handshake test, for every domain the proxy intercepts out of the
     * box -- built-ins and every bundled tool's proxy entries -- so a newly added domain is
     * covered without anyone remembering to list it here.
     */
    @Test
    void everyInterceptedDomainYieldsAMatchingCertAtAnyDepth() {
        var domains = shippedInterceptedDomains();
        assertTrue(domains.contains("githubusercontent.com"), "gh's domains should be in the set: " + domains);
        for (var d : domains) {
            for (var host : List.of(d, "x." + d, "x.y." + d, "x.y.z." + d)) {
                var certName = InterceptedCertOptions.certNameFor(host, domains);
                assertNotNull(certName, "no cert for " + host);
                assertTrue(matches(certName, host), certName + " does not verify for " + host);
            }
        }
    }

    @Test
    void certNameNormalizesAndRejects() {
        var domains = Set.of("github.com", "githubusercontent.com");
        assertEquals("github.com", InterceptedCertOptions.certNameFor("GitHub.com.", domains));
        assertEquals("*.github.com", InterceptedCertOptions.certNameFor("api.github.com", domains));
        assertEquals("*.actions.githubusercontent.com", InterceptedCertOptions.certNameFor(
                "results-receiver.actions.githubusercontent.com", domains));
        assertNull(InterceptedCertOptions.certNameFor("notgithub.com", domains));
        assertNull(InterceptedCertOptions.certNameFor("example.org", domains));
        assertNull(InterceptedCertOptions.certNameFor("../x.github.com", domains));
        assertNull(InterceptedCertOptions.certNameFor("a..github.com", domains));
        assertNull(InterceptedCertOptions.certNameFor("a/b.github.com", domains));
        assertNull(InterceptedCertOptions.certNameFor(null, domains));
    }

    @Test
    void refusedOnDemandCertsDoNotExhaustServedNamesQuota() throws Exception {
        var ca = CertificateAuthority.loadOrCreate();
        var store = new CertStore(ca);
        var opts = new InterceptedCertOptions(ca, store, Set.of("githubusercontent.com"), 0, 2);
        var mapper = opts.keyManagerFactoryMapper(null);
        // Refused deep subdomains must not consume the served-names quota
        for (int i = 0; i < 5; i++) {
            assertNull(mapper.apply("host.d" + i + ".githubusercontent.com"));
        }
        assertNotNull(mapper.apply("a.githubusercontent.com"), "pre-minted wildcard still has served-name quota");
        assertNotNull(mapper.apply("b.githubusercontent.com"));
        assertNull(mapper.apply("c.githubusercontent.com"), "served-name cap still holds once 2 real names were served");
    }

    @Test
    void mintFailureReturnsNullInsteadOfThrowingFromSniMapper() throws Exception {
        var ca = CertificateAuthority.loadOrCreate();
        var attempts = new java.util.concurrent.atomic.AtomicInteger();
        var failingStore = new CertStore(ca) {
            @Override
            public CertificateAuthority.CertEntry get(String domain) {
                if (domain.endsWith(".sub.githubusercontent.com") || domain.endsWith(".other.githubusercontent.com")) {
                    attempts.incrementAndGet();
                    throw new RuntimeException("simulated keystore failure");
                }
                return super.get(domain);
            }
        };
        int cap = failingStore.storedNames().size() + 1;
        var opts = new InterceptedCertOptions(ca, failingStore, Set.of("githubusercontent.com"), cap, 16);
        var mapper = opts.keyManagerFactoryMapper(null);
        assertNull(mapper.apply("a.sub.githubusercontent.com"), "mapper returns null on failure instead of throwing");
        // Failed mint also released its on-demand slot so a second distinct name still attempts minting
        assertNull(mapper.apply("b.other.githubusercontent.com"));
        assertEquals(2, attempts.get(), "both attempts reached mint() because the failed first mint released its slot");
    }

    /**
     * The three wildcards have one {@code hashCode}, so they share a bin of any map whatever its size,
     * and the one looked up is not the bin's first, which {@code computeIfAbsent} finds without a lock.
     */
    @Test
    void aMintedNameIsServedWhileAnothersMintIsBlocked() throws Exception {
        var ca = CertificateAuthority.loadOrCreate();
        var minting = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var store = new CertStore(ca) {
            @Override
            public CertificateAuthority.CertEntry get(String domain) {
                if (domain.equals("*.apc2.githubusercontent.com")) {
                    minting.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        throw new IllegalStateException(e);
                    }
                }
                return super.get(domain);
            }
        };
        assertEquals("*.apap.githubusercontent.com".hashCode(), "*.c2ap.githubusercontent.com".hashCode());
        assertEquals("*.apap.githubusercontent.com".hashCode(), "*.apc2.githubusercontent.com".hashCode());
        var opts = new InterceptedCertOptions(ca, store, Set.of("githubusercontent.com"),
                InterceptedCertOptions.MAX_ON_DEMAND_CERTS, InterceptedCertOptions.MAX_SERVED_NAMES);
        var mapper = opts.keyManagerFactoryMapper(null);
        assertNotNull(mapper.apply("x.apap.githubusercontent.com"));
        var minted = mapper.apply("x.c2ap.githubusercontent.com");
        assertNotNull(minted);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var blocked = threads.submit(() -> mapper.apply("x.apc2.githubusercontent.com"));
                assertTrue(minting.await(10, TimeUnit.SECONDS), "the third name's mint started");
                assertSame(minted, threads.submit(() -> mapper.apply("x.c2ap.githubusercontent.com"))
                        .get(10, TimeUnit.SECONDS));
                assertFalse(blocked.isDone(), "the third name is still being minted");
            } finally {
                release.countDown();
            }
        }
    }

    private static Set<String> shippedInterceptedDomains() {
        var toolDomains = new HashSet<String>();
        for (var setup : new ToolDefLoader().allToolSetups().values()) {
            var proxyDef = setup.proxy();
            if (proxyDef == null || proxyDef.getAuth() == null) continue;
            for (var auth : proxyDef.getAuth()) {
                // A ${key} domain is a name config.yaml gives, which no shipped definition knows
                auth.getDomains().stream().filter(d -> !ToolProxyResolver.isConfiguredDomain(d)).forEach(toolDomains::add);
            }
        }
        return ProxyConfig.interceptedDomains(toolDomains);
    }

    /** RFC 6125 matching: a leading {@code *} stands for exactly one label. */
    private static boolean matches(String certName, String host) {
        if (!certName.startsWith("*.")) return certName.equals(host);
        var dot = host.indexOf('.');
        return dot > 0 && host.substring(dot + 1).equals(certName.substring(2));
    }
}
