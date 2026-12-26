package dev.incusspawn.config;

import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.*;

/** A save keeps what another command or an editor changed in config.yaml after it was loaded (#3618). */
class SpawnConfigConcurrentSaveTest {

    @TempDir
    Path dir;

    @BeforeEach
    void ownFile() {
        SpawnConfig.useBenchFile(dir.resolve("config.yaml"));
    }

    @AfterEach
    void usersFile() {
        SpawnConfig.useBenchFile(null);
    }

    private static void write(String yaml) throws IOException {
        Files.writeString(SpawnConfig.file(), yaml);
    }

    private static String saved(String path) {
        return AccountResolver.navigate(SpawnConfig.load().tree(), path);
    }

    /** What {@code save} warned. */
    private static String warningsOf(SpawnConfig config) {
        return RecordingOutput.during(config::save).events().stream()
                .map(RecordingOutput.Event::text).collect(java.util.stream.Collectors.joining("\n"));
    }

    @Test
    void anAccountAddedMeanwhileStays() {
        var waiting = SpawnConfig.load();
        var other = SpawnConfig.load();
        NamespaceAccounts.put(other, "github", "default", "token", "ghp_other");
        other.save();
        NamespaceAccounts.put(waiting, "claude", "default", "apiKey", "sk-waiting");
        waiting.save();

        assertEquals("ghp_other", saved("github.accounts.default.token"));
        assertEquals("sk-waiting", saved("claude.accounts.default.apiKey"));
        assertEquals("ghp_other", AccountResolver.navigate(waiting.tree(), "github.accounts.default.token"),
                "the saved object holds what the file holds");
    }

    @Test
    void anAccountRemovedMeanwhileStaysRemoved() throws Exception {
        write("github:\n  accounts:\n    home: {token: ghp_home}\n    work: {token: ghp_work}\n  default: home\n");
        var waiting = SpawnConfig.load();
        var other = SpawnConfig.load();
        NamespaceAccounts.remove(other, "github", "home");
        other.save();
        NamespaceAccounts.put(waiting, "github", "bot", "token", "ghp_bot");
        waiting.save();

        assertEquals(List.of("work", "bot"), NamespaceAccounts.names(SpawnConfig.load(), "github"));
        assertEquals("work", saved("github.default"));
    }

    /** Replacing every account removes those it was asked about, not one added since. */
    @Test
    void replacingAllAccountsKeepsOneItNeverSaw() throws Exception {
        write("github:\n  accounts:\n    home: {token: ghp_home}\n  default: home\n");
        var waiting = SpawnConfig.load();
        var other = SpawnConfig.load();
        NamespaceAccounts.put(other, "github", "work", "token", "ghp_work");
        other.save();
        NamespaceAccounts.replaceAll(waiting, "github", "bot", java.util.Map.of("token", "ghp_bot"));
        waiting.save();

        assertEquals(List.of("work", "bot"), NamespaceAccounts.names(SpawnConfig.load(), "github"));
        assertEquals("bot", saved("github.default"));
    }

    /** A file with no default: line serves its first account, which must not be the one added meanwhile. */
    @Test
    void replacingAllAccountsMakesTheNewOneTheDefault() throws Exception {
        write("github:\n  accounts:\n    home: {token: ghp_home}\n");
        var waiting = SpawnConfig.load();
        write("github:\n  accounts:\n    home: {token: ghp_home}\n    work: {token: ghp_work}\n");
        NamespaceAccounts.replaceAll(waiting, "github", "bot", java.util.Map.of("token", "ghp_bot"));
        waiting.save();

        assertEquals(List.of("work", "bot"), NamespaceAccounts.names(SpawnConfig.load(), "github"));
        assertEquals("bot", saved("github.default"));
    }

    /** Two sign-ins kept on the host read the same in the file, so a new one is not a rename of the old. */
    @Test
    void aNewSignInDoesNotTakeTheKeyTheReplacedOneGotMeanwhile() throws Exception {
        write("openai:\n  accounts:\n    home: {type: chatgpt}\n  default: home\n");
        var waiting = SpawnConfig.load();
        write("openai:\n  accounts:\n    home: {apiKey: sk-editor}\n  default: home\n");
        NamespaceAccounts.replaceAll(waiting, "openai", "default", java.util.Map.of("type", "chatgpt"));
        var warned = warningsOf(waiting);

        assertEquals(List.of("default"), NamespaceAccounts.names(SpawnConfig.load(), "openai"));
        assertEquals("chatgpt", saved("openai.accounts.default.type"));
        assertEquals("", saved("openai.accounts.default.apiKey"));
        assertTrue(warned.contains("Both changed openai.accounts.home,"), warned);
    }

