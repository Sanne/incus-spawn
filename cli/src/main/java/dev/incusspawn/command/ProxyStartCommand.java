package dev.incusspawn.command;

import dev.incusspawn.config.Printed;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.RollingLog;
import dev.incusspawn.util.Subprocess;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.Environment;
import dev.incusspawn.proxy.ProxyConfig;
import dev.incusspawn.proxy.ProxyHealthCheck;
import dev.incusspawn.proxy.ProxyService;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Option;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static dev.incusspawn.util.TerminalText.each;
import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;
import static dev.incusspawn.util.TerminalText.literal;
import static dev.incusspawn.util.TerminalText.styled;

@CommandDefinition(
        name = "start",
        description = "Start the proxy: as its service when one is installed, otherwise in this terminal",
        generateHelp = true
)
public class ProxyStartCommand extends BaseCommand {

    @Option(name = "port", description = "Port the proxy serves instances on (default: 18443)",
            defaultValue = {"" + ProxyConfig.DEFAULT_MITM_PORT})
    int port;

    @Option(name = "health-port", description = "Port of the proxy's health check (default: 18080)",
            defaultValue = {"" + ProxyConfig.DEFAULT_HEALTH_PORT})
    int healthPort;

    @Option(name = "gateway-ip", description = "The bridge address, where instances reach the proxy, for when Incus cannot report it (on macOS, the VM's bridge)")
    String gatewayIpOption;

    @Option(name = "debug", description = "Log every API request and response in full, to inspect the traffic",
            hasValue = false)
    boolean debug;

    @Override
    protected CommandResult doExecute() throws Exception {
        // Inside the service, this command *is* the proxy: it must launch the binary and nothing
        // else. Managing the service from here restarts the unit/job that is running this very
        // process, which the service manager then starts again (systemd) or, worse, can end this
        // process before it reloads (launchd bootout, #977). A unit/plist from an older build
        // execs `isx proxy start` directly, so this guard is what stops that on an installation
        // that predates it pointing straight at isx-proxy. It is checked last because it can fork
        // `systemctl`/`launchctl`, which the two cheap predicates often make unnecessary.
        var installedAndDefault = ProxyService.isInstalled() && !hasNonDefaultOptions();
        var supervised = installedAndDefault && ProxyService.isSupervisedInvocation();
        var serviceManaged = installedAndDefault && !supervised;

        // Answering "it is already running" needs no binary — keep that answer available to the
        // scripts that call this command idempotently, even where isx-proxy cannot be located
        // next to the isx on PATH.
        var serviceActive = serviceManaged && ProxyService.isActive();
        if (serviceActive && ProxyHealthCheck.awaitHealthy(0)) {
            // A healthy answer may come from another proxy on the ports (#1570), which
            // restarting this service cannot end.
            if (!ProxyService.answeringIsTheService()) return CommandResult.FAILURE;
            BuildOutput.step("Proxy is already running (service-managed).");
            return CommandResult.SUCCESS;
        }

        // Before anything that starts or restarts the service: restarting a service whose binary
        // does not exist cannot help, and on macOS — where launchd's KeepAlive has no
        // per-exit-code brake — that restart is itself the crash loop from issue #701.
        var proxyBin = ProxyService.resolveProxyBinaryPath();
        if (proxyBin == null) {
            ProxyService.printMissingProxyBinary();
            // On Linux the exit code is enough: RestartPreventExitStatus halts the unit. launchd
            // has no equivalent and would respawn this every ThrottleInterval, so on macOS the
            // job has to be taken out of service explicitly.
            ProxyService.haltUnusableMacOsService();
            return CommandResult.valueOf(ProxyService.EXIT_CONFIG);
        }

        if (serviceManaged) {
            // Refused here, not only by the service, so neither the wait for health nor "failed
            // to start" below follows the refusal. Already-healthy is answered above (#1048).
            if (!ProxyService.initComplete()) return CommandResult.FAILURE;
            if (serviceActive) {
                BuildOutput.step("Proxy service is registered but not responding.");
                ProxyService.restart();
                if (ProxyService.awaitStarted(ProxyService.configuredStartWaitSeconds())) {
                    return ProxyService.answeringIsTheService()
                            ? CommandResult.SUCCESS : CommandResult.FAILURE;
                }
                var why = ProxyService.notAnsweringAfterRestart();
                BuildOutput.error(lines(why.message()), each(why.details()));
                return CommandResult.FAILURE;
            }
            BuildOutput.stepStart("Starting proxy via service manager");
            if (ProxyService.startService()) {
                if (ProxyService.awaitStarted(ProxyService.configuredStartWaitSeconds())) {
                    if (!ProxyService.answeringIsTheService()) {
                        BuildOutput.stepBreak();
                        return CommandResult.FAILURE;
                    }
                    BuildOutput.stepDone();
                    return CommandResult.SUCCESS;
                }
                BuildOutput.stepBreak();
                BuildOutput.error(literal("Proxy service started but is not responding."), each(ProxyService.notResponding()));
                return CommandResult.FAILURE;
            }
            BuildOutput.stepBreak();
            BuildOutput.error("Proxy service failed to start.", ProxyService.CHECK_LOGS);
            return CommandResult.FAILURE;
        }

        // A legacy plist is never rewritten by restartLocked when this process runs supervised —
        // that would bootout the very job running it (#977) — so this is the only chance to fix it
        // before the next login finds it stale again.
        if (supervised) ProxyService.migrateMacOsPlistIfSupervised();

        var proxy = new ForegroundProxy(foregroundCommand(proxyBin), PROXY_STOP_GRACE);
        int code = proxy.run();
        // A proxy stopped because this process is exiting was asked to stop: nothing to diagnose.
        if (code != 0 && !proxy.stoppedOnShutdown()) {
            BuildOutput.warnBanner(lines(ProxyService.describeExit(code)), abnormalExitLines(code, Environment.proxyLogFile()));
        }
        return CommandResult.valueOf(code);
    }

