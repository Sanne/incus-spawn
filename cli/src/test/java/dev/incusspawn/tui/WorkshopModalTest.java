package dev.incusspawn.tui;

import dev.incusspawn.command.IsolatedHome;
import dev.incusspawn.command.WorkshopDesk;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.workshop.DestinationPolicy;
import dev.incusspawn.workshop.StagingStore;
import dev.incusspawn.workshop.WorkshopManifest.DefinitionKind;
import dev.incusspawn.workshop.WorkshopManifest.PendingReadRequest;
import dev.incusspawn.workshop.WorkshopManifest.ReadTier;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The TUI's workshop dialog (#3340) over a real staging store and the isolated home's templates:
 * the read requests answered one at a time, the files shown with their diffs, reach and findings,
 * and what save, save-and-build and discard leave in the store, the files and the TUI.
 */
@ExtendWith(IsolatedHome.class)
class WorkshopModalTest {

    private static final TuiTheme THEME = TuiTheme.dark();

    @TempDir
    Path tmp;

    StagingStore store;
    Path userImages;
    /** The work the dialog handed off, run when a test says, as the TUI's worker would run it. */
    final List<Runnable> held = new ArrayList<>();
    boolean holdWork;
    int definitionsChanged;
    final List<List<String>> builds = new ArrayList<>();
    final List<List<String>> notBuilt = new ArrayList<>();
    WorkshopModal.AfterSave afterBuild;
    boolean instanceGone;
    /** Runs as Incus is asked about the instance, or null. */
    Runnable whenAsked;
    /** What the end of a workshop fails with, or null. */
    String endFails;
    boolean sessionKept;
    final List<String> endFailures = new ArrayList<>();
    final List<String> endings = new ArrayList<>();
    WorkshopModal modal;

    private boolean held(String instance) {
        if (whenAsked != null) whenAsked.run();
        return !instanceGone && "workshop-s1".equals(instance);
    }

    @BeforeEach
    void setUp() throws IOException {
        store = new StagingStore(tmp.resolve("staging"));
        userImages = ImageDef.userImagesDir();
        Files.createDirectories(userImages);
        store.createSession("s1", ReadTier.METADATA, "workshop-s1", "tpl-agent", null);
        modal = modalOver(new WorkshopDesk(store));
    }

    private WorkshopModal modalOver(WorkshopDesk desk) {
        return new WorkshopModal(new ModalRenderer(THEME), THEME, desk, new WorkshopModal.Host() {
            @Override public void work(Runnable task) {
                if (holdWork) held.add(task);
                else task.run();
            }
            @Override public void onUi(Runnable task) {
                task.run();
            }
            @Override public void definitionsChanged() {
                definitionsChanged++;
            }
            @Override public void build(List<String> templates, WorkshopModal.AfterSave after) {
                builds.add(List.copyOf(templates));
                afterBuild = after;
            }
            @Override public String instanceNow(String instance, String id, String recordedId) {
                return held(instance) ? instance : null;
            }
            @Override public void endWorkshop(String instance, String id, String recordedId, java.util.function.Consumer<WorkshopModal.End> done) {
                endings.add(instance + " " + id);
                Runnable ends = () -> done.accept(new WorkshopModal.End(endFails, null, endFails == null, sessionKept));
                if (holdWork) held.add(ends);
                else ends.run();
            }
            @Override public void endFailed(String instance, String why) {
                endFailures.add(instance + ": " + why);
            }
            @Override public void buildNotStarted(List<String> templates) {
                notBuilt.add(List.copyOf(templates));
            }
        });
    }

    // ── fixtures ─────────────────────────────────────────────────────────────

    private Map<String, ImageDef> live() {
        return ImageDef.loadTrusted(new SpawnConfig().getSearchPaths(), ignored -> {});
    }

    private DestinationPolicy policy() {
        return DestinationPolicy.of(new SpawnConfig());
    }

    private void stageCreate(String session, String name, String yaml, String summary) throws IOException {
        store.stageCreate(session, DefinitionKind.TEMPLATE, name,
                policy().resolveCreate(DefinitionKind.TEMPLATE, name, null, live()), yaml, summary);
    }

    private void stageEdit(String name, String yaml, String summary) throws IOException {
        store.stageEdit("s1", DefinitionKind.TEMPLATE, name,
                policy().resolveEdit(DefinitionKind.TEMPLATE, name, live()), yaml, summary);
    }

