package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.McpConfig;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.HostLock;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static dev.incusspawn.command.IsolatedHome.*;
import static org.junit.jupiter.api.Assertions.*;

/**
 * The "Agent Access over MCP" step of {@code isx init}: registering {@code isx mcp} with Claude
 * Code, and approving templates. What an agent may branch from is decided here and nowhere
 * else, so what reaches {@code mcp.yaml} is asserted on disk.
 */
@ExtendWith(IsolatedHome.class)
class McpInitFlowTest {

    /** InitCommand with the host stubbed out: which commands exist, Claude Code's MCP list. */
    static final class Host extends InitCommand {
        boolean hasClaude = true;
        boolean registrationWorks = true;
        String isx = "/home/u/.local/bin/isx";
        Set<String> built = Set.of();
        /** What mcp.yaml becomes, once, while the step asks about its templates: a person's edit in an editor. */
        String editedMeanwhile;
        /** Whether the step's thread is interrupted while it asks, so that its wait for a held lock ends at once. */
        boolean interruptedMeanwhile;
        /** Whether mcp.yaml is removed while the step asks, as a dotfiles checkout may do. */
        boolean removedMeanwhile;
        /** What {@code isx init mcp} asks through. */
        ScriptedPrompts terminal;

        @Override
        Prompts prompts() {
            return terminal;
        }
        final List<String> registrations = new ArrayList<>();
        final List<String> registeredAgain = new ArrayList<>();

        @Override
        boolean hostHasCommand(String command) {
            return !command.equals("claude") || hasClaude;
        }

        /** Registers isx in Claude Code's user scope, as {@code claude mcp add --scope user} would. */
        void register() throws java.io.IOException {
            Files.writeString(Path.of(System.getProperty("user.home")).resolve(".claude.json"),
                    "{\"mcpServers\": {\"isx\": {\"command\": \"isx\", \"args\": [\"mcp\"]}}}");
        }

