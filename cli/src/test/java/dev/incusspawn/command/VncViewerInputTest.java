package dev.incusspawn.command;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class VncViewerInputTest {
    @Test
    void variableMessagesKeepTheirBoundariesAcrossShortReads() throws IOException {
        var wire = new ByteArrayOutputStream();
        var expected = new ByteArrayOutputStream();
        wire.write(new byte[17]);
        expected.write(new byte[17]);
        for (byte[] event : new byte[][]{
                frame(0, 20), frame(2, 4 + 4 * 256, 0, 1, 0), frame(3, 10), frame(4, 8), frame(5, 6),
                frame(150, 10), frame(248, 12, 0, 0, 0, 0, 0, 0, 0, 3),
                frame(251, 40, 0, 0, 0, 0, 0, 2, 0), frame(255, 12, 0)}) {
            wire.write(event);
            expected.write(event);
            wire.write(new byte[]{6, 0, 0, 0, 0, 0, 0, 2, 4, 6});
        }
        var input = new VncViewerInput(new ByteArrayInputStream(wire.toByteArray()));
        var actual = new ByteArrayOutputStream();
        var buf = new byte[8];
        for (int n; (n = input.read(buf, 1, 3)) != -1;) actual.write(buf, 1, n);
        assertArrayEquals(expected.toByteArray(), actual.toByteArray());
    }

    @Test
    void removesExtendedMouseNegotiationWithoutLosingOtherEncodingsOrTheNextEvent() throws IOException {
        var wire = new ByteArrayOutputStream();
        wire.write(new byte[17]);
        wire.write(new byte[]{2, 0, 0, 4, 0, 0, 0, 7, -1, -1, -2, -60, 0, 0, 0, 0, -1, -1, -2, -60});
        wire.write(new byte[]{2, 0, 0, 1, -1, -1, -2, -60});
        wire.write(new byte[]{6, 0, 0, 0, 0, 0, 0, 1, 42, 5, 1, 0, 3, 0, 4});
        var input = new VncViewerInput(new ByteArrayInputStream(wire.toByteArray()));
        input.skipNBytes(17);
        assertArrayEquals(new byte[]{2, 0, 0, 2, 0, 0, 0, 7, 0, 0, 0, 0,
                2, 0, 0, 0, 5, 1, 0, 3, 0, 4}, input.readAllBytes());
    }

    private static byte[] frame(int type, int size, int... fields) {
        var bytes = new byte[size];
        Arrays.fill(bytes, (byte) 6);
        bytes[0] = (byte) type;
        for (int i = 0; i < fields.length; i++) bytes[i + 1] = (byte) fields[i];
        return bytes;
    }

    @Test
    void refusesTruncatedAndAmbiguousMessagesWithoutForwardingTheirHeaders() throws IOException {
        for (byte[] malformed : new byte[][]{
                {2, 0, 0, 1}, {6, 0, 0, 0, 0, 0, 0, 3, 42}, {6, 0, 0, 0, -128, 0, 0, 0},
                {5, -128, 0, 0, 0, 0}, {-1, 1}, {-8, 0, 0, 0, 0, 0, 0, 0, 65}}) {
            var wire = new ByteArrayOutputStream();
            wire.write(new byte[17]);
            wire.write(malformed);
            var input = new VncViewerInput(new ByteArrayInputStream(wire.toByteArray()));
            input.skipNBytes(17);
            assertThrows(IOException.class, input::read);
        }
    }
}
