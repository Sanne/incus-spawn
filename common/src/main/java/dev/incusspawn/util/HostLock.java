package dev.incusspawn.util;

import dev.incusspawn.Environment;
import dev.incusspawn.OwnDirectory;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.DirectoryIteratorException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.locks.StampedLock;
import java.util.function.Consumer;

/**
 * A host-wide mutex on a lock file, held until {@link #close()}: an {@code fcntl} lock for other
 * processes, which the kernel releases even if this one is killed, behind an in-process lock
 * for other threads of this one.
 *
 * <p>The in-process lock is not optional. A second {@link FileChannel#tryLock} on a file this
 * process already locks throws rather than waits, and closing any channel on the file drops
 * every {@code fcntl} lock the process holds on it, so only one thread may have it open.
 *
 * <p>Not reentrant: acquiring a lock this thread already holds throws. Callers that nest share
 * the work through a variant that assumes the lock is held (see {@code VmManager}).
 *
 * <p>A lock taken exclusively may be passed to work on another thread with {@link #handOver},
 * without letting go of it in between.
 *
 * <p>{@link #acquireShared} takes it shared instead: any number of shared holders, in this process
 * and others, but none while it is held exclusively. A process holds one shared {@code fcntl} lock
 * for all its shared holders, released with the last of them.
 */
public final class HostLock implements AutoCloseable {

    /** Bounds the wait for a holder that is stuck, not one that is slow. */
    public static final Duration TIMEOUT = Duration.ofSeconds(30);

    private static final Map<Path, InProcess> IN_PROCESS = new ConcurrentHashMap<>();

    /** This process's side of one lock file: its threads, and the shared {@code fcntl} lock they hold. */
    private static final class InProcess {
        /** Not owned by a thread, so that {@link #handOver} can have another one release it. */
        final StampedLock threads = new StampedLock();
        /** The thread that took it exclusively, for refusing a nested acquire; null once handed over. */
        volatile Thread exclusiveHolder;
        /** How many times each thread holds it shared, for refusing a nested exclusive acquire. */
        final Map<Thread, Integer> sharedBy = new ConcurrentHashMap<>();
        /** Guards the rest, and is held while the first shared holder waits for the file. */
        final ReentrantLock guard = new ReentrantLock();
        /** Active holders and waiters on this entry; guarded by {@link #IN_PROCESS} compute. */
        int refs;
        /** Threads that found it held by another one and wait for that, read by {@link #hasWaiter} alone. */
        final AtomicInteger waiting = new AtomicInteger();
        /** Those of them that said so, read by {@link #hasSaidItWaits} alone. */
        final AtomicInteger saidWaiting = new AtomicInteger();
        int sharedHolders;
        FileChannel sharedChannel;
        FileLock sharedLock;
    }

    private static InProcess retain(Path path) {
        return IN_PROCESS.compute(path, (p, existing) -> {
            var entry = existing != null ? existing : new InProcess();
            entry.refs++;
            return entry;
        });
    }

    private static void releaseRef(Path path) {
        IN_PROCESS.computeIfPresent(path, (p, existing) -> --existing.refs == 0 ? null : existing);
    }

    /** Whether a thread of this process found the lock on {@code path} held by another one and waits (for tests). */
    static boolean hasWaiter(Path path) {
        var entry = IN_PROCESS.get(key(path).path());
        return entry != null && entry.waiting.get() > 0;
    }

    /** Whether such a thread has waited long enough to say so, and did (for tests). */
    static boolean hasSaidItWaits(Path path) {
        var entry = IN_PROCESS.get(key(path).path());
        return entry != null && entry.saidWaiting.get() > 0;
    }

    /** Number of lock files currently tracked in {@link #IN_PROCESS} (for tests). */
    static int inProcessEntries() {
        return IN_PROCESS.size();
    }

