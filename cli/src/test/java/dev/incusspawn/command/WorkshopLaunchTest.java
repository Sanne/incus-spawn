package dev.incusspawn.command;

import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.ForcedAnsi;
import dev.incusspawn.util.Subprocess;
import dev.incusspawn.util.TerminalOutput;
import dev.incusspawn.workshop.StagingStore;
import dev.incusspawn.workshop.WorkshopManifest.DefinitionKind;
import dev.incusspawn.workshop.WorkshopManifest.ReadTier;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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
    final List<String> destroyed = new ArrayList<>();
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

    interface Review { WorkshopReview.Outcome run(String session) throws IOException; }
    interface Agent { void run(String session) throws IOException; }

    @BeforeEach
    void setUp() throws IOException {
        store = new StagingStore(tmp.resolve("staging"));
        Files.createDirectories(ImageDef.userImagesDir());
    }

    WorkshopLaunch launch(Prompts prompts) {
        return new WorkshopLaunch(store, prompts) {
            @Override SpawnConfig config() { return config; }
            @Override Path workingDirectory() { return tmp; }
            @Override WorkshopRepo.Checkout detectCheckout(Path dir) { return checkout; }
            @Override Map<String, WorkshopLaunch.Built> builtTemplates() {
                var listed = new LinkedHashMap<String, WorkshopLaunch.Built>();
                built.forEach((name, tools) -> listed.put(name, new WorkshopLaunch.Built(tools, vms.contains(name))));
                return listed;
            }
            @Override boolean macOS() { return macOS; }
            @Override java.util.Optional<Boolean> runsVirtualMachines() {
                askedAboutVms = true;
                return runsVms;
            }
            @Override String[] runAsAgentReading(String instance, String script, Duration limit) {
                readScripts.add(script);
                if (nestedThrows != null) throw nestedThrows;
                return nestedAnswer;
            }
            @Override boolean branch(String source, String instance, String session, String target) {
                branched.add(source + " -> " + instance);
                return true;
            }
            @Override String runAsAgent(String instance, String script, InputStream stdin, Duration limit) {
                scripts.add(script);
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
            @Override boolean attach(String instance, String command) {
                attached.add(command);
                try {
                    agent.run(store.listSessions().getFirst());
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
                return true;
            }
            @Override WorkshopReview.Outcome review(String session) throws IOException {
                return reviews.isEmpty() ? WorkshopReview.Outcome.LEFT : reviews.poll().run(session);
            }
            @Override boolean destroy(String instance) {
                destroyed.add(instance);
                return true;
            }
            @Override Iterable<ToolSetup> toolSetups() { return List.of(); }
            @Override void trustClone(String instance, WorkshopRepo.Choice handed) { trusted.add(handed.dir()); }
        };
    }

    record Run(int exit, String text) {}

    Run run(String name, WorkshopLaunch.Options options, String... answers) throws Exception {
        var scripted = ScriptedPrompts.lines(answers);
        var bytes = new ByteArrayOutputStream();
        var out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        var echoing = new InitTranscriptsTest.Echoing(scripted, out);
        int exit;
        try (var ansi = ForcedAnsi.on(); var bound = BuildOutput.bind(TerminalOutput.to(out, out))) {
            out.println("⟪isx workshop: " + name + "⟫");
            exit = launch(echoing).run(options);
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
        var run = run("02-local-snapshot", options(), "1", "");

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

        var run = run("03-repo-option", new WorkshopLaunch.Options("tpl-quarkus", "git@github.com:quarkusio/quarkus.git", null, null), "");

        assertEquals(0, run.exit());
        assertFalse(run.text().contains("What should the workshop work on?"), run.text());
        assertTrue(scripts.getFirst().contains("'https://github.com/quarkusio/quarkus.git' \"$HOME/workspace/quarkus\""), scripts.getFirst());
        assertTrue(brief().contains("Goal: the template 'tpl-quarkus', new or improved."), brief());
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
        var run = run("05-no-checkout", options(), "");

        assertEquals(0, run.exit());
        assertFalse(run.text().contains("Git checkout"), run.text());
        assertTrue(scripts.stream().noneMatch(s -> s.contains("git clone")));
        assertTrue(attached.getFirst().startsWith("cd ~ && claude '"), attached.getFirst());
        assertTrue(brief().contains("Repository: none."), brief());
    }

    // ── what the agent may read ──────────────────────────────────────────────

    @Test
    void theReadQuestionIsSkippedWithoutDefinitionsOfTheUsersOwn() throws Exception {
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-agent.yaml"), "name: tpl-agent\nparent: tpl-minimal\n");

        var run = run("06-no-own-definitions", options(), "");

        assertFalse(run.text().contains("What may the agent read?"), run.text());
        assertTrue(brief().contains("not at all, only isx's built-in ones"), brief());
    }

    @Test
    void aFullReadNamesTheFilesHoldingACredential() throws Exception {
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-api.yaml"),
                "name: tpl-api\nparent: tpl-minimal\ndescription: token ghp_" + "a".repeat(36) + "\n");
        Files.writeString(ImageDef.userImagesDir().resolve("tpl-plain.yaml"), "name: tpl-plain\nparent: tpl-minimal\n");
        agent = session -> assertEquals(ReadTier.FULL, store.loadRequired(session).readTier());

        var run = run("07-full-read-with-secret", options(), "3", "");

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
        var run = run("08-read-option", new WorkshopLaunch.Options(null, null, null, "metadata"), "");
        assertFalse(run.text().contains("What may the agent read?"), run.text());

        assertEquals(1, run("09-read-unknown", new WorkshopLaunch.Options(null, null, null, "everything")).exit());
    }

    // ── the source ───────────────────────────────────────────────────────────

    @Test
    void withoutATemplateWithAnAgentNothingIsMade() throws Exception {
        built = new LinkedHashMap<>(Map.of("tpl-minimal", Set.of()));

        var run = run("10-no-agent-template", options());

        assertEquals(1, run.exit());
        assertTrue(run.text().contains("needs a built template with a coding agent"), run.text());
        assertTrue(branched.isEmpty());
    }

    @Test
    void theFirstBuiltTemplateWithThePreferredAgentStandsInForTplAgent() throws Exception {
        built = new LinkedHashMap<>();
        built.put("tpl-java", Set.of("codex"));
        built.put("tpl-pi", Set.of("pi"));

        run("11-fallback-template", options(), "");

        assertTrue(branched.getFirst().startsWith("tpl-java -> "), branched.toString());
        assertTrue(attached.getFirst().startsWith("cd ~ && codex '"), attached.getFirst());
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

    @Test
    void aFailedBuildOffersTheReturnToTheAgentRatherThanEndingTheWorkshop() throws Exception {
        var runs = new int[1];
        agent = session -> { if (runs[0]++ == 0) stage(session); };
        reviews.add(takesAll(WorkshopReview.Outcome.BUILD_FAILED));

        var run = run("15-build-failed-return", options(), "1", "");

        assertEquals(0, run.exit());
        assertEquals(2, attached.size(), "the person went back to the agent: " + attached);
        assertTrue(run.text().contains("Return to the workshop"), run.text());
        assertEquals(1, destroyed.size(), "Enter at the second menu ends it");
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

    @Test
    void leavingProposalsStagedWithoutTheInstanceKeepsTheProposals() throws Exception {
        agent = this::stage;

        run("14-left-destroyed", options(), "n");

        assertEquals(1, destroyed.size());
        assertEquals(1, store.listSessions().size(), "the proposals stay, for isx workshop review");
    }

    @Test
    void anAgentThatTakesNoFirstMessageIsPointedAtTheBrief() throws Exception {
        built = new LinkedHashMap<>(Map.of("tpl-agy", Set.of("antigravity")));

        var run = run("15-no-first-message", options(), "");

        assertTrue(run.text().contains("Read /home/agentuser/WORKSHOP.md and follow it"), run.text());
        assertTrue(scripts.stream().anyMatch(s -> s.contains("cat > " + WorkshopAgent.BRIEF_PATH)));
        assertEquals("cd ~ && agy", attached.getFirst());
    }

    @Test
    void theInstanceAndTheSessionAreNamedFromOneId() throws Exception {
        run("16-names", options(), "");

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

        var run = run("32-verify-builds-no-template", verifying(null));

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

    @Test
    void aFromRefusalNamesTheFittingTemplateTheWorkshopWouldTakeWithoutFrom() throws Exception {
        // Both fit; Pi is the preferred agent, so the second is the one a plain --verify-builds takes
        built.put("tpl-codex-vm", Set.of("codex", WorkshopNested.TOOL));
        built.put("tpl-pi-vm", Set.of("pi", WorkshopNested.TOOL));
        vms = Set.of("tpl-codex-vm", "tpl-pi-vm");
        Files.createDirectories(dev.incusspawn.Environment.configDir());
        Files.writeString(dev.incusspawn.Environment.configDir().resolve("config.yaml"), "preferred-agent: pi\n");
        config = SpawnConfig.load();

        var run = run("41-verify-builds-from-names-preferred", verifying("tpl-agent"));

        assertEquals(1, run.exit());
        assertTrue(run.text().contains("Template 'tpl-pi-vm' fits: pass --from tpl-pi-vm."), run.text());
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

        var run = run("35-verify-builds", verifying(null), "");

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

        var run = run("36-verify-builds-not-ready", verifying(null), "");

        assertEquals(0, run.exit());
        assertTrue(run.text().contains("The agent cannot build there"), run.text());
        assertFalse(brief().contains("Builds: this instance runs an isx"), "the brief does not promise a build it cannot run");
        assertEquals(1, attached.size());
    }

    @Test
    void anExecThatFailsForTheNestedIsxLeavesAPlainWorkshop() throws Exception {
        builtNestedTemplate();
        nestedThrows = new dev.incusspawn.incus.IncusException("the agent is not answering");

        var run = run("38-verify-builds-exec-fails", verifying(null), "");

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

        var run = run("39-verify-builds-cut-off", verifying(null), "");

        assertTrue(run.text().contains("did not take 'inherit' for: github."), run.text());
        assertTrue(brief().contains("Builds: this instance runs an isx"), "isx answered, so the agent can build: " + brief());
    }

    @Test
    void withoutVerifyBuildsTheNestedTemplateIsNotPreferredAndNothingIsRunForIt() throws Exception {
        builtNestedTemplate();

        run("37-no-verify-builds", options(), "");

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
}
