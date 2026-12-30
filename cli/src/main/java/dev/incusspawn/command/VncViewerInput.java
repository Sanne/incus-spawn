package dev.incusspawn.command;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.util.Arrays;

/** Only pass complete, known viewer messages. Never search pixels or payloads for a type byte. */
final class VncViewerInput extends InputStream {
    private static final int EXTENDED_MOUSE_BUTTONS = -316;
    private final DataInputStream in;
    // VncAuth response and ClientInit precede the first framed message in both 3.3 and 3.8.
    private int prefix = 16 + 1;
    private byte[] message = new byte[256];
    private int pos;
    private int end;

    VncViewerInput(InputStream in) {
        this.in = new DataInputStream(in);
    }

    @Override public int read() throws IOException {
        var one = new byte[1];
        return read(one, 0, 1) < 0 ? -1 : Byte.toUnsignedInt(one[0]);
    }

    @Override public int read(byte[] b, int off, int len) throws IOException {
        if (len == 0) return 0;
        if (prefix > 0) {
            // Do not wait for ClientInit: the server must first receive the response.
            int n = in.read(b, off, Math.min(prefix, len));
            if (n > 0) prefix -= n;
            return n;
        }
        if (pos == end && !next()) return -1;
        int n = Math.min(end - pos, len);
        System.arraycopy(message, pos, b, off, n);
        pos += n;
        return n;
    }

    private boolean next() throws IOException {
        int type;
        while ((type = in.read()) == 6) {
            // ClientCutText: a negative length denotes the compressed extended clipboard.
            in.skipNBytes(3);
            long size = Math.abs((long) in.readInt());
            if (size > 16 * 1024 * 1024) throw new IOException("Oversized clipboard message");
            in.skipNBytes(size);
        }
        if (type < 0) return false;
        message[0] = (byte) type;
        pos = 0;
        end = 1;
        switch (type) {
            case 0 -> take(20); // SetPixelFormat
            case 2 -> { // SetEncodings: the largest frame, at most 4 + 65535 * 4 bytes.
                take(4);
                int count = (u8(2) << 8) | u8(3);
                take(4 + 4 * count);
                // Do not negotiate a longer PointerEvent that we cannot safely frame.
                var encodings = ByteBuffer.wrap(message);
                int kept = 4;
                for (int i = 4; i < end; i += 4) {
                    int encoding = encodings.getInt(i);
                    if (encoding != EXTENDED_MOUSE_BUTTONS) {
                        encodings.putInt(kept, encoding);
                        kept += 4;
                    }
                }
                end = kept;
                encodings.putShort(2, (short) ((kept - 4) / 4));
            }
            case 3, 150 -> take(10); // FramebufferUpdateRequest, EnableContinuousUpdates
            case 4 -> take(8); // KeyEvent
            case 5 -> { // PointerEvent: the high bit can signal an extra button byte.
                take(6);
                if (u8(1) >= 128) throw new IOException("Unsupported extended pointer event");
            }
            case 248 -> { // ClientFence
                take(9);
                if (u8(8) > 64) throw new IOException("Invalid fence length");
                take(9 + u8(8));
            }
            case 251 -> { // SetDesktopSize
                take(8);
                take(8 + 16 * u8(6));
            }
            case 255 -> { // QEMU extended key event
                take(2);
                if (u8(1) != 0) throw new IOException("Unknown QEMU message");
                take(12);
            }
            default -> throw new IOException("Unknown VNC viewer message");
        }
        return true;
    }

    private int u8(int index) {
        return Byte.toUnsignedInt(message[index]);
    }

    private void take(int size) throws IOException {
        if (message.length < size) message = Arrays.copyOf(message, size);
        in.readFully(message, end, size - end);
        end = size;
    }
}
