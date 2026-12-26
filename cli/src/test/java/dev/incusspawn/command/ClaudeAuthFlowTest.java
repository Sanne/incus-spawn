package dev.incusspawn.command;

import dev.incusspawn.ai.AiHelpClient;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static dev.incusspawn.command.IsolatedHome.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code isx init}'s Claude step, end to end: environment detection, the account menu, the
 * auth-mode choice, verification, and what lands in config.yaml. Every assertion reads the file
 * back from disk.
 */
@ExtendWith(IsolatedHome.class)
class ClaudeAuthFlowTest {

    private static final String API_KEY = "sk-ant-api03-good";
    private static final String OAUTH_TOKEN = SpawnConfig.ClaudeConfig.OAUTH_TOKEN_PREFIX + "good";

    private static final String ONE_LEGACY_KEY = """
            claude:
              apiKey: "sk-ant-api03-old"
            """;

    private static final String TWO_ACCOUNTS = """
            claude:
              accounts:
                personal:
                  type: api-key
                  apiKey: "sk-ant-api03-personal"
                client:
                  type: oauth
                  oauthToken: "sk-ant-oat01-client"
              default: client
            """;

    /** Answers verification and environment lookups from tables, built up by chaining. */
    static class FakeInit extends CredentialSetup {
        private final Map<String, String> env = new HashMap<>();
        private final Set<String> validKeys = new HashSet<>();
        private final Set<String> validOauth = new HashSet<>();
        private final Set<String> validVertex = new HashSet<>();
        private boolean hasClaudeCli;
        int setupTokenRuns;

        FakeInit acceptKey(String... keys) {
            validKeys.addAll(Set.of(keys));
            return this;
        }

        FakeInit acceptOauth(String token) {
            validOauth.add(token);
            return this;
        }

        FakeInit acceptVertex(String region, String projectId) {
            validVertex.add(region + "/" + projectId);
            return this;
        }

        FakeInit env(String name, String value) {
            env.put(name, value);
            return this;
        }

        /** Vertex selected through the environment, as Claude Code itself reads it. */
        FakeInit vertexEnv(String region, String projectId) {
            return env("CLAUDE_CODE_USE_VERTEX", "1")
                    .env("CLOUD_ML_REGION", region)
                    .env("ANTHROPIC_VERTEX_PROJECT_ID", projectId);
        }

        FakeInit withClaudeCli() {
            hasClaudeCli = true;
            return this;
        }

        @Override
        String env(String name) {
            return env.getOrDefault(name, "");
        }

        @Override
        AuthResult verifyAnthropicApiKey(String key) {
            // A key named "unreachable" is one whose check could not reach Anthropic
            if (key.contains("unreachable")) return AuthResult.unchecked("isx could not reach api.anthropic.com");
            return new AuthResult(validKeys.contains(key), "key checked");
        }

        @Override
        AuthResult checkAiHelpKey(SpawnConfig config, dev.incusspawn.ai.AiHelpClient.Target target) {
            var key = dev.incusspawn.config.AccountResolver.value(config,
                    dev.incusspawn.ai.AiHelpClient.namespace(target.provider()), target.accountName(), "apiKey");
            // A key named "unreachable" is one whose check could not reach the provider
            if (key.contains("unreachable")) return AuthResult.unchecked("isx could not reach api.openai.com: Connection refused");
            return new AuthResult(validKeys.contains(key), "API error (429): You exceeded your current quota.");
        }

        @Override
        AuthResult verifyOauthToken(String token) {
            return new AuthResult(validOauth.contains(token), "token checked");
        }

        @Override
        AuthResult verifyVertexConfig(String region, String projectId) {
            if (projectId.contains("unreachable")) return AuthResult.unchecked("isx could not reach Vertex AI");
            return new AuthResult(validVertex.contains(region + "/" + projectId), "vertex checked");
        }

        @Override
        boolean hostHasCommand(String command) {
            return "claude".equals(command) && hasClaudeCli;
        }

        /** What 'claude setup-token' printed that isx read: none unless set. */
        java.util.List<String> tokensRead = java.util.List.of();

