package dev.incusspawn.command;

import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.lifecycle.BuildAccounts;
import dev.incusspawn.proxy.ProxyService;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;

import java.time.Duration;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.lines;
import static dev.incusspawn.util.TerminalText.literal;

/**
 * The copy a template's update or a project create works in, which isx removes when it exits before
 * the work is done (#3620). Ctrl+C, SIGTERM and a closed terminal end the JVM without running a
 * {@code finally}, and the copy would keep running, with proofs the proxy accepts, under a name no
 * listing shows. An exit hook revokes its proofs, then stops and deletes it.
 *
 * <p>The hook runs beside the thread doing the work, whose requests may still be under way: it waits
 * for the copy request to return, and tries again when a grant or a start of that thread undid a
 * step. {@link #release} settles which of the two has the copy before it replaces the template, so
 * the hook never deletes one that is being swapped in.
 */
final class WorkingCopy implements AutoCloseable {

    /** How long the exit waits for the removal: a wedged Incus must not hold it longer. */
    static final Duration LIMIT = Duration.ofSeconds(30);
    private static final Duration RETRY_PAUSE = Duration.ofMillis(500);

    /** How the exit hook is registered: the JVM's, or a test's recorder. */
    interface ExitHooks {
        /** Throws {@link IllegalStateException} once the JVM is shutting down. */
        void add(Thread hook);
    }

    static ExitHooks exitHooks = hook -> Runtime.getRuntime().addShutdownHook(hook);

    private final IncusClient incus;
    private final InstanceName template;
    private final InstanceName name;
    private final Thread hook = Thread.ofPlatform().name("isx-working-copy").unstarted(this::removeAtExit);
    /** Set before the hook waits for this object's monitor, so the work goes no further meanwhile. */
    private volatile boolean exiting;
    /** Null until the copy request returned. Guarded by this. */
    private String createdAt;
    /** The hook has nothing to remove any more. Guarded by this. */
    private boolean released;
    /** What silences the work's thread once the hook removes the copy under it. Guarded by this. */
    private BuildOutput.Binding silenced;

    private WorkingCopy(IncusClient incus, InstanceName template, InstanceName name) {
        this.incus = incus;
        this.template = template;
        this.name = name;
    }

    /**
     * Registers the exit hook for a copy named {@code name}, before it is made.
     *
     * @throws IllegalStateException if isx is already exiting: no hook would remove the copy
     */
    static WorkingCopy of(IncusClient incus, InstanceName template, InstanceName name) {
        var copy = new WorkingCopy(incus, template, name);
        exitHooks.add(copy.hook);
        return copy;
    }

    /**
     * Makes the copy with {@code request}; the hook waits for it, since Incus finishes a request
     * isx no longer waits for.
     *
     * @return when Incus says the copy was created, by which it is known from here on
     */
    synchronized String make(Runnable request) {
        requireNotExiting();
        request.run();
        createdAt = createdAt(incus, name.value());
        requireNotExiting();
        return createdAt;
    }

    /**
     * Takes the copy from the hook, for the caller to put in place of the template.
     *
     * @throws IllegalStateException if isx is exiting: the hook removes the copy, which must not
     *     be swapped in
     */
    synchronized void release() {
        requireNotExiting();
        released = true;
    }

    /**
     * Ends the hook's part, once the work's thread has dealt with the copy itself.
     *
     * @throws IllegalStateException if isx is exiting, once the hook is done with the copy, so the
     *     work does not go on to the next template
     */
    @Override
    public void close() {
        // Its removal may not have the monitor yet: taking it first would leave the copy there for good
        if (exiting) awaitHook();
        synchronized (this) {
            released = true;
            if (silenced != null) silenced.close();
            silenced = null;
        }
        try {
            Runtime.getRuntime().removeShutdownHook(hook);
        } catch (IllegalStateException shuttingDown) {
            // The hooks run already: this one finds nothing left to do
        }
        requireNotExiting();
    }

    /** Waits for the hook, which {@link #LIMIT} bounds. */
    private void awaitHook() {
        try {
            hook.join();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void requireNotExiting() {
        if (exiting) throw new IllegalStateException("isx is exiting");
    }

    /** When the instance named {@code name} was created; null when there is none. */
    static String createdAt(IncusClient incus, String name) {
        var instance = incus.instanceMetadataOrThrow(name);
        return instance == null ? null : instance.pathText("created_at", "");
    }

    /** The hook: removes the copy on a thread of its own, so that {@link #LIMIT} bounds every step. */
    private void removeAtExit() {
        exiting = true;
        // Itself, not whatever is bound later: the removal silences that
        var out = BuildOutput.current();
        var removal = Thread.ofPlatform().daemon().name("isx-working-copy-removal").start(() -> remove(out));
        try {
            if (removal.join(LIMIT)) return;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        warnLeft(out, format("isx is exiting before it could delete %s.", name));
    }

    private synchronized void remove(Output out) {
        if (released || createdAt == null) return;
        // Every step the work's thread still tries now fails on the copy removed under it
        out.abandonStep();
        silenced = BuildOutput.bind(Output.diagnosticsTo(ignored -> {}));
        out.warn(format("Interrupted before %s was finished.", template),
                format("Deleting %s, the copy isx was working in.", name));
        long deadline = System.nanoTime() + LIMIT.toNanos();
        while (true) {
            RuntimeException failure;
            try {
                if (!createdAt.equals(createdAt(incus, name.value()))) return;
                failure = attempt();
            } catch (RuntimeException e) {
                failure = e;
            }
            if (failure == null) return;
            if (System.nanoTime() - deadline + RETRY_PAUSE.toNanos() * 2 > 0) {
                warnLeft(out, format("Could not delete %s: %s", name, lines(BaseCommand.failure(failure))));
                return;
            }
            try {
                Thread.sleep(RETRY_PAUSE);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * One pass over the copy: its proofs first, then its processes, then the copy. Each is tried
     * whatever became of the one before, since a delete can be refused or wait for its pool while
     * the copy runs on.
     *
     * @return why the copy may still be there; null once it is deleted
     */
    private RuntimeException attempt() {
        try {
            BuildAccounts.revoke(incus, name.value());
            ProxyService.signalAccountRefresh();
        } catch (RuntimeException e) {
            // The delete ends them too, and a next pass tries again
        }
        try {
            incus.forceStop(name.value());
        } catch (RuntimeException e) {
            // Stopped already, or the delete says why not
        }
        try {
            incus.delete(name.value(), true);
            return null;
        } catch (RuntimeException e) {
            return e;
        }
    }

    private void warnLeft(Output out, TerminalText why) {
        out.warn(why, literal("It may still be running, with access to the template's accounts."),
                format("Run 'incus delete --force %s' to delete it.", name));
    }
}