    private final Path keyPath;
    private final InProcess entry;
    /** The thread that took it shared, or null for an exclusive holder. */
    private final Thread sharedTaker;
    private final FileChannel channel;
    private final FileLock lock;
    /** Non-null for a shared holder, which leaves the file to the last of them. */
    private final InProcess shared;
    private final boolean waited;
    private boolean closed;

    private HostLock(Path keyPath, InProcess entry, Thread sharedTaker, FileChannel channel, FileLock lock,
                     InProcess shared, boolean waited) {
        this.keyPath = keyPath;
        this.entry = entry;
        this.sharedTaker = sharedTaker;
        this.channel = channel;
        this.lock = lock;
        this.shared = shared;
        this.waited = waited;
    }

    /**
     * Whether another holder, a thread of this process or another process, had the lock when this
     * one asked for it. A caller whose work another holder may have done meanwhile re-checks
     * only then, so an uncontended lock costs it nothing.
     */
    public boolean waited() {
        return waited;
    }

    /**
     * Wait for the lock, at most {@link #TIMEOUT}.
     *
     * @param activity what the holder is doing, for messages: "managing the VM"
     * @param log      where to say that another process holds the lock and this one waits
     * @throws HostLockException if the lock cannot be taken in time or at all
     */
    public static HostLock acquire(Path lockFile, String activity, Consumer<String> log) {
        return acquire(lockFile, activity, log, TIMEOUT, null);
    }

    /** As {@link #acquire}, with a wait appropriate to a longer-running operation. */
    public static HostLock acquire(Path lockFile, String activity, Consumer<String> log, Duration timeout) {
        return acquire(lockFile, activity, log, timeout, null);
    }

    /**
     * As {@link #acquire}, but where the file cannot be locked at all -- a home on NFS without
     * lockd, a read-only or odd filesystem -- warn once and go on holding only the in-process
     * lock, rather than fail. For a caller with a backstop of its own when processes do collide.
     * A holder that never lets go still times the wait out: only an unusable file degrades.
     *
     * @param warn where to say, once per file and process, that the file lock is not held
     */
    public static HostLock acquireOrDegrade(Path lockFile, String activity, Consumer<String> log,
                                            Consumer<String> warn) {
        return acquire(lockFile, activity, log, TIMEOUT, warn);
    }

    /** As {@link #acquireOrDegrade}, waiting at most {@code timeout}. */
    public static HostLock acquireOrDegrade(Path lockFile, String activity, Consumer<String> log,
                                            Consumer<String> warn, Duration timeout) {
        return acquire(lockFile, activity, log, timeout, warn);
    }

    /**
     * As {@link #acquireOrDegrade}, but shared: held off only while the lock is held exclusively,
     * and holding off only those who want it exclusively. Closing it twice is harmless.
     *
     * @throws IllegalStateException if this thread holds it exclusively, as {@link #acquire} does
     *                               for any lock this thread already holds
     */
    public static HostLock acquireShared(Path lockFile, String activity, Consumer<String> log,
                                         Consumer<String> warn) {
        return acquireShared(lockFile, activity, log, warn, TIMEOUT);
    }

