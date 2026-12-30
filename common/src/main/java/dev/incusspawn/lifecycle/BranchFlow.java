package dev.incusspawn.lifecycle;

import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqObject;
import dev.incusspawn.config.AccountOrigin;
import dev.incusspawn.config.BuildSource;
import dev.incusspawn.config.AccountResolver;
import dev.incusspawn.config.AccountSelection;
import dev.incusspawn.config.AccountWarnings;
import dev.incusspawn.config.CredentialCheck;
import dev.incusspawn.config.HostResourceSetup;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.BridgeAddress;
import dev.incusspawn.incus.BridgeRead;
import dev.incusspawn.incus.HostNetworkChecks;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.git.AutoRemoteService;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.InstanceUpdate;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.incus.PoolSpace;
import dev.incusspawn.incus.ResourceLimits;
import dev.incusspawn.proxy.CertificateAuthority;
import dev.incusspawn.proxy.ProofToken;
import dev.incusspawn.proxy.ToolProxyResolver;
import dev.incusspawn.proxy.CertificateAuthority.CaStatus;
import dev.incusspawn.proxy.ProxyConfig;
import dev.incusspawn.proxy.ProxyHealthCheck;
import dev.incusspawn.proxy.InstanceSecret;
import dev.incusspawn.proxy.ProxyService;
import dev.incusspawn.tool.MemoryNeed;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.MemorySize;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;

import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;
import static dev.incusspawn.util.TerminalText.literal;

/**
 * Creating a branch from a source instance, without a terminal: everything {@code isx branch}
 * does up to (not including) opening the shell.
 *
 * <p>Split in two so a caller can refuse before anything exists: {@link #preflight} runs every
 * check that can reject the request and creates nothing; {@link #create} copies, configures and
 * (optionally) starts. Both {@code isx branch} and {@code isx mcp} go through here, so an agent
 * gets exactly the branch a user would -- same account resolution, same credential and CA checks.
 *
 * <p>Progress is reported through {@link BuildOutput} as before; a headless caller redirects
 * {@code System.out} rather than getting a second code path.
 */
public final class BranchFlow {

    private BranchFlow() {}


    /**
     * Where the proxy was reached, warning and null if it was not, from the branch's one read of
     * the bridge; replaced by tests, which have no proxy.
     */
    static java.util.function.BiFunction<IncusClient, BridgeRead, ProxyHealthCheck.Reached> proxyHealthCheck =
            ProxyHealthCheck::reachOrWarn;

    /** The session's environment, which GUI passthrough reads; replaced by tests, so a branch can lack one anywhere. */
    static java.util.function.Supplier<Map<String, String>> environment = System::getenv;

    /** Whether a host path exists, which KVM passthrough asks; replaced by tests, so a host can lack /dev/kvm anywhere. */
    static java.util.function.Predicate<String> hostPathExists = path -> java.nio.file.Files.exists(Path.of(path));

    /** The host integrations a started branch runs; replaced by tests. */
    static List<HostIntegration> hostIntegrations = HostIntegration.BUILT_IN;

    /**
     * The CA fingerprints a template is checked against, with the trust set under the given config
     * that the CA check after the start compares the branch's stamp with; replaced by tests, which hold no CA.
     */
    static java.util.function.Function<SpawnConfig, CertificateAuthority.CaTrust> caTrust =
            CertificateAuthority.CaTrust::withAnchors;

    /** Whether isx runs on macOS; replaced by tests, so the macOS refusals are tested anywhere. */
    static java.util.function.BooleanSupplier macOS = dev.incusspawn.Platform::isMacOS;

    /** The RAM in bytes of the VM that runs the instances on macOS; replaced by tests, which have no VM. */
    static java.util.function.LongSupplier macVmMemory = dev.incusspawn.vm.VmManager::memoryBytes;

    /** The Mac's own RAM in bytes, 0 or less when unknown; replaced by tests. */
    static java.util.function.LongSupplier macMemory = ResourceLimits::totalMemoryBytes;

    /**
     * What to branch. A null {@code gui}, {@code kvm}, {@code cpu}, {@code memory}, {@code disk}
     * or {@code mcpClient} means the {@linkplain #defaultsFor default} for the source.
     * {@code extraConfig} is stamped in the same writes as the branch's own metadata: on the copy
     * request itself and again in {@link InstanceLifecycle#configureBranch}, as the {@code clone}
     * type is. {@link #preflight} adds the {@link Metadata#MCP_CALLER} grant to it when the branch
     * is to be a coordinator, a fresh one per branch.
     */
    public record Request(String source, String name, Boolean gui, Boolean kvm,
                          NetworkMode networkMode, Path inbox, Integer cpu, String memory,
                          String disk, List<String> accountOverrides, boolean start,
                          Map<String, String> extraConfig, Boolean mcpClient) {
        public Request {
            accountOverrides = accountOverrides == null ? List.of() : List.copyOf(accountOverrides);
            extraConfig = extraConfig == null ? Map.of() : Map.copyOf(extraConfig);
        }

        /** A request that leaves MCP control to the source's default. */
        public Request(String source, String name, Boolean gui, Boolean kvm,
                       NetworkMode networkMode, Path inbox, Integer cpu, String memory,
                       String disk, List<String> accountOverrides, boolean start,
                       Map<String, String> extraConfig) {
            this(source, name, gui, kvm, networkMode, inbox, cpu, memory, disk, accountOverrides, start,
                    extraConfig, null);
        }

        /**
         * A branch with every setting at the template's default, as {@code isx branch <name> --from <source>},
         * except GUI passthrough, which is always off: this is the agent's branch ({@code isx mcp}),
         * and nobody watches its display. Nor MCP control: no coordinator makes another, whatever
         * the template's {@code coordinator:} says.
         */
        public static Request defaults(String source, String name) {
            return defaults(source, name, NetworkMode.FULL);
        }

        public static Request defaults(String source, String name, NetworkMode networkMode) {
            return new Request(source, name, false, null, networkMode != null ? networkMode : NetworkMode.FULL, null, null, null,
                    null, List.of(), true, Map.of(), false);
        }

        public Request withExtraConfig(Map<String, String> extra) {
            return new Request(source, name, gui, kvm, networkMode, inbox, cpu, memory, disk,
                    accountOverrides, start, extra, mcpClient);
        }

        /** Whether the branch holds the {@link Metadata#MCP_CALLER} grant, once {@link #preflight} decided. */
        public boolean grantsMcpClient() {
            return extraConfig.containsKey(Metadata.MCP_CALLER);
        }
    }

    /**
     * What a branch of a source gets for each setting its {@link Request} leaves open. One rule
     * for {@code isx branch} and the TUI's branch dialog, which shows these as its initial values.
     * The resource limits are worked out when asked for, since a request that sets its own limits
     * should not pay for reading the host.
     *
     * @param guiNote why {@code gui} is off although the source asks for GUI, or null
     * @param kvmNote why {@code kvm} is off although the source asks for KVM, or null
     * @param mcpClient whether the branch drives isx over MCP: its template's {@code coordinator.isx-control-capability}
     * @param mcpClientNote why {@code mcpClient} is off although the source asks for it, or null
     */
    public record Defaults(MachineType machineType, boolean gui, boolean kvm, String guiNote, String kvmNote,
                           boolean mcpClient, String mcpClientNote, MemoryNeed memoryNeed, boolean raisesVmMemory) {
        public Defaults {
            // Nothing to raise to without a need
            raisesVmMemory = raisesVmMemory && memoryNeed != null;
        }

        public Defaults(MachineType machineType, boolean gui, boolean kvm, String guiNote, String kvmNote) {
            this(machineType, gui, kvm, guiNote, kvmNote, false, null);
        }

        public Defaults(MachineType machineType, boolean gui, boolean kvm, String guiNote, String kvmNote,
                        boolean mcpClient, String mcpClientNote) {
            this(machineType, gui, kvm, guiNote, kvmNote, mcpClient, mcpClientNote, null, false);
        }

        /** The CPU limit, or null for a container, which gets none. */
        public Integer cpu() {
            return machineType == MachineType.VM ? ResourceLimits.defaultVmCpus() : null;
        }

        /**
         * The memory limit. A VM's is raised to what its tools are expected to need, as far as the
         * host allows, unless {@link #raisesVmMemory} is false (#2355).
         */
        public String memory() {
            if (machineType != MachineType.VM) return ResourceLimits.adaptiveMemoryLimit(macOS.getAsBoolean());
            return raisesVmMemory ? ResourceLimits.defaultVmMemoryLimit(memoryNeed.total())
                    : ResourceLimits.defaultVmMemoryLimit();
        }

        /** A VM's {@link #memory()} on a host whose figures {@code host} already holds. */
        public String vmMemory(ResourceLimits.VmHost host) {
            return raisesVmMemory ? host.memoryLimit(memoryNeed.total()) : host.memoryLimit();
        }

        public String disk() {
            return ResourceLimits.defaultDiskLimit();
        }
    }

