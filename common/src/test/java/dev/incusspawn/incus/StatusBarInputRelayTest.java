package dev.incusspawn.incus;

import dev.incusspawn.tool.ActionContext;
import dev.incusspawn.tool.ActionResult;
import dev.incusspawn.tool.ToolAction;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What of the typed input reaches the shell while the status bar is up. */
class StatusBarInputRelayTest {

    private static final byte[] F12 = {0x1B, 0x5B, 0x32, 0x34, 0x7E};

    /** The bytes a session would send to the container. */
    private static final class Shell implements IncusTransport.WsConnection {
        final ByteArrayOutputStream received = new ByteArrayOutputStream();
        @Override public byte[] readPayload() { return null; }
        @Override public byte[] readMessage() { return null; }
        @Override public long millisSinceLastReceived() { return 0; }
        @Override public boolean hasUnread() { return false; }
        @Override public void sendData(byte[] data, int offset, int length) {
            received.write(data, offset, length);
        }
        @Override public void sendPing() {}
        @Override public void sendClose() {}
        @Override public void close() {}
    }

    private static ToolAction action() {
        return new ToolAction() {
            @Override public String toolName() { return "vscode-remote"; }
            @Override public String label() { return "Open in VS Code"; }
            @Override public Optional<String> type() { return Optional.of("url"); }
            @Override public Optional<String> shortcut() { return Optional.of("v"); }
            @Override public ActionResult execute(ActionContext context) { return ActionResult.ok("ok"); }
        };
    }

    private static ShellStatusBar bar(List<ToolAction> menu) {
        var bar = new ShellStatusBar("dev-1", new ByteArrayOutputStream());
        bar.setMenuActions(menu, null);
        bar.setup(80, 24, true);
        return bar;
    }

    @Test
    void withAnEmptyMenuF12IsTheShells() {
        // mc and others bind F12; a bar with nothing to offer must not swallow it.
        assertNull(IncusApi.inputParserFor(bar(List.of())));
        assertNull(IncusApi.inputParserFor(null));
    }

    @Test
    void f12AndAShortcutInOneReadOpenTheMenuAndRunTheAction() throws Exception {
        var bar = bar(List.of(action()));
        var parser = IncusApi.inputParserFor(bar);
        assertNotNull(parser);
        var shell = new Shell();
        var input = new byte[]{'l', 's', F12[0], F12[1], F12[2], F12[3], F12[4], 'v', 'x'};
        IncusApi.relayInput(input, input.length, parser, bar, shell);
        // The shortcut closed the menu, so the key after it is the shell's again.
        assertArrayEquals(new byte[]{'l', 's', 'x'}, shell.received.toByteArray());
    }

    @Test
    void keysTypedInTheOpenMenuStayOutOfTheShell() throws Exception {
        var bar = bar(List.of(action()));
        var parser = IncusApi.inputParserFor(bar);
        var shell = new Shell();
        IncusApi.relayInput(F12, F12.length, parser, bar, shell);
        assertTrue(bar.isMenuActive());
        var keys = new byte[]{'q', 0x1B, 'O', 'A', 'z'};
        IncusApi.relayInput(keys, keys.length, parser, bar, shell);
        assertArrayEquals(new byte[0], shell.received.toByteArray());
        assertTrue(bar.isMenuActive());
    }

    @Test
    void f12InTheOpenMenuClosesItAndReachesTheShell() throws Exception {
        // mc binds F12: pressing it twice gets one to the program
        var bar = bar(List.of(action()));
        var parser = IncusApi.inputParserFor(bar);
        var shell = new Shell();
        IncusApi.relayInput(F12, F12.length, parser, bar, shell);
        assertTrue(bar.isMenuActive());
        IncusApi.relayInput(F12, F12.length, parser, bar, shell);
        assertFalse(bar.isMenuActive());
        assertFalse(parser.isMenuMode());
        assertArrayEquals(F12, shell.received.toByteArray());
        // The next F12 opens the menu again
        IncusApi.relayInput(F12, F12.length, parser, bar, shell);
        assertTrue(bar.isMenuActive());
        assertArrayEquals(F12, shell.received.toByteArray());
    }

    @Test
    void aKittyF12SentThroughKeepsItsRelease() throws Exception {
        var bar = bar(List.of(action()));
        var parser = IncusApi.inputParserFor(bar);
        var shell = new Shell();
        var press = "\033[24~".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        var release = "\033[24;1:3~".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
        // The first press and release open the menu and are the bar's
        IncusApi.relayInput(press, press.length, parser, bar, shell);
        IncusApi.relayInput(release, release.length, parser, bar, shell);
        assertArrayEquals(new byte[0], shell.received.toByteArray());
        // The second press is sent through, and so its release follows it
        IncusApi.relayInput(press, press.length, parser, bar, shell);
        IncusApi.relayInput(release, release.length, parser, bar, shell);
        assertEquals("\033[24~\033[24;1:3~", shell.received.toString(java.nio.charset.StandardCharsets.US_ASCII));
    }