        FakeInit readsTokens(String... tokens) {
            tokensRead = java.util.List.of(tokens);
            return this;
        }

        @Override
        java.util.List<String> runClaudeSetupToken() {
            setupTokenRuns++;
            return tokensRead;
        }
    }

    /** The saved Claude config, read back from disk. */
    private static SpawnConfig.ClaudeConfig savedClaude() {
        return SpawnConfig.load().getClaude();
    }

    /** The account instances use by default, as saved. */
    private static SpawnConfig.ClaudeAccount savedAccount() {
        return savedClaude().account();
    }

    private static Map<String, SpawnConfig.ClaudeAccount> savedAccounts() {
        return savedClaude().allAccounts();
    }

    /** First-time setup: no config yet. */
    private static void run(FakeInit init, ScriptedPrompts prompts) {
        run(init, new SpawnConfig(), prompts);
    }

    private static void run(FakeInit init, SpawnConfig config, ScriptedPrompts prompts) {
        init.setupClaudeAuth(config, prompts);
        prompts.assertFullyConsumed();
    }

    // ── first-time setup, one per auth mode ──────────────────────────────────────

    /**
     * #2492: the kind-of-account menu has the shared layout; "None for now" is one of its
     * options, and Enter asks again (#2528).
     */
    @Test
    void theAuthModeMenuUsesTheSharedLayout() {
        var prompts = new ScriptedPrompts().line("4");
        run(new FakeInit(), prompts);
        assertEquals(java.util.List.of(
                "Which kind of Claude account do you have?",
                "",
                "  1. An Anthropic API key",
                "     From the Claude Console, billed by use.",
                "  2. A Claude subscription (Pro, Max or Team)",
                "     Claude Code creates a token for it.",
                "  3. Google Cloud Vertex AI",
                "     Billed to your Google Cloud project.",
                "  4. None for now",
                "     Add one later with 'isx account add claude'.",
                "",
                "? Choice: "),
                prompts.conversation().stream().map(dev.incusspawn.util.BuildOutput::stripAnsi).toList());
    }

    @Test
    void aVerifiedApiKeyIsSaved() {
        run(new FakeInit().acceptKey(API_KEY), new ScriptedPrompts().line("1").secret(API_KEY));

        assertEquals(SpawnConfig.ClaudeAccountType.API_KEY, savedAccount().effectiveType());
        assertEquals(API_KEY, savedAccount().getApiKey());
    }

    @Test
    void aVerifiedOauthTokenIsSaved() {
        run(new FakeInit().acceptOauth(OAUTH_TOKEN), new ScriptedPrompts().line("2").secret(OAUTH_TOKEN));

        assertEquals(SpawnConfig.ClaudeAccountType.OAUTH, savedAccount().effectiveType());
        assertEquals(OAUTH_TOKEN, savedAccount().getOauthToken());
    }

    @Test
    void theOauthFlowOffersToRunSetupTokenWhenClaudeIsInstalled() {
        var init = new FakeInit().withClaudeCli().acceptOauth(OAUTH_TOKEN);
        run(init, new ScriptedPrompts().line("2", "").secret(OAUTH_TOKEN));

        assertEquals(1, init.setupTokenRuns);
        assertEquals(OAUTH_TOKEN, savedAccount().getOauthToken());
    }

    /** A token as long as real ones, so its shape passes. */
    private static final String READ_TOKEN = SetupTokenCaptureTest.TOKEN;

    /**
     * The token isx read from 'claude setup-token' is verified and saved, and no paste is asked
     * for (#2543): the first reading that verifies wins, a wrong join of a wrapped token included.
     */
    @Test
    void aTokenReadFromSetupTokenIsSavedWithoutAPaste() {
        var init = new FakeInit().withClaudeCli().acceptOauth(READ_TOKEN)
                .readsTokens(READ_TOKEN + "Store", READ_TOKEN);
        var out = RecordingOutput.during(() -> run(init, new ScriptedPrompts().line("2", "")));

        assertEquals(1, init.setupTokenRuns);
        assertEquals(READ_TOKEN, savedAccount().getOauthToken());
        var said = out.events().stream().map(RecordingOutput.Event::text).filter(java.util.Objects::nonNull).toList();
        assertTrue(said.stream().anyMatch(line -> line.startsWith("Token received, verified and saved on ")), said::toString);
        assertFalse(said.stream().anyMatch(line -> line.contains(READ_TOKEN)), "the token is never shown: " + said);
    }

