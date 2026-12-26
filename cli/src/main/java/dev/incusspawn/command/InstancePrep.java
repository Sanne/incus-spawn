package dev.incusspawn.command;

import io.hyperfoil.tools.jjq.value.JqValue;
import dev.incusspawn.Platform;
import dev.incusspawn.RuntimeServices;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.Jjq;
import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.incus.BridgeRead;
import dev.incusspawn.incus.HostNetworkChecks;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.GuiPassthrough;
import dev.incusspawn.lifecycle.HostIntegration;
import dev.incusspawn.lifecycle.InstanceLifecycle;
import dev.incusspawn.lifecycle.InstanceNetwork;
import dev.incusspawn.lifecycle.ZmxSocketForward;
import dev.incusspawn.proxy.CertificateAuthority;
import dev.incusspawn.proxy.ProxyConfig;
import dev.incusspawn.proxy.ProxyHealthCheck;
import dev.incusspawn.tool.ActionResolver;
import dev.incusspawn.tool.ToolDefLoader;

import java.util.function.BiConsumer;

/**
 * Shared instance preparation logic for shell and run commands.
 * Handles validation, network checks, instance startup, and GUI passthrough.
 */
public class InstancePrep {

    /** Prepared instance metadata alongside the leaf template it descends from and any bridge subnet diagnostic. */
    public record Prepared(String templateName, JqValue instance, String subnetDiagnostic,
                           HostIntegration.Pending integrations, SpawnConfig config) {
        /**
         * The resolver for this instance's tools and actions, on the config the preparation read:
         * tools and templates come from its search paths, so {@code config.yaml} is not read again.
         * The templates are loaded only when the instance's build record cannot answer.
         */
        ActionResolver resolver(IncusClient incus) {
            var searchPaths = config.getSearchPaths();
            return new ActionResolver(incus, new ToolDefLoader(searchPaths), RuntimeServices.toolSetups(),
                    () -> ImageDef.loadAll(searchPaths, w -> {}), () -> config);
        }

        /**
         * {@code isx shell}'s config, prep and status bar menu from this read and this diagnostic:
         * no second bridge read nor route probe for tmux's status line.
         */
        ActionResolver.PreparedShell shell(ActionResolver resolver, String name) {
            return resolver.prepareShell(name, instance, subnetDiagnostic);
        }

        /** {@code isx run}'s shell prep from this read and this diagnostic, as {@link #shell} does. */
        IncusClient.ShellPrep shellPrep() {
            return IncusClient.ShellPrep.fromInstance(instance, subnetDiagnostic);
        }
    }

    /**
     * Prepare an instance for use: validate it exists, check proxy/network,
     * start if stopped, and verify GUI health.
     *
     * @param incus the Incus client
     * @param name the instance name
     * @return the parent template name, or null if validation fails
     */
    public static String prepareInstance(IncusClient incus, String name) {
        var prepared = prepareInstanceWithMetadata(incus, name);
        return prepared == null ? null : prepared.templateName();
    }

    /**
     * {@link #prepareInstance}, returning the post-prep instance metadata so callers ({@code isx shell},
     * {@code isx run}) do not re-fetch the same instance from Incus.
     */
    public static Prepared prepareInstanceWithMetadata(IncusClient incus, String name) {
        return prepareWithMetadata(incus, name, false);
    }

    /**
     * {@link #prepareInstanceWithMetadata} for a shell, which does not wait for the host
     * integrations (#3376): the caller {@linkplain HostIntegration.Pending#finish finishes}
     * {@link Prepared#integrations} on every path, after the shell.
     */
    public static Prepared prepareShellWithMetadata(IncusClient incus, String name) {
        return prepareWithMetadata(incus, name, true);
    }

    private static Prepared prepareWithMetadata(IncusClient incus, String typed, boolean holdIntegrations) {
        InstanceName name;
        Prepared prepared;
        try {
            name = named(typed);
            prepared = prepareWithInstance(incus, name, BuildOutput.bound(), holdIntegrations);
        } catch (Refused e) {
            if (!e.reported()) reportRefusal(e.getMessage());
            return null;
        }
        GuiPassthrough.checkGuiHealth(prepared.instance(), name, BuildOutput.bound());
        return prepared;
    }

    /** The instance name a person typed; one Incus would never accept is {@link Refused} as an instance that is not there. */
    static InstanceName named(String typed) {
        if (!InstanceName.isValid(typed)) throw noInstance(typed);
        return InstanceName.of(typed);
    }

    private static Refused noInstance(String name) {
        return new Refused("no instance named '" + OutputFormat.oneLine(name) + "' found.\n"
                + "Run 'isx list' to see available instances.", false, true);
    }

