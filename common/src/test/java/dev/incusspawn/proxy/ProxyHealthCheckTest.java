package dev.incusspawn.proxy;

import java.util.List;
import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.util.BuildOutput;
import com.sun.net.httpserver.HttpServer;
import dev.incusspawn.BuildInfo;
import dev.incusspawn.incus.IncusClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.*;
import static org.mockito.Mockito.*;

class ProxyHealthCheckTest {

    @Test
    void aCachedAnswerIsAskedAgainForDrift() throws Exception {
        // The second check within 2 s takes the first one's status from the cache, but the proxy
        // may have been replaced since, so its drift is judged from a new answer
        var incus = new dev.incusspawn.incus.FakeIncusDaemon()
                .network("incusbr0", java.util.Map.of("ipv4.address", "127.0.0.1/24")).client();
        try (var health = HealthEndpoint.serve()) {
            long started = System.nanoTime();
            assertTrue(ProxyHealthCheck.checkOrWarn(incus));
            assertEquals(1, health.asked(), "the first check judges drift from its own answer");
            assertTrue(ProxyHealthCheck.checkOrWarn(incus));
            // Past the cache's lifetime the second check asks anyway, and proves nothing
            assumeTrue(System.nanoTime() - started < java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(1500),
                    "both checks ran within the cache's lifetime");
            assertEquals(2, health.asked(), "a cache hit asks the proxy again for drift");
        }
    }

    @Test
    void aCachedAnswerOfAProxyStillRunningIsItsAnswerForDrift() throws Exception {
        // The process that answered still runs with the start time it had then: no other isx
        // replaced it, so the TUI's check at a branch's confirm is the branch's answer (#3378)
        var incus = new dev.incusspawn.incus.FakeIncusDaemon()
                .network("incusbr0", java.util.Map.of("ipv4.address", "127.0.0.1/24")).client();
        try (var health = HealthEndpoint.reportingPid(ProcessHandle.current().pid())) {
            long started = System.nanoTime();
            // The check whose answer may be reused, as the TUI's at a branch's confirm
            assertEquals(ProxyHealthCheck.ProxyStatus.RUNNING,
                    ProxyHealthCheck.check(incus, dev.incusspawn.incus.BridgeRead.of(incus)));
            assertTrue(ProxyHealthCheck.checkOrWarn(incus));
            assumeTrue(System.nanoTime() - started < java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(1500),
                    "both checks ran within the cache's lifetime");
            assertEquals(1, health.asked(), "the cached answer is the running proxy's");
        }
    }

    @Test
    void aCachedAnswerFromAnotherBridgeAddressIsNotThisFlowsAnswer() throws Exception {
        // The bridge moved within the cache's lifetime: the proxy is asked where this flow's read
        // of the bridge says it is, never judged by its answer at the old address
        assumeTrue(dev.incusspawn.Platform.isLinux(), "macOS asks the proxy on loopback, whatever the bridge");
        var daemon = new dev.incusspawn.incus.FakeIncusDaemon()
                .network("incusbr0", java.util.Map.of("ipv4.address", "127.0.0.1/24"));
        var incus = daemon.client();
        try (var health = HealthEndpoint.reportingPid(ProcessHandle.current().pid())) {
            long started = System.nanoTime();
            assertNotNull(ProxyHealthCheck.reachOrWarn(incus, dev.incusspawn.incus.BridgeRead.of(incus)));
            daemon.network("incusbr0", java.util.Map.of("ipv4.address", "127.0.0.2/24"));
            var reached = ProxyHealthCheck.reachOrWarn(incus, dev.incusspawn.incus.BridgeRead.of(incus));
            assumeTrue(System.nanoTime() - started < java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(1500),
                    "both checks ran within the cache's lifetime");
            assertEquals("127.0.0.2", reached.address());
            assertNull(reached.answer(), "nothing answers at the new address");
        }
    }

    @Test
    void aCachedAnswerNamingAProcessNoLongerRunningIsAskedAgainForDrift() throws Exception {
        // The proxy that answered has gone: another isx replaced it, and the new one is asked
        var gone = new ProcessBuilder("true").start();
        gone.waitFor();
        var incus = new dev.incusspawn.incus.FakeIncusDaemon()
                .network("incusbr0", java.util.Map.of("ipv4.address", "127.0.0.1/24")).client();
        try (var health = HealthEndpoint.reportingPid(gone.pid())) {
            long started = System.nanoTime();
            ProxyHealthCheck.check(incus, dev.incusspawn.incus.BridgeRead.of(incus));
            assertTrue(ProxyHealthCheck.checkOrWarn(incus));
            assumeTrue(System.nanoTime() - started < java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(1500),
                    "both checks ran within the cache's lifetime");
            assertEquals(2, health.asked(), "a cache hit for a gone process asks the proxy again");
        }
    }

