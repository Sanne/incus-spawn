package dev.incusspawn.mcp;

import dev.incusspawn.Environment;
import dev.incusspawn.command.IsolatedHome;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.util.Eventually;
import dev.incusspawn.workshop.StagingStore;
import dev.incusspawn.workshop.WorkshopManifest.DefinitionKind;
import dev.incusspawn.workshop.WorkshopManifest.ReadTier;
import io.hyperfoil.tools.jjq.value.JqValue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The workshop server over its protocol (#3338): what a workshop agent may read of the host at
 * each read tier, what it is never shown, and how it stages. Every result is checked against its
 * tool's output schema, and every tool is reached.
 */
@ExtendWith(IsolatedHome.class)
class WorkshopToolsTest {

    private static final String INSTANCE = "isx-workshop-1";
    /** A GitHub token's shape, which every read scrubs whatever the tier. */
    private static final String TOKEN = "ghp_" + "A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q7r8";
    /** The user's own key in config.yaml, which no shape gives away. */
    private static final String HOST_KEY = "host-own-key-0123456789abcdef";

    private final McpServerProtocolTest.Captured out = new McpServerProtocolTest.Captured();
    private final AtomicInteger ids = new AtomicInteger();
    private FakeBackend backend;
    private StagingStore store;
    private String session;
    private WorkshopTools workshop;
    private McpServer server;
    private StructuredResults results;
    private Path userImages;

    @BeforeEach
    void setUp() throws IOException {
        Files.createDirectories(Environment.configDir());
        Files.writeString(Environment.configDir().resolve("config.yaml"), "claude:\n  apiKey: " + HOST_KEY + "\n");
        Files.writeString(Environment.configDir().resolve("mcp.yaml"), "templates: [tpl-dev]\n");
        userImages = ImageDef.userImagesDir();
        Files.createDirectories(userImages);
        Files.writeString(userImages.resolve("tpl-app.yaml"), """
                name: tpl-app
                parent: tpl-minimal
                description: The user's app
                packages: [jq]
                env:
                  - name: NOTE
                    value: "%s and %s"
                """.formatted(TOKEN, HOST_KEY));
        backend = new FakeBackend();
        session = Metadata.newWorkshopSession();
        backend.instances.put(INSTANCE, new ConcurrentHashMap<>(Map.of(Metadata.WORKSHOP_SESSION, session)));
        store = new StagingStore();
        store.createSession(session, ReadTier.BUILTIN, INSTANCE, "tpl-agent", null);
        serve();
    }

    private void serve() {
        serve(WorkshopTools.READ_ANSWER_LIMIT);
    }

    private void serve(Duration readAnswerLimit) {
        WorkshopBinding binding;
        try {
            binding = WorkshopBinding.bind(backend::metadata, INSTANCE, store);
        } catch (WorkshopBinding.Refused e) {
            throw new AssertionError(e);
        }
        var docs = new WorkshopDocs("""
                --- docs/TEMPLATES.md ---
                # Templates
                Intro.
                ## Repositories
                A repo is cloned at build; prime runs a command in it.
                ```
                # not a heading
                ```
                ## Packages
                Fedora packages.

                --- docs/AGENTS.md ---
                # Agents
                ## Claude Code
                ### Parameters
                One.
                ## Gemini CLI
                ### Parameters
                Two.
                """, Map.of("schema/template.json", "{\"title\":\"template\"}"));
        workshop = new WorkshopTools(binding, backend, store, () -> docs, readAnswerLimit);
        var tools = WorkshopTools.bound(workshop.all(), binding);
        results = new StructuredResults(tools);
        server = new McpServer(out, tools, McpPrompt.WORKSHOP, "1", WorkshopMain.INSTRUCTIONS, null, Map.of());
    }

    private JqValue call(String tool, String args) throws InterruptedException {
        int id = ids.incrementAndGet();
        server.handle("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\",\"params\":{\"name\":\""
                + tool + "\",\"arguments\":" + args + "}}");
        server.awaitIdle();
        return results.check(tool, out.byId(id).path("result"));
    }

    private static boolean failed(JqValue result, String code) {
        return result.path("isError").asBoolean(false)
                && code.equals(result.path("_meta").path(ToolResult.ERROR_META).path("code").asText());
    }

    private static String text(JqValue result) {
        return result.path("content").getElement(0).path("text").asText();
    }

    private static String json(String s) {
        return io.hyperfoil.tools.jjq.value.JqString.of(s).toJsonString();
    }

    private List<String> names(JqValue list) {
        var names = new ArrayList<String>();
        for (var e : list.asList()) names.add(e.path("name").asText());
        return names;
    }

    @Test
    void atTheBuiltinTierTheUsersTemplatesAreHiddenAndAReadBecomesARequest() throws Exception {
        var listed = call("list_templates", "{}").path("structuredContent");
        assertEquals("builtin", listed.path("read_tier").asText());
        assertTrue(names(listed.path("templates")).containsAll(List.of("tpl-minimal", "tpl-dev", "tpl-java")));
        assertFalse(names(listed.path("templates")).contains("tpl-app"));
        assertEquals(1, listed.path("hidden").asInt(-1));
        // Only the default destination: the searchPaths of config.yaml stay unseen
        assertEquals(1, listed.path("destinations").size());

        var builtin = call("read_template", "{\"name\":\"tpl-minimal\"}").path("structuredContent");
        assertTrue(builtin.path("yaml").asText().contains("name: tpl-minimal"));

        var refused = call("read_template", "{\"name\":\"tpl-app\",\"reason\":\"to reuse its packages\"}");
        assertTrue(failed(refused, "refused"), refused.toString());
        assertFalse(text(refused).contains(TOKEN));
        var request = store.loadRequired(session).pendingReadRequests().getFirst();
        assertEquals("tpl-app", request.name());
        assertEquals("user", request.layer());
        // The host's path, never the agent's words for it
        assertEquals(userImages.resolve("tpl-app.yaml").toAbsolutePath().normalize().toString(), request.path());
        assertEquals("to reuse its packages", request.reason());

        // It may not rewrite what it may not read, either
        var edit = call("stage_template", "{\"name\":\"tpl-app\",\"operation\":\"edit\",\"yaml\":"
                + json("name: tpl-app\nparent: tpl-minimal\n") + "}");
        assertTrue(failed(edit, "refused"), edit.toString());
        assertTrue(store.loadRequired(session).stagedEntries().isEmpty());
        // Nor may it name a directory: only the default one is shown at this tier
        var elsewhere = call("stage_template", "{\"name\":\"tpl-new\",\"operation\":\"create\",\"destination\":\"/tmp/x/images\","
                + "\"yaml\":" + json("name: tpl-new\nparent: tpl-minimal\n") + "}");
        assertTrue(failed(elsewhere, "invalid_argument"), elsewhere.toString());
    }

    @Test
    void theNextResultTellsTheAgentHowTheUserAnsweredItsReadRequest() throws Exception {
        var refused = call("read_template", "{\"name\":\"tpl-app\"}");
        assertTrue(failed(refused, "refused"), refused.toString());
        assertTrue(text(refused).contains("the result of your next call here says so"), text(refused));
        // Nothing is said while the request waits
        assertFalse(text(call("list_tools", "{}")).contains("tpl-app"));

        store.approveRead(session, DefinitionKind.TEMPLATE, "tpl-app",
                userImages.resolve("tpl-app.yaml").toAbsolutePath().normalize().toString());
        var next = text(call("list_tools", "{}"));
        assertTrue(next.contains("The user allowed your read of the template 'tpl-app': read_template reads it now."), next);
        // Once
        assertFalse(text(call("list_tools", "{}")).contains("tpl-app"));

        // A declined request is said too, on a refusal's result as well
        Files.writeString(userImages.resolve("tpl-other.yaml"), "name: tpl-other\nparent: tpl-minimal\n");
        assertTrue(failed(call("read_template", "{\"name\":\"tpl-other\"}"), "refused"));
        store.denyRead(session, DefinitionKind.TEMPLATE, "tpl-other");
        var after = call("read_tool", "{\"name\":\"no-such-tool\"}");
        assertTrue(failed(after, "not_found"), after.toString());
        assertTrue(text(after).contains("The user declined your read of the template 'tpl-other'"), text(after));
    }

    /** Starts {@code wait_for_read_answer} and returns its id once it reports that it waits. */
    private int startWaiting() throws Exception {
        int id = ids.incrementAndGet();
        server.handle("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\",\"params\":{\"name\":"
                + "\"wait_for_read_answer\",\"arguments\":{},\"_meta\":{\"progressToken\":\"w" + id + "\"}}}");
        Eventually.await("the wait reports progress", () -> out.sent.stream()
                .anyMatch(m -> ("w" + id).equals(m.path("params").path("progressToken").asText())));
        return id;
    }

    @Test
    void aWaitingAgentGetsTheAnswerWhenTheUserGivesIt() throws Exception {
        call("read_template", "{\"name\":\"tpl-app\"}");
        // The agent's session restarted while the request waits: the new server takes it over
        serve();
        int id = startWaiting();

        store.approveRead(session, DefinitionKind.TEMPLATE, "tpl-app",
                userImages.resolve("tpl-app.yaml").toAbsolutePath().normalize().toString());
        server.awaitIdle();

        var result = results.check("wait_for_read_answer", out.byId(id).path("result"));
        assertTrue(text(result).contains("The user allowed your read of the template 'tpl-app'"), text(result));
        assertEquals("{\"kind\":\"template\",\"name\":\"tpl-app\",\"answer\":\"allowed\"}",
                result.path("structuredContent").path("answers").getElement(0).toJsonString());
        // Said once, and with nothing left to wait for the next wait ends at once
        var again = call("wait_for_read_answer", "{}");
        assertTrue(text(again).startsWith("No read request waits"), text(again));
        assertFalse(text(again).contains("tpl-app"), text(again));
    }

    @Test
    void aWaitTheAgentCancelsLeavesTheAnswerForTheNextCall() throws Exception {
        call("read_template", "{\"name\":\"tpl-app\"}");
        int id = startWaiting();
        server.handle("{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\",\"params\":{\"requestId\":" + id + "}}");
        server.awaitIdle();

        store.denyRead(session, DefinitionKind.TEMPLATE, "tpl-app");
        var next = text(call("list_tools", "{}"));
        assertTrue(next.contains("The user declined your read of the template 'tpl-app'"), next);
    }

    /** The server sends nothing for a call cancelled while it ends, so the answer in it was not told. */
    @Test
    void anAnswerInAResultThatIsNeverSentIsToldAgain() throws Exception {
        call("read_template", "{\"name\":\"tpl-app\"}");
        store.denyRead(session, DefinitionKind.TEMPLATE, "tpl-app");
        for (var tool : List.of("wait_for_read_answer", "list_tools")) {
            var ctx = new ToolContext(null);
            var unsent = workshop.byName().get(tool).handler().call(new McpTool.Args(JsonRpc.emptyObject()), ctx);
            assertTrue(unsent.text().contains("declined your read"), unsent.text());
            ctx.cancel();
        }

        assertTrue(text(call("list_tools", "{}")).contains("declined your read"));
        assertFalse(text(call("list_tools", "{}")).contains("declined your read"));
    }

    @Test
    void aWaitReturnsTheAnswerAnotherCallToldFirst() throws Exception {
        call("read_template", "{\"name\":\"tpl-app\"}");
        var other = new AtomicReference<ToolResult>();
        // Between two reads of the session by the wait: the user answers, and another call tells it
        var ctx = new ToolContext(message -> {
            try {
                store.denyRead(session, DefinitionKind.TEMPLATE, "tpl-app");
                other.set(workshop.byName().get("list_tools").handler().call(new McpTool.Args(JsonRpc.emptyObject()), new ToolContext(null)));
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        var waited = workshop.byName().get("wait_for_read_answer").handler().call(new McpTool.Args(JsonRpc.emptyObject()), ctx);

        assertTrue(other.get().text().contains("declined your read"), other.get().text());
        assertTrue(waited.text().contains("declined your read of the template 'tpl-app'"), waited.text());
    }

    @Test
    void aRequestMadeAgainForAnotherFileDuringAWaitHasOneAnswer() throws Exception {
        call("read_template", "{\"name\":\"tpl-app\"}");
        // While it waits, a searchPaths file takes the name over, and another call asks to read that one
        var moved = searchPathImages().resolve("tpl-app.yaml");
        var ctx = new ToolContext(message -> {
            try {
                Files.move(userImages.resolve("tpl-app.yaml"), moved);
                call("read_template", "{\"name\":\"tpl-app\"}");
                store.approveRead(session, DefinitionKind.TEMPLATE, "tpl-app",
                        moved.toAbsolutePath().normalize().toString());
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        var waited = workshop.byName().get("wait_for_read_answer").handler().call(new McpTool.Args(JsonRpc.emptyObject()), ctx);

        assertTrue(waited.text().contains("The user allowed your read of the template 'tpl-app'"), waited.text());
        assertFalse(waited.text().contains("declined"), waited.text());
    }

    @Test
    void aWaitNobodyAnswersEndsAndSaysWhatStillWaits() throws Exception {
        serve(Duration.ZERO);
        call("read_template", "{\"name\":\"tpl-app\"}");
        var ended = call("wait_for_read_answer", "{}");
        assertFalse(ended.path("isError").asBoolean(false), ended.toString());
        assertTrue(text(ended).startsWith("The user has not answered yet about the template 'tpl-app'."), text(ended));
        assertEquals(List.of("tpl-app"), names(ended.path("structuredContent").path("waiting")));
    }

    @Test
    void aHiddenFileOfTheUserNeverShowsThroughAChainOrACheck() throws Exception {
        // The user's own tpl-minimal, which every built-in inherits from, adds a tool and a repo
        Files.writeString(userImages.resolve("minimal.yaml"), """
                name: tpl-minimal
                description: mine
                tools: [zmx]
                repos:
                  - url: https://example.com/private/secret-repo.git
                    path: ~/work
                """);
        var dev = call("list_templates", "{}").path("structuredContent").path("templates").asList().stream()
                .filter(t -> t.path("name").asText().equals("tpl-dev")).findFirst().orElseThrow();
        assertFalse(dev.path("tools").toJsonString().contains("zmx"), dev.toString());
        var check = call("validate_template", "{\"name\":\"tpl-probe\",\"yaml\":" + json("""
                name: tpl-probe
                parent: tpl-minimal
                repos:
                  - url: https://example.com/other.git
                    path: ~/work
                """) + "}");
        assertFalse(check.toJsonString().contains("secret-repo"), check.toString());
    }

    @Test
    void aHiddenToolOfTheUserNeverShowsThroughACheck() throws Exception {
        var toolsDir = ToolDefLoader.userToolsDir();
        Files.createDirectories(toolsDir);
        Files.writeString(toolsDir.resolve("corp-tool.yaml"), """
                name: corp-tool
                description: internal
                corp-secret-key: corp-hidden-value
                parameters:
                  corp_internal_param:
                    type: enum
                    default: alpha
                    options: [alpha, beta]
                packages: [jq]
                """);
        // A broken file of the user's, whose load failure would quote it
        Files.writeString(toolsDir.resolve("corp-broken.yaml"), "name: corp-broken\npackages: corp-broken-detail: [\n");
        for (var tier : List.of(ReadTier.BUILTIN, ReadTier.METADATA)) {
            store.setReadTier(session, tier);
            var check = call("validate_template", "{\"name\":\"tpl-probe\",\"yaml\":" + json("""
                    name: tpl-probe
                    parent: tpl-minimal
                    tools:
                      - corp-tool: {corp_internal_param: gamma}
                      - corp-broken
                    """) + "}").toJsonString();
            for (var hidden : List.of("corp_internal_param", "corp-tool.yaml", "corp-secret-key", "corp-hidden-value",
                    "alpha", "corp-broken-detail", "corp-broken.yaml")) {
                assertFalse(check.contains(hidden), tier + " shows " + hidden + ": " + check);
            }
            // A tool the session lists is one the check cannot read, never one the host lacks
            assertEquals(tier == ReadTier.METADATA, check.contains("tool 'corp-tool' is one of the user's tools"), check);
        }
        // Once the person lets it read the file, the check reads it too
        store.setReadTier(session, ReadTier.FULL);
        var check = call("validate_template", "{\"name\":\"tpl-probe\",\"yaml\":" + json("""
                name: tpl-probe
                parent: tpl-minimal
                tools:
                  - corp-tool: {corp_internal_param: gamma}
                """) + "}").toJsonString();
        assertTrue(check.contains("corp_internal_param") || check.contains("corp-tool.yaml"), check);
    }

    @Test
    void aTemplateOnAParentTheSessionMayNotReadStillStages() throws Exception {
        // The tpl-agent isx init writes, which the default tier does not let the session read
        Files.writeString(userImages.resolve("tpl-agent.yaml"), """
                name: tpl-agent
                parent: tpl-dev
                description: agent-hidden-description
                tools: [tmux]
                repos:
                  - url: https://example.com/private/agent-secret-repo.git
                    path: ~/work
                """);
        var yaml = json("name: tpl-tamboui\nparent: tpl-agent\n");
        var check = call("validate_template", "{\"name\":\"tpl-tamboui\",\"yaml\":" + yaml + "}");
        assertTrue(check.path("structuredContent").path("valid").asBoolean(false), check.toString());
        var staged = call("stage_template", "{\"name\":\"tpl-tamboui\",\"operation\":\"create\",\"yaml\":" + yaml + "}");
        assertFalse(staged.path("isError").asBoolean(false), staged.toString());
        // Its existence and chain are not a read: nothing of its file shows, and it is still unlisted
        for (var hidden : List.of("agent-secret-repo", "agent-hidden-description", "tmux")) {
            assertFalse(check.toJsonString().contains(hidden), hidden + ": " + check);
            assertFalse(staged.toJsonString().contains(hidden), hidden + ": " + staged);
        }
        assertFalse(names(call("list_templates", "{}").path("structuredContent").path("templates")).contains("tpl-agent"));
        assertTrue(failed(call("read_template", "{\"name\":\"tpl-agent\"}"), "refused"));

        // A hidden template below one the agent may delete is counted, never named
        store.setReadTier(session, ReadTier.FULL);
        assertFalse(call("stage_delete_template", "{\"name\":\"tpl-app\"}").path("isError").asBoolean(false));
        Files.writeString(userImages.resolve("tpl-secret-client.yaml"), "name: tpl-secret-client\nparent: tpl-app\n");
        store.setReadTier(session, ReadTier.BUILTIN);
        var deleted = call("validate_template", "{}").toJsonString();
        assertFalse(deleted.contains("tpl-secret-client"), deleted);
        assertTrue(deleted.contains("a template this session may not read still uses it as its parent"), deleted);
    }

    @Test
    void atTheMetadataTierACheckSeesOnlyWhatTheListingShows() throws Exception {
        Files.writeString(userImages.resolve("tpl-corp.yaml"), """
                name: tpl-corp
                parent: tpl-minimal
                description: corp base
                tools: [tmux]
                repos:
                  - url: https://example.com/private/corp-secret-repo.git
                    path: ~/work
                """);
        store.setReadTier(session, ReadTier.METADATA);
        var check = call("validate_template", "{\"name\":\"tpl-probe\",\"yaml\":" + json("""
                name: tpl-probe
                parent: tpl-corp
                repos:
                  - url: https://example.com/other.git
                    path: ~/work
                """) + "}");
        assertFalse(check.toJsonString().contains("corp-secret-repo"), check.toString());
        var staged = call("stage_template", "{\"name\":\"tpl-probe\",\"operation\":\"create\",\"yaml\":" + json("""
                name: tpl-probe
                parent: tpl-corp
                repos:
                  - url: https://example.com/other.git
                    path: ~/work
                """) + "}");
        assertFalse(staged.toJsonString().contains("corp-secret-repo"), staged.toString());
    }

    /** A searchPaths directory of the host's, whose images/ it returns. */
    private Path searchPathImages() throws IOException {
        var searchPath = Environment.home().resolve("corp-templates");
        Files.createDirectories(searchPath.resolve("images"));
        Files.writeString(Environment.configDir().resolve("config.yaml"), "claude:\n  apiKey: " + HOST_KEY
                + "\nsearchPaths:\n  - " + searchPath + "\n");
        return searchPath.resolve("images");
    }

    @Test
    void aDeleteNeverShowsTheLowerFileItExposesBeyondTheGrant() throws Exception {
        var images = searchPathImages();
        // The user's own tpl-x, hidden, is what the host reads once the searchPaths one is deleted
        Files.writeString(userImages.resolve("tpl-x.yaml"), """
                name: tpl-x
                parent: tpl-minimal
                repos:
                  - host-source: /srv/corp/hidden-secret-checkout
                    path: ~/corp
                """);
        Files.writeString(images.resolve("tpl-x.yaml"), "name: tpl-x\nparent: tpl-minimal\ndescription: shared\n");
        var shared = images.resolve("tpl-x.yaml").toAbsolutePath().normalize().toString();
        assertEquals(shared, Path.of(ImageDef.loadTrusted(SpawnConfig.load().getSearchPaths(), w -> {})
                .get("tpl-x").getSource()).toAbsolutePath().normalize().toString(), "the searchPaths file is in effect");
        store.approveRead(session, DefinitionKind.TEMPLATE, "tpl-x", shared);
        for (var tier : List.of(ReadTier.BUILTIN, ReadTier.METADATA)) {
            store.setReadTier(session, tier);
            var staged = call("stage_delete_template", "{\"name\":\"tpl-x\"}");
            assertFalse(staged.path("isError").asBoolean(false), staged.toString());
            assertFalse(staged.toJsonString().contains("hidden-secret-checkout"), tier + ": " + staged);
            var check = call("validate_template", "{}");
            assertFalse(check.toJsonString().contains("hidden-secret-checkout"), tier + ": " + check);
        }
        // Once the person lets it read every file, the check shows what the delete exposes
        store.setReadTier(session, ReadTier.FULL);
        assertTrue(call("validate_template", "{}").toJsonString().contains("hidden-secret-checkout"));
    }

    @Test
    void aCheckNamesAFileItMayNotReadByLayerAlone() throws Exception {
        var images = searchPathImages();
        store.setReadTier(session, ReadTier.METADATA);
        var staged = call("stage_template", "{\"name\":\"tpl-late\",\"operation\":\"create\",\"yaml\":"
                + json("name: tpl-late\nparent: tpl-minimal\n") + "}");
        assertFalse(staged.path("isError").asBoolean(false), staged.toString());
        // The host gains a tpl-late of its own after the stage
        Files.writeString(images.resolve("tpl-late.yaml"), "name: tpl-late\nparent: tpl-minimal\n");
        var check = call("validate_template", "{}").toJsonString();
        assertTrue(check.contains("was defined on the host after it was staged"), check);
        assertTrue(check.contains("search-path template this session may not read"), check);
        assertFalse(check.contains("corp-templates"), check);
    }

    @Test
    void anEditStagedAtFullStaysCurrentWhenTheTierIsLowered() throws Exception {
        store.setReadTier(session, ReadTier.FULL);
        var staged = call("stage_template", "{\"name\":\"tpl-app\",\"operation\":\"edit\",\"yaml\":"
                + json("name: tpl-app\nparent: tpl-minimal\ndescription: renamed\n") + "}");
        assertFalse(staged.path("isError").asBoolean(false), staged.toString());
        for (var tier : List.of(ReadTier.METADATA, ReadTier.BUILTIN)) {
            store.setReadTier(session, tier);
            // The file did not change, so the edit still targets the file in effect
            var check = call("validate_template", "{}");
            assertTrue(check.path("structuredContent").path("valid").asBoolean(false), tier + ": " + check);
        }
        // A delete staged at full stays current the same way
        store.setReadTier(session, ReadTier.FULL);
        call("unstage", "{\"name\":\"tpl-app\"}");
        assertFalse(call("stage_delete_template", "{\"name\":\"tpl-app\"}").path("isError").asBoolean(false));
        store.setReadTier(session, ReadTier.BUILTIN);
        var check = call("validate_template", "{}");
        assertTrue(check.path("structuredContent").path("valid").asBoolean(false), check.toString());
    }

    @Test
    void aHiddenOverrideOfAYamlBuiltInListsTheBuiltInsDescription() throws Exception {
        var toolsDir = ToolDefLoader.userToolsDir();
        Files.createDirectories(toolsDir);
        Files.writeString(toolsDir.resolve("maven-3.yaml"), "name: maven-3\ndescription: corp maven mirror\npackages: [jq]\n");
        var maven = call("list_tools", "{}").path("structuredContent").path("tools").asList().stream()
                .filter(t -> t.path("name").asText().equals("maven-3")).findFirst().orElseThrow();
        assertTrue(maven.path("overridden").asBoolean(false), maven.toString());
        var description = maven.path("description").asText();
        assertFalse(description.isBlank(), maven.toString());
        assertFalse(description.contains("corp"), maven.toString());
    }

    @Test
    void belowMetadataADefaultInTheSearchPathsStaysUnseen() throws Exception {
        var images = searchPathImages();
        Files.writeString(Environment.configDir().resolve("config.yaml"), Files.readString(Environment.configDir()
                .resolve("config.yaml")) + "workshop:\n  templates-dir: " + images + "\n");
        var listed = call("list_templates", "{}").path("structuredContent");
        assertFalse(listed.toJsonString().contains("corp-templates"), listed.toString());
        assertEquals(0, listed.path("destinations").size(), listed.toString());
        // A create still lands there, and its reply does not say that it is a searchPaths directory
        var staged = call("stage_template", "{\"name\":\"tpl-new\",\"operation\":\"create\",\"yaml\":"
                + json("name: tpl-new\nparent: tpl-minimal\n") + "}").path("structuredContent");
        assertEquals("template:tpl-new", staged.path("id").asText(), staged.toString());
        assertTrue(staged.path("layer").isNull(), staged.toString());
        store.setReadTier(session, ReadTier.METADATA);
        assertTrue(call("list_templates", "{}").toJsonString().contains("corp-templates"));
        var again = call("stage_template", "{\"name\":\"tpl-new\",\"operation\":\"create\",\"yaml\":"
                + json("name: tpl-new\nparent: tpl-minimal\n") + "}").path("structuredContent");
        assertEquals("search-path", again.path("layer").asText(), again.toString());
    }

    @Test
    void anEditWhoseBaseCannotBeReadIsNotStaged() throws Exception {
        store.setReadTier(session, ReadTier.FULL);
        // Larger than a read may be, so the base of the line count cannot be read
        Files.writeString(userImages.resolve("tpl-app.yaml"), "name: tpl-app\nparent: tpl-minimal\n# "
                + "x".repeat(WorkshopTools.MAX_READ_BYTES) + "\n");
        var result = call("stage_template", "{\"name\":\"tpl-app\",\"operation\":\"edit\",\"yaml\":"
                + json("name: tpl-app\nparent: tpl-minimal\n") + "}");
        assertTrue(failed(result, "refused"), result.toString());
        assertTrue(text(result).contains("was not staged"), text(result));
        assertTrue(store.loadRequired(session).stagedEntries().isEmpty());
    }

    @Test
    void atTheMetadataTierTheListingShowsTheUsersTemplatesButNotTheirFiles() throws Exception {
        store.setReadTier(session, ReadTier.METADATA);
        var listed = call("list_templates", "{}").path("structuredContent");
        var app = listed.path("templates").asList().stream().filter(t -> t.path("name").asText().equals("tpl-app"))
                .findFirst().orElseThrow();
        assertEquals("metadata", app.path("access").asText());
        assertEquals("user", app.path("layer").asText());
        assertEquals("[\"tpl-minimal\",\"tpl-app\"]", app.path("chain").toJsonString());
        assertEquals(0, listed.path("hidden").asInt(-1));
        assertTrue(failed(call("read_template", "{\"name\":\"tpl-app\"}"), "refused"));
    }

    @Test
    void aFileOnTheAllowlistIsReadScrubbedAndAnotherFileOfTheSameNameIsNot() throws Exception {
        var file = userImages.resolve("tpl-app.yaml").toAbsolutePath().normalize().toString();
        store.approveRead(session, DefinitionKind.TEMPLATE, "tpl-app", file);
        var read = call("read_template", "{\"name\":\"tpl-app\"}").path("structuredContent");
        var yaml = read.path("yaml").asText();
        assertTrue(yaml.contains("packages: [jq]"), yaml);
        assertFalse(yaml.contains(TOKEN), yaml);
        assertFalse(yaml.contains(HOST_KEY), yaml);
        assertTrue(yaml.contains("<isx:redacted:host-credential>"), yaml);
        assertTrue(read.path("redacted").size() >= 2, read.toString());
        assertTrue(Files.readString(Environment.mcpLogFile()).contains("outcome=redacted"));

        // The same name approved for another file is a request again
        store.approveRead(session, DefinitionKind.TEMPLATE, "tpl-app", "/elsewhere/tpl-app.yaml");
        assertTrue(failed(call("read_template", "{\"name\":\"tpl-app\"}"), "refused"));
    }

    /** The parents of the template a workshop improves are listed, and their files stay unread (#3475). */
    @Test
    void anAllowlistEntryAtTheMetadataLevelListsTheTemplateWithoutItsFile() throws Exception {
        var file = userImages.resolve("tpl-app.yaml").toAbsolutePath().normalize().toString();
        store.approveReads(session, List.of(new dev.incusspawn.workshop.WorkshopManifest.AllowedRead(
                DefinitionKind.TEMPLATE, "tpl-app", file, ReadTier.METADATA)));
        // An older isx takes every readAllowlist entry for a whole file, so this one is not among them
        assertTrue(store.loadRequired(session).toJson().contains("\"readAllowlist\":[]"));

        var app = call("list_templates", "{}").path("structuredContent").path("templates").asList().stream()
                .filter(t -> t.path("name").asText().equals("tpl-app")).findFirst().orElseThrow();

        assertEquals("metadata", app.path("access").asText());
        assertTrue(failed(call("read_template", "{\"name\":\"tpl-app\"}"), "refused"));
    }

    @Test
    void theFullTierReadsEveryUserFileStillScrubbed() throws Exception {
        store.setReadTier(session, ReadTier.FULL);
        var read = call("read_template", "{\"name\":\"tpl-app\"}").path("structuredContent");
        assertFalse(read.path("yaml").asText().contains(TOKEN));
        assertEquals("user", read.path("layer").asText());
    }

    @Test
    void configAndMcpYamlAreNeverReadEvenThroughALink() throws Exception {
        var searchPath = Environment.home().resolve("templates");
        Files.createDirectories(searchPath.resolve("images"));
        var link = searchPath.resolve("images/tpl-sneaky.yaml");
        Files.createSymbolicLink(link, Environment.configDir().resolve("config.yaml"));
        var error = assertThrows(ToolError.class, () -> WorkshopTools.readSource(link));
        assertEquals(ToolError.Code.REFUSED, error.code);
        var mcp = searchPath.resolve("images/tpl-mcp.yaml");
        Files.createSymbolicLink(mcp, Environment.configDir().resolve("mcp.yaml"));
        assertThrows(ToolError.class, () -> WorkshopTools.readSource(mcp));
        // And neither file is a page of the documentation
        assertTrue(failed(call("read_doc", "{\"doc\":\"config.yaml\"}"), "not_found"));
    }

    @Test
    void aRepeatedHeadingIsRefusedWithTheNamesToChooseFrom() throws Exception {
        var refused = call("read_doc", "{\"doc\":\"docs/AGENTS.md\",\"heading\":\"Parameters\"}");
        assertTrue(failed(refused, "invalid_argument"), refused.toString());
        assertTrue(text(refused).contains("'Gemini CLI > Parameters'"), text(refused));
        var read = call("read_doc", "{\"doc\":\"docs/AGENTS.md\",\"heading\":\"Gemini CLI > Parameters\"}");
        assertEquals("Gemini CLI > Parameters", read.path("structuredContent").path("heading").asText());
    }

    @Test
    void stagingAMultiFileRefactoringChecksItAsOneChange() throws Exception {
        store.setReadTier(session, ReadTier.FULL);
        // A child moved onto a parent that is not staged yet is refused, and says why
        var early = call("stage_template", "{\"name\":\"tpl-app\",\"operation\":\"edit\",\"yaml\":"
                + json("name: tpl-app\nparent: tpl-shared\n") + "}");
        assertTrue(failed(early, "invalid_argument"), early.toString());
        assertTrue(text(early).contains("tpl-shared"), text(early));

        var parent = call("stage_template", "{\"name\":\"tpl-shared\",\"operation\":\"create\",\"summary\":\"shared base\","
                + "\"yaml\":" + json("name: tpl-shared\nparent: tpl-minimal\npackages: [jq]\n") + "}").path("structuredContent");
        assertEquals("template:tpl-shared", parent.path("id").asText());
        assertEquals("user", parent.path("layer").asText());
        var child = call("stage_template", "{\"name\":\"tpl-app\",\"operation\":\"edit\",\"yaml\":"
                + json("name: tpl-app\nparent: tpl-shared\ndescription: The user's app\n") + "}").path("structuredContent");
        assertTrue(child.path("lines_removed").asInt(0) > 0, child.toString());

        var check = call("validate_template", "{}").path("structuredContent");
        assertTrue(check.path("valid").asBoolean(false), check.toString());
        assertEquals(2, check.path("entries").size());

        var listed = call("list_staged", "{}").path("structuredContent");
        assertEquals(2, listed.path("staged").size());
        assertEquals(true, call("unstage", "{\"name\":\"tpl-app\"}").path("structuredContent").path("removed").asBoolean(false));
        assertEquals(1, store.loadRequired(session).stagedEntries().size());
        // Nothing reached the host's templates
        assertFalse(Files.exists(userImages.resolve("tpl-shared.yaml")));
    }

    @Test
    void aCandidateIsCheckedWithoutBeingStaged() throws Exception {
        var check = call("validate_template", "{\"name\":\"tpl-new\",\"yaml\":" + json("name: tpl-new\nparent: tpl-gone\n") + "}")
                .path("structuredContent");
        assertFalse(check.path("valid").asBoolean(true), check.toString());
        assertTrue(store.loadRequired(session).stagedEntries().isEmpty());
        assertTrue(failed(call("validate_template", "{\"name\":\"tpl-new\"}"), "invalid_argument"));
        var mismatch = call("stage_template", "{\"name\":\"tpl-new\",\"operation\":\"create\",\"yaml\":" + json("name: tpl-other\n") + "}");
        assertTrue(failed(mismatch, "invalid_argument"), mismatch.toString());
        // A path is never a name
        assertTrue(failed(call("read_template", "{\"name\":\"../config\"}"), "invalid_argument"));
    }

    @Test
    void builtInsAreNeverDeletedAndADeleteNamesItsDescendants() throws Exception {
        assertTrue(failed(call("stage_delete_template", "{\"name\":\"tpl-minimal\"}"), "invalid_argument"));
        store.setReadTier(session, ReadTier.FULL);
        Files.writeString(userImages.resolve("tpl-app-child.yaml"), "name: tpl-app-child\nparent: tpl-app\n");
        var staged = call("stage_delete_template", "{\"name\":\"tpl-app\",\"summary\":\"unused\"}").path("structuredContent");
        assertEquals("[\"tpl-app-child\"]", staged.path("descendants").toJsonString());
        assertEquals("delete", store.loadRequired(session).findEntry(DefinitionKind.TEMPLATE, "tpl-app")
                .orElseThrow().operation().wireName());
        assertTrue(Files.exists(userImages.resolve("tpl-app.yaml")));
    }

    @Test
    void aDescendantThroughAHiddenTemplateIsCountedNotNamed() throws Exception {
        Files.writeString(userImages.resolve("tpl-mid.yaml"), "name: tpl-mid\nparent: tpl-app\n");
        Files.writeString(userImages.resolve("tpl-leaf.yaml"), "name: tpl-leaf\nparent: tpl-mid\n");
        for (var name : List.of("tpl-app", "tpl-leaf")) {
            store.approveRead(session, DefinitionKind.TEMPLATE, name,
                    userImages.resolve(name + ".yaml").toAbsolutePath().normalize().toString());
        }
        var staged = call("stage_delete_template", "{\"name\":\"tpl-app\"}").path("structuredContent");
        // Naming tpl-leaf would tell that the hidden tpl-mid sits between them
        assertEquals("[]", staged.path("descendants").toJsonString());
        assertEquals(2, staged.path("hidden_descendants").asInt(-1));
    }

    @Test
    void accountsAreNamesOnly() throws Exception {
        var result = call("list_accounts", "{}");
        assertFalse(result.toJsonString().contains(HOST_KEY));
        var claude = result.path("structuredContent").path("namespaces").asList().stream()
                .filter(n -> n.path("namespace").asText().equals("claude")).findFirst().orElseThrow();
        assertEquals("[\"default\"]", claude.path("accounts").toJsonString());
    }

    @Test
    void toolsDocsAndSchemasAreReadable() throws Exception {
        var tools = call("list_tools", "{}").path("structuredContent").path("tools");
        assertTrue(names(tools).containsAll(List.of("claude", "maven-3")));
        assertTrue(call("read_tool", "{\"name\":\"maven-3\"}").path("structuredContent").path("yaml").asText().contains("maven"));
        assertFalse(call("read_tool", "{\"name\":\"claude\"}").path("structuredContent").path("description").asText().isBlank());

        var hits = call("search_docs", "{\"query\":\"prime repo\"}").path("structuredContent").path("results");
        assertEquals("Repositories", hits.getElement(0).path("heading").asText());
        var section = call("read_doc", "{\"doc\":\"docs/TEMPLATES.md\",\"heading\":\"Repositories\"}").path("structuredContent");
        assertTrue(section.path("text").asText().contains("# not a heading"), section.toString());
        assertFalse(section.path("text").asText().contains("Fedora packages"));
        assertEquals("{\"title\":\"template\"}", call("read_doc", "{\"doc\":\"schema/template.json\"}")
                .path("structuredContent").path("text").asText());
        assertEquals(3, call("read_doc", "{}").path("structuredContent").path("pages").size());
    }

    @Test
    void aUserToolIsGatedLikeATemplate() throws Exception {
        var toolsDir = ToolDefLoader.userToolsDir();
        Files.createDirectories(toolsDir);
        Files.writeString(toolsDir.resolve("my-tool.yaml"), "name: my-tool\ndescription: mine\npackages: [jq]\n");
        var listed = call("list_tools", "{}").path("structuredContent");
        assertEquals(1, listed.path("hidden").asInt(-1));
        assertTrue(failed(call("read_tool", "{\"name\":\"my-tool\"}"), "refused"));
        assertEquals(DefinitionKind.TOOL, store.loadRequired(session).pendingReadRequests().getFirst().kind());
        store.setReadTier(session, ReadTier.FULL);
        assertTrue(call("read_tool", "{\"name\":\"my-tool\"}").path("structuredContent").path("yaml").asText().contains("my-tool"));
    }

    private static final String MY_API = """
            name: my-api
            description: My API CLI
            env:
              - name: MYAPI_TOKEN
                value: myapi-placeholder
            proxy:
              config-namespace: myapi
              placeholders:
                - env: MYAPI_TOKEN
                  prefix: myapi-
              configuration:
                token: { config-path: token, description: My API token, secret: true }
              auth:
                - domains: [api.example.com]
                  type: bearer
                  token: "${token}"
            """;

    /** #3341: a staged tool is checked as isx tools validate checks it, with the templates that name it. */
    @Test
    void aStagedToolIsCheckedWithTheTemplatesThatNameIt() throws Exception {
        var cli = """
                name: my-cli
                description: A CLI
                downloads:
                  - url: https://example.com/my-cli.tar.gz
                    extract: /opt/my-cli
                """;
        var checked = call("validate_tool", "{\"name\":\"my-cli\",\"yaml\":" + json(cli) + "}").path("structuredContent");
        var entry = checked.path("entries").getElement(0);
        assertEquals("tool", entry.path("kind").asText());
        assertTrue(entry.path("warnings").toString().contains("has no sha256"), entry.toString());
        assertTrue(entry.path("reach").toString().contains("download"), entry.toString());
        assertTrue(store.loadRequired(session).stagedEntries().isEmpty(), "a check stages nothing");

        var staged = call("stage_tool", "{\"name\":\"my-cli\",\"operation\":\"create\",\"yaml\":" + json(cli) + "}")
                .path("structuredContent");
        assertEquals("tool:my-cli", staged.path("id").asText());
        assertEquals("user", staged.path("layer").asText());
        // The template that names it is checked over the staged tool, not as naming an unknown one
        var template = call("stage_template", "{\"name\":\"tpl-cli\",\"operation\":\"create\",\"yaml\":"
                + json("name: tpl-cli\nparent: tpl-minimal\ntools: [my-cli]\n") + "}").path("structuredContent");
        assertFalse(template.path("check").toString().contains("is not a tool isx knows"), template.toString());

        // A proxy block is reported as what the user must accept apart, with the account it lacks
        var api = call("stage_tool", "{\"name\":\"my-api\",\"operation\":\"create\",\"yaml\":" + json(MY_API) + "}")
                .path("structuredContent").path("check");
        assertEquals(List.of("api.example.com"), api.path("proxy").path("domains").asList().stream().map(JqValue::asText).toList());
        assertEquals(List.of("myapi"), api.path("proxy").path("namespaces").asList().stream().map(JqValue::asText).toList());
        assertTrue(api.path("missing_accounts").toString().contains("myapi"), api.toString());
        // With the command that sets it up, which the agent relays rather than builds
        assertEquals("isx account add myapi", api.path("account_setup").getElement(0).path("command").asText(), api.toString());

        // A name that does not match is refused, and so is a tool isx cannot load
        assertTrue(failed(call("stage_tool", "{\"name\":\"other\",\"operation\":\"create\",\"yaml\":" + json(cli) + "}"),
                "invalid_argument"));
        assertTrue(call("unstage", "{\"name\":\"my-api\",\"kind\":\"tool\"}").path("structuredContent").path("removed").asBoolean(false));
        assertEquals(List.of("tool:my-cli", "template:tpl-cli"),
                store.loadRequired(session).stagedEntries().stream().map(e -> e.id()).toList());
    }

    /** #3341: a built-in tool is never deleted, and a file of the user's is changed only once it may be read. */
    @Test
    void aToolDeleteOrEditNeedsAFileTheSessionMayRead() throws Exception {
        var builtin = ToolDefLoader.builtinToolNames().iterator().next();
        assertTrue(failed(call("stage_delete_tool", "{\"name\":\"" + builtin + "\"}"), "invalid_argument"));
        assertTrue(failed(call("stage_delete_tool", "{\"name\":\"no-such-tool\"}"), "not_found"));
        var toolsDir = ToolDefLoader.userToolsDir();
        Files.createDirectories(toolsDir);
        Files.writeString(toolsDir.resolve("mine.yaml"), "name: mine\ndescription: mine\npackages: [jq]\n");
        assertTrue(failed(call("stage_delete_tool", "{\"name\":\"mine\"}"), "refused"));
        assertTrue(failed(call("stage_tool", "{\"name\":\"mine\",\"operation\":\"edit\",\"yaml\":"
                + json("name: mine\npackages: [git]\n") + "}"), "refused"));
        assertTrue(store.loadRequired(session).stagedEntries().isEmpty());
        store.setReadTier(session, ReadTier.FULL);
        var deleted = call("stage_delete_tool", "{\"name\":\"mine\"}").path("structuredContent");
        assertEquals("tool:mine", deleted.path("id").asText());
        // An edit of a built-in writes the user's own copy in its place
        var edit = call("stage_tool", "{\"name\":\"" + builtin + "\",\"operation\":\"edit\",\"yaml\":"
                + json(builtinYaml(builtin)) + "}").path("structuredContent");
        assertTrue(edit.path("overrides_builtin").asBoolean(false), edit.toString());
        assertTrue(failed(call("stage_tool", "{\"name\":\"mine\",\"operation\":\"create\",\"yaml\":"
                + json("name: mine\n") + "}"), "invalid_argument"));
    }

    private static String builtinYaml(String name) throws IOException {
        try (var in = WorkshopToolsTest.class.getClassLoader()
                .getResourceAsStream(ToolDefLoader.RESOURCE_DIR + ToolDefLoader.builtinToolFilename(name))) {
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    @Test
    void everyToolIsReachedAndMatchesItsSchema() throws Exception {
        stagingAMultiFileRefactoringChecksItAsOneChange();
        toolsDocsAndSchemasAreReadable();
        accountsAreNamesOnly();
        builtInsAreNeverDeletedAndADeleteNamesItsDescendants();
        call("validate_tool", "{}");
        call("stage_tool", "{\"name\":\"my-api\",\"operation\":\"create\",\"yaml\":" + json(MY_API) + "}");
        Files.createDirectories(ToolDefLoader.userToolsDir());
        Files.writeString(ToolDefLoader.userToolsDir().resolve("mine.yaml"), "name: mine\n");
        store.setReadTier(session, ReadTier.FULL);
        call("stage_delete_tool", "{\"name\":\"mine\"}");
        call("list_templates", "{}");
        call("read_template", "{\"name\":\"tpl-app\"}");
        call("wait_for_read_answer", "{}");
        assertEquals(results.toolNames(), results.succeeded);
    }

    @Test
    void aChangedStampEndsTheSession() throws Exception {
        backend.stamp(INSTANCE, Metadata.WORKSHOP_SESSION, Metadata.newWorkshopSession());
        assertTrue(failed(call("list_templates", "{}"), "refused"));
        backend.stamp(INSTANCE, Metadata.WORKSHOP_SESSION, session);
        backend.stamp(INSTANCE, Metadata.MCP_CALLER, Metadata.newMcpCallerGrant());
        assertTrue(failed(call("list_templates", "{}"), "refused"));
    }

    @Test
    void theServerBindsOnlyToAWorkshopInstanceWithItsOwnSession() throws Exception {
        backend.instances.put("plain", new ConcurrentHashMap<>(Map.of()));
        assertThrows(WorkshopBinding.Refused.class, () -> WorkshopBinding.bind(backend::metadata, "plain", store));
        assertThrows(WorkshopBinding.Refused.class, () -> WorkshopBinding.bind(backend::metadata, null, store));
        // Both stamps: neither server
        backend.instances.put("both", new ConcurrentHashMap<>(Map.of(Metadata.WORKSHOP_SESSION, session,
                Metadata.MCP_CALLER, Metadata.newMcpCallerGrant())));
        assertThrows(WorkshopBinding.Refused.class, () -> WorkshopBinding.bind(backend::metadata, "both", store));
        // A stamp whose session the host never opened
        backend.instances.put("orphan", new ConcurrentHashMap<>(Map.of(Metadata.WORKSHOP_SESSION, Metadata.newWorkshopSession())));
        assertThrows(WorkshopBinding.Refused.class, () -> WorkshopBinding.bind(backend::metadata, "orphan", store));
        // Another instance carrying this session's id
        backend.instances.put("copy", new ConcurrentHashMap<>(Map.of(Metadata.WORKSHOP_SESSION, session)));
        assertThrows(WorkshopBinding.Refused.class, () -> WorkshopBinding.bind(backend::metadata, "copy", store));
        // A session that names no instance binds none
        var nameless = Metadata.newWorkshopSession();
        store.createSession(nameless, ReadTier.BUILTIN, null, null, null);
        backend.instances.put("nameless", new ConcurrentHashMap<>(Map.of(Metadata.WORKSHOP_SESSION, nameless)));
        assertThrows(WorkshopBinding.Refused.class, () -> WorkshopBinding.bind(backend::metadata, "nameless", store));
        assertNotNull(WorkshopBinding.bind(backend::metadata, INSTANCE, store));
    }

    /** What isx workshop --resume records of an instance renamed since, without which its agent could propose nothing. */
    @Test
    void theServerBindsARenamedInstanceOnceItsSessionNamesIt() throws Exception {
        backend.instances.put("my-workshop", backend.instances.remove(INSTANCE));
        assertThrows(WorkshopBinding.Refused.class, () -> WorkshopBinding.bind(backend::metadata, "my-workshop", store));

        store.recordInstance(session, "my-workshop", null);

        assertEquals(session, WorkshopBinding.bind(backend::metadata, "my-workshop", store).sessionId());
    }

    @Test
    void thePlaybookNamesOnlyToolsThatExist() {
        var tools = new java.util.HashSet<>(results.toolNames());
        var named = java.util.regex.Pattern.compile("\\b[a-z]+_[a-z_]+\\b")
                .matcher(McpPrompt.CRAFT_TEMPLATE.text() + WorkshopMain.INSTRUCTIONS).results()
                .map(m -> m.group()).collect(java.util.stream.Collectors.toSet());
        assertTrue(named.size() >= 10, named.toString());
        assertTrue(tools.containsAll(named), "not tools: " + named.stream().filter(n -> !tools.contains(n)).toList());
        // The workshop serves its own prompt, and the coordinator keeps its own
        assertFalse(McpPrompt.ALL.contains(McpPrompt.CRAFT_TEMPLATE));
    }

    @Test
    void theBundledDocumentationAndSchemasAreThere() {
        var docs = WorkshopDocs.bundled();
        assertTrue(docs.contents().containsKey("README.md"), docs.contents().keySet().toString());
        assertTrue(docs.contents().containsKey("schema/template.json"));
        assertTrue(docs.contents().containsKey("schema/tool.json"));
        assertFalse(docs.search("host-resources", 5).isEmpty());
        assertNotNull(SpawnConfig.load());
    }
}
