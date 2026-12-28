package dev.incusspawn.lifecycle;

import dev.incusspawn.incus.GuestExec;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import dev.incusspawn.Environment;
import dev.incusspawn.Platform;
import dev.incusspawn.config.AccountSelection;
import dev.incusspawn.config.HostResourceSetup;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.git.AutoRemoteService;
import dev.incusspawn.incus.BridgeAddress;
import dev.incusspawn.incus.BridgeRead;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.ExecOutputTooLargeException;
import dev.incusspawn.incus.ExecTimeLimitException;
import dev.incusspawn.incus.HostShare;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.InstanceUpdate;
import dev.incusspawn.incus.ResourceLimits;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.proxy.CertificateAuthority;
import dev.incusspawn.proxy.InstanceSecret;
import dev.incusspawn.proxy.CredentialProof;
import dev.incusspawn.proxy.ProofToken;
import dev.incusspawn.proxy.ProxyService;
import dev.incusspawn.ssh.SshKeyManager;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.HostLock;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.Subprocess;
import dev.incusspawn.util.TerminalText;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.regex.Pattern;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;
import static dev.incusspawn.util.TerminalText.literal;
import static dev.incusspawn.util.TerminalText.number;

/**
 * Shared helpers for instance/template creation lifecycle.
 * Eliminates duplication between BranchCommand and the TUI.
 */
public final class InstanceLifecycle {
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");
    private static final Pattern PROOFS_SUFFIX = Pattern.compile(" proofs-v[0-9]+:");

    private InstanceLifecycle() {}

    /**
     * What {@link #configureBranch} sets on a fresh copy before it starts.
     *
     * @param cpu      {@code limits.cpu}; null or empty leaves the CPU count unlimited
     * @param parent   the instance or template the branch was copied from
     * @param accounts credential account pins to stamp, which clear any the copy carried that
     *                 they do not name; empty leaves the copied pins as they are
     * @param accountOrigins who chose each of {@code accounts}, recorded beside the pin
     * @param kvm      whether KVM passthrough is configured, in the same write ({@code devices});
     *                 if not, KVM devices and metadata inherited from the source are dropped
     * @param extraConfig further {@code config} keys the caller stamps on its branch, in the
     *                 same write; applied last
     * @param startsNow whether the caller starts the branch and pushes a VM's {@code .network}
     *                 file itself; if not, a VM is marked to get it from {@link #ensureReady}
     * @param devices  the devices the branch is given in the same write
     */
    public record BranchSettings(String cpu, String memory, String disk, NetworkMode networkMode,
                                 String parent, Map<String, String> accounts,
                                 Map<String, dev.incusspawn.config.AccountOrigin> accountOrigins,
                                 boolean kvm, Map<String, String> extraConfig, boolean startsNow,
                                 BranchDevices devices) {
        public BranchSettings {
            accountOrigins = accountOrigins == null ? Map.of() : Map.copyOf(accountOrigins);
            extraConfig = extraConfig == null ? Map.of() : Map.copyOf(extraConfig);
            devices = devices == null ? BranchDevices.NONE : devices;
        }

        public BranchSettings(String cpu, String memory, String disk, NetworkMode networkMode,
                              String parent, Map<String, String> accounts,
                              Map<String, dev.incusspawn.config.AccountOrigin> accountOrigins,
                              boolean kvm, Map<String, String> extraConfig, boolean startsNow) {
            this(cpu, memory, disk, networkMode, parent, accounts, accountOrigins, kvm, extraConfig, startsNow, null);
        }

        public BranchSettings(String cpu, String memory, String disk, NetworkMode networkMode,
                              String parent, Map<String, String> accounts, boolean kvm) {
            this(cpu, memory, disk, networkMode, parent, accounts, Map.of(), kvm, Map.of(), true);
        }
    }

    /**
     * Configure a freshly copied branch before its first start, in one write to Incus.
     *
     * <p>Resource limits, the network mode, the static IP and its spoofing protection, the
     * branch metadata, the account pins and the removal of inherited KVM passthrough used to be
     * nine writes. Each costs Incus a rewrite of the instance's backup file, which is what made
     * them add up to ~110 ms of the time before start (#804). They are collected into one
     * {@link InstanceUpdate} against a single read of the instance instead: one PATCH, or one PUT
     * when an inherited KVM or inbox device has to go.
     *
     * <p>Airgap masks every NIC with {@code type: none} in that same write, which is the only way
     * to take a profile's NIC away from one instance (#813). Branching with network from an
     * airgapped instance overwrites those masks with the profile's NICs, in the same write too.
     *
     * <p>When another process changes the instance between the read and a write that removes a
     * device, the instance is read and the update built again ({@link IncusClient#retryWhileChanged}).
     */
    public static void configureBranch(IncusClient incus, InstanceName name, BranchSettings settings) {
        configureBranch(incus, name, settings, BridgeRead.of(incus));
    }

    /**
     * {@link #configureBranch(IncusClient, InstanceName, BranchSettings)} with the branch's one read of
     * the bridge, which its preflight has usually made already for the proxy's health check.
     *
     * @return the instance as its one read found it, with every config change of the write laid
     *         over its {@code config}, so the start and the host checkouts' git remotes need no
     *         read of their own. Device changes are not laid over: {@code devices} and
     *         {@code expanded_devices} do not show what the write changed
     */
    public static JqValue configureBranch(IncusClient incus, InstanceName name, BranchSettings settings, BridgeRead bridgeRead) {
        var mode = settings.networkMode();
        if (mode == NetworkMode.AIRGAP) BuildOutput.step("Enabling network airgap.");
        if (mode == NetworkMode.PROXY_ONLY) BuildOutput.step("Configuring proxy-only network.");
        // One read gives the gateway, the subnet to allocate from and the prefix to push; none of
        // it depends on the instance, so a retry does not read it again
        var bridge = mode == NetworkMode.AIRGAP ? null : bridgeRead.require();
        var configured = new JqValue[1];
        // Planned again from each read a retry makes, so only the last plan is reported
        var after = new java.util.ArrayList<Runnable>();
        IncusClient.retryWhileChanged(() -> {
            after.clear();
            configured[0] = configureBranchOnce(incus, name, settings, bridge, after);
        });
        after.forEach(Runnable::run);
        return configured[0];
    }

    /**
     * The {@code limits.memory.swap} a branch given {@code memory} gets: the host's RAM for a
     * container with a memory limit, null for a VM, whose RAM size has no swap (#3372), null where
     * {@link ResourceLimits#containerSwapLimit()} gives none, as on macOS, and null on an Incus
     * that takes no size for the key ({@link ResourceLimits#SWAP_BYTES_EXTENSION}).
     */
    private static String swapFor(IncusClient incus, JqValue instance, String memory) {
        if (memory == null || memory.isBlank() || IncusClient.machineType(instance) == MachineType.VM) return null;
        var swap = ResourceLimits.containerSwapLimit();
        return swap != null && incus.takesSwapSize() ? swap : null;
    }

    private static JqValue configureBranchOnce(IncusClient incus, InstanceName name, BranchSettings settings,
                                               BridgeAddress bridge, List<Runnable> after) {
        var mode = settings.networkMode();
        var read = incus.readInstance(name.value());
        var instance = read.metadata();
        if (instance.isMissingNode()) throw new IncusException("Failed to read instance " + name);
        var update = new InstanceUpdate();
        if (mode != NetworkMode.AIRGAP && NetworkMode.isAirgapped(instance)) {
            instance = InstanceNetwork.unmaskNics(incus, instance, update);
            // Written as it will then expand, still conditional on the read
            read = new IncusClient.InstanceRead(instance, read.etag());
        }

        var cpu = settings.cpu();
        update.config("limits.cpu", cpu != null && !cpu.isEmpty() ? cpu : null);
        update.config("limits.memory", settings.memory());
        // Null clears a swap size copied from a forked source, as an unset CPU limit clears its
        update.config(ResourceLimits.SWAP_KEY, swapFor(incus, instance, settings.memory()));
        update.device("root", "size", settings.disk());

        String nicDevice = null;
        // Full internet is the absence of a mode, not whatever the source was copied with
        update.config(Metadata.NETWORK_MODE, mode == NetworkMode.FULL ? null : mode.name());
        if (mode == NetworkMode.AIRGAP) {
            InstanceNetwork.maskNics(incus, instance, update);
            // No address: the copy request already removed its source's (IncusClient.copy), and an
            // airgapped instance must not keep one the proxy could take for another's.
            update.unset(Metadata.STATIC_IP);
            update.unset(Metadata.STATIC_GATEWAY);
        } else {
            update.unset(Metadata.AIRGAP_MASKED);
            var nic = IncusClient.nic(instance, BridgeAddress.BRIDGE);
            if (nic == null) {
                throw new IncusException("No NIC device for " + BridgeAddress.BRIDGE + " found on " + name);
            }
            nicDevice = nic.name();
            // The address itself is allocated in InstanceNetwork.claimAndWrite, under the allocation lock
            update.device(nicDevice, "security.ipv4_filtering", "true");
            // Proxy-only is the host's ACL on this NIC, which BranchFlow.preflight has written. A
            // branch with full network of a proxy-only instance drops it.
            if (mode == NetworkMode.PROXY_ONLY) {
                ProxyOnlyAcl.requireOneNic("'" + name + "' is proxy-only, but it", instance,
                        "Remove the device from its source or profile, or use full network or --airgap.");
                ProxyOnlyAcl.NIC_KEYS.forEach((key, value) -> update.device(nic.name(), key, value));
            } else if (ProxyOnlyAcl.anyKey(nic.config())) {
                ProxyOnlyAcl.NIC_KEYS.keySet().forEach(key -> update.device(nic.name(), key, null));
            }
            update.config(Metadata.STATIC_GATEWAY, bridge.gateway());
            // A VM takes its .network file only while running: one not started now owes it to
            // its next start through ensureReady, or it stays on DHCP for good (#1004)
            if (!settings.startsNow() && IncusClient.machineType(instance) == MachineType.VM) {
                update.config(Metadata.NETWORK_PUSH_PENDING, "true");
            }
        }
        update.config(Metadata.PROXY_GATEWAY,
                mode == NetworkMode.PROXY_ONLY ? bridge.gateway() : null);

        update.config(Metadata.TYPE, Metadata.TYPE_CLONE);
        update.config(Metadata.PARENT, settings.parent());
        update.config(Metadata.CREATED, Metadata.now());
        if (!settings.accounts().isEmpty()) {
            update.config(AccountSelection.stampUpdates(settings.accounts(), settings.accountOrigins(),
                    AccountSelection.fromConfig(instance.path("config"))));
        }
        if (!settings.kvm()) KvmPassthrough.removeKvm(instance, update);
        after.addAll(settings.devices().plan(name, instance, settings.kvm(), update));
        // A copy carries its source's ownership stamps, isx mcp's and an external owner's. A branch of an agent's instance
        // (say, one it handed over with keep_instance) belongs to whoever made the branch, and
        // must not be mistaken for the dead session's orphan and reaped.
        var branchConfig = instance.path("config");
        if (branchConfig instanceof io.hyperfoil.tools.jjq.value.JqObject branchObject) {
            branchObject.forEach((key, value) -> {
                if (Metadata.isOwnershipKey(key) && !settings.extraConfig().containsKey(key)) update.unset(key);
            });
        }
        update.config(settings.extraConfig());
        if (IncusClient.machineType(instance) == MachineType.VM) {
            // Templates built before free page reporting existed don't carry it to their copies
            if (instance.path("config").path(RAW_QEMU_CONF).asText("").isBlank()) {
                update.config(RAW_QEMU_CONF, FREE_PAGE_REPORTING_CONF);
            }
            // Nor do templates built before Secure Boot was turned off (#1238)
            update.config(SECURE_BOOT, "false");
        }

        if (nicDevice == null) incus.update(name.value(), read, update);
        else InstanceNetwork.claimAndWrite(incus, name, read, update, nicDevice, bridge, Set.of(), true);
        return withConfigChanges(instance, update.config());
    }

