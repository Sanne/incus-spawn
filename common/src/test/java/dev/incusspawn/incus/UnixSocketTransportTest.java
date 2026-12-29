package dev.incusspawn.incus;

import dev.incusspawn.util.Eventually;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.util.Map;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link UnixSocketTransport} over a real Unix socket served by {@link LossyIncusServer}: response
 * framing, the one-shot watchdog, WebSocket handshake rejection, and the pooled path's
 * stale-connection retry. Every test also checks the connection gauge returns to where it
 * started, since a leaked permit or count on one failure path is exactly what nobody would see.
 */
class UnixSocketTransportTest {

    private static final byte[] NO_BODY = new byte[0];

    private LossyIncusServer server;
    private UnixSocketTransport transport;
    private int openBefore;

    @BeforeEach
    void start() throws IOException {
        server = new LossyIncusServer();
        transport = new UnixSocketTransport(server.socketPath(), 1);
        openBefore = UnixSocketTransport.openConnectionCount();
    }

    @AfterEach
    void stop() throws IOException {
        server.close();
        assertEquals(openBefore, UnixSocketTransport.openConnectionCount(),
                "every connection opened by the test must be closed and its permit released");
    }

    private static String text(IncusTransport.RawResponse r) {
        return new String(r.body(), StandardCharsets.UTF_8);
    }

    @Test
    void onMacOsAChannelToIncusAsksForTheLargerSendBuffer() throws IOException {
        try (var mac = UnixSocketTransport.openChannel(true);
             var other = UnixSocketTransport.openChannel(false);
             var asked = java.nio.channels.SocketChannel.open(java.net.StandardProtocolFamily.UNIX);
             var plain = java.nio.channels.SocketChannel.open(java.net.StandardProtocolFamily.UNIX)) {
            asked.setOption(java.net.StandardSocketOptions.SO_SNDBUF, UnixSocketTransport.MAC_SEND_BUFFER);
            // The kernel reports the size it granted (Linux doubles it), so compare like with like.
            assertEquals(asked.getOption(java.net.StandardSocketOptions.SO_SNDBUF),
                    mac.getOption(java.net.StandardSocketOptions.SO_SNDBUF));
            assertEquals(plain.getOption(java.net.StandardSocketOptions.SO_SNDBUF),
                    other.getOption(java.net.StandardSocketOptions.SO_SNDBUF),
                    "off macOS the kernel's default send buffer is left alone");
        }
    }

    @Test
    void aResponseHeadCostsNoReadPerByte() throws IOException {
        var head = new StringBuilder("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n");
        for (int i = 0; i < 10; i++) head.append("X-Header-").append(i).append(": some value\r\n");
        var body = "{\"type\":\"sync\",\"status_code\":200,\"metadata\":[]}";
        var wire = head.append("Content-Length: ").append(body.length()).append("\r\n\r\n").append(body)
                .toString().getBytes(StandardCharsets.US_ASCII);
        var reads = new int[1];
        var raw = new ByteArrayInputStream(wire) {
            @Override
            public synchronized int read(byte[] b, int off, int len) {
                reads[0]++;
                return super.read(b, off, len);
            }
        };

        var resp = HttpResponseReader.read(UnixSocketTransport.socketInput(Channels.newChannel(raw)));

        assertEquals(body, new String(resp.body(), StandardCharsets.US_ASCII));
        assertTrue(reads[0] <= 2, "a " + wire.length + "-byte response should take a read or two, took " + reads[0]);
    }

    @Test
    void everyIncusSocketIsReadThroughTheReadAhead() throws IOException {
        // No socket counts its own reads, so the source says it: the one bare channel stream is
        // the one socketInput wraps.
        var dir = java.nio.file.Path.of("src/main/java/dev/incusspawn/incus");
        for (var file : new String[]{"UnixSocketTransport.java", "KeepAliveConnection.java"}) {
            var src = Files.readString(dir.resolve(file));
            long bare = src.lines().filter(l -> l.contains("Channels.newInputStream(")).count();
            long wrapped = src.lines().filter(l -> l.contains("new SocketInput(Channels.newInputStream(")).count();
            assertEquals(wrapped, bare, file + " reads a socket without its read-ahead");
        }
    }

    @Test
    @Timeout(10)
    void oneShotReadsEveryResponseFraming() throws IOException {
        for (var framing : LossyIncusServer.Framing.values()) {
            server.framing = framing;
            var resp = transport.request("GET", "/x", null, Map.of(), NO_BODY);
            assertEquals(200, resp.statusCode(), framing.name());
            assertTrue(text(resp).startsWith("{\"n\":"), framing + " body: " + text(resp));
        }
    }

