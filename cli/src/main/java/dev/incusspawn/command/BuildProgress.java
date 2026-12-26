package dev.incusspawn.command;

import dev.incusspawn.util.TerminalText;
import dev.incusspawn.config.ScrubbedText;
import dev.incusspawn.config.Printed;
import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.tool.DownloadCache;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.CpuInfo;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.TerminalProgress;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.function.Consumer;
import java.util.regex.Pattern;


/**
 * How a build shows its steps: dnf, single operations and self-reporting steps such as a
 * download as the seam's live step, and the per-step progress state the parallel block renders.
 */
final class BuildProgress {
    private static final Pattern DNF_PROGRESS_BAR = Pattern.compile("\\s+\\d+%\\s*\\|.*$");
    private static final Pattern RPM_VERSION = Pattern.compile("-\\d+:.*$");

    private BuildProgress() {}

    enum StepState { RUNNING, DONE, FAILED }

    /** Progress state for one repo's clone→prime pipeline. {@code activity} is the
     *  live verb shown while RUNNING (e.g. "Cloning", then "Priming"); {@code note}
     *  is a dim annotation shown on success; {@code detail} is a concise one-line
     *  error for the inline display; {@code log} is the full captured command output,
     *  shown on failure so the diagnostic isn't reduced to the single inline line;
     *  {@code step} names the step that failed for that output's heading, such as "prime",
     *  when it is not the batch's own verb, and {@code command} is the command it ran.
     *  The detail and log quote what a guest command printed, such as a prime the cloned
     *  repository controls, so neither holds anything that could drive a terminal wherever
     *  it is shown or saved ({@link BuildOutput#guestText}, #1588). Both become the failure
     *  report's, so each is scrubbed as it was printed and as it is shown when it is recorded
     *  ({@link SecretRedactor#scrubGuest}, #1878): only the raw text still shows some secrets.
     *  The command is the template's, and saved beside them, so it is scrubbed the same way
     *  ({@link RepoCloner#commandText}, #1886). */
    record StepProgress(StepState state, String activity, String note, boolean noteHighlight, String detail,
                        ScrubbedText log, String step, ScrubbedText command,
                        boolean templateCommandFailed) {
        StepProgress {
            activity = activity == null ? null : OutputFormat.oneLine(activity);
            note = note == null ? null : OutputFormat.oneLine(note);
            detail = detail == null ? null : OutputFormat.oneLine(SecretRedactor.scrubGuest(detail).text());
            step = step == null ? null : OutputFormat.oneLine(step);
        }

        static StepProgress running(String activity) { return new StepProgress(StepState.RUNNING, activity, null, false, null, null, null, null, false); }
        static StepProgress running(String activity, String detail) { return new StepProgress(StepState.RUNNING, activity, null, false, detail, null, null, null, false); }
        static StepProgress done(String note) { return new StepProgress(StepState.DONE, null, note, false, null, null, null, null, false); }
        static StepProgress doneHighlight(String note) { return new StepProgress(StepState.DONE, null, note, true, null, null, null, null, false); }
        static StepProgress failed(String detail, String log) { return failed(null, null, detail, log); }
        static StepProgress failed(String step, String command, String detail, String log) {
            var scrubbedLog = log == null ? null : SecretRedactor.scrubGuest(log);
            // A detail that ends in the log's last line, alone or after a prefix such as a prime's
            // "prime `cmd` failed: ", takes that line from the scrubbed log: alone, a key's last
            // line has no BEGIN header to be known by (#1882 review)
            if (detail != null && scrubbedLog != null) {
                var rawLast = lastShownLine(log);
                if (!rawLast.isEmpty() && detail.endsWith(rawLast)) {
                    detail = detail.substring(0, detail.length() - rawLast.length()) + scrubbedLog.lastFilledLine().text();
                }
            }
            return new StepProgress(StepState.FAILED, null, null, false, detail, scrubbedLog, step,
                    command == null ? null : RepoCloner.commandText(command), false);
        }

        /** This failure as one of a command the template declared ({@link IncusException#templateCommandFailed}). */
        StepProgress ofTemplateCommand(boolean failed) {
            return new StepProgress(state, activity, note, noteHighlight, detail, log, step, command, failed);
        }
    }

