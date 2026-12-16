package dev.incusspawn.util;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class ByteLinesTest {

    /** Split as BufferedReader.readLine splits: on LF, CR and CRLF, a final line unterminated. */
    @Test
    void splitsOnEveryLineEndReadLineAccepts() throws IOException {
        assertEquals(List.of("a", "b", "c", "", "d"), lines("a\nb\r\nc\r\rd"));
        assertEquals(List.of("a", ""), lines("a\r\n\n"));
        assertEquals(List.of(), lines(""));
    }

    @Test
    void handlesLinesSpanningBufferBoundariesAndSplitCrLf() throws IOException {
        var longA = "a".repeat(8191); // puts '\r' at index 8191 and '\n' at 8192 across the 8 KiB buffer boundary
        var longB = "b".repeat(20_000);
        assertEquals(List.of(longA, longB, "tail"), lines(longA + "\r\n" + longB + "\ntail"));
        assertEquals(List.of("only"), lines("only\r"));
    }

    @Test
    void rejectsLinesExceedingMaxLength() throws IOException {
        try (var lines = new ByteLines(new ByteArrayInputStream("1234567890\n".getBytes(StandardCharsets.US_ASCII)), 8)) {
            org.junit.jupiter.api.Assertions.assertThrows(IOException.class, lines::next);
        }
        try (var lines = new ByteLines(new ByteArrayInputStream("12345678\n".getBytes(StandardCharsets.US_ASCII)), 8)) {
            assertEquals("12345678", new String(lines.next(), StandardCharsets.US_ASCII));
        }
    }

    private static List<String> lines(String text) throws IOException {
        var out = new ArrayList<String>();
        try (var lines = new ByteLines(new ByteArrayInputStream(text.getBytes(StandardCharsets.US_ASCII)))) {
            byte[] line;
            while ((line = lines.next()) != null) out.add(new String(line, StandardCharsets.US_ASCII));
        }
        return out;
    }
}
