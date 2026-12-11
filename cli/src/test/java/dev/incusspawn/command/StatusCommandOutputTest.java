package dev.incusspawn.command;

import dev.incusspawn.BuildInfo;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.proxy.ProxyConfig;
import dev.incusspawn.proxy.ProxyHealthCheck.ProxyInfo;
import dev.incusspawn.proxy.ProxyHealthCheck.ProxyStatus;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code isx proxy status} and {@code isx vm status} off a terminal (#1037): the report is the
 * result and goes to stdout whatever it says, and the exit code is what a script checks.
 */
@ExtendWith(IsolatedHome.class)
class StatusCommandOutputTest {

    private final ByteArrayOutputStream out = new ByteArrayOutputStream();
    private final PrintStream outStream = new PrintStream(out, true, StandardCharsets.UTF_8);

    /** A running proxy's report is the command's result: its state, then one aligned field a line. */
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"1.2.3+5", " "})
    void aRunningProxyIsReportedAsResults(String displayVersion) {
        var build = BuildInfo.instance();
        var info = new ProxyInfo(build.version(), build.gitSha(), "native",
                null, false, true, null, -1, displayVersion);
        var recorded = new RecordingOutput();
        var expectedVersion = displayVersion == null || displayVersion.isBlank() ? build.version() : displayVersion;

        assertEquals(0, ProxyCommand.Status.reportRunning(ProxyStatus.RUNNING, info, "10.0.0.1", null, true, false,
                recorded.results()));
        assertEquals(List.of(
                "Proxy is running.",
                "  Version:         " + expectedVersion + " (" + build.gitSha() + ")",
                "  Runtime:         native",
                "  DNS overrides:   active",
                "  Health endpoint: http://10.0.0.1:" + ProxyConfig.DEFAULT_HEALTH_PORT + "/health",
                "  MITM port:       " + ProxyConfig.DEFAULT_MITM_PORT,
                "  Managed by:      systemd (incus-spawn-proxy.service)"), recorded.resultLines());
        assertEquals(recorded.resultLines(), recorded.lines(), "nothing but the report");
    }

    /** A proxy that cannot read Incus injects no credentials, and its report says so with why (#2386). */
    @Test
    void aProxyThatCannotReadIncusSaysCredentialsAreNotInjected() {
        var build = BuildInfo.instance();
        var info = new ProxyInfo(build.version(), build.gitSha(), "native", null, false, true, null, -1,
                build.version(), List.of(), "vsock socket exists but the Incus API did not answer\nThe VM may still be booting.");
        var recorded = new RecordingOutput();

        assertEquals(0, ProxyCommand.Status.reportRunning(ProxyStatus.RUNNING, info, "10.0.0.1", null, true, false,
                recorded.results()), "the proxy runs and serves; the exit code is unchanged");
        var lines = recorded.resultLines();
        var flag = lines.indexOf("  >>> Credentials are not injected: the proxy cannot read the instance list from Incus.");
        assertTrue(flag > 0, lines.toString());
        assertEquals("      vsock socket exists but the Incus API did not answer", lines.get(flag + 1));
        assertEquals("      The VM may still be booting.", lines.get(flag + 2));
        assertEquals("vsock socket exists but the Incus API did not answer\nThe VM may still be booting.",
                ProxyCommand.Status.record(ProxyStatus.RUNNING, info, "10.0.0.1", true, "systemd", null).get("incus_error"));
    }

    /** A proxy that could not read config.yaml serves no accounts, and its report says so with why (#2848). */
    @Test
    void aProxyWithoutItsConfigSaysItAddsNoCredentials() {
        var build = BuildInfo.instance();
        var info = new ProxyInfo(build.version(), build.gitSha(), "native", null, false, true, null, -1,
                build.version(), List.of(), "", "config.yaml:5: duplicate key 'searchPaths'");
        var recorded = new RecordingOutput();

        assertEquals(0, ProxyCommand.Status.reportRunning(ProxyStatus.RUNNING, info, "10.0.0.1", null, true, false,
                recorded.results()));
        var lines = recorded.resultLines();
        var flag = lines.indexOf("  >>> " + dev.incusspawn.proxy.ProxyHealthCheck.CONFIG_UNREADABLE + ":");
        assertTrue(flag > 0, lines.toString());
        assertEquals("      config.yaml:5: duplicate key 'searchPaths'", lines.get(flag + 1));
        assertEquals("config.yaml:5: duplicate key 'searchPaths'",
                ProxyCommand.Status.record(ProxyStatus.RUNNING, info, "10.0.0.1", true, "systemd", null).get("config_unreadable"));
    }

    @Test
    void proxyDownIsReportedOnStdoutWithItsExitCode() {
        assertEquals(1, ProxyCommand.Status.reportDown(ProxyStatus.NOT_RUNNING, false, false, outStream));
        assertEquals(2, ProxyCommand.Status.reportDown(ProxyStatus.STALE_DNS, true, false, outStream));
        assertEquals(3, ProxyCommand.Status.reportDown(ProxyStatus.STALE_GATEWAY, true, true, outStream));
        assertEquals("""
                Proxy is not running.
                Start it with: isx proxy start
                Or install as a service: isx proxy install
                Proxy is not running, but DNS overrides are still active.
                Start the proxy to restore connectivity: isx proxy start
                Proxy is running, but on an old address of incusbr0 that instances cannot reach.
                Restart it to bind the current address: isx proxy restart
                """, out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void vmStatusFailsWhenIncusIsUnreachable() {
        var unreachable = new IncusClient() {
            @Override public String checkConnectivity() { return "no socket"; }
        };
        var recorded = new RecordingOutput();
        assertEquals(1, VmCommand.Status.report("VM not running", unreachable, recorded));
        assertEquals(List.of(
                new RecordingOutput.Event(RecordingOutput.Kind.RESULT, "VM not running"),
                new RecordingOutput.Event(RecordingOutput.Kind.ERROR, "Incus not reachable: no socket")), recorded.events());
    }

    /**
     * The kernel log and uptime {@code isx vm status} shows are what a running instance's root
     * printed, so they are shown as text that cannot drive the terminal (#3159).
     */
    @Test
    void vmStatusShowsGuestTextThatCannotDriveTheTerminal() {
        var daemon = new FakeIncusDaemon()
                .instance("box", "container", "Running", Map.of())
                .execOutput("dmesg", "\033]0;owned\007\033[2Jkernel line\nprogress\rsecond line\n")
                .execOutput("/proc/uptime", "\033[2J3600.5 7200.1\n");
        var recorded = new RecordingOutput();
        assertEquals(0, VmCommand.Status.report("VM running", daemon.client(), recorded));
        var shown = String.join("\n", recorded.resultLines());
        assertFalse(shown.contains("\033"), shown);
        assertFalse(shown.contains("\007"), shown);
        assertTrue(recorded.resultLines().contains("  kernel line"), shown);
        assertTrue(recorded.resultLines().contains("  second line"), "a carriage return keeps the indent: " + shown);
        var uptime = recorded.resultLines().stream().filter(l -> l.startsWith("Uptime: ")).toList();
        assertEquals(1, uptime.size(), shown);
        // The escape makes the uptime unparseable: its error text quotes the guest's, shown cleaned
        assertTrue(uptime.getFirst().startsWith("Uptime: (error: ") && uptime.getFirst().contains("\"3600.5\""), shown);
    }
}
