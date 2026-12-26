package dev.incusspawn.lifecycle;

import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.proxy.CertificateAuthority;
import dev.incusspawn.proxy.ProxyHealthCheck;
import dev.incusspawn.tool.ToolDefLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

/**
 * A branch reads config.yaml once and scans the tool directories once, from its preflight
 * through its start (#3374): its preflight, the start's proofs, the CA check and the
 * account-identity reconcile all take that one read, which they each made again before, in
 * sequence, while the person waited.
 */
@ExtendWith({TempHome.class, LinuxBranching.class})
class BranchReadsConfigOnceTest {

    private static final String NAME = "dev-1";

    @Test
    void aStartedBranchReadsConfigOnceAndScansToolsOnce() {
        // The source holds the CA set this host would install, so the CA check compares it
        var stamp = CertificateAuthority.collectTrustAnchors().stamp();
        var daemon = new FakeIncusDaemon().container("dev-0", Map.of(Metadata.PROFILE, "tpl-dev",
                Metadata.CA_FINGERPRINT, stamp));
        var incus = spy(daemon.clientReadingItsTimeouts());
        doReturn("").when(incus).pollUntilReadyOutput(eq(NAME), anyInt(), any(), anyMap(), any(String[].class));
        var request = new BranchFlow.Request("dev-0", NAME, false, false, NetworkMode.FULL,
                null, null, null, null, List.of(), true, Map.of());
        var original = BranchFlow.proxyHealthCheck;
        BranchFlow.proxyHealthCheck = (i, bridge) -> ProxyHealthCheck.Reached.UNKNOWN;
        int reads = SpawnConfig.reads();
        int scans = ToolDefLoader.scans();
        try {
            BranchFlow.create(incus, BranchFlow.preflight(incus, request, Map.of()));
        } finally {
            BranchFlow.proxyHealthCheck = original;
        }

        assertEquals(1, SpawnConfig.reads() - reads, "config.yaml is read once per branch");
        assertEquals(1, ToolDefLoader.scans() - scans, "the tool directories are scanned once per branch");
    }
}
