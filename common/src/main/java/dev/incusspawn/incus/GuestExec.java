package dev.incusspawn.incus;

import dev.incusspawn.config.Printed;
import dev.incusspawn.util.TerminalStreams;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Runs a command in a guest, with how long isx waits for it chosen by the caller (#3193,
 * design/host-processes.md "Guest commands take a time limit too").
 * <p>
 * Root in a guest can make any command isx runs there never end, so every guest exec states how
 * long its caller is willing to wait: {@link LimitStage#within} a limit, or
 * {@link LimitStage#unbounded} with the reason none is right. There is no default to inherit. The
 * builder is staged as {@code Subprocess}'s is: the limit, then the command, then where the
 * output goes, and the command runs only once all three are chosen. What it ends in is a sealed
 * {@link Outcome}: an exit code exists only on {@link Outcome.Exited}, so a caller cannot read one
 * from a command that was killed.
 * <pre>{@code
 * var outcome = GuestExec.in(incus, name)
 *         .within(Duration.ofSeconds(10))
 *         .root("sh", "-c", script)
 *         .capture(64 * 1024);
 * }</pre>
 * {@code GuestExecGateTest} keeps the older {@link IncusClient} entry points, which choose nothing,
 * out of the rest of the code. Each choice is run through the one of them that does the same, so a
 * test that stubs it answers this too.
 */
public final class GuestExec {

    private GuestExec() {}

    /** {@link LimitStage#unbounded}'s reason for a template build's or update's own step. */
    public static final String BUILD_STEP = "a build step runs as long as it needs";

    /** A command to run in {@code instance}, through {@code incus}. */
    public static LimitStage in(IncusClient incus, String instance) {
        return new Builder(Objects.requireNonNull(incus), Objects.requireNonNull(instance));
    }

    /** The first stage: how long the caller waits. */
    public interface LimitStage {
        /** Killed once {@code limit} has passed, and given up on {@link IncusClient#EXEC_KILL_GRACE} later. */
        CommandStage within(Duration limit);

        /** Waited on for as long as it runs; {@code why} says why no limit is right, for the review that reads it. */
        CommandStage unbounded(String why);
    }

    /** The second stage: what runs, and as whom. */
    public interface CommandStage {
        /** {@code command} as root. */
        OutputStage root(String... command);

        /** {@code command} as root, with {@code env} added to its environment. */
        OutputStage root(Map<String, String> env, String... command);

        /**
         * {@code script} as {@code user} in a login shell ({@code su - user -c}), so it sees the
         * user's login environment: one shell command line, so quote what must stay one word.
         */
        OutputStage loginShell(String user, String script);

        /** {@code command} as {@code uid} and {@code gid}, with {@code home} as HOME and working directory, and no login shell. */
        OutputStage as(int uid, int gid, String home, String... command);
    }

    /** The third stage: where the output goes. Each runs the command and waits for its end. */
    public interface OutputStage {
        /** Keeps each stream whole, and fails with {@link ExecOutputTooLargeException} once either carries more than {@code maxBytes}. */
        Outcome capture(int maxBytes);

        /** Keeps the start and the end of each stream, leaving out the middle of a long one. */
        Outcome captureEnds();

        /** Writes each stream as it comes; {@link Outcome.Exited} holds neither. */
        Outcome stream(OutputStream stdout, OutputStream stderr);

        /** {@link #stream}, with {@code stdin} forwarded to the command. */
        Outcome piped(InputStream stdin, OutputStream stdout, OutputStream stderr);

        /** {@link #stream} to the terminal's own streams, for a command whose output the person watches. */
        Outcome terminal();
    }

    /** How a guest command ended. */
    public sealed interface Outcome {
        /** It exited with {@code code}; the streams are empty unless the output stage captured them. */
        record Exited(int code, Printed stdout, Printed stderr, String noExit) implements Outcome {
            /** As {@link IncusClient.ExecResult}: with no exit code the last lines may be cut. */
            public Exited {
                if (noExit != null) {
                    stdout = stdout.unfinished();
                    stderr = stderr.unfinished();
                }
            }

            /** The streams as they were printed. */
            public Exited(int code, String stdout, String stderr, String noExit) {
                this(code, Printed.of(stdout), Printed.of(stderr), noExit);
            }

            /** One that exited, or ended with no exit code and no known reason. */
            public Exited(int code, String stdout, String stderr) {
                this(code, stdout, stderr, null);
            }

            public boolean success() {
                return code == 0;
            }

            /** The same as the {@link IncusClient.ExecResult} code that reads one. */
            public IncusClient.ExecResult result() {
                return new IncusClient.ExecResult(code, stdout, stderr, noExit);
            }
        }

        /**
         * Killed once {@code after} had passed; {@code finished} is false when isx gave up on it
         * without its end being reported, which may mean a guest that does not answer at all.
         */
        record TimedOut(Duration after, boolean finished, String message) implements Outcome {}

        /** {@link Exited}'s result, whatever its code, or {@link ExecTimeLimitException} for a command that was killed. */
        default IncusClient.ExecResult orThrow() {
            return switch (this) {
                case Exited exited -> exited.result();
                case TimedOut t -> throw new ExecTimeLimitException(t.message(), t.finished());
            };
        }
    }

    private enum As { ROOT, LOGIN, IDS }

    private enum Output { CAPTURE, ENDS, STREAM, TERMINAL }

    private static final class Builder implements LimitStage, CommandStage, OutputStage {
        private final IncusClient incus;
        private final String instance;
        private Duration limit;
        private As as;
        private List<String> command;
        private Map<String, String> env = Map.of();
        private String user;
        private int uid;
        private int gid;
        private String home;

        Builder(IncusClient incus, String instance) {
            this.incus = incus;
            this.instance = instance;
        }

        @Override
        public CommandStage within(Duration limit) {
            if (limit.isNegative() || limit.isZero()) throw new IllegalArgumentException("a time limit must be positive: " + limit);
            this.limit = limit;
            return this;
        }

        @Override
        public CommandStage unbounded(String why) {
            if (why == null || why.isBlank()) throw new IllegalArgumentException("an unbounded guest exec says why");
            return this;
        }

        @Override
        public OutputStage root(String... command) {
            return root(Map.of(), command);
        }

        @Override
        public OutputStage root(Map<String, String> env, String... command) {
            this.as = As.ROOT;
            this.env = Map.copyOf(env);
            this.command = List.of(command);
            return this;
        }

        @Override
        public OutputStage loginShell(String user, String script) {
            this.as = As.LOGIN;
            this.user = Objects.requireNonNull(user);
            this.command = IncusClient.loginCommand(user, script);
            return this;
        }

        @Override
        public OutputStage as(int uid, int gid, String home, String... command) {
            this.as = As.IDS;
            this.uid = uid;
            this.gid = gid;
            this.home = Objects.requireNonNull(home);
            this.env = Map.of("HOME", home);
            this.command = List.of(command);
            return this;
        }

        @Override
        public Outcome capture(int maxBytes) {
            if (maxBytes <= 0) throw new IllegalArgumentException("a capture keeps at least one byte: " + maxBytes);
            return run(Output.CAPTURE, maxBytes, null, null, null);
        }

        @Override
        public Outcome captureEnds() {
            return run(Output.ENDS, 0, null, null, null);
        }

        @Override
        public Outcome stream(OutputStream stdout, OutputStream stderr) {
            return run(Output.STREAM, 0, null, stdout, stderr);
        }

        @Override
        public Outcome piped(InputStream stdin, OutputStream stdout, OutputStream stderr) {
            return run(Output.STREAM, 0, Objects.requireNonNull(stdin), stdout, stderr);
        }

        @Override
        public Outcome terminal() {
            return run(Output.TERMINAL, 0, null, null, null);
        }

        private Outcome run(Output output, int maxBytes, InputStream stdin, OutputStream stdout, OutputStream stderr) {
            if (dev.incusspawn.util.UiThread.CHECKED) dev.incusspawn.util.UiThread.check("a guest command", instance + ": " + String.join(" ", command));
            try {
                var older = throughOlderEntryPoint(output, maxBytes, stdin, stdout, stderr);
                if (older != null) return older;
                return direct(output, maxBytes, stdin, stdout, stderr);
            } catch (ExecTimeLimitException killed) {
                return new Outcome.TimedOut(limit, killed.finished(), killed.getMessage());
            }
        }

        /** The older entry point that runs exactly this choice, so a test that stubs it answers; null when none does. */
        private Outcome.Exited throughOlderEntryPoint(Output output, int maxBytes, InputStream stdin,
                                                      OutputStream stdout, OutputStream stderr) {
            if (limit != null) {
                if (output != Output.CAPTURE || as == As.IDS) return null;
                var bounded = command.toArray(String[]::new);
                // The overload without an environment when there is none, as a stub expects
                return exited(env.isEmpty() ? incus.shellExecWithin(instance, limit, maxBytes, bounded)
                        : incus.shellExecWithin(instance, env, limit, maxBytes, bounded));
            }
            var argv = command.toArray(String[]::new);
            return switch (as) {
                case ROOT -> switch (output) {
                    case ENDS -> exited(env.isEmpty() ? incus.shellExec(instance, argv) : incus.shellExec(instance, env, argv));
                    case STREAM -> env.isEmpty() && stdin == null
                            ? exitedWith(incus.shellExecStreaming(instance, stdout, stderr, argv)) : null;
                    case TERMINAL -> env.isEmpty() ? exitedWith(incus.shellExecInteractive(instance, argv)) : null;
                    case CAPTURE -> null;
                };
                case LOGIN -> switch (output) {
                    case ENDS -> exited(incus.execInContainer(instance, user, scriptOf(command)));
                    case STREAM -> exitedWith(incus.execScriptAsUser(instance, user, scriptOf(command), stdin, stdout, stderr));
                    case TERMINAL -> exitedWith(incus.shellExecInteractiveAsUser(instance, user, scriptOf(command)));
                    case CAPTURE -> null;
                };
                case IDS -> output == Output.STREAM
                        ? exitedWith(incus.execBidirectional(instance, uid, gid, home, argv, stdin, stdout, stderr))
                        : null;
            };
        }

        private Outcome.Exited direct(Output output, int maxBytes, InputStream stdin,
                                      OutputStream stdout, OutputStream stderr) {
            Integer u = as == As.IDS ? uid : 0;
            Integer g = as == As.IDS ? gid : 0;
            String cwd = as == As.IDS ? home : null;
            return switch (output) {
                case STREAM -> exitedWith(incus.guestExec(instance, command, u, g, cwd, env, stdin, stdout, stderr,
                        limit, 0));
                case TERMINAL -> exitedWith(incus.guestExec(instance, command, u, g, cwd, env, null,
                        TerminalStreams.out(), TerminalStreams.err(), limit, 0));
                case CAPTURE, ENDS -> {
                    var out = output == Output.ENDS ? new CapturedOutput() : new java.io.ByteArrayOutputStream();
                    var err = output == Output.ENDS ? new CapturedOutput() : new java.io.ByteArrayOutputStream();
                    int code = incus.guestExec(instance, command, u, g, cwd, env, null, out, err, limit, maxBytes);
                    yield new Outcome.Exited(code, text(out), text(err), code == -1 ? IncusApi.lastExecFailure() : null);
                }
            };
        }

        private static Printed text(OutputStream captured) {
            return captured instanceof CapturedOutput ends ? ends.text()
                    : Printed.of(((java.io.ByteArrayOutputStream) captured).toString(StandardCharsets.UTF_8));
        }

        /** The script {@link IncusClient#loginCommand} wrapped, for the older entry points that wrap it themselves. */
        private static String scriptOf(List<String> login) {
            return login.getLast().substring(IncusClient.LOGIN_PATH_PREFIX.length());
        }

        private static Outcome.Exited exited(IncusClient.ExecResult result) {
            return new Outcome.Exited(result.exitCode(), result.stdout(), result.stderr(), result.noExit());
        }

        /** A streamed command's end, with Incus's reason when it has no exit code. */
        private static Outcome.Exited exitedWith(int code) {
            return new Outcome.Exited(code, "", "", code == -1 ? IncusApi.lastExecFailure() : null);
        }
    }
}
