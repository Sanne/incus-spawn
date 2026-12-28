package dev.incusspawn.incus;

import io.hyperfoil.tools.jjq.value.JqValue;

/** What the {@code status} Incus gives an instance says about its guest. */
public final class InstanceStatus {
    private InstanceStatus() {}

    /**
     * Whether the guest runs. {@code Ready} is a running guest that said so over {@code /dev/incus},
     * which any program in it may do, so every check for a running instance is this one (#3878).
     * A {@code Frozen} guest is paused, and answers no exec.
     */
    public static boolean isRunning(String status) {
        return "Running".equalsIgnoreCase(status) || "Ready".equalsIgnoreCase(status);
    }

    /** {@link #isRunning(String)} of an instance as Incus answered it; false for none. */
    public static boolean isRunning(JqValue instance) {
        return instance != null && isRunning(instance.pathText("status", ""));
    }
}
