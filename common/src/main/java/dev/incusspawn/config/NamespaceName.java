package dev.incusspawn.config;

import dev.incusspawn.util.ShowsAsText;
import dev.incusspawn.util.TerminalText;

import java.util.regex.Pattern;

/**
 * The name of a credential namespace ({@code claude}, {@code github}), as a tool declares it
 * (#3163). It is an identifier, so a message takes it as it is ({@link ShowsAsText}), while a name
 * nobody checked is a {@code String} that {@link TerminalText#line} has to make safe.
 */
public record NamespaceName(String value) implements ShowsAsText {

    /** Allows the camelCase and '.' a previous release's config may hold. */
    private static final Pattern VALID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]*");

    /** How {@link #isValid} reads to a user. */
    public static final String RULE = "letters, digits, '.', '-' and '_', starting with a letter or digit";

    public NamespaceName {
        if (!isValid(value)) {
            throw new IllegalArgumentException(
                    TerminalText.format("'%s' is not a credential namespace (%s).",
                            TerminalText.line(value), TerminalText.literal(RULE)).text());
        }
    }

    /**
     * {@code name}, which the caller knows a loaded tool declares, or has checked: any other throws
     * {@link IllegalArgumentException}, so check what a person typed first ({@link #isValid}).
     */
    public static NamespaceName of(String name) {
        return new NamespaceName(name);
    }

    /** Whether {@code name} is a credential namespace isx accepts, from a tool or a proof token; false for null. */
    public static boolean isValid(String name) {
        return name != null && VALID.matcher(name).matches();
    }

    @Override
    public TerminalText shown() {
        return TerminalText.line(value);
    }

    /** The name alone, so a message or a config path joined from strings reads the same. */
    @Override
    public String toString() {
        return value;
    }
}
