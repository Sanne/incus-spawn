package dev.incusspawn.lifecycle;

import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.HostNetworkChecks;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.config.NetworkMode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A branch starts the host's route and firewall checks before its proxy health check, so they run
 * beside it rather than after it, and an airgapped branch does not start them (#3377).
 */
@ExtendWith(TempHome.class)
class BranchHostNetworkChecksTest {

    private static List<String> preflightOrder(NetworkMode mode) {
        var daemon = new FakeIncusDaemon().container("tpl-dev",
                Map.of(Metadata.TYPE, Metadata.TYPE_BASE, Metadata.PROFILE, "tpl-dev"));
        var request = BranchFlow.Request.defaults("tpl-dev", "dev-1", mode);
        var order = new ArrayList<String>();
        var original = BranchFlow.proxyHealthCheck;
        BranchFlow.proxyHealthCheck = (i, bridge) -> {
            order.add("health check");
            return false; // refuses the branch, which ends the preflight here
        };
        try (var checks = Mockito.mockStatic(HostNetworkChecks.class, Mockito.CALLS_REAL_METHODS)) {
            checks.when(HostNetworkChecks::start).thenAnswer(call -> {
                order.add("host checks started");
                return HostNetworkChecks.NONE;
            });
            try {
                BranchFlow.preflight(daemon.client(), request, Map.of());
            } catch (BranchFlow.BranchException e) {
                // the refused health check, or a later refusal of an airgapped branch: only the order matters
            }
        } finally {
            BranchFlow.proxyHealthCheck = original;
        }
        return order;
    }

    @Test
    void theHostChecksStartBeforeTheHealthCheck() {
        assertEquals(List.of("host checks started", "health check"), preflightOrder(NetworkMode.FULL));
    }

    @Test
    void anAirgappedBranchStartsNoHostCheck() {
        assertEquals(List.of(), preflightOrder(NetworkMode.AIRGAP));
    }
}
