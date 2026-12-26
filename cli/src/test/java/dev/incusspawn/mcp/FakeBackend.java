package dev.incusspawn.mcp;

import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.incus.Metadata;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/** An in-memory {@link InstanceBackend}: instances are just config maps. */
class FakeBackend implements InstanceBackend {

    final Map<String, Map<String, String>> instances = new ConcurrentHashMap<>();
    final List<TemplateInfo> templates = new ArrayList<>();
    final List<String> destroyed = new CopyOnWriteArrayList<>();
    final List<String> scripts = new CopyOnWriteArrayList<>();
    /** What each exec in {@link #scripts} got on stdin ("" for none), in the same order. */
    final List<String> stdins = new CopyOnWriteArrayList<>();
    /** Instances whose status is Stopped; every other instance is Running, unless {@link #statuses} says. */
    final java.util.Set<String> stopped = ConcurrentHashMap.newKeySet();
    /** Statuses other than Running and Stopped (Error, Frozen), by instance. */
    final Map<String, String> statuses = new ConcurrentHashMap<>();
    /** When set, every exec throws it, as Incus does for an instance it cannot run a command in. */
    volatile RuntimeException execFailure;
    volatile String execStdout = "";
    volatile int execExit = 0;
    volatile RuntimeException createFailure;
    /** Run while an instance is being created: what happens concurrently with a slow copy. */
    volatile Runnable onCreate;
    /** When set, answers each exec script with its stdout (exit 0), instead of execStdout/execExit. */
    volatile java.util.function.Function<String, String> responder;
    /** Like {@link #responder}, given the instance too: (instance, script) to stdout. Checked first. */
    volatile java.util.function.BiFunction<String, String, String> instanceResponder;

    FakeBackend template(String name, boolean built, String... tools) {
        templates.add(new TemplateInfo(name, name + " template", built, false, List.of(tools), null, false, Map.of()));
        // As a build leaves it: its own profile, and the template it was built from as its parent.
        if (built) instances.put(name, new ConcurrentHashMap<>(Map.of(Metadata.TYPE, Metadata.TYPE_BASE,
                Metadata.PROFILE, name, Metadata.PARENT, "tpl-minimal")));
        return this;
    }

    FakeBackend projectLocalTemplate(String name) {
        templates.add(new TemplateInfo(name, "", true, false, List.of(), null, true, Map.of()));
        return this;
    }

    FakeBackend delegateModel(String template, String model) {
        templates.replaceAll(t -> t.name().equals(template) ? new TemplateInfo(t.name(), t.description(), t.built(),
                t.stale(), t.tools(), model, t.projectLocal(), t.definitions()) : t);
        return this;
    }

    /** Gives {@code template} the definition {@code yaml}, which its tools' parameters are read from. */
    FakeBackend definition(String template, String yaml) throws java.io.IOException {
        var def = dev.incusspawn.config.ImageDef.parseYaml(yaml);
        templates.replaceAll(t -> t.name().equals(template) ? new TemplateInfo(t.name(), t.description(), t.built(),
                t.stale(), t.tools(), t.delegateModel(), t.projectLocal(), Map.of(template, def)) : t);
        return this;
    }

    /** The account pins a created instance gets, as its template's accounts would give. */
    final Map<String, String> createdAccounts = new ConcurrentHashMap<>();
    /** The configured default account of every namespace, which an unpinned instance uses. */
    volatile String defaultAccount = "personal";

    @Override
    public String effectiveAccount(String namespace, String pinned) {
        return pinned != null ? pinned : defaultAccount;
    }

    FakeBackend instance(String name, Map<String, String> config) {
        instances.put(name, new ConcurrentHashMap<>(config));
        made(name);
        return this;
    }

    /** When Incus made each instance's record, as it lists it: one second apart, in order made. */
    final Map<String, String> createdAt = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong clock = new java.util.concurrent.atomic.AtomicLong();

    private void made(String name) {
        createdAt.put(name, java.time.Instant.parse("2026-10-06T08:00:00.123456789Z")
                .plusSeconds(clock.incrementAndGet()).toString());
    }

    /** {@code stamps} laid over {@code config} as a copy request lays them: an empty value removes the key. */
    private static void layOver(Map<String, String> config, Map<String, String> stamps) {
        stamps.forEach((k, v) -> {
            if (v.isEmpty()) config.remove(k);
            else config.put(k, v);
        });
    }

    @Override
    public List<TemplateInfo> templates() {
        return List.copyOf(templates);
    }

