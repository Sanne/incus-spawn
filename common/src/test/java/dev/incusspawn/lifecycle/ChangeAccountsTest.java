package dev.incusspawn.lifecycle;

import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.config.AccountResolver;
import dev.incusspawn.config.AccountSelection;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.incusspawn.config.Jjq;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** The one path by which 'isx account set/unset' and the TUI change an instance's accounts. */
@ExtendWith(TempHome.class)
class ChangeAccountsTest {


    private static final String CONFIG = """
            claude:
              accounts:
                personal:
                  type: oauth
                  oauthToken: "sk-ant-oat01-x"
                other-sub:
                  type: oauth
                  oauthToken: "sk-ant-oat01-y"
                acme:
                  type: api-key
                  apiKey: "sk-ant-api-x"
              default: personal
            github:
              accounts:
                me:
                  token: "ghp_me"
                bot:
                  token: "ghp_bot"
              default: me
            """;

    private static final String NAME = "review-1";

    private static FakeIncusDaemon daemon(Map<String, String> config) {
        return new FakeIncusDaemon().container(NAME, config);
    }

    private static String get(FakeIncusDaemon daemon, String key) {
        var value = daemon.instance(NAME).path("config").path(key);
        return value.isMissingNode() || value.isNull() ? null : value.asText();
    }

    private static Map<String, String> change(FakeIncusDaemon daemon, Map<String, String> changes) throws Exception {
        var config = Jjq.spawnConfig(CONFIG);
        return InstanceLifecycle.changeAccounts(daemon.client(), InstanceName.of(NAME), config,
                dev.incusspawn.config.AccountSelection.namespaceSetups(config), changes, RecordingOutput.QUIET).pins();
    }

    @Test
    void pinningMergesWithWhatIsAlreadyPinned() throws Exception {
        var daemon = daemon(Map.of(Metadata.accountKey("github"), "bot"));
        var after = change(daemon, Map.of("claude", "other-sub"));
        assertEquals(Map.of("github", "bot", "claude", "other-sub"), after);
        assertEquals("bot", get(daemon, Metadata.accountKey("github")), "naming one namespace must not unpin another");
        assertEquals("other-sub", get(daemon, Metadata.accountKey("claude")));
    }

    @Test
    void aNullAccountRemovesThePinRatherThanBlankingIt() throws Exception {
        var daemon = daemon(Map.of(Metadata.accountKey("github"), "bot",
                Metadata.accountKey("claude"), "personal"));
        var changes = new HashMap<String, String>();
        changes.put("github", null);
        var after = change(daemon, changes);
        assertEquals(Map.of("claude", "personal"), after);
        assertNull(get(daemon, Metadata.accountKey("github")));
    }

    @Test
    void anUnknownAccountIsRefusedBeforeAnythingIsWritten() throws Exception {
        var daemon = daemon(Map.of());
        daemon.clearRequests();
        assertThrows(AccountResolver.UnknownAccountException.class,
                () -> change(daemon, Map.of("github", "ghost")));
        assertTrue(daemon.requests().stream().noneMatch(r -> r.startsWith("PATCH") || r.startsWith("PUT")),
                daemon.requests().toString());
        assertEquals(0, TempHome.proxySignals(), "nothing changed, so there is nothing for the proxy to re-read");
    }

    /**
     * A change tells the proxy -- through the test home's stand-in, never the developer's own
     * running proxy, which signalling for real would reach (#871).
     */
    @Test
    void aChangeSignalsTheProxyOnce() throws Exception {
        var daemon = daemon(Map.of(Metadata.accountKey("github"), "bot"));
        change(daemon, Map.of("github", "me"));
        assertEquals(1, TempHome.proxySignals());
    }

    /** Built for a Pro/Max token: an API-key account would need a different environment. */
    @Test
    void aClaudeModeTheBuildDidNotBakeIsRefused() throws Exception {
        var daemon = daemon(Map.of(Metadata.accountIdentityKey("claude"), "oauth"));
        var e = assertThrows(AccountSelection.InvalidSelectionException.class,
                () -> change(daemon, Map.of("claude", "acme")));
        assertTrue(e.getMessage().contains("'api-key'"), e.getMessage());
        assertNull(get(daemon, Metadata.accountKey("claude")));
    }