    @Test
    void aKeyTypedRightAfterEscReachesTheShell() throws Exception {
        // Esc and the next key in one read (fast typing, or Alt+key): Esc closes the menu, and
        // the key is the shell's, not swallowed with it.
        var bar = bar(List.of(action()));
        var parser = IncusApi.inputParserFor(bar);
        var shell = new Shell();
        IncusApi.relayInput(F12, F12.length, parser, bar, shell);
        var keys = new byte[]{0x1B, 'l', 's'};
        IncusApi.relayInput(keys, keys.length, parser, bar, shell);
        assertFalse(bar.isMenuActive());
        assertArrayEquals(new byte[]{'l', 's'}, shell.received.toByteArray());
    }

    private static ToolAction counted(java.util.concurrent.atomic.AtomicInteger runs) {
        return new ToolAction() {
            @Override public String toolName() { return "vscode-remote"; }
            @Override public String label() { return "Open in VS Code"; }
            @Override public Optional<String> type() { return Optional.of("url"); }
            @Override public Optional<String> shortcut() { return Optional.of("v"); }
            @Override public ActionResult execute(ActionContext context) { throw new AssertionError(); }
            @Override public ActionResult executeWithoutPrompting(ActionContext context) {
                runs.incrementAndGet();
                return ActionResult.ok("ok");
            }
        };
    }

    @Test
    void aShrinkThatClosesTheMenuGivesTheKeysBackToTheShell() throws Exception {
        // The menu closed with no menu on screen: Enter and the shortcut's letter are typed text.
        var runs = new java.util.concurrent.atomic.AtomicInteger();
        // Counted where the key starts the action, before the thread that runs it
        var bar = new ShellStatusBar("dev-1", new ByteArrayOutputStream()) {
            @Override
            Thread runAction(ToolAction action) {
                runs.incrementAndGet();
                return super.runAction(action);
            }
        };
        bar.setMenuActions(List.of(action()), null);
        bar.setup(80, 24, true);
        var parser = IncusApi.inputParserFor(bar);
        var shell = new Shell();
        IncusApi.relayInput(F12, F12.length, parser, bar, shell);
        assertTrue(bar.isMenuActive());
        bar.resize(80, 2);
        var keys = new byte[]{'v', '\r'};
        IncusApi.relayInput(keys, keys.length, parser, bar, shell);
        assertArrayEquals(keys, shell.received.toByteArray());
        assertFalse(parser.isMenuMode());
        assertEquals(0, runs.get(), "no action may run from a menu nobody sees");
    }

    @Test
    void onATerminalTooSmallForTheMenuF12IsTheShells() throws Exception {
        var bar = new ShellStatusBar("dev-1", new ByteArrayOutputStream());
        bar.setMenuActions(List.of(action()), null);
        bar.setup(80, 2, false);
        var parser = IncusApi.inputParserFor(bar);
        var shell = new Shell();
        var input = new byte[]{'a', F12[0], F12[1], F12[2], F12[3], F12[4], 'b'};
        IncusApi.relayInput(input, input.length, parser, bar, shell);
        assertFalse(bar.isMenuActive());
        assertArrayEquals(input, shell.received.toByteArray());
    }

    /** A bar whose menu closes, as a shrink below the bar closes it, between the relay's check and the parse. */
    private static final class ClosingMidRead extends ShellStatusBar {
        boolean armed;
        private boolean checked;

        ClosingMidRead(java.util.concurrent.atomic.AtomicInteger runs) {
            super("dev-1", new ByteArrayOutputStream());
            setMenuActions(List.of(counted(runs)), null);
            setup(80, 24, true);
        }

        @Override public boolean isMenuActive() {
            if (armed && checked) {
                armed = false;
                resize(80, 2);
            } else if (armed) {
                checked = true;
            }
            return super.isMenuActive();
        }
    }

    private static byte[] bytes(String s) {
        return s.getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    }

