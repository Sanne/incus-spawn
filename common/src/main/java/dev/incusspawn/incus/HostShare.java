package dev.incusspawn.incus;

import java.util.Set;

/**
 * Who may have what a device gives an instance of the host: a path, a volume other instances read,
 * a device node or a socket. {@link IncusClient#deviceAdd} and {@link InstanceUpdate#replaceDevice}
 * ask for one, with no default, since a feature that forgot untrusted instances handed them host
 * state twice (#765, #3744; design/host-resources.md "A device says who may have it").
 *
 * <p>An instance is untrusted when a cloned project's definitions or commands ran in it or will.
 */
public final class HostShare {

    /** Nothing of the host: a NIC on isx's own bridge, or a {@code type: none} mask. Any other type is refused. */
    public static final HostShare NONE = new HostShare();

    private static final Set<String> SHARES_NOTHING = Set.of("nic", "none");

    private HostShare() {}

    /** Untrusted instances get it too; {@code why} says what makes that safe, for the review that reads it. */
    public static HostShare withAny(String why) {
        requireWhy(why);
        return new HostShare();
    }

    /**
     * Only a trusted instance gets it; {@code why} says what an untrusted one could do with it.
     *
     * @throws IllegalStateException when {@code untrusted}: a caller leaves the device out before it
     *         comes to this, so that it can say so
     */
    public static HostShare withTrusted(boolean untrusted, String why) {
        requireWhy(why);
        if (untrusted) throw new IllegalStateException("not for an untrusted instance: " + why);
        return new HostShare();
    }

    private static void requireWhy(String why) {
        if (why == null || why.isBlank()) throw new IllegalArgumentException("a device shared from the host says why");
    }

    /** Refuses {@link #NONE} for a device of a type that can share something. */
    void requireFits(String deviceName, String type) {
        if (this == NONE && (type == null || !SHARES_NOTHING.contains(type))) {
            throw new IllegalArgumentException("device " + deviceName + " of type " + type
                    + " can share something of the host: say who may have it");
        }
    }
}
