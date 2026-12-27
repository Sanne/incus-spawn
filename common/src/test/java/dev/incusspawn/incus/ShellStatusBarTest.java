package dev.incusspawn.incus;

import dev.incusspawn.tool.ActionContext;
import dev.incusspawn.tool.ActionResult;
import dev.incusspawn.tool.ToolAction;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ShellStatusBarTest {

    private final ByteArrayOutputStream terminal = new ByteArrayOutputStream();
    private final ShellStatusBar bar = new ShellStatusBar("dev-1", terminal);

    private final ByteArrayOutputStream replies = new ByteArrayOutputStream();

    @Test
    void terminalSizeQueryGetsTheGuestRowsEvenAcrossFrames() throws Exception {
        bar.setup(191, 52, false);
        drained();
        byte[] frame = "\033[18t\033[14t".getBytes(StandardCharsets.US_ASCII);
        bar.writeOutput(frame, 0, 4, replies::writeBytes);
        bar.writeOutput(frame, 4, frame.length - 4, replies::writeBytes);
        assertTrue(drained().contains("\033[18\030\033[14t"));
        assertEquals("\033[8;50;191t", replies.toString(StandardCharsets.US_ASCII));
    }

    @Test
    void sizeQueriesFollowResizesAndPassThroughWhenTheBarDoesNotFit() throws Exception {
        bar.setup(80, 24, false);
        bar.resize(100, 40);
        write(bar, "\033[18t\033[18t");
        assertEquals("\033[8;38;100t".repeat(2), replies.toString(StandardCharsets.US_ASCII));
        replies.reset();
        bar.resize(100, 3);
        drained();
        write(bar, "\033[18t");
        assertEquals("\033[18t", drained());
        assertEquals(0, replies.size());
    }

    @Test
    void screenSizeQueryGetsTheGuestRowsToo() throws Exception {
        bar.setup(120, 30, false);
        write(bar, "\033[19t");
        assertEquals("\033[9;28;120t", replies.toString(StandardCharsets.US_ASCII));
    }

    @Test
    void theAnswerIsSentWithoutHoldingTheBar() throws Exception {
        bar.setup(80, 24, false);
        var bytes = "\033[18t".getBytes(StandardCharsets.US_ASCII);
        var resized = new boolean[1];
        // A guest that stops reading blocks the send; a resize meanwhile must still go through.
        bar.writeOutput(bytes, 0, bytes.length, answer -> {
            var resize = new Thread(() -> bar.resize(100, 40));
            resize.start();
            try {
                resize.join(10_000);
            } catch (InterruptedException e) {
                throw new IOException(e);
            }
            resized[0] = !resize.isAlive();
        });
        assertTrue(resized[0], "a resize waited for the answer to be sent");
    }

    private String drained() {
        var s = terminal.toString(StandardCharsets.UTF_8);
        terminal.reset();
        return s;
    }

    private static ActionContext context() {
        return new ActionContext("dev-1", MachineType.CONTAINER, Set.of(), List.of(),
                new ActionContext.InstanceState("10.0.0.5", "RUNNING", "tpl-dev", "FULL"));
    }

    private static ToolAction urlAction(String shortcut, ActionResult result, AtomicInteger runs) {
        var released = new CountDownLatch(0);
        return urlAction(shortcut, result, runs, released);
    }

    private static ToolAction urlAction(String shortcut, ActionResult result, AtomicInteger runs,
                                        CountDownLatch release) {
        return new ToolAction() {
            @Override public String toolName() { return "vscode-remote"; }
            @Override public String label() { return "Open in VS Code"; }
            @Override public Optional<String> type() { return Optional.of("url"); }
            @Override public Optional<String> shortcut() { return Optional.of(shortcut); }
            @Override public ActionResult execute(ActionContext context) {
                throw new AssertionError("the menu must not run an action that may prompt");
            }
            @Override public ActionResult executeWithoutPrompting(ActionContext context) {
                try {
                    release.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                runs.incrementAndGet();
                return result;
            }
        };
    }

    @Test
    void theShellGetsTheRowsAboveTheBar() {
        assertEquals(22, bar.effectiveHeight(24));
        bar.setup(80, 24, true);
        var out = drained();
        assertTrue(out.contains("\033[1;22r"), "scroll region must stop above the bar: " + out);
        assertTrue(out.contains("\033[23;1H") && out.contains("\033[24;1H"), "bar on the last two rows");
    }

    @Test
    void aPlainShellKeepsWhatIsAboveItsPrompt() {
        // #2569: only an action's session clears the screen; a plain shell scrolls up by the bar's
        // rows where the cursor stands on them, and draws the bar with the cursor kept.
        bar.setup(80, 24, false);
        var out = drained();
        assertFalse(out.contains("\033[2J"), "a plain shell must not clear: " + out);
        assertTrue(out.startsWith("\033D\033D\033[2A\0337\033[1;22r"),
                "room for the bar, then the region with the cursor saved: " + out);
        assertTrue(out.endsWith("\0338"), "the cursor back on its line: " + out);
    }

    @Test
    void anActionsSessionStartsOnACleanScreen() {
        bar.setup(80, 24, true);
        assertTrue(drained().startsWith(SCROLLED_AWAY_24 + "\033[1;22r\033[2J\033[1;1H"));
    }

    /** A carriage return, then one index fewer than 24 rows: whatever row the cursor is on. */
    private static final String SCROLLED_AWAY_24 = "\r" + "\033D".repeat(23);

    @Test
    void whatABranchPrintedIsScrolledIntoTheScrollbackBeforeTheClear() {
        // #3319: an erase does not keep the screen's text in most terminals' scrollback, so the
        // lines above the cursor are scrolled up out of the screen first, with no region set,
        // which is where a terminal keeps them.
        bar.setup(80, 24, true);
        var out = drained();
        assertTrue(out.startsWith(SCROLLED_AWAY_24), "the screen scrolled up before anything else: " + out);
        assertTrue(out.indexOf("\033[2J") > SCROLLED_AWAY_24.length() - 1, "cleared only after: " + out);
    }

    @Test
    void aTerminalWithNoRoomForTheBarGetsNone() throws Exception {
        // Some serial consoles and script ptys report 0 rows: no negative region or cursor row.
        for (int rows : new int[] {0, 1, 2, 3}) {
            assertEquals(rows, bar.effectiveHeight(rows));
            bar.setup(80, rows, false);
            bar.writeOutput("x".getBytes(StandardCharsets.UTF_8), 0, 1, replies::writeBytes);
            bar.showMenu();
            bar.hideMenu();
            bar.cleanup();
            assertEquals("x", drained(), rows + " rows");
        }
    }

    @Test
    void anActionsSessionWithNoRoomForTheBarStillStartsOnACleanScreen() {
        // #2569 holds without the bar: the screen is cleared, and no region or bar row is drawn.
        bar.setup(80, 2, true);
        assertEquals("\r\033D\033[2J\033[1;1H", drained());
    }

    @Test
    void shrinkingBelowTheBarGivesBackTheScreenAndGrowingDrawsItAgain() {
        bar.setup(80, 24, true);
        drained();
        bar.resize(80, 2);
        // Cleared, as any resize is, so the old bar's text does not stay on screen
        assertEquals("\033[r\033[2J\033[1;1H", drained());
        bar.resize(80, 4);
        var out = drained();
        assertTrue(out.contains("\033[1;2r") && out.contains("\033[4;1H"), out);
        bar.cleanup();
        assertEquals("\0337\033[3;1H\033[J\033[r\0338", drained());
    }

    private void child(String output) throws Exception {
        var bytes = output.getBytes(StandardCharsets.UTF_8);
        bar.writeOutput(bytes, 0, bytes.length, replies::writeBytes);
    }

    @Test
    void aRegionTheChildSetIsKeptUntilItResetsIt() throws Exception {
        // tmux's panes and apt's progress line keep a region of their own across writes.
        bar.setup(80, 24, true);
        drained();
        child("\033[5;20r");
        var out = drained();
        assertFalse(out.contains("\033[1;22r"), "the child's region must stay: " + out);
        assertTrue(out.contains("\033[23;1H"), "the bar is still drawn: " + out);
        child("x");
        assertFalse(drained().contains("\033[1;22r"));
        // Its reset gives the bar's rows to the child, so the bar takes them back.
        child("\033[r");
        assertTrue(drained().contains("\033[1;22r"));
    }

    @Test
    void aTerminalResetGivesTheRegionBackToTheBar() throws Exception {
        // vim and tmux leave 1;<rows>r on exit, and reset then gives the terminal its full screen.
        for (var reset : List.of("\033c", "\033[!p")) {
            bar.setup(80, 24, true);
            child("\033[1;22r");
            drained();
            child("x");
            assertFalse(drained().contains("\033[1;22r"), "the child's region is kept");
            child(reset);
            assertTrue(drained().contains("\033[1;22r"), "after " + reset.substring(1) + " the bar sets its region");
            bar.cleanup();
            drained();
        }
    }

    @Test
    void aConformanceLevelOrColumnChangeGivesTheRegionBackToTheBar() throws Exception {
        // DECSCL soft-resets like DECSTR; DECCOLM, alone or among other modes, resets the margins.
        for (var reset : List.of("\033[62;1\"p", "\033[?3h", "\033[?3l", "\033[?1;3h", "\033[?3;25l")) {
            bar.setup(80, 24, true);
            child("\033[5;20r");
            drained();
            child(reset);
            assertTrue(drained().contains("\033[1;22r"), "after " + reset.substring(1));
            bar.cleanup();
            drained();
        }
    }

    @Test
    void otherModesLeaveTheChildsRegion() throws Exception {
        bar.setup(80, 24, true);
        child("\033[5;20r");
        // 33, 13 and 3 without the ? are other modes; CSI " q is DECSCA, not DECSCL.
        for (var other : List.of("\033[?33h", "\033[?13l", "\033[3h", "\033[3l", "\033[1\"q", "\033[?25l")) {
            drained();
            child(other);
            assertFalse(drained().contains("\033[1;22r"), other.substring(1));
        }
    }

    @Test
    void sequencesThatOnlyLookLikeAResetLeaveTheChildsRegion() throws Exception {
        bar.setup(80, 24, true);
        child("\033[5;20r");
        // ESC ( c designates a character set; CSI ? ! p and CSI p are not DECSTR.
        for (var other : List.of("\033(c", "\033[?!p", "\033[p")) {
            drained();
            child(other);
            assertFalse(drained().contains("\033[1;22r"), other.substring(1));
        }
    }

    @Test
    void aRegionTheTerminalIgnoresChangesNothing() throws Exception {
        bar.setup(80, 24, true);
        // Top not above bottom: the terminal ignores it, so the bar still owns the region.
        for (var ignored : List.of("\033[5;3r", "\033[20;20r", "\033[;1r")) {
            drained();
            child(ignored);
            assertTrue(drained().contains("\033[1;22r"), ignored.substring(1));
        }
        child("\033[5;20r");
        child("\033[20;20r");
        drained();
        child("x");
        assertFalse(drained().contains("\033[1;22r"), "the child's earlier region still holds");
    }

    @Test
    void aRegionSplitAcrossFramesIsTheChildsToo() throws Exception {
        bar.setup(80, 24, true);
        child("\033[5;");
        child("20r");
        drained();
        child("x");
        assertFalse(drained().contains("\033[1;22r"));
    }

    @Test
    void aRegionWithNoBottomOrAPrivateSequenceIsNotTheChilds() throws Exception {
        bar.setup(80, 24, true);
        // A top alone reaches the bottom of the screen, over the bar's rows.
        child("\033[3r");
        assertTrue(drained().contains("\033[1;22r"));
        child("\033[5;20r");
        drained();
        // CSI ? Pm r restores DEC private modes; it sets no region.
        child("\033[?1;2r");
        assertFalse(drained().contains("\033[1;22r"));
    }

    @Test
    void aRegionReachingTheBarsRowsIsTakenBack() throws Exception {
        // A child that has not seen the resize yet, or ignores its size, would scroll the bar.
        bar.setup(80, 24, true);
        child("\033[1;24r");
        assertTrue(drained().contains("\033[1;22r"));
    }

    @Test
    void aResizeMidSequenceTakesTheRegionBackToo() throws Exception {
        bar.setup(80, 24, true);
        child("\033[5;20r");
        drained();
        child("\033[3");
        bar.resize(80, 16);
        child("1m");
        assertTrue(drained().contains("\033[1;14r"), "the old region would reach the bar's rows");
    }

    @Test
    void noMenuOpensWhereThereIsNoRoomToDrawIt() {
        // An open menu takes every key, which the person could not see.
        bar.setMenuActions(List.of(urlAction("v", ActionResult.ok("ok"), new AtomicInteger())), context());
        bar.setup(80, 2, false);
        bar.showMenu();
        assertFalse(bar.isMenuActive());
        bar.resize(80, 24);
        bar.showMenu();
        assertTrue(bar.isMenuActive());
        bar.resize(80, 2);
        assertFalse(bar.isMenuActive(), "a shrink closes it");
    }

    @Test
    void cleanupAfterAShrinkMidSequenceMovesTheCursorNowhere() throws Exception {
        bar.setup(80, 24, true);
        child("\033[3");
        bar.resize(80, 1);
        drained();
        bar.cleanup();
        var out = drained();
        assertFalse(out.contains("H"), "no cursor move to a row the screen does not have: " + out);
        assertTrue(out.contains("\033[r"), out);
    }

    @Test
    void aResizeTakesTheRegionBackForTheBar() throws Exception {
        bar.setup(80, 24, true);
        child("\033[5;20r");
        drained();
        bar.resize(80, 30);
        assertTrue(drained().contains("\033[1;28r"));
        child("x");
        assertTrue(drained().contains("\033[1;28r"), "until the child sets its own again");
    }

    @Test
    void theBarShowsTheInstanceAndItsTemplate() {
        bar.setMenuActions(List.of(), context());
        bar.setup(80, 24, true);
        var out = drained();
        assertTrue(out.contains(" isx dev-1 [tpl-dev]"), out);
        assertTrue(out.contains("10.0.0.5"), out);
    }

    @Test
    void leavingRemovesTheWholeBarAndPutsTheCursorBack() {
        bar.setup(80, 24, true);
        drained();
        bar.cleanup();
        var out = drained();
        // From the bar's first row down, then the full screen back, then the shell's cursor.
        assertEquals("\0337\033[23;1H\033[J\033[r\0338", out);
    }

    @Test
    void aShortcutRunsItsActionOffTheInputThreadAndFlashesTheResultAsUtf8() throws Exception {
        var runs = new AtomicInteger();
        var release = new CountDownLatch(1);
        var action = urlAction("v", ActionResult.error("no handler"), runs, release);
        bar.setMenuActions(List.of(action), context());
        bar.setup(80, 24, true);
        bar.showMenu();

        // handleMenuKey runs on the thread relaying keystrokes: it must return while the
        // action is still blocked.
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> bar.handleMenuKey((byte) 'V'));
        assertFalse(bar.isMenuActive());
        release.countDown();
        dev.incusspawn.util.Eventually.holdsWithin(Duration.ofSeconds(2),
                () -> terminal.toString(StandardCharsets.UTF_8).contains("✗ no handler"));
        assertEquals(1, runs.get());
        assertTrue(drained().contains("✗ no handler"));
    }

    @Test
    void theMenusOwnEntryLeavesTheSessionAndPutsTheTerminalBack() {
        var ended = new AtomicInteger();
        bar.setLeave(ShellStatusBar.Leave.DETACH);
        bar.onLeave(ended::incrementAndGet);
        assertTrue(bar.interceptsF12(), "the entry alone makes F12 the bar's");
        bar.setup(80, 24, true);
        assertTrue(drained().contains(" F12: Menu"));
        bar.showMenu();
        assertTrue(drained().contains("[d] Detach"));
        assertFalse(bar.left());

        bar.handleMenuKey((byte) 'D');
        assertEquals(1, ended.get(), "the connection is ended on the key, in either case");
        assertTrue(bar.left());
        assertEquals(ShellStatusBar.Leave.DETACH, bar.leftThrough());
        assertFalse(bar.isMenuActive());
        drained();

        // The guest's program was cut off: what it changed on the terminal is put back, then the bar goes
        bar.cleanup();
        assertEquals(ShellStatusBar.RESET_MODES + "\0337\033[23;1H\033[J\033[r\0338", drained());
    }

    @Test
    void aPlainShellsEntrySaysItEndsTheShellAndComesBeforeTheToolsActions() {
        var runs = new AtomicInteger();
        bar.setMenuActions(List.of(urlAction("v", ActionResult.ok("ok"), runs)), context());
        bar.setLeave(ShellStatusBar.Leave.DISCONNECT);
        bar.setup(100, 24, true);
        bar.showMenu();
        var out = drained();
        assertTrue(out.contains("[d] Disconnect, ending this shell  [v] Open in VS Code  [r] Reset terminal  [c] Copy name"), out);
        assertTrue(out.contains("[F12] Send F12  [Esc] Close"), out);

        bar.handleMenuKey((byte) 'x');
        assertTrue(drained().contains("Press d/v/r/c or Esc"));
        assertFalse(bar.left());
        assertEquals(null, bar.leftThrough());
    }

    @Test
    void aNarrowTerminalCutsAToolsActionAndNeverTheMenusOwnEntry() {
        bar.setMenuActions(List.of(urlAction("v", ActionResult.ok("ok"), new AtomicInteger())), context());
        bar.setLeave(ShellStatusBar.Leave.DISCONNECT);
        bar.setup(40, 24, true);
        bar.showMenu();
        var out = drained();
        assertTrue(out.contains("[d] Disconnect, ending this shell"), out);
        assertFalse(out.contains("Open in VS Code"), out);
    }

    @Test
    void theResetEntryPutsBackWhatAProgramLeftAndKeepsTheSession() throws Exception {
        var ended = new AtomicInteger();
        bar.setLeave(ShellStatusBar.Leave.DETACH);
        bar.onLeave(ended::incrementAndGet);
        bar.setup(80, 24, true);
        // A program died on its full screen, with mouse reports on and the cursor hidden
        write(bar, "\033[?1049h\033[?1000h\033[?25l");
        drained();
        bar.showMenu();
        drained();
        bar.handleMenuKey((byte) 'R');
        var out = drained();
        assertTrue(out.contains(ShellStatusBar.RESET_MODES_SAVED_SCREEN), out);
        assertTrue(out.contains("\033[1;22r"), "the bar takes its region back: " + out);
        assertTrue(out.contains("✓ Terminal reset"), out);
        assertFalse(bar.isMenuActive());
        assertFalse(bar.left());
        assertEquals(0, ended.get(), "the session goes on");

        // The full screen was left: a second reset does not leave it again
        bar.showMenu();
        drained();
        bar.handleMenuKey((byte) 'r');
        out = drained();
        assertTrue(out.contains(ShellStatusBar.RESET_MODES), out);
        assertFalse(out.contains("\033[?1049l"), out);
    }

    @Test
    void theResetEntryEndsASequenceTheProgramLeftOpen() throws Exception {
        bar.setup(80, 24, true);
        // Without the CAN, the reset would be read as part of the title
        write(bar, "\033]0;a title never ended");
        drained();
        // The key comes before the menu's forced paint, which would end the sequence itself
        bar.showMenu();
        bar.handleMenuKey((byte) 'r');
        var out = drained();
        assertTrue(out.startsWith("\030" + ShellStatusBar.RESET_MODES), out);
        assertTrue(out.contains("✓ Terminal reset"), out);
    }

    @Test
    void theCopyEntrySendsTheNameToTheClipboardAndSaysOnlyThatItWasSent() throws Exception {
        bar.setup(80, 24, true);
        bar.showMenu();
        drained();
        bar.handleMenuKey((byte) 'c');
        var out = drained();
        assertTrue(out.contains("\033]52;c;ZGV2LTE=\007"), out);
        assertTrue(out.contains("Sent dev-1 to the terminal's clipboard, if it accepts OSC 52"), out);
        assertFalse(bar.isMenuActive());
    }

    @Test
    void theCopyEntryWaitsForTheChildsSequenceToEnd() throws Exception {
        bar.setup(80, 24, true);
        bar.showMenu();
        write(bar, "\033[3");
        drained();
        bar.handleMenuKey((byte) 'c');
        assertEquals("", drained(), "the clipboard's sequence must not cut the child's");
        write(bar, "1m");
        assertTrue(drained().startsWith("1m\033]52;c;ZGV2LTE=\007"));
        // Sent once
        write(bar, "x");
        assertFalse(drained().contains("\033]52;"));
    }

    @Test
    void theSecondShellEntryIsOfferedOnlyWhereTheHostCanSplit() {
        bar.setup(100, 24, true);
        bar.showMenu();
        assertFalse(drained().contains("Second shell"), "outside tmux there is no split to open");
        bar.handleMenuKey((byte) 's');
        assertTrue(bar.isMenuActive(), "the key does nothing where the entry is not offered");
        assertTrue(drained().contains("Press r/c or Esc"));
    }

    @Test
    void theSecondShellEntryOpensItOffTheInputThreadAndSaysHowItWent() throws Exception {
        var opens = new AtomicInteger();
        var release = new CountDownLatch(1);
        bar.setMenuActions(List.of(urlAction("v", ActionResult.ok("ok"), new AtomicInteger())), context());
        bar.setLeave(ShellStatusBar.Leave.DISCONNECT);
        bar.offerSecondShell(() -> {
            opens.incrementAndGet();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        });
        bar.setup(120, 24, true);
        bar.showMenu();
        var out = drained();
        // After the template's actions, which keep the room on a narrow terminal
        assertTrue(out.contains("[v] Open in VS Code  [s] Second shell  [r] Reset terminal  [c] Copy name"), out);

        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> bar.handleMenuKey((byte) 'S'));
        assertFalse(bar.isMenuActive());
        release.countDown();
        dev.incusspawn.util.Eventually.await("the flash", Duration.ofSeconds(2),
                () -> terminal.toString(StandardCharsets.UTF_8).contains("✓ Second shell opened in a split"));
        assertEquals(1, opens.get());
        assertFalse(bar.left(), "the first shell goes on");

        bar.showMenu();
        bar.handleMenuKey((byte) 'x');
        assertTrue(drained().contains("Press d/v/s/r/c or Esc"));
    }

    @Test
    void aSecondShellThatDidNotOpenSaysWhy() throws Exception {
        bar.offerSecondShell(() -> "tmux did not split the pane: no space for new pane");
        bar.setup(100, 24, true);
        bar.showMenu();
        drained();
        bar.handleMenuKey((byte) 's');
        dev.incusspawn.util.Eventually.await("the error", Duration.ofSeconds(2),
                () -> terminal.toString(StandardCharsets.UTF_8).contains("✗ tmux did not split the pane: no space for new pane"));
    }

    @Test
    void leavingAProgramsSavedScreenPutsTheCursorBackWhereThePersonsScreenHadIt() throws Exception {
        bar.setLeave(ShellStatusBar.Leave.DETACH);
        bar.onLeave(() -> { });
        bar.setup(80, 24, true);
        // tmux and vim enter their full screen this way, which saves the cursor
        var enter = "\033[?1049h".getBytes(StandardCharsets.US_ASCII);
        bar.writeOutput(enter, 0, enter.length, answer -> { });
        bar.showMenu();
        bar.handleMenuKey((byte) 'd');
        drained();
        bar.cleanup();
        assertTrue(drained().startsWith(ShellStatusBar.RESET_MODES_SAVED_SCREEN));
    }

    @Test
    void aReconnectKeepsTheProgramsSavedScreenForLeaving() throws Exception {
        bar.setLeave(ShellStatusBar.Leave.DETACH);
        bar.onLeave(() -> { });
        bar.setup(80, 24, true);
        var enter = "\033[?1049h".getBytes(StandardCharsets.US_ASCII);
        bar.writeOutput(enter, 0, enter.length, answer -> { });
        // The connection is cut: nothing resets the host terminal, which stays on that screen
        bar.cleanup();
        bar.setup(80, 24, true);
        // The reattach redraws without entering the full screen again
        var redraw = "\033[Hvim".getBytes(StandardCharsets.US_ASCII);
        bar.writeOutput(redraw, 0, redraw.length, answer -> { });
        bar.showMenu();
        bar.handleMenuKey((byte) 'd');
        drained();
        bar.cleanup();
        assertTrue(drained().startsWith(ShellStatusBar.RESET_MODES_SAVED_SCREEN));
    }

    @Test
    void aProgramThatLeftItsSavedScreenIsNotLeftASecondTime() throws Exception {
        bar.setLeave(ShellStatusBar.Leave.DETACH);
        bar.onLeave(() -> { });
        bar.setup(80, 24, true);
        // Leaving 1049 again would move the cursor to a position the program never saved
        var both = "\033[?1049h\033[?1049l".getBytes(StandardCharsets.US_ASCII);
        bar.writeOutput(both, 0, both.length, answer -> { });
        bar.showMenu();
        bar.handleMenuKey((byte) 'd');
        drained();
        bar.cleanup();
        assertTrue(drained().startsWith(ShellStatusBar.RESET_MODES));
    }

    @Test
    void aProgramThatPutItsModesBackEndsWithNothingMoreWritten() throws Exception {
        bar.setup(80, 24, true);
        write(bar, "\033[?1049h\033[?1002;1003;1006h\033[?2004h\033[?25l\033[?1h");
        write(bar, "\033[?1l\033[?25h\033[?2004l\033[?1006;1003l\033[?1049l");
        bar.cleanup();
        drained();
        bar.sessionOver();
        assertEquals("", drained());
    }

    @Test
    void aProgramCutOffWithOnlyTheCursorHiddenIsPutBackOnTheScreenItDrewOn() throws Exception {
        bar.setup(80, 24, true);
        write(bar, "\033[?25l");
        bar.cleanup();
        drained();
        bar.sessionOver();
        assertEquals(ShellStatusBar.RESET_MODES + "\r\n\033[J", drained());
        // Once: the terminal is the caller's again
        bar.sessionOver();
        assertEquals("", drained());
    }

    @Test
    void aSessionThatEndsWithTheBarOpenStillPutsTheTerminalBack() throws Exception {
        // A signal just as a reconnect's setup opened the bar again
        bar.setup(80, 24, true);
        write(bar, "\033[?1049h\033[?1000h");
        drained();
        bar.sessionOver();
        assertEquals("\0337\033[23;1H\033[J\033[r\0338" + ShellStatusBar.RESET_MODES_SAVED_SCREEN + "\r\n\033[J", drained());
    }

    @Test
    void aStringALateFrameLeftOpenIsCancelledBeforeTheReset() throws Exception {
        bar.setup(80, 24, true);
        write(bar, "\033[?1000h");
        bar.cleanup();
        write(bar, "\033]0;a title never ended");
        drained();
        bar.sessionOver();
        assertEquals("\030" + ShellStatusBar.RESET_MODES + "\r\n\033[J", drained());
    }

    @Test
    void aFrameAfterTheTerminalWasPutBackIsDropped() throws Exception {
        // SIGTERM while an agent draws: the hook puts the terminal back beside the output loop
        bar.setup(80, 24, true);
        write(bar, "\033[?1049h\033[?1000h");
        bar.cleanup();
        bar.sessionOver();
        drained();
        write(bar, "\033[?1000hlate frame");
        bar.setup(80, 24, true);
        assertEquals("", drained());
    }

    @Test
    void aBarWithNoEntryOfItsOwnAndNoActionsLeavesF12ToTheShell() {
        assertFalse(bar.interceptsF12());
        bar.setup(80, 24, true);
        assertFalse(drained().contains("F12"));
        // The key is nothing to such a bar
        bar.showMenu();
        bar.handleMenuKey((byte) 'd');
        assertFalse(bar.left());
    }

    @Test
    void anUnknownKeyKeepsTheMenuOpenAndSaysWhatToPress() {
        var runs = new AtomicInteger();
        bar.setMenuActions(List.of(urlAction("v", ActionResult.ok("ok"), runs)), context());
        bar.setup(80, 24, true);
        bar.showMenu();
        drained();

        bar.handleMenuKey((byte) 'x');
        assertEquals(0, runs.get());
        assertTrue(bar.isMenuActive());
        assertTrue(drained().contains("Press v/r/c or Esc"));
    }

    @Test
    void aBarWiderThanTheTerminalIsCut() {
        var bar = new ShellStatusBar("an-instance-with-a-very-long-name", terminal);
        bar.setup(20, 10, true);
        var out = drained();
        assertTrue(out.contains(" isx an-instance-wit"), out);
        assertFalse(out.contains("very-long-name"), out);
    }

    @Test
    void theBarWaitsForAnEscapeSequenceSplitAcrossFramesToEnd() throws Exception {
        // ls --color can end a frame mid-sequence; a repaint there would cancel it.
        bar.setup(80, 24, true);
        drained();
        var first = "\033[3".getBytes(StandardCharsets.UTF_8);
        bar.writeOutput(first, 0, first.length, replies::writeBytes);
        assertEquals("\033[3", drained(), "nothing may follow an unfinished sequence");

        var rest = "1mred".getBytes(StandardCharsets.UTF_8);
        bar.writeOutput(rest, 0, rest.length, replies::writeBytes);
        var out = drained();
        assertTrue(out.startsWith("1mred\0337"), "repainted once the sequence ended: " + out);
    }

    @Test
    void theBarWaitsForACharacterSplitAcrossFramesToEnd() throws Exception {
        bar.setup(80, 24, true);
        drained();
        var check = "✓".getBytes(StandardCharsets.UTF_8);
        bar.writeOutput(check, 0, 1, replies::writeBytes);
        bar.writeOutput(check, 1, check.length - 1, replies::writeBytes);
        var out = drained();
        assertTrue(out.startsWith("✓\0337"), out);
    }

    @Test
    void anOscTitleSplitAcrossFramesIsNotCutShort() throws Exception {
        bar.setup(80, 24, true);
        drained();
        var title = "\033]0;my title\007$ ".getBytes(StandardCharsets.UTF_8);
        bar.writeOutput(title, 0, 6, replies::writeBytes);
        assertEquals("\033]0;my", drained());
        bar.writeOutput(title, 6, title.length - 6, replies::writeBytes);
        assertTrue(drained().startsWith(" title\007$ \0337"));
    }

    // --- After the session: nothing may bring the bar back ---

    private void write(ShellStatusBar bar, String s) throws Exception {
        var bytes = s.getBytes(StandardCharsets.UTF_8);
        bar.writeOutput(bytes, 0, bytes.length, replies::writeBytes);
    }

    @Test
    void aFrameAfterCleanupGetsNoScrollRegionOrBar() throws Exception {
        // SIGTERM while the shell prints (tail -f): the hook's cleanup races the output loop.
        bar.setup(80, 24, true);
        bar.cleanup();
        drained();
        write(bar, "late output");
        assertEquals("late output", drained());
    }

    @Test
    void nothingRepaintsAfterCleanup() {
        bar.setMenuActions(List.of(urlAction("v", ActionResult.ok("ok"), new AtomicInteger())), context());
        bar.setup(80, 24, true);
        bar.cleanup();
        drained();
        bar.showMenu();
        bar.handleMenuKey((byte) 'x');
        bar.hideMenu();
        bar.resize(100, 30);
        bar.cleanup();
        assertEquals("", drained());
    }

    @Test
    void anActionThatFinishesAfterTheSessionDrawsNothing() throws Exception {
        // In the TUI path the JVM outlives the session, and the TUI owns the screen by then.
        var release = new CountDownLatch(1);
        var runs = new AtomicInteger();
        bar.setMenuActions(List.of(urlAction("v", ActionResult.ok("ok"), runs, release)), context());
        bar.setup(80, 24, true);
        var running = bar.runAction(bar.menuActions().get(0));
        bar.cleanup();
        drained();
        release.countDown();
        running.join(5000);
        assertEquals(1, runs.get());
        assertEquals("", drained());
    }

    @Test
    void aReconnectDrawsAgain() throws Exception {
        bar.setup(80, 24, true);
        bar.cleanup();
        bar.setup(80, 24, true);
        drained();
        write(bar, "x");
        assertTrue(drained().contains("\033[1;22r"));
    }

    @Test
    void cleanupFirstCancelsASequenceTheChildLeftOpen() throws Exception {
        bar.setup(80, 24, true);
        write(bar, "\033]0;a title the child never ended");
        drained();
        bar.cleanup();
        assertEquals("\030\0337\033[23;1H\033[J\033[r\0338", drained());
    }

    // --- Repaints that do not follow a frame wait for a boundary too ---

    @Test
    void theMenuWaitsForTheChildsSequenceToEnd() throws Exception {
        bar.setMenuActions(List.of(urlAction("v", ActionResult.ok("ok"), new AtomicInteger())), context());
        bar.setup(80, 24, true);
        write(bar, "\033[3");
        drained();
        bar.showMenu();
        assertEquals("", drained(), "F12 mid-sequence must not cut it");
        write(bar, "1m");
        var out = drained();
        assertTrue(out.startsWith("1m\0337") && out.contains("[Esc] Close"), out);
    }

    @Test
    void aResizeMidSequenceRedrawsAtTheNextBoundaryWithoutClearingTheChildsRedraw() throws Exception {
        // The next frame is typically the child's SIGWINCH redraw; a clear after it blanks vim.
        bar.setup(80, 24, true);
        write(bar, "\033[3");
        drained();
        bar.resize(100, 30);
        assertEquals("", drained());
        write(bar, "1mredraw");
        var out = drained();
        assertTrue(out.startsWith("1mredraw\0337\033[1;28r"), out);
        assertFalse(out.contains("\033[2J"), out);
    }

    @Test
    void aResizeAtABoundaryClearsAndRedraws() {
        bar.setup(80, 24, true);
        drained();
        bar.resize(100, 30);
        assertTrue(drained().startsWith("\033[1;28r\033[2J"));
    }

    @Test
    void theMenuShowsEvenIfTheChildWentQuietInsideASequence() throws Exception {
        // F12 already sent the parser to menu mode; a menu that never showed would eat every key.
        bar.setMenuActions(List.of(urlAction("v", ActionResult.ok("ok"), new AtomicInteger())), context());
        bar.setup(80, 24, true);
        write(bar, "\033]0;a title never ended");
        drained();
        bar.showMenu();
        assertEquals("", drained(), "not straight into the sequence");
        var out = new StringBuilder();
        dev.incusspawn.util.Eventually.holdsWithin(Duration.ofSeconds(3), () -> {
            out.append(drained());
            return out.toString().contains("[Esc] Close");
        });
        assertTrue(out.toString().contains("[Esc] Close"), out.toString());
    }

    @Test
    void aWrongKeysHintDoesNotOutliveTheMenu() {
        bar.setMenuActions(List.of(urlAction("v", ActionResult.ok("ok"), new AtomicInteger())), context());
        bar.setup(80, 24, true);
        bar.showMenu();
        bar.handleMenuKey((byte) 'x');
        bar.hideMenu(); // within the hint's 1.5 s
        drained();
        bar.showMenu();
        var out = drained();
        assertTrue(out.contains("[v] Open in VS Code"), out);
        assertFalse(out.contains("Press v"), out);
    }

    @Test
    void aMenuOpenWhenTheConnectionDropsIsClosedOnReconnect() throws Exception {
        // The reconnect builds a fresh input parser, which is not in menu mode.
        bar.setMenuActions(List.of(urlAction("v", ActionResult.ok("ok"), new AtomicInteger())), context());
        bar.setup(80, 24, true);
        bar.showMenu();
        bar.cleanup();
        drained();
        bar.setup(80, 24, true);
        assertFalse(bar.isMenuActive());
        assertFalse(drained().contains("[Esc] Close"));
    }

    @Test
    void cancelledAndRestartedSequencesAreTrackedAsTheTerminalDoes() throws Exception {
        bar.setup(80, 24, true);
        drained();
        write(bar, "\033]0;x\030"); // an OSC cancelled by CAN: the terminal is back in ground
        assertTrue(drained().startsWith("\033]0;x\030\0337"));
        write(bar, "\033[3\033[1"); // ESC restarts: the terminal is inside "\033[1" still
        assertEquals("\033[3\033[1", drained());
        write(bar, "m");
        assertTrue(drained().startsWith("m\0337"));
    }

    @Test
    void belEndsAnOscButNotADcs() throws Exception {
        bar.setup(80, 24, true);
        drained();
        write(bar, "\033]0;title\007");
        assertTrue(drained().startsWith("\033]0;title\007\0337"), "BEL ends an OSC");
        write(bar, "\033Pq a\007"); // a DCS frame ending in BEL: the terminal is still in the DCS
        assertEquals("\033Pq a\007", drained());
        write(bar, "\033\\");
        assertTrue(drained().startsWith("\033\\\0337"), "ST ends it");
    }

    // --- What the bottom row shows ---

    @Test
    void aMultiLineErrorFlashesItsFirstLineOnly() throws Exception {
        var error = ActionResult.error("VS Code does not appear to be installed.\nInstall it from: https://x");
        bar.setMenuActions(List.of(urlAction("v", error, new AtomicInteger())), context());
        bar.setup(80, 24, true);
        drained();
        bar.runAction(bar.menuActions().get(0)).join(5000);
        var out = drained();
        assertTrue(out.contains("✗ VS Code does not appear to be installed."), out);
        assertFalse(out.contains("Install it from"), out);
        assertFalse(out.contains("\n"), out);
    }

    @Test
    void anErrorsFlashHoldsNoCredentialItQuotes() throws Exception {
        var error = ActionResult.error("Could not open https://bob:hunter2secret@git.example/x");
        bar.setMenuActions(List.of(urlAction("o", error, new AtomicInteger())), context());
        bar.setup(80, 24, true);
        drained();
        bar.runAction(bar.menuActions().get(0)).join(5000);
        var out = drained();
        assertTrue(out.contains("✗ Could not open https://bob:"), out);
        assertFalse(out.contains("hunter2secret"), out);
    }

    @Test
    void theBarIsCutByColumnsAndShowsNoControlCharacters() {
        // 19 columns of text, then a two-column emoji (a surrogate pair) that would need 20-21.
        var bar = new ShellStatusBar("abcdefghijklmn\uD83D\uDE00xyz", terminal);
        bar.setup(20, 10, true);
        var out = drained();
        assertTrue(out.contains(" isx abcdefghijklmn \033[0m"), out);
        assertFalse(out.contains("\uD83D"), out);
        assertEquals(2, ShellStatusBar.columns("界"));
        assertEquals(2, ShellStatusBar.columns("\uD83D\uDE80")); // 🚀, outside the faces block
        assertEquals(2, ShellStatusBar.columns("\u26A1"));
        assertEquals(1, ShellStatusBar.columns("✓"));
        var rocket = new ShellStatusBar("abcdefghijklmn\uD83D\uDE80xyz", terminal);
        rocket.setup(20, 10, true);
        assertFalse(drained().contains("\uD83D\uDE80"), "a row never takes more columns than it has");
        var wide = new ShellStatusBar("bell\u0007", terminal);
        wide.setup(40, 10, true);
        assertFalse(drained().contains("\u0007"));
    }

    @Test
    void anActionThatDoesNotSayItNeverPromptsIsNotRunFromTheMenu() {
        var asked = new AtomicInteger();
        ToolAction prompting = new ToolAction() {
            @Override public String toolName() { return "t"; }
            @Override public String label() { return "Ask"; }
            @Override public ActionResult execute(ActionContext context) {
                asked.incrementAndGet();
                return ActionResult.ok("asked");
            }
        };
        assertFalse(prompting.executeWithoutPrompting(context()).success());
        assertEquals(0, asked.get());
    }
}
