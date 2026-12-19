package dev.incusspawn.config;

import dev.incusspawn.tool.ClaudeSetup;
import dev.incusspawn.tool.GhSetup;
import dev.incusspawn.tool.ToolSetup;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** What {@code isx account show} reports: the account served per namespace, and why. */
class AccountUsageTest {


    private static final String CONFIG = """
            claude:
              accounts:
                personal:
                  type: oauth
                  oauthToken: "sk-ant-oat01-x"
                acme:
                  type: vertex
                  cloudMlRegion: europe-west1
                  vertexProjectId: acme-prod
              default: personal
            github:
              accounts:
                me:
                  token: "ghp_me"
                bot:
                  token: "ghp_bot"
                  email: "bot@acme.example"
              default: me
            """;

    private static Map<String, ToolSetup> setups() {
        var setups = new LinkedHashMap<String, ToolSetup>();
        setups.put("claude", new ClaudeSetup());
        setups.put("github", new GhSetup());
        return setups;
    }

    private static List<AccountUsage.Use> uses(Map<String, String> pins, Map<String, String> template)
            throws Exception {
        return uses(pins, Map.of(), template);
    }

    private static List<AccountUsage.Use> uses(Map<String, String> pins, Map<String, AccountOrigin> origins,
                                               Map<String, String> template) throws Exception {
        return AccountUsage.of(Jjq.spawnConfig(CONFIG), setups(), pins, origins, template,
                "review-1", Map.of());
    }

    private static AccountUsage.Use find(List<AccountUsage.Use> uses, String namespace) {
        return uses.stream().filter(u -> u.namespace().equals(namespace)).findFirst().orElseThrow();
    }

    /** Unpinned namespaces are reported too, as the account the default resolves to. */
    @Test
    void anInheritPinIsNotDescribedAsAnAccountOfThisHost() throws Exception {
        var config = Jjq.spawnConfig("""
                openai:
                  accounts:
                    keyed:
                      apiKey: sk-secret
                  default: keyed
                """);
        var uses = AccountUsage.of(config, Map.of("openai", new dev.incusspawn.tool.CodexSetup()),
                Map.of("openai", AccountResolver.INHERIT), Map.of(), Map.of(), "review-1", Map.of());
        var openai = find(uses, "openai");
        assertEquals(AccountResolver.INHERIT, openai.account());
        assertEquals("", openai.description(), "the parent's grant is no API key of this host");
    }

    @Test
    void anUnpinnedNamespaceShowsTheDefaultItFollows() throws Exception {
        var claude = find(uses(Map.of(), Map.of()), "claude");
        assertEquals("personal", claude.account());
        assertFalse(claude.pinned());
        assertEquals("Claude Pro/Max OAuth token", claude.description());
        assertFalse(claude.differsFromTemplate());
    }

    /** Who chose a pin is what was recorded, never inferred from whether it matches the template. */
    @Test
    void anExplicitChoiceOfTheTemplatesAccountIsStillExplicit() throws Exception {
        var claude = find(uses(Map.of("claude", "acme"), Map.of("claude", AccountOrigin.EXPLICIT),
                Map.of("claude", "acme")), "claude");
        assertEquals(AccountOrigin.EXPLICIT, claude.origin());
        assertTrue(claude.description().startsWith("Google Cloud Vertex AI"));
        assertTrue(AccountUsage.explainSource(claude, "tpl-acme", false).startsWith("Pinned by an explicit choice"));
    }

    @Test
    void aTemplatePinSaysWhichTemplateChoseIt() throws Exception {
        var claude = find(uses(Map.of("claude", "acme"), Map.of("claude", AccountOrigin.template("tpl-acme")),
                Map.of("claude", "acme")), "claude");
        assertEquals("Pinned by template tpl-acme's accounts: setting, copied onto this instance when it"
                + " was branched.", AccountUsage.explainSource(claude, "tpl-acme", false));
        assertEquals("Pinned by this template's own accounts: setting, when it was built.",
                AccountUsage.explainSource(claude, "tpl-acme", true));
    }

