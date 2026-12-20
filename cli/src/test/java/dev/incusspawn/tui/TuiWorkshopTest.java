package dev.incusspawn.tui;

import dev.incusspawn.command.InstanceListing;
import dev.incusspawn.command.IsolatedHome;
import dev.incusspawn.command.WorkshopDesk;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.workshop.DestinationPolicy;
import dev.incusspawn.workshop.StagingStore;
import dev.incusspawn.workshop.WorkshopManifest.DefinitionKind;
import dev.incusspawn.workshop.WorkshopManifest.PendingReadRequest;
import dev.incusspawn.workshop.WorkshopManifest.ReadTier;
import dev.tamboui.tui.TuiRunner;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import dev.tamboui.tui.event.TickEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The workshop in the TUI (#3340): {@code W} on a template lends the terminal to a workshop for it,
 * the header counts what the sessions have waiting, read off the UI thread by a poll, and {@code v}
 * opens the review whose save-and-build lends the terminal to the build.
 */
@ExtendWith(IsolatedHome.class)
class TuiWorkshopTest {

    @TempDir
    Path tmp;

    private TuiRunner runner;
    private StagingStore store;
    /** The workshop reads the TUI handed off, run when a test says. */
    private final List<Runnable> polls = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        store = new StagingStore(tmp.resolve("staging"));
        store.createSession("s1", ReadTier.METADATA, "workshop-s1", "tpl-agent", null);
        Files.createDirectories(ImageDef.userImagesDir());
    }

    @AfterEach
    void close() {
        if (runner != null) runner.close();
    }

    private Tui tui(boolean holdPolls) throws Exception {
        return tui(holdPolls, false);
    }

    private Tui tui(boolean holdPolls, boolean running) throws Exception {
        runner = TuiRunner.create(Tui.runnerConfig().backend(new HeadlessBackend(120, 24))
                .shutdownHook(false).noTick().build());
        var daemon = new FakeIncusDaemon()
                .instance("tpl-minimal", "container", "Stopped", Map.of(Metadata.TYPE, Metadata.TYPE_BASE));
        if (running) {
            daemon.instance("work-1", "container", "Running", Map.of(Metadata.TYPE, "branch",
                    Metadata.PROFILE, "tpl-minimal", Metadata.PARENT, "tpl-minimal"));
        }
        var tui = new Tui() {
            @Override
            dev.incusspawn.proxy.ProxyHealthCheck.ProxyStatus proxyStatus(dev.incusspawn.incus.BridgeRead bridge, SpawnConfig config) {
                return dev.incusspawn.proxy.ProxyHealthCheck.ProxyStatus.RUNNING;
            }
        };
        tui.workshopStore = store;
        tui.workshopWorker = holdPolls ? polls::add : Runnable::run;
        var minimal = new ImageDef();
        minimal.setName("tpl-minimal");
        minimal.setImage("fedora-44");
        var defs = new LinkedHashMap<String, ImageDef>();
        defs.put("tpl-minimal", minimal);
        tui.useDefinitions(defs, new ToolDefLoader(List.of()), List.of());
        tui.startSession(daemon.client(), new BackgroundTaskManager(Runnable::run), new FlockInstanceLockManager(),
                InstanceListing.collectEntries(daemon.client().listJson()));
        return tui;
    }

    private void press(Tui tui, KeyEvent... keys) throws Exception {
        for (var key : keys) tui.handleEvent(key, runner);
    }

    private static String screen(Tui tui) {
        return TuiSnapshot.toText(TuiSnapshot.render(120, 24, tui::render));
    }

    private void stageCreate(String name) throws Exception {
        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(config.getSearchPaths(), ignored -> {});
        store.stageCreate("s1", DefinitionKind.TEMPLATE, name,
                DestinationPolicy.of(config).resolveCreate(DefinitionKind.TEMPLATE, name, null, live),
                "name: " + name + "\nparent: tpl-minimal\n", "");
    }

    @Test
    void theWorkshopKeyLendsTheTerminalToAWorkshopForTheSelectedTemplate() throws Exception {
        var tui = tui(true);

        press(tui, KeyEvent.ofChar('W'));

        assertEquals(Tui.PendingAction.WORKSHOP, tui.pendingAction());
        assertEquals("tpl-minimal", tui.pendingActionTarget().name());
    }

    @Test
    void theHeaderCountsWhatTheSessionsHaveWaitingOnceThePollReadIt() throws Exception {
        var tui = tui(true);
        stageCreate("tpl-web");
        store.recordPendingRead("s1", new PendingReadRequest(DefinitionKind.TEMPLATE, "tpl-one", "user",
                null, "", Instant.now()));
        assertFalse(screen(tui).contains("Workshop:"));

        tui.handleEvent(TickEvent.of(1), runner);
        // The read is handed off, never made on the UI thread
        assertEquals(1, polls.size());
        assertFalse(screen(tui).contains("Workshop:"));
        polls.removeFirst().run();
        tui.handleEvent(TickEvent.of(2), runner);

        var header = screen(tui).lines().findFirst().orElse("");
        assertTrue(header.contains("⚠ Workshop: 1 read request, 1 proposal (v)"), header);
    }

    @Test
    void theRunningBadgeStaysWhileAProposalWaits() throws Exception {
        var tui = tui(false, true);
        stageCreate("tpl-web");
        assertTrue(screen(tui).lines().findFirst().orElse("").contains("running"), screen(tui));

        tui.handleEvent(TickEvent.of(1), runner);

        var header = screen(tui).lines().findFirst().orElse("");
        assertTrue(header.contains("Workshop: 1 proposal (v)") && header.contains("1 container running"), header);
    }

    @Test
    void aNewPollStartsOnlyAfterTheLastOneEnded() throws Exception {
        var tui = tui(true);
        tui.pollWorkshop();
        tui.workshopPolledAt = Long.MIN_VALUE / 2;
        tui.pollWorkshop();
        assertEquals(1, polls.size());
    }

    @Test
    void theBadgeSaysOnlyWhatWaits() {
        assertNull(MainScreen.workshopBadge(WorkshopDesk.Summary.EMPTY));
        var proposals = new WorkshopDesk.Summary(List.of(new WorkshopDesk.Waiting("s1", "w", Instant.EPOCH, 2, 0)), List.of());
        assertEquals("  Workshop: 2 proposals (v)", MainScreen.workshopBadge(proposals));
    }

    @Test
    void theReviewKeyOpensTheSessionAndSaveAndBuildLendsTheTerminalToTheBuild() throws Exception {
        stageCreate("tpl-web");
        var tui = tui(false);
        tui.handleEvent(TickEvent.of(1), runner);

        press(tui, KeyEvent.ofChar('v'));
        // The session is read off the UI thread, and shown on the tick after
        assertTrue(screen(tui).contains("Reading the session"), screen(tui));
        tui.handleEvent(TickEvent.of(2), runner);
        var screen = screen(tui);
        assertTrue(screen.contains("Workshop session \"s1\"") && screen.contains("NEW tpl-web"), screen);

        press(tui, KeyEvent.ofChar('b'));
        tui.handleEvent(TickEvent.of(3), runner);

        assertTrue(Files.exists(ImageDef.userImagesDir().resolve("tpl-web.yaml")));
        assertEquals(Tui.PendingAction.BUILD_TEMPLATE, tui.pendingAction());
        assertArrayEquals(new String[] {"tpl-web"}, tui.pendingBuildArgs());
    }

    @Test
    void aSaveAndBuildThatEndsUnderAnotherDialogStartsNoBuild() throws Exception {
        stageCreate("tpl-web");
        var tui = tui(true);
        tui.handleEvent(TickEvent.of(1), runner);
        while (!polls.isEmpty()) polls.removeFirst().run();
        tui.handleEvent(TickEvent.of(2), runner);
        press(tui, KeyEvent.ofChar('v'));
        while (!polls.isEmpty()) polls.removeFirst().run();
        tui.handleEvent(TickEvent.of(3), runner);
        assertTrue(screen(tui).contains("NEW tpl-web"), screen(tui));

        // b, then Esc while the save runs, then another dialog
        press(tui, KeyEvent.ofChar('b'), KeyEvent.ofKey(KeyCode.ESCAPE), KeyEvent.ofChar('w'));
        while (!polls.isEmpty()) polls.removeFirst().run();
        tui.handleEvent(TickEvent.of(4), runner);

        assertTrue(Files.exists(ImageDef.userImagesDir().resolve("tpl-web.yaml")));
        assertEquals(Tui.PendingAction.NONE, tui.pendingAction());
        assertTrue(tui.statusMessage != null && tui.statusMessage.contains("isx build tpl-web"), tui.statusMessage);
    }

    @Test
    void escapeClosesTheReview() throws Exception {
        var tui = tui(false);
        press(tui, KeyEvent.ofChar('v'));
        assertTrue(screen(tui).contains("Nothing is waiting for review"), screen(tui));
        press(tui, KeyEvent.ofKey(KeyCode.ESCAPE));
        assertFalse(screen(tui).contains("Nothing is waiting for review"), screen(tui));
    }
}