    /** Unpinning is refused on the same grounds: the default may be the other mode. */
    @Test
    void unpinningToADefaultOfAnotherModeIsRefused() throws Exception {
        var daemon = daemon(Map.of(Metadata.accountIdentityKey("claude"), "api-key",
                Metadata.accountKey("claude"), "acme"));
        var changes = new LinkedHashMap<String, String>();
        changes.put("claude", null);
        var e = assertThrows(AccountSelection.InvalidSelectionException.class, () -> change(daemon, changes));
        assertTrue(e.getMessage().contains("the default account"), e.getMessage());
        assertEquals("acme", get(daemon, Metadata.accountKey("claude")));
    }

    /** Explicitly choosing the account a template pinned makes it the user's choice. */
    @Test
    void reChoosingATemplatesAccountRecordsItAsExplicit() throws Exception {
        var daemon = daemon(Map.of(Metadata.accountKey("github"), "bot",
                Metadata.accountOriginKey("github"), "template:tpl-acme"));
        change(daemon, Map.of("github", "bot"));
        assertEquals("bot", get(daemon, Metadata.accountKey("github")));
        assertEquals("explicit", get(daemon, Metadata.accountOriginKey("github")));
    }

    @Test
    void noChangeWritesNothing() throws Exception {
        var daemon = daemon(Map.of(Metadata.accountKey("github"), "bot",
                Metadata.accountOriginKey("github"), "explicit"));
        daemon.clearRequests();
        change(daemon, Map.of("github", "bot"));
        assertTrue(daemon.requests().stream().noneMatch(r -> r.startsWith("PATCH") || r.startsWith("PUT")),
                daemon.requests().toString());
    }

    @Test
    void aChangeIsRecordedAsExplicitAndLeavesOtherOriginsAlone() throws Exception {
        var daemon = daemon(Map.of(Metadata.accountKey("github"), "bot",
                Metadata.accountOriginKey("github"), "template:tpl-acme"));
        change(daemon, Map.of("claude", "other-sub"));
        assertEquals("explicit", get(daemon, Metadata.accountOriginKey("claude")));
        assertEquals("template:tpl-acme", get(daemon, Metadata.accountOriginKey("github")),
                "a pin nobody touched keeps who chose it");
    }

    @Test
    void unpinningRemovesTheOriginWithThePin() throws Exception {
        var daemon = daemon(Map.of(Metadata.accountKey("github"), "bot",
                Metadata.accountOriginKey("github"), "explicit"));
        var changes = new HashMap<String, String>();
        changes.put("github", null);
        change(daemon, changes);
        assertNull(get(daemon, Metadata.accountKey("github")));
        assertNull(get(daemon, Metadata.accountOriginKey("github")));
    }

    /** A pin nobody is changing does not block changing another, even when it is broken. */
    @Test
    void aBrokenPinElsewhereDoesNotBlockAChange() throws Exception {
        var daemon = daemon(Map.of(Metadata.accountKey("github"), "removed-since",
                Metadata.accountIdentityKey("github"), "removed-since",
                Metadata.accountIdentityKey("claude"), "oauth"));
        var after = change(daemon, Map.of("claude", "other-sub"));
        assertEquals("other-sub", after.get("claude"));
        assertEquals("removed-since", after.get("github"), "left as it was, for the user to repair");
    }

    /** ...and the change that repairs it goes through too. */
    @Test
    void aBrokenPinCanBeRepaired() throws Exception {
        var daemon = daemon(Map.of(Metadata.accountKey("github"), "removed-since"));
        var changes = new HashMap<String, String>();
        changes.put("github", null);
        change(daemon, changes);
        assertNull(get(daemon, Metadata.accountKey("github")));
    }

