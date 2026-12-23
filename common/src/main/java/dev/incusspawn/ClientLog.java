package dev.incusspawn;

import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.util.RollingLog;

import java.io.IOException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

/**
 * File-only client-side diagnostic log.
 *
 * Unlike {@code ProxyLog} (which also writes to stderr — fine for the standalone proxy
 * daemon), its lines never go to stdout/stderr, so it is safe to call from inside the TUI,
 * which owns the terminal. Best-effort: a failed write is swallowed. One exception reaches the
 * person: a rollover that fails, or whose lock cannot be used, is reported by
 * {@link RollingLog} through {@code Warnings}, so the bound output shows it.
 *
 * <p>A credential shape in a line is redacted before it is written (#3163).
 *
 * Use it for expected-but-noisy events that should stay diagnoseable without surfacing to
 * the user — e.g. recycling a stale pooled connection. Genuine, actionable errors should
 * propagate as exceptions rather than be logged-and-swallowed here.
 *
 * The file rolls over at {@link #MAX_FILE_BYTES}, keeping {@link #KEPT} older ones as
 * {@code client.log.1} and up, since every isx process on the host appends to it for as long
 * as the host is used.
 */
public final class ClientLog {

    private static final DateTimeFormatter FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS", java.util.Locale.ROOT);

    /**
     * Its largest writer is a first run of {@code isx init}: its setup's details and the whole
     * output of the host commands it runs, a package manager's included, a few hundred KiB.
     * A file this size holds several such runs beside the routine lines.
     */
    static final long MAX_FILE_BYTES = 4L * 1024 * 1024;
    static final int KEPT = 2;

    private ClientLog() {}

    public static void debug(String message) { log("DEBUG", message); }
    public static void warn(String message)  { log("WARN", message); }

    private static void log(String level, String message) {
        var line = LocalDateTime.now().format(FMT) + " [" + level + "] " + SecretRedactor.scrubOwnText(message);
        try {
            RollingLog.append(Environment.clientLogFile(), line, MAX_FILE_BYTES, KEPT);
        } catch (IOException | RuntimeException ignored) {
            // Diagnostics are best-effort; never let a failed write affect the operation. A failed
            // rollover is not one: RollingLog warns through Warnings and appends anyway. RollingLog
            // handles its own lock's failures; the unchecked catch is defensive.
        }
    }
}
