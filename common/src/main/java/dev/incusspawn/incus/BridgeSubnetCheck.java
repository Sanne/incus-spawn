package dev.incusspawn.incus;

import static dev.incusspawn.util.TerminalText.lines;
import static dev.incusspawn.util.TerminalText.literal;

import dev.incusspawn.Platform;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Subprocess;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.regex.Pattern;

public final class BridgeSubnetCheck {
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    /**
     * Whether the bridge overlaps a host route, the first route it overlaps, the bridge's subnet,
     * the subnet {@link #detectAndFix} would move it to, and, when there is none, the routes that
     * cover every subnet isx looked at ({@link #blockers}).
     */
    public record ConflictResult(boolean conflictDetected, String conflictingRoute,
                                  String oldSubnet, String newSubnet, List<String> blockers) {
        public ConflictResult {
            blockers = blockers == null ? List.of() : List.copyOf(blockers);
        }

        public ConflictResult(boolean conflictDetected, String conflictingRoute, String oldSubnet, String newSubnet) {
            this(conflictDetected, conflictingRoute, oldSubnet, newSubnet, List.of());
        }
    }

    /**
     * Where isx looks first for the bridge's {@code /24} (#3294). Both lie outside Docker's
     * default address pools ({@link #LAST_RESORT}) and outside the CGNAT range NetBird and
     * Tailscale use (100.64.0.0/10), so an unused Docker network or a mesh VPN's peers do not take
     * them. All of {@code 10.0.0.0/8} is searched, since a VPN often routes wide parts of it.
     */
    private static final List<CidrUtils.Cidr> PREFERRED = List.of(
            CidrUtils.parseCidr("172.16.0.0/16"), CidrUtils.parseCidr("10.0.0.0/8"));

    /**
     * Docker's default address pools, searched only when {@link #PREFERRED} is full (Sanne, #3302):
     * a host whose VPN routes all of it can still finish {@code isx init}. The bridge may then sit
     * beside Docker's networks, but never on a subnet a route holds, Docker's included.
     */
    private static final List<CidrUtils.Cidr> LAST_RESORT = List.of(
            CidrUtils.parseCidr("172.16.0.0/12"), CidrUtils.parseCidr("192.168.0.0/16"));

    /** Every range isx searches, first to last. */
    private static final List<CidrUtils.Cidr> SEARCH = java.util.stream.Stream
            .concat(PREFERRED.stream(), LAST_RESORT.stream()).toList();

    private static final long SUBNET_SIZE = 256;

    /** NetBird's routing table, which its {@code ip rule} consults after the main table. */
    private static final String NETBIRD_TABLE = "7120";
    private static final Pattern DOCKER_BRIDGE = Pattern.compile("docker\\d*|br-[0-9a-f]{12}");
    private static final Pattern PODMAN_BRIDGE = Pattern.compile("(cni-)?podman\\d*");
    private static final Pattern LIBVIRT_BRIDGE = Pattern.compile("virbr\\d+");
    private static final Pattern NETBIRD_DEVICE = Pattern.compile("wt\\d+");
    /** The most routes {@link #explain} names in one group; it counts the rest. */
    private static final int NAMED_ROUTES = 3;

    private BridgeSubnetCheck() {}

    /** Where {@link #findNonConflictingSubnet} looks, for a message. */
    public static String candidateRange() {
        return ranges(PREFERRED) + ", then Docker's " + ranges(LAST_RESORT);
    }

    private static String ranges(List<CidrUtils.Cidr> list) {
        return list.stream().map(c -> CidrUtils.longToIp(c.network()) + "/" + c.prefixLen())
                .collect(java.util.stream.Collectors.joining(" and "));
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
        var output = exited.out().stdout().forParsing().strip();
        return output.isEmpty() ? List.of() : Arrays.asList(output.split("\n"));
    }

