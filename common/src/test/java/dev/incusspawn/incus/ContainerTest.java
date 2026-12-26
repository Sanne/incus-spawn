package dev.incusspawn.incus;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.Map;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ContainerTest {

    private static final IncusClient.ExecResult OK = new IncusClient.ExecResult(0, "", "");

    /** Return the `sh -c` script Container handed to the client. */
    private static String scriptFor(IncusClient incus) {
        var captor = ArgumentCaptor.forClass(String.class);
        verify(incus).shellExec(eq("test"), eq("sh"), eq("-c"), captor.capture());
        return captor.getValue();
    }

    private static IncusClient mockClient() {
        var incus = mock(IncusClient.class);
        when(incus.shellExec(eq("test"), eq("sh"), eq("-c"), anyString())).thenReturn(OK);
        return incus;
    }

    /** The body sits between the first newline and the final delimiter line. */
    private static String bodyOf(String script) {
        var start = script.indexOf('\n') + 1;
        var lastNewline = script.lastIndexOf('\n');
        return script.substring(start, lastNewline);
    }

    @Test
    void ordinaryContentUsesThePlainMarker() {
        var incus = mockClient();
        Container.forBuildSteps(incus, "test").writeFile("/etc/thing.conf", "key = value");

        var script = scriptFor(incus);
        assertTrue(script.contains("<< 'INCUS_EOF'\n"));
        assertTrue(script.endsWith("\nINCUS_EOF"));
        assertEquals("key = value", bodyOf(script));
    }

    @Test
    void contentContainingTheMarkerIsWrittenVerbatim() {
        // Content reaching writeFile is often user-authored (tool files:, template env,
        // skills, agent notes). A fixed delimiter would let the content close the
        // heredoc early, truncating the file and running the rest as shell.
        var incus = mockClient();
        var content = "before\nINCUS_EOF\nafter";
        Container.forBuildSteps(incus, "test").writeFile("/etc/thing.conf", content);

        var script = scriptFor(incus);
        assertTrue(script.contains("<< 'INCUS_EOF_'\n"), "delimiter should be extended");
        assertEquals(content, bodyOf(script), "content must survive byte-for-byte");
    }

    @Test
    void markerIsExtendedUntilItIsUnambiguous() {
        var incus = mockClient();
        var content = "a\nINCUS_EOF\nb\nINCUS_EOF_\nc";
        Container.forBuildSteps(incus, "test").writeFile("/etc/thing.conf", content);

        var script = scriptFor(incus);
        assertTrue(script.contains("<< 'INCUS_EOF__'\n"));
        assertEquals(content, bodyOf(script));
    }

    @Test
    void markerMentionedInlineDoesNotTriggerExtension() {
        // Only a line equal to the delimiter closes a heredoc.
        var incus = mockClient();
        Container.forBuildSteps(incus, "test").writeFile("/etc/thing.conf", "the marker is INCUS_EOF here");

        var script = scriptFor(incus);
        assertTrue(script.contains("<< 'INCUS_EOF'\n"));
        assertEquals("the marker is INCUS_EOF here", bodyOf(script));
    }

    @Test
    void heredocDeliversContentVerbatimToARealShell() throws Exception {
        // The post-start setup script feeds SSH keys and terminfo through this, so check what a
        // shell actually receives rather than the text alone.
        var content = "plain\nINCUS_EOF\n$HOME `id` \\E[m 'quoted' \"double\"\n\tindented";
        var process = new ProcessBuilder("sh", "-c", Container.heredoc("cat", content)).start();
        var output = new String(process.getInputStream().readAllBytes());
        assertEquals(0, process.waitFor());
        assertEquals(content + "\n", output);
    }

    @Test
    void readIfPresentTellsAMissingFileFromAnUnreadableOneInARealShell() throws Exception {
        // Callers skip on ABSENT and warn or fail on any other non-zero exit, so check the exits a
        // shell really gives: a file's content, nothing there, a dangling link, and a directory.
        var dir = java.nio.file.Files.createTempDirectory("read-if-present");
        try {
            var file = java.nio.file.Files.writeString(dir.resolve("a file"), "{\"x\": 1}\n");
            var dangling = java.nio.file.Files.createSymbolicLink(dir.resolve("dangling"), dir.resolve("gone"));
            assertEquals(0, readIfPresent(file.toString()).exitCode());
            assertEquals("{\"x\": 1}\n", readIfPresent(file.toString()).stdout().forParsing());
            assertEquals(Container.ABSENT, readIfPresent(dir.resolve("missing").toString()).exitCode());
            assertEquals(Container.ABSENT, readIfPresent(dangling.toString()).exitCode());
            assertEquals(Container.ABSENT, readIfPresent("-n").exitCode());
            var directory = readIfPresent(dir.toString()).exitCode();
            assertTrue(directory != 0 && directory != Container.ABSENT, "a directory is not absent: " + directory);
        } finally {
            try (var paths = java.nio.file.Files.walk(dir)) {
                paths.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    private static IncusClient.ExecResult readIfPresent(String path) {
        var exited = dev.incusspawn.util.Subprocess.command(
                        java.util.List.of("sh", "-c", Container.READ_IF_PRESENT, "sh", path))
                .timeout(java.time.Duration.ofSeconds(30)).noInput().capture(4096, 4096).run()
                .orThrow(IllegalStateException::new);
        return new IncusClient.ExecResult(exited.code(), exited.out().stdout().forParsing(), exited.out().stderr().forParsing());
    }

    @Test
    void quietRunsShowAFailedCommandsOutputAsText() {
        // A tool's run: step decides what it prints (#1588).
        var hostile = new IncusClient.ExecResult(1, "\033]52;c;eA==\007out\n", "\033[2Jerr\n");
        var incus = mock(IncusClient.class);
        when(incus.shellExec(eq("test"), org.mockito.ArgumentMatchers.<String>any())).thenReturn(hostile);
        when(incus.execInContainer("test", "agentuser", "setup")).thenReturn(hostile);
        var recorded = new dev.incusspawn.util.RecordingOutput();
        var container = Container.forBuildSteps(incus, "test", recorded);
        org.junit.jupiter.api.Assertions.assertThrows(IncusException.class,
                () -> container.runQuiet("failed", "setup"));
        org.junit.jupiter.api.Assertions.assertThrows(IncusException.class,
                () -> container.runAsUserQuiet("agentuser", "setup", "failed"));
        // The caller's output gets it, as one warning with the output as text under it
        var once = new dev.incusspawn.util.RecordingOutput.Event(dev.incusspawn.util.RecordingOutput.Kind.WARN,
                "The failed command printed:", "out", "err");
        assertEquals(java.util.List.of(once, once), recorded.events());
    }

    /**
     * A warning shows the end of the output, which can start inside a key: the scrub sees the whole
     * output first, since a key's body alone has no BEGIN header to be known by (#3163).
     */
    @Test
    void aFailedCommandsWarningShowsNoSecretEvenWhenItsStartIsCut() {
        // The armour is put together at run time, so a secret scanner does not take this for a key
        var armour = "-----";
        var printed = armour + "BEGIN PRIVATE KEY" + armour + "\nfake-key-body\n" + armour + "END PRIVATE KEY" + armour + "\n"
                + "line\n".repeat(dev.incusspawn.util.BuildOutput.FAILED_OUTPUT_LINES - 2) + "https://u:hunter2@host/repo\n";
        var recorded = new dev.incusspawn.util.RecordingOutput();
        Container.failed(recorded, dev.incusspawn.util.TerminalText.literal("The failed command printed:"), "failed",
                new IncusClient.ExecResult(1, printed, ""));
        var details = String.join("\n", recorded.events().getFirst().details());
        org.junit.jupiter.api.Assertions.assertFalse(details.contains("fake-key-body") || details.contains("hunter2"), details);
        assertTrue(details.endsWith("https://u:<isx:redacted:url-credentials>@host/repo"), details);
    }

    /** A verbose failure shows its end, where it says why, not thousands of lines in one warning. */
    @Test
    void aLongFailedOutputShowsItsLastLines() {
        var output = new StringBuilder();
        for (int i = 1; i <= 100; i++) output.append("line ").append(i).append('\n');
        var incus = mock(IncusClient.class);
        when(incus.shellExec(eq("test"), org.mockito.ArgumentMatchers.<String>any()))
                .thenReturn(new IncusClient.ExecResult(1, output.toString(), ""));
        var recorded = new dev.incusspawn.util.RecordingOutput();
        var thrown = org.junit.jupiter.api.Assertions.assertThrows(IncusException.class,
                () -> Container.forBuildSteps(incus, "test", recorded).runQuiet("failed", "setup"));
        // The failure report keeps it all, from the exception the build is handed
        assertEquals("The failed command printed:\n" + output + "\n", thrown.stepOutput());
        var details = recorded.events().getFirst().details();
        assertEquals(dev.incusspawn.util.BuildOutput.FAILED_OUTPUT_LINES + 1, details.size());
        assertEquals("(60 earlier lines not shown)", details.getFirst());
        assertEquals("line 61", details.get(1));
        assertEquals("line 100", details.getLast());
    }

    @Test
    void aCommandThatRanIsNeverRecordedAgainAsFailedWhenRecordingThrows() {
        // #1742 review: a log that throws after a successful exec must not record it as exit -1
        var incus = org.mockito.Mockito.mock(IncusClient.class);
        org.mockito.Mockito.when(incus.execInContainer("c", "agentuser", "true")).thenReturn(new IncusClient.ExecResult(0, "", ""));
        var codes = new java.util.ArrayList<Integer>();
        var container = Container.forBuildSteps(incus, "c", dev.incusspawn.util.RecordingOutput.QUIET, (step, command, result, took) -> {
            codes.add(result.exitCode());
            throw new IllegalStateException("disk full");
        });
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class,
                () -> container.shDeclaredAsUser("tool 'x' verify", "agentuser", "true"));
        org.junit.jupiter.api.Assertions.assertEquals(java.util.List.of(0), codes);
    }

    private static final IncusClient.ExecResult FAILED =
            new IncusClient.ExecResult(1, "", "chown: changing ownership: Read-only file system");

    @Test
    void chownThatSucceedsIsOneExec() {
        var incus = mock(IncusClient.class);
        when(incus.shellExec("test", "chown", "-R", "agentuser:agentuser", "/home/agentuser/.claude")).thenReturn(OK);

        Container.forBuildSteps(incus, "test").chown("/home/agentuser/.claude", "agentuser:agentuser");

        verify(incus).shellExec("test", "chown", "-R", "agentuser:agentuser", "/home/agentuser/.claude");
        org.mockito.Mockito.verifyNoMoreInteractions(incus);
    }

    @Test
    void chownFailingOnlyInAMountBelowThePathDoesNotFail() {
        var incus = mock(IncusClient.class);
        when(incus.shellExec("test", "chown", "-R", "agentuser:agentuser", "/home/agentuser/.claude")).thenReturn(FAILED);
        when(incus.shellExec("test", "sh", "-c",
                Container.chownOutsideMounts("/home/agentuser/.claude", "agentuser:agentuser"))).thenReturn(OK);

        Container.forBuildSteps(incus, "test").chown("/home/agentuser/.claude", "agentuser:agentuser");
    }

    @Test
    void chownFailingOutsideTheMountsThrows() {
        var incus = mock(IncusClient.class);
        when(incus.shellExec("test", "chown", "-R", "agentuser:agentuser", "/home/agentuser/.claude")).thenReturn(FAILED);
        when(incus.shellExec("test", "sh", "-c",
                Container.chownOutsideMounts("/home/agentuser/.claude", "agentuser:agentuser"))).thenReturn(FAILED);

        var e = org.junit.jupiter.api.Assertions.assertThrows(IncusException.class,
                () -> Container.forBuildSteps(incus, "test").chown("/home/agentuser/.claude", "agentuser:agentuser"));
        assertTrue(e.getMessage().contains("/home/agentuser/.claude"), e.getMessage());
    }

    /**
     * Runs {@link Container#chownOutsideMounts} under a real {@code sh} and {@code find}, with a
     * {@code chown} stub that fails, as a read-only mount does, on every path in {@code failing}
     * and logs every other one, and a {@code mountpoint} stub that answers yes for {@code mounts}.
     */
    private static int runChownScript(java.nio.file.Path dir, java.nio.file.Path tree,
                                      java.util.List<java.nio.file.Path> mounts,
                                      java.util.List<java.nio.file.Path> failing) throws Exception {
        return runScript(dir, Container.chownOutsideMounts(tree.toString(), "agentuser:agentuser"), mounts, failing);
    }

    /** {@link #runChownScript} for any script; {@code chown -R} fails when a failing path is at or below its own. */
    private static int runScript(java.nio.file.Path dir, String script, java.util.List<java.nio.file.Path> mounts,
                                 java.util.List<java.nio.file.Path> failing) throws Exception {
        var bin = java.nio.file.Files.createDirectories(dir.resolve("bin"));
        var chown = new StringBuilder("""
                #!/bin/sh
                recursive=
                while [ "$1" = -h ] || [ "$1" = -- ] || [ "$1" = -R ]; do [ "$1" = -R ] && recursive=1; shift; done
                shift
                for f in "$@"; do
                  for bad in FAILING; do
                    [ -n "$recursive" ] && case $bad in "$f"|"$f"/*) exit 1 ;; esac
                  done
                  case $f in
                """.replace("FAILING", String.join(" ",
                failing.stream().map(f -> Container.shellQuote(f.toString())).toList())));
        for (var f : failing) chown.append("    ").append(Container.shellQuote(f.toString())).append("|")
                .append(Container.shellQuote(f.toString())).append("/*) exit 1 ;;\n");
        chown.append("  esac\n  printf '%s\\n' \"$f\" >> ").append(Container.shellQuote(dir.resolve("chown.log").toString()))
                .append("\ndone\n");
        var mountpoint = new StringBuilder("#!/bin/sh\n[ \"$1\" = -q ] && shift\ncase $1 in\n");
        for (var m : mounts) mountpoint.append("  ").append(Container.shellQuote(m.toString())).append(") exit 0 ;;\n");
        mountpoint.append("esac\nexit 1\n");
        for (var stub : java.util.Map.of("chown", chown, "mountpoint", mountpoint).entrySet()) {
            java.nio.file.Files.writeString(bin.resolve(stub.getKey()), stub.getValue());
            assertTrue(bin.resolve(stub.getKey()).toFile().setExecutable(true));
        }
        var process = new ProcessBuilder("sh", "-c", script)
                .redirectErrorStream(true);
        process.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        var started = process.start();
        started.getInputStream().readAllBytes();
        return started.waitFor();
    }

    @Test
    void theRecursiveChownSkipsAReadOnlyMountBelowThePath(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        var tree = java.nio.file.Files.createDirectories(dir.resolve("claude"));
        var mount = java.nio.file.Files.createDirectories(tree.resolve("commands"));
        java.nio.file.Files.writeString(mount.resolve("review.md"), "x");
        java.nio.file.Files.writeString(tree.resolve("settings.json"), "{}");

        assertEquals(0, runChownScript(dir, tree, java.util.List.of(mount), java.util.List.of(mount)));
        var owned = java.nio.file.Files.readAllLines(dir.resolve("chown.log"));
        assertTrue(owned.contains(tree.toString()) && owned.contains(tree.resolve("settings.json").toString()), owned.toString());
        assertTrue(owned.stream().noneMatch(p -> p.startsWith(mount.toString())), owned.toString());
    }

    @Test
    void theRecursiveChownStillFailsOnThePathItself(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        var tree = java.nio.file.Files.createDirectories(dir.resolve("claude"));
        assertEquals(1, runChownScript(dir, tree, java.util.List.of(), java.util.List.of(tree)));
    }

    @Test
    void theRecursiveChownStillFailsBelowThePathOutsideAMount(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        var tree = java.nio.file.Files.createDirectories(dir.resolve("claude"));
        var file = java.nio.file.Files.writeString(tree.resolve("settings.json"), "{}");
        assertTrue(runChownScript(dir, tree, java.util.List.of(), java.util.List.of(file)) != 0);
    }

    @Test
    void theRecursiveChownSkipsAMountWhoseNameNeedsEscaping(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        var tree = java.nio.file.Files.createDirectories(dir.resolve("claude"));
        var mount = java.nio.file.Files.createDirectories(tree.resolve("my [commands]*"));
        java.nio.file.Files.writeString(mount.resolve("review.md"), "x");

        assertEquals(0, runChownScript(dir, tree, java.util.List.of(mount), java.util.List.of(mount)));
        var owned = java.nio.file.Files.readAllLines(dir.resolve("chown.log"));
        assertTrue(owned.contains(tree.toString()), owned.toString());
        assertTrue(owned.stream().noneMatch(p -> p.startsWith(mount.toString())), owned.toString());
    }

    /** A batched script's chown keeps {@link Container#chown}'s two promises, and {@code set -e} hides neither. */
    @Test
    void aBatchedChownSkipsAReadOnlyMountAndStopsTheScriptOnAnyOtherFailure(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var tree = java.nio.file.Files.createDirectories(dir.resolve("codex"));
        var mount = java.nio.file.Files.createDirectories(tree.resolve("prompts"));
        var file = java.nio.file.Files.writeString(tree.resolve("auth.json"), "{}");
        var after = dir.resolve("after");
        var script = "set -e\n" + Container.chownScript(tree.toString(), "agentuser:agentuser")
                + "\ntouch " + Container.shellQuote(after.toString());

        for (var failing : java.util.List.of(tree, file)) {
            assertTrue(runScript(dir, script, java.util.List.of(mount), java.util.List.of(failing)) != 0, failing.toString());
            assertFalse(java.nio.file.Files.exists(after), failing.toString());
        }

        java.nio.file.Files.deleteIfExists(dir.resolve("chown.log"));
        assertEquals(0, runScript(dir, script, java.util.List.of(mount), java.util.List.of(mount)));
        assertTrue(java.nio.file.Files.exists(after));
        var owned = java.nio.file.Files.readAllLines(dir.resolve("chown.log"));
        assertTrue(owned.contains(file.toString()), owned.toString());
        assertFalse(owned.contains(mount.toString()), owned.toString());
    }

    private static final String ATTACH_TIMEOUT = "Timed out attaching to the instance";

    private static Container buildContainer(FakeIncusDaemon daemon) {
        return Container.forBuildSteps(new IncusClient(new IncusApi(daemon.container("test", Map.of()))), "test");
    }

    // Incus could not attach the command three times running: the step says what Incus said (#3414)
    @Test
    @Timeout(10)
    void aStepIncusNeverAttachedNamesItsReason() {
        var daemon = new FakeIncusDaemon().execAttachFails("dnf", IncusApi.ATTACH_RETRIES + 1, ATTACH_TIMEOUT)
                .execAttachFails("useradd", IncusApi.ATTACH_RETRIES + 1, ATTACH_TIMEOUT)
                .execAttachFails("mkdir", IncusApi.ATTACH_RETRIES + 1, ATTACH_TIMEOUT);
        var container = buildContainer(daemon);
        var reason = ": The exit code of a command in test is unknown: Incus ended its operation as Failure."
                + " Incus said: " + ATTACH_TIMEOUT + ".";

        var interactive = assertThrows(IncusException.class, () -> container.runInteractive("Failed to install", "dnf", "install"));
        assertEquals("Failed to install" + reason, interactive.getMessage());
        var asUser = assertThrows(IncusException.class, () -> container.runAsUser("agentuser", "useradd x", "Failed to add a user"));
        assertEquals("Failed to add a user" + reason, asUser.getMessage());
        var quiet = assertThrows(IncusException.class, () -> container.runQuiet("Failed to make a directory", "mkdir", "/x"));
        assertEquals("Failed to make a directory" + reason, quiet.getMessage());
    }

    // The next exec attaches, so a step that hit one stall succeeds
    @Test
    @Timeout(10)
    void aStepIncusCouldNotAttachOnceSucceeds() {
        var daemon = new FakeIncusDaemon().execAttachFails("dnf", 1, "Failed to retrieve PID of executing child process");
        buildContainer(daemon).runInteractive("Failed to install", "dnf", "install");
    }

    // Only the wait's own limit is a timeout: a command Incus lost says why it has no exit code
    @Test
    void aWaitForAShareIsATimeoutOnlyWhenItsLimitPassed() {
        var incus = mock(IncusClient.class);
        when(incus.shellExec(eq("test"), any(String[].class))).thenReturn(new IncusClient.ExecResult(0, "", ""));
        when(incus.shellExec(eq("test"), eq("sh"), eq("-c"), startsWith("if command -v mountpoint")))
                .thenReturn(new IncusClient.ExecResult(Container.WAIT_TIMED_OUT, "", ""))
                .thenReturn(new IncusClient.ExecResult(-1, "", "", "the connection to Incus was lost"));
        var container = Container.forBuildSteps(incus, "test");

        var late = assertThrows(IncusException.class, () -> container.shareHostDirectory("dl", HostShare.withAny("a test directory"), "/src", "/mnt/x"));
        assertEquals("Timed out waiting for /mnt/x in test", late.getMessage());
        var lost = assertThrows(IncusException.class, () -> container.shareHostDirectory("dl", HostShare.withAny("a test directory"), "/src", "/mnt/x"));
        assertEquals("Failed to wait for /mnt/x in test: the connection to Incus was lost", lost.getMessage());
        verify(incus, times(2)).deviceRemove("test", "dl");
    }
}
