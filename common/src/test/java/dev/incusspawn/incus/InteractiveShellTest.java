package dev.incusspawn.incus;

import dev.incusspawn.lifecycle.TempHome;
import dev.incusspawn.tool.GeminiSetup;
import dev.incusspawn.tool.ShellMenu;
import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.util.RecordingOutput.Event;
import dev.incusspawn.util.RecordingOutput.Kind;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class InteractiveShellTest {

    @TempDir
    Path bin;

    @Test
    void aTerminalThatTakesNoCursorMovesGetsNoStatusBar() {
        // Its scroll region and cursor moves would reach a dumb terminal as raw bytes.
        assertNull(InteractiveShell.statusBar("dev-1", "dumb", dev.incusspawn.tool.ShellMenu.NONE));
        assertNull(InteractiveShell.statusBar("dev-1", "", dev.incusspawn.tool.ShellMenu.NONE));
        assertNull(InteractiveShell.statusBar("dev-1", null, dev.incusspawn.tool.ShellMenu.NONE));
        assertNotNull(InteractiveShell.statusBar("dev-1", "xterm-256color", dev.incusspawn.tool.ShellMenu.NONE));
    }

    @Test
    void aHostCommandsWarningIsNotPartOfWhatItPrinted() {
        // infocmp -x warns on stderr; merged into its stdout, the warning reached the guest's tic as terminfo source
        assertEquals("tmux-direct|tmux with direct colors,",
                InteractiveShell.capture("sh", "-c", "echo 'warning: unknown capability' >&2; echo 'tmux-direct|tmux with direct colors,'"));
        assertNull(Terminfo.fromHost("xterm-256color").join(), "a stock term needs no terminfo from the host");
    }

    @Test
    void geminiActionPreservesTheLegacyLoginGuardWhenZmxExecutesIt() throws Exception {
        var binary = bin.resolve("gemini");
        Files.writeString(binary, "#!/bin/sh\necho 'Gemini binary launched'\nexit 42\n");
        assertTrue(binary.toFile().setExecutable(true));

        var action = new GeminiSetup().actions().getFirst().getCommand();
        // An old guest's login profile exports this guard. Like zmx, exec launches
        // the supplied executable directly instead of resolving shell functions.
        var script = """
                export PATH="$1:$PATH"
                gemini() {
                    echo 'Gemini login through isx is not supported yet' >&2
                    return 1
                }
                export -f gemini
                exec %s
                """.formatted(InteractiveShell.zmxCommand(action));
        var builder = new ProcessBuilder("bash", "--noprofile", "--norc", "-c", script,
                "bash", bin.toString()).redirectErrorStream(true);
        var path = builder.environment().get("PATH");
        builder.environment().clear();
        builder.environment().put("PATH", path);
        var process = builder.start();
        try {
            assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Gemini action did not exit");
            var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            assertEquals(1, process.exitValue(), output);
            assertTrue(output.contains("Gemini login through isx is not supported yet"), output);
            assertFalse(output.contains("Gemini binary launched"), output);
        } finally {
            process.destroyForcibly();
        }
    }

    /**
     * The session sets the terminal's title through the bound output, and resets it however the
     * session ends (#1703): here a daemon that serves no exec, so the session fails at once.
     */
    @Test
    // An empty home: the status bar's feature is off, as on a fresh host
    @ExtendWith(TempHome.class)
    void theTitleIsSetAndResetThroughTheBoundOutput() {
        var daemon = new FakeIncusDaemon().container("dev", Map.of());
        var prep = IncusClient.ShellPrep.fromPrefetched(null, null, null, null, true, null);
        var said = RecordingOutput.during(() -> assertThrows(RuntimeException.class,
                () -> new InteractiveShell(daemon.client()).session("dev", "agentuser", prep, ShellMenu.NONE, false, null)));
        assertEquals(List.of(new Event(Kind.PUSH_WINDOW_TITLE, "isx:dev"), new Event(Kind.POP_WINDOW_TITLE, null)),
                said.events());
    }

    /** A terminfo propagation that fails still leaves the terminal's title as it found it. */
    @Test
    @ExtendWith(TempHome.class)
    void aFailedTerminfoPropagationStillResetsTheTitle() {
        var daemon = new FakeIncusDaemon().container("dev", Map.of());
        var prep = IncusClient.ShellPrep.fromPrefetched(null, null, null, null, false, null);
        var term = "isx-test-fail-title-" + System.nanoTime();
        Terminfo.answer(term, t -> new Terminfo.Entry("source"));
        var said = RecordingOutput.during(() -> assertThrows(RuntimeException.class,
                () -> new InteractiveShell(daemon.client()).session("dev", "agentuser", prep, ShellMenu.NONE, false, term)));
        assertEquals(List.of(new Event(Kind.PUSH_WINDOW_TITLE, "isx:dev"), new Event(Kind.POP_WINDOW_TITLE, null)),
                said.events());
    }

    /**
     * An agent whose instance another isx destroys is cut off on its full screen with the mouse
     * reporting (#3599): the terminal is put back once the session is over, and not when the
     * connection only dropped, since the agent then goes on.
     */
    @Test
    void anAgentCutOffLeavesTheTerminalAsItWasOnceNoReconnectFollows() {
        var terminal = new ByteArrayOutputStream();
        var bar = new ShellStatusBar("dev", terminal);
        var lost = new ArrayDeque<>(List.of(true, false));
        var atReconnect = new ArrayList<String>();
        RecordingOutput.during(() -> InteractiveShell.reconnecting(bar, () -> {
            bar.setup(80, 24, true);
            // The reattach redraws without setting its modes again
            var drawn = (lost.size() == 2 ? "\033[?1049h\033[?1000;1006h" : "") + "agent";
            try {
                bar.writeOutput(drawn.getBytes(StandardCharsets.US_ASCII), 0, drawn.length(), answer -> { });
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            bar.cleanup();
            return lost.pop();
        }, millis -> atReconnect.add(terminal.toString(StandardCharsets.US_ASCII)), () -> 0L));
        assertEquals(1, atReconnect.size());
        assertFalse(atReconnect.get(0).contains("\033[?1049l"), atReconnect.get(0));
        var all = terminal.toString(StandardCharsets.US_ASCII);
        assertTrue(all.endsWith(ShellStatusBar.RESET_MODES_SAVED_SCREEN + "\r\n\033[J"), all);
    }

    /**
     * Ctrl-C while isx waits to reconnect ends it by a signal, which runs no {@code finally}: the
     * terminal is put back all the same. In a child JVM, since a signal ends the whole of it.
     */
    @Test
    @Timeout(60)
    void aSignalWhileWaitingToReconnectPutsTheTerminalBack() throws Exception {
        var java = ProcessHandle.current().info().command().orElseThrow();
        var process = new ProcessBuilder(java, "-cp", System.getProperty("java.class.path"), WaitsToReconnect.class.getName())
                .redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try {
            var said = new StringBuilder();
            int b;
            while (said.indexOf(WaitsToReconnect.WAITING) < 0 && (b = process.getInputStream().read()) >= 0) said.append((char) b);
            assertTrue(said.toString().endsWith(WaitsToReconnect.WAITING), said.toString());
            assertFalse(said.toString().contains("\033[?1049l"), said.toString());
            // Not process.destroy(), which closes the output read next
            process.toHandle().destroy();
            assertEquals(ShellStatusBar.RESET_MODES_SAVED_SCREEN + "\r\n\033[J",
                    new String(process.getInputStream().readAllBytes(), StandardCharsets.US_ASCII));
        } finally {
            process.destroyForcibly();
        }
    }

    /** A shell whose program is on its full screen when the connection drops, then waits to reconnect. */
    static final class WaitsToReconnect {
        static final String WAITING = "waiting to reconnect";

        public static void main(String[] args) {
            var terminal = new java.io.FileOutputStream(java.io.FileDescriptor.out);
            var bar = new ShellStatusBar("dev", terminal);
            InteractiveShell.reconnecting(bar, () -> {
                bar.setup(80, 24, true);
                var drawn = "\033[?1049h\033[?1000;1006hagent".getBytes(StandardCharsets.US_ASCII);
                try {
                    bar.writeOutput(drawn, 0, drawn.length, answer -> { });
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
                bar.cleanup();
                return true;
            }, millis -> {
                try {
                    terminal.write(WAITING.getBytes(StandardCharsets.US_ASCII));
                    System.in.transferTo(java.io.OutputStream.nullOutputStream()); // until the test, which holds its input, is gone
                } catch (IOException e) {
                    throw new IllegalStateException(e);
                }
                return false;
            }, () -> 0L);
        }
    }

    /**
     * A session that ran and then dropped is a loss of its own: each is a warning and waits the
     * first delay again, never a later retry of the one before (a second drop read "attempt 2",
     * and enough of them would overflow the delay).
     */
    @Test
    void eachDropOfASessionThatRanIsANewLoss() {
        var lost = new ArrayDeque<>(List.of(true, true, true, false));
        var now = new long[1];
        var delays = new ArrayList<Long>();
        var said = RecordingOutput.during(() -> InteractiveShell.reconnecting(null, () -> {
            now[0] += 60_000; // a minute of work in the shell
            return lost.pop();
        }, delays::add, () -> now[0]));
        assertEquals(List.of(1000L, 1000L, 1000L), delays);
        assertEquals(List.of(Kind.WARN, Kind.WARN, Kind.WARN), said.events().stream().map(Event::kind).toList());
    }

    /**
     * A connection that comes back and drops at once is a reconnect that did not hold: a note,
     * a growing wait, and given up after the last attempt rather than retried every second forever.
     */
    @Test
    void aConnectionThatDropsAsSoonAsItComesBackIsGivenUp() {
        var delays = new ArrayList<Long>();
        var said = RecordingOutput.during(() -> assertThrows(IncusException.class,
                () -> InteractiveShell.reconnecting(null, () -> true, delays::add, () -> 0L)));
        assertEquals(List.of(1000L, 2000L, 4000L, 8000L, 10_000L, 10_000L, 10_000L, 10_000L, 10_000L, 10_000L), delays);
        assertEquals(new Event(Kind.WARN, "The connection to the instance dropped. Reconnecting."), said.events().getFirst());
        assertEquals(new Event(Kind.NOTE, "Reconnecting, attempt 10 of 10"), said.events().getLast());
    }

    /** A connection that fails to come back is retried with a growing wait, as notes, then given up. */
    @Test
    void failedReconnectsAreNotesUntilTheLastAttempt() {
        var delays = new ArrayList<Long>();
        var failure = new IncusException("reconnect failed", new IOException("connection refused"));
        var said = RecordingOutput.during(() -> assertSame(failure, assertThrows(IncusException.class,
                () -> InteractiveShell.reconnecting(null, () -> { throw failure; }, delays::add, () -> 0L))));
        assertEquals(List.of(1000L, 2000L, 4000L, 8000L, 10_000L, 10_000L, 10_000L, 10_000L, 10_000L, 10_000L), delays);
        var events = said.events();
        assertEquals(new Event(Kind.WARN, "The connection to the instance dropped. Reconnecting."), events.getFirst());
        assertEquals(new Event(Kind.NOTE, "Reconnecting, attempt 10 of 10"), events.getLast());
        assertEquals(10, events.size());
    }

    /** #2569: actions and shell commands clear the visible display; plain shells leave it alone. */
    @Test
    void onlyActionAndCommandSessionsClearTheScreen() {
        var plain = IncusClient.ShellPrep.fromPrefetched(null, null, null, null, true, "tpl-agent");
        assertFalse(InteractiveShell.clearsScreen(plain, false));
        assertTrue(InteractiveShell.clearsScreen(plain.withActionCommand("claude"), false));
        assertTrue(InteractiveShell.clearsScreen(plain.withCommandOnly("claude --resume id"), false));
        var shellCmd = IncusClient.ShellPrep.fromPrefetched(null, "claude", null, null, true, "tpl-agent");
        assertTrue(InteractiveShell.clearsScreen(shellCmd, false));
    }

    /**
     * #3319: zmx's attach erases the screen, so a shell it attaches starts on one isx cleared,
     * which scrolls what the branch printed into the scrollback first. tmux keeps the screen.
     */
    @Test
    void aShellThatZmxAttachesClearsTheScreen() {
        var zmx = new IncusClient.ShellPrep(null, null, false, true, null, true, "tpl");
        assertTrue(InteractiveShell.clearsScreen(zmx, false));
        assertFalse(InteractiveShell.clearsScreen(zmx, true), "in host tmux the default session is skipped");
        assertFalse(InteractiveShell.clearsScreen(zmx.withSession(ShellSession.NONE), false));
        assertTrue(InteractiveShell.clearsScreen(zmx.withSession(ShellSession.NEW), true));
        var tmux = new IncusClient.ShellPrep(null, null, true, true, null, true, "tpl");
        assertFalse(InteractiveShell.clearsScreen(tmux, false));
        assertFalse(InteractiveShell.clearsScreen(tmux.withSession(ShellSession.named("work")), false));
        var neither = new IncusClient.ShellPrep(null, null, false, false, null, true, "tpl");
        assertFalse(InteractiveShell.clearsScreen(neither.withSession(ShellSession.named("work")), false),
                "a guest not known to have zmx keeps the screen");
    }

    @Test
    void aTerminfoCheckThatNeverEndsIsKilledAndTheShellGoesOn() {
        // Root in the guest can block what isx runs there: the shell opens without the entry
        var daemon = new FakeIncusDaemon().container("box", Map.of()).execHangs("infocmp");
        var term = "isx-test-hang-" + System.nanoTime();
        Terminfo.answer(term, t -> new Terminfo.Entry("source"));

        assertTimeoutPreemptively(java.time.Duration.ofSeconds(30), () -> InteractiveShell.propagateTerminfo(
                daemon.clientWithBoundedExecsCappedAt(java.time.Duration.ofMillis(300)), "box", term));

        assertEquals(1, daemon.killedExecs(), "the guest's command is killed, never left running");
        assertEquals(1, daemon.execs().size(), "and nothing is installed after it");
    }
}
