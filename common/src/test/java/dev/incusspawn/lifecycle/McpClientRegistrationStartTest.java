package dev.incusspawn.lifecycle;

import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.proxy.InstanceSecret;
import dev.incusspawn.proxy.McpClientRegistration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Every exec that delivers a start's secret tells the guest whether the instance holds the
 * {@code mcp-caller} grant, read from the instance itself (#1182): the guest registers
 * {@code isx mcp} in its Claude Code on "1" and removes it on anything else, so a coordinator
 * keeps its registration and a copy loses it on its first start.
 */
@ExtendWith({TempHome.class, LinuxBranching.class})
class McpClientRegistrationStartTest {

    private static final String NAME = "coord";
    private static final String GRANT = Metadata.newMcpCallerGrant();

    /** What each exec that delivered a secret told the guest about the grant. */
    private static List<String> grantsTold(FakeIncusDaemon daemon) {
        return daemon.execs().stream()
                .filter(e -> String.join(" ", e.command()).contains(InstanceSecret.GUEST_SCRIPT))
                .map(e -> e.environment().get(McpClientRegistration.ENV))
                .toList();
    }

    private static Map<String, String> config(String grant) {
        var config = new HashMap<String, String>();
        if (grant != null) config.put(Metadata.MCP_CALLER, grant);
        return config;
    }

    private static List<String> startStopped(String grant) {
        var daemon = new FakeIncusDaemon().container(NAME, config(grant)).ipFiltering(NAME, "true");
        // FakeIncusDaemon serves no exec, so the wait times out; the probes are what matters
        assertThrows(IncusException.class, () -> InstanceLifecycle.ensureReady(
                daemon.clientWithShortReadyWait(), InstanceName.of(NAME), daemon.instance(NAME), MachineType.CONTAINER, RecordingOutput.QUIET));
        var told = grantsTold(daemon);
        assertFalse(told.isEmpty(), "the readiness probe delivered the secret");
        return told;
    }

    @Test
    void aCoordinatorsStartTellsTheGuestItHoldsTheGrant() {
        assertTrue(startStopped(GRANT).stream().allMatch("1"::equals));
    }

    @Test
    void anyOtherStartTellsTheGuestItDoesNot() {
        assertTrue(startStopped(null).stream().allMatch("0"::equals));
    }

    @Test
    void aStampThatIsNoGrantSwitchesNothingOn() {
        // The proxy and isx mcp refuse it (Metadata.isMcpCallerGrant): so does the registration
        assertTrue(startStopped("2026-10-05T10:00:00").stream().allMatch("0"::equals));
    }

    @Test
    void aWorkshopInstancesStartTellsTheGuestItHoldsAWorkshopSession() {
        var config = new HashMap<String, String>();
        config.put(Metadata.WORKSHOP_SESSION, Metadata.newWorkshopSession());
        var daemon = new FakeIncusDaemon().container(NAME, config).ipFiltering(NAME, "true");
        assertThrows(IncusException.class, () -> InstanceLifecycle.ensureReady(
                daemon.clientWithShortReadyWait(), InstanceName.of(NAME), daemon.instance(NAME), MachineType.CONTAINER, RecordingOutput.QUIET));
        var told = daemon.execs().stream()
                .filter(e -> String.join(" ", e.command()).contains(InstanceSecret.GUEST_SCRIPT))
                .map(e -> e.environment().get(McpClientRegistration.WORKSHOP_ENV) + e.environment().get(McpClientRegistration.ENV))
                .toList();
        assertFalse(told.isEmpty());
        assertTrue(told.stream().allMatch("10"::equals), told.toString());
        assertTrue(daemonToldNoWorkshop(), "a coordinator is told it holds none");
    }

    /** Whether a coordinator's start told the guest {@code 0} for the workshop: its own start, read again. */
    private static boolean daemonToldNoWorkshop() {
        var daemon = new FakeIncusDaemon().container(NAME, config(GRANT)).ipFiltering(NAME, "true");
        assertThrows(IncusException.class, () -> InstanceLifecycle.ensureReady(
                daemon.clientWithShortReadyWait(), InstanceName.of(NAME), daemon.instance(NAME), MachineType.CONTAINER, RecordingOutput.QUIET));
        return daemon.execs().stream()
                .filter(e -> String.join(" ", e.command()).contains(InstanceSecret.GUEST_SCRIPT))
                .allMatch(e -> "0".equals(e.environment().get(McpClientRegistration.WORKSHOP_ENV)));
    }

    @Test
    void aWorkshopBranchIsToldToRegisterTheWorkshopServer() {
        var daemon = new FakeIncusDaemon().container("tpl", Map.of(Metadata.PROFILE, "tpl-dev"));
        var incus = spy(daemon.client());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> env = ArgumentCaptor.forClass(Map.class);
        doReturn("").when(incus).pollUntilReadyOutput(eq("ws"), anyInt(), org.mockito.ArgumentMatchers.any(), env.capture(), any(String[].class));
        doReturn(new IncusClient.ExecResult(0, "", "")).when(incus).shellExec(eq("ws"), any(String[].class));
        var request = new BranchFlow.Request("tpl", "ws", false, false, NetworkMode.FULL,
                null, null, null, null, List.of(), true, Map.of(Metadata.WORKSHOP_SESSION, Metadata.newWorkshopSession()), null);
        var original = BranchFlow.proxyHealthCheck;
        BranchFlow.proxyHealthCheck = (i, bridge) -> dev.incusspawn.proxy.ProxyHealthCheck.Reached.UNKNOWN;
        try {
            BranchFlow.create(incus, BranchFlow.preflight(incus, request, Map.of()));
        } finally {
            BranchFlow.proxyHealthCheck = original;
        }
        assertEquals("1", env.getValue().get(McpClientRegistration.WORKSHOP_ENV));
        assertEquals("0", env.getValue().get(McpClientRegistration.ENV));
    }

    /** The environment the branch's setup exec gets, for a branch of a coordinator. */
    private static Map<String, String> branchSetupEnv(Boolean mcpClient) {
        var daemon = new FakeIncusDaemon().container("tpl", Map.of(Metadata.PROFILE, "tpl-dev"))
                .container(NAME, Map.of(Metadata.PARENT, "tpl", Metadata.MCP_CALLER, GRANT));
        var incus = spy(daemon.client());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> env = ArgumentCaptor.forClass(Map.class);
        doReturn("").when(incus).pollUntilReadyOutput(eq("copy"), anyInt(), org.mockito.ArgumentMatchers.any(), env.capture(), any(String[].class));
        // The networked start's repairs (resolv.conf, the CA) exec in a guest the fake does not run
        doReturn(new IncusClient.ExecResult(0, "", "")).when(incus).shellExec(eq("copy"), any(String[].class));
        // Proxy only, as a coordinator is branched: the host's proxy is checked first, and this
        // host may not run one
        var request = new BranchFlow.Request(NAME, "copy", false, false, NetworkMode.PROXY_ONLY,
                null, null, null, null, List.of(), true, Map.of(), mcpClient);
        var original = BranchFlow.proxyHealthCheck;
        BranchFlow.proxyHealthCheck = (i, bridge) -> dev.incusspawn.proxy.ProxyHealthCheck.Reached.UNKNOWN;
        try {
            BranchFlow.create(incus, BranchFlow.preflight(incus, request, Map.of()));
        } finally {
            BranchFlow.proxyHealthCheck = original;
        }

        return env.getValue();
    }

    @Test
    void aCopyOfACoordinatorIsToldToRemoveTheRegistrationOnItsFirstStart() {
        // isx branch --from coord, or a fork made over MCP: the copy carries the source's
        // registration in its rootfs, and its first start is the branch's own
        assertEquals("0", branchSetupEnv(null).get(McpClientRegistration.ENV));
        assertEquals("0", branchSetupEnv(null).get(McpClientRegistration.WORKSHOP_ENV));
    }

    @Test
    void aBranchMadeWithMcpClientIsToldToRegister() {
        assertEquals("1", branchSetupEnv(true)
                .get(McpClientRegistration.ENV));
    }

    /**
     * Every path tells a coordinator {@code 1} and anything else {@code 0}: the stamp-derived value,
     * never a constant -- a path that said {@code 1} to all would register isx mcp in every copy.
     */
    static Stream<Arguments> stamps() {
        return Stream.of(
                Arguments.of("a coordinator", GRANT, "1"),
                Arguments.of("no stamp, as on a copy", null, "0"),
                Arguments.of("a stamp that is no grant", "2026-10-05T10:00:00", "0"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stamps")
    void aContainerRebootIsxDidNotDoTellsTheStampedValue(String what, String grant, String told) {
        var config = config(grant);
        config.put(Metadata.INSTANCE_SECRET_BOOT, "2026-10-01T09:00:00Z");
        var daemon = new FakeIncusDaemon().instance(NAME, "container", "Running", config)
                .lastUsedAt(NAME, "2026-10-05T07:30:00Z");

        InstanceLifecycle.ensureReady(daemon.client(), InstanceName.of(NAME), daemon.instance(NAME), MachineType.CONTAINER, RecordingOutput.QUIET);

        assertEquals(List.of(told), grantsTold(daemon));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stamps")
    void aVmRebootedInPlaceTellsTheStampedValue(String what, String grant, String told) {
        var daemon = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Running", config(grant));
        var incus = spy(daemon.client());
        // The agent probe finds the guest without a secret, as after a reboot inside QEMU
        doReturn(new IncusClient.ExecResult(0, InstanceSecret.MISSING + "\n", ""))
                .when(incus).shellExecWithin(eq(NAME), any(java.time.Duration.class), anyInt(), eq("sh"), eq("-c"),
                        eq(InstanceSecret.GUEST_CHECK + "\n" + InstanceSecret.generationCheck("")));

        InstanceLifecycle.ensureReady(incus, InstanceName.of(NAME), daemon.instance(NAME), MachineType.VM, RecordingOutput.QUIET);

        assertEquals(List.of(told), grantsTold(daemon));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("stamps")
    void aVmRestartedForItsAgentTellsTheStampedValue(String what, String grant, String told) {
        var daemon = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Running", config(grant));
        assertThrows(IncusException.class,
                () -> VmAgentRecovery.restartForAgent(daemon.clientWithShortReadyWait(), InstanceName.of(NAME), RecordingOutput.QUIET));
        var probes = grantsTold(daemon);
        assertFalse(probes.isEmpty());
        assertTrue(probes.stream().allMatch(told::equals), probes.toString());
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(booleans = {true, false})
    void aRestartFromTheTuiPassesWhatItsListingSays(boolean mcpCaller) {
        // The listing's value is derived from the stamp by ListCommand (ListCommandMcpCallerTest)
        var daemon = new FakeIncusDaemon().instance(NAME, "container", "Running", config(GRANT));
        var incus = spy(daemon.client());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> env = ArgumentCaptor.forClass(Map.class);
        doReturn("").when(incus).waitForReady(eq(NAME), eq(MachineType.CONTAINER), any(), env.capture());

        InstanceLifecycle.restartForUse(incus, InstanceName.of(NAME), MachineType.CONTAINER, mcpCaller, RecordingOutput.QUIET);

        assertEquals(mcpCaller ? "1" : "0", env.getValue().get(McpClientRegistration.ENV));
    }
}
