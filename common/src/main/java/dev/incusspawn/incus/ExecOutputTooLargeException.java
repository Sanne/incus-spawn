package dev.incusspawn.incus;

/**
 * A bounded exec whose command printed more than its caller reads: the command ran, and its
 * answer is not taken. A caller that waits on a guest it cannot trust tells this apart from an
 * exec that could not be run at all, such as a VM whose agent does not answer.
 */
public class ExecOutputTooLargeException extends IncusException {

    public ExecOutputTooLargeException(String message) {
        super(message);
    }
}
