package dev.incusspawn.util;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The command {@link RootFile} builds is run here for real, without its sudo: a stub {@code install}
 * first on the {@code PATH} drops {@code -o root -g root}, which only root may pass, and runs the real
 * one. Everything else is the script as root runs it (design/host-files.md "Root-owned host files are
 * renamed into place by root"). Linux only, as every file it writes is: the script uses GNU options.
 */
@DisabledOnOs(OS.MAC)
class RootFileTest {

    @TempDir Path tmp;
    private Path bin;
    private Path etc;

    @BeforeEach
    void stubInstall() throws IOException {
        bin = Files.createDirectories(tmp.resolve("bin"));
        etc = Files.createDirectories(tmp.resolve("etc"));
        var stub = bin.resolve("install");
        Files.writeString(stub, """
                #!/bin/sh
                for a in "$@"; do shift; case $a in -o|-g) skip=1; continue;; esac
                  if [ -n "${skip:-}" ]; then skip=; continue; fi; set -- "$@" "$a"; done
                PATH=${PATH#*:} exec install "$@"
                """);
        Files.setPosixFilePermissions(stub, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    /** Runs {@code command} without its leading sudo: its exit code and output. */
    private Subprocess.Outcome.Exited run(String[] command) {
        var unprivileged = List.of(command).subList(1, command.length);
        assertEquals("sudo", command[0]);
        var outcome = Subprocess.command(unprivileged).timeout(Duration.ofSeconds(30)).noInput()
                .merged(64 * 1024).env("PATH", bin + ":" + System.getenv("PATH")).run();
        return assertInstanceOf(Subprocess.Outcome.Exited.class, outcome);
    }

    private List<String> leftovers() throws IOException {
        try (var names = Files.list(etc)) {
            return names.map(p -> p.getFileName().toString()).filter(n -> n.endsWith(RootFile.NEW)).toList();
        }
    }

    @Test
    void aFileOfIsxsOwnIsReplacedWholeWithTheModeGiven() throws Exception {
        var target = etc.resolve("99-incus-spawn.conf");
        Files.writeString(target, "old\n");
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-------"));
        try (var staged = RootFile.stage("fs.inotify.max_user_watches = 1048576\n")) {
            var ran = run(staged.replace(target.toString(), "0644"));
            assertEquals(0, ran.code(), ran.out().stdout().forParsing());
        }
        assertEquals("fs.inotify.max_user_watches = 1048576\n", Files.readString(target));
        assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(target)),
                "an earlier release's 0600 is widened, so the next run reads it back (#821)");
        assertEquals(List.of(), leftovers());
    }

    @Test
    void aFileOfTheSystemsKeepsItsMode() throws Exception {
        var target = etc.resolve("before.rules");
        Files.writeString(target, "*filter\nCOMMIT\n");
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-r-----"));
        try (var staged = RootFile.stage("*nat\nCOMMIT\n*filter\nCOMMIT\n")) {
            var ran = run(staged.replaceKeepingMode(target.toString()));
            assertEquals(0, ran.code(), ran.out().stdout().forParsing());
        }
        assertEquals("*nat\nCOMMIT\n*filter\nCOMMIT\n", Files.readString(target));
        assertEquals("rw-r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(target)));
        assertEquals(List.of(), leftovers());
    }

    @Test
    void aSystemFileNotThereYetIsOwnerOnly() throws Exception {
        var target = etc.resolve("direct.xml");
        try (var staged = RootFile.stage("<direct/>\n")) {
            assertEquals(0, run(staged.replaceKeepingMode(target.toString())).code());
        }
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(target)));
    }

    /** The rename replaces a link at the name, as {@code install} onto the target did, never writing through it. */
    @Test
    void aLinkAtTheNameIsReplacedNotWrittenThrough() throws Exception {
        var elsewhere = Files.writeString(tmp.resolve("elsewhere"), "theirs\n");
        var target = Files.createSymbolicLink(etc.resolve("link.conf"), elsewhere);
        try (var staged = RootFile.stage("ours\n")) {
            assertEquals(0, run(staged.replace(target.toString(), "0644")).code());
        }
        assertFalse(Files.isSymbolicLink(target));
        assertEquals("ours\n", Files.readString(target));
        assertEquals("theirs\n", Files.readString(elsewhere));
    }

    /** A failed step is a failed write: the target stays as it was and the copy beside it is gone. */
    @Test
    void aDirectoryAtTheNameFailsTheWriteAndLeavesNoCopy() throws Exception {
        var target = Files.createDirectories(etc.resolve("taken.conf"));
        Files.writeString(target.resolve("inside"), "x");
        try (var staged = RootFile.stage("new\n")) {
            var ran = run(staged.replace(target.toString(), "0644"));
            assertNotEquals(0, ran.code());
        }
        assertTrue(Files.isDirectory(target));
        assertEquals("x", Files.readString(target.resolve("inside")));
        assertEquals(List.of(), leftovers());
    }

    /**
     * A write stopped by a signal, as its time limit sends, removes the copy beside the target, under each shell this
     * host has: dash, Debian's and Ubuntu's {@code /bin/sh}, skips the EXIT trap on a fatal signal
     * unless the signal is trapped too. A stub {@code sync} sends it once the copy is made.
     */
    @Test
    void aWriteStoppedMidwayLeavesNoCopy() throws Exception {
        var sync = bin.resolve("sync");
        var copied = tmp.resolve("copied");
        Files.writeString(sync, "#!/bin/sh\n[ ! -s \"$2\" ] || : > '" + copied + "'\nkill -TERM $PPID\n");
        Files.setPosixFilePermissions(sync, PosixFilePermissions.fromString("rwxr-xr-x"));
        var target = etc.resolve("stopped.conf");
        var shells = new java.util.ArrayList<String>();
        for (var shell : List.of("sh", "dash", "bash")) {
            for (var dir : System.getenv("PATH").split(":")) {
                if (Files.isExecutable(Path.of(dir, shell))) {
                    shells.add(shell);
                    break;
                }
            }
        }
        for (var shell : shells) {
            try (var staged = RootFile.stage("x\n")) {
                var full = List.of(staged.replace(target.toString(), "0644"));
                var command = new java.util.ArrayList<>(full.subList(1, full.size()));
                command.set(0, shell);
                var outcome = Subprocess.command(command).timeout(Duration.ofSeconds(30)).noInput()
                        .merged(64 * 1024).env("PATH", bin + ":" + System.getenv("PATH")).run();
                assertTrue(Files.deleteIfExists(copied), shell + ": the signal should come once the copy is made: " + outcome);
                assertNotEquals(0, outcome.orThrow(IllegalStateException::new).code(), shell + " went on after the signal");
                assertFalse(Files.exists(target), shell + " put the file in place after the signal");
            }
            assertEquals(List.of(), leftovers(), shell + " left the copy beside the target");
        }
    }

    /**
     * A sudoers rule is checked by {@code visudo} as the root-owned copy beside the target, the
     * very file the rename puts in place, and a rule it refuses never lands.
     */
    @Test
    void aSudoersRuleIsCheckedAsTheCopyThatLands() throws Exception {
        var checked = tmp.resolve("checked");
        var visudo = bin.resolve("visudo");
        Files.writeString(visudo, "#!/bin/sh\nprintf '%s\\n' \"$@\" > " + checked + "\ngrep -q '^ok' \"$2\"\n");
        Files.setPosixFilePermissions(visudo, PosixFilePermissions.fromString("rwxr-xr-x"));
        var target = etc.resolve("incus-spawn-btrfs");
        Files.writeString(target, "ok old\n");

        try (var staged = RootFile.stage("broken\n")) {
            assertNotEquals(0, run(staged.replaceSudoers(target.toString())).code());
        }
        assertEquals("ok old\n", Files.readString(target), "a refused rule never lands");
        var args = Files.readAllLines(checked);
        assertEquals("-cf", args.getFirst(), args.toString());
        var copy = Path.of(args.get(1));
        assertEquals(etc, copy.getParent(), args.toString());
        assertTrue(copy.getFileName().toString().startsWith(".incus-spawn-btrfs.") && copy.getFileName().toString().endsWith(RootFile.NEW),
                args.toString());
        assertEquals(List.of(), leftovers());

        try (var staged = RootFile.stage("ok new\n")) {
            assertEquals(0, run(staged.replaceSudoers(target.toString())).code());
        }
        assertEquals("ok new\n", Files.readString(target));
        assertEquals("r--r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(target)));
    }

    /** The copy beside the target is named so that no reader of a {@code *.conf} or sudoers drop-in takes it. */
    @Test
    void theCopyBesideTheTargetIsHiddenFromItsReaders() {
        assertTrue(RootFile.SCRIPT.contains("\"$dir/.$(basename -- \"$2\").XXXXXXXX" + RootFile.NEW + "\""), RootFile.SCRIPT);
        assertFalse(RootFile.NEW.endsWith(".conf"));
        assertTrue(RootFile.NEW.contains("."), "sudo skips a sudoers.d name holding a dot");
    }

    @Test
    void aFailureNamesTheFileNotTheScript() throws Exception {
        try (var staged = RootFile.stage("x")) {
            assertEquals("sudo " + RootFile.NAME + " /etc/sysctl.d/x.conf", RootFile.shown(staged.replace("/etc/sysctl.d/x.conf", "0644")));
        }
        assertEquals("sudo nmcli general reload", RootFile.shown("sudo", "nmcli", "general", "reload"));
    }

    /** Under --no-sudo the refusal names the file too, never the script's lines. */
    @Test
    void aRefusalUnderNoSudoNamesTheFile() throws Exception {
        try (var staged = RootFile.stage("x")) {
            Privilege.forbid();
            var refused = assertThrows(Privilege.Refused.class, () -> Privilege.check(staged.replace("/etc/sysctl.d/x.conf", "0644")));
            assertTrue(refused.getMessage().endsWith("sudo " + RootFile.NAME + " /etc/sysctl.d/x.conf"), refused.getMessage());
        } finally {
            Privilege.allow();
        }
    }

    @Test
    void theStagedCopyIsRemovedOnClose() throws Exception {
        Path dir;
        try (var staged = RootFile.stage("x")) {
            var copy = RootFile.stagedIn(List.of(staged.replace("/etc/x.conf", "0644")));
            dir = copy.getParent();
            assertEquals("x", Files.readString(copy));
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)));
        }
        assertFalse(Files.exists(dir));
    }

    /**
     * The shell function a root script calls, such as {@code isx init --no-sudo}'s, writes its input
     * as the sudo command does: whole, with the mode given or the target's kept, from a here-document,
     * a pipe or a file, as UFW's edit gives it, and on a failure leaves no copy beside the target.
     */
    @Test
    void theShellFunctionWritesItsInputAsTheCommandDoes() throws Exception {
        var conf = etc.resolve("99-incus-spawn.conf");
        var edited = tmp.resolve("edited");
        Files.writeString(edited, "edited rules\n");
        var kept = etc.resolve("kept.rules");
        Files.writeString(kept, "old\n");
        Files.setPosixFilePermissions(kept, PosixFilePermissions.fromString("rw-------"));
        var rules = etc.resolve("before.rules");
        Files.writeString(rules, "old\n");
        Files.setPosixFilePermissions(rules, PosixFilePermissions.fromString("rw-r-----"));
        var script = RootFile.SHELL_FUNCTION + "\n"
                + RootFile.FUNCTION + " " + conf + " 0644 set - <<'EOF'\nnew conf\nEOF\n"
                + "printf 'new rules\\n' | " + RootFile.FUNCTION + " " + rules + " 0600 keep -\n"
                + RootFile.FUNCTION + " " + kept + " 0600 keep - < " + edited + "\n"
                + "if " + RootFile.FUNCTION + " " + etc.resolve("missing/x.conf") + " 0644 set - </dev/null; then exit 3; fi\n";
        var outcome = assertInstanceOf(Subprocess.Outcome.Exited.class, Subprocess.command(List.of("sh", "-euc", script))
                .timeout(Duration.ofSeconds(30)).noInput().merged(64 * 1024)
                .env("PATH", bin + ":" + System.getenv("PATH")).run());
        assertEquals(0, outcome.code(), outcome.out().stdout().forParsing());
        assertEquals("new conf\n", Files.readString(conf));
        assertEquals("rw-r--r--", PosixFilePermissions.toString(Files.getPosixFilePermissions(conf)));
        assertEquals("new rules\n", Files.readString(rules));
        assertEquals("rw-r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(rules)));
        assertEquals("edited rules\n", Files.readString(kept));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(kept)));
        assertEquals(List.of(), leftovers());
    }
}
