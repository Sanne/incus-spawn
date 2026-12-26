package dev.incusspawn.proxy;

import static dev.incusspawn.util.TerminalText.literal;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.each;

import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Output;
import dev.incusspawn.config.Jjq;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import dev.incusspawn.BuildInfo;
import dev.incusspawn.Environment;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.BridgeRead;

import java.util.ArrayList;
import java.util.List;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

public final class ProxyHealthCheck {
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    public enum ProxyStatus {
        RUNNING,
        WAITING_FOR_DNS,
        NOT_RUNNING,
        STALE_DNS,
        STALE_GATEWAY
    }

    /**
     * What {@code /health} reports. {@code pid} is -1 when absent: older proxies don't send it,
     * and a proxy only sends it to callers on the host. {@code displayVersion} falls back to
     * {@code version} for older proxies; drift comparisons always use {@code version}.
     * {@code unboundHostPorts} are the {@code exposed-host-ports:} something else holds on the
     * proxy's address, sent to host callers only, as {@code pid} is (#2117).
     * {@code incusError} says why the proxy cannot read the instance list from Incus, which
     * refuses every credential proof until it can; empty when it can, or from a container or an
     * older proxy, which do not say (#2386).
     * {@code configUnreadable} says why the proxy could not read config.yaml, so it serves with
     * none of its accounts; empty when it could, and from a container or an older proxy (#2848).
     */
    public record ProxyInfo(String version, String gitSha, String runtime, String caFingerprint,
                            boolean configDrifted, boolean dnsConfigured, String authError,
                            long pid, String displayVersion, List<Integer> unboundHostPorts,
                            String incusError, String configUnreadable) {
        public ProxyInfo {
            if (displayVersion == null || displayVersion.isBlank()) displayVersion = version;
            unboundHostPorts = unboundHostPorts == null ? List.of() : List.copyOf(unboundHostPorts);
            if (incusError == null) incusError = "";
            if (configUnreadable == null) configUnreadable = "";
        }

        public ProxyInfo(String version, String gitSha, String runtime, String caFingerprint,
                         boolean configDrifted, boolean dnsConfigured, String authError, long pid,
                         String displayVersion, List<Integer> unboundHostPorts, String incusError) {
            this(version, gitSha, runtime, caFingerprint, configDrifted, dnsConfigured, authError, pid,
                    displayVersion, unboundHostPorts, incusError, "");
        }

        public ProxyInfo(String version, String gitSha, String runtime, String caFingerprint,
                         boolean configDrifted, boolean dnsConfigured, String authError, long pid,
                         String displayVersion, List<Integer> unboundHostPorts) {
            this(version, gitSha, runtime, caFingerprint, configDrifted, dnsConfigured, authError, pid,
                    displayVersion, unboundHostPorts, "");
        }

        public ProxyInfo(String version, String gitSha, String runtime, String caFingerprint,
                         boolean configDrifted, boolean dnsConfigured, String authError, long pid,
                         String displayVersion) {
            this(version, gitSha, runtime, caFingerprint, configDrifted, dnsConfigured, authError, pid,
                    displayVersion, List.of());
        }

        public ProxyInfo(String version, String gitSha, String runtime, String caFingerprint,
                         boolean configDrifted, boolean dnsConfigured, String authError, long pid) {
            this(version, gitSha, runtime, caFingerprint, configDrifted, dnsConfigured, authError, pid, version);
        }

        public ProxyInfo(String version, String gitSha, String runtime, String caFingerprint,
                         boolean configDrifted, boolean dnsConfigured, String authError) {
            this(version, gitSha, runtime, caFingerprint, configDrifted, dnsConfigured, authError, -1);
        }

        public boolean isLegacy() { return version == null || version.isEmpty(); }
        public boolean hasAuthError() { return authError != null && !authError.isEmpty(); }
        public boolean hasIncusError() { return !incusError.isEmpty(); }
        public boolean hasConfigUnreadable() { return !configUnreadable.isEmpty(); }
        public String authRemediationHint() {
            if (authError == null) return "isx init";
            if (authError.contains("gcloud")) return "gcloud auth login";
            return authError.contains("OAuth") ? OAUTH_AUTH_HINT : "isx init";
        }
    }

    /** What a person is told when the proxy could not read config.yaml (#2848). */
    public static String configUnreadableWarning(ProxyInfo info) {
        return CONFIG_UNREADABLE + ": " + info.configUnreadable();
    }

    /** The proxy's state when it could not read config.yaml, before the reason. */
    public static final String CONFIG_UNREADABLE =
            "The proxy is running without config.yaml, so it does not add any account's credentials";

    /** What refreshes an expired Claude OAuth token: the one Claude credential step. */
    public static final String OAUTH_AUTH_HINT = "isx account add " + dev.incusspawn.config.SpawnConfig.ClaudeConfig.NAMESPACE;

    /** What {@code /health} answered: the parsed answer when it was a 200, else null. */
    record HealthResult(boolean healthy, boolean dnsConfigured, ProxyInfo info) {
        static final HealthResult NONE = new HealthResult(false, false, null);
    }

