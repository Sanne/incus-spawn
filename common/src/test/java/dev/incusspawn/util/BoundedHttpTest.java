package dev.incusspawn.util;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.*;

/** The waits {@link BoundedHttp} ends (#3642), against a server that goes silent. */
class BoundedHttpTest {

    private static final Duration LIMIT = Duration.ofSeconds(1);

    @Test
    void aBodyThatStallsFailsNamingTheServer() throws Exception {
        answering(200, "{", (client, uri) -> {
            try (var answer = BoundedHttp.send(client, HttpRequest.newBuilder(uri), LIMIT, "The server")) {
                var failure = assertThrows(IOException.class, () -> answer.body(100, "the answer"));
                assertTrue(failure.getMessage().startsWith("The server sent nothing for 1 s"), failure.toString());
            }
        });
    }

    @Test
    void aStatusAndWhatArrivedOutliveAStall() throws Exception {
        answering(401, "bad key", (client, uri) -> {
            try (var answer = BoundedHttp.send(client, HttpRequest.newBuilder(uri), LIMIT, "The server")) {
                assertEquals(401, answer.status());
                assertEquals("bad key", new String(answer.arrived(100), StandardCharsets.UTF_8));
            }
        });
    }

    @Test
    void aBodyLongerThanAllowedIsRefused() throws Exception {
        answering(200, "x".repeat(11), (client, uri) -> {
            try (var answer = BoundedHttp.send(client, HttpRequest.newBuilder(uri), LIMIT, "The server")) {
                assertThrows(BoundedRead.TooLargeException.class, () -> answer.body(10, "the answer"));
            }
        });
    }

    /** An interrupt during the body reaches the caller as one, so nothing falls back as if the server had failed. */
    @Test
    void anInterruptWhileReadingTheBodyIsAnInterrupt() throws Exception {
        answering(200, "{", (client, uri) -> {
            try (var answer = BoundedHttp.send(client, HttpRequest.newBuilder(uri), Duration.ofSeconds(30), "The server")) {
                Thread.currentThread().interrupt();
                assertThrows(InterruptedException.class, () -> answer.body(100, "the answer"));
                assertFalse(Thread.currentThread().isInterrupted());
            }
        });
    }

    @Test
    void aServerThatNeverAnswersFails() throws Exception {
        try (var silent = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
                var client = HttpClient.newHttpClient()) {
            var uri = URI.create("http://127.0.0.1:" + silent.getLocalPort() + "/");
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> assertThrows(HttpTimeoutException.class,
                    () -> BoundedHttp.send(client, HttpRequest.newBuilder(uri), LIMIT, "The server")));
        }
    }

    private interface Check {
        void accept(HttpClient client, URI uri) throws Exception;
    }

    /** Runs {@code check} against a server that answers with {@code start} and then with silence. */
    private static void answering(int status, String start, Check check) throws Exception {
        var done = new CountDownLatch(1);
        var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.setExecutor(task -> Thread.ofVirtual().start(task));
        server.createContext("/", exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(status, 0);
                exchange.getResponseBody().write(start.getBytes(StandardCharsets.UTF_8));
                exchange.getResponseBody().flush();
                done.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        server.start();
        try (var client = HttpClient.newHttpClient()) {
            var uri = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/");
            assertTimeoutPreemptively(Duration.ofSeconds(10), () -> check.accept(client, uri));
        } finally {
            done.countDown();
            server.stop(0);
        }
    }
}
