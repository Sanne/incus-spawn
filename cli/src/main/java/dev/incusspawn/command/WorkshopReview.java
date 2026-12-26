package dev.incusspawn.command;

import dev.incusspawn.config.AccountResolver;
import dev.incusspawn.config.AccountWarnings;
import dev.incusspawn.config.CredentialCheck;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SchemaModeline;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.config.TemplateReach;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.HostLock;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.Report;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.workshop.DestinationPolicy;
import dev.incusspawn.workshop.OverlayValidator;
import dev.incusspawn.workshop.OverlayValidator.EntryValidation;
import dev.incusspawn.workshop.OverlayValidator.OverlayValidationResult;
import dev.incusspawn.workshop.StagingApplier;
import dev.incusspawn.workshop.StagingApplier.ApplyResult;
import dev.incusspawn.workshop.StagingStore;
import dev.incusspawn.workshop.WorkshopManifest;
import dev.incusspawn.workshop.WorkshopManifest.DefinitionKind;
import dev.incusspawn.workshop.WorkshopManifest.Operation;
import dev.incusspawn.workshop.WorkshopManifest.PendingReadRequest;
import dev.incusspawn.workshop.WorkshopManifest.ReadTier;
import dev.incusspawn.workshop.WorkshopManifest.StagedEntry;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

import static dev.incusspawn.util.TerminalText.concat;
import static dev.incusspawn.util.TerminalText.exact;
import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.join;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.literal;
import static dev.incusspawn.util.TerminalText.number;
import static dev.incusspawn.util.TerminalText.styled;

/**
 * The host's review of what an agent proposed in an {@code isx workshop} session (#3336): its
 * read requests first, then its staged files in the order they would be written, each with its
 * diff or whole text, what it reaches on the host and what the check found, then one choice of
 * what to do with them.
 *
 * <p>Everything a session holds was written by the agent, so every name, summary, path, reason
 * and line of YAML reaches the terminal through {@link TerminalText#line}. A person applies only
 * what they were shown: the apply refuses an entry the agent staged again since
 * ({@link StagingApplier#applyReviewed}), and the review shows the session again.
 *
 * <p>{@code isx workshop review} runs it, and so can a caller that holds the terminal, such as the
 * workshop launcher once its agent exits; {@code offerReturn} adds its "return to the workshop"
 * answer, which ends the review with {@link Outcome#RETURN}.
 */
class WorkshopReview {

    /** How a review ended. */
    enum Outcome {
        /** The review could not start: the session named is unknown or unreadable. */
        FAILED,
        /** The files were written and their templates built. */
        APPLIED,
        /** The files were written, and building their templates failed. */
        BUILD_FAILED,
        /** The files were written, without a build. */
        SAVED,
        /** The proposals were removed from the session. */
        DISCARDED,
        /** The person left the proposals staged, or no terminal was there to ask. */
        LEFT,
        /** The person asked to go back to the workshop ({@code offerReturn}). */
        RETURN
    }

    /** The widest line under an entry's heading, its indent of six columns left of the frame. */
    static final int ENTRY_WIDTH = InitCommand.BOX_WIDTH - 6;

    /**
     * The room for a reach after its two-column gutter. A line of a file has the terminal's width
     * instead ({@link #fileRoom}).
     */
    static final int CONTENT_WIDTH = ENTRY_WIDTH - 2;

    /** The least room a line of a file is cut to, however narrow the terminal. */
    static final int LEAST_FILE_ROOM = 20;

    /** The widest detail of a warning or an error, under its mark. */
    static final int DETAIL_WIDTH = InitCommand.BOX_WIDTH - 10;

    private final StagingStore store;
    private final Prompts prompts;
    private final boolean offerReturn;
    /** What the applies wrote, whose next steps are said last. */
    private final WorkshopNextSteps nextSteps;
    /** Whether this review is a flow of its own, which ends with its next steps, rather than a part of its caller's. */
    private final boolean saysNextSteps;
    /** The templates whose build failed with a report, once this review built any; null before. */
    List<String> failedBuilds;
    /** Read requests the person chose to decide later in this review, by kind and name. */
    private final Set<String> deferredReads = new HashSet<>();
    /** The namespaces this review asked an account for and that still have none, which its build does not ask for again. */
    private final Set<String> accountsAsked = new HashSet<>();
    /** The keys, by their config.yaml path, that the steps this review offered ask for. */
    private final Set<String> keysAsked = new HashSet<>();

    /**
     * @param prompts     where answers are read, or null without a terminal: the review is then
     *                    shown and nothing is asked
     * @param offerReturn whether to offer going back to a running workshop
     */
    WorkshopReview(StagingStore store, Prompts prompts, boolean offerReturn) {
        this(store, prompts, offerReturn, null);
    }

    /**
     * @param callers the caller's record of what its reviews wrote, which it says the next steps of
     *                once its own flow ends ({@link #sayNextSteps}); null for a review that says them itself
     */
    WorkshopReview(StagingStore store, Prompts prompts, boolean offerReturn, WorkshopNextSteps callers) {
        this.store = store;
        this.prompts = prompts;
        this.offerReturn = offerReturn;
        this.nextSteps = callers == null ? new WorkshopNextSteps() : callers;
        this.saysNextSteps = callers == null;
    }

    // ── seams a test replaces ────────────────────────────────────────────────

    SpawnConfig config() {
        return SpawnConfig.load();
    }

    /** The host's trusted definitions, read afresh: never kept across a long review. */
    Map<String, ImageDef> liveDefs(SpawnConfig config) {
        return ImageDef.loadTrusted(config.getSearchPaths(), ignored -> {});
    }

    ToolDefLoader tools(SpawnConfig config) {
        return ToolDefLoader.withoutProjectTools(config.getSearchPaths()).withoutReportingWarnings();
    }

    Iterable<ToolSetup> cdiTools() {
        return ToolDefLoader.CDI_TOOLS;
    }

    DestinationPolicy policy(SpawnConfig config) {
        return DestinationPolicy.of(config);
    }

    /** The columns a file's line is cut to, or {@link Integer#MAX_VALUE} where nobody can press e to read it whole. */
    int columns() {
        return prompts != null && Report.onTerminal() ? Report.width() : Integer.MAX_VALUE;
    }

    /** What this review said already of an account a tool cannot use: its account step hands it on to its build. */
    private final AccountWarnings accountWarnings = new AccountWarnings();

    /** Runs {@code isx account add <name>}'s step at this terminal, never a project's; its exit code. */
    int addAccount(String name) throws Exception {
        var init = accountSetup();
        init.credentials.accountWarnings = accountWarnings;
        return init.addCredential(name, init.trustedToolLoader());
    }

    /** Whose credential steps {@link #addAccount} runs. */
    InitCommand accountSetup() {
        return new InitCommand();
    }

    /** Opens {@code file} in the person's editor; its exit code. */
    int edit(Path file) throws IOException, InterruptedException {
        return TemplatesCommand.launchEditor(file);
    }

    /** The editor {@link #edit} runs, which its failure names. */
    String editorCommand() {
        return TemplatesCommand.resolveEditor();
    }

    /**
     * The definitions {@code isx build} reads here: the trusted layers and the working directory's
     * {@code .incus-spawn/}, whose definition of a name takes the place of the trusted one.
     */
    Map<String, ImageDef> buildDefs() {
        return ImageDef.loadAllWithConflicts().defs();
    }

    /** The tools {@code isx build} here would take from the working directory's {@code .incus-spawn/tools/}. */
    Set<String> projectTools(ToolDefLoader hereTools) {
        return hereTools.projectToolNames();
    }

    /** {@code name} and every tool it requires, through {@code hereTools}, the tools {@code isx build} here reads. */
    private Set<String> withRequires(String name, ToolDefLoader hereTools) {
        return withRequires(name, wanted -> {
            ToolSetup tool = hereTools.find(wanted);
            if (tool == null) {
                for (var java : cdiTools()) if (java.name().equals(wanted)) tool = java;
            }
            return tool;
        });
    }