    /** As above, waiting at most {@code timeout}: {@link Duration#ZERO} takes it only if free now. */
    public static HostLock acquireShared(Path lockFile, String activity, Consumer<String> log,
                                         Consumer<String> warn, Duration timeout) {
        var key = key(lockFile);
        var inProcess = retain(key.path());
        boolean handedOff = false;
        try {
            // A downgrade would open a second channel, whose close drops the exclusive fcntl lock
            if (inProcess.exclusiveHolder == Thread.currentThread()) {
                throw new IllegalStateException("Lock " + lockFile + " is already held by this thread");
            }
            long deadline = System.nanoTime() + timeout.toNanos();
            var readLock = inProcess.threads.asReadLock();
            var waited = lockInProcess(inProcess, readLock, timeout, activity, log);
            if (key.unusable() != null) {
                var lock = degraded(key.path(), inProcess, true, lockFile, activity, warn, key.unusable(), waited);
                handedOff = true;
                return lock;
            }
            try {
                // Bounded by the same deadline: another thread may be waiting for the file under it
                waited |= lockInProcess(inProcess, inProcess.guard, Duration.ofNanos(Math.max(0, deadline - System.nanoTime())), activity, null);
            } catch (RuntimeException e) {
                readLock.unlock();
                throw e;
            }
            try {
                if (inProcess.sharedHolders == 0) {
                    try {
                        var locked = open(key.path(), true, activity, log, deadline);
                        inProcess.sharedChannel = locked.channel();
                        inProcess.sharedLock = locked.lock();
                        waited |= locked.waited();
                    } catch (IOException e) {
                        var lock = degraded(key.path(), inProcess, true, lockFile, activity, warn, e, waited);
                        handedOff = true;
                        return lock;
                    } catch (RuntimeException e) {
                        readLock.unlock();
                        throw e;
                    }
                }
                inProcess.sharedHolders++;
            } finally {
                inProcess.guard.unlock();
            }
            var lock = new HostLock(key.path(), inProcess, holdingShared(inProcess), null, null, inProcess, waited);
            handedOff = true;
            return lock;
        } finally {
            if (!handedOff) releaseRef(key.path());
        }
    }

    /**
     * The names, without {@code .lock}, of the lock files directly in {@code directory} that are
     * held right now, by this process or another. Each free one is taken for an instant to tell, so
     * whoever asks for it without waiting in that instant finds it held. A file that cannot be
     * locked at all counts as free.
     */
    public static List<String> heldIn(Path directory) throws IOException {
        if (!Files.isDirectory(directory)) return List.of();
        var held = new ArrayList<String>();
        try (var files = Files.newDirectoryStream(directory, "*" + SUFFIX)) {
            for (var file : files) {
                var name = file.getFileName().toString();
                try (var ignored = acquireOrDegrade(file, "using " + name, waiting -> {}, unusable -> {}, Duration.ZERO)) {
                    // Free
                } catch (HostLockException | IllegalStateException e) {
                    held.add(name.substring(0, name.length() - SUFFIX.length()));
                }
            }
        } catch (DirectoryIteratorException e) {
            throw e.getCause();
        }
        held.sort(null);
        return held;
    }

    private static final String SUFFIX = ".lock";

    private record Key(Path path, IOException unusable) {}

    /**
     * Whether {@code file} is one of isx's lock files, by its name and by being empty: a lock file
     * holds nothing, so a package manager's {@code yarn.lock} is not taken for one. What deletes a
     * directory of isx's leaves them, since deleting one that is held lets the next process lock a
     * new file of the same name (#3702). {@link #key} refuses any other name, so no list of
     * lock files has to be kept.
     */
    public static boolean isLockFile(Path file, BasicFileAttributes attributes) {
        return attributes.isRegularFile() && attributes.size() == 0 && isLockName(file);
    }

    /** {@code lock} alone is what {@code SessionStore} names a sign-in account's. */
    private static boolean isLockName(Path file) {
        var name = file.getFileName().toString();
        return name.endsWith(SUFFIX) || name.equals("lock");
    }

    /**
     * Refuses a lock file an instance's name could meet (#3798): right in {@link Environment#lockDir()}
     * the lock of an instance is {@code <instance>.lock}, and no instance name starts with a dot.
     */
    private static void requireApartFromInstances(Path lockFile) {
        if (Environment.lockDir().equals(lockFile.getParent()) && !lockFile.getFileName().toString().startsWith(".")) {
            throw new IllegalArgumentException(lockFile + " is the lock file of an instance of that name;"
                    + " start isx's own with a dot or put it in a subdirectory");
        }
    }

