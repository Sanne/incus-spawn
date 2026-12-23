package dev.incusspawn.command;

import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.util.Subprocess;
import dev.incusspawn.util.SudoPrompt;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A live step around one of init's captured sudo commands keeps its line when sudo does not ask,
 * so the step shows one line for its outcome, not a stale {@code … label} above its mark (#2595).
 * No host command starts: the runner is replaced.
 */
@ExtendWith(IsolatedHome.class)
class InitSudoPromptTest {

    private SudoPrompt.Runner previous;
    private final List<String> ran = new ArrayList<>();

    @AfterEach
    void restore() {
        if (previous != null) SudoPrompt.replaceRunner(previous);
    }

    private void sudoAsks(boolean asks) {
        previous = SudoPrompt.replaceRunner((command, setup, cLocale, merged) -> {
            ran.add(String.join(" ", command));
            return asks && command.contains("-n")
                    ? new SudoPrompt.Ran(1, "sudo: a password is required\n") : new SudoPrompt.Ran(0, "");
        });
    }

    @Test
    void aQuietSudoThatDoesNotAskLeavesTheLineLive() {
        sudoAsks(false);
        var init = new InitCommand();
        var out = RecordingOutput.during(() -> assertEquals(0, init.runHostQuiet("sudo", "true")));
        assertTrue(out.events(RecordingOutput.Kind.RELEASE_TERMINAL).isEmpty(), out.events().toString());
        assertEquals(List.of("sudo -n true"), ran);
    }

    @Test
    void aQuietSudoThatAsksFreezesTheLineFirst() {
        sudoAsks(true);
        var init = new InitCommand();
        var out = RecordingOutput.during(() -> assertEquals(0, init.runHostQuiet("sudo", "true")));
        assertEquals(List.of("sudo -n true", "sudo true"), ran);
        assertEquals(1, out.events(RecordingOutput.Kind.RELEASE_TERMINAL).size());
    }

    /**
     * Outside the first run too, a host command's output is captured, so a sudo whose credentials
     * are cached runs once and the live step around it keeps its line, as {@code Starting Incus} does.
     */
    @Test
    void runHostOutsideTheFirstRunLeavesTheLineLive() {
        sudoAsks(false);
        var out = RecordingOutput.during(() -> assertEquals(0, InitCommand.runHost("sudo", "true")));
        assertTrue(out.events(RecordingOutput.Kind.RELEASE_TERMINAL).isEmpty(), out.events().toString());
        assertEquals(List.of("sudo -n true"), ran);
    }

    @Test
    void runHostOutsideTheFirstRunFreezesTheLineWhenSudoAsks() {
        sudoAsks(true);
        var out = RecordingOutput.during(() -> assertEquals(0, InitCommand.runHost("sudo", "true")));
        assertEquals(List.of("sudo -n true", "sudo true"), ran);
        assertEquals(1, out.events(RecordingOutput.Kind.RELEASE_TERMINAL).size());
    }

    /** The CoW pool's create keeps the line live when its sudo does not ask, and still returns stderr to word a failure. */
    @Test
    void thePoolCreateLeavesTheLineLive() {
        previous = SudoPrompt.replaceRunner((command, setup, cLocale, merged) -> {
            ran.add(String.join(" ", command));
            return new SudoPrompt.Ran(1, "", "Error: loop device missing\n");
        });
        var attempt = new CowPoolBacking.Attempt[1];
        var out = RecordingOutput.during(() -> attempt[0] = CowPoolBacking.runCapturingStderr(CowPoolBacking.subvolumeCommand()));
        assertTrue(out.events(RecordingOutput.Kind.RELEASE_TERMINAL).isEmpty(), out.events().toString());
        assertEquals(1, ran.size(), ran.toString());
        assertTrue(ran.getFirst().startsWith("sudo -n incus storage create"), ran.toString());
        assertEquals(1, attempt[0].exitCode());
        assertEquals("Error: loop device missing\n", attempt[0].stderr().forParsing());
    }

    /**
     * Which input and limit a command's stages choose, recorded rather than started: each call
     * names itself.
     */
    private static final class RecordingStages implements Subprocess.LimitStage, Subprocess.InputStage {
        final List<String> chosen = new ArrayList<>();

        @Override
        public Subprocess.InputStage timeout(Duration limit) {
            chosen.add("timeout " + limit);
            return this;
        }

        @Override
        public Subprocess.InputStage untilCancelled(Subprocess.CancelSource source) {
            chosen.add("untilCancelled");
            return this;
        }

        @Override
        public Subprocess.InputStage unbounded(String why) {
            chosen.add("unbounded");
            return this;
        }

        @Override
        public Subprocess.OutputStage noInput() {
            chosen.add("noInput");
            return null;
        }

        @Override
        public Subprocess.OutputStage input(byte[] bytes) {
            chosen.add("input");
            return null;
        }

        @Override
        public Subprocess.OutputStage input(java.nio.file.Path file) {
            chosen.add("input file");
            return null;
        }
    }

    /** Runs {@code run} with a runner that records each command's stages, and returns what they chose. */
    private List<String> stagesOf(Runnable run) {
        var stages = new RecordingStages();
        previous = SudoPrompt.replaceRunner((command, chosen, cLocale, merged) -> {
            chosen.choose(stages);
            return new SudoPrompt.Ran(0, "");
        });
        run.run();
        return stages.chosen;
    }

    /**
     * A quiet command's output is captured, so a question of its own would wait unseen: it reads
     * no input, and stops at the limit that leaves room for sudo's own prompts on the tty.
     */
    @Test
    void aQuietCommandReadsNoInputWithinItsLimit() {
        var chosen = stagesOf(() -> new InitCommand().runHostQuiet("firewall-cmd", "--reload"));
        assertEquals(List.of("timeout " + SudoPrompt.ANSWERED, "noInput"), chosen);
    }

    /** A package install runs as long as it takes, and never reads the terminal behind its spinner. */
    @Test
    void runHostReadsNoInputAndHasNoLimit() {
        var chosen = stagesOf(() -> InitCommand.runHost("dnf", "install", "-y", "incus"));
        assertEquals(List.of("unbounded", "noInput"), chosen);
    }
}