    /**
     * Moving an instance whose template has Copilot CLI onto a GitHub account holding a classic
     * token warns, naming the account, and still makes the move (#3211).
     */
    @Test
    void movingACopilotInstanceOntoAClassicTokenWarns() throws Exception {
        var images = dev.incusspawn.config.ImageDef.userImagesDir();
        java.nio.file.Files.createDirectories(images);
        java.nio.file.Files.writeString(images.resolve("tpl-copilot.yaml"), "name: tpl-copilot\ntools: [copilot]\n");
        var daemon = daemon(Map.of(Metadata.PROFILE, "tpl-copilot"));
        var config = Jjq.spawnConfig(CONFIG);
        var out = new RecordingOutput();

        var after = InstanceLifecycle.changeAccounts(daemon.client(), InstanceName.of(NAME), config,
                AccountSelection.namespaceSetups(config), Map.of("github", "bot"), out).pins();

        assertEquals("bot", after.get("github"), "the token stays in use: the move is made");
        var warnings = out.events(RecordingOutput.Kind.WARN);
        assertEquals(1, warnings.size(), out.events().toString());
        assertTrue(warnings.getFirst().msg().contains("Copilot CLI") && warnings.getFirst().msg().contains("'bot'"),
                warnings.getFirst().msg());
    }

    @Test
    void movingAnotherNamespaceDoesNotRepeatTheClassicTokenWarning() throws Exception {
        var images = dev.incusspawn.config.ImageDef.userImagesDir();
        java.nio.file.Files.createDirectories(images);
        java.nio.file.Files.writeString(images.resolve("tpl-copilot.yaml"), "name: tpl-copilot\ntools: [copilot, claude]\n");
        var daemon = daemon(Map.of(Metadata.PROFILE, "tpl-copilot"));
        var config = Jjq.spawnConfig(CONFIG);
        var out = new RecordingOutput();

        InstanceLifecycle.changeAccounts(daemon.client(), InstanceName.of(NAME), config,
                AccountSelection.namespaceSetups(config), Map.of("claude", "other-sub"), out);

        assertEquals(List.of(), out.events(RecordingOutput.Kind.WARN));
    }

    /** As {@code isx account add} keeping an instance on the default it follows: nothing moved, so nothing is said. */
    @Test
    void pinningTheAccountAlreadyFollowedDoesNotWarn() throws Exception {
        var images = dev.incusspawn.config.ImageDef.userImagesDir();
        java.nio.file.Files.createDirectories(images);
        java.nio.file.Files.writeString(images.resolve("tpl-copilot.yaml"), "name: tpl-copilot\ntools: [copilot]\n");
        var daemon = daemon(Map.of(Metadata.PROFILE, "tpl-copilot"));
        var config = Jjq.spawnConfig(CONFIG);
        var out = new RecordingOutput();

        InstanceLifecycle.changeAccounts(daemon.client(), InstanceName.of(NAME), config,
                AccountSelection.namespaceSetups(config), Map.of("github", "me"), out);

        assertEquals("me", get(daemon, Metadata.accountKey("github")));
        assertEquals(List.of(), out.events(RecordingOutput.Kind.WARN));
    }

    /** {@code github} accounts 'classic' and 'fine', with {@code defaultAccount} the default. */
    private static dev.incusspawn.config.SpawnConfig githubDefault(String defaultAccount) throws Exception {
        return Jjq.spawnConfig("""
                github:
                  accounts:
                    classic: { token: "ghp_classic" }
                    fine: { token: "github_pat_fine" }
                  default: %s
                """.formatted(defaultAccount));
    }

    /**
     * An unset leaves the instance on the default, whatever its template's {@code accounts:} say:
     * the warning reads the pins after the change, not the template's layer under them.
     */
    private static List<RecordingOutput.Event> unsetGithub(String templateAccount, String pinned,
                                                          String defaultAccount) throws Exception {
        var images = dev.incusspawn.config.ImageDef.userImagesDir();
        java.nio.file.Files.createDirectories(images);
        java.nio.file.Files.writeString(images.resolve("tpl-copilot.yaml"),
                "name: tpl-copilot\ntools: [copilot]\naccounts:\n  github: " + templateAccount + "\n");
        var daemon = daemon(Map.of(Metadata.PROFILE, "tpl-copilot", Metadata.accountKey("github"), pinned));
        var config = githubDefault(defaultAccount);
        var out = new RecordingOutput();
        var changes = new HashMap<String, String>();
        changes.put("github", null);
        InstanceLifecycle.changeAccounts(daemon.client(), InstanceName.of(NAME), config,
                AccountSelection.namespaceSetups(config), changes, out);
        return out.events(RecordingOutput.Kind.WARN);
    }