    /** {@code name} and every tool it requires, each found by {@code find}, which answers null for an unknown one. */
    private static Set<String> withRequires(String name, java.util.function.Function<String, ToolSetup> find) {
        var all = new LinkedHashSet<String>();
        var pending = new java.util.ArrayDeque<String>();
        pending.add(name);
        while (!pending.isEmpty()) {
            var next = pending.poll();
            if (!all.add(next)) continue;
            var tool = find.apply(next);
            if (tool != null) pending.addAll(tool.requires());
        }
        return all;
    }

    /**
     * What {@code isx build} here would build {@code names} from that the review did not show: a
     * template of their chains, parents included, whose definition is the working directory's
     * {@code .incus-spawn/} copy, and a tool of those chains, or one it requires, that the project defines.
     */
    List<String> shadowedHere(List<String> names) {
        var config = config();
        // Read afresh, as the build does: what isx loaded before this apply lacks the tools it wrote. The shared
        // loader is not reloaded, since the TUI's save runs this beside event handlers that resolve tools in it
        var hereTools = new ToolDefLoader(config.getSearchPaths()).withoutReportingWarnings();
        var trusted = liveDefs(config);
        var here = buildDefs();
        var tools = projectTools(hereTools);
        var shadowed = new LinkedHashSet<String>();
        for (var name : names) {
            var built = here.get(name);
            if (built == null) continue;
            var chain = new ArrayList<ImageDef>();
            chain.add(built);
            chain.addAll(ImageDef.ancestors(built, here));
            for (var def : chain) {
                var approved = trusted.get(def.getName());
                if (approved == null || !java.util.Objects.equals(approved.getSource(), def.getSource())) {
                    shadowed.add("template " + def.getName());
                }
                if (def.getTools() == null) continue;
                for (var tool : def.getTools()) {
                    if (tool == null || tool.getName() == null) continue;
                    for (var used : withRequires(tool.getName(), hereTools)) {
                        if (tools.contains(used)) shadowed.add("tool " + used);
                    }
                }
            }
        }
        return List.copyOf(shadowed);
    }

    /**
     * Whether a build that fails here names the workshop that can fix it (#3521): not in the launcher's
     * review, whose return to the agent offers the report instead. {@code isx workshop review} of a kept
     * workshop offers a return too, but ends with the failed build.
     */
    boolean namesWorkshop() {
        return saysNextSteps || !offerReturn;
    }

    /**
     * Builds {@code templates}, which first asks for an account they lack, unless this review
     * already asked for it and it was not set up ({@link #offerAccounts}); whether it succeeded.
     * {@code built} gains each template it put in place, a parent it built first included, and not
     * one whose rebuild the person declined, which is no failure.
     */
    boolean build(List<String> templates, Set<String> built) {
        var build = newBuild();
        build.names = new ArrayList<>(templates);
        build.accountWarnings = accountWarnings;
        build.accountsAsked = Set.copyOf(accountsAsked);
        build.suggestWorkshop = namesWorkshop();
        try {
            return build.doExecute().getResultValue() == 0;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } catch (Exception e) {
            BuildOutput.abandonStep();
            BuildOutput.error(TerminalText.lines(messageOf(e)));
            return false;
        } finally {
            built.addAll(build.builtInRun);
            failedBuilds = List.copyOf(build.reportedFailures);
            BuildOutput.abandonStep();
        }
    }

    /** The build {@link #build} runs. */
    BuildCommand newBuild() {
        return new BuildCommand();
    }

    /** {@code path} as a person reads it: under the home directory, from {@code ~}. */
    static TerminalText shown(Path path) {
        var absolute = path.toAbsolutePath().normalize();
        var home = dev.incusspawn.Environment.home().toAbsolutePath().normalize();
        return absolute.startsWith(home) && !absolute.equals(home)
                ? exact("~/" + home.relativize(absolute))
                : exact(absolute);
    }

    /**
     * A failure's message with every path under the home shown from {@code ~}, as {@link #shown} shows
     * one: such a path is one word the frame cannot break, and the home's own part tells nothing.
     */
    static String messageOf(Throwable e) {
        var message = String.valueOf(e.getMessage());
        var home = dev.incusspawn.Environment.home().toAbsolutePath().normalize();
        var homes = new java.util.LinkedHashSet<String>();
        try {
            homes.add(home.toRealPath().toString());
        } catch (IOException | RuntimeException unresolved) {
            // The home as named is still shortened
        }
        homes.add(home.toString());
        for (var prefix : homes) {
            if (prefix.equals("/")) continue;
            message = message.replace(prefix + "/", "~/");
        }
        return message;
    }

    /** The path a read request names, as {@link #shown}; the agent's text as it is when it is no path of this host. */
    static TerminalText shownRequested(String path) {
        try {
            return shown(Path.of(path));
        } catch (java.nio.file.InvalidPathException notAPath) {
            return exact(path);
        }
    }

    /**
     * {@code text} under an entry's heading, broken at spaces to the frame. Its pieces, as those of
     * {@link #wrapped} and {@link #findingLines}, are {@code exact}: {@code text} was redacted when
     * it was made, or holds what the person approves, which must reach them whole (#3163).
     */
    private static void stepWrapped(TerminalText text) {
        for (var piece : Lines.wrap(text.text(), ENTRY_WIDTH)) BuildOutput.step(exact(piece));
    }

    /** A warning whose message and details are broken at spaces to the frame. */
    private static void warnWrapped(TerminalText message, TerminalText... details) {
        var all = new ArrayList<TerminalText>();
        all.add(message);
        all.addAll(List.of(details));
        var said = wrapped(all);
        BuildOutput.warn(said[0], java.util.Arrays.copyOfRange(said, 1, said.length));
    }

    /** {@code text} as a warning's or an error's details, broken at spaces to the frame. */
    private static TerminalText[] wrapped(List<TerminalText> texts) {
        var out = new ArrayList<TerminalText>();
        for (var text : texts) for (var piece : Lines.wrap(text.text(), DETAIL_WIDTH)) out.add(exact(piece));
        return out.toArray(TerminalText[]::new);
    }

    // ── the session ──────────────────────────────────────────────────────────

    /** Reviews {@code session}, by its whole id. */
    Outcome review(String session) throws IOException {
        var outcome = reviewNamed(session);
        if (!saysNextSteps) return outcome;
        if (outcome == Outcome.APPLIED || outcome == Outcome.SAVED) {
            sayNextSteps();
        } else if (outcome == Outcome.BUILD_FAILED) {
            // The failed build has just said which command builds the files again
            sayUnlisted(unlisted(nextSteps.tools()));
        }
        return outcome;
    }

    private Outcome reviewNamed(String session) throws IOException {
        WorkshopManifest found = null;
        try {
            found = store.load(session).orElse(null);
        } catch (IllegalArgumentException invalid) {
            // An ID that is not a session's is reported as an unknown session below
        } catch (IOException | RuntimeException unreadable) {
            BuildOutput.error(format("workshop session %s could not be read: %s", line(StagingStore.shortId(session)),
                    TerminalText.lines(messageOf(unreadable))));
            return Outcome.FAILED;
        }
        if (found == null) {
            BuildOutput.error(format("there is no workshop session named '%s'.", line(StagingStore.shortId(session))),
                    literal("Run 'isx workshop review' to review the session waiting for review."));
            return Outcome.FAILED;
        }
        return reviewSession(session);
    }

    /** That the proposals of session {@code id} wait on, and the command that shows them. */
    private static void sayLeft(String id) {
        BuildOutput.step("The proposals stay staged. This shows them again:");
        BuildOutput.step(format("isx workshop review %s", line(StagingStore.shortId(id))));
    }

