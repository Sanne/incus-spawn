package dev.incusspawn.command;

import dev.incusspawn.RuntimeServices;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.config.BuildSource;
import dev.incusspawn.config.CredentialCheck;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.GuestExec;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.BranchFlow;
import dev.incusspawn.lifecycle.TemplateLock;
import dev.incusspawn.lifecycle.ZmxSocketForward;
import dev.incusspawn.mcp.WorkshopPlaybook;
import dev.incusspawn.proxy.McpClientRegistration;
import dev.incusspawn.tool.ActionResolver;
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

    /** The template a workshop starts from when the person names none and it is built. */
    static final String DEFAULT_SOURCE = "tpl-agent";
    /** The prefix of every workshop instance's name, followed by the start of its session's id. */
    static final String INSTANCE_PREFIX = StagingStore.INSTANCE_PREFIX;
    /** What {@link #hasBrief}'s script prints when the brief is not there. */
    static final String NO_BRIEF = "isx-no-brief";
    /** How long writing the brief into the instance may take. */
    private static final Duration BRIEF_LIMIT = Duration.ofSeconds(30);
    /** How long trusting the clone in the agents' settings may take. */
    private static final Duration TRUST_LIMIT = Duration.ofSeconds(30);
    /** The largest definition file the read prompt's scan reads. */
    private static final long SCAN_MAX_BYTES = 1 << 20;
    /** The most of a clone's error output kept. */
    private static final int CLONE_OUTPUT = 64 * 1024;

    /** The agent's first message: the brief is in the instance, at {@link WorkshopAgent#BRIEF_PATH}. */
    static final String KICKOFF = "Read ~/WORKSHOP.md and follow it, then ask what the template is for.";

    /** What the command line asked for. */
    record Options(String target, String repo, String from, String read, boolean verifyBuilds) {
        Options(String target, String repo, String from, String read) {
            this(target, repo, from, read, false);
        }
    }

    /** A built template: the tools it was built with, and whether its instances are virtual machines. */
    record Built(Set<String> tools, boolean vm) {}

    /** The template a workshop branches, and the agent it runs. */
    record Source(String template, WorkshopAgent agent) {}

    /** How one round in the workshop ended. */
    enum Next { RETURN, END }

    final StagingStore store;
    final Prompts prompts;
    /** What this workshop's reviews wrote, whose next steps are its last lines. */
    final WorkshopNextSteps nextSteps = new WorkshopNextSteps();
    /** The id Incus gave this workshop's instance: tells it from a copy once the session that recorded it is removed; null when not read. */
    String instanceId;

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
        var built = new LinkedHashMap<String, Built>();
        for (var entry : incus().listJsonConfig().asList()) {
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
    boolean askForMissing(String template, List<CredentialCheck.Missing> missing) {
        var needing = new LinkedHashMap<CredentialCheck.Missing, List<String>>();
        missing.forEach(credential -> needing.put(credential, List.of(template)));
        try {
            return new InitCommand().askForMissing(needing);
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
            var preflight = BranchFlow.preflight(incus, request, ImageDef.loadAll(), this::askForMissing, sourceInstance);
            try (var block = BuildOutput.branchHeader(instance.shown(), source.shown())) {
                BranchFlow.create(incus, preflight);
                block.success(format("%s ready", instance));
            }
            return true;
        } catch (BranchFlow.BranchException e) {
            if (!e.reported()) BuildOutput.error(lines(BaseCommand.failure(e)));
            return false;
        } catch (RuntimeException e) {
            BuildOutput.error(lines(BaseCommand.failure(e)));
            return false;
        }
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
            var said = errors.text().strip();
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
        var prepared = InstancePrep.prepareInstanceWithMetadata(incus, instance.value());
        if (prepared == null) return false;
        var resolver = new ActionResolver(incus, RuntimeServices.toolDefLoader(), RuntimeServices.toolSetups(), ImageDef.loadAll(w -> {}));
        var prep = prepared.shell(resolver, instance.value()).prep().withCommandOnly(command);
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
        return new WorkshopReview(store, prompts, offerReturn, nextSteps).review(session);
    }

    /** Where the workshop's instance stands: still its session's, being destroyed by another isx, or no longer there. */
    enum Standing { HELD, ENDING, GONE }

    /**
     * Where {@code instance} stands for {@code session}: one read, after the agent exits. A read
     * that fails counts as held, so a passing fault never ends the workshop. So does a mark whose
     * writer no longer holds the instance's lock: it was killed before it destroyed the instance.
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
            return Standing.HELD;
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
        var said = out.text();
        if (outcome instanceof GuestExec.Outcome.Exited exited) {
            // Output past the cap is not read as a whole answer, whatever the exit
            if (exited.success() && out.truncated()) return new String[] {said, "it printed more than " + CLONE_OUTPUT + " bytes"};
            if (exited.success()) return new String[] {said, null};
            var why = errors.text().strip();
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
        var source = chooseSource(options.from(), options.verifyBuilds());
        if (source == null) return 1;
        var config = config();
        if (tier == null) tier = askTier(config);
        if (tier == null) return 1;
        if (repo == null && options.repo() == null) repo = askRepo();

        var session = Metadata.newWorkshopSession();
        var instance = InstanceName.of(INSTANCE_PREFIX + StagingStore.shortId(session));
        var chosenRepo = repo;
        var chosenTier = tier;
        // Held until this process ends, however it ends: what says a kept session from an open one (#3478)
        try (var open = store.open(session)) {
            return endingWithNextSteps(() -> launch(options, session, instance, source, chosenRepo, chosenTier, config));
        }
    }

    /** Makes {@code session} and its instance, readies it, and gives the person its agent. */
    private int launch(Options options, String session, InstanceName instance, Source source, WorkshopRepo.Choice repo,
                       ReadTier tier, SpawnConfig config) throws IOException {
        store.createSession(session, tier, instance.value(), source.template(), repo == null ? null : repo.label(),
                source.agent().tool, repo == null ? null : repo.dir());
        if (!branch(InstanceName.of(source.template()), instance, session, options.target())) {
            store.discardSession(session);
            return 1;
        }
        try {
            // What tells the workshop from a copy of it once either is renamed
            instanceId = idOf(instance.value());
            try {
                store.recordInstance(session, instance.value(), instanceId);
            } catch (NoSuchFileException e) {
                if (store.load(session).isPresent()) throw e;
                // Discarded in another terminal while the branch ran, which found no instance to destroy
                sessionRemoved(session, instance);
                return 0;
            }
            var handed = repo != null && handOver(instance.value(), repo) ? repo : null;
            if (handed != null) trustClone(instance.value(), handed);
            var nested = options.verifyBuilds() && readyNestedIsx(instance.value(), config);
            var brief = brief(options.target(), repo, handed, tier, nested);
            var briefFailure = runAsAgent(instance.value(), "umask 077; cat > " + WorkshopAgent.BRIEF_PATH,
                    new ByteArrayInputStream(brief.getBytes(StandardCharsets.UTF_8)), BRIEF_LIMIT);
            if (briefFailure != null) {
                BuildOutput.warn(format("The workshop's brief could not be written to %s: %s", line(WorkshopAgent.BRIEF_PATH), lines(briefFailure)));
            }
            var cd = handed == null ? "cd ~ && " : "cd ~/workspace/" + handed.dir() + " && ";
            // The brief is in the instance, so the agent's first message only points at it (#3486);
            // the whole brief stands in only where writing it failed
            var kickoff = briefFailure == null ? KICKOFF : brief;
            BuildOutput.step("Talk to the agent about the template you need.");
            sayHowItGoes();
            var command = source.agent().start(kickoff);
            if (command == null) {
                BuildOutput.step(format("%s starts without a first message. Tell it:", line(source.agent().label)));
                BuildOutput.step(KICKOFF);
            }
            return converse(session, instance, cd, source.agent(), command);
        } catch (IOException | RuntimeException e) {
            // The instance and its session outlive the failure: say how to come back to them or end them
            keptNote(instance, session);
            throw e;
        }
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
        while (true) {
            if (command == null) command = agent.resume(toList(toolSetups()));
            if (!attach(instance, cd + command)) return notReadied(session, instance);
            command = null;
            if (afterAgent(session, instance) == Next.END) return 0;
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
                    : INSTANCE_PREFIX + StagingStore.shortId(session)));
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
            keptNote(instance, session);
            throw e;
        }
    }

    /** Says where the workshop stands once its instance could not be readied; the exit code. */
    private int notReadied(String session, InstanceName instance) throws IOException {
        switch (standing(instance.value(), session)) {
            case GONE -> gone(session, instance);
            case ENDING -> endedElsewhere(session, instance);
            case HELD -> keptNote(instance, session);
        }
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
        // One read per exit of the agent: a pass the menu or a review repeats does not ask again
        var checked = false;
        while (true) {
            var manifest = store.load(session).orElse(null);
            if (manifest == null) return sessionRemoved(session, instance);
            if (!checked) {
                checked = true;
                switch (standing(instance.value(), session)) {
                    case GONE -> { return gone(session, instance); }
                    case ENDING -> { return endedElsewhere(session, instance); }
                    case HELD -> { }
                }
            }
            if (!manifest.hasPendingWork()) {
                // Enter goes back to the agent: ending destroys its conversation, so it is typed (#3485)
                var answer = prompts.chooseDefault("Nothing is waiting for review. What now?",
                        List.of("Return to the workshop", "Keep the instance to come back to later",
                                "End the workshop and destroy " + instance.shown().text()), null, 1);
                if (answer == null) {
                    keptNote(instance, session);
                    return Next.END;
                }
                switch (answer.strip()) {
                    case "", "1" -> { return Next.RETURN; }
                    case "2" -> {
                        keptNote(instance, session);
                        return Next.END;
                    }
                    case "3" -> { return end(session, instance); }
                    default -> {
                        prompts.say("Please answer 1, 2 or 3.");
                        continue;
                    }
                }
            }
            var readsBefore = manifest.pendingReadRequests().size();
            var outcome = review(session, true);
            switch (outcome) {
                case RETURN -> { return Next.RETURN; }
                case APPLIED, SAVED -> {
                    // A pick leaves the rest staged: shown again, until nothing waits
                    var left = store.load(session).orElse(null);
                    if (left != null && left.hasPendingWork()) continue;
                    return end(session, instance);
                }
                default -> {
                    // A failed build, a discard or answered read requests leave the agent work to
                    // do: with nothing left waiting, the menu above offers the return
                    var left = store.load(session).orElse(null);
                    if (outcome != WorkshopReview.Outcome.FAILED && (left == null || !left.hasPendingWork())) {
                        // Read requests answered and nothing else waiting: the agent is what comes next (#3484)
                        if (left != null && readsBefore > 0 && manifest.stagedEntries().isEmpty()) return Next.RETURN;
                        continue;
                    }
                    if (BaseCommand.askYesNo(prompts, "Keep the workshop instance, to return to it later?", true)) {
                        keptNote(instance, session);
                    } else {
                        destroy(instance.value());
                        BuildOutput.step("The proposals stay staged. This shows them again:");
                        BuildOutput.step(format("isx workshop review %s", line(StagingStore.shortId(session))));
                    }
                    return Next.END;
                }
            }
        }
    }

    /**
     * The workshop's instance is gone, destroyed in another terminal (#3476): what its session
     * still holds can be reviewed here, without a return, or is left for {@code isx workshop review}.
     */
    private Next gone(String session, InstanceName instance) throws IOException {
        BuildOutput.warn(format("%s no longer exists, and its agent with it.", instance));
        var manifest = store.load(session).orElse(null);
        // Read requests alone are not worth a review: no agent is left to read the answers
        if (manifest != null && !manifest.stagedEntries().isEmpty()) review(session, false);
        manifest = store.load(session).orElse(null);
        if (manifest != null && !manifest.stagedEntries().isEmpty()) {
            BuildOutput.step("Its proposals stay staged. These review them, or discard them:");
            BuildOutput.step(format("isx workshop review %s", line(StagingStore.shortId(session))));
            BuildOutput.step(format("isx workshop review --discard %s", line(StagingStore.shortId(session))));
        } else if (manifest != null && manifest.hasPendingWork()) {
            BuildOutput.step("Its read requests stay, though the agent is gone.");
            BuildOutput.step("This ends the session:");
            BuildOutput.step(format("isx workshop review --discard %s", line(StagingStore.shortId(session))));
        } else if (manifest != null) {
            store.discardSession(session);
            BuildOutput.ok("Workshop ended");
        }
        return Next.END;
    }

    /** The session was removed in another terminal: only an instance still held is left to destroy here. */
    private Next sessionRemoved(String session, InstanceName instance) throws IOException {
        if (standing(instance.value(), session) != Standing.HELD) return endedElsewhere(session, instance);
        BuildOutput.step(format("Workshop session %s was discarded", line(StagingStore.shortId(session))));
        destroy(instance.value());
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
        var standing = destroy(instance.value()) ? Standing.GONE : standing(instance.value(), session);
        switch (standing) {
            case GONE -> {
                store.discardSession(session);
                BuildOutput.ok("Workshop ended");
            }
            case ENDING -> endedElsewhere(session, instance);
            case HELD -> keptNote(instance, session);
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
            var defined = definitions.containsKey(from) && !built.containsKey(from);
            if (defined && WorkshopAgent.of(chainTools(definitions, requires, from), preferred) == null) {
                refuseNoAgent(from, definitions, requires, built, preferred);
                return null;
            }
            var template = built.get(from);
            if (template == null) {
                BuildOutput.error(format("template '%s' is not built.", line(from)), format("'isx build %s' builds it.", line(from)));
                return null;
            }
            if (nested && WorkshopNested.unfit(from, template) != null) {
                // The template the workshop would take without --from is named to pass, else the definition to build one
                built.values().removeIf(other -> !WorkshopNested.fits(other));
                var fitting = pick(built, preferred);
                var details = fitting != null
                        ? List.of(format("Template '%s' fits: pass --from %s.", line(fitting.template()), line(fitting.template())))
                        : WorkshopNested.offer();
                BuildOutput.error(WorkshopNested.unfit(from, template), details.toArray(TerminalText[]::new));
                return null;
            }
            var tools = template.tools();
            var agent = WorkshopAgent.of(tools, preferred);
            if (agent == null) {
                refuseNoAgent(from, definitions, requires, built, preferred);
                return null;
            }
            return new Source(from, agent);
        }
        if (nested) built.values().removeIf(template -> !WorkshopNested.fits(template));
        var picked = pick(built, preferred);
        if (picked != null) return picked;
        if (nested) {
            var runsVms = runsVirtualMachines();
            var offered = runsVms.isEmpty() || runsVms.get() ? offerNestedTemplate() : Offer.DECLINED;
            if (offered == Offer.REFUSED) return null;
            if (offered == Offer.BUILT) {
                Map<String, Built> again;
                try {
                    again = builtTemplates();
                } catch (RuntimeException e) {
                    BuildOutput.error(lines(BaseCommand.failure(e)));
                    return null;
                }
                again.values().removeIf(template -> !WorkshopNested.fits(template));
                picked = pick(again, preferred);
                if (picked != null) return picked;
            }
            var lines = WorkshopNested.noTemplate(runsVms);
            BuildOutput.error(lines.getFirst(), lines.subList(1, lines.size()).toArray(TerminalText[]::new));
            return null;
        }
        BuildOutput.error(literal("the workshop needs a built template with a coding agent."),
                format("'isx init' builds %s with your agent.", line(DEFAULT_SOURCE)),
                literal("Or name another template with --from."),
                format("The workshop runs %s.", line(String.join(", ", WorkshopAgent.toolNames()))));
        return null;
    }

    /** Refuses {@code from}, which has no agent, naming the templates that have one. */
    private static void refuseNoAgent(String from, Map<String, ImageDef> definitions, Map<String, List<String>> requires,
            Map<String, Built> built, String preferred) {
        var details = new ArrayList<TerminalText>();
        var qualifying = new ArrayList<String>();
        var names = new java.util.TreeSet<>(definitions.keySet());
        names.addAll(built.keySet());
        for (var name : names) {
            var tools = built.containsKey(name) ? built.get(name).tools() : chainTools(definitions, requires, name);
            if (WorkshopAgent.of(tools, preferred) == null) continue;
            qualifying.add(line(name).text() + (built.containsKey(name) ? " (built)" : ""));
        }
        if (qualifying.isEmpty()) {
            details.add(format("'isx init' writes %s with your agent.", line(DEFAULT_SOURCE)));
        } else {
            details.add(format("Templates with an agent: %s.", line(String.join(", ", qualifying))));
        }
        BuildOutput.error(format("template '%s' has no coding agent the workshop can run.", line(from)),
                details.toArray(TerminalText[]::new));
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
        if (loadedDefinitions == null) loadedDefinitions = ImageDef.loadTrusted(config.getSearchPaths(), ignored -> {});
        return loadedDefinitions;
    }

    /** {@link #definitions}, once loaded; null again once this launch writes a definition. */
    private Map<String, ImageDef> loadedDefinitions;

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

    /** How the offer of {@code tpl-workshop-vm} ended: built, declined or not made, or refused with its own error. */
    enum Offer { BUILT, DECLINED, REFUSED }

    /**
     * Offers to write and build {@code tpl-workshop-vm} for {@code --verify-builds} (#3481), or to
     * build it when its definition is already there and would fit.
     */
    Offer offerNestedTemplate() {
        var name = WorkshopNested.TEMPLATE;
        var definitions = definitions();
        var defined = definitions.containsKey(name);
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
        try {
            return build.doExecute().getResultValue() == 0;
        } catch (Exception e) {
            BuildOutput.error(lines(BaseCommand.failure(e)));
            return false;
        }
    }

    /**
     * The template a workshop takes from {@code built} when none is named: {@link #DEFAULT_SOURCE}
     * when it has an agent, else the first with the preferred agent, else the first with any; null for none.
     */
    private static Source pick(Map<String, Built> built, String preferred) {
        var defaultTemplate = built.get(DEFAULT_SOURCE);
        if (defaultTemplate != null && WorkshopAgent.of(defaultTemplate.tools(), preferred) != null) {
            return new Source(DEFAULT_SOURCE, WorkshopAgent.of(defaultTemplate.tools(), preferred));
        }
        Source fallback = null;
        for (var entry : built.entrySet()) {
            var agent = WorkshopAgent.of(entry.getValue().tools(), preferred);
            if (agent == null) continue;
            if (agent.tool.equals(preferred)) return new Source(entry.getKey(), agent);
            if (fallback == null) fallback = new Source(entry.getKey(), agent);
        }
        return fallback;
    }

    // ── the questions ────────────────────────────────────────────────────────

    /** What the agent may read of the person's own definitions, asked only when there are some; null at the end of input. */
    ReadTier askTier(SpawnConfig config) {
        var own = ownDefinitions(config);
        if (own.isEmpty()) return ReadTier.BUILTIN;
        var options = List.of(
                "Only isx's built-in templates and tools",
                "Also the names, parents, descriptions and tools of yours",
                "Also every template and tool file of yours, whole");
        while (true) {
            BuildOutput.step(format("You have %s of templates and tools of your own.",
                    line(own.size() == 1 ? "1 file" : own.size() + " files")));
            var answer = prompts.chooseDefault("What may the agent read?",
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
                if (Files.size(file) > SCAN_MAX_BYTES) continue;
                if (!SecretRedactor.scrubText(Files.readString(file), values).hits().isEmpty()) flagged.add(String.valueOf(file.getFileName()));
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

    /** The repository the workshop works on, offered from the checkout the working directory is in; null for none. */
    WorkshopRepo.Choice askRepo() {
        var checkout = detectCheckout(workingDirectory());
        if (checkout == null) return null;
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
                return null;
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
            return picked <= choices.size() ? choices.get(picked - 1) : null;
        }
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
                var dir = OwnDirectory.createPrivate(store.stagingRoot().resolve("bundles"));
                var file = dir.resolve(instance + ".bundle");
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
    static String brief(String target, WorkshopRepo.Choice asked, WorkshopRepo.Choice handed, ReadTier tier) {
        return brief(target, asked, handed, tier, false);
    }

    /** The brief, with the nested isx's playbook when {@code nested}. */
    static String brief(String target, WorkshopRepo.Choice asked, WorkshopRepo.Choice handed, ReadTier tier, boolean nested) {
        var text = new StringBuilder();
        text.append("You run in an isx workshop: a disposable isx instance where you help the user write isx templates.\n");
        text.append("The MCP server '").append(McpClientRegistration.WORKSHOP_SERVER_NAME)
                .append("' gives you isx's documentation and definitions, and stages what you propose.")
                .append(" Nothing you stage changes the user's host until the user reviews it there.\n\n");
        text.append(target == null
                ? "Goal: a template for the user's work, or a better one, as the user describes it.\n"
                : "Goal: the template '" + target + "', new or improved.\n");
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
        text.append("You may read the user's own templates and tools: ").append(switch (tier) {
            case BUILTIN -> "not at all, only isx's built-in ones";
            case METADATA -> "their names, parents, descriptions and tools";
            case FULL -> "whole";
        }).append(". A read past that records a request the user answers on the host.\n\n");
        if (nested) text.append(WorkshopNested.brief());
        text.append("Follow this playbook, which the server also serves as its '").append(WorkshopPlaybook.PROMPT_NAME).append("' prompt:\n\n");
        text.append(WorkshopPlaybook.text()).append("\n\n");
        text.append("Start by saying in two sentences what you will do, then ask the user what the template is for.\n");
        return text.toString();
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
