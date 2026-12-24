package dev.incusspawn.command;

import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.util.TerminalText;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class BuildLogTest {

    @Test
    void anEntryIsTheCommandAsAShellShowsItAndAllItPrinted() {
        var entry = BuildLog.entry("repo 'app' prime", "cd ~/app &&\n./gradlew dependencies",
                new IncusClient.ExecResult(1, "out\n", "err\n"), Duration.ofMillis(1500));
        assertEquals("""
                ─── repo 'app' prime ───
                $ cd ~/app &&
                > ./gradlew dependencies
                out
                err
                ─── exit 1 after 1.5s ───

                """, entry);
    }

    @Test
    void anEntryCannotDriveTheTerminalOrKeepACredential() {
        // A guest's output and a definition's command are untrusted, and the log is read with cat
        var entry = BuildLog.entry("tool 'x'\033[2J run", "echo \033]8;;https://evil\007hi",
                new IncusClient.ExecResult(0, "\033[31mred\033[0m token ghp_" + "a".repeat(36) + "\n", ""),
                Duration.ZERO);
        assertFalse(entry.contains("\033"), entry);
        assertFalse(entry.contains("\007"), entry);
        assertFalse(entry.contains("ghp_" + "a".repeat(36)), entry);
        assertTrue(entry.contains("red token <isx:redacted:"), entry);
    }

    @Test
    void anEntryKeepsNoneOfTheBuildsOwnProofs() {
        // A prime's login shell sources /run/isx/proof-tokens, so `env` prints the build's proofs
        var gh = "gho_isx_" + "0123456789abcdef".repeat(2);
        var vertex = "ya29.isx_" + "fedcba9876543210".repeat(2);
        var entry = BuildLog.entry("repo 'app' prime", "env",
                new IncusClient.ExecResult(0, "GH_TOKEN=" + gh + "\nCLOUDSDK_AUTH_ACCESS_TOKEN=" + vertex + "\n", ""),
                Duration.ZERO);
        assertFalse(entry.contains(gh) || entry.contains(vertex), entry);
        assertTrue(entry.contains("GH_TOKEN=gho_<isx:redacted:isx-proof>"), entry);
        assertTrue(entry.contains("CLOUDSDK_AUTH_ACCESS_TOKEN=ya29.<isx:redacted:isx-proof>"), entry);
    }

    @Test
    void anEntryKeepsNoSecretWhoseShapeOnlyTheRawOutputShows() {
        // The armour is put together at run time, so a secret scanner does not take this for a key
        var armour = "-----";
        // Made safe to show, a control byte ends the URL password at a space and a carriage return
        // drops the key's BEGIN line: what the raw output shows is redacted too (#1878)
        var url = BuildLog.entry("s", "c",
                new IncusClient.ExecResult(0, "https://u:hunter2\u0001secretpw@host\n", ""), Duration.ZERO);
        assertFalse(url.contains("secretpw") || url.contains("hunter2"), url);
        assertTrue(url.contains("https://u:<isx:redacted:url-credentials>@host"), url);
        var key = BuildLog.entry("s", "c", new IncusClient.ExecResult(1, "",
                armour + "BEGIN PRIVATE KEY" + armour + "\rcloning...\nfake-key-body\n" + armour + "END PRIVATE KEY" + armour + "\n"), Duration.ZERO);
        assertFalse(key.contains("fake-key-body"), key);
        assertTrue(key.contains("<isx:redacted:private-key>"), key);
        assertFalse(key.contains("\r"), key);
    }

    @Test
    void anEntryKeepsNoSecretTheCommandsShownFormHides() {
        // A definition's own command is scrubbed raw as well as shown, as what it printed is (#1886)
        var entry = BuildLog.entry("repo 'app' prime", "git clone https://u:hunter2\u0001secretpw@host/r",
                new IncusClient.ExecResult(1, "", "fatal\n"), Duration.ZERO);
        assertFalse(entry.contains("secretpw") || entry.contains("hunter2"), entry);
        assertTrue(entry.contains("$ git clone https://u:<isx:redacted:url-credentials>@host/r\n"), entry);
        // A carriage return shows as a space too, and a shell keeps it inside the password
        var returned = BuildLog.entry("repo 'app' prime", "git clone https://u:hunter2\rsecretpw@host/r",
                new IncusClient.ExecResult(1, "", "fatal\n"), Duration.ZERO);
        assertFalse(returned.contains("secretpw") || returned.contains("hunter2"), returned);
        assertTrue(returned.contains("$ git clone https://u:<isx:redacted:url-credentials>@host/r\n"), returned);
    }

    @Test
    void anEntryKeepsNoTokenOneLoneControlSplits() {
        // Raw, the byte ends the token; shown, the space it becomes does: neither half is kept (#1888)
        var head = "ghp_" + "A".repeat(15);
        var tail = "B".repeat(16);
        for (var control : new String[] {"\u0000", "\u000e", "\u000f", "\b"}) {
            var entry = BuildLog.entry("s", "c",
                    new IncusClient.ExecResult(0, "x " + head + control + tail + "\n", ""), Duration.ZERO);
            assertFalse(entry.contains(head) || entry.contains(tail), entry);
            assertTrue(entry.contains("x <isx:redacted:github-token>"), entry);
        }
    }

    @Test
    void anEntryKeepsNoTokenACursorMoveJoinsOnTheScreen() {
        // A cursor-left sequence lets the B overwrite the dash, and a zero-width space draws no
        // cell: a terminal shows each token whole, so neither half is kept (#1900)
        var head = "ghp_" + "A".repeat(10);
        var tail = "B".repeat(10);
        for (var printed : new String[] {head + "-\u001b[1D" + tail, head + "\u200b" + tail + tail}) {
            var entry = BuildLog.entry("s", "c",
                    new IncusClient.ExecResult(0, "x " + printed + "\n", ""), Duration.ZERO);
            assertFalse(entry.contains(head) || entry.contains(tail), entry);
            assertTrue(entry.contains("x <isx:redacted:github-token>"), entry);
        }
    }

    @Test
    void anEntryKeepsNoTokenColourSplitsAfterItsPrefix() {
        // The raw pass alone would stop the token at the escape and keep the digest's second half
        var half = "0123456789abcdef";
        var entry = BuildLog.entry("s", "c", new IncusClient.ExecResult(0,
                "CLAUDE_CODE_OAUTH_TOKEN=sk-ant-oat01-isx_" + half + "\u001b[m\u001b[K" + half + "\n", ""), Duration.ZERO);
        assertFalse(entry.contains(half), entry);
        assertTrue(entry.contains("CLAUDE_CODE_OAUTH_TOKEN=<isx:redacted:"), entry);
    }

    @Test
    void theLogIsWrittenAsEachCommandEndsAndReplacesTheLastBuilds(@TempDir Path tmp) throws Exception {
        var file = tmp.resolve("build-logs/tpl-app.log");
        try (var old = BuildLog.open(file, "tpl-app", false)) {
            old.record("tool 'old' run", "echo old", new IncusClient.ExecResult(0, "old\n", ""), Duration.ZERO);
        }
        var log = BuildLog.open(file, "tpl-app", false);
        assertEquals("", log.reportLine(), "nothing ran yet");
        log.record("tool 'x' run", "echo hi", new IncusClient.ExecResult(0, "hi\n", ""), Duration.ZERO);
        var written = Files.readString(file);
        assertTrue(written.startsWith("isx build tpl-app, started "), written);
        assertTrue(written.contains("$ echo hi\nhi\n"), written);
        assertFalse(written.contains("old"), written);
        assertEquals(List.of(), log.lines(), "only --verbose keeps the entries in memory");
        assertEquals(file, log.savedFile());
        assertTrue(log.reportLine().contains(file.toString()), log.reportLine());
        log.close();
    }

    @Test
    void aLogThatCannotBeWrittenSaysSoOnceAndStillKeepsItsEntries(@TempDir Path tmp) throws Exception {
        Files.writeString(tmp.resolve("build-logs"), "a file where the directory goes");
        var log = BuildLog.open(tmp.resolve("build-logs/tpl-app.log"), "tpl-app", true);
        log.record("tool 'x' run", "echo hi", new IncusClient.ExecResult(0, "hi\n", ""), Duration.ZERO);
        var out = RecordingOutput.during(log::close);
        assertEquals(1, out.events().size(), out.events().toString());
        assertTrue(out.events().getFirst().msg().startsWith("Could not save the build log to "), out.events().toString());
        assertTrue(String.join("\n", log.lines().stream().map(TerminalText::text).toList()).contains("$ echo hi"));
        assertEquals("", log.reportLine(), "a report must not point at a log that is not there");
        assertNull(log.savedFile());
    }

    @Test
    void onlyItsOwnerReadsTheLog(@TempDir Path tmp) throws Exception {
        var file = tmp.resolve("build-logs/tpl-app.log");
        BuildLog.open(file, "tpl-app", false).close();
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        // The last build's, readable by others, is made owner-only again
        Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("rw-r--r--"));
        BuildLog.open(file, "tpl-app", false).close();
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    }

    @Test
    void aCommandWhoseExecThrowsIsRecordedWithWhy() {
        // It may be the very command the build failed on
        var incus = org.mockito.Mockito.mock(IncusClient.class);
        org.mockito.Mockito.when(incus.execInContainer("c", "agentuser", "./slow"))
                .thenThrow(new dev.incusspawn.incus.IncusException("exec timed out"));
        var recorded = new java.util.ArrayList<String>();
        var container = dev.incusspawn.incus.Container.forBuildSteps(incus, "c", RecordingOutput.QUIET,
                (step, command, result, took) -> recorded.add(command + " | " + result.exitCode() + " | " + result.stderr()));

        assertThrows(dev.incusspawn.incus.IncusException.class,
                () -> container.runDeclaredAsUser("tool 'x' run_as_user", "agentuser", "./slow", "x failed"));
        assertEquals(List.of("./slow | -1 | isx could not run it: exec timed out"), recorded);
    }

    @Test
    void aKeyHeaderACommandPrintsNeverHidesHowItEnded() {
        var armour = "-----";
        var entry = BuildLog.entry("tool 'x' verify", "head -1 id_rsa",
                new IncusClient.ExecResult(3, armour + "BEGIN OPENSSH PRIVATE KEY" + armour + "\n", ""), Duration.ofMillis(200));
        assertTrue(entry.endsWith("─── exit 3 after 0.2s ───\n\n"), entry);
        assertFalse(entry.contains("OPENSSH"), entry);
    }

    @Test
    void aCommandRecordedOnceTheLogIsClosedMakesItPartial(@TempDir Path tmp) {
        // An interrupted build's hook closes the log while a prime may still end
        var log = BuildLog.open(tmp.resolve("build-logs/tpl-app.log"), "tpl-app", false);
        log.record("tool 'x' run", "echo a", new IncusClient.ExecResult(0, "", ""), Duration.ZERO);
        log.close();
        log.record("repo 'app' prime", "./slow", new IncusClient.ExecResult(0, "", ""), Duration.ZERO);
        assertEquals("", log.reportLine(), "it no longer holds every command");
    }

    /** A key that a cut stdout ends inside hides what stderr shows of it, as it does when nothing was cut (#3594). */
    @Test
    void aKeyOpenInACutStdoutHidesItsBodyOnStderr() {
        var armour = "-".repeat(5); // built here, so that no secret scanner takes a fixture for a key
        var body = "k".repeat(52);
        var cut = dev.incusspawn.config.Printed.endsOf("one\ntw", "\n[a gap]\n", "o\nlast\n" + armour + "BEGIN PRIVATE KEY" + armour + "\n");
        var result = new IncusClient.ExecResult(1, cut, dev.incusspawn.config.Printed.of(body + "\n"), null);
        var recorded = new dev.incusspawn.util.RecordingOutput();
        var failure = dev.incusspawn.incus.Container.failed(recorded, dev.incusspawn.util.TerminalText.literal("It printed:"), "failed", result);
        for (var shown : java.util.List.of(BuildLog.entry("run", "clone", result, java.time.Duration.ZERO), failure.stepOutput(),
                recorded.lines().toString(), BuildProgress.combinedOutput(result))) {
            assertTrue(shown.contains("last") && !shown.contains(body), shown);
        }
    }

    /** What a build's log and its failure warning show of an output whose middle was left out (#3594). */
    @Test
    void anOutputCutInsideAPasswordIsSavedWithoutIt() {
        var cut = dev.incusspawn.config.Printed.endsOf("cloning\nhttps://bob:hun", "\n[a gap]\n", "ter2secret@git.example/x\nfatal: refused\n");
        var result = new IncusClient.ExecResult(1, cut, dev.incusspawn.config.Printed.of(""), null);
        var recorded = new dev.incusspawn.util.RecordingOutput();
        var failure = dev.incusspawn.incus.Container.failed(recorded, dev.incusspawn.util.TerminalText.literal("It printed:"), "failed", result);
        for (var shown : java.util.List.of(BuildLog.entry("run", "clone", result, java.time.Duration.ZERO), failure.stepOutput(),
                recorded.lines().toString(), BuildProgress.combinedOutput(result))) {
            assertTrue(shown.contains("cloning") && shown.contains("[a gap]") && shown.contains("fatal: refused"), shown);
            assertFalse(shown.contains("bob:hun") || shown.contains("ter2secret"), shown);
        }
    }
}
