package dev.incusspawn.proxy;

import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.format;

import dev.incusspawn.incus.GuestExec;
import io.hyperfoil.tools.jjq.value.JqValue;
import dev.incusspawn.Platform;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.vm.VmNetwork;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.BridgeAddress;
import dev.incusspawn.incus.BridgeRead;
import dev.incusspawn.incus.FirewalldCheck;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.incus.ExecTimeLimitException;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.UfwCheck;

import java.nio.file.Files;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Collectors;

/**
 * Proxy configuration constants and bridge DNS management shared between
 * the CLI and the proxy binary.
 */
public final class ProxyConfig {

    public static final int CONTAINER_FACING_PORT = 443;
    public static final int DEFAULT_MITM_PORT = 18443;
    public static final int DEFAULT_HEALTH_PORT = 18080;

    public static final Set<String> ANTHROPIC_DOMAINS = Set.of("api.anthropic.com");
    /**
     * Where Pi's google-vertex provider sends Gemini calls with an API key (Vertex's express form).
     * The key is the instance's claude proof, which the proxy swaps for the host's gcloud token,
     * in the Vertex account's project and region (#1114).
     */
    public static final Set<String> GOOGLE_VERTEX_DOMAINS = Set.of("aiplatform.googleapis.com");
    public static final Set<String> REGISTRY_DOMAINS = Set.of(
            "registry-1.docker.io", "auth.docker.io",
            "ghcr.io", "quay.io"
    );
    public static final Set<String> MAVEN_DOMAINS = Set.of(
            "repo.maven.apache.org", "repo1.maven.org",
            "plugins.gradle.org"
    );
    public static final Set<String> GRADLE_DOMAINS = Set.of("services.gradle.org");
    public static final Set<String> NPM_DOMAINS = Set.of("registry.npmjs.org");
    /**
     * Where an instance stamped {@code mcp-caller} reaches {@code isx mcp} (#915): served by the
     * proxy itself, never relayed. Under {@code .internal}, which ICANN reserves for private
     * use, so no real host can ever answer to it.
     */
    public static final String MCP_DOMAIN = "mcp.isx.internal";

    private static final Set<String> BUILTIN_INTERCEPTED_DOMAINS;

    static {
        var all = new HashSet<String>();
        all.addAll(ANTHROPIC_DOMAINS);
        all.addAll(GOOGLE_VERTEX_DOMAINS);
        all.addAll(REGISTRY_DOMAINS);
        all.addAll(MAVEN_DOMAINS);
        all.addAll(GRADLE_DOMAINS);
        all.addAll(NPM_DOMAINS);
        all.add(MCP_DOMAIN);
        BUILTIN_INTERCEPTED_DOMAINS = Set.copyOf(all);
    }

    private ProxyConfig() {}

    public static Set<String> builtinInterceptedDomains() {
        return BUILTIN_INTERCEPTED_DOMAINS;
    }

    /**
     * All intercepted domains: built-in + tool proxy domains.
     * Wildcard entries (*.example.com) are expanded to their base domain.
     */
    public static Set<String> interceptedDomains() {
        return interceptedDomains(Set.of());
    }

    public static Set<String> interceptedDomains(Set<String> toolProxyDomains) {
        if (toolProxyDomains.isEmpty()) return BUILTIN_INTERCEPTED_DOMAINS;
        var all = new HashSet<>(BUILTIN_INTERCEPTED_DOMAINS);
        for (var d : toolProxyDomains) {
            all.add(d.startsWith("*.") ? d.substring(2) : d);
        }
        return Set.copyOf(all);
    }

    /**
     * Whether {@code domain} is intercepted: built in, one of {@code domains} (exact names, the
     * built-in ones may be among them), or under one of {@code wildcardSuffixes}.
     */
    public static boolean isInterceptedDomain(String domain, Set<String> domains,
                                               List<String> wildcardSuffixes) {
        if (BUILTIN_INTERCEPTED_DOMAINS.contains(domain)) return true;
        if (domains.contains(domain)) return true;
        for (var suffix : wildcardSuffixes) {
            if (domain.endsWith(suffix)) return true;
        }
        return false;
    }

