package dev.incusspawn.incus;

import static dev.incusspawn.util.TerminalText.lines;

import dev.incusspawn.config.Jjq;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;

import dev.incusspawn.Environment;
import dev.incusspawn.Platform;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.Subprocess;
import dev.incusspawn.util.TerminalStreams;
import dev.incusspawn.vm.VmDisk;
import dev.incusspawn.vm.VmManager;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.BindException;
import java.net.ConnectException;
import java.net.StandardProtocolFamily;
import java.net.URLEncoder;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * High-level HTTP client for the Incus REST API.
 * Delegates all protocol-level I/O to an {@link IncusTransport} (Unix socket or HTTPS).
 * Handles request serialization, response parsing, async operation waiting, and WebSocket exec.
 */
class IncusApi {
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private static final int WAIT_TIMEOUT_SECONDS = 120;
    /**
     * How long an async operation is waited for, over successive {@code /wait} polls: as long as
     * the exec ceiling, well past any real copy or image download, so only a stuck operation hits it.
     */
    private Duration operationWaitCeiling = Duration.ofSeconds(MAX_EXEC_WAIT_SECONDS);

    private long shellSilenceLimitMs = EXEC_SILENCE_LIMIT_MS;
    /** How long {@link #execPty} waits for {@code control} to end after fd "0" ended, before closing it. */
    static final long PTY_CONTROL_END_GRACE_MS = 2_000;
    private long ptyControlEndGraceMs = PTY_CONTROL_END_GRACE_MS;

    private final IncusTransport transport;
    private final long pingIntervalMs;
    private final DrainClock drainClock;
    /** Monotonic nanoseconds, which date {@link #keptServerInfo}. */
    private final LongSupplier clock;
    /** The last successful {@code /1.0} answer, {@link #tryConnect}'s included; null before any. */
    private volatile KeptServerInfo keptServerInfo;
    /**
     * How long {@link #serverInfo()} trusts its copy: a command's own calls share one read, while
     * a long-lived TUI or {@code isx mcp} sees a daemon upgraded or reconfigured since.
     */
    static final long SERVER_INFO_MAX_AGE_NANOS = java.util.concurrent.TimeUnit.SECONDS.toNanos(30);

    IncusApi(IncusTransport transport) {
        this(transport, WS_PING_INTERVAL_MS);
    }

    /** A connection whose probe just read {@code serverInfo}, a successful {@code /1.0} answer; a test sets the clock. */
    IncusApi(IncusTransport transport, IncusTransport.RawResponse serverInfo, LongSupplier clock) {
        this(transport, WS_PING_INTERVAL_MS, DrainClock.SYSTEM, clock);
        this.keptServerInfo = new KeptServerInfo(serverInfo, clock.getAsLong());
    }

    /** Test seam: a shorter keepalive interval, so exec ping coverage runs in milliseconds. */
    IncusApi(IncusTransport transport, long pingIntervalMs) {
        this(transport, pingIntervalMs, DrainClock.SYSTEM);
    }

    /** Test seam: the exec drain's clock, so a test can time a fake's output by the drain's polls. */
    IncusApi(IncusTransport transport, long pingIntervalMs, DrainClock drainClock) {
        this(transport, pingIntervalMs, drainClock, System::nanoTime);
    }

    private IncusApi(IncusTransport transport, long pingIntervalMs, DrainClock drainClock, LongSupplier clock) {
        // A test's TUI fails a request its UI thread makes; the shipped binaries pass it through (#3359)
        this.transport = UiThreadCheckedTransport.around(transport);
        this.pingIntervalMs = pingIntervalMs;
        this.drainClock = drainClock;
        this.clock = clock;
    }

    /**
     * A {@code /1.0} answer and when it was read. One from connecting stays unparsed until a
     * caller asks, so a command that never does pays no parse.
     */
    private static final class KeptServerInfo {
        final long readAt;
        private IncusTransport.RawResponse raw;
        private ApiResponse parsed;

        KeptServerInfo(IncusTransport.RawResponse raw, long readAt) {
            this.raw = raw;
            this.readAt = readAt;
        }

        KeptServerInfo(ApiResponse parsed, long readAt) {
            this.parsed = parsed;
            this.readAt = readAt;
        }

        synchronized ApiResponse response() {
            if (parsed == null) {
                parsed = toApiResponse(raw);
                raw = null;
            }
            return parsed;
        }
    }

    /**
     * {@code GET /1.0}, reusing the last answer, {@link #tryConnect}'s included, for
     * {@link #SERVER_INFO_MAX_AGE_NANOS} after it was read.
     */
    ApiResponse serverInfo() {
        var kept = keptServerInfo;
        if (kept != null && clock.getAsLong() - kept.readAt < SERVER_INFO_MAX_AGE_NANOS) return kept.response();
        return serverInfoFresh();
    }

    /**
     * The last {@code /1.0} answer whatever its age, asked for only when there is none: for the
     * version shown in the TUI's About dialog, which reads it on the UI thread and may not wait.
     */
    ApiResponse lastServerInfo() {
        var kept = keptServerInfo;
        return kept != null ? kept.response() : serverInfoFresh();
    }

    /**
     * {@code GET /1.0} asked now, for a caller that must see a daemon reconfigured or upgraded
     * since this process connected (a long-lived TUI or {@code isx mcp}); it replaces the kept answer.
     */
    ApiResponse serverInfoFresh() {
        var resp = get("/1.0");
        if (resp.isSuccess()) keptServerInfo = new KeptServerInfo(resp, clock.getAsLong());
        return resp;
    }

    // Short enough that a stalled vsock fails fast (a healthy connect is sub-millisecond),
    // so reachability polling stays responsive instead of blocking the full request watchdog.
    private static final int PROBE_TIMEOUT_SECONDS = 3;

    /**
     * Try each candidate Unix socket path: vsock first on macOS, Linux daemon sockets first on Linux.
     * Returns an IncusApi instance if a probe request succeeds, or null if nothing is accessible.
     * Uses a short timeout for the probe so a wedged vsock fails fast instead of hanging.
     */
    static IncusApi tryConnect() {
        // Remembered here, never by the explicit-list probe: a test's fake daemon must not become
        // the version a later daemonVersion() reports
        var api = probeDaemon();
        if (api != null) IncusClient.rememberConnected(api);
        return api;
    }

    private static IncusApi probeDaemon() {
        if (dev.incusspawn.Platform.isMacOS()) {
            var socketCandidates = new ArrayList<String>(UnixSocketTransport.SOCKET_CANDIDATES.size() + 1);
            var vsockSocket = Environment.vmVsockSocket();
            if (Files.exists(vsockSocket)) socketCandidates.add(vsockSocket.toString());
            socketCandidates.addAll(UnixSocketTransport.SOCKET_CANDIDATES);
            return tryConnect(socketCandidates);
        }
        // On Linux, probe the standard daemon sockets first so short-lived commands never read
        // user.home (getpwuid) or stat the macOS VM socket path unless all local sockets miss.
        var connected = tryConnect(UnixSocketTransport.SOCKET_CANDIDATES);
        if (connected != null) return connected;
        var vsockSocket = Environment.vmVsockSocket();
        return Files.exists(vsockSocket) ? tryConnect(List.of(vsockSocket.toString())) : null;
    }

    // Package-private for testing: probe an explicit candidate list.
    static IncusApi tryConnect(List<String> socketCandidates) {
        return tryConnect(socketCandidates, PROBE_TIMEOUT_SECONDS);
    }

    /** {@link #tryConnect(List)} within {@code timeoutSeconds}, which a test of a silent socket lowers (#3425). */
    static IncusApi tryConnect(List<String> socketCandidates, int timeoutSeconds) {
        for (var candidate : socketCandidates) {
            if (!Files.exists(Path.of(candidate))) continue;
            try {
                var transport = new UnixSocketTransport(candidate);
                // Pooled, so the first real request reuses the socket the probe opened
                var raw = transport.requestPooled("GET", "/1.0", null, Map.of(), new byte[0], timeoutSeconds);
                if (raw.isSuccess()) {
                    return new IncusApi(transport, raw, System::nanoTime);
                }
            } catch (IOException | IncusException ignored) {}
        }
        return null;
    }

    /** {@link IncusClient#socketDenied()} over an explicit candidate list. */
    static boolean socketDenied(List<String> socketCandidates) {
        var denied = false;
        for (var candidate : socketCandidates) {
            var path = Path.of(candidate);
            if (!Files.exists(path)) continue;
            // Connecting to a Unix socket needs write permission on it
            if (Files.isWritable(path)) return false;
            denied = true;
        }
        return denied;
    }

    /**
     * Examine the socket paths and return a human-readable, actionable error message
     * explaining why a connection could not be established.
     */
    static String diagnoseConnectionFailure() {
        return diagnoseConnectionFailure(UnixSocketTransport.SOCKET_CANDIDATES);
    }

    /** {@link #diagnoseConnectionFailure()} over an explicit candidate list. */
    static String diagnoseConnectionFailure(List<String> socketCandidates) {
        for (var candidate : socketCandidates) {
            if (!Files.exists(Path.of(candidate))) continue;
            // The socket file exists — probe it to get a precise error.
            try (var ch = SocketChannel.open(StandardProtocolFamily.UNIX)) {
                ch.connect(UnixDomainSocketAddress.of(candidate));
                // If we connected now, the daemon became available after startup.
                return "Incus socket at " + candidate + " is now accessible — please retry.";
            } catch (BindException e) {
                // Java throws BindException (not AccessDeniedException) for EACCES on socket connect.
                return """
                        Cannot access the Incus socket at %s (permission denied).

                        Your user is probably in the 'incus-admin' group but the group is not \
                        active in this login session.

                        Fix (choose one):
                          newgrp incus-admin          activates the group in this shell only
                          Log out and log back in     activates the group for all new sessions
                          sg incus-admin -c 'isx ...' runs one command in the group, where neither is possible

                        If you have not yet been added to the group, run:
                          isx init
                        """.formatted(candidate);
            } catch (ConnectException e) {
                return """
                        The Incus daemon is not running (socket at %s is not accepting connections).

                        Start the daemon:   sudo systemctl start incus
                        Enable on boot:    sudo systemctl enable incus
                        """.formatted(candidate);
            } catch (IOException e) {
                return "Cannot connect to Incus socket at " + candidate + ": " + e.getMessage();
            }
        }
        boolean macOS = Platform.isMacOS();
        // The vsock socket: the Mac's VM, or a Linux host bridged to one. Only a Mac asks the VM's
        // agent about its disk, so VmAgentClient stays out of the Linux image.
        var vsockSocket = Environment.vmVsockSocket();
        if (Files.exists(vsockSocket)) {
            return macOS ? diagnoseVsock(vsockSocket) : diagnoseVsock(vsockSocket, java.util.Optional::empty);
        }
        return noSocketFound(macOS, Environment.vmDataImage(),
                macOS && VmManager.isRunning());
    }

    /**
     * The advice when neither socket exists. On a Mac whose VM has its data disk the VM was set up,
     * so host setup again would not help (#2328): a stopped VM needs starting, and a running one
     * whose vsock tunnel is missing needs time to boot or a restart.
     */
    static String noSocketFound(boolean macOS, Path vmDataImage, boolean vmRunning) {
        if (macOS && vmRunning) {
            return """
                    Incus not reachable: the isx VM is running but its vsock tunnel is not set up.

                    The VM may still be booting. Wait a few seconds and retry.
                    If it persists:    isx vm restart
                    """;
        }
        if (macOS && Files.exists(vmDataImage)) {
            return """
                    Incus not reachable: the isx VM is not running.

                    Start it:          isx vm start
                    """;
        }
        return """
                Incus not reachable. No Unix socket found and no vsock socket found.

                First-time setup: run 'isx init'
                """;
    }

    /**
     * Probe the vsock socket with a real request, never a bare connect.
     *
     * <p>Without lxc/incus@2cb2549 (appliances built before #1313), incusd's local listener
     * peeks 8 bytes inside {@code Accept()} with no deadline ({@code StarttlsListener}), so a
     * connection that sends nothing stalls every <em>new</em> API connection until it speaks or
     * closes. Through vfkit, which ran the VM before isx-vm (#2031), a close was not reliably
     * propagated, so a connect-and-close probe can leave the forwarder holding exactly such a
     * connection, wedging the whole API until the forwarder's inactivity backstop reaps it (#774).
     */
    static String diagnoseVsock(Path vsockSocket) {
        return diagnoseVsock(vsockSocket, VmDisk::read);
    }

    /** {@link #diagnoseVsock(Path)}, with the data disk as the VM's agent reports it. */
    static String diagnoseVsock(Path vsockSocket, java.util.function.Supplier<java.util.Optional<VmDisk>> disk) {
        return diagnoseVsock(vsockSocket, disk, PROBE_TIMEOUT_SECONDS);
    }

    /** {@link #diagnoseVsock(Path, java.util.function.Supplier)} within {@code timeoutSeconds}, which a test lowers. */
    static String diagnoseVsock(Path vsockSocket, java.util.function.Supplier<java.util.Optional<VmDisk>> disk,
                                int timeoutSeconds) {
        var probe = new UnixSocketTransport(vsockSocket.toString(), timeoutSeconds);
        try {
            probe.request("GET", "/1.0", "application/json", Map.of(), new byte[0], timeoutSeconds);
            return "vsock socket at " + vsockSocket + " is accessible — please retry.";
        } catch (ConnectException e) {
            return "vsock socket at " + vsockSocket
                    + " is not accepting connections — the tunnel is not set up."
                    + "\nThe VM may still be booting. Wait a few seconds and retry,"
                    + " or run 'isx vm restart'.";
        } catch (IOException e) {
            var answer = "vsock socket exists at " + vsockSocket
                    + " but the Incus API did not answer: " + e.getMessage();
            // A full disk stops Incus, and only the agent, on a port of its own, can still say so (#2555)
            var full = disk.get().filter(VmDisk::isFull);
            if (full.isPresent()) return answer + "\n" + String.join("\n", full.get().explanation());
            return answer
                    + "\nThe VM may still be booting. Wait a few seconds and retry,"
                    + " or run 'isx doctor' if it persists.";
        }
    }

    /** @param etag the response's {@code ETag} header, or null; see {@link IncusTransport.RawResponse} */
    record ApiResponse(int statusCode, JqValue body, String etag) {
        ApiResponse(int statusCode, JqValue body) {
            this(statusCode, body, null);
        }

