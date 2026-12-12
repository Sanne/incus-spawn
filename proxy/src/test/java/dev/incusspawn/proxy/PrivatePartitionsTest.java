package dev.incusspawn.proxy;

import dev.incusspawn.OwnDirectory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PrivatePartitionsTest {

    @TempDir
    Path temp;

    @Test
    void createsAndReloadsOwnerOnlyKey() throws Exception {
        var dir = temp.resolve("maven-verified/private");
        var warnings = new ArrayList<String>();

        var created = PrivatePartitions.loadOrCreateKey(dir, warnings::add);
        assertNotNull(created);
        assertEquals(32, created.length);
        assertEquals(java.util.List.of(), warnings);
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir.resolve(".key"))));

        var reloaded = PrivatePartitions.loadOrCreateKey(dir, warnings::add);
        assertArrayEquals(created, reloaded);
        assertEquals(java.util.List.of(), warnings);
    }

    @Test
    void aSecondNameAnOlderIsxLeftForAKeyIsRemovedWhenANewKeyIsMade() throws Exception {
        var dir = Files.createDirectories(temp.resolve("maven-verified/private"));
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"));
        // Files.createTempFile(dir, ".key", ".tmp")'s name, left by a kill after its link
        var stale = Files.write(dir.resolve(".key123.tmp"), new byte[32]);
        Files.setLastModifiedTime(stale, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 7_200_000L));
        var fresh = Files.write(dir.resolve(".key456.tmp"), new byte[32]);
        var other = Files.write(dir.resolve(".keyring.tmp"), new byte[1]);
        Files.setLastModifiedTime(other, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() - 7_200_000L));
        assertNotNull(PrivatePartitions.loadOrCreateKey(dir, new ArrayList<String>()::add));
        assertFalse(Files.exists(stale), "the rotated key's second name goes");
        assertTrue(Files.exists(fresh), "one another proxy may still be making is left alone");
        assertTrue(Files.exists(other), "only the names an older isx made are taken");
    }

    @Test
    void rejectsASymlinkedPrivateDirectoryWithoutFollowing() throws Exception {
        var realTarget = Files.createDirectory(temp.resolve("real-target"));
        var linkedDir = temp.resolve("parent/private");
        Files.createDirectories(linkedDir.getParent());
        Files.createSymbolicLink(linkedDir, realTarget);
        var warnings = new ArrayList<String>();

        assertNull(PrivatePartitions.loadOrCreateKey(linkedDir, warnings::add));
        assertFalse(warnings.isEmpty());
        assertFalse(Files.exists(realTarget.resolve(".key")), "must not create a key through a symlinked dir");
    }

    @Test
    void aMavenCacheMovedElsewhereByALinkKeepsItsKey() throws Exception {
        // The cache directory's path is fixed, so a link is how it moves to another disk
        var elsewhere = Files.createDirectory(temp.resolve("other-disk"));
        var cache = Files.createSymbolicLink(temp.resolve("maven-verified"), elsewhere);
        var warnings = new ArrayList<String>();

        var key = PrivatePartitions.loadOrCreateKey(cache.resolve(".private"), warnings::add);

        assertNotNull(key, warnings.toString());
        assertEquals(List.of(), warnings);
        assertTrue(Files.isRegularFile(elsewhere.resolve(".private/.key")));
    }

    @Test
    void aSharedGroupWritableCacheAndAGroupWritablePrivateDirectoryStillWork() throws Exception {
        // A umask of 002 with a shared primary group makes the cache 0775, which is not a reason to refuse
        var cache = Files.createDirectory(temp.resolve("maven-verified"));
        Files.setPosixFilePermissions(cache, PosixFilePermissions.fromString("rwxrwxr-x"));
        var dir = Files.createDirectory(cache.resolve(".private"));
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwxrwxr-x"));
        var warnings = new ArrayList<String>();

        assertNotNull(PrivatePartitions.loadOrCreateKey(dir, warnings::add), warnings.toString());
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)),
                "the user's own .private is repaired, as before");
    }

    @Test
    void rejectsSymlinkedLoosePermissionAndWrongOwnerKeyFile() throws Exception {
        var dir = temp.resolve("cache/private");
        var warnings = new ArrayList<String>();
        assertNotNull(PrivatePartitions.loadOrCreateKey(dir, warnings::add));
        var keyFile = dir.resolve(".key");

        // Loose permissions on .key must be refused.
        Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("rw-r--r--"));
        assertNull(PrivatePartitions.loadOrCreateKey(dir, warnings::add));
        assertFalse(warnings.isEmpty());
        Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("rw-------"));

        // Wrong expected UID must be refused.
        var uid = OwnDirectory.uidOf(keyFile);
        warnings.clear();
        assertNull(PrivatePartitions.loadOrCreateKey(dir, warnings::add, uid + 1));
        assertFalse(warnings.isEmpty());

        // Symlinked .key must be refused.
        var other = Files.write(temp.resolve("other.key"), new byte[32]);
        Files.setPosixFilePermissions(other, PosixFilePermissions.fromString("rw-------"));
        Files.delete(keyFile);
        Files.createSymbolicLink(keyFile, other);
        warnings.clear();
        assertNull(PrivatePartitions.loadOrCreateKey(dir, warnings::add));
        assertFalse(warnings.isEmpty());
    }
}