    public static String vertexHost(String region) {
        return switch (region) {
            case "global" -> "aiplatform.googleapis.com";
            case "us" -> "aiplatform.us.rep.googleapis.com";
            case "eu" -> "aiplatform.eu.rep.googleapis.com";
            default -> region + "-aiplatform.googleapis.com";
        };
    }

    public static String resolveGatewayIp(IncusClient incus) {
        return resolveGatewayIp(BridgeRead.of(incus));
    }

    /** {@link #resolveGatewayIp(IncusClient)} from a flow's one read of the bridge. */
    public static String resolveGatewayIp(BridgeRead read) {
        Optional<BridgeAddress> bridge;
        try {
            bridge = read.address();
        } catch (RuntimeException e) {
            return cachedGatewayIp(e);
        }
        return gatewayIp(bridge);
    }

    /**
     * What to check when {@link #resolveGatewayIp} fails. On macOS Incus runs inside the VM and
     * the host has no {@code incus} CLI, so the hint points at the VM instead (#939).
     */
    public static String gatewayUnavailableHint(boolean macOS) {
        return macOS ? "Is the VM running? Try 'isx vm status'."
                : "Is Incus running? Try 'incus network list'.";
    }

    private static String gatewayIp(Optional<BridgeAddress> bridge) {
        return bridge.map(BridgeAddress::gateway).orElseGet(() -> cachedGatewayIp(
                new IncusException("Bridge incusbr0 has no ipv4.address configured")));
    }

    /** The gateway {@code isx init} recorded, for when the bridge cannot tell; else {@code error}. */
    private static String cachedGatewayIp(RuntimeException error) {
        var cached = cachedGateway();
        if (!cached.isEmpty()) return cached;
        throw error;
    }

    /**
     * Where {@link #resolveGatewayIp} looks when the bridge cannot tell: the gateway
     * {@code isx init} recorded, or empty when there is none.
     */
    public static String cachedGateway() {
        return SpawnConfig.load().getIncusBridgeGateway();
    }

    public static String resolvConfContent(IncusClient incus) {
        return resolvConfContent(resolveGatewayIp(incus));
    }

    private static String resolvConfContent(String gatewayIp) {
        return "nameserver " + gatewayIp + "\n";
    }

    /** How much of a guest's resolv.conf, or of its repair's output, is read: isx's own is one line. */
    static final int RESOLV_CONF_READ_BYTES = 4096;
    /** How long the read, or the repair, may take before it is killed and given up on. */
    static final java.time.Duration RESOLV_CONF_READ_LIMIT = java.time.Duration.ofSeconds(10);

    /**
     * A running guest's resolv.conf, read within {@link #RESOLV_CONF_READ_LIMIT} and at most
     * {@link #RESOLV_CONF_READ_BYTES} of it, throwing {@link IncusException} past either
     * ({@link ExecTimeLimitException} past the time): root in the guest may have linked the file
     * to an endless one, or put a FIFO in its place.
     */
    public static IncusClient.ExecResult readResolvConf(IncusClient incus, String name) {
        return GuestExec.in(incus, name).within(RESOLV_CONF_READ_LIMIT)
                .root("head", "-c", String.valueOf(RESOLV_CONF_READ_BYTES), "/etc/resolv.conf")
                .capture(RESOLV_CONF_READ_BYTES).orThrow();
    }

    /**
     * @return true if resolv.conf was updated
     */
    public static boolean fixResolvConfIfNeeded(IncusClient incus, String name) {
        return fixResolvConfIfNeeded(incus, name, (JqValue) null);
    }

    /**
     * {@link #fixResolvConfIfNeeded(IncusClient, String)}, with the nameserver taken from the
     * gateway {@code instance} was given when the caller has just read it -- a branch, whose
     * gateway was written from the bridge moments before -- rather than reading the bridge again.
     * Only for such an instance: one whose bridge may have moved since must pass null. Null, or
     * an instance with no gateway address, reads the bridge.
     */
    public static boolean fixResolvConfIfNeeded(IncusClient incus, String name, JqValue instance) {
        var gateway = instance == null ? "" : instance.path("config").path(Metadata.STATIC_GATEWAY).asText("");
        return fixResolvConfIfNeeded(incus, name, numericAddress(gateway) == null ? resolveGatewayIp(incus) : gateway);
    }

