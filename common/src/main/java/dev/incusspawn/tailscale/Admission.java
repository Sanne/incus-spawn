package dev.incusspawn.tailscale;

/**
 * Who may reach an instance through the host's Tailscale node: the Tailscale user who owns the
 * host's node, from any of their devices but the host itself (design/proxy.md "The host's
 * Tailscale").
 *
 * <p>The host's own node is refused because any local process, of any local user, reaches the
 * host's Tailscale address as that node. A tagged or ownerless host names no owner, so it admits
 * nobody; so does a node shared in from another tailnet, another member of a shared tailnet and a
 * tagged device.
 */
final class Admission {

    private Admission() {}

    static boolean admits(TailscaleStatus host, TailscaleCaller caller) {
        if (host == null || caller == null) return false;
        if (!host.running() || !host.ownedByUser()) return false;
        if (!caller.tags().isEmpty()) return false;
        if (caller.sharerId() != 0) return false;
        if (caller.userId() != host.ownerUserId()) return false;
        if (caller.stableId().isEmpty() || host.selfStableId().isEmpty()) return false;
        if (caller.stableId().equals(host.selfStableId())) return false;
        return caller.nodeId() != host.selfNodeId();
    }
}