    /**
     * The {@link Defaults} for a branch of {@code source}, given that instance as
     * {@link IncusClient#instanceMetadata} reads it. GUI and KVM follow the source's definition
     * when it is a template, and what the source was built or branched with either way. For KVM
     * a template falls back to its type, a branch only to its own {@code kvm-enabled} stamp.
     *
     * <p>GUI is narrower, since it hands the branch the host's GPU and its whole
     * {@code XDG_RUNTIME_DIR}. Only for a container, which is all passthrough can start with;
     * only from a Wayland session, as outside one (SSH, a headless host) it cannot work and a
     * default should not fail with errors where nobody asked for it; and never from an untrusted
     * lineage, a project-local definition, a project-local ancestor in its chain, or a source
     * built with one: a cloned repository's {@code .incus-spawn/} gets only what stays inside its
     * project, so its {@code gui: true} still needs {@code --gui}.
     *
     * <p>KVM is off by default for the same untrusted sources (#3859): with it comes
     * {@code /dev/vhost-vsock}, whose addresses are the whole host's, so a VM started in the branch
     * reaches past it. It is withheld whole, since KVM without that node could not run nested Incus VMs.
     *
     * <p>KVM is off on macOS whatever the source asks for: there is no {@code /dev/kvm} to pass
     * through (#1254). A template's KVM is how it was built, not a request, so the branch goes
     * ahead without it; only an explicit {@code --kvm} is {@linkplain #kvmUnsupportedOnMacOs refused}.
     *
     * <p>MCP control follows the source's definition alone ({@code coordinator:}, #1812), and
     * only for a built template whose lineage is trusted: a branch of an instance never defaults to
     * it, since the grant is never inherited. Under the same
     * rule as GUI, never from a project-local definition or a source built with one. An airgapped
     * branch cannot reach the proxy that serves it: {@link #mcpClient} turns it off there.
     */
    public static Defaults defaultsFor(String source, JqValue instance, Map<String, ImageDef> defs) {
        var def = defs.get(source);
        var config = instance.path("config");
        var machineType = IncusClient.machineType(instance);
        // Never trust a failed or unfinished build (or an instance descended from one) for host
        // passthrough, coordinator grants, or elevated VM memory defaults. Nor an isx project template
        // or its branches, one made before untrusted-lineage was stamped included, as InstanceRegistry.lineageOf
        var trustedLineage = Metadata.untrustedReason(key -> config.path(key).asText("")).isEmpty()
                && Metadata.untrustedByName(key -> config.path(key).asText("")).isEmpty()
                && !Metadata.TYPE_PROJECT.equals(config.path(Metadata.TYPE).asText(""))
                && config.path(Metadata.PROJECT).asText("").isBlank();
        var wantsGui = machineType == MachineType.CONTAINER && ((def != null && def.isGui())
                || "true".equals(config.path(Metadata.GUI_ENABLED).asText("")));
        var guiNote = wantsGui ? untrustedPassthrough(source, "GUI", "--gui", trustedLineage, def, config, defs) : null;
        if (wantsGui && guiNote == null && GuiPassthrough.waylandProblem(environment.get(), hostPathExists) != null) {
            guiNote = "'" + source + "' asks for GUI passthrough, but isx is not running in a "
                    + "Wayland session, so it is off.";
        }
        var gui = wantsGui && guiNote == null;
        // A template's instance-mode records how it was built, never a per-branch choice; any other
        // source decides by its own kvm-enabled, since it inherits instance-mode even through --no-kvm (#1034)
        var type = config.path(Metadata.TYPE).asText("");
        var builtTemplate = Metadata.TYPE_BASE.equals(type) || Metadata.TYPE_PROJECT.equals(type);
        var template = def != null || builtTemplate;
        var kvm = template
                ? (def != null && def.isKvm()) || "kvm".equals(config.path(Metadata.INSTANCE_MODE).asText(""))
                : "true".equals(config.path(Metadata.KVM_ENABLED).asText(""));
        String kvmNote = null;
        if (kvm) {
            // macOS first: there --kvm is refused, so its note must not suggest it
            kvmNote = macOS.getAsBoolean()
                    ? "'" + source + "' asks for KVM passthrough, which is " + NOT_ON_MACOS + ", so it is off."
                    : untrustedPassthrough(source, "KVM", "--kvm", trustedLineage, def, config, defs);
            kvm = kvmNote == null;
        }
        // Only a template's own definition, never one that merely shares an instance's name, and
        // never a template whose lineage is untrusted (a failed or unfinished build under its name)
        var wantsMcpClient = def != null && builtTemplate && trustedLineage
                && ImageDef.resolveCoordinatorDefault(def, defs);
        String mcpClientNote = null;
        if (wantsMcpClient && projectLocalChain(def, config, defs)) {
            mcpClientNote = "'" + source + "' makes coordinators by default, but a project-local definition is in its "
                    + "chain or its build, so MCP control is off unless chosen (--mcp-client, or the branch dialog's MCP control box).";
        }
        // The template's tools' need, stamped by its build. Only a trusted source raises a VM's
        // RAM by it: a project-local definition could otherwise claim most of the host's memory.
        var memoryNeed = MemoryNeed.fromStamp(config.path(Metadata.MEMORY_NEED).asText(""));
        var raisesVmMemory = memoryNeed != null && machineType == MachineType.VM
                && trustedLineage && !projectLocalChain(def, config, defs);
        return new Defaults(machineType, gui, kvm, guiNote, kvmNote, wantsMcpClient && mcpClientNote == null, mcpClientNote,
                memoryNeed, raisesVmMemory);
    }

    /**
     * Why {@code source} does not turn on passthrough of the host's {@code what} by itself, naming
     * the {@code flag} a person turns it on with, or null when its lineage and definitions are trusted.
     */
    private static String untrustedPassthrough(String source, String what, String flag, boolean trustedLineage,
                                               ImageDef def, JqValue config, Map<String, ImageDef> defs) {
        var unlessChosen = " off unless chosen (" + flag + ", or the branch dialog's " + what + " box).";
        if (!trustedLineage) {
            return "'" + source + "' has an untrusted lineage, so " + what + " passthrough is" + unlessChosen;
        }
        if (projectLocalChain(def, config, defs)) {
            return "'" + source + "' asks for " + what + " passthrough from a project-local definition, so it is" + unlessChosen;
        }
        return null;
    }

    private static final String NOT_ON_MACOS = "not available on macOS, where isx runs containers only";

    /*
     * The two refusals below are the one gate for isx branch, isx mcp and the TUI's branch dialog,
     * so each refuses with the same sentence before anything is created, instead of failing later
     * in a lower layer: macOS's appliance has no nested virtualization (#1254).
     */

    /** Why a branch of {@code source}, of type {@code machineType}, cannot be made on this host, or null when it can. */
    public static String vmUnsupportedOnMacOs(String source, MachineType machineType) {
        if (machineType != MachineType.VM || !macOS.getAsBoolean()) return null;
        return "VM instances are " + NOT_ON_MACOS + ", and '" + source + "' is a VM. Branch a container template instead.";
    }

    /**
     * Why a branch on {@code network} cannot hold the {@link Metadata#MCP_CALLER} grant, or null
     * when it can: an airgapped instance has no route to the proxy that serves {@code isx mcp}.
     */
    public static String mcpClientUnreachable(NetworkMode network) {
        return network == NetworkMode.AIRGAP ? "an airgapped instance cannot reach " + ProxyConfig.MCP_DOMAIN : null;
    }

    /** Why a branch asking for KVM passthrough ({@code kvm}) cannot be made on this host, or null when it can. */
    public static String kvmUnsupportedOnMacOs(boolean kvm) {
        if (!kvm || !macOS.getAsBoolean()) return null;
        return "KVM passthrough is " + NOT_ON_MACOS + ". Leave out --kvm, or untick KVM passthrough in the branch dialog.";
    }

    /**
     * Warns when the branch gets less memory than its template's tools are expected to need
     * (#2355): with an explicit {@code --memory}, or a default the host or the source's trust held
     * below the need. From the stamp {@link #defaultsFor} read, so no request and no definition.
     */
    static void warnIfMemoryShort(String source, String requested, String memory, Defaults defaults) {
        var need = defaults.memoryNeed();
        if (need == null) return;
        if (macOS.getAsBoolean()) {
            warnIfMemoryShortInMacVm(source, requested, memory, need);
            return;
        }
        var percentage = memory.strip().endsWith("%");
        var given = MemorySize.ofLimit(memory, percentage ? ResourceLimits.totalMemoryBytes() : -1);
        // Nothing more is read unless the warning is given
        if (given < 0 || given >= need.total()) return;
        String why = null;
        if (requested == null) {
            var what = defaults.machineType() == MachineType.VM ? "a VM" : "a container";
            if (defaults.machineType() == MachineType.VM && !defaults.raisesVmMemory()) {
                why = "A project-local or untrusted template does not raise a VM's memory by itself.";
            } else if (ResourceLimits.totalMemoryBytes() <= 0) {
                why = "isx could not read this host's memory, so it gives " + what + " a fixed default.";
            } else {
                var share = defaults.machineType() == MachineType.VM
                        ? ResourceLimits.VM_MEMORY_SHARE : ResourceLimits.CONTAINER_MEMORY_SHARE;
                why = "By default isx gives " + what + " at most " + Math.round(share * 100) + "% of this host's memory.";
            }
        }
        need.warnIfShort(BuildOutput.bound(), "This branch of '" + source + "'", given,
                percentage ? memory + " (" + MemorySize.shown(given) + ")" : memory, why);
    }

