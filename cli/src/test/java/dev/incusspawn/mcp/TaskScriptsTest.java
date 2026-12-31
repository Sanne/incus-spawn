package dev.incusspawn.mcp;

import dev.incusspawn.config.Printed;
import dev.incusspawn.util.Eventually;
import java.time.Duration;
import dev.incusspawn.incus.ExecScript;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Runs the task scripts in a real local bash, with stand-ins for what the instance provides:
 * {@code sudo}, {@code systemd-run}/{@code systemctl} (a unit is a background process group),
 * {@code su} and a {@code claude} that speaks stream-json. Linux only: the scripts are written for
 * the guest, which has {@code setsid}, {@code /proc} and GNU {@code grep -z}, and a macOS host has
 * none of them (#1016).
 */
@EnabledOnOs(OS.LINUX)
class TaskScriptsTest {

    /** Spelled out, not {@code TASKS_DIR}: a script that names the directory another way is left as it is. */
    private static final String GUEST_TASKS = "/home/agentuser/.isx-mcp/tasks";
    private static final Pattern CARRIED_SCRIPT = Pattern.compile("echo ([A-Za-z0-9+/=]+) \\| base64 -d");
    /** The marker with a task's ID, not yet followed by this test's home. */
    private static final Pattern TASK_MARKER = Pattern.compile(TaskScripts.TASK_ENV + "=[a-z0-9-]+(?![a-z0-9.-])");

    @TempDir
    Path home;
    private Path bin;
    private Path work;

    private static final String CLAUDE_STUB = """
            #!/bin/bash
            # Records its arguments, answers in stream-json, and edits the repository.
            prompt=$(cat)
            printf '%s\\n' "$*" >> "$HOME/claude-args"
            printf '%s\\n' "$ISX_MCP_TASK" > "$HOME/task-env"
            sid=sess-$(basename "$HOME")
            # A resume Claude Code cannot find: no init, and a made-up ID in the result.
            case $prompt in *RESUME-FAILS*) echo '{"type":"result","subtype":"error_during_execution","is_error":true,"num_turns":0,"session_id":"made-up-1"}'; exit 1;; esac
            echo '{"type":"system","subtype":"init","session_id":"'$sid'","model":"stub"}'
            # Cut off before Claude Code wrote the session's transcript.
            case $prompt in *NO-TRANSCRIPT*) exec sleep 300;; esac
            mkdir -p "$HOME/.claude/projects/-work" && : >> "$HOME/.claude/projects/-work/$sid.jsonl"
            case $prompt in *KEEP-WORKING*) exec sleep 300;; esac
            echo '{"type":"assistant","message":{"content":[{"type":"text","text":"Looking at it"},{"type":"tool_use","name":"Bash","input":{"command":"make test"}}]},"session_id":"'$sid'"}'
            echo "changed by: $prompt" > NEW_FILE
            echo more >> tracked.txt
            printf '{"type":"result","subtype":"success","is_error":false,"result":"Done: %s","num_turns":2,"total_cost_usd":0.01,"session_id":"%s"}\\n' "$prompt" "$sid"
            """;

    @BeforeEach
    void stubs() throws Exception {
        bin = Files.createDirectories(home.resolve("bin"));
        stub("sudo", "[ \"$1\" = -n ] && shift; exec \"$@\"");
        stub("su", "exec bash -c \"$4\"");
        stub("systemd-run", """
                unit=; while [ "$1" != -- ]; do case "$1" in --unit=*) unit=${1#--unit=};; esac; shift; done; shift
                mkdir -p "$HOME/units"; setsid "$@" < /dev/null > /dev/null 2>&1 & echo $! > "$HOME/units/$unit"
                # Until setsid has made the group, a kill of the unit finds none; a run that already ended needs no wait.
                while kill -0 $! 2>/dev/null && ! kill -0 -- -$! 2>/dev/null; do sleep 0.01; done
                """);
        stub("systemctl", """
                p=$(cat "$HOME/units/${@: -1}" 2>/dev/null)
                case "$1" in
                  is-active) shift; q=; [ "$1" = -q ] && { q=1; shift; }; rc=0
                    for u in "$@"; do p=$(cat "$HOME/units/$u" 2>/dev/null)
                      if [ -n "$p" ] && kill -0 "$p" 2>/dev/null; then [ -n "$q" ] || echo active; else [ -n "$q" ] || echo inactive; rc=3; fi
                    done; exit $rc;;
                  show) shift 4; for u in "$@"; do p=$(cat "$HOME/units/$u" 2>/dev/null)
                      [ -n "$p" ] && kill -0 "$p" 2>/dev/null && echo "$p" || echo 0; done;;
                  list-units) for f in "$HOME"/units/*; do [ -f "$f" ] || continue; u=${f##*/}
                      case $u in ${@: -1}) kill -0 "$(cat "$f")" 2>/dev/null && echo "$u.service loaded active running";; esac; done; true;;
                  # As systemd: back once the unit's processes have ended. One that ignores TERM is given up on, as after a stop timeout.
                  stop) i=0; [ -n "$p" ] && kill -TERM -- -"$p" 2>/dev/null \\
                      && while [ $i -lt 100 ] && kill -0 -- -"$p" 2>/dev/null; do sleep 0.01; i=$((i+1)); done; true;;
                esac
                """);
        stub("claude", CLAUDE_STUB.substring(CLAUDE_STUB.indexOf('\n') + 1));
        work = Files.createDirectories(home.resolve("work"));
        git("init", "-q");
        git("-c", "user.email=a@b", "-c", "user.name=a", "commit", "-q", "--allow-empty", "-m", "base");
        Files.writeString(work.resolve("tracked.txt"), "one\n");
        git("add", "tracked.txt");
        git("-c", "user.email=a@b", "-c", "user.name=a", "commit", "-q", "-m", "tracked");
    }

    /** The session id the stub reports: unique per test, so a stray process of another cannot match. */
    private String sessionId() {
        return "sess-" + home.getFileName();
    }

    private void stub(String name, String body) throws IOException {
        var f = bin.resolve(name);
        Files.writeString(f, "#!/bin/bash\n" + body + "\n");
        Files.setPosixFilePermissions(f, PosixFilePermissions.fromString("rwxr-xr-x"));
    }

    private void git(String... args) throws Exception {
        var cmd = new java.util.ArrayList<String>();
        // No detached auto maintenance racing @TempDir cleanup (#1473).
        cmd.addAll(java.util.List.of("git", "-c", "gc.auto=0", "-c", "maintenance.auto=false"));
        cmd.addAll(java.util.List.of(args));
        var p = new ProcessBuilder(cmd).directory(work.toFile()).redirectErrorStream(true).start();
        assertTrue(p.waitFor(10, TimeUnit.SECONDS));
    }

    /**
     * {@code script} with the instance's task directory, an absolute path, moved under this test's
     * home, and its tasks marked as this test's ({@link #marker}), in the run script a launch
     * carries as base64 too.
     */
    private String here(String script) {
        return moved(CARRIED_SCRIPT.matcher(script).replaceAll(m -> Matcher.quoteReplacement("echo " + TaskScripts.b64(
                moved(new String(Base64.getDecoder().decode(m.group(1)), StandardCharsets.UTF_8))) + " | base64 -d")));
    }

    private String moved(String script) {
        return TASK_MARKER.matcher(script.replace(GUEST_TASKS, home.resolve(".isx-mcp/tasks").toString()))
                .replaceAll(m -> Matcher.quoteReplacement(marker(m.group())));
    }

    /**
     * {@code id} as {@link #here} marks the task's processes. A cancel signals every process on the
     * machine with its task's marker: with the bare ID, one test run kills the tasks of another (#3916).
     */
    private String marker(String id) {
        return id + "." + home.getFileName();
    }

    /** {@code script}, looking for tasks in a home where none ever ran. */
    private String whereNoTaskRan(String script) {
        return script.replace(GUEST_TASKS, home.resolve("empty/.isx-mcp/tasks").toString());
    }

    private String sh(String script, String stdin) throws Exception {
        return sh(script, stdin, 30);
    }

    /** {@link #sh}, failing (and killing the script) unless it ends within {@code seconds}. */
    private String sh(String script, String stdin, int seconds) throws Exception {
        return sh(script, stdin, seconds, home);
    }

    /** {@link #sh}, with {@code HOME} at {@code shellHome}, as a login profile may set it. */
    private String sh(String script, String stdin, int seconds, Path shellHome) throws Exception {
        var pb = new ProcessBuilder("bash", "-c", here(script)).directory(home.toFile());
        pb.environment().put("HOME", shellHome.toString());
        pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        // Pi's session locations: the default one under this test's home.
        pb.environment().remove("PI_CODING_AGENT_DIR");
        pb.environment().remove("PI_CODING_AGENT_SESSION_DIR");
        // opencode's config is under XDG_CONFIG_HOME when set, as GitHub's runners set it: the default one here.
        pb.environment().remove("XDG_CONFIG_HOME");
        var outFile = Files.createTempFile(home, "script-out-", ".txt");
        var errFile = Files.createTempFile(home, "script-err-", ".txt");
        pb.redirectOutput(outFile.toFile()).redirectError(errFile.toFile());
        var p = pb.start();
        p.getOutputStream().write(stdin.getBytes(StandardCharsets.UTF_8));
        p.getOutputStream().close();
        if (!p.waitFor(seconds, TimeUnit.SECONDS)) {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
            throw new AssertionError("still waiting after " + seconds + " s: " + script);
        }
        // Decoded as Tasks decodes an exec's output: a tail cut inside a character is no error.
        var out = new String(Files.readAllBytes(outFile), StandardCharsets.UTF_8);
        var err = new String(Files.readAllBytes(errFile), StandardCharsets.UTF_8);
        Files.delete(outFile);
        Files.delete(errFile);
        assertEquals(0, p.exitValue(), "script failed: " + err + "\n" + script);
        return out;
    }

    private Tasks.Status awaitFinished(String id) throws Exception {
        return dev.incusspawn.util.Eventually.poll("task " + id + " to finish", java.time.Duration.ofSeconds(20), () -> {
            var status = Tasks.parse(sh(TaskScripts.status(id, 65536), ""));
            return status.running() ? null : status;
        });
    }

    @Test
    void aDelegatedAgentRunsReportsAndCanBeResumed() throws Exception {
        var id = "t1-abc";
        sh(TaskScripts.launch(id, 1, Tasks.AGENT, TaskScripts.agentRun(id, 1, work.toString(), Tasks.Profile.NONE)),
                "fix the 'flaky' test; don't push");
        var status = awaitFinished(id);
        assertEquals("finished", status.state());
        assertEquals(0, status.exit());
        var summary = StreamJsonEvents.summarize(status.output().forParsing(), 5);
        assertTrue(summary.finished());
        assertEquals("Done: fix the 'flaky' test; don't push", summary.resultText());
        assertEquals(java.util.List.of("said: Looking at it", "ran Bash: make test"), summary.recent());

        var args = Files.readString(home.resolve("claude-args"));
        assertTrue(args.contains("--append-system-prompt You are a delegate"), args);
        assertFalse(args.contains("--max-turns"), "no turn limit: " + args);
        assertTrue(args.contains("--permission-mode bypassPermissions"), args);
        assertEquals(marker("t1-abc"), Files.readString(home.resolve("task-env")).strip(), "the run marks what it starts");
        assertFalse(args.contains("--resume"), args);

        // The diff covers the untracked file and the uncommitted edit, against the recorded base.
        var diff = sh(TaskScripts.diff(id, null, 100_000), "");
        assertTrue(diff.contains("NEW_FILE"), diff);
        assertTrue(diff.contains("+changed by: fix the 'flaky' test"), diff);
        assertTrue(diff.contains("+more"), diff);
        var index = work.resolve(".git/index");
        assertTrue(sh("cd " + work + " && git status --porcelain", "").contains("?? NEW_FILE"),
                "the instance's own index is untouched");
        assertTrue(Files.exists(index));

        // A second turn resumes the recorded session.
        sh(TaskScripts.launch(id, 2, Tasks.AGENT, TaskScripts.agentRun(id, 2, work.toString(), Tasks.Profile.NONE)),
                "now open a PR");
        var second = awaitFinished(id);
        assertEquals(2, second.run());
        assertEquals("Done: now open a PR", StreamJsonEvents.summarize(second.output().forParsing(), 1).resultText());
        assertTrue(Files.readString(home.resolve("claude-args")).contains("--resume " + sessionId()));
    }

    @Test
    void aTaskLaunchedUnderAProfilesOtherHomeIsSeenByTheProbes() throws Exception {
        // A launch is a login shell, whose profile may change HOME; the probes read no profile
        stub("systemd-run", "exit 0");
        stub("systemctl", "echo active");
        var profileHome = Files.createDirectories(home.resolve("other"));
        var id = "t1-abc";
        sh(TaskScripts.launch(id, 1, Tasks.AGENT, TaskScripts.agentRun(id, 1, work.toString(), Tasks.Profile.NONE)),
                "go", 30, profileHome);
        assertEquals("task t1-abc running\n", sh(TaskScripts.busy(), ""), "counts against max-concurrent-tasks");
        assertEquals("task t1-abc running\n", sh(TaskScripts.unfinished(), ""), "keeps its orphan");
        assertNotNull(TaskScripts.agentIdle(sh(TaskScripts.agentIdle(), "").lines().toList()));
        assertFalse(Files.exists(profileHome.resolve(".isx-mcp")), "the task directory followed the profile's HOME");
    }

    /** Waits until run {@code run} of task {@code id} has written {@code text} to its events. */
    private void awaitEvents(String id, int run, String text) throws Exception {
        var events = home.resolve(".isx-mcp/tasks/" + id + "/events-" + run + ".jsonl");
        dev.incusspawn.util.Eventually.await(text + " in " + events, java.time.Duration.ofSeconds(20),
                () -> Files.exists(events) && Files.readString(events).contains(text));
    }

    @Test
    void aCancelledRunKeepsItsSessionSoTheNextMessageResumesIt() throws Exception {
        var id = "t1-abc";
        sh(TaskScripts.launch(id, 1, Tasks.AGENT, TaskScripts.agentRun(id, 1, work.toString(), Tasks.Profile.NONE)), "KEEP-WORKING");
        awaitEvents(id, 1, "\"subtype\":\"init\"");
        // The transcript is written just after the init event.
        var transcript = home.resolve(".claude/projects/-work/" + sessionId() + ".jsonl");
        dev.incusspawn.util.Eventually.await("the transcript at " + transcript, java.time.Duration.ofSeconds(20),
                () -> Files.exists(transcript));
        sh(TaskScripts.cancel(id), "");
        var cancelled = Tasks.parse(sh(TaskScripts.status(id, 1000), ""));
        assertEquals(143, cancelled.exit());
        assertEquals(sessionId(), cancelled.sessionId(), "the cancel saved the session the run script could not");

        sh(TaskScripts.launch(id, 2, Tasks.AGENT, TaskScripts.agentRun(id, 2, work.toString(), Tasks.Profile.NONE)), "carry on");
        var second = awaitFinished(id);
        assertEquals(0, second.exit());
        assertTrue(Files.readString(home.resolve("claude-args")).contains("--resume " + sessionId()));
    }

    @Test
    void aRunCancelledBeforeItsTranscriptSavesNoSessionAndTheNextIsRefusedWithoutAResume() throws Exception {
        var id = "t1-abc";
        sh(TaskScripts.launch(id, 1, Tasks.AGENT, TaskScripts.agentRun(id, 1, work.toString(), Tasks.Profile.NONE)), "NO-TRANSCRIPT");
        awaitEvents(id, 1, "\"subtype\":\"init\"");
        sh(TaskScripts.cancel(id), "");
        assertNull(Tasks.parse(sh(TaskScripts.status(id, 1000), "")).sessionId(), "Claude Code could not resume it");

        // Claude Code fails --resume "" at once, and reports a made-up session ID that would be saved.
        Files.delete(home.resolve("claude-args"));
        sh(TaskScripts.launch(id, 2, Tasks.AGENT, TaskScripts.agentRun(id, 2, work.toString(), Tasks.Profile.NONE)), "carry on");
        var second = awaitFinished(id);
        assertEquals(125, second.exit());
        assertTrue(second.stderr().contains("never saved a Claude Code session"), second.stderr().toString());
        assertFalse(Files.exists(home.resolve("claude-args")), "Claude Code was not started");
    }

    @Test
    void aResumeClaudeCodeRefusedLeavesTheSavedSession() throws Exception {
        var id = "t1-abc";
        sh(TaskScripts.launch(id, 1, Tasks.AGENT, TaskScripts.agentRun(id, 1, work.toString(), Tasks.Profile.NONE)), "go");
        assertEquals(sessionId(), awaitFinished(id).sessionId());
        sh(TaskScripts.launch(id, 2, Tasks.AGENT, TaskScripts.agentRun(id, 2, work.toString(), Tasks.Profile.NONE)), "RESUME-FAILS");
        var failed = awaitFinished(id);
        assertEquals(1, failed.exit());
        assertEquals(sessionId(), failed.sessionId(), "not the made-up ID of the refused resume");
    }

    @Test
    void aSessionWhoseTranscriptClaudeCodeDeletedIsGoneAndItsResumeIsRefused() throws Exception {
        var id = "t1-abc";
        sh(TaskScripts.launch(id, 1, Tasks.AGENT, TaskScripts.agentRun(id, 1, work.toString(), Tasks.Profile.NONE)), "go");
        var finished = awaitFinished(id);
        assertEquals(sessionId(), finished.sessionId());
        assertFalse(finished.sessionGone());

        // What Claude Code's cleanupPeriodDays does to an old conversation.
        Files.delete(home.resolve(".claude/projects/-work/" + sessionId() + ".jsonl"));
        var gone = Tasks.parse(sh(TaskScripts.status(id, 1000), ""));
        assertEquals(sessionId(), gone.sessionId(), "still the conversation it had");
        assertTrue(gone.sessionGone(), "but Claude Code can no longer resume it");

        Files.delete(home.resolve("claude-args"));
        sh(TaskScripts.launch(id, 2, Tasks.AGENT, TaskScripts.agentRun(id, 2, work.toString(), Tasks.Profile.NONE)), "carry on");
        var refused = awaitFinished(id);
        assertEquals(125, refused.exit());
        assertTrue(refused.stderr().contains("its Claude Code conversation is gone"), refused.stderr().toString());
        assertFalse(Files.exists(home.resolve("claude-args")), "Claude Code was not started");
    }

    @Test
    void aCodexOrPiTaskIsNeverJudgedByClaudeCodesTranscripts() throws Exception {
        for (var agent : List.of("codex", "pi")) {
            var d = finishedTaskFiles("t5-" + agent, Tasks.AGENT);
            Files.writeString(d.resolve("identity"), "1 " + agent + "\n");
            Files.writeString(d.resolve("session_id"), sessionId());
            assertFalse(Tasks.parse(sh(TaskScripts.status("t5-" + agent, 1000), "")).sessionGone(), agent);
        }
    }

    @Test
    void aDelegateRunsUnderItsProfileAndRecordsIt() throws Exception {
        var id = "t1-abc";
        sh(TaskScripts.launch(id, 1, Tasks.AGENT, TaskScripts.agentRun(id, 1, work.toString(),
                new Tasks.Profile("claude-haiku-4-5"))), "rebase");
        awaitFinished(id);
        var args = Files.readString(home.resolve("claude-args"));
        assertTrue(args.contains("--model claude-haiku-4-5 "), args);
        // An adopting session learns the profile with the task.
        assertTrue(sh(TaskScripts.list(), "").contains("t1-abc agent 1 done claude-haiku-4-5 - - "));

        // An effort is passed and recorded beside the model.
        sh(TaskScripts.launch("t3-abc", 1, Tasks.AGENT, TaskScripts.agentRun("t3-abc", 1, work.toString(),
                new Tasks.Profile(null, "max"))), "design");
        awaitFinished("t3-abc");
        var third = Files.readString(home.resolve("claude-args")).lines().reduce((a, b) -> b).orElseThrow();
        assertTrue(third.contains("--effort max ") && !third.contains("--model"), third);
        assertTrue(sh(TaskScripts.list(), "").contains("t3-abc agent 1 done - max - "));

        // Without one, the template's model (no --model).
        sh(TaskScripts.launch("t2-abc", 1, Tasks.AGENT, TaskScripts.agentRun("t2-abc", 1, work.toString(),
                Tasks.Profile.NONE)), "design");
        awaitFinished("t2-abc");
        var second = Files.readString(home.resolve("claude-args")).lines().reduce((a, b) -> b).orElseThrow();
        assertFalse(second.contains("--model"), second);
        assertTrue(sh(TaskScripts.list(), "").contains("t2-abc agent 1 done - - - "));
    }

    @Test
    void aModelCheckPassesOnlyWhenTheModelAnswers() throws Exception {
        stub("claude", """
                printf '%s\\n' "$*" >> "$HOME/check-args"
                case "$*" in
                  *"--model good"*) echo '{"type":"result","subtype":"success","is_error":false,"result":"OK"}';;
                  *"--model refused"*) echo '{"type":"result","subtype":"success","is_error":true,"result":"API Error: 404 model: refused"}';;
                  *) echo 'There is an issue with the selected model (broken).' >&2; exit 1;;
                esac
                """);
        assertEquals(null, check("good"));
        var args = Files.readString(home.resolve("check-args"));
        assertTrue(args.contains("--model good") && args.contains("--max-turns 1") && args.contains("--tools "), args);
        assertTrue(check("refused").contains("API Error: 404 model: refused"));
        assertTrue(check("broken").contains("issue with the selected model"));
        Files.delete(bin.resolve("claude"));
        assertTrue(check("good").contains("no Claude Code"));
        assertTrue(ModelCheck.refusal(124, Printed.of(""), Printed.of("")).contains("did not answer within"), "timeout's exit says what happened");
        assertTrue(ModelCheck.script("good").contains("timeout " + ModelCheck.TIMEOUT_SECONDS + " claude -p"),
                "a stalled API cannot hold the call");
    }

    /** {@link ModelCheck}'s verdict on a model, its script run here; without a claude, none is found. */
    private String check(String model) throws Exception {
        var pb = new ProcessBuilder("bash", "-c", ModelCheck.script(model)).directory(home.toFile());
        pb.environment().put("HOME", home.toString());
        pb.environment().put("PATH", bin + ":/usr/bin:/bin");
        var p = pb.start();
        p.getOutputStream().close();
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        return ModelCheck.refusal(p.exitValue(), Printed.of(new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8)),
                Printed.of(new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8)));
    }

    @Test
    void aPathLimitsTheDiffAndATooLargeOneReturnsOnlyTheSummary() throws Exception {
        var id = "t2-abc";
        sh(TaskScripts.launch(id, 1, Tasks.AGENT, TaskScripts.agentRun(id, 1, work.toString(), Tasks.Profile.NONE)), "go");
        awaitFinished(id);
        var only = sh(TaskScripts.diff(id, "tracked.txt", 100_000), "");
        assertTrue(only.contains("+more") && !only.contains("NEW_FILE"), only);
        var small = sh(TaskScripts.diff(id, null, 10), "");
        assertTrue(small.contains("(too large"), small);
        assertTrue(small.contains("tracked.txt"), "the stat summary is still there: " + small);
    }

    @Test
    void aLinkedWorktreesChangesAreInTheDiff() throws Exception {
        // A worktree's .git is a file, not a directory: .git/index does not exist there.
        git("worktree", "add", "-q", home.resolve("wt").toString());
        var wt = home.resolve("wt");
        assertTrue(Files.isRegularFile(wt.resolve(".git")));
        var id = "t9-wt";
        sh(TaskScripts.launch(id, 1, Tasks.AGENT, TaskScripts.agentRun(id, 1, wt.toString(), Tasks.Profile.NONE)), "in a worktree");
        awaitFinished(id);
        var diff = sh(TaskScripts.diff(id, null, 100_000), "");
        assertTrue(diff.contains("+changed by: in a worktree"), diff);
        assertTrue(diff.contains("+more"), diff);
        assertTrue(sh("cd " + wt + " && git status --porcelain", "").contains("?? NEW_FILE"),
                "the worktree's own index is untouched");
    }

    @Test
    void aBackgroundCommandRecordsItsOutputAndExitCode() throws Exception {
        var id = "t3-abc";
        sh(TaskScripts.launch(id, 1, Tasks.COMMAND,
                TaskScripts.commandRun(id, work.toString(), Map.of("GREETING", "it's me"),
                        "echo \"$GREETING\"; echo oops >&2; exit 4")), "");
        var status = awaitFinished(id);
        assertEquals(4, status.exit());
        assertTrue(status.output().forParsing().startsWith("it's me"), status.output().toString());
        assertTrue(status.stderr().forParsing().startsWith("oops"), status.stderr().toString());
    }

    @Test
    void cancellingStopsARunningTask() throws Exception {
        var id = "t4-abc";
        sh(TaskScripts.launch(id, 1, Tasks.COMMAND,
                TaskScripts.commandRun(id, work.toString(), Map.of(), "sleep 300 & sleep 300")), "");
        assertEquals("running", Tasks.parse(sh(TaskScripts.status(id, 1000), "")).state());
        sh(TaskScripts.cancel(id), "");
        var status = Tasks.parse(sh(TaskScripts.status(id, 1000), ""));
        assertEquals("finished", status.state());
        assertEquals(143, status.exit());
    }

    @Test
    void aRunThatStopsOnTermIsNotWaitedForAndOneThatIgnoresItIsKilled() throws Exception {
        var stops = "t40-abc";
        sh(TaskScripts.launch(stops, 1, Tasks.COMMAND, TaskScripts.commandRun(stops, work.toString(), Map.of(), "sleep 300")), "");
        var start = System.nanoTime();
        sh(TaskScripts.cancel(stops), "");
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(2), "the cancel waits only while something is left");
        assertEquals(143, Tasks.parse(sh(TaskScripts.status(stops, 1000), "")).exit());

        var ignores = "t41-abc";
        var pidFile = home.resolve("ignores-term.pid");
        sh(TaskScripts.launch(ignores, 1, Tasks.COMMAND, TaskScripts.commandRun(ignores, work.toString(), Map.of(),
                "echo $$ > " + pidFile + "; trap '' TERM; while :; do sleep 0.1; done")), "");
        Eventually.await("the run that ignores TERM has started", () -> Files.exists(pidFile) && Files.size(pidFile) > 0);
        var pid = Long.parseLong(Files.readString(pidFile).trim());
        sh(TaskScripts.cancel(ignores), "");
        Eventually.await("the run that ignores TERM is killed", () -> ProcessHandle.of(pid).map(h -> !h.isAlive()).orElse(true));
    }

    @Test
    void cancellingSeveralTasksAtOnceStopsEachInOneWait() throws Exception {
        var ids = java.util.List.of("t6-abc", "t7-abc", "t8-abc");
        for (var id : ids) {
            sh(TaskScripts.launch(id, 1, Tasks.COMMAND, TaskScripts.commandRun(id, work.toString(), Map.of(), "sleep 300")), "");
        }
        var start = System.nanoTime();
        sh(TaskScripts.cancelAll(ids), "");
        assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(5), "side by side, not one after another");
        for (var id : ids) assertEquals(143, Tasks.parse(sh(TaskScripts.status(id, 1000), "")).exit(), id);
    }

    @Test
    void aCancelThatFailsFailsTheBatch() throws Exception {
        recordedTask("t9-abc", Tasks.COMMAND, false);
        Files.writeString(home.resolve(".isx-mcp/tasks/t9-abc/current"), "2\n"); // run 2 never recorded an exit
        home.resolve(".isx-mcp/tasks/t9-abc").toFile().setWritable(false); // and none can be written now
        assumeTrue(!"root".equals(System.getProperty("user.name")), "root writes anywhere");
        try {
            var p = new ProcessBuilder("bash", "-c", here(TaskScripts.cancelAll(java.util.List.of("t9-abc", "t10-abc"))));
            p.environment().put("HOME", home.toString());
            p.environment().put("PATH", bin + ":" + System.getenv("PATH"));
            var proc = p.directory(home.toFile()).start();
            assertTrue(proc.waitFor(20, TimeUnit.SECONDS));
            assertEquals(1, proc.exitValue(), "cancel_task must not report a cancel whose exit was not recorded");
        } finally {
            home.resolve(".isx-mcp/tasks/t9-abc").toFile().setWritable(true);
        }
    }

    @Test
    void aTaskThatHasWrittenNothingYetStillHasAStatus() throws Exception {
        var d = Files.createDirectories(home.resolve(".isx-mcp/tasks/t5-abc"));
        Files.writeString(d.resolve("current"), "1\n");
        Files.writeString(d.resolve("kind"), "agent\n");
        assertEquals(1, Tasks.parse(sh(TaskScripts.status("t5-abc", 1000), "")).run());
    }

    @Test
    void theStateProbeTellsRunningFinishedAndLost() throws Exception {
        sh(TaskScripts.launch("t6-abc", 1, Tasks.COMMAND,
                TaskScripts.commandRun("t6-abc", work.toString(), Map.of(), "sleep 300")), "");
        sh(TaskScripts.launch("t7-abc", 1, Tasks.COMMAND,
                TaskScripts.commandRun("t7-abc", work.toString(), Map.of(), "true")), "");
        awaitFinished("t7-abc");
        assertEquals("t6-abc running 1\nt7-abc finished 1\nt8-abc lost\n",
                sh(TaskScripts.states(java.util.List.of("t6-abc", "t7-abc", "t8-abc")), ""));
        sh(TaskScripts.cancel("t6-abc"), "");
    }

    @Test
    void aLaunchWhoseExecWasKilledStartsNothingLater() throws Exception {
        assumeTrue(Files.exists(Path.of("/proc/self/status")), "an orphan is told by /proc");
        var launch = TaskScripts.launch("t9-abc", 1, Tasks.COMMAND,
                TaskScripts.commandRun("t9-abc", work.toString(), Map.of(), "true"));
        assertEquals("1", exitOnceAbandoned(launch));
        assertEquals("t9-abc lost\n", sh(TaskScripts.states(java.util.List.of("t9-abc")), ""));
    }

    @Test
    void aCancelOrReclaimWhoseExecWasKilledEndsNothingLater() throws Exception {
        assumeTrue(Files.exists(Path.of("/proc/self/status")), "an orphan is told by /proc");
        sh(TaskScripts.launch("t11-abc", 1, Tasks.COMMAND,
                TaskScripts.commandRun("t11-abc", work.toString(), Map.of(), "sleep 300")), "");
        try {
            assertEquals("1", exitOnceAbandoned(TaskScripts.cancelAll(java.util.List.of("t11-abc"))));
            assertEquals("t11-abc running 1\n", sh(TaskScripts.states(java.util.List.of("t11-abc")), ""));
            assertEquals("1", exitOnceAbandoned(Reclaim.script("t11-abc", DelegateAgent.CLAUDE, "me", null, 1)));
        } finally {
            sh(TaskScripts.cancel("t11-abc"), "");
        }
    }

    /** The exit code of {@code script} behind a slow login profile: it goes on only after the shell above it has gone. */
    private String exitOnceAbandoned(String script) throws Exception {
        for (var file : java.util.List.of("waiting", "go", "code")) Files.deleteIfExists(home.resolve(file));
        var slow = "touch \"$HOME/waiting\"; while [ ! -f \"$HOME/go\" ]; do sleep 0.05; done; ( " + here(script) + " ); echo $? > \"$HOME/code\"";
        sh("bash -c " + ExecScript.quote(slow) + " </dev/null & while [ ! -f \"$HOME/waiting\" ]; do sleep 0.05; done", "");
        Files.writeString(home.resolve("go"), "");
        Eventually.await("the script to end", () -> Files.exists(home.resolve("code")) && Files.size(home.resolve("code")) > 0);
        return Files.readString(home.resolve("code")).strip();
    }

    @Test
    void theStateProbeSaysUnknownWhenSystemdCannotBeAsked() throws Exception {
        sh(TaskScripts.launch("t10-abc", 1, Tasks.COMMAND,
                TaskScripts.commandRun("t10-abc", work.toString(), Map.of(), "sleep 300")), "");
        // As in a container where the session cannot reach systemd: no answer at all.
        stub("systemctl", "exit 1");
        assertEquals("t10-abc unknown 1\n", sh(TaskScripts.states(java.util.List.of("t10-abc")), ""));
        assertEquals("unknown", Tasks.parse(sh(TaskScripts.status("t10-abc", 0), "")).state(), "not lost");
        var pid = Files.readString(home.resolve("units/isx-task-t10-abc-1")).strip();
        sh("kill -TERM -- -" + pid, "");
    }

    /** The script of a wait, started with its stdin open; it is ended by closing that. */
    private Process startWait(List<String> ids) throws Exception {
        assumeTrue(new ProcessBuilder("sh", "-c", "waitpid --help | grep -q -- --count").start().waitFor() == 0,
                "needs util-linux's waitpid with --count");
        var pb = new ProcessBuilder("bash", "-c", here(TaskScripts.untilOneEnds(ids, 60))).directory(home.toFile());
        pb.environment().put("HOME", home.toString());
        pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        return pb.start();
    }

    private static boolean blocks(Process wait) {
        return wait.descendants().anyMatch(p -> p.info().command().orElse("").endsWith("/waitpid"));
    }

    @Test
    void aWaitBlocksUntilTheFirstTaskEnds() throws Exception {
        sh(TaskScripts.launch("t11-abc", 1, Tasks.COMMAND,
                TaskScripts.commandRun("t11-abc", work.toString(), Map.of(), "sleep 300")), "");
        sh(TaskScripts.launch("t12-abc", 1, Tasks.COMMAND, TaskScripts.commandRun("t12-abc", work.toString(),
                Map.of(), "until [ -e \"$HOME/go\" ]; do sleep 0.05; done")), "");
        var wait = startWait(List.of("t11-abc", "t12-abc"));
        try {
            Eventually.await("the wait to block", () -> blocks(wait));
            Files.writeString(home.resolve("go"), "");
            assertTrue(wait.waitFor(20, TimeUnit.SECONDS), "the end of one task ends the wait");
            assertEquals("t11-abc running 1\nt12-abc running 1\nread\nt11-abc running 1\nt12-abc finished 1\nread\nend\n",
                    new String(wait.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
        } finally {
            wait.destroyForcibly();
            sh(TaskScripts.cancel("t11-abc"), "");
        }
    }

    @Test
    void aWaitNobodyWaitsForLeavesNothingInTheGuest() throws Exception {
        sh(TaskScripts.launch("t13-abc", 1, Tasks.COMMAND,
                TaskScripts.commandRun("t13-abc", work.toString(), Map.of(), "sleep 300")), "");
        var wait = startWait(List.of("t13-abc"));
        try {
            Eventually.await("the wait to block", () -> blocks(wait));
            var left = wait.descendants().toList();
            wait.getOutputStream().close();
            assertTrue(wait.waitFor(20, TimeUnit.SECONDS), "the end of its stdin ends the wait");
            Eventually.await("everything it started to exit", () -> left.stream().noneMatch(ProcessHandle::isAlive));
        } finally {
            wait.destroyForcibly();
            sh(TaskScripts.cancel("t13-abc"), "");
        }
    }

    @Test
    void aWaitDoesNotBlockOnAUnitWithoutAMainProcess() throws Exception {
        // As while a cancel sweeps: the unit is stopped, and the task still reads as running.
        var d = Files.createDirectories(home.resolve(".isx-mcp/tasks/t14-abc"));
        Files.writeString(d.resolve("current"), "1\n");
        Files.writeString(d.resolve("cancelling-1"), System.currentTimeMillis() / 1000 + "\n");
        assertEquals("t14-abc running 1\nread\nend\n", sh(TaskScripts.untilOneEnds(List.of("t14-abc"), 60), ""));
        assertEquals("t15-abc lost\nread\nend\n", sh(TaskScripts.untilOneEnds(List.of("t15-abc"), 60), ""));
    }

    @Test
    void theWatchProbeTellsEachStateAndWhoIsInAFinishedConversation() throws Exception {
        sh(TaskScripts.launch("t20-abc", 1, Tasks.COMMAND,
                TaskScripts.commandRun("t20-abc", work.toString(), Map.of(), "sleep 300")), "");
        sh(TaskScripts.launch("t21-abc", 1, Tasks.COMMAND,
                TaskScripts.commandRun("t21-abc", work.toString(), Map.of(), "exit 5")), "");
        awaitFinished("t21-abc");
        // Its unit ended without recording an exit: killed, or the instance restarted.
        var dead = Files.createDirectories(home.resolve(".isx-mcp/tasks/t22-abc"));
        Files.writeString(dead.resolve("kind"), "command\n");
        Files.writeString(dead.resolve("current"), "1\n");
        var ids = java.util.List.of("t20-abc", "t21-abc", "t22-abc", "t23-abc");
        assertEquals("task t20-abc 1 running\ntask t21-abc 1 finished 5\ntask t22-abc 1 lost\ntask t23-abc 0 lost\n",
                sh(TaskScripts.watch(ids), ""), "no finished agent: no presence probe");

        sh(TaskScripts.launch("t24-abc", 1, Tasks.AGENT,
                TaskScripts.agentRun("t24-abc", 1, work.toString(), Tasks.Profile.NONE)), "go");
        awaitFinished("t24-abc");
        var resumed = claude(home, "bash -c 'sleep 30; :' --resume " + sessionId()).start();
        try {
            var last = new String[] {""};
            dev.incusspawn.util.Eventually.holdsWithin(java.time.Duration.ofSeconds(10), () -> {
                last[0] = sh(TaskScripts.watch(java.util.List.of("t24-abc")), "");
                return last[0].contains("presence resume " + resumed.pid() + " ");
            });
            var watched = last[0];
            assertTrue(watched.startsWith("task t24-abc 1 finished 0\nsid t24-abc " + sessionId()
                    + "\ncwd t24-abc " + work.toRealPath() + "\n"), watched);
            assertTrue(watched.contains("presence resume " + resumed.pid() + " " + sessionId() + "\n"), watched);
        } finally {
            resumed.destroy();
            resumed.waitFor(5, TimeUnit.SECONDS);
        }

        // A task whose kind cannot be read after an agent is not taken for one.
        var kindless = Files.createDirectories(home.resolve(".isx-mcp/tasks/t25-abc"));
        Files.writeString(kindless.resolve("current"), "1\n");
        Files.writeString(kindless.resolve("exit-1"), "0\n");
        var both = sh(TaskScripts.watch(java.util.List.of("t24-abc", "t25-abc")), "");
        assertTrue(both.contains("task t25-abc 1 finished 0\n"), both);
        assertFalse(both.contains("sid t25-abc"), both);

        // Cancelling and then watching, in one exec: the cancel's own exit code is kept.
        sh(TaskScripts.launch("t26-abc", 1, Tasks.COMMAND,
                TaskScripts.commandRun("t26-abc", work.toString(), Map.of(), "sleep 300")), "");
        var ids26 = java.util.List.of("t26-abc");
        assertEquals("task t26-abc 1 finished 143\n", sh(TaskScripts.cancelAll(ids26, TaskScripts.watchBody(ids26)), ""));

        stub("systemctl", "exit 1"); // systemd cannot be asked: not lost, unknown
        assertEquals("task t20-abc 1 unknown\n", sh(TaskScripts.watch(java.util.List.of("t20-abc")), ""));
        var pid = Files.readString(home.resolve("units/isx-task-t20-abc-1")).strip();
        sh("kill -TERM -- -" + pid, "");
    }

    @Test
    void aTaskBeingCancelledReadsRunningUntilItsExitIsRecorded() throws Exception {
        var sleep = new ProcessBuilder("bash", "-c", "command -v sleep").start();
        var realSleep = new String(sleep.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        // The kill sweep's pause between TERM and KILL holds until the test releases it: the
        // window in which the unit is stopped and the exit is not recorded yet.
        stub("sleep", "if [ \"$1\" = 2 ]; then while [ ! -f \"$HOME/release\" ]; do " + realSleep
                + " 0.05; done; else exec " + realSleep + " \"$@\"; fi");
        var id = "t27-abc";
        var ids = java.util.List.of(id);
        sh(TaskScripts.launch(id, 1, Tasks.COMMAND, TaskScripts.commandRun(id, work.toString(), Map.of(), "sleep 300")), "");
        var pb = new ProcessBuilder("bash", "-c", here(TaskScripts.cancel(id))).directory(home.toFile());
        pb.environment().put("HOME", home.toString());
        pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        var cancel = pb.start();
        try {
            dev.incusspawn.util.Eventually.await("the cancel to stop the unit",
                    () -> sh("systemctl is-active isx-task-" + id + "-1 || true", "").contains("inactive"));
            assertFalse(Files.exists(home.resolve(".isx-mcp/tasks/" + id + "/exit-1")), "still in the window");
            assertEquals("task " + id + " 1 running\n", sh(TaskScripts.watch(ids), ""), "not lost: being cancelled");
            assertEquals("running", Tasks.parse(sh(TaskScripts.status(id, 0), "")).state());
            assertEquals(id + " running 1\n", sh(TaskScripts.states(ids), ""));
        } finally {
            Files.writeString(home.resolve("release"), "");
            assertTrue(cancel.waitFor(20, TimeUnit.SECONDS));
        }
        assertEquals("task " + id + " 1 finished 143\n", sh(TaskScripts.watch(ids), ""));

        assertFalse(Files.exists(home.resolve(".isx-mcp/tasks/" + id + "/cancelling-1")), "the stamp is gone");

        // A stamp a cancel that died midway left long ago, or one from the future, counts for
        // nothing: the run is lost after all. Nor is a stamp that is not a number evaluated.
        var d = Files.createDirectories(home.resolve(".isx-mcp/tasks/t28-abc"));
        Files.writeString(d.resolve("kind"), "command\n");
        Files.writeString(d.resolve("current"), "1\n");
        var now = System.currentTimeMillis() / 1000;
        var watch28 = TaskScripts.watch(java.util.List.of("t28-abc"));
        for (var stamp : java.util.List.of(String.valueOf(now - 600), String.valueOf(now + 600), "x[$(touch " + home + "/pwned)]")) {
            Files.writeString(d.resolve("cancelling-1"), stamp + "\n");
            assertEquals("task t28-abc 1 lost\n", sh(watch28, ""), stamp);
        }
        assertFalse(Files.exists(home.resolve("pwned")), "a stamp is data, never evaluated");
        Files.writeString(d.resolve("cancelling-1"), now + "\n");
        assertEquals("task t28-abc 1 running\n", sh(watch28, ""), "a fresh one counts");
    }

    @Test
    void aCancelThatFinishesBetweenTheChecksReadsFinishedNotLost() throws Exception {
        var d = Files.createDirectories(home.resolve(".isx-mcp/tasks/t29-abc"));
        Files.writeString(d.resolve("kind"), "command\n");
        Files.writeString(d.resolve("current"), "1\n"); // no unit: systemd says inactive
        Files.writeString(d.resolve("cancelling-1"), System.currentTimeMillis() / 1000 + "\n");
        // Pins the exit file being looked at once more when the stamp check fails. In the real
        // race the cancel records its exit and removes its stamp before the check's [ -f ], with
        // no command in between to hook; here the hook is date, the check's only command: it
        // records the exit and removes the stamp, and answers a time that makes the stamp it
        // already read stale, so the check fails as it would on a stamp already gone.
        stub("date", "D=$HOME/.isx-mcp/tasks/t29-abc; echo 143 > \"$D/exit-1\"; rm -f \"$D/cancelling-1\"; "
                + "echo " + (System.currentTimeMillis() / 1000 + 3600));
        assertEquals("task t29-abc 1 finished 143\n", sh(TaskScripts.watch(java.util.List.of("t29-abc")), ""));

        Files.delete(d.resolve("exit-1"));
        Files.writeString(d.resolve("cancelling-1"), System.currentTimeMillis() / 1000 + "\n");
        var status = Tasks.parse(sh(TaskScripts.status("t29-abc", 0), ""));
        assertEquals("finished", status.state(), "status() reads it the same way");
        assertEquals(143, status.exit());
    }

    @Test
    void anUnknownTaskIsLost() throws Exception {
        assertEquals("lost", Tasks.parse(sh(TaskScripts.status("t9-zzz", 1000), "")).state());
    }

    @Test
    void anAdoptingSessionFindsTheTasksAndWhereTheyWorked() throws Exception {
        sh(TaskScripts.launch("t1-abc", 1, Tasks.AGENT,
                TaskScripts.agentRun("t1-abc", 1, work.toString(), Tasks.Profile.NONE)), "go");
        awaitFinished("t1-abc");
        sh(TaskScripts.launch("t2-abc", 1, Tasks.COMMAND,
                TaskScripts.commandRun("t2-abc", work.toString(), Map.of(), "sleep 300")), "");
        var listing = sh(TaskScripts.list(), "");
        var physical = work.toRealPath().toString();
        assertTrue(listing.contains("t1-abc agent 1 done - - - " + physical + "\n"), listing);
        assertTrue(listing.contains("t2-abc command 1 running - - - " + physical + "\n"), listing);
        sh(TaskScripts.cancel("t2-abc"), "");
        assertEquals("", sh(whereNoTaskRan(TaskScripts.list()), ""), "no tasks, no output");
    }

    @Test
    void aStatDiffNamesTheFilesAndCountsTheirLines() throws Exception {
        sh(TaskScripts.launch("t1-abc", 1, Tasks.AGENT,
                TaskScripts.agentRun("t1-abc", 1, work.toString(), Tasks.Profile.NONE)), "go");
        awaitFinished("t1-abc");
        // A name no line-based format can carry: the stat is NUL-separated, so it is read whole.
        var odd = "a\tb\n1\t0\tforged";
        Files.writeString(work.resolve(odd), "x\n");
        var diff = Diff.parse(sh(TaskScripts.diff("t1-abc", null, 100_000, true), ""), true);
        var stat = diff.text();
        assertTrue(stat.contains("1\t0\tNEW_FILE"), stat);
        assertTrue(stat.contains("1\t0\ttracked.txt"), stat);
        assertTrue(stat.contains("3 files changed, 3 insertions(+)"), stat);
        assertFalse(stat.contains("deletion"), "git leaves a zero count out: " + stat);
        assertFalse(stat.contains("+++"), "no patch: " + stat);
        // Nor can the name forge a line in the text: control characters are C-quoted there, as git does.
        assertTrue(stat.contains("1\t0\t\"a\\tb\\n1\\t0\\tforged\"\n"), stat);
        assertFalse(stat.contains("\n1\t0\tforged"), stat);
        var read = sh(TaskScripts.diffForReading("t1-abc", null), "");
        assertFalse(read.contains("\0"), "what a model reads has no NULs");
        assertTrue(read.contains("1\t0\t\"a\\tb\\n1\\t0\\tforged\"\n"), read);
        assertFalse(read.contains("\n1\t0\tforged"), read);
        assertTrue(read.contains("\n1\t0\tNEW_FILE\n") && read.contains("+more"), read);
        var files = diff.structured().path("repos").getElement(0).path("files");
        assertEquals(java.util.List.of("NEW_FILE", odd, "tracked.txt"),
                files.asList().stream().map(f -> f.path("path").asText()).sorted().toList(), files.toString());
    }

    @Test
    void aStatTooLargeToReadListsWholeRecordsAndCountsTheRest() throws Exception {
        sh(TaskScripts.launch("t1-abc", 1, Tasks.AGENT,
                TaskScripts.agentRun("t1-abc", 1, work.toString(), Tasks.Profile.NONE)), "go");
        awaitFinished("t1-abc");
        for (int i = 0; i < 30; i++) Files.writeString(work.resolve("file-" + i), "x\n");
        int total = 32; // with tracked.txt and NEW_FILE
        for (var statOnly : List.of(true, false)) {
            var diff = Diff.parse(sh(TaskScripts.diffWithStatBound("t1-abc", null, 100_000, statOnly, 200), ""), statOnly);
            var node = diff.structured();
            assertTrue(node.path("stat_truncated").asBoolean(false), diff.text());
            var files = node.path("repos").getElement(0).path("files").asList();
            assertTrue(files.size() > 0 && files.size() < total, diff.text());
            // Each record is whole: no path is cut short, and every file is listed or counted.
            for (var f : files) {
                var p = f.path("path").asText();
                assertTrue(p.equals("tracked.txt") || p.equals("NEW_FILE") || p.matches("file-\\d+"), p);
            }
            assertEquals(total - files.size(), node.path("files_left_out").asLong(-1), diff.text());
            assertTrue(diff.text().contains(Diff.STAT_TRUNCATED + (total - files.size()) + " more files)\n---\n"), diff.text());
            assertTrue(diff.text().contains(" (of the files listed)\n"), "a cut total says so: " + diff.text());
            assertEquals(!statOnly, diff.text().contains("+more"), "the patch is the patch's own business: " + diff.text());
        }
        var whole = Diff.parse(sh(TaskScripts.diff("t1-abc", null, 100_000, true), ""), true);
        assertFalse(whole.structured().path("stat_truncated").asBoolean(false), whole.text());
        assertEquals(total, whole.structured().path("repos").getElement(0).path("files").asList().size());
        assertTrue(TaskScripts.STAT_MAX_BYTES + McpTools.MAX_DIFF_BYTES + 64 * 1024 < Tasks.MAX_CONTROL_OUT,
                "the largest stat and patch together are read, not refused");
    }

    @Test
    void aStatusSaysWhenTheRunStartedAndLastWroteOutput() throws Exception {
        var before = java.time.Instant.now().minusSeconds(2);
        sh(TaskScripts.launch("t2-abc", 1, Tasks.COMMAND,
                TaskScripts.commandRun("t2-abc", work.toString(), Map.of(), "echo hi")), "");
        var command = awaitFinished("t2-abc");
        assertTrue(command.startedAt() != null && !command.startedAt().isBefore(before), command.toString());
        assertTrue(command.lastActivity() != null && !command.lastActivity().isBefore(command.startedAt().minusSeconds(1)),
                command.toString());
        sh(TaskScripts.launch("t1-abc", 1, Tasks.AGENT,
                TaskScripts.agentRun("t1-abc", 1, work.toString(), Tasks.Profile.NONE)), "go");
        var agent = awaitFinished("t1-abc");
        assertTrue(agent.startedAt() != null && agent.lastActivity() != null, agent.toString());
    }

    @Test
    void aPersonsClaudeOnTheConversationMakesTheTaskAttached() throws Exception {
        sh(TaskScripts.launch("t1-abc", 1, Tasks.AGENT,
                TaskScripts.agentRun("t1-abc", 1, work.toString(), Tasks.Profile.NONE)), "go");
        assertEquals("finished", awaitFinished("t1-abc").state());

        // A person resumes the session from elsewhere: argv[0] is what Claude Code's is.
        var resumed = claude(home, "bash -c 'sleep 30; :' --resume " + sessionId()).start();
        try {
            var status = awaitAttached("t1-abc");
            assertEquals(resumed.pid(), status.attachedPid());
        } finally {
            resumed.destroy();
            resumed.waitFor(5, TimeUnit.SECONDS);
        }
        // ... or works in the task's directory, where --continue would pick the session up.
        var inPlace = claude(work, "sleep 30").start();
        try {
            assertEquals(inPlace.pid(), awaitAttached("t1-abc").attachedPid());
        } finally {
            inPlace.destroy();
            inPlace.waitFor(5, TimeUnit.SECONDS);
        }
        assertEquals("finished", Tasks.parse(sh(TaskScripts.status("t1-abc", 0), "")).state());

        // A task's own Claude Code is not a person, even in the same directory.
        var pb = claude(work, "sleep 30");
        pb.environment().put(TaskScripts.TASK_ENV, "t2-abc");
        var own = pb.start();
        try {
            // Only once bash has replaced itself is there a process the probe could take for a person's
            Eventually.await("the task's own claude to run", () ->
                    Files.readString(Path.of("/proc", Long.toString(own.pid()), "cmdline")).startsWith("claude\0"));
            assertEquals("finished", Tasks.parse(sh(TaskScripts.status("t1-abc", 0), "")).state());
        } finally {
            own.destroy();
            own.waitFor(5, TimeUnit.SECONDS);
        }
    }

    /**
     * A stand-in for a Claude Code: argv[0] is what Claude Code's is. It does not inherit
     * {@link TaskScripts#TASK_ENV} from the JVM, which has it when the suite runs in a task (#1246).
     */
    private static ProcessBuilder claude(Path dir, String command) {
        var pb = new ProcessBuilder("bash", "-c", "exec -a claude " + command).directory(dir.toFile());
        pb.environment().remove(TaskScripts.TASK_ENV);
        return pb;
    }

    private Tasks.Status awaitAttached(String id) throws Exception {
        return dev.incusspawn.util.Eventually.poll("task " + id + " to attach", () -> {
            var status = Tasks.parse(sh(TaskScripts.status(id, 0), ""));
            return status.state().equals("attached") ? status : null;
        });
    }

    @Test
    void askFeedsTheTextAndTheQuestionToAOneShotModel() throws Exception {
        stub("claude", """
                printf 'ARGS %s\\n' "$*"
                input=$(cat)
                printf 'READ %s BYTES\\n' "${#input}"
                case "$input" in *'Question: which tests fail?'*'<data>'*'FooTest failed'*'</data>'*) echo QUESTION_AND_DATA_OK;; esac
                """);
        var producer = ExecScript.build("exec-1", work.toString(), Map.of(), "echo 'FooTest failed' >&2; exit 3", null);
        var answer = AskScript.parse(sh(AskScript.build(producer, true, "which tests fail?", "haiku"), ""));
        assertEquals(3, answer.exit(), "the producer's exit code");
        assertEquals("1 lines, 15 bytes", answer.summarised());
        assertTrue(answer.text().contains("QUESTION_AND_DATA_OK"), answer.text());
        assertTrue(answer.text().contains("--model haiku --tools  --no-session-persistence"), answer.text());

        var empty = AskScript.parse(sh(AskScript.build("true", false, "q", "haiku"), ""));
        assertEquals("(there was nothing to summarise)", empty.text());

        stub("claude", "echo 'API error' >&2; exit 1");
        var failed = AskScript.parse(sh(AskScript.build("echo data", false, "q", "haiku"), ""));
        assertTrue(failed.text().contains("(the summary failed, exit 1: API error"), failed.text());

        var fromStdin = AskScript.parse(sh(AskScript.build("cat", false, "q", "haiku"), "a report"));
        assertEquals("0 lines, 8 bytes", fromStdin.summarised());

        stub("claude", "exec sleep 60");
        var late = AskScript.parse(sh(AskScript.build("echo data", false, "q", "haiku", 1), ""));
        assertEquals("(the summary failed, exit 124: no answer within 1 s)", late.text());

        stub("claude", "trap '' TERM; sleep 60 & wait; sleep 60");
        var stuck = AskScript.parse(sh(AskScript.build("echo data", false, "q", "haiku", 1), ""));
        assertEquals("(the summary failed, exit 137: killed: no answer within 1 s, or out of memory)", stuck.text());
    }

    private static final String URL = "https://bob:hunter2secret@git.example/x";
    /** The end of {@link #URL} a cut inside its password leaves. */
    private static final String URL_END = "ter2secret@git.example/x";

    /** Built here, so that no secret scanner takes a fixture for a key. */
    private static final String ARMOUR = "-".repeat(5);
    private static final String KEY = " key: " + ARMOUR + "BEGIN RSA PRIVATE KEY" + ARMOUR + "\n" + ("k".repeat(64) + "\n").repeat(3)
            + ARMOUR + "END RSA PRIVATE KEY" + ARMOUR + "\nfatal\n";

    /** {@code bytes} bytes whose first ones are {@link #URL_END}, after a start that a cut to {@code bytes} drops. */
    private static String cutInsideThePassword(int bytes, String nextLines) {
        return URL + " " + "x".repeat(bytes - URL_END.length() - 1 - nextLines.length()) + nextLines;
    }

    @Test
    void anAgentsStderrCutInsideAPasswordShowsNoneOfIt() throws Exception {
        var task = Files.createDirectories(home.resolve(".isx-mcp/tasks/t40-abc"));
        Files.writeString(task.resolve("kind"), "agent\n");
        Files.writeString(task.resolve("current"), "1\n");
        Files.writeString(task.resolve("exit-1"), "1\n"); // ended by itself, so its last line is whole
        for (var log : List.of("stderr-1.log", "runner-1.log")) {
            Files.writeString(task.resolve(log), cutInsideThePassword(2000, "\nfatal: it broke\n"));
            var stderr = Tasks.parse(sh(TaskScripts.status("t40-abc", 1000), "")).stderr();
            assertEquals("fatal: it broke", stderr.toString(), log);
            Files.writeString(task.resolve(log), cutInsideThePassword(2000, "\n"));
            assertEquals(Printed.LINE_LEFT_OUT, Tasks.parse(sh(TaskScripts.status("t40-abc", 1000), "")).stderr().toString(), log);
            // A progress bar redraws itself with carriage returns alone; the cut may split a character
            Files.writeString(task.resolve(log), "é".repeat(1500) + "\r 41%\r 42%");
            assertEquals("42%", Tasks.parse(sh(TaskScripts.status("t40-abc", 1000), "")).stderr().toString(), log);
            // The cut line goes only after the scrub, which knows a private key by the header in it
            Files.writeString(task.resolve(log), cutInsideThePassword(2000, KEY));
            assertEquals("fatal", Tasks.parse(sh(TaskScripts.status("t40-abc", 1000), "")).stderr().toString(), log);
            Files.writeString(task.resolve(log), "no line end");
            assertEquals("no line end", Tasks.parse(sh(TaskScripts.status("t40-abc", 1000), "")).stderr().toString(), log);
            Files.delete(task.resolve(log));
        }
        // Each of the two loses its own cut line
        for (var log : List.of("stderr-1.log", "runner-1.log")) {
            Files.writeString(task.resolve(log), cutInsideThePassword(2000, "\n" + log + "\n"));
        }
        assertEquals("stderr-1.log\nrunner-1.log", Tasks.parse(sh(TaskScripts.status("t40-abc", 1000), "")).stderr().toString());
    }

    /** A key's lines hold no sign of what they are once its BEGIN line is cut off (#3594). */
    @Test
    void whatIsQuotedOfAKeyThatLostItsBeginLineIsNoneOfIt() throws Exception {
        var body = "b3BlbnNzaC1rZXktdjEAAAAABG5vbmUAAAAEbm9uZQAAAAAAAAABAAAAMwAAAAtzc2";
        var armour = "-".repeat(5); // apart, so that a secret scanner takes no literal here for a key
        var key = armour + "BEGIN PRIVATE KEY" + armour + "\n" + (body + "\n").repeat(45) + armour + "END PRIVATE KEY" + armour + "\n";
        var task = Files.createDirectories(home.resolve(".isx-mcp/tasks/t44-abc"));
        Files.writeString(task.resolve("kind"), "agent\n");
        Files.writeString(task.resolve("current"), "1\n");
        Files.writeString(task.resolve("exit-1"), "1\n"); // ended by itself, so its last line is whole
        Files.writeString(task.resolve("stderr-1.log"), key + "agent said\n");
        Files.writeString(task.resolve("runner-1.log"), key + "runner said\n");
        assertEquals("<isx:redacted:private-key>\nagent said\n<isx:redacted:private-key>\nrunner said",
                Tasks.parse(sh(TaskScripts.status("t44-abc", 1000), "")).stderr().toString());

        Files.writeString(task.resolve("stderr-1.log"), "x".repeat(3000));
        Files.writeString(task.resolve("runner-1.log"), "runner said");
        assertEquals(Printed.LINE_LEFT_OUT + "\nrunner said", Tasks.parse(sh(TaskScripts.status("t44-abc", 1000), "")).stderr().toString());

        Files.writeString(home.resolve("claude-stderr"), key + "API error\n");
        stub("claude", "cat \"$HOME/claude-stderr\" >&2; exit 1");
        assertEquals("(the summary failed, exit 1, its stderr ends: <isx:redacted:private-key>\nAPI error)",
                AskScript.parse(sh(AskScript.build("echo data", false, "q", "haiku"), "")).text());
    }

    @Test
    void aCommandsOutputCutInsideAPasswordIsShownWithoutTheLineAndHandedOnAsPrinted() throws Exception {
        var task = Files.createDirectories(home.resolve(".isx-mcp/tasks/t41-abc"));
        Files.writeString(task.resolve("kind"), "command\n");
        Files.writeString(task.resolve("current"), "1\n");
        for (var file : List.of("stdout", "stderr")) Files.writeString(task.resolve(file), cutInsideThePassword(1000, "\nlast line"));
        var running = Tasks.parse(sh(TaskScripts.status("t41-abc", 1000), ""));
        for (var text : List.of(running.output(), running.stderr())) {
            assertEquals(Printed.LINE_LEFT_OUT, text.toString(), "with no exit recorded its last line may be cut too (#3597)");
        }
        Files.writeString(task.resolve("exit-1"), "0\n");
        var status = Tasks.parse(sh(TaskScripts.status("t41-abc", 1000), ""));
        for (var text : List.of(status.output(), status.stderr())) {
            assertEquals("last line", text.toString());
            assertEquals(1000, text.forParsing().length());
            assertTrue(text.forParsing().startsWith(URL_END), "task_result gives what was printed");
        }
        var whole = Tasks.parse(sh(TaskScripts.status("t41-abc", 5000), ""));
        assertTrue(whole.output().toString().startsWith("https://bob:<isx:redacted:url-credentials>@git.example/x"));
    }

    @Test
    void whyAnAskFailedCutInsideAPasswordShowsNoneOfIt() throws Exception {
        Files.writeString(home.resolve("claude-stderr"), cutInsideThePassword(2000, "\nAPI error\n"));
        stub("claude", "cat \"$HOME/claude-stderr\" >&2; exit 1");
        assertEquals("(the summary failed, exit 1, its stderr ends: API error)",
                AskScript.parse(sh(AskScript.build("echo data", false, "q", "haiku"), "")).text());
        Files.writeString(home.resolve("claude-stderr"), cutInsideThePassword(2000, KEY));
        assertEquals("(the summary failed, exit 1, its stderr ends: fatal)",
                AskScript.parse(sh(AskScript.build("echo data", false, "q", "haiku"), "")).text());
    }

    @Test
    void aRunnersErrorCutInsideAPasswordShowsNoneOfIt() throws Exception {
        var message = "x".repeat(1970) + " " + URL + " refused";
        var shown = "x".repeat(1970) + "... (cut)";
        codexStub("console.log(JSON.stringify({type:'thread.started', thread_id:'codex-session-123'}));"
                + "console.log(JSON.stringify({type:'turn.failed',error:{message:'" + message + "'}}));");
        launchCodex("t42-codex", 1, "fail");
        assertEquals(shown, CodexEvents.summarize(awaitFinished("t42-codex").output().forParsing(), 0).resultText());
        codexStub("console.log(JSON.stringify({type:'thread.started', thread_id:'codex-session-123'}));"
                + "console.log(JSON.stringify({type:'turn.failed',error:{message:'status 400: ' + 'j'.repeat(3000)}}));");
        launchCodex("t44-codex", 1, "fail");
        assertEquals("status 400: ... (cut; a long word was left out)",
                CodexEvents.summarize(awaitFinished("t44-codex").output().forParsing(), 0).resultText());
        // Pi's stderr goes through its runner, which keeps the start of a line past its limit
        piStub("console.error('fatal: ' + 'y'.repeat(35) + ' " + URL + " ' + 'z'.repeat(2 * 1024 * 1024));"
                + "say('', {stopReason: 'error', errorMessage: '" + message + "'}); emit({type: 'agent_settled', aborted: false});");
        launchPi("t43-pi", 1, "fail");
        var pi = awaitFinished("t43-pi");
        assertEquals(shown, PiEvents.summarize(pi.output().forParsing(), 0).resultText());
        assertEquals("fatal: " + "y".repeat(35) + "... (cut)", pi.stderr().scrubbed().lastFilledLine().text());
        // The key goes on after the line past the limit, and is known by the header in what is kept of it
        piStub("console.error('" + ARMOUR + "BEGIN PRIVATE KEY" + ARMOUR + "' + 'k'.repeat(2 * 1024 * 1024) + '\\n' + 'm'.repeat(20) + '\\n"
                + ARMOUR + "END PRIVATE KEY" + ARMOUR + "');"
                + "say('', {stopReason: 'error', errorMessage: 'refused'}); emit({type: 'agent_settled', aborted: false});");
        launchPi("t45-pi", 1, "fail");
        var key = awaitFinished("t45-pi").stderr().toString();
        assertFalse(key.contains("mmm"), key);
    }

    @Test
    void askWithoutClaudeSaysSo() throws Exception {
        Files.delete(bin.resolve("claude"));
        var script = "PATH=" + bin + ":/usr/bin:/bin; " + AskScript.build("echo data", false, "q", "haiku");
        assertTrue(AskScript.parse(sh(script, "")).text().contains("no Claude Code in this instance"));
    }

    @Test
    void cancellingReachesProcessesThatLeftTheUnit() throws Exception {
        // As PAM does to su - in a real unit: the run is no longer where stopping the unit reaches.
        sh(TaskScripts.launch("t11-abc", 1, Tasks.COMMAND, TaskScripts.commandRun("t11-abc", work.toString(), Map.of(),
                "setsid sleep 300 & echo $! > \"$HOME/escaped\"; wait")), "");
        var escaped = Path.of(home.toString(), "escaped");
        dev.incusspawn.util.Eventually.await("the task to start",
                () -> Files.exists(escaped) && !Files.readString(escaped).isBlank());
        var pid = Long.parseLong(Files.readString(escaped).strip());
        assertTrue(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
        sh(TaskScripts.cancel("t11-abc"), "");
        dev.incusspawn.util.Eventually.await("the escaped process to die with the cancel",
                () -> !ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false));
    }

    @Test
    void aRunThatFailsToStartLeavesThePreviousOneCurrent() throws Exception {
        sh(TaskScripts.launch("t12-abc", 1, Tasks.AGENT,
                TaskScripts.agentRun("t12-abc", 1, work.toString(), Tasks.Profile.NONE)), "go");
        assertEquals("finished", awaitFinished("t12-abc").state());
        stub("systemd-run", "exit 1");
        var pb = new ProcessBuilder("bash", "-c", here(TaskScripts.launch("t12-abc", 2, Tasks.AGENT,
                TaskScripts.agentRun("t12-abc", 2, work.toString(), Tasks.Profile.NONE))))
                .directory(home.toFile());
        pb.environment().put("HOME", home.toString());
        pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        var p = pb.start();
        p.getOutputStream().close();
        assertTrue(p.waitFor(30, TimeUnit.SECONDS));
        assertTrue(p.exitValue() != 0, "the launch reports the failure");
        var status = Tasks.parse(sh(TaskScripts.status("t12-abc", 65536), ""));
        assertEquals(1, status.run());
        assertEquals("finished", status.state(), "the first run's result is still there");
        assertTrue(StreamJsonEvents.summarize(status.output().forParsing(), 0).finished());
    }

    /** A task whose current run is {@code run}, as launch leaves it, with a unit running while {@code running}. */
    private void recordedTask(String dirName, String kind, boolean running) throws Exception {
        var d = Files.createDirectories(home.resolve(".isx-mcp/tasks/" + dirName));
        Files.writeString(d.resolve("kind"), kind + "\n");
        Files.writeString(d.resolve("current"), "1\n");
        if (running) sh(TaskScripts.launch(dirName, 2, kind, "sleep 300"), "");
        Files.writeString(d.resolve("current"), running ? "2\n" : "1\n");
        if (!running) Files.writeString(d.resolve("exit-1"), "0\n");
    }

    @Test
    void theSweepSeesADelegateThatHasNotFinished() throws Exception {
        recordedTask("t11-abc", Tasks.AGENT, true);
        recordedTask("t12-abc", Tasks.AGENT, false);
        recordedTask("t14-abc", Tasks.COMMAND, true); // a dev server never finishes: not a reason to keep it
        assertEquals("task t11-abc running\n", sh(TaskScripts.unfinished(), ""));
        Files.createDirectories(home.resolve(".isx-mcp/tasks/a b*"));
        Files.writeString(home.resolve(".isx-mcp/tasks/a b*/kind"), "agent\n");
        Files.writeString(home.resolve(".isx-mcp/tasks/a b*/current"), "1\n"); // unfinished, but no task id
        stub("systemctl", "exit 1"); // systemd cannot be asked: that is not "finished"
        assertEquals("task t11-abc unknown\n", sh(TaskScripts.unfinished(), ""), "only task ids are asked about");
        for (var id : java.util.List.of("t11-abc", "t14-abc")) {
            var pid = Files.readString(home.resolve("units/isx-task-" + id + "-2")).strip();
            sh("kill -TERM -- -" + pid, "");
        }
        assertEquals("", sh(whereNoTaskRan(TaskScripts.unfinished()), ""), "no tasks");
    }

    @Test
    void theSweepSeesHowLongAgoADelegateLastWroteAnything() throws Exception {
        assertEquals("", sh(whereNoTaskRan(TaskScripts.agentIdle()), ""),
                "nothing to report before a run has written anything, and no failure");
        recordedTask("t21-abc", Tasks.AGENT, false);
        recordedTask("t22-abc", Tasks.COMMAND, false); // a command's output is not a delegate's progress
        var twoHoursAgo = java.nio.file.attribute.FileTime.from(java.time.Instant.now().minus(Duration.ofHours(2)));
        try (var files = Files.list(home.resolve(".isx-mcp/tasks/t21-abc"))) {
            for (var f : files.toList()) Files.setLastModifiedTime(f, twoHoursAgo);
        }
        Files.writeString(home.resolve(".isx-mcp/tasks/t22-abc/stdout"), "fresh\n");
        var idle = TaskScripts.agentIdle(sh(TaskScripts.agentIdle(), "").lines().toList());
        assertTrue(idle != null && idle >= 7200 && idle < 7300, "idle " + idle);

        Files.writeString(home.resolve(".isx-mcp/tasks/t21-abc/events-1.jsonl"), "{}\n");
        idle = TaskScripts.agentIdle(sh(TaskScripts.agentIdle() + "; " + TaskScripts.unfinished(), "").lines().toList());
        assertTrue(idle != null && idle < 60, "the newest file counts: " + idle);
        assertEquals(null, TaskScripts.agentIdle(List.of("task t1-abc running", "idle soon")), "only a number is read");
    }

    @Test
    @org.junit.jupiter.api.Timeout(20)
    void aFifoInPlaceOfATaskFileHoldsNoProbe() throws Exception {
        // Anyone in the instance can put a FIFO there; a read of it would wait for a writer.
        recordedTask("t11-abc", Tasks.AGENT, true);
        var current = Files.createDirectories(home.resolve(".isx-mcp/tasks/t18-abc"));
        Files.writeString(current.resolve("kind"), "command\n");
        sh("mkfifo " + current.resolve("current"), "");
        var kind = Files.createDirectories(home.resolve(".isx-mcp/tasks/t19-abc"));
        Files.writeString(kind.resolve("current"), "1\n");
        sh("mkfifo " + kind.resolve("kind"), "");
        long start = System.nanoTime();
        assertEquals("task t11-abc running\n", sh(TaskScripts.busy(), ""));
        assertEquals("task t11-abc running\n", sh(TaskScripts.unfinished(), ""));
        // The watch poller reads more of a finished task: its kind, and an agent's session and cwd.
        var finishedKind = Files.createDirectories(home.resolve(".isx-mcp/tasks/t21-abc"));
        Files.writeString(finishedKind.resolve("current"), "1\n");
        Files.writeString(finishedKind.resolve("exit-1"), "0\n");
        sh("mkfifo " + finishedKind.resolve("kind"), "");
        var agent = Files.createDirectories(home.resolve(".isx-mcp/tasks/t22-abc"));
        Files.writeString(agent.resolve("current"), "1\n");
        Files.writeString(agent.resolve("exit-1"), "0\n");
        Files.writeString(agent.resolve("kind"), "agent\n");
        sh("mkfifo " + agent.resolve("session_id") + " " + agent.resolve("cwd"), "");
        var watched = sh(TaskScripts.watch(java.util.List.of("t18-abc", "t19-abc", "t21-abc", "t22-abc")), "");
        assertTrue(watched.startsWith("task t18-abc 0 lost\ntask t19-abc 1 lost\ntask t21-abc 1 finished 0\n"
                + "task t22-abc 1 finished 0\nsid t22-abc \ncwd t22-abc \n"), watched);
        assertTrue(System.nanoTime() - start < 10_000_000_000L, "no probe waited on a FIFO");
        var pid = Files.readString(home.resolve("units/isx-task-t11-abc-2")).strip();
        sh("kill -TERM -- -" + pid, "");
    }

    @Test
    @Timeout(30)
    void aFifoInPlaceOfATaskFileHoldsNeitherAdoptionNorStatus() throws Exception {
        // adopt_instance lists the tasks another session left; task_status reads one. Either reads
        // files anyone in the instance can replace with a FIFO, which would wait for a writer.
        var current = Files.createDirectories(home.resolve(".isx-mcp/tasks/t31-abc"));
        Files.writeString(current.resolve("kind"), "agent\n");
        sh("mkfifo " + current.resolve("current"), "");
        var agent = Files.createDirectories(home.resolve(".isx-mcp/tasks/t32-abc"));
        Files.writeString(agent.resolve("kind"), "agent\n");
        Files.writeString(agent.resolve("current"), "1\n");
        Files.writeString(agent.resolve("exit-1"), "0\n");
        for (var f : List.of("cwd", "model", "key", "session_id", "events-1.jsonl", "stderr-1.log")) {
            sh("mkfifo " + agent.resolve(f), "");
        }
        var command = Files.createDirectories(home.resolve(".isx-mcp/tasks/t33-abc"));
        Files.writeString(command.resolve("kind"), "command\n");
        Files.writeString(command.resolve("current"), "1\n");
        Files.writeString(command.resolve("exit-1"), "0\n");
        sh("mkfifo " + command.resolve("stdout") + " " + command.resolve("stderr"), "");

        assertEquals("t32-abc agent 1 done - - - \nt33-abc command 1 done - - - \n", sh(TaskScripts.list(), "", 5));
        var status = Tasks.parse(sh(TaskScripts.status("t32-abc", 1000), "", 5));
        assertEquals("finished", status.state());
        assertEquals(0, status.exit());
        assertEquals("finished", Tasks.parse(sh(TaskScripts.status("t33-abc", 1000), "", 5)).state());
        assertEquals("lost", Tasks.parse(sh(TaskScripts.status("t31-abc", 1000), "", 5)).state());
        assertEquals("--- stdout\n\n--- stderr\n", sh(TaskScripts.output("t33-abc"), "", 5));
    }

    /**
     * A {@code [} that, having found the task file {@code $SWAP} to be a regular (or non-empty) file, puts a FIFO
     * in its place: the race of #1080 (something in the instance swapping the two between check
     * and open), made to happen every time.
     */
    private static final String SWAP_AFTER_CHECK = """
            [() {
              builtin [ "$@"; local r=$?
              if builtin [ $r = 0 ] && { builtin [ "$1" = -f ] || builtin [ "$1" = -s ]; } && builtin [ "$2" = "$SWAP" ]; then
                rm -f -- "$2"; mkfifo -- "$2"
              fi
              return $r
            }
            """;

    @Test
    @Timeout(120)
    void aFifoSwappedInAfterTheCheckHoldsNoRead() throws Exception {
        var reads = List.of(TaskScripts.list(), TaskScripts.status("t32-abc", 1000), TaskScripts.status("t33-abc", 1000),
                TaskScripts.status("t34-abc", 1000), TaskScripts.output("t33-abc"),
                TaskScripts.watch(List.of("t32-abc", "t33-abc", "t34-abc")), TaskScripts.busy(), TaskScripts.unfinished(),
                TaskScripts.agentIdle());
        var files = swappableTaskFiles();
        for (var script : reads) {
            for (var file : files) {
                swappableTaskFiles();
                sh("SWAP=" + file + "\n" + SWAP_AFTER_CHECK + script, "", 5);
            }
        }
        // The kill sweep waits between TERM and KILL: cancel reads one file, its current run.
        swappableTaskFiles();
        sh("SWAP=" + home.resolve(".isx-mcp/tasks/t33-abc/current") + "\n" + SWAP_AFTER_CHECK + TaskScripts.cancel("t33-abc"), "", 10);
    }

    @Test
    @Timeout(60)
    void aFifoInTheTaskDirOrTheRepositoryHoldsNoDiff() throws Exception {
        sh(TaskScripts.launch("t51-abc", 1, Tasks.AGENT,
                TaskScripts.agentRun("t51-abc", 1, work.toString(), Tasks.Profile.NONE)), "go");
        awaitFinished("t51-abc");
        var base = home.resolve(".isx-mcp/tasks/t51-abc/base.txt");
        var recorded = Files.readString(base);
        for (var script : List.of(TaskScripts.diff("t51-abc", null, 100_000), TaskScripts.diff("t51-abc", null, 100_000, true),
                TaskScripts.diffForReading("t51-abc", null))) {
            // Exported: the diff runs in a bash of its own, under timeout.
            sh("export SWAP=" + base + "\n" + SWAP_AFTER_CHECK + "export -f [\n" + script, "", 5);
            Files.delete(base);
            Files.writeString(base, recorded);
        }

        // The diff starts from a copy of the repository's index.
        var index = work.resolve(".git/index");
        Files.move(index, work.resolve(".git/index.kept"));
        sh("mkfifo " + index, "");
        assertTrue(sh(TaskScripts.diff("t51-abc", null, 100_000), "", 5).contains("NEW_FILE"), "a diff all the same");
        Files.delete(index);
        Files.move(work.resolve(".git/index.kept"), index);

        // Whatever git itself opens is the repository's: no script can check it, so the diff is bounded.
        var head = work.resolve(".git/HEAD");
        Files.delete(head);
        sh("mkfifo " + head, "");
        var pb = new ProcessBuilder("bash", "-c", here(TaskScripts.diff("t51-abc", null, 100_000, false, 1))).directory(home.toFile());
        pb.environment().put("HOME", home.toString());
        var p = pb.start();
        try {
            assertTrue(p.waitFor(20, TimeUnit.SECONDS), "the diff waited on a FIFO");
            assertTrue(p.exitValue() != 0, "a diff that did not finish is no diff");
            assertTrue(new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8).contains("did not finish within 1 s"));
        } finally {
            p.descendants().forEach(ProcessHandle::destroyForcibly);
            p.destroyForcibly();
        }
    }

    /** A finished agent, a finished command and an agent being cancelled, from scratch; every file of theirs. */
    private List<Path> swappableTaskFiles() throws Exception {
        var agent = finishedTaskFiles("t32-abc", Tasks.AGENT);
        for (var f : List.of("cwd", "model", "key", "session_id", "events-1.jsonl", "stderr-1.log")) {
            Files.writeString(agent.resolve(f), "x\n");
        }
        var command = finishedTaskFiles("t33-abc", Tasks.COMMAND);
        Files.writeString(command.resolve("stdout"), "out\n");
        Files.writeString(command.resolve("stderr"), "err\n");
        // No exit yet and no unit: a state read reads its stamp.
        var cancelling = finishedTaskFiles("t34-abc", Tasks.AGENT);
        Files.delete(cancelling.resolve("exit-1"));
        Files.writeString(cancelling.resolve("cancelling-1"), System.currentTimeMillis() / 1000 + "\n");
        try (var all = Files.walk(home.resolve(".isx-mcp/tasks"))) {
            return all.filter(Files::isRegularFile).sorted().toList();
        }
    }

    /** A finished run 1 of task {@code id} ({@link #recordedTask}), recreated from scratch. */
    private Path finishedTaskFiles(String id, String kind) throws Exception {
        var d = home.resolve(".isx-mcp/tasks/" + id);
        if (Files.exists(d)) {
            try (var files = Files.list(d)) {
                for (var f : files.toList()) Files.delete(f);
            }
        }
        recordedTask(id, kind, false);
        return d;
    }

    @Test
    @Timeout(60)
    void aFifoWhereATaskFileIsWrittenHoldsNeitherCancelNorTheNextRun() throws Exception {
        // Opening a FIFO for writing waits for a reader: cancel_task and send_message write task files.
        var d = home.resolve(".isx-mcp/tasks/t41-abc");
        sh(TaskScripts.launch("t41-abc", 1, Tasks.COMMAND, TaskScripts.commandRun("t41-abc", work.toString(), Map.of(), "sleep 300")), "");
        // exit-1.tmp: where the exit record used to be written aside.
        sh("mkfifo " + d.resolve("cancelling-1") + " " + d.resolve("exit-1.tmp"), "");
        sh(TaskScripts.cancel("t41-abc"), "", 15);
        assertEquals(143, awaitFinished("t41-abc").exit());

        for (var f : List.of("prompt-2.md", "run-2.sh", "kind", "current")) {
            Files.deleteIfExists(d.resolve(f));
            sh("mkfifo " + d.resolve(f), "");
        }
        sh(TaskScripts.launch("t41-abc", 2, Tasks.COMMAND, "true"), "the next prompt", 5);
        assertEquals("the next prompt", Files.readString(d.resolve("prompt-2.md")), "the FIFO is replaced, never written through");
        assertEquals("true", Files.readString(d.resolve("run-2.sh")));
        assertEquals("2\n", Files.readString(d.resolve("current")));
        assertEquals("command\n", Files.readString(d.resolve("kind")));
        // A directory in its place is not written into, which would leave run 2 current unseen.
        Files.createDirectories(d.resolve("prompt-3.md"));
        assertThrows(AssertionError.class, () -> sh(TaskScripts.launch("t41-abc", 3, Tasks.COMMAND, "true"), "", 5));
        assertEquals("2\n", Files.readString(d.resolve("current")));
    }

    @Test
    void taskIdsAreReadFromTheTaskLinesAloneAndEachOnce() {
        // The output is the guest's: anything its profile prints must neither count nor fail the read.
        var lines = java.util.stream.Stream.of("task t1-a running", "task ", "task  x", "tasks t2-a running",
                "welcome!", "task t1-a unknown", "task t3-a unknown");
        assertEquals(java.util.Set.of("t1-a", "t3-a"), TaskScripts.taskIds(lines));
    }

    @Test
    void theUsersTaskCountSeesEveryRunThatHasNotFinished() throws Exception {
        recordedTask("t11-abc", Tasks.AGENT, true);
        recordedTask("t12-abc", Tasks.AGENT, false);
        recordedTask("t14-abc", Tasks.COMMAND, true); // a dev server uses the machine as much as an agent
        recordedTask("t16-abc", Tasks.COMMAND, false);
        assertEquals("task t11-abc running\ntask t14-abc running\n", sh(TaskScripts.busy(), ""));
        Files.createDirectories(home.resolve(".isx-mcp/tasks/a b*"));
        Files.writeString(home.resolve(".isx-mcp/tasks/a b*/kind"), "command\n");
        Files.writeString(home.resolve(".isx-mcp/tasks/a b*/current"), "1\n"); // unfinished, but no task id
        Files.createDirectories(home.resolve(".isx-mcp/tasks/t17-abc")); // no kind: not a task isx started
        Files.writeString(home.resolve(".isx-mcp/tasks/t17-abc/current"), "1\n");
        stub("systemctl", "exit 1"); // systemd cannot be asked: counted, as this session keeps such a slot
        assertEquals("task t11-abc unknown\ntask t14-abc unknown\n", sh(TaskScripts.busy(), ""),
                "only task ids with a kind are counted");
        for (var id : java.util.List.of("t11-abc", "t14-abc")) {
            var pid = Files.readString(home.resolve("units/isx-task-" + id + "-2")).strip();
            sh("kill -TERM -- -" + pid, "");
        }
        assertEquals("", sh(whereNoTaskRan(TaskScripts.busy()), ""), "no tasks");
    }

    @Test
    void clearingRemovesEveryTaskAndNothingElse() throws Exception {
        recordedTask("t11-abc", Tasks.AGENT, false);
        recordedTask("t12-abc", Tasks.COMMAND, false);
        var odd = Files.createDirectories(home.resolve(".isx-mcp/tasks/a b*"));
        var notes = Files.writeString(home.resolve(".isx-mcp/tasks/notes"), "kept\n");
        sh(TaskScripts.clear(), "");
        assertEquals("", sh(TaskScripts.list(), ""), "a fork finds no task to adopt");
        assertTrue(Files.isDirectory(odd) && Files.exists(notes), "only task ids are removed");
        sh(whereNoTaskRan(TaskScripts.clear()), ""); // no tasks dir at all
    }

    @Test
    void clearingFailsWhenATaskCannotBeRemoved() throws Exception {
        assumeTrue(!"root".equals(System.getProperty("user.name")), "root removes anything");
        recordedTask("t15-abc", Tasks.AGENT, false);
        var tasks = home.resolve(".isx-mcp/tasks/t15-abc");
        tasks.toFile().setWritable(false); // a directory whose entries cannot be removed
        try {
            var p = new ProcessBuilder("bash", "-c", here(TaskScripts.clear())).directory(home.toFile());
            p.environment().put("HOME", home.toString());
            var proc = p.start();
            assertTrue(proc.waitFor(10, TimeUnit.SECONDS));
            assertEquals(1, proc.exitValue(), "a fork that keeps its source's task must not pass as cleared");
        } finally {
            tasks.toFile().setWritable(true);
        }
    }

    @Test
    void anExitCodeIsNeverSeenHalfWritten() throws Exception {
        // Whether a run finished is whether its exit file exists: each is written aside, then renamed.
        var scripts = java.util.List.of(
                TaskScripts.commandRun("t13-abc", work.toString(), Map.of(), "true"),
                TaskScripts.agentRun("t13-abc", 1, work.toString(), Tasks.Profile.NONE),
                TaskScripts.agentRun("t13-abc", 2, work.toString(), Tasks.Profile.NONE),
                TaskScripts.cancel("t13-abc"));
        var direct = java.util.regex.Pattern.compile(">\\s*\"\\$D/exit-[^\".]*\"");
        for (var script : scripts) {
            assertFalse(direct.matcher(script).find(), "an exit file written in place:\n" + script);
        }
        sh(TaskScripts.launch("t13-abc", 1, Tasks.COMMAND, scripts.get(0)), "");
        assertEquals(0, awaitFinished("t13-abc").exit());
        try (var files = Files.list(home.resolve(".isx-mcp/tasks/t13-abc"))) {
            assertTrue(files.noneMatch(f -> f.getFileName().toString().startsWith(".tmp.")), "nothing left aside");
        }
    }

    @Test
    @Timeout(30)
    void anExitRecordThatCouldNotBeWrittenIsNeverPutInPlace() throws Exception {
        // A full disk, say: the record is written aside, and an empty one must not become the exit.
        sh(TaskScripts.launch("t61-abc", 1, Tasks.COMMAND, TaskScripts.commandRun("t61-abc", work.toString(), Map.of(), "sleep 300")), "");
        var pb = new ProcessBuilder("bash", "-c", here("echo() { return 1; }\n" + TaskScripts.cancel("t61-abc"))).directory(home.toFile());
        pb.environment().put("HOME", home.toString());
        pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        var p = pb.start();
        assertTrue(p.waitFor(20, TimeUnit.SECONDS));
        var d = home.resolve(".isx-mcp/tasks/t61-abc");
        assertFalse(Files.exists(d.resolve("exit-1")), "no exit was recorded, so none is in place");
        assertTrue(p.exitValue() != 0, "and the cancel says it failed");
        try (var files = Files.list(d)) {
            assertTrue(files.noneMatch(f -> f.getFileName().toString().startsWith(".tmp.")), "nothing left aside");
        }
    }

    @Test
    void cancelIgnoresNonNumericCurrentAndQuotesSystemctlStopUnit() throws Exception {
        var id = "t62-abc";
        var script = TaskScripts.cancel(id);
        assertTrue(script.contains("sudo -n systemctl stop \"" + TaskScripts.unit(id, "$n") + "\""),
                "systemctl stop unit must be double-quoted: " + script);

        var stopLog = home.resolve("systemctl-stop.log");
        stub("systemctl", """
                printf '%s\\n' "$*" >> "$HOME/systemctl-stop.log"
                """);

        var d = Files.createDirectories(home.resolve(".isx-mcp/tasks/" + id));
        // Space-separated unit injection attempt in guest-writable current file.
        Files.writeString(d.resolve("current"), "1 sshd.service\n");
        // The task's processes are still swept, whatever current says.
        var pb = new ProcessBuilder("sleep", "30");
        pb.environment().put(TaskScripts.TASK_ENV, marker(id));
        var running = pb.start();
        try {
            sh(script, "");
            assertTrue(running.waitFor(5, TimeUnit.SECONDS), "the task's process is killed despite a tampered current");
        } finally {
            running.destroyForcibly();
        }
        assertEquals("stop " + TaskScripts.unit(id, "*") + "\n", Files.readString(stopLog),
                "a tampered current stops every unit of the task, and nothing it names");
        assertFalse(Files.exists(d.resolve("exit-1 sshd.service")), "tampered current must not write an exit file");
    }

    @Test
    void aRunThatIsNotANumberReadsAsNoRun() throws Exception {
        var d = Files.createDirectories(home.resolve(".isx-mcp/tasks/t63-abc"));
        Files.writeString(d.resolve("kind"), Tasks.AGENT + "\n");
        Files.writeString(d.resolve("current"), "1 finished 0\n");
        assertEquals("", sh(TaskScripts.list(), ""), "no run is listed, so no field is shifted");
        assertEquals("task t63-abc 0 lost\n", sh(TaskScripts.watch(List.of("t63-abc")), ""));
    }

    @Test
    void stdoutAndStderrContainingStderrSentinelArePreserved() throws Exception {
        var id = "t64-abc";
        sh(TaskScripts.launch(id, 1, Tasks.COMMAND, TaskScripts.commandRun(id, work.toString(), Map.of(),
                "printf 'out1\\n---stderr\\nout2\\n'; printf 'err1\\n---stderr\\nerr2\\n' >&2")), "");
        var status = awaitFinished(id);
        assertEquals(0, status.exit());
        assertEquals("out1\n---stderr\nout2", status.output().forParsing());
        assertEquals("err1\n---stderr\nerr2\n", status.stderr().forParsing());
    }

    @Test
    void aTaskStartedUnderAKeyListsItForAnAdoptingSession() throws Exception {
        sh(TaskScripts.launch("t1-abc", 1, Tasks.COMMAND,
                TaskScripts.commandRun("t1-abc", work.toString(), Map.of(), "true"), "issue-1011:impl.v2_x"), "");
        awaitFinished("t1-abc");
        var physical = work.toRealPath().toString();
        assertTrue(sh(TaskScripts.list(), "").contains("t1-abc command 1 done - - =issue-1011:impl.v2_x " + physical + "\n"));
        // A later run does not write it again; the first one's stays.
        sh(TaskScripts.launch("t1-abc", 2, Tasks.COMMAND, "true", "other"), "");
        assertEquals("issue-1011:impl.v2_x", Files.readString(home.resolve(".isx-mcp/tasks/t1-abc/key")));
        assertThrows(ToolError.class, () -> TaskScripts.launch("t2-abc", 1, Tasks.COMMAND, "true", "a'b"),
                "nothing that is not a key reaches the script");
    }

    @Test
    void aKeyFileAnyoneInTheInstanceWroteIsReadAsOneField() throws Exception {
        recordedTask("t1-abc", Tasks.AGENT, false);
        var planted = "a key\nwith  spaces $(touch pwned)" + "x".repeat(100);
        Files.writeString(home.resolve(".isx-mcp/tasks/t1-abc/key"), planted);
        Files.writeString(home.resolve(".isx-mcp/tasks/t1-abc/effort"), "hi gh\n" + "x".repeat(100));
        recordedTask("t2-abc", Tasks.AGENT, false);
        var fifo = home.resolve(".isx-mcp/tasks/t2-abc/key");
        new ProcessBuilder("mkfifo", fifo.toString()).start().waitFor();
        var pb = new ProcessBuilder("bash", "-c", here(TaskScripts.list())).directory(home.toFile());
        pb.environment().put("HOME", home.toString());
        var p = pb.start();
        assertTrue(p.waitFor(10, TimeUnit.SECONDS), "a FIFO in place of the key holds nothing up");
        var lines = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).lines().toList();
        assertFalse(Files.exists(home.resolve("pwned")));
        var hostile = lines.stream().filter(l -> l.startsWith("t1-abc ")).findFirst().orElseThrow();
        var fields = hostile.split(" ", 8);
        assertEquals(8, fields.length, hostile);
        assertEquals("high" + "x".repeat(26), fields[5], "the effort: at most 32 bytes, no space or newline");
        assertEquals("=" + planted.substring(0, 64).replaceAll("[ \n]", ""), fields[6], "at most 64 bytes, no space or newline");
        assertNull(McpSession.keyOf(fields[6].substring(1)), "and not a key");
        assertTrue(lines.stream().anyMatch(l -> l.startsWith("t2-abc agent 1 done - - - ")), lines.toString());
    }

    /** Codex ships as a Node script, so its stand-ins are too; a box without Node skips them (#1363). */
    private static void assumeNode() {
        var path = System.getenv("PATH");
        assumeTrue(path != null && Arrays.stream(path.split(File.pathSeparator)).map(dir -> Path.of(dir, "node"))
                .anyMatch(node -> Files.isRegularFile(node) && Files.isExecutable(node)), "node is not on PATH");
    }

    private void codexStub(String events) throws Exception {
        assumeNode();
        var script = home.resolve("codex-stub.cjs");
        Files.writeString(script, """
                const fs = require('node:fs');
                const args = process.argv.slice(2);
                fs.writeFileSync(process.env.HOME + '/codex-args', JSON.stringify(args));
                const prompt = fs.readFileSync(0, 'utf8');
                fs.writeFileSync(process.env.HOME + '/codex-prompt', prompt);
                const report = args[args.indexOf('--output-last-message') + 1];
                """ + events);
        stub("codex", "exec node " + ExecScript.quote(script.toString()) + " \"$@\"");
    }

    private void launchCodex(String id, int run, String prompt) throws Exception {
        sh(TaskScripts.launch(id, run, Tasks.AGENT,
                TaskScripts.agentRun(id, run, work.toString(), Tasks.Profile.NONE, DelegateAgent.CODEX),
                null, DelegateAgent.CODEX), prompt);
    }

    @Test
    void codexRunsAndResumesTheExactConversationWithPromptsOnStdin() throws Exception {
        codexStub("""
                console.log(JSON.stringify({type:'thread.started', thread_id:'codex-session-123'}));
                fs.writeFileSync(report, 'The report: ' + prompt);
                console.log(JSON.stringify({type:'turn.completed', usage:{input_tokens:10, output_tokens:3}}));
                """);
        launchCodex("t1-codex", 1, "fix 'quotes'; $(touch SHOULD_NOT_EXIST) — safely");
        var first = awaitFinished("t1-codex");
        assertEquals(0, first.exit(), first.stderr().toString());
        assertEquals("codex-session-123", first.sessionId());
        assertFalse(Files.exists(work.resolve("SHOULD_NOT_EXIST")));
        assertTrue(Files.readString(home.resolve("codex-prompt")).contains("You are a delegate"));
        assertTrue(sh(TaskScripts.list(), "").contains("identity t1-codex 1 codex"));
        // Recover from the durable opening event if publishing its separate ID was interrupted.
        Files.delete(home.resolve(".isx-mcp/tasks/t1-codex/session_id"));
        launchCodex("t1-codex", 2, "follow up with $HOME and `literal`");
        var resumed = awaitFinished("t1-codex");
        assertEquals(0, resumed.exit(), resumed.stderr().toString());
        var argv = io.hyperfoil.tools.jjq.value.JqValues.parseStrict(Files.readString(home.resolve("codex-args")));
        assertEquals("resume", argv.getElement(1).asText());
        assertEquals("codex-session-123", argv.getElement(argv.size() - 2).asText());
        assertEquals("-", argv.getElement(argv.size() - 1).asText());
        assertEquals("follow up with $HOME and `literal`", Files.readString(home.resolve("codex-prompt")));
        assertTrue(CodexEvents.summarize(resumed.output().forParsing(), 8).finished());
    }

    @Test
    void codexKeepsLargeReportsOutsideTheEventTailAndReplacesHostileTargets() throws Exception {
        codexStub("""
                console.log(JSON.stringify({type:'thread.started', thread_id:'codex-session-123'}));
                console.log(JSON.stringify({type:'future.event',data:'x'.repeat(2 * 1024 * 1024)}));
                console.log(JSON.stringify({type:'item.completed', item:{type:'agent_message',text:'a'.repeat(300000)}}));
                fs.writeFileSync(report, 'a'.repeat(300000));
                console.log(JSON.stringify({type:'turn.completed'}));
                """);
        var d = Files.createDirectories(home.resolve(".isx-mcp/tasks/t2-codex"));
        for (var file : List.of("session_id", "runner-1.log", "stderr-1.log"))
            sh("mkfifo " + ExecScript.quote(d.resolve(file).toString()), "");
        Files.createSymbolicLink(d.resolve("outcome-1.json"), home.resolve("must-not-write"));
        launchCodex("t2-codex", 1, "large report");
        var status = awaitFinished("t2-codex");
        assertEquals(0, status.exit(), status.stderr().toString());
        assertEquals(300000, Files.size(d.resolve("result-1.txt")));
        assertFalse(Files.exists(home.resolve("must-not-write")));
        assertEquals(300000, CodexEvents.summarize(status.output().forParsing(), 0).result().path("report_bytes").asInt(0));
    }

    @Test
    void aReadableButUnwritableFileCountsAsReadable() throws Exception {
        var file = Files.writeString(home.resolve("SKILL.md"), "x");
        Files.setPosixFilePermissions(file, java.nio.file.attribute.PosixFilePermissions.fromString("r--r--r--"));
        assertEquals("ok", sh(TaskScripts.isReadableFile(file.toString()) + " && echo ok", "").strip());
        assertEquals("no", sh("{ " + TaskScripts.isReadableFile(home.resolve("missing").toString()) + "; } || echo no", "").strip());
        // What ifFile would have said: it opens read-write, so this file would read as missing.
        assertEquals("no", sh("{ " + TaskScripts.ifFile(file.toString(), "cat") + "; } || echo no", "").strip());
    }

    @Test
    void codexCountsAFallbackReportBeforeCuttingIt() throws Exception {
        // No --output-last-message file: the last agent message is the report. Two bytes a
        // character, so it is over the 1 MiB report limit while its event line is not, and the
        // leading byte puts the limit inside a character.
        codexStub("""
                console.log(JSON.stringify({type:'thread.started', thread_id:'codex-session-123'}));
                console.log(JSON.stringify({type:'item.completed', item:{type:'agent_message',text:'a' + '\u00e9'.repeat(600000)}}));
                console.log(JSON.stringify({type:'turn.completed'}));
                """);
        launchCodex("t3-codex", 1, "large fallback report");
        var status = awaitFinished("t3-codex");
        assertEquals(0, status.exit(), status.stderr().toString());
        var result = CodexEvents.summarize(status.output().forParsing(), 0).result();
        assertEquals(1200001, result.path("report_bytes").asInt(0));
        assertTrue(result.path("report_truncated").asBoolean(false));
        assertEquals(1024 * 1024 - 1, Files.size(home.resolve(".isx-mcp/tasks/t3-codex/result-1.txt")), "cut before the split character");
    }

    @Test
    void codexRequiresTerminalSuccessAndZeroExit() throws Exception {
        int trial = 0;
        for (var ending : List.of("", "console.log(JSON.stringify({type:'turn.failed',error:{message:'denied'}}));",
                "console.log('invalid-json'); console.log(JSON.stringify({type:'turn.completed'}));",
                "console.log(JSON.stringify({type:'turn.completed'})); process.exitCode = 7;")) {
            codexStub("console.log(JSON.stringify({type:'thread.started', thread_id:'codex-session-123'})); fs.writeFileSync(report, 'partial'); " + ending);
            var id = "t3-codex-" + trial++;
            launchCodex(id, 1, "fail");
            var status = awaitFinished(id);
            assertTrue(status.exit() != 0, status.toString());
            assertTrue(CodexEvents.summarize(status.output().forParsing(), 0).isError());
        }
    }

    @Test
    void codexSessionIsDurableBeforeItFinishesAndCancelKillsItsChildren() throws Exception {
        codexStub("""
                console.log(JSON.stringify({type:'thread.started', thread_id:'codex-session-123'}));
                const child = require('node:child_process').spawn('sleep', ['120'], {stdio:'ignore'});
                fs.writeFileSync(process.env.HOME + '/codex-child', String(child.pid));
                setTimeout(() => {}, 120000);
                """);
        launchCodex("t4-codex", 1, "wait");
        var d = home.resolve(".isx-mcp/tasks/t4-codex");
        Eventually.holdsWithin(Duration.ofSeconds(10), () -> !((!Files.exists(d.resolve("session_id")) || !Files.exists(home.resolve("codex-child")))));
        try {
            assertEquals("codex-session-123", Files.readString(d.resolve("session_id")));
            assertTrue(Tasks.parse(sh(TaskScripts.status("t4-codex", 1000), "")).running());
        } finally {
            sh(TaskScripts.cancel("t4-codex"), "");
        }
        assertFalse(Tasks.parse(sh(TaskScripts.status("t4-codex", 1000), "")).running());
        var pid = Files.readString(home.resolve("codex-child"));
        assertEquals("", sh("p=" + pid + "; [ ! -f /proc/$p/stat ] || { s=$(cat /proc/$p/stat); [[ $s == *') Z '* ]] || echo alive; }; true", ""));
    }

    /**
     * A stand-in for Pi's {@code -p --mode json} that keeps Pi's session rule: {@code --session-id}
     * opens the session it names, or creates it, and the header it prints first carries the
     * session's creation time, unchanged on a resume. The session is a file where Pi 1.4.0 keeps it,
     * {@code ~/.pi/agent/sessions/--<cwd>--/<timestamp>_<id>.jsonl}; {@code $HOME/pi-fake-header}
     * makes the header claim another creation time, as a session Pi re-created would.
     */
    private void piStub(String events) throws Exception {
        assumeNode();
        var script = home.resolve("pi-stub.cjs");
        Files.writeString(script, """
                const fs = require('node:fs');
                const args = process.argv.slice(2);
                fs.writeFileSync(process.env.HOME + '/pi-args', JSON.stringify(args));
                const prompt = fs.readFileSync(0, 'utf8');
                fs.writeFileSync(process.env.HOME + '/pi-prompt', prompt);
                const id = args[args.indexOf('--session-id') + 1];
                const sessions = process.env.HOME + '/.pi/agent/sessions/--'
                    + process.cwd().replace(/^[/\\\\]/, '').replace(/[/\\\\:]/g, '-') + '--';
                fs.mkdirSync(sessions, {recursive: true});
                const existing = fs.readdirSync(sessions).find(f => f.endsWith('_' + id + '.jsonl'));
                let timestamp = existing && JSON.parse(fs.readFileSync(sessions + '/' + existing, 'utf8').split('\\n')[0]).timestamp;
                if (!timestamp) {
                    timestamp = new Date(Date.now() + Math.random() * 1e6).toISOString();
                    fs.writeFileSync(sessions + '/' + timestamp.replace(/[:.]/g, '-') + '_' + id + '.jsonl',
                        JSON.stringify({type: 'session', id, timestamp}) + '\\n');
                }
                if (fs.existsSync(process.env.HOME + '/pi-fake-header')) timestamp = fs.readFileSync(process.env.HOME + '/pi-fake-header', 'utf8');
                const emit = e => console.log(JSON.stringify(e));
                emit({type: 'session', version: 3, id, timestamp, cwd: process.cwd()});
                const say = (text, extra) => emit({type: 'message_end', message: Object.assign({role: 'assistant',
                    content: [{type: 'text', text}], stopReason: 'stop',
                    usage: {input: 10, output: 3, cacheRead: 5, cacheWrite: 7, cost: {total: 0.125}}}, extra)});
                // What Pi says when it creates a session; the stand-in says it on every run, to show which runs drop it.
                process.stderr.write("Warning: No project session found with id '" + id + "'; creating a new session with that id.\\n"
                    + "a real diagnostic\\n");
                """ + events);
        stub("pi", "exec node " + ExecScript.quote(script.toString()) + " \"$@\"");
    }

    private void launchPi(String id, int run, String prompt) throws Exception {
        sh(TaskScripts.launch(id, run, Tasks.AGENT,
                TaskScripts.agentRun(id, run, work.toString(), Tasks.Profile.NONE, DelegateAgent.PI),
                null, DelegateAgent.PI), prompt);
    }

    private static final String PI_SUCCESS = """
            emit({type: 'agent_start'});
            emit({type: 'tool_execution_start', toolCallId: 'c1', toolName: 'bash', args: {command: 'make test'}});
            say('The report: ' + prompt);
            emit({type: 'turn_end'});
            emit({type: 'agent_end', messages: []});
            emit({type: 'agent_settled', aborted: false});
            """;

    @Test
    void piRunsAndResumesTheSessionIsxChoseWithPromptsOnStdin() throws Exception {
        piStub(PI_SUCCESS);
        launchPi("t1-pi", 1, "fix 'quotes'; $(touch SHOULD_NOT_EXIST) — safely");
        var first = awaitFinished("t1-pi");
        assertEquals(0, first.exit(), first.stderr().toString());
        var d = home.resolve(".isx-mcp/tasks/t1-pi");
        var session = first.sessionId();
        assertTrue(session.matches("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"), session);
        var argv = io.hyperfoil.tools.jjq.value.JqValues.parseStrict(Files.readString(home.resolve("pi-args")));
        assertEquals(List.of("-p", "--mode", "json", "--session-id", session, "--append-system-prompt"),
                argv.asList().subList(0, 6).stream().map(v -> v.asText()).toList());
        assertTrue(argv.getElement(6).asText().startsWith("You are a delegate"), "the brief is appended to the system prompt");
        assertEquals("fix 'quotes'; $(touch SHOULD_NOT_EXIST) — safely", Files.readString(home.resolve("pi-prompt")));
        assertFalse(Files.exists(work.resolve("SHOULD_NOT_EXIST")));
        assertEquals("The report: fix 'quotes'; $(touch SHOULD_NOT_EXIST) — safely", Files.readString(d.resolve("result-1.txt")));
        assertTrue(sh(TaskScripts.list(), "").contains("identity t1-pi 1 pi"));
        var summary = PiEvents.summarize(first.output().forParsing(), 8);
        assertFalse(summary.isError(), first.toString());
        assertEquals(1, summary.result().path("turns").asInt(0));
        assertEquals(0.125, summary.result().path("cost_usd").asDouble(0), 1e-9);
        assertEquals(5, summary.result().path("usage").path("cached_input_tokens").asInt(0));
        assertEquals(7, summary.result().path("usage").path("cache_creation_input_tokens").asInt(0));
        // Run 1 drops Pi's warning that it is creating the session it was asked to create, and nothing else.
        var stderr1 = Files.readString(d.resolve("stderr-1.log"));
        assertFalse(stderr1.contains("No project session found"), stderr1);
        assertTrue(stderr1.contains("a real diagnostic"), stderr1);
        assertEquals(List.of("ran bash: make test", "said: The report: fix 'quotes'; $(touch SHOULD_NOT_EXIST) — safely"), summary.recent());

        launchPi("t1-pi", 2, "follow up with $HOME and `literal`");
        var resumed = awaitFinished("t1-pi");
        assertEquals(0, resumed.exit(), resumed.stderr().toString());
        assertEquals(session, resumed.sessionId());
        argv = io.hyperfoil.tools.jjq.value.JqValues.parseStrict(Files.readString(home.resolve("pi-args")));
        assertEquals(session, argv.getElement(4).asText(), "the same session, by its exact id");
        assertEquals("follow up with $HOME and `literal`", Files.readString(home.resolve("pi-prompt")));
        assertEquals("The report: follow up with $HOME and `literal`", Files.readString(d.resolve("result-2.txt")));
        assertTrue(Files.readString(d.resolve("stderr-2.log")).contains("No project session found"),
                "a resume keeps it: there it would mean the session was lost");
    }

    @Test
    void piNeverContinuesInANewConversationInPlaceOfALostOne() throws Exception {
        piStub(PI_SUCCESS);
        launchPi("t2-pi", 1, "first");
        var first = awaitFinished("t2-pi");
        assertEquals(0, first.exit(), first.stderr().toString());
        var d = home.resolve(".isx-mcp/tasks/t2-pi");
        assertEquals("ok", sh(TaskScripts.piSessionStatus("t2-pi"), "").strip(), "what send_message asks first");

        // Pi's session file is gone: --session-id would make a new one under the same id and write the
        // message into it, so neither send_message's check nor the run lets Pi start at all.
        var sessions = home.resolve(".pi/agent/sessions").resolve(piProjectSessions(work.toRealPath().toString()));
        try (var files = Files.list(sessions)) {
            for (var f : files.toList()) Files.delete(f);
        }
        assertTrue(sh(TaskScripts.piSessionStatus("t2-pi"), "").contains("its Pi session file is gone"));
        Files.delete(home.resolve("pi-args"));
        launchPi("t2-pi", 2, "second");
        var refusedRun = awaitFinished("t2-pi");
        assertEquals(125, refusedRun.exit(), refusedRun.toString());
        assertTrue(refusedRun.stderr().contains("its Pi session file is gone"), refusedRun.stderr().toString());
        assertFalse(Files.exists(home.resolve("pi-args")), "Pi never started");
        try (var files = Files.list(sessions)) {
            assertEquals(0, files.count(), "and wrote no replacement session");
        }

        // A session Pi re-created behind the check (its header is not run 1's) is stopped by the runner.
        launchPi("t2-pi-b", 1, "first");
        assertEquals(0, awaitFinished("t2-pi-b").exit());
        Files.writeString(home.resolve("pi-fake-header"), "2030-01-01T00:00:00.000Z");
        launchPi("t2-pi-b", 2, "second");
        var stopped = awaitFinished("t2-pi-b");
        Files.delete(home.resolve("pi-fake-header"));
        assertTrue(stopped.exit() != 0, stopped.toString());
        var summary = PiEvents.summarize(stopped.output().forParsing(), 0);
        assertTrue(summary.resultText().contains("no longer has session"), summary.resultText());
        assertEquals("", Files.readString(home.resolve(".isx-mcp/tasks/t2-pi-b/result-2.txt")), "no report from the new conversation");

        // A first run that never opened its session left nothing to continue either.
        Files.delete(d.resolve("session_started"));
        assertTrue(sh(TaskScripts.piSessionStatus("t2-pi"), "").contains("never recorded"));
        launchPi("t2-pi", 3, "third");
        var refused = awaitFinished("t2-pi");
        assertEquals(125, refused.exit(), refused.toString());
        assertTrue(refused.stderr().contains("its Pi session was never recorded"), refused.stderr().toString());

        // Pi that fails before opening its session (an unknown model, say) leaves no ID to resume.
        stub("pi", "echo 'Error: Model not found' >&2; exit 1");
        launchPi("t3-pi-none", 1, "first");
        var never = awaitFinished("t3-pi-none");
        assertEquals(1, never.exit(), never.toString());
        assertNull(never.sessionId());
        assertTrue(PiEvents.summarize(never.output().forParsing(), 0).resultText().contains("before opening its session"));
    }

    @Test
    void piRequiresASettledRunAZeroExitAndNoFailedMessage() throws Exception {
        int trial = 0;
        for (var ending : List.of(
                "say('partial'); emit({type: 'turn_end'});",
                "say('', {stopReason: 'error', errorMessage: 'overloaded'}); emit({type: 'agent_settled', aborted: false});",
                "say('partial'); emit({type: 'agent_settled', aborted: true});",
                "say('done'); emit({type: 'agent_settled', aborted: false}); process.exitCode = 7;",
                "console.log('invalid-json'); say('done'); emit({type: 'agent_settled', aborted: false});")) {
            piStub(ending);
            var id = "t3-pi-" + trial++;
            launchPi(id, 1, "fail");
            var status = awaitFinished(id);
            assertTrue(status.exit() != 0, ending + " " + status);
            assertTrue(PiEvents.summarize(status.output().forParsing(), 0).isError(), ending);
        }
        piStub("say('', {stopReason: 'error', errorMessage: 'overloaded'}); emit({type: 'agent_settled', aborted: false});");
        launchPi("t3-pi-err", 1, "fail");
        assertEquals("overloaded", PiEvents.summarize(awaitFinished("t3-pi-err").output().forParsing(), 0).resultText());
    }

    @Test
    void piKeepsItsReportOutsideTheEventTailAndNeverAnEarlierOneForALostFinalMessage() throws Exception {
        piStub("""
                say('an earlier message');
                emit({type: 'agent_end', messages: [{role: 'user', content: 'x'.repeat(2 * 1024 * 1024)}]});
                say('a'.repeat(300000));
                emit({type: 'agent_end', messages: [{role: 'user', content: 'x'.repeat(2 * 1024 * 1024)}]});
                emit({type: 'agent_settled', aborted: false});
                """);
        launchPi("t4-pi", 1, "large report");
        var status = awaitFinished("t4-pi");
        assertEquals(0, status.exit(), status.stderr().toString());
        assertEquals(300000, Files.size(home.resolve(".isx-mcp/tasks/t4-pi/result-1.txt")));
        assertEquals(300000, PiEvents.summarize(status.output().forParsing(), 0).result().path("report_bytes").asInt(0));

        piStub("""
                say('an earlier message');
                say('b'.repeat(9 * 1024 * 1024));
                emit({type: 'agent_settled', aborted: false});
                """);
        launchPi("t5-pi", 1, "huge report");
        var lost = awaitFinished("t5-pi");
        assertTrue(lost.exit() != 0, lost.toString());
        assertEquals("", Files.readString(home.resolve(".isx-mcp/tasks/t5-pi/result-1.txt")));
        assertTrue(PiEvents.summarize(lost.output().forParsing(), 0).resultText().contains("too large"));
    }

    @Test
    void cancellingAPiTaskKillsWhatItStarted() throws Exception {
        piStub("""
                emit({type: 'message_end', message: {role: 'user', content: [{type: 'text', text: prompt}]}});
                emit({type: 'message_start', message: {role: 'assistant', content: []}});
                const child = require('node:child_process').spawn('sleep', ['120'], {stdio:'ignore'});
                fs.writeFileSync(process.env.HOME + '/pi-child', String(child.pid));
                setTimeout(() => {}, 120000);
                """);
        launchPi("t6-pi", 1, "wait");
        var d = home.resolve(".isx-mcp/tasks/t6-pi");
        Eventually.holdsWithin(Duration.ofSeconds(10), () -> !((!Files.exists(d.resolve("session_id")) || !Files.exists(home.resolve("pi-child")))));
        try {
            assertTrue(Files.exists(d.resolve("session_id")), "saved once Pi has written its session, before the run ends");
            assertTrue(Tasks.parse(sh(TaskScripts.status("t6-pi", 1000), "")).running());
        } finally {
            sh(TaskScripts.cancel("t6-pi"), "");
        }
        assertFalse(Tasks.parse(sh(TaskScripts.status("t6-pi", 1000), "")).running());
        var pid = Files.readString(home.resolve("pi-child"));
        assertEquals("", sh("p=" + pid + "; [ ! -f /proc/$p/stat ] || { s=$(cat /proc/$p/stat); [[ $s == *') Z '* ]] || echo alive; }; true", ""));
    }

    @Test
    void aPiTaskCancelledBeforePiWroteItsSessionIsNotResumable() throws Exception {
        // The header is out, but Pi writes the file only with the first message: nothing to continue yet.
        piStub("setTimeout(() => {}, 120000);");
        launchPi("t7-pi", 1, "wait");
        var d = home.resolve(".isx-mcp/tasks/t7-pi");
        Eventually.holdsWithin(Duration.ofSeconds(10), () -> !(!Files.exists(d.resolve("session_started"))));
        assertTrue(Files.exists(d.resolve("session_started")));
        sh(TaskScripts.cancel("t7-pi"), "");
        var status = Tasks.parse(sh(TaskScripts.status("t7-pi", 1000), ""));
        assertFalse(status.running());
        assertNull(status.sessionId(), "no session_id, so task_status is not resumable and send_message refuses");
    }

    @Test
    void aPersonsPiIsFoundByTheDirectoryItWorksIn() throws Exception {
        var cwd = work.toRealPath().toString();
        // Pi replaces its command line with its title: nothing but "pi" is left to read.
        // setsid: in a session of its own, it has no terminal even when the test runs in one.
        var pb = new ProcessBuilder("setsid", "bash", "-c", "exec -a pi bash -c ': > \"$HOME/pi-ready\"; while read -r line; do :; done'")
                .directory(work.toFile());
        pb.environment().put("HOME", home.toString());
        pb.environment().remove(TaskScripts.TASK_ENV);
        var person = pb.start();
        try {
            Eventually.holdsWithin(Duration.ofSeconds(5), () -> !(!Files.exists(home.resolve("pi-ready"))));
            var who = Presence.parse(sh(Presence.script(""), "").lines().toList());
            // Its own pid, not attended(): the probe reads the whole host, where any terminal counts.
            assertFalse(who.onTerminal(person.pid()), "with no terminal it is no one's, for orphan cleanup");
            assertEquals(person.pid(), who.holderOf(DelegateAgent.PI, "any-session", cwd));
            assertNull(who.holderOf(DelegateAgent.CLAUDE, null, cwd), "a Pi in the directory cannot resume a Claude conversation");
            assertNull(who.holderOf(DelegateAgent.PI, "any-session", "/elsewhere"));
        } finally {
            person.destroy();
            assertTrue(person.waitFor(5, TimeUnit.SECONDS));
        }
    }

    /**
     * A stand-in for opencode's {@code run --format json} that keeps its session rule: run without
     * {@code --session} it opens a new session, named by itself; with one it continues that session
     * if it exists, and otherwise refuses with "Session not found" and exit 1, opening none. Every
     * event names the session. Sessions are files under {@code $HOME/opencode-sessions}.
     */
    private void opencodeStub(String events) throws Exception {
        assumeNode();
        var script = home.resolve("opencode-stub.cjs");
        Files.writeString(script, """
                const fs = require('node:fs');
                const args = process.argv.slice(2);
                fs.writeFileSync(process.env.HOME + '/opencode-args', JSON.stringify(args));
                const prompt = fs.readFileSync(0, 'utf8');
                fs.writeFileSync(process.env.HOME + '/opencode-prompt', prompt);
                const sessions = process.env.HOME + '/opencode-sessions';
                fs.mkdirSync(sessions, {recursive: true});
                let sessionID = args.includes('--session') ? args[args.indexOf('--session') + 1] : '';
                if (sessionID && !fs.existsSync(sessions + '/' + sessionID)) {
                    process.stderr.write('Error: Session not found\\n');
                    process.exit(1);
                }
                if (!sessionID) {
                    sessionID = 'ses_' + Math.random().toString(36).slice(2, 12);
                    fs.writeFileSync(sessions + '/' + sessionID, '');
                }
                const emit = (type, part) => console.log(JSON.stringify({type, timestamp: Date.now(), sessionID, part}));
                let message = 0;
                const step = (text, reason = 'stop') => {
                    const messageID = 'msg_' + ++message;
                    emit('step_start', {type: 'step-start', messageID, sessionID});
                    if (text !== undefined) emit('text', {type: 'text', text, messageID, sessionID, time: {start: 1, end: 2}});
                    emit('step_finish', {type: 'step-finish', reason, messageID, sessionID,
                        tokens: {input: 10, output: 3, reasoning: 0, cache: {read: 5, write: 7}}, cost: 0.125});
                };
                """ + events);
        stub("opencode", "exec node " + ExecScript.quote(script.toString()) + " \"$@\"");
    }

    private void launchOpencode(String id, int run, String prompt, Tasks.Profile profile) throws Exception {
        sh(TaskScripts.launch(id, run, Tasks.AGENT,
                TaskScripts.agentRun(id, run, work.toString(), profile, DelegateAgent.OPENCODE),
                null, DelegateAgent.OPENCODE), prompt);
    }

    private static final String OPENCODE_SUCCESS = """
            emit('tool_use', {type: 'tool', tool: 'bash', messageID: 'msg_0', sessionID,
                state: {status: 'completed', input: {command: 'make test'}, output: 'ok'}});
            step('Working on it.', 'tool-calls');
            step('The report: ' + prompt.split('\\n\\n').pop());
            """;

    @Test
    void opencodeRunsAndResumesTheSessionItNamedWithPromptsOnStdin() throws Exception {
        opencodeStub(OPENCODE_SUCCESS);
        launchOpencode("t1-oc", 1, "fix 'quotes'; $(touch SHOULD_NOT_EXIST) — safely", Tasks.Profile.NONE);
        var first = awaitFinished("t1-oc");
        assertEquals(0, first.exit(), first.stderr().toString());
        var d = home.resolve(".isx-mcp/tasks/t1-oc");
        var session = first.sessionId();
        assertTrue(session.matches("ses_[a-z0-9]+"), session);
        var argv = io.hyperfoil.tools.jjq.value.JqValues.parseStrict(Files.readString(home.resolve("opencode-args")));
        assertEquals(List.of("run", "--format", "json", "--auto"), argv.asList().stream().map(v -> v.asText()).toList(),
                "a new session, every permission answered, and nothing of the prompt on the command line");
        var prompt = Files.readString(home.resolve("opencode-prompt"));
        assertTrue(prompt.startsWith("You are a delegate"), "the brief opens the first message: " + prompt);
        assertTrue(prompt.endsWith("\n\nfix 'quotes'; $(touch SHOULD_NOT_EXIST) — safely"), prompt);
        assertFalse(Files.exists(work.resolve("SHOULD_NOT_EXIST")));
        assertEquals("The report: fix 'quotes'; $(touch SHOULD_NOT_EXIST) — safely", Files.readString(d.resolve("result-1.txt")),
                "the last message's text, not the earlier one's");
        assertTrue(sh(TaskScripts.list(), "").contains("identity t1-oc 1 opencode"));
        var summary = OpencodeEvents.summarize(first.output().forParsing(), 8);
        assertFalse(summary.isError(), first.toString());
        assertEquals(2, summary.result().path("turns").asInt(0));
        assertEquals(0.25, summary.result().path("cost_usd").asDouble(0), 1e-9);
        assertEquals(20, summary.result().path("usage").path("input_tokens").asInt(0));
        assertEquals(10, summary.result().path("usage").path("cached_input_tokens").asInt(0));
        assertEquals(14, summary.result().path("usage").path("cache_creation_input_tokens").asInt(0));
        assertEquals(List.of("ran bash: make test", "said: Working on it.",
                "said: The report: fix 'quotes'; $(touch SHOULD_NOT_EXIST) — safely"), summary.recent());

        launchOpencode("t1-oc", 2, "follow up with $HOME and `literal`", Tasks.Profile.NONE);
        var resumed = awaitFinished("t1-oc");
        assertEquals(0, resumed.exit(), resumed.stderr().toString());
        assertEquals(session, resumed.sessionId());
        argv = io.hyperfoil.tools.jjq.value.JqValues.parseStrict(Files.readString(home.resolve("opencode-args")));
        assertEquals(List.of("run", "--format", "json", "--auto", "--session", session),
                argv.asList().stream().map(v -> v.asText()).toList(), "the same session, by its id");
        assertEquals("follow up with $HOME and `literal`", Files.readString(home.resolve("opencode-prompt")),
                "the brief only once, in the first message");
        assertEquals("The report: follow up with $HOME and `literal`", Files.readString(d.resolve("result-2.txt")));
    }

    @Test
    void eachRunnerPassesATasksEffortTheWayItsAgentTakesIt() throws Exception {
        // A task's effort reaches each agent by its own flag (#2547), after the model.
        var chosen = new Tasks.Profile("m", "high");
        codexStub("""
                console.log(JSON.stringify({type:'thread.started', thread_id:'codex-session-123'}));
                fs.writeFileSync(report, 'done');
                console.log(JSON.stringify({type:'turn.completed'}));
                """);
        sh(TaskScripts.launch("t6-codex", 1, Tasks.AGENT, TaskScripts.agentRun("t6-codex", 1, work.toString(), chosen,
                DelegateAgent.CODEX), null, DelegateAgent.CODEX), "go");
        assertEquals(0, awaitFinished("t6-codex").exit());
        var codex = args(home.resolve("codex-args"));
        assertEquals(List.of("--model", "m", "-c", "model_reasoning_effort=\"high\""),
                codex.subList(codex.indexOf("--model"), codex.indexOf("--model") + 4));

        piStub(PI_SUCCESS);
        sh(TaskScripts.launch("t6-pi", 1, Tasks.AGENT, TaskScripts.agentRun("t6-pi", 1, work.toString(), chosen,
                DelegateAgent.PI), null, DelegateAgent.PI), "go");
        assertEquals(0, awaitFinished("t6-pi").exit());
        var pi = args(home.resolve("pi-args"));
        assertEquals(List.of("--model", "m", "--thinking", "high"), pi.subList(pi.indexOf("--model"), pi.indexOf("--model") + 4));

        opencodeStub(OPENCODE_SUCCESS);
        launchOpencode("t6-oc", 1, "go", new Tasks.Profile("openai/m", "high"));
        assertEquals(0, awaitFinished("t6-oc").exit());
        var opencode = args(home.resolve("opencode-args"));
        assertEquals(List.of("--model", "openai/m", "--variant", "high"), opencode.subList(opencode.size() - 4, opencode.size()));

        antigravityStub(ANTIGRAVITY_SUCCESS);
        launchAntigravity("t6-agy", 1, "go", chosen);
        assertEquals(0, awaitFinished("t6-agy").exit());
        var agy = args(home.resolve("agy-args"));
        assertEquals(List.of("--model", "m", "--effort", "high"), agy.subList(agy.size() - 4, agy.size()));
        assertTrue(sh(TaskScripts.list(), "").contains("t6-agy agent 1 done m high - "), "an adopting session learns the effort");
    }

    @Test
    void opencodeIsGivenTheModelAsProviderAndModel() throws Exception {
        opencodeStub(OPENCODE_SUCCESS);
        launchOpencode("t2-oc", 1, "go", new Tasks.Profile("openai/gpt-5.1"));
        assertEquals(0, awaitFinished("t2-oc").exit());
        var argv = Files.readString(home.resolve("opencode-args"));
        assertTrue(argv.endsWith("\"--model\",\"openai/gpt-5.1\"]"), argv);

        // A bare id is for the provider the template configured, which opencode.json's model names
        var config = Files.createDirectories(home.resolve(".config/opencode")).resolve("opencode.json");
        Files.writeString(config, "{\"model\": \"google/gemini-3.7-flash\"}");
        launchOpencode("t3-oc", 1, "go", new Tasks.Profile("gemini-3.7-pro"));
        assertEquals(0, awaitFinished("t3-oc").exit());
        argv = Files.readString(home.resolve("opencode-args"));
        assertTrue(argv.endsWith("\"--model\",\"google/gemini-3.7-pro\"]"), argv);

        Files.writeString(config, "{}");
        launchOpencode("t4-oc", 1, "go", new Tasks.Profile("gemini-3.7-pro"));
        var unknown = awaitFinished("t4-oc");
        assertTrue(unknown.exit() != 0, unknown.toString());
        assertTrue(unknown.stderr().contains("provider/model"), unknown.stderr().toString());
    }

    @Test
    void anOpencodeSessionThatIsGoneFailsTheRunAndOpensNoOther() throws Exception {
        opencodeStub(OPENCODE_SUCCESS);
        launchOpencode("t5-oc", 1, "first", Tasks.Profile.NONE);
        var first = awaitFinished("t5-oc");
        assertEquals(0, first.exit(), first.stderr().toString());
        try (var sessions = Files.list(home.resolve("opencode-sessions"))) {
            for (var f : sessions.toList()) Files.delete(f);
        }

        launchOpencode("t5-oc", 2, "second", Tasks.Profile.NONE);
        var lost = awaitFinished("t5-oc");
        assertTrue(lost.exit() != 0, lost.toString());
        var result = OpencodeEvents.summarize(lost.output().forParsing(), 0);
        assertTrue(result.isError());
        assertTrue(result.resultText().contains("start a new delegated task"), result.resultText());
        assertTrue(lost.stderr().contains("Session not found"), lost.stderr().toString());
        try (var sessions = Files.list(home.resolve("opencode-sessions"))) {
            assertEquals(0, sessions.count(), "opencode never opened another session in its place");
        }
    }

    @Test
    void opencodeRequiresAZeroExitAStepAndNoError() throws Exception {
        int trial = 0;
        for (var ending : List.of(
                "",
                "step('partial'); console.log(JSON.stringify({type: 'error', sessionID, error: {name: 'APIError', data: {message: 'overloaded'}}})); process.exitCode = 1;",
                "step('partial'); console.log(JSON.stringify({type: 'error', sessionID, error: {name: 'APIError', data: {message: 'overloaded'}}}));",
                "step('done'); process.exitCode = 7;",
                "step('', 'error');",
                "console.log('invalid-json'); step('done');")) {
            opencodeStub(ending);
            var id = "t6-oc-" + trial++;
            launchOpencode(id, 1, "fail", Tasks.Profile.NONE);
            var status = awaitFinished(id);
            assertTrue(status.exit() != 0, ending + " " + status);
            assertTrue(OpencodeEvents.summarize(status.output().forParsing(), 0).isError(), ending);
        }
        opencodeStub("step('partial'); console.log(JSON.stringify({type: 'error', sessionID, error: {name: 'APIError', data: {message: 'overloaded'}}}));");
        launchOpencode("t6-oc-err", 1, "fail", Tasks.Profile.NONE);
        assertEquals("overloaded", OpencodeEvents.summarize(awaitFinished("t6-oc-err").output().forParsing(), 0).resultText());
    }

    @Test
    void opencodeNeverReportsTheRestOfAMessageWhosePartWasTooLargeToKeep() throws Exception {
        opencodeStub("""
                emit('step_start', {type: 'step-start', messageID: 'msg_1', sessionID});
                emit('text', {type: 'text', text: 'b'.repeat(9 * 1024 * 1024), messageID: 'msg_1', sessionID});
                emit('text', {type: 'text', text: 'the tail of it', messageID: 'msg_1', sessionID});
                emit('step_finish', {type: 'step-finish', reason: 'stop', messageID: 'msg_1', sessionID, tokens: {}});
                """);
        launchOpencode("t8-oc", 1, "huge report", Tasks.Profile.NONE);
        var lost = awaitFinished("t8-oc");
        assertTrue(lost.exit() != 0, lost.toString());
        assertEquals("", Files.readString(home.resolve(".isx-mcp/tasks/t8-oc/result-1.txt")));
        assertTrue(OpencodeEvents.summarize(lost.output().forParsing(), 0).resultText().contains("too large"));

        // A later step's message is a report of its own
        opencodeStub("""
                emit('step_start', {type: 'step-start', messageID: 'msg_1', sessionID});
                emit('text', {type: 'text', text: 'b'.repeat(9 * 1024 * 1024), messageID: 'msg_1', sessionID});
                emit('step_finish', {type: 'step-finish', reason: 'tool-calls', messageID: 'msg_1', sessionID, tokens: {}});
                step('the final word');
                """);
        launchOpencode("t9-oc", 1, "huge then small", Tasks.Profile.NONE);
        var kept = awaitFinished("t9-oc");
        assertEquals(0, kept.exit(), kept.toString());
        assertEquals("the final word", Files.readString(home.resolve(".isx-mcp/tasks/t9-oc/result-1.txt")));
    }

    @Test
    void aLinkedOpencodeConfigStillNamesTheProvider() throws Exception {
        opencodeStub(OPENCODE_SUCCESS);
        var dotfiles = Files.writeString(home.resolve("dotfiles-opencode.json"), "{\"model\": \"openai/gpt-5.1\"}");
        Files.createSymbolicLink(Files.createDirectories(home.resolve(".config/opencode")).resolve("opencode.json"), dotfiles);
        launchOpencode("t10-oc", 1, "go", new Tasks.Profile("gpt-5.2"));
        assertEquals(0, awaitFinished("t10-oc").exit());
        assertTrue(Files.readString(home.resolve("opencode-args")).endsWith("\"--model\",\"openai/gpt-5.2\"]"));
    }

    @Test
    void anOpencodeSessionIdCutOffBeforeItWasSavedIsRecovered() throws Exception {
        opencodeStub(OPENCODE_SUCCESS);
        launchOpencode("t7-oc", 1, "first", Tasks.Profile.NONE);
        var first = awaitFinished("t7-oc");
        var d = home.resolve(".isx-mcp/tasks/t7-oc");
        Files.delete(d.resolve("session_id"));
        assertEquals(first.sessionId(), sh("node -e " + ExecScript.quote(WorkerRunners.of(DelegateAgent.OPENCODE))
                + " " + d + " recover ''", "").strip(), "from the first event, which names it");
        assertEquals(first.sessionId(), Files.readString(d.resolve("session_id")));
    }

    /**
     * A stand-in for agy's print mode with stream-json in and out that keeps its conversation rule:
     * without {@code --conversation} it opens a new one, named by itself; with one it continues it if
     * its file exists, and otherwise only warns and opens a new one. It reads one message from stdin,
     * then prints init. Conversations are files under {@code $HOME/.gemini/antigravity-cli/conversations}.
     */
    private void antigravityStub(String events) throws Exception {
        assumeNode();
        var script = home.resolve("agy-stub.cjs");
        Files.writeString(script, """
                const fs = require('node:fs');
                const args = process.argv.slice(2);
                fs.writeFileSync(process.env.HOME + '/agy-args', JSON.stringify(args));
                const input = fs.readFileSync(0, 'utf8');
                fs.writeFileSync(process.env.HOME + '/agy-stdin', input);
                const prompt = JSON.parse(input.split('\\n')[0]).message.content;
                const conversations = process.env.HOME + '/.gemini/antigravity-cli/conversations';
                fs.mkdirSync(conversations, {recursive: true});
                let id = args.includes('--conversation') ? args[args.indexOf('--conversation') + 1] : '';
                if (id && !fs.existsSync(conversations + '/' + id + '.db')) {
                    process.stderr.write('warning: conversation "' + id + '" not found\\n');
                    id = '';
                }
                if (!id) {
                    id = require('node:crypto').randomUUID();
                    fs.writeFileSync(conversations + '/' + id + '.db', '');
                }
                const emit = e => console.log(JSON.stringify(e));
                emit({event: 'init', conversation_id: id, init: {model: 'm', cwd: process.cwd(), tools: []}});
                let index = 0;
                const usage = {input_tokens: 10, output_tokens: 3, thinking_tokens: 0, cache_read_tokens: 5, total_tokens: 13};
                const step = (type, fields) => emit({event: 'step_update', step_update: {conversation_id: id, step_index: index++,
                    state: 'DONE', step_type: type, ...fields}});
                const say = text => {
                    const i = index++;
                    emit({event: 'step_update', step_update: {conversation_id: id, step_index: i, state: 'ACTIVE', step_type: 'agent_response', text_delta: text.slice(0, 3)}});
                    emit({event: 'step_update', step_update: {conversation_id: id, step_index: i, state: 'DONE', step_type: 'agent_response', text_delta: text.slice(3), usage}});
                };
                const tool = command => {
                    const i = index++, tool_info = {name: 'run_command', parameters: {CommandLine: command}};
                    emit({event: 'step_update', step_update: {conversation_id: id, step_index: i, state: 'ACTIVE', step_type: 'tool', tool_name: 'run_command', tool_info}});
                    emit({event: 'step_update', step_update: {conversation_id: id, step_index: i, state: 'DONE', step_type: 'tool', tool_name: 'run_command', tool_info: {...tool_info, output: 'ok'}}});
                };
                // What agy prints last; its usage and num_turns count the whole conversation.
                const result = (response, status = 'SUCCESS', error) => emit({event: 'result', result: {conversation_id: id, status, response,
                    error, num_turns: 9, usage: {input_tokens: 999, output_tokens: 999, cache_read_tokens: 999}}});
                step('user_input', {});
                """ + events);
        stub("agy", "exec node " + ExecScript.quote(script.toString()) + " \"$@\"");
    }

    private void launchAntigravity(String id, int run, String prompt, Tasks.Profile profile) throws Exception {
        sh(TaskScripts.launch(id, run, Tasks.AGENT,
                TaskScripts.agentRun(id, run, work.toString(), profile, DelegateAgent.ANTIGRAVITY),
                null, DelegateAgent.ANTIGRAVITY), prompt);
    }

    private static final String ANTIGRAVITY_SUCCESS = """
            say('Working on it.');
            tool('make test');
            const report = 'The report: ' + prompt.split('\\n\\n').pop();
            say(report);
            result(report + '\\n');
            """;

    private static List<String> args(Path file) throws IOException {
        return io.hyperfoil.tools.jjq.value.JqValues.parseStrict(Files.readString(file)).asList().stream().map(v -> v.asText()).toList();
    }

    @Test
    void antigravityRunsAndResumesTheConversationItNamedWithPromptsOnStdin() throws Exception {
        antigravityStub(ANTIGRAVITY_SUCCESS);
        launchAntigravity("t1-agy", 1, "fix 'quotes'; $(touch SHOULD_NOT_EXIST) — safely", Tasks.Profile.NONE);
        var first = awaitFinished("t1-agy");
        assertEquals(0, first.exit(), first.stderr().toString());
        var d = home.resolve(".isx-mcp/tasks/t1-agy");
        var conversation = first.sessionId();
        assertTrue(conversation.matches("[0-9a-f-]{36}"), conversation);
        assertEquals(List.of("-p=", "--input-format", "stream-json", "--output-format", "stream-json", "--dangerously-skip-permissions"),
                args(home.resolve("agy-args")), "a new conversation, every permission answered, and nothing of the prompt on the command line");
        var message = io.hyperfoil.tools.jjq.value.JqValues.parseStrict(Files.readString(home.resolve("agy-stdin")).strip());
        assertEquals("user", message.path("event").asText(), "one stream-json user message");
        var prompt = message.path("message").path("content").asText();
        assertTrue(prompt.startsWith("You are a delegate"), "the brief opens the first message: " + prompt);
        assertTrue(prompt.endsWith("\n\nfix 'quotes'; $(touch SHOULD_NOT_EXIST) — safely"), prompt);
        assertFalse(Files.exists(work.resolve("SHOULD_NOT_EXIST")));
        assertEquals("The report: fix 'quotes'; $(touch SHOULD_NOT_EXIST) — safely\n", Files.readString(d.resolve("result-1.txt")));
        assertTrue(sh(TaskScripts.list(), "").contains("identity t1-agy 1 antigravity"));
        var summary = AntigravityEvents.summarize(first.output().forParsing(), 8);
        assertFalse(summary.isError(), first.toString());
        // This run's own model calls, never the result's count of the whole conversation.
        assertEquals(2, summary.result().path("turns").asInt(0));
        assertEquals(20, summary.result().path("usage").path("input_tokens").asInt(0));
        assertEquals(6, summary.result().path("usage").path("output_tokens").asInt(0));
        assertEquals(10, summary.result().path("usage").path("cached_input_tokens").asInt(0));
        assertEquals(List.of("said: Working on it.", "ran run_command: make test",
                "said: The report: fix 'quotes'; $(touch SHOULD_NOT_EXIST) — safely"), summary.recent());
        assertEquals(2, summary.assistantMessages());

        launchAntigravity("t1-agy", 2, "follow up with $HOME and `literal`", new Tasks.Profile("some-model"));
        var resumed = awaitFinished("t1-agy");
        assertEquals(0, resumed.exit(), resumed.stderr().toString());
        assertEquals(conversation, resumed.sessionId());
        assertEquals(List.of("-p=", "--input-format", "stream-json", "--output-format", "stream-json", "--dangerously-skip-permissions",
                "--conversation", conversation, "--model", "some-model"), args(home.resolve("agy-args")), "the same conversation, by its id");
        var second = io.hyperfoil.tools.jjq.value.JqValues.parseStrict(Files.readString(home.resolve("agy-stdin")).strip());
        assertEquals("follow up with $HOME and `literal`", second.path("message").path("content").asText(),
                "the brief only once, in the first message");
        assertEquals("The report: follow up with $HOME and `literal`\n", Files.readString(d.resolve("result-2.txt")));
    }

    @Test
    void anAntigravityConversationThatIsGoneFailsTheRunBeforeAgyStarts() throws Exception {
        antigravityStub(ANTIGRAVITY_SUCCESS);
        launchAntigravity("t5-agy", 1, "first", Tasks.Profile.NONE);
        var first = awaitFinished("t5-agy");
        assertEquals(0, first.exit(), first.stderr().toString());
        assertFalse(first.sessionGone());
        var conversations = home.resolve(".gemini/antigravity-cli/conversations");
        Files.delete(conversations.resolve(first.sessionId() + ".db"));
        assertTrue(Tasks.parse(sh(TaskScripts.status("t5-agy", 1000), "")).sessionGone(), "task_status says it cannot be resumed");
        Files.delete(home.resolve("agy-args"));

        launchAntigravity("t5-agy", 2, "second", Tasks.Profile.NONE);
        var lost = awaitFinished("t5-agy");
        assertTrue(lost.exit() != 0, lost.toString());
        assertTrue(lost.stderr().contains("start a new delegated task"), lost.stderr().toString());
        assertFalse(Files.exists(home.resolve("agy-args")), "agy never ran, so it opened no conversation in its place");
        try (var left = Files.list(conversations)) {
            assertEquals(0, left.count());
        }
    }

    @Test
    void anAgyThatOpensAnotherConversationIsStopped() throws Exception {
        antigravityStub(ANTIGRAVITY_SUCCESS);
        launchAntigravity("t11-agy", 1, "first", Tasks.Profile.NONE);
        var first = awaitFinished("t11-agy");
        assertEquals(0, first.exit(), first.stderr().toString());
        // One that ignores --conversation: a new conversation, whatever it was asked.
        antigravityStub("say('wrong place'); result('wrong place');");
        var script = Files.readString(home.resolve("agy-stub.cjs")).replace("let id = args.includes", "let id = '' && args.includes");
        Files.writeString(home.resolve("agy-stub.cjs"), script);
        launchAntigravity("t11-agy", 2, "second", Tasks.Profile.NONE);
        var other = awaitFinished("t11-agy");
        assertTrue(other.exit() != 0, other.toString());
        var result = AntigravityEvents.summarize(other.output().forParsing(), 0);
        assertTrue(result.isError());
        assertTrue(result.resultText().contains("did not open conversation " + first.sessionId()), result.resultText());
        assertEquals("", Files.readString(home.resolve(".isx-mcp/tasks/t11-agy/result-2.txt")));
        assertEquals(first.sessionId(), other.sessionId(), "the saved conversation stays the task's");
    }

    @Test
    void antigravityRequiresAZeroExitAResultAndSuccess() throws Exception {
        int trial = 0;
        for (var ending : List.of(
                "",
                "say('partial'); result('', 'ERROR', 'Error 429, quota'); process.exitCode = 3;",
                "say('partial'); result('', 'ERROR', 'Error 429, quota');",
                "say('done'); result('done'); process.exitCode = 7;",
                "say('done');",
                "console.log('invalid-json'); say('done'); result('done');")) {
            antigravityStub(ending);
            var id = "t6-agy-" + trial++;
            launchAntigravity(id, 1, "fail", Tasks.Profile.NONE);
            var status = awaitFinished(id);
            assertTrue(status.exit() != 0, ending + " " + status);
            assertTrue(AntigravityEvents.summarize(status.output().forParsing(), 0).isError(), ending);
        }
        antigravityStub("say('partial'); result('', 'ERROR', 'Error 429, quota'); process.exitCode = 3;");
        launchAntigravity("t6-agy-err", 1, "fail", Tasks.Profile.NONE);
        assertEquals("Error 429, quota", AntigravityEvents.summarize(awaitFinished("t6-agy-err").output().forParsing(), 0).resultText());
    }

    @Test
    void antigravityCountsARunThatAnsweredAfterItsOwnRetryAsFinished() throws Exception {
        // agy reports ERROR and exits 1 when a model call timed out and its retry answered.
        antigravityStub("""
                step('error_message', {});
                say('kiwi');
                result('kiwi\\n', 'ERROR', 'timeout awaiting response headers');
                process.exitCode = 1;
                """);
        launchAntigravity("t6-agy-retried", 1, "go", Tasks.Profile.NONE);
        var status = awaitFinished("t6-agy-retried");
        assertEquals(0, status.exit(), status.toString());
        assertFalse(AntigravityEvents.summarize(status.output().forParsing(), 0).isError());
        // Without an answer after the failure, or with an empty response, it still fails.
        int trial = 0;
        for (var ending : List.of(
                "say('early'); step('error_message', {}); result('early', 'ERROR', 'gave up'); process.exitCode = 1;",
                "step('error_message', {}); say('x'); result('  ', 'ERROR', 'gave up'); process.exitCode = 1;",
                // Not agy's documented retry exit: the answer after the error does not make it a success.
                "step('error_message', {}); say('x'); result('x', 'ERROR', 'crashed'); process.exitCode = 2;")) {
            antigravityStub(ending);
            var id = "t6-agy-notretried-" + trial++;
            launchAntigravity(id, 1, "go", Tasks.Profile.NONE);
            var failed = awaitFinished(id);
            assertTrue(failed.exit() != 0, ending);
            assertTrue(AntigravityEvents.summarize(failed.output().forParsing(), 0).isError(), ending);
        }
    }

    @Test
    void antigravityNeverReportsAResultTooLargeToKeep() throws Exception {
        antigravityStub("say('big'); result('b'.repeat(9 * 1024 * 1024));");
        launchAntigravity("t8-agy", 1, "huge report", Tasks.Profile.NONE);
        var lost = awaitFinished("t8-agy");
        assertTrue(lost.exit() != 0, lost.toString());
        assertEquals("", Files.readString(home.resolve(".isx-mcp/tasks/t8-agy/result-1.txt")));
        assertTrue(AntigravityEvents.summarize(lost.output().forParsing(), 0).resultText().contains("too large"));
    }

    @Test
    void anAntigravityConversationIdCutOffBeforeItWasSavedIsRecovered() throws Exception {
        antigravityStub(ANTIGRAVITY_SUCCESS);
        launchAntigravity("t7-agy", 1, "first", Tasks.Profile.NONE);
        var first = awaitFinished("t7-agy");
        var d = home.resolve(".isx-mcp/tasks/t7-agy");
        Files.delete(d.resolve("session_id"));
        assertEquals(first.sessionId(), sh("node -e " + ExecScript.quote(WorkerRunners.of(DelegateAgent.ANTIGRAVITY))
                + " " + d + " recover ''", "").strip(), "from the init event, which names it");
        assertEquals(first.sessionId(), Files.readString(d.resolve("session_id")));
    }

    @Test
    void aPersonsAgyIsFoundByTheConversationItResumes() throws Exception {
        for (var args : List.of(List.of("--conversation", sessionId()), List.of("-conversation", sessionId()),
                List.of("--conversation=" + sessionId()), List.of("-conversation=" + sessionId()),
                List.of("--model", "m", "--conversation", sessionId(), "-p", "go"))) {
            var pb = new ProcessBuilder(java.util.stream.Stream.concat(java.util.stream.Stream.of("bash", "-c",
                    "exec -a agy bash -c ': > \"$HOME/agy-ready\"; while read -r line; do :; done' \"$@\"", "agy"),
                    args.stream()).toList()).directory(Path.of("/").toFile());
            pb.environment().put("HOME", home.toString());
            pb.environment().remove(TaskScripts.TASK_ENV);
            Files.deleteIfExists(home.resolve("agy-ready"));
            var person = pb.start();
            try {
                Eventually.holdsWithin(Duration.ofSeconds(5), () -> !(!Files.exists(home.resolve("agy-ready"))));
                var who = Presence.parse(sh(Presence.script(""), "").lines().toList());
                assertEquals(person.pid(), who.holderOf(DelegateAgent.ANTIGRAVITY, sessionId(), "/elsewhere"), args.toString());
                assertNull(who.holderOf(DelegateAgent.ANTIGRAVITY, "another-session", "/elsewhere"), args.toString());
                assertNull(who.holderOf(DelegateAgent.OPENCODE, sessionId(), "/elsewhere"), "another kind of agent holds nothing of it");
            } finally {
                person.destroy();
                assertTrue(person.waitFor(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void aPersonsOpencodeIsFoundByTheSessionItResumes() throws Exception {
        for (var args : List.of(List.of("--session", sessionId()), List.of("-s", sessionId()),
                List.of("--session=" + sessionId()), List.of("run", "--model", "x/y", "--session", sessionId(), "go"))) {
            var pb = new ProcessBuilder(java.util.stream.Stream.concat(java.util.stream.Stream.of("bash", "-c",
                    "exec -a opencode bash -c ': > \"$HOME/oc-ready\"; while read -r line; do :; done' \"$@\"", "opencode"),
                    args.stream()).toList()).directory(Path.of("/").toFile());
            pb.environment().put("HOME", home.toString());
            pb.environment().remove(TaskScripts.TASK_ENV);
            Files.deleteIfExists(home.resolve("oc-ready"));
            var person = pb.start();
            try {
                Eventually.holdsWithin(Duration.ofSeconds(5), () -> !(!Files.exists(home.resolve("oc-ready"))));
                var who = Presence.parse(sh(Presence.script(""), "").lines().toList());
                assertEquals(person.pid(), who.holderOf(DelegateAgent.OPENCODE, sessionId(), "/elsewhere"), args.toString());
                assertNull(who.holderOf(DelegateAgent.OPENCODE, "another-session", "/elsewhere"), args.toString());
            } finally {
                person.destroy();
                assertTrue(person.waitFor(5, TimeUnit.SECONDS));
            }
        }
    }

    @Test
    void presenceRecognizesBothAgentsAndQualifiesSessionIds() {
        var presence = Presence.parse(List.of("codex 71 /codex", "resume 71 same-id", "claude 72 /claude", "resume 72 same-id"));
        assertFalse(presence.attended(), "no agent is on a terminal");
        var onTerminal = Presence.parse(List.of("tty 72", "claude 72 /claude", "input 72 1700000000", "input 71 x"));
        assertTrue(onTerminal.attended());
        assertTrue(onTerminal.onTerminal(72));
        assertEquals(java.time.Instant.ofEpochSecond(1700000000), onTerminal.lastInput(72));
        assertFalse(presence.onTerminal(71));
        assertNull(presence.lastInput(71));
        assertEquals(71L, presence.holderOf(DelegateAgent.CODEX, "same-id", "/other"));
        assertEquals(72L, presence.holderOf(DelegateAgent.CLAUDE, "same-id", "/other"));
        assertEquals(71L, presence.holderOf(DelegateAgent.CODEX, null, "/codex"));
        assertNull(presence.holderOf(DelegateAgent.CLAUDE, null, "/codex"), "a person's codex in the directory does not hold a claude task");
    }

    @Test
    void codexResumeOptionsStillAttachFromAnotherDirectory() throws Exception {
        var id = "t5-codex";
        var d = finishedTaskFiles(id, Tasks.AGENT);
        Files.writeString(d.resolve("identity"), "1 codex\n");
        Files.writeString(d.resolve("session_id"), sessionId());
        Files.writeString(d.resolve("cwd"), work.toString());
        // Native argv and the Node launcher both occur in supported Codex installs; native first, so a
        // box without Node still runs every native case before the launcher skips.
        for (var launcher : List.of(false, true)) {
            for (var args : List.of(
                    List.of("exec", "resume", "--json", sessionId(), "follow up"),
                    List.of("resume", "--all", "--model", "model-value", "-c", "key=value", sessionId()),
                    List.of("exec", "resume", "--output-last-message", "report-value", "--image", "image-value", sessionId(), "-"),
                    List.of("resume", "-mattached-value", "--config=key=value", "--", sessionId(), "prompt-value"),
                    List.of("--profile", "profile-value", "exec", "--color", "never", "resume", "--enable", "feature-value", sessionId()),
                    List.of("e", "resume", "-o", "report-value", "-m", "model-value", sessionId()))) {
                var resumed = codexPresence(args, launcher, false);
                try {
                    var status = Tasks.parse(sh(TaskScripts.status(id, 0), ""));
                    assertEquals("attached", status.state(), args.toString());
                    assertEquals(resumed.pid(), status.attachedPid());
                    var watched = sh(TaskScripts.watch(List.of(id)), "");
                    assertTrue(watched.contains("presence resume " + resumed.pid() + " " + sessionId() + "\n"), watched);
                    var who = Presence.parse(sh(Presence.script(""), "").lines().toList());
                    for (var value : List.of("model-value", "report-value", "image-value", "attached-value", "prompt-value", "follow up"))
                        assertNull(who.holderOf(DelegateAgent.CODEX, value, work.toString()), value);
                } finally {
                    resumed.destroy();
                    assertTrue(resumed.waitFor(5, TimeUnit.SECONDS));
                }
            }
        }
    }

    @Test
    void codexPromptsAndManagedProcessesAreNotHumanResumes() throws Exception {
        for (var args : List.of(
                List.of("exec", "--model", "resume", sessionId()),
                List.of("exec", "a prompt", "resume", sessionId()),
                List.of("--", "resume", sessionId()),
                List.of("exec", "resume", "--last", "--json"))) {
            var proc = codexPresence(args, false, false);
            try {
                var who = Presence.parse(sh(Presence.script(""), "").lines().toList());
                assertNull(who.holderOf(DelegateAgent.CODEX, sessionId(), work.toString()), args.toString());
            } finally {
                proc.destroy();
                assertTrue(proc.waitFor(5, TimeUnit.SECONDS));
            }
        }
        var managed = codexPresence(List.of("exec", "resume", "--json", sessionId()), true, true);
        try {
            var who = Presence.parse(sh(Presence.script(""), "").lines().toList());
            assertNull(who.holderOf(DelegateAgent.CODEX, sessionId(), work.toString()));
        } finally {
            managed.destroy();
            assertTrue(managed.waitFor(5, TimeUnit.SECONDS));
        }
    }

    @Test
    @Timeout(60)
    void theJoinCommandIsWhatPresenceTakesForAPersonInTheConversation() throws Exception {
        var cwd = work.toRealPath().toString();
        for (var agent : List.of(DelegateAgent.CLAUDE, DelegateAgent.CODEX, DelegateAgent.PI, DelegateAgent.OPENCODE, DelegateAgent.ANTIGRAVITY)) {
            var id = "t9-" + agent.id;
            var d = finishedTaskFiles(id, Tasks.AGENT);
            if (agent != DelegateAgent.CLAUDE) Files.writeString(d.resolve("identity"), "1 " + agent.id + "\n");
            if (agent == DelegateAgent.PI) piSessionFile(d, cwd);
            if (agent == DelegateAgent.CLAUDE) claudeTranscript();
            if (agent == DelegateAgent.ANTIGRAVITY) antigravityConversation(sessionId());
            Files.writeString(d.resolve("session_id"), sessionId() + "\n");
            Files.writeString(d.resolve("cwd"), cwd + "\n");
            Files.writeString(d.resolve("prompt-1.md"), "\n  Fix the flaky test\nand say why\n");
            recordedTask("t10-cmd", Tasks.COMMAND, false);
            var entries = TaskJoin.parse(sh(TaskScripts.joinable(), ""));
            assertEquals(List.of(id), entries.stream().map(TaskJoin.Entry::id).toList(), "only agent tasks, and the other agent's was removed");
            var join = (TaskJoin.Outcome.Join) TaskJoin.resolve(entries, null);
            assertEquals(agent.id, join.entry().agent());
            assertEquals("Fix the flaky test", join.entry().instruction());

            // The agent as a person's shell runs it: its argv is the agent's own, from wherever the shell starts.
            // (bash -c's script is argv[2], and the first argument after it is still in argv: no $0 of its own.)
            var ready = home.resolve("join-ready");
            Files.deleteIfExists(ready);
            var command = agent == DelegateAgent.ANTIGRAVITY ? "agy" : agent.id;
            stub(command, "exec -a " + command + " bash -c " + JOINED_AGENT + " \"$@\"");
            var person = start(join.entry().guestCommand());
            try {
                var agentPid = joinedAgent(ready, person);
                var status = Tasks.parse(sh(TaskScripts.status(id, 0), ""));
                assertEquals("attached", status.state(), agent.id);
                assertEquals(agentPid, status.attachedPid());
                assertFalse(status.attachedTty(), "started with no terminal");
                assertNull(status.attachedLastInputAt());
                var who = Presence.parse(sh(Presence.script(""), "").lines().toList());
                // Pi's sessions belong to their directory, and its title hides the session it opened.
                if (agent != DelegateAgent.PI) assertEquals(agentPid, who.holderOf(agent, sessionId(), "/elsewhere"), "found by the session it resumes");
                assertEquals(agentPid, who.holderOf(agent, null, cwd), "and by the directory it works in");
                var again = TaskJoin.resolve(TaskJoin.parse(sh(TaskScripts.joinable(), "")), null);
                var busy = assertInstanceOf(TaskJoin.Outcome.Busy.class, again, "a second person is not let in");
                assertEquals(agentPid, busy.entry().attachedPid());
            } finally {
                stopAll(person);
            }
            Files.walk(d).sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }

    /** What agy keeps of the conversation {@code id}: its file, where agy keeps them. */
    private Path antigravityConversation(String id) throws IOException {
        var conversations = Files.createDirectories(home.resolve(".gemini/antigravity-cli/conversations"));
        return Files.writeString(conversations.resolve(id + ".db"), "");
    }

    @Test
    @Timeout(60)
    void joiningAnAntigravityTaskWhoseConversationIsGoneIsRefusedNotStartedEmpty() throws Exception {
        var id = "t15-agy";
        var d = finishedTaskFiles(id, Tasks.AGENT);
        Files.writeString(d.resolve("identity"), "1 antigravity\n");
        Files.writeString(d.resolve("session_id"), sessionId() + "\n");
        Files.writeString(d.resolve("cwd"), work.toRealPath() + "\n");
        var conversation = antigravityConversation(sessionId());
        var ready = home.resolve("join-ready");
        stub("agy", "exec -a agy bash -c " + JOINED_AGENT + " \"$@\"");
        var join = (TaskJoin.Outcome.Join) TaskJoin.resolve(TaskJoin.parse(sh(TaskScripts.joinable(), "")), id);
        Files.delete(conversation);
        var refused = joinAs(join.entry().guestCommand());
        assertEquals(1, refused.exit(), refused.stderr().toString());
        assertTrue(refused.stderr().contains("its Antigravity CLI conversation is gone"), refused.stderr().toString());
        assertFalse(Files.exists(ready), "agy never started");
    }

    /** The folder Pi keeps {@code cwd}'s sessions in, as the guest derives it. */
    private String piProjectSessions(String cwd) throws Exception {
        return sh("c=" + ExecScript.quote(cwd) + "; " + TaskScripts.PI_PROJECT_SESSIONS, "");
    }

    /** What Claude Code leaves for the session {@link #sessionId()}: its transcript, where it keeps them. */
    private Path claudeTranscript() throws IOException {
        var project = Files.createDirectories(home.resolve(".claude/projects/-work"));
        return Files.writeString(project.resolve(sessionId() + ".jsonl"), "{}\n");
    }

    @Test
    @Timeout(60)
    void joiningAClaudeTaskWhoseTranscriptIsGoneIsRefused() throws Exception {
        var id = "t14-abc";
        var d = finishedTaskFiles(id, Tasks.AGENT);
        Files.writeString(d.resolve("session_id"), sessionId() + "\n");
        Files.writeString(d.resolve("cwd"), work.toRealPath() + "\n");
        var transcript = claudeTranscript();
        var ready = home.resolve("join-ready");
        stub("claude", "exec -a claude bash -c " + JOINED_AGENT + " \"$@\"");
        var join = (TaskJoin.Outcome.Join) TaskJoin.resolve(TaskJoin.parse(sh(TaskScripts.joinable(), "")), id);
        Files.delete(transcript);
        var refused = joinAs(join.entry().guestCommand());
        assertEquals(1, refused.exit(), refused.stderr().toString());
        assertTrue(refused.stderr().contains("its Claude Code conversation is gone"), refused.stderr().toString());
        assertFalse(Files.exists(ready), "Claude Code never started");
    }

    /** What Pi leaves for the session run 1 opened in {@code cwd}: its start in {@code d}, its file where Pi keeps it. */
    private Path piSessionFile(Path d, String cwd) throws IOException {
        Files.writeString(d.resolve("session_started"), "2026-10-30T12:19:25.667Z");
        var project = Files.createDirectories(home.resolve(".pi/agent/sessions/--" + cwd.substring(1).replace('/', '-') + "--"));
        return Files.writeString(project.resolve("2026-10-30T12-19-25-667Z_" + sessionId() + ".jsonl"), "{}\n");
    }

    @Test
    @Timeout(60)
    void joiningAPiTaskWhoseSessionIsGoneIsRefusedNotStartedEmpty() throws Exception {
        var cwd = work.toRealPath().toString();
        var id = "t13-pi";
        var d = finishedTaskFiles(id, Tasks.AGENT);
        Files.writeString(d.resolve("identity"), "1 pi\n");
        Files.writeString(d.resolve("session_id"), sessionId() + "\n");
        Files.writeString(d.resolve("cwd"), cwd + "\n");
        var file = piSessionFile(d, cwd);
        var ready = home.resolve("join-ready");
        stub("pi", "exec -a pi bash -c " + JOINED_AGENT + " \"$@\"");
        var join = (TaskJoin.Outcome.Join) TaskJoin.resolve(TaskJoin.parse(sh(TaskScripts.joinable(), "")), id);

        // Pi looks only in the cwd's own folder: the same session filed under another project is not this one.
        var elsewhere = Files.createDirectories(home.resolve(".pi/agent/sessions/--home-someone-other-project--"));
        Files.move(file, elsewhere.resolve(file.getFileName()));
        var misplaced = joinAs(join.entry().guestCommand());
        assertEquals(1, misplaced.exit(), misplaced.stderr().toString());
        assertTrue(misplaced.stderr().contains("its Pi session file is gone"), misplaced.stderr().toString());
        assertFalse(Files.exists(ready), "Pi never started");
        Files.move(elsewhere.resolve(file.getFileName()), file);
        // Pi's own derivation of that folder (getDefaultSessionDirPath in Pi 1.4.0).
        assertEquals("--home-a-b-c-d--", piProjectSessions("/home/a/b:c\\d"));

        // Gone, or replaced by a session Pi created under the same id since: either way not this conversation.
        Files.delete(file);
        for (var replacement : List.of("", "2026-10-31T08-00-00-000Z_" + sessionId() + ".jsonl")) {
            if (!replacement.isEmpty()) Files.writeString(file.resolveSibling(replacement), "{}\n");
            var refused = joinAs(join.entry().guestCommand());
            assertEquals(1, refused.exit(), refused.stderr().toString());
            assertTrue(refused.stderr().contains("its Pi session file is gone"), refused.stderr().toString());
            assertFalse(Files.exists(ready), "Pi never started");
        }
        Files.delete(d.resolve("session_started"));
        var unrecorded = joinAs(join.entry().guestCommand());
        assertEquals(1, unrecorded.exit());
        assertTrue(unrecorded.stderr().contains("its Pi session was never recorded"), unrecorded.stderr().toString());
        assertFalse(Files.exists(ready));
    }

    @Test
    @Timeout(60)
    void thePiJoinGuardExpandsALeadingTildeInPisDirectoriesAsPiDoes() throws Exception {
        var cwd = work.toRealPath().toString();
        var id = "t14-pi";
        var d = finishedTaskFiles(id, Tasks.AGENT);
        Files.writeString(d.resolve("identity"), "1 pi\n");
        Files.writeString(d.resolve("session_id"), sessionId() + "\n");
        Files.writeString(d.resolve("cwd"), cwd + "\n");
        Files.writeString(d.resolve("session_started"), "2026-10-30T12:19:25.667Z");
        var name = "2026-10-30T12-19-25-667Z_" + sessionId() + ".jsonl";
        var project = piProjectSessions(cwd);
        var ready = home.resolve("join-ready");
        stub("pi", "exec -a pi bash -c " + JOINED_AGENT + " \"$@\"");
        var join = (TaskJoin.Outcome.Join) TaskJoin.resolve(TaskJoin.parse(sh(TaskScripts.joinable(), "")), id);
        // Each value, where Pi 1.4.0 (normalizePath) then keeps the session: ~ alone or a leading ~/ is the home.
        var cases = new java.util.LinkedHashMap<Map<String, String>, Path>();
        cases.put(Map.of("PI_CODING_AGENT_DIR", "~/my agent"), home.resolve("my agent/sessions").resolve(project));
        cases.put(Map.of("PI_CODING_AGENT_DIR", "~"), home.resolve("sessions").resolve(project));
        cases.put(Map.of("PI_CODING_AGENT_SESSION_DIR", "~/flat"), home.resolve("flat"));
        cases.put(Map.of("PI_CODING_AGENT_SESSION_DIR", "~/flat", "PI_CODING_AGENT_DIR", "~/unused"), home.resolve("flat"));
        cases.put(Map.of("PI_CODING_AGENT_SESSION_DIR", "", "PI_CODING_AGENT_DIR", ""), home.resolve(".pi/agent/sessions").resolve(project));
        for (var c : cases.entrySet()) {
            var file = Files.writeString(Files.createDirectories(c.getValue()).resolve(name), "{}\n");
            Files.deleteIfExists(ready);
            var joined = joinAs(join.entry().guestCommand(), c.getKey());
            assertEquals(0, joined.exit(), c.getKey() + ": " + joined.stderr().toString());
            assertTrue(Files.exists(ready), c.getKey() + ": Pi started");
            Files.delete(file);
        }
        // ~user is not the home to Pi: the same file under the home does not count for it.
        Files.writeString(Files.createDirectories(home.resolve("x/sessions").resolve(project)).resolve(name), "{}\n");
        Files.deleteIfExists(ready);
        var refused = joinAs(join.entry().guestCommand(), Map.of("PI_CODING_AGENT_DIR", "~nobody/x"));
        assertEquals(1, refused.exit(), refused.stderr().toString());
        assertFalse(Files.exists(ready));
    }

    @Test
    @Timeout(60)
    void theJoinChecksAgainInTheShellThatStartsTheAgent() throws Exception {
        var cwd = work.toRealPath().toString();
        var id = "t11-join";
        var d = finishedTaskFiles(id, Tasks.AGENT);
        Files.writeString(d.resolve("session_id"), sessionId() + "\n");
        claudeTranscript();
        Files.writeString(d.resolve("cwd"), cwd + "\n");
        var join = (TaskJoin.Outcome.Join) TaskJoin.resolve(TaskJoin.parse(sh(TaskScripts.joinable(), "")), id);
        var ready = home.resolve("join-ready");
        stub("claude", "exec -a claude bash -c " + JOINED_AGENT + " \"$@\"");

        // A send_message turn launched after the read: its unit runs, and current still names the finished run,
        // as between systemd-run and current being written. Any run of the task counts, not only the next.
        for (var run : List.of("2", "4")) {
            sh("systemd-run --unit=" + TaskScripts.unit(id, run) + " -- sleep 300", "");
            var refused = joinAs(join.entry().guestCommand());
            assertEquals(1, refused.exit(), refused.stderr().toString());
            assertTrue(refused.stderr().contains("isx: a run of it is going, so not joining t11-join."), refused.stderr().toString());
            assertFalse(Files.exists(ready), "the agent never started");
            sh("kill -TERM -- -" + Files.readString(home.resolve("units/" + TaskScripts.unit(id, run))).strip(), "");
        }
        sh("systemd-run --unit=" + TaskScripts.unit("t12-other", "1") + " -- sleep 300", "");
        // Another task's run is not this one's; the person who resumed this session from elsewhere is.
        var elsewhere = new ProcessBuilder("bash", "-c", "exec -a claude bash -c 'while read -r line; do :; done' --resume " + sessionId())
                .directory(home.toFile());
        elsewhere.environment().remove(TaskScripts.TASK_ENV);
        var resumer = elsewhere.start();
        try {
            dev.incusspawn.util.Eventually.holdsWithin(java.time.Duration.ofSeconds(5), () -> Presence.parse(sh(Presence.script(""), "").lines().toList()).holderOf(DelegateAgent.CLAUDE, sessionId(), "/x") != null);
            var held = joinAs(join.entry().guestCommand());
            assertEquals(1, held.exit(), held.stderr().toString());
            assertTrue(held.stderr().contains("a person is already in its conversation (agent pid " + resumer.pid() + ")"), held.stderr().toString());
        } finally {
            resumer.destroy();
            assertTrue(resumer.waitFor(5, TimeUnit.SECONDS));
        }

        // Nothing in the way: the first person gets in; a second one, who read before the first started, does not.
        var first = start(join.entry().guestCommand());
        try {
            var agentPid = joinedAgent(ready, first);
            Files.delete(ready);
            var second = joinAs(join.entry().guestCommand());
            assertEquals(1, second.exit(), second.stderr().toString());
            assertTrue(second.stderr().contains("a person is already in its conversation (agent pid " + agentPid + ")"), second.stderr().toString());
            assertFalse(Files.exists(ready));
        } finally {
            stopAll(first);
        }

        sh("kill -TERM -- -" + Files.readString(home.resolve("units/" + TaskScripts.unit("t12-other", "1"))).strip(), "");
        stub("systemctl", "exit 1"); // systemd cannot be asked: that is not "nothing is running"
        var unknown = joinAs(join.entry().guestCommand());
        assertEquals(1, unknown.exit(), unknown.stderr().toString());
        assertTrue(unknown.stderr().contains("systemd cannot say whether a run is going"), unknown.stderr().toString());
        assertFalse(Files.exists(ready));
    }

    @Test
    @Timeout(60)
    void anAttachedAgentOnATerminalReportsWhenItLastHadInput() throws Exception {
        assumeTrue(new java.io.File("/usr/bin/script").canExecute(), "script (util-linux) gives the agent a pty");
        var id = "t11-tty";
        var d = finishedTaskFiles(id, Tasks.AGENT);
        Files.writeString(d.resolve("session_id"), sessionId() + "\n");
        claudeTranscript();
        Files.writeString(d.resolve("cwd"), work.toRealPath() + "\n");
        stub("claude", "exec -a claude bash -c " + JOINED_AGENT + " \"$@\"");
        // The person's agent on a pty of its own, as isx shell gives it.
        var person = start("exec script -qfec 'claude --resume " + sessionId() + "' /dev/null");
        try {
            var agentPid = joinedAgent(home.resolve("join-ready"), person);
            var status = Tasks.parse(sh(TaskScripts.status(id, 0), ""));
            assertEquals("attached", status.state());
            assertEquals(agentPid, status.attachedPid());
            assertTrue(status.attachedTty());
            assertNotNull(status.attachedLastInputAt(), "its pty's access time");
            var age = java.time.Duration.between(status.attachedLastInputAt(), java.time.Instant.now());
            assertTrue(age.abs().toMinutes() < 5, "the pty was made just now: " + status.attachedLastInputAt());
            assertTrue(Presence.parse(sh(Presence.script(""), "").lines().toList()).attended(), "a person on a terminal");
        } finally {
            stopAll(person);
        }
    }

    @Test
    @Timeout(60)
    void aReclaimEndsTheHolderWithSighupAndRecordsWhoTookItBack() throws Exception {
        var id = "t15-take";
        var d = finishedTaskFiles(id, Tasks.AGENT);
        Files.writeString(d.resolve("session_id"), sessionId() + "\n");
        claudeTranscript();
        Files.writeString(d.resolve("cwd"), work.toRealPath() + "\n");
        assertEquals(Reclaim.Outcome.NONE, Reclaim.parse(sh(Reclaim.script(id, DelegateAgent.CLAUDE, "me", null, 1), "")).outcome());
        assertFalse(Files.exists(d.resolve(Reclaim.RECORD)), "nothing to record");

        var ready = home.resolve("join-ready");
        stub("claude", "exec -a claude bash -c " + JOINED_AGENT + " \"$@\"");
        var join = (TaskJoin.Outcome.Join) TaskJoin.resolve(TaskJoin.parse(sh(TaskScripts.joinable(), "")), id);
        var person = start(join.entry().guestCommand());
        try {
            var agentPid = joinedAgent(ready, person);
            assertEquals("attached", Tasks.parse(sh(TaskScripts.status(id, 0), "")).state());
            // Not the agent the person was shown: nothing is signalled.
            var other = Reclaim.parse(sh(Reclaim.script(id, DelegateAgent.CLAUDE, "me", agentPid + 1, 1), ""));
            assertEquals(new Reclaim(Reclaim.Outcome.OTHER, agentPid), other);
            assertTrue(ProcessHandle.of(agentPid).isPresent());
            // Another kind of agent's task is not this one's to reclaim.
            assertEquals(Reclaim.Outcome.NONE, Reclaim.parse(sh(Reclaim.script(id, DelegateAgent.CODEX, "me", null, 1), "")).outcome());

            var reclaimed = Reclaim.parse(sh(Reclaim.script(id, DelegateAgent.CLAUDE, "isx shell --take", agentPid, 5), ""));
            assertEquals(new Reclaim(Reclaim.Outcome.RECLAIMED, agentPid), reclaimed);
            assertTrue(person.waitFor(5, TimeUnit.SECONDS), "the person's join ended with its agent");
            assertEquals("finished", Tasks.parse(sh(TaskScripts.status(id, 0), "")).state());
            var record = Files.readString(d.resolve(Reclaim.RECORD));
            assertTrue(record.matches("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d:\\d\\dZ pid " + agentPid + " by isx shell --take\n"), record);
        } finally {
            stopAll(person);
        }
    }

    @Test
    @Timeout(60)
    void aReclaimSendsNothingHarderThanSighupAndNeverSignalsARun() throws Exception {
        var id = "t16-take";
        var d = finishedTaskFiles(id, Tasks.AGENT);
        Files.writeString(d.resolve("session_id"), sessionId() + "\n");
        claudeTranscript();
        Files.writeString(d.resolve("cwd"), work.toRealPath() + "\n");
        var ready = home.resolve("join-ready");
        // An agent that ignores SIGHUP.
        stub("claude", "exec -a claude bash -c 'trap \"\" HUP; echo $$ > \"$HOME/join-ready\"; while read -r line; do :; done' \"$@\"");
        var join = (TaskJoin.Outcome.Join) TaskJoin.resolve(TaskJoin.parse(sh(TaskScripts.joinable(), "")), id);
        var person = start(join.entry().guestCommand());
        try {
            var agentPid = joinedAgent(ready, person);
            var refused = Reclaim.parse(sh(Reclaim.script(id, DelegateAgent.CLAUDE, "me", null, 1), ""));
            assertEquals(new Reclaim(Reclaim.Outcome.ALIVE, agentPid), refused);
            assertTrue(ProcessHandle.of(agentPid).isPresent(), "still there: nothing harder was sent");
            assertEquals("attached", Tasks.parse(sh(TaskScripts.status(id, 0), "")).state());
            assertTrue(refused.refusal(id).contains("harder signal"), refused.refusal(id));
        } finally {
            stopAll(person);
        }
        // A run of the task is going: that is not a person's, and is never signalled.
        sh("systemd-run --unit=" + TaskScripts.unit(id, "2") + " -- sleep 300", "");
        try {
            assertEquals(Reclaim.Outcome.RUNNING, Reclaim.parse(sh(Reclaim.script(id, DelegateAgent.CLAUDE, "me", null, 1), "")).outcome());
        } finally {
            sh("kill -TERM -- -" + Files.readString(home.resolve("units/" + TaskScripts.unit(id, "2"))).strip(), "");
        }
    }

    @Test
    void anAgentInTheDirectoryResumingAnotherSessionDoesNotHoldTheConversation() {
        var other = Presence.parse(List.of("claude 72 /w", "resume 72 0b7d1e2a-3c4f-4a5b-8c6d-7e8f9a0b1c2d"));
        assertNull(other.holderOf(DelegateAgent.CLAUDE, "this-session", "/w"), "a person's other conversation");
        assertEquals(72L, other.holderOf(DelegateAgent.CLAUDE, null, "/w"), "with no session to compare, the directory decides");
        assertEquals(72L, other.holderOf(DelegateAgent.CLAUDE, "0b7d1e2a-3c4f-4a5b-8c6d-7e8f9a0b1c2d", "/elsewhere"));
        assertEquals(72L, Presence.parse(List.of("claude 72 /w")).holderOf(DelegateAgent.CLAUDE, "this-session", "/w"),
                "one resuming nothing there could pick this conversation up");
        // A search term or a name for the picker is not another session's ID: the picker can pick this conversation.
        assertEquals(72L, Presence.parse(List.of("claude 72 /w", "resume 72 fix")).holderOf(DelegateAgent.CLAUDE, "this-session", "/w"));
        assertNull(Presence.parse(List.of("opencode 72 /w", "resume 72 ses_abc")).holderOf(DelegateAgent.OPENCODE, "ses_mine", "/w"));
        assertEquals(72L, Presence.parse(List.of("codex 72 /w", "resume 72 fix")).holderOf(DelegateAgent.CODEX, "this-session", "/w"));
    }

    @Test
    @Timeout(60)
    void aPickerSearchOrAnEmptyResumeInTheDirectoryStillHoldsTheConversation() throws Exception {
        var cwd = work.toRealPath().toString();
        var id = "t18-pick";
        var d = finishedTaskFiles(id, Tasks.AGENT);
        Files.writeString(d.resolve("session_id"), sessionId() + "\n");
        claudeTranscript();
        Files.writeString(d.resolve("cwd"), cwd + "\n");
        // claude --resume fix opens the picker on "fix", from where this task's conversation can be picked.
        for (var args : List.of("--resume fix", "--resume=")) {
            var pb = sighupEnds("exec -a claude bash -c 'while read -r line; do :; done' " + args).directory(work.toFile());
            pb.environment().remove(TaskScripts.TASK_ENV);
            var person = pb.start();
            try {
                var status = dev.incusspawn.util.Eventually.poll("the task to attach", java.time.Duration.ofSeconds(5), () -> {
                    var s = Tasks.parse(sh(TaskScripts.status(id, 0), ""));
                    return "attached".equals(s.state()) ? s : null;
                });
                assertEquals("attached", status.state(), args);
                assertEquals(person.pid(), status.attachedPid(), args);
                // The guest's twin agrees: the reclaim finds the same holder.
                assertEquals(new Reclaim(Reclaim.Outcome.RECLAIMED, person.pid()),
                        Reclaim.parse(sh(Reclaim.script(id, DelegateAgent.CLAUDE, "me", person.pid(), 5), "")), args);
                assertTrue(person.waitFor(5, TimeUnit.SECONDS), args);
            } finally {
                person.destroy();
            }
        }
    }

    @Test
    @Timeout(60)
    void aReclaimLeavesAPersonsOtherConversationInTheDirectoryAlone() throws Exception {
        var cwd = work.toRealPath().toString();
        var id = "t17-other";
        var d = finishedTaskFiles(id, Tasks.AGENT);
        Files.writeString(d.resolve("session_id"), sessionId() + "\n");
        claudeTranscript();
        Files.writeString(d.resolve("cwd"), cwd + "\n");
        // A person's claude in the task's directory, on a conversation of their own.
        var pb = sighupEnds("exec -a claude bash -c 'while read -r line; do :; done' --resume 0b7d1e2a-3c4f-4a5b-8c6d-7e8f9a0b1c2d")
                .directory(work.toFile());
        pb.environment().remove(TaskScripts.TASK_ENV);
        var other = pb.start();
        try {
            dev.incusspawn.util.Eventually.holdsWithin(java.time.Duration.ofSeconds(5), () -> Presence.parse(sh(Presence.script(""), "").lines().toList()).holderOf(DelegateAgent.CLAUDE, "0b7d1e2a-3c4f-4a5b-8c6d-7e8f9a0b1c2d", "/x") != null);
            assertEquals("finished", Tasks.parse(sh(TaskScripts.status(id, 0), "")).state(), "not attached");
            assertEquals(Reclaim.Outcome.NONE, Reclaim.parse(sh(Reclaim.script(id, DelegateAgent.CLAUDE, "me", null, 1), "")).outcome());
            assertTrue(other.isAlive(), "never signalled");
            // --resume with no value opens the picker, which can pick this conversation: an option after it is no session.
            var picker = new ProcessBuilder("bash", "-c", "exec -a claude bash -c 'while read -r line; do :; done' --resume --model opus")
                    .directory(work.toFile());
            picker.environment().remove(TaskScripts.TASK_ENV);
            var choosing = picker.start();
            try {
                var held = dev.incusspawn.util.Eventually.poll("the conversation's holder", java.time.Duration.ofSeconds(5),
                        () -> Presence.parse(sh(Presence.script(""), "").lines().toList()).holderOf(DelegateAgent.CLAUDE, sessionId(), cwd));
                assertEquals(choosing.pid(), held);
            } finally {
                choosing.destroy();
                assertTrue(choosing.waitFor(5, TimeUnit.SECONDS));
            }
            // The join guard, which runs the same guest rule, lets a person in.
            var ready = home.resolve("join-ready");
            stub("claude", "exec -a claude bash -c " + JOINED_AGENT + " \"$@\"");
            var join = assertInstanceOf(TaskJoin.Outcome.Join.class, TaskJoin.resolve(TaskJoin.parse(sh(TaskScripts.joinable(), "")), id));
            var person = start(join.entry().guestCommand());
            try {
                var agentPid = joinedAgent(ready, person);
                // Now the joined agent holds it, ahead of the other conversation in probe order or not.
                assertEquals(new Reclaim(Reclaim.Outcome.RECLAIMED, agentPid),
                        Reclaim.parse(sh(Reclaim.script(id, DelegateAgent.CLAUDE, "me", null, 5), "")));
                assertTrue(other.isAlive(), "the other conversation is untouched");
            } finally {
                stopAll(person);
            }
        } finally {
            other.destroy();
            assertTrue(other.waitFor(5, TimeUnit.SECONDS));
        }
    }

    @Test
    @Timeout(60)
    void anotherKindOfAgentInTheDirectoryDoesNotHoldTheConversation() throws Exception {
        var cwd = work.toRealPath().toString();
        var id = "t11-kind";
        var d = finishedTaskFiles(id, Tasks.AGENT);
        Files.writeString(d.resolve("session_id"), sessionId() + "\n");
        claudeTranscript();
        Files.writeString(d.resolve("cwd"), cwd + "\n");
        var ready = home.resolve("join-ready");
        stub("claude", "exec -a claude bash -c " + JOINED_AGENT + " \"$@\"");
        // A person's codex working in the task's directory: it cannot resume a Claude conversation.
        var codex = new ProcessBuilder("bash", "-c", "exec -a codex bash -c 'while read -r line; do :; done'").directory(work.toFile());
        codex.environment().remove(TaskScripts.TASK_ENV);
        var other = codex.start();
        try {
            dev.incusspawn.util.Eventually.holdsWithin(java.time.Duration.ofSeconds(5), () -> Presence.parse(sh(Presence.script(""), "").lines().toList()).holderOf(DelegateAgent.CODEX, null, cwd) != null);
            assertEquals("finished", Tasks.parse(sh(TaskScripts.status(id, 0), "")).state(), "not attached");
            var join = assertInstanceOf(TaskJoin.Outcome.Join.class, TaskJoin.resolve(TaskJoin.parse(sh(TaskScripts.joinable(), "")), id));
            var person = start(join.entry().guestCommand());
            try {
                joinedAgent(ready, person);
            } finally {
                stopAll(person);
            }
        } finally {
            other.destroy();
            assertTrue(other.waitFor(5, TimeUnit.SECONDS));
        }
    }

    @Test
    @Timeout(60)
    void aRunAndAJoinedAgentNeverBothHoldTheConversation() throws Exception {
        var cwd = work.toRealPath().toString();
        var id = "t13-lock";
        var d = finishedTaskFiles(id, Tasks.AGENT);
        Files.writeString(d.resolve("session_id"), sessionId() + "\n");
        claudeTranscript();
        Files.writeString(d.resolve("cwd"), cwd + "\n");
        var join = (TaskJoin.Outcome.Join) TaskJoin.resolve(TaskJoin.parse(sh(TaskScripts.joinable(), "")), id);
        var ready = home.resolve("join-ready");

        // The join first: a turn send_message starts after its checks, but before the person's agent is
        // there to be seen, does not run beside it.
        stub("claude", "exec -a claude bash -c " + JOINED_AGENT + " \"$@\"");
        var person = start(join.entry().guestCommand());
        try {
            joinedAgent(ready, person);
            Files.delete(ready);
            Files.writeString(d.resolve("current"), "2\n");
            sh(TaskScripts.launch(id, 2, Tasks.AGENT, TaskScripts.agentRun(id, 2, cwd, Tasks.Profile.NONE)), "go on");
            var status = awaitFinished(id);
            assertEquals(TaskScripts.CONVERSATION_TAKEN, status.exit());
            assertTrue(Files.readString(d.resolve("stderr-2.log")).contains("a person is in this conversation"), "the run says why");
            assertFalse(Files.exists(ready), "the turn's agent never started");
        } finally {
            stopAll(person);
        }

        // The run first: a join whose checks passed before it, refused when it comes to start, and the
        // host learns of the refusal through the nonce.
        var locked = home.resolve("run-locked");
        var holder = start("D=" + TaskScripts.dir(id) + "; " + TaskScripts.CONVERSATION_LOCK + "bash -c ': > \"$HOME/run-locked\"; sleep 300'");
        try {
            Eventually.holdsWithin(Duration.ofSeconds(5), () -> !(!Files.exists(locked) && holder.isAlive()));
            assertTrue(Files.exists(locked), "the run did not take the lock");
            var nonce = TaskJoin.nonce();
            var refused = joinAs(join.entry().guestCommand(nonce));
            assertEquals(1, refused.exit(), refused.stderr().toString());
            assertTrue(refused.stderr().contains("a run of it, or another person, took its conversation first"), refused.stderr().toString());
            assertFalse(Files.exists(ready));
            assertEquals("a run of it, or another person, took its conversation first\n", sh(TaskScripts.joinRefusal(id, nonce), ""));
            assertEquals("", sh(TaskScripts.joinRefusal(id, nonce), ""), "read once");
        } finally {
            stopAll(holder);
        }
        assertEquals("", sh(TaskScripts.joinRefusal(id, TaskJoin.nonce()), ""), "a join that was not refused leaves nothing");
    }

    /**
     * A joined agent's stand-in: writes its pid where the test waits for it, then waits on stdin. Its
     * argv is the agent's own (bash -c's script is argv[2]; the first argument after it is still in argv).
     */
    private static final String JOINED_AGENT = "'echo $$ > \"$HOME/join-ready\"; while read -r line; do :; done'";

    /** The pid the {@link #JOINED_AGENT} {@code person} started reported, once it has. */
    private static long joinedAgent(Path ready, Process person) throws Exception {
        Eventually.holdsWithin(Duration.ofSeconds(5), () -> !((!Files.exists(ready) || Files.readString(ready).isBlank()) && person.isAlive()));
        assertTrue(Files.exists(ready) && !Files.readString(ready).isBlank(), "the joined agent did not start");
        return Long.parseLong(Files.readString(ready).strip());
    }

    /**
     * Stop {@code p} and what it started (a join's flock and agent are its children), and wait for
     * all of them: a flock still exiting holds the conversation's lock from the next step.
     */
    private static void stopAll(Process p) throws Exception {
        var started = p.descendants().toList();
        started.forEach(ProcessHandle::destroy);
        p.destroy();
        assertTrue(p.waitFor(5, TimeUnit.SECONDS));
        for (var child : started) child.onExit().get(5, TimeUnit.SECONDS);
    }

    private record Joined(int exit, String stderr) {}

    /**
     * {@code command} in bash, with SIGHUP back at its default, as a guest process started by
     * {@code incus exec} has it. A test run under {@code nohup} would otherwise hand its ignore down,
     * and a non-interactive shell cannot undo a signal ignored when it started, so a stand-in agent
     * would outlive a reclaim's SIGHUP (#2338). {@code env} execs, so the process keeps its pid.
     * An {@code env} without {@code --default-signal} (before GNU coreutils 8.31, or busybox) starts
     * plain bash instead, so every test using it still runs there.
     */
    private static ProcessBuilder sighupEnds(String command) {
        return RESET_SIGHUP
                ? new ProcessBuilder("env", "--default-signal=HUP", "bash", "-c", command)
                : new ProcessBuilder("bash", "-c", command);
    }

    private static final boolean RESET_SIGHUP = canResetSighup();

    /** Whether this {@code env} has {@code --default-signal}, as {@code BuildInterruptTest} asks for SIGINT. */
    private static boolean canResetSighup() {
        try {
            return new ProcessBuilder("env", "--default-signal=HUP", "true").redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor() == 0;
        } catch (IOException e) {
            return false;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    /** {@code command} as a person's {@code isx shell} runs it, with no terminal and nothing on stdin. */
    private Process start(String command) throws IOException {
        return start(command, Map.of());
    }

    /** {@link #start}, with {@code env} set after the defaults are cleared. */
    private Process start(String command, Map<String, String> env) throws IOException {
        var pb = sighupEnds(here(command)).directory(home.toFile());
        pb.environment().put("HOME", home.toString());
        pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        pb.environment().remove(TaskScripts.TASK_ENV);
        // Pi's session locations: the default one under this test's home.
        pb.environment().remove("PI_CODING_AGENT_DIR");
        pb.environment().remove("PI_CODING_AGENT_SESSION_DIR");
        pb.environment().putAll(env);
        return pb.start();
    }

    /** {@link #start}, waited for: how a refused join ends. */
    private Joined joinAs(String command) throws Exception {
        return joinAs(command, Map.of());
    }

    private Joined joinAs(String command, Map<String, String> env) throws Exception {
        var p = start(command, env);
        p.getOutputStream().close();
        if (!p.waitFor(20, TimeUnit.SECONDS)) {
            p.destroyForcibly();
            throw new AssertionError("the join neither refused nor started");
        }
        return new Joined(p.exitValue(), new String(p.getErrorStream().readAllBytes(), StandardCharsets.UTF_8));
    }

    /** A sleeping process with Codex's argv, ready before the probe scans /proc. */
    private Process codexPresence(List<String> args, boolean launcher, boolean managed) throws Exception {
        var ready = home.resolve("presence-ready");
        Files.deleteIfExists(ready);
        var command = new java.util.ArrayList<String>();
        if (launcher) {
            assumeNode();
            var script = home.resolve("codex-presence.cjs");
            Files.writeString(script, "require('node:fs').writeFileSync(process.env.CODEX_PRESENCE_READY, 'ready'); setTimeout(() => {}, 30000);");
            command.addAll(List.of("node", script.toString()));
        } else {
            // bash's -c is also a Codex option taking one value; the rest of argv is exact.
            command.addAll(List.of("bash", "-c", "exec -a codex bash -c ': > \"$CODEX_PRESENCE_READY\"; while read -r line; do :; done' \"$@\"", "presence"));
        }
        command.addAll(args);
        var pb = new ProcessBuilder(command).directory(home.toFile());
        pb.environment().put("CODEX_PRESENCE_READY", ready.toString());
        if (managed) pb.environment().put(TaskScripts.TASK_ENV, "another-task");
        else pb.environment().remove(TaskScripts.TASK_ENV);
        var proc = pb.start();
        Eventually.holdsWithin(Duration.ofSeconds(5), () -> !(!Files.exists(ready) && proc.isAlive()));
        if (!Files.exists(ready)) {
            proc.destroyForcibly();
            throw new AssertionError("Codex presence stand-in did not start: " + args);
        }
        return proc;
    }
}
