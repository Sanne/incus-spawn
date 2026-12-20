package dev.incusspawn.command;

import dev.incusspawn.RuntimeServices;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.config.BuildSource;
import dev.incusspawn.config.CredentialCheck;
import dev.incusspawn.incus.GuestExec;
import dev.incusspawn.incus.IncusClient;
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
import dev.incusspawn.OwnDirectory;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.workshop.DestinationPolicy;
import dev.incusspawn.workshop.StagingStore;
import dev.incusspawn.workshop.WorkshopManifest;
import dev.incusspawn.workshop.WorkshopManifest.ReadTier;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
    static final String INSTANCE_PREFIX = "workshop-";
    /** How long writing the brief into the instance may take. */
    private static final Duration BRIEF_LIMIT = Duration.ofSeconds(30);
    /** How long trusting the clone in the agents' settings may take. */
    private static final Duration TRUST_LIMIT = Duration.ofSeconds(30);
    /** The largest definition file the read prompt's scan reads. */
    private static final long SCAN_MAX_BYTES = 1 << 20;
    /** The most of a clone's error output kept. */
    private static final int CLONE_OUTPUT = 64 * 1024;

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
        for (var def : ImageDef.loadTrusted(config.getSearchPaths(), ignored -> {}).values()) {
            if (def.isBuiltIn() || DEFAULT_SOURCE.equals(def.getName()) || def.getSource() == null) continue;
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
    boolean branch(String source, String instance, String session, String target) {
        var incus = incus();
        var stamps = new LinkedHashMap<String, String>();
        stamps.put(Metadata.WORKSHOP_SESSION, session);
        stamps.put(Metadata.PURPOSE, target == null ? "isx workshop" : "isx workshop for " + target);
        try (var held = TemplateLock.reading(source, BuildOutput.bound())) {
            var sourceInstance = incus.instanceMetadataOrThrow(source);
            if (sourceInstance == null) {
                BuildOutput.error(format("template '%s' is not built.", line(source)), format("'isx build %s' builds it.", line(source)));
                return false;
            }
            var request = new BranchFlow.Request(source, instance, false, null, NetworkMode.FULL, null, null, null, null,
                    List.of(), true, stamps, false);
            var preflight = BranchFlow.preflight(incus, request, ImageDef.loadAll(), this::askForMissing, sourceInstance);
            try (var block = BuildOutput.branchHeader(line(instance), line(source))) {
                BranchFlow.create(incus, preflight);
                block.success(format("%s ready", line(instance)));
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
        var errors = new ByteArrayOutputStream();
        var stage = limit == null
                ? GuestExec.in(incus(), instance).unbounded("a clone takes as long as the repository needs")
                : GuestExec.in(incus(), instance).within(limit);
        var outcome = stage.loginShell("agentuser", script).piped(stdin, OutputStream.nullOutputStream(), errors);
        if (outcome instanceof GuestExec.Outcome.Exited exited) {
            if (exited.success()) return null;
            var said = errors.toString(StandardCharsets.UTF_8).strip();
            if (said.length() > CLONE_OUTPUT) said = said.substring(said.length() - CLONE_OUTPUT);
            return said.isEmpty() ? "it exited with " + exited.code() : said;
        }
        return "it did not finish in time";
    }

    /** Writes the bundle of {@code snapshot} to {@code file}; null on success, else why not. */
    String bundle(WorkshopRepo.Snapshot snapshot, Path file) {
        return WorkshopRepo.bundle(snapshot, file);
    }

    /** Gives the person the agent: {@code command} as the agent, in the instance's terminal. False when the instance could not be readied. */
    boolean attach(String instance, String command) {
        var incus = incus();
        var prepared = InstancePrep.prepareInstanceWithMetadata(incus, instance);
        if (prepared == null) return false;
        var resolver = new ActionResolver(incus, RuntimeServices.toolDefLoader(), RuntimeServices.toolSetups(), ImageDef.loadAll(w -> {}));
        var prep = prepared.shell(resolver, instance).prep().withCommandOnly(command);
        BuildOutput.step(format("Connecting to %s", line(instance)));
        ZmxSocketForward.interactiveShell(incus, instance, "agentuser", prep, ShellMenu.NONE);
        return true;
    }

    /** The review of {@code session}, with the return to the workshop offered. */
    WorkshopReview.Outcome review(String session) throws IOException {
        return new WorkshopReview(store, prompts, true).review(session);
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
                BuildOutput.error(literal("--repo takes an HTTPS, SSH or git:// URL."), format("It was given: %s", line(options.repo())));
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
        var instance = INSTANCE_PREFIX + session.substring(0, 8);
        store.createSession(session, tier, instance, source.template(), repo == null ? null : repo.label());
        if (!branch(source.template(), instance, session, options.target())) {
            store.discardSession(session);
            return 1;
        }
        try {
            var handed = repo != null && handOver(instance, repo) ? repo : null;
            if (handed != null) trustClone(instance, handed);
            var nested = options.verifyBuilds() && readyNestedIsx(instance, config);
            var brief = brief(options.target(), repo, handed, tier, nested);
            var briefFailure = runAsAgent(instance, "umask 077; cat > " + WorkshopAgent.BRIEF_PATH,
                    new ByteArrayInputStream(brief.getBytes(StandardCharsets.UTF_8)), BRIEF_LIMIT);
            if (briefFailure != null) {
                BuildOutput.warn(format("The workshop's brief could not be written to %s: %s", line(WorkshopAgent.BRIEF_PATH), lines(briefFailure)));
            }
            var cd = handed == null ? "cd ~ && " : "cd ~/workspace/" + handed.dir() + " && ";
            var first = true;
            while (true) {
                var command = first ? source.agent().start(brief) : null;
                if (command == null) {
                    if (first) {
                        BuildOutput.step(format("%s starts without a first message. Tell it:", line(source.agent().label)));
                        BuildOutput.step(format("Read %s and follow it.", line(WorkshopAgent.BRIEF_PATH)));
                    }
                    command = source.agent().resume(toList(toolSetups()));
                }
                first = false;
                if (!attach(instance, cd + command)) {
                    keptNote(instance, session);
                    return 1;
                }
                if (afterAgent(session, instance) == Next.END) return 0;
            }
        } catch (IOException | RuntimeException e) {
            // The instance and its session outlive the failure: say how to come back to them or end them
            keptNote(instance, session);
            throw e;
        }
    }

    /** What happens once the agent exits: the review, a return, or the end of the workshop. */
    Next afterAgent(String session, String instance) throws IOException {
        while (true) {
            var manifest = store.load(session).orElse(null);
            if (manifest == null) {
                BuildOutput.step(format("Workshop session %s was discarded", line(session)));
                destroy(instance);
                return Next.END;
            }
            if (!manifest.hasPendingWork()) {
                var answer = prompts.choose("Nothing is waiting for review. What now?",
                        List.of("Return to the workshop", "Keep the instance to come back to later"), null,
                        "end the workshop and destroy its instance");
                if (answer == null || answer.isBlank()) return end(session, instance);
                switch (answer.strip()) {
                    case "1" -> { return Next.RETURN; }
                    case "2" -> {
                        keptNote(instance, session);
                        return Next.END;
                    }
                    default -> {
                        prompts.say("Please answer 1 or 2, or press Enter.");
                        continue;
                    }
                }
            }
            var outcome = review(session);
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
                    if (outcome != WorkshopReview.Outcome.FAILED && (left == null || !left.hasPendingWork())) continue;
                    if (BaseCommand.askYesNo(prompts, "Keep the workshop instance, to return to it later?", true)) {
                        keptNote(instance, session);
                    } else {
                        destroy(instance);
                        BuildOutput.step("The proposals stay staged. This shows them again:");
                        BuildOutput.step(format("isx workshop review %s", line(session)));
                    }
                    return Next.END;
                }
            }
        }
    }

    /** Ends the workshop: destroys its instance, then its session, which holds nothing waiting. */
    private Next end(String session, String instance) throws IOException {
        if (destroy(instance)) {
            store.discardSession(session);
            BuildOutput.ok("Workshop ended");
        } else {
            keptNote(instance, session);
        }
        return Next.END;
    }

    private static void keptNote(String instance, String session) {
        BuildOutput.step(format("The workshop instance %s is kept.", line(instance)));
        BuildOutput.step("These enter it, review what it staged, and end it:");
        BuildOutput.step(format("isx shell %s", line(instance)));
        BuildOutput.step(format("isx workshop review %s", line(session)));
        BuildOutput.step(format("isx workshop review --discard %s", line(session)));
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
                BuildOutput.error(format("template '%s' has no coding agent the workshop can run.", line(from)),
                        format("Choose a template whose tools include one of: %s.", line(String.join(", ", WorkshopAgent.toolNames()))));
                return null;
            }
            return new Source(from, agent);
        }
        if (nested) built.values().removeIf(template -> !WorkshopNested.fits(template));
        var picked = pick(built, preferred);
        if (picked != null) return picked;
        if (nested) {
            var lines = WorkshopNested.noTemplate(runsVirtualMachines());
            BuildOutput.error(lines.getFirst(), lines.subList(1, lines.size()).toArray(TerminalText[]::new));
            return null;
        }
        BuildOutput.error(literal("the workshop needs a built template with a coding agent."),
                format("'isx init' builds %s with your agent.", line(DEFAULT_SOURCE)),
                literal("Or name another template with --from."),
                format("The workshop runs %s.", line(String.join(", ", WorkshopAgent.toolNames()))));
        return null;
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
        var container = dev.incusspawn.incus.Container.within(incus(), instance, BuildOutput.bound(), TRUST_LIMIT);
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

    /** The agent's first message: what the workshop is for, what it has, and the playbook. */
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