    /**
     * The part of a Mac VM's RAM its kernel leaves to use: it kept 2.4% to 3.7% back in VMs of 2 to
     * 4 GiB (#3569), rounded up so that a {@code --memory} isx suggests stays below what the VM has.
     */
    private static final double MAC_VM_USABLE_SHARE = 0.95;

    /**
     * {@link #warnIfMemoryShort} on macOS, where a container has at most the VM's RAM, and a
     * {@code --memory} that reaches it is a ceiling that never binds (#3569): when the tools need
     * that much, the warning asks for a larger VM. Containers only, since a VM source is refused there.
     */
    private static void warnIfMemoryShortInMacVm(String source, String requested, String memory, MemoryNeed need) {
        var vm = macVmMemory.getAsLong();
        var percentage = memory.strip().endsWith("%");
        var limit = MemorySize.ofLimit(memory, vm);
        // The appliance's Incus counts a KiB of the VM's RAM as 1000 bytes (design/instances.md)
        if (percentage && limit > 0) limit = limit / 1024 * 1000;
        var given = Math.min(limit, vm);
        if (given < 0 || given >= need.total()) return;
        var details = new ArrayList<String>();
        if (requested == null) {
            details.add("By default isx gives a container at most " + memory + " of the memory of the VM that runs the instances.");
        }
        var vmTooSmall = MemorySize.parse(MemorySize.wholeGib(need.total())) >= vm * MAC_VM_USABLE_SHARE;
        if (vmTooSmall) {
            var mac = macMemory.getAsLong();
            details.add("The VM that runs the instances has " + MemorySize.shown(vm) + ", too little to give one container that much.");
            details.add(mac > 0 && need.total() >= mac * MAC_VM_USABLE_SHARE
                    ? "This Mac has " + MemorySize.shown(mac) + ", so a larger VM would be too small as well."
                    : "To give the VM more, set vm.memory in config.yaml, then run 'isx vm restart', which stops every running instance."
                            + " 'isx vm status' shows whether a larger size is already set and only needs the restart.");
        }
        var shown = percentage ? memory + " (" + MemorySize.shown(given) + ")"
                : limit > vm ? "at most " + MemorySize.shown(vm) : memory;
        need.warnIfShort(BuildOutput.bound(), "This branch of '" + source + "'", given, shown,
                details.isEmpty() ? null : String.join("\n", details), !vmTooSmall);
    }

    /**
     * Whether {@code def}, its chain, or any definition the source was built from is project-local.
     * Asked only where it decides something, since it parses the source's {@code BUILD_SOURCE}.
     */
    private static boolean projectLocalChain(ImageDef def, JqValue config, Map<String, ImageDef> defs) {
        return projectLocal(def, config) || (def != null && ImageDef.anyProjectLocal(def, defs));
    }

    /** Whether {@code def}, or any definition the source was built from, is project-local; a build stamp that cannot be read counts as one. */
    private static boolean projectLocal(ImageDef def, JqValue config) {
        if (def != null && def.getProjectRoot() != null) return true;
        return BuildSource.usedProjectLocal(config.path(Metadata.BUILD_SOURCE).asText(""));
    }

    /**
     * Whether a branch made from {@code req} drives isx over MCP: the request's choice, else the
     * default, which an airgapped branch and a workshop branch do without. Never a grant the caller put in
     * {@code extraConfig}: {@link #preflight} mints its own, and strips one it did not decide on.
     */
    static boolean mcpClient(Request req, Defaults defaults) {
        if (req.mcpClient() != null) return req.mcpClient();
        // A workshop branch of a template that makes coordinators is no coordinator (#3337)
        if (req.extraConfig().containsKey(Metadata.WORKSHOP_SESSION)) return false;
        return defaults.mcpClient() && mcpClientUnreachable(req.networkMode()) == null;
    }

    /** Whether a branch made from {@code req} gets GUI passthrough: the request's choice, else the default. */
    static boolean gui(Request req, Defaults defaults) {
        return req.gui() != null ? req.gui() : defaults.gui();
    }

    /**
     * A request that passed {@link #preflight}: nothing has been created yet.
     *
     * @param sourceInstance the source as preflight read it, so {@link #create} need not read it again
     * @param settings the host's config as preflight read it, for what the copy stamps from it
     *                 without reading it again
     * @param template the leaf template the source was built from ({@link Inherited#template}), which
     *                 the new branch's default action is resolved against
     * @param defaults the {@link #defaultsFor defaults} for the source, worked out once
     * @param proxyOnlyNic for a proxy-only branch, the bridge NIC as the copy will have it, before
     *                     its restriction; null for any other branch, or a source with no such NIC
     * @param poolUsage the copy's pool as the space check read it, for {@code isx branch}'s
     *                  {@link dev.incusspawn.incus.DiskHint}; null when it could not be read
     * @param proxy where the health check reached the proxy, which the account refresh signals;
     *              null for an airgapped branch, which checks no proxy
     * @param served the tools the proxy serves under {@code settings}, which the start's proofs take
     * @param tools the loader preflight scanned the tool directories with, which the branch's action
     *              resolver reuses (#3374); both are set by {@link #preflight}, null only from the
     *              short constructor
     * @param caTrust the host's CA and trust set as preflight read them, which the CA check after
     *                the start compares the branch's stamp with (#3382); null for an airgapped
     *                branch, which has no such check, and from the short constructor
     */
    public record Preflight(Request request, Map<String, ImageDef> defs,
                            Map<String, String> accounts, Map<String, AccountOrigin> accountOrigins,
                            dev.incusspawn.config.SpawnConfig settings,
                            JqValue sourceInstance, String template, Defaults defaults,
                            IncusClient.NicDevice proxyOnlyNic, IncusClient.PoolUsage poolUsage,
                            String subnetDiagnostic, BridgeRead bridge, ProxyHealthCheck.Reached proxy,
                            Map<String, ToolSetup> served, ToolDefLoader tools,
                            CertificateAuthority.CaTrust caTrust) {
        public Preflight(Request request, Map<String, ImageDef> defs,
                         Map<String, String> accounts, Map<String, AccountOrigin> accountOrigins,
                         dev.incusspawn.config.SpawnConfig settings,
                         JqValue sourceInstance, String template, Defaults defaults,
                         IncusClient.NicDevice proxyOnlyNic, IncusClient.PoolUsage poolUsage) {
            this(request, defs, accounts, accountOrigins, settings, sourceInstance, template, defaults,
                    proxyOnlyNic, poolUsage, null, null, null, null, null, null);
        }

        /** The bridge as preflight read it, or a read of its own for one made without it. */
        BridgeRead bridgeOf(IncusClient incus) {
            return bridge != null ? bridge : BridgeRead.of(incus);
        }
    }

    /** An account selection, its inherited source template/accounts, and who chose each pin in it. */
    private record ResolvedAccounts(Inherited inherited, Map<String, String> accounts,
                                    Map<String, AccountOrigin> origins) {}

    /**
     * A refusal. {@code reported} is true when the reason was already printed (a banner, the
     * proxy's own diagnosis), so a CLI caller should not print it again; the message is always
     * a complete sentence for callers that did not see that output.
     */
    public static final class BranchException extends RuntimeException {
        private final boolean reported;

        public BranchException(String message) {
            this(message, false);
        }

        public BranchException(String message, boolean reported) {
            super(message);
            this.reported = reported;
        }

        public boolean reported() {
            return reported;
        }
    }

    /**
     * Run every check that can refuse the branch, before anything is created. The caller has
     * already established that {@code source} exists (the CLI while resolving it, the MCP server
     * through its template policy), so it is not looked up again here.
     */
    public static Preflight preflight(IncusClient incus, Request req) {
        return preflight(incus, req, ImageDef.loadAll());
    }

    /**
     * {@link #preflight(IncusClient, Request)} against a given set of definitions, e.g.
     * {@link ImageDef#loadTrusted()} for a caller that must not see project-local ones.
     */
    public static Preflight preflight(IncusClient incus, Request req, Map<String, ImageDef> defs) {
        return preflight(incus, req, defs, null);
    }

    /**
     * Who is asked for the accounts a branch lacks before it is refused for them: a person at a
     * terminal, through each account's own setup step. Only {@code isx branch} passes one, so the
     * MCP server and the TUI refuse as before.
     */
    @FunctionalInterface
    public interface MissingAccounts {
        /**
         * Asks for {@code missing}, which {@code template} needs. A step that warns of the account
         * it saves adds that to {@code said}, so the branch does not say it again (#3211).
         *
         * @return whether any account was set up, so the check is worth making again
         */
        boolean ask(String template, List<CredentialCheck.Missing> missing, AccountWarnings said);
    }

    /**
     * {@link #preflight(IncusClient, Request, Map)}, asking {@code missingAccounts}, when not
     * null, for the accounts the branch lacks, and refusing only for what is still missing.
     */
    public static Preflight preflight(IncusClient incus, Request req, Map<String, ImageDef> defs,
                                      MissingAccounts missingAccounts) {
        return preflight(incus, req, defs, missingAccounts, null);
    }