    /**
     * Run {@code work} as a live step whose dim detail is re-read from {@code detail} on every
     * frame, for steps that report their own progress. {@code work} records the outcome in
     * {@code state[0]}; a DONE note is shown beside the ✓ ({@code ✓ label (note)}).
     */
    static void runLiveStep(String label, java.util.function.Supplier<String> detail, String failureMessage,
                            Consumer<AtomicReferenceArray<StepProgress>> work) {
        runStep(label, StepProgress.running(""), detail, failureMessage, work);
    }

    /**
     * The one way a build's single step runs (#1791): the seam's live step, so every one-line
     * step is drawn by the same renderer. {@code work} runs here and records its outcome in
     * {@code state[0]}, which starts as {@code initial}; the detail beside the label is
     * {@code detail}'s, or the state's own when it is null. A thrown exception is a failure, with
     * its stack trace as the log. Done,
     * the step ends in its ✓ with the outcome's note beside it. Failed, it ends in its ✗, the end
     * of its log, if it has one, is a warning under it, and {@code failureMessage} is thrown with
     * the detail and all of the log for the failure report.
     */
    private static void runStep(String rawLabel, StepProgress initial, java.util.function.Supplier<String> detail,
                                String failureMessage, Consumer<AtomicReferenceArray<StepProgress>> work) {
        var label = TerminalText.line(rawLabel);  // it can hold definition text (#1610)
        // Read on the spinner's thread while the work records its progress on this one
        var state = new AtomicReferenceArray<StepProgress>(1);
        state.set(0, initial);
        BuildOutput.stepStart(label);
        java.util.function.Supplier<String> shown = detail != null ? detail : () -> state.get(0).detail();
        // No detail yet (a spinner's step starts without one) shows none, never "null"
        BuildOutput.bound().stepProgress(() -> {
            var now = shown.get();
            return now == null ? null : TerminalText.line(now);
        });
        try {
            work.accept(state);
        } catch (RuntimeException e) {
            state.set(0, StepProgress.failed(e.getMessage(), stackTrace(e)));
        } catch (Error e) {
            BuildOutput.abandonStep();
            throw e;
        }
        var progress = state.get(0);
        if (progress.state() == StepState.DONE) {
            var note = blankToNull(progress.note());
            BuildOutput.stepDone(note == null ? null : TerminalText.line(note));
            return;
        }
        BuildOutput.stepBreak();
        var stepDetail = blankToNull(progress.detail());
        var failure = new IncusException(failureMessage + (stepDetail == null ? "" : ": " + stepDetail))
                .withTemplateCommandFailed(progress.templateCommandFailed());
        var hasLog = progress.log() != null && !progress.log().isBlank();
        // The log is guest text, made safe already; the report keeps what the warning leaves out
        var tail = hasLog ? TerminalText.lastOf(TerminalText.guestLines(progress.log())) : new TerminalText[0];
        // Without a log, the exception says all there is, and the command reports it
        if (!hasLog) throw failure;
        // A detail that is the log's last line is said once, under the warning
        var last = tail[tail.length - 1].text().strip();
        BuildOutput.warn(stepDetail == null || stepDetail.equals(last) ? TerminalText.format("%s failed", label)
                : TerminalText.format("%s failed: %s", label, TerminalText.line(stepDetail)), tail);
        throw failure.withStepOutput(label.text() + " failed:\n" + progress.log().text().strip() + "\n\n");
    }

    private static String blankToNull(String text) {
        return text == null || text.isEmpty() ? null : text;
    }

    /**
     * What a download is doing, recorded by {@link DownloadCache} as it happens and turned
     * into text only when the spinner redraws, so a chunk costs a few field writes.
     */
    static final class TransferProgress implements DownloadCache.Listener {
        // Set when the body starts, so re-hashing a stale cached copy and connecting do not
        // count against the rate or the time left.
        private volatile long start;
        // Where the body started from: a resumed attempt continues bytes an earlier one fetched,
        // which the rate must not count
        private volatile long from;
        private volatile String phase = "connecting";
        private volatile long bytes;
        private volatile long total = -1;
        private volatile boolean fetched;
        // Whether this one watches another download it waits for, since when, and how far that one was then
        private volatile boolean watching;
        private volatile long watchStart;
        private volatile long watchFrom;

