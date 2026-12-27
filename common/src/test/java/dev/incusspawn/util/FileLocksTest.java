package dev.incusspawn.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FileLocksTest {

    @TempDir
    Path tmp;

    /**
     * While a thread of this process waits in {@code F_SETLKW} for a lock another process holds, as
     * {@link HostLock} now does, the kernel counts this whole process as waiting. That process's
     * blocking wait for a lock another thread here holds then closes a cycle, and the kernel
     * refuses it with {@code EDEADLK}, though nothing here waits for that thread.
     */
    @Test
    @EnabledOnOs(OS.LINUX) // /proc/locks shows when the wait is in the kernel
    void aWaitTheKernelRefusesAsADeadlockGoesOnUntilTheLockIsFree() throws Exception {
        var a = tmp.resolve("a.lock");
        var b = tmp.resolve("b.lock");
        var child = other(a, b);
        try (var out = new BufferedReader(new InputStreamReader(child.getInputStream()));
             var in = new PrintWriter(child.getOutputStream(), true);
             var holdA = FileChannel.open(a, StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             var waitB = FileChannel.open(b, StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
            var heldA = holdA.tryLock();
            assertNotNull(heldA);
            in.println("hold b");
            assertEquals("holding b", out.readLine());
            // This process now waits for b, which the other holds
            var waiter = Thread.ofPlatform().start(() -> {
                try (var lock = waitB.lock()) {
                    // taken once the other lets go of b
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            // Blocked in the kernel, which /proc/locks lists with "->" and this process's pid
            var pid = " " + ProcessHandle.current().pid() + " ";
            assertTrue(Eventually.holdsWithin(java.time.Duration.ofSeconds(10), () -> Files.readAllLines(Path.of("/proc/locks"))
                    .stream().anyMatch(line -> line.contains("->") && line.contains(pid))), "this process never waited for b");
            in.println("lock a");
            // The kernel refused the blocking wait, or it could not have waited here
            assertEquals("refused", out.readLine(), "the kernel let the other process block on a");
            // Let go of a only once the kernel has refused FileLocks.lock twice, which it goes on
            // doing while this process still waits for b: the lock must get past refusals, not find a free
            assertEquals("refused twice", out.readLine());
            heldA.release();
            assertEquals("locked a", out.readLine());
            in.println("release");
            waiter.join(TimeUnit.SECONDS.toMillis(10));
        } finally {
            child.destroyForcibly();
            child.waitFor(10, TimeUnit.SECONDS);
        }
    }

    /**
     * Another process: on {@code hold b} it takes b and says so; on {@code lock a} it first tries a
     * plain blocking lock of a, which the kernel refuses, then {@link FileLocks#lock}, on a channel
     * that says when the kernel refused that one's blocking call twice.
     */
    private Process other(Path a, Path b) throws Exception {
        var source = tmp.resolve("Other.java");
        Files.writeString(source, """
                import java.io.*;
                import java.nio.channels.FileChannel;
                import java.nio.file.*;
                public class Other {
                    public static void main(String[] args) throws Exception {
                        var in = new BufferedReader(new InputStreamReader(System.in));
                        try (var b = FileChannel.open(Path.of(args[1]), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                             var a = FileChannel.open(Path.of(args[0]), StandardOpenOption.CREATE, StandardOpenOption.WRITE)) {
                            in.readLine();
                            var heldB = b.lock();
                            System.out.println("holding b");
                            in.readLine();
                            try {
                                a.lock().release();
                                System.out.println("not refused");
                            } catch (IOException e) {
                                System.out.println("refused");
                            }
                            var refusals = new java.util.concurrent.atomic.AtomicInteger();
                            var watched = org.mockito.Mockito.mock(FileChannel.class, call -> {
                                try {
                                    return call.getMethod().invoke(a, call.getArguments());
                                } catch (java.lang.reflect.InvocationTargetException e) {
                                    if (call.getMethod().getName().equals("lock") && refusals.incrementAndGet() == 2) {
                                        System.out.println("refused twice");
                                    }
                                    throw e.getCause();
                                }
                            });
                            try (var heldA = dev.incusspawn.util.FileLocks.lock(watched, false)) {
                                System.out.println("locked a");
                                in.readLine();
                            }
                            heldB.release();
                        }
                    }
                }
                """);
        var command = List.of(ProcessHandle.current().info().command().orElse("java"),
                "--class-path", System.getProperty("java.class.path"), source.toString(), a.toString(), b.toString());
        // stderr apart: the JVM reports JAVA_TOOL_OPTIONS and the like there
        return new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
    }
}
