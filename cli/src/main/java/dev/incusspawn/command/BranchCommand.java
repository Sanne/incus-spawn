package dev.incusspawn.command;

import dev.incusspawn.util.TerminalText;
import dev.incusspawn.RuntimeServices;
import dev.incusspawn.config.CredentialCheck;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.McpScope;
import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.config.ProjectConfig;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.DiskHint;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.incus.PoolSpace;
import dev.incusspawn.lifecycle.BranchFlow;
import dev.incusspawn.lifecycle.HostIntegration;
import dev.incusspawn.lifecycle.RuntimeSetup;
import dev.incusspawn.lifecycle.TemplateLock;
import dev.incusspawn.lifecycle.ZmxSocketForward;
import dev.incusspawn.proxy.ProxyConfig;
import dev.incusspawn.ssh.SshKeyManager;
import dev.incusspawn.tool.ActionResolver;
import dev.incusspawn.tool.ShellMenu;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Headless;
import dev.incusspawn.util.HostLock;
import dev.incusspawn.util.OutputFormat;
import io.hyperfoil.tools.jjq.value.JqValue;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Argument;
import org.aesh.command.option.Option;
import org.aesh.command.option.OptionList;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;

@CommandDefinition(
        name = "branch",
        description = "Create an instance from a template or another instance",
        generateHelp = true
)
public class BranchCommand extends BaseCommand {

    @Argument(description = "Name for the new instance", required = true)
    String name;

    @Option(name = "from", completer = Completers.Source.class, description = "Template or instance to copy (default: the template this project's incus-spawn.yaml names)")
    String source;

    @Option(name = "gui", description = "Enable GUI passthrough (Wayland + GPU + audio); "
            + "the default for a container template with 'gui: true', from a Wayland session", hasValue = false)
    boolean gui;

    @Option(name = "no-gui", description = "Disable GUI passthrough even if the template has 'gui: true'", hasValue = false)
    boolean noGui;

    @Option(name = "kvm", description = "Enable nested virtualization: the instance gets /dev/kvm", hasValue = false)
    boolean kvm;

    @Option(name = "no-kvm", description = "Disable nested virtualization, even if the template was built with 'type: kvm'", hasValue = false)
    boolean noKvm;

    @Option(name = "airgap", description = "Run the instance without any network (NICs and outbound proxy devices masked, pci/usb passthrough refused)", hasValue = false)
    boolean airgap;

    @Option(name = "proxy-only", description = "Restrict the instance's network to the isx proxy and DNS", hasValue = false)
    boolean proxyOnly;

    @Option(name = "inbox", completer = Completers.HostPath.class, description = "Host directory to mount read-only at /home/agentuser/inbox")
    Path inbox;

    @Option(name = "cpu", description = "CPU core limit; any count from 1 up to the host's CPUs (default: unlimited for a container; for a VM the host's CPUs minus 2, at most 8, and on a hybrid host at most its top tier's physical cores)")
    Integer cpuLimit;

    @Option(name = "memory", description = "Memory limit, e.g. '8GB' or '50%' (default: 80% of host RAM for a container, on macOS of the VM's, and it may also swap; for a VM 25% of it, between 4GiB and 16GiB, raised to what a trusted template's tools need, at most 60%)")
    String memoryLimit;

    @Option(name = "disk", description = "Disk size limit (default: 100GB, a ceiling, not space taken up front)")
    String diskLimit;

    @Option(name = "no-start", description = "Create the instance without starting it", hasValue = false)
    boolean noStart;

    @Option(name = "shell", description = "Open a plain shell instead of running the default action", hasValue = false)
    boolean shell;

    @Option(name = "mcp-client", description = "Let this instance drive isx over MCP, at https://"
            + ProxyConfig.MCP_DOMAIN + "/mcp, as a coordinating agent; the default when the template enables it in the 'coordinator:' section of its definition."
            + " Never inherited by its copies.",
            hasValue = false)
    boolean mcpClient;

    @Option(name = "no-mcp-client", description = "Do not let this instance drive isx over MCP, even if the template"
            + " makes coordinators by default", hasValue = false)
    boolean noMcpClient;

    @Option(name = "owner", description = "The external tool that controls this instance's lifecycle,"
            + " such as orca. Never inherited by its copies.")
    String owner;

