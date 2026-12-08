package dev.incusspawn;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class OwnerOnlyFileTest {

    @Test
    void aLinkCycleFailsRatherThanLoops(@TempDir Path dir) throws Exception {
        var a = dir.resolve("a.yaml");
        var b = dir.resolve("b.yaml");
        Files.createSymbolicLink(a, b.getFileName());
        Files.createSymbolicLink(b, a.getFileName());
        var e = assertThrows(IOException.class, () -> OwnerOnlyFile.replace(a, ".t-", t -> Files.writeString(t, "x")));
        assertTrue(e.getMessage().contains("symbolic links"), e.getMessage());
        try (var left = Files.list(dir)) {
            assertEquals(2, left.count(), "nothing is written when the chain does not end");
        }
    }

    @Test
    void aChainAtTheLimitIsFollowed(@TempDir Path dir) throws Exception {
        var target = dir.resolve("target");
        var next = target;
        for (int i = 0; i < OwnerOnlyFile.MAX_LINKS; i++) {
            var link = dir.resolve("link" + i);
            Files.createSymbolicLink(link, next.getFileName());
            next = link;
        }
        OwnerOnlyFile.replace(next, ".t-", t -> Files.writeString(t, "x"));
        assertEquals("x", Files.readString(target));
        try (var left = Files.list(dir)) {
            assertEquals(List.of(), left.filter(p -> p.getFileName().toString().startsWith(".t-")).toList());
        }
    }

    @Test
    void aDirectorySyncThatFailsIsReportedUnlessTheFileSystemCannotSyncOne(@TempDir Path dir) {
        assertThrows(IOException.class, () -> OwnerOnlyFile.forceDirectory(dir.resolve("gone")),
                "a directory that cannot be opened is not read as a durable save");
        assertTrue(OwnerOnlyFile.isUnsupportedSync(new IOException("Invalid argument")), "fsync's EINVAL is let be");
        assertFalse(OwnerOnlyFile.isUnsupportedSync(new IOException("Input/output error")), "EIO is thrown");
    }
}