    @Test
    void unsettingOntoAClassicDefaultWarnsThoughTheTemplateChoosesAnother() throws Exception {
        var warnings = unsetGithub("fine", "fine", "classic");
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().msg().contains("'classic'"), warnings.getFirst().msg());
    }

    @Test
    void unsettingOntoAFineGrainedDefaultDoesNotWarnThoughTheTemplateChoosesAClassicOne() throws Exception {
        assertEquals(List.of(), unsetGithub("classic", "classic", "fine"));
    }

    /**
     * An account change reads the instance once before its write, for its pins, their origins and
     * the template the warning checks, and once after it, for its status: a start in between must
     * not be missed. A stopped one is then read no more.
     */
    @Test
    void anAccountChangeReadsTheInstanceOnceBeforeItsWriteAndOnceAfter() throws Exception {
        var images = dev.incusspawn.config.ImageDef.userImagesDir();
        java.nio.file.Files.createDirectories(images);
        java.nio.file.Files.writeString(images.resolve("tpl-copilot.yaml"), "name: tpl-copilot\ntools: [copilot]\n");
        var daemon = new FakeIncusDaemon().instance(NAME, "container", "Stopped", Map.of(Metadata.PROFILE, "tpl-copilot"));
        var config = Jjq.spawnConfig(CONFIG);

        InstanceLifecycle.changeAccounts(daemon.client(), InstanceName.of(NAME), config,
                AccountSelection.namespaceSetups(config), Map.of("github", "bot"), new RecordingOutput());

        var instance = "/1.0/instances/" + NAME;
        assertEquals(List.of("GET " + instance, "PATCH " + instance, "GET " + instance),
                daemon.requests().stream().filter(r -> r.endsWith(" " + instance)).toList());
    }

    private static final String OPENAI = """
            openai:
              accounts:
                key: { apiKey: "sk-one" }
                key2: { apiKey: "sk-two" }
                oss-pro: { type: chatgpt }
                sso: { type: chatgpt }
              default: key
            """;

    /** What moving {@link #NAME} to the openai {@code account} says of its next start, or null. */
    private static String openaiNote(String status, Map<String, String> instanceConfig, String account) throws Exception {
        var config = Jjq.spawnConfig(OPENAI);
        var daemon = new FakeIncusDaemon().instance(NAME, "container", status, instanceConfig);
        var change = InstanceLifecycle.changeAccounts(daemon.client(), InstanceName.of(NAME), config,
                AccountSelection.namespaceSetups(config), Map.of("openai", account), RecordingOutput.QUIET);
        assertEquals("Stopped".equals(status), change.stopped());
        return change.atStart().get("openai");
    }

    /** The {@code chatgpt-session} stamp a start leaves for {@code account}, signed in here. */
    private static String deliveredSession(String account) {
        var session = new dev.incusspawn.proxy.ChatGptSessionStore().create(account,
                new dev.incusspawn.proxy.ChatGptSessionStore.Tokens("id", "access", "refresh", "acct"));
        return account + ":" + session.sessionId();
    }

    /** A start delivers the ChatGPT session, so a running instance's Codex has it only after one (#3348). */
    @Test
    void aRunningInstanceMovedToChatGptIsToldToStopAndStart() throws Exception {
        deliveredSession("oss-pro");
        assertEquals("Codex in review-1 will use the openai account 'oss-pro' only after you stop and start review-1:"
                + " run 'isx stop review-1', then 'isx start review-1'."
                + " Then start a new Codex session in it and enter /status to check the account.",
                openaiNote("Running", Map.of(), "oss-pro"));
    }

    @Test
    void aStoppedInstanceMovedToChatGptUsesItWhenItNextStarts() throws Exception {
        deliveredSession("oss-pro");
        assertEquals("Codex in review-1 will use the openai account 'oss-pro' when review-1 next starts.",
                openaiNote("Stopped", Map.of(), "oss-pro"));
    }

    /** A start delivers nothing for an account with no session, so a restart alone is not promised to help. */
    @Test
    void anAccountNotSignedInIsToldToSignInFirst() throws Exception {
        var signIn = "Run 'isx account add openai' to sign in the openai account 'oss-pro'";
        var until = ": Codex in review-1 cannot use it until then.";
        assertEquals(signIn + ", then 'isx stop review-1' and 'isx start review-1'" + until,
                openaiNote("Running", Map.of(), "oss-pro"));
        assertEquals(signIn + " before you start review-1" + until, openaiNote("Stopped", Map.of(), "oss-pro"));
    }

    @Test
    void leavingADeliveredChatGptSessionNeedsAStartToo() throws Exception {
        var delivered = Map.of(Metadata.CHATGPT_SESSION, deliveredSession("sso"));
        assertNotNull(openaiNote("Running", delivered, "key"));
        assertNotNull(openaiNote("Running", delivered, "oss-pro"));
    }

    /** Asked again before the restart, the pin is unchanged and the start is still owed. */
    @Test
    void repeatingAMoveWhoseStartIsOwedSaysItAgain() throws Exception {
        assertNotNull(openaiNote("Running", Map.of(Metadata.accountKey("openai"), "oss-pro",
                Metadata.accountOriginKey("openai"), "explicit"), "oss-pro"));
    }

    /** A later sign-in made a new session, which the running instance does not hold. */
    @Test
    void movingBackToTheDeliveredSessionNeedsAStartOnlyOnceItWasReplaced() throws Exception {
        var delivered = Map.of(Metadata.CHATGPT_SESSION, deliveredSession("sso"));
        assertNull(openaiNote("Running", delivered, "sso"));
        deliveredSession("sso");
        assertNotNull(openaiNote("Running", delivered, "sso"));
    }

    @Test
    void oneApiKeyForAnotherTakesEffectOnTheNextRequest() throws Exception {
        assertNull(openaiNote("Running", Map.of(), "key2"));
        assertNull(openaiNote("Stopped", Map.of(), "key2"));
    }

    /** The build records Codex as a tool its template lists, not among the YAML tools it holds whole. */
    @Test
    void onlyAnInstanceBuiltWithCodexIsToldAboutIt() throws Exception {
        assertNotNull(openaiNote("Running", Map.of(Metadata.BUILD_SOURCE, buildListing("codex")), "oss-pro"));
        assertNull(openaiNote("Running", Map.of(Metadata.BUILD_SOURCE, buildListing("pi")), "oss-pro"));
    }

    @Test
    void piNeedsAStartForOpenAiAsDefaultOrAdditionalProvider() throws Exception {
        deliveredSession("oss-pro");
        for (var params : java.util.List.of(Map.of("provider", "openai"), Map.of("providers", "openai google"))) {
            var pi = new dev.incusspawn.config.BuildSource.ToolInstance("pi", params);
            var build = dev.incusspawn.config.BuildSource.fromJson(buildListing("pi"));
            build.setToolInstances(Map.of("pi", pi));
            var metadata = Map.of(Metadata.BUILD_SOURCE, build.toJson());
            var note = openaiNote("Running", metadata, "oss-pro");
            assertTrue(note.startsWith("Pi in review-1"));
            assertTrue(note.contains("isx stop review-1"));
            assertFalse(note.contains("Codex"));
            assertTrue(openaiNote("Stopped", metadata, "oss-pro").contains("next starts"));
        }
    }

    private static String buildListing(String tool) throws Exception {
        var images = dev.incusspawn.config.ImageDef.userImagesDir();
        java.nio.file.Files.createDirectories(images);
        java.nio.file.Files.writeString(images.resolve("tpl-agent.yaml"), "name: tpl-agent\ntools: [" + tool + "]\n");
        var def = dev.incusspawn.config.ImageDef.loadAll(warning -> { }).get("tpl-agent");
        return new dev.incusspawn.config.BuildSource(Map.of("tpl-agent", def), Map.of(), Map.of(), Map.of()).toJson();
    }
}
