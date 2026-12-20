package dev.incusspawn;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.yaml.JqYaml;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A hosted runner has failed to reach github.com for all three of {@code actions/checkout}'s own
 * fetches, about two minutes each, failing the job before it ran anything (#3417). So every
 * checkout is tried once more after a short pause. A local action cannot hold the pair, since its
 * file is not on the runner before the checkout, so each workflow writes it out: the first attempt
 * continues on error, a pause and a retry run only when it failed, and the retry checks out exactly
 * what the first attempt would have. release.yml fetches the run's commit with git itself, in a loop.
 */
class WorkflowCheckoutRetryTest {

    private static final Path WORKFLOWS = Path.of("../.github/workflows");
    /**
     * Two attempts of three fetches that each wait out about 135 s of connect timeout, the
     * action's pauses between them and the pause before the retry: about 15 minutes.
     */
    private static final int MINUTES_FOR_TWO_ATTEMPTS = 16;

    @Test
    void everyCheckoutIsRetriedOnceAfterAPause() throws IOException {
        var offenders = new ArrayList<String>();
        int retried = 0;
        try (var files = Files.list(WORKFLOWS)) {
            for (var file : files.filter(f -> f.toString().matches(".*\\.ya?ml")).sorted().toList()) {
                var jobs = JqYaml.parse(Files.readString(file)).path("jobs");
                for (var job : jobs.asMap().entrySet()) {
                    var where = file.getFileName() + " " + job.getKey();
                    var steps = job.getValue().path("steps").asList();
                    // 0 when the job sets none, and GitHub's default of six hours applies.
                    int limit = job.getValue().pathInt("timeout-minutes", 0);
                    if (steps.stream().anyMatch(WorkflowCheckout::isFirstAttempt) && limit > 0
                            && limit < MINUTES_FOR_TWO_ATTEMPTS) {
                        offenders.add(where + ": timeout-minutes " + limit + " ends the job before the retry runs; give it "
                                + MINUTES_FOR_TWO_ATTEMPTS);
                    }
                    for (int i = 0; i < steps.size(); i++) {
                        if (!WorkflowCheckout.isFirstAttempt(steps.get(i))) continue;
                        var problem = retryProblem(steps, i);
                        if (problem == null) retried++;
                        else offenders.add(where + ": " + steps.get(i).pathText("name", "checkout") + ": " + problem);
                    }
                }
            }
        }
        assertTrue(offenders.isEmpty(), "follow every actions/checkout with a pause and a retry (#3417):\n"
                + String.join("\n", offenders));
        assertTrue(retried > 0, "no workflow retries a checkout");
    }

    /** Why the checkout at {@code i} is not retried as it must be, or null when it is. */
    private static String retryProblem(List<JqValue> steps, int i) {
        var first = steps.get(i);
        var id = first.pathText("id", "");
        if (id.isEmpty()) return "the first attempt has no id for the retry to read";
        if (!first.pathBoolean("continue-on-error", false)) {
            return "without continue-on-error the first failure ends the job before the retry";
        }
        if (i + 2 >= steps.size()) return "no pause and retry follow it";
        var pause = steps.get(i + 1);
        var retry = steps.get(i + 2);
        var failed = "steps." + id + ".outcome == 'failure'";
        var original = first.pathText("if", "");
        var expectedIf = original.isEmpty() ? failed : original + " && " + failed;
        if (!pause.pathText("run", "").matches("sleep \\d+")) return "the step after it is not a pause";
        if (!WorkflowCheckout.isRetry(retry)) return "the step after the pause is not a retry";
        if (!expectedIf.equals(pause.pathText("if", ""))) return "the pause must run exactly when: " + expectedIf;
        if (!expectedIf.equals(retry.pathText("if", ""))) return "the retry must run exactly when: " + expectedIf;
        if (retry.pathBoolean("continue-on-error", false)) return "two failed attempts must fail the job";
        if (!first.pathText("uses", "").equals(retry.pathText("uses", ""))) return "the retry uses another version";
        var with = first.path("with").asMap();
        if (!with.keySet().equals(retry.path("with").asMap().keySet())) return "the retry takes other inputs";
        for (var input : with.keySet()) {
            if (!first.path("with").pathText(input, "").equals(retry.path("with").pathText(input, ""))) {
                return "the retry must pass the same " + input;
            }
        }
        return null;
    }

    /** release.yml checks out with git, which retries nothing, so its fetch is in a loop of its own. */
    @Test
    void releaseFetchesTheRunsCommitInARetryLoop() throws IOException {
        var jobs = JqYaml.parse(Files.readString(WORKFLOWS.resolve("release.yml"))).path("jobs");
        int checkouts = 0;
        for (var job : jobs.asMap().entrySet()) {
            for (var step : job.getValue().path("steps").asList()) {
                var run = step.pathText("run", "");
                if (!WorkflowCheckout.checksOut(step) || !run.contains("git fetch")) continue;
                checkouts++;
                assertTrue(run.matches("(?s).*for attempt in 1 2 3; do\\s+git fetch [^\\n]* && break\\s+"
                                + "\\[ \"\\$attempt\" -lt 3 ] \\|\\| exit 1\\s+sleep \\d+\\s+done.*"),
                        "release.yml " + job.getKey() + " fetches the run's commit once only:\n" + run);
            }
        }
        assertTrue(checkouts > 0, "release.yml has no checkout that fetches with git");
    }
}
