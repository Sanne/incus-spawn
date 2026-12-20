package dev.incusspawn;

import io.hyperfoil.tools.jjq.value.JqValue;

import java.util.regex.Pattern;

/**
 * Whether a workflow step checks out the repository, for the tests that require a step to run
 * after the checkout. Two tests once held their own copy, and one went stale when release.yml
 * moved from {@code git clone} to fetching the run's commit (#2750, #2763).
 */
final class WorkflowCheckout {

    /** The end of a retry's {@code if}: it runs only when the first attempt, the step with that id, failed (#3417). */
    static final Pattern RETRY_IF = Pattern.compile("(?:.* && )?steps\\.([\\w-]+)\\.outcome == 'failure'");

    private WorkflowCheckout() {}

    /** An {@code actions/checkout} step. */
    static boolean isCheckoutAction(JqValue step) {
        return step.pathText("uses", "").startsWith("actions/checkout@");
    }

    /** An {@code actions/checkout} step that is a retry of an earlier, failed one (#3417). */
    static boolean isRetry(JqValue step) {
        return isCheckoutAction(step) && RETRY_IF.matcher(step.pathText("if", "")).matches();
    }

    /** An {@code actions/checkout} step that is not a retry: one per checkout the job makes. */
    static boolean isFirstAttempt(JqValue step) {
        return isCheckoutAction(step) && !isRetry(step);
    }

    /** {@code actions/checkout}, or release.yml's own step that checks out the run's commit with git. */
    static boolean checksOut(JqValue step) {
        return isCheckoutAction(step)
                || step.pathText("name", "").equals("Checkout") && step.pathText("run", "").contains("git checkout");
    }
}