    /** {@link #preflight(IncusClient, Request, Map, MissingAccounts)} reusing a source read the caller already made. */
    public static Preflight preflight(IncusClient incus, Request req, Map<String, ImageDef> defs,
                                      MissingAccounts missingAccounts, JqValue prefetchedSource) {
        return preflight(incus, req, defs, missingAccounts, prefetchedSource, null);
    }

    /**
     * {@link #preflight(IncusClient, Request, Map, MissingAccounts, JqValue)} sharing the bridge
     * read the caller's own proxy check made just before, such as the TUI's at a branch's confirm;
     * null to read it here.
     */
    public static Preflight preflight(IncusClient incus, Request req, Map<String, ImageDef> defs,
                                      MissingAccounts missingAccounts, JqValue prefetchedSource,
                                      BridgeRead callersBridge) {
        return preflight(incus, req, defs, missingAccounts, prefetchedSource, callersBridge, null, new AccountWarnings());
    }

    /**
     * {@link #preflight(IncusClient, Request, Map, MissingAccounts, JqValue, BridgeRead)} on the
     * config.yaml the caller already read, such as the one {@code defs} were loaded from, or a
     * read of its own when {@code settings} is null. The branch then reads it no more (#3374).
     * {@code said} is what the caller's run said already of an account a tool cannot use, such as
     * at the build of the template it now branches: the branch does not say it again (#3614).
     */
    public static Preflight preflight(IncusClient incus, Request req, Map<String, ImageDef> defs,
                                      MissingAccounts missingAccounts, JqValue prefetchedSource,
                                      BridgeRead callersBridge, SpawnConfig settings, AccountWarnings said) {
        // Before any Incus request: the request alone says it asks for KVM
        var refusal = kvmUnsupportedOnMacOs(Boolean.TRUE.equals(req.kvm()));
        if (refusal != null) throw new BranchException(refusal);
        // Only the request's choice decides: a stamp in extraConfig is replaced or stripped below
        if (Boolean.TRUE.equals(req.mcpClient())) {
            refusal = mcpClientUnreachable(req.networkMode());
            if (refusal != null) throw new BranchException(refusal + ".");
            // A workshop instance reaches the workshop server alone (#3337): with both stamps the
            // proxy would admit it to neither route
            if (req.extraConfig().containsKey(Metadata.WORKSHOP_SESSION)) {
                throw new BranchException("a workshop instance cannot also be an MCP client.");
            }
        }
        // The host's route and firewall checks only warn and read nothing of Incus: started now,
        // they run beside the reads below and the proxy health check (#3377)
        var hostChecks = req.networkMode() != NetworkMode.AIRGAP ? HostNetworkChecks.start() : HostNetworkChecks.NONE;
        // Then from the source, before any other check, so a VM is not first refused for its name
        var sourceInstance = prefetchedSource != null ? prefetchedSource : incus.instanceMetadata(req.source());
        refusal = vmUnsupportedOnMacOs(req.source(), IncusClient.machineType(sourceInstance));
        if (refusal != null) throw new BranchException(refusal);
        for (var asked : List.of(req.source(), req.name())) {
            refusal = InstanceName.problem(asked);
            if (refusal != null) throw new BranchException(refusal);
        }
        if (incus.exists(req.name())) {
            throw new BranchException("an instance named '" + req.name() + "' already exists.");
        }
        // A branch's first writes would fill a pool this short, and a full disk stops Incus (#2555).
        // The source's pool is the copy's whenever it is CoW, which is every branch worth the read
        var pool = IncusClient.rootDiskPoolFromDevices(sourceInstance.path("expanded_devices"));
        var poolUsage = PoolSpace.read(incus, pool);
        refusal = PoolSpace.check(incus, poolUsage, pool, PoolSpace.Need.BRANCH);
        if (refusal != null) throw new BranchException(refusal);

        // Resolve and validate the account selection before anything is created: a typo
        // should be reported now, not as a failed API call inside the container later.
        // The one read of config.yaml and scan of the tool directories the branch makes: its
        // proofs, CA check and identity reconcile take them from the preflight (#3374)
        var config = settings != null ? settings : SpawnConfig.load();
        // The full loader: the credential check follows a project-local tool's requires: too
        var loader = new ToolDefLoader(config.getSearchPaths());
        var served = ToolProxyResolver.proxyToolSetups(config, loader);
        ResolvedAccounts accounts;
        var credError = "";
        try {
            accounts = resolveAccountSelection(incus, req.source(), sourceInstance, req.accountOverrides(), defs, config,
                    AccountSelection.byNamespace(served));
        } catch (AccountSelection.InvalidSelectionException
                 | AccountResolver.UnknownAccountException e) {
            throw new BranchException(e.getMessage());
        }

        String subnetDiagnostic = null;
        // Read once when first asked, by the health check, the subnet check, the proxy-only ACL
        // and the branch's configuration, so an airgapped branch reads nothing
        var bridge = callersBridge != null ? callersBridge : BridgeRead.of(incus);
        ProxyHealthCheck.Reached proxy = null;
        // The host's trust, read once here: the CA check after the start compares with it (#3382)
        CertificateAuthority.CaTrust trust = null;
        if (req.networkMode() != NetworkMode.AIRGAP) {
            proxy = proxyHealthCheck.apply(incus, bridge);
            if (proxy == null) {
                throw new BranchException("the isx proxy is not running; "
                        + "run 'isx doctor' to diagnose.", true);
            }
            subnetDiagnostic = hostChecks.warn(bridge);
            trust = caTrust.apply(config);
            checkCaMismatch(incus, sourceInstance, InstanceName.of(req.source()), trust);
            credError = missingCredentials(config, accounts.inherited(), accounts.accounts(), defs,
                    loader.allToolSetups(), served);
            // Without anyone to ask, refused here as ever; else asked once nothing else refuses it
            if (!credError.isEmpty() && missingAccounts == null) throw new BranchException(credError);
        }

        try {
            // A source read that failed must not pass the gate: ask Incus again, which throws
            if (dev.incusspawn.config.Jjq.isMissing(sourceInstance)) {
                HostResourceSetup.requireBranchableTemplate(incus, req.source());
            } else {
                HostResourceSetup.requireBranchableTemplate(req.source(), sourceInstance);
            }
        } catch (HostResourceSetup.ForbiddenMountTargetException e) {
            throw new BranchException(e.getMessage());
        }
        if (req.networkMode() != NetworkMode.FULL) {
            refusal = InstanceNetwork.passthroughRefusal("'" + req.source() + "', the source of this "
                    + (req.networkMode() == NetworkMode.AIRGAP ? "airgapped" : "proxy-only") + " branch,", sourceInstance,
                    "remove the device from it or its profile, or branch with full network.");
            if (refusal != null) throw new BranchException(refusal);
        }
        // Last, and before anything is created: a host that cannot enforce proxy-only on its side
        // gets no proxy-only instance at all (#1137)
        IncusClient.NicDevice proxyOnlyNic = null;
        if (req.networkMode() == NetworkMode.PROXY_ONLY) {
            // The branch copies its source's devices and profiles, so it would have the same NICs;
            // an airgapped source's are masked, and the branch puts the profile's back. Outside the
            // try: a profile that cannot be read is no firewall problem.
            var asBranched = NetworkMode.isAirgapped(sourceInstance)
                    ? InstanceNetwork.unmaskNics(incus, sourceInstance, new InstanceUpdate()) : sourceInstance;
            proxyOnlyNic = IncusClient.nic(asBranched, BridgeAddress.BRIDGE);
            try {
                ProxyOnlyAcl.requireOneNic("'" + req.source() + "', the source of this proxy-only branch,", asBranched,
                        "Remove the device from it or its profile, or use full network or --airgap.");
                ProxyOnlyAcl.ensure(incus, bridge.require().gateway());
            } catch (ProxyOnlyAcl.NotEnforceableException e) {
                throw new BranchException(e.getMessage());
            } catch (RuntimeException e) {
                throw new BranchException("the proxy-only restriction could not be set up on the host: " + e.getMessage());
            }
        }
        if (!credError.isEmpty()) {
            var asked = requireAccountsAfterAsking(missingAccounts, said, config, served, accounts, defs, loader);
            config = asked.config();
            served = asked.served();
            // A person's answer can take minutes, in which the host's CAs may change: the check
            // after the start then reads the set afresh rather than compare with this one
            if (trust != null) trust = new CertificateAuthority.CaTrust(trust.current(), trust.superseded());
        }
        // Once nothing else refuses the branch, and with what was just set up: an airgapped one
        // reaches no account, so it is not checked
        if (req.networkMode() != NetworkMode.AIRGAP) {
            warnOfAccounts(said, config, accounts, defs, loader);
        }
        var defaults = defaultsFor(req.source(), sourceInstance, defs);
        return new Preflight(withMcpClient(req, defaults), defs, accounts.accounts(), accounts.origins(), config,
                sourceInstance, accounts.inherited().template(), defaults, proxyOnlyNic, poolUsage,
                subnetDiagnostic, bridge, proxy, served, loader, trust);
    }

