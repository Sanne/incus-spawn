package dev.incusspawn.util;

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
     * missing too. Empty for
     * {@link OutputStage#discard} and for what went to a caller's stream, and stdout empty for
     * {@link OutputStage#toFile}.
     */
    public record Output(String stdout, String stderr, long stdoutBytes, long stderrBytes, boolean truncated) {
        static final Output NONE = new Output("", "", 0, 0, false);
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

    private enum Sink { CAPTURE, MERGED, DISCARD, FILE, TERMINAL }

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
    }

    private static final class Launcher implements LaunchInput, LaunchOutput, Launch {
        private final List<String> cmd;
        private Path log;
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
        public Running start() throws IOException {
            var builder = new ProcessBuilder(cmd);
            if (directory != null) builder.directory(directory.toFile());
            builder.environment().putAll(env);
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

    /** {@link Running}: every stream is a file or nothing, so there is no pipe to drain or close. */
    private static final class Started implements Running {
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
        public OptionalInt exitWithin(Duration limit) {
            try {
                return process.waitFor(Math.max(0, limit.toNanos()), TimeUnit.NANOSECONDS)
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
            } else if (sink == Sink.DISCARD) {
                builder.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
            } else if (sink == Sink.MERGED) {
                builder.redirectErrorStream(true);
            } else if (sink == Sink.FILE) {
                builder.redirectOutput(inDirectory(file).toFile());
            }
            Process process;
            try {
                process = ownSession ? OwnSession.start(builder) : builder.start();
            } catch (IOException e) {
                return new Outcome.FailedToStart(e);
            }
            try {
                return await(process);
            } catch (RuntimeException | Error e) {
                // Whatever threw before await could stop it, a reader that failed to start, say: the process still does not outlive the call
                if (OwnSession.stop(List.of(process))) Thread.currentThread().interrupt();
                throw e;
            }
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
            OutputStream outTo = out != null ? out : stdoutSink, errTo = err != null ? err : stderrSink;
            var readers = new Thread[] {
                    outTo == null ? null : drain(process.getInputStream(), outTo, stopping),
                    errTo == null ? null : drain(process.getErrorStream(), errTo, stopping),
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
            // A daemon it left holds a pipe: give back this end's descriptors rather than keep them for its life
            if (Arrays.stream(readers).anyMatch(t -> t != null && t.isAlive())) closeStreams(process);
            if (interrupted) Thread.currentThread().interrupt();
            var output = out == null && err == null ? Output.NONE : new Output(out == null ? "" : out.text(),
                    err == null ? "" : err.text(), out == null ? 0 : out.total(), err == null ? 0 : err.total(),
                    (out != null && out.truncated()) || (err != null && err.truncated()));
            return switch (outcome) {
                case Outcome.Exited e -> new Outcome.Exited(e.code(), output);
                case Outcome.TimedOut t -> new Outcome.TimedOut(t.after(), output);
                case Outcome.Cancelled c -> new Outcome.Cancelled(output);
                case Outcome.Interrupted i -> new Outcome.Interrupted(output);
                case Outcome.FailedToStart f -> f;
            };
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

    private static final Path DEV_NULL = Path.of("/dev/null");

    /** Copies {@code from} to {@code to}, and once {@code stopping} is set, reads on but keeps nothing more. */
    private static Thread drain(InputStream from, OutputStream to, AtomicBoolean stopping) {
        return Thread.ofVirtual().start(() -> {
            try (from) {
                var buffer = new byte[8192];
                for (int n; (n = from.read(buffer)) != -1;) {
                    if (!stopping.get()) to.write(buffer, 0, n);
                }
            } catch (IOException ignored) {
                // The outcome says what happened; what was read is kept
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
