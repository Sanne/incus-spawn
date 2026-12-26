package dev.incusspawn.command;

import dev.incusspawn.config.GitIdentity;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The first run's account step for the agents that are not Claude Code (#2528), run with the real
 * credential steps: what a Pi, Copilot, Antigravity CLI or Bob Shell user is told and asked.
 */
@ExtendWith(IsolatedHome.class)
class InitFirstRunAccountsTest {

    /** No credential in the environment, no browser, no gh login. */
    static class Host extends CredentialSetup {
        @Override String env(String name) { return ""; }
        @Override boolean hostHasCommand(String command) { return false; }
        @Override boolean openUrl(String url) { return false; }
        @Override boolean ghCliLoggedIn() { return false; }
        @Override String readGhAuthToken() { return null; }
    }

    static class Init extends InitCommand {
        /** The host's switch for AppArmor's user namespace restriction: missing, whatever the computer running the test has. */
        @Override java.nio.file.Path hostFile(String path) {
            return HostSetup.USERNS_RESTRICTION.equals(path) ? java.nio.file.Path.of("/nonexistent/userns-restriction") : super.hostFile(path);
        }
        Prompts prompts;
        @Override Prompts prompts() { return prompts; }
        @Override List<HostAgentProbe.HostAgent> probeAgents() { return List.of(); }
        @Override String ghLogin() { return null; }
        @Override GitIdentity hostGitIdentity() { return null; }
        @Override boolean continuedInGroup() { return false; }
        @Override void startDownloadsAhead(ToolSetup agent) { }
        /** So a Mac running the test is not asked for the VM's memory, which no script here answers. */
        @Override boolean vmRunning() { return true; }
    }

    /** The questions for {@code agent}, chosen from the list, then answered with {@code answers} and end of input. */
    private static List<String> ask(String agent, ScriptedPrompts answers, Init init) {
        init.credentials = new Host();
        return askWith(agent, answers, init);
    }

    /** As {@link #ask}, with the credential steps the test gave {@code init}. */
    private static List<String> askWith(String agent, ScriptedPrompts answers, Init init) {
        // As the list shows them with no agent found on this computer
        var agents = InitCommand.agentsInListOrder(init.codingAgentTools(), java.util.Set.of());
        var number = agents.indexOf(agents.stream().filter(a -> a.name().equals(agent)).findFirst().orElseThrow()) + 1;
        var prompts = ScriptedPrompts.lines(String.valueOf(number));
        init.prompts = new Prompts() {
            boolean chosen;
            @Override public String readLine() {
                if (chosen) return answers.readLine();
                chosen = true;
                return prompts.readLine();
            }
            @Override public char[] readPassword() { return answers.readPassword(); }
        };
        return RecordingOutput.during(init::askFirstRunQuestions).lines();
    }

    /**
     * On a host whose init completed without a tpl-agent, 'isx init agent' writes it, and the
     * closing box of a run at a terminal names that step only while there is none (#3604).
     */
    @Test
    void initAgentWritesTplAgentOnAHostThatIsSetUp() throws Exception {
        java.nio.file.Files.createDirectories(dev.incusspawn.Environment.initCompleteMarker().getParent());
        dev.incusspawn.Environment.markInitComplete();
        var init = new Init();
        init.credentials = new Host();
        var claude = InitCommand.agentsInListOrder(init.codingAgentTools(), java.util.Set.of()).stream()
                .map(ToolSetup::name).toList().indexOf("claude") + 1;
        // Claude Code, then "None for now" for its account
        var prompts = ScriptedPrompts.lines(String.valueOf(claude), "4");
        init.prompts = prompts;
        assertTrue(closingBox(init).contains("isx init agent"), closingBox(init));

        RecordingOutput.during(() -> assertEquals(0, init.runOne("agent")));

        prompts.assertFullyConsumed();
        var written = dev.incusspawn.config.ImageDef.parseYaml(java.nio.file.Files.readString(ExampleTemplate.file()));
        assertEquals("tpl-agent", written.getName());
        assertEquals(List.of("claude"), written.getTools().stream().map(t -> t.getName()).toList());
        assertFalse(closingBox(init).contains("isx init agent"), closingBox(init));
        assertTrue(closingBox(init).contains("isx build tpl-agent"), closingBox(init));
    }

