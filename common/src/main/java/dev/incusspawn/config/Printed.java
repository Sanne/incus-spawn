package dev.incusspawn.config;

/**
 * What a command printed on one stream, in a guest or on the host, as isx captured it (#3163).
 * It may hold a credential, so wherever it is shown or joined to a message it is scrubbed:
 * {@link #toString} is {@link #scrubbed()}, so {@code "Failed: " + result.stderr()} is safe with nobody
 * remembering to make it so. Code that needs what was printed says so with {@link #forParsing},
 * which gives an ordinary {@code String} again, and so must not show it.
 */
public final class Printed {

    private final String raw;

    private Printed(String raw) {
        this.raw = raw;
    }

    /** {@code raw} as a command printed it; nothing for null. */
    public static Printed of(String raw) {
        return new Printed(raw == null ? "" : raw);
    }

    /**
     * Exactly what was printed, for code that reads a value from it, writes it back or hands it to
     * a program that asked for it: never for a message, an error or a log.
     */
    public String forParsing() {
        return raw;
    }

    /** All of it scrubbed, ready to show; take a part, such as its last line, from this. */
    public ScrubbedText scrubbed() {
        return SecretRedactor.scrubGuest(raw);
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
        return o instanceof Printed other && other.raw.equals(raw);
    }

    @Override
    public int hashCode() {
        return raw.hashCode();
    }
}