        boolean isSuccess() {
            return statusCode >= 200 && statusCode < 300;
        }

        boolean isAsync() {
            return statusCode == 202;
        }

        String operationPath() {
            return body.pathText("operation", "");
        }
    }

    // An event subscription is quiet for as long as nothing changes, so it needs its own traffic
    // to survive inactivity reapers (the macOS guest forwarder's inactivity backstop) and to notice a half-open
    // connection -- a vsock stream can lose its EOF across sleep/resume, leaving the read blocked
    // forever. Incus heartbeats its event listeners with a ping about every 10s (measured on
    // Incus 6.x; answered by UnixWsConnection, or Incus drops the listener), and our own pings
    // draw pongs, so silence for five heartbeats means the peer is gone.
    static final long EVENTS_SILENCE_LIMIT_MS = 50_000;

    /**
     * Subscribe to the daemon's event feed for the given event types (e.g. {@code "lifecycle"}).
     * Scoped to the default project, like the instance listing. The subscription pings the
     * daemon while open and closes itself when the daemon stops answering, so a reader sees a
     * dead connection as end-of-stream rather than blocking forever.
     */
    IncusEventStream openEvents(String types) throws IOException {
        var ws = transport.openWebSocket("/1.0/events?type=" + types);
        // Whatever ends the keepalive, the stream must end with it: a stream nobody is
        // watching could block its reader forever while the subscriber believes it's live.
        var keepalive = new Keepalive(ws, pingIntervalMs, EVENTS_SILENCE_LIMIT_MS, () -> {}, ws::close);
        return new IncusEventStream() {
            @Override
            public String next() throws IOException {
                var message = ws.readMessage();
                return message == null ? null : new String(message, java.nio.charset.StandardCharsets.UTF_8);
            }

            @Override
            public byte[] nextBytes() throws IOException {
                return ws.readMessage();
            }

            @Override
            public void close() {
                keepalive.stop();
                ws.close();
            }
        };
    }

    // The operation watcher bounded execs share while a probe batch is open, and how many batches
    // hold it (#2626). Guarded by this.
    private OperationWatcher operations;
    private int operationsUsers;

    /**
     * Open a probe batch: until it is closed, every bounded exec of this client learns its end from
     * one {@code /1.0/events?type=operation} subscription instead of a {@code /wait} of its own.
     * Batches open at once share it. A subscription that cannot be opened leaves the execs on
     * {@code /wait}, as does one that ends while they wait.
     */
    AutoCloseable openProbeBatch() {
        boolean open;
        synchronized (this) {
            operationsUsers++;
            open = operations == null || operations.lost();
        }
        // The handshake runs outside the lock, so no bounded exec of this client waits behind it
        OperationWatcher opened = null;
        if (open) {
            try {
                opened = new OperationWatcher(openEvents("operation"));
            } catch (IOException | RuntimeException e) {
                dev.incusspawn.ClientLog.debug("operation events unavailable, execs wait on /wait: " + e.getMessage());
            }
        }
        if (opened != null) {
            OperationWatcher replaced = null;
            synchronized (this) {
                if (operations == null || operations.lost()) {
                    replaced = operations;
                    operations = opened;
                    opened = null;
                }
            }
            if (replaced != null) replaced.close();
            if (opened != null) opened.close(); // another batch opened one meanwhile
        }
        var closed = new java.util.concurrent.atomic.AtomicBoolean();
        return () -> {
            if (closed.compareAndSet(false, true)) releaseProbeBatch();
        };
    }

    private void releaseProbeBatch() {
        OperationWatcher released;
        synchronized (this) {
            if (--operationsUsers > 0 || operations == null) return;
            released = operations;
            operations = null;
        }
        released.close();
    }

    /** The watcher an exec posted now registers with, or null: wait on {@code /wait}. */
    private synchronized OperationWatcher operations() {
        return operations;
    }

    ApiResponse get(String path) {
        return request("GET", path, null);
    }

    ApiResponse delete(String path) {
        return request("DELETE", path, null);
    }

    ApiResponse put(String path, Object body) {
        return request("PUT", path, body);
    }

    /**
     * Set a single property on a device, merging with the device's current expanded config.
     * A PATCH with an incomplete device config (e.g. just {"size": "10GB"}) is rejected by
     * Incus with "Missing device type". We read the expanded_devices (which includes
     * profile-inherited device config), merge the new key in, then PATCH the full device.
     */
    ApiResponse deviceConfigSet(String instanceName, String deviceName, String key, String value) {
        return deviceConfigSetAll(instanceName, deviceName, Map.of(key, value));
    }

    /**
     * As above for several properties at once. Each call is a GET plus an awaited PATCH, so
     * setting related keys one at a time doubles the cost for no reason.
     */
    ApiResponse deviceConfigSetAll(String instanceName, String deviceName, Map<String, String> entries) {
        var getResp = get("/1.0/instances/" + instanceName);
        if (!getResp.isSuccess()) throw new IncusException("Failed to get instance " + instanceName);

        var metadata = getResp.body().getField("metadata");
        // Start from expanded_devices (includes profile defaults), fall back to instance devices.
        // getField is null-safe: a missing level reads as JqNull, which isMissing catches.
        var deviceNode = metadata.getField("expanded_devices").getField(deviceName);
        if (deviceNode.isMissingNode()) {
            deviceNode = metadata.getField("devices").getField(deviceName);
        }

        var merged = JqObject.builder(4);
        if (deviceNode instanceof JqObject existing) existing.forEach(merged::put);
        entries.forEach(merged::put);

        return requestAndWait("PATCH", "/1.0/instances/" + instanceName,
                Map.of("devices", Map.of(deviceName, merged.build())));
    }

    /**
     * Apply an {@link InstanceUpdate} to an instance as one write, given its current state
     * ({@code metadata} of {@code GET /1.0/instances/<name>}).
     *
     * <p>A PATCH when nothing is removed. Removing a device the instance declares needs a PUT
     * of the whole instance, since PATCH cannot remove devices -- the config and device
     * changes then ride along in that same PUT. A removal of a device the instance does not
     * declare is dropped rather than forcing the PUT.
     *
     * <p>A changed device is sent complete: its current config (expanded, so a profile device
     * is overridden rather than replaced by a fragment Incus rejects as "Missing device type")
     * with the new properties merged in. A replaced device is sent as given: PATCH replaces a
     * device whole, so it needs no PUT either.
     *
     * <p>A non-null {@code etag} (of the read {@code metadata} came from) is sent as
     * {@code If-Match} on the PUT, which Incus refuses with 412 if the instance changed since.
     * The PATCH needs none: it replaces only what it names.
     */
    ApiResponse update(String instanceName, JqValue metadata, InstanceUpdate update, String etag) {
        var instanceDevices = metadata.getField("devices");
        var changedDevices = new LinkedHashMap<String, JqValue>();
        update.deviceProperties().forEach((deviceName, props) -> {
            var current = metadata.getField("expanded_devices").getField(deviceName);
            if (current.isMissingNode()) current = instanceDevices.getField(deviceName);
            var merged = JqObject.builder(4);
            if (current instanceof JqObject existing) existing.forEach((key, value) -> {
                if (!props.containsKey(key)) merged.put(key, value);
            });
            // A null property is removed: the device is sent whole, so leaving it out is enough
            props.forEach((key, value) -> {
                if (value != null) merged.put(key, value);
            });
            changedDevices.put(deviceName, merged.build());
        });
        update.replacedDevices().forEach((deviceName, deviceConfig) ->
                changedDevices.put(deviceName, JqValues.fromJavaObject(deviceConfig)));
        var removing = update.removedDevices().stream().anyMatch(name ->
                instanceDevices instanceof JqObject devices && devices.keys().contains(name));

        if (!removing) {
            var patch = patchBody(update, changedDevices);
            if (patch.isEmpty()) return new ApiResponse(200, JqObject.builder(0).build());
            return requestAndWait("PATCH", "/1.0/instances/" + instanceName, patch);
        }

        // A null update value removes the key; Incus PATCH cannot remove devices.
        var mergedConfig = new java.util.LinkedHashMap<String, String>();
        var currentConfig = metadata.getField("config");
        if (currentConfig instanceof JqObject current) {
            current.forEach((key, value) -> mergedConfig.put(key, value.isNull() ? null : value.asDisplayText("")));
        }
        update.config().forEach((key, value) -> {
            if (value == null) mergedConfig.remove(key);
            else mergedConfig.put(key, value);
        });
        var config = JqObject.builder(Math.max(mergedConfig.size(), 1));
        mergedConfig.forEach((key, value) -> {
            if (value == null) config.putNull(key);
            else config.put(key, value);
        });
        var devicesNode = JqObject.builder(8);
        if (instanceDevices instanceof JqObject declared) {
            declared.forEach((name, device) -> {
                if (!update.removedDevices().contains(name)) devicesNode.put(name, device);
            });
        }
        changedDevices.forEach(devicesNode::put);

        var builtConfig = config.build();
        var putBody = JqObject.builder(7)
                .put("architecture", metadata.pathText("architecture", ""))
                .put("config", builtConfig)
                .put("description", metadata.pathText("description", ""))
                .put("devices", devicesNode.build())
                .put("ephemeral", metadata.getField("ephemeral").asBoolean(false))
                .put("stateful", metadata.getField("stateful").asBoolean(false));
        var profiles = JqArray.arrayBuilder();
        metadata.getField("profiles").asList().forEach(p -> profiles.add(p.asDisplayText("")));
        putBody.put("profiles", profiles.build());

        return requestAndWait("PUT", "/1.0/instances/" + instanceName, putBody.build(),
                etag == null ? Map.of() : Map.of("If-Match", etag));
    }

    /** The PATCH body for {@link #update} when nothing is removed (builders are single-use). */
    private static JqObject patchBody(InstanceUpdate update, Map<String, JqValue> changedDevices) {
        var body = JqObject.builder(2);
        if (!update.config().isEmpty()) {
            var config = JqObject.builder(update.config().size());
            update.config().forEach((key, value) -> {
                if (value == null) config.putNull(key);
                else config.put(key, value);
            });
            body.put("config", config.build());
        }
        if (!changedDevices.isEmpty()) {
            var devices = JqObject.builder(changedDevices.size());
            changedDevices.forEach(devices::put);
            body.put("devices", devices.build());
        }
        return body.build();
    }

    ApiResponse patch(String path, Object body) {
        return request("PATCH", path, body);
    }

    ApiResponse post(String path, Object body) {
        return request("POST", path, body);
    }

    /**
     * Execute a state-changing request and block until the async operation completes.
     * Incus returns HTTP 202 with an operation URL for async operations (start, stop, copy, etc.).
     */
    ApiResponse requestAndWait(String method, String apiPath, Object body) {
        return requestAndWait(method, apiPath, body, Map.of());
    }

    private ApiResponse requestAndWait(String method, String apiPath, Object body,
                                       Map<String, String> headers) {
        return awaited(request(method, apiPath, body, headers));
    }

    /**
     * {@link #requestAndWait(String, String, Object)} for a request that does no harm when it runs
     * twice: one whose answer was lost is sent once more.
     */
    ApiResponse requestReplayableAndWait(String method, String apiPath, Object body) {
        return awaited(requestReplayable(method, apiPath, body));
    }

    private ApiResponse awaited(ApiResponse resp) {
        if (!resp.isAsync()) return resp;
        var opPath = resp.operationPath();
        if (opPath.isEmpty()) throw new IncusException("Async response missing operation path");
        return waitForOperation(opPath);
    }

    ApiResponse requestRawAndWait(String method, String apiPath,
                                  String contentType, Map<String, String> headers,
                                  byte[] body) {
        var resp = requestRaw(method, apiPath, contentType, headers, body);
        if (!resp.isAsync()) return resp;
        var opPath = resp.operationPath();
        if (opPath.isEmpty()) throw new IncusException("Async response missing operation path");
        return waitForOperation(opPath);
    }

    ApiResponse requestFromFileAndWait(String method, String apiPath,
                                       String contentType, Map<String, String> headers,
                                       Path bodyFile) {
        var resp = requestRawFromFile(method, apiPath, contentType, headers, bodyFile);
        if (!resp.isAsync()) return resp;
        var opPath = resp.operationPath();
        if (opPath.isEmpty()) throw new IncusException("Async response missing operation path");
        return waitForOperation(opPath);
    }

    /**
     * Block until the operation leaves Running/Pending. A {@code /wait} whose long-poll times out
     * answers HTTP 200 with the operation as it is, still running (#1089) -- a long copy, an image
     * download, a large import -- so it is asked again, up to {@link #operationWaitCeiling}, past
     * which the operation is reported as unfinished rather than taken for done.
     */
    private ApiResponse waitForOperation(String operationPath) {
        var waitPath = operationPath + "/wait?timeout=" + WAIT_TIMEOUT_SECONDS;
        long deadline = System.nanoTime() + operationWaitCeiling.toNanos();
        while (true) {
            var result = requestWithTimeout("GET", waitPath, null,
                    WAIT_TIMEOUT_SECONDS + 30);
            if (!result.isSuccess()) {
                throw new IncusException("Operation wait failed: " + result.body().pathText("error", ""));
            }
            var metadata = result.body().getField("metadata");
            var status = metadata.pathText("status", "");
            if ("Failure".equals(status)) {
                throw new IncusException("Operation failed: " + metadata.pathText("err", "unknown"));
            }
            // Cancelled ends the operation without its effect; Cancelling is on its way there.
            if ("Cancelled".equals(status)) {
                throw new IncusException("Operation " + operationPath + " was cancelled");
            }
            if (!isUnfinished(status) && !"Cancelling".equals(status)) return result;
            if (System.nanoTime() - deadline >= 0) {
                throw new IncusException("Operation " + operationPath + " still running after "
                        + operationWaitCeiling.toSeconds() + "s; given up on");
            }
        }
    }

    static boolean isUnfinished(String status) {
        return status.equals("Running") || status.equals("Pending");
    }

    /** For tests: how long an interactive shell's link may stay silent before it is cut. */
    void shellSilenceLimit(long millis) {
        shellSilenceLimitMs = millis;
    }

    /** For tests: how long an interactive shell waits for control after fd "0" ended. */
    void ptyControlEndGrace(long millis) {
        ptyControlEndGraceMs = millis;
    }