    /** A tpl-agent, or a file at its name that isx cannot read as one, is the person's: nothing is asked or written. */
    @Test
    void initAgentKeepsWhatIsThere() throws Exception {
        java.nio.file.Files.createDirectories(dev.incusspawn.Environment.initCompleteMarker().getParent());
        dev.incusspawn.Environment.markInitComplete();
        java.nio.file.Files.createDirectories(ExampleTemplate.file().getParent());
        for (var text : List.of("name: tpl-agent\nparent: tpl-minimal\n", "name: [broken\n")) {
            java.nio.file.Files.writeString(ExampleTemplate.file(), text);
            var init = new Init();
            var prompts = ScriptedPrompts.lines();
            init.prompts = prompts;

            RecordingOutput.during(() -> assertEquals(text.contains("broken") ? 1 : 0, init.runOne("agent")));

            assertEquals(List.of(), prompts.questions());
            assertEquals(text, java.nio.file.Files.readString(ExampleTemplate.file()));
        }
    }

    /** A config.yaml that does not parse stops the step before its first question, naming the command to run again. */
    @Test
    void initAgentStopsAtABrokenConfigBeforeItAsks() throws Exception {
        java.nio.file.Files.createDirectories(SpawnConfig.file().getParent());
        java.nio.file.Files.writeString(SpawnConfig.file(), "claude: [broken\n");
        var init = new Init();
        var prompts = ScriptedPrompts.lines();
        init.prompts = prompts;

        var refused = assertThrows(IllegalStateException.class, () -> init.runOne("agent"));

        assertTrue(refused.getMessage().contains("isx init agent"), refused.getMessage());
        assertEquals(List.of(), prompts.questions());
        assertFalse(java.nio.file.Files.exists(ExampleTemplate.file()));
    }

    /** A tpl-agent in a search path that does not load is the person's too: isx writes no second one beside it. */
    @Test
    void initAgentWritesNoSecondTplAgentBesideABrokenOneInASearchPath(@org.junit.jupiter.api.io.TempDir java.nio.file.Path templates) throws Exception {
        var broken = java.nio.file.Files.createDirectories(templates.resolve("images")).resolve("mine.yaml");
        java.nio.file.Files.writeString(broken, "name: tpl-agent\nparent: [broken\n");
        var config = new SpawnConfig();
        config.setSearchPaths(List.of(templates.toString()));
        config.save();
        var init = new Init();
        var prompts = ScriptedPrompts.lines();
        init.prompts = prompts;

        var said = RecordingOutput.during(() -> assertEquals(1, init.runOne("agent"))).lines();

        assertTrue(String.join("\n", said).contains("mine.yaml"), said.toString());
        assertEquals(List.of(), prompts.questions());
        assertFalse(java.nio.file.Files.exists(ExampleTemplate.file()));
    }

    private static String closingBox(Init init) {
        return String.join("\n", dev.incusspawn.util.TerminalText.texts(init.linuxClosingSteps(true, false)));
    }

    private static int count(List<String> lines, String text) {
        return (int) lines.stream().filter(l -> l.contains(text)).count();
    }

    private static int at(List<String> lines, String text) {
        for (int i = 0; i < lines.size(); i++) if (lines.get(i).contains(text)) return i;
        return fail("'" + text + "' is not in:\n" + String.join("\n", lines));
    }