        @Override
        boolean registerClaudeMcp(String isxPath) {
            registrations.add(isxPath);
            if (registrationWorks) {
                try {
                    register();
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
            return registrationWorks;
        }

        @Override
        void registerClaudeMcpAgain(String isxPath) {
            registeredAgain.add(isxPath);
        }

        // Every command but the registration above: 'claude mcp get' would start isx mcp and its sweep
        @Override
        int runSilently(String... command) {
            throw new AssertionError("the step ran " + String.join(" ", command));
        }

        // The developer's own CLAUDE_CONFIG_DIR would point the step at their real configuration
        @Override
        String claudeConfigDirEnv() {
            return null;
        }

        @Override
        String isxPath() {
            return isx;
        }

        @Override
        boolean templateBuilt(String name) {
            if (removedMeanwhile) {
                try {
                    Files.deleteIfExists(McpConfig.file());
                } catch (java.io.IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            }
            if (interruptedMeanwhile) Thread.currentThread().interrupt();
            if (editedMeanwhile != null) {
                try {
                    seedMcp(editedMeanwhile);
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
                editedMeanwhile = null;
            }
            return built.contains(name);
        }
    }

    private static Map<String, ImageDef> defs(String... yamls) throws Exception {
        var defs = new LinkedHashMap<String, ImageDef>();
        for (var yaml : yamls) {
            var def = ImageDef.parseYaml(yaml);
            defs.put(def.getName(), def);
        }
        return defs;
    }

    /** A root, a plain child, a child that installs Claude, and a grandchild inheriting it. */
    private static Map<String, ImageDef> templates() throws Exception {
        return defs("name: tpl-minimal\n",
                "name: tpl-dev\nparent: tpl-minimal\ntools: [gh]\n",
                "name: tpl-agent\nparent: tpl-dev\ntools: [claude]\n",
                "name: tpl-agent-java\nparent: tpl-agent\ntools: [maven-3]\n");
    }

    private static void run(Host host, ScriptedPrompts prompts) throws Exception {
        host.setupMcp(prompts, templates());
        prompts.assertFullyConsumed();
    }

    /** The exit code of {@code isx mcp setup}, every scripted answer asked for. */
    private static int setupAlone(Host host, ScriptedPrompts prompts) throws Exception {
        var defs = templates();
        var exit = host.setupMcpAlone(prompts, () -> defs);
        prompts.assertFullyConsumed();
        return exit;
    }

    /** Everything the step reported, steps and warnings alike, a line each. */
    private static String reported(RecordingOutput.Work body) {
        return String.join("\n", RecordingOutput.during(body).lines());
    }

    private static List<String> approved() {
        return McpConfig.load().templates();
    }

    /** Writes {@code yaml} as the mcp.yaml the step reads. */
    private static void seedMcp(String yaml) throws Exception {
        Files.createDirectories(McpConfig.file().getParent());
        Files.writeString(McpConfig.file(), yaml);
    }

    private static void assertMcpUnchanged(String seeded) throws Exception {
        assertEquals(seeded, Files.readString(McpConfig.file()), "mcp.yaml should not have been rewritten");
    }

    /** Neither file was written: the step saves only mcp.yaml, and only on a change. */
    private static void assertNothingSavedAnywhere() {
        assertFalse(Files.exists(McpConfig.file()), "mcp.yaml was written");
        assertNothingSaved();
    }

    /**
     * #2078: without Claude Code the step still approves templates, for whichever MCP client the
     * person uses, registers nothing, and names the generic entry {@code isx mcp config} prints.
     */
    @Test
    void withoutClaudeCodeOnTheHostTemplatesAreStillApproved() throws Exception {
        var host = new Host();
        host.hasClaude = false;
        var prompts = ScriptedPrompts.lines("y", "n", "y");
        var out = reported(() -> run(host, prompts));
        assertEquals(List.of("Let agents on " + dev.incusspawn.Platform.thisComputer() + " use isx over MCP? (y/N): ",
                "tpl-agent (not built yet: isx build tpl-agent)? (y/N): ",
                "tpl-agent-java (not built yet: isx build tpl-agent-java)? (y/N): "),
                prompts.questions().stream().map(BuildOutput::stripAnsi).toList());
        assertEquals(List.of("tpl-agent-java"), approved());
        assertEquals(List.of(), host.registrations);
        assertTrue(out.contains("isx mcp config"), out);
        assertFalse(out.contains("Claude Code's permissions"), out);
    }

    /**
     * A note that would carry its question past the frame is said before it, and the command on
     * a line of its own, so a long name cannot carry it past the frame (#2542).
     */
    @Test
    void aLongNamesNoteIsSaidBeforeItsQuestion() throws Exception {
        var name = "tpl-agent-java-quarkus";
        var prompts = ScriptedPrompts.lines("y", "y");
        var out = reported(() -> new Host().setupMcp(prompts, defs("name: tpl-minimal\n",
                "name: tpl-dev\nparent: tpl-minimal\ntools: [gh]\n",
                "name: " + name + "\nparent: tpl-dev\ntools: [claude]\n")));
        prompts.assertFullyConsumed();

        assertTrue((name + " (not built yet: isx build " + name + ")? (y/N): ").length() > InitCommand.BOX_WIDTH - 6,
                "the name is long enough to need the note before its question");
        assertTrue(prompts.questions().stream().map(BuildOutput::stripAnsi).toList().contains(name + "? (y/N): "),
                prompts.questions()::toString);
        assertTrue(prompts.conversation().contains(name + " is not built yet. To build it, run:"),
                prompts.conversation()::toString);
        assertTrue(out.contains("isx build " + name), out);
        assertEquals(List.of(name), approved());
    }

    /** #2078: without Claude Code, approved templates are the whole setup, so a re-run asks one question. */
    @Test
    void withoutClaudeCodeAReRunKeepsTheApprovalsWithOneEnter() throws Exception {
        var seeded = "templates: [tpl-agent]\n";
        seedMcp(seeded);
        var host = new Host();
        host.hasClaude = false;
        var prompts = ScriptedPrompts.lines("");
        var out = reported(() -> run(host, prompts));
        assertEquals(List.of("Choice, or Enter to keep it as it is: "),
                prompts.questions().stream().map(BuildOutput::stripAnsi).toList());
        assertTrue(out.contains("Approved templates:\ntpl-agent."), out);
        assertMcpUnchanged(seeded);
        assertEquals(List.of(), host.registrations);
    }

    /** #2078: without Claude Code, the menu's {@code n} still says how to turn it off. */
    @Test
    void withoutClaudeCodeTheMenuSaysHowToTurnItOff() throws Exception {
        var seeded = "templates: [tpl-agent]\n";
        seedMcp(seeded);
        var host = new Host();
        host.hasClaude = false;
        var out = reported(() -> run(host, ScriptedPrompts.lines("n")));
        assertTrue(out.replace('\n', ' ').contains("To turn it off, choose 't' and decline every template"), out);
        assertMcpUnchanged(seeded);
        assertEquals(List.of(), host.registrations);
    }

    @Test
    void withoutClaudeCodeEndOfInputLeavesItOff() throws Exception {
        var host = new Host();
        host.hasClaude = false;
        host.setupMcp(ScriptedPrompts.lines(), templates());
        assertNothingSavedAnywhere();
        assertEquals(List.of(), host.registrations);
    }

    @Test
    void itIsOffByDefaultAndANonInteractiveInitLeavesItOff() throws Exception {
        // 'isx init </dev/null': every prompt reads end of input.
        var host = new Host();
        host.setupMcp(ScriptedPrompts.lines(), templates());
        assertNothingSavedAnywhere();
        assertEquals(List.of(), host.registrations);

        run(host, ScriptedPrompts.lines(""));
        assertNothingSavedAnywhere();
    }

    /**
     * The questions are shown through the prompts that read their answers (#1703): what the step
     * asks is what a test sees, the template questions under the group that names them.
     */
    @Test
    void theStepAsksThroughItsPrompts() throws Exception {
        var host = new Host();
        var prompts = ScriptedPrompts.lines("y", "n", "y");
        var recorded = RecordingOutput.during(() -> run(host, prompts));

        assertEquals(List.of("Let agents on " + dev.incusspawn.Platform.thisComputer() + " use isx over MCP? (y/N): ",
                "tpl-agent (not built yet: isx build tpl-agent)? (y/N): ",
                "tpl-agent-java (not built yet: isx build tpl-agent-java)? (y/N): "),
                prompts.questions().stream().map(BuildOutput::stripAnsi).toList());
        assertEquals(List.of("Approve the templates agents may create instances from"),
                recorded.events(RecordingOutput.Kind.GROUP).stream().map(RecordingOutput.Event::msg).toList());
    }

    @Test
    void enablingRegistersItAndAsksOnlyAboutTemplatesThatInstallClaude() throws Exception {
        var host = new Host();
        // Enable; then tpl-agent (asked first, sorted) no, tpl-agent-java yes.
        run(host, ScriptedPrompts.lines("y", "n", "y"));
        assertEquals(List.of("/home/u/.local/bin/isx"), host.registrations);
        assertEquals(List.of("tpl-agent-java"), approved());
    }

    /**
     * #2099: the step reads the registration from Claude Code's own {@code ~/.claude.json}, as the
     * plan does. Asking Claude Code ({@code claude mcp get}) starts the server it names, so isx mcp
     * would resume and sweep orphans, stopping or destroying instances, for a yes or no question.
     */
    @Test
    void theRegistrationIsReadFromClaudeCodesFileWithoutStartingAnything() throws Exception {
        var host = new Host();
        host.register();
        seedMcp("templates: [tpl-agent]\n");
        var prompts = ScriptedPrompts.lines("");
        var out = reported(() -> run(host, prompts));
        assertTrue(out.contains("isx mcp is registered with Claude Code."), out);
        assertEquals(List.of(), host.registrations, "already registered: not again");
    }

    /** #3563: an entry whose isx is gone is said, in both forms, and replaced only on a yes, never at end of input. */
    @Test
    void anEntryWhoseIsxIsGoneIsOfferedToBeRegisteredAgain() throws Exception {
        seedMcp("templates: [tpl-agent]\n");
        for (var form : McpLaunch.Form.values()) {
            Files.writeString(Path.of(System.getProperty("user.home")).resolve(".claude.json"),
                    McpEntryProbeTest.claudeEntry(McpLaunch.command("/nowhere/bin/isx", form)));
            var host = new Host();
            var prompts = ScriptedPrompts.lines("", "");
            var out = reported(() -> run(host, prompts));
            assertTrue(out.contains("its entry runs /nowhere/bin/isx, which is not there"), out);
            assertFalse(out.contains("isx mcp is registered with Claude Code."), out);
            assertEquals("Register isx mcp with Claude Code again? (Y/n): ",
                    BuildOutput.stripAnsi(prompts.questions().getFirst()));
            assertEquals(List.of("/home/u/.local/bin/isx"), host.registeredAgain);

            var declining = new Host();
            var declined = reported(() -> run(declining, ScriptedPrompts.lines("n", "")));
            assertTrue(declined.contains("isx mcp register claude"), declined);
            declining.setupMcp(ScriptedPrompts.lines(), templates());
            assertEquals(List.of(), declining.registeredAgain);
            assertEquals(List.of(), declining.registrations, "Claude Code refuses a second entry of that name");
        }
    }

    /** A {@code ~/.claude.json} that is not JSON leaves the step alone, as an unreadable mcp.yaml does, rather than guessing. */
    @Test
    void anUnreadableClaudeCodeConfigurationIsReportedAndChangesNothing() throws Exception {
        var host = new Host();
        Files.writeString(Path.of(System.getProperty("user.home")).resolve(".claude.json"), "{not json");
        var out = reported(() -> run(host, ScriptedPrompts.lines()));
        assertTrue(out.contains("Could not read Claude Code's configuration"), out);
        assertTrue(out.contains("isx mcp setup"), out);
        assertEquals(List.of(), host.registrations);
        assertNothingSavedAnywhere();
    }

    @Test
    void aTemplateApprovedEarlierIsTheDefaultAndHandApprovedOnesAreKept() throws Exception {
        var host = new Host();
        host.register();
        seedMcp("templates: [tpl-dev, tpl-agent]\n");
        // Already set up: 't' to change; Enter keeps tpl-agent; Enter declines tpl-agent-java.
        run(host, ScriptedPrompts.lines("t", "", ""));
        assertEquals(List.of(), host.registrations, "already registered: not again");
        assertEquals(List.of("tpl-dev", "tpl-agent"), approved(),
                "tpl-dev was approved by hand and is not this step's to drop");
    }

    @Test
    void unapprovingATemplateRemovesIt() throws Exception {
        var host = new Host();
        host.register();
        seedMcp("templates: [tpl-agent, tpl-agent-java]\nmax-instances: 5\n");
        run(host, ScriptedPrompts.lines("t", "n", "y"));
        assertEquals(List.of("tpl-agent-java"), approved());
        assertEquals(5, McpConfig.load().maxInstances(), "the other settings survive");
    }

    /** #3769: a template a person removed while the step asked must not be approved again by its save. */
    @Test
    void anEditDuringTheQuestionsStaysAndARemovedApprovalIsNotRestored() throws Exception {
        var host = new Host();
        host.register();
        seedMcp("templates: [tpl-dev, tpl-agent]\n");
        host.editedMeanwhile = "templates: [tpl-minimal]\nmax-instances: 2\norphan-grace-hours: 1\n";
        // Enter keeps tpl-agent, which the edit has removed; tpl-agent-java is approved.
        var out = reported(() -> run(host, ScriptedPrompts.lines("t", "", "y")));
        assertEquals(List.of("tpl-minimal", "tpl-agent-java"), approved());
        assertEquals(2, McpConfig.load().maxInstances());
        assertEquals(1, McpConfig.load().orphanGraceHours());
        assertTrue(out.contains("Approved templates saved\ntpl-minimal, tpl-agent-java."), "it lists what the file now approves: " + out);
    }

    /** #3769: a No to a template approved meanwhile changes nothing, so the step says that agents may use it. */
    @Test
    void anApprovalAddedDuringTheQuestionsIsListedWhenNoAnswerChangesOne() throws Exception {
        var host = new Host();
        host.register();
        seedMcp("templates: [tpl-agent]\n");
        var edited = "templates: [tpl-agent, tpl-agent-java]\n";
        host.editedMeanwhile = edited;
        var out = reported(() -> run(host, ScriptedPrompts.lines("t", "y", "n")));
        assertMcpUnchanged(edited);
        assertFalse(out.contains("stay as they were"), out);
        assertTrue(out.contains("Approved templates now:\ntpl-agent, tpl-agent-java."), out);
    }

    /** #3769: the limits of a file that cannot be read are not replaced by those read before the questions. */
    @Test
    void anEditThatLeavesTheFileInvalidIsReportedAndNothingIsSaved() throws Exception {
        var host = new Host();
        host.register();
        seedMcp("templates: [tpl-agent]\n");
        var edited = "templates: [tpl-agent]\nmax-instance: 2\n";
        host.editedMeanwhile = edited;
        var exit = new int[1];
        var out = reported(() -> exit[0] = setupAlone(host, ScriptedPrompts.lines("t", "y", "y")));
        assertEquals(1, exit[0], "'isx mcp setup && ...' must not go on");
        assertMcpUnchanged(edited);
        assertTrue(out.contains("unknown key max-instance"), out);
        assertTrue(out.contains("Your answers were not saved."), out);
        assertFalse(out.contains("Approved templates saved"), out);
    }

    /** A file removed meanwhile took its limits with it: a save would leave the wider defaults in their place. */
    @Test
    void aFileRemovedDuringTheQuestionsIsNotMadeAgainWithoutItsLimits() throws Exception {
        var host = new Host();
        host.register();
        seedMcp("templates: [tpl-agent]\nmax-instances: 2\n");
        host.removedMeanwhile = true;
        var exit = new int[1];
        var out = reported(() -> exit[0] = setupAlone(host, ScriptedPrompts.lines("t", "y", "y")));
        assertEquals(1, exit[0]);
        assertFalse(Files.exists(McpConfig.file()), "mcp.yaml was made again with the default limits");
        assertTrue(out.contains("was removed after isx read it"), out);
        assertTrue(out.contains("Your answers were not saved."), out);
    }

    /** {@code isx init mcp} is the same step, so its failure is an exit code there too. */
    @Test
    void initsStepAloneExitsOneWhenItCouldNotAsk() throws Exception {
        var host = new Host();
        host.terminal = ScriptedPrompts.lines();
        seedMcp("templates: [tpl-agent\n");
        var exit = new int[1];
        reported(() -> exit[0] = host.runOne("mcp"));
        assertEquals(1, exit[0]);
        Files.delete(McpConfig.file());
        reported(() -> exit[0] = host.runOne("mcp"));
        assertEquals(0, exit[0], "end of input declines, which is no failure");
    }

    /** A lock another isx holds past the wait: init goes on past the step, told that nothing was saved. */
    @Test
    void answersThatCannotTakeTheLockAreReportedAsNotSaved() throws Exception {
        var host = new Host();
        host.register();
        var seeded = "templates: [tpl-agent]\n";
        seedMcp(seeded);
        host.interruptedMeanwhile = true;
        var held = new CountDownLatch(1);
        var done = new CountDownLatch(1);
        var holder = Thread.ofPlatform().start(() -> {
            try (var lock = HostLock.acquire(Environment.lockDir().resolve(".mcp.lock"), "saving mcp.yaml", waiting -> {})) {
                held.countDown();
                done.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        var exit = new int[1];
        String out;
        try {
            assertTrue(held.await(30, TimeUnit.SECONDS), "the lock is held");
            out = reported(() -> exit[0] = setupAlone(host, ScriptedPrompts.lines("t", "y", "y")));
        } finally {
            Thread.interrupted();
            done.countDown();
            holder.join();
        }
        assertEquals(1, exit[0]);
        assertMcpUnchanged(seeded);
        assertTrue(out.contains("Your answers were not saved.\nRun 'isx mcp setup' again."), out);
    }

    @Test
    void endOfInputAtATemplateQuestionKeepsItsApproval() throws Exception {
        var host = new Host();
        host.register();
        var seeded = "templates: [tpl-agent, tpl-agent-java]\n";
        // 't', then Ctrl-D at the first template question (and the script is exhausted for the rest).
        seedMcp(seeded);
        host.setupMcp(ScriptedPrompts.lines("t"), templates());
        assertMcpUnchanged(seeded);
    }

    @Test
    void turningItOffOnlyShowsHow() throws Exception {
        var host = new Host();
        host.register();
        var seeded = "templates: [tpl-agent]\n";
        seedMcp(seeded);
        run(host, ScriptedPrompts.lines("n"));
        assertMcpUnchanged(seeded);
    }

    @Test
    void registeredWithNothingApprovedStillAsksAboutEachTemplate() throws Exception {
        var host = new Host();
        host.register();
        // Enabled is the default: Enter keeps it; then tpl-agent yes, tpl-agent-java no.
        run(host, ScriptedPrompts.lines("", "y", "n"));
        assertEquals(List.of(), host.registrations);
        assertEquals(List.of("tpl-agent"), approved());
    }

    @Test
    void aReRunKeepsAnExistingSetupWithOneEnter() throws Exception {
        // #1292: re-running init for something else must not walk through every template again.
        var host = new Host();
        host.register();
        var seeded = "templates: [tpl-agent]\n";
        seedMcp(seeded);
        var out = reported(() -> run(host, ScriptedPrompts.lines("")));
        assertMcpUnchanged(seeded);
        assertTrue(out.contains("Not approved:\ntpl-agent-java."), "a template not yet approved is named: " + out);

        // 'isx init </dev/null': the one question reads end of input, which keeps it too.
        host.setupMcp(ScriptedPrompts.lines(), templates());
        assertMcpUnchanged(seeded);
        assertEquals(List.of(), host.registrations);
    }

    /** Delegate policies removed in #1857 load, are named, and are gone once approvals are saved. */
    @Test
    void retiredDelegatePoliciesAreNamedAndDroppedOnSave() throws Exception {
        var host = new Host();
        host.register();
        var seeded = "templates: [tpl-agent]\ndelegate-max-turns: 40\ndelegate-permission-mode: plan\n";
        seedMcp(seeded);
        var out = reported(() -> run(host, ScriptedPrompts.lines("")));
        assertMcpUnchanged(seeded);
        assertTrue(out.contains("delegate-max-turns, delegate-permission-mode, which no longer have any effect"), out);

        run(host, ScriptedPrompts.lines("t", "y", "y"));
        assertEquals(List.of("tpl-agent", "tpl-agent-java"), approved());
        assertFalse(Files.readString(McpConfig.file()).contains("delegate"), Files.readString(McpConfig.file()));
    }

    @Test
    void anUnknownChoiceAsksAgain() throws Exception {
        var host = new Host();
        host.register();
        seedMcp("templates: [tpl-agent]\n");
        run(host, ScriptedPrompts.lines("y", "t", "n", "y"));
        assertEquals(List.of("tpl-agent-java"), approved());
    }

    @Test
    void halfASetupStillGetsTheWholeStep() throws Exception {
        // Templates approved by hand but never registered: there is something to finish.
        var host = new Host();
        seedMcp("templates: [tpl-agent]\n");
        run(host, ScriptedPrompts.lines("", "", "y"));
        assertEquals(List.of("/home/u/.local/bin/isx"), host.registrations);
        assertEquals(List.of("tpl-agent", "tpl-agent-java"), approved());
    }

    @Test
    void aFailedRegistrationStillLetsTemplatesBeApproved() throws Exception {
        var host = new Host();
        host.registrationWorks = false;
        run(host, ScriptedPrompts.lines("y", "y", "n"));
        assertEquals(List.of("tpl-agent"), approved());
    }

    @Test
    void withNoTemplateInstallingClaudeThereIsNothingToApprove() throws Exception {
        var host = new Host();
        var prompts = ScriptedPrompts.lines("y");
        host.setupMcp(prompts, defs("name: tpl-minimal\n", "name: tpl-dev\nparent: tpl-minimal\n"));
        prompts.assertFullyConsumed();
        assertEquals(1, host.registrations.size());
        assertNothingSavedAnywhere();
    }

    @Test
    void codexOnlyAndInheritedCodexTemplatesCanBeApproved() throws Exception {
        var host = new Host();
        var prompts = ScriptedPrompts.lines("y", "y", "y");
        host.setupMcp(prompts, defs("name: tpl-minimal\n",
                "name: tpl-codex\nparent: tpl-minimal\ntools: [codex]\n",
                "name: tpl-codex-java\nparent: tpl-codex\ntools: [maven-3]\n"));
        prompts.assertFullyConsumed();
        assertEquals(List.of("tpl-codex", "tpl-codex-java"), approved());
    }

    @Test
    void piOnlyTemplatesCanBeApproved() throws Exception {
        var host = new Host();
        var prompts = ScriptedPrompts.lines("y", "y");
        host.setupMcp(prompts, defs("name: tpl-minimal\n", "name: tpl-isx-pi\nparent: tpl-minimal\ntools: [pi]\n"));
        prompts.assertFullyConsumed();
        assertEquals(List.of("tpl-isx-pi"), approved());
    }

    /**
     * Every coding agent's template is offered, not only those delegate runs (#2178): an agent on
     * the host creates instances from a Gemini CLI, Bob Shell or Copilot CLI template and runs
     * commands in them, and the question says delegate does not run their agent.
     */
    @Test
    void everyCodingAgentsTemplateCanBeApprovedAndTheOnesDelegateCannotRunSaySo() throws Exception {
        var host = new Host();
        var prompts = ScriptedPrompts.lines("y", "y", "y", "y");
        var asked = reported(() -> host.setupMcp(prompts, defs("name: tpl-minimal\n",
                "name: tpl-bob\nparent: tpl-minimal\ntools: [bob]\n",
                "name: tpl-copilot\nparent: tpl-minimal\ntools: [copilot]\n",
                "name: tpl-gemini\nparent: tpl-minimal\ntools: [gemini-cli]\n")));
        prompts.assertFullyConsumed();
        assertEquals(List.of("tpl-bob", "tpl-copilot", "tpl-gemini"), approved());
        for (var t : List.of("tpl-bob", "tpl-copilot", "tpl-gemini")) {
            // Said before the question, which stays within the frame
            var said = String.join(" ", prompts.conversation());
            assertTrue(said.contains(t + " does not install an agent that delegate runs"), said + "\n" + asked);
        }
    }

    @Test
    void approvalsGoToAnOwnerOnlyMcpYamlAndNeverToConfigYaml() throws Exception {
        var seeded = "github:\n  token: ghp_x\n";
        seed(seeded);
        run(new Host(), ScriptedPrompts.lines("y", "y", "n"));
        assertEquals(List.of("tpl-agent"), approved());
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(McpConfig.file())));
        assertUnchanged(seeded);
    }

    /**
     * #1331: with only the old section, nothing is asked or saved, since saving approvals alone
     * would put the defaults in place of the section's limits; once mcp.yaml exists the section
     * is only named, never read.
     */
    @Test
    void aLegacySectionInConfigYamlIsNotReadButNamed() throws Exception {
        var seeded = "mcp:\n  templates: [tpl-agent]\n  max-instances: 2\n";
        seed(seeded);
        var host = new Host();
        host.register();
        var out = reported(() -> run(host, ScriptedPrompts.lines()));
        assertTrue(out.contains("mcp.yaml does not exist, and the mcp: section of config.yaml"), out);
        assertFalse(Files.exists(McpConfig.file()));
        assertUnchanged(seeded);

        seedMcp("templates: [tpl-agent-java]\n");
        // Already set up: Enter keeps it.
        out = reported(() -> run(host, ScriptedPrompts.lines("")));
        assertTrue(out.contains("The mcp: section of config.yaml is no longer read; move its contents to"), out);
        assertTrue(out.contains("Approved templates:\ntpl-agent-java."), out);
        assertUnchanged(seeded);
    }

    @Test
    void anInvalidMcpYamlIsReportedAndLeftAlone() throws Exception {
        var seeded = "templates: [tpl-agent\n";
        seedMcp(seeded);
        var host = new Host();
        var out = reported(() -> run(host, ScriptedPrompts.lines()));
        assertTrue(out.contains("mcp.yaml"), out);
        assertTrue(out.contains("Fix it, then run 'isx mcp setup'."), out);
        assertMcpUnchanged(seeded);
        assertEquals(List.of(), host.registrations);
    }

    /** #2077: 'isx mcp setup' asks what init's step asks and writes the same mcp.yaml. */
    @Test
    void theStepAloneAsksWhatInitAsksAndWritesTheSameFile() throws Exception {
        var host = new Host();
        var prompts = ScriptedPrompts.lines("y", "n", "y");
        var exit = new int[1];
        var recorded = RecordingOutput.during(() -> exit[0] = host.setupMcpAlone(prompts, () -> {
            try {
                return templates();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }));
        prompts.assertFullyConsumed();
        assertEquals(0, exit[0]);
        assertEquals(List.of("Let agents on " + dev.incusspawn.Platform.thisComputer() + " use isx over MCP? (y/N): ",
                "tpl-agent (not built yet: isx build tpl-agent)? (y/N): ",
                "tpl-agent-java (not built yet: isx build tpl-agent-java)? (y/N): "),
                prompts.questions().stream().map(BuildOutput::stripAnsi).toList());
        assertTrue(recorded.lines().stream().anyMatch(l -> l.contains("Agent Access over MCP") && l.contains("[1/1]")),
                () -> String.join("\n", recorded.lines()));
        assertEquals(List.of("/home/u/.local/bin/isx"), host.registrations);
        assertEquals(List.of("tpl-agent-java"), approved());
        // This home was never initialized, so the server just registered would refuse: say so.
        assertEquals(List.of("isx mcp serves agents once 'isx init' has run."),
                recorded.events(RecordingOutput.Kind.NOTE).stream().map(RecordingOutput.Event::msg).toList());
    }

    /** #2077: without a terminal it changes nothing, loads no definition, and says a person must run it. */
    @Test
    void theStepAloneRefusesWithoutATerminal() throws Exception {
        var seeded = "templates: [tpl-agent]\n";
        seedMcp(seeded);
        var host = new Host();
        var exit = new int[1];
        var recorded = RecordingOutput.during(() -> exit[0] = host.setupMcpAlone(null, () -> {
            throw new AssertionError("no definition is loaded for a refusal");
        }));
        assertEquals(1, exit[0]);
        var errors = recorded.events(RecordingOutput.Kind.ERROR).stream().map(RecordingOutput.Event::msg).toList();
        assertEquals(1, errors.size(), errors::toString);
        assertTrue(errors.getFirst().contains("needs a person at a terminal"), errors::toString);
        assertMcpUnchanged(seeded);
        assertNothingSaved();
        assertEquals(List.of(), host.registrations);
    }
}