    /**
     * The IPv4 network a route line sends somewhere, or null for a line that does not name one:
     * a default route (an exit node's included, which a more specific
     * route always beats), a typed route such as {@code local} or {@code broadcast}, and IPv6.
     * A {@code /1} counts as a default too: OpenVPN's {@code redirect-gateway def1} and others send
     * all traffic through {@code 0.0.0.0/1} and {@code 128.0.0.0/1}, which the bridge's {@code /24}
     * beats just the same, and counting them would leave no subnet free and stop isx init.
     */
    static CidrUtils.Cidr routedNetwork(String line) {
        var tokens = WHITESPACE.split(line.strip());
        if (tokens.length == 0) return null;
        var first = tokens[0];
        if ("default".equals(first)) return null;
        if (!first.contains("/") && !first.contains(".")) return null;
        try {
            var net = CidrUtils.parseCidr(first);
            return net.prefixLen() <= 1 ? null : net;
        } catch (RuntimeException e) {
            return null;
        }
    }

    public static String findConflictingRoute(String bridgeCidr, List<String> routeLines) {
        var bridgeNet = CidrUtils.parseCidr(bridgeCidr);
        for (var line : routeLines) {
            // The bridge's own routes are what it is, never what it overlaps
            if (line.contains(BridgeAddress.BRIDGE)) continue;
            var routeNet = routedNetwork(line);
            if (routeNet != null && CidrUtils.overlaps(bridgeNet, routeNet)) {
                return line.strip();
            }
        }
        return null;
    }

    /**
     * The first free {@code /24} of {@link #SEARCH}, each range searched from its middle, as its gateway {@code x.y.z.1/24}, that no route
     * overlaps and that is not the bridge's own; null when routes cover all of them. The routes
     * are read once and merged, so a host whose routes cover most of {@code 10.0.0.0/8} costs no
     * more than one whose routes cover none of it. A route through the bridge counts too: the
     * bridge moved onto a network already routed through it would shadow that route.
     */
    public static String findNonConflictingSubnet(String bridgeCidr, List<String> routeLines) {
        var taken = new ArrayList<long[]>();
        var bridgeNet = CidrUtils.parseCidr(bridgeCidr);
        taken.add(range(bridgeNet));
        for (var line : routeLines) {
            var routeNet = routedNetwork(line);
            if (routeNet != null) taken.add(range(routeNet));
        }
        taken.sort(java.util.Comparator.comparingLong(r -> r[0]));
        // Each range from its middle up, then its lower half: home routers and other defaults
        // (10.0.0.0/24, 192.168.1.0/24) sit at the low end, and a LAN joined later would clash
        for (var space : SEARCH) {
            var bounds = range(space);
            long middle = bounds[0] + (bounds[1] - bounds[0] + 1) / 2;
            var found = firstFree(taken, middle, bounds[1]);
            if (found < 0) found = firstFree(taken, bounds[0], middle - 1);
            if (found >= 0) return CidrUtils.longToIp(found + 1) + "/24";
        }
        return null;
    }

    /** The first {@code /24} from {@code low} to {@code high} that no range of {@code taken}, sorted, overlaps; -1 if none. */
    private static long firstFree(List<long[]> taken, long low, long high) {
        long cursor = low;
        for (var r : taken) {
            if (cursor + SUBNET_SIZE - 1 > high) break;
            if (r[1] < cursor) continue;
            if (r[0] > cursor + SUBNET_SIZE - 1) break;
            // Past this route, at the next /24 boundary
            cursor = Math.max(cursor, (r[1] / SUBNET_SIZE + 1) * SUBNET_SIZE);
        }
        return cursor + SUBNET_SIZE - 1 <= high ? cursor : -1;
    }

    /** The first and last address of {@code net}. */
    private static long[] range(CidrUtils.Cidr net) {
        long size = 1L << (32 - net.prefixLen());
        return new long[] {net.network(), net.network() + size - 1};
    }

