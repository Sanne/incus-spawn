package dev.incusspawn;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.yaml.JqYaml;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Oracle's GraalVM download sometimes answers HTTP 500 for longer than {@code setup-graalvm}'s own
 * three tries, about 30 seconds, and the job failed before any build step ran (#2873). So every
 * workflow sets GraalVM up through the local {@code setup-graalvm-retry} action, which runs the
 * same action with the same inputs once more, after a pause, when the first attempt failed.
 */
class WorkflowGraalVmSetupRetryTest {

    private static final Path WORKFLOWS = Path.of("../.github/workflows");
    private static final Path ACTION = Path.of("../.github/actions/setup-graalvm-retry/action.yml");
    /** The {@code uses:} of a workflow step that sets up GraalVM. */
    static final String RETRYING = "./.github/actions/setup-graalvm-retry";

    private static boolean isSetup(JqValue step) {
        return step.pathText("uses", "").startsWith("graalvm/setup-graalvm@");
    }

    @Test
    void everyWorkflowSetsUpGraalVmThroughTheRetry() throws IOException {
        var offenders = new ArrayList<String>();
        int retried = 0;
        try (var files = Files.list(WORKFLOWS)) {
            for (var file : files.filter(f -> f.toString().matches(".*\\.ya?ml")).sorted().toList()) {
                var jobs = JqYaml.parse(Files.readString(file)).path("jobs");
                for (var job : jobs.asMap().entrySet()) {
                    for (var step : job.getValue().path("steps").asList()) {
                        if (step.pathText("uses", "").equals(RETRYING)) {
                            retried++;
                        } else if (isSetup(step)) {
                            offenders.add(file.getFileName() + " " + job.getKey() + ": " + step.pathText("name", ""));
                        }
                    }
                }
            }
        }
        try (var actions = Files.list(ACTION.getParent().getParent())) {
            for (var dir : actions.sorted().toList()) {
                var file = dir.resolve("action.yml");
                if (file.equals(ACTION) || !Files.isRegularFile(file)) {
                    continue;
                }
                for (var step : JqYaml.parse(Files.readString(file)).path("runs").path("steps").asList()) {
                    if (isSetup(step)) {
                        offenders.add(dir.getFileName() + "/action.yml: " + step.pathText("name", ""));
                    }
                }
            }
        }
        assertTrue(offenders.isEmpty(), "set up GraalVM with uses: " + RETRYING + " (#2873):\n"
                + String.join("\n", offenders));
        assertTrue(retried > 0, "no workflow uses " + RETRYING);
    }

    /** The first attempt may fail; the retry runs only then, after a pause, with the same inputs, and fails the job if it fails too. */
    @Test
    void theActionRetriesAFailedSetupOnceWithTheSameInputs() throws IOException {
        var action = JqYaml.parse(Files.readString(ACTION));
        var steps = action.path("runs").path("steps").asList();
        var setups = steps.stream().filter(WorkflowGraalVmSetupRetryTest::isSetup).toList();
        assertEquals(2, setups.size(), "the action is a setup and a retry");
        var setup = setups.get(0);
        var retry = setups.get(1);
        assertEquals(setup.pathText("uses", ""), retry.pathText("uses", ""), "both attempts use the same version");
        assertTrue(setup.pathBoolean("continue-on-error", false),
                "without continue-on-error the first failure ends the job before the retry");
        assertEquals("steps." + setup.pathText("id", "") + ".outcome=='failure'",
                retry.pathText("if", "").replace(" ", ""), "the retry runs only when the first attempt failed");
        var pause = steps.get(steps.indexOf(retry) - 1);
        assertTrue(pause.pathText("run", "").startsWith("sleep "), "a pause comes before the retry");
        assertEquals(retry.pathText("if", ""), pause.pathText("if", ""), "the pause runs only before a retry");
        assertFalse(retry.pathBoolean("continue-on-error", false), "two failed attempts must fail the job");
        var inputs = new TreeSet<>(action.path("inputs").asMap().keySet());
        inputs.remove("cache");
        assertEquals(inputs, setup.path("with").asMap().keySet(), "the setup takes exactly the action's inputs");
        assertEquals(inputs, retry.path("with").asMap().keySet(), "the retry takes exactly the action's inputs");
        for (var input : inputs) {
            assertEquals("${{ inputs." + input + " }}", setup.path("with").pathText(input, ""),
                    "the setup must pass the caller's " + input + " through");
            assertEquals("${{ inputs." + input + " }}", retry.path("with").pathText(input, ""),
                    "the retry must pass the caller's " + input + " through");
        }
    }

    /**
     * Oracle's API answered an HTML page for an hour, past the retry (#3013), so the install is
     * restored from a cache before the setup, which then asks Oracle nothing. The key holds every
     * input and the runner's OS and architecture, or a hit would serve another GraalVM; a miss saves
     * what the setup installed under the same key.
     */
    @Test
    void theActionRestoresTheInstallFromACacheKeyedOnEveryInput() throws IOException {
        var action = JqYaml.parse(Files.readString(ACTION));
        var steps = action.path("runs").path("steps").asList();
        var restore = steps.stream().filter(s -> s.pathText("uses", "").startsWith("actions/cache/restore@")).findFirst().orElseThrow();
        assertTrue(steps.indexOf(restore) < steps.indexOf(steps.stream().filter(WorkflowGraalVmSetupRetryTest::isSetup).findFirst().orElseThrow()),
                "the cache is restored before the setup looks in the tool cache");
        assertTrue(restore.pathText("if", "").replace(" ", "").contains("inputs.cache=='true'"),
                "cache: 'false' must skip the restore, or a release builds with a cached GraalVM");
        var key = restore.path("with").pathText("key", "");
        for (var input : action.path("inputs").asMap().keySet()) {
            if (!input.equals("cache")) {
                assertTrue(key.contains("${{ inputs." + input + " }}"), "the cache key must hold " + input + ": " + key);
            }
        }
        assertTrue(key.contains("${{ runner.os }}") && key.contains("${{ runner.arch }}"),
                "the cache key must hold the runner's OS and architecture: " + key);
        assertTrue(key.contains("${{ steps.month.outputs.month }}"),
                "the cache key must change every month, or CI keeps an older build of the line than a release downloads: " + key);
        var save = steps.getLast();
        assertTrue(save.pathText("uses", "").startsWith("actions/cache/save@"), "the install is saved after the setup");
        assertEquals(restore.pathText("uses", "").replace("/restore@", "/save@"), save.pathText("uses", ""),
                "restore and save come from the same actions/cache release");
        assertEquals(restore.path("with").pathText("path", ""), save.path("with").pathText("path", ""),
                "the save must hold what the restore puts back");
        assertEquals("${{ steps." + restore.pathText("id", "") + ".outputs.cache-primary-key }}",
                save.path("with").pathText("key", ""), "the save uses the restore's key");
        var saveIf = save.pathText("if", "").replace(" ", "");
        assertTrue(saveIf.contains("steps." + restore.pathText("id", "") + ".outcome=='success'"),
                "only a run that restored, so neither cache: 'false' nor a self-hosted runner, saves");
        assertTrue(saveIf.contains("cache-hit!='true'"), "only a miss is saved");
    }

    /** A release builds with a GraalVM it downloaded and checked against Oracle's checksum itself, never a cached one. */
    @Test
    void aReleaseDownloadsGraalVmItself() throws IOException {
        var jobs = JqYaml.parse(Files.readString(WORKFLOWS.resolve("release.yml"))).path("jobs");
        int setups = 0;
        for (var job : jobs.asMap().entrySet()) {
            for (var step : job.getValue().path("steps").asList()) {
                if (step.pathText("uses", "").equals(RETRYING)) {
                    setups++;
                    assertEquals("false", step.path("with").pathText("cache", ""),
                            "release.yml " + job.getKey() + " must set GraalVM up with cache: 'false'");
                }
            }
        }
        assertTrue(setups > 0, "release.yml sets up no GraalVM");
    }
}