    /** A refusal's first line as the error, and the lines under it as its advice. */
    static void reportRefusal(String message) {
        var lines = message.lines().toList();
        if (lines.isEmpty()) {
            BuildOutput.error("could not prepare the instance.");
            return;
        }
        BuildOutput.error(TerminalText.line(lines.getFirst()), TerminalText.each(lines.subList(1, lines.size()).toArray(String[]::new)));
    }

    /**
     * Why {@link #prepare} refused, as lines for the user; {@code reported} when already printed,
     * {@code missing} when there is no such instance (it may have vanished mid-call).
     */
    public static final class Refused extends RuntimeException {
        private final boolean reported;
        private final boolean missing;

        Refused(String message, boolean reported) {
            this(message, reported, false);
        }

        private Refused(String message, boolean reported, boolean missing) {
            super(message);
            this.reported = reported;
            this.missing = missing;
        }

        public boolean reported() {
            return reported;
        }

        public boolean missing() {
            return missing;
        }
    }

    /**
     * {@link #prepareInstance} without the GUI check, for a caller with no terminal ({@code isx
     * mcp}'s {@code start_instance}): refuses by throwing {@link Refused} rather than printing and
     * returning null. {@code out} gets the repairs' (which may start the instance to fix its CA),
     * {@link InstanceLifecycle#ensureReady}'s and the reconcile's progress and warnings; a repair
     * made is a banner, as {@code isx shell} prints it.
     *
     * @return the leaf template the instance descends from
     */
    public static String prepare(IncusClient incus, InstanceName name, Output out) {
        return prepareWithInstance(incus, name, out).templateName();
    }

    /** {@link #prepare}, returning the leaf template and the instance metadata read once along the way. */
    public static Prepared prepareWithInstance(IncusClient incus, InstanceName name, Output out) {
        return prepareWithInstance(incus, name, out, false);
    }

    private static Prepared prepareWithInstance(IncusClient incus, InstanceName name, Output out, boolean holdIntegrations) {
        var instance = incus.instanceMetadataOrThrow(name.value());
        if (Jjq.isMissing(instance)) {
            throw noInstance(name.value());
        }

        // Validate parent template before any side effects
        var config = instance.path("config");
        var parent = config.path(Metadata.PARENT).asText("");
        if (parent.isEmpty()) {
            // macOS has no incus client on the host: its Incus runs in isx's VM
            throw new Refused("'" + name + "' does not record a parent template, so isx cannot prepare it."
                    + (Platform.isMacOS() ? "" : "\n'incus shell " + name + "' opens a shell in it without isx's preparation."), false);
        }

        // Prefer PROFILE (always the leaf template name) for chain resolution;
        // PARENT may point to a clone when branching from another clone.
        var profile = config.path(Metadata.PROFILE).asText("");
        var templateName = !profile.isEmpty() ? profile : parent;

        var networkMode = config.path(Metadata.NETWORK_MODE).asText("");
        var machineType = IncusClient.machineType(instance);
        var spawnConfig = SpawnConfig.load();
        String subnetDiagnostic = null;
        if (!NetworkMode.AIRGAP.name().equals(networkMode)) {
            // Started first, they run beside the health check (#3377)
            var hostChecks = HostNetworkChecks.start();
            // One read of the bridge for the health check, the subnet check and resolv.conf
            var bridge = BridgeRead.of(incus);
            if (!ProxyHealthCheck.checkOrWarn(incus, bridge)) {
                // checkOrWarn printed why; the reason may be DNS or a stale gateway as well as a stop.
                throw new Refused("the isx proxy is not ready to serve this instance; 'isx doctor' says why.", true);
            }
            subnetDiagnostic = hostChecks.warn(bridge);
            instance = repairBeforeUse(incus, name, instance, machineType, new Notices(out, out::warnBanner), bridge, spawnConfig);
        }

        boolean wasStopped = "Stopped".equalsIgnoreCase(instance.path("status").asText(""));
        var ready = readyForShell(incus, name, instance, machineType, out, spawnConfig);
        if (!holdIntegrations) ready.integrations().finish(out);
        try {
            if (ready.started() != null) {
                instance = ready.started();
            } else if (wasStopped) {
                // A VM's start reads nothing once it answers (recordSecretBoot never stamps a VM), nor
                // does a container's whose read failed: read it again for its Running status
                instance = incus.instanceMetadata(name.value());
            }
        } catch (RuntimeException | Error e) {
            ready.integrations().finish(out);
            throw e;
        }
        return new Prepared(templateName, instance, subnetDiagnostic, ready.integrations(), spawnConfig);
    }

