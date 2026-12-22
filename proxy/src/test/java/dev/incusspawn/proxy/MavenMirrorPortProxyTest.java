package dev.incusspawn.proxy;

import dev.incusspawn.Environment;
import io.vertx.core.Vertx;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.HttpServerOptions;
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
 * A mirror on a port other than 443, under a host name of one label (#2681), as a stock
 * Reposilite on a home server is: the proxy connects to that port, names it in {@code Host}, and
 * keeps two mirrors on one host apart when one of them fails. The mirrors are reached through the
 * resolver, never an override, which would replace the port as well as the address.
 */
class MavenMirrorPortProxyTest {

    private static final String CENTRAL = "repo.maven.apache.org";
    private static final String REPO1 = "repo1.maven.org";
    private static final String PORTAL = "plugins.gradle.org";
    private static final String PORTAL_JAR = "/m2/" + "org/example/lib/1.0/lib-1.0.jar";
    private static final String MIRROR = "localhost";
    private static final String COORDINATES = "org/example/lib/1.0/lib-1.0.jar";
    private static final String JAR = "/maven2/" + COORDINATES;
    private static final String CONTENT = "central bytes";
    private static final String REDIRECTED = "/maven2/org/example/moved/1.0/moved-1.0.jar";

    @TempDir
    static Path tempHome;
    static String origHome;
    static Vertx vertx;
    static int centralPort;
    /** One mirror for each of Central's two names, on one host and two ports. */
    static int firstPort;
    static int secondPort;
    /** A port nothing listens on: the Plugin Portal's mirror, which refuses every connection. */
    static int refusedPort;
    static HttpClient client;
    static MitmProxy proxy;
    /** "Host METHOD path" of every request each mirror received. */
    static final List<String> atFirst = new CopyOnWriteArrayList<>();
    static final List<String> atSecond = new CopyOnWriteArrayList<>();
    static final List<String> atCentral = new CopyOnWriteArrayList<>();
    /** The SNI name each request to the first mirror came with. */
    static final List<String> firstSni = new CopyOnWriteArrayList<>();
    static volatile boolean firstFails;

    @BeforeAll
    static void start() throws Exception {
        origHome = System.getProperty("user.home");
        System.setProperty("user.home", tempHome.toString());
        vertx = Vertx.vertx();
        var ca = CertificateAuthority.loadOrCreate();
        HttpServer central = vertx.createHttpServer(new HttpServerOptions().setSsl(true)
                        .setKeyCertOptions(NpmCacheProxyTest.keyCert(ca, CENTRAL)))
                .requestHandler(req -> {
                    atCentral.add(req.method() + " " + req.path());
                    if (req.path().equals(REDIRECTED)) {
                        // A repository that sends its downloads to a server on another port
                        req.response().setStatusCode(302)
                                .putHeader("Location", "https://" + MIRROR + ":" + secondPort + "/elsewhere/" + COORDINATES).end();
                    } else {
                        serve(req, JAR);
                    }
                });
        centralPort = NpmCacheProxyTest.listen(central);
        firstPort = NpmCacheProxyTest.listen(mirror(ca, atFirst, true));
        secondPort = NpmCacheProxyTest.listen(mirror(ca, atSecond, false));
        try (var free = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress())) {
            refusedPort = free.getLocalPort();
        }

        Files.createDirectories(tempHome.resolve(".config/incus-spawn"));
        Files.writeString(tempHome.resolve(".config/incus-spawn/config.yaml"), """
                maven-mirrors:
                  - repository: https://%s/maven2/
                    mirror: https://%s:%d/central/
                  - repository: https://%s/maven2/
                    mirror: https://%s:%d/repo1/
                  - repository: https://%s/m2/
                    mirror: https://%s:%d/portal/
                """.formatted(CENTRAL, MIRROR, firstPort, REPO1, MIRROR, secondPort, PORTAL, MIRROR, refusedPort));

        proxy = new MitmProxy(vertx, "127.0.0.1", 0, 0, "127.0.0.1", ConfigFingerprint.load());
        proxy.upstream.upstreamTrustAll = true;
        ContainerTls.startInBackground(proxy);
        client = vertx.createHttpClient(new HttpClientOptions()
                .setSsl(true).setTrustAll(true).setVerifyHost(false).setKeepAlive(false));
    }

    private static HttpServer mirror(CertificateAuthority ca, List<String> seen, boolean first) throws Exception {
        // SNI on, so the server reads the name the client indicated
        return vertx.createHttpServer(new HttpServerOptions().setSsl(true).setSni(true)
                        .setKeyCertOptions(NpmCacheProxyTest.keyCert(ca, MIRROR)))
                .requestHandler(req -> {
                    seen.add(req.getHeader("Host") + " " + req.method() + " " + req.path());
                    if (first) firstSni.add(String.valueOf(req.connection().indicatedServerName()));
                    if (first && firstFails) {
                        req.response().setStatusCode(503).end();
                    } else {
                        serve(req, (first ? "/central/" : "/repo1/") + COORDINATES);
                    }
                });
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
        atFirst.clear();
        atSecond.clear();
        atCentral.clear();
        firstSni.clear();
        firstFails = false;
        proxy.upstream.clearBackoffs();
        proxy.artifactCache.mirrorBackoffs.clear();
        proxy.overrideUpstream(CENTRAL, "127.0.0.1", centralPort);
        proxy.overrideUpstream(REPO1, "127.0.0.1", centralPort);
        proxy.overrideUpstream(PORTAL, "127.0.0.1", centralPort);
        var dir = Environment.mavenCacheDir();
        if (Files.isDirectory(dir)) {
            try (var files = Files.walk(dir)) {
                for (var file : files.filter(Files::isRegularFile).toList()) Files.delete(file);
            }
        }
    }

    /**
     * The artifact from {@code repository}, once its copy is committed: the client is answered
     * before that, and a commit still under way when the next test's {@link #reset} clears the
     * cache would lose its temporary file under it.
     */
    private static int get(String repository) throws Exception {
        var status = get(repository, JAR);
        var copy = Environment.mavenCacheDir().resolve(repository).resolve(JAR.substring(1));
        var checksum = copy.resolveSibling(copy.getFileName() + ".sha1");
        dev.incusspawn.util.Eventually.await("the download to be cached", java.time.Duration.ofSeconds(5),
                () -> Files.isRegularFile(checksum) && Files.isRegularFile(copy));
        // The commit writes what goes beside the checksum after it, under this lock
        synchronized (VerifiedArtifactStore.lockFor(copy)) {
            return status;
        }
    }

    private static int get(String repository, String path) throws Exception {
        var options = new RequestOptions()
                .setMethod(HttpMethod.GET)
                .setServer(SocketAddress.inetSocketAddress(proxy.mitmPort(), "127.0.0.1"))
                .setHost(repository)
                .setPort(443)
                .setURI(path);
        return client.request(options)
                .compose(req -> req.send()
                        .compose(resp -> resp.body().map(b -> {
                            if (path.equals(JAR)) assertEquals(CONTENT, b.toString(StandardCharsets.UTF_8));
                            return resp.statusCode();
                        })))
                .toCompletionStage().toCompletableFuture().get(20, TimeUnit.SECONDS);
    }

    @Test
    void aRedirectToAnotherPortNamesThatPortInHost() throws Exception {
        get(CENTRAL, REDIRECTED);
        assertTrue(atSecond.contains(MIRROR + ":" + secondPort + " GET /elsewhere/" + COORDINATES), atSecond.toString());
    }

    @Test
    void aMirrorOnAnotherPortIsAskedThereAndNamedWithItsPort() throws Exception {
        assertEquals(200, get(CENTRAL));
        var host = MIRROR + ":" + firstPort;
        assertEquals(List.of(host + " GET /central/" + COORDINATES + ".sha1", host + " GET /central/" + COORDINATES), atFirst);
        assertEquals(List.of(), atCentral, "the mirror served the miss");
        // JSSE sends no SNI for a name of one label unless told to, and a frontend that routes by it would not find the mirror
        assertEquals(List.of(MIRROR, MIRROR), firstSni, "a host name of one label is sent as SNI");
    }

    @Test
    void twoMirrorsOnOneHostRestApart() throws Exception {
        firstFails = true;
        assertEquals(200, get(CENTRAL));
        assertEquals(List.of("GET " + JAR), atCentral, "the failing mirror leaves the miss to its repository");
        assertTrue(proxy.artifactCache.mirrorBackoffs.containsKey(MIRROR + ":" + firstPort),
                proxy.artifactCache.mirrorBackoffs.toString());

        // The other port of the same host did not fail, so it is still asked
        atCentral.clear();
        assertEquals(200, get(REPO1));
        assertEquals(2, atSecond.size(), atSecond.toString());
        assertEquals(List.of(), atCentral);
    }

    @Test
    void aRefusedMirrorOnAnotherPortLeavesItsHostsRepositoryOutOfTheBackoff() throws Exception {
        // As when maven-repositories: declares https://nas/maven/ and a mirror is at https://nas:8443/:
        // the host is one whose 443 the proxy caches and keeps a backoff for
        var backoffDomains = proxy.upstream.backoffDomains;
        var withMirrorsHost = new java.util.HashSet<>(backoffDomains);
        withMirrorsHost.add(MIRROR);
        proxy.upstream.backoffDomains = java.util.Set.copyOf(withMirrorsHost);
        try {
            get(PORTAL, PORTAL_JAR);
            assertTrue(proxy.artifactCache.mirrorBackoffs.containsKey(MIRROR + ":" + refusedPort),
                    "the refused mirror rests: " + proxy.artifactCache.mirrorBackoffs);
            assertFalse(proxy.artifactCache.inBackoff(MIRROR),
                    "a refused connection to another port says nothing about the repository on 443");
        } finally {
            proxy.upstream.backoffDomains = backoffDomains;
        }
    }
}