    /** Pinned before origins were recorded: say so, rather than guess who chose it. */
    @Test
    void anUnrecordedOriginIsNotGuessed() throws Exception {
        var claude = find(uses(Map.of("claude", "acme"), Map.of("claude", "acme")), "claude");
        assertEquals(AccountOrigin.UNKNOWN, claude.origin());
        assertEquals("Pinned before isx recorded who chose it; it is the account template tpl-acme chooses.",
                AccountUsage.explainSource(claude, "tpl-acme", false));
    }

    /** Edited since branching, or overridden: either way the instance does not follow it. */
    @Test
    void aPinDifferingFromTheTemplateIsFlagged() throws Exception {
        var github = find(uses(Map.of("github", "me"), Map.of("github", "bot")), "github");
        assertTrue(github.pinned());
        assertEquals("bot", github.templateAccount());
        assertTrue(github.differsFromTemplate());
    }

    /** A template pin added after branching does not reach the unpinned instance -- say so. */
    @Test
    void anUnpinnedInstanceOfATemplateThatNowPinsIsFlagged() throws Exception {
        var github = find(uses(Map.of(), Map.of("github", "bot")), "github");
        assertFalse(github.pinned());
        assertEquals("me", github.account());
        assertTrue(github.differsFromTemplate());
    }

    /** Fail closed, and visibly: a pin to a removed account is shown with why it fails. */
    @Test
    void aDanglingPinIsReportedWithItsProblem() throws Exception {
        var github = find(uses(Map.of("github", "gone"), Map.of()), "github");
        assertEquals("gone", github.account());
        assertTrue(github.pinned());
        assertTrue(github.problem().contains("'gone'"), github.problem());
        assertEquals("", github.description());
    }

    @Test
    void aTemplateNamingAMissingAccountIsReported() throws Exception {
        var github = find(uses(Map.of("github", "me"), Map.of("github", "renamed-away")), "github");
        assertTrue(github.templateProblem().contains("'renamed-away'"), github.templateProblem());
        assertEquals("", find(uses(Map.of(), Map.of("github", "bot")), "github").templateProblem());
    }

    @Test
    void theGitHubDescriptionNamesTheCommitEmailNotTheToken() throws Exception {
        var github = find(uses(Map.of("github", "bot"), Map.of()), "github");
        assertEquals("commits as bot@acme.example", github.description());
        assertFalse(github.description().contains("ghp_"));
    }

    @Test
    void aNamespaceWithNothingConfiguredIsLeftOut() throws Exception {
        var setups = setups();
        var config = Jjq.spawnConfig("claude:\n  apiKey: \"sk-ant-api-x\"\n");
        var uses = AccountUsage.of(config, setups, Map.of(), Map.of(), Map.of(), "review-1", Map.of());
        assertEquals(List.of("claude"), uses.stream().map(AccountUsage.Use::namespace).toList());
    }

    @Test
    void pinnedToListsTheInstancesUsingOneAccount() {
        var pins = new LinkedHashMap<String, Map<String, String>>();
        pins.put("a", Map.of("github", "bot"));
        pins.put("b", Map.of("github", "me", "claude", "bot"));
        pins.put("c", Map.of("github", "bot"));
        assertEquals(List.of("a", "c"), AccountUsage.pinnedTo(pins, "github", "bot"));
    }

    // ── which credentials a template's tools use ─────────────────────────────

    @Test
    void aTemplatesCredentialsComeFromItsToolsDownTheChain() throws Exception {
        var base = ImageDef.parseYaml("name: tpl-dev\ntools:\n  - gh\n");
        var child = ImageDef.parseYaml("name: tpl-ai\nparent: tpl-dev\ntools:\n  - pi\n");
        Map<String, ToolSetup> tools = Map.of("gh", new GhSetup(), "pi", new dev.incusspawn.tool.PiSetup());
        var defs = Map.of("tpl-dev", base, "tpl-ai", child);
        assertEquals(java.util.Set.of("github", "claude", "openai", "gemini"),
                AccountSelection.templateNamespaces(child, defs, tools::get));
    }

    @Test
    void aBorrowedCredentialCountsForTheToolThatBorrowsIt() {
        assertEquals(java.util.Set.of("github"), new dev.incusspawn.tool.CopilotSetup().credentialNamespaces());
        assertEquals(java.util.Set.of("claude"), new ClaudeSetup().credentialNamespaces());
    }

    // ── what the proxy refuses ─────────────────────────────────────────────────

