package dev.incusspawn.command;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The editor {@code isx templates edit}, {@code isx tools edit} and the workshop review open, and what they say when it does not start (#3482). */
class EditorChoiceTest {

    private static String chosen(Map<String, String> env, Set<String> installed) {
        return TemplatesCommand.resolveEditor(env::get, installed::contains);
    }

    @Test
    void editorThenVisualThenViOrNanoWhenOnlyNanoIsInstalled() {
        assertEquals("emacs -nw", chosen(Map.of("EDITOR", "emacs -nw", "VISUAL", "code"), Set.of()));
        assertEquals("code", chosen(Map.of("EDITOR", " ", "VISUAL", "code"), Set.of()));
        assertEquals("vi", chosen(Map.of(), Set.of("vi", "nano")));
        assertEquals("nano", chosen(Map.of(), Set.of("nano")));
        assertEquals("vi", chosen(Map.of(), Set.of()));
    }

    @Test
    void anEditorThatIsNotInstalledIsSaidInWords() {
        var said = TemplatesCommand.editorNotStarted("isx-test-no-such-editor --wait",
                new IOException("Cannot run program \"isx-test-no-such-editor\": error=2"));
        assertEquals("isx tried isx-test-no-such-editor, which is not installed.", said.text());
    }
}
