package dev.incusspawn.proxy;

import dev.incusspawn.Environment;
import dev.incusspawn.Platform;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

class ProxyServiceTest {

    @TempDir
    Path tempDir;

    private static final String PROXY_BIN = "/home/user/.local/bin/isx-proxy";

    @Test
    void checkJvmWrapperReturnsNullForNativeBinary() throws IOException {
        var binary = tempDir.resolve("isx");
        Files.write(binary, new byte[]{0x7f, 'E', 'L', 'F'});
        assertNull(ProxyService.checkJvmWrapper(binary.toString()));
    }

    @Test
    void checkJvmWrapperReturnsNullForWorkingJavaUnquoted() throws IOException {
        var javaBin = ProcessHandle.current().info().command().orElse(null);
        if (javaBin == null) return;

        var wrapper = tempDir.resolve("isx");
        Files.writeString(wrapper, "#!/bin/bash\nexec " + javaBin + " -jar /some/app.jar \"$@\"\n");
        assertNull(ProxyService.checkJvmWrapper(wrapper.toString()));
    }

    @Test
    void checkJvmWrapperReturnsNullForWorkingJavaQuoted() throws IOException {
        var javaBin = ProcessHandle.current().info().command().orElse(null);
        if (javaBin == null) return;

        var wrapper = tempDir.resolve("isx");
        Files.writeString(wrapper, "#!/bin/bash\nexec \"" + javaBin + "\" -jar /some/app.jar \"$@\"\n");
        assertNull(ProxyService.checkJvmWrapper(wrapper.toString()));
    }

    @Test
    void checkJvmWrapperDetectsMissingJavaBinary() throws IOException {
        var wrapper = tempDir.resolve("isx");
        Files.writeString(wrapper, "#!/bin/bash\nexec \"/nonexistent/java\" -jar /some/app.jar \"$@\"\n");
        var result = ProxyService.checkJvmWrapper(wrapper.toString());
        assertNotNull(result);
        assertTrue(result.contains("/nonexistent/java"));
        assertTrue(result.contains("not found"));
    }

    @Test
    void checkJvmWrapperLetsTheInstallProceedWhenJavaCannotBeRun() throws IOException {
        // A directory passes the executable check, but exec refuses it: the check cannot tell, so it does not refuse
        var javaBin = Files.createDirectory(tempDir.resolve("java"));
        var wrapper = tempDir.resolve("isx");
        Files.writeString(wrapper, "#!/bin/bash\nexec \"" + javaBin + "\" -jar /some/app.jar \"$@\"\n");
        assertNull(ProxyService.checkJvmWrapper(wrapper.toString()));
    }

    @Test
    void checkJvmWrapperReturnsNullForNonJavaWrapper() throws IOException {
        var wrapper = tempDir.resolve("isx");
        Files.writeString(wrapper, "#!/bin/bash\nexec /usr/bin/python3 app.py \"$@\"\n");
        assertNull(ProxyService.checkJvmWrapper(wrapper.toString()));
    }

    @Test
    void writeProxyStartScriptCreatesExecutableScript() throws IOException {
        var script = tempDir.resolve("proxy-start.sh");
        ProxyService.writeProxyStartScript(script, PROXY_BIN);

        var content = Files.readString(script);
        assertTrue(content.startsWith("#!/bin/bash\n"));
        assertTrue(content.contains(PROXY_BIN));
        assertTrue(Files.isExecutable(script));
    }

    /**
     * The script systemd runs at every boot is replaced whole, and a link at its name is replaced
     * too, never written through: isx owns the script, and a write through a link would change
     * whatever file it leads to (#3114).
     */
    @Test
    void writeProxyStartScriptReplacesALinkAtItsNameRatherThanWritingThroughIt() throws IOException {
        var elsewhere = tempDir.resolve("elsewhere.sh");
        Files.writeString(elsewhere, "keep\n");
        var script = tempDir.resolve("proxy-start.sh");
        Files.createSymbolicLink(script, elsewhere);

        ProxyService.writeProxyStartScript(script, PROXY_BIN);

        assertEquals("keep\n", Files.readString(elsewhere), "the link's target is left alone");
        assertFalse(Files.isSymbolicLink(script));
        assertEquals("rwxr-xr-x", java.nio.file.attribute.PosixFilePermissions.toString(
                Files.getPosixFilePermissions(script, java.nio.file.LinkOption.NOFOLLOW_LINKS)));
    }

    /**
     * A link at the script's name, a dangling one included, is stale: the write replaces it, so
     * reading through it must not stop the upgrade from ever rewriting the script (#3114).
     */
    @Test
    void aLinkAtTheStartScriptsNameIsStaleEvenWhenItDangles() throws IOException {
        var script = tempDir.resolve("proxy-start.sh");
        Files.createSymbolicLink(script, tempDir.resolve("gone.sh"));

        assertTrue(ProxyService.startScriptIsStale(script, PROXY_BIN));
    }

