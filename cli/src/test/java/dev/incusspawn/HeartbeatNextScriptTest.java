package dev.incusspawn;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * GitHub runs a scheduled heartbeat hours late, so each heartbeat run starts the next itself (#3276).
 * The chain must neither stop while it can go on, which leaves the project's runner without routed
 * jobs until the schedule runs, nor fork into many, which would each take the runner every turn.
 */
class HeartbeatNextScriptTest {

    private static final Path SCRIPT = Path.of("../.github/scripts/heartbeat-next.sh").toAbsolutePath();
    private static final String DISPATCH = "workflow run mac-heartbeat.yml -R Sanne/incus-spawn --ref main -f chained=true";
    private static final long ME = 500;

    @Test
    void aRunStartsTheNextOnMainWhenNoNewerRunIsGoing(@TempDir Path dir) throws Exception {
        assumeTrue(RunnerRouteScriptTest.onPath("jq"), "jq applies the script's --jq filter as gh would");
        var result = run(dir, runs(run(ME - 1, "in_progress"), run(ME, "in_progress"), run(ME + 1, "completed")), "exit 0");
        assertEquals(0, result.exit(), result.output());
        assertEquals(List.of(DISPATCH), dispatches(dir));
    }

    @Test
    void aNewerRunStillGoingCarriesOnAlone(@TempDir Path dir) throws Exception {
        assumeTrue(RunnerRouteScriptTest.onPath("jq"), "jq applies the script's --jq filter as gh would");
        for (var status : List.of("queued", "in_progress", "pending", "waiting")) {
            var result = run(dir, runs(run(ME + 7, status), run(ME, "in_progress")), "exit 0");
            assertEquals(0, result.exit(), result.output());
            assertEquals(List.of(), dispatches(dir), status + ": two chains would each take the runner every turn");
        }
    }

    @Test
    void aRunThatCannotAskGitHubStartsTheNextAnyway(@TempDir Path dir) throws Exception {
        var result = run(dir, null, "exit 0");
        assertEquals(0, result.exit(), result.output());
        assertEquals(List.of(DISPATCH), dispatches(dir), "a second chain ends at its next turn; a stopped one waits hours");
    }

    @Test
    void aDispatchThatKeepsFailingIsTriedThriceAndFailsTheStep(@TempDir Path dir) throws Exception {
        var result = run(dir, null, "exit 1");
        assertEquals(1, result.exit(), result.output());
        assertEquals(List.of(DISPATCH, DISPATCH, DISPATCH), dispatches(dir));
        assertTrue(result.output().contains("::warning::"), result.output());
    }

    private record Result(int exit, String output) {}

    private static String run(long id, String status) {
        return "{\"id\":" + id + ",\"status\":\"" + status + "\"}";
    }

    private static String runs(String... runs) {
        return "{\"workflow_runs\":[" + String.join(",", runs) + "]}";
    }

    private static List<String> dispatches(Path dir) throws Exception {
        var calls = dir.resolve("calls");
        return Files.exists(calls)
                ? Files.readAllLines(calls).stream().filter(c -> c.startsWith("workflow ")).toList()
                : List.of();
    }

    /** {@code gh api} answers {@code json} through the script's --jq filter, or fails when null; {@code gh workflow run} runs {@code dispatch}. */
    private static Result run(Path dir, String json, String dispatch) throws Exception {
        var bin = Files.createDirectories(dir.resolve("bin"));
        Files.deleteIfExists(dir.resolve("calls"));
        var api = json == null ? "exit 1" : "while [ $# -gt 0 ]; do [ \"$1\" = --jq ] && { jq -r \"$2\" '"
                + Files.writeString(dir.resolve("runs.json"), json) + "'; exit; }; shift; done; exit 1";
        Files.writeString(bin.resolve("gh"), "#!/bin/bash\necho \"$*\" >> '" + dir.resolve("calls") + "'\ncase \"$1\" in\napi) "
                + api + " ;;\nworkflow) " + dispatch + " ;;\nesac\n");
        bin.resolve("gh").toFile().setExecutable(true);
        var builder = new ProcessBuilder("bash", "--norc", "--noprofile", SCRIPT.toString(), "mac-heartbeat.yml")
                .redirectErrorStream(true);
        builder.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        builder.environment().put("GITHUB_REPOSITORY", "Sanne/incus-spawn");
        builder.environment().put("GITHUB_RUN_ID", Long.toString(ME));
        builder.environment().put("HEARTBEAT_NEXT_PAUSE", "0");
        var process = builder.start();
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(30, TimeUnit.SECONDS));
        return new Result(process.exitValue(), output);
    }
}
