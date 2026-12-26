package dev.incusspawn.command;

import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.workshop.StagingStore;

import java.io.IOException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.literal;

/**
 * A workshop from its session's first write until its agent opens. An isx that exits in between
 * destroys the instance and removes the session (#3603, design/templates.md "Launching a workshop"):
 * no agent ran there, so nothing of the person's is in them.
 *
 * <p>The branch may still be under way when the exit starts. The hook waits for its copy, since an
 * instance deleted while Incus copies it can be left in a state Incus no longer deletes, and for
 * nothing after it: the branch ends there, or fails once its instance is gone.
 */
final class WorkshopSetup extends RemovedAtExit {

    /** What makes the session. */
    interface Making { void run() throws IOException; }

    private final StagingStore store;
    private final String session;
    private final BooleanSupplier destroyed;
    private final java.nio.file.Path bundle;
    /** Guarded by this. */
    private boolean made;
    /** Whether Incus may be copying. Volatile: the copy ends while the hook holds the monitor. */
    private volatile boolean copying;
    /** Whether the copy request succeeded. One that failed may have lost its answer alone, with Incus still copying. */
    private volatile boolean copied;

    /**
     * @param destroyed destroys the session's instance when there is one; whether none is left
     * @param bundle    the host's copy of the repository while the instance reads it
     */
    private WorkshopSetup(StagingStore store, String session, TerminalText instance, BooleanSupplier destroyed, java.nio.file.Path bundle) {
        super(instance, "isx-workshop-setup");
        this.store = store;
        this.session = session;
        this.destroyed = destroyed;
        this.bundle = bundle;
    }

    /**
     * Registers the exit hook, before the session is made.
     *
     * @throws IllegalStateException if isx is already exiting
     */
    static WorkshopSetup of(StagingStore store, String session, TerminalText instance, BooleanSupplier destroyed, java.nio.file.Path bundle) {
        var setup = new WorkshopSetup(store, session, instance, destroyed, bundle);
        setup.register();
        return setup;
    }

    /** Makes the session with {@code making}, unless isx is exiting. */
    synchronized void makeSession(Making making) throws IOException {
        requireNotExiting();
        made = true;
        making.run();
    }

    /**
     * Runs {@code branch}, which makes and starts the instance, asks nothing, and runs what it is
     * given once the instance is copied. Throws {@link Exiting} instead of going on when isx exits.
     */
    void branching(Consumer<Runnable> branch) {
        synchronized (this) {
            requireNotExiting();
            copying = true;
        }
        try {
            branch.accept(() -> {
                copied = true;
                copying = false;
                requireNotExiting();
            });
        } finally {
            copying = false;
        }
        requireNotExiting();
    }

    /** Whether Incus is known to have made the copy, so that deleting the instance cannot cut the copy short. */
    boolean copied() {
        return copied;
    }

    @Override
    boolean made() {
        return made;
    }

    @Override
    void sayRemoving(Output out) {
        out.warn(literal("Interrupted before the agent started."), literal("Removing what isx had made for the workshop."));
    }

    @Override
    RuntimeException attempt() {
        if (copying) return new IllegalStateException("Incus is still copying it");
        if (!destroyed.getAsBoolean()) return new IllegalStateException("it was not destroyed");
        try {
            HostFile.delete(bundle).under(store.stagingRoot()).ifPresent();
            store.discardSession(session);
            return null;
        } catch (IOException e) {
            return new java.io.UncheckedIOException(e);
        }
    }

    @Override
    void sayRemoved(Output out) {
        out.ok("Workshop ended");
    }

    @Override
    void warnLeft(Output out, TerminalText why) {
        out.warn(why, literal("It may still be running. This ends the workshop:"),
                format("isx workshop review --discard %s", line(StagingStore.shortId(session))));
    }
}