    /** A token read that does not verify is said so, never saved, and the paste names what to copy. */
    @Test
    void aTokenReadThatDoesNotVerifyFallsBackToThePaste() {
        var init = new FakeInit().withClaudeCli().acceptOauth(READ_TOKEN).readsTokens(READ_TOKEN + "cut");
        var prompts = new ScriptedPrompts().line("2", "").secret("").line("s");
        var out = RecordingOutput.during(() -> run(init, prompts));

        assertNull(savedAccount(), "nothing unverified is saved without a yes");
        var said = out.events().stream().map(RecordingOutput.Event::text).filter(java.util.Objects::nonNull).toList();
        assertTrue(said.stream().anyMatch(line -> line.startsWith("The token isx read did not verify.")), said::toString);
        assertTrue(said.contains("The token above starts with 'sk-ant-oat01-'."), said::toString);
        assertTrue(prompts.conversation().stream().anyMatch(line -> line.contains("Paste the Claude token above, or Enter to go back")),
                prompts.conversation()::toString);
    }

    /** A reading too short to be whole is not checked, and the paste is asked for. */
    @Test
    void aCutTokenReadIsNotChecked() {
        var init = new FakeInit().withClaudeCli().acceptOauth(OAUTH_TOKEN).readsTokens(OAUTH_TOKEN);
        var out = RecordingOutput.during(() -> run(init, new ScriptedPrompts().line("2", "").secret("").line("s")));

        assertNull(savedAccount());
        var said = out.events().stream().map(RecordingOutput.Event::text).filter(java.util.Objects::nonNull).toList();
        assertTrue(said.contains("isx did not find the whole token on the screen."), said::toString);
    }

    /** No token read: the paste, which then saves as before. */
    @Test
    void noTokenReadAsksForThePaste() {
        var init = new FakeInit().withClaudeCli().acceptOauth(OAUTH_TOKEN);
        run(init, new ScriptedPrompts().line("2", "").secret(OAUTH_TOKEN));

        assertEquals(OAUTH_TOKEN, savedAccount().getOauthToken());
    }

    /**
     * Saving a subscription asks nothing more: AI Help asks for an account that can answer where
     * it is first used, so 'isx account add claude' no longer offers an API key beside it (#2541).
     */
    @Test
    void savingASubscriptionAsksForNoApiKey() {
        var prompts = new ScriptedPrompts().line("2").secret(OAUTH_TOKEN);
        var out = RecordingOutput.during(() -> run(new FakeInit().acceptOauth(OAUTH_TOKEN), prompts));

        assertEquals(Set.of("default"), savedAccounts().keySet());
        assertEquals(OAUTH_TOKEN, savedAccount().getOauthToken());
        var said = out.events().stream().map(RecordingOutput.Event::text).filter(java.util.Objects::nonNull).toList();
        assertFalse(said.stream().anyMatch(line -> line.contains(AiHelpClient.API_CREDITS_URL)), said::toString);
    }

    /** Adding a subscription beside an API key asks nothing more either (#2541). */
    @Test
    void aSubscriptionBesideAnApiKeyAsksNothingMore() throws Exception {
        run(new FakeInit().acceptOauth(OAUTH_TOKEN), seed(ONE_LEGACY_KEY),
                new ScriptedPrompts().line("a", "work", "2").secret(OAUTH_TOKEN));

        assertEquals(Set.of("default", "work"), savedAccounts().keySet());
    }

    @Test
    void aVerifiedVertexConfigurationIsSaved() {
        run(new FakeInit().acceptVertex("us-east5", "my-project"),
                ScriptedPrompts.lines("3", "my-project", "us-east5"));

        assertEquals(SpawnConfig.ClaudeAccountType.VERTEX, savedAccount().effectiveType());
        assertEquals("us-east5", savedAccount().getCloudMlRegion());
        assertEquals("my-project", savedAccount().getVertexProjectId());
    }

