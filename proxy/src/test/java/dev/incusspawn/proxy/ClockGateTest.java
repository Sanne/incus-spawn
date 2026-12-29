package dev.incusspawn.proxy;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The proxy classes that moved to {@link ProxyClock} read the time and set their timers through it,
 * never through the system clock (#3425).
 * One direct read makes a test of that code wait out the real time again, since moving the clock on
 * no longer moves that reading: a backoff or a {@code Retry-After} then costs a test its whole length.
 * A use that must stay on the system clock says why with a {@value #MARKER} comment, on its line or
 * on the comment line just above it.
 * A class joins {@link #MIGRATED} once it reads the clock; the list only grows.
 */
class ClockGateTest {

    static final String MARKER = "system clock:";

    private static final Path SOURCES = Path.of("src/main/java/dev/incusspawn/proxy");

    /** The classes that read the time through {@link ProxyClock}. */
    static final List<String> MIGRATED = List.of(
            "ArtifactCacheHandler.java", "CallerCheck.java", "LingeringClose.java", "ListingWait.java", "Upstream.java");

    /**
     * A reading of the system clock, or a timer set or cancelled on Vert.x itself rather than through
     * a clock: {@code System.nanoTime()}, {@code System.currentTimeMillis()}, a {@code java.time} type's
     * {@code now()}, {@code Thread.sleep}, {@code ProxyClock.SYSTEM} (named directly, it is the system clock
     * however it is called), and {@code setTimer}, {@code setPeriodic} or
     * {@code cancelTimer} called on anything whose name does not end in {@code clock}.
     */
    private static final Pattern SYSTEM_TIME = Pattern.compile(
            "\\bSystem\\s*\\.\\s*(?:nanoTime|currentTimeMillis)\\s*\\("
                    + "|\\b(?:Instant|LocalDateTime|LocalDate|LocalTime|ZonedDateTime|OffsetDateTime)\\s*\\.\\s*now\\s*\\("
                    + "|\\bThread\\s*\\.\\s*sleep\\s*\\("
                    + "|\\bProxyClock\\s*\\.\\s*SYSTEM\\b"
                    + "|\\b(?![\\w.]*[cC]lock\\s*\\.)[\\w.]+\\s*\\.\\s*(?:setTimer|setPeriodic|cancelTimer)\\s*\\(");
    private static final Pattern COMMENT_OR_STRING = Pattern.compile(
            "//[^\\n]*|/\\*(?s:.*?)\\*/|\"\"\"(?s:.*?)\"\"\"|\"(?:[^\"\\\\\\n]|\\\\.)*\"|'(?:[^'\\\\\\n]|\\\\.)+'");

    @Test
    void migratedClassesReadTheTimeThroughTheClock() throws IOException {
        var offenders = new StringBuilder();
        for (var name : MIGRATED) {
            var file = SOURCES.resolve(name);
            assertTrue(Files.isRegularFile(file), file + " is listed as migrated but does not exist");
            for (var line : offenders(Files.readString(file))) {
                offenders.append(file).append(':').append(line).append('\n');
            }
        }
        assertEquals("", offenders.toString(),
                "read the time and set timers through ProxyClock (Upstream.clock), so a test can move it on;"
                        + " a use that must stay on the system clock says why with a '// " + MARKER + "' comment");
    }

    @Test
    void theGateSeesTheSystemClock() {
        assertEquals(List.of(1), offenders("var now = System.nanoTime();"));
        assertEquals(List.of(1), offenders("long t = System . currentTimeMillis();"));
        assertEquals(List.of(1), offenders("var asked = Instant.now();"));
        assertEquals(List.of(2), offenders("// a comment\nvar day = LocalDate.now();"));
        assertEquals(List.of(1), offenders("vertx.setTimer(100, id -> check());"));
        assertEquals(List.of(1), offenders("this.vertx.setPeriodic(100, id -> check());"));
        assertEquals(List.of(1), offenders("vertx.cancelTimer(timer);"));
        assertEquals(List.of(1), offenders("Thread.sleep(10);"));
        assertEquals(List.of(1), offenders("var now = ProxyClock.SYSTEM.nanoTime();"));
        assertEquals(List.of(1), offenders("ProxyClock.SYSTEM.setTimer(vertx, 100, id -> check());"));
        assertEquals(List.of(3), offenders("// " + MARKER + " two lines up does not count\nx();\nInstant.now();"));
    }

    @Test
    void theGateLetsThroughTheClockAndWhatSaysWhy() {
        assertTrue(offenders("var now = clock.nanoTime();").isEmpty());
        assertTrue(offenders("var now = upstream.clock.now();").isEmpty());
        assertTrue(offenders("timer = upstream.clock.setTimer(vertx, left, id -> check());").isEmpty());
        assertTrue(offenders("clock.cancelTimer(vertx, timer);").isEmpty());
        assertTrue(offenders("return Instant.now(); // " + MARKER + " this is the system clock").isEmpty());
        assertTrue(offenders("// " + MARKER + " an HTTP date names the real time\nreturn System.currentTimeMillis();").isEmpty());
        assertTrue(offenders("// System.nanoTime() in a comment\nlog(\"Instant.now()\");").isEmpty(),
                "a reading in a comment or a string");
    }

    /** The 1-based lines of {@code source} that read the system clock without the marker. */
    static List<Integer> offenders(String source) {
        var lines = source.split("\n", -1);
        var code = blank(source);
        var result = new ArrayList<Integer>();
        var use = SYSTEM_TIME.matcher(code);
        while (use.find()) {
            int line = (int) code.substring(0, use.start()).chars().filter(c -> c == '\n').count();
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
