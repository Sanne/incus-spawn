package dev.incusspawn.util;

import dev.incusspawn.config.ScrubbedText;
import dev.incusspawn.config.SecretRedactor;

import java.util.Arrays;
import java.util.Collection;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * Text that is safe to draw on a terminal: it holds no control a terminal acts on but a line feed,
 * a tab where a program's output keeps one, and isx's own colour ({@link #styled}) (#3163). Named for that guarantee, not for where the
 * text came from, since the sources of text isx did not write have no end (an exception's message,
 * an instance stamp, a config value, a file name, an HTTP body, a guest's output), while the places
 * that draw it are few: the {@link Output} seam takes this type.
 *
 * <p>Each factory says how the text became safe:
 * <ul>
 *   <li>{@link #literal} is isx's own wording, a constant: {@code TerminalTextGateTest} refuses
 *       any other argument;</li>
 *   <li>{@link #line} is one line, every control a space ({@link OutputFormat#oneLine});</li>
 *   <li>{@link #exact} is {@link #line} without the redaction, for text a person approves by reading it;</li>
 *   <li>{@link #lines} keeps its line feeds and makes each line safe as {@link #line} does: a
 *       message that wraps another, such as an exception's;</li>
 *   <li>{@link #plain} keeps its line feeds and tabs and makes every other control a space
 *       ({@link TerminalLink#plainText}): text someone else wrote that a person may copy;</li>
 *   <li>{@link #guest} is what a program printed, its escapes dropped whole and each line's last
 *       carriage-return frame kept ({@link BuildOutput#guestText}), after the credential shapes in
 *       it were scrubbed: it takes a {@link ScrubbedText}.</li>
 * </ul>
 * {@link #line}, {@link #lines} and {@link #plain} also redact the credential shapes in their text
 * ({@link SecretRedactor#scrubOwnText}): the net under the scrub {@link #guest} requires.
 * {@link #concat}, {@link #join} and {@link #format} join only {@code TerminalText} and what
 * {@link ShowsAsText}, such as a validated instance name, so
 * {@code "x" + text} is a plain {@code String} again, which a call site cannot hand the seam: a
 * mistake fails to compile, or fails the gate, instead of reaching the terminal.
 */
public final class TerminalText implements ShowsAsText {

    private final String text;

    private TerminalText(String text) {
        this.text = text;
    }

    /** isx's own wording, which must be a compile-time constant ({@code TerminalTextGateTest}). */
    public static TerminalText literal(String text) {
        return new TerminalText(Objects.requireNonNull(text));
    }

    /** {@code value} as one line that cannot drive a terminal ({@link OutputFormat#oneLine}); {@code "null"} for null. */
    public static TerminalText line(Object value) {
        return new TerminalText(scrubbed(value, OutputFormat::oneLine));
    }

    /**
     * {@code value} as {@link #line} makes it, but with nothing redacted: text a person approves by
     * reading it, such as a proposed file's lines, where a marker would hide what it replaced.
     */
    public static TerminalText exact(Object value) {
        return new TerminalText(OutputFormat.oneLine(String.valueOf(value)));
    }

    /**
     * {@code value} with its line feeds kept and each line made safe as {@link #line} does:
     * a message that quotes other text, such as an exception's, whose lines a warning keeps.
     */
    public static TerminalText lines(Object value) {
        return new TerminalText(scrubbed(value, BuildOutput::safeLines));
    }

    /**
     * Each of {@code values} as {@link #lines} makes it: the details of a warning that a helper
     * words as strings, such as advice that names a path or a user.
     */
    public static TerminalText[] each(String... values) {
        return Arrays.stream(values).map(TerminalText::lines).toArray(TerminalText[]::new);
    }

    /**
     * {@code text} with its line feeds and tabs kept and every other control a space
     * ({@link TerminalLink#plainText}): text someone else wrote that is shown to be copied, such as
     * an action's message, whose layout must survive.
     */
    public static TerminalText plain(String text) {
        return new TerminalText(scrubbed(text, TerminalLink::plainText));
    }

    /** {@code text} as {@link #plain} makes it, but with nothing redacted: text shown for the person to copy whole. */
    public static TerminalText toCopy(String text) {
        return new TerminalText(TerminalLink.plainText(text));
    }

    /**
     * {@code value} as {@code safe} makes it, with the credential shapes in it redacted
     * ({@link SecretRedactor#scrubOwnText}): before, while a key still has its lines, and again
     * when {@code safe} changed something, which may leave a shape the raw text hid.
     */
    private static String scrubbed(Object value, UnaryOperator<String> safe) {
        var raw = SecretRedactor.scrubOwnText(String.valueOf(value));
        var shown = safe.apply(raw);
        return shown.equals(raw) ? raw : SecretRedactor.scrubOwnText(shown);
    }

    /**
     * What a guest or another program printed, shown as {@link BuildOutput#guestText} shows it. It
     * is scrubbed first ({@link SecretRedactor#scrubGuest}), which its type alone can say.
     */
    public static TerminalText guest(ScrubbedText output) {
        return new TerminalText(BuildOutput.guestText(output.text()));
    }

    /**
     * Each line of what guests or other programs printed, as {@link #guest} shows it: the details of
     * a warning that shows why a command failed. Blank output adds nothing.
     */
    public static TerminalText[] guestLines(ScrubbedText... outputs) {
        return Arrays.stream(outputs)
                .filter(output -> !output.isBlank())
                .flatMap(output -> output.lines().stream())
                .map(TerminalText::guest)
                .toArray(TerminalText[]::new);
    }

    /** The end of {@code lines}, as {@link BuildOutput#lastOf} keeps it for a failure's warning. */
    public static TerminalText[] lastOf(TerminalText[] lines) {
        return wrap(BuildOutput.lastOf(texts(lines)));
    }

    /** Text already made safe here, or isx's own wording. */
    private static TerminalText[] wrap(String[] safe) {
        return Arrays.stream(safe).map(TerminalText::new).toArray(TerminalText[]::new);
    }

    /**
     * {@code url} as a clickable link ({@link TerminalLink#link}), which drops every control
     * from it, and the URL as text off an ANSI terminal.
     */
    public static TerminalText link(String url) {
        return new TerminalText(TerminalLink.link(url));
    }

    /** A number, which a format's {@code %s} shows as {@link String#valueOf(long)} does. */
    public static TerminalText number(long value) {
        return new TerminalText(Long.toString(value));
    }

    /**
     * {@code text} in {@code style}, one or more of {@link BuildOutput}'s colour constants, on an
     * ANSI terminal ({@link BuildOutput#styled}): the one escape this type holds, which isx writes
     * itself. {@code TerminalTextGateTest} holds {@code style} to a constant.
     */
    public static TerminalText styled(String style, TerminalText text) {
        return new TerminalText(BuildOutput.styled(style, text.text));
    }

    /**
     * {@code text} bold in the 24-bit colour {@code r}, {@code g}, {@code b} on an ANSI terminal,
     * as {@link #styled} colours it: the escape is made from the three numbers alone, so a colour
     * computed at run time, such as a cell of the logo's gradient, cannot carry another control.
     */
    public static TerminalText boldRgb(int r, int g, int b, TerminalText text) {
        return colour("1;38;2;" + channel(r) + ";" + channel(g) + ";" + channel(b), text);
    }

    /** {@code text} bold in colour {@code index} of the 256-colour palette, as {@link #boldRgb} colours it. */
    public static TerminalText boldIndexed(int index, TerminalText text) {
        return colour("1;38;5;" + channel(index), text);
    }

    private static int channel(int value) {
        if (value < 0 || value > 255) throw new IllegalArgumentException("a colour channel from 0 to 255: " + value);
        return value;
    }

    private static TerminalText colour(String parameters, TerminalText text) {
        return new TerminalText(BuildOutput.styled("\033[" + parameters + "m", text.text)); // raw ANSI: a colour made from numbers
    }

    /** The parts, one after the other. */
    public static TerminalText concat(ShowsAsText... parts) {
        var joined = new StringBuilder();
        for (var part : parts) joined.append(part.shown().text);
        return new TerminalText(joined.toString());
    }

    /** {@code parts} with {@code separator}, a constant ({@code TerminalTextGateTest}), between them. */
    public static TerminalText join(String separator, Collection<TerminalText> parts) {
        return new TerminalText(String.join(separator, parts.stream().map(TerminalText::text).toList()));
    }

    /**
     * {@code template}, a constant ({@code TerminalTextGateTest}), with each {@code %s} filled by
     * the next of {@code args} as {@link String#format} fills it. Only {@code %s} and {@code %%}:
     * a number is first made a {@link #number}, so no conversion can show something the arguments
     * do not hold.
     */
    public static TerminalText format(String template, ShowsAsText... args) {
        var out = new StringBuilder(template.length() + 16 * args.length);
        int next = 0;
        for (int i = 0; i < template.length(); i++) {
            char c = template.charAt(i);
            if (c != '%') {
                out.append(c);
                continue;
            }
            if (i + 1 >= template.length()) throw new IllegalArgumentException("a lone % ends " + template);
            char conversion = template.charAt(++i);
            if (conversion == '%') {
                out.append('%');
            } else if (conversion == 's') {
                if (next >= args.length) throw new IllegalArgumentException("too few arguments for " + template);
                out.append(args[next++].shown().text);
            } else {
                throw new IllegalArgumentException("only %s and %% are TerminalText conversions: " + template);
            }
        }
        if (next != args.length) throw new IllegalArgumentException("too many arguments for " + template);
        return new TerminalText(out.toString());
    }

    /** Whether nothing but whitespace is drawn. */
    public boolean isBlank() {
        return text.isBlank();
    }

    @Override
    public TerminalText shown() {
        return this;
    }

    /** The text, safe to draw. */
    public String text() {
        return text;
    }

    /** Each text of {@code texts}, a null one null, for an output that hands them on as strings. */
    public static String[] texts(TerminalText... texts) {
        return Arrays.stream(texts).map(TerminalText::textOf).toArray(String[]::new);
    }

    /** The text of {@code text}, or null for null: an output reads an optional detail through this. */
    public static String textOf(TerminalText text) {
        return text == null ? null : text.text;
    }

    /**
     * {@code text} exactly as code handed it to one of the seam's {@code String} overloads, null for
     * null: {@code TerminalTextGateTest} holds what they are given to constants (#3163). The
     * seam's own two files alone may call it (the gate).
     */
    static TerminalText given(String text) {
        return text == null ? null : new TerminalText(text);
    }

    /** Each of {@code texts} as {@link #given} takes it. */
    static TerminalText[] givenAll(String... texts) {
        return texts == null ? null : Arrays.stream(texts).map(TerminalText::given).toArray(TerminalText[]::new);
    }

    @Override
    public String toString() {
        return text;
    }

    @Override
    public boolean equals(Object o) {
        return o instanceof TerminalText other && other.text.equals(text);
    }

    @Override
    public int hashCode() {
        return text.hashCode();
    }
}