    @Override
    public CreatedInstance create(TemplateInfo info, String name, Map<String, String> stamps, NetworkMode networkMode) {
        var template = info.name();
        if (createFailure != null) throw createFailure;
        var config = copy(template, name, stamps);
        if (networkMode != NetworkMode.FULL) config.put(Metadata.NETWORK_MODE, networkMode.name());
        if (onCreate != null) onCreate.run();
        if (networkMode == NetworkMode.FULL) config.remove(Metadata.NETWORK_MODE);
        var ip = networkMode == NetworkMode.AIRGAP ? null : "10.0.0.2";
        configure(config, template, ip);
        config.put(Metadata.PROFILE, template); // every copy of a template carries it
        var type = McpSession.instanceTypeOf(config);
        var modeStr = McpSession.networkModeOf(config);
        createdAccounts.forEach((ns, account) -> config.put(Metadata.accountKey(ns), account));
        return new CreatedInstance(name, ip, "/home/agentuser", Map.copyOf(createdAccounts), modeStr, type);
    }

    /**
     * The copy request (BranchFlow, IncusClient.copy): listed from now on, with its source's
     * config and the stamps over it, never its address or the source's other mcp-* keys --
     * until {@link #configure}. {@link #onCreate} runs in between.
     */
    private Map<String, String> copy(String source, String name, Map<String, String> stamps) {
        var config = new ConcurrentHashMap<String, String>(instances.getOrDefault(source, Map.of()));
        config.remove(Metadata.STATIC_IP);
        config.keySet().removeIf(k -> Metadata.isMcpKey(k) && !stamps.containsKey(k));
        layOver(config, stamps);
        if (stamps.containsKey(Metadata.MCP_IDEMPOTENCY_KEY)) config.remove(Metadata.CREATED);
        config.put(Metadata.TYPE, Metadata.TYPE_CLONE);
        instances.put(name, config);
        made(name);
        return config;
    }

    /** configureBranch: its parent and its own address. */
    private static void configure(Map<String, String> config, String parent, String ip) {
        config.put(Metadata.PARENT, parent);
        config.put(Metadata.CREATED, Metadata.now());
        if (ip != null) {
            config.put(Metadata.STATIC_IP, ip);
        } else {
            config.remove(Metadata.STATIC_IP);
        }
    }

    /** Every fork, as {@code source -> name}. */
    final List<String> forks = new CopyOnWriteArrayList<>();
    /** The stamps each fork's copy request carried, in order. */
    final List<Map<String, String>> forkStamps = new CopyOnWriteArrayList<>();

    /** As Incus's copy and configureBranch: the source's config, its mcp-* keys replaced by the stamps. */
    @Override
    public CreatedInstance fork(TemplateInfo lineage, String source, String name, Map<String, String> stamps, NetworkMode networkMode) {
        if (createFailure != null) throw createFailure;
        forkStamps.add(Map.copyOf(stamps));
        var config = copy(source, name, stamps);
        if (networkMode != NetworkMode.FULL) config.put(Metadata.NETWORK_MODE, networkMode.name());
        if (onCreate != null) onCreate.run();
        if (networkMode == NetworkMode.FULL) config.remove(Metadata.NETWORK_MODE);
        var ip = networkMode == NetworkMode.AIRGAP ? null : "10.0.0.3";
        configure(config, source, ip);
        forks.add(source + " -> " + name);
        var accounts = new LinkedHashMap<String, String>();
        config.forEach((k, v) -> {
            if (k.startsWith(Metadata.ACCOUNT_PREFIX)) accounts.put(k.substring(Metadata.ACCOUNT_PREFIX.length()), v);
        });
        var type = McpSession.instanceTypeOf(config);
        var modeStr = McpSession.networkModeOf(config);
        return new CreatedInstance(name, ip, "/home/agentuser", accounts, modeStr, type);
    }

    @Override
    public java.util.Optional<TemplateInfo> template(String name) {
        return templates.stream().filter(t -> t.name().equals(name)).findFirst();
    }

    @Override
    public void destroy(String name) {
        instances.remove(name);
        destroyed.add(name);
    }

    /** Run between {@link #destroyIfHeldBy}'s mark and its re-read: what another session does meanwhile. */
    volatile Runnable onMarked;
    /** Run before each {@link #stamp} is applied: what another session did just before it. */
    volatile Runnable onStamp;

    @Override
    public boolean destroyIfHeldBy(String name, String session, boolean onlyIfStopped) {
        var instance = instances.get(name);
        if (instance == null) return false;
        instance.put(Metadata.PENDING_OP, Metadata.OP_DELETING);
        if (onMarked != null) onMarked.run();
        if (!session.equals(instance.get(Metadata.MCP_SESSION)) || onlyIfStopped && !stopped.contains(name)) {
            instance.remove(Metadata.PENDING_OP);
            return false;
        }
        destroy(name);
        return true;
    }

