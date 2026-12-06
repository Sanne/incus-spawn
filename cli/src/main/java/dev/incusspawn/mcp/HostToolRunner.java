package dev.incusspawn.mcp;

import dev.incusspawn.config.McpConfig;
import dev.incusspawn.util.TailBuffer;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Runs user-defined host tools from {@code host-tools:} in {@code mcp.yaml}. Each tool's command
 * is fixed by the user's configuration; the agent can only trigger it, never influence the command
 * string. Only this class may use {@code ProcessBuilder} in the {@code mcp} package
 * ({@code McpNoWritePathTest}).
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
        acquireSlot(tool);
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

    private void acquireSlot(McpConfig.HostTool tool) {
        var slot = slotFor(tool.name());
        if (tool.minInterval() > 0) {
            if (!slot.tryAcquire()) {
                throw new ToolError(ToolError.Code.REFUSED, "host tool '" + tool.toolName()
                        + "' is already running; wait for it to finish before calling it again.");
            }
        } else {
            slot.acquireUninterruptibly();
        }
    }

    private Semaphore slotFor(String name) {
        return slots.computeIfAbsent(name, k -> new Semaphore(1));
    }

    private static Result execute(McpConfig.HostTool tool, ToolContext ctx) {
        var out = new TailBuffer(DEFAULT_MAX_OUTPUT);
        var err = new TailBuffer(DEFAULT_MAX_OUTPUT);
        var start = System.nanoTime();
        boolean timedOut = false;
        int exitCode;
        Process process = null;
        try {
            var pb = new ProcessBuilder("bash", "-c", tool.command());
            pb.environment().put("ISX_HOST_TOOL", tool.name());
            pb.redirectErrorStream(false);
            process = pb.start();
            var started = process;
            // From a virtual thread, as the kill waits and cancellation arrives on the protocol reader.
            ctx.onCancel(() -> Thread.startVirtualThread(() -> destroyTree(started)));
            started.getOutputStream().close();
            var stdoutReader = Thread.startVirtualThread(() -> {
                try (var is = started.getInputStream()) {
                    is.transferTo(out);
                } catch (Exception ignored) {}
            });
            var stderrReader = Thread.startVirtualThread(() -> {
                try (var is = started.getErrorStream()) {
                    is.transferTo(err);
                } catch (Exception ignored) {}
            });
            if (tool.timeout() > 0) {
                if (!started.waitFor(tool.timeout(), TimeUnit.SECONDS)) {
                    timedOut = true;
                    destroyTree(started);
                }
            } else {
                started.waitFor();
            }
            exitCode = started.isAlive() ? -1 : started.exitValue();
            stdoutReader.join(2000);
            stderrReader.join(2000);
        } catch (InterruptedException e) {
            if (process != null) destroyTree(process);
            Thread.currentThread().interrupt();
            throw new ToolError(ToolError.Code.UNAVAILABLE,
                    "host tool '" + tool.toolName() + "' was interrupted", e);
        } catch (Exception e) {
            if (process != null) destroyTree(process);
            throw new ToolError(ToolError.Code.UNAVAILABLE,
                    "host tool '" + tool.toolName() + "' failed to run: " + e.getMessage(), e);
        }
        var durationMs = (System.nanoTime() - start) / 1_000_000;
        return new Result(exitCode, out.text(), err.text(),
                out.total(), err.total(), durationMs, timedOut,
                out.truncated() || err.truncated());
    }

    /**
     * Kill the tool's whole process tree: {@code bash -c 'a; b'} or {@code a | b} runs children
     * that outlive {@code bash}, holding its pipes and overlapping the next call once the slot is
     * released. The descendants are listed before {@code bash} dies, since they are no longer its
     * descendants once it has, and each gets up to five seconds in all to exit.
     */
    private static void destroyTree(Process process) {
        var descendants = process.descendants().toList();
        descendants.forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        var interrupted = Thread.interrupted();
        try {
            process.waitFor(5, TimeUnit.SECONDS);
            for (var handle : descendants) {
                var left = deadline - System.nanoTime();
                if (left <= 0) break;
                try {
                    handle.onExit().get(left, TimeUnit.NANOSECONDS);
                } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
                    break;
                }
            }
        } catch (InterruptedException e) {
            interrupted = true;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }
}
