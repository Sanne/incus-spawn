package dev.incusspawn.config;

import dev.incusspawn.util.BuildOutput;

/**
 * What a command printed on one stream, in a guest or on the host, as isx captured it (#3163).
 * It may hold a credential, so wherever it is shown or joined to a message it is scrubbed:
 * {@link #toString} is {@link #scrubbed()}, so {@code "Failed: " + result.stderr()} is safe with nobody
 * remembering to make it so. Code that needs what was printed says so with {@link #forParsing},
 * which gives an ordinary {@code String} again, and so must not show it.
 */
public final class Printed {

    /** Shown when the one line there is has lost its start. */
    public static final String LINE_LEFT_OUT = "(a line too long to quote was left out)";

    private final String raw;
    /** Whether the start of what was printed was dropped, so that the first line may be the end of one. */
    private final boolean startCut;

    private Printed(String raw, boolean startCut) {
        this.raw = raw;
        this.startCut = startCut;
    }

    /** {@code raw} as a command printed it; nothing for null. */
    public static Printed of(String raw) {
        return new Printed(raw == null ? "" : raw, false);
    }

    /**
     * The end of what a command printed, whose start was dropped wherever the cut fell. A credential
     * is not recognized by its end alone, so what is shown leaves out the first line (#3588), up to a
     * line feed or the carriage return a progress bar redraws itself with; {@link #forParsing} still has it.
     * That line goes only once all of the text is scrubbed: it may hold what a credential on the lines
     * after it is known by, such as a private key's {@code BEGIN} header.
     */
    public static Printed endOf(String raw) {
        return new Printed(raw, true);
    }

    /**
     * Exactly what was printed, for code that reads a value from it, writes it back or hands it to
     * a program that asked for it: never for a message, an error or a log.
     */
    public String forParsing() {
        return raw;
    }

    /**
     * All of it scrubbed, ready to show, without a first line whose start was dropped; take a part,
     * such as its last line, from this.
     */
    public ScrubbedText scrubbed() {
        var shown = SecretRedactor.scrubGuest(raw);
        if (!startCut || raw.isBlank()) return shown;
        // A line shows only its last redraw, so a cut one that was redrawn since shows nothing of its start.
        // All of the text is compared: a carriage return in a control string that ends on a later line redraws nothing
        int lineEnd = raw.indexOf('\n');
        int redraw = raw.indexOf('\r');
        if (redraw >= 0 && (lineEnd < 0 || redraw < lineEnd)
                && BuildOutput.guestText(raw).equals(BuildOutput.guestText(raw.substring(redraw + 1)))) return shown;
        return new ScrubbedText(withoutFirstLine(shown.text()));
    }

    /** Whether the start of what was printed was dropped, for code that scrubs {@link #forParsing} itself. */
    public boolean startCut() {
        return startCut;
    }

    /** {@code scrubbed} without its first line, the one a cut fell in, or a note when it has no other. */
    public static String withoutFirstLine(String scrubbed) {
        int lineEnd = scrubbed.indexOf('\n');
        var rest = lineEnd < 0 ? "" : scrubbed.substring(lineEnd + 1);
        return rest.isBlank() ? LINE_LEFT_OUT : rest;
    }

    /** Whether it says nothing. */
    public boolean isBlank() {
        return raw.isBlank();
    }

    /** Whether it holds {@code text}, exactly as printed. */
    public boolean contains(String text) {
        return raw.contains(text);
    }

    /** {@link #scrubbed()}, without surrounding blank space, as a message quotes it. */
    @Override
    public String toString() {
        return scrubbed().strip().text();
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof Printed other && other.raw.equals(raw) && other.startCut == startCut;
    }

    @Override
    public int hashCode() {
        return raw.hashCode();
    }
}
