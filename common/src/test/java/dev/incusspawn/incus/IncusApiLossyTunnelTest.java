package dev.incusspawn.incus;

import dev.incusspawn.util.Eventually;
import java.time.Duration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.util.ThreadStack;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link IncusApi} exec and probing against a {@link LossyIncusServer} that behaves like the
 * macOS vfkit tunnel did before isx-vm replaced it (#2031): close frames and EOF never arrive, output keeps flowing after the process
 * exits, and a wedged tunnel accepts connections without answering. Each test pins one
 * compensation that otherwise only a Mac would exercise.
 */
class IncusApiLossyTunnelTest {

    private LossyIncusServer server;
    private int openBefore;

    @BeforeEach
    void start() throws IOException {
        server = new LossyIncusServer();
        openBefore = UnixSocketTransport.openConnectionCount();
    }

    @AfterEach
    void stop() throws IOException {
        server.close();
        assertEquals(openBefore, UnixSocketTransport.openConnectionCount(),
                "every connection opened by the test must be closed and its permit released");
    }

    /**
     * The kill's grace and the probes' timeout in the tests that wait them out: Incus and the
     * transport take whole seconds, so one, rather than production's three (#3425).
     */
    private static final int SHORT_BOUND_SECONDS = 1;

    private IncusApi api() {
        return new IncusApi(new UnixSocketTransport(server.socketPath()));
    }

    /** {@link #api()} with the kill's grace lowered to {@link #SHORT_BOUND_SECONDS}. */
    private IncusApi shortGraceApi() {
        var api = api();
        api.killGraceSeconds = SHORT_BOUND_SECONDS;
        return api;
    }

    private IncusApi api(IncusApi.DrainClock clock) {
        return new IncusApi(new UnixSocketTransport(server.socketPath()), IncusApi.WS_PING_INTERVAL_MS, clock);
    }

    private static final String EXEC_PATH = "/1.0/instances/c1/exec";

    private IncusClient.ExecResult exec(IncusApi api) {
        return api.execCapture("c1", List.of("true"), null, null, null, null);
    }

    @Test
    @Timeout(10)
    void healthyTunnelCompletesOnCloseFrames() {
        server.stdout = "out";
        server.stderr = "err";
        server.exitCode = 3;
        var result = exec(api());
        assertEquals(new IncusClient.ExecResult(3, "out", "err"), result);
    }

    @Test
    @Timeout(10)
    void anExecWhosePostGotNoAnswerIsPostedAgain() {
        server.fault = LossyIncusServer.Fault.LOSE_FIRST_EXEC_ANSWER;
        server.stdout = "out";
        assertEquals(new IncusClient.ExecResult(0, "out", ""), exec(api()));
        assertEquals(2, server.requestCount("POST " + EXEC_PATH));
    }

    @Test
    @Timeout(10)
    void aForcedDeleteWhoseStopGotNoAnswerStopsAgainBeforeItDeletes() {
        server.fault = LossyIncusServer.Fault.LOSE_FIRST_STATE_ANSWER;
        server.instanceStatus = "Running";
        new IncusClient(api()).delete("c1", true);
        var changes = server.requests.stream().filter(r -> !r.startsWith("GET ")).toList();
        assertEquals(List.of("PUT /1.0/instances/c1/state", "PUT /1.0/instances/c1/state",
                "DELETE /1.0/instances/c1"), changes);
    }

    @Test
    @Timeout(10)
    void execCompletesFromWaitWhenNoCloseFrameEverArrives() {
        server.sendCloseFrames = false; // as under vfkit: the fds stay open and silent forever
        server.stdout = "hello";
        server.stderr = "warning";
        server.exitCode = 7;
        long start = System.nanoTime();
        var result = exec(api());
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertEquals(new IncusClient.ExecResult(7, "hello", "warning"), result,
                "the exit code comes from the operation /wait, the output from the drain");
        assertTrue(elapsedMs < 3000,
                "an idle drain must close the fds promptly, not wait out the ceiling: " + elapsedMs + "ms");
    }

    @Test
    @Timeout(30)
    void aCaptureKeepsBothEndsOfOutputPastItsBoundAndNoMore() {
        // A guest printing far more than isx reads: a cat of a file its root linked to a huge one
        server.stdoutFiller = 2L * CapturedOutput.KEPT + 1024 * 1024;
        server.stdout = "the end\n";
        var result = exec(api());
        assertEquals(0, result.exitCode());
        assertTrue(result.stdout().forParsing().length() <= 2 * CapturedOutput.KEPT + 100,
                "held in bounded memory: " + result.stdout().forParsing().length());
        assertTrue(result.stdout().forParsing().startsWith("xxxx"));
        assertTrue(result.stdout().forParsing().endsWith("x\nthe end\n") || result.stdout().forParsing().endsWith("xthe end\n"),
                "the end of the output is kept");
        assertTrue(result.stdout().contains("\n[isx left out " + (1024 * 1024 + "the end\n".length())
                + " bytes of this output]\n"), "and says how much was left out");
    }

    @Test
    @Timeout(10)
    void aBoundedCaptureOfEndlessOutputIsKilledAndFails() {
        server.streamsForever = true;
        server.diesOnSignal = true;
        long start = System.nanoTime();
        var e = assertThrows(IncusException.class, () -> api().execCaptureWithin("c1",
                List.of("cat", "/etc/resolv.conf"), 0, 0, null, Map.of(), Duration.ofMillis(300), 4096));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertEquals(List.of(IncusApi.signalMessage(9)), server.controlMessages, "killed through the control fd");
        assertTrue(e.getMessage().contains("killed"), e.getMessage());
        assertTrue(elapsedMs < 2500, "the limit, rounded up to Incus's whole-second wait, then the kill: " + elapsedMs + "ms");
    }

    @Test
    @Timeout(10)
    void aBoundedCaptureOfMoreThanItsBoundFails() {
        server.stdoutFiller = 4097;
        var e = assertThrows(IncusException.class, () -> api().execCaptureWithin("c1",
                List.of("cat", "/etc/resolv.conf"), 0, 0, null, Map.of(), Duration.ofSeconds(30), 4096));
        assertEquals("A command isx ran in c1 printed more than 4096 bytes, more than isx reads from it", e.getMessage());
    }

    @Test
    @Timeout(10)
    void aBoundedStreamOfEndlessOutputHandsOnAtMostItsBoundAndFails() {
        // A probe writes into the caller's own buffer: that buffer, not a capture, has to stay small
        server.streamsForever = true;
        server.diesOnSignal = true;
        var out = new java.io.ByteArrayOutputStream();
        assertThrows(IncusException.class, () -> api().execStreamWithin("c1", List.of("sh", "-c", "probe"),
                1000, 1000, "/home/agentuser", Map.of(), out, null, Duration.ofMillis(300), 4096));
        assertEquals(4096, out.size(), "handed on its bound, and not a byte more");
    }

    @Test
    @Timeout(10)
    void aBoundedStreamOfMoreThanItsBoundFailsOnceTheCommandEnded() {
        server.stdoutFiller = 4097;
        var out = new java.io.ByteArrayOutputStream();
        var e = assertThrows(IncusException.class, () -> api().execStreamWithin("c1", List.of("sh", "-c", "probe"),
                1000, 1000, "/home/agentuser", Map.of(), out, null, Duration.ofSeconds(30), 4096));
        assertEquals("A command isx ran in c1 printed more than 4096 bytes, more than isx reads from it", e.getMessage());
        assertEquals(4096, out.size());
    }

    @Test
    @Timeout(10)
    void aBoundedCaptureWithinItsBoundIsAnswered() {
        server.stdout = "nameserver 10.0.0.1\n";
        server.stderr = "warn";
        server.exitCode = 2;
        assertEquals(new IncusClient.ExecResult(2, "nameserver 10.0.0.1\n", "warn"), api().execCaptureWithin("c1",
                List.of("cat", "/etc/resolv.conf"), 0, 0, null, Map.of(), Duration.ofSeconds(30), 4096));
    }

    @Test
    @Timeout(10)
    void anOperationThatFailedHasNoExitCodeToReport() {
        // The command may never have run: a probe must not read that as a clean, empty answer.
        server.finalStatus = "Failure";
        var said = RecordingOutput.during(() -> assertEquals(-1, exec(api()).exitCode()));
        assertEquals(List.of(), said.warnings(), "a probe's -1 is its answer, never news");
        assertEquals("The exit code of a command in c1 is unknown: Incus ended its operation as Failure."
                + " Incus said: forkexec failed.", IncusApi.lastExecFailure(),
                "Incus's reason is kept for the caller that has to say why (#2711)");
        assertEquals(0, server.requestCount("GET /1.0/instances/c1"), "it costs no read of the instance");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Timed out attaching to the instance", "Failed to retrieve PID of executing child process"})
    @Timeout(10)
    void anExecIncusCouldNotAttachIsRunAgain(String reason) {
        // liblxc stalls now and then just after a start; the command never ran, and the next exec attaches (#3414)
        server.attachErr = reason;
        server.attachFailures.set(1);
        server.stdout = "out";
        assertEquals(new IncusClient.ExecResult(0, "out", ""), exec(api()));
        assertEquals(2, server.requestCount("POST " + EXEC_PATH), "one more post after the failed attach");
    }

    @Test
    @Timeout(10)
    void anExecThatNeverAttachesSaysWhyIncusGaveUp() {
        server.attachFailures.set(IncusApi.ATTACH_RETRIES + 1);
        var result = exec(api());
        assertEquals(-1, result.exitCode());
        assertEquals(IncusApi.ATTACH_RETRIES + 1, server.requestCount("POST " + EXEC_PATH));
        var e = assertThrows(IncusException.class, () -> result.assertSuccess("Failed to prepare the build"));
        assertEquals("Failed to prepare the build: The exit code of a command in c1 is unknown: Incus ended its"
                + " operation as Failure. Incus said: Timed out attaching to the instance.", e.getMessage(),
                "the reason is what a person reads, never an empty message");
    }

    @Test
    @Timeout(10)
    void anExecThatFailedForAnotherReasonIsNotRunAgain() {
        server.finalStatus = "Failure";
        assertEquals(-1, exec(api()).exitCode());
        assertEquals(1, server.requestCount("POST " + EXEC_PATH), "the command may have run");
    }

    @Test
    @Timeout(10)
    void anExecWithStdinIsNotRunAgain() {
        server.attachFailures.set(1);
        int exit = api().execGuest("c1", List.of("cat"), null, null, null, Map.of(),
                new java.io.ByteArrayInputStream("input".getBytes(StandardCharsets.UTF_8)),
                new ByteArrayOutputStream(), new ByteArrayOutputStream(), null, 0);
        assertEquals(-1, exit);
        assertEquals(1, server.requestCount("POST " + EXEC_PATH), "its input may be spent");
    }

    @Test
    @Timeout(10)
    void anExecWithAnExitCodeKeepsNoFailure() {
        server.finalStatus = "Failure";
        exec(api());
        server.finalStatus = "Success";
        assertEquals(0, exec(api()).exitCode());
        assertNull(IncusApi.lastExecFailure(), "the reason belongs to the exec that had no exit code");
    }

    @Test
    @Timeout(10)
    void aBatchedExecThatFailedKeepsWhyFromItsEvent() throws Exception {
        server.finalStatus = "Failure";
        var api = api();
        try (var batch = api.openProbeBatch()) {
            assertEquals(-1, probe(api, new ByteArrayOutputStream()));
        }
        assertEquals(0, server.waits.get(), "the end came from the event");
        assertNotNull(IncusApi.lastExecFailure());
        assertTrue(IncusApi.lastExecFailure().contains("Incus said: forkexec failed"), IncusApi.lastExecFailure());
    }

    @Test
    @Timeout(10)
    void waitIsReissuedWhileTheOperationIsStillRunning() {
        server.runningWaits = 3; // three long-poll windows elapse before the command exits
        server.exitCode = 5;
        assertEquals(5, exec(api()).exitCode());
        assertEquals(4, server.waits.get(), "a Running answer must be re-polled, not taken as the result");
    }

    @ParameterizedTest
    @ValueSource(strings = {"gone", "Stopped", "Stopping"})
    @Timeout(10)
    void anOperationLostWithItsInstanceIsNoNews(String state) {
        // Stopping or deleting an instance takes its exec operation with it: /wait answers 404.
        server.waitHttpStatus = 404;
        server.instanceStatus = state.equals("gone") ? null : state;
        var said = RecordingOutput.during(() -> assertEquals(-1, exec(api()).exitCode()));
        assertEquals(List.of(), said.warnings(), "the instance's own end explains the lost operation");
        assertEquals(1, server.requestCount("GET /1.0/instances/c1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Running", "Error", "Frozen"})
    @Timeout(10)
    void anOperationLostUnderAnInstanceStillUpIsWarnedOf(String state) {
        server.waitHttpStatus = 404;
        server.instanceStatus = state;
        var said = RecordingOutput.during(() -> assertEquals(-1, exec(api()).exitCode()));
        assertEquals(1, said.warnings().size(), "nothing explains the lost operation: " + said.warnings());
        var warning = said.warnings().getFirst();
        assertTrue(warning.startsWith("The exit code of a command in c1 is unknown: Incus answered HTTP 404"), warning);
        // What says whether starvation lost it (#2527): this exec waited for no connection.
        assertTrue(warning.contains(", 0.0 s of that spent waiting for a connection ("), warning);
    }

    @Test
    @Timeout(10)
    void aTimedExecLostWithItsInstanceIsNoNewsEither() {
        server.waitHttpStatus = 404;
        server.instanceStatus = null;
        var said = RecordingOutput.during(() -> assertEquals(-1, api().execStreamWithin("c1", List.of("true"),
                null, null, null, null, null, null, Duration.ofSeconds(30))));
        assertEquals(List.of(), said.warnings());
        assertEquals(1, server.requestCount("GET /1.0/instances/c1"), "read with its bound");
    }

    @Test
    @Timeout(15)
    void aTimedExecDoesNotWaitOutAStalledInstanceRead() {
        server.waitHttpStatus = 404;
        server.instanceStatus = null;
        server.instanceReadStalls = true;
        long start = System.nanoTime();
        var said = RecordingOutput.during(() -> assertEquals(-1, shortGraceApi().execStreamWithin("c1", List.of("true"),
                null, null, null, null, null, null, Duration.ofSeconds(30))));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(elapsedMs < 4000, "the instance read has the kill's grace, no more: " + elapsedMs + "ms");
        assertEquals(1, said.warnings().size(), "an unread instance explains nothing: " + said.warnings());
    }

    private IncusException execPastItsLimit() {
        return assertThrows(IncusException.class, () -> shortGraceApi().execStreamWithin("c1", List.of("su", "-", "agentuser"),
                null, null, null, null, null, null, Duration.ofMillis(300)));
    }

    @Test
    @Timeout(10)
    void aCommandPastItsLimitIsKilledAndGivenUpOn() {
        server.runsForever = true;
        server.diesOnSignal = true;
        long start = System.nanoTime();
        var e = execPastItsLimit();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertEquals(List.of(IncusApi.signalMessage(9)), server.controlMessages, "killed through the control fd");
        assertTrue(e.getMessage().contains("killed"), e.getMessage());
        assertTrue(elapsedMs < 2500, "the limit, rounded up to Incus's whole-second wait, then the kill: " + elapsedMs + "ms");
    }

    @Test
    @Timeout(15)
    void aWaitThatOverrunsItsSlackStillKillsTheCommand() throws Exception {
        server.runsForever = true;
        server.waitsStall = true;
        long start = System.nanoTime();
        execPastItsLimit();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(elapsedMs < 6000, "the host is free once the /wait overruns: " + elapsedMs + "ms");
        // The frame is sent before the throw; give the server's reader a moment to see it.
        Eventually.holdsWithin(Duration.ofMillis(1000), () -> !(server.controlMessages.isEmpty()));
        assertEquals(List.of(IncusApi.signalMessage(9)), server.controlMessages,
                "the command is killed on this way out too, not left running in the guest");
    }

    @Test
    @Timeout(15)
    void aCommandTheKillDoesNotEndIsStillGivenUpOn() {
        server.runsForever = true; // a child it left holds its output: the operation never ends
        long start = System.nanoTime();
        var e = execPastItsLimit();
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertEquals(List.of(IncusApi.signalMessage(9)), server.controlMessages, "killed once, not again and again");
        assertTrue(e.getMessage().contains("given up on"), e.getMessage());
        assertTrue(elapsedMs < (1 + SHORT_BOUND_SECONDS + 2) * 1000,
                "bounded by the limit and the grace, never by the command: " + elapsedMs + "ms");
    }

    @Test
    @Timeout(10)
    void aTimedOutExecJoinsItsReaderThreadsBeforeThrowing() {
        server.runsForever = true;
        server.diesOnSignal = true;
        server.stdout = "before-timeout";
        var caller = Thread.currentThread();
        var wrote = new AtomicBoolean();
        var writing = new AtomicBoolean();
        var returned = new AtomicBoolean();
        // A reader is inside its write until the exec's thread waits for it, or returned without doing so
        var slowOut = new OutputStream() {
            @Override
            public void write(int b) {
                write(new byte[]{(byte) b}, 0, 1);
            }

            @Override
            public void write(byte[] b, int off, int len) {
                writing.set(true);
                try {
                    Eventually.await("the exec to join its reader or return",
                            () -> returned.get() || ThreadStack.isIn(caller, IncusApi.class, "joinReaders"));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                writing.set(false);
                wrote.set(true);
            }
        };

        assertThrows(IncusException.class, () -> api().execStreamWithin("c1", List.of("su", "-", "agentuser"),
                null, null, null, null, slowOut, slowOut, Duration.ofMillis(100)));
        var stillWriting = writing.get();
        returned.set(true);
        assertFalse(stillWriting, "reader threads must be joined before execWebSocket throws");
        assertTrue(wrote.get(), "no output reached the reader, so this tested nothing");
    }

    // The trailing chunks are timed by the drain's own polls, never by a sleep in the fake: a
    // sender woken late (#1208, a slow macOS runner) made a gap longer than the drain's window,
    // which the drain rightly read as the output having stopped.
    @Test
    @Timeout(10)
    void drainCapturesOutputThatArrivesAfterCompletion() {
        server.sendCloseFrames = false;
        server.stdout = "a";
        // Each gap is half the drain's idle window, so the drain must keep extending.
        var clock = new PacedClock(OutputDrain.IDLE_MS / 2, List.of("b", "c", "d", "e", "f").iterator(), true);
        assertEquals("abcdef", exec(api(clock)).stdout().forParsing(),
                "output still in flight when /wait returns must not be truncated");
        // Bounded by the ceiling, not by the idle window: a chunk is stamped when a reader takes
        // it, so a late reader moves the drain's end out in drain time too.
        long drainMillis = clock.nanoTime() / 1_000_000;
        assertTrue(drainMillis < OutputDrain.MAX_MS / 2,
                "the drain must end once the output is idle, well before its ceiling: " + drainMillis + "ms of drain time");
    }

    /**
     * The drain's time, advanced only by its own pauses; every {@code gapMillis} of it, the pause
     * that reaches it sends the next chunk. However late any thread wakes, the chunks go out at
     * the drain times they were given, and what was sent is either read or still in the socket by
     * its next poll. With {@code readersKeepUp}, the pause that sends a chunk ends only once a
     * reader has taken all that was sent, so each is read at the drain time it was sent. Without
     * it a reader may never catch up. Neither way does the drain take wall time to speak of.
     */
    private final class PacedClock implements IncusApi.DrainClock {
        private final long pausesPerChunk;
        private final Iterator<String> chunks;
        private final boolean readersKeepUp;
        private final Thread drain = Thread.currentThread();
        /**
         * The frames read, on either output: a reader looks at the time after each. The two sent before the
         * drain count too, stdout's first chunk and stderr's empty frame.
         */
        private final AtomicInteger read = new AtomicInteger();
        private long now;
        private long pauses;
        private int sent = 2;

        PacedClock(long gapMillis, Iterator<String> chunks, boolean readersKeepUp) {
            if (gapMillis <= 0 || gapMillis % OutputDrain.POLL_MS != 0) {
                throw new IllegalArgumentException("a gap is a whole number of drain polls: " + gapMillis);
            }
            this.pausesPerChunk = gapMillis / OutputDrain.POLL_MS;
            this.chunks = chunks;
            this.readersKeepUp = readersKeepUp;
        }

        @Override
        public synchronized long nanoTime() {
            if (Thread.currentThread() != drain) read.incrementAndGet();
            return now;
        }

        @Override
        public void sleep(long millis) {
            String due;
            synchronized (this) {
                now += millis * 1_000_000L;
                due = ++pauses % pausesPerChunk == 0 && chunks.hasNext() ? chunks.next() : null;
            }
            if (due == null) return;
            server.sendStdout(due);
            sent++;
            if (readersKeepUp) awaitRead(read, sent);
        }
    }

    private static void awaitRead(AtomicInteger read, int frames) {
        try {
            Eventually.await("the readers to take " + frames + " frames", () -> read.get() >= frames);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // #1208: bytes that reached the host are output, even while no reader has taken them yet. The
    // drain closed the socket once nothing had been read for its idle window, and closing a
    // socket discards what is waiting in it: a reader held up -- here by a slow sink, on the
    // macOS runner by a late wakeup -- lost the end of the output.
    @Test
    @Timeout(10)
    void drainKeepsOutputWaitingUnreadInTheSocket() {
        server.sendCloseFrames = false;
        server.stdout = "a";
        server.trailingStdout = List.of("b");
        // "c" is sent once the reader has taken "b": sent with it, "c" would be read into the reader's
        // own buffer, which a close does not discard. The drain's time stands still until then.
        var waiting = new CountDownLatch(1);
        // The reader is held at "b" until the drain has given up on the socket, or has waited long
        // past the point where an idle drain would have, and then takes "c" before the drain goes on
        var letGo = new CountDownLatch(1);
        var drain = Thread.currentThread();
        var read = new AtomicInteger();
        var clock = new IncusApi.DrainClock() {
            private final AtomicLong now = new AtomicLong();

            @Override
            public long nanoTime() {
                if (Thread.currentThread() != drain) read.incrementAndGet();
                return now.get();
            }

            @Override
            public void sleep(long millis) {
                try {
                    Eventually.await("c to wait in the socket", () -> waiting.getCount() == 0);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
                if (now.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis)) < TimeUnit.MILLISECONDS.toNanos(3 * OutputDrain.IDLE_MS)) return;
                letGo.countDown();
                awaitRead(read, 3);
            }
        };
        var out = new ByteArrayOutputStream() {
            @Override
            public void write(byte[] b, int off, int len) {
                super.write(b, off, len);
                if (new String(b, off, len, StandardCharsets.UTF_8).equals("b")) {
                    server.sendStdout("c");
                    waiting.countDown();
                    try {
                        Eventually.await("the drain to give up or wait on",
                                () -> letGo.getCount() == 0 || server.stdoutHungUp.getCount() == 0);
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                }
            }
        };
        assertEquals(0, api(clock).execStream("c1", List.of("true"), null, null, null, null, out, null));
        assertEquals("abc", out.toString(StandardCharsets.UTF_8),
                "output waiting in the socket must be read before it is closed");
    }

    @Test
    @Timeout(10)
    void bytesNoReaderWillTakeDoNotHoldTheDrain() {
        server.sendCloseFrames = false;
        server.stdout = "a";
        server.trailingStdout = List.of("b", "c");
        server.trailingInOneWrite = true;
        var out = new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                if (b == 'b') throw new IOException("the sink went away"); // its reader ends, "c" stays in the socket
            }
        };
        long start = System.nanoTime();
        api().execStream("c1", List.of("true"), null, null, null, null, out, null);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(elapsedMs < OutputDrain.MAX_MS / 2,
                "only a live reader's unread bytes extend the drain, not its ceiling: " + elapsedMs + "ms");
    }

    // Regression for #987: the fake decided "every fd is connected" per fd thread, so when all
    // four registered before any of them checked, each started the command and every byte was
    // sent four times. Real Incus starts the command once; so must the fake.
    @Test
    @Timeout(10)
    void commandStartsOnceWhenEveryFdRegistersBeforeAnyChecks() {
        server.sendCloseFrames = false;
        server.stdout = "a";
        server.stderr = "e";
        server.trailingStdout = List.of("b");
        var allRegistered = new CountDownLatch(4);
        var raceForced = new AtomicBoolean(true);
        server.afterFdRegistered = () -> {
            allRegistered.countDown();
            try {
                if (!allRegistered.await(5, TimeUnit.SECONDS)) raceForced.set(false);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        var result = exec(api());
        assertTrue(raceForced.get(), "every fd must have registered before any of them checked");
        assertEquals(new IncusClient.ExecResult(0, "ab", "e"), result);
    }

    // #1084: the trickle is paced by the drain's polls too. A trickle on the fake's own sleep
    // could be woken late past the idle window, which the drain rightly read as the output
    // having stopped, and gave up seconds before its ceiling. Nor do the polls sleep for real:
    // a slow macOS runner overslept each one, and every poll up to the ceiling took the test
    // past its timeout. Bytes left unread extend the drain as much as bytes read.
    @Test
    @Timeout(10)
    void drainIsBoundedWhenOutputNeverStops() {
        server.sendCloseFrames = false;
        // Never idle, never closed: a chunk every half idle window, for as long as the drain polls.
        var clock = new PacedClock(OutputDrain.IDLE_MS / 2, Stream.generate(() -> ".").iterator(), false);
        assertEquals(0, exec(api(clock)).exitCode());
        long drainMillis = clock.nanoTime() / 1_000_000;
        assertTrue(drainMillis >= OutputDrain.MAX_MS && drainMillis < OutputDrain.MAX_MS + OutputDrain.POLL_MS,
                "the drain must extend while output flows and give up at its ceiling: " + drainMillis + "ms of drain time");
    }

    @Test
    @Timeout(10)
    void keepalivePingsReachEveryExecFd() {
        server.sendCloseFrames = false;
        // A quiet command: no output while it runs, and it ends once every fd was pinged twice.
        server.runsUntilPinged = Map.of("control", 2, "1", 2, "2", 2);
        exec(new IncusApi(new UnixSocketTransport(server.socketPath()), 50));
        // Each fd is its own vsock stream and its own forwarder child in the VM, so an inactivity
        // reaper would collect whichever one went quiet -- they all have to be pinged.
        for (var fd : List.of("control", "1", "2")) {
            assertTrue(server.pings(fd) >= 2, "fd " + fd + " got " + server.pings(fd) + " pings");
        }
    }

    @Test
    @Timeout(10)
    void keepalivePingsReachAQuietStdin() throws IOException {
        server.sendCloseFrames = false;
        // The command ends once stdin was pinged twice, never after a fixed time (#2012).
        server.runsUntilPinged = Map.of("0", 2);
        // An ssh-proxy session nobody types into: stdin stays open and sends nothing, and only
        // a ping keeps its forwarder child from reaping the connection.
        try (var quiet = new java.io.PipedInputStream(); var typist = new java.io.PipedOutputStream(quiet)) {
            // Hang up only near the end, so the exec need not wait out an abandoned stdin read.
            Thread.ofVirtual().start(() -> {
                try {
                    dev.incusspawn.util.Eventually.holdsWithin(java.time.Duration.ofSeconds(10), () -> server.pings("0") >= 2);
                    typist.close();
                } catch (Exception ignored) {}
            });
            new IncusApi(new UnixSocketTransport(server.socketPath()), 50).execBidirectional(
                    "c1", List.of("cat"), null, null, null, null,
                    quiet, OutputStream.nullOutputStream(), OutputStream.nullOutputStream());
        }
        assertTrue(server.pings("0") >= 2, "stdin got " + server.pings("0") + " pings");
    }

    @Test
    @Timeout(10)
    void anAbandonedStdinReadDoesNotKeepItsSocket() throws IOException {
        server.sendCloseFrames = false;
        // Nobody ever closes this stdin, as with System.in under ssh-proxy: the exec abandons the
        // read after its grace. The stdin socket must close then, not when the read returns,
        // which stop() checks once the server is gone and the idle HTTP connections with it.
        try (var quiet = new java.io.PipedInputStream(); var typist = new java.io.PipedOutputStream(quiet)) {
            new IncusApi(new UnixSocketTransport(server.socketPath()), 50).execBidirectional(
                    "c1", List.of("cat"), null, null, null, null,
                    quiet, OutputStream.nullOutputStream(), OutputStream.nullOutputStream());
            server.close();
            assertEquals(openBefore, UnixSocketTransport.openConnectionCount(),
                    "the stdin socket outlived the exec");
        }
    }

    /** An {@code isx shell} session against the server, pinging every 50 ms and cut after 300 ms of silence. */
    private boolean shell() throws IOException {
        var api = new IncusApi(new UnixSocketTransport(server.socketPath()), 50);
        api.shellSilenceLimit(300);
        server.interactive = true;
        // Nobody types: stdin ends at once, as a session left alone sends nothing.
        try (var stdin = java.nio.channels.FileChannel.open(Path.of("/dev/null"))) {
            return api.execPty("c1", List.of("bash"), null, null, null, null, 80, 24, null, stdin);
        }
    }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD) // a hung session ignores interrupts
    void aShellOnASilentLinkIsCutAndReadAsALostConnection() throws IOException {
        // The client is alive, but nothing comes back: no output, and no PONG to its pings (#1996).
        // Without a silence limit the session, and the guest's shell with it, lasts forever.
        // The link answers two pings, then goes silent: the count asserted below comes before
        // the silence, never from how many pings a slow runner's timer fits into it (#2020).
        server.runsForever = true;
        server.answersPings = 2;
        assertTrue(shell(), "a silent link must end the session as a lost connection, so the shell reconnects");
        assertTrue(server.pings("control") >= 2, "the control fd was pinged: " + server.pings("control"));
    }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD) // a hung session ignores interrupts
    void aShellOnALinkSilentFromTheStartIsCut() throws IOException {
        // A half-open tunnel that never answers even the first ping must be cut too. No ping
        // count here: how many fit into the silence depends on the runner's timer.
        server.runsForever = true;
        server.answersPings = 0;
        assertTrue(shell(), "a link silent from the start must end the session as a lost connection");
    }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD) // a hung session ignores interrupts
    void aQuietShellWhoseLinkAnswersIsNotCut() throws IOException {
        // Idle for well past the silence limit, but every ping draws a PONG: the link is there.
        // Ten pings 50 ms apart outlast the 300 ms limit. The shell ends on the tenth, not after
        // a fixed time: a slow runner's timer oversleeps each interval (#2012).
        server.runsUntilPinged = Map.of("control", 10);
        long start = System.nanoTime();
        assertFalse(shell(), "the shell exited by itself; that is no lost connection");
        long lastedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertTrue(lastedMillis > 300, "the session must outlast the silence limit: " + lastedMillis + "ms");
        assertTrue(server.pings("control") >= 10, "pinged throughout: " + server.pings("control"));
    }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD) // a hung session ignores interrupts
    void aShellWhoseControlEndsWhileItsCommandRunsIsALostConnection() throws IOException {
        // Control ends as it does when the shell exits, but the operation still runs: the link
        // was cut on its way, by a wake or a restart, and the shell must reconnect (#2851).
        server.cutsControl = true;
        server.runningWaits = 1;
        assertTrue(shell(), "a control socket cut under a running command is a lost connection");
        assertEquals(1, server.waits.get(), "the operation was asked once whether the command finished");
    }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD) // a hung session ignores interrupts
    void aShellThatExitsWithAPingUnreadIsNotALostConnection() throws IOException {
        // Incus closes control when the shell exits. A ping it had not read yet turns that close
        // into a connection reset on Linux, which is still the shell's exit (#3741).
        server.endsControlUnread = true;
        assertFalse(shell(), "the shell exited: a reset on control must not bring back a fresh one");
        assertEquals(1, server.waits.get(), "the operation was asked once whether the command finished");
    }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD) // a hung session ignores interrupts
    void aShellWhoseControlIsResetWhileItsCommandRunsIsALostConnection() throws IOException {
        server.endsControlUnread = true;
        server.cutsControl = true;
        server.runningWaits = 1;
        assertTrue(shell(), "a control socket reset under a running command is a lost connection");
    }

    // macOS reads the same close as an end of stream, after which a 137 is the shell's own exit.
    @Test
    @org.junit.jupiter.api.condition.EnabledOnOs(org.junit.jupiter.api.condition.OS.LINUX)
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD) // a hung session ignores interrupts
    void aShellKilledBecauseItsControlWasResetIsALostConnection() throws IOException {
        // Incus kills the command when it loses control, so a cut's operation has finished, with 137.
        server.endsControlUnread = true;
        server.exitCode = 137;
        assertTrue(shell(), "a command Incus killed over a reset control was cut, not exited");
    }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD) // a hung session ignores interrupts
    void aShellThatExits137WithACleanEndOfControlIsNotALostConnection() throws IOException {
        server.exitCode = 137;
        assertFalse(shell(), "a shell's own exit can be 137");
    }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD) // a hung session ignores interrupts
    void aShellWhoseOperationWentWithItsDaemonIsALostConnection() throws IOException {
        // A restarted daemon or VM knows no operation of the session's: 404, with the instance up.
        server.cutsControl = true;
        server.waitHttpStatus = 404;
        assertTrue(shell(), "an operation the daemon lost under a running instance is a lost connection");
    }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD) // a hung session ignores interrupts
    void aShellWhoseInstanceStoppedUnderItEndsWithoutReconnecting() throws IOException {
        // `poweroff` in the shell takes the operation with the instance: no reconnect to a stopped box.
        server.cutsControl = true;
        server.waitHttpStatus = 404;
        server.instanceStatus = "Stopped";
        assertFalse(shell(), "a shell whose instance stopped has ended, not lost its connection");
    }

    @Test
    @Timeout(value = 5, threadMode = Timeout.ThreadMode.SEPARATE_THREAD) // a hung session ignores interrupts
    void aShellWhosePtyFdDropsUnderARunningCommandIsALostConnection() throws IOException {
        // fd "0" drops while control stays open and answers: after the grace window isx closes
        // control and asks the operation, which still runs, so the shell reconnects.
        server.runningWaits = 1;
        assertTrue(shellWithFd0Dropped(), "fd 0 dropped under a running command is a lost connection");
        assertEquals(1, server.waits.get(), "the operation was asked once whether the command finished");
    }

    @Test
    @Timeout(value = 5, threadMode = Timeout.ThreadMode.SEPARATE_THREAD) // a hung session ignores interrupts
    void aShellWhosePtyFdDropsAfterItsCommandFinishedEndsWithoutReconnecting() throws IOException {
        // Control outlives the grace window, but the operation has finished: the user's exit,
        // whose control close came late, must not bring back a fresh shell.
        assertFalse(shellWithFd0Dropped(), "a finished command is an exit, even when control ends late");
        assertEquals(1, server.waits.get(), "the operation was asked once whether the command finished");
    }

    /** An interactive session whose fd "0" drops while control stays open past the grace window. */
    private boolean shellWithFd0Dropped() throws IOException {
        server.interactive = true;
        server.cutsFd0 = true;
        var api = new IncusApi(new UnixSocketTransport(server.socketPath()), 50);
        api.shellSilenceLimit(300);
        api.ptyControlEndGrace(150);
        try (var stdin = java.nio.channels.FileChannel.open(Path.of("/dev/null"))) {
            return api.execPty("c1", List.of("bash"), null, null, null, null, 80, 24, null, stdin);
        }
    }

    /** Runs an interactive session, holding control open until {@code stdout} receives the guest's output. */
    private String runPty(boolean clearScreen, String term) throws IOException {
        var api = new IncusApi(new UnixSocketTransport(server.socketPath()), 50);
        var received = new java.util.concurrent.CountDownLatch(1);
        server.interactive = true;
        server.stdout = "claude ready\r\n";
        server.interactiveCloseGate = received;
        var out = new java.io.ByteArrayOutputStream() {
            @Override public synchronized void write(int b) {
                super.write(b);
                check();
            }
            @Override public synchronized void write(byte[] b, int off, int len) {
                super.write(b, off, len);
                check();
            }
            private void check() {
                if (toString(java.nio.charset.StandardCharsets.UTF_8).contains(server.stdout)) {
                    received.countDown();
                }
            }
        };
        try (var stdin = java.nio.channels.FileChannel.open(Path.of("/dev/null"))) {
            assertFalse(api.execPty("c1", List.of("bash"), null, null, null, null, 80, 24,
                    null, clearScreen, stdin, out, term));
        }
        return out.toString(java.nio.charset.StandardCharsets.UTF_8);
    }

    @Test
    @Timeout(10)
    void actionShellClearsVisibleDisplayBeforeGuestOutput() throws IOException {
        // #2569: an action (Claude Code) starts on a clean screen from row 1 rather than below
        // `isx branch` output, without 3J or the alternate screen. That output is scrolled into
        // the scrollback first (#3319).
        var drawn = runPty(true, "xterm-256color");
        assertEquals(new String(ShellStatusBar.scrollAway(24), java.nio.charset.StandardCharsets.US_ASCII)
                + "\033[2J\033[Hclaude ready\r\n", drawn);
    }

    @Test
    @Timeout(10)
    void plainShellDoesNotClearDisplay() throws IOException {
        var drawn = runPty(false, "xterm-256color");
        assertEquals("claude ready\r\n", drawn);
    }

    @Test
    @Timeout(10)
    void dumbTermNeverReceivesClearEscape() throws IOException {
        assertEquals("claude ready\r\n", runPty(true, "dumb"));
    }

    @Test
    @Timeout(10)
    void missingOrEmptyTermNeverReceivesClearEscape() {
        assertFalse(IncusApi.canClearScreen(null));
        assertFalse(IncusApi.canClearScreen(""));
        assertFalse(IncusApi.canClearScreen("dumb"));
        assertTrue(IncusApi.canClearScreen("xterm-256color"));
    }

    @Test
    @Timeout(10)
    void statusBarOwnsClearWhenEnabled() throws IOException {
        var received = new java.util.concurrent.CountDownLatch(1);
        var barOut = new java.io.ByteArrayOutputStream() {
            @Override public synchronized void write(byte[] b, int off, int len) {
                super.write(b, off, len);
                if (toString(java.nio.charset.StandardCharsets.UTF_8).contains("claude ready\r\n")) {
                    received.countDown();
                }
            }
        };
        var bar = new ShellStatusBar("c1", barOut);
        var api = new IncusApi(new UnixSocketTransport(server.socketPath()), 50);
        server.interactive = true;
        server.stdout = "claude ready\r\n";
        server.interactiveCloseGate = received;
        var rawOut = new java.io.ByteArrayOutputStream();
        try (var stdin = java.nio.channels.FileChannel.open(Path.of("/dev/null"))) {
            assertFalse(api.execPty("c1", List.of("bash"), null, null, null, null, 80, 24,
                    bar, true, stdin, rawOut, "xterm-256color"));
        }
        assertEquals("", rawOut.toString(java.nio.charset.StandardCharsets.UTF_8),
                "output goes through the status bar, not raw stdout");
        var drawn = barOut.toString(java.nio.charset.StandardCharsets.UTF_8);
        assertTrue(drawn.contains("\033[2J"), drawn);
        assertTrue(drawn.contains("claude ready\r\n"), drawn);
    }

    @Test
    @Timeout(value = 10, threadMode = Timeout.ThreadMode.SEPARATE_THREAD) // a hung session ignores interrupts
    void leavingThroughTheBarsMenuEndsARunningSessionWithoutAReconnect() throws Exception {
        // The guest's command never ends by itself: F12 then the menu's own key must end the
        // session from the host's side, and not as a lost connection, which the shell would
        // reconnect. Typed once the bar is drawn, as a person would.
        var barOut = new ByteArrayOutputStream();
        var bar = new ShellStatusBar("c1", barOut);
        bar.setLeave(ShellStatusBar.Leave.DETACH);
        var api = new IncusApi(new UnixSocketTransport(server.socketPath()), 50);
        server.interactive = true;
        server.runsForever = true;
        var fifo = Files.createTempDirectory("isx-leave").resolve("stdin");
        assertEquals(0, new ProcessBuilder("mkfifo", fifo.toString()).start().waitFor());
        var typing = Thread.ofVirtual().start(() -> {
            // Opened at once, which lets the session's own open of the FIFO return
            try (var keys = Files.newOutputStream(fifo)) {
                Eventually.holdsWithin(Duration.ofSeconds(5),
                        () -> barOut.toString(StandardCharsets.UTF_8).contains("F12: Menu"));
                keys.write("\033[24~d".getBytes(StandardCharsets.US_ASCII));
                keys.flush();
                Eventually.holdsWithin(Duration.ofSeconds(5), bar::left);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        try (var stdin = java.nio.channels.FileChannel.open(fifo)) {
            assertFalse(api.execPty("c1", List.of("bash"), null, null, null, null, 80, 24,
                    bar, false, stdin, new ByteArrayOutputStream(), "xterm-256color"),
                    "a session the person left is over: no reconnect");
        }
        typing.join();
        assertTrue(bar.left());
        var drawn = barOut.toString(StandardCharsets.UTF_8);
        assertTrue(drawn.contains("[d] Detach"), drawn);
        assertTrue(drawn.endsWith(ShellStatusBar.RESET_MODES + "\0337\033[23;1H\033[J\033[r\0338"), drawn);
        Files.delete(fifo);
        Files.delete(fifo.getParent());
    }

    @Test
    @Timeout(10)
    void execFailsLoudlyWhenAnFdHandshakeIsCutOff() {
        // The tunnel hangs up on the fd WebSocket before answering the upgrade. This used to
        // "connect" a dead socket, so that stream's output came back empty with no error.
        server.fault = LossyIncusServer.Fault.CLOSE_BEFORE_RESPONSE;
        server.stdout = "must not vanish silently";
        var e = assertThrows(IncusException.class, () -> exec(api()));
        assertTrue(e.getMessage().contains("exec WebSocket"), e.getMessage());
    }

    @Test
    @Timeout(10)
    void tryConnectFindsAResponsiveSocket() {
        assertNotNull(IncusApi.tryConnect(List.of("/nonexistent/incus.sock", server.socketPath())));
    }

    @Test
    @Timeout(15)
    void tryConnectFailsFastAgainstASocketThatNeverAnswers() {
        server.fault = LossyIncusServer.Fault.SILENT_ON_ACCEPT;
        long start = System.nanoTime();
        assertNull(IncusApi.tryConnect(List.of(server.socketPath()), SHORT_BOUND_SECONDS));
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(elapsedMs < 4000,
                "the probe must use its short timeout, not the 30s request watchdog: " + elapsedMs + "ms");
    }

    // incusd stalls every new connection behind one that has sent nothing (its local listener
    // peeks 8 bytes inside Accept(), with no deadline), and a lossy tunnel (vfkit's was) may never deliver the close
    // that would release it. So the vsock diagnosis must speak, not merely connect.
    @Test
    @Timeout(10)
    void vsockDiagnosisSendsARequestRatherThanABareConnect() {
        var msg = IncusApi.diagnoseVsock(Path.of(server.socketPath()));
        assertTrue(msg.contains("is accessible"), msg);
        assertEquals(1, server.requestCount("GET /1.0"),
                "a connection that never sends a request can wedge incusd behind the tunnel");
    }

    @Test
    @Timeout(15)
    void vsockDiagnosisIsBoundedAgainstASocketThatNeverAnswers() {
        server.fault = LossyIncusServer.Fault.SILENT_ON_ACCEPT;
        long start = System.nanoTime();
        var msg = IncusApi.diagnoseVsock(Path.of(server.socketPath()), java.util.Optional::empty, SHORT_BOUND_SECONDS);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertTrue(msg.contains("did not answer"), msg);
        assertTrue(msg.contains("may still be booting"), msg);
        assertTrue(elapsedMs < 4000, "the diagnosis must use the probe timeout: " + elapsedMs + "ms");
    }

    // #2626: a probe batch's execs learn their ends from one operation-event subscription.
    private int probe(IncusApi api, OutputStream out) {
        return api.execStreamWithin("c1", List.of("true"), null, null, null, null, out, null, Duration.ofSeconds(10));
    }

    @Test
    @Timeout(10)
    void aBatchedExecEndsOnItsOperationEventWithoutAWait() throws Exception {
        server.stdout = "out";
        server.exitCode = 4;
        var api = api();
        try (var batch = api.openProbeBatch()) {
            var out = new ByteArrayOutputStream();
            assertEquals(4, probe(api, out), "the exit code comes from the event");
            assertEquals("out", out.toString(StandardCharsets.UTF_8));
            var again = new ByteArrayOutputStream();
            assertEquals(4, probe(api, again), "a second exec shares the subscription");
        }
        assertEquals(0, server.waits.get(), "no exec of the batch waited on /wait");
        assertEquals(1, server.eventSubscriptions.get(), "one subscription for the whole batch");
    }

    @Test
    @Timeout(10)
    void aBatchedExecWhoseSubscriptionDropsAsksWaitInstead() throws Exception {
        server.runsUntilWaitedFor = true;
        server.exitCode = 6;
        var api = api();
        try (var batch = api.openProbeBatch()) {
            // Dropped while the command runs: the exec has registered and waits on the event.
            server.afterFdRegistered = () -> {
                if (server.eventSubscriptions.get() > 0) server.dropEvents();
            };
            assertEquals(6, probe(api, new ByteArrayOutputStream()));
        }
        assertEquals(1, server.waits.get(), "the exec fell back to /wait once the subscription was gone");
    }

    @Test
    @Timeout(10)
    void aBatchWithoutOperationEventsWaitsAsBefore() throws Exception {
        server.fault = LossyIncusServer.Fault.REJECT_UPGRADE;
        var api = api();
        try (var batch = api.openProbeBatch()) {
            // Every upgrade is refused, so the exec fails; what matters is the batch opened without one.
            assertThrows(IncusException.class, () -> probe(api, new ByteArrayOutputStream()));
        }
        assertEquals(0, server.eventSubscriptions.get());
    }

    @Test
    @Timeout(10)
    void anExecOpensItsSocketsAtOnce() {
        // No upgrade is answered until all four handshakes have arrived: one after the other, the
        // first would wait out the latch alone.
        var arrived = new CountDownLatch(4);
        var together = new AtomicBoolean(true);
        server.beforeUpgrade = () -> {
            arrived.countDown();
            try {
                if (!arrived.await(2, TimeUnit.SECONDS)) together.set(false);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        };
        assertEquals(0, probe(api(), new ByteArrayOutputStream()));
        assertTrue(together.get(), "the four handshakes must be in flight together");
    }

    @Test
    @Timeout(10)
    void aSocketRefusedAmongTheExecsClosesTheOthers() {
        server.rejectsFd = "2";
        var e = assertThrows(IncusException.class, () -> probe(api(), new ByteArrayOutputStream()));
        assertTrue(e.getMessage().contains("WebSocket"), e.getMessage());
        // The connections the others opened are closed: stop() checks the count is back to its baseline.
    }

    /**
     * A refused handshake consumes none of the caller's stdin: the stdin socket opens beside the
     * others, but nothing is read until they all are open. The refusal comes once the server has the
     * others, so a forwarder that starts as its own socket opens is nearly always seen reading. It can
     * be missed when it runs late, since nothing on the client's side says that it has started.
     */
    @Test
    @Timeout(10)
    void aSocketRefusedAmongTheExecsReadsNoStdin() {
        server.rejectsFd = "2";
        var read = new CountDownLatch(1);
        var othersOpen = new CountDownLatch(3);
        server.afterFdRegistered = othersOpen::countDown;
        server.rejectsAfter = othersOpen;
        var stdin = new java.io.InputStream() {
            @Override
            public int read() {
                read.countDown();
                return -1;
            }

            @Override
            public int read(byte[] b, int off, int len) {
                return read();
            }
        };
        assertThrows(IncusException.class, () -> api().execBidirectional("c1", List.of("cat"), null, null, null, null,
                stdin, OutputStream.nullOutputStream(), OutputStream.nullOutputStream()));
        assertEquals(1, read.getCount(), "the caller's stdin was read for an exec that never started");
    }

    @Test
    @Timeout(10)
    void aRefusedStdinSocketFailsTheExecAtOnceAndReadsNoStdin() {
        server.rejectsFd = "0";
        var read = new AtomicBoolean();
        var stdin = new java.io.InputStream() {
            @Override
            public int read() {
                read.set(true);
                return -1;
            }
        };
        var e = assertThrows(IncusException.class, () -> api().execBidirectional("c1", List.of("cat"), null, null, null, null,
                stdin, OutputStream.nullOutputStream(), OutputStream.nullOutputStream()));
        assertTrue(e.getMessage().contains("WebSocket"), e.getMessage());
        assertFalse(read.get(), "the caller's stdin was read for an exec that never started");
        assertEquals(0, server.waits.get(), "the exec must not wait for a command that cannot start");
    }

    @Test
    @Timeout(10)
    void aRefusedStdinSocketFailsAnExecThatSendsNoStdinToo() {
        server.rejectsFd = "0";
        var e = assertThrows(IncusException.class, () -> exec(api()));
        assertTrue(e.getMessage().contains("WebSocket"), e.getMessage());
        assertEquals(0, server.waits.get(), "the exec must not wait for a command that cannot start");
    }

    // A directory push whose file changes size while it is sent ends this way: the guest's tar has to
    // see its input end, or the exec waits for it as long as an exec may last.
    @Test
    @Timeout(10)
    void aStdinThatCannotBeReadEndsTheCommandsInput() {
        server.readsStdinToEnd = true;
        var stdin = new java.io.InputStream() {
            @Override
            public int read() throws IOException {
                throw new IOException("the file changed while it was read");
            }
        };
        assertEquals(0, api().execBidirectional("c1", List.of("cat"), null, null, null, null,
                stdin, OutputStream.nullOutputStream(), OutputStream.nullOutputStream()),
                "the command was left waiting for the rest of its input");
    }

    // #2698: stdout's close frame can still be on its way to its reader when the operation's end
    // reaches the drain, so a poll while stdout's reader runs is the drain doing its job. Only a
    // poll after a pause that found the reader ended waits for stderr, and none may.
    @Test
    @Timeout(10)
    void aDiscardedStderrIsNotWaitedForOnceStdoutIsDone() {
        server.closesStderr = false; // its close frame never comes, as over a lossy tunnel
        server.stdout = "out";
        var clock = new StdoutDoneClock();
        assertEquals(0, probe(api(clock), clock.stdout));
        assertEquals("out", clock.stdout.toString(StandardCharsets.UTF_8));
        assertEquals(0, clock.pollsAfterStdoutEnded, "the drain must not poll for a stderr nobody reads");
    }

    /**
     * Each of its pauses ends once stdout's reader has, and moves its time on. It counts the pauses
     * after the first: the drain then saw that reader ended and went on all the same.
     */
    private static final class StdoutDoneClock implements IncusApi.DrainClock {
        int pollsAfterStdoutEnded;
        private final AtomicLong now = new AtomicLong();
        private volatile Thread stdoutReader;
        private boolean readerEnded;
        /** Stdout's sink, which learns the thread reading stdout from its writes. */
        final ByteArrayOutputStream stdout = new ByteArrayOutputStream() {
            @Override
            public synchronized void write(byte[] b, int off, int len) {
                stdoutReader = Thread.currentThread();
                super.write(b, off, len);
            }
        };

        @Override public long nanoTime() { return now.get(); }

        @Override
        public void sleep(long millis) {
            now.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
            if (readerEnded) {
                pollsAfterStdoutEnded++;
                return;
            }
            try {
                Eventually.await("stdout's reader to end", () -> stdoutReader != null && !stdoutReader.isAlive());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            readerEnded = true;
        }
    }

    /** #2555: a full VM disk stops Incus, and the diagnosis says that and what brings it back. */
    @Test
    @Timeout(15)
    void vsockDiagnosisNamesAFullVmDisk() {
        server.fault = LossyIncusServer.Fault.SILENT_ON_ACCEPT;
        long gib = 1024L * 1024 * 1024;
        var msg = IncusApi.diagnoseVsock(Path.of(server.socketPath()),
                () -> java.util.Optional.of(new dev.incusspawn.vm.VmDisk(gib / 4, 60 * gib, 0)), SHORT_BOUND_SECONDS);
        assertTrue(msg.contains("did not answer"), msg);
        assertTrue(msg.contains("The VM's disk is full, so Incus cannot run: 0.3 GiB free of 60.0 GiB."), msg);
        assertTrue(msg.contains("isx vm resize <size>"), msg);
        assertFalse(msg.contains("may still be booting"), msg);
    }

    @Test
    @Timeout(10)
    void vsockDiagnosisReportsASocketNobodyListensOn() throws IOException {
        var dir = Files.createTempDirectory("vsock");
        var sock = dir.resolve("v.sock");
        try (var listener = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            listener.bind(UnixDomainSocketAddress.of(sock)); // leaves the file behind once closed
        }
        try {
            assertTrue(IncusApi.diagnoseVsock(sock).contains("not accepting connections"));
        } finally {
            Files.deleteIfExists(sock);
            Files.deleteIfExists(dir);
        }
    }
}
