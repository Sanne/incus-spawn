package dev.incusspawn.tui;

import dev.incusspawn.util.FileLocks;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.Environment;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.LongSupplier;

/**
 * File-lock-based implementation of {@link InstanceLockManager}.
 * Uses {@code fcntl} (via {@link FileChannel#tryLock()}) for kernel-level
 * cross-process mutual exclusion. Locks are automatically released
 * when the process exits, even on SIGKILL.
 * <p>
 * <b>fcntl gotcha:</b> on Linux, closing <em>any</em> file descriptor
 * for a file releases <em>all</em> fcntl locks held by the process on
 * that file. All methods that open or close channels for a given instance
 * synchronize on a per-instance stripe lock to prevent accidental
 * self-release.
 * <p>
 * <b>Global lock:</b> a process-lifetime {@code .global.lock} file
 * serializes per-instance lock file creation and deletion across
 * processes. This prevents the inode-swap race where deleting a lock
 * file after release allows a third process to lock a different inode.
 * The global lock is held only for the brief file syscalls; per-instance
 * fcntl locks provide the long-running mutual exclusion.
 */
public class FlockInstanceLockManager implements InstanceLockManager {

    private record HeldLock(FileChannel channel, FileLock lock) {}

    private static final int STRIPE_COUNT = 64;

    private static final class WaitGate {
        final ReentrantLock lock = new ReentrantLock();
        /** Guarded by the instance's stripe, as {@link #waitingForOther} is. */
        int users;
        /**
         * A thread of this process has the lock file open to wait for another process. Nothing else
         * here may open the file then: closing it would drop the lock the kernel grants that thread.
         */
        boolean waitingForOther;
    }

    private final Map<String, HeldLock> heldLocks = new ConcurrentHashMap<>();
    private final Map<String, WaitGate> waitGates = new ConcurrentHashMap<>();
    private final Object[] lockStripes;
    private final Path lockDir;
    private final LongSupplier nanoTime;

    // Global lock: serializes per-instance lock file creation/deletion.
    // The channel is kept open for the process lifetime to avoid the
    // fcntl close-any-fd gotcha. The ReentrantLock ensures only one
    // thread at a time uses the channel.
    private final ReentrantLock globalMutex = new ReentrantLock();
    private volatile FileChannel globalChannel;

    public FlockInstanceLockManager() {
        this(Environment.lockDir());
    }

    FlockInstanceLockManager(Path lockDir) {
        this(lockDir, System::nanoTime);
    }

    /** With the clock {@link #acquire}'s deadline is read from, for a test that moves it. */
    FlockInstanceLockManager(Path lockDir, LongSupplier nanoTime) {
        this.lockDir = lockDir;
        this.nanoTime = nanoTime;
        this.lockStripes = new Object[STRIPE_COUNT];
        for (int i = 0; i < STRIPE_COUNT; i++) {
            lockStripes[i] = new Object();
        }
    }

    private Object lockFor(String instanceName) {
        return lockStripes[Math.floorMod(instanceName.hashCode(), STRIPE_COUNT)];
    }

    private WaitGate borrowWaitGate(String instanceName) {
        synchronized (lockFor(instanceName)) {
            var gate = waitGates.computeIfAbsent(instanceName, ignored -> new WaitGate());
            gate.users++;
            return gate;
        }
    }

    private void releaseWaitGate(String instanceName, WaitGate gate) {
        synchronized (lockFor(instanceName)) {
            if (--gate.users == 0) {
                waitGates.remove(instanceName, gate);
            }
        }
    }

    private static void validateName(String instanceName) {
        if (instanceName.contains("/") || instanceName.contains("\\")
                || instanceName.contains("..") || instanceName.isEmpty()) {
            throw new IllegalArgumentException("Unsafe instance name for lock file: " + instanceName);
        }
    }

