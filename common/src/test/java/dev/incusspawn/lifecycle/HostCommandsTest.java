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

    /** The last line of a key alone has no shape to redact it by, so it is taken from the whole, scrubbed (#3163). */
    @Test
    void aTimeoutsLastLineIsNotTheEndOfAKey() {
        var body = "MIIEvQIBADANBgkqhkiG9w0BAQEFAASCBKcwggSjAgEAAoIBAQC7";
        var result = HostCommands.SYSTEM.run(Duration.ofSeconds(1), List.of("sh", "-c",
                "echo '-----BEGIN PRIVATE KEY-----'; echo " + body + "; echo " + body + "; sleep 30"));
        assertFalse(result.output().contains(body), result.output());
        assertTrue(result.output().endsWith("timed out after 1 seconds"), result.output());
    }

    /** Its last line may be cut inside a credential, which nothing recognizes then (#3597); a prompt is not cut. */
    @Test
    void aTimeoutsUnfinishedLineIsQuotedOnlyAsAPrompt() {
        var cut = HostCommands.SYSTEM.run(Duration.ofSeconds(1), List.of("sh", "-c",
                "echo connecting; printf https://bob:hun; sleep 30"));
        assertEquals("connecting\ntimed out after 1 seconds", cut.output());
        var prompt = HostCommands.SYSTEM.run(Duration.ofSeconds(1), List.of("sh", "-c",
                "echo connecting; printf 'Password: '; sleep 30"));
        assertEquals("Password:\ntimed out after 1 seconds", prompt.output());
    }

    /**
     * What a command prints while it is being killed is not what it said: on macOS the shell reports
     * its killed child ({@code Killed: 9}) before it is killed too (#2070). {@code Subprocess} keeps
     * nothing read once the stop began, which {@code SubprocessTest#whatTheStopMakesItPrintIsNotKept} holds.
     */
    @Test
    void aTimeoutReportsOnlyItsLastLineBeforeTheStop() {
        var result = HostCommands.SYSTEM.run(Duration.ofSeconds(1), List.of("sh", "-c",
                "echo first; echo connecting to ws; trap 'echo Killed: 9; exit 1' TERM; sleep 30 & wait"));
        assertEquals(-1, result.exit());
        assertEquals("connecting to ws\ntimed out after 1 seconds", result.output());
    }

    /** A listing too long to keep whole is a failure, never its tail parsed as the whole (herdr, Rex). */
    @Test
    void anOutputPastTheLimitIsAFailure() {
        var result = HostCommands.SYSTEM.run(Duration.ofSeconds(30), List.of("sh", "-c",
                "head -c " + (SystemHostCommands.OUTPUT_LIMIT + 1) + " /dev/zero | tr '\\0' x"));
        assertEquals(-1, result.exit());
        assertTrue(result.output().contains("more than isx reads"), result.output());
    }

    /** A limit under a second is said in milliseconds, never as "0 seconds". */
    @Test
    void aSubSecondLimitIsSaidInMilliseconds() {
        var result = HostCommands.SYSTEM.run(Duration.ofMillis(300), List.of("sleep", "30"));
        assertEquals(-1, result.exit());
        assertEquals("timed out after 300 milliseconds", result.output());
    }

    /** A command that failed keeps its exit code and the tail of what it said, however long its log. */
    @Test
    void aFailureWithALongLogKeepsItsCode() {
        var result = HostCommands.SYSTEM.run(Duration.ofSeconds(30), List.of("sh", "-c",
                "head -c " + (SystemHostCommands.OUTPUT_LIMIT + 1) + " /dev/zero | tr '\\0' x; echo; echo the reason; exit 4"));
        assertEquals(4, result.exit());
        assertTrue(result.output().endsWith("the reason\n"), "keeps the tail");
    }

    /** It exits, but a child it started in the background still holds the output pipe open. */
    @Test
    void aDaemonLeftHoldingTheOutputDoesNotHoldTheCaller() {
        var start = System.nanoTime();
        var result = HostCommands.SYSTEM.run(Duration.ofSeconds(1), List.of("sh", "-c", "sleep 30 & echo started"));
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
