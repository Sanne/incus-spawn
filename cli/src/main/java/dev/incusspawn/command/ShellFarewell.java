package dev.incusspawn.command;

import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.ShellStatusBar;
import dev.incusspawn.mcp.TaskJoin;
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
 * TUI comes back to its own screen, and a task's conversation ends with the guest's own word,
 * unless the person left it through the menu, which cuts the guest off first.
 */
final class ShellFarewell {

    private ShellFarewell() {}

    /**
     * After a shell in {@code name} ends: that isx leaves the instance running, and the two
     * commands that follow from that, on a line of their own so neither wraps on an 80-column
     * terminal. It says what isx did, never the state it did not read, since something run
     * inside the shell may have stopped the instance.
     */
    static List<TerminalText> left(InstanceName name) {
        return left(name, null);
    }

    /**
     * {@link #left(InstanceName)} for a session left through the entry {@code through} of the bar's
     * menu, or ended another way when that is null. The first line then names what the person
     * chose. It does not say whether the shell survived: Disconnect is also what the menu offers
     * for a session isx could not tell is kept.
     */
    static List<TerminalText> left(InstanceName name, ShellStatusBar.Leave through) {
        var shown = name.shown();
        return List.of(leaving(through, shown),
                TerminalText.format("Return: isx shell %s. Stop it: isx stop %s.", shown, shown));
    }

    /**
     * {@link #left(InstanceName, ShellStatusBar.Leave)} for the conversation of task {@code taskId},
     * left through the menu: returning is joining it again, since {@code isx shell} alone opens
     * a login shell. The person's agent ended with the connection, so the task can be joined.
     */
    static List<TerminalText> leftTask(InstanceName name, String taskId, ShellStatusBar.Leave through) {
        var shown = name.shown();
        return List.of(leaving(through, shown),
                TerminalText.format("Return to the task: %s.", TerminalText.line(TaskJoin.hostCommand(name.value(), taskId))),
                TerminalText.format("Stop it: isx stop %s.", shown));
    }

    private static TerminalText leaving(ShellStatusBar.Leave through, TerminalText shown) {
        if (through == null) return TerminalText.format("Left %s, which isx leaves running.", shown);
        return switch (through) {
            case DETACH -> TerminalText.format("Detached from %s, which isx leaves running.", shown);
            case DISCONNECT -> TerminalText.format("Disconnected from %s, which isx leaves running.", shown);
        };
    }

    /** Says {@link #left(InstanceName, ShellStatusBar.Leave)} as notes. */
    static void say(InstanceName name, ShellStatusBar.Leave through) {
        for (var line : left(name, through)) BuildOutput.note(line);
    }

    /** Says {@link #leftTask} as notes. */
    static void sayTask(InstanceName name, String taskId, ShellStatusBar.Leave through) {
        for (var line : leftTask(name, taskId, through)) BuildOutput.note(line);
    }
}
