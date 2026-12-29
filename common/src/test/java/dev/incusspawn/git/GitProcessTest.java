package dev.incusspawn.git;

import dev.incusspawn.util.Eventually;
import dev.incusspawn.config.GitTransferConfig;
import dev.incusspawn.util.SessionProbe;
import dev.incusspawn.util.Subprocess;
import dev.incusspawn.util.ShellGate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** The bounds, progress and cleanup of a monitored Git process, driven by shell stand-ins (#1343). */
class GitProcessTest {

    private static final GitTransferConfig STALL_1S = new GitTransferConfig(Duration.ofSeconds(1), Duration.ofMinutes(1));
    /** Shorter than any budget config.yaml can give: the watch then looks and samples CPU time at its pace. */
    private static final GitTransferConfig STALL_400MS = new GitTransferConfig(Duration.ofMillis(400), Duration.ofMinutes(1));

    private static GitProcess.Result sh(String script, GitTransferConfig limits, List<GitProcess.Progress> seen)
            throws Exception {
        return GitProcess.run(GitProcess.Command.merged(List.of("sh", "-c", script)), null, PreparationGit.SshScope.CHECKOUT, limits, seen::add);
    }

    /** Stdout that could not be read to its end fails, never reads as a shorter answer. */
    @Test
    void stdoutNotReadToItsEndFails() throws Exception {
        var failing = new java.io.OutputStream() {
            @Override
            public void write(int b) throws java.io.IOException {
                throw new java.io.IOException("sink failed");
            }

            @Override
            public void write(byte[] b, int off, int len) throws java.io.IOException {
                throw new java.io.IOException("sink failed");
            }
        };
        var command = new GitProcess.Command(List.of("sh", "-c", "echo refs/heads/main"), System.getenv(), null, null, failing);
        var result = GitProcess.run(command, null, PreparationGit.SshScope.CHECKOUT,
                new GitTransferConfig(Duration.ofMinutes(1), Duration.ofMinutes(1)), p -> {});
        assertEquals(GitProcess.Status.FAILED, result.status());
        assertTrue(result.diagnostics().contains("isx could not read Git's output to its end"), result.diagnostics());
    }

    @Test
    void progressWrittenGraduallyIsReportedLiveAndKeepsTheTransferAlive(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        var seen = new java.util.LinkedHashSet<String>();
        var start = System.nanoTime();
        try (var gate = new ShellGate(dir.resolve("gate"))) {
            // Each line comes once the watch reported the one before. It looks four times in a stall
            // budget, so nine lines take more than two of them, and none is silent for long.
            var result = GitProcess.run(GitProcess.Command.merged(List.of("sh", "-c",
                    "for p in 10 20 30 40 50 60 70 80 90; do printf 'Receiving objects: %s%%\\r' $p >&2; " + gate.await() + "; done;"
                            + " echo 'Receiving objects: 100%, done.' >&2")), null, PreparationGit.SshScope.CHECKOUT, STALL_400MS, progress -> {
                        if (progress.line() != null && progress.line().endsWith("0%") && seen.add(progress.line())) gate.open();
                    });
            assertEquals(GitProcess.Status.OK, result.status());
            assertEquals("Receiving objects: 100%, done.", result.diagnostics());
        }
        assertEquals(List.of(10, 20, 30, 40, 50, 60, 70, 80, 90).stream().map(p -> "Receiving objects: " + p + "%").toList(),
                List.copyOf(seen), "progress seen as it happened");
        assertTrue(System.nanoTime() - start > Duration.ofMillis(400).toNanos(), "past the stall budget, or this tested nothing");
    }

    /**
     * On macOS the watch's own sample is a {@code ps}, which a loaded machine can hold up for most of the
     * budget: output that comes meanwhile is activity after it, and the wait is not Git's silence (#3847).
     */
    @Test
    void aSlowSampleIsNotTakenForGitsSilence() {
        var clock = new AtomicLong();
        var tail = new GitProcess.Tail();
        var writesDuringSample = new AtomicBoolean(true);
        var watch = new GitProcess.StallWatch(tail, Duration.ofMillis(400), p -> {}, clock::get, (process, at) -> {
            clock.addAndGet(Duration.ofMillis(350).toNanos());
            if (writesDuringSample.get()) tail.write('x');
            return activity(at, 1, 0, 0);
        });
        assertTrue(looksAfter(100, clock, watch), "the first sample took 350 ms");
        assertTrue(looksAfter(100, clock, watch), "silent for 100 ms since the first sample");
        assertTrue(looksAfter(300, clock, watch), "output came during the second sample");
        writesDuringSample.set(false);
        assertTrue(looksAfter(100, clock, watch), "silent for 100 ms since the second sample");
        assertFalse(looksAfter(300, clock, watch), "silent for the whole budget");
    }

    /** Git may work while a sample is held up: only the next sample can tell, so that time is not idle yet. */
    @Test
    void aSlowSamplesOwnTimeIsNotIdleUntilTheNextSampleSaysSo() {
        var clock = new AtomicLong();
        var cpu = new AtomicLong();
        var watch = new GitProcess.StallWatch(new GitProcess.Tail(), Duration.ofMillis(1500), p -> {}, clock::get, (process, at) -> {
            clock.addAndGet(Duration.ofMillis(600).toNanos());
            return activity(at, 1, cpu.get(), 0);
        });
        assertTrue(looksAfter(100, clock, watch), "the first sample");
        assertTrue(looksAfter(1000, clock, watch), "idle for 1 s when the second sample began");
        assertTrue(looksAfter(250, clock, watch), "no sample since");
        cpu.set(Duration.ofSeconds(1).toNanos());
        assertTrue(looksAfter(750, clock, watch), "the third sample shows work");
        assertTrue(looksAfter(1000, clock, watch), "idle for 1 s since");
        assertFalse(looksAfter(1000, clock, watch), "idle for the whole budget");
    }

    private static boolean looksAfter(long millis, AtomicLong clock, GitProcess.StallWatch watch) {
        clock.addAndGet(Duration.ofMillis(millis).toNanos());
        return watch.keepGoing(ProcessHandle.current());
    }

    @Test
    void aSilentIdleHelperIsStoppedAsAStallAndKilled() throws Exception {
        var helper = new AtomicReference<Long>();
        long start = System.nanoTime();
        var result = GitProcess.run(GitProcess.Command.merged(List.of("sh", "-c", "echo started >&2; sleep 600 & wait")), null, PreparationGit.SshScope.CHECKOUT, STALL_400MS, p -> {
            if (helper.get() == null) GitProcessTest.children().forEach(c -> helper.compareAndSet(null, c));
        });
        assertEquals(GitProcess.Status.STALLED, result.status());
        assertEquals("stalled: no output, I/O or CPU work for 400ms", result.stopReason());
        assertEquals("started", result.diagnostics());
        assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(10)) < 0);
        assertNoneAlive(helper.get());
    }

    /**
     * What Git's tree prints while it is being killed is not what it said: on macOS sh reports its
     * killed job ({@code Terminated: 15}) between the kill of its child and its own (#2114).
     * The kill always makes it print: sh ends only through its trap, even if its child dies first.
     */
    @Test
    void whatTheKillMakesItPrintIsNotReported() throws Exception {
        var result = sh("trap 'echo Terminated: 15 >&2; exit 143' TERM; echo started >&2; sleep 600 & while :; do wait; done",
                STALL_400MS, new CopyOnWriteArrayList<>());
        assertEquals(GitProcess.Status.STALLED, result.status());
        assertEquals("started", result.diagnostics());
    }

    /** A prompt Git's helper stalled on has no newline yet, and is still what it said. */
    @Test
    void anUnendedLineItStalledOnIsReported() throws Exception {
        var result = sh("echo started >&2; printf 'Password: ' >&2; sleep 600 & wait", STALL_400MS, new CopyOnWriteArrayList<>());
        assertEquals(GitProcess.Status.STALLED, result.status());
        assertEquals("started\nPassword:", result.diagnostics());
    }

    /** Any other unended line may be cut inside a credential, which nothing recognizes then (#3597). */
    @Test
    void anUnendedLineThatIsNoPromptIsNotReported() throws Exception {
        var result = sh("echo started >&2; printf 'fatal: https://bob:hun' >&2; sleep 600 & wait", STALL_400MS, new CopyOnWriteArrayList<>());
        assertEquals(GitProcess.Status.STALLED, result.status());
        assertEquals("started", result.diagnostics());
    }

    @Test
    void quietButBusyLocalWorkIsNotAStall() throws Exception {
        // The first start of the PATH's perl (on macOS not always OwnSession's /usr/bin/perl, which earlier
        // tests start) can spend the whole budget on loading, waiting rather than using the CPU, and macOS
        // shows the watch no I/O: it happens here, before anything is watched (#3527).
        assertInstanceOf(Subprocess.Outcome.Exited.class, Subprocess.command(List.of("perl", "-MTime::HiRes=time", "-e", "time"))
                .timeout(Duration.ofMinutes(1)).noInput().capture(1024, 1024).run());
        // Like resolving deltas: no output for two and a half times the stall budget, but using the CPU
        // throughout, then a last line as Git prints one.
        var result = GitProcess.run(GitProcess.Command.merged(List.of("perl", "-MTime::HiRes=time", "-e",
                        "my $end = time + 1.0; while (time < $end) { my $x = 0; $x++ for 1..2000; }"
                        + " print STDERR qq{Resolving deltas: 100%, done.\\n};")),
                null, PreparationGit.SshScope.CHECKOUT, STALL_400MS, p -> {});
        assertEquals(GitProcess.Status.OK, result.status(), result.stopReason());
        assertEquals("Resolving deltas: 100%, done.", result.diagnostics());
    }

    @Test
    void aStallBudgetOfCenturiesIsNoError() throws Exception {
        var result = sh("echo done >&2", new GitTransferConfig(Duration.ofDays(1_000_000), Duration.ofMinutes(1)),
                new CopyOnWriteArrayList<>());
        assertEquals(GitProcess.Status.OK, result.status());
    }

    @Test
    void aHelperThatWakesBrieflyButNeverProgressesIsStillAStall() throws Exception {
        // Like git-remote-http polling curl against a server that never answers: a clock tick every
        // couple of seconds (about 0.5% of a CPU), no output, no I/O and no new processes. The budget
        // spans more than one second's sample, each holding about two of its wakes.
        var result = GitProcess.run(GitProcess.Command.merged(List.of("perl", "-e",
                        "while (1) { select(undef, undef, undef, 0.5); my $x = 0; $x++ for 1..200000; }")),
                null, PreparationGit.SshScope.CHECKOUT, new GitTransferConfig(Duration.ofMillis(1500), Duration.ofMinutes(1)), p -> {});
        assertEquals(GitProcess.Status.STALLED, result.status());
    }

    @Test
    void cpuCountsAsWorkOnlyAsAShareOfTheQuietSpell() {
        long minute = Duration.ofMinutes(1).toNanos();
        var before = activity(0, 1, 0, 100);
        // The measured idle git-remote-http: one 10ms tick a minute.
        assertFalse(activity(minute, 1, Duration.ofMillis(10).toNanos(), 100).busierThan(before));
        assertTrue(activity(minute, 1, Duration.ofSeconds(10).toNanos(), 100).busierThan(before));
        assertTrue(activity(minute, 1, 0, 101).busierThan(before), "any I/O is work");
    }

    @Test
    void aHelperThatExitsIsNeitherWorkNorHidesTheOthers() {
        long second = Duration.ofSeconds(1).toNanos();
        var before = new GitProcess.Activity(0, java.util.Map.of(
                1L, new GitProcess.Usage(0, 100), 2L, new GitProcess.Usage(5 * second, 500)));
        assertFalse(activity(second, 1, 0, 100).busierThan(before), "helper 2 exited");
        assertTrue(activity(second, 1, second / 2, 100).busierThan(before), "git itself is busy");
    }

    private static GitProcess.Activity activity(long at, long pid, long cpu, long io) {
        return new GitProcess.Activity(at, java.util.Map.of(pid, new GitProcess.Usage(cpu, io)));
    }

    @Test
    void psTimesParseInBothPlatformsFormats() {
        assertEquals(Duration.ofMillis(1_230).toNanos(), GitProcess.parsePsTime("0:01.23"));
        assertEquals(Duration.ofSeconds(3_723).toNanos(), GitProcess.parsePsTime("01:02:03"));
        assertEquals(Duration.ofDays(2).plusSeconds(5).toNanos(), GitProcess.parsePsTime("2-00:00:05"));
    }

    @Test
    void theTotalLimitStopsEvenABusyTransfer() throws Exception {
        var limits = new GitTransferConfig(null, Duration.ofSeconds(1));
        var result = sh("while :; do :; done", limits, new CopyOnWriteArrayList<>());
        assertEquals(GitProcess.Status.TIMED_OUT, result.status());
        assertEquals("timed out after 1s", result.stopReason());
    }

    @Test
    void interruptingTheWaitDuringABlockingReadKillsTheTreeAndReturnsPromptly() throws Exception {
        var outcome = new AtomicReference<GitProcess.Result>();
        var stillInterrupted = new AtomicReference<Boolean>();
        var helper = new AtomicReference<Long>();
        var started = new java.util.concurrent.CountDownLatch(1);
        var caller = Thread.ofPlatform().start(() -> {
            try {
                // The helper keeps the output pipe open, so a plain read would never return.
                outcome.set(GitProcess.run(GitProcess.Command.merged(List.of("sh", "-c", "sleep 600 & wait")), null, PreparationGit.SshScope.CHECKOUT,
                        GitTransferConfig.DEFAULT, p -> {
                            children().forEach(c -> helper.compareAndSet(null, c));
                            if (helper.get() != null) started.countDown();
                        }));
                stillInterrupted.set(Thread.currentThread().isInterrupted());
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        started.await();
        long start = System.nanoTime();
        caller.interrupt();
        caller.join(10_000);
        assertFalse(caller.isAlive(), "the wait was released");
        assertTrue(Duration.ofNanos(System.nanoTime() - start).compareTo(Duration.ofSeconds(8)) < 0);
        assertEquals(GitProcess.Status.INTERRUPTED, outcome.get().status());
        assertTrue(stillInterrupted.get(), "the interrupt is kept for the caller");
        assertNoneAlive(helper.get());
    }

    @Test
    void aSecondInterruptDuringTheTermWaitStillKillsAHelperThatIgnoresSigterm() throws Exception {
        var helper = new AtomicReference<Long>();
        var started = new java.util.concurrent.CountDownLatch(1);
        var caller = Thread.ofPlatform().start(() -> {
            try {
                GitProcess.run(GitProcess.Command.merged(List.of("sh", "-c", "trap '' TERM; sleep 600 & wait")), null, PreparationGit.SshScope.CHECKOUT,
                        GitTransferConfig.DEFAULT, p -> {
                            children().forEach(c -> helper.compareAndSet(null, c));
                            if (helper.get() != null) started.countDown();
                        });
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        started.await();
        caller.interrupt();
        dev.incusspawn.util.Eventually.await("the wait after SIGTERM", () -> dev.incusspawn.util.ThreadStack.isIn(
                caller, dev.incusspawn.util.OwnSession.class, "awaitExit"));
        caller.interrupt();
        caller.join(15_000);
        assertFalse(caller.isAlive(), "the wait was released");
        assertNoneAlive(helper.get());
    }

    @Test
    void theSshCommandCheckReadsGitConfigWithTheEnvironmentGitRunsWith(@TempDir Path repo) throws Exception {
        GitTestUtils.git(repo, "init", "-q");
        var injected = new java.util.HashMap<>(System.getenv());
        injected.keySet().removeIf(k -> k.startsWith("GIT_"));
        injected.putAll(java.util.Map.of("GIT_CONFIG_COUNT", "1", "GIT_CONFIG_KEY_0", "core.sshCommand",
                "GIT_CONFIG_VALUE_0", "ssh -i work_key"));
        var plain = new java.util.HashMap<>(injected);
        plain.keySet().removeIf(k -> k.startsWith("GIT_CONFIG_"));
        PreparationGit.nonInteractiveSsh(injected, repo, PreparationGit.SshScope.CHECKOUT);
        assertEquals("ssh -o BatchMode=yes -i work_key", injected.get("GIT_SSH_COMMAND"), "the injected sshCommand, without prompts");

        PreparationGit.nonInteractiveSsh(plain, repo, PreparationGit.SshScope.CHECKOUT);
        assertEquals("ssh -o BatchMode=yes", plain.get("GIT_SSH_COMMAND"));
    }

    @Test
    void runsWithoutAnyWayToPrompt() throws Exception {
        var result = GitProcess.run(GitProcess.Command.merged(List.of("sh", "-c",
                        "read line; echo \"read=$? prompt=$GIT_TERMINAL_PROMPT ssh=$GIT_SSH_COMMAND\" >&2")),
                null, PreparationGit.SshScope.CHECKOUT, STALL_1S, p -> {});
        assertEquals(GitProcess.Status.OK, result.status());
        assertEquals("read=1 prompt=0 ssh=ssh -o BatchMode=yes", result.diagnostics());
    }

    @Test
    void psReportsTheCpuTimesOfAProcessTree() throws Exception {
        // The macOS path: there the JDK reports CPU time only for its own process.
        var helper = new ProcessBuilder("sleep", "30").start();
        try {
            var times = GitProcess.psCpuNanos(List.of(ProcessHandle.current(), helper.toHandle()));
            assertNotNull(times);
            assertEquals(java.util.Set.of(ProcessHandle.current().pid(), helper.pid()), times.keySet());
            assertTrue(times.get(ProcessHandle.current().pid()) > 0, "this JVM has used the CPU");
        } finally {
            helper.destroyForcibly();
        }
    }

    @Test
    void aRepositorysOwnSshCommandKeepsItsOptionsButCannotPrompt(@TempDir Path repo) throws Exception {
        GitTestUtils.git(repo, "init", "-q");
        GitTestUtils.git(repo, "config", "core.sshCommand", "ssh -i work_key");
        var result = GitProcess.run(GitProcess.Command.merged(List.of("sh", "-c", "echo \"ssh=${GIT_SSH_COMMAND-unset}\" >&2")),
                repo, PreparationGit.SshScope.CHECKOUT, STALL_1S, p -> {});
        assertEquals("ssh=ssh -o BatchMode=yes -i work_key", result.diagnostics());
    }

    @Test
    void crlfEndsALineWhileABareCrIsAProgressUpdate() throws Exception {
        var seen = new CopyOnWriteArrayList<GitProcess.Progress>();
        var result = sh("printf 'Receiving objects:  50%%\\rReceiving objects: 100%%, done.\\n"
                + "warning: one\\r\\nfatal: two\\r\\nReceiving objects:  9%%\\r' >&2", STALL_1S, seen);
        assertEquals(List.of("Receiving objects: 100%, done.", "warning: one", "fatal: two", "Receiving objects:  9%"),
                result.diagnostics().lines().toList());
    }

    @Test
    void diagnosticsAreBoundedAndFreeOfTerminalEscapes() throws Exception {
        var long_ = "x".repeat(5000);
        var result = sh("i=0; while [ $i -lt 5000 ]; do echo \"line $i\" >&2; i=$((i+1)); done;"
                + " printf '\\033[31mremote: red\\033[0m\\033[K\\n' >&2; echo '" + long_ + "' >&2; exit 3",
                STALL_1S, new CopyOnWriteArrayList<>());
        assertEquals(GitProcess.Status.FAILED, result.status());
        var lines = result.diagnostics().lines().toList();
        assertEquals(GitProcess.TAIL_LINES, lines.size());
        assertEquals("line 4982", lines.getFirst());
        assertEquals("remote: red", lines.get(lines.size() - 2));
        assertEquals(GitProcess.MAX_LINE, lines.getLast().length());
    }

    /**
     * A build's Git leads a session of its own: the terminal's Ctrl+C, which may be a copy, reaches isx
     * alone, and isx decides (#1425). A session leader leads its process group, which ps shows everywhere.
     */
    @Test
    void buildGitIsOutOfTheTerminalsProcessGroup() throws Exception {
        SessionProbe.assumeSession();
        var result = GitProcess.run(GitProcess.Command.merged(SessionProbe.SH), null, PreparationGit.SshScope.BUILD, STALL_1S, p -> {});
        assertEquals(GitProcess.Status.OK, result.status(), result.diagnostics());
        assertTrue(SessionProbe.leadsItsGroup(result.diagnostics()),
                "Git shares the process group of isx, so Ctrl+C reaches it: " + result.diagnostics());
    }

    /** update-all is no build: no second Ctrl+C guards it, and the first one stops its Git at once. */
    @Test
    void updateAllGitStaysInTheTerminalsProcessGroup(@TempDir Path repo) throws Exception {
        var result = GitProcess.run(GitProcess.Command.merged(List.of("sh", "-c", "ps -o pgid= -p $$")),
                repo, PreparationGit.SshScope.CHECKOUT, STALL_1S, p -> {});
        assertEquals(GitProcess.Status.OK, result.status(), result.diagnostics());
        assertEquals(SessionProbe.look(ProcessHandle.current().pid()).processGroup(), result.diagnostics().strip());
    }

    private static java.util.stream.Stream<Long> children() {
        return ProcessHandle.current().descendants()
                .filter(p -> p.info().command().map(c -> c.endsWith("sleep")).orElse(false))
                .map(ProcessHandle::pid);
    }

    private static void assertNoneAlive(Long pid) throws Exception {
        assertNotNull(pid, "the helper was seen");
        Eventually.holdsWithin(Duration.ofMillis(5000), () -> !(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false)));
        assertFalse(ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false), "helper " + pid + " survived");
    }
}