    /**
     * The foreground proxy's command line. {@code --exit-with-pid} makes it stop once this process
     * is gone even when no shutdown hook ran, e.g. on SIGKILL (#923); the service units never pass it.
     */
    List<String> foregroundCommand(String proxyBin) {
        var cmd = new ArrayList<String>();
        cmd.add(proxyBin);
        if (port != ProxyConfig.DEFAULT_MITM_PORT) { cmd.add("--port"); cmd.add(String.valueOf(port)); }
        if (healthPort != ProxyConfig.DEFAULT_HEALTH_PORT) { cmd.add("--health-port"); cmd.add(String.valueOf(healthPort)); }
        if (gatewayIpOption != null && !gatewayIpOption.isBlank()) {
            cmd.add("--gateway-ip"); cmd.add(gatewayIpOption);
        }
        if (debug) cmd.add("--debug");
        cmd.add("--exit-with-pid"); cmd.add(String.valueOf(ProcessHandle.current().pid()));
        return cmd;
    }

    /**
     * The proxy run in the foreground, sharing this terminal. Ctrl+C signals the whole process
     * group, but a signal to this process alone (a {@code kill}, a supervisor, a cancelled CI
     * step) would leave the proxy orphaned and holding its ports (issue #882), so a shutdown hook
     * stops it: SIGTERM, then SIGKILL once {@code grace} is up. A SIGKILL to this process runs no
     * hook; for that the proxy watches this process itself ({@link #foregroundCommand}).
     */
    static final class ForegroundProxy {
        private final List<String> cmd;
        private final Duration grace;
        private volatile boolean stopping;

        ForegroundProxy(List<String> cmd, Duration grace) {
            this.cmd = cmd;
            this.grace = grace;
        }

        /** Start the proxy and wait for it; returns its exit status. */
        int run() throws IOException, InterruptedException {
            var outcome = Subprocess.interactive(cmd).unbounded("the proxy serves until it is stopped").wholeTerminal()
                    // What the proxy started, each instance's isx mcp, has its release grace to end on the proxy's SIGTERM
                    .onIsxExit(this::stop, Subprocess.Rest.stopWithin(ProxyService.MCP_RELEASE_GRACE)).run();
            return switch (outcome) {
                case Subprocess.Outcome.Exited exited -> exited.code();
                case Subprocess.Outcome.FailedToStart f -> throw f.cause();
                // This process was already exiting, so the proxy was never started
                case Subprocess.Outcome.Cancelled c -> {
                    stopping = true;
                    yield 0;
                }
                case Subprocess.Outcome.Interrupted i -> {
                    Thread.interrupted();
                    throw new InterruptedException("interrupted while the proxy ran");
                }
                case Subprocess.Outcome.TimedOut t -> throw new IllegalStateException("the proxy has no time limit");
            };
        }

        /** Whether the proxy ended because this process is shutting down. */
        boolean stoppedOnShutdown() {
            return stopping;
        }

