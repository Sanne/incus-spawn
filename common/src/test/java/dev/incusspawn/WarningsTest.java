package dev.incusspawn;

import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Output;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WarningsTest {

    private final List<String> received = new ArrayList<>();
    private final Output channel = Output.diagnosticsTo(received::add);

    @Test
    void aBindingReceivesWarningsUntilClosed() {
        var outer = new ArrayList<String>();
        try (var ignored = BuildOutput.bind(Output.diagnosticsTo(outer::add))) {
            try (var inner = BuildOutput.bind(channel)) {
                Warnings.warn("to the inner output");
            }
            Warnings.warn("back to the outer output");
        }

        assertEquals(List.of("to the inner output"), received);
        assertEquals(List.of("back to the outer output"), outer);
    }

    /** Withheld work drops its own thread's warnings, and only while it runs; another thread still reports. */
    @Test
    void withheldWorkDropsOnlyItsOwnThreadsWarnings() throws Exception {
        try (var ignored = BuildOutput.bind(channel)) {
            var result = Warnings.withheld(() -> {
                Warnings.warn("withheld");
                var other = new Thread(() -> Warnings.warn("from another thread"));
                other.start();
                try {
                    other.join();
                } catch (InterruptedException e) {
                    throw new AssertionError(e);
                }
                return "done";
            });
            Warnings.warn("after the work");
            assertEquals("done", result);
        }

        assertEquals(List.of("from another thread", "after the work"), received);
    }

    @Test
    void anOutputReportsAMessageOnce() {
        try (var ignored = BuildOutput.bind(channel)) {
            Warnings.warn("repeated");
            Warnings.warn("repeated");
            Warnings.warn("another");
        }

        assertEquals(List.of("repeated", "another"), received);
    }

    @Test
    void anOutputRemembersWhatItReportedAcrossBindings() {
        try (var ignored = BuildOutput.bind(channel)) {
            Warnings.warn("seen in the first session");
        }
        try (var ignored = BuildOutput.bind(channel)) {
            Warnings.warn("seen in the first session");
        }

        assertEquals(List.of("seen in the first session"), received);
    }

    /** A build run on the TUI's released terminal must still print what the TUI logged. */
    @Test
    void anotherOutputReportsWhatThisOneAlreadyDid() {
        var other = new ArrayList<String>();
        try (var ignored = BuildOutput.bind(channel)) {
            Warnings.warn("broken tool file");
        }
        try (var ignored = BuildOutput.bind(Output.diagnosticsTo(other::add))) {
            Warnings.warn("broken tool file");
        }

        assertEquals(List.of("broken tool file"), received);
        assertEquals(List.of("broken tool file"), other);
    }

    @Test
    void forgettingLetsAMessageBeReportedAgain() {
        try (var ignored = BuildOutput.bind(channel)) {
            Warnings.warn("still true");
            Warnings.forgetReported(channel);
            Warnings.warn("still true");
        }

        assertEquals(List.of("still true", "still true"), received);
    }

    @Test
    void blankMessagesAreIgnored() {
        try (var ignored = BuildOutput.bind(channel)) {
            Warnings.warn((String) null);
            Warnings.warn("  ");
        }

        assertEquals(List.of(), received);
    }

    @Test
    void forgettingLetsTheBoundOutputReportAgain() {
        // What the proxy does on each config reload: a problem still there is reported again.
        var seen = new java.util.ArrayList<String>();
        try (var ignored = BuildOutput.bind(Output.diagnosticsTo(seen::add))) {
            Warnings.warn("tool 'x' has proxy configuration but is project-local");
            Warnings.warn("tool 'x' has proxy configuration but is project-local");
            Warnings.forgetReported();
            Warnings.warn("tool 'x' has proxy configuration but is project-local");
        }
        org.junit.jupiter.api.Assertions.assertEquals(2, seen.size(), seen.toString());
    }

    /** A wait notice beside a shell is held with the rest, where plain collecting says it at once. */
    @Test
    void collectingWithWaitsHoldsANoticeOfAWait() {
        var held = new ArrayList<dev.incusspawn.util.TerminalText>();
        var waiting = dev.incusspawn.util.TerminalText.literal("Another isx process is updating the SSH config");
        try (var ignored = BuildOutput.bind(channel)) {
            Warnings.collectedWithWaits(held, () -> {
                Warnings.warnNow(waiting);
                return null;
            });
            assertEquals(List.of(), received);
            Warnings.collected(new ArrayList<>(), () -> {
                Warnings.warnNow(waiting);
                return null;
            });
        }

        assertEquals(List.of(waiting.text()), held.stream().map(dev.incusspawn.util.TerminalText::text).toList());
        assertEquals(List.of(waiting.text()), received);
    }
}
