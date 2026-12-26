package dev.incusspawn.command;

import dev.incusspawn.util.Output;
import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tool.GhSetup;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The halves of {@link InstancePrep} that {@code isx shell}/{@code isx run} and the TUI's shell
 * share (#907). They are tested here rather than per front end because both call them: whatever
 * one of them reaches, the other does too.
 */
@ExtendWith(IsolatedHome.class)
class InstancePrepTest {

    private static final String NAME = "prep-" + UUID.randomUUID();

    private static final String WITH_TOKEN = """
            github:
              accounts:
                me:
                  token: "ghp_userA"
                  email: "me@example.com"
              default: me
            """;

    /**
     * An instance whose account changed while it was stopped (TUI {@code a}, {@code isx account
     * set}, {@code isx branch --no-start --account}) is reconciled by its next use; the TUI's
     * shell used to skip that, so it pushed as the new account and committed as the old one.
     * Here: an instance from an older template, unverified, which the reconcile asks the guest
     * about once and marks.
     */
    @Test
    void readyForUseReconcilesTheAccountIdentities() throws Exception {
        IsolatedHome.seed(WITH_TOKEN);
        var daemon = new FakeIncusDaemon().instance(NAME, "container", "Running", Map.of()).servesExecs();
        var warnings = new ArrayList<String>();

        InstancePrep.readyForUse(daemon.client(), InstanceName.of(NAME), daemon.instance(NAME),
                MachineType.CONTAINER, Output.diagnosticsTo(warnings::add));

        assertEquals(List.of(), warnings);
        assertEquals("true", daemon.instance(NAME).path("config").path(Metadata.ACCOUNT_IDENTITY_VERIFIED).asText(),
                "the guest was never asked:\n" + String.join("\n", daemon.requests()));
    }

    /**
     * IP spoofing protection is re-armed before the start the CA repair makes (#905): the proxy
     * picks a credential account by source address, so a stopped instance the fallback left
     * without it would otherwise come up able to spend a neighbour's account.
     * {@code IpFilteringRearmTest} pins the step itself; this pins that both shells reach it.
     */
    @Test
    void repairBeforeUseReArmsSpoofingProtectionBeforeStartingAStoppedInstance() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of()).ipFiltering(NAME, "false");

        // FakeIncusDaemon serves no exec, so the readiness wait after the start can only time
        // out; what matters here is what reached Incus before it.
        assertThrows(IncusException.class, () -> InstancePrep.repairBeforeUse(daemon.clientWithShortReadyWait(),
                InstanceName.of(NAME), MachineType.CONTAINER, notices(RecordingOutput.FAIL_ON_WARN)));

        assertEquals("true", filtering(daemon));
        var requests = daemon.requests();
        int write = requests.lastIndexOf("PATCH /1.0/instances/" + NAME);
        int start = requests.indexOf("PUT /1.0/instances/" + NAME + "/state");
        assertTrue(write >= 0 && start > write, "must be on before the start that applies it:\n"
                + String.join("\n", requests));
        assertEquals(List.of(NAME + " start"), daemon.stateActions());
    }

    /**
     * A stopped instance moved to the bridge's current subnet is started from a fresh read, never
     * from the one taken before the move: the start's readiness wait pins SSH and its host key
     * to the address that read names. One that did not move reuses the caller's read.
     */
    @Test
    void aMovedInstanceIsStartedFromAReadAfterTheMove() {
        assertEquals("re-read", startUsedBy(true));
        assertEquals("reused", startUsedBy(false));
    }

    private static String startUsedBy(boolean moves) {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of(Metadata.STATIC_IP, "10.1.0.5"));
        try (var network = org.mockito.Mockito.mockStatic(dev.incusspawn.lifecycle.InstanceNetwork.class,
                     org.mockito.Mockito.CALLS_REAL_METHODS);
             var lifecycle = org.mockito.Mockito.mockStatic(dev.incusspawn.lifecycle.InstanceLifecycle.class,
                     org.mockito.Mockito.CALLS_REAL_METHODS)) {
            network.when(() -> dev.incusspawn.lifecycle.InstanceNetwork.fixStaticIpIfNeeded(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(InstanceName.of(NAME)),
                    org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenReturn(moves);
            lifecycle.when(() -> dev.incusspawn.lifecycle.InstanceLifecycle.startForUseReporting(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(InstanceName.of(NAME)),
                    org.mockito.ArgumentMatchers.any(MachineType.class), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any()))
                    .thenThrow(new IllegalStateException("re-read"));
            lifecycle.when(() -> dev.incusspawn.lifecycle.InstanceLifecycle.startForUseReporting(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(InstanceName.of(NAME)),
                    org.mockito.ArgumentMatchers.any(io.hyperfoil.tools.jjq.value.JqValue.class),
                    org.mockito.ArgumentMatchers.any(MachineType.class), org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.any()))
                    .thenThrow(new IllegalStateException("reused"));
            return assertThrows(IllegalStateException.class, () -> InstancePrep.repairBeforeUse(daemon.client(),
                    InstanceName.of(NAME), MachineType.CONTAINER, notices(RecordingOutput.QUIET))).getMessage();
        }
    }

    /** The TUI owns the terminal while it repairs: a refused re-arm goes to its sink, not stderr. */
    @Test
    void aRefusedReArmIsReportedToTheStartSink() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of()).ipFiltering(NAME, "false")
                .refuseWritesContaining("ipv4_filtering");
        var warnings = new ArrayList<String>();

        assertThrows(IncusException.class, () -> InstancePrep.repairBeforeUse(daemon.clientWithShortReadyWait(),
                InstanceName.of(NAME), MachineType.CONTAINER, notices(RecordingOutput.into(warnings))));

        assertEquals("false", filtering(daemon));
        assertTrue(String.join("\n", warnings).contains("pose as one another and use one another's credential accounts"),
                warnings.toString());
    }

    /**
     * A running, healthy instance, as most shells find it: what both front ends pay before the
     * shell. Each of these reads the same instance (#897), so fewer is an improvement -- lower
     * the budget; more is a latency regression on every shell.
     */
    @Test
    void aHealthyRunningInstanceCostsNoMoreThanBefore() throws Exception {
        // An account configured and the instance's identity current: the reconcile decides from
        // the caller's read that nothing is stale
        var config = IsolatedHome.seed(WITH_TOKEN);
        var daemon = new FakeIncusDaemon().instance(NAME, "container", "Running", Map.of(
                        Metadata.ACCOUNT_IDENTITY_VERIFIED, "true",
                        Metadata.accountIdentityKey("github"), new GhSetup().bakedAccountIdentity(config, "me")))
                .ipFiltering(NAME, "true");
        var incus = daemon.client();

        InstancePrep.repairBeforeUse(incus, InstanceName.of(NAME), MachineType.CONTAINER, notices(RecordingOutput.FAIL_ON_WARN));
        InstancePrep.readyForUse(incus, InstanceName.of(NAME), daemon.instance(NAME),
                MachineType.CONTAINER, RecordingOutput.FAIL_ON_WARN);

        var requests = daemon.requests();
        // One read of the instance, then resolv.conf's bridge lookup and exec; the CA check and
        // reconcile work from that read, so with nothing stale they cost no extra GETs
        assertEquals(List.of("GET /1.0/instances/" + NAME, "GET /1.0/networks/incusbr0",
                        "POST /1.0/instances/" + NAME + "/exec"), requests,
                () -> String.join("\n", requests));
    }

    /**
     * {@code isx shell} and {@code isx run} read the instance once across {@link InstancePrep#prepareWithInstance},
     * GUI health, and {@link dev.incusspawn.incus.IncusClient.ShellPrep#fromInstance} on a running airgap instance.
     */
    @Test
    void prepareWithInstanceReadsRunningInstanceOnce() throws Exception {
        var config = IsolatedHome.seed(WITH_TOKEN);
        var daemon = new FakeIncusDaemon().instance(NAME, "container", "Running", Map.of(
                        Metadata.PARENT, "dev-template",
                        Metadata.PROFILE, "dev-template",
                        Metadata.NETWORK_MODE, "AIRGAP",
                        Metadata.AIRGAP_MASKED, "eth0",
                        Metadata.ACCOUNT_IDENTITY_VERIFIED, "true",
                        Metadata.accountIdentityKey("github"), new GhSetup().bakedAccountIdentity(config, "me")))
                .device(NAME, "eth0", Map.of("type", "none"));
        var incus = daemon.client();

        var prepared = InstancePrep.prepareWithInstance(incus, InstanceName.of(NAME), RecordingOutput.FAIL_ON_WARN);
        assertEquals("dev-template", prepared.templateName());
        dev.incusspawn.lifecycle.GuiPassthrough.checkGuiHealth(prepared.instance(), InstanceName.of(NAME), RecordingOutput.FAIL_ON_WARN);
        var prep = dev.incusspawn.incus.IncusClient.ShellPrep.fromInstance(incus, prepared.instance());
        assertEquals("dev-template", prep.templateName());

        assertEquals(List.of("GET /1.0/instances/" + NAME), daemon.requests(),
                () -> String.join("\n", daemon.requests()));
    }

    /**
     * {@code isx shell} and {@code isx run} take the bridge subnet diagnostic the preparation found
     * with its one bridge read (pinned above), for tmux's status line: the shell asks Incus nothing
     * more, so no second bridge read and no second {@code ip route} probe, which follows one. The
     * probing path would answer null here, outside tmux, so a return to it fails this test in CI.
     */
    @Test
    void theShellTakesThePreparationsSubnetDiagnosticAndAsksNothingMore() {
        var daemon = new FakeIncusDaemon().instance(NAME, "container", "Running", Map.of(
                Metadata.PARENT, "dev-template", Metadata.STATIC_IP, "10.166.11.99"));
        var incus = daemon.client();
        var prepared = new InstancePrep.Prepared("dev-template", incus.instanceMetadata(NAME), "the bridge overlaps a route",
                dev.incusspawn.lifecycle.HostIntegration.Pending.NONE, dev.incusspawn.lifecycle.HostReads.forActions());
        daemon.clearRequests();

        assertEquals("the bridge overlaps a route", prepared.shell(prepared.resolver(incus), NAME).prep().subnetDiagnostic(), "isx shell");
        assertEquals("the bridge overlaps a route", prepared.shellPrep().subnetDiagnostic(), "isx run");

        assertEquals(List.of(), daemon.requests(), () -> String.join("\n", daemon.requests()));
    }

    /**
     * {@code isx shell} into a stopped container: the CA repair starts it, and the step after
     * takes that start's read. The read predated the boot stamp the start wrote, so the step took
     * the boot for one isx did not make, and gave the instance a second secret: a PATCH, an exec
     * and another PATCH. The proxy's health check is stubbed here: this host may not run a proxy.
     */
    @Test
    void aStoppedContainerGetsItsSecretOnceOnTheShellPath() throws Exception {
        var config = IsolatedHome.seed(WITH_TOKEN);
        var stamps = new java.util.HashMap<String, String>(Map.of(
                Metadata.PARENT, "dev-template",
                Metadata.PROFILE, "dev-template",
                Metadata.ACCOUNT_IDENTITY_VERIFIED, "true",
                Metadata.accountIdentityKey("github"), new GhSetup().bakedAccountIdentity(config, "me")));
        dev.incusspawn.proxy.InstanceSecret.stampInto(stamps);
        var daemon = new FakeIncusDaemon().container(NAME, stamps).ipFiltering(NAME, "true")
                .execOutput("resolv.conf", "nameserver 10.166.11.1\n");
        var incus = org.mockito.Mockito.spy(daemon.client());
        org.mockito.Mockito.doReturn("").when(incus).waitForReady(org.mockito.ArgumentMatchers.eq(NAME),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyMap());
        try (var health = org.mockito.Mockito.mockStatic(dev.incusspawn.proxy.ProxyHealthCheck.class,
                org.mockito.Mockito.CALLS_REAL_METHODS)) {
            health.when(() -> dev.incusspawn.proxy.ProxyHealthCheck.checkOrWarn(org.mockito.ArgumentMatchers.any(),
                            org.mockito.ArgumentMatchers.any()))
                    .thenReturn(true);
            InstancePrep.prepareWithInstance(incus, InstanceName.of(NAME), RecordingOutput.QUIET);
        }

        var requests = daemon.requests();
        var patches = requests.stream().filter(r -> r.equals("PATCH /1.0/instances/" + NAME)).count();
        // The secret's hash before the start, and the boot stamp once the guest answered
        assertEquals(2, patches, () -> String.join("\n", requests));
        assertEquals(1, daemon.execs().size(), () -> "resolv.conf's check alone: " + daemon.execs());
        assertEquals(List.of(NAME + " start"), daemon.stateActions());
        var instance = "/1.0/instances/" + NAME;
        // The whole preparation, fewer an improvement: lower it. The read, the one bridge read
        // (the subnet check's on Linux, else resolv.conf's), the secret's hash, the start and its
        // wait, the boot's read and stamp, then resolv.conf's exec; each exec is its POST, a
        // WebSocket per fd and its wait
        var bridge = "GET /1.0/networks/incusbr0";
        var expected = new ArrayList<>(List.of("GET " + instance));
        if (dev.incusspawn.Platform.isLinux()) expected.add(bridge);
        expected.addAll(List.of("PATCH " + instance,
                "PUT " + instance + "/state", "GET /1.0/operations/op-1/wait?timeout=120",
                "GET " + instance, "PATCH " + instance));
        if (!dev.incusspawn.Platform.isLinux()) expected.add(bridge);
        expected.addAll(List.of("POST " + instance + "/exec", EXEC_WAIT + "<bounded>"));
        // The read is bounded: its wait asks for what is left of its limit, rounded down, never the default 120 s
        var waits = requests.stream().filter(r -> r.startsWith(EXEC_WAIT)).toList();
        assertEquals(1, waits.size(), waits::toString);
        assertTrue(Integer.parseInt(waits.getFirst().substring(EXEC_WAIT.length())) < 120, waits::toString);
        assertEquals(expected, requests.stream().filter(r -> !r.startsWith("WS "))
                        .map(r -> r.startsWith(EXEC_WAIT) ? EXEC_WAIT + "<bounded>" : r).toList(),
                () -> String.join("\n", requests));
    }

    private static final String EXEC_WAIT = "GET /1.0/operations/exec-1/wait?timeout=";

    /**
     * {@code isx shell} into a stopped container with its gateway recorded: its start's readiness
     * exec writes resolv.conf, so the shell does not check it again in an exec of its own, which
     * cost a POST, three WebSockets and a wait after every start.
     */
    @Test
    void aStartedContainersResolvConfIsSetByItsReadinessExec() throws Exception {
        var started = shellIntoStoppedContainerRecording("10.166.11.1");
        assertEquals(1, started.guestScripts().size());
        assertTrue(started.guestScripts().get(0).contains("nameserver %s\\n' '10.166.11.1'"),
                started.guestScripts().get(0));
        assertEquals(List.of(), started.daemon().execs(), "the readiness exec set resolv.conf already");
    }

    /**
     * A recorded gateway the bridge has moved off: the readiness exec wrote that old address, which
     * nothing answers, so the shell still checks resolv.conf against the bridge in its own exec.
     */
    @Test
    void aStartedContainerWhoseGatewayTheBridgeMovedOffIsCheckedAgain() throws Exception {
        var started = shellIntoStoppedContainerRecording("10.99.0.1");
        assertTrue(started.guestScripts().get(0).contains("nameserver %s\\n' '10.99.0.1'"),
                started.guestScripts().get(0));
        var execs = started.daemon().execs().toString();
        assertTrue(execs.contains(", /etc/resolv.conf]"), "the shell read resolv.conf: " + execs);
        assertTrue(execs.contains("'nameserver 10.166.11.1"), "rewritten to the bridge's gateway: " + execs);
    }

    private record ShellStart(FakeIncusDaemon daemon, List<String> guestScripts) {}

    /** {@code isx shell} into a stopped container recording {@code gateway}, the bridge's being 10.166.11.1. */
    private static ShellStart shellIntoStoppedContainerRecording(String gateway) throws Exception {
        var config = IsolatedHome.seed(WITH_TOKEN);
        var stamps = new java.util.HashMap<String, String>(Map.of(
                Metadata.PARENT, "dev-template",
                Metadata.PROFILE, "dev-template",
                Metadata.STATIC_GATEWAY, gateway,
                Metadata.ACCOUNT_IDENTITY_VERIFIED, "true",
                Metadata.accountIdentityKey("github"), new GhSetup().bakedAccountIdentity(config, "me")));
        dev.incusspawn.proxy.InstanceSecret.stampInto(stamps);
        var daemon = new FakeIncusDaemon().container(NAME, stamps).ipFiltering(NAME, "true").servesExecs();
        var incus = org.mockito.Mockito.spy(daemon.client());
        var guestScripts = new ArrayList<String>();
        org.mockito.Mockito.doAnswer(invocation -> {
            guestScripts.add(invocation.getArgument(2));
            return "";
        }).when(incus).waitForReady(org.mockito.ArgumentMatchers.eq(NAME),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyMap());
        try (var health = org.mockito.Mockito.mockStatic(dev.incusspawn.proxy.ProxyHealthCheck.class,
                org.mockito.Mockito.CALLS_REAL_METHODS)) {
            health.when(() -> dev.incusspawn.proxy.ProxyHealthCheck.checkOrWarn(org.mockito.ArgumentMatchers.any(),
                            org.mockito.ArgumentMatchers.any()))
                    .thenReturn(true);
            InstancePrep.prepareWithInstance(incus, InstanceName.of(NAME), RecordingOutput.QUIET);
        }
        return new ShellStart(daemon, guestScripts);
    }

    /**
     * {@code isx shell} into a running container with the real proxy health check: the health
     * check, its drift check, the subnet check and resolv.conf each read the bridge, and the drift
     * check asked {@code /health} a second time. One read of each answers them all.
     */
    @Test
    void aShellReadsTheBridgeOnceAndAsksTheProxyOnce() throws Exception {
        var config = IsolatedHome.seed(WITH_TOKEN);
        var daemon = new FakeIncusDaemon().instance(NAME, "container", "Running", Map.of(
                        Metadata.PARENT, "dev-template",
                        Metadata.PROFILE, "dev-template",
                        Metadata.ACCOUNT_IDENTITY_VERIFIED, "true",
                        Metadata.accountIdentityKey("github"), new GhSetup().bakedAccountIdentity(config, "me")))
                .ipFiltering(NAME, "true")
                .network("incusbr0", Map.of("ipv4.address", "127.0.0.1/24"))
                .execOutput("resolv.conf", "nameserver 127.0.0.1\n");
        try (var health = dev.incusspawn.proxy.HealthEndpoint.serve()) {
            InstancePrep.prepareWithInstance(daemon.client(), InstanceName.of(NAME), RecordingOutput.QUIET);
            assertEquals(1, health.asked(), "the drift check judges the health check's own answer");
        }

        var bridgeReads = daemon.requests().stream().filter("GET /1.0/networks/incusbr0"::equals).count();
        assertEquals(1, bridgeReads, () -> String.join("\n", daemon.requests()));
    }

    private static InstancePrep.Notices notices(Output out) {
        return new InstancePrep.Notices(out, (title, detail) -> { });
    }

    private static String filtering(FakeIncusDaemon daemon) {
        return daemon.instance(NAME).path("expanded_devices").path("eth0")
                .path("security.ipv4_filtering").asText();
    }

    /** {@code isx shell} starts the host's route and firewall checks before its proxy health check, so they run beside it (#3377). */
    @Test
    void aShellStartsTheHostChecksBeforeTheHealthCheck() {
        var daemon = new FakeIncusDaemon().instance(NAME, "container", "Running", Map.of(
                Metadata.PARENT, "dev-template", Metadata.PROFILE, "dev-template"));
        var order = new ArrayList<String>();
        try (var checks = org.mockito.Mockito.mockStatic(dev.incusspawn.incus.HostNetworkChecks.class,
                     org.mockito.Mockito.CALLS_REAL_METHODS);
             var health = org.mockito.Mockito.mockStatic(dev.incusspawn.proxy.ProxyHealthCheck.class,
                     org.mockito.Mockito.CALLS_REAL_METHODS)) {
            checks.when(dev.incusspawn.incus.HostNetworkChecks::start).thenAnswer(call -> {
                order.add("host checks started");
                return dev.incusspawn.incus.HostNetworkChecks.NONE;
            });
            health.when(() -> dev.incusspawn.proxy.ProxyHealthCheck.checkOrWarn(org.mockito.ArgumentMatchers.any(),
                            org.mockito.ArgumentMatchers.any()))
                    .thenAnswer(call -> {
                        order.add("health check");
                        return false; // refuses the shell, which ends its preparation here
                    });
            assertThrows(InstancePrep.Refused.class,
                    () -> InstancePrep.prepareWithInstance(daemon.client(), InstanceName.of(NAME), RecordingOutput.QUIET));
        }
        assertEquals(List.of("host checks started", "health check"), order);
    }
}
