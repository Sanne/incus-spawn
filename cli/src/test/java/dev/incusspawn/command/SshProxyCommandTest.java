package dev.incusspawn.command;

import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.proxy.InstanceSecret;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SshProxyCommandTest {

    @TempDir
    Path dir;

    /**
     * The guest command run with stand-ins for what it calls: {@code grep} finds sshd listening from
     * its {@code readyAfter}th probe on, {@code systemctl} reports {@code systemState}, {@code date} ticks a second per call, {@code sleep} only counts, and {@code nc} is refused until
     * then and otherwise relays stdin, as sshd's port would. Unless {@code withSshd} is false, an
     * {@code sshd} answers {@code -i} with stdin and passes {@code -t} unless {@code sshd-config-broken}
     * exists; its {@code -t} reads stdin, so a guard that took ssh's banner shows. Returns the stand-ins' log.
     */
    private List<String> runGuestCommand(int readyAfter, String stdin) throws Exception {
        return runGuestCommand(readyAfter, "starting", stdin);
    }

    private List<String> runGuestCommand(int readyAfter, String systemState, String stdin) throws Exception {
        return runGuestCommand(readyAfter, systemState, stdin, true);
    }

    private List<String> runGuestCommand(int readyAfter, String systemState, String stdin, boolean withSystemctl) throws Exception {
        return runGuestCommand(readyAfter, systemState, stdin, withSystemctl, true);
    }

    private List<String> runGuestCommand(int readyAfter, String systemState, String stdin,
                                         boolean withSystemctl, boolean withSshd) throws Exception {
        var bin = Files.createDirectories(dir.resolve("bin"));
        stub(bin, "grep", """
                n=$(($(cat "$STATE/probes" 2>/dev/null || echo 0) + 1)); echo $n > "$STATE/probes"
                echo "grep $*" >> "$STATE/log"
                [ $n -ge %d ] && touch "$STATE/ready"
                [ -e "$STATE/ready" ]
                """.formatted(readyAfter));
        if (withSystemctl) stub(bin, "systemctl", "echo " + systemState);
        stub(bin, "date", """
                t=$(($(cat "$STATE/clock" 2>/dev/null || echo 0) + 1)); echo $t > "$STATE/clock"
                echo $t
                """);
        stub(bin, "sleep", "echo \"sleep $*\" >> \"$STATE/log\"");
        if (withSshd) {
            stub(bin, "sshd", """
                    if [ "$1" = -t ]; then cat >/dev/null; echo "sshd -t" >> "$STATE/log"; [ ! -e "$STATE/sshd-config-broken" ]; exit; fi
                    echo "sshd $* got $(cat)" >> "$STATE/log"
                    """);
        }
        stub(bin, "nc", """
                if [ ! -e "$STATE/ready" ]; then echo "nc refused" >> "$STATE/log"; exit 1; fi
                echo "nc $* got $(cat)" >> "$STATE/log"
                """);
        var cmd = new ArrayList<>(List.of("/bin/sh", "-c", "exec \"$@\"", "sh"));
        cmd.addAll(List.of(SshProxyCommand.guestCommand()));
        var input = Files.writeString(dir.resolve("stdin"), stdin);
        var pb = new ProcessBuilder(cmd).redirectErrorStream(true).redirectInput(input.toFile());
        // Only the stand-ins' directory is on PATH, so no case finds the host's own sshd or systemctl.
        for (var tool : List.of("sh", "cat", "touch")) {
            stub(bin, tool, "exec " + systemTool(tool) + " \"$@\"");
        }
        pb.environment().put("PATH", bin.toString());
        pb.environment().put("STATE", dir.toString());
        var p = pb.start();
        // The stubs write little, so waiting first cannot fill the pipe, and a loop that never ends fails here.
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        p.getInputStream().readAllBytes();
        var log = dir.resolve("log");
        return Files.exists(log) ? Files.readAllLines(log) : List.of();
    }

    /** Where the host keeps a tool: {@code touch} is in {@code /usr/bin} on macOS, not {@code /bin}. */
    private static Path systemTool(String name) {
        return Stream.of("/bin", "/usr/bin").map(d -> Path.of(d, name))
                .filter(Files::isExecutable).findFirst()
                .orElseThrow(() -> new AssertionError("no " + name + " in /bin or /usr/bin"));
    }

    private static void stub(Path bin, String name, String body) throws Exception {
        var f = bin.resolve(name);
        Files.writeString(f, "#!/bin/sh\n" + body);
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    @Test
    void waitsForSshdBeforeConnecting() throws Exception {
        // Right after a start, sshd is not listening yet for about a second (#1699).
        var log = runGuestCommand(3, "SSH-2.0-OpenSSH_9.9");

        assertFalse(log.contains("nc refused"), log::toString);
        assertEquals("sshd -i got SSH-2.0-OpenSSH_9.9", log.getLast(), log::toString);
        assertEquals(3, log.stream().filter(l -> l.startsWith("grep ")).count(), log::toString);
        assertEquals(2, log.stream().filter(l -> l.equals("sleep 0.1")).count(), log::toString);
    }

    @Test
    void connectsAtOnceWhenSshdListens() throws Exception {
        var log = runGuestCommand(1, "hello");

        assertEquals(List.of("grep -qs " + SshProxyCommand.SSHD_LISTENING
                        + " /proc/net/tcp6 /proc/net/tcp", "sshd -t", "sshd -i got hello"), log);
    }

    /**
     * An sshd that fails its config test would end the connection once exec'd: a config edited
     * into an error, or Ubuntu's socket-activated sshd before its first connection, whose privilege
     * separation directory is missing. The running server answers through {@code nc} instead, and
     * the test reads none of ssh's banner.
     */
    @Test
    void fallsBackToNcWhenSshdFailsItsConfigTest() throws Exception {
        Files.createFile(dir.resolve("sshd-config-broken"));
        var log = runGuestCommand(1, "hello");

        assertEquals(List.of("grep -qs " + SshProxyCommand.SSHD_LISTENING
                        + " /proc/net/tcp6 /proc/net/tcp", "sshd -t", "nc localhost 22 got hello"), log);
    }

    @Test
    void fallsBackToNcWhenSshdBinaryIsAbsent() throws Exception {
        var log = runGuestCommand(1, "running", "hello", true, false);

        assertEquals(List.of("grep -qs " + SshProxyCommand.SSHD_LISTENING
                        + " /proc/net/tcp6 /proc/net/tcp", "nc localhost 22 got hello"), log);
    }

    @Test
    void givesUpWaitingAndConnectsAnyway() throws Exception {
        // Nothing listens while the guest never finishes starting: the wait ends at a wall-clock deadline.
        var log = runGuestCommand(Integer.MAX_VALUE, "");

        assertEquals("nc refused", log.getLast(), log::toString);
        // The first miss reads the clock at 1 and sets the deadline at 1 + 20; each pass reads it once more.
        assertEquals(SshProxyCommand.SSHD_WAIT_SECONDS,
                log.stream().filter(l -> l.equals("sleep 0.1")).count(), log::toString);
    }

    @Test
    void doesNotWaitOnceTheGuestHasBooted() throws Exception {
        // sshd stopped or failed after boot will not come: refused at once, as before the wait.
        for (var state : List.of("running", "degraded")) {
            Files.deleteIfExists(dir.resolve("log"));
            Files.deleteIfExists(dir.resolve("probes"));
            var log = runGuestCommand(Integer.MAX_VALUE, state, "");

            assertEquals(List.of("grep -qs " + SshProxyCommand.SSHD_LISTENING
                    + " /proc/net/tcp6 /proc/net/tcp", "nc refused"), log, state);
        }
    }

    /**
     * Right after a start {@code systemctl} cannot reach the system bus yet and prints nothing: the
     * guest is still starting, so the connection waits for sshd rather than being refused. Seen with
     * {@code isx ssh-proxy --start}, whose connection meets every instance it starts at that moment.
     */
    @Test
    void waitsWhileSystemctlCannotReachTheBusYet() throws Exception {
        var log = runGuestCommand(3, "", "SSH-2.0-OpenSSH_9.9");

        assertFalse(log.contains("nc refused"), log::toString);
        assertEquals("sshd -i got SSH-2.0-OpenSSH_9.9", log.getLast(), log::toString);
    }

    /** A guest without systemctl has nothing to wait for: refused at once, as before the wait. */
    @Test
    void doesNotWaitForAGuestWithoutSystemctl() throws Exception {
        var log = runGuestCommand(Integer.MAX_VALUE, "", "", false);

        assertEquals(List.of("grep -qs " + SshProxyCommand.SSHD_LISTENING
                + " /proc/net/tcp6 /proc/net/tcp", "nc refused"), log);
    }

    @Test
    void theProbeMatchesOnlyAListeningPort22() throws Exception {
        var tcp = dir.resolve("tcp");
        var listening = List.of(
                "   1: 00000000:0016 00000000:0000 0A 00000000:00000000 00:00000000 00000000     0        0 1 1",
                "   0: 00000000000000000000000000000000:0016 00000000000000000000000000000000:0000 0A "
                        + "00000000:00000000 00:00000000 00000000     0        0 2 1");
        var notListening = List.of(
                // An established ssh connection, and something else listening.
                "   2: 0100007F:0016 0100007F:A1B2 01 00000000:00000000 00:00000000 00000000     0        0 3 1",
                "   3: 00000000:1F90 00000000:0000 0A 00000000:00000000 00:00000000 00000000     0        0 4 1",
                "   4: 0100007F:A1B2 0100007F:0016 01 00000000:00000000 00:00000000 00000000     0        0 5 1");
        for (var line : listening) {
            Files.writeString(tcp, line + "\n");
            assertEquals(0, grep(tcp), line);
        }
        for (var line : notListening) {
            Files.writeString(tcp, line + "\n");
            assertEquals(1, grep(tcp), line);
        }
    }

    private static int grep(Path file) throws Exception {
        var p = new ProcessBuilder("grep", "-qs", SshProxyCommand.SSHD_LISTENING, file.toString())
                .redirectErrorStream(true).start();
        p.getInputStream().readAllBytes();
        return p.waitFor();
    }

    /**
     * A stopped instance is one error, with how to start it, which a recorder sees; stdout, the
     * connection's stream, gets nothing (#1703).
     */
    @Test
    void aStoppedInstanceIsAnErrorWithItsRemedy() {
        var incus = mock(IncusClient.class);
        when(incus.instanceMetadataOrThrow("box")).thenReturn(io.hyperfoil.tools.jjq.value.JqObject.builder(1)
                .put("status", "Stopped").build());
        var command = new SshProxyCommand();
        command.instance = "box";
        var recorded = RecordingOutput.during(() -> assertFalse(command.checkInstanceRunning(incus)));
        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.ERROR,
                        "'box' is not running: its status is Stopped.", "Start it with 'isx start box', then connect again.")),
                recorded.events());
    }

    /**
     * ssh shows a ProxyCommand's stderr on the terminal untouched, and the guest decides it: it is
     * shown as text, while the connection's bytes pass through as they are.
     */
    @Test
    void theGuestsStderrIsShownAsText() {
        var incus = mock(IncusClient.class);
        when(incus.execBidirectional(eq("box"), eq(0), eq(0), eq("/"), any(), any(), any(), any()))
                .thenAnswer(call -> {
                    OutputStream stdout = call.getArgument(6);
                    OutputStream stderr = call.getArgument(7);
                    stdout.write("SSH-2.0-OpenSSH\033]0;raw\007".getBytes(StandardCharsets.UTF_8));
                    stderr.write("nc: refused\033]0;pwned\007\033[2J\r\nlast".getBytes(StandardCharsets.UTF_8));
                    return 1;
                });
        var command = new SshProxyCommand();
        command.instance = "box";
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();

        assertEquals(1, command.relay(incus, InputStream.nullInputStream(), out,
                new PrintStream(err, true, StandardCharsets.UTF_8)));
        assertEquals("SSH-2.0-OpenSSH\033]0;raw\007", out.toString(StandardCharsets.UTF_8));
        assertEquals("nc: refused\nlast\n", err.toString(StandardCharsets.UTF_8));
    }

    /** {@code --start} prepares a stopped instance under its lock, as {@code isx start} does (#1720). */
    @Test
    void withStartAStoppedInstanceIsPreparedFirst() throws Exception {
        var daemon = new dev.incusspawn.incus.FakeIncusDaemon().container("box", java.util.Map.of());
        var locks = new StartStopCommandTest.Locks();
        var prepared = new ArrayList<String>();
        var command = new SshProxyCommand();
        command.instance = "box";
        command.start = true;
        command.preparer = (incus, name, out) -> prepared.add(name.value());

        var recorded = RecordingOutput.during(() -> assertTrue(
                assertDoesNotThrow(() -> command.ensureRunning(daemon.client(), locks))));

        assertEquals(List.of("box"), prepared);
        assertEquals(List.of("box:starting"), locks.taken);
        assertEquals(List.of(), recorded.events(RecordingOutput.Kind.ERROR));
    }

    /**
     * A running instance no isx process holds is used as it is: every connection of an orchestrator,
     * git and scp included, runs this ProxyCommand, and must not pay a whole preparation each time.
     * One held (a start delivering its proofs) is waited for, and prepared when that start did not
     * leave this boot holding its secret.
     */
    @Test
    void withStartARunningInstanceIsPreparedOnlyWhileAnotherIsxHoldsIt() throws Exception {
        var daemon = new dev.incusspawn.incus.FakeIncusDaemon().instance("box", "container", "Running", java.util.Map.of(
                dev.incusspawn.incus.Metadata.INSTANCE_SECRET_BOOT, "2026-10-27T09:00:00Z"));
        var prepared = new ArrayList<String>();
        var command = new SshProxyCommand();
        command.instance = "box";
        command.start = true;
        command.preparer = (incus, name, out) -> prepared.add(name.value());
        var locks = new StartStopCommandTest.Locks();

        daemon.clearRequests();
        RecordingOutput.during(() -> assertTrue(assertDoesNotThrow(() -> command.ensureRunning(daemon.client(), locks))));
        assertEquals(List.of(), prepared);
        assertEquals(List.of("GET /1.0/instances/box"), daemon.requests(), "one read per connection");

        // A boot after the stamped one, whose holder ends without giving it the secret
        daemon.lastUsedAt("box", "2026-10-28T08:00:00Z");
        locks.hold("box");
        var release = new Thread(() -> {
            try { locks.awaitContended(); } catch (InterruptedException e) { return; }
            locks.release("box");
        });
        release.start();
        RecordingOutput.during(() -> assertTrue(assertDoesNotThrow(() -> command.ensureRunning(daemon.client(), locks))));
        release.join();
        assertEquals(List.of("box"), prepared);
    }

    /**
     * Connections an IDE opens at once to a stopped instance: one starts it, and each other one waits
     * for it, then reads the instance once more and uses what that start prepared, rather than
     * preparing it again in turn (#3271).
     */
    @Test
    void withStartAConnectionThatWaitedForAnotherStartUsesWhatItPrepared() throws Exception {
        var daemon = new dev.incusspawn.incus.FakeIncusDaemon().container("box", java.util.Map.of());
        var locks = new StartStopCommandTest.Locks();
        locks.hold("box");
        var command = new SshProxyCommand();
        command.instance = "box";
        command.start = true;
        command.preparer = (incus, name, out) -> fail("the other connection's start prepared it");
        var otherStart = new Thread(() -> {
            try { locks.awaitContended(); } catch (InterruptedException e) { return; }
            // The other start: the boot, and its stamp once the secret is delivered
            daemon.client().start("box");
            daemon.lastUsedAt("box", "2026-11-02T19:04:00Z");
            daemon.client().configSet("box", dev.incusspawn.incus.Metadata.INSTANCE_SECRET_BOOT, "2026-11-02T19:04:00Z proofs-v4:");
            locks.release("box");
        });
        otherStart.start();

        daemon.clearRequests();
        RecordingOutput.during(() -> assertTrue(assertDoesNotThrow(() -> command.ensureRunning(daemon.client(), locks))));
        otherStart.join();

        assertEquals(List.of("GET /1.0/instances/box", "GET /1.0/instances/box"),
                daemon.requests().stream().filter(r -> r.startsWith("GET /1.0/instances/box")).toList(),
                "the first read, then one after the wait");
    }

    /**
     * A connection a host integration's command made starts nothing: herdr's add runs from a start
     * that is preparing the instance and dials its start alias (#2038), and a nested start would
     * wait for that start or prepare it again, a VM always, stalling both until herdr gave up.
     */
    @Test
    void aConnectionAHostIntegrationMadeNeverStarts() {
        assertTrue(SshProxyCommand.starts(true, Map.of()));
        assertTrue(SshProxyCommand.starts(true, Map.of(dev.incusspawn.ssh.SshKeyManager.NO_START_ENV, "")));
        assertFalse(SshProxyCommand.starts(true, Map.of(dev.incusspawn.ssh.SshKeyManager.NO_START_ENV, "1")));
        assertFalse(SshProxyCommand.starts(false, Map.of()));
    }

    /**
     * The command itself honours the mark: with it, {@code --start} leaves a stopped instance stopped
     * and refuses the connection as a plain {@code ssh} would, taking no lock (#2038).
     */
    @Test
    void withStartAndTheMarkAStoppedInstanceIsNotStarted() throws Exception {
        var daemon = new dev.incusspawn.incus.FakeIncusDaemon().container("box", java.util.Map.of());
        var locks = new StartStopCommandTest.Locks();
        var prepared = new ArrayList<String>();
        var command = new SshProxyCommand();
        command.instance = "box";
        command.start = true;
        command.preparer = (incus, name, out) -> prepared.add(name.value());

        var recorded = RecordingOutput.during(() -> assertEquals(1, assertDoesNotThrow(() -> command.run(daemon.client(),
                locks, Map.of(dev.incusspawn.ssh.SshKeyManager.NO_START_ENV, "1"))).getResultValue()));

        assertEquals(List.of(), prepared, "never started");
        assertEquals(List.of(), locks.taken);
        assertEquals("Stopped", daemon.instance("box").path("status").asText());
        assertEquals(List.of("'box' is not running: its status is Stopped."),
                recorded.events(RecordingOutput.Kind.ERROR).stream().map(RecordingOutput.Event::msg).toList());
    }

    /**
     * After a host reboot Incus restores an instance running, with an empty /run/isx: its boot is
     * not the one its secret was stamped for, so the connection prepares it rather than reaching an
     * agent with no secret or credential proofs (#1720, review of #1815).
     */
    @Test
    void withStartARunningInstanceWhoseBootHasNoSecretIsPrepared() throws Exception {
        var daemon = new dev.incusspawn.incus.FakeIncusDaemon().instance("box", "container", "Running", java.util.Map.of(
                dev.incusspawn.incus.Metadata.INSTANCE_SECRET_BOOT, "2026-10-27T09:00:00Z"))
                .lastUsedAt("box", "2026-10-28T08:00:00Z");
        var prepared = new ArrayList<String>();
        var command = new SshProxyCommand();
        command.instance = "box";
        command.start = true;
        command.preparer = (incus, name, out) -> prepared.add(name.value());

        RecordingOutput.during(() -> assertTrue(assertDoesNotThrow(
                () -> command.ensureRunning(daemon.client(), new StartStopCommandTest.Locks()))));

        assertEquals(List.of("box"), prepared);
    }

    /** Every secret delivery {@code incus} makes to {@code name}, each answered as kept. */
    private static List<String> recordDeliveries(IncusClient incus, String name) {
        var delivered = new ArrayList<String>();
        doAnswer(call -> {
            Map<String, String> env = call.getArgument(1);
            if (env.containsKey(InstanceSecret.DELIVERY_ENV)) delivered.add(env.get(InstanceSecret.DELIVERY_ENV));
            return new IncusClient.ExecResult(0, "", "");
        }).when(incus).shellExecWithin(eq(name), anyMap(), any(java.time.Duration.class), anyInt(), any(String[].class));
        return delivered;
    }

    /**
     * A plain {@code ssh} into a box Incus restored running after a host reboot: its /run/isx is
     * empty, so without its secret and proofs the agent in that shell got a 401. The connection
     * gives it them, once per boot, without starting anything (#1975).
     */
    @ParameterizedTest
    @ValueSource(strings = {"Running", "Ready"})
    @ExtendWith(IsolatedHome.class)
    void withoutStartARunningBoxWhoseBootHasNoSecretIsGivenItOnce(String status) {
        var daemon = new FakeIncusDaemon().instance("box", "container", status, Map.of(
                Metadata.PARENT, "tpl-dev",
                Metadata.INSTANCE_SECRET_BOOT, "2026-11-02T19:04:00Z proofs-v4:"))
                .lastUsedAt("box", "2026-11-03T16:33:00Z");
        var incus = spy(daemon.client());
        var delivered = recordDeliveries(incus, "box");
        var command = new SshProxyCommand();
        command.instance = "box";

        assertTrue(command.checkInstanceRunning(incus));
        assertEquals(1, delivered.size(), daemon.requests()::toString);
        verify(incus, never()).start(anyString());

        daemon.clearRequests();
        assertTrue(command.checkInstanceRunning(incus));
        assertEquals(1, delivered.size(), "once per boot, not once per connection");
        assertEquals(List.of("GET /1.0/instances/box"), daemon.requests(), "one read per connection, as before");
    }

    /** A VM's guest is asked, once per connection, and one that holds its secret is given nothing. */
    @Test
    @ExtendWith(IsolatedHome.class)
    void withoutStartAVmHoldingItsSecretCostsOneProbe() {
        var daemon = new FakeIncusDaemon().instance("vm", "virtual-machine", "Running",
                        Map.of(Metadata.PARENT, "tpl-dev"))
                .lastUsedAt("vm", "2026-11-03T16:33:00Z");
        var incus = spy(daemon.client());
        var probes = new AtomicInteger();
        doAnswer(call -> {
            probes.incrementAndGet();
            return new IncusClient.ExecResult(0, "", "");
        }).when(incus).shellExecWithin(eq("vm"), any(java.time.Duration.class), anyInt(), any(String[].class));
        var command = new SshProxyCommand();
        command.instance = "vm";

        daemon.clearRequests();
        assertTrue(command.checkInstanceRunning(incus));
        assertEquals(1, probes.get());
        assertEquals(List.of("GET /1.0/instances/vm"), daemon.requests(), "no rotation for a guest that holds it");
        verify(incus, never()).shellExecWithin(eq("vm"), anyMap(), any(java.time.Duration.class), anyInt(), any(String[].class));
    }

    /** A VM Incus restored without its secret is asked once, then given it: never a second probe. */
    @Test
    @ExtendWith(IsolatedHome.class)
    void withoutStartAVmLackingItsSecretCostsOneProbeAndOneDelivery() {
        var daemon = new FakeIncusDaemon().instance("vm", "virtual-machine", "Running",
                        Map.of(Metadata.PARENT, "tpl-dev"))
                .lastUsedAt("vm", "2026-11-03T16:33:00Z");
        var incus = spy(daemon.client());
        var probes = new AtomicInteger();
        doAnswer(call -> {
            probes.incrementAndGet();
            return new IncusClient.ExecResult(0, InstanceSecret.MISSING + "\n", "");
        }).when(incus).shellExecWithin(eq("vm"), any(java.time.Duration.class), anyInt(), any(String[].class));
        var delivered = recordDeliveries(incus, "vm");
        var command = new SshProxyCommand();
        command.instance = "vm";

        assertTrue(command.checkInstanceRunning(incus));
        assertEquals(1, probes.get(), "the probe before the lock is not repeated under it");
        assertEquals(1, delivered.size());
    }

    /** An instance isx did not make, which {@code isx shell} refuses, is never written isx's secret. */
    @Test
    @ExtendWith(IsolatedHome.class)
    void withoutStartAnInstanceIsxDidNotMakeIsGivenNoSecret() {
        var daemon = new FakeIncusDaemon().instance("foreign", "container", "Running", Map.of())
                .lastUsedAt("foreign", "2026-11-03T16:33:00Z");
        var incus = spy(daemon.client());
        var command = new SshProxyCommand();
        command.instance = "foreign";

        daemon.clearRequests();
        assertTrue(command.checkInstanceRunning(incus));
        assertEquals(List.of("GET /1.0/instances/foreign"), daemon.requests(), "no rotation written");
        verify(incus, never()).shellExecWithin(eq("foreign"), anyMap(), any(java.time.Duration.class), anyInt(), any(String[].class));
    }

    /** A delivery that fails is warned on the command's output, and the connection goes ahead. */
    @Test
    @ExtendWith(IsolatedHome.class)
    void withoutStartAFailedDeliveryIsWarnedAndConnects() {
        var daemon = new FakeIncusDaemon().instance("box", "container", "Running",
                        Map.of(Metadata.PARENT, "tpl-dev"))
                .lastUsedAt("box", "2026-11-03T16:33:00Z");
        var incus = spy(daemon.client());
        doReturn(new IncusClient.ExecResult(1, "", "no /run/isx"))
                .when(incus).shellExecWithin(eq("box"), anyMap(), any(java.time.Duration.class), anyInt(), any(String[].class));
        var recorded = new RecordingOutput();
        var command = new SshProxyCommand() {
            @Override dev.incusspawn.util.Output secretOutput() { return recorded; }
        };
        command.instance = "box";

        assertTrue(command.checkInstanceRunning(incus));
        assertFalse(recorded.events(RecordingOutput.Kind.WARN).isEmpty(), recorded.events()::toString);
    }

    /** Without {@code --start}, the ProxyCommand a plain {@code ssh} runs, nothing is started. */
    @Test
    void withoutStartAStoppedInstanceIsNeverPrepared() throws Exception {
        var daemon = new dev.incusspawn.incus.FakeIncusDaemon().container("box", java.util.Map.of());
        var command = new SshProxyCommand();
        command.instance = "box";
        command.preparer = (incus, name, out) -> fail("a plain ssh never starts an instance");

        RecordingOutput.during(() -> assertFalse(
                assertDoesNotThrow(() -> command.ensureRunning(daemon.client(), new StartStopCommandTest.Locks()))));
    }

    @Test
    void withStartAMissingInstanceIsAnError() {
        var command = new SshProxyCommand();
        command.instance = "gone";
        command.start = true;
        command.preparer = (incus, name, out) -> fail("nothing to prepare");

        var recorded = RecordingOutput.during(() -> assertFalse(assertDoesNotThrow(() ->
                command.ensureRunning(new dev.incusspawn.incus.FakeIncusDaemon().client(), new StartStopCommandTest.Locks()))));

        assertEquals(List.of("no instance named 'gone' found."),
                recorded.events(RecordingOutput.Kind.ERROR).stream().map(RecordingOutput.Event::msg).toList());
    }

    /**
     * A connection that waited out a stop must not undo it: an instance up when the connection came
     * and down once it may act is refused, never started again (#1720).
     */
    @Test
    void withStartAConnectionThatWaitedOutAStopDoesNotUndoIt() throws Exception {
        var daemon = new dev.incusspawn.incus.FakeIncusDaemon().instance("box", "container", "Running", java.util.Map.of());
        var locks = new StartStopCommandTest.Locks();
        locks.hold("box");
        var command = new SshProxyCommand();
        command.instance = "box";
        command.start = true;
        command.preparer = (incus, name, out) -> fail("a stopped instance is not started again");
        var stopper = new Thread(() -> {
            try { locks.awaitContended(); } catch (InterruptedException e) { return; }
            daemon.client().stop("box");
            locks.release("box");
        });
        stopper.start();

        var recorded = RecordingOutput.during(() -> assertFalse(
                assertDoesNotThrow(() -> command.ensureRunning(daemon.client(), locks))));
        stopper.join();

        assertEquals("Stopped", daemon.instance("box").path("status").asText());
        assertEquals(List.of("'box' was stopped while this connection waited for it."),
                recorded.events(RecordingOutput.Kind.ERROR).stream().map(RecordingOutput.Event::msg).toList());
    }
}
