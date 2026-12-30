package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.tool.VscodeProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(IsolatedHome.class)
class SetupCommandTest {
    @Test
    void windowsProfilePathExcludesStartupWarnings() throws Exception {
        var path = SetupCommand.output(java.time.Duration.ofSeconds(5), "sh", "-c",
                "echo 'startup warning' >&2; echo 'C:/Users/Test User/AppData/Local'");
        assertEquals("C:/Users/Test User/AppData/Local", path);
    }

    @Test
    void choiceSurvivesEofAndCanBeChanged() throws Exception {
        SetupCommand.configure(ScriptedPrompts.lines(""), "");
        var directory = VscodeProfile.localDirectory().toString();
        assertFalse(Path.of(directory).startsWith(Environment.configDir()));
        assertEquals(directory, VscodeProfile.selection().orElseThrow());
        SetupCommand.configure(ScriptedPrompts.lines(), "");
        assertEquals(directory, VscodeProfile.selection().orElseThrow());
        var prompts = ScriptedPrompts.lines("2");
        SetupCommand.configure(prompts, "Fedora");
        assertEquals("", VscodeProfile.selection().orElseThrow());
        assertTrue(prompts.conversation().stream().anyMatch(line -> line.contains("Windows SSH")));
    }
}
