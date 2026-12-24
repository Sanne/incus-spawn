package dev.incusspawn.incus;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

/** {@link CapturedOutput}: a captured stream is held whole up to its bound, then by its two ends. */
class CapturedOutputTest {

    private static void write(CapturedOutput out, String text) {
        var bytes = text.getBytes(StandardCharsets.US_ASCII);
        out.write(bytes, 0, bytes.length);
    }

    @Test
    void outputWithinTheBoundIsKeptWhole() {
        var out = new CapturedOutput(8);
        write(out, "abc");
        write(out, "defgh");
        assertEquals("abcdefgh", out.text().forParsing());
        assertEquals(8, out.total());
    }

    @Test
    void outputUpToTwiceTheBoundLeavesNothingOut() {
        var out = new CapturedOutput(4);
        write(out, "abcdefgh");
        assertEquals("abcdefgh", out.text().forParsing(), "the head and the tail meet");
    }

    @Test
    void aCharacterAcrossTheTwoEndsOfWholeOutputStaysWhole() {
        var out = new CapturedOutput(4);
        var bytes = "abc\u00e9fg".getBytes(StandardCharsets.UTF_8); // the é's two bytes straddle the head's end
        out.write(bytes, 0, bytes.length);
        assertEquals("abc\u00e9fg", out.text().forParsing());
    }

    @Test
    void outputPastTwiceTheBoundKeepsBothEndsAndSaysHowMuchWasLeftOut() {
        var out = new CapturedOutput(4);
        write(out, "abcd"); // the head
        for (char c = 'e'; c <= 'z'; c++) write(out, String.valueOf(c)); // one byte at a time round the ring
        assertEquals("abcd\n[isx left out 18 bytes of this output]\nwxyz", out.text().forParsing());
        assertEquals(26, out.total());
    }

    @Test
    void aWriteLongerThanTheTailKeepsItsLastBytes() {
        var out = new CapturedOutput(4);
        write(out, "ab");
        write(out, "cdefghijklmnop");
        assertEquals("abcd\n[isx left out 8 bytes of this output]\nmnop", out.text().forParsing());
    }

    @Test
    void writesThatWrapTheRingKeepTheirOrder() {
        var out = new CapturedOutput(4);
        write(out, "abcd");
        write(out, "efg");
        write(out, "hij"); // wraps: the tail is ghij
        assertEquals("abcd\n[isx left out 2 bytes of this output]\nghij", out.text().forParsing());
    }

    @Test
    void aSingleByteWriteCounts() {
        var out = new CapturedOutput(2);
        for (char c : "abcde".toCharArray()) out.write(c);
        assertEquals("ab\n[isx left out 1 bytes of this output]\nde", out.text().forParsing());
    }

    /** A credential the gap falls in is shown on neither side of it (#3594). */
    @Test
    void aCredentialTheGapFellInIsShownOnNeitherSide() {
        var out = new CapturedOutput(60);
        write(out, "cloning the repository now, it takes a while\nhttps://bob:hun"); // 59
        write(out, "t" + "x\n".repeat(200));
        write(out, "https://bob:hunter2secret@git.example/x\nfatal: it broke at last\n");
        var shown = out.text().toString();
        assertTrue(shown.startsWith("cloning the repository now, it takes a while\n"), shown);
        assertTrue(shown.endsWith("fatal: it broke at last"), shown);
        assertFalse(shown.contains("hun") || shown.contains("secret"), shown);
        assertTrue(out.text().forParsing().contains("hunt"), "handed on as printed");
    }
}
