package dev.incusspawn.lifecycle;

import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.proxy.ProofToken;
import dev.incusspawn.tool.ToolDefLoader;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * config.yaml and the tool definitions as one command reads them (#3637): each at the first step
 * that needs it, and once, however many of the steps before a shell do. The start's ready timeouts
 * and proofs, the CA check, the account-identity reconcile and the action's resolver each read them
 * again before, while the person waited.
 *
 * <p>One is made per command and never kept beyond it: what a long-lived process ({@code isx mcp},
 * the TUI) does next must see a config.yaml changed since.
 */
public final class HostReads {

    private final Function<List<String>, ToolDefLoader> loader;
    private SpawnConfig config;
    private ToolDefLoader tools;
    private CompletableFuture<ProofToken.Declared> declared;

    private HostReads(Function<List<String>, ToolDefLoader> loader) {
        this.loader = loader;
    }

    /**
     * For a command that only makes an instance ready: its {@link #tools} never include a project's
     * {@code .incus-spawn/tools/}, so the directory isx runs from (for {@code isx mcp}, whatever
     * repository the agent was started in) is not even read.
     */
    public static HostReads forStart() {
        return new HostReads(ToolDefLoader::withoutProjectTools);
    }

    /**
     * For a command that goes on to resolve the instance's actions, which may be a project's own:
     * its {@link #tools} include them. The proofs still take only the trusted definition of each
     * name ({@link dev.incusspawn.proxy.ToolProxyResolver#proxyToolSetups(SpawnConfig, ToolDefLoader)}).
     */
    public static HostReads forActions() {
        return new HostReads(ToolDefLoader::new);
    }

    /**
     * config.yaml. One that could not be read, which {@link SpawnConfig#load} answers with an empty
     * config, is not kept: the next step reads the file again.
     */
    public synchronized SpawnConfig config() {
        if (config != null) return config;
        var read = SpawnConfig.load();
        if (read.unreadableReason() == null) config = read;
        return read;
    }

    /** The tools under {@link #config}'s search paths; not kept when config.yaml could not be read. */
    public synchronized ToolDefLoader tools() {
        if (tools != null) return tools;
        var current = config();
        var found = loader.apply(current.getSearchPaths());
        if (current.unreadableReason() == null) tools = found;
        return found;
    }

    /**
     * What a start's proofs need, read as {@link ProofToken#declaredInBackground} does, once. One
     * made from a config.yaml that could not be read is not kept either, so a delivery tried
     * again reads the file again.
     */
    synchronized CompletableFuture<ProofToken.Declared> declaredInBackground() {
        // join() cannot throw: declaredInBackground answers a failure with a value
        if (declared == null || declared.isDone() && declared.join().settings().unreadableReason() != null) {
            declared = ProofToken.declaredInBackground(this::config, this::tools);
        }
        return declared;
    }

    /** Gives {@code incus} its ready timeouts from {@link #config}, before a step that needs them. */
    void giveReadyTimeouts(IncusClient incus) {
        try {
            var read = config();
            // The client keeps what it is given, so one that could not be read is not given
            if (read.unreadableReason() == null) incus.readyTimeoutsFrom(read);
        } catch (RuntimeException e) {
            // The client then reads config.yaml itself, and takes the defaults when it cannot
        }
    }

    /**
     * Forgets what was read, for a step that waited for another isx: the wait can last minutes, and
     * what an instance is given must not come from a config.yaml changed meanwhile.
     */
    synchronized void readAgain() {
        config = null;
        tools = null;
        declared = null;
    }
}