    /**
     * The routes that overlap {@link #SEARCH}, so cover some of what isx would move the bridge to;
     * not the bridge's own subnet, {@code bridgeNet}, which it is leaving.
     */
    static List<String> blockers(List<String> routeLines, CidrUtils.Cidr bridgeNet) {
        var found = new ArrayList<String>();
        for (var line : routeLines) {
            var routeNet = routedNetwork(line);
            if (routeNet == null || line.contains(BridgeAddress.BRIDGE) && CidrUtils.overlaps(routeNet, bridgeNet)) continue;
            if (SEARCH.stream().anyMatch(space -> CidrUtils.overlaps(space, routeNet))) {
                found.add(line.strip());
            }
        }
        return found;
    }

    /**
     * What holds {@code routes}, grouped by the program that made them, and what a person can do
     * about each group, one sentence per group (#3294). isx never removes another program's
     * networks itself: it names the command that does.
     */
    public static List<String> explain(List<String> routes) {
        return explain(routes, true);
    }

    /**
     * What a person can do about the one route the bridge overlaps: {@link #explain}'s sentence when
     * a known program holds it, else nothing, since the route itself was named already.
     */
    public static List<String> explainConflict(String route) {
        return route == null ? List.of() : explain(List.of(route), false);
    }

    private static List<String> explain(List<String> routes, boolean withOthers) {
        var docker = new ArrayList<String>();
        var podman = new ArrayList<String>();
        var libvirt = new ArrayList<String>();
        var netbird = new ArrayList<String>();
        var other = new ArrayList<String>();
        for (var route : routes) {
            var device = word(route, "dev");
            if (NETBIRD_TABLE.equals(word(route, "table")) || (device != null && NETBIRD_DEVICE.matcher(device).matches())) {
                netbird.add(route);
            } else if (device != null && DOCKER_BRIDGE.matcher(device).matches()) {
                docker.add(route);
            } else if (device != null && PODMAN_BRIDGE.matcher(device).matches()) {
                podman.add(route);
            } else if (device != null && LIBVIRT_BRIDGE.matcher(device).matches()) {
                libvirt.add(route);
            } else {
                other.add(route);
            }
        }
        var lines = new ArrayList<String>();
        if (!docker.isEmpty()) {
            long unused = docker.stream().filter(r -> WHITESPACE.splitAsStream(r).anyMatch("linkdown"::equals)).count();
            lines.add("Docker networks hold " + count(docker.size(), "route") + " (" + devices(docker) + ")"
                    + (unused == 0 ? ", all in use." : ", " + unused + " of them unused (linkdown).")
                    + " 'docker network prune' removes the networks no container uses.");
        }
        if (!podman.isEmpty()) {
            lines.add("Podman networks hold " + count(podman.size(), "route") + " (" + devices(podman) + ")."
                    + " 'podman network prune' removes the networks no container uses.");
        }
        if (!libvirt.isEmpty()) {
            lines.add("libvirt networks hold " + count(libvirt.size(), "route") + " (" + devices(libvirt) + ")."
                    + " 'virsh net-list' lists them, and 'virsh net-destroy <name>' stops one you do not use.");
        }
        if (!netbird.isEmpty()) {
            lines.add("NetBird holds " + count(netbird.size(), "route") + ", which isx cannot move: " + named(netbird) + ".");
        }
        if (!other.isEmpty() && withOthers) {
            lines.add((lines.isEmpty() ? "Routes: " : "Other routes: ") + named(other) + ".");
        }
        return lines;
    }

    /**
     * Why the bridge cannot move off the route it overlaps, for {@code isx init}, {@code isx doctor}
     * and the branch and start warnings alike: who holds that route when a known program does,
     * then what holds every subnet isx looked at ({@link #explain}). Each caller adds its next step.
     */
    public static List<String> noFreeSubnet(ConflictResult result) {
        var lines = new ArrayList<String>();
        // A route that also covers the subnets is explained with them
        if (!result.blockers().contains(result.conflictingRoute())) {
            lines.addAll(explainConflict(result.conflictingRoute()));
        }
        lines.add("Routes cover every subnet isx would move the bridge to (" + candidateRange() + "):");
        lines.addAll(explain(result.blockers()));
        return lines;
    }

