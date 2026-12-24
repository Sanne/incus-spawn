package dev.incusspawn.incus;

import dev.incusspawn.Environment;
import dev.incusspawn.config.Printed;
import dev.incusspawn.lifecycle.TempHome;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.nio.file.Files;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link IncusClient#waitForReady} against instances that never answer exec ({@link
 * FakeIncusDaemon} serves none), with its waits shortened. A VM's failure must name the VM and
 * its agent, and quote the console lines that say why (#844). The full console log is saved on the
 * host and named, since the macOS host has no {@code incus console} to show it (#1139).
 */
@ExtendWith(TempHome.class)
class WaitForReadyTest {

    private static final String AVC = "[    4.105712] audit: type=1400 audit(1758000000.123:4): avc:  denied  { listen } "
            + "for  pid=1288 comm=\"incus-agent\" scontext=system_u:system_r:init_t:s0 "
            + "tcontext=system_u:system_r:init_t:s0 tclass=vsock_socket permissive=0";
    private static final String FAILED = "[FAILED] Failed to start incus-agent.service - Incus - agent.";

    private final FakeIncusDaemon daemon = new FakeIncusDaemon();

    private IncusClient client(long containerMs, long vmMs, long graceMs) {
        return client(containerMs, vmMs, graceMs, 60_000);
    }

    private IncusClient client(long containerMs, long vmMs, long graceMs, long gatedProbeMs) {
        var client = daemon.client();
        client.readyTimeouts(new IncusClient.ReadyTimeouts(Duration.ofMillis(containerMs),
                Duration.ofMillis(vmMs), Duration.ofMillis(graceMs), Duration.ofMillis(20),
                Duration.ofMillis(gatedProbeMs)));
        return client;
    }

    /** {@code msg} names the host file VM vm1's console log was saved to, holding {@code log}. */
    static void assertPointsAtSavedBootLog(String msg, String log) throws IOException {
        var file = Environment.consoleLogFile("vm1");
        assertTrue(msg.contains(file.toString()), msg);
        assertEquals(log, Files.readString(file));
    }

    private static long ms(long millis) {
        return Duration.ofMillis(millis).toNanos();
    }

    @Test
    void containerTimeoutKeepsItsMessageAndNeverReadsAConsole() {
        daemon.instance("c1", "container", "Running", Map.of());
        var e = assertThrows(IncusException.class, () -> client(200, 5_000, 100).waitForReady("c1"));

        assertTrue(e.getMessage().startsWith("Container c1 failed to become ready after"), e.getMessage());
        assertTrue(daemon.requests().stream().noneMatch(r -> r.endsWith("/console")),
                "a container's wait must not read a console log: " + daemon.requests());
    }

    @Test
    void vmGetsTheLongerBudgetAndNamesTheAgent() throws IOException {
        var log = "[  OK  ] Reached target multi-user.target\n";
        daemon.instance("vm1", "virtual-machine", "Running", Map.of()).consoleLog("vm1", log);
        long start = System.nanoTime();
        var e = assertThrows(IncusException.class, () -> client(50, 400, 100).waitForReady("vm1", MachineType.VM));

        assertTrue(System.nanoTime() - start >= ms(400), "a VM must wait out the VM budget, not a container's");
        var msg = e.getMessage();
        assertTrue(msg.startsWith("VM vm1 is running, but its incus-agent did not come up within"), msg);
        assertPointsAtSavedBootLog(msg, log);
        assertFalse(msg.contains("Container"), msg);
    }

    @Test
    void vmFailsFastOnceTheConsoleShowsTheAgentFailing() throws IOException {
        var log = "booting\n" + AVC + "\n" + FAILED + "\n" + FAILED + "\n";
        daemon.instance("vm1", "virtual-machine", "Running", Map.of()).consoleLog("vm1", log);
        long start = System.nanoTime();
        var e = assertThrows(IncusException.class, () -> client(50, 60_000, 150).waitForReady("vm1", MachineType.VM));

        long elapsed = System.nanoTime() - start;
        assertTrue(elapsed >= ms(150), "the agent gets its grace period to restart");
        assertTrue(elapsed < ms(30_000), "a known failure must not wait out the whole VM budget");
        var msg = e.getMessage();
        assertTrue(msg.startsWith("The incus-agent in VM vm1 failed to start"), msg);
        assertTrue(msg.contains("tclass=vsock_socket"), msg);
        assertEquals(1, msg.split("Failed to start incus-agent", -1).length - 1,
                "repeated lines are reported once: " + msg);
        assertPointsAtSavedBootLog(msg, log);
    }

    @Test
    void vmThatStopsReportsTheAgentFailureItLogged() {
        daemon.instance("vm1", "virtual-machine", "Stopped", Map.of())
                .consoleLog("vm1", FAILED + "\n");
        var e = assertThrows(IncusException.class, () -> client(5_000, 5_000, 1_000).waitForReady("vm1", MachineType.VM));

        var msg = e.getMessage();
        assertTrue(msg.startsWith("VM vm1 died during startup (status: Stopped)"), msg);
        assertTrue(msg.contains(FAILED), msg);
    }

    @Test
    void vmIncusToldQemuToQuitIsAHostSideStartFailure() {
        // Incus killed a healthy VM at its start (#2675): the one death its starter may retry
        daemon.instance("vm1", "virtual-machine", "Stopped", Map.of()).qmpLog("vm1", FakeIncusDaemon.HOST_QUIT_QMP_LOG);
        var e = assertThrows(HostSideStartFailure.class,
                () -> client(5_000, 5_000, 1_000).waitForReady("vm1", MachineType.VM));

        assertEquals("VM vm1 died during startup (status: Stopped): Incus told QEMU to quit.", e.getMessage());
    }

    /** What QEMU's monitor logs for a guest that panicked, after which Incus tells it to quit too. */
    private static final String GUEST_PANIC_QMP_LOG = """
            [2026-11-25T20:39:38Z] Event: {"event": "SHUTDOWN", "data": {"guest": true, "reason": "guest-panic"}}
            [2026-11-25T20:39:38Z] QUERY: {"execute":"quit","id":31}
            [2026-11-25T20:39:38Z] Event: {"event": "SHUTDOWN", "data": {"guest": false, "reason": "host-qmp-quit"}}
            """;

    @Test
    void vmWhoseGuestShutItselfDownIsNoHostSideStartFailureThoughItsConsoleReadsEmpty() {
        // Incus writes the console only when it is read while the VM runs: empty proves nothing
        daemon.instance("vm1", "virtual-machine", "Stopped", Map.of()).qmpLog("vm1", GUEST_PANIC_QMP_LOG);
        var e = assertThrows(IncusException.class,
                () -> client(5_000, 5_000, 1_000).waitForReady("vm1", MachineType.VM));

        assertFalse(e instanceof HostSideStartFailure, e.getMessage());
    }

    @Test
    void vmWithNoMonitorLogIsNoHostSideStartFailure() {
        daemon.instance("vm1", "virtual-machine", "Stopped", Map.of());
        var e = assertThrows(IncusException.class,
                () -> client(5_000, 5_000, 1_000).waitForReady("vm1", MachineType.VM));

        assertFalse(e instanceof HostSideStartFailure, e.getMessage());
    }

    @Test
    void vmInErrorIsNoHostSideStartFailure() {
        // Its QEMU may still run, so a plain start could not follow
        daemon.instance("vm1", "virtual-machine", "Error", Map.of()).qmpLog("vm1", FakeIncusDaemon.HOST_QUIT_QMP_LOG);
        var e = assertThrows(IncusException.class,
                () -> client(5_000, 5_000, 1_000).waitForReady("vm1", MachineType.VM));

        assertFalse(e instanceof HostSideStartFailure, e.getMessage());
        assertTrue(e.getMessage().startsWith("VM vm1 died during startup (status: Error)"), e.getMessage());
    }

    @Test
    void vmIncusStoppedAfterItsGuestPrintedIsAHostSideStartFailureToo() {
        // A console read while it ran holds what the guest printed: Incus stopped it all the same
        daemon.instance("vm1", "virtual-machine", "Stopped", Map.of()).qmpLog("vm1", FakeIncusDaemon.HOST_QUIT_QMP_LOG)
                .consoleLog("vm1", "Booting the kernel\n");
        assertThrows(HostSideStartFailure.class,
                () -> client(5_000, 5_000, 1_000).waitForReady("vm1", MachineType.VM));
    }

    @Test
    void firstShutdownDecides() {
        assertTrue(HostSideStartFailure.hostQuitFirst(Printed.of(FakeIncusDaemon.HOST_QUIT_QMP_LOG)));
        assertFalse(HostSideStartFailure.hostQuitFirst(Printed.of(GUEST_PANIC_QMP_LOG)));
        assertFalse(HostSideStartFailure.hostQuitFirst(Printed.of("")));
        assertFalse(HostSideStartFailure.hostQuitFirst(null));
    }

    private List<String> requestsEndingWith(String suffix) {
        return daemon.requests().stream().filter(r -> r.endsWith(suffix)).toList();
    }

    @Test
    void vmWhoseAgentIsNotConnectedIsNeverProbedWithExec() {
        daemon.instance("vm1", "virtual-machine", "Running", Map.of()).agentProcesses("vm1", -1);
        var e = assertThrows(IncusException.class, () -> client(50, 300, 100).waitForReady("vm1", MachineType.VM));

        assertTrue(e.getMessage().startsWith("VM vm1 is running, but its incus-agent did not come up within"),
                e.getMessage());
        assertEquals(List.of(), requestsEndingWith("/exec"),
                "while its state says the agent is not connected, an exec probe can only fail (#954)");
        assertFalse(requestsEndingWith("/state").isEmpty(), daemon.requests().toString());
    }

    @Test
    void vmWhoseStateNeverShowsTheAgentIsStillProbedNowAndThen() {
        // Incus also reports -1 when its state query to a connected agent fails: exec must get a say
        daemon.instance("vm1", "virtual-machine", "Running", Map.of()).agentProcesses("vm1", -1);
        assertThrows(IncusException.class, () -> client(50, 1_500, 100, 500).waitForReady("vm1", MachineType.VM));

        int execs = requestsEndingWith("/exec").size();
        int states = requestsEndingWith("/state").size();
        assertTrue(execs >= 1, "a shut gate still lets exec answer: " + daemon.requests());
        assertTrue(states >= 2 * execs, "one probe per gated interval, not per poll: " + daemon.requests());
    }

    @Test
    void vmIsProbedWithExecOnlyOnceItsAgentConnects() {
        daemon.instance("vm1", "virtual-machine", "Running", Map.of()).agentProcesses("vm1", -1, -1, -1, 16);
        assertThrows(IncusException.class, () -> client(50, 2_000, 100).waitForReady("vm1", MachineType.VM));

        var requests = daemon.requests();
        assertEquals(4, requestsEndingWith("/state").size(),
                "once the agent is connected the state is not read again: " + requests);
        int fourthState = requests.lastIndexOf("GET /1.0/instances/vm1/state");
        int firstExec = requests.indexOf("POST /1.0/instances/vm1/exec");
        assertTrue(firstExec > fourthState, "the first exec follows the state read that saw the agent: " + requests);
    }

    @Test
    void vmWhoseStateDoesNotReportProcessesIsProbedWithExec() {
        daemon.instance("vm1", "virtual-machine", "Running", Map.of());
        // Several 250 ms polls: with one, a slow first round trip leaves no time for a second (#1016)
        assertThrows(IncusException.class, () -> client(50, 1_000, 100).waitForReady("vm1", MachineType.VM));

        assertEquals(1, requestsEndingWith("/state").size(), daemon.requests().toString());
        assertTrue(requestsEndingWith("/exec").size() > 1, "falls back to probing exec: " + daemon.requests());
    }

    @Test
    void containerNeverReadsItsState() {
        daemon.instance("c1", "container", "Running", Map.of()).agentProcesses("c1", -1);
        assertThrows(IncusException.class, () -> client(200, 5_000, 100).waitForReady("c1", MachineType.CONTAINER));

        assertEquals(List.of(), requestsEndingWith("/state"), "a container's wait costs no state read");
    }

    @Test
    void onlyAProbeThatPrintedReadyCountsAsAnswered() {
        assertTrue(IncusClient.answeredReady(new IncusClient.ExecResult(0, "ready\n", "")));
        assertFalse(IncusClient.answeredReady(new IncusClient.ExecResult(0, "Error: VM agent isn't currently running\n", "")),
                "an exit 0 that did not run the probe must not end the wait");
        assertFalse(IncusClient.answeredReady(new IncusClient.ExecResult(0, "", "")));
        assertFalse(IncusClient.answeredReady(new IncusClient.ExecResult(1, "ready\n", "")));
        assertFalse(IncusClient.answeredReady(new IncusClient.ExecResult(0, "ready\nError: gone\n", "")),
                "ready must be the last thing the probe printed");
    }

    /** A guest script answers isx on the probe's stdout, before its ready (#1863: the SSH host keys). */
    @Test
    void whatTheGuestScriptPrintedBeforeReadyIsTheAnswer() {
        var answered = new IncusClient.ExecResult(0, "isx-host-key a b\nisx-host-key c d\nready\n", "");
        assertTrue(IncusClient.answeredReady(answered));
        assertEquals("isx-host-key a b\nisx-host-key c d", IncusClient.answer(answered));
        assertEquals("", IncusClient.answer(new IncusClient.ExecResult(0, "ready\n", "")));
    }

    @Test
    void containerThatStopsKeepsItsMessage() {
        daemon.instance("c1", "container", "Stopped", Map.of());
        var e = assertThrows(IncusException.class, () -> client(5_000, 5_000, 1_000).waitForReady("c1"));

        assertEquals("Container c1 died during startup (status: Stopped)", e.getMessage());
    }
}
