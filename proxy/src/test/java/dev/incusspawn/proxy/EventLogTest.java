package dev.incusspawn.proxy;

import dev.incusspawn.config.Jjq;
import io.vertx.core.buffer.Buffer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class EventLogTest {

    @TempDir
    Path dir;

    @Test
    void anEndedModelCallIsOneLineWithItsTokensAndNoContent() throws Exception {
        var file = dir.resolve("events/events.jsonl");
        var now = new AtomicLong(1_000);
        var activity = new ApiActivity(now::get);
        try (var log = new EventLog(file)) {
            activity.recordTo(log);
            var call = activity.begin("w", "2026-01-01T00:00:00Z", 0).to("api.anthropic.com");
            call.respond(200, "text/event-stream", null);
            call.accept(Buffer.buffer("data: {\"type\":\"message_start\",\"message\":{\"model\":\"claude-x\","
                    + "\"content\":[{\"text\":\"SECRET\"}],\"usage\":{\"input_tokens\":7,\"output_tokens\":1}}}\n"
                    + "data: {\"type\":\"message_delta\",\"usage\":{\"output_tokens\":9}}\n"));
            now.set(1_250);
            call.end();
            call.end();
            log.flush();
        }
        var lines = Files.readAllLines(file);
        assertEquals(1, lines.size(), "ended once, logged once");
        var line = Jjq.parseForeign(lines.get(0).getBytes(), "line");
        assertEquals("model", line.path("kind").asText());
        assertEquals("w", line.path("instance").asText());
        assertEquals("2026-01-01T00:00:00Z", line.path("incarnation").asText());
        assertEquals("api.anthropic.com", line.path("domain").asText());
        assertEquals("claude-x", line.path("model").asText());
        assertEquals(200, line.path("status").asLong(0));
        assertEquals(250, line.path("ms").asLong(0));
        assertEquals(7, line.path("input_tokens").asLong(0));
        assertEquals(9, line.path("output_tokens").asLong(0));
        assertFalse(lines.get(0).contains("SECRET"), "no response content");
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    }

    @Test
    void aFailedCallIsLoggedWithItsStatusAndNoModel() throws Exception {
        var file = dir.resolve("events.jsonl");
        var activity = new ApiActivity();
        try (var log = new EventLog(file)) {
            activity.recordTo(log);
            var call = activity.begin("w", "", 0).to("api.anthropic.com");
            call.respond(529, "application/json", null);
            call.end();
            log.flush();
        }
        var line = Jjq.parseForeign(Files.readAllLines(file).get(0).getBytes(), "line");
        assertEquals(529, line.path("status").asLong(0));
        assertEquals("", line.path("model").asText());
    }

    @Test
    void theFileRollsOverAndKeepsABoundedNumberOfOlderOnes() throws Exception {
        var file = dir.resolve("events.jsonl");
        try (var log = new EventLog(file, 4096)) {
            // Each line is about 250 bytes: enough of them to roll the file more than KEPT times
            for (int i = 0; i < 16 * (EventLog.KEPT + 2); i++) {
                log.modelCall(new EventLog.ModelCall(Instant.EPOCH, "w", "", "d", "m", 200, 1, 1, 1, 1, 1));
                if (i % 50 == 0) log.flush();
            }
            log.flush();
        }
        for (int n = 1; n <= EventLog.KEPT; n++) assertTrue(Files.exists(dir.resolve("events.jsonl." + n)), "kept " + n);
        assertFalse(Files.exists(dir.resolve("events.jsonl." + (EventLog.KEPT + 1))), "older ones are deleted");
        assertTrue(Files.size(file) <= 4096);
    }

    @Test
    void aRolloverRetriedAfterItFailedHalfwayNeitherFoldsNorRemovesAnOlderFile() throws Exception {
        // What a rollover leaves when it moved .3 to .4 and .2 to .3, then failed to move .1: a gap at .2
        var file = dir.resolve("events.jsonl");
        Files.writeString(file, "x".repeat(4000) + "\n");
        Files.writeString(dir.resolve("events.jsonl.1"), "was-1\n");
        Files.writeString(dir.resolve("events.jsonl.3"), "was-2\n");
        Files.writeString(dir.resolve("events.jsonl.4"), "was-3\n");
        try (var log = new EventLog(file, 4096)) {
            log.modelCall(new EventLog.ModelCall(Instant.EPOCH, "w", "", "d", "m", 200, 1, 1, 1, 1, 1));
            log.flush();
        }
        assertEquals("x".repeat(4000) + "\n", Files.readString(dir.resolve("events.jsonl.1")));
        assertEquals("was-1\n", Files.readString(dir.resolve("events.jsonl.2")));
        assertEquals("was-2\n", Files.readString(dir.resolve("events.jsonl.3")));
        assertEquals("was-3\n", Files.readString(dir.resolve("events.jsonl.4")), "the retry folded or removed the oldest file");
        assertFalse(Files.exists(dir.resolve("events.jsonl.sums")), "nothing was folded");
        assertEquals(1, Files.readAllLines(file).size());
    }

    @Test
    void anUnusableDirectoryNeverThrowsAtTheCaller() throws Exception {
        var blocked = dir.resolve("file");
        Files.writeString(blocked, "x");
        try (var log = new EventLog(blocked.resolve("sub/events.jsonl"))) {
            log.modelCall(new EventLog.ModelCall(Instant.EPOCH, "w", "", "d", "m", 200, 1, 1, 1, 1, 1));
            log.flush();
        }
    }

    @Test
    void aLogThatCouldNotWriteWritesAgainOnceItCan() throws Exception {
        var blocked = dir.resolve("blocked");
        Files.writeString(blocked, "x");
        var file = blocked.resolve("events.jsonl");
        try (var log = new EventLog(file)) {
            log.modelCall(new EventLog.ModelCall(Instant.EPOCH, "w", "", "d", "m", 200, 1, 1, 1, 1, 1));
            log.flush();
            Files.delete(blocked);
            log.modelCall(new EventLog.ModelCall(Instant.EPOCH, "w", "", "d", "m", 200, 1, 1, 1, 1, 1));
            log.flush();
        }
        var lines = Files.readAllLines(file).stream().filter(l -> !l.isBlank()).toList();
        assertEquals(2, lines.size(), "the lost line is reported, then the new one is written");
        assertTrue(lines.get(0).contains("\"dropped\"") && lines.get(0).contains("\"lines\":1"));
        assertTrue(lines.get(1).contains("\"model\""));
    }

    @Test
    void anEventThatCannotBeWrittenCostsItsLineAndTheLogGoesOn() throws Exception {
        var file = dir.resolve("events.jsonl");
        try (var log = new EventLog(file)) {
            // Serialized on the writer thread: a null time throws there, never at the caller
            log.modelCall(new EventLog.ModelCall(null, "w", "", "d", "m", 200, 1, 1, 1, 1, 1));
            log.flush();
            log.modelCall(new EventLog.ModelCall(Instant.EPOCH, "w", "", "d", "m", 200, 1, 1, 1, 1, 1));
            log.flush();
        }
        var lines = Files.readAllLines(file);
        assertEquals(2, lines.size(), "the lost line is reported, then the next one is written");
        assertTrue(lines.get(0).contains("\"dropped\"") && lines.get(0).contains("\"lines\":1"));
        assertTrue(lines.get(1).contains("\"model\""));
    }

    @Test
    void nothingIsLoggedUnlessALogIsGiven() {
        var activity = new ApiActivity();
        activity.begin("w", "", 0).end();
    }

    @Test
    void theOldestFileIsFoldedIntoSumsThatTheReaderStillTotals() throws Exception {
        var file = dir.resolve("events.jsonl");
        int calls = 16 * (EventLog.KEPT + 3);
        try (var log = new EventLog(file, 4096)) {
            log.push(new EventLog.Push(Instant.parse("2026-01-01T00:00:00Z"), "w", "inc", "o/r", 200, 1,
                    java.util.List.of("refs/heads/fix"), java.util.List.of()));
            for (int i = 0; i < calls; i++) {
                log.modelCall(new EventLog.ModelCall(Instant.now().minusSeconds(86400 + calls).plusSeconds(i), "w", "inc",
                        "d", "m", 200, 1, 1, 2, 3, 4));
                if (i % 20 == 0) log.flush();
            }
            log.flush();
        }
        assertTrue(Files.exists(dir.resolve("events.jsonl.sums")));
        assertFalse(Files.exists(dir.resolve("events.jsonl." + (EventLog.KEPT + 1))));
        var effort = dev.incusspawn.proxy.EventLogReader.read(file).of("w", "inc");
        assertEquals(calls, effort.modelCalls(), "every call is in the totals, folded or not");
        assertEquals(calls * 2L, effort.outputTokens());
        assertEquals(1, effort.branches().size(), "the push line of a deleted file is kept as written");
    }

    @Test
    void aFileFoldedBeforeACrashIsNotSummedTwiceAndAnUnfoldableOneStays() throws Exception {
        var file = dir.resolve("events.jsonl");
        var old = dir.resolve("events.jsonl.4");
        Files.writeString(old, "{\"t\":\"2026-01-01T00:00:00Z\",\"kind\":\"model\",\"instance\":\"w\","
                + "\"incarnation\":\"i\",\"model\":\"m\",\"status\":529,\"output_tokens\":5}\n"
                + "{\"t\":\"2026-01-01T00:00:01Z\",\"kind\":\"instance\",\"x\":1,\"future\":{\"a\":[1]}}\n");
        EventLogFold.fold(file, old, Instant.parse("2026-02-01T00:00:00Z"));
        EventLogFold.fold(file, old, Instant.parse("2026-02-01T00:00:00Z")); // deletion never happened
        var sums = Files.readString(dir.resolve("events.jsonl.sums"));
        assertTrue(sums.contains("\"calls\":1"), sums);
        assertTrue(sums.contains("\"kind\":\"instance\""), "small lines are kept");
        assertEquals(1, sums.lines().filter(l -> l.contains("model_sum")).count());
        Files.delete(old);
        assertEquals(1, dev.incusspawn.proxy.EventLogReader.read(file).of("w", "i").modelCalls());
        Files.writeString(old, "{\"t\":\"2026-01-01T00:00:00Z\",\"kind\":\"model\",\"instance\":\"w\","
                + "\"incarnation\":\"i\",\"model\":\"m\",\"status\":529,\"output_tokens\":5}\n"
                + "{\"t\":\"2026-01-01T00:00:01Z\",\"kind\":\"instance\",\"x\":1,\"future\":{\"a\":[1]}}\n");
        // A sums path that cannot be written leaves the old file for the next rollover
        Files.delete(dir.resolve("events.jsonl.sums"));
        Files.createDirectory(dir.resolve("events.jsonl.sums"));
        assertThrows(java.io.IOException.class, () -> EventLogFold.fold(file, old, Instant.now()));
        assertTrue(Files.exists(old));
    }

    @Test
    void aFoldThatFailsEveryTimeNeitherStopsTheLogRollingNorRefoldsPerLine() throws Exception {
        var file = dir.resolve("events.jsonl");
        // The sums path is a directory, so every fold fails
        Files.createDirectory(dir.resolve("events.jsonl.sums"));
        int lines = 16 * (EventLog.KEPT + 2 + 3 * EventLog.MAX_FOLD_FAILURES);
        try (var log = new EventLog(file, 4096)) {
            for (int i = 0; i < lines; i++) {
                log.modelCall(new EventLog.ModelCall(Instant.now(), "w", "", "d", "m", 200, 1, 1, 1, 1, 1));
                if (i % 20 == 0) log.flush();
            }
            log.flush();
        }
        assertFalse(Files.exists(dir.resolve("events.jsonl." + (EventLog.KEPT + 1))));
        assertTrue(Files.size(file) <= 4096, "the current file still rolls");
        long total = 0;
        try (var s = Files.list(dir)) {
            for (var f : (Iterable<Path>) s.filter(Files::isRegularFile)::iterator) total += Files.size(f);
        }
        assertTrue(total < 4096L * (EventLog.KEPT + 1 + 2 * EventLog.MAX_FOLD_FAILURES), "bounded: " + total);
    }

    /** A fold's temporary copy is named per write, so the next fold removes one a crash left, never letting them pile up. */
    @Test
    void aCopyACrashLeftBesideTheAggregateIsRemovedByTheNextFold() throws Exception {
        var file = dir.resolve("events.jsonl");
        var old = dir.resolve("events.jsonl.4");
        Files.writeString(old, "{\"t\":\"2026-01-01T00:00:00Z\",\"kind\":\"model\",\"instance\":\"w\","
                + "\"incarnation\":\"i\",\"model\":\"m\",\"status\":200,\"output_tokens\":5}\n");
        var leftover = Files.writeString(dir.resolve(".events.jsonl.sums.4821.tmp"), "half an aggregate");
        var anothers = Files.writeString(dir.resolve(".events.jsonl.4821.tmp"), "not the aggregate's");

        EventLogFold.fold(file, old, Instant.parse("2026-02-01T00:00:00Z"));

        assertFalse(Files.exists(leftover));
        assertTrue(Files.exists(anothers), "another file's copy is not the aggregate's to remove");
        assertEquals("rw-------", PosixFilePermissions.toString(
                Files.getPosixFilePermissions(dir.resolve("events.jsonl.sums"))));
    }

    /** A copy that cannot be removed never fails the fold, so it never counts toward deleting a rolled file unfolded. */
    @Test
    void aLeftoverThatCannotBeRemovedDoesNotFailTheFold() throws Exception {
        var file = dir.resolve("events.jsonl");
        var old = dir.resolve("events.jsonl.4");
        Files.writeString(old, "{\"t\":\"2026-01-01T00:00:00Z\",\"kind\":\"model\",\"instance\":\"w\","
                + "\"incarnation\":\"i\",\"model\":\"m\",\"status\":200,\"output_tokens\":5}\n");
        // A directory that is not empty cannot be deleted, at a new copy's name and at the old fixed one
        var stuck = Files.createDirectories(dir.resolve(".events.jsonl.sums.4821.tmp/inside"));
        var legacy = Files.createDirectories(dir.resolve("events.jsonl.sums.tmp/inside"));

        EventLogFold.fold(file, old, Instant.parse("2026-02-01T00:00:00Z"));

        assertTrue(Files.exists(stuck) && Files.exists(legacy), "neither could be removed");
        Files.delete(old); // as the caller does once the fold returned
        assertEquals(1, EventLogReader.read(file).of("w", "i").modelCalls());
    }

    @Test
    void proxyStopWritesWhatIsQueuedAndThenTakesNoMore() throws Exception {
        var file = dir.resolve("events.jsonl");
        var vertx = io.vertx.core.Vertx.vertx();
        try {
            var proxy = new MitmProxy(vertx, "127.0.0.1", 0, 0, "127.0.0.1",
                    new ProxyCredentials("", "", false, "", "", java.util.List.of()));
            var log = new EventLog(file, 4096);
            proxy.apiActivity.recordTo(log);
            log.modelCall(call("before"));

            proxy.stop();

            assertEquals(1, EventLogReader.read(file).of("w", "before").modelCalls(),
                    "what was queued is written before proxy.stop() returns");
            log.modelCall(call("after"));
            log.flush();
            assertEquals(0, EventLogReader.read(file).of("w", "after").modelCalls(),
                    "a stopped proxy's log takes no more lines");
        } finally {
            vertx.close().toCompletionStage().toCompletableFuture().get(5, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    @Test
    void closeByWritesEveryQueuedLineBeforeTheWriterEnds() throws Exception {
        var file = dir.resolve("events.jsonl");
        var log = new EventLog(file);
        for (int i = 0; i < 500; i++) log.modelCall(call("burst"));

        log.closeBy(System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(30));

        assertEquals(500, EventLogReader.read(file).of("w", "burst").modelCalls());
    }

    private static EventLog.ModelCall call(String incarnation) {
        return new EventLog.ModelCall(Instant.parse("2026-01-01T00:00:00Z"),
                "w", incarnation, "api.anthropic.com", "claude", 200, 10, 5, 6, 0, 0);
    }
}
