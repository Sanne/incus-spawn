package dev.incusspawn.tui;

import dev.incusspawn.Environment;
import dev.incusspawn.command.IsolatedHome;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.tool.ActionContext;
import dev.incusspawn.tool.ActionResult;
import dev.incusspawn.tool.ToolAction;
import dev.incusspawn.tool.ToolDef;
import dev.incusspawn.tool.VscodeProfile;
import dev.incusspawn.tool.YamlToolAction;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.file.Files;
import java.util.List;
import java.util.ArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The F9 actions dialog on its own: its selection keys, the keys it hands back, and how it looks. */
@ExtendWith(IsolatedHome.class)
class ActionsMenuTest {

    private static final TuiTheme THEME = TuiTheme.dark();
    private static final ToolAction OPEN = action("vscode", "Open in VS Code");
    private static final ToolAction COPY = action("ssh", "Copy SSH command");

    private static ToolAction action(String tool, String label) {
        return new ToolAction() {
            @Override public String toolName() { return tool; }
            @Override public String label() { return label; }
            @Override public ActionResult execute(ActionContext context) {
                throw new AssertionError("the menu never runs an action itself");
            }
        };
    }

    private static ActionsMenu menu() {
        var menu = new ActionsMenu(new ModalRenderer(THEME), THEME);
        menu.open(List.of(OPEN, COPY), new ActionContext("dev-1", MachineType.CONTAINER), ActionsMenu.allowSystemVscode("Fedora"));
        return menu;
    }

    @Test
    void terminalLinkOnlyOpensAnSshFolderInTheUsualProfile() throws Exception {
        var entry = new ToolDef.ActionEntry();
        entry.setType("url");
        entry.setUrl("vscode://vscode-remote/ssh-remote+${name}/home");
        var action = new YamlToolAction("vscode-remote", entry);
        assertNull(menu().hyperlink(action), "a first-use link would skip the WSL question");
        Files.createDirectories(Environment.configDir());
        VscodeProfile.select("/dedicated");
        assertNull(menu().hyperlink(action));
        VscodeProfile.select("");
        assertEquals("vscode://vscode-remote/ssh-remote+dev-1/home", menu().hyperlink(action));
    }

    @Test
    void firstWslLaunchReturnsTheTerminalForItsQuestionAndLaterLaunchesStayInTheTui() throws Exception {
        var entry = new ToolDef.ActionEntry();
        entry.setType("url");
        entry.setUrl("vscode://vscode-remote/ssh-remote+${name}/home");
        entry.setLabel("Open in VS Code");
        var ran = new AtomicBoolean();
        var action = new YamlToolAction("vscode-remote", entry) {
            @Override public ActionResult executeWithoutPrompting(ActionContext context) {
                ran.set(true);
                return ActionResult.ok("Opened");
            }
        };
        var first = new Tui();
        var reads = new ArrayList<Runnable>();
        first.dialogReader = reads::add;
        var quit = new AtomicBoolean();
        var context = new ActionContext("dev", MachineType.CONTAINER);
        first.runAction(action, context, "Fedora", () -> quit.set(true));
        assertEquals(Tui.PendingAction.NONE, first.pendingAction(), "the key only queued the read");
        reads.getFirst().run();
        first.runUiTasks();
        assertEquals(Tui.PendingAction.EXECUTE_ACTION, first.pendingAction());
        assertTrue(quit.get());
        assertFalse(ran.get(), "the action waits until the TUI releases the terminal");

        Files.createDirectories(Environment.configDir());
        VscodeProfile.select("");
        var again = new Tui();
        again.dialogReader = Runnable::run;
        again.runAction(action, context, "Fedora", () -> fail("already configured"));
        assertEquals(Tui.PendingAction.NONE, again.pendingAction());
        assertTrue(ran.get());
    }

    @Test
    void enterHandsBackTheSelectedActionAndItsContext() {
        var menu = menu();
        assertSame(OPEN, menu.selectedAction());
        assertEquals(ActionsMenu.Outcome.HANDLED, menu.handleKey(KeyEvent.ofKey(KeyCode.DOWN)));
        assertEquals(ActionsMenu.Outcome.HANDLED, menu.handleKey(KeyEvent.ofKey(KeyCode.DOWN)), "it stops at the last");
        assertEquals(ActionsMenu.Outcome.RUN, menu.handleKey(KeyEvent.ofKey(KeyCode.ENTER)));
        assertSame(COPY, menu.selectedAction());
        assertEquals("dev-1", menu.context().instanceName());
        menu.handleKey(KeyEvent.ofChar('g'));
        assertSame(OPEN, menu.selectedAction());
    }

    @Test
    void escapeAndF9CloseAndOtherKeysAreNotItsOwn() {
        var menu = menu();
        assertEquals(ActionsMenu.Outcome.CLOSE, menu.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE)));
        assertEquals(ActionsMenu.Outcome.CLOSE, menu.handleKey(KeyEvent.ofKey(KeyCode.F9)));
        assertEquals(ActionsMenu.Outcome.UNHANDLED, menu.handleKey(KeyEvent.ofChar('x')));
    }

    @Test
    void rendersTwoActionsWithTheSecondSelected() {
        var menu = menu();
        menu.handleKey(KeyEvent.ofKey(KeyCode.DOWN));
        TuiSnapshot.assertMatches("actions-menu-80x24", TuiSnapshot.render(80, 24, f -> menu.render(f, f.area())));
    }
}
