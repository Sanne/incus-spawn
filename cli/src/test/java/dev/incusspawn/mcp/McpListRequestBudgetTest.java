package dev.incusspawn.mcp;

import dev.incusspawn.command.IsolatedHome;
import dev.incusspawn.config.McpConfig;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tui.InstanceLockManager;
import io.hyperfoil.tools.jjq.value.JqValue;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;

/**
 * What {@code list_templates} and {@code list_instances} ask Incus, counted on a real backend:
 * one read for the templates, whether one or several are asked about, never one per template
 * or per instance (CLAUDE.md, "Latency on the branch/start/shell path is never noise").
 */
@ExtendWith(IsolatedHome.class)
class McpListRequestBudgetTest {

    private final FakeIncusDaemon daemon = new FakeIncusDaemon()
            .container("tpl-java", Map.of(Metadata.TYPE, Metadata.TYPE_BASE))
            .container("tpl-dev", Map.of(Metadata.TYPE, Metadata.TYPE_BASE))
            .container("tpl-minimal", Map.of(Metadata.TYPE, Metadata.TYPE_BASE));
    private final McpConfig config = new McpConfig();
    private final McpServerProtocolTest.Captured out = new McpServerProtocolTest.Captured();
    private McpServer server;
    private McpSession session;
    private int nextId = 1;

    /** A session of alice's over a real backend, holding {@code workers} (name to template), adopted from a dead session. */
    private void serve(List<String> approved, Map<String, String> workers) {
        workers.forEach((name, template) -> daemon.container(name, Map.of(
                Metadata.PARENT, template, Metadata.MCP_OWNER, "alice", Metadata.MCP_SESSION, "9-9")));
        config.setTemplates(approved);
        var backend = new IncusInstanceBackend(daemon.client(), mock(InstanceLockManager.class));
        session = new McpSession(new SessionId(4242, 1), "alice", 1, "/work", backend, () -> config, s -> false);
        server = new McpServer(out, new McpTools(session, backend, new TemplatePolicy(backend, () -> config),
                new Tasks(session, backend, () -> config)).all(), "1", null, null);
        workers.keySet().forEach(name -> session.adopt(name, false));
    }

    private List<String> requestsOf(String tool) throws Exception {
        daemon.clearRequests();
        var id = nextId++;
        server.handle("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"tools/call\",\"params\":{\"name\":\""
                + tool + "\",\"arguments\":{}}}");
        server.awaitIdle();
        JqValue result = out.byId(id).path("result");
        assertFalse(result.path("isError").asBoolean(false), result.toString());
        return daemon.requests();
    }

    @Test
    void listingOneTemplateReadsThatTemplateAlone() throws Exception {
        serve(List.of("tpl-java"), Map.of());
        assertEquals(List.of("GET /1.0/instances/tpl-java"), requestsOf("list_templates"));
    }

    @Test
    void listingSeveralTemplatesReadsOneListing() throws Exception {
        serve(List.of("tpl-java", "tpl-dev", "tpl-minimal"), Map.of());
        assertEquals(1, requestsOf("list_templates").size(), daemon.requests()::toString);
    }

    @Test
    void listingInstancesOfOneTemplateReadsOneListing() throws Exception {
        serve(List.of("tpl-java", "tpl-dev"), Map.of("mcp-a", "tpl-java", "mcp-b", "tpl-java", "mcp-c", "tpl-java"));
        var requests = requestsOf("list_instances");
        assertEquals(1, requests.size(), requests::toString);
        assertEveryInstanceDescribesItsTemplate();
    }

    @Test
    void listingInstancesOfSeveralTemplatesReadsOneListing() throws Exception {
        serve(List.of("tpl-java", "tpl-dev"), Map.of("mcp-a", "tpl-java", "mcp-b", "tpl-dev", "mcp-c", "tpl-java"));
        var requests = requestsOf("list_instances");
        assertEquals(1, requests.size(), requests::toString);
        assertEveryInstanceDescribesItsTemplate();
    }

    /** The template was described from that listing: what an instance's agents are comes from it. */
    private void assertEveryInstanceDescribesItsTemplate() {
        var instances = out.byId(nextId - 1).path("result").path("structuredContent").path("instances").asList();
        assertEquals(3, instances.size(), instances::toString);
        instances.forEach(i -> assertFalse(i.path("supports_delegate").isNull(), i::toString));
    }
}
