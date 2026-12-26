package dev.incusspawn.mcp;

import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceStatus;
import dev.incusspawn.lifecycle.TemplateLock;

import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.List;
import java.util.Map;

/**
 * Everything the MCP tools do to Incus, behind one seam so the session logic can be tested
 * without a daemon. {@link IncusInstanceBackend} is the real one.
 */
interface InstanceBackend {

    /**
     * Not a config key: the instance's Incus status ({@code Running}, {@code Stopped}, ...), which
     * {@link #metadata} and {@link #mcpInstances} add from the same read, so knowing it costs no
     * request. No {@code user.incus-spawn.*} key can collide with it.
     */
    String STATUS = "status";

    /**
     * Not a config key either: when Incus made the instance's record ({@code created_at}), from
     * the same read as {@link #STATUS}. A copy is listed, with the config its request stamped,
     * from that moment, while its files are still being copied, and the time never changes:
     * of two instances, the one made first was always visible first.
     */
    String CREATED_AT = "created_at";

    /**
     * Not a config key: when Incus last started the instance ({@code last_used_at}), from the same
     * read as {@link #STATUS}; every start sets it, a restart after a host reboot included.
     */
    String LAST_USED_AT = "last_used_at";

    /** Not a config key: the instance's Incus type ({@code container}, {@code virtual-machine}), from the same read. */
    String TYPE = "type";

    static boolean stopped(Map<String, String> metadata) {
        return "Stopped".equals(metadata.get(STATUS));
    }

    /** Whether Incus says it runs; true when the read carried no status, so nothing is refused on a guess. */
    static boolean running(Map<String, String> metadata) {
        return InstanceStatus.isRunning(metadata.getOrDefault(STATUS, "Running"));
    }

    /**
     * What {@code list_templates} shows about one template. {@code delegateModel} is the model
     * its Claude Code is configured with, null for Claude Code's own default. {@code projectLocal} when the
     * image was built from a repository's {@code .incus-spawn/} definitions. {@code definitions}
     * are the ones it was described from, which {@link #create} branches with rather than
     * loading them again; never shown to the agent.
     */
    record TemplateInfo(String name, String description, boolean built, boolean stale,
                        List<String> tools, String delegateModel, boolean projectLocal,
                        Map<String, ImageDef> definitions) {
        boolean supportsDelegate() {
            return defaultAgent() != DelegateAgent.UNKNOWN;
        }

        DelegateAgent defaultAgent() {
            return tools.contains("claude") ? DelegateAgent.CLAUDE
                    : tools.contains("codex") ? DelegateAgent.CODEX
                    : tools.contains("pi") ? DelegateAgent.PI
                    : tools.contains("opencode") ? DelegateAgent.OPENCODE
                    : tools.contains("antigravity") ? DelegateAgent.ANTIGRAVITY : DelegateAgent.UNKNOWN;
        }

        List<DelegateAgent> agents() {
            return java.util.Arrays.stream(DelegateAgent.values()).filter(a -> a != DelegateAgent.UNKNOWN && tools.contains(a.id)).toList();
        }

        String model(DelegateAgent agent) {
            var def = definitions.get(name);
            if (def != null) return IncusInstanceBackend.delegateModel(def, definitions, agent.id);
            return agent == defaultAgent() ? delegateModel : null;
        }

        /** The {@code effort} {@code agent}'s tool is configured with, null when unset or unknown. */
        String effort(DelegateAgent agent) {
            var def = definitions.get(name);
            return def == null ? null : IncusInstanceBackend.delegateEffort(def, definitions, agent.id);
        }
    }

    /**
     * Every template the trusted definitions know (never the working directory's
     * {@code .incus-spawn/}), with what Incus says about each.
     */
    List<TemplateInfo> templates();

    /** One template, as {@link #templates()} would describe it, without listing every instance. */
    java.util.Optional<TemplateInfo> template(String name);

