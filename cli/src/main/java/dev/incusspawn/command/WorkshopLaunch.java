package dev.incusspawn.command;

import dev.incusspawn.RuntimeServices;
import dev.incusspawn.config.DefinitionFiles;
import dev.incusspawn.config.HostResourceSetup;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.LayeredDefinitions;
import dev.incusspawn.config.MappedDefinition;
import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.config.BuildSource;
import dev.incusspawn.config.AccountWarnings;
import dev.incusspawn.config.CredentialCheck;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.GuestExec;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.incus.Terminfo;
import dev.incusspawn.lifecycle.BranchFlow;
import dev.incusspawn.lifecycle.HostIntegration;
import dev.incusspawn.lifecycle.InstanceLifecycle;
import dev.incusspawn.lifecycle.TemplateLock;
import dev.incusspawn.lifecycle.ZmxSocketForward;
import dev.incusspawn.mcp.WorkshopPlaybook;
import dev.incusspawn.proxy.McpClientRegistration;
import dev.incusspawn.tool.ShellMenu;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.HostLock;
import dev.incusspawn.OwnDirectory;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.workshop.DestinationPolicy;
import dev.incusspawn.workshop.StagingStore;
import dev.incusspawn.workshop.WorkshopManifest;
import dev.incusspawn.workshop.WorkshopManifest.AllowedRead;
import dev.incusspawn.workshop.WorkshopManifest.ReadTier;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;
import static dev.incusspawn.util.TerminalText.literal;

/**
 * {@code isx workshop}: runs a coding agent in a disposable instance that reaches the host only
 * through the workshop server, and reviews what it staged on the host's terminal once the agent
 * exits (#3339, design/templates.md "Launching a workshop").
 *
 * <p>Everything the person is asked is asked here, before the agent takes the terminal: what the
 * agent may read of the person's own definitions, and which repository it works on. The session's
 * manifest exists before the instance does, since the workshop server refuses an instance without
 * one. The instance is destroyed once nothing is left to review, or kept when the person asks.
 */
class WorkshopLaunch {

    /** The one template a workshop starts from when the person names none (#3520). */
    static final String DEFAULT_SOURCE = "tpl-agent";
    /** The prefix of every workshop instance's name, followed by the start of its session's id. */
    static final String INSTANCE_PREFIX = StagingStore.INSTANCE_PREFIX;
    /** What {@link #hasBrief}'s script prints when the brief is not there. */
    static final String NO_BRIEF = "isx-no-brief";
    /** How long writing the brief into the instance may take. */
    private static final Duration BRIEF_LIMIT = Duration.ofSeconds(30);
    /** How long an exit waits for host tools still being told of the instance it destroyed. */
    private static final Duration HOST_ENTRIES_LIMIT = Duration.ofSeconds(10);
    /** How long trusting the clone in the agents' settings may take. */
    private static final Duration TRUST_LIMIT = Duration.ofSeconds(30);
    /** The most of a clone's error output kept. */
    private static final int CLONE_OUTPUT = 64 * 1024;

    /** The agent's first message: the brief is in the instance, at {@link WorkshopAgent#BRIEF_PATH}. */
    static final String KICKOFF = "Read ~/WORKSHOP.md and follow it.";

    /** What the command line asked for. */
    record Options(String target, String repo, String from, String read, boolean verifyBuilds, boolean withFailureReport) {
        Options(String target, String repo, String from, String read) {
            this(target, repo, from, read, false);
        }

        Options(String target, String repo, String from, String read, boolean verifyBuilds) {
            this(target, repo, from, read, verifyBuilds, false);
        }
    }

    /** A built template: the tools it was built with, and whether its instances are virtual machines. */
    record Built(Set<String> tools, boolean vm) {}

    /** The template a workshop branches, and the agent it runs. */
    record Source(String template, WorkshopAgent agent) {}

    /**
     * The template the workshop is about: {@code live} is its definition, null for a new one, and
     * {@code reads} what naming it lets the agent read (#3475).
     */
    record Target(String name, ImageDef live, List<AllowedRead> reads) {
        /** Whether the agent may read the file, one built into isx included; false for a new template. */
        boolean readable(ReadTier tier) {
            return live != null && (live.isBuiltIn() || tier == ReadTier.FULL || !reads.isEmpty());
        }
    }

    /** How one round in the workshop ended. */
    enum Next { RETURN, END }

    final StagingStore store;
    final Prompts prompts;
    /** What this workshop's reviews wrote, whose next steps are its last lines. */
    final WorkshopNextSteps nextSteps = new WorkshopNextSteps();
    /** What was said already of an account a tool cannot use, by the build of the template this workshop branches. */
    private final AccountWarnings accountWarnings = new AccountWarnings();
    /** The id Incus gave this workshop's instance: tells it from a copy once the session that recorded it is removed; null when not read. */
    String instanceId;
    /** What an exit of isx removes while the workshop is set up; null once its agent opens, and on a resume. */
    private WorkshopSetup setup;

    WorkshopLaunch(StagingStore store, Prompts prompts) {
        this.store = store;
        this.prompts = prompts;
    }

    // ── seams a test replaces ────────────────────────────────────────────────

    IncusClient incus() {
        return RuntimeServices.incus();
    }

    SpawnConfig config() {
        return SpawnConfig.load();
    }

    Path workingDirectory() {
        return Path.of("").toAbsolutePath();
    }

    WorkshopRepo.Checkout detectCheckout(Path dir) {
        return WorkshopRepo.detect(dir);
    }

    /** The built templates, the tools each was built with and whether it is a VM, from one listing. */
    Map<String, Built> builtTemplates() {
        return builtTemplates(incus());
    }

    static Map<String, Built> builtTemplates(IncusClient incus) {
        var built = new LinkedHashMap<String, Built>();
        for (var entry : incus.listJsonConfig().asList()) {
            var config = entry.path("config");
            if (!Metadata.TYPE_BASE.equals(config.pathText(Metadata.TYPE, ""))) continue;
            var name = entry.pathText("name", "");
            if (name.isEmpty() || name.endsWith(BuildCommand.REBUILDING_SUFFIX)) continue;
            var source = BuildSource.fromJson(config.pathText(Metadata.BUILD_SOURCE, null));
            built.put(name, new Built(source == null ? Set.of() : Set.copyOf(source.listedTools()),
                    dev.incusspawn.incus.MachineType.fromIncus(entry) == dev.incusspawn.incus.MachineType.VM));
        }
        return built;
    }

    /** The person's own definition files, templates and tools, outside the built-in ones. */
    List<Path> ownDefinitions(SpawnConfig config) {
        var files = new ArrayList<Path>();
        for (var def : definitions(config).values()) {
            // Init's tpl-agent included: the read gate guards it like any other file of the person's (#3474)
            if (def.isBuiltIn() || def.getSource() == null) continue;
            files.add(Path.of(def.getSource()));
        }
        for (var dir : ToolDefLoader.userAndSearchPathToolDirs(config.getSearchPaths())) {
            if (!Files.isDirectory(dir)) continue;
            try (var listing = Files.list(dir)) {
                listing.filter(ToolDefLoader::isToolFile).sorted().forEach(files::add);
            } catch (IOException e) {
                // A directory that cannot be listed adds nothing to read
            }
        }
        return files;
    }

    /**
     * Asks for the accounts the source template needs and lacks, as {@code isx branch} does at a
     * terminal (#2405): whether any was set up, so the branch checks again.
     */
    boolean askForMissing(String template, List<CredentialCheck.Missing> missing, AccountWarnings said) {
        var needing = new LinkedHashMap<CredentialCheck.Missing, List<String>>();
        missing.forEach(credential -> needing.put(credential, List.of(template)));
        try {
            return new InitCommand().askForMissing(needing, said);
        } catch (Exception e) {
            BuildOutput.warn(format("Account setup failed: %s", lines(e.getMessage())),
                    literal("'isx account add' sets the account up later."));
            return false;
        }
    }

    /** Branches {@code instance} from {@code source}, stamped with {@code session}; false once the error is said. */
    boolean branch(InstanceName source, InstanceName instance, String session, String target) {
        var incus = incus();
        var stamps = new LinkedHashMap<String, String>();
        stamps.put(Metadata.WORKSHOP_SESSION, session);
        stamps.put(Metadata.PURPOSE, target == null ? "isx workshop" : "isx workshop for " + target);
        try (var held = TemplateLock.reading(source.value(), BuildOutput.bound())) {
            var sourceInstance = incus.instanceMetadataOrThrow(source.value());
            if (sourceInstance == null) {
                BuildOutput.error(format("template '%s' is not built.", source), format("'isx build %s' builds it.", source));
                return false;
            }
            var request = new BranchFlow.Request(source.value(), instance.value(), false, null, NetworkMode.FULL, null, null, null, null,
                    List.of(), true, stamps, false);
            var preflight = BranchFlow.preflight(incus, request, ImageDef.loadAll(), this::askForMissing, sourceInstance,
                    null, null, accountWarnings);
            try (var block = BuildOutput.branchHeader(instance.shown(), source.shown())) {
                branching(copied -> {
                    var integrations = new AtomicReference<>(HostIntegration.Pending.NONE);
                    // Before the branch, which writes the SSH entry while it starts the instance
                    addingHostEntries(() -> {
                        integrations.get().awaitDone(HOST_ENTRIES_LIMIT);
                        InstanceLifecycle.removeHostIntegration(instance, BuildOutput.bound());
                    });
                    integrations.set(BranchFlow.createHoldingIntegrations(incus, preflight, copied).integrations());
                    integrations.get().finish(BuildOutput.bound());
                });
                block.success(format("%s ready", instance));
            }
            return true;
        } catch (RemovedAtExit.Exiting e) {
            throw e;
        } catch (BranchFlow.BranchException e) {
            if (!e.reported()) BuildOutput.error(lines(BaseCommand.failure(e)));
            return false;
        } catch (RuntimeException e) {
            BuildOutput.error(lines(BaseCommand.failure(e)));
            return false;
        }
    }

    /** Runs {@code create}, the branch after its last question, as part of the setup an exit of isx undoes ({@link WorkshopSetup#branching}). */
    final void branching(java.util.function.Consumer<Runnable> create) {
        setup.branching(create);
    }

    /** {@link WorkshopSetup#addingHostEntries}. */
    final void addingHostEntries(Runnable removeOnceAdded) {
        setup.addingHostEntries(removeOnceAdded);
    }

    /**
     * The setup is over, or failed and is told of: from here on an exit of isx leaves the instance
     * and its session.
     *
     * @throws RemovedAtExit.Exiting if isx is exiting, once what was made is removed
     */
    final void setupOver() {
        if (setup == null) return;
        setup.close();
        setup = null;
    }

    /** Runs {@code script} as the agent in {@code instance}, {@code stdin} on its input; null when it exited 0, else why not. */
    String runAsAgent(String instance, String script, InputStream stdin, Duration limit) {
        // Its last bytes alone: a clone has no time limit, so its errors could grow without end
        var errors = new dev.incusspawn.util.TailBuffer(CLONE_OUTPUT);
        var stage = limit == null
                ? GuestExec.in(incus(), instance).unbounded("a clone takes as long as the repository needs")
                : GuestExec.in(incus(), instance).within(limit);
        var outcome = stage.loginShell("agentuser", script).piped(stdin, OutputStream.nullOutputStream(), errors);
        if (outcome instanceof GuestExec.Outcome.Exited exited) {
            if (exited.success()) return null;
            var said = errors.text(exited.code()).toString();
            return said.isEmpty() ? "it exited with " + exited.code() : said;
        }
        return "it did not finish in time";
    }

