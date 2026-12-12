package dev.incusspawn.util;

import org.junit.jupiter.api.Test;

import java.util.List;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.guest;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;
import static dev.incusspawn.util.TerminalText.literal;
import static dev.incusspawn.util.TerminalText.number;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TerminalTextTest {

    @Test
    void eachFactoryLeavesNothingATerminalActsOn() {
        assertEquals("a [2J b c", line("a\u001b[2J\nb\u009bc").text(), "every control a space");
        assertEquals("one\ntwo ", lines("one\ntwo\u0007").text(), "line feeds kept, other controls spaced");
        assertEquals("cleared\nshown", guest("\u001b[2Jcleared\nhidden\rshown").text(), "escapes dropped whole, the last carriage-return frame kept");
        assertEquals("null", line(null).text());
    }

    @Test
    void formatFillsOnlyItsPlaceholdersWithSafeText() {
        assertEquals("Added web x to hc (100%).",
                format("Added %s to hc (%s%%).", line("web\nx"), number(100)).text());
        assertThrows(IllegalArgumentException.class, () -> format("%d", number(1)), "no conversion but %s");
        assertThrows(IllegalArgumentException.class, () -> format("%s %s", literal("a")));
        assertThrows(IllegalArgumentException.class, () -> format("%s", literal("a"), literal("b")));
    }

    @Test
    void theSeamPrintsWhatTheTextHolds() {
        var out = RecordingOutput.during(() -> {
            BuildOutput.step(format("Started %s", line("evil\u001b]0;title\u0007")));
            BuildOutput.warn(literal("Could not stop it"), lines("first\nsecond"));
        });
        assertEquals(List.of("Started evil ]0;title "),
                out.events(RecordingOutput.Kind.STEP).stream().map(RecordingOutput.Event::msg).toList(),
                "a step, which the terminal prints as given, receives the text already safe");
        assertEquals(List.of("first\nsecond"), out.events(RecordingOutput.Kind.WARN).getFirst().details(),
                "a detail keeps the line feeds lines() kept");
    }
}
