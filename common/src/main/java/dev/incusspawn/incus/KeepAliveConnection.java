package dev.incusspawn.incus;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.SocketChannel;
import java.util.Map;

/**
 * A persistent HTTP/1.1 keep-alive connection to the Incus Unix socket, reused across short
 * request-path calls (GET/POST) so tight poll loops don't reconnect each iteration.
 *
 * Responses are read by {@link HttpResponseReader} with strict Content-Length/chunked framing —
 * never read-to-EOF — so the connection stays usable afterwards. State lets the pool distinguish a reusable IDLE
 * connection from a DEAD one to discard.
 *
 * Not thread-safe: a connection is held by one caller at a time (checked out from the pool).
 * WebSocket exec fds are NOT handled here — they are per-operation and non-poolable.
 */
final class KeepAliveConnection {

    enum State { IDLE, IN_USE, DEAD }

    /**
     * The connection closed before any response byte. That alone does not say the request was not
     * run: only one that was not {@link #sentWhole} cannot have been.
     */
    static final class StaleConnectionException extends IOException {
        private final boolean sentWhole;

        private StaleConnectionException(String message, Throwable cause, boolean sentWhole) {
            super(message, cause);
            this.sentWhole = sentWhole;
        }

        /**
         * Whether the whole request was written, so Incus may have run it and a replay may run it
         * twice. False when the write failed: Incus never received the end of the request.
         */
        boolean sentWhole() { return sentWhole; }
    }

    private final String socketPath;
    private final SocketChannel channel;
    private final InputStream in;
    private final OutputStream out;
    private final boolean permit;
    private final java.util.concurrent.atomic.AtomicBoolean accountingClosed =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private volatile State state = State.IN_USE;
    private long idleSinceNanos;
    private boolean serverWantsClose;

    private KeepAliveConnection(String socketPath, SocketChannel channel,
                                InputStream in, OutputStream out, boolean permit) {
        this.socketPath = socketPath;
        this.channel = channel;
        this.in = in;
        this.out = out;
        this.permit = permit;
    }

    static KeepAliveConnection open(String socketPath) throws IOException {
        return open(socketPath, UnixSocketTransport.DEFAULT_TIMEOUT_SECONDS);
    }

    static KeepAliveConnection open(String socketPath, int timeoutSeconds) throws IOException {
        // The permit is taken before the connect, so a saturated burst waits rather than parking
        // connected sockets incusd hears nothing on, and every failure below gives it back.
        boolean permit = UnixSocketTransport.connectionOpened();
        SocketChannel channel = null;
        UnixSocketTransport.Watchdog watchdog = null;
        IOException timeout = null;
        try {
            channel = UnixSocketTransport.openChannel();
            // Bound the connect itself so a wedged Unix/vsock socket cannot block indefinitely.
            watchdog = UnixSocketTransport.startWatchdog(channel, timeoutSeconds);
            channel.connect(UnixDomainSocketAddress.of(socketPath));
            if (!watchdog.cancel()) throw timeout = timeoutException(socketPath, timeoutSeconds, null);
            return new KeepAliveConnection(socketPath, channel,
                    UnixSocketTransport.socketInput(channel), Channels.newOutputStream(channel), permit);
        } catch (IOException | RuntimeException | Error e) {
            boolean timedOut = watchdog != null && !watchdog.cancel();
            if (channel != null) try { channel.close(); } catch (IOException ignored) {}
            UnixSocketTransport.connectionClosed(permit);
            // The watchdog's own timeout is thrown as it is, not wrapped in a second one
            if (timedOut && e != timeout && e instanceof Exception cause) {
                throw timeoutException(socketPath, timeoutSeconds, cause);
            }
            throw e;
        }
    }

    String socketPath() { return socketPath; }
    State state() { return state; }
    long idleSinceNanos() { return idleSinceNanos; }

    /** Whether this connection can be reused (not dead, and the server didn't ask to close). */
    boolean healthy() { return state != State.DEAD && !serverWantsClose; }

    /**
     * Whether the peer has left this idle connection open, asked of the socket without waiting.
     * Anything there to read, an end of stream or bytes no request asked for, makes it unusable.
     */
    boolean stillOpen() {
        try {
            if (in.available() > 0) return false;
            channel.configureBlocking(false);
            try {
                return channel.read(ByteBuffer.allocate(1)) == 0;
            } finally {
                channel.configureBlocking(true);
            }
        } catch (IOException e) {
            return false;
        }
    }

