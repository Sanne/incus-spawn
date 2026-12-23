package dev.incusspawn.config;

import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.util.TerminalText;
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
}