    /**
     * Pi and opencode are asked for their provider first (#2536): bare Enter chooses nothing, 1
     * chooses Claude, and the account step then says whose account it is, with no word on choosing
     * another provider.
     */
    @Test
    void anAgentWithNoAccountOfItsOwnIsAskedItsProviderFirst() {
        for (var agent : List.of("pi", "opencode")) {
            IsolatedHome.configFile().toFile().delete();
            var init = new Init();
            var lines = ask(agent, ScriptedPrompts.lines("", "1", "4"), init);

            var provider = at(lines, "should " + (agent.equals("pi") ? "Pi" : "opencode") + " use?");
            assertEquals(1, count(lines, "Type a number from 1 to 4."), String.join("\n", lines));
            assertTrue(provider < at(lines, "uses a Claude account."), String.join("\n", lines));
            assertTrue(at(lines, "uses a Claude account.") < at(lines, "Which kind of Claude account do you have?"), String.join("\n", lines));
            assertEquals(0, count(lines, "works with several providers"), String.join("\n", lines));
            assertEquals(0, count(lines, "{provider:"), String.join("\n", lines));
            assertEquals(java.util.Map.of(), init.agentParams);
        }
    }

    /** Pi or opencode on a Claude subscription is warned of once, before anything is built; an API key is not. */
    @Test
    void aClaudeSubscriptionForPiOrOpencodeIsWarnedOfAmongTheQuestions() {
        for (var agent : List.of("pi", "opencode")) {
            for (var type : List.of("oauth", "api-key")) {
                IsolatedHome.configFile().toFile().delete();
                var init = new Init();
                init.credentials = new Host() {
                    @Override AuthResult verifyOauthToken(String token) { return new AuthResult(true, ""); }
                    @Override AuthResult verifyAnthropicApiKey(String key) { return new AuthResult(true, ""); }
                };
                var subscription = type.equals("oauth");
                var lines = askWith(agent, new ScriptedPrompts().line("1", subscription ? "2" : "1")
                        .secret(subscription ? "sk-ant-oat01-" + "a".repeat(95) : "sk-ant-api03-" + "a".repeat(95)), init);

                assertTrue(count(lines, "verified and saved") >= 1, String.join("\n", lines));
                assertEquals(subscription ? 1 : 0, count(lines, "may not work with Claude account"), String.join("\n", lines));
                if (subscription) {
                    assertTrue(at(lines, "may not work with Claude account") < at(lines, "GitHub Account"), String.join("\n", lines));
                }
            }
        }
    }

    /** One saved before is warned of too, though its step is not run. */
    @Test
    void aClaudeSubscriptionSavedBeforeIsWarnedOf() throws Exception {
        IsolatedHome.seed("claude: { oauthToken: \"sk-ant-oat01-x\" }\n");

        var lines = ask("opencode", ScriptedPrompts.lines("1"), new Init());

        assertEquals(1, count(lines, "account is set up already"), String.join("\n", lines));
        assertEquals(1, count(lines, "may not work with Claude account"), String.join("\n", lines));
    }

    /** Choosing OpenAI sets up an OpenAI account, never a Claude one, and the template names the provider (#2536). */
    @Test
    void aProviderChosenDecidesTheAccountSetUp() throws Exception {
        for (var agent : List.of("pi", "opencode")) {
            IsolatedHome.configFile().toFile().delete();
            var init = new Init();
            // OpenAI, then end of input at its account step
            var lines = ask(agent, ScriptedPrompts.lines("2"), init);

            assertEquals(1, count(lines, "Which kind of OpenAI account do you have?"), String.join("\n", lines));
            assertEquals(0, count(lines, "Which kind of Claude account"), String.join("\n", lines));
            // A ChatGPT session would give Pi and opencode no key (#2525): only the key is offered
            assertEquals(0, count(lines, "ChatGPT"), String.join("\n", lines));
            assertEquals(java.util.Map.of("provider", "openai"), init.agentParams);
            init.prepareFirstTemplate();
            var tools = dev.incusspawn.config.ImageDef.parseYaml(java.nio.file.Files.readString(ExampleTemplate.file())).getTools();
            assertEquals(java.util.Map.of("provider", "openai"), tools.getFirst().getParams(), agent);
            java.nio.file.Files.delete(ExampleTemplate.file());
        }
    }

