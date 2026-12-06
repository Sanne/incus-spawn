package dev.incusspawn.mcp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * The guest-side Node runners of the agents whose runs go through one
 * ({@link DelegateAgent#usesRunner}), as {@code node -e} runs them: the I/O they share
 * ({@code mcp/runner-io.cjs}), then the agent's own script.
 */
final class WorkerRunners {

    /** Loaded on first use, so non-MCP commands pay nothing at startup or in the native image heap. */
    private static final java.util.Map<DelegateAgent, String> LOADED = new java.util.concurrent.ConcurrentHashMap<>();

    private WorkerRunners() {}

    static String of(DelegateAgent agent) {
        var script = switch (agent) {
            case CODEX -> "codex-runner.cjs";
            case PI -> "pi-runner.cjs";
            case OPENCODE -> "opencode-runner.cjs";
            case ANTIGRAVITY -> "antigravity-runner.cjs";
            default -> throw new IllegalArgumentException(agent.id + " has no runner");
        };
        return LOADED.computeIfAbsent(agent, a -> resource("runner-io.cjs") + resource(script));
    }

    private static String resource(String name) {
        try (var in = WorkerRunners.class.getResourceAsStream("/mcp/" + name)) {
            if (in == null) throw new IllegalStateException("missing runner resource " + name);
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read runner " + name, e);
        }
    }
}
