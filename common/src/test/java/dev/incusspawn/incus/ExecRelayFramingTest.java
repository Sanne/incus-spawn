package dev.incusspawn.incus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.*;

/**
 * How a bulk exec stream is framed: what {@code isx ssh-proxy} relays for scp, and a git pack
 * exchange (#1643). Each frame and each socket read has a fixed cost, so a stream cut into small
 * frames, or read a header byte at a time, spent a core of the host on a transfer.
 */
class ExecRelayFramingTest {

    private static final String NAME = "relay";

    @Test
    @Timeout(10)
    void bulkStdinGoesInLargeFrames() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of()).servesExecs();
        var stdin = new byte[1024 * 1024];
        int exit = daemon.client().execBidirectional(NAME, 0, 0, "/", new String[]{"nc", "localhost", "22"},
                new ByteArrayInputStream(stdin), OutputStream.nullOutputStream(), OutputStream.nullOutputStream());

        assertEquals(0, exit);
        var frames = daemon.execStdinFrames();
        assertEquals(stdin.length, frames.stream().mapToInt(Integer::intValue).sum(), "every byte is sent");
        assertTrue(frames.size() <= 32,
                () -> "1 MiB of stdin should take at most 32 frames, took " + frames.size() + " of " + frames.getFirst());
    }

    /** Counts the writes reaching the socket. */
    private static final class CountingOutput extends ByteArrayOutputStream {
        int writes;

        @Override
        public synchronized void write(byte[] b, int off, int len) {
            writes++;
            super.write(b, off, len);
        }

        @Override
        public synchronized void write(int b) {
            writes++;
            super.write(b);
        }
    }

    @Test
    void maskedFrameIsOneWriteThatUnmasksToItsPayload() throws IOException {
        var data = new byte[70_010];
        new java.util.Random(1643).nextBytes(data);
        var buf = new byte[0];
        for (int length : new int[]{0, 1, 7, 8, 9, 125, 126, 127, 4096, 65535, 65536, 70_001}) {
            var out = new CountingOutput();
            buf = UnixSocketTransport.wsSendMasked(out, buf, 0x2, data, 9, length);
            assertEquals(1, out.writes, "a frame of " + length + " bytes is one write");
            assertArrayEquals(Arrays.copyOfRange(data, 9, 9 + length), unmask(out.toByteArray()),
                    "payload of " + length + " bytes");
        }
    }

    @Test
    void frameBufferGrowthStopsAtTheLargestStdinFrame() throws IOException {
        var out = OutputStream.nullOutputStream();
        var data = new byte[IncusApi.STDIN_CHUNK + 1];
        var buf = UnixSocketTransport.wsSendMasked(out, new byte[0], 0x2, data, 0, IncusApi.STDIN_CHUNK * 5 / 16);
        buf = UnixSocketTransport.wsSendMasked(out, buf, 0x2, data, 0, IncusApi.STDIN_CHUNK * 7 / 16);
        assertEquals(2 * (IncusApi.STDIN_CHUNK * 5 / 16 + 14), buf.length, "below the cap it doubles");
        buf = UnixSocketTransport.wsSendMasked(out, buf, 0x2, data, 0, IncusApi.STDIN_CHUNK * 15 / 16);
        buf = UnixSocketTransport.wsSendMasked(out, buf, 0x2, data, 0, IncusApi.STDIN_CHUNK);
        assertEquals(IncusApi.STDIN_CHUNK + 14, buf.length, "doubling is capped at a full stdin frame");
        buf = UnixSocketTransport.wsSendMasked(out, buf, 0x2, data, 0, data.length);
        assertEquals(data.length + 14, buf.length, "a larger frame still fits");
    }

    /** The payload of one masked client frame, unmasked byte by byte as RFC 6455 §5.3 says. */
    private static byte[] unmask(byte[] frame) {
        assertEquals(0x82, frame[0] & 0xFF, "FIN + binary");
        assertEquals(0x80, frame[1] & 0x80, "client frames are masked");
        long length = frame[1] & 0x7F;
        int pos = 2;
        if (length == 126) {
            length = ((frame[2] & 0xFF) << 8) | (frame[3] & 0xFF);
            pos = 4;
        } else if (length == 127) {
            length = 0;
            for (int i = 0; i < 8; i++) length = (length << 8) | (frame[2 + i] & 0xFF);
            pos = 10;
        }
        var mask = Arrays.copyOfRange(frame, pos, pos + 4);
        pos += 4;
        assertEquals(frame.length - pos, length, "length field");
        var payload = new byte[(int) length];
        for (int i = 0; i < payload.length; i++) payload[i] = (byte) (frame[pos + i] ^ mask[i % 4]);
        return payload;
    }

    /** Counts the reads reaching the socket. */
    private static final class CountingInput extends ByteArrayInputStream {
        int reads;

        CountingInput(byte[] bytes) {
            super(bytes);
        }

        @Override
        public synchronized int read() {
            reads++;
            return super.read();
        }

        @Override
        public synchronized int read(byte[] b, int off, int len) {
            reads++;
            return super.read(b, off, len);
        }
    }

    /** The two ways an exec download reads its frames: whole, or streamed to the destination. */
    enum FrameRead {
        WHOLE {
            @Override
            boolean next(UnixSocketTransport.SocketInput in) throws IOException {
                return UnixSocketTransport.wsReadFrame(in, p -> {}) != null;
            }
        },
        STREAMED {
            @Override
            boolean next(UnixSocketTransport.SocketInput in) throws IOException {
                return UnixSocketTransport.wsStreamFrame(in, p -> {}, OutputStream.nullOutputStream());
            }
        };

        abstract boolean next(UnixSocketTransport.SocketInput in) throws IOException;
    }

    @ParameterizedTest
    @EnumSource(FrameRead.class)
    void frameHeadersCostNoReadOfTheirOwn(FrameRead read) throws IOException {
        var wire = new ByteArrayOutputStream();
        for (int i = 0; i < 1000; i++) {
            wire.write(0x82);
            wire.write(100);
            wire.writeBytes(new byte[100]);
        }
        var raw = new CountingInput(wire.toByteArray());
        var in = new UnixSocketTransport.SocketInput(raw);
        int frames = 0;
        while (read.next(in)) frames++;

        assertEquals(1000, frames);
        assertTrue(raw.reads <= 5, "102 KB of frames should take a few socket reads, took " + raw.reads);
    }

    @Test
    void aSocketOfSmallMessagesKeepsItsFirstBuffer() throws IOException {
        // What a control socket reads: the handshake's answer, then a small frame now and then,
        // each arriving on its own.
        var arrivals = new java.util.ArrayDeque<byte[]>();
        arrivals.add("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n\r\n"
                .getBytes(java.nio.charset.StandardCharsets.US_ASCII));
        for (int i = 0; i < 100; i++) {
            var frame = new byte[2 + 120];
            frame[0] = (byte) 0x82;
            frame[1] = 120;
            arrivals.add(frame);
        }
        var largestAsked = new int[1];
        var raw = new InputStream() {
            @Override
            public int read() {
                throw new UnsupportedOperationException();
            }

            @Override
            public int read(byte[] b, int off, int len) {
                largestAsked[0] = Math.max(largestAsked[0], len);
                var next = arrivals.poll();
                if (next == null) return -1;
                System.arraycopy(next, 0, b, off, next.length);
                return next.length;
            }
        };
        var in = new UnixSocketTransport.SocketInput(raw);
        assertEquals(101, HttpResponseReader.readHead(in).statusCode());
        int frames = 0;
        while (UnixSocketTransport.wsReadFrame(in, p -> {}) != null) frames++;

        assertEquals(100, frames);
        assertEquals(UnixSocketTransport.FIRST_READ_BUFFER, largestAsked[0],
                "a socket of small messages reads into its first buffer, never a 64 KiB one");
    }

    @ParameterizedTest
    @EnumSource(FrameRead.class)
    void aStreamOfLargerFramesGrowsTheReadAhead(FrameRead read) throws IOException {
        var wire = new ByteArrayOutputStream();
        int frameBytes = 8 * 1024; // above the first buffer, below a full read-ahead
        for (int i = 0; i < 500; i++) {
            wire.write(0x82);
            wire.write(126);
            wire.write(frameBytes >> 8);
            wire.write(frameBytes & 0xFF);
            wire.writeBytes(new byte[frameBytes]);
        }
        var raw = new CountingInput(wire.toByteArray());
        var in = new UnixSocketTransport.SocketInput(raw);
        while (read.next(in)) {}

        // Stuck at the first 4 KiB it would take two or three reads a frame.
        int full = wire.size() / UnixSocketTransport.READ_BUFFER;
        assertTrue(raw.reads <= full + 4, "4 MB of 8 KiB frames should take about " + full
                + " socket reads, took " + raw.reads);
    }

    @Test
    @Timeout(10)
    void unreadBytesAreReportedWhileAReaderWaits() throws Exception {
        var release = new CountDownLatch(1);
        var parked = new CountDownLatch(1);
        var raw = new InputStream() {
            private boolean sent;

            @Override
            public int read() {
                throw new UnsupportedOperationException();
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (!sent) {
                    sent = true;
                    b[off] = 1;
                    b[off + 1] = 2;
                    return 2;
                }
                parked.countDown();
                try {
                    release.await();
                } catch (InterruptedException e) {
                    throw new IOException(e);
                }
                return -1;
            }

            @Override
            public int available() {
                return 0;
            }
        };
        var in = new UnixSocketTransport.SocketInput(raw);
        assertEquals(1, in.read());
        assertEquals(1, in.available(), "the byte read ahead is unread");
        assertEquals(2, in.read());

        var reader = Thread.ofVirtual().start(() -> {
            try {
                in.read();
            } catch (IOException ignored) {}
        });
        parked.await();
        // The output drain asks this while the reader is parked in read(): it must answer, not wait.
        assertEquals(0, in.available());
        release.countDown();
        reader.join();
    }

    @Test
    void streamedFramesDeliverExactBytesAndHandleControlFrames() throws IOException {
        var wire = new ByteArrayOutputStream();
        var expected = new ByteArrayOutputStream();
        var rng = new java.util.Random(2026);
        int[] sizes = {0, 1, 125, 126, 4096, 32_768, 70_000};
        for (int size : sizes) {
            byte[] payload = new byte[size];
            rng.nextBytes(payload);
            expected.writeBytes(payload);
            writeServerFrame(wire, 0x2, payload);
            // Interleave a PING and a PONG between data frames.
            writeServerFrame(wire, 0x9, "hi".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            writeServerFrame(wire, 0xA, new byte[0]);
        }
        // A text frame and a continuation are data too; a reserved opcode's payload is skipped.
        byte[] text = "text".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        byte[] continuation = "more".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        writeServerFrame(wire, 0x3, new byte[300]);
        writeServerFrame(wire, 0x1, text);
        writeServerFrame(wire, 0x0, continuation);
        expected.writeBytes(text);
        expected.writeBytes(continuation);
        // Close frame ends the stream cleanly.
        writeServerFrame(wire, 0x8, new byte[]{0x03, (byte) 0xE8});

        var in = new UnixSocketTransport.SocketInput(new ByteArrayInputStream(wire.toByteArray()));
        var out = new ByteArrayOutputStream();
        int[] pings = {0};
        int[] pongs = {0};
        var control = new UnixSocketTransport.ControlFrames() {
            @Override public void ping(byte[] payload) { pings[0]++; }
            @Override public void pong() { pongs[0]++; }
        };

        int dataFrames = 0;
        while (UnixSocketTransport.wsStreamFrame(in, control, out)) {
            dataFrames++;
        }

        assertEquals(sizes.length + 2, dataFrames);
        assertEquals(sizes.length, pings[0]);
        assertEquals(sizes.length, pongs[0]);
        assertArrayEquals(expected.toByteArray(), out.toByteArray());
    }

    @Test
    void streamedFrameThrowsEofWhenCutOffMidPayload() throws IOException {
        var wire = new ByteArrayOutputStream();
        wire.write(0x82);
        wire.write(126);
        wire.write(0x04); // 1024 bytes declared
        wire.write(0x00);
        wire.writeBytes(new byte[500]); // only 500 bytes present

        var in = new UnixSocketTransport.SocketInput(new ByteArrayInputStream(wire.toByteArray()));
        assertThrows(java.io.EOFException.class,
                () -> UnixSocketTransport.wsStreamFrame(in, p -> {}, OutputStream.nullOutputStream()));
    }

    private static void writeServerFrame(ByteArrayOutputStream wire, int opcode, byte[] payload) {
        wire.write(0x80 | opcode);
        int len = payload.length;
        if (len < 126) {
            wire.write(len);
        } else if (len < 65536) {
            wire.write(126);
            wire.write(len >> 8);
            wire.write(len & 0xFF);
        } else {
            wire.write(127);
            for (int i = 7; i >= 0; i--) wire.write((int) (((long) len >> (8 * i)) & 0xFF));
        }
        wire.writeBytes(payload);
    }
}
