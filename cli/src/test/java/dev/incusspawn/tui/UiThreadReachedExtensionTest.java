package dev.incusspawn.tui;

import dev.incusspawn.util.UiThread;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A cli test fails when its TUI blocked on the UI thread, even where a key handler caught it (#3359). */
class UiThreadReachedExtensionTest {

    @Test
    void aBlockAKeyHandlerCaughtFailsTheTest() {
        UiThread.within(() -> {
            try {
                UiThread.check("an Incus request", "GET /1.0/instances/gone");
            } catch (IllegalStateException swallowed) {
                // A key handler shows it on the status line, so the test's own assertions pass
            }
            return null;
        });
        var failure = assertThrows(AssertionError.class, () -> new UiThreadReachedExtension().afterEach(null));
        assertTrue(failure.getMessage().contains("an Incus request (GET /1.0/instances/gone)"), failure.getMessage());
        assertDoesNotThrow(() -> new UiThreadReachedExtension().afterEach(null), "the next test starts clean");
    }

    @Test
    void theExtensionIsRegisteredForEveryCliTest() {
        var registered = java.util.ServiceLoader.load(org.junit.jupiter.api.extension.Extension.class).stream()
                .map(java.util.ServiceLoader.Provider::type).toList();
        assertTrue(registered.contains(UiThreadReachedExtension.class), registered.toString());
        assertEquals("true", junitProperty("junit.jupiter.extensions.autodetection.enabled"));
    }

    private static String junitProperty(String key) {
        var props = new java.util.Properties();
        try (var in = UiThreadReachedExtensionTest.class.getResourceAsStream("/junit-platform.properties")) {
            props.load(in);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return props.getProperty(key);
    }
}
