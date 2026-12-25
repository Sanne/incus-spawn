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

    /** Cap a single buffered line at 1 MiB so binary or minified output without newlines cannot OOM. */
    public static final int MAX_LINE_BYTES = 1024 * 1024;
    private static final int SHRINK_THRESHOLD = 64 * 1024;

    private final Consumer<String> sink;
    private final boolean keepBlank;
    private ByteArrayOutputStream buf = new ByteArrayOutputStream();
    /** Whether the line held lost its end to {@link #MAX_LINE_BYTES}. */
    private boolean cut;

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
            appendBounded(new byte[] {(byte) b}, 0, 1);
        }
    }

    @Override
    public void write(byte[] b, int off, int len) {
        int end = off + len;
        int start = off;
        for (int i = off; i < end; i++) {
            byte c = b[i];
            if (c == '\r') {
                if (i > start) appendBounded(b, start, i - start);
                start = i + 1;
            } else if (c == '\n') {
                int runLen = i - start;
                if (buf.size() == 0) {
                    if (runLen > MAX_LINE_BYTES) {
                        appendBounded(b, start, runLen);
                        emit();
                    } else if (runLen > 0) {
                        sink.accept(new String(b, start, runLen, StandardCharsets.UTF_8));
                    } else if (keepBlank) {
                        sink.accept("");
                    }
                } else {
                    if (runLen > 0) appendBounded(b, start, runLen);
                    emit();
                }
                start = i + 1;
            }
        }
        if (start < end) {
            appendBounded(b, start, end - start);
        }
    }

    private void appendBounded(byte[] b, int off, int len) {
        int room = MAX_LINE_BYTES - buf.size();
        if (room > 0) buf.write(b, off, Math.min(len, room));
        cut |= len > room;
    }

    private void emit() {
        if (buf.size() == 0) return;
        var emitted = buf.toString(StandardCharsets.UTF_8);
        if (cut) emitted = withoutLastWord(emitted) + "... (cut)";
        cut = false;
        if (buf.size() > SHRINK_THRESHOLD) {
            buf = new ByteArrayOutputStream();
        } else {
            buf.reset();
        }
        sink.accept(emitted);
    }

    /** A credential is not recognized by its start alone, so the word a cut fell in goes whole (#3594). */
    private static String withoutLastWord(String line) {
        int end = line.length();
        while (end > 0 && !Character.isWhitespace(line.charAt(end - 1))) end--;
        return line.substring(0, end);
    }

    /**
     * Drops the line held when the output was lost before its end: it may be cut inside a credential,
     * unless it ends in blank space ({@link dev.incusspawn.config.Printed#unfinished}, #3597).
     */
    public void dropUnfinishedLine() {
        var held = buf.toString(StandardCharsets.UTF_8);
        if (held.isEmpty() || Character.isWhitespace(held.charAt(held.length() - 1))) return;
        buf.reset();
        cut = false;
    }

    /** Flush any buffered partial line (a final line with no trailing newline). */
    @Override
    public void close() {
        emit();
    }
}
