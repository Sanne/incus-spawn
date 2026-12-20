package dev.incusspawn.command;

import dev.incusspawn.RuntimeServices;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.workshop.StagingStore;
import io.quarkus.runtime.annotations.RegisterForReflection;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Argument;
import org.aesh.command.option.Option;

import java.io.IOException;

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
        groupCommands = {WorkshopCommand.Review.class}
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

    @Override
    protected CommandResult doExecute() throws Exception {
        return CommandResult.valueOf(new WorkshopLaunch(new StagingStore(), Prompts.terminal())
                .run(new WorkshopLaunch.Options(target, repo, from, read, verifyBuilds)));
    }

    /**
     * The workshop for {@code target}, as {@code isx workshop <target>} runs it, for the TUI's
     * workshop key: it needs the terminal the TUI lends it, and returns the command's exit code.
     */
    public static int launch(String target) throws IOException {
        return new WorkshopLaunch(new StagingStore(), Prompts.terminal()).run(new WorkshopLaunch.Options(target, null, null, null));
    }

    @CommandDefinition(
            name = "review",
            description = "Show what a workshop session proposed, with its diffs and what it reaches on the host, then apply, build or discard it",
            generateHelp = true
    )
    public static class Review extends BaseCommand {

        @Argument(description = "The session to review; without it, the one waiting for review")
        String session;

        @Option(name = "discard", hasValue = false, description = "End the session instead: remove everything it staged"
                + " and asked for, and destroy its workshop instance; asks first")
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
                BuildOutput.error(dev.incusspawn.util.TerminalText.literal("--skip-confirmation goes with --discard."));
                return CommandResult.valueOf(1);
            }
            var outcome = review(new StagingStore(), Prompts.terminal());
            return CommandResult.valueOf(exitCode(outcome));
        }

        /** 1 when the review could not start or a build it ran failed, else 0. */
        static int exitCode(WorkshopReview.Outcome outcome) {
            return outcome == WorkshopReview.Outcome.FAILED || outcome == WorkshopReview.Outcome.BUILD_FAILED ? 1 : 0;
        }

        /** The review of {@link #session} through {@code prompts}, null without a terminal; a test's seam. */
        WorkshopReview.Outcome review(StagingStore store, Prompts prompts) throws Exception {
            return new WorkshopReview(store, prompts, false).review(session);
        }
    }
}