    /**
     * Off for every VM (#1238, decided by Sanne). Its firmware, {@code OVMF_CODE.secboot.fd},
     * needs SMM, which costs per vCPU on every boot -- 20 s at 8 vCPUs under nested KVM, where
     * isx VMs often run -- and it guards the guest's boot chain against a guest root that an isx
     * box hands its agent anyway. The isolation isx stands for is the VM boundary and the proxy,
     * which this does not touch.
     */
    static final String SECURE_BOOT = "security.secureboot";

    /** Turn Secure Boot off for a VM about to start, keeping the rest of its config; see {@link #SECURE_BOOT}. */
    public static void disableSecureBoot(IncusClient incus, String name) {
        incus.configSet(name, SECURE_BOOT, "false");
    }

    /**
     * What every VM template build sets before its first start, in one write: the default memory
     * size, free page reporting unless someone else's {@code raw.qemu.conf} is there,
     * Secure Boot off ({@link #SECURE_BOOT}) and the root disk on virtio-blk ({@link #ROOT_BUS}).
     * A build copied from a parent gets it too, since a parent built by an older isx carries
     * none of it. Branches copy the template's devices, so they boot the same way.
     */
    public static void prepareVmBuild(IncusClient incus, String name) {
        prepareVmBuild(incus, name, ResourceLimits.defaultVmMemoryLimit());
    }

    /** {@link #prepareVmBuild(IncusClient, String)} with {@code memory} for its size, which the build's tools may raise (#2355). */
    public static void prepareVmBuild(IncusClient incus, String name, String memory) {
        var read = incus.readInstance(name);
        var instance = read.metadata();
        if (instance.isMissingNode()) throw new IncusException("Failed to read instance " + name);
        var update = new InstanceUpdate();
        update.config("limits.memory", memory);
        if (instance.path("config").path(RAW_QEMU_CONF).asText("").isBlank()) {
            update.config(RAW_QEMU_CONF, FREE_PAGE_REPORTING_CONF);
        }
        update.config(SECURE_BOOT, "false");
        update.device("root", ROOT_BUS, "virtio-blk");
        incus.update(name, read, update);
    }

    /**
     * The root disk's bus. Incus defaults to virtio-scsi, which the base VM image's own kernel
     * does not have: it boots with no initrd and no modules, and mounts its root from virtio-blk
     * (#1255). The stock Fedora kernel builds virtio-blk in as well, so an image built from it
     * boots either way. virtio-blk is also the cheaper path per I/O: about 18 us less per request
     * at queue depth 1 than virtio-scsi, whose SCSI layer it skips in the guest and in QEMU (#810).
     */
    static final String ROOT_BUS = "io.bus";

    static final String RAW_QEMU_CONF = "raw.qemu.conf";

    /**
     * Virtio-balloon free page reporting, so memory the guest frees goes back to the host.
     * Without it QEMU keeps every page the guest ever touched until the VM stops, and a VM's page
     * cache grows until it has touched all of {@code limits.memory}. Incus merges this into its own
     * balloon device section. A {@code raw.qemu.conf} set by someone else is left alone: merging
     * into another author's QEMU config is not worth the risk of a VM that no longer starts.
     */
    static final String FREE_PAGE_REPORTING_CONF =
            "[device \"qemu_balloon\"]\nfree-page-reporting = \"on\"\n";

    /**
     * Re-derive anything the build baked from a credential account the instance is no longer
     * pinned to -- today, the git identity after {@code isx branch --account github=other} or
     * {@code isx account set}, or after the account's token is replaced with another user's.
     *
     * <p>Runs after start, because re-deriving means asking the API through the proxy, which is
     * also what makes it correct: the proxy already knows which account this instance uses, so
     * the tool needs no argument beyond the account name.
     *
     * <p>Called from {@code BranchCommand} so a freshly branched instance is right from its
     * first commit, and again from {@code InstancePrep.readyForUse} (the shell of {@code isx
     * shell}, {@code isx run} and the TUI) so one branched {@code --no-start}, or re-pointed
     * later, is reconciled on its next use. Both are needed: only the second can
     * catch a swap on an existing instance, and only the first stops an instance being wrong
     * for as long as nobody happens to run {@code isx shell}.
     *
     * <p>Only namespaces whose tool can re-derive appear here; the ones that cannot were
     * refused at selection time, so there is nothing to reconcile.
     *
     * <p>An instance from a template an older isx built carries no
     * {@link Metadata#ACCOUNT_IDENTITY_VERIFIED}: its stamp came from config.yaml and may claim
     * an identity its {@code .gitconfig} never got. Its first reconcile with an account
     * configured asks the guest once, re-derives what is missing and sets the marker -- one
     * exec and one write for such an instance, none for one whose template this isx built.
     *
     * <p>It reports through the caller's output, never the terminal: the TUI's, where a line
     * printed from a background thread would be drawn over and lost, or a branch's, which the
     * TUI keeps in its warning log (#1646).
     */
    public static List<String> reconcileAccountIdentities(IncusClient incus, InstanceName name,
                                                          Output out) {
        return reconcileAccountIdentities(incus, name, null, SpawnConfig.load(), null, out);
    }

    /**
     * As above, from the instance as the caller already read it -- the shell path's, which would
     * otherwise read it again -- and config.yaml as it read that. The instance's account pins,
     * stamps and network mode are all this looks at.
     */
    public static List<String> reconcileAccountIdentities(IncusClient incus, InstanceName name, JqValue instance,
                                                          SpawnConfig config, Output out) {
        return reconcileAccountIdentities(incus, name, instance, config, null, out);
    }

    static List<String> reconcileAccountIdentities(IncusClient incus, InstanceName name, SpawnConfig config,
                                                   Map<String, dev.incusspawn.tool.ToolSetup> knownSetups,
                                                   Output out) {
        return reconcileAccountIdentities(incus, name, null, config, knownSetups, out);
    }

    /**
     * @param instance    the instance as the caller read it, or {@code null} to read it
     * @param knownSetups the credential namespaces' tools, when the caller has them -- the TUI
     *                    passes its own so the tool definitions are not re-read from disk;
     *                    {@code null} decides against the built-in ones that can re-derive
     * @return what a person has to restart inside the instance for a re-derived identity to reach
     *         a program already running there ({@link dev.incusspawn.tool.ToolSetup#rebakeForAccount}),
     *         empty when nothing does
     */
    static List<String> reconcileAccountIdentities(IncusClient incus, InstanceName name, JqValue instance, SpawnConfig config,
                                                   Map<String, dev.incusspawn.tool.ToolSetup> knownSetups,
                                                   Output out) {
        // Whether this method has a step live: a failure before one started leaves the caller's alone
        var live = new boolean[1];
        var restarts = new java.util.ArrayList<String>();
        try {
            var plan = instance != null
                    ? AccountSelection.identityReconcile(config, instance, knownSetups)
                    : AccountSelection.identityReconcile(config, incus, name.value(), knownSetups);
            if (plan.isEmpty()) return restarts;

            var container = Container.within(incus, name.value(), out, IDENTITY_STEP_LIMIT);
            var setups = knownSetups != null ? knownSetups : AccountSelection.rederivableSetups();
            var stale = new LinkedHashMap<>(plan.stale());
            var updates = new LinkedHashMap<String, String>();
            // From a template an older isx built: its stamp may claim an identity the guest never
            // got, so ask the guest once. The marker is set only once everything here succeeded.
            // Asked before waiting for an address, which only re-deriving needs: an instance
            // that has its identity is just marked -- and stamped with the account's identity, so
            // a later change of account or token is still seen as one. Whose identity the guest
            // holds is not something the check can tell (design/accounts.md "An identity that was never baked is reconciled too").
            plan.unverified().forEach((namespace, account) -> {
                var setup = setups.get(namespace);
                if (setup == null) return;
                if (setup.lacksBakedIdentity(container)) {
                    stale.put(namespace, account);
                } else {
                    updates.put(Metadata.accountIdentityKey(namespace), setup.bakedAccountIdentity(config, account));
                }
            });

            // Re-deriving goes out through the proxy, and a just-started instance may not have
            // an address yet. Only paid for when something is actually stale, and returns as
            // soon as the address is up -- which for an instance that has been running a while
            // is the first poll.
            if (!stale.isEmpty() && !incus.pollUntilReady(name.value(), 30, "sh", "-c",
                    "ip -4 -o addr show scope global | grep -q inet")) {
                throw new IncusException(name + " has no IPv4 address");
            }

            if (!plan.verified()) updates.put(Metadata.ACCOUNT_IDENTITY_VERIFIED, "true");
            stale.forEach((namespace, account) -> {
                var setup = setups.get(namespace);
                if (setup == null) return;
                out.stepStart(format("Updating %s identity for account '%s'", line(namespace), line(account)));
                live[0] = true;
                var restart = setup.rebakeForAccount(container, account);
                out.stepDone();
                if (restart != null) restarts.add(restart);
                live[0] = false;
                updates.put(Metadata.accountIdentityKey(namespace), setup.bakedAccountIdentity(config, account));
            });
            if (!updates.isEmpty()) incus.configSetAll(name.value(), updates);
        } catch (Exception e) {
            // Best effort: a stale identity is a wrong commit author, not a broken instance,
            // and the next use tries again because the stamp is only updated on success.
            if (live[0]) out.abandonStep();
            out.warn(format("Could not update %s for the accounts it now uses: %s", name, lines(e.getMessage())),
                    literal("Its tools may still act as the earlier accounts, such as committing as their Git author."),
                    format("The next 'isx shell %s' tries again.", name));
        }
        return restarts;
    }

    /**
     * Refuse an account change {@link #changeAccounts} would refuse, without making it -- for a
     * front end that wants to say no while the user is still choosing and make the change
     * elsewhere. It asks Incus nothing: {@code instanceMeta} is what
     * {@link #readForAccountChange} read, so the TUI reads it off its event thread and checks on
     * it, where the shared tool loader gives the setups (#3354).
     *
     * @param setups the credential namespaces' tools ({@link AccountSelection#namespaceSetups})
     * @throws AccountSelection.InvalidSelectionException  when the built instance cannot honour it
     * @throws dev.incusspawn.config.AccountResolver.UnknownAccountException  for an unknown or
     *         incomplete account
     */
    public static void checkAccountChange(String instance, JqValue instanceMeta, SpawnConfig config,
                                          Map<String, dev.incusspawn.tool.ToolSetup> setups,
                                          Map<String, String> changes) {
        checkAccountChange(instance, instanceMeta, config, setups, changes,
                AccountSelection.fromConfig(instanceMeta.path("config")));
    }

    /**
     * The one read of an instance an account change makes before its write: its pins, their
     * origins, its baked identities and the template it was built from all come from it.
     */
    public static JqValue readForAccountChange(IncusClient incus, String instance) {
        var instanceMeta = incus.instanceMetadata(instance);
        if (!instanceMeta.isObject()) throw new IncusException("Failed to read config from " + instance);
        return instanceMeta;
    }

