package dev.incusspawn.lifecycle;

import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.proxy.InstanceSecret;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

/**
 * An instance rebooted without isx -- {@code incus restart}, {@code reboot} in the guest, a host
 * reboot with autostart -- comes back with an empty {@code /run}, so without its secret (#1024).
 * The next {@code isx shell} or {@code isx run} gives it a new one, at no cost while the boot
 * still holds the one it was given.
 */
@ExtendWith(TempHome.class)
class InstanceSecretRebootTest {

    private static final String NAME = "box";
    private static final String STARTED = "2026-10-01T09:00:00.123456789Z";
    private static final String REBOOTED = "2026-10-05T07:30:00.987654321Z";

    private static String config(FakeIncusDaemon daemon, String key) {
        return instance(daemon).path("config").pathText(key, "");
    }

    private static io.hyperfoil.tools.jjq.value.JqValue instance(FakeIncusDaemon daemon) {
        return daemon.instance(NAME);
    }

    /** The secrets handed to the guest, in order. */
    private static List<String> delivered(FakeIncusDaemon daemon) {
        return daemon.execs().stream()
                .filter(e -> String.join(" ", e.command()).contains(InstanceSecret.GUEST_SCRIPT))
                .map(e -> e.environment().get(InstanceSecret.DELIVERY_ENV))
                .filter(Objects::nonNull).toList();
    }

    /**
     * A client whose guest takes the secret it is handed, into {@code delivered}, and checks it was
     * recorded first; FakeIncusDaemon serves no exec.
     */
    private static IncusClient guestTaking(FakeIncusDaemon daemon, List<String> delivered) {
        var incus = spy(daemon.client());
        doAnswer(call -> {
            Map<String, String> env = call.getArgument(1);
            var secret = env.get(InstanceSecret.DELIVERY_ENV);
            assertEquals(config(daemon, Metadata.INSTANCE_SECRET_SHA256), InstanceSecret.sha256(secret),
                    "recorded before the guest is handed it");
            delivered.add(secret);
            return new IncusClient.ExecResult(0, "", "");
        }).when(incus).shellExecWithin(eq(NAME), anyMap(), any(java.time.Duration.class), anyInt(), any(String[].class));
        return incus;
    }

    private static FakeIncusDaemon runningContainer(String bootedAt, String stampedBoot) {
        return runningContainerStamped(bootedAt, stampedBoot == null ? null : InstanceLifecycle.secretBootStamp(stampedBoot));
    }

    /** A running container whose boot stamp is {@code stamp} exactly, as whichever isx wrote it. */
    private static FakeIncusDaemon runningContainerStamped(String bootedAt, String stamp) {
        var config = new HashMap<String, String>();
        config.put(Metadata.INSTANCE_SECRET_SHA256, InstanceSecret.sha256(InstanceSecret.generate()));
        if (stamp != null) config.put(Metadata.INSTANCE_SECRET_BOOT, stamp);
        return new FakeIncusDaemon().instance(NAME, "container", "Running", config).lastUsedAt(NAME, bootedAt);
    }

    @Test
    void aContainerRebootedOutsideIsxGetsANewSecret() {
        var daemon = runningContainer(REBOOTED, STARTED);
        var previous = config(daemon, Metadata.INSTANCE_SECRET_SHA256);

        var secrets = new ArrayList<String>();
        InstanceLifecycle.ensureReady(guestTaking(daemon, secrets), InstanceName.of(NAME), instance(daemon), MachineType.CONTAINER, RecordingOutput.QUIET);

        var recorded = config(daemon, Metadata.INSTANCE_SECRET_SHA256);
        assertNotEquals(previous, recorded, "the reboot emptied /run: the box needs a new secret");
        assertEquals(InstanceLifecycle.secretBootStamp(REBOOTED, config(daemon, Metadata.INSTANCE_PROOF_ID)), config(daemon, Metadata.INSTANCE_SECRET_BOOT), "recorded with the boot it went to");
        assertEquals(1, secrets.size(), daemon.requests()::toString);
        assertEquals(recorded, InstanceSecret.sha256(secrets.getFirst()));
    }