    /**
     * {@code req} with the {@link Metadata#MCP_CALLER} grant when the branch is to be a coordinator,
     * a fresh one minted here, and without it otherwise, whatever the caller put in
     * {@code extraConfig}. Never from the source: no copy inherits the grant.
     */
    private static Request withMcpClient(Request req, Defaults defaults) {
        var granted = mcpClient(req, defaults);
        if (!granted && !req.grantsMcpClient()) return req;
        var extra = new LinkedHashMap<>(req.extraConfig());
        if (granted) extra.put(Metadata.MCP_CALLER, Metadata.newMcpCallerGrant());
        else extra.remove(Metadata.MCP_CALLER);
        return req.withExtraConfig(extra);
    }

    /**
     * Copy, configure and (unless the request says otherwise) start the branch. Returns the
     * runtime config prefetched for the start, or null when the request asked not to start it.
     * The host integrations have run and been reported when it returns.
     */
    public static RuntimeSetup.RuntimeConfig create(IncusClient incus, Preflight preflight) {
        var created = createHoldingIntegrations(incus, preflight);
        created.integrations().finish(BuildOutput.bound());
        return created.runtime();
    }

    /**
     * A started branch, whose host integrations may still be running: the caller
     * {@linkplain HostIntegration.Pending#finish finishes} them on every path once the person can
     * type, such as after the shell it opens (#3376).
     */
    public record Created(RuntimeSetup.RuntimeConfig runtime, HostIntegration.Pending integrations) {}

    /**
     * {@link #create}, leaving the host integrations (herdr, hc, Rex) to the caller, so the shell
     * it opens next does not wait for their host commands. They start after the branch's last step
     * that can fail, so a failed branch never leaves them running.
     */
    public static Created createHoldingIntegrations(IncusClient incus, Preflight preflight) {
        return createHoldingIntegrations(incus, preflight, () -> { });
    }

    /**
     * {@link #createHoldingIntegrations(IncusClient, Preflight)}, running {@code copied} once Incus
     * has made the copy, before anything configures or starts it: from then on the instance can be
     * deleted, and a throw ends the branch there. A delete during the copy can leave an instance
     * Incus no longer deletes (#3603).
     */
    public static Created createHoldingIntegrations(IncusClient incus, Preflight preflight, Runnable copied) {
        var req = preflight.request();
        var name = InstanceName.of(req.name());
        var source = InstanceName.of(req.source());
        var networkMode = req.networkMode();

        // The tools the proxy serves, as preflight found them: a tool from the current directory's
        // own definitions counts there as the trusted one of its name, or as absent, so it does not
        // decide what the branch is given. A preflight made without them reads them while the copy runs
        var placeholders = preflight.served() != null
                ? CompletableFuture.completedFuture(ProofToken.declaredFrom(preflight.settings(), preflight.served()))
                : HostReads.forStart().declaredInBackground();
        // Likewise the host's terminfo for a terminal the guest image may lack: the setup script
        // after the start takes it, so the start never waits for infocmp (#3381)
        dev.incusspawn.incus.Terminfo.fromHost(System.getenv("TERM"));

        // The source as preflight read it, for the copy plan
        var sourceInstance = preflight.sourceInstance();

        var copyPlan = incus.planCopy(sourceInstance);
        if (!copyPlan.cow()) {
            BuildOutput.warn(format("'%s' will take as much disk as '%s': isx makes a full copy, since the %s.",
                    name, source, line(copyPlan.fullCopyReason())), "'isx doctor' gives the details.");
        }
        // The branch's own secret, its hash stamped by the copy request: no extra write, and no
        // moment in which the new instance carries the hash of its source's. The ChatGPT session
        // it is served goes in the same write, keyed with that secret (#1332): a branch never
        // inherits its source's verifiers, and its delivery writes the guest's Codex auth.json
        var copyConfig = new LinkedHashMap<>(req.extraConfig());
        var secret = InstanceSecret.stampInto(copyConfig, placeholders.join().placeholders());
        var chatGptAuth = dev.incusspawn.proxy.ChatGptStart.stampBranchInto(copyConfig,
                preflight.accounts().get(dev.incusspawn.proxy.ChatGptAccounts.NAMESPACE),
                secret.secret(), preflight.settings(), new dev.incusspawn.proxy.ChatGptSessionStore());
        var delivered = new InstanceSecret.Delivery(secret.secret(), secret.proofSecret(),
                secret.proofGeneration(), chatGptAuth);
        // An instance from the copy on, not its template's base: a branch interrupted before
        // configureBranch would otherwise pass for a template, which isx list -q never shows.
        copyConfig.put(Metadata.TYPE, Metadata.TYPE_CLONE);
        // Nor its source's ownership, isx mcp's or an external owner's (#1720): configureBranch drops what the caller did not
        // stamp, but the copy is listed before that, and an agent's idempotency key would make it
        // answer for its source's create meanwhile (#1011). An empty value unsets.
        var sourceConfig = sourceInstance.path("config");
        // An untrusted source makes an untrusted copy (#936), whatever the caller asked to stamp: a
        // failed build from before the taint existed gets it here. Never by a name alone, which
        // would make a template merely named *-failed-build taint its tree for good
        var untrusted = Metadata.untrustedReason(key -> sourceConfig.path(key).asText(""));
        if (untrusted.isEmpty() && !Metadata.untrustedByName(key -> sourceConfig.path(key).asText("")).isEmpty()) {
            // The source was branched, before the stamp existed, from something named *-failed-build:
            // stamp the copy when that is a failed build, or is gone and cannot say it was not, so
            // the copy stays untrusted once the instances between are deleted. A template merely
            // named so is asked, and spares the copy. Only for such a name: no other branch pays
            // the request
            var parentName = sourceConfig.path(Metadata.PARENT).asText("");
            var parent = incus.instanceMetadataOrThrow(parentName);
            var parentReason = parent == null ? "" : Metadata.untrustedReason(key -> parent.path("config").path(key).asText(""));
            if (parent == null || !parentReason.isEmpty()) {
                untrusted = "branched from " + (parent == null ? "a deleted *-" + Metadata.TYPE_FAILED_BUILD : parentReason);
            }
        }
        if (!untrusted.isEmpty()) copyConfig.put(Metadata.UNTRUSTED_LINEAGE, untrusted);
        if (sourceConfig instanceof io.hyperfoil.tools.jjq.value.JqObject sourceObj) {
            sourceObj.keys().forEach(key -> {
                if (Metadata.isOwnershipKey(key)) copyConfig.putIfAbsent(key, "");
            });
        }
        // Nor its source's parent and age (#3894), which it would show until configureBranch, and for
        // good if isx is killed first. No time of its own yet: an empty stamp is how isx mcp knows an
        // airgapped copy nobody configured, and a listing shows Incus's time meanwhile (Metadata.createdOr)
        copyConfig.put(Metadata.PARENT, source.value());
        copyConfig.put(Metadata.CREATED, "");
        // A proxy-only copy is restricted from the copy request on (#2009): a branch killed before
        // configureBranch runs no cleanup, and its copy must not then start with full network,
        // whether isx starts it (the stamp, which ProxyOnlyAcl.enforce reads) or Incus does (the ACL)
        var copyDevices = new LinkedHashMap<String, Map<String, String>>();
        if (networkMode == NetworkMode.PROXY_ONLY) {
            copyConfig.put(Metadata.NETWORK_MODE, NetworkMode.PROXY_ONLY.name());
            var nic = preflight.proxyOnlyNic();
            if (nic != null) {
                copyDevices.put(nic.name(), ProxyOnlyAcl.restricted(nic.config()));
                // Preflight left no other network device, so nothing airgap masked remains masked
                copyConfig.put(Metadata.AIRGAP_MASKED, "");
            }
        }
        // So is an airgapped copy (#2014): the stamp makes any isx start mask what it gains
        // (AirgapGuard.enforce), and the masks leave an 'incus start' no network device at all.
        // configureBranch masks the copy again from its own read, which then finds only what the
        // source gained since preflight read it, and keeps the stamp
        if (networkMode == NetworkMode.AIRGAP) {
            var masks = InstanceNetwork.masks(incus, sourceInstance);
            copyConfig.put(Metadata.NETWORK_MODE, NetworkMode.AIRGAP.name());
            copyConfig.put(Metadata.AIRGAP_MASKED, masks.stamp());
            copyDevices.putAll(masks.devices());
        }
        // The lock's bound is made of the ready timeouts, and the preflight's read of config.yaml has them
        if (preflight.settings() != null) incus.readyTimeoutsFrom(preflight.settings());
        // Before the copy, which is listed as soon as it is made: another isx that starts it or opens
        // a shell in it waits, rather than give it a second secret or restart a VM whose agent is not
        // up yet (#3617)
        try (var lock = InstanceLifecycle.secretLock(incus, name.value(), preflight.defaults().machineType(),
                "branching " + name, BuildOutput.bound())) {
            BuildOutput.stepStart(format("Copying %s", source));
            incus.copy(source.value(), name.value(), copyPlan, copyConfig, copyDevices);
            BuildOutput.stepDone();
            try {
                copied.run();
                return configureAndStart(incus, preflight, delivered, placeholders.join().placeholders(), lock);
            } catch (RuntimeException | Error e) {
                // A proxy-only copy is restricted from the copy request on, but it may not be fully
                // configured, and anyone could start it under the name chosen for a working one (#1979)
                if (networkMode == NetworkMode.PROXY_ONLY) removeFailedCopy(incus, name, e);
                throw e;
            }
        }
    }