    /**
     * Only the namespaces being changed are checked. A pin the change does not touch is not the
     * user's question right now -- and one naming an account since removed would otherwise
     * refuse every change to anything else on the instance, including the one that repairs it.
     *
     * @return the pins the change would leave
     */
    private static Map<String, String> checkAccountChange(String instance, JqValue instanceMeta, SpawnConfig config,
                                                          Map<String, dev.incusspawn.tool.ToolSetup> setups,
                                                          Map<String, String> changes,
                                                          Map<String, String> current) {
        var pins = new LinkedHashMap<String, String>();
        changes.forEach((ns, account) -> { if (account != null) pins.put(ns, account); });
        AccountSelection.validate(config, pins, setups);

        // The check reads a null account as "the default": the default may be a Claude auth
        // mode the build did not bake, so unpinning is refused on the same grounds as pinning.
        var reason = AccountSelection.incompatibilityReason(config, instance, instanceMeta,
                new LinkedHashMap<>(changes), setups);
        if (!reason.isEmpty()) throw new AccountSelection.InvalidSelectionException(reason);

        var merged = new LinkedHashMap<>(current);
        changes.forEach((ns, account) -> {
            if (account == null) merged.remove(ns); else merged.put(ns, account);
        });
        return merged;
    }

    /**
     * Change which credential accounts an instance uses. {@code changes} maps a namespace to the
     * account to pin, or to {@code null} to remove the pin so the instance follows the default;
     * namespaces it does not name keep what they had -- naming one must never silently unpin
     * another.
     *
     * <p>The one path for every front end ({@code isx account set/unset}, the TUI), so none can
     * skip a step: validate, refuse what the built instance could not honour, stamp, tell the
     * proxy, and re-derive what the build baked while the instance is running (a stopped one
     * is reconciled by its next use). Refusing happens while the user is still choosing, rather
     * than surfacing later as a failing request inside.
     *
     * @param setups the credential namespaces' tools ({@link AccountSelection#namespaceSetups});
     *               the TUI passes those it already loaded; only the account warning of a
     *               change that went through reads the template and tool definitions again
     * @return the instance's pins afterwards, and what a person has to restart inside it for the
     *         change to reach a program already running there
     * @throws AccountSelection.InvalidSelectionException  when the built instance cannot honour it
     * @throws dev.incusspawn.config.AccountResolver.UnknownAccountException  for an unknown or
     *         incomplete account
     */
    public static AccountChange changeAccounts(IncusClient incus, InstanceName instance, SpawnConfig config,
                                               Map<String, dev.incusspawn.tool.ToolSetup> setups,
                                               Map<String, String> changes,
                                               Output out) {
        var instanceMeta = readForAccountChange(incus, instance.value());
        var instanceConfig = instanceMeta.path("config");
        var current = AccountSelection.fromConfig(instanceConfig);
        var merged = checkAccountChange(instance.value(), instanceMeta, config, setups, changes, current);

        // Untouched pins keep who chose them; every pin made here is an explicit choice --
        // including re-choosing the account a template pinned, which from now on is the user's
        // and no longer the template's.
        var currentOrigins = AccountSelection.originsFromConfig(instanceConfig);
        var origins = new LinkedHashMap<>(currentOrigins);
        changes.forEach((ns, account) -> {
            if (account == null) origins.remove(ns); else origins.put(ns, dev.incusspawn.config.AccountOrigin.EXPLICIT);
        });
        // A move whose start is still owed is said again when it is asked for again
        var wasStopped = "Stopped".equalsIgnoreCase(instanceMeta.path("status").asText(""));
        if (merged.equals(current) && origins.equals(currentOrigins)) {
            return new AccountChange(merged, List.of(),
                    atStart(instance, instanceConfig, config, setups, changes.keySet(), merged, wasStopped), wasStopped);
        }
        AccountSelection.stamp(incus, instance.value(), merged, origins, current);
        // Only who chose it changed: nothing to re-derive
        if (merged.equals(current)) {
            return new AccountChange(merged, List.of(),
                    atStart(instance, instanceConfig, config, setups, changes.keySet(), merged, wasStopped), wasStopped);
        }
        dev.incusspawn.proxy.ProxyService.signalAccountRefresh();
        warnOfAccounts(instanceMeta, instance.value(), config, merged, movedNamespaces(config, changes.keySet(), current, merged), out);

        // The token swaps live, but anything the build *baked* from the old account -- the
        // git identity -- would still be the old one, so the instance would push with one
        // account and commit as another.
        // A stopped one is reconciled by its next start, before anything in it runs again
        // Asked after the stamp, not taken from the read before it: a start in between read the
        // old pins, so the instance is reconciled whenever it may be running now
        var stopped = "Stopped".equalsIgnoreCase(incus.getInstanceStatus(instance.value()));
        var atStart = atStart(instance, instanceConfig, config, setups, changes.keySet(), merged, stopped);
        List<String> restarts = stopped ? List.of() : reconcileAccountIdentities(incus, instance, config, setups, out);
        return new AccountChange(merged, restarts, atStart, stopped);
    }

    /** {@link AccountChange#atStart} of the {@code changed} namespaces, from what the change already read. */
    private static Map<String, String> atStart(InstanceName instance, JqValue instanceConfig, SpawnConfig config,
                                               Map<String, dev.incusspawn.tool.ToolSetup> setups, Set<String> changed,
                                               Map<String, String> pins, boolean stopped) {
        var notes = new LinkedHashMap<String, String>();
        for (var namespace : changed) {
            var setup = setups.get(namespace);
            if (setup == null) continue;
            var account = dev.incusspawn.config.AccountResolver.effectiveAccountOrNone(config, namespace, pins.get(namespace));
            var note = setup.takesEffectAtStart(config, instanceConfig, instance.value(), account, stopped);
            if (note != null) notes.put(namespace, note);
        }
        return notes;
    }

    /**
     * The namespaces of {@code changed} whose account the instance now resolves to differs from
     * the one it resolved to before: pinning an instance to the account it already followed, as
     * {@code isx account add} keeping instances on the old default does, moves nothing.
     */
    private static Set<String> movedNamespaces(SpawnConfig config, Set<String> changed,
                                               Map<String, String> before, Map<String, String> after) {
        var moved = new java.util.LinkedHashSet<String>();
        for (var namespace : changed) {
            if (!dev.incusspawn.config.AccountResolver.effectiveAccountOrNone(config, namespace, before.get(namespace))
                    .equals(dev.incusspawn.config.AccountResolver.effectiveAccountOrNone(config, namespace, after.get(namespace)))) {
                moved.add(namespace);
            }
        }
        return moved;
    }

    /**
     * Says what a tool of the instance cannot do with an account of a namespace just changed,
     * though nothing refuses it (#3211): Copilot CLI on a GitHub account holding a classic token.
     * Read from the template the instance was built from, at the instance's {@code pins} after the change.
     */
    private static void warnOfAccounts(JqValue instanceMeta, String instance, SpawnConfig config,
                                       Map<String, String> pins, Set<String> changed, Output out) {
        // Nothing moved: no definitions or instance to read
        if (changed.isEmpty()) return;
        new dev.incusspawn.config.AccountWarnings().sayOfInstance(() -> {
            var defs = ImageDef.loadAll(warning -> { });
            // Only the template and what it was built from: the accounts are the instance's pins
            // alone, since a namespace it does not pin follows the default, not the template
            var built = BranchFlow.inheritedAccounts(instanceMeta, instance, defs);
            var inherited = new BranchFlow.Inherited(built.template(), pins, built.origins(), built.builtFrom());
            var tools = new dev.incusspawn.tool.ToolDefLoader(config.getSearchPaths()).allToolSetups();
            return BranchFlow.accountWarnings(config, inherited, defs, tools).stream()
                    .filter(warning -> changed.contains(warning.namespace())).toList();
        }, out);
    }

    /**
     * What {@link #changeAccounts} did: the instance's pins afterwards, and what a person has to
     * restart inside it for the change to reach a program already running there, as each tool
     * that re-derived said it ({@link dev.incusspawn.tool.ToolSetup#rebakeForAccount}).
     *
     * @param atStart what to tell the person of each changed namespace whose account a tool takes
     *                up only at the instance's next start
     *                ({@link dev.incusspawn.tool.ToolSetup#takesEffectAtStart}); a changed namespace
     *                not in it takes effect on the next request
     * @param stopped whether the instance was stopped, so {@code atStart} asks nothing of the person
     */
    public record AccountChange(Map<String, String> pins, List<String> restarts, Map<String, String> atStart,
                                boolean stopped) {}

    /**
     * Make {@code name} answer exec before a shell or command runs in it: start it if stopped,
     * or recover a VM whose agent does not answer ({@link VmAgentRecovery}). A running instance
     * rebooted without isx -- {@code incus restart}, a reboot in the guest, autostart after a
     * host reboot -- lost its secret with its {@code /run}, and gets a new one
     * ({@link #giveSecretToThisBoot}), with its zmx sessions mounted again (#2915). Then push a VM's
     * deferred {@code .network} file if it still owes one ({@link Metadata#NETWORK_PUSH_PENDING}),
     * whatever the status it was in: a VM repaired while stopped and then started outside isx
     * (plain {@code incus start}, autostart after a host reboot) boots its old file, and only this
     * push brings it back onto the network.
     *
     * <p>Progress and warnings go to {@code out}, never straight to stdout or stderr, so a caller
     * that owns the terminal (the TUI) can route them.
     *
     * @param instance the instance as read, for its status and the pending mark
     * @param reads    the command's one read of config.yaml and the tools, for a secret it gives
     */
    public static JqValue ensureReady(IncusClient incus, InstanceName name, JqValue instance,
                                      MachineType machineType, HostReads reads, Output out) {
        var stopped = "Stopped".equalsIgnoreCase(instance.path("status").asText(""));
        // A running instance too: one branched before #1137 and restarted outside isx runs unrestricted
        if (!stopped) enforceNetworkMode(incus, name, instance, out);
        JqValue started = null;
        if (stopped) {
            // A header, as every multi-step operation has: the start's own steps go under it
            try (var ignored = out.header(format("Starting %s", name), null)) {
                started = startForUseReporting(incus, name, instance, machineType, reads, out).instance();
            }
        } else if (machineType == MachineType.VM) {
            // QEMU may reboot a VM in place, which changes nothing the host can see: only the
            // guest can tell, so the agent probe asks it on the way, for no request of its own
            var probe = probeAgent(incus, name, instance, out);
            if (probe.agentDown()) {
                VmAgentRecovery.restartForAgent(incus, name, reads, out);
            } else if (probe.secretMissing()) {
                requireNotGone(name, giveSecretToThisBoot(incus, name, instance, MachineType.VM, reads, out));
            }
        } else {
            // Every container reboot is a start: the instance already read says which boot it is.
            // The step isx mcp and a plain ssh take too (#1975)
            requireNotGone(name, giveSecretIfMissing(incus, name, instance, reads, out));
        }
        // Only a VM is ever marked
        if (instance.path("config").has(Metadata.NETWORK_PUSH_PENDING)) {
            InstanceNetwork.pushDeferredNetworkConfig(incus, name, instance, InstanceNetwork.bridgePrefixLen(incus),
                    out);
        }
        return started;
    }

    /** {@link #ensureReady(IncusClient, InstanceName, JqValue, MachineType, HostReads, Output)} with reads of its own. */
    public static JqValue ensureReady(IncusClient incus, InstanceName name, JqValue instance, MachineType machineType, Output out) {
        return ensureReady(incus, name, instance, machineType, HostReads.forStart(), out);
    }

