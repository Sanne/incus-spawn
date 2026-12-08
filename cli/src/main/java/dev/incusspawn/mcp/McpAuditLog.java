package dev.incusspawn.mcp;

import dev.incusspawn.Environment;
import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.util.RollingLog;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Map;

/**
 * What agents did through {@code isx mcp}, one line per tool call, in
 * {@code ~/.local/state/incus-spawn/mcp.log}. Commands and instructions are scrubbed of
 * anything shaped like a credential before they are written. The file rolls over at
 * {@link #MAX_FILE_BYTES}, keeping {@link #KEPT} older ones as {@code mcp.log.1} and up, so a
 * coordinator that runs for months does not fill the host's disk.
 */
final class McpAuditLog {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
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
        var text = detail == null ? "" : SecretRedactor.scrubText(detail, Map.of()).text().replace('\n', ' ');
        if (text.length() > MAX_DETAIL) text = text.substring(0, MAX_DETAIL) + "...";
        var line = LocalDateTime.now().format(FMT) + " session=" + session + " tool=" + tool
                + (instance != null ? " instance=" + instance : "")
                + " outcome=" + outcome + " ms=" + millis
                + (text.isEmpty() ? "" : " detail=" + text);
        try {
            // Resolved per call: a path held in a static would be baked into the native image.
            RollingLog.append(Environment.mcpLogFile(), line, maxFileBytes, KEPT);
        } catch (IOException e) {
            McpLog.log("could not write the audit log: " + e.getMessage());
        }
    }
}
