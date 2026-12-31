package dev.incusspawn.command;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Gate both directions of this connection, not a probe of a possibly different server. */
final class VncHandshake extends OutputStream {
    private static final byte[] VERSION = "RFB 003.008\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte[] VERSION_33 = "RFB 003.003\n".getBytes(StandardCharsets.US_ASCII);
    private static final byte VNC_AUTH = 2;
    private static final byte[] OFFER = {1, VNC_AUTH};
    private static final byte[] SELECTION_33 = {0, 0, 0, VNC_AUTH};
    private final CountDownLatch banner = new CountDownLatch(1);
    private final CountDownLatch offer = new CountDownLatch(1);
    private final Socket viewer;
    private final OutputStream out;
    private volatile byte[] security;
    private int received;
    private volatile boolean ready;

    VncHandshake(Socket viewer) throws IOException {
        this.viewer = viewer;
        viewer.setTcpNoDelay(true);
        viewer.setSoTimeout(10000);
        out = viewer.getOutputStream();
    }

    boolean ready() {
        return ready;
    }

    @Override
    public void write(int b) throws IOException {
        write(new byte[]{(byte) b}, 0, 1);
    }

    @Override
    public void write(byte[] bytes, int off, int len) throws IOException {
        try {
            while (len > 0 && offer.getCount() != 0) {
                boolean version = received < VERSION.length;
                var expected = version ? VERSION : security;
                int index = version ? received : received - VERSION.length;
                if (expected == null || bytes[off++] != expected[index]) throw new IOException();
                len--;
                received++;
                if (index + 1 == expected.length) {
                    out.write(expected);
                    (version ? banner : offer).countDown();
                }
            }
            if (len > 0 && !viewer.isClosed()) out.write(bytes, off, len);
        } catch (IOException e) {
            viewer.close();
            banner.countDown();
            offer.countDown();
            // After negotiation, keep draining nc even if a frame outlives the viewer.
            // Otherwise a full output pipe prevents nc from exiting and blocks the next viewer.
            if (!ready) throw e;
        }
    }

    InputStream fromViewer() throws IOException {
        var in = new java.io.BufferedInputStream(viewer.getInputStream());
        var messages = new VncViewerInput(in);
        return new InputStream() {
            private byte[] reply;
            private int sent;

            @Override
            public int read() throws IOException {
                var b = new byte[1];
                return read(b) < 0 ? -1 : Byte.toUnsignedInt(b[0]);
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (len == 0) return 0;
                try {
                    if (ready) return messages.read(b, off, len);
                    if (reply == null) {
                        if (!banner.await(10, TimeUnit.SECONDS)) return -1;
                        var version = in.readNBytes(VERSION.length);
                        if (Arrays.equals(version, VERSION)) security = OFFER;
                        else if (Arrays.equals(version, VERSION_33)) security = SELECTION_33;
                        else return -1;
                        reply = version;
                    }
                    if (sent < reply.length) {
                        int n = Math.min(len, reply.length - sent);
                        System.arraycopy(reply, sent, b, off, n);
                        sent += n;
                        return n;
                    }
                    if (!offer.await(10, TimeUnit.SECONDS)) return -1;
                    // In 3.3 the server selects the type. The next viewer byte is already payload.
                    if (security == OFFER && in.read() != VNC_AUTH) return -1;
                    viewer.setSoTimeout(0);
                    ready = true;
                    if (security == SELECTION_33) return messages.read(b, off, len);
                    b[off] = VNC_AUTH;
                    return 1;
                } catch (IOException e) {
                    viewer.close();
                    throw e;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return -1;
                }
            }
        };
    }
}