    @Test
    @Timeout(10)
    void oneShotTimesOutAgainstASilentPeer() {
        server.fault = LossyIncusServer.Fault.SILENT_ON_ACCEPT;
        long start = System.nanoTime();
        var e = assertThrows(IOException.class,
                () -> transport.request("GET", "/x", null, Map.of(), NO_BODY));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(e.getMessage().contains("timed out"), e.getMessage());
        assertTrue(elapsedMs < 5000, "the watchdog must fire at its deadline (1s): " + elapsedMs + "ms");
    }

    @Test
    @Timeout(10)
    void anInterruptedCallerIsNotReportedAsATimeout() {
        server.fault = LossyIncusServer.Fault.SILENT_ON_ACCEPT;
        Thread.currentThread().interrupt(); // the channel closes on its first blocking call
        try {
            var e = assertThrows(InterruptedIOException.class,
                    () -> transport.request("GET", "/x", null, Map.of(), NO_BODY));
            assertInstanceOf(ClosedByInterruptException.class, e.getCause());
            assertFalse(e.getMessage().contains("timed out"), e.getMessage());
            assertTrue(e.getMessage().contains("/x"), e.getMessage());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @Timeout(10)
    void anInterruptedPooledCallerIsReportedLikeAOneShotOne() {
        server.fault = LossyIncusServer.Fault.SILENT_ON_ACCEPT;
        Thread.currentThread().interrupt();
        try {
            var e = assertThrows(InterruptedIOException.class,
                    () -> transport.requestPooled("GET", "/x", null, Map.of(), NO_BODY));
            assertInstanceOf(ClosedByInterruptException.class, e.getCause());
            assertTrue(e.getMessage().contains("/x"), e.getMessage());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    @Timeout(10)
    void oneShotTimesOutWhenThePeerStallsMidExchange() {
        server.fault = LossyIncusServer.Fault.STALL_AFTER_REQUEST;
        var e = assertThrows(IOException.class,
                () -> transport.request("GET", "/x", null, Map.of(), NO_BODY));
        assertTrue(e.getMessage().contains("timed out"), e.getMessage());
        assertEquals(1, server.requestCount("GET /x"), "the request reached the server before it stalled");
    }

    /** Sparse, so its size costs no disk; far larger than what a socket buffers. */
    private static java.nio.file.Path bodyFile(java.nio.file.Path dir, int pieces) throws IOException {
        var file = dir.resolve("body");
        try (var f = new java.io.RandomAccessFile(file.toFile(), "rw")) {
            f.setLength((long) pieces * LossyIncusServer.BODY_PIECE);
        }
        return file;
    }

    @Test
    @Timeout(30)
    void anUploadThatKeepsMovingOutlivesTheTimeout(@TempDir java.nio.file.Path dir) throws IOException {
        // A piece every 20 s against a 30 s timeout, each once the client has sent more since the last
        try (var timer = new MovedTimer()) {
            var renewals = new java.util.concurrent.atomic.AtomicInteger();
            server.beforeBodyPiece = left -> {
                // The last pieces may be in the socket's buffers already, with nothing more to send
                if (left <= 3 * LossyIncusServer.BODY_PIECE) return;
                // Not renewed is the failure: the time then runs out on the client
                timer.awaitSetSince(renewals.get());
                renewals.set(timer.advance(java.time.Duration.ofSeconds(20)));
            };
            var file = bodyFile(dir, 12);
            var slow = new UnixSocketTransport(server.socketPath(), 30, timer);
            var resp = slow.request("POST", "/upload", "application/octet-stream", Map.of(), file);
            assertEquals(200, resp.statusCode());
            assertTrue(renewals.get() > 3, "the upload must outlast the timeout to prove anything");
        }
    }

    @ParameterizedTest
    @EnumSource(value = LossyIncusServer.Fault.class, names = {"STALL_IN_BODY", "STALL_AFTER_REQUEST"})
    @Timeout(10)
    void anUploadThatStopsMovingTimesOut(LossyIncusServer.Fault fault, @TempDir java.nio.file.Path dir)
            throws IOException {
        server.fault = fault;
        var file = bodyFile(dir, 12);
        var e = assertThrows(IOException.class,
                () -> transport.request("POST", "/upload", "application/octet-stream", Map.of(), file));
        assertTrue(e.getMessage().contains("timed out"), e.getMessage());
    }

    @Test
    @Timeout(10)
    void rejectedWebSocketUpgradeFailsWithoutLeaking() {
        server.fault = LossyIncusServer.Fault.REJECT_UPGRADE;
        var e = assertThrows(IOException.class,
                () -> transport.openWebSocket("/1.0/operations/op1/websocket?secret=s1"));
        assertTrue(e.getMessage().contains("upgrade failed"), e.getMessage());
    }

    @Test
    @Timeout(10)
    void webSocketCloseIsCountedOnceWhenCalledTwice() throws IOException {
        var ws = transport.openWebSocket("/1.0/operations/op1/websocket?secret=s1");
        assertEquals(openBefore + 1, UnixSocketTransport.openConnectionCount());
        ws.close();
        ws.close(); // try-with-resources plus IncusApi's force-close both call it
        assertEquals(openBefore, UnixSocketTransport.openConnectionCount());
    }

    @Test
    @Timeout(10)
    void pooledRequestsShareOneConnection() throws IOException {
        for (int i = 0; i < 5; i++) {
            assertTrue(transport.requestPooled("GET", "/x", null, Map.of(), NO_BODY).isSuccess());
        }
        assertEquals(1, server.connectionsAccepted.get(), "sequential pooled calls must reuse one socket");
    }

    @Test
    @Timeout(10)
    void pooledRequestRetriesOnceWhenTheParkedConnectionWasDropped() throws IOException {
        server.fault = LossyIncusServer.Fault.DROP_AFTER_RESPONSE;
        transport.requestPooled("GET", "/first", null, Map.of(), NO_BODY); // parks a connection the server has closed
        var resp = transport.requestPooled("GET", "/second", null, Map.of(), NO_BODY);
        assertTrue(resp.isSuccess(), "a dropped idle connection must be recycled transparently");
        assertEquals(1, server.requestCount("GET /second"),
                "the stale attempt never reached the server, so the retry runs the request exactly once");
        assertEquals(2, server.connectionsAccepted.get());
    }

    @Test
    @Timeout(10)
    void pooledRequestTruncatedMidBodyIsNotRetried() {
        server.fault = LossyIncusServer.Fault.TRUNCATE_BODY;
        var e = assertThrows(IOException.class,
                () -> transport.requestPooled("POST", "/mutate", "application/json", Map.of(), "{}".getBytes()));
        assertTrue(e.getMessage().contains("truncated"), e.getMessage());
        assertEquals(1, server.requestCount("POST /mutate"),
                "a request that may have executed must not be replayed");
        assertEquals(0, ConnectionPool.global().idleCount(server.socketPath()), "a broken connection is never parked");
    }

    @Test
    @Timeout(10)
    void freshConnectionNonIdempotentRequestClosedBeforeResponseIsNotRetried() {
        server.fault = LossyIncusServer.Fault.CLOSE_BEFORE_RESPONSE;
        assertThrows(IOException.class,
                () -> transport.requestPooled("POST", "/mutate", "application/json", Map.of(), "{}".getBytes()));
        assertEquals(1, server.requestCount("POST /mutate"),
                "a non-idempotent request on a fresh socket that closed before responding must not be replayed");
        assertEquals(1, server.connectionsAccepted.get());
        assertEquals(0, ConnectionPool.global().idleCount(server.socketPath()));
    }

    @Test
    @Timeout(10)
    void aRequestThatCouldNotBeSentWholeIsRetriedOnce() throws IOException {
        server.fault = LossyIncusServer.Fault.CLOSE_FIRST_MID_REQUEST;
        var body = new byte[4 * 1024 * 1024]; // beyond any socket buffer, so the write itself fails
        var resp = transport.requestPooled("POST", "/mutate", "application/octet-stream", Map.of(), body);
        assertTrue(resp.isSuccess());
        assertEquals(1, server.requestCount("POST /mutate"), "the server received one whole request");
        assertEquals(2, server.connectionsAccepted.get());
    }

    @Test
    @Timeout(10)
    void aChangeSentWholeOnAReusedConnectionIsNotRetried() throws IOException {
        transport.requestPooled("GET", "/first", null, Map.of(), NO_BODY); // parks its connection
        server.fault = LossyIncusServer.Fault.CLOSE_BEFORE_RESPONSE;
        assertThrows(IOException.class,
                () -> transport.requestPooled("POST", "/mutate", "application/json", Map.of(), "{}".getBytes()));
        assertEquals(1, server.requestCount("POST /mutate"), "the server may have run it");
        assertEquals(1, server.connectionsAccepted.get(), "the parked connection was the one used");
    }

    @Test
    @Timeout(10)
    void aChangeDoesNotGoOutOnAParkedConnectionTheServerClosed() throws Exception {
        server.fault = LossyIncusServer.Fault.DROP_AFTER_RESPONSE;
        transport.requestPooled("GET", "/first", null, Map.of(), NO_BODY);
        Eventually.await("the server to close the parked connection", () -> server.connectionsEnded.get() == 1);
        var resp = transport.requestPooled("POST", "/mutate", "application/json", Map.of(), "{}".getBytes());
        assertTrue(resp.isSuccess());
        assertEquals(1, server.requestCount("POST /mutate"));
        assertEquals(2, server.connectionsAccepted.get());
    }

    @Test
    @Timeout(10)
    void changesShareOneConnectionWhileItStaysOpen() throws IOException {
        for (int i = 0; i < 3; i++) {
            assertTrue(transport.requestPooled("POST", "/mutate", "application/json", Map.of(), "{}".getBytes())
                    .isSuccess());
        }
        assertEquals(1, server.connectionsAccepted.get(), "the check must leave an open connection usable");
    }

    @Test
    @Timeout(10)
    void freshConnectionIdempotentGetClosedBeforeResponseStillRetriesOnce() {
        server.fault = LossyIncusServer.Fault.CLOSE_BEFORE_RESPONSE;
        assertThrows(IOException.class,
                () -> transport.requestPooled("GET", "/read", null, Map.of(), NO_BODY));
        assertEquals(2, server.requestCount("GET /read"),
                "an idempotent GET on a fresh socket still retries once");
        assertEquals(2, server.connectionsAccepted.get());
    }

    @Test
    @Timeout(10)
    void pooledRequestAgainstAStalledPeerTimesOutAndIsNotParked() {
        server.fault = LossyIncusServer.Fault.STALL_AFTER_REQUEST;
        var e = assertThrows(IOException.class,
                () -> transport.requestPooled("GET", "/x", null, Map.of(), NO_BODY));
        assertTrue(e.getMessage().contains("timed out"), e.getMessage());
        assertEquals(1, server.requestCount("GET /x"), "a timeout is not stale: no retry");
        assertEquals(0, ConnectionPool.global().idleCount(server.socketPath()));
    }

    // --- a response that ends early must fail, never read as a (smaller) success ---

    @FunctionalInterface
    interface Call { IncusTransport.RawResponse run(UnixSocketTransport t) throws IOException; }

    enum Path {
        ONE_SHOT(t -> t.request("GET", "/x", null, Map.of(), NO_BODY)),
        POOLED(t -> t.requestPooled("GET", "/x", null, Map.of(), NO_BODY));
        final Call call;
        Path(Call call) { this.call = call; }
    }

    private void assertFailsFast(Path path, LossyIncusServer.Fault fault) {
        server.fault = fault;
        var slow = new UnixSocketTransport(server.socketPath(), 5);
        long start = System.nanoTime();
        var e = assertThrows(IOException.class, () -> path.call.run(slow),
                fault + " on the " + path + " path must fail, not return a partial response");
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertFalse(e.getMessage().contains("timed out"),
                "EOF must be reported as EOF, not waited out until the watchdog: " + e.getMessage());
        assertTrue(elapsedMs < 2000, fault + " took " + elapsedMs + "ms");
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    @Timeout(10)
    void bodyCutShortFails(Path path) {
        assertFailsFast(path, LossyIncusServer.Fault.TRUNCATE_BODY);
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    @Timeout(10)
    void headersCutShortFail(Path path) {
        assertFailsFast(path, LossyIncusServer.Fault.TRUNCATE_HEADERS);
    }

    @ParameterizedTest
    @EnumSource(Path.class)
    @Timeout(10)
    void chunkedBodyCutShortFails(Path path) {
        assertFailsFast(path, LossyIncusServer.Fault.TRUNCATE_CHUNKED);
    }

    @Test
    @Timeout(10)
    void oneShotReportsAPeerThatClosedWithoutResponding() {
        server.fault = LossyIncusServer.Fault.CLOSE_BEFORE_RESPONSE;
        var e = assertThrows(IOException.class,
                () -> transport.request("GET", "/x", null, Map.of(), NO_BODY));
        assertTrue(e.getMessage().contains("closed"), e.getMessage());
    }

    // --- WebSocket handshake ---

    @Test
    @Timeout(10)
    void webSocketHandshakeTimesOutAgainstASilentPeer() {
        server.fault = LossyIncusServer.Fault.SILENT_ON_ACCEPT;
        long start = System.nanoTime();
        var e = assertThrows(IOException.class,
                () -> transport.openWebSocket("/1.0/operations/op1/websocket?secret=s1"));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(e.getMessage().contains("timed out"), e.getMessage());
        assertFalse(e.getMessage().contains("secret"), "the fd secret must not leak into the message: " + e.getMessage());
        assertTrue(elapsedMs < 5000, "the handshake must be bounded by the transport timeout (1s): " + elapsedMs + "ms");
    }

    @Test
    @Timeout(10)
    void webSocketHandshakeFailsWhenThePeerClosesWithoutAnswering() {
        // Before this was checked, EOF ended the header loop like a blank line would, and the
        // caller got a "connected" WebSocket on a dead socket -- an exec fd that read as
        // immediately closed, silently dropping that stream's output.
        server.fault = LossyIncusServer.Fault.CLOSE_BEFORE_RESPONSE;
        var e = assertThrows(IOException.class,
                () -> transport.openWebSocket("/1.0/operations/op1/websocket?secret=s1"));
        assertTrue(e.getMessage().contains("handshake"), e.getMessage());
    }
}
