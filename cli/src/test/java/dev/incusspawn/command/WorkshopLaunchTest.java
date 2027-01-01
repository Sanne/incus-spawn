package dev.incusspawn.command;

import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.ForcedAnsi;
import dev.incusspawn.util.Subprocess;
import dev.incusspawn.util.TerminalOutput;
import dev.incusspawn.workshop.StagingStore;
import dev.incusspawn.workshop.WorkshopManifest.DefinitionKind;
import dev.incusspawn.workshop.WorkshopManifest.ReadTier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code isx workshop} (#3339), driven through its answers with the instance, the agent and the
 * review replaced by recorders: what it asks, what it hands the instance, what the agent is
 * started with, and what is left of the session and the instance at the end. Each transcript is
 * held to {@link TranscriptGate}.
 */
@ExtendWith(IsolatedHome.class)
class WorkshopLaunchTest {

    static final Path OUT = Path.of("target", "workshop-launch-transcripts");
    private static final Pattern NEVER = Pattern.compile("(?i)\\b(containers?|box|machines?|MITM|placeholders?)\\b");

    @TempDir
    Path tmp;

    StagingStore store;
    Map<String, Set<String>> built = new LinkedHashMap<>(Map.of("tpl-agent", Set.of("claude", "gh")));
    WorkshopRepo.Checkout checkout;
    final List<String> branched = new ArrayList<>();
    final List<String> attached = new ArrayList<>();
    final List<String> destroyed = new java.util.concurrent.CopyOnWriteArrayList<>();
    /** The clone directories trusted in the agents' settings. */
    final List<String> trusted = new ArrayList<>();
    /** What each guest script run as the agent was, with what it read on stdin. */
    final List<String> scripts = new ArrayList<>();
    final Map<String, byte[]> stdins = new LinkedHashMap<>();
    /** What each review does in turn, given the session. */
    final Deque<Review> reviews = new ArrayDeque<>();
    /** Run by each attach: what the agent does while it runs. */
    Agent agent = session -> { };
    /** Whether a bundle goes through the real Git, or the test's own stand-in. */
    boolean realBundle;
    /** The built templates whose instances are virtual machines. */
    Set<String> vms = Set.of();
    /** The file of each template the working directory's project defines. */
    Map<String, Path> projectFiles = Map.of();
    /** The working directory's project's tools directory, or null outside a project. */
    Path projectTools;
    /** Whether the launcher runs as on macOS. */
    boolean macOS;
    /** What the host's Incus says of virtual machines. */
    java.util.Optional<Boolean> runsVms = java.util.Optional.of(true);
    /** What the nested isx's guest script prints, and why it failed or null. */
    String[] nestedAnswer = {WorkshopNested.READY + "\n", null};
    /** The config the launcher reads. */
    SpawnConfig config = new SpawnConfig();
    /** What the nested isx's guest exec throws instead of answering, or null. */
    RuntimeException nestedThrows;
    /** Each guest script whose output the launcher read. */
    final List<String> readScripts = new ArrayList<>();
    /** Whether the host's Incus was asked about virtual machines. */
    boolean askedAboutVms;
    /** How often the launcher asked whether its instance still holds the session. */
    int instanceReads;
    /** Where the instance stands once a question was open: what every read after the agent's exit finds. */
    WorkshopLaunch.Standing standingAfterQuestion;
    /** Incus answers the read of the instance, then not the listing. */
    boolean listingFails;
    /** Whether the workshop's instance was destroyed behind the launcher's back. */
    boolean instanceGone;
    /** Whether every read of the workshop's instance fails. */
    boolean instanceUnread;
    /** Whether another isx is destroying the workshop's instance, which still holds the session. */
    boolean instanceEnding;
    /** Whether the launch could read the id Incus gave the instance. */
    boolean recordsId = true;
    /** Raw copies of the workshop's instance, which carry its stamp. */
    List<String> copies = List.of();
    /** Whether the launch ended before it wrote the brief. */
    boolean briefMissing;
    /** Whether the exec that looks for the brief fails. */
    boolean briefReadFails;
    /** What the workshop's instance was renamed to, or null. */
    String renamedTo;
    /** What another terminal does while the instance is branched. */
    Agent whileBranching = session -> { };
    /** What happens on the host while Incus copies the template. */
    Runnable whileCopying = () -> { };
    /** Whether the answer to the copy request is lost, while Incus goes on copying. */
    boolean copyAnswerLost;
    /** Whether the branch fails before it asks Incus for the copy. */
    boolean copyNeverRequested;
    IncusClient unfinishedCopy;
    /** What happens on the host before an unused instance is destroyed. */
    Runnable whileRemoving = () -> { };
    /** What happens on the host while a guest script runs. */
    Runnable whileInGuest = () -> { };
    /** Whether each review offered the return to the workshop. */
    final List<Boolean> reviewsOfferingReturn = new ArrayList<>();
    /** The templates the launcher built, and the tools and VM-ness each build gives. */
    final List<String> builtByLaunch = new ArrayList<>();

    /** The attach, counted from 1, whose instance could not be readied; 0 for none. */
    int attachFailsAt;

    /** The parents a real review's build builds before the templates it was asked for. */
    Set<String> parentsBuilt = Set.of();

    /** When the template asked about was last built, or null. */
    java.time.Instant lastBuilt;
    /** What a guest script throws that writes a failure report, or null. */
    RuntimeException reportThrows;
    /** Whether the instance can be readied, and the refusal of the branch. */
    boolean readies = true;
    boolean branches = true;
    /** The order of what the launcher did to its instance: ready, report, attach. */
    final List<String> steps = new ArrayList<>();
    /** The launcher under test, whose own prompts and next steps a real review takes. */
    WorkshopLaunch launched;

    interface Review { WorkshopReview.Outcome run(String session) throws IOException; }
    interface Agent { void run(String session) throws IOException; }

    @BeforeEach
    void setUp() throws IOException {
        store = new StagingStore(tmp.resolve("staging"));
        Files.createDirectories(ImageDef.userImagesDir());
    }

    static Map<String, String> stamped(String session, String id) {
        return Map.of(dev.incusspawn.incus.Metadata.WORKSHOP_SESSION, session, "volatile.uuid", id);
    }

    WorkshopLaunch launch(Prompts prompts) {
        return launched = new WorkshopLaunch(store, prompts) {
            @Override SpawnConfig config() { return config; }
            @Override Path workingDirectory() { return tmp; }
            @Override Path projectFile(String template) { return projectFiles.get(template); }
            @Override dev.incusspawn.tool.ToolDefLoader toolsHere() {
                return projectTools == null ? super.toolsHere()
                        : dev.incusspawn.tool.ProjectToolLoaders.withProjectTools(config.getSearchPaths(), projectTools).withoutReportingWarnings();
            }
            @Override WorkshopRepo.Checkout detectCheckout(Path dir) { return checkout; }
            @Override Map<String, WorkshopLaunch.Built> builtTemplates() {
                var listed = new LinkedHashMap<String, WorkshopLaunch.Built>();
                built.forEach((name, tools) -> listed.put(name, new WorkshopLaunch.Built(tools, vms.contains(name))));
                return listed;
            }
            @Override java.time.Instant lastBuilt(String template) { return lastBuilt; }
            @Override boolean macOS() { return macOS; }
            @Override java.util.Optional<Boolean> runsVirtualMachines() {
                askedAboutVms = true;
                return runsVms;
            }
            @Override String[] runAsAgentReading(String instance, String script, Duration limit) {
                readScripts.add(script);
                if (script.contains(WorkshopLaunch.NO_BRIEF)) {
                    if (briefReadFails) throw new dev.incusspawn.incus.IncusException("exec failed");
                    return new String[] {briefMissing ? "Welcome\n" + WorkshopLaunch.NO_BRIEF + "\n" : "Welcome\n", null};
                }
                if (nestedThrows != null) throw nestedThrows;
                return nestedAnswer;
            }
            @Override boolean branch(InstanceName source, InstanceName instance, String session, String target) {
                branched.add(source + " -> " + instance);
                if (copyNeverRequested) return false;
                if (copyAnswerLost) {
                    unfinishedCopy = new FakeIncusDaemon()
                            .container(instance.value(), Map.of(Metadata.WORKSHOP_SESSION, session)).client();
                    assertThrows(dev.incusspawn.incus.IncusException.class, () -> branching(copied -> {
                        throw new dev.incusspawn.incus.IncusException("Incus REST request failed");
                    }));
                    return false;
                }
                branching(copied -> {
                    try {
                        whileCopying.run();
                        copied.run();
                        whileBranching.run(session);
                    } catch (IOException e) {
                        throw new java.io.UncheckedIOException(e);
                    }
                });
                return branches;
            }
            @Override String runAsAgent(String instance, String script, InputStream stdin, Duration limit) {
                scripts.add(script);
                whileInGuest.run();
                if (script.contains("BUILD_FAILURE-")) {
                    steps.add("report");
                    if (reportThrows != null) throw reportThrows;
                }
                try {
                    stdins.put(script, stdin.readAllBytes());
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
                return null;
            }
            @Override String bundle(WorkshopRepo.Snapshot snapshot, Path file) {
                if (realBundle) return super.bundle(snapshot, file);
                try {
                    Files.writeString(file, "bundle of " + snapshot.checkout());
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
                return null;
            }
            @Override boolean ready(String instance) {
                steps.add("ready");
                return readies;
            }
            @Override boolean attach(InstanceName instance, String command) {
                steps.add("attach");
                if (attached.size() + 1 != attachFailsAt) setupOver();
                attached.add(command);
                if (attached.size() == attachFailsAt) return false;
                try {
                    agent.run(store.listSessions().getFirst());
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
                return true;
            }
            @Override WorkshopReview.Outcome review(String session, boolean offerReturn) throws IOException {
                reviewsOfferingReturn.add(offerReturn);
                return reviews.isEmpty() ? WorkshopReview.Outcome.LEFT : reviews.poll().run(session);
            }
            @Override Standing standing(String instance, String session) {
                instanceReads++;
                if (instanceUnread) return Standing.UNREAD;
                if (instanceReads > 1 && standingAfterQuestion != null) return standingAfterQuestion;
                if (instanceGone || renamedTo != null && !renamedTo.equals(instance)) return Standing.GONE;
                return instanceEnding ? Standing.ENDING : Standing.HELD;
            }
            @Override String idOf(String instance) { return recordsId ? "uuid-own" : null; }
            @Override io.hyperfoil.tools.jjq.value.JqValue listing() {
                if (listingFails) throw new dev.incusspawn.incus.IncusException("Incus does not answer");
                var daemon = new dev.incusspawn.incus.FakeIncusDaemon();
                try {
                    var session = store.listSessions().getFirst();
                    for (var copy : copies) daemon.container(copy, stamped(session, "uuid-" + copy));
                    var gone = instanceGone || standingAfterQuestion == WorkshopLaunch.Standing.GONE;
                    if (!gone) daemon.container(renamedTo != null ? renamedTo : "workshop-" + session.substring(0, 8), stamped(session, "uuid-own"));
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
                return daemon.client().listJsonConfig();
            }
            @Override boolean buildTemplate(String template) {
                builtByLaunch.add(template);
                built.put(template, Set.of("claude", "gh", WorkshopNested.TOOL));
                var withVm = new java.util.HashSet<>(vms);
                withVm.add(template);
                vms = withVm;
                return true;
            }
            @Override boolean destroy(String instance) {
                destroyed.add(instance);
                return standingAfterQuestion == null && (renamedTo == null || renamedTo.equals(instance));
            }
            @Override IncusClient incus() {
                if (copyNeverRequested) throw new dev.incusspawn.incus.IncusException("Incus does not answer");
                return unfinishedCopy != null ? unfinishedCopy : super.incus();
            }
            @Override boolean destroyUnused(String instance, String session) {
                whileRemoving.run();
                if (renamedTo != null) throw new RemovedAtExit.LeftAlone("it was renamed to " + renamedTo);
                return destroy(instance);
            }
            @Override Iterable<ToolSetup> toolSetups() { return List.of(); }
            @Override void trustClone(String instance, WorkshopRepo.Choice handed) { trusted.add(handed.dir()); }
        };
    }

    record Run(int exit, String text) {}

    Run run(String name, WorkshopLaunch.Options options, String... answers) throws Exception {
        return transcript(name, "", launch -> launch.run(options), answers);
    }

    /** {@code isx workshop --resume named}. */
    Run resume(String name, String named, String... answers) throws Exception {
        return transcript(name, " --resume", launch -> launch.resume(named), answers);
    }

    interface Launching { int run(WorkshopLaunch launch) throws IOException; }

    private Run transcript(String name, String option, Launching launching, String... answers) throws Exception {
        var scripted = ScriptedPrompts.lines(answers);
        var bytes = new ByteArrayOutputStream();
        var out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        var echoing = new InitTranscriptsTest.Echoing(scripted, out);
        int exit;
        try (var ansi = ForcedAnsi.on(); var bound = BuildOutput.bind(TerminalOutput.to(out, out))) {
            out.println("⟪isx workshop" + option + ": " + name + "⟫");
            exit = launching.run(launch(echoing));
            out.println("⟪exit " + exit + "⟫");
        }
        var text = InitTranscriptsTest.drawn(bytes.toString(StandardCharsets.UTF_8))
                .replace(tmp.toRealPath().toString(), "/tmp/t").replace(tmp.toString(), "/tmp/t");
        Files.createDirectories(OUT);
        Files.writeString(OUT.resolve(name + ".txt"), text);
        assertEquals(List.of(), TranscriptGate.faults(name, text, NEVER, null), "against .claude/rules/interface-text.md:\n" + text);
        scripted.assertFullyConsumed();
        return new Run(exit, text);
    }

    /** The brief the instance received, which is also the agent's first message. */
    String brief() {
        return stdins.entrySet().stream().filter(e -> e.getKey().contains("cat > " + WorkshopAgent.BRIEF_PATH))
                .map(e -> new String(e.getValue(), StandardCharsets.UTF_8)).findFirst().orElseThrow();
    }

    static WorkshopLaunch.Options options() {
        return new WorkshopLaunch.Options(null, null, null, null);
    }

    /** Stages one new template, as the agent would through the workshop server. */
    void stage(String session) throws IOException {
        if (!store.loadRequired(session).stagedEntries().isEmpty()) return;
        var policy = dev.incusspawn.workshop.DestinationPolicy.of(new SpawnConfig());
        store.stageCreate(session, DefinitionKind.TEMPLATE, "tpl-web",
                policy.resolveCreate(DefinitionKind.TEMPLATE, "tpl-web", null, ImageDef.loadTrusted(List.of(), w -> {})),
                "name: tpl-web\nparent: tpl-minimal\n", "A web template");
    }

    /** The review answering apply: what it staged is written, so nothing is left. */
    Review applies() {
        return session -> {
            var manifest = store.loadRequired(session);
            store.unstageAll(session, manifest.stagedEntries());
            return WorkshopReview.Outcome.APPLIED;
        };
    }

    // ── the repository ───────────────────────────────────────────────────────

    @Test
    void aCheckoutWithAPushedRemoteIsClonedInTheInstanceWithoutItsCredential() throws Exception {
        checkout = new WorkshopRepo.Checkout(tmp.resolve("shop"), "https://me:ghp_secret@github.com/acme/shop.git", "main", true, false);
        agent = this::stage;
        reviews.add(applies());

        var run = run("01-remote", options(), "");

        assertEquals(0, run.exit());
        assertTrue(run.text().contains("Clone https://github.com/acme/shop.git, branch main"), run.text());
        assertFalse(run.text().contains("ghp_secret"), "the credential in the remote never reaches the terminal");
        assertEquals("git clone --quiet --branch 'main' -- 'https://github.com/acme/shop.git' \"$HOME/workspace/shop\"",
                scripts.getFirst().substring(scripts.getFirst().indexOf("git clone")));
        assertTrue(scripts.stream().noneMatch(s -> s.contains("ghp_secret")));
        assertTrue(attached.getFirst().startsWith("cd ~/workspace/shop && claude '"), attached.getFirst());
        assertEquals(List.of("shop"), trusted, "the agent starts in a folder it trusts, rather than asking first");
        assertTrue(brief().contains("Repository: https://github.com/acme/shop.git, cloned at ~/workspace/shop."), brief());
        assertFalse(brief().contains("ghp_secret"));
        assertEquals(List.of("tpl-agent -> " + destroyed.getFirst()), branched);
        assertTrue(store.listSessions().isEmpty(), "an applied workshop ends: its session goes with its instance");
    }

    @Test
    void aLocalOnlyCheckoutIsHandedOverAsItsCommitsAlone() throws Exception {
        var repo = Files.createDirectories(tmp.resolve("tool"));
        git(repo, "init", "-q", "-b", "main");
        Files.writeString(repo.resolve("pom.xml"), "<project/>\n");
        Files.writeString(repo.resolve(".gitignore"), "target/\n");
        git(repo, "add", "pom.xml", ".gitignore");
        git(repo, "-c", "user.name=t", "-c", "user.email=t@example.com", "commit", "-q", "-m", "first");
        Files.writeString(repo.resolve(".env"), "TOKEN=hunter2\n");
        Files.createDirectories(repo.resolve("target"));
        Files.writeString(repo.resolve("target/secret.txt"), "built\n");
        Files.writeString(repo.resolve("pom.xml"), "<project>changed</project>\n");
        checkout = WorkshopRepo.detect(repo);
        assertNotNull(checkout, "the test's checkout reads as one");
        assertNull(checkout.originUrl());
        realBundle = true;

        // No remote: the snapshot is the first choice, then none
        var run = run("02-local-snapshot", options(), "1", "3");

        assertEquals(0, run.exit());
        var script = scripts.stream().filter(s -> s.contains("cat > \"$b\"")).findFirst().orElseThrow();
        assertTrue(script.contains("--branch 'main'"), script);
        // What the instance received is a bundle of the commits: clone it here and look
        var bundle = tmp.resolve("received.bundle");
        Files.write(bundle, stdins.get(script));
        var clone = tmp.resolve("clone");
        git(tmp, "clone", "-q", bundle.toString(), clone.toString());
        assertEquals("<project/>\n", Files.readString(clone.resolve("pom.xml")), "the committed file, not the uncommitted change");
        assertFalse(Files.exists(clone.resolve(".env")), "an untracked file stays on the host");
        assertFalse(Files.exists(clone.resolve("target")), "an ignored file stays on the host");
        assertTrue(brief().contains("a copy of the commits of the user's checkout 'tool'"), brief());
        assertTrue(Files.notExists(store.stagingRoot().resolve("bundles").resolve(destroyed.getFirst() + ".bundle")),
                "the host's bundle is removed once handed over");
    }

    @Test
    void repoNamesTheRemoteAndAsksNothingOfTheCheckout() throws Exception {
        checkout = new WorkshopRepo.Checkout(tmp, "https://github.com/acme/other.git", "main", true, false);

        var run = run("03-repo-option", new WorkshopLaunch.Options("tpl-quarkus", "git@github.com:quarkusio/quarkus.git", null, null), "3");

        assertEquals(0, run.exit());
        assertFalse(run.text().contains("What should the workshop work on?"), run.text());
        assertTrue(scripts.getFirst().contains("'https://github.com/quarkusio/quarkus.git' \"$HOME/workspace/quarkus\""), scripts.getFirst());
        assertTrue(brief().contains("Goal: a new template 'tpl-quarkus'."), brief());
    }

    @Test
    void aRepoThatIsNoNetworkUrlIsRefusedBeforeAnythingIsMade() throws Exception {
        var run = run("04-repo-file-url", new WorkshopLaunch.Options(null, "file:///home/me/repo", null, null));

        assertEquals(1, run.exit());
        assertTrue(branched.isEmpty());
        assertTrue(store.listSessions().isEmpty());
    }

    @Test
    void outsideAnyCheckoutNothingIsAskedOfARepository() throws Exception {
        var run = run("05-no-checkout", options(), "3");

        assertEquals(0, run.exit());
        assertFalse(run.text().contains("Git checkout"), run.text());
        assertTrue(scripts.stream().noneMatch(s -> s.contains("git clone")));
        assertTrue(attached.getFirst().startsWith("cd ~ && claude '"), attached.getFirst());
        assertTrue(brief().contains("Repository: none."), brief());
    }

    /** Ctrl-D is no answer, as at the question about reading: least of all the one Enter would not have given (#3602). */
    @Test
    void endOfInputAtTheRepositoryQuestionStopsBeforeAnythingIsMade() throws Exception {
        checkout = new WorkshopRepo.Checkout(tmp, "https://github.com/acme/app.git", "main", true, false);

        var run = run("110-repo-end-of-input", options(), (String) null);

        assertEquals(1, run.exit());
        assertEquals(List.of(), branched);
        assertEquals(List.of(), store.listSessions());
    }

    // ── what the agent may read ──────────────────────────────────────────────

    @Test
    void theReadQuestionIsSkippedWithoutDefinitionsOfTheUsersOwn() throws Exception {
        var run = run("06-no-own-definitions", options(), "3");

        assertFalse(run.text().contains("What may the agent read?"), run.text());
        assertTrue(brief().contains("not at all, only isx's built-in ones"), brief());
    }

    /** The read gate guards init's tpl-agent like any file of the person's, so the question counts it (#3474). */
    @Test
    void theReadQuestionCountsTheFilesTheReadGateGuardsInitsTemplateIncluded() throws Exception {
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-agent.yaml"), "name: tpl-agent\nparent: tpl-minimal\n");
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-tamboui.yaml"), "name: tpl-tamboui\nparent: tpl-agent\n");
        var tools = dev.incusspawn.tool.ToolDefLoader.userToolsDir();
        Files.createDirectories(tools);
        Files.writeString(tools.resolve("sentry-cli.yaml"), "name: sentry-cli\ndescription: Sentry\n");

        var run = run("06b-own-definitions-counted", options(), "", "3");

        assertTrue(run.text().contains("You have 3 files of templates and tools of your own."), run.text());
    }

    @Test
    void aFullReadNamesTheFilesHoldingACredential() throws Exception {
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-api.yaml"),
                "name: tpl-api\nparent: tpl-minimal\ndescription: token ghp_" + "a".repeat(36) + "\n");
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-plain.yaml"), "name: tpl-plain\nparent: tpl-minimal\n");
        agent = session -> assertEquals(ReadTier.FULL, store.loadRequired(session).readTier());

        var run = run("07-full-read-with-secret", options(), "3", "3");

        assertTrue(run.text().contains("What may the agent read?"), run.text());
        assertTrue(run.text().contains("looks like a credential"), run.text());
        assertTrue(run.text().contains("tpl-api.yaml"), run.text());
        assertFalse(run.text().contains("tpl-plain.yaml"), run.text());
        assertFalse(run.text().contains("ghp_aaaa"), "the credential itself is never shown");
    }

    @Test
    void readOptionSkipsTheQuestionAndAnUnknownTierIsRefused() throws Exception {
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-api.yaml"), "name: tpl-api\nparent: tpl-minimal\n");
        agent = session -> assertEquals(ReadTier.METADATA, store.loadRequired(session).readTier());
        var run = run("08-read-option", new WorkshopLaunch.Options(null, null, null, "metadata"), "3");
        assertFalse(run.text().contains("What may the agent read?"), run.text());

        assertEquals(1, run("09-read-unknown", new WorkshopLaunch.Options(null, null, null, "everything")).exit());
    }

    // ── the template it is about (#3475) ─────────────────────────────────────

    private static void writeTambouiOnTplAgent() throws IOException {
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-agent.yaml"), "name: tpl-agent\nparent: tpl-minimal\n");
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-tamboui.yaml"), "name: tpl-tamboui\nparent: tpl-agent\n");
    }

    private static WorkshopLaunch.Options improving(String template) {
        return new WorkshopLaunch.Options(template, null, null, null);
    }

    /** What the session lets the agent read past its tier, as {@code name=tier}. */
    private List<String> allowed(String session) throws IOException {
        return store.loadRequired(session).readAllowlist().stream().map(a -> a.name() + "=" + a.tier().wireName()).toList();
    }

    /** Naming the template is what lets the agent read it: said on the host, and not asked (Sanne on #3475). */
    @Test
    void theAgentMayReadTheTemplateItIsAskedToImproveWithoutAQuestion() throws Exception {
        writeTambouiOnTplAgent();
        agent = session -> {
            assertEquals(ReadTier.BUILTIN, store.loadRequired(session).readTier());
            assertEquals(Set.of("tpl-agent=metadata", "tpl-tamboui=full"), Set.copyOf(allowed(session)));
        };

        var run = run("70-improve", improving("tpl-tamboui"), "", "3");

        assertTrue(run.text().contains("You asked the agent to improve tpl-tamboui,"), run.text());
        assertTrue(run.text().contains("so it may read the whole file."), run.text());
        assertTrue(run.text().contains("the templates yours builds on: tpl-agent."), run.text());
        assertTrue(run.text().contains("You have 1 other file of templates"), run.text());
        assertTrue(run.text().contains("What else may the agent read?"), run.text());
        assertTrue(brief().contains("Goal: improve the user's template 'tpl-tamboui' ("), brief());
        assertTrue(brief().contains("read it first with read_template"), brief());
        assertTrue(brief().contains("Start by reading the template"), brief());
    }

    /** With the named file the person's only one, nothing is left to ask, and its credential is still warned of. */
    @Test
    void aCredentialInTheNamedTemplateIsWarnedOf() throws Exception {
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-api.yaml"),
                "name: tpl-api\nparent: tpl-minimal\ndescription: token ghp_" + "a".repeat(36) + "\n");

        var run = run("71-improve-with-secret", improving("tpl-api"), "3");

        assertTrue(run.text().contains("One of your files holds text that looks like a credential."), run.text());
        assertFalse(run.text().contains("may the agent read?"), run.text());
    }

    /** --read is the person's own answer, for the named template too, and one built into isx needs none. */
    @Test
    void readOptionAndABuiltInTemplateShowNothingMore() throws Exception {
        writeTambouiOnTplAgent();
        agent = session -> assertEquals(List.of(), allowed(session));

        var option = run("73-improve-read-option", new WorkshopLaunch.Options("tpl-tamboui", null, null, "builtin"), "3");
        assertFalse(option.text().contains("may read the whole file"), option.text());
        assertTrue(brief().contains("The user has not let you read the file"), brief());

        stdins.clear();
        var builtin = run("74-improve-built-in", improving("tpl-minimal"), "", "3");
        assertFalse(builtin.text().contains("may read the whole file"), builtin.text());
        assertTrue(brief().contains("'tpl-minimal', which is built into isx"), brief());
    }

    @Test
    void aNameCloseToATemplateIsAskedAbout() throws Exception {
        writeTambouiOnTplAgent();

        var meant = run("75-close-name-meant", improving("tpl-tambui"), "", "", "3");
        assertTrue(meant.text().contains("You have no template tpl-tambui, but there is tpl-tamboui."), meant.text());
        assertTrue(brief().contains("Goal: improve the user's template 'tpl-tamboui'"), brief());

        stdins.clear();
        run("76-close-name-new", improving("tpl-tambui"), "2", "", "3");
        assertTrue(brief().contains("Goal: a new template 'tpl-tambui'."), brief());

        // Short names a letter apart are two names, not a typo
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-ts.yaml"), "name: tpl-ts\nparent: tpl-minimal\n");
        stdins.clear();
        run("77-short-name-new", improving("tpl-js"), "", "3");
        assertTrue(brief().contains("Goal: a new template 'tpl-js'."), brief());
    }

    /** A typo of a short name starts a new template just as easily, whichever of the two is the short one (#3601). */
    @Test
    void aTypoOfAShortNameIsAskedAbout() {
        assertEquals("tpl-agent", meantBy("tpl-agnt", "tpl-agent"));
        assertEquals("tpl-java", meantBy("tpl-jvaa", "tpl-java"));
        assertEquals("tpl-dev", meantBy("tpl-dve", "tpl-dev"));
        assertEquals("tpl-dev", meantBy("tpl-de", "tpl-dev"));

        // Two letters off in a short name, or a word more, is another name
        assertEquals("tpl-rust", meantBy("tpl-rust", "tpl-java", "tpl-dev"));
        assertEquals("tpl-java-web", meantBy("tpl-java-web", "tpl-java"));
    }

    @Test
    void everyEquallyCloseTemplateIsOffered() {
        var definitions = new LinkedHashMap<String, ImageDef>();
        for (var name : List.of("tpl-dev", "tpl-des", "tpl-java")) definitions.put(name, new ImageDef());

        var answers = List.of("1", "2", "3");
        assertEquals(List.of("tpl-des", "tpl-dev", "tpl-dex"), answers.stream()
                .map(answer -> launch(ScriptedPrompts.lines(answer)).askWhichTemplate("tpl-dex", definitions)).toList());
        // An answer past the last choice is asked again
        assertEquals("tpl-dev", launch(ScriptedPrompts.lines("4", "2")).askWhichTemplate("tpl-dex", definitions));
    }

    /** The prefix is a convention, so two templates may differ in it alone. */
    @Test
    void templatesThatDifferOnlyInThePrefixAreBothOffered() {
        var definitions = new LinkedHashMap<String, ImageDef>();
        for (var name : List.of("tpl-dev", "dev")) definitions.put(name, new ImageDef());

        assertEquals(List.of("dev", "tpl-dev", "tpl-dve"), List.of("1", "2", "3").stream()
                .map(answer -> launch(ScriptedPrompts.lines(answer)).askWhichTemplate("tpl-dve", definitions)).toList());
    }

    /** What {@code named} is taken for beside {@code existing}, the template asked about being the answer: itself when none is. */
    private String meantBy(String named, String... existing) {
        var definitions = new LinkedHashMap<String, ImageDef>();
        for (var name : existing) definitions.put(name, new ImageDef());
        return launch(ScriptedPrompts.lines("1")).askWhichTemplate(named, definitions);
    }

    /** Its file is there, so it is no new template, and the close name is not what the person meant. */
    @Test
    void aTemplateWhoseFileDoesNotLoadIsNotTakenForANewOne() throws Exception {
        writeTambouiOnTplAgent();
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-tambouis.yaml"), "name: [\n");

        var run = run("78-improve-broken", improving("tpl-tambouis"));

        assertEquals(1, run.exit());
        assertTrue(run.text().contains("the file of template 'tpl-tambouis' could not be loaded."), run.text());
        assertEquals(List.of(), branched);
    }

    /** A file that does not parse still says which template it is for. */
    @Test
    void aBrokenFileIsFoundByTheNameItDeclares() throws Exception {
        Files.writeString(ImageDef.userImagesDir().resolve("tamboui.yaml"), "name: tpl-tamboui  # mine\npackages: [\n");

        var run = run("80-improve-broken-other-file-name", improving("tpl-tamboui"));

        assertEquals(1, run.exit());
        assertTrue(run.text().contains("the file of template 'tpl-tamboui' could not be loaded."), run.text());
    }

    /** The search path's file is the one in effect once it loads; a broken file below the one in effect changes nothing. */
    @Test
    void aBrokenFileIsRefusedOnlyWhereItOverridesTheOneThatLoads() throws Exception {
        writeTambouiOnTplAgent();
        var shared = Files.createDirectories(tmp.resolve("shared/images")).resolve("tpl-tamboui.yaml");
        config.setSearchPaths(List.of(tmp.resolve("shared").toString()));
        Files.writeString(shared, "name: tpl-tamboui\npackages: [\n");

        var above = run("81-improve-broken-override", improving("tpl-tamboui"));
        assertEquals(1, above.exit());
        assertTrue(above.text().contains("shared/images/tpl-tamboui.yaml"), above.text());

        Files.writeString(shared, "name: tpl-tamboui\nparent: tpl-minimal\n");
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-tamboui.yaml"), "name: tpl-tamboui\npackages: [\n");
        assertEquals(0, run("82-improve-over-broken", improving("tpl-tamboui"), "", "3").exit());
    }

    /** The workshop still starts, since the named template loads, but its build would be refused. */
    @Test
    void aParentWhoseFileDoesNotLoadIsWarnedOf() throws Exception {
        writeTambouiOnTplAgent();
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-agent.yaml"), "name: tpl-agent\npackages: [\n");

        var run = run("86-improve-broken-parent", improving("tpl-tamboui"), "3");

        assertEquals(0, run.exit());
        assertTrue(run.text().contains("The file of template 'tpl-agent' could not be loaded."), run.text());
        assertTrue(run.text().contains("tpl-agent.yaml"), run.text());
        assertTrue(run.text().contains("tpl-tamboui builds on it"), run.text());
    }

    /** The TUI lists the project's templates, which take the place of the person's own of the same name. */
    @Test
    void aTemplateTheProjectDefinesIsRefused() throws Exception {
        writeTambouiOnTplAgent();
        projectFiles = Map.of("tpl-proj", tmp.resolve("tpl-proj.yaml"), "tpl-tamboui", tmp.resolve("tpl-tamboui.yaml"));

        var only = run("79-improve-project-local", improving("tpl-proj"));
        assertEquals(1, only.exit());
        assertTrue(only.text().contains("template 'tpl-proj' belongs to this project."), only.text());
        assertFalse(only.text().contains("outside the project"), only.text());

        var both = run("83-improve-project-and-own", improving("tpl-tamboui"));
        assertEquals(1, both.exit());
        assertTrue(both.text().contains("run it outside the project."), both.text());
        assertEquals(List.of(), branched);

        // A search path that names the project's own directory: its files are the person's
        projectFiles = Map.of("tpl-tamboui", ImageDef.userImagesDir().resolve("tpl-tamboui.yaml"));
        assertEquals(0, run("84-improve-project-on-search-path", improving("tpl-tamboui"), "", "3").exit());
    }

    /** The project's file decides for its name even while it does not load, so the name is no new template. */
    @Test
    void aProjectFileThatDoesNotLoadStillBelongsToTheProject() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("project/.incus-spawn/images"));
        var broken = Files.writeString(dir.resolve("proj.yaml"), "name: tpl-proj\npackages: [\n");
        var layers = new dev.incusspawn.config.LayeredDefinitions<ImageDef>("image");
        layers.parseFailed(broken, null, "does not load");

        assertEquals(broken, WorkshopLaunch.projectFile(layers, dir, "tpl-proj"));
        assertNull(WorkshopLaunch.projectFile(layers, dir, "tpl-other"));
        assertNull(WorkshopLaunch.projectFile(layers, tmp, "tpl-proj"), "a broken file outside the project is not the project's");
    }

    /** A project's file that links out of the project is not read, so only its file name says what it is for. */
    @Test
    void aProjectFileLinkingOutsideTheProjectIsKnownByItsFileNameAlone() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("project/.incus-spawn/images"));
        var outside = Files.writeString(tmp.resolve("outside.yaml"), "name: tpl-outside\n");
        var link = Files.createSymbolicLink(dir.resolve("tpl-link.yaml"), outside);
        var layers = new dev.incusspawn.config.LayeredDefinitions<ImageDef>("image");
        layers.parseFailed(link, null, "does not load");

        assertNull(WorkshopLaunch.projectFile(layers, dir, "tpl-outside"));
        assertEquals(link, WorkshopLaunch.projectFile(layers, dir, "tpl-link"));
    }

    /** The loader skips a FIFO, so asking which template a skipped file is for must not open it. */
    @Test
    void aFifoAmongTheDefinitionsIsNeverOpened() throws Exception {
        var dir = Files.createDirectories(tmp.resolve("project/.incus-spawn/images"));
        var fifo = dir.resolve("tpl-hang.yaml");
        Subprocess.probe(List.of("mkfifo", fifo.toString())).run().orThrow(IllegalStateException::new);
        var layers = new dev.incusspawn.config.LayeredDefinitions<ImageDef>("image");
        layers.parseFailed(fifo, null, "does not load");

        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            assertEquals(fifo, WorkshopLaunch.projectFile(layers, dir, "tpl-hang"));
            launch(null).warnOfSecrets(config, List.of(fifo));
        });
    }

    // ── the source ───────────────────────────────────────────────────────────

    /** No other template stands in for a tpl-agent the person does not have, and none is listed (#3520). */
    @Test
    void withoutTplAgentNoOtherTemplateIsTakenOrListed() throws Exception {
        built = new LinkedHashMap<>();
        built.put("tpl-java", Set.of("codex"));
        built.put("tpl-pi", Set.of("pi"));

        var run = run("10-no-tpl-agent", options());

        assertRefused(run);
        assertTrue(run.text().contains("'isx init agent' writes tpl-agent with your agent."), run.text());
        assertTrue(run.text().contains("--from"), run.text());
        assertFalse(run.text().contains("tpl-java") || run.text().contains("tpl-pi"), run.text());
    }

    @Test
    void aTplAgentOfThePersonsWithoutAnAgentIsRefusedNeverBuilt() throws Exception {
        writeTemplate("tpl-agent", "tools:\n  - maven-3\n");
        built = new LinkedHashMap<>();

        var run = run("11-tpl-agent-without-agent", options());

        assertRefused(run);
        assertTrue(run.text().contains("template 'tpl-agent' has no coding agent"), run.text());
        assertTrue(run.text().contains("isx init agent"), run.text());
        assertTrue(run.text().contains("--from"), run.text());
    }

    @Test
    void aTplAgentWithAnotherAgentThanThePreferredIsTakenAndSaid() throws Exception {
        prefer("pi");
        built.put("tpl-pi", Set.of("pi"));

        var run = run("12-tpl-agent-other-agent", options(), "3");

        assertTrue(branched.getFirst().startsWith("tpl-agent -> "), branched.toString());
        assertTrue(run.text().contains("tpl-agent has Claude Code, not Pi; --from names another."), run.text());
    }

    /** A preferred agent the workshop never runs is not a reason to look for another template. */
    @Test
    void aPreferredAgentTheWorkshopDoesNotRunIsSaid() throws Exception {
        prefer("copilot");

        var run = run("13-preferred-agent-not-run", options(), "3");

        assertTrue(run.text().contains("The workshop runs Claude Code; it cannot run GitHub Copilot CLI."), run.text());
        assertFalse(run.text().contains("--from"), run.text());
    }

    @Test
    void aTplAgentThatIsNotBuiltIsBuiltOnAYes() throws Exception {
        writeAgentTemplate();
        built = new LinkedHashMap<>(Map.of("tpl-java", Set.of("claude")));

        var run = run("14-tpl-agent-offer", options(), "y", "", "3");

        assertEquals(0, run.exit());
        assertEquals(List.of("tpl-agent"), builtByLaunch);
        assertTrue(branched.getFirst().startsWith("tpl-agent -> "), branched.toString());
    }

    @Test
    void enterAndEndOfInputDeclineTheBuildOfTplAgent() throws Exception {
        writeAgentTemplate();
        built = new LinkedHashMap<>();

        for (var run : List.of(run("15-tpl-agent-declined", options(), ""), run("16-tpl-agent-end-of-input", options(), (String) null))) {
            assertRefused(run);
            assertTrue(run.text().contains("Build tpl-agent now?"), run.text());
            assertTrue(run.text().contains("'isx build tpl-agent' builds it."), run.text());
        }
    }

    /** Its file is there, so init would not write one, and a build would refuse. */
    @Test
    void aTplAgentWhoseFileDoesNotLoadIsSaidToBeBroken() throws Exception {
        Files.createDirectories(ImageDef.userImagesDir());
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-agent.yaml"), "name: tpl-agent\npackages: [\n");
        built = new LinkedHashMap<>();

        var run = run("90-tpl-agent-broken", options());

        assertRefused(run);
        assertTrue(run.text().contains("the file of template 'tpl-agent' could not be loaded."), run.text());
        assertFalse(run.text().contains("isx init"), run.text());
    }

    /** A build here would take the project's untrusted file, the template's own or one it builds on. */
    @Test
    void aTemplateTheProjectReplacesIsNeverOfferedAsABuild() throws Exception {
        writeAgentTemplate();
        built = new LinkedHashMap<>();

        for (var replaced : List.of("tpl-agent", "tpl-minimal")) {
            projectFiles = Map.of(replaced, tmp.resolve(replaced + ".yaml"));
            for (var run : List.of(run("91-project-" + replaced, options()), run("92-project-vm-" + replaced, verifying(null)))) {
                assertRefused(run);
                assertTrue(run.text().contains("this project's .incus-spawn/ replaces template '" + replaced + "'."), run.text());
            }
        }
    }

    /** A parent only the project defines would be built from its file as well. */
    @Test
    void aTemplateWhoseParentOnlyTheProjectHasIsNeverOfferedAsABuild() throws Exception {
        writeAgentTemplate();
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-agent.yaml"),
                "name: tpl-agent\nparent: tpl-theirs\ntools:\n  - claude\n");
        built = new LinkedHashMap<>();
        projectFiles = Map.of("tpl-theirs", tmp.resolve("tpl-theirs.yaml"));

        var run = run("96-project-only-parent", options());

        assertRefused(run);
        assertTrue(run.text().contains("this project's .incus-spawn/ replaces template 'tpl-theirs'."), run.text());
    }

    /** A project's tool overrides the person's and the built-in one in a build here, one a listed tool requires included. */
    @Test
    void aTemplateWhoseToolTheProjectReplacesIsNeverOfferedAsABuild() throws Exception {
        var required = "agent-cli-tools";
        assertTrue(new dev.incusspawn.tool.ToolDefLoader().allToolSetups().get("antigravity").requires().contains(required));
        writeTemplate("tpl-agent", "tools:\n  - antigravity\n");
        built = new LinkedHashMap<>();
        projectTools = tmp.resolve("project-tools");

        for (var tool : List.of("antigravity", required, WorkshopNested.TOOL)) {
            Files.createDirectories(projectTools);
            var file = projectTools.resolve(tool + ".yaml");
            Files.writeString(file, "name: " + tool + "\ndescription: the project's\nrun:\n  - echo theirs\n");
            var said = "this project's .incus-spawn/ replaces tool '" + tool + "'.";

            // tpl-workshop-vm is not written yet, and would install nested-isx beside tpl-agent's tools
            var vm = run("94-project-tool-vm-" + tool, verifying(null));
            assertRefused(vm);
            assertTrue(vm.text().contains(said), vm.text());
            if (!tool.equals(WorkshopNested.TOOL)) {
                var plain = run("93-project-tool-" + tool, options());
                assertRefused(plain);
                assertTrue(plain.text().contains(said), plain.text());
            }
            Files.delete(file);
        }

        // A tool the template does not use changes nothing in its build
        Files.writeString(projectTools.resolve("theirs.yaml"), "name: theirs\ndescription: another\n");
        assertTrue(run("95-project-tool-unused", options(), "").text().contains("Build tpl-agent now?"));

        // A search path that names the project's own directory: its tools are the person's
        projectTools = Files.createDirectories(tmp.resolve("shared/tools"));
        Files.writeString(projectTools.resolve("antigravity.yaml"), "name: antigravity\ndescription: mine\nrun:\n  - echo mine\n");
        config.setSearchPaths(List.of(tmp.resolve("shared").toString()));
        assertTrue(run("97-project-tool-on-search-path", options(), "").text().contains("Build tpl-agent now?"));
    }

    /** A template whose definition gained its agent since its last build is to be rebuilt, named or not. */
    @Test
    void aBuildOlderThanTheDefinitionsAgentNamesTheRebuild() throws Exception {
        writeAgentTemplate();
        writeTemplate("tpl-mine", "tools:\n  - codex\n");
        built = new LinkedHashMap<>(Map.of("tpl-agent", Set.of("gh"), "tpl-mine", Set.of("gh")));

        var named = run("17-from-old-build", new WorkshopLaunch.Options(null, null, "tpl-mine", "builtin"));
        assertRefused(named);
        assertTrue(named.text().contains("'isx build tpl-mine' rebuilds it."), named.text());
        assertFalse(named.text().contains("has no coding agent the workshop can run"), named.text());

        var unnamed = run("18-tpl-agent-old-build", options());
        assertRefused(unnamed);
        assertTrue(unnamed.text().contains("'isx build tpl-agent' rebuilds it."), unnamed.text());
    }

    /** Refused with nothing built, no session and no instance. */
    private void assertRefused(Run run) throws IOException {
        assertEquals(1, run.exit(), run.text());
        assertTrue(builtByLaunch.isEmpty(), builtByLaunch.toString());
        assertTrue(branched.isEmpty(), branched.toString());
        assertTrue(store.listSessions().isEmpty(), "no session is made");
    }

    private void prefer(String agent) throws IOException {
        Files.createDirectories(dev.incusspawn.Environment.configDir());
        Files.writeString(dev.incusspawn.Environment.configDir().resolve("config.yaml"), "preferred-agent: " + agent + "\n");
        config = SpawnConfig.load();
    }

    private static void writeTemplate(String name, String rest) throws IOException {
        Files.writeString(ImageDef.userImagesDir().resolve(name + ".yaml"), "name: " + name + "\nparent: tpl-minimal\n" + rest);
    }

    /** A --from template without an agent is refused before whether it is built, naming those that qualify (#3490). */
    @Test
    void fromATemplateWithoutAnAgentIsRefusedBeforeItIsBuiltNamingOnesThatQualify() throws Exception {
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-plain.yaml"), "name: tpl-plain\nparent: tpl-minimal\n");
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-mine.yaml"), "name: tpl-mine\nparent: tpl-minimal\ntools:\n  - codex\n");

        var run = run("42-from-no-agent", new WorkshopLaunch.Options(null, null, "tpl-plain", "builtin"));

        assertEquals(1, run.exit());
        assertTrue(run.text().contains("template 'tpl-plain' has no coding agent"), run.text());
        assertFalse(run.text().contains("is not built"), "never sent to build a template that cannot work: " + run.text());
        assertTrue(run.text().contains("tpl-agent (built)"), run.text());
        assertTrue(run.text().contains("tpl-mine"), run.text());
        assertTrue(branched.isEmpty());
    }

    /** With no template that qualifies, the way to one is to edit a tpl-agent the person has, which init never changes, else to have init write it (#3604). */
    @Test
    void fromATemplateWithoutAnAgentAndNoneThatQualifiesNamesWhatWorksOnThisHost() throws Exception {
        built = new LinkedHashMap<>();
        writeTemplate("tpl-plain", "tools:\n  - gh\n");
        var from = new WorkshopLaunch.Options(null, null, "tpl-plain", "builtin");

        var without = run("42-from-no-agent-no-tpl-agent", from).text();
        writeTemplate("tpl-agent", "tools:\n  - gh\n");
        var with = run("42-from-no-agent-tpl-agent-without-one", from).text();

        assertTrue(without.contains("'isx init agent' writes tpl-agent with your agent."), without);
        assertTrue(with.contains("isx templates edit tpl-agent"), with);
        assertFalse(with.contains("isx init agent"), with);
    }

    /** A tpl-agent whose definition has an agent that its last build lacks is to be rebuilt, not edited. */
    @Test
    void fromATemplateWithoutAnAgentNamesTheRebuildOfATplAgentWithAnOldBuild() throws Exception {
        writeAgentTemplate();
        writeTemplate("tpl-plain", "tools:\n  - gh\n");
        built = new LinkedHashMap<>(Map.of("tpl-agent", Set.of("gh")));

        var text = run("42-from-no-agent-tpl-agent-old-build", new WorkshopLaunch.Options(null, null, "tpl-plain", "builtin")).text();

        assertTrue(text.contains("'isx build tpl-agent' rebuilds it."), text);
        assertFalse(text.contains("isx templates edit") || text.contains("isx init agent"), text);
    }

    /** A --from name that no definition has is said to be unknown, never sent to a build that would refuse it (#3605). */
    @Test
    void fromATemplateThatIsNotDefinedIsSaidToBeUnknownNamingOnesThatQualify() throws Exception {
        writeTemplate("tpl-mine", "tools:\n  - codex\n");

        var run = run("109-from-undefined", new WorkshopLaunch.Options(null, null, "nope", "builtin"));

        assertRefused(run);
        assertTrue(run.text().contains("template 'nope' is not defined."), run.text());
        assertFalse(run.text().contains("isx build"), run.text());
        assertTrue(run.text().contains("tpl-agent (built)"), run.text());
        assertTrue(run.text().contains("tpl-mine"), run.text());
    }

    /** A tpl-agent whose file does not load is named to fix, since init writes over no file of the person's. */
    @Test
    void fromATemplateThatIsNotDefinedNamesATplAgentThatDoesNotLoad() throws Exception {
        built = new LinkedHashMap<>();
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-agent.yaml"), "name: tpl-agent\npackages: [\n");

        var run = run("112-from-undefined-broken-tpl-agent", new WorkshopLaunch.Options(null, null, "nope", "builtin"));

        assertRefused(run);
        assertTrue(run.text().contains("template 'nope' is not defined."), run.text());
        assertTrue(run.text().contains("The file of template 'tpl-agent' could not be loaded."), run.text());
        assertFalse(run.text().contains("isx init agent"), run.text());
    }

    /** What isx build would take is not unknown: the project's own template is still to be built, and a broken file is named. */
    @Test
    void fromATemplateOnlyTheProjectHasOrWhoseFileDoesNotLoadIsNotSaidToBeUnknown() throws Exception {
        projectFiles = Map.of("tpl-proj", tmp.resolve("tpl-proj.yaml"));
        var project = run("110-from-project", new WorkshopLaunch.Options(null, null, "tpl-proj", "builtin"));
        assertRefused(project);
        assertTrue(project.text().contains("'isx build tpl-proj' builds it."), project.text());

        Files.writeString(ImageDef.userImagesDir().resolve("tpl-broken.yaml"), "name: tpl-broken\npackages: [\n");
        var broken = run("111-from-broken", new WorkshopLaunch.Options(null, null, "tpl-broken", "builtin"));
        assertRefused(broken);
        assertTrue(broken.text().contains("the file of template 'tpl-broken' could not be loaded."), broken.text());
    }

    @Test
    void aLocalPathGivenToRepoIsToldToRunTheWorkshopInsideIt() throws Exception {
        var run = run("43-repo-local-path", new WorkshopLaunch.Options(null, tmp.toString(), null, null));

        assertEquals(1, run.exit());
        assertTrue(run.text().contains("run isx workshop inside it"), run.text());
        assertTrue(WorkshopLaunch.looksLikeLocalPath("../shop"));
        assertFalse(WorkshopLaunch.looksLikeLocalPath("http://example.com/a.git"));
    }

    // ── after the agent ──────────────────────────────────────────────────────

    @Test
    void returningToTheWorkshopResumesTheAgentAndTheWorkshopEndsOnceApplied() throws Exception {
        agent = this::stage;
        reviews.add(session -> WorkshopReview.Outcome.RETURN);
        reviews.add(applies());

        var run = run("12-return-then-apply", options());

        assertEquals(0, run.exit());
        assertEquals(2, attached.size());
        assertTrue(attached.get(0).contains("claude '"));
        assertTrue(attached.get(1).contains("claude --continue"), "a return continues the conversation: " + attached.get(1));
        assertEquals(1, destroyed.size());
        assertTrue(store.listSessions().isEmpty());
    }

    /** The review answering with {@code outcome}, having taken everything the session held. */
    Review takesAll(WorkshopReview.Outcome outcome) {
        return session -> {
            store.unstageAll(session, store.loadRequired(session).stagedEntries());
            return outcome;
        };
    }

    /** The real review as the launcher runs it, its build answering {@code buildSucceeds}. */
    Review reallyReviews(boolean buildSucceeds) {
        return session -> new WorkshopReview(store, launched.prompts, true, launched.nextSteps) {
            @Override SpawnConfig config() { return config; }
            @Override int columns() { return 80; }
            @Override boolean build(List<String> templates, Set<String> built) {
                if (buildSucceeds) {
                    built.addAll(templates);
                    built.addAll(parentsBuilt);
                }
                return buildSucceeds;
            }
        }.review(session);
    }

    void stageTool(String session, String name) throws IOException {
        var policy = dev.incusspawn.workshop.DestinationPolicy.of(config);
        store.stageCreate(session, DefinitionKind.TOOL, name, policy.resolveToolCreate(name, null,
                dev.incusspawn.tool.ToolDefLoader.withoutProjectTools(config.getSearchPaths()).withoutReportingWarnings()),
                "name: " + name + "\ndescription: " + name + "\npackages: [" + name + "]\n", "");
    }

    /** #3487: how to use what was built is the last thing said, after the instance is destroyed. */
    @Test
    void theWorkshopEndsWithTheNextStepOfEachResult() throws Exception {
        agent = session -> {
            stage(session);
            stageTool(session, "ripgrep");
        };
        reviews.add(reallyReviews(true));

        var run = run("50-next-steps-last", options(), "a");

        assertEquals(1, destroyed.size());
        var last = run.text().substring(run.text().indexOf("Workshop ended"));
        assertTrue(last.contains("Try it: isx branch web-1 --from tpl-web"), run.text());
        assertTrue(last.contains("Templates do not list ripgrep yet"), run.text());
        assertEquals(1, run.text().split("Try it:", -1).length - 1, run.text());
    }

    /** #3487: what an earlier review wrote and the agent's later work left as it was is not forgotten. */
    @Test
    void theNextStepsCoverEveryReviewOfTheWorkshop() throws Exception {
        var runs = new int[1];
        agent = session -> { if (runs[0]++ == 0) stage(session); };
        reviews.add(reallyReviews(false));

        // The build fails, Enter returns to the agent, and the typed 3 ends the workshop
        var run = run("51-next-steps-after-failed-build", options(), "a", "", "3");

        var last = run.text().substring(run.text().indexOf("Workshop ended"));
        assertTrue(last.contains("Build it: isx build tpl-web"), run.text());
        assertTrue(last.contains("Then try it: isx branch web-1 --from tpl-web"), run.text());
    }

    /** #3487: a workshop that was kept and resumed ends the same way. */
    @Test
    void aResumedWorkshopEndsWithTheNextStepsToo() throws Exception {
        run("63-kept", options(), "2");
        agent = this::stage;
        reviews.add(reallyReviews(true));

        var run = resume("64-resume-next-steps", store.listSessions().getFirst(), "a");

        var last = run.text().substring(run.text().indexOf("Workshop ended"));
        assertTrue(last.contains("Try it: isx branch web-1 --from tpl-web"), run.text());
    }

    /** #3487: a workshop whose instance is gone at the return still says how to use what was written. */
    @Test
    void theNextStepsAreSaidWhenTheInstanceIsGoneAtTheReturn() throws Exception {
        agent = this::stage;
        attachFailsAt = 2;
        reviews.add(session -> {
            var outcome = reallyReviews(false).run(session);
            instanceGone = true;
            return outcome;
        });

        var run = run("52-next-steps-instance-gone", options(), "a", "");

        assertEquals(1, run.exit());
        var last = run.text().substring(run.text().indexOf("Workshop ended"));
        assertTrue(last.contains("Build it: isx build tpl-web"), run.text());
    }

    /** Stages tpl-base and its child tpl-app, saves the parent alone, then builds the child; the lines after the end. */
    String savesTheParentThenBuildsTheChild(String name, String childType) throws Exception {
        agent = session -> {
            var policy = dev.incusspawn.workshop.DestinationPolicy.of(config);
            var live = ImageDef.loadTrusted(List.of(), w -> {});
            store.stageCreate(session, DefinitionKind.TEMPLATE, "tpl-base",
                    policy.resolveCreate(DefinitionKind.TEMPLATE, "tpl-base", null, live),
                    "name: tpl-base\nparent: tpl-minimal\n", "");
            store.stageCreate(session, DefinitionKind.TEMPLATE, "tpl-app",
                    policy.resolveCreate(DefinitionKind.TEMPLATE, "tpl-app", null, live),
                    "name: tpl-app\nparent: tpl-base\n" + childType, "");
        };
        reviews.add(reallyReviews(true));
        reviews.add(reallyReviews(true));
        // The parent is shown first, so 1 is the parent alone
        var run = run(name, options(), "p", "1", "s", "a");
        return run.text().substring(run.text().indexOf("Workshop ended"));
    }

    /** #3487: isx build builds an outdated parent first, so a parent saved earlier is built with its child. */
    @Test
    void aSavedParentIsBuiltWithItsChild() throws Exception {
        parentsBuilt = Set.of("tpl-base");

        var last = savesTheParentThenBuildsTheChild("54-next-steps-parent-built", "");

        assertTrue(last.contains("Try it: isx branch app-1 --from tpl-app"), last);
        assertTrue(last.contains("Try it: isx branch base-1 --from tpl-base"), last);
        assertFalse(last.contains("isx build"), last);
    }

    /** #3487: a VM on a container parent is built from the definitions alone, which leaves the parent to build. */
    @Test
    void aSavedParentOfAnotherMachineTypeIsStillToBeBuilt() throws Exception {
        var last = savesTheParentThenBuildsTheChild("55-next-steps-parent-other-type", "type: vm\n");

        assertTrue(last.contains("Try it: isx branch app-1 --from tpl-app"), last);
        assertTrue(last.contains("Build it: isx build tpl-base"), last);
    }

    /** #3487: a child copied from a parent the build left as it was does not hold the parent's change. */
    @Test
    void aChildBuiltOnAParentStillToBeBuiltIsToBeBuiltAgain() throws Exception {
        var last = savesTheParentThenBuildsTheChild("56-next-steps-parent-not-built", "");

        assertTrue(last.contains("Build them: isx build tpl-base tpl-app"), last);
        assertFalse(last.contains("Try it: isx branch app-1"), last);
    }

    /** #3487: a template built before a later review changed one of its tools needs a build again. */
    @Test
    void aBuiltTemplateWhoseToolChangedLaterIsToBeBuiltAgain() throws Exception {
        agent = session -> {
            stageTool(session, "ripgrep");
            var policy = dev.incusspawn.workshop.DestinationPolicy.of(config);
            store.stageCreate(session, DefinitionKind.TEMPLATE, "tpl-rg",
                    policy.resolveCreate(DefinitionKind.TEMPLATE, "tpl-rg", null, ImageDef.loadTrusted(List.of(), w -> {})),
                    "name: tpl-rg\nparent: tpl-minimal\ntools:\n  - ripgrep\n", "");
        };
        reviews.add(session -> {
            var outcome = reallyReviews(true).run(session);
            // Staged meanwhile, so the workshop goes on to another review
            var policy = dev.incusspawn.workshop.DestinationPolicy.of(config);
            store.stageEdit(session, DefinitionKind.TOOL, "ripgrep", policy.resolveToolEdit("ripgrep",
                            dev.incusspawn.tool.ToolDefLoader.withoutProjectTools(config.getSearchPaths()).withoutReportingWarnings()),
                    "name: ripgrep\ndescription: changed\npackages: [ripgrep]\n", "");
            return outcome;
        });
        reviews.add(reallyReviews(true));

        var run = run("53-next-steps-tool-changed", options(), "a", "s");

        var last = run.text().substring(run.text().indexOf("Workshop ended"));
        assertTrue(last.contains("Build it: isx build tpl-rg"), run.text());
    }

    /** The host's own tpl-gp, which lists ripgrep, with tpl-p and tpl-q on it, one built on the other. */
    void hostHasAChainOnRipgrep() throws IOException {
        var tools = Files.createDirectories(dev.incusspawn.tool.ToolDefLoader.userToolsDir());
        Files.writeString(tools.resolve("ripgrep.yaml"), "name: ripgrep\ndescription: ripgrep\npackages: [ripgrep]\n");
        var images = ImageDef.userImagesDir();
        Files.writeString(images.resolve("tpl-gp.yaml"), "name: tpl-gp\nparent: tpl-minimal\ntools:\n  - ripgrep\n");
        Files.writeString(images.resolve("tpl-p.yaml"), "name: tpl-p\nparent: tpl-gp\n");
        Files.writeString(images.resolve("tpl-q.yaml"), "name: tpl-q\nparent: tpl-p\n");
    }

    void stageChildOfTheChain(String session) throws IOException {
        var policy = dev.incusspawn.workshop.DestinationPolicy.of(config);
        store.stageCreate(session, DefinitionKind.TEMPLATE, "tpl-c",
                policy.resolveCreate(DefinitionKind.TEMPLATE, "tpl-c", null, ImageDef.loadTrusted(List.of(), w -> {})),
                "name: tpl-c\nparent: tpl-q\n", "");
    }

    void stageRipgrepEdit(String session) throws IOException {
        var policy = dev.incusspawn.workshop.DestinationPolicy.of(config);
        store.stageEdit(session, DefinitionKind.TOOL, "ripgrep", policy.resolveToolEdit("ripgrep",
                        dev.incusspawn.tool.ToolDefLoader.withoutProjectTools(config.getSearchPaths()).withoutReportingWarnings()),
                "name: ripgrep\ndescription: changed\npackages: [ripgrep]\n", "");
    }

    /**
     * #3487: isx build stops at the first parent that is up to date, so building tpl-c alone, or with
     * tpl-gp alone, would copy it from a tpl-q without the change: each one between is named.
     */
    @Test
    void aToolAnAncestorListsIsBuiltFromThatAncestorDown() throws Exception {
        hostHasAChainOnRipgrep();
        agent = this::stageChildOfTheChain;
        reviews.add(session -> {
            var outcome = reallyReviews(true).run(session);
            stageRipgrepEdit(session);
            return outcome;
        });
        reviews.add(reallyReviews(true));

        var run = run("57-next-steps-ancestors-tool-changed", new WorkshopLaunch.Options(null, null, null, "metadata"), "a", "s");

        var last = run.text().substring(run.text().indexOf("Workshop ended"));
        assertTrue(last.contains("Build them: isx build tpl-gp tpl-p tpl-q tpl-c"), run.text());
        assertTrue(last.contains("Then try it: isx branch c-1 --from tpl-c"), run.text());
        assertFalse(last.contains("--from tpl-gp"), "what the workshop did not write is only built: " + run.text());
    }

    /** #3487: the same when one review saves both and builds the child, which is copied from the old tpl-q. */
    @Test
    void aChildBuiltBesideAnEditOfItsAncestorsToolIsToBeBuiltAgain() throws Exception {
        hostHasAChainOnRipgrep();
        agent = session -> {
            stageChildOfTheChain(session);
            stageRipgrepEdit(session);
        };
        reviews.add(reallyReviews(true));

        var run = run("58-next-steps-ancestors-tool-same-review", new WorkshopLaunch.Options(null, null, null, "metadata"), "a");

        var last = run.text().substring(run.text().indexOf("Workshop ended"));
        assertTrue(last.contains("Build them: isx build tpl-gp tpl-p tpl-q tpl-c"), run.text());
        assertFalse(last.contains("    Try it:"), run.text());
    }

    @Test
    void aFailedBuildOffersTheReturnToTheAgentRatherThanEndingTheWorkshop() throws Exception {
        var runs = new int[1];
        agent = session -> { if (runs[0]++ == 0) stage(session); };
        reviews.add(takesAll(WorkshopReview.Outcome.BUILD_FAILED));

        var run = run("15-build-failed-return", options(), "", "3");

        assertEquals(0, run.exit());
        assertEquals(2, attached.size(), "Enter went back to the agent: " + attached);
        assertTrue(run.text().contains("Return to the workshop"), run.text());
        assertEquals(1, destroyed.size(), "the typed 3 at the second menu ends it");
        assertTrue(store.listSessions().isEmpty());
    }

    @Test
    void aReviewThatLeavesNothingWaitingOffersTheReturnRatherThanOnlyAKeep() throws Exception {
        agent = this::stage;
        // As after answering the agent's read requests alone: the review leaves, with nothing staged
        reviews.add(takesAll(WorkshopReview.Outcome.LEFT));

        var run = run("16-left-nothing-waiting", options(), "2");

        assertEquals(0, run.exit());
        assertTrue(run.text().contains("Return to the workshop"), run.text());
        assertFalse(run.text().contains("proposals stay staged"), run.text());
        assertTrue(destroyed.isEmpty());
    }

    /**
     * Enter at "Nothing is waiting for review" goes back to the agent, and ending the workshop,
     * which destroys the agent's conversation, is a choice typed by its number (#3485).
     */
    @Test
    void enterWithNothingWaitingReturnsToTheAgentAndEndingIsTyped() throws Exception {
        var run = run("17-nothing-waiting-enter-returns", options(), "", "3");

        assertEquals(2, attached.size(), "Enter went back to the agent: " + attached);
        var instance = destroyed.getFirst();
        assertTrue(run.text().contains("3. End the workshop and destroy " + instance), run.text());
        assertTrue(run.text().contains("Choice [1]:"), run.text());
        assertTrue(store.listSessions().isEmpty());
    }

    /** The instance is read once per exit of the agent, however often the menu asks again, and once more after the choice that keeps or ends it. */
    @Test
    void theInstanceIsReadOncePerExitOfTheAgent() throws Exception {
        run("24-one-read-per-exit", options(), "x", "y", "3");

        assertEquals(2, instanceReads);
    }

    /** Read requests answered, and nothing else waiting: the agent is what comes next, without a menu. */
    @Test
    void answeringTheAgentsReadRequestsReturnsToItWithoutAsking() throws Exception {
        var runs = new int[1];
        agent = session -> {
            if (runs[0]++ > 0) return;
            store.recordPendingRead(session, new dev.incusspawn.workshop.WorkshopManifest.PendingReadRequest(
                    DefinitionKind.TEMPLATE, "tpl-agent", "user", ImageDef.userImagesDir().resolve("tpl-agent.yaml").toString(),
                    "its parent", java.time.Instant.now()));
        };
        reviews.add(session -> {
            store.approveRead(session, DefinitionKind.TEMPLATE, "tpl-agent", ImageDef.userImagesDir().resolve("tpl-agent.yaml").toString());
            return WorkshopReview.Outcome.LEFT;
        });

        var run = run("19-read-answered-returns", options(), "3");

        assertEquals(2, attached.size(), "back to the agent after the grant: " + attached);
        assertEquals(1, run.text().split("Nothing is waiting for review", -1).length - 1,
                "the menu is shown only once the agent exits again: " + run.text());
    }

    /** An instance destroyed in another terminal is said to be gone, never offered back or called kept (#3476). */
    @Test
    void anInstanceDestroyedElsewhereIsSaidToBeGoneAndItsProposalsReviewedWithoutAReturn() throws Exception {
        agent = session -> {
            stage(session);
            instanceGone = true;
        };

        var run = run("21-instance-gone", options());

        assertEquals(0, run.exit());
        assertTrue(run.text().contains("no longer exists"), run.text());
        assertFalse(run.text().contains("Return to the workshop"), run.text());
        assertFalse(run.text().contains("is kept"), run.text());
        assertEquals(List.of(false), reviewsOfferingReturn, "the review offers no return to an instance that is gone");
        assertTrue(run.text().contains("isx workshop review --discard"), run.text());
        assertEquals(1, store.listSessions().size(), "the proposals stay for isx workshop review");
        assertTrue(destroyed.isEmpty());
    }

    /** Read requests alone are not reviewed once the agent is gone: the session is named, to end it. */
    @Test
    void anInstanceGoneWithReadRequestsAloneOpensNoReview() throws Exception {
        agent = session -> {
            store.recordPendingRead(session, new dev.incusspawn.workshop.WorkshopManifest.PendingReadRequest(
                    DefinitionKind.TEMPLATE, "tpl-agent", "user", ImageDef.userImagesDir().resolve("tpl-agent.yaml").toString(),
                    "its parent", java.time.Instant.now()));
            instanceGone = true;
        };

        var run = run("25-instance-gone-reads-only", options());

        assertTrue(reviewsOfferingReturn.isEmpty(), "no review for read requests no agent will read");
        assertTrue(run.text().contains("Its read requests stay"), run.text());
        assertFalse(run.text().contains("proposals stay"), run.text());
        assertTrue(run.text().contains("isx workshop review --discard"), run.text());
    }

    @Test
    void anInstanceGoneWithNothingWaitingEndsItsSession() throws Exception {
        agent = session -> instanceGone = true;

        var run = run("22-instance-gone-nothing-waiting", options());

        assertEquals(0, run.exit());
        assertTrue(run.text().contains("no longer exists"), run.text());
        assertTrue(store.listSessions().isEmpty(), run.text());
        assertTrue(reviewsOfferingReturn.isEmpty());
    }

    /** Destroyed while "What now?" was open: choosing to keep it never calls it kept (#3600). */
    @Test
    void anInstanceDestroyedWhileTheMenuIsOpenIsNotCalledKept() throws Exception {
        standingAfterQuestion = WorkshopLaunch.Standing.GONE;

        var run = run("80-gone-at-the-menu", options(), "2");

        assertEquals(0, run.exit());
        assertTrue(run.text().contains("no longer exists, and its agent with it."), run.text());
        assertFalse(run.text().contains("is kept"), run.text());
        assertFalse(run.text().contains("--resume workshop-"), run.text());
        assertTrue(store.listSessions().isEmpty(), "nothing waits, so the session ends: " + run.text());
    }

    /** Renamed while the review was open, with nothing left waiting: it is kept under its new name, and so is its session. */
    @Test
    void anInstanceRenamedBeforeItIsKeptKeepsItsSession() throws Exception {
        agent = this::stage;
        reviews.add(session -> {
            renamedTo = "my-workshop";
            return takesAll(WorkshopReview.Outcome.LEFT).run(session);
        });

        var run = run("83-renamed-before-the-keep", options(), "2");

        assertFalse(run.text().contains("no longer exists"), run.text());
        assertTrue(run.text().contains("isx workshop --resume my-workshop"), run.text());
        assertEquals(1, store.listSessions().size(), "the session leads to the renamed instance: " + run.text());
    }

    /** Renamed while "What now?" was open: neither a return that finds no instance nor an end that destroys none drops its session. */
    @ParameterizedTest
    @ValueSource(strings = {"1", "3"})
    void anInstanceRenamedBeforeAReturnOrAnEndKeepsItsSession(String choice) throws Exception {
        agent = this::stage;
        attachFailsAt = 2;
        reviews.add(session -> {
            renamedTo = "my-workshop";
            return takesAll(WorkshopReview.Outcome.LEFT).run(session);
        });

        var run = run("88-renamed-before-choice-" + choice, options(), choice);

        assertFalse(run.text().contains("Workshop ended"), run.text());
        assertTrue(run.text().contains("isx workshop --resume my-workshop"), run.text());
        assertEquals(1, store.listSessions().size(), "the session leads to the renamed instance: " + run.text());
    }

    /** Renamed, and then being destroyed by another isx under its new name: never called kept. */
    @ParameterizedTest
    @ValueSource(strings = {"2", "3"})
    void anInstanceRenamedAndBeingDestroyedIsNotCalledKept(String choice) throws Exception {
        agent = this::stage;
        reviews.add(session -> {
            renamedTo = "my-workshop";
            instanceEnding = true;
            return takesAll(WorkshopReview.Outcome.LEFT).run(session);
        });

        var run = run("94-renamed-and-ending-choice-" + choice, options(), choice);

        assertTrue(run.text().contains("The workshop in my-workshop was ended in another terminal"), run.text());
        assertFalse(run.text().contains("is kept"), run.text());
    }

    /** Gone by its name, and Incus then fails to list the rest: neither kept nor ended, whatever was chosen. */
    @ParameterizedTest
    @ValueSource(strings = {"1", "2", "3"})
    void anInstanceThatCannotBeLookedUpIsNeitherKeptNorEnded(String choice) throws Exception {
        standingAfterQuestion = WorkshopLaunch.Standing.GONE;
        attachFailsAt = 2;
        listingFails = true;
        agent = this::stage;
        reviews.add(takesAll(WorkshopReview.Outcome.LEFT));

        var run = run("89-lookup-fails-choice-" + choice, options(), choice);

        assertTrue(run.text().contains("could not check whether it was renamed either"), run.text());
        assertFalse(run.text().contains("is kept"), run.text());
        assertFalse(run.text().contains("--resume workshop-"), run.text());
        assertFalse(run.text().contains("Workshop ended"), run.text());
        assertEquals(1, store.listSessions().size(), run.text());
    }

    /** A copy left behind keeps the session, and the proposals are still reviewed at once. */
    @Test
    void anInstanceGoneWithACopyLeftStillHasItsProposalsReviewed() throws Exception {
        copies = List.of("a-copy");
        agent = session -> {
            stage(session);
            instanceGone = true;
        };
        reviews.add(takesAll(WorkshopReview.Outcome.LEFT));

        var run = run("90-gone-copy-left", options());

        assertEquals(List.of(false), reviewsOfferingReturn, run.text());
        assertTrue(run.text().contains("a-copy"), run.text());
        assertEquals(1, store.listSessions().size(), "the copy's stamp names the session: " + run.text());
    }

    /** The end was typed: a copy does not keep the session, as it does not when the destroy succeeds. */
    @Test
    void endingAWorkshopOfWhichOnlyACopyIsLeftEndsItsSession() throws Exception {
        copies = List.of("a-copy");
        standingAfterQuestion = WorkshopLaunch.Standing.GONE;

        var run = run("91-end-copy-left", options(), "3");

        assertTrue(run.text().contains("Workshop ended"), run.text());
        assertTrue(store.listSessions().isEmpty(), run.text());
    }

    /** Declining to keep an instance that was renamed meanwhile destroys nothing, and says where it is. */
    @Test
    void decliningToKeepARenamedInstanceSaysItIsStillThere() throws Exception {
        agent = this::stage;
        reviews.add(session -> {
            renamedTo = "my-workshop";
            return WorkshopReview.Outcome.LEFT;
        });

        var run = run("92-declined-renamed", options(), "n");

        assertTrue(run.text().contains("isx workshop --resume my-workshop"), run.text());
        assertEquals(1, store.listSessions().size());
    }

    @Test
    void decliningToKeepAnInstanceAlreadyDestroyedSaysItIsGone() throws Exception {
        agent = this::stage;
        standingAfterQuestion = WorkshopLaunch.Standing.GONE;

        var run = run("93-declined-gone", options(), "n");

        assertTrue(run.text().contains("no longer exists, and its agent with it."), run.text());
        assertTrue(run.text().contains("proposals stay staged."), run.text());
        assertEquals(List.of(), destroyed, "its name may be another instance's by now");
        assertEquals(1, store.listSessions().size());
    }

    /** The same for the question a review left with proposals asks: they stay, and are not reviewed again at once. */
    @Test
    void anInstanceDestroyedWhileAskedToKeepItLeavesItsProposals() throws Exception {
        agent = this::stage;
        standingAfterQuestion = WorkshopLaunch.Standing.GONE;

        var run = run("81-gone-at-the-keep", options(), "");

        assertTrue(run.text().contains("no longer exists, and its agent with it."), run.text());
        assertFalse(run.text().contains("is kept"), run.text());
        assertTrue(run.text().contains("Its proposals stay staged."), run.text());
        assertEquals(List.of(true), reviewsOfferingReturn, "the review just left is not opened again");
        assertEquals(1, store.listSessions().size());
    }

    /** Its name may be another instance's by the time the person ends the workshop: nothing is destroyed on the old reading (#3821). */
    @Test
    void anInstanceGoneWhileTheMenuIsOpenIsNotDestroyedByItsName() throws Exception {
        standingAfterQuestion = WorkshopLaunch.Standing.GONE;

        var run = run("101-gone-before-the-end", options(), "3");

        assertEquals(List.of(), destroyed);
        assertTrue(run.text().contains("Workshop ended"), run.text());
        assertTrue(store.listSessions().isEmpty(), run.text());
    }

    /** Ending drops the read requests put off, as it does while the instance is still there: no agent is left to read the answers. */
    @Test
    void endingAWorkshopWhoseInstanceIsGoneDropsItsReadRequests() throws Exception {
        aBuildFailsInTheReview();
        var stages = agent;
        agent = session -> {
            stages.run(session);
            store.recordPendingRead(session, new dev.incusspawn.workshop.WorkshopManifest.PendingReadRequest(
                    DefinitionKind.TEMPLATE, "tpl-own", "user", "/home/me/tpl-own.yaml", "to extend it", java.time.Instant.now()));
        };
        standingAfterQuestion = WorkshopLaunch.Standing.GONE;

        var run = run("102-gone-before-the-end-reads", options(), "3");

        assertTrue(run.text().contains("Only read requests are still waiting. What now?"), run.text());
        assertTrue(run.text().contains("Workshop ended"), run.text());
        assertTrue(store.listSessions().isEmpty(), run.text());
        assertEquals(List.of(), destroyed);
    }

    /** What the read after the agent's exit found is what is said: a second one that fails would count as held. */
    @Test
    void anInstanceFoundGoneIsNotCalledKeptByAnotherRead() throws Exception {
        agent = session -> {
            stage(session);
            instanceGone = true;
        };
        standingAfterQuestion = WorkshopLaunch.Standing.HELD;

        var run = run("103-gone-then-unreadable", options());

        assertTrue(run.text().contains("no longer exists"), run.text());
        assertFalse(run.text().contains("is kept"), run.text());
        assertEquals(1, instanceReads);
    }

    /** A read that fails does not say whose instance has the name, so nothing is destroyed and the workshop stays. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anInstanceThatCannotBeReadIsNotDestroyed(boolean ending) throws Exception {
        instanceUnread = true;
        if (!ending) agent = this::stage;

        var run = run("104-unread-ending-" + ending, options(), ending ? "3" : "n");

        assertEquals(List.of(), destroyed);
        assertTrue(run.text().contains("was not destroyed"), run.text());
        assertFalse(run.text().contains("Workshop ended"), run.text());
        assertEquals(1, store.listSessions().size(), run.text());
    }

    /** The same once its session was discarded in another terminal: the person gets the command instead. */
    @Test
    void anInstanceThatCannotBeReadIsNamedOnceItsSessionIsGone() throws Exception {
        agent = store::discardSession;
        instanceUnread = true;

        var run = run("105-unread-session-gone", options());

        assertEquals(List.of(), destroyed);
        assertTrue(run.text().contains("isx destroy workshop-"), run.text());
    }

    /** A failure long after the last reading does not call an instance destroyed meanwhile kept (#3821). */
    @Test
    void aFailureAfterTheInstanceIsGoneDoesNotCallItKept() throws Exception {
        agent = this::stage;
        reviews.add(session -> {
            instanceGone = true;
            throw new IOException("disk full");
        });
        var output = dev.incusspawn.util.RecordingOutput.during(() ->
                assertThrows(IOException.class, () -> launch(ScriptedPrompts.lines()).run(options())));

        var said = output.events().toString();
        assertTrue(said.contains("no longer exists"), said);
        assertFalse(said.contains("is kept"), said);
        assertEquals(1, store.listSessions().size(), "its proposals stay");
    }

    /** A failure that leaves no way to say where the instance stands still names what finds the workshop. */
    @Test
    void aFailureWhoseInstanceCannotBeFoundNamesTheList() throws Exception {
        agent = this::stage;
        reviews.add(session -> {
            instanceGone = true;
            listingFails = true;
            throw new IOException("disk full");
        });
        var output = dev.incusspawn.util.RecordingOutput.during(() ->
                assertEquals("disk full", assertThrows(IOException.class,
                        () -> launch(ScriptedPrompts.lines()).run(options())).getMessage()));

        assertTrue(output.events().toString().contains("isx workshop list"), output.events().toString());
    }

    @Test
    void anInstanceBeingDestroyedWhileTheMenuIsOpenIsSaidToBeEnded() throws Exception {
        standingAfterQuestion = WorkshopLaunch.Standing.ENDING;

        var run = run("82-ending-at-the-menu", options(), "2");

        assertTrue(run.text().contains("was ended in another terminal"), run.text());
        assertFalse(run.text().contains("is kept"), run.text());
        assertTrue(destroyed.isEmpty(), run.text());
    }

    /** A workshop ended whole in another terminal is not destroyed a second time (#3512). */
    @Test
    void aWorkshopEndedElsewhereIsSaidToBeEndedAndNotDestroyedAgain() throws Exception {
        agent = session -> {
            store.discardSession(session);
            instanceGone = true;
        };

        var run = run("26-ended-elsewhere", options());

        assertEquals(0, run.exit());
        assertTrue(run.text().contains("was ended in another terminal"), run.text());
        assertTrue(destroyed.isEmpty(), run.text());
    }

    /** While another terminal destroys the instance, the launcher asks nothing and leaves both to it (#3512). */
    @Test
    void anInstanceBeingDestroyedElsewhereIsNotOfferedBack() throws Exception {
        agent = session -> instanceEnding = true;

        var run = run("27-ending-elsewhere", options());

        assertEquals(0, run.exit());
        assertTrue(run.text().contains("was ended in another terminal"), run.text());
        assertFalse(run.text().contains("What now?"), run.text());
        assertTrue(destroyed.isEmpty(), run.text());
        assertEquals(1, store.listSessions().size(), "the terminal that ends the workshop removes its session");
    }

    /** {@code isx destroy} keeps the proposals, so they are named without a review the discard would pull away. */
    @Test
    void anInstanceBeingDestroyedElsewhereWithProposalsNamesTheirReview() throws Exception {
        agent = session -> {
            stage(session);
            instanceEnding = true;
        };

        var run = run("28-ending-elsewhere-proposals", options());

        assertTrue(reviewsOfferingReturn.isEmpty(), run.text());
        assertTrue(run.text().contains("isx workshop review " + store.listSessions().getFirst().substring(0, 8) + "\n"), run.text());
        assertTrue(destroyed.isEmpty(), run.text());
    }

    /** A session removed while its instance stays leaves the instance to the launcher. */
    @Test
    void aSessionRemovedWithoutItsInstanceStillDestroysIt() throws Exception {
        agent = store::discardSession;

        run("29-session-removed", options());

        assertEquals(1, destroyed.size());
    }

    /** A discard during the branch finds no instance, so the launch destroys it rather than calling it kept. */
    @Test
    void aSessionDiscardedDuringTheBranchTakesItsInstanceWithIt() throws Exception {
        whileBranching = store::discardSession;

        var run = run("65-discarded-while-branching", options());

        assertEquals(0, run.exit());
        assertTrue(run.text().contains("was discarded"), run.text());
        assertFalse(run.text().contains("is kept"), run.text());
        assertEquals(1, destroyed.size());
        assertTrue(attached.isEmpty());
    }

    /** The read tells a held instance from one marked for deletion and from one that is gone or holds another session. */
    @Test
    void theInstancesStandingIsReadFromItsStampItsIdAndItsPendingOperation() throws Exception {
        var session = Metadata.newWorkshopSession();
        var identified = Metadata.newWorkshopSession();
        store.createSession(identified, ReadTier.BUILTIN, "own", "tpl-agent", null, "claude", null);
        store.recordInstance(identified, "own", "uuid-own");
        var daemon = new FakeIncusDaemon()
                .container("held", Map.of(Metadata.WORKSHOP_SESSION, session))
                .container("stopping", Map.of(Metadata.WORKSHOP_SESSION, session, Metadata.PENDING_OP, Metadata.OP_STOPPING))
                .container("deleting", Map.of(Metadata.WORKSHOP_SESSION, session, Metadata.PENDING_OP, Metadata.OP_DELETING))
                .container("killed", Map.of(Metadata.WORKSHOP_SESSION, session, Metadata.PENDING_OP, Metadata.OP_DELETING))
                .container("another", Map.of(Metadata.WORKSHOP_SESSION, Metadata.newWorkshopSession()))
                .container("own", stamped(identified, "uuid-own"))
                .container("copy", stamped(identified, "uuid-copy"));
        var client = daemon.client();
        var launch = new WorkshopLaunch(store, null) {
            @Override IncusClient incus() { return client; }
            @Override boolean lockedElsewhere(String instance) { return instance.equals("deleting"); }
        };

        assertEquals(WorkshopLaunch.Standing.HELD, launch.standing("held", session));
        assertEquals(WorkshopLaunch.Standing.HELD, launch.standing("stopping", session));
        assertEquals(WorkshopLaunch.Standing.ENDING, launch.standing("deleting", session));
        assertEquals(WorkshopLaunch.Standing.HELD, launch.standing("killed", session),
                "a mark whose destroy was killed leaves the instance to the launcher");
        assertEquals(WorkshopLaunch.Standing.GONE, launch.standing("another", session));
        assertEquals(WorkshopLaunch.Standing.GONE, launch.standing("missing", session));
        assertEquals(WorkshopLaunch.Standing.HELD, launch.standing("own", identified));
        assertEquals(WorkshopLaunch.Standing.GONE, launch.standing("copy", identified), "a copy has an id of its own");

        var unanswered = new WorkshopLaunch(store, null) {
            @Override IncusClient incus() { throw new dev.incusspawn.incus.IncusException("Incus does not answer"); }
        };
        assertEquals(WorkshopLaunch.Standing.UNREAD, unanswered.standing("own", identified));

        launch.instanceId = "uuid-own";
        store.discardSession(identified);
        assertEquals(WorkshopLaunch.Standing.HELD, launch.standing("own", identified));
        assertEquals(WorkshopLaunch.Standing.GONE, launch.standing("copy", identified), "nor is one the workshop's once its session is removed");
    }

    /** The agent's first message points at the brief already in the instance, rather than holding it (#3486). */
    @Test
    void theAgentsFirstMessageIsOneLineAndTheHostSaysHowTheWorkshopGoes() throws Exception {
        var run = run("23-first-message", options(), "3");

        assertEquals("cd ~ && claude " + dev.incusspawn.incus.Container.shellQuote(WorkshopLaunch.KICKOFF), attached.getFirst());
        assertTrue(brief().contains("Follow this playbook"), "the playbook stays in the brief file: " + brief());
        assertTrue(run.text().contains("When you exit it, the review of what it proposed opens here."), run.text());
        assertTrue(run.text().contains("'isx workshop review' in another terminal answers its read requests."), run.text());
        assertTrue(run.text().indexOf("When you exit it") < run.text().indexOf("Nothing is waiting"), run.text());
    }

    @Test
    void aFailureAfterTheBranchSaysHowToEndTheInstanceItLeaves() throws Exception {
        agent = session -> { throw new IllegalStateException("the connection to Incus dropped"); };

        var failure = new ArrayList<Throwable>();
        var bytes = new ByteArrayOutputStream();
        var out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        try (var bound = BuildOutput.bind(TerminalOutput.to(out, out))) {
            launch(ScriptedPrompts.lines()).run(options());
        } catch (IllegalStateException e) {
            failure.add(e);
        }

        assertEquals(1, failure.size(), "the failure is reported, not swallowed");
        assertTrue(bytes.toString(StandardCharsets.UTF_8).contains("isx workshop review --discard"), bytes.toString(StandardCharsets.UTF_8));
        assertTrue(destroyed.isEmpty());
    }

    @Test
    void leavingProposalsStagedKeepsTheInstanceWhenAsked() throws Exception {
        agent = this::stage;

        var run = run("13-left-kept", options(), "");

        assertEquals(0, run.exit());
        assertTrue(destroyed.isEmpty());
        assertEquals(1, store.listSessions().size());
        assertTrue(run.text().contains("isx workshop review --discard"), run.text());
    }

    // ── coming back to a kept workshop (#3478) ───────────────────────────────

    @Test
    void aKeptWorkshopNamesTheResumeThatGoesBackToItsConversationAndItsReview() throws Exception {
        checkout = new WorkshopRepo.Checkout(tmp.resolve("shop"), "https://github.com/acme/shop.git", "main", true, false);
        var kept = run("26-kept", options(), "", "2");
        var session = store.listSessions().getFirst();
        var instance = "workshop-" + session.substring(0, 8);
        assertTrue(kept.text().contains("isx workshop --resume " + instance), kept.text());
        assertFalse(kept.text().contains("isx shell"), kept.text());
        assertFalse(kept.text().contains(session), "the short id alone is shown: " + kept.text());
        attached.clear();
        branched.clear();
        agent = this::stage;
        reviews.add(applies());

        var run = resume("27-resumed", instance);

        assertEquals(0, run.exit());
        assertEquals(1, attached.size());
        assertTrue(attached.getFirst().contains("claude --continue"), attached.getFirst());
        assertTrue(run.text().contains(WorkshopLaunch.KICKOFF), "for a workshop whose agent never got it: " + run.text());
        assertTrue(attached.getFirst().startsWith("{ cd ~/workspace/'shop' 2>/dev/null || cd ~; } && "), attached.getFirst());
        assertTrue(branched.isEmpty(), "no second instance is made");
        assertEquals(List.of(true), reviewsOfferingReturn, "its exit opens the review again");
        assertEquals(List.of(instance), destroyed);
        assertTrue(store.listSessions().isEmpty());
    }

    /** The agent that holds the conversation, whatever the preferred one is by now. */
    @Test
    void aResumeRunsTheAgentTheWorkshopStartedWith() throws Exception {
        built = new LinkedHashMap<>(Map.of("tpl-agent", Set.of("claude", "codex")));
        config.setPreferredAgent("codex");
        run("28-kept-codex", options(), "2");
        config.setPreferredAgent("claude");
        attached.clear();

        resume("29-resumed-codex", store.listSessions().getFirst().substring(0, 8), "2");

        assertEquals("cd ~ && codex", attached.getFirst());
    }

    @Test
    void aWorkshopOpenInAnotherTerminalIsNotResumed() throws Exception {
        run("30-kept", options(), "2");
        attached.clear();
        var session = store.listSessions().getFirst();
        Run refused;
        try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
            var open = pool.submit(() -> store.open(session)).get();
            refused = resume("31-open-elsewhere", session);
            pool.submit(open::close).get();
        }

        assertEquals(1, refused.exit());
        assertTrue(refused.text().contains("is open in another terminal"), refused.text());
        assertTrue(attached.isEmpty());
        assertEquals(List.of(session), store.listSessions());
    }

    /** A lock file isx cannot use is no terminal to look for. */
    @Test
    void aLockFileThatCannotBeUsedIsNotCalledATerminal() throws Exception {
        run("61-kept", options(), "2");
        attached.clear();
        var session = store.listSessions().getFirst();
        var lock = store.stagingRoot().resolve(".locks").resolve(session + ".open.lock");
        Files.delete(lock);
        Files.createDirectory(lock);

        // Not a transcript: the file's path is one word, longer than the frame
        var recorded = RecordingOutput.during(() -> assertEquals(1, launch(ScriptedPrompts.lines()).resume(session)));

        var error = recorded.events(RecordingOutput.Kind.ERROR).getFirst().toString();
        assertFalse(error.contains("another terminal"), error);
        assertTrue(error.contains(".open.lock"), error);
        assertTrue(attached.isEmpty());
    }

    @Test
    void theSessionIsOpenWhileTheAgentRunsAndNotOnceItIsKept() throws Exception {
        var whileRunning = new ArrayList<Boolean>();
        agent = session -> {
            try (var pool = java.util.concurrent.Executors.newSingleThreadExecutor()) {
                whileRunning.add(pool.submit(() -> store.isOpen(session)).get());
            } catch (InterruptedException | java.util.concurrent.ExecutionException e) {
                throw new IllegalStateException(e);
            }
        };

        run("32-open-while-running", options(), "2");

        assertEquals(List.of(true), whileRunning);
        assertFalse(store.isOpen(store.listSessions().getFirst()));
    }

    /** The TUI renames a stopped instance: its stamp, not its name, says which workshop it is. */
    @Test
    void aRenamedInstanceIsResumedByItsNewNameAndItsSessionStays() throws Exception {
        run("35-kept", options(), "2");
        attached.clear();
        renamedTo = "my-workshop";
        var namedAtAttach = new ArrayList<String>();
        agent = session -> namedAtAttach.add(store.loadRequired(session).metadata().instanceName());

        var run = resume("36-resumed-renamed", "my-workshop", "2");

        assertEquals(0, run.exit());
        assertEquals(1, attached.size());
        assertTrue(run.text().contains("isx workshop --resume my-workshop"), run.text());
        assertEquals(1, store.listSessions().size());
        assertEquals(List.of("my-workshop"), namedAtAttach, "the workshop server serves only the instance the session names");
    }

    /** Incus lists the copy first: the id says which one is the workshop. */
    @Test
    void aRenamedInstanceWithACopyIsResumedAndTheCopyIsNot() throws Exception {
        run("53-kept", options(), "2");
        attached.clear();
        renamedTo = "my-workshop";
        copies = List.of("a-copy");

        var refused = resume("54-resume-copy", "a-copy");
        assertEquals(1, refused.exit());
        assertTrue(refused.text().contains("isx workshop --resume my-workshop"), refused.text());
        assertTrue(attached.isEmpty());

        assertEquals(0, resume("55-resume-renamed-with-copy", "my-workshop", "2").exit());
        assertEquals(1, attached.size());
        assertEquals("my-workshop", store.loadRequired(store.listSessions().getFirst()).metadata().instanceName());
    }

    /** No id was recorded: the instance under another name may be the workshop or a copy, so neither is taken. */
    @Test
    void withoutARecordedIdAnInstanceOfAnotherNameIsNotResumed() throws Exception {
        recordsId = false;
        run("56-kept-no-id", options(), "2");
        attached.clear();
        renamedTo = "my-workshop";
        var session = store.listSessions().getFirst();

        var refused = resume("57-resume-unsure", session);

        assertEquals(1, refused.exit());
        assertTrue(refused.text().contains("isx cannot tell"), refused.text());
        assertTrue(refused.text().contains("my-workshop"), refused.text());
        assertTrue(attached.isEmpty());
        assertEquals("workshop-" + session.substring(0, 8), store.loadRequired(session).metadata().instanceName());

        renamedTo = null;
        assertEquals(0, resume("58-resume-name-back", session, "2").exit());
        assertEquals("uuid-own", store.loadRequired(session).metadata().instanceId(), "recorded once the name proved it");
    }

    /** A terminal closed during a long clone: nothing after the clone was set up, the brief included. */
    @Test
    void aResumeOfAWorkshopWhoseSetupWasCutShortSaysSoAndAsks() throws Exception {
        run("50-kept", options(), "2");
        attached.clear();
        briefMissing = true;

        var declined = resume("51-setup-cut-short", store.listSessions().getFirst(), "");

        assertEquals(0, declined.exit());
        assertTrue(declined.text().contains("did not finish"), declined.text());
        assertTrue(declined.text().contains("isx workshop review --discard"), declined.text());
        assertTrue(attached.isEmpty());

        var gone = resume("52-setup-cut-short-yes", store.listSessions().getFirst(), "y", "2");

        assertEquals(1, attached.size());
        assertFalse(gone.text().contains(WorkshopLaunch.KICKOFF), "the file it points at is not there: " + gone.text());
    }

    @Test
    void aFailedLookForTheBriefDoesNotStopTheResume() throws Exception {
        run("53-kept", options(), "2");
        attached.clear();
        briefReadFails = true;

        var run = resume("54-brief-not-read", store.listSessions().getFirst(), "2");

        assertEquals(0, run.exit());
        assertEquals(1, attached.size());
    }

    @Test
    void aResumeWhoseInstanceIsGoneSaysSoAndReviewsItsProposals() throws Exception {
        agent = this::stage;
        run("33-kept-with-proposals", options(), "");
        attached.clear();
        reviewsOfferingReturn.clear();
        instanceGone = true;

        var run = resume("34-resume-gone", store.listSessions().getFirst());

        assertEquals(1, run.exit());
        assertTrue(run.text().contains("no longer exists"), run.text());
        assertTrue(attached.isEmpty());
        assertEquals(List.of(false), reviewsOfferingReturn);
    }

    /** A copy given the workshop's old name: the resume names it, and leaves the session that tells it apart. */
    @Test
    void aResumeThatFindsOnlyACopyNamesItAndEndsNothing() throws Exception {
        run("59-kept", options(), "2");
        attached.clear();
        var session = store.listSessions().getFirst();
        var name = "workshop-" + session.substring(0, 8);
        instanceGone = true;
        copies = List.of(name);

        for (var named : List.of(name, session.substring(0, 8), session)) {
            var refused = resume("60-resume-only-a-copy", named);

            assertEquals(1, refused.exit());
            assertTrue(refused.text().contains(name), refused.text());
            assertFalse(refused.text().contains("--resume " + named), "no resume can work: " + refused.text());
            assertFalse(refused.text().contains("no longer exists"), refused.text());
        }
        assertTrue(attached.isEmpty());
        assertEquals(List.of(session), store.listSessions());
    }

    @Test
    void leavingProposalsStagedWithoutTheInstanceKeepsTheProposals() throws Exception {
        agent = this::stage;

        run("14-left-destroyed", options(), "n");

        assertEquals(1, destroyed.size());
        assertEquals(1, store.listSessions().size(), "the proposals stay, for isx workshop review");
    }

    @Test
    void anAgentThatTakesNoFirstMessageIsPointedAtTheBrief() throws Exception {
        built = new LinkedHashMap<>(Map.of("tpl-agent", Set.of("antigravity")));

        var run = run("15-no-first-message", options(), "3");

        assertTrue(run.text().contains(WorkshopLaunch.KICKOFF), run.text());
        assertTrue(scripts.stream().anyMatch(s -> s.contains("cat > " + WorkshopAgent.BRIEF_PATH)));
        assertEquals("cd ~ && agy", attached.getFirst());
    }

    @Test
    void theInstanceAndTheSessionAreNamedFromOneId() throws Exception {
        run("16-names", options(), "3");

        var instance = destroyed.getFirst();
        assertTrue(instance.matches("workshop-[0-9a-f]{8}"), instance);
        assertEquals(List.of("tpl-agent -> " + instance), branched);
    }

    // ── repository urls ──────────────────────────────────────────────────────

    @Test
    void aCloneUrlIsANetworkUrlWithoutItsCredential() {
        assertEquals("https://github.com/a/b.git", WorkshopRepo.cloneUrl("https://x:tok@github.com/a/b.git"));
        assertEquals("https://github.com/a/b.git", WorkshopRepo.cloneUrl("git@github.com:a/b.git"));
        assertEquals("https://github.com/a/b", WorkshopRepo.cloneUrl("ssh://git@github.com/a/b"));
        assertEquals("ssh://git@example.com/a/b", WorkshopRepo.cloneUrl("ssh://git@example.com/a/b"));
        assertNull(WorkshopRepo.cloneUrl("file:///tmp/x"));
        assertNull(WorkshopRepo.cloneUrl("/home/me/repo"));
        assertNull(WorkshopRepo.cloneUrl("ext::sh -c touch% /tmp/pwned"));
        assertNull(WorkshopRepo.cloneUrl("http://example.com/a.git"));
        assertNull(WorkshopRepo.cloneUrl("-uhttps://example.com/a.git"));
        assertEquals("shop", WorkshopRepo.dirFor("https://github.com/acme/shop.git"));
        assertEquals("repo", WorkshopRepo.dirFor("https://github.com/acme/.."));
    }

    @Test
    void aBranchIsClonedByNameOnlyWhenItTracksOriginsBranchOfThatName() throws Exception {
        var remote = tmp.resolve("remote.git");
        var work = tmp.resolve("work");
        git(tmp, "init", "-q", "--bare", "-b", "main", remote.toString());
        git(tmp, "init", "-q", "-b", "main", work.toString());
        git(work, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "first");
        git(work, "remote", "add", "origin", remote.toString());
        git(work, "push", "-q", "-u", "origin", "main");

        assertEquals("main", WorkshopRepo.remoteBranch(WorkshopRepo.detect(work)));

        // feature tracks origin/main and holds nothing it lacks, but origin has no feature branch
        git(work, "checkout", "-q", "-b", "feature", "--track", "origin/main");
        var checkout = WorkshopRepo.detect(work);

        assertEquals("feature", checkout.branch());
        assertNull(WorkshopRepo.remoteBranch(checkout), "a clone of origin's default branch, not of a branch origin lacks");
    }

    @Test
    void aShallowCloneIsNeverOfferedAsACopyOfItsCommits() throws Exception {
        var full = tmp.resolve("full");
        git(tmp, "init", "-q", "-b", "main", full.toString());
        git(full, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "first");
        git(full, "-c", "user.name=t", "-c", "user.email=t@t", "commit", "-q", "--allow-empty", "-m", "second");
        var shallow = tmp.resolve("shallow");
        git(tmp, "clone", "-q", "--depth", "1", "file://" + full, shallow.toString());
        checkout = WorkshopRepo.detect(shallow);
        agent = this::stage;
        reviews.add(applies());

        var run = run("20-shallow", options());

        assertTrue(checkout.shallow());
        assertFalse(run.text().contains("Copy its commits"), "a bundle of a shallow history does not clone: " + run.text());
        assertTrue(run.text().contains("starts without a repository"), run.text());
        assertTrue(attached.getFirst().startsWith("cd ~ && "), attached.getFirst());
    }

    private static void git(Path dir, String... args) {
        var command = new ArrayList<>(List.of("git", "-C", dir.toString()));
        command.addAll(List.of(args));
        var outcome = Subprocess.command(command).timeout(Duration.ofSeconds(30)).noInput().capture(4096, 4096).run();
        assertTrue(outcome instanceof Subprocess.Outcome.Exited e && e.code() == 0, () -> String.join(" ", command) + ": " + outcome);
    }

    /**
     * A built template's agent is read from the tools its definitions list: a tool given no
     * parameters, such as {@code claude} in the example template, is absent from the build
     * source's tool instances.
     */
    @Test
    void aTemplateListingItsAgentWithoutParametersIsAnAgentTemplate() {
        var def = new ImageDef();
        def.setName("tpl-agent");
        def.setTools(List.of(new dev.incusspawn.tool.ToolDef.ToolRef("claude")));
        var source = new dev.incusspawn.config.BuildSource(Map.of("tpl-agent", def), Map.of(), Map.of(), Map.of());
        var daemon = new dev.incusspawn.incus.FakeIncusDaemon().container("tpl-agent", Map.of(
                dev.incusspawn.incus.Metadata.TYPE, dev.incusspawn.incus.Metadata.TYPE_BASE,
                dev.incusspawn.incus.Metadata.BUILD_SOURCE, source.toJson()));
        var launch = new WorkshopLaunch(store, ScriptedPrompts.lines()) {
            @Override dev.incusspawn.incus.IncusClient incus() { return daemon.client(); }
        };

        var tools = launch.builtTemplates().get("tpl-agent").tools();

        assertEquals(WorkshopAgent.CLAUDE, WorkshopAgent.of(tools, null), String.valueOf(tools));
    }

    // ── --verify-builds ──────────────────────────────────────────────────────

    static WorkshopLaunch.Options verifying(String from) {
        return new WorkshopLaunch.Options(null, null, from, null, true);
    }

    /** A built VM template with the nested isx and Claude Code, beside the plain tpl-agent. */
    void builtNestedTemplate() {
        built.put("tpl-workshop-vm", Set.of("claude", "gh", WorkshopNested.TOOL));
        vms = Set.of("tpl-workshop-vm");
    }

    @Test
    void verifyBuildsIsRefusedOnMacOSBeforeAnythingIsAskedOrMade() throws Exception {
        macOS = true;
        builtNestedTemplate();
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-api.yaml"), "name: tpl-api\nparent: tpl-minimal\n");

        var run = run("30-verify-builds-macos", verifying(null));

        assertEquals(1, run.exit());
        assertTrue(run.text().contains("which isx on macOS cannot run"), run.text());
        assertFalse(run.text().contains("What may the agent read?"), "refused before the first question");
        assertTrue(branched.isEmpty());
        assertTrue(store.listSessions().isEmpty(), "no session is made");
        assertFalse(askedAboutVms);
    }

    @Test
    void verifyBuildsOnAHostThatCannotRunVirtualMachinesSaysWhy() throws Exception {
        runsVms = java.util.Optional.of(false);

        var run = run("31-verify-builds-no-kvm", verifying(null));

        assertEquals(1, run.exit());
        assertTrue(run.text().contains("which this host cannot run"), run.text());
        assertTrue(run.text().contains("/dev/kvm"), run.text());
        assertTrue(branched.isEmpty());
        assertTrue(store.listSessions().isEmpty());
    }

    @Test
    void verifyBuildsWithoutAFittingTemplateOffersTheDefinitionToBuild() throws Exception {
        // tpl-agent has an agent but is a container, and a VM without the nested isx does not fit either
        built.put("tpl-plain-vm", Set.of("claude"));
        vms = Set.of("tpl-plain-vm");
        writeAgentTemplate();

        var run = run("32-verify-builds-no-template", verifying(null), "n");

        assertEquals(1, run.exit());
        assertTrue(run.text().contains("type: vm"), run.text());
        assertTrue(run.text().contains("  - nested-isx"), run.text());
        assertTrue(run.text().contains("isx build tpl-workshop-vm"), run.text());
        assertTrue(branched.isEmpty());
        // The offered definition is one isx accepts
        var def = dev.incusspawn.config.ImageDef.parseYaml(WorkshopNested.definition());
        assertEquals("vm", def.getType());
        assertEquals("tpl-agent", def.getParent());
    }

    /** At a terminal, --verify-builds offers to write and build the template it needs, then goes on (#3481). */
    @Test
    void verifyBuildsOffersToWriteAndBuildItsTemplateAndThenContinues() throws Exception {
        writeAgentTemplate();
        var run = run("44-verify-builds-offer", verifying(null), "y", "", "3");

        assertEquals(0, run.exit());
        var file = ImageDef.userImagesDir().resolve("tpl-workshop-vm.yaml");
        assertEquals(WorkshopNested.definition() + "\n", Files.readString(file));
        assertEquals(List.of("tpl-workshop-vm"), builtByLaunch);
        assertTrue(branched.getFirst().startsWith("tpl-workshop-vm -> "), branched.toString());
    }

    /** A template the workshop refuses is refused before the offer, whose build takes minutes. */
    @Test
    void verifyBuildsRefusesTheNamedTemplateBeforeOfferingToBuild() throws Exception {
        writeAgentTemplate();
        projectFiles = Map.of("tpl-proj", tmp.resolve("tpl-proj.yaml"));

        var run = run("85-verify-builds-project-local", new WorkshopLaunch.Options("tpl-proj", null, null, null, true));

        assertEquals(1, run.exit());
        assertTrue(run.text().contains("template 'tpl-proj' belongs to this project."), run.text());
        assertTrue(builtByLaunch.isEmpty());
    }

    /** A file that does not load is there all the same, so writing it is never offered. */
    @Test
    void verifyBuildsNamesATemplateFileThatDoesNotLoadRatherThanOfferingToWriteIt() throws Exception {
        writeAgentTemplate();
        for (var broken : List.of("tpl-workshop-vm", "tpl-agent")) {
            var file = ImageDef.userImagesDir().resolve(broken + ".yaml");
            Files.writeString(file, "name: " + broken + "\npackages: [\n");

            var run = run("49-verify-builds-broken-" + broken, verifying(null));

            assertRefused(run);
            assertTrue(run.text().contains("the file of template '" + broken + "' could not be loaded."), run.text());
            Files.delete(file);
        }
    }

    /** Without tpl-agent, which the written definition builds on, nothing is offered to write. */
    @Test
    void verifyBuildsWithoutTplAgentDoesNotOfferToWriteItsTemplate() throws Exception {
        var run = run("46-verify-builds-no-parent", verifying(null));

        assertEquals(1, run.exit());
        assertFalse(Files.exists(ImageDef.userImagesDir().resolve("tpl-workshop-vm.yaml")));
        assertTrue(builtByLaunch.isEmpty());
        assertTrue(run.text().contains("isx build tpl-workshop-vm"), run.text());
    }

    /** A person's tpl-agent, as init writes it, which tpl-workshop-vm builds on. */
    private static void writeAgentTemplate() throws IOException {
        Files.createDirectories(ImageDef.userImagesDir());
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-agent.yaml"), "name: tpl-agent\nparent: tpl-minimal\ntools:\n  - claude\n");
    }

    @Test
    void verifyBuildsWithItsTemplateWrittenOffersOnlyTheBuild() throws Exception {
        writeAgentTemplate();
        var yaml = "name: tpl-workshop-vm\nparent: tpl-agent\ntype: vm\ntools:\n  - nested-isx\n";
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-workshop-vm.yaml"), yaml);

        var run = run("45-verify-builds-offer-build", verifying(null), "n");

        assertEquals(1, run.exit());
        assertTrue(run.text().contains("Build tpl-workshop-vm now?"), run.text());
        assertEquals(yaml, Files.readString(ImageDef.userImagesDir().resolve("tpl-workshop-vm.yaml")), "the person's file is left as it was");
        assertTrue(builtByLaunch.isEmpty());
    }

    /** A tpl-workshop-vm of the person's that would not fit once built is refused as such, never built first. */
    @Test
    void verifyBuildsRefusesAWrittenTemplateThatWouldNotFitBeforeBuildingIt() throws Exception {
        writeAgentTemplate();
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-workshop-vm.yaml"), "name: tpl-workshop-vm\nparent: tpl-agent\ntype: vm\n");

        var run = run("47-verify-builds-written-unfit", verifying(null));

        assertEquals(1, run.exit());
        assertTrue(run.text().contains("template 'tpl-workshop-vm' does not install nested-isx."), run.text());
        assertFalse(run.text().contains("Build tpl-workshop-vm now?"), run.text());
        assertTrue(builtByLaunch.isEmpty());
    }

    @Test
    void verifyBuildsRefusesAContainerOrATemplateWithoutTheNestedIsxNamedWithFrom() throws Exception {
        builtNestedTemplate();
        built.put("tpl-plain-vm", Set.of("claude"));
        vms = Set.of("tpl-workshop-vm", "tpl-plain-vm");

        var container = run("33-verify-builds-from-container", verifying("tpl-agent"));
        assertEquals(1, container.exit());
        assertTrue(container.text().contains("template 'tpl-agent' is not a VM"), container.text());
        assertTrue(container.text().contains("Template 'tpl-workshop-vm' fits: pass --from tpl-workshop-vm."), container.text());
        assertFalse(container.text().contains("Save this as"), "a fitting template is not built again: " + container.text());

        var plain = run("34-verify-builds-from-plain-vm", verifying("tpl-plain-vm"));
        assertEquals(1, plain.exit());
        assertTrue(plain.text().contains("does not install nested-isx"), plain.text());
        assertTrue(branched.isEmpty());
    }

    /** Another template that fits is neither taken nor suggested: --verify-builds starts from its own alone (#3520). */
    @Test
    void verifyBuildsNeitherTakesNorNamesAnotherTemplateThatFits() throws Exception {
        built.put("tpl-codex-vm", Set.of("codex", WorkshopNested.TOOL));
        vms = Set.of("tpl-codex-vm");
        writeAgentTemplate();

        var plain = run("48-verify-builds-other-fits", verifying(null), "n");
        assertRefused(plain);
        assertTrue(plain.text().contains("isx can write tpl-workshop-vm"), plain.text());
        assertFalse(plain.text().contains("tpl-codex-vm"), plain.text());

        var refused = run("41-verify-builds-from-other-fits", verifying("tpl-agent"));
        assertRefused(refused);
        assertTrue(refused.text().contains("Save this as tpl-workshop-vm.yaml in"), refused.text());
        assertFalse(refused.text().contains("tpl-codex-vm"), refused.text());
    }

    @Test
    void aFromRefusalWithoutAFittingTemplateOffersTheDefinitionToBuild() throws Exception {
        var run = run("40-verify-builds-from-container-none-fits", verifying("tpl-agent"));

        assertEquals(1, run.exit());
        assertTrue(run.text().contains("Save this as tpl-workshop-vm.yaml in"), run.text());
    }

    @Test
    void verifyBuildsBranchesTheNestedTemplateAndPointsItsIsxAtTheWorkshopsAccounts() throws Exception {
        builtNestedTemplate();
        Files.createDirectories(dev.incusspawn.Environment.configDir());
        Files.writeString(dev.incusspawn.Environment.configDir().resolve("config.yaml"), "github:\n  token: \"ghp_x\"\n");
        config = SpawnConfig.load();

        var run = run("35-verify-builds", verifying(null), "3");

        assertEquals(0, run.exit());
        assertTrue(branched.getFirst().startsWith("tpl-workshop-vm -> "), "not tpl-agent, which is a container: " + branched);
        assertEquals(1, readScripts.size());
        var script = readScripts.getFirst();
        assertTrue(script.contains("isx list --format=plain"), script);
        assertTrue(script.contains("isx account default 'github=inherit'"), "the namespace the host has an account for: " + script);
        assertFalse(script.contains("ghp_x"), "the credential never reaches the instance");
        assertFalse(script.contains("'claude=inherit'"), "a namespace without an account has nothing to inherit: " + script);
        assertTrue(brief().contains("Builds: this instance runs an isx and an Incus of its own"), brief());
        assertTrue(brief().contains("isx build <name>"), "the verify-builds playbook is in the brief: " + brief());
    }

    @Test
    void theNestedIsxInheritsEachNamespaceTheHostHasAnAccountFor() {
        var script = WorkshopNested.guestScript(List.of("claude", "github"));

        assertTrue(script.contains("isx account default 'claude=inherit'"), script);
        assertTrue(script.contains("isx account default 'github=inherit'"), script);
        // isx not answering, or its proxy not starting, stops the script before any default is written
        assertTrue(script.indexOf("isx list") < script.indexOf("isx proxy install"), script);
        assertTrue(script.indexOf("isx proxy install") < script.indexOf(WorkshopNested.READY), script);
        assertTrue(script.indexOf(WorkshopNested.READY) < script.indexOf("isx account default"), script);
    }

    @Test
    void theNestedIsxsAnswerIsReadForWhatItSaysAlone() {
        var outcome = WorkshopNested.Outcome.of("noise\n" + WorkshopNested.READY + "\n"
                + WorkshopNested.NOT_INHERITED + "github\n" + WorkshopNested.NOT_INHERITED + "$(touch /tmp/x)\n");

        assertTrue(outcome.ready());
        assertEquals(List.of("github"), outcome.notInherited(), "a line that names no namespace is dropped");
        assertFalse(WorkshopNested.Outcome.of("isx is not installed").ready());
    }

    @Test
    void aNestedIsxThatDoesNotAnswerIsWarnedOfAndTheWorkshopGoesOnWithoutIt() throws Exception {
        builtNestedTemplate();
        nestedAnswer = new String[] {"", "isx is not installed in this instance"};

        var run = run("36-verify-builds-not-ready", verifying(null), "3");

        assertEquals(0, run.exit());
        assertTrue(run.text().contains("The agent cannot build there"), run.text());
        assertFalse(brief().contains("Builds: this instance runs an isx"), "the brief does not promise a build it cannot run");
        assertEquals(1, attached.size());
    }

    @Test
    void anExecThatFailsForTheNestedIsxLeavesAPlainWorkshop() throws Exception {
        builtNestedTemplate();
        nestedThrows = new dev.incusspawn.incus.IncusException("the agent is not answering");

        var run = run("38-verify-builds-exec-fails", verifying(null), "3");

        assertEquals(0, run.exit());
        assertTrue(run.text().contains("The isx inside the instance does not answer."), run.text());
        assertFalse(brief().contains("Builds: this instance runs an isx"), brief());
        assertEquals(1, attached.size(), "the agent still starts");
    }

    @Test
    void aSetupCutOffAfterIsxAnsweredWarnsOfEveryNamespaceItWasToSet() throws Exception {
        builtNestedTemplate();
        Files.createDirectories(dev.incusspawn.Environment.configDir());
        Files.writeString(dev.incusspawn.Environment.configDir().resolve("config.yaml"), "github:\n  token: \"ghp_x\"\n");
        config = SpawnConfig.load();
        nestedAnswer = new String[] {WorkshopNested.READY + "\n", "it did not finish in time"};

        var run = run("39-verify-builds-cut-off", verifying(null), "3");

        assertTrue(run.text().contains("did not take 'inherit' for: github."), run.text());
        assertTrue(brief().contains("Builds: this instance runs an isx"), "isx answered, so the agent can build: " + brief());
    }

    @Test
    void withoutVerifyBuildsTheNestedTemplateIsNotPreferredAndNothingIsRunForIt() throws Exception {
        builtNestedTemplate();

        run("37-no-verify-builds", options(), "3");

        assertTrue(branched.getFirst().startsWith("tpl-agent -> "), branched.toString());
        assertTrue(readScripts.isEmpty());
        assertFalse(brief().contains("Builds:"), brief());
    }

    @Test
    void builtTemplatesReadWhetherATemplateIsAVirtualMachineFromTheListing() {
        var daemon = new dev.incusspawn.incus.FakeIncusDaemon()
                .instance("tpl-vm", "virtual-machine", "Stopped", Map.of(
                        dev.incusspawn.incus.Metadata.TYPE, dev.incusspawn.incus.Metadata.TYPE_BASE))
                .container("tpl-ct", Map.of(dev.incusspawn.incus.Metadata.TYPE, dev.incusspawn.incus.Metadata.TYPE_BASE));
        var launch = new WorkshopLaunch(store, ScriptedPrompts.lines()) {
            @Override dev.incusspawn.incus.IncusClient incus() { return daemon.client(); }
        };

        var listed = launch.builtTemplates();

        assertTrue(listed.get("tpl-vm").vm());
        assertFalse(listed.get("tpl-ct").vm());
    }

    // ── the failure report ───────────────────────────────────────────────────

    static WorkshopLaunch.Options withReport(String target) {
        return new WorkshopLaunch.Options(target, null, null, null, false, true);
    }

    static void saveReport(String template) throws IOException {
        var file = dev.incusspawn.Environment.buildFailureLogFile(template);
        Files.createDirectories(file.getParent());
        Files.writeString(file, "Build failed for " + template + ": make exited with 2\n");
    }

    /** What the instance was given as a failure report, or null. */
    String givenReport() {
        return stdins.entrySet().stream().filter(e -> e.getKey().contains("BUILD_FAILURE-"))
                .map(e -> new String(e.getValue(), StandardCharsets.UTF_8)).findFirst().orElse(null);
    }

    @Test
    void enterShowsTheReportAndAsksAgainThenTheAgentIsGivenIt() throws Exception {
        saveReport("tpl-app");

        var run = run("70-report-shown-then-given", withReport("tpl-app"), "", "2", "3");

        assertEquals(2, run.text().split("What should isx do with the report", -1).length - 1, run.text());
        assertTrue(run.text().contains("Build failed for tpl-app: make exited with 2"), run.text());
        assertEquals("Build failed for tpl-app: make exited with 2\n", givenReport());
        assertTrue(brief().contains("its report is at ~/BUILD_FAILURE-tpl-app.txt. " + WorkshopFailure.AS_DATA), brief());
        assertTrue(attached.getFirst().contains(WorkshopLaunch.REPORT_KICKOFF), attached.getFirst());
    }

    /** The report is that of the template the person means (#3475), which the agent is told to read beside it. */
    @Test
    void theReportIsOfTheTemplateACloseNameStandsFor() throws Exception {
        writeTambouiOnTplAgent();
        saveReport("tpl-tamboui");

        run("87-report-of-the-close-name", withReport("tpl-tambui"), "", "", "2", "3");

        assertEquals("Build failed for tpl-tamboui: make exited with 2\n", givenReport());
        assertTrue(brief().contains("Start by reading the failure report and the template, then tell the user why"), brief());
    }

    @Test
    void aDeclinedReportIsNeitherWrittenNorInTheBrief() throws Exception {
        saveReport("tpl-app");

        run("71-report-declined", withReport("tpl-app"), "3", "3");

        assertNull(givenReport());
        assertFalse(brief().contains("BUILD_FAILURE"), brief());
        assertTrue(attached.getFirst().contains(WorkshopLaunch.KICKOFF), attached.getFirst());
    }

    /** The instance is there by then, so stopping takes it away again (#3602). */
    @Test
    void endOfInputAtTheReportQuestionLeavesNothingBehind() throws Exception {
        saveReport("tpl-app");

        var run = run("111-report-end-of-input", withReport("tpl-app"), (String) null);

        assertEquals(1, run.exit());
        assertEquals(List.of(), attached);
        assertEquals(branched.size(), destroyed.size(), destroyed.toString());
        assertEquals(List.of(), store.listSessions());
        assertTrue(run.text().contains("Workshop ended"), run.text());
    }

    /** Renamed while the report was read, only its session leads back to the instance (#3821). */
    @Test
    void endOfInputAtTheReportQuestionKeepsTheSessionOfARenamedInstance() throws Exception {
        saveReport("tpl-app");
        whileBranching = session -> renamedTo = "my-workshop";

        var run = run("114-report-end-of-input-renamed", withReport("tpl-app"), (String) null);

        assertEquals(1, run.exit());
        assertEquals(List.of(), destroyed);
        assertTrue(run.text().contains("isx workshop --resume my-workshop"), run.text());
        assertFalse(run.text().contains("Workshop ended"), run.text());
        assertEquals(1, store.listSessions().size());
    }

    /** On a return the agent has a conversation to lose, so stopping keeps it, as at the menu before it (#3602). */
    @Test
    void endOfInputAtTheReportQuestionOfAReturnKeepsTheWorkshop() throws Exception {
        aBuildFailsInTheReview();

        var run = run("112-returned-report-end-of-input", options(), "1", null);

        assertEquals(0, run.exit());
        assertEquals(1, attached.size(), attached.toString());
        assertEquals(List.of(), destroyed);
        assertEquals(1, store.listSessions().size());
        assertTrue(run.text().contains("is kept"), run.text());
    }

    /** That question may be open for long too, so the instance is read after it (#3821). */
    @Test
    void anInstanceGoneWhileTheReportOfAReturnIsAskedAboutIsNotCalledKept() throws Exception {
        aBuildFailsInTheReview();
        standingAfterQuestion = WorkshopLaunch.Standing.GONE;

        var run = run("113-gone-at-the-returned-report", options(), "1", null);

        assertEquals(0, run.exit());
        assertTrue(run.text().contains("no longer exists"), run.text());
        assertFalse(run.text().contains("is kept"), run.text());
        assertEquals(List.of(), destroyed);
    }

    @Test
    void aMissingReportIsSaidAndTheWorkshopStartsWithoutIt() throws Exception {
        var run = run("72-no-report", withReport("tpl-app"), "3");

        assertTrue(run.text().contains("isx has no failure report of tpl-app"), run.text());
        assertEquals(1, attached.size());
        assertNull(givenReport());
    }

    @Test
    void aReportOlderThanTheLastBuildIsNotOffered() throws Exception {
        saveReport("tpl-app");
        lastBuilt = java.time.Instant.now().plusSeconds(60);

        var run = run("73-report-out-of-date", withReport("tpl-app"), "3");

        assertTrue(run.text().contains("The failure report of tpl-app is out of date"), run.text());
        assertNull(givenReport());
    }

    @Test
    void theOptionWithoutATemplateIsRefusedBeforeAnything() throws Exception {
        var run = run("74-report-without-template", withReport(null));

        assertEquals(1, run.exit());
        assertTrue(branched.isEmpty());
    }

    /** The return after a failed build offers its report once, and Claude Code goes on with a message that names it. */
    @Test
    void aReturnAfterAFailedBuildOffersItsReportOnce() throws Exception {
        saveReport("tpl-web");
        var runs = new int[1];
        agent = session -> { if (runs[0]++ == 0) stage(session); };
        reviews.add(session -> {
            launched.addFailedBuilds(List.of("tpl-web"));
            return takesAll(WorkshopReview.Outcome.BUILD_FAILED).run(session);
        });

        run("75-failed-build-returned", options(), "1", "2", "1", "3");

        assertEquals(3, attached.size(), attached.toString());
        assertNotNull(givenReport());
        assertTrue(attached.get(1).contains("~/BUILD_FAILURE-tpl-web.txt"), attached.get(1));
        assertFalse(attached.get(2).contains("BUILD_FAILURE"), "offered once: " + attached.get(2));
    }

    /** A workshop gone back to offers the report of a build that fails in its review, as the first launch does. */
    @Test
    void aResumedWorkshopOffersTheReportOfAFailedBuildToo() throws Exception {
        run("84-kept", options(), "2");
        attached.clear();
        aBuildFailsInTheReview();

        resume("85-resumed-failed-build", store.listSessions().getFirst(), "1", "2", "3");

        assertNotNull(givenReport());
        assertEquals(2, attached.size(), attached.toString());
        assertTrue(attached.get(1).contains("~/BUILD_FAILURE-tpl-web.txt"), attached.get(1));
    }

    /** A pick whose build failed leaves proposals: the review comes back, with its return, rather than ending the workshop. */
    @Test
    void aFailedBuildThatLeavesProposalsShowsTheReviewAgain() throws Exception {
        var runs = new int[1];
        agent = session -> { if (runs[0]++ == 0) stage(session); };
        reviews.add(session -> WorkshopReview.Outcome.BUILD_FAILED);
        reviews.add(session -> WorkshopReview.Outcome.RETURN);
        reviews.add(applies());

        run("76-failed-pick", options());

        assertEquals(2, attached.size(), attached.toString());
    }

    /** A later pick that builds neither ends the workshop nor drops the earlier failure's report. */
    @Test
    void aFailedBuildIsStillOfferedAfterALaterPickBuilds() throws Exception {
        saveReport("tpl-web");
        var runs = new int[1];
        agent = session -> { if (runs[0]++ == 0) stage(session); };
        reviews.add(session -> {
            launched.addFailedBuilds(List.of("tpl-web"));
            return WorkshopReview.Outcome.BUILD_FAILED;
        });
        reviews.add(session -> {
            launched.addFailedBuilds(List.of());
            return applies().run(session);
        });

        run("77-failed-pick-then-built", options(), "1", "2", "3");

        assertEquals(2, attached.size(), attached.toString());
        assertTrue(attached.get(1).contains("~/BUILD_FAILURE-tpl-web.txt"), attached.get(1));
    }

    /** A read request put off leaves nothing for the review to act on: the menu offers the return, and the report with it. */
    @Test
    void aFailedBuildWithAReadRequestPutOffStillOffersTheReturn() throws Exception {
        aBuildFailsInTheReview();
        var stages = agent;
        var asked = new boolean[1];
        agent = session -> {
            stages.run(session);
            if (asked[0]) return;
            asked[0] = true;
            store.recordPendingRead(session, new dev.incusspawn.workshop.WorkshopManifest.PendingReadRequest(
                    DefinitionKind.TEMPLATE, "tpl-own", "user", "/home/me/tpl-own.yaml", "to extend it", java.time.Instant.now()));
        };

        var run = run("82-failed-build-read-put-off", options(), "1", "2", "");

        assertTrue(run.text().contains("Only read requests are still waiting. What now?"), run.text());
        assertEquals(2, attached.size(), attached.toString());
        assertTrue(attached.get(1).contains("~/BUILD_FAILURE-tpl-web.txt"), attached.get(1));
    }

    /** A review whose one build, of tpl-web, failed and left nothing staged. */
    void aBuildFailsInTheReview() throws IOException {
        saveReport("tpl-web");
        var runs = new int[1];
        agent = session -> { if (runs[0]++ == 0) stage(session); };
        reviews.add(session -> {
            applies().run(session);
            launched.addFailedBuilds(List.of("tpl-web"));
            return WorkshopReview.Outcome.BUILD_FAILED;
        });
    }

    /** Someone may stop the instance during the review: it is started before the report is written to it. */
    @Test
    void theInstanceIsReadiedBeforeAReturnWritesTheReport() throws Exception {
        aBuildFailsInTheReview();

        run("78-return-readies-first", options(), "1", "2", "3");

        assertEquals(List.of("attach", "ready", "report", "attach"), steps);
    }

    @Test
    void aReportThatCannotBeWrittenOnAReturnIsAWarningAndTheAgentOpens() throws Exception {
        aBuildFailsInTheReview();
        reportThrows = new dev.incusspawn.incus.IncusException("Instance is not running");

        var run = run("79-return-report-not-written", options(), "1", "2", "3");

        assertEquals(0, run.exit());
        assertTrue(run.text().contains("The failure report could not be written to the instance."), run.text());
        assertEquals(2, attached.size(), attached.toString());
        assertFalse(attached.get(1).contains("BUILD_FAILURE"), attached.get(1));
    }

    @Test
    void anInstanceDestroyedBeforeAReturnGivesTheReportIsSaidToBeGone() throws Exception {
        aBuildFailsInTheReview();
        readies = false;
        var review = reviews.poll();
        reviews.add(session -> {
            var outcome = review.run(session);
            instanceGone = true;
            return outcome;
        });

        var run = run("80-return-instance-gone", options(), "1", "2");

        assertEquals(1, run.exit());
        assertTrue(run.text().contains("no longer exists, and its agent with it."), run.text());
        assertEquals(List.of("attach", "ready"), steps);
    }

    /** Nobody is told how to come back to an instance that another isx is destroying. */
    @Test
    void anInstanceBeingDestroyedBeforeAReturnGivesTheReportIsSaidToBeEnded() throws Exception {
        aBuildFailsInTheReview();
        readies = false;
        var review = reviews.poll();
        reviews.add(session -> {
            var outcome = review.run(session);
            instanceEnding = true;
            return outcome;
        });

        var run = run("83-return-instance-ending", options(), "1", "2");

        assertEquals(1, run.exit());
        assertTrue(run.text().contains("was ended in another terminal."), run.text());
        assertFalse(run.text().contains("is kept."), run.text());
        assertEquals(List.of("attach", "ready"), steps);
    }

    /** The branch asks for a missing account, and a person who has none is not asked to read a report first. */
    @Test
    void theReportIsAskedAboutOnlyOnceTheInstanceIsThere() throws Exception {
        saveReport("tpl-app");
        branches = false;

        var run = run("81-no-branch-no-report-question", withReport("tpl-app"));

        assertEquals(1, run.exit());
        assertFalse(run.text().contains("What should isx do with the report?"), run.text());
    }

    /** A branch can fail after its copy, and an instance without its session is one nothing leads to. */
    @Test
    void aFailedBranchLeavesNeitherItsInstanceNorItsSession() throws Exception {
        branches = false;

        assertEquals(1, run("103-failed-branch", options()).exit());

        assertEquals(1, destroyed.size(), destroyed.toString());
        assertEquals(List.of(), store.listSessions());
    }

    /** Incus may still be copying it, and one deleted meanwhile can be one it no longer deletes. */
    @Test
    void anInstanceWhoseCopyWasNotSeenToEndIsKeptWithItsSession() throws Exception {
        copyAnswerLost = true;

        var run = run("106-copy-answer-lost", options());

        assertEquals(1, run.exit());
        assertEquals(List.of(), destroyed);
        assertEquals(1, store.listSessions().size());
        assertTrue(run.text().contains("--discard"), run.text());
    }

    // ── an exit while the workshop is set up (#3603) ─────────────────────────

    /** Runs a workshop whose exit hook is recorded, not the JVM's; 130 when it stopped because isx exits. */
    private Run interrupted(String name, java.util.function.Consumer<Thread> onHook, String... answers) throws Exception {
        var real = RemovedAtExit.exitHooks;
        RemovedAtExit.exitHooks = onHook::accept;
        try {
            return transcript(name, "", launch -> {
                try {
                    return launch.run(options());
                } catch (RemovedAtExit.Exiting exiting) {
                    return 130;
                }
            }, answers);
        } finally {
            RemovedAtExit.exitHooks = real;
        }
    }

    private static void exit(Thread hook) {
        hook.start();
        try {
            assertTrue(hook.join(Duration.ofSeconds(20)), "the hook did not end");
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private void assertRemovedAndSaid(Run run) throws IOException {
        assertEquals(130, run.exit());
        assertEquals(List.of(), store.listSessions());
        assertEquals(List.of(), attached);
        assertTrue(run.text().contains("Interrupted before the agent started."), run.text());
        assertTrue(run.text().contains("Workshop ended"), run.text());
        assertFalse(run.text().contains("is kept"), run.text());
    }

    private static void await(String what, dev.incusspawn.util.Eventually.Condition condition) {
        try {
            dev.incusspawn.util.Eventually.await(what, condition);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }

    /** An instance deleted while Incus copies it can be left in a state Incus no longer deletes. */
    @Test
    void anExitDuringTheCopyDestroysTheInstanceOnlyOnceItIsCopied() throws Exception {
        var hooks = new ArrayList<Thread>();
        var destroyedWhileCopying = new ArrayList<String>();
        whileCopying = () -> {
            hooks.getFirst().start();
            await("the hook waits for the removal", () -> hooks.getFirst().getState() == Thread.State.TIMED_WAITING);
            await("the removal waits for the copy", () -> Thread.getAllStackTraces().keySet().stream()
                    .anyMatch(t -> t.getName().equals("isx-workshop-setup-removal") && t.getState() == Thread.State.TIMED_WAITING));
            destroyedWhileCopying.addAll(destroyed);
        };
        whileBranching = session -> fail("the branch went on after the copy");

        var run = interrupted("100-exit-while-copying", hooks::add);

        assertRemovedAndSaid(run);
        assertEquals(List.of(), destroyedWhileCopying);
        assertEquals(1, destroyed.size(), destroyed.toString());
    }

    @Test
    void anExitWhileTheInstanceStartsDoesNotWaitForTheStart() throws Exception {
        var hooks = new ArrayList<Thread>();
        whileBranching = session -> {
            hooks.getFirst().start();
            await("the hook destroys the instance", () -> !destroyed.isEmpty());
        };

        assertRemovedAndSaid(interrupted("104-exit-while-starting", hooks::add));
    }

    @Test
    void anExitWhileTheInstanceIsReadiedDestroysItAndEndsTheSession() throws Exception {
        var hooks = new ArrayList<Thread>();
        whileInGuest = () -> exit(hooks.getFirst());

        var run = interrupted("101-exit-while-readying", hooks::add);

        assertRemovedAndSaid(run);
        assertEquals(1, destroyed.size(), destroyed.toString());
    }

    /** Trying again would find the same instance, so the exit does not wait for its limit (#3821). */
    @Test
    void anExitLeavesARenamedInstanceAndItsSessionAtOnce() throws Exception {
        var hooks = new ArrayList<Thread>();
        var passes = new java.util.concurrent.atomic.AtomicInteger();
        whileRemoving = passes::incrementAndGet;
        var entriesRemoved = new java.util.concurrent.atomic.AtomicInteger();
        whileBranching = session -> launched.addingHostEntries(entriesRemoved::incrementAndGet);
        var bundles = store.stagingRoot().resolve("bundles");
        whileInGuest = () -> {
            renamedTo = "my-workshop";
            try {
                // The host's copy of the repository, as it is while the instance reads it
                Files.createDirectories(bundles);
                Files.writeString(bundles.resolve("workshop-" + store.listSessions().getFirst().substring(0, 8) + ".bundle"), "commits");
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            exit(hooks.getFirst());
        };

        var run = interrupted("115-exit-of-a-renamed-instance", hooks::add);

        assertEquals(130, run.exit());
        assertEquals(1, passes.get(), "another pass would find the same");
        assertEquals(1, entriesRemoved.get(), "the host's entries under the old name lead nowhere");
        try (var left = Files.list(bundles)) {
            assertEquals(List.of(), left.toList(), "nothing deletes the host's copy of the repository later");
        }
        assertEquals(List.of(), destroyed);
        assertEquals(1, store.listSessions().size());
        assertTrue(run.text().contains("it was renamed to my-workshop"), run.text());
        assertFalse(run.text().contains("Workshop ended"), run.text());
    }

    /** herdr, hc or Rex may be told of the instance on another thread, after the destroy removed it from them. */
    @Test
    void anExitRemovesTheInstanceFromHostToolsAgainOnceItIsDestroyed() throws Exception {
        var hooks = new ArrayList<Thread>();
        var destroyedBefore = new ArrayList<String>();
        whileBranching = session -> launched.addingHostEntries(() -> destroyedBefore.addAll(destroyed));
        whileInGuest = () -> exit(hooks.getFirst());

        assertRemovedAndSaid(interrupted("107-exit-while-host-tools-are-told", hooks::add));

        assertEquals(destroyed, destroyedBefore);
    }

    /** The branch writes its SSH entry while it starts, which can be after the destroy removed it. */
    @Test
    void anExitWhileTheInstanceStartsRemovesWhatTheBranchStillAddsToTheHost() throws Exception {
        var hooks = new ArrayList<Thread>();
        var host = new java.util.concurrent.CopyOnWriteArrayList<String>();
        whileBranching = session -> {
            launched.addingHostEntries(() -> host.add("removed"));
            hooks.getFirst().start();
            await("the hook destroys the instance", () -> !destroyed.isEmpty());
            await("the removal waits for the branch", () -> !host.isEmpty() || Thread.getAllStackTraces().keySet().stream()
                    .anyMatch(t -> t.getName().equals("isx-workshop-setup-removal") && t.getState() == Thread.State.TIMED_WAITING));
            host.add("added");
        };

        assertRemovedAndSaid(interrupted("109-exit-before-the-host-entries", hooks::add));

        assertEquals(List.of("added", "removed"), host);
    }

    /** Incus stopped answering before the copy: there is no instance to keep the session for. */
    @Test
    void aBranchThatNeverAskedForItsCopyLeavesNoSessionAndAsksIncusNothing() throws Exception {
        copyNeverRequested = true;

        var run = run("108-copy-never-requested", options());

        assertEquals(1, run.exit());
        assertEquals(List.of(), destroyed);
        assertEquals(List.of(), store.listSessions());
        assertFalse(run.text().contains("is kept"), run.text());
    }

    @Test
    void anExitWhileAFailedBranchIsRemovedStillRemovesIt() throws Exception {
        branches = false;
        var hooks = new ArrayList<Thread>();
        whileRemoving = () -> {
            whileRemoving = () -> { };
            exit(hooks.getFirst());
        };

        var run = interrupted("105-exit-while-removing-a-failed-branch", hooks::add);

        assertRemovedAndSaid(run);
        assertFalse(destroyed.isEmpty());
    }

    @Test
    void anExitOnceTheAgentIsOpenLeavesItsInstanceAndItsSession() throws Exception {
        var hooks = new ArrayList<Thread>();
        agent = session -> exit(hooks.getFirst());

        var run = interrupted("102-exit-with-the-agent-open", hooks::add, "2");

        assertEquals(0, run.exit());
        assertEquals(List.of(), destroyed);
        assertEquals(1, store.listSessions().size());
    }

    @Test
    void aRenamedInstanceIsLeftAloneAndACopyCountsAsNoneLeft() throws Exception {
        var renamed = Metadata.newWorkshopSession();
        var copied = Metadata.newWorkshopSession();
        for (var session : List.of(renamed, copied)) {
            store.createSession(session, ReadTier.BUILTIN, "first-name", "tpl-agent", null, "claude", null);
            store.recordInstance(session, "first-name", "uuid-own");
        }
        var client = new FakeIncusDaemon().container("new-name", stamped(renamed, "uuid-own"))
                .container("a-copy", stamped(copied, "uuid-copy")).client();
        var launch = new WorkshopLaunch(store, null) {
            @Override IncusClient incus() { return client; }
            @Override boolean destroy(String instance) { return destroyed.add(instance); }
        };

        var left = assertThrows(RemovedAtExit.LeftAlone.class, () -> launch.destroyUnused("first-name", renamed),
                "only its session leads back to it");
        assertEquals("it was renamed to new-name", left.getMessage());
        assertTrue(launch.destroyUnused("first-name", copied));
        assertEquals(List.of(), destroyed);
    }

    @Test
    void onlyAnInstanceHoldingTheSessionIsDestroyedAsUnused() {
        var session = Metadata.newWorkshopSession();
        var client = new FakeIncusDaemon()
                .container("own", Map.of(Metadata.WORKSHOP_SESSION, session))
                .container("another", Map.of(Metadata.WORKSHOP_SESSION, Metadata.newWorkshopSession())).client();
        var launch = new WorkshopLaunch(store, null) {
            @Override IncusClient incus() { return client; }
            @Override boolean destroy(String instance) { return !destroyed.add(instance); }
        };

        assertTrue(launch.destroyUnused("missing", session));
        assertTrue(launch.destroyUnused("another", session));
        assertEquals(List.of(), destroyed);
        assertFalse(launch.destroyUnused("own", session), "a destroy that failed leaves it");
        assertEquals(List.of("own"), destroyed);
    }
}