    @Test
    void aKeyTheClosingMenuTookIsTheShellsWithItsRelease() throws Exception {
        // Kitty reports the press and the release of v; both are the program's once the menu is gone.
        var runs = new java.util.concurrent.atomic.AtomicInteger();
        var bar = new ClosingMidRead(runs);
        var parser = IncusApi.inputParserFor(bar);
        var shell = new Shell();
        IncusApi.relayInput(F12, F12.length, parser, bar, shell);
        assertTrue(bar.isMenuActive());
        bar.armed = true;
        var press = bytes("\033[118u");
        IncusApi.relayInput(press, press.length, parser, bar, shell);
        var release = bytes("\033[118;1:3u");
        IncusApi.relayInput(release, release.length, parser, bar, shell);
        assertArrayEquals(bytes("\033[118u\033[118;1:3u"), shell.received.toByteArray());
        assertEquals(0, runs.get());
    }

    @Test
    void enterTypedAsTheMenuClosesIsTheShells() throws Exception {
        // Enter is no menu key, so the menu drops it; once the menu is gone it is the shell's.
        var bar = new ClosingMidRead(new java.util.concurrent.atomic.AtomicInteger());
        var parser = IncusApi.inputParserFor(bar);
        var shell = new Shell();
        IncusApi.relayInput(F12, F12.length, parser, bar, shell);
        bar.armed = true;
        var enter = new byte[]{'\r'};
        IncusApi.relayInput(enter, 1, parser, bar, shell);
        assertArrayEquals(enter, shell.received.toByteArray());
        assertFalse(parser.isMenuMode());
    }

    @Test
    void aSequenceSplitAcrossReadsAsTheMenuClosesReachesTheShellOnce() throws Exception {
        // The first half arrives while the menu is open, the menu closes on the second half.
        var bar = new ClosingMidRead(new java.util.concurrent.atomic.AtomicInteger());
        var parser = IncusApi.inputParserFor(bar);
        var shell = new Shell();
        IncusApi.relayInput(F12, F12.length, parser, bar, shell);
        var first = bytes("\033[1");
        IncusApi.relayInput(first, first.length, parser, bar, shell);
        bar.armed = true;
        var second = bytes("3~");
        IncusApi.relayInput(second, second.length, parser, bar, shell);
        assertArrayEquals(bytes("\033[13~"), shell.received.toByteArray());
    }

    @Test
    void aSequenceTheClosingMenuLeftUnfinishedIsNotSentTwice() throws Exception {
        // The menu closes on a read that ends inside a sequence; the next read finishes it.
        var bar = new ClosingMidRead(new java.util.concurrent.atomic.AtomicInteger());
        var parser = IncusApi.inputParserFor(bar);
        var shell = new Shell();
        IncusApi.relayInput(F12, F12.length, parser, bar, shell);
        bar.armed = true;
        var first = bytes("\033[1");
        IncusApi.relayInput(first, first.length, parser, bar, shell);
        var second = bytes("3~");
        IncusApi.relayInput(second, second.length, parser, bar, shell);
        assertArrayEquals(bytes("\033[13~"), shell.received.toByteArray());
    }

    @Test
    void aShiftedKeyTheClosingMenuTookIsTheShellsWithItsRelease() throws Exception {
        // Shift+v: the menu is given V, but the press and the release are for v.
        var runs = new java.util.concurrent.atomic.AtomicInteger();
        var bar = new ClosingMidRead(runs);
        var parser = IncusApi.inputParserFor(bar);
        var shell = new Shell();
        IncusApi.relayInput(F12, F12.length, parser, bar, shell);
        bar.armed = true;
        var press = bytes("\033[118:86;2u");
        IncusApi.relayInput(press, press.length, parser, bar, shell);
        var release = bytes("\033[118:86;2:3u");
        IncusApi.relayInput(release, release.length, parser, bar, shell);
        assertArrayEquals(bytes("\033[118:86;2u\033[118:86;2:3u"), shell.received.toByteArray());
        assertEquals(0, runs.get());
    }

    @Test
    void aSequenceBegunBeforeAShrinkClosedTheMenuReachesTheShellWhole() throws Exception {
        // The shrink lands between reads: an arrow key's SS3 (ESC O A) and a CSI (ESC [13~) split
        // across them reach the shell as typed.
        for (var parts : List.of(new String[] {"\033O", "A"}, new String[] {"\033[1", "3~"})) {
            var bar = bar(List.of(action()));
            var parser = IncusApi.inputParserFor(bar);
            var shell = new Shell();
            IncusApi.relayInput(F12, F12.length, parser, bar, shell);
            var first = bytes(parts[0]);
            IncusApi.relayInput(first, first.length, parser, bar, shell);
            bar.resize(80, 2);
            var second = bytes(parts[1]);
            IncusApi.relayInput(second, second.length, parser, bar, shell);
            assertArrayEquals(bytes(parts[0] + parts[1]), shell.received.toByteArray(), parts[0].substring(1));
        }
    }
}
