package dev.incusspawn.incus;

import dev.incusspawn.Platform;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BridgeSubnetCheckTest {

    private static final List<String> SAMPLE_ROUTES = List.of(
            "default via 192.168.1.1 dev wlp3s0 proto dhcp metric 600",
            "10.0.0.0/8 via 10.64.0.1 dev tun0",
            "10.166.11.0/24 dev incusbr0 proto kernel scope link src 10.166.11.1",
            "192.168.1.0/24 dev wlp3s0 proto kernel scope link src 192.168.1.100");

    @Test
    void findConflictingRouteDetectsVpnOverlap() {
        var conflict = BridgeSubnetCheck.findConflictingRoute("10.166.11.1/24", SAMPLE_ROUTES);
        assertNotNull(conflict);
        assertTrue(conflict.contains("10.0.0.0/8"));
    }

    @Test
    void findConflictingRouteSkipsBridgeRoutes() {
        var routes = List.of(
                "default via 192.168.1.1 dev wlp3s0",
                "10.166.11.0/24 dev incusbr0 proto kernel scope link src 10.166.11.1");
        var conflict = BridgeSubnetCheck.findConflictingRoute("10.166.11.1/24", routes);
        assertNull(conflict);
    }

    @Test
    void findConflictingRouteSkipsDefaultRoute() {
        var routes = List.of("default via 192.168.1.1 dev wlp3s0");
        var conflict = BridgeSubnetCheck.findConflictingRoute("10.166.11.1/24", routes);
        assertNull(conflict);
    }

    @Test
    void findConflictingRouteReturnsNullWhenNoConflict() {
        var routes = List.of(
                "default via 192.168.1.1 dev wlp3s0",
                "192.168.1.0/24 dev wlp3s0 proto kernel scope link src 192.168.1.100",
                "172.20.0.0/24 dev incusbr0 proto kernel scope link src 172.20.0.1");
        var conflict = BridgeSubnetCheck.findConflictingRoute("172.20.0.1/24", routes);
        assertNull(conflict);
    }

    @Test
    void findConflictingRouteReturnsFirstConflict() {
        var routes = List.of(
                "10.0.0.0/8 via 10.64.0.1 dev tun0",
                "10.64.0.0/10 dev tun0 scope link");
        var conflict = BridgeSubnetCheck.findConflictingRoute("10.166.11.1/24", routes);
        assertNotNull(conflict);
        assertTrue(conflict.contains("10.0.0.0/8"));
    }

    @Test
    void findNonConflictingSubnetReturnsFirstCandidate() {
        var routes = List.of(
                "default via 192.168.1.1 dev wlp3s0",
                "10.0.0.0/8 via 10.64.0.1 dev tun0",
                "10.166.11.0/24 dev incusbr0 proto kernel scope link src 10.166.11.1",
                "192.168.1.0/24 dev wlp3s0");
        var subnet = BridgeSubnetCheck.findNonConflictingSubnet("10.166.11.1/24", routes);
        assertEquals("172.16.128.1/24", subnet);
    }

    @Test
    void findNonConflictingSubnetSkipsConflicting() {
        var routes = List.of(
                "172.16.128.0/24 dev somedev",
                "172.16.129.0/24 dev somedev2");
        var subnet = BridgeSubnetCheck.findNonConflictingSubnet("10.166.11.1/24", routes);
        assertEquals("172.16.130.1/24", subnet);
    }

    @Test
    void findNonConflictingSubnetSkipsCurrentBridgeSubnet() {
        var routes = List.of(
                "172.16.128.0/24 dev incusbr0 proto kernel scope link src 172.16.128.1");
        var subnet = BridgeSubnetCheck.findNonConflictingSubnet("172.16.128.1/24", routes);
        assertEquals("172.16.129.1/24", subnet);
    }

    @Test
    void findNonConflictingSubnetReturnsNullWhenAllConflict() {
        var routes = List.of("172.16.0.0/12 via 10.0.0.1 dev tun0", "10.0.0.0/8 dev wt0 table 7120",
                "192.168.0.0/16 via 10.0.0.1 dev tun0");
        var subnet = BridgeSubnetCheck.findNonConflictingSubnet("10.166.11.1/24", routes);
        assertNull(subnet);
    }

    /**
     * With all of 172.16.0.0/16 and 10.0.0.0/8 routed, the bridge goes to a free /24 of Docker's
     * pools as a last resort, never onto a Docker network's route (Sanne, #3302).
     */
    @Test
    void dockerPoolsAreTheLastResort() {
        var routes = List.of("10.0.0.0/8 dev wt0 table 7120", "172.16.0.0/16 via 10.0.0.1 dev tun0",
                "172.24.0.0/16 dev docker0 proto kernel scope link src 172.24.0.1 linkdown");
        assertEquals("172.25.0.1/24", BridgeSubnetCheck.findNonConflictingSubnet("10.166.11.1/24", routes));
        var allOf172 = List.of("10.0.0.0/8 dev wt0 table 7120", "172.16.0.0/12 via 10.0.0.1 dev tun0",
                "192.168.1.0/24 dev wlp3s0 proto kernel scope link src 192.168.1.100");
        assertEquals("192.168.128.1/24", BridgeSubnetCheck.findNonConflictingSubnet("10.166.11.1/24", allOf172));
    }

    @Test
    void detectAndFixNoConflict() {
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("172.20.0.1/24");

        try (var routes = mockStatic(BridgeSubnetCheck.class, CALLS_REAL_METHODS)) {
            routes.when(BridgeSubnetCheck::getHostRoutes).thenReturn(List.of(
                    "default via 192.168.1.1 dev wlp3s0",
                    "192.168.1.0/24 dev wlp3s0 proto kernel scope link src 192.168.1.100"));
            var result = BridgeSubnetCheck.detectAndFix(incus);
            assertFalse(result.conflictDetected());
            assertNull(result.conflictingRoute());
            assertNull(result.newSubnet());
        }
    }

    @Test
    void detectConflictDiagnosticReturnsNullWhenNoConflict() {
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("172.20.0.1/24");

        try (var routes = mockStatic(BridgeSubnetCheck.class, CALLS_REAL_METHODS)) {
            routes.when(BridgeSubnetCheck::getHostRoutes).thenReturn(List.of(
                    "default via 192.168.1.1 dev wlp3s0",
                    "192.168.1.0/24 dev wlp3s0 proto kernel scope link src 192.168.1.100"));
            var diagnostic = BridgeSubnetCheck.detectConflictDiagnostic(incus);
            assertNull(diagnostic);
        }
    }

    // VPN routes in a policy routing table (e.g. table 75) must be detected as
    // conflicts, since they override main-table routes via ip rule priority.
    @Test
    void findConflictingRouteDetectsVpnInPolicyRoutingTable() {
        var routes = List.of(
                "default via 192.168.0.254 dev wlp9s0f0 proto dhcp src 192.168.0.24 metric 600",
                "10.26.206.0/24 dev incusbr0 proto kernel scope link src 10.26.206.1 metric 426",
                "192.168.0.0/24 dev wlp9s0f0 proto kernel scope link src 192.168.0.24 metric 600",
                "10.0.0.0/8 via 10.44.48.1 dev tun0 table 75 proto static metric 50",
                "10.44.48.0/20 dev tun0 table 75 proto kernel scope link src 10.44.48.62 metric 50",
                "local 10.26.206.1 dev incusbr0 table local proto kernel scope host src 10.26.206.1",
                "broadcast 10.26.206.255 dev incusbr0 table local proto kernel scope link src 10.26.206.1",
                "local 10.44.48.62 dev tun0 table local proto kernel scope host src 10.44.48.62");
        var conflict = BridgeSubnetCheck.findConflictingRoute("10.26.206.1/24", routes);
        assertNotNull(conflict);
        assertTrue(conflict.contains("10.0.0.0/8"));
    }

    // Candidate subnet selection must also consider routes from policy routing
    // tables, not just the main table, to avoid picking a subnet claimed by a VPN.
    @Test
    void findNonConflictingSubnetWorksWithPolicyRoutingTables() {
        var routes = List.of(
                "default via 192.168.0.254 dev wlp9s0f0 proto dhcp",
                "10.0.0.0/8 via 10.44.48.1 dev tun0 table 75 proto static",
                "local 10.26.206.1 dev incusbr0 table local proto kernel scope host",
                "broadcast 10.26.206.255 dev incusbr0 table local proto kernel scope link");
        var subnet = BridgeSubnetCheck.findNonConflictingSubnet("10.26.206.1/24", routes);
        assertEquals("172.16.128.1/24", subnet);
    }

    // Entries from the kernel's local table (local, broadcast) must not trigger
    // false-positive conflicts when processing `ip route show table all` output.
    @Test
    void findConflictingRouteSkipsLocalTableEntries() {
        var routes = List.of(
                "local 10.166.11.1 dev incusbr0 table local proto kernel scope host src 10.166.11.1",
                "broadcast 10.166.11.255 dev incusbr0 table local proto kernel scope link src 10.166.11.1",
                "local 127.0.0.0/8 dev lo table local proto kernel scope host src 127.0.0.1");
        var conflict = BridgeSubnetCheck.findConflictingRoute("10.166.11.1/24", routes);
        assertNull(conflict);
    }

    @Test
    void findConflictingRouteHandlesEmptyRoutes() {
        var conflict = BridgeSubnetCheck.findConflictingRoute("10.166.11.1/24", List.of());
        assertNull(conflict);
    }

    @Test
    void findConflictingRouteHandlesMalformedLines() {
        var routes = List.of("", "   ", "unreachable", "blackhole 10.0.0.0/8");
        var conflict = BridgeSubnetCheck.findConflictingRoute("10.166.11.1/24", routes);
        assertNull(conflict);
    }

    private static final List<String> VPN_ROUTES = List.of(
            "default via 192.168.1.1 dev wlp3s0",
            "10.0.0.0/8 via 10.64.0.1 dev tun0",
            "10.166.11.0/24 dev incusbr0 proto kernel scope link src 10.166.11.1");

    // isx doctor reports the conflict, and the subnet it would move to, before the user agrees
    // to anything: reading it must not reconfigure the bridge (#1203).
    @Test
    void detectReportsTheConflictAndTheFreeSubnetWithoutReconfiguring() {
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("10.166.11.1/24");

        try (var routes = mockStatic(BridgeSubnetCheck.class, CALLS_REAL_METHODS)) {
            routes.when(BridgeSubnetCheck::getHostRoutes).thenReturn(VPN_ROUTES);
            var result = BridgeSubnetCheck.detect(incus);
            assertTrue(result.conflictDetected());
            assertEquals("10.166.11.1/24", result.oldSubnet());
            assertTrue(result.conflictingRoute().contains("10.0.0.0/8"));
            assertEquals("172.16.128.1/24", result.newSubnet());
        }
        verify(incus, never()).networkConfigSet(anyString(), anyString(), anyString());
    }

    @Test
    void detectAndFixMovesTheBridgeToTheFreeSubnet() {
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("10.166.11.1/24");

        try (var routes = mockStatic(BridgeSubnetCheck.class, CALLS_REAL_METHODS)) {
            routes.when(BridgeSubnetCheck::getHostRoutes).thenReturn(VPN_ROUTES);
            assertEquals("172.16.128.1/24", BridgeSubnetCheck.detectAndFix(incus).newSubnet());
        }
        verify(incus).networkConfigSet("incusbr0", "ipv4.address", "172.16.128.1/24");
    }

    // On Linux the diagnostic points at the narrow remedy, not at all of isx init (#1203).
    @Test
    @EnabledOnOs(OS.LINUX)
    void diagnosticPointsAtDoctorOnLinux() {
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("10.166.11.1/24");

        try (var routes = mockStatic(BridgeSubnetCheck.class, CALLS_REAL_METHODS)) {
            routes.when(BridgeSubnetCheck::getHostRoutes).thenReturn(VPN_ROUTES);
            var diagnostic = BridgeSubnetCheck.detectConflictDiagnostic(incus);
            assertTrue(diagnostic.contains("'isx doctor'"), diagnostic);
            assertFalse(diagnostic.contains("isx init"), diagnostic);
        }
    }

    // Off Linux, isx init never reconfigures the bridge and the host's routes are not the VM's (#1202).
    @Test
    void noDiagnosticOffLinux() {
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("10.166.11.1/24");

        try (var routes = mockStatic(BridgeSubnetCheck.class, CALLS_REAL_METHODS);
             var platform = mockStatic(Platform.class)) {
            routes.when(BridgeSubnetCheck::getHostRoutes).thenReturn(VPN_ROUTES);
            platform.when(Platform::isLinux).thenReturn(false);
            platform.when(Platform::isMacOS).thenReturn(true);
            assertNull(BridgeSubnetCheck.detectConflictDiagnostic(incus));
        }
    }

    // An IPv6-only bridge has nothing a host route could overlap; doctor must not warn about it.
    @Test
    void detectFindsNoConflictOnABridgeWithoutIpv4() {
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("none");

        try (var routes = mockStatic(BridgeSubnetCheck.class, CALLS_REAL_METHODS)) {
            routes.when(BridgeSubnetCheck::getHostRoutes).thenReturn(VPN_ROUTES);
            var result = BridgeSubnetCheck.detect(incus);
            assertFalse(result.conflictDetected());
            assertNull(result.oldSubnet());
        }
    }

    // An address without a prefix length is the /24 BridgeAddress takes it for, not one host.
    @Test
    void detectReadsAPrefixlessBridgeAddressAsASlash24() {
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("10.166.11.1");

        try (var routes = mockStatic(BridgeSubnetCheck.class, CALLS_REAL_METHODS)) {
            routes.when(BridgeSubnetCheck::getHostRoutes).thenReturn(List.of("10.166.11.128/25 dev tun0"));
            assertTrue(BridgeSubnetCheck.detect(incus).conflictDetected());
        }
    }

    // ---- A host with Docker and NetBird (#3294) ----

    /**
     * Docker's leftovers in every default pool, and NetBird's table 7120 routing all of
     * {@code 10.0.0.0/8} with an exit node's default route: what the first install met (#3294).
     */
    private static List<String> dockerAndNetBird() {
        var routes = new java.util.ArrayList<>(List.of(
                "default via 192.168.1.1 dev wlp3s0 proto dhcp metric 600",
                "10.0.0.0/8 dev wt0 table 7120",
                "default dev wt0 table 7120",
                "100.92.0.0/16 dev wt0 proto kernel scope link src 100.92.4.7",
                "10.166.11.0/24 dev incusbr0 proto kernel scope link src 10.166.11.1",
                "172.17.0.0/16 dev docker0 proto kernel scope link src 172.17.0.1 linkdown"));
        for (int second = 18; second <= 31; second++) {
            routes.add("172." + second + ".0.0/16 dev br-" + String.format("%012x", second)
                    + " proto kernel scope link src 172." + second + ".0.1 linkdown");
        }
        for (int third = 0; third < 256; third += 16) {
            routes.add("192.168." + third + ".0/20 dev br-" + String.format("%012x", 0xc0a800 + third)
                    + " proto kernel scope link src 192.168." + third + ".1 linkdown");
        }
        return routes;
    }

    @Test
    void aSubnetOutsideDockerPoolsIsFoundBesideNetBird() {
        var routes = dockerAndNetBird();
        assertNotNull(BridgeSubnetCheck.findConflictingRoute("10.166.11.1/24", routes));
        assertEquals("172.16.128.1/24", BridgeSubnetCheck.findNonConflictingSubnet("10.166.11.1/24", routes));
    }

    /** NetBird often routes wide parts of 10.0.0.0/8: the search finds the gap between them. */
    @Test
    void aGapInWideTenRoutesIsFound() {
        var routes = new java.util.ArrayList<>(dockerAndNetBird());
        routes.remove("10.0.0.0/8 dev wt0 table 7120");
        routes.addAll(List.of(
                "172.16.0.0/16 dev br-0123456789ab proto kernel scope link src 172.16.0.1",
                "10.0.0.0/9 dev wt0 table 7120",
                "10.128.0.0/10 dev wt0 table 7120",
                "10.192.0.0/11 dev wt0 table 7120",
                "10.224.0.0/24 dev wt0 table 7120",
                "10.224.1.128/25 dev wt0 table 7120"));
        assertEquals("10.224.2.1/24", BridgeSubnetCheck.findNonConflictingSubnet("10.166.11.1/24", routes));
    }

    /** With every subnet taken, detect names the routes that take them, grouped by who holds them. */
    @Test
    void everySubnetTakenNamesWhatHoldsThem() {
        var routes = new java.util.ArrayList<>(dockerAndNetBird());
        routes.addAll(List.of(
                "172.16.0.0/20 dev br-0123456789ab proto kernel scope link src 172.16.0.1 linkdown",
                "172.16.16.0/20 dev podman1 proto kernel scope link src 172.16.16.1",
                "172.16.32.0/19 dev virbr1 proto kernel scope link src 172.16.32.1",
                "172.16.64.0/18 via 192.168.1.9 dev tun0",
                "172.16.128.0/17 dev wt0 table 7120"));
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("10.166.11.1/24");
        var result = BridgeSubnetCheck.detect(incus, routes);
        assertTrue(result.conflictDetected());
        assertNull(result.newSubnet());
        var lines = BridgeSubnetCheck.noFreeSubnet(result);
        var text = String.join("\n", lines);
        assertTrue(text.contains("172.16.0.0/16 and 10.0.0.0/8, then Docker's 172.16.0.0/12 and 192.168.0.0/16"), text);
        // Docker's pools are the last resort, so its unused networks there are named as taking them
        assertTrue(text.contains("Docker networks hold 32 routes (docker0, br-000000000012, br-000000000013 and 29 more), 32 of them unused"), text);
        assertTrue(text.contains("'docker network prune'"), text);
        assertTrue(text.contains("Podman networks hold 1 route (podman1)") && text.contains("'podman network prune'"), text);
        assertTrue(text.contains("libvirt networks hold 1 route (virbr1)"), text);
        assertTrue(text.contains("NetBird holds 2 routes, which isx cannot move: 10.0.0.0/8 dev wt0 table 7120, 172.16.128.0/17 dev wt0 table 7120."), text);
        assertTrue(text.contains("Other routes: 172.16.64.0/18 dev tun0."), text);
        // The NetBird route the bridge overlaps is named once, with the others
        assertEquals(1, lines.stream().filter(l -> l.startsWith("NetBird")).count(), text);
    }

    /** A route a known program holds says whose it is, on every path that warns of the overlap. */
    @Test
    void theConflictingRouteSaysWhoseItIs() {
        assertEquals(List.of("NetBird holds 1 route, which isx cannot move: 10.0.0.0/8 dev wt0 table 7120."),
                BridgeSubnetCheck.explainConflict("10.0.0.0/8 dev wt0 table 7120"));
        assertEquals(List.of(), BridgeSubnetCheck.explainConflict("10.0.0.0/8 via 10.64.0.1 dev tun0"));
    }

    /** Some 65,000 candidate subnets against a host's many routes stay a fast search. */
    @Test
    void aHostWithManyRoutesIsSearchedQuickly() {
        var routes = new java.util.ArrayList<String>();
        for (int i = 0; i < 65536; i += 2) routes.add("10." + (i >> 8) + "." + (i & 0xff) + ".0/24 dev wt0 table 7120");
        routes.add("172.16.0.0/16 dev tun0");
        assertEquals("10.128.1.1/24", BridgeSubnetCheck.findNonConflictingSubnet("10.0.0.1/24", routes));
        routes.add("10.0.0.0/8 dev tun0");
        routes.add("172.16.0.0/12 dev tun0");
        routes.add("192.168.0.0/16 dev tun0");
        assertTimeoutPreemptively(java.time.Duration.ofSeconds(5),
                () -> assertNull(BridgeSubnetCheck.findNonConflictingSubnet("10.0.0.1/24", routes)));
    }

    /** A full-tunnel VPN's two halves of the address space are a default route, not a conflict. */
    @Test
    void halfRoutesOfAFullTunnelVpnAreNotAConflict() {
        var routes = List.of("0.0.0.0/1 via 10.8.0.1 dev tun0", "128.0.0.0/1 via 10.8.0.1 dev tun0");
        assertNull(BridgeSubnetCheck.findConflictingRoute("10.166.11.1/24", routes));
        assertEquals("172.16.128.1/24", BridgeSubnetCheck.findNonConflictingSubnet("10.166.11.1/24", routes));
    }

    /** A network already routed through the bridge is taken: moving the bridge onto it would shadow that route. */
    @Test
    void aRouteThroughTheBridgeIsTakenButNeverAConflict() {
        var routes = List.of(
                "10.166.11.0/24 dev incusbr0 proto kernel scope link src 10.166.11.1",
                "172.16.128.0/24 via 10.166.11.50 dev incusbr0");
        assertNull(BridgeSubnetCheck.findConflictingRoute("10.166.11.1/24", routes));
        assertEquals("172.16.129.1/24", BridgeSubnetCheck.findNonConflictingSubnet("10.166.11.1/24", routes));
    }

    /** Each range is searched from its middle, so the bridge avoids the low subnets home routers hand out. */
    @Test
    void theBridgeAvoidsHomeRouterSubnets() {
        assertEquals("10.128.0.1/24", BridgeSubnetCheck.findNonConflictingSubnet("10.166.11.1/24",
                List.of("172.16.0.0/16 via 10.0.0.1 dev tun0")));
        // The lower half is still searched when the upper one is taken
        assertEquals("10.0.0.1/24", BridgeSubnetCheck.findNonConflictingSubnet("10.166.11.1/24",
                List.of("172.16.0.0/16 via 192.168.1.9 dev tun0", "10.128.0.0/9 dev wt0 table 7120")));
    }
}
