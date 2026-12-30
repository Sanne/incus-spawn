package dev.incusspawn.tool;

import dev.incusspawn.command.IsolatedHome;
import dev.incusspawn.command.Prompts;
import dev.incusspawn.command.RunCommand;
import dev.incusspawn.incus.MachineType;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.Optional;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.*;

@ExtendWith(IsolatedHome.class)
class VscodeFirstUseTest {
    private final ActionContext context = new ActionContext("guest", MachineType.CONTAINER);

    private static class Editor extends YamlToolAction {
        String distro = "Fedora";
        String opened;

        Editor() {
            super("vscode-remote", entry());
        }

        static ToolDef.ActionEntry entry() {
            var entry = new ToolDef.ActionEntry();
            entry.setType("url");
            entry.setUrl("vscode://vscode-remote/ssh-remote+guest/home");
            return entry;
        }

        @Override String wslDistribution() { return distro; }

        @Override ActionResult openUrl(String url, String directory, String distribution, UnaryOperator<String> ask) {
            opened = directory;
            return ActionResult.ok("Opened " + url);
        }
    }

    private static Prompts answering(String answer) {
        return new Prompts() {
            public String readLine() { return answer; }
            public char[] readPassword() { throw new AssertionError(); }
        };
    }

    @Test
    void firstLaunchSavesTheUsualProfileAndLaterLaunchesNeedNoTerminal() throws Exception {
        var editor = new Editor();
        assertTrue(RunCommand.executeAction(editor, context, answering("2")).success());
        assertEquals("", editor.opened);
        assertEquals(Optional.of(""), VscodeProfile.selection());
        editor.opened = null;
        assertTrue(editor.executeWithoutPrompting(context).success());
        assertEquals("", editor.opened);
    }

    @Test
    void absentTerminalAndEofBothLeaveFirstUsePending() throws Exception {
        var editor = new Editor();
        assertTrue(editor.executeWithoutPrompting(context).message().contains("isx setup"));
        assertTrue(RunCommand.executeAction(editor, context, null).message().contains("isx setup"));
        assertFalse(RunCommand.executeAction(editor, context, answering(null)).success());
        assertTrue(VscodeProfile.selection().isEmpty());
        assertNull(editor.opened);
    }

    @Test
    void copiedSelectionIsReplacedBeforeTheInstanceOpens() throws Exception {
        var editor = new Editor();
        java.nio.file.Files.createDirectories(dev.incusspawn.Environment.configDir());
        VscodeProfile.select("C:\\CopiedProfile");
        assertTrue(editor.executeWithoutPrompting(context).message().contains("isx setup"));
        assertNull(editor.opened);
        assertTrue(RunCommand.executeAction(editor, context, answering("2")).success());
        assertEquals("", editor.opened);
        assertEquals(Optional.of(""), VscodeProfile.selection());
    }

    @Test
    void outsideWslTheUsualProfileOpensWithoutSavingAChoice() throws Exception {
        var editor = new Editor();
        editor.distro = "";
        assertTrue(RunCommand.executeAction(editor, context, answering(null)).success());
        assertEquals("", editor.opened);
        assertTrue(VscodeProfile.selection().isEmpty());
    }
}