    /**
     * The subset of {@link #templates()} whose names are in {@code names}, in definition order,
     * loaded in one pass instead of reloading trusted definitions per template.
     */
    default Map<String, TemplateInfo> templates(java.util.Set<String> names) {
        if (names.isEmpty()) return Map.of();
        var out = new java.util.LinkedHashMap<String, TemplateInfo>();
        for (var info : templates()) {
            if (names.contains(info.name())) out.put(info.name(), info);
        }
        return out;
    }

    /**
     * {@link #templates(java.util.Set)}, each described from {@code every}, a listing
     * {@link #instances()} already read, so it asks Incus nothing more.
     */
    default Map<String, TemplateInfo> templates(java.util.Set<String> names, Map<String, Map<String, String>> every) {
        return templates(names);
    }

    /**
     * Keep {@code template} in place until closed: a rebuild of it waits to swap it (#1212). Held
     * from looking the template up until {@link #create} has copied it.
     */
    default TemplateLock.Held holdTemplate(String template) {
        return () -> {};
    }

    /**
     * Branch {@code template}, as {@link #template} described it, into {@code name} exactly as
     * {@code isx branch} would, with {@code stamps} written by the copy itself. Throws
     * {@link ToolError} on refusal.
     */
    CreatedInstance create(TemplateInfo template, String name, Map<String, String> stamps, NetworkMode networkMode);

    /**
     * Branch the instance {@code source}, which descends from {@code lineage}, into {@code name}
     * exactly as {@code isx branch <name> --from <source>} would: the source's account pins and
     * files, every other setting at its default, with {@code stamps} written by the copy itself. Throws
     * {@link ToolError} on refusal.
     */
    CreatedInstance fork(TemplateInfo lineage, String source, String name, Map<String, String> stamps, NetworkMode networkMode);

    /** {@code accounts} are the credential account pins the branch stamped, by namespace. */
    record CreatedInstance(String name, String ip, String workdir, Map<String, String> accounts,
                           String networkMode, String instanceType) {}

    /**
     * Delete an instance known to exist, as {@code isx destroy} does. Does not tell the proxy:
     * call {@link #refreshProxy()} once after a batch.
     */
    void destroy(String name);

    /**
     * Destroy an instance only if {@code session} still holds it -- and, with {@code onlyIfStopped},
     * only if it is still stopped -- for a caller that does not: the orphan sweep. Marks it {@link dev.incusspawn.incus.Metadata#OP_DELETING} first and
     * re-reads the holder under that mark; an adoption stamps first and reads the mark after
     * ({@link McpSession#adopt}), so of the two, one always sees the other. Returns whether it
     * was destroyed, and throws {@link ToolError} when another isx process holds its lock; like
     * {@link #destroy}, does not tell the proxy.
     */
    boolean destroyIfHeldBy(String name, String session, boolean onlyIfStopped);

    /**
     * Stop a running instance only if {@code session} still holds it, for a caller that does
     * not: the orphan sweep stopping a dormant one. Like {@link #destroyIfHeldBy}, marks it
     * {@link dev.incusspawn.incus.Metadata#OP_STOPPING} first and re-reads the holder under the
     * mark; then writes {@code stamps} and stops it. Returns whether it was stopped; throws
     * {@link ToolError} when another isx process holds its lock or Incus fails.
     */
    boolean stopIfHeldBy(String name, String session, Map<String, String> stamps);

    /**
     * Stop a running instance, as the TUI does: under its lock, marked
     * {@link dev.incusspawn.incus.Metadata#OP_STOPPING} meanwhile. Throws {@link ToolError} when another isx process holds the lock or the stop fails.
     * {@code incarnation} and {@code lastUsed} are its {@link #CREATED_AT} and {@link #LAST_USED_AT},
     * from the caller's read: its guest's reading is kept just before the stop under the first,
     * with the second (#2752); a blank incarnation keeps none.
     */
    void stop(String name, String incarnation, String lastUsed);

    /**
     * Start a stopped instance as {@code isx shell} would before opening a shell: proxy check,
     * static IP and CA repair, then the start, under the instance's lock. Throws
     * {@link ToolError} on refusal.
     */
    void start(String name);

