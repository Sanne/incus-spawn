package dev.incusspawn.incus;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;

/**
 * The one HTTP/1.1 response parser for the Unix-socket transports, shared by the one-shot path
 * ({@link UnixSocketTransport}), the keep-alive path ({@link KeepAliveConnection}) and the
 * WebSocket handshake.
 *
 * It is strict about EOF on purpose. The macOS vsock tunnel drops connections mid-exchange, and
 * a parser that reads EOF as "end of line" or "end of headers" turns a lost response into a
 * smaller successful one: a 200 with an empty body, a WebSocket that "upgraded" on a dead
 * socket, or a chunked read that spins until the watchdog fires. Every early EOF is an
 * {@link EOFException} here; only a response framed by connection close may end at EOF.
 */
final class HttpResponseReader {

    private HttpResponseReader() {}

    /** The connection closed (or was reset) before the first byte of the status line. */
    static final class NoResponseException extends EOFException {
        NoResponseException(String message) { super(message); }
    }

    /**
     * Status line and the headers the transports act on.
     * @param closeDelimited no length framing: the body runs until the server closes
     * @param etag the {@code ETag} header as sent, or null
     */
    record Head(int statusCode, int contentLength, boolean chunked, boolean connectionClose, String etag) {
        boolean closeDelimited() { return !chunked && contentLength < 0; }
    }

    record Response(int statusCode, byte[] body, boolean reusable, String etag) {}

    /** Direct-allocate known-length bodies up to 1 MiB to skip {@link InputStream#readNBytes(int)}'s chunk list. */
    private static final int DIRECT_BODY_LIMIT = 1024 * 1024;

    /** Read one full response. {@code reusable} is false if the server will close the connection. */
    static Response read(InputStream in) throws IOException {
        var head = readHead(in);
        byte[] body;
        if (head.chunked()) {
            body = readChunkedBody(in);
        } else if (head.contentLength() == 0) {
            body = new byte[0];
        } else if (head.contentLength() > 0 && head.contentLength() <= DIRECT_BODY_LIMIT) {
            int expected = head.contentLength();
            body = new byte[expected];
            int got = in.readNBytes(body, 0, expected);
            if (got < expected) {
                throw new EOFException("truncated response body (" + got + "/" + expected + ")");
            }
        } else if (head.contentLength() > 0) {
            body = in.readNBytes(head.contentLength());
            if (body.length < head.contentLength()) {
                throw new EOFException("truncated response body (" + body.length + "/" + head.contentLength() + ")");
            }
        } else {
            body = in.readAllBytes();
        }
        return new Response(head.statusCode(), body, !head.connectionClose() && !head.closeDelimited(),
                head.etag());
    }

    /** Read the status line and headers, stopping after the blank line. */
    static Head readHead(InputStream in) throws IOException {
        var sb = new StringBuilder(128);
        boolean gotStatus;
        try {
            gotStatus = readLineInto(in, sb);
        } catch (java.net.SocketException e) {
            // A reset before any response byte means the same as a close: nothing was answered.
            throw new NoResponseException("connection reset before the response: " + e.getMessage());
        }
        if (!gotStatus) throw new NoResponseException("connection closed before the response");
        int sp1 = sb.indexOf(" ");
        if (sp1 < 5 || !startsWithAscii(sb, "HTTP/")) {
            throw new IOException("Invalid HTTP status line: " + sb);
        }
        int sp2 = sb.indexOf(" ", sp1 + 1);
        int codeEnd = sp2 < 0 ? sb.length() : sp2;
        int statusCode = parseInt(sb.substring(sp1 + 1, codeEnd), 10, "status code");

        int contentLength = -1;
        boolean chunked = false;
        boolean close = false;
        String etag = null;
        while (true) {
            requireLineInto(in, sb, "headers");
            if (sb.isEmpty()) break;
            if (startsWithIgnoreCase(sb, "content-length:")) {
                contentLength = parseInt(sb.substring(15).trim(), 10, "Content-Length");
                if (contentLength < 0) throw new IOException("Invalid Content-Length: " + sb);
            } else if (startsWithIgnoreCase(sb, "transfer-encoding:") && containsIgnoreCase(sb, 18, "chunked")) {
                chunked = true;
            } else if (startsWithIgnoreCase(sb, "connection:") && containsIgnoreCase(sb, 11, "close")) {
                close = true;
            } else if (startsWithIgnoreCase(sb, "etag:")) {
                etag = sb.substring(5).trim();
            }
        }
        return new Head(statusCode, contentLength, chunked, close, etag);
    }

