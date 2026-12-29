package dev.incusspawn.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** What {@link Subprocess} returns for each way a process ends, and that its whole tree is gone by then (#2796). */
class SubprocessTest {

    private static List<String> sh(String script) {
        return List.of("sh", "-c", script);
    }

    @Test
    void anExitKeepsItsCodeAndEachStream() {
        var outcome = Subprocess.command(sh("echo out; echo err >&2; exit 3"))
                .timeout(Duration.ofSeconds(30)).noInput().capture(1024, 1024).run();
        var exited = assertInstanceOf(Subprocess.Outcome.Exited.class, outcome);
        assertEquals(3, exited.code());
        assertEquals("out\n", exited.out().stdout().forParsing());
        assertEquals("err\n", exited.out().stderr().forParsing());
        assertFalse(exited.out().truncated());
    }

    @Test
    void mergedOutputIsKeptInOrderAndBounded() {
        var exited = Subprocess.command(sh("echo a; echo b >&2; printf '%0100d' 0"))
                .timeout(Duration.ofSeconds(30)).noInput().merged(10).run().orThrow(IllegalStateException::new);
        assertEquals("0000000000", exited.out().stdout().forParsing());
        assertEquals(104, exited.out().stdoutBytes());
        assertTrue(exited.out().truncated());
        assertEquals("", exited.out().stderr().forParsing());
    }

    @Test
    void inputIsReadThenEndOfFile() {
        var exited = Subprocess.command(List.of("cat")).timeout(Duration.ofSeconds(30))
                .input("hello".getBytes(StandardCharsets.UTF_8)).capture(1024, 1024).run()
                .orThrow(IllegalStateException::new);
        assertEquals("hello", exited.out().stdout().forParsing());
    }

    @Test
    void noInputReadsEndOfFileAtOnce() {
        var exited = Subprocess.command(List.of("cat")).timeout(Duration.ofSeconds(30))
                .noInput().capture(1024, 1024).run().orThrow(IllegalStateException::new);
        assertEquals(0, exited.code());
    }

    @Test
    void theDirectoryAndEnvironmentAreSet(@TempDir Path dir) throws Exception {
        var exited = Subprocess.command(sh("pwd; echo \"$ISX_SUBPROCESS_TEST\""))
                .timeout(Duration.ofSeconds(30)).noInput().capture(1024, 1024)
                .directory(dir).env("ISX_SUBPROCESS_TEST", "set").run().orThrow(IllegalStateException::new);
        assertEquals(dir.toRealPath() + "\nset\n", exited.out().stdout().forParsing());
    }

    @Test
    void discardKeepsNothing() {
        var exited = Subprocess.command(sh("echo out; echo err >&2"))
                .timeout(Duration.ofSeconds(30)).noInput().discard().run().orThrow(IllegalStateException::new);
        assertEquals(new Subprocess.Output("", "", 0, 0, false), exited.out());
    }

    @Test
    void toFileWritesStdoutThereKeepingItsPermissionsAndKeepsStderr(@TempDir Path dir) throws Exception {
        var file = Files.createFile(dir.resolve("out"),
                java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                        java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")));
        Files.writeString(file, "what it held before, longer than what replaces it");
        var exited = Subprocess.command(sh("echo out; echo err >&2"))
                .timeout(Duration.ofSeconds(30)).noInput().toFile(file, 1024).run().orThrow(IllegalStateException::new);
        assertEquals("out\n", Files.readString(file));
        assertEquals("rw-------", java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
        assertEquals("", exited.out().stdout().forParsing());
        assertEquals("err\n", exited.out().stderr().forParsing());
    }

    @Test
    void aTimeoutStopsTheWholeTreeAndKeepsWhatItSaid(@TempDir Path dir) throws Exception {
        var pidFile = dir.resolve("pid");
        var outcome = Subprocess.command(sh("echo starting; sleep 60 & echo $! > " + pidFile + "; wait"))
                .timeout(Duration.ofSeconds(1)).noInput().capture(1024, 1024).run();
        var timedOut = assertInstanceOf(Subprocess.Outcome.TimedOut.class, outcome);
        assertEquals(Duration.ofSeconds(1), timedOut.after());
        assertEquals("starting\n", timedOut.partial().stdout().forParsing());
        assertGone(Long.parseLong(Files.readString(pidFile).strip()));
    }

    @Test
    void aCancelStopsTheWholeTree(@TempDir Path dir) throws Exception {
        var pidFile = dir.resolve("pid");
        var cancel = new ArrayList<Runnable>();
        var outcome = new AtomicReference<Subprocess.Outcome>();
        var thread = Thread.startVirtualThread(() -> outcome.set(
                Subprocess.command(sh("sleep 60 & echo $! > " + pidFile + "; wait"))
                        .untilCancelled(action -> { synchronized (cancel) { cancel.add(action); } })
                        .noInput().discard().run()));
        long pid = childPid(pidFile);
        // The pid file can come before run() has registered its cancel: a cancel then would reach nothing
        Eventually.await("run() registered its cancel", () -> { synchronized (cancel) { return !cancel.isEmpty(); } });
        synchronized (cancel) {
            cancel.forEach(Runnable::run);
        }
        thread.join(Duration.ofSeconds(20));
        assertInstanceOf(Subprocess.Outcome.Cancelled.class, outcome.get());
        assertGone(pid);
    }

    @Test
    void aCallAlreadyCancelledStopsAtOnce() {
        var outcome = Subprocess.command(sh("sleep 60")).timeout(Duration.ofSeconds(60))
                .noInput().discard().cancelOn(Runnable::run).run();
        assertInstanceOf(Subprocess.Outcome.Cancelled.class, outcome);
    }

    @Test
    void anInterruptStopsTheWholeTreeAndTheFlagStaysSet(@TempDir Path dir) throws Exception {
        var pidFile = dir.resolve("pid");
        var outcome = new AtomicReference<Subprocess.Outcome>();
        var flag = new AtomicReference<Boolean>();
        var thread = Thread.startVirtualThread(() -> {
            outcome.set(Subprocess.command(sh("sleep 60 & echo $! > " + pidFile + "; wait"))
                    .unbounded("the test interrupts it").noInput().discard().run());
            flag.set(Thread.currentThread().isInterrupted());
        });
        long pid = childPid(pidFile);
        thread.interrupt();
        thread.join(Duration.ofSeconds(20));
        assertInstanceOf(Subprocess.Outcome.Interrupted.class, outcome.get());
        assertTrue(flag.get(), "the interrupt flag is set again");
        assertGone(pid);
    }

    @Test
    void aCommandThatCannotStartKeepsItsCause() {
        var outcome = Subprocess.command(List.of("/no/such/command-isx-2796")).timeout(Duration.ofSeconds(5))
                .noInput().discard().run();
        var failed = assertInstanceOf(Subprocess.Outcome.FailedToStart.class, outcome);
        var error = assertThrows(IllegalStateException.class, () -> outcome.orThrow(IllegalStateException::new));
        assertTrue(error.getMessage().startsWith("failed to start: "), error.getMessage());
        assertSame(failed.cause(), error.getCause());
    }

    @Test
    void orThrowNamesTheCaseThatHappened() {
        var outcome = Subprocess.command(sh("sleep 60")).timeout(Duration.ofSeconds(1)).noInput().discard().run();
        var error = assertThrows(IllegalStateException.class, () -> outcome.orThrow(IllegalStateException::new));
        assertEquals("timed out after 1 seconds", error.getMessage());
    }

    @Test
    void aLimitUnderASecondIsSaidInMilliseconds() {
        var outcome = new Subprocess.Outcome.TimedOut(Duration.ofMillis(500), Subprocess.Output.NONE);
        var error = assertThrows(IllegalStateException.class, () -> outcome.orThrow(IllegalStateException::new));
        assertEquals("timed out after 500 milliseconds", error.getMessage());
    }

    /** It exits, but a child it started in the background still holds the output pipe open. */
    @Test
    void aDaemonLeftHoldingTheOutputDoesNotHoldTheCaller(@TempDir Path dir) throws Exception {
        var pidFile = dir.resolve("pid");
        var start = System.nanoTime();
        var exited = Subprocess.command(sh("sleep 30 & echo $! > " + pidFile + "; echo started"))
                .timeout(Duration.ofSeconds(30)).noInput().merged(1024).run().orThrow(IllegalStateException::new);
        try {
            assertTrue(Duration.ofNanos(System.nanoTime() - start).toSeconds() < 10, "bounded by the drain");
            assertEquals("started\n", exited.out().stdout().forParsing());
        } finally {
            // Not its descendant once it exited, so Subprocess leaves it: the test does not
            ProcessHandle.of(Long.parseLong(Files.readString(pidFile).strip())).ifPresent(ProcessHandle::destroyForcibly);
        }
    }

    /**
     * A descendant still holding stdout once the process exited leaves its output whole and does not set
     * {@code cutShort}, whether the process may exit before its reader blocks (the JDK hands the reader what the
     * pipe holds) or exits after it read (the reader is given up after the drain wait).
     */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void aDescendantHoldingStdoutLeavesItWhole(boolean exitsOnceRead, @TempDir Path dir) throws Exception {
        var pidFile = dir.resolve("pid");
        try (var gate = new ShellGate(dir.resolve("gate"))) {
            var stdout = new java.io.ByteArrayOutputStream() {
                @Override
                public synchronized void write(byte[] bytes, int offset, int length) {
                    super.write(bytes, offset, length);
                    gate.open();
                }
            };
            var exited = Subprocess.command(sh("sleep 30 & echo $! > " + pidFile + "; echo started" + (exitsOnceRead ? "; " + gate.await() : "")))
                    .timeout(Duration.ofSeconds(30)).noInput().stream(stdout, java.io.OutputStream.nullOutputStream())
                    .run().orThrow(IllegalStateException::new);
            assertFalse(exited.out().cutShort());
            assertEquals("started\n", stdout.toString(java.nio.charset.StandardCharsets.UTF_8));
        } finally {
            ProcessHandle.of(Long.parseLong(Files.readString(pidFile).strip())).ifPresent(ProcessHandle::destroyForcibly);
        }
    }

    /** A caller's stream that throws leaves what it received short, so it says so. */
    @Test
    void aStreamThatThrowsIsCutShort() {
        var throwing = new java.io.OutputStream() {
            @Override
            public void write(int b) {
                throw new IllegalStateException("sink failed");
            }

            @Override
            public void write(byte[] b, int off, int len) {
                throw new IllegalStateException("sink failed");
            }
        };
        var exited = Subprocess.command(sh("echo out"))
                .timeout(Duration.ofSeconds(30)).noInput().stream(throwing, java.io.OutputStream.nullOutputStream())
                .run().orThrow(IllegalStateException::new);
        assertTrue(exited.out().cutShort());
    }

    @Test
    void aStreamThatEndedIsNotCutShort() {
        var stdout = new java.io.ByteArrayOutputStream();
        var exited = Subprocess.command(sh("echo out; echo err >&2"))
                .timeout(Duration.ofSeconds(30)).noInput().stream(stdout, java.io.OutputStream.nullOutputStream())
                .run().orThrow(IllegalStateException::new);
        assertFalse(exited.out().cutShort());
        assertEquals("out\n", stdout.toString(java.nio.charset.StandardCharsets.UTF_8));
    }

    @Test
    void aProbeIsBoundedAndMerged() {
        var exited = Subprocess.probe(sh("echo a; echo b >&2")).run().orThrow(IllegalStateException::new);
        assertEquals("a\nb\n", exited.out().stdout().forParsing());
    }

    /** A cancel source that throws: the process it was registered for is stopped before the error goes on. */
    @Test
    void aCancelSourceThatThrowsStillStopsTheProcess() {
        var started = new AtomicReference<List<ProcessHandle>>();
        var before = ProcessHandle.current().children().map(ProcessHandle::pid).toList();
        var error = assertThrows(IllegalStateException.class, () -> Subprocess.command(List.of("sleep", "2796"))
                .untilCancelled(action -> {
                    // Its own sleep alone: another test's leftover child is not this one's
                    started.set(ProcessHandle.current().children().filter(c -> !before.contains(c.pid())).toList());
                    throw new IllegalStateException("the source failed");
                })
                .noInput().discard().run());
        assertEquals("the source failed", error.getMessage());
        assertFalse(started.get().isEmpty(), "the process had started");
        for (var child : started.get()) assertFalse(child.isAlive(), "process " + child.pid() + " still runs");
    }

    @Test
    void aLimitTooLongToWaitForIsRefused() {
        assertThrows(IllegalArgumentException.class,
                () -> Subprocess.command(sh("true")).timeout(Duration.ofSeconds(Long.MAX_VALUE)));
    }

    /** Only a cast skips the output stage: nothing starts. */
    @Test
    void aRunWithoutAnOutputChoiceStartsNothing() {
        var skipped = (Subprocess.Ready) Subprocess.command(sh("true")).timeout(Duration.ofSeconds(5)).noInput();
        assertThrows(IllegalStateException.class, skipped::run);
    }

    @Test
    void anUnboundedRunSaysWhy() {
        assertThrows(IllegalArgumentException.class, () -> Subprocess.command(sh("true")).unbounded(" "));
    }

    private static long childPid(Path pidFile) throws Exception {
        return Eventually.poll("the command writes its child's pid", () -> {
            if (!Files.exists(pidFile)) return null;
            var text = Files.readString(pidFile).strip();
            return text.isEmpty() ? null : Long.parseLong(text);
        });
    }

    @Test
    void inputFromAFileIsReadThenEndOfFile(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("in"), "from a file");
        var exited = Subprocess.command(List.of("cat")).timeout(Duration.ofSeconds(30))
                .input(Path.of("in")).capture(1024, 1024).directory(dir).run().orThrow(IllegalStateException::new);
        assertEquals("from a file", exited.out().stdout().forParsing());
    }

    @Test
    void aCallersStreamGetsTheOutputAsItComes(@TempDir Path dir) throws Exception {
        var merged = new ByteArrayOutputStream();
        var exited = Subprocess.command(sh("echo a; echo b >&2")).timeout(Duration.ofSeconds(30)).noInput()
                .merged(merged).run().orThrow(IllegalStateException::new);
        assertEquals("a\nb\n", merged.toString(StandardCharsets.UTF_8));
        assertEquals("", exited.out().stdout().forParsing(), "the caller's stream holds it, not Output");

        var stderr = new ByteArrayOutputStream();
        Subprocess.command(sh("echo out; echo err >&2")).timeout(Duration.ofSeconds(30)).noInput()
                .toFile(dir.resolve("out"), stderr).run().orThrow(IllegalStateException::new);
        assertEquals("out\n", Files.readString(dir.resolve("out")));
        assertEquals("err\n", stderr.toString(StandardCharsets.UTF_8));
    }

    @Test
    void theWholeEnvironmentReplacesIsxsOwn() {
        var exited = Subprocess.command(List.of("/bin/sh", "-c", "echo \"${HOME-unset} $A $B\""))
                .timeout(Duration.ofSeconds(30)).noInput().capture(1024, 1024)
                .environment(Map.of("A", "a")).env("B", "b").run().orThrow(IllegalStateException::new);
        assertEquals("unset a b\n", exited.out().stdout().forParsing());
    }

    @Test
    void aWatchSeesTheProcessWhileItRunsAndCanStopTheTree(@TempDir Path dir) throws Exception {
        var pidFile = dir.resolve("pid");
        var looks = new AtomicInteger();
        var seen = new AtomicReference<Long>();
        var outcome = Subprocess.command(sh("sleep 60 & echo $! > " + pidFile + "; wait"))
                .timeout(Duration.ofSeconds(30)).noInput().capture(1024, 1024)
                .watch(Duration.ofMillis(50), process -> {
                    seen.set(process.pid());
                    // Looks count only once sh has written the pid whole: on a slow runner it can come late
                    return !hasLine(pidFile) || looks.incrementAndGet() < 3;
                }).run();
        assertInstanceOf(Subprocess.Outcome.Cancelled.class, outcome);
        assertEquals(3, looks.get());
        assertNotNull(seen.get());
        assertGone(Long.parseLong(Files.readString(pidFile).strip()));
    }

    @Test
    void aWatchThatLetsItRunLeavesItsExit(@TempDir Path dir) throws Exception {
        var looks = new AtomicInteger();
        try (var gate = new ShellGate(dir.resolve("gate"))) {
            var outcome = Subprocess.command(sh(gate.await() + "; exit 4")).timeout(Duration.ofSeconds(30)).noInput().discard()
                    .watch(Duration.ofMillis(50), process -> {
                        if (looks.incrementAndGet() == 3) gate.open();
                        return true;
                    }).run();
            assertEquals(4, assertInstanceOf(Subprocess.Outcome.Exited.class, outcome).code());
        }
    }

    /** On macOS sh reports its killed job ({@code Terminated: 15}): what the stop makes it print is not what it said (#2114). */
    @Test
    void whatTheStopMakesItPrintIsNotKept() {
        var outcome = Subprocess.command(sh("trap 'echo stopped; exit 143' TERM; echo started; sleep 60 & while :; do wait; done"))
                .timeout(Duration.ofSeconds(1)).noInput().capture(1024, 1024).run();
        assertEquals("started\n", assertInstanceOf(Subprocess.Outcome.TimedOut.class, outcome).partial().stdout().forParsing());
    }

    /** Both streams of a stopped process know that their last line may be cut (#3597). */
    @Test
    void theLineAStopCutIsKeptButNotShown() {
        var outcome = Subprocess.command(sh("printf 'one\\nhttps://bob:hun'; printf 'two\\nhttps://eve:sec' >&2; sleep 60"))
                .timeout(Duration.ofSeconds(1)).noInput().capture(1024, 1024).run();
        var partial = assertInstanceOf(Subprocess.Outcome.TimedOut.class, outcome).partial();
        assertEquals("one", partial.stdout().toString());
        assertEquals("two", partial.stderr().toString());
        assertEquals("one\nhttps://bob:hun", partial.stdout().forParsing());
        var ended = Subprocess.command(sh("printf 'one\\nno line feed'")).timeout(Duration.ofSeconds(30)).noInput().capture(1024, 1024).run();
        assertEquals("one\nno line feed", assertInstanceOf(Subprocess.Outcome.Exited.class, ended).out().stdout().toString(),
                "one that ended by itself said all of it");
    }

    /** Whether {@code file} holds a whole line yet: echo writes it in one go, newline included. */
    private static boolean hasLine(Path file) {
        try {
            return Files.readString(file).endsWith("\n");
        } catch (java.io.IOException notYet) {
            return false;
        }
    }

    @Test
    void closingALaunchStopsItsWholeTree(@TempDir Path dir) throws Exception {
        var pidFile = dir.resolve("pid");
        long pid;
        try (var running = Subprocess.launch(sh("sleep 60 & echo $! > " + pidFile + "; wait")).noInput().discard().start()) {
            pid = childPid(pidFile);
            assertTrue(running.exitWithin(Duration.ofMillis(50)).isEmpty(), "still running");
        }
        assertGone(pid);
    }

    @Test
    void aDetachedLaunchOutlivesItsHandle(@TempDir Path dir) throws Exception {
        var log = dir.resolve("log");
        ProcessHandle left;
        try (var running = Subprocess.launch(sh("echo started; exec sleep 60")).noInput().appendTo(log).start()) {
            left = running.handle();
            running.detach("the test stops it");
        }
        try {
            assertTrue(left.isAlive(), "a detached process is left running");
            Eventually.await("its output is appended to the log", () -> Files.readString(log).equals("started\n"));
        } finally {
            left.destroyForcibly();
        }
    }

    @Test
    void aDetachedLaunchInItsOwnSessionOutlivesIsxExiting() throws Exception {
        ProcessHandle left;
        try (var running = Subprocess.launch(List.of("sleep", "60")).noInput().discard().ownSession().start()) {
            left = running.handle();
            running.detach("the test stops it");
        }
        try {
            OwnSession.stopRunning(); // what isx's exit does
            assertTrue(left.isAlive(), "a detached process is left running when isx exits");
        } finally {
            left.destroyForcibly();
        }
    }

    @Test
    void aLaunchGivesItsExitCodeOnceItExits() throws Exception {
        try (var running = Subprocess.launch(sh("exit 7")).noInput().discard().start()) {
            assertEquals(7, running.exitWithin(Duration.ofSeconds(30)).orElseThrow());
        }
    }

    @Test
    void aDetachSaysWhy() throws Exception {
        try (var running = Subprocess.launch(sh("exit 0")).noInput().discard().start()) {
            assertThrows(IllegalArgumentException.class, () -> running.detach(" "));
        }
    }

    @Test
    void aLaunchThatCannotStartThrows() {
        assertThrows(java.io.IOException.class,
                () -> Subprocess.launch(List.of("/nonexistent/isx-launch")).noInput().discard().start());
    }

    @Test
    void anInteractiveRunGivesItsExitCode() {
        // The test's own streams stand in for the terminal: what matters is the exit, read without a pipe
        var outcome = Subprocess.interactive(sh("exit 4")).timeout(Duration.ofSeconds(30)).wholeTerminal().run();
        var exited = assertInstanceOf(Subprocess.Outcome.Exited.class, outcome);
        assertEquals(4, exited.code());
        assertEquals(new Subprocess.Output("", "", 0, 0, false), exited.out());
    }

    @Test
    void anInteractiveRunOnTheKeyboardAloneKeepsItsOutput() {
        var exited = Subprocess.interactive(sh("echo out")).timeout(Duration.ofSeconds(30)).keyboard()
                .capture(1024, 1024).run().orThrow(IllegalStateException::new);
        assertEquals("out\n", exited.out().stdout().forParsing());
    }

    @Test
    void anInteractiveRunCannotLeadItsOwnSession() {
        var ready = Subprocess.interactive(sh("exit 0")).timeout(Duration.ofSeconds(30)).wholeTerminal().ownSession();
        assertThrows(IllegalStateException.class, ready::run);
    }

    @Test
    void aRelayedRunWritesItsStdoutToTheCallersStreamAlone() {
        var screen = new java.io.ByteArrayOutputStream();
        var exited = Subprocess.interactive(sh("echo out; echo err >&2; exit 3")).timeout(Duration.ofSeconds(30))
                .relayed(screen).run().orThrow(IllegalStateException::new);
        assertEquals(3, exited.code());
        assertEquals("out\n", screen.toString(java.nio.charset.StandardCharsets.UTF_8), "stderr stays on the terminal");
    }

    @Test
    void aStopOnIsxExitCannotLeadItsOwnSession() {
        var ready = Subprocess.command(sh("exit 0")).timeout(Duration.ofSeconds(30)).noInput().discard()
                .onIsxExit(ProcessHandle::destroy, Subprocess.Rest.LEAVE).ownSession();
        assertThrows(IllegalStateException.class, ready::run);
    }

    @Test
    void aRunWithAStopOnIsxExitStillGivesItsExit() {
        var exited = Subprocess.command(sh("echo out")).timeout(Duration.ofSeconds(30)).noInput().merged(1024)
                .onIsxExit(ProcessHandle::destroy, Subprocess.Rest.stopWithin(Duration.ofSeconds(2))).run().orThrow(IllegalStateException::new);
        assertEquals("out\n", exited.out().stdout().forParsing());
    }

    @Test
    void aPipedLaunchReadsWhatIsWrittenAndIsRead() throws Exception {
        try (var running = Subprocess.launch(List.of("cat")).pipes().discardErrors().start()) {
            try (var in = running.input()) {
                in.write("hello\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
            }
            assertEquals("hello\n", new String(running.output().readAllBytes(), java.nio.charset.StandardCharsets.UTF_8));
            assertEquals(0, running.exitWithin(Duration.ofSeconds(30)).orElseThrow());
        }
    }

    @Test
    void aStopWithAGraceKillsWhatIgnoresTheSigtermOnceItIsUp() throws Exception {
        try (var running = Subprocess.launch(sh("trap '' TERM; echo ready; exec sleep 600")).pipes().discardErrors().start()) {
            // Once it says so, the trap is in place
            assertEquals('r', running.output().read());
            var started = System.nanoTime();
            running.stop(Duration.ofMillis(300));
            assertFalse(running.handle().isAlive(), "killed once the grace is up");
            assertTrue(System.nanoTime() - started >= Duration.ofMillis(300).toNanos(), "given its grace first");
        }
    }

    /** Gone by the time the outcome was returned, not eventually. */
    private static void assertGone(long pid) {
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "process " + pid + " still runs");
    }
}
