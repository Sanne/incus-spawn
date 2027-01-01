package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tui.WarningLog;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.util.TerminalText;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code isx templates edit} and {@code new} use a template name as given: {@code tpl-} is a
 * convention, never added. Before, {@code edit isx-presentation} looked for {@code tpl-isx-presentation}.
 */
@ExtendWith(IsolatedHome.class)
class TemplatesEditByNameTest {

    private static Path userTemplate(String filename, String name) throws IOException {
        var images = Files.createDirectories(Environment.configDir().resolve("images"));
        return Files.writeString(images.resolve(filename), "name: " + name + "\nimage: images:fedora/44\n");
    }

    /** Runs {@code isx templates edit name} with an editor that records the files it opens. */
    private static int edit(String name, List<Path> opened) throws Exception {
        var edit = new TemplatesCommand.Edit();
        edit.name = name;
        edit.editor = file -> {
            opened.add(file);
            return 0;
        };
        edit.reEdit = () -> null;
        var exit = new int[1];
        RecordingOutput.during(() -> exit[0] = edit.doExecute().getResultValue());
        return exit[0];
    }

    @Test
    void aTemplateWithoutTheTplPrefixIsEditedByItsOwnName() throws Exception {
        var file = userTemplate("isx-presentation.yaml", "isx-presentation");
        var opened = new ArrayList<Path>();

        assertEquals(0, edit("isx-presentation", opened));
        assertEquals(List.of(file), opened);
    }

    /** The TUI draws over the terminal after an edit, so it takes the outcome for its status line. */
    @Test
    void anEditHandsTheNameOfAValidTemplateToWhoeverAskedForIt() throws Exception {
        userTemplate("dev-box.yaml", "dev-box");
        var valid = new ArrayList<String>();
        var edit = new TemplatesCommand.Edit();
        edit.name = "dev-box";
        edit.editor = file -> 0;
        edit.reEdit = () -> null;
        edit.onValid = (name, warnings) -> valid.add(name + " " + warnings.size());
        var exit = new int[1];
        RecordingOutput.during(() -> exit[0] = edit.doExecute().getResultValue());

        assertEquals(0, exit[0]);
        assertEquals(List.of("dev-box 0"), valid);

        // With a warning too: it is handed over, not printed
        userTemplate("dev-box.yaml", "dev-box\nparent: tpl-nowhere");
        valid.clear();
        RecordingOutput.during(() -> exit[0] = edit.doExecute().getResultValue());
        assertEquals(0, exit[0]);
        assertEquals(1, valid.size(), valid.toString());
        assertFalse(valid.getFirst().endsWith(" 0"), valid.toString());
    }

    /** What the TUI's warning log holds after an edit of dev-box whose passes save {@code saved}, and the reload that follows. */
    private static List<String> loggedByEditAndReload(List<String> valid, String... saved) throws Exception {
        userTemplate("box-file.yaml", "dev-box");
        var log = new WarningLog();
        var passes = List.of(saved).iterator();
        var edit = new TemplatesCommand.Edit();
        edit.name = "dev-box";
        edit.editor = file -> {
            Files.writeString(file, passes.next());
            return 0;
        };
        edit.reEdit = () -> ScriptedPrompts.lines("y");
        edit.onValid = (name, warnings) -> {
            valid.add(name);
            warnings.forEach(w -> BuildOutput.warn(TerminalText.lines(w.inLog())));
        };
        RecordingOutput.during(() -> {
            try (var ignored = BuildOutput.bind(Output.diagnosticsTo(log::add))) {
                assertEquals(0, edit.doExecute().getResultValue());
                ImageDef.loadAll();
                new ToolDefLoader(List.of()).warnings();
            }
        });
        return log.entries().stream().map(WarningLog.Entry::message).toList();
    }

    @Test
    void aWarningTheReloadRepeatsIsLoggedOnceAndNamesTheTemplateOnce() throws Exception {
        var file = userTemplate("box-file.yaml", "dev-box");
        var clean = Files.readString(file);
        var tools = Files.createDirectories(Environment.configDir().resolve("tools"));

        assertEquals(List.of("box-file.yaml: unknown key 'pakages', ignored; did you mean 'packages'?"),
                loggedByEditAndReload(new ArrayList<>(), clean + "pakages: [git]\n"));

        var coordinator = loggedByEditAndReload(new ArrayList<>(), clean + "coordinator:\n  control-over: [tpl-nope]\n");
        assertEquals(1, coordinator.size(), coordinator.toString());
        assertTrue(coordinator.getFirst().startsWith("dev-box: coordinator.control-over names 'tpl-nope'"), coordinator.toString());

        // Only the check says this one, so it gets the name
        assertEquals(List.of("dev-box: Parent 'tpl-nowhere' not found among known templates"),
                loggedByEditAndReload(new ArrayList<>(), "name: dev-box\nparent: tpl-nowhere\n"));

        // A tool file that does not load is the tool loader's warning too
        Files.writeString(tools.resolve("broken.yaml"), "description: no name\n");
        var tool = loggedByEditAndReload(new ArrayList<>(), clean);
        assertEquals(1, tool.size(), tool.toString());
        assertTrue(tool.getFirst().startsWith("broken.yaml: no 'name:'"), tool.toString());
    }

