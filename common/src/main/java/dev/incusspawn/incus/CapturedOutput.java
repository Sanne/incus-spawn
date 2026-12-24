package dev.incusspawn.incus;

import dev.incusspawn.config.Printed;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * One stream of a captured exec's output, held in bounded memory: its first {@code kept} bytes
 * and its last {@code kept}, with what lies between them counted and left out. A guest can print
 * without end, a {@code cat} of a file linked to {@code /dev/zero} among others, and isx must not
 * run out of memory reading it (design/macos-and-vms.md "macOS vsock robustness").
 * Whatever the guest prints, this never holds more than twice {@code kept}.
 */
final class CapturedOutput extends OutputStream {

    /** What a capture keeps of each end of a stream: far above anything isx's own commands print. */
    static final int KEPT = 4 * 1024 * 1024;

    private final int kept;
    private final ByteArrayOutputStream head = new ByteArrayOutputStream();
    private byte[] tail; // allocated only once the head is full
    private int tailNext; // where the next byte of the tail goes, round the ring
    private long total;

    CapturedOutput() {
        this(KEPT);
    }

    CapturedOutput(int kept) {
        this.kept = kept;
    }

    @Override
    public synchronized void write(int b) {
        write(new byte[] {(byte) b}, 0, 1);
    }

    @Override
    public synchronized void write(byte[] b, int off, int len) {
        total += len;
        int toHead = Math.min(len, kept - head.size());
        if (toHead > 0) {
            head.write(b, off, toHead);
            off += toHead;
            len -= toHead;
        }
        if (len == 0) return;
        if (tail == null) tail = new byte[kept];
        if (len >= kept) { // only its last kept bytes can stay
            System.arraycopy(b, off + len - kept, tail, 0, kept);
            tailNext = 0;
            return;
        }
        int first = Math.min(len, kept - tailNext);
        System.arraycopy(b, off, tail, tailNext, first);
        System.arraycopy(b, off + first, tail, 0, len - first);
        tailNext = (tailNext + len) % kept;
    }

    /** How many bytes the stream carried, kept or not. */
    synchronized long total() {
        return total;
    }

    /** The output: whole when it fit, else both ends around a line saying how much was left out. */
    synchronized Printed text() {
        if (tail == null) return Printed.of(head.toString(StandardCharsets.UTF_8));
        long afterHead = total - kept;
        int tailLength = (int) Math.min(afterHead, kept);
        var ordered = new byte[tailLength];
        // The ring holds tailLength bytes ending just before tailNext
        int start = Math.floorMod(tailNext - tailLength, kept);
        int first = Math.min(tailLength, kept - start);
        System.arraycopy(tail, start, ordered, 0, first);
        System.arraycopy(tail, 0, ordered, first, tailLength - first);
        long left = afterHead - tailLength;
        if (left == 0) { // whole: decoded as one, so a character across the two ends stays one
            var whole = new ByteArrayOutputStream(head.size() + tailLength);
            whole.writeBytes(head.toByteArray());
            whole.writeBytes(ordered);
            return Printed.of(whole.toString(StandardCharsets.UTF_8));
        }
        return Printed.endsOf(head.toString(StandardCharsets.UTF_8), "\n[isx left out " + left + " bytes of this output]\n",
                new String(ordered, StandardCharsets.UTF_8));
    }
}
