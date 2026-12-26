package dev.incusspawn.mcp;

import dev.incusspawn.config.ModelIds;
import dev.incusspawn.config.Jjq;
import dev.incusspawn.config.McpConfig;

import dev.incusspawn.config.Printed;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Whether a model a coordinator chose for a delegate can be used by the instance's credential,
 * asked before the task starts, so a model the account cannot reach fails the call rather than
 * the task (#1012). It asks the way the task would: a one-turn, tool-less {@code claude -p} on
 * that model, in the instance and through its proxy account. A model's id, an alias such as
 * {@code haiku} and a Vertex account's own naming are all answered the same way, which no list
 * of models on the host could do.
 *
 * <p>A model that answered is remembered for the session, per template, Claude account and
 * model, so a profile costs one small request the first time and nothing after. A refusal is
 * not remembered: the user may fix the account meanwhile.
 */
final class ModelCheck {

    /** Identifies the check's script among a session's execs; for tests. */
    static final String MARKER = "isx-model-check";
    /** The credential namespace whose account decides which models answer. */
    static final String NAMESPACE = "claude";
    /** How long the check may take: Claude Code retries an overloaded API, and the call waits. */
    static final int TIMEOUT_SECONDS = 90;
    /** Past {@link #TIMEOUT_SECONDS}, which says more about why: for a guest that never gets that far. */
    private static final java.time.Duration LIMIT = java.time.Duration.ofSeconds(TIMEOUT_SECONDS + 30);
    private static final int ERROR_LIMIT = 600;

    private final InstanceBackend backend;
    private final Set<String> usable = ConcurrentHashMap.newKeySet();

    ModelCheck(InstanceBackend backend) {
        this.backend = backend;
    }

    /** Refuse, with a {@link ToolError} and before anything runs, what is not a model name. */
    static void requireName(String model) {
        if (model != null && !McpConfig.isModelName(model)) {
            throw new ToolError(ToolError.Code.INVALID_ARGUMENT, "model must be an agent model id or Claude alias (e.g. " + ModelIds.get("example-claude-haiku") + ", "
                    + "sonnet, opus[1m]): letters, digits and . _ : @ / [ ] -");
        }
    }

    /**
     * Fail with a {@link ToolError} unless {@code model} answers in {@code instance}, made from
     * {@code template}, whose Claude account is pinned to {@code pinned} (null for the configured
     * default). Nothing to do for a null model. Remembered by the account the pin resolves to
     * now, so a default the user changed meanwhile is checked again.
     */
    void require(String instance, String template, String pinned, String model) {
        if (model == null) return;
        var key = template + '\0' + backend.effectiveAccount(NAMESPACE, pinned) + '\0' + model;
        if (usable.contains(key)) return;
        var out = new dev.incusspawn.util.TailBuffer(64 * 1024);
        var err = new dev.incusspawn.util.TailBuffer(64 * 1024);
        var exit = Tasks.execControl(backend, instance, script(model), null, out, err, LIMIT);
        var refusal = refusal(exit, out.text(exit), err.text(exit));
        if (refusal != null) {
            throw new ToolError(ToolError.Code.REFUSED, "model '" + model + "' cannot be used in " + instance + " with the account its "
                    + "template '" + template + "' uses: " + refusal + ". Leave model unset for the template's own "
                    + "(list_templates shows it), or choose another.");
        }
        usable.add(key);
    }

    /**
     * Ask Claude Code for one tool-less turn on {@code model}, in an empty directory, for its
     * JSON result. Exits as Claude Code did.
     */
    static String script(String model) {
        return ": " + MARKER + "; "
                + "command -v claude >/dev/null || { echo 'no Claude Code in this instance' >&2; exit 127; }; "
                + "w=$(mktemp -d); trap 'rm -rf \"$w\"' EXIT; cd \"$w\" || exit 1; "
                + "echo 'Reply with the single word OK.' | timeout " + TIMEOUT_SECONDS + " " + AskScript.oneShot(model)
                + " --max-turns 1 --output-format json";
    }

    /**
     * Null when the model answered; otherwise what Claude Code said about it. Fails closed: only
     * a {@code result} event of subtype {@code success}, not flagged {@code is_error}, with an
     * exit of 0, passes -- an empty, unreadable or error answer is no evidence the model can be used.
     */
    static String refusal(int exit, Printed out, Printed err) {
        String result = null;
        var isError = false;
        var success = false;
        var last = out.forParsing().strip().lines().reduce((a, b) -> b).orElse("");
        try {
            var json = last.isEmpty() ? null : Jjq.parseForeign(last, "Claude Code's answer");
            if (json instanceof io.hyperfoil.tools.jjq.value.JqObject obj) {
                isError = JsonRpc.bool(obj, "is_error", false);
                result = JsonRpc.text(obj, "result", null);
                success = "result".equals(JsonRpc.text(obj, "type", ""))
                        && "success".equals(JsonRpc.text(obj, "subtype", ""));
            }
        } catch (RuntimeException e) {
            // not a result: the exit code and stderr say what happened
        }
        if (exit == 0 && success && !isError && result != null) return null;
        var detail = (!err.showsNothing() ? err.scrubbed().strip() : out.scrubbed().lastFilledLine()).text();
        var why = isError && result != null && !result.isBlank() ? Printed.of(result).toString()
                : exit == 0 ? "Claude Code did not report a successful result" + (detail.isEmpty() ? "" : ": " + detail)
                : exit == 124 ? "Claude Code did not answer within " + TIMEOUT_SECONDS + " seconds"
                : !detail.isEmpty() ? detail
                : "Claude Code failed (exit " + exit + ")";
        return why.length() > ERROR_LIMIT ? why.substring(why.length() - ERROR_LIMIT) : why;
    }
}
