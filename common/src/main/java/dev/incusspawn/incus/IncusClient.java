package dev.incusspawn.incus;

import dev.incusspawn.config.Printed;
import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;

import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import dev.incusspawn.ClientLog;
import dev.incusspawn.Environment;
import dev.incusspawn.Platform;
import dev.incusspawn.config.BuildSource;
import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.config.ReadyTimeoutsConfig;
import dev.incusspawn.config.YamlErrors;
import dev.incusspawn.tool.ShellMenu;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.TerminalStreams;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * Manages Incus container/VM lifecycle operations.
 * Uses the Incus REST API over Unix socket (Linux) or vsock (macOS).
 */
public class IncusClient {

    private static final int VSOCK_RETRY_MAX = 5;
    private static final long VSOCK_RETRY_DELAY_MS = 100;
    private static String noCowPoolMsg() {
        return "No copy-on-write storage pool found — every branch would be a slow full copy."
                + (Platform.isMacOS()
                        ? " Recreate the appliance with: isx vm delete && isx init"
                        : " Create one with: isx doctor");
    }

    /**
     * How long a failed connection is kept before a call tries again (#2386). A long-lived client,
     * the proxy's above all, must not keep a failure for its whole life: it would never read Incus
     * again. Within the interval a call fails at once, so a stopped VM costs no connect per call.
     */
    static final long RECONNECT_INTERVAL_MS = 2_000L;

    /** A connection that failed: when, and why, as diagnosed once right after. */
    private record Failure(long at, String reason) {}

    private final java.util.function.Supplier<IncusApi> firstConnect;
    private final java.util.function.Supplier<IncusApi> reconnect;
    private final java.util.function.Supplier<String> diagnose;
    private final java.util.function.LongSupplier clock;
    private final java.util.concurrent.locks.ReentrantLock connecting = new java.util.concurrent.locks.ReentrantLock();
    /** Kept once connected, for the life of the client. */
    private volatile IncusApi api;
    /** The last connection that failed, while {@link #api} is null; null before the first attempt. */
    private volatile Failure failure;

    public IncusClient() {
        // Monotonic: a wall clock stepped back would postpone the retry by as much
        this(IncusClient::connectWithRetry, IncusApi::tryConnect, IncusClient::diagnoseUnreachable,
                () -> System.nanoTime() / 1_000_000L);
        // Resolved lazily on first readyTimeout()/waitForReady() so commands that never start or
        // build an instance do not read and parse config.yaml on IncusClient construction.
        this.readyTimeouts = null;
    }

    /** Talk to {@code api} instead of discovering the local daemon; lets tests count requests. */
    IncusClient(IncusApi api) {
        this(() -> api, () -> api, () -> "unreachable", () -> System.nanoTime() / 1_000_000L);
        this.api = api;
    }

    /**
     * Connect with {@code firstConnect}, and after a failure with {@code reconnect} once
     * {@link #RECONNECT_INTERVAL_MS} has passed on {@code clock}; {@code diagnose} says why a
     * connection failed.
     */
    IncusClient(java.util.function.Supplier<IncusApi> firstConnect, java.util.function.Supplier<IncusApi> reconnect,
                java.util.function.Supplier<String> diagnose, java.util.function.LongSupplier clock) {
        this.firstConnect = firstConnect;
        this.reconnect = reconnect;
        this.diagnose = diagnose;
        this.clock = clock;
        this.readyTimeouts = ReadyTimeouts.DEFAULT;
    }

    /**
     * The connection, or null when none could be made. The first call connects, and concurrent
     * first callers wait for it. After a failure, the first call past the interval tries once
     * more, and a call meanwhile, or while that try runs, returns null at once.
     */
    private IncusApi api() {
        var connected = api;
        if (connected != null) return connected;
        if (failure == null) {
            connecting.lock();
            try {
                if (api == null && failure == null) attempt(firstConnect);
            } finally {
                connecting.unlock();
            }
            return api;
        }
        if (!retryDue() || !connecting.tryLock()) return null;
        try {
            if (api == null && retryDue()) attempt(reconnect);
        } finally {
            connecting.unlock();
        }
        return api;
    }

    private boolean retryDue() {
        var last = failure;
        return last == null || clock.getAsLong() - last.at() >= RECONNECT_INTERVAL_MS;
    }

    private void attempt(java.util.function.Supplier<IncusApi> connector) {
        var result = connector.get();
        if (result != null) {
            api = result;
            failure = null;
        } else {
            failure = new Failure(clock.getAsLong(), diagnose.get());
        }
    }

    /**
     * Why this client holds no connection: the diagnosis of its last attempt, and that it tries
     * again. Never a fresh probe, which would say the socket is "accessible" when this client's
     * own connection failed (#2386). No relative time, since a caller may keep the message.
     */
    private String connectionFailure() {
        var last = failure;
        if (last == null) return diagnoseUnreachable();
        return "This process's last connection to Incus failed; it tries again on a request "
                + RECONNECT_INTERVAL_MS / 1000 + " s or more after it. " + last.reason();
    }

