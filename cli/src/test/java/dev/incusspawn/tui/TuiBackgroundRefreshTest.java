package dev.incusspawn.tui;

import dev.incusspawn.command.InstanceListing;
import dev.incusspawn.command.IsolatedHome;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tool.ToolDefLoader;
import dev.tamboui.tui.TuiRunner;
import dev.tamboui.tui.event.TickEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Background-task completion refreshes ({@code needsRefresh}) run off the UI thread through the
 * light refresh path instead of running {@code reloadData()} inside {@code Tui.render()}.
 */
@ExtendWith(IsolatedHome.class)
class TuiBackgroundRefreshTest {

    private TuiRunner runner;
    private final java.util.concurrent.atomic.AtomicInteger healthChecks = new java.util.concurrent.atomic.AtomicInteger();

    @AfterEach
    void close() {
        if (runner != null) runner.close();
    }

    private Tui openTui(FakeIncusDaemon daemon, List<Runnable> queuedFetches, boolean liveRefreshEnabled) throws Exception {
        runner = TuiRunner.create(Tui.runnerConfig().backend(new HeadlessBackend(100, 24))
                .shutdownHook(false).noTick().build());
        var tui = new Tui() {
            @Override boolean showProxyError() { return false; }
            @Override String displayVersion() { return "1.2.3"; }
            @Override String currentVersion() { return "1.2.3"; }
            @Override void refreshHealth() { healthChecks.incrementAndGet(); }
        };
        tui.liveRefreshEnabled = liveRefreshEnabled;
        tui.liveRefreshRunner = queuedFetches::add;
        tui.useDefinitions(new LinkedHashMap<>(), new ToolDefLoader(List.of()), List.of());
        tui.startSession(daemon.client(), new BackgroundTaskManager(Runnable::run), new FlockInstanceLockManager(),
                InstanceListing.collectEntries(daemon.client().listJson()));
        return tui;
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
}
