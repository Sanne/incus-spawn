package dev.incusspawn.tool;

/**
 * Outcome of executing a ToolAction. {@code toCopy} when the message holds text the person is to
 * copy by hand, which is shown with nothing in it redacted.
 */
public record ActionResult(boolean success, String message, boolean toCopy) {

    public static ActionResult ok(String message) {
        return new ActionResult(true, message, false);
    }

    /** A success whose message holds text for the person to copy. */
    public static ActionResult copyByHand(String message) {
        return new ActionResult(true, message, true);
    }

    public static ActionResult error(String message) {
        return new ActionResult(false, message, false);
    }
}
