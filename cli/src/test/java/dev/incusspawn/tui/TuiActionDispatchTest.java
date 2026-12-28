package dev.incusspawn.tui;

import dev.incusspawn.incus.MachineType;
import dev.incusspawn.tool.ActionContext;
import dev.incusspawn.tool.ActionResult;
import dev.incusspawn.tool.ToolAction;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Eventually;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.RecordingOutput;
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
        assertEquals("install ms-vscode-remote.remote-ssh, then retry", list.statusMessage());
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
        assertEquals("Running 'Open in VS Code' on dev", list.statusMessage(), "status updates land on the UI thread via runUiTasks");

        assertTrue(list.runUiTasks());
        assertEquals("vscode://vscode-remote/ssh-remote+dev/home/agentuser", list.statusMessage());
        assertTrue(list.statusLine.showsTextToCopy());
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
            return "Opened in VS Code".equals(list.statusMessage());
        });
        assertFalse(list.statusLine.showsTextToCopy());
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
        tui.statusLine.hold("Not stopped, 1 no longer running or gone: dev");

        reads.getFirst().run();
        tui.runUiTasks();
        assertEquals("Not stopped, 1 no longer running or gone: dev", tui.statusMessage());

        tui.statusLine.release();
        assertEquals("copy me", tui.statusMessage());
        assertTrue(tui.statusLine.showsTextToCopy());
    }

    @Test
    void aLateFailureKeepsALaterSessionsMessageAndGoesToTheWarnings() {
        var reads = new ArrayList<Runnable>();
        var tui = inSession(reads);
        tui.dispatchAction(urlAction(() -> ActionResult.error("the folder did not open")), CONTEXT);
        tui.statusLine.fail("Failed to build tpl-dev");
        tui.enterSession(null);

        reads.getFirst().run();
        tui.runUiTasks();
        assertEquals("Failed to build tpl-dev", tui.statusMessage());
        assertEquals(List.of("the folder did not open"), tui.warningMessages());
    }

    @Test
    void lateTextToCopyWaitsBehindALaterSessionsMessageUnredacted() {
        var reads = new ArrayList<Runnable>();
        var tui = inSession(reads);
        tui.dispatchAction(urlAction(() -> ActionResult.copyByHand("copy me")), CONTEXT);
        tui.statusLine.hold("Created branch dev");
        tui.enterSession(null);

        reads.getFirst().run();
        tui.runUiTasks();
        assertEquals("Created branch dev", tui.statusMessage());
        assertEquals(List.of(), tui.warningMessages(), "the warning log would redact it");

        tui.statusLine.release();
        assertEquals("copy me", tui.statusMessage());
        assertTrue(tui.statusLine.showsTextToCopy());
    }

    @Test
    void aLateResultIsShownInALaterSessionWhoseLineIsFree() {
        var reads = new ArrayList<Runnable>();
        var tui = inSession(reads);
        tui.dispatchAction(urlAction(() -> ActionResult.error("the folder did not open")), CONTEXT);
        tui.enterSession(null);

        reads.getFirst().run();
        tui.runUiTasks();
        assertEquals("the folder did not open", tui.statusMessage());
    }

    @Test
    void aRunningActionIsNamedAndDoesNotStartTwice() {
        var reads = new ArrayList<Runnable>();
        var tui = inSession(reads);
        var action = urlAction(() -> ActionResult.ok("Opened"));
        tui.dispatchAction(action, CONTEXT);
        assertEquals("Running 'Open in VS Code' on " + CONTEXT.instanceName(), tui.statusMessage());

        tui.dispatchAction(action, CONTEXT);
        assertEquals("Still running 'Open in VS Code' on " + CONTEXT.instanceName(), tui.statusMessage());
        assertEquals(1, reads.size());

        reads.getFirst().run();
        tui.runUiTasks();
        assertEquals("Opened", tui.statusMessage());
        tui.dispatchAction(action, CONTEXT);
        assertEquals(2, reads.size(), "once it ended, the key starts it again");
    }

    /** The action {@code label}, answering {@code result}. */
    private static ToolAction named(String label, ActionResult result) {
        return new ToolAction() {
            @Override public String toolName() { return "tool"; }
            @Override public String label() { return label; }
            @Override public Optional<String> type() { return Optional.of("url"); }
            @Override public ActionResult execute(ActionContext context) { return result; }
            @Override public ActionResult executeWithoutPrompting(ActionContext context) { return result; }
        };
    }

    @Test
    void aLateResultReplacesItsOwnStillRunningLineInALaterSession() {
        var reads = new ArrayList<Runnable>();
        var tui = inSession(reads);
        var action = urlAction(() -> ActionResult.ok("Opened"));
        tui.dispatchAction(action, CONTEXT);
        tui.enterSession(null);
        tui.statusLine.release();
        tui.dispatchAction(action, CONTEXT);
        assertEquals("Still running 'Open in VS Code' on dev", tui.statusMessage());

        reads.getFirst().run();
        tui.runUiTasks();
        assertEquals("Opened", tui.statusMessage());
    }

    @Test
    void textToCopyStaysUntilAKeyWhenAnotherActionEnds() {
        var reads = new ArrayList<Runnable>();
        var tui = inSession(reads);
        tui.dispatchAction(named("Open", ActionResult.copyByHand("second text")), CONTEXT);
        tui.dispatchAction(named("Copy", ActionResult.copyByHand("first text")), CONTEXT);

        reads.get(1).run();
        reads.get(0).run();
        tui.runUiTasks();
        assertEquals("first text", tui.statusMessage());
        assertTrue(tui.statusLine.showsTextToCopy(), "it is still shown unredacted");

        tui.statusLine.release();
        assertEquals("second text", tui.statusMessage());
        assertTrue(tui.statusLine.showsTextToCopy());

        tui.statusLine.release();
        assertNull(tui.statusMessage());
    }

    /** Nothing was pressed since the line was held, so the message answers an earlier key (#3776). */
    @Test
    void anAnswerToAnEarlierKeyWaitsBehindAHeldLine() {
        var tui = inSession(new ArrayList<>());
        tui.statusLine.hold("Not stopped, 1 no longer running or gone: dev");
        tui.statusLine.answer(Tui.busy("alpha"));
        assertEquals("Not stopped, 1 no longer running or gone: dev", tui.statusMessage());
        tui.statusLine.release();
        assertEquals(Tui.busy("alpha"), tui.statusMessage());
    }

    @Test
    void aFailureBehindAHeldLineIsNotReplacedByALaterResult() {
        var reads = new ArrayList<Runnable>();
        var tui = inSession(reads);
        tui.dispatchAction(named("A", ActionResult.error("A failed")), CONTEXT);
        tui.dispatchAction(named("B", ActionResult.ok("B opened")), CONTEXT);
        tui.statusLine.hold("Not stopped, 1 no longer running or gone: dev");

        reads.forEach(Runnable::run);
        tui.runUiTasks();
        assertEquals("Not stopped, 1 no longer running or gone: dev", tui.statusMessage());
        tui.statusLine.release();
        assertEquals("A failed", tui.statusMessage());
        tui.statusLine.release();
        assertEquals("B opened", tui.statusMessage());
    }

    @Test
    void aFailureOnTheLineIsNotReplacedByAnotherActionsResult() {
        var reads = new ArrayList<Runnable>();
        var tui = inSession(reads);
        tui.dispatchAction(named("A", ActionResult.error("A failed")), CONTEXT);
        tui.dispatchAction(named("B", ActionResult.ok("B opened")), CONTEXT);

        reads.forEach(Runnable::run);
        tui.runUiTasks();
        assertEquals("A failed", tui.statusMessage());
        tui.statusLine.release();
        assertEquals("B opened", tui.statusMessage());
    }

    @Test
    void aFailureOrTextToCopyThatAnotherMessageReplacedShowsAfterTheNextKey() {
        for (var result : List.of(ActionResult.error("A failed"), ActionResult.copyByHand("copy me"))) {
            var tui = inSession(new ArrayList<>());
            tui.dialogReader = Runnable::run;
            tui.statusLine.hold("Not stopped, 1 no longer running or gone: dev");
            tui.dispatchAction(named("A", result), CONTEXT);

            // The key that brings it up sets a message of its own
            tui.statusLine.release();
            tui.statusLine.answer("Cleared 1 mark");

            tui.statusLine.release();
            assertEquals(result.message(), tui.statusMessage());
            assertEquals(result.toCopy(), tui.statusLine.showsTextToCopy());
            tui.statusLine.release();
            assertNull(tui.statusMessage());
        }
    }

    @Test
    void waitingFailuresAreNotUsedUpByKeysTypedInTheSearch() {
        var tui = inSession(new ArrayList<>());
        tui.dialogReader = Runnable::run;
        tui.entries = List.of();
        tui.publishRows();
        tui.handleEvent(dev.tamboui.tui.event.KeyEvent.ofChar('/'), null);
        tui.dispatchAction(named("A", ActionResult.error("A failed")), CONTEXT);
        tui.dispatchAction(named("B", ActionResult.error("B failed")), CONTEXT);

        tui.handleEvent(dev.tamboui.tui.event.KeyEvent.ofChar('d'), null);
        tui.handleEvent(dev.tamboui.tui.event.KeyEvent.ofChar('e'), null);
        assertEquals("A failed", tui.statusMessage());
        tui.statusLine.release();
        assertEquals("B failed", tui.statusMessage());
    }

    @Test
    void quittingPrintsTheTextToCopyThatStillWaitedForAKey() {
        var tui = new Tui() {
            @Override void runTuiLoopUntilQuit() {
                dialogReader = Runnable::run;
                statusLine.hold("Not stopped, 1 no longer running or gone: dev");
                dispatchAction(named("Copy", ActionResult.copyByHand("copy me")), CONTEXT);
            }
        };
        var out = new RecordingOutput();
        try (var ignored = BuildOutput.bind(out)) {
            tui.runTuiLoop();
        }
        assertTrue(out.events().toString().contains("copy me"), () -> out.events().toString());
    }

    @Test
    void aWaitingMessageIsNotDeletedByALaterFailure() {
        var reads = new ArrayList<Runnable>();
        var tui = inSession(reads);
        tui.dispatchAction(named("A", ActionResult.error("A failed")), CONTEXT);
        tui.dispatchAction(named("B", ActionResult.ok("B opened")), CONTEXT);
        tui.dispatchAction(named("C", ActionResult.error("C failed")), CONTEXT);

        reads.forEach(Runnable::run);
        tui.runUiTasks();
        assertEquals("A failed", tui.statusMessage());
        tui.statusLine.release();
        assertEquals("B opened", tui.statusMessage());
        tui.statusLine.release();
        assertEquals("C failed", tui.statusMessage());
    }

    @Test
    void aBackgroundFailureThatStillWaitedIsPrintedOnQuit() {
        var tui = new Tui() {
            @Override void runTuiLoopUntilQuit() {
                dialogReader = Runnable::run;
                dispatchAction(named("A", ActionResult.error("A failed")), CONTEXT);
                setFailureMessage("Failed: stop of alpha");
                setStatusMessage("Stopped beta");
            }
        };
        var out = new RecordingOutput();
        try (var ignored = BuildOutput.bind(out)) {
            tui.runTuiLoop();
        }
        assertTrue(out.events().toString().contains("Failed: stop of alpha"), () -> out.events().toString());
    }

    @Test
    void aFailurePostedJustBeforeQuittingIsPrintedThoughTheLineWasFree() {
        var tui = new Tui() {
            @Override void runTuiLoopUntilQuit() {
                setFailureMessage("Failed: stop of alpha");
            }
        };
        var out = new RecordingOutput();
        try (var ignored = BuildOutput.bind(out)) {
            tui.runTuiLoop();
        }
        assertTrue(out.events().toString().contains("Failed: stop of alpha"), () -> out.events().toString());
    }

    @Test
    void aResultReplacesItsStillRunningLineWhileOtherMessagesWait() {
        var reads = new ArrayList<Runnable>();
        var tui = inSession(reads);
        var action = named("B", ActionResult.ok("B opened"));
        tui.dispatchAction(action, CONTEXT);
        tui.dispatchAction(named("Copy", ActionResult.copyByHand("copy me")), CONTEXT);
        tui.enterSession(null);
        tui.statusLine.release();
        tui.dispatchAction(action, CONTEXT);
        reads.get(1).run();
        tui.runUiTasks();
        assertEquals("Still running 'B' on dev", tui.statusMessage());

        reads.get(0).run();
        tui.runUiTasks();
        assertEquals("B opened", tui.statusMessage());
        tui.statusLine.release();
        assertEquals("copy me", tui.statusMessage());
    }

    /** Two parts of the TUI can post one failure, as a failed proxy restart before a build does. */
    @Test
    void theSameFailurePostedTwiceTakesOneKey() {
        var tui = inSession(new ArrayList<>());
        tui.setFailureMessage("A failed");
        tui.setFailureMessage("A failed");
        tui.setFailureMessage("B failed");
        tui.setFailureMessage("B failed");
        tui.showPendingStatus();
        assertEquals("A failed", tui.statusMessage());
        tui.statusLine.release();
        assertEquals("B failed", tui.statusMessage());
        tui.statusLine.release();
        assertNull(tui.statusMessage());
    }

    @Test
    void aBackgroundTasksWaitingProgressIsNotShownAfterItFailed() {
        var tui = inSession(new ArrayList<>());
        tui.setFailureMessage("A failed");
        tui.setStatusMessage("Updating B");
        tui.setFailureMessage("C failed");
        tui.setFailureMessage("B failed", "Updating B");
        tui.showPendingStatus();
        assertEquals("A failed", tui.statusMessage());
        tui.statusLine.release();
        assertEquals("C failed", tui.statusMessage());
        tui.statusLine.release();
        assertEquals("B failed", tui.statusMessage());
    }

    @Test
    void anActionThatWorksOnTheSecondTryEndsItsFailureThatWaited() {
        var tui = inSession(new ArrayList<>());
        tui.dialogReader = Runnable::run;
        tui.dispatchAction(named("A", ActionResult.error("A failed")), CONTEXT);
        tui.dispatchAction(named("B", ActionResult.error("B failed")), CONTEXT);
        // The key that starts B again brings its failure up
        tui.statusLine.release();
        assertEquals("B failed", tui.statusMessage());

        tui.dispatchAction(named("B", ActionResult.ok("B opened")), CONTEXT);
        assertEquals("B opened", tui.statusMessage());
        tui.statusLine.release();
        assertNull(tui.statusMessage());
    }

    /** Every instance's action fails in the same words when the host lacks a program. */
    @Test
    void aSecondTryEndsItsFailureThoughAKeyEndedAnothersInTheSameWords() {
        var tui = inSession(new ArrayList<>());
        tui.dialogReader = Runnable::run;
        tui.dispatchAction(named("A", ActionResult.error("no program")), CONTEXT);
        tui.statusLine.release();
        tui.dispatchAction(named("B", ActionResult.error("no program")), CONTEXT);

        tui.dispatchAction(named("B", ActionResult.ok("B opened")), CONTEXT);
        assertEquals("B opened", tui.statusMessage());
    }
}
