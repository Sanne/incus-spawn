package dev.incusspawn.incus;

import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.ShowsAsText;
import dev.incusspawn.util.TerminalText;

import java.util.regex.Pattern;

/**
 * The name of an instance or a template, which Incus accepts (#3163). It holds letters, digits and
 * {@code -} alone, so a message takes it as it is ({@link ShowsAsText}), while a name nobody
 * checked is a {@code String} that {@link TerminalText#line} has to make safe.
 */
public record InstanceName(String value) implements ShowsAsText {

    /** The longest instance name Incus accepts. */
    public static final int MAX_LENGTH = 63;

    /** Letters, digits and '-', neither first nor last, and not a number (Incus's {@code IsHostname}). */
    private static final Pattern VALID =
            Pattern.compile("(?![0-9]+$)[a-zA-Z0-9](?:[a-zA-Z0-9-]{0," + (MAX_LENGTH - 2) + "}[a-zA-Z0-9])?");

    /** How {@link #isValid} reads to a user. */
    public static final String RULE = "letters, digits and '-', not starting or ending with '-', not only digits,"
            + " at most " + MAX_LENGTH + " characters";

    public InstanceName {
        var problem = problem(value);
        if (problem != null) throw new IllegalArgumentException(problem);
    }

    /**
     * {@code name}, which the caller knows Incus has or accepts: any other throws
     * {@link IllegalArgumentException}, so check what a person typed first ({@link #isValid}).
     */
    public static InstanceName of(String name) {
        return new InstanceName(name);
    }

    /** Whether Incus would accept {@code name} for an instance; false for null. */
    public static boolean isValid(String name) {
        return name != null && VALID.matcher(name).matches();
    }

    /** Why {@code name} is no instance's, with the rule it breaks, on one line; null when Incus would accept it. */
    public static String problem(String name) {
        return isValid(name) ? null
                : "'" + OutputFormat.oneLine(String.valueOf(name)) + "' is not an instance name (" + RULE + ").";
    }

    @Override
    public TerminalText shown() {
        return TerminalText.line(value);
    }

    /** The name alone, so a message or a command joined from strings reads the same. */
    @Override
    public String toString() {
        return value;
    }
}