    /**
     * The last step before a shell or a command, once the terminal is the caller's to print on:
     * start the instance if it is still stopped, bring its credential identities in line with its
     * account pins, and recreate the host's zmx symlink to its session socket. The TUI calls this
     * after releasing the terminal, as {@code isx shell} does at the end of {@link #prepare}.
     *
     * <p>The reconcile is what makes an account changed on a stopped instance take effect on its
     * next use ({@link InstanceLifecycle#reconcileAccountIdentities}); the TUI's shell used to
     * skip it, and then pushed as the new account and committed as the old one (#907).
     *
     * @param instance the instance as read after the repairs before it
     * @param out      the start's and the reconcile's progress and warnings
     * @return the instance read after starting a stopped container, or null if none was read
     */
    public static JqValue readyForUse(IncusClient incus, InstanceName name, JqValue instance, MachineType machineType,
                                      Output out) {
        var ready = readyForShell(incus, name, instance, machineType, out);
        ready.integrations().finish(out);
        return ready.started();
    }

    /**
     * {@link #readyForUse}'s result: the instance read after starting it, or null, and its host
     * integrations, which may still be running.
     */
    public record Ready(JqValue started, HostIntegration.Pending integrations) {}

    /**
     * {@link #readyForUse} for a shell, which does not wait for the host integrations (#3376):
     * they run beside it, and the caller {@linkplain HostIntegration.Pending#finish finishes} them
     * on every path, after the shell.
     */
    public static Ready readyForShell(IncusClient incus, InstanceName name, JqValue instance, MachineType machineType,
                                      Output out) {
        return readyForShell(incus, name, instance, machineType, out, null);
    }

    private static Ready readyForShell(IncusClient incus, InstanceName name, JqValue instance, MachineType machineType,
                                       Output out, SpawnConfig config) {
        var started = InstanceLifecycle.ensureReady(incus, name, instance, machineType, out);
        // The host halves of its tools (#1720), beside the reconcile and the shell: nothing to
        // run once done, read from this instance, and only once it has started
        var integrations = HostIntegration.startedAllInBackground(incus, name, instance);
        try {
            // From the same read: what ensureReady writes is none of what the reconcile looks at
            if (config != null) {
                InstanceLifecycle.reconcileAccountIdentities(incus, name, instance, config, out);
            } else {
                InstanceLifecycle.reconcileAccountIdentities(incus, name, instance, out);
            }
            ZmxSocketForward.ensureSymlink(name, out);
        } catch (RuntimeException | Error e) {
            integrations.finish(out);
            throw e;
        }
        return new Ready(started, integrations);
    }

    /**
     * Where {@link #repairBeforeUse} reports, so each front end can keep its own output: the
     * repairs' and the start's progress and warnings, and each repair made.
     */
    public record Notices(Output output, BiConsumer<TerminalText, TerminalText> repaired) {}

    /**
     * The repairs an instance may owe before it is used, as {@code isx shell} and the TUI's shell
     * both make them (#907): a static IP from an old bridge, a stale CA (which starts a stopped
     * instance to push the new one, through {@link InstanceLifecycle#startForUse}, so the start
     * re-arms IP spoofing protection and falls back where the host cannot enforce it), then
     * resolv.conf: in its own exec, unless this start's readiness exec already wrote the bridge's
     * gateway there, as a container's does. The TUI runs this while it still owns the terminal, so
     * it passes {@link Notices} that print nothing.
     */
    public static void repairBeforeUse(IncusClient incus, InstanceName name, MachineType machineType, Notices out) {
        var instance = incus.instanceMetadata(name.value());
        if (Jjq.isMissing(instance)) return;
        repairBeforeUse(incus, name, instance, machineType, out);
    }

    /**
     * {@link #repairBeforeUse(IncusClient, InstanceName, MachineType, Notices)} from an already-read
     * instance, returning the freshest metadata after any start or static-IP reassignment.
     */
    public static JqValue repairBeforeUse(IncusClient incus, InstanceName name, JqValue instance,
                                          MachineType machineType, Notices out) {
        return repairBeforeUse(incus, name, instance, machineType, out, BridgeRead.of(incus));
    }

    /** @param bridge the flow's one read of the bridge, for resolv.conf's nameserver */
    static JqValue repairBeforeUse(IncusClient incus, InstanceName name, JqValue instance,
                                   MachineType machineType, Notices out, BridgeRead bridge) {
        return repairBeforeUse(incus, name, instance, machineType, out, bridge, null);
    }