    @Test
    void aDeliveryThatFailsIsTriedAgainAtTheNextShell() {
        // FakeIncusDaemon serves no exec, so every delivery fails
        var daemon = runningContainer(REBOOTED, STARTED);
        var incus = daemon.client();
        var said = new ArrayList<String>();

        InstanceLifecycle.ensureReady(incus, InstanceName.of(NAME), instance(daemon), MachineType.CONTAINER, RecordingOutput.into(said));
        assertEquals("", config(daemon, Metadata.INSTANCE_SECRET_BOOT),
                "a boot whose guest never got the secret is not recorded as holding it");
        assertEquals(1, said.size(), said::toString);
        InstanceLifecycle.ensureReady(incus, InstanceName.of(NAME), instance(daemon), MachineType.CONTAINER, RecordingOutput.QUIET);

        assertEquals(2, delivered(daemon).size());
    }

    @Test
    void aContainerOnTheBootItsSecretWasMadeForCostsNothing() {
        var daemon = runningContainer(STARTED, STARTED);
        var previous = config(daemon, Metadata.INSTANCE_SECRET_SHA256);

        InstanceLifecycle.ensureReady(daemon.client(), InstanceName.of(NAME), instance(daemon), MachineType.CONTAINER, RecordingOutput.QUIET);

        assertEquals(List.of(), daemon.requests(), "the shell path reads the boot from the instance it holds");
        assertEquals(previous, config(daemon, Metadata.INSTANCE_SECRET_SHA256));
    }

    @Test
    void aContainerFromBeforeTheBootWasRecordedGetsOneSecretForIt() {
        var daemon = runningContainer(STARTED, null);
        var secrets = new ArrayList<String>();
        var incus = guestTaking(daemon, secrets);

        InstanceLifecycle.ensureReady(incus, InstanceName.of(NAME), instance(daemon), MachineType.CONTAINER, RecordingOutput.QUIET);
        InstanceLifecycle.ensureReady(incus, InstanceName.of(NAME), instance(daemon), MachineType.CONTAINER, RecordingOutput.QUIET);

        assertEquals(1, secrets.size(), "once per boot, not once per shell");
        assertEquals(InstanceLifecycle.secretBootStamp(STARTED, config(daemon, Metadata.INSTANCE_PROOF_ID)), config(daemon, Metadata.INSTANCE_SECRET_BOOT));
    }

    @Test
    void aContainerFromBeforeGitProofSetupIsUpgradedOnce() {
        var daemon = runningContainerStamped(STARTED, STARTED + " proofs-v3:");
        var secrets = new ArrayList<String>();
        var incus = guestTaking(daemon, secrets);

        InstanceLifecycle.ensureReady(incus, InstanceName.of(NAME), instance(daemon), MachineType.CONTAINER, RecordingOutput.QUIET);
        InstanceLifecycle.ensureReady(incus, InstanceName.of(NAME), instance(daemon), MachineType.CONTAINER, RecordingOutput.QUIET);

        assertEquals(1, secrets.size(), "install the Git helper on the next shell, then reuse the delivery");
        assertEquals(InstanceLifecycle.secretBootStamp(STARTED, config(daemon, Metadata.INSTANCE_PROOF_ID)),
                config(daemon, Metadata.INSTANCE_SECRET_BOOT));
    }