    @Test
    void aReachedProxyIsSignalledByTheAnswersPidWithoutAskingAgain() throws Exception {
        var self = ProcessHandle.current().pid();
        try (var health = HealthEndpoint.reportingPid(self)) {
            var reached = ProxyHealthCheck.Reached.at("127.0.0.1", ProxyHealthCheck.fetchProxyInfo("127.0.0.1", 500));
            assertEquals(self, reached.pidToSignal());
            assertEquals(1, health.asked(), "the check's own answer names the PID");
        }
    }

    @Test
    void aPidWhoseProcessChangedIsAskedForAgain() throws Exception {
        // The proxy restarted after the check and another process took its PID: never signal that one
        var self = ProcessHandle.current().pid();
        var answer = new ProxyHealthCheck.ProxyInfo("1", "sha", "jvm", "", false, true, null, self);
        var reached = new ProxyHealthCheck.Reached("127.0.0.1", answer, java.time.Instant.EPOCH);
        try (var health = HealthEndpoint.reportingPid(4242)) {
            assertEquals(4242, reached.pidToSignal());
            assertEquals(1, health.asked());
        }
        try (var health = HealthEndpoint.reportingPid(4242)) {
            assertEquals(4242, new ProxyHealthCheck.Reached("127.0.0.1", null, null).pidToSignal(),
                    "a check that kept no answer asks the proxy where it reached it");
            assertEquals(1, health.asked());
        }
    }

    @Test
    void aProxyThatReportsNoPidIsLeftToItsPort() throws Exception {
        var answer = new ProxyHealthCheck.ProxyInfo("1", "sha", "jvm", "", false, true, null, -1);
        try (var health = HealthEndpoint.serve()) {
            assertEquals(-1, ProxyHealthCheck.Reached.at("127.0.0.1", answer).pidToSignal());
            assertEquals(0, health.asked(), "an older proxy reports no PID when asked again either");
        }
    }

    /** A 200 whose body is longer than the check reads is not a healthy proxy, never one read from a cut body. */
    @Test
    void anOversizedHealthAnswerIsNotAHealthyProxy() throws Exception {
        var info = dev.incusspawn.BuildInfo.instance();
        var json = "{\"status\":\"ok\",\"version\":\"" + info.version() + "\",\"gitSha\":\"" + info.gitSha()
                + "\",\"dnsConfigured\":true,\"pad\":\"" + "x".repeat(ProxyHealthCheck.MAX_HEALTH_BODY_BYTES) + "\"}";
        try (var health = HealthEndpoint.serving(json.getBytes(java.nio.charset.StandardCharsets.UTF_8))) {
            assertFalse(ProxyHealthCheck.checkHealth("127.0.0.1").healthy());
        }
        try (var health = HealthEndpoint.serve()) {
            assertTrue(ProxyHealthCheck.checkHealth("127.0.0.1").healthy(), "a proxy's own answer still is");
        }
    }

