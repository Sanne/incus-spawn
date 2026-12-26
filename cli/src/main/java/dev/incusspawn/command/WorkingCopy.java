package dev.incusspawn.command;

import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.lifecycle.BuildAccounts;
import dev.incusspawn.proxy.ProxyService;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.literal;

/**
 * The copy a template's update or a project create works in, which isx removes when it exits before
 * the work is done (#3620): the copy would keep running, with proofs the proxy accepts, under a name
 * no listing shows. The exit hook ({@link RemovedAtExit}) revokes its proofs, then stops and deletes
 * it.
 *
 * <p>The hook waits for the copy request to return. {@link #release} comes before the copy replaces
 * the template, so the hook never deletes one that is being swapped in.
 */
final class WorkingCopy extends RemovedAtExit {

    private final IncusClient incus;
    private final InstanceName template;
    private final InstanceName name;
    /** Null until the copy request returned. Guarded by this. */
    private String createdAt;

    private WorkingCopy(IncusClient incus, InstanceName template, InstanceName name) {
        super(name.shown(), "isx-working-copy");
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
        copy.register();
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

    /** When the instance named {@code name} was created; null when there is none. */
    static String createdAt(IncusClient incus, String name) {
        var instance = incus.instanceMetadataOrThrow(name);
        return instance == null ? null : instance.pathText("created_at", "");
    }

    @Override
    boolean made() {
        return createdAt != null;
    }

    @Override
    void sayRemoving(Output out) {
        out.warn(format("Interrupted before %s was finished.", template),
                format("Deleting %s, the copy isx was working in.", name));
    }

    /**
     * One pass over the copy: its proofs first, then its processes, then the copy. Each is tried
     * whatever became of the one before, since a delete can be refused or wait for its pool while
     * the copy runs on.
     */
    @Override
    RuntimeException attempt() {
        if (!createdAt.equals(createdAt(incus, name.value()))) return null;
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

    @Override
    void warnLeft(Output out, TerminalText why) {
        out.warn(why, literal("It may still be running, with access to the template's accounts."),
                format("Run 'incus delete --force %s' to delete it.", name));
    }
}
