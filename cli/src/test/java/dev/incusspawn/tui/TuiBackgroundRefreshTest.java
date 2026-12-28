package dev.incusspawn.tui;

import dev.incusspawn.command.InstanceListing;
import dev.incusspawn.command.IsolatedHome;
import dev.incusspawn.config.BuildSource;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusEventStream;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tool.ToolDef;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.YamlToolSetup;
import dev.incusspawn.util.Eventually;
import dev.tamboui.tui.TuiRunner;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import dev.tamboui.tui.event.TickEvent;
import io.hyperfoil.tools.jjq.value.JqValue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Background-task completion refreshes ({@code needsRefresh}) run off the UI thread through the
 * light refresh path instead of running {@code reloadData()} inside {@code Tui.render()}.
 */
@ExtendWith(IsolatedHome.class)
class TuiBackgroundRefreshTest {

    private TuiRunner runner;
    private dev.incusspawn.proxy.ProxyHealthCheck.ProxyStatus proxy = dev.incusspawn.proxy.ProxyHealthCheck.ProxyStatus.RUNNING;
    private final java.util.concurrent.atomic.AtomicInteger healthChecks = new java.util.concurrent.atomic.AtomicInteger();

    @AfterEach
    void close() {
        if (runner != null) runner.close();
    }

    private Tui openTui(FakeIncusDaemon daemon, List<Runnable> queuedFetches, boolean liveRefreshEnabled) throws Exception {
        return openTui(daemon, queuedFetches, liveRefreshEnabled, Runnable::run);
    }

    private Tui openTui(FakeIncusDaemon daemon, List<Runnable> queuedFetches, boolean liveRefreshEnabled,
                        java.util.concurrent.Executor tasks) throws Exception {
        runner = TuiRunner.create(Tui.runnerConfig().backend(new HeadlessBackend(100, 24))
                .shutdownHook(false).noTick().build());
        var tui = new Tui() {
            @Override dev.incusspawn.proxy.ProxyHealthCheck.ProxyStatus proxyStatus(dev.incusspawn.incus.BridgeRead bridge, dev.incusspawn.config.SpawnConfig config) { return proxy; }
            @Override String displayVersion() { return "1.2.3"; }
            @Override String currentVersion() { return "1.2.3"; }
            @Override void refreshHealth() { healthChecks.incrementAndGet(); }
        };
        tui.liveRefreshEnabled = liveRefreshEnabled;
        tui.liveRefreshRunner = queuedFetches::add;
        // An action key's last checks read off the UI thread; here in place, unless a test holds them
        tui.dialogReader = Runnable::run;
        tui.useDefinitions(new LinkedHashMap<>(), new ToolDefLoader(List.of()), List.of());
        tui.startSession(daemon.client(), new BackgroundTaskManager(tasks), new FlockInstanceLockManager(),
                InstanceListing.collectEntries(daemon.client().listJson()));
        return tui;
    }

    /** A client whose listing runs out of memory. */
    private static IncusClient outOfMemory() {
        return new IncusClient() {
            @Override public JqValue listJson() { throw new OutOfMemoryError("test"); }
        };
    }

    /** A subscribed event feed that announces nothing, so only refreshes decide whether the listing is current. */
    private static InstanceEventWatcher connectedFeed() throws Exception {
        var closed = new java.util.concurrent.CountDownLatch(1);
        var quiet = new IncusEventStream() {
            @Override public String next() throws java.io.IOException {
                try {
                    closed.await();
                } catch (InterruptedException e) {
                    throw new java.io.IOException("interrupted");
                }
                return null;
            }
            @Override public void close() { closed.countDown(); }
        };
        var watcher = new InstanceEventWatcher(() -> quiet, change -> {}, () -> {}, () -> {}).start();
        Eventually.await("the event feed connects", watcher::isConnected);
        return watcher;
    }

