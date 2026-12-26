package dev.incusspawn.incus;

import dev.incusspawn.config.Printed;
import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Interrupts;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;

import java.time.Duration;
import java.util.function.Supplier;

/**
 * A handle to a specific Incus container, providing a convenient API
 * for running commands and managing files inside it. How long its commands are waited on is
 * chosen when it is made: {@link #forBuildSteps} for a build's own steps, {@link #within} a limit
 * for anything else (#3193, design/host-processes.md "Guest commands take a time limit too").
 */
public class Container {

    private final IncusClient incus;
    private final String name;
    private final Output out;
    private final CommandLog log;
    private String architecture;
    private MachineType machineType;

    /**
     * How long each command waits, or {@code null} for a build step's, which runs as long as it
     * needs ({@link GuestExec#BUILD_STEP}). Chosen once, by the factory that names it, so every
     * helper below runs its command through {@link GuestExec} with that choice (#3193).
     */
    private final Duration limit;

    private Container(IncusClient incus, String name, Output out, CommandLog log, Duration limit) {
        this.incus = incus;
        this.name = name;
        this.out = out;
        this.log = log;
        this.limit = limit;
    }

    /**
     * A container whose commands are a build's or a template update's own steps, each waited on
     * for as long as it runs, with failed commands' output going to whoever owns the terminal.
     */
    public static Container forBuildSteps(IncusClient incus, String name) {
        return forBuildSteps(incus, name, BuildOutput.bound());
    }

    /** {@link #forBuildSteps(IncusClient, String)}, reporting failed commands' output to {@code out}. */
    public static Container forBuildSteps(IncusClient incus, String name, Output out) {
        return forBuildSteps(incus, name, out, CommandLog.NONE);
    }

    /** A build's container, which also keeps the commands its definitions declared in {@code log}. */
    public static Container forBuildSteps(IncusClient incus, String name, Output out, CommandLog log) {
        return new Container(incus, name, out, log, null);
    }

    /**
     * A container whose every command is killed once {@code limit} has passed, failing with
     * {@link ExecTimeLimitException}: for work outside a build, such as a start's account
     * re-derive, that a guest's root must not be able to hold forever. Captured output is bounded
     * at what a build step's keeps of each stream ({@code CapturedOutput.KEPT}), so a guest file a
     * tool's setup reads whole on a build, such as a settings file it merges into, is read whole here too.
     */
    public static Container within(IncusClient incus, String name, Output out, Duration limit) {
        return new Container(incus, name, out, CommandLog.NONE, java.util.Objects.requireNonNull(limit));
    }

    /** The first two stages of every command here: this container's limit, then the command. */
    private GuestExec.CommandStage guest() {
        var exec = GuestExec.in(incus, name);
        return limit == null ? exec.unbounded(GuestExec.BUILD_STEP) : exec.within(limit);
    }

    /** What {@code command} printed, whole for a bounded one, its ends for a build step's. */
    private IncusClient.ExecResult captured(GuestExec.OutputStage command) {
        return (limit == null ? command.captureEnds() : command.capture(CapturedOutput.KEPT)).orThrow();
    }

    /** Where this container reports what a failed command printed. */
    public Output out() {
        return out;
    }

    /**
     * The failure of a command that printed {@code result}: a warning to {@code out} with the end
     * of what it printed, scrubbed and shown as text, since a tool's run step or an install script decides that
     * (#1588), and the exception to throw, carrying all of it for the build's failure report, which
     * keeps what the warning's {@link BuildOutput#FAILED_OUTPUT_LINES} leave out, scrubbed as the
     * output was printed and as it is shown ({@link SecretRedactor#scrubGuest}, #1878).
     */
    public static IncusException failed(Output out, TerminalText title, String message, IncusClient.ExecResult result) {
        var streams = BuildOutput.guestStreams(result.stdout(), result.stderr());
        var failure = new IncusException(message);
        if (streams.length == 0) return failure;
        out.warn(title, TerminalText.lastOf(TerminalText.guestLines(Printed.join(streams).scrubbed())));
        // Under its title, and set apart from the diagnostics the failure report adds after it
        var printed = Printed.join(Printed.of(title.text() + "\n"), Printed.join(streams));
        return failure.withStepOutput(printed.scrubbed().text() + "\n");
    }

    public String name() {
        return name;
    }

    /** The Incus machine type (container or VM). Cached after first lookup. */
    public MachineType machineType() {
        if (machineType == null) {
            machineType = incus.machineType(name);
        }
        return machineType;
    }

    /** Exit status of a {@link #waitUntil} whose limit passed, which is {@code timeout}'s. */
    public static final int WAIT_TIMED_OUT = 124;