    @Option(name = "owner-id", description = "The owner's own handle for this instance, such as an"
            + " orchestrator's workspace id (needs --owner)")
    String ownerId;

    @Option(name = "purpose", description = "What this instance is for, in a line of text, shown by isx list and the TUI."
            + " Change it later with isx purpose. Never inherited by its copies.")
    String purpose;

    @OptionList(name = "account", completer = Completers.Account.class,
            description = "Credential account to use, as <namespace>=<account> "
                    + "(e.g. claude=work). Repeatable; overrides the template's choice.")
    List<String> accounts;

    // Output for scripts (#1036): see OutputFormat for what plain and json promise.
    @Option(name = "format", completer = Completers.Format.class, description = "Output format: table (default), plain or json. plain prints"
            + " only the new instance's name, json adds how to reach it, and both send progress to stderr and do not open a shell")
    String format;

    /** Package-private so a test can drive {@link #create(String)} against a fake daemon. */
    IncusClient incus;

    /** A branch {@link #create} made, and what opening its shell needs. */
    record Created(String source, BranchFlow.Preflight preflight,
                           RuntimeSetup.RuntimeConfig prefetched, McpScope mcpScope,
                           HostIntegration.Pending integrations) {}

    @Override
    protected CommandResult doExecute() throws Exception {
        var outputFormat = OutputFormat.parse(format);
        this.incus = RuntimeServices.incus();

        if (outputFormat != OutputFormat.TABLE) {
            // A script captures the new name, so stdout holds only that, and no shell is opened.
            // create has registered the instance with the host's tools, as for every branch without a shell
            var created = withStdoutOnStderr(() -> create());
            if (created == null) return CommandResult.valueOf(1);
            // plain stays the name alone, which name=$(isx branch ... --format=plain) captures
            outputFormat.printOne(BuildOutput.results(), outputFormat == OutputFormat.JSON
                    ? record(name, owner, ownerId, reach(name, created.preflight().sourceInstance()),
                            created.preflight().request().grantsMcpClient(), created.mcpScope())
                    : record(name));
            return CommandResult.SUCCESS;
        }

        var created = create();
        if (created == null) return CommandResult.valueOf(1);
        try {
            return openShell(created);
        } finally {
            // After the shell, which does not wait for herdr, hc or Rex (#3376): what they said
            // is printed once the person is back, and none of their host commands is cut off
            created.integrations().finish(BuildOutput.bound());
        }
    }

    /** Whether a shell follows the branch, which then does not wait for its host integrations. */
    private boolean opensShell() {
        return !noStart && OutputFormat.parse(format) == OutputFormat.TABLE && IncusClient.hasTerminal();
    }

    /** What follows a branch made at a terminal: the shell, or why there is none. */
    private CommandResult openShell(Created created) {
        if (noStart) {
            diskHint(created, false);
            return CommandResult.SUCCESS;
        }
        var box = InstanceName.of(name);
        if (!IncusClient.hasTerminal()) {
            // The branch is done; only the shell needs a terminal (#1027).
            BuildOutput.step(format("isx did not open a shell, since this is not a terminal. From a terminal: isx shell %s", box));
            return CommandResult.SUCCESS;
        }

        var preflight = created.preflight();
        var shellPrep = created.prefetched().toShellPrep();
        // The tools preflight read, so the branch does not scan their directories again (#3374)
        var resolver = new ActionResolver(incus, preflight.tools(),
                RuntimeServices.toolSetups(), preflight.defs());
        if (!shell) {
            var defaultCmd = resolver.defaultCommandForBranch(preflight.template(), preflight.sourceInstance());
            if (defaultCmd != null) {
                shellPrep = shellPrep.withActionCommand(defaultCmd);
            }
        }
        // From the instance read before its start: its static address, and no request of its own
        var prefetched = created.prefetched();
        var menu = resolver.shellMenu(name, prefetched.instance(), prefetched.templateName(), prefetched.workdir());
        var through = ZmxSocketForward.interactiveShell(incus, box, "agentuser", shellPrep, menu);
        // After the shell, which an action clears the screen for, so the person sees it
        diskHint(created, true);
        ShellFarewell.say(box, through);
        return CommandResult.SUCCESS;
    }

