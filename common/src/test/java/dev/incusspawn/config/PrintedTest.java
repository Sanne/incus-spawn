package dev.incusspawn.config;

import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.util.TerminalText;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a command printed loses its credentials in every message it is put in (#3163). */
class PrintedTest {

    private static final String RAW = "fatal: could not read from https://bob:hunter2secret@git.example/x\n";
    private static final String SHOWN = "fatal: could not read from https://bob:<isx:redacted:url-credentials>@git.example/x";

    @Test
    void whateverMakesItTextScrubsIt() {
        var printed = Printed.of(RAW);
        assertEquals("Failed: " + SHOWN, "Failed: " + printed);
        assertEquals(SHOWN, String.valueOf(printed));
        assertEquals(SHOWN, "%s".formatted(printed));
        assertEquals(SHOWN, TerminalText.line(printed).toString());
        assertEquals(RAW, printed.forParsing());
    }

    /** A record's own toString, as a debug line or a test failure prints it, holds the streams too. */
    @Test
    void theResultAroundItIsScrubbedToo() {
        var result = new IncusClient.ExecResult(1, RAW, RAW);
        assertFalse(result.toString().contains("hunter2secret"), result.toString());
    }

    @Test
    void theErrorOfAFailedCommandIsScrubbed() {
        var failed = new IncusClient.ExecResult(128, "", RAW);
        var error = assertThrows(RuntimeException.class, () -> failed.assertSuccess("Failed to clone"));
        assertFalse(error.getMessage().contains("hunter2secret"), error.getMessage());
        assertTrue(error.getMessage().contains("Failed to clone"), error.getMessage());
    }

    /** The last line of a key cut from its header has no shape left, so it is taken from the whole, scrubbed. */
    @Test
    void aPartIsTakenFromTheScrubbedWhole() {
        var body = "b3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAAEbm9uZQAAAAAAAAABAAAAMwAAAAtzc2gtZW";
        var key = Printed.of("-----BEGIN OPENSSH PRIVATE KEY-----\n" + body + "\n" + body + "\n");
        assertFalse(key.scrubbed().lastLines(1).text().contains(body), key.scrubbed().lastLines(1).text());
    }

    @Test
    void nothingPrintedIsEmpty() {
        assertEquals("", Printed.of(null).forParsing());
        assertTrue(Printed.of(" \n").isBlank());
    }

    @Test
    void anEndIsShownFromItsFirstWholeLineOrRedraw() {
        var cut = "ter2secret@git.example/x";
        assertEquals("fatal", Printed.endOf(cut + "\nfatal").toString());
        assertEquals("42%", Printed.endOf(cut + "\r 41%\r 42%").toString(), "a progress bar prints no line feed");
        assertEquals("fatal", Printed.endOf(cut + "\r\nfatal").toString());
        assertEquals(Printed.LINE_LEFT_OUT, Printed.endOf(cut).toString());
        assertEquals(Printed.LINE_LEFT_OUT, Printed.endOf(cut + "\r\n").toString());
    }

    /** A terminal ignores a carriage return in a title or a link, which may end on a later line. */
    @Test
    void aCarriageReturnInAControlStringIsNoRedraw() {
        var cut = "ter2secret@git.example/x";
        assertEquals("fatal", Printed.endOf(cut + "\u001b]0;a\rb\nc\u0007 more\nfatal").toString());
        assertEquals("fatal", Printed.endOf("\u001b]0;a\rb\nc\u0007" + cut + "\nfatal").toString());
    }

    /** The cut line may hold what the scrub knows the next lines by, so it goes only after the scrub. */
    @Test
    void aCutLineIsLeftOutAfterTheScrubSoNothingItHidesIsShown() {
        // Built here, so that no secret scanner takes a fixture for a key
        var armour = "-".repeat(5);
        var end = armour + "END PRIVATE KEY" + armour;
        var hidden = "k".repeat(52);
        var before = "https://bob:hunter2secret@git.example/x cannot parse: ";
        for (var shape : List.of(armour + "BEGIN PRIVATE KEY" + armour + "\n" + hidden + "\n" + hidden + "\n" + end,
                armour + "BEGIN PRIVATE KEY" + armour + "\r\n" + hidden + "\r\n" + end + "\r",
                armour + "BEGIN \u001b[1mPRIVATE KEY" + armour + "\n" + hidden + "\n" + end,
                "Authorization: Bearer\n" + hidden)) {
            var printed = before + shape + "\nfatal\n";
            for (int cut = 0; cut <= before.length(); cut++) {
                var shown = Printed.endOf(printed.substring(cut)).toString();
                assertFalse(shown.contains(hidden) || shown.contains("cannot parse"), "cut at " + cut + ": " + shown);
                assertTrue(shown.endsWith("fatal"), "cut at " + cut + ": " + shown);
            }
        }
    }
}