    private FileChannel getGlobalChannel() throws IOException {
        // An interrupt inside lock() closes the channel (ClosedByInterruptException),
        // so a closed one is reopened rather than failing every later call.
        if (globalChannel == null || !globalChannel.isOpen()) {
            Files.createDirectories(lockDir);
            globalChannel = FileChannel.open(
                    lockDir.resolve(".global.lock"),
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE);
        }
        return globalChannel;
    }

    /**
     * Execute an action while holding the cross-process global lock.
     * Locking order: caller holds stripe lock → globalMutex → global file lock.
     */
    private <T> T withGlobalLock(Callable<T> action) throws IOException {
        globalMutex.lock();
        try {
            FileLock globalLock = FileLocks.lock(getGlobalChannel(), false);
            IOException failure = null;
            try {
                return action.call();
            } catch (IOException e) {
                failure = e;
                throw e;
            } catch (Exception e) {
                failure = new IOException(e);
                throw failure;
            } finally {
                // A failed release must not replace the action's outcome: tryAcquire
                // has already recorded a HeldLock its caller would never get to close.
                try {
                    globalLock.release();
                } catch (IOException e) {
                    if (failure != null) failure.addSuppressed(e);
                    // Closing the channel drops the process's fcntl lock, so a lock
                    // release could not free never blocks other processes; the next
                    // call reopens it.
                    try {
                        globalLock.channel().close();
                    } catch (IOException ignored) {}
                }
            }
        } finally {
            globalMutex.unlock();
        }
    }

    @Override
    public Optional<LockHandle> tryAcquire(String instanceName, String operation) {
        validateName(instanceName);
        var gate = borrowWaitGate(instanceName);
        try {
            if (!gate.lock.tryLock()) return Optional.empty();
            try {
                return tryAcquireGated(instanceName, operation);
            } finally {
                gate.lock.unlock();
            }
        } finally {
            releaseWaitGate(instanceName, gate);
        }
    }

    /** One try, by the thread that has the instance's gate. Package-private so a test can count the tries. */
    Optional<LockHandle> tryAcquireGated(String instanceName, String operation) {
        synchronized (lockFor(instanceName)) {
            if (heldLocks.containsKey(instanceName)) {
                return Optional.empty();
            }

            try {
                return withGlobalLock(() -> {
                    var lockFile = lockDir.resolve(instanceName + ".lock");
                    var channel = FileChannel.open(lockFile,
                            StandardOpenOption.CREATE,
                            StandardOpenOption.WRITE);
                    FileLock fileLock;
                    try {
                        fileLock = channel.tryLock();
                    } catch (OverlappingFileLockException e) {
                        channel.close();
                        return Optional.<LockHandle>empty();
                    } catch (IOException | RuntimeException e) {
                        channel.close();
                        throw e;
                    }
                    if (fileLock == null) {
                        channel.close();
                        return Optional.<LockHandle>empty();
                    }

                    return Optional.of(hold(instanceName, operation, new HeldLock(channel, fileLock)));
                });
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to acquire lock for " + instanceName, e);
            }
        }
    }

    /** Records a lock the kernel granted on the live file; under the instance's stripe and the global lock. */
    private LockHandle hold(String instanceName, String operation, HeldLock held) throws IOException {
        try {
            held.channel.truncate(0);
            held.channel.position(0);
            // For a person looking at the file; nothing reads it, and it goes
            // with the lock, so it is not synced (about 3 ms under the global lock)
            held.channel.write(ByteBuffer.wrap(
                    (operation + "\n").getBytes(StandardCharsets.UTF_8)));
        } catch (IOException e) {
            releaseHeld(held);
            throw e;
        }
        heldLocks.put(instanceName, held);
        return new FlockLockHandle(instanceName, held);
    }