    /**
     * Names {@code isx overview} when the pool is filling (#2563), at most once a day unless the
     * level rises, and only to a person at a terminal: never under {@code --format}, never headless.
     * With {@code --no-start} it takes the pool as preflight read it, milliseconds before. After a
     * shell, which may have run for hours, it reads the pool again, whatever preflight read, and
     * shows nothing when that read fails. The listing it counts is read only when the hint shows.
     */
    void diskHint(Created created, boolean afterShell) {
        diskHint(created, incus, afterShell);
    }

    /** {@link #diskHint(Created, boolean)} on a given Incus client, for tests. */
    void diskHint(Created created, IncusClient incus, boolean afterShell) {
        if (Headless.active() || !interactive()) return;
        var preflight = created.preflight();
        var enabled = preflight.settings().diskHintEnabled();
        var stamp = dev.incusspawn.Environment.diskHintFile();
        var now = now();
        var usage = preflight.poolUsage();
        if (afterShell) {
            if (!DiskHint.mayBeDue(enabled, stamp, now)) return;
            usage = PoolSpace.read(incus, IncusClient.rootDiskPoolFromDevices(preflight.sourceInstance().path("expanded_devices")));
        }
        if (!DiskHint.due(usage, enabled, stamp, now)) return;
        int instances = 0, stopped = 0;
        try {
            for (var i : InstanceListing.collectEntries(incus.listJsonConfig())) {
                // Templates, a project's and one mid-rebuild included, and kept failed builds are
                // not instances a person branched
                if (Metadata.TYPE_BASE.equals(i.type()) || Metadata.TYPE_PROJECT.equals(i.type())
                        || Metadata.TYPE_FAILED_BUILD.equals(i.type())
                        || i.name().endsWith(BuildCommand.REBUILDING_SUFFIX)) continue;
                instances++;
                if ("Stopped".equalsIgnoreCase(i.status())) stopped++;
            }
        } catch (RuntimeException e) {
            return;
        }
        DiskHint.lines(usage, instances, stopped).forEach(hint -> BuildOutput.note(lines(hint)));
        DiskHint.shown(stamp, usage.level(), now);
    }

    /** Whether a person is at the terminal; overridden by tests. */
    boolean interactive() {
        return IncusClient.hasTerminal();
    }

    /** The time the hint is stamped with; overridden by tests. */
    java.time.Instant now() {
        return java.time.Instant.now();
    }

    /**
     * The fields of {@code isx branch --format=plain|json}: the new name alone, so that
     * {@code name=$(isx branch ... --format=plain)} captures it. Add to the end, never rename.
     */
    static Map<String, Object> record(String name) {
        var record = new LinkedHashMap<String, Object>();
        record.put("name", name);
        return record;
    }

    /**
     * The fields of {@code isx branch --format=json}: {@link #record(String)}'s, then who controls
     * the instance and how a program reaches it over SSH (#1720), so one call gives an
     * orchestrator what it needs, then whether it is a coordinator and what it may control (#1812;
     * null when mcp.yaml could not be read). Add to the end, never rename.
     */
    static Map<String, Object> record(String name, String owner, String ownerId, Reach reach,
                                      boolean mcpClient, McpScope mcpScope) {
        var record = record(name);
        record.put("owner", owner);
        record.put("owner_id", ownerId);
        var ssh = reach.ssh();
        record.put("ssh_host", ssh == null ? null : name);
        record.put("ssh_user", ssh == null ? null : SshKeyManager.USER);
        record.put("ssh_port", ssh == null ? null : 22);
        record.put("ssh_identity_file", ssh == null ? null : ssh.identityFile());
        record.put("ssh_proxy_command", ssh == null ? null : ssh.proxyCommand());
        record.put("project_root", reach.projectRoot());
        record.put("mcp_client", mcpClient);
        record.put("mcp_scope", mcpScope == null ? null : mcpScope.templates());
        return record;
    }

    /**
     * How a program reaches a branch of {@code source}: over SSH when its template set up sshd (the
     * key is made on the first start of such an instance, a --no-start branch's included), through
     * the ProxyCommand that starts a stopped instance first, and
     * in the directory a shell opens in. Read from the source as preflight read it, which the copy
     * carries: no request of its own.
     */
    record Reach(Ssh ssh, String projectRoot) {}

    /** The SSH half of {@link Reach}: null when the instance cannot be reached over SSH. */
    record Ssh(String identityFile, String proxyCommand) {}

    static Reach reach(String name, io.hyperfoil.tools.jjq.value.JqValue source) {
        return reach(name, source, BranchCommand::ensureSshKey);
    }

