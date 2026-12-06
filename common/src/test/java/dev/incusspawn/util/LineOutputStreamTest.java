package dev.incusspawn.util;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LineOutputStreamTest {

    @Test
    void splitsBulkAndChunkedWritesAndStripsCarriageReturns() throws Exception {
        var seen = new ArrayList<String>();
        try (var out = new LineOutputStream(seen::add)) {
            out.write("first\r\n\nsecond\npar".getBytes(StandardCharsets.UTF_8));
            out.write("tial\r\ntrailing".getBytes(StandardCharsets.UTF_8));
        }
        assertEquals(List.of("first", "second", "partial", "trailing"), seen);
    }

    @Test
    void keepBlankDeliversEmptyLinesAcrossCrLfAndLf() throws Exception {
        var seen = new ArrayList<String>();
        try (var out = new LineOutputStream(seen::add, true)) {
            out.write("a\r\n\r\n\nb\n".getBytes(StandardCharsets.UTF_8));
        }
        assertEquals(List.of("a", "", "", "b"), seen);
    }

    @Test
    void preservesMultiByteUtf8SplitAcrossWrites() throws Exception {
        var seen = new ArrayList<String>();
        var bytes = "café\n".getBytes(StandardCharsets.UTF_8);
        try (var out = new LineOutputStream(seen::add)) {
            out.write(bytes, 0, 4); // splits the 2-byte UTF-8 sequence for 'é'
            out.write(bytes, 4, bytes.length - 4);
        }
        assertEquals(List.of("café"), seen);
    }
}
