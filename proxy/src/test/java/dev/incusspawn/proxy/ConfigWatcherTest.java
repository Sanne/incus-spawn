package dev.incusspawn.proxy;

import dev.incusspawn.util.Eventually;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ConfigWatcherTest {

    /** Lowered from production's second and half second, which each reload here would wait out (#3425). */
    private static final long POLL_MILLIS = 50;
    private static final long DEBOUNCE_MILLIS = 50;

    private static ConfigWatcher watcher(Path configDir, Supplier<List<Path>> toolDirs, Runnable onReload) {
        return watcher(configDir, toolDirs, onReload, () -> false);
    }

    private static ConfigWatcher watcher(Path configDir, Supplier<List<Path>> toolDirs, Runnable onReload, BooleanSupplier stale) {
        var watcher = new ConfigWatcher(configDir, toolDirs, onReload, stale);
        watcher.pollMillis = POLL_MILLIS;
        watcher.debounceMillis = DEBOUNCE_MILLIS;
        return watcher;
    }

    /** #1110: a reload a stale state calls for is one, not one a second while it stays stale. */
    @Test
    void aStaleStateReloadsOnceWhenItTurnsStale(@TempDir Path dir) throws Exception {
        var configDir = Files.createDirectories(dir.resolve("config"));
        var reloads = new java.util.concurrent.Semaphore(0);
        var stale = new java.util.concurrent.atomic.AtomicBoolean();
        // A reload that fails leaves the state stale
        var polls = new java.util.concurrent.atomic.AtomicInteger();
        var watcher = watcher(configDir, List::of, reloads::release, () -> {
            polls.incrementAndGet();
            return stale.get();
        });
        watcher.start();
        try {
            stale.set(true);
            assertTrue(reloads.tryAcquire(5, TimeUnit.SECONDS), "turning stale should reload");
            // A poll that reloads does so before the next one asks
            var since = polls.get();
            Eventually.await("more polls", () -> polls.get() >= since + 5);
            assertFalse(reloads.tryAcquire(), "staying stale should not reload at every poll");
        } finally {
            watcher.stop();
        }
    }

    @Test
    void anEditToAToolUnderASearchPathReloads(@TempDir Path dir) throws Exception {
        // #890: only the config directory was watched, so a proxy tool under a search path
        // could change without a reload.
        var configDir = Files.createDirectories(dir.resolve("config"));
        var toolsDir = Files.createDirectories(dir.resolve("dotfiles/tools"));
        var reloads = new java.util.concurrent.Semaphore(0);
        var watcher = watcher(configDir, () -> List.of(toolsDir), reloads::release);
        watcher.start();
        try {
            assertTrue(reloadsOnEdit(toolsDir, reloads), "an edited tool under a search path should reload the proxy");
        } finally {
            watcher.stop();
        }
    }

    @Test
    void aToolDirectoryRecreatedIsWatchedAgain(@TempDir Path dir) throws Exception {
        // A re-clone of the search path drops the directory's watch; the new one must be watched.
        var configDir = Files.createDirectories(dir.resolve("config"));
        var toolsDir = Files.createDirectories(dir.resolve("dotfiles/tools"));
        var reloads = new java.util.concurrent.Semaphore(0);
        var rounds = new java.util.concurrent.atomic.AtomicInteger();
        var watcher = watcher(configDir, () -> {
            rounds.incrementAndGet(); // asked at the start of each round of the watch loop
            return List.of(toolsDir);
        }, reloads::release);
        watcher.start();
        try {
            assertTrue(reloadsOnEdit(toolsDir, reloads));
            try (var files = Files.list(toolsDir)) {
                for (var f : files.toList()) Files.delete(f);
            }
            Files.delete(toolsDir);
            // On Linux the files' deletion is an edit, and its reload must pass before the next
            // check so it cannot stand in for it. macOS may instead cancel the directory's key
            // without reporting them. Either way the key ends after its last event, and the round
            // that takes that event reloads before the next one starts.
            Eventually.await("the deleted directory's watch to end", () -> !watcher.watches(toolsDir));
            var since = rounds.get();
            Eventually.await("the round that takes its last event", () -> rounds.get() >= since + 2);
            reloads.drainPermits();
            Files.createDirectories(toolsDir);
            assertTrue(reloadsOnEdit(toolsDir, reloads), "a recreated tool directory should be watched again");
        } finally {
            watcher.stop();
        }
    }

    @Test
    void aHostRouteSecretDeletedOrChangedReloads(@TempDir Path dir) throws Exception {
        // #936: deleting or rewriting a secret takes effect at once, on every platform
        var configDir = Files.createDirectories(dir.resolve("config"));
        var secrets = Files.createDirectories(configDir.resolve(HostRouteSecret.DIR));
        var secret = Files.writeString(secrets.resolve("work.isx.internal" + HostRouteSecret.SUFFIX), "a".repeat(64));
        var reloads = new java.util.concurrent.Semaphore(0);
        var watcher = watcher(configDir, List::of, reloads::release);
        watcher.start();
        try {
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            var reloaded = false;
            while (!reloaded && System.nanoTime() < deadline) {
                Files.deleteIfExists(secret);
                Files.writeString(secret, "b".repeat(64));
                reloaded = reloads.tryAcquire(500, TimeUnit.MILLISECONDS);
            }
            // Not asserted that other files there are ignored: macOS's polling watcher reports
            // earlier writes late, and an extra reload costs nothing
            assertTrue(reloaded, "a changed route secret should reload the proxy");
        } finally {
            watcher.stop();
        }
    }

    @Test
    void aChmodOfTheHostRoutesDirectoryReloadsOnLinux(@TempDir Path dir) throws Exception {
        // What a 503's warning asks for (chmod 700 it) must serve the route again without a restart.
        // Linux only: macOS's polling watcher compares modification times, never modes
        org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("os.name").startsWith("Linux"));
        var configDir = Files.createDirectories(dir.resolve("config"));
        var secrets = Files.createDirectories(configDir.resolve(HostRouteSecret.DIR));
        var reloads = new java.util.concurrent.Semaphore(0);
        var watcher = watcher(configDir, List::of, reloads::release);
        watcher.start();
        try {
            var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
            var reloaded = false;
            for (int i = 0; !reloaded && System.nanoTime() < deadline; i++) {
                java.nio.file.Files.setPosixFilePermissions(secrets,
                        java.nio.file.attribute.PosixFilePermissions.fromString(i % 2 == 0 ? "rwxrwxrwx" : "rwx------"));
                reloaded = reloads.tryAcquire(500, TimeUnit.MILLISECONDS);
            }
            assertTrue(reloaded, "a chmod of host-routes/ should reload the proxy");
        } finally {
            watcher.stop();
        }
    }

    /**
     * Edits a tool until a reload is seen: the watcher registers directories on its own thread,
     * and an edit made before that is not an event. 30s covers a polling WatchService.
     */
    private static boolean reloadsOnEdit(Path toolsDir, java.util.concurrent.Semaphore reloads) throws Exception {
        var deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        for (int i = 0; System.nanoTime() < deadline; i++) {
            Files.writeString(toolsDir.resolve("foo.yaml"), "name: foo\ndescription: v" + i + "\n");
            if (reloads.tryAcquire(500, TimeUnit.MILLISECONDS)) return true;
        }
        return false;
    }
}
