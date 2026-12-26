package dev.incusspawn.lifecycle;

import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.util.TerminalText;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;

import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

/** The reads a command shares between its steps ({@link HostReads}). */
@ExtendWith(TempHome.class)
class HostReadsTest {

    private static final String NAME = "dev-1";

    /**
     * Another isx may hold an instance's secret lock for minutes: a step that waited for it reads
     * config.yaml and the tools again, so what it gives the instance is not from before the wait.
     */
    @Test
    void aStepThatWaitedForAnotherIsxReadsAgain() throws Exception {
        var incus = new FakeIncusDaemon().client();
        var reads = HostReads.forStart();
        var config = reads.config();
        var tools = reads.tools();
        var declared = reads.declaredInBackground();

        try (var free = lock(incus, reads, RecordingOutput.QUIET)) {
            assertSame(config, reads.config(), "a lock taken at once keeps what was read");
            assertSame(tools, reads.tools());
            assertSame(declared, reads.declaredInBackground());
        }

        var held = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var holder = CompletableFuture.runAsync(() -> {
            try (var lock = lock(incus, HostReads.forStart(), RecordingOutput.QUIET)) {
                held.countDown();
                release.await();
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        held.await();
        // The wait is announced before it begins, which lets the holder go
        try (var waited = lock(incus, reads, new Output() {
            @Override
            public void step(TerminalText text) {
                release.countDown();
            }

            @Override
            public void warn(TerminalText text, TerminalText... details) {}
        })) {
            assertNotSame(config, reads.config());
            assertNotSame(tools, reads.tools());
            assertNotSame(declared, reads.declaredInBackground());
        } finally {
            release.countDown();
        }
        holder.join();
    }

    private static dev.incusspawn.util.HostLock lock(dev.incusspawn.incus.IncusClient incus, HostReads reads, Output out) {
        return InstanceLifecycle.secretLock(incus, NAME, MachineType.CONTAINER, "starting " + NAME, reads, out);
    }
}
