package dev.incusspawn.command;

import dev.incusspawn.util.HostFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.*;

/**
 * How a new definition is stored (#3114): made once and never over a file, a link planted at
 * its name never followed, and a directory that refuses it answered with the command that fixes it.
 */
class TemplateStoreTest {

    @TempDir
    Path dir;

    @Test
    void aNewDefinitionNeverReplacesAFile() throws Exception {
        var target = dir.resolve("tpl-x.yaml");
        TemplatesCommand.store(target, "name: tpl-x\n", false);
        assertTrue(Files.readString(target).endsWith("name: tpl-x\n"));
        assertEquals(PosixFilePermissions.fromString("rw-r--r--"), Files.getPosixFilePermissions(target));
        assertThrows(FileAlreadyExistsException.class, () -> TemplatesCommand.store(target, "name: tpl-y\n", false));
        assertTrue(Files.readString(target).endsWith("name: tpl-x\n"));
        TemplatesCommand.store(target, "name: tpl-z\n", true);
        assertTrue(Files.readString(target).endsWith("name: tpl-z\n"), "--replace replaces it whole");
    }

    @Test
    void aLinkPlantedAtTheNameIsNeverWrittenThrough() throws Exception {
        // A project's .incus-spawn/ is a clone's, so a link there may lead anywhere
        var elsewhere = dir.resolve("elsewhere.yaml");
        var target = Files.createSymbolicLink(dir.resolve("tpl-x.yaml"), elsewhere);
        assertThrows(HostFile.Failure.class, () -> TemplatesCommand.store(target, "name: tpl-x\n", false));
        assertFalse(Files.exists(elsewhere, LinkOption.NOFOLLOW_LINKS));
        TemplatesCommand.store(target, "name: tpl-x\n", true);
        assertFalse(Files.isSymbolicLink(target), "--replace puts a file in the link's place");
        assertFalse(Files.exists(elsewhere, LinkOption.NOFOLLOW_LINKS));
    }

    @Test
    void aDirectoryThatRefusesTheFileSaysWhatFixesIt() throws Exception {
        // Root reads and writes past every mode
        org.junit.jupiter.api.Assumptions.assumeFalse("root".equals(System.getProperty("user.name")), "root is refused nothing by a mode");
        var templates = Files.createDirectory(dir.resolve("images"));
        Files.setPosixFilePermissions(templates, PosixFilePermissions.fromString("r-x------"));
        try {
            var e = assertThrows(HostFile.Failure.class,
                    () -> TemplatesCommand.store(templates.resolve("tpl-x.yaml"), "name: tpl-x\n", false));
            assertEquals("chmod u+rwx '" + templates.toRealPath() + "'", e.fix(), e.getMessage());
            assertEquals(e.getMessage(), TemplatesCommand.failed("Could not write it", e), "said once, as HostFile words it");
        } finally {
            Files.setPosixFilePermissions(templates, PosixFilePermissions.fromString("rwx------"));
        }
    }
}
