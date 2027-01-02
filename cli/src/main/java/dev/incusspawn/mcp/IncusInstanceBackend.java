package dev.incusspawn.mcp;

import dev.incusspawn.incus.GuestExec;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import dev.incusspawn.BuildInfo;
import dev.incusspawn.command.InstancePrep;
import dev.incusspawn.command.InstanceStart;
import dev.incusspawn.config.AccountResolver;
import dev.incusspawn.config.BuildSource;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.InstanceStatus;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.BranchFlow;
import dev.incusspawn.lifecycle.HostIntegration;
import dev.incusspawn.lifecycle.InstanceDestroyer;
import dev.incusspawn.lifecycle.InstanceLifecycle;
import dev.incusspawn.lifecycle.RuntimeSetup;
import dev.incusspawn.lifecycle.TemplateLock;
import dev.incusspawn.proxy.ProxyActivity;
import dev.incusspawn.proxy.ProxyHealthCheck;
import dev.incusspawn.RuntimeServices;
import dev.incusspawn.tool.ChainParameters;
import dev.incusspawn.tool.OpencodeSetup;
import dev.incusspawn.tool.PiSetup;
import dev.incusspawn.tui.InstanceLockManager;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.HostLock;

import java.io.InputStream;
import java.io.OutputStream;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * {@link InstanceBackend} over the real Incus daemon, through the same code paths as the CLI.
 * Definitions always come from {@link ImageDef#loadTrusted()}: {@code isx mcp} runs in whatever
 * repository the agent was started in, and its {@code .incus-spawn/} must not reach an agent's
 * instance -- not even by overriding a parent of an approved template.
 */
final class IncusInstanceBackend implements InstanceBackend {

    static final String AGENT_USER = "agentuser";
    static final String AGENT_HOME = "/home/agentuser";
    /** agentuser's uid (and gid) in every isx base image, as InstanceLifecycle's file pushes assume. */
    static final int AGENT_UID = 1000;

    private final IncusClient incus;
    private final InstanceLockManager locks;

    /** Where the guest's last reading is kept before a stop, for the overview to show while it is stopped (#2752). */
    java.util.function.Supplier<dev.incusspawn.command.KeptReads> kept = dev.incusspawn.command.KeptReads::host;

    IncusInstanceBackend(IncusClient incus, InstanceLockManager locks) {
        this.incus = incus;
        this.locks = locks;
    }

    /** Where commands run by default: the template's workdir, else agentuser's home. */
    static String workdir(Map<String, String> metadata) {
        return workdir(metadata == null ? "" : metadata.getOrDefault(Metadata.WORKDIR, ""));
    }

    private static String workdir(String workdir) {
        return workdir.isEmpty() ? AGENT_HOME : workdir;
    }

    /**
     * What {@code name} was built from, judged as the proxy judges a host route's caller
     * ({@link dev.incusspawn.proxy.InstanceRegistry#lineageOf}), from one listing.
     */
    dev.incusspawn.proxy.InstanceRegistry.Lineage lineage(String name) {
        var byName = dev.incusspawn.proxy.InstanceRegistry.configsByName(incus.listJsonConfig());
        var config = byName.get(name);
        if (config == null) return new dev.incusspawn.proxy.InstanceRegistry.Lineage("", true, "gone");
        return dev.incusspawn.proxy.InstanceRegistry.lineageOf(config, byName);
    }

    @Override
    public List<TemplateInfo> templates() {
        var defs = ImageDef.loadTrusted();
        var instances = instances();
        return defs.values().stream().map(def -> describe(def, defs, instances.get(def.getName()))).toList();
    }

    @Override
    public Optional<TemplateInfo> template(String name) {
        var defs = ImageDef.loadTrusted();
        var def = defs.get(name);
        return def == null ? Optional.empty() : Optional.of(describe(def, defs, metadata(name)));
    }

    @Override
    public Map<String, TemplateInfo> templates(java.util.Set<String> names) {
        if (names.isEmpty()) return Map.of();
        if (names.size() == 1) {
            var only = names.iterator().next();
            return template(only).map(t -> Map.of(only, t)).orElse(Map.of());
        }
        return describeFrom(names, ImageDef.loadTrusted(), instances());
    }

    @Override
    public Map<String, TemplateInfo> templates(java.util.Set<String> names, Map<String, Map<String, String>> every) {
        if (names.isEmpty()) return Map.of();
        return describeFrom(names, ImageDef.loadTrusted(), every);
    }

    /** The templates of {@code names} that are defined, in definition order, each from its config in {@code every}. */
    private static Map<String, TemplateInfo> describeFrom(java.util.Set<String> names, Map<String, ImageDef> defs,
                                                          Map<String, Map<String, String>> every) {
        var out = new LinkedHashMap<String, TemplateInfo>();
        for (var def : defs.values()) {
            if (names.contains(def.getName())) out.put(def.getName(), describe(def, defs, every.get(def.getName())));
        }
        return out;
    }

    private static TemplateInfo describe(ImageDef def, Map<String, ImageDef> defs, Map<String, String> config) {
        var built = config != null && Metadata.TYPE_BASE.equals(config.get(Metadata.TYPE));
        var stale = built && !BuildInfo.instance().version().equals(config.getOrDefault(Metadata.BUILD_VERSION, ""));
        var source = config == null ? null : BuildSource.fromJson(config.get(Metadata.BUILD_SOURCE));
        var tools = ImageDef.chain(def, defs).stream()
                .flatMap(d -> d.getTools().stream().map(ref -> ref.getName()))
                .distinct().toList();
        return new TemplateInfo(def.getName(), def.getDescription(), built, stale, tools, delegateModel(def, defs),
                source != null && source.usedProjectLocal(), defs);
    }

    /**
     * The {@code model} the {@code claude} tool is configured with, as the build folds the
     * chain's entries (#2934): null when none sets one. What the definition says: a template
     * built before a change to it is listed as {@code stale}.
     */
    static String delegateModel(ImageDef def, Map<String, ImageDef> defs) {
        return delegateModel(def, defs, "claude");
    }

    /**
     * The {@code model} of {@code agent}'s tool, as {@link #delegateModel(ImageDef, Map)} reads
     * Claude's. opencode's and Pi's are given with the provider in front, {@code <provider>/<model>},
     * the form both CLIs' {@code --model} reads, with Pi's own name for the provider
     * ({@code google-vertex} for isx's {@code vertex}): a coordinator passes it back to
     * {@code delegate}, whose runners pass no provider of their own. A gateway's
     * {@code zai-org/glm-5-3} alone would reach opencode as provider {@code zai-org}, and Pi would
     * look for it, or {@code anthropic/...}, under every provider rather than the template's.
     */
    static String delegateModel(ImageDef def, Map<String, ImageDef> defs, String agent) {
        var chosen = chosen(def, defs, agent);
        var model = chosen.get("model");
        if (model == null) return null;
        if (DelegateAgent.OPENCODE.id.equals(agent))
            return chosen.getOrDefault("provider", OpencodeSetup.DEFAULT_PROVIDER) + "/" + model;
        if (DelegateAgent.PI.id.equals(agent))
            return PiSetup.delegateProvider(chosen.getOrDefault("provider", PiSetup.DEFAULT_PROVIDER),
                    ImageDef.resolveAccounts(def, defs)) + "/" + model;
        return model;
    }

    /** The {@code effort} of {@code agent}'s tool, folded as {@link #delegateModel(ImageDef, Map, String)}'s model. */
    static String delegateEffort(ImageDef def, Map<String, ImageDef> defs, String agent) {
        return chosen(def, defs, agent).get("effort");
    }

    /**
     * The parameters the chain through {@code def} writes for {@code agent}'s tool, folded as the
     * build folds them ({@link ChainParameters}), no default applied; empty for a tool isx does not know.
     */
    private static Map<String, String> chosen(ImageDef def, Map<String, ImageDef> defs, String agent) {
        // Trusted tools alone: isx mcp serves trusted templates, never a project's .incus-spawn/tools/
        var tools = RuntimeServices.toolDefLoader().trustedToolSetups();
        var setup = tools.get(agent);
        return setup == null ? Map.of() : ChainParameters.chosen(def, defs, setup, tools::get);
    }

    @Override
    public TemplateLock.Held holdTemplate(String template) {
        try {
            return TemplateLock.reading(template, dev.incusspawn.util.BuildOutput.bound());
        } catch (HostLock.HostLockException e) {
            throw new ToolError(ToolError.Code.BUSY, "template '" + template + "' is being rebuilt; try again. " + e.getMessage());
        }
    }

    @Override
    public CreatedInstance create(TemplateInfo info, String name, Map<String, String> stamps, NetworkMode networkMode) {
        return branch(info, info.name(), name, stamps, networkMode);
    }

    @Override
    public CreatedInstance fork(TemplateInfo lineage, String source, String name, Map<String, String> stamps, NetworkMode networkMode) {
        // BranchFlow resolves a branch of a branch already: the leaf template from PROFILE, the
        // source's own pins on top of the template's.
        return branch(lineage, source, name, stamps, networkMode);
    }

    private CreatedInstance branch(TemplateInfo info, String template, String name, Map<String, String> stamps, NetworkMode networkMode) {
        // Exactly `isx branch <name> --from <template>`: the requested network mode, accounts,
        // KVM and resource defaults; no GUI, no inbox.
        // Nor may it make another coordinator (#915): only `isx branch --mcp-client` grants that.
        if (stamps.containsKey(Metadata.MCP_CALLER)) {
            throw new IllegalArgumentException("an instance made through isx mcp may not call isx mcp");
        }
        // Nor a workshop instance (#3337): only the host's isx workshop makes one
        if (stamps.containsKey(Metadata.WORKSHOP_SESSION)) {
            throw new IllegalArgumentException("an instance made through isx mcp may not be a workshop instance");
        }
        var request = BranchFlow.Request.defaults(template, name, networkMode).withExtraConfig(stamps);
        BranchFlow.Preflight preflight;
        try {
            // The trusted definitions the template was just checked against, not a second load.
            preflight = BranchFlow.preflight(incus, request, info.definitions());
        } catch (BranchFlow.BranchException e) {
            // A missing credential, a CA mismatch, a name in use, the proxy down: the user has to
            // act before this can succeed, so it is not a failure worth retrying as is.
            throw new ToolError(ToolError.Code.REFUSED, "cannot create an instance from " + template + ": " + e.getMessage());
        }
        RuntimeSetup.RuntimeConfig runtime;
        try (var ignored = BuildOutput.branchHeader(InstanceName.of(name).shown(), InstanceName.of(template).shown())) {
            runtime = BranchFlow.create(incus, preflight);
        } catch (RuntimeException e) {
            // A half-made branch is useless to the agent and invisible to the user; take it away.
            try {
                if (incus.exists(name)) {
                    destroy(name);
                    refreshProxy();
                }
            } catch (RuntimeException cleanup) {
                McpLog.log("could not remove the failed instance " + name
                        + ": " + cleanup.getMessage());
            }
            throw new ToolError(ToolError.Code.UNAVAILABLE, "creating " + name + " from " + template + " failed: " + e.getMessage());
        }
        // The request starts it, so the runtime config read before the start is always there.
        var ip = runtime.staticIp();
        var mode = preflight.request().networkMode();
        var networkModeStr = mode == NetworkMode.AIRGAP ? "airgap" : mode == NetworkMode.PROXY_ONLY ? "proxy-only" : "full";
        var instanceTypeStr = preflight.defaults().machineType().incusApiType();
        return new CreatedInstance(name, ip.isEmpty() ? null : ip, workdir(runtime.workdir()), preflight.accounts(),
                networkModeStr, instanceTypeStr);
    }

    @Override
    public String effectiveAccount(String namespace, String pinned) {
        try {
            return AccountResolver.effectiveAccount(SpawnConfig.load(), namespace, pinned);
        } catch (AccountResolver.UnknownAccountException e) {
            // A pin to an account that is gone or incomplete: the check through the proxy fails
            // closed on it, so the pin is all the cache key needs.
            return pinned == null ? "" : pinned;
        }
    }

    /**
     * Another isx process holds {@code name}'s lock: the same words as {@code isx start} and
     * {@code isx destroy} use for it.
     */
    private static ToolError inUse(String name) {
        return new ToolError(ToolError.Code.BUSY, "'" + name + "' is in use by another isx process. " + InstanceStart.BUSY_ADVICE);
    }

    @Override
    public void destroy(String name) {
        var lock = locks.tryAcquire(name, Metadata.OP_DELETING);
        if (lock.isEmpty()) throw inUse(name);
        try (var held = lock.get()) {
            InstanceDestroyer.deleteHeld(incus, InstanceName.of(name));
            vmBootsHoldingSecret.remove(name);
            bootsUnread.remove(name);
        }
    }

    @Override
    public boolean destroyIfHeldBy(String name, String session, boolean onlyIfStopped) {
        var lock = locks.tryAcquire(name, Metadata.OP_DELETING);
        if (lock.isEmpty()) throw inUse(name);
        try (var held = lock.get()) {
            return InstanceDestroyer.deleteHeldIf(incus, InstanceName.of(name),
                    instance -> session.equals(instance.path("config").path(Metadata.MCP_SESSION).asText(null))
                            // Started since the caller saw it stopped: someone may be in it now.
                            && (!onlyIfStopped || "Stopped".equals(instance.path("status").asText())))
                    .isPresent();
        } catch (IncusException e) {
            throw new ToolError(ToolError.Code.UNAVAILABLE, "cannot remove '" + name + "': " + e.getMessage());
        }
    }

    @Override
    public boolean stopIfHeldBy(String name, String session, Map<String, String> stamps) {
        var lock = locks.tryAcquire(name, Metadata.OP_STOPPING);
        if (lock.isEmpty()) throw inUse(name);
        try (var held = lock.get()) {
            // Under the mark, so an adoption stamping meanwhile is seen here or sees the mark.
            var incarnation = new java.util.concurrent.atomic.AtomicReference<String>("");
            var lastUsed = new java.util.concurrent.atomic.AtomicReference<String>("");
            return InstanceDestroyer.stopMarkedIf(incus, name,
                    instance -> {
                        incarnation.set(instance.path("created_at").asText(""));
                        lastUsed.set(instance.path("last_used_at").asText(""));
                        return session.equals(instance.path("config").path(Metadata.MCP_SESSION).asText(null))
                                && InstanceStatus.isRunning(instance);
                    },
                    // Stamped first: stopped without it, the next sweep would destroy it as any stopped orphan.
                    () -> {
                        incus.configUpdate(name, new java.util.HashMap<String, Object>(stamps));
                        HostIntegration.stoppingAll(InstanceName.of(name), BuildOutput.bound());
                        kept.get().beforeStop(incus, name, incarnation.get(), lastUsed.get());
                    },
                    () -> {
                        HostIntegration.stopFailedAll(incus, InstanceName.of(name), BuildOutput.bound());
                        unstampIfRunning(name, stamps);
                    });
        } catch (IncusException e) {
            throw new ToolError(ToolError.Code.UNAVAILABLE, "could not stop '" + name + "': " + e.getMessage());
        }
    }

    /**
     * After a stop that failed: take {@code stamps} back if the instance still runs, so a later stop
     * by anything else is not taken for the sweep's. Left on one that stopped after all, which
     * without them would be destroyed as any stopped orphan; best effort, a failure is the
     * stop's to report.
     */
    private void unstampIfRunning(String name, Map<String, String> stamps) {
        try {
            var instance = incus.instanceMetadataOrThrow(name);
            if (instance == null || "Stopped".equals(instance.path("status").asText())) return;
            var unset = new java.util.HashMap<String, Object>();
            stamps.keySet().forEach(k -> unset.put(k, null));
            incus.configUpdate(name, unset);
        } catch (RuntimeException ignored) {
            // The stamp only lengthens a later grace period: never worth hiding the stop's failure.
        }
    }

    @Override
    public long cpuUsage(String name) {
        return incus.cpuUsage(name);
    }

    @Override
    public void stop(String name, String incarnation, String lastUsed) {
        var lock = locks.tryAcquire(name, Metadata.OP_STOPPING);
        if (lock.isEmpty()) throw inUse(name);
        try (var held = lock.get()) {
            incus.setPendingOperation(name, Metadata.OP_STOPPING);
            try {
                HostIntegration.stopAll(incus, InstanceName.of(name), BuildOutput.bound(), () -> {
                    kept.get().beforeStop(incus, name, incarnation, lastUsed);
                    incus.stop(name);
                });
            } finally {
                incus.clearPendingOperation(name);
            }
        } catch (IncusException e) {
            throw new ToolError(ToolError.Code.UNAVAILABLE, "could not stop '" + name + "': " + e.getMessage());
        }
    }

    @Override
    public void start(String name) {
        var lock = locks.tryAcquire(name, Metadata.OP_STARTING);
        if (lock.isEmpty()) throw inUse(name);
        try (var held = lock.get()) {
            InstancePrep.prepare(incus, InstanceName.of(name), dev.incusspawn.util.BuildOutput.bound());
        } catch (InstancePrep.Refused e) {
            if (e.missing()) throw new ToolError(ToolError.Code.NOT_FOUND, "'" + name + "' does not exist.");
            throw new ToolError(ToolError.Code.REFUSED, "could not start '" + name + "': " + e.getMessage());
        } catch (IncusException e) {
            throw new ToolError(ToolError.Code.UNAVAILABLE, "could not start '" + name + "': " + e.getMessage());
        }
    }

    @Override
    public void refreshProxy() {
        InstanceDestroyer.refreshProxy();
    }

    /** Where the proxy's health endpoint listens: on Linux a bridge read, so kept until it fails. */
    private volatile String proxyAddress;

    @Override
    public ProxyActivity proxyActivity() {
        try {
            var address = proxyAddress;
            if (address == null) proxyAddress = address = ProxyHealthCheck.healthAddress(incus);
            return ProxyActivity.fetch(address);
        } catch (RuntimeException e) {
            proxyAddress = null;
            // An outdated proxy answers the same until the user restarts it: a retry cannot help.
            var code = e instanceof ProxyActivity.Outdated ? ToolError.Code.REFUSED : ToolError.Code.UNAVAILABLE;
            throw new ToolError(code, e.getMessage() + "; ask the user to check it with: isx proxy status");
        }
    }

    @Override
    public Map<String, String> metadata(String name) {
        // Only a 404 means gone: a refused or failed read would otherwise drop a live instance.
        JqValue raw;
        try {
            raw = incus.instanceMetadataOrThrow(name);
        } catch (IncusException e) {
            throw new ToolError(ToolError.Code.UNAVAILABLE, "cannot read '" + name + "' from Incus right now (" + e.getMessage()
                    + "); isx did not change it, so try again.");
        }
        return raw == null || raw.isNull() ? null : configOf(raw);
    }

    @Override
    public void stamp(String name, Map<String, String> config) {
        incus.configUpdate(name, new java.util.HashMap<String, Object>(config));
    }

    /**
     * The boot of each VM whose guest was last found holding its secret, by name: only the guest
     * can say, and a probe per call would cost every exec one. A VM restarted by Incus has a new
     * boot, and is asked again; one rebooted in place is not seen until {@code isx shell}.
     */
    private final Map<String, String> vmBootsHoldingSecret = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * How long a boot whose probe or delivery ran but could not be read is not asked again. Its
     * guest's root may be blocking the command, which would cost every call its limit (the
     * delivery's two minutes, for a container too); or the guest may only be slow, and must get
     * its secret once it answers in time.
     */
    static final java.time.Duration UNREAD_RETRY = java.time.Duration.ofMinutes(5);

    private record UnreadBoot(String boot, long askedAt) {}

    /** Each instance whose boot last could not be read, by name. */
    private final Map<String, UnreadBoot> bootsUnread = new java.util.concurrent.ConcurrentHashMap<>();

    /** Tests' seam: the clock {@link #bootsUnread} is timed on, in nanoseconds. */
    java.util.function.LongSupplier nanoClock = System::nanoTime;

    @Override
    public void giveSecretIfMissing(String name, Map<String, String> metadata) {
        var boot = metadata.getOrDefault(LAST_USED_AT, "");
        if ("virtual-machine".equals(metadata.get(TYPE))) {
            if (!boot.isEmpty() && boot.equals(vmBootsHoldingSecret.get(name))) return;
        } else if (InstanceLifecycle.secretRecordedForBoot(boot, metadata.getOrDefault(Metadata.INSTANCE_PROOF_ID, ""),
                metadata.getOrDefault(Metadata.INSTANCE_SECRET_BOOT, ""))) {
            return;
        }
        var unread = bootsUnread.get(name);
        if (!boot.isEmpty() && unread != null && boot.equals(unread.boot())
                && nanoClock.getAsLong() - unread.askedAt() < UNREAD_RETRY.toNanos()) {
            return;
        }
        try {
            // A missed boot only: the delivery wants the whole instance, and this read is its first request
            var instance = incus.instanceMetadataOrThrow(name);
            if (instance == null) return;
            var found = InstanceLifecycle.giveSecretIfMissing(incus, InstanceName.of(name), instance, dev.incusspawn.util.BuildOutput.bound());
            var asked = instance.pathText("last_used_at", "");
            if (found == InstanceLifecycle.BootSecret.UNREAD) {
                if (bootsUnread.size() >= 1024) {
                    long now = nanoClock.getAsLong();
                    bootsUnread.values().removeIf(u -> now - u.askedAt() >= UNREAD_RETRY.toNanos());
                }
                bootsUnread.put(name, new UnreadBoot(asked, nanoClock.getAsLong()));
                return;
            }
            bootsUnread.remove(name);
            if (found == InstanceLifecycle.BootSecret.HELD
                    && IncusClient.machineType(instance) == dev.incusspawn.incus.MachineType.VM) {
                if (vmBootsHoldingSecret.size() >= 1024) vmBootsHoldingSecret.clear();
                vmBootsHoldingSecret.put(name, asked);
            }
        } catch (IncusException e) {
            // The read; the command still runs: without its proofs the proxy refuses its credentials, which is safe
            McpLog.log("could not give " + name + " its instance secret: " + e.getMessage());
        }
    }

    @Override
    public Map<String, Map<String, String>> mcpInstances() {
        return InstanceBackend.mcpPart(instances());
    }

    @Override
    public int execWithin(String name, String script, InputStream stdin, OutputStream stdout, OutputStream stderr, Duration limit) {
        return login(GuestExec.in(incus, name).within(limit), script, stdin, stdout, stderr);
    }

    @Override
    public int execUnbounded(String name, String script, InputStream stdin, OutputStream stdout, OutputStream stderr, String why) {
        return login(GuestExec.in(incus, name).unbounded(why), script, stdin, stdout, stderr);
    }

    private static int login(GuestExec.CommandStage stage, String script, InputStream stdin, OutputStream stdout, OutputStream stderr) {
        var run = stage.loginShell(AGENT_USER, script);
        return (stdin == null ? run.stream(stdout, stderr) : run.piped(stdin, stdout, stderr)).orThrow().exitCode();
    }

    @Override
    public int probe(String name, String script, OutputStream stdout, Duration limit) {
        return incus.execProbe(name, AGENT_UID, AGENT_HOME, script, stdout, limit);
    }

    @Override
    public int probeHeld(String name, String script, InputStream hold, OutputStream stdout, Duration limit) {
        return GuestExec.in(incus, name).within(limit).as(AGENT_UID, AGENT_UID, AGENT_HOME, "sh", "-c", script)
                .piped(hold, stdout, OutputStream.nullOutputStream()).orThrow().exitCode();
    }

    @Override
    public IncusClient.ExecResult endRun(String name, String script, Duration limit) {
        return GuestExec.in(incus, name).within(limit).as(AGENT_UID, AGENT_UID, AGENT_HOME, "sh", "-c", script)
                .stream(OutputStream.nullOutputStream(), OutputStream.nullOutputStream()).orThrow();
    }

    /** Every instance's {@code user.incus-spawn.*} config, from one listing. */
    @Override
    public Map<String, Map<String, String>> instances() {
        var result = new LinkedHashMap<String, Map<String, String>>();
        JqValue list;
        try {
            list = incus.listJsonConfig();
        } catch (Exception e) {
            throw new ToolError(ToolError.Code.UNAVAILABLE, "cannot list Incus instances: " + e.getMessage());
        }
        for (var instance : list.asList()) {
            if (!(instance instanceof JqObject obj)) continue;
            result.put(JsonRpc.text(obj, "name", ""), configOf(instance));
        }
        return result;
    }

    private static Map<String, String> configOf(JqValue instance) {
        var config = instance instanceof JqObject obj ? obj.getField("config") : JsonRpc.nullNode();
        var result = new LinkedHashMap<String, String>();
        if (config instanceof JqObject object) {
            object.forEach((key, value) -> {
                if (key.startsWith(Metadata.PREFIX)) result.put(key, JsonRpc.text(value));
            });
        }
        var status = instance instanceof JqObject statusObj ? JsonRpc.text(statusObj, "status", "") : "";
        if (!status.isEmpty()) result.put(STATUS, status);
        var createdAt = instance instanceof JqObject createdObj ? JsonRpc.text(createdObj, "created_at", "") : "";
        if (!createdAt.isEmpty()) result.put(CREATED_AT, createdAt);
        var lastUsedAt = instance instanceof JqObject usedObj ? JsonRpc.text(usedObj, "last_used_at", "") : "";
        if (!lastUsedAt.isEmpty()) result.put(LAST_USED_AT, lastUsedAt);
        var type = instance instanceof JqObject typeObj ? JsonRpc.text(typeObj, "type", "") : "";
        if (!type.isEmpty()) result.put(TYPE, type);
        return result;
    }
}
