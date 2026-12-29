package dev.incusspawn.incus;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

/**
 * Unix-socket-based transport for the Incus REST API: the daemon's socket on Linux, the VM's
 * vsock relay socket on macOS.
 * Reuses keep-alive connections via {@link ConnectionPool#global()} for {@link #requestPooled},
 * and opens a fresh Unix domain socket connection for one-shot requests and WebSockets.
 */
class UnixSocketTransport implements IncusTransport {

    /** Where this machine's Incus daemon listens. Only a test that wants the real one names this. */
    static final List<String> MACHINE_SOCKETS = List.of(
            "/run/incus/unix.socket",
            "/var/lib/incus/unix.socket"
    );

    /**
     * The sockets isx looks for a daemon at: none in a test JVM or a process it starts, where
     * surefire sets the variable, so no unit test reaches the machine's Incus (#3864). The native
     * image initializes this class at build time and never reads the variable; a JVM isx run with
     * it finds no Incus, and nothing else changes.
     */
    static final List<String> SOCKET_CANDIDATES =
            System.getenv("ISX_TEST_ISOLATED") == null ? MACHINE_SOCKETS : List.of();

    static final int DEFAULT_TIMEOUT_SECONDS = 30;

    private static final int WS_BINARY = 0x2;
    private static final int WS_CLOSE  = 0x8;
    private static final int WS_PING   = 0x9;
    private static final int WS_PONG   = 0xA;
    // A close frame's status, 1000: Incus 7.7 takes a stdin socket ending with any other, an empty
    // close frame's 1005 included, as truncated input and sends the command SIGPIPE.
    private static final byte[] NORMAL_CLOSURE = {0x03, (byte) 0xE8};
    // WebSocket masking is not a security mechanism (RFC 6455 §10.3 — it prevents
    // proxy confusion, not attacks). ThreadLocalRandom is sufficient and avoids
    // the GraalVM native-image issue with SecureRandom static fields captured at
    // build time.

    static final String INCUS_TIMEOUT_HINT =
            "the Incus daemon may be unreachable; 'isx doctor' looks for the cause";

    private final String socketPath;
    private final UnixDomainSocketAddress socketAddress;
    private final int timeoutSeconds;
    // What a timeout most likely means, for its message: not every peer is the Incus daemon.
    private final String timeoutHint;
    /** What an upload's timeout runs on: {@link TransportTimer}, or one a test moves (#3788). */
    private final ScheduledExecutorService uploadTimer;

    // Diagnostics: track how many transport connections are open at once. This counts every one:
    // one-shot requests, WebSockets, and ConnectionPool's keep-alive connections, whether in use
    // or parked (KeepAliveConnection counts itself here; the pool keeps no count of its own). On
    // macOS each one is a vsock stream held by the launcher's relay until either side closes it.
    // A climbing high-water mark is the signature of streams leaking, so this is the cheapest way
    // to see them accumulate.
    private static final java.util.concurrent.atomic.AtomicInteger OPEN_CONNECTIONS =
            new java.util.concurrent.atomic.AtomicInteger();
    private static volatile int peakConnections = 0;

    // Per-process safety valve: cap how many connections one isx invocation holds open
    // at once, so a runaway fan-out can't pile streams onto what serves them. This bounds a
    // single process only; it cannot limit aggregate consumption across the many
    // concurrent/short-lived isx processes a script spawns. Acquisition is fail-open after a
    // timeout so it can never deadlock or wedge a legitimate burst.
    //
    // The value is the platform's (#2527). On macOS every connection is a vsock stream through
    // the launcher's relay, which holds at most 192 guest connections for all its relays
    // (GuestRoom), whichever process opened them. 150 is Sanne's choice from the Mac measurement
    // (96 and 128 both read 31 guests in 3.9 s, against 7.1 s at 48): one process stays under the
    // room, two fan-outs at once can fill it, and the next connection then waits in the launcher.
    // On Linux the socket is incusd's own and nothing sits between: the cap only stops a runaway
    // from taking the descriptors, and 256 leaves most of the 1024 a process's soft limit
    // commonly allows. It gives 62 concurrent execs (36 on macOS), so the overview reads 62
    // instances at once.
    // A Linux isx reaches an appliance's socket only in the appliance tests, through
    // isx-vsock-bridge, which bounds its guest connections only when told to (--most).
    private static final int MAX_CONCURRENT_CONNECTIONS = dev.incusspawn.Platform.isMacOS() ? 150 : 256;
    private static final long PERMIT_TIMEOUT_MS = 10_000;
    private static final java.util.concurrent.Semaphore CONNECTION_PERMITS =
            new java.util.concurrent.Semaphore(MAX_CONCURRENT_CONNECTIONS);

    // On macOS only the sender's send buffer bounds a Unix stream socket, and it defaults to
    // 8 KiB, so the launcher's relay read an upload from isx in pieces of 8 KiB. At 64 KiB it
    // spent 16% less CPU per GiB isx uploaded, at the same rate through Incus (#3181); 256 KiB measured
    // no better. Linux's default is larger already and is left alone.
    /** The send buffer isx asks for on its Unix-socket channels to Incus on macOS. */
    static final int MAC_SEND_BUFFER = 64 * 1024;

    /** Opens an unconnected channel to the Incus socket, with this platform's send buffer. */
    static SocketChannel openChannel() throws IOException {
        return openChannel(dev.incusspawn.Platform.isMacOS());
    }

