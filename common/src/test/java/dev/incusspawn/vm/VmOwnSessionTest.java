package dev.incusspawn.vm;

import dev.incusspawn.util.OwnSession;
import dev.incusspawn.util.SessionProbe;
import dev.incusspawn.util.Subprocess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The VM is started as the leader of a session of its own, so that it outlives the command, the
 * terminal and the launchd job that started it (#971). A session leader is also the leader of
 * its process group, which is what {@code ps} can show on both Linux and macOS.
 */
class VmOwnSessionTest {

    @Test
    void theVmProcessLeadsItsOwnSessionUnderThePidTheCallerGot() throws Exception {
        SessionProbe.assumeSession();

        var process = new ProcessBuilder(OwnSession.command(List.of("sleep", "30"))).start();
        try {
            // The wrapper execs the command in its own place; wait for that to have happened.
            dev.incusspawn.util.Eventually.holdsWithin(java.time.Duration.ofSeconds(5),
                    () -> SessionProbe.look(process.pid()).command().endsWith("sleep"));
            var seen = SessionProbe.look(process.pid());
            assertTrue(seen.command().endsWith("sleep"), "the pid must be the command's own: " + seen);
            assertEquals(String.valueOf(process.pid()), seen.processGroup(),
                    "still in the process group of whoever started it, which takes it down with them");
        } finally {
            process.destroyForcibly();
        }
    }

    /** Before the exec the pid is the wrapper's, which {@code isRunning()} would take for a stale pid file. */
    @Test
    void thePidIsOnlyUsedOnceItIsTheCommandItself() throws Exception {
        SessionProbe.assumeSession();

        try (var process = Subprocess.launch(List.of("sleep", "30")).noInput().discard().ownSession().start()) {
            VmManager.awaitExec(process, "sleep");
            assertTrue(process.handle().info().command().orElse("").endsWith("sleep"), process.handle().info().toString());
        }
    }

    /** {@code ProcessBuilder} no longer sees a command that cannot be executed; the wrapper exits instead. */
    @Test
    void aCommandThatCannotBeExecutedIsReported() throws Exception {
        SessionProbe.assumeSession();

        try (var process = Subprocess.launch(List.of("/nonexistent/isx-vm")).noInput().discard().ownSession().start()) {
            var failure = assertThrows(java.io.IOException.class, () -> VmManager.awaitExec(process, "isx-vm"));
            assertTrue(failure.getMessage().startsWith("isx-vm could not be started"), failure.getMessage());
        }
    }

    /** {@code launchInOwnSession}, which starts the launcher, leaves the hypervisor leading its own session (#993). */
    @Test
    void theHypervisorIsStartedInASessionOfItsOwn(@TempDir Path dir) throws Exception {
        SessionProbe.assumeSession();
        var pidFile = dir.resolve("vm.pid");
        // By its real path, which is what the process reports: sleep may be a multicall binary's link.
        // /bin, not /usr/bin: macOS has it only there.
        var sleep = Path.of("/bin/sleep").toRealPath();
        var program = sleep.getFileName().toString();

        long pid = VmManager.launchInOwnSession(List.of(sleep.toString(), "30"), program, dir.resolve("vm.log"), pidFile);
        var process = ProcessHandle.of(pid).orElseThrow(() -> new AssertionError("the hypervisor must outlive the call that started it"));
        try {
            var seen = SessionProbe.look(pid);
            assertTrue(seen.command().endsWith(program), "the recorded pid must be the hypervisor's own: " + seen);
            assertEquals(String.valueOf(pid), seen.processGroup(),
                    "still in the process group of whoever started it, which takes it down with them");
            assertEquals(String.valueOf(pid), Files.readString(pidFile));
        } finally {
            process.destroyForcibly();
        }
    }
}