    @Test
    void whatTheNextPassFixedIsNotLogged() throws Exception {
        var clean = Files.readString(userTemplate("box-file.yaml", "dev-box"));
        for (var broken : List.of(
                clean.replace("name: dev-box\n", ""),
                clean.replace("dev-box", "''"),
                clean.replace("dev-box", "'not a name'"),
                // Only the loader warns of the blank action, beside the check's error
                clean + "default-action: ''\nhost-resources:\n  - path: /x\n",
                // The same beside an error only the host's tools give
                clean + "default-action: ''\ntools:\n  - idea-backend: {nope: \"1\"}\n")) {
            var valid = new ArrayList<String>();
            assertEquals(List.of(), loggedByEditAndReload(valid, broken, clean), broken);
            assertEquals(List.of("dev-box"), valid);
        }
    }

    @Test
    void anEditOfABuiltInSaysThatItCreatedAnOverrideTheFirstTimeOnly() throws Exception {
        for (var created : List.of(true, false)) {
            var edit = new TemplatesCommand.Edit();
            edit.name = "tpl-java";
            edit.editor = file -> 0;
            edit.reEdit = () -> null;
            RecordingOutput.during(() -> assertEquals(0, edit.doExecute().getResultValue()));
            assertEquals(created, edit.createdOverride);
        }
    }

    @Test
    void aFileWithAnOverridesNameThatDefinesAnotherTemplateIsNotOpenedAsTheOverride() throws Exception {
        // dev.yaml is where tpl-dev's override lives: one defining 'dev' must not be opened for tpl-dev
        var file = userTemplate("dev.yaml", "dev");
        var opened = new ArrayList<Path>();

        assertEquals(1, edit("tpl-dev", opened));
        assertTrue(opened.isEmpty(), "opened " + opened);
        assertEquals("name: dev\nimage: images:fedora/44\n", Files.readString(file));
    }

    @Test
    void theCopyOfABuiltInMadeToEditItOpensWithTheSchemaLine() throws Exception {
        var opened = new ArrayList<Path>();

        edit("tpl-dev", opened);
        assertEquals(1, opened.size(), "opened " + opened);
        assertEquals(dev.incusspawn.config.SchemaModeline.TEMPLATE.line(), Files.readAllLines(opened.getFirst()).getFirst());
    }

    @Test
    void aBrokenOverrideIsStillOpenedToBeFixed() throws Exception {
        // An override that no longer parses names nothing: it is still the built-in's file to fix
        var images = Files.createDirectories(Environment.configDir().resolve("images"));
        var file = Files.writeString(images.resolve("dev.yaml"), "name: [tpl-dev\n");
        var opened = new ArrayList<Path>();

        edit("tpl-dev", opened);
        assertEquals(List.of(file), opened);
    }

    @Test
    void aNewTemplateMayNotTakeTheFileOfABuiltInsOverride() {
        for (var name : List.of("dev", "java", "minimal", "Dev", "JAVA")) {
            var problem = TemplatesCommand.newTemplateNameProblem(name);
            assertNotNull(problem, name);
            assertTrue(problem.contains(name + ".yaml"), problem);
        }
        assertNull(TemplatesCommand.newTemplateNameProblem("tpl-dev-custom"));
        assertThrows(IOException.class, () -> TemplatesCommand.createTemplateFile("dev", null,
                Environment.configDir().resolve("images")));
        assertFalse(Files.exists(Environment.configDir().resolve("images/dev.yaml")));
    }

    @Test
    void aNewTemplateNameMustBeShortEnoughToRebuild() {
        var longest = "t".repeat(BuildCommand.MAX_TEMPLATE_NAME_LENGTH);
        assertNull(TemplatesCommand.newTemplateNameProblem(longest));
        var problem = TemplatesCommand.newTemplateNameProblem(longest + "t");
        assertNotNull(problem);
        assertTrue(problem.contains("too long"), problem);
    }
}