        @Override
        public void verifyingCached() {
            phase = "verifying cached copy";
        }

        @Override
        public void received(long bytes, long total) {
            if (start == 0) {
                start = System.nanoTime();
                from = bytes;
            }
            this.bytes = bytes;
            this.total = total;
            fetched = true;
            phase = null;
        }

        @Override
        public void retrying(String reason, int attempt, int attempts) {
            // The next attempt resumes or starts from byte 0; either way its rate and time left
            // must not count the failed one or the pause.
            start = 0;
            bytes = 0;
            total = -1;
            phase = reason + ", retrying (attempt " + attempt + " of " + attempts + ")";
        }

        @Override
        public void verifying() {
            phase = "verifying checksum";
        }

        @Override
        public void waitingForAnother() {
            // A new wait: its rate counts from its own first report, never an earlier wait's
            watching = false;
            phase = "waiting for another isx process downloading it";
        }

        /**
         * The download this one waits for, fetched ahead (#2411) or by another process: shown as
         * its own transfer from where it is, its rate counted from when this one began to watch.
         */
        @Override
        public void anotherReceived(long bytes, long total) {
            if (!watching) {
                watchStart = System.nanoTime();
                watchFrom = bytes;
                watching = true;
            }
            phase = "another isx download: " + describeTransfer(bytes, watchFrom, total, System.nanoTime() - watchStart);
        }

        /** Whether the body was fetched (or copied from a {@code file://} URL) rather than reused from the cache. */
        boolean fetched() {
            return fetched;
        }

        String detail() {
            var p = phase;
            return p != null ? p : describeTransfer(bytes, from, total, System.nanoTime() - start);
        }

        /** The size of a finished download, e.g. {@code 1.9 GB}: the step's line gives the time it took. */
        String size() {
            return CleanCommand.formatSize(bytes);
        }
    }

    /**
     * {@code 42%  812.0 MB / 1.9 GB  3.1 MB/s  4m 30s left}, or just the size and rate when the
     * server sent no length. The rate counts the bytes since {@code from} (where a resumed download
     * started), and waits for a full second of data, since the first chunks alone would project a
     * wildly wrong one.
     */
    static String describeTransfer(long bytes, long from, long total, long elapsedNanos) {
        var sb = new StringBuilder();
        if (total > 0) {
            sb.append(Math.min(100, bytes * 100 / total)).append("%  ")
                    .append(CleanCommand.formatSize(bytes)).append(" / ").append(CleanCommand.formatSize(total));
        } else {
            sb.append(CleanCommand.formatSize(bytes));
        }
        if (elapsedNanos >= 1_000_000_000L && bytes > from) {
            double perSecond = (bytes - from) / (elapsedNanos / 1e9);
            sb.append("  ").append(CleanCommand.formatSize((long) perSecond)).append("/s");
            if (total > bytes) {
                sb.append("  ").append(formatDuration((long) ((total - bytes) / perSecond * 1e9))).append(" left");
            }
        }
        return sb.toString();
    }

    /** {@code 42s}, {@code 5m 12s} or {@code 1h 03m}. */
    static String formatDuration(long nanos) {
        long seconds = nanos / 1_000_000_000L;
        if (seconds < 60) return seconds + "s";
        if (seconds < 3600) return (seconds / 60) + "m " + String.format("%02ds", seconds % 60);
        return (seconds / 3600) + "h " + String.format("%02dm", (seconds % 3600) / 60);
    }

    /**
     * Shared dnf options that do not depend on the host: keep the download cache and
     * cap metadata refresh. {@code max_parallel_downloads} is added at run time in
     * {@link #dnfUpdateCommand} from {@link CpuInfo#logicalCores()} so the
     * native image never bakes the builder's core count into the image heap.
     */
    private static final String[] DNF_STATIC_OPTS = {
            "--setopt=keepcache=true",
            "--setopt=metadata_expire=3600",
    };

