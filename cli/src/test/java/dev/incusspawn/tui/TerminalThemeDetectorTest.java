package dev.incusspawn.tui;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The marker that remembers a terminal that did not say whether it is dark. */
class TerminalThemeDetectorTest {

    private static final Instant NOW = Instant.parse("2026-12-12T12:00:00Z");
    private static final Map<String, String> ENV = Map.of("TERM", "xterm-256color");

    @TempDir
    Path dir;

    private Boolean probe(Instant now, Boolean answer) {
        return TerminalThemeDetector.probeDark(ENV::get, dir.resolve("terminal-theme"), now, () -> answer);
    }

    @Test
    void aSilentTerminalIsNotAskedAgainForADay() {
        assertNull(probe(NOW, null));
        assertNull(probe(NOW.plus(Duration.ofHours(1)), true), "remembered as silent, so not asked");
        assertEquals(Boolean.TRUE, probe(NOW.plus(TerminalThemeDetector.SILENCE_REMEMBERED).plusSeconds(1), true));
    }

    @Test
    void aLinkAtTheMarkersNameIsReplacedNeverWrittenThrough() throws Exception {
        probe(NOW, null);
        Path marker;
        try (var files = Files.list(dir.resolve("terminal-theme"))) {
            marker = files.filter(f -> f.getFileName().toString().startsWith("unanswered-")).findFirst().orElseThrow();
        }
        Files.delete(marker);
        var elsewhere = Files.writeString(dir.resolve("elsewhere"), "someone's file");
        Files.setLastModifiedTime(elsewhere, FileTime.from(NOW.minus(Duration.ofDays(30))));
        Files.createSymbolicLink(marker, elsewhere);

        assertNull(probe(NOW, null));

        assertEquals("someone's file", Files.readString(elsewhere), "the link's target is not emptied");
        assertFalse(Files.isSymbolicLink(marker));
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(marker)));
    }
}