    /**
     * The CPU time a running instance has used since it started, in nanoseconds, from its Incus
     * state (no exec); -1 when Incus cannot say.
     */
    long cpuUsage(String name);

    /** Tell the proxy instances went away, so a reused address never maps to one of them. */
    void refreshProxy();

    /**
     * What the proxy counted of every instance's model calls ({@code /activity}). Throws
     * {@link ToolError} when the proxy cannot say: down, or older than the endpoint.
     */
    dev.incusspawn.proxy.ProxyActivity proxyActivity();

    /**
     * The instance's {@code user.incus-spawn.*} config and its {@link #STATUS}, or null if Incus says it does not exist.
     * Throws when Incus cannot be asked, so that is never mistaken for the instance being gone.
     */
    Map<String, String> metadata(String name);

    /**
     * The account an instance pinned to {@code pinned} (null for none) uses in
     * {@code namespace} now: the pin, or the configured default, which the user may change at
     * any time. A pin that does not resolve to a usable account is returned as it was pinned.
     */
    String effectiveAccount(String namespace, String pinned);

    /** Set config keys in one write; a null value removes the key. */
    void stamp(String name, Map<String, String> config);

    /**
     * Give running {@code name}, as {@link #metadata} just read it, its instance secret and proofs
     * if its boot lacks them, as {@code isx shell} would: a box Incus restarted itself, after a host
     * reboot say, comes back with an empty {@code /run/isx}, and its agent's calls are refused
     * until then (#1975). Free while the boot holds them; never throws, a failure is warned.
     */
    void giveSecretIfMissing(String name, Map<String, String> metadata);

    /** Instances whose config carries an MCP session, with their config and {@link #STATUS}. */
    Map<String, Map<String, String>> mcpInstances();

    /**
     * Every instance, templates included, with its config and {@link #STATUS}, from the one listing
     * {@link #mcpInstances} reads: for a caller that needs both, which then reads it once.
     */
    Map<String, Map<String, String>> instances();

    /** The part of {@link #instances()} that {@link #mcpInstances()} gives. */
    static Map<String, Map<String, String>> mcpPart(Map<String, Map<String, String>> every) {
        var result = new java.util.LinkedHashMap<String, Map<String, String>>();
        every.forEach((name, config) -> {
            if (config.containsKey(dev.incusspawn.incus.Metadata.MCP_SESSION)) result.put(name, config);
        });
        return result;
    }

    /**
     * Run a script as agentuser in a login shell, killed once {@code limit} has passed and given
     * up on shortly after, throwing {@link dev.incusspawn.incus.ExecTimeLimitException}: for isx's
     * own scripts, which no cancel ends (#3621).
     */
    int execWithin(String name, String script, InputStream stdin, OutputStream stdout, OutputStream stderr, Duration limit);

    /**
     * {@link #execWithin} for as long as the script runs. {@code why} says why no limit is right for
     * this caller, as {@link dev.incusspawn.incus.GuestExec.LimitStage#unbounded} asks: this method
     * cannot say it for all of them (#3839).
     */
    int execUnbounded(String name, String script, InputStream stdin, OutputStream stdout, OutputStream stderr, String why);

    /**
     * Run one of isx's own read-only scripts as agentuser, but without a login shell (nothing
     * the user's profile does runs first), killed once {@code limit} has passed and given up on
     * shortly after (throwing): for asking an instance that may never answer something the
     * caller can do without.
     */
    int probe(String name, String script, OutputStream stdout, Duration limit);

    /**
     * {@link #probe} for a script that goes on until {@code hold} ends, which is its stdin. It
     * takes no turn among the probes, which it would keep for as long as it waits.
     */
    int probeHeld(String name, String script, InputStream hold, OutputStream stdout, Duration limit);

    /**
     * Run the script that ends a cancelled exec, as agentuser without a login shell and bounded
     * by {@code limit} as {@link #probe} is, but never waiting behind other probes for its turn.
     * Its output is dropped.
     */
    IncusClient.ExecResult endRun(String name, String script, Duration limit);
}
