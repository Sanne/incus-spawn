package dev.incusspawn.util;

import java.nio.file.Path;

/** The event before a test says that a second holder waits: its thread found the lock held and waits for it. */
public final class HostLockWaiter {

    private HostLockWaiter() {}

    /** Returns once a thread of this process found the {@link HostLock} on {@code lockFile} held and waits. */
    public static void await(Path lockFile) throws Exception {
        Eventually.await("a thread to wait for " + lockFile, () -> isWaiting(lockFile));
    }

    /** Returns once such a thread has waited long enough to say that it waits, and did. */
    public static void awaitSaid(Path lockFile) throws Exception {
        Eventually.await("a thread to say that it waits for " + lockFile, () -> HostLock.hasSaidItWaits(lockFile));
    }

    public static boolean isWaiting(Path lockFile) {
        return HostLock.hasWaiter(lockFile);
    }
}
