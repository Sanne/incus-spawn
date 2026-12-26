package dev.incusspawn.tui;

import dev.incusspawn.Environment;
import dev.incusspawn.command.IsolatedHome;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.proxy.CertificateAuthority;
import dev.incusspawn.ssh.SshKeyManager;
import dev.incusspawn.util.Eventually;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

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

    /** The lock a save of config.yaml takes lies beside the instances' own (#3775). */
    @Test
    @org.junit.jupiter.api.extension.ExtendWith(dev.incusspawn.command.IsolatedHome.class)
    void anInstanceNamedConfigDoesNotHoldOffASaveOfConfigYaml() {
        try (var held = new FlockInstanceLockManager().tryAcquire("config", "deleting").orElseThrow()) {
            var config = dev.incusspawn.config.SpawnConfig.load();
            config.setPreferredAgent("claude");
            config.save();
        }
        assertEquals("claude", dev.incusspawn.config.SpawnConfig.load().getPreferredAgent());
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

    @Test
    void acquireWakesWhenInProcessHolderReleases() throws Exception {
        var mgr = new FlockInstanceLockManager(lockDir);
        var held = mgr.tryAcquire("in-proc", "starting").orElseThrow();
        var waiting = new java.util.concurrent.CountDownLatch(1);
        var acquired = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
            try {
                return mgr.acquire("in-proc", "stopping", java.time.Duration.ofSeconds(5), waiting::countDown);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return java.util.Optional.<InstanceLockManager.LockHandle>empty();
            }
        });
        assertTrue(waiting.await(5, java.util.concurrent.TimeUnit.SECONDS), "onContended should fire");
        held.close();
        var second = acquired.get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertTrue(second.isPresent(), "waiter should acquire immediately on release");
        second.get().close();
    }

    @Test
    void acquireBlocksOnFcntlAcrossProcessesAndWakesOnRelease() throws Exception {
        var javaCmd = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var mgr = new FlockInstanceLockManager(lockDir);
        var lock = mgr.tryAcquire("cross-wait", "starting").orElseThrow();

        var pb = new ProcessBuilder(javaCmd, "-cp",
                System.getProperty("java.class.path"),
                "dev.incusspawn.tui.FlockInstanceLockManagerTest$BlockingProbe",
                lockDir.toString(), "cross-wait");
        pb.redirectErrorStream(true);
        var proc = pb.start();
        try (var reader = new java.io.BufferedReader(new java.io.InputStreamReader(proc.getInputStream()))) {
            assertEquals("waiting", reader.readLine(), "child should enter blocking wait");
            lock.close();
            assertEquals("acquired", reader.readLine(), "child should wake and acquire after release");
        }
        assertEquals(0, proc.waitFor());
    }

    /** Counts the tries, which a wait that polls makes over and over. */
    private static final class CountingLocks extends FlockInstanceLockManager {
        final AtomicInteger tries = new AtomicInteger();

        CountingLocks(Path lockDir) {
            super(lockDir);
        }

        @Override
        Optional<LockHandle> tryAcquireGated(String instanceName, String operation) {
            tries.incrementAndGet();
            return super.tryAcquireGated(instanceName, operation);
        }
    }

    /** One try before the wait is announced, one before blocking, one at the deadline; a 50 ms poll makes about ten. */
    private static void assertBlocksUntilTheDeadline(CountingLocks mgr, String name) throws Exception {
        assertTrue(mgr.acquire(name, "waiting", Duration.ofMillis(500), () -> {}).isEmpty(), "still held");
        assertTrue(mgr.tries.get() <= 4, "a wait must block, not poll, but tried " + mgr.tries.get() + " times");
    }

    @Test
    void acquireDoesNotPollForAHolderInThisProcess() throws Exception {
        var mgr = new CountingLocks(lockDir);
        var held = mgr.tryAcquire("in-proc", "starting").orElseThrow();
        mgr.tries.set(0);
        assertBlocksUntilTheDeadline(mgr, "in-proc");
        held.close();
    }

    @Test
    void acquireDoesNotPollForAHolderInAnotherProcess() throws Exception {
        var holder = startHolder("cross-proc");
        try {
            assertBlocksUntilTheDeadline(new CountingLocks(lockDir), "cross-proc");
        } finally {
            holder.destroyForcibly().waitFor();
        }
    }

    /** As after a waiter was suspended past its deadline: the instance is free by then, so it is not "in use". */
    @Test
    void anInstanceFreedByTheDeadlineIsAcquired() throws Exception {
        var mgr = new FlockInstanceLockManager(lockDir);
        var held = mgr.tryAcquire("late", "starting").orElseThrow();
        var timeout = Duration.ofMillis(100);
        var lock = mgr.acquire("late", "stopping", timeout, () -> {
            try {
                Thread.sleep(timeout.plusMillis(50));
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
            held.close();
        });
        assertTrue(lock.isPresent(), "a free instance must not be refused because the deadline passed");
        lock.get().close();
    }

    /**
     * A killed holder leaves its file in place, so the lock the kernel grants the waiter is the
     * instance's: letting it go to try again would offer the instance to every other process first.
     */
    @Test
    void aWaiterKeepsTheLockAKilledHolderLeaves() throws Exception {
        var mgr = new CountingLocks(lockDir);
        var holder = startHolder("killed");
        try {
            var acquired = CompletableFuture.supplyAsync(() -> {
                try {
                    return mgr.acquire("killed", "stopping", Duration.ofSeconds(30), () -> {});
                } catch (InterruptedException e) {
                    throw new CompletionException(e);
                }
            });
            Eventually.await("the waiter to block", () -> Thread.getAllStackTraces().keySet().stream()
                    .anyMatch(t -> t.getName().equals("instance-lock-wait")));
            assertTrue(mgr.isHeldByOther("killed"), "another process holds it, though a thread here waits for it");

            holder.destroyForcibly().waitFor();
            var lock = acquired.get(10, TimeUnit.SECONDS).orElseThrow();
            assertEquals(2, mgr.tries.get(), "the granted lock is kept, not released and tried for again");
            assertFalse(mgr.isHeldByOther("killed"), "held by this process now");
            assertEquals(1, probe("killed"), "the kept lock excludes other processes");
            lock.close();
            assertEquals(0, probe("killed"), "and is released");
        } finally {
            holder.destroyForcibly();
        }
    }

    /**
     * The locks isx takes for its CA, its SSH key pair and its SSH config lie beside the instances'
     * own (#3775). Each piece of work runs while its thread holds the instance's lock, as a destroy does.
     */
    @ParameterizedTest
    @ValueSource(strings = {"ca", "ssh-key", "ssh-config"})
    @ExtendWith(IsolatedHome.class)
    void anInstanceNamedAsOneOfIsxsLocksDoesNotHoldOffItsWork(String name) throws Exception {
        try (var held = new FlockInstanceLockManager().tryAcquire(name, "destroying").orElseThrow()) {
            CertificateAuthority.loadOrCreate();
            SshKeyManager.ensureKeyPairExists();
            assertTrue(SshKeyManager.addHostEntry(name));
            SshKeyManager.removeHostEntry(InstanceName.of(name));
        }
        assertTrue(Files.exists(Environment.sshKeyFile()), "the key pair is made");
        assertFalse(Files.readString(Environment.sshConfigFile()).contains("Host " + name), "the entry is removed");
    }

    private Process startProbe(Class<?> main, String name) throws Exception {
        return new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                System.getProperty("java.class.path"), main.getName(), lockDir.toString(), name)
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
    }

    private int probe(String name) throws Exception {
        return startProbe(LockProbe.class, name).waitFor();
    }

    /** A process that holds {@code name} until it is killed. */
    private Process startHolder(String name) throws Exception {
        var holder = startProbe(HoldingProbe.class, name);
        assertEquals("held", holder.inputReader().readLine());
        return holder;
    }

    /** Helper main class that takes the lock and keeps it until the process is killed. */
    public static class HoldingProbe {
        public static void main(String[] args) throws Exception {
            new FlockInstanceLockManager(Path.of(args[0])).tryAcquire(args[1], "holding").orElseThrow();
            System.out.println("held");
            System.out.flush();
            // Ends with the test's process too, whose end of the pipe closes
            System.in.read();
        }
    }

    /** Helper main class for cross-process blocking acquire testing. */
    public static class BlockingProbe {
        public static void main(String[] args) throws Exception {
            var dir = Path.of(args[0]);
            var name = args[1];
            var mgr = new FlockInstanceLockManager(dir);
            var lock = mgr.acquire(name, "probe", java.time.Duration.ofSeconds(10), () -> {
                System.out.println("waiting");
                System.out.flush();
            });
            if (lock.isEmpty()) System.exit(1);
            System.out.println("acquired");
            System.out.flush();
            lock.get().close();
            System.exit(0);
        }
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
