package dev.incusspawn.command;

import dev.incusspawn.util.Subprocess;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Which of tar's messages let a backup pass: the config is deleted once it did. */
class ConfigBackupRunTest {

    private static void tarSays(String script) throws IOException {
        ConfigBackup.run(Subprocess.command(List.of("sh", "-c", script + "; exit 1"))
                .timeout(Duration.ofSeconds(20)).noInput().capture(0, 1024), true);
    }

    @Test
    void messagesPastTheLimitAreEachReadButTheCutOne() {
        var cut = "printf '%02000d\\n' 0 >&2; ";
        var changed = "echo 'tar: a: file changed as we read it' >&2";
        assertDoesNotThrow(() -> tarSays(cut + changed));
        assertThrows(IOException.class, () -> tarSays(cut + "echo 'tar: b: File removed before we read it' >&2; " + changed));
        assertThrows(IOException.class, () -> tarSays(cut), "nothing whole was read");
    }
}