    /**
     * A health check's outcome, with where the proxy answered and what it answered, so that
     * {@link #checkOrWarn} judges drift from the same answer rather than asking again.
     * {@code address} and {@code info} are null unless the proxy answered. {@code askedNow} is
     * false for an answer from the 2 s cache, which another check may have asked of a proxy since
     * replaced, so drift is judged from a cached {@code info} only while {@link #sameProxyRuns}.
     * {@code started} is when the process {@code info} names started, read just after it answered,
     * and only for a check whose answer may be reused or signalled ({@link #timed}); else null.
     */
    private record Health(ProxyStatus status, String address, ProxyInfo info, boolean askedNow,
                          java.time.Instant started) {
        Health(ProxyStatus status, String address, ProxyInfo info) {
            this(status, address, info, true, null);
        }

        /** With the start time of the process {@code info} names: one read of the process table. */
        Health timed() {
            if (started != null || info == null || info.pid() <= 0) return this;
            return new Health(status, address, info, askedNow, Reached.startOf(info.pid()));
        }

        Health fromCache() {
            return new Health(status, address, info, false, started);
        }

        /**
         * Whether the process that gave {@code info} still runs, the same one: no other isx has
         * restarted the proxy since, so its answer still says what it runs (#3378). A local read
         * of the process table, never a request; false for a proxy that reports no PID.
         */
        boolean sameProxyRuns() {
            return started != null && started.equals(Reached.startOf(info.pid()));
        }
    }

    /** The health port asked; only a test (common test-jar) points it elsewhere. */
    static volatile int healthPort = ProxyConfig.DEFAULT_HEALTH_PORT;

    private ProxyHealthCheck() {}

    /**
     * The running proxy's PID as it reports it in {@code /health}, or -1 if it doesn't (an
     * older proxy) or can't be reached. One local HTTP request, where finding the PID by its
     * listening port means {@code fuser} scanning every process on the host.
     */
    public static long reportedProxyPid() {
        var addr = resolveHealthAddress();
        if (addr == null) return -1;
        var info = fetchProxyInfo(addr, 500);
        return info == null ? -1 : info.pid();
    }

    /**
     * Where a check reached the proxy, and the PID it reported there, so a flow signals it
     * without asking again (#3373). {@code address} is null when it could not be determined.
     * {@code answer} is what the proxy answered the check, or asked again for its drift check
     * after a cached or waited-for status; null only when the drift check restarted the proxy, or
     * nothing answered there. {@code started} is when the process with the reported PID started,
     * read just after that answer, so a PID another process took since a restart is never
     * signalled; null when the answer named no PID or the process was not found.
     */
    public record Reached(String address, ProxyInfo answer, java.time.Instant started) {
        /** A proxy reached somewhere the check did not say. */
        public static final Reached UNKNOWN = new Reached(null, null, null);

        /** Where {@code answer} came from, with the start time of the process it names. */
        static Reached at(String address, ProxyInfo answer) {
            if (answer == null || answer.pid() <= 0) return new Reached(address, answer, null);
            return new Reached(address, answer, startOf(answer.pid()));
        }

        /**
         * The PID to signal: the reported one while the process that had it still runs, else
         * what the proxy at {@code address} reports now, one request. -1 when the proxy reported
         * none, an older proxy's way, so the caller finds it by its port. Only for a known
         * {@code address}.
         */
        public long pidToSignal() {
            if (answer != null && answer.pid() <= 0) return -1;
            if (answer != null && started != null && started.equals(startOf(answer.pid()))) return answer.pid();
            var info = fetchProxyInfo(address, 500);
            return info == null ? -1 : info.pid();
        }

        static java.time.Instant startOf(long pid) {
            return ProcessHandle.of(pid).flatMap(p -> p.info().startInstant()).orElse(null);
        }
    }

    /** Read-only confirmation after the CLI has persisted a reset and signalled the proxy. */
    public static boolean awaitCredentialProofs(String address, String instance, String generation, String verifierHash) {
        return awaitCredentialProofs(address, healthPort, instance, generation, verifierHash, 5000);
    }