    /**
     * {@link #fixResolvConfIfNeeded(IncusClient, String)}, naming {@code gateway} as the nameserver:
     * the bridge's gateway from a read the caller has just made, so this does not read it again.
     * One guest exec checks the file and, only when it is wrong, writes it (#3748). A file whose
     * read hangs is replaced like any other wrong one; only one that held up the shell's own
     * unbounded read, killed at the limit, takes a second exec.
     */
    public static boolean fixResolvConfIfNeeded(IncusClient incus, String name, String gateway) {
        var script = resolvConfRepair(gateway);
        if (script == null) throw new IncusException("not a nameserver address: '" + gateway + "'");
        IncusClient.ExecResult result;
        try {
            result = runResolvConfScript(incus, name, script);
        } catch (ExecTimeLimitException hung) {
            // One given up on is a guest that did not report even the kill: another would wait as long
            if (!hung.finished()) throw hung;
            result = runResolvConfScript(incus, name, boundedResolvConfRepair(gateway));
        }
        return result.success() && result.stdout().forParsing().strip().equals(RESOLV_CONF_UPDATED);
    }

    private static IncusClient.ExecResult runResolvConfScript(IncusClient incus, String name, String script) {
        return GuestExec.in(incus, name).within(RESOLV_CONF_READ_LIMIT).root("sh", "-c", script)
                .capture(RESOLV_CONF_READ_BYTES).orThrow();
    }

    /** What {@link #resolvConfRepair} prints when it wrote the file. */
    static final String RESOLV_CONF_UPDATED = "updated";

    /**
     * {@link #resolvConfFix(String)} for an exec of its own, printing {@link #RESOLV_CONF_UPDATED} when it
     * wrote the file. Every shell in a running container runs it, nearly always on isx's own one
     * line, so that is recognised first by the shell itself: the bounded read's three processes
     * cost over a millisecond. Only a regular file is opened there, never a FIFO or a device;
     * the exec's own limit ends the read of a huge one, which {@link #boundedResolvConfRepair}
     * then replaces.
     */
    static String resolvConfRepair(String gateway) {
        var fix = boundedResolvConfRepair(gateway);
        if (fix == null) return null;
        return "[ -f /etc/resolv.conf ] && IFS= read -r line < /etc/resolv.conf"
                + " && [ \"$line\" = 'nameserver " + numericAddress(gateway) + "' ] || " + fix;
    }

    /** {@link #resolvConfRepair} without the shell's own read, so every read in it is bounded. */
    static String boundedResolvConfRepair(String gateway) {
        return resolvConfFix(gateway, " && echo " + RESOLV_CONF_UPDATED);
    }

    /**
     * Idempotent check-and-write of a guest's {@code /etc/resolv.conf}, naming {@code gateway}, for
     * a script run in the guest. Null unless {@code gateway} parses as a numeric IP address.
     */
    public static String resolvConfFix(String gateway) {
        return resolvConfFix(gateway, "");
    }

    private static String resolvConfFix(String gateway, String afterWrite) {
        var gw = numericAddress(gateway);
        if (gw == null) return null;
        // Bounded like readResolvConf: root in the guest may have put a FIFO or a link to an
        // endless file there, and this runs in every start's readiness exec, whose limit,
        // IncusClient.READY_SCRIPT_LIMIT, is far longer. A read cut short is rewritten like any
        // wrong file, only once rm removed it or left a regular file (one bind-mounted there), so
        // a FIFO rm cannot remove is never opened for a write, which would block as long as the read.
        return "timeout 5 head -c 4096 /etc/resolv.conf 2>/dev/null"
                + " | grep -qxF 'nameserver " + gw + "'"
                + " || { { rm -f /etc/resolv.conf || [ -f /etc/resolv.conf ]; } && printf 'nameserver %s\\n' '" + gw + "' > /etc/resolv.conf"
                + afterWrite + "; }";
    }

