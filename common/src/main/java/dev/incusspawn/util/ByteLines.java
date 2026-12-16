package dev.incusspawn.util;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/**
 * Lines of a stream as the bytes it sent, split as {@link java.io.BufferedReader#readLine} splits
 * them: on {@code \n}, {@code \r} or {@code \r\n}.
 * For a line another program wrote as JSON: decoding it to a {@code String} first would replace
 * invalid UTF-8 with U+FFFD, while {@code Jjq.parseForeign(byte[], ...)} refuses it and says where.
 */
public final class ByteLines implements AutoCloseable {

    private static final int BUFFER_SIZE = 8192;
    /** Default cap on a single line (16 MiB) so a stream without newlines cannot exhaust the heap. */
    public static final int DEFAULT_MAX_LINE_BYTES = 16 * 1024 * 1024;
    private static final int SHRINK_THRESHOLD = 64 * 1024;

    private final InputStream in;
    private final int maxLineBytes;
    private final byte[] buf = new byte[BUFFER_SIZE];
    private int pos;
    private int limit;
    private ByteArrayOutputStream line = new ByteArrayOutputStream();
    /** The last line ended with {@code \r}: a {@code \n} that comes next belongs to it. */
    private boolean skipLf;

    public ByteLines(InputStream in) {
        this(in, DEFAULT_MAX_LINE_BYTES);
    }

    public ByteLines(InputStream in, int maxLineBytes) {
        this.in = in;
        this.maxLineBytes = maxLineBytes;
    }

    /** The next line, or null at the end of the stream. */
    public byte[] next() throws IOException {
        if (skipLf) {
            skipLf = false;
            if (!fill()) return null;
            if (buf[pos] == '\n') pos++;
        }
        if (!fill()) return null;

        // Fast path: the whole line already sits in the current buffer chunk.
        int start = pos;
        for (int i = start; i < limit; i++) {
            byte b = buf[i];
            if (b == '\n' || b == '\r') {
                pos = i + 1;
                // Not read ahead here: on a pipe that would wait for the client's next message.
                skipLf = b == '\r';
                if (i - start > maxLineBytes) throw lineTooLong();
                return Arrays.copyOfRange(buf, start, i);
            }
        }

        line.reset();
        appendLine(buf, start, limit - start);
        pos = limit;
        while (fill()) {
            start = pos;
            for (int i = start; i < limit; i++) {
                byte b = buf[i];
                if (b == '\n' || b == '\r') {
                    appendLine(buf, start, i - start);
                    pos = i + 1;
                    skipLf = b == '\r';
                    return finishLine();
                }
            }
            appendLine(buf, start, limit - start);
            pos = limit;
        }
        return finishLine();
    }

    private void appendLine(byte[] src, int off, int len) throws IOException {
        if (line.size() + len > maxLineBytes) {
            line = new ByteArrayOutputStream();
            throw lineTooLong();
        }
        line.write(src, off, len);
    }

    private byte[] finishLine() {
        var bytes = line.toByteArray();
        if (bytes.length > SHRINK_THRESHOLD) {
            line = new ByteArrayOutputStream();
        } else {
            line.reset();
        }
        return bytes;
    }

    private IOException lineTooLong() {
        return new IOException("Line exceeded maximum length of " + maxLineBytes + " bytes");
    }

    private boolean fill() throws IOException {
        if (pos < limit) return true;
        // A read of nothing is the end, as BufferedInputStream took it: never spin on it.
        int n = in.read(buf);
        if (n <= 0) {
            pos = 0;
            limit = 0;
            return false;
        }
        pos = 0;
        limit = n;
        return true;
    }

    /** Whether {@code line} holds nothing but JSON's insignificant whitespace. */
    public static boolean isBlank(byte[] line) {
        for (var b : line) {
            if (b != ' ' && b != '\t' && b != '\r' && b != '\n') return false;
        }
        return true;
    }

    @Override
    public void close() throws IOException {
        in.close();
    }
}
