package dev.incusspawn.tui;

import dev.incusspawn.command.InstanceListing;
import dev.incusspawn.command.IsolatedHome;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusEventStream;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.BranchFlow;
import dev.incusspawn.lifecycle.LinuxBranching;
import dev.incusspawn.proxy.HealthEndpoint;
import dev.incusspawn.tool.ShellMenu;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.util.Eventually;
import dev.tamboui.tui.TuiRunner;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import dev.tamboui.tui.event.TickEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

/**
 * A branch made from the TUI's dialog, from the dialog's opening to the branch's start, asks Incus
 * and the proxy what {@code isx branch} asks (#3378): the dialog reads the source, the confirm's
 * proxy check reads the bridge and asks {@code /health}, and the branch takes all three.
 */
@ExtendWith({IsolatedHome.class, LinuxBranching.class})
class TuiBranchRequestBudgetTest {

    private static final String SOURCE = "dev-0";

    private TuiRunner runner;
    private Tui tui;
    private final BlockingQueue<String> events = new LinkedBlockingQueue<>();

    @AfterEach
    void close() {
        if (tui != null && tui.eventWatcher != null) tui.eventWatcher.close();
        if (runner != null) runner.close();
    }

    private static FakeIncusDaemon daemon() {
        return new FakeIncusDaemon()
                .instance(SOURCE, "container", "Stopped", Map.of(
                        Metadata.TYPE, "branch", Metadata.PARENT, "tpl-dev", Metadata.PROFILE, "tpl-dev"))
                .network("incusbr0", Map.of("ipv4.address", "127.0.0.1/24"));
    }

    /** {@code daemon}'s client, with no wait for a guest that the fake daemon does not run. */
    private static IncusClient client(FakeIncusDaemon daemon) {
        var incus = spy(daemon.client());
        doReturn("").when(incus).pollUntilReadyOutput(any(), anyInt(), any(), anyMap(), any(String[].class));
        return incus;
    }

    /** The TUI with its branch dialog open on {@link #SOURCE}, its event feed connected. */
    private Tui branchDialog(FakeIncusDaemon daemon, IncusClient incus) throws Exception {
        runner = TuiRunner.create(Tui.runnerConfig().backend(new HeadlessBackend(100, 24))
                .shutdownHook(false).noTick().build());
        tui = new Tui() {
            @Override String displayVersion() { return "1.2.3"; }
            @Override String currentVersion() { return "1.2.3"; }
            @Override void refreshHealth() {}
        };
        tui.useDefinitions(new LinkedHashMap<>(), new ToolDefLoader(List.of()), List.of());
        tui.startSession(incus, new BackgroundTaskManager(Runnable::run), new FlockInstanceLockManager(),
                InstanceListing.collectEntries(incus.listJson()));
        tui.liveRefreshRunner = r -> {};
        tui.dialogReader = r -> dev.incusspawn.util.UiThread.leaving(r).run();
        // Checked earlier in the session, as the TUI does once
        tui.dnsVerified = true;
        tui.watchEvents(() -> new IncusEventStream() {
            @Override public String next() throws java.io.IOException {
                try {
                    return events.take();
                } catch (InterruptedException e) {
                    throw new java.io.IOException(e);
                }
            }
            @Override public void close() { events.add(""); }
        });
        Eventually.await("the event feed connects", () -> tui.eventWatcher.isConnected());
        // The listing has caught up with the subscription's resync
        tui.liveRefreshRequested.set(false);

        tui.handleEvent(KeyEvent.ofKey(KeyCode.TAB), runner);
        // From here: the dialog's read of the source is the one isx branch makes
        daemon.clearRequests();
        tui.handleEvent(KeyEvent.ofKey(KeyCode.F4), runner);
        tui.handleEvent(TickEvent.of(1), runner);
        assertEquals(Tui.Mode.BRANCH, tui.mode());
        return tui;
    }

    /** Enter on the dialog, then the branch the TUI makes once it has quit, through its start. */
    private String confirmAndBranch(Tui tui, IncusClient incus) {
        tui.handleEvent(KeyEvent.ofKey(KeyCode.ENTER), runner);
        tui.handleEvent(TickEvent.of(2), runner);
        assertEquals(Tui.PendingAction.BRANCH, tui.pendingAction(), tui.statusMessage());
        var name = tui.pendingActionTarget().name();
        doReturn(null).when(incus).interactiveShell(eq(name), eq("agentuser"), any(IncusClient.ShellPrep.class), any(ShellMenu.class));
        new ShellLaunch(tui).createBranchFromModal(InstanceName.of(name));
        return name;
    }

