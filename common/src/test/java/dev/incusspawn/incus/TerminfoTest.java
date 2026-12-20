package dev.incusspawn.incus;

import dev.incusspawn.util.Eventually;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/** The host's terminfo is read once per process, and a guest that holds it is not asked again (#3381). */
class TerminfoTest {

    @Test
    void theHostIsReadOncePerTermAndNobodyWaitsForTheRead() throws Exception {
        var reads = new AtomicInteger();
        var release = new CountDownLatch(1);
        var term = "isx-test-once-" + System.nanoTime();
        var first = Terminfo.answer(term, t -> {
            reads.incrementAndGet();
            try {
                release.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return new Terminfo.Entry("source of " + t);
        });
        assertFalse(first.isDone(), "the caller goes on while infocmp runs");

        var second = Terminfo.answer(term, t -> {
            throw new AssertionError("read a second time");
        });
        assertSame(first, second);
        release.countDown();
        assertEquals("source of " + term, second.join().source());
        assertEquals(1, reads.get());
    }

    @Test
    void aStockTermIsNeverRead() {
        assertInstanceOf(Terminfo.NoEntry.class, Terminfo.answer("xterm-256color", t -> {
            throw new AssertionError("a stock term needs nothing from the host");
        }).getNow(null));
    }

    /** A read that timed out or failed is no answer: the next caller reads again, and may get the entry. */
    @Test
    void aFailedReadIsReadAgain() throws Exception {
        var term = "isx-test-read-again-" + System.nanoTime();
        var failed = Terminfo.answer(term, t -> {
            throw new IllegalStateException("infocmp could not run");
        });
        assertInstanceOf(Terminfo.Unread.class, failed.join());

        var reads = new AtomicInteger();
        java.util.function.Function<String, Terminfo.HostAnswer> read = t -> {
            reads.incrementAndGet();
            return new Terminfo.Entry("source");
        };
        Eventually.await("the failed read to be dropped", () -> Terminfo.answer(term, read) != failed);
        assertEquals("source", Terminfo.answer(term, t -> {
            throw new AssertionError("an answer is kept");
        }).join().source());
        assertEquals(1, reads.get());
    }

    /** infocmp's own "no entry" is an answer, and it is kept. */
    @Test
    void aHostWithoutTheEntryIsAskedOnce() {
        var term = "isx-test-no-entry-" + System.nanoTime();
        assertInstanceOf(Terminfo.NoEntry.class, Terminfo.answer(term, t -> new Terminfo.NoEntry()).join());
        assertNull(Terminfo.answer(term, t -> {
            throw new AssertionError("read a second time");
        }).join().source());
    }

    @Test
    void aSecondShellIntoTheSameInstanceAsksItNothing() {
        // The guest has the entry: the first shell's infocmp exits 0, and no second one runs
        var daemon = new FakeIncusDaemon().container("box", Map.of()).servesExecs();
        var id = "uuid-" + System.nanoTime();
        InteractiveShell.propagateTerminfo(daemon.client(), "box", id, "isx-test-term");
        assertEquals(1, daemon.execs().size());

        InteractiveShell.propagateTerminfo(daemon.client(), "box", id, "isx-test-term");
        assertEquals(1, daemon.execs().size(), "the guest was already seen holding it: " + daemon.execs());

        // Another instance under the same name, or one with no id, is asked again
        InteractiveShell.propagateTerminfo(daemon.client(), "box", id + "-again", "isx-test-term");
        InteractiveShell.propagateTerminfo(daemon.client(), "box", null, "isx-test-term");
        assertEquals(3, daemon.execs().size());
    }

    /**
     * A guest without the entry, while the host's read failed: nothing is installed, and the next
     * shell asks again rather than taking the failure for "the host has none" for the whole session.
     */
    @Test
    void aGuestIsNotRememberedOnAFailedHostRead() {
        var daemon = new FakeIncusDaemon().container("box", Map.of()).execExit("infocmp", 1);
        var id = "uuid-" + System.nanoTime();
        var unread = "isx-test-host-unread-" + System.nanoTime();
        InteractiveShell.propagateTerminfo(daemon.client(), "box", id, unread, t -> new Terminfo.Unread());
        assertEquals(1, daemon.execs().size(), "the check alone: there is nothing to install");
        assertFalse(Terminfo.known(id, unread));

        // infocmp saying the host has none is remembered: no later shell could give it either
        var none = "isx-test-host-none-" + System.nanoTime();
        InteractiveShell.propagateTerminfo(daemon.client(), "box", id, none, t -> new Terminfo.NoEntry());
        assertTrue(Terminfo.known(id, none));
    }

    @Test
    void aGuestWhoseCheckFailedIsAskedAgain() {
        // The guest lacks it and the tic fails: nothing is remembered, so the next shell tries again
        var term = "isx-test-install-fails-" + System.nanoTime();
        Terminfo.answer(term, t -> new Terminfo.Entry("source"));
        var daemon = new FakeIncusDaemon().container("box", Map.of()).execExit("infocmp", 1).execExit("tic", 1);
        var id = "uuid-" + System.nanoTime();
        InteractiveShell.propagateTerminfo(daemon.client(), "box", id, term);
        assertEquals(2, daemon.execs().size(), "the check, then the install");
        InteractiveShell.propagateTerminfo(daemon.client(), "box", id, term);
        assertEquals(4, daemon.execs().size());
    }
}
