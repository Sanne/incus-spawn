package dev.incusspawn.command;

import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.proxy.CertificateAuthority;
import dev.incusspawn.proxy.HealthEndpoint;
import dev.incusspawn.proxy.InstanceSecret;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

/**
 * Starting a stopped instance, for a shell or with {@code isx start}, reads config.yaml and scans the
 * tool directories once (#3637): the start's ready timeouts and proofs, the CA check, the
 * account-identity reconcile and the action's resolver share one read, as a branch's steps do
 * ({@code BranchReadsConfigOnceTest}). {@link ShellReadsConfigOnceTest} has a shell in a running one.
 */
@ExtendWith(IsolatedHome.class)
class StartReadsConfigOnceTest {

    private static final String NAME = "dev";

    @Test
    void aShellInAStoppedInstanceReadsConfigOnceAndScansToolsOnce() throws Exception {
        var incus = client("Stopped");
        int reads = SpawnConfig.reads();
        int scans = ToolDefLoader.scans();
        try (var health = HealthEndpoint.serve()) {
            RecordingOutput.during(() -> {
                var prepared = InstancePrep.prepareShellWithMetadata(incus, NAME);
                assertNotNull(prepared);
                // The menu loads the tools; `isx run` resolves its action through the same resolver
                prepared.shell(prepared.resolver(incus), NAME);
                prepared.integrations().finish(RecordingOutput.QUIET);
            });
        }
        assertEquals(1, SpawnConfig.reads() - reads, "config.yaml is read once per shell");
        assertEquals(1, ToolDefLoader.scans() - scans, "the tool directories are scanned once per shell");
    }

    /** A container branched by this isx, its CA set current, whose guest answers the readiness wait at once. */
    private static IncusClient client(String status) {
        var stamps = new HashMap<>(Map.of(
                Metadata.PARENT, "tpl-dev",
                Metadata.PROFILE, "tpl-dev",
                Metadata.STATIC_GATEWAY, "127.0.0.1",
                Metadata.CA_FINGERPRINT, CertificateAuthority.collectTrustAnchors().stamp()));
        InstanceSecret.stampInto(stamps);
        var daemon = new FakeIncusDaemon().instance(NAME, "container", status, stamps).ipFiltering(NAME, "true")
                .network("incusbr0", Map.of("ipv4.address", "127.0.0.1/24"))
                .execOutput("resolv.conf", "nameserver 127.0.0.1\n");
        var incus = spy(daemon.clientReadingItsTimeouts());
        doReturn("").when(incus).waitForReady(eq(NAME), any(), any(), anyMap());
        return incus;
    }

    @ParameterizedTest
    @CsvSource({"Stopped, 1", "Running, 0"})
    void aStartReadsConfigOnceAndScansToolsOnlyForItsProofs(String status, int expectedScans) throws Exception {
        var incus = client(status);
        var command = new StartCommand();
        command.name = NAME;
        int reads = SpawnConfig.reads();
        int scans = ToolDefLoader.scans();
        try (var health = HealthEndpoint.serve()) {
            RecordingOutput.during(() -> assertEquals(0,
                    assertDoesNotThrow(() -> command.start(incus, new StartStopCommandTest.Locks())).getResultValue()));
        }
        assertEquals(1, SpawnConfig.reads() - reads, "config.yaml is read once per start");
        assertEquals(expectedScans, ToolDefLoader.scans() - scans, "the tool directories are scanned for a start's proofs alone");
    }
}