    private void request(String name, String reason) throws IOException {
        store.recordPendingRead("s1", new PendingReadRequest(DefinitionKind.TEMPLATE, name, "user",
                userImages.resolve(name + ".yaml").toString(), reason, Instant.now()));
    }

    private void open() {
        modal.open(WorkshopDesk.waiting(store, List.of()));
    }

    private void press(KeyEvent... keys) {
        for (var key : keys) assertTrue(modal.handleKey(key), "the key closed the dialog: " + key);
    }

    private String screen(int width, int height) {
        return TuiSnapshot.toText(TuiSnapshot.render(width, height, f -> modal.render(f, f.area())));
    }

    // ── read requests ────────────────────────────────────────────────────────

    @Test
    void aReadRequestIsAskedBeforeTheFilesAreSaved() throws Exception {
        request("tpl-one", "I need its packages");
        request("tpl-two", "");
        stageCreate("s1", "tpl-web", "name: tpl-web\nparent: tpl-minimal\ndescription: A web stack\n", "A template for the web app");
        open();

        TuiSnapshot.assertMatches("workshop-read-request-80x24",
                TuiSnapshot.render(80, 24, f -> modal.render(f, f.area())));
        // While a read request is asked, s saves nothing
        press(KeyEvent.ofChar('s'));
        assertFalse(Files.exists(userImages.resolve("tpl-web.yaml")));
    }

    @Test
    void eachReadAnswerIsRecordedInTheSession() throws Exception {
        request("tpl-one", "");
        request("tpl-two", "");
        request("tpl-three", "");
        open();

        press(KeyEvent.ofChar('a'), KeyEvent.ofChar('d'), KeyEvent.ofChar('l'));

        var manifest = store.loadRequired("s1");
        assertEquals(List.of("tpl-one"), manifest.readAllowlist().stream().map(r -> r.name()).toList());
        assertEquals(List.of("tpl-three"), manifest.pendingReadRequests().stream().map(r -> r.name()).toList());
        assertEquals(ReadTier.METADATA, manifest.readTier());
        assertTrue(screen(80, 24).contains("The read requests wait for later"), screen(80, 24));
    }

    @Test
    void allowingEveryFileRaisesTheTierAndAnswersEveryRequest() throws Exception {
        request("tpl-one", "");
        request("tpl-two", "");
        open();

        press(KeyEvent.ofChar('A'));

        var manifest = store.loadRequired("s1");
        assertEquals(ReadTier.FULL, manifest.readTier());
        assertTrue(manifest.pendingReadRequests().isEmpty());
        assertEquals(List.of("tpl-one"), manifest.readAllowlist().stream().map(r -> r.name()).toList());
        assertTrue(screen(80, 24).contains("The agent may read every template and tool file"), screen(80, 24));
    }

    @Test
    void aReadRequestThatArrivesWhileTheDialogIsOpenIsShownOnTheNextPoll() throws Exception {
        stageCreate("s1", "tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");
        open();
        assertFalse(screen(80, 24).contains("Read request"));

        request("tpl-one", "I need it now");
        modal.update(WorkshopDesk.waiting(store, List.of()));

        var screen = screen(80, 24);
        assertTrue(screen.contains("Read request") && screen.contains("I need it now"), screen);
    }

    // ── files ────────────────────────────────────────────────────────────────

    @Test
    void anEditShowsItsDiffAndTheReachItAdds() throws Exception {
        Files.writeString(userImages.resolve("tpl-api.yaml"),
                "name: tpl-api\nparent: tpl-minimal\ngui: true\npackages:\n  - git\n  - maven\n");
        stageEdit("tpl-api", "name: tpl-api\nparent: tpl-minimal\ngui: true\npackages:\n  - git\naccounts:\n  github: work\n",
                "Use the work account");
        open();

        TuiSnapshot.assertMatches("workshop-edit-100x40",
                TuiSnapshot.render(100, 40, f -> modal.render(f, f.area())));
    }

    @Test
    void saveWritesTheFilesAndReadsTheTemplatesAgainWithoutBuilding() throws Exception {
        stageCreate("s1", "tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");
        open();

        press(KeyEvent.ofChar('s'));

        assertTrue(Files.exists(userImages.resolve("tpl-web.yaml")));
        assertTrue(store.loadRequired("s1").stagedEntries().isEmpty());
        assertEquals(1, definitionsChanged);
        assertEquals(List.of(), builds);
        TuiSnapshot.assertMatches("workshop-end-80x24", TuiSnapshot.render(80, 24, f -> modal.render(f, f.area())));
    }