    @Test
    void backgroundRefreshNeverBlocksRenderAndAppliesOffThreadEvenWhenLiveRefreshIsOff() throws Exception {
        var daemon = new FakeIncusDaemon()
                .instance("ws", "container", "Stopped", Map.of(
                        Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal"));
        var fetches = new ArrayList<Runnable>();
        var tui = openTui(daemon, fetches, false);

        // Mutate daemon state as if a background task started the instance.
        daemon.instance("ws", "container", "Running", Map.of(
                Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal"));
        int requestsBeforeRender = daemon.requests().size();

        tui.refreshAfterBackground();
        TuiSnapshot.render(100, 24, tui::render);

        assertEquals(requestsBeforeRender, daemon.requests().size(),
                "render() must not issue synchronous Incus requests for needsRefresh");
        assertTrue(fetches.isEmpty(), "render() must not start fetches; ticks dispatch them");

        // Tick dispatches the fetch onto liveRefreshRunner without blocking the UI thread.
        tui.handleEvent(TickEvent.of(1), runner);
        assertEquals(1, fetches.size(), "tick must queue the off-thread listing fetch");
        assertEquals(1, healthChecks.get(), "a task's refresh must re-check the proxy and appliance, as its full reload did");
        assertEquals(requestsBeforeRender, daemon.requests().size(),
                "Incus listing must run on the background runner, not on the UI thread");

        // Run the queued background fetch, then let the next tick swap the snapshot onto the UI.
        fetches.removeFirst().run();
        assertTrue(tui.handleEvent(TickEvent.of(2), runner), "applying the fetched snapshot must request a repaint");
        assertEquals("Running", tui.entries.getFirst().status());
    }

    @Test
    void eventRefreshLeavesTheHealthChecksAlone() throws Exception {
        var daemon = new FakeIncusDaemon()
                .instance("ws", "container", "Stopped", Map.of(
                        Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal"));
        var fetches = new ArrayList<Runnable>();
        var tui = openTui(daemon, fetches, true);

        tui.liveRefreshRequested.set(true);
        tui.handleEvent(TickEvent.of(1), runner);
        assertEquals(1, fetches.size(), "an event's request still dispatches a light fetch");
        assertEquals(0, healthChecks.get(), "an event's light refresh must not run the health checks");
    }

    @Test
    void staleBackgroundFetchIsDiscardedAfterFullReload() throws Exception {
        var daemon = new FakeIncusDaemon()
                .instance("ws", "container", "Stopped", Map.of(
                        Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal"));
        var fetches = new ArrayList<Runnable>();
        var tui = openTui(daemon, fetches, true);

        tui.refreshAfterBackground();
        tui.handleEvent(TickEvent.of(1), runner);
        assertEquals(1, fetches.size());
        // Fetch runs while daemon still reports Stopped.
        fetches.removeFirst().run();

        // Meanwhile a full reload runs after the instance started, bumping dataGeneration.
        daemon.instance("ws", "container", "Running", Map.of(
                Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal"));
        tui.loader.reloadData();
        assertFalse(tui.needsRefresh.get(), "reloadData() must clear pending needsRefresh");

        // The older snapshot queued before reloadData() must be ignored.
        tui.handleEvent(TickEvent.of(2), runner);
        assertEquals("Running", tui.entries.getFirst().status());
    }

    /** Later failed refreshes stay quiet, so the first one's message is the only one there is. */
    @Test
    void aFailedRefreshBehindAnotherFailureIsNotLostToTheNextLetterTyped() throws Exception {
        var fetches = new ArrayList<Runnable>();
        var tui = openTui(new FakeIncusDaemon(), fetches, false);
        tui.incus = new IncusClient() {
            @Override public JqValue listJson() { throw new IllegalStateException("no answer"); }
        };
        tui.handleEvent(dev.tamboui.tui.event.KeyEvent.ofChar('/'), runner);
        tui.setFailureMessage("A failed");
        TuiSnapshot.render(100, 24, tui::render);

        tui.refreshAfterBackground();
        tui.handleEvent(TickEvent.of(1), runner);
        fetches.removeFirst().run();
        tui.handleEvent(TickEvent.of(2), runner);
        tui.handleEvent(dev.tamboui.tui.event.KeyEvent.ofChar('d'), runner);
        assertEquals("A failed", tui.statusMessage());
        tui.statusLine.release();
        assertEquals("Failed to refresh from Incus: no answer", tui.statusMessage());
    }

    /** Incus answers again: a key must not then say that it does not. */
    @Test
    void aFailedRefreshIsNotShownOnceALaterOneSucceeded() throws Exception {
        for (boolean behindAnother : List.of(true, false)) {
            var fetches = new ArrayList<Runnable>();
            var daemon = new FakeIncusDaemon();
            var tui = openTui(daemon, fetches, false);
            if (behindAnother) tui.setFailureMessage("A failed");
            TuiSnapshot.render(100, 24, tui::render);
            tui.incus = new IncusClient() {
                @Override public JqValue listJson() { throw new IllegalStateException("no answer"); }
            };
            tui.refreshAfterBackground();
            tui.handleEvent(TickEvent.of(1), runner);
            fetches.removeFirst().run();
            tui.handleEvent(TickEvent.of(2), runner);
            assertEquals(behindAnother ? "A failed" : "Failed to refresh from Incus: no answer", tui.statusMessage());

            tui.incus = daemon.client();
            tui.lastLiveRefreshMs = 0;
            tui.refreshAfterBackground();
            tui.handleEvent(TickEvent.of(3), runner);
            fetches.removeFirst().run();
            tui.handleEvent(TickEvent.of(4), runner);
            if (behindAnother) {
                assertEquals("A failed", tui.statusMessage());
                tui.statusLine.release();
            }
            assertNull(tui.statusMessage());
            runner.close();
        }
    }

    /** The build that waited for the proxy repeats what the restart said, so one failure takes one key. */
    @Test
    void aBuildThatWaitedForAFailedProxyRestartAddsNoSecondMessage() throws Exception {
        var tui = openTui(new FakeIncusDaemon(), new ArrayList<>(), false);
        tui.proxyRestartFailure = "Proxy not restarted: run 'isx init' first.";
        tui.setFailureMessage(tui.proxyRestartFailure);
        tui.proxyRestartStatus = dev.incusspawn.proxy.ProxyHealthCheck.ProxyStatus.NOT_RUNNING;
        tui.deferredBuildForBranch = true;

        tui.handleEvent(TickEvent.of(1), runner);
        tui.showPendingStatus();
        assertEquals("Proxy not restarted: run 'isx init' first.", tui.statusMessage());
        tui.statusLine.release();
        assertNull(tui.statusMessage());
    }

    /** From the details, where no key ends the failure: the proxy came up meanwhile, and the line must say so. */
    @Test
    void theProxysProgressReplacesAnEarlierRestartsFailure() throws Exception {
        var tui = openTui(new FakeIncusDaemon().instance("ws", "container", "Running", Map.of(
                Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal",
                Metadata.NETWORK_MODE, "proxy")), new ArrayList<>(), false);
        proxy = dev.incusspawn.proxy.ProxyHealthCheck.ProxyStatus.WAITING_FOR_DNS;
        tui.handleEvent(KeyEvent.ofKey(KeyCode.TAB), runner);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.F3), runner);
        tui.setFailureMessage("Failed to restart the proxy: 'isx proxy status' says why");
        TuiSnapshot.render(100, 24, tui::render);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.F2), runner);
        tui.handleEvent(TickEvent.of(1), runner);
        TuiSnapshot.render(100, 24, tui::render);
        assertEquals("Proxy running, waiting to set up DNS", tui.statusMessage());
    }

    /** The proxy serves by the time the shell is asked for: the failed restart must not show after the shell. */
    @Test
    void aShellThatGoesAheadEndsTheProxyRestartsFailure() throws Exception {
        var tui = openTui(new FakeIncusDaemon().instance("ws", "container", "Running", Map.of(
                Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal",
                Metadata.NETWORK_MODE, "proxy")), new ArrayList<>(), false);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.TAB), runner);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.F3), runner);
        tui.setFailureMessage("Failed to restart the proxy: 'isx proxy status' says why");
        TuiSnapshot.render(100, 24, tui::render);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.F2), runner);
        tui.handleEvent(TickEvent.of(1), runner);
        TuiSnapshot.render(100, 24, tui::render);
        // This host's own advisories may be there instead
        assertNotEquals("Failed to restart the proxy: 'isx proxy status' says why", tui.statusMessage());
    }

