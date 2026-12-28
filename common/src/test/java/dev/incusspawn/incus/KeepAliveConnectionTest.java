package dev.incusspawn.incus;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Isolation tests for the keep-alive connection + pool against a fake HTTP/1.1 server on a
 * Unix socket — no Incus required. Verifies reuse (one socket for sequential requests), pool
 * park/borrow, stale-connection detection, and overflow beyond the retention cap.
 */
class KeepAliveConnectionTest {

    private Path dir;
    private Path sock;
    private ServerSocketChannel server;
    private final AtomicInteger connectionsAccepted = new AtomicInteger();
    private final AtomicInteger requestsHandled = new AtomicInteger();
    private volatile int closeAfterRequests = Integer.MAX_VALUE;
    private volatile boolean corruptResponse = false;
    private volatile boolean stallResponses = false;
    private volatile boolean answerAhead = false;
    private volatile boolean neverRead = false;
    private final CountDownLatch stopped = new CountDownLatch(1);

    @BeforeEach
    void start() throws IOException {
        dir = Files.createTempDirectory("kac");
        sock = dir.resolve("s.sock");
        server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        server.bind(UnixDomainSocketAddress.of(sock.toString()));
        Thread.ofVirtual().start(this::acceptLoop);
    }

    @AfterEach
    void stop() throws IOException {
        stopped.countDown();
        try { server.close(); } catch (IOException ignored) {}
        Files.deleteIfExists(sock);
        Files.deleteIfExists(dir);
    }

    private void acceptLoop() {
        while (server.isOpen()) {
            try {
                var conn = server.accept();
                connectionsAccepted.incrementAndGet();
                Thread.ofVirtual().start(() -> handle(conn));
            } catch (IOException e) {
                return;
            }
        }
    }

