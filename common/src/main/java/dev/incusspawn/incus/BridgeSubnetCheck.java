package dev.incusspawn.incus;

import static dev.incusspawn.util.TerminalText.lines;
import static dev.incusspawn.util.TerminalText.literal;

import dev.incusspawn.Platform;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Subprocess;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

public final class BridgeSubnetCheck {
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    public record ConflictResult(boolean conflictDetected, String conflictingRoute,
                                  String oldSubnet, String newSubnet) {}

    private static final List<String> CANDIDATE_SUBNETS = List.of(
            "172.20.0.1/24", "172.21.0.1/24", "172.22.0.1/24", "172.23.0.1/24",
            "172.24.0.1/24", "172.25.0.1/24", "172.26.0.1/24", "172.27.0.1/24",
            "172.28.0.1/24", "172.29.0.1/24", "172.30.0.1/24");

    private BridgeSubnetCheck() {}

    /** The subnets {@link #findNonConflictingSubnet} chooses from, first to last, for a message. */
    public static String candidateRange() {
        return CANDIDATE_SUBNETS.getFirst() + " to " + CANDIDATE_SUBNETS.getLast();
    }

    /** How long {@code ip route} may take: it reads the kernel's tables and answers at once. */
    static final Duration ROUTES_LIMIT = Duration.ofSeconds(5);
    /** The most of its stdout read, some 40,000 routes: a listing cut short is no listing. */
    static final int ROUTES_OUTPUT = 4 * 1024 * 1024;
    /** The most of its stderr kept, which is never read. */
    private static final int ROUTES_ERRORS = 4 * 1024;

    /**
     * The host's routes, every table, one line each; none when {@code ip route} failed, did not answer
     * within {@link #ROUTES_LIMIT}, or printed more than {@link #ROUTES_OUTPUT}. Its stderr is not a route.
     */
    public static List<String> getHostRoutes() {
        if (!(Subprocess.command(List.of("ip", "route", "show", "table", "all"))
                .timeout(ROUTES_LIMIT).noInput().capture(ROUTES_OUTPUT, ROUTES_ERRORS).run()
                instanceof Subprocess.Outcome.Exited exited)
                || exited.code() != 0 || exited.out().stdoutBytes() > ROUTES_OUTPUT) {
            return List.of();
        }
        var output = exited.out().stdout().strip();
        return output.isEmpty() ? List.of() : Arrays.asList(output.split("\n"));
    }

