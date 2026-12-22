package dev.incusspawn.proxy;

import dev.incusspawn.Environment;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.SocketAddress;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A mirror over plain http (#3188), as a Reposilite started with one command serves it at
 * {@code http://localhost:8080}: the proxy asks it without TLS, a redirect on that same server
 * stays plain http, and the repository is asked nothing while the mirror serves the miss.
 */
class MavenMirrorHttpProxyTest {

    private static final String CENTRAL = "repo.maven.apache.org";
    private static final String MIRROR = "localhost";
    private static final String COORDINATES = "org/example/lib/1.0/lib-1.0.jar";
    private static final String JAR = "/maven2/" + COORDINATES;
    private static final String MOVED = "/maven2/org/example/moved/1.0/moved-1.0.jar";
    private static final String CONTENT = "central bytes";

    @TempDir
    static Path tempHome;
    static String origHome;
    static Vertx vertx;
    static int centralPort;
    static int mirrorPort;
    static HttpClient client;
    static MitmProxy proxy;
    static final List<String> atMirror = new CopyOnWriteArrayList<>();
    static final List<String> atCentral = new CopyOnWriteArrayList<>();

    @BeforeAll
    static void start() throws Exception {
        origHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());
        vertx = Vertx.vertx();
        var ca = CertificateAuthority.loadOrCreate();
        var central = vertx.createHttpServer(new io.vertx.core.http.HttpServerOptions().setSsl(true)
                        .setKeyCertOptions(NpmCacheProxyTest.keyCert(ca, CENTRAL)))
                .requestHandler(req -> {
                    atCentral.add(req.method() + " " + req.path());
                    serve(req, req.path().startsWith(MOVED) ? MOVED : JAR);
                });
        centralPort = NpmCacheProxyTest.listen(central);
        // No TLS at all: a request over TLS would not even reach the handler
        var mirror = vertx.createHttpServer().requestHandler(req -> {
            // Over HTTP/1.1, which a home server is sure to speak: an h2c upgrade would leave no Host
            atMirror.add(req.version() + " " + req.getHeader("Host") + " " + req.method() + " " + req.path());
            if (req.path().equals("/central/" + "org/example/moved/1.0/moved-1.0.jar.sha1")) {
                // A relative redirect on the mirror's own server, as a repository manager's to its storage
                req.response().setStatusCode(302).putHeader("Location", "/stored/moved-1.0.jar.sha1").end();
            } else if (req.path().equals("/stored/moved-1.0.jar.sha1")) {
                req.response().end(sha1(CONTENT));
            } else if (req.path().startsWith("/central/org/example/moved/")) {
                serve(req, "/central/org/example/moved/1.0/moved-1.0.jar");
            } else {
                serve(req, "/central/" + COORDINATES);
            }
        });
        mirrorPort = NpmCacheProxyTest.listen(mirror);

        Files.createDirectories(tempHome.resolve(".config/incus-spawn"));
        Files.writeString(tempHome.resolve(".config/incus-spawn/config.yaml"), """
                maven-mirrors:
                  - repository: https://%s/maven2/
                    mirror: http://%s:%d/central/
                """.formatted(CENTRAL, MIRROR, mirrorPort));

        proxy = new MitmProxy(vertx, "127.0.0.1", 0, 0, "127.0.0.1", ConfigFingerprint.load());
        proxy.upstream.upstreamTrustAll = true;
        ContainerTls.startInBackground(proxy);
        client = vertx.createHttpClient(new HttpClientOptions()
                .setSsl(true).setTrustAll(true).setVerifyHost(false).setKeepAlive(false));
    }

    /** Serves CONTENT at {@code artifact}, and its {@code .sha1} beside it. */
    private static void serve(HttpServerRequest req, String artifact) {
        if (req.path().equals(artifact + ".sha1")) {
            req.response().end(sha1(CONTENT));
        } else if (req.path().equals(artifact)) {
            req.response().putHeader("X-Checksum-SHA1", sha1(CONTENT)).end(req.method() == HttpMethod.HEAD ? "" : CONTENT);
        } else {
            req.response().setStatusCode(404).end();
        }
    }

    private static String sha1(String content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(content.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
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
        atMirror.clear();
        atCentral.clear();
        proxy.upstream.clearBackoffs();
        proxy.artifactCache.mirrorBackoffs.clear();
        proxy.overrideUpstream(CENTRAL, "127.0.0.1", centralPort);
        var dir = Environment.mavenCacheDir();
        if (Files.isDirectory(dir)) {
            try (var files = Files.walk(dir)) {
                for (var file : files.filter(Files::isRegularFile).toList()) Files.delete(file);
            }
        }
    }

    /** {@code path} from Central through the proxy, once its copy is committed. */
    private static int get(String path) throws Exception {
        var options = new RequestOptions()
                .setMethod(HttpMethod.GET)
                .setServer(SocketAddress.inetSocketAddress(proxy.mitmPort(), "127.0.0.1"))
                .setHost(CENTRAL)
                .setPort(443)
                .setURI(path);
        var status = client.request(options)
                .compose(req -> req.send()
                        .compose(resp -> resp.body().map(b -> {
                            assertEquals(CONTENT, b.toString(StandardCharsets.UTF_8));
                            return resp.statusCode();
                        })))
                .toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
        var copy = Environment.mavenCacheDir().resolve(CENTRAL).resolve(path.substring(1));
        var checksum = copy.resolveSibling(copy.getFileName() + ".sha1");
        dev.incusspawn.util.Eventually.await("the download to be cached", java.time.Duration.ofSeconds(5),
                () -> Files.isRegularFile(checksum) && Files.isRegularFile(copy));
        synchronized (VerifiedArtifactStore.lockFor(copy)) {
            return status;
        }
    }

    @Test
    void aPlainHttpMirrorServesTheMiss() throws Exception {
        assertEquals(200, get(JAR));
        var host = "HTTP_1_1 " + MIRROR + ":" + mirrorPort;
        assertEquals(List.of(host + " GET /central/" + COORDINATES + ".sha1", host + " GET /central/" + COORDINATES), atMirror);
        assertEquals(List.of(), atCentral, "the mirror served the miss");
    }

    @Test
    void aRedirectOnThePlainHttpMirrorsOwnServerStaysPlainHttp() throws Exception {
        assertEquals(200, get(MOVED));
        var host = "HTTP_1_1 " + MIRROR + ":" + mirrorPort;
        assertEquals(List.of(host + " GET /central/org/example/moved/1.0/moved-1.0.jar.sha1",
                host + " GET /stored/moved-1.0.jar.sha1",
                host + " GET /central/org/example/moved/1.0/moved-1.0.jar"), atMirror);
        assertEquals(List.of(), atCentral, "the mirror served the miss");
    }
}
