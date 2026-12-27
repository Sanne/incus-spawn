package dev.incusspawn;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@code .github/scripts/publish-copr.sh} uploads a release's source RPM to COPR and waits for its
 * build (#3808). Only a release tag runs it, and its failure does not fail the release, so nothing
 * else would show it broken. Run here against a stand-in for COPR's API.
 */
class PublishCoprScriptTest {

    private static final Path SCRIPT = Path.of("../.github/scripts/publish-copr.sh").toAbsolutePath();
    private static final String TOKEN = "s3cr3t-token";
    private static final String BUILD = "{\"id\": 42, \"state\": \"pending\"}";

    @TempDir
    Path dir;
    private HttpServer copr;
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private volatile String uploaded;
    private volatile String uploadAuth;
    private volatile String pollAuth;
    private int uploadStatus = 200;
    private String uploadAnswer = BUILD;
    /** What each read of the build answers, the last one again and again; null is a 503. */
    private final Deque<String> states = new ArrayDeque<>();

    private record Result(int exit, String output) {}

    @BeforeEach
    void startCopr() throws IOException {
        for (var tool : List.of("bash", "curl", "jq")) {
            assumeTrue(RunnerRouteScriptTest.onPath(tool), tool + " is not installed");
        }
        copr = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        copr.createContext("/", this::answer);
        copr.start();
    }

    @AfterEach
    void stopCopr() {
        if (copr != null) copr.stop(0);
    }

    private synchronized void answer(HttpExchange exchange) throws IOException {
        var request = exchange.getRequestMethod() + " " + exchange.getRequestURI();
        requests.add(request);
        var auth = exchange.getRequestHeaders().getFirst("Authorization");
        var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1);
        if (request.equals("POST /api_3/build/create/upload")) {
            uploaded = body;
            uploadAuth = auth;
            reply(exchange, uploadStatus, uploadAnswer);
        } else if (request.equals("GET /api_3/build/42")) {
            pollAuth = auth;
            var state = states.size() > 1 ? states.poll() : states.peek();
            if (state == null || state.isEmpty()) reply(exchange, 503, "busy");
            else reply(exchange, 200, "{\"id\": 42, \"state\": \"" + state + "\"}");
        } else {
            reply(exchange, 404, "{\"error\": \"no such page\"}");
        }
    }

    private static void reply(HttpExchange exchange, int status, String body) throws IOException {
        var bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    private Result publish(String limitSeconds) throws Exception {
        var srpm = Files.writeString(dir.resolve("isx-1.src.rpm"), "the source rpm");
        var tmp = Files.createDirectories(dir.resolve("tmp"));
        var log = dir.resolve("log");
        var builder = new ProcessBuilder("bash", SCRIPT.toString(), "isx-dev", srpm.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile());
        var env = builder.environment();
        env.put("COPR_URL", "http://" + copr.getAddress().getAddress().getHostAddress() + ":" + copr.getAddress().getPort());
        env.put("COPR_LOGIN", "the-login");
        env.put("COPR_USERNAME", "sanne");
        env.put("COPR_TOKEN", TOKEN);
        env.put("COPR_POLL_SECONDS", "0.1");
        env.put("COPR_LIMIT_SECONDS", limitSeconds);
        env.put("RUNNER_TEMP", tmp.toString());
        env.put("no_proxy", "*");
        var process = builder.start();
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "the script did not end");
        var output = Files.readString(log);
        assertFalse(output.contains(TOKEN), "the token is in the log: " + output);
        try (var left = Files.list(tmp)) {
            assertEquals(List.of(), left.toList(), "the file with the token is left behind");
        }
        return new Result(process.exitValue(), output);
    }

    @Test
    void itUploadsAsCoprsClientDoesAndWaitsForTheBuild() throws Exception {
        states.addAll(List.of("pending", "", "running", "succeeded"));
        var result = publish("20");
        assertEquals(0, result.exit(), result.output());
        assertEquals("Basic " + Base64.getEncoder().encodeToString(("the-login:" + TOKEN).getBytes(StandardCharsets.UTF_8)), uploadAuth);
        assertNull(pollAuth, "reading a build needs no token");
        // COPR reads json from the request's files, so it must be a part with a file name
        assertTrue(uploaded.contains("name=\"json\"; filename=\"json\"\r\nContent-Type: application/json\r\n"), uploaded);
        assertTrue(uploaded.contains("\"ownername\": \"sanne\"") && uploaded.contains("\"projectname\": \"isx-dev\""), uploaded);
        assertTrue(uploaded.contains("name=\"pkgs\"; filename=\"isx-1.src.rpm\"\r\nContent-Type: application/x-rpm\r\n\r\nthe source rpm\r\n"), uploaded);
        assertTrue(result.output().contains("/coprs/build/42"), result.output());
    }

    @Test
    void aBuildThatFailedOrWasCanceledFailsTheStepWithItsUrl() throws Exception {
        for (var state : List.of("failed", "canceled")) {
            states.clear();
            states.addAll(List.of("running", state));
            var result = publish("20");
            assertEquals(1, result.exit(), result.output());
            assertTrue(result.output().contains("the COPR build " + state + ": http"), result.output());
        }
    }

    @Test
    void aBuildThatDoesNotEndFailsTheStepWhenTheTimeIsUp() throws Exception {
        states.add("running");
        var result = publish("1");
        assertEquals(1, result.exit(), result.output());
        assertTrue(result.output().contains("has not ended after 1 seconds, last seen running: http"), result.output());
    }

    @Test
    void aRefusedUploadSaysWhyAndIsNotSentAgain() throws Exception {
        uploadStatus = 403;
        uploadAnswer = "{\"error\": \"Login invalid/expired.\"}";
        var result = publish("20");
        assertEquals(1, result.exit(), result.output());
        assertTrue(result.output().contains("Login invalid/expired."), result.output());
        assertEquals(List.of("POST /api_3/build/create/upload"), requests);
    }

    @Test
    void anAnswerThatNamesNoBuildFailsTheStep() throws Exception {
        uploadAnswer = "<html>maintenance</html>";
        var result = publish("20");
        assertEquals(1, result.exit(), result.output());
        assertTrue(result.output().contains("names no build"), result.output());
    }
}
