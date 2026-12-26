package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.config.DefinitionFiles;
import dev.incusspawn.config.SchemaModeline;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.util.RecordingOutput;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code isx tools new} writes a tool where isx finds the user's tools and checks it as
 * {@code isx tools validate} does (#2764): in the editor from a short skeleton, or whole from
 * {@code --from}, stored only when it has no error. A guide hands the reader a tool this way
 * rather than a path to save it at.
 */
@ExtendWith(IsolatedHome.class)
class ToolsNewTest {

    static final String OLLAMA = """
            name: ollama-models
            description: Ollama on the host, as a provider in Pi's models.json
            files:
              - path: /home/agentuser/.pi/agent/models.json
                merge: json
                owner: agentuser:agentuser
                content: |
                  {"providers": {}}
            """;

    @TempDir Path dir;

    record Run(int exit, RecordingOutput out) {
        JqValue json() throws Exception {
            return JqValues.parseStrict(String.join("\n", out.resultLines()));
        }
    }

    private static Run run(ToolsCommand.New cmd) {
        var exit = new int[1];
        var out = RecordingOutput.during(() -> exit[0] = cmd.doExecute().getResultValue());
        return new Run(exit[0], out);
    }

    private static Path stored(String name) {
        return Environment.configDir().resolve("tools").resolve(name + ".yaml");
    }

    private ToolsCommand.New from(String name, String yaml) throws Exception {
        var cmd = new ToolsCommand.New();
        cmd.name = name;
        cmd.from = Files.writeString(dir.resolve("in.yaml"), yaml).toString();
        cmd.editor = file -> { throw new AssertionError("--from opened an editor"); };
        return cmd;
    }

    private static ToolsCommand.New edited(String name, TemplatesCommand.Editor editor) {
        var cmd = new ToolsCommand.New();
        cmd.name = name;
        cmd.editor = editor;
        cmd.reEdit = ScriptedPrompts::new; // nothing scripted: the first read is the end of input
        return cmd;
    }

    @Test
    void fromStoresTheToolWhereIsxFindsItUnderTheSchemaLine() throws Exception {
        var run = run(from("ollama-models", OLLAMA));
        assertEquals(0, run.exit(), run.out().events().toString());
        assertEquals(SchemaModeline.TOOL.line() + "\n" + OLLAMA, Files.readString(stored("ollama-models")));
        assertTrue(run.out().lines().contains("Created " + stored("ollama-models")), run.out().lines().toString());
        var loader = new ToolDefLoader(SpawnConfig.load().getSearchPaths());
        assertTrue(loader.allToolSetups().containsKey("ollama-models"), "a build finds the tool it wrote");
    }

    @Test
    void aDashReadsTheDefinitionFromStdin() {
        var cmd = new ToolsCommand.New();
        cmd.name = "ollama-models";
        cmd.from = "-";
        cmd.stdin = () -> new ByteArrayInputStream(OLLAMA.getBytes(StandardCharsets.UTF_8));
        assertEquals(0, run(cmd).exit());
        assertTrue(Files.exists(stored("ollama-models")));
    }

    @Test
    void anInvalidDefinitionWritesNothingAndItsJsonSaysWhy() throws Exception {
        var cmd = from("mine", "name: mine\ndownloads:\n  - extract: /opt\n");
        cmd.format = "json";
        var run = run(cmd);
        assertEquals(1, run.exit());
        assertFalse(Files.exists(stored("mine")));
        var json = run.json();
        assertFalse(json.path("valid").asBoolean(true));
        assertFalse(json.path("written").asBoolean(true));
        assertEquals("download entry in 'mine' is missing a 'url'",
                json.path("findings").asList().getFirst().pathText("message", ""));
    }

    @Test
    void theDefinitionMustNameTheToolGiven() throws Exception {
        var run = run(from("other", OLLAMA));
        assertEquals(1, run.exit());
        assertFalse(Files.exists(stored("other")));
        assertFalse(Files.exists(stored("ollama-models")));
    }

    @Test
    void aBuiltInToolIsNeverShadowed() throws Exception {
        var cmd = from("podman", "name: podman\n");
        cmd.replace = true;
        var run = run(cmd);
        assertEquals(1, run.exit());
        assertFalse(Files.exists(stored("podman")));
        assertTrue(run.out().events(RecordingOutput.Kind.ERROR).getFirst().msg().startsWith("Tool 'podman' already exists"),
                run.out().events().toString());

        // Nor in the editor, which never opens for it
        assertEquals(1, run(edited("podman", file -> { throw new AssertionError("editor opened"); })).exit());
    }

    @Test
    void itsOwnFileIsReplacedOnlyWithReplace() throws Exception {
        assertEquals(0, run(from("ollama-models", OLLAMA)).exit());
        var changed = OLLAMA.replace("as a provider", "a provider");
        assertEquals(1, run(from("ollama-models", changed)).exit());
        var cmd = from("ollama-models", changed);
        cmd.replace = true;
        assertEquals(0, run(cmd).exit());
        assertEquals(SchemaModeline.TOOL.line() + "\n" + changed, Files.readString(stored("ollama-models")));
    }

    @Test
    void anInvalidNameIsRefusedBeforeAnythingIsWritten() {
        var run = run(edited("../escape", file -> { throw new AssertionError("editor opened"); }));
        assertEquals(1, run.exit());
        assertFalse(Files.exists(Environment.configDir().resolve("escape.yaml")));
        assertFalse(Files.isDirectory(Environment.configDir().resolve("tools")));
    }

    @Test
    void theSkeletonIsAValidToolOfTheGivenName() throws Exception {
        var seen = new String[1];
        var run = run(edited("mine", file -> {
            seen[0] = Files.readString(file);
            return 0;
        }));
        assertEquals(0, run.exit(), run.out().events().toString());
        assertTrue(seen[0].startsWith(SchemaModeline.TOOL.line() + "\n"), seen[0]);
        assertTrue(seen[0].contains("\nname: mine\n"), seen[0]);
        assertEquals("Tool is valid", run.out().events(RecordingOutput.Kind.OK).getFirst().msg());
    }

    @Test
    void anEditLeftInvalidStopsAtTheEndOfInputAndIsMovedAside() throws Exception {
        var passes = new int[1];
        var broken = "name: mine\ndownloads:\n  - extract: /opt\n";
        var run = run(edited("mine", file -> {
            if (++passes[0] > 3) throw new AssertionError("the editor reopened " + passes[0] + " times");
            Files.writeString(file, broken);
            return 0;
        }));
        assertEquals(1, run.exit());
        assertEquals(1, passes[0], "one pass, then the end of input stops it");
        assertFalse(Files.exists(stored("mine")), "no file is left that would make every build refuse");
        var aside = stored("mine").resolveSibling("mine.yaml.invalid");
        assertEquals(broken, Files.readString(aside), "what was typed is kept for the person to fix");
        assertEquals(List.of("download entry in 'mine' is missing a 'url'"),
                run.out().events(RecordingOutput.Kind.ERROR).stream().map(e -> e.msg()).toList());
        assertTrue(run.out().events(RecordingOutput.Kind.WARN).stream().anyMatch(w -> w.msg().contains(aside.toString())),
                "it says where the file went: " + run.out().events());
    }

    @Test
    void anEditThatRenamesTheToolNeverLeavesItLoadable() throws Exception {
        var run = run(edited("mine", file -> {
            Files.writeString(file, "name: podman\n");
            return 0;
        }));
        assertEquals(1, run.exit());
        assertEquals(List.of("The definition is named 'podman', not 'mine': the two must agree"),
                run.out().events(RecordingOutput.Kind.ERROR).stream().map(e -> e.msg()).toList());
        var loader = new ToolDefLoader(SpawnConfig.load().getSearchPaths());
        assertEquals("built-in", loader.getSource("podman"), "the built-in podman is not overridden");
        assertFalse(Files.exists(stored("mine")));
    }

    @Test
    void aFileForTheSameToolThatDidNotLoadIsNamed() throws Exception {
        // Another file of the user's, refused for its namespace, that defines 'mine'
        var tools = Files.createDirectories(Environment.configDir().resolve("tools"));
        Files.writeString(tools.resolve("old.yaml"), "name: mine\nproxy:\n  config-namespace: 'not one'\n");
        var run = run(from("mine", "name: mine\n"));
        assertEquals(1, run.exit());
        assertFalse(Files.exists(stored("mine")), "the refused file would shadow it once fixed");
        assertTrue(run.out().events(RecordingOutput.Kind.ERROR).getFirst().msg().contains("did not load"),
                run.out().events().toString());
    }

    @Test
    void replaceNeverRemovesAFileThatNamesAnotherTool() throws Exception {
        // The tool's own file name, holding another tool, which did not load
        var tools = Files.createDirectories(Environment.configDir().resolve("tools"));
        var other = "name: foo\nproxy:\n  config-namespace: 'not one'\n";
        Files.writeString(tools.resolve("mine.yaml"), other);
        var cmd = from("mine", "name: mine\n");
        cmd.replace = true;
        var run = run(cmd);
        assertEquals(1, run.exit());
        assertEquals(other, Files.readString(stored("mine")));
        assertTrue(run.out().events(RecordingOutput.Kind.ERROR).getFirst().msg().contains("defines tool 'foo'"),
                run.out().events().toString());
    }

    @Test
    void replaceNeverRemovesAFileThatCannotBeRead() throws Exception {
        // Refused for its size, so which tool it defines is not known
        var tools = Files.createDirectories(Environment.configDir().resolve("tools"));
        var big = "name: foo\n#" + "x".repeat(DefinitionFiles.MAX_BYTES);
        Files.writeString(tools.resolve("mine.yaml"), big);
        var cmd = from("mine", "name: mine\n");
        cmd.replace = true;
        var run = run(cmd);
        assertEquals(1, run.exit());
        assertEquals(big, Files.readString(stored("mine")));
        assertTrue(run.out().events(RecordingOutput.Kind.ERROR).getFirst().msg().startsWith("Could not read " + stored("mine")),
                run.out().events().toString());

        // A link whose file is not there now, such as a dotfiles checkout
        Files.delete(stored("mine"));
        Files.createSymbolicLink(stored("mine"), tools.resolve("not-there"));
        cmd = from("mine", "name: mine\n");
        cmd.replace = true;
        assertEquals(1, run(cmd).exit());
        assertTrue(Files.isSymbolicLink(stored("mine")));
        // Without --replace it is a file already there, like any other
        var plain = run(from("mine", "name: mine\n"));
        assertTrue(plain.out().events(RecordingOutput.Kind.ERROR).getFirst().msg().startsWith("File already exists"),
                plain.out().events().toString());

        // The path alone would not say why
        assertEquals("Could not read x.yaml (permission denied), so isx cannot tell what --replace would remove;"
                        + " delete the file, then run this command again",
                TemplatesCommand.unreadableTarget(Path.of("x.yaml"), new AccessDeniedException("x.yaml")));
    }

    @Test
    void eachWarningAboutTheEditedFileIsSaidOnce() throws Exception {
        var run = run(edited("mine", file -> {
            Files.writeString(file, "name: mine\nverfy: true\n");
            return 0;
        }));
        assertEquals(0, run.exit(), run.out().events().toString());
        var warnings = run.out().events().stream().map(e -> e.msg())
                .filter(m -> m.contains("verfy")).toList();
        assertEquals(1, warnings.size(), run.out().events().toString());
    }

    @Test
    void stoppedDuringTheSecondEditorPassTheFileIsSetAside() throws Exception {
        var passes = new int[1];
        var cmd = edited("mine", file -> {
            if (++passes[0] == 1) {
                Files.writeString(file, "name: mine\ndownloads:\n  - extract: /opt\n");
                return 0;
            }
            throw new InterruptedException("isx stopped while the editor was open again");
        });
        cmd.reEdit = () -> ScriptedPrompts.lines("y");
        var run = run(cmd);
        assertTrue(Thread.interrupted(), "the interrupt is kept for the caller");
        assertEquals(1, run.exit());
        assertEquals(2, passes[0]);
        assertFalse(Files.exists(stored("mine")), "a file known invalid never stays where builds read it");
        assertTrue(Files.exists(stored("mine").resolveSibling("mine.yaml.invalid")));
    }

    @Test
    void anEditorThatDoesNotStartLeavesNoSkeletonBehind() throws Exception {
        var run = run(edited("mine", file -> { throw new java.io.IOException("no such editor"); }));
        assertEquals(1, run.exit());
        assertFalse(Files.exists(stored("mine")), "running the command again starts afresh");
        assertFalse(Files.exists(stored("mine").resolveSibling("mine.yaml.invalid")));
    }

    @Test
    void stoppedDuringTheFirstEditorPassAnEditedFileIsSetAside() throws Exception {
        var run = run(edited("mine", file -> {
            Files.writeString(file, "name: mine\ndownloads: [\n");
            throw new InterruptedException("isx stopped before any check");
        }));
        assertTrue(Thread.interrupted());
        assertEquals(1, run.exit());
        assertFalse(Files.exists(stored("mine")), "an unchecked file never stays where builds read it");
        assertEquals("name: mine\ndownloads: [\n",
                Files.readString(stored("mine").resolveSibling("mine.yaml.invalid")));
    }
}