    /** Writes the bundle of {@code snapshot} to {@code file}; null on success, else why not. */
    String bundle(WorkshopRepo.Snapshot snapshot, Path file) {
        return WorkshopRepo.bundle(snapshot, file);
    }

    /** Starts {@code instance} when it is stopped, as every command that enters one does; false when it could not be readied. */
    boolean ready(String instance) {
        return InstancePrep.prepareInstanceWithMetadata(incus(), instance) != null;
    }

    /** Gives the person the agent: {@code command} as the agent, in the instance's terminal. False when the instance could not be readied. */
    boolean attach(InstanceName instance, String command) {
        var incus = incus();
        // Begun here so it runs beside the preparation: the shell waits for the host's answer
        Terminfo.fromHost(System.getenv("TERM"));
        var prepared = InstancePrep.prepareInstanceWithMetadata(incus, instance.value());
        if (prepared == null) return false;
        var prep = prepared.shell(prepared.resolver(incus), instance.value()).prep().withCommandOnly(command);
        setupOver();
        BuildOutput.step(format("Connecting to %s", instance));
        ZmxSocketForward.interactiveShell(incus, instance, "agentuser", prep, ShellMenu.NONE);
        return true;
    }

    /** Says how to use what the workshop's reviews wrote. */
    void sayNextSteps() {
        new WorkshopReview(store, prompts, false, nextSteps).sayNextSteps();
    }

    /** The review of {@code session}, with the return to the workshop offered when {@code offerReturn}. */
    WorkshopReview.Outcome review(String session, boolean offerReturn) throws IOException {
        var review = new WorkshopReview(store, prompts, offerReturn, nextSteps);
        var outcome = review.review(session);
        if (review.failedBuilds != null) addFailedBuilds(review.failedBuilds);
        return outcome;
    }

    /** The templates whose build failed in a review since the agent last ran, each with a report it was not offered yet. */
    final java.util.Set<String> failedBuilds = new java.util.LinkedHashSet<>();

    /** Adds one review's failed builds: a later pick that builds does not drop an earlier one that failed. */
    void addFailedBuilds(List<String> templates) {
        failedBuilds.addAll(templates);
    }

