package dev.incusspawn.proxy;

import org.junit.jupiter.api.Test;

import static dev.incusspawn.proxy.ArtifactCacheStats.Hit.*;
import static org.junit.jupiter.api.Assertions.*;

class ArtifactCacheStatsTest {

    @Test
    void nothingToSayWithoutHits() {
        assertNull(new ArtifactCacheStats().drain());
    }

    @Test
    void summarizesAndResets() {
        var stats = new ArtifactCacheStats();
        stats.record(TRUSTED, 1024);
        stats.record(TRUSTED, 1024);
        stats.record(TRUSTED_CHECKING, 2048);
        stats.record(CONFIRMED, 0);
        assertEquals("Maven/Gradle cache: 4 hits, " + ArtifactCacheHandler.formatSize(4096) + " (2 served on a fresh confirmation, "
                + "1 served while confirming again, 1 confirmed first)", stats.drain());
        assertNull(stats.drain(), "counts start over after each summary");

        stats.record(UNCONFIRMED, 10);
        assertEquals("Maven/Gradle cache: 1 hit, 10 B (1 unconfirmed, upstream unreachable)", stats.drain());
    }

    @Test
    void summarizesNpmAndRegistryHitsAndFormatsSizes() {
        var stats = new ArtifactCacheStats();
        assertNull(stats.drainNpm());
        assertNull(stats.drainRegistry());
        stats.recordNpm(1536);
        stats.recordNpm(512);
        stats.recordRegistry(1024L * 1024);
        assertEquals(3, stats.pending());
        assertEquals("npm cache: 2 hits, 2.0 KB", stats.drainNpm());
        assertNull(stats.drainNpm());
        assertEquals("Registry cache: 1 hit, 1.0 MB", stats.drainRegistry());
        assertNull(stats.drainRegistry());
        assertEquals(0, stats.pending());
        assertEquals("0 B", ArtifactCacheHandler.formatSize(0));
        assertEquals("1.5 KB", ArtifactCacheHandler.formatSize(1536));
        assertEquals("1.0 GB", ArtifactCacheHandler.formatSize(1024L * 1024 * 1024));
    }
}
