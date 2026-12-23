package dev.incusspawn;

import dev.incusspawn.lifecycle.TempHome;
import dev.incusspawn.util.RollingLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.file.Files;

import static org.junit.jupiter.api.Assertions.*;

/** The client log keeps to a size, so a host used for years does not fill its disk with it. */
@ExtendWith(TempHome.class)
class ClientLogTest {

    @Test
    void aFullLogRollsOverAndKeepsItsNewestFiles() throws Exception {
        var log = Environment.clientLogFile();
        Files.createDirectories(log.getParent());
        for (int i = 1; i <= ClientLog.KEPT + 1; i++) {
            // As if the log had filled up again since the last rollover
            Files.writeString(log, (filler(i).repeat(99) + "\n").repeat((int) (ClientLog.MAX_FILE_BYTES / 100) + 1));
            ClientLog.debug("line " + i);
        }
        assertEquals(1, Files.readAllLines(log).size(), "the newest line starts a fresh file");
        assertTrue(Files.readString(log).contains("[DEBUG] line " + (ClientLog.KEPT + 1)));
        for (int i = 1; i <= ClientLog.KEPT; i++) {
            var older = RollingLog.older(log, i);
            assertTrue(Files.size(older) <= ClientLog.MAX_FILE_BYTES + 512, "client.log." + i);
            // client.log.1 is the newest older file, the one filled last
            assertTrue(Files.readString(older).startsWith(filler(ClientLog.KEPT + 2 - i)), "client.log." + i + " is in order");
        }
        assertFalse(Files.exists(RollingLog.older(log, ClientLog.KEPT + 1)), "no more than KEPT older files");
    }

    /** The text that fills the log on round {@code i}, so each older file shows which round it was. */
    private static String filler(int i) {
        return String.valueOf((char) ('a' + i));
    }

    @Test
    void aLogUnderItsSizeIsAppendedTo() throws Exception {
        ClientLog.warn("first");
        ClientLog.debug("second");
        var lines = Files.readAllLines(Environment.clientLogFile());
        assertEquals(2, lines.size());
        assertTrue(lines.get(0).endsWith("[WARN] first"));
        assertTrue(lines.get(1).endsWith("[DEBUG] second"));
        assertFalse(Files.exists(RollingLog.older(Environment.clientLogFile(), 1)));
    }

    @Test
    void aCredentialInALineIsNotWritten() throws Exception {
        ClientLog.warn("cannot fetch https://bob:hunter2secret@git.example/x");
        var written = Files.readString(Environment.clientLogFile());
        assertFalse(written.contains("hunter2secret"), written);
        assertTrue(written.contains("https://bob:<isx:redacted:url-credentials>@git.example/x"), written);
    }
}