    /** For tests: how long {@link #waitForOperation} keeps asking before giving up. */
    void operationWaitCeiling(Duration ceiling) {
        operationWaitCeiling = ceiling;
    }

    /**
     * The time the exec drain reads, and its pause between polls: when output arrived, when the
     * drain gave up. A test replaces it to time a fake's trailing output by the drain's own
     * polls, which no late wakeup of the fake's threads can put out of step (#1208).
     */
    interface DrainClock {
        DrainClock SYSTEM = new DrainClock() {
            @Override
            public long nanoTime() {
                return System.nanoTime();
            }

            @Override
            public void sleep(long millis) throws InterruptedException {
                Thread.sleep(millis);
            }
        };

        long nanoTime();

        void sleep(long millis) throws InterruptedException;
    }

    /**
     * Push a single file into an instance at the given path.
     * The file is written as root (uid=0, gid=0) with mode derived from source.
     */
    ApiResponse filePush(String instanceName, String destPath, Path sourceFile) {
        return filePush(instanceName, destPath, sourceFile, "0", "0", null);
    }

    /**
     * Push a single file with explicit ownership and mode, avoiding a
     * separate chown/chmod exec round trip.
     */
    ApiResponse filePush(String instanceName, String destPath, Path sourceFile,
                         String uid, String gid, String mode) {
        var extraHeaders = Map.of(
                "X-Incus-uid", uid,
                "X-Incus-gid", gid,
                "X-Incus-mode", mode != null ? mode : posixModeString(sourceFile),
                "X-Incus-type", "file");
        return requestRawFromFile("POST", filesPath(instanceName, destPath),
                "application/octet-stream", extraHeaders, sourceFile);
    }

    private static String posixModeString(Path file) {
        try {
            var perms = Files.getPosixFilePermissions(file);
            int mode = 0;
            for (var p : perms) {
                mode |= switch (p) {
                    case OWNER_READ -> 0400; case OWNER_WRITE -> 0200; case OWNER_EXECUTE -> 0100;
                    case GROUP_READ -> 0040; case GROUP_WRITE -> 0020; case GROUP_EXECUTE -> 0010;
                    case OTHERS_READ -> 0004; case OTHERS_WRITE -> 0002; case OTHERS_EXECUTE -> 0001;
                };
            }
            return String.format("0%o", mode);
        } catch (Exception e) {
            return "0644";
        }
    }

    /**
     * Push in-memory bytes directly with explicit ownership and mode over a pooled connection,
     * avoiding temp-file creation and unpooled socket setup for small files.
     */
    ApiResponse filePushBytes(String instanceName, String destPath, byte[] content,
                              String uid, String gid, String mode) {
        var extraHeaders = Map.of(
                "X-Incus-uid", uid,
                "X-Incus-gid", gid,
                "X-Incus-mode", mode != null ? mode : "0644",
                "X-Incus-type", "file");
        return requestRawPooled("POST", filesPath(instanceName, destPath),
                "application/octet-stream", extraHeaders, content);
    }

    /**
     * Create a directory inside an instance at the given path.
     */
    ApiResponse mkdirInInstance(String instanceName, String destPath) {
        var extraHeaders = Map.of(
                "X-Incus-uid", "0",
                "X-Incus-gid", "0",
                "X-Incus-mode", "0755",
                "X-Incus-type", "directory");
        return requestRawPooled("POST", filesPath(instanceName, destPath),
                "application/octet-stream", extraHeaders, new byte[0]);
    }

    private static String filesPath(String instanceName, String destPath) {
        return "/1.0/instances/" + instanceName + "/files?path="
                + URLEncoder.encode(destPath, StandardCharsets.UTF_8);
    }

    /**
     * Recursively push a host path into an instance.
     * If sourcePath is a regular file, it is pushed as destPath/filename —
     * matching the behaviour of 'incus file push -r file container/dest'.
     * YamlToolSetup calls this for each direct child of an extracted archive,
     * which may be a flat binary (e.g. the starship binary) rather than a directory.
     * A symlink, {@code sourcePath} itself or one below it, is pushed as a symlink, never
     * followed on the host ({@link TarStream.Links#KEEP}).
     */
    void filePushRecursive(String instanceName, String destPath, Path sourcePath) {
        if (Files.isSymbolicLink(sourcePath)) {
            // An archive's top-level link, kept as a link like the links below it.
            assertFileOp(mkdirInInstance(instanceName, destPath),
                    "mkdir " + instanceName + ":" + destPath);
            String target;
            try {
                target = Files.readSymbolicLink(sourcePath).toString();
            } catch (IOException e) {
                throw new IncusException("Failed to read the symlink " + sourcePath, e);
            }
            var linkPath = destPath + "/" + sourcePath.getFileName();
            assertFileOp(symlinkInInstance(instanceName, linkPath, target), "link " + instanceName + ":" + linkPath);
            return;
        }
        if (Files.isRegularFile(sourcePath)) {
            // Single file: place it at destPath/filename, creating the parent dir first.
            assertFileOp(mkdirInInstance(instanceName, destPath),
                    "mkdir " + instanceName + ":" + destPath);
            assertFileOp(filePush(instanceName, destPath + "/" + sourcePath.getFileName(), sourcePath),
                    "push " + sourcePath + " to " + instanceName + ":" + destPath);
            return;
        }
        // Directory: push as destPath/dirName/... to match 'incus file push -r' behavior.
        var targetDir = destPath + "/" + sourcePath.getFileName();
        var entries = listTree(instanceName, targetDir, sourcePath, TarStream.Links.KEEP);
        if (pushedAsTar(instanceName, targetDir, sourcePath, entries, TarStream.Links.KEEP)) return;
        assertFileOp(mkdirInInstance(instanceName, destPath),
                "mkdir " + instanceName + ":" + destPath);
        pushEach(instanceName, targetDir, entries);
    }

    /**
     * Push the host directory {@code sourcePath} into an instance as {@code targetDir} itself,
     * whatever its own name, merging into a directory already there. The parent of
     * {@code targetDir} must exist. A symlink below it is followed as a per-file push follows it
     * ({@link TarStream.Links#FOLLOW_FILES}).
     */
    void filePushDirectory(String instanceName, String targetDir, Path sourcePath) {
        var entries = listTree(instanceName, targetDir, sourcePath, TarStream.Links.FOLLOW_FILES);
        if (pushedAsTar(instanceName, targetDir, sourcePath, entries, TarStream.Links.FOLLOW_FILES)) return;
        pushEach(instanceName, targetDir, entries);
    }

    private static List<TarStream.Entry> listTree(String instanceName, String targetDir, Path sourcePath,
                                                  TarStream.Links links) {
        try {
            return TarStream.list(sourcePath, links);
        } catch (IOException e) {
            throw new IncusException(
                    "Failed to push " + sourcePath + " to " + instanceName + ":" + targetDir, e);
        }
    }

    /**
     * A tree with fewer entries than this is pushed a request per entry: an exec costs its post,
     * four socket handshakes, its wait and a shell and {@code tar} started in the guest, which a few
     * file requests cost less than (docs/dev/PERFORMANCE-NOTES.md "A directory push as one tar stream").
     */
    static final int TAR_MIN_ENTRIES = 16;

    /**
     * The exit of {@link #TAR_EXTRACT} when the guest has no GNU tar, so the push goes a file at a
     * time. Not 127: that is also the exit of a {@code sh} or {@code tar} the guest does not have.
     */
    static final int NO_GNU_TAR = 99;

    /**
     * Extracts the archive on stdin into {@code $1}, which it creates first: owned by root, with the
     * archive's modes, and leaving a directory already there as it was, a symlink to one included
     * (without {@code --keep-directory-symlink} tar replaces such a link with an empty directory).
     * Only GNU tar takes these options.
     */
    static final String TAR_EXTRACT =
            "case \"$(tar --version 2>/dev/null)\" in *'GNU tar'*) ;; *) exit " + NO_GNU_TAR + " ;; esac\n"
            + "mkdir -p -- \"$1\" && exec tar -x --no-same-owner --same-permissions --no-overwrite-dir --keep-directory-symlink -C \"$1\" -f -";

    /** The most of tar's stderr kept for the error of a failed push. */
    private static final int TAR_STDERR_LIMIT = 4096;

