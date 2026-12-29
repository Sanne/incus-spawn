package dev.incusspawn.proxy;

import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.Metadata;
import io.vertx.core.Context;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.PoolOptions;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.SocketAddress;
import dev.incusspawn.util.Eventually;
import dev.incusspawn.util.ShellGate;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code https://mcp.isx.internal/mcp} (#915): who the proxy lets reach {@code isx mcp}, and how
 * it bridges MCP's Streamable HTTP to the session's stdio. The session's process is a bash
 * stand-in that answers every request with its method and the instance it serves, so these
 * tests see exactly what reached it.
 */
class McpBridgeTest {

    private static final String SECRET = "a".repeat(64);
    private static final String CALLER = "coord";

    @TempDir
    static Path home;
    static String origHome;
    static Vertx vertx;
    static Vertx clientVertx;
    static HttpClient client;
    /**
     * Every client call starts on this one context, never on the test thread: a response whose
     * body arrives before a handler registered from another thread loses it, which is how a
     * refusal once read as an empty body (#880 is the same pattern in ArtifactCacheProxyTest).
     */
    static Context clientContext;
    static MitmProxy proxy;
    static int port;
    static Path pids;
    static volatile String listing;
    static InstanceRegistry registry;
    /** When set, the next session's start waits for {@code release} after counting down {@code entered}. */
    static volatile StartGate startGate;

    record StartGate(java.util.concurrent.CountDownLatch entered, java.util.concurrent.CountDownLatch release) {}

    /**
     * Answers each request with {@code {"method":..., "instance":...}}; "notify" also notifies.
     * "stall" writes the pid of its {@code sleep} to {@code <pids>.stall} before it stalls, and "ignore" is never answered, its id
     * appended to {@code <pids>.ignored} once read. A cancellation's request id is appended to
     * {@code <pids>.cancelled}. "hold" is not answered until the next "late" is read, which answers
     * the held one first; its id is appended to {@code <pids>.ignored} too.
     * "ask" sends the client the request {@code "s1"}, as sampling or
     * elicitation would, and every answer it reads to that request is appended to {@code <pids>.answers}.
     * "echo" is answered with the request itself, as the process read it.
     * "lines" writes how many lines it has read to {@code <pids>.lines}.
     * "linger" makes it release slowly, as a real isx mcp does while it makes its Incus requests:
     * a SIGTERM then waits for the {@link ShellGate} at {@code <pids>.release}, and its pid is appended to {@code <pids>.released}.
     */
    private static final String STAND_IN = """
            echo $$ >> "$2"
            id_re='.*"id":([0-9]+)'
            method_re='.*"method":"([^"]*)"'
            request_id_re='.*"requestId":([0-9]+)'
            held=
            lines=0
            while IFS= read -r line; do
              id=; method=; lines=$((lines + 1))
              if [[ $line =~ $id_re ]]; then id=${BASH_REMATCH[1]}; fi
              if [[ $line =~ $method_re ]]; then method=${BASH_REMATCH[1]}; fi
              if [ "$method" = notify ]; then
                printf '{"jsonrpc":"2.0","method":"notifications/isx/task_changed","params":{"task_id":"t1"}}\\n'
              fi
              if [ "$method" = echo ]; then printf '{"jsonrpc":"2.0","id":%s,"result":%s}\\n' "$id" "$line"; continue; fi
              if [ "$method" = lines ]; then echo "$lines" > "$2.lines"; fi
              if [ "$method" = linger ]; then trap 'read -r _ < "$2.release"; echo $$ >> "$2.released"; exit 0' TERM; fi
              if [ -z "$method" ] && [[ $line == *'"id":"s1"'* ]]; then echo "$line" >> "$2.answers"; continue; fi
              if [ "$method" = ask ]; then
                printf '{"jsonrpc":"2.0","id":"s1","method":"elicitation/create","params":{}}\\n'
              fi
              if [ "$method" = stall ]; then sleep 20 & echo $! > "$2.stall"; wait $!; fi
              if [ "$method" = ignore ]; then echo "$id" >> "$2.ignored"; continue; fi
              if [ "$method" = hold ]; then held=$id; echo "$id" >> "$2.ignored"; continue; fi
              if [ "$method" = late ] && [ -n "$held" ]; then
                printf '{"jsonrpc":"2.0","id":%s,"result":{"method":"hold","instance":"%s"}}\n' "$held" "$1"
                held=
              fi
              if [ "$method" = notifications/cancelled ] && [[ $line =~ $request_id_re ]]; then
                echo "${BASH_REMATCH[1]}" >> "$2.cancelled"
              fi
              if [ -n "$id" ]; then
                printf '{"jsonrpc":"2.0","id":%s,"result":{"method":"%s","instance":"%s"}}\\n' "$id" "$method" "$1"
              fi
            done
            """;

    /**
     * The proxy's clock, and its registry's: a refused caller waits for the next listing, up to a
     * second, which every test here passes at once rather than waiting out (#3425).
     */
    static final AdvancingClock CLOCK = new AdvancingClock();

