package dev.incusspawn.command;

import dev.incusspawn.BuildInfo;
import dev.incusspawn.Platform;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.proxy.HealthEndpoint;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Doctor's checks share one instance listing and one answer of the proxy, and a listing that fails
 * or a proxy that is slow costs only the findings that need it.
 */
@ExtendWith(IsolatedHome.class)
class DoctorSharedReadsTest {

    private static final long GIB = 1L << 30;

    private static FakeIncusDaemon daemon() {
        return new FakeIncusDaemon().pool("cow", "btrfs").poolSpace("cow", 50 * GIB, 100 * GIB)
                .network("incusbr0", Map.of("ipv4.address", "127.0.0.1/24"));
    }

    private static List<DoctorCommand.Finding> sharedChecksOn(FakeIncusDaemon daemon) {
        var incus = daemon.client();
        var doctor = new DoctorCommand() {
            @Override
            IncusClient incus() {
                return incus;
            }
        };
        var findings = new ArrayList<DoctorCommand.Finding>();
        doctor.runSharedChecks(findings);
        return findings;
    }

    private static DoctorCommand.Finding only(List<DoctorCommand.Finding> findings, String label) {
        var found = findings.stream().filter(f -> f.label().equals(label)).toList();
        assertEquals(1, found.size(), () -> label + " in " + findings);
        return found.getFirst();
    }

    private static byte[] expiredTokenAnswer() {
        var info = BuildInfo.instance();
        return ("{\"status\":\"ok\",\"version\":\"" + info.version() + "\",\"gitSha\":\"" + info.gitSha()
                + "\",\"configDrifted\":false,\"dnsConfigured\":true,\"authError\":\"OAuth token expired\"}")
                .getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void aFailedInstanceListingCostsOnlyTheCheckThatNeedsIt() throws Exception {
        try (var health = HealthEndpoint.serve()) {
            var findings = sharedChecksOn(daemon().failInstanceListing());

            assertTrue(only(findings, "Storage pool cow").detail().contains("50%"), findings.toString());
            assertTrue(only(findings, "Instances on CoW pool 'cow'").detail().contains("could not check"),
                    findings.toString());
            assertTrue(findings.stream().noneMatch(f -> f.label().equals("Storage pool")), findings.toString());
        }
    }

    @Test
    void aFullPoolIsStillReportedWhenTheInstancesCannotBeListed() throws Exception {
        try (var health = HealthEndpoint.serve()) {
            var findings = sharedChecksOn(daemon().poolSpace("cow", 97 * GIB, 100 * GIB).failInstanceListing());

            assertTrue(only(findings, "Storage pool cow nearly full").detail().contains("97%"), findings.toString());
        }
    }

    @Test
    void aSlowProxyIsAskedAgainSoItsLoginProblemIsReported() throws Exception {
        // Longer than the health check waits (500 ms), well within the second request's 2 s
        try (var health = HealthEndpoint.servingAfter(Duration.ofMillis(700), expiredTokenAnswer())) {
            var findings = sharedChecksOn(daemon());

            assertEquals("OAuth token expired", only(findings, "Proxy auth").detail());
            assertEquals("matches CLI", only(findings, "Proxy version").detail());
            // On macOS the health check itself asks twice: at localhost, then at the bridge's gateway
            assertEquals(Platform.isMacOS() ? 3 : 2, health.asked());
        }
    }

    @Test
    void aHealthyRunAsksTheProxyOnceAndThePoolCheckSharesTheListing() throws Exception {
        try (var health = HealthEndpoint.serve()) {
            var daemon = daemon();
            sharedChecksOn(daemon);

            assertEquals(1, health.asked());
            // The shared one, and those of the inotify and subnet checks, whose helpers read their own
            assertEquals(3, daemon.requests().stream()
                    .filter("GET /1.0/instances?recursion=1"::equals).count(), daemon.requests().toString());
        }
    }
}
