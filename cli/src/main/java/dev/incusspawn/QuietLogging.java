package dev.incusspawn;

import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Raises java.util.logging's root level to WARNING before any command runs, the level
 * {@code quarkus.log.level=WARN} set while Quarkus started the CLI. Nothing configures logging
 * now, so a library's record goes to whichever handler the log manager starts with: stderr, drawn
 * over the TUI, or Quarkus' start-up buffer, which is never flushed and prints an overrun notice
 * when it fills. This keeps INFO and below out of both; a warning still goes to that handler.
 */
final class QuietLogging {

    private QuietLogging() {}

    static void apply() {
        // Looked up at run time, never a static field: this class is initialized at image-build time,
        // and the LogManager holds its root logger strongly
        Logger.getLogger("").setLevel(Level.WARNING);
    }
}