    /** One account changed by both is never half of each, and the person is told, without its values. */
    @Test
    void theSameAccountIsTheLaterSavesWhole() throws Exception {
        write("claude:\n  accounts:\n    default: {apiKey: sk-old}\n  default: default\n");
        var waiting = SpawnConfig.load();
        write("claude:\n  accounts:\n    default: {type: oauth, oauthToken: tok-editor}\n  default: default\n");
        NamespaceAccounts.put(waiting, "claude", "default", "apiKey", "sk-new");
        var warned = warningsOf(waiting);

        assertEquals("sk-new", saved("claude.accounts.default.apiKey"));
        assertEquals("", saved("claude.accounts.default.oauthToken"));
        assertTrue(warned.contains("Both changed claude.accounts.default,"), warned);
        assertFalse(warned.contains("sk-new") || warned.contains("tok-editor"), warned);
    }

    /** Adding an account moves a flat credential into accounts: that move is not a change to it. */
    @Test
    void aFlatCredentialReplacedMeanwhileStaysReplaced() throws Exception {
        write("github: {token: ghp_old}\nclaude: {apiKey: sk-old}\n");
        var waiting = SpawnConfig.load();
        write("github:\n  accounts:\n    default: {token: ghp_new}\n  default: default\nclaude: {apiKey: sk-new}\n");
        NamespaceAccounts.put(waiting, "github", "bot", "token", "ghp_bot");
        waiting.getClaude().putAccount("bot", SpawnConfig.ClaudeAccount.ofApiKey("sk-bot"));
        assertFalse(warningsOf(waiting).contains("Both changed"));

        assertEquals("ghp_new", saved("github.accounts.default.token"));
        assertEquals("ghp_bot", saved("github.accounts.bot.token"));
        assertEquals("sk-new", saved("claude.accounts.default.apiKey"));
        assertEquals("sk-bot", saved("claude.accounts.bot.apiKey"));
    }

    @Test
    void removingAFlatCredentialHoldsWhenAnotherAccountIsAddedMeanwhile() throws Exception {
        write("github: {token: ghp_old}\n");
        var removing = SpawnConfig.load();
        var other = SpawnConfig.load();
        NamespaceAccounts.put(other, "github", "bot", "token", "ghp_bot");
        other.save();
        NamespaceAccounts.remove(removing, "github", "default");
        removing.save();

        assertEquals(List.of("bot"), NamespaceAccounts.names(SpawnConfig.load(), "github"));
        assertEquals("bot", NamespaceAccounts.defaultName(SpawnConfig.load(), "github"));
    }

    @Test
    void aDefaultRemovedMeanwhileMovesToAnAccountThatIsThere() throws Exception {
        write("github:\n  accounts:\n    home: {token: ghp_home}\n    work: {token: ghp_work}\n  default: home\n");
        var waiting = SpawnConfig.load();
        var other = SpawnConfig.load();
        NamespaceAccounts.remove(other, "github", "work");
        other.save();
        NamespaceAccounts.setDefault(waiting, "github", "work");
        var warned = warningsOf(waiting);

        assertEquals("home", saved("github.default"));
        assertTrue(warned.contains("'work' was removed, so the default is now 'home'"), warned);
    }

    /** One site's token is never written beside another's address. */
    @Test
    void aListItemIsTheLaterSavesWhole() throws Exception {
        write("atlassian-jira:\n  servers:\n    a: {host: one.example, apiToken: t1}\n");
        var waiting = SpawnConfig.load();
        write("atlassian-jira:\n  servers:\n    a: {host: two.example, apiToken: t1}\n");
        waiting.setConfigByPath("atlassian-jira.servers.a.apiToken", "t2");
        var warned = warningsOf(waiting);

        assertEquals("one.example", saved("atlassian-jira.servers.a.host"));
        assertEquals("t2", saved("atlassian-jira.servers.a.apiToken"));
        assertTrue(warned.contains("Both changed atlassian-jira.servers.a,"), warned);
    }

    @Test
    void listsKeepBothChanges() throws Exception {
        write("searchPaths:\n- /a\n- /b\n");
        var waiting = SpawnConfig.load();
        write("searchPaths:\n- /b\n- /editor\n");
        waiting.setSearchPaths(List.of("/a", "/b", "/mine"));
        assertFalse(warningsOf(waiting).contains("Both changed"));

        assertEquals(List.of("/b", "/editor", "/mine"), SpawnConfig.load().getSearchPaths());
    }

