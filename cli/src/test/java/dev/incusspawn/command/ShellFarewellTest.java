package dev.incusspawn.command;

import dev.incusspawn.util.TerminalText;
import dev.incusspawn.incus.ShellStatusBar;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** What isx says when a shell in an instance ends (#2528). */
class ShellFarewellTest {

    /** Leaving says what isx did, then the two commands that follow, each on a line that fits 80 columns for a name of ordinary length. */
    @Test
    void leavingSaysTheInstanceIsLeftRunningAndHowToReturnOrStopIt() {
        assertEquals(List.of("Left my-first, which isx leaves running.",
                "Return: isx shell my-first. Stop it: isx stop my-first."), texts("my-first"));
        // With the note's indent, within 80 columns for a name of ordinary length
        for (var line : texts("my-first-agent")) assertTrue(line.length() <= 76, line);
        var hostile = String.join("|", texts("a\u001b[2Jb\nc"));
        assertFalse(hostile.contains("\u001b") || hostile.contains("\n"), hostile);
    }

    /** A session left through the bar's menu is named by the entry chosen, in the same one block. */
    @Test
    void leavingThroughTheMenuNamesTheEntryChosen() {
        assertEquals("Detached from my-first, which isx leaves running.",
                texts("my-first", ShellStatusBar.Leave.DETACH).get(0));
        // Never that the shell ended: Disconnect is also the entry of a session isx could not tell is kept
        assertEquals("Disconnected from my-first, which isx leaves running.",
                texts("my-first", ShellStatusBar.Leave.DISCONNECT).get(0));
        for (var through : ShellStatusBar.Leave.values()) {
            assertEquals(2, texts("my-first", through).size());
            for (var line : texts("my-first-agent", through)) assertTrue(line.length() <= 76, line);
        }
    }

    /** A task's conversation left through the menu: returning is joining the task, never a plain shell. */
    @Test
    void leavingATasksConversationNamesTheCommandThatJoinsItAgain() {
        var lines = ShellFarewell.leftTask("my-first-agent", "t12-abcd", ShellStatusBar.Leave.DISCONNECT)
                .stream().map(TerminalText::text).toList();
        assertEquals(List.of("Disconnected from my-first-agent, which isx leaves running.",
                "Return to the task: isx shell my-first-agent --task t12-abcd.",
                "Stop it: isx stop my-first-agent."), lines);
        for (var line : lines) assertTrue(line.length() <= 76, line);
        var hostile = String.join("|", ShellFarewell.leftTask("box", "t1\u001b[2J\n", ShellStatusBar.Leave.DISCONNECT)
                .stream().map(TerminalText::text).toList());
        assertFalse(hostile.contains("\u001b") || hostile.contains("\n"), hostile);
    }

    private static List<String> texts(String name) {
        return texts(name, null);
    }

    private static List<String> texts(String name, ShellStatusBar.Leave through) {
        return ShellFarewell.left(name, through).stream().map(TerminalText::text).toList();
    }
}
