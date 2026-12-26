package dev.incusspawn.command;

import dev.incusspawn.util.Eventually;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.util.TerminalText;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/** Which of the exit hook and the work has what isx made, when both want it at once (#3603). */
class RemovedAtExitTest {

    private static final class Thing extends RemovedAtExit {
        final List<String> removals = new ArrayList<>();

        Thing() {
            super(TerminalText.literal("thing"), "test-thing");
            register();
        }

        @Override boolean made() { return true; }
        @Override void sayRemoving(Output out) {}
        @Override RuntimeException attempt() {
            removals.add("removed");
            return null;
        }
        @Override void warnLeft(Output out, TerminalText why) {}
    }

    /** The exit begins once close waits for the monitor: the work stops only because the hook removes the thing. */
    @Test
    void anExitThatBeginsWhileTheWorkClosesHasTheThing() {
        var hooks = new ArrayList<Thread>();
        var real = RemovedAtExit.exitHooks;
        RemovedAtExit.exitHooks = hooks::add;
        try {
            RecordingOutput.during(() -> {
                var thing = new Thing();
                var thrown = new AtomicReference<Throwable>();
                var closing = Thread.ofPlatform().unstarted(() -> {
                    try {
                        thing.close();
                    } catch (Throwable e) {
                        thrown.set(e);
                    }
                });
                synchronized (thing) {
                    closing.start();
                    await(() -> closing.getState() == Thread.State.BLOCKED);
                    hooks.getFirst().start();
                    await(() -> hooks.getFirst().getState() == Thread.State.TIMED_WAITING);
                }
                await(() -> !closing.isAlive());

                assertInstanceOf(RemovedAtExit.Exiting.class, thrown.get());
                assertEquals(List.of("removed"), thing.removals);
            });
        } finally {
            RemovedAtExit.exitHooks = real;
        }
    }

    private static void await(Eventually.Condition condition) {
        try {
            Eventually.await("the other thread", Duration.ofSeconds(10), condition);
        } catch (Exception e) {
            throw new AssertionError(e);
        }
    }
}
