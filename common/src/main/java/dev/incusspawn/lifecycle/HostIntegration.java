package dev.incusspawn.lifecycle;

import dev.incusspawn.config.BuildSource;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.HostLock;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.util.List;

/**
 * What isx does on the host for an instance whose template installs a given tool (#1720): the host
 * half of a tool, such as registering the instance with the host's herdr or hc. The guest half is the
 * tool's own definition. This is the case of an orchestrator with no lifecycle hooks of its own,
 * which only knows a list of machines: isx tells it about the instances it should list.
 *
 * <p>Built-in Java only, never declared by a definition: a tool definition a cloned repository
 * ships must not make isx run commands on the host. And an instance whose build used a
 * project-local definition, or whose lineage is untrusted, gets none, since its tool of that name
 * may be the project's own ({@link #trusted}).
 */
public interface HostIntegration {

    /** The tool whose presence in the instance's build turns this on. */
    String tool();

    /**
     * Whether there is nothing to do for this instance any more: asked before the build is parsed,
     * so a start of an instance already done costs nothing but this answer.
     */
    boolean done(String name);

    /**
     * After the instance has started for use: its branch's start, or any later start that
     * prepares it ({@code isx shell}, {@code isx start}, the TUI, {@code isx mcp}). Called on
     * every such start, so it must cost nothing once done; {@code instance} is a read the caller
     * already holds. Never throws: what failed is a warning to {@code out}.
     */
    void started(IncusClient incus, InstanceName name, JqValue instance, Output out);

    /**
     * Before isx stops the instance ({@code isx stop}, the TUI, {@code isx mcp}), under its stop
     * mark: a tool that would start it again, such as herdr reconnecting, is told to leave it be.
     * Must cost nothing but a read of host state when there is nothing to do. Never throws.
     */
    default void stopping(InstanceName name, Output out) {
    }

    /** After a stop that {@link #stopping} preceded failed: undo it, the instance still runs. Never throws. */
    default void stopFailed(InstanceName name, Output out) {
    }

    /** How the tool is named in what isx prints, such as {@code Rex}. */
    String shownName();

    /**
     * How the instance details name what registered the instance: the {@link #tool}, unless two
     * integrations share one, as herdr's two programs do.
     */
    default String registeredAs() {
        return tool();
    }

    /**
     * After the instance was deleted, whatever its template: its config is gone. Never throws.
     * Returns whether it removed the instance from the tool, which the caller says once its own
     * live step has ended, as the first start said it added it; a warning goes to {@code out}.
     */
    default boolean destroyed(InstanceName name, Output out) {
        return removal(name, out) == Removal.REMOVED;
    }

    /** {@link #destroyed}, saying also why it removed nothing. Never throws. */
    Removal removal(InstanceName name, Output out);

    /** What came of removing an instance from the tool. */
    enum Removal {
        /** The tool had the instance, and no longer has it. */
        REMOVED,
        /** The tool was not asked to remove it: nothing recorded, already gone, or the tool is not on this host. */
        NOTHING_TO_REMOVE,
        /** This entry could not be removed, which was warned about; another may still be. */
        REFUSED,
        /** The tool did not answer, so asking it about another instance would wait as long again. */
        NO_ANSWER;

        /** What the failed {@code result} of a tool's remove command means. */
        static Removal failed(HostCommands.Result result) {
            return result.exit() < 0 ? NO_ANSWER : REFUSED;
        }

        /** What an exception means: one from the tool's answers, or one from isx's own record of this entry. */
        static Removal failed(Exception e) {
            return e instanceof java.io.IOException ? REFUSED : NO_ANSWER;
        }
    }

    /**
     * Whether this integration registered the instance with its tool and has not removed it: what
     * the instance details show. A read of host state only, never a host command or Incus.
     */
    boolean registered(String name);

    /**
     * Whether the tool reaches the instance through its {@link dev.incusspawn.ssh.SshKeyManager#startAlias},
     * whose Host block is then written again whenever the instance's own is. A read of host state only.
     */
    default boolean usesStartAlias(String name) {
        return false;
    }

