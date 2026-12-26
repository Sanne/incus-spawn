package dev.incusspawn.mcp;

import dev.incusspawn.command.IsolatedHome;
import dev.incusspawn.config.McpConfig;
import dev.incusspawn.incus.Metadata;
import io.hyperfoil.tools.jjq.value.JqValue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A session holding an instance that stopped answering goes on with its others, and never takes
 * the silence for an answer (#3621). The timeout is what fails when a script runs with no limit.
 */
@ExtendWith(IsolatedHome.class)
@Timeout(10)
class TasksSilentInstanceTest {

    private static final Pattern ASKED = Pattern.compile("; id=(t[0-9a-z-]+); ");

    private final FakeBackend backend = new FakeBackend();
    private final McpConfig config = new McpConfig();
    private final McpSession session =
            new McpSession(new SessionId(7, 1), "alice", 1, "/work", backend, () -> config, s -> false);
    private final Tasks tasks = new Tasks(session, backend, () -> config);
    private String silent;
    private String well;
    private Tasks.Task inSilent;
    private Tasks.Task inWell;
    /** What every instance that answers says of its tasks. */
    private volatile String guest = "running";

    @BeforeEach
    void aTaskInEachOfTwoInstances() {
        config.setTemplates(List.of("tpl-dev"));
        silent = hold();
        well = hold();
        backend.responder = script -> {
            var ids = ASKED.matcher(script).results().map(m -> m.group(1)).distinct().toList();
            if (script.contains("echo $id $s")) return lines(ids, id -> id + " " + guest);
            if (script.startsWith("p=; D=")) return lines(ids, id -> "task " + id + " 1 " + guest + (guest.equals("finished") ? " 0" : ""));
            if (script.contains("echo run=")) return "run=1\nkind=command\nstate=" + guest + "\nexit=0\n---\n";
            return "";
        };
        inSilent = tasks.startCommand(silent, "/work", Map.of(), "sleep 9", null);
        inWell = tasks.startCommand(well, "/work", Map.of(), "sleep 9", null);
    }

    private String hold() {
        var name = session.reserve(new InstanceBackend.TemplateInfo("tpl-dev", "", true, false, List.of(), null, false, Map.of()),
                null, null, null, null);
        backend.instance(name, Map.of(Metadata.MCP_OWNER, "alice", Metadata.MCP_SESSION, "7-1",
                Metadata.PARENT, "tpl-dev", Metadata.STATIC_IP, "10.0.0.5"));
        session.created(name);
        return name;
    }

    private static String lines(List<String> ids, java.util.function.UnaryOperator<String> line) {
        return String.join("\n", ids.stream().map(line).toList()) + "\n";
    }

    private Map<String, String> states() {
        return tasks.all().stream().collect(java.util.stream.Collectors.toMap(Tasks.Task::id, Tasks.Task::state));
    }

    @Test
    void theOtherInstancesTasksAreStillRead() throws Exception {
        backend.hanging.add(silent);
        guest = "finished";
        assertEquals(Map.of(inSilent.id(), "unknown", inWell.id(), "done"),
                tasks.awaitAny(List.of(inSilent, inWell), 5, new ToolContext(message -> {})));
        tasks.allRefreshed();
        assertEquals(Map.of(inSilent.id(), "running", inWell.id(), "finished"), states(), "a silent one stays as it was last seen");
    }

    @Test
    void theOtherInstancesTasksAreStillReported() {
        var told = new ArrayList<JqValue>();
        tasks.watcher().autoPoll = false;
        tasks.watcher().sendTo((method, params) -> {
            synchronized (told) {
                told.add(params);
            }
        });
        tasks.watcher().start();
        backend.hanging.add(silent);
        guest = "finished";
        tasks.watchRound(true);
        assertEquals(List.of(inWell.id()), told.stream().map(p -> p.path("task_id").asText()).toList());
    }

    @Test
    void aHangingLoginProfileHidesNoTasksState() {
        backend.hangingProfile.add(silent);
        guest = "finished";
        tasks.allRefreshed();
        assertEquals(Map.of(inSilent.id(), "finished", inWell.id(), "finished"), states());
    }

    @Test
    void aHangingLoginProfileHidesNoTasksEndFromAWait() throws Exception {
        backend.hangingProfile.add(silent);
        guest = "finished";
        assertEquals(Map.of(inSilent.id(), "done"), tasks.awaitAny(List.of(inSilent), 5, new ToolContext(message -> {})));
        assertEquals(1, backend.heldLimits.size(), "by the exec that blocks, not a poll");
    }

    @Test
    void aWaitForASilentInstanceEndsSayingNothingIsKnown() {
        backend.hanging.add(silent);
        var refused = assertThrows(ToolError.class, () -> tasks.await(inSilent, 0, new ToolContext(message -> {})));
        assertEquals(ToolError.Code.UNAVAILABLE, refused.code);
        assertTrue(refused.getMessage().contains("does not know whether task " + inSilent.id() + " still runs"), refused.getMessage());
        assertEquals("running", states().get(inSilent.id()));
    }

    @Test
    void aLaunchThatRanPastItsLimitKeepsItsTaskAndKey() {
        backend.hangingProfile.add(silent);
        var refused = assertThrows(ToolError.class, () -> tasks.startCommand(silent, "/work", Map.of(), "make", "k1"));
        var kept = tasks.keyed(silent, Tasks.COMMAND, "k1");
        assertTrue(refused.getMessage().contains("whether task " + kept.id()), refused.getMessage());
        assertTrue(kept.busy() && !kept.launching(), "its slot stays counted, and a read can free it");
        guest = "lost";
        tasks.allRefreshed();
        assertEquals("lost", states().get(kept.id()), "the guest has no such run");
    }

    /** A person's Claude Code in the conversation of every agent task. */
    private volatile boolean attached;
    /** What the guest says of the only run of an agent task it knows, its first. */
    private volatile String turnOne = "finished";

    /** An agent task whose second turn's launch timed out and started nothing. */
    private Tasks.Task aSecondTurnThatNeverStarted() {
        backend.responder = script -> {
            var ids = ASKED.matcher(script).results().map(m -> m.group(1)).distinct().toList();
            var who = attached ? "claude 77 /elsewhere\n%sresume 77 s1\n" : "";
            if (script.contains("echo $id $s")) return lines(ids, id -> id + " " + turnOne + " 1");
            if (script.startsWith("p=; D=")) {
                return lines(ids, id -> "task " + id + " 1 " + turnOne + (turnOne.equals("finished") ? " 0\nsid " + id + " s1\ncwd " + id + " /work" : ""))
                        + (attached ? "presence " + who.formatted("presence ") : "");
            }
            if (script.contains("echo run=")) {
                return "run=1\nkind=agent\nstate=" + turnOne + "\nexit=0\nsession_id=s1\n"
                        + (attached ? "presence=" + who.formatted("presence=") : "") + "---\nreport of turn 1\n";
            }
            return "";
        };
        var task = tasks.delegate(well, "/work", "fix it", Tasks.Profile.NONE, true, null, null);
        tasks.watchRound(true); // a watching client has heard how turn 1 ended
        assertThrows(ToolError.class, () -> tasks.sendMessage(task, "more", null, () -> backend.hangingProfile.add(well)));
        backend.hangingProfile.clear();
        return task;
    }

    @Test
    void theTurnBeforeDoesNotPassForOneThatNeverStartedWithAPersonInItEither() {
        var task = aSecondTurnThatNeverStarted();
        attached = true;
        var status = tasks.status(tasks.require(task.id()).task());
        assertEquals("lost", status.state());
        assertEquals(2, status.run());
        assertEquals("", status.output().forParsing());
        assertEquals(77L, status.attachedPid(), "the person is still named: send_message is refused while they are there");
    }

    @Test
    void aWatchingClientHearsThatATurnNeverStarted() {
        for (var before : List.of("finished", "lost")) {
            for (var person : List.of(false, true)) {
                attached = false;
                turnOne = before;
                var told = watchedChanges();
                var task = aSecondTurnThatNeverStarted();
                told.clear();
                attached = person;
                tasks.watchRound(false);
                tasks.watchRound(false);
                assertEquals(List.of(task.id() + " 2 lost null"), told, "after a turn that was " + before);
                assertEquals("lost", states().get(task.id()));
            }
        }
    }

    /** What a watching client is told from now on, as {@code <id> <run> <state> <exit>}. */
    private List<String> watchedChanges() {
        var told = new java.util.concurrent.CopyOnWriteArrayList<String>();
        tasks.watcher().autoPoll = false;
        tasks.watcher().sendTo((method, p) -> {
            if (p.path("instance").asText().equals(well) && !p.path("task_id").asText().equals(inWell.id())) {
                told.add(p.path("task_id").asText() + " " + p.path("run").asInt(-1) + " " + p.path("state").asText() + " "
                        + (p.path("exit_code").isMissingNode() ? null : p.path("exit_code").asInt(-1)));
            }
        });
        tasks.watcher().start();
        return told;
    }

    @Test
    void aTurnWhoseLaunchStartedNothingDoesNotPassForTheTurnBefore() {
        var task = aSecondTurnThatNeverStarted();
        tasks.allRefreshed();
        assertEquals("lost", states().get(task.id()));
        var turn = tasks.all().stream().filter(t -> t.id().equals(task.id())).findFirst().orElseThrow();
        var status = tasks.status(turn);
        assertEquals("lost", status.state());
        assertEquals(2, status.run());
        assertEquals("", status.output().forParsing());
    }

    @Test
    void aCancelThatRanPastItsLimitDoesNotSayTheTaskEnded() {
        backend.hangingProfile.add(silent);
        var refused = assertThrows(ToolError.class, () -> tasks.cancel(inSilent));
        assertEquals(ToolError.Code.UNAVAILABLE, refused.code);
        assertEquals("running", states().get(inSilent.id()));
    }
}
