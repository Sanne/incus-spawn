package dev.incusspawn.command;

import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.workshop.StagingStore;

import java.io.IOException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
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
 * instance deleted while Incus copies it can be left in a state Incus no longer deletes, then
 * destroys it: the branch ends there, or fails once its instance is gone. Until it does, it can
 * still add the instance to the host's own files, so the hook then takes it out of them again.
 */
final class WorkshopSetup extends RemovedAtExit {

    /** How far the instance's copy is: {@code UNKNOWN} when its request failed, since Incus may go on copying. */
    enum Copy { NOT_REQUESTED, UNDER_WAY, MADE, UNKNOWN }

    /** How long the exit waits for the branch to fail once its instance is destroyed. */
    private static final Duration BRANCH_END_LIMIT = Duration.ofSeconds(3);

    /** What makes the session. */
    interface Making { void run() throws IOException; }

    private final StagingStore store;
    private final String session;
    private final BooleanSupplier destroyed;
    private final java.nio.file.Path bundle;
    /** Guarded by this. */
    private boolean made;
    /** How far the copy is. Volatile: it ends while the hook holds the monitor. */
    private volatile Copy copy = Copy.NOT_REQUESTED;
    /** Counted down once {@link #branching} is over, so nothing of the branch adds to the host any more. */
    private final CountDownLatch branchOver = new CountDownLatch(1);
    /** Waits for what adds the instance to host tools, then removes it from the host; null while nothing adds it. */
    private volatile Runnable hostEntries;

    /**
     * @param destroyed destroys the session's instance when there is one; whether none is left.
     *                  Throws {@link LeftAlone} for one it never destroys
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
     * @throws Exiting if isx is already exiting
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
            copy = Copy.UNDER_WAY;
        }
        try {
            branch.accept(() -> {
                copy = Copy.MADE;
                requireNotExiting();
            });
        } finally {
            if (copy == Copy.UNDER_WAY) copy = Copy.UNKNOWN;
            branchOver.countDown();
        }
        requireNotExiting();
    }

    Copy copy() {
        return copy;
    }

    /**
     * The branch adds the instance to the host's SSH config and tools, partly on
     * other threads, which can come after the destroy removed it from them: {@code removeOnceAdded}
     * waits for the tools within a limit of its own, then removes it from all of them again. Set
     * before the branch adds anything.
     */
    void addingHostEntries(Runnable removeOnceAdded) {
        hostEntries = removeOnceAdded;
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
        if (copy == Copy.UNDER_WAY) return new IllegalStateException("Incus is still copying it");
        try {
            if (!destroyed.getAsBoolean()) return new IllegalStateException("it was not destroyed");
        } catch (LeftAlone e) {
            // The session stays with the instance, but nothing removes the rest later: what the host
            // holds under the name it no longer has, and the host's copy of the repository
            try {
                removeHostEntries();
            } catch (RuntimeException unremoved) {
                e.addSuppressed(unremoved);
            }
            try {
                HostFile.delete(bundle).under(store.stagingRoot()).ifPresent();
            } catch (IOException undeleted) {
                e.addSuppressed(undeleted);
            }
            return e;
        }
        removeHostEntries();
        try {
            HostFile.delete(bundle).under(store.stagingRoot()).ifPresent();
            store.discardSession(session);
            return null;
        } catch (IOException e) {
            return new java.io.UncheckedIOException(e);
        }
    }

    /** Takes the instance's name out of the host's SSH config and tools, once the branch adds nothing more to them. */
    private void removeHostEntries() {
        var entries = hostEntries;
        if (copy == Copy.MADE && entries != null) {
            awaitBranchOver();
            entries.run();
        }
    }

    /** Waits for the branch, which fails now that no instance has its name, within {@link #BRANCH_END_LIMIT}. */
    private void awaitBranchOver() {
        try {
            branchOver.await(BRANCH_END_LIMIT.toNanos(), TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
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
