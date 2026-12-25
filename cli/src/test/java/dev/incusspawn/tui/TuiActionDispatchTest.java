package dev.incusspawn.tui;

import dev.incusspawn.incus.MachineType;
import dev.incusspawn.tool.ActionContext;
import dev.incusspawn.tool.ActionResult;
import dev.incusspawn.tool.ToolAction;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Eventually;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.Subprocess;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.util.UiThread;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/** The F9 actions menu runs url actions while the TUI still owns the terminal (#982). */
class TuiActionDispatchTest {

    private static final ActionContext CONTEXT = new ActionContext("dev", MachineType.CONTAINER);

    @Test
    void urlActionRunsWithoutPromptingAndReportsInTheStatusLine() {
        var list = new Tui();
        list.dialogReader = Runnable::run;
        var action = new ToolAction() {
            @Override public String toolName() { return "vscode-remote"; }
            @Override public String label() { return "Open in VS Code"; }
            @Override public Optional<String> type() { return Optional.of("url"); }
            @Override public ActionResult execute(ActionContext context) {
                throw new AssertionError("the TUI must not run an action that may read the terminal");
            }
            @Override public ActionResult executeWithoutPrompting(ActionContext context) {
                return ActionResult.error("install ms-vscode-remote.remote-ssh, then retry");
            }
        };

        assertFalse(list.dispatchAction(action, CONTEXT), "a url action does not leave the TUI");
        assertEquals("install ms-vscode-remote.remote-ssh, then retry", list.statusMessage);
    }

    @Test
    void urlActionRunsOffTheUiThreadSoSubprocessDoesNotBlockOrTripUiThreadCheck() {
        var list = new Tui();
        var reads = new ArrayList<Runnable>();
        list.dialogReader = reads::add;
        var ran = new AtomicBoolean();
        var action = new ToolAction() {
            @Override public String toolName() { return "vscode-remote"; }
            @Override public String label() { return "Open in VS Code"; }
            @Override public Optional<String> type() { return Optional.of("url"); }
            @Override public ActionResult execute(ActionContext context) {
                throw new AssertionError("the TUI must not run an action that may read the terminal");
            }
            @Override public ActionResult executeWithoutPrompting(ActionContext context) {
                ran.set(true);
                Subprocess.probe(List.of("true")).run();
                return ActionResult.copyByHand("vscode://vscode-remote/ssh-remote+dev/home/agentuser");
            }
        };

        assertFalse(UiThread.within(() -> list.dispatchAction(action, CONTEXT)));
        assertFalse(ran.get(), "the action must not run synchronously on the UI thread");
        assertEquals(1, reads.size());

        // Running the queued work off the UI thread executes the subprocess and posts the status back.
        UiThread.within(() -> {
            reads.getFirst().run();
            return null;
        });
        assertTrue(ran.get());
        assertEquals("Running 'Open in VS Code' on dev", list.statusMessage, "status updates land on the UI thread via runUiTasks");

        assertTrue(list.runUiTasks());
        assertEquals("vscode://vscode-remote/ssh-remote+dev/home/agentuser", list.statusMessage);
        assertEquals("vscode://vscode-remote/ssh-remote+dev/home/agentuser", list.statusToCopy);
    }

    @Test
    void urlActionCompletesOnDefaultVirtualThreadAndWakesTheUi() throws Exception {
        var list = new Tui();
        var action = new ToolAction() {
            @Override public String toolName() { return "vscode-remote"; }
            @Override public String label() { return "Open in VS Code"; }
            @Override public Optional<String> type() { return Optional.of("url"); }
            @Override public ActionResult execute(ActionContext context) {
                throw new AssertionError("the TUI must not run an action that may read the terminal");
            }
            @Override public ActionResult executeWithoutPrompting(ActionContext context) {
                Subprocess.probe(List.of("true")).run();
                return ActionResult.ok("Opened in VS Code");
            }
        };

        assertFalse(UiThread.within(() -> list.dispatchAction(action, CONTEXT)));
        Eventually.await("url action status message", Duration.ofSeconds(5), () -> {
            list.runUiTasks();
            return "Opened in VS Code".equals(list.statusMessage);
        });
        assertNull(list.statusToCopy);
    }

    /** A url action on the VS Code label that answers what {@code run} does. */
    private static ToolAction urlAction(java.util.function.Supplier<ActionResult> run) {
        return new ToolAction() {
            @Override public String toolName() { return "vscode-remote"; }
            @Override public String label() { return "Open in VS Code"; }
            @Override public Optional<String> type() { return Optional.of("url"); }
            @Override public ActionResult execute(ActionContext context) {
                throw new AssertionError("the TUI must not run an action that may read the terminal");
            }
            @Override public ActionResult executeWithoutPrompting(ActionContext context) { return run.get(); }
        };
    }