    static SocketChannel openChannel(boolean mac) throws IOException {
        var channel = SocketChannel.open(StandardProtocolFamily.UNIX);
        if (mac) {
            try {
                channel.setOption(java.net.StandardSocketOptions.SO_SNDBUF, MAC_SEND_BUFFER);
            } catch (IOException | UnsupportedOperationException ignored) {
                // A size the kernel refuses (kern.ipc.maxsockbuf) leaves the default, which works.
            }
        }
        return channel;
    }

    // The cap stopped being "well above any single operation's need" once one operation became
    // an exec in every running instance (#2527): unadmitted, a fan-out's execs take every permit
    // with their sockets, and a finished command's /wait then waits for one past the 5 s Incus
    // keeps a finished operation. So a bounded exec is admitted first, and only as many run at
    // once as fit beside the pool's idle connections, each with all of its connections. A bounded
    // capture (IncusApi.execCaptureWithin), one read on the start path, is not admitted.
    //
    // An exec opens its sockets at once and closes stdin as soon as it is connected (#2626), and its
    // /wait comes after that, so it holds at most four at a time; within a probe batch the batch's
    // one operation subscription replaces the /wait, which comes back only if that subscription is
    // lost or the command was killed.
    /**
     * The connections one exec holds at most: control, stdout and stderr, and either stdin's
     * handshake or its {@code /wait}.
     */
    static final int EXEC_CONNECTIONS = 4;
    /** The connections that are no exec's: a probe batch's operation subscription. */
    static final int BATCH_CONNECTIONS = 1;
    /** How many admitted execs one process runs at once, each with every connection it needs. */
    static final int CONCURRENT_EXECS =
            (MAX_CONCURRENT_CONNECTIONS - ConnectionPool.MAX_IDLE - BATCH_CONNECTIONS) / EXEC_CONNECTIONS;

    // How long this thread has waited for permits, in total: an exec reads it before and after,
    // so a lost operation says whether starvation lost it.
    private static final ThreadLocal<long[]> PERMIT_WAIT = ThreadLocal.withInitial(() -> new long[1]);

    // Monotonic count of connections ever opened this process — the churn metric. With the
    // keep-alive pool, many sequential request-path calls should open only a handful of
    // connections instead of one each.
    private static final java.util.concurrent.atomic.AtomicLong TOTAL_OPENED =
            new java.util.concurrent.atomic.AtomicLong();

    /** Number of transport connections currently open. */
    static int openConnectionCount() { return OPEN_CONNECTIONS.get(); }

    /** Highest number of simultaneously-open connections seen this process. */
    static int peakConnectionCount() { return peakConnections; }

    /** Total connections opened this process (monotonic) — reuse keeps this low. */
    static long openedConnectionCount() { return TOTAL_OPENED.get(); }

    /** The connection cap of this process. */
    static int connectionCap() { return MAX_CONCURRENT_CONNECTIONS; }

    /** Nanoseconds this thread has spent waiting for a connection permit, ever. */
    static long permitWaitNanos() { return PERMIT_WAIT.get()[0]; }

