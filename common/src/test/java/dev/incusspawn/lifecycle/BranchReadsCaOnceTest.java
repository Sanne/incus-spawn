package dev.incusspawn.lifecycle;

import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.proxy.CertificateAuthority;
import dev.incusspawn.proxy.ProxyHealthCheck;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.file.Files;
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
 * A branch whose source holds the current trust set loads the CA once and, with
 * {@code host-ca.propagate}, scans the host's anchors once, from its preflight through its start
 * (#3382): the CA check after the start compares the stamp with what preflight read, where it
 * loaded the CA and scanned the host again before, while the person waited.
 */
@ExtendWith({TempHome.class, LinuxBranching.class})
class BranchReadsCaOnceTest {

    private static final String NAME = "dev-1";

    @Test
    void aBranchWithACurrentStampLoadsTheCaOnce() {
        int[] counted = branch();

        assertEquals(1, counted[0], "the CA is loaded once per branch");
        assertEquals(0, counted[1], "the host's anchors are not scanned without host-ca.propagate");
    }

    @Test
    void aBranchWithACurrentStampScansTheHostAnchorsOnce() throws Exception {
        Files.createDirectories(SpawnConfig.configDir());
        Files.writeString(SpawnConfig.configDir().resolve("config.yaml"), "host-ca:\n  propagate: true\n");

        int[] counted = branch();

        assertEquals(1, counted[0], "the CA is loaded once per branch");
        assertEquals(1, counted[1], "the host's anchors are scanned once per branch");
    }

    /** What the snapshot gives up nothing for: a stamp that does not match it is still repaired on this start. */
    @Test
    void aBranchWithAStaleStampIsRepairedOnItsStart() throws Exception {
        Files.createDirectories(SpawnConfig.configDir());
        Files.writeString(SpawnConfig.configDir().resolve("config.yaml"), "host-ca:\n  propagate: true\n");
        var trust = CertificateAuthority.collectTrustAnchors();

        var daemon = branch(trust.caFingerprint() + "+pending");

        assertEquals(trust.stamp(), daemon.client().configGet(NAME, Metadata.CA_FINGERPRINT));
    }

    /** Branches a source stamped with this host's set; answers the CA loads and host scans it made. */
    private static int[] branch() {
        var stamp = CertificateAuthority.collectTrustAnchors().stamp();
        int loads = CertificateAuthority.loads();
        int scans = CertificateAuthority.hostScans();
        branch(stamp);
        return new int[] {CertificateAuthority.loads() - loads, CertificateAuthority.hostScans() - scans};
    }

    /** Branches a source stamped {@code stamp}, the guest running every command it is given. */
    private static FakeIncusDaemon branch(String stamp) {
        var daemon = new FakeIncusDaemon().container("dev-0", Map.of(Metadata.PROFILE, "tpl-dev",
                Metadata.CA_FINGERPRINT, stamp)).servesExecs();
        var incus = spy(daemon.client());
        doReturn("").when(incus).pollUntilReadyOutput(eq(NAME), anyInt(), any(), anyMap(), any(String[].class));
        var request = new BranchFlow.Request("dev-0", NAME, false, false, NetworkMode.FULL,
                null, null, null, null, List.of(), true, Map.of());
        var original = BranchFlow.proxyHealthCheck;
        BranchFlow.proxyHealthCheck = (i, bridge) -> ProxyHealthCheck.Reached.UNKNOWN;
        try {
            BranchFlow.create(incus, BranchFlow.preflight(incus, request, Map.of()));
        } finally {
            BranchFlow.proxyHealthCheck = original;
        }
        return daemon;
    }
}
