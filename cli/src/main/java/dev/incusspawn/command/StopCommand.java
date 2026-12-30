package dev.incusspawn.command;

import dev.incusspawn.RuntimeServices;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.InstanceStatus;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.HostIntegration;
import dev.incusspawn.lifecycle.InstanceDestroyer;
import dev.incusspawn.tui.InstanceLockManager;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.TerminalText;
import io.hyperfoil.tools.jjq.value.JqValue;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Argument;
import org.aesh.command.option.Option;

import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.function.Predicate;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;

/**
 * {@code isx stop <name>}: stop a running instance (#1720), for a script or an orchestrator
 * suspending a workspace. As the TUI and {@code isx mcp}'s {@code stop_instance} do it: under the
 * instance's lock and its {@link Metadata#OP_STOPPING} mark, so another isx process sees the stop
 * in flight, waiting for another isx process as {@code isx start} does. One already stopped is
 * success, so a repeated suspend is harmless. {@code --force} is for an instance too overloaded to
 * shut down (#3902); isx names it when a stop fails and never decides to force one itself.
 */
@CommandDefinition(
        name = "stop",
        description = "Stop a running instance",
        generateHelp = true
)
public class StopCommand extends BaseCommand {

    @Argument(completer = Completers.Instance.class, description = "Name of the instance to stop", required = true)
    String name;

    @Option(name = "force", hasValue = false,
            description = "Stop the instance at once, for one that is too overloaded to shut down: "
                    + "it keeps its disk, but unsaved work in its memory is lost, "
                    + "and in a VM also files saved moments earlier")
    boolean force;

    @Override
    protected CommandResult doExecute() throws Exception {
        return stop(RuntimeServices.incus(), RuntimeServices.lockManager());
    }

    /** How long a stop waits for another isx process holding the instance, as a start does. */
    Duration wait = InstanceStart.WAIT;

    /** Where the guest's last reading is kept before it stops, for the overview to show while it is stopped (#2752). */
    java.util.function.Supplier<KeptReads> kept = KeptReads::host;

    CommandResult stop(IncusClient incus, InstanceLockManager locks) throws InterruptedException {
        var shown = line(name);
        // Before a lock file is made for the name, as isx destroy checks
        if (!incus.exists(name)) {
            BuildOutput.error(format("no instance named '%s' found.", shown), TerminalText.literal("Run 'isx list' to see available instances."));
            return CommandResult.valueOf(1);
        }
        var box = InstanceName.of(name);
        try (var block = BuildOutput.header(format("Stopping %s", shown))) {
            try (var held = InstanceStart.lock(locks, box, Metadata.OP_STOPPING, BuildOutput.bound(), wait)) {
                boolean stopped;
                // The status as the marked read saw it: no request of its own
                var status = new java.util.concurrent.atomic.AtomicReference<String>("");
                var incarnation = new java.util.concurrent.atomic.AtomicReference<String>("");
                var lastUsed = new java.util.concurrent.atomic.AtomicReference<String>("");
                var shuttingDown = new java.util.concurrent.atomic.AtomicBoolean();
                Predicate<JqValue> wanted = instance -> {
                    status.set(instance.path("status").asText(""));
                    incarnation.set(instance.path("created_at").asText(""));
                    lastUsed.set(instance.path("last_used_at").asText(""));
                    return force ? !"Stopped".equals(status.get()) : InstanceStatus.isRunning(status.get());
                };
                // A tool that would start it again is told first, under the mark (#2041)
                Runnable before = () -> {
                    BuildOutput.stepStart(force ? "Stopping without a shutdown" : "Shutting down instance");
                    shuttingDown.set(true);
                    HostIntegration.stoppingAll(box, BuildOutput.bound());
                    // An overloaded guest would only spend the read's time limit
                    if (force) kept.get().beforeUnreadStop(name, incarnation.get());
                    else kept.get().beforeStop(incus, name, incarnation.get(), lastUsed.get());
                };
                Runnable failed = () -> HostIntegration.stopFailedAll(incus, box, BuildOutput.bound());
                try {
                    stopped = force ? InstanceDestroyer.forceStopIf(incus, name, wanted, before, failed)
                            : InstanceDestroyer.stopMarkedIf(incus, name, wanted, before, failed);
                } catch (RuntimeException e) {
                    if (shuttingDown.get()) BuildOutput.stepBreak();
                    var why = format("could not stop %s: %s", shown, lines(failure(e)));
                    // Named for a mark Incus refuses too, as it does after an earlier stop that timed out
                    if (force) BuildOutput.error(why);
                    else BuildOutput.error(why, forceAdvice(shown));
                    return CommandResult.valueOf(1);
                }
                if (!stopped && !"Stopped".equals(status.get())) {
                    // A frozen guest cannot shut down, and isx does not decide to force it
                    BuildOutput.error(format("%s is %s, not running, so it cannot shut down.",
                            shown, line(status.get().toLowerCase(java.util.Locale.ROOT))),
                            TerminalText.literal("Resume it first, then stop it."), forceAdvice(shown));
                    return CommandResult.valueOf(1);
                }
                if (!stopped) {
                    block.success(format("%s is already stopped", shown));
                    return CommandResult.SUCCESS;
                }
                BuildOutput.stepDone();
            } catch (InstancePrep.Refused e) {
                InstancePrep.reportRefusal(e.getMessage());
                return CommandResult.valueOf(1);
            } catch (UncheckedIOException e) {
                BuildOutput.error(format("could not lock %s: %s", shown, lines(failure(e.getCause()))));
                return CommandResult.valueOf(1);
            }
            block.success(format("Stopped %s", shown));
            return CommandResult.SUCCESS;
        }
    }

    private static TerminalText forceAdvice(TerminalText shown) {
        return format("'isx stop --force %s' stops it at once: it keeps its disk, but unsaved work in its memory is lost,"
                + " and in a VM also files saved moments earlier.", shown);
    }
}
