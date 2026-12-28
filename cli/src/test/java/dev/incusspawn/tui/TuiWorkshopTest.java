package dev.incusspawn.tui;

import dev.incusspawn.command.InstanceListing;
import dev.incusspawn.command.IsolatedHome;
import dev.incusspawn.command.WorkshopDesk;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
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

    /** A session id as the launcher makes them, which an instance's stamp must be. */
    private static final String SESSION = "0123abcd".repeat(4);

    private TuiRunner runner;
    private FakeIncusDaemon daemon;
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
        daemon = new FakeIncusDaemon()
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
        stageCreate("s1", name);
    }

    private void stageCreate(String session, String name) throws Exception {
        var config = new SpawnConfig();
        var live = ImageDef.loadTrusted(config.getSearchPaths(), ignored -> {});
        store.stageCreate(session, DefinitionKind.TEMPLATE, name,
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
    void theNewWorkshopKeyLendsTheTerminalToOneWithoutATemplate() throws Exception {
        var tui = tui(true);

        press(tui, KeyEvent.ofChar('N'));

        assertEquals(Tui.PendingAction.WORKSHOP, tui.pendingAction());
        assertNull(tui.pendingActionTarget().name());
    }

    /** Opens the review of the one proposal, saves it and draws what follows. */
    private String saveTheOnlyProposal(Tui tui) throws Exception {
        tui.handleEvent(TickEvent.of(1), runner);
        press(tui, KeyEvent.ofChar('v'));
        tui.handleEvent(TickEvent.of(2), runner);
        press(tui, KeyEvent.ofChar('s'));
        for (int i = 3; i < 6; i++) tui.handleEvent(TickEvent.of(i), runner);
        return screen(tui);
    }

    /** #3488: the last save asks, and Enter destroys the instance, then removes the session. */
    @Test
    void theLastSaveOffersToEndTheWorkshopAndEnterDestroysItsInstance() throws Exception {
        store.createSession(SESSION, ReadTier.METADATA, "workshop-0123abcd", "tpl-agent", null);
        stageCreate(SESSION, "tpl-web");
        var tui = tui(false);
        daemon.instance("workshop-0123abcd", "container", "Running",
                Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.WORKSHOP_SESSION, SESSION));
        var asked = saveTheOnlyProposal(tui);
        assertTrue(asked.contains("End the workshop and destroy workshop-0123abcd? (Y/n)"), asked);

        press(tui, KeyEvent.ofKey(KeyCode.ENTER));
        for (int i = 6; i < 10; i++) tui.handleEvent(TickEvent.of(i), runner);

        assertFalse(daemon.client().exists("workshop-0123abcd"));
        assertEquals(List.of("s1"), store.listSessions());
        assertTrue(screen(tui).contains("Workshop ended"), screen(tui));
    }

    /** An instance of the same name that holds another session is another workshop's: never destroyed. */
    @Test
    void anInstanceThatHoldsAnotherSessionIsLeftAlone() throws Exception {
        store.createSession(SESSION, ReadTier.METADATA, "workshop-0123abcd", "tpl-agent", null);
        stageCreate(SESSION, "tpl-web");
        var tui = tui(false);
        daemon.instance("workshop-0123abcd", "container", "Running",
                Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.WORKSHOP_SESSION, "f".repeat(32)));

        var screen = saveTheOnlyProposal(tui);

        assertFalse(screen.contains("End the workshop"), screen);
        assertTrue(daemon.client().exists("workshop-0123abcd"));
    }

    /** #3545: a raw copy of the workshop's instance carries its stamp too, and only the recorded id tells them apart. */
    @Test
    void aCopyThatTookTheInstancesNameIsNotDestroyed() throws Exception {
        store.createSession(SESSION, ReadTier.METADATA, "workshop-0123abcd", "tpl-agent", null);
        store.recordInstance(SESSION, "workshop-0123abcd", "uuid-own");
        stageCreate(SESSION, "tpl-web");
        var tui = tui(false);
        daemon.instance("workshop-0123abcd", "container", "Running", workshopWithId("uuid-own"));
        var asked = saveTheOnlyProposal(tui);
        assertTrue(asked.contains("End the workshop and destroy workshop-0123abcd? (Y/n)"), asked);
        daemon.instance("workshop-0123abcd", "container", "Running", workshopWithId("uuid-copy"));

        press(tui, KeyEvent.ofKey(KeyCode.ENTER));
        for (int i = 6; i < 10; i++) tui.handleEvent(TickEvent.of(i), runner);

        assertTrue(daemon.client().exists("workshop-0123abcd"));
        assertTrue(screen(tui).contains("isx did not destroy workshop-0123abcd"), screen(tui));
    }

    /** With a copy in the instance's place from the start, the end is not even asked about. */
    @Test
    void aCopyInTheInstancesPlaceIsNotOfferedForDestruction() throws Exception {
        store.createSession(SESSION, ReadTier.METADATA, "workshop-0123abcd", "tpl-agent", null);
        store.recordInstance(SESSION, "workshop-0123abcd", "uuid-own");
        stageCreate(SESSION, "tpl-web");
        var tui = tui(false);
        daemon.instance("workshop-0123abcd", "container", "Running", workshopWithId("uuid-copy"));

        var screen = saveTheOnlyProposal(tui);

        assertFalse(screen.contains("End the workshop"), screen);
        assertTrue(daemon.client().exists("workshop-0123abcd"));
    }

    /**
     * A rename keeps the instance's id, so the session is not ended as if the instance were gone. An
     * imported backup keeps it too and may be the only copy left, so Enter keeps it.
     */
    @Test
    void aRenamedInstanceIsOfferedForDestructionUnderItsNewName() throws Exception {
        store.createSession(SESSION, ReadTier.METADATA, "workshop-0123abcd", "tpl-agent", null);
        store.recordInstance(SESSION, "workshop-0123abcd", "uuid-own");
        stageCreate(SESSION, "tpl-web");
        var tui = tui(false);
        daemon.instance("myshop", "container", "Running", workshopWithId("uuid-own"));

        var asked = saveTheOnlyProposal(tui);
        assertTrue(asked.contains("End the workshop workshop-0123abcd and destroy myshop? (y/N)")
                && asked.contains("backup of it that you imported") && asked.contains("N/Enter Keep it"), asked);

        press(tui, KeyEvent.ofChar('y'));
        for (int i = 6; i < 10; i++) tui.handleEvent(TickEvent.of(i), runner);
        assertFalse(daemon.client().exists("myshop"));
        assertFalse(store.listSessions().contains(SESSION));
    }

    @Test
    void enterKeepsAnImportedBackupWhoseWorkshopIsGone() throws Exception {
        store.createSession(SESSION, ReadTier.METADATA, "workshop-0123abcd", "tpl-agent", null);
        store.recordInstance(SESSION, "workshop-0123abcd", "uuid-own");
        stageCreate(SESSION, "tpl-web");
        var tui = tui(false);
        daemon.instance("backup", "container", "Stopped", workshopWithId("uuid-own"));
        saveTheOnlyProposal(tui);

        press(tui, KeyEvent.ofKey(KeyCode.ENTER));
        for (int i = 6; i < 10; i++) tui.handleEvent(TickEvent.of(i), runner);

        assertTrue(daemon.client().exists("backup"));
        assertTrue(store.listSessions().contains(SESSION));
        assertTrue(screen(tui).contains("backup is kept"), screen(tui));
    }

    /** A backup has the same id, but the delete was reached: only the name destroyed says how it went. */
    @Test
    void aStepThatFailsAfterTheDeleteIsNotTakenForAKeptBackup() throws Exception {
        store.createSession(SESSION, ReadTier.METADATA, "workshop-0123abcd", "tpl-agent", null);
        store.recordInstance(SESSION, "workshop-0123abcd", "uuid-own");
        stageCreate(SESSION, "tpl-web");
        var tui = tui(false);
        daemon.instance("workshop-0123abcd", "container", "Running", workshopWithId("uuid-own"));
        daemon.instance("backup", "container", "Stopped", workshopWithId("uuid-own"));
        saveTheOnlyProposal(tui);
        // IsolatedHome puts the signal back
        dev.incusspawn.proxy.ProxyService.replaceAccountRefreshSignal(() -> {
            throw new IllegalStateException("no signal");
        });

        press(tui, KeyEvent.ofKey(KeyCode.ENTER));
        for (int i = 6; i < 12; i++) tui.handleEvent(TickEvent.of(i), runner);

        assertFalse(daemon.client().exists("workshop-0123abcd"));
        assertTrue(daemon.client().exists("backup"));
        assertFalse(store.listSessions().contains(SESSION));
        assertTrue(screen(tui).contains("workshop-0123abcd is destroyed"), screen(tui));
    }

    /** Renamed while the question waited: the yes named the old name, so nothing goes, the session included. */
    @Test
    void anInstanceRenamedAfterTheQuestionIsKeptWithItsSession() throws Exception {
        store.createSession(SESSION, ReadTier.METADATA, "workshop-0123abcd", "tpl-agent", null);
        store.recordInstance(SESSION, "workshop-0123abcd", "uuid-own");
        stageCreate(SESSION, "tpl-web");
        var tui = tui(false);
        daemon.instance("workshop-0123abcd", "container", "Running", workshopWithId("uuid-own"));
        saveTheOnlyProposal(tui);
        daemon.client().rename("workshop-0123abcd", "myshop");

        press(tui, KeyEvent.ofKey(KeyCode.ENTER));
        for (int i = 6; i < 10; i++) tui.handleEvent(TickEvent.of(i), runner);

        assertTrue(screen(tui).contains("it is now named myshop"), screen(tui));
        assertTrue(screen(tui).contains("isx workshop --resume myshop"), screen(tui));
        assertTrue(daemon.client().exists("myshop"));
        assertTrue(store.listSessions().contains(SESSION));
    }

    /** Renamed between the last check and the delete, which then finds nothing: the workshop runs on, so its session stays. */
    @Test
    void anInstanceRenamedJustBeforeTheDeleteIsKeptWithItsSession() throws Exception {
        store.createSession(SESSION, ReadTier.METADATA, "workshop-0123abcd", "tpl-agent", null);
        store.recordInstance(SESSION, "workshop-0123abcd", "uuid-own");
        stageCreate(SESSION, "tpl-web");
        var tui = tui(false);
        daemon.instance("workshop-0123abcd", "container", "Stopped", workshopWithId("uuid-own"));
        saveTheOnlyProposal(tui);
        // Once marked as being deleted, the check reads it, then the delete does
        daemon.onWriteContaining(Metadata.OP_DELETING, () -> daemon.writeAfterRead("workshop-0123abcd",
                () -> { }, () -> daemon.client().rename("workshop-0123abcd", "myshop")));

        press(tui, KeyEvent.ofKey(KeyCode.ENTER));
        for (int i = 6; i < 12; i++) tui.handleEvent(TickEvent.of(i), runner);

        assertTrue(daemon.requests().contains("DELETE /1.0/instances/workshop-0123abcd"), daemon.requests().toString());
        assertTrue(daemon.client().exists("myshop"));
        assertTrue(store.listSessions().contains(SESSION));
        assertTrue(screen(tui).contains("isx workshop --resume myshop"), screen(tui));
    }

    /** An imported export keeps the original's id: with neither under the recorded name, isx never picks one to destroy. */
    @Test
    void aRenamedInstanceWithAnImportedBackupIsNeverGuessedAt() throws Exception {
        store.createSession(SESSION, ReadTier.METADATA, "workshop-0123abcd", "tpl-agent", null);
        store.recordInstance(SESSION, "workshop-0123abcd", "uuid-own");
        stageCreate(SESSION, "tpl-web");
        var tui = tui(false);
        daemon.instance("backup", "container", "Stopped", workshopWithId("uuid-own"));
        daemon.instance("myshop", "container", "Running", workshopWithId("uuid-own"));

        var asked = saveTheOnlyProposal(tui);
        assertFalse(asked.contains("destroy backup") || asked.contains("destroy myshop"), asked);
        press(tui, KeyEvent.ofKey(KeyCode.ENTER));
        for (int i = 6; i < 10; i++) tui.handleEvent(TickEvent.of(i), runner);

        assertTrue(screen(tui).contains("several instances may be this workshop's"), screen(tui));
        assertTrue(daemon.client().exists("backup") && daemon.client().exists("myshop"));
        assertTrue(store.listSessions().contains(SESSION));
    }

    private static Map<String, String> workshopWithId(String id) {
        return Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.WORKSHOP_SESSION, SESSION,
                IncusClient.ShellPrep.INSTANCE_ID, id);
    }

    /** Nothing is destroyed on a guess: with its stamp unread, the instance may be another workshop's. */
    @Test
    void anInstanceWhoseSessionCannotBeReadIsNotDestroyed() throws Exception {
        store.createSession(SESSION, ReadTier.METADATA, "workshop-0123abcd", "tpl-agent", null);
        stageCreate(SESSION, "tpl-web");
        var tui = tui(false);
        daemon.instance("workshop-0123abcd", "container", "Running",
                Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.WORKSHOP_SESSION, SESSION));
        saveTheOnlyProposal(tui);
        daemon.failInstanceReads(500);

        press(tui, KeyEvent.ofKey(KeyCode.ENTER));
        for (int i = 6; i < 10; i++) tui.handleEvent(TickEvent.of(i), runner);

        daemon.failInstanceReads(0);
        assertTrue(screen(tui).contains("Incus could not say"), screen(tui));
        assertTrue(daemon.client().exists("workshop-0123abcd"));
        assertTrue(store.listSessions().contains(SESSION));
    }

    /** The refusals before the background destroy have no status line of their own once the dialog is gone. */
    @Test
    void anEndThatFailsAfterTheDialogClosedIsSaidOnTheStatusLine() throws Exception {
        store.createSession(SESSION, ReadTier.METADATA, "workshop-0123abcd", "tpl-agent", null);
        stageCreate(SESSION, "tpl-web");
        var tui = tui(false);
        daemon.instance("workshop-0123abcd", "container", "Running",
                Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.WORKSHOP_SESSION, SESSION));
        saveTheOnlyProposal(tui);
        daemon.failInstanceReads(500);

        press(tui, KeyEvent.ofKey(KeyCode.ENTER), KeyEvent.ofKey(KeyCode.ESCAPE));
        tui.handleEvent(TickEvent.of(6), runner);
        daemon.failInstanceReads(0);
        tui.handleEvent(TickEvent.of(7), runner);

        assertTrue(screen(tui).contains("workshop-0123abcd was not destroyed"), screen(tui));
        assertTrue(daemon.client().exists("workshop-0123abcd"));
    }

    /** An Error while the end is checked is said, and leaves neither the dialog nor the instance busy (#3663). */
    @Test
    void anEndThatDiesWithAnErrorLeavesTheInstanceFree() throws Exception {
        store.createSession(SESSION, ReadTier.METADATA, "workshop-0123abcd", "tpl-agent", null);
        stageCreate(SESSION, "tpl-web");
        var tui = tui(false);
        daemon.instance("workshop-0123abcd", "container", "Running",
                Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.WORKSHOP_SESSION, SESSION));
        saveTheOnlyProposal(tui);
        tui.workshopWorker = polls::add;
        press(tui, KeyEvent.ofKey(KeyCode.ENTER));
        tui.incus = new IncusClient() {
            @Override public io.hyperfoil.tools.jjq.value.JqValue instanceMetadataOrThrow(String name) {
                throw new StackOverflowError("test");
            }
        };

        while (!polls.isEmpty()) polls.removeFirst().run();
        tui.handleEvent(TickEvent.of(6), runner);
        while (!polls.isEmpty()) polls.removeFirst().run();
        tui.handleEvent(TickEvent.of(7), runner);

        assertFalse(tui.destroysChecking.contains("workshop-0123abcd"));
        assertTrue(screen(tui).contains("StackOverflowError"), screen(tui));
    }

    /** F2 on an instance whose agreed destroy is still being checked would start a shell only to lose it. */
    @Test
    void anInstanceWhoseEndIsBeingCheckedIsBusy() throws Exception {
        store.createSession(SESSION, ReadTier.METADATA, "workshop-0123abcd", "tpl-agent", null);
        stageCreate(SESSION, "tpl-web");
        var tui = tui(false);
        daemon.instance("workshop-0123abcd", "container", "Running",
                Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.WORKSHOP_SESSION, SESSION));
        saveTheOnlyProposal(tui);
        tui.workshopWorker = polls::add;

        press(tui, KeyEvent.ofKey(KeyCode.ENTER));
        assertTrue(tui.destroysChecking.contains("workshop-0123abcd"));

        daemon.failInstanceReads(500);
        while (!polls.isEmpty()) polls.removeFirst().run();
        tui.handleEvent(TickEvent.of(6), runner);
        assertFalse(tui.destroysChecking.contains("workshop-0123abcd"), "a refused end leaves the instance free");
    }

    /** A proposal staged once the end began, before the delete, still has its agent. */
    @Test
    void aProposalStagedJustBeforeTheDeleteKeepsTheInstance() throws Exception {
        store.createSession(SESSION, ReadTier.METADATA, "workshop-0123abcd", "tpl-agent", null);
        stageCreate(SESSION, "tpl-web");
        var tui = tui(false);
        daemon.instance("workshop-0123abcd", "container", "Running",
                Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.WORKSHOP_SESSION, SESSION));
        saveTheOnlyProposal(tui);
        daemon.writeAfterRead("workshop-0123abcd", () -> {
            try {
                stageCreate(SESSION, "tpl-two");
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });

        press(tui, KeyEvent.ofKey(KeyCode.ENTER));
        for (int i = 6; i < 10; i++) tui.handleEvent(TickEvent.of(i), runner);

        assertTrue(daemon.client().exists("workshop-0123abcd"));
        assertEquals(1, store.loadRequired(SESSION).stagedEntries().size());
    }

    /** The background destroy says why it failed, and so does the closed dialog's end: one message is enough. */
    @Test
    void aDestroyThatFailsAfterTheDialogClosedTakesOneKey() throws Exception {
        store.createSession(SESSION, ReadTier.METADATA, "workshop-0123abcd", "tpl-agent", null);
        stageCreate(SESSION, "tpl-web");
        var tui = tui(false);
        daemon.instance("workshop-0123abcd", "container", "Running",
                Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.WORKSHOP_SESSION, SESSION));
        saveTheOnlyProposal(tui);
        daemon.writeAfterRead("workshop-0123abcd", () -> {
            try {
                stageCreate(SESSION, "tpl-two");
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });

        press(tui, KeyEvent.ofKey(KeyCode.ENTER), KeyEvent.ofKey(KeyCode.ESCAPE));
        for (int i = 6; i < 10; i++) {
            tui.handleEvent(TickEvent.of(i), runner);
            screen(tui);
        }

        assertTrue(tui.statusMessage().startsWith("workshop-0123abcd was not destroyed: "), tui.statusMessage());
        tui.statusLine.release();
        assertNull(tui.statusMessage());
    }

    /** Another terminal may end the workshop first: an instance that took its name stays, and the session goes. */
    @Test
    void anInstanceThatTookTheNameAfterTheFirstCheckIsNotDestroyed() throws Exception {
        store.createSession(SESSION, ReadTier.METADATA, "workshop-0123abcd", "tpl-agent", null);
        stageCreate(SESSION, "tpl-web");
        var tui = tui(false);
        daemon.instance("workshop-0123abcd", "container", "Running",
                Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.WORKSHOP_SESSION, SESSION));
        saveTheOnlyProposal(tui);
        // Right after the end's own check of the stamp, the name is another instance's
        daemon.writeAfterRead("workshop-0123abcd", () -> daemon.instance("workshop-0123abcd",
                "container", "Running", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE)));

        press(tui, KeyEvent.ofKey(KeyCode.ENTER));
        for (int i = 6; i < 10; i++) tui.handleEvent(TickEvent.of(i), runner);

        assertTrue(daemon.client().exists("workshop-0123abcd"));
        assertEquals(List.of("s1"), store.listSessions());
        var screen = screen(tui);
        assertTrue(screen.contains("Workshop ended") && screen.contains("isx did not destroy workshop-0123abcd"), screen);
        assertFalse(screen.contains("is kept") || screen.contains("is destroyed"), screen);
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

    /** #3478: a workshop whose terminal closed runs on, so the header says so and the dialog says how to go back. */
    @Test
    void aWorkshopNoTerminalHasOpenIsCountedAsKeptAndTheDialogSaysHowToReturn() throws Exception {
        store.createSession(SESSION, ReadTier.METADATA, "workshop-0123abcd", "tpl-agent", null);
        var tui = tui(false);
        daemon.instance("workshop-0123abcd", "container", "Running",
                Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.WORKSHOP_SESSION, SESSION));
        tui.allEntries = InstanceListing.collectEntries(daemon.client().listJson());

        try (var open = store.open(SESSION)) {
            assertEquals("", workshopHeader(tui, 1), "its agent is open in a terminal");
        }
        // s1 has no instance and nothing waiting, so it is not counted
        assertTrue(workshopHeader(tui, 3).contains("Workshop: 1 kept (v)"), screen(tui));

        press(tui, KeyEvent.ofChar('v'));
        tui.handleEvent(TickEvent.of(5), runner);
        var dialog = screen(tui);
        assertTrue(dialog.contains("isx workshop --resume workshop-0123abcd")
                && dialog.contains("isx workshop review --discard 0123abcd"), dialog);
    }

    /** A raw copy carries the session's stamp, but 'isx workshop --resume' never goes back to one. */
    @Test
    void aCopyLeftWithoutItsWorkshopIsNotCountedAsKept() throws Exception {
        store.createSession(SESSION, ReadTier.METADATA, "workshop-0123abcd", "tpl-agent", null);
        store.recordInstance(SESSION, "workshop-0123abcd", "id-own");
        var tui = tui(false);
        daemon.instance("backup", "container", "Stopped",
                Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.WORKSHOP_SESSION, SESSION, "volatile.uuid", "id-copy"));
        tui.allEntries = InstanceListing.collectEntries(daemon.client().listJson());
        assertEquals("", workshopHeader(tui, 1));

        daemon.instance("workshop-0123abcd", "container", "Running",
                Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.WORKSHOP_SESSION, SESSION, "volatile.uuid", "id-own"));
        tui.allEntries = InstanceListing.collectEntries(daemon.client().listJson());
        assertTrue(workshopHeader(tui, 3).contains("Workshop: 1 kept (v)"), screen(tui));
    }

    /** An agent waiting on an answer never sits behind an idle workshop, which Esc still leads to. */
    @Test
    void theOnlySessionWithWorkOpensAtOnceWhateverElseIsKept() throws Exception {
        // Its id sorts before s1
        store.createSession(SESSION, ReadTier.METADATA, "workshop-0123abcd", "tpl-agent", null);
        store.recordPendingRead("s1", new PendingReadRequest(DefinitionKind.TEMPLATE, "tpl-one", "user",
                null, "", Instant.now()));
        var tui = tui(false);
        daemon.instance("workshop-0123abcd", "container", "Running", workshopWithId("id-own"));
        tui.allEntries = InstanceListing.collectEntries(daemon.client().listJson());
        assertTrue(workshopHeader(tui, 1).contains("1 read request, 1 kept"), screen(tui));

        press(tui, KeyEvent.ofChar('v'));
        tui.handleEvent(TickEvent.of(3), runner);
        var opened = screen(tui);
        assertTrue(opened.contains("Workshop workshop-s1") && opened.contains("Read request"), opened);

        press(tui, KeyEvent.ofKey(KeyCode.ESCAPE));
        var list = screen(tui);
        assertTrue(list.indexOf("workshop-s1: 1 read request") < list.indexOf("workshop-0123abcd: kept")
                && list.contains("workshop-s1: 1 read request"), list);
    }

    /** The instances table and isx workshop list show the new name, so the dialog does too. */
    @Test
    void aRenamedKeptWorkshopIsShownUnderItsNewName() throws Exception {
        store.createSession(SESSION, ReadTier.METADATA, "workshop-0123abcd", "tpl-agent", null);
        store.recordInstance(SESSION, "workshop-0123abcd", "id-own");
        var tui = tui(false);
        daemon.instance("myshop", "container", "Running", workshopWithId("id-own"));
        tui.allEntries = InstanceListing.collectEntries(daemon.client().listJson());
        workshopHeader(tui, 1);

        press(tui, KeyEvent.ofChar('v'));
        tui.handleEvent(TickEvent.of(3), runner);

        var dialog = screen(tui);
        assertTrue(dialog.contains("myshop is kept") && dialog.contains("isx workshop --resume myshop"), dialog);
    }

    /** The header line once a new poll has landed, or "" when it says nothing of a workshop. */
    private String workshopHeader(Tui tui, int tick) throws Exception {
        tui.workshopPolledAt = Long.MIN_VALUE / 2;
        tui.handleEvent(TickEvent.of(tick), runner);
        tui.handleEvent(TickEvent.of(tick + 1), runner);
        var header = screen(tui).lines().findFirst().orElse("");
        return header.contains("Workshop:") ? header : "";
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
        assertNull(MainScreen.workshopBadge(WorkshopDesk.Summary.EMPTY, true));
        var proposals = new WorkshopDesk.Summary(List.of(new WorkshopDesk.Waiting("s1", "w", Instant.EPOCH, 2, 0, false)), List.of());
        assertEquals("  Workshop: 2 proposals (v)", MainScreen.workshopBadge(proposals, true));
        var kept = new WorkshopDesk.Summary(List.of(new WorkshopDesk.Waiting("s1", "w", Instant.EPOCH, 1, 0, true)), List.of());
        assertEquals("  Workshop: 1 proposal, 1 kept (v)", MainScreen.workshopBadge(kept, true));
        // A header too narrow for both still says what waits
        assertEquals("  Workshop: 1 proposal (v)", MainScreen.workshopBadge(kept, false));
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
        assertTrue(screen.contains("Workshop workshop-s1") && screen.contains("NEW tpl-web"), screen);

        press(tui, KeyEvent.ofChar('b'));
        tui.handleEvent(TickEvent.of(3), runner);

        assertTrue(Files.exists(ImageDef.userImagesDir().resolve("tpl-web.yaml")));
        assertEquals(Tui.PendingAction.BUILD_TEMPLATE, tui.pendingAction());
        assertArrayEquals(new String[] {"tpl-web"}, tui.pendingBuildArgs());
    }

    /** The wake itself lends the terminal: a key before a later tick could put another action in the build's place. */
    @Test
    void aSaveAndBuildTakesTheTerminalAsSoonAsTheSaveLands() throws Exception {
        stageCreate("tpl-web");
        var tui = tui(false);
        tui.handleEvent(TickEvent.of(1), runner);
        press(tui, KeyEvent.ofChar('v'));
        tui.handleEvent(TickEvent.of(2), runner);
        press(tui, KeyEvent.ofChar('b'));
        assertTrue(runner.isRunning());

        tui.handleEvent(Tui.Wake.LANDED, runner);

        assertFalse(runner.isRunning(), "the build has the terminal");
        assertEquals(Tui.PendingAction.BUILD_TEMPLATE, tui.pendingAction());
        assertArrayEquals(new String[] {"tpl-web"}, tui.pendingBuildArgs());
    }

    /** A branch's build waiting for the proxy, ready in the same tick: it would be taken for the workshop's. */
    @Test
    void aBuildWaitingForTheProxyDoesNotReplaceTheWorkshopsBuild() throws Exception {
        stageCreate("tpl-web");
        var tui = tui(false);
        tui.handleEvent(TickEvent.of(1), runner);
        press(tui, KeyEvent.ofChar('v'));
        tui.handleEvent(TickEvent.of(2), runner);
        press(tui, KeyEvent.ofChar('b'));
        tui.deferredBuildForBranch = true;
        tui.proxyRestartStatus = dev.incusspawn.proxy.ProxyHealthCheck.ProxyStatus.RUNNING;

        tui.handleEvent(TickEvent.of(3), runner);

        assertEquals(Tui.PendingAction.BUILD_TEMPLATE, tui.pendingAction());
        assertArrayEquals(new String[] {"tpl-web"}, tui.pendingBuildArgs());
    }

    /** After the workshop's build the dialog asks about its end: the branch's build waits until it closes. */
    @Test
    void aBuildWaitingForTheProxyWaitsForTheWorkshopDialogToClose() throws Exception {
        stageCreate("tpl-web");
        var tui = tui(false);
        tui.handleEvent(TickEvent.of(1), runner);
        press(tui, KeyEvent.ofChar('v'));
        tui.deferredBuildForBranch = true;
        tui.proxyRestartStatus = dev.incusspawn.proxy.ProxyHealthCheck.ProxyStatus.RUNNING;

        tui.handleEvent(TickEvent.of(2), runner);
        assertEquals(Tui.PendingAction.NONE, tui.pendingAction());

        press(tui, KeyEvent.ofKey(KeyCode.ESCAPE));
        tui.handleEvent(TickEvent.of(3), runner);
        assertEquals(Tui.PendingAction.BUILD_THEN_BRANCH, tui.pendingAction());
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
        assertTrue(tui.statusMessage() != null && tui.statusMessage().contains("isx build tpl-web"), tui.statusMessage());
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
