package dev.incusspawn.command;

import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.workshop.StagingStore;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Argument;

/**
 * {@code isx workshop}: what an AI agent in a workshop session proposed for the host's templates,
 * and the host's review of it (#3334). Hidden from help and completion until the launcher that
 * starts a session exists ({@code IncusSpawn.HIDDEN_COMMANDS}), since nothing else makes one.
 */
@CommandDefinition(
        name = "workshop",
        description = "Review the templates an AI agent proposed in a workshop session",
        generateHelp = true,
        groupCommands = {WorkshopCommand.Review.class}
)
public class WorkshopCommand extends BaseCommand {

    @Override
    protected CommandResult doExecute() {
        BuildOutput.results().println(commandInvocation.getHelpInfo());
        return CommandResult.SUCCESS;
    }

    @CommandDefinition(
            name = "review",
            description = "Show what a workshop session proposed, with its diffs and what it reaches on the host, then apply, build or discard it",
            generateHelp = true
    )
    public static class Review extends BaseCommand {

        @Argument(description = "The session to review; without it, the one waiting for review")
        String session;

        @Override
        protected CommandResult doExecute() throws Exception {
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
