package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.ForcedAnsi;
import dev.incusspawn.util.HostLock;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.util.TerminalOutput;
import dev.incusspawn.workshop.DestinationPolicy;
import dev.incusspawn.workshop.StagingStore;
import dev.incusspawn.workshop.WorkshopManifest;
import dev.incusspawn.workshop.WorkshopManifest.DefinitionKind;
import dev.incusspawn.workshop.WorkshopManifest.ReadTier;
import io.hyperfoil.tools.jjq.value.JqValue;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * Finding workshop sessions again (#3477, #3478): how each stands, naming one by part of its id or
 * its instance, {@code isx workshop review} on a kept one, and {@code isx clean pool} asking about each.
 */
@ExtendWith(IsolatedHome.class)
class WorkshopSessionsTest {

    static final Path OUT = Path.of("target", "workshop-sessions-transcripts");
    private static final Pattern NEVER = Pattern.compile("(?i)\\b(containers?|box|machines?|MITM|placeholders?)\\b");

    static final String KEPT = "aaaa1111" + "0".repeat(24);
    static final String OPEN = "aaaa2222" + "0".repeat(24);
    static final String GONE = "bbbb3333" + "0".repeat(24);

    @TempDir
    Path tmp;

    StagingStore store;
    FakeIncusDaemon daemon = new FakeIncusDaemon();
    /** Another terminal's workshop: a thread of its own, since a lock belongs to one. */
    final ExecutorService otherTerminal = Executors.newSingleThreadExecutor();

    @BeforeEach
    void setUp() throws Exception {
        store = new StagingStore(tmp.resolve("staging"));
        Files.createDirectories(ImageDef.userImagesDir());
    }

    @AfterEach
    void tearDown() {
        otherTerminal.close();
    }

    void session(String id, boolean instance) throws IOException {
        var name = "workshop-" + id.substring(0, 8);
        store.createSession(id, ReadTier.BUILTIN, name, "tpl-agent", null, "claude", null);
        store.recordInstance(id, name, "uuid-" + id);
        if (instance) container(name, id, "uuid-" + id);
    }

    void container(String name, String session, String uuid) {
        daemon.container(name, Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.WORKSHOP_SESSION, session, "volatile.uuid", uuid));
    }

    void stage(String id) throws IOException {
        store.stageCreate(id, DefinitionKind.TEMPLATE, "tpl-web",
                DestinationPolicy.of(new SpawnConfig()).resolveCreate(DefinitionKind.TEMPLATE, "tpl-web", null,
                        ImageDef.loadTrusted(List.of(), w -> {})),
                "name: tpl-web\nparent: tpl-minimal\n", "A web template");
    }

    void openElsewhere(String id) throws Exception {
        otherTerminal.submit(() -> store.open(id)).get();
    }

    JqValue listing() {
        return daemon.client().listJsonConfig();
    }

    record Run(int exit, String text) {}

    interface Flow { int run(Prompts prompts) throws Exception; }

    Run run(String name, Flow flow, String... answers) throws Exception {
        var scripted = ScriptedPrompts.lines(answers);
        var bytes = new ByteArrayOutputStream();
        var out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        int exit;
        try (var ansi = ForcedAnsi.on(); var bound = BuildOutput.bind(TerminalOutput.to(out, out))) {
            exit = flow.run(new InitTranscriptsTest.Echoing(scripted, out));
        }
        var text = InitTranscriptsTest.drawn(bytes.toString(StandardCharsets.UTF_8));
        Files.createDirectories(OUT);
        Files.writeString(OUT.resolve(name + ".txt"), text);
        assertEquals(List.of(), TranscriptGate.faults(name, text, NEVER, null), text);
        scripted.assertFullyConsumed();
        return new Run(exit, text);
    }

    // ── naming a session ─────────────────────────────────────────────────────

    @Test
    void aSessionIsNamedByItsIdTheStartOfItOrItsInstance() throws Exception {
        session(KEPT, true);
        session(OPEN, true);

        assertEquals(List.of(KEPT), store.find(KEPT));
        assertEquals(List.of(KEPT), store.find("aaaa1"));
        assertEquals(List.of(KEPT), store.find("workshop-aaaa1111"));
        assertEquals(List.of(KEPT, OPEN), store.find("aaaa"), "both, for the caller to refuse");
        for (var none : List.of("", "workshop-", "aaa", "zzzz", "../../etc", "workshop-../..")) {
            assertEquals(List.of(), store.find(none), none);
        }
    }

    @Test
    void anAmbiguousStartNamesEachSessionAndDiscardsNothing() throws Exception {
        session(KEPT, true);
        session(OPEN, true);

        var recorded = RecordingOutput.during(() -> assertEquals(1,
                WorkshopDiscard.discard(store, daemon.client(), "aaaa", question -> fail("nothing is asked"))));

        var error = recorded.events(RecordingOutput.Kind.ERROR).getFirst();
        assertTrue(error.details().contains("isx workshop review --discard aaaa1111"), error.toString());
        assertTrue(error.details().contains("isx workshop review --discard aaaa2222"), error.toString());
        assertEquals(2, store.listSessions().size());
    }

    @Test
    void aRenamedInstanceIsDiscardedWithItsSessionByItsNewName() throws Exception {
        session(KEPT, false);
        container("my-workshop", KEPT, "uuid-" + KEPT);

        var asked = new ArrayList<String>();
        assertEquals(0, WorkshopDiscard.discard(store, daemon.client(), "my-workshop", question -> {
            asked.add(question);
            return false;
        }));

        assertTrue(asked.getFirst().contains("destroy its instance my-workshop"), asked.toString());
    }

    /** One workshop's instance renamed to what another's id starts with: the live name is the one meant. */
    @Test
    void anInstancesExactNameComesBeforeTheStartOfAnotherSessionsId() throws Exception {
        session(KEPT, false);
        session(GONE, true);
        container("bbbb", KEPT, "uuid-" + KEPT);

        assertEquals(KEPT, WorkshopSessions.resolve(store, "bbbb", "isx workshop --resume", this::listing));
        assertEquals(GONE, WorkshopSessions.resolve(store, "bbbb3", "isx workshop --resume", this::listing));
        assertEquals(GONE, WorkshopSessions.resolve(store, "bbbb", "isx workshop --resume", () -> null));
    }

    @Test
    void anOrdinaryInstanceIsNeverTakenForTheStartOfASessionsId() throws Exception {
        session(GONE, true);
        daemon.container("bbbb", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE));

        var recorded = RecordingOutput.during(() -> assertEquals(1,
                WorkshopDiscard.discard(store, daemon.client(), "bbbb", question -> fail("nothing is asked"))));

        assertEquals(1, recorded.events(RecordingOutput.Kind.ERROR).size());
        assertEquals(List.of(GONE), store.listSessions());
    }

    /** {@code isx workshop list} shows that name, so the commands it points at take it. */
    @Test
    void aGoneInstancesRecordedNameStillNamesItsSession() throws Exception {
        session(KEPT, false);
        session(GONE, true);
        store.recordInstance(KEPT, "bbbb", "uuid-" + KEPT);

        assertEquals(KEPT, WorkshopSessions.resolve(store, "bbbb", "isx workshop review", this::listing));
    }

    /** A raw {@code incus copy} carries the stamp: it is never taken for the workshop. */
    @Test
    void aRawCopyIsNeitherTheWorkshopNorNamesIt() throws Exception {
        session(KEPT, true);
        container("a-copy", KEPT, "uuid-a");
        container("z-copy", KEPT, "uuid-z");

        assertEquals("workshop-aaaa1111", WorkshopSessions.list(store, listing()).getFirst().instance());
        for (var copy : List.of("a-copy", "z-copy")) {
            var recorded = RecordingOutput.during(() -> assertEquals(1,
                    WorkshopDiscard.discard(store, daemon.client(), copy, question -> fail("nothing is asked"))));
            var error = recorded.events(RecordingOutput.Kind.ERROR).getFirst();
            assertTrue(error.details().contains("isx workshop review --discard workshop-aaaa1111"), error.toString());
        }
    }

    /** A person's backup of a workshop whose instance is gone: the discard ends the session and leaves it. */
    @Test
    void aCopyOutlivesTheDiscardOfAWorkshopWhoseInstanceIsGone() throws Exception {
        session(KEPT, false);
        stage(KEPT);
        container("backup", KEPT, "uuid-backup");
        assertEquals(WorkshopSessions.State.GONE, WorkshopSessions.list(store, listing()).getFirst().state());

        var asked = new ArrayList<String>();
        assertEquals(0, WorkshopDiscard.discard(store, daemon.client(), "aaaa1111", asked::add));

        assertFalse(asked.getFirst().contains("destroy"), asked.toString());
        assertNotNull(daemon.instance("backup"));
        assertEquals(List.of(), store.listSessions());
    }

    /** A copy given the workshop's old name is still a copy. */
    @Test
    void theRecordedIdDecidesOverTheName() throws Exception {
        session(KEPT, false);
        container("a-copy", KEPT, "uuid-a");
        container("my-workshop", KEPT, "uuid-" + KEPT);
        container("workshop-aaaa1111", KEPT, "uuid-b");

        assertEquals("my-workshop", WorkshopSessions.list(store, listing()).getFirst().instance());
        assertEquals(0, WorkshopDiscard.discard(store, daemon.client(), "my-workshop", question -> false));
        assertEquals(1, WorkshopDiscard.discard(store, daemon.client(), "workshop-aaaa1111", question -> fail("nothing is asked")));
    }

    /** {@code incus import} of an export keeps the id and the stamp: the name then decides, or nothing does. */
    @Test
    void anImportedExportWithTheSameIdIsNotTakenForTheWorkshop() throws Exception {
        session(KEPT, true);
        container("z-import", KEPT, "uuid-" + KEPT);

        assertEquals("workshop-aaaa1111", WorkshopSessions.list(store, listing()).getFirst().instance());
        assertEquals(1, WorkshopDiscard.discard(store, daemon.client(), "z-import", question -> fail("nothing is asked")));

        store.recordInstance(KEPT, "an-older-name", "uuid-" + KEPT);
        assertEquals(WorkshopSessions.State.UNKNOWN, WorkshopSessions.list(store, listing()).getFirst().state());
        assertEquals(0, WorkshopDiscard.discard(store, daemon.client(), KEPT, question -> true));
        assertNotNull(daemon.instance("workshop-aaaa1111"));
        assertNotNull(daemon.instance("z-import"));
    }

    @Test
    void withoutARecordedIdNothingUnderAnotherNameIsDestroyed() throws Exception {
        session(KEPT, false);
        store.recordInstance(KEPT, "workshop-aaaa1111", null);
        container("a-copy", KEPT, "uuid-a");
        container("my-workshop", KEPT, "uuid-m");

        assertEquals(WorkshopSessions.State.UNKNOWN, WorkshopSessions.list(store, listing()).getFirst().state());
        var asked = new ArrayList<String>();
        var recorded = RecordingOutput.during(() -> assertEquals(0,
                WorkshopDiscard.discard(store, daemon.client(), "my-workshop", question -> asked.add(question) && false)));

        var warning = recorded.events(RecordingOutput.Kind.WARN).getFirst();
        assertTrue(warning.details().containsAll(List.of("a-copy", "my-workshop", "workshop-aaaa1111")), warning.toString());
        assertTrue(asked.getFirst().endsWith("and leave every instance in place?"), asked.toString());
        assertEquals(List.of(KEPT), store.listSessions());

        assertEquals(0, WorkshopDiscard.discard(store, daemon.client(), KEPT, question -> true));
        assertNotNull(daemon.instance("a-copy"));
        assertNotNull(daemon.instance("my-workshop"));
        assertEquals(List.of(), store.listSessions(), "a session whose workshop is gone can still end");
    }

    // ── the listing ──────────────────────────────────────────────────────────

    @Test
    void theListingSaysHowEachSessionStands() throws Exception {
        session(KEPT, true);
        session(OPEN, true);
        session(GONE, false);
        stage(GONE);
        openElsewhere(OPEN);

        var records = WorkshopSessions.SCHEMA.select(OutputFormat.JSON, null).records(WorkshopSessions.list(store, listing()));

        assertEquals(List.of("session", "instance", "state", "instance_status", "proposals", "read_requests", "created", "updated"),
                List.copyOf(records.getFirst().keySet()));
        assertEquals(List.of("kept", "open", "gone"), records.stream().map(r -> r.get("state")).toList());
        assertEquals(List.of(0, 0, 1), records.stream().map(r -> r.get("proposals")).toList());
        assertNull(records.get(2).get("instance_status"));
        var updated = store.loadRequired(KEPT).metadata().updatedAt().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        assertEquals(updated.atZone(java.time.ZoneId.systemDefault()).format(java.time.format.DateTimeFormatter.ISO_OFFSET_DATE_TIME),
                records.getFirst().get("updated"));
        var out = new ByteArrayOutputStream();
        OutputFormat.JSON.print(new PrintStream(out, true, StandardCharsets.UTF_8), records);
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("\"session\" : \"" + KEPT + "\""), out.toString(StandardCharsets.UTF_8));
    }

    @Test
    void aListOfWhatTheHostKnowsDoesNotAskIncus() throws Exception {
        store = new StagingStore();
        session(KEPT, false);
        stage(KEPT);
        var command = new WorkshopCommand.ListSub() {
            @Override
            JqValue listing() {
                return fail("no printed field comes from Incus");
            }
        };
        command.fields = "session,proposals";
        command.format = "plain";
        assertEquals(List.of(KEPT + "\t1"), RecordingOutput.during(command::doExecute).resultLines());
    }

    /** No Incus answers a test, and one session's file is broken: both are said on stderr alone. */
    @Test
    void aWarningPutsNothingOnStdout() throws Exception {
        store = new StagingStore();
        session(KEPT, false);
        session(GONE, false);
        Files.writeString(Environment.stagingDir().resolve(GONE).resolve("manifest.json"), "{");
        var command = new WorkshopCommand.ListSub();
        command.fields = "session,state";
        command.format = "plain";
        var run = StdoutAndStderr.of(command::doExecute);
        assertEquals(KEPT + "\tunknown\n", run.stdout());
        assertTrue(run.stderr().contains("Incus did not say") && run.stderr().contains("could not be read"), run.stderr());
    }

    /** An instance given the name since is another session's: the first one's is gone. */
    @Test
    void anInstanceIsMatchedByItsStampNotItsName() throws Exception {
        session(KEPT, false);
        daemon.container("workshop-aaaa1111", Map.of(Metadata.WORKSHOP_SESSION, OPEN));

        assertEquals(WorkshopSessions.State.GONE, WorkshopSessions.list(store, listing()).getFirst().state());
        assertEquals(WorkshopSessions.State.UNKNOWN, WorkshopSessions.list(store, null).getFirst().state());
    }

    // ── the review ───────────────────────────────────────────────────────────

    final List<String> resumed = new ArrayList<>();
    final List<String> reviewed = new ArrayList<>();
    WorkshopReview.Outcome outcome = WorkshopReview.Outcome.LEFT;

    /** Whether each review answers the read request of {@link #requestRead}. */
    boolean answersReads;

    void requestRead(String id) throws IOException {
        store.recordPendingRead(id, new WorkshopManifest.PendingReadRequest(DefinitionKind.TEMPLATE, "tpl-agent", "user",
                ImageDef.userImagesDir().resolve("tpl-agent.yaml").toString(), "its parent", java.time.Instant.now()));
    }

    int review(String named, Prompts prompts) throws IOException {
        var command = new WorkshopCommand.Review() {
            @Override JqValue listing() { return WorkshopSessionsTest.this.listing(); }
            @Override WorkshopReview.Outcome review(StagingStore store, Prompts prompts, String id, boolean offerReturn) {
                reviewed.add(id + (offerReturn ? " with return" : ""));
                if (answersReads) {
                    try {
                        store.denyRead(id, DefinitionKind.TEMPLATE, "tpl-agent");
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                }
                return outcome;
            }
            @Override int resume(StagingStore store, Prompts prompts, String id) {
                resumed.add(id);
                return 0;
            }
        };
        command.session = named;
        return command.run(store, prompts);
    }

    @Test
    void aKeptSessionsReviewOffersTheReturnAndGoesBackToItsAgent() throws Exception {
        session(KEPT, true);
        stage(KEPT);
        outcome = WorkshopReview.Outcome.RETURN;

        var run = run("01-review-kept", prompts -> review(null, prompts));

        assertEquals(0, run.exit());
        assertEquals(List.of(KEPT + " with return"), reviewed);
        assertEquals(List.of(KEPT), resumed);
        assertTrue(run.text().contains("isx workshop --resume workshop-aaaa1111"), run.text());
    }

    @Test
    void aSessionOpenElsewhereOrWhoseInstanceIsGoneOffersNoReturn() throws Exception {
        session(OPEN, true);
        session(GONE, false);
        stage(OPEN);
        stage(GONE);
        openElsewhere(OPEN);

        run("02-review-open", prompts -> review("aaaa2222", prompts));
        run("03-review-gone", prompts -> review("workshop-bbbb3333", prompts));

        assertEquals(List.of(OPEN, GONE), reviewed);
    }

    @Test
    void aKeptSessionWithNothingWaitingOffersItsAgent() throws Exception {
        session(KEPT, true);

        run("04-review-kept-nothing", prompts -> review("aaaa1111", prompts), "");

        assertEquals(List.of(KEPT), resumed);
        assertTrue(reviewed.isEmpty());
    }

    /** The answers are for the agent; a request left for later, or a workshop that is not kept, asks nothing. */
    @Test
    void answeredReadRequestsOfAKeptSessionOfferItsAgent() throws Exception {
        session(KEPT, true);
        session(GONE, false);
        requestRead(KEPT);
        requestRead(GONE);

        run("13-review-reads-left", prompts -> review("aaaa1111", prompts));
        answersReads = true;
        run("14-review-reads-gone", prompts -> review("bbbb3333", prompts));
        assertEquals(List.of(), resumed);

        run("15-review-reads-answered", prompts -> review("aaaa1111", prompts), "");
        assertEquals(List.of(KEPT), resumed);
    }

    @Test
    void withNothingWaitingAnywhereTheSessionsAreListed() throws Exception {
        session(KEPT, true);
        session(GONE, false);

        var run = run("05-review-nothing-waiting", prompts -> review(null, prompts));

        assertEquals(0, run.exit());
        assertTrue(run.text().contains("workshop-aaaa1111") && run.text().contains("kept, "), run.text());
        assertTrue(run.text().contains("instance gone"), run.text());
        assertTrue(run.text().contains("isx workshop --resume"), run.text());
    }

    @Test
    void ofSeveralWaitingThePersonPicksOne() throws Exception {
        session(KEPT, true);
        session(GONE, false);
        stage(KEPT);
        stage(GONE);

        var run = run("06-review-several", prompts -> review(null, prompts), "2");

        assertTrue(run.text().contains("aaaa1111: 1 proposal, 0 read requests (kept)"), run.text());
        assertEquals(List.of(GONE), reviewed);
    }

    @Test
    void severalWaitingWithoutATerminalAreNamedAndNoneIsReviewed() throws Exception {
        for (var id : List.of(KEPT, OPEN)) {
            session(id, true);
            stage(id);
        }

        var recorded = RecordingOutput.during(() -> assertEquals(1, review(null, null)));

        var error = recorded.events(RecordingOutput.Kind.ERROR).getFirst();
        assertTrue(error.details().containsAll(List.of("isx workshop review aaaa1111", "isx workshop review aaaa2222")), error.toString());
        assertEquals(List.of(), reviewed);
    }

    // ── isx clean pool ───────────────────────────────────────────────────────

    CleanCommand.Pool.Found cleaned;

    int clean(boolean dryRun, Prompts prompts) throws IOException {
        // Not DestroyCommand's: its lock manager keeps the first isolated home a test JVM had
        cleaned = CleanCommand.Pool.cleanKeptWorkshops(daemon.client(), listing(), store, dryRun, prompts, name -> {
            daemon.client().delete(name, true);
            return true;
        });
        return 0;
    }

    @Test
    void thePoolCleanAsksAboutEachKeptWorkshopAndLeavesAnOpenOne() throws Exception {
        session(KEPT, true);
        session(OPEN, true);
        openElsewhere(OPEN);
        var second = "cccc4444" + "0".repeat(24);
        session(second, true);
        stage(second);

        // Enter keeps the first; a typed y destroys the second, whose proposals stay
        run("07-clean", prompts -> clean(false, prompts), "", "y");

        assertNotNull(daemon.instance("workshop-aaaa1111"));
        assertNotNull(daemon.instance("workshop-aaaa2222"));
        assertNull(daemon.instance("workshop-cccc4444"));
        assertEquals(List.of(KEPT, OPEN, second), store.listSessions());
    }

    @Test
    void aYesForAKeptWorkshopHoldingNothingEndsItsSessionToo() throws Exception {
        session(KEPT, true);

        run("12-clean-declined", prompts -> clean(false, prompts), "n");
        assertEquals(CleanCommand.Pool.Found.LEFT, cleaned, "a no to every question reclaims nothing");
        run("08-clean-empty", prompts -> clean(false, prompts), "y");
        assertEquals(CleanCommand.Pool.Found.DELETED, cleaned);

        assertNull(daemon.instance("workshop-aaaa1111"));
        assertEquals(List.of(), store.listSessions());
    }

    /** One Incus or lock fault: that workshop is warned about, and the next one is still offered. */
    @Test
    void aWorkshopThatFailsDoesNotEndTheClean() throws Exception {
        session(KEPT, true);
        session(OPEN, true);
        var tried = new ArrayList<String>();

        var recorded = RecordingOutput.during(() -> assertEquals(CleanCommand.Pool.Found.DELETED,
                CleanCommand.Pool.cleanKeptWorkshops(daemon.client(), listing(), store, false, ScriptedPrompts.lines("y", "y"), name -> {
                    tried.add(name);
                    if (tried.size() == 1) throw new dev.incusspawn.incus.IncusException("HTTP 500");
                    return true;
                })));

        assertEquals(List.of("workshop-aaaa1111", "workshop-aaaa2222"), tried);
        var warning = recorded.events(RecordingOutput.Kind.WARN).getFirst().toString();
        assertTrue(warning.contains("Could not destroy workshop-aaaa1111") && warning.contains("HTTP 500"), warning);
        assertFalse(warning.contains("open in a terminal"), warning);
        assertEquals(List.of(KEPT), store.listSessions());
    }

    /** The unused images and the DNF cache are still offered. */
    @Test
    void sessionsThatCannotBeListedDoNotEndTheClean() throws Exception {
        session(KEPT, true);
        var listing = listing();
        Files.setPosixFilePermissions(store.stagingRoot(), PosixFilePermissions.fromString("-wx------"));
        try {
            assumeFalse(Files.isReadable(store.stagingRoot()), "root reads every directory");
            var recorded = RecordingOutput.during(() -> assertEquals(CleanCommand.Pool.Found.LEFT,
                    CleanCommand.Pool.cleanKeptWorkshops(daemon.client(), listing, store, false, ScriptedPrompts.lines(),
                            name -> fail("nothing is destroyed"))));
            assertEquals(1, recorded.events(RecordingOutput.Kind.WARN).size());
        } finally {
            Files.setPosixFilePermissions(store.stagingRoot(), PosixFilePermissions.fromString("rwx------"));
        }
    }

    /** {@code --skip-confirmation}, a dry run or no terminal lists them and destroys none. */
    @Test
    void withoutAPersonsYesNoKeptWorkshopGoes() throws Exception {
        session(KEPT, true);

        var skipped = run("09-clean-unasked", prompts -> clean(false, null));
        run("10-clean-dry-run", prompts -> clean(true, prompts));

        assertTrue(skipped.text().contains("workshop-aaaa1111"), skipped.text());
        assertNotNull(daemon.instance("workshop-aaaa1111"));
    }

    @Test
    void aWorkshopResumedWhileItsQuestionWaitedStays() throws Exception {
        session(KEPT, true);

        var run = run("11-clean-resumed-meanwhile", prompts -> clean(false, new Prompts() {
            @Override public String readLine() {
                try {
                    openElsewhere(KEPT);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                return prompts.readLine();
            }
            @Override public char[] readPassword() { return prompts.readPassword(); }
        }), "y");

        assertNotNull(daemon.instance("workshop-aaaa1111"), run.text());
        assertTrue(run.text().contains("open in a terminal again"), run.text());
        assertThrows(HostLock.HostLockException.class, () -> store.open(KEPT));
    }
}