    @BeforeAll
    static void startProxy() throws Exception {
        origHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        Files.createDirectories(home.resolve(".config/incus-spawn"));
        CertificateAuthority.loadOrCreate();
        var script = Files.writeString(home.resolve("isx-mcp-stand-in.sh"), STAND_IN);
        pids = home.resolve("pids");

        vertx = Vertx.vertx();
        proxy = new MitmProxy(vertx, "127.0.0.1", 0, 0, "127.0.0.1",
                new ProxyCredentials("", "", false, "", "", List.of()));
        proxy.upstream.clock = CLOCK;
        registry = new InstanceRegistry(new IncusClient() {
            @Override
            public io.hyperfoil.tools.jjq.value.JqValue listJsonConfig() {
                return io.hyperfoil.tools.jjq.value.JqValues.parse(listing);
            }
        }, CLOCK::epochMillis);
        proxy.useInstanceRegistry(registry);
        proxy.useMcpCommand(instance -> {
            var gate = startGate;
            if (gate != null) {
                gate.entered().countDown();
                try {
                    gate.release().await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            return List.of("bash", script.toString(), instance, pids.toString());
        });
        // The workshop server's stand-in is the same script, telling its sessions apart by name and pid file
        proxy.useWorkshopCommand(instance -> List.of("bash", script.toString(), WORKSHOP_SERVER + instance, workshopPids().toString()));
        ContainerTls.startInBackground(proxy);
        port = proxy.mitmPort();
        clientVertx = Vertx.vertx();
        clientContext = clientVertx.getOrCreateContext();
        client = clientVertx.createHttpClient(new HttpClientOptions().setSsl(true).setTrustAll(true)
                .setVerifyHost(false).setForceSni(true));
    }

    @AfterAll
    static void stopProxy() throws Exception {
        try {
            if (proxy != null) proxy.stop();
            if (clientVertx != null) clientVertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            if (vertx != null) vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        } finally {
            System.setProperty("user.home", origHome);
        }
    }

    @BeforeEach
    void callerIsStamped() throws Exception {
        CLOCK.forget();
        CLOCK.passListingWaitsUpTo(java.time.Duration.ofMillis(InstanceRegistry.MISS_REFRESH_INTERVAL_MS + 1));
        instance(true);
        Files.deleteIfExists(pids);
        Files.deleteIfExists(workshopPids());
        Files.deleteIfExists(stalled());
        Files.deleteIfExists(ignored());
        Files.deleteIfExists(cancelledFile());
        Files.deleteIfExists(answersFile());
        Files.deleteIfExists(released());
    }

    /** What the workshop server's stand-in answers as its instance, before the name. */
    private static final String WORKSHOP_SERVER = "workshop:";

    private static Path workshopPids() {
        return Path.of(pids + ".workshop");
    }

    private static List<String> startedWorkshopServers() throws Exception {
        return Files.exists(workshopPids()) ? Files.readAllLines(workshopPids()) : List.of();
    }

    private static Path released() {
        return Path.of(pids + ".released");
    }

    private static Path answersFile() {
        return Path.of(pids + ".answers");
    }

    /**
     * The answers isx mcp has read, none while the file is absent or the stand-in has created it but not yet written,
     * and only lines it has finished writing.
     */
    private static List<String> answers() throws Exception {
        if (!Files.exists(answersFile())) return List.of();
        var text = Files.readString(answersFile());
        return text.substring(0, text.lastIndexOf('\n') + 1).lines().toList();
    }

    private static Path cancelledFile() {
        return Path.of(pids + ".cancelled");
    }

    /** The request ids of the cancellations the stand-in has read. */
    private static List<String> cancelledIds() throws Exception {
        return Files.exists(cancelledFile()) ? Files.readAllLines(cancelledFile()) : List.of();
    }

    private static Path stalled() {
        return Path.of(pids + ".stall");
    }

    private static Path ignored() {
        return Path.of(pids + ".ignored");
    }

    /** How many "ignore" requests the stand-in has read. */
    private static int ignoredCount() throws Exception {
        return Files.exists(ignored()) ? Files.readAllLines(ignored()).size() : 0;
    }

    /** The instance at 127.0.0.1, this start's secret recorded, and the stamp if {@code caller}. */
    private static void instance(boolean caller) {
        instance(caller, "127.0.0.1");
    }

    private static void instance(boolean caller, String address) {
        instance(caller, false, address);
    }

    /** As above, and stamped with a workshop session if {@code workshop} (#3337). */
    private static void instance(boolean caller, boolean workshop, String address) {
        listing = """
                [{"name":"%s","status":"Running","config":{
                   "%s":"%s", "%s":"%s"%s%s}}]
                """.formatted(CALLER, Metadata.STATIC_IP, address, Metadata.INSTANCE_SECRET_SHA256,
                InstanceSecret.sha256(SECRET),
                caller ? ", \"" + Metadata.MCP_CALLER + "\":\"" + Metadata.newMcpCallerGrant() + "\"" : "",
                workshop ? ", \"" + Metadata.WORKSHOP_SESSION + "\":\"" + Metadata.newWorkshopSession() + "\"" : "");
        registry.refresh();
    }

    record Reply(int status, MultiMap headers, String body) {
        /** The JSON-RPC messages of a {@code text/event-stream} body. */
        List<JqValue> messages() {
            return body.lines().filter(l -> l.startsWith("data: ")).map(l -> JqValues.parseStrict(l.substring(6))).toList();
        }
    }

    private static RequestOptions options(HttpMethod method, String path, String secret, String session) {
        var options = new RequestOptions().setMethod(method)
                .setServer(SocketAddress.inetSocketAddress(port, "127.0.0.1"))
                .setHost(ProxyConfig.MCP_DOMAIN).setPort(443).setURI(path)
                .putHeader("Accept", "application/json, text/event-stream");
        if (secret != null) options.putHeader(InstanceSecret.HEADER, secret);
        if (session != null) options.putHeader(McpBridge.SESSION_HEADER, session);
        return options;
    }

    private static Reply send(HttpMethod method, String path, String secret, String session, String body)
            throws Exception {
        Future<Reply> reply = onClient(() -> client.request(options(method, path, secret, session))
                .compose(req -> (body == null ? req.send() : req.send(Buffer.buffer(body))))
                .compose(resp -> resp.body().map(b -> new Reply(resp.statusCode(), resp.headers(), b.toString()))));
        return reply.toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS);
    }

    /** Runs {@code action} on {@link #clientContext}, completing with the future it returns. */
    private static <T> Future<T> onClient(java.util.function.Supplier<Future<T>> action) {
        var result = Promise.<T>promise();
        clientContext.runOnContext(v -> {
            try {
                action.get().onComplete(result);
            } catch (RuntimeException e) {
                result.fail(e);
            }
        });
        return result.future();
    }

    private static Reply post(String session, String body) throws Exception {
        return send(HttpMethod.POST, McpBridge.PATH, SECRET, session, body);
    }

    private static String initialize() throws Exception {
        var reply = post(null, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}");
        assertEquals(200, reply.status(), reply.body());
        var session = reply.headers().get(McpBridge.SESSION_HEADER);
        assertNotNull(session, "initialize names the session");
        return session;
    }

    private static List<String> startedProcesses() throws Exception {
        return Files.exists(pids) ? Files.readAllLines(pids) : List.of();
    }

    private static final String INITIALIZE = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}";

    private static Reply postWorkshop(String secret, String session, String body) throws Exception {
        return send(HttpMethod.POST, McpBridge.WORKSHOP_PATH, secret, session, body);
    }

