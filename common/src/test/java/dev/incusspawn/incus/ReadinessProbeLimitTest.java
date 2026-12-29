package dev.incusspawn.incus;

import dev.incusspawn.lifecycle.TempHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A readiness probe whose exec the guest takes and never ends cannot hold the wait for it, which
 * holds {@code isx shell}, a start, a branch, a build and VM recovery: each probe is killed at
 * its limit and counts as not answered, so the wait goes on, or ends with its own message. The
 * guest's commands here never end until they are killed.
 */
@ExtendWith(TempHome.class)
class ReadinessProbeLimitTest {

    /** Far above every limit below and the kill's grace, far below forever: a wait still held has no limit. */
    private static final Duration HELD = Duration.ofSeconds(30);

    private final FakeIncusDaemon daemon = new FakeIncusDaemon();

    private IncusClient client(long containerMs, long vmMs, long graceMs) {
        var client = daemon.client();
        client.readyTimeouts(new IncusClient.ReadyTimeouts(Duration.ofMillis(containerMs),
                Duration.ofMillis(vmMs), Duration.ofMillis(graceMs), Duration.ofMillis(20), Duration.ofMillis(20)));
        return client;
    }

    /** {@link #client}, its execs killed after {@code capMs} whatever their limit, and no {@code /wait} longer. */
    private IncusClient capped(long containerMs, long vmMs, long graceMs, long capMs) {
        daemon.longPollsAtMost(Duration.ofMillis(capMs));
        var client = client(containerMs, vmMs, graceMs);
        client.capBoundedExecs(Duration.ofMillis(capMs));
        return client;
    }

    @Test
    void aProbeThatNeverEndsIsKilledAndTheWaitEndsWithItsOwnMessage() {
        daemon.instance("c1", "container", "Running", Map.of()).execHangs("echo ready");
        var incus = capped(200, 5_000, 100, 200);

        var e = assertTimeoutPreemptively(HELD,
                () -> assertThrows(IncusException.class, () -> incus.waitForReady("c1", MachineType.CONTAINER)));

        assertTrue(e.getMessage().startsWith("Container c1 failed to become ready after"), e.getMessage());
        assertTrue(daemon.killedExecs() >= 1, "the probe is killed, never left running in the guest");
    }

    @Test
    void aProbeThatNeverEndsIsKilledAndALaterOneAnswers() {
        daemon.instance("c1", "container", "Running", Map.of())
                .execHangsOnce("echo ready").execOutput("echo ready", "ready\n");
        var incus = capped(5_000, 5_000, 100, 200);

        assertTimeoutPreemptively(HELD, () -> incus.waitForReady("c1", MachineType.CONTAINER));

        assertEquals(1, daemon.killedExecs(), "the first probe was killed, the second answered");
    }

    @Test
    void aGuestScriptThatAnswersAfterTheTimeoutStillFinishes() {
        // The guest takes the probe just before the wait ends: its script, which delivers the
        // boot's secret, is not cut off for that, as it was not before the probe had a limit.
        // It ends once isx still waits for it after the 200 ms: at its second /wait, 300 ms in
        daemon.longPollsAtMost(Duration.ofMillis(300)).instance("c1", "container", "Running", Map.of())
                .execEndsAtWait("echo ready", 2).execOutput("echo ready", "isx-host-key a b\nready\n");
        var incus = client(200, 5_000, 100);

        var answer = assertTimeoutPreemptively(HELD,
                () -> incus.waitForReady("c1", MachineType.CONTAINER, "true", Map.of()));

        assertEquals("isx-host-key a b", answer);
        assertEquals(0, daemon.killedExecs());
    }

    @Test
    void aProbeThatPrintsMoreThanIsxReadsHasNotAnswered() {
        daemon.instance("c1", "container", "Running", Map.of())
                .execOutput("echo ready", "x".repeat(IncusClient.GUEST_OUTPUT_BYTES + 1) + "\nready\n");

        var e = assertThrows(IncusException.class, () -> client(200, 5_000, 100).waitForReady("c1", MachineType.CONTAINER));

        assertTrue(e.getMessage().startsWith("Container c1 failed to become ready after"), e.getMessage());
    }

    @Test
    void anInstanceLearntToBeAVmAfterAProbeThatNeverEndedGetsTheVmsWait() {
        daemon.instance("vm1", "virtual-machine", "Running", Map.of()).execHangs("echo ready");
        var incus = capped(100, 1_000, 100, 100);

        var e = assertTimeoutPreemptively(HELD,
                () -> assertThrows(IncusException.class, () -> incus.waitForReady("vm1")));

        assertTrue(e.getMessage().startsWith("VM vm1 is running, but its incus-agent did not come up within"),
                e.getMessage());
    }

    @Test
    void aVmWhoseAgentFailsEndsEarlyThoughItsProbesNeverEnd() {
        daemon.instance("vm1", "virtual-machine", "Running", Map.of()).execHangs("echo ready")
                .consoleLog("vm1", "[FAILED] Failed to start incus-agent.service - Incus - agent.\n");
        var incus = capped(100, 60_000, 150, 100);

        var e = assertTimeoutPreemptively(HELD,
                () -> assertThrows(IncusException.class, () -> incus.waitForReady("vm1", MachineType.VM)));

        assertTrue(e.getMessage().startsWith("The incus-agent in VM vm1 failed to start"), e.getMessage());
    }

    @Test
    void aSetupScriptThatNeverEndsIsKilledAndTriedAgain() {
        daemon.instance("c1", "container", "Running", Map.of())
                .execHangsOnce("setup").execOutput("setup", "isx-host-key a b\n");
        var incus = capped(200, 5_000, 100, 200);

        var answer = assertTimeoutPreemptively(HELD,
                () -> incus.pollUntilReadyOutput("c1", 30, IncusClient.READY_SCRIPT_LIMIT, Map.of(), "sh", "-c", "setup"));

        assertEquals("isx-host-key a b\n", answer);
        assertEquals(1, daemon.killedExecs());
    }

    @Test
    void aSetupScriptThatNeverEndsEndsTheWaitWithNoAnswer() {
        daemon.instance("c1", "container", "Running", Map.of()).execHangs("setup");
        var incus = capped(200, 5_000, 100, 200);

        var answer = assertTimeoutPreemptively(HELD,
                () -> incus.pollUntilReadyOutput("c1", 1, IncusClient.READY_SCRIPT_LIMIT, Map.of(), "sh", "-c", "setup"));

        assertNull(answer);
        assertTrue(daemon.killedExecs() >= 1);
    }
}