    /** CI runs {@code isx init </dev/null}: every prompt hits EOF and nothing may be written. */
    @Test
    void closedStdinWritesNothing() {
        new FakeInit().setupClaudeAuth(new SpawnConfig(), new ScriptedPrompts());
        assertNothingSaved();
    }

    // ── verification failures ────────────────────────────────────────────────────

    @Test
    void aRejectedKeyIsNotSavedWhenTheUserGivesUp() {
        run(new FakeInit(), new ScriptedPrompts().line("1").secret("sk-ant-bad").line("s"));
        assertNothingSaved();
    }

    /** EOF at "try again?" must skip rather than loop forever re-asking for the key. */
    @Test
    void eofAtTheRetryQuestionSkips() {
        new FakeInit().setupClaudeAuth(new SpawnConfig(), new ScriptedPrompts().line("1").secret("sk-ant-bad"));
        assertNothingSaved();
    }

    /** A check that could not reach Anthropic need not cost the key (#1441): u saves it unverified. */
    @Test
    void saveAnywayKeepsAnUnverifiedKey() {
        run(new FakeInit(), new ScriptedPrompts().line("1").secret("sk-ant-unreachable").line("u"));
        assertEquals("sk-ant-unreachable", savedAccount().getApiKey());
    }

    /** An environment key whose check could not reach Anthropic is offered unverified, never dropped as rejected (#2528). */
    @Test
    void anUnreachableEnvironmentKeyCanBeSavedUnverified() {
        var prompts = ScriptedPrompts.lines("y");
        run(new FakeInit().env("ANTHROPIC_API_KEY", "sk-ant-unreachable"), prompts);
        assertEquals("sk-ant-unreachable", savedAccount().getApiKey());
        assertFalse(prompts.conversation().stream().anyMatch(l -> l.contains("did not verify")), prompts.conversation()::toString);
    }

    /** A key Anthropic rejected is never offered for saving: it would fail in every instance (#2528). */
    @Test
    void aRejectedKeyCannotBeSavedUnverified() {
        var prompts = new ScriptedPrompts().line("1").secret("sk-ant-bad").line("u", "s");
        run(new FakeInit(), prompts);
        assertNothingSaved();
        assertFalse(prompts.conversation().stream().anyMatch(l -> l.contains("save it unverified")), prompts.conversation()::toString);
    }

    @Test
    void retryingSavesTheKeyThatVerifies() {
        run(new FakeInit().acceptKey(API_KEY),
                new ScriptedPrompts().line("1").secret("sk-ant-bad").line("y").secret(API_KEY));
        assertEquals(API_KEY, savedAccount().getApiKey());
    }

    // ── credentials found in the environment ─────────────────────────────────────

    @Test
    void aVerifiedEnvironmentKeyIsSavedOnEnter() {
        run(new FakeInit().env("ANTHROPIC_API_KEY", API_KEY).acceptKey(API_KEY), ScriptedPrompts.lines(""));
        assertEquals(API_KEY, savedAccount().getApiKey());
    }

    @Test
    void decliningTheEnvironmentKeyFallsThroughToManualSetup() {
        var init = new FakeInit().env("ANTHROPIC_API_KEY", "sk-ant-from-env").acceptKey("sk-ant-from-env", API_KEY);
        run(init, new ScriptedPrompts().line("n", "1").secret(API_KEY));
        assertEquals(API_KEY, savedAccount().getApiKey());
    }

    @Test
    void aVerifiedEnvironmentVertexConfigIsSavedOnEnter() {
        run(new FakeInit().vertexEnv("us-east5", "my-project").acceptVertex("us-east5", "my-project"),
                ScriptedPrompts.lines(""));

        assertEquals(SpawnConfig.ClaudeAccountType.VERTEX, savedAccount().effectiveType());
        assertEquals("us-east5", savedAccount().getCloudMlRegion());
        assertEquals("my-project", savedAccount().getVertexProjectId());
    }

