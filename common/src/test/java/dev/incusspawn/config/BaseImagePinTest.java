package dev.incusspawn.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class BaseImagePinTest {

    /**
     * A new pin replaces the file whole rather than writing into it, so an interrupted
     * {@code isx update-base} leaves the previous pin, never one that does not parse. A hard link
     * to the old file shows the difference: written in place, it would show the new pin too.
     */
    @Test
    void aNewPinReplacesTheFileWhole(@TempDir Path dir) throws Exception {
        var file = dir.resolve(BaseImagePin.FILE_NAME);
        pin("fedora-44-20261001").write(file);
        var old = dir.resolve("old.yaml");
        Files.createLink(old, file);

        pin("fedora-44-20261020").write(file);

        assertEquals("fedora-44-20261020", BaseImagePin.read(file).getImageTag());
        assertEquals("fedora-44-20261001", BaseImagePin.read(old).getImageTag(),
                "the old file is left as it was, not rewritten");
        try (var left = Files.list(dir)) {
            assertEquals(2, left.count(), "no temporary file is left behind");
        }
    }

    private static BaseImagePin pin(String tag) {
        var sums = Map.of("x86_64", "a".repeat(64), "aarch64", "b".repeat(64));
        return new BaseImagePin("fedora-44-base",
                "https://example.com/releases/download/" + tag + "/fedora-44-{arch}.tar.xz",
                null, tag, sums, null);
    }
}
