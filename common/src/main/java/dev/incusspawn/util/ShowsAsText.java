package dev.incusspawn.util;

/**
 * A value that a message can hold as it is ({@link TerminalText#format}): it was checked when it
 * was made, or is {@link TerminalText} already, so a call site wraps it in no filter (#3163).
 */
public interface ShowsAsText {

    /** Its text, safe to draw. */
    TerminalText shown();
}