    private static JqValue repairBeforeUse(IncusClient incus, InstanceName name, JqValue instance,
                                           MachineType machineType, Notices out, BridgeRead bridge,
                                           SpawnConfig config) {
        boolean stopped = "Stopped".equalsIgnoreCase(instance.path("status").asText(""));
        boolean mutated = false;
        if (stopped) {
            mutated = fixStaticIpMismatch(incus, name, instance, machineType, out, bridge);
        }
        var started = fixCaMismatch(incus, name, instance, stopped, mutated, machineType, out, config);
        boolean resolvConfSet = false;
        if (started != null) {
            instance = started.instance();
            stopped = false;
            mutated = false;
            // This start's own readiness exec wrote resolv.conf; only a nameserver the bridge
            // has since moved off, or none written, needs the check below
            resolvConfSet = isBridgeGateway(started.nameserver(), bridge);
        }
        if (!stopped && !resolvConfSet) {
            fixResolvConfMismatch(incus, name, bridge, out);
        }
        return mutated ? incus.instanceMetadata(name.value()) : instance;
    }

    /** Whether {@code gateway} is the bridge's, from the flow's one read of it; false for null. */
    private static boolean isBridgeGateway(String gateway, BridgeRead bridge) {
        if (gateway == null) return false;
        try {
            return bridge.address().map(b -> b.gateway().equals(gateway)).orElse(false);
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static boolean fixStaticIpMismatch(IncusClient incus, InstanceName name, JqValue instance,
                                               MachineType machineType, Notices out, BridgeRead bridge) {
        var storedIp = instance.path("config").path(Metadata.STATIC_IP).asText("");
        if (storedIp.isEmpty()) return false;
        try {
            // The listing's own STATIC_IP: no second read of the instance, nor of the bridge
            if (InstanceNetwork.fixStaticIpIfNeeded(incus, name, storedIp, bridge, out.output(), machineType)) {
                out.repaired().accept(TerminalText.literal("Network address moved"),
                        TerminalText.format("%s has an address on the bridge's current subnet now.", name));
                return true;
            }
        } catch (Exception e) {
            out.output().warn(TerminalText.format("Could not move %s to the bridge's current subnet: %s",
                            name, TerminalText.lines(e.getMessage())),
                    TerminalText.format("It may not reach the network until it is moved. The next 'isx shell %s' tries again.",
                            name));
            // The move may have rewritten the NIC before it failed: the caller's read is stale
            return true;
        }
        return false;
    }

    private static void fixResolvConfMismatch(IncusClient incus, InstanceName name, BridgeRead bridge, Notices out) {
        try {
            // The nameserver is the gateway of the flow's one bridge read
            if (ProxyConfig.fixResolvConfIfNeeded(incus, name.value(), ProxyConfig.resolveGatewayIp(bridge))) {
                out.repaired().accept(TerminalText.literal("DNS settings updated"),
                        TerminalText.format("/etc/resolv.conf in %s names the bridge's DNS server now.", name));
            }
        } catch (Exception ignored) {
        }
    }

    /** @param moved whether {@link #fixStaticIpMismatch} rewrote, or may have rewritten, the instance since {@code instance} was read */
    private static InstanceLifecycle.UseStart fixCaMismatch(IncusClient incus, InstanceName container, JqValue instance,
                                                            boolean stopped, boolean moved, MachineType machineType,
                                                            Notices out, SpawnConfig config) {
        // Ensure the container is running so we can push the cert
        InstanceLifecycle.UseStart started = null;
        if (stopped) {
            // A header, as ensureReady's start has: the start's own steps go under it
            try (var ignored = out.output().header(TerminalText.format("Starting %s", container), null)) {
                // A moved instance is started from a fresh read: the old one names the old address,
                // which the readiness wait would pin SSH to
                started = moved ? InstanceLifecycle.startForUseReporting(incus, container, machineType, out.output())
                        : InstanceLifecycle.startForUseReporting(incus, container, instance, machineType, out.output());
                if (started.instance() == null) {
                    started = new InstanceLifecycle.UseStart(incus.instanceMetadata(container.value()), started.nameserver());
                }
            }
        }

        // The start's own read of the instance, or the caller's read when already running
        var current = started != null ? started.instance() : instance;
        if (CertificateAuthority.fixContainerCaIfNeeded(incus, container.value(), current, config,
                warning -> out.output().warn(TerminalText.lines(warning)))) {
            out.repaired().accept(TerminalText.literal("Proxy certificate updated"),
                    TerminalText.format("%s trusts the proxy's current certificate now.", container));
        }
        return started;
    }
}