    /** A local provider or another gateway is typed, checked, and warns to keep keys on the computer (#2536). */
    @Test
    void aProviderIsxDoesNotManageNeedsNoAccount() {
        var init = new Init();
        var lines = ask("pi", ScriptedPrompts.lines("4", "Not A Name", "ollama"), init);
        var joined = String.join(" ", lines);

        assertEquals(1, count(lines, "Use lowercase letters, digits"), String.join("\n", lines));
        assertTrue(joined.contains("A custom isx tool can add it to each request from there:"), String.join("\n", lines));
        assertEquals(0, count(lines, "Pi Account"), String.join("\n", lines));
        assertEquals(0, count(lines, "Which kind of"), String.join("\n", lines));
        assertEquals(java.util.Map.of("provider", "ollama"), init.agentParams);
        // The recap names the provider as typed, and says the account is not managed here (#2528)
        assertEquals(1, count(lines, "Coding agent   Pi (ollama)"), String.join("\n", lines));
        assertEquals(1, count(lines, "Its account    not managed here"), String.join("\n", lines));
    }

    /** The recap shows the provider by the label the person picked from the list, not the parameter's value. */
    @Test
    void theRecapNamesTheProviderByItsLabel() {
        var init = new Init();
        var lines = ask("pi", ScriptedPrompts.lines("2"), init);

        assertEquals(java.util.Map.of("provider", "openai"), init.agentParams);
        assertTrue(count(lines, "Coding agent   Pi (OpenAI)") >= 1, String.join("\n", lines));
        assertEquals(0, count(lines, "Pi (openai)"), String.join("\n", lines));

        IsolatedHome.configFile().toFile().delete();
        var claudeChosen = ask("pi", ScriptedPrompts.lines("1"), new Init());
        assertTrue(count(claudeChosen, "Coding agent   Pi (Claude)") >= 1, String.join("\n", claudeChosen));
    }

    /**
     * The recap's account line goes by the account the step set up, never by what the agent
     * could use (#2528): a Pi user who chose OpenAI, with a Claude subscription saved before,
     * reads "OpenAI API key", not "Claude subscription".
     */
    @Test
    void theRecapNamesTheAccountTheStepSetUpNotOneSavedBefore() throws Exception {
        IsolatedHome.seed("""
                claude:
                  accounts:
                    default:
                      type: oauth
                      oauthToken: sk-ant-oat01-%s
                  default: default
                """.formatted("a".repeat(95)));
        var init = new Init();
        init.credentials = new Host() {
            @Override AuthResult checkSecret(dev.incusspawn.tool.SecretCheck.Request check) {
                return new AuthResult(true, "Verified.");
            }
        };
        // OpenAI, its API key, then end of input at the GitHub question, whose header holds the recap
        var lines = askWith("pi", new ScriptedPrompts().line("2", "1").secret("sk-proj-" + "b".repeat(40)), init);

        assertTrue(count(lines, "Coding agent   Pi (OpenAI)") >= 1, String.join("\n", lines));
        assertTrue(count(lines, "Its account    OpenAI API key") >= 1, String.join("\n", lines));
        assertEquals(0, count(lines, "Claude subscription"), String.join("\n", lines));
    }

    /** With Claude as the provider, the account the step set up is a Claude one, and the recap names its kind. */
    @Test
    void theRecapNamesTheKindOfAClaudeAccountTheStepSetUp() {
        var init = new Init();
        init.credentials = new Host() {
            @Override AuthResult verifyAnthropicCredential(String headerName, String headerValue, String label) {
                return new AuthResult(true, label + " verified.");
            }
        };
        // Claude (1), an API key, then end of input at the GitHub question
        var lines = askWith("pi", new ScriptedPrompts().line("1", "1").secret("sk-ant-api03-" + "c".repeat(90)), init);

        assertTrue(count(lines, "Its account    Anthropic API key") >= 1, String.join("\n", lines));
    }