    /** {@code <short id>: 2 proposals, 1 read request}, and the instance it came from when known. */
    private static TerminalText describeSession(WorkshopManifest manifest) {
        var parts = new ArrayList<String>();
        var staged = manifest.stagedEntries().size();
        var reads = manifest.pendingReadRequests().size();
        if (staged > 0) parts.add(staged + (staged == 1 ? " proposal" : " proposals"));
        if (reads > 0) parts.add(reads + (reads == 1 ? " read request" : " read requests"));
        var instance = manifest.metadata().instanceName();
        var id = line(StagingStore.shortId(manifest.metadata().sessionId()));
        var counts = line(String.join(", ", parts));
        return instance == null || instance.isBlank()
                ? format("%s: %s", id, counts)
                : format("%s: %s, from %s", id, counts, line(instance));
    }

    // ── one session ──────────────────────────────────────────────────────────

    /**
     * What one pass of the review read and showed: every apply is held to exactly this. A file the
     * policy refuses has no destination, and {@code outside} says why.
     */
    record Round(
            List<StagedEntry> ordered,
            OverlayValidationResult validation,
            Map<String, DestinationPolicy.TrustedDestination> destinations,
            Map<String, String> outside) {}

    /** Validates the session's batch against the host's definitions as they are now, in the order it would be written. */
    Round round(WorkshopManifest manifest) {
        var config = config();
        var live = liveDefs(config);
        var policy = policy(config);
        var validation = OverlayValidator.validate(manifest.stagedEntries(), live, config, tools(config), cdiTools());
        var ordered = StagingApplier.topologicalOrder(manifest.stagedEntries(), validation.overlaidDefs(), live);
        var destinations = new LinkedHashMap<String, DestinationPolicy.TrustedDestination>();
        var outside = new LinkedHashMap<String, String>();
        for (var entry : ordered) {
            try {
                destinations.put(entry.id(), policy.verifyTargetConfined(entry.kind(), entry.targetPath()));
            } catch (RuntimeException e) {
                outside.put(entry.id(), messageOf(e));
            }
        }
        return new Round(ordered, validation, destinations, outside);
    }

    private Outcome reviewSession(String id) throws IOException {
        var first = true;
        while (true) {
            var manifest = store.loadRequired(id);
            if (first) {
                for (var piece : Lines.wrap(format("Workshop session %s", describeSession(manifest)).text())) {
                    BuildOutput.step(line(piece));
                }
                first = false;
            }
            if (reviewReads(id, manifest)) manifest = store.loadRequired(id);
            if (manifest.stagedEntries().isEmpty()) {
                BuildOutput.step("Nothing is staged in this session.");
                return Outcome.LEFT;
            }
            var round = show(manifest);
            if (prompts == null) {
                BuildOutput.note("To apply or discard them, run this at a terminal:");
                BuildOutput.note(format("isx workshop review %s", line(StagingStore.shortId(id))));
                return Outcome.LEFT;
            }
            var outcome = act(id, round);
            if (outcome != null) return outcome;
        }
    }

    /**
     * Asks about each read request not deferred in this review: allow that file, allow every
     * template's file for the session, deny it, or decide later. Whether anything was asked.
     */
    private boolean reviewReads(String id, WorkshopManifest manifest) throws IOException {
        var open = manifest.pendingReadRequests().stream()
                .filter(r -> !deferredReads.contains(readKey(r)))
                .toList();
        if (open.isEmpty()) return false;
        var tier = manifest.readTier();
        var granted = false;
        for (var request : open) {
            try (var group = BuildOutput.group(literal("Read request"), exact(request.name()))) {
                stepWrapped(format("The agent asked to read the %s definition of %s, which this session may not read yet.",
                        line(request.layer()), exact(request.name())));
                if (request.path() != null && !request.path().isBlank()) {
                    stepWrapped(format("File: %s", shownRequested(request.path())));
                }
                if (!request.reason().isBlank()) stepWrapped(format("The agent says: %s", line(request.reason())));
            }
            if (prompts == null) continue;
            var options = new ArrayList<String>();
            options.add("Allow this file");
            var offersFull = tier != ReadTier.FULL;
            if (offersFull) options.add("Allow every template and tool file for this session");
            options.add("Deny it");
            var answer = askNumber("May the agent read it?", options.stream().map(TerminalText::lines).toList(), "decide later");
            if (answer <= 0) {
                deferredReads.add(readKey(request));
                continue;
            }
            var choice = options.get(answer - 1);
            if (choice.startsWith("Allow this")) {
                try {
                    store.approveRead(id, request.kind(), request.name(), request.path());
                } catch (IllegalArgumentException refused) {
                    // A limit of the allowlist, or a path too long to keep: the request stays waiting
                    BuildOutput.error(format("reading %s was not allowed: %s", line(request.name()),
                            TerminalText.lines(messageOf(refused))));
                    deferredReads.add(readKey(request));
                    continue;
                }
                BuildOutput.ok(format("The agent can read %s now", line(request.name())));
                granted = true;
            } else if (choice.startsWith("Allow every")) {
                allowEvery(store, id, request);
                tier = ReadTier.FULL;
                BuildOutput.ok("The agent can read every template and tool file in this session now");
                tellTheAgent();
                return true;
            } else {
                store.denyRead(id, request.kind(), request.name());
                BuildOutput.ok(format("Denied reading %s", line(request.name())));
            }
        }
        if (granted) tellTheAgent();
        return prompts != null;
    }

    /**
     * After a grant: what the person does next (#3484). An agent they exited reads the grant only in
     * its next turn, which they start; an open one goes on by itself only while it waits for the answer.
     */
    private void tellTheAgent() {
        stepWrapped(literal(offerReturn
                ? "Tell the agent to continue once you return to the workshop."
                : "The agent goes on by itself if it is waiting for this answer. If it is not, tell it to continue in the workshop's terminal."));
    }

    /**
     * Lets the session read every template and tool file, {@code request} allowed as asked. The tier
     * covers every other template's file, so the other waiting requests are only cleared: a path the
     * person was not shown never enters the allowlist.
     */
    static void allowEvery(StagingStore store, String id, PendingReadRequest request) throws IOException {
        store.setReadTier(id, ReadTier.FULL);
        for (var waiting : store.loadRequired(id).pendingReadRequests()) {
            var shown = readKey(waiting).equals(readKey(request));
            try {
                if (shown) store.approveRead(id, request.kind(), request.name(), request.path());
                else store.denyRead(id, waiting.kind(), waiting.name());
            } catch (IllegalArgumentException refused) {
                // A limit of the allowlist: the tier already lets the agent read it
                store.denyRead(id, waiting.kind(), waiting.name());
            }
        }
    }

    static String readKey(PendingReadRequest request) {
        return request.kind().wireName() + ":" + request.name();
    }

    /** Validates the session's batch against the host's definitions as they are now, and shows each file. */
    private Round show(WorkshopManifest manifest) {
        var round = round(manifest);
        var validation = round.validation();
        var widening = new ArrayList<String>();
        int room = fileRoom();
        for (var entry : round.ordered()) {
            var destination = round.destinations().get(entry.id());
            var outside = round.outside().get(entry.id());
            var checked = validation.forEntry(entry.id()).orElse(null);
            try (var group = BuildOutput.group(concat(operationLabel(entry.operation()), literal(" "), exact(entry.name())),
                    exact(place(entry, destination)))) {
                stepWrapped(format("File: %s", shown(entry.targetPath())));
                if (outside != null) findingLines(format("Applying it is refused: %s", exact(outside)));
                if (!entry.summary().isBlank()) stepWrapped(format("The agent says: %s", line(entry.summary())));
                showContent(entry, validation, room);
                if (checked != null) {
                    if (showReach(checked)) widening.add(entry.name());
                    showFindings(checked);
                    if (checked.proxyChange() != null) findingLines(literal(PROXY_NOTE));
                }
            }
        }
        var global = validation.globalFindings();
        for (var finding : global) {
            var said = wrapped(List.of(exact(finding.message())));
            var rest = java.util.Arrays.copyOfRange(said, 1, said.length);
            if (finding.isError()) BuildOutput.error(said[0], rest);
            else BuildOutput.warn(said[0], rest);
        }
        if (!widening.isEmpty()) {
            warnWrapped(format("%s more of the host than before: %s",
                            literal(widening.size() == 1 ? "One proposal reaches" : "These proposals reach"),
                            exact(String.join(", ", widening))),
                    literal("Read each 'Host reach' above before you apply them."));
        }
        if (validation.hasErrors()) {
            warnWrapped(literal("The proposals have errors, so they cannot be applied as they are."),
                    literal("Edit a file with e, pick the files without errors with p, or ask the agent to fix them."));
        }
        return round;
    }

