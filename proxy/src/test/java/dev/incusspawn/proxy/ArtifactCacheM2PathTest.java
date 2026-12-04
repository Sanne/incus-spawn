package dev.incusspawn.proxy;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ArtifactCacheM2PathTest {

    @Test
    void resolveM2PathResolvesValidCoordinatesInsideM2Repository() {
        var resolved = ArtifactCacheHandler.resolveM2Path("/maven2/", "/maven2/org/example/app/1.0/app-1.0.jar");
        assertNotNull(resolved);
        var root = Path.of(System.getProperty("user.home"), ".m2", "repository").normalize();
        assertTrue(resolved.startsWith(root), resolved.toString());
        assertEquals(root.resolve("org/example/app/1.0/app-1.0.jar"), resolved);
    }

    @Test
    void resolveM2PathRejectsDoubleSlashAndTraversalPaths() {
        assertNull(ArtifactCacheHandler.resolveM2Path("/maven2/", "/maven2//etc/passwd"));
        assertNull(ArtifactCacheHandler.resolveM2Path("/maven2/", "/maven2///etc/passwd"));
        assertNull(ArtifactCacheHandler.resolveM2Path("/maven2/", "/maven2/../settings.xml"));
        assertNull(ArtifactCacheHandler.resolveM2Path("/maven2/", "/maven2/org/../../etc/passwd"));
        assertNull(ArtifactCacheHandler.resolveM2Path("/maven2/", "/maven2/"));
        assertNull(ArtifactCacheHandler.resolveM2Path("/maven2/", "/other/org/example/a.jar"));
        assertNull(ArtifactCacheHandler.resolveM2Path("/", "//etc/passwd"));
    }
}