    /**
     * A key saved unverified, since its check could not reach the service, is not ticked in the
     * recap (#2587): the tick is for a credential a check verified, and the step's own
     * "unverified" line may be off the screen by the next question.
     */
    @Test
    void theRecapSaysAnAccountSavedUnverifiedWasNotChecked() {
        var init = new Init();
        init.credentials = new Host() {
            @Override AuthResult verifyAnthropicCredential(String headerName, String headerValue, String label) {
                return AuthResult.unchecked("isx could not reach the service.");
            }
        };
        // Claude (1), an API key (1), the key, save it unverified, then end of input at the GitHub question
        var lines = askWith("pi", new ScriptedPrompts().line("1", "1").secret("sk-ant-api03-" + "c".repeat(90)).line("u"), init);

        assertTrue(count(lines, "\u26a0 Its account    Anthropic API key, not checked") >= 1, String.join("\n", lines));
        assertEquals(0, count(lines, "\u2713 Its account"), String.join("\n", lines));
    }

    /** Copilot spends GitHub's account: skipped at its step, the GitHub question is not asked a second time. */
    @Test
    void anAgentSpendingGitHubIsAskedForItOnceWhenSkipped() {
        var init = new Init();
        // With no gh login, None for now is the second option
        var lines = ask("copilot", ScriptedPrompts.lines("2"), init);

        assertEquals(1, count(lines, "Which GitHub account should GitHub Copilot CLI use?"), String.join("\n", lines));
        assertEquals(1, count(lines, "GitHub Copilot CLI cannot start until you add one"), String.join("\n", lines));
        // Said here, since the GitHub step's own header, which says it, is never shown on this path
        assertTrue(at(lines, "GitHub Copilot CLI signs in with a GitHub account.") < at(lines, "Which GitHub account"),
                String.join("\n", lines));
        assertEquals(0, count(lines, "GitHub Account"), String.join("\n", lines));
        // The counter matches the run: the agent, then its account, which is the GitHub question (#2528)
        assertEquals(1, count(lines, "[2/2]"), String.join("\n", lines));
        assertEquals(0, count(lines, "[3/"), String.join("\n", lines));
        assertEquals(0, count(lines, "set up already"), String.join("\n", lines));
        assertTrue(init.answers.noCredential());
        assertTrue(init.answers.noGitHub());
        assertEquals(List.of(), dev.incusspawn.config.AccountResolver.usableAccountNames(
                dev.incusspawn.config.SpawnConfig.load(), dev.incusspawn.tool.GhSetup.NAMESPACE));
    }

    /** The kind of account is a list like every other, naming the credential rather than "a credential". */
    @Test
    void theKindOfAccountIsChosenFromANamedList() {
        // The key, then Enter at it, which goes back to the kinds (#2528); end of input ends there
        var lines = ask("antigravity", new ScriptedPrompts().line("1").secret(""), new Init());

        var question = at(lines, "How should Antigravity CLI sign in?");
        assertTrue(at(lines, "1. A Gemini API key") > question, String.join("\n", lines));
        assertTrue(at(lines, "2. A Google account") > question, String.join("\n", lines));
        assertTrue(at(lines, "3. None for now") > question, String.join("\n", lines));
        assertEquals(2, count(lines, "How should Antigravity CLI sign in?"), String.join("\n", lines));
        assertEquals(0, count(lines, "A credential entered here"), String.join("\n", lines));
    }

    /** Skipping a fresh key stops the step without asking the license prompt or saving anything. */
    @Test
    void aSkippedKeyStopsWithoutAskingLicenseTerms() {
        var lines = ask("bob", new ScriptedPrompts().secret(""), new Init());

        assertEquals(0, count(lines, "Saved on"), String.join("\n", lines));
        assertEquals(0, count(lines, "Accept IBM license terms"), String.join("\n", lines));
        assertEquals(1, count(lines, "Add one later with 'isx account add bob'."), String.join("\n", lines));
    }
}
