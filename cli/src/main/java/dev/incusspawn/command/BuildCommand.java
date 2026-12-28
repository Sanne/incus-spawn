package dev.incusspawn.command;

import dev.incusspawn.config.Printed;
import dev.incusspawn.incus.HostShare;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.TerminalText;
import io.hyperfoil.tools.jjq.value.JqValue;
import dev.incusspawn.BuildInfo;
import dev.incusspawn.ClientLog;
import dev.incusspawn.Environment;
import dev.incusspawn.baseimage.BaseImageReleases;
import dev.incusspawn.config.BuildSource;
import dev.incusspawn.config.HostResourceSetup;
import dev.incusspawn.config.AccountSelection;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.AccountWarnings;
import dev.incusspawn.config.CredentialCheck;
import dev.incusspawn.config.ScrubbedText;
import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.CommandLog;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.InstanceStatus;
import dev.incusspawn.incus.PoolSpace;
import dev.incusspawn.incus.IncusDiagnostics;
import dev.incusspawn.Platform;
import dev.incusspawn.incus.HostSideStartFailure;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.LeftoverVm;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.incus.ResourceLimits;
import dev.incusspawn.incus.VmAgentFailure;
import dev.incusspawn.lifecycle.AgentGitIdentity;
import dev.incusspawn.lifecycle.BuildAccounts;
import dev.incusspawn.lifecycle.DnfCacheDevice;
import dev.incusspawn.lifecycle.HostSideStart;
import dev.incusspawn.lifecycle.InstanceLifecycle;
import dev.incusspawn.lifecycle.InstanceNetwork;
import dev.incusspawn.lifecycle.TemplateLock;
import dev.incusspawn.proxy.CertificateAuthority;
import dev.incusspawn.proxy.ProxyConfig;
import dev.incusspawn.proxy.ProxyHealthCheck;
import dev.incusspawn.proxy.ProxyService;

import dev.incusspawn.tool.DownloadCache;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.tool.ToolVerifier;
import dev.incusspawn.tool.YamlToolSetup;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.RuntimeServices;
import dev.incusspawn.command.BuildProgress.StepProgress;
import dev.incusspawn.command.BuildProgress.TransferProgress;
import dev.incusspawn.command.BuildTools.ResolvedTool;
import dev.incusspawn.command.BuildTools.ToolResolution;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Arguments;
import org.aesh.command.option.Option;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static dev.incusspawn.command.BuildTools.computeToolFingerprints;
import static dev.incusspawn.command.BuildProgress.dnfCommand;
import static dev.incusspawn.command.BuildProgress.formatDuration;
import static dev.incusspawn.command.BuildProgress.runDnf;
import static dev.incusspawn.command.BuildProgress.runLiveStep;
import static dev.incusspawn.command.BuildProgress.runWithSpinner;
import static dev.incusspawn.command.BuildProgress.stepFrom;
import static dev.incusspawn.command.GuestProvisioning.assertGuestSelinuxNotEnforcing;
import static dev.incusspawn.command.GuestProvisioning.disableGuestSelinux;
import static dev.incusspawn.command.GuestProvisioning.enablePackageRepos;
import static dev.incusspawn.command.GuestProvisioning.expandHome;
import static dev.incusspawn.command.GuestProvisioning.installAllPackages;
import static dev.incusspawn.command.GuestProvisioning.maskServices;
import static dev.incusspawn.command.GuestProvisioning.refreshInheritedTools;
import static dev.incusspawn.command.GuestProvisioning.removePackages;
import static dev.incusspawn.command.GuestProvisioning.runToolSetup;
import static dev.incusspawn.command.GuestProvisioning.updateAntigravityTrust;
import static dev.incusspawn.command.GuestProvisioning.updateClaudeJsonTrust;
import static dev.incusspawn.command.GuestProvisioning.updateCodexTrust;
import static dev.incusspawn.command.GuestProvisioning.verifyTools;
import static dev.incusspawn.command.GuestProvisioning.warnDnfCacheUnavailable;
import static dev.incusspawn.command.GuestProvisioning.writeAgentContext;
import static dev.incusspawn.command.GuestProvisioning.writeEnvFile;
import static dev.incusspawn.command.SkillInstaller.installSkills;
import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.literal;
import static dev.incusspawn.util.TerminalText.lines;


@CommandDefinition(
        name = "build",
        description = "Build or rebuild templates",
        generateHelp = true
)
public class BuildCommand extends BaseCommand {

    @Arguments(completer = Completers.Template.class, description = "Names of the templates to build, such as tpl-minimal my-template")
    List<String> names;

    @Option(name = "all", hasValue = false, description = "Rebuild every defined template")
    boolean all;

    @Option(name = "out-of-sync", hasValue = false, description = "Rebuild the templates that are out of date: their definition or isx changed, or their parent was rebuilt, since they were built")
    boolean outOfSync;

    @Option(name = "with-parents", hasValue = false, description = "Rebuild the templates and all their parents, even those that are up to date, a shared parent once")
    boolean withParents;

    @Option(name = "with-descendants", hasValue = false, description = "Rebuild the templates and every template built on them")
    boolean withDescendants;

    @Option(name = "missing", hasValue = false, description = "Build the templates that are not built yet, and leave the others as they are")
    boolean missing;

    @Option(name = "skip-missing-accounts", hasValue = false, description = "With --all, --missing or --out-of-sync: skip each template that selects an account this host does not have, and the templates built on it, and build the rest")
    boolean skipMissingAccounts;

    @Option(name = "type", description = "Build them as a container, vm or kvm, whatever their definitions say")
    InstanceType type;

    @Option(name = "yes", hasValue = false, description = "Build without asking first")
    boolean yes;

    @Option(name = "skip-git-refresh", hasValue = false, description = "Does nothing; kept so that older scripts still run")
    boolean skipGitRefresh;

    @Option(name = "verbose", hasValue = false, description = "Show every command the definitions ran, with its output, once each template is built, and how long each repository took to prepare")
    boolean verbose;

    IncusClient incus;
    ToolDefLoader toolDefLoader;
    // The built-in tools in isx's code, set here rather than in doExecute, so a build driven by a test has them too
    Iterable<ToolSetup> toolSetups = RuntimeServices.toolSetups();

    /**
     * Prompt the user for confirmation unless {@code --yes} was passed.
     * Returns {@code true} if the operation should proceed, {@code false} if
     * the user declined. When there is no interactive console the prompt is
     * skipped and {@code true} is returned (non-interactive CI behaviour).
     */
    private boolean confirm(String prompt, TerminalText unchanged) {
        if (yes) return true;
        var prompts = prompts();
        if (prompts == null) return true;
        if (!askYesNo(prompts, prompt, false)) {
            BuildOutput.step(format("Cancelled. %s", unchanged));
            return false;
        }
        return true;
    }

    /** Where confirmations are read from; overridden by tests. */
    Prompts prompts() {
        return Prompts.terminal();
    }

    public static final String REBUILDING_SUFFIX = "-rebuilding";

    /** What a failed build is kept as, after its template's name ({@link #promoteToFailedInstance}). */
    public static final String FAILED_BUILD_SUFFIX = "-" + Metadata.TYPE_FAILED_BUILD;

    /**
     * The longest template name that can be built: it is built as {@code <name>-rebuilding} first.
     * A failed build of a name too long to be kept as {@code <name>-failed-build} stays under that
     * name instead (#3224), so no template that built before cannot be built now.
     */
    static final int MAX_TEMPLATE_NAME_LENGTH = InstanceName.MAX_LENGTH - REBUILDING_SUFFIX.length();

    /**
     * Why {@code name} cannot be a template's that isx builds, as words that follow the name, or null
     * when it can: not a name Incus accepts, too long for the
     * names its build works under, or ending as one of them does, which listings, {@code isx clean}
     * and {@code isx update-all} would take for a build's own instance (#3224).
     */
    static String templateNameProblem(String name) {
        if (name.length() > MAX_TEMPLATE_NAME_LENGTH) {
            return "is too long to build: it is built as '<name>" + REBUILDING_SUFFIX + "' first, and Incus allows "
                    + InstanceName.MAX_LENGTH + " characters, so a template name may have at most " + MAX_TEMPLATE_NAME_LENGTH;
        }
        for (var suffix : List.of(REBUILDING_SUFFIX, FAILED_BUILD_SUFFIX)) {
            if (name.endsWith(suffix)) {
                return "cannot be built: a name ending in '" + suffix + "' is one isx gives a build's own instance";
            }
        }
        // A definition's name was checked when it loaded; a project's reaches a build as it was typed
        if (!InstanceName.isValid(name)) return "is not a name Incus accepts for an instance (" + InstanceName.RULE + ")";
        return null;
    }

    /** True once it has said why {@code name} cannot be built ({@link #templateNameProblem}). */
    static boolean reportUnbuildableName(String name) {
        var problem = templateNameProblem(name);
        if (problem == null) return false;
        BuildOutput.error(format("'%s' %s.", line(name), lines(problem)), TerminalText.literal("Rename the template."));
        return true;
    }

    /**
     * The instance named {@code name} as one read returns it, or null when there is none or Incus
     * did not answer, as {@link IncusClient#deleteIfExists} reads it: a name still held then fails the copy.
     */
    static io.hyperfoil.tools.jjq.value.JqValue holderOf(IncusClient incus, String name) {
        var meta = incus.instanceMetadata(name);
        return dev.incusspawn.config.Jjq.isMissing(meta) ? null : meta;
    }

    /** Delete the instance named {@code name} only when a build, an update or a project create made it under that name. */
    static void deleteIfMadeByBuild(IncusClient incus, String name) {
        var holder = holderOf(incus, name);
        if (holder != null && Metadata.madeByBuild(name, key -> holder.path("config").pathText(key, null))) {
            incus.delete(name, true, holder);
        }
    }

    /**
     * True once it has said that {@code name}, which a build, an update or a project create of
     * {@code template} works under, is held by an instance that work did not make (#3224): it
     * would otherwise be deleted as what an earlier run left. {@code holder} is that instance as
     * Incus returned it, null when there is none.
     */
    static boolean reportNameHeld(InstanceName template, InstanceName name, io.hyperfoil.tools.jjq.value.JqValue holder) {
        if (holder == null || Metadata.madeByBuild(name.value(), key -> holder.path("config").pathText(key, null))) return false;
        var shown = name.shown();
        BuildOutput.error(format("The instance %s has the name isx works under to build %s, and isx did not make it there.",
                        shown, template),
                format("Rename it, or 'isx destroy %s' if you no longer need it, then try again.", shown));
        return true;
    }
    private static final String INBOX_FAILURE_PATH = "/home/agentuser/inbox/BUILD_FAILURE.txt";

    private int buildIndex;
    private int buildTotal;
    private volatile boolean savedFailureSummary;
    private volatile boolean savedHostReport;
    /** Whether a failure names the workshop that can fix it: not from a review whose workshop is still open. */
    boolean suggestWorkshop = true;
    /** The templates a workshop can change whose build failed here and left a failure report, in build order. */
    final Set<String> reportedFailures = new LinkedHashSet<>();

    /**
     * A running build; {@code removeDevices} takes its host resources off before it is kept, whoever
     * fails it, and answers the devices it left attached.
     */
    record ActiveBuild(String tempName, String canonicalName, MachineType machineType, Exception cause,
                       FailureHandling failure, Supplier<List<String>> removeDevices) {
        ActiveBuild(String tempName, String canonicalName, MachineType machineType, Supplier<List<String>> removeDevices) {
            this(tempName, canonicalName, machineType, null, new FailureHandling(), removeDevices);
        }

        /** The same build, failed by {@code e}: its failure is still handled once. */
        ActiveBuild failedBy(Exception e) {
            return new ActiveBuild(tempName, canonicalName, machineType, e, failure, removeDevices);
        }
    }

    /**
     * Who reports and keeps a failed build: the first of the build's thread and the exit hook to
     * claim it (#3137). A SIGTERM mid-build fails the build both ways at once, and two handlers
     * racing to keep one instance told the person contradictory things.
     */
    static final class FailureHandling {
        private final AtomicReference<Thread> owner = new AtomicReference<>();
        private final CountDownLatch handled = new CountDownLatch(1);

        /** Whether the calling thread now owns the failure; false when another path does, or it already does. */
        boolean claim() {
            return owner.compareAndSet(null, Thread.currentThread());
        }

        /** Whether another thread already owns the failure. */
        boolean claimedElsewhere() {
            var current = owner.get();
            return current != null && current != Thread.currentThread();
        }

        void done() {
            handled.countDown();
        }

