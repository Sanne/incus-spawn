package dev.incusspawn.command;

import dev.incusspawn.config.NamespaceAccounts;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.proxy.InheritedProof;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static dev.incusspawn.command.IsolatedHome.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code isx account remove}, {@code default} and {@code rename} (#2608): the account menu's
 * 'x', 'd' and 'n' as commands, run on the menu's own code. Before them, a namespace's only
 * account could not be removed at all, since the menu offers 'x' only beside a second one.
 */
@ExtendWith(IsolatedHome.class)
class AccountEditCommandsTest {

    private static final String ONE_GEMINI_KEY = """
            gemini:
              accounts:
                default:
                  apiKey: "AIza-no-quota"
              default: default
            """;

    private static final String TWO_ACCOUNTS = """
            github:
              accounts:
                personal:
                  token: "ghp_personal"
                acme:
                  token: "ghp_acme"
              default: personal
            """;

    private static String said(RecordingOutput.Work body) {
        var recorded = RecordingOutput.during(body);
        var text = new StringBuilder();
        for (var event : recorded.events()) {
            if (event.msg() != null) text.append(event.text()).append('\n');
        }
        return text.toString();
    }

    @Test
    void removesTheOnlyAccountOfANamespaceAndSaysWhatStopsWorking() throws Exception {
        var config = seed(ONE_GEMINI_KEY);
        var exit = new int[1];
        var out = said(() -> exit[0] = AccountCommand.remove(new AccountMenuTest.StubbedInit(), config,
                "gemini=default", false, ScriptedPrompts.lines("y")));
        assertEquals(0, exit[0], out);
        assertEquals(List.of(), NamespaceAccounts.names(SpawnConfig.load(), "gemini"));
        assertEquals("", saved("gemini.accounts.default.apiKey"));
        assertTrue(out.contains("This is the last gemini account that works."), out);
    }

    @Test
    void withoutATerminalRemoveRefusesUnlessToldToSkipTheQuestion() throws Exception {
        var config = seed(ONE_GEMINI_KEY);
        var init = new AccountMenuTest.StubbedInit();
        var exit = new int[1];
        var out = said(() -> exit[0] = AccountCommand.remove(init, config, "gemini=default", false, null));
        assertEquals(1, exit[0], out);
        assertUnchanged(ONE_GEMINI_KEY);

        assertEquals(0, AccountCommand.remove(init, config, "gemini=default", true, null));
        assertEquals("", saved("gemini.accounts.default.apiKey"));
    }

    @Test
    void declinedRemoveKeepsTheAccountAndNamesWhatUsesIt() throws Exception {
        var config = seed(TWO_ACCOUNTS);
        var init = new AccountMenuTest.StubbedInit().pin("review-1", "github", "acme");
        init.templates.put("github=acme", List.of("tpl-acme"));
        var exit = new int[1];
        var out = said(() -> exit[0] = AccountCommand.remove(init, config, "github=acme", false, ScriptedPrompts.lines("")));
        assertEquals(0, exit[0], "declining is not an error");
        assertTrue(out.contains("review-1 (github=acme)") && out.contains("tpl-acme"), out);
        assertUnchanged(TWO_ACCOUNTS);
    }

    @Test
    void removingTheDefaultMovesItToTheAccountLeft() throws Exception {
        var config = seed(TWO_ACCOUNTS);
        var init = new AccountMenuTest.StubbedInit().following("box", true);
        assertEquals(0, AccountCommand.remove(init, config, "github=personal", false, ScriptedPrompts.lines("y")));
        assertEquals("acme", saved("github.default"));
        assertEquals(List.of("box"), init.refreshed, "a running follower takes the new default's identity");
    }

    /** As Claude's menu did before it shared this code: the default never lands on an incomplete account. */
    @Test
    void removingTheDefaultSkipsAnIncompleteAccount() throws Exception {
        var config = seed("""
                claude:
                  accounts:
                    half:
                      type: vertex
                    work:
                      type: api-key
                      apiKey: "sk-ant-api03-work"
                    client:
                      type: oauth
                      oauthToken: "sk-ant-oat01-client"
                  default: work
                """);
        assertEquals(0, AccountCommand.remove(new AccountMenuTest.StubbedInit(), config, "claude=work", true, null));
        assertEquals("client", saved("claude.default"));
    }

    /** The reviewer's case: a dotted name was reported removed and stayed in config.yaml. */
    @Test
    void removesAnAccountWhoseNameHoldsADot() throws Exception {
        var config = seed("""
                claude:
                  accounts:
                    work:
                      type: api-key
                      apiKey: "sk-ant-api03-work"
                    my.work:
                      type: api-key
                      apiKey: "sk-ant-api03-personal"
                  default: work
                """);
        assertEquals(0, AccountCommand.remove(new AccountMenuTest.StubbedInit(), config, "claude=my.work", true, null));
        assertEquals(List.of("work"), NamespaceAccounts.names(SpawnConfig.load(), "claude"));
        assertEquals("sk-ant-api03-work", saved("claude.accounts.work.apiKey"));
    }

    /** A removed ChatGPT account's host session ends with it, so a later 'work' does not serve its token. */
    @Test
    void removingAChatGptAccountEndsItsSession() throws Exception {
        var config = seed("""
                openai:
                  accounts:
                    work:
                      type: chatgpt
                    other:
                      type: chatgpt
                  default: other
                """);
        var store = new dev.incusspawn.proxy.ChatGptSessionStore();
        store.create("work", new dev.incusspawn.proxy.ChatGptSessionStore.Tokens("id-fixture", "access-fixture", "refresh-fixture", "acct"));
        store.create("other", new dev.incusspawn.proxy.ChatGptSessionStore.Tokens("id-fixture", "access-fixture", "refresh-fixture", "acct"));
        assertEquals(0, AccountCommand.remove(new AccountMenuTest.StubbedInit(), config, "openai=work", true, null));
        assertNull(store.read("work"), "its refresh token must not stay on disk");
        assertNotNull(store.read("other"), "another account's session stays");
    }

    /** A renamed Google account keeps its host session under the new name, so it stays signed in. */
    @Test
    void renamingAGoogleAccountMovesItsSession() throws Exception {
        var config = seed("""
                gemini:
                  accounts:
                    g:
                      type: google
                  default: g
                """);
        var store = new dev.incusspawn.proxy.GoogleSessionStore();
        var before = store.create("g", new dev.incusspawn.proxy.GoogleSessionStore.Tokens("access-fixture", "refresh-fixture", 0, "me@example.com", dev.incusspawn.proxy.GoogleAccounts.UNIFIED_CLIENT_ID));
        assertEquals(0, AccountCommand.rename(new AccountMenuTest.StubbedInit(), config, "gemini=g", "home"));
        assertNull(store.read("g"));
        var after = store.read("home");
        assertNotNull(after, "the renamed account is still signed in");
        assertEquals(before.sessionId(), after.sessionId());
    }

    @Test
    void anAccountThatIsNotConfiguredIsAnError() throws Exception {
        var config = seed(TWO_ACCOUNTS);
        var init = new AccountMenuTest.StubbedInit();
        assertEquals(1, AccountCommand.remove(init, config, "github=nope", true, null));
        assertEquals(1, AccountCommand.remove(init, config, "github", true, null));
        assertEquals(1, AccountCommand.makeDefault(init, config, "github=nope", null));
        assertEquals(1, AccountCommand.rename(init, config, "github=nope", "x"));
        assertUnchanged(TWO_ACCOUNTS);
    }

    /** Only a hand-edited config.yaml holds such a key, and no tool reads it: an error, never a crash. */
    @Test
    void anAccountUnderANameNoNamespaceCanHaveIsAnError() throws Exception {
        var config = seed("""
                "my ns":
                  accounts:
                    acme:
                      token: ghp_acme
                """);
        var init = new AccountMenuTest.StubbedInit();
        for (var out : List.of(
                said(() -> assertEquals(1, AccountCommand.remove(init, config, "my ns=acme", true, null))),
                said(() -> assertEquals(1, AccountCommand.makeDefault(init, config, "my ns=acme", null))),
                said(() -> assertEquals(1, AccountCommand.rename(init, config, "my ns=acme", "x"))))) {
            assertTrue(out.contains("there is no my ns account named 'acme'"), out);
        }
    }

    @Test
    void defaultMovesTheDefault() throws Exception {
        var config = seed(TWO_ACCOUNTS);
        assertEquals(0, AccountCommand.makeDefault(new AccountMenuTest.StubbedInit(), config, "github=acme", null));
        assertEquals("acme", saved("github.default"));
    }

    /** With no default: line the first account serves, so naming it changes nothing and asks nothing. */
    @Test
    void defaultOfTheAccountThatAlreadyServesSucceedsWithoutATerminal() throws Exception {
        var seeded = """
                github:
                  accounts:
                    personal:
                      token: "ghp_personal"
                    acme:
                      token: "ghp_acme"
                """;
        var config = seed(seeded);
        var init = new AccountMenuTest.StubbedInit().following("box", false);
        assertEquals(0, AccountCommand.makeDefault(init, config, "github=personal", null));
        assertUnchanged(seeded);
    }

    /**
     * An account that serves only because the default: line names an incomplete one is written
     * as the default, so completing the other account later does not take the default back.
     */
    @Test
    void defaultOfAnAccountServingInPlaceOfAnIncompleteDefaultWritesTheLine() throws Exception {
        var config = seed("""
                claude:
                  accounts:
                    half:
                      type: vertex
                    work:
                      type: api-key
                      apiKey: "sk-ant-api03-work"
                  default: half
                """);
        var init = new AccountMenuTest.StubbedInit().following("box", false);
        assertEquals(0, AccountCommand.makeDefault(init, config, "claude=work", null));
        assertEquals("work", saved("claude.default"));
    }

    /** Instances that follow the default are never moved unasked. */
    @Test
    void defaultWithFollowersNeedsATerminal() throws Exception {
        var config = seed(TWO_ACCOUNTS);
        var init = new AccountMenuTest.StubbedInit().following("box", false);
        assertEquals(1, AccountCommand.makeDefault(init, config, "github=acme", null));
        assertUnchanged(TWO_ACCOUNTS);

        assertEquals(0, AccountCommand.makeDefault(init, config, "github=acme", ScriptedPrompts.lines("k")));
        assertEquals("acme", saved("github.default"));
        assertEquals(List.of("box:github=personal"), init.pinned, "k keeps it on the old default");
    }

    /** A follower built for another auth mode is named before the default moves, since its requests would be refused. */
    @Test
    void defaultNamesTheFollowersTheNewAccountCannotServe() throws Exception {
        var config = seed("""
                claude:
                  accounts:
                    work:
                      type: api-key
                      apiKey: "sk-ant-api03-work"
                    cloud:
                      type: vertex
                      cloudMlRegion: "us-east5"
                      vertexProjectId: "acme-ai"
                  default: work
                """);
        var init = new AccountMenuTest.StubbedInit().following("box", false);
        init.baked.put("box", java.util.Map.of("claude", "api-key"));
        var out = said(() -> assertEquals(0,
                AccountCommand.makeDefault(init, config, "claude=cloud", ScriptedPrompts.lines("k"))));
        assertTrue(out.contains("box was built for another auth mode than 'cloud'"), out);
        assertEquals("cloud", saved("claude.default"));
    }

    /** Another command removes the account during the question, so the save moves the default (#3618). */
    @Test
    void defaultNamesTheOneSavedWhenTheAccountWasRemovedMeanwhile() throws Exception {
        var out = defaultAcmeAfterRemoving("acme");
        assertTrue(out.contains("Default account is now 'personal'."), out);
        assertFalse(out.contains("Default account is now 'acme'."), out);
        assertEquals("personal", saved("github.default"));
    }

    @Test
    void defaultNamesNoneWhenEveryAccountWasRemovedMeanwhile() throws Exception {
        var out = defaultAcmeAfterRemoving("acme", "personal");
        assertTrue(out.contains("no github account is left"), out);
        assertFalse(out.contains("Default account is now"), out);
    }

    private static String defaultAcmeAfterRemoving(String... accounts) throws Exception {
        var config = seed(TWO_ACCOUNTS);
        var other = SpawnConfig.load();
        for (var account : accounts) NamespaceAccounts.remove(other, "github", account);
        other.save();
        return said(() -> assertEquals(0,
                AccountCommand.makeDefault(new AccountMenuTest.StubbedInit(), config, "github=acme", null)));
    }

    /**
     * Inside an instance, {@code inherit} is set as {@code default: inherit} in config.yaml is
     * (#3146), with no account of that name to find, and for a namespace with no account at all.
     */
    @Test
    void defaultInheritInsideAnInstanceWritesTheLine(@TempDir Path dir) throws Exception {
        var config = seed("{}");
        nested(dir, true, () -> {
            var out = said(() -> assertEquals(0, AccountCommand.makeDefault(new AccountMenuTest.StubbedInit(), config, "claude=inherit", null)));
            assertTrue(out.contains("Default account is now 'inherit'."), out);
        });
        assertEquals("inherit", saved("claude.default"));
    }

    /** Instances following the default move onto the outer instance's account only when asked. */
    @Test
    void defaultInheritWithFollowersAsksAsAnyDefaultDoes(@TempDir Path dir) throws Exception {
        var config = seed(TWO_ACCOUNTS);
        var init = new AccountMenuTest.StubbedInit().following("box", false);
        nested(dir, true, () -> {
            assertEquals(1, AccountCommand.makeDefault(init, config, "github=inherit", null));
            assertUnchanged(TWO_ACCOUNTS);
            assertEquals(0, AccountCommand.makeDefault(init, config, "github=inherit", ScriptedPrompts.lines("k")));
        });
        assertEquals("inherit", saved("github.default"));
        assertEquals(List.of("box:github=personal"), init.pinned, "k keeps it on the old default");
    }

    /** With no account serving the followers now, there is none to keep them on: k is not offered. */
    @Test
    void defaultInheritWithNoAccountOffersNoKeep(@TempDir Path dir) throws Exception {
        var config = seed("{}");
        var init = new AccountMenuTest.StubbedInit().following("box", false);
        nested(dir, true, () -> assertEquals(0,
                AccountCommand.makeDefault(init, config, "claude=inherit", ScriptedPrompts.lines("k", ""))));
        assertEquals("inherit", saved("claude.default"));
        assertEquals(List.of(), init.pinned, "nothing is pinned to an account that does not exist");
    }

    /** Outside an instance there is nothing to inherit from, and the refusal says so. */
    @Test
    void defaultInheritOutsideAnInstanceIsRefusedWithTheReason(@TempDir Path dir) throws Exception {
        var config = seed(TWO_ACCOUNTS);
        nested(dir, false, () -> {
            var out = said(() -> assertEquals(1, AccountCommand.makeDefault(new AccountMenuTest.StubbedInit(), config, "github=inherit", null)));
            assertTrue(out.contains("not running in an isx instance"), out);
        });
        assertUnchanged(TWO_ACCOUNTS);
    }

    /** A namespace no tool declares is refused, as a typo in it would otherwise be written. */
    @Test
    void defaultInheritOfANamespaceNoToolDeclaresIsRefused(@TempDir Path dir) throws Exception {
        var config = seed(TWO_ACCOUNTS);
        nested(dir, true, () -> {
            var out = said(() -> assertEquals(1, AccountCommand.makeDefault(new AccountMenuTest.StubbedInit(), config, "githb=inherit", null)));
            assertTrue(out.contains("githb"), out);
        });
        assertUnchanged(TWO_ACCOUNTS);
    }

    private static void nested(Path dir, boolean nested, ThrowingRunnable body) throws Exception {
        var property = InheritedProof.SECRET_FILE_PROPERTY;
        var original = System.getProperty(property);
        var file = dir.resolve("instance-secret");
        if (nested) Files.writeString(file, "11".repeat(32) + "\n");
        System.setProperty(property, file.toString());
        try {
            body.run();
        } finally {
            if (original == null) System.clearProperty(property);
            else System.setProperty(property, original);
        }
    }

    private interface ThrowingRunnable { void run() throws Exception; }

    /** Not knowing who follows the default is not knowing that nobody does. */
    @Test
    void defaultWithoutATerminalRefusesWhenIncusCannotBeAsked() throws Exception {
        var config = seed(TWO_ACCOUNTS);
        var init = new AccountMenuTest.StubbedInit();
        init.incusDown = true;
        assertEquals(1, AccountCommand.makeDefault(init, config, "github=acme", null));
        assertUnchanged(TWO_ACCOUNTS);
    }

    /** With a terminal, a failed listing is said, and the default changes only on a yes. */
    @Test
    void defaultWithATerminalAsksWhenIncusCannotBeAsked() throws Exception {
        var config = seed(TWO_ACCOUNTS);
        var init = new AccountMenuTest.StubbedInit();
        init.incusDown = true;
        var out = said(() -> assertEquals(0, AccountCommand.makeDefault(init, config, "github=acme", ScriptedPrompts.lines(""))));
        assertTrue(out.contains("cannot tell which follow the github default"), out);
        assertUnchanged(TWO_ACCOUNTS);

        assertEquals(0, AccountCommand.makeDefault(init, config, "github=acme", ScriptedPrompts.lines("y")));
        assertEquals("acme", saved("github.default"));
    }

    @Test
    void removeSaysWhenIncusCannotBeAsked() throws Exception {
        var config = seed(TWO_ACCOUNTS);
        var init = new AccountMenuTest.StubbedInit();
        init.incusDown = true;
        var out = said(() -> AccountCommand.remove(init, config, "github=acme", true, null));
        assertTrue(out.contains("cannot name the ones that use 'acme'"), out);
    }

    @Test
    void renameRePointsPinnedInstancesAndTheDefault() throws Exception {
        var config = seed(TWO_ACCOUNTS);
        var init = new AccountMenuTest.StubbedInit().pin("review-1", "github", "personal");
        assertEquals(0, AccountCommand.rename(init, config, "github=personal", "home"));
        assertEquals("home", saved("github.default"));
        assertEquals("ghp_personal", saved("github.accounts.home.token"));
        assertEquals(List.of("github:personal->home"), init.renames);
    }

    @Test
    void renameRefusesANameTheMenuWouldRefuse() throws Exception {
        var config = seed(TWO_ACCOUNTS);
        var init = new AccountMenuTest.StubbedInit();
        assertEquals(1, AccountCommand.rename(init, config, "github=personal", "acme"));
        // A session's directory is named after the account, and macOS does not tell case apart
        assertEquals(1, AccountCommand.rename(init, config, "github=personal", "Acme"));
        var out = said(() -> assertEquals(1, AccountCommand.rename(init, config, "github=personal", "Personal")));
        assertTrue(out.contains("cannot change only in case"), out);
        assertEquals(1, AccountCommand.rename(init, config, "github=personal", "inherit"));
        assertEquals(1, AccountCommand.rename(init, config, "github=personal", "a b"));
        // A dotted name would be read as nested keys: listed, yet given no credential
        assertEquals(1, AccountCommand.rename(init, config, "github=personal", "my.work"));
        // A session's directory is named after the account, and needs a letter or digit first
        assertEquals(1, AccountCommand.rename(init, config, "github=personal", "_x"));
        // ... and at most 128 characters, or its session could be neither stored nor moved
        assertEquals(1, AccountCommand.rename(init, config, "github=personal", "a".repeat(129)));
        assertUnchanged(TWO_ACCOUNTS);
    }

    /** Moving the default onto a classic token names the Copilot CLI templates that follow it (#3211). */
    @Test
    void defaultOntoAClassicTokenWarnsForCopilotTemplates() throws Exception {
        var config = seed("""
                github:
                  accounts:
                    fine: { token: "github_pat_fine" }
                    classic: { token: "ghp_classic" }
                  default: fine
                """);
        var images = java.nio.file.Files.createDirectories(dev.incusspawn.Environment.configDir().resolve("images"));
        java.nio.file.Files.writeString(images.resolve("tpl-copilot.yaml"), "name: tpl-copilot\ntools: [copilot]\n");
        var out = new RecordingOutput();

        try (var bound = dev.incusspawn.util.BuildOutput.bind(out)) {
            assertEquals(0, AccountCommand.makeDefault(new AccountMenuTest.StubbedInit(), config, "github=classic", null));
        }

        assertEquals("classic", saved("github.default"));
        var warned = out.warnings().stream().filter(w -> w.contains("Copilot CLI")).toList();
        assertEquals(1, warned.size(), out.warnings().toString());
        assertTrue(warned.getFirst().contains("'classic'"), warned.getFirst());
    }
}