    private static final String MODES = """
            claude:
              accounts:
                personal:
                  type: oauth
                  oauthToken: "sk-ant-oat01-x"
                other-sub:
                  type: oauth
                  oauthToken: "sk-ant-oat01-y"
                work:
                  type: api-key
                  apiKey: "sk-ant-api-x"
              default: work
            github:
              accounts:
                me:
                  token: "ghp_me"
                bot:
                  token: "ghp_bot"
              default: bot
            """;

    /** Built for Pro/Max, following a default that is now an API key: refused, with the fix. */
    @Test
    void aDefaultOfAnotherAuthModeIsRefusedWithAFix() throws Exception {
        var config = Jjq.spawnConfig(MODES);
        var refused = AccountSelection.servingMismatches(config, setups(), "review-1", Map.of(),
                Map.of("claude", "oauth", "github", "me"));
        assertEquals(java.util.Set.of("claude"), refused.keySet(),
                "github re-derives its identity, so a different account there is not a refusal");
        var message = refused.get("claude");
        assertTrue(message.contains("was built for claude 'oauth'"), message);
        assertTrue(message.contains("follows the global default"), message);
        assertTrue(message.contains("isx account set review-1 claude=personal (or other-sub)."), message);
    }

    @Test
    void aMatchingAccountOrAPinThatFitsIsServed() throws Exception {
        var config = Jjq.spawnConfig(MODES);
        assertTrue(AccountSelection.servingMismatches(config, setups(), "a", Map.of(),
                Map.of("claude", "api-key")).isEmpty());
        assertTrue(AccountSelection.servingMismatches(config, setups(), "b", Map.of("claude", "personal"),
                Map.of("claude", "oauth")).isEmpty(), "pinned to one it was built for");
    }

    @Test
    void theRefusalIsReportedByShowAsItsOwnProblem() throws Exception {
        var config = Jjq.spawnConfig(MODES);
        var claude = find(AccountUsage.of(config, setups(), Map.of(), Map.of(), Map.of(), "review-1",
                Map.of("claude", "oauth")), "claude");
        assertEquals("", claude.problem());
        assertTrue(claude.refusal().contains("isx account set review-1 claude=personal"), claude.refusal());
    }

    /** A refusal is scoped to the domains that spend that credential. */
    @Test
    void domainsMapToTheCredentialTheySpend() {
        var tools = new java.util.LinkedHashMap<String, ToolSetup>();
        tools.put("claude", new ClaudeSetup());
        tools.put("gh", new GhSetup());
        tools.put("copilot", new dev.incusspawn.tool.CopilotSetup());
        var byDomain = AccountSelection.namespacesByDomain(tools);
        assertEquals(java.util.Set.of("claude"), byDomain.forDomain("api.anthropic.com"));
        assertEquals(java.util.Set.of("github"), byDomain.forDomain("api.github.com"),
                "GitHub declares *.github.com");
        assertEquals(java.util.Set.of("github"), byDomain.forDomain("github.com"));
        assertTrue(byDomain.forDomain("example.com").isEmpty());
    }

    /** A domain under several entries spends each one's namespaces, in one order on every run. */
    @Test
    void aDomainSpendsItsExactEntryThenEachPatternInOrder() {
        var declared = new java.util.LinkedHashMap<String, java.util.Set<String>>();
        declared.put("api.example.com", new java.util.LinkedHashSet<>(List.of("beta", "alpha")));
        declared.put("*.example.com", new java.util.LinkedHashSet<>(List.of("gamma", "alpha")));
        declared.put("*.api.example.com", new java.util.LinkedHashSet<>(List.of("delta")));
        declared.put("*.other.com", new java.util.LinkedHashSet<>(List.of("epsilon")));
        var byDomain = new AccountSelection.DomainNamespaces(declared);

        assertEquals(List.of("beta", "alpha", "gamma"), List.copyOf(byDomain.forDomain("api.example.com")));
        assertEquals(List.of("gamma", "alpha", "delta"), List.copyOf(byDomain.forDomain("v1.api.example.com")));
        assertEquals(List.of("gamma", "alpha"), List.copyOf(byDomain.forDomain("www.example.com")));
        assertTrue(byDomain.forDomain("example.com").isEmpty(), "*.example.com does not cover example.com itself");
        assertTrue(byDomain.forDomain(null).isEmpty());
    }
}