    private static Key key(Path lockFile) {
        requireApartFromInstances(lockFile);
        if (!isLockName(lockFile)) {
            throw new IllegalArgumentException(lockFile + " does not end in " + SUFFIX
                    + ", so 'isx clean' would delete it while it is held");
        }
        try {
            // fcntl locks a file, not a path: two spellings of one directory must share a lock
            OwnDirectory.create(lockFile.getParent());
            return new Key(lockFile.getParent().toRealPath().resolve(lockFile.getFileName()), null);
        } catch (IOException e) {
            return new Key(lockFile.toAbsolutePath().normalize(), e);
        }
    }

    /**
     * @param log where to say that another thread holds it and this one waits, or null for a lock
     *            held only while another thread waits for the file, which says so itself
     * @return whether another thread held it
     */
    private static boolean lockInProcess(InProcess entry, Lock lock, Duration timeout, String activity, Consumer<String> log) {
        if (lock.tryLock()) return false;
        if (timeout.isZero() || timeout.isNegative()) throw timedOut("operation", activity);
        long deadline = System.nanoTime() + timeout.toNanos();
        entry.waiting.incrementAndGet();
        boolean said = false;
        try {
            // A thread's wait can be as long as another process's, so the TUI or isx mcp says so
            // too, once it is not one of the brief ones between threads, which some callers warn of
            if (log != null && !lock.tryLock(Math.min(IN_PROCESS_QUIET_NANOS, timeout.toNanos()), TimeUnit.NANOSECONDS)) {
                log.accept("Another isx operation is " + activity + " — waiting...");
                said = true;
                entry.saidWaiting.incrementAndGet();
            } else if (log != null) {
                return true;
            }
            if (!lock.tryLock(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
                throw timedOut("operation", activity);
            }
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new HostLockException("Interrupted waiting for another isx operation " + activity, e);
        } finally {
            if (said) entry.saidWaiting.decrementAndGet();
            entry.waiting.decrementAndGet();
        }
    }

    /** How long a thread waits for another of its process before saying so. */
    private static final long IN_PROCESS_QUIET_NANOS = TimeUnit.MILLISECONDS.toNanos(500);

    /** @param degradeWarn non-null to degrade rather than fail on an unusable file */
    static HostLock acquire(Path lockFile, String activity, Consumer<String> log, Duration timeout,
                            Consumer<String> degradeWarn) {
        var degrade = degradeWarn != null;
        var key = key(lockFile);
        var unusable = key.unusable();
        if (unusable != null && !degrade) {
            throw new HostLockException("Failed to lock " + lockFile + ": " + unusable.getMessage(), unusable);
        }
        var entry = retain(key.path());
        boolean handedOff = false;
        try {
            if (entry.exclusiveHolder == Thread.currentThread() || entry.sharedBy.containsKey(Thread.currentThread())) {
                throw new IllegalStateException("Lock " + lockFile + " is already held by this thread");
            }
            long deadline = System.nanoTime() + timeout.toNanos();
            var inProcess = entry.threads.asWriteLock();
            var waited = lockInProcess(entry, inProcess, timeout, activity, log);
            if (unusable != null) {
                var lock = degraded(key.path(), entry, false, lockFile, activity, degradeWarn, unusable, waited);
                handedOff = true;
                return lock;
            }
            try {
                var locked = open(key.path(), false, activity, log, deadline);
                entry.exclusiveHolder = Thread.currentThread();
                var lock = new HostLock(key.path(), entry, null, locked.channel(), locked.lock(), null, waited || locked.waited());
                handedOff = true;
                return lock;
            } catch (IOException e) {
                if (degrade) {
                    var lock = degraded(key.path(), entry, false, lockFile, activity, degradeWarn, e, waited);
                    handedOff = true;
                    return lock;
                }
                inProcess.unlock();
                throw new HostLockException("Failed to lock " + lockFile + ": " + e.getMessage(), e);
            } catch (RuntimeException e) {
                inProcess.unlock();
                throw e;
            }
        } finally {
            if (!handedOff) releaseRef(key.path());
        }
    }

    static final int MAX_WARNED_UNUSABLE = 256;

    private static final Map<Path, Boolean> WARNED_UNUSABLE =
            new LinkedHashMap<>(32, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Path, Boolean> eldest) {
                    return size() > MAX_WARNED_UNUSABLE;
                }
            };

