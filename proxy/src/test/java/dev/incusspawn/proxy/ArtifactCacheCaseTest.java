package dev.incusspawn.proxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Two names the proxy caches apart never share a file on a case-insensitive disk, such as a Mac's
 * (#3225): npm's {@code JSONStream} and {@code jsonstream} are two packages, both at 1.0.3, and the
 * Mac runner saw one served for the other.
 */
class ArtifactCacheCaseTest {

    /** The name a case-insensitive file system looks a path up by. */
    private static String onACaseInsensitiveDisk(Path path) {
        return path.toString().toLowerCase(Locale.ROOT);
    }

    @Test
    void npmPackagesWhoseNamesDifferOnlyInCaseKeepTwoTarballs() {
        var upper = ArtifactCacheHandler.npmTarballCacheFile("JSONStream/-/JSONStream-1.0.3.tgz");
        var lower = ArtifactCacheHandler.npmTarballCacheFile("jsonstream/-/jsonstream-1.0.3.tgz");
        assertNotEquals(onACaseInsensitiveDisk(upper), onACaseInsensitiveDisk(lower));
    }

    @Test
    void npmPackagesWhoseNamesDifferOnlyInCaseKeepTwoEtags() {
        var upper = ArtifactCacheHandler.npmPackageEtagFile("JSONStream");
        var lower = ArtifactCacheHandler.npmPackageEtagFile("jsonstream");
        assertNotEquals(onACaseInsensitiveDisk(upper), onACaseInsensitiveDisk(lower));
    }

    @Test
    void aTarballAndItsPackagesEtagShareTheirDirectory() {
        var tarball = ArtifactCacheHandler.npmTarballCacheFile("JSONStream/-/JSONStream-1.0.3.tgz");
        var etag = ArtifactCacheHandler.npmPackageEtagFile("JSONStream");
        assertEquals(etag.getParent(), tarball.getParent().getParent());
    }

    @Test
    void mavenPathsThatDifferOnlyInCaseKeepTwoFiles() {
        var upper = ArtifactCacheHandler.mavenCacheFile("repo.maven.apache.org",
                "/maven2/com/zaxxer/HikariCP/5.1.0/HikariCP-5.1.0.jar");
        var lower = ArtifactCacheHandler.mavenCacheFile("repo.maven.apache.org",
                "/maven2/com/zaxxer/hikaricp/5.1.0/hikaricp-5.1.0.jar");
        assertNotEquals(onACaseInsensitiveDisk(upper), onACaseInsensitiveDisk(lower));
    }

    @Test
    void aLowerCasePathIsCachedWhereItWasBefore() {
        var root = ArtifactCacheHandler.mavenCacheFile("repo.maven.apache.org", "/maven2/a.jar").getParent();
        assertEquals(root.resolve("org/example/app/1.0/app-1.0.jar"),
                ArtifactCacheHandler.mavenCacheFile("repo.maven.apache.org", "/maven2/org/example/app/1.0/app-1.0.jar"));
    }

    @Test
    void traversalIsStillRefused() {
        assertNull(ArtifactCacheHandler.npmTarballCacheFile("../-/..-1.0.tgz"));
        assertNull(ArtifactCacheHandler.mavenCacheFile("repo.maven.apache.org", "/../../etc/passwd"));
    }

    @Test
    void onADiskThatTellsCaseApartOnlyEntriesNamedTheOldWayAreTakenOut(@TempDir Path root) throws IOException {
        var legacyTarball = write(root.resolve("JSONStream/-/JSONStream-1.0.3.tgz"));
        var legacyArtifact = write(root.resolve("repo.maven.apache.org/maven2/com/zaxxer/HikariCP/5.1.0/HikariCP-5.1.0.jar"));
        var kept = write(root.resolve("express/-/express-4.18.2.tgz"));
        var keptEtag = write(root.resolve("express/.etag"));

        var trash = ArtifactCacheHandler.takeOutCaseFoldedLegacyEntries(root, false);

        assertFalse(Files.exists(legacyTarball.getParent().getParent()));
        assertFalse(Files.exists(legacyArtifact.getParent().getParent()));
        assertTrue(Files.exists(root.resolve("repo.maven.apache.org/maven2/com/zaxxer")));
        assertTrue(Files.exists(kept));
        assertTrue(Files.exists(keptEtag));
        assertEquals(root.toRealPath().resolve(ArtifactCacheHandler.CASE_APART_TRASH), trash);   // a Mac's /var is a link

        // Once marked, the encoded names written since stay
        var encoded = write(root.resolve("^j^s^o^n^stream/-/^j^s^o^n^stream-1.0.3.tgz"));
        ArtifactCacheHandler.takeOutCaseFoldedLegacyEntries(root, false);
        assertTrue(Files.exists(encoded));
    }

    @Test
    void onADiskThatFoldsCaseEveryEntryIsTakenOut(@TempDir Path root) throws IOException {
        // On a Mac, jsonstream/ may hold what JSONStream's requests stored, its ETag and digest included
        var lowerCase = write(root.resolve("jsonstream/-/jsonstream-1.0.3.tgz"));
        var etag = write(root.resolve("jsonstream/.etag"));

        var trash = ArtifactCacheHandler.takeOutCaseFoldedLegacyEntries(root, true);

        assertFalse(Files.exists(lowerCase));
        assertFalse(Files.exists(etag));
        assertTrue(Files.isDirectory(trash));
        assertTrue(Files.exists(root.resolve(ArtifactCacheHandler.CASE_APART_MARKER)));
    }

    @Test
    void onADiskThatFoldsCaseThePrivateCachesKeyStays(@TempDir Path root) throws IOException {
        var key = write(root.resolve(".private/.key"));
        var partition = write(root.resolve(".private/0123456789abcdef0123456789abcdef/repo.example.com/a.jar"));

        ArtifactCacheHandler.takeOutCaseFoldedLegacyEntries(root, true);

        assertTrue(Files.exists(key));
        assertFalse(Files.exists(partition));
    }

    @Test
    void aSweepCutShortIsRunAgainWithoutClashing(@TempDir Path root) throws IOException {
        // A crash after moving entries, before the marker: the trash already holds a batch
        write(root.resolve(ArtifactCacheHandler.CASE_APART_TRASH + "/0/x"));
        var legacy = write(root.resolve("jsonstream/.etag"));

        ArtifactCacheHandler.takeOutCaseFoldedLegacyEntries(root, true);

        assertFalse(Files.exists(legacy));
        assertTrue(Files.exists(root.resolve(ArtifactCacheHandler.CASE_APART_MARKER)));
    }

    @Test
    void aLinkedRootIsSweptWhereItLeads(@TempDir Path home) throws IOException {
        var elsewhere = home.resolve("other-disk/npm");
        var legacy = write(elsewhere.resolve("JSONStream/-/JSONStream-1.0.3.tgz"));
        var root = Files.createSymbolicLink(home.resolve("npm"), elsewhere);

        ArtifactCacheHandler.takeOutCaseFoldedLegacyEntries(root, false);

        assertFalse(Files.exists(legacy));
        assertTrue(Files.exists(elsewhere.resolve(ArtifactCacheHandler.CASE_APART_MARKER)));
    }

    @Test
    void aMissingRootIsMarkedSoItsLaterEntriesStay(@TempDir Path home) throws IOException {
        var root = home.resolve("npm");
        ArtifactCacheHandler.takeOutCaseFoldedLegacyEntries(root, true);
        var encoded = write(root.resolve("^j^s^o^n^stream/.etag"));
        ArtifactCacheHandler.takeOutCaseFoldedLegacyEntries(root, true);
        assertTrue(Files.exists(encoded));
    }

    @Test
    void thisDiskTellsCaseApart(@TempDir Path dir) throws IOException {
        // Linux CI's disks do; the probe leaves nothing behind
        org.junit.jupiter.api.Assumptions.assumeFalse(System.getProperty("os.name").startsWith("Mac"));
        assertFalse(ArtifactCacheHandler.foldsCase(dir));
        try (var left = Files.list(dir)) {
            assertEquals(0, left.count());
        }
    }

    @Test
    void aRootIsNotCachedUntilItIsSwept() {
        var root = ArtifactCacheHandler.mavenCacheFile("repo.maven.apache.org", "/maven2/a.jar").getParent().getParent().getParent();
        ArtifactCacheHandler.holdUnswept(root);
        try {
            assertNull(ArtifactCacheHandler.mavenCacheFile("repo.maven.apache.org", "/maven2/a.jar"));
        } finally {
            ArtifactCacheHandler.sweep(root, false);
        }
        assertEquals(root.resolve("repo.maven.apache.org/maven2/a.jar"),
                ArtifactCacheHandler.mavenCacheFile("repo.maven.apache.org", "/maven2/a.jar"));
    }

    private static Path write(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        return Files.writeString(file, "x");
    }
}
