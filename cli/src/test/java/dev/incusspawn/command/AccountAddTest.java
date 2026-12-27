package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.config.SpawnConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.util.regex.Pattern;

import static dev.incusspawn.command.IsolatedHome.*;
import static dev.incusspawn.util.BuildOutput.stripAnsi;
import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code isx account add} configures one credential with the step {@code isx init} runs for it,
 * and runs nothing else: no package, firewall or service step, so no sudo (#1469).
 */
@ExtendWith(IsolatedHome.class)
class AccountAddTest {

    private static final Pattern COUNTER = Pattern.compile("\\[(\\d+)/(\\d+)]");

    /** Init whose credential steps read {@code prompts}; every other step would fail the test. */
    static final class ScriptedInit extends InitCommand {
        Prompts prompts;

        @Override
        Prompts prompts() {
            return prompts;
        }

        @Override
        int runHostQuiet(String... command) {
            throw new AssertionError("account add ran a host command: " + String.join(" ", command));
        }
    }

    private record Run(int exit, String out, String err) {}

    /** The exit code, and what the flow reported, split as a terminal splits it. */
    private static Run add(String credential, Prompts prompts) {
        var init = new ScriptedInit();
        init.prompts = prompts;
        var exit = new int[1];
        var reported = InitStepOutputTest.capture(() -> exit[0] = init.addCredential(credential));
        return new Run(exit[0], stripAnsi(reported.out()), stripAnsi(reported.err()));
    }

    /** A user's own YAML tool, owning the namespace {@code acmeCloud}, as init would find it. */
    private static void acme() throws Exception {
        var dir = Files.createDirectories(Environment.configDir().resolve("tools"));
        Files.writeString(dir.resolve("acme.yaml"), """
                name: acme
                description: Acme Cloud CLI
                proxy:
                  config-namespace: acmeCloud
                  configuration:
                    api-key:
                      config-path: "apiKey"
                      description: Acme API key
                      secret: true
                """);
    }

    @Test
    void theNamespaceRunsThatCredentialsStepAlone() throws Exception {
        acme();
        var prompts = new ScriptedPrompts().secret("acme-secret");

        var run = add("acmeCloud", prompts);

        assertEquals(0, run.exit(), run.err());
        prompts.assertFullyConsumed();
        assertEquals("acme-secret", saved("acmeCloud.accounts.default.apiKey"));
        var counter = COUNTER.matcher(run.out());
        assertTrue(counter.find(), run.out());
        assertEquals("[1/1]", counter.group(), run.out());
        assertFalse(counter.find(), "only one step: " + run.out());
        assertFalse(run.out().contains("Credential Setup"), run.out());
    }

    @Test
    void theToolNameWorksToo() throws Exception {
        acme();
        var prompts = new ScriptedPrompts().secret("acme-secret");

        assertEquals(0, add("acme", prompts).exit());
        assertEquals("acme-secret", saved("acmeCloud.accounts.default.apiKey"));
    }

    /** A configured credential opens on init's account menu, so named accounts are added the same way. */
    @Test
    void aSecondAccountIsAddedThroughTheSameMenu() throws Exception {
        acme();
        seed("acmeCloud:\n  apiKey: \"acme-first\"\n");
        var prompts = new ScriptedPrompts().line("a", "work").secret("acme-work");

        assertEquals(0, add("acmeCloud", prompts).exit());
        prompts.assertFullyConsumed();
        assertEquals("acme-first", saved("acmeCloud.accounts.default.apiKey"));
        assertEquals("acme-work", saved("acmeCloud.accounts.work.apiKey"));
    }

    /** A user's own tool that spends GitHub's token beside a key of its own (#3861). */
    private static void both() throws Exception {
        var dir = Files.createDirectories(Environment.configDir().resolve("tools"));
        Files.writeString(dir.resolve("both.yaml"), """
                name: both
                proxy:
                  configuration:
                    git: { config-path: github.token, description: Borrowed GitHub token, secret: true }
                    other: { config-path: widgets.key, description: Widgets key, secret: true }
                  auth:
                    - { domains: [api.both.example], type: bearer, token: "${git}" }
                    - { domains: [widgets.both.example], type: bearer, token: "${other}" }
                """);
    }

    /** A key another namespace's account holds, flat or under accounts:, is used and never asked for (#3861). */
    @ParameterizedTest
    @ValueSource(strings = {
            "github:\n  accounts:\n    default:\n      token: ghp_saved\n",
            "github:\n  accounts:\n    work:\n      token: ghp_saved\n  default: work\n",
            "github:\n  token: ghp_saved\n"})
    void aBorrowedKeyAnAccountHoldsIsNotAskedFor(String github) throws Exception {
        both();
        seed(github);
        var before = SpawnConfig.load().tree().getField("github").toJsonString();
        var prompts = new ScriptedPrompts().secret("widgets-secret");

        var run = add("both", prompts);

        assertEquals(0, run.exit(), run.err());
        prompts.assertFullyConsumed();
        assertEquals(before, SpawnConfig.load().tree().getField("github").toJsonString());
        assertEquals("widgets-secret", saved("widgets.key"));
        assertTrue(run.out().contains("Borrowed GitHub token: comes from your GitHub account."), run.out());
        assertTrue(run.out().contains("Widgets key saved on"), run.out());
        assertFalse(run.out().contains("ghp_"), run.out());
    }

    /** An inherited key is in no account of this host, so the step names neither one nor a command for it. */
    @Test
    void anInheritedKeyIsSaidToComeFromTheOuterInstance() throws Exception {
        both();
        seed("github:\n  default: inherit\n");
        var prompts = new ScriptedPrompts().secret("widgets-secret");

        var run = add("both", prompts);

        prompts.assertFullyConsumed();
        assertTrue(run.out().contains("Borrowed GitHub token: comes from the instance isx runs in."), run.out());
        assertFalse(run.out().contains("GitHub account"), run.out());
        assertFalse(run.out().contains("isx account add github"), run.out());
        assertEquals("", saved("github.token"));
    }

    /** With no account to borrow from, the key is still asked for, and the tool's own flat key can still be replaced. */
    @Test
    void aBorrowedKeyNoAccountHoldsIsAskedFor() throws Exception {
        both();
        seed("widgets:\n  key: widgets-old\n");
        var prompts = new ScriptedPrompts().secret("ghp_typed").line("n").secret("widgets-new");

        assertEquals(0, add("both", prompts).exit());
        prompts.assertFullyConsumed();
        assertEquals("ghp_typed", saved("github.token"));
        assertEquals("widgets-new", saved("widgets.key"));
    }

    /** A user's own tool with the one {@code configuration:} block given, indented as it stands in the file. */
    private static void borrower(String configuration) throws Exception {
        var dir = Files.createDirectories(Environment.configDir().resolve("tools"));
        Files.writeString(dir.resolve("borrower.yaml"), """
                name: borrower
                proxy:
                  configuration:
                """ + configuration.indent(4) + """
                  auth:
                    - { domains: [api.borrower.example], type: bearer, token: "${key}" }
                """);
    }

    /** A ChatGPT sign-in holds no API key, so it supplies none to a tool that needs one. */
    @Test
    void aSignInSuppliesNoKeyToBorrow() throws Exception {
        borrower("key: { config-path: openai.apiKey, description: OpenAI key, secret: true }");
        seed("openai:\n  accounts:\n    default:\n      type: chatgpt\n");
        var prompts = new ScriptedPrompts().secret("sk-typed");

        var run = add("borrower", prompts);

        assertEquals(0, run.exit(), run.err());
        prompts.assertFullyConsumed();
        assertFalse(run.out().contains("comes from your"), run.out());
        assertEquals("sk-typed", saved("openai.apiKey"));
        assertEquals("chatgpt", saved("openai.accounts.default.type"));
    }

    /** A setting the tool keeps under another tool's namespace is its own, so its step can still replace it. */
    @Test
    void aKeyTheNamespacesToolDoesNotDeclareCanBeReplaced() throws Exception {
        borrower("""
                key: { config-path: github.token, description: GitHub token, secret: true }
                team: { config-path: github.team, description: Team }""");
        seed("github:\n  team: old\n  accounts:\n    default:\n      token: ghp_saved\n");
        var prompts = new ScriptedPrompts().line("n", "new");

        assertEquals(0, add("borrower", prompts).exit());
        prompts.assertFullyConsumed();
        assertEquals("new", saved("github.team"));
    }

    /** Nor is one held in an account borrowed: the GitHub step never asks for it, so this step does. */
    @Test
    void aKeyInAnAccountTheNamespacesToolDoesNotDeclareIsAskedFor() throws Exception {
        borrower("key: { config-path: github.mcpKey, description: MCP key, secret: true }");
        seed("github:\n  accounts:\n    default:\n      token: ghp_saved\n      mcpKey: mcp-saved\n");
        var prompts = new ScriptedPrompts().secret("mcp-typed");

        var run = add("borrower", prompts);

        prompts.assertFullyConsumed();
        assertFalse(run.out().contains("isx account add github"), run.out());
        assertEquals("mcp-typed", saved("github.mcpKey"));
    }

    /** A list of keys left empty beside a borrowed key is reported as skipped, as a plain key is. */
    @Test
    void anEmptyListOfKeysBesideABorrowedKeyIsSaidToBeSkipped() throws Exception {
        borrower("""
                key: { config-path: github.token, description: GitHub token, secret: true }
                servers:
                  config-path: widgetServers
                  description: Widgets servers
                  for-each:
                    host: { description: Server host }
                    access-key: { config-path: accessKey, description: Access key, secret: true }""");
        seed("github:\n  accounts:\n    default:\n      token: ghp_saved\n");
        var prompts = new ScriptedPrompts().line("");

        var run = add("borrower", prompts);

        prompts.assertFullyConsumed();
        assertTrue(run.out().contains("Skipped the Widgets servers."), run.out());
        assertFalse(run.out().contains("stays as it was"), run.out());
    }

    /** With a borrowed credential in use, leaving another key blank does not skip the consent after it. */
    @Test
    void aConsentIsAskedWhileABorrowedKeyIsInUse() throws Exception {
        borrower("""
                key: { config-path: github.token, description: GitHub token, secret: true }
                extra: { config-path: widgets.key, description: Widgets key, secret: true }
                licence: { config-path: widgets.licence, description: Accept the licence, type: confirm }""");
        seed("github:\n  accounts:\n    default:\n      token: ghp_saved\n");
        var prompts = new ScriptedPrompts().secret("").line("y");

        assertEquals(0, add("borrower", prompts).exit());
        prompts.assertFullyConsumed();
        assertEquals("true", saved("widgets.licence"));
    }

    /** The order of the two keys does not matter: a borrowed one after the blank one still leads to the consent. */
    @Test
    void aConsentIsAskedWhenTheBorrowedKeyFollowsASkippedOne() throws Exception {
        borrower("""
                extra: { config-path: widgets.key, description: Widgets key, secret: true }
                key: { config-path: github.token, description: GitHub token, secret: true }
                licence: { config-path: widgets.licence, description: Accept the licence, type: confirm }""");
        seed("github:\n  accounts:\n    default:\n      token: ghp_saved\n");
        var prompts = new ScriptedPrompts().secret("").line("y");

        assertEquals(0, add("borrower", prompts).exit());
        prompts.assertFullyConsumed();
        assertEquals("true", saved("widgets.licence"));
    }

    /** A flat key beside accounts is in none of them, so the owner's step cannot replace it and this one can. */
    @Test
    void aFlatKeyBesideAccountsCanBeReplaced() throws Exception {
        borrower("key: { config-path: claude.apiKey, description: Claude key, secret: true }");
        seed("claude:\n  apiKey: sk-old\n  accounts:\n    signedin:\n      type: oauth\n      oauthToken: token-saved\n  default: signedin\n");
        var prompts = new ScriptedPrompts().line("n").secret("sk-new");

        assertEquals(0, add("borrower", prompts).exit());
        prompts.assertFullyConsumed();
        assertEquals("sk-new", saved("claude.apiKey"));
    }

    /** What an instance inherits is the namespace's credential, never a setting only the borrowing tool declares. */
    @Test
    void aKeyTheNamespacesToolDoesNotDeclareIsNotInherited() throws Exception {
        borrower("""
                key: { config-path: github.token, description: GitHub token, secret: true }
                team: { config-path: github.team, description: Team }""");
        seed("github:\n  team: old\n  default: inherit\n");
        var prompts = new ScriptedPrompts().line("n", "new");

        assertEquals(0, add("borrower", prompts).exit());
        prompts.assertFullyConsumed();
        assertEquals("new", saved("github.team"));
    }

    /** Skipping the tool's own key names that key, and leaves the account it borrows from alone. */
    @Test
    void skippingTheOtherKeyNamesItAlone() throws Exception {
        both();
        seed("github:\n  accounts:\n    default:\n      token: ghp_saved\n");
        var prompts = new ScriptedPrompts().secret("");

        var run = add("both", prompts);

        prompts.assertFullyConsumed();
        assertTrue(run.out().contains("Skipped the Widgets key."), run.out());
        assertEquals("", saved("github.token"));
        assertEquals("", saved("widgets.key"));
    }

    /** Without a name it is init's credential menu, then the steps picked there. */
    @Test
    void withoutANameItOffersInitsCredentialMenu() throws Exception {
        acme();
        var run = add(null, ScriptedPrompts.lines(""));

        assertEquals(0, run.exit(), run.err());
        assertTrue(run.out().contains("Credential Setup"), run.out());
        assertTrue(run.out().contains("Acme Cloud CLI"), run.out());
        assertNothingSaved();
    }

    @Test
    void anUnknownNameIsRefusedWithTheNamesThereAre() throws Exception {
        acme();
        var run = add("nope", new ScriptedPrompts());

        assertEquals(1, run.exit());
        assertTrue(run.err().contains("'isx account add' does not know 'nope'"), run.err());
        assertTrue(run.err().contains("acmeCloud (acme)"), run.err());
        assertTrue(run.err().contains("github (gh)"), run.err());
        assertTrue(run.err().contains("claude"), run.err());
        assertNothingSaved();
    }

    /** A tool with a step in a namespace another step owns is reached, and listed, by its own name. */
    @Test
    void aToolInAnOwnedNamespaceIsListedByItsName() throws Exception {
        var dir = Files.createDirectories(Environment.configDir().resolve("tools"));
        Files.writeString(dir.resolve("aider.yaml"), """
                name: aider
                proxy:
                  config-namespace: openai
                  configuration:
                    org: { config-path: org, description: OpenAI organization, secret: true }
                """);
        var run = add("nope", new ScriptedPrompts());

        assertTrue(run.err().contains(" aider,"), run.err());
        assertFalse(run.err().contains("openai (aider)"), run.err());
        assertTrue(run.err().contains("openai (codex)"), run.err());
    }

    /** A tool that borrows another's credential has no step: its owner's is the one to run. */
    @Test
    void aToolThatBorrowsItsCredentialIsNotAName() throws Exception {
        var run = add("copilot", new ScriptedPrompts());

        assertEquals(1, run.exit());
        assertTrue(run.err().contains("copilot has no credential of its own."), run.err());
        assertTrue(run.err().contains("It uses github's: run 'isx account add github'."), run.err());
    }

    /** A tool that spends several others' credentials names every one, not only the first. */
    @Test
    void aToolThatBorrowsSeveralCredentialsNamesThemAll() throws Exception {
        var run = add("pi", new ScriptedPrompts());

        assertEquals(1, run.exit());
        var err = run.err().replaceAll("\\s+", " ");
        assertTrue(err.contains("pi has no credential of its own."), err);
        assertTrue(err.contains("It uses the credentials of claude, openai and gemini"), err);
    }

    @Test
    void withoutATerminalItSaysSoAndChangesNothing() throws Exception {
        acme();
        var run = add("acmeCloud", null);

        assertEquals(1, run.exit());
        assertTrue(run.err().contains("needs a terminal"), run.err());
        assertNothingSaved();
    }

    /**
     * With Copilot CLI as the preferred agent, 'd' moving the GitHub default onto a classic token
     * saves no token, so the GitHub step does not warn; the templates now on it are named, a
     * deprecated one left out as init's plan leaves it out (#3211).
     */
    @Test
    void movingTheDefaultOntoAClassicTokenWarnsForCopilotTemplates() throws Exception {
        seed("""
                preferred-agent: copilot
                github:
                  accounts:
                    fine: { token: "github_pat_fine" }
                    classic: { token: "ghp_classic" }
                  default: fine
                """);
        var images = Files.createDirectories(Environment.configDir().resolve("images"));
        Files.writeString(images.resolve("tpl-copilot.yaml"), "name: tpl-copilot\ntools: [copilot]\n");
        Files.writeString(images.resolve("tpl-old-copilot.yaml"),
                "name: tpl-old-copilot\ntools: [copilot]\ndeprecated: \"use tpl-copilot\"\n");
        var prompts = ScriptedPrompts.lines("d", "classic", "");

        var run = add("github", prompts);

        assertEquals(0, run.exit(), run.err());
        assertEquals("classic", saved("github.default"));
        assertTrue(run.err().contains("Copilot CLI does not take the token of GitHub account 'classic'"), run.err());
        assertTrue(run.err().contains("tpl-copilot"), run.err());
        assertFalse(run.err().contains("tpl-old-copilot"), "a deprecated template is not named: " + run.err());
    }

    /** The GitHub step's own warning hides GitHub's alone: a Claude account changed beside it is still warned about. */
    @Test
    void theGitHubStepsWarningDoesNotHideOneOfAClaudeSubscription() throws Exception {
        seed("""
                github: { token: "ghp_classic" }
                claude:
                  accounts:
                    max: { type: oauth, oauthToken: "sk-ant-oat01-x" }
                  default: max
                """);
        var images = Files.createDirectories(Environment.configDir().resolve("images"));
        Files.writeString(images.resolve("tpl-both.yaml"), "name: tpl-both\ntools: [copilot, opencode]\n");
        var before = dev.incusspawn.config.Jjq.spawnConfig("{}\n");

        var said = new dev.incusspawn.config.AccountWarnings();
        said.alreadySaid(new dev.incusspawn.tool.CopilotSetup().credentialWarning(
                dev.incusspawn.config.SpawnConfig.load(), java.util.Map.of(), java.util.Map.of()));

        var err = stripAnsi(InitStepOutputTest.capture(() -> InitCommand.warnOfChangedAccounts(before, said)).err());

        assertTrue(err.contains("Claude account 'max'"), err);
        assertFalse(err.contains("Copilot CLI does not take"), err);
    }
}
