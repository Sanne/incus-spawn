package dev.incusspawn.util;

/** Cleanup that has to happen on an interrupted thread too. */
public final class Interrupts {

    private Interrupts() {}

    /**
     * Runs {@code cleanup} with the thread's interrupt flag held aside, and sets it again afterwards.
     * On an interrupted thread an Incus request fails at once and a host command is stopped as it
     * starts, so the cleanup would leave behind what it is there to remove.
     */
    public static void heldAside(Runnable cleanup) {
        var interrupted = Thread.interrupted();
        try {
            cleanup.run();
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