    /** {@code address} normalized, so only an address reaches the shell; null when it is not a numeric one. */
    private static String numericAddress(String address) {
        if (address == null || address.isBlank()) return null;
        try {
            return java.net.InetAddress.ofLiteral(address.strip()).getHostAddress();
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Every domain the bridge DNS block overrides under {@code config}: the built-in ones, the
     * tool domains of every account and the host routes, as the proxy intercepts them. A CLI
     * writer of the block takes its set from here; a narrower one drops the tool domains, and
     * their requests reach upstream with placeholder credentials until the proxy restarts (#1354).
     */
    public static Set<String> bridgeDnsDomains(SpawnConfig config) {
        return interceptedDomains(ToolProxyResolver.resolvedDomains(config));
    }

    /**
     * Where a CLI writer of the block sends {@link dev.incusspawn.config.ExposedHostPorts#HOST_NAME}:
     * null while {@code exposed-host-ports:} exposes nothing, else where the proxy listens and so
     * relays them. On Linux that is the bridge's gateway, the block's own address; on macOS it is
     * the Mac's end of the VM link, found the way the proxy finds the address it listens on
     * ({@link VmNetwork#discoverHostBridgeIp()}), and null when no VM link is up (#2117).
     */
    public static String bridgeDnsHostAddress(SpawnConfig config, String gatewayIp) {
        return bridgeDnsHostAddress(config, gatewayIp, Platform.isMacOS(),
                Platform.isMacOS() ? VmNetwork::discoverHostBridgeIp : () -> null);
    }

    /** {@link #bridgeDnsHostAddress(SpawnConfig, String)} on {@code macOS} or not, asking {@code vmLink} only there. */
    static String bridgeDnsHostAddress(SpawnConfig config, String gatewayIp, boolean macOS,
                                       java.util.function.Supplier<String> vmLink) {
        if (config.exposedHostPorts().ports(warning -> {}).isEmpty()) return null;
        return macOS ? vmLink.get() : gatewayIp;
    }

    /**
     * Rewrite isx's block of bridge DNS overrides for {@code config}, as a CLI writer does; see
     * {@link BridgeDns} for the layout.
     */
    public static void writeBridgeDns(IncusClient incus, SpawnConfig config) {
        var gatewayIp = resolveGatewayIp(incus);
        writeBridgeDns(incus, bridgeDnsDomains(config), gatewayIp, bridgeDnsHostAddress(config, gatewayIp));
    }

    /**
     * Rewrite isx's block, pointing the overrides at {@code gatewayIp}: the proxy passes the
     * address it listens on, which {@code --gateway-ip} may have decided (#892). The block sends
     * {@link dev.incusspawn.config.ExposedHostPorts#HOST_NAME} to {@code hostAddress}, and leaves
     * it out when that is null: every writer says which, so none drops it by omission.
     * <p>
     * Silent: what was written is for a log, not for the person setting up (#2528). The proxy
     * logs "DNS overrides configured" in its own lifecycle log, and init in the client log.
     */
    public static void writeBridgeDns(IncusClient incus, Set<String> allDomains, String gatewayIp,
                                      String hostAddress) {
        // The full set always holds the built-in domains: an empty one is a caller's mistake,
        // and writing it would remove every override (clearBridgeDns is how to do that)
        if (allDomains.isEmpty()) {
            throw new IllegalArgumentException("No domains to override; use bridgeDnsDomains(config)");
        }
        var existing = incus.networkConfigGet("incusbr0", "raw.dnsmasq");
        var dnsmasqConfig = BridgeDns.render(existing, allDomains, gatewayIp, hostAddress);
        if (dnsmasqConfig.equals(existing)) {
            return;
        }
        incus.networkConfigSet("incusbr0", "raw.dnsmasq", dnsmasqConfig);
    }

    /** A handle to a background bridge-DNS retry loop; closing it stops any further retries. */
    public interface RetryHandle extends AutoCloseable {
        @Override
        void close();
    }

    static final class ThreadRetryHandle implements RetryHandle {
        private final AtomicBoolean cancelled;
        private final Thread thread;

        ThreadRetryHandle(AtomicBoolean cancelled, Thread thread) {
            this.cancelled = cancelled;
            this.thread = thread;
        }

        @Override
        public void close() {
            cancelled.set(true);
            thread.interrupt();
        }

        boolean isAlive() {
            return thread.isAlive();
        }
    }

    /**
     * Run {@code configure} until it succeeds, retrying in the background, then {@code onDnsConfigured}.
     * Returns a handle whose {@link RetryHandle#close()} stops the background retry thread.
     */
    public static RetryHandle configureBridgeDnsWithRetry(Runnable configure, Runnable onDnsConfigured) {
        try {
            configure.run();
            ProxyLog.info("DNS overrides configured");
            if (onDnsConfigured != null) onDnsConfigured.run();
            return () -> {};
        } catch (Exception e) {
            ProxyLog.warn("DNS override failed, will retry in background: " + e.getMessage());
        }

        var cancelled = new AtomicBoolean();
        var thread = new Thread(() -> {
            long delaySec = 2;
            long maxDelaySec = 60;
            int attempt = 1;
            while (!cancelled.get()) {
                try {
                    Thread.sleep(delaySec * 1000);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                if (cancelled.get()) return;
                attempt++;
                try {
                    configure.run();
                    // close() only interrupts: an attempt already writing finishes, but a stopping
                    // proxy is not marked configured
                    if (cancelled.get()) return;
                    ProxyLog.info("DNS overrides configured (attempt " + attempt + ")");
                    if (onDnsConfigured != null) onDnsConfigured.run();
                    return;
                } catch (Exception e) {
                    // No retry follows a close, so none is announced
                    if (cancelled.get()) return;
                    ProxyLog.warn("DNS retry " + attempt + " failed (next in "
                            + Math.min(delaySec * 2, maxDelaySec) + "s): " + e.getMessage());
                    delaySec = Math.min(delaySec * 2, maxDelaySec);
                }
            }
        }, "dns-override-retry");
        thread.setDaemon(true);
        thread.start();
        return new ThreadRetryHandle(cancelled, thread);
    }

    /**
     * What a person does about an override or a redirect rule that removing the proxy left behind.
     * Only {@code isx reset} and {@code isx proxy uninstall} clear them, and each clears them again
     * on every run, so the advice is to run the same command again.
     */
    private static final String STAYS_UNTIL_REMOVED = "It stays until a later run of this command removes it."
            + " Run it again once its cause is fixed.";

    /** Removes isx's overrides from the bridge's dnsmasq config; false, with a warning, when they could not be. */
    public static boolean clearBridgeDns(IncusClient incus) {
        try {
            var existing = incus.networkConfigGet("incusbr0", "raw.dnsmasq");
            var cleared = BridgeDns.withoutOverrides(existing);
            if (!cleared.equals(existing)) {
                incus.networkConfigSet("incusbr0", "raw.dnsmasq", cleared);
            }
            return true;
        } catch (Exception e) {
            BuildOutput.warn(format("Could not remove isx's DNS overrides from the Incus bridge: %s", line(e.getMessage())),
                    STAYS_UNTIL_REMOVED);
            return false;
        }
    }

    /**
     * Remove the PREROUTING redirect rule (443 → 18443) from firewalld or UFW.
     * The MASQUERADE and FORWARD rules are left in place — they are general
     * networking rules that Incus containers need regardless of the proxy.
     * <p>
     * Both firewalld and UFW are attempted independently so that a system with
     * firewalld installed but inactive does not skip UFW cleanup, and persistent
     * firewalld rules are cleaned even when the daemon is down.
     */
    public static boolean clearRedirectRules() {
        if (!Platform.isLinux()) return true;
        boolean ok = true;
        if (FirewalldCheck.isInstalled()) {
            if (!clearFirewalldRedirect()) ok = false;
        }
        if (UfwCheck.isInstalled()) {
            if (!clearUfwRedirect()) ok = false;
        }
        return ok;
    }

    private static boolean clearFirewalldRedirect() {
        return clearFirewalldRedirect(FirewalldCheck.DIRECT_RULE_QUERIES, ProxyService::runQuiet,
                ProxyConfig::clearFirewalldRedirectPersistent);
    }

    /**
     * {@link #clearFirewalldRedirect()} with its rule queries, its command runner and its
     * {@code direct.xml} fallback given, so a test can say which query answers and see what ran.
     */
    static boolean clearFirewalldRedirect(java.util.List<java.util.List<String>> ruleQueries,
                                          java.util.function.Predicate<String[]> run,
                                          java.util.function.BooleanSupplier persistentFallback) {
        try {
            // Read as root when the user may not (a server Fedora's policy), else the runtime
            // rule would go unseen and stay loaded while only direct.xml is cleaned (#1441)
            var output = FirewalldCheck.readDirectRules(ruleQueries);
            if (output == null) {
                return persistentFallback.getAsBoolean();
            }

            var ip = FirewalldCheck.extractRedirectGatewayIp(output, DEFAULT_MITM_PORT);
            if (ip == null) {
                return persistentFallback.getAsBoolean();
            }

            BuildOutput.stepStart(format("Removing PREROUTING redirect rule (%s:443 -> " + DEFAULT_MITM_PORT + ")", line(ip)));
            if (!run.test(new String[] {"sudo", "firewall-cmd", "--permanent", "--direct",
                    "--remove-rule", "ipv4", "nat", "PREROUTING", "0",
                    "-i", "incusbr0", "-d", ip, "-p", "tcp", "--dport",
                    String.valueOf(CONTAINER_FACING_PORT),
                    "-j", "REDIRECT", "--to-port",
                    String.valueOf(DEFAULT_MITM_PORT)})) {
                BuildOutput.stepFail("failed to remove firewalld redirect rule.");
                return false;
            }
            if (!run.test(new String[] {"sudo", "firewall-cmd", "--reload"})) {
                BuildOutput.stepFail("failed to reload firewalld.");
                return false;
            }
            BuildOutput.stepDone();
            return true;
        } catch (Exception e) {
            BuildOutput.abandonOwnStep();
            BuildOutput.warn(format("Could not remove isx's redirect rule from firewalld: %s", line(e.getMessage())),
                    STAYS_UNTIL_REMOVED);
            return false;
        }
    }

    private static final java.nio.file.Path FIREWALLD_DIRECT_XML =
            java.nio.file.Path.of("/etc/firewalld/direct.xml");

    /**
     * Remove the PREROUTING redirect rule from firewalld's persistent direct.xml
     * when the daemon is not running (so {@code firewall-cmd} cannot be used).
     */
    private static boolean clearFirewalldRedirectPersistent() {
        try {
            dev.incusspawn.util.Privilege.check("sudo", "cat", FIREWALLD_DIRECT_XML.toString());
            // sudo may prompt on the tty: only then is a live step's line frozen (#2595)
            // Its stderr is kept apart: the content is written back, so a sudo warning must not join it
            var read = dev.incusspawn.util.SudoPrompt.read(dev.incusspawn.util.SudoPrompt.SHORT, "sudo", "cat", FIREWALLD_DIRECT_XML.toString());
            var content = read.output().forParsing();
            if (read.exit() != 0) {
                if (Files.exists(FIREWALLD_DIRECT_XML)) {
                    BuildOutput.warn(format("Could not read %s, so isx's redirect rule may stay in firewalld's saved rules.",
                            line(FIREWALLD_DIRECT_XML)), STAYS_UNTIL_REMOVED);
                    return false;
                }
                return true;
            }
            if (content.isBlank()) return true;

            var lines = content.lines().toList();
            if (lines.stream().noneMatch(l -> FirewalldCheck.isRedirectRule(l, DEFAULT_MITM_PORT))) return true;

            BuildOutput.stepStart(format("Removing persistent PREROUTING redirect rule from %s", line(FIREWALLD_DIRECT_XML)));
            var filtered = lines.stream()
                    .filter(line -> !FirewalldCheck.isRedirectRule(line, DEFAULT_MITM_PORT))
                    .collect(Collectors.joining("\n")) + "\n";

            try (var staged = dev.incusspawn.util.RootFile.stage(filtered)) {
                if (!ProxyService.runQuiet(staged.replaceKeepingMode(FIREWALLD_DIRECT_XML.toString()))) {
                    BuildOutput.stepFail(format("failed to write cleaned %s", line(FIREWALLD_DIRECT_XML)));
                    return false;
                }
            }
            BuildOutput.stepDone();
            return true;
        } catch (Exception e) {
            // An interrupt is the caller's to act on, so it is set again before the step is given up
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            BuildOutput.abandonOwnStep();
            BuildOutput.warn(format("Could not remove isx's redirect rule from firewalld's saved rules: %s", line(e.getMessage())),
                    STAYS_UNTIL_REMOVED);
            return false;
        }
    }

    private static boolean clearUfwRedirect() {
        try {
            var beforeRules = UfwCheck.readBeforeRules();
            if (beforeRules.isEmpty()) return true;

            var ip = UfwCheck.extractRedirectGatewayIp(beforeRules, DEFAULT_MITM_PORT);
            if (ip == null) return true;

            BuildOutput.stepStart("Removing PREROUTING redirect from UFW before.rules");
            var subnet = UfwCheck.deriveSubnetFromNatBlock(beforeRules);
            String updated;
            if (subnet != null) {
                var cleanBlock = UfwCheck.generateNatBlockWithoutRedirect(subnet);
                updated = UfwCheck.insertNatBlock(beforeRules, cleanBlock);
            } else {
                updated = UfwCheck.removeBlock(beforeRules, UfwCheck.MARKER_NAT_BEGIN, UfwCheck.MARKER_NAT_END);
            }
            try (var staged = dev.incusspawn.util.RootFile.stage(updated)) {
                if (!ProxyService.runQuiet(staged.replaceKeepingMode(UfwCheck.BEFORE_RULES.toString()))) {
                    BuildOutput.stepFail("failed to write cleaned UFW before.rules.");
                    return false;
                }
            }
            if (!ProxyService.runQuiet("sudo", "ufw", "reload")) {
                BuildOutput.stepFail("failed to reload UFW.");
                return false;
            }
            BuildOutput.stepDone();
            return true;
        } catch (Exception e) {
            BuildOutput.abandonOwnStep();
            BuildOutput.warn(format("Could not remove isx's redirect rule from UFW: %s", line(e.getMessage())),
                    STAYS_UNTIL_REMOVED);
            return false;
        }
    }

    /** The bridge's {@code raw.dnsmasq}; throws when Incus cannot be read. */
    public static String readDnsOverrides(IncusClient incus) {
        return incus.networkConfigGet("incusbr0", "raw.dnsmasq");
    }

    /**
     * {@link #readDnsOverrides}, with a failed read as {@code ""}: for callers that only look
     * for overrides to act on. Never conclude from it that overrides are absent or complete.
     */
    public static String getDnsOverrides(IncusClient incus) {
        try {
            return readDnsOverrides(incus);
        } catch (Exception e) {
            return "";
        }
    }

    /**
     * Whether the bridge overrides every one of {@code allDomains} to its current gateway. No
     * overrides at all is not complete (#839): containers then resolve intercepted domains to
     * their real addresses and bypass the proxy. Nor are overrides for an address the bridge has
     * since given up (#840). Throws when Incus cannot be read, which is not an answer either way.
     */
    public static boolean isBridgeDnsComplete(IncusClient incus, Set<String> allDomains) {
        return bridgeDnsStatus(incus, allDomains).complete();
    }

    /** {@link #isBridgeDnsComplete(IncusClient, Set)} for everything {@code config} puts in the block. */
    public static boolean isBridgeDnsComplete(IncusClient incus, SpawnConfig config) {
        return bridgeDnsStatus(incus, config).complete();
    }

    /**
     * {@link BridgeDns#status} of the bridge's overrides for {@code config} against its current
     * gateway, both from one read of the bridge: its intercepted domains, and
     * {@link dev.incusspawn.config.ExposedHostPorts#HOST_NAME} while it exposes a port. Throws
     * when Incus cannot be read.
     */
    public static BridgeDns.Status bridgeDnsStatus(IncusClient incus, SpawnConfig config) {
        return bridgeDnsStatus(incus, bridgeDnsDomains(config), config);
    }

    /** {@link #bridgeDnsStatus(IncusClient, SpawnConfig)} of {@code domains} alone, the exposed host's name unchecked. */
    public static BridgeDns.Status bridgeDnsStatus(IncusClient incus, Set<String> domains) {
        return bridgeDnsStatus(incus, domains, null);
    }

    private static BridgeDns.Status bridgeDnsStatus(IncusClient incus, Set<String> domains, SpawnConfig config) {
        var bridge = incus.networkConfig(BridgeAddress.BRIDGE);
        var gatewayIp = gatewayIp(BridgeAddress.of(bridge));
        return BridgeDns.status(bridge.getOrDefault("raw.dnsmasq", ""), domains, gatewayIp,
                config == null ? null : bridgeDnsHostAddress(config, gatewayIp));
    }
}
