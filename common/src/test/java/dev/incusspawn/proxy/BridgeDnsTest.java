package dev.incusspawn.proxy;

import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static dev.incusspawn.proxy.BridgeDns.BEGIN;
import static dev.incusspawn.proxy.BridgeDns.END;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BridgeDnsTest {

    private static final String GITHUB_BLOCK = BEGIN + """

            address=/github.com/10.0.0.1
            local=/github.com/
            """ + END;

    @Test
    void answersOtherRecordTypesLocallyInsteadOfWithTheWildcardAddress() {
        // An AAAA answer of :: reads as loopback to clients, and made a nested isx refuse every
        // intercepted domain as host-local (#814).
        assertEquals(BEGIN + """

                address=/api.anthropic.com/10.0.0.1
                local=/api.anthropic.com/
                address=/github.com/10.0.0.1
                local=/github.com/
                """ + END,
                BridgeDns.render("", Set.of("github.com", "api.anthropic.com"), "10.0.0.1"));
    }

    /**
     * {@code exposed-host-ports:} names the proxy's listen address host.isx.internal (#2117): in
     * isx's block, beside the domains, at an address of its own, which on macOS is not the
     * gateway; and only while a port is exposed.
     */
    @Test
    void theExposedHostNameGoesInTheBlockAtItsOwnAddressOnlyWhenGiven() {
        var withHost = BridgeDns.render("", Set.of("github.com"), "10.0.0.1", "192.168.64.1");
        assertEquals(BEGIN + """

                address=/github.com/10.0.0.1
                local=/github.com/
                address=/host.isx.internal/192.168.64.1
                local=/host.isx.internal/
                """ + END, withHost);
        assertEquals(GITHUB_BLOCK, BridgeDns.render(withHost, Set.of("github.com"), "10.0.0.1", null),
                "a rewrite with no port exposed removes it, with nothing else changed");
        assertEquals(Set.of("10.0.0.1"), BridgeDns.overrideAddresses(withHost),
                "it is not an address the intercepted domains point at, which the stale-gateway check reads");
        assertTrue(BridgeDns.status(withHost, Set.of("github.com"), "10.0.0.1", "192.168.64.1").complete());
        assertTrue(BridgeDns.status(withHost, Set.of("github.com"), "10.0.0.1").complete(),
                "a line left while nothing is exposed sends instances only where nothing relays");
    }

    @Test
    void aMissingOrMisaddressedExposedHostNameIsIncomplete() {
        var missing = BridgeDns.status(GITHUB_BLOCK, Set.of("github.com"), "10.0.0.1", "10.0.0.1");
        assertEquals(List.of("host.isx.internal"), missing.missing());
        assertEquals("missing: host.isx.internal", missing.describe());

        var elsewhere = BridgeDns.render("", Set.of("github.com"), "10.0.0.1", "192.168.64.1");
        var stale = BridgeDns.status(elsewhere, Set.of("github.com"), "10.0.0.1", "192.168.64.7");
        assertEquals(List.of("host.isx.internal"), stale.stale());
        assertEquals("host.isx.internal pointing at another address than the proxy's", stale.describe());
    }

    /** On macOS a CLI writer points the name at the Mac's end of the VM link, not the VM's gateway. */
    @Test
    void aCliWritersExposedHostAddressIsTheGatewayOnLinuxAndTheVmLinkOnMacOs() throws Exception {
        var exposing = dev.incusspawn.config.Jjq.spawnConfig("exposed-host-ports: [11434]");
        var none = dev.incusspawn.config.Jjq.spawnConfig("{}");
        assertEquals("10.0.0.1", ProxyConfig.bridgeDnsHostAddress(exposing, "10.0.0.1", false, () -> fail("not on Linux")));
        assertEquals("192.168.64.1", ProxyConfig.bridgeDnsHostAddress(exposing, "10.0.0.1", true, () -> "192.168.64.1"));
        assertNull(ProxyConfig.bridgeDnsHostAddress(exposing, "10.0.0.1", true, () -> null), "no VM link up: no line");
        assertNull(ProxyConfig.bridgeDnsHostAddress(none, "10.0.0.1", true, () -> fail("nothing exposed: never asked")));
    }

    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    void aCliWriterAddsTheExposedHostNameOnlyWhileAPortIsExposed() throws Exception {
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("10.0.0.1/24");
        when(incus.networkConfigGet("incusbr0", "raw.dnsmasq")).thenReturn("");
        var exposing = dev.incusspawn.config.Jjq.spawnConfig("exposed-host-ports: [11434]");
        assertFalse(ProxyConfig.bridgeDnsDomains(exposing).contains("host.isx.internal"),
                "it is never an intercepted domain, which gets a certificate and port 443");
        ProxyConfig.writeBridgeDns(incus, exposing);
        var written = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(incus).networkConfigSet(eq("incusbr0"), eq("raw.dnsmasq"), written.capture());
        assertTrue(written.getValue().contains("address=/host.isx.internal/10.0.0.1\nlocal=/host.isx.internal/"),
                written.getValue());

        reset(incus);
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("10.0.0.1/24");
        when(incus.networkConfigGet("incusbr0", "raw.dnsmasq")).thenReturn(written.getValue());
        ProxyConfig.writeBridgeDns(incus, dev.incusspawn.config.Jjq.spawnConfig("exposed-host-ports: [53]"));
        verify(incus).networkConfigSet(eq("incusbr0"), eq("raw.dnsmasq"), written.capture());
        assertFalse(written.getValue().contains("host.isx.internal"), written.getValue());
    }

    @Test
    void overrideAddressesAreTheOnesInIsxsBlockOnly() {
        var config = "address=/corp.example/10.9.9.9\naddress=/github.com/::\n" + GITHUB_BLOCK;
        assertEquals(Set.of("10.0.0.1"), BridgeDns.overrideAddresses(config));
        assertEquals(Set.of(), BridgeDns.overrideAddresses("address=/corp.example/10.9.9.9"));
    }

    @Test
    void migratesTheReleasedLayoutAndKeepsEveryUserLine() {
        var released = """
                server=/corp/10.1.1.1
                no-hosts
                address=/lan/192.168.1.5
                local=/lan/
                address=/github.com/10.0.0.1
                address=/github.com/::
                address=/old.example/10.0.0.1
                address=/old.example/::""";
        assertEquals("""
                server=/corp/10.1.1.1
                no-hosts
                address=/lan/192.168.1.5
                local=/lan/
                """ + GITHUB_BLOCK,
                BridgeDns.render(released, Set.of("github.com"), "10.0.0.1"));
    }

    /**
     * A {@code local=} line without its {@code address=} partner answers NXDOMAIN for the whole
     * domain, so a rewrite must never leave one behind for a domain it stopped intercepting.
     */
    @Test
    void aDroppedDomainTakesBothOfItsLinesWithIt() {
        var existing = "no-hosts\n" + BEGIN + """

                address=/github.com/10.0.0.1
                local=/github.com/
                address=/quay.io/10.0.0.1
                local=/quay.io/
                """ + END;
        assertEquals("no-hosts\n" + GITHUB_BLOCK, BridgeDns.render(existing, Set.of("github.com"), "10.0.0.1"));
    }

    /**
     * What a downgrade to a release before the block leaves: it drops every {@code address=}
     * line, keeps the rest of the block as user lines, and appends its own layout after it.
     * Upgrading again must converge on one clean block.
     */
    @Test
    void recoversFromADowngradeRoundTrip() {
        var downgraded = BEGIN + """

                local=/github.com/
                local=/quay.io/
                """ + END + """

                address=/github.com/10.0.0.1
                address=/github.com/::""";
        var rewritten = BridgeDns.render(downgraded, Set.of("github.com"), "10.0.0.1");
        assertEquals(GITHUB_BLOCK, rewritten);
        assertEquals(rewritten, BridgeDns.render(rewritten, Set.of("github.com"), "10.0.0.1"),
                "a second rewrite must be a no-op, or every heal restarts dnsmasq");
    }

    @Test
    void anUnterminatedBlockRunsToTheEnd() {
        var existing = "no-hosts\n" + BEGIN + "\naddress=/quay.io/10.0.0.1\nlocal=/quay.io/";
        assertEquals("no-hosts", BridgeDns.withoutOverrides(existing));
    }

    @Test
    void clearingKeepsUserLinesAndDropsBothLayouts() {
        var existing = "no-hosts\nlocal=/lan/\naddress=/quay.io/10.0.0.1\naddress=/quay.io/::\n" + GITHUB_BLOCK;
        assertEquals("no-hosts\nlocal=/lan/", BridgeDns.withoutOverrides(existing));
    }

    @Test
    void statusNamesMissingDomainsAndTheOldLayoutSeparately() {
        var config = BEGIN + """

                address=/api.anthropic.com/10.0.0.1
                local=/api.anthropic.com/
                address=/ghcr.io/10.0.0.1
                """ + END + """

                address=/github.com/10.0.0.1
                address=/github.com/::""";
        var status = BridgeDns.status(config, Set.of("api.anthropic.com", "ghcr.io", "github.com"), "10.0.0.1");
        assertFalse(status.complete());
        assertEquals(List.of("ghcr.io"), status.missing());
        assertEquals(List.of("github.com"), status.legacy());
        assertEquals("missing: ghcr.io; AAAA answered with :: (the pre-#814 layout) for: github.com",
                status.describe());
        assertTrue(BridgeDns.status(GITHUB_BLOCK, Set.of("github.com"), "10.0.0.1").complete());
    }

    /**
     * After the bridge's address changes, overrides for the old gateway send every intercepted
     * domain where the proxy no longer listens (#840). Doctor and the TUI's auto-heal only repair
     * what {@code status()} reports, so it must report them.
     */
    @Test
    void overridesForAnOldGatewayAreStale() {
        var status = BridgeDns.status(GITHUB_BLOCK, Set.of("github.com"), "10.0.5.1");
        assertFalse(status.complete());
        assertEquals(List.of(), status.missing());
        assertEquals(List.of("github.com"), status.stale());
        assertEquals("pointing at another address than the gateway 10.0.5.1: github.com", status.describe());
    }

    @Test
    void writeBridgeDnsSkipsAnUnchangedConfig() {
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("10.0.0.1/24");
        when(incus.networkConfigGet("incusbr0", "raw.dnsmasq")).thenReturn(GITHUB_BLOCK);
        ProxyConfig.writeBridgeDns(incus, Set.of("github.com"), ProxyConfig.resolveGatewayIp(incus), null);
        verify(incus, never()).networkConfigSet(any(), any(), any());
    }

    /** An uninstall or a reset fails when the overrides stay, as when Incus refuses the write. */
    @Test
    void clearBridgeDnsSaysWhetherTheOverridesWentAway() {
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet("incusbr0", "raw.dnsmasq")).thenReturn(GITHUB_BLOCK);
        assertTrue(ProxyConfig.clearBridgeDns(incus));
        verify(incus).networkConfigSet("incusbr0", "raw.dnsmasq", BridgeDns.withoutOverrides(GITHUB_BLOCK));

        doThrow(new IncusException("refused")).when(incus).networkConfigSet(any(), any(), any());
        var recorded = RecordingOutput.during(() -> assertFalse(ProxyConfig.clearBridgeDns(incus)));
        assertEquals(1, recorded.warnings().size(), recorded.events()::toString);
    }

    @Test
    void writeBridgeDnsRefusesToRemoveEveryOverride() {
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet("incusbr0", "raw.dnsmasq")).thenReturn(GITHUB_BLOCK);
        // Only clearBridgeDns removes the block; an empty set is a caller that forgot the domains (#1354)
        assertThrows(IllegalArgumentException.class, () -> ProxyConfig.writeBridgeDns(incus, Set.of(), "10.0.0.1", null));
        verify(incus, never()).networkConfigSet(any(), any(), any());
    }

    /**
     * The overrides written go to the client log, not to the person running {@code isx init}
     * (#2528), and never to raw stdout under the TUI (#1703): nothing reaches the bound output.
     */
    @Test
    void configuringTheOverridesPrintsNothing() {
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet("incusbr0", "raw.dnsmasq")).thenReturn(GITHUB_BLOCK);

        var out = RecordingOutput.during(
                () -> ProxyConfig.writeBridgeDns(incus, Set.of("github.com"), "10.0.0.1", null));

        assertEquals(List.of(), out.lines());
    }

    @Test
    void configureBridgeDnsWithRetryStopsBackgroundThreadWhenClosed() throws Exception {
        var configured = new java.util.concurrent.atomic.AtomicInteger();
        try (var immediate = ProxyConfig.configureBridgeDnsWithRetry(() -> {}, configured::incrementAndGet)) {
            assertEquals(1, configured.get());
        }

        var handle = ProxyConfig.configureBridgeDnsWithRetry(() -> {
            throw new IllegalStateException("daemon not ready");
        }, configured::incrementAndGet);
        var threadHandle = assertInstanceOf(ProxyConfig.ThreadRetryHandle.class, handle);
        handle.close();
        assertTrue(dev.incusspawn.util.Eventually.holdsWithin(java.time.Duration.ofSeconds(5),
                () -> !threadHandle.isAlive()), "closing the retry handle must stop the background thread");
        assertEquals(1, configured.get(), "a closed retry must never report DNS configured");
    }
}
