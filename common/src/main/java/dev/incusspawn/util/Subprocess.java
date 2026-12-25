package dev.incusspawn.util;

import dev.incusspawn.config.Printed;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Runs a host process and waits for it, with the choices that keep it from outliving the call made
 * in the code rather than by habit (#2796, design/host-processes.md "Host processes go through
 * Subprocess").
 * <p>
 * The builder is staged: when the process stops, what it reads and where its output goes are each a
 * stage, and {@link Ready#run} exists only once all three are chosen, so leaving one out does not
 * compile. What it ends in is a sealed {@link Outcome}: an exit code exists only on {@link Exited},
 * and every other case says why there is none. Whatever case other than {@link Outcome.Exited} it
 * returns, the process and every process it started that is still its descendant have been stopped
 * through {@link OwnSession#stop}, the tree-kill isx shares. A child left running in the background
 * by a process that exited by itself is no longer its descendant, and is not stopped.
 * <pre>{@code
 * var outcome = Subprocess.command(List.of("bash", "-c", script))
 *         .timeout(Duration.ofSeconds(30))
 *         .noInput()
 *         .capture(64 * 1024, 64 * 1024)
 *         .run();
 * }</pre>
 * Two other entry points start the processes {@link #command} does not: {@link #interactive} hands a
 * child the terminal, and {@link #launch} starts one that runs beside isx rather than inside a call,
 * stopped when its {@link Running} handle closes unless it was {@linkplain Running#detach detached}.
 * {@code SubprocessGateTest} keeps new code from starting a process any other way.
 */
public final class Subprocess {

    /** How long the output is still read after the process is gone, for what a daemon it left holds open. */
    static final Duration DRAIN = Duration.ofSeconds(2);
    /** The longest {@link Ready#run} goes on once the process is to be stopped: the tree's stop, then the drain. */
    static final Duration STOPPED_WITHIN = OwnSession.STOP_BOUND.plus(DRAIN);
    /** {@link #probe}'s time limit. */
    static final Duration PROBE_LIMIT = Duration.ofSeconds(5);
    /** {@link #probe}'s output limit. */
    static final int PROBE_OUTPUT = 64 * 1024;

    private Subprocess() {}

    /** Something that runs an action once the call it belongs to is cancelled, at once if it already was. */
    @FunctionalInterface
    public interface CancelSource {
        void onCancel(Runnable action);
    }

    /** The first stage: when the process is stopped if it has not ended by itself. */
    public interface LimitStage {
        /** Stopped once {@code limit} has passed. */
        InputStage timeout(Duration limit);

        /** Stopped only when {@code source} cancels the call, or the waiting thread is interrupted. */
        InputStage untilCancelled(CancelSource source);

        /** Waited on for as long as it runs; {@code why} says why no limit is right, for the review that reads it. */
        InputStage unbounded(String why);
    }

    /** The second stage: what the process reads. */
    public interface InputStage {
        /** Reads end of file at once. */
        OutputStage noInput();

        /** Reads {@code bytes}, then end of file. */
        OutputStage input(byte[] bytes);

        /** Reads {@code file}, then end of file, without holding it in memory; a relative one is in the process's directory. */
        OutputStage input(Path file);
    }

    /** The third stage: where the output goes, never into an unread pipe or an unbounded buffer. */
    public interface OutputStage {
        /** Keeps the last {@code stdoutLimit} and {@code stderrLimit} bytes of each, and counts the rest. */
        Ready capture(int stdoutLimit, int stderrLimit);

        /** Keeps the last {@code limit} bytes of both, interleaved as written, as {@link Output#stdout}. */
        Ready merged(int limit);

        /** Keeps nothing. */
        Ready discard();

        /**
         * Writes stdout to {@code file}, replacing what it held but keeping its permissions, and keeps
         * the last {@code stderrLimit} bytes of stderr as {@link Output#stderr}.
         */
        Ready toFile(Path file, int stderrLimit);

        /**
         * Writes both, interleaved as written, to {@code sink} as they come, on a thread of its own:
         * {@code sink} must bound what it keeps, since nothing here limits what it is given, and {@link Output} holds nothing.
         */
        Ready merged(OutputStream sink);

        /** {@link #toFile(Path, int)}, with stderr written to {@code stderr} as it comes, as {@link #merged(OutputStream)} does. */
        Ready toFile(Path file, OutputStream stderr);

        /** Writes stdout to {@code stdout} and stderr to {@code stderr} as they come. */
        Ready stream(OutputStream stdout, OutputStream stderr);
    }

    /** What isx's exit hook does with the rest of a process's tree once the caller's stop returns ({@link Ready#onIsxExit}). */
    public sealed interface Rest {
        /** Leaves it running: the caller's stop hands what the process started to that process's own shutdown. */
        Rest LEAVE = new Leave();

        /** Stops what still runs: SIGTERM, up to {@code grace} for it to clean up, then SIGKILL. */
        static Rest stopWithin(Duration grace) {
            return new StopWithin(Objects.requireNonNull(grace));
        }

        record Leave() implements Rest {}

        record StopWithin(Duration grace) implements Rest {}
    }

    /** Looks at a running process at a fixed interval, and says whether it goes on. */
    @FunctionalInterface
    public interface Watch {
        /** {@code process} is the one started, and its descendants are reachable from it; false stops the tree. */
        boolean keepGoing(ProcessHandle process);
    }

    /** {@link #interactive}'s second stage: how much of the terminal the process is handed. */
    public interface TerminalStage {
        /** Reads the keyboard and writes to the terminal: all three of its streams are the terminal's, and {@link Output} holds nothing. */
        Ready wholeTerminal();

        /** Reads the keyboard, its stdin alone the terminal's, and its output goes where the next stage says. */
        OutputStage keyboard();

        /**
         * Reads the keyboard and writes its stderr to the terminal, while its stdout goes to {@code stdout}
         * as it comes, on a thread of its own, for a caller that shows it and reads it too; {@link Output} holds nothing.
         */
        Ready relayed(OutputStream stdout);
    }

    /** {@link #interactive}'s first stage: when the process is stopped if it has not ended by itself. */
    public interface TerminalLimitStage {
        /** Stopped once {@code limit} has passed. */
        TerminalStage timeout(Duration limit);

        /** Stopped only when {@code source} cancels the call, or the waiting thread is interrupted. */
        TerminalStage untilCancelled(CancelSource source);

        /** Waited on for as long as it runs, as a person's editor is; {@code why} says why no limit is right. */
        TerminalStage unbounded(String why);
    }

    /** {@link #launch}'s first stage: what the process reads. */
    public interface LaunchInput {
        /** Reads end of file at once. */
        LaunchOutput noInput();

        /**
         * Reads what the caller writes to {@link Piped#input}, and writes its stdout to
         * {@link Piped#output}, which the caller must read to its end: a pipe nobody reads stalls the process.
         */
        PipedErrors pipes();
    }

    /** A piped {@link #launch}'s second stage: where its stderr goes, never into a pipe nobody reads. */
    public interface PipedErrors {
        /** Keeps nothing of it. */
        PipedLaunch discardErrors();

        /**
         * Gives it isx's own stderr: the terminal, or a service's log. Only the files
         * {@code RawOutputGateTest.MAY_INHERIT_TERMINAL} names may choose it.
         */
        PipedLaunch inheritStderr();
    }

    /** Every choice of a piped {@link #launch} is made. */
    public interface PipedLaunch {
        /** Starts the process and hands it back running, its pipes open; the caller closes the handle. */
        Piped start() throws IOException;
    }

    /** A {@link Running} process started with {@link LaunchInput#pipes}. */
    public interface Piped extends Running {
        /** What the process reads; closing it gives the process end of file. */
        OutputStream input();

        /** What the process writes to its stdout, read to its end by the caller. */
        InputStream output();
    }

    /** {@link #launch}'s second stage: where its output goes, never into a pipe nobody reads. */
    public interface LaunchOutput {
        /** Keeps nothing. */
        Launch discard();

        /** Appends both, interleaved as written, to {@code log}. */
        Launch appendTo(Path log);
    }

    /** Every choice of a {@link #launch} is made; what is left is optional. */
    public interface Launch {
        Launch directory(Path dir);

        Launch env(String key, String value);

        /** Starts it as the leader of its own session through {@link OwnSession}, so the terminal's hangup and Ctrl+C do not reach it. */
        Launch ownSession();

        /** Starts the process and hands it back running; the caller closes the handle. */
        Running start() throws IOException;
    }

    /**
     * A process {@link #launch} started, which runs until it ends by itself or this is closed.
     * Closing it stops the process's tree through {@link OwnSession#stop}, as {@link Ready#run}
     * does, unless {@link #detach} was called first. As there, a child the process left running when
     * it exited by itself is no longer its descendant, and is not stopped.
     */
    public interface Running extends AutoCloseable {
        /** To look at it, its descendants and what it runs; stopping it is {@link #close}'s. */
        ProcessHandle handle();

        /**
         * Its exit code once it exits within {@code limit}, else empty: when it still runs, or when
         * the waiting thread was interrupted, whose flag is then set again.
         */
        OptionalInt exitWithin(Duration limit);

        /**
         * Leaves the process running when this is closed, and isx exiting leaves it too;
         * {@code why} says why it may outlive the code that started it, for the review that reads it.
         */
        void detach(String why);

        /**
         * Stops the tree as {@link #close} does, with {@code grace} between the SIGTERM and the
         * SIGKILL, for a process whose own shutdown takes longer and must not be cut short.
         */
        void stop(Duration grace);

        /**
         * {@link #stop(Duration)} without waiting: the tree is listed and sent SIGTERM now, and the
         * grace and the SIGKILL are left to a virtual thread, for a caller that must not block.
         */
        void stopInBackground(Duration grace);

        /** Stops the tree, bounded, unless it was detached; an interrupt meanwhile is kept on the thread. */
        @Override
        void close();
    }

    /** Every choice is made; what is left is optional, with safe defaults. */
    public interface Ready {
        Ready directory(Path dir);

        Ready env(String key, String value);

        /** The whole environment it starts with, in place of isx's own; {@link #env} still adds to it. */
        Ready environment(Map<String, String> whole);

        /**
         * Starts it as the leader of its own session through {@link OwnSession}: one more exec, so only
         * where it is needed. Never for a process {@link #interactive} hands the terminal, which a session of its own would take away.
         */
        Ready ownSession();

        /** Also stopped when {@code source} cancels the call. */
        Ready cancelOn(CancelSource source);

        /**
         * When isx exits while the process runs, calls {@code stop} with it on an exit hook, which
         * isx's exit waits for: for a process that needs its own way of stopping, a longer grace or
         * only part of its tree. {@code rest} says what then happens to the tree, listed before
         * {@code stop} ran, since once the process exits its children are no longer its descendants.
         * When isx is already exiting, nothing is started and the outcome is {@link Outcome.Cancelled}.
         * Never with {@link #ownSession}, which isx's exit stops by itself.
         */
        Ready onIsxExit(Consumer<ProcessHandle> stop, Rest rest);

        /**
         * Calls {@code watch} every {@code every} while the process runs, on the thread waiting in
         * {@link #run}; when it returns false the tree is stopped and the outcome is {@link Outcome.Cancelled}.
         */
        Ready watch(Duration every, Watch watch);

        /** Starts the process and waits until it has ended or been stopped. */
        Outcome run();
    }

    /**
     * What a process left in its output, as read up to the moment isx began stopping it: what the stop
     * makes a process print is not what it said (a shell reports its killed job, #2114). The cut is by
     * when it is read, so what the process wrote just before the stop, still unread in the pipe, is
     * missing too, and a last line the stop may have cut is left out of what is shown
     * ({@link Printed#unfinished}). Empty for
     * {@link OutputStage#discard} and for what went to a caller's stream, and stdout empty for
     * {@link OutputStage#toFile}. {@code cutShort}: reading stdout, or writing it to the caller's stream,
     * failed before the stop began, so stdout here or in a caller's stream may lack its end. A descendant still
     * holding the pipe once the process exited does not set it: when the process exits the JDK hands its reader
     * what the pipe holds, or the reader already took it, so the process's own output is whole either way.
     */
    public record Output(Printed stdout, Printed stderr, long stdoutBytes, long stderrBytes, boolean truncated,
                         boolean cutShort) {
        /** The streams as they were printed. */
        public Output(String stdout, String stderr, long stdoutBytes, long stderrBytes, boolean truncated,
                      boolean cutShort) {
            this(Printed.of(stdout), Printed.of(stderr), stdoutBytes, stderrBytes, truncated, cutShort);
        }

        static final Output NONE = new Output("", "", 0, 0, false);

        public Output(String stdout, String stderr, long stdoutBytes, long stderrBytes, boolean truncated) {
            this(stdout, stderr, stdoutBytes, stderrBytes, truncated, false);
        }
    }

    /** How a process ended: one case each, so a {@code switch} without a {@code default} handles them all. */
    public sealed interface Outcome {
        record Exited(int code, Output out) implements Outcome {}

        /** Stopped once its limit had passed. */
        record TimedOut(Duration after, Output partial) implements Outcome {}

        /** Stopped because its call was cancelled, or its {@link Ready#watch} said so. */
        record Cancelled(Output partial) implements Outcome {}

        /** Stopped because the waiting thread was interrupted; the thread's flag is set again. */
        record Interrupted(Output partial) implements Outcome {}

        record FailedToStart(IOException cause) implements Outcome {}

        /** {@link Exited}, whatever its code, or {@code error} made from what happened instead. */
        default <X extends RuntimeException> Exited orThrow(Function<String, X> error) {
            return switch (this) {
                case Exited exited -> exited;
                case TimedOut t -> throw error.apply("timed out after " + (t.after().toSeconds() > 0
                        ? t.after().toSeconds() + " seconds" : t.after().toMillis() + " milliseconds"));
                case Cancelled c -> throw error.apply("was cancelled");
                case Interrupted i -> throw error.apply("was interrupted");
                case FailedToStart f -> {
                    var e = error.apply("failed to start: " + f.cause().getMessage());
                    if (e.getCause() == null) {
                        try {
                            e.initCause(f.cause());
                        } catch (IllegalStateException causeAlreadySet) {
                            e.addSuppressed(f.cause()); // made with a null cause, which cannot be replaced
                        }
                    } else {
                        e.addSuppressed(f.cause());
                    }
                    throw e;
                }
            };
        }
    }

    public static LimitStage command(List<String> cmd) {
        return new Builder(List.copyOf(cmd));
    }

    /**
     * A process handed the terminal: a person's editor, a command they chose to run, a log followed
     * on the screen, or {@code stty} reading the terminal. Only the files
     * {@code RawOutputGateTest.MAY_INHERIT_TERMINAL} names may call this, since a child drawing on the
     * terminal while the TUI or a live step does scrambles both.
     */
    public static TerminalLimitStage interactive(List<String> cmd) {
        return new Interactive(new Builder(List.copyOf(cmd)));
    }

    /**
     * A process that runs beside isx rather than within one call: closing its {@link Running} handle
     * stops its tree, and {@link Running#detach} is how one is meant to outlive isx, such as the VM's launcher.
     */
    public static LaunchInput launch(List<String> cmd) {
        return new Launcher(List.copyOf(cmd));
    }

    /** A short host probe: {@link #PROBE_LIMIT} at most, no input, its output merged and bounded. */
    public static Ready probe(List<String> cmd) {
        return command(cmd).timeout(PROBE_LIMIT).noInput().merged(PROBE_OUTPUT);
    }

    private enum Sink { CAPTURE, MERGED, DISCARD, FILE, TERMINAL, RELAYED }

    private static final class Interactive implements TerminalLimitStage, TerminalStage {
        private final Builder builder;

        Interactive(Builder builder) {
            this.builder = builder;
            builder.terminalInput = true;
        }

        @Override
        public TerminalStage timeout(Duration limit) {
            builder.timeout(limit);
            return this;
        }

        @Override
        public TerminalStage untilCancelled(CancelSource source) {
            builder.untilCancelled(source);
            return this;
        }

        @Override
        public TerminalStage unbounded(String why) {
            builder.unbounded(why);
            return this;
        }

        @Override
        public Ready wholeTerminal() {
            builder.sink = Sink.TERMINAL;
            return builder;
        }

        @Override
        public OutputStage keyboard() {
            return builder;
        }

        @Override
        public Ready relayed(OutputStream stdout) {
            builder.sink = Sink.RELAYED;
            builder.stdoutSink = Objects.requireNonNull(stdout);
            return builder;
        }
    }

    private static final class Launcher implements LaunchInput, LaunchOutput, Launch, PipedErrors, PipedLaunch {
        private final List<String> cmd;
        private Path log;
        private boolean piped;
        private boolean inheritStderr;
        private Path directory;
        private final Map<String, String> env = new LinkedHashMap<>();
        private boolean ownSession;

        Launcher(List<String> cmd) {
            if (cmd.isEmpty()) throw new IllegalArgumentException("no command");
            this.cmd = cmd;
        }

        @Override
        public LaunchOutput noInput() {
            return this;
        }

        @Override
        public PipedErrors pipes() {
            this.piped = true;
            return this;
        }

        @Override
        public PipedLaunch discardErrors() {
            return this;
        }

        @Override
        public PipedLaunch inheritStderr() {
            this.inheritStderr = true;
            return this;
        }

        @Override
        public Launch discard() {
            return this;
        }

        @Override
        public Launch appendTo(Path log) {
            this.log = Objects.requireNonNull(log);
            return this;
        }

        @Override
        public Launch directory(Path dir) {
            this.directory = dir;
            return this;
        }

        @Override
        public Launch env(String key, String value) {
            env.put(key, value);
            return this;
        }

        @Override
        public Launch ownSession() {
            this.ownSession = true;
            return this;
        }

        @Override
        public Started start() throws IOException {
            if (UiThread.CHECKED) UiThread.check("a host process", String.join(" ", cmd));
            var builder = new ProcessBuilder(cmd);
            if (directory != null) builder.directory(directory.toFile());
            builder.environment().putAll(env);
            if (piped) {
                builder.redirectError(inheritStderr ? ProcessBuilder.Redirect.INHERIT : ProcessBuilder.Redirect.DISCARD);
                return new Started(ownSession ? OwnSession.start(builder) : builder.start());
            }
            builder.redirectInput(ProcessBuilder.Redirect.from(DEV_NULL.toFile()));
            if (log == null) {
                builder.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
            } else {
                var to = directory == null ? log : directory.resolve(log);
                builder.redirectOutput(ProcessBuilder.Redirect.appendTo(to.toFile())).redirectErrorStream(true);
            }
            return new Started(ownSession ? OwnSession.start(builder) : builder.start());
        }
    }

    /**
     * {@link Running}: every stream is a file or nothing, so there is no pipe to drain or close,
     * unless it was started with {@link LaunchInput#pipes}, whose caller reads and closes them.
     */
    private static final class Started implements Piped {
        private final Process process;
        private volatile boolean detached;

        Started(Process process) {
            this.process = process;
        }

        @Override
        public ProcessHandle handle() {
            return process.toHandle();
        }

        @Override
        public OutputStream input() {
            return process.getOutputStream();
        }

        @Override
        public InputStream output() {
            return process.getInputStream();
        }

        @Override
        public OptionalInt exitWithin(Duration limit) {
            try {
                long nanos;
                try {
                    nanos = Math.max(0, limit.toNanos());
                } catch (ArithmeticException tooLong) {
                    nanos = Long.MAX_VALUE; // longer than a wait can be: as long as it can
                }
                return process.waitFor(nanos, TimeUnit.NANOSECONDS)
                        ? OptionalInt.of(process.exitValue()) : OptionalInt.empty();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return OptionalInt.empty();
            }
        }

        @Override
        public void detach(String why) {
            if (why == null || why.isBlank()) throw new IllegalArgumentException("say why it may outlive the code that started it");
            detached = true;
            // One started in a session of its own is stopped when isx exits unless it is let go here
            OwnSession.release(process);
        }

        @Override
        public void stop(Duration grace) {
            if (detached || !process.isAlive()) return;
            if (OwnSession.stop(List.of(process), grace)) Thread.currentThread().interrupt();
        }

        @Override
        public void stopInBackground(Duration grace) {
            if (detached || !process.isAlive()) return;
            var tree = OwnSession.tree(List.of(process.toHandle())).terminate();
            Thread.ofVirtual().name("isx-stop-" + process.pid()).start(() -> tree.finish(grace));
        }

        @Override
        public void close() {
            if (detached || !process.isAlive()) return;
            if (OwnSession.stop(List.of(process))) Thread.currentThread().interrupt();
        }
    }

    private static final class Builder implements LimitStage, InputStage, OutputStage, Ready {
        private final List<String> cmd;
        private Duration limit;
        private CancelSource limitSource;
        private byte[] input;
        private Path inputFile;
        private Sink sink;
        private int stdoutLimit;
        private int stderrLimit;
        private Path file;
        private OutputStream stdoutSink;
        private OutputStream stderrSink;
        private Map<String, String> wholeEnv;
        private Duration every;
        private Watch watch;
        private Path directory;
        private final Map<String, String> env = new LinkedHashMap<>();
        private boolean ownSession;
        private CancelSource cancelSource;
        private Consumer<ProcessHandle> onIsxExit;
        private Rest rest;
        private boolean terminalInput;

        Builder(List<String> cmd) {
            if (cmd.isEmpty()) throw new IllegalArgumentException("no command");
            this.cmd = cmd;
        }

        @Override
        public InputStage timeout(Duration limit) {
            if (limit.isNegative() || limit.isZero()) throw new IllegalArgumentException("a time limit must be positive: " + limit);
            try {
                limit.toNanos();
            } catch (ArithmeticException tooLong) {
                throw new IllegalArgumentException("a time limit this long is no limit; say so with unbounded(why): " + limit);
            }
            this.limit = limit;
            return this;
        }

        @Override
        public InputStage untilCancelled(CancelSource source) {
            this.limitSource = Objects.requireNonNull(source);
            return this;
        }

        @Override
        public InputStage unbounded(String why) {
            if (why == null || why.isBlank()) throw new IllegalArgumentException("say why no limit is right");
            return this;
        }

        @Override
        public OutputStage noInput() {
            return this;
        }

        @Override
        public OutputStage input(byte[] bytes) {
            this.input = bytes.clone();
            return this;
        }

        @Override
        public OutputStage input(Path file) {
            this.inputFile = Objects.requireNonNull(file);
            return this;
        }

        @Override
        public Ready capture(int stdoutLimit, int stderrLimit) {
            this.sink = Sink.CAPTURE;
            this.stdoutLimit = stdoutLimit;
            this.stderrLimit = stderrLimit;
            return this;
        }

        @Override
        public Ready merged(int limit) {
            this.sink = Sink.MERGED;
            this.stdoutLimit = limit;
            return this;
        }

        @Override
        public Ready discard() {
            this.sink = Sink.DISCARD;
            return this;
        }

        @Override
        public Ready toFile(Path file, int stderrLimit) {
            this.sink = Sink.FILE;
            this.file = Objects.requireNonNull(file);
            this.stderrLimit = stderrLimit;
            return this;
        }

        @Override
        public Ready merged(OutputStream sink) {
            this.sink = Sink.MERGED;
            this.stdoutSink = Objects.requireNonNull(sink);
            return this;
        }

        @Override
        public Ready toFile(Path file, OutputStream stderr) {
            this.sink = Sink.FILE;
            this.file = Objects.requireNonNull(file);
            this.stderrSink = Objects.requireNonNull(stderr);
            return this;
        }

        @Override
        public Ready stream(OutputStream stdout, OutputStream stderr) {
            this.sink = Sink.CAPTURE;
            this.stdoutSink = Objects.requireNonNull(stdout);
            this.stderrSink = Objects.requireNonNull(stderr);
            return this;
        }

        @Override
        public Ready directory(Path dir) {
            this.directory = dir;
            return this;
        }

        @Override
        public Ready env(String key, String value) {
            env.put(key, value);
            return this;
        }

        @Override
        public Ready environment(Map<String, String> whole) {
            this.wholeEnv = Map.copyOf(whole);
            return this;
        }

        @Override
        public Ready ownSession() {
            this.ownSession = true;
            return this;
        }

        @Override
        public Ready cancelOn(CancelSource source) {
            this.cancelSource = Objects.requireNonNull(source);
            return this;
        }

        @Override
        public Ready onIsxExit(Consumer<ProcessHandle> stop, Rest rest) {
            this.onIsxExit = Objects.requireNonNull(stop);
            this.rest = Objects.requireNonNull(rest);
            return this;
        }

        @Override
        public Ready watch(Duration every, Watch watch) {
            if (every.isNegative() || every.isZero()) throw new IllegalArgumentException("a watch's interval must be positive: " + every);
            this.every = every;
            this.watch = Objects.requireNonNull(watch);
            return this;
        }

        @Override
        public Outcome run() {
            // Only a cast past the stages reaches this: fail before anything starts
            if (sink == null) throw new IllegalStateException("choose where the output goes before run()");
            // A session of its own has no controlling terminal: an editor or stty would not find the one it was handed
            if (terminalInput && ownSession) throw new IllegalStateException("a process handed the terminal cannot lead a session of its own");
            if (onIsxExit != null && ownSession) throw new IllegalStateException("isx's exit stops a process in a session of its own by itself");
            if (UiThread.CHECKED) UiThread.check("a host process", String.join(" ", cmd));
            var builder = new ProcessBuilder(cmd);
            if (directory != null) builder.directory(directory.toFile());
            if (wholeEnv != null) {
                builder.environment().clear();
                builder.environment().putAll(wholeEnv);
            }
            builder.environment().putAll(env);
            if (terminalInput) builder.redirectInput(ProcessBuilder.Redirect.INHERIT);
            else if (inputFile != null) builder.redirectInput(inDirectory(inputFile).toFile());
            else if (input == null) builder.redirectInput(ProcessBuilder.Redirect.from(DEV_NULL.toFile()));
            if (sink == Sink.TERMINAL) {
                builder.redirectOutput(ProcessBuilder.Redirect.INHERIT).redirectError(ProcessBuilder.Redirect.INHERIT);
            } else if (sink == Sink.RELAYED) {
                builder.redirectError(ProcessBuilder.Redirect.INHERIT);
            } else if (sink == Sink.DISCARD) {
                builder.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
            } else if (sink == Sink.MERGED) {
                builder.redirectErrorStream(true);
            } else if (sink == Sink.FILE) {
                builder.redirectOutput(inDirectory(file).toFile());
            }
            var hook = onIsxExit == null ? null : new ExitHook(onIsxExit, rest);
            if (hook != null && !hook.add()) return new Outcome.Cancelled(Output.NONE);
            try {
                Process process;
                try {
                    process = hook == null ? start(builder) : hook.start(() -> start(builder));
                } catch (IOException e) {
                    return new Outcome.FailedToStart(e);
                }
                if (process == null) return new Outcome.Cancelled(Output.NONE);
                try {
                    return await(process);
                } catch (RuntimeException | Error e) {
                    // Whatever threw before await could stop it, a reader that failed to start, say: the process still does not outlive the call
                    if (OwnSession.stop(List.of(process))) Thread.currentThread().interrupt();
                    throw e;
                }
            } finally {
                if (hook != null) hook.remove();
            }
        }

        private Process start(ProcessBuilder builder) throws IOException {
            return ownSession ? OwnSession.start(builder) : builder.start();
        }

        /** A relative path is in the process's directory, as for the process itself. */
        private Path inDirectory(Path path) {
            return directory == null ? path : directory.resolve(path);
        }

        /** Waits for {@code process} to end or be stopped, and collects what it wrote. */
        private Outcome await(Process process) {
            var out = stdoutSink == null && (sink == Sink.CAPTURE || sink == Sink.MERGED) ? new TailBuffer(stdoutLimit) : null;
            var err = stderrSink == null && (sink == Sink.CAPTURE || sink == Sink.FILE) ? new TailBuffer(stderrLimit) : null;
            var stopping = new AtomicBoolean();
            var stdoutFailed = new AtomicBoolean();
            var stderrFailed = new AtomicBoolean();
            OutputStream outTo = out != null ? out : stdoutSink, errTo = err != null ? err : stderrSink;
            var readers = new Thread[] {
                    // A relay to the terminal passes on what the stop makes it print too: a TUI's or script's restore of the screen
                    outTo == null ? null : drain(process.getInputStream(), outTo, sink == Sink.RELAYED ? new AtomicBoolean() : stopping, stdoutFailed),
                    errTo == null ? null : drain(process.getErrorStream(), errTo, stopping, stderrFailed),
                    input == null ? null : feed(process.getOutputStream(), input)};
            var cancelled = new CompletableFuture<Void>();
            Outcome outcome;
            try {
                if (limitSource != null) limitSource.onCancel(() -> cancelled.complete(null));
                if (cancelSource != null) cancelSource.onCancel(() -> cancelled.complete(null));
                var ended = CompletableFuture.anyOf(process.onExit(), cancelled);
                outcome = waitFor(process, ended) ? null : new Outcome.TimedOut(limit, null);
                if (outcome == null && !process.isAlive()) outcome = new Outcome.Exited(process.exitValue(), null);
            } catch (InterruptedException e) {
                outcome = new Outcome.Interrupted(null);
            } catch (RuntimeException | Error e) {
                // A watch or cancel source that threw: stopped as on any other stop, and what that makes it print is not kept
                stopping.set(true);
                boolean interrupted = OwnSession.stop(List.of(process));
                interrupted |= join(readers);
                if (Arrays.stream(readers).anyMatch(t -> t != null && t.isAlive())) closeStreams(process);
                if (interrupted) Thread.currentThread().interrupt();
                throw e;
            }
            boolean interrupted = outcome instanceof Outcome.Interrupted;
            if (!(outcome instanceof Outcome.Exited)) {
                if (outcome == null) outcome = new Outcome.Cancelled(null);
                stopping.set(true);
                // An interrupt that comes while it stops is cleared there, so it is kept here
                interrupted |= OwnSession.stop(List.of(process));
            }
            interrupted |= join(readers);
            // Read before the close below, which fails a reader still waiting on a daemon it left
            boolean cutShort = stdoutFailed.get(), stderrCutShort = stderrFailed.get();
            boolean stopped = !(outcome instanceof Outcome.Exited);
            // That daemon holds a pipe: give back this end's descriptors rather than keep them for its life
            if (Arrays.stream(readers).anyMatch(t -> t != null && t.isAlive())) closeStreams(process);
            if (interrupted) Thread.currentThread().interrupt();
            var output = out == null && err == null && !cutShort ? Output.NONE : new Output(kept(out, stopped || cutShort),
                    kept(err, stopped || stderrCutShort), out == null ? 0 : out.total(), err == null ? 0 : err.total(),
                    (out != null && out.truncated()) || (err != null && err.truncated()), cutShort);
            return switch (outcome) {
                case Outcome.Exited e -> new Outcome.Exited(e.code(), output);
                case Outcome.TimedOut t -> new Outcome.TimedOut(t.after(), output);
                case Outcome.Cancelled c -> new Outcome.Cancelled(output);
                case Outcome.Interrupted i -> new Outcome.Interrupted(output);
                case Outcome.FailedToStart f -> f;
            };
        }

        /** What {@code buffer} kept; {@code unfinished} when the process may have had more to say on its last line. */
        private static Printed kept(TailBuffer buffer, boolean unfinished) {
            if (buffer == null) return Printed.of("");
            return unfinished ? buffer.text().unfinished() : buffer.text();
        }

        /**
         * Waits until {@code ended} completes, calling the watch between waits, and says whether it did
         * within the limit. A watch that says stop completes it.
         */
        private boolean waitFor(Process process, CompletableFuture<Object> ended) throws InterruptedException {
            long deadline = limit == null ? 0 : System.nanoTime() + limit.toNanos();
            while (true) {
                long wait = watch == null ? Long.MAX_VALUE : every.toNanos();
                if (limit != null) wait = Math.min(wait, deadline - System.nanoTime());
                try {
                    if (wait == Long.MAX_VALUE) ended.get();
                    else ended.get(Math.max(0, wait), TimeUnit.NANOSECONDS);
                    return true;
                } catch (TimeoutException e) {
                    if (limit != null && deadline - System.nanoTime() <= 0) return false;
                    if (!watch.keepGoing(process.toHandle())) ended.complete(null);
                } catch (ExecutionException e) {
                    throw new IllegalStateException(e); // neither future fails
                }
            }
        }
    }

    /** {@link Ready#onIsxExit}: an exit hook that stops the process its caller's way, then the rest of its tree as the caller chose. */
    private static final class ExitHook {
        @FunctionalInterface
        interface Start {
            Process start() throws IOException;
        }

        private final Consumer<ProcessHandle> stop;
        private final Rest rest;
        private final Thread thread = Thread.ofPlatform().name("isx-stop-on-exit").unstarted(this::run);
        private Process process; // guarded by this
        private boolean exiting; // guarded by this

        ExitHook(Consumer<ProcessHandle> stop, Rest rest) {
            this.stop = stop;
            this.rest = rest;
        }

        /** Registers the hook; false when isx is already exiting, and nothing may start. */
        boolean add() {
            try {
                Runtime.getRuntime().addShutdownHook(thread);
                return true;
            } catch (IllegalStateException alreadyExiting) {
                return false;
            }
        }

        void remove() {
            try {
                Runtime.getRuntime().removeShutdownHook(thread);
            } catch (IllegalStateException exiting) {
                // The hook is running and stops the process: isx's exit waits for it
            }
        }

        /**
         * Starts the process under the lock the hook takes, so a hook that runs meanwhile waits for
         * it and stops it rather than finding nothing; null when the hook already ran.
         */
        synchronized Process start(Start start) throws IOException {
            if (exiting) return null;
            process = start.start();
            return process;
        }

        private void run() {
            Process started;
            synchronized (this) {
                exiting = true;
                started = process;
            }
            if (started == null) return;
            if (!(rest instanceof Rest.StopWithin within)) {
                stop.accept(started.toHandle());
                return;
            }
            // Listed first: once the root exits on the caller's stop, its children are no longer its descendants
            var tree = OwnSession.tree(List.of(started.toHandle()));
            try {
                stop.accept(started.toHandle());
            } finally {
                tree.terminate().finish(within.grace());
            }
        }
    }

    private static final Path DEV_NULL = Path.of("/dev/null");

    /**
     * Copies {@code from} to {@code to}, and once {@code stopping} is set, reads on but keeps nothing more.
     * {@code failed} is set when it ended before the end of {@code from} and before the stop began: reading
     * or writing failed, the caller's stream threw included, so {@code to} may lack the end.
     */
    private static Thread drain(InputStream from, OutputStream to, AtomicBoolean stopping, AtomicBoolean failed) {
        return Thread.ofVirtual().start(() -> {
            var buffer = new byte[8192];
            boolean reachedEnd = false;
            try (from) {
                for (int n; (n = from.read(buffer)) != -1;) {
                    if (!stopping.get()) to.write(buffer, 0, n);
                }
                reachedEnd = true;
            } catch (IOException | RuntimeException e) {
                // The outcome says what happened; what was read is kept
            } finally {
                if (!reachedEnd && !stopping.get()) failed.set(true);
                Arrays.fill(buffer, (byte) 0); // it may have held a secret, which a caller clears from its own copy
            }
        });
    }

    private static void closeStreams(Process process) {
        for (java.io.Closeable stream : List.of(process.getOutputStream(), process.getInputStream(), process.getErrorStream())) {
            try {
                stream.close();
            } catch (IOException ignored) {
                // Closed already, or gone with the process
            }
        }
    }

    private static Thread feed(OutputStream to, byte[] bytes) {
        return Thread.ofVirtual().start(() -> {
            try (to) {
                to.write(bytes);
            } catch (IOException ignored) {
                // It ended or closed its input without reading it all
            }
        });
    }

    /**
     * Waits up to {@link #DRAIN} in all for the threads reading and writing its pipes: a daemon it left
     * behind may hold one open, and must not hold the caller. Says whether an interrupt came.
     */
    private static boolean join(Thread[] threads) {
        long deadline = System.nanoTime() + DRAIN.toNanos();
        boolean interrupted = false;
        for (var thread : threads) {
            if (thread == null) continue;
            while (true) {
                try {
                    thread.join(Duration.ofNanos(Math.max(0, deadline - System.nanoTime())));
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
        }
        return interrupted;
    }
}