    private static boolean recordWarnedUnusable(Path path) {
        synchronized (WARNED_UNUSABLE) {
            return WARNED_UNUSABLE.put(path, Boolean.TRUE) == null;
        }
    }

    static int warnedUnusableCount() {
        synchronized (WARNED_UNUSABLE) {
            return WARNED_UNUSABLE.size();
        }
    }

    private static HostLock degraded(Path keyPath, InProcess entry, boolean shared, Path lockFile, String activity,
                                     Consumer<String> warn, IOException cause, boolean waited) {
        // Once per file and process (bounded LRU): a TUI would otherwise repeat it on every action
        if (recordWarnedUnusable(lockFile.toAbsolutePath().normalize())) {
            warn.accept("Cannot lock " + lockFile + " (" + cause.getMessage()
                    + "); going on without it, so isx processes " + activity
                    + " at the same time are not held off each other.");
        }
        // A degraded shared holder holds no file lock, so it has nothing to leave to the others
        if (!shared) entry.exclusiveHolder = Thread.currentThread();
        return new HostLock(keyPath, entry, shared ? holdingShared(entry) : null, null, null, null, waited);
    }

    /** Notes that this thread holds {@code entry} shared once more, and returns the thread. */
    private static Thread holdingShared(InProcess entry) {
        entry.sharedBy.merge(Thread.currentThread(), 1, Integer::sum);
        return Thread.currentThread();
    }

    private record Locked(FileChannel channel, FileLock lock, boolean waited) {}

