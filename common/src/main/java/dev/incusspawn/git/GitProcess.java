package dev.incusspawn.git;

import dev.incusspawn.config.GitTransferConfig;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.OwnSession;
import dev.incusspawn.util.Subprocess;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * One host-side Git process under a {@link GitTransferConfig}: non-interactive, its progress read
 * into a bounded tail, stopped when it stalls or overruns, and its whole process tree killed on the
 * way out, so a stalled helper cannot outlive the wait or hold the caller (#1343). Unless it may
 * prompt, it leads a session of its own, out of reach of the terminal's Ctrl+C, and isx stops it
 * when it exits (#1425).
 */
final class GitProcess {
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private GitProcess() {}

    enum Status { OK, FAILED, STALLED, TIMED_OUT, INTERRUPTED }

    /**
     * @param diagnostics the last lines Git wrote, bounded by {@link #TAIL_LINES} and {@link #MAX_LINE}
     * @param stopReason  why it was stopped, null when Git ran to completion
     * @param ssh         what isx did to keep SSH from prompting
     */
    record Result(Status status, String diagnostics, String stopReason, PreparationGit.SshSetup ssh) {
        boolean success() { return status == Status.OK; }
    }

    /** {@code line} is Git's latest progress or message line, null before the first. */
    record Progress(Duration elapsed, String line) {
        String summary() {
            var time = BuildOutput.formatElapsed(elapsed.toMillis());
            return line == null ? time : time + "  " + line;
        }
    }

    static final int TAIL_LINES = 20;
    static final int MAX_LINE = 200;
    /** The most of one line kept before it is cleaned and cut: room for escapes and multi-byte characters. */
    private static final int LINE_BYTES = 16 * MAX_LINE;
    private static final long POLL_MILLIS = 250;
    private static final long CPU_SAMPLE_NANOS = TimeUnit.SECONDS.toNanos(1);
    /**
     * The share of a quiet spell Git and its helpers must spend on the CPU for it to count as work.
     * An idle helper is not quite idle: {@code git-remote-http} polls curl and gains a clock tick a
     * minute or so while its server says nothing (0.02%), so any change at all would hide every
     * stall. Quiet work such as resolving deltas runs near 100%.
     */
    static final double BUSY_CPU_SHARE = 0.05;

    /**
     * What Git runs: {@code args} with {@code environment} as its whole environment, reading
     * {@code input} (end of file when null). Its stderr is progress; {@code stdout} receives a separate
     * stdout, and when it is null stdout is read with stderr, as progress too.
     */
    record Command(List<String> args, Map<String, String> environment, Path input, Path stdout, OutputStream stdoutSink) {
        Command(List<String> args, Map<String, String> environment, Path input, Path stdout) {
            this(args, environment, input, stdout, null);
        }

        /** {@code args} with isx's own environment, stdout read with stderr. */
        static Command merged(List<String> args) {
            return new Command(args, System.getenv(), null, null, null);
        }
    }

    /**
     * Runs {@code command} on {@code repo} (null when none), with SSH as {@link PreparationGit#nonInteractiveSsh}
     * sets it for {@code scope}. {@code progress} is called a few times a second while Git runs, on the
     * calling thread. Interruption stops Git, returns {@link Status#INTERRUPTED} and keeps the interrupt
     * flag set. Throws only when Git could not start.
     * <p>
     * Git leads a session of its own ({@link OwnSession}), so the terminal's Ctrl+C reaches isx alone,
     * and isx decides: a build waits for a second one (#1415, #1425). Only {@code update-all}'s, which
     * no second Ctrl+C guards, stays in the terminal's process group, where the first one stops it.
     */
    static Result run(Command command, Path repo, PreparationGit.SshScope scope, GitTransferConfig limits,
                      Consumer<Progress> progress) throws IOException {
        var environment = new HashMap<>(command.environment());
        environment.put("GIT_TERMINAL_PROMPT", "0");
        environment.put("GCM_INTERACTIVE", "never");
        var ssh = PreparationGit.nonInteractiveSsh(environment, repo, scope);
        var tail = new Tail();
        var watch = new StallWatch(tail, limits.stall(), progress);
        var stages = Subprocess.command(command.args());
        var input = limited(stages, limits.timeout());
        var output = command.input() == null ? input.noInput() : input.input(command.input());
        var ready = (command.stdout() != null ? output.toFile(command.stdout(), tail)
                : command.stdoutSink() != null ? output.stream(command.stdoutSink(), tail)
                : output.merged(tail))
                .environment(environment).watch(watch.poll(), watch);
        if (scope == PreparationGit.SshScope.BUILD) ready.ownSession();
        return switch (ready.run()) {
            case Subprocess.Outcome.Exited exited -> {
                // Read to its end, a last line with no line feed is whole
                boolean tailCut = command.stdoutSink() == null && exited.out().cutShort();
                if (!tailCut) tail.finish();
                // Stdout whose reading failed would be read as a shorter answer: a ref missing
                if (command.stdoutSink() != null && exited.out().cutShort()) {
                    yield new Result(Status.FAILED, tail.text() + "\nisx could not read Git's output to its end",
                            null, ssh);
                }
                yield new Result(exited.code() == 0 ? Status.OK : Status.FAILED, tailCut ? tail.textSoFar() : tail.text(), null, ssh);
            }
            // What Git said up to the stop: Subprocess keeps nothing written after it began (#2114), and a
            // prompt it stalled on, which has no line feed yet, is still part of it.
            case Subprocess.Outcome.TimedOut timedOut ->
                    new Result(Status.TIMED_OUT, tail.textSoFar(), "timed out after " + describe(timedOut.after()), ssh);
            case Subprocess.Outcome.Cancelled cancelled when watch.stalled -> new Result(Status.STALLED, tail.textSoFar(),
                    "stalled: no output, I/O or CPU work for " + describe(limits.stall()), ssh);
            // Not the stall watch: a cancel someone else asked for, which is no stall
            case Subprocess.Outcome.Cancelled cancelled -> new Result(Status.INTERRUPTED, tail.textSoFar(), "cancelled", ssh);
            case Subprocess.Outcome.Interrupted interrupted -> new Result(Status.INTERRUPTED, tail.textSoFar(), "interrupted", ssh);
            case Subprocess.Outcome.FailedToStart failed -> throw failed.cause();
        };
    }

    /** {@code timeout} as the transfer's limit; null, or too long to wait for, is none. */
    private static Subprocess.InputStage limited(Subprocess.LimitStage stages, Duration timeout) {
        if (timeout != null) {
            try {
                timeout.toNanos();
                return stages.timeout(timeout);
            } catch (ArithmeticException beyondCenturies) {
                // No limit in practice: fall through
            }
        }
        return stages.unbounded("git-transfer's timeout is off; its stall watch stops a transfer that does nothing,"
                + " unless that is off too");
    }

    /**
     * Stops Git once it, and every helper it started, has done nothing for {@code stall}: no output, no
     * I/O and next to no CPU (null: never). Reports progress on each look.
     * <p>
     * A sample can take a while ({@code ps} on a loaded Mac), and Git goes on meanwhile: output that
     * came during one is dated after it, or the sample's own time would read as Git's silence (#3847).
     */
    static final class StallWatch implements Subprocess.Watch {
        private final Tail tail;
        private final Duration stall;
        private final Consumer<Progress> progress;
        /**
         * How often CPU time is sampled: a second, or the stall budget when that is shorter, so a quiet
         * but busy tree is sampled before it could be called stalled.
         */
        private final long sampleNanos;
        private final LongSupplier clock;
        private final BiFunction<ProcessHandle, Long, Activity> sampler;
        private final long start;
        private long lastActivity, lastCpuSample, lastChars;
        private boolean sampled;
        /** Whether this watch stopped Git, as a stall; read after the run, on the same thread. */
        private boolean stalled;
        /** The tree's CPU time and I/O at the previous sample; null when the platform cannot tell. */
        private Activity previous;

        StallWatch(Tail tail, Duration stall, Consumer<Progress> progress) {
            this(tail, stall, progress, System::nanoTime, GitProcess::activity);
        }

        /** {@code sampler} reads the usage of a process's tree at a time of {@code clock}, in nanoseconds. */
        StallWatch(Tail tail, Duration stall, Consumer<Progress> progress, LongSupplier clock,
                   BiFunction<ProcessHandle, Long, Activity> sampler) {
            this.clock = clock;
            this.sampler = sampler;
            this.start = clock.getAsLong();
            this.tail = tail;
            this.stall = stall;
            this.progress = progress;
            // Compared as Durations: a stall of centuries must not overflow nanoseconds.
            this.sampleNanos = stall == null || stall.compareTo(Duration.ofNanos(CPU_SAMPLE_NANOS)) >= 0
                    ? CPU_SAMPLE_NANOS : stall.toNanos();
        }

        /** How often the watch looks: a quarter of a second, or a quarter of a shorter sample. */
        Duration poll() {
            return Duration.ofNanos(Math.min(TimeUnit.MILLISECONDS.toNanos(POLL_MILLIS), Math.max(1, sampleNanos / 4)));
        }

        @Override
        public boolean keepGoing(ProcessHandle process) {
            if (stall != null && !sampled) {
                sampled = true;
                previous = sampler.apply(process, clock.getAsLong());
                // The stall clock starts here: starting Git and the first sample are isx's own time.
                lastActivity = lastCpuSample = clock.getAsLong();
            }
            long now = clock.getAsLong();
            noteOutput(now);
            // Sampling scans the process table: only when a stall could be declared and output is quiet.
            if (stall != null && now - lastActivity >= sampleNanos && now - lastCpuSample >= sampleNanos) {
                lastCpuSample = now;
                var sample = sampler.apply(process, now);
                now = clock.getAsLong();
                noteOutput(now);
                // Against the previous sample, a second ago (or from before output that just stopped,
                // which only starts the stall clock a second later): a burst of work late in a long
                // quiet spell is not diluted by the spell.
                if (sample != null && previous != null && sample.busierThan(previous)) lastActivity = now;
                previous = sample;
            }
            // Without CPU times, silence alone proves nothing: only the total limit applies.
            // Only up to the last sample's start: whether Git worked after that is not known yet.
            // Compared as Durations: a bound of centuries must not overflow nanoseconds.
            if (stall != null && previous != null && Duration.ofNanos(lastCpuSample - lastActivity).compareTo(stall) >= 0) {
                stalled = true;
                return false;
            }
            progress.accept(new Progress(Duration.ofNanos(now - start), tail.latest()));
            return true;
        }

        /** Output since the last look is activity at {@code now}. */
        private void noteOutput(long now) {
            long chars = tail.chars();
            if (chars == lastChars) return;
            lastChars = chars;
            lastActivity = now;
        }
    }

    /** One process's CPU time and I/O (reads and writes, sockets included; Linux only, else 0). */
    record Usage(long cpuNanos, long ioBytes) {}

    /**
     * The usage of Git and its live helpers at {@code atNanos}, by process, so a helper that exits
     * neither looks like work nor takes the others' with it.
     */
    record Activity(long atNanos, Map<Long, Usage> byPid) {
        private static final Usage NONE = new Usage(0, 0);

        /**
         * Any I/O since {@code before} (a busy server's keepalives cost the client almost no CPU), or
         * CPU for at least {@link #BUSY_CPU_SHARE} of the time since.
         */
        boolean busierThan(Activity before) {
            long cpu = 0;
            for (var entry : byPid.entrySet()) {
                var was = before.byPid.getOrDefault(entry.getKey(), NONE);
                if (entry.getValue().ioBytes() > was.ioBytes()) return true;
                cpu += Math.max(0, entry.getValue().cpuNanos() - was.cpuNanos());
            }
            return cpu >= BUSY_CPU_SHARE * (atNanos - before.atNanos);
        }
    }

    /** Null when the platform reports no CPU times. */
    private static Activity activity(ProcessHandle process, long atNanos) {
        var tree = new ArrayList<ProcessHandle>(List.of(process));
        tree.addAll(process.descendants().toList());
        if (process.info().totalCpuDuration().isEmpty()) {
            // On macOS the JDK reports CPU time only for its own process: ask ps for the tree's instead.
            var cpu = psCpuNanos(tree);
            if (cpu == null) return null;
            var byPid = new HashMap<Long, Usage>();
            cpu.forEach((pid, nanos) -> byPid.put(pid, new Usage(nanos, 0)));
            return new Activity(atNanos, byPid);
        }
        var byPid = new HashMap<Long, Usage>();
        for (var handle : tree) {
            byPid.put(handle.pid(), new Usage(handle.info().totalCpuDuration().map(Duration::toNanos).orElse(0L),
                    io(handle.pid())));
        }
        return new Activity(atNanos, byPid);
    }

    /** The CPU time {@code ps} reports for each process of {@code tree}; null when it cannot say. */
    static Map<Long, Long> psCpuNanos(List<ProcessHandle> tree) {
        var pids = String.join(",", tree.stream().map(h -> Long.toString(h.pid())).toList());
        var ran = Subprocess.command(List.of("ps", "-o", "pid=,time=", "-p", pids))
                .timeout(PS_LIMIT).noInput().capture(PS_OUTPUT, PS_OUTPUT).run();
        // A helper that exited meanwhile makes ps fail; the others' times are still a sample.
        if (!(ran instanceof Subprocess.Outcome.Exited exited) || exited.out().truncated()) return null;
        try {
            var byPid = new HashMap<Long, Long>();
            for (var line : exited.out().stdout().forParsing().lines().toList()) {
                var fields = WHITESPACE.split(line.strip());
                if (fields.length == 2) byPid.put(Long.parseLong(fields[0]), parsePsTime(fields[1]));
            }
            return byPid.isEmpty() ? null : byPid;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** A stuck {@code ps} must not hold the watch. */
    private static final Duration PS_LIMIT = Duration.ofSeconds(5);
    /** A line per process of Git's tree. */
    private static final int PS_OUTPUT = 64 * 1024;

    /** {@code ps}'s {@code time}: {@code [[dd-]hh:]mm:ss[.cc]} (macOS shows minutes and centiseconds). */
    static long parsePsTime(String time) {
        var value = time.strip();
        long days = 0;
        int dash = value.indexOf('-');
        if (dash >= 0) {
            days = Long.parseLong(value.substring(0, dash));
            value = value.substring(dash + 1);
        }
        double seconds = 0;
        for (var field : value.split(":")) seconds = seconds * 60 + Double.parseDouble(field);
        return TimeUnit.DAYS.toNanos(days) + Math.round(seconds * 1e9);
    }

    private static long io(long pid) {
        long bytes = 0;
        try {
            for (var line : Files.readAllLines(Path.of("/proc", Long.toString(pid), "io"))) {
                if (line.startsWith("rchar:") || line.startsWith("wchar:")) bytes += Long.parseLong(line.substring(6).strip());
            }
        } catch (IOException | NumberFormatException | SecurityException unavailable) {
            // Not Linux, or the process is gone: CPU time alone decides.
        }
        return bytes;
    }

    static String describe(Duration duration) {
        if (duration.toMillis() % 1000 != 0) return duration.toMillis() + "ms";
        long s = duration.toSeconds();
        if (s > 0 && s % 3600 == 0) return s / 3600 + "h";
        if (s > 0 && s % 60 == 0) return s / 60 + "m";
        return s + "s";
    }

    /**
     * Git's output split at {@code \r} (progress updates) and {@code \n}, without terminal escapes or
     * {@link OutputFormat#oneLine} controls (a remote's sideband text reaches the terminal). Keeps the latest segment and
     * the last {@link #TAIL_LINES} completed lines, each cut at {@link #MAX_LINE} characters.
     */
    static final class Tail extends OutputStream {
        private final ArrayDeque<String> lines = new ArrayDeque<>();
        /** The line being written, as bytes: {@code \r} and {@code \n} never occur inside a UTF-8 character. */
        private final ByteArrayOutputStream current = new ByteArrayOutputStream();
        // A \r just ended the current line: a progress update, unless a \n follows (ssh ends its lines so).
        private boolean carriageReturn;
        private volatile String latest;
        private volatile long chars;

        @Override
        public void write(int b) {
            write(new byte[] {(byte) b}, 0, 1);
        }

        // Under the lock, so textSoFar() sees a whole state, the unended line included.
        @Override
        public synchronized void write(byte[] bytes, int offset, int length) {
            for (int i = offset; i < offset + length; i++) accept(bytes[i]);
            chars += length;
        }

        /** Git's output ended: a last line without its {@code \n} still counts; a last progress update is already the latest. */
        synchronized void finish() {
            if (!carriageReturn) end(true);
        }

        private void accept(byte c) {
            if (carriageReturn) {
                carriageReturn = false;
                if (c == '\n') {
                    end(true);
                    return;
                }
                current.reset(); // it was a progress update, already shown
            }
            if (c == '\r') {
                carriageReturn = true;
                show();
            } else if (c == '\n') {
                show();
                end(true);
            } else if (current.size() <= LINE_BYTES) {
                current.write(c);
            }
        }

        /** {@code current} as the latest line, at once: a progress update is shown before what follows it is known. */
        private void show() {
            var line = clean(current.toString(StandardCharsets.UTF_8));
            if (!line.isEmpty()) latest = line;
        }

        /** {@code current} becomes a completed line when {@code complete}. */
        private synchronized void end(boolean complete) {
            var line = clean(current.toString(StandardCharsets.UTF_8));
            current.reset();
            if (line.isEmpty() || !complete) return;
            latest = line;
            lines.addLast(line);
            if (lines.size() > TAIL_LINES) lines.removeFirst();
        }

        static String clean(CharSequence raw) {
            // Scrubbed before the cut: a credential cut short of its '@' no longer looks like one.
            var line = GitCommandException.scrub(OutputFormat.oneLine(BuildOutput.guestText(raw.toString()))).strip();
            return line.length() > MAX_LINE ? line.substring(0, MAX_LINE - 1) + "…" : line;
        }

        String latest() { return latest; }
        long chars() { return chars; }

        /** The completed lines, then the progress line Git was showing when it stopped, if any. */
        synchronized String text() {
            var out = new ArrayList<>(lines);
            if (latest != null && (out.isEmpty() || !out.getLast().equals(latest))) out.add(latest);
            return String.join("\n", out);
        }

        /**
         * {@link #text()} for a Git that was stopped: a line it has not ended counts when it ends in blank
         * space, as a prompt does. Any other may be cut inside a credential, which is then not recognized
         * ({@link dev.incusspawn.config.Printed#unfinished}, #3597).
         */
        synchronized String textSoFar() {
            var unended = current.toString(StandardCharsets.UTF_8);
            boolean cut = !unended.isEmpty() && !Character.isWhitespace(unended.charAt(unended.length() - 1));
            var partial = carriageReturn || cut ? "" : clean(unended);
            if (partial.isEmpty()) return text();
            var out = new ArrayList<>(lines);
            out.add(partial);
            if (out.size() > TAIL_LINES) out.removeFirst();
            return String.join("\n", out);
        }
    }
}