    /** What a build adds to them: its packages come without their docs. */
    private static final String DNF_NO_DOCS = "--setopt=tsflags=nodocs";

    /** Build a full {@code dnf} command line: {@code dnf <shared opts> <rest>}, without the packages' docs. */
    static String[] dnfCommand(String... rest) {
        var cmd = new ArrayList<>(List.of(dnfUpdateCommand(rest)));
        cmd.add(1, DNF_NO_DOCS);
        return cmd.toArray(String[]::new);
    }

    /**
     * {@link #dnfCommand} for updating a template, which may hold docs its own steps installed: it
     * leaves docs alone, since an upgrade without them deletes those the old version installed.
     */
    static String[] dnfUpdateCommand(String... rest) {
        var cmd = new ArrayList<String>(1 + DNF_STATIC_OPTS.length + 1 + rest.length);
        cmd.add("dnf");
        cmd.addAll(List.of(DNF_STATIC_OPTS));
        // Bounded to dnf's practical ceiling (20) and scaled to the host's logical cores;
        // the download phase is the only parallelizable part; the rpm transaction is serial.
        cmd.add("--setopt=max_parallel_downloads=" + Math.min(20, Math.max(8, CpuInfo.logicalCores())));
        cmd.addAll(List.of(rest));
        return cmd.toArray(String[]::new);
    }

    /**
     * Build a {@code dnf} command line with only the host-independent options (no
     * {@code max_parallel_downloads}), for single-package static commands such as
     * {@link GuestFlushes#INSTALL} that stay build-time constants.
     */
    static String[] dnfStaticCommand(String... rest) {
        var cmd = new ArrayList<String>(2 + DNF_STATIC_OPTS.length + rest.length);
        cmd.add("dnf");
        cmd.addAll(List.of(DNF_STATIC_OPTS));
        cmd.add(DNF_NO_DOCS);
        cmd.addAll(List.of(rest));
        return cmd.toArray(String[]::new);
    }

    /** Drops the metadata a failed dnf command may have read stale, before its retry as {@link #refreshing}. */
    static final String DNF_CLEAN_METADATA = "dnf clean metadata";

    /** {@code dnfCommand}, a whole {@code dnf} command line, reading its metadata afresh. */
    static String[] refreshing(String... dnfCommand) {
        var retry = new ArrayList<>(List.of(dnfCommand));
        retry.add(1, "--refresh");
        return retry.toArray(String[]::new);
    }

    /** dnf5's non-TTY per-step progress line, e.g.
     *  {@code [3/6] Installing setup-0:2.15.0-28.fc  100% | 26 MiB/s | ...} or a
     *  download line {@code [1/2] filesystem-0:3.18-52.fc44.aarch64  100% | ...}.
     *  Group 1/2 are the counters, group 3 is the action+package (dnf truncates it
     *  to its assumed 80-col width). */
    private static final Pattern DNF_STEP = Pattern.compile("^\\[(\\d+)/(\\d+)]\\s+(.*)$");

    /**
     * Run a dnf command as a live step. dnf's verbose output is streamed through a
     * parser (not echoed to the terminal) so the step's detail can show live
     * "N/M — current package" feedback from dnf's own progress lines,
     * keeping isx's warnings visible instead of buried in a flood. On failure it
     * clears metadata and retries once with {@code --refresh}; if that also fails
     * the end of the captured output is a warning and {@code failureMessage} is thrown with all of it.
     *
     * @param flushes the build's flushes, dropped before its first transaction
     * @param label the full phrase for the step (e.g. "Installing base packages")
     */
    static void runDnf(GuestFlushes flushes, Container container, String label, String failureMessage, String... args) {
        flushes.beforeTransaction();
        runStep(label, StepProgress.running("", "starting"), null, failureMessage, state -> dnfWork(container, args, state, false));
    }

