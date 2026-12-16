package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * When {@code isx templates edit} stops editing a file it left invalid. Before, the end of piped
 * stdin answered "Re-edit?" yes, and the editor reopened for ever.
 */
@ExtendWith(IsolatedHome.class)
class TemplatesEditLoopTest {

    /** An editor that leaves the file invalid, and fails the test past a few passes rather than hang. */
    private static TemplatesCommand.Editor leavesItInvalid(int[] passes) {
        return file -> {
            if (++passes[0] > 3) throw new AssertionError("the editor reopened " + passes[0] + " times");
            Files.writeString(file, "image: images:fedora/44\n"); // no name: an error
            return 0;
        };
    }

    private static Path builtinCopy() throws Exception {
        var images = Files.createDirectories(Environment.configDir().resolve("images"));
        return Files.writeString(images.resolve("tpl-copy.yaml"), "name: tpl-copy\nimage: images:fedora/44\n");
    }

    private static final String EDITED = "image: images:fedora/44\n"; // what leavesItInvalid writes

    @Test
    void theEndOfInputStopsEditingAndSetsTheEditedCopyAside() throws Exception {
        var file = builtinCopy();
        var passes = new int[1];
        var prompts = new ScriptedPrompts(); // nothing scripted: the first read is the end of input

        var valid = new boolean[] {true};
        RecordingOutput.during(() -> valid[0] = TemplatesCommand.editLoop(file, null, true, leavesItInvalid(passes), () -> prompts));

        assertFalse(valid[0]);
        assertEquals(1, passes[0], "one pass, then the end of input stops it");
        assertFalse(Files.exists(file), "the broken override is out of the loader's sight");
        var aside = file.resolveSibling("tpl-copy.yaml.invalid");
        assertEquals(EDITED, Files.readString(aside), "what the person wrote is kept");
    }

    @Test
    void withNoTerminalToAskOnItStopsAndSetsTheEditedCopyAside() throws Exception {
        var file = builtinCopy();
        var passes = new int[1];

        var valid = new boolean[] {true};
        RecordingOutput.during(() -> valid[0] = TemplatesCommand.editLoop(file, null, true, leavesItInvalid(passes), () -> null));

        assertFalse(valid[0]);
        assertEquals(1, passes[0]);
        assertFalse(Files.exists(file), "set aside whichever way editing stops");
        assertEquals(EDITED, Files.readString(file.resolveSibling("tpl-copy.yaml.invalid")));
    }

    @Test
    void anEditorThatCannotStartRemovesTheUntouchedCopy() throws Exception {
        var file = builtinCopy();
        TemplatesCommand.Editor fails = f -> {
            throw new java.io.IOException("no such editor");
        };

        var valid = new boolean[] {true};
        RecordingOutput.during(() -> valid[0] = TemplatesCommand.editLoop(file, null, true, fails, () -> null));

        assertFalse(valid[0]);
        assertFalse(Files.exists(file), "the copy was never edited, so a rerun starts afresh");
        assertFalse(Files.exists(file.resolveSibling("tpl-copy.yaml.invalid")), "nothing to keep");
    }

    @Test
    void anAsideAlreadyThereIsNeverOverwritten() throws Exception {
        var file = builtinCopy();
        var earlier = Files.writeString(file.resolveSibling("tpl-copy.yaml.invalid"), "earlier\n");

        RecordingOutput.during(() -> TemplatesCommand.editLoop(file, null, true, leavesItInvalid(new int[1]), () -> null));

        assertEquals("earlier\n", Files.readString(earlier));
        assertEquals(EDITED, Files.readString(file.resolveSibling("tpl-copy.yaml.invalid-2")));
        assertTrue(Files.notExists(file));
    }
}