    @Override
    public boolean stopIfHeldBy(String name, String session, Map<String, String> stamps) {
        var instance = instances.get(name);
        if (instance == null) return false;
        instance.put(Metadata.PENDING_OP, Metadata.OP_STOPPING);
        if (onMarked != null) onMarked.run();
        var held = session.equals(instance.get(Metadata.MCP_SESSION)) && !stopped.contains(name);
        if (held) {
            stamp(name, stamps);
            stop(name, "", "");
        }
        instance.remove(Metadata.PENDING_OP);
        return held;
    }

    /** The CPU time each instance has used, as its Incus state reports it; -1 (unknown) when absent. */
    final Map<String, Long> cpu = new ConcurrentHashMap<>();

    @Override
    public long cpuUsage(String name) {
        return cpu.getOrDefault(name, -1L);
    }

    @Override
    public void stop(String name, String incarnation, String lastUsed) {
        stopped.add(name);
    }

    /** When set, every {@link #start} throws it. */
    volatile RuntimeException startFailure;

    @Override
    public void start(String name) {
        if (startFailure != null) throw startFailure;
        stopped.remove(name);
        statuses.remove(name);
    }

    volatile int proxyRefreshes;

    @Override
    public void refreshProxy() {
        proxyRefreshes++;
    }

    /** What the proxy answers for {@link #proxyActivity()}; null as a proxy that is down. */
    volatile dev.incusspawn.proxy.ProxyActivity activity =
            new dev.incusspawn.proxy.ProxyActivity(Map.of());

    @Override
    public dev.incusspawn.proxy.ProxyActivity proxyActivity() {
        var answer = activity;
        if (answer == null) throw new ToolError(ToolError.Code.UNAVAILABLE, "the isx proxy is not answering; ask the user to check it with: isx proxy status");
        return answer;
    }

    /** When set, every metadata read throws it, as a backend whose daemon cannot answer does. */
    volatile RuntimeException metadataFailure;

    /** Run before each {@link #metadata} read: what happened meanwhile. */
    volatile Runnable onRead;

    /** Every {@link #metadata} call, as a real backend's instance GETs. */
    final java.util.concurrent.atomic.AtomicInteger metadataReads = new java.util.concurrent.atomic.AtomicInteger();

    @Override
    public Map<String, String> metadata(String name) {
        metadataReads.incrementAndGet();
        if (onRead != null) onRead.run();
        if (metadataFailure != null) throw metadataFailure;
        var config = instances.get(name);
        var read = config == null ? null : withStatus(name, config);
        var after = afterRead;
        if (after != null) after.accept(name);
        return read;
    }

    /** Run after each {@link #metadata} read of the name it is given, before the caller sees the answer. */
    volatile java.util.function.Consumer<String> afterRead;

    private Map<String, String> withStatus(String name, Map<String, String> config) {
        var result = new LinkedHashMap<>(config);
        result.put(STATUS, stopped.contains(name) ? "Stopped" : statuses.getOrDefault(name, "Running"));
        var created = createdAt.get(name);
        if (created != null) result.put(CREATED_AT, created);
        return result;
    }

    @Override
    public void stamp(String name, Map<String, String> config) {
        if (onStamp != null) onStamp.run();
        var instance = instances.get(name);
        config.forEach((k, v) -> {
            if (v == null) instance.remove(k);
            else instance.put(k, v);
        });
    }

    void stamp(String name, String key, String value) {
        stamp(name, java.util.Collections.singletonMap(key, value));
    }

    /** Every {@link #mcpInstances} call, as a real backend's listings. */
    final java.util.concurrent.atomic.AtomicInteger listings = new java.util.concurrent.atomic.AtomicInteger();

    /** Run before each {@link #mcpInstances} listing: what happened meanwhile. */
    volatile Runnable onListing;

    @Override
    public Map<String, Map<String, String>> mcpInstances() {
        listings.incrementAndGet();
        var hook = onListing;
        if (hook != null) hook.run();
        var result = new LinkedHashMap<String, Map<String, String>>();
        instances.forEach((name, config) -> {
            if (config.containsKey(Metadata.MCP_SESSION)) result.put(name, withStatus(name, config));
        });
        return result;
    }

    /** Every instance, as a real backend's listing; counted with {@link #mcpInstances}. */
    @Override
    public Map<String, Map<String, String>> instances() {
        listings.incrementAndGet();
        var hook = onListing;
        if (hook != null) hook.run();
        var result = new LinkedHashMap<String, Map<String, String>>();
        instances.forEach((name, config) -> result.put(name, withStatus(name, config)));
        return result;
    }

