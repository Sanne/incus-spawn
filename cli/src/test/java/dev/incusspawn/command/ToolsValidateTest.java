package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.util.Subprocess;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code isx tools validate} reports a tool definition's own errors, which the loader does not,
 * before a build fails on them (#2291): a repository of tools checks each file in CI with it.
 */
@ExtendWith(IsolatedHome.class)
class ToolsValidateTest {

    @TempDir Path dir;

    record Run(int exit, RecordingOutput out) {
        JqValue json() throws Exception {
            return JqValues.parseStrict(String.join("\n", out.resultLines()));
        }

        List<String> findings() throws Exception {
            return json().path("findings").asList().stream()
                    .map(f -> f.pathText("severity", "") + " " + f.pathText("message", "")).toList();
        }
    }

    private static Run validate(String target, String format) {
        var cmd = new ToolsCommand.Validate();
        cmd.target = target;
        cmd.format = format;
        var exit = new int[1];
        var out = RecordingOutput.during(() -> exit[0] = cmd.doExecute().getResultValue());
        return new Run(exit[0], out);
    }

    private Path file(String yaml) throws Exception {
        return Files.writeString(dir.resolve("mine.yaml"), yaml);
    }

    @Test
    void aDownloadWithNoUrlIsAnError() throws Exception {
        var run = validate(file("name: mine\ndownloads:\n  - extract: /opt\n").toString(), "json");
        assertEquals(1, run.exit());
        assertEquals("mine", run.json().pathText("name", null));
        assertEquals(List.of("error download entry in 'mine' is missing a 'url'"), run.findings());
    }

    @Test
    void aFileThatDoesNotParseIsAnError() throws Exception {
        var run = validate(file("name: mine\ndownloads: [\n").toString(), "json");
        assertEquals(1, run.exit());
        assertTrue(run.json().path("name").isNull(), run.out().resultLines().toString());
        assertTrue(run.findings().getFirst().startsWith("error mine.yaml"), run.findings().toString());
    }

    @Test
    void anUnknownRequiredToolIsAWarning() throws Exception {
        var run = validate(file("name: mine\nrequires:\n  - sshd\n  - nonesuch\n").toString(), "plain");
        assertEquals(0, run.exit());
        assertEquals(List.of("warning\t'mine' requires 'nonesuch', which is not a tool isx knows, so isx build refuses"
                + " a template that uses it until it is defined; 'isx tools list' lists the tools"), run.out().resultLines());
    }

    @Test
    void aValidFileIsValid() throws Exception {
        var run = validate(file("name: mine\nrequires:\n  - claude\nrun:\n  - true\n").toString(), null);
        assertEquals(0, run.exit());
        assertEquals("Tool is valid", run.out().events(RecordingOutput.Kind.OK).getFirst().msg());
    }

    @Test
    void aNameChecksTheFileThatDefinesIt() throws Exception {
        var tools = Files.createDirectories(Environment.configDir().resolve("tools"));
        Files.writeString(tools.resolve("mine.yaml"), "name: mine\ndownloads:\n  - extract: /opt\n");
        var run = validate("mine", "json");
        assertEquals(1, run.exit());
        assertEquals(tools.resolve("mine.yaml").toAbsolutePath().normalize().toString(), run.json().pathText("path", null));

        // One the loader skipped is found by its file name
        Files.writeString(tools.resolve("broken.yaml"), "name: broken\ndownloads: [\n");
        assertEquals(1, validate("broken", null).exit());

        assertEquals(1, validate("nonesuch", null).exit());
    }

    /** The build refuses two files of one name in a directory, so neither is valid (#3832). */
    @Test
    void aNameAnotherFileOfTheDirectoryDeclaresIsAnError() throws Exception {
        var tools = Files.createDirectories(Environment.configDir().resolve("tools"));
        var one = Files.writeString(tools.resolve("mine.yaml"), "name: mine\n");
        var copy = Files.writeString(tools.resolve("mine-copy.yaml"), "name: mine\n");
        for (var target : List.of(one.toString(), copy.toString(), "mine")) {
            var run = validate(target, "json");
            assertEquals(1, run.exit(), target);
            assertEquals(1, run.findings().size(), run.findings().toString());
            for (var file : List.of(one, copy)) {
                assertTrue(run.findings().getFirst().contains(file.toString()), run.findings().toString());
            }
        }
        // A file of another layer may take the name
        assertEquals(0, validate(file("name: mine\n").toString(), "json").exit());
    }

    /** A fault the check reports is not a warning of the load too; another file's still is (#3832). */
    @Test
    void theLoadWarnsOnlyOfOtherFiles() throws Exception {
        var tools = Files.createDirectories(Environment.configDir().resolve("tools"));
        var mine = Files.writeString(tools.resolve("mine.yaml"), "name: mine\ndownloads: [\n");
        Files.writeString(tools.resolve("other.yaml"), "name: other\ndownloads: [\n");
        for (var target : List.of(mine.toString(), "mine")) {
            var warned = validate(target, null).out().events(RecordingOutput.Kind.WARN_ASIDE).stream()
                    .map(RecordingOutput.Event::msg).toList();
            assertEquals(1, warned.size(), warned.toString());
            assertTrue(warned.getFirst().contains("other.yaml"), warned.toString());
        }
    }

    private static Path fifo(Path file) {
        Subprocess.probe(List.of("mkfifo", file.toString())).run().orThrow(IllegalStateException::new);
        return file;
    }

    @Test
    void aFifoNamedAsADefinitionIsRefusedWithoutBlocking() throws Exception {
        var tools = Files.createDirectories(Environment.configDir().resolve("tools"));
        fifo(tools.resolve("hang.yaml"));
        var planted = fifo(Files.createDirectories(dir.resolve(".incus-spawn/tools")).resolve("hang.yaml"));
        for (var target : List.of("hang", planted.toString())) {
            var run = assertTimeoutPreemptively(Duration.ofSeconds(20), () -> validate(target, "json"));
            assertEquals(1, run.exit(), target);
            assertEquals(List.of("error hang.yaml: not a regular file"), run.findings(), target);
        }
    }

    @Test
    void aPipeAPersonNamesIsRead() throws Exception {
        // What process substitution passes: <(cat mine.yaml) is /dev/fd/63
        var pipe = fifo(dir.resolve("63"));
        Thread.ofVirtual().start(() -> {
            try (var out = Files.newOutputStream(pipe)) {
                out.write("name: mine\n".getBytes(StandardCharsets.UTF_8));
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
        var run = assertTimeoutPreemptively(Duration.ofSeconds(20), () -> validate(pipe.toString(), "json"));
        assertEquals(List.of(), run.findings());
        assertEquals("mine", run.json().pathText("name", null));
    }

    @Test
    void aProjectFileLinkingOutsideTheProjectIsRefusedUnread() throws Exception {
        var outside = Files.writeString(dir.resolve("secret.yaml"), "name: mine\nprivate-key: x\n");
        var tools = Files.createDirectories(dir.resolve("project/.incus-spawn/tools"));
        var link = Files.createSymbolicLink(tools.resolve("mine.yaml"), outside);
        var run = validate(link.toString(), "json");
        assertEquals(1, run.exit());
        assertEquals(List.of("error mine.yaml: symlink points outside project directory"), run.findings());
    }

    @Test
    void aToolOfASearchPathInsideAProjectIsCheckedAsItLoads() throws Exception {
        // The loader trusts a search path, so its link may leave the project
        var outside = Files.writeString(dir.resolve("shared.yaml"), "name: mine\n");
        var searchPath = dir.resolve("project/.incus-spawn");
        Files.createSymbolicLink(Files.createDirectories(searchPath.resolve("tools")).resolve("mine.yaml"), outside);
        Files.writeString(Files.createDirectories(Environment.configDir()).resolve("config.yaml"),
                "searchPaths:\n  - " + searchPath + "\n");
        for (var target : List.of("mine", searchPath.resolve("tools/mine.yaml").toString())) {
            var run = validate(target, "json");
            assertEquals(List.of(), run.findings(), target);
            assertEquals(0, run.exit(), target);
        }
    }

    @Test
    void aToolOfASearchPathConfiguredThroughALinkIsCheckedAsItLoads() throws Exception {
        // As where /home links to /var/home: the working directory is the real path, the search path is not
        var outside = Files.writeString(dir.resolve("shared.yaml"), "name: mine\n");
        var tools = Files.createDirectories(dir.resolve("real/project/.incus-spawn/tools"));
        var file = Files.createSymbolicLink(tools.resolve("mine.yaml"), outside);
        var alias = Files.createSymbolicLink(dir.resolve("alias"), dir.resolve("real"));
        Files.writeString(Files.createDirectories(Environment.configDir()).resolve("config.yaml"),
                "searchPaths:\n  - " + alias.resolve("project/.incus-spawn") + "\n");
        var run = validate(file.toString(), "json");
        assertEquals(List.of(), run.findings());
        assertEquals(0, run.exit());
    }

    @Test
    void everyBuiltInToolIsValid() {
        for (var name : new ToolDefLoader(List.of()).allToolSetups().keySet()) {
            var run = validate(name, null);
            assertEquals(0, run.exit(), name + ": " + run.out().events());
        }
    }
}
