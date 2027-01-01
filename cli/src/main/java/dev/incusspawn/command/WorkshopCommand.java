package dev.incusspawn.command;

import dev.incusspawn.RuntimeServices;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.OutputSchema;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.workshop.StagingStore;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.quarkus.runtime.annotations.RegisterForReflection;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.completer.CompleterInvocation;
import org.aesh.command.option.Argument;
import org.aesh.command.option.Option;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.literal;

/**
 * {@code isx workshop}: a coding agent in a disposable instance writes templates with the person,
 * and the host reviews what it proposed (#3334): the launcher ({@link WorkshopLaunch}, #3339) and
 * {@code isx workshop review} ({@link WorkshopReview}, #3336).
 *
 * <p>Its fields are registered for reflection: aesh routes {@code isx workshop <template>} to this
 * command rather than to a subcommand only when it finds the {@code @Argument} field by reflection
 * ({@code LazyRouteResolver.hasArguments}), which a native image answers only for registered fields.
 */
@RegisterForReflection(fields = true)
@CommandDefinition(
        name = "workshop",
        description = "Write or improve a template with your coding agent, in a disposable instance, and review what it proposes",
        generateHelp = true,
        groupCommands = {WorkshopCommand.Review.class, WorkshopCommand.ListSub.class}
)
public class WorkshopCommand extends BaseCommand {

    @Argument(description = "The template to create or improve; without it, the agent asks what you need")
    String target;

    @Option(name = "repo", description = "A repository the agent clones in the instance and writes the template for,"
            + " as an HTTPS, SSH or git:// URL; without it, isx offers the Git checkout of the current directory")
    String repo;

    @Option(name = "from", completer = Completers.Template.class,
            description = "The built template the instance is made from, which must include a coding agent (default: tpl-agent)")
    String from;

    @Option(name = "read", description = "What the agent may read of your own templates and tools: builtin (does not show them),"
            + " metadata (names, parents, descriptions and tools) or full (whole files, credentials replaced); asked when not given")
    String read;

    @Option(name = "verify-builds", hasValue = false, description = "Run the workshop in a VM with an isx of its own,"
            + " so the agent builds and tries a template before proposing it. Needs a template of 'type: vm' with the 'nested-isx' tool,"
            + " on a Linux host with KVM")
    boolean verifyBuilds;

    @Option(name = "resume", completer = SessionName.class, description = "Go back to the agent of a workshop you kept,"
            + " or whose terminal closed, by its instance's name or its session, instead of starting a new one")
    String resume;

    @Option(name = "with-failure-report", hasValue = false, description = "Give the agent the report of the template's last failed build,"
            + " so it can fix the template; isx asks first, and can show you the report")
    boolean withFailureReport;

    @Override
    protected CommandResult doExecute() throws Exception {
        if (resume != null) {
            if (target != null || repo != null || from != null || read != null || verifyBuilds || withFailureReport) {
                BuildOutput.error(literal("--resume goes back to a workshop as it is, so it takes no template and no other option."));
                return CommandResult.valueOf(1);
            }
            return CommandResult.valueOf(new WorkshopLaunch(new StagingStore(), Prompts.terminal()).resume(resume));
        }
        return CommandResult.valueOf(new WorkshopLaunch(new StagingStore(), Prompts.terminal())
                .run(new WorkshopLaunch.Options(target, repo, from, read, verifyBuilds, withFailureReport)));
    }

    /**
     * The workshop for {@code target}, as {@code isx workshop <target>} runs it, for the TUI's
     * workshop key: it needs the terminal the TUI lends it, and returns the command's exit code.
     */
    public static int launch(String target) throws IOException {
        return new WorkshopLaunch(new StagingStore(), Prompts.terminal()).run(new WorkshopLaunch.Options(target, null, null, null));
    }

    /** A workshop session by its instance's name: one directory listing, no Incus request. */
    public static class SessionName extends Completers.Names {
        @Override
        Collection<String> names(CompleterInvocation invocation) {
            try {
                return new StagingStore().listSessions().stream()
                        .map(id -> StagingStore.INSTANCE_PREFIX + StagingStore.shortId(id)).toList();
            } catch (IOException e) {
                return List.of();
            }
        }
    }

    @CommandDefinition(
            name = "list",
            description = "List the workshop sessions on this host: each one's instance, whether its agent is open in a terminal, and what waits for review",
            generateHelp = true
    )
    public static class ListSub extends BaseCommand {