    /**
     * Delete {@code name}, the copy of a branch that failed with {@code failure}, and what isx set
     * up for it on the host. One that cannot be deleted is named in a warning, and the failure
     * still stands.
     */
    static void removeFailedCopy(IncusClient incus, InstanceName name, Throwable failure) {
        // The failure may have struck mid-step
        BuildOutput.abandonStep();
        try {
            incus.delete(name.value(), true);
        } catch (RuntimeException cleanup) {
            failure.addSuppressed(cleanup);
            BuildOutput.warn(format("Could not remove %s, the copy of the failed branch: %s", name, lines(cleanup.getMessage())),
                    format("It may not be fully configured; remove it with 'isx destroy %s'.", name));
            return;
        }
        try {
            InstanceLifecycle.removeHostIntegration(name, BuildOutput.bound());
        } catch (RuntimeException cleanup) {
            failure.addSuppressed(cleanup);
        } finally {
            // It may have taken a static IP, which the proxy would map to it
            InstanceDestroyer.refreshProxy();
        }
        BuildOutput.step(format("Removed %s, the copy of the failed branch.", name));
    }

    /**
     * The branch after its copy: configured and, unless the request says otherwise, started.
     *
     * @param secretLock the instance's {@link InstanceLifecycle#secretLock}, handed over to the
     *                   recording of the boot, which lets go of it
     */
    private static Created configureAndStart(IncusClient incus, Preflight preflight,
                                                                InstanceSecret.Delivery secret,
                                                                List<ProofToken.Placeholder> placeholders,
                                                                InstanceLifecycle.SecretLock secretLock) {
        var req = preflight.request();
        var name = InstanceName.of(req.name());
        var source = InstanceName.of(req.source());
        var networkMode = req.networkMode();
        var defaults = preflight.defaults();
        // Well before the start; a VM takes its SMBIOS UUID at every boot instead (design/instances.md "Branching")
        if (defaults.machineType() == MachineType.CONTAINER) MachineId.giveOwn(incus, name);

        // Configure GUI before start so environment.* keys are visible to init. First, because
        // it may push files: any push lands well before the start (see prefetchAndStart).
        if (req.gui() == null && defaults.guiNote() != null) BuildOutput.warn(lines(defaults.guiNote()));
        // Only for a choice left to the default: an explicit no needs no reason, and the TUI's
        // dialog, which always sends its box, gives its reason in the box's row
        if (req.mcpClient() == null && !req.grantsMcpClient()) {
            if (defaults.mcpClientNote() != null) {
                BuildOutput.warn(lines(defaults.mcpClientNote()));
            } else if (defaults.mcpClient()) {
                BuildOutput.warn(format("'%s' makes coordinators by default, but %s, so MCP control is off.",
                        source, line(mcpClientUnreachable(networkMode))));
            }
        }
        if (gui(req, defaults)) {
            var whyNot = GuiPassthrough.configureGui(incus, name.value(), environment.get(), hostPathExists);
            if (whyNot != null) {
                // configureGui may have written GUI devices to the copy before failing: read it
                GuiPassthrough.removeGui(incus, name.value());
                // One warning, its cause and advice with it, which the TUI keeps in its log (#1690)
                whyNot.warn(BuildOutput.bound(), "Continuing without GUI passthrough.");
            }
        } else {
            // Clean up inherited GUI devices/env from incus copy
            GuiPassthrough.removeGui(incus, name.value(), preflight.sourceInstance());
        }

        var cpuLimit = req.cpu() != null ? req.cpu() : defaults.cpu();
        var cpu = cpuLimit == null ? null : String.valueOf(cpuLimit);
        var memory = req.memory() != null ? req.memory() : defaults.memory();
        var disk = req.disk() != null ? req.disk() : defaults.disk();

        // What the copy above was given: a note under it, not a line among the steps (#2528)
        BuildOutput.stepNote(format("Resource limits: %s%s memory, %s disk.",
                cpu != null ? format("%s CPUs, ", line(cpu)) : literal(""), line(memory), line(disk)));
        warnIfMemoryShort(source.value(), req.memory(), memory, defaults);
        if (req.kvm() == null && defaults.kvmNote() != null) BuildOutput.warn(lines(defaults.kvmNote()));
        var enableKvm = req.kvm() != null ? req.kvm() : defaults.kvm();
        var machineType = defaults.machineType();
        var configured = InstanceLifecycle.configureBranch(incus, name, new InstanceLifecycle.BranchSettings(
                cpu, memory, disk, networkMode, source.value(), preflight.accounts(),
                preflight.accountOrigins(), enableKvm, req.extraConfig(), req.start(),
                new BranchDevices(true, req.inbox(), hostPathExists)), preflight.bridgeOf(incus));
        announceAccountSelection(preflight.accounts(), preflight.proxy());
        // From the configuration's own read: nothing since has changed what the remotes read.
        // The host checkouts' git remotes are added while the branch starts: nothing in the
        // instance needs them, and with many checkouts they took a visible share of the wait
        var remotes = AutoRemoteService.addRemotesInBackground(name, configured, preflight.settings(), preflight.defs());
        // Finished before any return: reported among the branch's steps, and complete before the
        // shell takes the terminal or a failed branch's cleanup looks for its remotes
        Started started;
        try {
            started = startConfigured(incus, preflight, secret, placeholders, machineType, configured, secretLock);
        } catch (RuntimeException | Error e) {
            // The failure may have struck mid-step, and the remotes' own step must not nest in it
            BuildOutput.abandonStep();
            try {
                remotes.finish(BuildOutput.bound());
            } catch (Error finishing) {
                // The failure being reported is the first one
                e.addSuppressed(finishing);
            }
            throw e;
        }
        try {
            remotes.finish(BuildOutput.bound());
        } catch (RuntimeException | Error e) {
            if (started != null) started.rest().awaitAfter(e);
            throw e;
        }
        if (started == null) return new Created(null, HostIntegration.Pending.NONE);
        // Once it is up and reachable over SSH, and after the branch's last step that can fail, so
        // a failed branch's cleanup never races them: the host halves of its tools (#1720), from
        // the read before the start, which holds the branch's build and stamps. Beside the shell
        // that follows (#3376): nothing the person waits for needs them. Here as well as in
        // readyForUse: a branch opens its shell without it, and an orchestrator's create
        // (isx branch --format=json) would not reach it until a later start
        // The end of the start goes with them (#3750): the SSH entry, which they read, and the boot's record
        var rest = started.rest();
        return new Created(started.runtime(), HostIntegration.startedInBackground(hostIntegrations, incus, name,
                started.runtime().instance(), rest::finish));
    }

    /** A branch that is up, and what of its start is still under way. */
    private record Started(RuntimeSetup.RuntimeConfig runtime, RestOfStart rest) {}

    /**
     * What a start leaves running that no shell waits for (#3750): the writes of its SSH entry, and
     * the record of its boot, which holds the instance's secret lock until it is made, so another
     * isx that waits for the branch finds it recorded.
     */
    private static final class RestOfStart {
        private RuntimeSetup.SshHostEntry sshEntry = RuntimeSetup.SshHostEntry.NONE;
        private Thread bootRecord;

        /** Record the boot on a thread of its own, which lets go of {@code secretLock} once done. */
        void recordBoot(IncusClient incus, InstanceName name, MachineType machineType, String proofGeneration,
                        InstanceLifecycle.SecretLock secretLock) {
            // Not a VM's, which is never stamped
            if (machineType == MachineType.VM) {
                secretLock.close();
                return;
            }
            var handedOver = secretLock.handOver();
            bootRecord = Thread.ofVirtual().name("isx-boot-record").start(() -> {
                try (handedOver) {
                    InstanceLifecycle.recordSecretBoot(handedOver, incus, name.value(), machineType, proofGeneration);
                }
            });
        }

        /** Wait for both, and report on {@code out} how to connect. */
        void finish(Output out) {
            sshEntry.finish(out);
            awaitBootRecord();
        }

        /**
         * Wait for both, for a branch that failed with {@code failure}: the SSH entry is written
         * before the cleanup removes it, and not offered. What the wait throws is added to
         * {@code failure}, the one to report.
         */
        void awaitAfter(Throwable failure) {
            try {
                sshEntry.await();
            } catch (RuntimeException | Error waiting) {
                failure.addSuppressed(waiting);
            } finally {
                awaitBootRecord();
            }
        }