    /**
     * Start a stopped instance for use and wait until it answers exec: the start every path
     * that brings an existing instance up goes through -- {@code isx shell} and {@code isx run},
     * the TUI's shell, and their CA repairs. Prepares its host devices
     * ({@link #prepareForStart}), and gives it a new secret ({@link
     * #rotateInstanceSecret}), which the readiness probe itself puts in place, with the Claude
     * Code registration its {@code mcp-caller} grant calls for (#1182), read from the instance
     * the device repairs read: neither costs a request of its own.
     *
     * <p>Held under the instance's {@link #secretLock}, so another isx process starting it at the
     * same time waits, and then finds it running rather than giving it a second secret (#1065).
     *
     * @return the instance as read once it answered ({@link #recordSecretBoot}), for the caller
     *         to reuse rather than read again; null when there is none
     */
    public static JqValue startForUse(IncusClient incus, InstanceName name, MachineType machineType,
                                       Output out) {
        return startForUseReporting(incus, name, machineType, HostReads.forStart(), out).instance();
    }

    /** {@link #startForUse(IncusClient, InstanceName, MachineType, Output)}, with the stopped instance already read. */
    public static JqValue startForUse(IncusClient incus, InstanceName name, JqValue instance, MachineType machineType,
                                      Output out) {
        return startForUseReporting(incus, name, instance, machineType, HostReads.forStart(), out).instance();
    }

    /**
     * What a start for use did.
     *
     * @param instance as {@link #startForUse} returns it
     * @param nameserver the gateway this start's own readiness exec wrote into the guest's
     *                   resolv.conf, or null when it wrote none: a VM, an airgapped container, one
     *                   with no gateway recorded, or one already running, for which no exec ran
     */
    public record UseStart(JqValue instance, String nameserver) {}

    /** {@link #startForUse(IncusClient, InstanceName, MachineType, Output)} from the command's {@code reads}, saying what the start did. */
    public static UseStart startForUseReporting(IncusClient incus, InstanceName name, MachineType machineType,
                                                HostReads reads, Output out) {
        try (var lock = secretLock(incus, name.value(), machineType, "starting " + name, reads, out)) {
            // Read under the lock, so a start another isx made while this one waited is seen
            var instance = lock.waited() ? readAfterWait(incus, name) : incus.instanceMetadata(name.value());
            return isRunning(instance) ? alreadyRunning(lock, incus, name, instance, machineType, reads, out)
                    : startHeld(lock, incus, name, instance, machineType, reads, out);
        }
    }

    /** {@link #startForUse(IncusClient, InstanceName, JqValue, MachineType, Output)} from the command's {@code reads}, saying what the start did. */
    public static UseStart startForUseReporting(IncusClient incus, InstanceName name, JqValue instance,
                                                MachineType machineType, HostReads reads, Output out) {
        try (var lock = secretLock(incus, name.value(), machineType, "starting " + name, reads, out)) {
            // The read predates the wait: the holder may have started it, and a second start
            // would replace the secret it just delivered, then fail on a running instance
            if (lock.waited()) {
                instance = readAfterWait(incus, name);
                if (isRunning(instance)) return alreadyRunning(lock, incus, name, instance, machineType, reads, out);
            }
            return startHeld(lock, incus, name, instance, machineType, reads, out);
        }
    }

    /**
     * The instance as the {@link #secretLock}'s last holder left it, for one that waited.
     *
     * @throws IncusException if it is gone, as when the holder was a branch that failed and removed
     *                        its copy ({@link BranchFlow#removeFailedCopy})
     */
    static JqValue readAfterWait(IncusClient incus, InstanceName name) {
        var instance = incus.instanceMetadataOrThrow(name.value());
        if (instance == null) throw gone(name);
        return instance;
    }

    /** For a caller that goes on to use the instance, which {@link #giveSecretIfMissing} never throws for. */
    private static void requireNotGone(InstanceName name, BootSecret found) {
        if (found == BootSecret.GONE) throw gone(name);
    }

    private static IncusException gone(InstanceName name) {
        return new IncusException(name + " no longer exists: it was removed while isx waited for another isx working on it.");
    }

    /**
     * An instance another isx started while this one waited, or that runs already: whoever started
     * it may have failed before its guest took the secret, so give it one if this boot still lacks
     * it, as {@link #ensureReady} would. Free for a container that holds it, one probe for a VM.
     *
     * @return {@code instance}, for the caller to reuse, with no readiness exec run
     */
    private static UseStart alreadyRunning(SecretLock lock, IncusClient incus, InstanceName name, JqValue instance,
                                           MachineType machineType, HostReads reads, Output out) {
        giveSecretIfStillNeeded(lock, incus, name, instance, machineType, reads, out);
        return new UseStart(instance, null);
    }

    /**
     * Give running {@code instance} a new secret if its boot has none, for a caller that runs
     * something in it without {@link #ensureReady}: {@code isx mcp}'s {@code exec}, {@code delegate}
     * and task tools, on a box Incus restarted itself, after a host reboot say (#1975). Free for a
     * container whose boot is stamped as holding it; a VM's guest is probed. Never starts or
     * recovers anything, and never throws: a box left without its secret is refused by the proxy.
     *
     * @return what isx can tell of this boot's secret: {@link BootSecret#UNREAD} for a command
     *         that ran in the guest and could not be read (warned), {@link BootSecret#GONE} for an
     *         instance removed meanwhile, and otherwise whether it holds it
     */
    public static BootSecret giveSecretIfMissing(IncusClient incus, InstanceName name, JqValue instance, Output out) {
        return giveSecretIfMissing(incus, name, instance, HostReads.forStart(), out);
    }

    /** {@link #giveSecretIfMissing(IncusClient, InstanceName, JqValue, Output)} from the command's {@code reads}. */
    private static BootSecret giveSecretIfMissing(IncusClient incus, InstanceName name, JqValue instance, HostReads reads,
                                                  Output out) {
        if (!isRunning(instance)) return BootSecret.NOT_HELD;
        var machineType = IncusClient.machineType(instance);
        if (machineType == MachineType.CONTAINER && secretRecordedForBoot(instance)) return BootSecret.HELD;
        // A VM's guest is asked before the lock, so one that holds its secret never waits on another isx
        if (machineType == MachineType.VM) {
            var probe = probeAgent(incus, name, instance, out);
            if (probe.inconclusive()) return BootSecret.UNREAD;
            if (!probe.answered()) return BootSecret.NOT_HELD;
            if (!probe.secretMissing()) return BootSecret.HELD;
        }
        return giveSecretToThisBoot(incus, name, instance, machineType, reads, out);
    }

    /** What {@link #giveSecretIfMissing} found of a running instance's boot. */
    public enum BootSecret {
        /** It holds its secret, as far as isx can tell. */
        HELD,
        /** Not running, a VM whose agent does not answer, or a delivery that could not run (and warned). */
        NOT_HELD,
        /**
         * A command isx ran in the guest ran, but its answer could not be read or was not the one
         * asked for (warned): a VM's probe past its time limit or its output bound, or one that
         * exited above 0; or a delivery past its time limit or its output bound, one that exited
         * above 0, or one after which the guest did not hold the secret. The guest's root may
         * decide that, and may take up to the limit to, so asking again at once could cost the
         * same limit for the same answer.
         */
        UNREAD,
        /** The instance was removed while isx waited for another isx working on it: not warned. */
        GONE
    }

    /**
     * Give running {@code instance} a new secret, once its boot was found without one (from its
     * boot stamp, or for a VM from the guest): its hash recorded first, then put in place by the
     * script every start runs. Best-effort, like every delivery: a box left without its secret is
     * refused, and the shell must still open.
     *
     * <p>Under the instance's {@link #secretLock}. After waiting for another isx, it asks again
     * whether this boot still needs a secret, since the holder may have given it one or stopped it;
     * otherwise what the caller read or probed still stands, so a VM is not asked twice.
     *
     * @return what isx can tell of the boot's secret now
     */
    private static BootSecret giveSecretToThisBoot(IncusClient incus, InstanceName name, JqValue instance,
                                                MachineType machineType, HostReads reads, Output out) {
        try (var lock = secretLock(incus, name.value(), machineType, "giving " + name + " a new secret", reads, out)) {
            if (lock.waited()) {
                var left = incus.instanceMetadataOrThrow(name.value());
                return left == null ? BootSecret.GONE : giveSecretIfStillNeeded(lock, incus, name, left, machineType, reads, out);
            }
            return deliver(lock, incus, name, instance, machineType == MachineType.VM ? null : bootOf(instance),
                    Metadata.isMcpCaller(instance), reads, out);
        } catch (HostLock.HostLockException | IncusException e) {
            // The wait or the re-read after it; a nesting bug (already held by this thread) still throws
            out.warn(secretNotGiven(name, e.getMessage()), secretNotGivenAdvice(name));
            return BootSecret.NOT_HELD;
        }
    }

    /**
     * With the {@link #secretLock} held: give running {@code instance} a new secret if its boot has
     * none, for a container from its boot stamp, for a VM from the guest. A VM whose agent does not
     * answer is left to the next shell, which recovers it.
     *
     * @return what isx can tell of the boot's secret now: {@link BootSecret#NOT_HELD} for one not
     *         running or a VM whose agent does not answer, {@link BootSecret#UNREAD} for a command
     *         that ran in the guest and could not be read (warned)
     */
    private static BootSecret giveSecretIfStillNeeded(SecretLock lock, IncusClient incus, InstanceName name, JqValue instance,
                                                      MachineType machineType, HostReads reads, Output out) {
        if (!isRunning(instance)) return BootSecret.NOT_HELD;
        if (machineType == MachineType.VM) {
            var probe = probeAgent(incus, name, instance, out);
            if (probe.inconclusive()) return BootSecret.UNREAD;
            if (!probe.answered()) return BootSecret.NOT_HELD;
            return probe.secretMissing()
                    ? deliver(lock, incus, name, instance, null, Metadata.isMcpCaller(instance), reads, out) : BootSecret.HELD;
        }
        return secretRecordedForBoot(instance)
                ? BootSecret.HELD : deliver(lock, incus, name, instance, bootOf(instance), Metadata.isMcpCaller(instance), reads, out);
    }

    private static boolean isRunning(JqValue instance) {
        return instance != null && "Running".equalsIgnoreCase(instance.pathText("status", ""));
    }

    /**
     * Whether a start that failed left the instance running all the same: another isx started it
     * since the caller's read, which the lock cannot see when it was free by then (#1065), or
     * Incus started it but its answer was lost. The hash just recorded has replaced the one its
     * guest holds, and a VM's probe would never tell, so the start goes on as if it had made it:
     * the readiness probe delivers the secret, and the boot is recorded. One read, only when a
     * start fails; a read that fails too leaves the start's own error to report.
     */
    private static boolean runsAnyway(IncusClient incus, String name, RuntimeException startFailure) {
        try {
            return isRunning(incus.instanceMetadata(name));
        } catch (RuntimeException readFailure) {
            startFailure.addSuppressed(readFailure);
            return false;
        }
    }

