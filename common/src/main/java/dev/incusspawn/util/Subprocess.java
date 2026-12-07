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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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
 * {@code SubprocessGateTest} keeps new code from starting a process any other way.
 */
public final class Subprocess {

    /** How long the output is still read after the process is gone, for what a daemon it left holds open. */
    static final Duration DRAIN = Duration.ofSeconds(2);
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
    }

    /** Every choice is made; what is left is optional, with safe defaults. */
    public interface Ready {
        Ready directory(Path dir);

        Ready env(String key, String value);

        /** Starts it as the leader of its own session through {@link OwnSession}: one more exec, so only where it is needed. */
        Ready ownSession();

        /** Also stopped when {@code source} cancels the call. */
        Ready cancelOn(CancelSource source);

        /** Starts the process and waits until it has ended or been stopped. */
        Outcome run();
    }

    /** What a process left in its output; empty for {@link OutputStage#discard}, and stdout empty for {@link OutputStage#toFile}. */
    public record Output(String stdout, String stderr, long stdoutBytes, long stderrBytes, boolean truncated) {
        static final Output NONE = new Output("", "", 0, 0, false);
    }

    /** How a process ended: one case each, so a {@code switch} without a {@code default} handles them all. */
    public sealed interface Outcome {
        record Exited(int code, Output out) implements Outcome {}

        /** Stopped once its limit had passed. */
        record TimedOut(Duration after, Output partial) implements Outcome {}

        /** Stopped because its call was cancelled. */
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

    /** A short host probe: {@link #PROBE_LIMIT} at most, no input, its output merged and bounded. */
    public static Ready probe(List<String> cmd) {
        return command(cmd).timeout(PROBE_LIMIT).noInput().merged(PROBE_OUTPUT);
    }

    private enum Sink { CAPTURE, MERGED, DISCARD, FILE }

    private static final class Builder implements LimitStage, InputStage, OutputStage, Ready {
        private final List<String> cmd;
        private Duration limit;
        private CancelSource limitSource;
        private byte[] input;
        private Sink sink;
        private int stdoutLimit;
        private int stderrLimit;
        private Path file;
        private Path directory;
        private final Map<String, String> env = new LinkedHashMap<>();
        private boolean ownSession;
        private CancelSource cancelSource;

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
        public Outcome run() {
            // Only a cast past the stages reaches this: fail before anything starts
            if (sink == null) throw new IllegalStateException("choose where the output goes before run()");
            var builder = new ProcessBuilder(cmd);
            if (directory != null) builder.directory(directory.toFile());
            builder.environment().putAll(env);
            if (input == null) builder.redirectInput(ProcessBuilder.Redirect.from(DEV_NULL.toFile()));
            if (sink == Sink.DISCARD) {
                builder.redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD);
            } else if (sink == Sink.MERGED) {
                builder.redirectErrorStream(true);
            } else if (sink == Sink.FILE) {
                // A relative file is in the process's directory, as for the process itself
                builder.redirectOutput((directory == null ? file : directory.resolve(file)).toFile());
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
                // A cancel source that threw, say: the process still does not outlive the call
                if (OwnSession.stop(List.of(process))) Thread.currentThread().interrupt();
                throw e;
            }
        }

        /** Waits for {@code process} to end or be stopped, and collects what it wrote. */
        private Outcome await(Process process) {
            var out = sink == Sink.CAPTURE || sink == Sink.MERGED ? new TailBuffer(stdoutLimit) : null;
            var err = sink == Sink.CAPTURE || sink == Sink.FILE ? new TailBuffer(stderrLimit) : null;
            var readers = new Thread[] {
                    out == null ? null : drain(process.getInputStream(), out),
                    err == null ? null : drain(process.getErrorStream(), err),
                    input == null ? null : feed(process.getOutputStream(), input)};
            var cancelled = new CompletableFuture<Void>();
            if (limitSource != null) limitSource.onCancel(() -> cancelled.complete(null));
            if (cancelSource != null) cancelSource.onCancel(() -> cancelled.complete(null));

            var ended = CompletableFuture.anyOf(process.onExit(), cancelled);
            Outcome outcome;
            try {
                if (limit == null) ended.get();
                else ended.get(limit.toNanos(), TimeUnit.NANOSECONDS);
                outcome = process.isAlive() ? null : new Outcome.Exited(process.exitValue(), null);
            } catch (TimeoutException e) {
                outcome = new Outcome.TimedOut(limit, null);
            } catch (InterruptedException e) {
                outcome = new Outcome.Interrupted(null);
            } catch (ExecutionException e) {
                throw new IllegalStateException(e); // neither future fails
            }
            boolean interrupted = outcome instanceof Outcome.Interrupted;
            if (!(outcome instanceof Outcome.Exited)) {
                if (outcome == null) outcome = new Outcome.Cancelled(null);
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
    }

    private static final Path DEV_NULL = Path.of("/dev/null");

    private static Thread drain(InputStream from, OutputStream to) {
        return Thread.ofVirtual().start(() -> {
            try (from) {
                from.transferTo(to);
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
