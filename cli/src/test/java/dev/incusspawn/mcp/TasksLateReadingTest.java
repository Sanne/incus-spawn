package dev.incusspawn.mcp;

import dev.incusspawn.command.IsolatedHome;
import dev.incusspawn.config.McpConfig;
import dev.incusspawn.incus.Metadata;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What an exec read of a task's run says nothing about a run launched while it was out (#3633):
 * applied, it would free the new run's slot, and a second agent could start in its working tree.
 */
@ExtendWith(IsolatedHome.class)
class TasksLateReadingTest {

    private static final Pattern PROBED = Pattern.compile("; id=(t[0-9a-z-]+); ");

    private final FakeBackend backend = new FakeBackend();
    private final McpConfig config = new McpConfig();
    private final McpSession session =
            new McpSession(new SessionId(7, 1), "alice", 1, "/work", backend, () -> config, s -> false);
    private final Tasks tasks = new Tasks(session, backend, () -> config);
    private String instance;
    /** The run the guest has as the task's current one; 0 before its first launch. */
    private int guestRun;
    /** Run once, while the exec {@link #late} accepts is out: after its reading, before its answer. */
    private Runnable meanwhile;
    private Predicate<String> late = script -> false;

    @BeforeEach
    void holdAnInstance() {
        config.setTemplates(List.of("tpl-dev"));
        instance = session.reserve(new InstanceBackend.TemplateInfo("tpl-dev", "", true, false, List.of(), null, false, Map.of()),
                null, null, null, null);
        backend.instance(instance, Map.of(Metadata.MCP_OWNER, "alice", Metadata.MCP_SESSION, "7-1",
                Metadata.PARENT, "tpl-dev", Metadata.STATIC_IP, "10.0.0.5"));
        session.created(instance);
        backend.responder = script -> {
            var answer = answer(script);
            if (meanwhile != null && late.test(script)) {
                var then = meanwhile;
                meanwhile = null;
                then.run();
            }
            return answer;
        };
    }

    /** A guest whose every launched run has already finished. */
    private String answer(String script) {
        if (script.contains("systemd-run")) {
            guestRun++;
            return "";
        }
        if (isProbe(script)) {
            var id = PROBED.matcher(script);
            return id.find() ? id.group(1) + " finished\n" : "";
        }
        if (isWatch(script)) {
            var id = PROBED.matcher(script);
            return !id.find() ? "" : "task " + id.group(1) + " " + guestRun + (guestRun == 0 ? " lost\n" : " finished 0\n");
        }
        if (isStatus(script)) {
            return guestRun == 0 ? "state=missing\n"
                    : "run=" + guestRun + "\nkind=agent\nstate=finished\nexit=0\nsession_id=s1\n---\n";
        }
        return "";
    }

    private static boolean isProbe(String script) {
        return script.contains("echo $id $s");
    }

    private static boolean isWatch(String script) {
        return script.contains("echo \"task $id");
    }

    private static boolean isStatus(String script) {
        return script.contains("echo run=");
    }

    private static boolean isCancel(String script) {
        return script.startsWith("p=; (");
    }

    private Tasks.Task delegate(Runnable check) {
        return tasks.delegate(instance, "/work", "fix it", Tasks.Profile.NONE, false, check, null);
    }

    /** {@code read} the first run of a task, whose second is launched while the exec {@code which} accepts is out. */
    private void assertTheNewRunStaysRunning(Predicate<String> which, Consumer<Tasks.Task> read) {
        var first = delegate(null);
        late = which;
        meanwhile = () -> tasks.sendMessage(first, "go on", null, null);
        read.accept(first);
        var now = tasks.all().getFirst();
        assertEquals(2, now.runs(), "the second run was launched while the read was out");
        assertEquals(TaskWatcher.RUNNING, now.state());
    }

    @Test
    void aProbeOfTheEarlierRunLeavesTheNewOneRunning() {
        assertTheNewRunStaysRunning(TasksLateReadingTest::isProbe, first -> tasks.busyIn(instance));
    }

    @Test
    void aStatusOfTheEarlierRunLeavesTheNewOneRunning() {
        assertTheNewRunStaysRunning(TasksLateReadingTest::isStatus, tasks::status);
    }

    @Test
    void aCancelOfTheEarlierRunLeavesTheNewOneRunning() {
        assertTheNewRunStaysRunning(TasksLateReadingTest::isCancel, tasks::cancel);
    }

    @Test
    void aStatusReadBeforeTheGuestHadTheTaskLeavesItRunning() {
        var launching = new AtomicReference<Tasks.Task>();
        delegate(() -> launching.set(tasks.all().getFirst()));
        guestRun = 0; // what the guest said before the launch, answered only now
        tasks.status(launching.get());
        assertEquals(TaskWatcher.RUNNING, tasks.all().getFirst().state());
    }

    /** Reported lost, the run would never be polled, and its client never told that it ended. */
    @Test
    void aCancelBeforeTheGuestHadTheTaskIsNotReportedAsItsEnd() {
        var sent = new ArrayList<String>();
        var watcher = tasks.watcher();
        watcher.autoPoll = false;
        watcher.sendTo((method, params) -> sent.add(params.path("state").asText() + " " + params.path("run").asInt(0)));
        watcher.start();
        delegate(() -> tasks.cancel(tasks.all().getFirst()));
        tasks.watchRound(false);
        assertEquals(List.of("running 1", "finished 1"), sent);
    }

    @Test
    void aReadingOfTheCurrentRunStillCounts() {
        var first = delegate(null);
        tasks.status(first);
        assertEquals("finished", tasks.all().getFirst().state());
    }
}
