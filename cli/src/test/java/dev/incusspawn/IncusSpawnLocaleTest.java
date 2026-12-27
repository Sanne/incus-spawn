package dev.incusspawn;

import dev.incusspawn.util.TerminalStreams;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code main} ends its JVM, so it runs in one of its own, started under the user's locale (#3631). */
class IncusSpawnLocaleTest {

    /** With the locale's own digits, a script isx generates is one the guest cannot run. */
    @Test
    void mainFormatsIndependentlyOfTheUsersLocale() throws Exception {
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Duser.language=ar", "-Duser.country=EG", "-Dstdout.encoding=UTF-8",
                "-Duser.home=" + System.getProperty("user.home"), "-cp", System.getProperty("java.class.path"), VersionThenNumber.class.getName())
                .redirectErrorStream(true).start();
        var finished = child.waitFor(60, TimeUnit.SECONDS);
        // One still running would hold its output open, so it is killed before the read
        if (!finished) child.destroyForcibly().waitFor();
        var out = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertTrue(finished, "isx did not finish: " + out);
        assertEquals(0, child.exitValue(), out);
        assertTrue(out.contains("number=8454913"), out);
    }

    /** Runs {@code isx --version} and prints a formatted number as the process ends. */
    public static final class VersionThenNumber {
        public static void main(String[] args) {
            Runtime.getRuntime().addShutdownHook(new Thread(
                    () -> TerminalStreams.out().println("number=%d".formatted(8454913))));
            IncusSpawn.main(new String[]{"--version"});
        }
    }
}