        private void awaitBootRecord() {
            if (bootRecord == null) return;
            boolean interrupted = false;
            while (true) {
                try {
                    bootRecord.join();
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /** The configured branch's start, unless the request says otherwise. */
    private static Started startConfigured(IncusClient incus, Preflight preflight,
                                                              InstanceSecret.Delivery secret,
                                                              List<ProofToken.Placeholder> placeholders,
                                                              MachineType machineType, JqValue configured,
                                                              InstanceLifecycle.SecretLock secretLock) {
        var req = preflight.request();
        var name = InstanceName.of(req.name());
        var networkMode = req.networkMode();
        // Its KVM and inbox came in configureBranch's write, before the --no-start return: the
        // inbox is plain device config, so it is there however the instance is later started (#852).
        if (!req.start()) return null;

        // Reuse the post-configureBranch snapshot so no redundant GET runs before start.
        // Preflight probes the subnet only for a networked branch; an airgap one probes here, as before
        var prefetched = req.networkMode() == NetworkMode.AIRGAP
                ? RuntimeSetup.prefetchAndStart(incus, name, machineType, configured)
                : RuntimeSetup.prefetchAndStart(incus, name, machineType, preflight.subnetDiagnostic(), configured);

        JqValue started = null;
        if (machineType == MachineType.VM) {
            BuildOutput.stepStart("Waiting for VM agent");
            HostSideStart.retryOnce(incus, name, BuildOutput.bound(), () -> {
                incus.waitForReady(name.value(), MachineType.VM);
                return null;
            });
            BuildOutput.stepDone();
            started = InstanceNetwork.pushDeferredVmFiles(incus, name, networkMode, preflight.bridgeOf(incus));
        }

        // The grant is the request's own: a copy never carries its source's (configureBranch)
        var rest = new RestOfStart();
        try {
            startedAndReady(incus, preflight, prefetched, started, secret, placeholders, machineType, secretLock, rest);
        } catch (RuntimeException | Error e) {
            rest.awaitAfter(e);
            throw e;
        }
        return new Started(prefetched, rest);
    }

    /**
     * The started branch's setup, and its CA, nameserver and identities, while its SSH entry is
     * written ({@link RuntimeSetup#configureSshHostEntry}) and its boot recorded beside them, both
     * handed out in {@code rest} as soon as they start, so the caller finishes them however this ends.
     */
    private static void startedAndReady(IncusClient incus, Preflight preflight, RuntimeSetup.RuntimeConfig prefetched,
                                        JqValue started, InstanceSecret.Delivery secret,
                                        List<ProofToken.Placeholder> placeholders, MachineType machineType,
                                        InstanceLifecycle.SecretLock secretLock, RestOfStart rest) {
        var req = preflight.request();
        var name = InstanceName.of(req.name());
        var networkMode = req.networkMode();
        var generation = InstanceLifecycle.withCurrentProofs(secretLock, incus, name.value(), secret, current -> {
            rest.sshEntry = RuntimeSetup.setupRuntime(incus, name, networkMode, prefetched, current,
                    Metadata.isMcpCaller(req.extraConfig()),
                    Metadata.isWorkshopSession(req.extraConfig().get(Metadata.WORKSHOP_SESSION)), placeholders, BuildOutput.bound());
            return current.proofGeneration();
        });
        // Or the first shell would take this boot for one isx did not start. Outside the proof lock:
        // the record names the generation, so one a reset replaced meanwhile matches nothing
        rest.recordBoot(incus, name, machineType, generation, secretLock);
        // The configuration as written before the start, or a VM's read after it: nothing since has
        // written the CA fingerprint or the gateway
        var booted = started != null ? started : prefetched.instance();

        if (networkMode != NetworkMode.AIRGAP) {
            CertificateAuthority.fixContainerCaIfNeeded(incus, name.value(), booted, trustSet(preflight),
                    warning -> BuildOutput.warn(lines(warning)));
            // setupRuntime's script already wrote the nameserver when the branch recorded its gateway
            if (RuntimeSetup.resolvConfFix(prefetched.staticGateway()) == null) {
                ProxyConfig.fixResolvConfIfNeeded(incus, name.value(), booted);
            }
            // The template baked its own account's identity; a branch pinned to a different one
            // must not commit under it. Re-derived here rather than only on the next
            // InstancePrep, so an instance used via incus exec, SSH or an IDE is right too.
            // Needs the CA and resolv.conf above -- re-deriving goes through the proxy. From the
            // read before the start: nothing since has written a pin or a stamp.
            InstanceLifecycle.reconcileAccountIdentities(incus, name, prefetched.instance(), preflight.settings(),
                    null, BuildOutput.bound());
        }
    }

    /**
     * The credentials a branch would be missing, or why its account selection is refused, as a
     * message; {@code ""} when neither. The check {@link #preflight} makes, from an
     * {@link #inheritedAccounts} the caller already read -- for the TUI's branch dialog, which
     * must not wait on Incus from its event thread, to report before it hands the terminal back.
     * Not the auth-mode compatibility check, which needs the source's live state; preflight
     * still makes that one.
     *
     * @param config the config.yaml the caller read, which the TUI reads off its event thread too
     * @param accountOverrides {@code <ns>=<account>} selections, as {@code --account} takes them
     */
    public static String credentialProblem(SpawnConfig config, Inherited inherited, List<String> accountOverrides,
                                           Map<String, ImageDef> defs, ToolDefLoader loader) {
        try {
            var selection = selection(inherited, AccountSelection.parse(accountOverrides));
            var served = ToolProxyResolver.proxyToolSetups(config, loader);
            AccountSelection.validate(config, selection, AccountSelection.byNamespace(served));
            return missingCredentials(config, inherited, selection, defs, loader.allToolSetups(), served);
        } catch (AccountSelection.InvalidSelectionException
                 | AccountResolver.UnknownAccountException e) {
            return e.getMessage();
        }
    }

    /**
     * Checked against the template the branch inherits from -- for a branch of a branch, the leaf
     * template recorded on the source -- and the selection it will actually be stamped with.
     */
    private static String missingCredentials(SpawnConfig config, Inherited inherited,
                                             Map<String, String> selection, Map<String, ImageDef> defs,
                                             Map<String, ToolSetup> allTools, Map<String, ToolSetup> served) {
        var definitions = builtFrom(inherited, defs);
        var template = definitions.get(inherited.template());
        if (template == null) return "";
        return CredentialCheck.check(config, template, definitions, selection, allTools, served);
    }

    /**
     * Says what a tool of the branch cannot do with an account it is given, though nothing
     * refuses it (#3211): Copilot CLI on a GitHub account holding a classic token.
     */
    private static void warnOfAccounts(AccountWarnings said, SpawnConfig config, ResolvedAccounts accounts,
                                       Map<String, ImageDef> defs, ToolDefLoader loader) {
        var inherited = accounts.inherited();
        // The selection the branch is stamped with: --account on top of what it inherits
        var branch = new Inherited(inherited.template(), accounts.accounts(), accounts.origins(), inherited.builtFrom());
        said.sayOfInstance(() -> accountWarnings(config, branch, defs, loader.allToolSetups()), BuildOutput.bound());
    }

    /**
     * What the tools of the template {@code inherited} names, as it was built, say of the
     * accounts {@code inherited} selects ({@link CredentialCheck#warnings}); empty when nothing.
     */
    public static List<ToolSetup.CredentialWarning> accountWarnings(SpawnConfig config, Inherited inherited,
                                                                    Map<String, ImageDef> defs,
                                                                    Map<String, ToolSetup> allTools) {
        var definitions = builtFrom(inherited, defs);
        var template = definitions.get(inherited.template());
        if (template == null) return List.of();
        return CredentialCheck.warnings(config, template, definitions, inherited.accounts(), allTools);
    }

    /**
     * Asks {@code missingAccounts} for what the branch lacks, last in {@link #preflight} so nothing
     * else refuses the branch after a secret was typed for it, and refuses for what is still missing.
     * Returns the reloaded config and what the proxy serves under it when setup ran, or
     * {@code config} and {@code served} unchanged otherwise.
     */
    private static AfterAsking requireAccountsAfterAsking(MissingAccounts missingAccounts, AccountWarnings said, SpawnConfig config,
                                                  Map<String, ToolSetup> served, ResolvedAccounts accounts,
                                                  Map<String, ImageDef> defs, ToolDefLoader loader) {
        if (askForMissing(missingAccounts, said, config, accounts, defs, loader.allToolSetups(), served)) {
            // What was just set up is in config.yaml, and so in what the proxy serves
            config = SpawnConfig.load();
            served = ToolProxyResolver.proxyToolSetups(config, loader);
        }
        var credError = missingCredentials(config, accounts.inherited(), accounts.accounts(), defs,
                loader.allToolSetups(), served);
        if (!credError.isEmpty()) throw new BranchException(credError);
        return new AfterAsking(config, served);
    }

    /** The config and the tools the proxy serves under it, once the missing accounts were asked for. */
    private record AfterAsking(SpawnConfig config, Map<String, ToolSetup> served) {}

    /** Asks {@code missingAccounts} for what the branch lacks: whether it set anything up. */
    private static boolean askForMissing(MissingAccounts missingAccounts, AccountWarnings said, SpawnConfig config,
                                         ResolvedAccounts accounts, Map<String, ImageDef> defs,
                                         Map<String, ToolSetup> allTools, Map<String, ToolSetup> served) {
        var inherited = accounts.inherited();
        var definitions = builtFrom(inherited, defs);
        var template = definitions.get(inherited.template());
        if (template == null) return false;
        var missing = CredentialCheck.missing(config, template, definitions, accounts.accounts(), allTools, served);
        // A gap no step fixes refuses the branch whatever else is set up, so nothing is asked (#2525)
        if (missing.isEmpty() || missing.stream().anyMatch(m -> CredentialCheck.stepTool(m, allTools) == null)) return false;
        return missingAccounts.ask(inherited.template(), missing, said);
    }

    /**
     * The definitions a branch of {@code inherited}'s source is checked against: what the source
     * was built from, where it recorded that, since the template's YAML may have changed since and
     * the branch gets what was built.
     */
    private static Map<String, ImageDef> builtFrom(Inherited inherited, Map<String, ImageDef> defs) {
        return inherited.builtFrom().containsKey(inherited.template()) ? inherited.builtFrom() : defs;
    }

    /** The selection a branch is stamped with: what it inherits, with {@code overrides} on top. */
    private static Map<String, String> selection(Inherited inherited, Map<String, String> overrides) {
        var selection = new java.util.LinkedHashMap<>(inherited.accounts());
        selection.putAll(overrides);
        return selection;
    }

    /**
     * The branch's account selection: what it {@linkplain #inheritedAccounts inherits}, with any
     * {@code --account} override applied on top, validated and checked against what the source
     * was built for.
     */
    private static ResolvedAccounts resolveAccountSelection(IncusClient incus, String source,
                                                            JqValue sourceInstance,
                                                            List<String> accountOverrides,
                                                            Map<String, ImageDef> defs, SpawnConfig config,
                                                            Map<String, ToolSetup> setups) {
        var inherited = inheritedAccounts(sourceInstance, source, defs);
        var overrides = AccountSelection.parse(accountOverrides);
        var selection = selection(inherited, overrides);
        var origins = new java.util.LinkedHashMap<>(inherited.origins());
        overrides.keySet().forEach(ns -> origins.put(ns, AccountOrigin.EXPLICIT));

        AccountSelection.validate(config, selection, setups);

        // A branch is a CoW copy of an already-built template, so its environment is already
        // baked -- an --account that crosses auth modes is exactly as unhonourable here as it
        // is in 'isx account set', and must be refused the same way. Checked against the
        // source, whose env class the copy inherits.
        var reason = dev.incusspawn.config.Jjq.isMissing(sourceInstance)
                ? AccountSelection.incompatibilityReason(config, incus, source, selection, setups)
                : AccountSelection.incompatibilityReason(config, source, sourceInstance, selection, setups);
        if (!reason.isEmpty()) throw new AccountSelection.InvalidSelectionException(reason);

        return new ResolvedAccounts(inherited, selection, origins);
    }

    /**
     * What a branch of {@code source} inherits before any {@code --account}: the template it was
     * built from, and the pins -- with who chose each -- that the branch would be stamped with.
     * A namespace absent from {@code accounts} is not pinned and follows the global default.
     *
     * @param template  the leaf template the source was built from, or the source itself
     * @param builtFrom the definitions the source was built from, as its build recorded them
     *                  ({@link BuildSource#getDefinitions}); empty when it recorded none
     */
    public record Inherited(String template, Map<String, String> accounts,
                            Map<String, AccountOrigin> origins, Map<String, ImageDef> builtFrom) {
        public Inherited(String template, Map<String, String> accounts, Map<String, AccountOrigin> origins) {
            this(template, accounts, origins, Map.of());
        }
    }

    /**
     * The branch's inherited selection, lowest precedence first, each layer overwriting the last:
     * the template chain's {@code accounts:}, then the source instance's own pins. The source's
     * pins win because a source re-pointed with 'isx account set' shows that choice to the user,
     * and the CoW copy carries it across regardless -- resolving the template here would silently
     * stamp over it.
     *
     * <p>Resolved against the template the instance is branched from, which for a branch of a
     * branch is the leaf template recorded in {@link Metadata#PROFILE} -- the same rule
     * {@code InstancePrep} uses to find the chain. Shared by {@code isx branch} and the TUI's
     * branch dialog, which offers exactly this as the choice that changes nothing.
     */
    public static Inherited inheritedAccounts(IncusClient incus, String source, Map<String, ImageDef> defs) {
        // One read for the profile, the pins, their origins and the build record.
        return inheritedAccounts(incus.instanceMetadata(source), source, defs);
    }

    /** {@link #inheritedAccounts(IncusClient, String, Map)} from a source already read with {@link IncusClient#instanceMetadata}. */
    public static Inherited inheritedAccounts(JqValue instance, String source, Map<String, ImageDef> defs) {
        if (!instance.isObject()) { // Incus answers a missing instance with "metadata": null
            throw new IncusException("Failed to read instance " + source);
        }
        var config = instance.path("config");
        var profile = config.path(Metadata.PROFILE).asText("");
        var templateName = !profile.isEmpty() ? profile : source;

        var selection = AccountSelection.resolve(defs.get(templateName), defs, Map.of());
        var origins = new java.util.LinkedHashMap<String, AccountOrigin>();
        selection.keySet().forEach(ns -> origins.put(ns, AccountOrigin.template(templateName)));

        var sourcePins = AccountSelection.fromConfig(config);
        var sourceOrigins = AccountSelection.originsFromConfig(config);
        sourcePins.forEach((ns, account) -> {
            // A pin the source recorded no origin for, but which is what the template chooses,
            // is the template's: that is how every pre-origin template build stamped it.
            var origin = sourceOrigins.getOrDefault(ns, AccountOrigin.UNKNOWN);
            if (origin.kind() == AccountOrigin.Kind.UNKNOWN && account.equals(selection.get(ns))) {
                origin = AccountOrigin.template(templateName);
            }
            selection.put(ns, account);
            origins.put(ns, origin.copiedOnto(source));
        });
        var built = BuildSource.fromJson(config.path(Metadata.BUILD_SOURCE).asText(""));
        return new Inherited(templateName, selection, origins,
                built == null ? Map.of() : built.getDefinitions());
    }

    /** Report the account pins {@code configureBranch} stamped, and tell the proxy preflight {@code reached}. */
    private static void announceAccountSelection(Map<String, String> selection, ProxyHealthCheck.Reached reached) {
        if (!selection.isEmpty()) {
            BuildOutput.step(format("Credential accounts: %s.", line(AccountSelection.describe(selection))));
        }
        // Signalled even when this branch pins nothing. Static IPs are handed out lowest-free,
        // so a new instance frequently reuses a destroyed one's address; without this the proxy
        // would still map that address to the old instance and hand its account to this one.
        // Cheap (SIGUSR1 re-reads the instance list only) and happens before the guest boots,
        // so the first request from inside already sees the right answer.
        ProxyService.signalAccountRefresh(reached);
    }

    /** The trust set preflight read, or one read now for a preflight that has none. */
    private static CertificateAuthority.TrustAnchors trustSet(Preflight preflight) {
        var read = preflight.caTrust() != null ? preflight.caTrust().anchors() : null;
        if (read != null) return read;
        return preflight.settings() != null ? CertificateAuthority.collectTrustAnchors(preflight.settings())
                : CertificateAuthority.collectTrustAnchors();
    }

    private static void checkCaMismatch(IncusClient incus, JqValue sourceInstance, InstanceName source,
                                        CertificateAuthority.CaTrust trust) {
        // A source read that failed must not read as a trusted CA: ask Incus again, which throws
        boolean missing = dev.incusspawn.config.Jjq.isMissing(sourceInstance);
        var config = missing ? null : sourceInstance.path("config");
        var status = trust.classify(missing ? incus.configGet(source.value(), Metadata.CA_FINGERPRINT)
                : config.path(Metadata.CA_FINGERPRINT).asText(""));
        if (status != CaStatus.FOREIGN && status != CaStatus.REPAIRABLE) return;
        var profile = missing ? incus.configGet(source.value(), Metadata.PROFILE) : config.path(Metadata.PROFILE).asText("");

        // REPAIRABLE is let through, FOREIGN is not — and the difference is provenance, not
        // repairability: InstancePrep pushes the current CA into the instance on first use
        // either way. But a CA this host never issued usually means a deleted config dir or
        // a ~/.config copied from another machine, which is worth stopping for.
        if (status == CaStatus.REPAIRABLE) {
            // A warning, which the TUI keeps in its log of the branch, not a note it drops (#1690)
            BuildOutput.warn(format("'%s' still carries the pre-upgrade MITM CA certificate.", source),
                    profile.isEmpty() ? literal("The new one is installed into the instance on first use.")
                            : format("The new one is installed into the instance on first use."
                                    + " Rebuild when convenient: isx build %s", line(profile)));
            return;
        }

        if (!profile.isEmpty()) {
            BuildOutput.warnBanner(literal("CA certificate mismatch"),
                    format("Template '%s' was built with a different CA certificate.", source),
                    literal("TLS connections through the proxy will fail in branches."),
                    format("Rebuild the template to fix: %s",
                            TerminalText.styled(BuildOutput.BOLD, format("isx build %s", line(profile)))));
        } else {
            BuildOutput.warnBanner(literal("CA certificate mismatch"),
                    format("Template '%s' was built with a different CA certificate.", source),
                    literal("TLS connections through the proxy will fail in branches."));
        }
        throw new BranchException("template '" + source + "' was built with a different CA "
                + "certificate" + (profile.isEmpty() ? "." : "; rebuild it: isx build " + profile), true);
    }
}
