package dev.incusspawn.tui;

import dev.tamboui.tui.TuiRunner;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TuiSearchTest {

    @Test
    void emptyQueryMatchesEverything() {
        assertTrue(Tui.matchesSearch("", "foo", "bar"));
        assertTrue(Tui.matchesSearch(null, "foo"));
        assertTrue(Tui.matchesSearch(""));
    }

    @Test
    void caseInsensitiveMatch() {
        assertTrue(Tui.matchesSearch("java", "tpl-java"));
        assertTrue(Tui.matchesSearch("JAVA", "tpl-java"));
        assertTrue(Tui.matchesSearch("Java", "tpl-java"));
        assertTrue(Tui.matchesSearch("java", "TPL-JAVA"));
    }

    @Test
    void substringMatch() {
        assertTrue(Tui.matchesSearch("dev", "tpl-dev"));
        assertTrue(Tui.matchesSearch("pl-d", "tpl-dev"));
        assertTrue(Tui.matchesSearch("tpl-dev", "tpl-dev"));
    }

    @Test
    void matchesAnyField() {
        assertTrue(Tui.matchesSearch("quarkus", "my-instance", "tpl-java", "Quarkus dev"));
        assertTrue(Tui.matchesSearch("192", "my-instance", "10.0.0.1", "192.168.1.1"));
    }

    @Test
    void noMatchReturnsFalse() {
        assertFalse(Tui.matchesSearch("python", "tpl-java", "Java development"));
        assertFalse(Tui.matchesSearch("xyz", "abc", "def"));
    }

    @Test
    void nullFieldsHandledGracefully() {
        assertTrue(Tui.matchesSearch("foo", null, "foobar", null));
        assertFalse(Tui.matchesSearch("foo", null, null));
        assertTrue(Tui.matchesSearch("", (String[]) null));
        assertFalse(Tui.matchesSearch("foo", (String[]) null));
    }

    @Test
    void noFieldsWithNonEmptyQuery() {
        assertFalse(Tui.matchesSearch("foo"));
    }

    @Test
    void searchAfterInitialReloadErrorDoesNotThrow() throws Exception {
        var tui = new Tui();
        // Mirrors the post-IncusException state in runTuiSessions when initial reload fails before publishRows().
        tui.templateEntries = List.of();
        tui.entries = List.of();
        tui.allTemplateEntries = null;
        tui.allEntries = null;
        tui.imageDefs = null;
        tui.enterSession("Incus daemon unreachable");
        assertEquals(Tui.Mode.ERROR, tui.mode());

        try (var runner = TuiRunner.create(Tui.runnerConfig().backend(new HeadlessBackend(80, 24))
                .shutdownHook(false).noTick().build())) {
            // Dismiss error modal -> browse mode
            tui.handleEvent(KeyEvent.ofKey(KeyCode.ESCAPE), runner);
            assertEquals(Tui.Mode.BROWSE, tui.mode());

            // Activate search, type, edit, and exit without throwing NullPointerException.
            tui.handleEvent(KeyEvent.ofChar('/'), runner);
            assertTrue(tui.searchActive);
            tui.handleEvent(KeyEvent.ofChar('a'), runner);
            tui.handleEvent(KeyEvent.ofKey(KeyCode.BACKSPACE), runner);
            tui.handleEvent(KeyEvent.ofKey(KeyCode.ESCAPE), runner);
            assertFalse(tui.searchActive);
            assertNotNull(tui.templateEntries);
            assertNotNull(tui.entries);
        }
    }
}
