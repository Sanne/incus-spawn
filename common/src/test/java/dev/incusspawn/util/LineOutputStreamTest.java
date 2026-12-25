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

    /** An output lost before its end may be cut inside a credential, unless it ends in blank space (#3597). */
    @Test
    void anUnfinishedLineIsDroppedUnlessItIsAPrompt() throws Exception {
        for (var last : List.of("https://bob:hun", "Password: ")) {
            var seen = new ArrayList<String>();
            try (var out = new LineOutputStream(seen::add)) {
                out.write(("one\n" + last).getBytes(StandardCharsets.UTF_8));
                out.dropUnfinishedLine();
            }
            assertEquals(last.endsWith(" ") ? List.of("one", last) : List.of("one"), seen);
        }
    }

    /** Cut inside a URL's password, the start alone is not recognized as a credential (#3594). */
    @Test
    void aLineOverTheLimitLosesTheWordItIsCutIn() throws Exception {
        var start = "x".repeat(LineOutputStream.MAX_LINE_BYTES - 15) + " ";
        var line = (start + "https://bob:hunter2secret@git.example/x\nnext\n").getBytes(StandardCharsets.UTF_8);
        for (int chunk : new int[] {line.length, 64 * 1024}) {
            var seen = new ArrayList<String>();
            try (var out = new LineOutputStream(seen::add)) {
                for (int i = 0; i < line.length; i += chunk) out.write(line, i, Math.min(chunk, line.length - i));
            }
            assertEquals(List.of(start + "... (cut)", "next"), seen);
        }
    }
}
