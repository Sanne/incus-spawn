package dev.incusspawn.tui;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StorageScannerTest {

    @Test
    void aPoolDirectoryBesideIncusHoldsItsImageFiles(@TempDir Path dir) {
        assertTrue(StorageScanner.sameFilesystem(dir.toString(), dir));
        assertTrue(StorageScanner.sameFilesystem("", dir), "no source is a directory under Incus's own");
        assertTrue(StorageScanner.sameFilesystem(dir.resolve("gone").toString(), dir), "one that cannot be read");
    }

    /** {@code /proc} is never the filesystem a temporary directory is on. */
    @Test
    @EnabledOnOs(OS.LINUX)
    void aPoolDirectoryOnAnotherDiskDoesNot(@TempDir Path dir) {
        assertFalse(StorageScanner.sameFilesystem("/proc", dir));
    }
}
