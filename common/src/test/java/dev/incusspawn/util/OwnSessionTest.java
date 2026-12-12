package dev.incusspawn.util;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * macOS's perl one-liner, checked on Linux too, where {@link OwnSession} picks setsid; and the
 * processes it starts for isx to wait on, stopped when isx exits (#1425). The chosen wrapper is
 * checked by {@code VmOwnSessionTest}.
 */
class OwnSessionTest {

    @Test
    void perlStartsTheCommandAsTheLeaderOfItsOwnSession() throws Exception {
        SessionProbe.assumePerl();
        var printed = run(OwnSession.viaPerl(SessionProbe.SH));
        assertTrue(SessionProbe.leadsItsGroup(printed), "still in the caller's process group: " + printed);
    }

    /** Arguments carry spaces, commas, equals signs, dashes and quotes: neither wrapper may reinterpret one. */
    @Test
    void everyArgumentIsPassedAsItWas() throws Exception {
        var args = List.of("--kernel-cmdline", "console=hvc0 root=/dev/vda", "--device", "x,y=$z", "-e", "a'b\"c", "");
        var cmd = new ArrayList<>(List.of("printf", "%s\\n"));
        cmd.addAll(args);

        SessionProbe.assumeSession();
        assertEquals(String.join("\n", args) + "\n", run(OwnSession.command(cmd)));
        SessionProbe.assumePerl();
        assertEquals(String.join("\n", args) + "\n", run(OwnSession.viaPerl(cmd)));
    }

    /** The one-liner starts without the user's perl settings, and the command it execs gets them back. */
    @Test
    void perlSettingsSkipTheWrapperAndReachTheCommand() throws Exception {
        SessionProbe.assumePerl();
        var builder = new ProcessBuilder("sh", "-c", "echo \"$PERL5OPT|$PERL5LIB|${ISX_HELD_PERL5OPT-unset}\"")
                .redirectErrorStream(true);
        builder.environment().put("PERL5OPT", "-MNo::Such::Module");
        builder.environment().put("PERL5LIB", "/no/such/lib");
        var process = OwnSession.applyViaPerl(builder).start();
        var printed = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), printed);
        assertEquals("-MNo::Such::Module|/no/such/lib|unset\n", printed);
    }

    private static String run(List<String> cmd) throws Exception {
        var process = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        var printed = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor(), printed);
        return printed;
    }

    /** Out of the terminal's process group, the Ctrl+C that ends isx no longer stops it: isx does. */
    @Test
    void whatItStartsIsStoppedWhenIsxExits() throws Exception {
        SessionProbe.assumeSession();
        var process = OwnSession.start(new ProcessBuilder("sh", "-c", "sleep 600 & wait"));
        try {
            ProcessHandle helper = dev.incusspawn.util.Eventually.poll("the helper to start", java.time.Duration.ofSeconds(5),
                    () -> process.descendants().findFirst().orElse(null));
            assertNotNull(helper, "the helper started");

            OwnSession.stopRunning();

            assertFalse(process.isAlive(), "the process survived");
            assertFalse(helper.isAlive(), "the process it started survived");
        } finally {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }
    }

    /** A shell that starts another command when it gets the SIGTERM: the SIGKILL pass reaches that one too. */
    @Test
    void whatItStartsDuringTheGraceIsStoppedToo(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var pidFile = dir.resolve("pid");
        // The shell's child ignores SIGTERM, so the shell's wait ends only by the shell's own SIGTERM, which runs the trap.
        // Were the child to die of its own SIGTERM first, the shell could leave its wait and exit before its SIGTERM came (#3033).
        var process = new ProcessBuilder("sh", "-c",
                "trap 'sleep 60 & echo $! > \"" + pidFile + "\"; wait' TERM; (trap '' TERM; echo ready; exec sleep 60) & wait").start();
        try {
            assertEquals("ready", new java.io.BufferedReader(new java.io.InputStreamReader(process.getInputStream())).readLine());
            OwnSession.stop(List.of(process));
            assertFalse(process.isAlive(), "the shell survived");
            long pid = Long.parseLong(java.nio.file.Files.readString(pidFile).strip());
            assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "what the trap started survived");
        } finally {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }
    }

    /** A tree listed before its root was stopped still stops the children the root left when it exited. */
    @Test
    void aTreeListedFirstStopsWhatItsExitedRootLeft() throws Exception {
        var root = new ProcessBuilder("sh", "-c", "sleep 600 & echo $!; wait").redirectErrorStream(true).start();
        var child = ProcessHandle.of(Long.parseLong(new java.io.BufferedReader(
                new java.io.InputStreamReader(root.getInputStream())).readLine().strip())).orElseThrow();
        try {
            var tree = OwnSession.tree(List.of(root.toHandle()));
            root.destroy(); // the shell exits on its SIGTERM; its sleep is no longer its descendant
            assertTrue(root.waitFor(10, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(child.isAlive(), "the root's SIGTERM alone leaves its child running");
            tree.terminate().finish(java.time.Duration.ofSeconds(2));
            assertFalse(child.isAlive(), "the tree listed first stops it");
        } finally {
            child.destroyForcibly();
            root.destroyForcibly();
        }
    }
}
