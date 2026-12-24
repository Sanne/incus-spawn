package dev.incusspawn.util;

import dev.incusspawn.config.Printed;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * An output sink that keeps only the last {@code capacity} bytes and counts the rest, so a
 * command's output is bounded by what a tool result can carry rather than by how much the
 * command prints. Also remembers the last complete line, for progress messages.
 */
public final class TailBuffer extends OutputStream {

    private static final int MAX_LINE = 200;

    private final byte[] ring;
    private long total;
    private final byte[] singleByte = new byte[1];
    private final byte[] currentLine = new byte[MAX_LINE];
    private int currentLen;
    private final byte[] lastLineBytes = new byte[MAX_LINE];
    private int lastLineLen;
    private String cachedLastLine = "";

    public TailBuffer(int capacity) {
        this.ring = new byte[Math.max(1, capacity)];
    }

    @Override
    public synchronized void write(int b) {
        singleByte[0] = (byte) b;
        write(singleByte, 0, 1);
    }

    @Override
    public synchronized void write(byte[] b, int off, int len) {
        if (len <= 0) return;
        // Only the part of this chunk that can survive in the ring is copied, in at most two runs.
        int keep = Math.min(len, ring.length);
        int from = off + len - keep;
        int pos = (int) ((total + len - keep) % ring.length);
        int first = Math.min(keep, ring.length - pos);
        System.arraycopy(b, from, ring, pos, first);
        System.arraycopy(b, from + first, ring, 0, keep - first);
        total += len;
        trackLines(b, off, len);
    }

    private void trackLines(byte[] b, int off, int len) {
        int end = off + len;
        int start = off;
        for (int i = off; i < end; i++) {
            if (b[i] != '\n') continue;
            appendToLine(b, start, i - start);
            if (hasNonWhitespace(currentLine, currentLen)) {
                System.arraycopy(currentLine, 0, lastLineBytes, 0, currentLen);
                lastLineLen = currentLen;
                cachedLastLine = null;
            }
            currentLen = 0;
            start = i + 1;
        }
        appendToLine(b, start, end - start);
    }

    private void appendToLine(byte[] b, int off, int len) {
        int copy = Math.min(len, MAX_LINE - currentLen);
        if (copy > 0) {
            System.arraycopy(b, off, currentLine, currentLen, copy);
            currentLen += copy;
        }
    }

    /** True iff decoding {@code buf[0..len)} as UTF-8 and calling {@link String#strip()} is non-empty. */
    private static boolean hasNonWhitespace(byte[] buf, int len) {
        boolean hasNonAscii = false;
        for (int i = 0; i < len; i++) {
            int b = buf[i];
            if (b < 0) {
                hasNonAscii = true;
            } else if (!isAsciiWhitespace(b)) {
                return true;
            }
        }
        if (!hasNonAscii) return false;
        return !new String(buf, 0, len, StandardCharsets.UTF_8).strip().isEmpty();
    }

    private static boolean isAsciiWhitespace(int b) {
        return b == ' ' || b == '\t' || b == '\r' || b == '\n' || b == '\f' || b == 0x0B || (b >= 0x1C && b <= 0x1F);
    }

    public synchronized long total() {
        return total;
    }

    public synchronized boolean truncated() {
        return total > ring.length;
    }

    public synchronized String lastLine() {
        if (cachedLastLine == null) {
            cachedLastLine = new String(lastLineBytes, 0, lastLineLen, StandardCharsets.UTF_8).strip();
        }
        return cachedLastLine;
    }

    /** What was printed, as far as it was kept: the retained tail, decoded as UTF-8 (a character cut at the start is replaced). */
    public synchronized Printed text() {
        int size = (int) Math.min(total, ring.length);
        var out = new byte[size];
        int start = (int) ((total - size) % ring.length);
        int first = Math.min(size, ring.length - start);
        System.arraycopy(ring, start, out, 0, first);
        System.arraycopy(ring, 0, out, first, size - first);
        return Printed.of(new String(out, StandardCharsets.UTF_8));
    }
}
