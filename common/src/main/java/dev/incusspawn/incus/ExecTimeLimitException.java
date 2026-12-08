package dev.incusspawn.incus;

/** A bounded exec that ran past its time limit: killed, and reported finished or given up on. */
public final class ExecTimeLimitException extends IncusException {
    private final boolean finished;

    public ExecTimeLimitException(String message, boolean finished) {
        super(message);
        this.finished = finished;
    }

    /**
     * Whether the killed command was reported finished: false when it was given up on, which may
     * mean a guest that does not answer at all.
     */
    public boolean finished() {
        return finished;
    }
}
