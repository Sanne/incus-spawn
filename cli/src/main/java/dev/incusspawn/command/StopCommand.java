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
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Argument;

import java.io.UncheckedIOException;
import java.time.Duration;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;

/**
 * {@code isx stop <name>}: stop a running instance (#1720), for a script or an orchestrator
 * suspending a workspace. As the TUI and {@code isx mcp}'s {@code stop_instance} do it: under the
 * instance's lock and its {@link Metadata#OP_STOPPING} mark, so another isx process sees the stop
 * in flight, waiting for another isx process as {@code isx start} does. One already stopped is
 * success, so a repeated suspend is harmless.
 */
@CommandDefinition(
        name = "stop",
        description = "Stop a running instance",
        generateHelp = true
)
public class StopCommand extends BaseCommand {

    @Argument(completer = Completers.Instance.class, description = "Name of the instance to stop", required = true)
    String name;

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
                try {
                    stopped = InstanceDestroyer.stopMarkedIf(incus, name, instance -> {
                        status.set(instance.path("status").asText(""));
                        incarnation.set(instance.path("created_at").asText(""));
                        lastUsed.set(instance.path("last_used_at").asText(""));
                        return InstanceStatus.isRunning(status.get());
                        // A tool that would start it again is told first, under the mark (#2041)
                    }, () -> {
                        BuildOutput.stepStart("Shutting down instance");
                        shuttingDown.set(true);
                        HostIntegration.stoppingAll(box, BuildOutput.bound());
                        kept.get().beforeStop(incus, name, incarnation.get(), lastUsed.get());
                    },
                            () -> HostIntegration.stopFailedAll(incus, box, BuildOutput.bound()));
                } catch (RuntimeException e) {
                    if (shuttingDown.get()) BuildOutput.stepBreak();
                    BuildOutput.error(format("could not stop %s: %s", shown, lines(failure(e))));
                    return CommandResult.valueOf(1);
                }
                if (!stopped && !"Stopped".equals(status.get())) {
                    // A frozen guest cannot shut down, and isx does not decide to force it
                    BuildOutput.error(format("%s is %s, not running, so it cannot shut down.",
                            shown, line(status.get().toLowerCase(java.util.Locale.ROOT))),
                            TerminalText.literal("Resume it first, then stop it."));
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
}
