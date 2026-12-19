package dev.incusspawn.incus;

import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The route and firewall checks of a branch and a shell run at once, and warn in their old order (#3377). */
class HostNetworkChecksTest {

    private static final String CONFLICTING_ROUTE = "10.166.0.0/16 dev tun0 proto static";

    /** A firewall that is installed and stopped, whose first probe waits until released. */
    private static class StoppedFirewall implements FirewallDetector.Probes {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);

        @Override public FirewalldCheck.State firewalldState() throws InterruptedException {
            started.countDown();
            release.await();
            return FirewalldCheck.State.INACTIVE;
        }
        @Override public boolean ufwActive() { return false; }
        @Override public boolean firewalldInstalled() { return true; }
        @Override public boolean ufwInstalled() { return false; }
    }

    private static BridgeRead bridge() {
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet(BridgeAddress.BRIDGE, "ipv4.address")).thenReturn("10.166.11.1/24");
        return BridgeRead.of(incus);
    }

    @Test
    void bothChecksRunBeforeTheFlowAsksAndWarnInTheirOldOrder() throws Exception {
        var routesStarted = new CountDownLatch(1);
        var routesRelease = new CountDownLatch(1);
        var routes = HostNetworkChecks.started("test-routes", new FutureTask<>(() -> {
            routesStarted.countDown();
            routesRelease.await();
            return List.of(CONFLICTING_ROUTE);
        }));
        var firewall = new StoppedFirewall();
        var checks = new HostNetworkChecks(routes, new FirewallDetector.Check(firewall).start());

        // Both are running, each still waiting, before the flow asks for either: neither waits for the other
        assertTrue(routesStarted.await(10, TimeUnit.SECONDS), "the route check did not start before warn");
        assertTrue(firewall.started.await(10, TimeUnit.SECONDS), "the firewall check did not start before warn");

        // The firewall answers first; its warning still comes after the subnet's
        firewall.release.countDown();
        routesRelease.countDown();
        String[] diagnostic = new String[1];
        var recorded = RecordingOutput.during(() -> diagnostic[0] = checks.warn(bridge()));

        assertNotNull(diagnostic[0]);
        assertTrue(diagnostic[0].contains(CONFLICTING_ROUTE), diagnostic[0]);
        var banners = recorded.events().stream()
                .filter(e -> e.kind() == RecordingOutput.Kind.WARN_BANNER)
                .map(RecordingOutput.Event::msg).toList();
        assertEquals(List.of("Bridge subnet conflict detected:", "firewalld is not running:"), banners);
    }

    @Test
    void noChecksWarnOfNothing() {
        String[] diagnostic = {"unset"};
        var recorded = RecordingOutput.during(() -> diagnostic[0] = HostNetworkChecks.NONE.warn(bridge()));
        assertNull(diagnostic[0]);
        assertEquals(List.of(), recorded.events());
    }

    @Test
    void aStartedFirewallCheckThatFoundNothingIsNotStartedAgain() {
        var firewall = new StoppedFirewall() {
            @Override public FirewalldCheck.State firewalldState() {
                started.countDown();
                return FirewalldCheck.State.ACTIVE;
            }
        };
        var check = new FirewallDetector.Check(firewall);
        var banners = new java.util.ArrayList<String>();
        assertEquals(false, check.start().warn((title, d) -> banners.add(title)));
        assertEquals(FirewallDetector.Pending.NOTHING, check.start(), "a quiet check must not probe again");
        assertEquals(List.of(), banners);
    }
}
