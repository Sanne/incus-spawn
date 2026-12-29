package dev.incusspawn.vm;

import dev.incusspawn.util.ShellGate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The appliance agent's {@code btrfs-settle} runs detached, and the next delete's
 * {@code btrfs-skip-drop-accounting} must wait for it until its rescan has started, since that
 * delete's drop would cancel it (#2436). Runs the agent itself, with a stand-in {@code btrfs} whose
 * cleaner wait ends when the test says, its pool mount and lock directory moved into a temporary directory, so
 * no real pool is written: it never runs as root. Needs util-linux's {@code flock}, which the appliance installs;
 * skipped where there is none, such as on a Mac.
 */
class IsxAgentPoolLockTest {

    private static final Path AGENT = Path.of("../appliance/root/usr/local/sbin/isx-agent");

    @TempDir
    Path dir;

    @Test
    void aDeleteWaitsForTheDetachedSettleUntilItsRescanHasStarted() throws Exception {
        assumeTrue(hasUtilLinuxFlock(), "needs util-linux flock");
        // As root, the agent could write a real btrfs filesystem's threshold: its lookup takes the
        // btrfs mount holding the temporary directory, which on a btrfs root is the host's own
        assumeFalse("root".equals(System.getProperty("user.name")), "not as root");
        var agent = dir.resolve("isx-agent");
        var original = Files.readString(AGENT);
        var script = original
                .replace("POOL_MOUNT_PREFIX=/var/lib/incus/storage-pools\n", "POOL_MOUNT_PREFIX=" + dir.resolve("pools") + "\n")
                .replace("LOCK_DIR=/run/isx-agent\n", "LOCK_DIR=" + dir.resolve("locks") + "\n");
        assertTrue(script.contains("POOL_MOUNT_PREFIX=" + dir.resolve("pools")), "the agent's POOL_MOUNT_PREFIX line moved");
        // An agent with no lock at all fails below, on what it answers
        if (original.contains("LOCK_DIR=")) {
            assertTrue(script.contains("LOCK_DIR=" + dir.resolve("locks")), "the agent's LOCK_DIR line moved");
        }
        Files.writeString(agent, script);
        var bin = Files.createDirectories(dir.resolve("bin"));
        var log = dir.resolve("btrfs.log");
        Files.writeString(bin.resolve("btrfs"), """
                #!/bin/sh
                echo "$*" >> '%s'
                case "$1 $2" in "subvolume sync") read -r _ < '%s' ;; esac
                exit 0
                """.formatted(log, dir.resolve("cleaner")));
        Files.setPosixFilePermissions(bin.resolve("btrfs"), PosixFilePermissions.fromString("rwxr-xr-x"));

        try (var cleaner = new ShellGate(dir.resolve("cleaner"))) {
            assertEquals("started", ask(agent, bin, "btrfs-settle isx-test-pool 3"));
            long start = System.nanoTime();
            // The settle is in its cleaner wait: no rescan runs yet, and the lock says so
            assertEquals("error: settle running", ask(agent, bin, "btrfs-skip-drop-accounting isx-test-pool previous"));
            long waited = System.nanoTime() - start;
            assertTrue(waited >= Duration.ofMillis(1500).toNanos() && waited < Duration.ofMillis(4500).toNanos(),
                    "waited within the host's 5 s reply timeout: " + Duration.ofNanos(waited));
            cleaner.open();
            // Once the settle is through its last step, the lock is free and the verb goes on to the pool,
            // which has no qgroups (whether the settle rescans depends on the filesystem its directory is on)
            dev.incusspawn.util.Eventually.await("the settle to finish",
                    () -> Files.exists(log) && Files.readString(log).split("filesystem sync", -1).length >= 3);
            assertEquals("error: no qgroups", dev.incusspawn.util.Eventually.poll("the settle to let go of the lock", () -> {
                var answer = ask(agent, bin, "btrfs-skip-drop-accounting isx-test-pool previous");
                return answer.equals("error: settle running") ? null : answer;
            }));
        }
    }