    /** What a proposal's heading says of a tool that changes the proxy, under its findings. */
    static final String PROXY_NOTE = "It changes which requests the host's proxy adds your credentials to,"
            + " so applying it asks you to confirm that on its own.";

    /** Where a proposal's file is, as its heading says it. */
    static String place(StagedEntry entry, DestinationPolicy.TrustedDestination destination) {
        var what = entry.kind() == DefinitionKind.TOOL ? "tools" : "templates";
        if (destination == null) return "outside the directories a workshop may write";
        return destination.layer() == DestinationPolicy.Layer.USER ? "in your " + what : "in a checkout of your " + what;
    }

    private static TerminalText operationLabel(Operation operation) {
        return switch (operation) {
            case CREATE -> literal("NEW");
            case EDIT -> literal("EDIT");
            case DELETE -> literal("DELETE");
        };
    }

    /**
     * What a proposal changes, as a person reads it: a lead line, then the new file whole, an edit
     * as a diff against the file it replaces, or a delete with what takes its place. {@code
     * leadIsFinding} when the lead is something to look at, such as a base file gone from the host;
     * {@code note}, when not null, follows the lead.
     */
    record Content(String lead, boolean leadIsFinding, String note, List<LineDiff.Line> lines) {}

    static Content content(StagedEntry entry, OverlayValidationResult validation) {
        return switch (entry.operation()) {
            case CREATE -> {
                var lines = entry.candidateYaml().lines().toList();
                // The schema line isx itself puts first is left out: a comment for editors, which every new file gets
                var modeline = entry.kind() == DefinitionKind.TOOL ? SchemaModeline.TOOL : SchemaModeline.TEMPLATE;
                var from = !lines.isEmpty() && lines.getFirst().equals(modeline.line()) ? 1 : 0;
                yield new Content("The new file:", false, null, whole(lines.subList(from, lines.size())));
            }
            case EDIT -> {
                var base = baseOf(entry);
                if (base == null) {
                    yield new Content("The file it changes is gone from the host, so here is the whole proposal:", true, null,
                            whole(entry.candidateYaml().lines().toList()));
                }
                var diff = LineDiff.of(base, entry.candidateYaml());
                if (diff.isEmpty()) yield new Content("It leaves the file as it is.", false, null, List.of());
                yield new Content(changesBuiltIn(entry)
                        ? "Changes to the built-in " + entry.kind().wireName() + ", saved as your own copy:"
                        : "Changes to the file:", false, null, diff);
            }
            case DELETE -> {
                if (entry.kind() == DefinitionKind.TOOL) {
                    var source = validation.exposedTools().get(entry.name());
                    yield new Content("It deletes this file.", false, source == null ? null
                            : "Then " + ("built-in".equals(source) ? "isx's built-in" : "the definition from " + source)
                                    + " is used for " + entry.name() + ".", List.of());
                }
                var exposed = validation.overlaidDefs().get(entry.name());
                yield new Content("It deletes this file.", false, exposed == null ? null
                        : "Then the definition from " + exposed.getSource() + " is used for " + entry.name() + ".", List.of());
            }
        };
    }

    private static List<LineDiff.Line> whole(List<String> lines) {
        return lines.stream().map(text -> new LineDiff.Line(' ', text)).toList();
    }

    /** A new file whole, an edit as a diff against the file it replaces, a delete as what takes its place. */
    private static void showContent(StagedEntry entry, OverlayValidationResult validation, int room) {
        var content = content(entry, validation);
        if (content.leadIsFinding()) findingLines(line(content.lead()));
        else BuildOutput.step(line(content.lead()));
        if (content.note() != null) stepWrapped(exact(content.note()));
        int cut = 0;
        boolean removedCut = false;
        // A built-in is no file on the host, so a line removed from one could be read nowhere once cut
        int removedRoom = changesBuiltIn(entry) ? Integer.MAX_VALUE : room;
        var lines = content.lines();
        // Of the whole diff, since a line may be moved away from where it was removed and edited as well
        var removed = marked(lines, '-');
        var added = marked(lines, '+');
        for (var change : lines) {
            boolean removal = change.mark() == '-';
            if (!showContentLine(change.mark(), change.text(), removal ? removedRoom : room, removal ? added : removed)) continue;
            cut++;
            if (removal) removedCut = true;
        }
        if (cut > 0) {
            findingLines(format("%s cut at the … to fit this terminal. Read the whole file with e before you apply it.%s",
                    literal(cut == 1 ? "One line is" : "Some lines are"),
                    literal(removedCut ? " What a removed line said is in the file as it is now." : "")));
        }
    }

    /** The columns a file's line has after its gutter: the terminal's, narrower than the frame or wider. */
    private int fileRoom() {
        return Math.max(LEAST_FILE_ROOM, columns() - (InitCommand.BOX_WIDTH - CONTENT_WIDTH));
    }

    /** Whether {@code entry} changes a built-in the host has no copy of, rather than a file. */
    private static boolean changesBuiltIn(StagedEntry entry) {
        return entry.overridesBuiltIn() && entry.baseSha256() == null;
    }