    /** The restart stopped waiting too early: the build goes ahead, and its failure must not show after it. */
    @Test
    void aBuildThatGoesAheadEndsTheProxyRestartsFailure() throws Exception {
        var tui = openTui(new FakeIncusDaemon(), new ArrayList<>(), false);
        tui.setFailureMessage("Proxy is not ready: 'isx proxy status' says why");
        tui.proxyRestartStatus = dev.incusspawn.proxy.ProxyHealthCheck.ProxyStatus.RUNNING;
        tui.deferredBuildForBranch = true;

        tui.handleEvent(TickEvent.of(1), runner);
        assertEquals(Tui.PendingAction.BUILD_THEN_BRANCH, tui.pendingAction());
        TuiSnapshot.render(100, 24, tui::render);
        assertNull(tui.statusMessage());
    }

    /** Live refreshes say only the first failure of an outage, and a reload that worked ended that outage. */
    @Test
    void anOutageAfterASuccessfulReloadIsSaidAgain() throws Exception {
        var fetches = new ArrayList<Runnable>();
        var daemon = new FakeIncusDaemon();
        var tui = openTui(daemon, fetches, false);
        tui.fullReloadRunner = Runnable::run;
        for (int outage = 1; outage <= 2; outage++) {
            tui.incus = new IncusClient() {
                @Override public JqValue listJson() { throw new IllegalStateException("no answer"); }
            };
            tui.lastLiveRefreshMs = 0;
            tui.refreshAfterBackground();
            tui.handleEvent(TickEvent.of(1), runner);
            fetches.removeFirst().run();
            tui.handleEvent(TickEvent.of(2), runner);
            assertEquals("Failed to refresh from Incus: no answer", tui.statusMessage(), "outage " + outage);

            tui.incus = daemon.client();
            tui.handleEvent(KeyEvent.ofChar('r'), runner);
            tui.handleEvent(TickEvent.of(3), runner);
            assertEquals(Tui.Mode.BROWSE, tui.mode());
        }
    }

