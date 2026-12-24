package dev.incusspawn.util;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TailBufferTest {

    private static void write(TailBuffer b, String s) {
        var bytes = s.getBytes(StandardCharsets.UTF_8);
        b.write(bytes, 0, bytes.length);
    }

    @Test
    void shortOutputIsKeptWhole() {
        var b = new TailBuffer(16);
        write(b, "hello\nworld\n");
        assertEquals("hello\nworld\n", b.text().forParsing());
        assertEquals(12, b.total());
        assertFalse(b.truncated());
        assertEquals("world", b.lastLine());
    }

    @Test
    void longOutputKeepsTheEndAndCountsTheRest() {
        var b = new TailBuffer(8);
        for (int i = 0; i < 1000; i++) write(b, "line " + i + "\n");
        assertTrue(b.truncated());
        assertEquals("ne 999\n", b.text().forParsing().substring(1));
        assertEquals(8, b.text().forParsing().length());
        assertEquals("", b.lastLine(), "the only line kept lost its start");
        assertTrue(b.total() > 8000);
    }

    @Test
    void lastLineSkipsBlankAndUnicodeWhitespaceLinesAndCapsLength() {
        var b = new TailBuffer(1024);
        write(b, "  first line  \n");
        write(b, "   \t\r\n");
        write(b, "\u2003\u2003\n"); // em spaces are stripped by String.strip()
        assertEquals("first line", b.lastLine());

        var longLine = "x".repeat(300) + "\n";
        write(b, longLine);
        assertEquals(200, b.lastLine().length());

        // Single-byte writes update lastLine once terminated
        for (byte c : "done\n".getBytes(StandardCharsets.UTF_8)) b.write(c);
        assertEquals("done", b.lastLine());
    }

    /** No cut, at 200 characters or by the capacity, and no line still being printed shows part of a password. */
    @Test
    void lastLineHoldsNoUrlPassword() {
        var b = new TailBuffer(1024);
        write(b, "x".repeat(170) + " https://bob:hunter2secret" + "z".repeat(40) + "@git.example/x\n");
        assertFalse(b.lastLine().contains("hunter2"), b.lastLine());
        write(b, "cloning\nhttps://bob:hunter2");
        assertEquals("cloning", b.lastLine());

        var small = new TailBuffer(32);
        write(small, "https://bob:hunter2secret@git.example/x\n");
        assertEquals("", small.lastLine());
    }
}
