package dev.incusspawn.util;

import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.GuestExec;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The TUI tests' check that its UI thread never reaches a seam that blocks (#3359). */
class UiThreadTest {

    @AfterEach
    void forgetWhatWasReached() {
        UiThread.takeReached();
    }

    @Test
    void theCheckIsOnInEveryTestJvm() {
        assertTrue(UiThread.CHECKED, "surefire sets " + UiThread.PROPERTY + ", so the TUI tests check their UI thread");
    }

    @Test
    void everySeamThatBlocksFailsOnTheUiThread() {
        var daemon = new FakeIncusDaemon().instance("box", "container", "Running", Map.of()).execOutput("echo", "hi\n");
        var client = daemon.client();
        assertReached("an Incus request", () -> client.exists("box"));
        assertReached("a guest command", () -> GuestExec.in(client, "box").within(Duration.ofSeconds(30)).root("echo").capture(1024));
        assertReached("a host process", () -> Subprocess.command(List.of("true"))
                .timeout(Duration.ofSeconds(30)).noInput().capture(1024, 1024).run());
        assertReached("a read of config.yaml", SpawnConfig::load);
    }

    @Test
    void theSameSeamsRunOffTheUiThread() {
        var client = new FakeIncusDaemon().instance("box", "container", "Running", Map.of()).client();
        assertTrue(client.exists("box"));
        assertDoesNotThrow(() -> SpawnConfig.load());
        assertEquals(List.of(), UiThread.takeReached());
    }

    @Test
    void aTaskLeftForABackgroundSeamIsOffTheUiThreadWhereverItRuns() {
        var client = new FakeIncusDaemon().instance("box", "container", "Running", Map.of()).client();
        UiThread.within(() -> {
            // As a test's executor runs it: in place, on the thread that handles the key
            UiThread.leaving(() -> assertTrue(client.exists("box"))).run();
            // And the key's own work is marked again once the task is handed over
            assertThrows(IllegalStateException.class, () -> client.exists("box"));
            return null;
        });
        UiThread.takeReached();
    }

    @Test
    void aBlockThatSaysWhyIsAllowed() {
        var client = new FakeIncusDaemon().instance("box", "container", "Running", Map.of()).client();
        assertTrue(UiThread.within(() -> UiThread.allowBlocking("a test's deliberate block", () -> client.exists("box"))));
        assertEquals(List.of(), UiThread.takeReached());
        assertThrows(IllegalArgumentException.class, () -> UiThread.within(() -> UiThread.allowBlocking(" ", () -> null)));
    }

    @Test
    void whatAKeyHandlerCaughtIsStillReported() {
        UiThread.within(() -> {
            try {
                UiThread.check("an Incus request", "GET /1.0");
            } catch (IllegalStateException swallowed) {
                // As a key handler that shows a failure on the status line does
            }
            return null;
        });
        var reached = UiThread.takeReached();
        assertEquals(1, reached.size());
        assertTrue(reached.getFirst().getMessage().contains("an Incus request (GET /1.0)"), reached.getFirst().getMessage());
        assertEquals(List.of(), UiThread.takeReached(), "taking them forgets them");
    }

    private static void assertReached(String seam, Executable call) {
        var thrown = assertThrows(IllegalStateException.class, () -> UiThread.within(() -> {
            try {
                call.execute();
            } catch (RuntimeException e) {
                throw e;
            } catch (Throwable t) {
                throw new AssertionError(t);
            }
            return null;
        }));
        assertTrue(thrown.getMessage().startsWith("The TUI's UI thread reached " + seam + " ("), thrown.getMessage());
        assertEquals(1, UiThread.takeReached().size());
    }
}
