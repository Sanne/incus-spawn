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
 * No test pauses for a guessed time (#2504, #2686, #3788): it waits for an event through {@code Eventually}
 * (common test-jar), or moves a clock the code under test reads.
 * Too short a pause makes a test fail on a loaded CI host, and before "this did not happen" a pause passes over
 * a bug that comes later than it.
 * An assertion that a bounded wait timed out is the same pause under another name, and so are a timer that runs
 * the rest of a test or a stand-in's answer later, and a bounded wait on something made there, which nobody can end.
 * No comment excuses any of them.
 */
class TestSleepGateTest {

    /** The test sources of every module, from the {@code cli} module's directory. */
    private static final String[] ROOTS = {"src/test/java", "../common/src/test/java", "../proxy/src/test/java"};
    /**
     * {@code Eventually} pauses between two looks at its condition, so that no other file has to, its own test
     * shows that it gives up, {@code AdvancingClock} is the clock that fires the proxy's timers early, and
     * {@code TuiDemo} is a scripted demonstration for a person, not a test.
     */
    private static final List<String> EXEMPT = List.of("dev/incusspawn/util/Eventually.java",
            "dev/incusspawn/util/EventuallyTest.java", "dev/incusspawn/proxy/AdvancingClock.java",
            "dev/incusspawn/tui/TuiDemo.java");

    /** A sleep, a park or a spin: {@code Thread.sleep}, a {@code TimeUnit}'s {@code sleep}, {@code LockSupport.park*}, {@code Thread.onSpinWait}, {@code Thread.yield}. */
    private static final Pattern PAUSE = Pattern.compile(
            "\\bThread\\s*\\.\\s*(?:onSpinWait|yield)\\s*\\(|\\b\\w+\\s*\\.\\s*sleep\\s*\\("
                    + "|\\bLockSupport\\s*\\.\\s*park\\w*\\s*\\(|\\bimport\\s+static\\s+[\\w.]+\\.(?:sleep|park\\w*|onSpinWait|yield)\\s*;");
    /** A Vert.x timer set on anything but a clock, which a test moves, or a JDK one. */
    private static final Pattern TIMER = Pattern.compile(
            "(?<![\\w.])(?!(?:\\w+\\s*\\.\\s*)*\\w*(?i:clock)\\s*\\.\\s*set)\\w+(?:\\s*\\.\\s*\\w+)*\\s*\\.\\s*(?:setTimer|setPeriodic|timer)\\s*\\("
                    + "|\\bdelayedExecutor\\s*\\(|\\bnew\\s+(?:java\\.util\\.)?Timer\\s*\\(|\\bnew\\w*Scheduled\\w*\\s*\\("
                    + "|\\bnew\\s+(?:java\\.util\\.concurrent\\.)?Scheduled\\w*\\s*\\(");
    /** A wait for at most a time on an object made in the same expression, so that nothing else can end it. */
    private static final Pattern NOBODY_ENDS = Pattern.compile(
            "\\bnew\\s+[\\w.]+\\s*(?:<[^>]*>)?\\s*\\([^()]*\\)\\s*\\.\\s*(?:(?:await|tryAcquire|get|poll)\\s*\\([^;]*?"
                    + "\\b(?:NANOSECONDS|MICROSECONDS|MILLISECONDS|SECONDS|MINUTES)\\b|wait\\s*\\(\\s*[^)\\s])");
    /** An assertion that something is false or null, up to its argument; {@link #TIMED_WAIT} is looked for in that. */
    private static final Pattern DENIAL = Pattern.compile("\\bassert(?:False|Null)\\s*(?=\\()");
    /** A wait for at most a time: the call's arguments name a unit, or a {@code Duration} where the JDK's
     * own waits take one, or it is one of {@code Eventually}'s. */
    private static final Pattern TIMED_WAIT = Pattern.compile(
            "\\.\\s*(?:await|poll|tryAcquire|tryLock|waitFor|awaitTermination|offer)\\s*\\([^;]*?"
                    + "\\b(?:NANOSECONDS|MICROSECONDS|MILLISECONDS|SECONDS|MINUTES)\\b"
                    + "|\\.\\s*(?:join|waitFor)\\s*\\(\\s*(?:java\\.time\\.)?Duration\\s*\\.\\s*of\\w+"
                    + "|\\bEventually\\s*\\.\\s*holdsWithin\\s*\\(");
    /** That a wait ran out, asserted: {@code java.util.concurrent}'s exception, never a socket's own timeout. */
    private static final Pattern RAN_OUT = Pattern.compile(
            "\\bassertThrows(?:Exactly)?\\s*\\(\\s*(?:java\\.util\\.concurrent\\.)?TimeoutException\\s*\\.");
    private static final Pattern COMMENT_OR_STRING = Pattern.compile(
            "//[^\\n]*|/\\*(?s:.*?)\\*/|\"\"\"(?s:.*?)\"\"\"|\"(?:[^\"\\\\\\n]|\\\\.)*\"|'(?:[^'\\\\\\n]|\\\\.)+'");

    @Test
    void noTestPausesForAGuessedTime() throws IOException {
        var offenders = new StringBuilder();
        for (var root : ROOTS) {
            try (Stream<Path> files = Files.walk(Path.of(root))) {
                for (var file : files.filter(f -> f.toString().endsWith(".java")).sorted().toList()) {
                    var name = file.toString().replace('\\', '/');
                    if (EXEMPT.stream().anyMatch(name::endsWith)) continue;
                    for (var line : offenders(Files.readString(file))) {
                        offenders.append(file).append(':').append(line).append('\n');
                    }
                }
            }
        }
        assertEquals("", offenders.toString(),
                "wait for the event through Eventually, or move a clock the code under test reads;"
                        + " design/testing.md \"Waiting for another thread or process\" says which event settles what");
    }

    @Test
    void theGateSeesEveryPause() {
        assertEquals(List.of(1), offenders("Thread.sleep(200);"));
        assertEquals(List.of(2), offenders("while (!done()) {\n TimeUnit.MILLISECONDS.sleep(5);\n}"));
        assertEquals(List.of(1), offenders("unit . sleep(1);"), "a TimeUnit held in a variable");
        assertEquals(List.of(1), offenders("LockSupport.parkNanos(1_000);"));
        assertEquals(List.of(1), offenders("while (!flag.get()) Thread.onSpinWait();"));
        assertEquals(List.of(1), offenders("Thread.yield();"));
        assertEquals(List.of(1), offenders("import static java.lang.Thread.sleep;"), "called by its bare name after that");
        assertEquals(List.of(1), offenders("Thread.sleep(5); // pause is the test: no comment excuses it"));
    }

    @Test
    void theGateSeesATimerThatStandsInForASleep() {
        assertEquals(List.of(1), offenders("vertx.setTimer(50, id -> check());"));
        assertEquals(List.of(2), offenders("req.response();\nthis.vertx.setPeriodic(20, id -> more());"));
        assertEquals(List.of(1), offenders("ProxyClock.SYSTEM.setTimer(vertx, 50, id -> check());"), "a clock no test moves");
        assertEquals(List.of(1), offenders("CompletableFuture.delayedExecutor(1, SECONDS).execute(check);"));
        assertEquals(List.of(1), offenders("Executors.newSingleThreadScheduledExecutor();"));
        assertEquals(List.of(1), offenders("new ScheduledThreadPoolExecutor(1).schedule(check, 1, SECONDS);"));
        assertEquals(List.of(1), offenders("vertx.timer(1, SECONDS).onComplete(done -> check());"));
        assertTrue(offenders("CLOCK.setTimer(vertx, 50, id -> check());").isEmpty(), "a clock the test moves");
        assertTrue(offenders("proxy.upstream.clock.setTimer(vertx, 50, id -> check());").isEmpty(), "the same");
    }

    @Test
    void theGateSeesABoundedWaitNobodyCanEnd() {
        assertEquals(List.of(1), offenders("new CountDownLatch(1).await(200, MILLISECONDS);"));
        assertEquals(List.of(1), offenders("new CompletableFuture<Void>().get(1, SECONDS);"));
        assertEquals(List.of(1), offenders("new java.util.concurrent.Semaphore(0).tryAcquire(1, SECONDS);"));
        assertTrue(offenders("new CountDownLatch(1).await();").isEmpty(), "a stand-in that runs until it is killed");
    }

    @Test
    void theGateSeesAnAssertionThatAWaitTimedOut() {
        assertEquals(List.of(1), offenders("assertFalse(latch.await(150, MILLISECONDS), \"it ran\");"));
        assertEquals(List.of(1), offenders("assertFalse(\n thread.join(Duration.ofMillis(200)));"));
        assertEquals(List.of(1), offenders("assertNull(queue.poll(1, java.util.concurrent.TimeUnit.SECONDS));"));
        assertEquals(List.of(1), offenders("assertFalse(process.waitFor(1, TimeUnit.SECONDS));"));
        assertEquals(List.of(1), offenders("assertFalse(Eventually.holdsWithin(PERIOD, () -> ran.get()));"));
        assertEquals(List.of(2), offenders("start();\nassertThrows(TimeoutException.class, () -> done.get(300, MILLISECONDS));"));
        assertEquals(List.of(1), offenders("assertThrows(java.util.concurrent.TimeoutException.class, () -> f.get(1, SECONDS));"));
    }

    @Test
    void theGateLetsThroughAWaitForAnEvent() {
        assertTrue(offenders("Eventually.await(\"done\", () -> done());").isEmpty());
        assertTrue(offenders("assertTrue(latch.await(5, TimeUnit.SECONDS));").isEmpty());
        assertTrue(offenders("assertFalse(done());\nassertTrue(latch.await(5, SECONDS));").isEmpty(), "each on its own");
        assertTrue(offenders("assertFalse(answer.get(5, TimeUnit.SECONDS));").isEmpty(), "a wait for an answer, which is false");
        assertTrue(offenders("assertNull(queue.poll());").isEmpty(), "a look, not a wait");
        assertTrue(offenders("assertThrows(SocketTimeoutException.class, () -> connect());").isEmpty(), "a socket's own timeout");
        assertTrue(offenders("// Thread.sleep(5);\nlog(\"Thread.sleep(1)\");").isEmpty(), "in a comment or a string");
        assertTrue(offenders("sh(\"sleep 600\");").isEmpty(), "a process that runs until it is stopped");
    }

    /** The 1-based lines of {@code source} that pause, or assert that a wait timed out. */
    static List<Integer> offenders(String source) {
        var code = blank(source);
        var result = new ArrayList<Integer>();
        for (var pattern : List.of(PAUSE, TIMER, NOBODY_ENDS, RAN_OUT)) {
            var use = pattern.matcher(code);
            while (use.find()) result.add(line(code, use.start()));
        }
        var denial = DENIAL.matcher(code);
        while (denial.find()) {
            if (TIMED_WAIT.matcher(code.substring(denial.end(), close(code, denial.end()))).find()) {
                result.add(line(code, denial.start()));
            }
        }
        return result.stream().distinct().sorted().toList();
    }

    private static int line(String code, int at) {
        return 1 + (int) code.substring(0, at).chars().filter(c -> c == '\n').count();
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

    /** The offset just past the bracket that closes the one at {@code open}. */
    private static int close(String code, int open) {
        int depth = 0;
        for (int i = open; i < code.length(); i++) {
            char c = code.charAt(i);
            if (c == '(' || c == '{' || c == '[') depth++;
            else if ((c == ')' || c == '}' || c == ']') && --depth == 0) return i + 1;
        }
        return code.length();
    }
}
