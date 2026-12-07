package dev.incusspawn.command;

import dev.incusspawn.util.Output;
import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusException;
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

        InstancePrep.readyForUse(daemon.client(), NAME, daemon.instance(NAME),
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
                NAME, MachineType.CONTAINER, notices(RecordingOutput.FAIL_ON_WARN)));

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
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(NAME),
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenReturn(moves);
            lifecycle.when(() -> dev.incusspawn.lifecycle.InstanceLifecycle.startForUse(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(NAME),
                    org.mockito.ArgumentMatchers.any(MachineType.class), org.mockito.ArgumentMatchers.any()))
                    .thenThrow(new IllegalStateException("re-read"));
            lifecycle.when(() -> dev.incusspawn.lifecycle.InstanceLifecycle.startForUse(
                    org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.eq(NAME),
                    org.mockito.ArgumentMatchers.any(io.hyperfoil.tools.jjq.value.JqValue.class),
                    org.mockito.ArgumentMatchers.any(MachineType.class), org.mockito.ArgumentMatchers.any()))
                    .thenThrow(new IllegalStateException("reused"));
            return assertThrows(IllegalStateException.class, () -> InstancePrep.repairBeforeUse(daemon.client(),
                    NAME, MachineType.CONTAINER, notices(RecordingOutput.QUIET))).getMessage();
        }
    }

    /** The TUI owns the terminal while it repairs: a refused re-arm goes to its sink, not stderr. */
    @Test
    void aRefusedReArmIsReportedToTheStartSink() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of()).ipFiltering(NAME, "false")
                .refuseWritesContaining("ipv4_filtering");
        var warnings = new ArrayList<String>();

        assertThrows(IncusException.class, () -> InstancePrep.repairBeforeUse(daemon.clientWithShortReadyWait(),
                NAME, MachineType.CONTAINER, notices(RecordingOutput.into(warnings))));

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

        InstancePrep.repairBeforeUse(incus, NAME, MachineType.CONTAINER, notices(RecordingOutput.FAIL_ON_WARN));
        InstancePrep.readyForUse(incus, NAME, daemon.instance(NAME),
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

        var prepared = InstancePrep.prepareWithInstance(incus, NAME, RecordingOutput.FAIL_ON_WARN);
        assertEquals("dev-template", prepared.templateName());
        dev.incusspawn.lifecycle.GuiPassthrough.checkGuiHealth(prepared.instance(), NAME, RecordingOutput.FAIL_ON_WARN);
        var prep = dev.incusspawn.incus.IncusClient.ShellPrep.fromInstance(incus, prepared.instance());
        assertEquals("dev-template", prep.templateName());

        assertEquals(List.of("GET /1.0/instances/" + NAME), daemon.requests(),
                () -> String.join("\n", daemon.requests()));
    }

    private static InstancePrep.Notices notices(Output out) {
        return new InstancePrep.Notices(out, (title, detail) -> { });
    }

    private static String filtering(FakeIncusDaemon daemon) {
        return daemon.instance(NAME).path("expanded_devices").path("eth0")
                .path("security.ipv4_filtering").asText();
    }
}