    /**
     * Blocks on the stripe's monitor for a holder in this process and in {@code fcntl(F_SETLKW)} for
     * one in another, instead of polling. Every wait is followed by a try, the one the deadline ended
     * included, so an instance that is free by then is never refused.
     *
     * <p>A waiter keeps the per-instance {@code waitGate} throughout, so at most one thread of this
     * JVM has the lock file open (Linux's close-any-fd {@code fcntl} release).
     */
    @Override
    public Optional<LockHandle> acquire(String instanceName, String operation, Duration timeout,
                                        Runnable onContended) throws InterruptedException {
        var deadline = nanoTime.getAsLong() + timeout.toNanos();
        var fast = tryAcquire(instanceName, operation);
        if (fast.isPresent() || remaining(deadline) == 0) return fast;
        onContended.run();

        var gate = borrowWaitGate(instanceName);
        try {
            while (true) {
                if (!gate.lock.tryLock(remaining(deadline), TimeUnit.NANOSECONDS)) return Optional.empty();
                try {
                    var lock = tryAcquireGated(instanceName, operation);
                    if (lock.isPresent() || remaining(deadline) == 0) return lock;
                    if (waitForThisProcess(instanceName, deadline)) continue;
                    lock = waitForOther(instanceName, operation, gate, deadline);
                    if (lock.isPresent()) return lock;
                } finally {
                    gate.lock.unlock();
                }
            }
        } finally {
            releaseWaitGate(instanceName, gate);
        }
    }

    private long remaining(long deadline) {
        return Math.max(0, deadline - nanoTime.getAsLong());
    }

    /**
     * Waits for a release by this process, or the deadline, when this process holds the instance.
     *
     * @return false, without waiting, when it does not
     */
    private boolean waitForThisProcess(String instanceName, long deadline) throws InterruptedException {
        var stripe = lockFor(instanceName);
        synchronized (stripe) {
            if (!heldLocks.containsKey(instanceName)) return false;
            // Rounded up: a wait that ended just before the deadline would only be followed by another
            stripe.wait(TimeUnit.NANOSECONDS.toMillis(remaining(deadline)) + 1);
            return true;
        }
    }

    /**
     * Blocks until the other process holding the instance lets go, and keeps the lock the kernel
     * then grants when it is on the live file, as after a holder that was killed. A holder that
     * released it also deleted the file, so that lock is worth nothing and the caller tries again.
     *
     * @return empty when the caller must try again: the file was replaced, or the deadline passed
     */
    private Optional<LockHandle> waitForOther(String instanceName, String operation, WaitGate gate,
                                              long deadline) throws InterruptedException {
        var stripe = lockFor(instanceName);
        var lockFile = lockDir.resolve(instanceName + ".lock");
        WaitedFile file;
        synchronized (stripe) {
            try {
                // Never CREATE: a missing file means the holder is gone. Under the global lock nobody
                // replaces the file between reading its key and opening it.
                file = withGlobalLock(() -> new WaitedFile(fileKey(lockFile),
                        FileChannel.open(lockFile, StandardOpenOption.WRITE)));
            } catch (NoSuchFileException released) {
                return Optional.empty();
            } catch (IOException e) {
                throw new UncheckedIOException("Failed to wait for the lock on " + instanceName, e);
            }
            gate.waitingForOther = true;
        }
        var kept = Optional.<LockHandle>empty();
        try {
            var granted = blockUntilGranted(file.channel, deadline);
            if (granted.isPresent()) {
                synchronized (stripe) {
                    kept = withGlobalLock(() -> file.key.equals(fileKeyIfPresent(lockFile))
                            ? Optional.of(hold(instanceName, operation, new HeldLock(file.channel, granted.get())))
                            : Optional.empty());
                }
            }
            return kept;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to acquire lock for " + instanceName, e);
        } finally {
            synchronized (stripe) {
                if (kept.isEmpty()) closeQuietly(file.channel);
                gate.waitingForOther = false;
            }
        }
    }

    /** The lock file as a waiter opened it; the open channel keeps its inode, so its key, from being reused. */
    private record WaitedFile(Object key, FileChannel channel) {}