    /**
     * Record a newly-opened connection and try to claim a concurrency permit.
     * @return true if a permit was acquired (must be passed to {@link #connectionClosed}).
     *         A false return means we proceeded without throttling (fail-open).
     */
    static boolean connectionOpened() {
        boolean permit = CONNECTION_PERMITS.tryAcquire();
        if (!permit) {
            long start = System.nanoTime();
            try {
                permit = CONNECTION_PERMITS.tryAcquire(PERMIT_TIMEOUT_MS,
                        java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                permit = false;
            }
            PERMIT_WAIT.get()[0] += System.nanoTime() - start;
        }
        TOTAL_OPENED.incrementAndGet();
        int now = OPEN_CONNECTIONS.incrementAndGet();
        // Benign race on the compare/store — this is a diagnostic counter, not a lock.
        if (now > peakConnections) peakConnections = now;
        return permit;
    }

    static void connectionClosed(boolean permit) {
        OPEN_CONNECTIONS.decrementAndGet();
        if (permit) CONNECTION_PERMITS.release();
    }

    UnixSocketTransport(String socketPath) {
        this(socketPath, DEFAULT_TIMEOUT_SECONDS);
    }

    UnixSocketTransport(String socketPath, int timeoutSeconds) {
        this(socketPath, timeoutSeconds, INCUS_TIMEOUT_HINT);
    }

    UnixSocketTransport(String socketPath, int timeoutSeconds, String timeoutHint) {
        this(socketPath, timeoutSeconds, timeoutHint, null);
    }

    /** With the timer an upload's timeout runs on, for a test that moves it. */
    UnixSocketTransport(String socketPath, int timeoutSeconds, ScheduledExecutorService uploadTimer) {
        this(socketPath, timeoutSeconds, INCUS_TIMEOUT_HINT, uploadTimer);
    }

    private UnixSocketTransport(String socketPath, int timeoutSeconds, String timeoutHint,
                                ScheduledExecutorService uploadTimer) {
        this.socketPath = socketPath;
        this.socketAddress = UnixDomainSocketAddress.of(socketPath);
        this.timeoutSeconds = timeoutSeconds;
        this.timeoutHint = timeoutHint;
        this.uploadTimer = uploadTimer;
    }

    @Override
    public RawResponse request(String method, String path,
                               String contentType, Map<String, String> extraHeaders,
                               byte[] bodyBytes) throws IOException {
        return request(method, path, contentType, extraHeaders, bodyBytes, timeoutSeconds);
    }

    @Override
    public RawResponse requestPooled(String method, String path,
                                     String contentType, Map<String, String> extraHeaders,
                                     byte[] body) throws IOException {
        return requestPooled(method, path, contentType, extraHeaders, body, timeoutSeconds);
    }

    @Override
    public RawResponse requestPooled(String method, String path,
                                     String contentType, Map<String, String> extraHeaders,
                                     byte[] body, int requestTimeout) throws IOException {
        boolean read = "GET".equals(method) || "HEAD".equals(method);
        return requestPooled(method, path, contentType, extraHeaders, body, requestTimeout, read);
    }

    @Override
    public RawResponse requestReplayable(String method, String path,
                                         String contentType, Map<String, String> extraHeaders,
                                         byte[] body) throws IOException {
        return requestPooled(method, path, contentType, extraHeaders, body, timeoutSeconds, true);
    }

    private RawResponse requestPooled(String method, String path,
                                      String contentType, Map<String, String> extraHeaders,
                                      byte[] body, int requestTimeout, boolean mayRunTwice) throws IOException {
        try {
            return requestPooledOnce(method, path, contentType, extraHeaders, body, requestTimeout, mayRunTwice);
        } catch (ClosedByInterruptException e) {
            // The same report as the one-shot path's, never a bare exception without a message.
            throw interrupted(path, e);
        }
    }

    private RawResponse requestPooledOnce(String method, String path,
                                          String contentType, Map<String, String> extraHeaders,
                                          byte[] body, int requestTimeout,
                                          boolean mayRunTwice) throws IOException {
        var pool = ConnectionPool.global();
        var conn = pool.borrow(socketPath);
        // A change is not sent again once it was sent whole, so it must not go out on a connection
        // Incus closed while it was idle. What may run twice is simply retried, and skips the check.
        while (conn != null && !mayRunTwice && !conn.stillOpen()) {
            conn.close();
            conn = pool.borrow(socketPath);
        }
        boolean reused = conn != null;
        if (conn == null) conn = KeepAliveConnection.open(socketPath, requestTimeout);
        try {
            var resp = conn.execute(method, path, contentType, extraHeaders, body, requestTimeout);
            pool.release(conn); // park warm, or close if full/unhealthy
            return resp;
        } catch (KeepAliveConnection.StaleConnectionException stale) {
            conn.close();
            // A request sent whole may have run before the connection closed (a daemon restart, a
            // tunnel drop), so only one that may run twice is then sent again.
            if (stale.sentWhole() && !mayRunTwice) {
                throw stale;
            }
            // Expected keep-alive hygiene: diagnoseable in the file log, never surfaced to the
            // user or the TUI (only a failed rollover of that log warns).
            dev.incusspawn.ClientLog.debug("recycled stale pooled connection ("
                    + (reused ? "reused" : "fresh") + ") for " + method + " " + path
                    + ": " + stale.getMessage());
            var fresh = KeepAliveConnection.open(socketPath, requestTimeout);
            try {
                var resp = fresh.execute(method, path, contentType, extraHeaders, body, requestTimeout);
                pool.release(fresh);
                return resp;
            } catch (IOException | RuntimeException e) {
                fresh.close();
                throw e;
            }
        } catch (IOException | RuntimeException e) {
            // Anything else may have executed (or is a real failure) — do not retry; surface it.
            // Include RuntimeException (e.g. a parse error) so the connection is always closed
            // and its accounting/permit released rather than leaked.
            conn.close();
            throw e;
        }
    }

    @Override
    public RawResponse request(String method, String path,
                               String contentType, Map<String, String> extraHeaders,
                               byte[] bodyBytes, int requestTimeout) throws IOException {
        // Acquire permit before connect so saturated bursts never park silent sockets against incusd
        boolean permit = connectionOpened();
        try (var channel = openChannel()) {
            var watchdog = startWatchdog(channel, requestTimeout);
            try {
                channel.connect(socketAddress);
                var out = Channels.newOutputStream(channel);
                var in  = socketInput(channel);
                writeRequest(out, method, path, contentType, extraHeaders, bodyBytes);
                // Do NOT shutdownOutput() — Incus cancels the request context on half-close.
                // Connection: close makes the server close its end after the response, which
                // causes readAllBytes() / readNBytes() to see EOF naturally.
                return readResponse(in);
            } catch (ClosedChannelException e) {
                throw closedFailure(e, !watchdog.cancel(), path, requestTimeout);
            } finally {
                watchdog.cancel();
            }
        } finally {
            connectionClosed(permit);
        }
    }

    @Override
    public RawResponse request(String method, String path,
                               String contentType, Map<String, String> extraHeaders,
                               Path bodyFile) throws IOException {
        boolean permit = connectionOpened();
        try (var channel = openChannel()) {
            var watchdog = new Watchdog(channel, timeoutSeconds, uploadTimer != null ? uploadTimer : TransportTimer.shared());
            try {
                channel.connect(socketAddress);
                var out = Channels.newOutputStream(channel);
                var in  = socketInput(channel);
                writeRequestFromFile(channel, out, watchdog, method, path, contentType, extraHeaders, bodyFile);
                return readResponse(in);
            } catch (ClosedChannelException e) {
                if (!watchdog.cancel()) {
                    throw new IOException("Request timed out: Incus took no more of the upload, or did not"
                            + " answer it, for " + timeoutSeconds + "s (" + path + ") — " + timeoutHint, e);
                }
                throw closedFailure(e, false, path, timeoutSeconds);
            } finally {
                watchdog.cancel();
            }
        } finally {
            connectionClosed(permit);
        }
    }

    private static String stripQuery(String wsPath) {
        int q = wsPath.indexOf('?');
        return q < 0 ? wsPath : wsPath.substring(0, q);
    }

    @Override
    public WsConnection openWebSocket(String wsPath) throws IOException {
        boolean permit = connectionOpened();
        SocketChannel channel = null;
        Watchdog watchdog = null;
        try {
            channel = openChannel();
            // Bound the connect + handshake like any request: a wedged tunnel accepts and then says
            // nothing. Only the setup is bounded -- the open socket's reads are not (see UnixWsConnection).
            watchdog = startWatchdog(channel, timeoutSeconds);
            channel.connect(socketAddress);
            var out = Channels.newOutputStream(channel);
            var in  = socketInput(channel);
            wsHandshake(out, in, wsPath);
            if (!watchdog.cancel()) throw timeoutException(stripQuery(wsPath), timeoutSeconds);
            return new UnixWsConnection(channel, out, in, permit);
        } catch (ClosedChannelException e) {
            boolean cancelledBeforeTimeout = watchdog != null && watchdog.cancel();
            if (channel != null) try { channel.close(); } catch (IOException ignored) {}
            connectionClosed(permit);
            // The fd secret is a credential for this operation: keep it out of error messages.
            throw closedFailure(e, !cancelledBeforeTimeout, stripQuery(wsPath), timeoutSeconds);
        } catch (IOException | RuntimeException | Error e) {
            if (watchdog != null) watchdog.cancel();
            if (channel != null) try { channel.close(); } catch (IOException ignored) {}
            connectionClosed(permit);
            throw e;
        }
    }

    static void writeHttpFrame(OutputStream out, String header, byte[] bodyBytes) throws IOException {
        var headerBytes = header.getBytes(StandardCharsets.US_ASCII);
        if (bodyBytes.length == 0) {
            out.write(headerBytes);
        } else if (bodyBytes.length <= 16 * 1024) {
            var combined = new byte[headerBytes.length + bodyBytes.length];
            System.arraycopy(headerBytes, 0, combined, 0, headerBytes.length);
            System.arraycopy(bodyBytes, 0, combined, headerBytes.length, bodyBytes.length);
            out.write(combined);
        } else {
            out.write(headerBytes);
            out.write(bodyBytes);
        }
        out.flush();
    }

    private void writeRequest(OutputStream out, String method, String path,
                              String contentType, Map<String, String> extraHeaders,
                              byte[] bodyBytes) throws IOException {
        var header = new StringBuilder(128 + path.length());
        header.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
        header.append("Host: localhost\r\n");
        header.append("Accept: application/json\r\n");
        header.append("Connection: close\r\n");
        if (bodyBytes.length > 0 || !extraHeaders.isEmpty()) {
            header.append("Content-Type: ").append(contentType).append("\r\n");
        }
        for (var entry : extraHeaders.entrySet()) {
            header.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
        }
        header.append("Content-Length: ").append(bodyBytes.length).append("\r\n\r\n");
        writeHttpFrame(out, header.toString(), bodyBytes);
    }

    /**
     * How much of a file is sent between two renewals of the request's deadline. A daemon that
     * takes less than this within the timeout is given up on, so it is small beside any usable rate.
     */
    private static final long UPLOAD_CHUNK = 1024 * 1024;

    /**
     * Streams the file, renewing {@code watchdog} after each chunk: an upload's time depends on its
     * size and the host's speed, so only one that stops moving has failed (#3623). The last renewal
     * leaves the daemon the whole timeout to answer.
     */
    private void writeRequestFromFile(SocketChannel channel, OutputStream out, Watchdog watchdog,
                                      String method, String path,
                                      String contentType, Map<String, String> extraHeaders,
                                      Path bodyFile) throws IOException {
        try (var file = FileChannel.open(bodyFile, StandardOpenOption.READ)) {
            long fileSize = file.size();
            out.write(uploadHead(method, path, contentType, extraHeaders, fileSize));
            long sent = 0;
            while (sent < fileSize) {
                long n = file.transferTo(sent, Math.min(UPLOAD_CHUNK, fileSize - sent), channel);
                if (n > 0) {
                    sent += n;
                    watchdog.renew();
                } else if (file.size() <= sent) {
                    throw new IOException(bodyFile + " became shorter while it was being uploaded");
                }
            }
        }
    }

    private static byte[] uploadHead(String method, String path, String contentType,
                                     Map<String, String> extraHeaders, long fileSize) {
        var header = new StringBuilder();
        header.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
        header.append("Host: localhost\r\n");
        header.append("Accept: application/json\r\n");
        header.append("Connection: close\r\n");
        header.append("Content-Type: ").append(contentType).append("\r\n");
        for (var entry : extraHeaders.entrySet()) {
            header.append(entry.getKey()).append(": ").append(entry.getValue()).append("\r\n");
        }
        header.append("Content-Length: ").append(fileSize).append("\r\n");
        header.append("\r\n");
        return header.toString().getBytes(StandardCharsets.US_ASCII);
    }

    private static RawResponse readResponse(InputStream in) throws IOException {
        var resp = HttpResponseReader.read(in);
        return new RawResponse(resp.statusCode(), resp.body(), resp.etag());
    }

    /** Send HTTP Upgrade request and require a 101 response. */
    private static void wsHandshake(OutputStream out, InputStream in, String wsPath) throws IOException {
        var keyBytes = new byte[16];
        ThreadLocalRandom.current().nextBytes(keyBytes);
        var key = Base64.getEncoder().encodeToString(keyBytes);
        var req = "GET " + wsPath + " HTTP/1.1\r\n" +
                  "Host: localhost\r\n" +
                  "Upgrade: websocket\r\n" +
                  "Connection: Upgrade\r\n" +
                  "Sec-WebSocket-Key: " + key + "\r\n" +
                  "Sec-WebSocket-Version: 13\r\n\r\n";
        out.write(req.getBytes(StandardCharsets.US_ASCII));
        out.flush();
        HttpResponseReader.Head head;
        try {
            head = HttpResponseReader.readHead(in);
        } catch (java.io.EOFException e) {
            // Without this, a peer that hung up mid-handshake yielded a "connected" socket that
            // read as closed at once -- an exec fd whose output silently came back empty.
            throw new IOException("WebSocket handshake failed: " + e.getMessage(), e);
        }
        if (head.statusCode() != 101) {
            throw new IOException("WebSocket upgrade failed: HTTP " + head.statusCode());
        }
    }

    /** One data frame as received: payload plus the FIN bit that ends a fragmented message. */
    record WsFrame(boolean fin, byte[] payload) {}

    /** Control frames seen while reading data frames. */
    @FunctionalInterface
    interface ControlFrames {
        /** Answer a server PING with a PONG echoing its payload (RFC 6455 §5.5.3). */
        void ping(byte[] payload) throws IOException;
        /** A PONG arrived, answering one of our pings: the peer is still there. */
        default void pong() {}
    }

    /**
     * Read the next data frame from the server (unmasked), passing any PING or PONG met along
     * the way to {@code control}. Returns null on close frame or EOF.
     */
    // Package-private for testing
    static WsFrame wsReadFrame(InputStream in, ControlFrames control) throws IOException {
        while (true) {
            int b0 = in.read();
            if (b0 == -1) return null; // EOF between frames: the stream ended
            boolean fin = (b0 & 0x80) != 0;
            int opcode = b0 & 0x0F;

            // From here on EOF means the frame was cut off: an error, never a shorter frame.
            long payloadLen = framePayloadLength(in);

            byte[] payload = readExactPayload(in, payloadLen);

            if (opcode == WS_CLOSE) return null;
            if (opcode == WS_PING) {
                control.ping(payload);
                continue;
            }
            if (opcode == WS_PONG) {
                control.pong();
                continue;
            }
            if (opcode == WS_BINARY || opcode == 0x1 /* text */ || opcode == 0x0 /* continuation */) {
                return new WsFrame(fin, payload);
            }
            // Unknown opcode — skip frame
        }
    }

    /** Where a payload nobody reads goes. */
    private static final OutputStream DISCARD = OutputStream.nullOutputStream();

    /**
     * Stream the next data frame from the server (unmasked) directly to {@code dst}, passing any
     * PING or PONG met along the way to {@code control}. Avoids allocating and copying a fresh
     * {@code byte[]} for every data frame on bulk downloads (such as {@code scp} through
     * {@code isx ssh-proxy} or fast terminal output). Returns {@code false} on close frame or EOF.
     */
    // Package-private for testing
    static boolean wsStreamFrame(SocketInput in, ControlFrames control, OutputStream dst) throws IOException {
        while (true) {
            int b0 = in.read();
            if (b0 == -1) return false; // EOF between frames: the stream ended
            int opcode = b0 & 0x0F;

            // From here on EOF means the frame was cut off: an error, never a shorter frame.
            long payloadLen = framePayloadLength(in);

            if (opcode == WS_BINARY || opcode == 0x1 /* text */ || opcode == 0x0 /* continuation */) {
                transferFramePayload(in, dst, payloadLen);
                return true;
            }
            if (opcode == WS_CLOSE) {
                transferFramePayload(in, DISCARD, payloadLen);
                return false;
            }
            if (opcode == WS_PING || opcode == WS_PONG) {
                byte[] payload = readExactPayload(in, payloadLen);
                if (opcode == WS_PING) {
                    control.ping(payload);
                } else {
                    control.pong();
                }
                continue;
            }
            // Unknown opcode — skip frame
            transferFramePayload(in, DISCARD, payloadLen);
        }
    }

    /** The payload length of a frame's header, after its first byte, checked against {@link #MAX_FRAME_BYTES}. */
    private static long framePayloadLength(InputStream in) throws IOException {
        int b1 = frameByte(in);
        long payloadLen = b1 & 0x7F;
        if (payloadLen == 126) {
            payloadLen = ((long) frameByte(in) << 8) | frameByte(in);
        } else if (payloadLen == 127) {
            payloadLen = 0;
            for (int i = 0; i < 8; i++) payloadLen = (payloadLen << 8) | frameByte(in);
        }
        if (payloadLen < 0 || payloadLen > MAX_FRAME_BYTES) {
            throw new IOException("WebSocket frame length out of range: " + payloadLen);
        }
        return payloadLen;
    }

    /**
     * A frame of a size Incus sends is read into one array; a larger length is believed only as
     * far as bytes arrive, since a corrupt one must not allocate its claim up front.
     */
    private static byte[] readExactPayload(InputStream in, long payloadLen) throws IOException {
        byte[] payload;
        int got;
        if (payloadLen <= READ_BUFFER) {
            payload = new byte[(int) payloadLen];
            got = in.readNBytes(payload, 0, payload.length);
        } else {
            payload = in.readNBytes((int) payloadLen);
            got = payload.length;
        }
        if (got < payloadLen) {
            throw new java.io.EOFException("WebSocket frame cut off (" + got + "/" + payloadLen + " bytes)");
        }
        return payload;
    }

    private static void transferFramePayload(SocketInput in, OutputStream dst, long payloadLen) throws IOException {
        if (payloadLen == 0) return;
        in.transferExactTo(dst, payloadLen);
    }

    // Far above anything Incus sends (exec output and event frames are kilobytes), so only a
    // corrupt length -- read from a stream that went wrong -- can exceed it.
    private static final long MAX_FRAME_BYTES = 64L * 1024 * 1024;

    private static int frameByte(InputStream in) throws IOException {
        int b = in.read();
        if (b == -1) throw new java.io.EOFException("WebSocket frame cut off in its header");
        return b;
    }

    /** Read frames until one carries FIN, concatenating a fragmented message. Null on close/EOF. */
    // Package-private for testing
    static byte[] wsReadMessage(InputStream in, ControlFrames control) throws IOException {
        var first = wsReadFrame(in, control);
        if (first == null || first.fin()) return first == null ? null : first.payload();
        var message = new ByteArrayOutputStream();
        message.write(first.payload());
        while (true) {
            var next = wsReadFrame(in, control);
            if (next == null) return null;
            message.write(next.payload());
            if (next.fin()) return message.toByteArray();
        }
    }

    /**
     * What every Incus response is read through.
     * A response head is parsed a byte at a time, so a bare channel stream cost one read call per
     * head byte (#1650).
     * A pooled connection keeps the one it opened with: what it read ahead belongs to the next response.
     */
    static SocketInput socketInput(ReadableByteChannel channel) {
        return new SocketInput(Channels.newInputStream(channel));
    }

    /** Bytes per {@link #SocketInput} fill: a frame header and most frames, or a response, come from one read. */
    static final int READ_BUFFER = 64 * 1024;
    /**
     * What a {@link #SocketInput} starts with: room for a response head and small body, the
     * handshake's answer and control messages.
     * It grows to {@link #READ_BUFFER} once more arrives at a time, so a socket that reads only
     * small messages -- an exec's control and stdin fds, most REST answers -- never zeroes 64 KiB.
     * A pooled connection holds its buffer for life, at most {@link #READ_BUFFER} each.
     */
    static final int FIRST_READ_BUFFER = 4 * 1024;

    /**
     * The socket's bytes, read ahead in large reads, for every Incus socket: REST, pooled and
     * WebSocket alike. Without it every frame header byte was a read call of its own (#1643), and
     * every response head byte too (#1650).
     * Not a {@link java.io.BufferedInputStream}: its lock would hold {@link #available} -- the
     * drain's {@code hasUnread()} -- behind a reader parked in {@code read()} until bytes came.
     * One thread reads; {@code available()} may be asked from any, and reads the count the reader
     * publishes after each read, never its position and limit, which a fill may change in between.
     */
    static final class SocketInput extends InputStream {
        private final InputStream raw;
        private byte[] buf = new byte[FIRST_READ_BUFFER];
        private int pos, limit;
        private volatile int unread;

        SocketInput(InputStream raw) {
            this.raw = raw;
        }

        /** Read ahead, for a caller that wants {@code want} bytes; the buffer holds nothing unread. */
        private boolean fill(int want) throws IOException {
            // A read that filled the buffer, or a caller wanting more than it holds, means a stream.
            if (buf.length < READ_BUFFER && (limit == buf.length || want > buf.length)) {
                buf = new byte[READ_BUFFER];
            }
            int n = raw.read(buf, 0, buf.length);
            if (n <= 0) return false;
            pos = 0;
            limit = n;
            unread = n; // out of the socket now: publish before the caller takes any
            return true;
        }

        /**
         * Reads a CRLF- or LF-terminated line into {@code sb} without the terminator, updating
         * {@link #unread} once per buffer segment instead of per byte.
         * @return true if a line was read, false on EOF before any byte
         * @throws java.io.EOFException on EOF partway through a line
         */
        boolean readLineInto(StringBuilder sb) throws IOException {
            sb.setLength(0);
            if (pos == limit && !fill(1)) return false;
            while (true) {
                while (pos < limit) {
                    int c = buf[pos++] & 0xFF;
                    if (c == '\n') {
                        unread = limit - pos;
                        return true;
                    }
                    if (c != '\r') sb.append((char) c);
                }
                unread = 0;
                if (!fill(1)) {
                    throw new java.io.EOFException("connection closed mid-line: " + sb);
                }
            }
        }

        @Override
        public int read() throws IOException {
            if (pos == limit && !fill(1)) return -1;
            int b = buf[pos++] & 0xFF;
            unread = limit - pos;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) return 0;
            int buffered = limit - pos;
            if (buffered == 0) {
                if (len >= READ_BUFFER) return raw.read(b, off, len); // nothing to gain by copying
                if (!fill(len)) return -1;
                buffered = limit - pos;
            }
            int n = Math.min(len, buffered);
            System.arraycopy(buf, pos, b, off, n);
            pos += n;
            unread = limit - pos;
            return n;
        }

        /**
         * Streams exactly {@code count} bytes directly from the read-ahead buffer to {@code dst},
         * without allocating an intermediate per-frame array or copying through a second buffer.
         */
        void transferExactTo(OutputStream dst, long count) throws IOException {
            long remaining = count;
            while (remaining > 0) {
                if (pos == limit) {
                    if (!fill((int) Math.min(remaining, READ_BUFFER))) {
                        throw new java.io.EOFException(
                                "WebSocket frame cut off (" + (count - remaining) + "/" + count + " bytes)");
                    }
                }
                int n = (int) Math.min(remaining, limit - pos);
                dst.write(buf, pos, n);
                pos += n;
                unread = limit - pos;
                remaining -= n;
            }
        }

        @Override
        public int available() throws IOException {
            return unread + raw.available();
        }

        @Override
        public void close() throws IOException {
            raw.close();
        }
    }