    /**
     * Serializes giving an instance a new secret with delivering it, across every isx process of
     * this user (#1065): rotating records the hash and delivering hands the guest the secret,
     * and two of them interleaved can leave the guest holding one and the host recording the
     * other, with the boot stamped as holding it. Taken around a whole start, which the waiter
     * may have to sit out, so its bound is the instance's ready timeout, what Incus is given to
     * stop or restart it and then start it ({@link #STATE_CHANGES}), the usual stuck-holder
     * margin, and for a VM the graceful stop {@link VmAgentRecovery} tries before forcing one and
     * the one more start and wait {@link HostSideStart} gives a VM Incus stopped as it started
     * (#2675), and the delivery of the secret, in an exec of its own or in the readiness probe,
     * which lets it run past the ready timeout ({@link #DELIVERY_LIMIT}, then
     * {@link IncusClient#EXEC_KILL_GRACE} before it is given up on), and what a branch's setup
     * waits for beside it ({@link RuntimeSetup#SETUP_HOLD}). Not reentrant: code under it calls the
     * {@code *Held} variants.
     *
     * <p>A lock file per instance name, never deleted, under its own directory, so it can never be
     * the TUI's {@code <instance>.lock}. Uncontended it costs no Incus request.
     *
     * <p>{@link #rotateInstanceSecret}, {@link #withCurrentProofs} and {@link #recordSecretBoot} take
     * the returned lock as an argument, so a new path that starts an instance for use without it
     * does not compile (#3772).
     */
    static SecretLock secretLock(IncusClient incus, String name, MachineType machineType, String activity, Output out) {
        return new SecretLock(name, HostLock.acquire(secretLockFile(name),
                activity, waiting -> out.step(line(waiting)), incus.readyTimeout(machineType).plus(HostLock.TIMEOUT).plus(STATE_CHANGES)
                        .plus(DELIVERY_LIMIT).plus(IncusClient.EXEC_KILL_GRACE).plus(RuntimeSetup.SETUP_HOLD)
                        .plus(machineType == MachineType.VM ? incus.readyTimeout(machineType).plus(START_AGAIN)
                                .plus(DELIVERY_LIMIT).plus(IncusClient.EXEC_KILL_GRACE) : java.time.Duration.ZERO)
                        .plusSeconds(machineType == MachineType.VM ? VmAgentRecovery.GRACEFUL_STOP_SECONDS : 0)));
    }

    /** An instance's {@link #secretLock}, held until closed. Only {@link #secretLock} makes one. */
    static final class SecretLock implements AutoCloseable {
        private final String name;
        private final HostLock lock;
        private volatile boolean closed;

        private SecretLock(String name, HostLock lock) {
            this.name = name;
            this.lock = lock;
        }

        /** {@link HostLock#waited()}. */
        boolean waited() {
            return lock.waited();
        }

        /** What the compiler cannot see: a lock already let go of or handed over, or another instance's. */
        private void requireHeldFor(String instance) {
            if (closed || !name.equals(instance)) {
                throw new IllegalStateException("The secret lock of " + instance + " is not held: given that of "
                        + name + (closed ? ", already released or handed over" : ""));
            }
        }

        /**
         * The same lock for work on another thread ({@link HostLock#handOver}): held throughout, and
         * let go of by closing the returned one. This one counts as released from then on.
         */
        synchronized SecretLock handOver() {
            var handedOver = new SecretLock(name, lock.handOver());
            closed = true;
            return handedOver;
        }

        @Override
        public synchronized void close() {
            closed = true;
            lock.close();
        }
    }

    static Path secretLockFile(String name) {
        return Environment.lockDir().resolve("instance-secret").resolve(name + ".lock");
    }

    /**
     * {@link #secretLock} for a holder that gives the instance a secret from {@code reads}, which
     * also hold the ready timeouts its bound is made of. After a wait {@code reads} are taken
     * again, since the lock may have been held for minutes; {@code incus} keeps its timeouts.
     */
    static SecretLock secretLock(IncusClient incus, String name, MachineType machineType, String activity, HostReads reads, Output out) {
        reads.giveReadyTimeouts(incus);
        var lock = secretLock(incus, name, machineType, activity, out);
        if (lock.waited()) reads.readAgain();
        return lock;
    }

    /**
     * What a {@link #secretLock} holder may give Incus besides the ready wait: 30 s to stop or
     * restart ({@link IncusClient#stop(String)}, {@link IncusClient#restart}, a forced stop), then
     * 30 s to start ({@link IncusClient#start}).
     */
    private static final java.time.Duration STATE_CHANGES = java.time.Duration.ofSeconds(60);

    /** What {@link HostSideStart} gives Incus for the one more start of a VM it stopped as it started. */
    private static final java.time.Duration START_AGAIN = java.time.Duration.ofSeconds(30);

    /** {@link #startForUse}, with its {@link #secretLock} held. */
    private static UseStart startHeld(SecretLock lock, IncusClient incus, InstanceName name, JqValue instance,
                                      MachineType machineType, HostReads reads, Output out) {
        var declared = reads.declaredInBackground();
        var secret = ProxyOnlyAcl.explaining(incus, name.value(), instance, () -> {
            prepareForStart(incus, name, instance, out);
            // A VM branched or built before #1238 still has Secure Boot on: it goes in the write the
            // secret makes anyway
            var delivery = rotateInstanceSecret(lock, incus, name.value(), instance, machineType == MachineType.VM
                    && !"false".equals(instance.path("config").path(SECURE_BOOT).asText())
                    ? Map.of(SECURE_BOOT, "false") : Map.of(), declared.join());
            try {
                startInstance(incus, name, out);
            } catch (RuntimeException e) {
                if (!runsAnyway(incus, name.value(), e)) throw e;
            }
            return delivery;
        });
        // A --no-start branch is first started here, with neither its SSH keys nor its Host entry (#1640)
        return awaitReady(lock, incus, name, machineType, instance, secret, Metadata.isMcpCaller(instance),
                declared, () -> startExplained(incus, name, instance, out), out);
    }

    /**
     * Start {@code name} as {@link #startHeld} does once its secret is given: a refused
     * proxy-only ACL explained, and a start whose answer was lost taken for what it did.
     */
    private static void startExplained(IncusClient incus, InstanceName name, JqValue instance, Output out) {
        ProxyOnlyAcl.explaining(incus, name.value(), instance, () -> {
            try {
                startInstance(incus, name, out);
            } catch (RuntimeException e) {
                if (!runsAnyway(incus, name.value(), e)) throw e;
            }
            return null;
        });
    }

    /**
     * Wait for a started or restarted instance to answer, delivering its secret and recording
     * the boot, and give one with SSH what it needs in the same probe: its authorized keys, then
     * the Host entry and the host keys its answer reported (#1640, #1863), which are local files.
     *
     * @param instance the instance as read before the start, for its SSH capability and address
     * @param startAgain how to start it again when Incus stopped it while it started (#2675)
     * @return {@link #recordSecretBoot}'s read of the booted instance (null for a VM), and the
     *         nameserver the readiness exec wrote into resolv.conf, as written (null for none)
     */
    private static UseStart awaitReady(SecretLock lock, IncusClient incus, InstanceName name, MachineType machineType, JqValue instance,
                                      InstanceSecret.Delivery secret, boolean mcpCaller,
                                      CompletableFuture<ProofToken.Declared> declared,
                                      Runnable startAgain, Output out) {
        var ssh = RuntimeSetup.hasSshCapability(instance);
        // A container's address before the shell, as a branch has it (#801): exec answers before
        // networkd is up. First, so a slow secret delivery or MCP registration does not delay it.
        // An airgapped instance, container or VM, instead drops a static file it copied from its
        // source, which also mends one branched --no-start or by an isx before this
        var addressScript = NetworkMode.isAirgapped(instance) ? InstanceNetwork.DROP_STATIC_ADDRESS + "\n"
                : machineType == MachineType.CONTAINER ? InstanceNetwork.APPLY_STATIC_ADDRESS + "\n" : "";
        // resolv.conf's nameserver in the same exec for a container with network, as a branch's setup
        // script has it, so the shell that follows does not check it in an exec of its own
        // (InstancePrep.repairBeforeUse)
        var gateway = instance.path("config").path(Metadata.STATIC_GATEWAY).asText("").strip();
        var resolvConf = machineType == MachineType.CONTAINER && !NetworkMode.isAirgapped(instance)
                ? RuntimeSetup.resolvConfFix(gateway) : null;
        var guestScript = addressScript
                + (resolvConf != null ? resolvConf + "\n" : "")
                + GuestHostname.afterSecret(name.value(), instance)
                + (ssh ? RuntimeSetup.sshStartScript() : "");
        var answer = new String[1];
        var booted = withCurrentProofs(lock, incus, name.value(), secret, current -> {
            answer[0] = HostSideStart.retryOnce(incus, name, out, startAgain, () -> incus.waitForReady(name.value(), machineType,
                    guestScript, InstanceSecret.guestEnv(current, mcpCaller, Metadata.isWorkshopInstance(instance),
                            declared.join().placeholders())));
            return recordSecretBoot(lock, incus, name.value(), machineType, current.proofGeneration());
        });
        if (ssh) {
            try {
                RuntimeSetup.ensureSshHostEntry(name, instance, answer[0], out);
            } catch (RuntimeException e) {
                // A convenience: the instance is up, and isx shell still reaches it
                out.warn(sshEntryNotWritten(name, e.getMessage()), sshEntryNotWrittenAdvice(name));
            }
        }
        // The address as resolvConfFix wrote it, normalized, for the caller to compare with the bridge's
        return new UseStart(booted, resolvConf != null ? java.net.InetAddress.ofLiteral(gateway).getHostAddress() : null);
    }

    /**
     * What {@link #startTemplate} gave the template: its pinned address, and what the readiness
     * exec delivers ({@link InstanceSecret#GUEST_SCRIPT}).
     */
    public record StartedTemplate(String address, Map<String, String> guestEnv) {}

    /**
     * Start a stopped template for {@code isx update-all} (#1457) the way isx starts an instance,
     * with {@link #startInstance}'s fallback where the host cannot enforce IP spoofing protection.
     * None of {@link #prepareForStart}'s repairs applies to a template: its build removes the
     * host-resource devices (the recorded list is for its branches), it never has an inbox or a
     * zmx device, and each branch sets its own filtering ({@link #configureBranch}).
     *
     * <p>It runs its prime commands as a build does, so it is started as a build is (#1743): pinned
     * to a filtered address ({@link InstanceNetwork#assignBuildAddress}), since unpinned code in it
     * could take a stopped branch's address, and granted temporary proofs for its own accounts
     * ({@link BuildAccounts#templateUpdate}), in the one write before the start. The caller
     * delivers the proofs as the guest answers, checks the address
     * ({@link InstanceNetwork#requireBuildAddress}) and, however the update ends, revokes the
     * proofs ({@link BuildAccounts#revoke}) and gives the address back once the template
     * is stopped ({@link InstanceNetwork#releaseBuildAddressOrWarn}).
     *
     * @param read the template as read; anything else is refused, since an instance starts
     *             through {@link #startForUse}
     */
    public static StartedTemplate startTemplate(IncusClient incus, InstanceName name, IncusClient.InstanceRead read, Output out) {
        requireStoppedTemplate(name.value(), read);
        var grant = BuildAccounts.templateUpdate();
        var address = InstanceNetwork.assignBuildAddress(incus, name, read, grant.updates());
        // As a build does: the proxy knows the address and its proofs before anything inside asks
        ProxyService.signalAccountRefresh();
        startInstance(incus, name, out);
        return new StartedTemplate(address, grant.guestEnv());
    }

    /**
     * Refuse what {@link #startTemplate} must not start: anything but a template, and a template
     * that is not stopped, whose NIC the pinning would change under a running guest.
     */
    public static void requireStoppedTemplate(String name, IncusClient.InstanceRead read) {
        var instance = read.metadata();
        if (instance.isMissingNode()) throw new IncusException("Failed to read instance " + name);
        var type = instance.path("config").path(Metadata.TYPE).asText("");
        if (!Metadata.TYPE_BASE.equals(type) && !Metadata.TYPE_PROJECT.equals(type)) {
            throw new IllegalArgumentException("'" + name + "' is not a template, or no longer exists");
        }
        if (!"Stopped".equalsIgnoreCase(instance.pathText("status", ""))) {
            throw new IllegalStateException("Template " + name + " must be stopped before it is updated; it is "
                    + instance.pathText("status", "in an unknown state") + ". Stop it with 'incus stop " + name + "'.");
        }
    }

