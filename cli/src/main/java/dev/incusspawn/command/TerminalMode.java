package dev.incusspawn.command;

import dev.incusspawn.util.Subprocess;

import java.time.Duration;
import java.util.List;

/** Save the keyboard mode before an interactive command changes it. */
final class TerminalMode {
    private TerminalMode() {}

    static boolean singleKey() {
        return Subprocess.interactive(List.of("stty", "-icanon", "-echo", "min", "1", "time", "0"))
                .timeout(STTY_LIMIT).keyboard().discard().run() instanceof Subprocess.Outcome.Exited e && e.code() == 0;
    }

    /** How long {@code stty} may take to read or set the keyboard's terminal: it answers at once, or never will. */
    static final Duration STTY_LIMIT = Duration.ofSeconds(2);

    /** Gives the keyboard's terminal back the settings {@code stty -g} read before the run, when it read them. */
    static void restore(String terminal) {
        if (terminal == null) return;
        // Without stty, or if it fails, the person's terminal needs a reset by hand
        Subprocess.interactive(List.of("stty", terminal)).timeout(STTY_LIMIT).keyboard().discard().run();
    }

    /** The keyboard's terminal settings as {@code stty -g} prints them, or null when they do not read. */
    static String settings() {
        var outcome = Subprocess.interactive(List.of("stty", "-g")).timeout(STTY_LIMIT).keyboard().capture(4096, 0).run();
        if (!(outcome instanceof Subprocess.Outcome.Exited exited) || exited.code() != 0) return null;
        var settings = exited.out().stdout().forParsing().strip();
        // Only what stty -g writes: colon-separated hex and the like, never an option
        return !settings.isEmpty() && settings.chars().allMatch(c -> c == ':' || c == '=' || Character.isLetterOrDigit(c))
                && !settings.startsWith("-") ? settings : null;
    }
}