    // ── the end of the workshop (#3488) ──────────────────────────────────────

    private void saveTheOnlyProposal() throws IOException {
        stageCreate("s1", "tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");
        open();
        press(KeyEvent.ofChar('s'));
    }

    @Test
    void enterEndsTheWorkshopOnceTheQuestionWasDrawnAndTheNextStepsStay() throws Exception {
        saveTheOnlyProposal();

        press(KeyEvent.ofKey(KeyCode.ENTER));
        assertEquals(List.of(), endings, "an Enter typed before the question was drawn answers nothing");
        screen(80, 24);
        press(KeyEvent.ofKey(KeyCode.ENTER));

        assertEquals(List.of("workshop-s1 s1"), endings);
        TuiSnapshot.assertMatches("workshop-ended-80x24", TuiSnapshot.render(80, 24, f -> modal.render(f, f.area())));
    }

    @Test
    void aNoKeepsTheInstanceAndSaysHowToReturnToItAndEndIt() throws Exception {
        saveTheOnlyProposal();
        screen(80, 24);

        press(KeyEvent.ofChar('n'));

        assertEquals(List.of(), endings);
        TuiSnapshot.assertMatches("workshop-kept-80x24", TuiSnapshot.render(80, 24, f -> modal.render(f, f.area())));
    }

    @Test
    void anInstanceThatWasNotDestroyedIsSaidToBeKept() throws Exception {
        saveTheOnlyProposal();
        screen(80, 24);
        endFails = "it is in use";

        press(KeyEvent.ofChar('y'));

        var screen = screen(80, 24);
        assertTrue(screen.contains("workshop-s1 was not destroyed: it is in use")
                && screen.contains("workshop-s1 is kept"), screen);
    }

    /** A build refused has built nothing, so the workshop goes on, as in the terminal review. */
    @Test
    void aSaveAndBuildWhoseBuildWasRefusedShowsTheNextStepsAndDoesNotAskToEnd() throws Exception {
        modal = modalOver(dev.incusspawn.command.ShadowedWorkshopDesk.of(store, tmp.resolve("project"), "tpl-web"));
        stageCreate("s1", "tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");
        open();

        press(KeyEvent.ofChar('b'));

        var screen = screen(100, 40);
        assertTrue(screen.contains("they were not built") && screen.contains("isx branch web-1 --from tpl-web"), screen);
        assertFalse(screen.contains("End the workshop"), screen);
        assertTrue(screen.contains("workshop-s1 is kept") && screen.contains("isx workshop --resume workshop-s1")
                && screen.contains("isx workshop review --discard s1"), screen);
        press(KeyEvent.ofKey(KeyCode.ENTER));
        assertEquals(List.of(), endings);
        assertEquals(List.of(), builds);
    }