    /**
     * Instances whose guest showed no GNU tar since this client last ran a command there. A build
     * pushes several trees in a row, and only the first pays for the probe; any other exec forgets
     * it, since that command may have installed tar (a tool's packages go in before its archive).
     */
    private final java.util.Set<String> withoutGnuTar = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Push {@code entries} as one tar archive into one exec of {@link #TAR_EXTRACT} (#3020). False
     * when the tree is small, the instance is not running (a stopped container still takes file
     * requests), the guest has no GNU tar or a file changed size while it was sent; the caller then
     * pushes each entry. A push that fails part way throws, whatever tar's exit says.
     */
    private boolean pushedAsTar(String instanceName, String targetDir, Path sourcePath,
                                List<TarStream.Entry> entries, TarStream.Links links) {
        if (entries.size() < TAR_MIN_ENTRIES || withoutGnuTar.contains(instanceName)) return false;
        var what = "push " + sourcePath + " to " + instanceName + ":" + targetDir;
        var stderr = new java.io.ByteArrayOutputStream() {
            @Override
            public synchronized void write(byte[] b, int off, int len) {
                super.write(b, off, Math.max(0, Math.min(len, TAR_STDERR_LIMIT - count)));
            }

            @Override
            public synchronized void write(int b) {
                if (count < TAR_STDERR_LIMIT) super.write(b);
            }
        };
        var sent = new TarStream[1];
        int exit;
        try {
            // The archive is made inside the retry: a retried post has not read any of it.
            exit = retryOnNotRunning(() -> {
                stderr.reset();
                var exec = postExec(instanceName, List.of("sh", "-c", TAR_EXTRACT, "sh", targetDir),
                        0, 0, "/", null, false, 0, 0);
                sent[0] = new TarStream(entries, links);
                try {
                    return execWebSocket(exec, null, stderr, sent[0]);
                } finally {
                    sent[0].close();
                }
            });
        } catch (IncusException e) {
            if (isTransientExecError(e)) return false;
            throw e;
        }
        var archive = sent[0];
        // A file that changed size cannot go in a tar header's declared length, but a request of its
        // own copies it as it is then, as the push of a small tree would: the outcome does not depend
        // on the tree's size. The push rewrites every entry the archive may already have extracted.
        if (archive.failure() instanceof TarStream.SizeChanged) return false;
        if (archive.failure() != null) {
            throw new IncusException("Failed to " + what + ": " + archive.failure().getMessage(), archive.failure());
        }
        if (exit == NO_GNU_TAR) {
            withoutGnuTar.add(instanceName);
            return false;
        }
        if (exit != 0) {
            throw new IncusException("Failed to " + what + ": tar exited " + exit + ": "
                    + stderr.toString(StandardCharsets.UTF_8).strip());
        }
        if (!archive.complete()) {
            throw new IncusException("Failed to " + what + ": tar ended before the whole archive was sent");
        }
        return true;
    }

    /** Push {@code entries} into {@code targetDir} a request each, the directory itself first. */
    private void pushEach(String instanceName, String targetDir, List<TarStream.Entry> entries) {
        assertFileOp(mkdirInInstance(instanceName, targetDir),
                "mkdir " + instanceName + ":" + targetDir);
        for (var e : entries) {
            var containerPath = targetDir + "/" + e.name();
            switch (e.type()) {
                case DIRECTORY -> assertFileOp(mkdirInInstance(instanceName, containerPath),
                        "mkdir " + instanceName + ":" + containerPath);
                case FILE -> assertFileOp(filePush(instanceName, containerPath, e.file(), "0", "0",
                                String.format("0%o", e.mode())),
                        "push " + e.file() + " to " + instanceName + ":" + containerPath);
                case SYMLINK -> assertFileOp(symlinkInInstance(instanceName, containerPath, e.linkTarget()),
                        "link " + instanceName + ":" + containerPath);
            }
        }
    }

    /**
     * Create a symlink inside an instance at {@code destPath}, pointing at {@code target}, replacing
     * what is there as tar does. Incus refuses a symlink onto any existing path ("file exists"), the
     * same link included, so a create refused with "file exists" removes the path (a link itself, never
     * what it names; a file; an empty directory) and is tried once more.
     */
    ApiResponse symlinkInInstance(String instanceName, String destPath, String target) {
        var extraHeaders = Map.of(
                "X-Incus-uid", "0",
                "X-Incus-gid", "0",
                "X-Incus-type", "symlink");
        var body = target.getBytes(StandardCharsets.UTF_8);
        var resp = requestRawPooled("POST", filesPath(instanceName, destPath),
                "application/octet-stream", extraHeaders, body);
        // Only a path already there is removed: another error must not cost the guest its file.
        if (resp.isSuccess() || !resp.body().pathText("error", "").contains("file exists")) return resp;
        var removed = requestRawPooled("DELETE", filesPath(instanceName, destPath), null, Map.of(), new byte[0]);
        if (!removed.isSuccess()) return resp;
        return requestRawPooled("POST", filesPath(instanceName, destPath),
                "application/octet-stream", extraHeaders, body);
    }

    private static void assertFileOp(ApiResponse resp, String description) {
        if (!resp.isSuccess()) {
            throw new IncusException("Failed to " + description
                    + " (HTTP " + resp.statusCode() + ")");
        }
    }

    private ApiResponse request(String method, String path, Object bodyObj) {
        return request(method, path, bodyObj, Map.of());
    }

    private ApiResponse request(String method, String path, Object bodyObj, Map<String, String> headers) {
        try {
            byte[] bodyBytes = bodyObj != null ? serializeBody(bodyObj) : new byte[0];
            var raw = transport.requestPooled(method, path, "application/json", headers, bodyBytes);
            return toApiResponse(raw);
        } catch (IOException e) {
            throw new IncusException("Incus REST request failed: " + method + " " + path, e);
        }
    }

    /** A request that does no harm when it runs twice: one whose answer was lost is sent once more. */
    private ApiResponse requestReplayable(String method, String path, Object bodyObj) {
        try {
            return toApiResponse(transport.requestReplayable(method, path, "application/json", Map.of(),
                    serializeBody(bodyObj)));
        } catch (IOException e) {
            throw new IncusException("Incus REST request failed: " + method + " " + path, e);
        }
    }

    private ApiResponse requestWithTimeout(String method, String path, Object bodyObj,
                                           int timeoutSeconds) {
        try {
            byte[] bodyBytes = bodyObj != null ? serializeBody(bodyObj) : new byte[0];
            var raw = transport.requestPooled(method, path, "application/json", Map.of(),
                    bodyBytes, timeoutSeconds);
            return toApiResponse(raw);
        } catch (IOException e) {
            throw new IncusException("Incus REST request failed: " + method + " " + path, e);
        }
    }

    private ApiResponse requestRaw(String method, String path, String contentType,
                                   Map<String, String> extraHeaders, byte[] bodyBytes) {
        try {
            var raw = transport.request(method, path, contentType, extraHeaders, bodyBytes);
            return toApiResponse(raw);
        } catch (IOException e) {
            throw new IncusException("Incus REST request failed: " + method + " " + path, e);
        }
    }

    private ApiResponse requestRawPooled(String method, String path, String contentType,
                                         Map<String, String> extraHeaders, byte[] bodyBytes) {
        try {
            var raw = transport.requestPooled(method, path, contentType, extraHeaders, bodyBytes);
            return toApiResponse(raw);
        } catch (IOException e) {
            throw new IncusException("Incus REST request failed: " + method + " " + path, e);
        }
    }

    private static ApiResponse toApiResponse(IncusTransport.RawResponse raw) {
        return new ApiResponse(raw.statusCode(), parseBody(raw.body()), raw.etag());
    }

    private ApiResponse requestRawFromFile(String method, String path, String contentType,
                                           Map<String, String> extraHeaders, Path bodyFile) {
        try {
            var raw = transport.request(method, path, contentType, extraHeaders, bodyFile);
            return toApiResponse(raw);
        } catch (IOException e) {
            throw new IncusException("Incus REST request failed: " + method + " " + path, e);
        }
    }

    /** Parse a response body, preserving the old "empty reads as null, malformed fails" contract. */
    private static JqValue parseBody(byte[] body) {
        if (body.length == 0) return io.hyperfoil.tools.jjq.value.JqNull.NULL;
        try {
            return JqValues.parseStrict(body);
        } catch (RuntimeException e) {
            throw Jjq.tracedAs(e, new IncusException("Incus REST response was not JSON: " + Jjq.brief(e)));
        }
    }

    private static final Set<String> PTY_FDS = Set.of("0", "control");
    private static final Set<String> NON_INTERACTIVE_FDS = Set.of("0", "1", "2", "control");

    /**
     * Serialize a request body: the builders pass {@link Map}s, collections, scalars and
     * {@link JqValue}s. Like Jackson's {@code writeValueAsBytes}, a bare string is quoted.
     */
    private static byte[] serializeBody(Object body) {
        if (body instanceof byte[] raw) return raw;
        if (body instanceof JqValue already) return JqValues.serializeToBytes(already);
        return JqValues.serializeToBytes(JqValues.fromJavaObject(body));
    }

    // =========================================================================
    // Exec via WebSocket
    //
    // Protocol (verified against Incus 6.23):
    //   POST /1.0/instances/{name}/exec  →  202 with operation + fd secrets
    //   fd keys (non-interactive): "0"=stdin, "1"=stdout, "2"=stderr, "control"
    //   fd keys (interactive PTY): "0"=stdin+stdout muxed, "control"
    //   Each fd gets its own WebSocket connection.
    //   Exit code: body.metadata.metadata.return  (double-nested JSON)
    // =========================================================================

    /**
     * Non-interactive exec — captures stdout/stderr, returns exit code + output. Each stream is
     * held in bounded memory ({@link CapturedOutput}): past {@link CapturedOutput#KEPT} bytes at
     * either end, the middle is left out, so a guest that prints without end cannot exhaust isx's.
     * It has no time limit: a build's commands run for as long as they need.
     */
    IncusClient.ExecResult execCapture(String instance, List<String> command,
                                       Integer uid, Integer gid, String cwd,
                                       Map<String, String> env) {
        var stdoutBuf = new CapturedOutput();
        var stderrBuf = new CapturedOutput();
        // A command that never attached printed nothing, so a retry writes to the same buffers
        int exitCode = retryOnAttachFailure(null, () -> retryOnNotRunning(() -> execWebSocket(
                postExec(instance, command, uid, gid, cwd, env, false, 0, 0), stdoutBuf, stderrBuf, null)));
        return new IncusClient.ExecResult(exitCode, stdoutBuf.text(), stderrBuf.text(),
                exitCode == -1 ? lastExecFailure() : null);
    }

    /**
     * {@link #execCapture}, bounded in time and size for a command in a guest that may not answer
     * as isx expects: killed and given up on as {@link #execStreamWithin} is, and a failure,
     * thrown as {@link ExecOutputTooLargeException}, once either stream carries more than {@code maxBytes}.
     * Not admitted to {@link #BOUNDED_EXECS}, as the capture it replaces was not: it is one read on
     * the start and shell path, which must not wait behind a fan-out of probes.
     */
    IncusClient.ExecResult execCaptureWithin(String instance, List<String> command,
                                             Integer uid, Integer gid, String cwd, Map<String, String> env,
                                             Duration limit, int maxBytes) {
        var stdout = new ByteArrayOutputStream();
        var stderr = new ByteArrayOutputStream();
        int exitCode = bounded(instance, stdout, stderr, maxBytes,
                (out, err) -> runWithin(instance, command, uid, gid, cwd, env, out, err, limit));
        return new IncusClient.ExecResult(exitCode,
                stdout.toString(StandardCharsets.UTF_8), stderr.toString(StandardCharsets.UTF_8),
                exitCode == -1 ? lastExecFailure() : null);
    }

    /**
     * {@link #execStreamWithin}, handing on at most {@code maxBytes} of each stream and then
     * failing, thrown as {@link ExecOutputTooLargeException}, once the command has ended or been given up on:
     * so a caller's buffer holds no more than that, whatever the guest prints.
     */
    int execStreamWithin(String instance, List<String> command,
                         Integer uid, Integer gid, String cwd, Map<String, String> env,
                         OutputStream stdout, OutputStream stderr, Duration limit, int maxBytes) {
        return bounded(instance, stdout, stderr, maxBytes,
                (out, err) -> execStreamWithin(instance, command, uid, gid, cwd, env, out, err, limit));
    }

    private static int bounded(String instance, OutputStream stdout, OutputStream stderr, int maxBytes,
                               java.util.function.BiFunction<OutputStream, OutputStream, Integer> exec) {
        var out = stdout == null ? null : new BoundedStream(stdout, maxBytes);
        var err = stderr == null ? null : new BoundedStream(stderr, maxBytes);
        int exitCode = exec.apply(out, err);
        if ((out != null && out.passed) || (err != null && err.passed)) {
            throw new ExecOutputTooLargeException("A command isx ran in " + instance + " printed more than " + maxBytes
                    + " bytes, more than isx reads from it");
        }
        return exitCode;
    }

    /**
     * Hands on its first {@code max} bytes and drops the rest, remembering that it did. It never
     * throws for the overflow itself: the stream is written on the websocket's reader thread,
     * where an exception would only end the read and leave the command running.
     */
    private static final class BoundedStream extends OutputStream {
        private final OutputStream to;
        private long room;
        private volatile boolean passed;

        BoundedStream(OutputStream to, int max) {
            this.to = to;
            this.room = max;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public synchronized void write(byte[] b, int off, int len) throws IOException {
            int kept = (int) Math.min(len, room);
            if (kept > 0) to.write(b, off, kept);
            room -= kept;
            if (kept < len) passed = true;
        }

        @Override
        public void flush() throws IOException {
            to.flush();
        }
    }

    /**
     * Non-interactive exec — streams stdout/stderr to provided OutputStreams in real time.
     * Pass null for stdout/stderr to discard that stream. Returns exit code.
     */
    int execStream(String instance, List<String> command,
                   Integer uid, Integer gid, String cwd, Map<String, String> env,
                   OutputStream stdout, OutputStream stderr) {
        return execStream(instance, command, uid, gid, cwd, env, stdout, stderr, false, 0, 0);
    }

    /**
     * {@link #execStream}, killed once {@code limit} has passed and given up on
     * {@link #KILL_GRACE_SECONDS} later (throwing {@link ExecTimeLimitException}) whether or not the kill
     * ended it: for a command in a guest the caller cannot trust to answer -- a login profile
     * that never returns -- which must not hold the caller, or a host thread, past that.
     */
    int execStreamWithin(String instance, List<String> command,
                         Integer uid, Integer gid, String cwd, Map<String, String> env,
                         OutputStream stdout, OutputStream stderr, Duration limit) {
        admitExec(instance);
        try {
            // Once admitted, so the wait for a slot is not taken from the command
            return runWithin(instance, command, uid, gid, cwd, env, stdout, stderr, limit);
        } finally {
            BOUNDED_EXECS.release();
        }
    }

    /** {@link #execStreamWithin} without its admission. */
    private int runWithin(String instance, List<String> command,
                          Integer uid, Integer gid, String cwd, Map<String, String> env,
                          OutputStream stdout, OutputStream stderr, Duration limit) {
        return runWithin(instance, command, uid, gid, cwd, env, null, stdout, stderr, limit);
    }

    /** {@link #runWithin}, forwarding {@code stdin} to the command when it is not null. */
    private int runWithin(String instance, List<String> command,
                          Integer uid, Integer gid, String cwd, Map<String, String> env,
                          InputStream stdin, OutputStream stdout, OutputStream stderr, Duration limit) {
        // Once, so a retry does not extend it
        long deadline = System.nanoTime() + limit.toNanos();
        return retryOnAttachFailure(stdin, () -> System.nanoTime() - deadline < 0, () -> retryOnNotRunning(() -> {
            var watcher = operations();
            var exec = postExec(instance, command, uid, gid, cwd, env, false, 0, 0);
            // Registered before its sockets open: the command starts only once they have
            try (var end = watcher != null ? watcher.register(exec.opId()) : null) {
                return execWebSocket(exec, stdout, stderr, stdin, deadline, end);
            }
        }));
    }

    /**
     * The exec behind every {@link GuestExec} that no older entry point runs: {@code stdin}
     * forwarded when it is not null, killed and given up on at {@code limit} as {@link #runWithin}
     * is when it is not null, and a failure once either stream carries more than {@code maxBytes}
     * when that is positive. Not admitted to {@link #BOUNDED_EXECS}: only probes are.
     */
    int execGuest(String instance, List<String> command, Integer uid, Integer gid, String cwd,
                  Map<String, String> env, InputStream stdin, OutputStream stdout, OutputStream stderr,
                  Duration limit, int maxBytes) {
        java.util.function.BiFunction<OutputStream, OutputStream, Integer> run = limit != null
                ? (out, err) -> runWithin(instance, command, uid, gid, cwd, env, stdin, out, err, limit)
                : (out, err) -> retryOnAttachFailure(stdin, () -> retryOnNotRunning(() -> execWebSocket(
                        postExec(instance, command, uid, gid, cwd, env, false, 0, 0), out, err, stdin)));
        return maxBytes > 0 ? bounded(instance, stdout, stderr, maxBytes, run) : run.apply(stdout, stderr);
    }

    /**
     * The bounded execs this process may run at once, each with every connection it holds within
     * the transport's cap (#2527). Only bounded execs are admitted, and every step a slot is held
     * through is bounded: the post and the websocket handshakes by the transport's timeout,
     * {@code retryOnNotRunning}'s sleeps by its count, the command by its limit and the kill grace
     * after it. So a wait for a slot is bounded too. The fan-outs that outnumber the slots run
     * probes ({@link IncusClient#execProbe}: the overview, {@code isx mcp}'s {@code probeElsewhere}
     * and its poll of task states, and {@code TaskJoin}), and only they wait here. FIFO, so no read waits behind every later one.
     */
    static final java.util.concurrent.Semaphore BOUNDED_EXECS =
            new java.util.concurrent.Semaphore(UnixSocketTransport.CONCURRENT_EXECS, true);

    // How long this thread has waited for a slot, in total, so a caller that times an exec can
    // leave the queue out (#2527).
    private static final ThreadLocal<long[]> ADMISSION_WAIT = ThreadLocal.withInitial(() -> new long[1]);

    /** Nanoseconds this thread has spent waiting for a bounded exec's slot, ever. */
    static long admissionWaitNanos() { return ADMISSION_WAIT.get()[0]; }

    private static void admitExec(String instance) {
        long start = System.nanoTime();
        try {
            // Never the untimed tryAcquire() first: it takes a free slot ahead of those queued, even
            // on a fair semaphore, where acquire() keeps FIFO.
            BOUNDED_EXECS.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IncusException("interrupted waiting to run a command in " + instance);
        } finally {
            ADMISSION_WAIT.get()[0] += System.nanoTime() - start;
        }
    }

    /**
     * Non-interactive exec with optional PTY. When {@code pty} is false, stdout and stderr
     * are streamed separately. When true, a pseudo-terminal is allocated (so isatty() returns
     * true inside the container) and output is muxed into {@code stdout}; {@code stderr} is
     * ignored. The host terminal is not switched to raw mode and stdin is not forwarded.
     */
    int execStream(String instance, List<String> command,
                   Integer uid, Integer gid, String cwd, Map<String, String> env,
                   OutputStream stdout, OutputStream stderr,
                   boolean pty, int width, int height) {
        // No stdin is forwarded, so a command that never attached can be run again
        return retryOnAttachFailure(null, () -> retryOnNotRunning(() -> {
            var exec = postExec(instance, command, uid, gid, cwd, env, pty, width, height);
            if (!pty) {
                return execWebSocket(exec, stdout, stderr, null);
            }
            var outDst = stdout != null ? stdout : OutputStream.nullOutputStream();
            Thread dataThread = null;
            Thread teardown = null;
            try (var controlWs = transport.openWebSocket(wsUrl(exec, "control"));
                 var dataWs    = transport.openWebSocket(wsUrl(exec, "0"))) {

                var keepalive = startKeepalive(controlWs);
                var dataAlive = startKeepalive(dataWs);

                var lastData = new java.util.concurrent.atomic.AtomicLong(drainClock.nanoTime());
                var reader = Thread.ofVirtual().start(() -> wsWriteTo(dataWs, outDst, lastData));
                dataThread = reader;

                try {
                    assertAllFdsConnected(exec.fds, PTY_FDS);

                    // Completion for an INTERACTIVE op cannot be taken from waitForExecOp the way the
                    // non-interactive execWebSocket does: the daemon does not finalize an interactive
                    // operation until the fd "0" websocket is torn down, and over a lossy vsock tunnel
                    // (vfkit's was one) the daemon's fd "0" close frame is not reliably delivered. Gating the teardown on
                    // op-finalization (as execWebSocket does) therefore deadlocks — the client waits
                    // for the op to finish while the daemon waits for the client to close fd "0".
                    //
                    // So a watcher thread detects process exit from the control fd closing (the daemon
                    // closes control when the process exits — the same signal execPty relies on), then
                    // drains and force-closes fd "0" locally so the daemon can finalize. The main
                    // thread meanwhile blocks in waitForExecOp, which returns the authoritative exit
                    // code once the daemon finalizes. Keeping waitForExecOp on the main thread
                    // preserves its MAX_EXEC_WAIT_SECONDS ceiling as a hard backstop: if the control
                    // close is itself lost, the watcher parks in drainQuietly but the main thread
                    // still gives up after the ceiling (returning -1 with a warning) rather than
                    // hanging forever.
                    teardown = Thread.ofVirtual().start(() -> {
                        drainQuietly(controlWs);          // blocks until the daemon closes control (process exited)
                        dataAlive.stop();
                        awaitDrain(lastData, new DataReader(reader, dataWs));
                        dataWs.close();                   // force-close fd "0" so the daemon can finalize the op
                        joinQuietly(reader);
                    });

                    return waitForExecOp(exec, 0, null, null);
                } finally {
                    keepalive.stop();
                    dataAlive.stop();
                }
            } catch (IOException e) {
                throw new IncusException("Failed to open exec WebSocket", e);
            } finally {
                // Both WebSockets are closed now so teardown and dataThread unblock promptly; join
                // before returning so no background write can touch stdout after execStream returns.
                joinQuietly(teardown, dataThread);
            }
        }));
    }

    static final long WS_PING_INTERVAL_MS = 15_000;
    /** As {@link #EVENTS_SILENCE_LIMIT_MS}: silence past three answered pings means the link is gone. */
    static final long EXEC_SILENCE_LIMIT_MS = 50_000;

    /** Erase the visible display and move the cursor home (never 3J, which wipes scrollback). */
    static final byte[] CLEAR_SCREEN = "\033[2J\033[H".getBytes(StandardCharsets.US_ASCII); // raw ANSI: clears the terminal before an action takes it

    /** Whether the host's {@code TERM} understands CSI screen clear: anything other than {@code dumb}. */
    static boolean canClearScreen(String term) {
        return term != null && !term.isEmpty() && !"dumb".equals(term);
    }

    /**
     * Interactive PTY exec — bridges System.in/out to the container PTY.
     * Sets the local terminal to raw mode for the duration.
     * Returns true if the session ended due to a connection loss (for reconnect logic): a silent
     * link, or a control socket that ended, cleanly or not, while the command had not finished.
     */
    boolean execPty(String instance, List<String> command,
                    Integer uid, Integer gid, String cwd, Map<String, String> env,
                    int width, int height) {
        return execPty(instance, command, uid, gid, cwd, env, width, height, null, false);
    }

    boolean execPty(String instance, List<String> command,
                    Integer uid, Integer gid, String cwd, Map<String, String> env,
                    int width, int height, ShellStatusBar statusBar) {
        return execPty(instance, command, uid, gid, cwd, env, width, height, statusBar, false);
    }

    boolean execPty(String instance, List<String> command,
                    Integer uid, Integer gid, String cwd, Map<String, String> env,
                    int width, int height, ShellStatusBar statusBar, boolean clearScreen) {
        // Open a dedicated fd for stdin reading so we can close it to
        // cleanly stop the stdinThread when the PTY session ends.
        // Using System.in would leave the thread blocked on read()
        // after the session — it then races with the TUI's input
        // reader and eats the first keypress.
        // Opened before the exec is posted: without a controlling terminal there is no session to
        // start, and failing later would read as a lost connection and be retried (#1027).
        java.nio.channels.FileChannel stdinChannel;
        try {
            stdinChannel = java.nio.channels.FileChannel.open(
                    Path.of("/dev/tty"), java.nio.file.StandardOpenOption.READ);
        } catch (IOException e) {
            // No cause: an I/O failure in the chain is what the reconnect loop retries.
            throw new NoTerminalForShellException(instance);
        }
        try {
            return execPty(instance, command, uid, gid, cwd, env, width, height, statusBar,
                    clearScreen, stdinChannel, TerminalStreams.out(), System.getenv("TERM"));
        } finally {
            try { stdinChannel.close(); } catch (IOException ignored) {}
        }
    }

    /** Test seam: the session's terminal input is {@code stdinChannel}, not {@code /dev/tty}. */
    boolean execPty(String instance, List<String> command,
                    Integer uid, Integer gid, String cwd, Map<String, String> env,
                    int width, int height, ShellStatusBar statusBar,
                    java.nio.channels.FileChannel stdinChannel) {
        return execPty(instance, command, uid, gid, cwd, env, width, height, statusBar,
                false, stdinChannel, TerminalStreams.out(), System.getenv("TERM"));
    }

    /** Test seam with explicit screen-clear, output stream and host {@code TERM}. */
    boolean execPty(String instance, List<String> command,
                    Integer uid, Integer gid, String cwd, Map<String, String> env,
                    int width, int height, ShellStatusBar statusBar, boolean clearScreen,
                    java.nio.channels.FileChannel stdinChannel, OutputStream stdout, String term) {
        var effectiveHeight = statusBar != null ? statusBar.effectiveHeight(height) : height;
        var exec = postExec(instance, command, uid, gid, cwd, env, true, width, effectiveHeight);

        // Interactive PTY uses two WebSockets:
        //   fd "0" — muxed stdin+stdout
        //   "control" — REQUIRED by wait-for-websocket; Incus closes it when the process exits.
        //
        // When control closes (process exited), the watcher below closes fd "0" to end the session.
        // A control that ended cleanly is then checked against the operation (commandFinished):
        // a connection cut on its way ends control the same way. That is one bounded /wait, never
        // waitForExecOp, whose ceiling is hours.
        // When fd "0" ends first, control gets a grace window to end too, then isx closes it and
        // asks the operation the same way.
        var controlLostConnection = new java.util.concurrent.atomic.AtomicBoolean(false);
        var controlFailed = new java.util.concurrent.atomic.AtomicBoolean(false);
        var controlClosedByUs = new java.util.concurrent.atomic.AtomicBoolean(false);

        // Before either socket is opened, so a refusal here leaves no connection behind
        assertAllFdsConnected(exec.fds, PTY_FDS);

        // Open control and fd "0" concurrently so PTY startup pays one WebSocket handshake RTT, not two.
        IncusTransport.WsConnection controlWs;
        IncusTransport.WsConnection dataWs;
        var dataHolder = new IncusTransport.WsConnection[1];
        // Any failure, unchecked included, is kept as the cause rather than left to the
        // thread's default handler, which would print it to raw stderr
        var dataErr = new Exception[1];
        var dataOpen = Thread.ofVirtual().start(() -> {
            try {
                dataHolder[0] = transport.openWebSocket(wsUrl(exec, "0"));
            } catch (IOException | RuntimeException e) {
                dataErr[0] = e;
            }
        });
        try {
            controlWs = transport.openWebSocket(wsUrl(exec, "control"));
        } catch (IOException e) {
            joinQuietly(dataOpen);
            if (dataHolder[0] != null) dataHolder[0].close();
            throw new IncusException("Failed to open control WebSocket", e);
        } catch (RuntimeException | Error e) {
            joinQuietly(dataOpen);
            if (dataHolder[0] != null) dataHolder[0].close();
            throw e;
        }
        joinQuietly(dataOpen);
        if (dataErr[0] != null || dataHolder[0] == null) {
            controlWs.close();
            throw new IncusException("PTY exec failed", dataErr[0]);
        }
        dataWs = dataHolder[0];

        Thread controlThread = null;
        try {
            var control = Thread.ofVirtual().start(() -> {
                // Incus never times out an interactive exec, so a link that goes silent with isx
                // still running (a half-open vsock tunnel or TCP link) would hold the session, and
                // the guest's shell, forever (#1996). Our pings draw PONGs, so silence means the
                // link is gone: close it, which ends the session as a lost connection, and the
                // shell reconnects. Only control is watched: its reader blocks on nothing else,
                // while fd "0"'s waits on the terminal.
                var keepalive = new Keepalive(controlWs, pingIntervalMs, shellSilenceLimitMs, () -> {
                    controlLostConnection.set(true);
                    controlWs.close();
                });
                try {
                    while (controlWs.readPayload() != null) {}
                } catch (IOException e) {
                    // Not by itself a cut: an exit whose close finds a ping unread is a connection
                    // reset on Linux (#3741). commandFinished tells the two apart.
                    if (!controlClosedByUs.get()) controlFailed.set(true);
                } finally {
                    keepalive.stop();
                }
            });
            controlThread = control;

            try (var ws = dataWs) {
                // Leaving through the bar's menu closes isx's side, as a closed terminal does:
                // Incus then ends the command, and a zmx or tmux session it was in stays.
                if (statusBar != null) statusBar.onLeave(ws::close);
                // Watcher: closes fd "0" when control closes.
                Thread.ofVirtual().start(() -> {
                    joinQuietly(control);
                    ws.close();
                });

                // Keepalive: periodic pings to prevent idle connection timeout.
                var keepalive = startKeepalive(ws);

                // Terminal resize: react immediately to SIGWINCH instead of forking stty size at 2 Hz.
                // Falls back to 500 ms polling only if SIGWINCH cannot be registered.
                var winch = new java.util.concurrent.Semaphore(0);
                sun.misc.Signal winchSignal = null;
                sun.misc.SignalHandler prevWinchHandler = null;
                try {
                    winchSignal = new sun.misc.Signal("WINCH");
                    prevWinchHandler = sun.misc.Signal.handle(winchSignal, sig -> winch.release());
                } catch (IllegalArgumentException ignored) {
                    winchSignal = null;
                }
                final boolean useWinch = winchSignal != null;
                // A resize between the caller's size read and the handler's registration sent no
                // signal here: check the size once at the start
                if (useWinch) winch.release();
                var resizeThread = Thread.ofVirtual().start(() -> {
                    var lastWidth = width;
                    var lastHeight = height;
                    try {
                        while (!Thread.currentThread().isInterrupted()) {
                            if (useWinch) {
                                winch.acquire();
                                winch.drainPermits();
                            } else {
                                Thread.sleep(500);
                            }
                            var size = terminalSize();
                            if (size[0] != lastWidth || size[1] != lastHeight) {
                                lastWidth = size[0];
                                lastHeight = size[1];
                                var reportedHeight = lastHeight;
                                if (statusBar != null) {
                                    reportedHeight = statusBar.effectiveHeight(lastHeight);
                                    statusBar.resize(lastWidth, lastHeight);
                                }
                                try {
                                    controlWs.sendText(windowResizeMessage(lastWidth, reportedHeight));
                                } catch (IOException ignored) { break; }
                            }
                        }
                    } catch (InterruptedException ignored) {}
                });

                var f12Parser = inputParserFor(statusBar);
                var stdinThread = Thread.ofPlatform().daemon().start(() -> {
                    try {
                        var buf = java.nio.ByteBuffer.allocate(STDIN_CHUNK); // a paste or a pipe, too
                        while (stdinChannel.read(buf) != -1) {
                            buf.flip();
                            if (f12Parser != null) {
                                relayInput(buf.array(), buf.remaining(), f12Parser, statusBar, ws);
                            } else {
                                ws.sendData(buf.array(), 0, buf.remaining());
                            }
                            buf.clear();
                        }
                    } catch (IOException ignored) {}
                });
                var savedTerminal = readTerminalSettings();
                var terminalHook = new Thread(() -> {
                    if (statusBar != null) statusBar.cleanup();
                    restoreTerminal(savedTerminal);
                });
                Runtime.getRuntime().addShutdownHook(terminalHook);
                setRawTerminal(savedTerminal);
                if (statusBar != null) {
                    statusBar.setup(width, height, clearScreen);
                } else if (clearScreen && canClearScreen(term)) {
                    try {
                        // What the branch printed goes to the scrollback first (#3319)
                        stdout.write(ShellStatusBar.scrollAway(height));
                        stdout.write(CLEAR_SCREEN);
                        stdout.flush();
                    } catch (IOException ignored) {}
                }
                Thread replyThread = null;
                try {
                    // Main: WebSocket → the terminal's stdout (exits when watcher closes the connection).
                    if (statusBar != null) {
                        // Whole frames: the bar repaints after each write, and a frame streamed
                        // in pieces would repaint it once per piece.
                        // Answers to the guest's size queries go out from their own thread, in
                        // order: a send blocked by a guest that is not reading its input must not
                        // stop this loop reading the output that guest is writing. The queue is
                        // bounded, and an answer that does not fit is dropped, so a guest that
                        // floods queries without reading cannot grow this process's memory.
                        var replies = new java.util.concurrent.ArrayBlockingQueue<byte[]>(16);
                        replyThread = Thread.ofVirtual().start(() -> {
                            try {
                                while (true) {
                                    byte[] answer = replies.take();
                                    ws.sendData(answer, 0, answer.length);
                                }
                            } catch (InterruptedException | IOException ignored) {}
                        });
                        ShellStatusBar.TerminalReply reply = replies::offer;
                        byte[] payload;
                        while ((payload = ws.readPayload()) != null) {
                            statusBar.writeOutput(payload, 0, payload.length, reply);
                        }
                    } else {
                        // Flushed every frame: unread bytes may be only a PING or part of a
                        // header, and the next read would then hold this frame's output back.
                        while (ws.readPayloadTo(stdout)) {
                            stdout.flush();
                        }
                    }
                } catch (IOException ignored) {
                    // Connection closed by watcher — normal PTY session end.
                } finally {
                    // Interrupting a platform thread blocked in FileChannel.read
                    // closes the channel and aborts the read (InterruptibleChannel contract).
                    if (replyThread != null) replyThread.interrupt();
                    stdinThread.interrupt();
                    try { stdinThread.join(500); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                    keepalive.stop();
                    resizeThread.interrupt();
                    if (winchSignal != null && prevWinchHandler != null) {
                        try { sun.misc.Signal.handle(winchSignal, prevWinchHandler); } catch (IllegalArgumentException ignored) {}
                    }
                    if (statusBar != null) {
                        statusBar.cleanup();
                    }
                    restoreTerminal(savedTerminal);
                    try { Runtime.getRuntime().removeShutdownHook(terminalHook); } catch (IllegalStateException ignored) {}
                }
            }
            // An exit can end fd "0" a moment before control, so control gets a grace window. One
            // still open after it is closed by isx, which is neither an exit nor a cut: the
            // operation below says which, so a dropped fd "0" cannot hold the session forever.
            // Not after the person left: control is isx's to close then, at once.
            try {
                if (!leftThroughMenu(statusBar)) controlThread.join(ptyControlEndGraceMs);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        } finally {
            controlClosedByUs.set(true);
            controlWs.close();
            joinQuietly(controlThread);
        }

        // The person ended it: no lost connection, whatever the sockets say, and nothing to wait for
        if (leftThroughMenu(statusBar)) return false;
        if (controlLostConnection.get()) return true;
        // Interrupted, isx is leaving: the /wait would fail at once and read as a cut, and the
        // reconnect loop would announce a reconnect it then does not make.
        return !Thread.currentThread().isInterrupted() && !commandFinished(exec, controlFailed.get());
    }

    private static boolean leftThroughMenu(ShellStatusBar statusBar) {
        return statusBar != null && statusBar.left();
    }

    /** How long a shell whose control socket ended waits for Incus to report its command finished. */
    static final int SHELL_END_WAIT_SECONDS = 5;

    /** What a command killed by SIGKILL returns: 128 and the signal. */
    private static final int KILLED_EXIT = 137;

    /**
     * Whether the command of an interactive exec whose control socket ended has finished.
     * Incus closes control when the command exits, with no close frame, and a connection cut on its
     * way ends the same way: a restarted daemon, VM or launcher (#2851). Either can read as an end
     * of stream or as a connection reset (#3741). So the operation says which.
     * It is finished once fd "0" is closed, which the session has done by now. An operation that
     * does not answer, is gone, or still runs after {@link #SHELL_END_WAIT_SECONDS} was cut, and the
     * shell reconnects; one gone with its instance stopped or deleted is no lost connection.
     * With {@code controlFailed}, control ended in an I/O error, and a command killed by SIGKILL
     * was cut too: Incus kills it when it loses control. After an end of stream that exit is the
     * shell's own, which can be 137 as well.
     */
    private boolean commandFinished(ExecOp exec, boolean controlFailed) {
        try {
            var resp = requestWithTimeout("GET", exec.opPath + "/wait?timeout=" + SHELL_END_WAIT_SECONDS,
                    null, SHELL_END_WAIT_SECONDS + 2);
            if (resp.statusCode() == 404) return instanceStoppedOrGone(exec.instance, true);
            if (!resp.isSuccess()) return false;
            var operation = resp.body().getField("metadata");
            if (controlFailed && operation.getField("metadata").getField("return").asInt(0) == KILLED_EXIT) return false;
            return !isUnfinished(operation.pathText("status", ""));
        } catch (IncusException e) {
            return false;
        }
    }

    // ---- WebSocket helpers ----

    private static final int EXEC_RETRY_MAX = 5;
    private static final long EXEC_RETRY_DELAY_MS = 200;

    private <T> T retryOnNotRunning(java.util.function.Supplier<T> action) {
        for (int attempt = 0; ; attempt++) {
            try {
                return action.get();
            } catch (IncusException e) {
                if (attempt < EXEC_RETRY_MAX && isTransientExecError(e)) {
                    try { Thread.sleep(EXEC_RETRY_DELAY_MS); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                    continue;
                }
                throw e;
            }
        }
    }

    /**
     * Incus's reasons for ending an exec's operation when it could not attach the command to the
     * instance (#3414): {@code Timed out attaching to the instance} (Incus 7.8 and later, when the
     * attach stalls for 30 s) and {@code Failed to retrieve PID of executing child process} (every
     * version, when forkexec ends without reporting a PID). liblxc stalls so now and then, likelier
     * on a busy host just after a start, and the next exec attaches. The command did not run, but for
     * a narrow window before 7.8 (design/host-processes.md).
     */
    private static final List<String> ATTACH_FAILURES = List.of(
            // A message added here goes in GUEST_EXEC_NO_ATTACH of .github/scripts/guest-exec.sh too,
            // for the execs CI's scripts run (#3851)
            "Timed out attaching to the instance", "Failed to retrieve PID of executing child process");

    /** How many more times an exec that failed to attach is run. */
    static final int ATTACH_RETRIES = 2;
    private static final long ATTACH_RETRY_DELAY_MS = 250;

    private static int retryOnAttachFailure(InputStream stdin, java.util.function.IntSupplier exec) {
        return retryOnAttachFailure(stdin, () -> true, exec);
    }

    /**
     * {@code exec}, run again up to {@link #ATTACH_RETRIES} times while it ends with no exit code
     * because Incus could not attach it ({@link #ATTACH_FAILURES}) and {@code mayRetry} holds. The
     * command never ran, so running it again is safe for any command, but only with no {@code stdin}:
     * the forwarder may have read some of it into the exec that failed.
     */
    private static int retryOnAttachFailure(InputStream stdin, java.util.function.BooleanSupplier mayRetry,
                                            java.util.function.IntSupplier exec) {
        for (int attempt = 0; ; attempt++) {
            int exit = exec.getAsInt();
            if (exit != -1 || stdin != null || attempt >= ATTACH_RETRIES || !attachFailed() || !mayRetry.getAsBoolean()) {
                return exit;
            }
            try {
                Thread.sleep(ATTACH_RETRY_DELAY_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return exit;
            }
        }
    }

    /** Whether this thread's last exec has no exit code because Incus could not attach it. */
    private static boolean attachFailed() {
        var failure = LAST_EXEC_FAILURE.get();
        return failure != null && ATTACH_FAILURES.stream().anyMatch(reason -> failure.contains("Incus said: " + reason));
    }

    private static boolean isTransientExecError(IncusException e) {
        var msg = e.getMessage();
        return msg != null && msg.contains("Instance is not running");
    }

    // The incus CLI injects these defaults into every exec'd process.
    // The REST API does not — we must provide them explicitly.
    private static final Map<String, String> DEFAULT_EXEC_ENV = Map.of(
            "PATH", "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
            "TERM", "xterm-256color"
    );

    Map<String, Object> buildExecBody(List<String> command,
                                              Integer uid, Integer gid, String cwd,
                                              Map<String, String> env,
                                              boolean interactive, int width, int height) {
        var mergedEnv = new LinkedHashMap<>(DEFAULT_EXEC_ENV);
        if (env != null) mergedEnv.putAll(env);
        var body = new LinkedHashMap<String, Object>();
        body.put("command", command);
        body.put("environment", mergedEnv);
        body.put("wait-for-websocket", true);
        body.put("interactive", interactive);
        body.put("record-output", false);
        if (uid != null) body.put("user", uid);
        if (gid != null) body.put("group", gid);
        if (cwd != null) body.put("cwd", cwd);
        if (interactive) {
            body.put("width", width > 0 ? width : 80);
            body.put("height", height > 0 ? height : 24);
        }
        return body;
    }

    /**
     * A posted exec, with when its post went out and how long its thread had by then waited for
     * connections in all, so a lost operation can say how much of its time went to that wait, the
     * post's own included.
     */
    private record ExecOp(String instance, String opPath, JqValue fds, long postedAt, long permitWaitAtPost) {
        String opId() { return opPath.substring(opPath.lastIndexOf('/') + 1); }
    }

    private ExecOp postExec(String instance, List<String> command,
                            Integer uid, Integer gid, String cwd, Map<String, String> env,
                            boolean interactive, int width, int height) {
        // A new exec: a post or socket that fails must not leave the last one's reason behind
        LAST_EXEC_FAILURE.remove();
        withoutGnuTar.remove(instance);
        long postedAt = System.nanoTime();
        long permitWaitAtPost = UnixSocketTransport.permitWaitNanos();
        // Sent once more if the answer was lost: with wait-for-websocket Incus starts the command only
        // when its sockets connect, and without the answer nobody has their secrets.
        var postResp = requestReplayable("POST", "/1.0/instances/" + instance + "/exec",
                buildExecBody(command, uid, gid, cwd, env, interactive, width, height));
        if (!postResp.isAsync()) throw new IncusException(
                "exec POST failed (" + postResp.statusCode() + "): " +
                postResp.body().pathText("error", ""));
        var opMeta = postResp.body().getField("metadata");
        return new ExecOp(instance,
                "/1.0/operations/" + opMeta.pathText("id", ""),
                opMeta.getField("metadata").getField("fds"),
                postedAt, permitWaitAtPost);
    }

    /**
     * Unified non-interactive exec over WebSockets, used for capture, streaming and
     * bidirectional (git) exec — the destination streams just differ.
     *
     * Streams stdout/stderr to the provided sinks in real time. Crucially, process
     * completion is detected via the operation /wait endpoint (a normal HTTP request
     * backed by the daemon's operation state machine) — NOT via WebSocket close frames,
     * which the macOS vsock tunnel may never deliver. Once the operation completes we
     * give the data sockets a brief grace window to drain, then force-close them so the
     * reader threads always unblock. This makes the termination signal independent of
     * the (unreliable) close-frame propagation that every prior iteration depended on.
     *
     * @param stdin null → stdin is closed immediately; non-null → forwarded to the container.
     */
    private int execWebSocket(ExecOp exec, OutputStream stdout, OutputStream stderr, InputStream stdin) {
        return execWebSocket(exec, stdout, stderr, stdin, 0, null);
    }

    /**
     * {@link #execWebSocket}, killing the process at {@code deadline} ({@link System#nanoTime}; 0 for
     * none), its end told by {@code end} when it is not null.
     */
    private int execWebSocket(ExecOp exec, OutputStream stdout, OutputStream stderr, InputStream stdin,
                              long deadline, OperationWatcher.Waiter end) {
        var outDst = stdout != null ? stdout : OutputStream.nullOutputStream();
        var errDst = stderr != null ? stderr : OutputStream.nullOutputStream();
        Thread stdinThread = null;
        Thread stdinDrain = null;
        Thread controlDrain = null;
        Thread stdoutThread = null;
        Thread stderrThread = null;
        try {
            // Opened at once (#2626): over the macOS tunnel each handshake is a vsock connect, and the
            // command waits for all of them, stdin included. So any failed handshake fails the exec here,
            // before any input is read. A stdin nothing is sent to comes back closed already.
            var sockets = openExecSockets(exec, stdin == null);
            try (var controlWs = sockets[0];
                 var stdoutWs  = sockets[1];
                 var stderrWs  = sockets[2];
                 var stdinWs   = sockets[3]) {

                // Control fd is connected only to satisfy wait-for-websocket and kept alive
                // with pings; it is no longer used as the termination signal.
                // Keepalive pings on EVERY fd, not just control: each exec fd is a separate
                // vsock connection (a separate forwarder child in the VM), so an inactivity
                // reaper in the forwarder would otherwise collect the stdout/stderr connections
                // of a long, quiet command and truncate it. Pings keep every live connection
                // visibly alive so only genuinely-dead ones can be reaped. Stdin too: it carries no
                // output back, so a session nobody types into is quiet on it in both directions.
                var keepalive    = startKeepalive(controlWs);
                var stdoutAlive  = startKeepalive(stdoutWs);
                var stderrAlive  = startKeepalive(stderrWs);
                var stdinAlive   = stdin != null ? startKeepalive(stdinWs) : null;
                try {
                    if (stdin != null) {
                        // Take the pongs the pings draw, which would otherwise pile up unread in the socket.
                        stdinDrain = Thread.ofVirtual().start(() -> drainQuietly(stdinWs));
                        stdinThread = Thread.ofVirtual().start(() -> wsForward(stdinWs, stdin));
                    }
                    controlDrain = Thread.ofVirtual().start(() -> drainQuietly(controlWs));

                    // Timestamp of the last byte received on either data fd, for the adaptive drain.
                    var lastData = new java.util.concurrent.atomic.AtomicLong(drainClock.nanoTime());
                    stdoutThread = Thread.ofVirtual().start(() -> wsWriteTo(stdoutWs, outDst, lastData));
                    // A discarded stderr's data does not hold stdout's drain open (drainThenClose)
                    stderrThread = stderr == null
                            ? Thread.ofVirtual().start(() -> drainQuietly(stderrWs))
                            : Thread.ofVirtual().start(() -> wsWriteTo(stderrWs, errDst, lastData));

                    assertAllFdsConnected(exec.fds, NON_INTERACTIVE_FDS);

                    // Authoritative completion + exit code (HTTP, reliable over vsock).
                    int exitCode = waitForExecOp(exec, deadline, controlWs, end);

                    // Process has exited: stop pinging the data fds, drain, then force-close so the
                    // reader threads unblock even if no close frame arrives.
                    stdoutAlive.stop();
                    stderrAlive.stop();
                    drainThenClose(lastData, stdoutThread, stderrThread, stdoutWs, stderrWs, stderr == null);

                    keepalive.stop();
                    controlWs.close();
                    joinQuietly(controlDrain);

                    if (stdinThread != null) {
                        // In the git pack protocol the caller closes stdin before we reach here;
                        // otherwise abandon the (uninterruptible) System.in read after 2 s.
                        try { stdinThread.join(2000); } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }
                    return exitCode;
                } finally {
                    if (stdinAlive != null) stdinAlive.stop();
                    stdoutAlive.stop();
                    stderrAlive.stop();
                    keepalive.stop();
                }
            }
        } finally {
            // All WebSockets are closed now so reader threads unblock promptly; join before
            // returning so no background write can touch stdout/stderr after execWebSocket throws.
            joinReaders(stdoutThread, stderrThread);
            joinQuietly(controlDrain, stdinDrain);
        }
    }

    /**
     * Open an exec's control, stdout, stderr and stdin sockets at once, in that order; with
     * {@code closeStdin}, stdin's is closed as soon as it is open. If any of them fails, the others
     * are closed once their handshakes end, so no connection outlives the failure.
     */
    private IncusTransport.WsConnection[] openExecSockets(ExecOp exec, boolean closeStdin) {
        var fds = List.of("control", "1", "2", "0");
        var opened = new ArrayList<java.util.concurrent.Future<IncusTransport.WsConnection>>();
        try (var handshakes = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            for (var fd : fds) {
                opened.add(handshakes.submit(() -> {
                    var ws = transport.openWebSocket(wsUrl(exec, fd));
                    if (closeStdin && fd.equals("0")) closeAtOnce(ws);
                    return ws;
                }));
            }
        } // waits for every handshake
        var sockets = new IncusTransport.WsConnection[fds.size()];
        Throwable failed = null;
        for (int i = 0; i < sockets.length; i++) {
            try {
                sockets[i] = opened.get(i).get();
            } catch (java.util.concurrent.ExecutionException e) {
                if (failed == null) failed = e.getCause();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                if (failed == null) failed = e;
            }
        }
        if (failed == null) return sockets;
        for (var socket : sockets) if (socket != null) socket.close();
        if (failed instanceof RuntimeException runtime) throw runtime;
        throw new IncusException("Failed to open exec WebSocket", failed);
    }

    private String wsUrl(ExecOp exec, String fd) {
        return exec.opPath + "/websocket?secret=" + exec.fds.pathText(fd, "");
    }

    /** Start pinging the socket until {@link Keepalive#stop} (idle-timeout guard). */
    private Keepalive startKeepalive(IncusTransport.WsConnection ws) {
        return new Keepalive(ws, pingIntervalMs);
    }

    /**
     * Pings a socket on a scheduled timer until stopped. Stopping never interrupts any thread:
     * an interrupt that lands during a channel write closes the socket
     * ({@code ClosedByInterruptException}), discarding output still unread in it. Nor does it
     * wait for a ping in flight, which can be stuck behind a stalled write on the same socket;
     * the socket itself drops a ping that would follow its close frame. Short-lived execs that
     * finish before the first interval spawn no virtual thread at all; when a tick does fire,
     * the socket write runs on a virtual thread so a stalled socket never delays other timers.
     */
    static final class Keepalive {
        private final IncusTransport.WsConnection ws;
        private final long intervalMs;
        private final long silenceLimitMs;
        private final Runnable onSilence;
        private final Runnable onEnded;
        private boolean stopped; // guarded by this
        private java.util.concurrent.ScheduledFuture<?> pending; // guarded by this

        Keepalive(IncusTransport.WsConnection ws, long intervalMs) {
            this(ws, intervalMs, Long.MAX_VALUE, () -> {}, () -> {});
        }

        /**
         * Also watch for silence: once nothing has arrived for {@code silenceLimitMs}, not even a
         * PONG to an earlier ping, stop pinging and run {@code onSilence}. Only for a socket whose
         * reader never blocks on anything but the socket, or a stalled reader reads as a dead link.
         */
        Keepalive(IncusTransport.WsConnection ws, long intervalMs, long silenceLimitMs, Runnable onSilence) {
            this(ws, intervalMs, silenceLimitMs, onSilence, () -> {});
        }

        /**
         * Also run {@code onEnded}, once, when the pings end other than by {@link #stop}: on
         * silence (after {@code onSilence}), a failed ping, or any failure to start or schedule one.
         * It may run on the shared timer's thread or in this constructor, so it must not block.
         */
        Keepalive(IncusTransport.WsConnection ws, long intervalMs, long silenceLimitMs,
                  Runnable onSilence, Runnable onEnded) {
            this.ws = ws;
            this.intervalMs = intervalMs;
            this.silenceLimitMs = silenceLimitMs;
            this.onSilence = onSilence;
            this.onEnded = onEnded;
            endUnless(this::scheduleNext);
        }

        /** Run a step that says whether the pings go on; when they do not, or it throws, they have ended. */
        private void endUnless(java.util.function.BooleanSupplier step) {
            boolean goesOn = false;
            try {
                goesOn = step.getAsBoolean();
            } finally {
                if (!goesOn) endedByItself();
            }
        }

        private void endedByItself() {
            synchronized (this) {
                if (stopped) return;
                stopped = true;
            }
            onEnded.run();
        }

        private synchronized boolean scheduleNext() {
            if (stopped) return false;
            pending = TransportTimer.shared().schedule(
                    this::onTimer, intervalMs, java.util.concurrent.TimeUnit.MILLISECONDS);
            return true;
        }

        private void onTimer() {
            synchronized (this) {
                if (stopped) return;
                pending = null;
            }
            endUnless(() -> {
                Thread.ofVirtual().start(() -> endUnless(this::ping));
                return true;
            });
        }

        private boolean ping() {
            synchronized (this) {
                if (stopped) return false;
            }
            try {
                if (ws.millisSinceLastReceived() > silenceLimitMs) {
                    onSilence.run();
                    return false;
                }
                ws.sendPing();
            } catch (IOException e) {
                return false;
            }
            return scheduleNext();
        }

        /** Whether a next ping is scheduled (for tests). */
        synchronized boolean pingDue() {
            return pending != null;
        }

        /** Stop pinging. Returns at once: a ping already being written is left to finish. */
        synchronized void stop() {
            stopped = true;
            if (pending != null) {
                pending.cancel(false);
                pending = null;
            }
        }
    }

    /** Read and discard all frames until the socket closes. */
    private static void drainQuietly(IncusTransport.WsConnection ws) {
        var discard = OutputStream.nullOutputStream();
        try {
            while (ws.readPayloadTo(discard)) {}
        } catch (IOException ignored) {}
    }

    /**
     * Wait for reader threads to finish on their own, extending while output is still arriving.
     * Returns immediately on the healthy path (close frames arrived); otherwise {@link OutputDrain}
     * decides when to give up on them, told about bytes still waiting unread in the sockets.
     */
    private void awaitDrain(java.util.concurrent.atomic.AtomicLong lastData, DataReader... readers) {
        var drain = new OutputDrain(drainClock.nanoTime());
        while (true) {
            boolean anyAlive = false, unread = false;
            for (var r : readers) {
                if (!r.thread().isAlive()) continue; // what is left in its socket, no reader will take
                anyAlive = true;
                unread |= r.socket().hasUnread();
            }
            if (!anyAlive) break;
            if (drain.done(drainClock.nanoTime(), lastData.get(), unread)) break;
            try {
                drainClock.sleep(OutputDrain.POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    /** A data fd's socket and the thread reading it. */
    private record DataReader(Thread thread, IncusTransport.WsConnection socket) {}

    /**
     * Wait for the output to drain, then close what is still open. With {@code discardStderr} only
     * stdout is waited for (#2626): stderr is read only because Incus wants every fd connected, so
     * its socket is closed as soon as stdout is done, rather than held for a close frame that may
     * come late or never.
     */
    private void drainThenClose(java.util.concurrent.atomic.AtomicLong lastData,
                                Thread stdoutThread, Thread stderrThread,
                                IncusTransport.WsConnection stdoutWs,
                                IncusTransport.WsConnection stderrWs, boolean discardStderr) {
        if (discardStderr) {
            awaitDrain(lastData, new DataReader(stdoutThread, stdoutWs));
        } else {
            awaitDrain(lastData, new DataReader(stdoutThread, stdoutWs), new DataReader(stderrThread, stderrWs));
        }
        if (stdoutThread.isAlive() || stderrThread.isAlive()) {
            stdoutWs.close();
            stderrWs.close();
            joinReaders(stdoutThread, stderrThread);
        }
    }

    private static void assertAllFdsConnected(JqValue fds, Set<String> connected) {
        var missed = new ArrayList<String>();
        if (fds instanceof JqObject object) {
            object.forEach((name, value) -> {
                if (!connected.contains(name)) missed.add(name);
            });
        }
        if (!missed.isEmpty()) {
            throw new IncusException(
                    "WebSocket exec bug: fds not connected: " + missed
                    + " — wait-for-websocket requires all fds to be connected");
        }
    }

    /** Send a close frame on an open socket and close it. */
    private static void closeAtOnce(IncusTransport.WsConnection ws) {
        try (ws) {
            ws.sendClose();
        } catch (IOException e) {
            // Not fatal: the socket is closed all the same, which ends the command's input too.
        }
    }

    /**
     * Read all data from an already-open WebSocket into dst until the connection closes,
     * recording when each payload has been written to {@code dst} so the adaptive drain knows
     * when output has stopped flowing.
     */
    private void wsWriteTo(IncusTransport.WsConnection ws, OutputStream dst,
                           java.util.concurrent.atomic.AtomicLong lastData) {
        try {
            // Flushed every frame: unread bytes may be only a PING or part of a header, and the
            // next read would then hold this frame's output back, or lose it to a drain's close.
            while (ws.readPayloadTo(dst)) {
                lastData.set(drainClock.nanoTime());
                dst.flush();
            }
        } catch (IOException ignored) {}
    }

    /**
     * Block until the exec operation finishes and return the command's exit code.
     *
     * The /wait long-poll returns after at most WAIT_TIMEOUT_SECONDS even if the command
     * is still running, so we re-issue it until the operation leaves the Running/Pending
     * state. This is the authoritative termination signal for {@link #execWebSocket} — it
     * must report completion only when the process has actually exited, otherwise we would
     * force-close the data sockets mid-stream and truncate output on long commands.
     */
    // Absolute ceiling so a zombie process or daemon bug cannot block the caller forever.
    // Well above any real command (4 hours); the per-iteration budget is WAIT_TIMEOUT_SECONDS.
    private static final long MAX_EXEC_WAIT_SECONDS = 4 * 3600L;

    /** How long a killed command gets to be reported finished before it is given up on. */
    static final long KILL_GRACE_SECONDS = 3;

    /**
     * {@link #KILL_GRACE_SECONDS} for this client, which a test of a command the kill does not end
     * lowers (#3425). Whole seconds, as the transport's timeouts and Incus's {@code /wait} take them.
     */
    volatile long killGraceSeconds = KILL_GRACE_SECONDS;

    /**
     * The wait for an exec's exit code, until {@code limit} ({@link System#nanoTime}; 0 for none):
     * then the process is sent SIGKILL through {@code control}, and given up on, throwing, once
     * it has had {@link #KILL_GRACE_SECONDS} to be reported finished. The kill may not end the
     * operation -- a child the process left holding its output keeps it open -- so the wait
     * never depends on it: the caller is free by {@code limit} plus the grace, and the few seconds
     * a {@code /wait} request may overrun its poll, either way; an operation lost with a 404 adds
     * one instance read of at most the grace. (Starting the exec and opening its
     * sockets, before this, are bounded by the transport's own timeouts.)
     */
    private int waitForExecOp(ExecOp exec, long limit, IncusTransport.WsConnection control,
                              OperationWatcher.Waiter end) {
        var instance = exec.instance;
        var opPath = exec.opPath;
        long deadline = System.nanoTime() + MAX_EXEC_WAIT_SECONDS * 1_000_000_000L;
        long giveUp = limit + killGraceSeconds * 1_000_000_000L;
        boolean killed = false;
        boolean finished = false;
        LAST_EXEC_FAILURE.remove();
        try {
            while (System.nanoTime() < deadline) {
                long pollSeconds = WAIT_TIMEOUT_SECONDS;
                if (limit != 0) {
                    long now = System.nanoTime();
                    if (!killed && now - limit >= 0) {
                        kill(control);
                        killed = true;
                    }
                    long left = (killed ? giveUp : limit) - now;
                    if (killed && left <= 0) {
                        throw new ExecTimeLimitException("exec " + opPath + " did not finish within its time limit, "
                                + "nor " + killGraceSeconds + "s after it was killed; given up on", false);
                    }
                    // Incus takes whole seconds: rounded down, so the kill is late by less than one;
                    // never below one, or the long-poll would spin.
                    pollSeconds = Math.clamp(left / 1_000_000_000L, 1, WAIT_TIMEOUT_SECONDS);
                    // Killed, the end is asked of /wait: a subscription silently gone would
                    // otherwise keep a command that did finish from being reported (#2626).
                    if (killed) end = null;
                    else if (end != null) {
                        var ended = end.await(left);
                        if (ended == null) continue; // the limit: killed on the next turn
                        if (ended != OperationWatcher.LOST) {
                            finished = true;
                            return exitCode(exec, ended.status(), ended.metadata(), ended.err());
                        }
                        end = null; // the subscription is gone: /wait from here on
                    }
                }
                // Unbounded, the request may take its slack on a slow tunnel; bounded, it must not
                // outlast the time left by much more than the poll itself.
                var waitResp = requestWithTimeout("GET",
                        opPath + "/wait?timeout=" + pollSeconds,
                        null, (int) pollSeconds + (limit != 0 ? 2 : 30));
                if (!waitResp.isSuccess()) {
                    // An instance stopped or deleted under its command takes the operation with it;
                    // that is no news to the user, and there is no exit code to be had either way.
                    if (waitResp.statusCode() == 404 && instanceStoppedOrGone(instance, limit != 0)) {
                        LAST_EXEC_FAILURE.set("The exit code of a command in " + instance
                                + " is unknown: the instance stopped or went under it.");
                        return -1;
                    }
                    var lost = lostOperation(exec, waitResp.statusCode());
                    LAST_EXEC_FAILURE.set(lost);
                    BuildOutput.warn(lines(lost));
                    return -1;
                }
                var meta = waitResp.body().getField("metadata");
                var status = meta.pathText("status", "");
                if (isUnfinished(status)) {
                    continue; // long-poll window elapsed; command still running
                }
                finished = true;
                if (killed) throw new ExecTimeLimitException("exec " + opPath + " was killed: it ran past its time limit", true);
                return exitCode(exec, status, meta.getField("metadata"), meta.pathText("err", ""));
            }
            var timedOut = "exec operation timed out after "
                    + MAX_EXEC_WAIT_SECONDS + "s on " + opPath + " — exit code unknown";
            LAST_EXEC_FAILURE.set(timedOut);
            BuildOutput.warn(lines(timedOut));
            return -1;
        } finally {
            // Bounded, whatever ends the wait before the command was reported finished -- a /wait
            // that failed or overran its slack, an operation lost, an interrupt -- leaves it
            // killed, never running on unowned in the guest.
            if (limit != 0 && !killed && !finished) kill(control);
        }
    }

    /**
     * A finished exec's exit code from its operation's status and metadata. Incus ends the
     * operation of a command that exited 127 or 126 as failed, {@code Command not found} or
     * {@code Command not executable}, keeping the code in its metadata: that is the command's
     * exit, as a shell reports it, and is passed on. A 127 or 126 from a wrapper isx runs around
     * the command ({@code su}, {@code setsid}, {@code bash} missing from a broken image) looks the
     * same and cannot be told from the command's own. Any other Failure, or Cancelled: the command
     * may never have run, so there is no exit code, and Incus's reason is kept for
     * {@link #lastExecFailure}. It is not warned of: callers that probe or poll take -1 as their answer.
     */
    private static int exitCode(ExecOp exec, String status, JqValue metadata, String err) {
        if (!"Success".equals(status)) {
            int exit = "Failure".equals(status) ? commandExit(err) : -1;
            if (exit < 0 || metadata == null || metadata.getField("return").asInt(-1) != exit) {
                LAST_EXEC_FAILURE.set(failedOperation(exec.instance, status, err));
                return -1;
            }
            return exit;
        }
        return metadata == null ? 0 : metadata.getField("return").asInt(0);
    }

    /**
     * The exit Incus turns into a failed operation with this error, or -1: its
     * {@code ErrExecCommandNotFound} and {@code ErrExecCommandNotExecutable}, which its
     * {@code lxcCmd.Wait} and {@code qemuCmd.Wait} return for an exit of 127 and 126.
     */
    private static int commandExit(String err) {
        return switch (err == null ? "" : err.strip()) {
            case "Command not found" -> 127;
            case "Command not executable" -> 126;
            default -> -1;
        };
    }

    // Why this thread's last exec has no exit code; never printed, only read by a caller that must say why (#2711).
    private static final ThreadLocal<String> LAST_EXEC_FAILURE = new ThreadLocal<>();

    /**
     * Why the last exec this thread waited for ended without an exit code (in Incus's words when it
     * ended the operation itself), or null when it had one or ended by throwing: for a caller, a test
     * among them, that has to say why it got -1.
     */
    static String lastExecFailure() {
        return LAST_EXEC_FAILURE.get();
    }

    /** Why an exec that Incus ended without success has no exit code, in Incus's own words. */
    static String failedOperation(String instance, String status, String err) {
        var reason = err == null || err.isBlank() ? "Incus gave no reason" : "Incus said: " + OutputFormat.oneLine(err.strip());
        return "The exit code of a command in " + instance + " is unknown: Incus ended its operation as "
                + OutputFormat.oneLine(status) + ". " + reason + ".";
    }

    /**
     * Why an exec has no exit code, with what says whether isx starved it (#2527): the time from its
     * post to the {@code /wait} that found it lost, and how much of that this thread spent waiting
     * for a connection.
     */
    private static String lostOperation(ExecOp exec, int status) {
        long waited = UnixSocketTransport.permitWaitNanos() - exec.permitWaitAtPost;
        return String.format(java.util.Locale.ROOT,
                "The exit code of a command in %s is unknown: Incus answered HTTP %d for its operation"
                        + " %.1f s after it was posted, %.1f s of that spent waiting for a connection (%d/%d in use).",
                exec.instance, status, (System.nanoTime() - exec.postedAt) / 1e9, waited / 1e9,
                UnixSocketTransport.openConnectionCount(), UnixSocketTransport.connectionCap());
    }

    /**
     * Whether {@code instance} is gone, stopped or stopping, which explains an exec operation lost
     * under it. Any other state ({@code Error}, {@code Frozen}) explains nothing, and a failed read
     * counts as no explanation either, so the caller warns. {@code bounded}, the read is given
     * {@link #KILL_GRACE_SECONDS}, so a stalled daemon cannot hold a timed exec past its limit for
     * the transport's own timeout. It reads the instance, not its {@code /state}: the status is
     * there too, and {@code /state} asks a VM's agent for its processes and network, which a VM
     * shutting down may not answer.
     */
    private boolean instanceStoppedOrGone(String instance, boolean bounded) {
        try {
            var path = "/1.0/instances/" + instance;
            var resp = bounded ? requestWithTimeout("GET", path, null, (int) killGraceSeconds) : get(path);
            if (resp.statusCode() == 404) return true;
            if (!resp.isSuccess()) return false;
            var status = resp.body().getField("metadata").pathText("status", "");
            return "Stopped".equalsIgnoreCase(status) || "Stopping".equalsIgnoreCase(status);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Send the exec's process SIGKILL; a control socket already gone leaves nothing to try. */
    private static void kill(IncusTransport.WsConnection control) {
        try {
            control.sendText(signalMessage(9));
        } catch (IOException e) {
            // Nothing more to do from here: the caller's own bound still holds.
        }
    }

    /** Waits for the threads writing to the caller's streams; apart from other joins, so a test sees which this is. */
    private static void joinReaders(Thread stdoutThread, Thread stderrThread) {
        joinQuietly(stdoutThread, stderrThread);
    }

    private static void joinQuietly(Thread... threads) {
        for (var t : threads) {
            if (t == null) continue;
            try { t.join(); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
    }

    /**
     * GET a text/plain endpoint (e.g. a log file path) and return the body as a String.
     * Returns empty string on any failure.
     */
    String getText(String path) {
        var text = getTextOrNull(path);
        return text == null ? "" : text;
    }

    /** {@link #getText}, but null when the endpoint could not be read, so an empty body is told apart. */
    String getTextOrNull(String path) {
        try {
            var raw = transport.requestPooled("GET", path, null, Map.of(), new byte[0]);
            if (!raw.isSuccess()) return null;
            return new String(raw.body(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Non-interactive exec — streams stdout/stderr to provided OutputStreams and forwards
     * the provided InputStream to the container's stdin. Needed for binary protocols like
     * the git pack protocol. Returns exit code.
     */
    int execBidirectional(String instance, List<String> command,
                          Integer uid, Integer gid, String cwd, Map<String, String> env,
                          InputStream stdin, OutputStream stdout, OutputStream stderr) {
        return retryOnNotRunning(() -> execBidirectionalWs(instance, command, uid, gid, cwd, env,
                stdin, stdout, stderr));
    }

    private int execBidirectionalWs(String instance, List<String> command,
                                    Integer uid, Integer gid, String cwd, Map<String, String> env,
                                    InputStream stdin, OutputStream stdout, OutputStream stderr) {
        var exec = postExec(instance, command, uid, gid, cwd, env, false, 0, 0);
        return execWebSocket(exec, stdout, stderr, stdin);
    }

    /**
     * Send what {@code src} holds on {@code ws}, then a close frame, and close the socket. It closes
     * too when {@code src} cannot be read, so the command never waits for input that will not come.
     */
    private static void wsForward(IncusTransport.WsConnection ws, InputStream src) {
        try (ws) {
            forwardStdin(src, ws);
            ws.sendClose();
        } catch (IOException e) {
            // EOF or closed — normal when the git pack exchange completes.
        }
    }

    /**
     * The most one stdin frame carries. A read returns what is there, so an interactive byte still
     * goes at once; a bulk stream (scp through {@code isx ssh-proxy}, a git pack) goes in frames
     * this large. At 4 KiB the relay spent most of a core framing an upload (#1643); on a Mac,
     * 8 to 32 KiB uploaded about 3% faster than 64 KiB, and 32 KiB is the fewest frames of those (#3044).
     */
    static final int STDIN_CHUNK = 32 * 1024;

    /** Send everything {@code src} holds to {@code ws}, one frame per read. */
    static void forwardStdin(InputStream src, IncusTransport.WsConnection ws) throws IOException {
        var buf = new byte[STDIN_CHUNK];
        int n;
        while ((n = src.read(buf)) != -1) {
            ws.sendData(buf, 0, n);
        }
    }

    // ---- Incus control channel messages ----

    /** The exec control message that sends the process {@code signal}. */
    static String signalMessage(int signal) {
        return "{\"command\":\"signal\",\"signal\":" + signal + "}";
    }

    static String windowResizeMessage(int width, int height) {
        return "{\"command\":\"window-resize\",\"args\":{\"width\":\"" + width + "\",\"height\":\"" + height + "\"}}";
    }

    // ---- Terminal raw mode (for interactive PTY shell) ----

    /** The parser that takes F12 and the menu's keys out of the input, or null to forward every byte. */
    static EscapeSequenceParser inputParserFor(ShellStatusBar statusBar) {
        return statusBar != null && statusBar.interceptsF12() ? new EscapeSequenceParser() : null;
    }

    /**
     * Forward one read of typed input to the shell, except what the status bar takes: F12, which
     * opens its menu, and the keys typed while the menu is open. F12 in the open menu closes it
     * and goes to the shell, so a program that binds the key still gets it.
     */
    static void relayInput(byte[] data, int len, EscapeSequenceParser parser,
                                   ShellStatusBar statusBar, IncusTransport.WsConnection ws) throws IOException {
        for (int off = 0; off < len; ) {
            // A shrink below the bar closes the menu without the parser knowing: the keys are the shell's
            // again, from the start of a sequence the menu holds back (an SS3 keeps no O of its own)
            if (parser.isMenuMode() && !statusBar.isMenuActive()) {
                var held = parser.heldBytes();
                parser.dropHeld();
                parser.setMenuMode(false);
                if (held.length > 0) ws.sendData(held, 0, held.length);
            }
            int start = off;
            boolean menuMode = parser.isMenuMode();
            // A sequence an earlier read began, which the menu holds back unforwarded
            var carried = menuMode ? parser.heldBytes() : null;
            var result = parser.feed(data, off, len - off);
            off += result.consumed();
            if (menuMode && !result.f12Detected() && !statusBar.isMenuActive()) {
                // Closed while this read was parsed: what the menu took, a key or Enter alike, is the shell's,
                // and so are the key's repeats and release
                parser.setMenuMode(false);
                if (result.menuKey() != 0) parser.forgetMenuKey();
                // Sent whole, from where it began, so the parser forgets any sequence it still holds
                parser.dropHeld();
                if (carried.length > 0) ws.sendData(carried, 0, carried.length);
                ws.sendData(data, start, result.consumed());
                continue;
            }
            if (result.toForward().length > 0) {
                ws.sendData(result.toForward(), 0, result.toForward().length);
            }
            if (result.f12Detected()) {
                if (statusBar.isMenuActive()) {
                    // F12 twice: the menu closes and the press is the shell's, with its repeats and release
                    statusBar.hideMenu();
                    parser.setMenuMode(false);
                    var f12 = parser.giveF12Back();
                    ws.sendData(f12, 0, f12.length);
                } else {
                    statusBar.showMenu();
                    if (statusBar.isMenuActive()) {
                        parser.setMenuMode(true);
                    } else {
                        // No room to show it: F12 is the shell's, as with no bar (mc binds it)
                        var f12 = parser.giveF12Back();
                        ws.sendData(f12, 0, f12.length);
                    }
                }
            } else if (parser.isMenuMode() && result.menuKey() != 0) {
                statusBar.handleMenuKey(result.menuKey());
                if (!statusBar.isMenuActive()) parser.setMenuMode(false);
            }
        }
    }

    /** Captured host terminal attributes: {@code termios} bytes in the native binary, {@code stty -g} text on a JVM. */
    private record SavedTerminal(byte[] nativeTermios, String sttySettings) {}

    private static void setRawTerminal(SavedTerminal saved) {
        if (NativeTerminal.setRaw(saved == null ? null : saved.nativeTermios())) return;
        stty("raw", "-echo");
    }

    /** Reads the terminal's settings with {@link NativeTerminal}, or {@code stty -g} on a JVM or when that fails. */
    private static SavedTerminal readTerminalSettings() {
        var nativeTermios = NativeTerminal.readTermios();
        if (nativeTermios != null) return new SavedTerminal(nativeTermios, null);
        var outcome = Subprocess.interactive(List.of("stty", "-g")).timeout(STTY_LIMIT).keyboard().capture(STTY_OUTPUT, 0).run();
        if (!(outcome instanceof Subprocess.Outcome.Exited exited) || exited.code() != 0) return null;
        var parsed = parseSttySettings(exited.out().stdout().forParsing());
        return parsed == null ? null : new SavedTerminal(null, parsed);
    }

    /** Only what {@code stty -g} writes (colon/hex/equals tokens), never an option flag or error text. */
    static String parseSttySettings(String raw) {
        if (raw == null) return null;
        var settings = raw.strip();
        return !settings.isEmpty()
                && !settings.startsWith("-")
                && settings.chars().allMatch(c -> c == ':' || c == '=' || Character.isLetterOrDigit(c))
                ? settings : null;
    }

    private static void restoreTerminal(SavedTerminal saved) {
        if (saved != null && saved.nativeTermios() != null) {
            // Again after a failure, which a signal can cause: "sane" would replace the person's own settings
            if (NativeTerminal.restoreTermios(saved.nativeTermios())
                    || NativeTerminal.restoreTermios(saved.nativeTermios())) return;
        }
        stty(saved != null && saved.sttySettings() != null ? saved.sttySettings() : "sane");
    }

    /** How long {@code stty} may take to change or read the terminal: it answers at once, or never will. */
    private static final Duration STTY_LIMIT = Duration.ofSeconds(2);

    /** Runs {@code stty} on the terminal; it fails without a word when there is none, as an interactive shell can do without it. */
    private static void stty(String... settings) {
        var cmd = new ArrayList<String>();
        cmd.add("stty");
        cmd.addAll(List.of(settings));
        Subprocess.interactive(cmd).timeout(STTY_LIMIT).wholeTerminal().run();
    }

    /** All {@code stty size} could print, and more. */
    private static final int STTY_OUTPUT = 4096;

    /**
     * Query current terminal dimensions with {@link NativeTerminal}, or {@code stty size} on a JVM or when that fails.
     * Returns {width, height}, defaulting to {80, 24} on failure.
     */
    static int[] terminalSize() {
        var nativeSize = NativeTerminal.terminalSize();
        if (nativeSize != null) return nativeSize;
        // On stdin alone: stty reads the size of the terminal it is given there
        if (Subprocess.interactive(List.of("stty", "size")).timeout(STTY_LIMIT).keyboard().merged(STTY_OUTPUT).run()
                instanceof Subprocess.Outcome.Exited exited && exited.code() == 0) {
            // output is "rows cols" e.g. "24 80"
            var parts = WHITESPACE.split(exited.out().stdout().forParsing().strip());
            if (parts.length >= 2) {
                try {
                    return new int[]{Integer.parseInt(parts[1]), Integer.parseInt(parts[0])};
                } catch (NumberFormatException ignored) {
                    // Not a size: the default below
                }
            }
        }
        return new int[]{80, 24};
    }
}
