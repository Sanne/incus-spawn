package dev.incusspawn.mcp;

import dev.incusspawn.config.McpConfig;
import dev.incusspawn.incus.Metadata;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class TasksAdoptIsolationTest {

    private static McpSession session(FakeBackend backend, McpConfig config) {
        return new McpSession(SessionId.parse("1-100").orElseThrow(), "alice", 99, "/home/alice",
                backend, () -> config, id -> false);
    }

    private static final InstanceBackend.TemplateInfo TEMPLATE =
            new InstanceBackend.TemplateInfo("tpl-dev", "", true, false, List.of(), null, false, Map.of());

    private static String own(McpSession session, FakeBackend backend) {
        var name = session.reserve(TEMPLATE, null, null, null, null);
        backend.instance(name, Map.of(Metadata.MCP_OWNER, "alice", Metadata.MCP_SESSION, "1-100",
                Metadata.PARENT, "tpl-dev", Metadata.STATIC_IP, "10.0.0.5"));
        session.created(name);
        return name;
    }

    @Test
    void guestAdoptedKeyDoesNotPoisonOtherInstancesAndStillMatchesItsOwn() {
        var backend = new FakeBackend();
        var config = new McpConfig();
        config.setTemplates(List.of("tpl-dev"));
        var session = session(backend, config);
        var trusted = own(session, backend);
        var untrusted = own(session, backend);
        backend.instanceResponder = (instance, script) -> {
            if (script.equals(TaskScripts.list()) && instance.equals(untrusted)) {
                return "t1-deadbeef command 1 finished - - =build /home/agentuser\n";
            }
            return "";
        };
        var tasks = new Tasks(session, backend, () -> config);
        assertEquals(List.of("t1-deadbeef"), tasks.adopt(untrusted));

        // Same key on another instance is not blocked by the untrusted guest's adopted key.
        assertNull(tasks.keyed(trusted, Tasks.COMMAND, "build"));
        var started = tasks.startCommand(trusted, "/home/agentuser", Map.of(), "echo ok", "build");
        assertNotNull(started);
        assertEquals(trusted, started.instance());

        // On the untrusted instance itself, the adopted key still matches its own task.
        var matched = tasks.keyed(untrusted, Tasks.COMMAND, "build");
        assertNotNull(matched);
        assertEquals("t1-deadbeef", matched.id());
    }

    @Test
    void adoptedKeyMatchesItsOwnInstanceWhenThisSessionUsedTheKeyFirst() {
        var backend = new FakeBackend();
        var config = new McpConfig();
        config.setTemplates(List.of("tpl-dev"));
        var session = session(backend, config);
        var trusted = own(session, backend);
        var untrusted = own(session, backend);
        backend.instanceResponder = (instance, script) -> {
            if (script.equals(TaskScripts.list()) && instance.equals(untrusted)) {
                return "t1-deadbeef command 1 finished - - =build /home/agentuser\n";
            }
            return "";
        };
        var tasks = new Tasks(session, backend, () -> config);
        var started = tasks.startCommand(trusted, "/home/agentuser", Map.of(), "echo ok", "build");
        assertEquals(List.of("t1-deadbeef"), tasks.adopt(untrusted));

        // Whichever was recorded first, each instance's own task answers for the key there.
        assertEquals("t1-deadbeef", tasks.keyed(untrusted, Tasks.COMMAND, "build").id());
        assertEquals(started.id(), tasks.keyed(trusted, Tasks.COMMAND, "build").id());
    }

    @Test
    void collidingTaskIdAndInvalidRunCountsAreIgnoredDuringAdopt() {
        var backend = new FakeBackend();
        var config = new McpConfig();
        config.setTemplates(List.of("tpl-dev"));
        var session = session(backend, config);
        var first = own(session, backend);
        var second = own(session, backend);
        backend.instanceResponder = (instance, script) -> {
            if (!script.equals(TaskScripts.list())) return "";
            if (instance.equals(first)) {
                return "t1-aaaa1111 command 1 finished - - - /home/agentuser\n";
            }
            return """
                    t1-aaaa1111 command 1 finished - - - /home/agentuser
                    t2-bbbb2222 command 0 finished - - - /home/agentuser
                    t3-cccc3333 command -5 finished - - - /home/agentuser
                    t4-dddd4444 command 2147483647 finished - - - /home/agentuser
                    t5-eeee5555 command 2 finished - - - /home/agentuser
                    t6-ffff6666 command 999999 finished - - - /home/agentuser
                    t7-abcd7777 command 1000000 finished - - - /home/agentuser
                    """;
        };
        var tasks = new Tasks(session, backend, () -> config);
        assertEquals(List.of("t1-aaaa1111"), tasks.adopt(first));
        assertEquals(List.of("t5-eeee5555", "t6-ffff6666"), tasks.adopt(second));
    }
}
