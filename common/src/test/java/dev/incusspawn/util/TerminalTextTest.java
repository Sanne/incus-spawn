package dev.incusspawn.util;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import org.junit.jupiter.api.Test;

import java.util.List;

import static dev.incusspawn.config.SecretRedactor.scrubGuest;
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
        assertEquals("cleared\nshown", guest(scrubGuest("\u001b[2Jcleared\nhidden\rshown")).text(), "escapes dropped whole, the last carriage-return frame kept");
        assertEquals("null", line(null).text());
        assertEquals(List.of("Run: sudo kill  [2J1", "two\nlines "), java.util.Arrays.stream(TerminalText.each("Run: sudo kill \u001b[2J1", "two\nlines\u0007"))
                .map(TerminalText::text).toList(), "each detail as lines makes it");
    }

    @Test
    void aLinkHoldsNoControlOfItsUrl() {
        BuildOutput.forceAnsi = false;
        try {
            assertEquals("https://example.com/[2Jkeys", TerminalText.link("https://example.com/\u001b[2Jkeys").text(),
                    "off a terminal, the URL as text with its controls dropped");
        } finally {
            BuildOutput.forceAnsi = null;
        }
    }

    @Test
    void aFailedCommandsLinesAreShownAsGuestTextAndOnlyTheirEnd() {
        assertEquals(List.of("red", "kept"), List.of(TerminalText.guestLines(scrubGuest("\u001b[31mred\u001b[0m\n"), scrubGuest("  \n"), scrubGuest("gone\rkept")))
                .stream().map(TerminalText::text).toList(), "escapes dropped whole, blank output left out");
        var many = new String[BuildOutput.FAILED_OUTPUT_LINES + 5];
        for (int i = 0; i < many.length; i++) many[i] = "line " + i;
        var shown = TerminalText.lastOf(TerminalText.guestLines(scrubGuest(String.join("\n", many))));
        assertEquals(BuildOutput.FAILED_OUTPUT_LINES + 1, shown.length);
        assertEquals("(5 earlier lines not shown)", shown[0].text());
        assertEquals("line " + (many.length - 1), shown[shown.length - 1].text());
    }

    /** A colour computed at run time, the logo's gradient, is made from numbers alone, and none off a terminal. */
    @Test
    void aComputedColourIsMadeFromNumbersAlone() {
        BuildOutput.forceAnsi = true;
        try {
            assertEquals("\u001b[1;38;2;55;166;187mx\u001b[0m", TerminalText.boldRgb(55, 166, 187, line("x")).text());
            assertEquals("\u001b[1;38;5;99mx\u001b[0m", TerminalText.boldIndexed(99, line("x")).text());
            assertThrows(IllegalArgumentException.class, () -> TerminalText.boldRgb(256, 0, 0, line("x")));
            assertThrows(IllegalArgumentException.class, () -> TerminalText.boldIndexed(-1, line("x")));
            BuildOutput.forceAnsi = false;
            assertEquals("x", TerminalText.boldRgb(55, 166, 187, line("x")).text());
        } finally {
            BuildOutput.forceAnsi = null;
        }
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

    /**
     * The net under the scrub of what programs print (#3163): a message may quote one, and no call
     * site knows, so isx's own factories redact what looks like a credential. A plain string, since
     * a command's result redacts its own output before a factory sees it.
     */
    @Test
    void aMessageThatQuotesACredentialIsShownWithoutIt() {
        var message = "Failed to clone: fatal: could not read from https://bob:hunter2secret@git.example/x";
        for (var shown : List.of(lines(message), line(message), TerminalText.plain(message))) {
            assertFalse(shown.text().contains("hunter2secret"), shown.text());
            assertTrue(shown.text().contains("https://bob:<isx:redacted:url-credentials>@git.example/x"), shown.text());
        }
    }
}
