package dev.incusspawn;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.yaml.JqYaml;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * test-integration.yml runs the jobs a pull request's change can affect (#3245): {@code changes} reads the
 * files the PR's merge changes and says whether the unit jobs and every job are needed, and
 * {@code ci-result} is the one check that says whether every needed job passed. This holds the selection,
 * which may skip a job only for a path a list names, the summary, and that every job is classified, so a
 * new job cannot fall outside the check.
 */
class CiSelectionWorkflowTest {

    private static final Path ROOT = Path.of("..");
    private static final Path WORKFLOW = ROOT.resolve(".github/workflows/test-integration.yml");
    private static final Path CHANGES = ROOT.resolve(".github/scripts/ci-changes.sh").toAbsolutePath();
    private static final Path RESULT = ROOT.resolve(".github/scripts/ci-result.sh").toAbsolutePath();
    private static final String PUSH_GUARD =
            "github.event_name != 'push' || github.ref_name == 'main' || github.event.repository.fork";

    private static final String DOCS = "unit=false full=false";
    private static final String UNIT = "unit=true full=false";
    private static final String FULL = "unit=true full=true";

    // ---- what a change selects ----

    @Test
    void aChangeToTheReleaseWorkflowAndATestRunsTheUnitJobsAlone() throws Exception {
        // PR 3244's change, which waited on the Mac
        assertEquals(UNIT, select(".github/workflows/release.yml",
                "cli/src/test/java/dev/incusspawn/MavenCiScriptTest.java"));
        assertEquals(UNIT, select("common/src/test/java/dev/incusspawn/config/SpawnConfigTest.java"));
        assertEquals(UNIT, select(".github/scripts/release-sha256sums.sh", "upstream/engine/upstream.sh"));
    }

    @Test
    void aChangeToWhatShipsOrToThisWorkflowRunsEveryJob() throws Exception {
        for (var path : List.of("cli/src/main/java/dev/incusspawn/IncusSpawn.java",
                "common/src/main/resources/images/minimal.yaml", "proxy/pom.xml", "pom.xml",
                "launcher/Sources/IsxRelay/Poller.swift", "appliance/build.sh",
                ".github/workflows/test-integration.yml", ".github/workflows/build-appliance.yml",
                ".github/actions/setup-graalvm-retry/action.yml", ".github/scripts/test-instance.sh",
                "scripts/distro-images.env", "upstream/keys/zabbly.asc", "bench/isxbench.py",
                "common/src/test/resources/config-compat/v0.4.0-full.yaml")) {
            assertEquals(FULL, select(path), path);
            assertEquals(FULL, select(".github/workflows/release.yml", path), path + " beside a unit-only path");
        }
    }

    @Test
    void aPathNoListNamesRunsEveryJob() throws Exception {
        assertEquals(FULL, select("newmodule/src/main/java/X.java"));
        assertEquals(FULL, select("cli/src/testing/X.java"));
        assertEquals(FULL, select(".github/scripts/release-sha256sums.sh.orig"));
        assertEquals(FULL, select("docs.md/x"), "* stays within one directory");
        assertEquals(FULL, select("cli/README.md"), "*.md is the root's alone, as in a paths filter");
    }

    @Test
    void documentationAloneRunsNoJob() throws Exception {
        assertEquals(DOCS, select("README.md", "docs/CLI.md", "design/proxy.md", ".claude/rules/ci.md",
                "site/index.html", "LICENSE", ".github/workflows/pages.yml"));
        assertEquals(UNIT, select("README.md", "cli/src/test/java/X.java"));
    }

    @Test
    void anEmptyChangeRunsEveryJob() throws Exception {
        assertEquals(FULL, select());
    }

    // ---- the summary ----

    @Test
    void theSummaryPassesWhenEveryNeededJobPassedAndTheOthersWereSkipped() throws Exception {
        var needs = needs("true", "false");
        unitPassed(needs);
        assertEquals(0, summary(needs).exit());

        var docs = needs("false", "false");
        assertEquals(0, summary(docs).exit(), "a documentation-only change needs no job");
    }

    @Test
    void theSummaryFailsWhenANeededJobDidNotPass() throws Exception {
        for (var result : List.of("skipped", "failure", "cancelled")) {
            var needs = needs("true", "true");
            allPassed(needs);
            needs.put("host-distro", job(result));
            var run = summary(needs);
            assertEquals(1, run.exit(), result + ": " + run.output());
            assertTrue(run.output().contains("host-distro"), run.output());
        }
        var needs = needs("true", "false");
        unitPassed(needs);
        needs.put("unit-tests", job("skipped"));
        assertEquals(1, summary(needs).exit(), "unit-tests was needed");
    }