    @Test
    void aDetachedSettleThatCannotTakeTheLockOnlyPutsTheThresholdBack() throws Exception {
        assumeTrue(hasUtilLinuxFlock(), "needs util-linux flock");
        assumeFalse("root".equals(System.getProperty("user.name")), "not as root");
        var lockDir = Files.createDirectories(dir.resolve("locks"));
        // The lookup finds no filesystem UUID under the moved sysfs, so the UUID in the path is empty
        var sysfs = dir.resolve("sysfs");
        var threshold = Files.createDirectories(sysfs.resolve("qgroups")).resolve("drop_subtree_threshold");
        Files.writeString(threshold, "0\n");
        var agent = dir.resolve("isx-agent");
        var script = Files.readString(AGENT)
                .replace("/sys/fs/btrfs/", sysfs + "/")
                .replace("POOL_MOUNT_PREFIX=/var/lib/incus/storage-pools\n", "POOL_MOUNT_PREFIX=" + dir.resolve("pools") + "\n")
                .replace("LOCK_DIR=/run/isx-agent\n", "LOCK_DIR=" + lockDir + "\n")
                .replace("flock -w 3 9", "flock -w 0.1 9")
                .replace("flock -w 300 9", "flock -w 0.2 9");
        assertTrue(script.contains("LOCK_DIR=" + lockDir), "the agent's LOCK_DIR line moved");
        assertTrue(script.contains("flock -w 0.1 9"), "the agent's 3 s flock moved");
        assertTrue(script.contains("flock -w 0.2 9"), "the agent's 300 s flock moved");
        Files.writeString(agent, script);
        var bin = Files.createDirectories(dir.resolve("bin"));
        var log = dir.resolve("btrfs.log");
        Files.writeString(bin.resolve("btrfs"), "#!/bin/sh\necho \"$*\" >> '" + log + "'\nexit 0\n");
        Files.setPosixFilePermissions(bin.resolve("btrfs"), PosixFilePermissions.fromString("rwxr-xr-x"));

        // Another settle holds the pool's lock throughout
        var lockFile = lockDir.resolve("btrfs-isx-test-pool.lock");
        var holder = new ProcessBuilder("flock", lockFile.toString(), "sh", "-c", "echo held; exec sleep 60")
                .start();
        try {
            assertEquals("held", holder.inputReader().readLine());
            // The detached settle inherits the pipe's write end, so the pipe ends when the settle does
            var pipe = dir.resolve("settle.pipe");
            assertEquals(0, new ProcessBuilder("mkfifo", pipe.toString()).start().waitFor());
            var settleEnded = java.util.concurrent.CompletableFuture.supplyAsync(() -> {
                try (var in = Files.newInputStream(pipe)) {
                    return in.readAllBytes().length;
                } catch (IOException e) {
                    throw new java.io.UncheckedIOException(e);
                }
            });
            assertEquals("started", ask(bin, "btrfs-settle isx-test-pool 3",
                    "sh", "-c", "exec 7>\"$0\"; exec sh \"$1\"", pipe.toString(), agent.toString()));
            assertEquals(0, settleEnded.get(10, TimeUnit.SECONDS));
            assertEquals("3\n", Files.readString(threshold), "the threshold put back");
            assertTrue(Files.notExists(log), "btrfs-settle must not run btrfs unlocked after flock times out");
        } finally {
            holder.descendants().forEach(ProcessHandle::destroyForcibly);
            holder.destroyForcibly();
            holder.waitFor(5, TimeUnit.SECONDS);
        }
    }

    private String ask(Path agent, Path bin, String verb) throws IOException, InterruptedException {
        return ask(bin, verb, "sh", agent.toString());
    }

    private static String ask(Path bin, String verb, String... agent) throws IOException, InterruptedException {
        var pb = new ProcessBuilder(agent).redirectErrorStream(true);
        pb.environment().put("PATH", bin + ":" + System.getenv("PATH"));
        var p = pb.start();
        p.getOutputStream().write((verb + "\n").getBytes(StandardCharsets.US_ASCII));
        p.getOutputStream().close();
        // The detached settle keeps no pipe of the agent's open, so the reply ends with the agent
        var out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        assertTrue(p.waitFor(10, TimeUnit.SECONDS), "the agent answered");
        return out;
    }

    private static boolean hasUtilLinuxFlock() {
        try {
            var p = new ProcessBuilder("sh", "-c", "command -v setsid >/dev/null && flock -w 0.1 9 9>/dev/null")
                    .redirectErrorStream(true).start();
            p.getInputStream().readAllBytes();
            return p.waitFor(5, TimeUnit.SECONDS) && p.exitValue() == 0;
        } catch (IOException | InterruptedException e) {
            return false;
        }
    }
}
