package dev.incusspawn.command;

import dev.incusspawn.proxy.ProxyService;
import dev.incusspawn.util.RollingLog;
import dev.incusspawn.util.TerminalText;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A foreground proxy that exits non-zero is explained in one banner (#1703): its cause, the log's
 * last lines under it, and, unless its configuration was at fault, how to get one that recovers.
 */
class ProxyStartAbnormalExitTest {

    @TempDir
    Path dir;

    @Test
    void theBannerHoldsTheLogsLastLinesAndTheAdvice() throws Exception {
        var log = dir.resolve("proxy.log");
        Files.write(log, IntStream.rangeClosed(1, 12).mapToObj(i -> "line " + i).toList());

        var lines = List.of(TerminalText.texts(ProxyStartCommand.abnormalExitLines(137, log)));

        assertEquals("Last lines of the proxy log (" + log + "):", lines.get(1));
        assertEquals("  line 3", lines.get(2), "the last ten lines, under what introduces them");
        assertEquals("  line 12", lines.get(11));
        assertTrue(lines.getLast().contains("isx proxy install"), lines::toString);
    }

    /** Right after a rollover the lines that explain the exit are in the file before. */
    @Test
    void aShortLogIsMadeUpFromTheOneBeforeIt() throws Exception {
        var log = dir.resolve("proxy.log");
        Files.write(RollingLog.older(log, 1), IntStream.rangeClosed(1, 12).mapToObj(i -> "old " + i).toList());
        Files.write(log, List.of("new 1", "new 2"));

        var lines = List.of(TerminalText.texts(ProxyStartCommand.abnormalExitLines(137, log)));

        assertEquals(List.of("  old 5", "  old 6", "  old 7", "  old 8", "  old 9", "  old 10", "  old 11", "  old 12",
                "  new 1", "  new 2", ""), lines.subList(2, 13));
    }

    /** A key's last line has no shape of its own, so the tail is scrubbed before it is cut into lines (#3163). */
    @Test
    void theLogsLinesHoldNoCredential() throws Exception {
        var log = dir.resolve("proxy.log");
        var body = "MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQC7";
        Files.writeString(log, "GET https://bob:hunter2secret@git.example/x\n-----BEGIN PRIVATE KEY-----\n" + body + "\n" + body + "\n");

        var shown = String.join("\n", TerminalText.texts(ProxyStartCommand.abnormalExitLines(137, log)));

        assertTrue(shown.contains("GET https://bob:"), shown);
        assertFalse(shown.contains("hunter2secret") || shown.contains(body), shown);
    }

    @Test
    void aLongLogLosesOnlyTheLineTheCutFellIn() throws Exception {
        var log = dir.resolve("proxy.log");
        Files.writeString(log, "x".repeat(70 * 1024) + "\nwhy it failed\nlast line\n");

        var lines = List.of(TerminalText.texts(ProxyStartCommand.abnormalExitLines(137, log)));

        assertEquals(List.of("  why it failed", "  last line"), lines.subList(2, 4));
    }

    /** The banner prints its lines as given, so a log line cannot drive the terminal. */
    @Test
    void aLogLineIsShownAsText() throws Exception {
        var log = dir.resolve("proxy.log");
        Files.writeString(log, "GET /\u001b]0;title\u0007x\n");

        var shown = ProxyStartCommand.abnormalExitLines(137, log)[2].text();

        assertTrue(shown.chars().noneMatch(c -> c == 0x1b || c == 0x07), shown);
    }

    @Test
    void aConfigurationErrorGetsNoAdviceToInstallTheService() {
        var lines = List.of(TerminalText.texts(ProxyStartCommand.abnormalExitLines(ProxyService.EXIT_CONFIG, dir.resolve("absent.log"))));

        assertEquals(List.of("", "Last lines of the proxy log (" + dir.resolve("absent.log") + "):",
                "  (no log file found)"), lines);
        assertFalse(String.join("\n", lines).contains("isx proxy install"));
    }
}
