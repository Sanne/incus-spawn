package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.tool.VscodeProfile;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * A clean of the config directory keeps what a person wrote there and archives the rest before
 * it deletes anything (#2666): {@code isx init} offers that directory for the templates checkout,
 * and a reset deleted one with work that was not committed. {@code isx reset} removes the host
 * directories through the same {@link KeptPaths}, {@link ConfigBackup} and {@code FileTrees.delete}.
 */
@ExtendWith(IsolatedHome.class)
class CleanKeepsWhatAPersonWroteTest {

    private static Path config() {
        return Environment.configDir();
    }

    /** The config directory as init leaves it, with the templates checkout at its default path. */
    private static Path seedWithCheckout() throws IOException {
        Files.createDirectories(config().resolve("certs"));
        Files.writeString(config().resolve("config.yaml"), "claude:\n  apiKey: sk-test\n");
        Files.writeString(config().resolve("ca.key"), "key");
        Files.writeString(config().resolve("certs/leaf.crt"), "leaf");
        var checkout = config().resolve("incus-spawn-templates");
        Files.createDirectories(checkout.resolve(".git"));
        Files.writeString(checkout.resolve(".git/HEAD"), "ref: refs/heads/main\n");
        Files.writeString(checkout.resolve("mine.yaml"), "name: mine\n");
        return checkout;
    }

    private static String cleanConfig(boolean noBackup, boolean dryRun) throws Exception {
        var command = new CleanCommand.Config();
        command.skipConfirmation = true;
        command.noBackup = noBackup;
        command.dryRun = dryRun;
        return String.join("\n", RecordingOutput.during(command::doExecute).lines());
    }

    @Test
    void dedicatedEditorDataSurvivesCleaningWithoutABackup() throws Exception {
        var fresh = VscodeProfile.localDirectory();
        var snippets = Files.createDirectories(fresh.resolve("User/snippets"));
        Files.writeString(snippets.resolve("work.json"), "{}");

        var old = Files.createDirectories(config().resolve("vscode/Backups")).getParent();
        Files.writeString(old.resolve("Backups/unsaved"), "in progress");
        assertEquals(old, VscodeProfile.localDirectory());
        Files.writeString(config().resolve("vscode-profile"), old.toString());

        var out = cleanConfig(true, false);
        assertTrue(out.contains("Kept " + old + ": your VS Code profile."), out);
        assertFalse(Files.exists(config().resolve("vscode-profile")));
        cleanConfig(true, false);
        assertEquals("in progress", Files.readString(old.resolve("Backups/unsaved")));
        assertEquals("{}", Files.readString(snippets.resolve("work.json")));
        assertEquals(old, VscodeProfile.localDirectory());
    }

    /** The names in {@code archive}, as {@code tar} lists them. */
    private static List<String> entries(Path archive) throws Exception {
        var process = new ProcessBuilder("tar", "-tzf", archive.toString()).redirectErrorStream(true).start();
        var out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), out);
        return out.lines().toList();
    }

    @Test
    void aGitCheckoutIsKeptAndTheRestIsArchivedThenDeleted() throws Exception {
        var checkout = seedWithCheckout();

        var out = cleanConfig(false, false);

        assertEquals("name: mine\n", Files.readString(checkout.resolve("mine.yaml")), out);
        assertTrue(Files.exists(checkout.resolve(".git/HEAD")), out);
        assertFalse(Files.exists(config().resolve("config.yaml")), out);
        assertFalse(Files.exists(config().resolve("certs")), out);
        assertTrue(out.contains("Kept " + checkout + ": a Git checkout."), out);

        var archives = IsolatedHome.backups();
        assertEquals(1, archives.size(), out);
        var archive = archives.getFirst();
        assertTrue(archive.getFileName().toString().matches("isx-config-backup-\\d{8}-\\d{6}\\.tar\\.gz"), archive.toString());
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(archive)));
        try (var beside = Files.list(archive.getParent())) {
            assertEquals(List.of(archive), beside.toList(), "no scratch file or second copy is left beside it");
        }
        assertTrue(out.contains(archive.toString()), out);
        assertTrue(out.contains("It holds your credentials"), out);
        var entries = entries(archive);
        assertTrue(entries.contains("incus-spawn/config.yaml"), entries.toString());
        assertTrue(entries.contains("incus-spawn/ca.key"), entries.toString());
        assertTrue(entries.contains("incus-spawn/certs/leaf.crt"), entries.toString());
        assertTrue(entries.stream().noneMatch(e -> e.contains("incus-spawn-templates")), entries.toString());
    }

    /** #3702: restored with the umask's mode instead, a sign-in's directory is one isx refuses to read a session in. */
    @Test
    void theArchiveHoldsTheDirectoryOfASignInWhoseLockFileStays() throws Exception {
        var account = Files.createDirectories(config().resolve("openai/default"));
        Files.writeString(account.resolve("session.json"), "{}");
        Files.createFile(account.resolve("lock"));

        var out = cleanConfig(false, false);

        assertTrue(Files.exists(account.resolve("lock")), out);
        assertFalse(Files.exists(account.resolve("session.json")), out);
        var entries = entries(IsolatedHome.backups().getFirst());
        assertTrue(entries.contains("incus-spawn/openai/default/"), entries.toString());
        assertTrue(entries.contains("incus-spawn/openai/default/session.json"), entries.toString());
    }

    @Test
    void aSecondCleanStillKeepsTheCheckoutWithNoConfigLeftToNameIt() throws Exception {
        var checkout = seedWithCheckout();
        cleanConfig(false, false);
        Files.writeString(config().resolve("config.yaml"), "x: 1\n");

        var out = cleanConfig(true, false);

        assertTrue(Files.exists(checkout.resolve("mine.yaml")), out);
        assertFalse(Files.exists(config().resolve("config.yaml")), out);
    }

    @Test
    void aConfiguredSearchPathIsKeptThoughItIsNotACheckout() throws Exception {
        var templates = config().resolve("my-templates");
        Files.createDirectories(templates);
        Files.writeString(templates.resolve("mine.yaml"), "name: mine\n");
        IsolatedHome.seed("searchPaths:\n  - ~/.config/incus-spawn/my-templates\n");

        var out = cleanConfig(false, false);

        assertTrue(Files.exists(templates.resolve("mine.yaml")), out);
        assertFalse(Files.exists(config().resolve("config.yaml")), out);
        assertTrue(out.contains("Kept " + templates + ": a search path of config.yaml."), out);
        assertTrue(entries(IsolatedHome.backups().getFirst()).stream().noneMatch(e -> e.contains("my-templates")));
    }

    @Test
    void aSearchPathThatIsTheConfigDirectoryDoesNotKeepIt() throws Exception {
        IsolatedHome.seed("searchPaths:\n  - ~/.config/incus-spawn\n");

        var out = cleanConfig(false, false);

        assertFalse(Files.exists(config()), out);
    }

    @Test
    void noBackupWritesNoArchiveAndStillKeepsTheCheckout() throws Exception {
        var checkout = seedWithCheckout();

        var out = cleanConfig(true, false);

        assertEquals(List.of(), IsolatedHome.backups(), out);
        assertFalse(out.contains("backup"), out);
        assertTrue(Files.exists(checkout.resolve("mine.yaml")), out);
        assertFalse(Files.exists(config().resolve("config.yaml")), out);
    }

    @Test
    void aDryRunNamesTheKeptCheckoutAndTheArchiveAndWritesNone() throws Exception {
        var checkout = seedWithCheckout();

        var out = cleanConfig(false, true);

        assertTrue(out.contains("Kept " + checkout), out);
        assertTrue(out.contains("isx-config-backup-"), out);
        assertEquals(List.of(), IsolatedHome.backups(), out);
        assertTrue(Files.exists(config().resolve("config.yaml")), out);
    }

    @Test
    void anAnswerOfNoWritesNoArchive() throws Exception {
        seedWithCheckout();

        RecordingOutput.during(() -> CleanCommand.All.clean(null, false, false, question -> false, true));

        assertEquals(List.of(), IsolatedHome.backups());
        assertTrue(Files.exists(config().resolve("config.yaml")));
    }

    @Test
    void aBackupDirectoryThatTheCleanDeletesStopsItBeforeItAsks() throws Exception {
        seedWithCheckout();
        var inside = config().resolve("certs");
        var previous = ConfigBackup.directory;
        ConfigBackup.directory = inside;
        try {
            var asked = new boolean[1];
            // The recorder hands on a checked exception as the cause of an AssertionError
            var e = assertThrows(AssertionError.class, () -> RecordingOutput.during(() ->
                    CleanCommand.All.clean(null, false, false, question -> asked[0] = true, true))).getCause();

            assertTrue(e.getMessage().contains("--no-backup"), e.getMessage());
            assertFalse(asked[0]);
            assertTrue(Files.exists(config().resolve("config.yaml")));
        } finally {
            ConfigBackup.directory = previous;
        }
    }

    @Test
    void anArchiveThatCouldNotBeWrittenWholeDeletesNothing() throws Exception {
        seedWithCheckout();
        var unreadable = config().resolve("ca.key");
        Files.setPosixFilePermissions(unreadable, PosixFilePermissions.fromString("---------"));
        assumeFalse(Files.isReadable(unreadable), "root reads every file");

        var e = assertThrows(AssertionError.class, () -> cleanConfig(false, false)).getCause();

        assertTrue(e.getMessage().contains("nothing was deleted"), e.getMessage());
        assertTrue(Files.exists(config().resolve("config.yaml")));
        assertTrue(Files.exists(config().resolve("certs/leaf.crt")));
        assertEquals(List.of(), IsolatedHome.backups());
    }

    @Test
    void aGitRepositoryOfIsxInTheCacheIsDeleted() throws Exception {
        // isx prepares Git repositories of its own there, which a clean is for
        var prepared = Environment.cacheDir().resolve("git/abc");
        Files.createDirectories(prepared.resolve(".git"));

        RecordingOutput.during(() -> CleanCommand.All.clean(null, false, false, question -> true, true));

        assertFalse(Files.exists(prepared));
        assertEquals(List.of(), IsolatedHome.backups());
    }

    @Test
    void aConfigDirectoryHoldingOnlyTheCheckoutIsNothingToClean() throws Exception {
        var checkout = config().resolve("incus-spawn-templates");
        Files.createDirectories(checkout.resolve(".git"));

        var out = cleanConfig(false, false);

        assertTrue(out.contains("Nothing to clean"), out);
        assertTrue(Files.exists(checkout.resolve(".git")));
        assertEquals(List.of(), IsolatedHome.backups(), out);
    }

    @Test
    void aBackupInAGitCheckoutWarnsNotToCommitIt() throws Exception {
        seedWithCheckout();
        Files.createDirectories(ConfigBackup.directory.resolve(".git"));

        var out = cleanConfig(false, true);

        assertTrue(out.contains("Do not commit isx-config-backup-"), out);
    }

    @Test
    void aSearchPathSpelledThroughASymlinkIsKept() throws Exception {
        // /home for /var/home on Fedora Atomic: the same directory under another spelling
        var templates = config().resolve("my-templates");
        Files.createDirectories(templates);
        Files.writeString(templates.resolve("mine.yaml"), "name: mine\n");
        var alias = Files.createSymbolicLink(ConfigBackup.directory.resolve("home-alias"),
                Path.of(System.getProperty("user.home")));
        IsolatedHome.seed("searchPaths:\n  - " + alias + "/.config/incus-spawn/my-templates\n");

        var out = cleanConfig(true, false);

        assertTrue(Files.exists(templates.resolve("mine.yaml")), out);
        assertTrue(out.contains("Kept " + templates + ": a search path of config.yaml."), out);
    }

    @Test
    void aConfigThatCannotBeReadSaysTheSearchPathsAreNotKnown() throws Exception {
        var checkout = seedWithCheckout();
        Files.writeString(config().resolve("config.yaml"), "searchPaths: [unclosed\n");

        var out = cleanConfig(false, true);

        assertTrue(out.contains("its search paths are not known"), out);
        assertTrue(out.contains("Kept " + checkout), out);
    }

    @Test
    void theBackupMayGoIntoTheKeptCheckout() throws Exception {
        // Where a person working on their templates stands
        var checkout = seedWithCheckout();
        var previous = ConfigBackup.directory;
        ConfigBackup.directory = checkout;
        try {
            var out = cleanConfig(false, false);

            try (var files = Files.list(checkout)) {
                assertTrue(files.anyMatch(f -> f.getFileName().toString().startsWith("isx-config-backup-")), out);
            }
            assertFalse(Files.exists(config().resolve("config.yaml")), out);
        } finally {
            ConfigBackup.directory = previous;
        }
    }

    @Test
    void emptyDirectoriesBesideTheCheckoutAreStillRemoved() throws Exception {
        var checkout = config().resolve("incus-spawn-templates");
        Files.createDirectories(checkout.resolve(".git"));
        Files.createDirectories(config().resolve("certs"));

        var out = cleanConfig(false, false);

        assertFalse(out.contains("Nothing to clean"), out);
        assertFalse(Files.exists(config().resolve("certs")), out);
        assertTrue(Files.exists(checkout.resolve(".git")), out);
    }

    @Test
    void cleanAllDoesNotWarnAboutAConfigurationThatHoldsOnlyTheCheckout() throws Exception {
        Files.createDirectories(config().resolve("incus-spawn-templates/.git"));
        Files.createDirectories(Environment.cacheDir());
        Files.writeString(Environment.cacheDir().resolve("x"), "x");

        var out = String.join("\n", RecordingOutput.during(() ->
                CleanCommand.All.clean(null, false, false, question -> true, true)).lines());

        assertFalse(out.contains("SSH keys"), out);
        assertFalse(Files.exists(Environment.cacheDir().resolve("x")), out);
    }
}
