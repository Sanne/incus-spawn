package dev.incusspawn.command;

import dev.incusspawn.util.TerminalText;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Subprocess;
import org.aesh.command.CommandResult;

import java.util.List;

/** Follows a log on the terminal for the commands that show one: {@code isx proxy logs}, {@code isx vm console}. */
final class LogFollower {

    private LogFollower() {}

    /**
     * Runs {@code command} ({@code tail -f}, {@code journalctl -f}) on the terminal until it ends;
     * the command's result from how it ended ({@link #followed}). {@code failure} heads the error
     * when it cannot start at all.
     */
    static CommandResult follow(List<String> command, String failure) {
        // The follower inherits the terminal: only the CLI runs this, and nothing else prints meanwhile
        var outcome = Subprocess.interactive(command)
                .unbounded("follows the log until the person stops it").wholeTerminal().run();
        return switch (outcome) {
            case Subprocess.Outcome.Exited exited -> CommandResult.valueOf(followed(exited.code()));
            case Subprocess.Outcome.FailedToStart f -> {
                BuildOutput.error(TerminalText.format("%s: %s", TerminalText.lines(failure), TerminalText.line(f.cause().getMessage())));
                yield CommandResult.valueOf(1);
            }
            // Nothing cancels or interrupts this thread; were it, the log was shown until then, and
            // the follower, stopped, does not go on writing to the terminal under whatever runs next
            case Subprocess.Outcome.TimedOut t -> CommandResult.SUCCESS;
            case Subprocess.Outcome.Cancelled c -> CommandResult.SUCCESS;
            case Subprocess.Outcome.Interrupted i -> CommandResult.SUCCESS;
        };
    }

    /**
     * The exit code of following a log, from the follower's: one ended by a signal (above 128)
     * was stopped by whoever read it, as {@code isx proxy logs | head} sends {@code tail}
     * SIGPIPE, so that is a success; one that exited by itself could not read the log, and has
     * said why.
     */
    static int followed(int exitCode) {
        return exitCode == 0 || exitCode > 128 ? 0 : 1;
    }
}