    /** A TUI whose user presses the key for {@code action} and quits at once. */
    private static Tui quittingRightAfter(ToolAction action) {
        return new Tui() {
            @Override void runTuiLoopUntilQuit() { dispatchAction(action, CONTEXT); }
        };
    }

    @Test
    void quittingWaitsForARunningActionAndSaysWhyItFailed() {
        var quit = new CountDownLatch(1);
        var tui = quittingRightAfter(urlAction(() -> {
            // Goes on only once the TUI has quit and waits for it
            try {
                assertTrue(quit.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            return ActionResult.error("the folder did not open");
        }));
        var errors = new ArrayList<String>();
        var terminal = new Output() {
            @Override public void warn(TerminalText msg, TerminalText... details) { errors.add("warning: " + msg.text()); }
            @Override public void error(TerminalText msg) { errors.add(msg.text()); }
            @Override public void stepStart(TerminalText msg) { quit.countDown(); }
        };
        try (var ignored = BuildOutput.bind(terminal)) {
            tui.runTuiLoop();
        }
        assertEquals(List.of("the folder did not open"), errors);
    }

    /** A TUI in a session, whose actions run when {@code reads} is told to. */
    private static Tui inSession(List<Runnable> reads) {
        var tui = new Tui();
        tui.templateEntries = List.of();
        tui.dialogReader = reads::add;
        tui.enterSession(null);
        return tui;
    }

    @Test
    void aLateResultWaitsBehindAHeldLine() {
        var reads = new ArrayList<Runnable>();
        var tui = inSession(reads);
        tui.dispatchAction(urlAction(() -> ActionResult.copyByHand("copy me")), CONTEXT);
        tui.statusMessage = "Not stopped, 1 no longer running or gone: dev";
        tui.holdingStatus = true;

        reads.getFirst().run();
        tui.runUiTasks();
        assertEquals("Not stopped, 1 no longer running or gone: dev", tui.statusMessage);

        tui.releaseHeldStatus();
        assertEquals("copy me", tui.statusMessage);
        assertEquals("copy me", tui.statusToCopy);
    }

    @Test
    void aLateFailureKeepsALaterSessionsMessageAndGoesToTheWarnings() {
        var reads = new ArrayList<Runnable>();
        var tui = inSession(reads);
        tui.dispatchAction(urlAction(() -> ActionResult.error("the folder did not open")), CONTEXT);
        tui.statusMessage = "Failed to build tpl-dev";
        tui.enterSession(null);

        reads.getFirst().run();
        tui.runUiTasks();
        assertEquals("Failed to build tpl-dev", tui.statusMessage);
        assertEquals(List.of("the folder did not open"), tui.warningMessages());
    }

    @Test
    void lateTextToCopyWaitsBehindALaterSessionsMessageUnredacted() {
        var reads = new ArrayList<Runnable>();
        var tui = inSession(reads);
        tui.dispatchAction(urlAction(() -> ActionResult.copyByHand("copy me")), CONTEXT);
        tui.statusMessage = "Created branch dev";
        tui.enterSession(null);

        reads.getFirst().run();
        tui.runUiTasks();
        assertEquals("Created branch dev", tui.statusMessage);
        assertEquals(List.of(), tui.warningMessages(), "the warning log would redact it");

        tui.releaseHeldStatus();
        assertEquals("copy me", tui.statusMessage);
        assertEquals("copy me", tui.statusToCopy);
    }

    @Test
    void aLateResultIsShownInALaterSessionWhoseLineIsFree() {
        var reads = new ArrayList<Runnable>();
        var tui = inSession(reads);
        tui.dispatchAction(urlAction(() -> ActionResult.error("the folder did not open")), CONTEXT);
        tui.enterSession(null);

        reads.getFirst().run();
        tui.runUiTasks();
        assertEquals("the folder did not open", tui.statusMessage);
    }

    @Test
    void aRunningActionIsNamedAndDoesNotStartTwice() {
        var reads = new ArrayList<Runnable>();
        var tui = inSession(reads);
        var action = urlAction(() -> ActionResult.ok("Opened"));
        tui.dispatchAction(action, CONTEXT);
        assertEquals("Running 'Open in VS Code' on " + CONTEXT.instanceName(), tui.statusMessage);

        tui.dispatchAction(action, CONTEXT);
        assertEquals("Still running 'Open in VS Code' on " + CONTEXT.instanceName(), tui.statusMessage);
        assertEquals(1, reads.size());

        reads.getFirst().run();
        tui.runUiTasks();
        assertEquals("Opened", tui.statusMessage);
        tui.dispatchAction(action, CONTEXT);
        assertEquals(2, reads.size(), "once it ended, the key starts it again");
    }
}