    /** A later search path overrides an earlier one, so moving one is a change. */
    @Test
    void aReorderedListKeepsItsOrder() throws Exception {
        write("searchPaths:\n- /a\n- /b\n");
        var waiting = SpawnConfig.load();
        write("searchPaths:\n- /a\n- /b\n- /editor\n");
        waiting.setSearchPaths(List.of("/b", "/a"));
        waiting.save();

        assertEquals(List.of("/b", "/a", "/editor"), SpawnConfig.load().getSearchPaths());
    }

    /** With no default, the first account serves. */
    @Test
    void aRenamedAccountKeepsItsPlace() throws Exception {
        write("github:\n  accounts:\n    home: {token: ghp_home}\n    work: {token: ghp_work}\n");
        var waiting = SpawnConfig.load();
        var other = SpawnConfig.load();
        NamespaceAccounts.put(other, "github", "bot", "token", "ghp_bot");
        other.save();
        NamespaceAccounts.rename(waiting, "github", "home", "private");
        waiting.save();

        assertEquals(List.of("private", "work", "bot"), NamespaceAccounts.names(SpawnConfig.load(), "github"));
    }

    /** An editor may empty or move the file away for an instant while it writes it. */
    @ParameterizedTest
    @ValueSource(strings = {"missing", "", "# only a comment\n"})
    void aFileEmptiedMeanwhileLosesNoAccount(String emptied) throws Exception {
        write("github:\n  accounts:\n    home: {token: ghp_home}\n    work: {token: ghp_work}\n  default: home\n");
        var waiting = SpawnConfig.load();
        if (emptied.equals("missing")) Files.delete(SpawnConfig.file());
        else write(emptied);
        waiting.setPreferredAgent("claude");
        var warned = warningsOf(waiting);

        assertEquals(List.of("home", "work"), NamespaceAccounts.names(SpawnConfig.load(), "github"));
        assertEquals("claude", SpawnConfig.load().getPreferredAgent());
        assertTrue(warned.contains("was missing or empty"), warned);
    }

    /** A file isx saved with no account left is not an emptied one. */
    @Test
    void theLastAccountRemovedMeanwhileStaysRemoved() throws Exception {
        write("github:\n  accounts:\n    home: {token: ghp_home}\n  default: home\n");
        var waiting = SpawnConfig.load();
        var other = SpawnConfig.load();
        NamespaceAccounts.remove(other, "github", "home");
        other.save();
        waiting.setPreferredAgent("claude");
        waiting.save();

        assertEquals(List.of(), NamespaceAccounts.names(SpawnConfig.load(), "github"));
    }

    /** Deleting the accounts in an editor may leave {@code accounts:} with nothing under it. */
    @ParameterizedTest
    @ValueSource(strings = {"github:\n  accounts:\n", "github:\n"})
    void accountsDeletedInAnEditorStayDeleted(String left) throws Exception {
        write("github:\n  accounts:\n    home: {token: ghp_home}\n  default: home\n");
        var waiting = SpawnConfig.load();
        write(left);
        NamespaceAccounts.put(waiting, "github", "bot", "token", "ghp_bot");
        assertFalse(warningsOf(waiting).contains("Both changed"));

        assertEquals(List.of("bot"), NamespaceAccounts.names(SpawnConfig.load(), "github"));
    }

    /** The error says what is wrong with the file, not only its path. */
    @Test
    void aFileThatCannotBeReadMeanwhileSaysWhy() throws Exception {
        write("searchPaths:\n- /a\n");
        var waiting = SpawnConfig.load();
        Files.delete(SpawnConfig.file());
        Files.createSymbolicLink(SpawnConfig.file(), dir.resolve("not-there.yaml"));
        waiting.setPreferredAgent("claude");
        var refused = assertThrows(RuntimeException.class, waiting::save);

        assertTrue(refused.getMessage().startsWith("isx could not read"), refused.getMessage());
    }