    /** When {@code template} was last built, or null when it is not built or does not say. */
    java.time.Instant lastBuilt(String template) {
        try {
            var instance = incus().instanceMetadata(template);
            return instance == null ? null : WorkshopFailure.builtAt(instance.path("config").pathText(Metadata.CREATED, ""));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * Where the workshop's instance stands: still its session's, being destroyed by another isx, no
     * longer there, or not known since the read failed. That last counts as still there for all but
     * a destroy, so a passing fault neither ends a workshop nor destroys what may be another instance.
     */
    enum Standing { HELD, ENDING, GONE, UNREAD }

    /**
     * Where {@code instance} stands for {@code session}, in one read. A mark whose writer no longer
     * holds the instance's lock counts as held: it was killed before it destroyed the instance.
     */
    Standing standing(String instance, String session) {
        try {
            var id = store.load(session).map(m -> m.metadata().instanceId()).orElse(instanceId);
            var read = incus().instanceMetadataOrThrow(instance);
            if (!WorkshopDiscard.isSessions(read, session, id)) return Standing.GONE;
            // The mark is written before the instance stops, so before the agent it ends exits
            if (!Metadata.OP_DELETING.equals(read.path("config").pathText(Metadata.PENDING_OP, ""))) return Standing.HELD;
            if (lockedElsewhere(instance)) return Standing.ENDING;
            // The lock is free: the destroy finished since the read, or it failed or was killed
            return WorkshopDiscard.holdsSession(incus(), instance, session, id) ? Standing.HELD : Standing.GONE;
        } catch (IOException | RuntimeException e) {
            return Standing.UNREAD;
        }
    }

    /**
     * Destroys {@code instance} when it holds {@code session}; whether none that does is left. By
     * its name and stamp: a copy a person makes has another name.
     *
     * @throws RemovedAtExit.LeftAlone for one renamed meanwhile, or that may be: only its session leads back to it
     */
    boolean destroyUnused(String instance, String session) {
        if (WorkshopDiscard.holdsSession(incus(), instance, session, null)) return destroy(instance);
        WorkshopManifest manifest;
        try {
            manifest = store.load(session).orElse(null);
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        if (manifest == null) return true;
        var match = WorkshopSessions.match(listing(), manifest.metadata());
        if (match.node() != null) throw new RemovedAtExit.LeftAlone("it was renamed to " + match.name());
        if (match.unsure()) throw new RemovedAtExit.LeftAlone("it may have been renamed");
        return true;
    }

    /**
     * {@link #destroyUnused}, but one whose copy request failed is left alone: Incus may still be
     * copying it, and an instance deleted meanwhile can be one Incus no longer deletes.
     */
    private boolean removeUnused(String instance, String session) {
        return switch (setup.copy()) {
            // Incus is not asked: when it does not answer, a session would stay for an instance never made
            case NOT_REQUESTED -> true;
            case MADE -> destroyUnused(instance, session);
            case UNDER_WAY, UNKNOWN -> !WorkshopDiscard.holdsSession(incus(), instance, session, null);
        };
    }

    /** {@link #removeUnused}, where an instance left alone, or one Incus cannot be asked about, counts as left. */
    private boolean removedUnused(String instance, String session) {
        try {
            return removeUnused(instance, session);
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** Whether another isx process holds {@code instance}'s lock, as one destroying it does. */
    boolean lockedElsewhere(String instance) {
        return RuntimeServices.lockManager().isHeldByOther(instance);
    }

    /** The id Incus gave {@code instance}; null when it could not be read, and a resume then records it. */
    String idOf(String instance) {
        try {
            return WorkshopSessions.idOf(incus().instanceMetadataOrThrow(instance));
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Incus's instances, to find one renamed since its session was made. */
    JqValue listing() {
        return incus().listJsonConfig();
    }

    /** Destroys {@code instance}; whether it is gone. */
    boolean destroy(String instance) {
        var result = DestroyCommand.destroyNames(incus(), List.of(instance));
        return result.failed() == 0 && result.skipped() == 0;
    }

    Iterable<ToolSetup> toolSetups() {
        return RuntimeServices.toolSetups();
    }

    /** Whether isx runs on macOS, where --verify-builds cannot run. */
    boolean macOS() {
        return dev.incusspawn.Platform.isMacOS();
    }

    /** Whether this host's Incus runs virtual machines; empty when it does not say. Asked only to explain a refusal. */
    java.util.Optional<Boolean> runsVirtualMachines() {
        try {
            return incus().supportsVirtualMachines();
        } catch (RuntimeException e) {
            return java.util.Optional.empty();
        }
    }

    /**
     * Runs {@code script} as the agent in {@code instance}; its output, and null when it exited 0,
     * else why not. Each stream keeps at most its last {@link #CLONE_OUTPUT} bytes, so a guest that
     * writes without stopping until the limit cannot grow the host's memory; unlike a capture, what
     * it printed is still read when the limit cuts it off.
     */
    String[] runAsAgentReading(String instance, String script, Duration limit) {
        var out = new dev.incusspawn.util.TailBuffer(CLONE_OUTPUT);
        var errors = new dev.incusspawn.util.TailBuffer(CLONE_OUTPUT);
        var outcome = GuestExec.in(incus(), instance).within(limit).loginShell("agentuser", script)
                .piped(InputStream.nullInputStream(), out, errors);
        var said = out.text().forParsing();
        if (outcome instanceof GuestExec.Outcome.Exited exited) {
            // Output past the cap is not read as a whole answer, whatever the exit
            if (exited.success() && out.truncated()) return new String[] {said, "it printed more than " + CLONE_OUTPUT + " bytes"};
            if (exited.success()) return new String[] {said, null};
            var why = errors.text(exited.code()).toString();
            return new String[] {said, why.isEmpty() ? "it exited with " + exited.code() : why};
        }
        return new String[] {said, "it did not finish in time"};
    }

    // ── the flow ─────────────────────────────────────────────────────────────

    int run(Options options) throws IOException {
        if (prompts == null) {
            BuildOutput.error(literal("isx workshop needs a terminal: the agent runs in it, and you review what it proposes there."));
            return 1;
        }
        ReadTier tier = null;
        if (options.read() != null) {
            try {
                tier = ReadTier.fromWire(options.read());
            } catch (IllegalArgumentException e) {
                BuildOutput.error(format("--read takes builtin, metadata or full, not '%s'.", line(options.read())));
                return 1;
            }
        }
        if (options.target() != null) {
            try {
                DestinationPolicy.validateName(WorkshopManifest.DefinitionKind.TEMPLATE, options.target());
            } catch (IllegalArgumentException e) {
                BuildOutput.error(lines(BaseCommand.failure(e)));
                return 1;
            }
        }
        if (options.withFailureReport() && options.target() == null) {
            BuildOutput.error(literal("--with-failure-report needs the template whose build failed:"),
                    literal("isx workshop <template> --with-failure-report"));
            return 1;
        }
        WorkshopRepo.Choice repo = null;
        if (options.repo() != null) {
            var url = WorkshopRepo.cloneUrl(options.repo());
            if (url == null) {
                var details = new ArrayList<TerminalText>();
                details.add(format("It was given: %s", line(options.repo())));
                if (looksLikeLocalPath(options.repo())) {
                    // A checkout on the host is offered from inside it, never mounted (#3490)
                    details.add(literal("To work on a local checkout, run isx workshop inside it:"));
                    details.add(literal("isx offers its remote or a copy of its commits."));
                }
                BuildOutput.error(literal("--repo takes an HTTPS, SSH or git:// URL."), details.toArray(TerminalText[]::new));
                return 1;
            }
            repo = new WorkshopRepo.Remote(url, null, WorkshopRepo.dirFor(url));
        }
        if (options.verifyBuilds()) {
            var refusal = WorkshopNested.hostRefusal(macOS());
            if (refusal.isPresent()) {
                var lines = refusal.get();
                BuildOutput.error(lines.getFirst(), lines.subList(1, lines.size()).toArray(TerminalText[]::new));
                return 1;
            }
        }
        var config = config();
        Target target = null;
        if (options.target() != null) {
            // Before the source, whose offer can build a VM template for minutes, only for the name to be refused
            target = resolveTarget(options.target(), config);
            if (target == null) return 1;
        }
        var source = chooseSource(options.from(), options.verifyBuilds());
        if (source == null) return 1;
        if (target != null) {
            // Read again: that offer can have written the very template the workshop is about
            target = new Target(target.name(), definitions(config).get(target.name()), List.of());
            warnOfBrokenParents(target, config);
            // --read says what the agent may read, the named template included
            if (tier == null) target = shown(target, config);
        }
        if (tier == null) tier = askTier(config, target);
        if (tier == null) return 1;
        if (repo == null && options.repo() == null) {
            var answer = askRepo();
            if (answer == null) return 1;
            repo = answer.chosen();
        }

        var session = Metadata.newWorkshopSession();
        var instance = InstanceName.of(INSTANCE_PREFIX + StagingStore.shortId(session));
        var chosenRepo = repo;
        var chosenTier = tier;
        var chosenTarget = target;
        // Held until this process ends, however it ends: what says a kept session from an open one (#3478)
        try (var open = store.open(session)) {
            return endingWithNextSteps(() -> launch(options, chosenTarget, session, instance, source, chosenRepo, chosenTier, config));
        } finally {
            // However it ended: the TUI goes on after it, and its exit must remove nothing
            setupOver();
        }
    }

    /** Makes {@code session} and its instance, readies it, and gives the person its agent. */
    private int launch(Options options, Target target, String session, InstanceName instance, Source source, WorkshopRepo.Choice repo,
                       ReadTier tier, SpawnConfig config) throws IOException {
        setup = WorkshopSetup.of(store, session, instance.shown(), () -> removeUnused(instance.value(), session), bundleFile(instance.value()));
        setup.makeSession(() -> store.createSession(session, tier, instance.value(), source.template(), repo == null ? null : repo.label(),
                source.agent().tool, repo == null ? null : repo.dir()));
        if (target != null && !target.reads().isEmpty()) store.approveReads(session, target.reads());
        if (!branch(InstanceName.of(source.template()), instance, session, target == null ? null : target.name())) {
            // The branch may have failed after its copy: without its session, nothing would lead to it
            removeSetup(session, instance);
            return 1;
        }
        try {
            // What tells the workshop from a copy of it once either is renamed
            instanceId = idOf(instance.value());
            try {
                store.recordInstance(session, instance.value(), instanceId);
            } catch (NoSuchFileException e) {
                if (store.load(session).isPresent()) throw e;
                setup.requireNotExiting();
                // Discarded in another terminal while the branch ran, which found no instance to destroy
                sessionRemoved(session, instance);
                return 0;
            }
            // After the branch, which asks for a missing account and may end there: a report read before it was read for nothing
            WorkshopFailure.Report report = null;
            if (options.withFailureReport()) {
                var answer = askReport(target.name(), "Start without it");
                if (answer == null) {
                    if (removeSetup(session, instance)) BuildOutput.ok("Workshop ended");
                    return 1;
                }
                report = answer.chosen();
            }
            var handed = repo != null && handOver(instance.value(), repo) ? repo : null;
            if (handed != null) trustClone(instance.value(), handed);
            var nested = options.verifyBuilds() && readyNestedIsx(instance.value(), config);
            var reported = report != null && giveReport(instance.value(), report);
            var brief = brief(target, repo, handed, tier, nested, reported ? report : null);
            var briefFailure = runAsAgent(instance.value(), "umask 077; cat > " + WorkshopAgent.BRIEF_PATH,
                    new ByteArrayInputStream(brief.getBytes(StandardCharsets.UTF_8)), BRIEF_LIMIT);
            if (briefFailure != null) {
                BuildOutput.warn(format("The workshop's brief could not be written to %s: %s", line(WorkshopAgent.BRIEF_PATH), lines(briefFailure)));
            }
            var cd = handed == null ? "cd ~ && " : "cd ~/workspace/" + handed.dir() + " && ";
            // The brief is in the instance, so the agent's first message only points at it (#3486);
            // the whole brief stands in only where writing it failed
            var firstMessage = reported ? REPORT_KICKOFF : KICKOFF;
            var kickoff = briefFailure == null ? firstMessage : brief;
            BuildOutput.step("Talk to the agent about the template you need.");
            sayHowItGoes();
            var command = source.agent().start(kickoff);
            if (command == null) {
                BuildOutput.step(format("%s starts without a first message. Tell it:", line(source.agent().label)));
                BuildOutput.step(line(firstMessage));
            }
            return converse(session, instance, cd, source.agent(), command);
        } catch (IOException | RuntimeException e) {
            setupOver();
            // The instance and its session outlive the failure: say how to come back to them or end them
            leaveAfter(e, session, instance);
            throw e;
        }
    }

    /**
     * Removes the instance and the session of a setup that goes no further, or says how to come back
     * to an instance that could not be removed; whether nothing is left. Still part of the setup, so
     * an exit meanwhile finishes the removal.
     */
    private boolean removeSetup(String session, InstanceName instance) throws IOException {
        setup.requireNotExiting();
        if (!removedUnused(instance.value(), session)) {
            var made = setup.copy() == WorkshopSetup.Copy.MADE;
            setupOver();
            // One Incus may still be copying can look gone, so it is read again only once it was made
            if (made) leave(session, instance, Leaving.ENDING);
            else keptNote(instance, session);
            return false;
        }
        store.discardSession(session);
        return true;
    }

    /** A launch or a resume, from its instance to its end; its exit code. */
    private interface Workshop { int run() throws IOException; }

    /** Runs {@code workshop}; however it ends, its last lines are how to use what its reviews wrote (#3487). */
    private int endingWithNextSteps(Workshop workshop) throws IOException {
        int exit;
        try {
            exit = workshop.run();
        } catch (IOException | RuntimeException e) {
            try {
                sayNextSteps();
            } catch (RuntimeException unsaid) {
                e.addSuppressed(unsaid);
            }
            throw e;
        }
        sayNextSteps();
        return exit;
    }

    private static void sayHowItGoes() {
        BuildOutput.step("When you exit it, the review of what it proposed opens here.");
        BuildOutput.step("'isx workshop review' in another terminal answers its read requests.");
    }

    /**
     * Gives the person the agent, then what follows its exit, until the workshop ends or is kept.
     * {@code first} is the first round's command, null to resume the conversation as every later one does.
     */
    private int converse(String session, InstanceName instance, String cd, WorkshopAgent agent, String first) throws IOException {
        var command = first;
        String message = null;
        while (true) {
            if (message != null) {
                command = agent.resumeWith(message);
                if (command == null) {
                    BuildOutput.step(format("Tell %s:", line(agent.label)));
                    BuildOutput.step(line(message));
                }
            }
            if (command == null) command = agent.resume(toList(toolSetups()));
            if (!attach(instance, cd + command)) return notReadied(session, instance);
            command = null;
            if (afterAgent(session, instance) == Next.END) return 0;
            var reports = offerFailedBuilds();
            if (reports == null) {
                leave(session, instance, Leaving.KEEPING);
                return 0;
            }
            // Someone may have stopped the instance during the review, and a stopped one takes no file
            if (!reports.isEmpty() && !ready(instance.value())) return notReadied(session, instance);
            message = giveReports(instance.value(), reports);
        }
    }

    /**
     * {@code isx workshop --resume}, and {@code r} in {@code isx workshop review}: goes back to the
     * agent of the kept workshop {@code named}, by its instance or its session's id, and from
     * there on is the same workshop, its exit opening the review (#3478).
     */
    int resume(String named) throws IOException {
        if (prompts == null) {
            BuildOutput.error(literal("isx workshop needs a terminal: the agent runs in it, and you review what it proposes there."));
            return 1;
        }
        var session = WorkshopSessions.resolve(store, named, "isx workshop --resume", this::listing);
        if (session == null) return 1;
        HostLock open;
        try {
            open = store.open(session);
        } catch (HostLock.HostLockException e) {
            if (e.getCause() instanceof IOException unusable) {
                BuildOutput.error(format("workshop session %s could not be opened.", line(StagingStore.shortId(session))),
                        literal("isx cannot use its lock file:"), lines(WorkshopReview.messageOf(unusable)));
                return 1;
            }
            BuildOutput.error(format("workshop session %s is open in another terminal.", line(StagingStore.shortId(session))),
                    literal("Go on there, or exit its agent and keep the instance first."));
            return 1;
        }
        try (open) {
            return endingWithNextSteps(() -> goBack(session));
        }
    }

    /** {@link #resume} of {@code session}, which this process holds open. */
    private int goBack(String session) throws IOException {
        // Read once it is held: the terminal that had it may have ended it meanwhile
        var manifest = store.load(session).orElse(null);
        if (manifest == null) {
            BuildOutput.error(format("workshop session %s has ended.", line(StagingStore.shortId(session))));
            return 1;
        }
        var meta = manifest.metadata();
        var match = WorkshopSessions.match(listing(), meta);
        if (match.unsure()) {
            BuildOutput.error(WorkshopSessions.UNSURE, WorkshopSessions.unsureDetails(match, meta));
            return 1;
        }
        if (match.node() == null) {
            if (!match.others().isEmpty()) {
                WorkshopSessions.sayOnlyCopies(match, manifest);
                return 1;
            }
            gone(session, InstanceName.of(InstanceName.isValid(meta.instanceName()) ? meta.instanceName()
                    : INSTANCE_PREFIX + StagingStore.shortId(session)), Leaving.REVIEWING, match);
            return 1;
        }
        var instance = InstanceName.of(match.name());
        instanceId = match.id();
        // Before the agent connects: the workshop server refuses an instance the session does not name
        if (!instance.value().equals(meta.instanceName()) || !Objects.equals(match.id(), meta.instanceId())) {
            store.recordInstance(session, instance.value(), match.id());
        }
        var agent = agentOf(manifest);
        if (agent == null) {
            BuildOutput.error(format("isx did not record which agent runs in %s.", instance),
                    format("'isx shell %s' opens a shell there.", instance));
            return 1;
        }
        // The clone may have failed, and the agent then started in the home
        var cd = meta.workspaceDir() == null ? "cd ~ && "
                : "{ cd ~/workspace/" + Container.shellQuote(meta.workspaceDir()) + " 2>/dev/null || cd ~; } && ";
        try {
            if (!ready(instance.value())) return notReadied(session, instance);
            var briefed = hasBrief(instance.value());
            if (!briefed && !goesBackWithoutBrief(session, instance)) return 0;
            BuildOutput.step(format("Going back to the agent in %s.", instance));
            sayHowItGoes();
            if (briefed) {
                // The first launch may have ended before the agent got its first message
                BuildOutput.step("If it starts a new conversation, tell it:");
                BuildOutput.step(KICKOFF);
            }
            return converse(session, instance, cd, agent, null);
        } catch (IOException | RuntimeException e) {
            leaveAfter(e, session, instance);
            throw e;
        }
    }

    /** Says where the workshop stands once its instance could not be readied; the exit code. */
    private int notReadied(String session, InstanceName instance) throws IOException {
        setupOver();
        leave(session, instance, Leaving.REVIEWING);
        return 1;
    }

    /**
     * Whether the running {@code instance} holds the workshop's brief, which the launch writes last,
     * once the clone and the nested isx are set up. A read that fails counts as held.
     */
    private boolean hasBrief(String instance) {
        // An answer on a line of its own: a login shell may print more
        String[] answer;
        try {
            answer = runAsAgentReading(instance, "[ -s " + WorkshopAgent.BRIEF_PATH + " ] || printf '\\n%s\\n' " + NO_BRIEF, BRIEF_LIMIT);
        } catch (RuntimeException e) {
            return true;
        }
        return answer[0].lines().noneMatch(NO_BRIEF::equals);
    }

    /**
     * Says that {@code instance} lacks its brief and what that means, and asks whether to go back
     * all the same: where writing it failed, the agent got it as its first message, so it may still
     * hold a conversation.
     */
    private boolean goesBackWithoutBrief(String session, InstanceName instance) {
        BuildOutput.warn(format("The setup of %s did not finish.", instance),
                literal("It lacks ~/WORKSHOP.md, which tells the agent what to do,"),
                literal("and the repository may be missing too."),
                literal("To start over, end this workshop:"),
                format("isx workshop review --discard %s", line(StagingStore.shortId(session))),
                literal("Then 'isx workshop' starts a new one."));
        return BaseCommand.askYesNo(prompts, "Go back to its agent all the same?", false);
    }

    /** The agent {@code manifest}'s workshop runs; for one that does not say, the agent its template would run now. */
    private WorkshopAgent agentOf(WorkshopManifest manifest) {
        var recorded = manifest.metadata().agent();
        if (recorded != null) return WorkshopAgent.of(List.of(recorded), null);
        var template = builtTemplates().get(manifest.metadata().baseTemplate());
        return template == null ? null : WorkshopAgent.of(template.tools(), config().getPreferredAgent());
    }

    /** What happens once the agent exits: the review, a return, or the end of the workshop. */
    Next afterAgent(String session, InstanceName instance) throws IOException {
        // One read before the first question: a pass the menu or a review repeats does not ask again
        var checked = false;
        // A pick whose build failed leaves the agent work to do, whatever a later pick does
        var buildFailed = false;
        while (true) {
            var manifest = store.load(session).orElse(null);
            if (manifest == null) return sessionRemoved(session, instance);
            if (!checked) {
                checked = true;
                var standing = standing(instance.value(), session);
                if (standing == Standing.GONE || standing == Standing.ENDING) return leave(session, instance, Leaving.REVIEWING, standing);
            }
            // A read request put off is asked about again once the agent exits; until then a failed build is what to go back for
            var readsPutOff = buildFailed && manifest.stagedEntries().isEmpty() && manifest.hasPendingWork();
            if (readsPutOff || !manifest.hasPendingWork()) {
                // Enter goes back to the agent: ending destroys its conversation, so it is typed (#3485)
                var answer = prompts.chooseDefault(readsPutOff ? "Only read requests are still waiting. What now?"
                                : "Nothing is waiting for review. What now?",
                        List.of("Return to the workshop", "Keep the instance to come back to later",
                                "End the workshop and destroy " + instance.shown().text()), null, 1);
                if (answer == null) return leave(session, instance, Leaving.KEEPING);
                switch (answer.strip()) {
                    case "", "1" -> { return Next.RETURN; }
                    case "2" -> { return leave(session, instance, Leaving.KEEPING); }
                    case "3" -> { return end(session, instance); }
                    default -> {
                        prompts.say("Please answer 1, 2 or 3.");
                        continue;
                    }
                }
            }
            var readsBefore = manifest.pendingReadRequests().size();
            var outcome = review(session, true);
            buildFailed |= outcome == WorkshopReview.Outcome.BUILD_FAILED;
            switch (outcome) {
                case RETURN -> { return Next.RETURN; }
                case APPLIED, SAVED -> {
                    // A pick leaves the rest staged: shown again, until nothing waits
                    var left = store.load(session).orElse(null);
                    if (left != null && left.hasPendingWork()) continue;
                    // The menu above offers the return, and ending is typed there
                    if (buildFailed && left != null) continue;
                    return end(session, instance);
                }
                default -> {
                    // A failed build, a discard or answered read requests leave the agent work to
                    // do: with nothing left waiting, the menu above offers the return
                    var left = store.load(session).orElse(null);
                    // A build that failed with other proposals left: the review shown again offers the return (#3521)
                    if (outcome == WorkshopReview.Outcome.BUILD_FAILED && left != null && left.hasPendingWork()) continue;
                    if (outcome != WorkshopReview.Outcome.FAILED && (left == null || !left.hasPendingWork())) {
                        // Read requests answered and nothing else waiting: the agent is what comes next (#3484)
                        if (left != null && readsBefore > 0 && manifest.stagedEntries().isEmpty()) return Next.RETURN;
                        continue;
                    }
                    if (BaseCommand.askYesNo(prompts, "Keep the workshop instance, to return to it later?", true)) {
                        return leave(session, instance, Leaving.KEEPING);
                    }
                    if (!destroyedNow(session, instance, Leaving.KEEPING)) return Next.END;
                    BuildOutput.step("The proposals stay staged. This shows them again:");
                    BuildOutput.step(format("isx workshop review %s", line(StagingStore.shortId(session))));
                    return Next.END;
                }
            }
        }
    }

    /** How a workshop is left, which decides what becomes of the session of a gone instance. */
    private enum Leaving {
        /** What it proposed is reviewed first. */
        REVIEWING,
        /** What waits stays for later. */
        KEEPING,
        /** The person ended it: read requests go with it, and proposals stay. */
        ENDING
    }

    /**
     * Leaves the workshop where its instance stands now, and says so. An answer or a failure may
     * come long after the last reading, so this takes its own: it is the one place that calls an
     * instance kept, gone or ended elsewhere after the agent had it (#3821).
     */
    private Next leave(String session, InstanceName instance, Leaving how) throws IOException {
        return leave(session, instance, how, standing(instance.value(), session));
    }

    /**
     * {@link #leave} on a reading just taken. Another could contradict it: an instance being
     * destroyed is gone a moment later.
     */
    private Next leave(String session, InstanceName instance, Leaving how, Standing standing) throws IOException {
        switch (standing) {
            case HELD, UNREAD -> keptNote(instance, session);
            case ENDING -> endedElsewhere(session, instance);
            case GONE -> {
                var match = lookElsewhere(session, instance);
                if (match.node() == null) gone(session, instance, how, match);
            }
        }
        return Next.END;
    }

    /** {@link #leave} after {@code failure}, which stays the error to report. */
    private void leaveAfter(Exception failure, String session, InstanceName instance) {
        try {
            leave(session, instance, Leaving.KEEPING);
        } catch (IOException | RuntimeException unsaid) {
            failure.addSuppressed(unsaid);
        }
    }

    /**
     * Destroys the instance, if it still holds the session now: another may have taken its name
     * while a question was open. Whether it did; if not, where the workshop stands was said.
     */
    private boolean destroyedNow(String session, InstanceName instance, Leaving how) throws IOException {
        var standing = standing(instance.value(), session);
        if (standing == Standing.HELD) {
            if (destroy(instance.value())) return true;
            standing = standing(instance.value(), session);
        } else if (standing == Standing.UNREAD) {
            notDestroyed(instance);
        }
        leave(session, instance, how, standing);
        return false;
    }

    private static void notDestroyed(InstanceName instance) {
        BuildOutput.warn(format("%s was not destroyed.", instance),
                literal("isx could not check that it is still this workshop's instance."));
    }

    /**
     * Looks for an instance that no longer answers to its name. One renamed while a question was
     * open is said to be kept, under its new name, or ended when another isx destroys it.
     * When isx cannot tell, that is said, and the match is unsure: a listing that fails says neither
     * that the instance is kept nor that it is gone.
     */
    private WorkshopSessions.Match lookElsewhere(String session, InstanceName instance) throws IOException {
        var manifest = store.load(session).orElse(null);
        if (manifest == null) return new WorkshopSessions.Match(null, List.of(), false);
        WorkshopSessions.Match match;
        try {
            match = WorkshopSessions.match(listing(), manifest.metadata());
        } catch (RuntimeException e) {
            BuildOutput.warn(format("isx could not find %s.", instance),
                    literal("It could not check whether it was renamed either:"),
                    lines(BaseCommand.failure(e)),
                    literal("The workshop session stays."),
                    literal("This shows whether its instance is there:"),
                    literal("isx workshop list"));
            return new WorkshopSessions.Match(null, List.of(), true);
        }
        if (match.unsure()) {
            BuildOutput.warn(WorkshopSessions.UNSURE, WorkshopSessions.unsureDetails(match, manifest.metadata()));
        } else if (match.node() != null) {
            var renamed = InstanceName.of(match.name());
            // It may be under destruction by its new name, or gone since the listing: not kept either
            switch (standing(renamed.value(), session)) {
                case HELD, UNREAD -> keptNote(renamed, session);
                case ENDING, GONE -> endedElsewhere(session, renamed);
            }
        }
        return match;
    }

    /**
     * The workshop's instance is gone, destroyed in another terminal (#3476), or {@code match} is
     * unsure of it: what its session still holds can be reviewed here, without a return, or is left
     * for {@code isx workshop review}.
     */
    private void gone(String session, InstanceName instance, Leaving how, WorkshopSessions.Match match) throws IOException {
        var manifest = store.load(session).orElse(null);
        if (manifest == null) {
            endedElsewhere(session, instance);
            return;
        }
        // Read requests alone are not worth a review: no agent is left to read the answers
        var reviewed = how == Leaving.REVIEWING && !manifest.stagedEntries().isEmpty();
        // Of an instance with copies left, the note on them says it is gone, but only after the review
        if (!match.unsure() && (reviewed || how == Leaving.ENDING || match.others().isEmpty())) {
            BuildOutput.warn(format("%s no longer exists, and its agent with it.", instance));
        }
        if (reviewed) review(session, false);
        sayWhatIsLeft(session, how, match);
    }

    /**
     * Names what the session of a gone instance still holds and its commands. A session that holds
     * nothing ends, but only when {@code match} is sure that neither the instance nor a copy is left.
     * One the person ended is held back by neither a copy, as when the destroy succeeds, nor read requests.
     */
    private void sayWhatIsLeft(String session, Leaving how, WorkshopSessions.Match match) throws IOException {
        var manifest = store.load(session).orElse(null);
        if (manifest != null && how != Leaving.ENDING && !match.unsure() && !match.others().isEmpty()) {
            WorkshopSessions.sayOnlyCopies(match, manifest);
        } else if (manifest != null && !manifest.stagedEntries().isEmpty()) {
            BuildOutput.step("Its proposals stay staged. These review them, or discard them:");
            BuildOutput.step(format("isx workshop review %s", line(StagingStore.shortId(session))));
            BuildOutput.step(format("isx workshop review --discard %s", line(StagingStore.shortId(session))));
        } else if (match.unsure()) {
            // lookElsewhere said so: the session stays, whatever it holds
        } else if (manifest != null && how != Leaving.ENDING && manifest.hasPendingWork()) {
            BuildOutput.step("Its read requests stay, though the agent is gone.");
            BuildOutput.step("This ends the session:");
            BuildOutput.step(format("isx workshop review --discard %s", line(StagingStore.shortId(session))));
        } else if (manifest != null) {
            store.discardSession(session);
            BuildOutput.ok("Workshop ended");
        }
    }

    /** The session was removed in another terminal: only an instance still held is left to destroy here. */
    private Next sessionRemoved(String session, InstanceName instance) throws IOException {
        var standing = standing(instance.value(), session);
        if (standing == Standing.GONE || standing == Standing.ENDING) return endedElsewhere(session, instance);
        BuildOutput.step(format("Workshop session %s was discarded", line(StagingStore.shortId(session))));
        if (standing == Standing.HELD) {
            destroy(instance.value());
        } else {
            notDestroyed(instance);
            BuildOutput.step("If it is, this destroys it:");
            BuildOutput.step(format("isx destroy %s", instance));
        }
        return Next.END;
    }

    /**
     * Another isx is destroying the workshop's instance, or already ended the whole workshop (#3512):
     * says so, and leaves the instance and the session to it. {@code isx destroy} keeps the session
     * where a discard removes it, so what is still staged is named with the command that shows it.
     */
    private Next endedElsewhere(String session, InstanceName instance) throws IOException {
        BuildOutput.step(format("The workshop in %s was ended in another terminal.", instance));
        var manifest = store.load(session).orElse(null);
        if (manifest != null && !manifest.stagedEntries().isEmpty()) {
            BuildOutput.step("If its proposals were kept, this shows them:");
            BuildOutput.step(format("isx workshop review %s", line(StagingStore.shortId(session))));
        }
        return Next.END;
    }

    /** Ends the workshop: destroys its instance, then its session, which holds nothing waiting. */
    private Next end(String session, InstanceName instance) throws IOException {
        if (destroyedNow(session, instance, Leaving.ENDING)) {
            store.discardSession(session);
            BuildOutput.ok("Workshop ended");
        }
        return Next.END;
    }

    private static void keptNote(InstanceName instance, String session) {
        BuildOutput.step(format("The workshop instance %s is kept.", instance));
        BuildOutput.step("These go back to its agent, review its proposals, and end it:");
        BuildOutput.step(format("isx workshop --resume %s", instance));
        BuildOutput.step(format("isx workshop review %s", line(StagingStore.shortId(session))));
        BuildOutput.step(format("isx workshop review --discard %s", line(StagingStore.shortId(session))));
    }

    // ── the source ───────────────────────────────────────────────────────────

    /**
     * Readies the nested isx of a {@code --verify-builds} workshop: checks that it answers, and
     * makes {@code inherit} its default for each namespace the host has an account for. Whether it
     * answered; what failed is warned of, and the workshop goes on without it.
     */
    boolean readyNestedIsx(String instance, SpawnConfig config) {
        BuildOutput.stepStart("Setting up the isx inside the instance");
        var namespaces = WorkshopNested.inheritedNamespaces(config);
        String[] ran;
        try {
            ran = runAsAgentReading(instance, WorkshopNested.guestScript(namespaces), NESTED_LIMIT);
        } catch (RuntimeException e) {
            // A failed exec is a nested isx that did not answer: the workshop goes on without it
            ran = new String[] {"", BaseCommand.failure(e)};
        }
        var outcome = WorkshopNested.Outcome.of(ran[0]);
        if (!outcome.ready()) {
            BuildOutput.stepFail(lines(ran[1] == null ? "isx did not answer" : ran[1]));
            BuildOutput.warn(literal("The isx inside the instance does not answer."),
                    literal("The agent cannot build there, and still tries packages and commands."));
            return false;
        }
        BuildOutput.stepDone();
        // A script that answered and then did not finish may have set none of the namespaces it did not name
        var notInherited = ran[1] == null ? outcome.notInherited() : namespaces;
        if (!notInherited.isEmpty()) {
            BuildOutput.warn(format("The isx inside did not take 'inherit' for: %s.", line(String.join(", ", notInherited))),
                    literal("Its builds go without those accounts."));
        }
        return true;
    }

    /** How long readying the nested isx may take. */
    private static final Duration NESTED_LIMIT = Duration.ofMinutes(2);

    /** The template to branch and its agent, or null once the error is said. */
    Source chooseSource(String from) {
        return chooseSource(from, false);
    }

    /** The template to branch and its agent, one that can hold a nested isx when {@code nested}; null once the error is said. */
    Source chooseSource(String from, boolean nested) {
        Map<String, Built> built;
        try {
            built = builtTemplates();
        } catch (RuntimeException e) {
            BuildOutput.error(lines(BaseCommand.failure(e)));
            return null;
        }
        var preferred = config().getPreferredAgent();
        if (from != null) {
            // Whether it has an agent is read from its definition first, so a template that never
            // could hold the workshop is not built for minutes before the next refusal (#3490)
            var definitions = definitions();
            var requires = toolRequires();
            // A built template's own tools decide for it: its definition may have changed since
            var template = built.get(from);
            if (template == null && refusedNotLoaded(from, config())) return null;
            var defined = definitions.containsKey(from);
            if (template == null && defined && WorkshopAgent.of(chainTools(definitions, requires, from), preferred) == null) {
                refuseNoAgent(from, definitions, requires, built, preferred);
                return null;
            }
            if (template == null) {
                // A build in the project's directory takes its templates too, so one only it defines is not unknown (#3605)
                if (!defined && projectFile(from) == null) {
                    BuildOutput.error(format("template '%s' is not defined.", line(from)),
                            withAnAgent(definitions, requires, built, preferred));
                    return null;
                }
                BuildOutput.error(format("template '%s' is not built.", line(from)), format("'isx build %s' builds it.", line(from)));
                return null;
            }
            if (nested && WorkshopNested.unfit(from, template) != null) {
                // The template the workshop would take without --from is named to pass, else the definition to build one
                var fitting = usable(built, WorkshopNested.TEMPLATE, preferred, true);
                var details = fitting != null
                        ? List.of(format("Template '%s' fits: pass --from %s.", line(fitting.template()), line(fitting.template())))
                        : WorkshopNested.offer();
                BuildOutput.error(WorkshopNested.unfit(from, template), details.toArray(TerminalText[]::new));
                return null;
            }
            var tools = template.tools();
            var agent = WorkshopAgent.of(tools, preferred);
            if (agent == null) {
                if (WorkshopAgent.of(chainTools(definitions, requires, from), preferred) != null) refuseOldBuild(from);
                else refuseNoAgent(from, definitions, requires, built, preferred);
                return null;
            }
            return new Source(from, agent);
        }
        var template = nested ? WorkshopNested.TEMPLATE : DEFAULT_SOURCE;
        var source = usable(built, template, preferred, nested);
        if (source == null) {
            var runsVms = nested ? runsVirtualMachines() : java.util.Optional.<Boolean>empty();
            var offered = !nested ? offerDefaultTemplate(built, preferred)
                    : runsVms.orElse(true) ? offerNestedTemplate() : Offer.DECLINED;
            if (offered == Offer.REFUSED) return null;
            if (offered == Offer.BUILT) {
                try {
                    source = usable(builtTemplates(), template, preferred, nested);
                } catch (RuntimeException e) {
                    BuildOutput.error(lines(BaseCommand.failure(e)));
                    return null;
                }
            }
            if (source == null) {
                var lines = nested ? WorkshopNested.noTemplate(runsVms) : List.of(
                        format("the workshop needs %s to be built.", line(DEFAULT_SOURCE)),
                        format("'isx build %s' builds it.", line(DEFAULT_SOURCE)));
                BuildOutput.error(lines.getFirst(), lines.subList(1, lines.size()).toArray(TerminalText[]::new));
                return null;
            }
        }
        sayOtherAgent(source, preferred);
        return source;
    }

    /** Says that {@code source}, which the person did not name, has another agent than the one they prefer. */
    private static void sayOtherAgent(Source source, String preferred) {
        if (preferred == null || source.agent().tool.equals(preferred)) return;
        var title = line(HostAgentProbe.title(preferred));
        if (WorkshopAgent.toolNames().contains(preferred)) {
            BuildOutput.step(format("%s has %s, not %s; --from names another.", line(source.template()), line(source.agent().label), title));
        } else {
            // No template would change that, so --from is not offered as the way to it
            BuildOutput.step(format("The workshop runs %s; it cannot run %s.", line(source.agent().label), title));
        }
    }

    /** Refuses {@code template}, whose definition has an agent that its last build does not. */
    private static void refuseOldBuild(String template) {
        BuildOutput.error(format("the last build of template '%s' has no coding agent.", line(template)),
                format("Its definition has one: 'isx build %s' rebuilds it.", line(template)));
    }

    /**
     * Offers to build {@link #DEFAULT_SOURCE} when it is defined with an agent and not built;
     * anything else that keeps the workshop from it is refused, and no other template stands in (#3520).
     */
    private Offer offerDefaultTemplate(Map<String, Built> built, String preferred) {
        if (refusedNotLoaded(DEFAULT_SOURCE, config())) return Offer.REFUSED;
        var definitions = definitions();
        var name = line(DEFAULT_SOURCE);
        if (WorkshopAgent.of(chainTools(definitions, toolRequires(), DEFAULT_SOURCE), preferred) != null) {
            if (built.containsKey(DEFAULT_SOURCE)) {
                refuseOldBuild(DEFAULT_SOURCE);
                return Offer.REFUSED;
            }
            if (refusedByProject(DEFAULT_SOURCE, definitions)) return Offer.REFUSED;
            BuildOutput.step(format("The workshop starts from %s, which is not built.", name));
            if (!BaseCommand.askYesNo(prompts, "Build " + DEFAULT_SOURCE + " now? It takes a few minutes.", false)) return Offer.DECLINED;
            return buildTemplate(DEFAULT_SOURCE) ? Offer.BUILT : Offer.REFUSED;
        }
        var another = literal("Or name another template with --from.");
        var runs = format("The workshop runs %s.", line(String.join(", ", WorkshopAgent.toolNames())));
        if (definitions.containsKey(DEFAULT_SOURCE)) {
            // Init keeps a tpl-agent of the person's own, so it alone would not help here
            BuildOutput.error(format("template '%s' has no coding agent the workshop can run.", name),
                    format("'isx templates edit %s' lets you add one.", name),
                    literal("Once yours is gone, 'isx init agent' writes one with your agent."), another, runs);
        } else {
            BuildOutput.error(format("the workshop starts from %s, which you do not have.", name),
                    format("'isx init agent' writes %s with your agent.", name), another, runs);
        }
        return Offer.REFUSED;
    }

    /**
     * Whether the working directory's project replaces {@code template}, one it builds on or a tool
     * they install, once that is said: a build here takes the project's file, so the offer would
     * build an untrusted definition in place of the person's.
     */
    private boolean refusedByProject(String template, Map<String, ImageDef> definitions) {
        var start = definitions.get(template);
        // The one template that can be offered before it is written
        if (start == null) start = WorkshopNested.parsed();
        var chain = ImageDef.chain(start, definitions);
        for (var def : chain) {
            var project = projectFile(def.getName());
            if (project == null || isOwnFile(project, definitions.get(def.getName()))) continue;
            sayProjectReplaces("template", def.getName(), template);
            return true;
        }
        // The chain ends at a parent the person does not have, which a build here would take from the project
        var missing = chain.getFirst().getParent();
        if (missing != null && !missing.isBlank() && projectFile(missing) != null) {
            sayProjectReplaces("template", missing, template);
            return true;
        }
        var tools = toolsHere();
        var projectTools = tools.projectToolNames();
        if (projectTools.isEmpty()) return false;
        var ownTools = ToolDefLoader.withoutProjectTools(config().getSearchPaths()).withoutReportingWarnings();
        for (var tool : InitCommand.chainTools(chain, tools.allToolSetups())) {
            if (!projectTools.contains(tool)) continue;
            // As with a template, a search path can name the project's own directory. A tool without a file of
            // the person's has the source "built-in", never read as a path: the project could hold a link of that name
            var own = ownTools.getSource(tool);
            if (!"built-in".equals(own) && sameFile(Path.of(tools.getSource(tool)), Path.of(own))) continue;
            sayProjectReplaces("tool", tool, template);
            return true;
        }
        return false;
    }

    private static void sayProjectReplaces(String kind, String name, String template) {
        BuildOutput.error(format("this project's .incus-spawn/ replaces %s '%s'.", line(kind), line(name)),
                format("A build of %s here would use the project's, not yours.", line(template)),
                literal("Run isx workshop outside the project to build yours."));
    }

    /** The tools a build in the working directory reads, its project's included, read afresh as the build does; a seam for tests. */
    ToolDefLoader toolsHere() {
        return new ToolDefLoader(config().getSearchPaths()).withoutReportingWarnings();
    }

    /** Refuses {@code from}, which has no agent, naming the templates that have one. */
    private void refuseNoAgent(String from, Map<String, ImageDef> definitions, Map<String, List<String>> requires,
            Map<String, Built> built, String preferred) {
        BuildOutput.error(format("template '%s' has no coding agent the workshop can run.", line(from)),
                withAnAgent(definitions, requires, built, preferred));
    }

    /** Names the templates that have an agent, defined or built, or how to get one when there is none. */
    private TerminalText[] withAnAgent(Map<String, ImageDef> definitions, Map<String, List<String>> requires,
            Map<String, Built> built, String preferred) {
        var qualifying = new ArrayList<String>();
        var names = new java.util.TreeSet<>(definitions.keySet());
        names.addAll(built.keySet());
        for (var name : names) {
            var tools = built.containsKey(name) ? built.get(name).tools() : chainTools(definitions, requires, name);
            if (WorkshopAgent.of(tools, preferred) == null) continue;
            qualifying.add(line(name).text() + (built.containsKey(name) ? " (built)" : ""));
        }
        if (!qualifying.isEmpty()) return new TerminalText[] {format("Templates with an agent: %s.", line(String.join(", ", qualifying)))};
        var name = line(DEFAULT_SOURCE);
        // Init writes over no file, one that does not load included, and a build would refuse it
        var broken = notLoaded(config(), DEFAULT_SOURCE);
        if (broken != null) {
            return new TerminalText[] {format("The file of template '%s' could not be loaded.", name),
                    WorkshopReview.shown(broken), literal("'isx templates list' says what to fix in it.")};
        }
        if (WorkshopAgent.of(chainTools(definitions, requires, DEFAULT_SOURCE), preferred) != null) {
            // Only its last build lacks the agent, or it would have qualified
            return new TerminalText[] {format("%s's definition has an agent, but its last build does not.", name),
                    format("'isx build %s' rebuilds it.", name)};
        }
        // Init never changes a tpl-agent of the person's own, so it would not help one who has it
        return new TerminalText[] {definitions.containsKey(DEFAULT_SOURCE)
                ? format("'isx templates edit %s' lets you add an agent to %s.", name, name)
                : format("'isx init agent' writes %s with your agent.", name)};
    }

    /** The templates this host can build, which name an agent; a seam for tests. */
    Map<String, ImageDef> definitions() {
        return definitions(config());
    }

    /**
     * The trusted definitions over {@code config}'s search paths, loaded once per launch: the
     * {@code --from} check and the read question both read them before the agent's first screen.
     */
    Map<String, ImageDef> definitions(SpawnConfig config) {
        return layers(config).defs();
    }

    private LayeredDefinitions<ImageDef> layers(SpawnConfig config) {
        if (loadedDefinitions == null) loadedDefinitions = ImageDef.loadTrustedLayers(config.getSearchPaths(), ignored -> {});
        return loadedDefinitions;
    }

    /**
     * The person's file for {@code template} that isx could not load, or null: the template then
     * looks missing, or an earlier layer's definition that this file overrides looks like the one
     * in effect, so the workshop would be about another template than theirs.
     */
    private Path notLoaded(SpawnConfig config, String template) {
        var live = definitions(config).get(template);
        var dirs = new ArrayList<Path>();
        dirs.add(ImageDef.userImagesDir().toAbsolutePath().normalize());
        for (var path : config.getSearchPaths()) {
            dirs.add(Path.of(HostResourceSetup.expandHostTilde(path)).resolve("images").toAbsolutePath().normalize());
        }
        var liveLayer = live == null || live.isBuiltIn() ? -1
                : dirs.lastIndexOf(Path.of(live.getSource()).toAbsolutePath().normalize().getParent());
        for (var failed : layers(config).parseFailures()) {
            if (template.equals(likelyName(failed, null)) && dirs.lastIndexOf(failed.getParent()) >= liveLayer) return failed;
        }
        return null;
    }

    /** Names each file {@code target} builds on that does not load: the workshop can go on, but the template's build cannot. */
    private void warnOfBrokenParents(Target target, SpawnConfig config) {
        if (target.live() == null) return;
        // The chain ends at a parent that is missing, so each layer is asked for its parent
        for (var def : ImageDef.chain(target.live(), definitions(config))) {
            if (def.isRoot()) continue;
            var broken = notLoaded(config, def.getParent());
            if (broken == null) continue;
            BuildOutput.warn(format("The file of template '%s' could not be loaded.", line(def.getParent())), WorkshopReview.shown(broken),
                    format("%s builds on it, so isx build refuses until it is fixed.", line(def.getName())),
                    literal("'isx templates list' says what to fix in it."));
        }
    }

    /** A top-level {@code name:} of a definition file that need not parse as YAML. */
    private static final Pattern DECLARED_NAME = Pattern.compile("(?m)^name:[ \\t]*[\"']?([A-Za-z0-9._-]+)");

    /**
     * The template a file that did not load is for: the name it declares, else the built-in's or its
     * own file name. {@code confineToRoot} is the project of a project's file, which is not read when
     * it links out of it, and null for a file of the person's.
     */
    static String likelyName(Path file, Path confineToRoot) {
        try {
            // It may have failed to load for being a FIFO, which must not be opened here either
            var declared = DECLARED_NAME.matcher(new String(DefinitionFiles.readBytes(file, confineToRoot), StandardCharsets.UTF_8));
            if (declared.find()) return declared.group(1);
        } catch (IOException | RuntimeException e) {
            // Its file name still says what it is for
        }
        var fileName = file.getFileName().toString();
        for (var builtin : ImageDef.builtinNames()) {
            if (fileName.equals(ImageDef.builtinFilenameFor(builtin))) return builtin;
        }
        return fileName.substring(0, fileName.lastIndexOf('.'));
    }

    /**
     * The file of the working directory's project that defines {@code template}, or would once it
     * loads, and so takes the place of the person's; null for none.
     */
    Path projectFile(String template) {
        return projectFile(ImageDef.loadLayers(ignored -> {}), Path.of(".incus-spawn/images").toAbsolutePath().normalize(), template);
    }

    /** {@link #projectFile(String)} among {@code layers}, whose project keeps its templates in {@code dir}. */
    static Path projectFile(LayeredDefinitions<ImageDef> layers, Path dir, String template) {
        var def = layers.defs().get(template);
        if (def != null && def.getProjectRoot() != null) return Path.of(def.getSource());
        for (var failed : layers.parseFailures()) {
            if (dir.equals(failed.getParent()) && template.equals(likelyName(failed, DefinitionFiles.projectRootOf(dir)))) return failed;
        }
        return null;
    }

    /** {@link #definitions}, once loaded; null again once this launch writes a definition. */
    private LayeredDefinitions<ImageDef> loadedDefinitions;

    /** What each tool requires, by name, as a build adds it; a seam for tests. */
    Map<String, List<String>> toolRequires() {
        var requires = new java.util.HashMap<String, List<String>>();
        for (var tool : toolSetups()) requires.put(tool.name(), tool.requires());
        return requires;
    }

    /**
     * The tools {@code name}'s chain installs, from the definitions alone: those it lists and
     * those they require, as a build adds them ({@code BuildSource.listedTools}).
     */
    static Set<String> chainTools(Map<String, ImageDef> definitions, Map<String, List<String>> requires, String name) {
        var tools = new java.util.HashSet<String>();
        var pending = new java.util.ArrayDeque<String>();
        var seen = new java.util.HashSet<String>();
        for (var def = definitions.get(name); def != null && seen.add(def.getName()); def = def.getParent() == null ? null : definitions.get(def.getParent())) {
            if (def.getTools() != null) def.getTools().forEach(ref -> pending.add(ref.getName()));
        }
        while (!pending.isEmpty()) {
            var tool = pending.poll();
            if (tools.add(tool)) pending.addAll(requires.getOrDefault(tool, List.of()));
        }
        return tools;
    }

    /** How the offer to build the template the workshop starts from ended: built, declined or not made, or refused with its own error. */
    enum Offer { BUILT, DECLINED, REFUSED }

    /**
     * Offers to write and build {@code tpl-workshop-vm} for {@code --verify-builds} (#3481), or to
     * build it when its definition is already there and would fit.
     */
    Offer offerNestedTemplate() {
        var name = WorkshopNested.TEMPLATE;
        var definitions = definitions();
        var defined = definitions.containsKey(name);
        // One that does not load looks as if it were not there, and is never written over
        if (refusedNotLoaded(name, config()) || !defined && refusedNotLoaded(DEFAULT_SOURCE, config())) return Offer.REFUSED;
        // The definition it writes builds on tpl-agent: without that, it would leave a file that never builds
        if (!defined && !definitions.containsKey(DEFAULT_SOURCE)) return Offer.DECLINED;
        if (defined) {
            // A definition of the person's that would not fit once built is said as such, never built for minutes first
            var tools = chainTools(definitions, toolRequires(), name);
            var unfit = WorkshopNested.unfit(name, new Built(tools, ImageDef.resolveVm(definitions.get(name), definitions)));
            if (unfit == null && WorkshopAgent.of(tools, config().getPreferredAgent()) == null) {
                unfit = format("template '%s' has no coding agent the workshop can run.", line(name));
            }
            if (unfit != null) {
                BuildOutput.error(unfit, format("--verify-builds needs a VM with %s and an agent.", line(WorkshopNested.TOOL)),
                        format("'isx templates edit %s' changes it.", line(name)));
                return Offer.REFUSED;
            }
        }
        if (refusedByProject(name, definitions)) return Offer.REFUSED;
        BuildOutput.step(format("--verify-builds needs a built VM template with %s.", line(WorkshopNested.TOOL)));
        if (!defined) {
            BuildOutput.step(format("isx can write %s: %s with %s, as a VM.", line(name), line(DEFAULT_SOURCE), line(WorkshopNested.TOOL)));
        }
        var question = (defined ? "Build " + name + " now?" : "Write it and build it now?") + " It takes a few minutes.";
        if (!BaseCommand.askYesNo(prompts, question, false)) return Offer.DECLINED;
        if (!defined) {
            try {
                writeNestedTemplate();
            } catch (IOException | RuntimeException e) {
                BuildOutput.error(format("%s could not be written: %s", line(name), lines(BaseCommand.failure(e))));
                return Offer.REFUSED;
            }
            BuildOutput.step(format("Wrote %s.yaml, which 'isx templates edit' changes.", line(name)));
        }
        return buildTemplate(name) ? Offer.BUILT : Offer.REFUSED;
    }

    /** Writes {@link WorkshopNested#definition()} to the person's images directory, never over a file there. */
    void writeNestedTemplate() throws IOException {
        var file = ImageDef.userImagesDir().resolve(WorkshopNested.TEMPLATE + ".yaml");
        OwnDirectory.create(file.getParent());
        if (!dev.incusspawn.util.HostFile.at(file).durable().notFollowingLinks().readable()
                .createOnce(WorkshopNested.definition() + "\n")) {
            throw new IOException(file + " is already there");
        }
        loadedDefinitions = null;
    }

    /** Builds {@code template} as {@code isx build} does; whether it is built. Tests record it instead. */
    boolean buildTemplate(String template) {
        var build = new BuildCommand();
        build.names = List.of(template);
        build.accountWarnings = accountWarnings;
        try {
            return build.doExecute().getResultValue() == 0;
        } catch (Exception e) {
            BuildOutput.error(lines(BaseCommand.failure(e)));
            return false;
        }
    }

    /** Whether a workshop started without {@code --from} would find its template among {@code built}. */
    static boolean startsFrom(Map<String, Built> built) {
        return usable(built, DEFAULT_SOURCE, null, false) != null;
    }

    /** {@code template} with its agent when {@code built} holds it with one, and it fits a nested isx when {@code nested}; else null. */
    private static Source usable(Map<String, Built> built, String template, String preferred, boolean nested) {
        var found = built.get(template);
        if (found == null || nested && !WorkshopNested.fits(found)) return null;
        var agent = WorkshopAgent.of(found.tools(), preferred);
        return agent == null ? null : new Source(template, agent);
    }

    // ── the questions ────────────────────────────────────────────────────────

    /** An answer that can be to go without: {@code chosen} is null then, where a null answer is the end of input (#3602). */
    record Answer<T>(T chosen) {
        static <T> Answer<T> without() { return new Answer<>(null); }
    }

    /**
     * What the agent may read of the person's own definitions, the file of {@code target} aside once it
     * may read that one; asked only when there are some, null at the end of input.
     */
    private ReadTier askTier(SpawnConfig config, Target target) {
        var named = target != null && !target.reads().isEmpty();
        var own = new ArrayList<>(ownDefinitions(config));
        if (named) own.remove(Path.of(target.live().getSource()));
        if (own.isEmpty()) return ReadTier.BUILTIN;
        var options = List.of(
                "Only isx's built-in templates and tools",
                "Also the names, parents, descriptions and tools of yours",
                "Also every template and tool file of yours, whole");
        while (true) {
            BuildOutput.step(format("You have %s of templates and tools of your own.",
                    line(own.size() + (named ? " other" : "") + (own.size() == 1 ? " file" : " files"))));
            var answer = prompts.chooseDefault(named ? "What else may the agent read?" : "What may the agent read?",
                    options, "The agent can ask to read more as it works, and you answer here.", 1);
            if (answer == null) return null;
            var tier = switch (answer.strip()) {
                case "", "1" -> ReadTier.BUILTIN;
                case "2" -> ReadTier.METADATA;
                case "3" -> ReadTier.FULL;
                default -> null;
            };
            if (tier == null) {
                prompts.say("Please answer 1, 2 or 3.");
                continue;
            }
            if (tier == ReadTier.FULL) warnOfSecrets(config, own);
            return tier;
        }
    }

    /**
     * The template {@code named} on the command line, not shown to the agent yet; null once it is
     * said why there is none: its file does not load, the project defines it, or input ended.
     */
    private Target resolveTarget(String named, SpawnConfig config) {
        if (refused(named, config)) return null;
        var name = askWhichTemplate(named, definitions(config));
        if (name == null || !name.equals(named) && refused(name, config)) return null;
        return new Target(name, definitions(config).get(name), List.of());
    }

    /** Whether a workshop on {@code template} would be about another file than the one in effect, once that is said. */
    private boolean refused(String template, SpawnConfig config) {
        if (refusedNotLoaded(template, config)) return true;
        var live = definitions(config).get(template);
        var own = live != null && !live.isBuiltIn();
        var project = projectFile(template);
        // A search path can name the project's own directory, whose files a workshop then does change
        if (project == null || isOwnFile(project, live)) return false;
        var details = new ArrayList<TerminalText>();
        details.add(literal("It is defined in the project's .incus-spawn/, and a workshop"));
        details.add(literal("changes only the templates in your own directories."));
        if (own) details.add(literal("To improve your own of that name, run it outside the project."));
        BuildOutput.error(format("template '%s' belongs to this project.", line(template)), details.toArray(TerminalText[]::new));
        return true;
    }

    /** Whether {@code template} has a file of the person's that could not be loaded, once that is said. */
    private boolean refusedNotLoaded(String template, SpawnConfig config) {
        var broken = notLoaded(config, template);
        if (broken == null) return false;
        BuildOutput.error(format("the file of template '%s' could not be loaded.", line(template)),
                WorkshopReview.shown(broken), literal("'isx templates list' says what to fix in it."));
        return true;
    }

    /** Whether {@code project} is the file of {@code live} itself, as when a search path names the project's directory. */
    private static boolean isOwnFile(Path project, ImageDef live) {
        return live != null && !live.isBuiltIn() && sameFile(project, Path.of(live.getSource()));
    }

    private static boolean sameFile(Path a, Path b) {
        try {
            return Files.isSameFile(a, b);
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * The template the person means by {@code named}: itself when it exists or is close to no other
     * name, else their answer, since a typo would otherwise start a new template (#3475). Null at the end of input.
     */
    String askWhichTemplate(String named, Map<String, ImageDef> definitions) {
        if (definitions.containsKey(named)) return named;
        // Compared without the prefix they share, which would make any two short names close
        var byStem = new java.util.TreeMap<String, List<String>>();
        for (var name : new java.util.TreeSet<>(definitions.keySet())) {
            byStem.computeIfAbsent(stem(name), s -> new ArrayList<>()).add(name);
        }
        var close = MappedDefinition.closestNames(stem(named), byStem.keySet());
        if (close.isEmpty()) return named;
        // The answers in the order they are offered: each template equally close, then a new one
        var names = new ArrayList<String>();
        var options = new ArrayList<String>();
        for (var stem : close) {
            for (var name : byStem.get(stem)) {
                names.add(name);
                options.add("Improve " + line(name).text());
            }
        }
        BuildOutput.step(names.size() == 1
                ? format("You have no template %s, but there is %s.", line(named), line(names.getFirst()))
                : format("You have no template %s, but some names are close to it.", line(named)));
        names.add(named);
        options.add("Start a new template, " + line(named).text());
        while (true) {
            var answer = prompts.chooseDefault("Which one is the workshop for?", options, null, 1);
            if (answer == null) return null;
            var picked = answer.isBlank() ? 1 : WorkshopReview.parseNumber(answer, names.size());
            if (picked >= 1) return names.get(picked - 1);
            prompts.say(names.size() == 2 ? "Please answer 1 or 2." : "Please answer a number from 1 to " + names.size() + ".");
        }
    }

    private static String stem(String template) {
        return template.startsWith("tpl-") ? template.substring("tpl-".length()) : template;
    }

    /**
     * {@code target} with what naming it lets the agent read (#3475): its whole file, and of the
     * person's templates it builds on what the {@code metadata} tier shows. Said, never asked:
     * the person has just asked for that file to be improved.
     */
    private Target shown(Target target, SpawnConfig config) {
        var live = target.live();
        if (live == null || live.isBuiltIn()) return target;
        var reads = new ArrayList<AllowedRead>();
        var parents = new ArrayList<String>();
        for (var def : ImageDef.chain(live, definitions(config))) {
            if (def.isBuiltIn() || def.getSource() == null) continue;
            if (def != live) parents.add(def.getName());
            reads.add(new AllowedRead(WorkshopManifest.DefinitionKind.TEMPLATE, def.getName(),
                    Path.of(def.getSource()).toAbsolutePath().normalize().toString(), def == live ? ReadTier.FULL : ReadTier.METADATA));
        }
        BuildOutput.step(format("You asked the agent to improve %s,", line(target.name())));
        BuildOutput.step("so it may read the whole file.");
        if (!parents.isEmpty()) {
            BuildOutput.step("It also sees the names, parents, descriptions and tools of");
            BuildOutput.step(format("the templates yours builds on: %s.", line(String.join(", ", parents))));
        }
        warnOfSecrets(config, List.of(Path.of(live.getSource())));
        return new Target(target.name(), live, reads);
    }

    /** Names the files a full read would hand over with a credential in them, which the server replaces before the agent reads it. */
    void warnOfSecrets(SpawnConfig config, List<Path> files) {
        var values = new java.util.HashMap<String, String>();
        try {
            SecretRedactor.redactConfig(config).secretValues().keySet().forEach(v -> values.put(v, "host-credential"));
        } catch (RuntimeException e) {
            // The shapes alone still find most credentials
        }
        var flagged = new ArrayList<String>();
        for (var file : files) {
            try {
                if (!SecretRedactor.scrubText(DefinitionFiles.readString(file, null), values).hits().isEmpty()) flagged.add(String.valueOf(file.getFileName()));
            } catch (IOException | RuntimeException e) {
                // A file that does not read is not handed over whole either
            }
        }
        if (flagged.isEmpty()) return;
        var details = new ArrayList<TerminalText>();
        details.add(literal("The agent reads a marker in place of that text."));
        flagged.forEach(name -> details.add(line(name)));
        BuildOutput.warn(literal(flagged.size() == 1 ? "One of your files holds text that looks like a credential."
                : "Some of your files hold text that looks like a credential."), details.toArray(TerminalText[]::new));
    }

    /** The repository the workshop works on, offered from the checkout the working directory is in; null at the end of input. */
    private Answer<WorkshopRepo.Choice> askRepo() {
        var checkout = detectCheckout(workingDirectory());
        if (checkout == null) return Answer.without();
        var choices = new ArrayList<WorkshopRepo.Choice>();
        var labels = new ArrayList<String>();
        var url = WorkshopRepo.cloneUrl(checkout.originUrl());
        if (url != null) {
            var branch = WorkshopRepo.remoteBranch(checkout);
            choices.add(new WorkshopRepo.Remote(url, branch, WorkshopRepo.dirFor(url)));
            labels.add("Clone " + TerminalText.line(url).text() + (branch != null ? ", branch " + TerminalText.line(branch).text() : "")
                    + (checkout.pushed() ? "" : " (your unpushed commits stay here)"));
        }
        BuildOutput.step(format("This directory is in the Git checkout %s", line(String.valueOf(checkout.top().getFileName()))));
        if (checkout.shallow()) {
            // A bundle of a shallow history names parents it does not hold, so its clone fails
            BuildOutput.step("It is a shallow clone, so its commits cannot be copied.");
            if (choices.isEmpty()) {
                BuildOutput.step("The workshop starts without a repository.");
                return Answer.without();
            }
        } else {
            var name = checkout.top().getFileName() == null ? "repo" : checkout.top().getFileName().toString();
            var branch = WorkshopRepo.validBranch(checkout.branch()) ? checkout.branch() : null;
            choices.add(new WorkshopRepo.Snapshot(checkout.top(), branch, WorkshopRepo.dirFor(name)));
            labels.add("Copy its commits; uncommitted and untracked files stay here");
        }
        labels.add("Work without a repository");
        while (true) {
            var answer = prompts.chooseDefault("What should the workshop work on?", labels, null, 1);
            if (answer == null) return null;
            var picked = answer.isBlank() ? 1 : WorkshopReview.parseNumber(answer, labels.size());
            if (picked < 1) {
                prompts.say("Please answer a number from 1 to " + labels.size() + ".");
                continue;
            }
            return picked <= choices.size() ? new Answer<>(choices.get(picked - 1)) : Answer.without();
        }
    }

    // ── the failure report ───────────────────────────────────────────────────

    /** The first message of an agent that was given the failure report. */
    static final String REPORT_KICKOFF = "Read ~/WORKSHOP.md and follow it: the template failed to build, and the report is there to read.";

    /**
     * The failure report of {@code template} the person gives the agent, having been offered to read
     * it, or none, which {@code without} names; null at the end of input.
     */
    private Answer<WorkshopFailure.Report> askReport(String template, String without) {
        var report = WorkshopFailure.read(template);
        if (report == null) {
            BuildOutput.warn(format("isx has no failure report of %s to read.", line(template)),
                    literal("The workshop starts without it."));
            return Answer.without();
        }
        if (builtSince(report)) {
            BuildOutput.warn(format("The failure report of %s is out of date.", line(template)),
                    literal("The template was built after it, so the workshop starts without it."));
            return Answer.without();
        }
        BuildOutput.step(format("The failure report of %s (%s):", line(template), line(CleanCommand.formatSize(report.size()))));
        BuildOutput.step(WorkshopReview.shown(report.file()));
        BuildOutput.step("isx replaced what looks like a credential in it, but can miss one.");
        BuildOutput.step("Look for anything private before you give it to the agent.");
        while (true) {
            var answer = prompts.chooseDefault("What should isx do with the report?",
                    List.of("Show it first", "Give it to the agent", without), null, 1);
            if (answer == null) return null;
            switch (answer.strip()) {
                case "", "1" -> BuildOutput.frame(TerminalText.guestLines(report.text()));
                case "2" -> { return new Answer<>(report); }
                case "3" -> { return Answer.without(); }
                default -> prompts.say("Please answer 1, 2 or 3.");
            }
        }
    }

    /** Whether the template of {@code report} was built after it was written. */
    private boolean builtSince(WorkshopFailure.Report report) {
        var built = lastBuilt(report.template());
        return built != null && report.written().isBefore(built);
    }

    /** Writes {@code report} to the instance; whether it is there. A failure is warned of. */
    boolean giveReport(String instance, WorkshopFailure.Report report) {
        String failure;
        try {
            failure = runAsAgent(instance, WorkshopFailure.guestScript(report.template()),
                    new ByteArrayInputStream(report.text().text().getBytes(StandardCharsets.UTF_8)), BRIEF_LIMIT);
        } catch (RuntimeException e) {
            // A failed exec costs the report alone: the workshop goes on without it
            failure = BaseCommand.failure(e);
        }
        if (failure == null) return true;
        BuildOutput.warn(literal("The failure report could not be written to the instance."), lines(failure));
        return false;
    }

    /** On a return to the agent, the reports the person gives it of the builds that failed in the review, each offered once; null at the end of input. */
    List<WorkshopFailure.Report> offerFailedBuilds() {
        var reports = new ArrayList<WorkshopFailure.Report>();
        for (var template : failedBuilds) {
            // A later pick can have built it as a parent: nothing is left to fix
            var saved = WorkshopFailure.read(template);
            if (saved != null && builtSince(saved)) continue;
            var answer = askReport(template, "Return without it");
            if (answer == null) return null;
            if (answer.chosen() != null) reports.add(answer.chosen());
        }
        failedBuilds.clear();
        return reports;
    }

    /** Writes {@code reports} to the instance; the message that points the agent at those that are there, or null for none. */
    String giveReports(String instance, List<WorkshopFailure.Report> reports) {
        var given = reports.stream().filter(report -> giveReport(instance, report)).map(WorkshopFailure.Report::template).toList();
        return given.isEmpty() ? null : WorkshopFailure.returnMessage(given);
    }

    // ── the repository and the brief ─────────────────────────────────────────

    /**
     * Trusts the clone in the agents that ask before working in a folder they have not seen, as
     * a build trusts a template's repositories: Claude Code's question defaults to leaving, so
     * the person's first Enter would otherwise end the agent before it starts.
     */
    void trustClone(String instance, WorkshopRepo.Choice handed) {
        var entry = new ImageDef.RepoEntry();
        entry.setPath("~/workspace/" + handed.dir());
        if (handed instanceof WorkshopRepo.Remote remote) entry.setUrl(remote.url());
        var repos = List.of(entry);
        var container = Container.within(incus(), instance, BuildOutput.bound(), TRUST_LIMIT);
        try {
            GuestProvisioning.trustInClaude(container, repos);
            GuestProvisioning.trustInCodex(container, repos);
            GuestProvisioning.trustInAntigravity(container, repos);
        } catch (RuntimeException e) {
            BuildOutput.warn(literal("The agent may ask whether to trust the repository's folder."), lines(BaseCommand.failure(e)));
        }
    }

    /** Where the host keeps the bundle of a checkout's commits while {@code instance} clones it. */
    private Path bundleFile(String instance) {
        return store.stagingRoot().resolve("bundles").resolve(instance + ".bundle");
    }

    /** Clones {@code repo} into the instance's {@code ~/workspace}; whether it is there. A failure is warned of. */
    boolean handOver(String instance, WorkshopRepo.Choice repo) throws IOException {
        var script = WorkshopRepo.guestScript(repo);
        String failure;
        switch (repo) {
            case WorkshopRepo.Remote remote -> {
                BuildOutput.stepStart(format("Cloning %s", line(remote.url())));
                failure = runAsAgent(instance, script, InputStream.nullInputStream(), null);
            }
            case WorkshopRepo.Snapshot snapshot -> {
                BuildOutput.stepStart(format("Copying the commits of %s", line(snapshot.checkout().toString())));
                var file = bundleFile(instance);
                var dir = OwnDirectory.createPrivate(file.getParent());
                try {
                    failure = bundle(snapshot, file);
                    if (failure == null) {
                        try (var in = Files.newInputStream(file)) {
                            failure = runAsAgent(instance, script, in, null);
                        }
                    }
                } finally {
                    dev.incusspawn.util.HostFile.delete(file).under(dir).ifPresent();
                }
            }
        }
        if (failure == null) {
            BuildOutput.stepDone();
            return true;
        }
        BuildOutput.stepFail(lines(failure));
        BuildOutput.warn(literal("The workshop starts without the repository."));
        return false;
    }

    /** Whether {@code repo}, given to {@code --repo}, names a directory on the host rather than a URL. */
    static boolean looksLikeLocalPath(String repo) {
        if (repo.startsWith("/") || repo.startsWith("~") || repo.startsWith(".")) return true;
        if (repo.contains("://") || repo.contains("@")) return false;
        try {
            return Files.isDirectory(Path.of(repo));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /** The brief left at {@link WorkshopAgent#BRIEF_PATH}: what the workshop is for, what it has, and the playbook. */
    static String brief(Target target, WorkshopRepo.Choice asked, WorkshopRepo.Choice handed, ReadTier tier) {
        return brief(target, asked, handed, tier, false);
    }

    /** The brief, with the nested isx's playbook when {@code nested}. */
    static String brief(Target target, WorkshopRepo.Choice asked, WorkshopRepo.Choice handed, ReadTier tier, boolean nested) {
        return brief(target, asked, handed, tier, nested, null);
    }

    /** The brief, pointing at {@code report} when the instance holds it; null for none. */
    static String brief(Target target, WorkshopRepo.Choice asked, WorkshopRepo.Choice handed, ReadTier tier, boolean nested,
                        WorkshopFailure.Report report) {
        var text = new StringBuilder();
        text.append("You run in an isx workshop: a disposable isx instance where you help the user write isx templates.\n");
        text.append("The MCP server '").append(McpClientRegistration.WORKSHOP_SERVER_NAME)
                .append("' gives you isx's documentation and definitions, and stages what you propose.")
                .append(" Nothing you stage changes the user's host until the user reviews it there.\n\n");
        text.append(goal(target, tier));
        if (report != null) {
            text.append("Failed build: the last build of '").append(report.template()).append("' failed, and its report is at ")
                    .append(WorkshopFailure.shownGuestPath(report.template())).append(". ").append(WorkshopFailure.AS_DATA).append("\n");
        }
        if (handed instanceof WorkshopRepo.Remote remote) {
            text.append("Repository: ").append(remote.url()).append(", cloned at ~/workspace/").append(remote.dir()).append(".\n");
        } else if (handed instanceof WorkshopRepo.Snapshot snapshot) {
            text.append("Repository: a copy of the commits of the user's checkout '").append(snapshot.checkout().getFileName())
                    .append("', at ~/workspace/").append(snapshot.dir())
                    .append(". It has no remote, and none of the user's uncommitted changes or untracked files.\n");
        } else if (asked != null) {
            text.append("Repository: ").append(asked.label()).append(" could not be cloned here; ask the user how to get it.\n");
        } else {
            text.append("Repository: none.\n");
        }
        text.append(target != null && !target.reads().isEmpty() ? "You may read the user's other templates and tools: "
                : "You may read the user's own templates and tools: ").append(switch (tier) {
            case BUILTIN -> "not at all, only isx's built-in ones";
            case METADATA -> "their names, parents, descriptions and tools";
            case FULL -> "whole";
        }).append(". A read past that records a request the user answers on the host.\n\n");
        if (nested) text.append(WorkshopNested.brief());
        text.append("Follow this playbook, which the server also serves as its '").append(WorkshopPlaybook.PROMPT_NAME).append("' prompt:\n\n");
        text.append(WorkshopPlaybook.text()).append("\n\n");
        var readable = target != null && target.readable(tier);
        if (report != null) {
            text.append("Start by reading the failure report").append(readable ? " and the template" : "")
                    .append(", then tell the user why the build failed and how you would fix it.\n");
        } else {
            text.append(readable
                    ? "Start by reading the template, then say in two sentences what it sets up, and ask the user what to improve.\n"
                    : "Start by saying in two sentences what you will do, then ask the user what the template is for.\n");
        }
        return text.toString();
    }

    /** The brief's goal: whether the template exists, and whether the agent can read it first (#3475). */
    private static String goal(Target target, ReadTier tier) {
        if (target == null) return "Goal: a template for the user's work, or a better one, as the user describes it.\n";
        if (target.live() == null) return "Goal: a new template '" + target.name() + "'.\n";
        if (target.live().isBuiltIn()) {
            return "Goal: improve the template '" + target.name() + "', which is built into isx. Read it first with read_template.\n";
        }
        var goal = "Goal: improve the user's template '" + target.name() + "'";
        if (!target.readable(tier)) {
            return goal + ". The user has not let you read the file: read_template asks them for it.\n";
        }
        return goal + " (" + WorkshopReview.shown(Path.of(target.live().getSource())).text()
                + "). The user lets you read it: read it first with read_template."
                + (target.reads().size() > 1 ? " list_templates shows the templates it builds on." : "") + "\n";
    }

    private static List<ToolSetup> toList(Iterable<ToolSetup> tools) {
        var list = new ArrayList<ToolSetup>();
        tools.forEach(list::add);
        return list;
    }

    /** The workshop session's id an instance's listing entry holds, or null. */
    static String sessionOf(JqValue instance) {
        var value = instance.path("config").pathText(Metadata.WORKSHOP_SESSION, null);
        return Metadata.isWorkshopSession(value) ? value : null;
    }
}