    /** Tried again from the details, where no key ends the first try's failure. */
    @Test
    void anAccountChangeThatWorksOnTheSecondTryReplacesItsFailure() throws Exception {
        var config = dev.incusspawn.Environment.configDir().resolve("config.yaml");
        java.nio.file.Files.createDirectories(config.getParent());
        java.nio.file.Files.writeString(config, """
                claude:
                  accounts:
                    one:
                      type: api-key
                      apiKey: "sk-ant-api03-test"
                    two:
                      type: api-key
                      apiKey: "sk-ant-api03-test"
                  default: one
                """);
        var daemon = new FakeIncusDaemon().instance("ws", "container", "Stopped", Map.of(
                Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal"));
        var tui = openTui(daemon, new ArrayList<>(), false);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.TAB), runner);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.F3), runner);
        tui.handleEvent(TickEvent.of(1), runner);

        daemon.refuseNextWrite();
        pinTheSecondAccount(tui);
        assertTrue(tui.statusMessage().startsWith("Failed to change the accounts of ws (claude="), tui.statusMessage());

        pinTheSecondAccount(tui);
        assertTrue(tui.statusMessage().startsWith("ws: claude="), tui.statusMessage());
        tui.statusLine.release();
        assertNull(tui.statusMessage());
    }

    private void pinTheSecondAccount(Tui tui) {
        assertEquals(Tui.Mode.INSTANCE_DETAIL, tui.mode());
        tui.handleEvent(KeyEvent.ofChar('a'), runner);
        tui.handleEvent(TickEvent.of(2), runner);
        assertEquals(Tui.Mode.ACCOUNTS, tui.mode());
        tui.handleEvent(KeyEvent.ofKey(KeyCode.RIGHT), runner);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.RIGHT), runner);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.ENTER), runner);
        tui.handleEvent(TickEvent.of(3), runner);
        TuiSnapshot.render(100, 24, tui::render);
    }

    /** A light refresh that ends in an Error, such as running out of memory, must not stop every later one (#3626). */
    @Test
    void aLightRefreshThatEndsInAnErrorDoesNotStopTheNext() throws Exception {
        var daemon = new FakeIncusDaemon()
                .instance("ws", "container", "Stopped", Map.of(
                        Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal"));
        var fetches = new ArrayList<Runnable>();
        var tui = openTui(daemon, fetches, false);
        var incus = tui.incus;
        tui.incus = outOfMemory();

        tui.refreshAfterBackground();
        tui.handleEvent(TickEvent.of(1), runner);
        assertThrows(OutOfMemoryError.class, fetches.removeFirst()::run);

        tui.incus = incus;
        daemon.instance("ws", "container", "Running", Map.of(
                Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal"));
        // Past the debounce, which would hold the next refresh back for a moment
        tui.lastLiveRefreshMs = 0;
        tui.refreshAfterBackground();
        tui.handleEvent(TickEvent.of(2), runner);
        assertEquals(1, fetches.size(), "the next request starts a refresh");
        fetches.removeFirst().run();
        tui.handleEvent(TickEvent.of(3), runner);
        assertEquals("Running", tui.entries.getFirst().status());
    }

    /** What a refresh that ended in an Error was to show is not on screen, so the listing cannot answer for it (#3626). */
    @Test
    void theListingIsNotCurrentAfterALightRefreshThatEndedInAnError() throws Exception {
        var daemon = new FakeIncusDaemon()
                .instance("ws", "container", "Stopped", Map.of(
                        Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal"));
        var fetches = new ArrayList<Runnable>();
        var tui = openTui(daemon, fetches, false);
        var incus = tui.incus;
        try (var watcher = connectedFeed()) {
            tui.eventWatcher = watcher;
            assertTrue(tui.listIsCurrent());

            tui.incus = outOfMemory();
            tui.refreshAfterBackground();
            tui.handleEvent(TickEvent.of(1), runner);
            assertThrows(OutOfMemoryError.class, fetches.removeFirst()::run);
            tui.handleEvent(TickEvent.of(2), runner);
            assertFalse(tui.listIsCurrent(), "an action must ask Incus whether its instance exists");

            tui.incus = incus;
            tui.lastLiveRefreshMs = 0;
            tui.refreshAfterBackground();
            tui.handleEvent(TickEvent.of(3), runner);
            fetches.removeFirst().run();
            tui.handleEvent(TickEvent.of(4), runner);
            assertTrue(tui.listIsCurrent(), "the next listing holds what the lost one was to show");
        }
    }

    /** A second try the listing answers at once ends the first one's failure too, as no key in a dialog does (#3776). */
    @Test
    void aSecondTryTheListingAnswersEndsItsFailedRead() throws Exception {
        var daemon = new FakeIncusDaemon()
                .instance("ws", "container", "Stopped", Map.of(
                        Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal"));
        var tui = openTui(daemon, new ArrayList<>(), false);
        tui.dialogReader = Runnable::run;
        tui.focus(Tui.Panel.INSTANCES);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.F3), runner);
        var incus = tui.incus;
        tui.incus = new IncusClient() {
            @Override public boolean exists(String name) { throw new StackOverflowError("test"); }
        };
        tui.handleEvent(KeyEvent.ofChar('p'), runner);
        assertTrue(tui.statusMessage().startsWith("Failed to act: "), tui.statusMessage());

        tui.incus = incus;
        try (var watcher = connectedFeed()) {
            tui.eventWatcher = watcher;
            assertTrue(tui.listIsCurrent());
            tui.handleEvent(KeyEvent.ofChar('p'), runner);
        }
        assertEquals(Tui.Mode.EDIT, tui.mode());
        assertNull(tui.statusMessage());
    }

    /** The DNS repair runs once a session: one that ended in an Error says so and is tried again (#3663). */
    @Test
    void aDnsRepairThatEndsInAnErrorIsSaidAndTriedAgain() throws Exception {
        var tui = openTui(new FakeIncusDaemon(), new ArrayList<>(), false);
        var writes = new java.util.concurrent.atomic.AtomicInteger();
        tui.incus = new IncusClient() {
            @Override public Map<String, String> networkConfig(String network) {
                return Map.of("ipv4.address", "10.0.0.1/24");
            }
            @Override public String networkConfigGet(String network, String key) {
                writes.incrementAndGet();
                throw new OutOfMemoryError("test");
            }
        };

        for (int repair = 1; repair <= 2; repair++) {
            int expected = repair;
            tui.tryFixStaleDns(new dev.incusspawn.config.SpawnConfig());
            Eventually.await("repair " + repair + " fails", () -> writes.get() == expected && !tui.dnsVerified);
        }
        var screen = TuiSnapshot.toText(TuiSnapshot.render(120, 24, tui::render));
        assertTrue(screen.contains("Failed to update the bridge DNS overrides: java.lang.OutOfMemoryError"), screen);

        // A repair that works ends the failure: no key shows it after that
        tui.incus = new FakeIncusDaemon().client();
        tui.tryFixStaleDns(new dev.incusspawn.config.SpawnConfig());
        Eventually.await("the repair is said", () -> {
            tui.showPendingStatus();
            return "Bridge DNS overrides updated".equals(tui.statusMessage());
        });
        tui.statusLine.release();
        assertNull(tui.statusMessage());
    }

    /** A refresh Incus failed leaves the rows as they were, so the listing cannot answer for what it missed. */
    @Test
    void theListingIsNotCurrentAfterARefreshIncusFailed() throws Exception {
        var daemon = new FakeIncusDaemon()
                .instance("ws", "container", "Stopped", Map.of(
                        Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal"));
        var fetches = new ArrayList<Runnable>();
        var tui = openTui(daemon, fetches, false);
        tui.fullReloadRunner = Runnable::run;
        var working = tui.incus;
        var failing = new FakeIncusDaemon().failInstanceListing().client();
        try (var watcher = connectedFeed()) {
            tui.eventWatcher = watcher;
            tui.incus = failing;
            tui.refreshAfterBackground();
            tui.handleEvent(TickEvent.of(1), runner);
            fetches.removeFirst().run();
            tui.handleEvent(TickEvent.of(2), runner);
            assertFalse(tui.listIsCurrent(), "after a light refresh that failed");

            tui.incus = working;
            tui.handleEvent(KeyEvent.ofChar('r'), runner);
            assertTrue(tui.listIsCurrent(), "a full reload read the listing again");

            tui.incus = failing;
            tui.handleEvent(KeyEvent.ofChar('r'), runner);
            assertFalse(tui.listIsCurrent(), "after a full reload that failed");
        }
    }

    /** `r` reads Incus off the UI thread, keeps the screen live meanwhile, and the tick shows what it read (#3273). */
    @Test
    void aFullReloadReadsIncusOffTheUiThread() throws Exception {
        var daemon = new FakeIncusDaemon()
                .instance("ws", "container", "Stopped", Map.of(
                        Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal"));
        var reloads = new ArrayList<Runnable>();
        var tui = openTui(daemon, new ArrayList<>(), true);
        tui.fullReloadRunner = reloads::add;
        daemon.instance("ws", "container", "Running", Map.of(
                Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal"));
        int requestsBefore = daemon.requests().size();

        tui.handleEvent(KeyEvent.ofChar('r'), runner);
        assertEquals(requestsBefore, daemon.requests().size(), "the key asks Incus nothing on the UI thread");
        assertEquals(1, reloads.size(), "the reload's reads are handed to the runner");
        tui.handleEvent(KeyEvent.ofChar('r'), runner);
        assertEquals(1, reloads.size(), "a press while one runs is served by it");
        assertEquals("Stopped", tui.entries.getFirst().status(), "the listing on screen stays until the read lands");

        reloads.removeFirst().run();
        assertTrue(tui.handleEvent(TickEvent.of(1), runner), "the tick shows what the reload read");
        assertEquals("Running", tui.entries.getFirst().status());
    }

    /** A reload's failure that a later reload overtook, as re-entry after a shell does, is no longer true and is not shown. */
    @Test
    void aFailedFullReloadOvertakenByAnotherShowsNoError() throws Exception {
        var daemon = new FakeIncusDaemon()
                .instance("ws", "container", "Stopped", Map.of(
                        Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal"));
        var reloads = new ArrayList<Runnable>();
        var tui = openTui(daemon, new ArrayList<>(), true);
        tui.fullReloadRunner = reloads::add;

        tui.handleEvent(KeyEvent.ofChar('r'), runner);
        tui.loader.reloadData();
        daemon.failInstanceListing();
        reloads.removeFirst().run();
        tui.handleEvent(TickEvent.of(1), runner);
        assertEquals(Tui.Mode.BROWSE, tui.mode());
    }

    /** A full reload that Incus fails on the table opens the error, as it did when it ran on the key. */
    @Test
    void aFailedFullReloadShowsTheError() throws Exception {
        var daemon = new FakeIncusDaemon()
                .instance("ws", "container", "Stopped", Map.of(
                        Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal"));
        var reloads = new ArrayList<Runnable>();
        var tui = openTui(daemon, new ArrayList<>(), true);
        tui.fullReloadRunner = reloads::add;

        tui.handleEvent(KeyEvent.ofChar('r'), runner);
        daemon.failInstanceListing();
        reloads.removeFirst().run();
        tui.handleEvent(TickEvent.of(1), runner);
        assertEquals(Tui.Mode.ERROR, tui.mode());
        assertEquals("Stopped", tui.entries.getFirst().status(), "the rows it had stay");
    }

    private static Map<String, String> branchWithGithub(String account) {
        return Map.of(Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal",
                Metadata.ACCOUNT_PREFIX + "github", account);
    }

    /** The github account the details' accounts section shows, or null when it shows none. */
    private static String shownGithubAccount(Tui tui) {
        return tui.detailAccountUses.stream().filter(u -> u.namespace().equals("github"))
                .map(dev.incusspawn.config.AccountUsage.Use::account).findFirst().orElse(null);
    }

    /**
     * F3's details read config.yaml, the instance's pins (and for a coordinator the definitions and
     * mcp.yaml) off the UI thread, so a slow disk or a wedged daemon cannot freeze the keypress.
     */
    @Test
    void theDetailsOpenWithoutReadingIncusOrFilesOnTheUiThread() throws Exception {
        var daemon = new FakeIncusDaemon().instance("ws", "container", "Stopped", branchWithGithub("work"));
        var tui = openTui(daemon, new ArrayList<>(), false);
        var reads = new ArrayList<Runnable>();
        tui.detailFilesReader = reads::add;
        daemon.clearRequests();

        tui.handleEvent(KeyEvent.ofKey(KeyCode.TAB), runner);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.F3), runner);

        assertEquals(List.of(), daemon.requests(), "the details' keypress must not wait on Incus");
        assertEquals(1, reads.size(), "the details' files are read off the UI thread");
        reads.removeFirst().run();
        assertTrue(tui.handleEvent(TickEvent.of(1), runner), "the read's result is shown at the next tick");
        assertEquals("work", shownGithubAccount(tui), "the details show the instance's pin");
    }

    /**
     * Two reads of the details can end in either order: an older one that ends last must not
     * replace the newer one, or the tick drops both and the accounts section stays blank.
     */
    @Test
    void anOlderDetailsReadEndingLastDoesNotBlankTheDetails() throws Exception {
        var daemon = new FakeIncusDaemon().instance("ws", "container", "Stopped", branchWithGithub("work"));
        var fetches = new ArrayList<Runnable>();
        var tui = openTui(daemon, fetches, false);
        var reads = new ArrayList<Runnable>();
        tui.detailFilesReader = reads::add;

        tui.handleEvent(KeyEvent.ofKey(KeyCode.TAB), runner);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.F3), runner);
        // An account change ending while the first read runs asks for a second one
        tui.detailAccountsStale.set(true);
        tui.refreshAfterBackground();
        tui.handleEvent(TickEvent.of(1), runner);
        fetches.removeFirst().run();
        tui.handleEvent(TickEvent.of(2), runner);
        assertEquals(2, reads.size(), "the applied refresh reads the details again");

        reads.removeLast().run();
        reads.removeFirst().run();
        tui.handleEvent(TickEvent.of(3), runner);
        assertEquals("work", shownGithubAccount(tui), "the newer read is shown");
    }

    /**
     * A refresh fetched before an account change ended, and applied after it, still holds the old
     * pin: the details must show the new account, so they ask Incus rather than the listing.
     */
    @Test
    void anAccountChangeDuringARefreshShowsTheNewAccount() throws Exception {
        var daemon = new FakeIncusDaemon().instance("ws", "container", "Stopped", branchWithGithub("work"));
        var fetches = new ArrayList<Runnable>();
        var tui = openTui(daemon, fetches, false);
        var reads = new ArrayList<Runnable>();
        tui.detailFilesReader = reads::add;
        tui.handleEvent(KeyEvent.ofKey(KeyCode.TAB), runner);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.F3), runner);
        reads.removeFirst().run();
        tui.handleEvent(TickEvent.of(1), runner);
        assertEquals("work", shownGithubAccount(tui));

        // A refresh fetches the listing just before the change stamps the new pin
        tui.refreshAfterBackground();
        tui.handleEvent(TickEvent.of(2), runner);
        fetches.removeFirst().run();
        daemon.instance("ws", "container", "Stopped", branchWithGithub("home"));
        // The change's task ends, then the earlier fetch is applied
        tui.detailAccountsStale.set(true);
        tui.handleEvent(TickEvent.of(3), runner);

        assertEquals(1, reads.size(), "the applied refresh reads the details again");
        reads.removeFirst().run();
        tui.handleEvent(TickEvent.of(4), runner);
        assertEquals("home", shownGithubAccount(tui), "the details show the account the change set");
    }

    /**
     * An account change that ends while the edit dialog covers the details is shown once the
     * person is back in them, without waiting for a refresh that may never come.
     */
    @Test
    void anAccountChangeEndingUnderTheEditDialogShowsOnceBackInTheDetails() throws Exception {
        var daemon = new FakeIncusDaemon().instance("ws", "container", "Stopped", branchWithGithub("work"));
        var tui = openTui(daemon, new ArrayList<>(), false);
        var reads = new ArrayList<Runnable>();
        tui.detailFilesReader = reads::add;
        tui.handleEvent(KeyEvent.ofKey(KeyCode.TAB), runner);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.F3), runner);
        reads.removeFirst().run();
        tui.handleEvent(TickEvent.of(1), runner);
        assertEquals("work", shownGithubAccount(tui));

        tui.handleEvent(KeyEvent.ofChar('p'), runner);
        // The change's task ends while the edit dialog covers the details
        daemon.instance("ws", "container", "Stopped", branchWithGithub("home"));
        tui.detailAccountsStale.set(true);
        tui.handleEvent(TickEvent.of(2), runner);
        assertEquals(List.of(), reads, "nothing is read while the details are covered");

        tui.handleEvent(KeyEvent.ofKey(KeyCode.ESCAPE), runner);
        tui.handleEvent(TickEvent.of(3), runner);
        assertEquals(1, reads.size(), "back in the details, they are read again");
        reads.removeFirst().run();
        tui.handleEvent(TickEvent.of(4), runner);
        assertEquals("home", shownGithubAccount(tui), "the details show the account the change set");
    }

    /**
     * A rename keeps the cursor on the instance it renamed once the light refresh lands, rather
     * than taking the old name as deleted and moving to a neighbour.
     */
    @Test
    void theSelectionFollowsARenameWhenTheRefreshLands() throws Exception {
        Map<String, String> branch = Map.of(Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal",
                Metadata.PROFILE, "tpl-minimal");
        var daemon = new FakeIncusDaemon()
                .instance("aaa", "container", "Stopped", branch)
                .instance("bbb", "container", "Stopped", branch);
        var fetches = new ArrayList<Runnable>();
        var tui = openTui(daemon, fetches, false);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.TAB), runner);
        assertEquals("aaa", tui.selectedInstance().name());

        tui.handleEvent(KeyEvent.ofKey(KeyCode.F6), runner);
        for (int i = 0; i < 3; i++) tui.handleEvent(KeyEvent.ofKey(KeyCode.BACKSPACE), runner);
        for (var c : "zzz".toCharArray()) tui.handleEvent(KeyEvent.ofChar(c), runner);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.ENTER), runner);
        assertTrue(daemon.client().exists("zzz"));

        tui.handleEvent(TickEvent.of(1), runner);
        fetches.removeFirst().run();
        tui.handleEvent(TickEvent.of(2), runner);
        assertEquals("zzz", tui.selectedInstance().name(), "the cursor follows the renamed instance");
    }

    /**
     * A purpose or a name changed in the edit dialog changes nothing on disk, so the listing is
     * refreshed by the light path off the UI thread, never by a full reload on the keypress.
     */
    @Test
    void anEditRefreshesTheListingOffTheUiThread() throws Exception {
        var daemon = new FakeIncusDaemon()
                .instance("ws", "container", "Stopped", Map.of(
                        Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal"));
        var fetches = new ArrayList<Runnable>();
        var tui = openTui(daemon, fetches, false);
        daemon.clearRequests();

        for (var key : List.of(KeyEvent.ofKey(KeyCode.TAB), KeyEvent.ofChar('p'), KeyEvent.ofChar('x'),
                KeyEvent.ofKey(KeyCode.ENTER))) {
            tui.handleEvent(key, runner);
        }
        assertEquals("x", daemon.client().readInstance("ws").metadata().path("config").pathText(Metadata.PURPOSE, ""));
        daemon.clearRequests();
        assertTrue(tui.needsRefresh.get(), "the edit asks for a light refresh");

        tui.handleEvent(TickEvent.of(1), runner);
        assertEquals(1, fetches.size(), "the listing is read on the background runner");
        assertEquals(List.of(), daemon.requests(), "nothing is read from Incus on the UI thread");
        fetches.removeFirst().run();
        tui.handleEvent(TickEvent.of(2), runner);
        assertEquals("x", tui.entries.getFirst().metadata().path("config").pathText(Metadata.PURPOSE, ""));
    }

    /**
     * Stopping a running instance for its new name, and the rename, run as a background task: the
     * key asks Incus nothing, and the table stays live until the tick shows what the edit did (#3273).
     */
    @Test
    void theStopAndRenameOfAnEditRunOffTheUiThread() throws Exception {
        var daemon = new FakeIncusDaemon()
                .instance("ws", "container", "Running", Map.of(
                        Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal"));
        var tasks = new ArrayList<Runnable>();
        var tui = openTui(daemon, new ArrayList<>(), false, tasks::add);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.TAB), runner);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.F6), runner);
        tui.handleEvent(KeyEvent.ofChar('2'), runner);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.ENTER), runner);
        assertEquals(Tui.Mode.CONFIRM_STOP_FOR_RENAME, tui.mode());
        daemon.clearRequests();

        tui.handleEvent(KeyEvent.ofChar('y'), runner);
        // Its one read, the existence check every action makes while no event feed is up, is the reader's
        assertEquals(List.of(), daemon.requests().stream().filter(r -> !r.startsWith("GET ")).toList(),
                "the key stops and renames nothing on the UI thread");
        assertEquals(Tui.Mode.BROWSE, tui.mode(), "the table is back while the task runs");
        assertEquals(1, tasks.size());

        tasks.removeFirst().run();
        assertTrue(daemon.client().exists("ws2"));
        tui.handleEvent(TickEvent.of(1), runner);
        assertEquals("Renamed ws to ws2", tui.statusMessage());
    }

    /**
     * F4 reads the source and config.yaml off the UI thread, then opens the branch dialog; a dialog
     * whose read lands after the screen moved on is not opened over it (#3273).
     */
    @Test
    void theBranchDialogReadsIncusOffTheUiThread() throws Exception {
        var daemon = new FakeIncusDaemon()
                .instance("ws", "container", "Stopped", Map.of(
                        Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal"));
        var reads = new ArrayList<Runnable>();
        var tui = openTui(daemon, new ArrayList<>(), false);
        tui.dialogReader = reads::add;
        tui.handleEvent(KeyEvent.ofKey(KeyCode.TAB), runner);
        daemon.clearRequests();

        tui.handleEvent(KeyEvent.ofKey(KeyCode.F4), runner);
        assertEquals(List.of(), daemon.requests(), "the key asks Incus nothing on the UI thread");
        // First the existence check every action makes while no event feed is up (#3363)
        assertEquals(1, reads.size());
        reads.removeFirst().run();
        assertEquals(List.of("GET /1.0/instances/ws"), daemon.requests());
        tui.handleEvent(TickEvent.of(1), runner);
        assertEquals(1, reads.size());
        assertEquals(Tui.Mode.BROWSE, tui.mode(), "the table stays live while it reads");
        daemon.clearRequests();
        reads.removeFirst().run();
        assertFalse(daemon.requests().isEmpty(), "the source is read by the reader, not on the UI thread");
        tui.handleEvent(TickEvent.of(1), runner);
        assertEquals(Tui.Mode.BRANCH, tui.mode());

        tui.handleEvent(KeyEvent.ofKey(KeyCode.ESCAPE), runner);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.F4), runner);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.F3), runner);
        reads.removeFirst().run();
        tui.handleEvent(TickEvent.of(2), runner);
        assertEquals(Tui.Mode.INSTANCE_DETAIL, tui.mode(), "the details opened meanwhile stay");
    }

    /**
     * Enter in the accounts dialog reads config.yaml and the instance off the UI thread: the dialog
     * stays and says it is checking, Esc still closes it, and a refusal is shown in it (#3354).
     */
    @Test
    void theAccountsDialogChecksAChangeOffTheUiThread() throws Exception {
        var daemon = oauthBuiltInstanceWithAnApiKeyAccount();
        var reads = new ArrayList<Runnable>();
        var tui = openTui(daemon, new ArrayList<>(), false);
        tui.dialogReader = reads::add;
        tui.handleEvent(KeyEvent.ofKey(KeyCode.TAB), runner);
        tui.handleEvent(KeyEvent.ofChar('a'), runner);
        // The existence check, then the dialog's own read
        reads.removeFirst().run();
        tui.handleEvent(TickEvent.of(1), runner);
        reads.removeFirst().run();
        tui.handleEvent(TickEvent.of(1), runner);
        assertEquals(Tui.Mode.ACCOUNTS, tui.mode());

        // Pin the API key account, which this OAuth-built instance cannot honour
        tui.handleEvent(KeyEvent.ofKey(KeyCode.RIGHT), runner);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.RIGHT), runner);
        daemon.clearRequests();
        tui.handleEvent(KeyEvent.ofKey(KeyCode.ENTER), runner);
        assertEquals(List.of(), daemon.requests(), "Enter asks Incus nothing on the UI thread");
        assertEquals(1, reads.size(), "the check's read is handed to the reader");
        assertEquals(Tui.Mode.ACCOUNTS, tui.mode(), "the dialog stays while it is checked");
        assertTrue(TuiSnapshot.toText(TuiSnapshot.render(100, 24, tui::render)).contains(AccountsModal.CHECKING));

        reads.removeFirst().run();
        assertFalse(daemon.requests().isEmpty(), "the reader asks Incus");
        tui.handleEvent(TickEvent.of(2), runner);
        assertEquals(Tui.Mode.ACCOUNTS, tui.mode(), "a refusal is shown in the dialog");
        var screen = TuiSnapshot.toText(TuiSnapshot.render(100, 24, tui::render));
        assertTrue(screen.contains("was built for claude 'oauth'"), screen);

        // Esc closes it while a check is out, and the late answer opens nothing
        tui.handleEvent(KeyEvent.ofKey(KeyCode.ENTER), runner);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.ESCAPE), runner);
        assertEquals(Tui.Mode.BROWSE, tui.mode());
        reads.removeFirst().run();
        tui.handleEvent(TickEvent.of(3), runner);
        assertEquals(Tui.Mode.BROWSE, tui.mode());
    }

    /**
     * The same check with a reader that runs it in place, as most TUI tests' does: it still counts
     * as off the UI thread, so the refusal is shown and the test is not failed for a read the
     * person's TUI makes in the background (#3359).
     */
    @Test
    void theAccountsCheckRunInPlaceIsStillOffTheUiThread() throws Exception {
        var daemon = oauthBuiltInstanceWithAnApiKeyAccount();
        var tui = openTui(daemon, new ArrayList<>(), false);
        tui.dialogReader = Runnable::run;
        tui.handleEvent(KeyEvent.ofKey(KeyCode.TAB), runner);
        tui.handleEvent(KeyEvent.ofChar('a'), runner);
        assertEquals(Tui.Mode.ACCOUNTS, tui.mode());
        tui.handleEvent(KeyEvent.ofKey(KeyCode.RIGHT), runner);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.RIGHT), runner);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.ENTER), runner);
        tui.handleEvent(TickEvent.of(1), runner);
        assertEquals(Tui.Mode.ACCOUNTS, tui.mode(), "a refusal is shown in the dialog");
        var screen = TuiSnapshot.toText(TuiSnapshot.render(100, 24, tui::render));
        assertTrue(screen.contains("was built for claude 'oauth'"), screen);
    }

    /** The TUI says what 'isx account set' says of a ChatGPT account: a start delivers it (#3348). */
    @Test
    void aMoveToChatGptSaysWhenCodexUsesIt() throws Exception {
        var stopped = moveToChatGpt("Stopped");
        assertTrue(stopped.warningLog.entries().isEmpty(), stopped.warningLog.entries().toString());
        var screen = TuiSnapshot.toText(TuiSnapshot.render(100, 24, stopped::render));
        assertTrue(screen.contains("Codex in ws will use the openai account 'oss-pro' when ws next starts."), screen);

        var running = moveToChatGpt("Running");
        assertTrue(running.warningLog.entries().stream().anyMatch(e -> e.message().contains("run 'isx stop ws'")),
                running.warningLog.entries().toString());
        screen = TuiSnapshot.toText(TuiSnapshot.render(100, 24, running::render));
        assertTrue(screen.contains("ws: openai=oss-pro (a warning says what to restart)"), screen);
    }

    private Tui moveToChatGpt(String status) throws Exception {
        var config = dev.incusspawn.Environment.configDir().resolve("config.yaml");
        java.nio.file.Files.createDirectories(config.getParent());
        java.nio.file.Files.writeString(config, """
                openai:
                  accounts:
                    key: { apiKey: "sk-one" }
                    oss-pro: { type: chatgpt }
                  default: key
                """);
        new dev.incusspawn.proxy.ChatGptSessionStore().create("oss-pro",
                new dev.incusspawn.proxy.ChatGptSessionStore.Tokens("id", "access", "refresh", "acct"));
        var daemon = new FakeIncusDaemon().instance("ws", "container", status, Map.of(
                Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal"));
        var tui = openTui(daemon, new ArrayList<>(), false);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.TAB), runner);
        tui.handleEvent(KeyEvent.ofChar('a'), runner);
        assertEquals(Tui.Mode.ACCOUNTS, tui.mode());
        tui.handleEvent(KeyEvent.ofKey(KeyCode.RIGHT), runner);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.RIGHT), runner);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.ENTER), runner);
        tui.handleEvent(TickEvent.of(1), runner);
        return tui;
    }

    /** An instance built on the OAuth account, and a config.yaml that also holds an API key account. */
    private static FakeIncusDaemon oauthBuiltInstanceWithAnApiKeyAccount() throws java.io.IOException {
        var config = dev.incusspawn.Environment.configDir().resolve("config.yaml");
        java.nio.file.Files.createDirectories(config.getParent());
        java.nio.file.Files.writeString(config, """
                claude:
                  accounts:
                    oauth:
                      type: oauth
                      oauthToken: "sk-ant-oat01-test"
                    api:
                      type: api-key
                      apiKey: "sk-ant-api03-test"
                  default: oauth
                """);
        return new FakeIncusDaemon()
                .instance("ws", "container", "Stopped", Map.of(
                        Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal",
                        Metadata.ACCOUNT_IDENTITY_PREFIX + "claude", "oauth"));
    }

    /**
     * With the production {@link ToolDefLoader} (which reads {@code config.yaml} for search paths),
     * a full reload reads tool definitions off the UI thread and swaps them in on the tick without
     * reading {@code config.yaml} on the UI thread.
     */
    @Test
    void aFullReloadWithProductionToolDefLoaderReadsConfigAndToolsOffTheUiThread() throws Exception {
        // A built template with a definition fingerprint, so its row is compared with the tools' fingerprints.
        var daemon = new FakeIncusDaemon()
                .instance("tpl-minimal", "container", "Stopped", Map.of(
                        Metadata.TYPE, Metadata.TYPE_BASE, Metadata.DEFINITION_SHA, "stale"))
                .instance("ws", "container", "Stopped", Map.of(
                        Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal"));
        // Whether its actions are offered depends on a feature config.yaml turns on (#3657)
        var gated = new ToolDef();
        gated.setName("gated-tool");
        gated.setFeature("some-feature");
        var template = new ImageDef();
        template.setName("tpl-minimal");
        template.setTools(List.of(new ToolDef.ToolRef("gated-tool")));
        var built = new BuildSource(Map.of("tpl-minimal", template), Map.of(), Map.of(), Map.of());
        var reloads = new ArrayList<Runnable>();
        var tui = openTui(daemon, new ArrayList<>(), true);
        // Use the production no-arg ToolDefLoader (searchPaths == null -> reads SpawnConfig.load()).
        tui.toolDefLoader = new ToolDefLoader();
        tui.cdiTools = List.of(new YamlToolSetup(gated));
        tui.fullReloadRunner = reloads::add;

        // Pressing 'r' schedules readReload off the UI thread; applying it on the tick runs under UiThread.
        dev.incusspawn.util.UiThread.within(() -> tui.handleEvent(KeyEvent.ofChar('r'), runner));
        assertEquals(1, reloads.size());

        daemon.instance("ws", "container", "Running", Map.of(
                Metadata.TYPE, "branch", Metadata.PARENT, "tpl-minimal", Metadata.PROFILE, "tpl-minimal",
                Metadata.BUILD_SOURCE, built.toJson()));

        // Run the off-thread reload (leaving UI thread, as fullReloadRunner's virtual thread does).
        dev.incusspawn.util.UiThread.leaving(reloads.removeFirst()).run();

        // Applying the completed reload on the UI thread must not read config.yaml.
        assertTrue(dev.incusspawn.util.UiThread.within(() -> tui.handleEvent(TickEvent.of(1), runner)));
        assertEquals("Running", tui.entries.getFirst().status());
    }
}
