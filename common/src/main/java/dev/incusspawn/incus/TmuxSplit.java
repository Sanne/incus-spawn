package dev.incusspawn.incus;

import dev.incusspawn.util.Subprocess;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * The shell menu's second shell: a new pane of the host's tmux, split from the session's own,
 * running {@code isx shell <name> --no-attach}. That is a plain login shell, whatever session the
 * first one is in, so it never mirrors the first and leaves nothing running once its pane closes.
 */
final class TmuxSplit {

    private TmuxSplit() {
    }

    /** tmux answers a split at once; the pane's own process is the tmux server's child, not this one's. */
    private static final Duration LIMIT = Duration.ofSeconds(5);
    private static final int CAPTURE_ERRORS = 4 * 1024;

    /**
     * What the pane runs, with the isx path and the instance's name as {@code $0} and {@code $1},
     * so neither is quoted into the script. When isx itself fails, the pane stays open until Enter,
     * so its error can be read; a shell that ended by itself closes it.
     */
    static final String PANE_SCRIPT = "\"$0\" shell \"$1\" --no-attach"
            + " || { printf '\\n%s' 'Press Enter to close this pane. '; read -r _; }";

    /**
     * The tmux command that splits {@code pane} (tmux's own {@code TMUX_PANE}; the active pane when
     * null) and runs {@link #PANE_SCRIPT} there. The command is given as its arguments, which tmux
     * runs without the person's shell, whatever {@code default-shell} is.
     */
    static List<String> command(String isxPath, String instance, String pane) {
        var command = new ArrayList<>(List.of("tmux", "split-window"));
        if (pane != null && !pane.isBlank()) {
            command.add("-t");
            command.add(pane);
        }
        command.addAll(List.of("sh", "-c", PANE_SCRIPT, isxPath, instance));
        return List.copyOf(command);
    }

    /** Runs {@code command}: null when tmux opened the pane, else why it did not, in one line. */
    static String run(List<String> command) {
        var outcome = Subprocess.command(command).timeout(LIMIT).noInput().capture(CAPTURE_ERRORS, CAPTURE_ERRORS).run();
        return switch (outcome) {
            case Subprocess.Outcome.Exited exited when exited.code() == 0 -> null;
            case Subprocess.Outcome.Exited exited -> {
                var why = exited.out().stderr().toString();
                yield "tmux did not split the pane" + (why.isEmpty() ? "" : ": " + why);
            }
            case Subprocess.Outcome.FailedToStart _ -> "tmux could not be run";
            case Subprocess.Outcome.TimedOut _ -> "tmux did not answer";
            case Subprocess.Outcome.Interrupted _, Subprocess.Outcome.Cancelled _ -> "the split was interrupted";
        };
    }
}