    @Test
    void theSummaryFailsWhenAJobItMaySkipFailedAnyway() throws Exception {
        var needs = needs("true", "false");
        unitPassed(needs);
        needs.put("build-native-cli", job("failure"));
        assertEquals(1, summary(needs).exit());
    }

    @Test
    void theSummaryFailsWhenTheSelectionFailed() throws Exception {
        var needs = needs("", "");
        needs.put("changes", job("failure"));
        assertEquals(1, summary(needs).exit());
    }

    @Test
    void theSummaryFailsWhenTheSelectionCannotBeRead() throws Exception {
        // A renamed step or one that stops writing its outputs leaves them empty, which would require nothing
        for (var outputs : List.of(new String[] {"", ""}, new String[] {"true", ""}, new String[] {"", "false"},
                new String[] {"yes", "no"}, new String[] {"false", "true"})) {
            var needs = needs(outputs[0], outputs[1]);
            unitPassed(needs);
            var run = summary(needs);
            assertEquals(1, run.exit(), "unit='" + outputs[0] + "' full='" + outputs[1] + "': " + run.output());
            assertTrue(run.output().contains("no selection"), run.output());
        }
    }

    @Test
    void aJobTheMacGaveUpMustPassOnGitHubsRunner() throws Exception {
        var needs = needs("true", "true");
        allPassed(needs);
        needs.put("unit-tests-macos", "{\"result\":\"success\",\"outputs\":{\"fell-back\":\"true\"}}");
        assertEquals(1, summary(needs).exit(), "the twin was skipped");
        needs.put("unit-tests-macos-fallback", job("success"));
        assertEquals(0, summary(needs).exit());
    }

    @Test
    void aRouteFailingSaysNothingAlone() throws Exception {
        var needs = needs("true", "false");
        unitPassed(needs);
        needs.put("linux-route", job("failure"));
        assertEquals(0, summary(needs).exit(), "unit-tests ran on GitHub's runner");
    }

    @Test
    void aJobTheSummaryDoesNotKnowFailsIt() throws Exception {
        var needs = needs("true", "false");
        unitPassed(needs);
        needs.put("new-job", job("success"));
        assertEquals(1, summary(needs).exit());
    }

    // ---- the workflow ----

    @Test
    void theSummaryNeedsEveryJobAndKnowsEachOne() throws IOException {
        var jobs = jobs();
        var others = new TreeSet<>(jobs.keySet());
        others.remove("ci-result");
        assertEquals(others, new TreeSet<>(needs(jobs.get("ci-result"))), "ci-result needs every other job");

        var lists = lists();
        var classified = new ArrayList<String>();
        classified.add("changes");
        for (var key : List.of("UNIT_JOBS", "FULL_JOBS", "OTHER_JOBS")) classified.addAll(lists.get(key));
        for (var pair : lists.get("FALLBACKS")) classified.add(pair.substring(0, pair.indexOf(':')));
        assertEquals(others.size(), classified.size(), "each job is in one list: " + classified);
        assertEquals(others, new TreeSet<>(classified), "ci-result's lists name every job");
    }

    @Test
    void eachJobRunsOnTheOutputItsListSays() throws IOException {
        var jobs = jobs();
        var lists = lists();
        for (var name : lists.get("UNIT_JOBS")) {
            assertEquals(Set.of("unit"), gates(jobs, name), name + " runs whenever the unit jobs are needed");
        }
        for (var name : lists.get("FULL_JOBS")) {
            assertTrue(gates(jobs, name).contains("full"), name + " runs only when every job is needed");
        }
        for (var pair : lists.get("FALLBACKS")) {
            var twin = pair.substring(0, pair.indexOf(':'));
            assertEquals(List.of(pair.substring(pair.indexOf(':') + 1)), needs(jobs.get(twin)), twin);
        }
        for (var entry : jobs.entrySet()) {
            var name = entry.getKey();
            if (name.equals("changes") || name.equals("ci-result")) continue;
            assertFalse(gates(jobs, name).isEmpty(), name + " runs on an output of changes");
        }
    }

    @Test
    void onlyTheSelectionAndTheSummaryCarryThePushGuard() throws IOException {
        var jobs = jobs();
        for (var entry : jobs.entrySet()) {
            var condition = entry.getValue().pathText("if", "");
            var guarded = condition.contains(PUSH_GUARD);
            boolean expected = entry.getKey().equals("changes") || entry.getKey().equals("ci-result");
            assertEquals(expected, guarded, entry.getKey() + ": " + condition);
        }
        assertTrue(jobs.get("ci-result").pathText("if", "").contains("always()"),
                "ci-result reports whatever the jobs did");
    }

