package dev.incusspawn.command;

import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.TerminalText;

import java.util.List;

/**
 * What isx says when a shell in an instance ends (#2528). Leaving one printed only the guest's
 * {@code logout}, and nothing said that the instance goes on running or how to come back: a
 * person who had just opened their first one was left at their own prompt with no word. The
 * line costs no request: it says what isx does, not what it read.
 *
 * <p>Said by the commands that open a shell for a person at a terminal ({@code isx branch},
 * {@code isx shell}, {@code isx run}), not where they all meet in {@code InteractiveShell}: the
 * TUI comes back to its own screen, and a task's conversation ends with the guest's own word.
 */
final class ShellFarewell {

    private ShellFarewell() {}

    /**
     * After a shell in {@code name} ends: that isx leaves the instance running, and the two
     * commands that follow from that, on a line of their own so neither wraps on an 80-column
     * terminal. It says what isx did, never the state it did not read, since something run
     * inside the shell may have stopped the instance.
     */
    static List<TerminalText> left(String name) {
        var shown = TerminalText.line(name);
        return List.of(TerminalText.format("Left %s, which isx leaves running.", shown),
                TerminalText.format("Return: isx shell %s. Stop it: isx stop %s.", shown, shown));
    }

    /** Says {@link #left} as notes. */
    static void say(String name) {
        for (var line : left(name)) BuildOutput.note(line);
    }
}
