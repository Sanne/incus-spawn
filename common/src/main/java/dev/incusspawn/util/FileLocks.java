package dev.incusspawn.util;

import java.io.IOException;
import java.nio.channels.ClosedByInterruptException;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;

/**
 * Waiting for an {@code fcntl} lock another process holds, through the kernel's deadlock check.
 *
 * <p>Linux and macOS keep {@code fcntl} locks per process, not per thread. While any thread of a
 * process waits in {@code F_SETLKW}, as {@link HostLock} does, the kernel counts the whole process
 * as waiting. A second process that blocks for a lock the first one holds through another thread
 * then gets {@code EDEADLK}, though that thread is about to let go. So a wait the kernel refuses
 * is tried again after a short pause, which the kernel does not count, and then blocks again.
 */
public final class FileLocks {

    private static final long FIRST_POLL_MILLIS = 10;
    /**
     * Low, because {@code fcntl} has no queue: whoever asks first after a release wins, and a
     * waiter backed off to half a second would keep losing to newcomers until it timed out.
     */
    private static final long MAX_POLL_MILLIS = 50;

    private FileLocks() {}

    /**
     * {@link FileChannel#lock(long, long, boolean)} on the whole file, without a time limit, as it
     * was; where the kernel refuses to block, it tries once after a pause and then blocks again.
     * A file that cannot be locked at all still fails, at the first try after the pause.
     *
     * @throws ClosedByInterruptException when interrupted, the channel closed, as the blocking call does
     */
    public static FileLock lock(FileChannel channel, boolean shared) throws IOException {
        long pause = FIRST_POLL_MILLIS;
        while (true) {
            try {
                return channel.lock(0, Long.MAX_VALUE, shared);
            } catch (ClosedChannelException e) {
                throw e;
            } catch (IOException refused) {
                try {
                    var lock = tryAfter(channel, shared, pause);
                    if (lock != null) return lock;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    channel.close();
                    throw new ClosedByInterruptException();
                }
                pause = nextPause(pause);
            }
        }
    }

    /**
     * Sleeps {@code pauseMillis}, then tries for the lock once. The caller blocks again when it
     * is still held rather than polling on: the kernel wakes its blocked waiters the moment the
     * lock is released, so a waiter that only polls loses every release to them.
     *
     * @return null while the lock is still held
     */
    static FileLock tryAfter(FileChannel channel, boolean shared, long pauseMillis) throws IOException, InterruptedException {
        Thread.sleep(pauseMillis);
        return channel.tryLock(0, Long.MAX_VALUE, shared);
    }

    /** The next pause after {@code pause}, doubling from 10 ms up to 50 ms. */
    static long nextPause(long pause) {
        return Math.min(pause * 2, MAX_POLL_MILLIS);
    }

    static long firstPause() {
        return FIRST_POLL_MILLIS;
    }
}