    /** {@link #runDnf} for the packages a template and its tools list, whose failure a change to the template may fix. */
    static void runTemplateDnf(GuestFlushes flushes, Container container, String label, String failureMessage, String... args) {
        flushes.beforeTransaction();
        runStep(label, StepProgress.running("", "starting"), null, failureMessage, state -> dnfWork(container, args, state, true));
    }

    /** The install/retry work for {@link #runDnf} and {@link #runTemplateDnf}, recording progress in {@code state[0]}. */
    private static void dnfWork(Container container, String[] args, AtomicReferenceArray<StepProgress> state,
                                boolean forTemplate) {
        var log = new StringBuilder();
        int code = container.execLines(line -> onDnfLine(line, log, state), args);
        if (code == 0) {
            state.set(0, StepProgress.done(null));
            return;
        }
        // Metadata may be stale — clear it and retry once with --refresh.
        state.set(0, StepProgress.running("", "retrying with --refresh"));
        container.sh(DNF_CLEAN_METADATA);
        var retryLog = new StringBuilder();
        int retryCode = container.execLines(line -> onDnfLine(line, retryLog, state),
                refreshing(args));
        if (retryCode == 0) {
            state.set(0, StepProgress.done("succeeded after refresh"));
        } else {
            var out = retryLog.toString();
            state.set(0, StepProgress.failed(dnfFailureLine(out), out)
                    .ofTemplateCommand(forTemplate && Container.exitedWithError(retryCode)));
        }
    }

    /** What dnf 5 ends a failure with: advice, after the line that says why it failed. */
    private static final String DNF_ADVICE = "\nYou can try to add to command line:";

    /**
     * The line of a failed dnf's output that says why it failed. Its last line is the advice dnf
     * adds below it, such as "--skip-unavailable to skip unavailable packages", which the build's
     * error quoted as the cause (#2542).
     */
    static String dnfFailureLine(String out) {
        var advice = out.indexOf(DNF_ADVICE);
        return lastNonEmptyLine(advice < 0 ? out : out.substring(0, advice)).text();
    }

    /** Accumulate a streamed dnf line into {@code log} and, if it's a progress line,
     *  update the spinner's live detail to "N/M — package". */
    static void onDnfLine(String line, StringBuilder log, AtomicReferenceArray<StepProgress> state) {
        synchronized (log) { log.append(line).append('\n'); }
        var m = DNF_STEP.matcher(line.strip());
        if (!m.matches()) return;
        // Drop the trailing "100% | rate | size | time" progress bar. dnf truncates
        // the action/package to a fixed column, so there may be only a single space
        // before the percentage — key off the "<n>% |" shape, not the spacing.
        var body = DNF_PROGRESS_BAR.matcher(m.group(3)).replaceAll("").strip();
        if (body.isEmpty() || body.equals("Total")) return; // skip the download subtotal line
        state.set(0, StepProgress.running("", m.group(1) + "/" + m.group(2) + "  " + shortenNevra(body)));
    }

    /** dnf's non-TTY column truncates the version/arch tail off each NEVRA anyway, and the
     *  version is just noise in a live progress line, so reduce {@code name-epoch:ver-rel.arch}
     *  to its bare package name (everything before the {@code -<epoch>:} marker). Action-only
     *  lines ("Verify package files") and names truncated before the epoch are left untouched. */
    static String shortenNevra(String body) {
        return RPM_VERSION.matcher(body).replaceFirst("");
    }

    /**
     * Run a single operation as a live step, its output captured rather than streamed.
     * {@code work} performs it and records the final {@link StepProgress} in {@code state[0]}; a
     * {@code running(...)} detail set meanwhile shows beside the label. Failed, the end of the
     * captured log is a warning and {@code failureMessage} is thrown with all of it.
     */
    static void runWithSpinner(String label, String failureMessage, Consumer<AtomicReferenceArray<StepProgress>> work) {
        runStep(label, StepProgress.running(""), null, failureMessage, work);
    }

    /** Render a throwable's stack trace to a string for a failed step's captured log. */
    private static String stackTrace(Throwable t) {
        var sw = new java.io.StringWriter();
        t.printStackTrace(new java.io.PrintWriter(sw));
        return sw.toString();
    }