    /**
     * Shell that waits until {@code test}, a guest command such as {@code mountpoint -q}, succeeds
     * on {@code path}, exiting {@link #WAIT_TIMED_OUT} after {@code seconds}. {@code timeout} bounds
     * the loop on the monotonic clock.
     */
    public static String waitUntil(String test, String path, int seconds) {
        return "timeout " + seconds + " sh -c 'until " + test + " \"$1\"; do sleep 0.1; done' sh " + shellQuote(path);
    }

    /**
     * Shell that unmounts {@code path} if it is a mount point, and succeeds either way. A VM's share
     * is mounted by incus-agent and goes away some time after its device's removal returned, so it is
     * unmounted in the guest before the device is removed.
     */
    public static String unmountIfMounted(String path) {
        var quoted = shellQuote(path);
        return "mountpoint -q " + quoted + " && umount " + quoted + "; true";
    }

    /**
     * A host directory shared read-only with a running guest by {@link #shareHostDirectory}, mounted
     * for as long as this is open. {@link #close} is best effort and never throws, also on an
     * interrupted thread, so it does not hide why the work on the share failed.
     */
    public interface SharedDirectory extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * Shares {@code hostSource} read-only at {@code path} of the running guest, returning once it is
     * mounted there. A VM's incus-agent mounts and unmounts a hot-plugged share some time after Incus
     * answered, so attaching, waiting, unmounting and detaching are this one operation: a caller
     * cannot use the share too early or leave it behind for the next one at the same path (#3706).
     * {@code path} is the share's alone: it is removed before and after. {@code who} says who may
     * have the directory.
     */
    public SharedDirectory shareHostDirectory(String deviceName, HostShare who, String hostSource, String path) {
        // What cannot be removed is an earlier share still mounted, which would pass for the new one
        exec("rm", "-rf", path).assertSuccess("Failed to clear " + path + " in " + name);
        SharedDirectory share = () -> Interrupts.heldAside(() -> {
            try { sh(unmountIfMounted(path)); } catch (Exception ignored) {}
            try { incus.deviceRemove(name, deviceName); } catch (Exception ignored) {}
            try { exec("rm", "-rf", path); } catch (Exception ignored) {}
        });
        try {
            incus.deviceAdd(name, deviceName, "disk", who, "source=" + hostSource, "path=" + path, "readonly=true");
            awaitMounted(path);
            return share;
        } catch (RuntimeException e) {
            // Also after a refused add, which Incus may have applied before its answer was lost
            share.close();
            throw e;
        }
    }

    private void awaitMounted(String path) {
        if (Thread.currentThread().isInterrupted()) {
            throw new IncusException("Interrupted waiting for " + path + " in " + name);
        }
        var result = sh("if command -v mountpoint >/dev/null 2>&1; then " + waitUntil("mountpoint -q", path, 15)
                + "; else " + waitUntil("test -e", path, 15) + "; fi");
        if (result.exitCode() == WAIT_TIMED_OUT) {
            throw new IncusException("Timed out waiting for " + path + " in " + name);
        }
        requireSuccess(result, "Failed to wait for " + path + " in " + name);
    }

    /** Run a command as root. Returns the result for inspection. */
    public IncusClient.ExecResult exec(String... command) {
        return captured(guest().root(command));
    }

    /** Run a shell snippet (sh -c) as root. */
    public IncusClient.ExecResult sh(String script) {
        return captured(guest().root("sh", "-c", script));
    }

    /** The exit of {@link #readIfPresent} when nothing is at the path, which {@code cat} never returns. */
    public static final int ABSENT = 100;

    /** Reads what {@code $1} names: exit {@link #ABSENT} when nothing is there, else {@code cat}'s. */
    public static final String READ_IF_PRESENT = "[ -e \"$1\" ] || exit " + ABSENT + "; exec cat -- \"$1\"";

    /**
     * A guest file's content, as root, or exit {@link #ABSENT} when there is none: one exec rather
     * than a check and a read. The path is an argument, never written into the script.
     */
    public IncusClient.ExecResult readIfPresent(String path) {
        return captured(guest().root("sh", "-c", READ_IF_PRESENT, "sh", path));
    }

    /** Run a command as root with inherited IO (visible output). Fails on non-zero exit. */
    public void runInteractive(String failureMessage, String... command) {
        var result = guest().root(command).terminal().orThrow();
        if (!result.success()) throw new IncusException(result.failure(failureMessage));
    }

    /** Run a command as root, suppressing output. On failure, reports the captured output before throwing. */
    public void runQuiet(String failureMessage, String... command) {
        requireSuccess(exec(command), failureMessage);
    }

    /** Throws {@link #failed} for a result that did not succeed. */
    private void requireSuccess(IncusClient.ExecResult result, String failureMessage) {
        if (!result.success()) {
            throw failed(out, TerminalText.literal("The failed command printed:"), result.failure(failureMessage), result);
        }
    }

    /** {@link #requireSuccess} for a command a definition declared, whose own failure may be the definition's. */
    private void requireDeclaredSuccess(IncusClient.ExecResult result, String failureMessage) {
        try {
            requireSuccess(result, failureMessage);
        } catch (IncusException e) {
            throw e.withTemplateCommandFailed(exitedWithError(result.exitCode()));
        }
    }

    /**
     * Whether {@code exitCode} is a command's own failure: not a missing one, which is isx's, nor
     * SIGKILL's 137, which the guest or its host running out of memory gives.
     */
    public static boolean exitedWithError(int exitCode) {
        return exitCode > 0 && exitCode != 137;
    }

    /**
     * Run {@code script}, which a definition declared for {@code step}, as root, and record it with
     * what it printed in this container's {@link CommandLog} (#1742). On failure, reports the
     * captured output before throwing, as {@link #runQuiet}.
     */
    public void runDeclared(String step, String script, String failureMessage) {
        requireDeclaredSuccess(declared(step, script, () -> sh(script)), failureMessage);
    }

    /** {@link #runDeclared}, in {@code user}'s login shell, as {@link #runAsUserQuiet}. */
    public void runDeclaredAsUser(String step, String user, String script, String failureMessage) {
        requireDeclaredSuccess(shDeclaredAsUser(step, user, script), failureMessage);
    }

    /** {@link #shAsUser} of a command a definition declared, recorded as {@link #runDeclared} records it. */
    public IncusClient.ExecResult shDeclaredAsUser(String step, String user, String script) {
        return declared(step, script, () -> shAsUser(user, script));
    }

    /**
     * The result of {@code run}, which runs {@code script} a definition declared for {@code step},
     * recorded in this container's {@link CommandLog}. One that throws is recorded too, as exit
     * status -1 with why, since it may be the command the build failed on.
     */
    public IncusClient.ExecResult declared(String step, String script, Supplier<IncusClient.ExecResult> run) {
        long start = System.nanoTime();
        IncusClient.ExecResult result;
        try {
            result = run.get();
        } catch (RuntimeException e) {
            // What it printed before it failed, when the exception carries that, then why
            var printed = e instanceof IncusException ie && ie.stepOutput() != null ? ie.stepOutput() : "";
            var why = e.getMessage() == null ? e.getClass().getName() : e.getMessage();
            try {
                log.record(step, script, new IncusClient.ExecResult(-1, "", printed + "isx could not run it: " + why),
                        Duration.ofNanos(System.nanoTime() - start));
            } catch (RuntimeException recording) {
                // The exec's failure is the one to report
                e.addSuppressed(recording);
            }
            throw e;
        }
        log.record(step, script, result, Duration.ofNanos(System.nanoTime() - start));
        return result;
    }

    /**
     * Run a command as root, streaming each output line (stdout and stderr) to
     * {@code lineSink} instead of the terminal. Returns the exit code. The sink is
     * invoked from the exec reader thread(s), so it must be thread-safe.
     */
    public int execLines(java.util.function.Consumer<String> lineSink, String... command) {
        try (var out = new dev.incusspawn.util.LineOutputStream(lineSink);
             var err = new dev.incusspawn.util.LineOutputStream(lineSink)) {
            int code = -1;
            try {
                code = guest().root(command).stream(out, err).orThrow().exitCode();
                return code;
            } finally {
                if (code == -1) { // how it ended is unknown, so its output may have been lost before its end
                    out.dropUnfinishedLine();
                    err.dropUnfinishedLine();
                }
            }
        }
    }

    /** Run a shell snippet as a specific user with a login shell. Returns the result for inspection. */
    public IncusClient.ExecResult shAsUser(String user, String script) {
        return captured(guest().loginShell(user, script));
    }

    /** Run a shell snippet as a specific user with a login shell. Fails on non-zero exit. */
    public void runAsUser(String user, String script, String failureMessage) {
        var result = guest().loginShell(user, script).terminal().orThrow();
        if (!result.success()) throw new IncusException(result.failure(failureMessage));
    }

    /** Run a shell snippet as a specific user, suppressing output. On failure, reports the captured output before throwing. */
    public void runAsUserQuiet(String user, String script, String failureMessage) {
        requireSuccess(shAsUser(user, script), failureMessage);
    }

    /** Install packages via dnf. */
    public void dnfInstall(String failureMessage, String... packages) {
        var command = new String[packages.length + 3];
        command[0] = "dnf";
        command[1] = "install";
        command[2] = "-y";
        System.arraycopy(packages, 0, command, 3, packages.length);
        runInteractive(failureMessage, command);
    }

    /** Default heredoc delimiter; lengthened if the content itself contains it. */
    private static final String HEREDOC_MARKER = "INCUS_EOF";

    /**
     * Write content to a file inside the container, creating parent directories if needed.
     * Leading and trailing whitespace is stripped, and the file is written with a single
     * trailing newline.
     */
    public void writeFile(String path, String content) {
        sh(writeFileScript(path, content)).assertSuccess("Failed to write file in container: " + path);
    }

    /** The shell {@link #writeFile} runs, for a caller that writes several files in one exec. */
    public static String writeFileScript(String path, String content) {
        // Not an && list: set -e in a caller's script would let a failed mkdir pass unnoticed
        return heredoc("mkdir -p \"$(dirname " + shellQuote(path) + ")\" || exit 1; cat > " + shellQuote(path),
                content.strip());
    }

    /**
     * {@code command} fed {@code content} verbatim on stdin, as a quoted heredoc. The result
     * ends with the delimiter line and no newline, so a caller continuing the script starts
     * the next command on a new line.
     */
    public static String heredoc(String command, String content) {
        var marker = heredocMarker(content);
        return command + " << '" + marker + "'\n" + content + "\n" + marker;
    }

    /**
     * Pick a delimiter that no line of {@code content} equals. Content reaching here is
     * often user-authored (tool {@code files:} blocks, template env, skills, agent notes),
     * so a fixed delimiter could be closed early by the content itself — truncating the
     * file and running its remainder as shell. Extending the marker keeps the content
     * byte-for-byte intact, unlike escaping it.
     */
    private static String heredocMarker(String content) {
        var marker = HEREDOC_MARKER;
        while (containsLine(content, marker)) {
            marker += "_";
        }
        return marker;
    }

    private static boolean containsLine(String content, String marker) {
        for (var line : content.split("\n", -1)) {
            if (line.equals(marker)) return true;
        }
        return false;
    }

    /**
     * A shell command that owns {@code path} and everything below it to {@code owner}, except the
     * mount points below it and what they hold, which belong to the host: a read-only host
     * resource under the path makes {@code chown -R} fail even where the owner already matches.
     * Symlinks are owned themselves, never their targets. A failure anywhere else fails the
     * command. User creation runs it on the home (design/host-resources.md "The agent's home may
     * already exist"), and {@link #chown} once {@code chown -R} has failed.
     */
    public static String chownOutsideMounts(String path, String owner) {
        var p = shellQuote(path);
        var o = shellQuote(owner);
        return "chown -h -- " + o + " " + p + " && find " + p
                + " -mindepth 1 -exec mountpoint -q {} \\; -prune -o -exec chown -h -- " + o + " {} +";
    }

    /**
     * Set ownership recursively, failing when the path itself or anything below it outside a
     * mount cannot be owned. Only when {@code chown -R} fails is the tree walked again around the
     * mounts below the path ({@link #chownOutsideMounts}), so the usual case stays one exec.
     */
    public void chown(String path, String owner) {
        if (exec("chown", "-R", owner, path).success()) return;
        sh(chownOutsideMounts(path, owner)).assertSuccess("Failed to chown " + path);
    }

    /** The shell for what {@link #chown} does, for a caller that owns a path within a longer script. */
    public static String chownScript(String path, String owner) {
        // exit 1: set -e in a caller's script would let a chown that fails inside the braces pass unnoticed
        return "chown -R -- " + shellQuote(owner) + " " + shellQuote(path) + " 2>/dev/null || { "
                + chownOutsideMounts(path, owner) + "; } || exit 1";
    }

    /** Push a directory recursively into the container. */
    public void filePushRecursive(String sourceDir, String destPath) {
        incus.filePushRecursive(sourceDir, name, destPath);
    }

    /** Push a host directory into the container as {@code destPath} itself, whatever its own name. */
    public void filePushDirectory(String sourceDir, String destPath) {
        incus.filePushDirectory(sourceDir, name, destPath);
    }

    /** Push a single file into the container at the exact destination path. */
    public void filePush(String sourcePath, String destPath) {
        incus.filePush(sourcePath, name, destPath);
    }

    /** Append a line to agentuser's .bashrc. */
    public void appendToProfile(String line) {
        sh("printf '%s\\n' " + shellQuote(line) + " >> /home/agentuser/.bashrc")
                .assertSuccess("Failed to append to /home/agentuser/.bashrc");
    }

    /** Get the container's architecture (e.g. "x86_64", "aarch64"). Cached after first lookup. */
    public String getArchitecture() {
        if (architecture == null) {
            architecture = incus.getInstanceArchitecture(name);
        }
        return architecture;
    }

    public static String shellQuote(String value) {
        return "'" + java.util.Objects.requireNonNull(value, "value").replace("'", "'\"'\"'") + "'";
    }
}