    /** A directory that refuses the script names the command that lets isx write it again (#3114). */
    @Test
    void aStartScriptThatCannotBeWrittenSaysWhatFixesIt() throws IOException {
        org.junit.jupiter.api.Assumptions.assumeFalse("root".equals(System.getProperty("user.name")),
                "root writes into a directory whatever its mode");
        var dir = Files.createDirectory(tempDir.resolve("config"));
        Files.setPosixFilePermissions(dir, java.nio.file.attribute.PosixFilePermissions.fromString("r-x------"));
        try {
            var failure = assertThrows(IOException.class,
                    () -> ProxyService.writeProxyStartScript(dir.resolve("proxy-start.sh"), PROXY_BIN));
            assertInstanceOf(dev.incusspawn.util.HostFile.Failure.class, failure);
            assertTrue(failure.getMessage().contains("Run chmod u+rwx '" + dir.toRealPath() + "'"), failure.getMessage());
        } finally {
            Files.setPosixFilePermissions(dir, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        }
    }

    /**
     * A directory a launch agent needs, such as the VM's log directory, that cannot be made is
     * named itself, with what fixes its parent, never as the plist that comes after it (#3114).
     */
    @Test
    void aDirectoryThatCannotBeMadeIsNamedItself() throws IOException {
        org.junit.jupiter.api.Assumptions.assumeFalse("root".equals(System.getProperty("user.name")),
                "root writes into a directory whatever its mode");
        var parent = Files.createDirectory(tempDir.resolve("state"));
        var logDir = parent.resolve("incus-spawn");
        Files.setPosixFilePermissions(parent, java.nio.file.attribute.PosixFilePermissions.fromString("r-x------"));
        try {
            var failure = assertThrows(dev.incusspawn.util.HostFile.Failure.class, () -> ProxyService.makeDirectories(logDir));
            assertTrue(failure.getMessage().startsWith("isx could not make " + parent.toRealPath().resolve("incus-spawn") + ":"),
                    failure.getMessage());
            assertTrue(failure.getMessage().contains("Run chmod u+rwx '" + parent.toRealPath() + "'"), failure.getMessage());
        } finally {
            Files.setPosixFilePermissions(parent, java.nio.file.attribute.PosixFilePermissions.fromString("rwx------"));
        }
    }

    /** A crash's copy of the start script, an hour old, is removed at the next write (#3114). */
    @Test
    void aCrashsCopyOfTheStartScriptIsRemovedAtTheNextWrite() throws IOException {
        var script = tempDir.resolve("proxy-start.sh");
        ProxyService.writeProxyStartScript(script, PROXY_BIN);
        var copy = Files.writeString(tempDir.resolve(".proxy-start.sh.1234.tmp"), "cut off");
        Files.setLastModifiedTime(copy, java.nio.file.attribute.FileTime.fromMillis(
                System.currentTimeMillis() - dev.incusspawn.util.HostFile.STALE_COPY.toMillis() - 1000));

        ProxyService.writeProxyStartScript(script, "/usr/bin/isx-proxy");

        assertFalse(Files.exists(copy, java.nio.file.LinkOption.NOFOLLOW_LINKS));
    }

    /**
     * A start script isx cannot read is not taken for a missing one, which would be rewritten: the
     * failure says what fixes it (#3114).
     */
    @Test
    void aStartScriptThatCannotBeReadIsNotTakenForAMissingOne() throws IOException {
        org.junit.jupiter.api.Assumptions.assumeFalse("root".equals(System.getProperty("user.name")),
                "root reads a file whatever its mode");
        var script = tempDir.resolve("proxy-start.sh");
        ProxyService.writeProxyStartScript(script, PROXY_BIN);
        Files.setPosixFilePermissions(script, java.nio.file.attribute.PosixFilePermissions.fromString("-wx------"));

        var failure = assertThrows(IOException.class, () -> ProxyService.startScriptIsStale(script, PROXY_BIN));
        assertInstanceOf(dev.incusspawn.util.HostFile.Failure.class, failure);
        assertTrue(failure.getMessage().contains("chmod u+rw"), failure.getMessage());
    }

    @Test
    void startScriptIncludesPath() {
        var content = ProxyService.proxyStartScriptContent(PROXY_BIN,
                "/usr/bin:/usr/local/bin:/opt/gcloud/bin");
        assertTrue(content.contains("export PATH='/usr/bin:/usr/local/bin:/opt/gcloud/bin'"));
    }

    @Test
    void startScriptUsesFallbackPathWhenNull() {
        var content = ProxyService.proxyStartScriptContent(PROXY_BIN, null);
        assertTrue(content.contains("export PATH="), "should use fallback PATH, not omit it");
    }

    @Test
    void oldScriptWithoutPathIsStale() throws IOException {
        var script = tempDir.resolve("proxy-start.sh");
        Files.writeString(script, "#!/bin/bash\nexec '" + PROXY_BIN + "'\n");
        assertTrue(ProxyService.startScriptIsStale(script, PROXY_BIN),
                "scripts from before the PATH fix must be rewritten on upgrade");
    }

    @Test
    void pathDriftDoesNotCauseStaleness() throws IOException {
        var script = tempDir.resolve("proxy-start.sh");
        // Install with one PATH
        Files.writeString(script, ProxyService.proxyStartScriptContent(
                PROXY_BIN, "/usr/bin:/usr/local/bin"));
        // Check staleness with the same binary but a different PATH (conda activated)
        assertFalse(ProxyService.startScriptIsStale(script, PROXY_BIN),
                "PATH differences alone must not trigger a restart");
    }

    @Test
    void writeProxyStartScriptEscapesSingleQuotes() throws IOException {
        var script = tempDir.resolve("proxy-start.sh");
        ProxyService.writeProxyStartScript(script, "/home/user/it's here/isx-proxy");

        var content = Files.readString(script);
        assertTrue(content.contains("it"));
        assertTrue(content.contains("s here"));
        assertFalse(content.contains("it's"), "unescaped single quote would break the shell script");
    }

    // --- start script staleness -------------------------------------------------
    //
    // The isx binary path lives only in the start script, never in the unit, so an upgrade that
    // moves the binary (a distro package landing in /usr/bin over a previous ~/.local/bin install,
    // or the reverse) is invisible to a unit-text comparison. Checking the unit alone left the
    // service exec'ing the previous installation's binary forever.

    @Test
    void startScriptIsStaleWhenMissing() throws IOException {
        var script = tempDir.resolve("proxy-start.sh");
        assertTrue(ProxyService.startScriptIsStale(script, PROXY_BIN));
    }

    @Test
    void startScriptIsNotStaleWhenItMatches() throws IOException {
        var script = tempDir.resolve("proxy-start.sh");
        ProxyService.writeProxyStartScript(script, PROXY_BIN);
        assertFalse(ProxyService.startScriptIsStale(script, PROXY_BIN));
    }

    @Test
    void startScriptIsStaleWhenBinaryMoved() throws IOException {
        var script = tempDir.resolve("proxy-start.sh");
        ProxyService.writeProxyStartScript(script, "/usr/bin/isx-proxy");
        assertTrue(ProxyService.startScriptIsStale(script, PROXY_BIN),
                "an upgrade that relocates the binary must be detected");
    }

    @Test
    void startScriptWithoutSgFallbackIsStaleOnLinux() throws IOException {
        assumeTrue(Platform.isLinux());
        var script = tempDir.resolve("proxy-start.sh");
        // Old-format script: has PATH and exec command but no sg fallback block
        Files.writeString(script, "#!/bin/bash\nexport PATH='/usr/bin'\n"
                + "exec '" + PROXY_BIN + "'\n");
        assertTrue(ProxyService.startScriptIsStale(script, PROXY_BIN),
                "scripts from before the sg fallback must be rewritten on upgrade");
    }

    // --- the self-restart loop (issue #701) ---------------------------------------
    //
    // A unit that execs `isx proxy start` restarts itself: that command finds the service
    // installed and unhealthy and restarts it, systemd starts it again, and `reset-failed` on
    // each pass clears the start rate limiter, so nothing ever breaks the cycle. The service must
    // exec the proxy binary directly, and an installation that still routes through the CLI must
    // be recognised as stale so an upgrade rewrites it.

    @Test
    void startScriptExecsProxyBinaryDirectly() {
        var content = ProxyService.proxyStartScriptContent(PROXY_BIN, "/usr/bin");
        assertTrue(content.contains("exec '" + PROXY_BIN + "'"),
                "the service must exec isx-proxy, not route back through the CLI");
        assertFalse(content.contains("proxy start"),
                "exec'ing `isx proxy start` makes the unit restart itself");
    }

    @Test
    void scriptThatRoutesThroughTheCliIsStale() throws IOException {
        var script = tempDir.resolve("proxy-start.sh");
        // A script as written before this fix: correct PATH and sg block, but exec'ing the CLI.
        Files.writeString(script, "#!/bin/bash\nexport PATH='/usr/bin'\n"
                + ProxyService.sgFallbackBlock("exec '/home/user/.local/bin/isx' proxy start"));
        assertTrue(ProxyService.startScriptIsStale(script, PROXY_BIN),
                "upgrading must rewrite a script that still crash-loops");
    }

    @Test
    void haltingAnUnusableServiceNeverFiresOnLinux() {
        // The macOS halt removes a launch agent, so the platform gate is the only thing standing
        // between a Linux user and a deleted service file. On Linux the unit halts on its own:
        // RestartPreventExitStatus stops systemd retrying the EXIT_CONFIG failure.
        assumeTrue(Platform.isLinux());
        assertFalse(ProxyService.haltUnusableMacOsService());
    }

    @Test
    void macOsPlistLaunchesProxyBinaryDirectly() {
        var plist = ProxyService.generateProxyPlist(PROXY_BIN);
        assertTrue(plist.contains("<string>" + PROXY_BIN + "</string>"));
        assertFalse(plist.contains("<string>proxy</string>"),
                "launchd KeepAlive plus `isx proxy start` is the same self-restart loop");
    }

    /**
     * #155: `isx proxy stop` must stop a proxy started by hand even where looking it up by its
     * port finds nothing (macOS, no psmisc), using the PID the proxy reports in /health. The
     * port lookup is a stub, so the test never reaches `fuser` and a real proxy on this machine.
     */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void stopManualProxyStopsTheProxyHealthReports() throws Exception {
        var proxy = StandInProxy.start(tempDir);
        try {
            assertTrue(ProxyService.stopManualProxy(proxy::pid, () -> -1));
            assertTrue(proxy.waitFor(10, TimeUnit.SECONDS),
                    "the proxy /health reported is still running");
        } finally {
            proxy.destroyForcibly();
        }
    }

    /** #3400: whatever answers /health can name any process; one that is not the proxy is left alone. */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void aProcessThatIsNotTheProxyIsNeverSignalled() throws Exception {
        var signals = new java.util.ArrayList<List<String>>();
        var other = new ProcessBuilder("sleep", "600").start();
        var saved = ProxyService.replaceCommandRunner(command -> signals.add(List.of(command)));
        try {
            var recorded = RecordingOutput.during(() -> {
                assertFalse(ProxyService.stopManualProxy(other::pid, () -> -1));
                assertFalse(ProxyService.stopManualProxy(() -> -1, other::pid), "nor one found by the port");
                ProxyService.sendAccountRefreshSignal(other.pid());
            });
            assertEquals(List.of(), signals);
            assertEquals(2, recorded.events(RecordingOutput.Kind.ERROR).size(), "a proxy not stopped is an error");
        } finally {
            ProxyService.replaceCommandRunner(saved);
            other.destroyForcibly();
        }
    }

    @Test
    @DisabledOnOs(OS.WINDOWS)
    void theProxyIsSentTheAccountRefresh() throws Exception {
        var signals = new java.util.ArrayList<List<String>>();
        var proxy = StandInProxy.start(tempDir);
        var saved = ProxyService.replaceCommandRunner(command -> signals.add(List.of(command)));
        try {
            ProxyService.sendAccountRefreshSignal(proxy.pid());
            assertEquals(List.of(List.of("kill", "-USR1", String.valueOf(proxy.pid()))), signals);
        } finally {
            ProxyService.replaceCommandRunner(saved);
            proxy.destroyForcibly();
        }
    }

    /** A PID of 0 or below would make `kill` signal a whole process group: never sent. */
    @Test
    void stopManualProxyNeverSignalsAProcessGroup() {
        var recorded = RecordingOutput.during(() -> assertTrue(ProxyService.stopManualProxy(() -> 0, () -> -1)));
        // The command's result, on stdout: a step, not a note
        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.STEP, "Proxy is not running.")),
                recorded.events());
    }

    /** A service systemd did not stop is a failed `isx proxy stop`, as is one still active after it. */
    @Test
    void stopSystemdUnitFailsWhenTheServiceDoesNotStop() {
        var saved = ProxyService.replaceCommandRunner(command -> false);
        try {
            var refused = RecordingOutput.during(() -> assertFalse(ProxyService.stopSystemdUnit(() -> false)));
            assertEquals(List.of("Could not stop the proxy service."),
                    refused.events(RecordingOutput.Kind.ERROR).stream().map(RecordingOutput.Event::msg).toList());

            ProxyService.replaceCommandRunner(command -> true);
            var stillActive = RecordingOutput.during(() -> assertFalse(ProxyService.stopSystemdUnit(() -> true)));
            assertEquals(1, stillActive.events(RecordingOutput.Kind.ERROR).size(), stillActive.events()::toString);
            assertEquals(List.of(), stillActive.events(RecordingOutput.Kind.STEP_DONE), "not reported as stopped");

            var stopped = RecordingOutput.during(() -> assertTrue(ProxyService.stopSystemdUnit(() -> false)));
            assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.STEP_START, "Stopping proxy service"),
                    new RecordingOutput.Event(RecordingOutput.Kind.STEP_DONE, null)), stopped.events());
        } finally {
            ProxyService.replaceCommandRunner(saved);
        }
    }

    /**
     * `isx proxy uninstall` fails when the service files stay behind, and succeeds when there is
     * no service to remove.
     */
    @Test
    void uninstallFailsOnlyWhenTheServiceFilesStay() throws Exception {
        assumeTrue(Platform.isLinux(), "the systemd unit is the service here");
        var originalHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
        var saved = ProxyService.replaceCommandRunner(command -> true);
        try {
            var absent = RecordingOutput.during(() -> assertTrue(ProxyService.uninstall(() -> false)));
            assertEquals(List.of(), absent.events(RecordingOutput.Kind.ERROR));

            // A directory where the unit file goes: deleting it fails
            var unit = Environment.proxyServiceFile();
            Files.createDirectories(unit.resolve("stuck"));
            var stuck = RecordingOutput.during(() -> assertFalse(ProxyService.uninstall(() -> false)));
            assertEquals(1, stuck.events(RecordingOutput.Kind.ERROR).size(), stuck.events()::toString);
            assertTrue(Files.exists(unit));

            // A unit still running after its stop keeps its files
            Files.delete(unit.resolve("stuck"));
            Files.delete(unit);
            Files.writeString(unit, ProxyService.serviceUnitContent());
            var running = RecordingOutput.during(() -> assertFalse(ProxyService.uninstall(() -> true)));
            assertEquals(List.of("Could not stop the proxy service; its files stay."),
                    running.events(RecordingOutput.Kind.ERROR).stream().map(RecordingOutput.Event::msg).toList());
            assertTrue(Files.exists(unit), "not removed from under a running unit");

            // A stop systemctl refuses for a unit that is not running still removes its files
            ProxyService.replaceCommandRunner(command -> false);
            assertTrue(ProxyService.uninstall(() -> false));
            assertFalse(Files.exists(unit));
        } finally {
            ProxyService.replaceCommandRunner(saved);
            System.setProperty("user.home", originalHome);
        }
    }

    /** A unit at isx's name that is not isx's is neither stopped, disabled nor deleted. */
    @Test
    void uninstallLeavesAUnitThatIsNotIsxsRunning() throws Exception {
        assumeTrue(Platform.isLinux(), "the systemd unit is the service here");
        var originalHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
        var ran = new java.util.ArrayList<String>();
        var saved = ProxyService.replaceCommandRunner(command -> ran.add(String.join(" ", command)));
        try {
            var unit = Environment.proxyServiceFile();
            Files.createDirectories(unit.getParent());
            Files.writeString(unit, "[Unit]\nDescription=my own proxy\n");
            var refused = RecordingOutput.during(() -> assertFalse(ProxyService.uninstall(() -> false)));
            assertEquals(1, refused.events(RecordingOutput.Kind.ERROR).size(), refused.events()::toString);
            assertEquals(List.of(), ran.stream().filter(c -> c.startsWith("systemctl")).toList());
            assertEquals("[Unit]\nDescription=my own proxy\n", Files.readString(unit));
        } finally {
            ProxyService.replaceCommandRunner(saved);
            System.setProperty("user.home", originalHome);
        }
    }

    /**
     * Uninstalling fails when the bridge DNS overrides or the redirect rules stay, each tried
     * whatever became of the other; a service that stays keeps both, which it needs.
     */
    @Test
    void uninstallFailsWhenWhatRoutesToTheProxyStays() {
        var tried = new java.util.ArrayList<String>();
        BooleanSupplier redirects = () -> tried.add("redirects");

        assertFalse(ProxyService.uninstall(() -> true, () -> false, redirects));
        assertEquals(List.of("redirects"), tried, "the redirect rules are cleared even when the DNS overrides stay");
        assertFalse(ProxyService.uninstall(() -> true, () -> true, () -> false));
        assertTrue(ProxyService.uninstall(() -> true, () -> true, () -> true));

        tried.clear();
        assertFalse(ProxyService.uninstall(() -> false, () -> tried.add("dns"), redirects));
        assertEquals(List.of(), tried, "a service that stays keeps what routes to it");
    }

    /** A proxy left running is a failed `isx proxy stop`: an error, and false for its exit code. */
    @Test
    @DisabledOnOs(OS.WINDOWS)
    void stopManualProxyFailsWhenTheKillIsRefused() throws Exception {
        var proxy = StandInProxy.start(tempDir);
        var saved = ProxyService.replaceCommandRunner(command -> false);
        try {
            var recorded = RecordingOutput.during(() -> assertFalse(ProxyService.stopManualProxy(proxy::pid, () -> -1)));
            assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.ERROR,
                    "Could not stop the proxy (PID " + proxy.pid() + ").", "It may belong to another user.")),
                    recorded.events(RecordingOutput.Kind.ERROR));
        } finally {
            ProxyService.replaceCommandRunner(saved);
            proxy.destroyForcibly();
        }
    }

    /** #1905: launchd's default ExitTimeOut can kill the proxy before its own stop ends. */
    @Test
    void macOsPlistLetsTheProxyFinishItsStopBeforeLaunchdKillsIt() {
        var m = java.util.regex.Pattern.compile("<key>ExitTimeOut</key><integer>(\\d+)</integer>")
                .matcher(ProxyService.generateProxyPlist(PROXY_BIN));
        assertTrue(m.find(), "the plist must set ExitTimeOut");
        var exitTimeout = Integer.parseInt(m.group(1));
        assertTrue(exitTimeout > ProxyService.STOP_FORCE_EXIT_SECONDS, "above the force-exit in ProxyMain");
        // A reload that stops waiting before launchd's kill leaves nothing loaded
        assertTrue(exitTimeout * 1000L < LaunchdJob.UNLOAD_POLLS * LaunchdJob.POLL_MILLIS,
                "launchd's kill must come inside the wait for an unloading job");
    }

    /**
     * #969: launchd starts the job again only after ThrottleInterval, so a wait for health that
     * ends sooner reports "not responding" for a proxy whose first start failed and whose second
     * one comes up.
     */
    @Test
    void macOsStartWaitOutlastsTheLaunchdThrottle() {
        var throttle = java.util.regex.Pattern.compile("<key>ThrottleInterval</key><integer>(\\d+)</integer>")
                .matcher(ProxyService.generateProxyPlist(PROXY_BIN));
        assertTrue(throttle.find());
        assertTrue(ProxyService.startWaitSeconds(true, 5) > Integer.parseInt(throttle.group(1)));
        assertEquals(5, ProxyService.startWaitSeconds(false, 5));
    }

    /**
     * Review on #916: several `isx` commands finding the proxy down at once must not each
     * restart it — the second one through the lock would {@code kickstart -k} (or, on macOS,
     * bootout+bootstrap) a proxy the first one just brought up.
     */
    @Test
    void restartIfUnhealthyDoesNotRestartAnAlreadyHealthyProxy() throws Exception {
        var server = com.sun.net.httpserver.HttpServer.create(
                new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/health", exchange -> {
            var body = "{\"status\":\"ok\"}".getBytes();
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        // acquireProxyLock() reads user.home itself; isolated here, as DriftRestartRecordTest
        // does, so this never waits on or corrupts a real ~/.config/incus-spawn/proxy.lock.
        var originalHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
        try {
            // The restart action itself is a stub that fails the test if ever reached, rather
            // than the real launchctl/systemctl restartLocked() would call: were the recheck
            // this test pins to regress, a bare restartIfUnhealthy(...) call would restart
            // whatever service is actually installed on the machine running the test (review
            // on #916 — hit on the Mac runner while verifying this very test by reverting the fix).
            assertTrue(ProxyService.restartIfUnhealthy("127.0.0.1", server.getAddress().getPort(),
                    () -> fail("already healthy: must not have restarted")));
        } finally {
            System.setProperty("user.home", originalHome);
            server.stop(0);
        }
    }

    // ---- isSupervisedInvocation's macOS pid match (#977) ----

    /** A real `launchctl print` capture (this Mac, `com.apple.Finder`), tabs and all. */
    private static final String REAL_LAUNCHCTL_PRINT = """
            gui/502/com.apple.Finder = {
            \tactive count = 5
            \tpath = /System/Library/LaunchAgents/com.apple.Finder.plist
            \ttype = LaunchAgent
            \tstate = running
            \tbundle id = com.apple.finder

            \tprogram = /System/Library/CoreServices/Finder.app/Contents/MacOS/Finder
            \tpid = 729
            \tpid-local endpoints = {
            \t\t8 = active
            \t}
            }
            """;

    @Test
    void parseLaunchctlPrintPidReadsATabIndentedPidLine() {
        assertEquals("729", ProxyService.parseLaunchctlPrintPid(REAL_LAUNCHCTL_PRINT));
    }

    @Test
    void parseLaunchctlPrintPidIsNotConfusedByAPidPrefixedKey() {
        // "pid-local endpoints = {" starts with "pid" but not "pid = ": must not be read as a pid.
        assertEquals("729", ProxyService.parseLaunchctlPrintPid(
                "\tpid-local endpoints = {\n\tpid = 729\n"));
    }

    @Test
    void parseLaunchctlPrintPidIsNullWhenTheJobIsNotRunning() {
        assertNull(ProxyService.parseLaunchctlPrintPid("""
                gui/502/dev.incusspawn.proxy = {
                \tactive count = 1
                \tpath = /Users/someone/Library/LaunchAgents/dev.incusspawn.proxy.plist
                \ttype = LaunchAgent
                \tstate = not running
                }
                """));
    }

    @Test
    void isOwnJobIsTrueWhenThePidMatches() {
        assertTrue(ProxyService.isOwnJob(REAL_LAUNCHCTL_PRINT, 729));
    }

    @Test
    void isOwnJobIsFalseWhenAnotherProcessHoldsTheJob() {
        assertFalse(ProxyService.isOwnJob(REAL_LAUNCHCTL_PRINT, 730));
    }

    @Test
    void isOwnJobIsFalseWhenTheJobIsNotRunning() {
        assertFalse(ProxyService.isOwnJob("""
                gui/502/dev.incusspawn.proxy = {
                \tactive count = 1
                \tpath = /Users/someone/Library/LaunchAgents/dev.incusspawn.proxy.plist
                \ttype = LaunchAgent
                \tstate = not running
                }
                """, 729));
    }

    // --- JBang launcher scripts ---------------------------------------------------

    @Test
    void checkJvmWrapperAcceptsJbangWrapperWhenJbangIsOnPath() throws IOException {
        var jbang = tempDir.resolve("jbang");
        Files.writeString(jbang, "#!/bin/sh\n");
        Files.setPosixFilePermissions(jbang, PosixFilePermissions.fromString("rwxr-xr-x"));

        var wrapper = tempDir.resolve("isx-proxy");
        Files.writeString(wrapper,
                "#!/bin/sh\nexec " + jbang + " run isx-proxy@Sanne/incus-spawn \"$@\"\n");
        assertNull(ProxyService.checkJvmWrapper(wrapper.toString()));
    }

    @Test
    void checkJvmWrapperDetectsJbangMissingFromPath() throws IOException {
        var wrapper = tempDir.resolve("isx-proxy");
        Files.writeString(wrapper,
                "#!/bin/sh\nexec " + tempDir.resolve("nope/jbang")
                        + " run isx-proxy@Sanne/incus-spawn \"$@\"\n");
        var result = ProxyService.checkJvmWrapper(wrapper.toString());
        assertNotNull(result);
        assertTrue(result.contains("JBang"));
        assertTrue(result.contains("PATH"),
                "the service inherits an install-time PATH, which is the actual failure mode");
    }

    @Test
    void unitTextCarriesNoBinaryPath() {
        // Pins the reason the script must be checked separately: two installations pointing at
        // different isx binaries produce byte-identical units, so comparing units can never
        // notice the difference. If the unit ever does embed the binary path, this test fails
        // and the staleness logic above should be revisited.
        var unit = ProxyService.serviceUnitContent();
        assertFalse(unit.contains("/usr/bin/isx"));
        assertFalse(unit.contains(".local/bin/isx"));
        assertTrue(unit.contains("proxy-start.sh"),
                "the unit should exec the start script, which is what holds the binary path");
    }

    // --- exit-code interpretation ------------------------------------------------

    @Test
    void describeExitDecodesSignalKill() {
        var desc = ProxyService.describeExit(128 + 9);
        assertTrue(desc.contains("SIGKILL"));
        assertTrue(desc.contains("kill -9"));
        if (Platform.isLinux()) {
            assertTrue(desc.contains("journalctl"), "Linux hint should mention journalctl");
            assertTrue(desc.contains("OOM killer"));
        } else if (Platform.isMacOS()) {
            assertTrue(desc.contains("jetsam"), "macOS hint should mention jetsam");
        }
    }

    @Test
    void describeExitDecodesSignalTerm() {
        var desc = ProxyService.describeExit(128 + 15);
        assertTrue(desc.contains("SIGTERM"));
    }

    @Test
    void describeExitDecodesSignalInt() {
        var desc = ProxyService.describeExit(128 + 2);
        assertTrue(desc.contains("SIGINT"));
    }

    @Test
    void describeExitDecodesSignalHup() {
        var desc = ProxyService.describeExit(128 + 1);
        assertTrue(desc.contains("SIGHUP"));
    }

    @Test
    void describeExitHandlesUnknownSignal() {
        var desc = ProxyService.describeExit(128 + 6);
        assertTrue(desc.contains("signal 6"));
    }

    @Test
    void describeExitDecodesConfigError() {
        var desc = ProxyService.describeExit(ProxyService.EXIT_CONFIG);
        assertTrue(desc.contains("configuration"));
        assertTrue(desc.contains("isx init"));
    }

    @Test
    void describeExitHandlesGenericNonZero() {
        var desc = ProxyService.describeExit(1);
        assertTrue(desc.contains("exit 1"));
    }

    // --- systemd restart policy -------------------------------------------------
    //
    // A misconfiguration the user must fix by hand (init not run, Vertex fields blank) exits
    // EXIT_CONFIG. RestartPreventExitStatus stops systemd retrying it forever and burying the
    // reason in the journal. Transient failures still exit 1 and are still retried.

    @Test
    void generatedUnitPreventsRestartOnConfigError() {
        var unit = ProxyService.serviceUnitContent();
        assertTrue(unit.contains("Restart=on-failure"),
                "transient failures must still be retried");
        assertTrue(unit.contains(ProxyService.RESTART_PREVENT_LINE),
                "config errors must not crash-loop");
        // The directive is derived from EXIT_CONFIG, so this also pins the unit text to the
        // exit code the proxy actually returns — the two cannot drift apart.
        assertEquals("RestartPreventExitStatus=78", ProxyService.RESTART_PREVENT_LINE);
    }

    @Test
    void generatedUnitIsStructurallyWellFormed() {
        var unit = ProxyService.serviceUnitContent();
        assertTrue(unit.contains("[Unit]"));
        assertTrue(unit.contains("[Service]"));
        assertTrue(unit.contains("[Install]"));
        assertTrue(unit.contains("ExecStart="));
        assertFalse(unit.contains("%s"), "format placeholder left unsubstituted");
        // The restart policy lines belong together.
        assertTrue(unit.contains("Restart=on-failure\nRestartPreventExitStatus=78\nRestartSec=5"));
    }

    @Test
    void generatedUnitDoesNotRequireSg() {
        var unit = ProxyService.serviceUnitContent();
        assertFalse(unit.contains("sg incus-admin"),
                "sg belongs in the start script, not the systemd unit");
    }

    // --- sg fallback in start script ----------------------------------------------

    @Test
    void startScriptHasSgFallbackOnLinux() {
        assumeTrue(Platform.isLinux());
        var content = ProxyService.proxyStartScriptContent("/home/user/.local/bin/isx",
                "/usr/bin:/usr/local/bin");
        assertTrue(content.contains("command -v sg"),
                "start script should check for sg availability");
        assertTrue(content.contains("sg incus-admin"),
                "start script should use sg when available");
        assertTrue(content.contains("id -nG"),
                "start script should check group membership when sg is absent");
        assertTrue(content.contains("exit 78"),
                "start script should exit with EX_CONFIG when group is missing");
    }

    @Test
    void sgFallbackBlockContainsActionableErrors() {
        var block = ProxyService.sgFallbackBlock("exec '/usr/bin/isx' proxy start");
        assertTrue(block.contains("incus-admin"));
        assertTrue(block.contains("log out and log back in"),
                "both error paths should suggest re-login");
        assertTrue(block.contains("isx init"),
                "not-a-member path should suggest isx init");
        // Two distinct exit 78 paths: configured-but-inactive and not-a-member
        assertEquals(2, block.split("exit 78").length - 1,
                "should have two exit 78 paths");
    }

    @Test
    void sgFallbackBlockChecksActiveGroupThenConfiguredGroup() {
        var block = ProxyService.sgFallbackBlock("exec '/usr/bin/isx' proxy start");
        // Active-group check (id -nG, no argument) must come first for direct exec
        int activeCheck = block.indexOf("id -nG |");
        // Configured-group check (id -nG "$(id -un)") comes second for sg fallback
        int configuredCheck = block.indexOf("id -nG \"$(id -un)\"");
        assertTrue(activeCheck < configuredCheck,
                "active-group check must precede configured-group check");
        assertTrue(configuredCheck < block.indexOf("command -v sg"),
                "configured-group check must precede sg attempt");
        // sg branch: exec sg ... -c '<command>'
        assertTrue(block.contains("exec sg incus-admin -c"));
    }

    @Test
    void sgFallbackBlockDirectExecsWhenGroupActive() {
        var block = ProxyService.sgFallbackBlock("exec '/usr/bin/isx' proxy start");
        // The first branch (group already active) should exec the command directly
        int activeCheck = block.indexOf("id -nG |");
        int firstExecCmd = block.indexOf("exec '/usr/bin/isx' proxy start");
        int sgCheck = block.indexOf("command -v sg");
        assertTrue(firstExecCmd > activeCheck && firstExecCmd < sgCheck,
                "direct exec should be in the active-group branch, before sg");
    }

    @Test
    void sgFallbackBlockUsesExactGroupMatch() {
        var block = ProxyService.sgFallbackBlock("exec '/usr/bin/isx' proxy start");
        assertTrue(block.contains("grep -qx incus-admin"),
                "must use exact-line match to avoid false positives on incus-admin-testing");
        assertFalse(block.contains("grep -qw"),
                "word-boundary match would false-positive on hyphenated group names");
    }

    // --- configurable start wait ------------------------------------------------

    @Test
    void defaultStartWaitIsThirtySeconds() {
        assertEquals(30, ProxyService.DEFAULT_START_WAIT_SECONDS);
    }

    @Test
    void configuredStartWaitSecondsHonorsSupplier() {
        var original = ProxyService.startWaitSecondsSupplier;
        try {
            ProxyService.startWaitSecondsSupplier = () -> 42;
            assertEquals(42, ProxyService.configuredStartWaitSeconds());
        } finally {
            ProxyService.startWaitSecondsSupplier = original;
        }
    }

    /** A unit systemd is starting, or waiting out RestartSec to start again, has not failed its restart (#2619). */
    @Test
    void aUnitThatSystemdIsStillStartingCountsAsRestarted() {
        assertTrue(ProxyService.activeOrStarting("active"));
        assertTrue(ProxyService.activeOrStarting("activating"));
        assertFalse(ProxyService.activeOrStarting("failed"));
        assertFalse(ProxyService.activeOrStarting("inactive"));
        assertFalse(ProxyService.activeOrStarting(null));
    }

    /** A restart that stopped on a configuration error is named as one, in init, isx proxy start and restart and doctor (#2619). */
    @Test
    void aRestartThatDidNotAnswerNamesAConfigError() {
        var config = ProxyService.notAnsweringAfterRestart(true);
        assertEquals("Proxy failed due to a configuration problem (exit " + ProxyService.EXIT_CONFIG + ").", config.message());
        assertArrayEquals(new String[] {ProxyService.CHECK_LOGS}, config.details());
        var silent = ProxyService.notAnsweringAfterRestart(false);
        assertEquals("Proxy is still not responding after restart.", silent.message());
        assertTrue(java.util.List.of(silent.details()).contains(ProxyService.CHECK_LOGS));
    }

    /** A restart that left the service down says what to run next, but not to start again what a config error stops (#2620). */
    @Test
    void aRestartThatLeftTheServiceDownSaysWhatToRunNext() {
        assertArrayEquals(new String[] {ProxyService.CHECK_LOGS, ProxyService.START_AGAIN}, ProxyService.notRestartedAdvice(false));
        assertArrayEquals(new String[] {ProxyService.CHECK_LOGS}, ProxyService.notRestartedAdvice(true));
    }

    @Test
    void anUninstallDeletesTheUnitIsxWroteAndLeavesAnyOtherFile() throws IOException {
        var unit = Files.writeString(tempDir.resolve("isx.service"), ProxyService.serviceUnitContent());
        assertTrue(ProxyService.deleteWritten(unit, ProxyService.UNIT_MARK, "proxy's systemd unit"));
        assertFalse(Files.exists(unit));
        assertFalse(ProxyService.deleteWritten(unit, ProxyService.UNIT_MARK, "proxy's systemd unit"), "nothing there");

        var someoneElses = Files.writeString(tempDir.resolve("other.service"), "[Unit]\nDescription=my own proxy\n");
        var refused = assertThrows(IOException.class,
                () -> ProxyService.deleteWritten(someoneElses, ProxyService.UNIT_MARK, "proxy's systemd unit"));
        assertEquals(someoneElses + " is not the proxy's systemd unit isx wrote, so isx leaves it", refused.getMessage());
        assertTrue(Files.exists(someoneElses));
    }

    @Test
    void anUninstallLeavesALinkAtTheUnitsName() throws IOException {
        var target = Files.writeString(tempDir.resolve("dotfiles.service"), ProxyService.serviceUnitContent());
        var link = Files.createSymbolicLink(tempDir.resolve("isx.service"), target);
        assertThrows(IOException.class, () -> ProxyService.deleteWritten(link, ProxyService.UNIT_MARK, "proxy's systemd unit"));
        assertTrue(Files.isSymbolicLink(link));
        assertTrue(Files.exists(target));
    }

    /** An entry of several lines makes a whole journal longer than ten lines, and it still starts at its first. */
    @Test
    void theJournalsLastEntriesAreCountedAsEntries() {
        var ten = new StringBuilder("Dec 24 h isx[1]: why it failed\n                 and more\n");
        for (int i = 2; i <= 10; i++) ten.append("Dec 24 h isx[1]: entry ").append(i).append('\n');
        assertEquals(ten.toString().strip(), ProxyService.lastEntries(dev.incusspawn.config.Printed.of(ten.toString())).toString());
        var eleven = ProxyService.lastEntries(dev.incusspawn.config.Printed.of("Dec 24 h isx[1]: older\n" + ten)).toString();
        assertEquals(ten.toString().strip(), eleven);
    }
}