    private static final VarHandle INTS =
            MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.nativeOrder());
    private static final VarHandle LONGS =
            MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.nativeOrder());

    /**
     * Send a masked WebSocket frame (client frames MUST be masked per RFC 6455) in one write,
     * encoded in {@code buf} when it is large enough.
     * A header, mask and payload written apiece were three socket writes per frame (#1643).
     * @return the buffer to pass next time: {@code buf}, or a larger one
     */
    static byte[] wsSendMasked(OutputStream out, byte[] buf, int opcode,
                               byte[] data, int offset, int length) throws IOException {
        // Doubling stops at a full stdin frame, so a connection keeps no more than that
        // unless one frame needs more.
        if (buf.length < length + 14) {
            buf = new byte[Math.max(length + 14, Math.min(2 * buf.length, IncusApi.STDIN_CHUNK + 14))];
        }

        // Frame header: FIN + opcode, MASK + payload length (max 14 bytes with the mask)
        int pos = 0;
        buf[pos++] = (byte) (0x80 | opcode);
        if (length < 126) {
            buf[pos++] = (byte) (0x80 | length);
        } else if (length < 65536) {
            buf[pos++] = (byte) (0x80 | 126);
            buf[pos++] = (byte) (length >> 8);
            buf[pos++] = (byte) (length & 0xFF);
        } else {
            buf[pos++] = (byte) (0x80 | 127);
            for (int i = 7; i >= 0; i--) buf[pos++] = (byte) (((long) length >> (8 * i)) & 0xFF);
        }
        int mask = ThreadLocalRandom.current().nextInt();
        INTS.set(buf, pos, mask);
        int maskAt = pos;
        pos += 4;

        // Masked payload, eight bytes at a time: byte i takes mask byte i % 4, and every eighth
        // byte starts the mask over, so a long holding it twice masks each word.
        long mask8 = (mask & 0xFFFFFFFFL) | ((long) mask << 32);
        int i = 0;
        for (; i + 8 <= length; i += 8) {
            LONGS.set(buf, pos + i, (long) LONGS.get(data, offset + i) ^ mask8);
        }
        for (; i < length; i++) buf[pos + i] = (byte) (data[offset + i] ^ buf[maskAt + (i & 3)]);
        out.write(buf, 0, pos + length);
        out.flush();
        return buf;
    }

    static Watchdog startWatchdog(SocketChannel channel, int timeoutSeconds) {
        return new Watchdog(channel, timeoutSeconds, TransportTimer.shared());
    }

    /**
     * Closes a channel if it is still in use at the deadline. {@link #cancel} settles the race
     * with the deadline: it returns false if the channel was (or is being) closed, so a caller
     * about to hand the channel on -- a WebSocket that outlives this call -- never hands on a
     * closed one.
     */
    static final class Watchdog {
        private final SocketChannel channel;
        private final int timeoutSeconds;
        private final ScheduledExecutorService timer;
        private ScheduledFuture<?> future;
        private boolean cancelled;
        private boolean fired;

        Watchdog(SocketChannel channel, int timeoutSeconds, ScheduledExecutorService timer) {
            this.channel = channel;
            this.timeoutSeconds = timeoutSeconds;
            this.timer = timer;
            future = schedule();
        }

        private ScheduledFuture<?> schedule() {
            return timer.schedule(() -> {
                synchronized (this) {
                    if (cancelled) return;
                    fired = true;
                }
                try {
                    channel.close();
                } catch (IOException ignored) {}
            }, timeoutSeconds, TimeUnit.SECONDS);
        }

        /** Starts the timeout again from now, for a request that made progress; nothing once it has ended. */
        synchronized void renew() {
            if (cancelled || fired) return;
            future.cancel(false);
            future = schedule();
        }

        /** @return true if cancelled before the deadline fired. */
        synchronized boolean cancel() {
            cancelled = true;
            future.cancel(false);
            return !fired;
        }
    }

    /**
     * Why a channel closed under a request: the watchdog's deadline, the caller's interrupt
     * (which closes an interruptible channel), or something else, passed on as it is.
     */
    private IOException closedFailure(ClosedChannelException e, boolean timedOut, String path, int timeout) {
        if (timedOut) return timeoutException(path, timeout, e);
        if (e instanceof ClosedByInterruptException byInterrupt) return interrupted(path, byInterrupt);
        return e;
    }

    /** The caller's interrupt closed the channel. Its own message is null, which a caller's
     *  "did not answer: " would print as is, so this one names the request. */
    private static InterruptedIOException interrupted(String path, ClosedByInterruptException e) {
        var interrupted = new InterruptedIOException("request interrupted (" + path + ")");
        interrupted.initCause(e);
        return interrupted;
    }

    private IOException timeoutException(String path, int timeout) {
        return timeoutException(path, timeout, null);
    }

    private IOException timeoutException(String path, int timeout, Throwable cause) {
        return new IOException(
                "Request timed out after " + timeout + "s (" + path + ") — " + timeoutHint, cause);
    }

    /**
     * WsConnection backed by a Unix domain SocketChannel.
     * WebSocket reads block without a request-level timeout — bounded by the 15 s keepalive
     * pings (IncusApi.execPty) and reconnect logic (IncusClient.startShell). HTTP
     * request/response cycles use a watchdog timeout (see {@link #startWatchdog}).
     */
    private static class UnixWsConnection implements IncusTransport.WsConnection {
        private final SocketChannel channel;
        private final OutputStream out;
        private final SocketInput in;
        private final Object writeLock = new Object();
        // A keepalive may still be pinging when the close frame goes; no frame may follow it.
        private boolean closeSent; // guarded by writeLock
        private byte[] frameBuf = new byte[0]; // guarded by writeLock
        private final java.util.concurrent.atomic.AtomicBoolean closed =
                new java.util.concurrent.atomic.AtomicBoolean(false);
        private final boolean permit;
        // Byte-stream reads (exec, shells) never answer a control frame: Incus pings every exec
        // socket each 10 s but sets no read deadline, so it never waits for the PONG (#2129), and
        // a PONG sent from the reader thread would queue behind a stdin write holding
        // writeLock -- a stall risk on the one channel that must never stall. They still count
        // what arrives, so a shell can tell its keepalive's PONGs from a silent link (#1996).
        private final ControlFrames countingControl = new ControlFrames() {
            @Override public void ping(byte[] payload) {
                received();
            }
            @Override public void pong() {
                received();
            }
        };
        // Message reads (the long-lived event subscription) answer PINGs, which Incus requires of
        // event listeners, and count every control frame as a sign the peer is alive.
        private final ControlFrames answeringControl = new ControlFrames() {
            @Override public void ping(byte[] payload) throws IOException {
                received();
                sendPong(payload);
            }
            @Override public void pong() {
                received();
            }
        };
        private volatile long lastReceivedNanos = System.nanoTime();

        UnixWsConnection(SocketChannel channel, OutputStream out, SocketInput in, boolean permit) {
            this.channel = channel;
            this.out     = out;
            this.in      = in;
            this.permit  = permit;
        }

        @Override
        public byte[] readPayload() throws IOException {
            var frame = wsReadFrame(in, countingControl);
            if (frame == null) return null;
            received();
            return frame.payload();
        }

        @Override
        public boolean readPayloadTo(OutputStream dst) throws IOException {
            if (!wsStreamFrame(in, countingControl, dst)) return false;
            received();
            return true;
        }

        @Override
        public byte[] readMessage() throws IOException {
            var message = wsReadMessage(in, answeringControl);
            received();
            return message;
        }

        @Override
        public boolean hasUnread() {
            try {
                return in.available() > 0;
            } catch (IOException e) {
                return false; // closed: nothing left to wait for
            }
        }

        @Override
        public long millisSinceLastReceived() {
            return (System.nanoTime() - lastReceivedNanos) / 1_000_000;
        }

        private void received() {
            lastReceivedNanos = System.nanoTime();
        }

        /** Caller holds {@code writeLock}. */
        private void send(int opcode, byte[] data, int offset, int length) throws IOException {
            frameBuf = wsSendMasked(out, frameBuf, opcode, data, offset, length);
        }

        private void sendPong(byte[] payload) throws IOException {
            synchronized (writeLock) {
                send(WS_PONG, payload, 0, payload.length);
            }
        }

        @Override
        public void sendData(byte[] data, int offset, int length) throws IOException {
            synchronized (writeLock) {
                send(WS_BINARY, data, offset, length);
            }
        }

        @Override
        public void sendText(String text) throws IOException {
            var bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            synchronized (writeLock) {
                send(0x1 /* WS_TEXT */, bytes, 0, bytes.length);
            }
        }

        @Override
        public void sendPing() throws IOException {
            synchronized (writeLock) {
                if (!closeSent) send(WS_PING, new byte[0], 0, 0);
            }
        }

        @Override
        public void sendClose() throws IOException {
            synchronized (writeLock) {
                closeSent = true;
                send(WS_CLOSE, NORMAL_CLOSURE, 0, NORMAL_CLOSURE.length);
            }
        }

        @Override
        public void close() {
            // close() is called more than once (try-with-resources + the watcher
            // force-close in IncusApi), so only count the first.
            if (closed.compareAndSet(false, true)) {
                connectionClosed(permit);
            }
            try { channel.close(); } catch (IOException ignored) {}
        }
    }
}
