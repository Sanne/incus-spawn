package dev.incusspawn.config;

import java.util.List;

/**
 * What a guest or another program printed, scrubbed of every credential shape its raw or its shown
 * text holds ({@link SecretRedactor#scrubGuest}, the one way to make it) and shown as
 * {@link dev.incusspawn.util.BuildOutput#guestText} shows it (#3163).
 * {@link dev.incusspawn.util.TerminalText#guest} takes this type alone, so the compiler holds the
 * order: the whole output is scrubbed before it is shown.
 *
 * <p>A part of it is taken here, after the scrub, never from the raw text before it: a key's last
 * line alone has no BEGIN header to be known by (#1890).
 */
public final class ScrubbedText {

    private final String text;

    ScrubbedText(String text) {
        this.text = text;
    }

    /** The text, scrubbed and safe to show. */
    public String text() {
        return text;
    }

    public boolean isBlank() {
        return text.isBlank();
    }

    /** Without surrounding blank space. */
    public ScrubbedText strip() {
        return new ScrubbedText(text.strip());
    }

    /** Each of its lines. */
    public List<ScrubbedText> lines() {
        return text.lines().map(ScrubbedText::new).toList();
    }

    /** Each of its lines that says something, without surrounding blank space. */
    public List<ScrubbedText> filledLines() {
        return text.lines().map(String::strip).filter(l -> !l.isEmpty()).map(ScrubbedText::new).toList();
    }

    /** Its last {@code n} lines, without surrounding blank space. */
    public ScrubbedText lastLines(int n) {
        return new ScrubbedText(dev.incusspawn.util.BuildOutput.lastLines(text, n));
    }

    /** Its last line that says something, without surrounding blank space; empty when none does. */
    public ScrubbedText lastFilledLine() {
        var filled = filledLines();
        return filled.isEmpty() ? new ScrubbedText("") : filled.getLast();
    }

    @Override
    public String toString() {
        return text;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof ScrubbedText other && other.text.equals(text);
    }

    @Override
    public int hashCode() {
        return text.hashCode();
    }
}
