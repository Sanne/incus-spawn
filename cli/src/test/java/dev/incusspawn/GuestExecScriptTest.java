package dev.incusspawn;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Moments after a container started, incusd ended an exec with exit 255 because it could not attach
 * to the guest, so the command never ran, and host-distro's proxy-only phase failed with no change
 * to blame (#2084). Incus 7.8 added a second message, for an attach that stalls (#3849).
 * {@code .github/scripts/guest-exec.sh} runs such an exec again, and only such an exec: a
 * command's own failure, which the no-egress checks rely on, is returned at once.
 */
class GuestExecScriptTest {

    private static final Path SCRIPTS = Path.of("../.github/scripts").toAbsolutePath();
    private static final String NO_ATTACH = "Error: Failed to retrieve PID of executing child process";
    private static final Pattern RAW_EXEC = Pattern.compile("\\bincus exec\\b");
    private static final Pattern CURL_FAILS_IN_GUEST =
            Pattern.compile("(?ms)^curl_fails_in_guest\\(\\) \\{$.*?^}$");
    private static final Pattern BOUNDED = Pattern.compile("(?m)^bounded \\d+s: (.*)$");
    private static final Pattern SHUTDOWN_OR_DUMP =
            Pattern.compile("(?ms)^shutdown_or_dump\\(\\) \\{$.*?^}$");

    @TempDir
    Path dir;

    @ParameterizedTest
    @ValueSource(strings = {NO_ATTACH, "Error: Timed out attaching to the instance"})
    void anExecIncusCouldNotAttachRunsAgain(String message) throws Exception {
        var result = guestExec(2, message, 255);
        assertEquals(0, result.exitCode, result.output);
        assertEquals("3", runs(), result.output);
        assertTrue(result.output.contains("ran in the guest"), result.output);
        assertTrue(result.output.contains("Incus could not attach to box; trying again"), result.output);
    }

    @Test
    void anExecNeverAttachingFailsAsIncusDid() throws Exception {
        var result = guestExec(99, NO_ATTACH, 255);
        assertEquals(255, result.exitCode, result.output);
        // The first try and one per pause: GUEST_EXEC_PAUSES holds three
        assertEquals("4", runs(), result.output);
        assertTrue(result.output.contains(NO_ATTACH), "Incus's error must still be shown:\n" + result.output);
    }

    @Test
    void theCommandsOwnFailureIsNotRetried() throws Exception {
        // curl finding no route: the answer a no-egress check is asking for
        var result = guestExec(99, "curl: (7) Failed to connect to 1.1.1.1 port 80", 7);
        assertEquals(7, result.exitCode, result.output);
        assertEquals("1", runs(), result.output);
        assertTrue(result.output.contains("curl: (7)"), result.output);
    }

    @Test
    void anotherIncusErrorIsNotRetried() throws Exception {
        var result = guestExec(99, "Error: Instance is not running", 255);
        assertEquals(255, result.exitCode, result.output);
        assertEquals("1", runs(), result.output);
    }

    @Test
    void theHostDistroScriptsExecOnlyThroughIt() throws IOException {
        var proxyOnly = Files.readString(SCRIPTS.resolve("test-proxy-only.sh"));
        assertTrue(proxyOnly.contains("source \"$HERE/guest-exec.sh\""), "test-proxy-only.sh must source guest-exec.sh");
        assertFalse(RAW_EXEC.matcher(proxyOnly).find(), "an exec in test-proxy-only.sh bypasses guest_exec");
        // Negated, an exec Incus could not run at all (exit 255) would pass as blocked egress
        assertFalse(proxyOnly.contains("! guest_exec"), "a no-egress check must go through curl_fails_in_guest");

        // host-distro's instance phase execs into a branch moments after it started, too
        var hostDistro = Files.readString(SCRIPTS.resolve("test-host-distro.sh"));
        assertTrue(hostDistro.contains("source \"$HERE/guest-exec.sh\""), "test-host-distro.sh must source guest-exec.sh");
        assertFalse(RAW_EXEC.matcher(hostDistro).find(), "an exec in test-host-distro.sh bypasses guest_exec");

        var integration = Files.readString(Path.of("../.github/workflows/test-integration.yml"));
        assertTrue(integration.contains(".github/scripts/test-proxy-only.sh .github/scripts/guest-exec.sh"),
                "host-distro must push guest-exec.sh beside test-proxy-only.sh");
    }

    @Test
    void aNoEgressCheckPassesOnlyOnCurlNotConnecting() throws Exception {
        // Could not resolve, connect or finish: the answers the check is asking for
        for (int status : new int[] {6, 7, 28, 35, 45, 56}) {
            var result = curlFailsInGuest(status);
            assertEquals(0, result.exitCode, "exit " + status + " failed as egress:\n" + result.output);
        }
        // Incus could not reach the instance, Incus could not run the command, no curl in the guest
        for (int status : new int[] {1, 255, 127}) {
            var result = curlFailsInGuest(status);
            assertEquals(1, result.exitCode, "exit " + status + " passed as blocked egress:\n" + result.output);
            assertTrue(result.output.contains("curl in box exited " + status), result.output);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"restart", "stop"})
    void aShutdownThatHangsFailsAndShowsTheGuest(String action) throws Exception {
        // #3103: a guest's shutdown hung, and the instance was deleted before anything showed why
        var result = shutdownOrDump(action, """
                #!/bin/bash
                case "$1" in
                    restart|stop) [ "$2 $3" = "--timeout 180" ] || { echo "unbounded: $*" >&2; exit 2; }
                             echo 'Error: Failed shutting down instance, status is "Running"' >&2; exit 1 ;;
                    console) echo "console: A stop job is running for hung.service"; exit 124 ;;
                    exec) echo "in guest: $*" ;;
                    *) echo "ran: incus $*" ;;
                esac
                """);
        assertEquals(1, result.exitCode, result.output);
        assertTrue(result.output.contains("box did not " + action), result.output);
        assertTrue(result.output.contains("A stop job is running for hung.service"), result.output);
        assertTrue(result.output.contains("in guest: exec box -- systemctl list-jobs"), result.output);
        assertTrue(result.output.contains("ran: incus info --show-log box"), result.output);
        assertTrue(result.output.contains("ran: incus info box"), result.output);
        assertTrue(result.output.contains("in guest: exec box -- ps"), result.output);
        // A source that hit its bound says so, rather than reading as one that found nothing
        assertTrue(result.output.contains("(exit 124)"), result.output);
        // Each source of the dump is bounded, so a hung read cannot stretch the failure
        for (var source : new String[] {"incus info box", "incus info --show-log box",
                "incus console --show-log box", "guest-exec.sh box -- systemctl list-jobs",
                "guest-exec.sh box -- ps"}) {
            assertTrue(BOUNDED.matcher(result.output).results().anyMatch(m -> m.group(1).contains(source)),
                    source + " ran without a bound:\n" + result.output);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"restart", "stop"})
    void aShutdownThatWorksShowsNothing(String action) throws Exception {
        var result = shutdownOrDump(action, "#!/bin/bash\n[ \"$*\" = \"" + action
                + " --timeout 180 box\" ] || { echo \"unexpected: $*\"; exit 2; }\n");
        assertEquals(0, result.exitCode, result.output);
        assertEquals("", result.output.strip());
    }

    /** test-proxy-only.sh's shutdown_or_dump of an instance named box, against the given incus. */
    private Result shutdownOrDump(String action, String incus) throws Exception {
        var script = Files.readString(SCRIPTS.resolve("test-proxy-only.sh"));
        var function = SHUTDOWN_OR_DUMP.matcher(script);
        assertTrue(function.find(), "test-proxy-only.sh must define shutdown_or_dump");
        // macOS has no timeout(1); the script runs only on Linux hosts, so a stand-in says which
        // command it bounds and runs it
        var bin = Files.createDirectories(dir.resolve("bin"));
        Files.writeString(bin.resolve("timeout"), "#!/bin/bash\necho \"bounded $1s: ${*:2}\" >&2\nshift\nexec \"$@\"\n");
        bin.resolve("timeout").toFile().setExecutable(true);
        return run(incus, "HERE=\"" + SCRIPTS + "\"\n" + function.group() + "\nshutdown_or_dump " + action + " box");
    }

    /** test-proxy-only.sh's curl_fails_in_guest, against an incus whose exec exits with the status. */
    private Result curlFailsInGuest(int status) throws Exception {
        var script = Files.readString(SCRIPTS.resolve("test-proxy-only.sh"));
        var function = CURL_FAILS_IN_GUEST.matcher(script);
        assertTrue(function.find(), "test-proxy-only.sh must define curl_fails_in_guest");
        return run("""
                #!/bin/bash
                [ "$1 $2 $3" = "exec box --" ] || { echo "unexpected: $*" >&2; exit 2; }
                exit %d
                """.formatted(status), function.group() + "\ncurl_fails_in_guest box -- curl http://1.1.1.1/");
    }

    @Test
    void theCommandGetsNoStdin() throws Exception {
        // A retry would run the command again on input the first try already read
        var result = run("""
                #!/bin/bash
                if IFS= read -r line; then echo "read: $line"; else echo "no stdin"; fi
                """, "echo piped | guest_exec box -- true");
        assertEquals(0, result.exitCode, result.output);
        assertTrue(result.output.contains("no stdin"), result.output);
    }

    /** guest_exec against an incus whose exec fails {@code failures} times with the message and status. */
    private Result guestExec(int failures, String message, int status) throws Exception {
        return run("""
                #!/bin/bash
                [ "$1 $2 $3" = "exec box --" ] || { echo "unexpected: $*" >&2; exit 2; }
                runs=$(( $(cat "%1$s/runs" 2>/dev/null || echo 0) + 1 ))
                echo "$runs" > "%1$s/runs"
                [ "$runs" -gt %2$d ] && { echo "ran in the guest"; exit 0; }
                echo '%3$s' >&2
                exit %4$d
                """.formatted(dir, failures, message, status), "guest_exec box -- true");
    }

    /** The commands, with guest-exec.sh sourced, against the given stand-in for incus. */
    private Result run(String incus, String commands) throws Exception {
        var bin = Files.createDirectories(dir.resolve("bin"));
        Files.writeString(bin.resolve("incus"), incus);
        bin.resolve("incus").toFile().setExecutable(true);
        // No sudo: the forkexec log is best effort and must not hold up a try
        Files.writeString(bin.resolve("sudo"), "#!/bin/bash\nexit 1\n");
        bin.resolve("sudo").toFile().setExecutable(true);

        var builder = new ProcessBuilder("bash", "--norc", "--noprofile", "-c",
                "set -euo pipefail; source \"$1\"; PATH=\"$2:$PATH\"; " + commands,
                "test", SCRIPTS.resolve("guest-exec.sh").toString(), bin.toString())
                .redirectErrorStream(true)
                // To a file, so a script that hangs cannot hold the read past the bound below
                .redirectOutput(dir.resolve("output").toFile());
        builder.environment().put("GUEST_EXEC_PAUSES", "0 0 0");
        var process = builder.start();
        boolean exited = process.waitFor(30, TimeUnit.SECONDS);
        if (!exited) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }
        var output = new String(Files.readAllBytes(dir.resolve("output")), StandardCharsets.UTF_8);
        assertTrue(exited, "the script hung:\n" + output);
        return new Result(process.exitValue(), output);
    }

    private String runs() throws IOException {
        return Files.readString(dir.resolve("runs")).strip();
    }

    private record Result(int exitCode, String output) {}
}