    /** The first account's default is set by isx, so it gives way to accounts that came first. */
    @ParameterizedTest
    @ValueSource(strings = {"home", "", "inherit"})
    void aFirstAccountDoesNotTakeTheDefaultFromOneAddedMeanwhile(String theirs) throws Exception {
        var waiting = SpawnConfig.load();
        write("github:\n  accounts:\n    home: {token: ghp_home}\n    work: {token: ghp_work}\n"
                + (theirs.isEmpty() ? "" : "  default: " + theirs + "\n"));
        NamespaceAccounts.put(waiting, "github", "bot", "token", "ghp_bot");
        assertFalse(warningsOf(waiting).contains("Both changed"));

        assertEquals(theirs, saved("github.default"));
        assertEquals(List.of("home", "work", "bot"), NamespaceAccounts.names(SpawnConfig.load(), "github"));
    }

    /** A default the person chose is their answer, so it wins. */
    @Test
    void aChosenDefaultWinsOverOneSetMeanwhile() throws Exception {
        var accounts = "github:\n  accounts:\n    home: {token: ghp_home}\n    work: {token: ghp_work}\n";
        write(accounts);
        var waiting = SpawnConfig.load();
        write(accounts + "  default: home\n");
        NamespaceAccounts.setDefault(waiting, "github", "work");
        var warned = warningsOf(waiting);

        assertEquals("work", saved("github.default"));
        assertTrue(warned.contains("Both changed github.default,"), warned);
    }

    @Test
    void aRenamedAccountTakesTheTokenReplacedMeanwhile() throws Exception {
        write("github:\n  accounts:\n    home: {token: ghp_old}\n    work: {token: ghp_work}\n  default: work\n");
        var waiting = SpawnConfig.load();
        write("github:\n  accounts:\n    home: {token: ghp_new}\n    work: {token: ghp_work}\n  default: home\n");
        NamespaceAccounts.rename(waiting, "github", "home", "private");
        assertFalse(warningsOf(waiting).contains("Both changed"));

        assertEquals("ghp_new", saved("github.accounts.private.token"));
        assertEquals(List.of("private", "work"), NamespaceAccounts.names(SpawnConfig.load(), "github"));
        assertEquals("private", saved("github.default"), "the default made meanwhile follows the rename");
    }

    /** The rename is the later answer, and the person is told that it kept a removed account. */
    @Test
    void renamingAnAccountRemovedMeanwhileIsSaid() throws Exception {
        write("github:\n  accounts:\n    home: {token: ghp_home}\n    work: {token: ghp_work}\n  default: work\n");
        var waiting = SpawnConfig.load();
        write("github:\n  accounts:\n    work: {token: ghp_work}\n  default: work\n");
        NamespaceAccounts.rename(waiting, "github", "home", "private");
        var warned = warningsOf(waiting);

        assertEquals("ghp_home", saved("github.accounts.private.token"));
        assertTrue(warned.contains("Both changed github.accounts.home,"), warned);
    }

    /** Init's steps save one object several times. */
    @Test
    void aSecondSaveKeepsWhatChangedSinceTheFirst() {
        var config = SpawnConfig.load();
        config.setPreferredAgent("claude");
        config.save();
        var other = SpawnConfig.load();
        other.setPreferredAgent("codex");
        other.save();
        config.setHostPaths(List.of("/code"));
        config.save();

        assertEquals("codex", SpawnConfig.load().getPreferredAgent());
        assertEquals(List.of("/code"), SpawnConfig.load().getHostPaths());
    }

    @Test
    void aFileBrokenMeanwhileIsLeftAsItIs() throws Exception {
        write("searchPaths:\n- /a\n");
        var waiting = SpawnConfig.load();
        var broken = "claude:\n  accounts:\n    work: {apiKey: x\n";
        write(broken);
        waiting.setSearchPaths(List.of("/b"));
        var refused = assertThrows(IllegalStateException.class, waiting::save);

        assertTrue(refused.getMessage().contains("nothing was saved"), refused.getMessage());
        assertEquals(broken, Files.readString(SpawnConfig.file()));
    }

    /** The read, the merge and the write are one step to other saves. */
    @Test
    void savesAtOnceLoseNothing() throws Exception {
        int savers = 16;
        var go = new CountDownLatch(1);
        try (var threads = Executors.newFixedThreadPool(savers)) {
            List<Future<?>> saves = new ArrayList<>();
            for (int i = 0; i < savers; i++) {
                var path = "/path" + i;
                var config = SpawnConfig.load();
                config.setSearchPaths(List.of(path));
                saves.add(threads.submit(() -> {
                    go.await();
                    config.save();
                    return null;
                }));
            }
            go.countDown();
            for (var save : saves) save.get();
        }
        assertEquals(savers, SpawnConfig.load().getSearchPaths().size());
    }
}