    @Test void resetAcknowledgementRequiresBothTheGenerationAndVerifierState() throws Exception {
        var body = new java.util.concurrent.atomic.AtomicReference<>("{\"generation\":\"new\",\"verifierHash\":\"wrong\"}");
        var requests = new java.util.concurrent.atomic.AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/credential-proofs", exchange -> {
            requests.incrementAndGet();
            assertEquals("GET", exchange.getRequestMethod());
            assertEquals("instance=box", exchange.getRequestURI().getQuery());
            var reply = body.get().getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            exchange.getResponseBody().write(reply);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            assertFalse(ProxyHealthCheck.awaitCredentialProofs("127.0.0.1", port, "box", "new", "expected", 150));
            body.set("{\"generation\":\"old\",\"verifierHash\":\"expected\"}");
            assertFalse(ProxyHealthCheck.awaitCredentialProofs("127.0.0.1", port, "box", "new", "expected", 150));
            body.set("{\"generation\":\"new\",\"verifierHash\":\"expected\"}");
            assertTrue(ProxyHealthCheck.awaitCredentialProofs("127.0.0.1", port, "box", "new", "expected", 500));
            body.set("not JSON");
            assertFalse(ProxyHealthCheck.awaitCredentialProofs("127.0.0.1", port, "box", "new", "expected", 150));
            assertTrue(requests.get() >= 4);
        } finally { server.stop(0); }
    }

    @AfterEach
    void clearCache() {
        ProxyHealthCheck.invalidateCache();
    }

    @Test
    void isHealthyReturnsTrueWhenServerResponds() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", exchange -> {
            var body = "{\"status\":\"ok\"}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            assertTrue(ProxyHealthCheck.isHealthy("127.0.0.1", port));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void isHealthyReturnsFalseWhenNothingListening() {
        assertFalse(ProxyHealthCheck.isHealthy("127.0.0.1", 1));
    }

    @Test
    void checkReturnsNotRunningWhenNoProxyNoDns() {
        assumeFalse(ProxyHealthCheck.isHealthy("127.0.0.1"),
                "A real proxy is running on localhost — cannot test NOT_RUNNING");
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("10.0.0.1/24");
        when(incus.networkConfigGet("incusbr0", "raw.dnsmasq")).thenReturn("");

        var status = ProxyHealthCheck.check(incus);
        assertEquals(ProxyHealthCheck.ProxyStatus.NOT_RUNNING, status);
    }

    @Test
    void checkReturnsStaleDnsWhenDnsOverridesPresent() {
        assumeFalse(ProxyHealthCheck.isHealthy("127.0.0.1"),
                "A real proxy is running on localhost — cannot test STALE_DNS");
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("10.0.0.1/24");
        when(incus.networkConfigGet("incusbr0", "raw.dnsmasq"))
                .thenReturn("address=/api.anthropic.com/10.0.0.1\naddress=/github.com/10.0.0.1");

        var status = ProxyHealthCheck.check(incus);
        assertEquals(ProxyHealthCheck.ProxyStatus.STALE_DNS, status);
    }

    @Test
    void aProxyStillListeningOnTheOldGatewayIsNotReportedAsNotRunning() throws Exception {
        // #919: incusbr0's address changed under a running proxy. Probing the new gateway finds
        // nothing, and the old address is gone from the bridge so it does not answer either,
        // but the proxy's socket on it is still there. 127.0.0.2 routes to lo but is not assigned.
        assertEquals(ProxyHealthCheck.ProxyStatus.STALE_GATEWAY, checkWithHealthListenerOn("127.0.0.2"));
    }

    @Test
    void aProxyOnAnAddressTheHostStillHasIsNotOnAnOldGateway() throws Exception {
        // A proxy started with --gateway-ip on another host address (#892): restarting it
        // would bind the same address again, so the restart advice would be wrong.
        assertEquals(ProxyHealthCheck.ProxyStatus.STALE_DNS, checkWithHealthListenerOn("127.0.0.1"));
    }

    @Test
    void aStaleForegroundProxyIsNotJoinedByTheService() {
        // The service would start beside it on the new gateway, and the stale proxy would write
        // its old address back into the bridge DNS on its next reload.
        var stale = ProxyHealthCheck.ProxyStatus.STALE_GATEWAY;
        assertFalse(ProxyHealthCheck.serviceRestartCanHelp(stale, true, () -> false));
        assertTrue(ProxyHealthCheck.serviceRestartCanHelp(stale, true, () -> true));
        assertFalse(ProxyHealthCheck.serviceRestartCanHelp(stale, false, () -> true));
        // A proxy that is down is started whether or not the service was active, without asking.
        for (var down : java.util.List.of(ProxyHealthCheck.ProxyStatus.NOT_RUNNING, ProxyHealthCheck.ProxyStatus.STALE_DNS)) {
            assertTrue(ProxyHealthCheck.serviceRestartCanHelp(down, true,
                    () -> fail("a stopped proxy must not cost an is-active query")));
            assertFalse(ProxyHealthCheck.serviceRestartCanHelp(down, false, () -> true));
        }
    }

    /** The status with the bridge at 10.0.0.1, its overrides at {@code ip}, and a socket on that health port. */
    private static ProxyHealthCheck.ProxyStatus checkWithHealthListenerOn(String ip) throws Exception {
        assumeTrue(Files.isReadable(Path.of("/proc/net/tcp")), "needs Linux /proc");
        assumeFalse(ProxyHealthCheck.isHealthy("127.0.0.1"), "A real proxy is running on localhost");
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("10.0.0.1/24");
        when(incus.networkConfigGet("incusbr0", "raw.dnsmasq"))
                .thenReturn(BridgeDns.render("", Set.of("github.com"), ip));
        try (var listener = new ServerSocket()) {
            try {
                listener.bind(new InetSocketAddress(ip, ProxyConfig.DEFAULT_HEALTH_PORT));
            } catch (IOException e) {
                assumeTrue(false, "cannot bind " + ip + ":" + ProxyConfig.DEFAULT_HEALTH_PORT);
            }
            return ProxyHealthCheck.check(incus);
        }
    }

    @Test
    void listensOnReadsListenersFromBothTables(@TempDir Path procNet)
            throws Exception {
        assumeTrue(java.nio.ByteOrder.nativeOrder() == java.nio.ByteOrder.LITTLE_ENDIAN,
                "the fixture is in little-endian word order");
        var header = "  sl  local_address rem_address   st tx_queue rx_queue tr tm->when retrnsmt   uid  timeout inode\n";
        Files.writeString(procNet.resolve("tcp"), header
                + "   0: 0200000A:4A37 00000000:0000 0A 00000000:00000000 00:00000000 00000000  1000        0 1\n"
                + "   1: 0300000A:4A37 0100000A:D431 01 00000000:00000000 00:00000000 00000000  1000        0 2\n");
        Files.writeString(procNet.resolve("tcp6"), header
                + "   0: 0000000000000000FFFF00000400000A:4A37 00000000000000000000000000000000:0000 0A"
                + " 00000000:00000000 00:00000000 00000000  1000        0 3\n");

        assertTrue(ProxyHealthCheck.listensOn("10.0.0.2", 0x4A37, procNet));
        assertTrue(ProxyHealthCheck.listensOn("10.0.0.4", 0x4A37, procNet), "dual-stack socket in tcp6");
        assertFalse(ProxyHealthCheck.listensOn("10.0.0.3", 0x4A37, procNet), "established, not listening");
        assertFalse(ProxyHealthCheck.listensOn("10.0.0.2", 18080, procNet));
        assertFalse(ProxyHealthCheck.listensOn("::", 0x4A37, procNet));
        assertFalse(ProxyHealthCheck.listensOn("not-an-ip", 0x4A37, procNet));
        assertFalse(ProxyHealthCheck.listensOn("10.0.0.2", 0x4A37, procNet.resolve("absent")));
    }

    @Test
    void overridesStillPointingAtTheCurrentGatewayAreStaleDns() {
        // Nothing listens there, so the proxy is down, not bound elsewhere.
        assumeFalse(ProxyHealthCheck.isHealthy("127.0.0.1"),
                "A real proxy is running on localhost — cannot test STALE_DNS");
        var incus = mock(IncusClient.class);
        when(incus.networkConfigGet("incusbr0", "ipv4.address")).thenReturn("10.0.0.1/24");
        when(incus.networkConfigGet("incusbr0", "raw.dnsmasq")).thenReturn(BridgeDns.render(
                "", Set.of("github.com"), "10.0.0.1"));
        assertEquals(ProxyHealthCheck.ProxyStatus.STALE_DNS, ProxyHealthCheck.check(incus));
    }

    private static String refusal(ProxyHealthCheck.ProxyStatus status) {
        return String.join("\n", ProxyHealthCheck.refusal(status));
    }

    @Test
    void aRefusalContainsAnActionableCommand() {
        var notRunning = refusal(ProxyHealthCheck.ProxyStatus.NOT_RUNNING);
        assertTrue(notRunning.contains("isx proxy"));
        assertTrue(notRunning.contains("not running"));

        var staleDns = refusal(ProxyHealthCheck.ProxyStatus.STALE_DNS);
        assertTrue(staleDns.contains("isx proxy"));
        assertTrue(staleDns.contains("cannot reach the sites it serves"));

        var staleGateway = refusal(ProxyHealthCheck.ProxyStatus.STALE_GATEWAY);
        assertTrue(staleGateway.contains("isx proxy stop && isx proxy start"));
        assertFalse(staleGateway.contains("not running"));
    }

    /** Plain text in any session: the banner styles its title, and the TUI's log keeps the lines as given. */
    @Test
    void aRefusalIsPlainText() {
        for (var status : ProxyHealthCheck.ProxyStatus.values()) {
            var text = refusal(status);
            assertEquals(BuildOutput.stripAnsi(text), text, status.name());
            assertTrue(text.chars().noneMatch(c -> c == 0x1b), status.name());
        }
    }

    /**
     * A banner prints its lines as they are, under a 60-column rule, and the TUI's error dialog
     * wraps them to its width, so every line fits the rule (#2542).
     */
    @Test
    void anExplanationFitsTheBanner() {
        for (var status : ProxyHealthCheck.ProxyStatus.values()) {
            for (var line : ProxyHealthCheck.explanation(status)) {
                assertTrue(line.length() <= 60, status + ": " + line);
            }
        }
    }

    /** Only macOS has a VM and an 'isx vm': Linux's text names neither (#2542). */
    @Test
    void waitingForDnsNamesTheVmOnlyOnMacOs() {
        var linux = String.join("\n", ProxyHealthCheck.waitingForDns(false));
        assertFalse(linux.contains("VM"), linux);
        assertFalse(linux.contains("isx vm"), linux);
        assertTrue(linux.contains("isx proxy status"), linux);
        var macOS = String.join("\n", ProxyHealthCheck.waitingForDns(true));
        assertTrue(macOS.contains("isx vm status"), macOS);
        for (var line : ProxyHealthCheck.waitingForDns(true)) assertTrue(line.length() <= 60, line);
    }

    @Test
    void aRunningProxyRefusesNothing() {
        assertEquals(List.of(), ProxyHealthCheck.refusal(ProxyHealthCheck.ProxyStatus.RUNNING));
    }

    @Test
    void parseProxyInfoExtractsAllFields() {
        var info = ProxyHealthCheck.parseProxyInfo(
                "{\"status\":\"ok\",\"version\":\"0.1.10\",\"gitSha\":\"abc1234\",\"runtime\":\"native (GraalVM 23.1)\",\"caFingerprint\":\"deadbeef\"}");
        assertEquals("0.1.10", info.version());
        assertEquals("0.1.10", info.displayVersion(), "older proxies fall back to their POM version");
        assertEquals("abc1234", info.gitSha());
        assertEquals("native (GraalVM 23.1)", info.runtime());
        assertEquals("deadbeef", info.caFingerprint());
        assertFalse(info.isLegacy());
    }

    @Test
    void parseProxyInfoKeepsDisplayAndPomVersionsSeparate() {
        var info = ProxyHealthCheck.parseProxyInfo("""
                {"status":"ok","version":"0.0.0-SNAPSHOT","displayVersion":"1.2.3+5","gitSha":"abc1234"}
                """);
        assertEquals("0.0.0-SNAPSHOT", info.version());
        assertEquals("1.2.3+5", info.displayVersion());
        assertEquals("abc1234", info.gitSha());
    }

    @Test
    void parseProxyInfoReadsTheUnboundExposedHostPorts() {
        assertEquals(List.of(22, 11434), ProxyHealthCheck.parseProxyInfo("""
                {"status":"ok","unboundHostPorts":[22,11434,0,"x",70000]}
                """).unboundHostPorts(), "a value no port can be is passed over");
        assertEquals(List.of(), ProxyHealthCheck.parseProxyInfo("{\"status\":\"ok\"}").unboundHostPorts());
    }

    @Test
    void parseProxyInfoHandlesOldFormat() {
        var info = ProxyHealthCheck.parseProxyInfo("{\"status\":\"ok\"}");
        assertEquals("", info.version());
        assertEquals("", info.displayVersion());
        assertEquals("", info.gitSha());
        assertEquals("", info.runtime());
        assertTrue(info.isLegacy());
    }

    @Test
    void parseProxyInfoHandlesMalformedJson() {
        var info = ProxyHealthCheck.parseProxyInfo("not json at all");
        assertTrue(info.isLegacy());
    }

    @Test
    void checkVersionDriftReturnsEmptyWhenMatching() {
        var cliInfo = BuildInfo.instance();
        var proxyInfo = new ProxyHealthCheck.ProxyInfo(cliInfo.version(), cliInfo.gitSha(), cliInfo.runtime(),
                "somefp", false, true, "", -1, "1.2.3+5");
        assertEquals("", ProxyHealthCheck.checkVersionDrift(proxyInfo));
    }

    @Test
    void checkVersionDriftStillDetectsADifferentCommitWithTheSameDisplayVersion() {
        var cliInfo = BuildInfo.instance();
        var proxyInfo = new ProxyHealthCheck.ProxyInfo(cliInfo.version(), "other-commit", cliInfo.runtime(),
                "somefp", false, true, "", -1, cliInfo.displayVersion());
        assertFalse(ProxyHealthCheck.checkVersionDrift(proxyInfo).isEmpty());
    }

    @Test
    void checkVersionDriftDetectsMismatch() {
        var proxyInfo = new ProxyHealthCheck.ProxyInfo("0.0.1", "old1234567", "JVM", "somefp", false, true, "");
        var drift = ProxyHealthCheck.checkVersionDrift(proxyInfo);
        assertFalse(drift.isEmpty());
        assertTrue(drift.contains("0.0.1"));
    }

    @Test
    void checkVersionDriftNamesEachSnapshotByItsDisplayVersion() {
        // #2007: every snapshot's POM version is 0.0.0-SNAPSHOT, so only the display version tells them apart.
        var cli = new BuildInfo("0.0.0-SNAPSHOT", "cli1234567", "JVM", "1.2.3+5");
        var proxyInfo = new ProxyHealthCheck.ProxyInfo("0.0.0-SNAPSHOT", "old1234567", "JVM",
                "somefp", false, true, "", -1, "1.2.3+4");
        assertEquals("Proxy is 1.2.3+4 (old1234), CLI is 1.2.3+5 (cli1234).",
                ProxyHealthCheck.checkVersionDrift(proxyInfo, cli));
    }

    @Test
    void checkVersionDriftDetectsLegacy() {
        var proxyInfo = new ProxyHealthCheck.ProxyInfo("", "", "", "", false, true, "");
        var drift = ProxyHealthCheck.checkVersionDrift(proxyInfo);
        assertTrue(drift.contains("pre-versioning"));
    }

    @Test
    void checkVersionDriftReturnsEmptyForNull() {
        assertEquals("", ProxyHealthCheck.checkVersionDrift(null));
    }

    @Test
    void proxyInfoIsLegacyWhenVersionEmpty() {
        assertTrue(new ProxyHealthCheck.ProxyInfo("", "sha", "runtime", "fp", false, true, "").isLegacy());
        assertTrue(new ProxyHealthCheck.ProxyInfo(null, "sha", "runtime", "fp", false, true, "").isLegacy());
        assertFalse(new ProxyHealthCheck.ProxyInfo("1.0", "sha", "runtime", "fp", false, true, "").isLegacy());
    }

    @Test
    void parseProxyInfoDefaultsDnsConfiguredToTrueWhenMissing() {
        var info = ProxyHealthCheck.parseProxyInfo("{\"status\":\"ok\",\"version\":\"0.2.5\"}");
        assertTrue(info.dnsConfigured());
    }

    @Test
    void parseProxyInfoReadsDnsConfiguredFalse() {
        var info = ProxyHealthCheck.parseProxyInfo(
                "{\"status\":\"ok\",\"version\":\"0.2.5\",\"dnsConfigured\":false}");
        assertFalse(info.dnsConfigured());
    }

    @Test
    void parseProxyInfoReadsDnsConfiguredTrue() {
        var info = ProxyHealthCheck.parseProxyInfo(
                "{\"status\":\"ok\",\"version\":\"0.2.5\",\"dnsConfigured\":true}");
        assertTrue(info.dnsConfigured());
    }

    @Test
    void parseProxyInfoReadsAuthError() {
        var info = ProxyHealthCheck.parseProxyInfo(
                "{\"status\":\"ok\",\"version\":\"0.2.5\",\"authError\":\"gcloud token expired\"}");
        assertTrue(info.hasAuthError());
        assertEquals("gcloud token expired", info.authError());
    }

    @Test
    void authRemediationHintDistinguishesVertexFromOauth() {
        var vertex = new ProxyHealthCheck.ProxyInfo("1.0", "", "", "", false, true,
                "gcloud auth print-access-token failed (exit 1): ERROR");
        assertEquals("gcloud auth login", vertex.authRemediationHint());

        var oauth = new ProxyHealthCheck.ProxyInfo("1.0", "", "", "", false, true,
                "Claude OAuth token rejected (HTTP 401).");
        assertEquals("isx account add claude", oauth.authRemediationHint());

        // Neither: what it is not known, so the whole setup is offered, as before
        var other = new ProxyHealthCheck.ProxyInfo("1.0", "", "", "", false, true,
                "Vertex authentication check failed");
        assertEquals("isx init", other.authRemediationHint());
    }

    @Test
    void parseProxyInfoNoAuthErrorWhenAbsent() {
        var info = ProxyHealthCheck.parseProxyInfo(
                "{\"status\":\"ok\",\"version\":\"0.2.5\"}");
        assertFalse(info.hasAuthError());
    }

    @Test
    void parseProxyInfoRejectsMalformedDnsConfigured() {
        // String "false" should be rejected (not a boolean), defaulting to false
        var info1 = ProxyHealthCheck.parseProxyInfo(
                "{\"status\":\"ok\",\"version\":\"0.2.5\",\"dnsConfigured\":\"false\"}");
        assertFalse(info1.dnsConfigured());

        // Number 0 should be rejected (not a boolean), defaulting to false
        var info2 = ProxyHealthCheck.parseProxyInfo(
                "{\"status\":\"ok\",\"version\":\"0.2.5\",\"dnsConfigured\":0}");
        assertFalse(info2.dnsConfigured());

        // Number 1 should be rejected (not a boolean), defaulting to false
        var info3 = ProxyHealthCheck.parseProxyInfo(
                "{\"status\":\"ok\",\"version\":\"0.2.5\",\"dnsConfigured\":1}");
        assertFalse(info3.dnsConfigured());
    }

    @Test
    void parsesTheReportedPid() {
        var info = ProxyHealthCheck.parseProxyInfo("{\"status\":\"ok\",\"version\":\"1.0\",\"pid\":4242}");
        assertEquals(4242, info.pid());
    }

    @Test
    void aProxyThatReportsNoPidReadsAsUnknown() {
        // Older proxies, and any response a container gets, have no pid.
        assertEquals(-1, ProxyHealthCheck.parseProxyInfo("{\"status\":\"ok\",\"version\":\"1.0\"}").pid());
        assertEquals(-1, ProxyHealthCheck.parseProxyInfo("not json").pid());
    }

    private static final DriftRestartRecord.Stamp TRIED =
            new DriftRestartRecord.Stamp("0.0.2", "cli7654321", "/opt/isx-proxy", 1000L, 42L);

    private static ProxyHealthCheck.ProxyInfo running(String version, String sha, boolean configDrifted) {
        return new ProxyHealthCheck.ProxyInfo(version, sha, "JVM", "fp", configDrifted, true, "");
    }

    @Test
    void versionDriftRestartsOnceOntoAnInstalledBinary() {
        var report = ProxyHealthCheck.assessDrift(running("0.0.1", "old1234567", false), () -> null);
        assertFalse(report.isEmpty());
        assertNull(report.futileReason());
        assertTrue(report.restartHelps());
    }

    @Test
    void versionDriftThatSurvivedARestartOntoTheSameBinaryDoesNotRestartAgain() {
        // The #798 loop: the installed proxy is not this CLI's build, so every restart
        // brought the same drift straight back.
        var report = ProxyHealthCheck.assessDrift(running("0.0.1", "old1234567", false), () -> TRIED);
        assertFalse(report.restartHelps());
        assertTrue(report.futileReason().contains("/opt/isx-proxy"));
    }

    @Test
    void configDriftAlwaysRestartsWithoutReadingTheRecord() {
        var report = ProxyHealthCheck.assessDrift(running("0.0.1", "old1234567", true),
                () -> fail("config drift must not read the record"));
        assertTrue(report.restartHelps());
    }

    @Test
    void aLegacyProxyAlwaysRestarts() {
        var report = ProxyHealthCheck.assessDrift(running("", "", false), () -> TRIED);
        assertTrue(report.restartHelps());
    }

    @Test
    void noDriftNeverReadsTheRecord() {
        var cli = BuildInfo.instance();
        var report = ProxyHealthCheck.assessDrift(running(cli.version(), cli.gitSha(), false),
                () -> fail("no drift must not read the record"));
        assertTrue(report.isEmpty());
        assertFalse(report.restartHelps());
        assertTrue(ProxyHealthCheck.assessDrift(null, () -> TRIED).isEmpty());
    }

    /** A refusal is a banner of the bound output, which the TUI's copying binding keeps in its log of a branch (#1703). */
    @Test
    void aRefusalIsABannerOfTheBoundOutput() {
        var out = RecordingOutput.during(() -> ProxyHealthCheck.warnRefusal(ProxyHealthCheck.ProxyStatus.NOT_RUNNING));

        var banners = out.events(RecordingOutput.Kind.WARN_BANNER);
        assertEquals(1, banners.size(), out.events()::toString);
        assertEquals("The isx proxy is not running.", banners.getFirst().msg());
        assertTrue(banners.getFirst().details().contains("Then re-run this command."), banners.getFirst().details()::toString);
    }

    /**
     * A proxy that started before config.yaml changed is warned of in a person's words, which
     * fit init's frame: "Proxy drift detected: (config has changed since the proxy started)" was
     * 66 columns, a fragment, and a word the flow never used (#2542, seen on a Mac).
     */
    @Test
    void aConfigChangeIsWarnedOfInAPersonsWords() {
        var info = new ProxyHealthCheck.ProxyInfo(BuildInfo.instance().version(), BuildInfo.instance().gitSha(),
                "native", "", true, true, "");
        var report = new ProxyHealthCheck.DriftReport(List.of("(config has changed since the proxy started)"), null);

        var restarted = ProxyHealthCheck.driftWarning(info, report, true, true);
        assertEquals("The proxy is running with old settings", restarted.title());
        assertEquals(List.of("Restarting it to load the new ones."), restarted.lines());
        assertTrue(restarted.reinstalls());
        for (var line : restarted.lines()) assertTrue(line.length() <= 62 - 4, line);
        assertTrue(restarted.title().length() <= 62 - 4, restarted.title());

        // Before init completes the service is not restarted, and the warning says isx init restarts it
        var notInitialized = ProxyHealthCheck.driftWarning(info, report, true, false);
        assertEquals(List.of("isx restarts the proxy service once 'isx init' completes."), notInitialized.lines());
        assertTrue(notInitialized.reinstalls());

        var byHand = ProxyHealthCheck.driftWarning(info, report, false, true);
        assertEquals(List.of("Restart it to load the new ones:", "  isx proxy stop && isx proxy start"), byHand.lines());
        assertFalse(byHand.reinstalls());
    }

    /**
     * Another version is named as one, with both versions and "isx" for the CLI, while the drift
     * string a script reads keeps "CLI"; a futile restart is not promised.
     */
    @Test
    void anotherVersionIsNamedWithBothVersions() {
        var info = new ProxyHealthCheck.ProxyInfo("0.9", "abcdef0123", "native", "", false, true, "");
        var cli = new BuildInfo("1.0", "1234567890", "native");
        var report = new ProxyHealthCheck.DriftReport(List.of("Proxy is 0.9 (abcdef0), CLI is 1.0 (1234567)."), "Restarting again cannot help.");

        var warning = ProxyHealthCheck.driftWarning(info, report, true, true, cli);
        assertEquals("The isx proxy is from another isx version", warning.title());
        assertEquals(List.of("Proxy is 0.9 (abcdef0), isx is 1.0 (1234567).", "Restarting again cannot help."), warning.lines());
        assertFalse(warning.reinstalls());
        assertEquals("Proxy is 0.9 (abcdef0), CLI is 1.0 (1234567).", ProxyHealthCheck.checkVersionDrift(info, cli));

        var restarted = ProxyHealthCheck.driftWarning(info, new ProxyHealthCheck.DriftReport(report.drifts(), null), true, true, cli);
        assertEquals(List.of("Proxy is 0.9 (abcdef0), isx is 1.0 (1234567).", "Restarting the proxy."), restarted.lines());
    }

    /** A restart that failed has already said so: the wait after it never claims it happened (#2542). */
    @Test
    void aFailedRestartIsNotSaidToHaveRestarted() {
        var out = new RecordingOutput();

        assertFalse(ProxyHealthCheck.awaitRestart(false, Duration.ZERO, () -> false, () -> false, NO_PAUSE, out));

        assertEquals(List.of(), out.events(RecordingOutput.Kind.WARN), "the failed restart has warned already");
    }

    /** A proxy that comes up after a failed restart, as systemd's own Restart= can bring it, answers: it was not restarted here. */
    @Test
    void aProxyAnsweringAfterAFailedRestartIsNotSaidToHaveRestarted() {
        var out = new RecordingOutput();

        assertTrue(ProxyHealthCheck.awaitRestart(false, Duration.ZERO, () -> true, () -> false, NO_PAUSE, out));

        assertEquals(List.of("The proxy answers now."),
                out.events(RecordingOutput.Kind.NOTE).stream().map(RecordingOutput.Event::msg).toList());
    }

    @Test
    void aRestartThatHappenedButDoesNotAnswerSaysItRestarted() {
        var out = new RecordingOutput();

        assertFalse(ProxyHealthCheck.awaitRestart(true, Duration.ZERO, () -> false, () -> false, NO_PAUSE, out));

        assertEquals(List.of("The proxy service restarted, but it does not answer."),
                out.events(RecordingOutput.Kind.WARN).stream().map(RecordingOutput.Event::msg).toList());
    }

    private static final ProxyHealthCheck.Pause NO_PAUSE =
            millis -> fail("paused " + millis + " ms, though nothing was left to wait for");

    /** A person may wait for the restart, and the proxy answers within milliseconds (#3746). */
    @Test
    void aRestartedProxyIsAskedBeforeAnyPause() {
        assertTrue(ProxyHealthCheck.awaitRestart(true, Duration.ofSeconds(15), () -> true, () -> false, NO_PAUSE,
                new RecordingOutput()));
    }

    @Test
    void thePausesGrowUpToHalfASecondAndEndAtTheLimit() {
        var pauses = new ArrayList<Long>();

        assertFalse(ProxyHealthCheck.poll(Duration.ofSeconds(2), () -> false, pauses::add));

        assertEquals(List.of(10L, 20L, 40L, 80L, 160L, 320L, 500L, 500L, 370L), pauses);
    }

    /**
     * Asked at once, a restarted proxy answers before its DNS is set up: that wait starts with a
     * short pause too, and is not worth a line (#3746).
     */
    @Test
    void dnsSetUpRightAfterTheFirstAnswerIsWaitedForBrieflyAndSilently() throws Exception {
        var out = new RecordingOutput();
        var pauses = new ArrayList<Long>();
        try (var health = HealthEndpoint.dnsConfiguredFromAnswer(3)) {
            assertTrue(ProxyHealthCheck.waitForDns("127.0.0.1", pauses::add, out));
            assertEquals(3, health.asked());
        }
        assertEquals(List.of(10L, 20L), pauses);
        assertEquals(List.of(), out.events());
    }

    /** A proxy still starting on a busy host may miss one check's time limit, and is ready a moment later (#3746). */
    @Test
    void oneFailedCheckDoesNotEndTheWaitForDns() throws Exception {
        try (var health = HealthEndpoint.dnsConfiguredFromAnswer(3, 2)) {
            assertTrue(ProxyHealthCheck.waitForDns("127.0.0.1", millis -> {}, new RecordingOutput()));
            assertEquals(3, health.asked());
        }
    }

    @Test
    void twoFailedChecksInARowEndTheWaitForDns() throws Exception {
        try (var health = HealthEndpoint.dnsConfiguredFromAnswer(6, 2, 4, 5)) {
            assertFalse(ProxyHealthCheck.waitForDns("127.0.0.1", millis -> {}, new RecordingOutput()));
            assertEquals(5, health.asked());
        }
    }

    @Test
    void aLongWaitForDnsSaysWhatItWaitsFor() throws Exception {
        var out = new RecordingOutput();
        try (var health = HealthEndpoint.dnsConfiguredFromAnswer(12)) {
            assertTrue(ProxyHealthCheck.waitForDns("127.0.0.1", millis -> {}, out));
        }
        assertEquals(List.of("Waiting for proxy DNS configuration", "Proxy DNS overrides configured."),
                out.events().stream().map(RecordingOutput.Event::msg).toList());
    }

    @Test
    void getRefusesResponseBodyExceedingLimit() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", exchange -> {
            var payload = "x".repeat(256).getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            try (var os = exchange.getResponseBody()) {
                os.write(payload);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            assertEquals(256, ProxyHealthCheck.get("127.0.0.1", port, "/health", 2000, 256).body().length());
            assertThrows(IOException.class, () -> ProxyHealthCheck.get("127.0.0.1", port, "/health", 2000, 128));
        } finally {
            server.stop(0);
        }
    }
}