    /**
     * Restart a running instance and wait until it answers, with a new secret (#934): the
     * reboot empties the guest's {@code /run}, so without one the box would be left with none.
     *
     * @param mcpCaller whether the instance holds the {@code mcp-caller} grant, as the caller's
     *                  listing says ({@link InstanceSecret#guestEnv})
     */
    public static void restartForUse(IncusClient incus, InstanceName name, MachineType machineType,
                                     boolean mcpCaller, Output out) {
        restartForUse(incus, name, machineType, mcpCaller, incus.instanceMetadataOrThrow(name.value()), out);
    }

    /** Reuses the TUI's listing, including its proof generation and verifiers. */
    public static void restartForUse(IncusClient incus, InstanceName name, MachineType machineType,
                                     boolean mcpCaller, JqValue instance, Output out) {
        // A restart is asked for: no re-check after a wait, just not in the middle of another's delivery
        var reads = HostReads.forStart();
        try (var lock = secretLock(incus, name.value(), machineType, "restarting " + name, reads, out)) {
            // Still restarted, but from what the holder left rather than the listing from before it
            if (lock.waited()) {
                instance = readAfterWait(incus, name);
                mcpCaller = Metadata.isMcpCaller(instance);
            }
            restartHeld(lock, incus, name, machineType, mcpCaller, instance, reads, out);
        }
    }

    private static void restartHeld(SecretLock lock, IncusClient incus, InstanceName name, MachineType machineType,
                                    boolean mcpCaller, JqValue instance, HostReads reads, Output out) {
        if (NetworkMode.isAirgapped(instance)) {
            // Stopped and started as any start for use, from a read after the stop rather than the
            // listing: a network device a profile gained is masked while the instance is down, which
            // Incus may refuse to do to a running one (#1518). It has no proxy, so the speed of
            // one restart buys little here.
            AirgapGuard.refusePassthrough(name.value(), instance);
            ZmxSocketForward.aroundStop(name, () -> incus.stop(name.value()));
            startHeld(lock, incus, name, incus.instanceMetadata(name.value()), machineType, reads, out);
            return;
        }
        // Before, not after: once the restart returns the guest is booting, when Incus API calls
        // contend with it. A restart that then fails leaves a guest whose secret no longer
        // matches, which is refused -- the safe way for it to go wrong.
        var declared = reads.declaredInBackground();
        // To the caller's output: the TUI's log, since it owns the terminal here; a refusal throws, which it reports
        var secret = ProxyOnlyAcl.explaining(incus, name.value(), instance, () -> {
            enforceNetworkMode(incus, name, instance, out);
            var delivery = rotateInstanceSecret(lock, incus, name.value(), instance, Map.of(), declared.join());
            ZmxSocketForward.aroundStop(name, () -> incus.restart(name.value()));
            return delivery;
        });
        // As on a start, from the listing: no request of its own, and the pin stays current (#1640, #1863)
        awaitReady(lock, incus, name, machineType, instance, secret, mcpCaller, declared,
                () -> startExplained(incus, name, instance, out), out);
    }

    /**
     * Give an instance a new secret for the start about to happen, and return it for the
     * caller to put in place once the guest answers (#934). Recording its hash is one write.
     *
     * <p>The proxy is not signalled: on Linux that costs a bridge read, a health call and a fork
     * on every start, and makes the proxy list every instance while this one boots. Nothing
     * needs it sooner -- the previous start's secret went with the guest's {@code /run}, and a
     * caller refused on a snapshot taken before the start refreshes and asks again
     * ({@link dev.incusspawn.proxy.InstanceRegistry#identify}).
     *
     * @param lock      the instance's {@link #secretLock}, held until the guest has the secret
     * @param alongside config recorded in the same write
     */
    static InstanceSecret.Delivery rotateInstanceSecret(SecretLock lock, IncusClient incus, String name, JqValue instance,
                                                Map<String, String> alongside, ProofToken.Declared declared) {
        lock.requireHeldFor(name);
        try (var ignored = CredentialProof.lock(name)) {
            // Reset marks the old generation before changing Incus. Only stale listings,
            // migrations and changed declarations need a read under the lock.
            var config = instance.path("config");
            var generation = config.pathText(Metadata.INSTANCE_PROOF_ID, "");
            var placeholders = declared.placeholders();
            var namespaces = placeholders.stream().filter(p -> p.problem().isEmpty())
                    .map(ProofToken.Placeholder::namespace).collect(java.util.stream.Collectors.toSet());
            if (generation.isBlank() || CredentialProof.invalidated(generation)
                    || !namespaces.equals(dev.incusspawn.proxy.ProofVerifier.parse(
                            config.pathText(Metadata.INSTANCE_PROOF_SHA256, "")).keySet())) {
                instance = incus.instanceMetadataOrThrow(name);
                config = instance.path("config");
            }
            var seed = CredentialProof.retain(config.pathText(Metadata.INSTANCE_PROOF_ID, ""),
                    config.pathText(Metadata.INSTANCE_PROOF_SHA256, ""));
            var verifier = dev.incusspawn.proxy.ProofVerifier.stamp(seed.secret(), placeholders);
            var stamp = new HashMap<>(alongside);
            var secret = InstanceSecret.retainInto(stamp, config, seed, verifier);
            // The ChatGPT session this start serves, keyed with the secret it just minted: the
            // same write records its verifiers, and the delivery carries what the guest's Codex
            // reads. Serves none, and stale stamps leave with the same write (#1332). The config
            // is the one this start already read for its placeholders, never another read
            var chatGptAuth = dev.incusspawn.proxy.ChatGptStart.stampInto(stamp, config, secret.secret(),
                    declared.settings(), new dev.incusspawn.proxy.ChatGptSessionStore());
            if (stamp.containsKey(Metadata.INSTANCE_SECRET_BOOT)) {
                var boot = PROOFS_SUFFIX.split(alongside.get(Metadata.INSTANCE_SECRET_BOOT), 2)[0];
                stamp.put(Metadata.INSTANCE_SECRET_BOOT, secretBootStamp(boot, secret.proofGeneration()));
            }
            incus.configSetAll(name, stamp);
            return new InstanceSecret.Delivery(secret.secret(), secret.proofSecret(), secret.proofGeneration(), chatGptAuth);
        }
    }

    /**
     * Serialize guest delivery and its boot stamp with explicit reset. A reset may have
     * finished while the instance was booting, after its secret was prepared: replace only
     * that delivery's credential seed, preserving its independent MCP secret.
     */
    static <T> T withCurrentProofs(SecretLock lock, IncusClient incus, String name, InstanceSecret.Delivery planned,
                                   java.util.function.Function<InstanceSecret.Delivery, T> deliver) {
        lock.requireHeldFor(name);
        try (var ignored = CredentialProof.lock(name)) {
            var current = planned;
            if (CredentialProof.invalidated(planned.proofGeneration())) {
                var config = incus.instanceMetadataOrThrow(name).path("config");
                var seed = CredentialProof.retain(config.pathText(Metadata.INSTANCE_PROOF_ID, ""),
                        config.pathText(Metadata.INSTANCE_PROOF_SHA256, ""));
                current = new InstanceSecret.Delivery(planned.secret(), seed.secret(), seed.generation(),
                        planned.chatGptAuth());
            }
            return deliver.apply(current);
        }
    }

    /**
     * What {@link Metadata#INSTANCE_SECRET_BOOT} records for a delivery to boot {@code bootedAt}:
     * the boot, and that the delivery carried proof tokens (#1106). A stamp written by an isx
     * that predates them is the bare boot, so it no longer matches, and the next shell into a
     * container that isx started then gives it a new secret with its proofs -- once, from the
     * instance it already read. Version 4 also installs Git's GitHub proof helper (#1420).
     */
    static String secretBootStamp(String bootedAt) {
        return secretBootStamp(bootedAt, "");
    }

    static String secretBootStamp(String bootedAt, String generation) {
        return bootedAt + " proofs-v4:" + generation;
    }

    /** When Incus last started {@code instance} -- on every start, a reboot included -- or "". */
    private static String bootOf(JqValue instance) {
        return instance.pathText("last_used_at", "");
    }

    /**
     * Whether running {@code instance}, as already read, can be used as it is: a container whose
     * boot is stamped as holding the secret isx gave it, as {@link #ensureReady} judges. A VM's can
     * only be asked of the guest, so it never can (#1720: {@code isx ssh-proxy --start}'s fast path).
     * After a host reboot Incus restores a running instance with an empty {@code /run/isx}, and its
     * new boot has no stamp.
     */
    public static boolean readyForThisBoot(JqValue instance) {
        return IncusClient.machineType(instance) == MachineType.CONTAINER && secretRecordedForBoot(instance);
    }

    /** Whether container {@code instance}'s boot is stamped as holding the secret isx gave it, or unknown. */
    private static boolean secretRecordedForBoot(JqValue instance) {
        var config = instance.path("config");
        return secretRecordedForBoot(bootOf(instance), config.pathText(Metadata.INSTANCE_PROOF_ID, ""),
                config.pathText(Metadata.INSTANCE_SECRET_BOOT, ""));
    }

    /**
     * {@link #secretRecordedForBoot(JqValue)} from the values it reads: the boot ({@code last_used_at}),
     * the {@link Metadata#INSTANCE_PROOF_ID} and the {@link Metadata#INSTANCE_SECRET_BOOT} stamp,
     * for a caller holding them rather than the instance ({@code isx mcp}, #1975).
     */
    public static boolean secretRecordedForBoot(String bootedAt, String proofId, String bootStamp) {
        return bootedAt.isEmpty() || secretBootStamp(bootedAt, proofId).equals(bootStamp);
    }

    /**
     * Record which boot of container {@code name} its new secret went to, once the guest
     * answers, so that {@link #ensureReady} can tell a later reboot from it at no cost
     * ({@link Metadata#INSTANCE_SECRET_BOOT}). Its boot is only known after the start, so this
     * reads the instance, and returns that read for the caller's next step to reuse rather than
     * make again (the CA check, {@link CertificateAuthority#fixContainerCaIfNeeded}): the write
     * is the only request it adds. Best-effort: without it, the next shell gives the box another
     * secret, which is the safe way for it to go wrong. A VM is never stamped.
     *
     * @param generation the proof generation the guest was given
     * @return the instance as read once the guest answered, or null for a VM or a failed read
     */
    static JqValue recordSecretBoot(SecretLock lock, IncusClient incus, String name, MachineType machineType,
                                    String generation) {
        lock.requireHeldFor(name);
        if (machineType == MachineType.VM) return null;
        try {
            // A failed read must not reach the CA check as an empty instance, which it would
            // take for one with no CA to check: null makes it read again
            var instance = incus.instanceMetadataOrThrow(name);
            if (instance == null) return null;
            var bootedAt = bootOf(instance);
            if (bootedAt.isEmpty()) return instance;
            var stamp = secretBootStamp(bootedAt, generation);
            incus.configSet(name, Metadata.INSTANCE_SECRET_BOOT, stamp);
            // The read predates the stamp: handed on as read, it shows the last boot's, and
            // ensureReady would take this boot for one isx did not make and give it a second secret
            return withConfig(instance, Metadata.INSTANCE_SECRET_BOOT, stamp);
        } catch (RuntimeException e) {
            // The next ensureReady sees an unrecorded boot
            return null;
        }
    }

