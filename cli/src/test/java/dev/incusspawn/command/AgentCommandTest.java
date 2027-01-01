package dev.incusspawn.command;

import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** {@code isx agent}: the preferred agent, shown and set (#2409). */
@ExtendWith(IsolatedHome.class)
class AgentCommandTest {

    private static final java.util.regex.Pattern VERSION = java.util.regex.Pattern.compile("\\d+\\.\\d+");

    private static int run(String agent) {
        var command = new AgentCommand();
        command.agent = agent;
        int[] code = new int[1];
        RecordingOutput.during(() -> code[0] = command.run(ToolDefLoader.CDI_TOOLS, List::of));
        return code[0];
    }

    @Test
    void itIsSetAndUnset() {
        assertNull(SpawnConfig.load().getPreferredAgent());
        assertEquals(0, run("codex"));
        assertEquals("codex", SpawnConfig.load().getPreferredAgent());
        assertEquals(0, run("none"));
        assertNull(SpawnConfig.load().getPreferredAgent());
    }

    @Test
    void anAgentIsxDoesNotSupportIsRefused() {
        assertEquals(1, run("maven-3"));
        assertNull(SpawnConfig.load().getPreferredAgent());
    }

    @Test
    void aConfigThatCannotBeReadIsNotWrittenOver() throws Exception {
        var file = SpawnConfig.file();
        java.nio.file.Files.createDirectories(file.getParent());
        var broken = "claude: [unclosed\n";
        java.nio.file.Files.writeString(file, broken);
        assertThrows(IllegalStateException.class, () -> new AgentCommand() {{ agent = "codex"; }}.run(ToolDefLoader.CDI_TOOLS, List::of));
        assertEquals(broken, java.nio.file.Files.readString(file));
    }

    @Test
    void anAgentsTitleCarriesNoVersion() {
        for (var agent : AgentCommand.agents(ToolDefLoader.CDI_TOOLS)) {
            assertFalse(VERSION.matcher(ExampleTemplate.title(agent)).find(), agent.name() + ": " + ExampleTemplate.title(agent));
        }
    }

    @Test
    void theListSaysWhatIsPreferredAndWhatTheHostHas() {
        var found = new HostAgentProbe.HostAgent("claude", true, HostAgentProbe.Kind.SUBSCRIPTION, null, null, null, null, "~/.claude.json");
        var claude = AgentCommand.agents(ToolDefLoader.CDI_TOOLS).stream().filter(a -> a.name().equals("claude")).findFirst().orElseThrow();
        var records = AgentCommand.SCHEMA.select(OutputFormat.JSON, null)
                .records(List.of(new AgentCommand.Row(claude, "claude", List.of(found))));
        assertEquals("{agent=claude, title=Claude Code, preferred=true, on_host=signed in with a subscription (~/.claude.json)}",
                records.getFirst().toString(), "the fields scripts read, in order");
    }

    @Test
    void theHostIsReadOnlyForAListThatShowsIt() {
        var command = new AgentCommand();
        command.fields = "agent,title";
        command.format = "plain";
        var output = RecordingOutput.during(() -> command.run(ToolDefLoader.CDI_TOOLS, () -> fail("no field shows the host")));
        assertTrue(output.resultLines().contains("claude\tClaude Code"), output.resultLines().toString());
    }

    @Test
    void aWarningPutsNothingOnStdout() throws Exception {
        IsolatedHome.seed("preferred-agent: nope\n");
        var command = new AgentCommand();
        command.fields = "agent";
        command.format = "plain";
        var run = StdoutAndStderr.of(() -> command.run(ToolDefLoader.CDI_TOOLS, List::of));
        assertEquals(AgentCommand.agents(ToolDefLoader.CDI_TOOLS).stream().map(a -> a.name()).toList(), run.stdout().lines().toList());
        assertTrue(run.stderr().contains("'nope'") && run.stderr().contains("isx agent none"), run.stderr());
    }

    @Test
    void fieldsAreForTheList() {
        var command = new AgentCommand();
        command.agent = "claude";
        command.fields = "agent";
        assertThrows(IllegalArgumentException.class, () -> command.run(ToolDefLoader.CDI_TOOLS, List::of));
        assertNull(SpawnConfig.load().getPreferredAgent());
    }
}