    private void handle(SocketChannel conn) {
        try (conn) {
            if (neverRead) {
                // A peer that stopped reading: the client's write blocks once the socket buffer is full.
                stopped.await();
                return;
            }
            var in = Channels.newInputStream(conn);
            var out = Channels.newOutputStream(conn);
            int handled = 0;
            while (handled < closeAfterRequests) {
                var reqLine = readLine(in);
                if (reqLine == null) return; // client closed
                int cl = 0;
                String h;
                while (!(h = readLine(in)).isEmpty()) {
                    if (h.toLowerCase().startsWith("content-length:")) {
                        cl = Integer.parseInt(h.substring(15).trim());
                    }
                }
                if (cl > 0) in.readNBytes(cl);
                handled++;
                requestsHandled.incrementAndGet();
                if (stallResponses) {
                    // Read the request, never answer: a vsock tunnel that stalled mid-exchange.
                    in.transferTo(OutputStream.nullOutputStream());
                    return;
                }
                String resp;
                if (corruptResponse) {
                    // Non-numeric Content-Length → NumberFormatException while parsing.
                    resp = "HTTP/1.1 200 OK\r\nContent-Length: not-a-number\r\n\r\n";
                } else {
                    var bodyStr = "{\"n\":" + handled + "}";
                    resp = "HTTP/1.1 200 OK\r\nContent-Length: " + bodyStr.length() + "\r\n\r\n" + bodyStr;
                }
                if (answerAhead) {
                    // The next request's answer too, in the same write: whatever the client reads
                    // ahead of the first response must still be there for the second.
                    var next = "{\"n\":" + (handled + 1) + "}";
                    resp += "HTTP/1.1 200 OK\r\nContent-Length: " + next.length() + "\r\n\r\n" + next;
                    handled++;
                }
                out.write(resp.getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }
        } catch (IOException | InterruptedException ignored) {
        }
    }

    private static String readLine(InputStream in) throws IOException {
        var sb = new StringBuilder();
        int c = in.read();
        if (c == -1) return null;
        while (c != -1 && c != '\n') {
            if (c != '\r') sb.append((char) c);
            c = in.read();
        }
        return sb.toString();
    }

    @Test
    @Timeout(10)
    void sequentialRequestsReuseOneSocket() throws IOException {
        var conn = KeepAliveConnection.open(sock.toString());
        var r1 = conn.execute("GET", "/1.0", null, Map.of(), new byte[0], 5);
        var r2 = conn.execute("GET", "/1.0", null, Map.of(), new byte[0], 5);
        conn.close();
        assertTrue(r1.isSuccess());
        assertTrue(r2.isSuccess());
        assertEquals(1, connectionsAccepted.get(), "both requests must ride one socket");
        assertEquals(2, requestsHandled.get());
    }

    @Test
    @Timeout(10)
    void bytesReadAheadOfOneResponseServeTheNext() throws IOException {
        answerAhead = true;
        var conn = KeepAliveConnection.open(sock.toString());
        var r1 = conn.execute("GET", "/1.0", null, Map.of(), new byte[0], 5);
        var r2 = conn.execute("GET", "/1.0", null, Map.of(), new byte[0], 5);
        conn.close();
        assertEquals("{\"n\":1}", new String(r1.body(), StandardCharsets.US_ASCII));
        assertEquals("{\"n\":2}", new String(r2.body(), StandardCharsets.US_ASCII));
    }

    @Test
    @Timeout(10)
    void poolParksAndReturnsSameConnection() throws IOException {
        var pool = new ConnectionPool();
        var conn = KeepAliveConnection.open(sock.toString());
        conn.execute("GET", "/1.0", null, Map.of(), new byte[0], 5);
        pool.release(conn);
        assertEquals(1, pool.idleCount(sock.toString()));

        var borrowed = pool.borrow(sock.toString());
        assertSame(conn, borrowed, "a warm connection should be reused");
        assertEquals(0, pool.idleCount(sock.toString()));
        borrowed.execute("GET", "/1.0", null, Map.of(), new byte[0], 5);
        borrowed.close();
        assertEquals(1, connectionsAccepted.get(), "reuse must not open a second socket");
    }

    @Test
    @Timeout(10)
    void serverClosedConnectionIsDetectedAsStale() throws IOException {
        closeAfterRequests = 1; // server hangs up after the first response
        var conn = KeepAliveConnection.open(sock.toString());
        assertTrue(conn.execute("GET", "/1.0", null, Map.of(), new byte[0], 5).isSuccess());
        assertThrows(KeepAliveConnection.StaleConnectionException.class,
                () -> conn.execute("GET", "/1.0", null, Map.of(), new byte[0], 5),
                "a server-closed connection must surface as stale, not a generic error");
        assertEquals(KeepAliveConnection.State.DEAD, conn.state());
        conn.close();
    }

    @Test
    @Timeout(10)
    void watchdogClosesAStalledChannelOnDeadline() throws IOException {
        stallResponses = true;
        var conn = KeepAliveConnection.open(sock.toString());
        long start = System.nanoTime();
        var e = assertThrows(IOException.class,
                () -> conn.execute("GET", "/1.0", null, Map.of(), new byte[0], 1));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertFalse(e instanceof KeepAliveConnection.StaleConnectionException,
                "the request reached the server, so a timeout must not be retried as stale");
        assertTrue(e.getMessage().contains("timed out"), e.getMessage());
        assertTrue(elapsedMs < 5000, "the watchdog must fire at its deadline (1s): " + elapsedMs + "ms");
        assertEquals(KeepAliveConnection.State.DEAD, conn.state());
        conn.close();
    }

    @Test
    @Timeout(10)
    void aWriteTheWatchdogCutShortIsATimeoutNotStale() throws IOException {
        neverRead = true;
        var conn = KeepAliveConnection.open(sock.toString());
        var body = new byte[16 * 1024 * 1024]; // far beyond any socket buffer
        var e = assertThrows(IOException.class,
                () -> conn.execute("POST", "/1.0", "application/octet-stream", Map.of(), body, 1));
        assertFalse(e instanceof KeepAliveConnection.StaleConnectionException,
                "the deadline passed, so a retry on a fresh connection would only double the wait");
        assertTrue(e.getMessage().contains("timed out"), e.getMessage());
        assertEquals(KeepAliveConnection.State.DEAD, conn.state());
        conn.close();
    }

    @Test
    @Timeout(10)
    void anInterruptedWriteIsNotStale() throws IOException {
        var conn = KeepAliveConnection.open(sock.toString());
        Thread.currentThread().interrupt();
        try {
            assertThrows(ClosedByInterruptException.class,
                    () -> conn.execute("GET", "/1.0", null, Map.of(), new byte[0], 5),
                    "an interrupt is the caller's, never a stale connection to retry");
        } finally {
            Thread.interrupted();
        }
        assertEquals(KeepAliveConnection.State.DEAD, conn.state());
        conn.close();
    }

    @Test
    @Timeout(10)
    void corruptResponseMarksConnectionDead() throws IOException {
        corruptResponse = true;
        var conn = KeepAliveConnection.open(sock.toString());
        assertThrows(IOException.class,
                () -> conn.execute("GET", "/1.0", null, Map.of(), new byte[0], 5),
                "a parse error must surface as an I/O failure, which callers handle");
        assertEquals(KeepAliveConnection.State.DEAD, conn.state(),
                "a connection that failed to parse a response must be marked DEAD, not reused");
        conn.close();
    }

    @Test
    @Timeout(10)
    void releaseReclaimsSlotsFromDeadParkedConnections() throws IOException {
        var pool = new ConnectionPool();
        var parked = new KeepAliveConnection[ConnectionPool.MAX_IDLE];
        for (int i = 0; i < parked.length; i++) {
            parked[i] = KeepAliveConnection.open(sock.toString());
            pool.release(parked[i]); // fills the pool to the cap
        }
        for (var c : parked) c.close(); // they die while parked (server closed them, etc.)

        var fresh = KeepAliveConnection.open(sock.toString());
        pool.release(fresh);
        assertEquals(1, pool.idleCount(sock.toString()),
                "dead parked connections must be pruned so a healthy release is retained");
        assertNotEquals(KeepAliveConnection.State.DEAD, fresh.state(),
                "the fresh healthy connection must be parked, not dropped");
        fresh.close();
    }

    @Test
    @Timeout(10)
    void overflowBeyondCapIsClosedNotHoarded() throws IOException {
        var pool = new ConnectionPool();
        var conns = new KeepAliveConnection[ConnectionPool.MAX_IDLE + 1];
        for (int i = 0; i < conns.length; i++) {
            conns[i] = KeepAliveConnection.open(sock.toString());
            pool.release(conns[i]);
        }
        assertEquals(ConnectionPool.MAX_IDLE, pool.idleCount(sock.toString()),
                "pool must retain at most MAX_IDLE");
        assertEquals(KeepAliveConnection.State.DEAD, conns[conns.length - 1].state(),
                "the overflow connection must be closed");
        for (var c : conns) c.close();
    }

    // On Linux, a blocking AF_UNIX connect waits when the listen backlog is full (BSD returns ECONNREFUSED).
    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    @Timeout(10)
    void openTimesOutWhenConnectBlocksOnFullBacklog() throws IOException {
        var wedgedSock = dir.resolve("wedged.sock");
        var addr = UnixDomainSocketAddress.of(wedgedSock.toString());
        var fillers = new java.util.ArrayList<SocketChannel>();
        try (var wedged = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            wedged.bind(addr, 1);
            // Fill the unaccepted listen queue using non-blocking sockets until connect refuses/blocks.
            for (int i = 0; i < 64; i++) {
                var filler = SocketChannel.open(StandardProtocolFamily.UNIX);
                filler.configureBlocking(false);
                try {
                    if (!filler.connect(addr)) {
                        filler.close();
                        break;
                    }
                    fillers.add(filler);
                } catch (IOException e) {
                    filler.close();
                    break;
                }
            }
            ConnectionPool.global().closeIdle(); // or one parked by another test is reaped mid-count
            int openBefore = UnixSocketTransport.openConnectionCount();
            var ex = assertThrows(IOException.class,
                    () -> KeepAliveConnection.open(wedgedSock.toString(), 1),
                    "a wedged connect must be aborted by the watchdog rather than hanging");
            assertTrue(ex.getMessage().contains("timed out"),
                    "timeout must be reported clearly: " + ex.getMessage());
            assertEquals(openBefore, UnixSocketTransport.openConnectionCount(),
                    "failed open must not leak connection accounting");
        } finally {
            for (var f : fillers) {
                try { f.close(); } catch (IOException ignored) {}
            }
            Files.deleteIfExists(wedgedSock);
        }
    }
}