        /** SIGTERM, then up to {@code grace} for the proxy's own clean stop, then SIGKILL; what it started is stopped after. */
        private void stop(ProcessHandle proxy) {
            stopping = true;
            proxy.destroy();
            try {
                proxy.onExit().get(grace.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException | java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
                proxy.destroyForcibly();
            }
        }
    }

    /** Longer than the proxy's own forced exit, so a clean stop always wins. */
    private static final Duration PROXY_STOP_GRACE = Duration.ofSeconds(ProxyService.STOP_FORCE_EXIT_SECONDS + 5);

    private static final int LOG_TAIL_LINES = 10;

    /**
     * The lines of the banner that explains a foreground proxy's non-zero exit, under its cause:
     * the log's last lines, then how to get a proxy that recovers. The exit status is the only
     * signal we get — {@link ProxyService#describeExit} turns it into the cause — and a SIGKILL
     * bypasses the proxy's shutdown hook, so its log just stops mid-stream; that abrupt tail is
     * itself the clue, so we surface it inline.
     */
    static TerminalText[] abnormalExitLines(int code, Path logFile) {
        var shown = new ArrayList<TerminalText>();
        shown.add(literal(""));
        shown.add(format("Last lines of the proxy log (%s):", line(logFile)));
        logTail(logFile).forEach(logLine -> shown.add(format(LOG_INDENT + "%s", logLine)));
        if (code != ProxyService.EXIT_CONFIG) {
            shown.add(literal(""));
            shown.add(literal("Foreground proxies don't auto-recover. To survive crashes, suspend/resume,"));
            shown.add(literal("and terminal close, install it as a managed service that restarts automatically:"));
            shown.add(format(LOG_INDENT + "%s", styled(BuildOutput.BOLD, literal("isx proxy install"))));
        }
        return shown.toArray(TerminalText[]::new);
    }

    /** How far the log's lines, and the command to run, sit under what introduces them. */
    private static final String LOG_INDENT = "  ";

    /**
     * The last {@link #LOG_TAIL_LINES} lines of the log, or why there are none. Right after a
     * rollover the file holds a few lines, so the one before it makes up the rest. Scrubbed whole
     * before they are cut into lines, since a line can quote what a request carried.
     */
    private static List<TerminalText> logTail(Path logFile) {
        if (!Files.exists(logFile)) return List.of(literal("(no log file found)"));
        try {
            // One line more than is shown says whether the log is longer
            var tail = lastLines(logFile, LOG_TAIL_LINES + 1);
            int missing = LOG_TAIL_LINES + 1 - (int) tail.forParsing().lines().count();
            var previous = RollingLog.older(logFile, 1);
            // A file longer than what is captured lacks no lines: they are only long
            if (missing > 0 && Files.size(logFile) < LOG_TAIL_BYTES && Files.exists(previous)) {
                tail = Printed.join(lastLines(previous, missing), tail);
            }
            return tail.asLastLines(LOG_TAIL_LINES).scrubbed().lines().stream().map(TerminalText::guest).toList();
        } catch (IOException e) {
            return List.of(format("(could not read log file: %s)", line(e.getMessage())));
        }
    }

    /** More than {@link #LOG_TAIL_LINES} lines of the log take, kept from their end. */
    private static final int LOG_TAIL_BYTES = 64 * 1024;

    /** The last {@code count} lines of {@code file} via {@code tail}, which seeks, or read whole without it. */
    private static Printed lastLines(Path file, int count) throws IOException {
        var outcome = Subprocess.command(List.of("tail", "-n", String.valueOf(count), file.toString()))
                .timeout(Duration.ofSeconds(5)).noInput().capture(LOG_TAIL_BYTES, 0).run();
        // Kept from its end: Printed leaves out a first line that the cut fell in
        if (outcome instanceof Subprocess.Outcome.Exited exited && exited.code() == 0) return exited.out().stdout();
        var tail = new ArrayDeque<String>(count);
        try (var reader = Files.newBufferedReader(file)) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (tail.size() == count) tail.removeFirst();
                tail.addLast(line);
            }
        }
        // Each line ended, so that a blank last one counts as a line
        return Printed.of(tail.isEmpty() ? "" : String.join("\n", tail) + "\n");
    }

    private boolean hasNonDefaultOptions() {
        return port != ProxyConfig.DEFAULT_MITM_PORT
                || healthPort != ProxyConfig.DEFAULT_HEALTH_PORT
                || (gatewayIpOption != null && !gatewayIpOption.isBlank())
                || debug;
    }
}
