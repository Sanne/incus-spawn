package dev.incusspawn;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.yaml.JqYaml;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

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
        assertEquals(3, steps.size(), "the action is a setup, a pause and a retry");
        var setup = steps.get(0);
        var retry = steps.get(2);
        assertTrue(isSetup(setup) && isSetup(retry), "both steps must be graalvm/setup-graalvm");
        assertEquals(setup.pathText("uses", ""), retry.pathText("uses", ""), "both attempts use the same version");
        assertTrue(setup.pathBoolean("continue-on-error", false),
                "without continue-on-error the first failure ends the job before the retry");
        assertEquals("steps." + setup.pathText("id", "") + ".outcome=='failure'",
                retry.pathText("if", "").replace(" ", ""), "the retry runs only when the first attempt failed");
        assertEquals(retry.pathText("if", ""), steps.get(1).pathText("if", ""), "the pause runs only before a retry");
        assertFalse(retry.pathBoolean("continue-on-error", false), "two failed attempts must fail the job");
        var inputs = action.path("inputs").asMap().keySet();
        assertEquals(inputs, setup.path("with").asMap().keySet(), "the setup takes exactly the action's inputs");
        assertEquals(inputs, retry.path("with").asMap().keySet(), "the retry takes exactly the action's inputs");
        for (var input : inputs) {
            assertEquals("${{ inputs." + input + " }}", setup.path("with").pathText(input, ""),
                    "the setup must pass the caller's " + input + " through");
            assertEquals("${{ inputs." + input + " }}", retry.path("with").pathText(input, ""),
                    "the retry must pass the caller's " + input + " through");
        }
    }
}