    /** Unverified, the environment config is saved only on an explicit yes; Enter means "set up manually". */
    @Test
    void anUnverifiedEnvironmentVertexConfigIsNotSavedOnEnter() {
        run(new FakeInit().vertexEnv("us-east5", "my-project"), ScriptedPrompts.lines("", "4"));
        assertNothingSaved();
    }

    @Test
    void anUncheckedEnvironmentVertexConfigCanBeSavedAnyway() {
        run(new FakeInit().vertexEnv("us-east5", "unreachable-project"), ScriptedPrompts.lines("y"));
        assertEquals("unreachable-project", savedAccount().getVertexProjectId());
    }

    /** Settings Vertex AI rejected would fail the same way in every instance: never offered unverified. */
    @Test
    void aRejectedEnvironmentVertexConfigIsNotOfferedUnverified() {
        run(new FakeInit().vertexEnv("us-east5", "my-project"), ScriptedPrompts.lines("4"));
        assertNothingSaved();
    }

    /** Half a Vertex config cannot be verified, so nothing is offered: straight to manual setup. */
    @Test
    void anIncompleteEnvironmentVertexConfigGoesStraightToManualSetup() {
        run(new FakeInit().vertexEnv("us-east5", "").acceptKey(API_KEY),
                new ScriptedPrompts().line("1").secret(API_KEY));
        assertEquals(API_KEY, savedAccount().getApiKey());
    }

    /** CLAUDE_CODE_USE_VERTEX wins over a key or token in the same environment, as it does for Claude Code. */
    @Test
    void vertexInTheEnvironmentTakesPrecedenceOverAKey() {
        var init = new FakeInit()
                .vertexEnv("us-east5", "my-project").acceptVertex("us-east5", "my-project")
                .env("ANTHROPIC_API_KEY", API_KEY).acceptKey(API_KEY);
        run(init, ScriptedPrompts.lines(""));

        assertEquals(SpawnConfig.ClaudeAccountType.VERTEX, savedAccount().effectiveType());
    }

    @Test
    void aVerifiedEnvironmentOauthTokenIsSavedOnEnter() {
        run(new FakeInit().env("CLAUDE_CODE_OAUTH_TOKEN", OAUTH_TOKEN).acceptOauth(OAUTH_TOKEN),
                ScriptedPrompts.lines(""));
        assertEquals(OAUTH_TOKEN, savedAccount().getOauthToken());
    }

    /** A rejected environment token is not offered for saving at all. */
    @Test
    void aRejectedEnvironmentOauthTokenGoesStraightToManualSetup() {
        run(new FakeInit().env("CLAUDE_CODE_OAUTH_TOKEN", OAUTH_TOKEN), ScriptedPrompts.lines("4"));
        assertNothingSaved();
    }

    /**
     * With several accounts, an environment credential replaces the default one and nothing
     * else -- the prompt says so, and the other accounts must survive.
     */
    @Test
    void anEnvironmentKeyReplacesOnlyTheDefaultAccount() throws Exception {
        run(new FakeInit().env("ANTHROPIC_API_KEY", API_KEY).acceptKey(API_KEY), seed(TWO_ACCOUNTS),
                ScriptedPrompts.lines(""));

        var accounts = savedAccounts();
        assertEquals(Set.of("personal", "client"), accounts.keySet());
        assertEquals(API_KEY, accounts.get("client").getApiKey());
        assertEquals("sk-ant-api03-personal", accounts.get("personal").getApiKey());
        assertEquals("client", savedClaude().getDefaultAccount());
    }

    // ── re-runs: the account menu ────────────────────────────────────────────────

    @Test
    void enterOnReRunLeavesTheFileUntouched() throws Exception {
        run(new FakeInit(), seed(ONE_LEGACY_KEY), ScriptedPrompts.lines(""));
        assertUnchanged(ONE_LEGACY_KEY);
    }

