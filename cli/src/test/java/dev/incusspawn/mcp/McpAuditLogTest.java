package dev.incusspawn.mcp;

import dev.incusspawn.Environment;
import dev.incusspawn.command.IsolatedHome;
import dev.incusspawn.util.RollingLog;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.file.Files;

import static org.junit.jupiter.api.Assertions.*;

/** The audit log of {@code isx mcp} keeps to a size, so a long-lived coordinator does not fill the disk. */
@ExtendWith(IsolatedHome.class)
class McpAuditLogTest {

    /** Small, so the test writes kilobytes: RollingLogTest covers the rollover itself, this that McpAuditLog rolls. */
    private static final int SIZE = 1000;

    @Test
    void aFullLogRollsOverAndKeepsItsNewestFiles() throws Exception {
        var log = Environment.mcpLogFile();
        Files.createDirectories(log.getParent());
        for (int i = 1; i <= McpAuditLog.KEPT + 1; i++) {
            // As if the log had filled up again since the last rollover
            Files.writeString(log, ("x".repeat(99) + "\n").repeat(SIZE / 100 + 1));
            McpAuditLog.record(SessionId.current(), "list_instances", null, null, 1, "ok", SIZE);
        }
        assertEquals(1, Files.readAllLines(log).size(), "the newest call starts a fresh file");
        assertTrue(Files.readString(log).contains("tool=list_instances"));
        for (int i = 1; i <= McpAuditLog.KEPT; i++) {
            assertTrue(Files.size(RollingLog.older(log, i)) <= SIZE + 512, "mcp.log." + i);
        }
        assertFalse(Files.exists(RollingLog.older(log, McpAuditLog.KEPT + 1)), "no more than KEPT older files");
    }

    @Test
    void anOutcomeIsScrubbedAndKeptOnOneLine() throws Exception {
        var token = "ghp_" + "aB".repeat(18);
        McpAuditLog.record(SessionId.current(), "start_instance", "x", null, 1,
                "failed: denied for " + token + "\n2026-12-09T00:00:00 session=forged tool=exec outcome=ok");
        var lines = Files.readAllLines(Environment.mcpLogFile());
        assertEquals(1, lines.size(), "a line break in an outcome forges a second entry: " + lines);
        assertFalse(lines.getFirst().contains(token), "the token reached the audit log");
    }
}