    /** {@link #reach(String, io.hyperfoil.tools.jjq.value.JqValue)}, with what makes the managed key exist. */
    static Reach reach(String name, io.hyperfoil.tools.jjq.value.JqValue source, java.util.function.BooleanSupplier keyExists) {
        // The key named is the one a start authorizes in the instance; it must exist when it is named,
        // a --no-start branch's included, or the field would point at nothing
        var ssh = RuntimeSetup.hasSshCapability(source) && keyExists.getAsBoolean()
                ? new Ssh(dev.incusspawn.Environment.sshKeyFile().toString(), SshKeyManager.proxyCommand(name, true))
                : null;
        var workdir = source.path("config").pathText(Metadata.WORKDIR, "");
        return new Reach(ssh, workdir.isBlank() ? ShellMenu.DEFAULT_WORKDIR : workdir);
    }

    /** Make isx's SSH key exist; false, said as a warning, when it cannot be made. */
    private static boolean ensureSshKey() {
        try {
            SshKeyManager.ensureKeyPairExists();
            return true;
        } catch (RuntimeException e) {
            BuildOutput.warn(format("isx could not make its SSH key, so the ssh_ fields are null: %s", lines(e.getMessage())));
            return false;
        }
    }

    /** What the copy request stamps for {@code --owner} and {@code --owner-id}; BranchFlow adds the MCP grant. */
    private Map<String, String> stamps() {
        var stamps = new LinkedHashMap<String, String>();
        if (owner != null) stamps.put(Metadata.OWNER, owner);
        if (ownerId != null) stamps.put(Metadata.OWNER_ID, ownerId);
        if (purpose != null) stamps.put(Metadata.PURPOSE, purpose.strip());
        return stamps;
    }

    /** Create (and unless {@code --no-start}, start) the branch; {@code null} once the error is reported. */
    private Created create() {
        var ownerProblem = Metadata.ownerProblem(owner, ownerId);
        if (ownerProblem != null) {
            BuildOutput.error(lines(ownerProblem));
            return null;
        }
        if (purpose != null) {
            var purposeProblem = Metadata.purposeProblem(purpose);
            if (purposeProblem != null) {
                BuildOutput.error(format("--purpose: %s.", lines(purposeProblem)));
                return null;
            }
        }
        if (!validateOptions()) return null;
        var named = source != null ? source : detectSource();
        if (named == null) return null;
        return create(named);
    }

    /** {@link #create()} from the source it named, read once here for the whole preflight. */
    Created create(String named) {
        return create(named, true);
    }

    private Created create(String named, boolean mayBuild) {
        if (!validateOptions()) return null;
        // From the lookup through the branch's start, so a rebuild cannot swap the template away meanwhile (#1212)
        try (var held = TemplateLock.reading(named, BuildOutput.bound())) {
            var sourceInstance = incus.instanceMetadataOrThrow(named);
            if (sourceInstance != null) {
                if (source == null) {
                    BuildOutput.step(format("Branching from %s, which this project's incus-spawn.yaml names", line(named)));
                }
                return createFromSource(named, sourceInstance);
            }
        } catch (HostLock.HostLockException e) {
            BuildOutput.error(lines(failure(e)));
            return null;
        }
        // Release TemplateLock.reading before prompting or building, since BuildCommand takes the exclusive swap lock.
        if (handleMissingSource(named, mayBuild)) {
            return create(named, false);
        }
        return null;
    }

    private boolean validateOptions() {
        if (airgap && proxyOnly) {
            BuildOutput.error("--airgap and --proxy-only are mutually exclusive.");
            return false;
        }
        var unreachable = mcpClient ? BranchFlow.mcpClientUnreachable(networkMode()) : null;
        if (unreachable != null) {
            BuildOutput.error(format("%s; --mcp-client needs --proxy-only or full network.", lines(unreachable)));
            return false;
        }
        if (gui && noGui) {
            BuildOutput.error("--gui and --no-gui are mutually exclusive.");
            return false;
        }
        if (mcpClient && noMcpClient) {
            BuildOutput.error("--mcp-client and --no-mcp-client are mutually exclusive.");
            return false;
        }
        var kvmProblem = BranchFlow.kvmUnsupportedOnMacOs(kvm);
        if (kvmProblem != null) {
            BuildOutput.error(lines(kvmProblem));
            return false;
        }
        return true;
    }