        @Option(name = "format", completer = Completers.Format.class, description = "Output format: table (default), plain or json")
        String format;

        @Option(name = "fields", completer = Fields.class, description = Completers.Fields.HELP)
        String fields;

        /** What {@code --fields} completes. */
        public static class Fields extends Completers.Fields {
            @Override
            OutputSchema<?> schema() {
                return WorkshopSessions.SCHEMA;
            }
        }

        /** Incus's instances, or null once the warning is said: the sessions are on the host, so they are still listed. */
        JqValue listing() {
            try {
                return RuntimeServices.incus().listJsonConfig();
            } catch (RuntimeException e) {
                BuildOutput.warnAside(format("Incus did not say which workshop instances exist: %s", TerminalText.lines(failure(e))));
                return null;
            }
        }

        @Override
        protected CommandResult doExecute() throws Exception {
            var outputFormat = OutputFormat.parse(format);
            var selection = WorkshopSessions.SCHEMA.select(outputFormat, fields);
            var store = new StagingStore();
            // Without a session, or a field Incus decides, there is nothing to ask Incus
            var none = store.listSessions().isEmpty();
            var asksIncus = selection.includes("instance", "state", "instance_status");
            var sessions = none ? List.<WorkshopSessions.Session>of()
                    : WorkshopSessions.list(store, asksIncus ? listing() : null);
            if (outputFormat != OutputFormat.TABLE) {
                selection.print(BuildOutput.results(), sessions);
            } else if (none) {
                BuildOutput.step("There are no workshop sessions. 'isx workshop' starts one.");
            } else if (!sessions.isEmpty()) { // when none could be read, the warnings are the answer
                selection.print(BuildOutput.results(), sessions);
                // The advice follows from how each session stands, which is unknown when Incus was not asked
                if (asksIncus) WorkshopSessions.sayNext(sessions);
            }
            return CommandResult.SUCCESS;
        }
    }

    @CommandDefinition(
            name = "review",
            description = "Show what a workshop session proposed, with its diffs and what it reaches on the host, then apply, build or discard it",
            generateHelp = true
    )
    public static class Review extends BaseCommand {

        @Argument(completer = SessionName.class, description = "The session to review, by its id, the start of it or its instance's name;"
                + " without it, the one waiting for review")
        String session;

        @Option(name = "discard", hasValue = false, description = "End the session instead: remove its proposals"
                + " and read requests, and destroy its workshop instance; asks first")
        boolean discard;

        @Option(name = "skip-confirmation", hasValue = false, description = "With --discard: do not ask first")
        boolean skipConfirmation;

        @Override
        protected CommandResult doExecute() throws Exception {
            if (discard) {
                return CommandResult.valueOf(WorkshopDiscard.discard(new StagingStore(), RuntimeServices.incus(), session,
                        question -> confirmDestructive(question, skipConfirmation, "--skip-confirmation")));
            }
            if (skipConfirmation) {
                BuildOutput.error(literal("--skip-confirmation goes with --discard."));
                return CommandResult.valueOf(1);
            }
            return CommandResult.valueOf(run(new StagingStore(), Prompts.terminal()));
        }

        /** 1 when the review could not start or a build it ran failed, else 0. */
        static int exitCode(WorkshopReview.Outcome outcome) {
            return outcome == WorkshopReview.Outcome.FAILED || outcome == WorkshopReview.Outcome.BUILD_FAILED ? 1 : 0;
        }

        // ── seams a test replaces ────────────────────────────────────────────

        /** Incus's instances, or null when it does not answer: a review needs none of them. */
        JqValue listing() {
            try {
                return RuntimeServices.incus().listJsonConfig();
            } catch (RuntimeException e) {
                return null;
            }
        }

        /** The review of {@code id}, offering the return to its agent when {@code offerReturn}. */
        WorkshopReview.Outcome review(StagingStore store, Prompts prompts, String id, boolean offerReturn) throws IOException {
            return new WorkshopReview(store, prompts, offerReturn).review(id);
        }

        int resume(StagingStore store, Prompts prompts, String id) throws IOException {
            return new WorkshopLaunch(store, prompts).resume(id);
        }

        // ── the flow ─────────────────────────────────────────────────────────

