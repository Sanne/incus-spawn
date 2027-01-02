package dev.incusspawn.command;

import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.config.CredentialCheck;
import dev.incusspawn.config.GitIdentity;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.util.MemorySize;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The first run of {@code isx init} (#2412): its questions before any work, the answers a
 * continuation under {@code sg} is handed, and how the run ends.
 */
@ExtendWith(IsolatedHome.class)
class InitFirstRunTest {

    private static final HostAgentProbe.HostAgent CLAUDE_SUBSCRIPTION = new HostAgentProbe.HostAgent("claude", true,
            HostAgentProbe.Kind.SUBSCRIPTION, "anthropic", null, null, null, "~/.claude.json");

    private static final CredentialCheck.Missing CLAUDE_GAP =
            new CredentialCheck.Missing("Claude API credential", "isx account add claude");

    /** A first run whose host, credential steps, plumbing, build and branch are the test's own. */
    static class FirstRunInit extends InitCommand {
        /** The host's switch for AppArmor's user namespace restriction: missing, whatever the computer running the test has. */
        @Override java.nio.file.Path hostFile(String path) {
            return HostSetup.USERNS_RESTRICTION.equals(path) ? java.nio.file.Path.of("/nonexistent/userns-restriction") : super.hostFile(path);
        }
        Prompts prompts;
        List<HostAgentProbe.HostAgent> found = List.of();
        String login;
        /** Whether the agent's credential step saves an account, else the person skips it. */
        boolean credentialGiven;
        boolean credentialAsked;
        /** What the GitHub question answers: whether an account was saved. */
        boolean gitHubGiven;
        boolean gitHubAsked;
        GitIdentity host = new GitIdentity("Jane Doe", "jane@example.org");
        FirstRunAnswers handedOver;
        boolean continued;
        final List<String> ran = new ArrayList<>();
        final List<String> built = new ArrayList<>();
        final List<String> opened = new ArrayList<>();
        final List<String> downloads = new ArrayList<>();

        /** The RAM of the computer: the test's, whatever runs it. */
        long hostMemory = 32 * MemorySize.GIB;
        /** Whether its VM runs: so on a Mac too, only {@link #macRun} is asked for the VM's memory. */
        boolean vmRuns = true;
        @Override long hostMemoryBytes() { return hostMemory; }
        @Override boolean vmRunning() { return vmRuns; }
        @Override Prompts prompts() { return prompts; }
        @Override List<HostAgentProbe.HostAgent> probeAgents() { return found; }
        @Override String ghLogin() { return login; }
        @Override GitIdentity hostGitIdentity() { return host; }
        @Override boolean continuedInGroup() { return continued; }
        @Override FirstRunAnswers continuationAnswers() { return handedOver; }
        @Override void startDownloadsAhead(ToolSetup agent) { downloads.add(agent == null ? "base" : agent.name()); }
        @Override boolean templateBuilt(String name) { return false; }
        @Override int buildTemplate(String template) { built.add(template); return 0; }
        @Override int openAgent(String template, String instance) { opened.add(template + " as " + instance); return 0; }
        @Override String firstInstanceName() { return "my-first"; }

        @Override
        Map<CredentialCheck.Missing, List<String>> agentGaps() {
            return credentialGiven && credentialAsked ? Map.of() : Map.of(CLAUDE_GAP, List.of("tpl-agent"));
        }

        @Override
        void setUpAgentCredential() {
            credentialAsked = true;
            ran.add("agent-credential");
        }

        @Override
        boolean offerGitHub() {
            gitHubAsked = true;
            ran.add("github");
            return gitHubGiven;
        }

        @Override
        List<InitStep> credentialSteps() {
            ran.add("credentials");
            return List.of();
        }

        @Override InitStep searchPathsStep() { return recorded("search-paths"); }
        @Override InitStep codeDirectoriesStep() { return recorded("code-directories"); }
        @Override InitStep mcpStep() { return recorded("mcp"); }
        @Override InitStep gitRemoteHelper() { return recorded("git-remote-helper"); }
        @Override InitStep dnsStep() { return recorded("dns"); }

        @Override
        InitStep proxyServiceStep(AtomicBoolean installed) {
            return new InitStep("proxy-service", "Proxy Service", new String[0], () -> {
                ran.add("proxy-service");
                installed.set(true);
            }, null);
        }

        @Override
        List<InitStep> linuxSetup() {
            return List.of(recorded("incus"), recorded("subids"), recorded("storage-network"));
        }

        InitStep recorded(String id) {
            return new InitStep(id, "Step " + id, new String[0], () -> ran.add(id), InitPlan.Assessment::done);
        }

        ToolSetup agent(String name) {
            return codingAgentTools().stream().filter(a -> a.name().equals(name)).findFirst().orElseThrow();
        }
    }

    private static String said(ScriptedPrompts prompts) {
        return String.join("\n", prompts.conversation());
    }

    @Test
    void anAgentFoundOnTheHostIsChosenByEnter() throws Exception {
        var init = new FirstRunInit();
        init.found = List.of(CLAUDE_SUBSCRIPTION);
        init.credentialGiven = true;
        init.gitHubGiven = true;
        var prompts = ScriptedPrompts.lines("");
        init.prompts = prompts;

        RecordingOutput.during(init::askFirstRunQuestions);

        prompts.assertFullyConsumed();
        assertEquals("claude", init.chosenAgent.name());
        assertEquals("claude", SpawnConfig.load().getPreferredAgent());
        assertEquals(List.of("Choice [Y]: "),
                prompts.questions());
        assertTrue(said(prompts).contains("Found Claude Code on " + dev.incusspawn.Platform.thisComputer() + "."), said(prompts));
        assertEquals(List.of("agent-credential", "github"), init.ran);
        assertEquals(new InitCommand.FirstRunAnswers(false, false, false, false), init.answers);
        // The agent's own downloads start once it is chosen; the run started the base image's before asking
        assertEquals(List.of("claude"), init.downloads);
    }

    /** The number the agent list shows for {@code agent}, with no agent found on this computer. */
    private static String listed(FirstRunInit init, String agent) {
        var order = InitCommand.agentsInListOrder(init.codingAgentTools(), java.util.Set.of());
        return String.valueOf(order.indexOf(init.agent(agent)) + 1);
    }

    /**
     * With no agent found the list is shown once, and Enter chooses nothing: an answer that is
     * no number of the list is told which numbers there are and asked again (#2528).
     */
    @Test
    void withNoAgentFoundEnterChoosesNothing() throws Exception {
        var init = new FirstRunInit();
        init.credentialGiven = true;
        init.gitHubGiven = true;
        var prompts = ScriptedPrompts.lines("", "codex", listed(init, "codex"));
        init.prompts = prompts;

        RecordingOutput.during(init::askFirstRunQuestions);

        prompts.assertFullyConsumed();
        assertEquals("codex", init.chosenAgent.name());
        assertEquals(List.of("Choice: ", "Choice: ", "Choice: "), prompts.questions());
        var said = said(prompts);
        assertEquals(1, said.split("isx can set up these agents:", -1).length - 1, "the list is shown once:\n" + said);
        assertFalse(said.contains("Choose one"), said);
        var numbers = "Type a number from 1 to " + (init.codingAgentTools().size() + 1) + ".";
        assertEquals(2, said.split(java.util.regex.Pattern.quote(numbers), -1).length - 1, said);
        assertTrue(said.contains("None for now"), said);
    }

    /**
     * The welcome waits for the person, so the first question is not drawn straight under it
     * (#2528): Enter begins.
     */
    @Test
    void theWelcomeWaitsForEnterBeforeTheFirstQuestion() {
        var init = new FirstRunInit();
        var prompts = ScriptedPrompts.lines("");
        init.prompts = prompts;

        assertTrue(init.waitToBegin());

        prompts.assertFullyConsumed();
        assertEquals(List.of(InitCommand.BEGIN_PROMPT), prompts.questions());
        assertEquals("Press Enter to begin, or Ctrl+C to leave: ", InitCommand.BEGIN_PROMPT);
    }

    /** A person who types that they do not want to begin leaves, and is told how to come back. */
    @Test
    void sayingNoAtTheWelcomeLeavesWithNothingAsked() {
        for (var no : List.of("n", "No", " q ", "quit", "exit")) {
            var init = new FirstRunInit();
            init.prompts = ScriptedPrompts.lines(no);
            var recorded = RecordingOutput.during(() -> assertFalse(init.waitToBegin(), no));
            assertTrue(String.join("\n", recorded.lines()).contains("Run 'isx init' when you are ready."), recorded.lines()::toString);
        }
    }

    /** End of input begins, as it answers every later question for itself; so does any other text. */
    @Test
    void endOfInputAndAnyOtherAnswerBegin() {
        var init = new FirstRunInit();
        init.prompts = ScriptedPrompts.lines();
        assertTrue(init.waitToBegin());
        init.prompts = ScriptedPrompts.lines("yes");
        assertTrue(init.waitToBegin());
    }

    /** A re-run shows its own banner and no welcome, so it does not wait. */
    @Test
    void aReRunDoesNotWait() throws Exception {
        Files.createDirectories(dev.incusspawn.Environment.initCompleteMarker().getParent());
        Files.writeString(dev.incusspawn.Environment.initCompleteMarker(), "1");
        var init = new FirstRunInit();
        var prompts = ScriptedPrompts.lines();
        init.prompts = prompts;

        assertTrue(init.waitToBegin());
        assertEquals(List.of(), prompts.questions());
    }

    /** A recap line fits the box whatever the answer, and shows an account's text on one line. */
    @Test
    void aRecapLineFitsTheBox() {
        assertEquals("  \u2713 Coding agent   Claude Code", InitCommand.recapLine(new InitCommand.Answered("Coding agent", "Claude Code", InitCommand.Mark.DONE)));
        assertEquals("  - GitHub         none for now", InitCommand.recapLine(new InitCommand.Answered("GitHub", "none for now", InitCommand.Mark.LATER)));
        var longLogin = InitCommand.recapLine(new InitCommand.Answered("GitHub", "acts as " + "a".repeat(80), InitCommand.Mark.DONE));
        assertEquals(InitCommand.BOX_WIDTH - 2, longLogin.length());
        assertTrue(longLogin.endsWith("..."), longLogin);
        var hostile = InitCommand.recapLine(new InitCommand.Answered("GitHub", "acts as a\nb\u001b[2J", InitCommand.Mark.DONE));
        assertFalse(hostile.contains("\n") || hostile.contains("\u001b"), hostile);
    }

    /** The list is by the name shown, so a person finds their agent without reading every line (#2528). */
    @Test
    void theAgentListIsByNameWithThoseFoundFirst() {
        var init = new FirstRunInit();
        var agents = init.codingAgentTools();
        var titles = InitCommand.agentsInListOrder(agents, java.util.Set.of()).stream().map(ExampleTemplate::title).toList();
        var sorted = new ArrayList<>(titles);
        sorted.sort(String.CASE_INSENSITIVE_ORDER);
        assertEquals(sorted, titles);
        assertEquals(agents.size(), titles.size());

        var found = InitCommand.agentsInListOrder(agents, java.util.Set.of("pi", "codex")).stream().map(ToolSetup::name).toList();
        assertEquals(java.util.Set.of("pi", "codex"), java.util.Set.copyOf(found.subList(0, 2)), found::toString);
        assertEquals(titles.stream().filter(t -> !t.equals(ExampleTemplate.title(init.agent("pi")))
                        && !t.equals(ExampleTemplate.title(init.agent("codex")))).toList(),
                found.subList(2, found.size()).stream().map(n -> ExampleTemplate.title(init.agent(n))).toList());
    }

    @Test
    void noneForNowStoresNothingAndAsksForNoAgentAccount() throws Exception {
        var init = new FirstRunInit();
        init.gitHubGiven = true;
        var none = init.codingAgentTools().size() + 1;
        var prompts = ScriptedPrompts.lines(String.valueOf(none));
        init.prompts = prompts;

        RecordingOutput.during(init::askFirstRunQuestions);

        prompts.assertFullyConsumed();
        assertNull(init.chosenAgent);
        assertNull(SpawnConfig.load().getPreferredAgent());
        assertEquals(List.of("github"), init.ran);
        assertTrue(init.answers.noAgent());
        assertEquals(List.of(), init.downloads);
        assertEquals("tpl-minimal", init.prepareFirstTemplate());
        assertFalse(Files.exists(ExampleTemplate.file()));
    }

    @Test
    void theFoundAgentCanBeDeclined() throws Exception {
        var init = new FirstRunInit();
        init.found = List.of(CLAUDE_SUBSCRIPTION);
        init.gitHubGiven = true;
        init.prompts = ScriptedPrompts.lines("n");

        RecordingOutput.during(init::askFirstRunQuestions);

        assertNull(init.chosenAgent);
        assertTrue(init.answers.noAgent());
    }

    /** Skipping the credential: the build asks for it no more, the message says so, and no agent is offered to open. */
    @Test
    void aSkippedCredentialIsNotAskedAgainAndNoAgentIsOffered() throws Exception {
        var init = new FirstRunInit();
        init.found = List.of(CLAUDE_SUBSCRIPTION);
        init.gitHubGiven = true;
        var prompts = ScriptedPrompts.lines("");
        init.prompts = prompts;
        RecordingOutput.during(init::askFirstRunQuestions);
        assertTrue(init.answers.noCredential());

        var recorded = RecordingOutput.during(() -> assertEquals(0, init.finishFirstRun(false, true, false).getResultValue()));

        prompts.assertFullyConsumed();
        assertEquals(List.of("tpl-agent"), init.built);
        assertEquals(List.of(), init.opened);
        var box = String.join("\n", recorded.frameLines());
        // What is left, in the order it has to be done: the account, then the agent
        assertFalse(box.contains("Setup complete"), box);
        assertTrue(box.contains("2 steps left"), box);
        assertTrue(box.indexOf("1. Add Claude Code's account:") < box.indexOf("isx account add claude"), box);
        assertTrue(box.indexOf("isx account add claude") < box.indexOf("2. Open Claude Code in a new instance:"), box);
        assertTrue(Files.readString(ExampleTemplate.file()).contains("  - claude"));
    }

    @Test
    void aSkippedGitHubAccountAsksAboutTheIdentityAndEnterIsNo() throws Exception {
        var init = new FirstRunInit();
        init.found = List.of(CLAUDE_SUBSCRIPTION);
        init.credentialGiven = true;
        var prompts = ScriptedPrompts.lines("", "");
        init.prompts = prompts;

        RecordingOutput.during(init::askFirstRunQuestions);

        prompts.assertFullyConsumed();
        assertEquals("Choice [N]: ",
                prompts.questions().getLast());
        assertNull(SpawnConfig.load().gitIdentity());
        assertEquals(new InitCommand.FirstRunAnswers(false, false, true, true), init.answers);

        var recorded = RecordingOutput.during(() -> init.finishFirstRun(false, true, false));
        assertTrue(String.join("\n", recorded.frameLines()).contains("refuses to commit until it has a"));
    }

    @Test
    void aSkippedGitHubAccountWithTheIdentityAnsweredYes() throws Exception {
        var init = new FirstRunInit();
        init.found = List.of(CLAUDE_SUBSCRIPTION);
        init.credentialGiven = true;
        init.prompts = ScriptedPrompts.lines("", "y");

        RecordingOutput.during(init::askFirstRunQuestions);

        assertEquals("Jane Doe", SpawnConfig.load().gitIdentity().name());
        assertEquals(new InitCommand.FirstRunAnswers(false, false, true, false), init.answers);
    }

    /** With the credential given, the run builds the template and opens the agent on Enter. */
    @Test
    void theRunEndsWithTheOfferToOpenTheAgent() throws Exception {
        var init = new FirstRunInit();
        init.found = List.of(CLAUDE_SUBSCRIPTION);
        init.credentialGiven = true;
        init.gitHubGiven = true;
        var prompts = ScriptedPrompts.lines("", "");
        init.prompts = prompts;
        RecordingOutput.during(init::askFirstRunQuestions);

        RecordingOutput.during(() -> init.finishFirstRun(false, true, false));

        prompts.assertFullyConsumed();
        assertEquals("Run 'isx branch my-first --from tpl-agent' now? (Y/n): ", prompts.questions().getLast());
        assertEquals(List.of("tpl-agent"), init.built);
        assertEquals(List.of("tpl-agent as my-first"), init.opened);
    }

    private static InitCommand.Closing closing(InitCommand.Services services, boolean built, boolean buildFailed,
                                               String agent, String accountCommand, List<String> firstStart) {
        return closing(services, built, buildFailed, agent, accountCommand == null ? List.of() : List.of(accountCommand), firstStart);
    }

    private static InitCommand.Closing closing(InitCommand.Services services, boolean built, boolean buildFailed,
                                               String agent, List<String> accountCommands, List<String> firstStart) {
        return new InitCommand.Closing(services, agent == null ? "tpl-minimal" : "tpl-agent", built, buildFailed, agent,
                accountCommands, List.of(), firstStart, true, "my-first-12", true);
    }

    private static List<String> plain(List<dev.incusspawn.util.TerminalText> lines) {
        return lines.stream().map(l -> drawn(l.text())).toList();
    }

    /** Ready: the result and the one next command in the box, then what the person may want later. */
    @Test
    void aReadyRunEndsWithTheOneCommandAndWhatComesAfter() {
        var message = InitCommand.firstRunNextSteps(closing(InitCommand.Services.INSTALLED, true, false, "Claude Code", (String) null, List.of()));
        var box = String.join("\n", plain(message.box()));
        var later = String.join("\n", plain(message.later()));

        assertEquals("Setup complete", message.title());
        assertTrue(box.contains("tpl-agent is built: a template that makes instances\n   with Claude Code."), box);
        assertTrue(box.contains("   Open Claude Code in a new instance:\n     isx branch my-first-12 --from tpl-agent"), box);
        assertTrue(later.lines().anyMatch(l -> l.strip().startsWith("Return to it ") && l.endsWith(" isx shell my-first-12")), later);
        assertTrue(later.lines().anyMatch(l -> l.strip().startsWith("Change tpl-agent ") && l.endsWith(" isx templates edit tpl-agent")), later);
        assertTrue(later.lines().anyMatch(l -> l.strip().startsWith("What to set up next ") && l.endsWith(" https://isx.run/guides/next")), later);
        assertTrue(later.lines().anyMatch(l -> l.strip().startsWith("Set up more ") && l.endsWith(" isx init")), later);
    }

    /** Everything left at once: numbered in the order that works, and never called complete. */
    @Test
    void whatIsLeftIsNumberedInTheOrderItIsDone() {
        var message = InitCommand.firstRunNextSteps(closing(InitCommand.Services.START_PROXY, false, true,
                "Antigravity CLI", "isx account add gemini", List.of("agy then prints a sign-in link.")));
        var box = String.join("\n", plain(message.box()));

        assertNotEquals("Setup complete", message.title());
        assertTrue(box.contains("tpl-agent did not build."), box);
        assertEquals("4 steps left", message.title());
        var order = List.of("1. Start the proxy:", "isx proxy start", "the proxy keeps this terminal",
                "2. Fix the error above, then build tpl-agent:", "isx build tpl-agent",
                "3. Add Antigravity CLI's account:", "isx account add gemini",
                "4. Open Antigravity CLI in a new instance:", "isx branch my-first-12 --from tpl-agent",
                "agy then prints a sign-in link.");
        var at = -1;
        for (var part : order) {
            var next = box.indexOf(part, at + 1);
            assertTrue(next > at, part + " out of order in:\n" + box);
            at = next;
        }
    }

    /**
     * Every account the template lacks is named, each command on its own line (#2528): the build
     * inside init does not warn of them, so a second gap left out here would go unmentioned.
     */
    @Test
    void everyMissingAccountIsNamed() {
        var message = InitCommand.firstRunNextSteps(closing(InitCommand.Services.INSTALLED, true, false,
                "Pi", List.of("isx account add gemini", "isx account add github"), List.of()));
        var box = String.join("\n", plain(message.box()));

        assertTrue(box.contains("1. Add Pi's accounts:\n        isx account add gemini\n        isx account add github\n"), box);
        assertTrue(box.contains("2. Open Pi in a new instance:"), box);
    }

    /** A key only in the environment is not taken for Codex's own sign-in, which its step would claim (#2528). */
    @Test
    void aKeyInTheEnvironmentIsNotTheAgentsSignIn() {
        var fromEnvironment = new FirstRunInit();
        fromEnvironment.found = List.of(new HostAgentProbe.HostAgent("codex", true, HostAgentProbe.Kind.API_KEY,
                "openai", null, null, null, "$OPENAI_API_KEY"));
        assertFalse(fromEnvironment.localAgentSignIn("codex", HostAgentProbe.Kind.API_KEY));

        var fromItsFile = new FirstRunInit();
        fromItsFile.found = List.of(new HostAgentProbe.HostAgent("codex", true, HostAgentProbe.Kind.API_KEY,
                "openai", null, null, null, "~/.codex/auth.json"));
        assertTrue(fromItsFile.localAgentSignIn("codex", HostAgentProbe.Kind.API_KEY));
    }

    /** Another tool's account is not called the agent's, and GitHub's command is given once (#2528). */
    @Test
    void anotherToolsAccountIsNamedApartFromTheAgents() {
        var message = InitCommand.firstRunNextSteps(new InitCommand.Closing(InitCommand.Services.INSTALLED, "tpl-agent", true, false,
                "Claude Code", List.of("isx account add claude"), List.of("isx account add acme", "isx account add github"),
                List.of(), true, "my-first-12", true));
        var box = String.join("\n", plain(message.box()));

        assertTrue(box.contains("1. Add Claude Code's account:\n        isx account add claude\n"), box);
        assertTrue(box.contains("2. Add the accounts tpl-agent's other tools need:\n        isx account add acme\n        isx account add github\n"), box);
        assertTrue(box.contains("name: a GitHub account gives it one."), box);
        assertEquals(1, box.split("isx account add github", -1).length - 1, box);
        for (var line : plain(message.box())) assertTrue(line.length() <= InitCommand.BOX_WIDTH, "too wide: '" + line + "'");
    }

    /** The workshop starts from tpl-agent alone, so after another first template its command names that one (#3520). */
    @Test
    void theWorkshopCommandNamesAFirstTemplateOfThePersonsOwn() {
        for (var template : List.of("tpl-agent", "tpl-mine")) {
            var later = String.join("\n", plain(InitCommand.firstRunNextSteps(new InitCommand.Closing(InitCommand.Services.INSTALLED,
                    template, true, false, "Claude Code", List.of(), List.of(), List.of(), false, "my-first", true)).later()));
            assertTrue(later.contains("isx workshop"), later);
            assertEquals(template.equals("tpl-mine"), later.contains("isx workshop --from tpl-mine"), later);
        }
    }

    /** No line is wider than the box, on any path: a wider one breaks its right border. */
    @Test
    void noLineOfTheClosingMessageIsWiderThanItsBox() {
        var google = new dev.incusspawn.tool.AntigravitySetup().firstStartNote(seedGoogle());
        assertFalse(google.isEmpty());
        for (var services : InitCommand.Services.values()) {
            for (var agent : new String[]{null, "GitHub Copilot CLI"}) {
                for (var built : new boolean[]{true, false}) {
                    var message = InitCommand.firstRunNextSteps(closing(services, built, !built, agent,
                            agent == null ? null : "isx account add github", google));
                    for (var line : plain(message.box())) assertTrue(line.length() <= InitCommand.BOX_WIDTH, "too wide: '" + line + "'");
                    // Under the box, at the step indent
                    for (var line : plain(message.later())) assertTrue(line.length() + 4 <= InitCommand.BOX_WIDTH + 2, "too wide: '" + line + "'");
                }
            }
        }
    }

    /**
     * A framed line that holds a link, as a terminal draws it (#2528): with escapes on, a link is
     * an OSC 8 string whose URL the terminal does not draw, so the line must still be padded to
     * the border. Before the fix the padding counted the escape's bytes, and the line Sanne saw
     * ended short of its border.
     */
    @Test
    void aFramedLineHoldingALinkEndsAtTheBorderAsTheTerminalDrawsIt() {
        String line;
        try (var ansi = dev.incusspawn.util.ForcedAnsi.on()) {
            line = InitCommand.boxLine(dev.incusspawn.util.TerminalText.concat(dev.incusspawn.util.TerminalText.literal("     "),
                    dev.incusspawn.util.TerminalText.link("https://isx.run/docs/templates#adding-your-own"))).text();
        }
        assertTrue(line.contains("\u001B]8;;"), "the line holds no link: " + line);
        var drawn = drawn(line);
        assertEquals(InitCommand.BOX_WIDTH + 2, drawn.length(), "not at the border: '" + drawn + "'");
        assertTrue(drawn.endsWith("│"), "not at the border: '" + drawn + "'");
    }

    /** Every framed line of the closing box, drawn with escapes on, ends at the border. */
    @Test
    void everyLineOfTheClosingBoxEndsAtItsBorderAsTheTerminalDrawsIt() throws Exception {
        var init = new FirstRunInit();
        init.found = List.of(CLAUDE_SUBSCRIPTION);
        init.credentialGiven = true;
        init.gitHubGiven = true;
        init.prompts = ScriptedPrompts.lines("", "n");
        RecordingOutput.during(init::askFirstRunQuestions);

        List<String> frame;
        try (var ansi = dev.incusspawn.util.ForcedAnsi.on()) {
            frame = RecordingOutput.during(() -> init.finishFirstRun(false, true, false)).frameLines();
        }
        var framed = frame.stream().map(InitFirstRunTest::drawn).filter(l -> l.startsWith("│")).toList();
        assertFalse(framed.isEmpty());
        for (var line : framed) {
            assertEquals(InitCommand.BOX_WIDTH + 2, line.length(), "not at the border: '" + line + "'");
            assertTrue(line.endsWith("│"), "not at the border: '" + line + "'");
        }
    }

    /** What a terminal draws of {@code line}: no colour, and of an OSC 8 link only its label. */
    static String drawn(String line) {
        return line.replaceAll("\u001B\\]8;;[^\u001B\u0007]*(\u001B\\\\|\u0007)", "")
                .replaceAll("\u001B\\[[0-9;?]*[A-Za-z]", "");
    }

    private static SpawnConfig seedGoogle() {
        try {
            return IsolatedHome.seed("""
                    gemini:
                      accounts:
                        work:
                          type: google
                      default: work
                    """);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** An API key account starts agy with nothing more to do. */
    @Test
    void onlyAGoogleAccountHasAFirstStartNote() throws Exception {
        var keyed = IsolatedHome.seed("""
                gemini:
                  accounts:
                    work:
                      apiKey: "k"
                  default: work
                """);
        assertEquals(List.of(), new dev.incusspawn.tool.AntigravitySetup().firstStartNote(keyed));
        assertEquals(List.of(), new dev.incusspawn.tool.AntigravitySetup().firstStartNote(new SpawnConfig()));
    }

    /** A step of the plumbing that fails: the run says the answers are kept and what to run once it is fixed. */
    @Test
    void aFailedStepSaysWhatToRunOnceItIsFixed() throws Exception {
        var init = new FirstRunInit() {
            @Override InitStep dnsStep() {
                return new InitStep("dns", "DNS Configuration", new String[0], () -> { throw new IllegalStateException("no resolver"); }, null);
            }
        };
        init.continued = true;
        init.handedOver = new InitCommand.FirstRunAnswers(true, false, false, false);
        init.prompts = ScriptedPrompts.lines();

        var recorded = RecordingOutput.during(() ->
                assertEquals("no resolver", assertThrows(IllegalStateException.class, () -> init.runFirstRun(false)).getMessage()));

        var said = String.join("\n", recorded.lines());
        // No agent was chosen in this run: the line says what was kept, never "your agent" (#2528)
        assertTrue(said.contains("Your accounts are saved."), said);
        assertTrue(said.replace('\n', ' ').contains("run 'isx init' again"), said);
        assertEquals(List.of(), init.built);
    }

    /** A run that kept nothing (no agent, GitHub None for now) says only how to start again (#2528). */
    @Test
    void aFailedStepAfterNothingWasKeptSaysOnlyHowToStartAgain() throws Exception {
        var init = new FirstRunInit() {
            @Override InitStep dnsStep() {
                return new InitStep("dns", "DNS Configuration", new String[0], () -> { throw new IllegalStateException("no resolver"); }, null);
            }
        };
        init.continued = true;
        init.handedOver = new InitCommand.FirstRunAnswers(true, false, true, true);
        init.prompts = ScriptedPrompts.lines();

        var recorded = RecordingOutput.during(() -> assertThrows(IllegalStateException.class, () -> init.runFirstRun(false)));

        var said = String.join("\n", recorded.lines());
        assertFalse(said.contains("saved"), said);
        assertTrue(said.replace('\n', ' ').contains("Fix the error below, then run 'isx init' again. It asks its questions again."), said);
    }

    /** A build that failed is named, the run exits 1, and the agent is not offered. */
    @Test
    void aFailedBuildIsNamedAndNothingIsOpened() throws Exception {
        var init = new FirstRunInit() {
            @Override int buildTemplate(String template) { return 1; }
        };
        init.found = List.of(CLAUDE_SUBSCRIPTION);
        init.credentialGiven = true;
        init.gitHubGiven = true;
        init.prompts = ScriptedPrompts.lines("");
        RecordingOutput.during(init::askFirstRunQuestions);

        var recorded = RecordingOutput.during(() -> assertEquals(1, init.finishFirstRun(false, true, false).getResultValue()));

        var box = String.join("\n", recorded.frameLines());
        assertTrue(box.contains("tpl-agent did not build."), box);
        assertTrue(box.contains("Fix the error above, then build tpl-agent:"), box);
        assertFalse(box.contains("Setup complete"), box);
        assertEquals(List.of(), init.opened);
    }

    /** Another command's init writes the template, and builds and opens nothing: that command carries on. */
    @Test
    void anotherCommandsInitBuildsNothing() throws Exception {
        var init = new FirstRunInit();
        init.found = List.of(CLAUDE_SUBSCRIPTION);
        init.credentialGiven = true;
        init.gitHubGiven = true;
        init.automatic = true;
        var prompts = ScriptedPrompts.lines("");
        init.prompts = prompts;
        RecordingOutput.during(init::askFirstRunQuestions);

        RecordingOutput.during(() -> init.finishFirstRun(false, true, false));

        prompts.assertFullyConsumed();
        assertEquals(List.of(), init.built);
        assertEquals(List.of(), init.opened);
        assertTrue(Files.exists(ExampleTemplate.file()));
    }

    /** A GitHub account given in the same run reaches the first template: it lists gh (#2535). */
    @Test
    void aGivenGitHubAccountPutsGhInTheFirstTemplate() throws Exception {
        var init = new FirstRunInit() {
            @Override
            boolean offerGitHub() {
                var saved = super.offerGitHub();
                var config = SpawnConfig.load();
                dev.incusspawn.config.NamespaceAccounts.put(config, "github", "default", "token", "ghp_test");
                config.save();
                return saved;
            }
        };
        init.found = List.of(CLAUDE_SUBSCRIPTION);
        init.credentialGiven = true;
        init.gitHubGiven = true;
        init.prompts = ScriptedPrompts.lines("");
        RecordingOutput.during(init::askFirstRunQuestions);

        RecordingOutput.during(() -> assertEquals("tpl-agent", init.prepareFirstTemplate()));

        var text = Files.readString(ExampleTemplate.file());
        assertTrue(text.contains("  - claude\n  - gh\n"), text);
    }

    /** A skipped GitHub account leaves gh out, so the template needs no account the person declined (#2535). */
    @Test
    void aSkippedGitHubAccountLeavesGhOutOfTheFirstTemplate() throws Exception {
        var init = new FirstRunInit();
        init.found = List.of(CLAUDE_SUBSCRIPTION);
        init.credentialGiven = true;
        init.prompts = ScriptedPrompts.lines("");
        RecordingOutput.during(init::askFirstRunQuestions);

        RecordingOutput.during(() -> assertEquals("tpl-agent", init.prepareFirstTemplate()));

        var text = Files.readString(ExampleTemplate.file());
        assertTrue(text.contains("  - claude\n"), text);
        assertFalse(text.contains("  - gh"), text);
    }

    /** An agent whose own account is GitHub's (Copilot) is not asked for GitHub a second time. */
    @Test
    void anAgentSpendingGitHubIsNotAskedForItAgain() throws Exception {
        var init = new FirstRunInit() {
            @Override
            void setUpAgentCredential() {
                super.setUpAgentCredential();
                var config = SpawnConfig.load();
                dev.incusspawn.config.NamespaceAccounts.put(config, "github", "default", "token", "ghp_test");
                config.save();
            }
        };
        init.credentialGiven = true;
        init.found = List.of(new HostAgentProbe.HostAgent("copilot", true, HostAgentProbe.Kind.SUBSCRIPTION,
                null, null, null, null, "~/.copilot"));
        init.prompts = ScriptedPrompts.lines("");

        RecordingOutput.during(init::askFirstRunQuestions);

        assertEquals(List.of("agent-credential"), init.ran);
        assertFalse(init.answers.noGitHub());
    }

    /**
     * A config.yaml that does not parse stops the first run before anything saves it, "None for
     * now" included: read leniently it is empty, and the GitHub step's save would drop its accounts.
     */
    @Test
    void aBrokenConfigIsLeftAsItIs() throws Exception {
        var broken = "claude:\n  accounts:\n    work: {apiKey: sk-ant-x\n";
        Files.createDirectories(IsolatedHome.configFile().getParent());
        Files.writeString(IsolatedHome.configFile(), broken);
        var init = new InitCommand() {
            @Override Prompts prompts() { return ScriptedPrompts.lines(String.valueOf(codingAgentTools().size() + 1), "1"); }
        };

        var thrown = assertThrows(IllegalStateException.class, () -> RecordingOutput.during(init::askFirstRunQuestions));

        assertTrue(thrown.getMessage().contains("config.yaml"), thrown.getMessage());
        assertEquals(broken, Files.readString(IsolatedHome.configFile()));
        // Each step that saves reads it strictly itself, whatever ran before it
        assertThrows(IllegalStateException.class, () -> RecordingOutput.during(init::offerGitHub));
        assertEquals(broken, Files.readString(IsolatedHome.configFile()));
    }

    /**
     * A tpl-agent in the working directory's {@code .incus-spawn/} is a cloned repository's: init
     * neither keeps it as the person's, nor builds nor opens it, and names the directory.
     */
    @Test
    void aProjectsTemplateIsNeitherBuiltNorOpened() throws Exception {
        var clone = java.nio.file.Path.of("/tmp/a-clone");
        var init = new FirstRunInit() {
            @Override
            Map<String, dev.incusspawn.config.ImageDef> templatesHere() {
                var here = new java.util.LinkedHashMap<>(super.templatesHere());
                try {
                    var project = dev.incusspawn.config.ImageDef.parseYaml("name: tpl-agent\nparent: tpl-minimal\ntools:\n  - codex\n");
                    project.setProjectRoot(clone);
                    here.put("tpl-agent", project);
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
                return here;
            }
        };
        init.found = List.of(CLAUDE_SUBSCRIPTION);
        init.credentialGiven = true;
        init.gitHubGiven = true;
        var prompts = ScriptedPrompts.lines("");
        init.prompts = prompts;
        RecordingOutput.during(init::askFirstRunQuestions);

        var recorded = RecordingOutput.during(() -> init.finishFirstRun(false, true, false));

        prompts.assertFullyConsumed();
        assertEquals(List.of(), init.built);
        assertEquals(List.of(), init.opened);
        // The person's own template is written all the same, for Claude Code, and not the project's
        assertTrue(Files.readString(ExampleTemplate.file()).contains("  - claude"));
        assertEquals("claude", init.templateAgent().name());
        var warning = recorded.events().stream().filter(e -> e.kind() == RecordingOutput.Kind.WARN).map(RecordingOutput.Event::text)
                .filter(w -> w.contains("isx did not build tpl-agent")).findFirst().orElseThrow(() -> new AssertionError(recorded.events().toString()));
        assertTrue(warning.contains("/tmp/a-clone"), warning);
        assertTrue(warning.replace('\n', ' ').contains("without its own .incus-spawn/."), warning);
        assertTrue(String.join("\n", recorded.frameLines()).contains("isx build tpl-agent"));
    }

    /** A tool of the chain that the working directory's {@code .incus-spawn/tools/} overrides holds the build back too. */
    @Test
    void aProjectsToolOfTheChainHoldsTheBuildBack() throws Exception {
        var init = new FirstRunInit() {
            @Override
            Set<String> projectToolsHere() {
                return Set.of("claude");
            }
        };
        init.found = List.of(CLAUDE_SUBSCRIPTION);
        init.credentialGiven = true;
        init.gitHubGiven = true;
        var prompts = ScriptedPrompts.lines("");
        init.prompts = prompts;
        RecordingOutput.during(init::askFirstRunQuestions);

        var recorded = RecordingOutput.during(() -> init.finishFirstRun(false, true, false));

        prompts.assertFullyConsumed();
        assertEquals(List.of(), init.built);
        assertEquals(List.of(), init.opened);
        assertTrue(recorded.events().stream().anyMatch(e -> e.kind() == RecordingOutput.Kind.WARN
                && e.text().contains("isx did not build tpl-agent")), recorded.events().toString());
    }

    /**
     * A project tool overriding one the agent requires holds the build back too: Antigravity CLI
     * requires agent-cli-tools, which a build here would take from the project.
     */
    @Test
    void aProjectsRequiredToolHoldsTheBuildBack() throws Exception {
        var init = new FirstRunInit() {
            @Override
            Set<String> projectToolsHere() {
                return Set.of("agent-cli-tools");
            }
        };
        init.found = List.of(new HostAgentProbe.HostAgent("antigravity", true, HostAgentProbe.Kind.API_KEY,
                "google", null, null, null, "$GEMINI_API_KEY"));
        init.credentialGiven = true;
        init.gitHubGiven = true;
        init.prompts = ScriptedPrompts.lines("");
        RecordingOutput.during(init::askFirstRunQuestions);
        assertEquals("antigravity", init.chosenAgent.name());

        var recorded = RecordingOutput.during(() -> init.finishFirstRun(false, true, false));

        assertEquals(List.of(), init.built);
        assertEquals(List.of(), init.opened);
        assertTrue(recorded.events().stream().anyMatch(e -> e.kind() == RecordingOutput.Kind.WARN
                && e.text().contains("isx did not build tpl-agent")), recorded.events().toString());
    }

    /** A held-back template built before is said to be built, not to be built again, and is not offered. */
    @Test
    void aHeldBackTemplateBuiltBeforeIsSaidToBeBuilt() throws Exception {
        var init = new FirstRunInit() {
            @Override Set<String> projectToolsHere() { return Set.of("claude"); }
            @Override boolean templateBuilt(String name) { return true; }
        };
        init.found = List.of(CLAUDE_SUBSCRIPTION);
        init.credentialGiven = true;
        init.gitHubGiven = true;
        init.prompts = ScriptedPrompts.lines("");
        RecordingOutput.during(init::askFirstRunQuestions);

        var recorded = RecordingOutput.during(() -> init.finishFirstRun(false, true, false));

        var box = String.join("\n", recorded.frameLines());
        assertTrue(box.contains("tpl-agent is built"), box);
        assertFalse(box.contains("Build it:"), box);
        assertTrue(box.contains("(from a directory without its own .incus-spawn/)"), box);
        assertEquals(List.of(), init.opened);
    }

    /** A kept tpl-agent written for another agent is said to install that agent, not the one chosen. */
    @Test
    void aKeptTemplateForAnotherAgentSaysWhichItInstalls() throws Exception {
        var init = new FirstRunInit();
        init.chosenAgent = init.agent("claude");
        Files.createDirectories(ExampleTemplate.file().getParent());
        Files.writeString(ExampleTemplate.file(), ExampleTemplate.text(init.agent("codex")));

        var recorded = RecordingOutput.during(() -> assertEquals("tpl-agent", init.prepareFirstTemplate()));

        assertEquals("codex", init.templateAgent().name());
        // Wrapped to the frame, so read as the lines join
        var said = String.join(" ", recorded.events().stream().map(e -> e.text()).toList());
        assertTrue(said.contains("it installs Codex CLI, not Claude Code"), recorded.events().toString());
    }

    /** Init never writes over a template of the person's own. */
    @Test
    void anExistingTemplateIsBuiltAsItIs() throws Exception {
        var init = new FirstRunInit();
        init.chosenAgent = init.agent("codex");
        Files.createDirectories(ExampleTemplate.file().getParent());
        Files.writeString(ExampleTemplate.file(), "name: tpl-agent\nparent: tpl-minimal\n# mine\n");

        RecordingOutput.during(() -> assertEquals("tpl-agent", init.prepareFirstTemplate()));

        assertEquals("name: tpl-agent\nparent: tpl-minimal\n# mine\n", Files.readString(ExampleTemplate.file()));
    }

    /** The parent warned of the subscription among its questions: the continuation's build is told so (#3614). */
    @Test
    void theContinuationsBuildIsToldWhatItsParentWarnedOf() throws Exception {
        IsolatedHome.seed("preferred-agent: opencode\nclaude: { oauthToken: \"sk-ant-oat01-x\" }\n");
        var init = new FirstRunInit();
        init.continued = true;
        var params = Map.of("provider", "anthropic");
        init.handedOver = new InitCommand.FirstRunAnswers(false, false, true, true, params, List.of());
        init.prompts = ScriptedPrompts.lines();

        RecordingOutput.during(() -> init.runFirstRun(false));

        assertEquals(List.of("tpl-agent"), init.built);
        var warning = init.agent("opencode").credentialWarning(SpawnConfig.load(), params, Map.of());
        assertNotNull(warning);
        var again = new ArrayList<String>();
        init.credentials.accountWarnings.sayOfTemplates(() -> Map.of(warning, List.of("tpl-agent")), (w, t) -> again.add(w.message()));
        assertEquals(List.of(), again);
    }

    /**
     * The continuation under {@code sg} asks nothing: it reads the settings from config.yaml, and
     * keeps each declined answer it was handed.
     */
    @Test
    void theContinuationAsksNothingAndKeepsEachDeclinedAnswer() throws Exception {
        IsolatedHome.seed("preferred-agent: claude\n");
        var init = new FirstRunInit();
        init.continued = true;
        init.handedOver = InitCommand.FirstRunAnswers.decode(new InitCommand.FirstRunAnswers(false, true, true, true).encode());
        var prompts = ScriptedPrompts.lines();
        init.prompts = prompts;

        var recorded = RecordingOutput.during(() -> {
            assertTrue(init.isFirstRun());
            assertEquals(0, init.runFirstRun(false).getResultValue());
        });

        prompts.assertFullyConsumed();
        assertEquals(List.of(), prompts.questions());
        assertFalse(init.credentialAsked);
        assertFalse(init.gitHubAsked);
        assertEquals(List.of(), init.downloads, "the parent fetches them");
        // Incus Installation ran in the parent
        assertEquals(List.of("subids", "storage-network", "git-remote-helper", "dns", "proxy-service"), init.ran);
        assertEquals("claude", init.chosenAgent.name());
        assertEquals(List.of("tpl-agent"), init.built);
        assertEquals(List.of(), init.opened);
        var box = String.join("\n", recorded.frameLines());
        assertTrue(box.contains("Add Claude Code's account:"), box);
        assertTrue(box.contains("refuses to commit until it has a"), box);
        assertTrue(box.contains("newgrp incus-admin"), box);
    }

    /** What the full walk decided reaches the continuation, which asks nothing: the agents added, the template and the services. */
    @Test
    void theFullWalksAnswersReachTheContinuation() {
        var parent = new FirstRunInit();
        parent.all = true;
        parent.servicesDeclined = true;
        parent.buildLater = true;
        parent.ownTemplate = "tpl-mine";
        parent.moreAgents = List.of(new ExampleTemplate.More(parent.agent("codex"), Map.of()),
                new ExampleTemplate.More(parent.agent("pi"), Map.of("provider", "openai")));
        var handed = InitCommand.FirstRunAnswers.decode(
                new InitCommand.FirstRunAnswers(false, false, false, false, Map.of(), parent.walkWords()).encode());

        var continuation = new FirstRunInit();
        continuation.takeWalk(handed);

        assertTrue(continuation.all);
        assertTrue(continuation.servicesDeclined);
        assertTrue(continuation.buildLater);
        assertEquals("tpl-mine", continuation.ownTemplate);
        assertEquals(List.of("codex", "pi"), continuation.moreAgents.stream().map(m -> m.agent().name()).toList());
        assertEquals(Map.of("provider", "openai"), continuation.moreAgents.get(1).params());
        assertEquals("tpl-mine", continuation.firstTemplateName());

        // A run that asked only the first run's questions hands over none of it
        var plain = new FirstRunInit();
        plain.takeWalk(InitCommand.FirstRunAnswers.decode(new InitCommand.FirstRunAnswers(false, false, false, false).encode()));
        assertFalse(plain.all);
        assertEquals(List.of(), plain.moreAgents);
        assertEquals(ExampleTemplate.NAME, plain.firstTemplateName());
    }

    /**
     * A yes to lifting AppArmor's user namespace restriction reaches the continuation under sg,
     * whose setup lifts it: the question came before the run's one sudo prompt (#3010).
     */
    @Test
    void theYesToPodmanReachesTheContinuation() {
        var parent = new FirstRunInit();
        parent.liftUserNamespaces = true;
        var continuation = new FirstRunInit();
        continuation.takeWalk(InitCommand.FirstRunAnswers.decode(
                new InitCommand.FirstRunAnswers(false, false, false, false, Map.of(), parent.walkWords()).encode()));
        assertTrue(continuation.liftUserNamespaces);

        var declined = new FirstRunInit();
        declined.takeWalk(InitCommand.FirstRunAnswers.decode(new InitCommand.FirstRunAnswers(false, false, false, false).encode()));
        assertFalse(declined.liftUserNamespaces);
    }

    /** {@code a} at the welcome is {@code isx init --all}; Enter is the first run's few questions. */
    @Test
    void aAtTheWelcomeAsksEveryStep() {
        for (var typed : List.of("a", "A", "all")) {
            var init = new FirstRunInit();
            init.prompts = ScriptedPrompts.lines(typed);
            RecordingOutput.during(() -> assertTrue(init.waitToBegin()));
            assertTrue(init.all, typed);
        }
        var init = new FirstRunInit();
        var prompts = ScriptedPrompts.lines("");
        init.prompts = prompts;
        RecordingOutput.during(() -> assertTrue(init.waitToBegin()));
        assertFalse(init.all);
        assertTrue(String.join("\n", prompts.conversation()).contains("type a before Enter"), prompts.conversation().toString());
    }

    @Test
    void theAnswersSurviveTheirEncoding() {
        for (var bits = 0; bits < 16; bits++) {
            var answers = new InitCommand.FirstRunAnswers((bits & 1) != 0, (bits & 2) != 0, (bits & 4) != 0, (bits & 8) != 0);
            assertEquals(answers, InitCommand.FirstRunAnswers.decode(answers.encode()));
        }
        assertNull(InitCommand.FirstRunAnswers.decode(null));
        assertNull(InitCommand.FirstRunAnswers.decode("no-agent"));
        // The provider a first run chose reaches the continuation under sg, which writes the template (#2536)
        var withProvider = new InitCommand.FirstRunAnswers(false, false, true, false, java.util.Map.of("provider", "openai"));
        assertEquals(withProvider, InitCommand.FirstRunAnswers.decode(withProvider.encode()));
    }

    /** A Mac's first run whose agent and GitHub questions are answered, the memory question given {@code answers}. */
    private static FirstRunInit macRun(String... answers) {
        var init = new FirstRunInit();
        init.macOsRun = true;
        init.vmRuns = false;
        init.found = List.of(CLAUDE_SUBSCRIPTION);
        init.credentialGiven = true;
        init.gitHubGiven = true;
        var typed = new ArrayList<>(List.of(""));
        typed.addAll(List.of(answers));
        init.prompts = ScriptedPrompts.lines(typed.toArray(String[]::new));
        return init;
    }

    private static String vmMemory() {
        return SpawnConfig.load().vm(w -> {}).memory();
    }

    /** On a Mac the VM's memory is asked before it starts (#3572): Enter keeps the default, and does not pin it. */
    @Test
    void aMacsFirstRunShowsTheVmsMemoryAndEnterAcceptsIt() throws Exception {
        for (var accepted : List.of("", "19.2 GiB", "19.2gib")) {
            var init = macRun(accepted);

            RecordingOutput.during(init::askFirstRunQuestions);

            var prompts = (ScriptedPrompts) init.prompts;
            prompts.assertFullyConsumed();
            assertEquals("Memory [19.2 GiB]: ", prompts.questions().getLast());
            assertNull(vmMemory(), "the default is not written: " + accepted);
        }
    }

    /** A size the VM cannot have is said to be one and asked again; the one it can have is saved as typed. */
    @Test
    void aMacsFirstRunSavesTheMemoryTyped() throws Exception {
        var init = macRun("16", "12.5GiB", "1GiB", "64GiB", "150%", " 50% ");

        RecordingOutput.during(init::askFirstRunQuestions);

        var prompts = (ScriptedPrompts) init.prompts;
        prompts.assertFullyConsumed();
        assertEquals("50%", vmMemory());
        var said = said(prompts);
        assertEquals(2, said.split("not a size isx can read", -1).length - 1, said);
        assertEquals(1, said.split("needs at least 2 GiB", -1).length - 1, said);
        assertEquals(2, said.split("has only 32 GiB", -1).length - 1, said);
    }

    /** Asked only where it decides something: never on Linux, of a person set up before, over a set size, or beside a running VM. */
    @Test
    void theVmsMemoryIsAskedOnlyAtAMacsFirstSetup() throws Exception {
        var linux = macRun();
        linux.macOsRun = false;
        var running = macRun();
        running.vmRuns = true;
        var unknown = macRun();
        unknown.hostMemory = -1;
        for (var init : List.of(linux, running, unknown)) assertMemoryNotAsked(init);

        var config = SpawnConfig.load();
        config.useVm(new dev.incusspawn.config.VmConfig("8GiB"));
        config.save();
        assertMemoryNotAsked(macRun());
        assertEquals("8GiB", vmMemory());

        config = SpawnConfig.load();
        config.useVm(dev.incusspawn.config.VmConfig.DEFAULT);
        config.save();
        Files.writeString(dev.incusspawn.Environment.initCompleteMarker(), "1");
        assertMemoryNotAsked(macRun());
        assertEquals(List.of(), RecordingOutput.during(macRun()::sayVmMemory).lines());
    }

    private static void assertMemoryNotAsked(FirstRunInit init) throws Exception {
        RecordingOutput.during(init::askFirstRunQuestions);
        ((ScriptedPrompts) init.prompts).assertFullyConsumed();
        assertFalse(said((ScriptedPrompts) init.prompts).contains("memory"), said((ScriptedPrompts) init.prompts));
    }

    /** Without a terminal the default is taken, and the line that says so names the setting. */
    @Test
    void aMacsFirstSetupWithoutATerminalNamesTheSetting() throws Exception {
        var init = macRun();
        init.prompts = null;
        var said = String.join(" ", RecordingOutput.during(init::sayVmMemory).lines());
        assertTrue(said.contains("19.2 GiB of the 32 GiB"), said);
        assertTrue(said.contains("vm.memory"), said);
    }

    /** {@code --all} asks the steps a first run leaves for later too, before the work. */
    @Test
    void allAsksEveryStepInTurn() throws Exception {
        var init = new FirstRunInit();
        init.all = true;
        init.found = List.of(CLAUDE_SUBSCRIPTION);
        init.prompts = ScriptedPrompts.lines("", "");

        RecordingOutput.during(init::askFirstRunQuestions);

        assertEquals(List.of("agent-credential", "github", "credentials", "search-paths", "code-directories", "mcp"), init.ran);
    }

    /** A step's answer flag runs that step in a first run, with the answer and no question. */
    @Test
    void anAnswerFlagRunsItsStep() throws Exception {
        var init = new FirstRunInit();
        init.found = List.of(CLAUDE_SUBSCRIPTION);
        init.credentialGiven = true;
        init.gitHubGiven = true;
        init.codeDirAnswers = List.of("/tmp");
        init.prompts = ScriptedPrompts.lines("");

        RecordingOutput.during(init::askFirstRunQuestions);

        assertEquals(List.of("agent-credential", "github", "code-directories"), init.ran);
    }

    /** A host where init completed once gets the menu, never the first run again; one with no terminal keeps its walk. */
    @Test
    void onlyAFreshHostAtATerminalGetsTheFirstRun() throws Exception {
        var init = new FirstRunInit();
        init.prompts = ScriptedPrompts.lines();
        assertTrue(init.isFirstRun());
        init.format = "json";
        assertFalse(init.isFirstRun());
        init.format = null;
        init.prompts = null;
        assertFalse(init.isFirstRun());
        init.prompts = ScriptedPrompts.lines();
        Files.createDirectories(dev.incusspawn.Environment.configDir());
        Files.writeString(dev.incusspawn.Environment.initCompleteMarker(), "1");
        assertFalse(init.isFirstRun());
        init.all = true;
        assertTrue(init.isFirstRun());
    }

    /**
     * Every step today's init runs is in the first run or in the menu, so none is dropped from
     * both: the steps {@code isx init --plan} reads, on Linux and on macOS.
     */
    @Test
    void everyStepIsInTheFirstRunOrInTheMenu() {
        var init = new InitCommand() {
            // A host every step concerns, whichever host runs the test
            @Override
            HostSetup host() {
                return new HostSetup(this) {
                    @Override
                    boolean podmanStepApplies() {
                        return true;
                    }
                };
            }
        };
        for (var macOs : List.of(false, true)) {
            init.macOsRun = macOs;
            var firstRun = new HashSet<String>();
            init.firstRunSteps(macOs).forEach(s -> firstRun.add(s.id()));
            for (var step : init.planSteps(macOs)) {
                assertTrue(firstRun.contains(step.id()) || init.menuSteps().contains(step.id()),
                        step.id() + (macOs ? " (macOS)" : " (Linux)") + " is in neither the first run nor the menu");
            }
        }
    }

    /** The gh login is a choice the person types: Enter is asked again and never takes it, and None for now is an option (#2528). */
    @Test
    void theGhLoginIsNamedAndEnterNeverTakesIt() throws Exception {
        var read = new AtomicBoolean();
        var setup = new CredentialSetup() {
            @Override
            String readGhAuthToken() {
                read.set(true);
                return null;
            }
        };
        var prompts = ScriptedPrompts.lines("", "3");

        RecordingOutput.during(() -> assertFalse(setup.offerGitHubForAgent(SpawnConfig.load(), prompts, "jdoe")));

        prompts.assertFullyConsumed();
        assertFalse(read.get());
        var said = said(prompts);
        assertTrue(said.contains("2. Your own account, jdoe"), said);
        // Each option says its cost: whose name is on the work, and whose access the token has (#2528)
        assertTrue(said.contains("1. A separate account for the agent (recommended)"), said);
        // Said of the token isx suggests: the guide then offers a classic one for collaborator access (#3190)
        assertTrue(said.contains("token isx suggests, the agent can work only on the"), said);
        assertTrue(said.contains("repositories this account owns, or those of an"), said);
        assertFalse(said.contains("you open to"), "that reads as inviting a collaborator, where the token cannot write:\n" + said);
        assertTrue(said.contains("Quickest. People cannot tell the agent's work from"), said);
        assertTrue(said.contains("yours. It uses gh's token, with all of your access."), said);
        assertFalse(said.contains("reach"), "say which repositories, not what it can reach:\n" + said);
        assertTrue(said.contains("3. None for now"), said);
        assertEquals(List.of("Choice: ", "Choice: "), prompts.questions());
        IsolatedHome.assertNothingSaved();
    }

    /** For Copilot CLI, the gh-login option says which of gh's tokens it takes (#2537). */
    @Test
    void forCopilotTheGhLoginSaysWhichTokenCopilotTakes() throws Exception {
        var setup = new CredentialSetup();
        setup.forCopilot = true;
        var prompts = ScriptedPrompts.lines("3");

        RecordingOutput.during(() -> assertFalse(setup.offerGitHubForAgent(SpawnConfig.load(), prompts, "jdoe")));

        var said = said(prompts);
        assertTrue(said.contains("Copilot CLI does not take a classic token from gh."), said);
        IsolatedHome.assertNothingSaved();
    }

    /**
     * For Copilot CLI, the token guide says the token page does not add Copilot Requests (#2537),
     * and says before the steps that a classic token does not work for it: a person who made a
     * token for Git and gh learned that isx accepts both kinds.
     */
    @Test
    void forCopilotTheTokenGuideRequiresAFineGrainedTokenWithCopilotRequests() throws Exception {
        var setup = new CredentialSetup();
        setup.forCopilot = true;
        // The agent's own token, Enter goes back to the options, then None for now
        var prompts = ScriptedPrompts.lines("1").secret("").line("2");

        var recorded = RecordingOutput.during(() -> assertFalse(setup.offerGitHubForAgent(SpawnConfig.load(), prompts, null)));

        var said = said(prompts);
        assertTrue(said.contains("Copilot CLI also needs \"Copilot Requests\""), said);
        assertFalse(said.contains("create a classic token"), said);
        // Joined by spaces, so the check does not depend on where the lines wrap
        var reported = String.join(" ", recorded.lines());
        assertTrue(reported.contains("Copilot CLI needs the token you paste here to be fine-grained."), reported);
        assertTrue(reported.contains("A classic token, which isx accepts for Git and gh, does not work for Copilot CLI."), reported);
        assertFalse(reported.contains("A fine-grained token can change only"), reported);
        IsolatedHome.assertNothingSaved();
    }

    /**
     * Another agent's token guide names no Copilot permission and no Copilot opening; it names
     * Copilot CLI only where it says Copilot CLI does not take a classic token.
     */
    @Test
    void theTokenGuideNamesNoCopilotPermissionForAnotherAgent() throws Exception {
        var setup = new CredentialSetup();
        var prompts = ScriptedPrompts.lines("1").secret("").line("2");

        var output = RecordingOutput.during(() -> assertFalse(setup.offerGitHubForAgent(SpawnConfig.load(), prompts, null)));

        var said = said(prompts);
        assertFalse(said.contains("Copilot Requests"), said);
        assertTrue(said.contains("but Copilot CLI does not take a\n  classic token."), said);
        assertTrue(output.events().stream().noneMatch(e -> e.text().contains("Copilot CLI needs")
                || e.text().contains("does not work for Copilot CLI")), output.events()::toString);
        IsolatedHome.assertNothingSaved();
    }

    /** The gh login's token is read by its prefix: a classic one is named as not taken by Copilot CLI. */
    @Test
    void forCopilotAClassicGhTokenIsSavedWithAWarning() throws Exception {
        var output = choosingGhLoginFor("ghp_" + "a".repeat(36));

        var warns = output.events(RecordingOutput.Kind.WARN);
        assertEquals(1, warns.size(), warns::toString);
        assertTrue(warns.get(0).text().replace('\n', ' ').contains("it is a classic token"), warns::toString);
    }

    @Test
    void forCopilotAFineGrainedGhTokenNamesCopilotRequests() throws Exception {
        var output = choosingGhLoginFor("github_pat_" + "a".repeat(30));

        var warns = output.events(RecordingOutput.Kind.WARN);
        assertEquals(1, warns.size(), warns::toString);
        assertTrue(warns.get(0).text().contains("'Copilot Requests' permission"), warns::toString);
    }

    @Test
    void forCopilotABrowserSignInsTokenIsSavedWithoutAWarning() throws Exception {
        var output = choosingGhLoginFor("gho_" + "a".repeat(36));

        assertEquals(List.of(), output.events(RecordingOutput.Kind.WARN));
    }

    /**
     * Option 1 is an account of the agent's own, so a pasted token of gh's account is asked
     * about, and No goes back to the paste prompt (#2544).
     */
    @Test
    void theAgentsOwnAccountRefusesTheGhLoginsTokenUnlessConfirmed() throws Exception {
        var setup = new CredentialSetup() {
            // The real check around GitHub's answer, so the email question is seen in its place
            @Override
            GitHubUser fetchGitHubUser(String t) {
                return t.equals("ghp_mine") ? new GitHubUser("JDoe", 1, "jane@example.org")
                        : new GitHubUser("jdoe-bot", 2, "bot@example.org");
            }
        };
        // No to the own account, then the agent's token and its email question
        var prompts = ScriptedPrompts.lines("1").secret("ghp_mine").line("n").secret("ghp_agent").line("");

        RecordingOutput.during(() -> assertTrue(setup.offerGitHubForAgent(SpawnConfig.load(), prompts, "jdoe")));

        prompts.assertFullyConsumed();
        assertTrue(prompts.conversation().contains("The agent would act on GitHub as you."), prompts.conversation()::toString);
        // The own account's token never reached the email question
        assertEquals(1, prompts.conversation().stream().filter(l -> l.startsWith("Which email")).count(),
                prompts.conversation()::toString);
        assertEquals("ghp_agent", savedGitHubToken());
    }

    /** A pasted classic token is saved, and named as not taken by Copilot CLI. */
    @Test
    void forCopilotAPastedClassicTokenIsSavedWithAWarning() throws Exception {
        var setup = new CredentialSetup() {
            @Override
            GitHubVerifyResult verifyGitHubToken(String t, Prompts p, java.util.function.Predicate<String> keep) {
                return new GitHubVerifyResult("jdoe-bot", "bot@example.com");
            }
        };
        setup.forCopilot = true;
        var prompts = ScriptedPrompts.lines("1").secret("ghp_" + "a".repeat(36));

        var output = RecordingOutput.during(() -> assertTrue(setup.offerGitHubForAgent(SpawnConfig.load(), prompts, null)));

        var warns = output.events(RecordingOutput.Kind.WARN);
        assertEquals(1, warns.size(), warns::toString);
        assertTrue(warns.get(0).text().replace('\n', ' ').contains("it is a classic token"), warns::toString);
        assertEquals("ghp_" + "a".repeat(36), savedGitHubToken());
    }

    /**
     * The agent's GitHub account step follows the agent the build installs: a kept tpl-agent
     * listing Copilot CLI gets its guidance though another agent was chosen, and the reverse not.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"copilot, claude, true", "claude, copilot, false"})
    void theAgentsGitHubStepFollowsTheTemplatesAgent(String kept, String chosen, boolean copilot) throws Exception {
        var asked = new ArrayList<Boolean>();
        var init = new InitCommand() {
            @Override Prompts prompts() { return ScriptedPrompts.lines(); }
            @Override String ghLogin() { return null; }

            @Override
            Map<CredentialCheck.Missing, List<String>> agentGaps() {
                return Map.of(new CredentialCheck.Missing("GitHub token", "isx account add github"), List.of("tpl-agent"));
            }
        };
        init.credentials = new CredentialSetup() {
            @Override
            boolean offerGitHubForAgent(SpawnConfig config, Prompts prompts, String login) {
                asked.add(forCopilot);
                return false;
            }
        };
        var agents = init.codingAgentTools();
        init.chosenAgent = agents.stream().filter(a -> a.name().equals(chosen)).findFirst().orElseThrow();
        Files.createDirectories(ExampleTemplate.file().getParent());
        Files.writeString(ExampleTemplate.file(),
                ExampleTemplate.text(agents.stream().filter(a -> a.name().equals(kept)).findFirst().orElseThrow()));

        RecordingOutput.during(init::setUpAgentCredential);

        assertEquals(List.of(copilot), asked);
    }

    /**
     * A kept template that lists Claude's provider itself asked for the Claude account, so the step
     * does not call it isx's default or say to skip it for another provider (#2674).
     */
    @Test
    void aKeptTemplatesListedProviderIsNotCalledTheDefault() throws Exception {
        var said = new java.util.LinkedHashMap<String, Boolean>();
        for (var tools : List.of("  - pi\n", "  - pi: {provider: openai, providers: anthropic}\n")) {
            var init = new InitCommand() {
                @Override Prompts prompts() { return ScriptedPrompts.lines(); }

                @Override
                Map<CredentialCheck.Missing, List<String>> agentGaps() {
                    return Map.of(new CredentialCheck.Missing("Anthropic API key, OAuth token, or Vertex AI",
                            "isx account add claude"), List.of("tpl-agent"));
                }
            };
            init.chosenAgent = init.codingAgentTools().stream().filter(a -> a.name().equals("pi")).findFirst().orElseThrow();
            Files.createDirectories(ExampleTemplate.file().getParent());
            Files.writeString(ExampleTemplate.file(), "name: tpl-agent\nparent: tpl-minimal\ntools:\n" + tools);

            var lines = RecordingOutput.during(init::setUpAgentCredential).lines();
            said.put(tools.strip(), lines.stream().anyMatch(l -> l.contains("works with several providers")));
            assertTrue(lines.stream().anyMatch(l -> l.contains("Claude")), String.join("\n", lines));
        }
        assertEquals(List.of(true, false), List.copyOf(said.values()), said.toString());
    }

    /** Chooses the gh login, holding {@code token}, for Copilot CLI; the token is saved. */
    private static RecordingOutput choosingGhLoginFor(String token) throws Exception {
        var setup = new CredentialSetup() {
            @Override
            String readGhAuthToken() {
                return token;
            }

            @Override
            GitHubVerifyResult verifyGitHubToken(String t, Prompts p, java.util.function.Predicate<String> keep) {
                return new GitHubVerifyResult("jdoe", "jdoe@example.com");
            }
        };
        setup.forCopilot = true;
        var prompts = ScriptedPrompts.lines("2");
        var output = RecordingOutput.during(() -> assertTrue(setup.offerGitHubForAgent(SpawnConfig.load(), prompts, "jdoe")));
        prompts.assertFullyConsumed();
        assertEquals(token, savedGitHubToken());
        return output;
    }

    /** The token config.yaml holds for the GitHub account the first run saved. */
    private static String savedGitHubToken() {
        return dev.incusspawn.config.AccountResolver.navigate(SpawnConfig.load().tree(), "github.accounts.default.token");
    }

    /** Every coding agent's first template has an account the first run can name. */
    @Test
    void everyAgentsFirstTemplateIsKnownToTheCredentialCheck() {
        var init = new InitCommand();
        for (var agent : AgentCommand.agents(ToolDefLoader.CDI_TOOLS)) {
            init.chosenAgent = agent;
            for (var gap : init.agentGaps().keySet()) assertFalse(gap.command().isBlank(), agent.name());
        }
    }
}