    private NetworkMode networkMode() {
        return airgap ? NetworkMode.AIRGAP : proxyOnly ? NetworkMode.PROXY_ONLY : NetworkMode.FULL;
    }

    private Created createFromSource(String named, JqValue sourceInstance) {
        Boolean guiChoice = gui ? Boolean.TRUE : noGui ? Boolean.FALSE : null;
        Boolean kvmChoice = kvm ? Boolean.TRUE : noKvm ? Boolean.FALSE : null;
        var request = new BranchFlow.Request(named, name, guiChoice, kvmChoice, networkMode(),
                inbox, cpuLimit, memoryLimit, diskLimit, accounts, !noStart,
                stamps(), mcpClient ? Boolean.TRUE : noMcpClient ? Boolean.FALSE : null);

        BranchFlow.Preflight preflight;
        try {
            // The branch's one read of config.yaml: its definitions, preflight and start take it (#3374)
            var settings = SpawnConfig.load();
            preflight = BranchFlow.preflight(incus, request, loadDefinitions(settings), asksForAccounts() ? new BranchFlow.MissingAccounts() {
                @Override
                public boolean ask(String template, List<CredentialCheck.Missing> missing) {
                    return askForMissing(template, missing);
                }

                @Override
                public boolean warnedOfClassicToken() {
                    return warnedOfClassicToken;
                }
            } : null, sourceInstance, null, settings);
        } catch (BranchFlow.BranchException e) {
            if (!e.reported()) BuildOutput.error(lines(failure(e)));
            return null;
        }

        BranchFlow.Created branch = null;
        McpScope mcpScope = null;
        var box = InstanceName.of(name);
        try (var block = BuildOutput.branchHeader(box.shown(), InstanceName.of(named).shown())) {
            try {
                branch = BranchFlow.createHoldingIntegrations(incus, preflight);
            } catch (BranchFlow.BranchException e) {
                if (!e.reported()) BuildOutput.error(lines(failure(e)));
                return null;
            }

            if (preflight.request().grantsMcpClient()) {
                mcpScope = McpClientGrant.scope(preflight);
                McpClientGrant.reportScope(mcpScope);
                if (!noStart) McpClientGrant.check(incus, box);
            }
            // With no shell to open, what the start left running is reported in the branch's own block
            if (!opensShell()) branch.integrations().finish(BuildOutput.bound());
            block.success(format("%s ready", box));
        } catch (RuntimeException | Error e) {
            // A failure after the branch: what the integrations said still reaches the person
            if (branch != null) branch.integrations().finish(BuildOutput.bound());
            throw e;
        }
        return new Created(named, preflight, branch.runtime(), mcpScope, branch.integrations());
    }

    /** Who asks for the accounts a branch lacks: init's credential steps, at a terminal; overridden by tests. */
    InitCommand accountSetup() {
        return new InitCommand();
    }

    /** Where interactive yes/no prompts are read from; overridden by tests. */
    Prompts prompts() {
        return Prompts.terminal();
    }

    /** Template definitions visible to this branch; overridden by tests. */
    Map<String, ImageDef> loadDefinitions(SpawnConfig settings) {
        return ImageDef.loadAll(settings.getSearchPaths());
    }

    /** The build run when a person asks to build an unbuilt template first; overridden by tests. */
    BuildCommand newBuild() {
        return new BuildCommand();
    }

    /** Build {@code template} before branching from it; true when the build succeeded. */
    boolean buildTemplate(String template) {
        var build = newBuild();
        build.names = List.of(template);
        try {
            return build.doExecute().getResultValue() == 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            BuildOutput.abandonStep();
            BuildOutput.error(lines(failure(e)));
            return false;
        } finally {
            BuildOutput.abandonStep();
        }
    }

    /**
     * Whether this command may prompt a person at a terminal: never when a script reads the
     * answer ({@code --format}) or another tool drives the instance ({@code --owner}), which must
     * fail fast rather than wait at a question on the terminal they run in.
     */
    private boolean canPrompt() {
        return owner == null && OutputFormat.parse(format) == OutputFormat.TABLE;
    }

    /** Whether a missing account is asked for. */
    private boolean asksForAccounts() {
        return canPrompt() && accountSetup().prompts() != null;
    }