    /**
     * Read a CRLF- or LF-terminated line without the terminator. Returns null on EOF before any
     * byte; EOF partway through a line is an {@link EOFException}, never a short line.
     */
    static String readLine(InputStream in) throws IOException {
        var sb = new StringBuilder(64);
        return readLineInto(in, sb) ? sb.toString() : null;
    }

    private static boolean readLineInto(InputStream in, StringBuilder sb) throws IOException {
        if (in instanceof UnixSocketTransport.SocketInput si) {
            return si.readLineInto(sb);
        }
        sb.setLength(0);
        int c = in.read();
        if (c == -1) return false;
        while (c != '\n') {
            if (c == -1) throw new EOFException("connection closed mid-line: " + sb);
            if (c != '\r') sb.append((char) c);
            c = in.read();
        }
        return true;
    }

    static byte[] readChunkedBody(InputStream in) throws IOException {
        var buf = new ByteArrayOutputStream();
        var sb = new StringBuilder(64);
        while (true) {
            requireLineInto(in, sb, "chunked body");
            var sizeLine = sb.toString().trim();
            if (sizeLine.isEmpty()) continue;
            int semi = sizeLine.indexOf(';');
            if (semi >= 0) sizeLine = sizeLine.substring(0, semi).trim();
            int chunkSize = parseInt(sizeLine, 16, "chunk size");
            if (chunkSize < 0) throw new IOException("Invalid chunk size: " + sizeLine);
            if (chunkSize == 0) {
                // Consume the trailer section (possibly empty) up to the terminating blank
                // line, so a keep-alive connection is positioned at the next response.
                while (true) {
                    requireLineInto(in, sb, "chunked trailer");
                    if (sb.isEmpty()) break;
                }
                break;
            }
            var chunk = in.readNBytes(chunkSize);
            if (chunk.length < chunkSize) {
                throw new EOFException("truncated chunk (" + chunk.length + "/" + chunkSize + ")");
            }
            buf.write(chunk);
            requireLineInto(in, sb, "chunked body"); // trailing CRLF
        }
        return buf.toByteArray();
    }

    private static void requireLineInto(InputStream in, StringBuilder sb, String where) throws IOException {
        if (!readLineInto(in, sb)) throw new EOFException("connection closed in the response " + where);
    }

    private static boolean startsWithAscii(StringBuilder sb, String prefix) {
        int len = prefix.length();
        if (sb.length() < len) return false;
        for (int i = 0; i < len; i++) {
            if (sb.charAt(i) != prefix.charAt(i)) return false;
        }
        return true;
    }

    private static boolean startsWithIgnoreCase(StringBuilder sb, String lowerPrefix) {
        int len = lowerPrefix.length();
        if (sb.length() < len) return false;
        for (int i = 0; i < len; i++) {
            char c = sb.charAt(i);
            if (c >= 'A' && c <= 'Z') c = (char) (c + 32);
            if (c != lowerPrefix.charAt(i)) return false;
        }
        return true;
    }

    private static boolean containsIgnoreCase(StringBuilder sb, int from, String lowerNeedle) {
        int nLen = lowerNeedle.length();
        int limit = sb.length() - nLen;
        for (int i = from; i <= limit; i++) {
            boolean match = true;
            for (int k = 0; k < nLen; k++) {
                char c = sb.charAt(i + k);
                if (c >= 'A' && c <= 'Z') c = (char) (c + 32);
                if (c != lowerNeedle.charAt(k)) {
                    match = false;
                    break;
                }
            }
            if (match) return true;
        }
        return false;
    }

    private static int parseInt(String s, int radix, String what) throws IOException {
        try {
            return Integer.parseInt(s, radix);
        } catch (NumberFormatException e) {
            throw new IOException("Invalid " + what + ": " + s);
        }
    }
}
