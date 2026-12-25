package dev.incusspawn.lifecycle;

import dev.incusspawn.util.Subprocess;

import java.time.Duration;
import java.util.List;

/** {@link HostCommands#SYSTEM}: the commands run on the real host. */
class SystemHostCommands implements HostCommands {

    /**
     * The most of a command's output kept, stdout and stderr together: room for a JSON listing of
     * thousands of herdr machines or Rex hosts. Output past it is a failure, never a cut listing.
     */
    static final int OUTPUT_LIMIT = 1024 * 1024;

    @Override
    public boolean onPath(String command) {
        return dev.incusspawn.util.HostPath.isOnPath(command);
    }

    @Override
    public boolean executable(java.nio.file.Path file) {
        return java.nio.file.Files.isRegularFile(file) && java.nio.file.Files.isExecutable(file);
    }

    @Override
    public Result run(Duration timeout, List<String> command, java.nio.file.Path directory) {
        var ready = Subprocess.command(command).timeout(timeout).noInput().merged(OUTPUT_LIMIT)
                .env(dev.incusspawn.ssh.SshKeyManager.NO_START_ENV, "1");
        if (directory != null) ready = ready.directory(directory);
        return switch (ready.run()) {
            // Only the tail of a longer output is kept, which no caller can parse as a listing; a failure keeps its code and tail,
            // without what the cut fell in, since Result.lastLine() scrubs it
            case Subprocess.Outcome.Exited e when e.code() == 0 && e.out().truncated() ->
                    new Result(-1, "printed more than " + OUTPUT_LIMIT + " bytes, more than isx reads");
            case Subprocess.Outcome.Exited e -> new Result(e.code(), e.out().stdout().toScrub());
            // What it said before it hung says why, often: its last line, read before the stop began,
            // or the one before when the stop may have cut that (Printed.unfinished)
            case Subprocess.Outcome.TimedOut t -> {
                // Taken from the scrubbed whole: the last line of a key alone has no shape left to redact
                var last = t.partial().stdout().scrubbed().lastFilledLine();
                var said = last.isBlank() ? "" : last.text() + "\n";
                yield new Result(-1, said + "timed out after " + (timeout.toSeconds() > 0
                        ? timeout.toSeconds() + " seconds" : timeout.toMillis() + " milliseconds"));
            }
            // Its caller stops waiting: so does the command, with whatever it started
            case Subprocess.Outcome.Interrupted i -> new Result(-1, "interrupted");
            case Subprocess.Outcome.Cancelled c -> new Result(-1, "cancelled");
            case Subprocess.Outcome.FailedToStart f -> new Result(-1, f.cause().getMessage());
        };
    }
}