    private static IncusApi connectWithRetry() {
        var result = IncusApi.tryConnect();
        if (result != null) return result;
        if (!Files.exists(Environment.vmVsockSocket())) return null;
        for (int i = 0; i < VSOCK_RETRY_MAX; i++) {
            try { Thread.sleep(VSOCK_RETRY_DELAY_MS); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
            result = IncusApi.tryConnect();
            if (result != null) return result;
        }
        return null;
    }

    IncusApi http() {
        var before = failure;
        var result = api();
        if (result == null) {
            var last = failure;
            // An attempt this call made is its own answer; an earlier one says when it was
            throw new IncusException(last != null && last != before ? last.reason() : connectionFailure());
        }
        return result;
    }

    /**
     * Probe whether an Incus daemon is reachable (via socket or HTTPS remote).
     * Does not cache — each call performs a fresh connection attempt.
     */
    public static boolean isReachable() {
        return IncusApi.tryConnect() != null;
    }

    /** The daemon's {@code /1.0} metadata once it answered; a daemon that did not is asked again. Tests clear it. */
    static volatile JqValue cachedDaemonMetadata;

    /**
     * The last connection {@link IncusApi#tryConnect} made: its {@code /1.0} bytes stay unparsed
     * until {@link #daemonMetadata()} asks, so a version query does not connect a second time and
     * a command that never asks does not parse them.
     */
    private static volatile IncusApi lastConnected;

    static void rememberConnected(IncusApi api) {
        lastConnected = api;
    }

    private static JqValue daemonMetadata() {
        var cached = cachedDaemonMetadata;
        if (cached != null) return cached;
        // The remembered connection is read once: when it fails, connect again, as before it was kept
        var remembered = lastConnected;
        lastConnected = null;
        cached = remembered == null ? null : metadataOf(remembered);
        if (cached == null) {
            var fresh = IncusApi.tryConnect();
            lastConnected = null;
            cached = fresh == null ? null : metadataOf(fresh);
        }
        if (cached != null) cachedDaemonMetadata = cached;
        return cached;
    }

    // Package-private for testing
    static JqValue metadataOf(IncusApi api) {
        try {
            var resp = api.lastServerInfo();
            if (resp.isSuccess()) return resp.body().path("metadata");
        } catch (Exception ignored) {}
        return null;
    }

    /** The daemon's version for display (isx version, the TUI's About), or "unknown" while it cannot be asked. */
    public static String daemonVersion() {
        var metadata = daemonMetadata();
        if (metadata == null) return "unknown";
        var ver = metadata.path("environment").path("server_version").asText("");
        if (!ver.isEmpty()) return ver;
        return metadata.path("api_version").asText("unknown");
    }

    public static String daemonKernelInfo() {
        var metadata = daemonMetadata();
        if (metadata == null) return "";
        var env = metadata.path("environment");
        var kernel = env.path("kernel").asText("");
        var kernelVer = env.path("kernel_version").asText("");
        var osName = env.path("os_name").asText("");
        var osVer = env.path("os_version").asText("");
        var sb = new StringBuilder();
        if (!kernel.isEmpty() && !kernelVer.isEmpty()) {
            sb.append(kernel).append(" ").append(kernelVer);
        }
        if (!osName.isEmpty()) {
            if (!sb.isEmpty()) sb.append(" (");
            sb.append(osName);
            if (!osVer.isEmpty()) sb.append(" ").append(osVer);
            if (!sb.isEmpty() && sb.charAt(sb.length() - 1) != '(') sb.append(")");
        }
        return sb.toString();
    }

    /**
     * How a command ended: {@code noExit} says why, in Incus's words, when it has no exit code
     * ({@code exitCode} -1), and is null otherwise or when no reason is known (#3414). Without one the
     * output may have been lost before its end, so its last line may be cut ({@link Printed#unfinished}).
     */
    public record ExecResult(int exitCode, Printed stdout, Printed stderr, String noExit) {
        public ExecResult {
            if (noExit != null) {
                stdout = stdout.unfinished();
                stderr = stderr.unfinished();
            }
        }

        /** The streams as they were printed. */
        public ExecResult(int exitCode, String stdout, String stderr, String noExit) {
            this(exitCode, Printed.of(stdout), Printed.of(stderr), noExit);
        }

        public ExecResult(int exitCode, String stdout, String stderr) {
            this(exitCode, stdout, stderr, null);
        }

        public boolean success() {
            return exitCode == 0;
        }

        public ExecResult assertSuccess(String context) {
            if (!success()) {
                var printed = stderr.toString();
                throw new IncusException(context + ": " + (noExit == null ? printed
                        : printed.isEmpty() ? noExit : printed + " " + noExit));
            }
            return this;
        }

        /** {@code message} with how the command ended: its exit code, or why it has none. */
        public String failure(String message) {
            return noExit == null ? message + " (exit code " + exitCode + ")" : message + ": " + noExit;
        }
    }

    /**
     * Execute a command inside a container as root, with no time limit.
     * <p>
     * This and the other exec entry points that take no limit, {@link #shellExecWithin} included,
     * are what {@link GuestExec} runs through: code elsewhere uses {@code GuestExec}, which makes its
     * caller choose how long to wait ({@code GuestExecGateTest}, #3193).
     */
    public ExecResult shellExec(String container, String... command) {
        return shellExec(container, Map.of(), command);
    }

    /** {@link #shellExec(String, String...)} with {@code env} added to the command's environment. */
    public ExecResult shellExec(String container, Map<String, String> env, String... command) {
        return http().execCapture(container, List.of(command), 0, 0, null, env);
    }

    /**
     * {@link #shellExec(String, String...)} for a command in a running guest whose answer isx
     * waits on, a guest whose root its agent may hold: killed and given up on once {@code limit}
     * has passed, and a failure once either stream carries more than {@code maxBytes}, both thrown
     * as {@link IncusException}.
     */
    public ExecResult shellExecWithin(String container, Duration limit, int maxBytes, String... command) {
        return shellExecWithin(container, Map.of(), limit, maxBytes, command);
    }

    /**
     * How long past its limit a {@link #shellExecWithin} may still hold its caller: the wait for
     * the killed command to be reported ended, before it is given up on.
     */
    public static final Duration EXEC_KILL_GRACE = Duration.ofSeconds(IncusApi.KILL_GRACE_SECONDS);

    /**
     * {@link #shellExecWithin(String, Duration, int, String...)} with {@code env} added to the
     * command's environment: for a root script isx hands what it must not put on the command line,
     * such as an instance's secret. A command past {@code limit} throws
     * {@link ExecTimeLimitException}.
     */
    public ExecResult shellExecWithin(String container, Map<String, String> env, Duration limit, int maxBytes,
                                      String... command) {
        var cap = boundedExecCap;
        var within = cap != null && cap.compareTo(limit) < 0 ? cap : limit;
        return http().execCaptureWithin(container, List.of(command), 0, 0, null, env, within, maxBytes);
    }

    /** Tests' seam: a limit every {@link #shellExecWithin} takes when it is shorter than the caller's. */
    private volatile Duration boundedExecCap;

    void capBoundedExecs(Duration cap) {
        this.boundedExecCap = cap;
    }

    /**
     * The exec behind a {@link GuestExec} that no entry point above runs: {@code stdin} forwarded
     * when it is not null, killed at {@code limit} when it is not null, throwing
     * {@link ExecTimeLimitException}, and failing once either stream carries more than
     * {@code maxBytes} when that is positive.
     */
    int guestExec(String container, List<String> command, int uid, int gid, String cwd, Map<String, String> env,
                  InputStream stdin, OutputStream stdout, OutputStream stderr, Duration limit, int maxBytes) {
        var cap = boundedExecCap;
        var within = limit == null || cap == null || cap.compareTo(limit) >= 0 ? limit : cap;
        return http().execGuest(container, command, uid, gid, cwd, env, stdin, stdout, stderr, within, maxBytes);
    }

    /**
     * Execute a command inside a container as root with inherited IO (visible output).
     */
    public int shellExecInteractive(String container, String... command) {
        return http().execStream(container, List.of(command), 0, 0, null, Map.of(),
                TerminalStreams.out(), TerminalStreams.err());
    }

    /**
     * Execute a command inside a container as root, streaming stdout/stderr to the
     * given {@link OutputStream}s in real time (no PTY). Returns the exit code.
     * Unlike {@link #shellExecInteractive} this does not echo to the terminal — the
     * caller decides what to do with each stream (e.g. parse progress line-by-line).
     */
    public int shellExecStreaming(String container, OutputStream stdout, OutputStream stderr,
                                  String... command) {
        return http().execStream(container, List.of(command), 0, 0, null, Map.of(),
                stdout, stderr);
    }

    // su - replaces the process environment with the user's login environment,
    // which on Fedora/RHEL defaults to PATH=/bin:/usr/bin (from login.defs).
    // The old incus CLI injected /usr/local/bin into PATH before su ran, so it
    // was inherited. With the REST API we must inject it into the script itself.
    static final String LOGIN_PATH_PREFIX =
            "export PATH=/usr/local/sbin:/usr/local/bin:$PATH; ";

    /**
     * Run a shell script inside a container as a specific user with inherited IO.
     * Uses 'su - user -c script' to establish a login session (sources /etc/profile
     * and ~/.profile or ~/.bash_profile) so that SDKMAN, custom PATH additions,
     * and other user-level environment setup are available.
     */
    public int shellExecInteractiveAsUser(String container, String user, String script) {
        return http().execStream(container,
                loginCommand(user, script),
                0, 0, null, Map.of(), TerminalStreams.out(), TerminalStreams.err());
    }

    /**
     * Run {@code script} as {@code user} in a login shell ({@code su - user -c}), so it sees the
     * user's full login environment, and capture its output. It is one shell command line, not
     * an argv: quote what must stay one word ({@link Container#shellQuote}) (#1180).
     */
    public ExecResult execInContainer(String container, String user, String script) {
        return http().execCapture(container,
                loginCommand(user, script),
                0, 0, null, Map.of());
    }

    /**
     * Run {@code script} as {@code user} in a login shell ({@code su -}), streaming its output
     * and forwarding {@code stdin} (null for none). Returns the exit code. Unlike
     * {@link #execInContainer} the output is never buffered whole, so the caller bounds it.
     */
    public int execScriptAsUser(String container, String user, String script,
                                InputStream stdin, OutputStream stdout, OutputStream stderr) {
        var command = loginCommand(user, script);
        return stdin == null
                ? http().execStream(container, command, 0, 0, null, Map.of(), stdout, stderr)
                : http().execBidirectional(container, command, 0, 0, null, Map.of(),
                        stdin, stdout, stderr);
    }

    /** {@code script} run as {@code user} in a login shell, with isx's PATH. */
    static List<String> loginCommand(String user, String script) {
        return List.of("su", "-", user, "-c", LOGIN_PATH_PREFIX + script);
    }

    /**
     * The same login command as one shell command line, each word quoted, for a script that
     * runs it among others as root (the trust helper's agentuser run).
     */
    public static String loginCommandLine(String user, String script) {
        return String.join(" ", loginCommand(user, script).stream().map(Container::shellQuote).toList());
    }

    /**
     * Nanoseconds this thread has spent waiting for a turn to run an {@link #execProbe}, ever: the
     * difference across a probe is its time in the queue, which says nothing about the guest.
     */
    public static long probeQueueNanos() {
        return IncusApi.admissionWaitNanos();
    }

    /**
     * Run one of isx's own scripts in a guest that may never answer, as {@code uid} (its group
     * too) with {@code home} as HOME and working directory, and no login shell: nothing the
     * guest user's profile does runs first, so it cannot hang the script. Killed once
     * {@code limit} has passed and given up on shortly after, throwing {@link IncusException}.
     * Only as many probes run at once as the connection cap carries; the limit starts when this
     * one's turn comes (#2527). At most {@link #PROBE_MAX_BYTES} of its output reach
     * {@code stdout}; past that it fails too, so a guest printing without end cannot fill the
     * caller's buffer.
     */
    public int execProbe(String container, int uid, String home, String script, OutputStream stdout,
                         Duration limit) {
        return execProbe(container, uid, home, script, stdout, limit, PROBE_MAX_BYTES);
    }

    /** {@link #execProbe}, for a read whose answer may be larger: at most {@code maxBytes} reach {@code stdout}. */
    public int execProbe(String container, int uid, String home, String script, OutputStream stdout,
                         Duration limit, int maxBytes) {
        return http().execStreamWithin(container, List.of("sh", "-c", LOGIN_PATH_PREFIX + script),
                uid, uid, home, Map.of("HOME", home), stdout, null, limit, maxBytes);
    }

    /** What a probe hands on of its output by default: far above any probe script's answer. */
    public static final int PROBE_MAX_BYTES = 1024 * 1024;

    /** A scope in which {@link #execProbe}s learn their ends together; closing it never throws. */
    public interface ProbeBatch extends AutoCloseable {
        @Override
        void close();
    }

    /**
     * Open a probe batch for a fan-out of {@link #execProbe}s (#2626): until it is closed, every
     * probe learns when its command ended from one operation-event subscription, so it holds no
     * {@code /wait} of its own. Without the subscription, or once it is lost, each probe waits on
     * {@code /wait} as before.
     */
    public ProbeBatch probeBatch() {
        AutoCloseable batch;
        try {
            batch = http().openProbeBatch();
        } catch (RuntimeException unreachable) {
            // No batch: each probe meets the failure itself, and reports it as its own answer
            return () -> { };
        }
        return () -> {
            try {
                batch.close();
            } catch (Exception e) {
                // releasing a batch only decrements a count and closes a socket
            }
        };
    }

    /**
     * Execute a bidirectional command inside a container, forwarding stdin from the host.
     * Used for binary protocols like the git pack protocol.
     */
    public int execBidirectional(String container, int uid, int gid, String home, String[] command,
                                  InputStream stdin, OutputStream stdout, OutputStream stderr) {
        return http().execBidirectional(container, List.of(command), uid, gid, home,
                Map.of("HOME", home), stdin, stdout, stderr);
    }

    /**
     * Poll a command inside a container until it succeeds or the timeout expires.
     *
     * Polls aggressively (tight fixed cadence) so a container that becomes ready is detected
     * with minimal latency — the snappy behaviour we want. This is affordable because while the
     * container is not yet ready each probe fails at the {@code POST /exec} — a request-path call
     * that reuses a warm keep-alive connection from the pool instead of reconnecting — so the
     * repeated probes no longer each open a new connection. The one successful probe still opens
     * its exec WebSocket fds (which are per-operation and not pooled), but that happens once.
     *
     * @param timeoutSeconds maximum wait time in seconds.
     */
    private static final long POLL_INTERVAL_MS = 50;

    public boolean pollUntilReady(String name, int timeoutSeconds, String... command) {
        return pollUntilReady(name, timeoutSeconds, Map.of(), command);
    }

    /** {@link #pollUntilReady(String, int, String...)} with {@code env} added to the command's environment. */
    public boolean pollUntilReady(String name, int timeoutSeconds, Map<String, String> env, String... command) {
        return poll(name, timeoutSeconds, null, env, command) != null;
    }

    /**
     * {@link #pollUntilReady(String, int, Map, String...)}, answering with the stdout of the run
     * that succeeded, so a step that only the guest can answer costs no request of its own; null
     * when none did. The command is a setup script, so each run may take {@code runLimit}, past
     * the wait's end ({@link #probeLimit}).
     */
    public String pollUntilReadyOutput(String name, int timeoutSeconds, Duration runLimit, Map<String, String> env,
                                       String... command) {
        return poll(name, timeoutSeconds, runLimit, env, command);
    }

    private String poll(String name, int timeoutSeconds, Duration scriptLimit, Map<String, String> env, String... command) {
        long deadline = System.nanoTime() + timeoutSeconds * 1_000_000_000L;
        while (System.nanoTime() < deadline) {
            try {
                // Within a limit, as a readiness probe: a run killed at it, or given up on, did not succeed
                var result = shellExecWithin(name, env, probeLimit(deadline, scriptLimit), GUEST_OUTPUT_BYTES, command);
                if (result.success()) return result.stdout().forParsing();
            } catch (Exception ignored) {
                failIfDied(name, startupState(name));
            }
            if (!pause(POLL_INTERVAL_MS)) break;
        }
        return null;
    }

    /**
     * How long {@link #waitForReady} waits. A container answers exec as soon as it starts; a VM
     * only once firmware, kernel and systemd have brought up its incus-agent, which a first boot
     * (cloud-init, growpart) or nested virtualization can stretch well past a container's budget.
     * A VM whose console log shows the agent failing gets {@code agentFailureGrace} more to
     * recover, since systemd restarts it, then fails fast instead of waiting out the whole budget.
     * A VM whose state says its agent is not connected still gets an exec probe every
     * {@code gatedProbeInterval}, in case the state is wrong.
     */
    public record ReadyTimeouts(Duration container, Duration vm, Duration agentFailureGrace,
                                Duration consoleCheckInterval, Duration gatedProbeInterval) {
        public static final ReadyTimeouts DEFAULT = new ReadyTimeouts(Duration.ofSeconds(30),
                Duration.ofSeconds(120), Duration.ofSeconds(20), Duration.ofSeconds(2),
                Duration.ofSeconds(5));
    }

    /**
     * The least time a readiness probe that runs a script isx hands it may take, even past the
     * wait's end: such a script delivers the boot's secret ({@code InstanceSecret.GUEST_SCRIPT},
     * which a delivery to a running guest is given as long), and a branch's also waits for its
     * tools to be ready. So a guest that answers just before the wait ends still gets its script
     * run to the end, as it did before the probe had a limit, and only a guest that blocks the
     * script reaches this (design/templates.md "Waiting for the agent").
     */
    public static final Duration READY_SCRIPT_LIMIT = Duration.ofSeconds(120);

    /**
     * The range of a bare readiness probe's limit, which is otherwise the time left before the
     * wait ends: at least a few seconds, so the last probe is not killed before a guest that
     * answers can, an exec's round trip to a loaded or nested VM taking seconds; at most 10 s,
     * the limit of the other reads of a running guest, so an agent that took the exec and never
     * answers leaves the wait free to probe again, read the console and end early. A probe that
     * runs a script has no ceiling, so a hung one holds the wait until its own limit.
     */
    static final Duration PROBE_FLOOR = Duration.ofSeconds(5);
    static final Duration PROBE_CEILING = Duration.ofSeconds(10);

    /** What a readiness probe keeps of each of the guest's streams: it prints its host keys at most. */
    public static final int GUEST_OUTPUT_BYTES = 64 * 1024;

    /**
     * How long a readiness probe started now may run, for a wait that ends at {@code deadline}
     * ({@link System#nanoTime}): the time left, within {@link #PROBE_FLOOR} and
     * {@link #PROBE_CEILING} for a bare probe, and at least {@code scriptLimit} for one that runs
     * a script (null for a bare probe).
     */
    static Duration probeLimit(long deadline, Duration scriptLimit) {
        var left = Duration.ofNanos(Math.max(0, deadline - System.nanoTime()));
        if (scriptLimit != null) return left.compareTo(scriptLimit) > 0 ? left : scriptLimit;
        return left.compareTo(PROBE_FLOOR) < 0 ? PROBE_FLOOR : left.compareTo(PROBE_CEILING) > 0 ? PROBE_CEILING : left;
    }

    /** A VM's agent takes seconds to come up, so probing it at the container cadence buys nothing. */
    private static final long VM_POLL_INTERVAL_MS = 250;

    private volatile ReadyTimeouts readyTimeouts;

    /** Override {@link #waitForReady}'s timeouts; tests only. */
    void readyTimeouts(ReadyTimeouts timeouts) {
        this.readyTimeouts = timeouts;
    }

    private ReadyTimeouts readyTimeouts() {
        var t = readyTimeouts;
        if (t == null) readyTimeouts = t = ReadyTimeoutsConfig.fromConfig();
        return t;
    }

    /** Take the timeouts from {@code config}, which the caller has read, rather than read config.yaml for them. */
    public void readyTimeoutsFrom(dev.incusspawn.config.SpawnConfig config) {
        if (readyTimeouts == null) readyTimeouts = ReadyTimeoutsConfig.resolvedFrom(config);
    }

    /** How long {@link #waitForReady} waits for an instance of {@code type}. */
    public Duration readyTimeout(MachineType type) {
        var t = readyTimeouts();
        return type == MachineType.VM ? t.vm() : t.container();
    }

    /**
     * Wait until {@code name} answers exec. For a VM that means its incus-agent is up, so a
     * failure names the agent and quotes whatever its console log says about it (#844).
     *
     * <p>When the caller does not know the type, the container timeout is used and the type is
     * learnt from the status GET that follows a failed probe, so an instance that is ready at once
     * costs no extra request. Pass {@link MachineType#VM} when the caller already knows the
     * instance is a VM: this avoids type-detection overhead and guarantees the 120s VM timeout
     * applies from the start.
     *
     * <p>A VM is probed with exec on every poll only once its {@code GET /state} reports its agent
     * connected ({@code processes >= 0}): until then a probe is a POST and WebSockets that can
     * almost only fail, so it gets one per {@code gatedProbeInterval} (#954). Exec still decides
     * when the wait ends. A state without {@code processes} probes as before. A container is never
     * gated, as its first probe usually answers.
     *
     * <p>Each probe is killed at its limit ({@link #probeLimit}), so a guest that takes the exec
     * and never ends it cannot hold the wait: such a probe did not answer, and the wait goes on or
     * ends as it does after any other.
     */
    public void waitForReady(String name) {
        waitForReady(name, MachineType.CONTAINER);
    }

    /** See {@link #waitForReady(String)}. */
    public void waitForReady(String name, MachineType type) {
        waitForReady(name, type, null, Map.of());
    }

    /**
     * {@link #waitForReady(String, MachineType)}, with {@code guestScript} run by the readiness
     * probe itself, so that a step which can only happen once the guest answers costs no request
     * of its own. It runs as root on every probe until one answers, so it must be idempotent, and
     * it must not fail: the probe answers only when the script lets it reach its end. {@code env}
     * is added to its environment. A probe that runs it may take {@link #READY_SCRIPT_LIMIT}, so
     * the wait can end that long, and {@link #EXEC_KILL_GRACE}, after its timeout.
     *
     * @return what the script printed before the probe's {@code ready}, which is how a guest
     *     answers isx without a request of its own (its SSH host keys, #1863); "" for no script
     */
    public String waitForReady(String name, MachineType type, String guestScript, Map<String, String> env) {
        var t = readyTimeouts();
        long start = System.nanoTime();
        long deadline = start + (type == MachineType.VM ? t.vm() : t.container()).toNanos();
        boolean vm = type == MachineType.VM;
        // A VM is not probed with exec while its state says the agent is not connected (#954)
        boolean execGateOpen = !vm;
        boolean agentFailed = false;
        long nextConsoleCheck = start;
        long nextGatedProbe = start + t.gatedProbeInterval().toNanos();
        while (System.nanoTime() < deadline) {
            boolean probe = true;
            if (!execGateOpen) {
                var state = runtimeState(name);
                if (state != null) {
                    failIfDied(name, state.pathText("status", ""), MachineType.VM);
                    var processes = state.getField("processes");
                    execGateOpen = processes.isMissingNode() || processes.asInt(0) >= 0;
                    probe = execGateOpen;
                }
                // Incus also reports -1 when its own state query to a connected agent fails, so
                // exec, which decides, still gets an occasional probe while the gate is shut
                if (!probe && System.nanoTime() >= nextGatedProbe) {
                    probe = true;
                    nextGatedProbe = System.nanoTime() + t.gatedProbeInterval().toNanos();
                }
            }
            if (probe) {
                ExecResult result = null;
                // Within a limit, so a guest that took the exec and never ends it cannot hold the
                // wait: a probe killed at it, or given up on, is one that did not answer
                var limit = probeLimit(deadline, guestScript != null ? READY_SCRIPT_LIMIT : null);
                try {
                    result = guestScript == null
                            ? shellExecWithin(name, Map.of(), limit, GUEST_OUTPUT_BYTES, "echo", "ready")
                            : shellExecWithin(name, env, limit, GUEST_OUTPUT_BYTES, "sh", "-c", guestScript + "\necho ready");
                } catch (Exception ignored) {
                }
                if (result != null && answeredReady(result)) return answer(result);
                var instance = startupState(name);
                if (!vm && machineType(instance) == MachineType.VM) {
                    vm = true;
                    execGateOpen = false;
                    deadline = start + readyTimeout(MachineType.VM).toNanos();
                }
                failIfDied(name, instance);
            }
            long now = System.nanoTime();
            if (vm && !agentFailed && now >= nextConsoleCheck) {
                nextConsoleCheck = now + t.consoleCheckInterval().toNanos();
                if (!agentFailureLines(name).isEmpty()) {
                    agentFailed = true;
                    deadline = Math.min(deadline, now + t.agentFailureGrace().toNanos());
                }
            }
            if (!pause(vm ? VM_POLL_INTERVAL_MS : POLL_INTERVAL_MS)) break;
        }
        long waited = (System.nanoTime() - start) / 1_000_000_000L;
        if (!vm) {
            throw new IncusException("Container " + name + " failed to become ready after "
                    + waited + " seconds");
        }
        var log = consoleLog(name);
        var lines = VmAgentFailure.unrecoveredLines(log);
        var saved = VmAgentFailure.save(name, log);
        if (!lines.isEmpty()) throw new IncusException(VmAgentFailure.report(name, lines, saved));
        throw new IncusException("VM " + name + " is running, but its incus-agent did not come up within "
                + waited + " seconds." + VmAgentFailure.pointer("Its boot log may say why: ", saved));
    }

    /**
     * Whether a readiness probe ran: its exit code alone cannot say, since an exec Incus could not
     * hand to a VM's agent has been seen to end with exit 0 and the error on stdout.
     */
    static boolean answeredReady(ExecResult result) {
        if (!result.success()) return false;
        var lines = result.stdout().forParsing().strip().lines().toList();
        return !lines.isEmpty() && lines.getLast().equals("ready");
    }

    /** What an answered probe printed before its {@code ready}. */
    static String answer(ExecResult result) {
        var stdout = result.stdout().forParsing().strip();
        return stdout.substring(0, stdout.length() - "ready".length()).strip();
    }

    /**
     * Throw if {@code instance} has stopped or errored: waiting any longer cannot help. A VM that
     * Incus stopped by telling QEMU to quit throws {@link HostSideStartFailure}, which its starter
     * may retry.
     */
    private void failIfDied(String name, JqValue instance) {
        if (instance == null) return;
        failIfDied(name, instance.pathText("status", ""), machineType(instance));
    }

    private void failIfDied(String name, String status, MachineType type) {
        if (!"Stopped".equals(status) && !"Error".equals(status)) return;
        if (type == MachineType.CONTAINER) {
            throw new IncusException("Container " + name + " died during startup (status: " + status + ")");
        }
        var msg = "VM " + name + " died during startup (status: " + status + ")";
        // Incus told a healthy QEMU to quit (#2675): only a stopped VM, so no QEMU is left to
        // refuse a start, and only when this boot's monitor log says the host stopped it before
        // its guest did. The console cannot say: Incus writes it only when it is read
        if ("Stopped".equals(status) && HostSideStartFailure.hostQuitFirst(qmpLogOrNull(name))) {
            throw new HostSideStartFailure(msg + ": Incus told QEMU to quit.");
        }
        var log = consoleLog(name);
        var lines = VmAgentFailure.unrecoveredLines(log);
        var saved = VmAgentFailure.save(name, log);
        msg += lines.isEmpty() ? VmAgentFailure.pointer("Its boot log may say why: ", saved)
                : "\n" + VmAgentFailure.report(name, lines, saved);
        throw new IncusException(msg);
    }

    /**
     * The lines of VM {@code name}'s console log, so of its current boot, reporting its agent
     * failing -- none once systemd has since started it ({@link VmAgentFailure#unrecoveredLines}).
     */
    public List<String> agentFailureLines(String name) {
        return VmAgentFailure.unrecoveredLines(consoleLog(name));
    }

    /**
     * The instance's {@code GET /state}, or null when the daemon cannot say. Incus reports a VM's
     * {@code processes} as -1 until its agent connects, the moment exec starts working, so one
     * GET answers what an exec probe would, without the exec's POST and WebSockets.
     */
    private JqValue runtimeState(String name) {
        try {
            var resp = http().get("/1.0/instances/" + name + "/state");
            return resp.isSuccess() ? resp.body().path("metadata") : null;
        } catch (Exception daemonUnreachable) {
            return null;
        }
    }

    /** The instance's metadata, or null when the daemon cannot say (retry rather than crash). */
    private JqValue startupState(String name) {
        try {
            return instanceMetadata(name);
        } catch (Exception daemonUnreachable) {
            return null;
        }
    }

    /** Sleep one poll interval; false if interrupted. */
    private static boolean pause(long intervalMs) {
        try {
            Thread.sleep(intervalMs);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /**
     * A VM's serial console so far, as {@code incus console --show-log} prints it, where systemd
     * reports units that failed to start. Empty if it cannot be read.
     */
    public Printed consoleLog(String name) {
        var log = consoleLogOrNull(name);
        return log == null ? Printed.of("") : log;
    }

    /**
     * The QEMU monitor log of VM {@code name}'s current or last boot ({@code qemu.qmp.log}, which
     * Incus rotates at every start), or null when it cannot be read.
     */
    public Printed qmpLogOrNull(String name) {
        try {
            return printedOrNull(http().getTextOrNull("/1.0/instances/" + name + "/logs/qemu.qmp.log"));
        } catch (Exception e) {
            return null;
        }
    }

    /** {@link #consoleLog}, but null when it could not be read rather than "". */
    public Printed consoleLogOrNull(String name) {
        try {
            var log = http().getTextOrNull("/1.0/instances/" + name + "/console");
            return log == null ? null : vmConsole(log);
        } catch (Exception e) {
            return null;
        }
    }

    /** The size of the ring QEMU keeps a VM's console in between two reads, as Incus sets it. */
    static final int VM_CONSOLE_RING = 1024 * 1024;

    /** Stands for the agent's failure in a part of the log that {@link #vmConsole} drops; reads as one to {@link VmAgentFailure}. */
    static final String VM_CONSOLE_FAILURE_DROPPED = "Failed to start incus-agent.service (isx left out the start of this log)\n";

    /**
     * A VM's console {@code log}, which knows where it may be cut (#3597). Each read empties QEMU's ring
     * into Incus's file, and a ring that overflowed since the read before gives a whole ring's worth
     * whose first line lost its start, wherever in the file that falls. So only the file's last
     * ring's worth holds no such cut but at its start, and the rest of a longer file is dropped.
     * The VM may be printing still, so the last line may be unfinished too.
     * When what is dropped says that the agent failed, a line of isx's own says so in its place: isx
     * does not restart a VM whose agent failed ({@link VmAgentFailure#unrecoveredLines}).
     */
    static Printed vmConsole(String log) {
        var bytes = log.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (bytes.length < VM_CONSOLE_RING) return Printed.of(log).unfinished();
        var end = new String(bytes, bytes.length - VM_CONSOLE_RING, VM_CONSOLE_RING, java.nio.charset.StandardCharsets.UTF_8);
        var kept = Printed.endOf(end).unfinished();
        boolean failureDropped = VmAgentFailure.unrecoveredLines(kept).isEmpty()
                && !VmAgentFailure.unrecoveredLines(Printed.of(log).unfinished()).isEmpty();
        return failureDropped ? Printed.endsOf("", VM_CONSOLE_FAILURE_DROPPED, end).unfinished() : kept;
    }

    private static Printed printedOrNull(String log) {
        return log == null ? null : Printed.of(log);
    }

    public void waitForSystemd(String name) {
        if (!pollUntilReady(name, 30,
                "sh", "-c", "systemctl is-system-running 2>/dev/null | grep -qE 'running|degraded'")) {
            BuildOutput.warn(format("systemd in %s did not reach running/degraded state — continuing anyway", line(name)));
        }
    }

    /**
     * Why a connection to the Incus socket fails, probed afresh: unlike {@link #checkConnectivity}
     * it neither uses nor keeps this client's connection. A socket that answers reads as one that
     * is "now accessible".
     */
    public static String diagnoseSocket() {
        return IncusApi.diagnoseConnectionFailure();
    }

    /**
     * Whether the local Incus socket exists but refuses this process: true when no candidate this
     * process may write is found and one exists.
     * A {@code stat} and an {@code access(2)} per candidate, and no connection, so every command may ask it (#2167).
     */
    public static boolean socketDenied() {
        return IncusApi.socketDenied(UnixSocketTransport.SOCKET_CANDIDATES);
    }

    /**
     * Check connectivity to the Incus daemon.
     * Returns null if connected successfully, or a diagnostic message if not.
     */
    public String checkConnectivity() {
        if (api() != null) return null;
        var last = failure;
        return last != null ? last.reason() : diagnoseUnreachable();
    }

    /**
     * Why Incus did not answer, as every command says it: {@link #checkConnectivity()} and each
     * request that finds no daemon ({@link #http()}, which {@code isx list} meets first). On a Mac
     * a wedge only a restart clears is said first; the socket probes alone would give Linux's
     * advice, or 'isx init' (#2031).
     */
    static String diagnoseUnreachable() {
        if (Platform.isMacOS()) {
            var advice = dev.incusspawn.vm.VmManager.unreachableAdvice();
            if (advice.isPresent()) return advice.get();
        }
        return IncusApi.diagnoseConnectionFailure();
    }

    /**
     * Pre-computed data for interactiveShell to avoid REST API calls after
     * container start (the daemon blocks REST calls during startup).
     */
    public record ShellPrep(String workdir, String shellCommand,
                            boolean autoAttachTmux, boolean autoAttachZmx,
                            String subnetDiagnostic, boolean terminfoHandled,
                            String templateName, ShellSession session, String instanceId) {

        public ShellPrep {
            if (session == null) session = ShellSession.DEFAULT;
        }

        public ShellPrep(String workdir, String shellCommand, boolean autoAttachTmux, boolean autoAttachZmx,
                         String subnetDiagnostic, boolean terminfoHandled, String templateName) {
            this(workdir, shellCommand, autoAttachTmux, autoAttachZmx, subnetDiagnostic, terminfoHandled,
                    templateName, ShellSession.DEFAULT, null);
        }

        /**
         * {@code command} in place of the template's shell command, run in the session this prep
         * already enters: a named or new session asked for with {@link #withSession} is kept.
         */
        public ShellPrep withActionCommand(String command) {
            return new ShellPrep(workdir, command, false, autoAttachZmx,
                    subnetDiagnostic, terminfoHandled, templateName, session, instanceId);
        }

        /** The login shell in {@code session} instead of the instance's default one (#2059). */
        public ShellPrep withSession(ShellSession session) {
            return new ShellPrep(workdir, shellCommand, autoAttachTmux, autoAttachZmx,
                    subnetDiagnostic, terminfoHandled, templateName, session, instanceId);
        }

        /**
         * {@code command} instead of the login shell, outside any tmux or zmx session: attaching
         * to one the instance already has would enter that session rather than run
         * {@code command}. Joining a delegated task's conversation must land in it (#1509).
         * The session this prep was given is dropped, a named one included.
         */
        public ShellPrep withCommandOnly(String command) {
            return new ShellPrep(workdir, command, false, false,
                    subnetDiagnostic, terminfoHandled, templateName, ShellSession.NONE, instanceId);
        }

        public static ShellPrep from(IncusClient incus, String container) {
            // One instance read for every key: configGet costs a round trip per key.
            return fromConfig(incus, incus.configByPrefix(container, ""));
        }

        /** {@link #from(IncusClient, String)} from an instance already read with {@link #instanceMetadata}. */
        public static ShellPrep fromInstance(IncusClient incus, JqValue instance) {
            return fromConfig(incus, configByPrefix(instance, ""));
        }

        /** {@link #fromInstance(IncusClient, JqValue)} reusing a bridge subnet diagnostic already probed. */
        public static ShellPrep fromInstance(JqValue instance, String subnetDiagnostic) {
            return fromConfig(configByPrefix(instance, ""), subnetDiagnostic);
        }

        /** {@link #from(IncusClient, String)} from the config {@link #configByPrefix} already read. */
        public static ShellPrep fromConfig(IncusClient incus, Map<String, String> config) {
            // subnetDiagnostic is only displayed in tmux's status-right; skip the bridge GET and
            // ip-route subprocess fork when not running inside tmux.
            var subnetDiag = System.getenv("TMUX") != null
                    ? BridgeSubnetCheck.detectConflictDiagnostic(incus) : null;
            return fromConfig(config, subnetDiag);
        }

        /** {@link #fromConfig(IncusClient, Map)} with a bridge subnet diagnostic already probed by the caller. */
        public static ShellPrep fromConfig(Map<String, String> config, String subnetDiagnostic) {
            return fromPrefetched(config.get(Metadata.WORKDIR), config.get(Metadata.SHELL_COMMAND),
                    config.get(Metadata.BUILD_SOURCE), subnetDiagnostic, false,
                    Metadata.templateOf(config), config.get(INSTANCE_ID));
        }

        public static ShellPrep fromPrefetched(String workdir, String shellCommand,
                                               String buildSourceJson, String subnetDiagnostic,
                                               boolean terminfoHandled, String templateName) {
            return fromPrefetched(workdir, shellCommand, buildSourceJson, subnetDiagnostic, terminfoHandled,
                    templateName, null);
        }

        /**
         * @param instanceId the instance's {@code volatile.uuid}, which Incus gives each instance anew,
         *                   so this process remembers which instance holds a terminfo entry, or null
         */
        public static ShellPrep fromPrefetched(String workdir, String shellCommand,
                                               String buildSourceJson, String subnetDiagnostic,
                                               boolean terminfoHandled, String templateName, String instanceId) {
            var bs = BuildSource.fromJson(buildSourceJson);
            return new ShellPrep(
                    workdir != null && !workdir.isBlank() ? workdir : null,
                    shellCommand != null && !shellCommand.isBlank() ? shellCommand : null,
                    shouldAutoAttach(bs, "tmux"),
                    shouldAutoAttach(bs, "zmx"),
                    subnetDiagnostic, terminfoHandled, templateName, ShellSession.DEFAULT, instanceId);
        }

        /** The config key of the id Incus gives each instance, a copy included. */
        public static final String INSTANCE_ID = "volatile.uuid";

        /**
         * Whether {@code buildSourceJson} enables auto-attach for zmx or tmux, so a plain
         * {@code isx shell} or {@code F2} enters the shared {@code isx} session instead of a fresh
         * terminal.
         */
        public static boolean autoAttachesSession(String buildSourceJson) {
            if (buildSourceJson == null || (!buildSourceJson.contains("zmx") && !buildSourceJson.contains("tmux"))) {
                return false;
            }
            var bs = BuildSource.fromJson(buildSourceJson);
            return shouldAutoAttach(bs, "zmx") || shouldAutoAttach(bs, "tmux");
        }

        private static boolean shouldAutoAttach(BuildSource bs, String toolName) {
            if (bs == null) return false;
            var tool = bs.getToolInstances().get(toolName);
            return tool != null && Boolean.parseBoolean(tool.getParameterValues().get("auto_attach"));
        }
    }

    public ShellStatusBar.Leave interactiveShell(String container, String user) {
        return interactiveShell(container, user, ShellPrep.from(this, container));
    }

    public ShellStatusBar.Leave interactiveShell(String container, String user, ShellPrep prep) {
        return interactiveShell(container, user, prep, ShellMenu.NONE);
    }

    /**
     * Whether stdin and stdout are both a terminal, which an interactive shell needs. Callers
     * that can do without the shell check this first; {@link #interactiveShell} throws
     * {@link NoTerminalForShellException} otherwise.
     */
    public static boolean hasTerminal() {
        return TerminalStreams.terminal() != null;
    }

    public static boolean isStockTerm(String term) {
        return InteractiveShell.isStockTerm(term);
    }

    /** Returns the entry of the bar's menu the person left the session through, or null. */
    public ShellStatusBar.Leave interactiveShell(String container, String user, ShellPrep prep, ShellMenu menu) {
        return new InteractiveShell(this).interactiveShell(container, user, prep, menu);
    }

    private static final Set<String> COW_DRIVERS = Set.of("btrfs", "zfs", "lvm");

    public static boolean isCowDriver(String driver) {
        return driver != null && COW_DRIVERS.contains(driver);
    }

    public record CowPoolProbe(boolean listed, String poolName, String driver) {
        /**
         * Whether the found CoW pool is btrfs-backed. Per-subvolume referenced-size accounting (see
         * {@link BtrfsUsage}) is btrfs-specific, so callers gate on this before probing rfer; other
         * CoW drivers (zfs/lvm) fall back to exclusive-usage display. The driver is already parsed
         * during {@link #probeCowPool}, so this needs no extra API call.
         */
        public boolean isBtrfs() {
            return "btrfs".equals(driver);
        }
    }

    /**
     * @return {@code true} if the daemon has at least one storage pool configured.
     *         Used to decide whether {@code incus admin init} still needs to run — unlike
     *         {@link CowPoolProbe#listed()}, which only reports that the list call succeeded,
     *         this reflects whether a pool actually exists.
     */
    public boolean hasStoragePool() {
        var resp = http().get("/1.0/storage-pools");
        if (!resp.isSuccess()) return false;
        return resp.body().getField("metadata").size() > 0;
    }

    /**
     * Whether this daemon takes a size for {@code limits.memory.swap}
     * ({@link ResourceLimits#SWAP_BYTES_EXTENSION}), remembered per client once {@code /1.0}
     * answered: a connect already read it, so the first answer costs no request, and an upgrade
     * only ever adds the extension. A daemon that cannot be asked answers {@code false} for this
     * call alone, so one failed read does not cost the rest of a session its swap.
     */
    public boolean takesSwapSize() {
        var known = swapTakesSize;
        if (known != null) return known;
        var extensions = apiExtensions();
        if (extensions.isEmpty()) return false;
        var takes = extensions.get().contains(ResourceLimits.SWAP_BYTES_EXTENSION);
        swapTakesSize = takes;
        return takes;
    }

    /** {@link #takesSwapSize()}'s answer once {@code /1.0} gave one; a test's fake daemon sets it as a connect would. */
    volatile Boolean swapTakesSize;

    /**
     * @return {@code true} if the daemon advertises {@code extension} in its {@code api_extensions}.
     *         Incus rejects a whole request carrying a config key it does not know, so a key
     *         newer than the distro-packaged daemon must be gated on its extension, not assumed
     *         (#820). {@code false} when the daemon cannot be asked.
     */
    public boolean hasApiExtension(String extension) {
        return apiExtensions().map(extensions -> extensions.contains(extension)).orElse(false);
    }

    /** What the daemon advertises in {@code /1.0}'s {@code api_extensions}, or empty when it cannot be asked. */
    private Optional<Set<String>> apiExtensions() {
        try {
            var resp = http().serverInfo();
            if (!resp.isSuccess()) return Optional.empty();
            var extensions = new java.util.HashSet<String>();
            for (var ext : resp.body().path("metadata").getField("api_extensions").asList()) {
                extensions.add(ext.asText());
            }
            return Optional.of(extensions);
        } catch (IncusException e) {
            return Optional.empty();
        }
    }

    /**
     * Whether this daemon can run virtual machines: {@code false} when it has no QEMU driver,
     * as on the macOS appliance, whose hypervisor exposes no {@code /dev/kvm} (#1391).
     * Empty when the daemon answers without saying. A daemon that cannot be reached is not
     * answered for here: that throws {@link IncusException}, as any other request to it would.
     */
    public Optional<Boolean> supportsVirtualMachines() {
        var resp = http().serverInfo();
        if (!resp.isSuccess()) return Optional.empty();
        return supportsVirtualMachines(resp.body().path("metadata").path("environment"));
    }

    /** {@link #supportsVirtualMachines()} from {@code /1.0}'s {@code environment}: its instance types, else its drivers. */
    static Optional<Boolean> supportsVirtualMachines(JqValue environment) {
        if (environment == null) return Optional.empty();
        var types = environment.path("instance_types");
        if (types.isArray()) {
            return Optional.of(types.asList().stream().anyMatch(t -> "virtual-machine".equals(t.asText())));
        }
        var driver = environment.path("driver").asText("");
        if (driver.isBlank()) return Optional.empty();
        return Optional.of(java.util.Arrays.stream(driver.split("\\|")).anyMatch(d -> d.strip().equals("qemu")));
    }

    public CowPoolProbe probeCowPool() {
        var resp = http().get("/1.0/storage-pools?recursion=1");
        if (!resp.isSuccess()) return new CowPoolProbe(false, null, null);
        for (var pool : resp.body().getField("metadata").asList()) {
            var driver = pool.path("driver").asText("");
            if (COW_DRIVERS.contains(driver)) {
                return new CowPoolProbe(true, pool.path("name").asText(), driver);
            }
        }
        return new CowPoolProbe(true, null, null);
    }

    /**
     * Find the best copy-on-write storage pool, if one exists.
     * Returns the pool name, or null if no CoW pool is available.
     */
    public String findCowPool() {
        return probeCowPool().poolName();
    }

    /**
     * Like {@link #findCowPool}, but throws instead of returning null so callers that
     * need a pool (instance creation, copy, image import) fail loudly rather than
     * silently falling back to the profile default — which may be a non-CoW pool.
     */
    public String requireCowPool() {
        var probe = probeCowPool();
        if (!probe.listed()) {
            throw new IncusException(
                    "Cannot list storage pools to select a CoW target — is the Incus daemon running?");
        }
        if (probe.poolName() == null) {
            throw new IncusException(noCowPoolMsg());
        }
        return probe.poolName();
    }

    /**
     * Name of a storage pool that can back a root disk, preferring a CoW pool but falling back to
     * any pool the daemon has. Returns null if there are none.
     *
     * {@link #findCowPool} returning null only means no <em>btrfs/zfs/lvm</em> pool exists — a
     * perfectly usable {@code dir} pool under some other name may still be there. Callers that
     * need a pool name to write into a profile must not assume "default" exists; pointing a root
     * disk at a nonexistent pool leaves the profile worse than it was found.
     */
    public String findUsablePool() {
        var cow = findCowPool();
        if (cow != null) return cow;
        var resp = http().get("/1.0/storage-pools?recursion=1");
        if (!resp.isSuccess()) return null;
        for (var pool : resp.body().getField("metadata").asList()) {
            var name = pool.path("name").asText("");
            if (!name.isEmpty()) return name;
        }
        return null;
    }

    /** Each pool's driver by name; empty when the listing cannot be read. */
    public Map<String, String> listPools() {
        var pools = poolListing();
        return pools == null ? Map.of() : drivers(pools);
    }

    /** {@link #listPools()}'s view of a {@link #listPoolInfo()} listing: each pool's driver. */
    public static Map<String, String> drivers(Map<String, PoolInfo> pools) {
        var result = new LinkedHashMap<String, String>();
        pools.forEach((name, info) -> result.put(name, info.driver()));
        return result;
    }

    /** A storage pool's driver and config keys. */
    public record PoolInfo(String driver, Map<String, String> config) {}

    /**
     * Every pool by name, with its driver and config, from one listing. Throws when Incus cannot
     * say, so a caller never takes a failed listing for a host with no pools.
     */
    public Map<String, PoolInfo> listPoolInfo() {
        var pools = poolListing();
        if (pools == null) throw new IncusException("Failed to list storage pools");
        return pools;
    }

    private Map<String, PoolInfo> poolListing() {
        var resp = http().get("/1.0/storage-pools?recursion=1");
        if (!resp.isSuccess()) return null;
        var result = new LinkedHashMap<String, PoolInfo>();
        for (var pool : resp.body().getField("metadata").asList()) {
            var name = pool.path("name").asText("");
            if (name.isEmpty()) continue;
            var config = new LinkedHashMap<String, String>();
            if (pool.path("config") instanceof JqObject entries) {
                for (var entry : entries.entries()) config.put(entry.getKey(), entry.getValue().asText(""));
            }
            result.put(name, new PoolInfo(pool.path("driver").asText(""), config));
        }
        return result;
    }

    public static String rootDiskPoolFromDevices(JqValue devices) {
        var name = rootDiskDeviceNameFromDevices(devices);
        if (name == null) return null;
        var pool = devices.path(name).path("pool").asText("");
        return pool.isEmpty() ? null : pool;
    }

    static String rootDiskDeviceNameFromDevices(JqValue devices) {
        if (!(devices instanceof JqObject allDevices)) return null;
        for (var name : allDevices.keys()) {
            var dev = allDevices.getField(name);
            if ("disk".equals(dev.pathText("type", "")) && "/".equals(dev.pathText("path", ""))) {
                return name;
            }
        }
        return null;
    }

    public boolean updateProfileRootDiskPool(String profile, String newPool) {
        return updateProfileRootDiskPool(profile, profileDevices(profile), newPool);
    }

    /** A device's config as a mutable map, e.g. to send it back changed: Incus replaces a device whole. */
    public static Map<String, String> deviceConfig(JqValue device) {
        var config = new LinkedHashMap<String, String>();
        if (device instanceof JqObject object) {
            object.forEach((key, value) -> config.put(key, value.asDisplayText("")));
        }
        return config;
    }

    public boolean updateProfileRootDiskPool(String profile, JqValue devices, String newPool) {
        var deviceName = rootDiskDeviceNameFromDevices(devices);
        if (deviceName == null) return false;
        var merged = deviceConfig(devices.path(deviceName));
        merged.put("pool", newPool);
        var resp = http().requestAndWait("PATCH", "/1.0/profiles/" + profile,
                Map.of("devices", Map.of(deviceName, merged)));
        return resp.isSuccess();
    }

    /** Default-project instances with a root disk; empty if they cannot be listed. */
    public List<InstanceRoot> listInstanceRoots() {
        var roots = instanceRoots();
        return roots == null ? List.of() : roots;
    }

    /** An instance with its Incus type, its status and the pool its root disk is on. */
    public record InstanceRoot(String name, String type, String pool, String status) {
        /** Running or paused: Incus moves neither between pools without a stop. */
        public boolean running() { return InstanceStatus.isRunning(status) || "Frozen".equalsIgnoreCase(status); }
    }

    /** Extracts instance roots from an already-fetched {@code recursion=1} instance listing. */
    public static List<InstanceRoot> instanceRoots(JqValue listing) {
        if (listing == null || !listing.isArray()) return List.of();
        var result = new ArrayList<InstanceRoot>();
        for (var inst : listing.asList()) {
            var name = inst.path("name").asText("");
            var pool = rootDiskPoolFromDevices(inst.path("expanded_devices"));
            if (!name.isEmpty() && pool != null) {
                result.add(new InstanceRoot(name, inst.path("type").asText(""), pool,
                        inst.path("status").asText("")));
            }
        }
        return result;
    }

    /** Default-project instances with a root disk, or null if they cannot be listed. */
    private List<InstanceRoot> instanceRoots() {
        var resp = http().get("/1.0/instances?recursion=1");
        if (!resp.isSuccess()) return null;
        return instanceRoots(resp.body().getField("metadata"));
    }

    /**
     * @param addressedNics the source's own NICs that pin an {@code ipv4.address}, as the copy
     *                      should have them: without it. Only {@code StaticIpAllocator.claim}
     *                      gives an instance an address (#815).
     */
    public record CopyPlan(String sourcePool, String sourceDriver, String targetPool, boolean cow,
                           Map<String, Map<String, String>> addressedNics) {
        public String fullCopyReason() {
            if (cow) return null;
            if (sourcePool == null) return "source has no root disk pool";
            return "source is on '" + sourcePool + "' (" + sourceDriver + "), not a copy-on-write pool";
        }
    }

    public CopyPlan planCopy(String source) {
        return planCopy(instanceMetadata(source));
    }

    /** {@link #planCopy(String)} from a source already read with {@link #instanceMetadata}. */
    public CopyPlan planCopy(JqValue sourceInstance) {
        var sourcePool = rootDiskPoolFromDevices(sourceInstance.path("expanded_devices"));
        var addressedNics = withoutStaticAddress(sourceInstance.path("devices"));
        var pools = listPools();
        if (pools.isEmpty()) {
            throw new IncusException(
                    "Cannot list storage pools to plan copy — is the Incus daemon running?");
        }
        var sourceDriver = sourcePool != null ? pools.getOrDefault(sourcePool, "") : null;
        if (sourcePool != null && isCowDriver(sourceDriver)) {
            return new CopyPlan(sourcePool, sourceDriver, sourcePool, true, addressedNics);
        }
        String cowPool = null;
        for (var entry : pools.entrySet()) {
            if (isCowDriver(entry.getValue())) {
                cowPool = entry.getKey();
                break;
            }
        }
        if (cowPool == null) {
            throw new IncusException(noCowPoolMsg());
        }
        return new CopyPlan(sourcePool, sourceDriver, cowPool, false, addressedNics);
    }

    /**
     * The NICs among an instance's own devices that pin an {@code ipv4.address}, each without it.
     * A branch of a branch would otherwise start with its source's address: Incus accepts a copy
     * whose NIC conflicts with another (it only logs it), and the proxy would map that address to
     * whichever of the two it lists last.
     */
    public static Map<String, Map<String, String>> withoutStaticAddress(JqValue devices) {
        var result = new LinkedHashMap<String, Map<String, String>>();
        if (!(devices instanceof JqObject all)) return result;
        all.forEach((name, device) -> {
            if (!isNic(device) || device.pathText("ipv4.address", "").isEmpty()) return;
            var config = deviceConfig(device);
            config.remove("ipv4.address");
            result.put(name, config);
        });
        return result;
    }

    /**
     * Return storage pool resource usage as a human-readable string.
     * Queries the pool's /resources endpoint for disk space details.
     */
    public String getStoragePoolUsage(String poolName) {
        if (poolName == null) return "";
        var usage = getPoolUsageBytes(poolName);
        if (usage == null) return "(could not query pool resources)";
        if (usage.totalBytes() == 0) return "(no space info)";
        return usage.format(poolName);
    }

    /**
     * A pool's space, and the one rule for when it is running short (#2204).
     * A pool is low or critical only when it is past the percentage <em>and</em> has less than a
     * fixed amount free: a percentage alone calls a large pool full while it still holds many builds,
     * and a free-space floor alone calls a small pool full while it is mostly empty.
     * Critical implies low.
     */
    public record PoolUsage(long usedBytes, long totalBytes) {
        private static final long GIB = 1024L * 1024 * 1024;
        public static final int LOW_PERCENT = 75;
        public static final long LOW_FREE_BYTES = 10 * GIB;
        /**
         * The level at which {@code isx branch} names {@code isx overview} (#2563): between low and
         * critical, under the same {@link #LOW_FREE_BYTES}, so a pool with room is never nagged.
         */
        public static final int HINT_PERCENT = 85;
        public static final int CRIT_PERCENT = 90;
        /**
         * Margin, not a build's size: btrfs can refuse writes with a few GiB still reported free,
         * and reclaiming space needs some itself.
         */
        public static final long CRIT_FREE_BYTES = 5 * GIB;
        /**
         * Below this, whatever the percentage, a branch is refused (#2555): its first writes would
         * fill the disk, and a full disk stops Incus itself, so nothing could be deleted any more.
         */
        public static final long EXHAUSTED_FREE_BYTES = 2 * GIB;

        public int percent() {
            return totalBytes == 0 ? 0 : (int) (usedBytes * 100 / totalBytes);
        }
        public long freeBytes() {
            return Math.max(0, totalBytes - usedBytes);
        }
        /** Amber: at least 75% used and under 10 GiB free. */
        public boolean isLow() {
            return totalBytes > 0 && percent() >= LOW_PERCENT && freeBytes() < LOW_FREE_BYTES;
        }
        /** At least 85% used and under 10 GiB free: time to choose what to destroy (#2563). */
        public boolean isHint() {
            return totalBytes > 0 && percent() >= HINT_PERCENT && freeBytes() < LOW_FREE_BYTES;
        }
        /** Red: at least 90% used and under 5 GiB free. */
        public boolean isCritical() {
            return totalBytes > 0 && percent() >= CRIT_PERCENT && freeBytes() < CRIT_FREE_BYTES;
        }
        /** Under 2 GiB free, on a pool of any size: too little to branch into (#2555). */
        public boolean isExhausted() {
            return totalBytes > 0 && freeBytes() < EXHAUSTED_FREE_BYTES;
        }
        /**
         * How short the pool is: the highest level that holds, NONE for one with room or unread.
         * Low, hint and critical each imply the ones below, but exhausted holds on its own: an
         * 8 GiB pool at 81% is exhausted without being at the hint.
         */
        public Level level() {
            if (isExhausted()) return Level.EXHAUSTED;
            if (isCritical()) return Level.CRITICAL;
            if (isHint()) return Level.HINT;
            if (isLow()) return Level.LOW;
            return Level.NONE;
        }
        /** The levels of {@link #level()}, lowest first. */
        public enum Level { NONE, LOW, HINT, CRITICAL, EXHAUSTED }
        public String format(String poolName) {
            return "%s pool: %dMiB used / %dMiB total (%d%% full)".formatted(
                    poolName, usedBytes / (1024 * 1024), totalBytes / (1024 * 1024), percent());
        }
    }

    public PoolUsage getPoolUsageBytes(String poolName) {
        if (poolName == null) return null;
        var resp = http().get("/1.0/storage-pools/" + poolName + "/resources");
        if (!resp.isSuccess()) return null;
        var space = resp.body().path("metadata").path("space");
        return new PoolUsage(space.path("used").asLong(0), space.path("total").asLong(0));
    }

    /**
     * Get memory usage for a specific container from /1.0/instances/{name}/state.
     */
    public long getContainerMemoryUsage(String name) {
        var resp = http().get("/1.0/instances/" + name + "/state");
        if (!resp.isSuccess()) return 0;
        return resp.body().path("metadata").path("memory").path("usage").asLong(0);
    }

    /**
     * Extract the first global IPv4 address from an Incus network state node.
     */
    public static String extractIpv4(JqValue networkNode) {
        if (!(networkNode instanceof JqObject networks)) return null;
        for (var entry : networks.entries()) {
            if (entry.getKey().equals("lo")) continue;
            var iface = entry.getValue();
            for (var addr : iface.getField("addresses").asList()) {
                if ("inet".equals(addr.pathText("family", ""))
                        && "global".equals(addr.pathText("scope", ""))) {
                    return addr.pathText("address", "");
                }
            }
        }
        return null;
    }

    /**
     * The pid of a running instance's init process -- a VM's QEMU -- or 0 when it is stopped or
     * the daemon cannot say. It changes at every start, so it tells one boot from the next.
     */
    public long pid(String name) {
        var state = runtimeState(name);
        return state == null ? 0 : Math.max(0, state.path("pid").asLong(0));
    }

    /**
     * The CPU time a running instance has used since it started, in nanoseconds, or -1 when the
     * daemon cannot say. One state read, nothing run in the guest.
     */
    public long cpuUsage(String name) {
        var state = runtimeState(name);
        var usage = state == null ? null : state.path("cpu").getField("usage");
        return usage == null || !usage.isIntegralNumber() ? -1 : usage.longValue();
    }

    /** Every global IPv4 address a running instance's interfaces hold, as its state reports them. */
    public List<String> ipv4Addresses(String name) {
        var resp = http().get("/1.0/instances/" + name + "/state");
        var addresses = new ArrayList<String>();
        if (!resp.isSuccess()) return addresses;
        var network = resp.body().getField("metadata").getField("network");
        if (network instanceof JqObject ifaces) {
            ifaces.forEach((ifaceName, iface) -> {
                if (ifaceName.equals("lo")) return;
                for (var addr : iface.getField("addresses").asList()) {
                    if ("inet".equals(addr.pathText("family", ""))
                            && "global".equals(addr.pathText("scope", ""))) {
                        addresses.add(addr.pathText("address", ""));
                    }
                }
            });
        }
        return addresses;
    }

    /**
     * The IPv4 address of an instance its caller already read, or "" when it has none: the
     * {@link Metadata#STATIC_IP} stamp, which every isx instance with a network carries, else the
     * address its live state gives. That costs a request, made only where a guest can hold an
     * address: an airgapped instance has no network device, and of the statuses only Stopped means
     * no guest. A Frozen one is paused, and Ready is a running guest that said so over /dev/incus.
     */
    public String ipv4Of(String name, JqValue instance) {
        var stamped = instance.path("config").pathText(Metadata.STATIC_IP, "");
        if (!stamped.isEmpty() || NetworkMode.isAirgapped(instance)
                || "Stopped".equalsIgnoreCase(instance.pathText("status", ""))) {
            return stamped;
        }
        var live = getContainerIpv4(name);
        return live == null ? "" : live;
    }

    /**
     * Get the IPv4 address for a running container, or null if unavailable.
     */
    public String getContainerIpv4(String name) {
        var resp = http().get("/1.0/instances/" + name + "/state");
        if (!resp.isSuccess()) return null;
        return extractIpv4(resp.body().path("metadata").path("network"));
    }

    /**
     * Create a bridge network with the given gateway IP if it doesn't already exist.
     *
     * @return {@code true} if the network was created, {@code false} if it already existed.
     */
    public boolean createBridgeIfMissing(String networkName, String gatewayIp) {
        if (networkExists(networkName)) return false;
        var config = Map.of(
                "ipv4.address", gatewayIp + "/24",
                "ipv4.nat", "true",
                "ipv6.address", "none");
        var createResp = http().requestAndWait("POST", "/1.0/networks",
                Map.of("name", networkName, "type", "bridge", "config", config));
        if (!createResp.isSuccess()) {
            throw new IncusException("Failed to create network " + networkName
                    + ": " + createResp.body().path("error").asText("unknown error"));
        }
        return true;
    }

    /**
     * Ensure the default profile has a root disk and a NIC.
     *
     * {@code incus admin init --minimal} normally populates these, but it is skipped whenever a
     * storage pool already exists — and when it fails, {@link #createBridgeIfMissing} and the
     * fallback CoW pool creation still leave a profile with no root device. Instances then fail
     * to create with "Failed getting root disk: No root device could be found".
     *
     * Only missing devices are added; existing ones are never rewritten.
     *
     * @return names of the devices that were added (empty if the profile was already complete).
     */
    public List<String> ensureDefaultProfileDevices(String pool, String networkName) {
        return ensureProfileDevices("default", pool, networkName);
    }

    /**
     * As {@link #ensureDefaultProfileDevices}, for an arbitrary profile. Separate so tests can
     * exercise the repair path against a scratch profile instead of breaking the real default one.
     */
    public List<String> ensureProfileDevices(String profile, String pool, String networkName) {
        // PATCH merges the devices map key-by-key, so sending only the additions leaves any
        // devices the user configured themselves untouched.
        var devices = missingProfileDevices(profile, pool, networkName);
        if (devices.isEmpty()) return List.of();

        var added = List.copyOf(devices.keySet());
        var patchResp = http().requestAndWait("PATCH", "/1.0/profiles/" + profile,
                Map.of("devices", devices));
        if (!patchResp.isSuccess()) {
            throw new IncusException("Failed to add " + added + " to profile '" + profile + "': "
                    + patchResp.body().path("error").asText("unknown error"));
        }
        return added;
    }

    /**
     * The devices {@link #ensureProfileDevices} would add to {@code profile}, by name; one read,
     * and nothing written.
     */
    public Map<String, Object> missingProfileDevices(String profile, String pool, String networkName) {
        var resp = http().get("/1.0/profiles/" + profile);
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to read profile '" + profile + "' "
                    + "(HTTP " + resp.statusCode() + ")");
        }
        var existing = resp.body().path("metadata").path("devices");
        var devices = new LinkedHashMap<String, Object>();
        if (!hasDeviceOfType(existing, "disk", "/")) {
            devices.put("root", Map.of("type", "disk", "path", "/", "pool", pool));
        }
        if (!hasDeviceOfType(existing, "nic", null)) {
            devices.put("eth0", Map.of("type", "nic", "name", "eth0", "network", networkName));
        }
        return devices;
    }

    /** The devices map of a profile, as configured (not expanded). */
    public JqValue profileDevices(String name) {
        var resp = http().get("/1.0/profiles/" + name);
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to read profile " + name
                    + " (HTTP " + resp.statusCode() + ")");
        }
        return resp.body().path("metadata").path("devices");
    }

    /** Create an empty profile. No-op if it already exists. */
    public void createProfile(String name) {
        var resp = http().requestAndWait("POST", "/1.0/profiles", Map.of("name", name));
        if (!resp.isSuccess() && resp.statusCode() != 409) {
            throw new IncusException("Failed to create profile " + name
                    + " (HTTP " + resp.statusCode() + ")");
        }
    }

    public void deleteProfile(String name) {
        var resp = http().requestAndWait("DELETE", "/1.0/profiles/" + name, null);
        if (!resp.isSuccess() && resp.statusCode() != 404) {
            throw new IncusException("Failed to delete profile " + name
                    + " (HTTP " + resp.statusCode() + ")");
        }
    }

    /**
     * Checks for a device of the given type, optionally requiring a specific {@code path}.
     * Device names are conventional, not guaranteed, so match on type rather than on "root"/"eth0".
     */
    private static boolean hasDeviceOfType(JqValue devices, String type, String path) {
        // A devices map is an object (device name to config): asList() would be empty
        if (!(devices instanceof JqObject byName)) return false;
        for (var device : byName.values()) {
            if (!type.equals(device.pathText("type", ""))) continue;
            if (path == null || path.equals(device.pathText("path", ""))) return true;
        }
        return false;
    }

    public void deleteNetwork(String networkName) {
        var resp = http().requestAndWait("DELETE", "/1.0/networks/" + networkName, null);
        if (!resp.isSuccess() && resp.statusCode() != 404) {
            throw new IncusException("Failed to delete network " + networkName
                    + " (HTTP " + resp.statusCode() + ")");
        }
    }

    /** Whether a network exists; throws when Incus cannot say. */
    public boolean networkExists(String networkName) {
        var resp = http().get("/1.0/networks/" + networkName);
        if (resp.isSuccess()) return true;
        if (resp.statusCode() == 404) return false;
        throw new IncusException("Failed to check network " + networkName
                + " (HTTP " + resp.statusCode() + "): " + resp.body().pathText("error", "unknown error"));
    }

    /**
     * Get a config value from a named network (e.g. "incusbr0").
     * Returns empty string if the key is not set.
     */
    public String networkConfigGet(String networkName, String key) {
        var resp = http().get("/1.0/networks/" + networkName);
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to get network config " + key + " from " + networkName
                    + ": " + resp.body().pathText("error", "unknown error"));
        }
        var value = resp.body().path("metadata").path("config").path(key);
        return value.isMissingNode() || value.isNull() ? "" : value.asText();
    }

    /**
     * The IPv4 addresses a network's DHCP server holds for someone: its leases, live or left by
     * a stopped instance until they expire, and its reservations. dnsmasq will not hand a
     * reserved address to a new client while another MAC holds a lease on it.
     */
    public Set<String> networkLeaseAddresses(String networkName) {
        var resp = http().get("/1.0/networks/" + networkName + "/leases");
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to read the DHCP leases of " + networkName
                    + ": " + resp.body().pathText("error", "unknown error"));
        }
        var addresses = new HashSet<String>();
        for (var lease : resp.body().getField("metadata").asList()) {
            var address = lease.path("address").asText("");
            if (!address.isEmpty() && !address.contains(":")) addresses.add(address);
        }
        return addresses;
    }

    /** Every config value of a named network, from one read; for callers that need several. */
    public Map<String, String> networkConfig(String networkName) {
        var resp = http().get("/1.0/networks/" + networkName);
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to get network config from " + networkName
                    + ": " + resp.body().pathText("error", "unknown error"));
        }
        var config = new HashMap<String, String>();
        var metadataConfig = resp.body().getField("metadata").getField("config");
        if (metadataConfig instanceof JqObject configObj) {
            configObj.forEach((key, value) -> {
                if (!value.isNull()) config.put(key, value.asDisplayText(""));
            });
        }
        return config;
    }

    /**
     * Set a config value on a named network (e.g. "incusbr0").
     */
    public void networkConfigSet(String networkName, String key, String value) {
        var resp = http().requestAndWait("PATCH", "/1.0/networks/" + networkName,
                Map.of("config", Map.of(key, value)));
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to set network config " + key + " on " + networkName
                    + ": " + resp.body().pathText("error", "unknown error"));
        }
    }

    /**
     * What decides whether this Incus can filter an instance's NIC, from one {@code GET /1.0}.
     *
     * @param firewallDriver the driver Incus installs network filters with: {@code nftables} or
     *        {@code xtables}, empty when it does not say
     * @param apiExtensions what it advertises in {@code api_extensions}
     */
    public record NetworkFiltering(String firewallDriver, Set<String> apiExtensions) {
        public NetworkFiltering {
            apiExtensions = Set.copyOf(apiExtensions);
        }
    }

    /**
     * {@link NetworkFiltering} as {@code GET /1.0} reports it.
     *
     * @throws IncusException when the daemon cannot be asked
     */
    public NetworkFiltering networkFiltering() {
        // Asked now: ProxyOnlyAcl explains a refusal by an Incus whose firewall changed since
        var resp = http().serverInfoFresh();
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to read the Incus server info (HTTP " + resp.statusCode() + ")");
        }
        var metadata = resp.body().path("metadata");
        var extensions = new HashSet<String>();
        for (var ext : metadata.path("api_extensions").asList()) extensions.add(ext.asText());
        return new NetworkFiltering(metadata.path("environment").pathText("firewall", ""), extensions);
    }

    /**
     * Make the network ACL {@code name} exactly these egress rules and no ingress rules, creating
     * it if it does not exist: one request when it does. Each rule is a map of Incus's rule fields
     * ({@code action}, {@code destination}, {@code protocol}, ...).
     */
    public void putNetworkAcl(String name, String description, List<Map<String, String>> egress) {
        var body = new LinkedHashMap<String, Object>();
        body.put("description", description);
        body.put("egress", egress);
        body.put("ingress", List.of());
        var resp = http().requestAndWait("PUT", "/1.0/network-acls/" + name, body);
        if (resp.statusCode() == 404) {
            var create = new LinkedHashMap<>(body);
            create.put("name", name);
            resp = http().requestAndWait("POST", "/1.0/network-acls", create);
            // Another isx created it between the two: it is there now, so write ours over it
            if (resp.statusCode() == 409) resp = http().requestAndWait("PUT", "/1.0/network-acls/" + name, body);
        }
        if (!resp.isSuccess()) throw failedOp(resp, "Failed to write network ACL " + name);
    }

    /**
     * Delete the network ACL {@code name}: whether it is gone. Incus refuses while a NIC uses it,
     * which leaves it in place.
     */
    public boolean deleteNetworkAcl(String name) {
        var resp = http().requestAndWait("DELETE", "/1.0/network-acls/" + name, null);
        return resp.isSuccess() || resp.statusCode() == 404;
    }

    /**
     * Find the NIC device name attached to a given network on an instance.
     * Checks expanded_devices to include profile-inherited devices.
     * Returns null if no matching NIC device is found.
     */
    public String findNicDeviceName(String instance, String networkName) {
        var resp = http().get("/1.0/instances/" + instance);
        if (!resp.isSuccess()) return null;
        return nicDeviceName(resp.body().path("metadata"), networkName);
    }

    public static boolean isNic(JqValue device) {
        return "nic".equals(device.pathText("type", ""));
    }

    /**
     * Whether a device reaches a network: a NIC, an InfiniBand device, which reaches one without
     * any NIC, or a {@code proxy} bound in the instance that connects to a TCP or UDP address: it
     * listens in the guest and connects from the host (#1518). A proxy bound on the host, the
     * default, only reaches into the instance, and one that connects to a host Unix socket (an X11
     * or audio forward) reaches that socket only.
     */
    public static boolean isNetworkDevice(JqValue device) {
        return switch (device.pathText("type", "")) {
            case "nic", "infiniband" -> true;
            case "proxy" -> "instance".equals(device.pathText("bind", ""))
                    && !device.pathText("connect", "").startsWith("unix:");
            default -> false;
        };
    }

    /**
     * Whether a device passes host hardware through, which may be a network card: a {@code pci}
     * or {@code usb} device. A {@code gpu} device is not one: Incus accepts it only for a GPU.
     */
    public static boolean isPassthrough(JqValue device) {
        var type = device.pathText("type", "");
        return "pci".equals(type) || "usb".equals(type);
    }

    /** As {@link #findNicDeviceName}, from an instance representation already read. */
    public static String nicDeviceName(JqValue instanceMetadata, String networkName) {
        var expandedDevices = instanceMetadata.getField("expanded_devices");
        if (!(expandedDevices instanceof JqObject allDevices)) return null;
        for (var entry : allDevices.entries()) {
            var dev = entry.getValue();
            if (isNic(dev) &&
                (networkName.equals(dev.path("network").asText()) ||
                 networkName.equals(dev.path("parent").asText()))) {
                return entry.getKey();
            }
        }
        return null;
    }

    /**
     * Launch a new container or VM from an image.
     * The image may be a local alias ("my-image") or a remote reference
     * ("images:fedora/44"). Remote references are resolved by reading the
     * Incus client config to get the server URL and protocol — the REST API
     * does not understand the "remote:alias" CLI shorthand and needs the full
     * server URL instead.
     */
    public void launch(String image, String name, MachineType type) {
        create(image, name, type);
        start(name);
    }

    /**
     * Create a new instance from an image without starting it.
     * Use this when you need to configure the instance (e.g. disk size)
     * before first boot.
     */
    public void create(String image, String name, MachineType type) {
        create(image, name, type, Map.of());
    }

    /** As above, with {@code config} set by the create request itself. */
    public void create(String image, String name, MachineType type, Map<String, String> config) {
        var http = http();
        var body = new LinkedHashMap<String, Object>();
        body.put("name", name);
        body.put("type", type.incusApiType());
        if (!config.isEmpty()) body.put("config", config);
        body.put("source", resolveImageSource(image));
        body.put("storage", requireCowPool());
        var resp = http.requestAndWait("POST", "/1.0/instances", body);
        if (!resp.isSuccess()) throw new IncusException("Failed to create " + name);
    }

    /**
     * Build the REST API source object for an image reference.
     * Handles both local aliases and "remote:alias" notation by reading
     * the Incus client config to resolve the remote's server URL.
     */
    private static Map<String, Object> resolveImageSource(String image) {
        if (image.startsWith("sha256:")) {
            return Map.of("type", "image", "fingerprint", image.substring("sha256:".length()));
        }
        int colon = image.indexOf(':');
        if (colon < 0) {
            return Map.of("type", "image", "alias", image);
        }
        var remoteName = image.substring(0, colon);
        var alias = image.substring(colon + 1);
        var problems = new ArrayList<String>();
        var remote = readIncusRemote(remoteName, Environment.incusConfigCandidates(), problems);
        if (remote == null) {
            throw new IncusException(problems.isEmpty()
                    ? unknownRemoteMsg(remoteName, image, Platform.isMacOS())
                    : unusableRemoteMsg(remoteName, image, problems, Platform.isMacOS()));
        }
        var source = new LinkedHashMap<String, Object>();
        source.put("type", "image");
        source.put("mode", "pull");
        source.put("server", remote.addr());
        source.put("protocol", remote.protocol());
        source.put("alias", alias);
        return source;
    }

    /**
     * The macOS host has no {@code incus} CLI to add a remote with (#939), so there the message
     * names what {@link #readIncusRemote} reads instead.
     */
    static String unknownRemoteMsg(String remoteName, String image, boolean macOS) {
        return "Unknown Incus remote '" + remoteName + "' for image '" + image + "'. " + (macOS
                ? remotesFormatHint()
                : "Add it with: incus remote add " + remoteName + " <url>");
    }

    /**
     * A config file isx found could not be read, or names the remote without an addr (#1221):
     * saying the remote is unknown would send the user to add what may already be there. On Linux
     * the file is the incus CLI's own, which needs the same repair, so only macOS gets the format.
     */
    static String unusableRemoteMsg(String remoteName, String image, List<String> problems, boolean macOS) {
        var why = String.join("; ", problems.stream()
                .map(p -> p.endsWith(".") ? p.substring(0, p.length() - 1) : p).toList());
        return "Cannot resolve Incus remote '" + remoteName + "' for image '" + image + "': " + why + "."
                + (macOS ? " " + remotesFormatHint() : "");
    }

    private static String remotesFormatHint() {
        return "isx knows '" + String.join("', '", WELL_KNOWN_REMOTES.keySet())
                + "' and reads others, each with an addr (the protocol defaults to " + DEFAULT_REMOTE_PROTOCOL
                + "), from the 'remotes:' section of "
                + Environment.incusConfigCandidates().getFirst() + ".";
    }

    record RemoteConfig(String addr, String protocol) {}

    /** The protocol of a remote whose entry names none, and of the well-known ones. */
    static final String DEFAULT_REMOTE_PROTOCOL = "simplestreams";

    private static final Map<String, RemoteConfig> WELL_KNOWN_REMOTES = Map.of(
            "images", new RemoteConfig("https://images.linuxcontainers.org", DEFAULT_REMOTE_PROTOCOL)
    );

    /**
     * Read a named remote's configuration from the first of {@code candidates} that defines it.
     * Falls back to well-known defaults (e.g. "images") when no config file
     * defines the remote — common on macOS where there is no host-side Incus CLI.
     * A file that exists but cannot be parsed, or names the remote without a usable addr, adds
     * the file and the reason to {@code problems} (#1221), and then no well-known fallback
     * applies: what isx could not read may be the mirror the user meant instead, and the incus
     * CLI refuses a broken config too.
     */
    static RemoteConfig readIncusRemote(String name, List<Path> candidates, List<String> problems) {
        boolean unusable = false;
        for (var path : candidates) {
            if (!Files.exists(path)) continue;
            JqValue root;
            try {
                root = io.hyperfoil.tools.jjq.yaml.JqYaml.parse(
                        Files.readString(path, java.nio.charset.StandardCharsets.UTF_8));
            } catch (Exception e) {
                problems.add(YamlErrors.friendly(path.toString(), e));
                unusable = true;
                continue;
            }
            if (root == null) continue;
            // jjq reads an absent key as null; only a present non-mapping is a broken file
            var remotes = root.getField("remotes");
            if (!remotes.isNull() && !remotes.isObject()) {
                problems.add(path + " has a 'remotes:' that is not a mapping of remote names");
                unusable = true;
                continue;
            }
            // Present but null (an empty 'name:') is a remote with no addr, not an absent one
            if (!(remotes instanceof JqObject remotesObj) || !remotesObj.keys().contains(name)) continue;
            var remoteNode = remotes.getField(name);
            var addrNode = remoteNode.getField("addr");
            var addr = addrNode.isString() ? addrNode.asText().strip() : "";
            if (addr.isEmpty()) {
                // It quotes the file's keys: one line, as YamlErrors.friendly makes the parse errors.
                problems.add(OutputFormat.oneLine(path + " defines remote '" + name + "' " + whyNoAddr(remoteNode)));
                unusable = true;
                continue;
            }
            var protocol = remoteNode.getField("protocol").asDisplayText("");
            return new RemoteConfig(addr, protocol.isEmpty() ? DEFAULT_REMOTE_PROTOCOL : protocol);
        }
        return unusable ? null : WELL_KNOWN_REMOTES.get(name);
    }

    /** What is wrong with a remote's entry that yields no addr, for the user who wrote it. */
    private static String whyNoAddr(JqValue remote) {
        if (!(remote instanceof JqObject remoteObj)) {
            var shape = remote.isArray() ? "a list" : remote.isNull() ? "an empty value" : "a single value";
            return "as " + shape + ", where isx needs a mapping with an 'addr'";
        }
        if (!remoteObj.keys().contains("addr")) {
            var keys = new ArrayList<String>(remoteObj.keys());
            return "with no 'addr'" + (keys.isEmpty() ? "" : " (it has: " + String.join(", ", keys) + ")");
        }
        var addr = remote.getField("addr");
        return addr.isString() || addr.isNull() ? "with an empty 'addr'" : "with an 'addr' that is not a URL";
    }

    /**
     * Copy (clone) an existing container/VM.
     * Follows the source instance's pool when it is CoW; otherwise targets
     * the first available CoW pool. Throws if no CoW pool is available.
     */
    public void copy(String source, String target) {
        copy(source, target, planCopy(source));
    }

    public void copy(String source, String target, CopyPlan plan) {
        copy(source, target, plan, Map.of());
    }

    /** {@link #copy(String, String)} with {@code configOverrides} set by the copy request itself. */
    public void copy(String source, String target, Map<String, String> configOverrides) {
        copy(source, target, planCopy(source), configOverrides);
    }

    /**
     * Copy with {@code config} keys set on the copy itself, in the same request: Incus lays them
     * over the source's config. This is how an instance can be created already carrying
     * metadata its creator stamps, with no window in which it exists without it.
     */
    public void copy(String source, String target, CopyPlan plan, Map<String, String> configOverrides) {
        copy(source, target, plan, configOverrides, Map.of());
    }

    /**
     * {@link #copy(String, String, CopyPlan, Map)} with {@code devices} set on the copy in the same
     * request, each replacing the source's device of that name whole, and laid over the plan's
     * {@link CopyPlan#addressedNics}. A device given here keeps no address unless it names one,
     * and shares nothing of the host ({@link HostShare#NONE}).
     */
    public void copy(String source, String target, CopyPlan plan, Map<String, String> configOverrides,
                     Map<String, Map<String, String>> deviceOverrides) {
        deviceOverrides.forEach((name, device) -> HostShare.NONE.requireFits(name, device.get("type")));
        var http = http();
        if (plan.targetPool() == null) {
            throw new IncusException("No target storage pool for copy — " + plan.fullCopyReason());
        }
        var body = new LinkedHashMap<String, Object>();
        body.put("name", target);
        body.put("source", Map.of("type", "copy", "source", source));
        body.put("storage", plan.targetPool());
        // A device in the request replaces the source's whole; an empty config value unsets.
        // The copy keeps no address, on its NIC or in the metadata the proxy identifies it by,
        // and none of its source's secret, credential grant or delivery stamp (#934, #1107).
        var devices = new LinkedHashMap<String, Map<String, String>>(plan.addressedNics());
        devices.putAll(deviceOverrides);
        if (!devices.isEmpty()) body.put("devices", devices);
        var config = new LinkedHashMap<String, String>();
        config.put(Metadata.STATIC_IP, "");
        config.put(Metadata.STATIC_GATEWAY, "");
        // Owed to the source's guest; the copy gets its own file when it is branched
        config.put(Metadata.NETWORK_PUSH_PENDING, "");
        // About the source alone (#3884): whoever stops or deletes the source clears its mark there,
        // never the copy's, which would stay busy; and the boot is the source VM's process
        config.put(Metadata.PENDING_OP, "");
        config.put(Metadata.AGENT_RESTART_BOOT, "");
        config.put(Metadata.INSTANCE_SECRET_SHA256, "");
        config.put(Metadata.INSTANCE_PROOF_ID, "");
        config.put(Metadata.INSTANCE_PROOF_SHA256, "");
        config.put(Metadata.INSTANCE_SECRET_BOOT, "");
        config.putAll(configOverrides);
        body.put("config", config);
        var resp = http.requestAndWait("POST", "/1.0/instances", body);
        if (!resp.isSuccess()) throw failedOp(resp, "Failed to copy " + source + " to " + target);
    }

    /** What {@code instance} printed on its console, or the last log Incus lists for it without one; empty for none. */
    public Printed getLog(String instance) {
        var logsResp = http().get("/1.0/instances/" + instance + "/logs");
        if (!logsResp.isSuccess()) return Printed.of("");
        var logs = logsResp.body().path("metadata");
        // Prefer lxc.console (actual console output with kernel messages like "Exec format error").
        // Fall back to the last entry in the list if the console log isn't present.
        String consolePath = null, lastPath = null;
        for (var log : logs.asList()) {
            var path = log.asDisplayText("");
            lastPath = path;
            if (path.endsWith("lxc.console")) consolePath = path;
        }
        var logPath = consolePath != null ? consolePath : lastPath;
        return Printed.of(logPath == null ? "" : http().getText(logPath));
    }

    private static final byte[] START_STATE_BODY =
            "{\"action\":\"start\",\"timeout\":30,\"force\":false}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    private static final byte[] STOP_30_STATE_BODY =
            "{\"action\":\"stop\",\"timeout\":30,\"force\":false}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    private static final byte[] FORCE_STOP_STATE_BODY =
            "{\"action\":\"stop\",\"timeout\":30,\"force\":true}".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    private static final byte[] RESTART_STATE_BODY =
            "{\"action\":\"restart\",\"timeout\":30,\"force\":false}".getBytes(java.nio.charset.StandardCharsets.UTF_8);

    /**
     * Start a stopped container/VM.
     */
    public void start(String name) {
        var resp = http().requestAndWait("PUT", "/1.0/instances/" + name + "/state", START_STATE_BODY);
        if (!resp.isSuccess()) throw new IncusException("Failed to start " + name);
    }

    /**
     * Stop a running container/VM.
     */
    public void stop(String name) {
        stop(name, 30);
    }

    /**
     * Stop a running container/VM, giving its guest {@code timeoutSeconds} to shut down. A VM is
     * asked through ACPI, which needs no incus-agent; the stop fails if the guest ignores it.
     */
    public void stop(String name, int timeoutSeconds) {
        Object body = timeoutSeconds == 30
                ? STOP_30_STATE_BODY
                : Map.of("action", "stop", "timeout", timeoutSeconds, "force", false);
        var resp = http().requestAndWait("PUT", "/1.0/instances/" + name + "/state", body);
        if (!resp.isSuccess()) throw new IncusException("Failed to stop " + name);
    }

    /**
     * Force-stop a container/VM, even if it is in an Error state.
     */
    public void forceStop(String name) {
        var resp = http().requestAndWait("PUT", "/1.0/instances/" + name + "/state", FORCE_STOP_STATE_BODY);
        if (!resp.isSuccess()) throw new IncusException("Failed to force-stop " + name);
    }

    /**
     * Restart a container/VM.
     */
    public void restart(String name) {
        var resp = http().requestAndWait("PUT", "/1.0/instances/" + name + "/state", RESTART_STATE_BODY);
        if (!resp.isSuccess()) throw new IncusException("Failed to restart " + name);
    }

    /**
     * Delete a container/VM.
     * If force is true, stops the instance first (REST API does not accept delete of a running instance).
     */
    public void delete(String name, boolean force) {
        delete(name, force, instanceMetadata(name));
    }

    /** {@link #delete(String, boolean)} reusing metadata the caller already read. */
    public void delete(String name, boolean force, JqValue meta) {
        if (meta == null) meta = instanceMetadata(name);
        // One read of each (and once per DeleteBatch), for the storage check, the accounting and stale volumes
        var pools = poolsForDelete();
        // Before the stop: a refused delete must leave a running instance running.
        requireStorageOnDisk(name, meta, pools);
        var rootPool = rootDiskPoolFromDevices(meta.path("expanded_devices"));
        var accounting = accountingBeforeDelete("btrfs".equals(pools.get(rootPool)) ? rootPool : null);
        // Settled even when the stop or the DELETE throws: the threshold is already 0, and outside
        // a batch nothing else would put it back, so deletes isx does not make would go untraced
        // until the next mount
        try {
            var http = http();
            if (force && !"Stopped".equalsIgnoreCase(meta.pathText("status", ""))) {
                try {
                    // Sent again if its answer was lost: a failure here is ignored, and Incus
                    // refuses to delete an instance that still runs.
                    http.requestReplayableAndWait("PUT", "/1.0/instances/" + name + "/state",
                            FORCE_STOP_STATE_BODY);
                } catch (Exception ignored) {
                    // May already be stopped — proceed to delete.
                }
            }
            var resp = http.requestAndWait("DELETE", "/1.0/instances/" + name, null);
            if (!resp.isSuccess()) throw new IncusException("Failed to delete " + name);
            var volumeType = "virtual-machine".equals(meta.pathText("type", "")) ? "virtual-machine" : "container";
            cleanupStaleVolumes(name, volumeType, pools.keySet());
        } finally {
            accountingAfterDelete(accounting);
        }
    }

    /** A btrfs pool's accounting as {@link PoolAccounting#beforeDeletes} left it, or none. */
    private record DeleteAccounting(String pool, BtrfsUsage.DropAccounting status) {
        static final DeleteAccounting NONE = new DeleteAccounting(null, BtrfsUsage.DropAccounting.UNAVAILABLE);
    }

    /**
     * What deletes do to a btrfs pool's qgroup accounting (#2061). Package-private and swappable,
     * like {@link #subvolumeLister}: the host's runs sudo and writes sysfs, which no test may do to
     * the host's own pools.
     */
    interface PoolAccounting {
        /** Before the first delete on {@code pool}: returns the status the settle goes by. */
        BtrfsUsage.DropAccounting beforeDeletes(String pool);

        /** After the last one. */
        void afterDeletes(String pool, BtrfsUsage.DropAccounting before);

        /** Put back the threshold {@code beforeDeletes} replaced, alone, as isx exits before its settle. */
        default void restoreThreshold(String pool, int threshold) {}

        PoolAccounting HOST = new PoolAccounting() {
            @Override
            public BtrfsUsage.DropAccounting beforeDeletes(String pool) {
                return BtrfsUsage.skipDropAccounting(pool);
            }

            @Override
            public void afterDeletes(String pool, BtrfsUsage.DropAccounting before) {
                // A pool that still traces drops gets the throttled check it always did, since its
                // cleaner can take minutes
                if (before.status().skipsDropAccounting()) BtrfsUsage.settleDeletes(pool, before);
                else BtrfsUsage.repairIfInconsistentThrottled(() -> pool);
            }

            @Override
            public void restoreThreshold(String pool, int threshold) {
                BtrfsUsage.restoreThreshold(pool, threshold);
            }
        };
    }

    /**
     * The thresholds isx replaced and no settle has put back yet, each with how to put it back.
     * Process-wide, since a threshold belongs to the pool, not to a client. Keyed by the delete's
     * own accounting, by identity: a settle removes only what its own delete held, never a later
     * delete's on the same pool that replaced the threshold again after this settle put it back.
     */
    private static final Map<DeleteAccounting, Runnable> REPLACED_THRESHOLDS =
            java.util.Collections.synchronizedMap(new java.util.IdentityHashMap<>());
    private static final java.util.concurrent.atomic.AtomicBoolean RESTORE_HOOK = new java.util.concurrent.atomic.AtomicBoolean();
    /** Set by the restore hook before it reads what is held: a delete after that writes no threshold. */
    private static final java.util.concurrent.atomic.AtomicBoolean EXITING = new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Hold a replaced threshold until its settle, and put it back if isx exits first: Ctrl-C or
     * SIGTERM during {@code isx destroy --all-*}, {@code isx clean} or the TUI's batch delete never
     * reaches the batch's close. Left at 0, every delete isx does not make, a plain
     * {@code incus delete} or Incus pruning an image, would go untraced and leave the accounting
     * inconsistent until the next mount, and isx's own next delete, reading 0, would put nothing
     * back. The hook writes the threshold alone; the next isx delete, TUI refresh, build or doctor
     * run rescans. A SIGKILL runs no hook, and leaves the pool at 0 until the next mount.
     */
    private void holdReplacedThreshold(DeleteAccounting accounting) {
        int restoreTo = accounting.status().restoreTo();
        if (accounting.pool() == null || restoreTo < 0) return;
        var accountingOf = poolAccounting;
        var pool = accounting.pool();
        REPLACED_THRESHOLDS.put(accounting, () -> accountingOf.restoreThreshold(pool, restoreTo));
    }

    /** How the restore hook is registered: the JVM's, or a test's recorder. */
    interface ShutdownHooks {
        /** Throws {@link IllegalStateException} once the JVM is shutting down. */
        void add(Thread hook);
    }

    static ShutdownHooks shutdownHooks = hook -> Runtime.getRuntime().addShutdownHook(hook);

    /**
     * Register the restore hook once, before the first threshold write rather than after it: a
     * signal between the two would leave 0 with nothing to put it back. False when the JVM is
     * already shutting down, so no hook can run: that delete then keeps the threshold, traced as
     * before, and gets the throttled repair of a pool that traces drops.
     */
    private static boolean restoreHookRegistered() {
        if (RESTORE_HOOK.get()) return true;
        synchronized (RESTORE_HOOK) {
            if (RESTORE_HOOK.get()) return true;
            try {
                shutdownHooks.add(new Thread(IncusClient::restoreAtExit, "isx-threshold-restore"));
            } catch (IllegalStateException shuttingDown) {
                return false;
            }
            RESTORE_HOOK.set(true);
            return true;
        }
    }

    /** Forget every held threshold and the hook's registration. Test-only. */
    static void resetReplacedThresholdsForTest() {
        REPLACED_THRESHOLDS.clear();
        RESTORE_HOOK.set(false);
        EXITING.set(false);
    }

    /**
     * The hook itself: mark isx as exiting, then put back what is held. A delete whose write was
     * still in flight holds its threshold after this read the map, and so puts it back itself
     * ({@link #accountingBeforeDelete}); one that starts later writes none.
     */
    static void restoreAtExit() {
        EXITING.set(true);
        restoreReplacedThresholds();
    }

    /** Put back {@code accounting}'s threshold now, unless a settle, the hook or the delete already took it. */
    private static void restoreHeld(DeleteAccounting accounting) {
        var restore = REPLACED_THRESHOLDS.remove(accounting);
        if (restore == null) return;
        try {
            restore.run();
        } catch (RuntimeException ignored) {
            // Best-effort, at exit
        }
    }

    /** The shutdown hook's work: put back every threshold still held. Package-private for tests. */
    static void restoreReplacedThresholds() {
        List<DeleteAccounting> held;
        synchronized (REPLACED_THRESHOLDS) {
            held = List.copyOf(REPLACED_THRESHOLDS.keySet());
        }
        held.forEach(IncusClient::restoreHeld);
    }

    /** The pools whose replaced threshold is still held. Test-only. */
    static Set<String> replacedThresholdPoolsForTest() {
        synchronized (REPLACED_THRESHOLDS) {
            return REPLACED_THRESHOLDS.keySet().stream().map(DeleteAccounting::pool)
                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
        }
    }

    PoolAccounting poolAccounting = PoolAccounting.HOST;

    private final Object deleteBatchLock = new Object();
    private int deleteBatchDepth;
    /** Each btrfs pool's accounting from its first delete in the open batch, by pool. */
    private final Map<String, DeleteAccounting> batchAccounting = new LinkedHashMap<>();
    /** Storage pools and the btrfs subvolume listings deletes confirm against, across an open {@link DeleteBatch}. */
    private Map<String, String> batchPools;
    private final Map<String, Set<InstanceSubvolumes.Ref>> batchSubvolumes = new HashMap<>();
    /** Bumped by every {@link #forgetBatchListings}, so a listing made across one is never kept. */
    private long batchListingGeneration;
    /** The host-wide {@link #renames} token {@link #batchSubvolumes} were listed under; null before the first. */
    private String batchRenameToken;
    /** Renames and moves by any isx process on this host, which a batch's listings must not predate (#3298). */
    RenameGeneration renames = RenameGeneration.ofHost();
    /**
     * The threads with a {@link DeleteBatch} open, and how many each: only their deletes reuse the
     * batch's listings, since a delete another thread makes on the shared client (the TUI's) may be
     * of a record the batch's listing predates.
     */
    private final Map<Thread, Integer> batchOpeners = new HashMap<>();

    /**
     * Deletes made until this closes settle the pool once, at the end, rather than after each one
     * (#2061): {@code isx destroy} of several instances, the TUI's batch delete, {@code isx clean}.
     * A delete outside a batch settles on its own.
     *
     * <p>The batch belongs to the client, not to the thread that opened it: while it is open, a
     * delete this client makes on any thread is settled at its close too. That is deliberate. The
     * batch holds the pool at threshold 0, so such a delete would find nothing to put back, and a
     * rescan it started on its own would be undone by the batch's next delete; the batch's settle
     * covers it, on whichever pool it was.
     */
    public final class DeleteBatch implements AutoCloseable {
        private boolean closed;
        private final Thread opener = Thread.currentThread();

        private DeleteBatch() {}

        @Override
        public void close() {
            List<DeleteAccounting> settle = List.of();
            synchronized (deleteBatchLock) {
                if (closed) return;
                closed = true;
                batchOpeners.computeIfPresent(opener, (t, n) -> n > 1 ? n - 1 : null);
                if (--deleteBatchDepth == 0) {
                    settle = List.copyOf(batchAccounting.values());
                    batchAccounting.clear();
                    batchPools = null;
                    batchSubvolumes.clear();
                    batchRenameToken = null;
                }
            }
            settle.forEach(IncusClient.this::settleDeletes);
        }
    }

    /** Under {@link #deleteBatchLock}: whether this thread's deletes may reuse an open batch's listings. */
    private boolean inOwnBatch() {
        return deleteBatchDepth > 0 && batchOpeners.containsKey(Thread.currentThread());
    }

    /**
     * The pools a delete checks, from an open {@link DeleteBatch}'s one listing; an empty (failed)
     * listing is never kept, so one failure does not switch the storage check, the accounting and
     * the stale-volume cleanup off for the rest of the batch.
     */
    private Map<String, String> poolsForDelete() {
        synchronized (deleteBatchLock) {
            if (inOwnBatch() && batchPools != null) return batchPools;
        }
        var pools = listPools();
        if (!pools.isEmpty()) {
            synchronized (deleteBatchLock) {
                if (inOwnBatch() && batchPools == null) batchPools = pools;
            }
        }
        return pools;
    }

    /**
     * The pool's subvolumes for a delete's storage check: an open {@link DeleteBatch}'s listing
     * when it places {@code ref}, else a fresh one, which the batch then keeps. A cached listing only
     * ever confirms: what it predates is listed again before anything is refused, and an empty
     * (failed) listing is never kept, so one failure does not switch the check off for the batch.
     */
    private Set<InstanceSubvolumes.Ref> subvolumesForDelete(String pool, InstanceSubvolumes.Ref ref) {
        boolean inBatch;
        synchronized (deleteBatchLock) {
            inBatch = inOwnBatch();
        }
        if (!inBatch) return freshSubvolumes(pool);
        // Read before listing: a rename another process makes while this one lists changes it again
        var token = renames.read();
        long generation;
        synchronized (deleteBatchLock) {
            if (!token.equals(batchRenameToken)) {
                // Another isx process renamed or moved an instance since the batch listed (#3298)
                batchSubvolumes.clear();
                batchRenameToken = token;
            }
            var cached = inOwnBatch() ? batchSubvolumes.get(pool) : null;
            if (cached != null && cached.contains(ref)) return cached;
            generation = batchListingGeneration;
        }
        var parsed = freshSubvolumes(pool);
        if (!parsed.isEmpty()) {
            synchronized (deleteBatchLock) {
                // Not when a rename or move dropped the listings while this one was made: it may be from its middle
                if (inOwnBatch() && generation == batchListingGeneration && token.equals(batchRenameToken)) {
                    batchSubvolumes.put(pool, parsed);
                }
            }
        }
        return parsed;
    }

    private Set<InstanceSubvolumes.Ref> freshSubvolumes(String pool) {
        var listing = subvolumeLister.apply(pool);
        return listing == null ? Set.of() : InstanceSubvolumes.parse(listing, pool);
    }

    /**
     * Drops the btrfs listings of every open {@link DeleteBatch} on this host: a rename or move
     * moves a subvolume, and a listing from before it could confirm a record whose storage left.
     * This client's batches drop theirs at once; another process's see {@link #renames} change
     * at their next delete.
     */
    private void forgetBatchListings() {
        synchronized (deleteBatchLock) {
            batchSubvolumes.clear();
            batchListingGeneration++;
        }
        renames.bump();
    }

    public DeleteBatch deleteBatch() {
        synchronized (deleteBatchLock) {
            deleteBatchDepth++;
            batchOpeners.merge(Thread.currentThread(), 1, Integer::sum);
        }
        return new DeleteBatch();
    }

    /**
     * Every caller that deletes a subvolume (branch/template removal, `isx clean`, a rebuild's
     * {@code deleteIfExists}, ...) funnels through {@link #delete}, so the accounting is handled
     * here, on the btrfs pool holding the instance's root disk ({@code pool}, null when it is on
     * no btrfs pool). Before the delete, a pool under full qgroups gets the threshold that has
     * btrfs skip tracing what the instance shared, which made later branches wait for minutes
     * ({@link BtrfsUsage#skipDropAccounting}). That costs no Incus request: a sysfs read, or a
     * round trip to the in-VM agent on macOS, and in a batch only the first delete on each pool makes it.
     * Best-effort: a failure here never stops the delete.
     */
    private DeleteAccounting accountingBeforeDelete(String pool) {
        if (pool == null) return DeleteAccounting.NONE;
        synchronized (deleteBatchLock) {
            var held = deleteBatchDepth > 0 ? batchAccounting.get(pool) : null;
            if (held != null) return held;
        }
        DeleteAccounting accounting;
        try {
            accounting = !EXITING.get() && restoreHookRegistered()
                    ? new DeleteAccounting(pool, poolAccounting.beforeDeletes(pool))
                    : new DeleteAccounting(pool, BtrfsUsage.DropAccounting.UNAVAILABLE);
        } catch (Exception e) {
            // Still settled after the delete, as a pool that traces drops is
            accounting = new DeleteAccounting(pool, BtrfsUsage.DropAccounting.UNAVAILABLE);
        }
        holdReplacedThreshold(accounting);
        // The hook ran while the write was in flight and read the map before this hold: put it back
        // now, rather than leave 0 with nothing to restore it
        if (EXITING.get()) restoreHeld(accounting);
        PoolQgroupLock discardedLock = null;
        synchronized (deleteBatchLock) {
            if (deleteBatchDepth > 0) discardedLock = keepInBatch(accounting);
        }
        if (discardedLock != null) discardedLock.release();
        return accounting;
    }

    /**
     * Hold {@code accounting} for the open batch's settle, returning any discarded
     * {@link PoolQgroupLock} that must be released outside {@link #deleteBatchLock}. When two
     * deletes on one pool prepared it at once, the one that replaced a threshold wins; otherwise
     * the one holding a pool lock or needing a settle wins over an unavailable placeholder so the
     * lock is never dropped without release. Called under {@link #deleteBatchLock}.
     */
    private PoolQgroupLock keepInBatch(DeleteAccounting accounting) {
        if (accounting.pool() == null) return null;
        PoolQgroupLock[] discardedLock = {null};
        batchAccounting.merge(accounting.pool(), accounting, (held, added) -> {
            var chosen = accountingPriority(added) > accountingPriority(held) ? added : held;
            var dropped = chosen == held ? added : held;
            var lock = dropped.status().lock();
            if (lock != null && lock != chosen.status().lock()) {
                discardedLock[0] = lock;
            }
            return chosen;
        });
        return discardedLock[0];
    }

    private static int accountingPriority(DeleteAccounting accounting) {
        var status = accounting.status();
        if (status.restoreTo() >= 0) return 3;
        if (status.lock() != null) return 2;
        if (status.status().skipsDropAccounting()) return 1;
        return 0;
    }

    /**
     * After a delete outside a batch, settle at once; in a batch, when it closes. A subvolume delete
     * can flip the pool's accounting to {@code inconsistent}, and while it is, btrfs enforces no
     * instance's root {@code size}: settling has btrfs free the delete now and starts the rescan
     * ({@link BtrfsUsage#settleDeletes}).
     */
    private void accountingAfterDelete(DeleteAccounting accounting) {
        PoolQgroupLock discardedLock = null;
        boolean keptInBatch = false;
        synchronized (deleteBatchLock) {
            // A batch opened during this delete settles it too, and must know what to put back
            if (deleteBatchDepth > 0) {
                discardedLock = keepInBatch(accounting);
                keptInBatch = true;
            }
        }
        if (discardedLock != null) discardedLock.release();
        if (keptInBatch) return;
        settleDeletes(accounting);
    }

    private void settleDeletes(DeleteAccounting accounting) {
        if (accounting.pool() == null) return;
        try {
            poolAccounting.afterDeletes(accounting.pool(), accounting.status());
        } catch (Exception ignored) {
            // Best-effort; the delete itself already succeeded.
        } finally {
            // The settle put it back, or tried to; a second write at exit would race a later delete
            if (accounting.status().restoreTo() >= 0) REPLACED_THRESHOLDS.remove(accounting);
        }
    }

    private void cleanupStaleVolumes(String instanceName, String volumeType, Collection<String> pools) {
        try {
            for (var poolName : pools) {
                var volPath = "/1.0/storage-pools/" + poolName
                        + "/volumes/" + volumeType + "/" + instanceName;
                var volResp = http().get(volPath);
                if (volResp.isSuccess()) {
                    var delResp = http().requestAndWait("DELETE", volPath, null);
                    if (!delResp.isSuccess()) {
                        ClientLog.warn("Failed to remove stale volume "
                                + instanceName + " from pool " + poolName);
                    }
                }
            }
        } catch (Exception ignored) {
        }
    }

    public void deleteIfExists(String name) {
        var meta = instanceMetadata(name);
        if (!dev.incusspawn.config.Jjq.isMissing(meta)) {
            delete(name, true, meta);
        }
    }

    /**
     * Rename an instance, then confirm the record and its storage both moved. A rename Incus
     * reports as successful can still leave them under different names, the first step towards an
     * orphaned subvolume (#717); catching it here turns it into an error at the rename, not a
     * mystery at some later create or delete.
     *
     * @return the renamed instance's {@link #instanceMetadata}, as the check read it
     */
    public JqValue rename(String oldName, String newName) {
        forgetBatchListings();
        try {
            return renameChecked(oldName, newName);
        } finally {
            // A delete that listed while the rename ran may have kept a listing from its middle
            forgetBatchListings();
        }
    }

    private JqValue renameChecked(String oldName, String newName) {
        var resp = http().requestAndWait("POST", "/1.0/instances/" + oldName,
                Map.of("name", newName, "migration", false));
        if (!resp.isSuccess()) throw new IncusException("Failed to rename " + oldName + " to " + newName);
        var meta = instanceMetadata(newName);
        if (dev.incusspawn.config.Jjq.isMissing(meta) || exists(oldName)) {
            throw new IncusException("Incus reported renaming " + oldName + " to " + newName
                    + ", but it does not list the instance under the new name");
        }
        requireStorageArrived("Renaming " + oldName + " to " + newName, newName, meta);
        return meta;
    }

    /** After a rename or move Incus reported done: the record moved, so its subvolume must have too (#717). */
    private void requireStorageArrived(String what, String name, JqValue meta) {
        var where = storageLocation(name, meta);
        if (where != null && !where.onDisk()) {
            throw new IncusException(what + " left its storage behind:"
                    + " the record moved, but pool '" + where.pool() + "' has no subvolume at "
                    + where.ref().path() + ". Do not delete " + name + "; run 'isx doctor' to inspect the pool");
        }
    }

    /**
     * Move a stopped instance's root disk to {@code pool} ({@code instance_pool_move}), then
     * confirm the record and its storage both arrived. Incus copies the instance to a temporary
     * name on the new pool, deletes the original and renames the copy back, and that rename is
     * where a subvolume can be left behind (#717), so this checks what {@link #rename} checks.
     */
    public void moveToPool(String name, String pool) {
        forgetBatchListings();
        try {
            moveToPoolChecked(name, pool);
        } finally {
            forgetBatchListings();
        }
    }

    private void moveToPoolChecked(String name, String pool) {
        var resp = http().requestAndWait("POST", "/1.0/instances/" + name,
                Map.of("pool", pool, "migration", true));
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to move " + name + " to pool '" + pool + "': "
                    + resp.body().path("error").asText(""));
        }
        var meta = instanceMetadata(name);
        var now = rootDiskPoolFromDevices(meta.path("expanded_devices"));
        if (!pool.equals(now)) {
            throw new IncusException("Incus reported moving " + name + " to pool '" + pool
                    + "', but its root disk is on '" + now + "'");
        }
        requireStorageArrived("Moving " + name + " to pool '" + pool + "'", name, meta);
    }

    /** Where the btrfs subvolume listing comes from; tests substitute canned output. */
    Function<String, String> subvolumeLister = BtrfsUsage::subvolumeList;

    /**
     * An instance record whose subvolume is not at its path: deleting it would leave its data
     * wherever it actually is, with nothing pointing at it (#717).
     */
    public static final class DanglingRecordException extends IncusException {
        public DanglingRecordException(String name, String pool, String path) {
            super("Refusing to delete " + name + ": Incus has a record of it, but pool '" + pool
                    + "' has no subvolume at " + path + ". Deleting the record could strand its data"
                    + " under another name. Run 'isx doctor' to inspect the pool.");
        }
    }

    /**
     * Throw {@link DanglingRecordException} when {@code name} is on a btrfs pool whose listing lacks
     * its subvolume. Fails open: anything that stops the check from being conclusive (another
     * driver, no listing, a listing that came back empty) lets the delete proceed, since refusing
     * every delete on a host without the sudoers rule would be worse than the rare orphan.
     */
    private void requireStorageOnDisk(String name, JqValue meta, Map<String, String> pools) {
        var where = storageLocation(name, meta, pools, true);
        if (where != null && !where.onDisk()) {
            throw new DanglingRecordException(name, where.pool(), where.ref().path());
        }
    }

    /**
     * Whether {@code name}'s subvolume is on disk under that name; empty when the btrfs listing
     * cannot say (not btrfs, no listing, no such instance).
     */
    public Optional<Boolean> storageOnDisk(String name) {
        return Optional.ofNullable(storageLocation(name)).map(StorageLocation::onDisk);
    }

    private record StorageLocation(String pool, InstanceSubvolumes.Ref ref, boolean onDisk) {}

    /** Null unless {@code name} is on a btrfs pool whose listing can conclusively place it. */
    private StorageLocation storageLocation(String name) {
        return storageLocation(name, instanceMetadata(name));
    }

    private StorageLocation storageLocation(String name, JqValue meta) {
        return storageLocation(name, meta, listPools(), false);
    }

    /**
     * {@link #storageLocation(String, JqValue)} with the pools' drivers already read; only a
     * delete ({@code forDelete}) may confirm against an open {@link DeleteBatch}'s listing.
     */
    private StorageLocation storageLocation(String name, JqValue meta, Map<String, String> pools, boolean forDelete) {
        var kind = InstanceSubvolumes.Kind.fromApiType(meta.path("type").asText(""));
        var pool = rootDiskPoolFromDevices(meta.path("expanded_devices"));
        if (kind == null || pool == null || !"btrfs".equals(pools.get(pool))) return null;
        var ref = new InstanceSubvolumes.Ref(kind, name);
        var onDisk = forDelete ? subvolumesForDelete(pool, ref) : freshSubvolumes(pool);
        if (onDisk.isEmpty()) return null;              // a listing that failed quietly
        return new StorageLocation(pool, ref, onDisk.contains(ref));
    }

    /**
     * Compare the CoW pool's instance subvolumes with Incus's records (see {@link InstanceSubvolumes}).
     * Empty when the pool is not btrfs or the comparison cannot be trusted.
     */
    public Optional<InstanceSubvolumes.Scan> scanSubvolumes() {
        var probe = probeCowPool();
        return probe.isBtrfs() ? scanSubvolumes(probe.poolName()) : Optional.empty();
    }

    /** {@link #scanSubvolumes()} for a pool the caller already knows is btrfs. */
    public Optional<InstanceSubvolumes.Scan> scanSubvolumes(String pool) {
        var listing = subvolumeLister.apply(pool);
        if (listing == null) return Optional.empty();
        return scanSubvolumes(pool, InstanceSubvolumes.parse(listing, pool));
    }

    /** {@link #scanSubvolumes(String)} when the caller already parsed the pool's on-disk subvolumes. */
    public Optional<InstanceSubvolumes.Scan> scanSubvolumes(String pool, Set<InstanceSubvolumes.Ref> onDisk) {
        if (onDisk == null) return Optional.empty();
        var volumes = instanceVolumes(pool);
        var roots = instanceRoots();
        if (volumes == null || roots == null) return Optional.empty();
        var instances = new HashSet<InstanceSubvolumes.Ref>();
        for (var r : roots) {
            var kind = InstanceSubvolumes.Kind.fromApiType(r.type());
            if (kind != null && pool.equals(r.pool())) instances.add(new InstanceSubvolumes.Ref(kind, r.name()));
        }
        return Optional.ofNullable(InstanceSubvolumes.compare(pool, onDisk, volumes, instances));
    }

    /**
     * The pool's container and VM volumes in every project, by on-disk name; null if they cannot be
     * listed. A volume in a project other than {@code default} lives at {@code <project>_<name>}, so
     * a user's own Incus projects on a Linux host are not mistaken for orphans.
     */
    private Set<InstanceSubvolumes.Ref> instanceVolumes(String pool) {
        var base = "/1.0/storage-pools/" + pool + "/volumes?recursion=1";
        var resp = http().get(base + "&all-projects=true");
        if (!resp.isSuccess()) resp = http().get(base);
        if (!resp.isSuccess()) return null;
        var refs = new HashSet<InstanceSubvolumes.Ref>();
        for (var vol : resp.body().getField("metadata").asList()) {
            var kind = InstanceSubvolumes.Kind.fromApiType(vol.path("type").asText(""));
            var name = vol.path("name").asText("");
            if (kind == null || name.isEmpty() || name.contains("/")) continue;   // snapshots are "inst/snap"
            var project = vol.path("project").asText("default");
            refs.add(new InstanceSubvolumes.Ref(kind,
                    project.isEmpty() || project.equals("default") ? name : project + "_" + name));
        }
        return refs;
    }

    /**
     * Set a config key on a container/VM.
     */
    public void configSet(String name, String key, String value) {
        var resp = http().requestAndWait("PATCH", "/1.0/instances/" + name,
                Map.of("config", Map.of(key, value)));
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to set config " + key + " on " + name);
        }
    }

    public void configSetAll(String name, Map<String, String> config) {
        if (config.isEmpty()) return;
        var resp = http().requestAndWait("PATCH", "/1.0/instances/" + name,
                Map.of("config", config));
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to set config on " + name);
        }
    }

    public void configUpdate(String name, Map<String, Object> config) {
        if (config.isEmpty()) return;
        var resp = http().requestAndWait("PATCH", "/1.0/instances/" + name,
                Map.of("config", config));
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to update config on " + name);
        }
    }

    /**
     * Add a device to a container/VM. {@code share} says who may have what it gives of the host.
     */
    public void deviceAdd(String container, String deviceName, String type, HostShare share, String... props) {
        share.requireFits(deviceName, type);
        var device = new LinkedHashMap<String, String>();
        device.put("type", type);
        for (var prop : props) {
            int eq = prop.indexOf('=');
            if (eq > 0) device.put(prop.substring(0, eq), prop.substring(eq + 1));
        }
        var resp = http().requestAndWait("PATCH", "/1.0/instances/" + container,
                Map.of("devices", Map.of(deviceName, device)));
        if (!resp.isSuccess()) {
            var failure = failedOp(resp, "Failed to add device " + deviceName + " to " + container);
            // Matched loosely: if Incus rewords it, the caller just sees a plain failure
            if (failure.getMessage().contains("hotplug slot")) throw new NoHotplugSlotException(failure.getMessage());
            throw failure;
        }
    }

    /** A running VM had no PCI hotplug slot left for a device; Incus gives each VM 8 (#826). */
    public static final class NoHotplugSlotException extends IncusException {
        public NoHotplugSlotException(String message) {
            super(message);
        }
    }

    static IncusException failedOp(IncusApi.ApiResponse resp, String context) {
        var detail = resp.body().path("error").asText("");
        return new IncusException(context + (detail.isEmpty() ? "" : ": " + detail));
    }

    /**
     * The instance's own representation — {@code config} and {@code devices}
     * as stored, without profile expansion.  Callers that need several fields
     * read them from this one response instead of paying a round-trip per
     * field (see {@link #deviceSource}).
     * A rejected request (any non-2xx response) yields a missing node, so
     * every field reads as absent; a transport failure still throws
     * {@link IncusException}.
     */
    public JqValue instanceMetadata(String name) {
        return readInstance(name).metadata();
    }

    /**
     * An instance as one read returned it: its {@link #instanceMetadata}, and the ETag that makes
     * a write built from it conditional on it ({@link #update}).
     */
    public record InstanceRead(JqValue metadata, String etag) {}

    /**
     * {@link #instanceMetadata} with its ETag, from the same request. A rejected request yields a
     * missing node: Incus sends {@code "metadata": null} with an error, which would otherwise read
     * as a present (null) instance.
     */
    public InstanceRead readInstance(String name) {
        var resp = http().get("/1.0/instances/" + name);
        if (!resp.isSuccess()) return new InstanceRead(io.hyperfoil.tools.jjq.value.JqNull.NULL, null);
        return new InstanceRead(resp.body().path("metadata"), resp.etag());
    }

    /**
     * Like {@link #instanceMetadata}, but only Incus answering that the instance does not exist
     * yields null; any other failure (403, 500, a daemon that cannot answer) throws. For
     * decisions that must not mistake "cannot ask" for "gone".
     */
    public JqValue instanceMetadataOrThrow(String name) {
        var resp = http().get("/1.0/instances/" + name);
        if (resp.statusCode() == 404) return null;
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to read instance '" + name + "' (HTTP " + resp.statusCode() + ")");
        }
        return resp.body().path("metadata");
    }

    /**
     * Host source of a device as {@link #instanceMetadata} reports it, or ""
     * when the instance declares no such device (profile-inherited devices
     * are not part of that representation).
     */
    public static String deviceSource(JqValue instanceMetadata, String deviceName) {
        return instanceMetadata.path("devices").path(deviceName).path("source").asText("");
    }

    /**
     * Remove a device from a container/VM.
     * Uses a read-modify-write via GET + PUT because Incus PATCH cannot remove devices
     * (null values are rejected with 400, empty objects with 500).
     */
    public void deviceRemove(String container, String deviceName) {
        devicesRemoveAll(container, List.of(deviceName));
    }

    /**
     * Ensure a custom storage volume exists in the given pool with {@code config}: created with it,
     * or given whichever of its values an existing volume lacks, in one PATCH, which merges (#2817).
     * Incus's refusal to change it, such as a setting a running instance holds the volume against,
     * is thrown with its reason.
     */
    public void ensureStorageVolume(String pool, String volumeName, Map<String, String> config) {
        var path = "/1.0/storage-pools/" + pool + "/volumes/custom/" + volumeName;
        IncusApi.ApiResponse existing = null;
        try {
            existing = http().get(path);
        } catch (IncusException e) {
            // Could not tell: try to create it, which fails on its own if it does exist
        }
        if (existing != null && existing.isSuccess()) {
            var current = existing.body().path("metadata").path("config");
            var missing = new LinkedHashMap<String, String>();
            config.forEach((key, value) -> {
                if (!value.equals(current.path(key).asText(""))) missing.put(key, value);
            });
            if (missing.isEmpty()) return;
            var patchResp = http().requestAndWait("PATCH", path, Map.of("config", missing));
            if (!patchResp.isSuccess()) {
                throw new IncusException("Failed to configure storage volume " + volumeName + " in pool " + pool
                        + ": " + patchResp.body().pathText("error", "unknown error"));
            }
            return;
        }
        var createResp = http().requestAndWait("POST",
                "/1.0/storage-pools/" + pool + "/volumes",
                Map.of("name", volumeName, "type", "custom", "config", config));
        if (!createResp.isSuccess()) {
            var detail = createResp.body().path("error").asText("");
            throw new IncusException("Failed to create storage volume " + volumeName + " in pool " + pool
                    + (detail.isEmpty() ? "" : ": " + detail));
        }
    }

    /**
     * The instances that hold the custom volume, from its {@code used_by}, in Incus's order; empty
     * when the volume does not exist. A snapshot's hold is not listed. As
     * {@link #storageVolumeExists}, any error but a 404 throws.
     */
    public List<String> storageVolumeHolders(String pool, String volumeName) {
        var resp = http().get("/1.0/storage-pools/" + pool + "/volumes/custom/" + volumeName);
        if (resp.statusCode() == 404) return List.of();
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to look up storage volume " + volumeName + " in pool " + pool
                    + ": " + resp.body().pathText("error", "unknown error"));
        }
        var holders = new ArrayList<String>();
        for (var entry : resp.body().path("metadata").path("used_by").asList()) {
            var name = instanceOfUrl(entry.asText(""));
            if (name != null && !holders.contains(name)) holders.add(name);
        }
        return holders;
    }

    /** The instance a {@code used_by} URL names, or null for anything else, such as a snapshot or a profile. */
    static String instanceOfUrl(String url) {
        var prefix = "/1.0/instances/";
        if (!url.startsWith(prefix)) return null;
        var rest = url.substring(prefix.length());
        int query = rest.indexOf('?');
        if (query >= 0) rest = rest.substring(0, query);
        return rest.isEmpty() || rest.contains("/") ? null : rest;
    }

    /**
     * Whether the custom volume exists. Only a 404 means it does not: any other error throws, so a
     * caller never reports a volume it could not ask about as absent.
     */
    public boolean storageVolumeExists(String pool, String volumeName) {
        var resp = http().get("/1.0/storage-pools/" + pool + "/volumes/custom/" + volumeName);
        if (resp.isSuccess()) return true;
        if (resp.statusCode() == 404) return false;
        throw new IncusException("Failed to look up storage volume " + volumeName + " in pool " + pool
                + ": " + resp.body().pathText("error", "unknown error"));
    }

    public boolean deleteStorageVolume(String pool, String volumeName) {
        var resp = http().delete("/1.0/storage-pools/" + pool + "/volumes/custom/" + volumeName);
        if (resp.isSuccess()) return true;
        if (resp.statusCode() == 404) return false;
        throw new IncusException("Failed to delete storage volume " + volumeName + " from pool " + pool
                + ": " + resp.body().pathText("error", "unknown error"));
    }

    /**
     * Remove devices in one read-modify-write, conditional on its read (see {@link #update}): a
     * device another process added between the two is never dropped (#1234). Uncontended, it is
     * one GET and one PUT.
     */
    public void devicesRemoveAll(String container, Collection<String> deviceNames) {
        if (deviceNames.isEmpty()) return;
        var update = new InstanceUpdate();
        deviceNames.forEach(update::removeDevice);
        updateFresh(container, update);
    }

    /** {@link #update} against a fresh read of the instance, read again while another writer changed it. */
    public void updateFresh(String name, InstanceUpdate update) {
        retryWhileChanged(() -> {
            var read = readInstance(name);
            if (read.metadata().isMissingNode()) throw new IncusException("Failed to get instance " + name);
            update(name, read, update);
        });
    }

    /**
     * Set a single property on an existing device, merging with its current expanded config.
     * Incus requires a complete device config in PATCH; a partial device (missing type) is rejected.
     * Uses a read-modify-write: GET expanded_devices, merge the key, PATCH back.
     */
    /** Set several device properties in one PATCH. */
    public void deviceConfigSetAll(String container, String deviceName, Map<String, String> entries) {
        var resp = http().deviceConfigSetAll(container, deviceName, entries);
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to set device config on " + container);
        }
    }

    /**
     * Apply collected config and device changes as one write, against the instance state the
     * caller already read with {@link #readInstance} -- see {@link InstanceUpdate}.
     *
     * <p>A write that removes a device puts back the whole device map, so it is conditional on
     * that read: if the instance changed since, a device another process added would be lost, and
     * Incus refuses it instead ({@link InstanceChangedException}, #1276). The caller then reads
     * again and builds its update from what it finds, through {@link #retryWhileChanged}.
     */
    public void update(String name, InstanceRead read, InstanceUpdate update) {
        if (update.isEmpty()) return;
        var resp = http().update(name, read.metadata(), update, read.etag());
        if (resp.statusCode() == 412) throw new InstanceChangedException(name);
        if (!resp.isSuccess()) throw failedOp(resp, "Failed to update " + name);
    }

    /** {@link #update} refused: the instance changed since the read the update was built from. */
    public static final class InstanceChangedException extends IncusException {
        InstanceChangedException(String name) {
            super("Failed to update " + name + ": another process changed it since it was read");
        }
    }

    /**
     * How many times {@link #retryWhileChanged} reads and writes while another writer keeps
     * changing the instance, and the pause before the n-th retry, n times this.
     */
    static final int CONFLICT_ATTEMPTS = 5;
    private static final long CONFLICT_BACKOFF_MS = 20;

    /**
     * Run {@code readAndWrite} -- a read and an {@link #update} built from it -- again while the
     * write finds the instance changed since the read, up to {@link #CONFLICT_ATTEMPTS} times.
     * One that keeps losing the race throws its {@link InstanceChangedException}.
     */
    public static void retryWhileChanged(Runnable readAndWrite) {
        for (int attempt = 1; ; attempt++) {
            try {
                readAndWrite.run();
                return;
            } catch (InstanceChangedException e) {
                if (attempt == CONFLICT_ATTEMPTS) throw e;
                // A start writes several volatile keys in a burst, each a new ETag: let it pass.
                try {
                    Thread.sleep(CONFLICT_BACKOFF_MS * attempt);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw e;
                }
            }
        }
    }

    /** The NIC device attached to a network, with its expanded config. */
    public record NicDevice(String name, Map<String, String> config) {}

    /**
     * Find the NIC on a network and return its config from the same request, so a caller that
     * needs to check a property before writing it does not pay a second instance GET.
     */
    public NicDevice findNic(String instance, String networkName) {
        var resp = http().get("/1.0/instances/" + instance);
        if (!resp.isSuccess()) return null;
        return nic(resp.body().path("metadata"), networkName);
    }

    /** As {@link #findNic}, from an instance representation already read. */
    public static NicDevice nic(JqValue instanceMetadata, String networkName) {
        var name = nicDeviceName(instanceMetadata, networkName);
        return name == null ? null
                : new NicDevice(name, deviceConfig(instanceMetadata.path("expanded_devices").path(name)));
    }

    public void deviceConfigSet(String container, String deviceName, String key, String value) {
        var resp = http().deviceConfigSet(container, deviceName, key, value);
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to set device " + deviceName + "." + key + " on " + container);
        }
    }

    /**
     * Remove (unset) a config key from a container/VM.
     * Uses null in the REST API PATCH body, which fully removes the key.
     */
    public void configUnset(String name, String key) {
        var configMap = new HashMap<String, Object>();
        configMap.put(key, null);
        var resp = http().requestAndWait("PATCH", "/1.0/instances/" + name,
                Map.of("config", configMap));
        if (!resp.isSuccess()) throw new IncusException("Failed to unset config " + key + " on " + name);
    }

    /**
     * Get the current status of an instance (e.g. "Running", "Stopped").
     * Returns empty string if the instance does not exist.
     */
    public String getInstanceStatus(String name) {
        var resp = http().get("/1.0/instances/" + name);
        if (!resp.isSuccess()) return "";
        return resp.body().path("metadata").path("status").asText("");
    }

    public MachineType machineType(String name) {
        var resp = http().get("/1.0/instances/" + name);
        if (!resp.isSuccess()) return MachineType.CONTAINER;
        return MachineType.fromIncus(resp.body().path("metadata"));
    }

    public static MachineType machineType(JqValue instanceMetadata) {
        return MachineType.fromIncus(instanceMetadata);
    }

    /**
     * Config entries whose key starts with {@code prefix}, keyed by the remainder.
     *
     * <p>One request for the whole group. {@link #configGet} does a full instance GET per key,
     * so reading a family of related keys that way costs a round trip each.
     */
    public Map<String, String> configByPrefix(String name, String prefix) {
        var resp = http().get("/1.0/instances/" + name);
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to read config from " + name);
        }
        return configByPrefix(resp.body().path("metadata"), prefix);
    }

    /** {@link #configByPrefix(String, String)} from an instance already read with {@link #instanceMetadata}. */
    public static Map<String, String> configByPrefix(JqValue instanceMetadata, String prefix) {
        var result = new java.util.LinkedHashMap<String, String>();
        var instanceConfig = instanceMetadata.getField("config");
        if (!(instanceConfig instanceof JqObject configObj)) return result;
        configObj.forEach((key, value) -> {
            if (!key.startsWith(prefix)) return;
            if (value.isNull()) return;
            result.put(key.substring(prefix.length()), value.asDisplayText(""));
        });
        return result;
    }

    /**
     * Get a specific config value. Returns empty string if the key is not set.
     */
    public String configGet(String name, String key) {
        var resp = http().get("/1.0/instances/" + name);
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to get config " + key + " from " + name);
        }
        var value = resp.body().path("metadata").path("config").path(key);
        return value.isMissingNode() || value.isNull() ? "" : value.asText();
    }

    /**
     * Get the container's architecture (e.g. "x86_64", "aarch64").
     * Throws IncusException if the instance does not exist or has no architecture metadata.
     */
    public String getInstanceArchitecture(String name) {
        var resp = http().get("/1.0/instances/" + name);
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to get architecture for instance " + name);
        }
        var arch = resp.body().path("metadata").path("architecture").asText("");
        if (arch.isEmpty()) {
            throw new IncusException("Instance " + name + " has no architecture metadata");
        }
        return arch;
    }

    /**
     * Mark an instance as having a pending operation.
     * This metadata is visible to all processes.
     */
    public void setPendingOperation(String name, String operation) {
        try {
            configSet(name, Metadata.PENDING_OP, operation);
        } catch (Exception e) {
            // If setting metadata fails (e.g., instance already deleted), ignore
        }
    }

    /**
     * Clear the pending operation marker from an instance.
     */
    public void clearPendingOperation(String name) {
        try {
            configUnset(name, Metadata.PENDING_OP);
        } catch (Exception e) {
            // Instance may have been deleted between setting and clearing
        }
    }

    /**
     * Get the pending operation for an instance, or empty string if none.
     */
    public String getPendingOperation(String name) {
        try {
            return configGet(name, Metadata.PENDING_OP);
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * List containers/VMs with their status and type.
     * Returns a list of maps with keys: name, status, type (Incus's: container or virtual-machine),
     * and isx-type (isx's {@link Metadata#TYPE} stamp, such as {@code base} for a template; empty when unstamped).
     */
    public List<Map<String, String>> list() {
        var resp = http().get("/1.0/instances?recursion=1");
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to list instances: " + resp.body().path("error").asText());
        }
        var result = new ArrayList<Map<String, String>>();
        for (var instance : resp.body().getField("metadata").asList()) {
            var config = instance.path("config");
            result.add(Map.of(
                    "name", instance.path("name").asText(""),
                    "status", instance.path("status").asText(""),
                    "type", instance.path("type").asText(""),
                    "isx-type", config.path(Metadata.TYPE).asText(""),
                    "isx-profile", config.path(Metadata.PROFILE).asText(""),
                    "isx-parent", config.path(Metadata.PARENT).asText("")
            ));
        }
        return result;
    }

    /**
     * List all instances with config and devices (no runtime state).
     * Uses recursion=1 which is significantly faster than recursion=2
     * since it skips network state, memory usage, and disk usage.
     */
    public JqValue listJsonConfig() {
        return instanceListing("/1.0/instances?recursion=1");
    }

    /**
     * List all instances with full details as a JSON array.
     * Uses recursion=2 to include network state for running instances,
     * matching the output format of 'incus list --format=json'.
     */
    public JqValue listJson() {
        return instanceListing("/1.0/instances?recursion=2");
    }

    /**
     * The instance array of a listing. An answer without one is an error, never an empty
     * listing: a caller (a script reading {@code isx list}) would take that for "no instances".
     *
     * <p>Returns the parsed metadata array directly: the transport already produced bytes
     * and every caller parses, so no text round trip.
     */
    private JqValue instanceListing(String path) {
        var resp = http().get(path);
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to list instances: " + resp.body().pathText("error", ""));
        }
        var metadata = resp.body().getField("metadata");
        if (!metadata.isArray()) {
            throw new IncusException("Cannot read the instance listing from Incus: expected a JSON array");
        }
        return metadata;
    }

    /**
     * Subscribe to instance lifecycle events (created, started, deleted, ...), so a long-lived
     * view can follow changes made by other processes instead of polling.
     */
    public IncusEventStream openLifecycleEvents() {
        try {
            return http().openEvents("lifecycle");
        } catch (java.io.IOException e) {
            throw new IncusException("Failed to subscribe to Incus events: " + e.getMessage());
        }
    }

    /**
     * Check if an instance exists.
     */
    public boolean exists(String name) {
        return http().get("/1.0/instances/" + name).isSuccess();
    }

    /**
     * The names of the default project's instances, from one listing without recursion: each is
     * a URL, so the answer stays small however much the instances hold.
     */
    public java.util.Set<String> instanceNames() {
        var resp = http().get("/1.0/instances");
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to list instances: " + resp.body().path("error").asText());
        }
        var names = new java.util.HashSet<String>();
        for (var url : resp.body().getField("metadata").asList()) {
            var path = url.asText("");
            var name = path.substring(path.lastIndexOf('/') + 1);
            if (!name.isEmpty()) names.add(name);
        }
        return names;
    }

    /**
     * Push a file into a container.
     */
    public void filePush(String source, String container, String destPath) {
        var resp = http().filePush(container, destPath, Path.of(source));
        if (!resp.isSuccess()) throw new IncusException("Failed to push file to " + container + destPath);
    }

    /**
     * Push a file with explicit ownership and mode, avoiding a chown/chmod exec.
     */
    public void filePush(String source, String container, String destPath,
                         String uid, String gid, String mode) {
        var resp = http().filePush(container, destPath, Path.of(source), uid, gid, mode);
        if (!resp.isSuccess()) throw new IncusException("Failed to push file to " + container + destPath);
    }

    /** Push {@code content} as a file with explicit ownership and mode over a pooled connection. */
    public void filePushContent(String content, String container, String destPath,
                                String uid, String gid, String mode) throws IOException {
        var resp = http().filePushBytes(container, destPath,
                content.getBytes(java.nio.charset.StandardCharsets.UTF_8), uid, gid, mode);
        if (!resp.isSuccess()) throw new IncusException("Failed to push file to " + container + destPath);
    }

    /**
     * Push a directory recursively into a container.
     */
    public void filePushRecursive(String sourceDir, String container, String destPath) {
        http().filePushRecursive(container, destPath, Path.of(sourceDir));
    }

    /** Push a host directory into the container as {@code destPath} itself, whatever its own name. */
    public void filePushDirectory(String sourceDir, String container, String destPath) {
        http().filePushDirectory(container, destPath, Path.of(sourceDir));
    }

    public boolean imageAliasExists(String alias) {
        return http().get("/1.0/images/aliases/" + alias).isSuccess();
    }

    public String imageAliasTarget(String alias) {
        var resp = http().get("/1.0/images/aliases/" + alias);
        if (!resp.isSuccess()) return null;
        return resp.body().path("metadata").path("target").asText(null);
    }

    /**
     * Like {@link #imageAliasTarget}, but only Incus answering that the alias does not exist
     * yields null; any other failure throws. For decisions that must fail closed.
     */
    public String imageAliasTargetOrThrow(String alias) {
        var resp = http().get("/1.0/images/aliases/" + alias);
        if (resp.statusCode() == 404) return null;
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to look up image alias '" + alias + "' (HTTP " + resp.statusCode() + ")");
        }
        return resp.body().path("metadata").path("target").asText(null);
    }

    public void deleteImageAlias(String alias) {
        http().delete("/1.0/images/aliases/" + alias);
    }

    public void deleteImage(String fingerprint) {
        http().delete("/1.0/images/" + fingerprint);
    }

    /** {@link #deleteImage}, for a caller that goes on to rely on it: waits, and throws if it failed. */
    public void deleteImageOrThrow(String fingerprint) {
        var resp = http().requestAndWait("DELETE", "/1.0/images/" + fingerprint, null);
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to delete image " + fingerprint + ": " + resp.body().path("error").asText(""));
        }
    }

    public String importImage(Path tarball) {
        var pool = findCowPool();
        var headers = pool != null ? Map.of("X-Incus-Pool", pool) : Map.<String, String>of();
        var resp = http().requestFromFileAndWait("POST", "/1.0/images",
                "application/octet-stream", headers, tarball);
        var fingerprint = resp.body().path("metadata").path("metadata")
                .path("fingerprint").asText("");
        if (fingerprint.isEmpty()) {
            fingerprint = resp.body().path("metadata").path("fingerprint").asText("");
        }
        if (fingerprint.isEmpty()) {
            throw new IncusException("Image import succeeded but no fingerprint returned");
        }
        return fingerprint;
    }

    public void createImageAlias(String alias, String fingerprint) {
        var body = Map.of(
                "name", alias,
                "target", fingerprint
        );
        var resp = http().post("/1.0/images/aliases", body);
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to create image alias '" + alias + "'");
        }
    }

    public void setImageProperty(String fingerprint, String key, String value) {
        setImageProperties(fingerprint, Map.of(key, value));
    }

    /** Sets several image properties in one write, keeping the others. Fails silently, like {@link #setImageProperty}. */
    public void setImageProperties(String fingerprint, Map<String, String> values) {
        var resp = http().get("/1.0/images/" + fingerprint);
        if (!resp.isSuccess()) return;
        var props = resp.body().getField("metadata").getField("properties");
        var updated = new java.util.HashMap<String, String>();
        if (props instanceof JqObject propsObj) {
            propsObj.forEach((name, prop) -> updated.put(name, prop.asDisplayText("")));
        }
        updated.putAll(values);
        http().patch("/1.0/images/" + fingerprint, Map.of("properties", updated));
    }

    public String getImageProperty(String fingerprint, String key) {
        var resp = http().get("/1.0/images/" + fingerprint);
        if (!resp.isSuccess()) return null;
        var val = resp.body().path("metadata").path("properties").path(key);
        return val.isMissingNode() ? null : val.asText(null);
    }

    /**
     * Like {@link #getImageProperty}, but null means only that the image has no such property;
     * failing to read the image throws. For decisions that must fail closed.
     */
    public String imagePropertyOrThrow(String fingerprint, String key) {
        var resp = http().get("/1.0/images/" + fingerprint);
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to read image " + fingerprint + " (HTTP " + resp.statusCode() + ")");
        }
        var val = resp.body().path("metadata").path("properties").path(key);
        return val.isMissingNode() ? null : val.asText(null);
    }

    /** Whether Incus has an image with this full fingerprint; failing to ask throws. */
    public boolean imageExistsOrThrow(String fingerprint) {
        var resp = http().get("/1.0/images/" + fingerprint);
        if (resp.isSuccess()) return true;
        if (resp.statusCode() == 404) return false;
        throw new IncusException("Failed to read image " + fingerprint + " (HTTP " + resp.statusCode() + ")");
    }

    public String getImageType(String fingerprint) {
        var resp = http().get("/1.0/images/" + fingerprint);
        if (!resp.isSuccess()) return null;
        return resp.body().path("metadata").path("type").asText(null);
    }

    public record ImageInfo(String fingerprint, long size, List<String> aliases) {
        public String label() {
            var nonBlank = aliases.stream().filter(a -> !a.isBlank()).toList();
            return nonBlank.isEmpty()
                    ? fingerprint.substring(0, Math.min(12, fingerprint.length()))
                    : String.join(", ", nonBlank);
        }
    }

    public List<ImageInfo> listImages() {
        var resp = http().get("/1.0/images?recursion=1");
        if (!resp.isSuccess()) return List.of();
        var result = new ArrayList<ImageInfo>();
        for (var image : resp.body().getField("metadata").asList()) {
            var fingerprint = image.path("fingerprint").asText("");
            long size = image.path("size").asLong(0);
            var aliases = new ArrayList<String>();
            for (var alias : image.getField("aliases").asList()) {
                var name = alias.path("name").asText("");
                if (!name.isBlank()) aliases.add(name);
            }
            result.add(new ImageInfo(fingerprint, size, aliases));
        }
        return result;
    }

    public void resizePool(String poolName, String newSize) {
        setPoolConfig(poolName, "size", newSize);
    }

    /** Sets one config key of a pool; Incus applies a changed {@code btrfs.mount_options} with a remount. */
    public void setPoolConfig(String poolName, String key, String value) {
        var resp = http().requestAndWait("PATCH", "/1.0/storage-pools/" + poolName,
                Map.of("config", Map.of(key, value)));
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to set " + key + " on pool " + poolName + ": "
                    + resp.body().path("error").asText(""));
        }
    }
}