    /** {@code instance} as Incus shows it once {@code key} is set to {@code value} in its config. */
    private static JqValue withConfig(JqValue instance, String key, String value) {
        if (!(instance instanceof JqObject object)) return instance;
        var config = object.get("config") instanceof JqObject c ? c : JqObject.EMPTY;
        return object.with("config", config.with(key, JqString.of(value)));
    }

    /**
     * {@code instance} as Incus shows it once {@code changes} are applied to its config (a null
     * value removes the key).
     */
    private static JqValue withConfigChanges(JqValue instance, Map<String, String> changes) {
        if (!(instance instanceof JqObject object) || changes.isEmpty()) return instance;
        var existing = object.get("config") instanceof JqObject c ? c : JqObject.EMPTY;
        var merged = new LinkedHashMap<String, JqValue>();
        existing.forEach(merged::put);
        for (var entry : changes.entrySet()) {
            if (entry.getValue() == null) merged.remove(entry.getKey());
            else merged.put(entry.getKey(), JqString.of(entry.getValue()));
        }
        var builder = JqObject.builder(merged.size());
        merged.forEach(builder::put);
        return object.with("config", builder.build());
    }

    /**
     * Whether container {@code instance} is on a boot other than the one its stamp records: a boot
     * isx did not make. An empty stamp is not one: a failed delivery or {@code isx account
     * reset-proofs} clears it on the same boot, and remounting then would take the zmx device off
     * under the sessions in use on every shell.
     */
    private static boolean bootedWithoutIsx(JqValue instance, String bootedAt) {
        var stamp = instance.path("config").pathText(Metadata.INSTANCE_SECRET_BOOT, "");
        return !stamp.isEmpty() && !PROOFS_SUFFIX.split(stamp, 2)[0].equals(bootedAt);
    }

    /**
     * Mount a container's zmx sessions again on a boot isx did not make
     * ({@link ZmxSocketForward#remountAfterForeignBoot}). Never throws: the shell must still open,
     * and a failure leaves the device for the next start through isx.
     */
    private static void remountZmx(IncusClient incus, InstanceName name, JqValue instance, Output out) {
        try {
            ZmxSocketForward.remountAfterForeignBoot(incus, name, instance, out);
        } catch (RuntimeException e) {
            out.warn(format("A shell in %s can hang: its zmx sessions directory could not be mounted again: %s",
                            name, lines(e.getMessage())),
                    format("Stop it with 'isx stop %s', and 'isx shell %s' starts it repaired.", name, name));
        }
    }

    /**
     * {@link #giveSecretToThisBoot}, with the {@link #secretLock} held. Never throws.
     *
     * @return whether the guest kept the secret; on false, why was warned
     */
    static boolean giveSecretHeld(SecretLock lock, IncusClient incus, InstanceName name, JqValue instance,
                                  String bootedAt, boolean mcpCaller, HostReads reads, Output out) {
        return deliver(lock, incus, name, instance, bootedAt, mcpCaller, reads, out) == BootSecret.HELD;
    }

    /**
     * {@link #giveSecretHeld}, saying {@link BootSecret#UNREAD} for a delivery that ran and did not
     * leave the guest holding its secret, killed at its limit included, so {@code isx mcp} does not
     * wait that out again on its next call.
     */
    private static BootSecret deliver(SecretLock lock, IncusClient incus, InstanceName name, JqValue instance,
                                      String bootedAt, boolean mcpCaller, HostReads reads, Output out) {
        // The same boot isx did not make may hold its zmx mount over a directory the host lost (#2915)
        if (bootedAt != null && bootedWithoutIsx(instance, bootedAt)) remountZmx(incus, name, instance, out);
        String failure;
        var found = BootSecret.NOT_HELD;
        try {
            var declared = reads.declaredInBackground();
            var secret = rotateInstanceSecret(lock, incus, name.value(), instance,
                    bootedAt == null ? Map.of() : Map.of(Metadata.INSTANCE_SECRET_BOOT, secretBootStamp(bootedAt)),
                    declared.join());
            // GUEST_SCRIPT never fails, so the same exec asks whether the secret is now there:
            // a write it skipped would otherwise give a VM a new secret on every shell, silently.
            // An airgapped one drops its copied static file here too, as on every start, since a
            // boot isx did not make, such as Incus restoring it after a host reboot, ran no drop
            var drop = NetworkMode.isAirgapped(instance) ? InstanceNetwork.DROP_STATIC_ADDRESS + "\n" : "";
            var delivery = withCurrentProofs(lock, incus, name.value(), secret, current -> {
                var result = GuestExec.in(incus, name.value()).within(DELIVERY_LIMIT)
                        .root(InstanceSecret.guestEnv(current, mcpCaller, Metadata.isWorkshopInstance(instance),
                                declared.join().placeholders()), "sh", "-c",
                                drop + GuestHostname.afterSecret(name.value(), instance) + InstanceSecret.GUEST_CHECK)
                        .capture(GUEST_OUTPUT_BYTES).orThrow();
                if (bootedAt != null && !secret.proofGeneration().equals(current.proofGeneration())) {
                    incus.configSet(name.value(), Metadata.INSTANCE_SECRET_BOOT, secretBootStamp(bootedAt, current.proofGeneration()));
                }
                return result;
            });
            if (delivery.success() && !InstanceSecret.missingIn(delivery.stdout().forParsing())) return BootSecret.HELD;
            failure = delivery.success() ? "the guest did not keep it" : "exit code " + delivery.exitCode();
            // The command ran: what it answered is the guest's root's to decide, after as long as
            // it likes within the limit, so isx mcp must not ask again on every call. Only -1, an
            // exec that could not run, is worth asking again at once.
            if (delivery.exitCode() >= 0) found = BootSecret.UNREAD;
        } catch (ExecTimeLimitException e) {
            // Killed: the hash went first, so the guest's old secret is refused, as after any failed delivery
            failure = "the command that connects them did not finish within " + DELIVERY_LIMIT.toSeconds() + " s";
            found = BootSecret.UNREAD;
        } catch (ExecOutputTooLargeException e) {
            failure = e.getMessage();
            found = BootSecret.UNREAD;
        } catch (RuntimeException e) {
            failure = e.getMessage();
        }
        // The stamp went with the hash, before the guest had the secret: unset, so the next
        // shell tries again rather than taking this boot for one that holds it. Only on this
        // path, which costs the one that works nothing.
        if (bootedAt != null) {
            try {
                incus.configSet(name.value(), Metadata.INSTANCE_SECRET_BOOT, "");
            } catch (RuntimeException ignored) {
                // Then the box stays without a secret until isx starts it: refused, which is safe
            }
        }
        out.warn(secretNotGiven(name, failure), secretNotGivenAdvice(name));
        return found;
    }

    /**
     * The warning for a start whose instance did not get its secret and proofs: what the person
     * loses is the use of the host's accounts (and {@code isx mcp} and host routes with them).
     */
    public static TerminalText secretNotGiven(InstanceName name, String why) {
        return format("Could not connect %s to the host's accounts for this start: %s", name, line(why));
    }

    public static TerminalText secretNotGivenAdvice(InstanceName name) {
        return format("Until it is, its tools cannot use them. The next 'isx shell %s' tries again.", name);
    }

    /** The warning for an instance started without its {@code ssh <name>} entry: isx shell still reaches it. */
    public static TerminalText sshEntryNotWritten(InstanceName name, String why) {
        return format("Could not add %s to isx's SSH config: %s", name, line(why));
    }

    public static TerminalText sshEntryNotWrittenAdvice(InstanceName name) {
        return format("'ssh %s' does not reach it; 'isx shell %s' does.", name, name);
    }

    /**
     * How long the exec that gives a boot its secret may run ({@link InstanceSecret#GUEST_SCRIPT}
     * and what rides with it). Above the sum of the time limits inside it, so only a guest that
     * blocks what isx runs reaches it (design/accounts.md "A guest cannot hold the shell's execs").
     * The same script rides a start's readiness probe, which gives it as long.
     */
    static final Duration DELIVERY_LIMIT = IncusClient.READY_SCRIPT_LIMIT;

    /** How long {@link #probeAgent}'s few file tests may take, as other reads of a guest isx waits on. */
    static final Duration PROBE_LIMIT = Duration.ofSeconds(10);

    /**
     * How long each command of an account re-derive on a start is waited on: gh's asks GitHub
     * through the proxy, and a guest that holds one must not hold the shell that waits for it
     * (#3193). Past it, the re-derive is given up on with a warning and tried again next time.
     */
    static final Duration IDENTITY_STEP_LIMIT = Duration.ofSeconds(60);

    /** What either keeps of the guest's output: each prints one line at most. */
    static final int GUEST_OUTPUT_BYTES = IncusClient.GUEST_OUTPUT_BYTES;

    /**
     * What {@link #probeAgent} learned: what the guest printed; or that the agent does not answer
     * ({@code output} null); or that the agent ran the probe and its answer could not be read
     * ({@code inconclusive}: past its time limit or its output bound, or exited above 0).
     */
    record AgentProbe(String output, boolean inconclusive) {
        static final AgentProbe DOWN = new AgentProbe(null, false);
        static final AgentProbe INCONCLUSIVE = new AgentProbe(null, true);

        boolean answered() {
            return output != null;
        }

        /** Its agent cannot run a command: what a restart of the VM can help. */
        boolean agentDown() {
            return output == null && !inconclusive;
        }

        boolean secretMissing() {
            return output != null && InstanceSecret.missingIn(output);
        }
    }

    /**
     * Ask a running VM's agent whether it answers, and its guest whether it still holds its
     * secret ({@link InstanceSecret#GUEST_CHECK}), within {@link #PROBE_LIMIT}. A probe cut off
     * there, one that printed more than isx reads, or one that exited above 0 is warned of and is
     * not taken for an agent that does not answer: the agent ran it, and a restart would end
     * whatever the guest is doing because of one command its root controls. Only an exec that
     * could not run (an exit code of -1, or a thrown {@link IncusException}) is the agent down.
     */
    static AgentProbe probeAgent(IncusClient incus, InstanceName name, JqValue instance, Output out) {
        var generation = instance.path("config").pathText(Metadata.INSTANCE_PROOF_ID, "");
        try {
            var result = GuestExec.in(incus, name.value()).within(PROBE_LIMIT)
                    .root("sh", "-c", InstanceSecret.GUEST_CHECK + "\n" + InstanceSecret.generationCheck(generation))
                    .capture(GUEST_OUTPUT_BYTES).orThrow();
            if (result.exitCode() < 0) return AgentProbe.DOWN;
            if (result.success()) return new AgentProbe(result.stdout().forParsing(), false);
            // Each of the probe's two lines ends with a command that succeeds ("true", or the echo
            // after a grep), so only a guest that changed its shell exits otherwise
            out.warn(probeInconclusive(name, format("exited %s", number(result.exitCode()))), probeInconclusiveAdvice(name));
            return AgentProbe.INCONCLUSIVE;
        } catch (ExecTimeLimitException e) {
            // Given up on (finished() false) as well: a child the guest's root left holding the
            // output keeps the operation open after the kill, so it is no sign of a dead agent
            out.warn(probeInconclusive(name, format("did not finish within %s s", number(PROBE_LIMIT.toSeconds()))),
                    probeInconclusiveAdvice(name));
            return AgentProbe.INCONCLUSIVE;
        } catch (ExecOutputTooLargeException e) {
            out.warn(probeInconclusive(name, literal("printed more than isx reads from it")), probeInconclusiveAdvice(name));
            return AgentProbe.INCONCLUSIVE;
        } catch (RuntimeException agentDown) {
            return AgentProbe.DOWN;
        }
    }

