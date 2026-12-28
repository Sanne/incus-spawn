package dev.incusspawn;

import io.hyperfoil.tools.jjq.yaml.JqYaml;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * CI rides out another service's outage in one place, {@code .github/scripts/net-retry.sh}, whose
 * one list says which messages are an outage (#3795). GitHub answered CI's github.com downloads
 * with 503s and 504s, and let them time out, for most of an hour (#2042): the gitleaks install, isx's base-image download (after isx's own retries
 * ran out) and host-distro's HTTPS reachability check all failed with no change to blame.
 * Fedora's mirror list gave dnf no usable URL (#3652). Nothing is weakened: a command is run again
 * only when an outage is the error that ended it, and the reachability check still needs a reply,
 * from github.com or a host on another network.
 */
class NetRetryScriptTest {

    private static final Path SCRIPT = Path.of("../.github/scripts/net-retry.sh").toAbsolutePath();
    private static final Path WORKFLOWS = Path.of("../.github/workflows");
    /** What DownloadCache says once its own retries of a transient failure ran out. */
    private static final String EXHAUSTED = "Error: Build failed for tpl-minimal: Failed to download base image from "
            + "https://github.com/x/y.tar.xz: Download failed: HTTP 504 from github.com for "
            + "https://github.com/x/y.tar.xz (after 5 attempts)";
    /** What dnf ends with when no URL of a repository's metalink served its metadata. */
    private static final String NO_MIRROR = "Failed to download metadata (metalink: "
            + "\"https://mirrors.fedoraproject.org/metalink?repo=updates-released-f45&arch=x86_64\") "
            + "for repository \"updates\": Usable URL not found";
    private static final Pattern RAW_BUILD = Pattern.compile("(?<!retry_download_outage )isx build tpl-");

    @TempDir
    Path dir;

    @Test
    void aBuildWhoseDownloadRetriesRanOutRunsAgain() throws Exception {
        var command = fakeCommand(2, EXHAUSTED);
        var result = shell("retry_download_outage " + command);
        assertEquals(0, result.exitCode, result.output);
        assertEquals("3", Files.readString(dir.resolve("runs")).strip(), result.output);
        assertTrue(result.output.contains("running '" + command + "' again in 60s"), result.output);
    }

    @Test
    void anOutageOutlastingEveryRerunFailsWithTheBuildsStatus() throws Exception {
        var result = shell("retry_download_outage " + fakeCommand(99, EXHAUSTED));
        assertEquals(7, result.exitCode, result.output);
        assertEquals("4", Files.readString(dir.resolve("runs")).strip(), result.output);
        assertEquals(List.of("60", "120", "240"), pauses(), result.output);
        assertTrue(result.output.contains("the download failed again after 3 reruns"), result.output);
    }

    @Test
    void aDnfWithoutAUsableMirrorRunsAgain() throws Exception {
        var result = shell("retry_download_outage " + fakeCommand(2, NO_MIRROR));
        assertEquals(0, result.exitCode, result.output);
        assertEquals(List.of("10", "30"), pauses(), result.output);
    }

    @Test
    void aDnfFailingForAnotherReasonIsNotRetried() throws Exception {
        var result = shell("retry_download_outage " + fakeCommand(99, "No match for argument: nodejs"));
        assertEquals(7, result.exitCode, result.output);
        assertEquals(List.of(), pauses(), result.output);
    }

    @Test
    void eachOutageHasItsOwnReruns() throws Exception {
        // GitHub comes back on the build's last rerun for it, which then meets Fedora's outage
        var command = fakeCommand(5, EXHAUSTED);
        Files.writeString(Path.of(command), Files.readString(Path.of(command)).replace("echo '" + EXHAUSTED + "'",
                "[ \"$runs\" -gt 3 ] && echo '" + NO_MIRROR + "' || echo '" + EXHAUSTED + "'"));
        var result = shell("retry_download_outage " + command);
        assertEquals(0, result.exitCode, result.output);
        assertEquals(List.of("60", "120", "240", "10", "30"), pauses(), result.output);
    }

    @Test
    void aBuildThatAnOutageOfDnfEndedRunsAgain() throws Exception {
        // isx prints its diagnostics after the error, so the error is not the last line
        var result = shell("retry_download_outage " + fakeCommand(1,
                "Error: Build failed for tpl-minimal: Failed to install base packages: " + NO_MIRROR
                        + "\n⚠ The failure report is in /home/x/tpl-minimal.log."));
        assertEquals(0, result.exitCode, result.output);
        assertEquals(List.of("10"), pauses(), result.output);
    }

    @Test
    void aBuildWhoseToolRanADnfThatAnOutageEndedRunsAgain() throws Exception {
        // The docker tool installs its packages in a run: step, whose failure the error names by exit code alone
        var result = shell("retry_download_outage " + fakeCommand(1,
                "  ⚠ The failed command printed:\n    Updating and loading repositories:\n    " + NO_MIRROR
                        + "\n\nError: Build failed for tpl-test-docker: Failed to run setup for docker (exit code 1)"
                        + "\n⚠ The failure report is in /home/x/tpl-test-docker.log."));
        assertEquals(0, result.exitCode, result.output);
        assertEquals(List.of("10"), pauses(), result.output);
    }

    @Test
    void anOutageAToolsCommandWentOnAfterIsNotWhyItFailed() throws Exception {
        var result = shell("retry_download_outage " + fakeCommand(99,
                "  ⚠ The failed command printed:\n    " + NO_MIRROR + "\n    groupadd: group exists"
                        + "\n\nError: Build failed for tpl-test-docker: Failed to run setup for docker (exit code 9)"));
        assertEquals(7, result.exitCode, result.output);
        assertEquals(List.of(), pauses(), result.output);
    }

    @Test
    void anOutageABuildWentOnAfterIsNotWhyItFailed() throws Exception {
        // The build of #3640 went on without the optional libeatmydata, and could have failed later
        var result = shell("retry_download_outage " + fakeCommand(99,
                "Package installs flush to disk as usual: libeatmydata could not be installed (" + NO_MIRROR + ").\n"
                        + "Error: Build failed for tpl-minimal: Failed to install base packages: No match for argument: x"));
        assertEquals(7, result.exitCode, result.output);
        assertEquals(List.of(), pauses(), result.output);
    }

    @Test
    void anyOtherFailureIsNotRetried() throws Exception {
        // isx's message for a checksum mismatch: retrying could not change it, and must not hide it
        var result = shell("retry_download_outage " + fakeCommand(99,
                "Download failed: SHA-256 mismatch for https://github.com/x/y.tar.xz"));
        assertEquals(7, result.exitCode, result.output);
        assertEquals("1", Files.readString(dir.resolve("runs")).strip(), result.output);
    }

    @Test
    void theRetriedMessageIsTheOneDownloadCacheWrites() throws IOException {
        var cache = Files.readString(Path.of("../common/src/main/java/dev/incusspawn/tool/DownloadCache.java"));
        assertTrue(cache.contains("var message = \"Download failed: \""), "DownloadCache's exhausted() message moved");
        assertTrue(cache.contains("message += \" (after \" + failures.size() + \" attempts)\""),
                "DownloadCache's exhausted() message moved");
        // Without it the script reads the build's last line instead, which is not its error
        var build = Files.readString(Path.of("src/main/java/dev/incusspawn/command/BuildCommand.java"));
        assertTrue(build.contains("\"Build failed for \" + "), "a failed build's error line is worded differently");
        var container = Files.readString(Path.of("../common/src/main/java/dev/incusspawn/incus/Container.java"));
        assertTrue(container.contains("literal(\"The failed command printed:\"), result.failure("),
                "the title over a failed command's output is worded differently");
    }

    @Test
    void githubDownMeansAnotherHostIsAsked() throws Exception {
        var result = probe(Map.of("https://github.com/", "000", "https://other.example/", "200"));
        assertEquals(0, result.exitCode, result.output);
        assertTrue(result.output.contains("https://github.com/ did not reply but https://other.example/ did"), result.output);
    }

    @Test
    void anyStatusIsAReply() throws Exception {
        var result = probe(Map.of("https://github.com/", "504", "https://other.example/", "000"));
        assertEquals(0, result.exitCode, result.output);
        assertFalse(result.output.contains("did not reply"), result.output);
    }

    @Test
    void noReplyFromAnyHostInAnyRoundFails() throws Exception {
        var result = probe(Map.of("https://github.com/", "000", "https://other.example/", "000"));
        assertEquals(1, result.exitCode, result.output);
        assertTrue(result.output.contains("the host does not pass HTTPS replies"), result.output);
        // One ask per host per round: NET_RETRY_PROBE_PAUSES holds two pauses, so three rounds
        assertEquals(6, Files.readAllLines(dir.resolve("asked")).size(), result.output);
    }

    @Test
    void aCachedFileThatMatchesItsPinNeedsNoRequest() throws Exception {
        Files.writeString(dir.resolve("file"), "published");
        var result = fetchPinned("unreachable", 28);
        assertEquals(0, result.exitCode, result.output);
        assertFalse(Files.exists(dir.resolve("asked")), "it was downloaded again:\n" + result.output);
        assertEquals("published", Files.readString(dir.resolve("file")));
    }

    @Test
    void aCachedFileThatDoesNotMatchItsPinIsDownloadedAgain() throws Exception {
        Files.writeString(dir.resolve("file"), "damaged");
        var result = fetchPinned("published", 0);
        assertEquals(0, result.exitCode, result.output);
        assertEquals("published", Files.readString(dir.resolve("file")));
    }

    @Test
    void aDownloadThatDoesNotMatchItsPinIsNeverKept() throws Exception {
        var result = fetchPinned("tampered", 0);
        assertEquals(1, result.exitCode, result.output);
        // CI caches the file by this name, so nothing unchecked may be left under it
        assertFalse(Files.exists(dir.resolve("file")), result.output);
    }

    @Test
    void aFailedDownloadFailsTheStep() throws Exception {
        var result = fetchPinned("partial", 22);
        assertEquals(22, result.exitCode, result.output);
        assertFalse(Files.exists(dir.resolve("file")), result.output);
    }

    @Test
    void ciDownloadsGoThroughTheRetries() throws IOException {
        var gitleaks = JqYaml.parse(Files.readString(WORKFLOWS.resolve("gitleaks.yml")));
        var install = gitleaks.path("jobs").path("allowlist-test").path("steps").asList().stream()
                .filter(s -> s.pathText("name", "").startsWith("Install gitleaks")).findFirst().orElseThrow()
                .pathText("run", "");
        assertTrue(install.contains(".github/scripts/net-retry.sh fetch_pinned "), install);

        var integration = Files.readString(WORKFLOWS.resolve("test-integration.yml"));
        assertFalse(RAW_BUILD.matcher(integration).find(), "a template build in test-integration.yml bypasses the retry");
        assertTrue(integration.contains(".github/scripts/test-host-distro.sh .github/scripts/net-retry.sh"),
                "host-distro must push net-retry.sh beside test-host-distro.sh");

        var hostDistro = Files.readString(Path.of("../.github/scripts/test-host-distro.sh"));
        assertTrue(hostDistro.contains("source \"$HERE/net-retry.sh\""), "test-host-distro.sh must source net-retry.sh");
        assertTrue(hostDistro.contains("retry_download_outage isx build tpl-minimal"), hostDistro);
        assertTrue(hostDistro.contains("https_reply_from_any https://github.com/"), hostDistro);

        for (var script : List.of("../appliance/test-macos-role.sh", "../.github/scripts/test-token-rotation.sh")) {
            assertFalse(RAW_BUILD.matcher(Files.readString(Path.of(script))).find(),
                    script + " builds a template without the retry");
        }
    }

    /** A command that fails {@code failures} times with {@code message}, then succeeds; it counts its runs. */
    private String fakeCommand(int failures, String message) throws IOException {
        var command = dir.resolve("fake-build");
        Files.writeString(command, """
                #!/bin/bash
                runs=$(( $(cat "%1$s/runs" 2>/dev/null || echo 0) + 1 ))
                echo "$runs" > "%1$s/runs"
                [ "$runs" -gt %2$d ] && { echo built; exit 0; }
                echo '%3$s' >&2
                exit 7
                """.formatted(dir, failures, message));
        command.toFile().setExecutable(true);
        return command.toString();
    }

    /** {@code https_reply_from_any} against a curl that answers each URL with the given status. */
    private Result probe(Map<String, String> statuses) throws Exception {
        var bin = Files.createDirectories(dir.resolve("bin"));
        var cases = new StringBuilder();
        statuses.forEach((url, code) -> cases.append("    '").append(url).append("') code=").append(code).append(" ;;\n"));
        Files.writeString(bin.resolve("curl"), """
                #!/bin/bash
                url=${@: -1}
                echo "$url" >> "%s/asked"
                case "$url" in
                %s    *) code=000 ;;
                esac
                printf '%%s' "$code"
                [ "$code" != 000 ] || { echo "curl: (28) Connection timed out" >&2; exit 28; }
                """.formatted(dir, cases));
        bin.resolve("curl").toFile().setExecutable(true);
        return shell("PATH=\"" + bin + ":$PATH\" https_reply_from_any https://github.com/ https://other.example/");
    }

    /** {@code fetch_pinned} of a file whose pin is of "published", with a curl that writes {@code body} and exits with {@code status}. */
    private Result fetchPinned(String body, int status) throws Exception {
        var bin = Files.createDirectories(dir.resolve("bin"));
        Files.writeString(bin.resolve("curl"), """
                #!/bin/bash
                echo "$*" >> "%s/asked"
                while [ $# -gt 0 ]; do [ "$1" = -o ] && file=$2; shift; done
                printf '%%s' '%s' > "$file"
                exit %d
                """.formatted(dir, body, status));
        bin.resolve("curl").toFile().setExecutable(true);
        var pin = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest("published".getBytes(StandardCharsets.UTF_8)));
        return shell("PATH=\"" + bin + ":$PATH\"; fetch_pinned https://github.com/x/y.tar.gz " + pin + " " + dir.resolve("file"));
    }

    /** The pauses the script asked for, in seconds; it is given a {@code sleep} that only records them. */
    private List<String> pauses() throws IOException {
        var pauses = dir.resolve("pauses");
        return Files.exists(pauses) ? Files.readAllLines(pauses) : List.of();
    }

    private Result shell(String command) throws Exception {
        var builder = new ProcessBuilder("bash", "--norc", "--noprofile", "-c",
                "set -euo pipefail; source \"$1\"; pauses_file=$2; sleep() { echo \"$1\" >> \"$pauses_file\"; }; " + command,
                "test", SCRIPT.toString(), dir.resolve("pauses").toString())
                .redirectErrorStream(true);
        builder.environment().put("NET_RETRY_PROBE_PAUSES", "0 0");
        var process = builder.start();
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "the script hung:\n" + output);
        return new Result(process.exitValue(), output);
    }

    private record Result(int exitCode, String output) {}
}