    /** Whether any integration {@link #usesStartAlias uses} the instance's start alias. */
    static boolean anyUsesStartAlias(String name) {
        return BUILT_IN.stream().anyMatch(integration -> integration.usesStartAlias(name));
    }

    /** The built-in host integrations; the directory is looked up per call, never at image build time. */
    List<HostIntegration> BUILT_IN = List.of(
            new HerdrIntegration(HostCommands.SYSTEM, dev.incusspawn.Environment::herdrMachinesDir),
            new HcIntegration(HostCommands.SYSTEM, dev.incusspawn.Environment::hcMachinesDir),
            new RexIntegration(HostCommands.SYSTEM, dev.incusspawn.Environment::rexHostsDir));

    /** {@link #started} of every integration whose tool the instance's build installed. */
    static void startedAll(IncusClient incus, InstanceName name, JqValue instance, Output out) {
        for (var integration : due(BUILT_IN, name.value(), instance)) integration.started(incus, name, instance, out);
    }

    /**
     * {@link #startedAll} on a thread of its own, so a start does not wait for the host commands
     * (#3376): the caller {@linkplain Pending#finish finishes} it, which reports what they said.
     * Only the integrations not yet {@link #done} run, so a start with nothing to do starts no thread.
     */
    static Pending startedAllInBackground(IncusClient incus, InstanceName name, JqValue instance) {
        return startedInBackground(BUILT_IN, incus, name, instance);
    }

    /** {@link #startedAllInBackground} of {@code integrations}. */
    static Pending startedInBackground(List<HostIntegration> integrations, IncusClient incus, InstanceName name,
                                       JqValue instance) {
        return startedInBackground(integrations, incus, name, instance, null);
    }

    /**
     * As above, with what is left of a branch's start when a shell need not wait for it (#3750), or
     * null: it runs first, since the integrations read the SSH entry it finishes, and reports into
     * the same held output.
     */
    static Pending startedInBackground(List<HostIntegration> integrations, IncusClient incus, InstanceName name,
                                       JqValue instance, java.util.function.Consumer<Output> restOfStart) {
        var due = due(integrations, name.value(), instance);
        if (due.isEmpty() && restOfStart == null) return Pending.NONE;
        var held = new HeldOutput();
        var task = new java.util.concurrent.FutureTask<Void>(() -> {
            // Each one never throws; nothing of one stops the next. What code below them warns
            // of without an output, such as the SSH config's lock, is held too: never drawn over the shell
            dev.incusspawn.Warnings.collectedWithWaits(held.warnings(), () -> {
                if (restOfStart != null) restOfStart.accept(held);
                for (var integration : due) integration.started(incus, name, instance, held);
                return null;
            });
            return null;
        });
        Thread.ofVirtual().name("isx-host-integrations").start(task);
        return new Pending(task, held, due.isEmpty() ? List.of("the last of the start")
                : due.stream().map(HostIntegration::shownName).distinct().toList());
    }

    /** Those of {@code integrations} with something left to do for the instance its build installs. */
    private static List<HostIntegration> due(List<HostIntegration> integrations, String name, JqValue instance) {
        if (instance == null) return List.of();
        var buildSource = instance.path("config").pathText(Metadata.BUILD_SOURCE, "");
        return integrations.stream()
                .filter(integration -> !integration.done(name) && BuildSource.installs(buildSource, integration.tool()))
                .toList();
    }

    /**
     * Host integrations started in the background; {@link #finish} waits for them and reports what
     * they said. A caller finishes it on every path, a failed one included, since a failed
     * branch's cleanup removes the instance from each tool, and must find what was added.
     */
    final class Pending {
        /** Nothing to wait for. */
        public static final Pending NONE = new Pending(null, null, List.of());

        /** How long {@link #finish} waits before it says so: the end of a branch's start takes a few milliseconds. */
        private static final java.time.Duration QUIET = java.time.Duration.ofMillis(200);

        private final java.util.concurrent.FutureTask<Void> task;
        private final HeldOutput held;
        private final List<String> shownNames;
        private boolean finished;

        private Pending(java.util.concurrent.FutureTask<Void> task, HeldOutput held, List<String> shownNames) {
            this.task = task;
            this.held = held;
            this.shownNames = shownNames;
        }

