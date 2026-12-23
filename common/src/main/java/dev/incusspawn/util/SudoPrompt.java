package dev.incusspawn.util;

import dev.incusspawn.config.Printed;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * Runs a host command whose output isx captures, freezing a live step's line only when its sudo
 * asks for a password (#2595).
 * <p>
 * A live step's line is redrawn in place, so before a sudo that asks, the line is frozen
 * ({@link BuildOutput#releaseTerminal}) and the prompt is not drawn over. A frozen line stays as it
 * was and the step's mark comes on a new line, so freezing for a sudo that asks nothing leaves a
 * stale {@code … label} above it. A sudo is therefore first run so that it cannot ask
 * ({@code sudo -n}); only when sudo itself says a password is required is the line frozen and the
 * command run again, free to ask on the terminal. Asking the command itself, not
 * {@code sudo -n true}, leaves no case where the two disagree, such as a sudoers rule for one
 * command or a credential that expires in between.
 * <p>
 * The {@code sudo -n} run is in the C locale, since sudo translates "a password is required"; a
 * command that runs then prints its own messages in it too.
 * <p>
 * It is only for a command whose output isx captures: a child that writes to the terminal itself
 * needs the line frozen whatever sudo does.
 */
public final class SudoPrompt {

    private SudoPrompt() {}

    /**
     * How a command ended: its exit code, what it printed on stdout (and stderr, when merged), and
     * what it printed on stderr when that was kept apart.
     */
    public record Ran(int exit, Printed output, Printed errors) {
        public Ran(int exit, String output, String errors) {
            this(exit, Printed.of(output), Printed.of(errors));
        }

        public Ran(int exit, String output) {
            this(exit, output, "");
        }
    }

    /** Starts one command and waits for it, its stderr merged into stdout or kept apart, and captured. */
    @FunctionalInterface
    public interface Runner {
        Ran run(List<String> command, Stages stages, boolean cLocale, boolean merged)
                throws IOException, InterruptedException;
    }

    /**
     * The caller's choice of when the command is stopped and what it reads, {@link Subprocess}'s first
     * two stages; {@link SudoPrompt} chooses where its output goes.
     */
    @FunctionalInterface
    public interface Stages {
        Subprocess.OutputStage choose(Subprocess.LimitStage command);
    }

    /**
     * A time limit for a short command that sudo may first ask a password for. By default sudo
     * asks up to three times ({@code passwd_tries}) and waits five minutes for each answer
     * ({@code passwd_timeout}), and the limit covers the whole run that asks, so it is past
     * those fifteen minutes: a person who mistypes and steps away is not cut off mid-prompt.
     * A sudoers that raises either default can still be.
     */
    public static final Duration ANSWERED = Duration.ofMinutes(20);

    /** {@link #ANSWERED}, with no input: what a short command under sudo takes. */
    public static final Stages SHORT = command -> command.timeout(ANSWERED).noInput();

    /** How much of a run's merged output is kept: its tail, which says why it failed. */
    static final int RUN_OUTPUT = 64 * 1024;

    /** The most a read takes in: a read is written back, so more than this is refused, never cut. */
    static final int READ_OUTPUT = 4 * 1024 * 1024;

    /** How much of a read's stderr is kept. */
    static final int READ_ERRORS = 64 * 1024;

    private static volatile Runner runner = SudoPrompt::start;

    /**
     * Runs {@code command}, stopped and fed as {@code stages} chooses, with its output merged
     * and captured, its last {@link #RUN_OUTPUT} bytes kept. A sudo runs first under
     * {@code sudo -n}, and again with the terminal released only when that one could not ask
     * for the password.
     */
    public static Ran run(Stages stages, String... command) throws IOException, InterruptedException {
        return run(stages, true, command);
    }

    /**
     * {@link #run}, with stderr kept apart in {@link Ran#errors}, for a command whose stdout is
     * content isx reads, such as a file it writes back: a sudo warning must not become part of it.
     * Stdout over {@link #READ_OUTPUT} bytes is an {@link IOException}, never a part of it.
     */
    public static Ran read(Stages stages, String... command) throws IOException, InterruptedException {
        return run(stages, false, command);
    }

    private static Ran run(Stages stages, boolean merged, String... command)
            throws IOException, InterruptedException {
        Privilege.check(command);
        var asGiven = List.of(command);
        if (asGiven.isEmpty() || !asGiven.getFirst().equals("sudo")) return runner.run(asGiven, stages, false, merged);
        var unasked = new ArrayList<>(asGiven);
        unasked.add(1, "-n");
        var first = runner.run(unasked, stages, true, merged);
        // Succeeded, or ran and failed: running it again would only fail again
        if (first.exit() == 0 || !needsPassword(first.output().forParsing() + "\n" + first.errors().forParsing())) return first;
        BuildOutput.releaseTerminal();
        return runner.run(asGiven, stages, false, merged);
    }

    /**
     * Whether what {@code sudo -n} printed, in the C locale, says that it would have had to ask:
     * a line of sudo's own, in sudo's words or sudo-rs's (Ubuntu's sudo since 25.10), so a command
     * that ran and printed the phrase itself is not run a second time.
     */
    public static boolean needsPassword(String said) {
        return said.lines().map(String::strip).anyMatch(line -> line.startsWith("sudo")
                && (line.contains("a password is required") || line.contains("interactive authentication is required")));
    }

    /** Swaps in a test double for starting the commands, returning the one it replaced. */
    public static Runner replaceRunner(Runner replacement) {
        var previous = runner;
        runner = replacement;
        return previous;
    }

    /**
     * Runs it through {@link Subprocess}, so it stops at the caller's limit with every process it
     * started. A command that did not run to its end is an {@link IOException}, and an interrupt an
     * {@link InterruptedException}, as before it went through {@link Subprocess}.
     */
    private static Ran start(List<String> command, Stages stages, boolean cLocale, boolean merged)
            throws IOException, InterruptedException {
        var output = stages.choose(Subprocess.command(command));
        var ready = merged ? output.merged(RUN_OUTPUT) : output.capture(READ_OUTPUT, READ_ERRORS);
        if (cLocale) ready.env("LC_ALL", "C");
        var name = RootFile.shown(command.toArray(String[]::new));
        return switch (ready.run()) {
            case Subprocess.Outcome.Exited exited -> {
                var out = exited.out();
                if (!merged && out.stdoutBytes() > READ_OUTPUT) {
                    throw new IOException(name + " printed " + out.stdoutBytes() + " bytes, more than the "
                            + READ_OUTPUT + " a read takes in");
                }
                yield new Ran(exited.code(), out.stdout(), out.stderr());
            }
            case Subprocess.Outcome.Interrupted interrupted -> {
                Thread.interrupted(); // the exception says it now, and whoever catches it sets the flag again
                throw new InterruptedException(name + " was interrupted");
            }
            case Subprocess.Outcome.TimedOut timedOut ->
                    throw new IOException(name + " did not finish within " + wordedLimit(timedOut.after()));
            case Subprocess.Outcome.Cancelled cancelled -> throw new IOException(name + " was cancelled");
            case Subprocess.Outcome.FailedToStart failed -> throw failed.cause();
        };
    }

    /** A limit as a person reads it: whole minutes in minutes, else seconds, else milliseconds. */
    static String wordedLimit(Duration limit) {
        if (limit.toSeconds() >= 60 && limit.toSecondsPart() == 0 && limit.toMillisPart() == 0) {
            var minutes = limit.toMinutes();
            return minutes + (minutes == 1 ? " minute" : " minutes");
        }
        if (limit.toSeconds() > 0) return limit.toSeconds() + " seconds";
        return limit.toMillis() + " milliseconds";
    }
}
