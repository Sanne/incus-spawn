package dev.incusspawn.mcp;

import dev.incusspawn.Environment;
import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.RollingLog;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;

/**
 * What agents did through {@code isx mcp}, one line per tool call, in
 * {@code ~/.local/state/incus-spawn/mcp.log}. Commands and instructions are scrubbed of
 * anything shaped like a credential before they are written, and so are outcomes. The file rolls over at
 * {@link #MAX_FILE_BYTES}, keeping {@link #KEPT} older ones as {@code mcp.log.1} and up, so a
 * coordinator that runs for months does not fill the host's disk.
 */
final class McpAuditLog {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss", java.util.Locale.ROOT);
    private static final int MAX_DETAIL = 500;
    /** Thousands of calls even of the longest lines (two bounded fields); a call's line is usually under 200 bytes. */
    static final long MAX_FILE_BYTES = 8L * 1024 * 1024;
    static final int KEPT = 3;

    private McpAuditLog() {}

    static void record(SessionId session, String tool, String instance, String detail,
                       long millis, String outcome) {
        record(session, tool, instance, detail, millis, outcome, MAX_FILE_BYTES);
    }

    /** As above, rolling over at {@code maxFileBytes}: a test's small size. */
    static void record(SessionId session, String tool, String instance, String detail,
                       long millis, String outcome, long maxFileBytes) {
        record(session.toString(), tool, instance, detail, millis, outcome, maxFileBytes);
    }

    /** As above, for a session that is no {@link SessionId}: a workshop's ({@link WorkshopBinding#label}). */
    static void record(String session, String tool, String instance, String detail, long millis, String outcome) {
        record(session, tool, instance, detail, millis, outcome, MAX_FILE_BYTES);
    }

    private static void record(String session, String tool, String instance, String detail,
                               long millis, String outcome, long maxFileBytes) {
        var text = clean(detail);
        var line = LocalDateTime.now().format(FMT) + " session=" + session + " tool=" + tool
                + (instance != null ? " instance=" + instance : "")
                + " outcome=" + clean(outcome) + " ms=" + millis
                + (text.isEmpty() ? "" : " detail=" + text);
        try {
            // Resolved per call: a path held in a static would be baked into the native image.
            RollingLog.append(Environment.mcpLogFile(), line, maxFileBytes, KEPT);
        } catch (IOException e) {
            McpLog.log("could not write the audit log: " + e.getMessage());
        }
    }

    /**
     * {@code text} scrubbed of credentials, on one line and bounded. An outcome can carry an error's
     * message, which may hold a token or a line break that would forge a second entry.
     */
    private static String clean(String text) {
        if (text == null) return "";
        var line = OutputFormat.oneLine(SecretRedactor.scrubText(text, Map.of()).text());
        if (line.length() <= MAX_DETAIL) return line;
        // Never cut between the halves of a surrogate pair
        int end = Character.isHighSurrogate(line.charAt(MAX_DETAIL - 1)) ? MAX_DETAIL - 1 : MAX_DETAIL;
        return line.substring(0, end) + "...";
    }
}
