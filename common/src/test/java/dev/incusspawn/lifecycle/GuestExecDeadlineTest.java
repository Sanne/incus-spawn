package dev.incusspawn.lifecycle;

import dev.incusspawn.util.TerminalText;

import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.proxy.InstanceSecret;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A running guest whose root blocks what isx runs, say by replacing {@code /bin/sh}, cannot hold
 * the shell path, or {@code isx mcp} on every session's behalf: the exec that gives a boot its
 * secret, the VM's agent probe, {@code isx account reset-proofs}' delivery and a VM's
 * {@code networkctl reload} after its pending network file are killed at their limits, and each
 * caller goes on as its failures already do. Each command here never ends until it is killed; the client cuts every
 * limit to {@link #CAP}, so the test does not wait out the real one.
 */
@ExtendWith(TempHome.class)
class GuestExecDeadlineTest {

    private static final String NAME = "box";
    private static final Duration CAP = Duration.ofMillis(300);
    /** Far above the cap and the kill's grace, far below forever: a caller still waiting has no limit. */
    private static final Duration HELD = Duration.ofSeconds(30);
    private static final String STARTED = "2026-10-01T09:00:00.123456789Z";
    private static final String REBOOTED = "2026-10-05T07:30:00.987654321Z";
    /** A line only the delivery's script holds. */
    private static final String DELIVERY = "isx_secret=$";

    private static String config(FakeIncusDaemon daemon, String key) {
        return daemon.instance(NAME).path("config").pathText(key, "");
    }

    @Test
    void aDeliveryThatNeverEndsIsKilledAndTriedAgainAtTheNextShell() {
        // A container rebooted outside isx: the shell gives its boot a new secret
        var config = new HashMap<String, String>();
        config.put(Metadata.INSTANCE_SECRET_SHA256, InstanceSecret.sha256(InstanceSecret.generate()));
        config.put(Metadata.INSTANCE_SECRET_BOOT, InstanceLifecycle.secretBootStamp(STARTED));
        var daemon = new FakeIncusDaemon().instance(NAME, "container", "Running", config)
                .lastUsedAt(NAME, REBOOTED).execHangs(DELIVERY);
        var previous = config(daemon, Metadata.INSTANCE_SECRET_SHA256);
        var said = new ArrayList<String>();

        assertTimeoutPreemptively(HELD, () -> InstanceLifecycle.ensureReady(daemon.clientWithBoundedExecsCappedAt(CAP),
                InstanceName.of(NAME), daemon.instance(NAME), MachineType.CONTAINER, RecordingOutput.into(said)));

        assertEquals(1, daemon.killedExecs(), "the guest's command is killed, never left running");
        assertEquals(1, said.size(), said::toString);
        assertTrue(said.getFirst().contains("Could not connect " + NAME + " to the host's accounts for this start")
                && said.getFirst().contains("did not finish within " + InstanceLifecycle.DELIVERY_LIMIT.toSeconds() + " s"),
                said.getFirst());
        assertFalse(previous.equals(config(daemon, Metadata.INSTANCE_SECRET_SHA256)),
                "the hash moved first, so the secret the guest held before is refused");
        assertEquals("", config(daemon, Metadata.INSTANCE_SECRET_BOOT), "unrecorded, so the next shell tries again");
    }

    @Test
    void aVmProbeThatNeverEndsIsWarnedOfAndRestartsNothing() {
        var daemon = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Running",
                Map.of(Metadata.INSTANCE_SECRET_SHA256, InstanceSecret.sha256(InstanceSecret.generate())))
                .execHangs(InstanceSecret.GUEST_CHECK);
        var previous = config(daemon, Metadata.INSTANCE_SECRET_SHA256);
        var said = new ArrayList<String>();

        assertTimeoutPreemptively(HELD, () -> InstanceLifecycle.ensureReady(daemon.clientWithBoundedExecsCappedAt(CAP),
                InstanceName.of(NAME), daemon.instance(NAME), MachineType.VM, RecordingOutput.into(said)));

        assertEquals(1, daemon.killedExecs());
        assertEquals(1, said.size(), said::toString);
        assertTrue(said.getFirst().startsWith(InstanceLifecycle.probeInconclusive(InstanceName.of(NAME), TerminalText.format("did not finish within %s s", TerminalText.number(InstanceLifecycle.PROBE_LIMIT.toSeconds()))).text()), said.getFirst());
        assertEquals(List.of(), daemon.stateActions(), "its agent ran the probe: a restart would end the guest's work for nothing");
        assertEquals(1, daemon.execs().size(), "and no delivery follows into a guest that did not answer");
        assertEquals(previous, config(daemon, Metadata.INSTANCE_SECRET_SHA256));
    }

    @Test
    void aVmProbeGivenUpOnAfterItsKillIsWarnedOfAndRestartsNothing() {
        // A child the guest's root left holding the output keeps the operation open past the kill
        var daemon = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Running",
                Map.of(Metadata.INSTANCE_SECRET_SHA256, InstanceSecret.sha256(InstanceSecret.generate())))
                .execOutlivesKill(InstanceSecret.GUEST_CHECK);
        var said = new ArrayList<String>();

        assertTimeoutPreemptively(HELD, () -> InstanceLifecycle.ensureReady(daemon.clientWithBoundedExecsCappedAt(CAP),
                InstanceName.of(NAME), daemon.instance(NAME), MachineType.VM, RecordingOutput.into(said)));

        assertEquals(1, daemon.killedExecs());
        assertEquals(1, said.size(), said::toString);
        assertTrue(said.getFirst().startsWith(InstanceLifecycle.probeInconclusive(InstanceName.of(NAME), TerminalText.format("did not finish within %s s", TerminalText.number(InstanceLifecycle.PROBE_LIMIT.toSeconds()))).text()), said.getFirst());
        assertEquals(List.of(), daemon.stateActions(), "its agent ran the probe: a restart would end the guest's work for nothing");
        assertEquals(1, daemon.execs().size(), "and no delivery follows");
    }

    @Test
    void aVmProbeThatPrintsWithoutEndIsWarnedOfAndRestartsNothing() {
        // Root in the guest controls what the probe prints: that is no reason to restart the VM
        var daemon = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Running",
                Map.of(Metadata.INSTANCE_SECRET_SHA256, InstanceSecret.sha256(InstanceSecret.generate())))
                .execOutput(InstanceSecret.GUEST_CHECK, "y\n".repeat(InstanceLifecycle.GUEST_OUTPUT_BYTES));
        var said = new ArrayList<String>();

        assertTimeoutPreemptively(HELD, () -> InstanceLifecycle.ensureReady(daemon.client(),
                InstanceName.of(NAME), daemon.instance(NAME), MachineType.VM, RecordingOutput.into(said)));

        assertEquals(1, said.size(), said::toString);
        assertTrue(said.getFirst().startsWith(InstanceLifecycle.probeInconclusive(InstanceName.of(NAME), TerminalText.literal("printed more than isx reads from it")).text()),
                said.getFirst());
        assertEquals(List.of(), daemon.stateActions(), "its agent ran the probe: a restart would end the guest's work for nothing");
        assertEquals(1, daemon.execs().size(), "and no delivery follows");
    }

    @Test
    void aVmProbeThatExitsAboveZeroIsWarnedOfAndRestartsNothing() {
        // The probe ends with "true": only a guest whose root changed its shell makes it exit 1
        var daemon = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Running",
                Map.of(Metadata.INSTANCE_SECRET_SHA256, InstanceSecret.sha256(InstanceSecret.generate())))
                .execExit(InstanceSecret.GUEST_CHECK, 1);
        var previous = config(daemon, Metadata.INSTANCE_SECRET_SHA256);
        var said = new ArrayList<String>();

        assertTimeoutPreemptively(HELD, () -> InstanceLifecycle.ensureReady(daemon.client(),
                InstanceName.of(NAME), daemon.instance(NAME), MachineType.VM, RecordingOutput.into(said)));

        assertEquals(1, said.size(), said::toString);
        assertTrue(said.getFirst().startsWith(InstanceLifecycle.probeInconclusive(InstanceName.of(NAME), TerminalText.literal("exited 1")).text()), said.getFirst());
        assertEquals(List.of(), daemon.stateActions(), "its agent ran the probe: a restart would be the guest's root choosing it");
        assertEquals(1, daemon.execs().size(), "and no delivery follows");
        assertEquals(previous, config(daemon, Metadata.INSTANCE_SECRET_SHA256));
    }

    @Test
    void isxMcpsCheckOfAVmWhoseProbeNeverEndsSaysItCouldNotBeRead() {
        var daemon = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Running",
                Map.of(Metadata.INSTANCE_SECRET_SHA256, InstanceSecret.sha256(InstanceSecret.generate())))
                .execHangs(InstanceSecret.GUEST_CHECK);
        var said = new ArrayList<String>();

        var holds = assertTimeoutPreemptively(HELD, () -> InstanceLifecycle.giveSecretIfMissing(
                daemon.clientWithBoundedExecsCappedAt(CAP), InstanceName.of(NAME), daemon.instance(NAME), RecordingOutput.into(said)));

        assertEquals(InstanceLifecycle.BootSecret.UNREAD, holds);
        assertEquals(1, said.size(), said::toString);
        assertTrue(said.getFirst().startsWith(InstanceLifecycle.probeInconclusive(InstanceName.of(NAME), TerminalText.format("did not finish within %s s", TerminalText.number(InstanceLifecycle.PROBE_LIMIT.toSeconds()))).text()), said.getFirst());
        assertEquals(List.of(), daemon.stateActions());
    }

    @Test
    void aProofResetWhoseDeliveryNeverEndsIsKilledAndReportedFailed() {
        var config = new HashMap<String, String>();
        InstanceSecret.stampInto(config);
        config.put(Metadata.TYPE, Metadata.TYPE_CLONE);
        // A line only the reset's script holds
        var daemon = new FakeIncusDaemon().instance(NAME, "container", "Running", config).execHangs("isx_proofs=$");

        var failed = assertTimeoutPreemptively(HELD, () -> assertThrows(IllegalStateException.class,
                () -> CredentialProofReset.reset(daemon.clientWithBoundedExecsCappedAt(CAP), NAME, (n, g, h) -> true)));

        assertTrue(failed.getMessage().startsWith("Previous proofs were revoked, but delivery failed"), failed.getMessage());
        assertEquals(1, daemon.killedExecs(), "the guest's command is killed, never left running");
        assertEquals("", config(daemon, Metadata.INSTANCE_SECRET_BOOT), "unrecorded, so the next shell delivers them");
    }

    @Test
    void aNetworkReloadThatNeverEndsIsKilledAndLeftOwed() {
        var daemon = new FakeIncusDaemon().instance(NAME, "virtual-machine", "Running",
                Map.of(Metadata.STATIC_IP, "10.166.11.2", Metadata.STATIC_GATEWAY, "10.166.11.1",
                        "volatile.eth0.hwaddr", "10:66:6a:3c:9e:01", Metadata.NETWORK_PUSH_PENDING, "true"))
                .execHangs("networkctl");
        var said = new ArrayList<String>();

        assertTimeoutPreemptively(HELD, () -> InstanceNetwork.pushDeferredNetworkConfig(
                daemon.clientWithBoundedExecsCappedAt(CAP), InstanceName.of(NAME), daemon.instance(NAME), 24, RecordingOutput.into(said)));

        assertEquals(1, daemon.killedExecs(), "the guest's command is killed, never left running");
        assertEquals(List.of("Could not apply the new network settings in " + NAME + ".\n"
                + "Restart it, or the next 'isx shell " + NAME + "' tries again."), said);
        assertEquals("true", config(daemon, Metadata.NETWORK_PUSH_PENDING), "still owed, so the next shell tries again");
    }

    @Test
    void anAccountReDeriveThatNeverEndsIsKilledAndTriedAgainNextTime() throws Exception {
        // A box from an older isx's template, so the start asks the guest whether gh has its identity
        var daemon = new FakeIncusDaemon().instance(NAME, "container", "Running", Map.of())
                .execHangs("command -v gh");
        var config = dev.incusspawn.config.Jjq.spawnConfig("""
                github:
                  accounts:
                    me:
                      token: "ghp_userA"
                  default: me
                """);
        var said = new ArrayList<String>();

        var restarts = assertTimeoutPreemptively(HELD, () -> InstanceLifecycle.reconcileAccountIdentities(
                daemon.clientWithBoundedExecsCappedAt(CAP), InstanceName.of(NAME), config,
                Map.of("github", new dev.incusspawn.tool.GhSetup()), RecordingOutput.into(said)));

        assertEquals(List.of(), restarts);
        assertEquals(1, daemon.killedExecs(), "the guest's command is killed, never left running");
        assertEquals(1, said.size(), said::toString);
        assertTrue(said.getFirst().startsWith("Could not update " + NAME + " for the accounts it now uses"), said.getFirst());
        assertEquals("", config(daemon, Metadata.ACCOUNT_IDENTITY_VERIFIED), "unstamped, so the next shell asks again");
    }

    @Test
    void clearingABuildsProofsThatNeverEndsIsKilledSoTheBuildCanStopAndFail() {
        var daemon = new FakeIncusDaemon().instance(NAME, "container", "Running", Map.of())
                .execHangs("isx-zz-claude-auth.sh");

        assertTimeoutPreemptively(HELD, () -> assertThrows(dev.incusspawn.incus.ExecTimeLimitException.class,
                () -> BuildAccounts.clearGuestProofs(daemon.clientWithBoundedExecsCappedAt(CAP), NAME)));

        assertEquals(1, daemon.killedExecs(), "the guest's command is killed, never left running");
    }
}