    /** The value after {@code key} in a route line, or null. */
    private static String word(String route, String key) {
        var tokens = WHITESPACE.split(route.strip());
        for (int i = 0; i + 1 < tokens.length; i++) {
            if (key.equals(tokens[i])) return tokens[i + 1];
        }
        return null;
    }

    private static String count(int n, String noun) {
        return n + " " + noun + (n == 1 ? "" : "s");
    }

    /** The devices of {@code routes}, each once, the first {@link #NAMED_ROUTES} named and the rest counted. */
    private static String devices(List<String> routes) {
        var names = routes.stream().map(r -> word(r, "dev")).filter(java.util.Objects::nonNull).distinct().toList();
        return firstAndRest(names);
    }

    /** The first {@link #NAMED_ROUTES} of {@code routes} by network, device and table, the rest counted. */
    private static String named(List<String> routes) {
        return firstAndRest(routes.stream().map(BridgeSubnetCheck::shortRoute).toList());
    }

    private static String firstAndRest(List<String> items) {
        var shown = String.join(", ", items.subList(0, Math.min(NAMED_ROUTES, items.size())));
        return items.size() > NAMED_ROUTES ? shown + " and " + (items.size() - NAMED_ROUTES) + " more" : shown;
    }

    /** A route as its network, device and table, the words that say whose it is. */
    static String shortRoute(String route) {
        var tokens = WHITESPACE.split(route.strip());
        var sb = new StringBuilder(tokens[0]);
        var device = word(route, "dev");
        if (device != null) sb.append(" dev ").append(device);
        var table = word(route, "table");
        if (table != null) sb.append(" table ").append(table);
        return sb.toString();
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
        var free = findNonConflictingSubnet(bridgeCidr, routes);
        return new ConflictResult(true, conflict, bridgeCidr, free, free == null ? blockers(routes, CidrUtils.parseCidr(bridgeCidr)) : List.of());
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

    /**
     * Warns of a bridge subnet conflict, from a flow's one read of the bridge, against the given
     * route lines, or the host's when {@code null}, on any platform: the caller decided the check
     * applies ({@link HostNetworkChecks}, Linux only).
     *
     * @return the diagnostic, which later steps reuse without probing again, or null when there is no conflict
     */
    static String warnIfConflictDiagnostic(BridgeRead bridge, List<String> hostRoutes) {
        try {
            var diagnostic = conflictDiagnostic(bridge, hostRoutes);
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
        return conflictDiagnostic(bridge, null);
    }

    /** {@link #detectConflictDiagnostic(BridgeRead)} against the given route lines, or the host's when {@code null}. */
    private static String conflictDiagnostic(BridgeRead bridge, List<String> hostRoutes) {
        try {
            var result = detect(bridge, hostRoutes);
            if (!result.conflictDetected()) return null;
            var text = new StringBuilder("Possible cause: the Incus bridge subnet (" + result.oldSubnet()
                    + ") overlaps with a host route:\n  " + result.conflictingRoute());
            if (result.newSubnet() != null) {
                for (var line : explainConflict(result.conflictingRoute())) text.append("\n  ").append(line);
            }
            text.append("\n\nDNS queries to the bridge gateway are likely being routed"
                    + " through the VPN instead of reaching the bridge, and the host may lose its own"
                    + " access to that part of the VPN's network, DNS included.");
            if (result.newSubnet() != null) {
                text.append("\n\nFix: run 'isx doctor', which offers to move the bridge to a free subnet.");
            } else {
                text.append("\n");
                for (var line : noFreeSubnet(result)) text.append("\n  ").append(line);
                text.append("\n\nFix: free one, then run 'isx doctor', which offers to move the bridge to it.");
            }
            return text.toString();
        } catch (Exception e) {
            return null;
        }
    }
}
