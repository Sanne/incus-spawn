package dev.incusspawn.incus;

import dev.incusspawn.Platform;

import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/**
 * The two host checks a branch and a shell make before they use the bridge: whether a host route
 * overlaps the bridge's subnet ({@code ip route}) and whether an installed firewall is stopped
 * ({@code systemctl is-active firewalld}). Each forks a host command and only warns, and neither
 * depends on the other or on the flow's Incus reads, so both start when the flow starts and run
 * beside those reads. {@link #warn} prints what they found where the flow always printed it, the
 * subnet first and then the firewall (#3377).
 */
public final class HostNetworkChecks {

    /** Checks nothing and warns of nothing: an airgapped flow, or a host that is not Linux. */
    public static final HostNetworkChecks NONE = new HostNetworkChecks(null, FirewallDetector.Pending.NOTHING);

    /** The host's routes, being read; null when they are not checked. */
    private final FutureTask<List<String>> routes;
    private final FirewallDetector.Pending firewall;

    HostNetworkChecks(FutureTask<List<String>> routes, FirewallDetector.Pending firewall) {
        this.routes = routes;
        this.firewall = firewall;
    }

    /** Starts both checks now, each on a virtual thread; on Linux only, as each check is. */
    public static HostNetworkChecks start() {
        if (!Platform.isLinux()) return NONE;
        return new HostNetworkChecks(started("isx-host-routes", new FutureTask<>(BridgeSubnetCheck::getHostRoutes)),
                FirewallDetector.startCheck());
    }

    static FutureTask<List<String>> started(String name, FutureTask<List<String>> task) {
        Thread.ofVirtual().name(name).start(task);
        return task;
    }

    /**
     * Waits for the checks and warns of what they found, a subnet conflict first, then a stopped
     * firewall.
     *
     * @param bridge the flow's one read of the bridge
     * @return the subnet conflict's diagnostic, or null when there is none
     */
    public String warn(BridgeRead bridge) {
        var subnetDiagnostic = routes == null ? null : warnOfSubnet(bridge);
        firewall.warn();
        return subnetDiagnostic;
    }

    private String warnOfSubnet(BridgeRead bridge) {
        List<String> hostRoutes;
        try {
            hostRoutes = routes.get();
        } catch (ExecutionException e) {
            return null; // as the synchronous check: a conflict that could not be read is not warned of
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return null;
        }
        return BridgeSubnetCheck.warnIfConflictDiagnostic(bridge, hostRoutes);
    }
}
