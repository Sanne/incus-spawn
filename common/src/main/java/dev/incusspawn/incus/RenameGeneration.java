package dev.incusspawn.incus;

import dev.incusspawn.Environment;
import dev.incusspawn.util.HostFile;

import java.nio.file.Path;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Tells an open {@link IncusClient.DeleteBatch} that some isx process on this host renamed or
 * moved an instance since it listed the pool (#3298), so it lists afresh rather than confirm a
 * delete against a listing that may still place a subvolume a rename has since moved.
 *
 * <p>Every rename and move writes a fresh random token to one file under
 * {@link Environment#lockDir()}; a batch reads the token before it lists, and trusts its listing
 * only while the token is unchanged. A token, not a counter: two processes bumping at once can
 * both write, and either value differs from the one a batch saw before them, where a counter read
 * and incremented by both could land on the value a batch already holds.
 *
 * <p>A raw {@code incus rename}, or isx on another host using the same Incus, is not seen, the
 * same limit {@code TemplateLock} has.
 */
interface RenameGeneration {

    /** The current token; a value never equal to any other when it cannot be read. */
    String read();

    /** Writes a new token; best effort, since a rename must not fail because the lock directory does. */
    void bump();

    /** The host's, under {@link Environment#lockDir()}. */
    static RenameGeneration ofHost() {
        return new OnDisk(Environment.lockDir().resolve("instance-renames"));
    }

    /** One file every isx process on the host reads and writes. */
    record OnDisk(Path file) implements RenameGeneration {
        private static final AtomicLong UNREADABLE = new AtomicLong();

        @Override
        public String read() {
            try {
                return HostFile.readStringIfPresent(file).orElse("");
            } catch (HostFile.Failure e) {
                // Never equal to what a batch recorded, so it lists the pool afresh for every delete
                return "unreadable " + UNREADABLE.incrementAndGet();
            }
        }

        @Override
        public void bump() {
            try {
                HostFile.at(file).remadeWhenLost().followingLinks().ownerOnly()
                        .replace(Long.toHexString(ThreadLocalRandom.current().nextLong()) + "\n");
            } catch (HostFile.Failure e) {
                // A batch in another process may then confirm a delete against an older listing, the
                // rare window this file closes; the rename itself is checked on its own (#717)
            }
        }
    }
}