        /**
         * The review of {@link #session}, or of the one waiting, saying first how its workshop
         * stands, and going back to the agent of a kept one when the person asks (#3478).
         */
        int run(StagingStore store, Prompts prompts) throws IOException {
            String id = null;
            if (session != null) {
                id = WorkshopSessions.resolve(store, session, "isx workshop review", this::listing);
                if (id == null) return 1;
            }
            var all = store.listSessions().isEmpty() ? List.<WorkshopSessions.Session>of()
                    : WorkshopSessions.list(store, listing());
            WorkshopSessions.Session chosen;
            if (id != null) {
                var named = id;
                chosen = all.stream().filter(s -> s.id().equals(named)).findFirst().orElse(null);
                // It could not be read, which the listing has said
                if (chosen == null) return 1;
            } else {
                var waiting = all.stream().filter(s -> s.manifest().hasPendingWork()).toList();
                if (waiting.isEmpty()) {
                    BuildOutput.step("Nothing is waiting for review in any workshop session.");
                    if (!all.isEmpty()) {
                        WorkshopSessions.printTable(BuildOutput.results(), all);
                        WorkshopSessions.sayNext(all);
                    }
                    return 0;
                }
                chosen = waiting.size() == 1 ? waiting.getFirst() : choose(waiting, prompts);
                // Without a terminal nothing was asked: the error named the sessions to choose from
                if (chosen == null) return prompts == null ? 1 : 0;
            }
            var kept = chosen.state() == WorkshopSessions.State.KEPT;
            sayStanding(chosen);
            if (!chosen.manifest().hasPendingWork()) {
                BuildOutput.step(format("Nothing is waiting for review in workshop session %s.", line(StagingStore.shortId(chosen.id()))));
                return kept ? askReturn(store, prompts, chosen.id()) : 0;
            }
            var outcome = review(store, prompts, chosen.id(), kept);
            if (outcome == WorkshopReview.Outcome.RETURN) return resume(store, prompts, chosen.id());
            // Read requests answered and nothing else waiting: the answers are for its agent
            if (kept && outcome == WorkshopReview.Outcome.LEFT && chosen.manifest().stagedEntries().isEmpty()
                    && store.load(chosen.id()).filter(left -> !left.hasPendingWork()).isPresent()) {
                return askReturn(store, prompts, chosen.id());
            }
            return exitCode(outcome);
        }

        /** Asks whether to go back to the agent of the kept session {@code id}, and does; the exit code. */
        private int askReturn(StagingStore store, Prompts prompts, String id) throws IOException {
            return prompts != null && BaseCommand.askYesNo(prompts, "Return to its agent?", true) ? resume(store, prompts, id) : 0;
        }

        /** How the workshop of {@code chosen} stands, when that is more than its agent being open elsewhere. */
        private static void sayStanding(WorkshopSessions.Session chosen) {
            switch (chosen.state()) {
                case KEPT -> {
                    BuildOutput.step(format("%s is kept, and its agent is not open in a terminal.", line(chosen.instance())));
                    BuildOutput.step(format("'isx workshop --resume %s' goes back to it.", line(chosen.instance())));
                }
                case GONE -> BuildOutput.step("Its instance is gone, and its agent with it.");
                case OPEN, UNKNOWN -> { }
            }
        }

        private static WorkshopSessions.Session choose(List<WorkshopSessions.Session> waiting, Prompts prompts) {
            if (prompts == null) {
                var details = new ArrayList<TerminalText>();
                details.add(literal("Name the one to review:"));
                waiting.forEach(s -> details.add(format("isx workshop review %s", line(StagingStore.shortId(s.id())))));
                BuildOutput.error(literal("several workshop sessions are waiting for review."), details.toArray(TerminalText[]::new));
                return null;
            }
            var options = waiting.stream().map(s -> format("%s: %s (%s)", line(StagingStore.shortId(s.id())),
                    line(s.holds()), line(s.state().label)).text()).toList();
            while (true) {
                var answer = prompts.choose("Which workshop session should be reviewed?", options, null, "leave them for later");
                if (answer == null || answer.isBlank()) return null;
                var picked = WorkshopReview.parseNumber(answer, options.size());
                if (picked > 0) return waiting.get(picked - 1);
                prompts.say("Please answer a number from 1 to " + options.size() + ".");
            }
        }
    }
}