    /** The person agreed to a destroy: one that fails after they closed the dialog is still said. */
    @Test
    void anEndThatFailsAfterTheDialogClosedIsHandedToTheStatusLine() throws Exception {
        saveTheOnlyProposal();
        screen(80, 24);
        endFails = "it is in use";
        holdWork = true;

        press(KeyEvent.ofKey(KeyCode.ENTER));
        assertFalse(modal.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE)));
        held.removeFirst().run();

        assertEquals(List.of("workshop-s1: it is in use"), endFailures);
    }

    @Test
    void aSessionKeptByTheEndIsNamed() throws Exception {
        saveTheOnlyProposal();
        screen(80, 24);
        sessionKept = true;

        press(KeyEvent.ofKey(KeyCode.ENTER));

        var screen = screen(80, 24);
        assertTrue(screen.contains("isx workshop review s1") && !screen.contains("Workshop ended"), screen);
    }

    /** On a short terminal Enter answers only once the lines saying what goes were scrolled through. */
    @Test
    void enterEndsNothingBeforeEveryLineOfWhatItDestroysWasDrawn() throws Exception {
        saveTheOnlyProposal();
        var cut = screen(80, 9);
        assertTrue(cut.contains("End the workshop") && !cut.contains("End and destroy"), cut);
        press(KeyEvent.ofKey(KeyCode.ENTER), KeyEvent.ofKey(KeyCode.END));
        screen(80, 9);
        press(KeyEvent.ofKey(KeyCode.ENTER), KeyEvent.ofKey(KeyCode.HOME));
        assertEquals(List.of(), endings);

        for (int i = 0; i < 8; i++) {
            screen(80, 9);
            press(KeyEvent.ofKey(KeyCode.DOWN));
        }
        press(KeyEvent.ofKey(KeyCode.ENTER));

        assertEquals(List.of("workshop-s1 s1"), endings);
    }

    /** A page or a jump past lines not drawn yet left the reader at the end, where the hinted ↓ did nothing. */
    @Test
    void aJumpDownAShortTerminalStillReachesTheAnswer() throws Exception {
        saveTheOnlyProposal();
        screen(80, 9);

        for (int i = 0; i < 8; i++) {
            press(KeyEvent.ofKey(i % 2 == 0 ? KeyCode.END : KeyCode.PAGE_DOWN));
            screen(80, 9);
        }

        assertTrue(screen(80, 9).contains("End and destroy"), screen(80, 9));
        press(KeyEvent.ofKey(KeyCode.ENTER));
        assertEquals(List.of("workshop-s1 s1"), endings);
    }

    @Test
    void theEndIsNotAskedWhileAReadRequestWaits() throws Exception {
        request("tpl-one", "");
        stageCreate("s1", "tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");
        open();

        press(KeyEvent.ofChar('l'), KeyEvent.ofChar('s'));

        assertTrue(Files.exists(userImages.resolve("tpl-web.yaml")));
        assertFalse(screen(80, 24).contains("End the workshop"), screen(80, 24));
    }

    @Test
    void aProposalStagedWhileTheEndIsAskedTakesTheQuestionBack() throws Exception {
        saveTheOnlyProposal();
        assertTrue(screen(80, 24).contains("End the workshop"));

        stageCreate("s1", "tpl-two", "name: tpl-two\nparent: tpl-minimal\n", "");
        modal.update(WorkshopDesk.waiting(store, List.of()));

        var screen = screen(80, 24);
        assertTrue(screen.contains("NEW tpl-two") && !screen.contains("End the workshop"), screen);
        press(KeyEvent.ofKey(KeyCode.ENTER));
        assertEquals(List.of(), endings);
    }

    @Test
    void aWorkshopWhoseInstanceIsGoneEndsWithoutAQuestion() throws Exception {
        instanceGone = true;
        saveTheOnlyProposal();

        var screen = screen(80, 24);
        assertTrue(screen.contains("no longer exists") && screen.contains("isx build tpl-web")
                && !screen.contains("End the workshop"), screen);
        assertEquals(List.of(), store.listSessions());
    }

    /** Staged after the session was read, just before its instance went: the session stays and shows it. */
    @Test
    void aProposalStagedJustBeforeTheInstanceWentIsShownRatherThanCalledEnded() throws Exception {
        instanceGone = true;
        whenAsked = () -> {
            try {
                stageCreate("s1", "tpl-two", "name: tpl-two\nparent: tpl-minimal\n", "");
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };

        saveTheOnlyProposal();

        var screen = screen(80, 24);
        assertTrue(screen.contains("NEW tpl-two") && !screen.contains("has ended"), screen);
        assertEquals(List.of("s1"), store.listSessions());
    }

    @Test
    void aBuildThatSucceededIsFollowedByTheQuestionWithTheBranchAlone() throws Exception {
        stageCreate("s1", "tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");
        open();
        press(KeyEvent.ofChar('b'));
        assertEquals(List.of(List.of("tpl-web")), builds);

        modal.openAfterBuild(WorkshopDesk.waiting(store, List.of()), afterBuild);

        var screen = screen(80, 24);
        assertTrue(screen.contains("Built tpl-web") && screen.contains("End the workshop and destroy workshop-s1? (Y/n)")
                && screen.contains("isx branch web-1 --from tpl-web") && !screen.contains("isx build"), screen);
    }

    /** The launcher in the other terminal may end the workshop while the build runs. */
    @Test
    void aWorkshopEndedDuringTheBuildShowsTheNextStepsAndNoError() throws Exception {
        stageCreate("s1", "tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");
        open();
        press(KeyEvent.ofChar('b'));
        store.discardSession("s1");

        modal.openAfterBuild(WorkshopDesk.waiting(store, List.of()), afterBuild);

        var screen = screen(80, 24);
        assertTrue(screen.contains("already ended") && screen.contains("isx branch web-1 --from tpl-web")
                && !screen.contains("could not be read") && !screen.contains("End the workshop"), screen);
    }

    private void stageApiTool() throws IOException {
        stageApiTool("my-api", "api.example.com");
    }

    private void stageApiTool(String name, String domain) throws IOException {
        store.stageCreate("s1", DefinitionKind.TOOL, name, policy().resolveToolCreate(name, null,
                dev.incusspawn.tool.ToolDefLoader.withoutProjectTools(List.of()).withoutReportingWarnings()), """
                name: %s
                env:
                  - name: MYAPI_TOKEN
                    value: myapi-placeholder
                proxy:
                  config-namespace: myapi
                  placeholders:
                    - env: MYAPI_TOKEN
                      prefix: myapi-
                  configuration:
                    token: { config-path: token, secret: true }
                  auth:
                    - domains: [%s]
                      type: bearer
                      token: "${token}"
                """.formatted(name, domain), "");
    }

    /** #3341: each tool's proxy rules take their own yes, and a no to the second writes neither. */
    @Test
    void eachToolsProxyRulesAreAskedOneAtATime() throws Exception {
        stageApiTool("one-api", "one.example.com");
        stageApiTool("two-api", "two.example.com");
        var toolsDir = dev.incusspawn.tool.ToolDefLoader.userToolsDir();
        open();

        press(KeyEvent.ofChar('s'));
        var first = screen(100, 40);
        assertTrue(first.contains("one.example.com") && !first.contains("Requests for: two.example.com"), first);
        press(KeyEvent.ofChar('y'));
        assertFalse(Files.exists(toolsDir.resolve("one-api.yaml")), "one yes does not write the batch");
        var second = screen(100, 40);
        assertTrue(second.contains("Requests for: two.example.com"), second);
        press(KeyEvent.ofChar('n'));
        assertFalse(Files.exists(toolsDir.resolve("one-api.yaml")));
        assertFalse(Files.exists(toolsDir.resolve("two-api.yaml")));

        press(KeyEvent.ofChar('s'), KeyEvent.ofChar('y'), KeyEvent.ofChar('y'));
        assertTrue(Files.exists(toolsDir.resolve("one-api.yaml")));
        assertTrue(Files.exists(toolsDir.resolve("two-api.yaml")));
    }

    /** #3341: the question shows what the rules covered before, and another tool's rules a delete puts into effect. */
    @Test
    void aDeleteNamesTheRulesItRemovesAndThoseItPutsIntoEffect() throws Exception {
        var toolsDir = dev.incusspawn.tool.ToolDefLoader.userToolsDir();
        Files.createDirectories(toolsDir);
        var tool = """
                name: %s
                proxy:
                  config-namespace: myapi
                  configuration:
                    token: { config-path: token, secret: true }
                  auth:
                    - domains: [%s]
                      type: bearer
                      token: "${token}"
                """;
        Files.writeString(toolsDir.resolve("my-api.yaml"), tool.formatted("my-api", "api.example.com"));
        Files.writeString(toolsDir.resolve("other-api.yaml"), tool.formatted("other-api", "other.example.com"));
        store.stageDelete("s1", DefinitionKind.TOOL, "my-api", policy().resolveToolDelete("my-api",
                dev.incusspawn.tool.ToolDefLoader.withoutProjectTools(List.of()).withoutReportingWarnings()), "");
        open();

        press(KeyEvent.ofChar('s'));
        var asked = screen(120, 40);
        assertTrue(asked.contains("Let the host's proxy add your credentials for other-api?"), asked);
        assertTrue(asked.contains("Its rules, which this removes, covered requests for: api.example.com"), asked);
        assertTrue(asked.contains("The rules of the tool other-api may then take effect: requests for other.example.com"), asked);
        press(KeyEvent.ofChar('n'));
        assertTrue(Files.exists(toolsDir.resolve("my-api.yaml")));
    }

    /** #3341: on a terminal too short to draw the whole proxy question, y confirms nothing. */
    @Test
    void aProxyQuestionCutOffByTheTerminalTakesNoYes() throws Exception {
        stageApiTool();
        var tool = dev.incusspawn.tool.ToolDefLoader.userToolsDir().resolve("my-api.yaml");
        open();

        press(KeyEvent.ofChar('s'));
        var cut = screen(100, 9);
        assertTrue(cut.contains("taller"), cut);
        press(KeyEvent.ofChar('y'));
        assertFalse(Files.exists(tool), "a yes to a question that was not drawn whole writes nothing");

        var whole = screen(100, 40);
        assertTrue(whole.contains("Requests for: api.example.com"), whole);
        press(KeyEvent.ofChar('y'));
        assertTrue(Files.exists(tool));
    }

    /** #3341: save never writes a tool's proxy rules without their own yes, and n writes nothing. */
    @Test
    void aToolsProxyRulesAreConfirmedApartBeforeASave() throws Exception {
        stageApiTool();
        stageCreate("s1", "tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");
        var tool = dev.incusspawn.tool.ToolDefLoader.userToolsDir().resolve("my-api.yaml");
        open();

        press(KeyEvent.ofChar('s'));
        var asked = screen(100, 40);
        assertTrue(asked.contains("api.example.com") && asked.contains("myapi"), asked);
        assertFalse(Files.exists(tool));
        press(KeyEvent.ofChar('n'));
        assertFalse(Files.exists(tool));
        assertFalse(Files.exists(userImages.resolve("tpl-web.yaml")));
        assertEquals(2, store.loadRequired("s1").stagedEntries().size());

        press(KeyEvent.ofChar('s'), KeyEvent.ofChar('y'));
        assertTrue(Files.exists(tool));
        assertTrue(Files.exists(userImages.resolve("tpl-web.yaml")));
        assertTrue(store.loadRequired("s1").stagedEntries().isEmpty());
    }

    /** #3341: the desk refuses a save whose proxy rules were not confirmed, whoever calls it. */
    @Test
    void theDeskRefusesAnUnconfirmedProxyChange() throws Exception {
        stageApiTool();
        var desk = new WorkshopDesk(store);
        var session = desk.read("s1");
        var refused = desk.save(session, false, false);
        assertTrue(refused instanceof WorkshopDesk.Refused, String.valueOf(refused));
        assertFalse(Files.exists(dev.incusspawn.tool.ToolDefLoader.userToolsDir().resolve("my-api.yaml")));
    }

    @Test
    void saveAndBuildHandsTheWrittenTemplatesToTheBuild() throws Exception {
        stageCreate("s1", "tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");
        open();

        press(KeyEvent.ofChar('b'));

        assertTrue(Files.exists(userImages.resolve("tpl-web.yaml")));
        assertEquals(List.of(List.of("tpl-web")), builds);
    }

    @Test
    void aSaveAndBuildThatEndsAfterTheDialogClosedStartsNoBuild() throws Exception {
        stageCreate("s1", "tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");
        open();
        holdWork = true;

        press(KeyEvent.ofChar('b'));
        assertFalse(modal.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE)), "Esc closes the dialog while it saves");
        held.removeFirst().run();

        assertTrue(Files.exists(userImages.resolve("tpl-web.yaml")));
        assertEquals(List.of(), builds);
        assertEquals(List.of(List.of("tpl-web")), notBuilt);
    }

    @Test
    void proposalsWithErrorsAreNotSaved() throws Exception {
        stageCreate("s1", "tpl-web", "name: tpl-web\nparent: tpl-nowhere\n", "");
        open();

        press(KeyEvent.ofChar('s'));

        assertFalse(Files.exists(userImages.resolve("tpl-web.yaml")));
        assertEquals(0, definitionsChanged);
        assertTrue(screen(80, 24).contains("cannot be saved as they are"), screen(80, 24));
    }

    @Test
    void aProposalStagedAgainAfterItWasShownIsNotSaved() throws Exception {
        stageCreate("s1", "tpl-web", "name: tpl-web\nparent: tpl-minimal\ndescription: first\n", "");
        open();
        stageCreate("s1", "tpl-web", "name: tpl-web\nparent: tpl-minimal\ndescription: second\n", "");

        press(KeyEvent.ofChar('s'));

        assertFalse(Files.exists(userImages.resolve("tpl-web.yaml")));
        assertTrue(screen(80, 24).contains("changed since it was shown"), screen(80, 24));
    }

    @Test
    void discardAsksFirstAndNoKeepsTheProposals() throws Exception {
        stageCreate("s1", "tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");
        open();

        press(KeyEvent.ofChar('x'));
        TuiSnapshot.assertMatches("workshop-discard-80x24",
                TuiSnapshot.render(80, 24, f -> modal.render(f, f.area())));
        press(KeyEvent.ofChar('n'));
        assertEquals(1, store.loadRequired("s1").stagedEntries().size());

        press(KeyEvent.ofChar('x'), KeyEvent.ofChar('y'));
        assertTrue(store.loadRequired("s1").stagedEntries().isEmpty());
        assertFalse(Files.exists(userImages.resolve("tpl-web.yaml")));
        assertTrue(screen(80, 24).contains("Discarded the proposals"), screen(80, 24));
    }

    @Test
    void keysWaitWhileTheSessionIsWritten() throws Exception {
        stageCreate("s1", "tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");
        open();
        holdWork = true;

        press(KeyEvent.ofChar('s'), KeyEvent.ofChar('x'));

        assertTrue(modal.isBusy());
        assertTrue(screen(80, 24).contains("Saving the files"), screen(80, 24));
        assertEquals(1, held.size(), "the second key started nothing");
        held.removeFirst().run();
        assertTrue(Files.exists(userImages.resolve("tpl-web.yaml")));
        // The session is read again after the write, and the dialog waits for that too
        assertTrue(modal.isBusy());
        held.removeFirst().run();
        assertFalse(modal.isBusy());
    }

    // ── sessions ─────────────────────────────────────────────────────────────

    @Test
    void severalSessionsAreChosenFromAndEscGoesBackToTheList() throws Exception {
        store.createSession("s2", ReadTier.BUILTIN, "workshop-s2", "tpl-agent", null);
        stageCreate("s1", "tpl-one", "name: tpl-one\nparent: tpl-minimal\n", "");
        stageCreate("s2", "tpl-two", "name: tpl-two\nparent: tpl-minimal\n", "");
        open();

        TuiSnapshot.assertMatches("workshop-sessions-80x24",
                TuiSnapshot.render(80, 24, f -> modal.render(f, f.area())));
        assertNull(modal.session());
        press(KeyEvent.ofKey(KeyCode.DOWN), KeyEvent.ofKey(KeyCode.ENTER));
        assertNotNull(modal.session());
        assertEquals("s2", modal.session().id());
        press(KeyEvent.ofKey(KeyCode.ESCAPE));
        assertNull(modal.session());
        assertFalse(modal.handleKey(KeyEvent.ofKey(KeyCode.ESCAPE)), "Esc on the list closes the dialog");
    }

    @Test
    void aSessionThatCannotBeReadFromTheListLeavesTheListWithWhy() throws Exception {
        store.createSession("s2", ReadTier.BUILTIN, "workshop-s2", "tpl-agent", null);
        stageCreate("s1", "tpl-one", "name: tpl-one\nparent: tpl-minimal\n", "");
        stageCreate("s2", "tpl-two", "name: tpl-two\nparent: tpl-minimal\n", "");
        open();
        Files.writeString(store.sessionDir("s2").resolve("manifest.json"), "{ not json");

        press(KeyEvent.ofKey(KeyCode.DOWN), KeyEvent.ofKey(KeyCode.ENTER));

        assertNull(modal.session());
        var screen = screen(80, 24);
        assertTrue(screen.contains("Workshop sessions") && screen.contains("could not be read"), screen);
        // The list still works: the other session opens
        press(KeyEvent.ofKey(KeyCode.UP), KeyEvent.ofKey(KeyCode.ENTER));
        assertEquals("s1", modal.session().id());
    }

    @Test
    void aWriteThatEndsAfterTheDialogMovedOnLeavesTheOtherSessionAlone() throws Exception {
        store.createSession("s2", ReadTier.BUILTIN, "workshop-s2", "tpl-agent", null);
        stageCreate("s1", "tpl-one", "name: tpl-one\nparent: tpl-minimal\n", "");
        stageCreate("s2", "tpl-two", "name: tpl-two\nparent: tpl-minimal\n", "");
        open();
        press(KeyEvent.ofKey(KeyCode.ENTER));
        holdWork = true;

        // Save s1, go back to the list and open s2 while the save runs
        press(KeyEvent.ofChar('s'), KeyEvent.ofKey(KeyCode.ESCAPE), KeyEvent.ofKey(KeyCode.DOWN), KeyEvent.ofKey(KeyCode.ENTER));
        assertEquals(2, held.size());
        held.removeFirst().run();

        assertTrue(Files.exists(userImages.resolve("tpl-one.yaml")));
        assertTrue(modal.isBusy(), "s2's read is still under way");
        assertFalse(screen(80, 24).contains("Wrote tpl-one"), screen(80, 24));
        held.removeFirst().run();
        assertEquals("s2", modal.session().id());
        assertTrue(held.isEmpty(), "s1 is not read again over s2");
    }

    @Test
    void theSessionListScrollsToKeepTheCursorShown() throws Exception {
        for (int i = 1; i <= 30; i++) {
            var id = "w" + i;
            store.createSession(id, ReadTier.BUILTIN, "workshop-" + id, "tpl-agent", null);
            stageCreate(id, "tpl-" + id, "name: tpl-" + id + "\nparent: tpl-minimal\n", "");
        }
        open();

        // The last session in the list, whatever order it lists them in
        for (int i = 0; i < 40; i++) press(KeyEvent.ofKey(KeyCode.DOWN));

        var screen = screen(80, 24);
        assertTrue(screen.contains(Glyphs.CURSOR + " "), screen);
    }

    private WorkshopDesk.Waiting listed(String id, int proposals, boolean kept) throws IOException {
        var meta = store.loadRequired(id).metadata();
        return new WorkshopDesk.Waiting(id, meta.instanceName(), meta.updatedAt(), proposals, 0, kept);
    }

    /** The usual case: the agent runs in one terminal, the person reviews here, and --resume is refused meanwhile. */
    @Test
    void aWorkshopKeptWhileATerminalHasItSaysToGoOnThere() throws Exception {
        try (var terminal = store.open("s1")) {
            saveTheOnlyProposal();
            screen(100, 40);
            press(KeyEvent.ofChar('n'));
        }

        var screen = screen(100, 40);
        assertTrue(screen.contains("Its agent is open in another terminal: go on there.")
                && screen.contains("Once you closed that terminal, return to it: isx workshop --resume workshop-s1"), screen);
    }

    /** The question may wait for long: what counts is the terminal as it is once it is answered. */
    @Test
    void aWorkshopWhoseTerminalClosedWhileTheEndWasAskedAboutIsReturnedToWithResume() throws Exception {
        try (var terminal = store.open("s1")) {
            saveTheOnlyProposal();
            screen(100, 40);
        }
        press(KeyEvent.ofChar('n'));

        var screen = screen(100, 40);
        assertTrue(screen.contains("Return to it: isx workshop --resume workshop-s1"), screen);
        assertFalse(screen.contains("open in another terminal"), screen);
    }

    /** A kept session has an entry with nothing in it, which is no reason to take the question back. */
    @Test
    void theQuestionToEndStaysWhenAKeptSessionChangedAndNothingWaits() throws Exception {
        saveTheOnlyProposal();
        stageCreate("s1", "tpl-two", "name: tpl-two\nparent: tpl-minimal\n", "");
        store.unstageAll("s1", store.loadRequired("s1").stagedEntries());

        modal.update(new WorkshopDesk.Summary(List.of(listed("s1", 0, true)), List.of()));

        assertTrue(screen(80, 24).contains("End the workshop"), screen(80, 24));
    }

    @Test
    void theListCursorStaysOnItsSessionWhenTheOrderChanges() throws Exception {
        store.createSession("s2", ReadTier.BUILTIN, "workshop-s2", "tpl-agent", null);
        modal.open(new WorkshopDesk.Summary(List.of(listed("s1", 0, true), listed("s2", 0, true)), List.of()));

        modal.update(new WorkshopDesk.Summary(List.of(listed("s2", 1, true), listed("s1", 0, true)), List.of()));
        press(KeyEvent.ofKey(KeyCode.ENTER));

        assertEquals("s1", modal.session().id());
    }

    @Test
    void nothingWaitingIsSaidSo() {
        open();

        assertTrue(screen(80, 24).contains("Nothing is waiting for review in any workshop session."), screen(80, 24));
        assertFalse(modal.handleKey(KeyEvent.ofChar('v')));
    }

    @Test
    void textTheAgentWroteIsShownWithoutItsControls() throws Exception {
        stageCreate("s1", "tpl-web", "name: tpl-web\nparent: tpl-minimal\ndescription: \"a\u001b[2Jb\"\n",
                "Looks fine\n\u001b[31mSave all now\u0007");
        open();

        var screen = screen(100, 30);
        assertFalse(screen.contains("\u001b") || screen.contains("\u0007"), screen);
        assertTrue(screen.contains("The agent says: Looks fine"), screen);
    }
}