        /** Whether the integrations have run, so {@link #finish} would not wait. */
        public boolean isDone() {
            return task == null || task.isDone();
        }

        /** Wait up to {@code limit} for the integrations to have run, reporting nothing: for an exit, beside the caller's {@link #finish}. */
        public void awaitDone(java.time.Duration limit) {
            if (task == null) return;
            try {
                task.get(limit.toNanos(), java.util.concurrent.TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (java.util.concurrent.ExecutionException | java.util.concurrent.TimeoutException e) {
                // finish reports a failure, and past the limit the exit goes on
            }
        }

        /**
         * Wait for the integrations, as a live step only when that takes longer than {@link #QUIET}, then report on
         * {@code out} what they said. Only the first call reports. Waits through an interrupt, which
         * it passes on afterwards; every host command they run has a time limit.
         */
        public void finish(Output out) {
            if (task == null || finished) return;
            finished = true;
            awaitDone(QUIET);
            var waited = !task.isDone();
            if (waited) out.stepStart(dev.incusspawn.util.TerminalText.format("Waiting for %s",
                    dev.incusspawn.util.TerminalText.line(String.join(" and ", shownNames))));
            var interrupted = false;
            try {
                while (true) {
                    try {
                        task.get();
                        break;
                    } catch (InterruptedException e) {
                        interrupted = true;
                    } catch (java.util.concurrent.ExecutionException e) {
                        if (waited) out.abandonStep();
                        // started never throws, so only an Error reaches here
                        if (e.getCause() instanceof Error error) throw error;
                        throw new IllegalStateException(e.getCause());
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
            if (waited) out.stepDone();
            held.replayOn(out);
        }
    }

    /** The {@link #registeredAs} names of the host integrations that registered {@code name}, in {@link #BUILT_IN} order. */
    static List<String> registeredWith(String name) {
        return BUILT_IN.stream().filter(integration -> integration.registered(name)).map(HostIntegration::registeredAs).toList();
    }

    /** {@link #stopping} of every integration: what it recorded for the instance decides, not its build. */
    static void stoppingAll(InstanceName name, Output out) {
        for (var integration : BUILT_IN) integration.stopping(name, out);
        // Not an integration, but told at the same point of every stop isx makes
        ZmxSocketForward.stopping(name.value());
    }

    /**
     * {@link #stopFailed} of every integration, unless the instance stopped after all: a stop that
     * failed late, such as on its timeout, may still have stopped it. Never throws.
     */
    static void stopFailedAll(IncusClient incus, InstanceName name, Output out) {
        try {
            var instance = incus.instanceMetadataOrThrow(name.value());
            if (instance == null || "Stopped".equals(instance.path("status").asText(""))) return;
        } catch (RuntimeException e) {
            // Taken as still running: a machine left disabled for a running instance is the worse outcome
        }
        for (var integration : BUILT_IN) integration.stopFailed(name, out);
        // Still running, so the links stoppingAll removed are made again
        ZmxSocketForward.ensureSymlink(name, Output.diagnosticsTo(said -> { }));
    }

    /**
     * Run {@code stop}, the caller's stop of the instance under its lock and mark, between
     * {@link #stoppingAll} and, when it throws, {@link #stopFailedAll}.
     */
    static void stopAll(IncusClient incus, InstanceName name, Output out, Runnable stop) {
        stoppingAll(name, out);
        try {
            stop.run();
        } catch (RuntimeException e) {
            stopFailedAll(incus, name, out);
            throw e;
        }
    }

    /** {@link #destroyed} of every integration; returns the {@link #shownName}s of those that removed the instance. */
    static List<String> destroyedAll(InstanceName name, Output out) {
        var removedFrom = new java.util.ArrayList<String>();
        for (var integration : BUILT_IN) {
            if (integration.destroyed(name, out)) removedFrom.add(integration.shownName());
        }
        return List.copyOf(removedFrom);
    }

    /**
     * The directory this integration keeps its records in, one file per instance name, beside the
     * {@code .lock} it holds while it adds an instance. Looked up, never created.
     */
    java.nio.file.Path records();

    /**
     * Remove from every host tool what isx added for instances Incus no longer has, such as one
     * deleted with {@code incus delete}: the entry would stay in the tool for good, and its record
     * would keep a new instance of the name from being added. For the end of a destroy of
     * {@code justDestroyed}, never a start: the instances it deleted, without any it skipped, since
     * a tool that still holds a record of one of those has just refused to remove it, and is not
     * asked again. One that is adding an instance is left to the next destroy. With no record it asks Incus nothing. Never throws: what failed is a warning.
     */
    static void removeDeletedAll(IncusClient incus, java.util.Collection<String> justDestroyed, Output out) {
        removeDeletedFrom(BUILT_IN, incus, justDestroyed, out);
    }

    /** {@link #removeDeletedAll} for {@code integrations}. */
    static void removeDeletedFrom(List<HostIntegration> integrations, IncusClient incus,
                                  java.util.Collection<String> justDestroyed, Output out) {
        java.util.Set<String> existing = null;
        for (var integration : integrations) {
            try {
                var recorded = IntegrationRecord.names(integration.records());
                if (recorded.isEmpty() || recorded.stream().anyMatch(justDestroyed::contains)) continue;
                if (existing == null) existing = incus.instanceNames();
                if (existing.containsAll(recorded)) continue;
                // Held, so no start adds an instance of a name between the check for it and its removal
                try (var lock = HostLock.acquire(integration.records().resolve(".lock"),
                        "removing deleted instances", waiting -> { }, java.time.Duration.ZERO)) {
                    removeDeleted(integration, incus, existing, out);
                } catch (HostLock.HostLockException e) {
                    // Adding an instance now: the next destroy looks again
                }
            } catch (java.io.IOException e) {
                out.warn(TerminalText.format("Could not read what isx added to %s: %s",
                        TerminalText.line(integration.shownName()), TerminalText.lines(e.getMessage())));
            } catch (RuntimeException e) {
                // Incus cannot be asked, for any of them
                out.warn(TerminalText.format("Could not look for instances that no longer exist: %s",
                        TerminalText.lines(e.getMessage())));
                return;
            }
        }
    }

    /**
     * {@link #destroyed} for each instance {@code integration} recorded that is not in
     * {@code existing} and that Incus then answers does not exist; the caller holds the
     * integration's {@code .lock}. Goes on past one the tool refuses to remove, which would else keep
     * every later one in the tool for good, and stops once the tool does not answer. Returns whether
     * any was removed; throws when Incus cannot be asked.
     */
    static boolean removeDeleted(HostIntegration integration, IncusClient incus, java.util.Set<String> existing,
                                 Output out) throws java.io.IOException {
        var removed = new java.util.ArrayList<TerminalText>();
        try {
            for (var recorded : IntegrationRecord.names(integration.records())) {
                // Asked again by name: an instance created since the listing keeps its entry
                if (existing.contains(recorded) || incus.instanceMetadataOrThrow(recorded) != null) continue;
                var name = InstanceName.of(recorded);
                var removal = integration.removal(name, out);
                if (removal == Removal.REMOVED) removed.add(name.shown());
                if (removal == Removal.NO_ANSWER) break;
            }
        } finally {
            if (!removed.isEmpty()) {
                out.step(TerminalText.format("Removed from %s, since the instances no longer exist: %s",
                        TerminalText.line(integration.shownName()), TerminalText.join(", ", removed)));
            }
        }
        return !removed.isEmpty();
    }

    /**
     * Whether a host integration may act for {@code instance}: built from trusted definitions
     * only, with a trusted lineage. A project-local tool may share a built-in's name.
     */
    static boolean trusted(JqValue instance) {
        return trustedConfig(instance.path("config"));
    }

    /**
     * {@link #trusted} of an instance's {@code config}: the gate the proxy's Rex bridge applies
     * too, so a listener never serves what a host integration would refuse (#3393).
     */
    static boolean trustedConfig(JqValue config) {
        return Metadata.untrustedReason(key -> config.pathText(key, "")).isEmpty()
                && !BuildSource.usedProjectLocal(config.pathText(Metadata.BUILD_SOURCE, ""));
    }
}
