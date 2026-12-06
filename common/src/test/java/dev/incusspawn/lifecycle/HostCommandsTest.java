package dev.incusspawn.lifecycle;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** The host commands a host integration runs are bounded, a daemon left holding the output included. */
@EnabledOnOs({OS.LINUX, OS.MAC})
class HostCommandsTest {

    @Test
    void outputAndExitStatusAreReturned() {
        var result = HostCommands.SYSTEM.run(Duration.ofSeconds(10), List.of("sh", "-c", "echo out; echo err >&2; exit 3"));
        assertEquals(3, result.exit());
        assertTrue(result.output().contains("out") && result.output().contains("err"), result.output());
    }

    /** So no ssh a host integration's command runs starts an instance: herdr's add runs from a start (#2038). */
    @Test
    void aCommandRunsWithSshProxyStartsTurnedOff() {
        var result = HostCommands.SYSTEM.run(Duration.ofSeconds(10),
                List.of("sh", "-c", "echo \"$" + dev.incusspawn.ssh.SshKeyManager.NO_START_ENV + "\""));
        assertEquals("1", result.output().strip());
    }

    /** So a program that reads its working directory, as the Perl rex reads ./Rexfile, reads only isx's (#2647). */
    @Test
    void aCommandRunsInTheDirectoryItIsGiven(@TempDir Path dir) throws Exception {
        var result = HostCommands.SYSTEM.run(Duration.ofSeconds(10), List.of("pwd", "-P"), dir);
        assertEquals(dir.toRealPath().toString(), result.output().strip());
    }

    @Test
    void aCommandPastItsTimeIsKilled() {
        var start = System.nanoTime();
        var result = HostCommands.SYSTEM.run(Duration.ofSeconds(1), List.of("sh", "-c", "echo connecting to ws; sleep 30"));
        assertEquals(-1, result.exit());
        assertTrue(result.output().startsWith("connecting to ws\ntimed out after 1 seconds"), "says what it said: " + result.output());
        assertTrue(Duration.ofNanos(System.nanoTime() - start).toSeconds() < 10);
    }

    /**
     * What a command prints while it is being killed is not what it said: on macOS the shell reports
     * its killed child ({@code Killed: 9}) before it is killed too (#2070).
     * The kill here waits until the command has printed that, so the moment cannot be missed.
     */
    @Test
    void whatTheKillMakesItPrintIsNotReported(@TempDir Path dir) {
        var printed = dir.resolve("printed");
        var commands = new SystemHostCommands() {
            @Override
            void kill(Process process) {
                try {
                    dev.incusspawn.util.Eventually.holdsWithin(Duration.ofSeconds(10), () -> Files.exists(printed));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
                super.kill(process);
            }
        };
        var result = commands.run(Duration.ofSeconds(1), List.of("sh", "-c",
                "echo connecting to ws; sleep 1.5; echo 'Killed: 9'; touch '" + printed + "'; sleep 30"));
        assertTrue(Files.exists(printed), "the command printed its line before the kill");
        assertEquals(-1, result.exit());
        assertEquals("connecting to ws\ntimed out after 1 seconds", result.output());
    }

    /** It exits, but a child it started in the background still holds the output pipe open. */
    @Test
    void aDaemonLeftHoldingTheOutputDoesNotHoldTheCaller() {
        var start = System.nanoTime();
        var result = HostCommands.SYSTEM.run(Duration.ofSeconds(2), List.of("sh", "-c", "sleep 30 & echo started"));
        assertEquals(0, result.exit());
        assertTrue(Duration.ofNanos(System.nanoTime() - start).toSeconds() < 10, "bounded by its timeout");
        assertTrue(result.output().contains("started"), "what it printed before is kept: " + result.output());
    }

    /** An interrupted caller does not leave the command, or what it started, running. */
    @Test
    void anInterruptStopsTheCommandAndItsChildren(@TempDir Path dir) throws Exception {
        var pidFile = dir.resolve("pid");
        var result = new java.util.concurrent.atomic.AtomicReference<HostCommands.Result>();
        var thread = Thread.startVirtualThread(() -> result.set(HostCommands.SYSTEM.run(Duration.ofSeconds(60),
                List.of("sh", "-c", "sleep 60 & echo $! > '" + pidFile + "'; wait"))));
        long pid = dev.incusspawn.util.Eventually.poll("the command writes its child's pid", () -> {
            if (!Files.exists(pidFile)) return null;
            var text = Files.readString(pidFile).strip();
            return text.isEmpty() ? null : Long.parseLong(text);
        });
        thread.interrupt();
        thread.join(Duration.ofSeconds(20));
        assertEquals(-1, result.get().exit());
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "the command's child still runs");
    }

    @Test
    void aCommandIsLookedUpOnThePath() {
        assertTrue(HostCommands.SYSTEM.onPath("sh"));
        assertFalse(HostCommands.SYSTEM.onPath("no-such-command-isx-1720"));
    }
}
