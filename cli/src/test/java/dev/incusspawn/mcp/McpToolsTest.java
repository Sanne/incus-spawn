package dev.incusspawn.mcp;

import dev.incusspawn.util.Eventually;
import java.time.Duration;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import dev.incusspawn.Environment;
import dev.incusspawn.config.McpConfig;
import dev.incusspawn.incus.Metadata;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The tools end to end over the protocol, against a {@link FakeBackend}. */
class McpToolsTest {

    @TempDir
    Path home;
    private String realHome;

    private final FakeBackend backend = new FakeBackend()
            .template("tpl-java", true, "maven-3", "claude")
            .template("tpl-secret", true);
    private final McpConfig config = new McpConfig();
    private final McpServerProtocolTest.Captured out = new McpServerProtocolTest.Captured();
    private McpSession session;
    private McpServer server;
    private StructuredResults results;
    private int nextId = 1;

    @BeforeEach
    void setUp() {
        realHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString()); // the audit log goes here
        config.setTemplates(List.of("tpl-java"));
        wire(s -> false);
    }

    /** A session whose view of other sessions is {@code alive}, and the server over its tools. */
    private void wire(Predicate<SessionId> alive) {
        wire(new SessionId(4242, 1), alive);
    }

    /** {@link #wire(Predicate)}, as session {@code id}: a later session of the same user. */
    private void wire(SessionId id, Predicate<SessionId> alive) {
        session = new McpSession(id, "alice", 1, "/work", backend, () -> config, alive);
        var all = new McpTools(session, backend, new TemplatePolicy(backend, () -> config),
                new Tasks(session, backend, () -> config)).all();
        results = new StructuredResults(all);
        server = new McpServer(out, all, "1", null, null);
    }

    @AfterEach
    void tearDown() {
        System.setProperty("user.home", realHome);
    }

    private JqValue call(String tool, String args) throws Exception {
        var id = nextId++;
        server.handle("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\",\"params\":{\"name\":\""
                + tool + "\",\"arguments\":" + args + "}}");
        server.awaitIdle();
        return results.check(tool, out.byId(id).path("result"));
    }

    private static String text(JqValue result) {
        return result.path("content").getElement(0).path("text").asText();
    }

    private String createJava() throws Exception {
        var result = call("create_instance", "{\"template\":\"tpl-java\"}");
        assertFalse(result.path("isError").asBoolean(false), text(result));
        return result.path("structuredContent").path("instance").asText();
    }

    @Test
    void onlyApprovedTemplatesAreListed() throws Exception {
        var listed = call("list_templates", "{}").path("structuredContent").path("templates");
        assertEquals(1, listed.size());
        assertEquals("tpl-java", listed.getElement(0).path("template").asText());
        assertTrue(listed.getElement(0).path("supports_delegate").asBoolean(false));
    }

    @Test
    void theCeilingsAreListedWithTheTemplates() throws Exception {
        config.setMaxInstances(12);
        config.setMaxConcurrentTasks(10);
        var listed = call("list_templates", "{}").path("structuredContent");
        assertEquals(12, listed.path("max_instances").asInt(0));
        assertEquals(10, listed.path("max_concurrent_tasks").asInt(0));
    }

    @Test
    void aCoordinatorWhoseTemplateListsNothingIsToldWhyItSeesNoTemplate() throws Exception {
        // #1812: tpl-java is approved in mcp.yaml, but tpl-coord's definition lists nothing
        var coord = new dev.incusspawn.config.ImageDef();
        coord.setName("tpl-coord");
        java.util.function.Function<McpConfig, dev.incusspawn.config.McpScope> scope =
                c -> dev.incusspawn.config.McpScope.coordinator("tpl-coord", null, java.util.Map.of("tpl-coord", coord), c.templates());
        session = new McpSession(new SessionId(4242, 1), "alice", 1, "/work", backend, () -> config, scope, s -> false);
        var all = new McpTools(session, backend, new TemplatePolicy(backend, () -> config, scope),
                new Tasks(session, backend, () -> config)).all();
        results = new StructuredResults(all);
        server = new McpServer(out, all, "1", null, null);

        var listed = call("list_templates", "{}");
        assertEquals(0, listed.path("structuredContent").path("templates").size());
        var note = listed.path("structuredContent").path("scope_note").asText("");
        assertTrue(note.contains("tpl-coord declares no coordinator.control-over"), note);
        assertTrue(text(listed).contains(note), text(listed));
        var refused = call("create_instance", "{\"template\":\"tpl-java\"}");
        assertTrue(refused.path("isError").asBoolean(false));
        assertTrue(text(refused).contains("under coordinator.control-over in tpl-coord"), text(refused));
    }

    @Test
    void withNothingApprovedTheAgentIsToldWhoCanApprove() throws Exception {
        config.setTemplates(List.of());
        assertTrue(text(call("list_templates", "{}")).contains("templates in ~/.config/incus-spawn/mcp.yaml"));
    }

    @Test
    void creatingStampsTheInstanceAsThisSessions() throws Exception {
        var name = createJava();
        assertTrue(name.startsWith("mcp-java-"));
        assertEquals("4242-1", backend.instances.get(name).get(Metadata.MCP_SESSION));
        assertTrue(Files.readString(Environment.mcpLogFile()).contains("tool=create_instance"));
    }

    @Test
    void anUnapprovedTemplateIsRefused() throws Exception {
        var result = call("create_instance", "{\"template\":\"tpl-secret\"}");
        assertTrue(result.path("isError").asBoolean(false));
        assertEquals(List.of(), session.instances());
    }

    @Test
    void aFailedCreateLeavesNoReservationBehind() throws Exception {
        config.setMaxInstances(1);
        backend.createFailure = new ToolError(ToolError.Code.UNAVAILABLE, "proxy is down");
        assertTrue(call("create_instance", "{\"template\":\"tpl-java\"}").path("isError").asBoolean(false));
        backend.createFailure = null;
        createJava();
    }

    @Test
    void execRunsInTheInstanceAndReportsTheOutcome() throws Exception {
        var name = createJava();
        backend.execStdout = "BUILD SUCCESS\n";
        backend.execExit = 0;
        var result = text(call("exec", "{\"instance\":\"" + name + "\",\"command\":\"mvn verify\","
                + "\"env\":{\"CI\":\"1\"}}"));
        assertTrue(result.startsWith("exit_code: 0\n"), result);
        assertTrue(result.contains("--- stdout ---\nBUILD SUCCESS\n"), result);
        assertTrue(result.contains("--- stderr: (empty) ---"), result);
        var script = backend.scripts.getLast();
        assertTrue(script.contains("cd -- '/home/agentuser'"), script);
        assertTrue(script.contains("export CI='1'"), script);
        assertTrue(script.contains("bash -c 'mvn verify'"), script);
        assertFalse(script.contains("timeout"), "no limit unless the agent sets one");
    }

    @Test
    void aRunningBoxIsGivenItsSecretBeforeAnythingRunsInIt() throws Exception {
        // #1975: Incus restores a running box after a host reboot with an empty /run/isx, and
        // isx mcp ran commands in it as it was, so every model call in it got a 401
        var name = createJava();
        backend.secretChecks.clear();
        var before = backend.scripts.size();
        call("exec", "{\"instance\":\"" + name + "\",\"command\":\"claude -p hi\"}");
        assertEquals(List.of(name + "@" + before), backend.secretChecks, "checked once, before the command");

        backend.secretChecks.clear();
        var start = call("start_instance", "{\"instance\":\"" + name + "\"}");
        assertTrue(start.path("structuredContent").path("already").asBoolean(false), text(start));
        assertEquals(List.of(name + "@" + backend.scripts.size()), backend.secretChecks, "already running is not yet ready");
    }

    @Test
    void aTimeoutTheAgentSetIsReportedAsSuch() throws Exception {
        var name = createJava();
        backend.execExit = 124;
        var result = text(call("exec", "{\"instance\":\"" + name + "\",\"command\":\"sleep 9\","
                + "\"timeout_seconds\":5}"));
        assertTrue(result.startsWith("exit_code: 124 (killed: timeout of 5s reached)"), result);
    }

    @Test
    void anEnvironmentNameOrTimeLimitTheScriptRefusesIsTheClientsMistake() throws Exception {
        var name = createJava();
        var before = backend.scripts.size();
        for (var args : List.of("\"env\":{\"A-B\":\"1\"}", "\"env\":{\"A-B\":\"1\"},\"background\":true", "\"timeout_seconds\":0")) {
            var result = call("exec", "{\"instance\":\"" + name + "\",\"command\":\"true\"," + args + "}");
            assertTrue(result.path("isError").asBoolean(false), args);
            assertEquals("invalid_argument", result.path("_meta").path("dev.incusspawn/error").path("code").asText(), args);
        }
        assertEquals(before, backend.scripts.size(), "nothing ran");
    }

    @Test
    void execRefusesAnInstanceItDoesNotOwn() throws Exception {
        backend.instance("users-box", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE));
        var result = call("exec", "{\"instance\":\"users-box\",\"command\":\"rm -rf ~\"}");
        assertTrue(result.path("isError").asBoolean(false));
        assertEquals(List.of(), backend.scripts);
    }

    @Test
    void longOutputIsTruncatedToTheEnd() throws Exception {
        var name = createJava();
        backend.execStdout = "x".repeat(10_000) + "THE END\n";
        var result = text(call("exec", "{\"instance\":\"" + name + "\",\"command\":\"make\","
                + "\"max_output_bytes\":1000}"));
        assertTrue(result.contains("--- stdout (last 1000 of 10008 bytes) ---"), result);
        assertTrue(result.contains("THE END"), result);
    }

    @Test
    void destroyAndKeepActOnlyOnOwnInstances() throws Exception {
        var a = createJava();
        var b = createJava();
        assertFalse(call("keep_instance", "{\"instance\":\"" + a + "\"}").path("isError").asBoolean(false));
        assertFalse(call("destroy_instance", "{\"instance\":\"" + b + "\"}").path("isError").asBoolean(false));
        assertEquals(List.of(b), backend.destroyed);
        assertTrue(call("destroy_instance", "{\"instance\":\"tpl-java\"}").path("isError").asBoolean(false));
        assertTrue(backend.instances.containsKey("tpl-java"));

        var listed = call("list_instances", "{}").path("structuredContent").path("instances");
        assertEquals(1, listed.size());
        assertTrue(listed.getElement(0).path("kept").asBoolean(false));

        // Deleted behind the session's back: destroying it says it was already gone, as stop and start do.
        var c = createJava();
        backend.instances.remove(c);
        var gone = call("destroy_instance", "{\"instance\":\"" + c + "\"}");
        assertTrue(gone.path("structuredContent").path("already").asBoolean(false), gone.toString());
    }

    @Test
    void anotherLiveSessionsInstanceIsListedWithWhatIsStampedAndNothingMade() throws Exception {
        wire(s -> true);
        backend.instance("mcp-java-a-abcde", Map.of(Metadata.PROFILE, "tpl-java", Metadata.MCP_OWNER, "alice",
                Metadata.MCP_SESSION, "9-9", Metadata.MCP_CLIENT, "claude-code"));
        backend.instance("mcp-java-b-abcde", Map.of(Metadata.PROFILE, "tpl-java", Metadata.MCP_OWNER, "alice",
                Metadata.MCP_SESSION, "not-a-session"));
        backend.instance("mcp-java-kept-abcde", Map.of(Metadata.PROFILE, "tpl-java", Metadata.MCP_OWNER, "alice",
                Metadata.MCP_SESSION, "9-9", Metadata.MCP_KEPT, "true"));
        var listed = call("list_instances", "{}").path("structuredContent").path("instances");
        var byName = new HashMap<String, io.hyperfoil.tools.jjq.value.JqValue>();
        listed.asList().forEach(i -> byName.put(i.path("instance").asText(), i));
        assertEquals(Set.of("mcp-java-a-abcde", "mcp-java-b-abcde"), byName.keySet(),
                "a kept instance is the user's, even while a live session still holds it");
        var a = byName.get("mcp-java-a-abcde");
        assertEquals("held", a.path("state").asText());
        assertEquals("9-9", a.path("held_by").asText());
        assertEquals("claude-code", a.path("held_by_client").asText());
        assertFalse(a.path("kept").asBoolean(false));
        var b = byName.get("mcp-java-b-abcde");
        assertEquals("held", b.path("state").asText(), "an unreadable session stamp counts as held");
        assertTrue(b.path("held_by").isMissingNode(), "no session id is made up: " + b);
        assertTrue(b.path("held_by_client").isMissingNode());
    }

    @Test
    void aPurposeIsStampedAndListed() throws Exception {
        var r = call("create_instance", "{\"template\":\"tpl-java\",\"name_hint\":\"870-impl\",\"purpose\":\"#870 implement\"}");
        var name = r.path("structuredContent").path("instance").asText();
        assertEquals("#870 implement", backend.instances.get(name).get(Metadata.MCP_PURPOSE));
        assertTrue(text(call("list_instances", "{}")).contains("\"purpose\" : \"#870 implement\""));
    }

    @Test
    void execCanAnswerAQuestionInsteadOfReturningItsOutput() throws Exception {
        var name = createJava();
        backend.execStdout = "exit=3\nsummarised=900 lines, 40000 bytes\n---\nTwo tests fail: FooTest, BarTest.\n";
        var result = text(call("exec", "{\"instance\":\"" + name + "\",\"command\":\"mvn verify\","
                + "\"ask\":\"which tests fail?\"}"));
        assertTrue(result.startsWith("exit_code: 3\n"), "the command's exit code, not the summary's: " + result);
        assertTrue(result.contains("summarised: 900 lines, 40000 bytes"), result);
        assertTrue(result.contains("Two tests fail: FooTest, BarTest."), result);
        var script = backend.scripts.getLast();
        assertTrue(script.contains("--model 'haiku'"), script);
        assertFalse(script.contains("which tests fail"), "the question travels encoded, never as shell text");
        assertTrue(call("exec", "{\"instance\":\"" + name + "\",\"command\":\"x\",\"ask\":\"q\",\"background\":true}")
                .path("isError").asBoolean(false));
    }

    private JqValue fork(String source, String extra) throws Exception {
        return call("create_instance", "{\"from_instance\":\"" + source + "\"" + extra + "}");
    }

    @Test
    void aForkIsABranchOfAStoppedInstanceThisSessionHolds() throws Exception {
        var source = createJava();
        call("keep_instance", "{\"instance\":\"" + source + "\"}");
        backend.stamp(source, Metadata.MCP_PURPOSE, "prepared");
        backend.stamp(source, Metadata.ACCOUNT_PREFIX + "claude", "work");
        call("stop_instance", "{\"instance\":\"" + source + "\"}");

        backend.metadataReads.set(0);
        var result = fork(source, ",\"name_hint\":\"review\",\"purpose\":\"correctness review\"");
        assertFalse(result.path("isError").asBoolean(false), text(result));
        assertEquals(1, backend.metadataReads.get(), "ownership, status and lineage come from one read");
        var node = result.path("structuredContent");
        var name = node.path("instance").asText();
        assertTrue(name.startsWith("mcp-java-review-"), name);
        assertEquals("tpl-java", node.path("template").asText());
        assertEquals(source, node.path("forked_from").asText());
        assertEquals(List.of(source + " -> " + name), backend.forks);

        var config = backend.instances.get(name);
        assertEquals("4242-1", config.get(Metadata.MCP_SESSION));
        assertEquals("alice", config.get(Metadata.MCP_OWNER));
        assertEquals("correctness review", config.get(Metadata.MCP_PURPOSE));
        assertEquals("work", config.get(Metadata.ACCOUNT_PREFIX + "claude"), "the source's pins come along");
        assertFalse(config.containsKey(Metadata.MCP_KEPT), "a fork of a kept instance is not kept");
        assertTrue(backend.scripts.stream().anyMatch(sc -> sc.equals(TaskScripts.clear())),
                "the fork starts without the source's tasks");

        // A fork is an instance like any other: it can be used, stopped and forked again.
        assertFalse(call("exec", "{\"instance\":\"" + name + "\",\"command\":\"true\"}").path("isError").asBoolean(false));
        call("stop_instance", "{\"instance\":\"" + name + "\"}");
        var again = fork(name, "");
        assertFalse(again.path("isError").asBoolean(false), text(again));
        assertEquals("tpl-java", again.path("structuredContent").path("template").asText());
    }

    @Test
    void onlyAStoppedInstanceThisSessionHoldsCanBeForked() throws Exception {
        var running = createJava();
        var r = fork(running, "");
        assertTrue(r.path("isError").asBoolean(false));
        assertTrue(text(r).contains("stop_instance"), text(r));

        backend.instance("users-box", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.PROFILE, "tpl-java"));
        backend.stopped.add("users-box");
        assertTrue(fork("users-box", "").path("isError").asBoolean(false));

        assertTrue(call("create_instance", "{}").path("isError").asBoolean(false), "neither");
        assertTrue(call("create_instance", "{\"template\":\"tpl-java\",\"from_instance\":\"" + running + "\"}")
                .path("isError").asBoolean(false), "both");
        assertEquals(List.of(), backend.forks);
    }

    @Test
    void aForkIsRefusedOnceItsTemplateIsNoLongerApproved() throws Exception {
        var source = createJava();
        call("stop_instance", "{\"instance\":\"" + source + "\"}");
        config.setTemplates(List.of("tpl-secret"));
        var r = fork(source, "");
        assertTrue(r.path("isError").asBoolean(false));
        assertTrue(text(r).contains("not approved"), text(r));
        assertEquals(List.of(), backend.forks);
    }

    @Test
    void anExecsOutputIsHandedOnAsPrinted() throws Exception {
        var name = createJava();
        backend.execStdout = "https://bob:hunter2secret@git.example/x\n";
        var r = call("exec", "{\"instance\":\"" + name + "\",\"command\":\"cat config\"}");
        assertEquals(backend.execStdout, r.path("structuredContent").path("stdout").asText());
    }

    @Test
    void whyAnAskFailedQuotesNoCredential() {
        var url = "https://bob:hunter2secret@git.example/x";
        var answer = AskScript.parse("exit=0\nsummarised=1 lines, 9 bytes\n---\nIt clones " + url
                + "\n(the summary failed, exit 1: proxy " + url + ")\n").text();
        assertEquals("It clones " + url + "\n(the summary failed, exit 1: proxy https://bob:<isx:redacted:url-credentials>@git.example/x)", answer);
    }

    @Test
    void aForkCountsAgainstTheInstanceLimit() throws Exception {
        config.setMaxInstances(2);
        var source = createJava();
        call("stop_instance", "{\"instance\":\"" + source + "\"}");
        assertFalse(fork(source, "").path("isError").asBoolean(false));
        var r = fork(source, "");
        assertTrue(r.path("isError").asBoolean(false));
        assertTrue(text(r).contains("max-instances in mcp.yaml"), text(r));
    }

    @Test
    void aForkWhoseTasksCannotBeClearedIsRemoved() throws Exception {
        var source = createJava();
        call("stop_instance", "{\"instance\":\"" + source + "\"}");
        backend.execExit = 1;
        var r = fork(source, "");
        assertTrue(r.path("isError").asBoolean(false));
        var name = backend.forks.getFirst().split(" -> ")[1];
        assertEquals(List.of(name), backend.destroyed);
        assertEquals(1, session.instances().size(), "only the source is held");
    }

    @Test
    void aBlankTemplateBesideFromInstanceIsNoTemplate() throws Exception {
        var source = createJava();
        call("stop_instance", "{\"instance\":\"" + source + "\"}");
        var r = fork(source, ",\"template\":\"\"");
        assertFalse(r.path("isError").asBoolean(false), text(r));
    }

    @Test
    void anInstanceInErrorIsNeitherRunningNorStopped() throws Exception {
        var name = createJava();
        backend.statuses.put(name, "Error");
        var exec = call("exec", "{\"instance\":\"" + name + "\",\"command\":\"ls\"}");
        assertTrue(text(exec).contains("is error, which isx mcp cannot change. Ask the user"), text(exec));
        assertTrue(text(fork(name, "")).contains("is error, not stopped"));
        var start = call("start_instance", "{\"instance\":\"" + name + "\"}");
        assertTrue(start.path("isError").asBoolean(false), "never reported started when nothing could start it");
        assertTrue(text(start).contains("only a stopped instance can be started"), text(start));
        backend.statuses.put(name, "Frozen");
        assertTrue(text(call("exec", "{\"instance\":\"" + name + "\",\"command\":\"ls\"}")).contains("is frozen"));
    }

    @Test
    void activityIsWhatTheProxyCountedForTheInstance() throws Exception {
        var name = createJava();
        var since = java.time.Instant.parse("2026-10-05T08:00:00Z");
        var ended = java.time.Instant.now().minusSeconds(90);
        backend.activity = new dev.incusspawn.proxy.ProxyActivity(Map.of(
                name, new dev.incusspawn.proxy.ProxyActivity.Instance(since, 12, 0, ended.minusSeconds(20), ended,
                        1_000, 300, 40_000, 2_000),
                "someone-elses", new dev.incusspawn.proxy.ProxyActivity.Instance(ended, 99, 1, ended, null, 1, 1, 1, 1)));

        var result = call("instance_activity", "{\"instance\":\"" + name + "\"}");

        assertFalse(result.path("isError").asBoolean(false), text(result));
        var node = io.hyperfoil.tools.jjq.value.JqValues.parse(text(result));
        assertEquals(name, node.path("instance").asText());
        assertEquals("2026-10-05T08:00:00Z", node.path("counting_since").asText());
        assertEquals(12, node.path("requests").asLong(0));
        assertEquals(0, node.path("requests_in_flight").asLong(0));
        assertEquals(ended.toString(), node.path("last_response_at").asText());
        assertTrue(node.path("idle_seconds").asLong(0) >= 90, node.toString());
        assertEquals(1_000, node.path("input_tokens").asLong(0));
        assertEquals(300, node.path("output_tokens").asLong(0));
        assertEquals(40_000, node.path("cache_read_input_tokens").asLong(0));
        assertEquals(2_000, node.path("cache_creation_input_tokens").asLong(0));
    }

    @Test
    void activityAddsAllOfTheInstancesTrafficToItsModelCalls() throws Exception {
        // #935: only added fields; the model-call ones above keep their names and meaning
        var name = createJava();
        var at = java.time.Instant.parse("2026-10-11T10:00:00Z");
        backend.activity = new dev.incusspawn.proxy.ProxyActivity(Map.of(
                name, new dev.incusspawn.proxy.ProxyActivity.Instance(at, 1, 0, at, at, 0, 0, 0, 0,
                        new dev.incusspawn.proxy.ProxyActivity.Traffic(
                                new dev.incusspawn.proxy.ProxyActivity.Counts(7, 2, at.plusSeconds(5), 300, 9000), Map.of()))));

        var node = io.hyperfoil.tools.jjq.value.JqValues.parse(text(call("instance_activity", "{\"instance\":\"" + name + "\"}")));

        assertEquals(1, node.path("requests").asLong(0));
        assertEquals(7, node.path("traffic_requests").asLong(0));
        assertEquals(2, node.path("traffic_in_flight").asLong(0));
        assertEquals("2026-10-11T10:00:05Z", node.pathText("last_traffic_at", ""));
        assertEquals(300, node.path("traffic_request_bytes").asLong(0));
        assertEquals(9000, node.path("traffic_response_bytes").asLong(0));
    }

    @Test
    void anInstanceThatNeverCalledReadsAsZeroAndACallInFlightIsNotIdle() throws Exception {
        var name = createJava();
        var silent = io.hyperfoil.tools.jjq.value.JqValues.parse(text(call("instance_activity", "{\"instance\":\"" + name + "\"}")));
        assertEquals(0, silent.path("requests").asLong(0));
        assertTrue(silent.path("last_request_at").isMissingNode());
        assertTrue(silent.path("counting_since").isMissingNode(), "an instance the proxy does not know: nothing to subtract from");
        assertTrue(silent.path("idle_seconds").isMissingNode());

        var now = java.time.Instant.now();
        backend.activity = new dev.incusspawn.proxy.ProxyActivity(Map.of(
                name, new dev.incusspawn.proxy.ProxyActivity.Instance(now, 2, 1, now, now.minusSeconds(600), 0, 0, 0, 0)));
        var busy = io.hyperfoil.tools.jjq.value.JqValues.parse(text(call("instance_activity", "{\"instance\":\"" + name + "\"}")));
        assertEquals(1, busy.path("requests_in_flight").asLong(0));
        assertFalse(busy.has("idle_seconds"), "a long call in flight is work, not silence");
    }

    @Test
    void activityIsOnlyForOwnInstancesAndSaysWhenTheProxyCannotAnswer() throws Exception {
        backend.instance("users-box", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE));
        assertTrue(call("instance_activity", "{\"instance\":\"users-box\"}").path("isError").asBoolean(false));

        var name = createJava();
        backend.activity = null;
        var down = call("instance_activity", "{\"instance\":\"" + name + "\"}");
        assertTrue(down.path("isError").asBoolean(false));
        assertTrue(text(down).contains("isx proxy status"), text(down));
        assertEquals("unavailable", down.path("_meta").path(ToolResult.ERROR_META).path("code").asText());
    }

    // --- idempotency keys (#1011) ---

    private io.hyperfoil.tools.jjq.value.JqValue createKeyed(String key) throws Exception {
        return call("create_instance", "{\"template\":\"tpl-java\",\"idempotency_key\":\"" + key + "\"}");
    }

    private static String code(io.hyperfoil.tools.jjq.value.JqValue result) {
        return result.path("_meta").path(ToolResult.ERROR_META).path("code").asText();
    }

    /** The instances made through isx mcp, by name. */
    private Set<String> made() {
        return backend.mcpInstances().keySet();
    }

    @Test
    void theSameKeyTwiceMakesOneInstanceAndSaysTheSecondCallMadeNothing() throws Exception {
        var first = createKeyed("issue-1011:impl");
        assertFalse(first.path("isError").asBoolean(false), text(first));
        var name = first.path("structuredContent").path("instance").asText();
        assertFalse(first.path("structuredContent").has("replayed"), "a create that made it says nothing of replays");
        assertEquals("issue-1011:impl", backend.instances.get(name).get(Metadata.MCP_IDEMPOTENCY_KEY));

        var again = createKeyed("issue-1011:impl");
        assertFalse(again.path("isError").asBoolean(false), text(again));
        var replayed = again.path("structuredContent");
        assertEquals(name, replayed.path("instance").asText());
        assertTrue(replayed.path("replayed").asBoolean(false));
        assertEquals("tpl-java", replayed.path("template").asText());
        assertEquals("10.0.0.2", replayed.path("ip").asText(), "rebuilt from what Incus holds: " + replayed);
        assertEquals("/home/agentuser", replayed.path("workdir").asText());
        assertTrue(replayed.path("supports_delegate").asBoolean(false));
        assertEquals(Set.of(name), made());

        var other = createKeyed("issue-1011:review");
        assertFalse(other.path("isError").asBoolean(false), text(other));
        assertEquals(2, made().size(), "a different key is a different instance");
    }

    @Test
    void aKeyedCreateLooksForItsKeyInTheListingItReservesWith() throws Exception {
        backend.listings.set(0);
        createJava();
        assertEquals(1, backend.listings.get(), "a create without a key reads what it always did");
        backend.listings.set(0);
        var reads = backend.metadataReads.get();
        createKeyed("k1");
        assertEquals(2, backend.listings.get(), "one listing before the copy, one after it");
        assertEquals(reads, backend.metadataReads.get(), "and nothing else");
        backend.listings.set(0);
        createKeyed("k1");
        assertEquals(1, backend.listings.get(), "a replay held here is one listing");
        assertEquals(reads, backend.metadataReads.get());
    }

    @Test
    void aKeyThatIsNotOneIsRefused() throws Exception {
        for (var bad : List.of("", "has space", "semi;colon", "x".repeat(65), "\u00e9t\u00e9")) {
            var r = createKeyed(bad);
            assertTrue(r.path("isError").asBoolean(false), bad);
            assertEquals("invalid_argument", code(r), bad);
        }
        assertEquals(Set.of(), made());
        assertFalse(createKeyed("A-z.0_9:" + "x".repeat(56)).path("isError").asBoolean(false), "64 of the allowed characters");
    }

    @Test
    void aKeyRepeatedForAnotherInstanceIsRefusedNotRedirected() throws Exception {
        config.setTemplates(List.of("tpl-java", "tpl-secret"));
        var name = createKeyed("k1").path("structuredContent").path("instance").asText();
        var otherTemplate = call("create_instance", "{\"template\":\"tpl-secret\",\"idempotency_key\":\"k1\"}");
        assertTrue(otherTemplate.path("isError").asBoolean(false));
        assertEquals("invalid_argument", code(otherTemplate));
        assertTrue(text(otherTemplate).contains(name) && text(otherTemplate).contains("tpl-java"), text(otherTemplate));

        var source = createJava();
        call("stop_instance", "{\"instance\":\"" + source + "\"}");
        var asFork = fork(source, ",\"idempotency_key\":\"k1\"");
        assertTrue(asFork.path("isError").asBoolean(false));
        assertEquals("invalid_argument", code(asFork));
        assertEquals(List.of(), backend.forks);

        var forked = fork(source, ",\"idempotency_key\":\"k2\"");
        assertFalse(forked.path("isError").asBoolean(false), text(forked));
        var fromTemplate = createKeyed("k2");
        assertEquals("invalid_argument", code(fromTemplate), "a fork's key is not its template's: " + text(fromTemplate));
        var forkAgain = fork(source, ",\"idempotency_key\":\"k2\"");
        assertTrue(forkAgain.path("structuredContent").path("replayed").asBoolean(false), text(forkAgain));
        assertEquals(source, forkAgain.path("structuredContent").path("forked_from").asText());
    }

    @Test
    void aForkCarriesItsOwnKeyOrNone() throws Exception {
        var source = createKeyed("k1").path("structuredContent").path("instance").asText();
        call("stop_instance", "{\"instance\":\"" + source + "\"}");

        var plain = fork(source, "").path("structuredContent").path("instance").asText();
        assertFalse(backend.forkStamps.getLast().containsKey(Metadata.MCP_IDEMPOTENCY_KEY));
        assertFalse(backend.instances.get(plain).containsKey(Metadata.MCP_IDEMPOTENCY_KEY),
                "the copy drops its source's (InterruptedBranchTest has it on a real copy request)");

        var keyed = fork(source, ",\"idempotency_key\":\"k2\"").path("structuredContent").path("instance").asText();
        assertEquals("k2", backend.forkStamps.getLast().get(Metadata.MCP_IDEMPOTENCY_KEY));
        assertEquals("k2", backend.instances.get(keyed).get(Metadata.MCP_IDEMPOTENCY_KEY));

        var replay = createKeyed("k1").path("structuredContent");
        assertEquals(source, replay.path("instance").asText(), "the source's key names the source, never a fork of it");
    }

    @Test
    void aKeptInstancesKeyIsRefused() throws Exception {
        var name = createKeyed("k1").path("structuredContent").path("instance").asText();
        call("keep_instance", "{\"instance\":\"" + name + "\"}");
        var r = createKeyed("k1");
        assertTrue(r.path("isError").asBoolean(false));
        assertEquals("refused", code(r));
        assertTrue(text(r).contains("list_instances"), text(r));
        assertEquals(Set.of(name), made(), "refused, not made again");
    }

    /** An instance another session made under {@code key}: held by {@code session}, from tpl-java. */
    private void madeElsewhere(String name, String key, String session, boolean finished) {
        var config = new HashMap<>(Map.of(Metadata.PROFILE, "tpl-java", Metadata.PARENT, "tpl-java",
                Metadata.MCP_OWNER, "alice", Metadata.MCP_SESSION, session, Metadata.MCP_IDEMPOTENCY_KEY, key));
        if (finished) config.put(Metadata.STATIC_IP, "10.0.0.9");
        backend.instance(name, config);
    }

    @Test
    void aKeyAnotherLiveSessionHoldsIsRefusedPointingAtAdoption() throws Exception {
        wire(s -> true);
        madeElsewhere("mcp-java-theirs", "k1", "9-9", true);
        var r = createKeyed("k1");
        assertTrue(r.path("isError").asBoolean(false));
        assertEquals("not_held", code(r));
        assertTrue(text(r).contains("adopt_instance"), text(r));
        assertEquals(Set.of("mcp-java-theirs"), made());
        assertEquals("9-9", backend.instances.get("mcp-java-theirs").get(Metadata.MCP_SESSION), "and not taken");
    }

    @Test
    void anotherUsersKeyIsNotMine() throws Exception {
        madeElsewhere("mcp-java-bobs", "k1", "9-9", true);
        backend.stamp("mcp-java-bobs", Metadata.MCP_OWNER, "bob");
        var r = createKeyed("k1");
        assertFalse(r.path("structuredContent").path("replayed").asBoolean(false), text(r));
        assertEquals("bob", backend.instances.get("mcp-java-bobs").get(Metadata.MCP_OWNER));
    }

    @Test
    void afterTheSessionIsReplacedTheKeyAdoptsTheOrphan() throws Exception {
        var name = createKeyed("k1").path("structuredContent").path("instance").asText();
        session.release();
        wire(new SessionId(5151, 2), s -> false);
        var r = createKeyed("k1");
        assertFalse(r.path("isError").asBoolean(false), text(r));
        assertEquals(name, r.path("structuredContent").path("instance").asText());
        assertTrue(r.path("structuredContent").path("replayed").asBoolean(false));
        assertEquals("5151-2", backend.instances.get(name).get(Metadata.MCP_SESSION), "adopted, with adopt's checks");
        assertFalse(backend.instances.get(name).containsKey(Metadata.MCP_ORPHANED));
        assertTrue(session.holds(name));
        assertEquals(Set.of(name), made());
    }

    @Test
    void anOrphanWhoseTemplateIsNoLongerApprovedIsNotReplayed() throws Exception {
        madeElsewhere("mcp-java-old", "k1", "9-9", true);
        config.setTemplates(List.of("tpl-secret"));
        var r = createKeyed("k1");
        assertEquals("not_approved", code(r), text(r));
        assertEquals("9-9", backend.instances.get("mcp-java-old").get(Metadata.MCP_SESSION));
    }

    @Test
    void aKeyedCreateThatRacedAnEarlierCopyGivesWayToIt() throws Exception {
        // A session that died while Incus went on copying: its copy is listed after this create looked.
        backend.onCreate = () -> {
            backend.onCreate = null;
            madeElsewhere("mcp-java-earlier", "k1", "9-9", true);
            backend.createdAt.put("mcp-java-earlier", "2026-10-06T07:00:00Z");
        };
        var r = createKeyed("k1");
        assertFalse(r.path("isError").asBoolean(false), text(r));
        assertEquals("mcp-java-earlier", r.path("structuredContent").path("instance").asText());
        assertTrue(r.path("structuredContent").path("replayed").asBoolean(false));
        assertEquals(1, backend.destroyed.size(), "its own copy is gone: " + backend.destroyed);
        assertEquals(Set.of("mcp-java-earlier"), made());
        assertEquals("4242-1", backend.instances.get("mcp-java-earlier").get(Metadata.MCP_SESSION));
        assertEquals(List.of("mcp-java-earlier"), session.instances().stream().map(McpSession.Owned::name).toList());
    }

    @Test
    void aKeyedCreateThatRacedALaterCopyKeepsItsOwn() throws Exception {
        // The other create began after this one: it is the one to give way, when it looks again.
        backend.onCreate = () -> {
            backend.onCreate = null;
            madeElsewhere("mcp-java-later", "k1", "9-9", true);
            backend.createdAt.put("mcp-java-later", "2026-10-06T09:00:00Z");
        };
        var r = createKeyed("k1");
        var name = r.path("structuredContent").path("instance").asText();
        assertTrue(name.startsWith("mcp-java-") && !name.equals("mcp-java-later"), text(r));
        assertFalse(r.path("structuredContent").has("replayed"));
        assertEquals(List.of(), backend.destroyed);
    }

    @Test
    void aCopyADeadSessionNeverFinishedIsNoInstanceTheKeyMade() throws Exception {
        // Cut off between the copy and the branch's configuration: no address, never started.
        madeElsewhere("mcp-java-halfmade", "k1", "9-9", false);
        var r = createKeyed("k1");
        var name = r.path("structuredContent").path("instance").asText();
        assertFalse(r.path("structuredContent").has("replayed"), text(r));
        assertTrue(!name.equals("mcp-java-halfmade"), name);
        // From now on the key answers with the one made properly, however the two compare.
        assertEquals(name, createKeyed("k1").path("structuredContent").path("instance").asText());
    }

    @Test
    void aKeyedCreateStillUnderWayIsBusyNotDoubled() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        backend.onCreate = () -> {
            entered.countDown();
            try {
                release.await(10, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        var args = "{\"template\":\"tpl-java\",\"idempotency_key\":\"k1\"}";
        server.handle("{\"jsonrpc\":\"2.0\",\"id\":901,\"method\":\"tools/call\",\"params\":{\"name\":\"create_instance\",\"arguments\":" + args + "}}");
        assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS), "first copy under way");
        server.handle("{\"jsonrpc\":\"2.0\",\"id\":902,\"method\":\"tools/call\",\"params\":{\"name\":\"create_instance\",\"arguments\":" + args + "}}");
        Eventually.holdsWithin(Duration.ofSeconds(5), () -> !(out.sent.stream().noneMatch(m -> m.path("id").asInt(0) == 902)));
        assertEquals("busy", code(out.byId(902).path("result")), out.byId(902).toString());
        release.countDown();
        server.awaitIdle();
        backend.onCreate = null;
        var name = out.byId(901).path("result").path("structuredContent").path("instance").asText();
        assertEquals(Set.of(name), made());
        assertEquals(name, createKeyed("k1").path("structuredContent").path("instance").asText());
    }

    /** A copy a live session is still making from tpl-java under {@code key}: as Incus lists it before configureBranch. */
    private void inFlightElsewhere(String name, String key) {
        var config = new HashMap<>(backend.instances.get("tpl-java"));
        config.put(Metadata.TYPE, Metadata.TYPE_CLONE);
        config.putAll(Map.of(Metadata.MCP_OWNER, "alice", Metadata.MCP_SESSION, "9-9", Metadata.MCP_IDEMPOTENCY_KEY, key));
        backend.instance(name, config);
    }

    @Test
    void aRepeatWhileAnotherSessionIsStillMakingTheInstanceIsNotHeldNotAMismatch() throws Exception {
        wire(s -> true);
        // Still the template's copy: its parent is the template's own, which would read as a fork of it.
        inFlightElsewhere("mcp-java-theirs", "k1");
        var r = createKeyed("k1");
        assertEquals("not_held", code(r), text(r));
        assertFalse(text(r).contains("new key"), "never advice that makes a second instance: " + text(r));
    }

    @Test
    void aCreateThatGivesWayToACopyStillBeingMadeIsNotHeldNotAMismatch() throws Exception {
        wire(s -> true);
        backend.onCreate = () -> {
            backend.onCreate = null;
            inFlightElsewhere("mcp-java-theirs", "k1");
            backend.createdAt.put("mcp-java-theirs", "2026-10-06T07:00:00Z");
        };
        var r = createKeyed("k1");
        assertEquals("not_held", code(r), text(r));
        assertEquals(Set.of("mcp-java-theirs"), made(), "its own copy gave way");
    }

    @Test
    void aForkADeadSessionNeverFinishedIsNoInstanceTheKeyMade() throws Exception {
        var source = createJava();
        call("stop_instance", "{\"instance\":\"" + source + "\"}");
        // The session dies between the fork's copy and its configuration.
        backend.onCreate = () -> {
            backend.onCreate = null;
            throw new IllegalStateException("killed");
        };
        assertTrue(fork(source, ",\"idempotency_key\":\"k1\"").path("isError").asBoolean(false));
        session.release();
        wire(new SessionId(5151, 2), s -> false);
        call("adopt_instance", "{\"instance\":\"" + source + "\"}");
        var r = fork(source, ",\"idempotency_key\":\"k1\"");
        assertFalse(r.path("isError").asBoolean(false), text(r));
        assertFalse(r.path("structuredContent").has("replayed"), "the half-made fork is not what the key made: " + text(r));
        assertEquals("10.0.0.3", r.path("structuredContent").path("ip").asText(), "its own address, never its source's");
    }

    @Test
    void anInstanceItsHolderReleasedIsAdoptedForTheKey() throws Exception {
        // An instance session (#915) lives on after releasing what it held.
        wire(s -> true);
        madeElsewhere("mcp-java-released", "k1", "9-9", true);
        backend.stamp("mcp-java-released", Metadata.MCP_ORPHANED, Orphans.orphanedStamp(java.time.Instant.now(), "9-9"));
        var r = createKeyed("k1");
        assertTrue(r.path("structuredContent").path("replayed").asBoolean(false), text(r));
        assertEquals("4242-1", backend.instances.get("mcp-java-released").get(Metadata.MCP_SESSION));
    }

    @Test
    void execBackgroundRejectsForegroundOnlyOptions() throws Exception {
        var name = createJava();
        for (var extra : List.of(
                "\"stdin\":\"hi\"",
                "\"timeout_seconds\":10",
                "\"max_output_bytes\":1024",
                "\"stdin\":\"" + "x".repeat(McpTools.MAX_STDIN_BYTES + 1) + "\"")) {
            int execs = backend.scripts.size();
            var r = call("exec", "{\"instance\":\"" + name + "\",\"command\":\"true\",\"background\":true," + extra + "}");
            assertTrue(r.path("isError").asBoolean(false), extra + ": " + text(r));
            assertEquals("invalid_argument", code(r), extra + ": " + text(r));
            assertTrue(text(r).contains("background"), extra + ": " + text(r));
            assertEquals(execs, backend.scripts.size(), extra + ": a refused call started no task");
        }
    }

    @Test
    void hostToolReReadsPolicyOnEveryCallAndFailsClosedWhenRemovedOrInvalid() throws Exception {
        var current = new java.util.concurrent.atomic.AtomicReference<>(McpConfig.parse("""
                templates: [tpl-java]
                host-tools:
                  ping-host:
                    command: echo v1
                    description: Ping the host
                    min-interval: 0
                """, "mcp.yaml"));
        var broken = new java.util.concurrent.atomic.AtomicBoolean();
        java.util.function.Supplier<McpConfig> live = () -> {
            if (broken.get()) throw new ToolError(ToolError.Code.REFUSED, "mcp.yaml is invalid. Ask the user to fix it.");
            return current.get();
        };
        session = new McpSession(new SessionId(4242, 1), "alice", 1, "/work", backend, live, s -> false);
        var all = new McpTools(session, backend, new TemplatePolicy(backend, live),
                new Tasks(session, backend, live)).all();
        results = new StructuredResults(all);
        server = new McpServer(out, all, "1", null, null);

        var first = call("ping_host", "{}");
        assertFalse(first.path("isError").asBoolean(false), text(first));
        assertEquals("v1\n", first.path("structuredContent").path("stdout").asText());

        // Editing the command takes effect on the next call without restarting the session.
        current.set(McpConfig.parse("""
                templates: [tpl-java]
                host-tools:
                  ping-host:
                    command: echo v2
                    description: Ping the host
                    min-interval: 0
                """, "mcp.yaml"));
        var updated = call("ping_host", "{}");
        assertFalse(updated.path("isError").asBoolean(false), text(updated));
        assertEquals("v2\n", updated.path("structuredContent").path("stdout").asText());

        // Removing the host tool refuses subsequent calls on the running session.
        current.set(McpConfig.parse("templates: [tpl-java]\n", "mcp.yaml"));
        var removed = call("ping_host", "{}");
        assertTrue(removed.path("isError").asBoolean(false), text(removed));
        assertEquals("refused", code(removed), text(removed));

        // Corrupting mcp.yaml fails closed too.
        broken.set(true);
        var invalid = call("ping_host", "{}");
        assertTrue(invalid.path("isError").asBoolean(false), text(invalid));
        assertEquals("refused", code(invalid), text(invalid));
    }

    @Test
    void hostToolsFollowCoordinatorScopeOnEveryCall() throws Exception {
        java.util.function.Function<String, McpConfig> withTemplates = templates -> McpConfig.parse("""
                templates: %s
                host-tools:
                  ping-host:
                    command: echo ok
                    description: Ping the host
                    min-interval: 0
                """.formatted(templates), "mcp.yaml");
        var current = new java.util.concurrent.atomic.AtomicReference<>(withTemplates.apply("[]"));
        java.util.function.Supplier<McpConfig> live = current::get;

        var coordinator = new dev.incusspawn.config.ImageDef();
        coordinator.setName("tpl-coord");
        var coordCfg = new dev.incusspawn.config.ImageDef.Coordinator();
        coordCfg.setControlOver(List.of("tpl-java"));
        coordinator.setCoordinator(coordCfg);
        java.util.function.Function<McpConfig, dev.incusspawn.config.McpScope> liveScope =
                c -> dev.incusspawn.config.McpScope.coordinator("tpl-coord", null, Map.of("tpl-coord", coordinator), c.templates());
        session = new McpSession(SessionId.ofInstance("coord-ok", Metadata.newMcpCallerGrant()), "alice", -1, null,
                backend, live, liveScope, s -> false);
        var tools = new McpTools(session, backend, new TemplatePolicy(backend, live, liveScope),
                new Tasks(session, backend, live)).all();
        results = new StructuredResults(tools);
        server = new McpServer(out, tools, "1", null, null);

        // Listed from the start, but refused while the coordinator controls no template.
        assertTrue(tools.stream().anyMatch(t -> "ping_host".equals(t.name())));
        var empty = call("ping_host", "{}");
        assertTrue(empty.path("isError").asBoolean(false), text(empty));
        assertEquals("refused", code(empty), text(empty));

        // Approving a template it controls reaches the running session on its next call.
        current.set(withTemplates.apply("[tpl-java]"));
        var approved = call("ping_host", "{}");
        assertFalse(approved.path("isError").asBoolean(false), text(approved));

        // Narrowing it to none again refuses the next call.
        current.set(withTemplates.apply("[]"));
        var narrowed = call("ping_host", "{}");
        assertTrue(narrowed.path("isError").asBoolean(false), text(narrowed));
        assertEquals("refused", code(narrowed), text(narrowed));
    }

    @Test
    void hostToolWhoseDescriptionChangedIsRefused() throws Exception {
        java.util.function.Function<String, McpConfig> described = description -> McpConfig.parse("""
                host-tools:
                  ping-host:
                    command: echo ok
                    description: %s
                    min-interval: 0
                """.formatted(description), "mcp.yaml");
        var current = new java.util.concurrent.atomic.AtomicReference<>(described.apply("Ping the host"));
        java.util.function.Supplier<McpConfig> live = current::get;
        session = new McpSession(new SessionId(4243, 1), "alice", 1, "/work", backend, live, s -> false);
        var all = new McpTools(session, backend, new TemplatePolicy(backend, live),
                new Tasks(session, backend, live)).all();
        results = new StructuredResults(all);
        server = new McpServer(out, all, "1", null, null);

        current.set(described.apply("Delete the host's backups"));
        var changed = call("ping_host", "{}");
        assertTrue(changed.path("isError").asBoolean(false), text(changed));
        assertEquals("refused", code(changed), text(changed));
    }

    @Test
    void createInstanceReportsNetworkModeAndInstanceType() throws Exception {
        var defaultRes = call("create_instance", "{\"template\":\"tpl-java\"}");
        assertFalse(defaultRes.path("isError").asBoolean(false), text(defaultRes));
        var defaultStruct = defaultRes.path("structuredContent");
        assertEquals("full", defaultStruct.path("network_mode").asText());
        assertEquals("container", defaultStruct.path("instance_type").asText());

        var airgapRes = call("create_instance", "{\"template\":\"tpl-java\",\"network_mode\":\"airgap\"}");
        assertFalse(airgapRes.path("isError").asBoolean(false), text(airgapRes));
        var airgapStruct = airgapRes.path("structuredContent");
        assertEquals("airgap", airgapStruct.path("network_mode").asText());
        assertFalse(airgapStruct.has("delegate_agents"));
        assertEquals("container", airgapStruct.path("instance_type").asText());
        var airgapName = airgapStruct.path("instance").asText();
        assertEquals("AIRGAP", backend.instances.get(airgapName).get(Metadata.NETWORK_MODE));

        var fullRes = call("create_instance", "{\"template\":\"tpl-java\",\"network_mode\":\"full\"}");
        assertFalse(fullRes.path("isError").asBoolean(false), text(fullRes));
        var fullStruct = fullRes.path("structuredContent");
        assertEquals("full", fullStruct.path("network_mode").asText());
        assertEquals("container", fullStruct.path("instance_type").asText());
        var fullName = fullStruct.path("instance").asText();
        assertFalse(backend.instances.get(fullName).containsKey(Metadata.NETWORK_MODE));

        var listed = call("list_instances", "{}").path("structuredContent").path("instances");
        var byName = new HashMap<String, JqValue>();
        listed.asList().forEach(i -> byName.put(i.path("instance").asText(), i));
        assertEquals("full", byName.get(defaultStruct.path("instance").asText()).path("network_mode").asText());
        assertEquals("airgap", byName.get(airgapName).path("network_mode").asText());
        assertEquals("full", byName.get(fullName).path("network_mode").asText());
        assertEquals("container", byName.get(airgapName).path("instance_type").asText());
    }

    @Test
    void createInstanceWithInvalidNetworkModeIsRefused() throws Exception {
        var invalid = call("create_instance", "{\"template\":\"tpl-java\",\"network_mode\":\"bridged\"}");
        assertTrue(invalid.path("isError").asBoolean(false));
        assertEquals("invalid_argument", code(invalid));
        assertTrue(text(invalid).contains("full") && text(invalid).contains("airgap"), text(invalid));
    }

    @Test
    void keyedCreateEnforcesMatchingNetworkMode() throws Exception {
        var airgap = call("create_instance", "{\"template\":\"tpl-java\",\"idempotency_key\":\"k-air\",\"network_mode\":\"airgap\"}");
        assertFalse(airgap.path("isError").asBoolean(false), text(airgap));
        assertEquals("airgap", airgap.path("structuredContent").path("network_mode").asText());

        var replaySame = call("create_instance", "{\"template\":\"tpl-java\",\"idempotency_key\":\"k-air\",\"network_mode\":\"airgap\"}");
        assertFalse(replaySame.path("isError").asBoolean(false), text(replaySame));
        assertTrue(replaySame.path("structuredContent").path("replayed").asBoolean(false));
        assertEquals("airgap", replaySame.path("structuredContent").path("network_mode").asText());

        var replayDifferent = call("create_instance", "{\"template\":\"tpl-java\",\"idempotency_key\":\"k-air\",\"network_mode\":\"full\"}");
        assertTrue(replayDifferent.path("isError").asBoolean(false));
        assertEquals("invalid_argument", code(replayDifferent));
        assertTrue(text(replayDifferent).contains("airgap"), text(replayDifferent));

        var replayDefaultMismatch = call("create_instance", "{\"template\":\"tpl-java\",\"idempotency_key\":\"k-air\"}");
        assertTrue(replayDefaultMismatch.path("isError").asBoolean(false));
        assertEquals("invalid_argument", code(replayDefaultMismatch));
    }

    @Test
    void forkInheritsOrOverridesNetworkMode() throws Exception {
        var airgap = call("create_instance", "{\"template\":\"tpl-java\",\"network_mode\":\"airgap\"}");
        var source = airgap.path("structuredContent").path("instance").asText();
        call("stop_instance", "{\"instance\":\"" + source + "\"}");

        var forkedDefault = fork(source, "");
        assertFalse(forkedDefault.path("isError").asBoolean(false), text(forkedDefault));
        assertEquals("airgap", forkedDefault.path("structuredContent").path("network_mode").asText());

        var forkedFull = fork(source, ",\"network_mode\":\"full\"");
        assertFalse(forkedFull.path("isError").asBoolean(false), text(forkedFull));
        assertEquals("full", forkedFull.path("structuredContent").path("network_mode").asText());
    }

    @Test
    void keyedForkReplaysWithInheritedNetworkMode() throws Exception {
        var created = call("create_instance", "{\"template\":\"tpl-java\",\"network_mode\":\"airgap\"}");
        var source = created.path("structuredContent").path("instance").asText();
        call("stop_instance", "{\"instance\":\"" + source + "\"}");

        for (var stamp : List.of("AIRGAP", "PROXY_ONLY")) {
            backend.instances.get(source).put(Metadata.NETWORK_MODE, stamp);
            var key = ",\"idempotency_key\":\"" + stamp + "\"";
            var first = fork(source, key);
            assertFalse(first.path("isError").asBoolean(false), text(first));
            var replay = fork(source, key);
            assertFalse(replay.path("isError").asBoolean(false), text(replay));
            assertEquals(first.path("structuredContent").path("instance"), replay.path("structuredContent").path("instance"));
            assertTrue(replay.path("structuredContent").path("replayed").asBoolean(false));
            assertEquals("invalid_argument", code(fork(source, key + ",\"network_mode\":\"full\"")));
        }
        assertEquals("invalid_argument", code(fork(source, ",\"idempotency_key\":\"AIRGAP\"")));

        call("destroy_instance", "{\"instance\":\"" + source + "\"}");
        var replay = fork(source, ",\"idempotency_key\":\"AIRGAP\"");
        assertFalse(replay.path("isError").asBoolean(false), text(replay));
        assertTrue(replay.path("structuredContent").path("replayed").asBoolean(false));
        assertEquals(2, backend.forks.size());
    }

    @Test
    void aLaterSessionReplaysAConfiguredAirgapFork() throws Exception {
        var created = call("create_instance", "{\"template\":\"tpl-java\",\"network_mode\":\"airgap\"}");
        var source = created.path("structuredContent").path("instance").asText();
        call("stop_instance", "{\"instance\":\"" + source + "\"}");

        var key = ",\"idempotency_key\":\"k-air\"";
        backend.onCreate = () -> {
            backend.onCreate = null;
            throw new IllegalStateException("killed before configuring the fork");
        };
        assertTrue(fork(source, key).path("isError").asBoolean(false));
        session.release();
        wire(new SessionId(5151, 2), s -> false);
        call("adopt_instance", "{\"instance\":\"" + source + "\"}");

        var completed = fork(source, key).path("structuredContent");
        assertFalse(completed.has("replayed"));
        assertEquals("airgap", completed.path("network_mode").asText());
        assertFalse(completed.has("ip"));
        session.release();
        wire(new SessionId(5252, 3), s -> false);

        var replay = fork(source, key).path("structuredContent");
        assertTrue(replay.path("replayed").asBoolean(false));
        assertEquals(completed.path("instance"), replay.path("instance"));
        assertEquals(1, backend.forks.size());
    }

    @Test
    void listingShowsTemplateAgentsWhileAnInstanceIsBeingCreated() throws Exception {
        session.reserve(backend.template("tpl-java").orElseThrow(), null, null, null, null);

        var creating = call("list_instances", "{}").path("structuredContent").path("instances").asList().getFirst();
        assertEquals("creating", creating.path("state").asText());
        assertEquals("unknown", creating.path("network_mode").asText());
        assertTrue(creating.path("supports_delegate").asBoolean(false));
        assertEquals("claude", creating.path("delegate_agents").asList().getFirst().path("agent").asText());
    }

    @Test
    void keyedDelegateRefusesAnAirgappedCreateBeforeAdoptingIt() throws Exception {
        var created = call("create_instance",
                "{\"template\":\"tpl-java\",\"network_mode\":\"airgap\",\"idempotency_key\":\"airgap\"}");
        assertFalse(created.path("isError").asBoolean(false), text(created));
        var name = created.path("structuredContent").path("instance").asText();
        session.release();
        wire(new SessionId(5151, 2), s -> false);

        var replay = call("delegate", "{\"template\":\"tpl-java\",\"instruction\":\"Run tests\",\"idempotency_key\":\"airgap\"}");
        assertEquals("invalid_argument", code(replay), text(replay));
        assertTrue(text(replay).contains("airgap network mode"), text(replay));
        assertEquals("4242-1", backend.instances.get(name).get(Metadata.MCP_SESSION));
        assertFalse(session.holds(name));
    }

    @Test
    void listingAndDelegateUseCurrentNetworkMode() throws Exception {
        var created = call("create_instance", "{\"template\":\"tpl-java\"}").path("structuredContent");
        var name = created.path("instance").asText();
        assertFalse(created.path("delegate_agents").asList().isEmpty());

        var config = backend.instances.get(name);
        config.put(Metadata.NETWORK_MODE, "airgap");
        var malformed = call("list_instances", "{}").path("structuredContent").path("instances").asList().getFirst();
        assertEquals("unknown", malformed.path("network_mode").asText());
        assertTrue(malformed.path("supports_delegate").asBoolean(false));

        config.put(Metadata.NETWORK_MODE, "AIRGAP");
        var airgap = call("list_instances", "{}").path("structuredContent").path("instances").asList().getFirst();
        assertEquals("airgap", airgap.path("network_mode").asText());
        assertFalse(airgap.has("delegate_agents"));

        var adopted = call("adopt_instance", "{\"instance\":\"" + name + "\"}").path("structuredContent");
        assertFalse(adopted.path("supports_delegate").asBoolean(true));
        assertFalse(adopted.has("delegate_agents"));

        var delegated = call("delegate", "{\"instance\":\"" + name + "\",\"instruction\":\"Run the tests\"}");
        assertEquals("wrong_state", code(delegated), text(delegated));
        assertTrue(text(delegated).contains("cannot reach a model"), text(delegated));
    }

    @Test
    void vmInstanceTypeIsReported() throws Exception {
        backend.template("tpl-vm", true);
        backend.instances.get("tpl-vm").put(InstanceBackend.TYPE, "virtual-machine");
        config.setTemplates(List.of("tpl-java", "tpl-vm"));

        var vmRes = call("create_instance", "{\"template\":\"tpl-vm\",\"network_mode\":\"airgap\"}");
        assertFalse(vmRes.path("isError").asBoolean(false), text(vmRes));
        assertEquals("virtual-machine", vmRes.path("structuredContent").path("instance_type").asText());
        assertEquals("airgap", vmRes.path("structuredContent").path("network_mode").asText());
    }

    @Test
    void aCreateReplayWhoseTaskReadFailsKeepsTheInstanceAndWarns() throws Exception {
        var created = call("create_instance", "{\"template\":\"tpl-java\",\"idempotency_key\":\"k-replay\"}");
        assertFalse(created.path("isError").asBoolean(false), text(created));
        var name = created.path("structuredContent").path("instance").asText();
        session.release();
        wire(new SessionId(5151, 2), s -> false);

        var failList = new java.util.concurrent.atomic.AtomicBoolean(true);
        var listReads = new java.util.concurrent.atomic.AtomicInteger();
        backend.instanceResponder = (instance, script) -> {
            if (script.equals(TaskScripts.list())) {
                listReads.incrementAndGet();
                if (failList.get()) throw new ToolError(ToolError.Code.UNAVAILABLE, "exec failed");
            }
            return "";
        };

        var warned = call("create_instance", "{\"template\":\"tpl-java\",\"idempotency_key\":\"k-replay\"}");
        assertFalse(warned.path("isError").asBoolean(false), text(warned));
        assertTrue(warned.path("structuredContent").path("warning").asText().contains("exec failed"), text(warned));
        assertTrue(session.holds(name), "kept, its tasks unread, rather than let go of");

        failList.set(false);
        var retried = call("create_instance", "{\"template\":\"tpl-java\",\"idempotency_key\":\"k-replay\"}");
        assertFalse(retried.path("isError").asBoolean(false), text(retried));
        assertTrue(retried.path("structuredContent").path("warning").isNull(), text(retried));
        assertEquals(2, listReads.get(), "the next replay read the tasks again");
    }

    @Test
    void replayingKeyedCreateWakesDormantInstanceAndAdoptsItsTasks() throws Exception {
        var created = call("create_instance", "{\"template\":\"tpl-java\",\"idempotency_key\":\"k-dormant\"}");
        assertFalse(created.path("isError").asBoolean(false), text(created));
        var name = created.path("structuredContent").path("instance").asText();

        // Simulate orphan sweep putting the instance into dormant (stopped) state.
        backend.stopped.add(name);
        backend.stamp(name, Map.of(Metadata.MCP_DORMANT, java.time.Instant.now().toString()));
        session.release();
        wire(new SessionId(5151, 2), s -> false);

        var adoptedListCalled = new java.util.concurrent.atomic.AtomicBoolean(false);
        backend.instanceResponder = (instance, script) -> {
            if (instance.equals(name) && script.equals(TaskScripts.list())) {
                adoptedListCalled.set(true);
            }
            return "";
        };

        var replayed = call("create_instance", "{\"template\":\"tpl-java\",\"idempotency_key\":\"k-dormant\"}");
        assertFalse(replayed.path("isError").asBoolean(false), text(replayed));
        assertEquals(name, replayed.path("structuredContent").path("instance").asText());
        assertTrue(replayed.path("structuredContent").path("replayed").asBoolean(false));
        assertFalse(backend.stopped.contains(name),
                "replaying an idempotency_key for a dormant instance must wake it");
        assertFalse(backend.instances.get(name).containsKey(Metadata.MCP_DORMANT),
                "waking a dormant instance must clear its MCP_DORMANT stamp");
        assertTrue(adoptedListCalled.get(), "tasks must be adopted after waking the dormant instance");
    }

    @Test
    void retryAfterHeldDormantWakeFailedToReadTasksReadsThemAgain() throws Exception {
        var created = call("create_instance", "{\"template\":\"tpl-java\",\"idempotency_key\":\"k-held\"}");
        assertFalse(created.path("isError").asBoolean(false), text(created));
        var name = created.path("structuredContent").path("instance").asText();
        // Still held by this session, as after an adopt_instance whose start failed.
        backend.stopped.add(name);
        backend.stamp(name, Map.of(Metadata.MCP_DORMANT, java.time.Instant.now().toString()));

        var failList = new java.util.concurrent.atomic.AtomicBoolean(true);
        var listReads = new java.util.concurrent.atomic.AtomicInteger();
        backend.instanceResponder = (instance, script) -> {
            if (instance.equals(name) && script.equals(TaskScripts.list())) {
                listReads.incrementAndGet();
                if (failList.get()) throw new ToolError(ToolError.Code.UNAVAILABLE, "exec failed");
            }
            return "";
        };

        var failed = call("create_instance", "{\"template\":\"tpl-java\",\"idempotency_key\":\"k-held\"}");
        assertTrue(failed.path("structuredContent").path("warning").isString(), text(failed));
        assertTrue(session.holds(name));
        assertFalse(backend.stopped.contains(name));
        assertFalse(backend.instances.get(name).containsKey(Metadata.MCP_DORMANT));
        assertEquals(1, listReads.get());

        failList.set(false);
        var retried = call("create_instance", "{\"template\":\"tpl-java\",\"idempotency_key\":\"k-held\"}");
        assertFalse(retried.path("isError").asBoolean(false), text(retried));
        assertEquals(2, listReads.get(), "the next replay must read the tasks again");

        call("create_instance", "{\"template\":\"tpl-java\",\"idempotency_key\":\"k-held\"}");
        assertEquals(2, listReads.get(), "once read, a held instance's tasks are not read again");
    }

    @Test
    void replayThatWokeAnOrphanAndCouldNotReadItsTasksKeepsItAndReadsThemOnRetry() throws Exception {
        var created = call("create_instance", "{\"template\":\"tpl-java\",\"idempotency_key\":\"k-woke\"}");
        assertFalse(created.path("isError").asBoolean(false), text(created));
        var name = created.path("structuredContent").path("instance").asText();
        backend.stopped.add(name);
        backend.stamp(name, Map.of(Metadata.MCP_DORMANT, java.time.Instant.now().toString()));
        session.release();
        wire(new SessionId(5151, 3), s -> false);

        var failList = new java.util.concurrent.atomic.AtomicBoolean(true);
        var listReads = new java.util.concurrent.atomic.AtomicInteger();
        backend.instanceResponder = (instance, script) -> {
            if (instance.equals(name) && script.equals(TaskScripts.list())) {
                listReads.incrementAndGet();
                if (failList.get()) throw new ToolError(ToolError.Code.UNAVAILABLE, "exec failed");
            }
            return "";
        };

        var failed = call("create_instance", "{\"template\":\"tpl-java\",\"idempotency_key\":\"k-woke\"}");
        assertTrue(failed.path("structuredContent").path("warning").isString(), text(failed));
        assertFalse(backend.stopped.contains(name));
        assertTrue(session.holds(name), "an instance the replay started stays held, not left running as an orphan");

        failList.set(false);
        var retried = call("create_instance", "{\"template\":\"tpl-java\",\"idempotency_key\":\"k-woke\"}");
        assertFalse(retried.path("isError").asBoolean(false), text(retried));
        assertEquals(2, listReads.get(), "the retry must read the tasks again");
    }

    @Test
    void aDelegateReplayListedDormantButWokenSinceReadsTheTasksAndStartsNoSecond() throws Exception {
        var args = "{\"template\":\"tpl-java\",\"instruction\":\"x\",\"idempotency_key\":\"k-raced\"}";
        var first = call("delegate", args);
        assertFalse(first.path("isError").asBoolean(false), text(first));
        var name = first.path("structuredContent").path("instance").asText();
        var taskId = first.path("structuredContent").path("task_id").asText();

        // The sweep stopped it as dormant; a new session adopts it, its tasks not read yet.
        backend.stopped.add(name);
        backend.stamp(name, Map.of(Metadata.MCP_DORMANT, java.time.Instant.now().toString()));
        session.release();
        wire(new SessionId(5151, 4), s -> false);
        session.adopt(name, false);
        backend.instanceResponder = (instance, script) -> script.equals(TaskScripts.list())
                ? taskId + " agent 1 running - - =k-raced /home/agentuser\n" : "";
        // Another call wakes it after this replay listed it stopped and dormant.
        backend.onListing = () -> {
            backend.onListing = null;
            backend.onRead = () -> {
                backend.onRead = null;
                backend.stopped.remove(name);
                var unset = new java.util.HashMap<String, String>();
                unset.put(Metadata.MCP_DORMANT, null);
                backend.stamp(name, unset);
            };
        };
        var scripts = backend.scripts.size();

        var replayed = call("delegate", args);
        assertFalse(replayed.path("isError").asBoolean(false), text(replayed));
        assertEquals(taskId, replayed.path("structuredContent").path("task_id").asText(), "the first call's task, not a second");
        assertTrue(backend.scripts.subList(scripts, backend.scripts.size()).contains(TaskScripts.list()),
                "the replay read the tasks itself");
    }

    @Test
    void aReplayWhoseStartFailedLeavesTheTasksUnreadForAKeyedExec() throws Exception {
        var created = call("create_instance", "{\"template\":\"tpl-java\",\"idempotency_key\":\"k-start\"}");
        assertFalse(created.path("isError").asBoolean(false), text(created));
        var name = created.path("structuredContent").path("instance").asText();
        backend.stopped.add(name);
        backend.stamp(name, Map.of(Metadata.MCP_DORMANT, java.time.Instant.now().toString()));
        session.release();
        wire(new SessionId(5151, 5), s -> false);
        backend.instanceResponder = (instance, script) -> script.equals(TaskScripts.list())
                ? "t1-kept command 1 running - - =k-exec /home/agentuser\n" : "";

        backend.startFailure = new IllegalStateException("start failed");
        var failed = call("create_instance", "{\"template\":\"tpl-java\",\"idempotency_key\":\"k-start\"}");
        assertEquals("unavailable", code(failed), text(failed));
        assertTrue(session.holds(name));

        // Started outside isx mcp.
        backend.startFailure = null;
        backend.stopped.remove(name);
        var exec = call("exec", "{\"instance\":\"" + name + "\",\"command\":\"make serve\",\"background\":true,"
                + "\"idempotency_key\":\"k-exec\"}");
        assertFalse(exec.path("isError").asBoolean(false), text(exec));
        assertEquals("t1-kept", exec.path("structuredContent").path("task_id").asText(), "not run a second time");
    }

    @Test
    void anAdoptionWhoseStartFailedLeavesTheTasksUnreadForAKeyedExec() throws Exception {
        var created = call("create_instance", "{\"template\":\"tpl-java\"}");
        var name = created.path("structuredContent").path("instance").asText();
        backend.stopped.add(name);
        backend.stamp(name, Map.of(Metadata.MCP_DORMANT, java.time.Instant.now().toString()));
        session.release();
        wire(new SessionId(5151, 6), s -> false);
        backend.instanceResponder = (instance, script) -> script.equals(TaskScripts.list())
                ? "t1-kept command 1 running - - =k-exec /home/agentuser\n" : "";

        backend.startFailure = new IllegalStateException("start failed");
        var failed = call("adopt_instance", "{\"instance\":\"" + name + "\"}");
        assertEquals("unavailable", code(failed), text(failed));
        assertTrue(session.holds(name));

        // Started outside isx mcp.
        backend.startFailure = null;
        backend.stopped.remove(name);
        var exec = call("exec", "{\"instance\":\"" + name + "\",\"command\":\"make serve\",\"background\":true,"
                + "\"idempotency_key\":\"k-exec\"}");
        assertFalse(exec.path("isError").asBoolean(false), text(exec));
        assertEquals("t1-kept", exec.path("structuredContent").path("task_id").asText(), "not run a second time");
    }

    /**
     * Codex ends one MCP call at 300 s by default, its clock starting before isx's, and progress does
     * not extend it: a wait that long reaches the model as a failed call, not as "nothing finished" (#3218).
     */
    @Test
    void theLongestWaitAnswersWellBeforeCodexsDefaultDeadline() {
        int codexDefaultDeadlineSeconds = 300;
        assertTrue(McpTools.MAX_WAIT_SECONDS <= codexDefaultDeadlineSeconds - 60,
                "wait_any's default of " + McpTools.MAX_WAIT_SECONDS + " s leaves no margin before Codex's "
                        + codexDefaultDeadlineSeconds + " s deadline");
    }

    @Test
    void utf8PrefixLengthNeverSplitsMultiByteCharacters() {
        var text = "aé✓😀b";
        var bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8); // 1 + 2 + 3 + 4 + 1 = 11 bytes
        for (int limit = 0; limit <= bytes.length; limit++) {
            int end = McpTools.utf8PrefixLength(bytes, limit);
            assertTrue(end <= limit, "limit=" + limit + " end=" + end);
            var prefix = new String(bytes, 0, end, java.nio.charset.StandardCharsets.UTF_8);
            assertFalse(prefix.contains("\uFFFD"), "limit=" + limit + " produced replacement char: " + prefix);
            assertTrue(text.startsWith(prefix), "limit=" + limit + " prefix=" + prefix);
        }
        assertEquals("a", new String(bytes, 0, McpTools.utf8PrefixLength(bytes, 2), java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("aé", new String(bytes, 0, McpTools.utf8PrefixLength(bytes, 3), java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("aé", new String(bytes, 0, McpTools.utf8PrefixLength(bytes, 5), java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("aé✓", new String(bytes, 0, McpTools.utf8PrefixLength(bytes, 6), java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("aé✓", new String(bytes, 0, McpTools.utf8PrefixLength(bytes, 9), java.nio.charset.StandardCharsets.UTF_8));
        assertEquals("aé✓😀", new String(bytes, 0, McpTools.utf8PrefixLength(bytes, 10), java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void cancellingForegroundExecRunsItsKillBoundedInTheRunsOwnDirectory() throws Exception {
        var created = call("create_instance", "{\"template\":\"tpl-java\"}");
        var name = created.path("structuredContent").path("instance").asText();
        var execStarted = new java.util.concurrent.CountDownLatch(1);
        var killCalled = new java.util.concurrent.CountDownLatch(1);
        backend.responder = script -> {
            if (script.contains("k TERM")) {
                killCalled.countDown();
                return "";
            }
            execStarted.countDown();
            try { killCalled.await(5, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            return "";
        };
        var execTool = new McpTools(session, backend, new TemplatePolicy(backend, () -> config),
                new Tasks(session, backend, () -> config)).all().stream()
                .filter(t -> "exec".equals(t.name())).findFirst().orElseThrow();
        var ctx = new ToolContext(null);
        var running = Thread.ofVirtual().start(() -> {
            try {
                execTool.handler().call(new McpTool.Args(
                        (io.hyperfoil.tools.jjq.value.JqObject) JqValues.parseStrict(
                                "{\"instance\":\"" + name + "\",\"command\":\"sleep 60\"}")), ctx);
            } catch (Exception ignored) {}
        });
        assertTrue(execStarted.await(5, java.util.concurrent.TimeUnit.SECONDS));
        ctx.cancel();
        assertTrue(killCalled.await(5, java.util.concurrent.TimeUnit.SECONDS));
        running.join(5_000);
        assertEquals(List.of(McpTools.CANCEL_LIMIT), backend.endRunLimits,
                "the kill is bounded and runs without a login shell");
        // The login profile may change HOME for the run, never for the kill
        var scripts = backend.scripts.stream().filter(s -> s.contains(".isx-mcp/run")).toList();
        assertEquals(2, scripts.size(), scripts::toString);
        for (var script : scripts) {
            assertTrue(script.contains("\"/home/agentuser/.isx-mcp/run"), script);
            assertFalse(script.contains("$HOME/.isx-mcp"), script);
        }
    }
}