    @Test
    void aStoppedStartRecordsTheBootItsSecretWentTo() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of()).ipFiltering(NAME, "true");
        var incus = spy(daemon.client());
        // FakeIncusDaemon serves no exec: stand in for a guest that answers
        doReturn("").when(incus).waitForReady(eq(NAME), eq(MachineType.CONTAINER), any(), anyMap());

        InstanceLifecycle.startForUse(incus, InstanceName.of(NAME), MachineType.CONTAINER, RecordingOutput.QUIET);

        var bootedAt = instance(daemon).pathText("last_used_at", "");
        assertFalse(bootedAt.isEmpty());
        assertEquals(InstanceLifecycle.secretBootStamp(bootedAt, config(daemon, Metadata.INSTANCE_PROOF_ID)), config(daemon, Metadata.INSTANCE_SECRET_BOOT));

        // So the shell that follows finds nothing to do
        daemon.clearRequests();
        InstanceLifecycle.ensureReady(incus, InstanceName.of(NAME), instance(daemon), MachineType.CONTAINER, RecordingOutput.QUIET);
        assertEquals(List.of(), daemon.requests());
    }

    @Test
    void aBranchRecordsItsFirstBoot() {
        var daemon = new FakeIncusDaemon().container("dev-1", Map.of(Metadata.PROFILE, "tpl-dev"));
        var incus = spy(daemon.client());
        doReturn("").when(incus).pollUntilReadyOutput(eq(NAME), anyInt(), org.mockito.ArgumentMatchers.any(), anyMap(), any(String[].class));
        var request = new BranchFlow.Request("dev-1", NAME, false, false, NetworkMode.AIRGAP,
                null, null, null, null, List.of(), true, Map.of());

        BranchFlow.create(incus, BranchFlow.preflight(incus, request, Map.of()));

        var bootedAt = instance(daemon).pathText("last_used_at", "");
        assertFalse(bootedAt.isEmpty());
        assertEquals(InstanceLifecycle.secretBootStamp(bootedAt, config(daemon, Metadata.INSTANCE_PROOF_ID)), config(daemon, Metadata.INSTANCE_SECRET_BOOT));
    }

    @Test
    void aFailedReadIsNotHandedOnAsTheInstance() {
        // The CA check takes what the start read: an error must not look like an instance
        // without a CA fingerprint, which it would skip
        var daemon = runningContainer(STARTED, STARTED).failInstanceReads(500);
        try (var lock = HeldSecretLock.take(daemon.client(), NAME)) {
            assertNull(InstanceLifecycle.recordSecretBoot(lock, daemon.client(), NAME, MachineType.CONTAINER, ""));
        }
    }

    @Test
    void aRestartFromTheTuiRecordsItsBootToo() {
        var daemon = runningContainer(STARTED, STARTED);
        var incus = spy(daemon.client());
        doReturn("").when(incus).waitForReady(eq(NAME), eq(MachineType.CONTAINER), any(), anyMap());

        InstanceLifecycle.restartForUse(incus, InstanceName.of(NAME), MachineType.CONTAINER, false, RecordingOutput.QUIET);

        var bootedAt = instance(daemon).pathText("last_used_at", "");
        assertNotEquals(STARTED, bootedAt);
        assertEquals(InstanceLifecycle.secretBootStamp(bootedAt, config(daemon, Metadata.INSTANCE_PROOF_ID)), config(daemon, Metadata.INSTANCE_SECRET_BOOT));
    }

    /**
     * A guest reboot in a VM is often handled inside QEMU: no new process, no new start, nothing
     * the host sees changes. Only the guest can tell, and the agent probe already asks it.
     */
    @Test
    void aVmRebootedInPlaceGetsANewSecret() {
        var daemon = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Running",
                Map.of(Metadata.INSTANCE_SECRET_SHA256, InstanceSecret.sha256(InstanceSecret.generate())));
        var previous = config(daemon, Metadata.INSTANCE_SECRET_SHA256);
        var incus = vmWhoseGuestAnswers(daemon, InstanceSecret.MISSING + "\n");

        InstanceLifecycle.ensureReady(incus, InstanceName.of(NAME), instance(daemon), MachineType.VM, RecordingOutput.QUIET);

        var recorded = config(daemon, Metadata.INSTANCE_SECRET_SHA256);
        assertNotEquals(previous, recorded);
        var secrets = delivered(daemon);
        assertEquals(1, secrets.size(), daemon.requests()::toString);
        assertEquals(recorded, InstanceSecret.sha256(secrets.getFirst()));
        assertTrue(daemon.stateActions().isEmpty(), "an agent that answers is never restarted for");
    }

    @Test
    void aVmHoldingItsSecretCostsNoRequestBeyondTheAgentProbe() {
        var daemon = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Running",
                Map.of(Metadata.INSTANCE_SECRET_SHA256, InstanceSecret.sha256(InstanceSecret.generate())));
        var previous = config(daemon, Metadata.INSTANCE_SECRET_SHA256);
        var incus = vmWhoseGuestAnswers(daemon, "");

        InstanceLifecycle.ensureReady(incus, InstanceName.of(NAME), instance(daemon), MachineType.VM, RecordingOutput.QUIET);

        assertEquals(List.of(), daemon.requests());
        assertEquals(previous, config(daemon, Metadata.INSTANCE_SECRET_SHA256));
    }

    /**
     * GUEST_SCRIPT never fails, so a write it skips (no room in /run, say) would go unnoticed,
     * and a VM would get a new secret on every shell. The delivery asks the guest afterwards.
     */
    @Test
    void aDeliveryTheGuestDidNotKeepIsReported() {
        var daemon = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Running",
                Map.of(Metadata.INSTANCE_SECRET_SHA256, InstanceSecret.sha256(InstanceSecret.generate())));
        var incus = vmWhoseGuestAnswers(daemon, InstanceSecret.MISSING + "\n");
        doReturn(new IncusClient.ExecResult(0, InstanceSecret.MISSING + "\n", ""))
                .when(incus).shellExecWithin(eq(NAME), anyMap(), any(java.time.Duration.class), anyInt(), any(String[].class));
        var said = new ArrayList<String>();

        InstanceLifecycle.ensureReady(incus, InstanceName.of(NAME), instance(daemon), MachineType.VM, RecordingOutput.into(said));

        assertEquals(1, said.size(), said::toString);
        assertTrue(said.getFirst().contains("Could not connect " + NAME + " to the host's accounts for this start"), said.getFirst());
    }

    /** A running VM whose agent answers the probe with {@code stdout}, which FakeIncusDaemon cannot serve. */
    private static IncusClient vmWhoseGuestAnswers(FakeIncusDaemon daemon, String stdout) {
        var incus = spy(daemon.client());
        doReturn(new IncusClient.ExecResult(0, stdout, "")).when(incus).shellExecWithin(eq(NAME), any(java.time.Duration.class), anyInt(), any(String[].class));
        return incus;
    }

    /**
     * A container an isx from before proof tokens started holds its secret but none of them
     * (#1106): its boot stamp is the bare boot, so the next shell gives it a secret with its
     * proofs -- once, and from the instance it already read.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"", " proofs"})
    void anOlderDeliveryGetsProofsAndVerifiersAtTheNextShell(String oldVersion) {
        var daemon = runningContainerStamped(STARTED, STARTED + oldVersion);

        var envs = new ArrayList<Map<String, String>>();
        var incus = spy(daemon.client());
        doAnswer(call -> {
            envs.add(call.getArgument(1));
            return new IncusClient.ExecResult(0, "", "");
        }).when(incus).shellExecWithin(eq(NAME), anyMap(), any(java.time.Duration.class), anyInt(), any(String[].class));
        InstanceLifecycle.ensureReady(incus, InstanceName.of(NAME), instance(daemon), MachineType.CONTAINER, RecordingOutput.QUIET);

        assertEquals(1, envs.size(), daemon.requests()::toString);
        var secret = envs.getFirst().get(dev.incusspawn.proxy.CredentialProof.DELIVERY_ENV);
        assertTrue(envs.getFirst().get(InstanceSecret.PROOFS_DELIVERY_ENV)
                .contains(dev.incusspawn.proxy.ProofToken.derive(secret, "github")), envs.getFirst().toString());
        assertEquals(InstanceLifecycle.secretBootStamp(STARTED, config(daemon, Metadata.INSTANCE_PROOF_ID)), config(daemon, Metadata.INSTANCE_SECRET_BOOT));
        assertEquals(dev.incusspawn.proxy.ProofVerifier.stamp(secret, dev.incusspawn.proxy.ProofToken.declared()),
                config(daemon, Metadata.INSTANCE_PROOF_SHA256));

        envs.clear();
        InstanceLifecycle.ensureReady(incus, InstanceName.of(NAME), instance(daemon), MachineType.CONTAINER, RecordingOutput.QUIET);
        assertEquals(List.of(), envs, "delivered once: the next shell costs nothing again");
    }

    /**
     * A host reboot whose autostart brought the box up can leave its zmx mount over a directory
     * the host lost, and every shell then hangs in zmx (#2915). The first use of that boot takes
     * the device off and puts it back, on the directory made again.
     */
    @Test
    void aContainerRebootedOutsideIsxHasItsZmxSessionsMountedAgain() {
        org.junit.jupiter.api.Assumptions.assumeFalse(dev.incusspawn.Platform.isMacOS(), "zmx sessions are shared on Linux only");
        // A name no real instance has: the link goes in the host's own zmx dir, and is cleaned up below
        var name = "reboot-" + java.util.UUID.randomUUID().toString().substring(0, 8);
        var instanceDir = dev.incusspawn.Environment.vmStateDir().resolve("zmx").resolve(name).toAbsolutePath();
        var config = new HashMap<String, String>();
        config.put(Metadata.INSTANCE_SECRET_SHA256, InstanceSecret.sha256(InstanceSecret.generate()));
        config.put(Metadata.INSTANCE_SECRET_BOOT, InstanceLifecycle.secretBootStamp(STARTED));
        var daemon = new FakeIncusDaemon().instance(name, "container", "Running", config).lastUsedAt(name, REBOOTED)
                .device(name, "zmx-sockets", Map.of("type", "disk", "source", instanceDir.toString(),
                        "path", "/home/agentuser/.zmx", "required", "false", "shift", "true"));
        var incus = spy(daemon.client());
        doReturn(new IncusClient.ExecResult(0, "", "")).when(incus).shellExecWithin(eq(name), anyMap(), any(java.time.Duration.class), anyInt(), any(String[].class));
        var seen = new ArrayList<String>();
        doAnswer(call -> {
            call.callRealMethod();
            seen.add(daemon.instanceDevices(name).containsKey("zmx-sockets") ? "on" : "off");
            return null;
        }).when(incus).updateFresh(eq(name), any());
        try {
            InstanceLifecycle.ensureReady(incus, InstanceName.of(name), daemon.instance(name), MachineType.CONTAINER, RecordingOutput.QUIET);

            assertEquals(List.of("off", "on"), seen, "Incus remounts only a device that changed");
            assertTrue(java.nio.file.Files.isDirectory(instanceDir), "the directory the host lost is made again");
        } finally {
            ZmxSocketForward.cleanup(InstanceName.of(name), RecordingOutput.QUIET);
        }
    }

    @Test
    void aContainerOnTheBootItsSecretWasMadeForKeepsItsZmxMountForFree() {
        var daemon = runningContainer(STARTED, STARTED).device(NAME, "zmx-sockets", Map.of("type", "disk",
                "source", "/nowhere/zmx/" + NAME, "path", "/home/agentuser/.zmx", "required", "false"));

        InstanceLifecycle.ensureReady(daemon.client(), InstanceName.of(NAME), instance(daemon), MachineType.CONTAINER, RecordingOutput.QUIET);

        assertEquals(List.of(), daemon.requests());
        assertEquals("/nowhere/zmx/" + NAME, daemon.instanceDevices(NAME).get("zmx-sockets").get("source"));
    }

    /**
     * A failed delivery or {@code isx account reset-proofs} empties the stamp on the boot the box is
     * on: its zmx sessions may be in use, so the device stays as it is while the secret is given.
     */
    @Test
    void aContainerWhoseStampWasClearedOnTheSameBootKeepsItsZmxDevice() {
        var daemon = runningContainerStamped(STARTED, "").device(NAME, "zmx-sockets", Map.of("type", "disk",
                "source", "/nowhere/zmx/" + NAME, "path", "/home/agentuser/.zmx", "required", "false"));

        var secrets = new ArrayList<String>();
        InstanceLifecycle.ensureReady(guestTaking(daemon, secrets), InstanceName.of(NAME), instance(daemon), MachineType.CONTAINER, RecordingOutput.QUIET);

        assertEquals(1, secrets.size(), "the secret is still given");
        assertEquals("/nowhere/zmx/" + NAME, daemon.instanceDevices(NAME).get("zmx-sockets").get("source"));
        assertEquals("", config(daemon, Metadata.ZMX_WITHHELD), "never taken off");
    }
}