    private static Object fileKey(Path file) throws IOException {
        return Files.readAttributes(file, BasicFileAttributes.class).fileKey();
    }

    private static Object fileKeyIfPresent(Path file) throws IOException {
        try {
            return fileKey(file);
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    /**
     * Blocks in {@code fcntl(F_SETLKW)} on a platform thread of its own, which closing the channel
     * ends at the deadline or on an interrupt.
     *
     * @return the lock, or empty with the channel closed when the wait ended without one
     */
    private Optional<FileLock> blockUntilGranted(FileChannel channel, long deadline) throws InterruptedException {
        var taken = new CompletableFuture<FileLock>();
        var waiter = Thread.ofPlatform().daemon().name("instance-lock-wait").start(() -> {
            try {
                taken.complete(FileLocks.lock(channel, false));
            } catch (Throwable e) {
                taken.completeExceptionally(e);
            }
        });
        var granted = Optional.<FileLock>empty();
        try {
            granted = Optional.of(taken.get(remaining(deadline), TimeUnit.NANOSECONDS));
        } catch (TimeoutException | ExecutionException e) {
            // The caller tries once more, which reports an error that lasts
        } finally {
            if (granted.isEmpty()) {
                closeQuietly(channel);
                waiter.interrupt();
                // Until it ended, the JVM may still list its pending lock, and refuse the caller's next try
                waiter.join();
            }
        }
        return granted;
    }

    private static void closeQuietly(FileChannel channel) {
        try {
            channel.close();
        } catch (IOException ignored) {}
    }

    @Override
    public boolean isHeldByOther(String instanceName) {
        validateName(instanceName);
        synchronized (lockFor(instanceName)) {
            if (heldLocks.containsKey(instanceName)) {
                return false;
            }
            // Opening the file here would drop the lock that thread may just have been granted
            var gate = waitGates.get(instanceName);
            if (gate != null && gate.waitingForOther) {
                return true;
            }
            // A read-only check must not create lockDir or .global.lock when no lock file exists.
            var lockFile = lockDir.resolve(instanceName + ".lock");
            if (!Files.exists(lockFile)) {
                return false;
            }

            try {
                return withGlobalLock(() -> {
                    if (!Files.exists(lockFile)) {
                        return false;
                    }

                    try (var channel = FileChannel.open(lockFile,
                            StandardOpenOption.WRITE)) {
                        FileLock fileLock;
                        try {
                            fileLock = channel.tryLock();
                        } catch (OverlappingFileLockException e) {
                            return false;
                        }
                        if (fileLock == null) {
                            return true;
                        }
                        fileLock.release();
                        return false;
                    }
                });
            } catch (IOException e) {
                return true;
            }
        }
    }

    private void release(String instanceName, HeldLock expected) {
        validateName(instanceName);
        synchronized (lockFor(instanceName)) {
            if (heldLocks.remove(instanceName, expected)) {
                try {
                    withGlobalLock(() -> {
                        releaseHeld(expected);
                        HostFile.delete(lockDir.resolve(instanceName + ".lock")).under(lockDir).ifPresent();
                        return null;
                    });
                } catch (IOException ignored) {
                } finally {
                    releaseHeld(expected);
                    lockFor(instanceName).notifyAll();
                }
            }
        }
    }

    private static void releaseHeld(HeldLock held) {
        try {
            if (held.lock.isValid()) held.lock.release();
        } catch (IOException ignored) {}
        closeQuietly(held.channel);
    }

    private class FlockLockHandle implements LockHandle {
        private final String instanceName;
        private final HeldLock held;
        private final AtomicBoolean closed = new AtomicBoolean();

        FlockLockHandle(String instanceName, HeldLock held) {
            this.instanceName = instanceName;
            this.held = held;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                release(instanceName, held);
            }
        }
    }
}