    /** The warning for a probe whose answer could not be read: {@code what} the command did. */
    static TerminalText probeInconclusive(InstanceName name, TerminalText what) {
        return format("Could not check that %s is connected to the host's accounts: a command isx ran in it %s",
                name, what);
    }

    static TerminalText probeInconclusiveAdvice(InstanceName name) {
        return format("If its tools cannot use them, stop it with 'isx stop %s', and 'isx shell %s' starts it connected.",
                name, name);
    }

    /**
     * Start an instance, falling back once if IP spoofing protection is what stops it.
     *
     * <p>Setting {@code security.ipv4_filtering} <em>succeeds</em> on a host that cannot enforce
     * it; the failure only appears when the instance starts and Incus tries to install the
     * per-NIC rules ("The kernel doesn't support the ebtables 'filter' table" on xtables, the
     * equivalent nft error otherwise). Without this, such a host would accept every branch and
     * then be unable to start any of them -- a working setup broken by a hardening step.
     *
     * <p>The fallback drops the setting, says plainly what is no longer enforced, and starts.
     * An instance that works without separation beats an instance that does not work, but the
     * user has to know which one they have.
     *
     * <p>Package-private, as {@link #prepareForStart} is: code outside {@code lifecycle} starts an
     * existing instance through {@link #startForUse} (a template through {@link #startTemplate}),
     * so it cannot skip the re-arm before this.
     * The other public paths here that start one ({@code RuntimeSetup.prefetchAndStart},
     * {@code BuildAccounts.start}) start an instance just created, which has it set already.
     */
    static void startInstance(IncusClient incus, InstanceName name) {
        startInstance(incus, name, BuildOutput.bound());
    }

    /**
     * As above, reporting the loss of protection to {@code out} rather than stderr: the output its
     * caller was given, which is the TUI's warning log when the TUI starts while it owns the terminal.
     */
    static void startInstance(IncusClient incus, InstanceName name, Output out) {
        // Each fallback is taken at most once, so a start that fails on the DNF cache and then on
        // IP filtering, or the other way round, still gets both
        boolean droppedCache = false, droppedFiltering = false;
        while (true) {
            try {
                incus.start(name.value());
                return;
            } catch (RuntimeException e) {
                // The shared DNF cache only saves downloads: a start Incus failed on it goes on without it (#2817)
                if (!droppedCache && DnfCacheDevice.failedStart(e)) {
                    if (!DnfCacheDevice.dropAfterFailedStart(incus, name.value(), e, out)) throw e;
                    droppedCache = true;
                } else if (!droppedFiltering && InstanceNetwork.looksLikeIpFilteringFailure(e)) {
                    if (!InstanceNetwork.disableIpFiltering(incus, name, out)) throw e;
                    droppedFiltering = true;
                } else {
                    throw e;
                }
            }
        }
    }

    public static void tagMetadata(IncusClient incus, String name, String type, String parent) {
        incus.configSetAll(name, Map.of(
                Metadata.TYPE, type,
                Metadata.PARENT, parent,
                Metadata.CREATED, Metadata.now()));
    }

    /**
     * Remove host-side integration for a destroyed or renamed instance, reporting to {@code out}
     * a git remote it could not clean up. The progress (each remote removed) stays unsaid, as it
     * always was, under the caller's live step. Returns the host tools the instance was removed
     * from ({@link HostIntegration#destroyedAll}), which a caller may say once its step has ended.
     */
    public static List<String> removeHostIntegration(InstanceName name, Output out) {
        AutoRemoteService.removeRemotes(name.value(), Output.diagnosticsTo(text -> out.warn(lines(text))));
        SshKeyManager.cleanupInstance(name);
        ZmxSocketForward.cleanup(name, out);
        return HostIntegration.destroyedAll(name, out);
    }

    /**
     * Repair an existing, stopped instance before starting it. Every path that starts one for use
     * (the {@code isx shell}/{@code run} prep, the TUI, {@link #ensureReady}, VM agent recovery)
     * goes through here, so a repair placed here reaches all of them. Package-private, so code
     * outside {@code lifecycle} cannot prepare and start by hand and has to call
     * {@link #startForUse}, which carries it (#907).
     *
     * <ul>
     *   <li>Host-side devices: a host-resource source that has disappeared and a missing zmx socket
     *       directory otherwise fail Incus start validation with {@code Missing source path}.</li>
     *   <li>IP spoofing protection ({@link InstanceNetwork#rearmIpFiltering}): turned back on where it is off.</li>
     *   <li>A proxy-only instance's host ACL ({@link ProxyOnlyAcl#enforce}): put in force where it is
     *       missing, or the start is refused.</li>
     *   <li>An airgapped instance's masks ({@link AirgapGuard#enforce}): a network device it gained
     *       is masked, and passthrough hardware refuses the start.</li>
     * </ul>
     */
    static void prepareForStart(IncusClient incus, InstanceName name) {
        prepareForStart(incus, name, BuildOutput.bound());
    }

    /**
     * As above, reporting each device it removes to {@code out}. The TUI starts instances while it
     * owns the terminal, where stderr would be drawn over and lost, so it passes its warning log.
     */
    static void prepareForStart(IncusClient incus, InstanceName name, Output out) {
        // All repairs read the same instance, so fetch it once: start has to
        // stay as cheap as it was before the repairs existed.
        prepareForStart(incus, name, incus.instanceMetadata(name.value()), out);
    }

    /** {@link #prepareForStart(IncusClient, InstanceName, Output)} with the instance already read. */
    static void prepareForStart(IncusClient incus, InstanceName name, JqValue instance,
                                                  Output out) {
        HostResourceSetup.removeStaleDevices(incus, name, instance, out);
        removeStaleInbox(incus, name, instance, out);
        restoreInbox(incus, name.value(), instance, out);
        ZmxSocketForward.ensureHostDirForStart(incus, name, instance, out);
        InstanceNetwork.rearmIpFiltering(incus, name, instance, out);
        enforceNetworkMode(incus, name, instance, out);
    }

    /**
     * Hold the instance to its network mode before it is used: the proxy-only ACL
     * ({@link ProxyOnlyAcl#enforce}) or the airgap masks ({@link AirgapGuard#enforce}). Every path
     * that starts or uses an instance calls this, never one of them alone.
     */
    private static void enforceNetworkMode(IncusClient incus, InstanceName name, JqValue instance, Output out) {
        ProxyOnlyAcl.enforce(incus, name, instance, out);
        AirgapGuard.enforce(incus, name, instance, out);
    }

    /**
     * Removes the {@code --inbox} device when its host directory is gone (#854), which would
     * otherwise fail Incus start validation with {@code Missing source path}. The inbox is not a
     * host resource, so {@link HostResourceSetup#removeStaleDevices} never sees it. The user asked
     * for this mount, so its source is kept ({@link Metadata#INBOX_SOURCE}) and dropping it is
     * announced; the first start that finds the directory back mounts it again. isx does that
     * step itself: the macOS host has no {@code incus} CLI to re-add a device with (#1139).
     */
    static void removeStaleInbox(IncusClient incus, InstanceName name, JqValue instance, Output out) {
        var source = IncusClient.deviceSource(instance, INBOX_DEVICE);
        if (source.isEmpty()) return;
        var hostPath = HostResourceSetup.hostPathOfDeviceSource(source);
        if (hostPath == null || Files.isDirectory(hostPath)) return;
        incus.updateFresh(name.value(), new InstanceUpdate().removeDevice(INBOX_DEVICE).config(Metadata.INBOX_SOURCE, source));
        out.warn(format("The inbox %s is no longer on the host, so %s starts without ~/inbox.", line(hostPath), name),
                format("When the directory is back, the next start of %s mounts it again.", name));
    }

    /**
     * Mount the inbox {@link #removeStaleInbox} removed, once its directory is back. Given the
     * same instance read, it skips one that still has the device, so also one removed by this start.
     * It says so on the same output: the remembered path may name a different directory by now, and
     * a mount into the guest is never silent.
     */
    static void restoreInbox(IncusClient incus, String name, JqValue instance, Output out) {
        var source = instance.path("config").path(Metadata.INBOX_SOURCE).asText("");
        if (source.isEmpty() || !IncusClient.deviceSource(instance, INBOX_DEVICE).isEmpty()) return;
        var hostPath = HostResourceSetup.hostPathOfDeviceSource(source);
        if (hostPath == null || !Files.isDirectory(hostPath)) return;
        incus.updateFresh(name, new InstanceUpdate().unset(Metadata.INBOX_SOURCE)
                .replaceDevice(INBOX_DEVICE, INBOX_SHARE, Map.of("type", "disk", "source", source, "path", INBOX_PATH, "readonly", "true")));
        // A warning, not a note: a note is not kept off a terminal, and a mount is never silent
        out.warn(format("The inbox %s is back, so it is mounted again at ~/inbox, read-only.", line(hostPath)));
    }

    static final String INBOX_DEVICE = "inbox";

    static final HostShare INBOX_SHARE = HostShare.withAny("a person names the directory for this instance, read-only");
    static final String INBOX_PATH = "/home/agentuser/inbox";

    private static volatile String cachedUid;

    /**
     * The uid isx runs as. On Linux it comes from {@code /proc/self/status}, without the
     * {@code id -u} process the start and shell paths would otherwise pay for (#1804).
     * Cached lazily at runtime so native-image build never bakes the builder's uid.
     */
    public static String getUid() {
        var cached = cachedUid;
        if (cached != null) return cached;
        var resolved = resolveUid();
        cachedUid = resolved;
        return resolved;
    }

    /** How long {@code id -u} may take: it prints one number. */
    private static final Duration UID_LIMIT = Duration.ofSeconds(5);
    /** The most of {@code id -u}'s answer kept: one number. */
    private static final int UID_OUTPUT = 4096;

    private static String resolveUid() {
        if (!Platform.isMacOS()) {
            var uid = effectiveUid(Path.of("/proc/self/status"));
            if (uid != null) return uid;
        }
        // stdout alone: a line on stderr must not turn the uid into the fallback
        if (!(Subprocess.command(List.of("id", "-u")).timeout(UID_LIMIT).noInput().capture(UID_OUTPUT, 0).run()
                instanceof Subprocess.Outcome.Exited exited)) return "1000";
        var output = exited.out().stdout().forParsing().strip();
        if (exited.code() != 0 || output.isEmpty() || !output.chars().allMatch(Character::isDigit)) {
            return "1000";
        }
        return output;
    }

    /**
     * The effective uid, what {@code id -u} prints, from the {@code Uid:} line of
     * {@code /proc/self/status} (real, effective, saved, filesystem); null when
     * it cannot be read. Unlike the owner of {@code /proc/self}, it stays right
     * for a non-dumpable process.
     */
    public static String effectiveUid(Path status) {
        // Latin-1: the Name: line above is the comm, any bytes a process gave itself
        try (var lines = Files.lines(status, StandardCharsets.ISO_8859_1)) {
            return lines.filter(l -> l.startsWith("Uid:"))
                    .map(l -> WHITESPACE.split(l.substring(4).strip()))
                    .filter(f -> f.length >= 2 && !f[1].isEmpty() && f[1].chars().allMatch(Character::isDigit))
                    .map(f -> f[1])
                    .findFirst().orElse(null);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }
}
