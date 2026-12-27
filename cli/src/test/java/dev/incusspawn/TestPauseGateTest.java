package dev.incusspawn;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A test waits for another thread or process through {@code Eventually} (common test-jar), never through a
 * pause of its own: neither a loop that sleeps, parks or spins (#2504, #2686), nor a fixed sleep after which
 * it goes on as if the other side had done its part (#3788).
 * On a loaded machine a fixed sleep is sometimes too short, and the test fails with no change in the code.
 * A pause that is the test (it makes a stand-in slow, paces a producer, lets real time pass, or leaves time for
 * something that must not happen) says so with a {@value #MARKER} comment, on its line or on the comment line
 * just above it.
 */
class TestPauseGateTest {

    static final String MARKER = "pause is the test:";

    /** The test sources of every module, from the {@code cli} module's directory. */
    private static final String[] ROOTS = {"src/test/java", "../common/src/test/java", "../proxy/src/test/java"};
    /** {@code Eventually} is the one place allowed to pause, since it is the way every other test waits. */
    private static final String HELPER = "dev/incusspawn/util/Eventually.java";

    /** A sleep, a park or a spin: {@code Thread.sleep}, a {@code TimeUnit}'s {@code sleep}, {@code LockSupport.park*}, {@code Thread.onSpinWait}, {@code Thread.yield}. */
    private static final Pattern PAUSE = Pattern.compile(
            "\\bThread\\s*\\.\\s*(?:onSpinWait|yield)\\s*\\(|\\b\\w+\\s*\\.\\s*sleep\\s*\\("
                    + "|\\bLockSupport\\s*\\.\\s*park\\w*\\s*\\(");
    private static final Pattern COMMENT_OR_STRING = Pattern.compile(
            "//[^\\n]*|/\\*(?s:.*?)\\*/|\"\"\"(?s:.*?)\"\"\"|\"(?:[^\"\\\\\\n]|\\\\.)*\"|'(?:[^'\\\\\\n]|\\\\.)+'");

    @Test
    void everyPauseInATestSaysWhyItIsTheTest() throws IOException {
        var offenders = new StringBuilder();
        for (var root : ROOTS) {
            try (Stream<Path> files = Files.walk(Path.of(root))) {
                for (var file : files.filter(f -> f.toString().endsWith(".java")).sorted().toList()) {
                    if (file.toString().replace('\\', '/').endsWith(HELPER)) continue;
                    for (var line : offenders(Files.readString(file))) {
                        offenders.append(file).append(':').append(line).append('\n');
                    }
                }
            }
        }
        assertEquals("", offenders.toString(),
                "to wait for another thread or process, use Eventually.await, poll or holdsWithin; a pause that is"
                        + " the test (a slow stand-in, time for something that must not happen) says so with a '// "
                        + MARKER + "' comment");
    }

    @Test
    void theGateSeesAPauseInOrOutOfALoop() {
        assertEquals(List.of(1), offenders("Thread.sleep(200);\nassertTrue(happened());"));
        assertEquals(List.of(3), offenders("while (true) {\n if (done()) return;\n Thread.sleep(100);\n}"));
        assertEquals(List.of(2), offenders("do {\n TimeUnit.MILLISECONDS.sleep(5);\n} while (!done());"));
        assertEquals(List.of(1), offenders("while (!done()) LockSupport.parkNanos(1_000);"));
        assertEquals(List.of(1), offenders("while (!flag.get()) Thread.onSpinWait();"));
        assertEquals(List.of(1), offenders("unit.sleep(1);"), "a TimeUnit held in a variable");
        assertEquals(List.of(3), offenders("// " + MARKER + " two lines up does not count\nx();\nThread.sleep(1);"));
        assertEquals(List.of(2), offenders("x(); // " + MARKER + " another line's\nThread.sleep(1);"));
    }

    @Test
    void theGateLetsThroughAPauseThatSaysWhy() {
        assertTrue(offenders("Thread.sleep(5); // " + MARKER + " paces the producer").isEmpty());
        assertTrue(offenders("// " + MARKER + " paces the producer\nThread.sleep(5);").isEmpty());
        assertTrue(offenders("// Thread.sleep(5);\nlog(\"Thread.sleep(1)\");").isEmpty(), "a pause in a comment or a string");
        assertTrue(offenders("Eventually.await(\"done\", () -> done());").isEmpty());
    }

    /** The 1-based lines of {@code source} that pause without the marker. */
    static List<Integer> offenders(String source) {
        var lines = source.split("\n", -1);
        var code = blank(source);
        var result = new ArrayList<Integer>();
        var pause = PAUSE.matcher(code);
        while (pause.find()) {
            int line = (int) code.substring(0, pause.start()).chars().filter(c -> c == '\n').count();
            var above = line > 0 ? lines[line - 1].trim() : "";
            if (lines[line].contains(MARKER) || (above.startsWith("//") && above.contains(MARKER))) continue;
            result.add(line + 1);
        }
        return result.stream().distinct().sorted().toList();
    }

    /** The source with every comment and string literal replaced by spaces, newlines kept, so offsets stay. */
    private static String blank(String source) {
        var out = new StringBuilder(source);
        var m = COMMENT_OR_STRING.matcher(source);
        while (m.find()) {
            for (int i = m.start(); i < m.end(); i++) {
                if (out.charAt(i) != '\n') out.setCharAt(i, ' ');
            }
        }
        return out.toString();
    }
}
