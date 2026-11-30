package dev.incusspawn.proxy;

import dev.incusspawn.OwnDirectory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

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
    void rejectsSymlinkedDirectoryAndParentWithoutFollowing() throws Exception {
        var realTarget = Files.createDirectory(temp.resolve("real-target"));
        var linkedDir = temp.resolve("parent/private");
        Files.createDirectories(linkedDir.getParent());
        Files.createSymbolicLink(linkedDir, realTarget);
        var warnings = new ArrayList<String>();

        assertNull(PrivatePartitions.loadOrCreateKey(linkedDir, warnings::add));
        assertFalse(warnings.isEmpty());
        assertFalse(Files.exists(realTarget.resolve(".key")), "must not create a key through a symlinked dir");

        var linkedParent = temp.resolve("linked-parent");
        Files.createSymbolicLink(linkedParent, realTarget);
        warnings.clear();
        assertNull(PrivatePartitions.loadOrCreateKey(linkedParent.resolve("private"), warnings::add));
        assertFalse(warnings.isEmpty());
        assertFalse(Files.exists(realTarget.resolve("private")), "must not create directories through a symlinked parent");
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
        assertNull(PrivatePartitions.loadOrCreateKey(dir, warnings::add, uid + 1, uid + 1));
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
