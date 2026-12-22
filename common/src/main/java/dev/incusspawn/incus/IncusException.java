package dev.incusspawn.incus;

public class IncusException extends RuntimeException {
    private String stepOutput;
    private boolean templateCommandFailed;

    public IncusException(String message) {
        super(message);
    }

    public IncusException(String message, Throwable cause) {
        super(message, cause);
    }

    public String stepOutput() {
        return stepOutput;
    }

    public IncusException withStepOutput(String output) {
        this.stepOutput = output;
        return this;
    }

    /**
     * Whether what failed is something the template asked for that ran in the guest and exited with
     * an error: a package install, a tool's command, a repository's clone or prime. A change to the
     * template could then be the fix (#3521). False where isx cannot tell.
     */
    public boolean templateCommandFailed() {
        return templateCommandFailed;
    }

    public IncusException withTemplateCommandFailed(boolean failed) {
        this.templateCommandFailed = failed;
        return this;
    }
}
