package dev.incusspawn.lifecycle;

import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.Metadata;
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
 * A container template's {@code raw.lxc} holds the hook that mounts its root {@code noatime}
 * (#3026): a branch gets it from the copy alone, so no branch writes it, and a branch of a template
 * built before the hook stays as its template was until that is rebuilt.
 */
@ExtendWith({TempHome.class, LinuxBranching.class})
class BranchKeepsRawLxcTest {

    @Test
    void aBranchCarriesItsTemplatesRawLxcUnchanged() {
        // Whatever the build wrote: the branch copies it, never composes it
        var rawLxc = "lxc.cap.drop =\nlxc.hook.mount = /bin/sh -c \"the template's hook\"";
        var daemon = new FakeIncusDaemon().container("tpl-dev",
                Map.of(Metadata.PROFILE, "tpl-dev", "raw.lxc", rawLxc));
        var incus = spy(daemon.client());
        doReturn("").when(incus).pollUntilReadyOutput(eq("dev-1"), anyInt(), org.mockito.ArgumentMatchers.any(), anyMap(), any(String[].class));
        var request = new BranchFlow.Request("tpl-dev", "dev-1", false, false, NetworkMode.FULL,
                null, null, null, null, List.of(), true, Map.of());
        var original = BranchFlow.proxyHealthCheck;
        BranchFlow.proxyHealthCheck = (i, bridge) -> dev.incusspawn.proxy.ProxyHealthCheck.Reached.UNKNOWN;
        try {
            BranchFlow.create(incus, BranchFlow.preflight(incus, request, Map.of()));
        } finally {
            BranchFlow.proxyHealthCheck = original;
        }

        assertEquals(rawLxc, daemon.instance("dev-1").path("config").path("raw.lxc").asText());
    }
}
