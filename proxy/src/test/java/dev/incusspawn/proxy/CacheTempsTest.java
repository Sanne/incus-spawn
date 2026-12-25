package dev.incusspawn.proxy;

import dev.incusspawn.Environment;
import dev.incusspawn.util.Eventually;
import dev.incusspawn.util.HostFile;
import io.vertx.core.Vertx;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What a killed proxy's downloads left in the caches is deleted, and nothing else (#3624). */
class CacheTempsTest {

    private static final Instant NOW = Instant.now();
    private static final Instant STALE = NOW.minus(HostFile.STALE_COPY).minusSeconds(60);

    private static Path aged(Path file, Instant modified) throws IOException {
        Files.createDirectories(file.getParent());
        if (!Files.exists(file)) Files.writeString(file, "part");
        return Files.setLastModifiedTime(file, FileTime.from(modified));
    }

    @Test
    void everyKindIsSweptOnceStaleAndKeptBefore(@TempDir Path root) throws IOException {
        var dir = Files.createDirectories(root.resolve("repo.example/org/app"));
        for (var kind : CacheTemps.Kind.values()) {
            var temp = CacheTemps.create(dir, kind);

            CacheTemps.sweep(List.of(root), NOW);
            assertTrue(Files.exists(temp), kind + " of a download under way deleted");

            // The sweep's time moves, not the file's: nothing can set a ctime back
            CacheTemps.sweep(List.of(root), NOW.plus(HostFile.STALE_COPY).plusSeconds(60));
            assertFalse(Files.exists(temp), kind + " left behind");
        }
    }

    /** A sidecar takes its artifact's confirmation time, the epoch for an unconfirmed one, before its rename. */
    @Test
    void aSidecarBeingWrittenWithAnOldConfirmationIsKept(@TempDir Path root) throws IOException {
        var underWay = aged(CacheTemps.create(root, CacheTemps.Kind.SIDECAR), Instant.EPOCH);

        CacheTemps.sweep(List.of(root), NOW);

        assertTrue(Files.exists(underWay));
    }

    @Test
    void cachedFilesAndLinksAreKept(@TempDir Path root, @TempDir Path elsewhere) throws IOException {
        var outside = aged(elsewhere.resolve("dl-1.tmp"), STALE);
        Files.createSymbolicLink(root.resolve("linked"), elsewhere);
        Files.createSymbolicLink(root.resolve("dl-2.tmp"), outside);
        var kept = List.of(outside,
                aged(root.resolve("sha256-0123"), STALE),
                aged(root.resolve("app-1.0.jar"), STALE),
                aged(root.resolve("dl-app.tmp"), STALE),
                aged(root.resolve("dl-.tmp"), STALE),
                aged(root.resolve("app-dl-1.tmp"), STALE),
                aged(root.resolve("dl-1.tmp.sha1"), STALE));

        CacheTemps.sweep(List.of(root), NOW);

        for (var file : kept) assertTrue(Files.exists(file), file + " deleted");
        assertTrue(Files.isSymbolicLink(root.resolve("dl-2.tmp")));
    }

    @Test
    void aRootThatIsALinkIsSweptWhereItLeadsAndAMissingOneSkipped(@TempDir Path dir) throws IOException {
        var stale = aged(dir.resolve("disk/npm/dl-1.tmp"), STALE);
        var link = Files.createSymbolicLink(dir.resolve("cache"), dir.resolve("disk"));

        CacheTemps.sweep(List.of(dir.resolve("none"), link), NOW);

        assertFalse(Files.exists(stale));
    }

    /**
     * A proxy restarted right after the crash finds files too young to judge, so it looks again
     * once they are old enough, in every cache.
     */
    @Test
    void theProxySweepsEveryCacheAtItsStartAndOnceMoreLater(@TempDir Path home) throws Exception {
        var realHome = System.getProperty("user.home");
        System.setProperty("user.home", home.toString());
        try {
            sweepsEveryCacheTwice();
        } finally {
            System.setProperty("user.home", realHome);
        }
    }

    private static void sweepsEveryCacheTwice() throws Exception {
        var roots = List.of(Environment.registryCacheDir(), Environment.mavenCacheDir(),
                Environment.gradleCacheDir(), Environment.npmCacheDir());
        for (var root : roots) {
            aged(root.resolve("a/dl-1.tmp"), STALE);
            aged(root.resolve("a/dl-2.tmp"), NOW);
        }
        var vertx = Vertx.vertx();
        try {
            var upstream = new Upstream(vertx, host -> List.of());
            var clock = new AdvancingClock();
            upstream.clock = clock;
            new ArtifactCacheHandler(vertx, upstream).start();
            for (var root : roots) {
                Eventually.await("the stale file swept from " + root, () -> !Files.exists(root.resolve("a/dl-1.tmp")));
                assertTrue(Files.exists(root.resolve("a/dl-2.tmp")));
            }

            for (var root : roots) aged(root.resolve("a/dl-2.tmp"), STALE);
            clock.advancePastTimer("the second sweep", ArtifactCacheHandler.SECOND_SWEEP);
            for (var root : roots) {
                Eventually.await("the later file swept from " + root, () -> !Files.exists(root.resolve("a/dl-2.tmp")));
            }
        } finally {
            vertx.close().await();
        }
    }
}