    /** Turn a captured exec result into a terminal {@link StepProgress}. */
    static StepProgress stepFrom(IncusClient.ExecResult result) {
        if (result.success()) return StepProgress.done(null);
        var combined = combinedOutput(result);
        return StepProgress.failed(lastNonEmptyLine(combined).text(), combined);
    }

    /** Render one animated progress line, aligned across running/done/failed states.
     *  The running verb comes from the live state ({@code activity}) so a task can
     *  advance through phases (e.g. Cloning → Priming) within one line. The label and
     *  context can quote definition text, such as a repository's URL, so they are shown as
     *  text (#1610). */
    static String formatStepLine(String label, String dimContext, StepProgress progress, int frame,
                                 String doneWord) {
        label = OutputFormat.oneLine(label);
        var runningWord = progress.activity() != null ? progress.activity() : "Working";
        var sb = new StringBuilder(BuildOutput.indent());
        switch (progress.state()) {
            case RUNNING -> sb.append(TerminalProgress.SPINNER[frame % TerminalProgress.SPINNER.length])
                    .append(" \033[2m").append(padStatus(runningWord)).append("\033[0m "); // raw ANSI: animated line
            case DONE    -> sb.append("\033[32m✓\033[0m \033[2m").append(padStatus(doneWord)).append("\033[0m "); // raw ANSI: animated line
            case FAILED  -> sb.append("\033[31m✗ ").append(padStatus("Failed")).append("\033[0m "); // raw ANSI: animated line
        }
        sb.append(label);
        // Live detail before the context, so a long URL is what a narrow terminal cuts off.
        if (progress.state() == StepState.RUNNING && progress.detail() != null && !progress.detail().isEmpty()) {
            sb.append("  \033[2m").append(progress.detail()).append("\033[0m"); // raw ANSI: animated line
        }
        if (dimContext != null && !dimContext.isEmpty()) {
            sb.append(" \033[2m(").append(OutputFormat.oneLine(dimContext)).append(")\033[0m"); // raw ANSI: animated line
        }
        if (progress.state() == StepState.DONE && progress.note() != null && !progress.note().isEmpty()) {
            if (progress.noteHighlight()) {
                sb.append(" \033[1m").append(progress.note()).append("\033[0m"); // raw ANSI: animated line
            } else {
                sb.append(" \033[2m").append(progress.note()).append("\033[0m"); // raw ANSI: animated line
            }
        }
        if (progress.state() == StepState.FAILED && progress.detail() != null && !progress.detail().isEmpty()) {
            sb.append("  \033[31m").append(progress.detail()).append("\033[0m"); // raw ANSI: animated line
        }
        return sb.toString();
    }

    private static String padStatus(String word) {
        return word.length() >= 8 ? word : word + " ".repeat(8 - word.length());
    }

    /** Full captured output (stdout + stderr) of an exec, for a scrub before it is surfaced on failure. */
    static String combinedOutput(IncusClient.ExecResult result) {
        var out = result.stdout().strip();
        var err = result.stderr().strip();
        if (out.isBlank()) return err.toScrub().strip();
        if (err.isBlank()) return out.toScrub().strip();
        return Printed.join(out, Printed.of("\n"), err).toScrub().strip();
    }

    /**
     * Last non-empty line of a guest's output as the build log saves it, or "" if none: a last
     * line holding only colour or a title escape is not the one that says what failed. It is
     * taken from the whole output scrubbed as printed and as shown, since a caller may quote it
     * where no {@link StepProgress} scrubs it, and alone a key's last line has no BEGIN header to
     * be known by ({@link SecretRedactor#scrubGuest}, #1890).
     */
    static ScrubbedText lastNonEmptyLine(String text) {
        return SecretRedactor.scrubGuest(text).lastFilledLine();
    }

    /** Last non-empty line of some text as a terminal shows it, or "" if none. */
    private static String lastShownLine(String text) {
        if (text == null || text.isEmpty()) return "";
        String last = "";
        for (var line : BuildOutput.guestText(text).split("\n")) {
            var trimmed = line.strip();
            if (!trimmed.isEmpty()) last = trimmed;
        }
        return last;
    }
}
