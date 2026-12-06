package dev.incusspawn.util;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/**
 * An {@link OutputStream} that buffers bytes and delivers each completed line
 * (split on {@code \n}, carriage returns stripped) to a {@link Consumer} as a
 * UTF-8 string. Used to tap a streamed exec's output line-by-line — e.g. to
 * parse progress — without echoing it to the terminal.
 *
 * <p>Not internally synchronized: give each stream (stdout, stderr) its own
 * instance. The {@code sink} may be called from the exec's reader thread, so it
 * must itself be thread-safe if shared across instances.
 */
public final class LineOutputStream extends OutputStream {

    private final Consumer<String> sink;
    private final boolean keepBlank;
    private final ByteArrayOutputStream buf = new ByteArrayOutputStream();

    public LineOutputStream(Consumer<String> sink) {
        this(sink, false);
    }

    /** As above, delivering an empty line too when {@code keepBlank}: for text whose layout counts. */
    public LineOutputStream(Consumer<String> sink, boolean keepBlank) {
        this.sink = sink;
        this.keepBlank = keepBlank;
    }

    @Override
    public void write(int b) {
        if (b == '\n') {
            if (keepBlank && buf.size() == 0) sink.accept("");
            emit();
        } else if (b != '\r') {
            buf.write(b);
        }
    }

    @Override
    public void write(byte[] b, int off, int len) {
        int end = off + len;
        int start = off;
        for (int i = off; i < end; i++) {
            byte c = b[i];
            if (c == '\r') {
                if (i > start) buf.write(b, start, i - start);
                start = i + 1;
            } else if (c == '\n') {
                int runLen = i - start;
                if (buf.size() == 0) {
                    if (runLen > 0) {
                        sink.accept(new String(b, start, runLen, StandardCharsets.UTF_8));
                    } else if (keepBlank) {
                        sink.accept("");
                    }
                } else {
                    if (runLen > 0) buf.write(b, start, runLen);
                    emit();
                }
                start = i + 1;
            }
        }
        if (start < end) {
            buf.write(b, start, end - start);
        }
    }

    private void emit() {
        if (buf.size() == 0) return;
        sink.accept(buf.toString(StandardCharsets.UTF_8));
        buf.reset();
    }

    /** Flush any buffered partial line (a final line with no trailing newline). */
    @Override
    public void close() {
        emit();
    }
}