    public static String findConflictingRoute(String bridgeCidr, List<String> routeLines) {
        var bridgeNet = CidrUtils.parseCidr(bridgeCidr);
        for (var line : routeLines) {
            if (line.contains("incusbr0")) continue;
            var tokens = WHITESPACE.split(line.strip());
            if (tokens.length == 0) continue;
            var first = tokens[0];
            if ("default".equals(first)) continue;
            if (!first.contains("/") && !first.contains(".")) continue;
            try {
                var routeNet = CidrUtils.parseCidr(first);
                if (CidrUtils.overlaps(bridgeNet, routeNet)) {
                    return line.strip();
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    public static String findNonConflictingSubnet(String bridgeCidr, List<String> routeLines) {
        var bridgeNet = CidrUtils.parseCidr(bridgeCidr);
        for (var candidate : CANDIDATE_SUBNETS) {
            var candidateNet = CidrUtils.parseCidr(candidate);
            if (candidateNet.network() == bridgeNet.network()
                    && candidateNet.prefixLen() == bridgeNet.prefixLen()) {
                continue;
            }
            boolean conflicts = false;
            for (var line : routeLines) {
                var tokens = WHITESPACE.split(line.strip());
                if (tokens.length == 0) continue;
                var first = tokens[0];
                if ("default".equals(first)) continue;
                if (!first.contains("/") && !first.contains(".")) continue;
                try {
                    var routeNet = CidrUtils.parseCidr(first);
                    if (CidrUtils.overlaps(candidateNet, routeNet)) {
                        conflicts = true;
                        break;
                    }
                } catch (Exception ignored) {
                }
            }
            if (!conflicts) return candidate;
        }
        return null;
    }

    /** Whether the bridge overlaps a host route, and the subnet {@link #detectAndFix} would move it to; changes nothing. */
    public static ConflictResult detect(IncusClient incus) {
        return detect(incus, null);
    }

    /** {@link #detect(IncusClient)} against the given route lines, or the host's when {@code null}. */
    public static ConflictResult detect(IncusClient incus, List<String> hostRoutes) {
        return detect(BridgeRead.of(incus), hostRoutes);
    }

    /** {@link #detect(IncusClient, List)} from a flow's one read of the bridge. */
    static ConflictResult detect(BridgeRead bridge, List<String> hostRoutes) {
        var address = bridge.address();
        if (address.isEmpty()) {
            return new ConflictResult(false, null, null, null); // no IPv4 address: nothing to overlap
        }
        // An address without a prefix length is a /24, as BridgeAddress reads it, not a single host
        var bridgeCidr = address.get().gateway() + "/" + address.get().prefixLen();
        var routes = hostRoutes != null ? hostRoutes : getHostRoutes();
        var conflict = findConflictingRoute(bridgeCidr, routes);
        if (conflict == null) {
            return new ConflictResult(false, null, bridgeCidr, null);
        }
        return new ConflictResult(true, conflict, bridgeCidr, findNonConflictingSubnet(bridgeCidr, routes));
    }

    public static ConflictResult detectAndFix(IncusClient incus) {
        return detectAndFix(incus, null);
    }

    /** {@link #detectAndFix(IncusClient)} against the given route lines, or the host's when {@code null}. */
    public static ConflictResult detectAndFix(IncusClient incus, List<String> hostRoutes) {
        var result = detect(incus, hostRoutes);
        if (result.newSubnet() != null) {
            incus.networkConfigSet(BridgeAddress.BRIDGE, "ipv4.address", result.newSubnet());
        }
        return result;
    }

    /** Warns of a bridge subnet conflict, from a flow's one read of the bridge; whether it did. */
    public static boolean warnIfConflict(BridgeRead bridge) {
        return warnIfConflictDiagnostic(bridge) != null;
    }

    /**
     * As {@link #warnIfConflict(BridgeRead)}, returning the diagnostic string (or null when there
     * is no conflict) so callers like {@code BranchFlow} can reuse it without re-probing.
     */
    public static String warnIfConflictDiagnostic(IncusClient incus) {
        return warnIfConflictDiagnostic(BridgeRead.of(incus));
    }

    /** {@link #warnIfConflictDiagnostic(IncusClient)} from a flow's one read of the bridge. */
    public static String warnIfConflictDiagnostic(BridgeRead bridge) {
        try {
            var diagnostic = detectConflictDiagnostic(bridge);
            if (diagnostic == null) return null;
            BuildOutput.warnBanner(literal("Bridge subnet conflict detected:"), lines(diagnostic));
            return diagnostic;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Linux only: elsewhere the host's routes are not the VM's and nothing offers to move the
     * bridge, so a warning there would be a dead end (#1202).
     */
    public static String detectConflictDiagnostic(IncusClient incus) {
        return detectConflictDiagnostic(BridgeRead.of(incus));
    }

    /** {@link #detectConflictDiagnostic(IncusClient)} from a flow's one read of the bridge. */
    public static String detectConflictDiagnostic(BridgeRead bridge) {
        if (!Platform.isLinux()) return null;
        try {
            var result = detect(bridge, null);
            if (!result.conflictDetected()) return null;
            return "Possible cause: the Incus bridge subnet (" + result.oldSubnet()
                    + ") overlaps with a host route:\n  " + result.conflictingRoute()
                    + "\n\nDNS queries to the bridge gateway are likely being routed"
                    + " through the VPN instead of reaching the bridge."
                    + "\n\nFix: run 'isx doctor', which offers to move the bridge to a free subnet.";
        } catch (Exception e) {
            return null;
        }
    }
}