    /** Opens the file and waits for its lock; a shared one needs the channel readable. */
    private static Locked open(Path file, boolean shared, String activity, Consumer<String> log,
                               long deadline) throws IOException {
        var channel = shared
                ? FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.READ, StandardOpenOption.WRITE)
                : FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            var lock = channel.tryLock(0, Long.MAX_VALUE, shared);
            if (lock != null) return new Locked(channel, lock, false);
            return new Locked(channel, waitForFile(channel, shared, activity, log, deadline), true);
        } catch (IOException | RuntimeException e) {
            channel.close();
            throw e;
        }
    }

    /**
     * Waits for a file lock another process holds: blocked in the kernel, so it is taken the
     * moment the holder lets go. Where the kernel refuses that wait, it tries once after a pause
     * and then blocks again, since a waiter that only polled would lose every release to the
     * waiters the kernel wakes.
     */
    private static FileLock waitForFile(FileChannel channel, boolean shared, String activity,
                                        Consumer<String> log, long deadline) throws IOException {
        if (System.nanoTime() >= deadline) throw timedOut("process", activity);
        log.accept("Another isx process is " + activity + " — waiting...");
        long pause = FileLocks.firstPause();
        while (true) {
            try {
                return blockForFile(channel, shared, activity, deadline);
            } catch (KernelRefusedWait e) {
                var lock = tryAfterPause(channel, shared, activity, deadline, pause);
                if (lock != null) return lock;
                pause = FileLocks.nextPause(pause);
            }
        }
    }

    /** The kernel would not block: {@code EDEADLK} for a cycle it counts per process ({@link FileLocks}). */
    private static final class KernelRefusedWait extends Exception {
        KernelRefusedWait(IOException cause) {
            super(cause);
        }
    }

    /**
     * Blocks in {@code fcntl(F_SETLKW)} until the lock is free, on a platform thread of its own,
     * while the caller waits for it until the deadline or an interrupt and then closes the
     * channel, which wakes the blocked call. A virtual thread cannot block there itself: its
     * call is never woken, and the close waits for it forever.
     * Closing a channel drops every {@code fcntl} lock this process holds on the file, which is
     * none: only one thread of the process opens it at a time.
     */
    private static FileLock blockForFile(FileChannel channel, boolean shared, String activity,
                                         long deadline) throws IOException, KernelRefusedWait {
        var taken = new CompletableFuture<FileLock>();
        var blocked = Thread.ofPlatform().daemon().name("host-lock-wait").start(() -> {
            try {
                taken.complete(channel.lock(0, Long.MAX_VALUE, shared));
            } catch (Throwable e) {
                taken.completeExceptionally(e);
            }
        });
        try {
            return taken.get(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        } catch (TimeoutException e) {
            // A lock taken at the deadline goes with the channel
            stop(channel, blocked);
            throw timedOut("process", activity);
        } catch (InterruptedException e) {
            stop(channel, blocked);
            Thread.currentThread().interrupt();
            throw new HostLockException("Interrupted waiting for another isx process " + activity, e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof IOException refused) throw new KernelRefusedWait(refused);
            if (e.getCause() instanceof RuntimeException r) throw r;
            throw new IllegalStateException(e.getCause());
        }
    }

    /** Ends a blocked wait, and waits for its thread, so no wait outlives the caller's. */
    private static void stop(FileChannel channel, Thread blocked) {
        try { channel.close(); } catch (IOException ignored) {}
        var interrupted = false;
        while (true) {
            try {
                blocked.join();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    /** Tries for the lock once after a pause, where the kernel would not block for it. */
    private static FileLock tryAfterPause(FileChannel channel, boolean shared, String activity,
                                          long deadline, long pauseMillis) throws IOException {
        long left = deadline - System.nanoTime();
        if (left <= 0) throw timedOut("process", activity);
        try {
            var lock = FileLocks.tryAfter(channel, shared, Math.min(pauseMillis, TimeUnit.NANOSECONDS.toMillis(left) + 1));
            if (lock != null || System.nanoTime() < deadline) return lock;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new HostLockException("Interrupted waiting for another isx process " + activity, e);
        }
        throw timedOut("process", activity);
    }

    /** @param who "process" when another process holds the file, "operation" when another thread holds the lock */
    private static HostLockException timedOut(String who, String activity) {
        return new HostLockException("Timed out waiting for another isx " + who + " " + activity + ".");
    }

    /**
     * The lock, for work that goes on holding it on another thread: whoever closes the returned one,
     * on any thread, releases it, and closing this one no longer does anything. It is held
     * throughout, so a waiter never gets it in between, as it would if the other thread acquired it
     * anew. A nested acquire by that work is not refused at once but times out.
     *
     * @throws IllegalStateException for a lock already closed, or a shared one
     */
    public synchronized HostLock handOver() {
        if (closed || sharedTaker != null) throw new IllegalStateException("Only a held exclusive lock can be handed over");
        closed = true;
        entry.exclusiveHolder = null;
        return new HostLock(keyPath, entry, null, channel, lock, null, waited);
    }

    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        try {
            if (shared != null) {
                shared.guard.lock();
                try {
                    if (--shared.sharedHolders == 0) {
                        release(shared.sharedLock, shared.sharedChannel);
                        shared.sharedLock = null;
                        shared.sharedChannel = null;
                    }
                } finally {
                    shared.guard.unlock();
                }
            }
            // Both null when degraded to the in-process lock alone, or shared
            release(lock, channel);
        } finally {
            try {
                if (sharedTaker != null) {
                    entry.sharedBy.computeIfPresent(sharedTaker, (thread, holds) -> holds == 1 ? null : holds - 1);
                    entry.threads.asReadLock().unlock();
                } else {
                    // Before the unlock, or it could clear the next holder's
                    entry.exclusiveHolder = null;
                    entry.threads.asWriteLock().unlock();
                }
            } finally {
                releaseRef(keyPath);
            }
        }
    }

    private static void release(FileLock lock, FileChannel channel) {
        if (lock != null) try { lock.release(); } catch (IOException ignored) {}
        if (channel != null) try { channel.close(); } catch (IOException ignored) {}
    }

    public static final class HostLockException extends RuntimeException {
        HostLockException(String message) {
            super(message);
        }

        HostLockException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
