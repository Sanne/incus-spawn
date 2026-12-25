package dev.incusspawn.config;

import dev.incusspawn.Environment;
import dev.incusspawn.lifecycle.TempHome;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolDefValidator;
import dev.incusspawn.util.Subprocess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class DefinitionFilesTest {

    /** Opening a FIFO blocks for good, so a read that does fails here rather than hanging the build. */
    private static final Duration LIMIT = Duration.ofSeconds(20);

    @Test
    void fifoIsRejectedWithoutBlocking(@TempDir Path tmp) throws Exception {
        var project = Files.createDirectories(tmp.resolve("project"));
        var toolsDir = Files.createDirectories(project.resolve(".incus-spawn/tools"));
        var fifo = fifo(toolsDir.resolve("hang.yaml"));

        assertTimeoutPreemptively(LIMIT, () -> {
            var ex = assertThrows(IOException.class, () -> DefinitionFiles.readBytes(fifo, project));
            assertTrue(ex.getMessage().contains("not a regular file"), ex.getMessage());

            // ToolDefLoader skips the FIFO cleanly instead of hanging.
            var loader = new ToolDefLoader(List.of());
            loader.withoutReportingWarnings();
            var method = ToolDefLoader.class.getDeclaredMethod("setProjectToolsDir", Path.class);
            method.setAccessible(true);
            method.invoke(loader, toolsDir);
            assertEquals(List.of(fifo.toAbsolutePath().normalize()), loader.parseFailures());

            // ToolDefValidator and TemplateValidator refuse it cleanly instead of hanging.
            assertTrue(ToolDefValidator.validate(fifo).hasErrors());
            assertTrue(TemplateValidator.validate(fifo, Map.of()).hasErrors());
        });
    }

    @Test
    void symlinkOutsideProjectIsRejectedWhileInsideProjectIsAllowed(@TempDir Path tmp) throws Exception {
        var outside = Files.writeString(tmp.resolve("secret.yaml"), "name: secret\n");
        var project = Files.createDirectories(tmp.resolve("project"));
        var imagesDir = Files.createDirectories(project.resolve(".incus-spawn/images"));
        var inside = Files.writeString(project.resolve("shared.yaml"), "name: tpl-inside\nparent: tpl-minimal\n");

        var escapingLink = Files.createSymbolicLink(imagesDir.resolve("escape.yaml"), outside);
        var internalLink = Files.createSymbolicLink(imagesDir.resolve("inside.yaml"), inside);

        var ex = assertThrows(IOException.class, () -> DefinitionFiles.readBytes(escapingLink, project));
        assertTrue(ex.getMessage().contains("outside project"), ex.getMessage());

        // Inside-project symlink works.
        assertArrayEquals(Files.readAllBytes(inside), DefinitionFiles.readBytes(internalLink, project));

        // Project-local TemplateValidator rejects the escaping symlink.
        var res = TemplateValidator.validate(escapingLink, Map.of(), imagesDir);
        assertTrue(res.hasErrors());

    }

    @Test
    void aFoundProjectConfigIsConfinedToItsRepositoryAndANamedOneIsNot(@TempDir Path tmp) throws Exception {
        var outside = Files.writeString(tmp.resolve("secret.yaml"), "name: secret\n");
        var project = Files.createDirectories(tmp.resolve("project"));
        Files.createDirectories(project.resolve(".git"));
        Files.writeString(Files.createDirectories(project.resolve("shared")).resolve("incus-spawn.yaml"), "name: shared\n");
        var sub = Files.createDirectories(project.resolve("sub"));
        var config = sub.resolve("incus-spawn.yaml");

        Files.createSymbolicLink(config, Path.of("../shared/incus-spawn.yaml"));
        assertEquals("shared", ProjectConfig.findInDirectory(sub).getName());

        Files.delete(config);
        Files.createSymbolicLink(config, outside);
        var ex = assertThrows(RuntimeException.class, () -> ProjectConfig.findInDirectory(sub));
        assertTrue(ex.getMessage().contains("outside project"), ex.getMessage());
        assertEquals("secret", ProjectConfig.load(config).getName());
    }

    @Test
    @ExtendWith(TempHome.class)
    void aRepositoryAtTheHomeDirectoryIsNotTheProjects() throws Exception {
        // Dotfiles kept in Git at ~, and a project unpacked from an archive below it
        var home = Environment.home();
        Files.createDirectories(home.resolve(".git"));
        var outside = Files.writeString(home.resolve("private.yaml"), "name: private\n");
        var project = Files.createDirectories(home.resolve("src/proj"));
        var config = Files.createSymbolicLink(project.resolve("incus-spawn.yaml"), outside);
        var ex = assertThrows(RuntimeException.class, () -> ProjectConfig.findInDirectory(project));
        assertTrue(ex.getMessage().contains("outside project"), ex.getMessage());

        Files.delete(config);
        Files.writeString(config, "name: proj\n");
        assertEquals("proj", ProjectConfig.findInDirectory(project).getName());
    }

    @Test
    @ExtendWith(TempHome.class)
    void aProjectConfigIsReadWhenTheHomeDirectoryIsMissing(@TempDir Path tmp) throws Exception {
        System.setProperty("user.home", tmp.resolve("no-home").toString()); // TempHome restores it
        Files.writeString(tmp.resolve("incus-spawn.yaml"), "name: proj\n");
        assertEquals("proj", ProjectConfig.findInDirectory(tmp).getName());
    }

    @Test
    void oversizedDefinitionFileIsRejected(@TempDir Path tmp) throws Exception {
        var big = tmp.resolve("huge.yaml");
        Files.write(big, new byte[2048]);

        var ex = assertThrows(IOException.class, () -> DefinitionFiles.readBytes(big, null, 1024));
        assertTrue(ex.getMessage().contains("larger than 1 KiB"), ex.getMessage());

        // Exactly at the limit is allowed.
        assertEquals(2048, DefinitionFiles.readBytes(big, null, 2048).length);
    }

    @Test
    void aDefinitionThatIsNotUtf8IsRefused(@TempDir Path tmp) throws Exception {
        var bad = tmp.resolve("bad.yaml");
        Files.write(bad, new byte[]{(byte) 0xFF, (byte) 0xFE, (byte) 0xFD});
        assertEquals(List.of("bad.yaml: not valid UTF-8 text"), TemplateValidator.validate(bad, Map.of()).errors());
    }

    @Test
    void theTemplateLoaderSkipsAFifoAndAnEscapingSymlink(@TempDir Path tmp) throws Exception {
        var outside = Files.writeString(tmp.resolve("secret.yaml"), "name: tpl-leak\nparent: tpl-minimal\n");
        var project = Files.createDirectories(tmp.resolve("project"));
        var imagesDir = Files.createDirectories(project.resolve(".incus-spawn/images"));
        Files.createSymbolicLink(imagesDir.resolve("leak.yaml"), outside);
        fifo(imagesDir.resolve("hang.yaml"));
        Files.writeString(imagesDir.resolve("own.yaml"), "name: tpl-own\nparent: tpl-minimal\n");

        var defs = new LayeredDefinitions<ImageDef>("image");
        var warnings = new ArrayList<String>();
        assertTimeoutPreemptively(LIMIT, () ->
                ImageDef.loadFromDirectory(imagesDir, defs, warnings::add, project, Set.of()));
        assertEquals(Set.of("tpl-own"), defs.defs().keySet());
        assertEquals(List.of("hang.yaml: not a regular file", "leak.yaml: symlink points outside project directory"), warnings);
    }

    private static Path fifo(Path file) {
        Subprocess.probe(List.of("mkfifo", file.toString())).run().orThrow(IllegalStateException::new);
        return file;
    }
}