    static boolean awaitCredentialProofs(String address, int port, String instance, String generation,
                                         String verifierHash, long timeoutMillis) {
        var path = "/credential-proofs?instance=" + java.net.URLEncoder.encode(instance, java.nio.charset.StandardCharsets.UTF_8);
        var deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (System.nanoTime() < deadline) {
            try {
                int remaining = (int) Math.max(1, java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime()));
                var answer = get(address, port, path, Math.min(500, remaining));
                if (answer.status() == 200) {
                    var state = JqValues.parseStrict(answer.body());
                    if (generation.equals(state.pathText("generation", ""))
                            && verifierHash.equals(state.pathText("verifierHash", ""))) return true;
                }
            } catch (Exception ignored) {
                // Unavailable, old, or malformed replies cannot acknowledge revocation.
            }
            try { Thread.sleep(50); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); return false; }
        }
        return false;
    }

    /** The IP to query for health checks: localhost on macOS, bridge gateway on Linux. */
    public static String healthAddress(IncusClient incus) {
        return healthAddress(BridgeRead.of(incus));
    }

    /** {@link #healthAddress(IncusClient)} from a flow's one read of the bridge. */
    static String healthAddress(BridgeRead bridge) {
        return dev.incusspawn.Platform.isMacOS()
                ? "127.0.0.1" : ProxyConfig.resolveGatewayIp(bridge);
    }

    /** {@link #healthAddress(IncusClient)} for a proxy that already knows its gateway. */
    public static String healthAddress(String gatewayIp) {
        return dev.incusspawn.Platform.isMacOS() ? "127.0.0.1" : gatewayIp;
    }

    private record CacheEntry(IncusClient client, Health health, long timestamp) {}
    private static volatile CacheEntry cache;
    private static final long CACHE_TTL_MS = 2000;

    /**
     * A proxy health check's outcome, with where the proxy was asked and what it answered;
     * {@code info} is null when it did not answer.
     */
    public record CheckResult(ProxyStatus status, String address, ProxyInfo info) {}

    public static ProxyStatus check(IncusClient incus) {
        return health(incus, BridgeRead.of(incus), false).status();
    }

    /**
     * {@link #check(IncusClient)} with what the proxy answered it, for a diagnosis. A proxy too slow
     * for that check is asked once more with {@link #fetchProxyInfo(String)}'s longer limit, so what
     * it reports about itself is not lost; the status stays the one every other command sees.
     */
    public static CheckResult checkWithInfo(IncusClient incus) {
        var bridge = BridgeRead.of(incus);
        var h = health(incus, bridge, false);
        if (h.info() != null) return new CheckResult(h.status(), h.address(), h.info());
        var address = healthAddress(bridge);
        return new CheckResult(h.status(), address, fetchProxyInfo(address));
    }

    /**
     * {@link #check(IncusClient)} from a flow's one read of the bridge, which its later steps
     * share, for a flow whose drift check follows within the cache's lifetime and may take this
     * answer: it also reads the start time of the proxy that answered, such as the TUI's check at
     * a branch's confirm.
     */
    public static ProxyStatus check(IncusClient incus, BridgeRead bridge) {
        return health(incus, bridge, true).status();
    }

    /** @param timed whether the answer may be reused or signalled, so its process's start time is read */
    private static Health health(IncusClient incus, BridgeRead bridge, boolean timed) {
        var entry = cache;
        if (entry != null && entry.client == incus
                && (System.currentTimeMillis() - entry.timestamp) < CACHE_TTL_MS) {
            return entry.health.fromCache();
        }
        var result = checkUncached(incus, bridge);
        if (timed) result = result.timed();
        cache = new CacheEntry(incus, result, System.currentTimeMillis());
        return result;
    }

    public static void invalidateCache() {
        cache = null;
    }

    /** Where the host reaches the proxy's health port, or null when that cannot be determined. */
    public static String resolveHealthAddress() {
        try {
            return healthAddress(new IncusClient());
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * Poll the health endpoint until the proxy responds or the timeout expires.
     * Returns true immediately if the health address cannot be determined.
     *
     * @param maxWaitSeconds maximum time to poll; 0 for a single immediate check
     */
    public static boolean awaitHealthy(int maxWaitSeconds) {
        var addr = resolveHealthAddress();
        if (addr == null) {
            BuildOutput.warn("Could not find the proxy's address, so whether it answers is not checked.");
            return true;
        }
        return poll(Duration.ofSeconds(maxWaitSeconds), () -> isHealthy(addr), Thread::sleep);
    }

    /** The first and the longest pause of {@link #poll}. */
    private static final long FIRST_PAUSE_MS = 10, LONGEST_PAUSE_MS = 500;

    /** How {@link #poll} waits between two checks; tests record the pauses instead. */
    @FunctionalInterface
    interface Pause {
        void sleep(long millis) throws InterruptedException;
    }

    /**
     * Check {@code done} at once, then after pauses that double from {@link #FIRST_PAUSE_MS} to
     * {@link #LONGEST_PAUSE_MS}: a proxy usually answers within tens of milliseconds of its start,
     * and a person may be waiting for it (#3746). False when the pauses add up to {@code limit},
     * or when interrupted, which leaves the thread's interrupt set.
     */
    static boolean poll(Duration limit, BooleanSupplier done, Pause pause) {
        long left = limit.toMillis();
        for (long next = FIRST_PAUSE_MS; ; next = Math.min(next * 2, LONGEST_PAUSE_MS)) {
            if (done.getAsBoolean()) return true;
            if (left <= 0) return false;
            long millis = Math.min(next, left);
            try {
                pause.sleep(millis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
            left -= millis;
        }
    }

    private static Health checkUncached(IncusClient incus, BridgeRead bridge) {
        if (dev.incusspawn.Platform.isMacOS()) {
            var result = checkHealth("127.0.0.1");
            if (result.healthy()) return answered("127.0.0.1", result);
        }
        var gatewayIp = ProxyConfig.resolveGatewayIp(bridge);
        var result = checkHealth(gatewayIp);
        if (result.healthy()) return answered(gatewayIp, result);
        var dnsOverrides = ProxyConfig.getDnsOverrides(incus);
        if (!dnsOverrides.isEmpty() && dnsOverrides.contains("address=/")) {
            return new Health(listensOnFormerGateway(dnsOverrides, gatewayIp)
                    ? ProxyStatus.STALE_GATEWAY : ProxyStatus.STALE_DNS, null, null);
        }
        return new Health(ProxyStatus.NOT_RUNNING, null, null);
    }

    private static Health answered(String address, HealthResult result) {
        return new Health(result.dnsConfigured() ? ProxyStatus.RUNNING : ProxyStatus.WAITING_FOR_DNS,
                address, result.info());
    }

    /**
     * Whether a proxy still holds the health port on the address the overrides point at, when
     * the host no longer has that address (#919). Probing it cannot tell: once the bridge drops
     * the address nothing answers there, though the socket bound to it lives on. An address the
     * host still has is a proxy started on it with {@code --gateway-ip} while the bridge had no
     * address to read (#892), which a restart would not move.
     */
    private static boolean listensOnFormerGateway(String dnsOverrides, String gatewayIp) {
        var procNet = Path.of("/proc/net");
        return BridgeDns.overrideAddresses(dnsOverrides).stream()
                .filter(ip -> !ip.equals(gatewayIp))
                .anyMatch(ip -> listensOn(ip, ProxyConfig.DEFAULT_HEALTH_PORT, procNet) && !isHostAddress(ip));
    }

    private static boolean isHostAddress(String ip) {
        try {
            return java.net.NetworkInterface.getByInetAddress(InetAddress.ofLiteral(ip)) != null;
        } catch (Exception e) {
            // Unknown: keep the weaker STALE_DNS diagnosis rather than advise a restart.
            return true;
        }
    }

    /**
     * Whether a socket on this host listens on IPv4 {@code ip}:{@code port}, read from
     * {@code procNet}'s {@code tcp} and {@code tcp6} (where Java's dual-stack sockets bind
     * {@code ::ffff:<ip>}). The kernel prints each address word in host byte order.
     */
    static boolean listensOn(String ip, int port, Path procNet) {
        byte[] bytes;
        try {
            bytes = InetAddress.ofLiteral(ip).getAddress();
        } catch (IllegalArgumentException e) {
            return false;
        }
        if (bytes.length != 4) return false;
        var v4 = hexWord(bytes);
        var portHex = String.format(":%04X", port);
        return hasListener(procNet.resolve("tcp"), v4 + portHex)
                || hasListener(procNet.resolve("tcp6"), V4_MAPPED_PREFIX + v4 + portHex);
    }

    private static final String TCP_LISTEN = "0A";
    /** The first three words of {@code ::ffff:a.b.c.d} as {@code tcp6} prints them. */
    private static final String V4_MAPPED_PREFIX =
            "0000000000000000" + hexWord(new byte[] {0, 0, (byte) 0xff, (byte) 0xff});

    private static String hexWord(byte[] bytes) {
        return String.format("%08X", ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder()).getInt());
    }

    private static boolean hasListener(Path table, String localAddress) {
        try (var lines = Files.lines(table)) {
            return lines.map(l -> WHITESPACE.split(l.strip()))
                    .anyMatch(f -> f.length > 3 && f[1].equals(localAddress) && f[3].equals(TCP_LISTEN));
        } catch (Exception e) {
            return false;
        }
    }

    static final int MAX_HEALTH_BODY_BYTES = 64 * 1024;

    static HealthResult checkHealth(String addr) {
        HttpURLConnection conn = null;
        try {
            var url = URI.create("http://" + addr + ":" + healthPort + "/health").toURL();
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(500);
            conn.setReadTimeout(500);
            conn.setRequestMethod("GET");
            if (conn.getResponseCode() != 200) {
                drainQuietly(conn.getErrorStream());
                return HealthResult.NONE;
            }
            try (var in = conn.getInputStream()) {
                var bytes = in.readNBytes(MAX_HEALTH_BODY_BYTES + 1);
                // isx's proxy answers a few hundred bytes: a longer answer is not its, and a cut one is no answer
                if (bytes.length > MAX_HEALTH_BODY_BYTES) return HealthResult.NONE;
                var body = new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
                var info = parseProxyInfo(body);
                return new HealthResult(true, info.dnsConfigured(), info);
            }
        } catch (Exception e) {
            return HealthResult.NONE;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    static boolean isHealthy(String gatewayIp) {
        return isHealthy(gatewayIp, healthPort);
    }

    static boolean isHealthy(String gatewayIp, int port) {
        HttpURLConnection conn = null;
        try {
            var url = URI.create("http://" + gatewayIp + ":" + port + "/health").toURL();
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(500);
            conn.setReadTimeout(500);
            conn.setRequestMethod("GET");
            int status = conn.getResponseCode();
            drainQuietly(status >= 400 ? conn.getErrorStream() : conn.getInputStream());
            return status == 200;
        } catch (Exception e) {
            return false;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void drainQuietly(java.io.InputStream stream) {
        if (stream == null) return;
        try (stream) {
            stream.readNBytes(4096);
        } catch (java.io.IOException ignored) {}
    }

    public static ProxyInfo fetchProxyInfo(String gatewayIp) {
        return fetchProxyInfo(gatewayIp, 2000);
    }

    public static ProxyInfo fetchProxyInfo(String gatewayIp, int timeoutMs) {
        return fetchProxyInfo(gatewayIp, healthPort, timeoutMs);
    }

    /** {@link #fetchProxyInfo(String, int)} on a given health port: the proxy's own, when it may differ. */
    public static ProxyInfo fetchProxyInfo(String address, int port, int timeoutMs) {
        try {
            var answer = get(address, port, "/health", timeoutMs);
            return answer.status() == 200 ? parseProxyInfo(answer.body()) : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** What the health port answered a GET; the body only for a 200. */
    record Answer(int status, String body) {}

    /** Maximum bytes read from a proxy health-port response. */
    static final int MAX_RESPONSE_BYTES = 1024 * 1024;

    static Answer get(String address, int port, String path, int timeoutMs) throws java.io.IOException {
        return get(address, port, path, timeoutMs, MAX_RESPONSE_BYTES);
    }

    static Answer get(String address, int port, String path, int timeoutMs, int maxBytes) throws java.io.IOException {
        var conn = (HttpURLConnection) URI.create("http://" + address + ":" + port + path).toURL().openConnection();
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setRequestMethod("GET");
        try {
            var status = conn.getResponseCode();
            if (status != 200) return new Answer(status, "");
            try (var in = conn.getInputStream()) {
                var bytes = dev.incusspawn.util.BoundedRead.readAll(in, maxBytes, "the proxy's answer to " + path);
                return new Answer(status, new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
            }
        } finally {
            conn.disconnect();
        }
    }

    static ProxyInfo parseProxyInfo(String json) {
        try {
            var node = JqValues.parseStrict(json);
            // Missing reads as the healthy default; a present non-boolean is unhealthy.
            // (The proxy writes booleans; this is only exactness against the old parse.)
            var dnsConfigured = !(node instanceof io.hyperfoil.tools.jjq.value.JqObject dnsObj)
                    || !dnsObj.keys().contains("dnsConfigured")
                    || dnsObj.getField("dnsConfigured").asBoolean(false);
            var configDrifted = node.getField("configDrifted").asBoolean(false);
            return new ProxyInfo(
                    textOrEmpty(node, "version"),
                    textOrEmpty(node, "gitSha"),
                    textOrEmpty(node, "runtime"),
                    textOrEmpty(node, "caFingerprint"),
                    configDrifted,
                    dnsConfigured,
                    textOrEmpty(node, "authError"),
                    Jjq.longOr(node.getField("pid"), -1),
                    textOrEmpty(node, "displayVersion"),
                    unboundHostPorts(node),
                    textOrEmpty(node, "incusError"),
                    textOrEmpty(node, "configUnreadable"));
        } catch (Exception e) {
            return new ProxyInfo("", "", "", "", false, true, "");
        }
    }

    /** {@code unboundHostPorts}, its numbers only; none from a proxy that sends none. */
    private static List<Integer> unboundHostPorts(io.hyperfoil.tools.jjq.value.JqValue node) {
        var ports = new ArrayList<Integer>();
        for (var port : node.getField("unboundHostPorts").asList()) {
            var number = Jjq.longOr(port, -1);
            if (number > 0 && number <= 65535) ports.add((int) number);
        }
        return ports;
    }

    public static List<String> checkDrift(ProxyInfo proxyInfo) {
        var drifts = new ArrayList<String>();
        var version = checkVersionDrift(proxyInfo);
        if (!version.isEmpty()) drifts.add(version);
        var tool = checkToolProxyDrift(proxyInfo);
        if (!tool.isEmpty()) drifts.add(tool);
        return drifts;
    }

    static String checkVersionDrift(ProxyInfo proxyInfo) {
        return checkVersionDrift(proxyInfo, BuildInfo.instance());
    }

    static String checkVersionDrift(ProxyInfo proxyInfo, BuildInfo cliInfo) {
        if (proxyInfo == null) return "";
        if (proxyInfo.isLegacy()) {
            return "The proxy is running a pre-versioning build. Restart recommended.";
        }
        if (!cliInfo.version().equals(proxyInfo.version())
                || !cliInfo.gitSha().equals(proxyInfo.gitSha())) {
            // Compared by POM version and commit, named by display version: snapshots share the former (#2007).
            return "Proxy is " + proxyInfo.displayVersion() + " (" + shortSha(proxyInfo.gitSha()) + ")"
                    + ", CLI is " + cliInfo.displayVersion() + " (" + shortSha(cliInfo.gitSha()) + ").";
        }
        return "";
    }

    /**
     * The drift {@code proxyInfo} shows, and why restarting the proxy service cannot clear it
     * ({@code futileReason}), or null when it can. Every consumer reads this one report, so
     * none can forget to ask whether a restart would help.
     */
    public record DriftReport(List<String> drifts, String futileReason) {
        public boolean isEmpty() { return drifts.isEmpty(); }
        public boolean restartHelps() { return !drifts.isEmpty() && futileReason == null; }
    }

    /**
     * Assess {@code proxyInfo}'s drift, including whether a restart would clear it.
     * <p>
     * The service runs the <em>installed</em> {@code isx-proxy}, not a build matching the CLI.
     * Once the service has been restarted onto that binary for this CLI and the version still
     * differs, restarting again changes nothing but cuts every instance's connection; without
     * this check every command did exactly that (#798). See {@link DriftRestartRecord}.
     * Config drift is always cleared by a restart, so it is never futile, and only pure version
     * drift reads the record.
     */
    public static DriftReport assessDrift(ProxyInfo proxyInfo) {
        return assessDrift(proxyInfo, DriftRestartRecord::restartAlreadyTried);
    }

    static DriftReport assessDrift(ProxyInfo proxyInfo,
                                   java.util.function.Supplier<DriftRestartRecord.Stamp> restartAlreadyTried) {
        var drifts = checkDrift(proxyInfo);
        if (drifts.isEmpty() || proxyInfo.isLegacy() || proxyInfo.configDrifted()) {
            return new DriftReport(drifts, null);
        }
        var tried = restartAlreadyTried.get();
        if (tried == null) return new DriftReport(drifts, null);
        return new DriftReport(drifts, "The proxy was already restarted onto the installed "
                + tried.proxyBin() + ", which is still a different build, so restarting again"
                + " cannot help. Install isx and isx-proxy from the same build; the next command"
                + " then restarts the proxy onto it.");
    }

    static String checkToolProxyDrift(ProxyInfo proxyInfo) {
        if (proxyInfo == null || proxyInfo.isLegacy()) return "";
        if (!proxyInfo.configDrifted()) return "";
        return "(config has changed since the proxy started)";
    }

    private static final String RERUN = "Then re-run this command.";
    private static final String RESTART = "  isx proxy stop && isx proxy start";

    /**
     * Why {@code status} refuses a command, as a banner's title and then its lines; empty when it
     * does not. Plain text: the banner styles its title, and the TUI's log keeps the lines as they are.
     */
    static List<String> refusal(ProxyStatus status) {
        var lines = explanation(status);
        if (lines.isEmpty() || status == ProxyStatus.WAITING_FOR_DNS) return lines;
        var withRerun = new ArrayList<>(lines);
        withRerun.add("");
        withRerun.add(RERUN);
        return List.copyOf(withRerun);
    }

    /**
     * What {@code status} means for a person and what to do, its title first; empty while the proxy
     * runs. Each line is at most 60 columns, so a banner prints the lines as
     * they are and the TUI's error dialog can wrap them to its width (#2542).
     */
    public static List<String> explanation(ProxyStatus status) {
        return switch (status) {
            case STALE_DNS -> List.of(
                    "The isx proxy is not running.",
                    "",
                    "Until it runs, instances cannot reach the sites it serves:",
                    "  GitHub, Maven repositories and container registries.",
                    "",
                    "Start it:",
                    "  isx proxy start");
            case STALE_GATEWAY -> List.of(
                    "The isx proxy is running on an old address of the bridge.",
                    "",
                    "Instances cannot reach it there, or the sites it serves.",
                    "",
                    "Restart it to move it to the bridge's current address:",
                    RESTART);
            case NOT_RUNNING -> List.of(
                    "The isx proxy is not running.",
                    "",
                    "Instances and builds use your accounts through it.",
                    "",
                    "Start it in a separate terminal:",
                    "  isx proxy start",
                    "",
                    "Or install it as a service that starts at boot:",
                    "  isx init --service");
            case WAITING_FOR_DNS -> waitingForDns(dev.incusspawn.Platform.isMacOS());
            case RUNNING -> List.of();
        };
    }

    /**
     * Why a running proxy cannot serve instances yet. On macOS it waits for the VM to answer; on
     * Linux, where there is no VM and no {@code isx vm}, it is still retrying the bridge's DNS.
     */
    static List<String> waitingForDns(boolean macOS) {
        return macOS ? List.of(
                "The isx proxy is running, but it cannot serve instances yet.",
                "",
                "It waits for the VM to answer before it sets up DNS.",
                "Until then, instances cannot reach the sites it serves.",
                "",
                "VM status:     isx vm status",
                "Proxy status:  isx proxy status")
                : List.of(
                "The isx proxy is running, but it cannot serve instances yet.",
                "",
                "It is still setting up the bridge's DNS through Incus.",
                "Until then, instances cannot reach the sites it serves.",
                "",
                "Proxy status:  isx proxy status");
    }

    /** {@code status}'s refusal as a banner, through the bound output, which the TUI's log keeps. */
    static void warnRefusal(ProxyStatus status) {
        var refusal = refusal(status);
        if (refusal.isEmpty()) return;
        BuildOutput.warnBanner(line(refusal.getFirst()), each(refusal.subList(1, refusal.size()).toArray(String[]::new)));
    }

    public static boolean checkOrWarn(IncusClient incus) {
        return checkOrWarn(incus, BridgeRead.of(incus));
    }

    /**
     * {@link #checkOrWarn(IncusClient)} from a flow's one read of the bridge, which the flow's
     * other steps share. A proxy that answered this call at once is judged for drift from that
     * answer, and so is one from the cache while the process that gave it still runs; any other
     * cached answer, or one that had to be waited for, is asked again.
     */
    public static boolean checkOrWarn(IncusClient incus, BridgeRead bridge) {
        return reach(incus, bridge, false) != null;
    }

    /**
     * {@link #checkOrWarn(IncusClient, BridgeRead)}, saying where the proxy was reached and what
     * it answered there; null when it was not.
     */
    public static Reached reachOrWarn(IncusClient incus, BridgeRead bridge) {
        var reached = reach(incus, bridge, true);
        // Only a flow that signals the PID reads its process's start time, once: the check's own
        // when the answer is the check's, else the answer the drift check asked for
        if (reached == null || reached.started() != null) return reached;
        return Reached.at(reached.address(), reached.answer());
    }

    /**
     * {@link #reachOrWarn}, with the start time only when {@code timed} and the answer is the
     * health check's own, which reads it once.
     */
    private static Reached reach(IncusClient incus, BridgeRead bridge, boolean timed) {
        var health = health(incus, bridge, timed);
        var status = health.status();
        if (status == ProxyStatus.RUNNING) {
            // A cached answer may be an earlier proxy's, on an earlier bridge: then the drift
            // check asks again, at the address this flow's read of the bridge gives. One the same
            // process still running gave there is its answer now, such as the TUI's check at a
            // branch's confirm
            if (health.askedNow() || health.sameProxyRuns() && health.address().equals(addressOrNull(bridge))) {
                var reached = warnIfDrifted(incus, health.address(), health.info());
                return reached.answer() == health.info() && health.started() != null
                        ? new Reached(reached.address(), reached.answer(), health.started()) : reached;
            }
            return warnIfDrifted(incus, bridge);
        }
        if (status == ProxyStatus.WAITING_FOR_DNS) {
            if (waitForDns(bridge, BuildOutput.bound())) return warnIfDrifted(incus, bridge);
            warnRefusal(ProxyStatus.WAITING_FOR_DNS);
            return null;
        }
        if (serviceRestartCanHelp(status) && tryAutoRestart(incus, bridge, BuildOutput.bound())) {
            if (waitForDns(bridge, BuildOutput.bound())) return warnIfDrifted(incus, bridge);
        }
        warnRefusal(health(incus, bridge, false).status());
        return null;
    }

    /**
     * Whether restarting the proxy service can clear {@code status}. A proxy on an old bridge
     * address that the service does not run is a foreground one: starting the service would put
     * a second proxy beside it, and the stale one would write its old address back into the
     * bridge DNS on its next reload.
     */
    public static boolean serviceRestartCanHelp(ProxyStatus status) {
        return serviceRestartCanHelp(status, ProxyService.isInstalled(), ProxyService::isActive);
    }

    static boolean serviceRestartCanHelp(ProxyStatus status, boolean installed,
                                         java.util.function.BooleanSupplier active) {
        return installed && (status != ProxyStatus.STALE_GATEWAY || active.getAsBoolean());
    }

    public static boolean tryAutoRestart(IncusClient incus) {
        return tryAutoRestart(incus, BuildOutput.bound());
    }

    /**
     * Restart an unhealthy proxy service: its progress as notes to {@code out}, why it failed as
     * warnings, and the refusal before init as an error.
     */
    public static boolean tryAutoRestart(IncusClient incus, Output out) {
        return tryAutoRestart(incus, BridgeRead.of(incus), out);
    }

    private static boolean tryAutoRestart(IncusClient incus, BridgeRead bridge, Output out) {
        if (!ProxyService.isInstalled()) return false;
        var addr = healthAddress(bridge);
        out.note("Proxy is not reachable, restarting service");
        // A restart refused until init runs has said why, and has nothing to wait for.
        var restarted = ProxyService.restartIfUnhealthy(addr, out);
        if (!restarted && !Environment.hasBeenInitialized()) return false;
        return awaitRestart(restarted, RESTART_WAIT, () -> isHealthy(addr), ProxyService::failedWithConfigError,
                Thread::sleep, out);
    }

    /** How long {@link #tryAutoRestart} waits for the restarted proxy to answer. */
    private static final Duration RESTART_WAIT = Duration.ofSeconds(15);

    /**
     * Wait for the proxy after {@link #tryAutoRestart}'s restart, asking {@code healthy} as
     * {@link #poll} does for up to {@code limit}. Only a restart that happened is said to have
     * happened (#2542): after a failed one, which has warned already, a proxy that comes up anyway is
     * said to answer, and one that does not gets no second warning, a configuration error aside.
     */
    static boolean awaitRestart(boolean restarted, Duration limit, BooleanSupplier healthy,
                                BooleanSupplier configError, Pause pause, Output out) {
        if (poll(limit, healthy, pause)) {
            invalidateCache();
            out.note(restarted ? "The proxy service restarted and answers." : "The proxy answers now.");
            return true;
        }
        if (Thread.currentThread().isInterrupted()) return false;
        if (configError.getAsBoolean()) {
            out.warn("The proxy service did not start: its configuration has a problem (exit " + ProxyService.EXIT_CONFIG + ").",
                    "See why with: systemctl --user status " + Environment.PROXY_SERVICE_NAME);
        } else if (restarted) {
            out.warn(literal("The proxy service restarted, but it does not answer."), each(ProxyService.notResponding()));
        }
        // A restart that failed has warned already, with where to look and how to start it again
        // (ProxyService.notRestartedAdvice): one outcome, one warning
        return false;
    }

    public static boolean waitForDns(IncusClient incus) {
        return waitForDns(incus, BuildOutput.bound());
    }

    /** How long the proxy may take to set up its DNS overrides. */
    private static final int DNS_WAIT_SECONDS = 60;
    /** How much of that is waited without a note. */
    private static final Duration QUIET_DNS_WAIT = Duration.ofMillis(500);

    /**
     * Wait for the proxy's DNS overrides: progress as notes to {@code out}, a timeout as a warning.
     * A proxy that just started answers a moment before it has set them up, which is no news.
     */
    public static boolean waitForDns(IncusClient incus, Output out) {
        return waitForDns(BridgeRead.of(incus), out);
    }

    private static boolean waitForDns(BridgeRead bridge, Output out) {
        return waitForDns(healthAddress(bridge), Thread::sleep, out);
    }

    static boolean waitForDns(String addr, Pause pause, Output out) {
        var last = new AtomicReference<HealthResult>();
        // A proxy that stops answering ends the wait as well, but not at one slow answer: it may still be starting
        BooleanSupplier settled = () -> {
            var result = checkHealth(addr);
            var previous = last.getAndSet(result);
            return result.healthy() ? result.dnsConfigured() : previous != null && !previous.healthy();
        };
        var announced = false;
        if (!poll(QUIET_DNS_WAIT, settled, pause)) {
            if (Thread.currentThread().isInterrupted()) return false;
            out.note("Waiting for proxy DNS configuration");
            announced = true;
            if (!poll(Duration.ofSeconds(DNS_WAIT_SECONDS).minus(QUIET_DNS_WAIT), settled, pause)) {
                if (Thread.currentThread().isInterrupted()) return false;
                out.warn("The proxy did not set up its DNS overrides within " + DNS_WAIT_SECONDS + " seconds.",
                        "Until it does, requests from instances reach their services without the credentials the proxy adds.");
                return false;
            }
        }
        if (!last.get().healthy()) return false;
        invalidateCache();
        if (announced) out.note("Proxy DNS overrides configured.");
        return true;
    }

    /** {@link #healthAddress(BridgeRead)}, or null when it cannot be determined. */
    private static String addressOrNull(BridgeRead bridge) {
        try {
            return healthAddress(bridge);
        } catch (Exception e) {
            return null;
        }
    }

    private static Reached warnIfDrifted(IncusClient incus, BridgeRead bridge) {
        String address;
        try {
            address = healthAddress(bridge);
        } catch (Exception e) {
            return Reached.UNKNOWN;
        }
        return warnIfDrifted(incus, address, null);
    }

    /**
     * Before the Mac's VM is started or restarted: a proxy of an older isx still running would
     * take the new VM's sockets, absent while it boots, for stale ones and remove them (an isx
     * from before the launcher, after {@code brew upgrade}, #2552). A drifted service is restarted
     * onto the installed proxy first, as any command that needs the proxy does; a proxy run by
     * hand is only warned about. Nothing on Linux, where the VM is not isx's.
     */
    public static void restartDriftedBeforeVmStart() {
        if (!dev.incusspawn.Platform.isMacOS()) return;
        warnIfDrifted(null, healthAddress((String) null), null);
    }

    /**
     * @param answered what the proxy at {@code address} has just answered, or null to ask it
     * @return where the proxy was reached and what it answered, without the answer when the
     *         proxy was restarted after it
     */
    private static Reached warnIfDrifted(IncusClient incus, String address, ProxyInfo answered) {
        ProxyInfo info = null;
        try {
            info = answered != null ? answered : fetchProxyInfo(address);
            var report = assessDrift(info);
            if (report.isEmpty()) return new Reached(address, info, null);
            // Asked silently: ProxyService.initComplete() reports an error, and the warning says what init does instead
            var initialized = Environment.hasBeenInitialized();
            var warning = driftWarning(info, report, ProxyService.isActive(), initialized);
            BuildOutput.warnBanner(line(warning.title()), each(warning.lines().toArray(String[]::new)));
            // Not a bare restart: the service files may still exec a binary from a previous
            // installation, and restarting that would leave the drift in place. Before init it
            // still runs, for the macOS halt of a plist whose binary is gone, and says nothing more.
            if (warning.reinstalls()) {
                ProxyService.reinstallIfChanged(incus, info, !initialized);
                // The cached answer is the old proxy's: the next check asks the restarted one
                invalidateCache();
                return new Reached(address, null, null);
            }
        } catch (Exception ignored) {}
        return new Reached(address, info, null);
    }

    /**
     * What a drifted proxy is warned with, and whether the service is then brought into line with
     * the installed binary, which restarts it once init has completed.
     */
    record DriftWarning(String title, List<String> lines, boolean reinstalls) {}

    /**
     * The warning for {@code report}'s drift, in a person's words (#2542): the title says what
     * differs, and the lines what isx does about it or what to run. {@code serviceActive} is
     * whether the proxy runs as the service, which isx restarts itself once {@code initComplete}.
     */
    static DriftWarning driftWarning(ProxyInfo info, DriftReport report, boolean serviceActive, boolean initComplete) {
        return driftWarning(info, report, serviceActive, initComplete, BuildInfo.instance());
    }

    static DriftWarning driftWarning(ProxyInfo info, DriftReport report, boolean serviceActive, boolean initComplete,
                                     BuildInfo cliInfo) {
        var lines = new ArrayList<String>();
        // As the report reads it: a proxy from before versioning reports no change of settings
        var settingsChanged = !checkToolProxyDrift(info).isEmpty();
        var otherBuild = !checkVersionDrift(info, cliInfo).isEmpty();
        String title;
        if (!otherBuild) {
            title = "The proxy is running with old settings";
        } else {
            title = "The isx proxy is from another isx version";
            // Worded here: the drift strings are a value of 'isx proxy status --format', which stays as it is
            lines.add(info.isLegacy() ? "It is from before isx recorded its versions."
                    : "Proxy is " + info.displayVersion() + " (" + shortSha(info.gitSha()) + "), isx is "
                            + cliInfo.displayVersion() + " (" + shortSha(cliInfo.gitSha()) + ").");
            if (settingsChanged) lines.add("Its settings are also out of date.");
        }
        var reinstalls = serviceActive && report.futileReason() == null;
        if (serviceActive && report.futileReason() != null) {
            lines.add(report.futileReason());
        } else if (reinstalls) {
            // Before init completes, isx restarts nothing here: on Linux init restarts a running
            // service once it has, and on a Mac the next command's drift check does
            lines.add(!initComplete ? "isx restarts the proxy service once 'isx init' completes."
                    : otherBuild ? "Restarting the proxy." : "Restarting it to load the new ones.");
        } else {
            lines.add(otherBuild ? "Restart the proxy:" : "Restart it to load the new ones:");
            lines.add(RESTART);
            if (!info.configDrifted()) {
                // A foreground proxy leaves no record of what it runs, so this cannot tell
                // whether a restart would help; say what to do if it does not.
                lines.add("If it is still from another version afterwards,");
                lines.add("install isx and isx-proxy from the same build.");
            }
        }
        return new DriftWarning(title, lines, reinstalls);
    }

    private static String textOrEmpty(JqValue node, String field) {
        var child = node.getField(field);
        return child.isString() ? child.asText() : "";
    }

    private static String shortSha(String sha) {
        return sha != null && sha.length() > 7 ? sha.substring(0, 7) : (sha != null ? sha : "");
    }
}
