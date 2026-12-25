package dev.incusspawn.incus;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Path;
import java.util.Map;

/**
 * Transport abstraction for the Incus REST API.
 * Decouples the protocol layer from API semantics. Both Linux and macOS use
 * {@link UnixSocketTransport} — a Unix domain socket directly, or the launcher's vsock tunnel
 * exposed as one.
 */
interface IncusTransport {

    /** @param etag the response's {@code ETag} header, as sent (quoted), or null if it had none */
    record RawResponse(int statusCode, byte[] body, String etag) {
        RawResponse(int statusCode, byte[] body) { this(statusCode, body, null); }
        boolean isSuccess() { return statusCode >= 200 && statusCode < 300; }
    }

    /**
     * Execute an HTTP request and return the raw response.
     * body must not be null (use empty array for no body).
     */
    RawResponse request(String method, String path,
                        String contentType, Map<String, String> extraHeaders,
                        byte[] body) throws IOException;

    /**
     * Execute an HTTP request with a per-request timeout override.
     * Implementations that support timeouts use this instead of their default.
     */
    default RawResponse request(String method, String path,
                                String contentType, Map<String, String> extraHeaders,
                                byte[] body, int timeoutSeconds) throws IOException {
        return request(method, path, contentType, extraHeaders, body);
    }

    /**
     * Like {@link #request(String, String, String, Map, byte[], int)} but may reuse a pooled
     * keep-alive connection for the request path. {@link UnixSocketTransport} overrides this;
     * the default just delegates to request() for transports without their own pooling.
     */
    default RawResponse requestPooled(String method, String path,
                                      String contentType, Map<String, String> extraHeaders,
                                      byte[] body, int timeoutSeconds) throws IOException {
        return request(method, path, contentType, extraHeaders, body, timeoutSeconds);
    }

    /** Pooled request using the transport's own default timeout. */
    default RawResponse requestPooled(String method, String path,
                                      String contentType, Map<String, String> extraHeaders,
                                      byte[] body) throws IOException {
        return request(method, path, contentType, extraHeaders, body);
    }

    /**
     * {@link #requestPooled(String, String, String, Map, byte[])} for a request that does no harm
     * when it runs twice, whatever its method: one whose answer was lost is sent once more.
     */
    default RawResponse requestReplayable(String method, String path,
                                          String contentType, Map<String, String> extraHeaders,
                                          byte[] body) throws IOException {
        return requestPooled(method, path, contentType, extraHeaders, body);
    }

    /**
     * Execute an HTTP request with body streamed from a file.
     * Implementations must stream the content to avoid loading it entirely into memory.
     */
    RawResponse request(String method, String path,
                        String contentType, Map<String, String> extraHeaders,
                        Path bodyFile) throws IOException;

    /**
     * Open a WebSocket connection. wsPath must include the full path and query string,
     * e.g. "/1.0/operations/{id}/websocket?secret={secret}".
     */
    WsConnection openWebSocket(String wsPath) throws IOException;

    /** A bidirectional WebSocket connection. */
    interface WsConnection extends AutoCloseable {
        /** Block until next data payload. Returns null on close/EOF. */
        byte[] readPayload() throws IOException;
        /**
         * Block until the next data payload and write it to {@code dst}. This default copies the
         * payload from {@link #readPayload}; the Unix socket connection overrides it to stream
         * the frame straight through with no per-frame array. Returns {@code true} if a data frame was
         * streamed, or {@code false} on close/EOF.
         */
        default boolean readPayloadTo(OutputStream dst) throws IOException {
            var payload = readPayload();
            if (payload == null) return false;
            dst.write(payload);
            return true;
        }
        /**
         * Block until the next complete message, reassembling fragmented frames, and answer any
         * PING with a PONG on the way. Returns null on close/EOF. For long-lived, message-framed
         * streams (one JSON document per message, e.g. events). {@link #readPayload} is for byte
         * streams: it ignores frame boundaries and never writes, so reading can't contend with a
         * concurrent sender.
         */
        byte[] readMessage() throws IOException;
        /**
         * Milliseconds since anything (data, PING or PONG) last arrived through a read. A quiet
         * long-lived stream that sends its own pings uses this to tell an idle peer from a
         * vanished one.
         */
        long millisSinceLastReceived();
        /**
         * Whether bytes have reached this socket that no read has taken yet. Closing the socket
         * discards them, so a reader that is merely late must be waited for (#1208).
         */
        boolean hasUnread();
        /** Send binary data to the server. */
        void sendData(byte[] data, int offset, int length) throws IOException;
        /** Send a text frame to the server. */
        default void sendText(String text) throws IOException {
            var bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            sendData(bytes, 0, bytes.length);
        }
        /** Send a WebSocket ping frame (keepalive); nothing once a close frame has been sent. */
        void sendPing() throws IOException;
        /** Send a WebSocket close frame, its status normal closure (1000). */
        void sendClose() throws IOException;
        @Override
        void close(); // best-effort, no throw
    }
}