    /** The text an edit is compared against: the file on the host, or the built-in a new override copies. */
    private static String baseOf(StagedEntry entry) {
        try {
            if (changesBuiltIn(entry)) {
                var tool = entry.kind() == DefinitionKind.TOOL;
                var filename = tool ? ToolDefLoader.builtinToolFilename(entry.name()) : ImageDef.builtinFilenameFor(entry.name());
                // A tool isx defines in code has no file: the whole override is new
                if (filename == null) return tool ? "" : null;
                var resource = (tool ? ToolDefLoader.RESOURCE_DIR : "images/") + filename;
                try (InputStream in = ImageDef.class.getClassLoader().getResourceAsStream(resource)) {
                    return in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8);
                }
            }
            return HostFile.readStringIfPresent(entry.targetPath()).orElse(null);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * One line of a file or a diff, its mark in the gutter. It is never wrapped, since a URL or a
     * checksum broken in two can be neither read nor copied (#3483): one wider than {@code room} is
     * cut at an ellipsis. Where the part that is left would read the same as a line of {@code
     * against}, the other side of the diff, the start they share is cut as well, so the part
     * that differs is shown. Whether it was cut, which the caller must say. Nothing in it is
     * redacted ({@link TerminalText#exact}): a person approves what they read here.
     */
    private static boolean showContentLine(char mark, String text, int room, TreeSet<String> against) {
        var safe = exact(text).text();
        if (mark == '@') {
            BuildOutput.step(styled(BuildOutput.CYAN, format("@@ %s @@", exact(safe))));
            return false;
        }
        var gutter = switch (mark) {
            case '+' -> styled(BuildOutput.GREEN, literal("+ "));
            case '-' -> styled(BuildOutput.RED, literal("- "));
            default -> literal("│ ");
        };
        if (fitting(safe, 0, room) == safe.length()) {
            BuildOutput.step(concat(gutter, exact(safe)));
            return false;
        }
        var cutMark = styled(BuildOutput.YELLOW, literal("…"));
        int to = fitting(safe, 0, room - 1);
        int shared = sharedStart(safe, against);
        if (shared < to) {
            BuildOutput.step(concat(gutter, exact(safe.substring(0, to)), cutMark));
            return true;
        }
        // Half the room for what comes before the difference, so both lines of a pair start at the same place
        int from = shared;
        for (int left = room / 2; from > 0; ) {
            int before = safe.codePointBefore(from);
            left -= widest(before);
            if (left < 0) break;
            from -= Character.charCount(before);
        }
        to = fitting(safe, from, room - 1);
        if (to < safe.length()) to = fitting(safe, from, room - 2);
        BuildOutput.step(concat(gutter, cutMark, exact(safe.substring(from, to)),
                to < safe.length() ? cutMark : literal("")));
        return true;
    }

    /** The lines of a diff that carry {@code mark}, as they are shown. */
    private static TreeSet<String> marked(List<LineDiff.Line> lines, char mark) {
        var marked = new TreeSet<String>();
        for (var change : lines) if (change.mark() == mark) marked.add(exact(change.text()).text());
        return marked;
    }

    /** How much of {@code text}'s start another line of {@code lines} has too: the most any of them shares. */
    private static int sharedStart(String text, TreeSet<String> lines) {
        // In sorted order, the line that shares the longest start is next to the text
        int shared = Math.max(sharedStart(text, lines.lower(text)), sharedStart(text, lines.higher(text)));
        boolean insidePair = shared > 0 && shared < text.length()
                && Character.isSurrogatePair(text.charAt(shared - 1), text.charAt(shared));
        return insidePair ? shared - 1 : shared;
    }

    private static int sharedStart(String a, String b) {
        if (b == null) return 0;
        int differs = Arrays.mismatch(a.toCharArray(), b.toCharArray());
        return differs < 0 ? a.length() : differs;
    }

    /** Where the part of {@code text} from {@code from} on that surely fits in {@code columns} ends. */
    private static int fitting(String text, int from, int columns) {
        int at = from;
        int used = 0;
        while (at < text.length()) {
            int codePoint = text.codePointAt(at);
            used += widest(codePoint);
            if (used > columns) break;
            at += Character.charCount(codePoint);
        }
        return at;
    }

    /**
     * The most columns a terminal draws a character in. Terminals differ on joined emoji and
     * zero-width characters, and a line counted too narrow would leave the terminal's edge with
     * neither the cut nor its warning, so every character counts, and as two from U+1100 on, where
     * the first wide ones are. A line of such text may be cut a little early.
     */
    private static int widest(int codePoint) {
        return codePoint < 0x1100 ? 1 : 2;
    }

    /** What the template reaches on the host after the change, the new reach in warning colour; whether it widens. */
    private static boolean showReach(EntryValidation checked) {
        var delta = checked.reachDelta();
        if (delta.after().isEmpty() && delta.removed().isEmpty()) return false;
        BuildOutput.step(delta.hasNewReach()
                ? styled(BuildOutput.YELLOW, literal("Host reach, more than before:"))
                : literal("Host reach:"));
        for (var reach : delta.added()) reachLine(literal("+ "), concat(literal("new: "), describe(reach)), true);
        for (var reach : delta.unchanged()) reachLine(literal("│ "), describe(reach), false);
        for (var reach : delta.removed()) reachLine(literal("- "), concat(literal("removed: "), describe(reach)), false);
        return delta.hasNewReach();
    }

    /**
     * One reach, broken at spaces to the frame, its first piece behind {@code mark} and the rest
     * under its text, so a wrapped reach never reads as a second one (#3483); a reach that is still
     * there keeps its bar on every piece. New reach in warning colour.
     */
    private static void reachLine(TerminalText mark, TerminalText text, boolean isNew) {
        var continued = mark.text().startsWith("│") ? mark : literal("  ");
        var first = true;
        for (var piece : Lines.wrap(text.text(), CONTENT_WIDTH)) {
            var shownPiece = concat(first ? mark : continued, exact(piece));
            first = false;
            BuildOutput.step(isNew ? styled(BuildOutput.YELLOW, shownPiece) : shownPiece);
        }
    }

    private static TerminalText describe(TemplateReach reach) {
        return format("%s: %s", exact(reach.field()), exact(reach.detail()));
    }

    private static void showFindings(EntryValidation checked) {
        for (var finding : checked.errors()) findingLines(format("Error: %s", exact(finding.message())));
        for (var finding : checked.warnings()) findingLines(exact(finding.message()));
        for (var missing : checked.missingCredentials()) {
            findingLines(format("It needs the %s account, which is not set up: '%s' sets it up.",
                    line(missing.credential()), line(missing.command())));
        }
    }

    /** A finding under its entry, broken at spaces to the frame: its first piece marked, the rest beneath it. */
    private static void findingLines(TerminalText text) {
        // One warning: its lines after the first sit under its text, past the mark
        BuildOutput.stepWarn(join("\n", Lines.wrap(text.text(), DETAIL_WIDTH).stream().map(TerminalText::exact).toList()));
    }

    // ── what to do with them ─────────────────────────────────────────────────

    /** Asks what to do with the round's files and does it; null to show the session again. */
    private Outcome act(String id, Round round) throws IOException {
        var answers = new ArrayList<String>(List.of("a", "s", "p", "e", "d"));
        BuildOutput.gap();
        prompts.say("a  Apply the files and build their templates");
        prompts.say("s  Save the files only, without building");
        prompts.say("p  Pick the files to apply");
        prompts.say("e  Edit a file in your editor");
        prompts.say("d  Discard the proposals");
        if (offerReturn) {
            prompts.say("r  Return to the workshop");
            answers.add("r");
        }
        prompts.say("");
        while (true) {
            var answer = prompts.ask(Prompts.choiceEnterDoes("leave them staged"));
            if (answer == null || answer.isBlank()) {
                sayLeft(id);
                return Outcome.LEFT;
            }
            var key = answer.strip().toLowerCase(java.util.Locale.ROOT);
            switch (key) {
                case "a" -> { return apply(id, round.ordered(), round, round.validation(), true); }
                case "s" -> { return apply(id, round.ordered(), round, round.validation(), false); }
                case "p" -> { return pick(id, round); }
                case "e" -> {
                    if (editOne(id, round)) return null;
                    // The editor was interrupted: the review ends rather than going on interrupted
                    sayLeft(id);
                    return Outcome.LEFT;
                }
                case "d" -> { return discard(id, round); }
                case "r" -> {
                    if (offerReturn) return Outcome.RETURN;
                }
                default -> { }
            }
            prompts.say("Please answer " + String.join(", ", answers.subList(0, answers.size() - 1))
                    + " or " + answers.getLast() + ".");
        }
    }

    /**
     * Writes {@code chosen}, exactly as shown, under the lock every apply holds, with the host's
     * definitions read again under it; then builds when asked. The outcome, or null to show the
     * session again after a refusal.
     */
    private Outcome apply(String id, List<StagedEntry> chosen, Round round, OverlayValidationResult checked,
                          boolean thenBuild) throws IOException {
        var chosenIds = chosen.stream().map(StagedEntry::id).collect(java.util.stream.Collectors.toSet());
        var changes = checked.proxyChanges().stream().filter(c -> chosenIds.contains(c.entry().id())).toList();
        var confirmed = confirmProxy(changes);
        if (confirmed == null) return null;
        ApplyResult result;
        try {
            result = applyShown(id, chosen, confirmed);
        } catch (StagingApplier.PartialApplyException e) {
            BuildOutput.error(TerminalText.lines(messageOf(e)));
            return null;
        } catch (IOException | HostLock.HostLockException | IllegalArgumentException e) {
            // Before any write: the lock, the session or a file read for the checks (a failed write is a PartialApplyException)
            BuildOutput.error(literal("the files were not written:"), wrapped(List.of(TerminalText.lines(messageOf(e)))));
            return null;
        }
        switch (result) {
            case ApplyResult.ValidationFailed failed -> {
                var details = new ArrayList<TerminalText>();
                failed.validation().allErrors().forEach(f -> details.add(exact(f.message())));
                details.add(literal("Every file is as it was. The session is shown again as it is now."));
                BuildOutput.error(literal("the proposals did not pass the check:"), wrapped(details));
                return null;
            }
            case ApplyResult.ProxyUnconfirmed unconfirmed -> {
                var details = new ArrayList<TerminalText>();
                unconfirmed.changes().forEach(c -> details.add(line(c.entry().name())));
                details.add(literal("Every file is as it was. The session is shown again as it is now."));
                BuildOutput.error(literal("a tool's proxy rules changed since you confirmed them:"), wrapped(details));
                return null;
            }
            case ApplyResult.Conflict conflict -> {
                var details = new ArrayList<TerminalText>();
                for (var c : conflict.conflicts()) details.add(format("%s: %s", line(c.entry().name()), line(c.reason())));
                details.add(literal("Every file is as it was. The session is shown again as it is now; ask the agent to stage a file again if its file changed."));
                BuildOutput.error(literal("a file or a proposal changed since it was shown:"), wrapped(details));
                return null;
            }
            case ApplyResult.Applied applied -> {
                reportApplied(applied, round);
                offerAccounts(applied, checked);
                recordApplied(applied);
                if (!thenBuild) return Outcome.SAVED;
                var names = builtAfter(applied);
                if (names.isEmpty()) return Outcome.APPLIED;
                var shadowed = shadowedHere(names);
                if (!shadowed.isEmpty()) {
                    // isx build reads the working directory's .incus-spawn/ too, whose definition of the
                    // name would be built in place of the file the person approved
                    warnWrapped(format("The files are written, but they were not built: the project in this directory has its own %s, which a build here would use in place of what you approved.",
                                    line(String.join(", ", shadowed))),
                            format("Run 'isx build %s' from another directory to build the files you approved.",
                                    line(String.join(" ", nextSteps.withStaleParents(names, liveDefs(config()))))));
                    return Outcome.BUILD_FAILED;
                }
                var built = new LinkedHashSet<String>();
                var succeeded = build(names, built);
                var defs = liveDefs(config());
                nextSteps.built(built, defs);
                if (succeeded) return Outcome.APPLIED;
                var left = nextSteps.stillToBuild(names, defs);
                // Every template was built and what failed after them has been reported: nothing to build again
                if (left.isEmpty()) return Outcome.BUILD_FAILED;
                // The command is on a line of its own: with the parents between, it can be long
                BuildOutput.note("The files are written. This builds them again:");
                BuildOutput.step(format("isx build %s", line(String.join(" ", left))));
                return Outcome.BUILD_FAILED;
            }
        }
    }

    /**
     * Writes {@code chosen}, exactly as shown, under the lock every apply holds, with the host's
     * definitions read again under it. {@code confirmedProxy} names the proxy changes the person
     * confirmed on their own ({@link OverlayValidator.ProxyChange#key()}); any other refuses the apply.
     */
    ApplyResult applyShown(String id, List<StagedEntry> chosen, Set<String> confirmedProxy) throws IOException {
        return StagingApplier.applyReviewed(store, id, chosen, () -> {
            var config = config();
            return new StagingApplier.HostView(policy(config), liveDefs(config), config, tools(config), cdiTools());
        }, confirmedProxy);
    }

    /**
     * Shows each of {@code changes}, the domains the proxy adds credentials to and the accounts they
     * come from, and asks about each apart from the rest, where Enter declines. The keys of the
     * confirmed ones; null when one was declined, so nothing is written.
     */
    private Set<String> confirmProxy(List<OverlayValidator.ProxyChange> changes) {
        if (changes.isEmpty()) return Set.of();
        var keys = new LinkedHashSet<String>();
        for (var change : changes) {
            showProxyChange(change);
            var tools = String.join(", ", change.tools());
            if (!BaseCommand.askYesNo(prompts, format("Let the host's proxy add these credentials for %s?", exact(tools)), false)) {
                warnWrapped(format("Nothing was written: the proxy rules of %s were not confirmed.", exact(tools)),
                        change.after().isEmpty() ? literal("Pick the other files with p.")
                                : literal("Pick the other files with p, or ask the agent to leave out its 'proxy:' section."));
                return null;
            }
            keys.add(change.key());
        }
        return keys;
    }

    /**
     * What one proxy change tells the host's proxy: its domains, the accounts, what it borrows, what
     * it covered before, and the other tools' rules it may put into effect.
     */
    private static void showProxyChange(OverlayValidator.ProxyChange change) {
        var after = change.after();
        try (var group = BuildOutput.group(styled(BuildOutput.YELLOW, literal("Proxy credentials")), exact(change.entry().name()))) {
            if (!after.isEmpty()) {
                stepWrapped(format("The host's proxy will add credentials to requests for: %s", exact(listed(after.shownDomains(), "no domain"))));
                stepWrapped(format("They come from your accounts of: %s", exact(listed(after.namespaces(), "no account"))));
                if (!after.borrowed().isEmpty()) {
                    findingLines(format("It reads credentials another tool owns: %s", exact(String.join(", ", after.borrowed()))));
                }
            }
            if (!change.before().isEmpty()) {
                stepWrapped(format(after.isEmpty() ? "This change removes its rules, which covered requests for %s."
                        : "Before this change, requests for %s got them.", exact(listed(change.before().shownDomains(), "no domain"))));
            }
            change.broughtForward().forEach((tool, proxy) -> {
                stepWrapped(format("The rules of the tool %s may then take effect: requests for %s get credentials from your accounts of %s.",
                        exact(tool), exact(listed(proxy.shownDomains(), "no domain")), exact(listed(proxy.namespaces(), "no account"))));
                if (!proxy.borrowed().isEmpty()) {
                    findingLines(format("%s reads credentials another tool owns: %s", exact(tool), exact(String.join(", ", proxy.borrowed()))));
                }
            });
        }
    }

    private static String listed(List<String> items, String empty) {
        return items.isEmpty() ? empty : String.join(", ", items);
    }

    /**
     * For each tool just written whose proxy needs an account no namespace holds yet, offers to set
     * one up, where Enter declines: one question per step, since a tool's own step sets up every
     * namespace it alone reads. The proxy reads the new tool files by itself.
     */
    private void offerAccounts(ApplyResult.Applied applied, OverlayValidationResult checked) {
        var steps = new LinkedHashMap<CredentialCheck.Missing, Set<String>>();
        for (var change : applied.changes()) {
            if (change.entry().kind() != DefinitionKind.TOOL || change.operation() == Operation.DELETE) continue;
            checked.forEntry(change.entry().id()).ifPresent(v -> v.missingCredentials().forEach(m -> {
                var step = steps.keySet().stream().filter(s -> s.command().equals(m.command())).findFirst().orElse(m);
                steps.computeIfAbsent(step, s -> new LinkedHashSet<>()).add(m.namespace());
            }));
        }
        steps.forEach(this::offerAccount);
    }

    /**
     * Offers the step {@code missing} names, which sets up an account in each of {@code needed}, for
     * those an earlier step of this review neither asked about in vain nor set up.
     */
    private void offerAccount(CredentialCheck.Missing missing, Set<String> needed) {
        var name = CredentialCheck.accountAddName(missing);
        if (prompts == null || name == null) {
            // Nothing is asked, so the build may still ask
            BuildOutput.note(format("'%s' sets up its account.", line(missing.command())));
            return;
        }
        var namespaces = withoutAccount(needed, name);
        var keys = missingKeys(namespaces, name);
        namespaces.removeAll(accountsAsked);
        if (namespaces.isEmpty()) {
            // Asked about for another tool; a key that question did not cover is still named
            if (!keysAsked.containsAll(keys)) {
                BuildOutput.note(format("'%s' sets up the account %s needs.", line(missing.command()), line(name)));
            }
            return;
        }
        keysAsked.addAll(keys);
        var named = OutputFormat.andList(namespaces.stream().map(ns -> "'" + ns + "'").toList());
        if (!BaseCommand.askYesNo(prompts, "Set up an account for " + named + " now?", false)) {
            BuildOutput.note(format("'%s' sets up its account.", line(missing.command())));
        } else {
            try {
                addAccount(name);
            } catch (Exception e) {
                BuildOutput.warn(format("The account was not set up: %s", TerminalText.lines(messageOf(e))));
            }
        }
        // A namespace that got its account can lack only a key this question did not cover, which the build asks for
        accountsAsked.addAll(withoutAccount(namespaces, name));
    }

    /**
     * Those of {@code namespaces} that hold no account, nor every key {@code step}'s tool reads there:
     * keys in a namespace no tool declares are no account of it, since nothing says what one looks like.
     */
    private Set<String> withoutAccount(Set<String> namespaces, String step) {
        var config = config();
        var without = new LinkedHashSet<String>();
        for (var ns : namespaces) {
            if (!AccountResolver.accountNames(config, ns).isEmpty()) continue;
            var keys = keysOf(step, Set.of(ns));
            if (keys.isEmpty() || keys.stream().anyMatch(key -> isMissing(config, key))) without.add(ns);
        }
        return without;
    }

    /** The {@code config.yaml} paths of the secrets {@code step}'s tool reads in {@code namespaces} that hold no value. */
    private Set<String> missingKeys(Set<String> namespaces, String step) {
        var config = config();
        var keys = keysOf(step, namespaces);
        keys.removeIf(key -> !isMissing(config, key));
        return keys;
    }

    private static boolean isMissing(SpawnConfig config, String key) {
        return AccountResolver.navigate(config.tree(), key).isBlank();
    }

    /** The {@code config.yaml} paths of the secrets {@code step}'s tool reads in {@code namespaces}. */
    private Set<String> keysOf(String step, Set<String> namespaces) {
        var allTools = tools(config()).allToolSetups();
        var tool = allTools.get(CredentialCheck.credentialTool(step, allTools));
        var keys = new LinkedHashSet<String>();
        if (tool == null || tool.proxy() == null) return keys;
        var proxy = tool.proxy();
        for (var entry : proxy.getConfiguration().values()) {
            if (entry.isSecret() && namespaces.contains(proxy.namespaceOf(entry))) keys.add(proxy.fullConfigPath(entry));
        }
        return keys;
    }

    /** A name for a first instance of {@code template}: its name without the {@code tpl-} prefix, then {@code -1}. */
    static String branchName(String template) {
        var base = template.startsWith("tpl-") && template.length() > 4 ? template.substring(4) : template;
        return base + "-1";
    }

    /**
     * Says how to use what was written, when anything was (#3487): the build a template still needs,
     * the branch that tries it, and each tool that no template lists and no tool requires, which a
     * build installs only once a template lists it. The host's definitions are read as they are now,
     * so a tool a later apply put in a template is not named.
     */
    void sayNextSteps() {
        var unlisted = unlisted(nextSteps.tools());
        if (!nextSteps.hasTemplates() && unlisted.isEmpty()) return;
        BuildOutput.gap();
        for (var name : nextSteps.readyTemplates()) {
            BuildOutput.step(format("Try it: %s", branchCommand(name)));
            if (holdsAgent(name)) {
                stepWrapped(literal("If your project does not work there, an agent can look into it in a fresh instance of the template:"));
                BuildOutput.step(format("isx workshop %s --from %s", line(name), line(name)));
            }
        }
        var unbuilt = nextSteps.unbuiltTemplates();
        if (!unbuilt.isEmpty()) {
            var toBuild = nextSteps.toBuild(liveDefs(config()));
            var shadowed = shadowedHere(toBuild);
            if (!shadowed.isEmpty()) {
                // A build here would read the project's definition in place of the file the person approved
                stepWrapped(format("The project in this directory has its own %s, so run this build from another directory.",
                        line(String.join(", ", shadowed))));
            }
            BuildOutput.step(format("%s: isx build %s", literal(toBuild.size() == 1 ? "Build it" : "Build them"),
                    line(String.join(" ", toBuild))));
            for (var name : unbuilt) {
                BuildOutput.step(format("Then try it: %s", branchCommand(name)));
            }
        }
        sayUnlisted(unlisted);
    }

    private static void sayUnlisted(List<String> tools) {
        for (var name : tools) {
            stepWrapped(format("Templates do not list %s yet, so builds do not install it: add it under 'tools:' with 'isx templates edit <template>'.",
                    line(name)));
        }
    }

    private static TerminalText branchCommand(String template) {
        return format("isx branch %s --from %s", line(branchName(template)), line(template));
    }

    private void recordApplied(ApplyResult.Applied applied) {
        var config = config();
        var setups = tools(config).allToolSetups();
        nextSteps.applied(applied, liveDefs(config), tool -> withRequires(tool, setups::get));
    }

    /** Those of {@code written} that no template lists and no tool requires. */
    private List<String> unlisted(List<String> written) {
        if (written.isEmpty()) return List.of();
        var config = config();
        var used = new HashSet<String>();
        for (var def : liveDefs(config).values()) {
            if (def.getTools() == null) continue;
            for (var ref : def.getTools()) if (ref != null && ref.getName() != null) used.add(ref.getName());
        }
        for (var tool : tools(config).allToolSetups().values()) used.addAll(tool.requires());
        return written.stream().filter(name -> !used.contains(name)).toList();
    }

    /** Whether {@code template}, as the host defines it now, installs an agent the workshop runs. */
    private boolean holdsAgent(String template) {
        var config = config();
        var requires = new java.util.HashMap<String, List<String>>();
        tools(config).allToolSetups().forEach((name, tool) -> requires.put(name, tool.requires()));
        for (var tool : cdiTools()) requires.putIfAbsent(tool.name(), tool.requires());
        return WorkshopAgent.of(WorkshopLaunch.chainTools(liveDefs(config), requires, template), config.getPreferredAgent()) != null;
    }

    /** The templates an apply wrote, which a build after it builds. */
    static List<String> builtAfter(ApplyResult.Applied applied) {
        var names = new ArrayList<String>();
        for (var change : applied.changes()) {
            if (change.operation() != Operation.DELETE && change.entry().kind() == DefinitionKind.TEMPLATE) {
                names.add(change.entry().name());
            }
        }
        return names;
    }

    private static void reportApplied(ApplyResult.Applied applied, Round round) {
        var checkouts = new LinkedHashSet<Path>();
        for (var change : applied.changes()) {
            if (change.operation() == Operation.DELETE) {
                BuildOutput.ok(format("Deleted %s", line(change.entry().name())));
            } else {
                BuildOutput.ok(format("Wrote %s", line(change.entry().name())));
            }
            var destination = round.destinations().get(change.entry().id());
            if (destination != null && destination.layer() == DestinationPolicy.Layer.SEARCH_PATH) {
                var root = gitRoot(change.targetPath().getParent());
                if (root != null) checkouts.add(root);
            }
        }
        if (applied.warning() != null) BuildOutput.warn(TerminalText.lines(applied.warning()));
        for (var root : checkouts) {
            for (var piece : Lines.wrap(format("The changes in %s are ready for 'git diff' and 'git commit'.", shown(root)).text())) {
                BuildOutput.step(line(piece));
            }
        }
    }

    /** The Git checkout holding {@code dir}, or null. */
    static Path gitRoot(Path dir) {
        for (var at = dir == null ? null : dir.toAbsolutePath().normalize(); at != null; at = at.getParent()) {
            if (Files.exists(at.resolve(".git"))) return at;
        }
        return null;
    }

    /** Applies the files a person picks, checked as a set of their own first. */
    private Outcome pick(String id, Round round) throws IOException {
        var options = round.ordered().stream().map(e -> concat(operationLabel(e.operation()), literal(" "),
                exact(e.name()), literal("\n"), shown(e.targetPath()))).toList();
        var answer = prompts.chooseSeveralShown("Which files should be applied?", options, "go back");
        var picked = several(answer, options.size());
        if (picked.isEmpty()) return null;
        var subset = picked.stream().map(i -> round.ordered().get(i)).toList();
        // Said back, since a number past the list or a word is not taken
        for (var piece : Lines.wrap(format("Picked: %s", exact(String.join(", ",
                subset.stream().map(StagedEntry::name).toList()))).text())) {
            BuildOutput.step(exact(piece));
        }
        var config = config();
        var live = liveDefs(config);
        subset = withWhatTheyNeed(round.ordered(), subset, live, tools(config));
        if (subset == null) return null;
        var check = OverlayValidator.validate(subset, live, config, tools(config), cdiTools());
        if (check.hasErrors()) {
            BuildOutput.error(literal("these files cannot be applied without the others:"),
                    wrapped(check.allErrors().stream().map(f -> exact(f.message())).toList()));
            return null;
        }
        for (var entry : check.entries()) {
            for (var reach : entry.reachDelta().added()) {
                warnWrapped(format("%s reaches more of the host: %s", exact(entry.entry().name()), describe(reach)));
            }
        }
        var subsetCheck = check;
        BuildOutput.gap();
        prompts.say("a  Apply them and build their templates");
        prompts.say("s  Save them only, without building");
        prompts.say("");
        while (true) {
            var choice = prompts.ask(Prompts.choiceEnterDoes("go back"));
            if (choice == null || choice.isBlank()) return null;
            switch (choice.strip().toLowerCase(java.util.Locale.ROOT)) {
                case "a" -> { return apply(id, subset, round, subsetCheck, true); }
                case "s" -> { return apply(id, subset, round, subsetCheck, false); }
                default -> prompts.say("Please answer a or s.");
            }
        }
    }

    /**
     * {@code subset} with each file of the session it needs that the person agreed to pick too,
     * asked one at a time, where Enter agrees, in the session's order; null when they declined
     * one, since the subset would leave a template {@code isx build} refuses (#3479).
     */
    private List<StagedEntry> withWhatTheyNeed(List<StagedEntry> session, List<StagedEntry> subset,
                                               Map<String, ImageDef> live, ToolDefLoader tools) {
        var chosen = new LinkedHashSet<>(subset);
        while (true) {
            var needed = StagingApplier.leftOut(session, chosen, live, config(), tools, cdiTools());
            if (needed.isEmpty()) break;
            var first = needed.getFirst();
            stepWrapped(exact(first.message() + "."));
            if (!BaseCommand.askYesNo(prompts, format("Pick %s too?", exact(first.needed().name())), true)) {
                warnWrapped(format("Nothing was written: %s needs %s.", exact(first.picked().name()), exact(first.needed().name())),
                        literal("Pick both, or ask the agent to change the file."));
                return null;
            }
            chosen.add(first.needed());
            stepWrapped(format("Picked %s too", exact(first.needed().name())));
        }
        return session.stream().filter(chosen::contains).toList();
    }

    /**
     * Opens one new or changed file in the person's editor and stages what they saved; false when
     * the editor was interrupted, which ends the review.
     */
    private boolean editOne(String id, Round round) throws IOException {
        var editable = round.ordered().stream().filter(e -> e.operation() != Operation.DELETE).toList();
        if (editable.isEmpty()) {
            BuildOutput.step("Every proposal deletes a file, so there is no file to edit.");
            return true;
        }
        StagedEntry entry;
        if (editable.size() == 1) {
            entry = editable.getFirst();
        } else {
            var options = editable.stream().map(e -> concat(operationLabel(e.operation()), literal(" "), exact(e.name()))).toList();
            var answer = askNumber("Which file should open in your editor?", options, "go back");
            if (answer <= 0) return true;
            entry = editable.get(answer - 1);
        }
        var file = store.sessionDir(id).resolve("edit-" + fileStem(entry) + ".yaml");
        try {
            HostFile.at(file).remadeWhenLost().notFollowingLinks().ownerOnly().replace(entry.candidateYaml());
            int code;
            try {
                code = edit(file);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                BuildOutput.warn(literal("The editor was stopped, so the proposal is unchanged."));
                return false;
            } catch (IOException e) {
                // This isx cannot see an EDITOR set after it started: another one needs a new review
                var editor = editorCommand();
                warnWrapped(literal("The editor did not start, so the proposal is unchanged."),
                        TemplatesCommand.editorNotStarted(editor, e),
                        literal((TemplatesCommand.editorInstalled(editor) ? "Press Enter" : "Install it and press e again, or press Enter")
                                + " to leave the proposals staged and review them with another editor:"),
                        format("EDITOR=<editor> isx workshop review %s", line(StagingStore.shortId(id))));
                return true;
            }
            if (code != 0) {
                BuildOutput.warn(format("The editor exited with code %s, so the proposal is unchanged.", number(code)));
                return true;
            }
            var edited = HostFile.readStringIfPresent(file).orElse(null);
            if (edited == null || edited.equals(entry.candidateYaml())) {
                BuildOutput.step(format("The proposal for %s is unchanged.", line(entry.name())));
                return true;
            }
            try {
                store.updateCandidateYaml(id, entry, edited);
            } catch (IOException | RuntimeException e) {
                // Refused, or the session could not be locked, read or written: the text is kept either way
                BuildOutput.error(literal("your edit was not saved:"), wrapped(List.of(line(messageOf(e)))));
                keepEdit(id, entry, edited);
                return true;
            }
            BuildOutput.ok(format("Saved your edit of %s; it is checked again below", line(entry.name())));
            return true;
        } finally {
            HostFile.delete(file).madeHere().ifPresent();
        }
    }

    /**
     * What the person typed, which the session refused, kept beside the staging directory rather
     * than in the session's, which ends with the session, so nothing they wrote is lost.
     */
    private void keepEdit(String id, StagedEntry entry, String edited) {
        var kept = store.stagingRoot().toAbsolutePath().getParent().resolve("workshop-edits")
                .resolve(id + "-" + fileStem(entry) + ".yaml");
        try {
            Files.createDirectories(kept.getParent());
            HostFile.at(kept).remadeWhenLost().notFollowingLinks().ownerOnly().replace(edited);
        } catch (IOException | RuntimeException e) {
            BuildOutput.warn(format("Your text could not be kept: %s", TerminalText.lines(messageOf(e))));
            return;
        }
        stepWrapped(format("Your text is kept in %s, to copy from in a new edit.", shown(kept)));
    }

    /** A file name for {@code entry}'s text: its name, a tool's after {@code tool-}, apart from a template of that name. */
    private static String fileStem(StagedEntry entry) {
        return entry.kind() == DefinitionKind.TOOL ? "tool-" + entry.name() : entry.name();
    }

    private Outcome discard(String id, Round round) throws IOException {
        var count = round.ordered().size();
        var question = count == 1 ? "Discard this proposal?" : "Discard these " + count + " proposals?";
        if (!BaseCommand.askYesNo(prompts, question, false)) return null;
        var left = store.unstageAll(id, round.ordered());
        BuildOutput.ok("Discarded the proposals");
        var shownIds = round.ordered().stream().map(StagedEntry::id).collect(java.util.stream.Collectors.toSet());
        var restaged = left.stagedEntries().stream().filter(e -> shownIds.contains(e.id())).map(StagedEntry::name).toList();
        if (!restaged.isEmpty()) {
            warnWrapped(format("The agent staged these again after they were shown, so they stay: %s",
                    line(String.join(", ", restaged))));
        }
        return Outcome.DISCARDED;
    }

    // ── answers ──────────────────────────────────────────────────────────────

    /** {@link Prompts#chooseShown}, asked again until a number in range: 0 for Enter or end of input. */
    private int askNumber(String question, List<TerminalText> options, String enterDoes) {
        while (true) {
            var answer = prompts.chooseShown(question, options, null, enterDoes);
            if (answer == null || answer.isBlank()) return 0;
            var picked = parseNumber(answer, options.size());
            if (picked > 0) return picked;
            prompts.say("Please answer a number from 1 to " + options.size() + ".");
        }
    }

    /** {@code answer} as a number from 1 to {@code max}, else -1. */
    static int parseNumber(String answer, int max) {
        try {
            var n = Integer.parseInt(answer.strip());
            return n >= 1 && n <= max ? n : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** The indexes, from 0, that {@code 1,3} or {@code all} names, in the options' order; empty for Enter. */
    static List<Integer> several(String answer, int max) {
        if (answer == null || answer.isBlank()) return List.of();
        var picked = new java.util.TreeSet<Integer>();
        if (answer.strip().equalsIgnoreCase("all")) {
            for (int i = 0; i < max; i++) picked.add(i);
        } else {
            for (var part : answer.split(",")) {
                var n = parseNumber(part, max);
                if (n > 0) picked.add(n - 1);
            }
        }
        return List.copyOf(picked);
    }
}
