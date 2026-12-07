package dev.incusspawn.util;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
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
        assertEquals("out\n", exited.out().stdout());
        assertEquals("err\n", exited.out().stderr());
        assertFalse(exited.out().truncated());
    }

    @Test
    void mergedOutputIsKeptInOrderAndBounded() {
        var exited = Subprocess.command(sh("echo a; echo b >&2; printf '%0100d' 0"))
                .timeout(Duration.ofSeconds(30)).noInput().merged(10).run().orThrow(IllegalStateException::new);
        assertEquals("0000000000", exited.out().stdout());
        assertEquals(104, exited.out().stdoutBytes());
        assertTrue(exited.out().truncated());
        assertEquals("", exited.out().stderr());
    }

    @Test
    void inputIsReadThenEndOfFile() {
        var exited = Subprocess.command(List.of("cat")).timeout(Duration.ofSeconds(30))
                .input("hello".getBytes(StandardCharsets.UTF_8)).capture(1024, 1024).run()
                .orThrow(IllegalStateException::new);
        assertEquals("hello", exited.out().stdout());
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
        assertEquals(dir.toRealPath() + "\nset\n", exited.out().stdout());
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
        assertEquals("", exited.out().stdout());
        assertEquals("err\n", exited.out().stderr());
    }

    @Test
    void aTimeoutStopsTheWholeTreeAndKeepsWhatItSaid(@TempDir Path dir) throws Exception {
        var pidFile = dir.resolve("pid");
        var outcome = Subprocess.command(sh("echo starting; sleep 60 & echo $! > " + pidFile + "; wait"))
                .timeout(Duration.ofSeconds(1)).noInput().capture(1024, 1024).run();
        var timedOut = assertInstanceOf(Subprocess.Outcome.TimedOut.class, outcome);
        assertEquals(Duration.ofSeconds(1), timedOut.after());
        assertEquals("starting\n", timedOut.partial().stdout());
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
            assertEquals("started\n", exited.out().stdout());
        } finally {
            // Not its descendant once it exited, so Subprocess leaves it: the test does not
            ProcessHandle.of(Long.parseLong(Files.readString(pidFile).strip())).ifPresent(ProcessHandle::destroyForcibly);
        }
    }

    @Test
    void aProbeIsBoundedAndMerged() {
        var exited = Subprocess.probe(sh("echo a; echo b >&2")).run().orThrow(IllegalStateException::new);
        assertEquals("a\nb\n", exited.out().stdout());
    }

    /** A cancel source that throws: the process it was registered for is stopped before the error goes on. */
    @Test
    void aCancelSourceThatThrowsStillStopsTheProcess() {
        var started = new AtomicReference<List<ProcessHandle>>();
        var error = assertThrows(IllegalStateException.class, () -> Subprocess.command(List.of("sleep", "2796"))
                .untilCancelled(action -> {
                    started.set(ProcessHandle.current().children().toList());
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

    /** Gone by the time the outcome was returned, not eventually. */
    private static void assertGone(long pid) {
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "process " + pid + " still runs");
    }
}