    @Test
    void aWorkshopInstanceReachesTheWorkshopServerAndIsRefusedOnMcp() throws Exception {
        instance(false, true, "127.0.0.1");
        var init = postWorkshop(SECRET, null, INITIALIZE);
        assertEquals(200, init.status(), init.body());
        var session = init.headers().get(McpBridge.SESSION_HEADER);
        var reply = postWorkshop(SECRET, session, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
        assertEquals(WORKSHOP_SERVER + CALLER, reply.messages().getFirst().path("result").path("instance").asText(),
                "served by isx mcp --workshop for the instance the proxy identified");
        assertEquals(1, startedWorkshopServers().size());

        var coordinator = post(null, INITIALIZE);
        assertEquals(403, coordinator.status());
        assertTrue(coordinator.body().contains("workshop instance"), coordinator.body());
        assertEquals(403, post(session, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}").status(),
                "its workshop session is nothing on /mcp");
        assertEquals(List.of(), startedProcesses(), "no coordinator's isx mcp ran for it");
    }

    @Test
    void aCoordinatorIsRefusedOnTheWorkshopRouteAndNothingStarts() throws Exception {
        var session = initialize();
        var refused = postWorkshop(SECRET, null, INITIALIZE);
        assertEquals(403, refused.status());
        assertTrue(refused.body().contains("isx workshop"), refused.body());
        assertEquals(403, postWorkshop(SECRET, session, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}").status(),
                "its coordinator session is nothing on /workshop");
        assertEquals(List.of(), startedWorkshopServers());
    }

    /**
     * A workshop session belongs to the workshop session id that opened it, not to the instance's
     * name: once the stamp is replaced or removed, its Mcp-Session-Id is unknown, and the keepalive
     * ends its process.
     */
    @Test
    void aWorkshopSessionEndsWhenItsStampIsReplacedOrRemoved() throws Exception {
        for (var replaced : List.of(true, false)) {
            Files.deleteIfExists(workshopPids());
            instance(false, true, "127.0.0.1");
            var init = postWorkshop(SECRET, null, INITIALIZE);
            assertEquals(200, init.status(), init.body());
            var session = init.headers().get(McpBridge.SESSION_HEADER);
            var pid = Long.parseLong(startedWorkshopServers().getFirst().strip());
            var process = ProcessHandle.of(pid).orElseThrow();

            // A fresh session id under the same name, or none at all
            instance(false, replaced, "127.0.0.1");
            var after = postWorkshop(SECRET, session, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
            assertEquals(replaced ? 404 : 403, after.status(), after.body());
            assertTrue(process.isAlive(), "until the keepalive tick");

            proxy.sweepWorkshopSessions().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            Eventually.await("the keepalive ends the session's process (replaced: " + replaced + ")", () -> !process.isAlive());
        }
        assertEquals(List.of(), startedProcesses());
    }

    @Test
    void anInstanceHoldingBothStampsReachesNeitherRoute() throws Exception {
        instance(true, true, "127.0.0.1");
        var coordinator = post(null, INITIALIZE);
        assertEquals(403, coordinator.status());
        assertTrue(coordinator.body().contains("holds both"), coordinator.body());
        var workshop = postWorkshop(SECRET, null, INITIALIZE);
        assertEquals(403, workshop.status());
        assertTrue(workshop.body().contains("holds both"), workshop.body());
        assertEquals(List.of(), startedProcesses());
        assertEquals(List.of(), startedWorkshopServers());
    }

    @Test
    void theWorkshopRouteRefusesAMissingOrWrongSecretAndAnUnstampedInstance() throws Exception {
        instance(false, true, "127.0.0.1");
        var none = postWorkshop(null, null, INITIALIZE);
        assertEquals(403, none.status());
        assertTrue(none.body().contains(InstanceSecret.HEADER), none.body());
        assertEquals(403, postWorkshop("b".repeat(64), null, INITIALIZE).status());
        instance(false, false, "127.0.0.1");
        var unstamped = postWorkshop(SECRET, null, INITIALIZE);
        assertEquals(403, unstamped.status());
        assertTrue(unstamped.body().contains("isx workshop"), unstamped.body());
        assertEquals(List.of(), startedWorkshopServers());
        assertEquals(List.of(), startedProcesses());
    }

    @Test
    void onMacOSTheSecretIdentifiesAWorkshopInstanceFromAnAddressThatIsNoInstance() throws Exception {
        // #1583's gate, as on /mcp: the address names no instance, and the secret alone does
        instance(false, true, "10.0.0.5");
        try {
            var refused = postWorkshop(SECRET, null, INITIALIZE);
            assertEquals(403, refused.status(), "Linux keeps the address check");
            assertTrue(refused.body().contains("only to isx instances"), refused.body());

            proxy.proofIdentifies = (remote, local) -> true;
            var init = postWorkshop(SECRET, null, INITIALIZE);
            assertEquals(200, init.status(), init.body());
            var reply = postWorkshop(SECRET, init.headers().get(McpBridge.SESSION_HEADER),
                    "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
            assertEquals(WORKSHOP_SERVER + CALLER, reply.messages().getFirst().path("result").path("instance").asText());
            var started = startedWorkshopServers();
            assertEquals(403, postWorkshop("b".repeat(64), null, INITIALIZE).status());
            assertEquals(started, startedWorkshopServers());
            assertEquals(List.of(), startedProcesses());
        } finally {
            proxy.proofIdentifies = (remote, local) -> false;
        }
    }

    @Test
    void anInstanceNotBranchedAsAClientIsRefusedAndNothingStarts() throws Exception {
        instance(false);
        var reply = post(null, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}");
        assertEquals(403, reply.status());
        assertTrue(reply.body().contains("--mcp-client"), reply.body());
        assertEquals(List.of(), startedProcesses());
    }

    @Test
    void theAddressAloneIsNotEnough() throws Exception {
        var none = send(HttpMethod.POST, McpBridge.PATH, null, null, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}");
        assertEquals(403, none.status());
        assertTrue(none.body().contains(InstanceSecret.HEADER), "body: [" + none.body() + "]");
        var wrong = send(HttpMethod.POST, McpBridge.PATH, "b".repeat(64), null, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}");
        assertEquals(403, wrong.status());
        assertEquals(List.of(), startedProcesses());
    }

    @Test
    void onMacOSTheSecretIdentifiesACallerFromAnAddressThatIsNoInstance() throws Exception {
        // #1583: the VM NATs every container to its own address, which names no instance
        instance(true, "10.0.0.5");
        try {
            var refused = post(null, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}");
            assertEquals(403, refused.status(), "Linux keeps the address check");
            assertTrue(refused.body().contains("only to isx instances"), refused.body());

            proxy.proofIdentifies = (remote, local) -> true;
            var session = initialize();
            var reply = post(session, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
            assertEquals(CALLER, reply.messages().getFirst().path("result").path("instance").asText());

            var started = startedProcesses();
            var wrong = send(HttpMethod.POST, McpBridge.PATH, "b".repeat(64), null,
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}");
            assertEquals(403, wrong.status());
            assertTrue(wrong.body().contains(InstanceSecret.HEADER), "the secret is what to fix: " + wrong.body());
            assertEquals(started, startedProcesses());
        } finally {
            proxy.proofIdentifies = (remote, local) -> false;
        }
    }

    /**
     * A branch signals the proxy just before it starts the instance, and the start then rotates
     * the secret: the instance's first call comes within the refresh interval of that listing,
     * which predates its secret. It must be asked again from a later listing, not refused from that
     * one (#1800: every --mcp-client branch on a fast enough host warned it could not reach isx mcp).
     */
    @Test
    void aSecretRotatedJustAfterAListingIsRecognized() throws Exception {
        var rotated = "c".repeat(64);
        instance(true);
        listing = listing.replace(InstanceSecret.sha256(SECRET), InstanceSecret.sha256(rotated));
        var started = System.nanoTime();
        var reply = send(HttpMethod.POST, McpBridge.PATH, rotated, null,
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}");
        assertEquals(200, reply.status(), reply.body());
        assertTrue(System.nanoTime() - started < 5_000_000_000L, "answered within a refresh interval, not a timeout");

        var wrong = send(HttpMethod.POST, McpBridge.PATH, SECRET, null, "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}");
        assertEquals(403, wrong.status(), "the secret it replaced is refused");
    }

    @Test
    void aCallerGetsASessionServedForItself() throws Exception {
        var session = initialize();
        var reply = post(session, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
        assertEquals(200, reply.status());
        assertTrue(reply.headers().get("Content-Type").startsWith("text/event-stream"));
        var messages = reply.messages();
        assertEquals(1, messages.size(), reply.body());
        assertEquals(2, messages.getFirst().path("id").asInt(0));
        assertEquals("tools/list", messages.getFirst().path("result").path("method").asText());
        // The instance comes from the proxy's identification, never from anything it sent.
        assertEquals(CALLER, messages.getFirst().path("result").path("instance").asText());
        assertEquals(202, post(session, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}").status());
    }

    @Test
    void concurrentRequestsEachGetTheirOwnAnswer() throws Exception {
        var session = initialize();
        var held = CompletableFuture.supplyAsync(() -> {
            try {
                return post(session, "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"hold\"}");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        Eventually.await("isx mcp has read the request", () -> ignoredCount() == 1);
        // The first is answered only once isx mcp has read this one too
        var later = post(session, "{\"jsonrpc\":\"2.0\",\"id\":8,\"method\":\"late\"}").messages().getFirst();
        var first = held.get(10, TimeUnit.SECONDS).messages().getFirst();
        assertEquals(8, later.path("id").asInt(0));
        assertEquals("late", later.path("result").pathText("method", ""));
        assertEquals(7, first.path("id").asInt(0));
        assertEquals("hold", first.path("result").pathText("method", ""));
    }

    /**
     * An answer takes the session's lock before it ends the response, and Vert.x throws when a close
     * handler is set on one that ended. Checked by the lock, since which comes first is a race.
     */
    @Test
    void theCloseHandlerIsSetBeforeAnAnswerCanEndTheResponse() throws Exception {
        var bridge = new McpBridge(vertx, () -> null, inst -> List.of("cat"));
        try {
            var session = bridge.startSession("probe");
            var lockHeld = new ArrayList<Boolean>();
            var resp = (HttpServerResponse) java.lang.reflect.Proxy.newProxyInstance(
                    getClass().getClassLoader(), new Class<?>[] {HttpServerResponse.class}, (self, method, args) -> {
                        if (method.getName().equals("closeHandler")) lockHeld.add(Thread.holdsLock(session));
                        if (method.getReturnType() == boolean.class) return false;
                        return method.getReturnType().isInstance(self) ? self : null;
                    });
            var message = (JqObject) JqValues.parse("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}");
            assertNull(session.request(message, resp, false));
            assertEquals(List.of(true), lockHeld);
        } finally {
            bridge.stop();
        }
    }

    @Test
    void messagesTheProcessHasNotReadAreBoundedAndThePastAreRefusedToRetry() throws Exception {
        var session = initialize();
        // isx mcp busy with one request: it reads nothing more from its stdin meanwhile
        onClient(() -> client.request(options(HttpMethod.POST, McpBridge.PATH, SECRET, session))
                .compose(req -> req.send(Buffer.buffer("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"stall\"}"))));
        Eventually.await("the stand-in stalls", () -> Files.exists(stalled()));
        var mib = 1024 * 1024;
        var notification = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/pad\",\"params\":{\"pad\":\""
                + "x".repeat(mib) + "\"}}";
        int accepted = 0;
        Reply reply;
        while ((reply = post(session, notification)).status() == 202) {
            accepted++;
            assertTrue(accepted <= McpBridge.MAX_QUEUED_BYTES / mib + 2,
                    "the proxy holds no more for the process than its bound: " + accepted + " MiB accepted");
        }
        assertEquals(429, reply.status(), reply.body());
        assertEquals(McpBridge.RETRY_AFTER_SECONDS, reply.headers().get("Retry-After"));
        assertTrue(accepted >= McpBridge.MAX_QUEUED_BYTES / mib - 2, "up to its bound it takes them: " + accepted);
        // A request with no room is refused the same way, and nothing waits on it
        var request = post(session, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\",\"params\":{\"pad\":\""
                + "x".repeat(mib) + "\"}}");
        assertEquals(429, request.status(), request.body());
        assertTrue(request.body().contains(McpBridge.UNREAD), request.body());
        assertEquals(McpBridge.RETRY_AFTER_SECONDS, request.headers().get("Retry-After"));
        // A cancellation still fits: a client never sends a refused one again
        assertEquals(202, post(session, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                + "\"params\":{\"requestId\":2}}").status());
    }

    @Test
    void aSessionWhoseClientLeftWhileItStartedIsEnded() throws Exception {
        // A name no other test calls under, so that what is in flight for it is this request alone
        var leaver = "coord-that-leaves";
        listing = listing.replace("\"" + CALLER + "\"", "\"" + leaver + "\"");
        registry.refresh();
        var gate = new StartGate(new java.util.concurrent.CountDownLatch(1), new java.util.concurrent.CountDownLatch(1));
        startGate = gate;
        var started = new CompletableFuture<McpBridge.Session>();
        proxy.observeMcpSessions(started::complete);
        try {
            var connection = new CompletableFuture<io.vertx.core.http.HttpConnection>();
            onClient(() -> client.request(options(HttpMethod.POST, McpBridge.PATH, SECRET, null)).compose(req -> {
                connection.complete(req.connection());
                return req.send(Buffer.buffer("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\",\"params\":{}}"));
            }));
            assertTrue(gate.entered().await(10, TimeUnit.SECONDS), "the session starts");
            assertEquals(1, requestsInFlight(leaver), "the proxy counts the request until it is answered or its client leaves");
            var conn = connection.get(10, TimeUnit.SECONDS);
            onClient(conn::close).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            // On a loaded machine the proxy may see that late, and the process would be started for a client still there
            Eventually.await("the proxy sees the connection end", () -> requestsInFlight(leaver) == 0);
        } finally {
            startGate = null;
            gate.release().countDown();
        }
        // From the bridge, not the pid file: the process may be ended before the stand-in writes it.
        try {
            var process = started.get(10, TimeUnit.SECONDS).process.handle();
            Eventually.await("the process nobody can reach is ended", () -> !process.isAlive());
        } finally {
            proxy.observeMcpSessions(session -> {});
        }
    }

    /** The requests of {@code instance} the proxy has not seen end, by an answer or by the client's close. */
    private static long requestsInFlight(String instance) {
        var incarnations = registry.incarnations();
        return proxy.apiActivity.snapshot(incarnations.byName(), incarnations.view()).of(instance).traffic().total().inFlight();
    }

    /**
     * However many {@code initialize} requests an instance sends, one starts and one waits, holding no
     * worker: every instance's TLS handshakes and cache disk work run on the same pool (#3628).
     */
    @Test
    void aBurstOfInitializesHoldsOneWorkerAndIsRefusedPastTheOneThatWaits() throws Exception {
        var gate = new StartGate(new CountDownLatch(1), new CountDownLatch(1));
        var others = io.vertx.core.VertxOptions.DEFAULT_WORKER_POOL_SIZE - 1;
        var othersRunning = new CountDownLatch(others);
        var othersEnd = new CountDownLatch(1);
        startGate = gate;
        try {
            var first = postInBackground(client);
            assertTrue(gate.entered().await(10, TimeUnit.SECONDS), "the first one starts");
            var answered = new java.util.concurrent.LinkedBlockingQueue<Reply>();
            var burst = new ArrayList<CompletableFuture<Reply>>();
            for (int i = 0; i < 4; i++) burst.add(postInBackground(client));
            burst.forEach(reply -> reply.thenAccept(answered::add));
            for (int i = 0; i < 3; i++) {
                var refused = answered.poll(10, TimeUnit.SECONDS);
                assertNotNull(refused, "all but the one that waits are refused at once");
                assertEquals(429, refused.status(), refused.body());
                assertTrue(refused.body().contains(McpBridge.STARTING), refused.body());
                assertEquals(McpBridge.RETRY_AFTER_SECONDS, refused.headers().get("Retry-After"));
            }
            for (int i = 0; i < others; i++) {
                vertx.executeBlocking(() -> {
                    othersRunning.countDown();
                    return othersEnd.await(20, TimeUnit.SECONDS);
                }, false);
            }
            assertTrue(othersRunning.await(10, TimeUnit.SECONDS), "every worker but the start's own is free");
            othersEnd.countDown();
            gate.release().countDown();
            assertEquals(200, first.get(15, TimeUnit.SECONDS).status());
            var waited = answered.poll(15, TimeUnit.SECONDS);
            assertNotNull(waited, "the one that waited is started next");
            assertEquals(200, waited.status(), waited.body());
        } finally {
            startGate = null;
            othersEnd.countDown();
            gate.release().countDown();
        }
        initialize(); // and the instance's place is free again
    }

    @Test
    void anInitializeWhoseClientLeftWhileItWaitedGivesUpItsPlace() throws Exception {
        var gate = new StartGate(new CountDownLatch(1), new CountDownLatch(1));
        var sessions = new java.util.concurrent.atomic.AtomicInteger();
        startGate = gate;
        proxy.observeMcpSessions(session -> sessions.incrementAndGet());
        try {
            var first = postInBackground(client);
            assertTrue(gate.entered().await(10, TimeUnit.SECONDS), "the first one starts");
            var leaving = ownClient();
            // One of the two waits, and the refusal of the other says so
            CompletableFuture.anyOf(postInBackground(leaving), postInBackground(leaving)).get(10, TimeUnit.SECONDS);
            onClient(leaving::close).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
            // One at a time, refused at once until the proxy has seen the client leave, and then left waiting
            var later = Eventually.poll("a later one takes its place", () -> {
                var sent = postInBackground(client);
                try {
                    assertEquals(429, sent.get(1, TimeUnit.SECONDS).status());
                    return null;
                } catch (java.util.concurrent.TimeoutException e) {
                    return sent;
                }
            });
            gate.release().countDown();
            assertEquals(200, first.get(15, TimeUnit.SECONDS).status());
            assertEquals(200, later.get(15, TimeUnit.SECONDS).status(), "the later one is served");
            assertEquals(2, sessions.get(), "nothing starts for the client that left");
        } finally {
            startGate = null;
            gate.release().countDown();
            proxy.observeMcpSessions(session -> {});
        }
    }

    /** An {@code initialize} sent through {@code through}, not waited for. */
    private static CompletableFuture<Reply> postInBackground(HttpClient through) {
        return onClient(() -> through.request(options(HttpMethod.POST, McpBridge.PATH, SECRET, null))
                .compose(req -> req.send(Buffer.buffer(INITIALIZE)))
                .compose(resp -> resp.body().map(b -> new Reply(resp.statusCode(), resp.headers(), b.toString()))))
                .toCompletionStage().toCompletableFuture();
    }

    /**
     * Ending a session stops what its {@code isx mcp} started too, not the process alone: the
     * stand-in's {@code sleep}, here, which a SIGTERM to the shell alone would leave running.
     */
    @Test
    void anEndedSessionStopsWhatItsIsxMcpStarted() throws Exception {
        var session = initialize();
        onClient(() -> client.request(options(HttpMethod.POST, McpBridge.PATH, SECRET, session))
                .compose(req -> req.send(Buffer.buffer("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"stall\"}"))));
        Eventually.await("the stand-in stalls", () -> Files.exists(stalled()) && !Files.readString(stalled()).isBlank());
        var sleep = ProcessHandle.of(Long.parseLong(Files.readString(stalled()).strip())).orElseThrow();
        // A new session for the same instance ends the previous one first
        initialize();
        Eventually.await("the ended session's sleep to stop with it", java.time.Duration.ofSeconds(10), () -> !sleep.isAlive());
    }

    /** The same for a session its client ends: the SIGTERM reaches the stand-in's {@code sleep} too, though the shell exits on its own. */
    @Test
    void aSessionItsClientEndsStopsWhatItsIsxMcpStarted() throws Exception {
        var session = initialize();
        onClient(() -> client.request(options(HttpMethod.POST, McpBridge.PATH, SECRET, session))
                .compose(req -> req.send(Buffer.buffer("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"stall\"}"))));
        Eventually.await("the stand-in stalls", () -> Files.exists(stalled()) && !Files.readString(stalled()).isBlank());
        var sleep = ProcessHandle.of(Long.parseLong(Files.readString(stalled()).strip())).orElseThrow();
        assertEquals(200, send(HttpMethod.DELETE, McpBridge.PATH, SECRET, session, null).status());
        Eventually.await("the ended session's sleep to stop with it", java.time.Duration.ofSeconds(10), () -> !sleep.isAlive());
    }

    /**
     * A session its client ended may still be releasing what it held when the client initializes
     * again at once: the next isx mcp starts only after it has exited, or both would hold the same instances.
     */
    @Test
    void aNewSessionWaitsForTheIsxMcpOfOneItsClientEnded() throws Exception {
        var session = initialize();
        try (var release = new ShellGate(home.resolve("pids.release"))) {
            assertEquals(200, post(session, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"linger\"}").status());
            var first = startedProcesses().getFirst();
            assertEquals(200, send(HttpMethod.DELETE, McpBridge.PATH, SECRET, session, null).status());
            var again = CompletableFuture.supplyAsync(() -> {
                try {
                    return initialize();
                } catch (Exception e) {
                    throw new RuntimeException(e);
                }
            });
            Eventually.await("the new session to wait for the first isx mcp, or start beside it",
                    () -> startedProcesses().size() > 1 || waitsForAnEndedSession());
            assertEquals(List.of(first), startedProcesses(), "no second isx mcp while the first still releases");
            release.open();
            again.get(15, TimeUnit.SECONDS);
            assertEquals(2, startedProcesses().size(), "a second isx mcp started");
            assertEquals(List.of(first), Files.readAllLines(released()), "the first isx mcp had released before the second started");
        } finally {
            Files.deleteIfExists(home.resolve("pids.release"));
        }
    }

    /** Whether a thread of the bridge is starting a session and waits for the process of the one before it. */
    private static boolean waitsForAnEndedSession() {
        return Thread.getAllStackTraces().values().stream().anyMatch(stack ->
                java.util.Arrays.stream(stack).anyMatch(f -> f.getClassName().equals(McpBridge.class.getName()) && f.getMethodName().equals("startSession"))
                        && java.util.Arrays.stream(stack).anyMatch(f -> f.getMethodName().equals("exitWithin")));
    }

    @Test
    void aCancellationFitsPastTheCountOfUnreadMessages() throws Exception {
        var session = initialize();
        onClient(() -> client.request(options(HttpMethod.POST, McpBridge.PATH, SECRET, session))
                .compose(req -> req.send(Buffer.buffer("{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"stall\"}"))));
        Eventually.await("the stand-in stalls", () -> Files.exists(stalled()));
        // 1 KiB each, so the pipe to the process holds few of them and the byte bound none
        var notification = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/pad\",\"params\":{\"pad\":\""
                + "x".repeat(1024) + "\"}}";
        int accepted = 0;
        Reply reply;
        while ((reply = post(session, notification)).status() == 202) {
            accepted++;
            assertTrue(accepted <= McpBridge.MAX_QUEUED + 128, "no more than the count bound: " + accepted);
        }
        assertEquals(429, reply.status(), reply.body());
        assertEquals(202, post(session, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                + "\"params\":{\"requestId\":2}}").status());
    }

    @Test
    void aResponseRefusedForWantOfRoomIsAnsweredToIsxMcpWithAnError() throws Exception {
        var session = initialize();
        assertEquals(200, post(session, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ask\"}").status());
        onClient(() -> client.request(options(HttpMethod.POST, McpBridge.PATH, SECRET, session))
                .compose(req -> req.send(Buffer.buffer("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"stall\"}"))));
        Eventually.await("the stand-in stalls", () -> Files.exists(stalled()) && !Files.readString(stalled()).isBlank());
        // Fill the backlog, then its reserve, with messages the process has not read
        var notification = "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/pad\",\"params\":{\"pad\":\""
                + "x".repeat(1024) + "\"}}";
        int accepted = 0;
        while (post(session, notification).status() == 202) {
            assertTrue(++accepted <= McpBridge.MAX_QUEUED + 128, "no more than the count bound: " + accepted);
        }
        // A cancel is always accepted now, and queued only for a request that waits; initialized takes the reserve
        int reserved = 0;
        while (post(session, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}").status() == 202) {
            assertTrue(++reserved <= McpBridge.RESERVED_QUEUED + 1, "no more than the reserve: " + reserved);
        }
        var refused = post(session, "{\"jsonrpc\":\"2.0\",\"id\":\"s1\",\"result\":{\"action\":\"accept\"}}");
        assertEquals(429, refused.status(), refused.body());
        assertTrue(refused.body().contains(McpBridge.RESPONSE_REFUSED), refused.body());
        ProcessHandle.of(Long.parseLong(Files.readString(stalled()).strip())).ifPresent(ProcessHandle::destroy);
        Eventually.await("isx mcp is told its request failed", java.time.Duration.ofSeconds(30),
                () -> !answers().isEmpty());
        var answers = answers();
        assertEquals(1, answers.size(), "one answer: " + answers);
        var answer = JqValues.parseStrict(answers.getFirst());
        assertEquals("s1", answer.pathText("id", ""));
        assertFalse(answer.path("error").isNull(), answers.getFirst());
        assertNull(refused.headers().get("Retry-After"), "sending it again would not help");
        // Sent again, it is no longer awaited: accepted and dropped, so a request after it finds one answer still
        assertEquals(202, post(session, "{\"jsonrpc\":\"2.0\",\"id\":\"s1\",\"result\":{}}").status());
        assertEquals(200, post(session, "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"ping\"}").status());
        assertEquals(answers, answers());
    }

    @Test
    void aResponseToARequestOfIsxMcpIsDeliveredAndAnyOtherIsDropped() throws Exception {
        var session = initialize();
        assertEquals(202, post(session, "{\"jsonrpc\":\"2.0\",\"id\":\"s1\",\"result\":{\"unasked\":true}}").status());
        assertEquals(200, post(session, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ask\"}").status());
        assertEquals(202, post(session, "{\"jsonrpc\":\"2.0\",\"id\":\"s1\",\"result\":{\"action\":\"accept\"}}").status());
        Eventually.await("the response reaches isx mcp", () -> !answers().isEmpty());
        // A request after it is read after it, so once answered nothing more is coming
        assertEquals(200, post(session, "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"ping\"}").status());
        assertEquals(List.of("{\"jsonrpc\":\"2.0\",\"id\":\"s1\",\"result\":{\"action\":\"accept\"}}"),
                answers());
    }

    @Test
    void aRequestOfIsxMcpDroppedBeforeAnyStreamIsAnsweredToItWithAnError() throws Exception {
        var session = initialize();
        assertEquals(200, post(session, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"ask\"}").status());
        // No GET stream: each "notify" keeps one notification, and the ask is the oldest
        for (int i = 0; i < McpBridge.MAX_BUFFERED; i++) {
            assertEquals(200, post(session, "{\"jsonrpc\":\"2.0\",\"id\":" + (10 + i) + ",\"method\":\"notify\"}").status());
        }
        Eventually.await("isx mcp is told its request was dropped", () -> !answers().isEmpty());
        var answer = JqValues.parseStrict(answers().getFirst());
        assertEquals("s1", answer.pathText("id", ""));
        assertFalse(answer.path("error").isNull(), answer.toJsonString());
    }

    @Test
    void onlyACancellationOrInitializedIsReserved() {
        assertTrue(McpBridge.isReserved(JqValues.parseStrict("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\"}")));
        assertTrue(McpBridge.isReserved(JqValues.parseStrict("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}")));
        assertFalse(McpBridge.isReserved(JqValues.parseStrict("{\"jsonrpc\":\"2.0\",\"id\":3}")),
                "isx mcp drops a method-less message that is no response");
        assertFalse(McpBridge.isReserved(JqValues.parseStrict("{\"jsonrpc\":\"2.0\",\"id\":3,\"result\":{}}")),
                "a response is reserved only when isx mcp asked for it (Session.respond)");
        assertFalse(McpBridge.isReserved(JqValues.parseStrict("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/pad\"}")));
    }

    /**
     * Sends {@link McpBridge#MAX_PENDING} requests isx mcp never answers, each on its own
     * connection of {@code pool}, and returns their replies once the process has read them all.
     * Each connection is opened once the one before it is established, so the proxy has
     * accepted it: a kernel resets a connection its listen queue has no room for, and macOS's
     * holds only 128 by default, which a loaded Mac's proxy did not drain in time (#3452).
     */
    private static List<Future<Reply>> unanswered(HttpClient pool, String session) throws Exception {
        var replies = new ArrayList<Future<Reply>>();
        Future<?> established = Future.succeededFuture();
        for (int i = 0; i < McpBridge.MAX_PENDING; i++) {
            var body = "{\"jsonrpc\":\"2.0\",\"id\":" + (100 + i) + ",\"method\":\"ignore\"}";
            var previous = established;
            var request = Promise.<Void>promise();
            replies.add(onClient(() -> previous
                    .compose(v -> pool.request(options(HttpMethod.POST, McpBridge.PATH, SECRET, session)))
                    .andThen(opened -> request.handle(opened.mapEmpty()))
                    .compose(req -> req.send(Buffer.buffer(body)))
                    .compose(resp -> resp.body().map(b -> new Reply(resp.statusCode(), resp.headers(), b.toString())))));
            established = request.future();
        }
        // The connections open one after another, so the wait for the reads starts at the last one;
        // a failed one is left to the wait below, which names how each request ended
        established.otherwiseEmpty().toCompletionStage().toCompletableFuture().get(120, TimeUnit.SECONDS);
        // A recurrence says whether the stand-in was slow to read or the bridge ended some POSTs.
        Eventually.await("isx mcp has read every request", java.time.Duration.ofSeconds(30),
                () -> ignoredCount() == McpBridge.MAX_PENDING, () -> {
                    try {
                        return "read " + ignoredCount() + ", ended early "
                                + replies.stream().filter(Future::isComplete).map(r -> r.succeeded()
                                        ? String.valueOf(r.result().status()) : String.valueOf(r.cause())).toList();
                    } catch (Exception e) {
                        return e.toString();
                    }
                });
        return replies;
    }

    private static HttpClient poolForEveryPending() {
        return clientVertx.createHttpClient(new HttpClientOptions().setSsl(true).setTrustAll(true)
                .setVerifyHost(false).setForceSni(true), new PoolOptions().setHttp1MaxSize(McpBridge.MAX_PENDING));
    }

    @Test
    void cancelledRequestsFreeTheirSlots() throws Exception {
        var session = initialize();
        var pool = poolForEveryPending();
        try {
            var replies = unanswered(pool, session);
            // isx mcp has read every message, so the refusal says what is full
            var refused = post(session, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}");
            assertEquals(429, refused.status(), refused.body());
            assertTrue(refused.body().contains(McpBridge.WAITING), refused.body());
            assertNull(refused.headers().get("Retry-After"), "a slot frees when an answer comes, not after a second");
            for (int i = 0; i < McpBridge.MAX_PENDING; i++) {
                assertEquals(202, post(session, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                        + "\"params\":{\"requestId\":" + (100 + i) + "}}").status());
            }
            for (var reply : replies) {
                var ended = reply.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
                assertEquals(List.of(), ended.messages(), "a cancelled request is ended with no response");
            }
            var after = post(session, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
            assertEquals(200, after.status(), after.body());
            assertEquals(2, after.messages().getFirst().path("id").asInt(0));
        } finally {
            pool.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
    }

    @Test
    void abandonedRequestsFreeTheirSlots() throws Exception {
        var session = initialize();
        var pool = poolForEveryPending();
        unanswered(pool, session);
        // The client goes away, closing every connection its requests waited on
        pool.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        var after = Eventually.poll("a new request is answered", () -> {
            var reply = post(session, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}");
            return reply.status() == 200 ? reply : null;
        });
        assertEquals(2, after.messages().getFirst().path("id").asInt(0));
    }

    @Test
    void aRequestReusingTheIdOfOneStillWaitingIsRefused() throws Exception {
        var session = initialize();
        Future<Reply> first = onClient(() -> client.request(options(HttpMethod.POST, McpBridge.PATH, SECRET, session))
                .compose(req -> req.send(Buffer.buffer("{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"ignore\"}")))
                .compose(resp -> resp.body().map(b -> new Reply(resp.statusCode(), resp.headers(), b.toString()))));
        Eventually.await("isx mcp has read the first request", () -> ignoredCount() == 1);
        var again = post(session, "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/list\"}");
        assertEquals(409, again.status(), again.body());
        assertTrue(again.body().contains(McpBridge.ID_IN_USE), again.body());
        assertFalse(first.isComplete(), "the first request still waits for its own answer");
        // The first is still the one waiting under that id: cancelling it ends its POST.
        assertEquals(202, post(session, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                + "\"params\":{\"requestId\":5}}").status());
        assertEquals(List.of(), first.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS).messages());
    }

    @Test
    void aRequestWhoseClientLeftIsCancelledInIsxMcp() throws Exception {
        var session = initialize();
        var own = ownClient();
        try {
            onClient(() -> own.request(options(HttpMethod.POST, McpBridge.PATH, SECRET, session))
                    .compose(req -> req.send(Buffer.buffer("{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"ignore\"}"))));
            Eventually.await("isx mcp has read the request", () -> ignoredCount() == 1);
        } finally {
            own.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
        // Under the id isx mcp read the request with, which is the bridge's own
        var readAs = Files.readAllLines(ignored()).getFirst();
        Eventually.await("isx mcp is told the request is cancelled", () -> cancelledIds().contains(readAs));
        // A request answered before its client left is not cancelled.
        var answered = ownClient();
        try {
            Future<Reply> reply = onClient(() -> answered.request(options(HttpMethod.POST, McpBridge.PATH, SECRET, session))
                    .compose(req -> req.send(Buffer.buffer("{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}")))
                    .compose(resp -> resp.body().map(b -> new Reply(resp.statusCode(), resp.headers(), b.toString()))));
            assertEquals(3, reply.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS)
                    .messages().getFirst().path("id").asInt(0));
        } finally {
            answered.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
        // Read after any cancellation the close above could have caused, so none is missed.
        assertEquals(2, post(session, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}")
                .messages().getFirst().path("id").asInt(0));
        assertEquals(List.of(readAs), cancelledIds(), "once, and only for the request nobody answered");
    }

    @Test
    void anAnswerToAnAbandonedRequestNeverReachesALaterOneReusingItsId() throws Exception {
        var session = initialize();
        var own = ownClient();
        try {
            onClient(() -> own.request(options(HttpMethod.POST, McpBridge.PATH, SECRET, session))
                    .compose(req -> req.send(Buffer.buffer("{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"hold\"}"))));
            Eventually.await("isx mcp has read the request", () -> ignoredCount() == 1);
        } finally {
            own.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
        }
        Eventually.await("isx mcp is told the request is cancelled", () -> !cancelledIds().isEmpty());
        // isx mcp answers the abandoned request only once it has read this one, which reuses its id
        var reply = post(session, "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"late\"}");
        assertEquals(200, reply.status(), reply.body());
        var answer = reply.messages().getFirst();
        assertEquals("late", answer.path("result").pathText("method", ""), reply.body());
        assertEquals(7, answer.path("id").asInt(0), "the answer carries the client's id");
        // An id isx mcp never sees still comes back as the client sent it
        var named = post(session, "{\"jsonrpc\":\"2.0\",\"id\":\"seven\",\"method\":\"tools/list\"}");
        assertEquals("\"seven\"", named.messages().getFirst().path("id").toJsonString(), named.body());
    }

    @Test
    void aCancellationFindsItsRequestHoweverTheIdIsSpelled() throws Exception {
        var session = initialize();
        var waiting = CompletableFuture.supplyAsync(() -> {
            try {
                return post(session, "{\"jsonrpc\":\"2.0\",\"id\":\"a\nb\",\"method\":\"ignore\"}");
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        Eventually.await("isx mcp has read the request", () -> ignoredCount() == 1);
        assertEquals(202, post(session, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                + "\"params\":{\"requestId\":\"a\\u000ab\"}}").status());
        assertEquals(List.of(), waiting.get(10, TimeUnit.SECONDS).messages(), "ended with no response");
    }

    @Test
    void aCancellationOfARequestThatNoLongerWaitsIsNotPassedOn() throws Exception {
        var session = initialize();
        assertEquals(200, post(session, "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/list\"}").status());
        // Answered already: its id could be one isx mcp was sent for another request
        assertEquals(202, post(session, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                + "\"params\":{\"requestId\":1}}").status());
        // Read after the cancellation would have been, so it is not missed
        assertEquals(200, post(session, "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/list\"}").status());
        assertEquals(List.of(), cancelledIds());
    }

    /** A client of its own, whose connections close when it does. */
    private static HttpClient ownClient() {
        return clientVertx.createHttpClient(new HttpClientOptions().setSsl(true).setTrustAll(true)
                .setVerifyHost(false).setForceSni(true));
    }

    @Test
    void withoutItsSessionARequestIsSentBackToInitialize() throws Exception {
        initialize();
        assertEquals(404, post(null, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}").status());
        assertEquals(404, post("not-the-session", "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}").status());
    }

    @Test
    void aMalformedRequestIsRefusedSayingWhatAndWhere() throws Exception {
        var session = initialize();
        var refused = post(session, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"\\q\"}");
        assertEquals(400, refused.status());
        assertTrue(refused.body().contains("the MCP request is not valid JSON: Invalid escape '\\q' at line 1, column 36"),
                refused.body());
    }

    /**
     * A raw newline inside a string, which jjq's strict parse accepts: the text after it must not
     * reach isx mcp as a message of its own, past the ids and bounds the bridge gives each one.
     */
    @Test
    void aRawNewlineInAStringNeverStartsAnotherMessage() throws Exception {
        var session = initialize();
        for (var newline : List.of("\n", "\r", "\r\n")) {
            var smuggled = newline + "{'id':77,'method':'ignore'}" + newline;
            var request = post(session, "{\"jsonrpc\":\"2.0\",\"id\":2,\"params\":[\"" + smuggled + "\"],\"method\":\"first\"}");
            assertEquals("first", request.messages().getFirst().path("result").pathText("method", ""), request.body());
            assertEquals(202, post(session, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/pad\",\"params\":[\""
                    + smuggled + "\"]}").status());
        }
        assertEquals(200, post(session, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"lines\"}").status());
        // initialize, a request and a notification for each newline, and "lines"
        assertEquals(List.of("8"), Files.readAllLines(Path.of(pids + ".lines")));
    }

    /**
     * A message is passed on as its own bytes with its id replaced (#3530): what else it holds
     * arrives as sent, across the chunks the pipe splits it into, and the id comes back as sent.
     */
    @Test
    void aLargeMessageKeepsItsContentAndItsId() throws Exception {
        var session = initialize();
        var text = "é😀\\n\\\"日本".repeat(4_000);
        var reply = post(session, "{ \"params\": {\"text\": \"" + text + "\"},\n \"id\": \"a\nb\", \"method\": \"echo\" }");
        assertEquals(200, reply.status());
        var answer = reply.messages().getFirst();
        assertEquals("a\nb", answer.pathText("id", ""));
        assertEquals(JqValues.parseStrict("\"" + text + "\"").asText(),
                answer.path("result").path("params").pathText("text", ""));
    }

    /** jjq reads 100e10000, but refuses it as it writes it, 1E+10002: such a request once got no answer. */
    @Test
    void everyIdTheParseAcceptsGetsItsAnswer() throws Exception {
        var ids = List.of("100e10000", "-0", "1.50", "true", "null", "\"a\tb\"", "[1,\"x\\u00e9\",{\"k\":[]}]",
                // As deep as the parse lets a request's id be
                "[".repeat(998) + "]".repeat(998), "{\"k\":".repeat(998) + "1" + "}".repeat(998));
        String session = null;
        for (var id : ids) {
            // As an initialize too, which starts isx mcp before its id is looked at
            var opened = post(null, "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"initialize\"}");
            assertAnswered(id, opened);
            session = opened.headers().get(McpBridge.SESSION_HEADER);
            assertAnswered(id, post(session, "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"ping\"}"));
            assertEquals(202, post(session, "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":{}}").status(), id);
            assertEquals(202, post(session, "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                    + "\"params\":{\"requestId\":" + id + "}}").status(), id);
        }
    }

    private static void assertAnswered(String id, Reply reply) {
        assertEquals(200, reply.status(), id);
        // Compared as text: the answer to 100e10000 is JSON jjq's own parser refuses
        var written = JqValues.parseStrict("[" + id + "]").toJsonString();
        assertTrue(reply.body().contains("\"id\":" + written.substring(1, written.length() - 1).replace("\t", "\\t") + ","),
                id + ": " + reply.body());
    }

    @Test
    void aBatchIsRefused() throws Exception {
        var session = initialize();
        assertEquals(400, post(session, "[{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}]").status());
    }

    @Test
    void notificationsReachTheStream() throws Exception {
        var session = initialize();
        var received = new CompletableFuture<String>();
        var text = new StringBuilder();
        // The handler is set in the same turn as the response arrives, on the client's context.
        var opened = onClient(() -> client.request(options(HttpMethod.GET, McpBridge.PATH, SECRET, session)).compose(req -> req.send())
                .onSuccess(resp -> resp.handler(chunk -> {
                    synchronized (text) {
                        text.append(chunk.toString());
                        if (text.toString().contains("task_changed")) received.complete(text.toString());
                    }
                })));
        assertEquals(200, opened.toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS).statusCode());
        var reply = post(session, "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"notify\"}");
        assertEquals(3, reply.messages().getFirst().path("id").asInt(0), "the answer goes to its POST");
        assertFalse(reply.body().contains("task_changed"), "and the notification does not");
        assertTrue(received.get(10, TimeUnit.SECONDS).contains("\"task_id\":\"t1\""));
    }

    @Test
    void aNewSessionEndsTheInstancesPreviousOne() throws Exception {
        var first = initialize();
        var second = initialize();
        assertNotEquals(first, second);
        var started = startedProcesses();
        assertEquals(2, started.size());
        var previous = ProcessHandle.of(Long.parseLong(started.getFirst().strip()));
        assertTrue(previous.isEmpty() || !previous.get().isAlive(),
                "two processes serving one instance would each count only their own instances");
        assertEquals(404, post(first, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}").status());
        assertEquals(200, post(second, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}").status());
    }

    @Test
    void deleteEndsTheSession() throws Exception {
        var session = initialize();
        assertEquals(200, send(HttpMethod.DELETE, McpBridge.PATH, SECRET, session, null).status());
        assertEquals(404, post(session, "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/list\"}").status());
    }

    @Test
    void onlyTheMcpPathIsServed() throws Exception {
        assertEquals(404, send(HttpMethod.GET, "/", SECRET, null, null).status());
    }

    @Test
    void mismatchedSniOrDuplicateSecretHeaderIsRefused() throws Exception {
        // SNI for mcp.isx.internal with another Host header must be claimed and refused with 421,
        // never forwarded to another route, and vice versa.
        Future<Reply> hostMismatch = onClient(() -> client.request(
                        options(HttpMethod.POST, McpBridge.PATH, SECRET, null)
                                .putHeader("Host", "api.anthropic.com"))
                .compose(req -> req.send(Buffer.buffer("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}")))
                .compose(resp -> resp.body().map(b -> new Reply(resp.statusCode(), resp.headers(), b.toString()))));
        assertEquals(421, hostMismatch.toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS).status());

        // A Host whose port does not parse names no authority, but it is still isx mcp's name:
        // answered here, never relayed as an intercepted domain
        Future<Reply> unparsedPort = onClient(() -> client.request(
                        options(HttpMethod.POST, McpBridge.PATH, SECRET, null)
                                .setHost("api.anthropic.com")
                                .putHeader("Host", ProxyConfig.MCP_DOMAIN + ":x"))
                .compose(req -> req.send(Buffer.buffer("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}")))
                .compose(resp -> resp.body().map(b -> new Reply(resp.statusCode(), resp.headers(), b.toString()))));
        assertEquals(421, unparsedPort.toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS).status());

        Future<Reply> sniMismatch = onClient(() -> client.request(
                        options(HttpMethod.POST, McpBridge.PATH, SECRET, null)
                                .setHost("api.anthropic.com")
                                .putHeader("Host", ProxyConfig.MCP_DOMAIN))
                .compose(req -> req.send(Buffer.buffer("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}")))
                .compose(resp -> resp.body().map(b -> new Reply(resp.statusCode(), resp.headers(), b.toString()))));
        assertEquals(421, sniMismatch.toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS).status());

        // Duplicate X-Isx-Instance-Secret headers must be rejected with 400 before auth.
        Future<Reply> dupSecret = onClient(() -> client.request(
                        options(HttpMethod.POST, McpBridge.PATH, SECRET, null)
                                .addHeader(InstanceSecret.HEADER, "b".repeat(64)))
                .compose(req -> req.send(Buffer.buffer("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"initialize\"}")))
                .compose(resp -> resp.body().map(b -> new Reply(resp.statusCode(), resp.headers(), b.toString()))));
        assertEquals(400, dupSecret.toCompletionStage().toCompletableFuture().get(15, TimeUnit.SECONDS).status());
        assertEquals(List.of(), startedProcesses());
    }

    @Test
    void stopPreventsStartSessionFromOrphaningChildProcesses() throws Exception {
        var commandEntered = new java.util.concurrent.CountDownLatch(1);
        var allowSpawn = new java.util.concurrent.CountDownLatch(1);
        var bridge = new McpBridge(vertx, () -> null, inst -> {
            commandEntered.countDown();
            try {
                allowSpawn.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return List.of("sleep", "60");
        });
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
            var starting = pool.submit(() -> bridge.startSession("coord"));
            assertTrue(commandEntered.await(10, TimeUnit.SECONDS));
            var stopping = pool.submit(() -> { bridge.stop(); return null; });
            allowSpawn.countDown();
            var session = starting.get(10, TimeUnit.SECONDS);
            stopping.get(10, TimeUnit.SECONDS);
            assertTrue(session.process.exitWithin(java.time.Duration.ofSeconds(5)).isPresent(), "process started during stop() must be destroyed");
            assertThrows(java.io.IOException.class, () -> bridge.startSession("coord"),
                    "startSession after stop() must refuse without spawning");
        }
    }

    @Test
    void slowTeardownOfOneInstanceDoesNotBlockAnotherInstance() throws Exception {
        var trapped = home.resolve("slow.trapped");
        var termed = home.resolve("slow.termed");
        var exit = home.resolve("slow.exit");
        Files.deleteIfExists(trapped);
        Files.deleteIfExists(termed);
        Files.deleteIfExists(exit);
        // Exits after SIGTERM only once the test lets it, and says when its trap is set and when the SIGTERM came
        var bridge = new McpBridge(vertx, () -> null, inst -> inst.equals("slow")
                ? List.of("sh", "-c", "trap 'touch \"$1\"; while [ ! -e \"$2\" ]; do sleep 0.05; done; exit 0' TERM;"
                                + " touch \"$0\"; while :; do sleep 1; done",
                        trapped.toString(), termed.toString(), exit.toString())
                : List.of("sleep", "60"));
        try (var pool = java.util.concurrent.Executors.newFixedThreadPool(1)) {
            McpBridge.Session first;
            java.util.concurrent.Future<McpBridge.Session> restarting;
            try {
                first = bridge.startSession("slow");
                Eventually.await("the slow session's TERM trap is set", () -> Files.exists(trapped));
                restarting = pool.submit(() -> bridge.startSession("slow"));
                // The restart now holds the slow instance's teardown, waiting for its process to exit
                Eventually.await("the slow session is sent SIGTERM", () -> Files.exists(termed));
                var startedAt = System.nanoTime();
                var other = bridge.startSession("other-instance");
                var elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
                assertNotNull(other);
                assertTrue(elapsedMs < 2000, "another instance must not wait behind slow teardown (" + elapsedMs + " ms)");
                assertTrue(first.process.handle().isAlive(), "the slow session is still ending");
            } finally {
                // On a failure too: a session left running holds Maven's output open, and the build hangs
                Files.createFile(exit);
                bridge.stop();
            }
            try {
                restarting.get(15, TimeUnit.SECONDS);
            } catch (java.util.concurrent.ExecutionException expected) {
                // stop() ran while the restart waited for the previous session
            }
            assertTrue(first.process.exitWithin(java.time.Duration.ofSeconds(5)).isPresent());
        }
    }
}