    /**
     * Asks, at a terminal, for the accounts {@code template} needs and lacks, before the branch
     * is refused for them (#2405): whether any was set up. Without one nothing is asked.
     */
    boolean askForMissing(String template, List<CredentialCheck.Missing> missing) {
        var needing = new LinkedHashMap<CredentialCheck.Missing, List<String>>();
        missing.forEach(credential -> needing.put(credential, List.of(template)));
        var setup = accountSetup();
        try {
            return setup.askForMissing(needing);
        } catch (Exception e) {
            BuildOutput.warn(format("Account setup failed: %s", lines(e.getMessage())),
                    TerminalText.literal("'isx account add' sets the account up later."));
            // Something may have been written before it failed, and the check says what is still missing
            return true;
        } finally {
            warnedOfClassicToken |= setup.credentials.warnedOfClassicToken;
        }
    }

    /** Whether the GitHub step {@link #askForMissing} ran warned of the classic token it saved. */
    private boolean warnedOfClassicToken;

    /**
     * Explains why {@code named} was not found in Incus, or offers to build it first when it is a
     * defined template and {@code mayBuild} is true. Returns {@code true} only when a build ran
     * and succeeded so the caller should re-acquire the template lock and branch from it.
     */
    private boolean handleMissingSource(String named, boolean mayBuild) {
        var shown = line(named);
        if (source == null) {
            BuildOutput.error(format("this project's incus-spawn.yaml names '%s', which is not built.", shown),
                    format("'isx project create %s' builds it.", shown));
            return false;
        }
        if (!loadDefinitions(SpawnConfig.load()).containsKey(named)) {
            BuildOutput.error(format("no template or instance named '%s' found to branch from.", shown),
                    TerminalText.literal("Run 'isx list' to see available instances, or 'isx templates' to see templates."));
            return false;
        }
        if (!mayBuild) {
            reportNotBuilt(shown);
            return false;
        }
        var prompts = canPrompt() ? prompts() : null;
        if (prompts == null) {
            reportNotBuilt(shown);
            return false;
        }
        // Fail before building if the target instance name is one Incus refuses, or already taken.
        var nameProblem = InstanceName.problem(name);
        if (nameProblem != null) {
            BuildOutput.error(lines(nameProblem));
            return false;
        }
        if (incus.exists(name)) {
            BuildOutput.error(format("an instance named '%s' already exists.", line(name)));
            return false;
        }
        prompts.say("Template '" + shown.text() + "' is not built yet.");
        if (!askYesNo(prompts, "Build '" + shown.text() + "' first and branch '" + line(name).text() + "' from it?", true)) {
            BuildOutput.step(format("Cancelled. Run 'isx build %s' to build it first.", shown));
            return false;
        }
        return buildTemplate(named);
    }

    private static void reportNotBuilt(TerminalText shown) {
        BuildOutput.error(format("template '%s' is not built yet.", shown),
                format("Run 'isx build %s' to build it first.", shown));
    }

    /** The source the incus-spawn.yaml in the working directory names, or null once that is reported. */
    private String detectSource() {
        var projectConfig = ProjectConfig.findInDirectory(Path.of("."));
        if (projectConfig != null && projectConfig.getName() != null) {
            return projectConfig.getName();
        }

        List<String> built = null;
        try {
            built = InstanceListing.builtTemplates(incus.listJsonConfig()).stream()
                    .map(TemplateStaleness.Built::name).toList();
        } catch (dev.incusspawn.incus.IncusException e) {
            // The error stands without the list: it is advice, not the failure
        }
        reportNoSource(built);
        return null;
    }

    /**
     * Why there is nothing to branch from, and what there is: the built templates, when Incus could
     * say ({@code built} is null when it could not), else how to build the first (#1441).
     */
    static void reportNoSource(List<String> built) {
        var details = new ArrayList<TerminalText>();
        details.add(TerminalText.literal("Usage: isx branch <name> --from <template>"));
        if (built != null) {
            details.add(built.isEmpty()
                    ? TerminalText.literal("No template is built yet: 'isx build tpl-minimal' builds the base one, and 'isx templates list' lists the others.")
                    : format("Built templates: %s.", line(String.join(", ", built))));
        }
        BuildOutput.error(TerminalText.literal("no --from given, and no incus-spawn.yaml (a project's definition) in this directory names a template."),
                details.toArray(TerminalText[]::new));
    }
}
