package dev.incusspawn.util;

import dev.incusspawn.config.Printed;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * An output sink that keeps only the last {@code capacity} bytes and counts the rest, so a
 * command's output is bounded by what a tool result can carry rather than by how much the
 * command prints. Also gives the last complete line, for progress messages.
 */
public final class TailBuffer extends OutputStream {

    private static final int MAX_LINE = 200;

    private final byte[] ring;
    private long total;
    private final byte[] singleByte = new byte[1];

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
    }

    public synchronized long total() {
        return total;
    }

    public synchronized boolean truncated() {
        return total > ring.length;
    }

    /**
     * The last complete line kept that says something, for a progress message; "" for none. Scrubbed
     * before it is cut to {@link #MAX_LINE}, and without the line still being printed or one whose
     * start was dropped: a URL cut inside its password is not recognized.
     */
    public String lastLine() {
        // Not synchronized, so a scrub never holds up the command writing here
        var shown = text().scrubbed().text();
        var line = shown.substring(0, shown.lastIndexOf('\n') + 1).lines().map(String::strip)
                .filter(l -> !l.isEmpty()).reduce("", (before, last) -> last);
        return line.length() <= MAX_LINE ? line : line.substring(0, MAX_LINE);
    }

    /**
     * {@link #text} of a guest command that ended with {@code exitCode}: with none (-1) its output may
     * have been lost before its end, so its last line may be cut ({@link Printed#unfinished}, #3597).
     */
    public Printed text(int exitCode) {
        return exitCode == -1 ? text().unfinished() : text();
    }

    /** What was printed, as far as it was kept: the retained tail, decoded as UTF-8 (a character cut at the start is replaced); shown without a line whose start was dropped. */
    public synchronized Printed text() {
        int size = (int) Math.min(total, ring.length);
        var out = new byte[size];
        int start = (int) ((total - size) % ring.length);
        int first = Math.min(size, ring.length - start);
        System.arraycopy(ring, start, out, 0, first);
        System.arraycopy(ring, 0, out, first, size - first);
        var kept = new String(out, StandardCharsets.UTF_8);
        return truncated() ? Printed.endOf(kept) : Printed.of(kept);
    }
}