    @Test
    void theSelectionReadsTheWholeMergeNotTheLastPush() throws IOException {
        var steps = jobs().get("changes").path("steps").asList();
        var checkout = steps.stream().filter(WorkflowCheckout::checksOut).findFirst().orElseThrow();
        assertEquals("2", checkout.path("with").path("fetch-depth").asText(),
                "the merge and its parents, the base and the head");
        var run = steps.stream().map(s -> s.pathText("run", "")).filter(r -> r.contains("ci-changes.sh"))
                .findFirst().orElseThrow();
        assertTrue(run.contains("git diff --no-renames --name-only 'HEAD^1' HEAD"), run);
        assertFalse(run.contains("github.event.before"), run);
    }

    // ---- helpers ----

    private static Map<String, JqValue> jobs() throws IOException {
        return JqYaml.parse(Files.readString(WORKFLOW)).path("jobs").asMap();
    }

    private static List<String> needs(JqValue job) {
        var needs = job.path("needs");
        if (needs.isNull()) return List.of();
        if (!needs.isArray()) return List.of(needs.asText());
        return needs.asList().stream().map(JqValue::asText).toList();
    }

    /** The outputs of changes that a job's condition, or a condition of a job it needs, names. */
    private static Set<String> gates(Map<String, JqValue> jobs, String name) {
        var gates = new LinkedHashSet<String>();
        var job = jobs.get(name);
        assertNotNull(job, name);
        for (var output : List.of("unit", "full")) {
            if (job.pathText("if", "").contains("needs.changes.outputs." + output + " == 'true'")) gates.add(output);
        }
        for (var need : needs(job)) if (!need.equals("changes")) gates.addAll(gates(jobs, need));
        return gates;
    }

    private static Map<String, List<String>> lists() throws IOException {
        var steps = jobs().get("ci-result").path("steps").asList();
        var env = steps.stream().filter(s -> s.pathText("run", "").contains("ci-result.sh"))
                .findFirst().orElseThrow().path("env");
        var lists = new HashMap<String, List<String>>();
        for (var key : List.of("UNIT_JOBS", "FULL_JOBS", "FALLBACKS", "OTHER_JOBS")) {
            lists.put(key, List.of(env.pathText(key, "").trim().split("\\s+")));
        }
        return lists;
    }

    private static String select(String... paths) throws Exception {
        var run = bash(List.of(CHANGES.toString()), String.join("\n", paths) + (paths.length > 0 ? "\n" : ""),
                Map.of());
        assertEquals(0, run.exit(), run.output());
        return run.output().strip().replace('\n', ' ');
    }

    private static Map<String, String> needs(String unit, String full) {
        var needs = new LinkedHashMap<String, String>();
        needs.put("changes", "{\"result\":\"success\",\"outputs\":{\"unit\":\"" + unit + "\",\"full\":\"" + full + "\"}}");
        return needs;
    }

    private static String job(String result) {
        return "{\"result\":\"" + result + "\",\"outputs\":{}}";
    }

    /** Every unit job passed. */
    private static void unitPassed(Map<String, String> needs) throws IOException {
        for (var name : lists().get("UNIT_JOBS")) needs.put(name, job("success"));
    }

    /** Every job of the lists passed, the twins skipped. */
    private static void allPassed(Map<String, String> needs) throws IOException {
        var lists = lists();
        for (var key : List.of("UNIT_JOBS", "FULL_JOBS")) for (var name : lists.get(key)) needs.put(name, job("success"));
        for (var pair : lists.get("FALLBACKS")) needs.put(pair.substring(0, pair.indexOf(':')), job("skipped"));
    }

    private static Run summary(Map<String, String> needs) throws Exception {
        assumeTrue(onPath("jq"), "jq is not installed");
        var json = new StringBuilder("{");
        needs.forEach((k, v) -> json.append(json.length() > 1 ? "," : "").append('"').append(k).append("\":").append(v));
        json.append('}');
        var env = new HashMap<String, String>();
        lists().forEach((k, v) -> env.put(k, String.join(" ", v)));
        env.put("NEEDS", json.toString());
        return bash(List.of(RESULT.toString()), "", env);
    }

    private record Run(int exit, String output) {}

    private static Run bash(List<String> args, String input, Map<String, String> env) throws Exception {
        var command = new ArrayList<>(List.of("bash", "--norc", "--noprofile"));
        command.addAll(args);
        var builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().putAll(env);
        var process = builder.start();
        try (var stdin = process.getOutputStream()) {
            stdin.write(input.getBytes(StandardCharsets.UTF_8));
        }
        var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), output);
        return new Run(process.exitValue(), output);
    }

    private static boolean onPath(String tool) {
        var path = System.getenv("PATH");
        if (path == null) return false;
        for (var dir : path.split(java.io.File.pathSeparator)) {
            if (Files.isExecutable(Path.of(dir, tool))) return true;
        }
        return false;
    }
}