        /**
         * Waits for another thread's handling to end, so the exit does not cut the keeping of the
         * failed build short; at most {@code limit}, since a wedged Incus must not hold the exit.
         * False when the other thread had not finished by then.
         */
        boolean awaitOtherOwner(Duration limit) {
            if (!claimedElsewhere()) return true;
            try {
                return handled.await(limit.toMillis(), TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    /** How long the exit hook waits for the build's thread to finish keeping its failed build. */
    static final Duration FAILURE_HANDLING_WAIT = Duration.ofSeconds(30);
    volatile ActiveBuild activeBuild;

    /** Templates whose build failed in this invocation, so a later target built on them is skipped. */
    private final Set<String> failedInRun = new LinkedHashSet<>();
    /**
     * Templates this invocation built and put in place, a parent it built first included. One whose
     * rebuild the person declined is not among them, though the command then succeeds.
     */
    final Set<String> builtInRun = new LinkedHashSet<>();
    /** Building several targets, whose run names every failure once, at its end. */
    private boolean severalTargets;

    /** The user accepted a batch rebuild up front, which covers replacing each existing image. */
    private boolean batchConfirmed;
    /** Deprecated templates this run already warned about: a chain of builds names each once. */
    private final Set<String> warnedDeprecated = new HashSet<>();

    /** The base image each tracked root resolved to this invocation (avoids re-fetching). */
    private final Map<String, BaseImage> trackedBaseImages = new HashMap<>();

    /** On exit mid-build (Ctrl-C): report the build that was running and keep it for inspection. */
    void reportInterruptedBuild() {
        var build = activeBuild;
        if (build != null) {
            // Read once: the hook's thread races the next template's build resetting it
            var log = buildLog;
            if (log != null) log.close();
            failBuild(build, "Build interrupted for " + shown(build.canonicalName()), build.cause());
            // The build's thread got there first: its report stands, and the exit waits for it
            if (!build.failure().awaitOtherOwner(FAILURE_HANDLING_WAIT)) {
                // The build's thread may have renamed it part way, so both names are given
                var name = line(build.canonicalName());
                BuildOutput.warn(format("isx is exiting before it has finished keeping the failed build of %s.", name),
                        format("It may be left as %s or as %s-failed-build: 'isx list' shows which,"
                                + " and 'isx destroy <name>' deletes it.", line(build.tempName()), name));
            }
        }
    }

    /**
     * The running build's record of the commands its definitions declared (#1742), from the moment
     * the build goes ahead; kept after {@link #endBuildLog} for the failure report to point at.
     */
    private volatile BuildLog buildLog;

    /** Where a build container records the commands its definitions declared. */
    CommandLog commandLog() {
        return buildLog == null ? CommandLog.NONE : buildLog;
    }

    /** Closes the build's log, and with {@code --verbose} shows what it holds. */
    private void endBuildLog() {
        var log = buildLog;
        if (log == null) return;
        log.close();
        var lines = log.lines();
        if (lines.isEmpty()) return;
        var shownLines = new ArrayList<TerminalText>(lines.size() + 3);
        var saved = log.savedFile();
        var empty = TerminalText.literal("");
        shownLines.addAll(List.of(empty, saved == null ? TerminalText.literal("Commands the definitions ran:")
                : format("Commands the definitions ran, also kept in %s:", line(saved)), empty));
        shownLines.addAll(lines);
        BuildOutput.frame(shownLines.toArray(TerminalText[]::new));
    }

    private void buildDone(Output.Block block, InstanceName name) {
        block.success(format("%s built", name));
    }

    /** The Incus a build talks to; a test's build answers its own. */
    IncusClient incusClient() {
        return RuntimeServices.incus();
    }

    /** Fails the build unless the proxy answers, since the bridge's DNS sends the build's traffic to it; a test's build has none. */
    void requireProxy() {
        if (!proxyServes()) throw new BuildFailedException();
    }

    /** Whether the proxy answers, after warning why not; a test's proxy is whatever the test says. */
    boolean proxyServes() {
        return ProxyHealthCheck.checkOrWarn(incus);
    }

    /** {@link #requireProxy()} when the bridge's DNS sends intercepted domains to the proxy, before any build of a run asks or starts. */
    private void requireProxyIfIntercepted() {
        var dnsOverrides = ProxyConfig.getDnsOverrides(incus);
        if (!dnsOverrides.isEmpty() && dnsOverrides.contains("address=/")) requireProxy();
    }

    /** Whether isx is set up to build, running {@code isx init} first when it is not; a test's build is. */
    boolean requireInit() {
        return InitCommand.requireInit();
    }

    /** The hook that reports a build the JVM's exit interrupts, registered only while {@link #doExecute} runs. */
    Thread shutdownHook;

    @Override
    protected CommandResult doExecute() throws Exception {
        this.incus = incusClient();
        this.toolDefLoader = RuntimeServices.toolDefLoader();
        this.prefetchDownloads = true;
        if (!requireInit()) return CommandResult.valueOf(1);
        buildTotal = 1;
        buildIndex = 1;

        shutdownHook = new Thread(this::reportInterruptedBuild);
        Runtime.getRuntime().addShutdownHook(shutdownHook);
        try {
            // Re-read tool defs from disk before resolving/stamping. The loader is a
            // process-lifetime singleton; when a build is triggered in-process from the TUI it
            // would otherwise reuse the cached tools and stamp a definition-sha that no longer
            // matches the on-disk YAML. Runs before conflicts()/find() and before addFallbacks().
            toolDefLoader.reload();
            var loaded = ImageDef.loadAllWithConflicts();
            var toolConflicts = toolDefLoader.conflicts();
            if (!loaded.conflicts().isEmpty() || !toolConflicts.isEmpty()) {
                // A blank detail between conflicts, as the blank line between them was
                var messages = new ArrayList<TerminalText>();
                for (var conflict : loaded.conflicts()) {
                    if (!messages.isEmpty()) messages.add(TerminalText.literal(""));
                    conflict.message().lines().forEach(said -> messages.add(line(said)));
                }
                for (var conflict : toolConflicts) {
                    if (!messages.isEmpty()) messages.add(TerminalText.literal(""));
                    conflict.message().lines().forEach(said -> messages.add(line(said)));
                }
                BuildOutput.error(TerminalText.literal("Cannot build: definitions have conflicting names."), messages.toArray(TerminalText[]::new));
                return CommandResult.valueOf(1);
            }
            // A definition that failed to parse, or whose name or parent no instance can have, was
            // skipped with a warning above. Its name is unknown or unusable, so building anyway
            // could silently use something else in its place, such as a lower layer's definition of
            // the same name. Refuse, even for targets that look unrelated.
            var unparsable = new ArrayList<>(loaded.parseFailures());
            unparsable.addAll(toolDefLoader.parseFailures());
            var parseError = unparsableDefinitionsError(unparsable);
            if (parseError != null) {
                errorOfLines(parseError);
                return CommandResult.valueOf(1);
            }
            var defs = loaded.defs();

            // Only definitions read from disk, whatever a build does to the map it is handed
            var loadedDefs = Map.copyOf(defs);
            // At a terminal one Ctrl+C may be a copy (Ctrl+Shift+C), so a running build waits for a second
            try (var ignored = BuildInterrupt.atTerminal() ? BuildInterrupt.install(() -> activeBuild != null) : null) {
                var result = dispatch(defs);
                if (result.equals(CommandResult.SUCCESS)) syncDefaultActions(loadedDefs);
                return result;
            } catch (BuildFailedException e) {
                // Templates this build skipped or had already promoted are still worth syncing
                syncDefaultActions(loadedDefs);
                return CommandResult.valueOf(1);
            }
        } finally {
            try {
                Runtime.getRuntime().removeShutdownHook(shutdownHook);
            } catch (IllegalStateException ignored) {}
        }
    }

    CommandResult dispatch(Map<String, ImageDef> defs) {
        var names = this.names == null ? List.<String>of() : this.names.stream().distinct().toList();
        // A template built by name, or a batch grown from one, keeps refusing a missing account (#2345)
        if (skipMissingAccounts && (withParents || withDescendants || !(all || missing || outOfSync))) {
            BuildOutput.error("--skip-missing-accounts works only with --all, --missing or --out-of-sync.",
                    "A template named on the command line is refused while an account it pins is not configured.");
            return CommandResult.valueOf(1);
        }
        if (withParents || withDescendants) {
            if (names.isEmpty()) {
                var flag = TerminalText.literal(withParents ? "--with-parents" : "--with-descendants");
                BuildOutput.error(format("%s needs a template to start from.", flag),
                        format("Usage: isx build <template-name>... %s", flag));
                return CommandResult.valueOf(1);
            }
            if (refuseMissingDefinitions(names, defs)) return CommandResult.valueOf(1);
            var targets = definitionsOf(names, defs);
            if (targets == null) return CommandResult.valueOf(1);
            if (withParents) buildWithParents(targets, defs);
            else buildWithDescendants(targets, defs);
            return CommandResult.SUCCESS;
        }
        if (missing) {
            buildMissing(defs);
            return CommandResult.SUCCESS;
        }
        if (outOfSync) {
            buildAll(defs, true);
            return CommandResult.SUCCESS;
        }
        if (all) {
            buildAll(defs, false);
            return CommandResult.SUCCESS;
        }

        if (names.isEmpty()) {
            BuildOutput.error(TerminalText.literal("give the name of a template to build."),
                    TerminalText.literal("Usage: isx build <template>...  or  isx build --all"),
                    format("Defined templates: %s", line(String.join(", ", defs.keySet()))));
            return CommandResult.valueOf(1);
        }

        if (refuseMissingDefinitions(names, defs)) return CommandResult.valueOf(1);
        var targets = definitionsOf(names, defs);
        if (targets == null) return CommandResult.valueOf(1);
        // buildChain may rebuild any ancestor that turns out to be missing or outdated
        var chains = new ArrayList<String>();
        var seen = new HashSet<String>();
        for (var target : targets) collectAllRecursive(target, defs, chains, seen);
        requireKnownTools(targets.stream().map(ImageDef::getName).toList(), defs);
        // Asked once a build goes ahead: a template that exists asks "Rebuild <name>?" first
        if (preflightBeforeConfirm(chains, defs)) pendingAccountAsk = () -> warnUnbranchable(chains, defs);
        build(parentsFirst(targets, defs), defs);
        return CommandResult.SUCCESS;
    }

    /**
     * {@code targets} with each one's ancestors among them moved before it: built in the order
     * named, a child would be copied from its parent's build before the one that follows.
     */
    static List<ImageDef> parentsFirst(List<ImageDef> targets, Map<String, ImageDef> defs) {
        var named = targets.stream().map(ImageDef::getName).collect(Collectors.toSet());
        var ordered = new LinkedHashSet<ImageDef>();
        for (var target : targets) {
            for (var def : ImageDef.chain(target, defs)) {
                if (named.contains(def.getName())) ordered.add(def);
            }
        }
        return List.copyOf(ordered);
    }

    /**
     * Whether any of {@code names} is a built template with no loaded definition, which it has then
     * refused with why, naming any unknown name among the others too. Such a template is never
     * rebuilt from its build-source stamp (#2057): that is the definition as it was, which no file
     * says any more.
     */
    private boolean refuseMissingDefinitions(List<String> names, Map<String, ImageDef> defs) {
        var missing = new ArrayList<MissingDefinition>();
        for (var name : names) {
            if (defs.containsKey(name) || !incus.exists(name)) continue;
            var why = MissingDefinition.of(name, incus.configGet(name, Metadata.BUILD_SOURCE), defs);
            if (why != null) missing.add(why);
        }
        if (missing.isEmpty()) return false;
        for (var why : missing) {
            BuildOutput.error(format("Cannot build %s: no definition of that name is loaded", line(why.template())),
                    format("It was built from a definition that is not here: %s.", lines(why.reason())), lines(why.advice()));
        }
        // Any unknown name among the others is named too; a list with either builds nothing
        var built = missing.stream().map(MissingDefinition::template).collect(Collectors.toSet());
        definitionsOf(names.stream().filter(n -> !built.contains(n)).toList(), defs);
        return true;
    }

    /**
     * The definitions of {@code names}, in order, or {@code null} after naming every unknown
     * one: a list with an unknown name builds nothing, not the names before it.
     */
    private static List<ImageDef> definitionsOf(List<String> names, Map<String, ImageDef> defs) {
        var unknown = names.stream().filter(n -> !defs.containsKey(n)).toList();
        if (unknown.isEmpty()) return names.stream().map(defs::get).toList();
        BuildOutput.error(format(unknown.size() == 1 ? "no template named %s is defined." : "no templates named %s are defined.",
                        line(OutputFormat.andList(unknown))),
                format("Defined templates: %s", line(String.join(", ", defs.keySet()))));
        return null;
    }

    /** The refusal for definition files that failed to load, or null when there are none. */
    static String unparsableDefinitionsError(List<Path> files) {
        if (files.isEmpty()) return null;
        var sb = new StringBuilder("Cannot build: ")
                .append(files.size() == 1
                        ? "a definition file could not be loaded"
                        : files.size() + " definition files could not be loaded")
                .append(" (see the error above):\n");
        for (var file : files) {
            // A cloned repository names the files in its .incus-spawn/ (#1228).
            sb.append("• ").append(shown(file.toString())).append('\n');
        }
        return sb.append("Fix the file, or move it out of the definitions directory.").toString();
    }

    /**
     * Rebuild templates.
     * @param outdatedOnly if true, only rebuild outdated/missing templates; if false, rebuild all
     */
    private void buildAll(Map<String, ImageDef> defs, boolean outdatedOnly) {
        // Identify which images are parents of other images
        var parentNames = defs.values().stream()
                .filter(d -> !d.isRoot())
                .map(ImageDef::getParent)
                .collect(Collectors.toSet());

        // Leaf images = images that no other image references as parent
        var leaves = defs.values().stream()
                .filter(d -> !parentNames.contains(d.getName()))
                .toList();

        // Collect templates to rebuild (in build order: parents before children)
        var templatesToRebuild = new ArrayList<String>();
        var seen = new LinkedHashSet<String>();
        collectTemplatesToRebuild(leaves, defs, templatesToRebuild, seen, incus, toolDefLoader, outdatedOnly);

        if (templatesToRebuild.isEmpty()) {
            BuildOutput.step("All templates are up to date");
            return;
        }
        var skipped = skippedForAccounts(templatesToRebuild, defs);
        templatesToRebuild.removeAll(skipped);
        if (templatesToRebuild.isEmpty()) return;
        requireKnownTools(templatesToRebuild, defs);
        var askAfter = preflightBeforeConfirm(templatesToRebuild, defs);
        // A batch never reaches build(), whose check this is (#2789)
        requireProxyIfIntercepted();

        if (!confirmBatch(TerminalText.literal(outdatedOnly ? "Out of date, to rebuild: " : "Will rebuild, in this order: "),
                templatesToRebuild, defs)) return;
        if (askAfter) warnUnbranchable(templatesToRebuild, defs);

        rebuildAll(templatesToRebuild, defs);
    }

    /**
     * Ask once for a whole batch, after showing everything a per-template prompt would have:
     * which images exist and will be replaced, and which tools their rebuild drops (#911).
     */
    private boolean confirmBatch(TerminalText heading, List<String> templates, Map<String, ImageDef> defs) {
        BuildOutput.step(TerminalText.concat(heading, line(String.join(", ", templates))));
        var existing = templates.stream().filter(incus::exists).toList();
        if (!yes && !existing.isEmpty()) {
            BuildOutput.step(format(existing.size() == 1
                    ? "%s is built already. A new build replaces it only if it succeeds."
                    : "%s are built already. A new build replaces each only if it succeeds.", line(OutputFormat.andList(existing))));
        }
        for (var name : existing) {
            warnDroppedTools(name, defs.get(name), defs);
        }
        var one = templates.size() == 1;
        if (!confirm("Build " + (one ? "it?" : "them?"),
                one ? format("%s stays as it was.", line(templates.getFirst())) : TerminalText.literal("The templates stay as they were."))) return false;
        batchConfirmed = true;
        return true;
    }

    /**
     * Build all templates with atomic per-template swaps. Each template is built
     * with a temporary name and promoted to the canonical name immediately on
     * success. This means child templates always copy from the already-promoted
     * parent. If a build fails, the remaining templates (which depend on it) are
     * skipped — their originals are preserved since they were never touched.
     */
    private void rebuildAll(List<String> templates, Map<String, ImageDef> defs) {
        var failedBuilds = new HashSet<String>();
        buildTotal = templates.size();
        buildIndex = 0;

        try {
            for (var templateName : templates) {
                buildIndex++;
                var imageDef = defs.get(templateName);
                if (imageDef == null) {
                    BuildOutput.error(format("template definition not found: %s", line(templateName)));
                    failedBuilds.add(templateName);
                    continue;
                }
                if (shouldSkipDueToFailedParent(imageDef, defs, failedBuilds)) {
                    try (var ignored = BuildOutput.buildHeader(line(templateName), buildIndex, buildTotal)) {
                        BuildOutput.step("Skipped: a template it is built on failed to build.");
                    }
                    failedBuilds.add(templateName);
                    continue;
                }

                try {
                    buildSingleImage(imageDef, defs);
                } catch (BuildFailedException e) {
                    failedBuilds.add(templateName);
                }
            }
        } finally {
            // The answer and the counter covered this batch only.
            batchConfirmed = false;
            buildTotal = 1;
            buildIndex = 1;
        }

        failedInRun.addAll(failedBuilds);
        if (severalTargets && !failedBuilds.isEmpty()) throw new BuildFailedException();
        failIfAny(failedBuilds);
    }

    /** End a run that left templates unbuilt by naming them, as a failed build. */
    static void failIfAny(Collection<String> failed) {
        if (failed.isEmpty()) return;
        BuildOutput.error(format("Some templates failed to build: %s", line(String.join(", ", failed))));
        throw new BuildFailedException();
    }

    /**
     * Collect templates to rebuild from a list of leaves, in build order (parents before children).
     * @param outdatedOnly if true, only collect outdated/missing templates; if false, collect all
     */
    private static void collectTemplatesToRebuild(List<ImageDef> leaves,
                                                   Map<String, ImageDef> defs,
                                                   List<String> result,
                                                   Set<String> seen,
                                                   IncusClient incus,
                                                   ToolDefLoader toolDefLoader,
                                                   boolean outdatedOnly) {
        if (outdatedOnly) {
            // Judged from one listing by the rules isx templates and the TUI apply (#1142); a
            // listing Incus cannot give is thrown, never taken for "nothing is built".
            var built = InstanceListing.builtTemplates(incus.listJsonConfig());
            var staleness = TemplateStaleness.assess(built, defs, Set.of(),
                    () -> TemplateStaleness.toolFingerprints(defs.values(), toolDefLoader),
                    BuildInfo.instance().version());
            // Every outdated template and everything copied from it, collected before any is ordered:
            // ordering while collecting built a child before a parent the walk reached later (#1150)
            var batch = new HashSet<String>();
            for (var template : defs.values()) {
                if (batch.contains(template.getName())) continue;
                var stale = staleness.get(template.getName());
                if (stale == null || stale.outOfSync()) {
                    batch.add(template.getName());
                    collectDescendants(template.getName(), defs, new ArrayList<>(), batch);
                }
            }
            var inBatch = new LinkedHashMap<String, ImageDef>();
            defs.forEach((name, def) -> { if (batch.contains(name)) inBatch.put(name, def); });
            for (var def : inBatch.values()) {
                collectAllRecursive(def, inBatch, result, seen);
            }
            // Tool parameters that no longer validate are thrown before anything is built, not halfway through
            for (var name : result) {
                try {
                    BuildTools.resolveTools(defs.get(name), toolDefLoader, true);
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException("Template '" + name + "': " + e.getMessage(), e);
                }
            }
        } else {
            for (var leaf : leaves) {
                collectAllRecursive(leaf, defs, result, seen);
            }
        }
    }

    public static void collectAllRecursive(ImageDef imageDef, Map<String, ImageDef> defs,
                                     List<String> result, Set<String> seen) {
        if (seen.contains(imageDef.getName())) return;
        // ImageDef.chain, root-first, stops at a parent cycle a merged build-source snapshot closed (#1443)
        for (var layer : ImageDef.chain(imageDef, defs)) {
            if (seen.add(layer.getName())) result.add(layer.getName());
        }
    }

    public static void collectDescendants(String parentName, Map<String, ImageDef> defs,
                                            List<String> result, Set<String> seen) {
        for (var def : defs.values()) {
            if (parentName.equals(def.getParent()) && seen.add(def.getName())) {
                result.add(def.getName());
                collectDescendants(def.getName(), defs, result, seen);
            }
        }
    }

    /**
     * Check if a template should be skipped because one of its ancestors failed to build.
     */
    boolean shouldSkipDueToFailedParent(ImageDef imageDef, Map<String, ImageDef> defs,
                                         Set<String> failedBuilds) {
        // Each layer's parent name, so a failed parent whose definition is missing still counts
        return ImageDef.chain(imageDef, defs).stream()
                .anyMatch(layer -> !layer.isRoot() && failedBuilds.contains(layer.getParent()));
    }

    /**
     * Build only templates that don't exist yet. Skips already-built
     * images without deleting them. Parents are built recursively if missing.
     */
    private void buildMissing(Map<String, ImageDef> defs) {
        var parentNames = defs.values().stream()
                .filter(d -> !d.isRoot())
                .map(ImageDef::getParent)
                .collect(Collectors.toSet());
        var missingLeaves = defs.values().stream()
                .filter(d -> !parentNames.contains(d.getName()))
                .filter(d -> !incus.exists(d.getName()))
                .toList();
        if (missingLeaves.isEmpty()) {
            reportNothingMissing(defs, parentNames);
            return;
        }
        var toCheck = new ArrayList<String>();
        var seen = new LinkedHashSet<String>();
        for (var leaf : missingLeaves) {
            collectAllRecursive(leaf, defs, toCheck, seen);
        }
        var skipped = skippedForAccounts(toCheck, defs);
        var targets = skipped.isEmpty() ? missingLeaves : withoutSkipped(missingLeaves, skipped, defs);
        toCheck.removeAll(skipped);
        requireKnownTools(targets.stream().map(ImageDef::getName).toList(), defs);
        // Asked once a build goes ahead: an outdated ancestor that exists asks "Build them?" first
        if (preflightBeforeConfirm(toCheck, defs)) pendingAccountAsk = () -> warnUnbranchable(toCheck, defs);
        build(targets, defs);
    }

    /**
     * What {@code --missing} says when it builds nothing: it used to print no line at all. A
     * parent that is not built is named, since {@code --missing} builds one only for a child.
     */
    private void reportNothingMissing(Map<String, ImageDef> defs, Set<String> parentNames) {
        // Every other template is a leaf, which buildMissing just found built: not asked again
        var unbuilt = defs.keySet().stream().filter(parentNames::contains).filter(name -> !incus.exists(name)).toList();
        if (unbuilt.isEmpty()) {
            BuildOutput.step("Every template is built already.");
            return;
        }
        BuildOutput.step("Every template at the end of a chain is built already.");
        BuildOutput.note(format(unbuilt.size() == 1
                ? "--missing builds a parent only for a template that is not built, so it leaves %s unbuilt. 'isx build %s' builds it."
                : "--missing builds a parent only for a template that is not built, so it leaves %s unbuilt. 'isx build %s' builds them.",
                line(OutputFormat.andList(unbuilt)), line(String.join(" ", unbuilt))));
    }

    /**
     * The targets of {@code --missing} once {@code skipped} is left out (#2345). Every leaf whose
     * chain holds a skipped template is skipped itself; a missing template above the skipped ones
     * that no other leaf builds becomes a target in its place, so it is built as {@code --all} would.
     */
    private List<ImageDef> withoutSkipped(List<ImageDef> leaves, Set<String> skipped, Map<String, ImageDef> defs) {
        var targets = new ArrayList<ImageDef>();
        var covered = new HashSet<String>();
        var dropped = new ArrayList<ImageDef>();
        for (var leaf : leaves) {
            if (skipped.contains(leaf.getName())) {
                dropped.add(leaf);
            } else {
                targets.add(leaf);
                ImageDef.chain(leaf, defs).forEach(layer -> covered.add(layer.getName()));
            }
        }
        // The deepest missing template above each dropped leaf's skipped ones, unless a kept leaf builds it
        var standIns = new LinkedHashMap<String, ImageDef>();
        for (var leaf : dropped) {
            var above = ImageDef.chain(leaf, defs).stream().takeWhile(l -> !skipped.contains(l.getName())).toList();
            for (var layer : above.reversed()) {
                if (covered.contains(layer.getName())) break;
                if (!incus.exists(layer.getName())) {
                    standIns.putIfAbsent(layer.getName(), layer);
                    break;
                }
            }
        }
        // One stand-in's chain builds another above it, which as a target of its own would be built twice
        var below = new HashSet<String>();
        standIns.values().forEach(t -> ImageDef.ancestors(t, defs).forEach(a -> below.add(a.getName())));
        standIns.values().stream().filter(t -> !below.contains(t.getName())).forEach(targets::add);
        return targets;
    }

    /**
     * Unconditionally rebuild templates and all their ancestors, as one batch: the union of
     * their chains, parents before children, so an ancestor they share is built once (#1130).
     */
    void buildWithParents(List<ImageDef> targets, Map<String, ImageDef> defs) {
        var chain = withParentsChain(targets, defs);
        requireKnownTools(chain, defs);
        var askAfter = preflightBeforeConfirm(chain, defs);
        requireProxyIfIntercepted();

        if (!confirmBatch(TerminalText.literal("Will rebuild, in this order: "), chain, defs)) return;
        if (askAfter) warnUnbranchable(chain, defs);

        rebuildAll(chain, defs);
    }

    /**
     * Unconditionally rebuild templates and all templates that inherit from them, as one batch.
     * A target that descends from another is reached through that one, so parents still come
     * before children whatever order the targets were named in.
     */
    void buildWithDescendants(List<ImageDef> targets, Map<String, ImageDef> defs) {
        var chain = withDescendantsChain(targets, defs);
        requireKnownTools(chain, defs);
        var askAfter = preflightBeforeConfirm(chain, defs);
        requireProxyIfIntercepted();

        if (!confirmBatch(TerminalText.literal("Will rebuild, in this order: "), chain, defs)) return;
        if (askAfter) warnUnbranchable(chain, defs);

        rebuildAll(chain, defs);
    }

    /** What {@code --with-parents} rebuilds for {@code targets}: their chains' union, parents first, each once. */
    public static List<String> withParentsChain(List<ImageDef> targets, Map<String, ImageDef> defs) {
        var chain = new ArrayList<String>();
        var seen = new LinkedHashSet<String>();
        for (var target : targets) {
            collectAllRecursive(target, defs, chain, seen);
        }
        return chain;
    }

    /** What {@code --with-descendants} rebuilds for {@code targets}: their subtrees' union, parents first, each once. */
    public static List<String> withDescendantsChain(List<ImageDef> targets, Map<String, ImageDef> defs) {
        var targetNames = targets.stream().map(ImageDef::getName).collect(Collectors.toSet());
        var chain = new ArrayList<String>();
        var seen = new LinkedHashSet<String>();
        for (var target : targets) {
            if (ImageDef.ancestors(target, defs).stream().anyMatch(a -> targetNames.contains(a.getName()))) continue;
            if (seen.add(target.getName())) chain.add(target.getName());
            collectDescendants(target.getName(), defs, chain, seen);
        }
        return chain;
    }

    /**
     * Build images one after the other, each after any of its parents that is missing or
     * outdated; a parent an earlier one rebuilt is current by then, so it is built once.
     */
    private void build(List<ImageDef> targets, Map<String, ImageDef> defs) {
        if (targets.isEmpty()) return;
        requireProxyIfIntercepted();

        if (targets.size() == 1) {
            buildChain(targets.getFirst(), defs);
            return;
        }
        // Like a batch, a failed target does not stop the others; one that inherits from a
        // template that failed in this run is skipped, since its build would use the old one.
        // The run ends naming every template it left unbuilt, a parent a chain failed on included.
        failedInRun.clear();
        severalTargets = true;
        try {
            buildEach(targets, defs);
        } finally {
            severalTargets = false;
        }
        failIfAny(failedInRun);
    }

    private void buildEach(List<ImageDef> targets, Map<String, ImageDef> defs) {
        for (var target : targets) {
            if (shouldSkipDueToFailedParent(target, defs, failedInRun)) {
                BuildOutput.step(format("Skipped %s: a template it is built on failed to build.", line(target.getName())));
                failedInRun.add(target.getName());
            } else {
                try {
                    buildChain(target, defs);
                } catch (BuildFailedException e) {
                    failedInRun.add(target.getName());
                }
            }
            // A built target's header opens with a blank line of its own; a skipped one's line
            // follows the output before it, as one more line of the run
        }
    }

    void buildChain(ImageDef imageDef, Map<String, ImageDef> defs) {
        var chain = new ArrayList<String>();
        collectParentsToBuild(imageDef, defs, chain);
        if (chain.isEmpty()) {
            buildSingleImage(imageDef, defs);
            return;
        }
        chain.add(imageDef.getName());
        // Before any of it is built: a child that cannot be built is no reason to rebuild its parents
        if (chain.stream().anyMatch(BuildCommand::reportUnbuildableName)) throw new BuildFailedException(imageDef.getName());
        // One question for the chain, not one per existing image (#1069). Like a single build,
        // a chain that replaces nothing does not ask. Each asked holding it, so one caught in
        // another isx's swap is not taken for missing and replaced without asking (#1212).
        if (chain.stream().anyMatch(this::existsHeld)
                && !confirmBatch(TerminalText.literal("Will build, in this order: "), chain, defs)) return;
        rebuildAll(chain, defs);
    }

    /** The missing or outdated ancestors {@code buildChain} builds first, parents before children. */
    private void collectParentsToBuild(ImageDef imageDef, Map<String, ImageDef> defs, List<String> chain) {
        var parents = new ArrayList<String>();
        var child = imageDef;
        // ImageDef.ancestors stops at a parent cycle a merged build-source snapshot closed (#1443)
        for (var parentDef : ImageDef.ancestors(imageDef, defs)) {
            // When the target type differs from the parent's resolved type
            // (e.g. building a VM from container parents), buildFromScratch
            // applies the entire ancestor chain from definitions alone —
            // parent Incus instances are not needed.
            if (effectiveMachineType(child) != effectiveMachineType(parentDef)
                    || !parentNeedsBuild(child.getName(), parentDef.getName(), parentDef)) {
                chain.addAll(parents.reversed());
                return;
            }
            parents.add(parentDef.getName());
            child = parentDef;
        }
        if (reportUndefinedParent(child, defs)) throw new BuildFailedException();
        chain.addAll(parents.reversed());
    }

    /**
     * Refuses a template whose parent has no definition, even when an instance of the parent's name
     * is left in Incus: a copy of it would lack whatever the parent's definition adds at build, such
     * as its accounts and environment. True once it has said why.
     */
    private static boolean reportUndefinedParent(ImageDef imageDef, Map<String, ImageDef> defs) {
        if (imageDef.isRoot() || defs.containsKey(imageDef.getParent())) return false;
        BuildOutput.error(format("%s is built on %s, and no template of that name is defined.",
                line(imageDef.getName()), line(imageDef.getParent())));
        return true;
    }

    private boolean existsHeld(String name) {
        try (var held = TemplateLock.reading(name, BuildOutput.bound())) {
            return incus.exists(name);
        }
    }

    /**
     * Whether the parent is missing or outdated, saying which. Asked holding the parent in place:
     * caught between the delete and the rename of another isx's rebuild, it would read as missing
     * and be rebuilt a second time, racing the first (#1212). Its own parent too: the outdated check
     * reads it, and one caught missing would make the parent look current.
     */
    boolean parentNeedsBuild(String childName, String parentName, ImageDef parentDef) {
        try (var parentHeld = TemplateLock.reading(parentName, BuildOutput.bound());
             var grandparentHeld = TemplateLock.reading(parentDef.getParent(), BuildOutput.bound())) {
            if (!incus.exists(parentName)) {
                BuildOutput.note(format("%s is built on %s, which is not built yet, so isx builds it first.", line(childName), line(parentName)));
                return true;
            }
            if (isImageOutdated(parentName, parentDef, incus, toolDefLoader)) {
                BuildOutput.note(format("%s is built on %s, which is out of date, so isx rebuilds it first.", line(childName), line(parentName)));
                return true;
            }
            return false;
        }
    }

    /**
     * Build a single image without checking or building parents.
     * Assumes parent is already built and up-to-date.
     * Builds with a temporary name and swaps atomically on success.
     */
    void buildSingleImage(ImageDef imageDef, Map<String, ImageDef> defs) {
        if (reportUnbuildableName(imageDef.getName())) throw new BuildFailedException(imageDef.getName());
        var canonicalName = InstanceName.of(imageDef.getName());
        var tempName = InstanceName.of(canonicalName + REBUILDING_SUFFIX);
        buildLog = null;  // the last template's: this one's opens once its build goes ahead

        try (var block = BuildOutput.buildHeader(canonicalName.shown(), buildIndex, buildTotal)) {
            // Here too: a batch (--with-parents, --with-descendants, --all) never asks collectParentsToBuild
            if (reportUndefinedParent(imageDef, defs)) throw new BuildFailedException(canonicalName.value());

            // Refuse before anything is created: the same check runs again when the resources are
            // applied, but by then the build container exists and the failure would leave it behind.
            try {
                HostResourceSetup.collectEffective(imageDef, defs);
                HostResourceSetup.requireConfinedBaseImages(imageDef, defs);
            } catch (HostResourceSetup.HostPathOutsideProjectException
                     | HostResourceSetup.ForbiddenMountTargetException e) {
                // Built with the template's text quoted safely; each line is made safe again as it
                // is printed, so nothing added to these messages later can slip through (#1228).
                errorOfLines(e.getMessage());
                throw new BuildFailedException(canonicalName.value());
            } catch (IllegalArgumentException e) {
                // Path.of's refusal quotes the raw path, whose line breaks must not read as isx's.
                BuildOutput.error(line(e.getMessage()));
                throw new BuildFailedException(canonicalName.value());
            }

            // Again here: an ancestor the run builds only because it is missing or outdated was not checked up front
            if (reportUnbuildableTools(List.of(imageDef), defs)) throw new BuildFailedException(canonicalName.value());

            if (reportStrandedStorage(incus, canonicalName, tempName.value())) throw new BuildFailedException(canonicalName.value());
            boolean vmByOption = imageDef.machineType() != MachineType.VM;
            if (reportNoVmSupport(incus, canonicalName, effectiveMachineType(imageDef), vmByOption)) {
                throw new BuildFailedException(canonicalName.value());
            }
            // Before Rebuild? and the account prompts, so nobody answers them for a build that is refused
            // (#2555, #2405). With a leftover under tempName the check waits for its delete in buildHeld:
            // its space would otherwise refuse the build that frees it
            var leftover = holderOf(incus, tempName.value());
            if (reportNameHeld(canonicalName, tempName, leftover)) throw new BuildFailedException(canonicalName.value());
            boolean poolJudged = leftover == null;
            if (poolJudged && reportPoolTooFull(incus, canonicalName)) {
                throw new BuildFailedException(canonicalName.value());
            }

            if (!batchConfirmed && incus.exists(canonicalName.value())) {
                if (!yes) {
                    BuildOutput.step(format("%s is built already. A new build replaces it only if it succeeds.", canonicalName));
                }
                warnDroppedTools(canonicalName.value(), imageDef, defs);
                if (!confirm("Rebuild " + canonicalName + "?", format("%s stays as it was.", canonicalName))) return;
            }
            askPendingAccounts();

            // Once the build is certain to go ahead: a refused or declined build built nothing on it
            warnDeprecated(imageDef, defs);
            // No other isx works under tempName meanwhile: each deletes what it finds there (#1760)
            var building = TemplateLock.building(canonicalName.value());
            if (building.isEmpty()) {
                BuildOutput.error(format("Another isx is building or updating %s.", canonicalName),
                        TerminalText.literal("Build it once that is done."));
                throw new BuildFailedException(canonicalName.value());
            }
            try (var held = building.get()) {
                buildHeld(block, imageDef, defs, canonicalName, tempName, poolJudged);
            }
        }
    }

    /**
     * {@link #buildSingleImage} once this process alone works under {@code tempName} ({@link TemplateLock#building}).
     * {@code poolJudged} says whether it already judged the pool, finding no leftover under {@code tempName}.
     */
    private void buildHeld(Output.Block block, ImageDef imageDef, Map<String, ImageDef> defs, InstanceName canonicalName, InstanceName tempName,
                           boolean poolJudged) {
        // What a build killed before its swap left behind. The pool is judged after its delete, or
        // a build killed once it filled the pool would refuse every retry (#2555); without one,
        // buildSingleImage judged it before its prompts. One it saw that is gone by now is judged here all the same.
        // Read again: what holds the name may have changed since buildSingleImage read it
        var held = holderOf(incus, tempName.value());
        if (reportNameHeld(canonicalName, tempName, held)) throw new BuildFailedException(canonicalName.value());
        boolean leftover = held != null;
        if (leftover) incus.delete(tempName.value(), true, held);
        if ((leftover || !poolJudged) && reportPoolTooFull(incus, canonicalName)) {
            throw new BuildFailedException(canonicalName.value());
        }
        var build = new ActiveBuild(tempName.value(), canonicalName.value(), effectiveMachineType(imageDef), () -> {
            try {
                var failedHostResources = HostResourceSetup.collectEffective(imageDef, defs);
                return HostResourceSetup.removeBuildDevices(incus, tempName.value(), failedHostResources);
            } catch (Exception ignored) {
                return List.<String>of();
            }
        });
        activeBuild = build;
        buildLog = BuildLog.open(canonicalName.value(), verbose);

        long referenced;
        try (var ahead = downloadsAhead(imageDef, defs, build.machineType())) {
            buildInto(imageDef, defs, tempName);

            // Measure the just-built template's referenced size BEFORE deleting the previous subvolume.
            // Deleting a btrfs subvolume marks the pool's qgroup accounting inconsistent, so an rfer read
            // taken after deleteIfExists (i.e. on every *rebuild*) can come back stale or zero — which
            // drops the stamp and collapses the TUI's per-template delta model to the fold fallback
            // (every template ~0, a shrunken base on the root). tempName's rfer is exactly what
            // canonicalName reports after the rename: rfer is per-subvolume, unaffected by renaming it or
            // by deleting a sibling subvolume.
            referenced = probeReferencedSize(incus, tempName.value());

            // The swap is part of the build: when it fails the build has not produced a template, so it
            // must go through the same report-and-promote path as any other failure.
            // Trusted inside the swap's lock: a branch or an isx mcp delegate waiting on this rebuild
            // copies the template only after, and would otherwise keep its taint for good
            TemplateLock.replace(incus, tempName.value(), canonicalName.value(), BuildOutput.bound(), () -> trustBuilt(incus, canonicalName));
            activeBuild = null;
            builtInRun.add(canonicalName.value());
            buildDone(block, canonicalName);
        } catch (Exception e) {
            BuildOutput.abandonStep();
            // Claimed first: when the exit hook owns the failure, its report stands and closed the log
            boolean owns = build.failure().claim();
            activeBuild = build.failedBy(e);
            if (owns) {
                try {
                    // Before the failure, so the failure stays the last thing the build says
                    endBuildLog();
                } finally {
                    // Whatever the log does, the failure is handled and the exit hook stops waiting
                    handleFailure(activeBuild, "Build failed for " + shown(canonicalName.value()) + ": " + e.getMessage(), e);
                    if (savedHostReport) {
                        // A workshop does not change a built-in parent this build made again, so its agent is not told to fix it
                        if (WorkshopFailure.workshopChanges(imageDef)) reportedFailures.add(canonicalName.value());
                        // The diagnostics said to free the pool: an agent cannot, and its instance would fill it further
                        if (suggestWorkshop && !diagnosedFullPool) WorkshopFailure.suggest(incus, imageDef, e);
                    }
                }
            } else {
                // The exit hook is keeping it: the next target must not start under its report
                build.failure().awaitOtherOwner(FAILURE_HANDLING_WAIT);
            }
            activeBuild = null;
            throw new BuildFailedException(canonicalName.value());
        }

        // Outside the try: the template is in place, so nothing here may fail its build
        endBuildLog();
        stampReferencedSize(incus, canonicalName.value(), referenced);
    }

    /** Whether a build fetches its layer's pinned tool downloads ahead: a real run's, never a test's. */
    boolean prefetchDownloads;

    /**
     * Start fetching this layer's pinned tool downloads while the build boots its instance and
     * installs packages (#2411's {@link dev.incusspawn.tool.BackgroundDownloads}), so a tool's
     * setup finds them in the cache. Planned here, on the build's thread, since the build's
     * {@link #toolDefLoader} is not safe to share. Every ancestor counts as built unless this
     * layer builds from scratch across a machine-type change (e.g. a VM built from container
     * parents), and the base image is left out: the build fetches it first thing.
     *
     * @return what to close once the layer is built, or null when nothing is fetched ahead
     */
    private dev.incusspawn.tool.BackgroundDownloads downloadsAhead(ImageDef imageDef, Map<String, ImageDef> defs,
                                                                   MachineType machineType) {
        if (!prefetchDownloads) return null;
        List<DownloadCache.Pinned> planned;
        try {
            planned = planDownloadsAhead(imageDef, defs, machineType);
        } catch (RuntimeException e) {
            // The build resolves the same tools again, and says what is wrong
            return null;
        }
        if (planned.isEmpty()) return null;
        return dev.incusspawn.tool.BackgroundDownloads.start(newDownloadCache(), () -> planned);
    }

    List<DownloadCache.Pinned> planDownloadsAhead(ImageDef imageDef, Map<String, ImageDef> defs,
                                                  MachineType machineType) {
        boolean fromScratch = imageDef.isRoot() || isTypeChange(imageDef, defs, machineType);
        return BuildDownloads.plan(imageDef, defs, machineType, ImageDef.hostArch(),
                fromScratch ? name -> false : name -> !name.equals(imageDef.getName()),
                def -> new BaseImage(null, null, null, null),
                toolDefLoader, toolSetups);
    }

    /**
     * Whether the parent is of another machine type, so this layer builds from scratch with its whole
     * chain rather than from a copy. False for a parent with no definition, which
     * {@link #reportUndefinedParent} refuses before any build.
     */
    private boolean isTypeChange(ImageDef imageDef, Map<String, ImageDef> defs, MachineType machineType) {
        if (imageDef.isRoot()) return false;
        var parent = defs.get(imageDef.getParent());
        return parent != null && machineType != effectiveMachineType(parent);
    }

    /**
     * Refuse to start a build whose final swap cannot succeed (#717). A subvolume Incus has no record
     * of under either name makes the create or the rename fail with "file exists", but only after
     * the whole build; a record whose subvolume is missing would be deleted along the way, stranding
     * whatever data it had. Silent when the pool cannot be inspected. True once it has reported why
     * the build must not start; {@code isx project create} swaps the same way, and asks too.
     */
    static boolean reportStrandedStorage(IncusClient incus, InstanceName canonicalName, String tempName) {
        return reportStrandedStorage(incus, canonicalName, tempName, false);
    }

    /**
     * {@link #reportStrandedStorage(IncusClient, InstanceName, String)} for a caller that already holds
     * {@code canonicalName}'s {@link TemplateLock#building}, when {@code buildLockHeld}.
     */
    static boolean reportStrandedStorage(IncusClient incus, InstanceName canonicalName, String tempName, boolean buildLockHeld) {
        if (reportLeftoverVm(incus, canonicalName, tempName, buildLockHeld, leftoverSecondLookMs)) return true;
        var scan = incus.scanSubvolumes().orElse(null);
        if (scan == null) return false;
        var problems = new ArrayList<String>();
        for (var name : List.of(canonicalName.value(), tempName)) {
            if (scan.isOrphan(name)) {
                problems.add("pool '" + scan.pool() + "' holds a subvolume for '" + name
                        + "' that Incus has no record of, so the build could not take that name");
            }
            if (scan.isDangling(name)) {
                problems.add("Incus has a record of '" + name + "' but pool '" + scan.pool()
                        + "' has no subvolume for it, and replacing it could strand its data");
            }
        }
        if (problems.isEmpty()) return false;
        var details = new ArrayList<TerminalText>();
        problems.forEach(p -> details.add(format("- %s", line(p))));
        details.add(TerminalText.literal("Run 'isx doctor' to inspect the storage pool."));
        BuildOutput.error(format("Cannot build %s:", canonicalName), details.toArray(TerminalText[]::new));
        return true;
    }

    /** What this host shows of Incus's VM processes and device mounts; a test's stand-in replaces it. */
    static volatile Supplier<LeftoverVm.Host> leftoverHost = LeftoverVm.Host::read;

    /** How long {@link #reportLeftoverVm} waits before its second look; a test shortens it. */
    static volatile long leftoverSecondLookMs = LeftoverVm.SECOND_LOOK_MS;

    /**
     * Refuses a build while a QEMU process Incus lost still runs under its build name (#3438). It
     * holds that name's config drive mount, so the build would fail at its launch with "device or
     * resource busy" and leave one more failed build. Only root can end it, so this names the
     * command. Asks Incus nothing unless such a process shows; true once it has said why. Unless
     * {@code buildLockHeld}, another isx's build of {@code canonicalName} runs that VM, even
     * between its starts, so its process is not named; the build lock refuses this one later.
     * One whose status Incus does not give is not named either.
     */
    static boolean reportLeftoverVm(IncusClient incus, InstanceName canonicalName, String tempName, boolean buildLockHeld,
                                    long secondLookMs) {
        LeftoverVm leftover;
        try {
            leftover = LeftoverVm.lasting(leftoverHost,
                            name -> name.equals(tempName) && notRunning(statusOrThrow(incus, name))
                                    && (buildLockHeld || !TemplateLock.buildInProgress(canonicalName.value())), secondLookMs)
                    .stream().filter(l -> !l.pids().isEmpty()).findFirst().orElse(null);
        } catch (RuntimeException cannotTell) {
            return false;
        }
        if (leftover == null) return false;
        BuildOutput.error(format("Cannot build %s: QEMU process %s, the VM of an earlier build of it, is still running.",
                        canonicalName, line(pidList(leftover))),
                format("Incus lost track of it, so it never stopped it, and every build of %s fails while it holds the build VM's config drive.",
                        canonicalName),
                format("End it with '%s', which needs root, then build again.", line(leftover.killCommand())));
        return true;
    }

    private static String pidList(LeftoverVm leftover) {
        return String.join(" ", leftover.pids().stream().map(String::valueOf).toList());
    }

    /**
     * {@code name}'s status, or "" when Incus answers that it has no such instance. Throws when
     * Incus does not answer, so that is never taken for an instance it does not run.
     */
    static String statusOrThrow(IncusClient incus, String name) {
        var meta = incus.instanceMetadataOrThrow(name);
        return meta == null ? "" : meta.pathText("status", "");
    }

    /** Whether Incus reports an instance of this status, or none at all, as not running. */
    static boolean notRunning(String status) {
        return status.isEmpty() || "Stopped".equals(status);
    }

    /**
     * Why a build instance's start failed, when what it failed on is a QEMU process or a mount an
     * earlier start left on this host (#3438), or null. {@code failure} is the build's error line.
     */
    static String leftoverVmCause(String buildName, String canonicalName, String status, String failure) {
        // Only for the busy mount: after any other failure, a host-side stop above all, the QEMU under
        // this name can be this build's own in its teardown. A kill must never be suggested for it,
        // and the failure's own cause line must stand
        if (!notRunning(status) || !LeftoverVm.busyDeviceMount(failure, buildName)) return null;
        var host = leftoverHost.get();
        var pids = host.qemus().getOrDefault(buildName, java.util.List.of());
        if (!pids.isEmpty()) {
            var leftover = new LeftoverVm(buildName, pids, java.util.List.of());
            return "QEMU process " + pidList(leftover) + ", the VM of an earlier build of " + canonicalName
                    + ", is still running and holds the build VM's config drive: end it with '"
                    + leftover.killCommand() + "', then build again";
        }
        var mounts = host.mounts().getOrDefault(buildName, java.util.List.of());
        var mount = mounts.isEmpty() ? LeftoverVm.DEVICES_DIR + buildName : mounts.getFirst();
        return "a process on this host holds " + mount + " open, most likely a VM an earlier build of "
                + canonicalName + " left running: '" + LeftoverVm.holdersCommand(mount) + "' names it";
    }

    /**
     * Refuses a build on a pool too short to hold one (#2555): it writes gigabytes, and a full disk
     * stops Incus, so the failed build could not even be deleted. True once it has said why.
     */
    static boolean reportPoolTooFull(IncusClient incus, InstanceName canonicalName) {
        return reportPoolTooFull(incus, "build", canonicalName);
    }

    /**
     * {@link #reportPoolTooFull(IncusClient, InstanceName)} for whatever else writes a template as a build
     * does: {@code isx project create} and the updates of {@code TemplateUpdate}. {@code verb}
     * names it in the error ("update").
     */
    static boolean reportPoolTooFull(IncusClient incus, String verb, InstanceName template) {
        var refusal = PoolSpace.check(incus, incus.findCowPool(), PoolSpace.Need.BUILD);
        if (refusal == null) return false;
        BuildOutput.error(format("Cannot %s %s: %s", line(verb), template, lines(refusal)));
        return true;
    }

    /**
     * Refuses a VM build on a daemon that cannot run VMs, before its base image is downloaded
     * and a build instance is asked for: Incus would refuse that only at the instance record, with
     * a KVM message that does not say what to build instead (#1391). A daemon that does not say
     * is let through, and Incus decides. {@code vmByOption} is a container template that
     * {@code --type vm} turned into a VM build: the way out is then the option, not the template.
     */
    static boolean reportNoVmSupport(IncusClient incus, InstanceName canonicalName, MachineType machineType,
                                     boolean vmByOption) {
        if (machineType != MachineType.VM) return false;
        if (incus.supportsVirtualMachines().orElse(true)) return false;
        // The macOS client only ever talks to its own appliance; elsewhere Incus may be remote,
        // so the hint names the machine Incus runs on, not this one.
        var why = TerminalText.literal(Platform.isMacOS()
                ? " (the isx VM on macOS has no nested virtualization)."
                : " (no KVM where Incus runs: check that /dev/kvm exists there and virtualization is enabled).");
        if (vmByOption) {
            BuildOutput.error(format("Cannot build %s as a VM (--type vm): this Incus cannot run VMs%s", canonicalName, why),
                    TerminalText.literal("Leave out --type vm to build it as a container."));
        } else {
            BuildOutput.error(format("Cannot build %s: it is a VM template, and this Incus cannot run VMs%s", canonicalName, why),
                    TerminalText.literal("Use a container template instead."));
        }
        return true;
    }

    /** Builds the template under {@code tempName}, from scratch or from its parent. */
    void buildInto(ImageDef imageDef, Map<String, ImageDef> defs, InstanceName tempName) {
        if (imageDef.isRoot() || isTypeChange(imageDef, defs, activeBuild.machineType())) {
            buildFromScratch(imageDef, defs, tempName);
        } else {
            buildFromParent(imageDef, defs, tempName, imageDef.getParent());
        }
    }

    /**
     * The just-built template's btrfs referenced (rfer) size, or -1 when it can't be read (non-btrfs
     * pool, quota off, btrfs unreachable). Measure this against {@code name} while it still exists as
     * the freshly-built subvolume — <em>before</em> any {@code deleteIfExists}/{@code rename}, since a
     * subvolume delete marks qgroup accounting inconsistent and would poison a later read. The read
     * forces a filesystem sync (see {@link dev.incusspawn.incus.BtrfsUsage}) so the final, otherwise
     * uncommitted, build writes are accounted for.
     */
    static long probeReferencedSize(IncusClient incus, String name) {
        try {
            var probe = incus.probeCowPool();
            if (probe.poolName() == null || !probe.isBtrfs()) return -1;
            var pool = probe.poolName();
            // Never stamp from inconsistent accounting. btrfs freezes every qgroup counter once the
            // pool is flagged inconsistent (a previous rebuild's subvolume delete is enough), and the
            // frozen figure is a plausible non-zero number — typically the base image's — that would
            // sail through the `<= 0` guard and be recorded as this template's weight. Start the
            // repair (a background rescan) and leave the template unstamped: the build never waits
            // for it, since a rescan walks the whole pool and the stamp only serves the TUI's disk
            // panel, whose backfill measures and saves it once the accounting reads consistent.
            if (dev.incusspawn.incus.BtrfsUsage.repairIfInconsistent(pool).untrusted()) return -1;
            // sync=true: force a commit so the build's final (otherwise uncommitted) writes are
            // accounted. This is the rare accuracy-critical read; sampling uses the plain flavour.
            var rfer = dev.incusspawn.incus.BtrfsUsage.probe(pool, true).get(name);
            return rfer == null ? -1 : rfer;
        } catch (Exception ignored) {
            // Non-fatal: the referenced-size stamp is a display optimisation, not build state.
            return -1;
        }
    }

    /**
     * Record a template's btrfs referenced (rfer) size as metadata. Templates are immutable and rfer
     * is stable, so this one-time measurement stays correct and lets the TUI show each template as a
     * delta from its parent without shelling out to btrfs on every refresh (see
     * {@link dev.incusspawn.incus.BtrfsUsage}). Best-effort: a non-positive/absent size (see
     * {@link #probeReferencedSize}) is simply not stamped and the TUI falls back to exclusive-usage
     * display. Must run after the rename to the canonical name (the subvolume path btrfs reports).
     *
     * @return whether the stamp was written
     */
    public static boolean stampReferencedSize(IncusClient incus, String canonicalName, long referenced) {
        if (referenced <= 0) return false;
        try {
            incus.configSet(canonicalName, Metadata.DISK_REFERENCED, String.valueOf(referenced));
            return true;
        } catch (Exception ignored) {
            // Non-fatal: the referenced-size stamp is a display optimisation, not build state.
            return false;
        }
    }

    /**
     * Warn if {@code imageDef}, or the parent it names, is deprecated (#1195, #1353), once per
     * template however many times a run builds it.
     */
    private void warnDeprecated(ImageDef imageDef, Map<String, ImageDef> defs) {
        ImageDef.deprecation(imageDef, defs).filter(d -> warnedDeprecated.add(d.warning()))
                .ifPresent(BuildCommand::warnDeprecation);
    }

    /**
     * What is deprecated as the warning, and the definition's note under it, wrapped to init's frame:
     * on one line, a note as long as the built-in templates' ran far past it (#2542).
     */
    static void warnDeprecation(ImageDef.Deprecation deprecation) {
        var note = deprecation.note().isEmpty() ? List.<String>of() : Lines.wrap(shown(deprecation.note()), Lines.WIDTH - 2);
        BuildOutput.warn(format("%s.", line(deprecation.what())), note.stream().map(TerminalText::line).toArray(TerminalText[]::new));
    }

    private void warnDroppedTools(String existingImage, ImageDef imageDef, Map<String, ImageDef> defs) {
        var oldSourceJson = incus.configGet(existingImage, Metadata.BUILD_SOURCE);
        var removed = findDroppedTools(oldSourceJson, imageDef, defs);
        if (!removed.isEmpty()) {
            BuildOutput.warn(format("Tools no longer included in %s: %s", line(imageDef.getName()), line(String.join(", ", removed))),
                    TerminalText.literal("Add them to your template's tools: list if you still need them."));
        }
    }

    static Set<String> findDroppedTools(String oldBuildSourceJson, ImageDef imageDef, Map<String, ImageDef> defs) {
        return TemplateChanges.droppedTools(BuildSource.fromJson(oldBuildSourceJson), imageDef, defs).keySet();
    }

    /**
     * Check if an image is outdated (built with an older version of isx or with a different
     * definition, or copied from an earlier build of its parent), by {@link TemplateStaleness}'s
     * rules. Its stamps are one read, and its parent's another, made only when the rest are
     * current. A template that is not built, or still carries a build's
     * {@link Metadata#UNTRUSTED_LINEAGE}, is outdated; a failure to ask Incus is thrown.
     */
    static boolean isImageOutdated(String imageName, ImageDef imageDef,
                                    IncusClient incus, ToolDefLoader toolDefLoader) {
        var instance = incus.instanceMetadataOrThrow(imageName);
        if (instance == null) return true;
        // A build that never reached its trustBuilt (#936): what it holds is not what its definition says
        if (!instance.path("config").path(Metadata.UNTRUSTED_LINEAGE).asText("").isBlank()) return true;
        var built = TemplateStaleness.Built.of(imageName, instance);
        if (TemplateStaleness.versionOutdated(built.buildVersion(), BuildInfo.instance().version())) return true;
        // Checked here too so the tools are fingerprinted only when there is a stamp to compare.
        if (!built.definitionSha().isEmpty() && TemplateStaleness.definitionChanged(built.definitionSha(),
                imageDef, computeToolFingerprints(imageDef, toolDefLoader))) return true;
        if (imageDef.isRoot()) return false;
        var parent = incus.instanceMetadataOrThrow(imageDef.getParent());
        return parent != null && TemplateStaleness.parentRebuilt(
                TemplateStaleness.Built.of(imageDef.getParent(), parent), built);
    }

    /**
     * Report a failed build and keep its container for inspection, removing what
     * the build's {@code removeDevices} removes first. A build that failed before its container existed (the
     * base image's download, say) has nothing to inspect: its report is the error and where it was
     * saved, without a promotion that fails and asks for a manual cleanup of nothing (#1439).
     */
    private void failBuild(ActiveBuild build, String errorLine, Exception cause) {
        // Handled once: the path that claims it second stays silent (#3137)
        if (build.failure().claim()) handleFailure(build, errorLine, cause);
    }

    /** {@link #failBuild} for a failure this thread has claimed. */
    private void handleFailure(ActiveBuild build, String errorLine, Exception cause) {
        try {
            if (!reportBuildFailure(build.tempName(), InstanceName.of(build.canonicalName()), errorLine, cause)) return;
            var attached = build.removeDevices().get();
            promoteToFailedInstance(InstanceName.of(build.tempName()), InstanceName.of(build.canonicalName()), build.machineType(), attached);
        } finally {
            build.failure().done();
        }
    }

    /**
     * Whether the build's container was created: only Incus answering that it does not exist says
     * no. A failure report that mentions a container which never existed is noise, one that hides
     * a container left behind is worse. An instance under the name that the build did not make,
     * such as one that took it between the build's check and its create, is not the build's
     * container either (#3224): it is not diagnosed, stripped of devices or kept as the failed build.
     */
    private boolean buildContainerExists(String buildName) {
        try {
            var meta = incus.instanceMetadataOrThrow(buildName);
            return meta != null && Metadata.madeByBuild(buildName, key -> meta.path("config").pathText(key, null));
        } catch (Exception e) {
            return true;
        }
    }

    /** The build instance's status as {@link #printBuildDiagnostics} last read it, or "" when it did not. */
    private String diagnosedStatus = "";

    /** Whether {@link #printBuildDiagnostics} last named a full storage pool as the likely cause. */
    private boolean diagnosedFullPool;

    /** A VM build's whole QEMU monitor log as {@link #printBuildDiagnostics} last read it, or "" (#2675). */
    private Printed diagnosedVmLog = Printed.of("");

    /** The template and the error line of the failure {@link #printBuildDiagnostics} reports, or "". */
    private String diagnosedTemplate = "";
    private String diagnosedFailure = "";

    String printBuildDiagnostics(String buildName, boolean created) {
        diagnosedStatus = "";
        diagnosedFullPool = false;
        diagnosedVmLog = Printed.of("");
        var diag = new StringBuilder();
        try {
            // Without a container only the host's state is left to report: a full pool can be
            // why it was never created
            var status = "";
            String hostSideCause = null;
            if (created) {
                // One read for both: a VM's log is its QEMU monitor's, which says whether Incus stopped it (#2675)
                var instance = incus.instanceMetadata(buildName);
                boolean vm = instance != null && IncusClient.machineType(instance) == MachineType.VM;
                var kind = vm ? "VM" : "Container";
                var logName = vm ? "QEMU monitor log" : "LXC log";
                status = instance == null ? "" : instance.pathText("status", "");
                diagnosedStatus = status;
                appendDiag(diag, "  " + kind + " status: " + (status.isEmpty() ? "(unknown)" : status));

                var log = vm ? incus.qmpLogOrNull(buildName) : incus.getLog(buildName);
                if (vm) diagnosedVmLog = log == null ? Printed.of("") : log;
                if (log != null && !log.isBlank()) {
                    // Scrubbed before the cut: the end of a key has no BEGIN header to be known by
                    var lines = SecretRedactor.scrubGuest(log.toScrub().lines()
                            .filter(l -> !l.contains("No security context received"))
                            .collect(java.util.stream.Collectors.joining("\n"))).lines();
                    if (lines.isEmpty()) {
                        appendDiag(diag, "  " + logName + ": (no actionable entries)");
                    } else {
                        var tail = lines.subList(Math.max(0, lines.size() - 20), lines.size());
                        appendDiag(diag, "  " + logName + " (last " + tail.size() + " lines):");
                        appendDiagLines(diag, tail);
                    }
                }
                if (vm) {
                    // Incus writes the console only when it is read while the VM runs, so an empty
                    // one does not show that the guest printed nothing
                    var console = incus.consoleLogOrNull(buildName);
                    if (console == null) {
                        appendDiag(diag, "  Console log: could not be read");
                    } else if (console.isBlank()) {
                        appendDiag(diag, "  Console log: empty");
                    } else {
                        var saved = VmAgentFailure.save(buildName, console);
                        if (saved != null) appendDiag(diag, "  Console log: " + saved);
                    }
                    hostSideCause = diagnoseHostSideStart(status, log);
                }
            }

            var pool = incus.findCowPool();
            if (pool != null) {
                var poolUsage = incus.getPoolUsageBytes(pool);
                if (poolUsage != null) {
                    appendDiag(diag, "  " + poolUsage.format(pool));
                    if (poolUsage.isCritical()) {
                        diagnosedFullPool = true;
                        var hint = Platform.isMacOS()
                                ? " or 'isx vm resize' to grow the appliance disk"
                                : "";
                        // The cause, not one more measurement: a warning, as the report's other lines are notes,
                        // aside so it ends no paragraph between them
                        var cause = "Likely cause: storage pool is " + poolUsage.percent() + "% full, "
                                + String.format(java.util.Locale.ROOT, "%.1f GiB free", poolUsage.freeBytes() / (1024.0 * 1024 * 1024))
                                + " — run 'isx clean pool' to reclaim space" + hint;
                        BuildOutput.warnAside(line(cause));
                        diag.append("  ").append(cause).append('\n');
                    }
                }
            }

            var mem = new IncusDiagnostics(incus).getServerMemoryUsage();
            if (!mem.isEmpty()) {
                appendDiag(diag, "  " + mem);
            }

            var leftoverCause = created ? leftoverVmCause(buildName, diagnosedTemplate, status, diagnosedFailure) : null;
            if (leftoverCause != null) {
                appendDiag(diag, "  Cause: " + leftoverCause);
            } else if (hostSideCause != null) {
                appendDiag(diag, "  Cause: " + hostSideCause);
            } else if ("Error".equals(status) || "Stopped".equals(status)) {
                var cause = diagnoseInotifyExhaustion(incus);
                if (cause != null) {
                    appendDiag(diag, "  Cause: " + cause);
                }
                if ("Error".equals(status)) {
                    var dmesg = new IncusDiagnostics(incus).queryDmesgForContainer(buildName);
                    if (!dmesg.isEmpty()) {
                        var dmesgCause = diagnoseCrashCause(dmesg);
                        if (dmesgCause != null && cause == null) {
                            appendDiag(diag, "  Cause: " + dmesgCause);
                        }
                        appendDiag(diag, "  Kernel log (dmesg):");
                        appendDiagLines(diag, SecretRedactor.scrubGuest(dmesg).lines());
                    }
                }
            }
        } catch (Exception e) {
            appendDiag(diag, "  (could not collect diagnostics: " + e.getMessage() + ")");
        }
        return diag.toString();
    }

    /**
     * A line of the diagnostics: a note as it is found, since a later probe may hang, its nesting
     * kept, and in the report.
     */
    private static void appendDiag(StringBuilder diag, String line) {
        BuildOutput.failureDetail(TerminalText.guest(SecretRedactor.scrubGuest(line.stripTrailing())));
        // Raw: the report's scrub sees what showing it would hide (#1878), and makes it safe
        diag.append(line).append('\n');
    }

    /**
     * Lines a log holds, indented under what {@link #appendDiag} named it, on the screen and in the
     * report. They come from the whole log scrubbed, since a key's body alone has no BEGIN header
     * to be known by.
     */
    private static void appendDiagLines(StringBuilder diag, List<ScrubbedText> logged) {
        for (var line : logged) {
            BuildOutput.failureDetail(format("    %s", TerminalText.guest(line)));
            diag.append("    ").append(line.text()).append('\n');
        }
    }

    /** How Incus says a VM's disk needs virtiofsd, which the host lacks (#3480): it then tries 9p, which cannot be hot-plugged. */
    static final String NO_VIRTIOFSD = "Virtiofsd cannot be used";

    /**
     * Incus's refusal as it words it, a device it failed to start: the words alone can quote a
     * failed command's output, in a container build too.
     */
    static final java.util.regex.Pattern NO_VIRTIOFSD_REFUSAL = java.util.regex.Pattern.compile(
            "Failed to start device \"[^\"]*\": " + NO_VIRTIOFSD);

    /**
     * Whether this host lacks virtiofsd, read only when Incus said so: the same words can come from
     * another reason Incus refused virtio-fs, or quote a guest. Asked on Linux alone: a Mac's
     * Incus is the appliance's.
     */
    boolean hostLacksVirtiofsd() {
        return HostSetup.lacksVirtiofsd(InitCommand::commandExists, path -> Files.exists(Path.of(path)));
    }

    /** Why a VM build failed when Incus found no virtiofsd, and what to install. */
    static void reportNoVirtiofsd(InstanceName canonicalName) {
        var install = HostSetup.installCommand(InitCommand::commandExists, "virtiofsd");
        BuildOutput.error(format("Build failed for %s: Incus cannot share files with the VM, since virtiofsd is not installed on %s.",
                        canonicalName, line(Platform.thisComputer())),
                install == null ? literal("Install the virtiofsd package.")
                        : format("Install it with: %s", line(String.join(" ", install))),
                literal("Then run 'sudo systemctl restart incus', and build again."));
    }

    /**
     * A multi-line message as one error: its first line, shown as text, and the rest as details,
     * since each line is made safe as it is reported (#1228); nothing for an empty one.
     */
    private static void errorOfLines(String text, TerminalText... after) {
        var lines = text == null ? List.<TerminalText>of() : text.lines().map(TerminalText::line).toList();
        if (lines.isEmpty()) return;
        var details = new ArrayList<>(lines.subList(1, lines.size()));
        details.addAll(List.of(after));
        BuildOutput.error(lines.getFirst(), details.toArray(TerminalText[]::new));
    }

    /**
     * Said under Incus's virtiofsd refusal on a host that has virtiofsd: an Incus started before it
     * was installed has not looked for it (#3480).
     */
    static final TerminalText RESTART_FOR_VIRTIOFSD = literal(
            "If virtiofsd was installed after Incus started, run 'sudo systemctl restart incus', and build again.");

    /**
     * Why a stopped VM stopped, when the first shutdown its QEMU monitor log records is Incus
     * telling QEMU to quit (#2675): Incus 6.23 does so to a healthy VM when it loses its monitor's
     * event stream. Null for any other failure, a guest's own shutdown or panic included.
     */
    static String diagnoseHostSideStart(String status, Printed qmpLog) {
        if (!"Stopped".equals(status) || !HostSideStartFailure.hostQuitFirst(qmpLog)) return null;
        return "Incus told QEMU to quit, so the VM was stopped from the host, not by its guest."
                + " If nobody stopped it, Incus did, and running the build again should work.";
    }

    static String diagnoseCrashCause(String dmesg) {
        boolean oom = dmesg.lines().anyMatch(l ->
                l.contains("oom-kill:") || l.contains("Out of memory") || l.contains("Memory cgroup out of memory"));
        if (oom) {
            return "out of memory: the kernel stopped the build when memory ran out";
        }
        boolean pidsLimit = dmesg.lines().anyMatch(l ->
                l.contains("fork rejected by pids controller"));
        if (pidsLimit) {
            return "too many processes: the build reached its cgroup process (PID) limit";
        }
        return null;
    }

    static String diagnoseInotifyExhaustion(IncusClient incus) {
        try {
            int limit = new IncusDiagnostics(incus).getInotifyMaxInstances();
            if (limit < 0) return null;
            var instances = incus.list();
            long running = instances.stream()
                    .filter(i -> InstanceStatus.isRunning(i.get("status")))
                    .count();
            // +1: the container that just died isn't Running anymore but was consuming inotify instances
            long estimatedUsage = (running + 1) * IncusDiagnostics.INOTIFY_INSTANCES_PER_CONTAINER;
            if (estimatedUsage >= limit * 0.7) {
                return "the inotify instance limit is likely used up: " + running
                        + (running == 1 ? " running instance" : " running instances")
                        + " and the failed build use ~" + IncusDiagnostics.INOTIFY_INSTANCES_PER_CONTAINER
                        + " inotify instances each, ≈ " + estimatedUsage
                        + ", limit is " + limit
                        + ". Fix: sudo sysctl -w fs.inotify.max_user_instances=8192"
                        + " (or run 'isx init' to apply permanently)";
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * The build container, copied from its parent and untrusted from that very request on: a build
     * that never reaches {@link #tagTemplateMetadata}, however it stops, must not pass for the
     * parent it copied (#936).
     */
    void copyFromParent(String parentSource, String buildName, IncusClient.CopyPlan copyPlan) {
        incus.copy(parentSource, buildName, copyPlan, building(buildName));
    }

    /**
     * The last step of a build that succeeded, after its swap and inside the swap's lock: only now
     * is the template what its definition says, so only now does it lose
     * {@link Metadata#UNTRUSTED_LINEAGE} (#936), and nothing copies it in between. Anything that
     * stops a build before this, a failure after tagTemplateMetadata or in the swap included, leaves
     * it set. Should this write fail, the template stays untrusted, which {@link #isImageOutdated}
     * counts, so the next {@code isx build} of it or of a template built on it rebuilds it.
     */
    static void trustBuilt(IncusClient incus, InstanceName template) {
        try {
            incus.configUnset(template.value(), Metadata.UNTRUSTED_LINEAGE);
        } catch (RuntimeException e) {
            var shown = template.shown();
            BuildOutput.warn(format("'%s' was built, but host routes still refuse it and its branches: %s. Run 'isx build %s' again.",
                    shown, line(e.getMessage()), shown));
        }
    }

    /**
     * What the build container {@code buildName} carries from its first request: untrusted until its
     * build has succeeded (#936), and known as the build's by its name (#3224).
     */
    static Map<String, String> building(String buildName) {
        return Map.of(Metadata.UNTRUSTED_LINEAGE, Metadata.UNTRUSTED_BUILDING, Metadata.BUILD_NAME, buildName);
    }

    /**
     * What holds {@code name}: a JSON null when nothing does, empty when Incus could not say, which
     * is no reason to take the name.
     */
    private Optional<JqValue> heldBy(String name) {
        try {
            var meta = incus.instanceMetadataOrThrow(name);
            return Optional.of(meta == null ? io.hyperfoil.tools.jjq.value.JqNull.NULL : meta);
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /** {@code attached} names the host-resource devices the running build could not detach. */
    private void promoteToFailedInstance(InstanceName buildName, InstanceName canonicalName, MachineType machineType,
                                         List<String> attached) {
        var wanted = canonicalName + FAILED_BUILD_SUFFIX;
        try {
            // First, so a promotion that stops part way does not leave an instance skipping flushes (#2861)
            var preloadCleared = detached(() -> incus.configUnset(buildName.value(), GuestFlushes.PRELOAD_KEY));
            BuildAccounts.revoke(incus, buildName.value());
            ProxyService.signalAccountRefresh();
            // An earlier failed build of it is replaced; an instance isx did not keep there is not (#3224),
            // nor one it cannot read, and this one stays under the name it was built under instead,
            // as it does when the name is too long for Incus
            var holder = InstanceName.isValid(wanted) ? heldBy(wanted) : Optional.<JqValue>empty();
            boolean renamed = holder.isPresent() && (holder.get().isNull()
                    || Metadata.madeByBuild(wanted, key -> holder.get().path("config").pathText(key, null)));
            var promotedName = renamed ? InstanceName.of(wanted) : buildName;
            if (renamed && !holder.get().isNull()) incus.delete(promotedName.value(), true, holder.get());
            var cache = new GuestProvisioning(incus);
            var cacheHeld = !detached(() -> cache.unmountDnfCache(buildName.value(), machineType));
            if (!"Stopped".equalsIgnoreCase(incus.getInstanceStatus(buildName.value()))) {
                incus.forceStop(buildName.value());
            }
            // A running instance's device removal can fail where a stopped one's does not (#2817)
            if (cacheHeld) cacheHeld = !detached(() -> incus.deviceRemove(buildName.value(), DnfCacheDevice.NAME));
            // Likewise the host resources: their guest mounts went with the stop, so no unmount
            var hostMounted = !attached.isEmpty() && !detached(() -> incus.devicesRemoveAll(buildName.value(), attached));
            // Untrusted since its first request, until trustBuilt after a swap this build never
            // reached; this only says why. Should this write fail, it still is. Typed before the
            // rename, so a promotion stopped after it is still a failed build of its template, which
            // isx clean finds and the next failed build replaces (#3224)
            incus.configSetAll(buildName.value(), Map.of(
                    Metadata.TYPE, Metadata.TYPE_FAILED_BUILD,
                    Metadata.UNTRUSTED_LINEAGE, Metadata.TYPE_FAILED_BUILD,
                    Metadata.PARENT, canonicalName.value(),
                    Metadata.CREATED, Metadata.now()));
            if (renamed) {
                incus.rename(buildName.value(), promotedName.value());
                incus.configSet(promotedName.value(), Metadata.BUILD_NAME, promotedName.value());
            }
            // A person may use it, so the commands run in it flush to disk again
            if (!preloadCleared) GuestFlushes.clearPreload(incus, promotedName);
            // The report's path was said on the line before; only the inbox copy is new here
            var details = new ArrayList<TerminalText>();
            if (!savedHostReport && savedFailureSummary) {
                details.add(TerminalText.literal("Its report is in ~/inbox/BUILD_FAILURE.txt inside the instance."));
            }
            if (cacheHeld) {
                details.add(TerminalText.literal("It still holds the shared DNF cache, which 'isx clean dnf' cannot delete until this instance is destroyed."));
            }
            if (hostMounted) {
                details.add(format("It still has host resources attached: %s.", line(String.join(", ", attached))));
            }
            details.add(format("'isx destroy %s' deletes it.", promotedName));
            // A warning, like the failure it follows: the instance to inspect is where to look next
            if (!renamed) {
                details.addFirst(format("isx could not name it %s, which another instance holds or which is too long,"
                        + " so it left it under the name it was built under."
                        + " The next build, update or project create of %s deletes it.",
                        line(wanted), canonicalName));
            }
            BuildOutput.warn(format("isx kept the failed build as the instance %s, for you to look into.", promotedName),
                    details.toArray(TerminalText[]::new));
        } catch (Exception promoteError) {
            BuildOutput.warn(format("Could not keep the failed build as an instance: %s", line(BaseCommand.failure(promoteError))),
                    format("Its instance %s may still exist, for you to delete.", buildName));
        }
    }

    /** Whether {@code detach} removed its devices without failing. */
    private static boolean detached(Runnable detach) {
        try {
            detach.run();
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * {@code value} as one line that cannot drive a terminal, for a message that quotes a
     * template's name or what was derived from it (a cloned repository chooses a project-local
     * template's name, #1228). The same rule as {@code HostResourceSetup.shown}.
     */
    private static String shown(Object value) {
        return OutputFormat.oneLine(String.valueOf(value));
    }

    /**
     * {@code text} for the saved failure report, made safe to show and scrubbed of what a scrub
     * of it raw or as shown finds (#1864, #1878): colour codes can split a proof that only matches
     * once they are gone, and a control byte turned into a space or a carriage return dropping a
     * line can hide a secret's shape. The error line quotes a failed command's stderr raw; the
     * logs the diagnostics quote ({@link #appendDiagLines}) and step output arrive scrubbed so
     * already ({@code Container.failed}, {@code StepProgress}).
     */
    private static String scrubbed(String text) {
        return SecretRedactor.scrubGuest(text).text();
    }

    /** Whether the build's container exists: only then is there one to report on and to promote. */
    boolean reportBuildFailure(String buildName, InstanceName canonicalName, String errorLine) {
        return reportBuildFailure(buildName, canonicalName, errorLine, null);
    }

    boolean reportBuildFailure(String buildName, InstanceName canonicalName, String errorLine, Exception cause) {
        // The message can quote what a template chose, and only isx's own line breaks are kept:
        // each line is made safe as it is reported (#1228). Why the build failed is an error.
        // It can quote a failed command's stderr too, so it is scrubbed before it is shown. A carriage
        // return there becomes a line of its own first: the scrub keeps a line's last frame alone,
        // which would drop isx's words before it
        errorLine = errorLine == null ? null : scrubbed(errorLine.replace("\r\n", "\n").replace('\r', '\n'));
        // A missing virtiofsd is said with its fix, and the VM's state would only bury it (#3480)
        boolean virtiofsdRefused = Platform.isLinux() && errorLine != null && NO_VIRTIOFSD_REFUSAL.matcher(errorLine).find();
        boolean noVirtiofsd = virtiofsdRefused && hostLacksVirtiofsd();
        if (noVirtiofsd) reportNoVirtiofsd(canonicalName);
        else if (virtiofsdRefused) errorOfLines(errorLine, RESTART_FOR_VIRTIOFSD);
        else errorOfLines(errorLine);

        // The saved copies are scrubbed as printed and as shown (scrubbed()): a failed command's
        // output can hold the build's own proofs, which a login shell exports
        var stepOutput = cause instanceof IncusException ie && ie.stepOutput() != null
                ? scrubbed(ie.stepOutput()) : "";
        errorLine = errorLine == null ? "" : errorLine;

        // Resolve the host log path first; the path-traversal guard in buildFailureLogFile can
        // throw for a malformed template name, and that must not abort failure handling.
        Path hostLog;
        try {
            hostLog = Environment.buildFailureLogFile(canonicalName.value());
        } catch (Exception e) {
            BuildOutput.warn(format("Could not resolve the host failure log path: %s", line(BaseCommand.failure(e))));
            hostLog = null;
        }

        // Write the host report with the error line and step output BEFORE running diagnostics.
        // printBuildDiagnostics can hang when the exec channel is wedged -- exactly the failures
        // this host report exists for -- so the report must exist before those calls.
        if (hostLog != null) {
            try {
                Files.createDirectories(hostLog.getParent());
                var earlyReport = stepOutput.isEmpty() ? errorLine + "\n"
                        : errorLine + "\n\n" + stepOutput;
                BuildLog.ownerOnly(hostLog);
                Files.writeString(hostLog, earlyReport);
            } catch (Exception e) {
                BuildOutput.warn(format("Could not save the failure report to %s: %s", line(hostLog), line(BaseCommand.failure(e))));
            }
        }

        // Asked only now: Incus may be what failed, and the host report must exist before it is asked
        boolean created = buildContainerExists(buildName);
        // Scrubbed as the step output is: the LXC log and dmesg tails quote the guest
        diagnosedTemplate = canonicalName.value();
        diagnosedFailure = errorLine;
        String diagnostics;
        if (noVirtiofsd) {
            diagnosedStatus = "";
            diagnosedFullPool = false;
            diagnosedVmLog = Printed.of("");
            diagnostics = "";
        } else {
            diagnostics = scrubbed(printBuildDiagnostics(buildName, created));
        }
        var report = stepOutput.isEmpty()
                ? errorLine + "\n\n" + diagnostics
                : errorLine + "\n\n" + stepOutput + diagnostics;
        // The failure shows the command that failed; the build's log, the ones that ran before it
        // Only the host's copy names it: the instance's inbox cannot reach a host path
        var log = buildLog;
        var logLine = log == null ? "" : log.reportLine();
        var hostReport = logLine.isEmpty() ? report : report + "\n" + logLine;
        var qmpLog = saveQmpLog(canonicalName.value());
        if (qmpLog != null) hostReport += "\nThe whole QEMU monitor log: " + qmpLog + "\n";

        // Update the host report with the full diagnostics. Write to a temp file and move so
        // a failure (e.g. disk full) after truncation cannot erase the initial error-only report.
        savedHostReport = false;
        if (hostLog != null) {
            var tmp = hostLog.resolveSibling(hostLog.getFileName() + ".tmp");
            try {
                BuildLog.ownerOnly(tmp);
                Files.writeString(tmp, hostReport);
                Files.move(tmp, hostLog, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                savedHostReport = true;
                // A warning, so the TUI's log and every output keep where to look
                BuildOutput.warn(format("The failure report is in %s.", line(hostLog)));
            } catch (Exception e) {
                BuildOutput.warn(format("Could not save the failure report to %s: %s", line(hostLog), line(BaseCommand.failure(e))));
                HostFile.delete(tmp).madeHere().quietly();
            }
        }

        // The in-container copy is a convenience for poking around inside the promoted instance.
        savedFailureSummary = false;
        if (!created) return false;
        // Written by an exec, which a stopped instance refuses: that refusal was the only line
        // such a failure printed after its report (#2542). The status is the diagnostics' reading
        if (!diagnosedStatus.isEmpty() && !InstanceStatus.isRunning(diagnosedStatus)) return true;
        try {
            writeFailureInbox(incus, buildName, report);
            savedFailureSummary = true;
        } catch (Exception e) {
            BuildOutput.warn(format("Could not write " + INBOX_FAILURE_PATH + " inside the build's instance: %s",
                    line(BaseCommand.failure(e))));
        }
        return true;
    }

    /** How long the failure report's copy in the guest is waited on. */
    static final java.time.Duration INBOX_WRITE_LIMIT = java.time.Duration.ofSeconds(15);

    /**
     * Write the failure report into the failed build's guest, for whoever opens a shell in it.
     * It is not one of the build's steps: it runs on the failure path before the build is kept
     * and stopped, so a guest that holds it must not keep the build from ending (#3193).
     */
    static void writeFailureInbox(IncusClient incus, String buildName, String report) {
        Container.within(incus, buildName, BuildOutput.bound(), INBOX_WRITE_LIMIT).writeFile(INBOX_FAILURE_PATH, report);
    }

    /**
     * Save the VM build's whole QEMU monitor log, which the diagnostics quote 20 lines of, beside
     * its report, scrubbed as the report is (#2675). Incus's own copy keeps the build's temporary
     * name, which the instance loses when it is kept as a failed build. Where it was saved, or
     * null for a container, an empty log or a failed write; a copy an earlier failure saved is
     * deleted first, so it never passes for this one's.
     */
    private Path saveQmpLog(String canonicalName) {
        Path file;
        try {
            file = Environment.buildFailureQmpLogFile(canonicalName);
        } catch (IllegalArgumentException malformed) {
            // The report's own path was refused for the same name, and said so
            return null;
        }
        try {
            HostFile.delete(file).insideOwnDirectory().ifPresent();
            if (diagnosedVmLog.isBlank()) return null;
            Files.createDirectories(file.getParent());
            BuildLog.ownerOnly(file);
            Files.writeString(file, diagnosedVmLog.scrubbed().text());
            return file;
        } catch (Exception e) {
            BuildOutput.warn(format("Could not save the build's QEMU monitor log: %s", line(BaseCommand.failure(e))));
            return null;
        }
    }

    /**
     * Gives a child build the parent's trust set brought up to date. Unlike an instance's
     * {@code fixContainerCaIfNeeded}, a failure fails the build: a template left without its
     * anchors must not be finished as one that holds them.
     */
    static boolean refreshTrustAnchors(IncusClient incus, String buildName) {
        try (var lock = CertificateAuthority.lockTrust(buildName)) {
            var trust = CertificateAuthority.collectTrustAnchors();
            if (trust.stamp().equals(incus.configGet(buildName, Metadata.CA_FINGERPRINT))) return false;
            installTrustAnchors(incus, buildName, trust);
            return true;
        }
    }

    /**
     * Installs {@code trust} and stamps the build with it, under {@link CertificateAuthority#lockTrust}
     * as an instance's reconcile is, and from this one read: a stamp read
     * again later, at the end of the build, could name a set the guest does not hold (the CA,
     * a host anchor or propagation changed meanwhile), and the template would read as current.
     */
    private static void installTrustAnchors(IncusClient incus, String buildName,
                                            CertificateAuthority.TrustAnchors trust) {
        CertificateAuthority.installTrustAnchors(incus, buildName, trust)
                .assertSuccess("Failed to install trust anchors");
        incus.configSet(buildName, Metadata.CA_FINGERPRINT, trust.stamp());
    }

    /**
     * Build an image by copying its parent and applying layers from the image definition.
     * @param buildName the Incus container name to create (temp name during atomic rebuild)
     * @param parentSource the parent container to copy from
     */
    private void buildFromParent(ImageDef imageDef, Map<String, ImageDef> defs,
                                  InstanceName buildName, String parentSource) {
        var canonicalName = imageDef.getName();
        var parentCanonical = imageDef.getParent();
        var machineType = activeBuild.machineType();

        boolean cacheAllowed;
        // Another isx may be rebuilding the parent: hold it in place from the read to the copy
        try (var parentHeld = TemplateLock.reading(parentSource, BuildOutput.bound())) {
            // Or throw: a parent that could not be read would pass for a trusted one
            var parent = incus.instanceMetadataOrThrow(parentSource);
            if (parent == null) throw new IncusException("Parent " + parentSource + " no longer exists");
            cacheAllowed = DnfCacheDevice.allowedFor(parent);
            var copyPlan = incus.planCopy(parent);
            if (!copyPlan.cow()) {
                BuildOutput.warn(format("Deriving will be a full copy, not a copy-on-write clone: %s. Run 'isx doctor' for details.",
                        line(copyPlan.fullCopyReason())));
            }
            BuildOutput.stepStart(format("Starting from %s", line(parentCanonical)));
            copyFromParent(parentSource, buildName.value(), copyPlan);
        }
        if (machineType == MachineType.CONTAINER) {
            prepareContainerBeforeBoot(buildName.value(), false);
        } else {
            // A parent built by an older isx carries a stale memory size, no page reporting and
            // Secure Boot
            InstanceLifecycle.prepareVmBuild(incus, buildName.value(), vmBuildMemory(imageDef, defs));
        }
        var hostResources = HostResourceSetup.collectEffective(imageDef, defs);
        var dnfCacheWarning = attachBootDevices(buildName.value(), hostResources, machineType,
                !cacheAllowed || runsProjectCode(imageDef, defs));
        var started = startBuild(buildName, imageDef, defs);
        awaitBuildReady(buildName, machineType, started);

        var container = Container.forBuildSteps(incus, buildName.value(), BuildOutput.bound(), commandLog());
        var flushes = new GuestFlushes(incus, container, machineType);
        if (machineType == MachineType.CONTAINER) {
            prepareContainerForPackageInstall(container);
        }

        incus.waitForSystemd(buildName.value());
        if (machineType == MachineType.CONTAINER) {
            clearFailedUnits(container);
        }
        BuildOutput.stepDone();
        announceBuildAccounts(imageDef, defs);
        warnDnfCacheUnavailable(dnfCacheWarning);

        if (machineType == MachineType.CONTAINER) {
            waitForIpv4(container);
        }

        container.sh(
                "sed -i 's/resolve \\[!UNAVAIL=return\\] //' /etc/nsswitch.conf; " +
                "rm -f /etc/resolv.conf; " +
                "printf '%s' '" + ProxyConfig.resolvConfContent(incus) + "' > /etc/resolv.conf")
                .assertSuccess("Failed to fix DNS after copy");

        if (refreshTrustAnchors(incus, buildName.value())) {
            BuildOutput.step("Refreshed trust anchors.");
        }

        requireBuildAddress(buildName.value(), started);
        waitForNetwork(buildName.value());

        if (!hostResources.isEmpty()) {
            BuildOutput.step("Applying host resources.");
            HostResourceSetup.applyForBuild(incus, container, hostResources, machineType);
        }

        if (machineType == MachineType.VM) {
            disableGuestSelinux(container);
        }

        removePackages(container, imageDef);

        var toolResolution = collectEffectiveTools(imageDef, defs);
        var accountSelection = ImageDef.resolveAccounts(imageDef, defs);
        refreshInheritedTools(container, toolResolution, accountSelection);
        enablePackageRepos(flushes, container, imageDef, toolResolution.effective(), toolResolution.ancestors(), defs);
        installAllPackages(flushes, container, imageDef, toolResolution.effective(), toolResolution.ancestors(), defs);

        var allTools = mergeTools(toolResolution.ancestors(), toolResolution.effective());
        // Install hooks can authenticate (gh derives the Git identity here). A login must already
        // see each tool's placeholder, so the delivered proof profile can replace it.
        writeEnvFile(container, imageDef, defs, allTools, canonicalName);
        var bakedBySetup = runToolSetup(container, toolResolution, accountSelection);
        // After tool setup, not before: a parent without gh still carries a GitHub stamp, and
        // writing an identity first would create the .gitconfig whose absence is how gh's setup
        // knows to write its git defaults.
        var identityStamps = settleIdentities(container, imageDef, defs, started.inheritedIdentities(), bakedBySetup);
        verifyTools(container, toolResolution.effective());
        var trust = new GuestProvisioning.TrustBinding(container);
        // Before the repos' primes, which may use a JDK this layer just installed.
        trust.bindInstalledRuntimes(imageDef);
        maskServices(container, imageDef);
        // Only this layer's tools: an ancestor's tool skills came in with the parent copy.
        installSkills(container, imageDef, defs, toolResolution.effective(),
                SkillInstaller.ProjectTools.of(toolDefLoader));
        cloneRepos(container, imageDef, defs, machineType);
        // After the repos' prime commands, which may download a runtime (a Gradle toolchain into
        // ~/.gradle/jdks); the parent's path units do not settle in time before the stop.
        trust.bindTrustStores();
        trustRepos(container, imageDef, defs, allTools);
        // After every tool's setup, which may have rewritten an agent's config, and after the
        // repos a server may name: the whole chain's servers, with every agent in the image.
        var mcpServers = registerMcpServers(container, imageDef, defs, allTools);
        GuestProvisioning.setLoginRemotes(container, imageDef, defs, allTools);
        // After the repos it lists have actually been cloned, matching buildFromScratch.
        writeAgentContext(container, imageDef, defs, allTools, mcpServers, canonicalName);
        if (machineType == MachineType.VM) {
            assertGuestSelinuxNotEnforcing(container);
        }

        HostResourceSetup.removeBuildDevices(incus, buildName.value(), hostResources);
        new GuestProvisioning(incus).unmountDnfCache(buildName.value(), machineType);

        new GuestProvisioning(incus).cleanCaches(buildName.value());
        // The last command in the guest: what the build wrote is on disk before it counts as built
        flushes.restore(requestedPackages(imageDef, defs, allTools));

        tagTemplateMetadata(buildName.value(), canonicalName, imageDef, parentCanonical, hostResources, defs,
                identityStamps, null);

        stopBuild(buildName, started);
    }

    /**
     * The group a layer's Packages, Tools and Repositories sit in when a build sets up a chain
     * of several in one instance (#1935), so no line between them has to say which layer it is
     * about; none for a chain of one.
     */
    static Output.Group layerGroup(List<ImageDef> chain, ImageDef layer) {
        return chain.size() > 1 ? BuildOutput.group(literal("Layer"), line(layer.getName())) : null;
    }

    /** The one Verifying group at the end covers every layer of a chain set up in one instance. */
    static TerminalText verifyingTitle(List<ImageDef> chain) {
        return chain.size() > 1 ? ToolVerifier.TITLE_ALL_LAYERS : ToolVerifier.TITLE;
    }

    /**
     * Merges a child layer's resolved tools onto the tools inherited from earlier layers.
     * Reconfiguring an ancestor's tool replaces its earlier entry in place so the effective
     * list carries each tool once with its newest parameters instead of emitting duplicate
     * {@code SET} environment entries or verification checks.
     */
    static List<ResolvedTool> mergeTools(List<ResolvedTool> prior, List<ResolvedTool> layer) {
        if (prior.isEmpty()) return List.copyOf(layer);
        if (layer.isEmpty()) return List.copyOf(prior);
        var byName = new LinkedHashMap<String, ResolvedTool>(prior.size() + layer.size());
        for (var tool : prior) {
            byName.put(tool.name(), tool);
        }
        for (var tool : layer) {
            byName.put(tool.name(), tool);
        }
        return List.copyOf(byName.values());
    }

    /** What the template's whole chain and its tools ask dnf to install. */
    static Set<String> requestedPackages(ImageDef imageDef, Map<String, ImageDef> defs, List<ResolvedTool> tools) {
        var packages = new HashSet<String>();
        for (var layer : ImageDef.chain(imageDef, defs)) packages.addAll(layer.getPackages());
        for (var tool : tools) packages.addAll(tool.setup().packages());
        return packages;
    }

    private MachineType effectiveMachineType(ImageDef imageDef) {
        if (type != null) return type == InstanceType.vm ? MachineType.VM : MachineType.CONTAINER;
        return imageDef.machineType();
    }

    /**
     * The local alias a template's prebaked {@code vm_image_url} is imported under, chosen by the
     * file. isx releases before #1255 import their stock {@code -vm.tar.xz} under
     * {@code <image>-vm} and reuse it whenever its tag matches; the stock file goes there from
     * this isx too, so both share one image of it. The image built from scratch
     * ({@code -vm-direct.tar.xz}) goes under {@code <image>-vm-direct}, which no older isx reads:
     * there it would pass for their stock image of the same tag, and their VMs, with Secure Boot
     * on and the root on virtio-scsi, could not boot it.
     */
    static String vmImageAlias(String image, String vmImageUrl) {
        return vmImageUrl != null && vmImageUrl.endsWith(DIRECT_VM_SUFFIX) ? image + "-vm-direct" : image + "-vm";
    }

    /** Every alias {@link #vmImageAlias} can give a template's {@code image}. */
    static List<String> vmImageAliases(String image) {
        return List.of(image + "-vm", image + "-vm-direct");
    }

    private static final String DIRECT_VM_SUFFIX = "-vm-direct.tar.xz";

    private String effectiveType(ImageDef imageDef) {
        if (type != null) return type.name();
        return imageDef.getType() != null ? imageDef.getType() : "container";
    }

    private void buildFromScratch(ImageDef imageDef, Map<String, ImageDef> defs, InstanceName buildName) {
        var canonicalName = imageDef.getName();
        var ancestors = ImageDef.ancestors(imageDef, defs);
        var rootDef = ancestors.isEmpty() ? imageDef : ancestors.get(ancestors.size() - 1);
        var base = resolveTrackedBaseImage(rootDef);
        var image = rootDef.getImage();
        var machineType = activeBuild.machineType();
        var prebaked = false;
        var vmFromUrl = machineType == MachineType.VM && rootDef.getVmImageUrl() != null;

        if (vmFromUrl) {
            // Prebaked VM disk image available: use it directly, without the container tarball
            // the VM never boots, but still say when its pin has a newer release
            var vmAlias = vmImageAlias(rootDef.getImage(), rootDef.getVmImageUrl());
            checkPinnedWarning(rootDef);
            downloadAndAliasImage(vmAlias, rootDef.getVmImageUrl(),
                    base.vmSha256(), base.vmTag(), rootDef);
            image = vmAlias;
            prebaked = true;
        } else {
            // The root's: a child built as another machine type than its parent starts from it too
            ensureBaseImage(rootDef, base);
            prebaked = rootDef.getImageUrl() != null;

            // Prebaked images are container format (.tar.xz) — VMs need a disk image.
            // Detect container-only images and fall back to the standard remote source.
            if (machineType == MachineType.VM && !image.contains(":")) {
                var fingerprint = incus.imageAliasTarget(image);
                if (fingerprint != null) {
                    var imageType = incus.getImageType(fingerprint);
                    if (!"virtual-machine".equals(imageType)) {
                        var os = incus.getImageProperty(fingerprint, "os");
                        var release = incus.getImageProperty(fingerprint, "release");
                        if (os != null && release != null) {
                            image = "images:" + os.toLowerCase() + "/" + release;
                            prebaked = false;
                            BuildOutput.step(format("Base image is container-only, using %s for VM build.", line(image)));
                        } else {
                            throw new RuntimeException(
                                    "Cannot build VM from container image '" + shown(rootDef.getImage()) + "'. "
                                    + "The image lacks OS/release metadata to derive a VM image source.");
                        }
                    }
                }
            }
        }

        requireImageTrustedFor(image, rootDef);

        // Create instance and apply all pre-start configuration before the first boot:
        // for containers, security/idmap config and /dev/net/tun so Incus idmaps the rootfs
        // once and boots once (matching buildFromParent, with raw.idmap active for boot-time
        // host resources); for VMs, expand the disk before first boot so growpart resizes it.
        var hostResources = HostResourceSetup.collectEffective(imageDef, defs);
        // Only an image isx imported from a URL comes back on the next build if it is deleted
        var reimportable = prebaked && !isRemoteImage(image);
        var launched = launchBuildInstance(image, buildName.value(), machineType, canonicalName, reimportable, () -> {
            if (machineType == MachineType.CONTAINER) {
                prepareContainerBeforeBoot(buildName.value(), true);
            } else {
                incus.deviceConfigSet(buildName.value(), "root", "size", ResourceLimits.defaultDiskLimit());
                InstanceLifecycle.prepareVmBuild(incus, buildName.value(), vmBuildMemory(imageDef, defs));
            }
            var dnfWarning = attachBootDevices(buildName.value(), hostResources, machineType, runsProjectCode(imageDef, defs));
            return new Launched(startBuild(buildName, imageDef, defs), dnfWarning);
        });
        var started = launched.started();
        var dnfCacheWarning = launched.dnfCacheWarning();
        awaitBuildReady(buildName, machineType, started);

        var container = Container.forBuildSteps(incus, buildName.value(), BuildOutput.bound(), commandLog());
        var flushes = new GuestFlushes(incus, container, machineType);
        if (machineType == MachineType.CONTAINER) {
            prepareContainerForPackageInstall(container);
            incus.waitForSystemd(buildName.value());
            clearFailedUnits(container);
        }
        BuildOutput.stepDone();
        announceBuildAccounts(imageDef, defs);
        warnDnfCacheUnavailable(dnfCacheWarning);

        BuildOutput.stepStart("Installing trust anchors");
        try (var lock = CertificateAuthority.lockTrust(buildName.value())) {
            installTrustAnchors(incus, buildName.value(), CertificateAuthority.collectTrustAnchors());
        }
        BuildOutput.stepDone();

        if (machineType == MachineType.CONTAINER) {
            waitForIpv4(container);
        }

        BuildOutput.stepStart("Configuring DNS");
        container.sh(
                "sed -i 's/resolve \\[!UNAVAIL=return\\] //' /etc/nsswitch.conf; " +
                "rm -f /etc/resolv.conf; " +
                "printf '%s' '" + ProxyConfig.resolvConfContent(incus) + "' > /etc/resolv.conf")
                .assertSuccess("Failed to configure DNS");
        BuildOutput.stepDone();

        requireBuildAddress(buildName.value(), started);
        waitForNetwork(buildName.value());

        if (machineType == MachineType.VM) {
            // Before the first dnf run below: the resize tools' install is a package install too.
            disableGuestSelinux(container);
            // The prebaked VM image ships these tools; dnf would still spend seconds (tens
            // on a cold cache) loading repo metadata just to find them installed.
            var installDeps = "{ command -v growpart && command -v resize2fs && command -v xfs_growfs; } "
                    + ">/dev/null 2>&1 || " + String.join(" ",
                    dnfCommand("install", "-y", "-q", "cloud-utils-growpart", "e2fsprogs", "xfsprogs"));
            runWithSpinner("Expanding VM root filesystem", "Failed to expand VM root filesystem",
                    state -> state.set(0, stepFrom(container.sh(
                            "{ " + installDeps + "; } && " + VM_ROOT_EXPANSION))));
        }

        if (!prebaked) {
            removePackages(container, imageDef);

            runDnf(flushes, container, "Updating system packages", "Failed to update system packages",
                    dnfCommand("-y", "upgrade"));

            if (machineType == MachineType.VM) {
                BuildOutput.stepStart("Regenerating initramfs for VM");
                container.runQuiet("Failed to regenerate initramfs",
                        "dracut", "--force", "--regenerate-all");
                BuildOutput.stepDone();
            }

            BuildOutput.stepStart("Finalizing DNS configuration");
            container.sh(
                    "systemctl disable --now systemd-resolved 2>/dev/null; " +
                    "systemctl mask systemd-resolved 2>/dev/null; " +
                    "sed -i 's/resolve \\[!UNAVAIL=return\\] //' /etc/nsswitch.conf")
                    .assertSuccess("Failed to finalize DNS configuration");
            BuildOutput.stepDone();

            // Before a package can start one of these units, or a tool write its unit file, which
            // systemctl mask then refuses to replace. The layers mask theirs again after their tools.
            maskServices(container, imageDef);
        }

        if (!prebaked || !container.exec("id", "agentuser").success()) {
            BuildOutput.stepStart("Creating agentuser");
            container.exec("useradd", "-m", "-u", "1000", "-G", "systemd-journal", "agentuser")
                    .assertSuccess("Failed to create agentuser");
            container.sh(AGENT_HOME_OWNERSHIP)
                    .assertSuccess("Failed to set home directory ownership");
            container.exec("mkdir", "-p", "/home/agentuser/inbox")
                    .assertSuccess("Failed to create inbox directory");
            container.sh(
                    "echo 'agentuser ALL=(ALL) NOPASSWD: ALL' > /etc/sudoers.d/agentuser")
                    .assertSuccess("Failed to configure passwordless sudo");
            BuildOutput.stepDone();
        }
        container.sh(
                "echo 'agentuser:100000:65536' > /etc/subuid && " +
                "echo 'agentuser:100000:65536' > /etc/subgid")
                .assertSuccess("Failed to configure subordinate UIDs");

        if (!prebaked) {
            container.sh(
                    "echo 'PROMPT_COMMAND=\"printf \\\"\\033]0;isx:%s\\007\\\" \\\"${HOSTNAME}\\\"\"' >> /home/agentuser/.bashrc")
                    .assertSuccess("Failed to configure .bashrc");
        }
        if (!prebaked) {
            // Enable bash completion
            container.appendToProfile("if [ -f /usr/share/bash-completion/bash_completion ]; then");
            container.appendToProfile("  . /usr/share/bash-completion/bash_completion");
            container.appendToProfile("fi");

            runDnf(flushes, container, "Installing base packages", "Failed to install base packages",
                    dnfCommand("install", "-y", "git", "curl", "which", "procps-ng", "findutils"));
        }

        if (!hostResources.isEmpty()) {
            BuildOutput.step("Applying host resources.");
            HostResourceSetup.applyForBuild(incus, container, hostResources, machineType);
        }

        // Root-first, so each layer's packages, tools, repos and skills are applied in order.
        var chain = ImageDef.chain(imageDef, defs);

        List<ResolvedTool> allTools = List.of();
        var bakedBySetup = new java.util.LinkedHashSet<String>();
        var projectTools = SkillInstaller.ProjectTools.of(toolDefLoader);
        var trust = new GuestProvisioning.TrustBinding(container);
        for (var layer : chain) {
            try (var layerGroup = layerGroup(chain, layer)) {
                // Not a repeat of the removal before the upgrade: the upgrade, the base packages
                // and the parents' layers have installed packages since.
                removePackages(container, layer);
                var toolResolution = collectEffectiveTools(layer, defs);
                enablePackageRepos(flushes, container, layer, toolResolution.effective(), toolResolution.ancestors(), defs);
                installAllPackages(flushes, container, layer, toolResolution.effective(), toolResolution.ancestors(), defs);

                allTools = mergeTools(allTools, toolResolution.effective());
                writeEnvFile(container, imageDef, defs, allTools, canonicalName);
                bakedBySetup.addAll(runToolSetup(container, toolResolution, ImageDef.resolveAccounts(imageDef, defs)));
                maskServices(container, layer);
                installSkills(container, layer, defs, toolResolution.effective(), projectTools);
                // Before the layer's primes, which may use a JDK its tools just installed, run
                // isx-trust themselves, or need it run again (RepoCloner.runPrime).
                trust.bindInstalledRuntimes(layer);
                cloneRepos(container, layer, defs, machineType);
            }
        }
        trustRepos(container, imageDef, defs, allTools);
        var identityStamps = settleIdentities(container, imageDef, defs, started.inheritedIdentities(), bakedBySetup);
        // The last layer's env file already holds every tool: nothing since changed what it writes
        GuestProvisioning.verifyTools(container, allTools, true, verifyingTitle(chain));
        // As in buildFromParent: once, over every layer's tools, after every layer's repos.
        var mcpServers = registerMcpServers(container, imageDef, defs, allTools);
        GuestProvisioning.setLoginRemotes(container, imageDef, defs, allTools);
        writeAgentContext(container, imageDef, defs, allTools, mcpServers, canonicalName);
        trust.bindTrustStores();
        if (machineType == MachineType.VM) {
            assertGuestSelinuxNotEnforcing(container);
        }

        HostResourceSetup.removeBuildDevices(incus, buildName.value(), hostResources);
        new GuestProvisioning(incus).unmountDnfCache(buildName.value(), machineType);

        new GuestProvisioning(incus).cleanCaches(buildName.value());
        // The last command in the guest: what the build wrote is on disk before it counts as built
        flushes.restore(requestedPackages(imageDef, defs, allTools));

        var parentCanonical = imageDef.isRoot() ? null : imageDef.getParent();
        // The release the build started from: a VM's own when it came from vm_image_url
        var startedFrom = vmFromUrl ? base.vmTag() : base.tag();
        var trackedImageTag = Objects.equals(startedFrom, rootDef.getImageTag()) ? null : startedFrom;
        tagTemplateMetadata(buildName.value(), canonicalName, imageDef, parentCanonical, hostResources, defs,
                identityStamps, trackedImageTag);

        stopBuild(buildName, started);
    }

    /**
     * The base image a build from scratch of {@code rootDef} downloads. When it is unpinned,
     * that is the newest published release, so a plain build always tracks the latest base
     * image. The built-in {@code image_tag} (baked into the binary) is only an offline fallback:
     * any failure to reach or read the release list leaves the build on the built-in version.
     * A pin ({@code pinned: true}) opts out.
     * The definition itself is left as loaded: its fingerprint is what the staleness checks
     * compare, and a newer release being published does not change it (#1244).
     */
    BaseImage resolveTrackedBaseImage(ImageDef rootDef) {
        if (rootDef.isPinned()) return BaseImage.of(rootDef);
        var releases = baseImageReleases(rootDef.getImageUrl());
        if (releases == null) return BaseImage.of(rootDef); // not a releases-tracked base image
        // Resolved once per invocation, however many templates are built from scratch on it
        return trackedBaseImages.computeIfAbsent(rootDef.getName(), name -> latestBaseImage(rootDef, releases, false));
    }

    /**
     * As {@link #resolveTrackedBaseImage}, saying nothing: for a plan made while a question may be
     * on screen (#2411). The build resolves it again, and says then what it found.
     */
    static BaseImage trackedBaseImageQuietly(ImageDef rootDef) {
        if (rootDef.isPinned()) return BaseImage.of(rootDef);
        var releases = BaseImageReleases.fromImageUrl(rootDef.getImageUrl());
        return releases == null ? BaseImage.of(rootDef) : latestBaseImage(rootDef, releases, true);
    }

    private static BaseImage latestBaseImage(ImageDef rootDef, BaseImageReleases releases, boolean quiet) {
        java.util.function.Consumer<TerminalText> note = quiet ? message -> {} : message -> BuildOutput.note(message);
        java.util.function.Consumer<TerminalText> step = quiet ? message -> {} : message -> BuildOutput.step(message);
        var builtin = BaseImage.of(rootDef);
        var fallback = format("; using built-in base image (%s).", line(builtin.tag()));
        try {
            // The newest of the built-in's own line: never another Fedora or channel by itself
            var latest = BaseImageAge.trackedRelease(releases.fetchReleases(), BaseImageReleases.Release::tag, builtin.tag());
            if (latest == null || latest.tag().equals(builtin.tag())) return builtin;

            var checksums = releases.fetchChecksums(latest, rootDef.getImageUrl(), rootDef.getVmImageUrl());
            var arch = ImageDef.hostArch();
            if (checksums == null || !checksums.container().containsKey(arch)) {
                note.accept(format("Could not fetch checksums for %s%s", line(latest.tag()), fallback));
                return builtin;
            }
            step.accept(builtin.tag() != null
                    ? format("Tracking latest base image: %s -> %s.", line(builtin.tag()), line(latest.tag()))
                    : format("Tracking latest base image: %s.", line(latest.tag())));
            // A release need not carry the VM image this definition names (the one built from
            // scratch is only in releases from #1255 on): the VM then stays on the built-in
            // release, tag and checksum together, never the built-in checksum under the newer tag.
            if (rootDef.getVmImageUrl() == null || !checksums.vm().containsKey(arch)) {
                if (rootDef.getVmImageUrl() != null) {
                    note.accept(format("%s has no VM image for this definition; a VM build stays on %s.",
                            line(latest.tag()), line(builtin.vmTag())));
                }
                return new BaseImage(latest.tag(), checksums.container(), builtin.vmTag(), builtin.vmSha256());
            }
            return new BaseImage(latest.tag(), checksums.container(), latest.tag(), checksums.vm());
        } catch (IOException e) {
            note.accept(format("Could not read the base-image releases (%s)%s", line(e.getMessage()), fallback));
            return builtin;
        }
    }

    /** The release list a base image is tracked against, or null if it is not tracked; a test seam. */
    BaseImageReleases baseImageReleases(String imageUrl) {
        return BaseImageReleases.fromImageUrl(imageUrl);
    }

    /**
     * The base image releases a build from scratch downloads from, with their per-arch checksums:
     * {@code tag} for the container image, {@code vmTag} for the VM disk image. They differ only
     * when the tracked release has no VM image the definition can use.
     */
    record BaseImage(String tag, Map<String, String> sha256, String vmTag, Map<String, String> vmSha256) {
        static BaseImage of(ImageDef def) {
            return new BaseImage(def.getImageTag(), def.getImageSha256(), def.getImageTag(), def.getVmImageSha256());
        }
    }

    static void checkPinnedWarning(ImageDef imageDef) {
        if (!imageDef.isPinned()) return;
        // A pin an isx before #1563 wrote replaces the whole built-in definition
        if (dev.incusspawn.config.BaseImagePin.isLegacyPin(imageDef)) {
            BuildOutput.note(format("%s was written by an earlier 'isx update-base' and hides every change to the built-in"
                    + " %s. Run 'isx update-base %s' to keep the pin, or 'isx update-base --latest'.",
                    line(imageDef.getSource()), line(imageDef.getName()), line(imageDef.getImageTag())));
        }
        var builtin = ImageDef.loadBuiltinByName(imageDef.getName());
        if (builtin == null || builtin.getImageTag() == null) return;
        var pinnedTag = imageDef.getImageTag();
        var builtinTag = builtin.getImageTag();
        if (pinnedTag != null && isNewerRelease(builtinTag, pinnedTag)) {
            BuildOutput.warn(format("Base image is pinned to %s, but %s is available.", line(pinnedTag), line(builtinTag)),
                    TerminalText.literal("Run 'isx update-base --latest' to update."));
        } else if (pinnedTag != null && BaseImageAge.sameLine(builtinTag, pinnedTag) == Boolean.FALSE) {
            // Another Fedora or channel is neither older nor newer (#1994): said, never urged
            BuildOutput.note(format("Base image is pinned to %s, on another line than the built-in %s."
                    + " 'isx update-base --latest' follows the built-in's line.", line(pinnedTag), line(builtinTag)));
        }
    }

    /**
     * Whether release tag {@code a} is newer than {@code b}, as {@link BaseImageAge} orders them:
     * only within one line (#1994). A tag of another line, or of no known shape, is never newer.
     */
    static boolean isNewerRelease(String a, String b) {
        var order = BaseImageAge.compareTags(a, b);
        return order != null && order > 0;
    }

    private void ensureBaseImage(ImageDef imageDef, BaseImage base) {
        checkPinnedWarning(imageDef);
        downloadAndAliasImage(imageDef.getImage(), imageDef.getImageUrl(),
                base.sha256(), base.tag(), imageDef);
    }

    /**
     * Image property recording which project's project-local template imported an image: the
     * project root, or empty for an import by a trusted definition. Always written after import,
     * so a value shipped in the image tarball itself never survives.
     */
    static final String IMAGE_PROJECT_PROPERTY = "incus-spawn.project";

    private static final java.util.regex.Pattern SHA256_HEX = java.util.regex.Pattern.compile("[0-9a-fA-F]{64}");

    /** Image property recording the URL a base image was imported from, {@code {arch}} and {@code {tag}} filled in. */
    static final String IMAGE_SOURCE_PROPERTY = "incus-spawn.source";
    /** The base image release an import came from; Incus copies it onto each instance as {@code image.*}. */
    static final String IMAGE_TAG_PROPERTY = "incus-spawn.tag";

    /**
     * Local image aliases are shared by every template on the host, so a project-local template
     * that could replace one would swap the base image of the user's own templates (#765). It
     * may therefore only replace images it imported itself, and an image it imported is never
     * reused by a trusted definition: one with an {@code image_url} re-imports it, and any other
     * build refuses it in {@link #requireImageTrustedFor}.
     */
    void downloadAndAliasImage(String localAlias, String imageUrl,
            Map<String, String> sha256Map, String tag, ImageDef owner) {
        if (imageUrl == null || imageUrl.isBlank()) return;
        if (localAlias.contains(":")) return;
        var ownerProject = projectOf(owner);
        // Fail closed: a failed lookup must not read as "no alias" or "imported by a trusted definition".

        var arch = ImageDef.hostArch();
        String expectedSha256 = null;
        if (sha256Map != null) {
            expectedSha256 = sha256Map.get(arch);
        }
        // Incus resolves an image by fingerprint prefix, so a checksum that is not a full
        // SHA-256 would match, and alias, any image starting with it: fail before anything is.
        if (expectedSha256 != null && !SHA256_HEX.matcher(expectedSha256).matches()) {
            throw new IllegalStateException("The " + arch + " checksum of base image '" + shown(localAlias)
                    + "' is not a SHA-256 (64 hex digits): '" + shown(expectedSha256) + "'.");
        }

        var existingFingerprint = incus.imageAliasTargetOrThrow(localAlias);
        if (existingFingerprint != null) {
            var importedBy = importingProject(existingFingerprint);
            if (!ownerProject.isEmpty() && !ownerProject.equals(importedBy)) {
                throw new IllegalStateException("Template '" + shown(owner.getName())
                        + "' is project-local (" + shown(owner.getSource()) + "),\n"
                        + "  and its image_url would replace the existing local image '"
                        + shown(localAlias) + "'.\n"
                        + "  A project-local template may only replace images it imported itself;"
                        + " otherwise a cloned repository could swap the base image of your own templates.\n"
                        + "  Give it an image name of its own, or, if you trust it, move it to "
                        + ImageDef.userImagesDir() + " or a configured search path.");
            }
            var installedTag = incus.getImageProperty(existingFingerprint, IMAGE_TAG_PROPERTY);
            // The tag alone does not say which file of a release was imported: one release carries
            // two VM images (#1255), and an alias imported from one must not pass for the other.
            // A base image is imported from one tarball, whose sha256 Incus makes its fingerprint,
            // so with a checksum to expect the fingerprint says which file it is, for imports by
            // any isx. With none to expect, the import must have recorded the same URL; one that
            // recorded none (isx before #1255) is imported again, once.
            // A fingerprint that is the expected checksum is that file whatever tag it was
            // imported under (a release can carry an unchanged asset), so it is reused as it is.
            var sameFile = expectedSha256 != null
                    ? expectedSha256.equalsIgnoreCase(existingFingerprint)
                    : ImageDef.resolveImageUrl(imageUrl, tag).equals(incus.getImageProperty(existingFingerprint, IMAGE_SOURCE_PROPERTY));
            var sameRelease = expectedSha256 != null || (tag != null && tag.equals(installedTag));
            if (sameRelease && sameFile && ownerProject.equals(importedBy)) {
                BuildOutput.note(format("Base image '%s' is up to date (%s)", line(localAlias), line(tag)));
                return;
            }
            if (!ownerProject.equals(importedBy)) {
                // Why it is replaced is a note: the download and import below are the live steps
                BuildOutput.note(format("Base image '%s' was imported by a project-local template (%s)",
                        line(localAlias), line(importedBy)));
            } else {
                BuildOutput.note(installedTag == null ? format("Base image '%s' is outdated", line(localAlias))
                        : installedTag.equals(tag) ? format("Base image '%s' is outdated (another file of %s)", line(localAlias), line(tag))
                        : format("Base image '%s' is outdated (%s -> %s)", line(localAlias), line(installedTag), line(tag)));
            }
            incus.deleteImageAlias(localAlias);
            incus.deleteImage(existingFingerprint);
        }
        // Incus keeps one image per fingerprint, and a one-tarball import's fingerprint is the
        // tarball's sha256: the expected file already imported under another alias (an older
        // isx's, or none) cannot be imported again, so that image is aliased here as it is. Its
        // properties stay as they are, since the other alias's owner reads them too.
        if (expectedSha256 != null) {
            var fingerprint = expectedSha256.toLowerCase(java.util.Locale.ROOT);
            if (incus.imageExistsOrThrow(fingerprint) && ownerProject.equals(importingProject(fingerprint))) {
                BuildOutput.note(format("Base image '%s': the expected file is already imported, reusing it", line(localAlias)));
                incus.createImageAlias(localAlias, fingerprint);
                return;
            }
        }
        var resolvedUrl = ImageDef.resolveImageUrl(imageUrl, tag);

        var cached = downloadBaseImage(localAlias, resolvedUrl, expectedSha256);
        var fingerprint = importBaseImage(localAlias, cached);

        // Stamped before the alias exists, and verified: setImageProperty fails silently, and
        // a project's import that lost its stamp would pass for a trusted one.
        incus.setImageProperty(fingerprint, IMAGE_PROJECT_PROPERTY, ownerProject);
        // The resulting value is what matters, not whether this particular write landed: a
        // tarball that already carried the expected value is stamped correctly either way.
        boolean stamped;
        try {
            stamped = ownerProject.equals(importingProject(fingerprint));
        } catch (IncusException e) {
            stamped = false;
        }
        if (!stamped) {
            incus.deleteImage(fingerprint);
            throw new IllegalStateException("Could not record which project imported base image '"
                    + shown(localAlias) + "'; the imported image was deleted.");
        }
        // One write, and the source read back like the project: a value the tarball's own
        // metadata carried must not survive a write that did not land, or it could vouch for a
        // file this import is not.
        var stamps = new HashMap<String, String>();
        if (tag != null) stamps.put(IMAGE_TAG_PROPERTY, tag);
        stamps.put(IMAGE_SOURCE_PROPERTY, resolvedUrl);
        incus.setImageProperties(fingerprint, stamps);
        if (!resolvedUrl.equals(incus.getImageProperty(fingerprint, IMAGE_SOURCE_PROPERTY))) {
            incus.deleteImage(fingerprint);
            throw new IllegalStateException("Could not record where base image '"
                    + shown(localAlias) + "' came from; the imported image was deleted.");
        }
        incus.createImageAlias(localAlias, fingerprint);
    }

    /**
     * Fetch a base image tarball into the host download cache, or reuse the cached copy when
     * its checksum still matches. Base images run to gigabytes, so the spinner line shows the
     * percentage, size, rate and time left while the body arrives.
     */
    private Path downloadBaseImage(String alias, String url, String sha256) {
        var progress = new TransferProgress();
        var result = new java.util.concurrent.atomic.AtomicReference<Path>();
        runLiveStep("Downloading base image " + alias, progress::detail,
                "Failed to download base image from " + OutputFormat.oneLine(url), state -> {
                    try {
                        result.set(newDownloadCache().downloadAllowingLocalFile(url, sha256, progress));
                        state.set(0, StepProgress.done(progress.fetched() ? progress.size() : "cached"));
                    } catch (IOException e) {
                        state.set(0, StepProgress.failed(e.getMessage(), null));
                    }
                });
        return result.get();
    }

    /**
     * Import a downloaded tarball into Incus. For a VM disk image this is minutes of unpacking
     * on the Incus side that reports no progress, so the line shows the time spent instead.
     */
    private String importBaseImage(String alias, Path tarball) {
        var start = System.nanoTime();
        var result = new java.util.concurrent.atomic.AtomicReference<String>();
        runLiveStep("Importing base image " + alias + " into Incus",
                () -> formatDuration(System.nanoTime() - start),
                "Failed to import base image " + alias, state -> {
                    try {
                        result.set(incus.importImage(tarball));
                        // The step's line gives the time it took
                        state.set(0, StepProgress.done(null));
                    } catch (RuntimeException e) {
                        state.set(0, StepProgress.failed(e.getMessage(), null));
                    }
                });
        return result.get();
    }

    DownloadCache newDownloadCache() {
        return new DownloadCache();
    }

    /** The {@link #IMAGE_PROJECT_PROPERTY} value for imports on behalf of {@code def}. */
    private static String projectOf(ImageDef def) {
        return def.getProjectRoot() != null ? def.getProjectRoot().toString() : "";
    }

    /**
     * Which project imported the image; empty for a trusted import or one that predates the
     * stamp. Throws when the image cannot be read, rather than mistaking that for "trusted".
     */
    private String importingProject(String fingerprint) {
        var project = incus.imagePropertyOrThrow(fingerprint, IMAGE_PROJECT_PROPERTY);
        return project != null ? project : "";
    }

    /**
     * A build may only start from a local image imported by a trusted definition or by its own
     * project: a trusted template naming an alias without an {@code image_url} never reaches
     * {@link #downloadAndAliasImage}, so this is where a project's import is kept out of it.
     */
    void requireImageTrustedFor(String image, ImageDef rootDef) {
        requireImageTrustedFor(image, rootDef, prompts());
    }

    /**
     * The gate stays shut either way: a refused image is deleted only when someone at a terminal
     * says so, and the build still stops, since what it was about to start from is gone.
     */
    void requireImageTrustedFor(String image, ImageDef rootDef, Prompts prompts) {
        if (isRemoteImage(image)) return; // fetched by Incus itself
        var fingerprint = image.startsWith("sha256:") ? image.substring("sha256:".length())
                : incus.imageAliasTargetOrThrow(image);
        if (fingerprint == null) return;
        var importedBy = importingProject(fingerprint);
        if (importedBy.isEmpty() || importedBy.equals(projectOf(rootDef))) return;
        // The image, the project and the name are a project's choosing: one line each (#1228).
        var shownImage = shown(image);
        var shownProject = shown(importedBy);
        var refused = "Local image '" + shownImage + "' was imported by a project-local template in "
                + shownProject + ",\n"
                + "  so '" + shown(rootDef.getName()) + "' will not be built on it.\n";
        var reimport = " (a template with an image_url re-imports it automatically).";
        if (prompts == null) {
            throw new IllegalStateException(refused + "  Re-run the build in a terminal to remove it" + reimport);
        }
        if (!askYesNo(prompts, "Delete local image '" + shownImage + "' (imported by project "
                + shownProject + ")?", false)) {
            throw new IllegalStateException(refused + "  It was kept, so the build cannot start from it.");
        }
        incus.deleteImageOrThrow(fingerprint);
        throw new IllegalStateException(refused + "  It has been deleted: re-run the build" + reimport);
    }

    /** A started build instance, and the DNF cache warning its boot devices left, if any. */
    record Launched(BuildAccounts.Started started, String dnfCacheWarning) {}

    /**
     * Create the build instance from {@code image} and have {@code prepareAndStart} configure and
     * start it. A cached image whose {@code /sbin/init} cannot exec ("Exec format error", which
     * Incus reports when the start fails and LXC writes to the instance's log) is known to be
     * corrupt. A copy isx can get back is deleted without asking, along with the failed instance:
     * a remote image is fetched again by one more launch, and a local one isx imported from the
     * template's URL ({@code reimportable}) by the next build. A local image isx did not import
     * (no URL to import it from) is left in place: deleting it would lose the only copy.
     */
    <T> T launchBuildInstance(String image, String buildName, MachineType machineType, String templateName,
                              boolean reimportable, Supplier<T> prepareAndStart) {
        var launching = format(machineType == MachineType.VM ? "Launching %s (VM)" : "Launching %s", line(image));
        for (int attempt = 1; ; attempt++) {
            BuildOutput.stepStart(launching);
            try {
                incus.create(image, buildName, machineType, building(buildName));
                return prepareAndStart.get();
            } catch (IncusException e) {
                BuildOutput.stepBreak();
                if (attempt > 1) {
                    if (hasBrokenInit(buildName)) {
                        throw new RuntimeException("The image fetched again for '" + shown(image)
                                + "' has a broken /sbin/init too (Exec format error).", e);
                    }
                    throw e;
                }
                if (!removeBrokenImage(image, buildName, templateName, reimportable, e)) throw e;
            }
        }
    }

    /** {@code remote:alias}; a {@code sha256:} fingerprint names a local image. */
    private static boolean isRemoteImage(String image) {
        return image.contains(":") && !image.startsWith("sha256:");
    }

    /**
     * Whether the build's own instance failed to exec {@code /sbin/init}. An instance that took the
     * name before the create, which the create's failure may be, is not the build's (#3224): it is
     * neither read as the image's fault nor deleted with it.
     */
    private boolean hasBrokenInit(String buildName) {
        var meta = holderOf(incus, buildName);
        return meta != null && Metadata.madeByBuild(buildName, key -> meta.path("config").pathText(key, null))
                && incus.getLog(buildName).contains("Exec format error");
    }

    /**
     * Whether a failed start was a broken cached image, now removed so a fetch can replace it;
     * throws when it was one but cannot be fetched again here. False leaves everything as it was.
     */
    private boolean removeBrokenImage(String image, String buildName, String templateName, boolean reimportable,
                                      IncusException e) {
        if (!hasBrokenInit(buildName)) return false;
        var remote = isRemoteImage(image);
        // Both from the definition: one line each in the refusals below (#1228).
        var shownImage = shown(image);
        var shownName = shown(templateName);
        if (!remote && !reimportable) {
            throw new RuntimeException("The local image '" + shownImage + "' has a broken /sbin/init (Exec format error)."
                    + " isx did not import it, as '" + shownName + "' has no image_url to import it from,"
                    + " so it is left in place: replace the image under that alias, or give the template an"
                    + " image_url, then re-run 'isx build " + shownName + "'.", e);
        }
        var fingerprint = incus.configGet(buildName, "volatile.base_image");
        incus.delete(buildName, true);
        var broken = "The cached image for '" + shownImage + "' has a broken /sbin/init (Exec format error)";
        if (fingerprint.isEmpty()) {
            throw new RuntimeException(broken + ", and Incus did not record which image it was.", e);
        }
        incus.deleteImageOrThrow(fingerprint);
        if (!remote) {
            throw new RuntimeException(broken + ". isx removed it: re-run 'isx build " + shownName
                    + "' to import it again.", e);
        }
        BuildOutput.step(format("%s; removed it, fetching it again.", line(broken)));
        return true;
    }

    /**
     * The liblxc hook that mounts a container's root {@code noatime} on every start (#3026).
     * Incus mounts the root idmapped and {@code relatime}, whatever options the pool has; this
     * bind remount, run before the guest's init, changes only that mount's atime flag. It runs the
     * host's {@code sh} and {@code mount}, and {@code || true} keeps a refused remount from
     * refusing the start, which a failing hook would do: the root then stays {@code relatime}.
     * liblxc runs it as {@code sh -c "exec <value>"}, so the escaped {@code $} leaves the path to
     * the inner shell, which reads it from the environment and never parses it as code.
     */
    static final String ROOT_NOATIME_HOOK =
            "lxc.hook.mount = /bin/sh -c \"mount -o remount,bind,noatime \\\"\\$LXC_ROOTFS_MOUNT\\\" || true\"";

    /**
     * Every container template's {@code raw.lxc}, one key per line: no capability dropped
     * (design/instances.md) and {@link #ROOT_NOATIME_HOOK}. Incus takes the value whole, so a
     * second write of {@code raw.lxc} anywhere would replace both.
     */
    static final String CONTAINER_RAW_LXC = String.join("\n", "lxc.cap.drop =", ROOT_NOATIME_HOOK);

    /**
     * Container-only security settings applied before a build starts: UID mapping (when building
     * from scratch, before a parent copy carries it), nesting, capability retention, the
     * {@code noatime} root, and setxattr interception on Linux. Sent in one PATCH before the first
     * boot so Incus applies the idmap once and never restarts the build container.
     */
    static Map<String, Object> containerSecurityConfig(boolean includeRawIdmap) {
        var config = new LinkedHashMap<String, Object>();
        if (includeRawIdmap) {
            config.put("raw.idmap", HostResourceSetup.RAW_IDMAP);
        }
        config.put("security.idmap.size", "165536");
        config.put("security.nesting", "true");
        if (Platform.isLinux()) {
            config.put("security.syscalls.intercept.setxattr", "true");
        }
        config.put("raw.lxc", CONTAINER_RAW_LXC);
        return config;
    }

    /** The pre-boot container settings and {@code /dev/net/tun}, shared by both build paths so they cannot drift. */
    private void prepareContainerBeforeBoot(String buildName, boolean includeRawIdmap) {
        incus.configUpdate(buildName, containerSecurityConfig(includeRawIdmap));
        incus.deviceAdd(buildName, "tun", "unix-char", HostShare.withAny("a node that opens a tunnel in the container's own network"),
                "source=/dev/net/tun", "path=/dev/net/tun", "mode=0666");
    }

    static final String BUILD_NETWORK_CONFIG = "[Match]\nName=eth0\n\n[Network]\nDHCP=ipv4\n\n[DHCPv4]\nUseDNS=no";

    static String prepareContainerForPackageInstallScript(String root) {
        return "mkdir -p " + root + "/etc/tmpfiles.d; " +
                "tmpfiles_changed=0; " +
                "for f in $(grep -rl '/dev/net/tun\\|/dev/fuse' " + root + "/usr/lib/tmpfiles.d/ 2>/dev/null); do " +
                "  base=$(basename \"$f\"); " +
                "  if [ ! -f \"" + root + "/etc/tmpfiles.d/$base\" ]; then " +
                "    printf '# container override\\n' > \"" + root + "/etc/tmpfiles.d/$base\"; " +
                "    tmpfiles_changed=1; " +
                "  fi; " +
                "done; " +
                // The overrides take effect on the next boot; apply them now, since the build no
                // longer reboots. Units that failed before they existed are cleared by
                // clearFailedUnits once systemd has settled.
                "[ \"$tmpfiles_changed\" = 1 ] && systemd-tmpfiles --create 2>/dev/null; " +
                "mkdir -p " + root + "/usr/share/man/man{1,2,3,4,5,6,7,8,9}; " +
                // Write a temporary DHCP network config for systemd-networkd to use during the build.
                // Branches replace this with a static config at creation time. Containers only:
                // Incus names a container's NIC eth0, a VM's keeps its own name (#997).
                // On a child build whose parent already carries this file and an active networkd,
                // skip the rewrite and restart so eth0 keeps its DHCP lease without re-negotiating.
                "mkdir -p " + root + "/etc/systemd/network; " +
                "net=" + root + "/etc/systemd/network/10-eth0.network; " +
                "want='" + BUILD_NETWORK_CONFIG + "'; " +
                "if [ ! -f \"$net\" ] || [ \"$(cat \"$net\" 2>/dev/null)\" != \"$want\" ]; then " +
                "  printf '%s\\n' \"$want\" > \"$net\"; " +
                "  systemctl enable systemd-networkd 2>/dev/null; " +
                "  systemctl restart systemd-networkd 2>/dev/null; " +
                "elif ! systemctl is-active --quiet systemd-networkd 2>/dev/null; then " +
                "  systemctl enable --now systemd-networkd 2>/dev/null; " +
                "fi; " +
                "true";
    }

    private void prepareContainerForPackageInstall(Container container) {
        container.sh(prepareContainerForPackageInstallScript(""))
                .assertSuccess("Failed to prepare the build for installing packages");
    }

    /**
     * Clear the failed mark of the units that failed during the build's boot, such as those that
     * wanted the devices the tmpfiles overrides now leave alone. It runs after
     * {@code waitForSystemd}, so it also clears a unit that failed while boot was still under way.
     * That wait only warns when it times out, and this runs anyway, so a unit that fails after it
     * keeps its mark. The reset does not start a unit again. The mark lives only while systemd
     * runs: no later build step reads it, and the template's stop discards it.
     */
    private static void clearFailedUnits(Container container) {
        container.sh("systemctl reset-failed 2>/dev/null; true");
    }

    private List<ResolvedTool> resolveTools(ImageDef imageDef) {
        return BuildTools.resolveTools(imageDef, toolDefLoader, toolSetups, false);
    }

    /**
     * Bring the identities this image bakes in line with its accounts, once its tools are set up,
     * and say what to stamp for them: decided by what the guest holds, not by what config.yaml
     * says it should.
     *
     * <p>Re-derives what the parent baked from an account that has since changed -- another
     * account chosen, or its token replaced with another user's (#281). The copy carries the
     * parent's {@code account-identity} stamps along with its {@code .gitconfig}, and the tools'
     * setup skips an identity that is already present, so without this a rebuilt child would
     * keep the parent's identity while its stamp claimed the current one -- hiding it from the
     * reconcile at branch time too.
     *
     * <p>Also re-derives an identity the guest lacks though an account could supply it
     * ({@link dev.incusspawn.tool.ToolSetup#lacksBakedIdentity}, one exec for gh): a parent
     * built while no token was configured, whether it is stamped
     * {@link Metadata#ACCOUNT_IDENTITY_NONE}, unstamped by an older isx, or stamped by an older
     * isx with an identity it never got. A parent with no stamp but an identity -- built before
     * stamps existed -- keeps it. Where no account can supply one the stamp says
     * {@link Metadata#ACCOUNT_IDENTITY_NONE}, so configuring one later is reconciled on the
     * branches. A failure to re-derive fails the build rather than produce a template whose
     * stamp lies.
     *
     * @param bakedBySetup the namespaces a tool's install or reconfigure in this build already
     *                     baked from its accounts ({@link GuestProvisioning#runToolSetup})
     * @return the stamps {@link #putBuildVersion} adds to the template's metadata once the build is done
     */
    private Map<String, String> settleIdentities(Container container, ImageDef imageDef, Map<String, ImageDef> defs,
                                                 Map<String, String> inherited, java.util.Set<String> bakedBySetup) {
        var config = SpawnConfig.load();
        var setups = AccountSelection.namespaceSetups(config, toolDefLoader);
        var rederivable = AccountSelection.rederivableNamespaces(imageDef, defs, toolDefLoader.allToolSetups(), setups);
        var stamps = BuildAccounts.settleIdentities(container, config, setups, ImageDef.resolveAccounts(imageDef, defs),
                rederivable, inherited, bakedBySetup, BuildOutput.bound());
        var gitHub = dev.incusspawn.config.AccountResolver.usableAccountNames(config, dev.incusspawn.tool.GhSetup.NAMESPACE).isEmpty()
                ? AgentGitIdentity.GitHub.NONE
                : rederivable.contains(dev.incusspawn.tool.GhSetup.NAMESPACE) ? AgentGitIdentity.GitHub.INSTALLED
                : AgentGitIdentity.GitHub.NOT_INSTALLED;
        // In /etc/gitconfig, which the account's ~/.gitconfig overrides, so it changes nothing
        // the stamps above decided (#2410)
        var agents = installsCodingAgent(imageDef, defs, toolDefLoader.allToolSetups());
        AgentGitIdentity.applyAndReport(container, config.gitIdentity(), gitHub, agents, BuildOutput.bound());
        return stamps;
    }

    /**
     * Whether {@code imageDef}'s chain installs a coding agent, with what each tool requires: a
     * tool that requires an agent installs it (headroom, claude). tpl-minimal, built first for
     * tpl-agent, installs none, so it says nothing of agents' Git identity (#2528).
     */
    static boolean installsCodingAgent(ImageDef imageDef, Map<String, ImageDef> defs, Map<String, dev.incusspawn.tool.ToolSetup> tools) {
        var installed = new java.util.LinkedHashSet<String>();
        ImageDef.chain(imageDef, defs).stream()
                .flatMap(layer -> layer.getTools().stream())
                .forEach(ref -> dev.incusspawn.tool.ToolSetup.addWithRequires(ref.getName(), tools, installed));
        return installed.stream().map(tools::get).anyMatch(setup -> setup != null && setup.codingAgent());
    }

    /** Containers only: a VM's build has no step between its start and the mirror wait. */
    private void waitForIpv4(Container container) {
        BuildOutput.stepStart("Waiting for network");
        requireNetwork(GuestNetwork.waitForAddress(incus, container.name()));
    }

    private void waitForNetwork(String container) {
        BuildOutput.stepStart("Waiting for the Fedora mirror");
        requireNetwork(GuestNetwork.waitForMirror(incus, container));
    }

    private static void requireNetwork(String failure) {
        if (failure == null) {
            BuildOutput.stepDone();
            return;
        }
        BuildOutput.stepBreak();
        throw new RuntimeException(failure);
    }

    void stampBuildVersion(String container, dev.incusspawn.config.ImageDef imageDef,
                                    Map<String, String> identityStamps) {
        var updates = new LinkedHashMap<String, Object>();
        putBuildVersion(updates, imageDef, identityStamps);
        incus.configUpdate(container, updates);
    }

    /**
     * Add the build's version and definition fingerprint to {@code updates}, with what this
     * template baked from each namespace's account ({@link #settleIdentities}). The pins themselves were stamped before the build started
     * ({@link BuildAccounts#start}).
     *
     * <p>They travel to every branch through the CoW copy. The stamps are what
     * {@link dev.incusspawn.config.AccountSelection#incompatibilityReason} compares against to
     * refuse a swap that the baked environment could not honour, and what the reconcile at
     * branch time re-derives from.
     */
    private void putBuildVersion(Map<String, Object> updates, dev.incusspawn.config.ImageDef imageDef,
                                 Map<String, String> identityStamps) {
        var info = BuildInfo.instance();
        updates.put(Metadata.BUILD_VERSION, info.version());
        updates.put(Metadata.BUILD_SHA, info.gitSha());
        updates.put(Metadata.DEFINITION_SHA,
                imageDef.contentFingerprint(computeToolFingerprints(imageDef, toolDefLoader)));
        updates.putAll(identityStamps);
    }

    /**
     * The missing accounts a run that confirms per template asks for once its first build goes
     * ahead, so nobody types a secret for a rebuild they then turn down (#2405); null once asked.
     */
    private Runnable pendingAccountAsk;

    /** Runs {@link #pendingAccountAsk}, once. */
    void askPendingAccounts() {
        var ask = pendingAccountAsk;
        pendingAccountAsk = null;
        if (ask != null) ask.run();
    }

    /**
     * What every build path checks before building anything, given exactly the templates it may
     * build: refusals first, then the credentials whose absence {@code isx branch} would refuse.
     * For a run that asks to go ahead first: when missing accounts would be
     * asked for, that waits until the batch is confirmed, so nobody types a secret for a rebuild
     * they then turn down (#2405).
     *
     * @return whether the caller asks for them, with {@link #warnUnbranchable}, once confirmed
     */
    private boolean preflightBeforeConfirm(Collection<String> templates, Map<String, ImageDef> defs) {
        requireValidAccounts(templates, defs);
        requireConsistentRepos(templates, defs);
        if (asksForAccounts()) return true;
        warnUnbranchable(templates, defs);
        return false;
    }

    /** Whether a missing account would be asked for, rather than only warned of. */
    private boolean asksForAccounts() {
        return askForAccounts && !yes && accountSetup().prompts() != null;
    }

    /**
     * Refuses, naming every one at once, when a template this run builds lists a tool isx does not
     * know, or one of its tools requires one: the image would lack it, and a typo in {@code tools:}
     * used to cost only a warning (#2291). Only the build refuses; the template check warns, so a
     * template can be saved before its tools are defined.
     * <p>
     * {@code templates} are those the run is sure to build: an ancestor it builds only when missing
     * or outdated is checked by {@link #buildSingleImage} once it is, so a built parent's tool never
     * refuses its child. Each template's tools are those its build applies ({@link #toolLayers}).
     */
    private void requireKnownTools(Collection<String> templates, Map<String, ImageDef> defs) {
        if (reportUnbuildableTools(templates.stream().map(defs::get).toList(), defs)) throw new BuildFailedException();
    }

    /**
     * Both refusals, each reported whatever the other found: whether either refused. Each layer's
     * entries are resolved once, for both.
     */
    private boolean reportUnbuildableTools(List<ImageDef> templates, Map<String, ImageDef> defs) {
        var checked = new ArrayList<LayerChecks>();
        for (var template : templates) {
            for (var layer : toolLayers(template, defs)) {
                checked.add(new LayerChecks(layer, BuildTools.checkEntries(layer, toolDefLoader, toolSetups)));
            }
        }
        return reportUnknownTools(checked) | reportUnsupportedTools(checked) | reportConflictingTools(templates, defs);
    }

    /**
     * Refuses, naming every pair at once, when a template this run builds would hold two tools of
     * which one lists the other under {@code conflicts}, such as {@code docker} and {@code podman},
     * which both install the {@code docker} command. The whole chain counts, so a tool an ancestor
     * installed clashes with one its child adds.
     */
    private boolean reportConflictingTools(List<ImageDef> templates, Map<String, ImageDef> defs) {
        var conflicts = new LinkedHashSet<String>();
        for (var template : templates) {
            conflicts.addAll(BuildTools.conflictingTools(template, defs, toolDefLoader, toolSetups));
        }
        if (conflicts.isEmpty()) return false;
        var details = new ArrayList<TerminalText>();
        conflicts.forEach(why -> details.add(lines(why)));
        details.add(TerminalText.literal("Remove one of the two tools from 'tools:', in this template or the one that lists it."));
        var header = TerminalText.literal(conflicts.size() == 1 ? "Cannot build: two tools cannot share an image."
                : "Cannot build: tools that cannot share an image.");
        BuildOutput.error(header, details.toArray(TerminalText[]::new));
        return true;
    }

    /** A layer's {@code tools:} entries, resolved as its build resolves them. */
    private record LayerChecks(ImageDef layer, List<BuildTools.EntryCheck> checks) {}

    /** The architecture this host's instances have, and so every build's; a test sets it. */
    String architecture = ImageDef.hostArch();

    /**
     * Refuses, naming every one at once, when a template this run builds would install a tool
     * that cannot be installed on this host's architecture (#2357): a tool with no distribution
     * for it. The image would lack the tool, or hold only part of it, and a warning is easily
     * missed, so the build fails rather than skips it, before anything is created.
     */
    private boolean reportUnsupportedTools(List<LayerChecks> checked) {
        var unsupported = new LinkedHashSet<String>();
        for (var layerChecks : checked) {
            var layer = layerChecks.layer();
            for (var check : layerChecks.checks()) {
                var entry = layer.getTools().get(check.entry()).getName();
                for (var tool : check.reached()) {
                    var reason = tool.unsupportedOn(architecture);
                    if (reason == null) continue;
                    unsupported.add(BuildTools.unsupportedTool(layer.getName(), entry, tool.name(), reason));
                }
            }
        }
        if (unsupported.isEmpty()) return false;
        var details = new ArrayList<TerminalText>();
        unsupported.forEach(why -> details.add(lines(why)));
        details.add(TerminalText.literal("Remove the tool from 'tools:', or build the template on a host the tool supports."));
        BuildOutput.error(format(unsupported.size() == 1 ? "Cannot build: a tool has no distribution for %s."
                : "Cannot build: tools have no distribution for %s.", line(architecture)), details.toArray(TerminalText[]::new));
        return true;
    }

    /** {@link #requireKnownTools}'s check: whether it reported an unknown tool. */
    private boolean reportUnknownTools(List<LayerChecks> checked) {
        // A set: a tool listed twice, required twice, or in a layer two targets share, is named once
        var unknown = new LinkedHashSet<String>();
        var refused = new LinkedHashSet<String>();
        for (var layerChecks : checked) {
            var layer = layerChecks.layer();
            for (var check : layerChecks.checks()) {
                for (var problem : check.problems()) {
                    if (problem.kind() != BuildTools.Problem.Kind.UNKNOWN) continue;
                    unknown.add(BuildTools.unknownTool(layer.getName(), problem));
                    refused.add(layer.getName());
                }
            }
        }
        if (unknown.isEmpty()) return false;
        var advice = TerminalText.literal("Define each tool in a tool file, or remove it from 'tools:'; 'isx tools list' lists the tools.");
        if (unknown.size() == 1) {
            BuildOutput.error(format("Cannot build: %s", lines(unknown.getFirst())), advice);
        } else {
            var details = new ArrayList<TerminalText>();
            unknown.forEach(why -> details.add(lines(why)));
            details.add(advice);
            var header = refused.size() == 1
                    ? format("Cannot build: template '%s' uses tools isx does not know.", line(refused.getFirst()))
                    : TerminalText.literal("Cannot build: templates use tools isx does not know.");
            BuildOutput.error(header, details.toArray(TerminalText[]::new));
        }
        return true;
    }

    /**
     * The templates whose {@code tools:} the build of {@code imageDef} applies, as {@link #buildInto}
     * decides: its own, or, built from scratch (a root, or a VM over a container parent), every
     * layer of its chain.
     */
    private List<ImageDef> toolLayers(ImageDef imageDef, Map<String, ImageDef> defs) {
        return isTypeChange(imageDef, defs, effectiveMachineType(imageDef)) ? ImageDef.chain(imageDef, defs) : List.of(imageDef);
    }

    /**
     * Whether the build asks, at a terminal, for the accounts its templates lack (#2405). For a
     * caller that has just asked for them itself, as the planned first run of {@code isx init}
     * will (#2412), and must not ask again for a credential the person has just declined.
     */
    boolean askForAccounts = true;

    /**
     * The namespaces whose account the caller asked for just before this build and that still have
     * none, as {@code isx workshop review} does (#3606): the build does not ask for a credential of
     * those again, whichever tool reads it, but warns of it. It asks for the others.
     */
    Set<String> accountsAsked = Set.of();

    /** Whether {@link #warnUnbranchable} warns about missing accounts; false in {@code isx init}, whose closing box lists them. */
    boolean warnMissingAccounts = true;

    /** What was said already of the accounts the tools are given; {@code isx init} hands its own on to its build. */
    AccountWarnings accountWarnings = new AccountWarnings();

    /** Who asks for the accounts a build lacks: init's credential steps, at a terminal; overridden by tests. */
    InitCommand accountSetup() {
        return new InitCommand();
    }

    /**
     * Ask, at a terminal and unless {@code --yes} was given, for each account a template needs
     * that is not configured (#2405), then warn, before the build's time is spent, about each one
     * still missing: the build goes ahead, but {@code isx branch} refuses its instances (#1438).
     */
    private void warnUnbranchable(Collection<String> templates, Map<String, ImageDef> defs) {
        if (warnMissingAccounts) warnMissing(templates, defs);
        warnOfAccounts(templates, defs);
    }

    /** {@link #warnUnbranchable}'s accounts that are missing, after asking for them. */
    private void warnMissing(Collection<String> templates, Map<String, ImageDef> defs) {
        var missing = missingCredentials(templates, defs);
        if (missing == null) return;
        var toAsk = new LinkedHashMap<>(missing);
        toAsk.keySet().removeIf(credential -> accountsAsked.contains(credential.namespace()));
        if (!toAsk.isEmpty() && asksForAccounts() && askedForMissing(toAsk)) {
            missing = missingCredentials(templates, defs);
            if (missing == null) return;
        }
        missing.forEach((credential, names) -> {
            // Wrapped to init's frame, which a first run's build prints inside (#2528)
            var wrapped = new ArrayList<TerminalText>();
            Stream.concat(unbranchable(credential, names).stream(), credential.notes().stream())
                    .forEach(said -> Lines.wrap(said, Lines.WIDTH - 2).forEach(part -> wrapped.add(line(part))));
            BuildOutput.warn(wrapped.getFirst(), wrapped.subList(1, wrapped.size()).toArray(TerminalText[]::new));
        });
    }

    /**
     * Says what a tool of {@code templates} cannot do with an account it is given, though the
     * build and the branch go ahead (#3211): Copilot CLI on a GitHub account holding a classic
     * token. Each warning once, naming the templates it is said for.
     */
    private void warnOfAccounts(Collection<String> templates, Map<String, ImageDef> defs) {
        accountWarnings.sayOfTemplates(() -> CredentialCheck.warningsByTemplate(SpawnConfig.load(), templates, defs,
                toolDefLoader.allToolSetups()), BuildCommand::warnAccount);
    }

    /** {@code warning}, naming the templates it is said for, wrapped to init's frame. */
    static void warnAccount(ToolSetup.CredentialWarning warning, List<String> templates) {
        Lines.warnWrapped(warning.message(),
                Stream.concat(Stream.of("Templates that use it: " + String.join(", ", templates) + "."),
                        warning.details().stream()).toArray(String[]::new));
    }

    /** Each credential {@code templates} lack, with the templates that need it; null when it cannot be told. */
    private Map<CredentialCheck.Missing, List<String>> missingCredentials(Collection<String> templates,
                                                                         Map<String, ImageDef> defs) {
        try {
            return CredentialCheck.missingByCredential(SpawnConfig.load(), templates, defs, toolDefLoader);
        } catch (RuntimeException e) {
            // Only advice: whatever stops this check, the build and the branch report themselves
            ClientLog.warn("Missing-credential check skipped: " + e);
            return null;
        }
    }

    /** Asks for {@code missing}: whether any account was set up. A failed step does not stop the build. */
    private boolean askedForMissing(Map<CredentialCheck.Missing, List<String>> missing) {
        var setup = accountSetup();
        try {
            return setup.askForMissing(missing, accountWarnings);
        } catch (Exception e) {
            BuildOutput.warn(format("Account setup failed: %s", lines(e.getMessage())),
                    TerminalText.literal("The build goes on; 'isx account add' sets the account up later."));
            // Something may have been written before it failed
            return true;
        }
    }

    /**
     * That {@code isx branch} refuses {@code refused} while {@code credential} is not configured,
     * and the command that configures it: one sentence a line, not yet wrapped (#1438, #2528).
     */
    static List<String> unbranchable(CredentialCheck.Missing credential, List<String> refused) {
        var one = refused.size() == 1;
        var names = one ? refused.getFirst()
                : String.join(", ", refused.subList(0, refused.size() - 1)) + " or " + refused.getLast();
        return List.of("'isx branch' cannot copy " + names + " until a credential "
                        + (one ? "it needs" : "they need") + " is set up.",
                (one ? "It needs: " : "They need: ") + credential.credential() + ".",
                "'" + credential.command() + "' sets it up.");
    }

    /**
     * Fail the build up front when a template about to be built names an account that is not
     * configured: otherwise it surfaces as an unhandled exception partway through a build, from
     * ClaudeSetup.envEntries or the metadata stamp. Each build path passes exactly the templates
     * it may build, so a broken definition elsewhere never blocks an unrelated build (#805).
     */
    private static void requireValidAccounts(Collection<String> templates, Map<String, ImageDef> defs) {
        // A skipped template never reaches here, so this refuses only what the run would build
        var accountError = validateTemplateAccounts(templates, defs);
        if (accountError != null) {
            BuildOutput.error(format("Cannot build: %s", lines(accountError)));
            throw new BuildFailedException();
        }
    }

    /** Refuses before any build work when a template redeclares a repo destination differently (#1394). */
    private static void requireConsistentRepos(Collection<String> templates, Map<String, ImageDef> defs) {
        for (var name : templates) {
            var conflict = ImageDef.repoConflict(defs.get(name), defs);
            if (conflict != null) {
                BuildOutput.error(format("Cannot build: %s", lines(conflict)));
                throw new BuildFailedException();
            }
        }
    }

    /**
     * The first of {@code templates} whose {@code accounts:} names something that is not
     * configured, or null when all of them resolve. Only definitions that select anything are
     * examined, so a host with no named accounts pays nothing.
     */
    static String validateTemplateAccounts(Collection<String> templates, Map<String, ImageDef> defs) {
        var errors = templateAccountErrors(templates, defs, true);
        if (errors.isEmpty()) return null;
        var first = errors.entrySet().iterator().next();
        return "template '" + shown(first.getKey()) + "': " + first.getValue();
    }

    /**
     * Each of {@code templates} whose {@code accounts:} names something that is not configured,
     * in order, with why; only the first when {@code firstOnly}.
     */
    private static Map<String, String> templateAccountErrors(Collection<String> templates, Map<String, ImageDef> defs,
                                                             boolean firstOnly) {
        var errors = new LinkedHashMap<String, String>();
        SpawnConfig config = null;
        for (var name : templates) {
            var selection = ImageDef.resolveAccounts(defs.get(name), defs);
            if (selection.isEmpty()) continue;
            if (config == null) config = SpawnConfig.load();
            try {
                AccountSelection.validate(config, selection);
            } catch (dev.incusspawn.config.AccountResolver.UnknownAccountException e) {
                // The namespace and account come from the template's accounts: map (#1228).
                errors.put(name, shown(e.getMessage()));
                if (firstOnly) break;
            }
        }
        return errors;
    }

    /**
     * Under {@code --skip-missing-accounts}, the templates of a batch to leave out, each named in a
     * warning before anything is built (#2345): every one whose {@code accounts:} names an account
     * that is not configured, and every one that inherits from such a one, since its build would
     * copy an image this run did not build. Without the flag, none: the preflight refuses the run.
     */
    private Set<String> skippedForAccounts(List<String> templates, Map<String, ImageDef> defs) {
        if (!skipMissingAccounts) return Set.of();
        var errors = templateAccountErrors(templates, defs, false);
        if (errors.isEmpty()) return Set.of();
        // Each skipped template under the first template of its chain that names a missing account
        var byCause = new LinkedHashMap<String, List<String>>();
        for (var name : templates) {
            ImageDef.chain(defs.get(name), defs).stream()
                    .map(ImageDef::getName)
                    .filter(errors::containsKey)
                    .findFirst()
                    .ifPresent(cause -> byCause.computeIfAbsent(cause, k -> new ArrayList<>()).add(name));
        }
        var skipped = new LinkedHashSet<String>();
        byCause.forEach((cause, names) -> {
            skipped.addAll(names);
            var inheriting = names.stream().filter(n -> !n.equals(cause)).toList();
            var details = new ArrayList<TerminalText>();
            details.add(lines(errors.get(cause)));
            if (!inheriting.isEmpty()) {
                details.add(format(inheriting.size() == 1 ? "Also skipped, since it inherits from it: %s."
                        : "Also skipped, since they inherit from it: %s.", line(OutputFormat.andList(inheriting))));
            }
            BuildOutput.warn(format("Skipped template '%s': an account it selects is not configured.", line(cause)),
                    details.toArray(TerminalText[]::new));
        });
        return skipped;
    }

    /**
     * Start the stopped build container, first making it known to the proxy as its template
     * with fresh proofs, for explicit account pins and defaults alike: see {@link BuildAccounts#start}.
     */
    BuildAccounts.Started startBuild(InstanceName buildName, ImageDef imageDef, Map<String, ImageDef> defs) {
        return BuildAccounts.start(incus, buildName, ImageDef.resolveAccounts(imageDef, defs),
                imageDef.getName(), ProxyService::signalAccountRefresh);
    }

    /** Wait for the build {@link #startBuild} started, starting a VM Incus stopped on the host once more (#2675). */
    private void awaitBuildReady(InstanceName buildName, MachineType machineType, BuildAccounts.Started started) {
        HostSideStart.retryOnce(incus, buildName, BuildOutput.bound(), () -> incus.waitForReady(buildName.value(),
                machineType, dev.incusspawn.proxy.InstanceSecret.GUEST_SCRIPT, started.guestEnv()));
    }

    /** Fail the build if its guest did not take the address {@link #startBuild} gave it. */
    void requireBuildAddress(String buildName, BuildAccounts.Started started) {
        if (started.address() != null) {
            InstanceNetwork.requireBuildAddress(incus, buildName, started.address());
        }
    }

    /** Stop the finished template and give back the address {@link #startBuild} gave it. */
    void stopBuild(InstanceName buildName, BuildAccounts.Started started) {
        BuildAccounts.revoke(incus, buildName.value());
        ProxyService.signalAccountRefresh();
        BuildAccounts.clearGuestProofs(incus, buildName.value());
        BuildOutput.stepStart("Stopping the build");
        incus.stop(buildName.value());
        BuildOutput.stepDone();
        if (started.address() != null) InstanceNetwork.releaseBuildAddressOrWarn(incus, buildName, BuildOutput.bound());
    }

    /** Say which accounts the build is served, so a wrong one is not silent. */
    private static void announceBuildAccounts(ImageDef imageDef, Map<String, ImageDef> defs) {
        var selection = ImageDef.resolveAccounts(imageDef, defs);
        if (!selection.isEmpty()) {
            BuildOutput.step(format("Credential accounts: %s.", line(AccountSelection.describe(selection))));
        }
    }

    BuildSource collectBuildSource(ImageDef imageDef, Map<String, ImageDef> defs) {
        var definitions = new LinkedHashMap<String, ImageDef>();
        var tools = new LinkedHashMap<String, dev.incusspawn.tool.ToolDef>();
        var toolInstances = new LinkedHashMap<String, BuildSource.ToolInstance>();
        var sources = new LinkedHashMap<String, String>();
        var projectRoots = new LinkedHashMap<String, String>();

        var visited = new HashSet<String>();
        var installed = new BuildTools.Installed(BuildTools.finder(toolDefLoader, toolSetups));
        for (var current : ImageDef.chain(imageDef, defs).reversed()) {
            definitions.put(current.getName(), current);
            sources.put(current.getName(), current.getSource());
            if (current.getProjectRoot() != null) {
                projectRoots.put(current.getName(), current.getProjectRoot().toString());
            }
            collectToolDefs(current, tools, visited);
            installed.add(current, resolveTools(current));
        }
        // What the build installs, as BuildTools resolves it: one fold for both (#2829)
        installed.tools().forEach((name, tool) -> {
            if (!tool.parameters().isEmpty()) toolInstances.put(name, new BuildSource.ToolInstance(name, tool.parameters()));
        });

        var buildSource = new BuildSource(definitions, tools, toolInstances, sources);
        buildSource.setProjectRoots(projectRoots);
        return buildSource;
    }

    private void collectToolDefs(ImageDef imageDef, Map<String, dev.incusspawn.tool.ToolDef> tools,
                                  Set<String> visited) {
        var toolRefs = imageDef.getTools();
        if (toolRefs == null) return;
        for (var toolRef : toolRefs) {
            collectToolDefRecursive(toolRef.getName(), tools, visited);
        }
    }

    private void collectToolDefRecursive(String name, Map<String, dev.incusspawn.tool.ToolDef> tools,
                                          Set<String> visited) {
        if (!visited.add(name)) return;
        var setup = toolDefLoader.find(name);
        if (setup instanceof YamlToolSetup yts) {
            tools.put(name, yts.toolDef());
            var deps = yts.toolDef().getRequires();
            if (deps != null) {
                for (var depRef : deps) {
                    collectToolDefRecursive(depRef.getName(), tools, visited);
                }
            }
        }
    }

    void tagTemplateMetadata(String buildName, String canonicalName, ImageDef imageDef,
                                    String parentCanonicalName,
                                    List<ImageDef.HostResource> hostResources,
                                    Map<String, ImageDef> defs,
                                    Map<String, String> identityStamps, String trackedImageTag) {
        var effectiveDefaultAction = resolveEffectiveDefaultAction(imageDef, defs);
        if (effectiveDefaultAction != null) {
            validateDefaultAction(effectiveDefaultAction, imageDef, defs);
        }
        // Single PATCH instead of 14+ sequential configSet/configUnset calls (each rewrites backup.yaml in Incus)
        var updates = new LinkedHashMap<String, Object>();
        updates.put(Metadata.TYPE, Metadata.TYPE_BASE);
        updates.put(Metadata.PROFILE, canonicalName);
        updates.put(Metadata.INSTANCE_MODE, effectiveType(imageDef));
        if (parentCanonicalName != null) {
            updates.put(Metadata.PARENT, parentCanonicalName);
        }
        updates.put(Metadata.CREATED, Metadata.now());
        putBuildVersion(updates, imageDef, identityStamps);
        var memoryNeed = memoryNeed(imageDef, defs);
        if (memoryNeed != null) {
            updates.put(Metadata.MEMORY_NEED, memoryNeed.stamp());
        } else if (parentCanonicalName != null) {
            // A copy of the parent carries the parent's: a definition that dropped its need drops it here too
            updates.put(Metadata.MEMORY_NEED, null);
        }
        if (!hostResources.isEmpty()) {
            updates.put(Metadata.HOST_RESOURCES, HostResourceSetup.serialize(hostResources));
        }
        var buildSource = collectBuildSource(imageDef, defs);
        buildSource.setTrackedImageTag(trackedImageTag);
        updates.put(Metadata.BUILD_SOURCE, buildSource.toJson());

        var effectiveWorkdir = resolveEffectiveWorkdir(imageDef, defs);
        if (effectiveWorkdir != null) {
            updates.put(Metadata.WORKDIR, effectiveWorkdir);
        }
        if (imageDef.getShellCommand() != null && !imageDef.getShellCommand().isBlank()) {
            updates.put(Metadata.SHELL_COMMAND, imageDef.getShellCommand());
        }
        updates.put(Metadata.DEFAULT_ACTION, effectiveDefaultAction);
        incus.configUpdate(buildName, updates);
    }

    /**
     * Bring the default-action stamp of every up-to-date template in line with its definition
     * (#284). default-action is left out of the fingerprint, since changing it does not change
     * the image, so editing it never makes a template outdated and would otherwise never reach
     * the stamp ActionResolver falls back to. One list request covers every template, whichever
     * ones this build skipped; a stamp is written only where it differs.
     */
    void syncDefaultActions(Map<String, ImageDef> defs) {
        JqValue instances;
        try {
            instances = incus.listJsonConfig();
        } catch (IncusException e) {
            BuildOutput.warn(format("Could not sync default-action onto templates: %s", lines(BaseCommand.failure(e))));
            return;
        }
        for (var instance : instances.asList()) {
            var name = instance.pathText("name", "");
            var def = defs.get(name);
            var config = instance.getField("config");
            if (def == null || !Metadata.TYPE_BASE.equals(config.pathText(Metadata.TYPE, ""))) continue;
            var chain = definitionChain(def, defs);
            if (chain == null) continue;
            var effective = resolveEffectiveDefaultAction(def, defs);
            if (Objects.requireNonNullElse(effective, "").equals(config.path(Metadata.DEFAULT_ACTION).asText(""))) {
                continue;
            }
            // Any template may fail here, e.g. on tool parameters that no longer validate. It is
            // not the one this build was about, so it must not turn a finished build into an error.
            try {
                if (!builtFromCurrentChain(chain, config)) continue;
                if (effective != null) {
                    incus.configSet(name, Metadata.DEFAULT_ACTION, effective);
                } else {
                    incus.configUnset(name, Metadata.DEFAULT_ACTION);
                }
            } catch (RuntimeException e) {
                BuildOutput.warn(format("Could not sync default-action onto %s: %s", line(name), lines(BaseCommand.failure(e))));
            }
        }
    }

    /**
     * {@code def} and its ancestors, child first, or null when the chain does not reach a root
     * in {@code defs}: with a parent's definition gone, its default-action is unknown.
     */
    static List<ImageDef> definitionChain(ImageDef def, Map<String, ImageDef> defs) {
        var chain = new ArrayList<ImageDef>();
        var seen = new HashSet<String>();
        for (var current = def; current != null; current = defs.get(current.getParent())) {
            if (!seen.add(current.getName())) return null;
            chain.add(current);
            if (current.isRoot()) return chain;
        }
        return null;
    }

    /**
     * Whether a template is the build of {@code chain} as it stands, and so may take its
     * default-action: its own definition-sha is current, and its build-source recorded every
     * ancestor with the definition and project it has now (an ancestor's tools are not
     * compared). An outdated template, or one built before a parent changed, keeps the stamp
     * that matches what it has installed until it is rebuilt, and a template built from another
     * project's definitions is not theirs to change.
     */
    private boolean builtFromCurrentChain(List<ImageDef> chain, JqValue config) {
        var def = chain.getFirst();
        if (!BuildInfo.instance().version().equals(config.pathText(Metadata.BUILD_VERSION, ""))
                || !def.contentFingerprint(computeToolFingerprints(def, toolDefLoader))
                        .equals(config.pathText(Metadata.DEFINITION_SHA, ""))) {
            return false;
        }
        var buildSource = BuildSource.fromJson(config.pathText(Metadata.BUILD_SOURCE, ""));
        if (buildSource == null) return false;
        for (var current : chain) {
            var built = buildSource.getDefinitions().get(current.getName());
            if (built == null
                    || !Objects.equals(built.getProjectRoot(), current.getProjectRoot())
                    || !built.contentFingerprint(Map.of()).equals(current.contentFingerprint(Map.of()))) {
                return false;
            }
        }
        return true;
    }

    /**
     * The nearest explicit {@code workdir} in the chain, else the first repo of the nearest
     * template that declares any. An explicit workdir is checked across the whole chain first,
     * so a child that only adds a helper repo keeps the workdir its parent chose (#1262).
     */
    static String resolveEffectiveWorkdir(ImageDef imageDef, Map<String, ImageDef> defs) {
        var chain = ImageDef.chain(imageDef, defs).reversed();
        for (var def : chain) {
            if (def.getWorkdir() != null && !def.getWorkdir().isBlank()) {
                return expandHome(def.getWorkdir());
            }
        }
        for (var def : chain) {
            if (!def.clonedRepos().isEmpty()) {
                return expandHome(def.clonedRepos().get(0).getPath());
            }
        }
        return null;
    }

    static void validateDefaultAction(String ref, ImageDef imageDef, Map<String, ImageDef> defs) {
        var toolName = ref;
        int colon = ref.indexOf(':');
        if (colon >= 0) toolName = ref.substring(0, colon);

        var allTools = new java.util.LinkedHashSet<String>();
        for (var current : ImageDef.chain(imageDef, defs).reversed()) {
            for (var toolRef : current.getTools()) {
                allTools.add(toolRef.getName());
            }
        }
        if (!allTools.contains(toolName)) {
            String declaredBy = imageDef.getName();
            for (var current : ImageDef.chain(imageDef, defs).reversed()) {
                if (ref.equals(current.getDefaultAction())) {
                    declaredBy = current.getName();
                    break;
                }
            }
            var origin = declaredBy.equals(imageDef.getName())
                    ? format("template '%s'", line(imageDef.getName()))
                    : format("template '%s' (inherited from '%s')", line(imageDef.getName()), line(declaredBy));
            var tool = line(toolName);
            BuildOutput.warn(format("In %s: default-action '%s' references tool '%s' which is not in the tools list."
                    + " Add it to tools: [%s] or remove default-action.", origin, line(ref), tool, tool));
        }
    }

    /** The nearest layer's default-action, child over parent, or null for a shell ({@code -} included). */
    static String resolveEffectiveDefaultAction(ImageDef imageDef, Map<String, ImageDef> defs) {
        for (var current : ImageDef.chain(imageDef, defs).reversed()) {
            var ref = current.getDefaultAction();
            if (ref != null) return ImageDef.NO_DEFAULT_ACTION.equals(ref) ? null : ref;
        }
        return null;
    }

    static class BuildFailedException extends RuntimeException {
        final String containerName;

        BuildFailedException() {
            this(null);
        }

        BuildFailedException(String containerName) {
            super(null, null, true, false);
            this.containerName = containerName;
        }
    }

    /**
     * Grow a VM's root partition and filesystem into the disk {@code root.size} gave it, wherever
     * the root is: {@code sda2} on virtio-scsi, {@code vda2} on virtio-blk, which VM builds use
     * (#1255), {@code nvme0n1p2} on NVMe. The partition is the root's mount source, without a
     * btrfs subvolume ({@code -v}); its disk comes from {@code lsblk}, and its number is what
     * follows the disk's name (and NVMe's {@code p}), since lsblk's {@code PARTN} needs
     * util-linux 2.39. With no initrd the kernel mounts the root as {@code /dev/root}, which
     * findmnt resolves to the partition by its device number.
     */
    static final String VM_ROOT_EXPANSION =
            "root=$(findmnt -n -v -o SOURCE /) && disk=$(lsblk -ndo PKNAME \"$root\") && [ -n \"$disk\" ] && "
            + "part=${root##*/} && part=${part#\"$disk\"} && part=${part#p} && "
            + "growpart \"/dev/$disk\" \"$part\" && "
            + "if findmnt -n -o FSTYPE / | grep -q xfs; then xfs_growfs /; else resize2fs \"$root\"; fi";

    /**
     * Give agentuser its home when {@code useradd -m} created it, and when it did not: host
     * resources are attached before start (#828), so a mount under {@code /home/agentuser} already
     * made the directory as root. {@code useradd} then succeeds but skips {@code /etc/skel}, and a
     * {@code chown -R} would fail on the read-only mount. So copy skel without clobbering, chown
     * everything except mount points, which belong to the host, and give the home the 0700 that
     * {@code useradd -m} would have (a pre-created one is 0755). The copy's status is ignored:
     * GNU coreutils 9.2 to 9.4 exit 1 whenever {@code -n} leaves a file alone, which after a normal
     * {@code useradd -m} is every file (#981). The ownership and mode steps still fail the build.
     */
    static final String AGENT_HOME_OWNERSHIP =
            "cp -an /etc/skel/. /home/agentuser/; "
            + Container.chownOutsideMounts("/home/agentuser", "agentuser:agentuser")
            + " && chmod 700 /home/agentuser";

    /**
     * Attach every disk device the build needs while the instance is still stopped (#828). On a VM
     * a device present at start gets its own PCIe root port, while a hot-plug takes one of only 8
     * spare slots, which repo references need; and incus-agent mounts boot-time devices before it
     * serves the first exec, so nothing has to poll for them. Returns the DNF cache warning, if any;
     * a build that runs {@code untrusted} code goes without that cache.
     */
    private String attachBootDevices(String buildName, List<ImageDef.HostResource> hostResources,
                                     MachineType machineType, boolean untrusted) {
        var dnfCacheWarning = new GuestProvisioning(incus).attachDnfCache(buildName, untrusted);
        HostResourceSetup.attachBuildDevices(incus, buildName, hostResources, machineType);
        return dnfCacheWarning;
    }

    /**
     * Whether a project's own definitions take part in the build of {@code imageDef}: a template of
     * its chain, or a tool one of them lists or requires, which a project can define under a
     * built-in tool's name.
     */
    boolean runsProjectCode(ImageDef imageDef, Map<String, ImageDef> defs) {
        if (ImageDef.anyProjectLocal(imageDef, defs)) return true;
        var projectTools = toolDefLoader.projectLocalToolNames();
        if (projectTools.isEmpty()) return false;
        return ImageDef.chain(imageDef, defs).stream()
                .flatMap(layer -> BuildTools.resolveTools(layer, toolDefLoader, toolSetups, true).stream())
                .anyMatch(tool -> projectTools.contains(tool.name()));
    }

    /** What the tools of {@code imageDef}'s chain are expected to need, or null (#2355). */
    dev.incusspawn.tool.MemoryNeed memoryNeed(ImageDef imageDef, Map<String, ImageDef> defs) {
        // Once per definition: a VM build sizes itself by it and stamps it, and a parameter that
        // holds no size is warned about once
        return memoryNeeds.computeIfAbsent(imageDef,
                def -> java.util.Optional.ofNullable(BuildTools.memoryNeed(def, defs, toolDefLoader, toolSetups)))
                .orElse(null);
    }

    /** {@link #memoryNeed} by the definition object a build was given. */
    private final Map<ImageDef, java.util.Optional<dev.incusspawn.tool.MemoryNeed>> memoryNeeds = new java.util.IdentityHashMap<>();

    /**
     * The RAM a VM build gets: the default, raised to what its tools are expected to need as far
     * as the host allows, since a tool's build steps (an index, a warm-up) run under it. Not
     * raised for a chain with a project-local definition, which still gets the warning.
     */
    String vmBuildMemory(ImageDef imageDef, Map<String, ImageDef> defs) {
        var need = memoryNeed(imageDef, defs);
        if (need == null) return ResourceLimits.defaultVmMemoryLimit();
        var trusted = !ImageDef.anyProjectLocal(imageDef, defs);
        var memory = trusted ? ResourceLimits.defaultVmMemoryLimit(need.total()) : ResourceLimits.defaultVmMemoryLimit();
        need.warnIfShort(BuildOutput.bound(), "The build of '" + imageDef.getName() + "'",
                dev.incusspawn.util.MemorySize.parse(memory), memory, !trusted
                        ? "A project-local template does not raise a VM's memory by itself."
                        : ResourceLimits.totalMemoryBytes() <= 0
                        ? "isx could not read this host's memory, so it gives a VM a fixed default."
                        : "By default isx gives a VM at most 60% of this host's memory.", false);
        return memory;
    }

    /** {@link BuildTools#collectEffectiveTools} with this command's tool loader and CDI tools. */
    ToolResolution collectEffectiveTools(ImageDef imageDef, Map<String, ImageDef> defs) {
        return BuildTools.collectEffectiveTools(imageDef, defs, toolDefLoader, toolSetups);
    }

    /** Trusts the chain's clones in the config of each agent whose tool is in {@code tools}, and reads no other's. */
    private static void trustRepos(Container container, ImageDef imageDef, Map<String, ImageDef> defs, List<ResolvedTool> tools) {
        if (hasTool(tools, "claude")) updateClaudeJsonTrust(container, imageDef, defs);
        if (hasTool(tools, "codex")) updateCodexTrust(container, imageDef, defs);
        if (hasTool(tools, "antigravity")) updateAntigravityTrust(container, imageDef, defs);
    }

    /** Registers the chain's MCP servers, then marks Claude Code's notice as shown, after the build's last {@code claude}. */
    private static List<String> registerMcpServers(Container container, ImageDef imageDef,
                                              Map<String, ImageDef> defs, List<ResolvedTool> tools) {
        var servers = McpServerRegistration.register(container, imageDef, defs, tools);
        if (hasTool(tools, "claude")) GuestProvisioning.markClaudeAutocompactNoticeShown(container);
        return servers;
    }

    private static boolean hasTool(List<ResolvedTool> tools, String name) {
        return tools.stream().anyMatch(tool -> tool.name().equals(name));
    }

    /** Prepare and clone the repos without changing user checkouts. */
    void cloneRepos(Container container, ImageDef imageDef, Map<String, ImageDef> defs, MachineType machineType) {
        new RepoCloner(incus).showTimings(verbose).cloneRepos(container, imageDef, defs, machineType);
    }

    enum InstanceType {
        container,
        vm,
        kvm
    }

}
