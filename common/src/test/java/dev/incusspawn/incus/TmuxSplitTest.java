package dev.incusspawn.incus;

import dev.incusspawn.util.Subprocess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TmuxSplitTest {

    @Test
    void theSplitIsOfTheSessionsOwnPaneAndRunsAPlainShellWithoutThePersonsShell() {
        assertEquals(List.of("tmux", "split-window", "-t", "%3", "sh", "-c", TmuxSplit.PANE_SCRIPT, "/usr/bin/isx", "dev-1"),
                TmuxSplit.command("/usr/bin/isx", "dev-1", "%3"));
        // Without TMUX_PANE, tmux splits the active pane: the one the person pressed the key in
        assertEquals(List.of("tmux", "split-window", "sh", "-c", TmuxSplit.PANE_SCRIPT, "/usr/bin/isx", "dev-1"),
                TmuxSplit.command("/usr/bin/isx", "dev-1", null));
    }

    @Test
    void thePaneRunsIsxShellWithNoSessionWhateverItsPathHolds(@TempDir Path dir) throws Exception {
        var args = dir.resolve("args");
        var isx = fakeIsx(dir.resolve("a dir with 'quotes' and spaces"), "printf '%s\\n' \"$@\" > " + args + "; exit 0");
        var exited = runPane(isx, "");
        assertEquals(0, exited.code());
        assertEquals(List.of("shell", "dev-1", "--no-attach"), Files.readAllLines(args));
        assertTrue(exited.out().stdout().forParsing().isEmpty(), "a shell that ended closes the pane at once: " + exited.out().stdout().forParsing());
    }

    @Test
    void anIsxThatFailedKeepsThePaneOpenUntilEnter(@TempDir Path dir) throws Exception {
        var isx = fakeIsx(dir, "echo 'Error: no such instance' >&2; exit 1");
        var exited = runPane(isx, "\n");
        assertTrue(exited.out().stdout().forParsing().contains("Press Enter to close this pane."), exited.out().stdout().forParsing());
    }

    @Test
    void whatTmuxSaidWhenItDidNotSplitIsTheReason() {
        assertEquals("tmux did not split the pane: no space for new pane",
                TmuxSplit.run(List.of("sh", "-c", "echo 'no space for new pane' >&2; exit 1")));
        assertNull(TmuxSplit.run(List.of("true")));
        assertEquals("tmux could not be run", TmuxSplit.run(List.of("/nonexistent/tmux", "split-window")));
    }

    private static Path fakeIsx(Path dir, String body) throws Exception {
        Files.createDirectories(dir);
        var isx = dir.resolve("isx");
        Files.writeString(isx, "#!/bin/sh\n" + body + "\n");
        Files.setPosixFilePermissions(isx, PosixFilePermissions.fromString("rwx------"));
        return isx;
    }

    /** The pane's command, as tmux would run it, without tmux. */
    private static Subprocess.Outcome.Exited runPane(Path isx, String input) {
        var command = TmuxSplit.command(isx.toString(), "dev-1", null);
        return Subprocess.command(command.subList(2, command.size())).timeout(Duration.ofSeconds(10))
                .input(input.getBytes(java.nio.charset.StandardCharsets.UTF_8)).capture(4096, 4096).run().orThrow(IllegalStateException::new);
    }
}
