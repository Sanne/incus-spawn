package dev.incusspawn.tui;

import java.io.UncheckedIOException;
import java.time.Duration;
import java.util.Optional;

/**
 * Cross-process lock coordinator for instance operations.
 * Implementations provide mutual exclusion so that at most one process
 * can perform a lifecycle operation (stop/delete/restart) on a given
 * instance at a time.
 */
public interface InstanceLockManager {

    /**
     * Attempt to acquire an exclusive lock for the named instance.
     *
     * @param instanceName the Incus instance or template name
     * @param operation description of the operation (for diagnostics)
     * @return a lock handle if acquired, empty if another holder exists
     * @throws UncheckedIOException if the lock could not be attempted due to an I/O error
     */
    Optional<LockHandle> tryAcquire(String instanceName, String operation);

    /**
     * Wait up to {@code timeout} to acquire an exclusive lock for {@code instanceName}, calling
     * {@code onContended} once when another holder forces a wait. The instance is tried again when the
     * wait ends, at the deadline too, so one that is free by then is acquired.
     *
     * @return a lock handle if acquired within {@code timeout}, or empty if still held
     */
    Optional<LockHandle> acquire(String instanceName, String operation, Duration timeout,
                                 Runnable onContended) throws InterruptedException;

    /**
     * Check whether the lock is held by another process. Used for
     * stale metadata cleanup: if metadata says "deleting" but no
     * lock is held, the metadata is from a crashed process.
     */
    boolean isHeldByOther(String instanceName);

    interface LockHandle extends AutoCloseable {
        @Override
        void close();
    }
}
