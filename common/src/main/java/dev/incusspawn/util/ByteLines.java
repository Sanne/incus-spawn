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

    private final InputStream in;
    private final byte[] buf = new byte[BUFFER_SIZE];
    private int pos;
    private int limit;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    /** The last line ended with {@code \r}: a {@code \n} that comes next belongs to it. */
    private boolean skipLf;

    public ByteLines(InputStream in) {
        this.in = in;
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
                return Arrays.copyOfRange(buf, start, i);
            }
        }

        line.reset();
        line.write(buf, start, limit - start);
        pos = limit;
        while (fill()) {
            start = pos;
            for (int i = start; i < limit; i++) {
                byte b = buf[i];
                if (b == '\n' || b == '\r') {
                    line.write(buf, start, i - start);
                    pos = i + 1;
                    skipLf = b == '\r';
                    return line.toByteArray();
                }
            }
            line.write(buf, start, limit - start);
            pos = limit;
        }
        return line.toByteArray();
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