    private static List<String> throughStart(FakeIncusDaemon daemon, String name) {
        var requests = daemon.requests();
        var start = requests.indexOf("PUT /1.0/instances/" + name + "/state");
        assertTrue(start >= 0, () -> String.join("\n", requests));
        return requests.subList(0, start + 2).stream().sorted().toList();
    }

    @Test
    void aBranchFromTheDialogAsksWhatIsxBranchAsks() throws Exception {
        var tuiDaemon = daemon();
        var tuiIncus = client(tuiDaemon);
        var tui = branchDialog(tuiDaemon, tuiIncus);
        var request = tui.branch.request(tui.branch.name());
        String name;
        try (var health = HealthEndpoint.reportingPid(ProcessHandle.current().pid())) {
            name = confirmAndBranch(tui, tuiIncus);
            assertEquals(1, health.asked(), "the branch's drift check takes the confirm's answer");
        }
        var fromTui = throughStart(tuiDaemon, name);

        // isx branch: the source read once, then preflight and the branch
        var cliDaemon = daemon();
        var cliIncus = client(cliDaemon);
        try (var health = HealthEndpoint.reportingPid(ProcessHandle.current().pid())) {
            var source = cliIncus.instanceMetadataOrThrow(SOURCE);
            BranchFlow.create(cliIncus, BranchFlow.preflight(cliIncus, request, Map.of(), null, source));
            assertEquals(1, health.asked());
        }
        assertEquals(throughStart(cliDaemon, name), fromTui,
                "More is a latency regression; fewer is an improvement: lower the CLI's budget too");
    }

    @Test
    void aSourceARebuildSwappedInSinceTheDialogReadItIsReadAgain() throws Exception {
        // The swap's events are still in transit when Enter is pressed: the feed brings none here
        var daemon = daemon();
        var incus = client(daemon);
        var tui = branchDialog(daemon, incus);
        daemon.instance(SOURCE + "-build", "container", "Stopped", Map.of(
                Metadata.TYPE, "branch", Metadata.PARENT, "tpl-dev", Metadata.PROFILE, "tpl-dev"));
        dev.incusspawn.lifecycle.TemplateLock.replace(incus, SOURCE + "-build", SOURCE,
                new dev.incusspawn.util.RecordingOutput());
        assertEquals(null, tui.branchSourceIfCurrent(SOURCE), "the dialog's read is of the template swapped out");
        daemon.clearRequests();
        try (var health = HealthEndpoint.reportingPid(ProcessHandle.current().pid())) {
            var name = confirmAndBranch(tui, incus);
            var requests = throughStart(daemon, name);
            assertEquals(1, requests.stream().filter(("GET /1.0/instances/" + SOURCE)::equals).count(),
                    () -> String.join("\n", requests));
        }
    }

    /**
     * An update of the source, a rename (whose event names only the new name), or an update of a
     * profile, whose devices and config the source's read holds too, with no instance event of its own: an {@code incus profile device add} while the dialog
     * is open must be judged by the branch's checks.
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {
            "{\"type\":\"lifecycle\",\"metadata\":{\"action\":\"instance-updated\",\"name\":\"dev-0\","
                    + "\"source\":\"/1.0/instances/dev-0\",\"project\":\"default\"}}",
            "{\"type\":\"lifecycle\",\"metadata\":{\"action\":\"profile-updated\",\"name\":\"default\","
                    + "\"source\":\"/1.0/profiles/default\",\"project\":\"default\"}}",
            // A rename names the new name alone
            "{\"type\":\"lifecycle\",\"metadata\":{\"action\":\"instance-renamed\",\"name\":\"dev-x\","
                    + "\"source\":\"/1.0/instances/dev-x\",\"project\":\"default\"}}"})
    void aSourceAnEventChangedSinceTheDialogReadItIsReadAgain(String event) throws Exception {
        var daemon = daemon();
        var incus = client(daemon);
        var tui = branchDialog(daemon, incus);
        events.add(event);
        Eventually.await("the event arrives", () -> tui.branchSourceIfCurrent(SOURCE) == null);
        tui.liveRefreshRequested.set(false);
        daemon.clearRequests();
        try (var health = HealthEndpoint.reportingPid(ProcessHandle.current().pid())) {
            var name = confirmAndBranch(tui, incus);
            var requests = throughStart(daemon, name);
            assertEquals(1, requests.stream().filter(("GET /1.0/instances/" + SOURCE)::equals).count(),
                    () -> String.join("\n", requests));
        }
    }
}
