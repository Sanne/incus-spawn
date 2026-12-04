package dev.incusspawn.proxy;

import dev.incusspawn.util.Eventually;
import io.vertx.core.Vertx;
import io.vertx.core.VertxOptions;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.dns.AddressResolverOptions;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A TLS connection opened with an intercepted SNI must never be able to pivot the proxy onto an
 * arbitrary off-domain Host over HTTP or WebSocket (which would bypass {@code --proxy-only}).
 */
class ProxyHostValidationTest {

    private static final String INTERCEPTED = "api.anthropic.com";
    private static final String SUBDOMAIN = "sub.api.anthropic.com";
    private static final String OFF_DOMAIN = "attacker.example";

    @TempDir
    static Path tempHome;
    static String origHome;
    static Vertx vertx;
    static HttpServer upstream;
    static int upstreamPort;
    static MitmProxy proxy;
    /** Replaced per test, so a late upstream hit from one test is never counted by another. */
    static volatile AtomicInteger upstreamHits = new AtomicInteger();

    @BeforeAll
    static void start() throws Exception {
        origHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());
        Files.createDirectories(tempHome.resolve(".config/incus-spawn"));
        var ca = CertificateAuthority.loadOrCreate();

        vertx = Vertx.vertx(new VertxOptions().setAddressResolverOptions(new AddressResolverOptions()
                .setHostsValue(Buffer.buffer("127.0.0.1 " + INTERCEPTED + " " + SUBDOMAIN + " " + OFF_DOMAIN + "\n"))));
        upstream = vertx.createHttpServer(new HttpServerOptions().setSsl(true)
                        .setKeyCertOptions(NpmCacheProxyTest.keyCert(ca, INTERCEPTED)))
                .requestHandler(req -> {
                    upstreamHits.incrementAndGet();
                    req.response().end("upstream-ok");
                })
                .webSocketHandler(ws -> {
                    upstreamHits.incrementAndGet();
                    ws.close();
                });
        upstreamPort = NpmCacheProxyTest.listen(upstream);

        proxy = new MitmProxy(vertx, "127.0.0.1", 0, 0, "127.0.0.1",
                new ProxyCredentials("", "", false, "", "", List.of()));
        proxy.upstream.upstreamTrustAll = true;
        proxy.upstreamWsPort = upstreamPort;
        ContainerTls.startInBackground(proxy);
        for (var host : List.of(INTERCEPTED, SUBDOMAIN, OFF_DOMAIN)) {
            proxy.overrideUpstream(host, "127.0.0.1", upstreamPort);
        }
    }

    @BeforeEach
    void freshCounter() {
        upstreamHits = new AtomicInteger();
    }

    @AfterAll
    static void stop() throws Exception {
        try {
            if (proxy != null) proxy.stop();
            if (vertx != null) vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        } finally {
            System.setProperty("user.home", origHome);
        }
    }

    @Test
    void offDomainHttpHostIsRefusedWith421AndNeverRelayed() throws Exception {
        var status = rawRequest(INTERCEPTED,
                "GET /secret HTTP/1.1\r\nHost: " + OFF_DOMAIN + "\r\nConnection: close\r\n\r\n");
        assertTrue(status.startsWith("HTTP/1.1 421 "), status);
        assertEquals(0, upstreamHits.get(), "off-domain Host must never reach upstream");
    }

    @Test
    void offDomainWebSocketHostIsRefusedWith421AndNeverRelayed() throws Exception {
        var status = rawRequest(INTERCEPTED, webSocketUpgrade(OFF_DOMAIN));
        assertTrue(status.startsWith("HTTP/1.1 421 "), status);
        assertEquals(0, upstreamHits.get(), "off-domain WebSocket Host must never reach upstream");
    }

    @Test
    void subdomainOfInterceptedDomainStillRelays() throws Exception {
        var status = rawRequest(SUBDOMAIN,
                "GET /ok HTTP/1.1\r\nHost: " + SUBDOMAIN + "\r\nConnection: close\r\n\r\n");
        assertTrue(status.startsWith("HTTP/1.1 200 "), status);
        assertEquals(1, upstreamHits.get());
    }

    @Test
    void subdomainWebSocketStillRelays() throws Exception {
        var status = rawRequest(SUBDOMAIN, webSocketUpgrade(SUBDOMAIN));
        assertTrue(status.startsWith("HTTP/1.1 101 "), status);
        // The proxy dials upstream after answering 101; wait for it, so it is this test's hit.
        Eventually.await("the subdomain WebSocket reaches upstream", () -> upstreamHits.get() == 1);
    }

    private static String webSocketUpgrade(String host) {
        var key = Base64.getEncoder().encodeToString("0123456789abcdef".getBytes(StandardCharsets.US_ASCII));
        return "GET /ws HTTP/1.1\r\nHost: " + host + "\r\nUpgrade: websocket\r\n"
                + "Connection: Upgrade\r\nSec-WebSocket-Key: " + key
                + "\r\nSec-WebSocket-Version: 13\r\n\r\n";
    }

    private static String rawRequest(String sni, String request) throws Exception {
        var ssl = SSLContext.getInstance("TLS");
        ssl.init(null, new TrustManager[]{new X509TrustManager() {
            public void checkClientTrusted(X509Certificate[] c, String a) {}
            public void checkServerTrusted(X509Certificate[] c, String a) {}
            public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
        }}, null);
        try (var socket = (SSLSocket) ssl.getSocketFactory().createSocket("127.0.0.1", proxy.mitmPort())) {
            socket.setSoTimeout(10_000);
            var params = socket.getSSLParameters();
            params.setServerNames(List.of(new SNIHostName(sni)));
            socket.setSSLParameters(params);
            socket.startHandshake();
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            var reader = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            var statusLine = reader.readLine();
            return statusLine == null ? "" : statusLine;
        }
    }
}
