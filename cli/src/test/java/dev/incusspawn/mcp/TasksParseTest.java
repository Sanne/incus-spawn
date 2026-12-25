package dev.incusspawn.mcp;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * How {@link Tasks#parse} reads a status report, on the host; {@link TaskScriptsTest} runs the
 * scripts that write one, on Linux only.
 */
class TasksParseTest {

    @Test
    void aUnitStateNobodyCouldReadIsUnknownNotLost() {
        assertEquals("unknown", Tasks.parse("run=1\nkind=command\nstate=unknown\nstderr_marker=---stderr\n---\n\n---stderr\n").state());
        assertEquals("lost", Tasks.parse("run=1\nkind=command\nstate=lost\nstderr_marker=---stderr\n---\n\n---stderr\n").state());
    }

    @Test
    void timesAreReadOnlyWhenTheGuestGaveSome() {
        var status = Tasks.parse("run=1\nkind=command\nstate=running\nstarted=1790000000\nactivity=\nstderr_marker=---stderr\n---\n\n---stderr\n");
        assertEquals(java.time.Instant.ofEpochSecond(1790000000), status.startedAt());
        assertNull(status.lastActivity(), "no output yet");
        assertNull(Tasks.parse("run=1\nkind=command\nstate=running\nstarted=$(evil)\n---\n").startedAt());
    }

    @Test
    void nonIntegerExitValueIsNullRatherThanThrowing() {
        for (var bad : List.of("", "not-a-number", "99999999999999999")) {
            var status = Tasks.parse("run=1\nkind=command\nstate=finished\nexit=" + bad + "\nstderr_marker=---stderr\n---\n\n---stderr\n");
            assertEquals("finished", status.state());
            assertNull(status.exit(), "unparseable exit must be null, not throw: " + bad);
        }
        assertEquals(143, Tasks.parse("run=1\nkind=command\nstate=finished\nexit= 143 \n---\n").exit());
    }

    @Test
    void legacyClaudeAndVersionedCodexSessionsDetectHumanTakeover() {
        var legacy = "run=1\nkind=agent\nstate=finished\nexit=0\nsession_id=saved\ncwd=/work\n"
                + "presence=claude 12 /elsewhere\npresence=resume 12 saved\n---\n";
        assertEquals("attached", Tasks.parse(legacy).state());
        assertEquals("attached", Tasks.parse(legacy.replace("presence=claude", "identity=1 codex\npresence=codex")).state());
        assertEquals("finished", Tasks.parse(legacy.replace("presence=claude", "identity=1 codex\npresence=claude")).state());
        assertEquals(DelegateAgent.UNKNOWN, Tasks.recordedAgent("2 codex"));
        assertEquals(DelegateAgent.UNKNOWN, Tasks.recordedAgent("1 malicious"));
        assertEquals(DelegateAgent.CLAUDE, Tasks.recordedAgent(null));
    }

    @Test
    void codexProgressIncludesRunningItemsAndCountsOnlyCompletedMessages() {
        var summary = CodexEvents.summarize("""
                {"type":"item.started","item":{"type":"command_execution","command":"make test"}}
                {"type":"item.updated","item":{"type":"agent_message","text":"working"}}
                {"type":"item.completed","item":{"type":"agent_message","text":"done"}}
                {"type":"isx.codex.result","success":true,"report_bytes":4}
                """, 3);
        assertEquals(List.of("command_execution: make test", "agent_message: working", "agent_message: done"), summary.recent());
        assertEquals(1, summary.assistantMessages());
        assertEquals("success", summary.result().path("subtype").asText());
    }

    @Test
    void aRecordedEffortIsKeptOnlyWhenTheTasksAgentTakesIt() {
        // Written in the guest: anything a coordinator could not have chosen for that agent is dropped.
        assertEquals(new Tasks.Profile("opus", "max"), Tasks.recordedProfile("opus", "max", DelegateAgent.CLAUDE));
        assertEquals(new Tasks.Profile(null, null), Tasks.recordedProfile("-", "max", DelegateAgent.PI));
        assertEquals(new Tasks.Profile(null, "off"), Tasks.recordedProfile("-", "off", DelegateAgent.PI));
        assertEquals(new Tasks.Profile(null, null), Tasks.recordedProfile("-", "--x", DelegateAgent.CODEX));
    }

    @Test
    void literalStderrMarkerInOutputDoesNotTruncateStdout() {
        var withMarker = "run=1\nkind=command\nstate=finished\nexit=0\nstderr_marker=---stderr-0123456789abcdef\n---\n"
                + "out1\n---stderr\nout2\n\n---stderr-0123456789abcdef\nerr1\n---stderr\nerr2\n";
        var parsedMarker = Tasks.parse(withMarker);
        assertEquals("out1\n---stderr\nout2", parsedMarker.output().forParsing());
        assertEquals("err1\n---stderr\nerr2\n", parsedMarker.stderr().forParsing());
    }

    /** A line a task has not ended may be cut inside a credential, which nothing recognizes then (#3597). */
    @Test
    void theLastLineOfATaskThatDidNotEndByItselfIsShownOnlyWhole() {
        for (var state : java.util.List.of("running", "lost", "unknown", "finished\nexit=143")) {
            var cut = Tasks.parse(command(state, "one\nhttps://bob:hun", "two\nhttps://eve:sec"));
            assertEquals("one", cut.output().toString(), state);
            assertEquals("two", cut.stderr().toString(), state);
            assertEquals("one\nhttps://bob:hun", cut.output().forParsing(), "handed on as printed");
            var whole = Tasks.parse(command(state, "one\nlast\n", "two\nlast\n"));
            assertEquals("one\nlast", whole.output().toString(), state);
            assertEquals("one\nlast", whole.output().forParsing(), state);
            assertEquals("two\nlast", whole.stderr().toString(), state);
        }
        var ended = Tasks.parse(command("finished\nexit=1", "one\nno line feed", "two\nno line feed"));
        assertEquals("one\nno line feed", ended.output().toString(), "it said all of it");
        assertEquals("two\nno line feed", ended.stderr().toString());
        var agent = Tasks.parse("run=1\nkind=agent\nstate=running\nrunner_marker=---r\nstderr_marker=---e\n---\n{}\n\n\n---e\nsaid\nhttps://eve:sec\n---r\nhttps://bob:hun");
        assertEquals("said", agent.stderr().toString());
    }

    private static String command(String state, String stdout, String stderr) {
        return "run=1\nkind=command\nstate=" + state + "\nstderr_marker=---e\n---\n" + stdout + "\n---e\n" + stderr;
    }
}
