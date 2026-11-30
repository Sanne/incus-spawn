package dev.incusspawn.tui;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class FlockInstanceLockManagerTest {

    @TempDir
    Path lockDir;

    @Test
    void acquireAndRelease() {
        var mgr = new FlockInstanceLockManager(lockDir);
        var lock = mgr.tryAcquire("test-instance", "stopping");
        assertTrue(lock.isPresent());
        assertFalse(mgr.isHeldByOther("test-instance"));
        lock.get().close();
        assertFalse(mgr.isHeldByOther("test-instance"));
    }

    @Test
    void doubleAcquireSameInstanceFails() {
        var mgr = new FlockInstanceLockManager(lockDir);
        var lock1 = mgr.tryAcquire("test-instance", "stopping");
        assertTrue(lock1.isPresent());
        var lock2 = mgr.tryAcquire("test-instance", "deleting");
        assertTrue(lock2.isEmpty());
        lock1.get().close();
    }

    @Test
    void differentInstancesIndependent() {
        var mgr = new FlockInstanceLockManager(lockDir);
        var lock1 = mgr.tryAcquire("instance-a", "stopping");
        var lock2 = mgr.tryAcquire("instance-b", "stopping");
        assertTrue(lock1.isPresent());
        assertTrue(lock2.isPresent());
        lock1.get().close();
        lock2.get().close();
    }

    @Test
    void isHeldByOtherWhenNoLockFile() {
        var mgr = new FlockInstanceLockManager(lockDir);
        assertFalse(mgr.isHeldByOther("nonexistent"));
    }

    @Test
    void isHeldByOtherAfterRelease() {
        var mgr = new FlockInstanceLockManager(lockDir);
        var lock = mgr.tryAcquire("test-instance", "stopping");
        assertTrue(lock.isPresent());
        lock.get().close();
        assertFalse(mgr.isHeldByOther("test-instance"));
    }

    @Test
    void closeIsIdempotent() {
        var mgr = new FlockInstanceLockManager(lockDir);
        var lock = mgr.tryAcquire("test-instance", "stopping");
        assertTrue(lock.isPresent());
        lock.get().close();
        assertDoesNotThrow(() -> lock.get().close());
    }

    @Test
    void reacquireAfterRelease() {
        var mgr = new FlockInstanceLockManager(lockDir);
        var lock1 = mgr.tryAcquire("test-instance", "stopping");
        assertTrue(lock1.isPresent());
        lock1.get().close();
        var lock2 = mgr.tryAcquire("test-instance", "deleting");
        assertTrue(lock2.isPresent());
        lock2.get().close();
    }

    @Test
    void crossProcessContention() throws Exception {
        var javaCmd = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var mgr = new FlockInstanceLockManager(lockDir);
        var lock = mgr.tryAcquire("contested", "stopping");
        assertTrue(lock.isPresent());

        // Spawn a child process that tries to acquire the same lock
        var pb = new ProcessBuilder(javaCmd, "-cp",
                System.getProperty("java.class.path"),
                "dev.incusspawn.tui.FlockInstanceLockManagerTest$LockProbe",
                lockDir.toString(), "contested");
        pb.redirectErrorStream(true);
        var proc = pb.start();
        var output = new String(proc.getInputStream().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).strip();
        int exitCode = proc.waitFor();

        // Child should fail to acquire (exit code 1)
        assertEquals(1, exitCode, "Child should fail to acquire held lock. Output: " + output);

        lock.get().close();

        // Now the child should succeed
        var pb2 = new ProcessBuilder(javaCmd, "-cp",
                System.getProperty("java.class.path"),
                "dev.incusspawn.tui.FlockInstanceLockManagerTest$LockProbe",
                lockDir.toString(), "contested");
        pb2.redirectErrorStream(true);
        var proc2 = pb2.start();
        proc2.getInputStream().readAllBytes();
        assertEquals(0, proc2.waitFor(), "Child should succeed after lock release");
    }

    @Test
    void lockFileDeletedAfterRelease() {
        var mgr = new FlockInstanceLockManager(lockDir);
        var lock = mgr.tryAcquire("cleanup-test", "stopping");
        assertTrue(lock.isPresent());
        assertTrue(Files.exists(lockDir.resolve("cleanup-test.lock")));
        lock.get().close();
        assertFalse(Files.exists(lockDir.resolve("cleanup-test.lock")),
                "Per-instance lock file should be deleted after release");
        assertTrue(Files.exists(lockDir.resolve(".global.lock")),
                "Global lock file should persist");
    }

    @Test
    void releaseStillReleasesLockWhenGlobalLockFails() {
        var mgr = new FlockInstanceLockManager(lockDir);
        var lock = mgr.tryAcquire("broken-global", "stopping");
        assertTrue(lock.isPresent());
        // An interrupt makes the global FileChannel.lock() throw ClosedByInterruptException,
        // so withGlobalLock fails before the release action runs.
        Thread.currentThread().interrupt();
        try {
            lock.get().close();
        } finally {
            Thread.interrupted();
        }
        // In one JVM a lock this process still holds makes tryLock throw
        // OverlappingFileLockException, so a leaked lock fails this acquire.
        var other = new FlockInstanceLockManager(lockDir);
        var reacquired = other.tryAcquire("broken-global", "reacquire");
        assertTrue(reacquired.isPresent(),
                "The instance's file lock and channel must be released even when the global lock fails");
        reacquired.get().close();
    }

    @Test
    void acquireWorksAfterInterruptedRelease() {
        var mgr = new FlockInstanceLockManager(lockDir);
        var lock = mgr.tryAcquire("interrupted", "stopping");
        assertTrue(lock.isPresent());
        // The interrupt closes the cached global channel inside lock().
        Thread.currentThread().interrupt();
        try {
            lock.get().close();
        } finally {
            Thread.interrupted();
        }
        var next = mgr.tryAcquire("other", "stopping");
        assertTrue(next.isPresent(), "A closed global channel must be reopened");
        assertFalse(mgr.isHeldByOther("interrupted"));
        next.get().close();
    }

    @Test
    void doubleClosingAStaleHandleDoesNotReleaseAReacquiredLock() {
        var mgr = new FlockInstanceLockManager(lockDir);
        var first = mgr.tryAcquire("reused", "op1").orElseThrow();
        first.close();

        var second = mgr.tryAcquire("reused", "op2").orElseThrow();
        // Closing the stale first handle again must not release the second holder's lock.
        first.close();
        assertTrue(mgr.tryAcquire("reused", "op3").isEmpty(),
                "second lock must still be held after stale handle is closed again");
        assertTrue(Files.exists(lockDir.resolve("reused.lock")),
                "second lock file must not be deleted by stale handle close");
        second.close();
    }

    @Test
    void isHeldByOtherDoesNotCreateMissingLockDirOrGlobalLock() {
        var absentDir = lockDir.resolve("does-not-exist");
        var mgr = new FlockInstanceLockManager(absentDir);

        assertFalse(mgr.isHeldByOther("some-instance"));
        assertFalse(Files.exists(absentDir), "read-only check must not create lockDir");
        assertFalse(Files.exists(absentDir.resolve(".global.lock")),
                "read-only check must not create .global.lock");
    }

    /** Helper main class for cross-process lock testing. */
    public static class LockProbe {
        public static void main(String[] args) {
            var dir = Path.of(args[0]);
            var name = args[1];
            var mgr = new FlockInstanceLockManager(dir);
            var lock = mgr.tryAcquire(name, "probe");
            if (lock.isEmpty()) {
                System.exit(1);
            }
            lock.get().close();
            System.exit(0);
        }
    }
}