    /** @param now the pool's clock, which it measures the idle time on */
    void markIdle(long now) {
        state = State.IDLE;
        idleSinceNanos = now;
    }

    /**
     * Send one request over this connection without closing it, and read the framed response.
     *
     * @throws StaleConnectionException if the connection was closed before any response byte. The
     *         request may have run if it was {@linkplain StaleConnectionException#sentWhole sent
     *         whole}, so only one that may run twice is then retried.
     * @throws IOException on any other failure (connection is marked DEAD).
     */
    IncusTransport.RawResponse execute(String method, String path, String contentType,
                        Map<String, String> extraHeaders, byte[] body, int timeoutSeconds) throws IOException {
        state = State.IN_USE;
        // Watchdog: close the channel on deadline so a stalled vsock can't block forever --
        // the same protection the one-shot request path has, and the same handshake, so a
        // deadline that fires as the response lands never parks a closed connection.
        var watchdog = UnixSocketTransport.startWatchdog(channel, timeoutSeconds);
        try {
            writeRequest(method, path, contentType, extraHeaders, body);
            var resp = readResponse();
            // The response is whole, but the channel was (or is being) closed: never park it.
            if (!watchdog.cancel()) state = State.DEAD;
            return resp;
        } catch (StaleConnectionException e) {
            state = State.DEAD;
            // The watchdog closed the channel under the write: the deadline passed, so retrying
            // on a fresh connection would only double the wait.
            if (!watchdog.cancel()) throw timeoutException(path, timeoutSeconds, e);
            throw e;
        } catch (IOException | RuntimeException e) {
            // Any failure — including a RuntimeException from parsing a corrupt/partial response
            // (e.g. NumberFormatException) — makes this connection unusable. Mark it DEAD so the
            // caller closes it rather than returning it to the pool or leaking its accounting.
            state = State.DEAD;
            if (!watchdog.cancel()) throw timeoutException(path, timeoutSeconds, e);
            throw e;
        } finally {
            watchdog.cancel();
        }
    }

    private static IOException timeoutException(String path, int timeoutSeconds, Exception cause) {
        return new IOException("request timed out after " + timeoutSeconds + "s (" + path + ")", cause);
    }

    private void writeRequest(String method, String path, String contentType,
                             Map<String, String> extraHeaders, byte[] body) throws IOException {
        var header = new StringBuilder(128 + path.length());
        header.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
        header.append("Host: localhost\r\n");
        header.append("Accept: application/json\r\n");
        header.append("Connection: keep-alive\r\n");
        if (body.length > 0 || !extraHeaders.isEmpty()) {
            header.append("Content-Type: ").append(contentType).append("\r\n");
        }
        for (var e : extraHeaders.entrySet()) {
            header.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        }
        header.append("Content-Length: ").append(body.length).append("\r\n\r\n");
        try {
            UnixSocketTransport.writeHttpFrame(out, header.toString(), body);
        } catch (ClosedByInterruptException e) {
            // The caller was interrupted, which closed the channel: not a stale connection, and
            // a retry would fail at once on the same interrupt.
            throw e;
        } catch (IOException e) {
            // The peer closed the connection before it took the end of the request: while the
            // connection was idle, or, on a new one, the Mac's relay that could not reach the guest.
            throw new StaleConnectionException("write failed (connection closed by its peer): " + e.getMessage(), e, false);
        }
    }

    private IncusTransport.RawResponse readResponse() throws IOException {
        HttpResponseReader.Response resp;
        try {
            resp = HttpResponseReader.read(in);
        } catch (HttpResponseReader.NoResponseException e) {
            // Closed or reset before any response byte: Incus may have run the request and gone
            // before it answered. EOF anywhere later was an answer, and propagates.
            throw new StaleConnectionException(e.getMessage(), e, true);
        }
        // Connection: close, or a body framed by close -- either way this socket is done.
        if (!resp.reusable()) serverWantsClose = true;
        return new IncusTransport.RawResponse(resp.statusCode(), resp.body(), resp.etag());
    }

    void close() {
        state = State.DEAD;
        try { channel.close(); } catch (IOException ignored) {}
        if (accountingClosed.compareAndSet(false, true)) {
            UnixSocketTransport.connectionClosed(permit);
        }
    }
}