    @Test
    void addingAnAccountKeepsTheExistingOneAsDefault() throws Exception {
        run(new FakeInit().acceptOauth(OAUTH_TOKEN), seed(ONE_LEGACY_KEY),
                new ScriptedPrompts().line("a", "work", "2").secret(OAUTH_TOKEN));

        var accounts = savedAccounts();
        assertEquals("sk-ant-api03-old", accounts.get("default").getApiKey());
        assertEquals(OAUTH_TOKEN, accounts.get("work").getOauthToken());
        assertEquals("default", savedClaude().accountName());
    }

    @Test
    void abandoningANewAccountChangesNothing() throws Exception {
        run(new FakeInit(), seed(ONE_LEGACY_KEY), new ScriptedPrompts().line("a", "work", "1").secret("").line("4"));
        assertUnchanged(ONE_LEGACY_KEY);
    }

    @Test
    void anAccountNameAlreadyInUseIsRefused() throws Exception {
        // 'personal' is taken, so the name prompt asks again.
        run(new FakeInit().acceptKey(API_KEY), seed(TWO_ACCOUNTS),
                new ScriptedPrompts().line("a", "personal", "third", "1").secret(API_KEY));

        var accounts = savedAccounts();
        assertEquals("sk-ant-api03-personal", accounts.get("personal").getApiKey());
        assertEquals(API_KEY, accounts.get("third").getApiKey());
    }

    @Test
    void replaceAllLeavesASingleAccount() throws Exception {
        run(new FakeInit().acceptKey(API_KEY), seed(TWO_ACCOUNTS),
                new ScriptedPrompts().line("r", "1").secret(API_KEY));

        assertEquals(1, savedAccounts().size());
        assertEquals(API_KEY, savedAccount().getApiKey());
    }

    /** Only the credential collected afterwards writes; choosing 'r' alone must not wipe anything. */
    @Test
    void replaceAllAbandonedChangesNothing() throws Exception {
        run(new FakeInit(), seed(TWO_ACCOUNTS), ScriptedPrompts.lines("r", "4"));
        assertUnchanged(TWO_ACCOUNTS);
    }

    @Test
    void changingTheDefaultIsSavedImmediately() throws Exception {
        run(new FakeInit(), seed(TWO_ACCOUNTS), ScriptedPrompts.lines("d", "personal", ""));
        assertEquals("personal", savedClaude().getDefaultAccount());
    }

    @Test
    void removingTheDefaultAccountRepointsTheDefault() throws Exception {
        run(new FakeInit(), seed(TWO_ACCOUNTS), ScriptedPrompts.lines("x", "client", ""));

        assertEquals(Set.of("personal"), savedAccounts().keySet());
        assertEquals("personal", savedClaude().getDefaultAccount());
    }

    /**
     * The instances that follow the default are asked of the test's own Incus, never the host's:
     * with one following it, removing the default asks first (#1965).
     */
    @Test
    void removingTheDefaultAsksAboutTheInstancesFollowingIt() throws Exception {
        incus().container("follower", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE));

        var prompts = ScriptedPrompts.lines("x", "client", "n", "");
        run(new FakeInit(), seed(TWO_ACCOUNTS), prompts);

        assertTrue(prompts.conversation().contains("- follower"), prompts.conversation().toString());
        assertEquals(Set.of("personal", "client"), savedAccounts().keySet());
        assertEquals("client", savedClaude().getDefaultAccount());
    }

    /** The first account is made the default by isx, not by the person, so one set meanwhile stays (#3618). */
    @Test
    void theFirstAccountLeavesADefaultSetDuringTheQuestion() {
        var init = new FakeInit() {
            @Override
            AuthResult verifyAnthropicApiKey(String key) {
                var other = SpawnConfig.load();
                other.getClaude().putAccount("work", SpawnConfig.ClaudeAccount.ofApiKey("sk-ant-api03-work"));
                other.save();
                return super.verifyAnthropicApiKey(key);
            }
        };
        init.acceptKey(API_KEY);
        run(init, SpawnConfig.load(), new ScriptedPrompts().line("1").secret(API_KEY));

        assertEquals("work", saved("claude.default"));
        assertEquals(API_KEY, saved("claude.accounts.default.apiKey"));
        assertEquals("sk-ant-api03-work", saved("claude.accounts.work.apiKey"));
    }
}