    /** The limit each {@link #probe} was given, in order. */
    final List<java.time.Duration> limits = new CopyOnWriteArrayList<>();

    /** Records the limit, then runs the script: the limit itself is IncusApi's to keep. */
    @Override
    public int probe(String name, String script, OutputStream stdout, java.time.Duration limit) {
        limits.add(limit);
        if (hanging.contains(name)) throw killedAt(limit);
        return run(name, script, null, stdout);
    }

    /** Instances whose login profile hangs: isx's scripts that start a login shell there run past their limit. */
    final java.util.Set<String> hangingProfile = ConcurrentHashMap.newKeySet();
    /** Instances where every command hangs, with a login shell or without. */
    final java.util.Set<String> hanging = ConcurrentHashMap.newKeySet();
    /** Which scripts run past their limit in any instance, the others there being answered. */
    volatile java.util.function.Predicate<String> pastLimit = script -> false;

    @Override
    public int execWithin(String name, String script, InputStream stdin, OutputStream stdout, OutputStream stderr,
                          java.time.Duration limit) {
        if (hanging.contains(name) || hangingProfile.contains(name) || pastLimit.test(script)) {
            timedOut.add(script);
            throw killedAt(limit);
        }
        return run(name, script, stdin, stdout);
    }

    /** The scripts {@link #execWithin} ended at their limit, in order. */
    final List<String> timedOut = new CopyOnWriteArrayList<>();

    /** What IncusApi throws once a command ran past its limit, thrown at once: no test waits for one. */
    private static RuntimeException killedAt(java.time.Duration limit) {
        return new dev.incusspawn.incus.ExecTimeLimitException("exec was killed: it ran past its time limit of " + limit, true);
    }

    /** The limit each {@link #endRun} was given, in order. */
    final List<java.time.Duration> endRunLimits = new CopyOnWriteArrayList<>();

    @Override
    public dev.incusspawn.incus.IncusClient.ExecResult endRun(String name, String script, java.time.Duration limit) {
        endRunLimits.add(limit);
        return new dev.incusspawn.incus.IncusClient.ExecResult(run(name, script, null, null), "", "");
    }

    /** The limit of each {@link #probeHeld}. */
    final List<java.time.Duration> heldLimits = new CopyOnWriteArrayList<>();

    @Override
    public int probeHeld(String name, String script, InputStream hold, OutputStream stdout, java.time.Duration limit) {
        heldLimits.add(limit);
        if (hanging.contains(name)) throw killedAt(limit);
        return run(name, script, hold, stdout);
    }

    /** Each {@link #giveSecretIfMissing} call, as {@code <instance>@<execs before it>}: which call came first. */
    final List<String> secretChecks = new CopyOnWriteArrayList<>();

    @Override
    public void giveSecretIfMissing(String name, Map<String, String> metadata) {
        secretChecks.add(name + "@" + scripts.size());
    }

    @Override
    public int execUnbounded(String name, String script, InputStream stdin, OutputStream stdout, OutputStream stderr, String why) {
        if (hanging.contains(name) || hangingProfile.contains(name)) {
            try {
                new java.util.concurrent.CountDownLatch(1).await(); // no limit, as the real one: until the test gives up
            } catch (InterruptedException e) {
                throw new IllegalStateException("exec in " + name + " never ended", e);
            }
        }
        return run(name, script, stdin, stdout);
    }

    private int run(String name, String script, InputStream stdin, OutputStream stdout) {
        if (!instances.containsKey(name)) throw new IllegalStateException("Instance not found: " + name);
        if (execFailure != null) throw execFailure;
        if (stopped.contains(name)) throw new IllegalStateException("Instance is not running");
        scripts.add(script);
        try {
            // A wait's stdin only ends with the wait
            stdins.add(stdin == null || stdin instanceof TaskWait.Hold ? "" : new String(stdin.readAllBytes(), StandardCharsets.UTF_8));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        var answer = instanceResponder != null ? instanceResponder.apply(name, script)
                : responder != null ? responder.apply(script) : execStdout;
        // As a guest that cannot block: one reading, then the end
        if (stdin instanceof TaskWait.Hold) answer += TaskScripts.READ + "\n" + TaskScripts.END + "\n";
        try {
            if (stdout != null) stdout.write(answer.getBytes(StandardCharsets.UTF_8));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
        return instanceResponder != null || responder != null ? 0 : execExit;
    }
}
