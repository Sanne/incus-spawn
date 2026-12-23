package dev.incusspawn.mcp;

import dev.incusspawn.config.McpConfig;
import dev.incusspawn.util.Subprocess;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;

/**
 * Runs user-defined host tools from {@code host-tools:} in {@code mcp.yaml}. Each tool's command
 * is fixed by the user's configuration; the agent can only trigger it, never influence the command
 * string. Only this class may start a host process in the {@code mcp} package
 * ({@code McpNoWritePathTest}), and it does through {@code Subprocess}, which stops the tool's whole
 * process tree on a timeout, a cancel or an interrupt.
 */
final class HostToolRunner {

    static final int DEFAULT_MAX_OUTPUT = 64 * 1024;

    record Result(int exitCode, String stdout, String stderr,
                  long stdoutBytes, long stderrBytes,
                  long durationMs, boolean timedOut, boolean truncated) {}

    private final Map<String, Semaphore> slots = new ConcurrentHashMap<>();
    private final Map<String, Long> lastFinished = new ConcurrentHashMap<>();

    HostToolRunner() {}

    /**
     * Run a host tool. When {@code min-interval > 0}, concurrent invocations and calls that come
     * too soon are refused. When {@code min-interval == 0}, a concurrent call blocks until the
     * running one finishes. When the client cancels the call, the tool's process tree is killed.
     */
    Result run(McpConfig.HostTool tool, ToolContext ctx) {
        checkInterval(tool);
        acquireSlot(tool, ctx);
        boolean executed = false;
        try {
            // Re-check under the slot: another call may have finished between checkInterval()
            // and acquireSlot(), writing lastFinished right before releasing its permit.
            checkInterval(tool);
            // A call cancelled while it waited for the slot must not start the tool at all.
            if (ctx.cancelled()) {
                throw new ToolError(ToolError.Code.UNAVAILABLE,
                        "host tool '" + tool.toolName() + "' was cancelled before it started");
            }
            executed = true;
            return execute(tool, ctx);
        } finally {
            // Record finish time before releasing the slot so a racing caller acquiring the
            // permit always sees the updated timestamp in its in-slot checkInterval().
            if (executed) {
                lastFinished.put(tool.name(), System.currentTimeMillis());
            }
            slotFor(tool.name()).release();
        }
    }

    private void checkInterval(McpConfig.HostTool tool) {
        if (tool.minInterval() <= 0) return;
        var last = lastFinished.get(tool.name());
        if (last == null) return;
        var elapsed = System.currentTimeMillis() - last;
        var required = tool.minInterval() * 1000L;
        if (elapsed < required) {
            var wait = (required - elapsed + 999) / 1000;
            throw new ToolError(ToolError.Code.REFUSED, "host tool '" + tool.toolName()
                    + "' was invoked less than " + tool.minInterval() + "s ago; wait "
                    + wait + "s before calling it again.");
        }
    }

    private void acquireSlot(McpConfig.HostTool tool, ToolContext ctx) {
        var slot = slotFor(tool.name());
        if (tool.minInterval() > 0) {
            if (!slot.tryAcquire()) {
                throw new ToolError(ToolError.Code.REFUSED, "host tool '" + tool.toolName()
                        + "' is already running; wait for it to finish before calling it again.");
            }
        } else {
            var waiter = Thread.currentThread();
            var waiting = new java.util.concurrent.atomic.AtomicBoolean(true);
            ctx.onCancel(() -> {
                if (waiting.get()) waiter.interrupt();
            });
            try {
                if (ctx.cancelled()) {
                    throw new ToolError(ToolError.Code.UNAVAILABLE,
                            "host tool '" + tool.toolName() + "' was cancelled before it started");
                }
                slot.acquire();
            } catch (InterruptedException e) {
                if (ctx.cancelled()) {
                    throw new ToolError(ToolError.Code.UNAVAILABLE,
                            "host tool '" + tool.toolName() + "' was cancelled before it started");
                }
                Thread.currentThread().interrupt();
                throw new ToolError(ToolError.Code.UNAVAILABLE,
                        "host tool '" + tool.toolName() + "' was interrupted while waiting to run");
            } finally {
                waiting.set(false);
            }
        }
    }

    private Semaphore slotFor(String name) {
        return slots.computeIfAbsent(name, k -> new Semaphore(1));
    }

    private static Result execute(McpConfig.HostTool tool, ToolContext ctx) {
        var start = System.nanoTime();
        var command = Subprocess.command(List.of("bash", "-c", tool.command()));
        var outcome = (tool.timeout() > 0
                ? command.timeout(Duration.ofSeconds(tool.timeout()))
                : command.untilCancelled(ctx::onCancel))
                .noInput()
                .capture(DEFAULT_MAX_OUTPUT, DEFAULT_MAX_OUTPUT)
                .env("ISX_HOST_TOOL", tool.name())
                .cancelOn(ctx::onCancel)
                .run();
        var durationMs = (System.nanoTime() - start) / 1_000_000;
        return switch (outcome) {
            case Subprocess.Outcome.Exited exited -> result(exited.code(), exited.out(), durationMs, false);
            case Subprocess.Outcome.TimedOut timedOut -> result(-1, timedOut.partial(), durationMs, true);
            case Subprocess.Outcome.Cancelled cancelled -> result(-1, cancelled.partial(), durationMs, false);
            case Subprocess.Outcome.Interrupted interrupted -> throw new ToolError(ToolError.Code.UNAVAILABLE,
                    "host tool '" + tool.toolName() + "' was interrupted");
            case Subprocess.Outcome.FailedToStart failed -> throw new ToolError(ToolError.Code.UNAVAILABLE,
                    "host tool '" + tool.toolName() + "' failed to run: " + failed.cause().getMessage(), failed.cause());
        };
    }

    private static Result result(int exitCode, Subprocess.Output out, long durationMs, boolean timedOut) {
        return new Result(exitCode, out.stdout().forParsing(), out.stderr().forParsing(), out.stdoutBytes(), out.stderrBytes(),
                durationMs, timedOut, out.truncated());
    }
}
