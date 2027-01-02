package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.InstanceDestroyer;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.RecordingOutput;
import dev.incusspawn.util.TerminalOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What {@code isx destroy} reports when its arguments name nothing it can act on, and its block layout (#1703). */
@ExtendWith(IsolatedHome.class)
class DestroyCommandOutputTest {

    private static List<String> destroy(String name, boolean allTemplates, boolean allInstances) throws Exception {
        var command = new DestroyCommand();
        command.name = name;
        command.allTemplates = allTemplates;
        command.allInstances = allInstances;
        var recorded = RecordingOutput.during(() -> assertEquals(1, command.execute(null).getResultValue()));
        return recorded.events(RecordingOutput.Kind.ERROR).stream().map(RecordingOutput.Event::msg).toList();
    }

    /** Each refusal is one error, which the TUI's log and a recorder keep, not a raw "Error:" line on stderr. */
    @Test
    void conflictingArgumentsAreAnError() throws Exception {
        assertEquals(List.of("give --all-templates or --all-instances, not both."),
                destroy(null, true, true));
        assertEquals(List.of("give a name or --all-templates / --all-instances, not both."),
                destroy("box", true, false));
        assertEquals(List.of("give the name of what to destroy, or --all-templates / --all-instances."),
                destroy(null, false, false));
    }

    /** A bulk destroy that left something behind, which fails the command, ends on an error. */
    @Test
    void aBulkDestroyThatLeftSomethingBehindEndsOnAnError() {
        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.SUCCESS, "Destroyed 2 instances")),
                summarized(new DestroyCommand.DestroyResult(2, 0, 0)));
        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.SUCCESS, "Destroyed 1 instance")),
                summarized(new DestroyCommand.DestroyResult(1, 0, 0)));
        var busy = summarized(new DestroyCommand.DestroyResult(1, 1, 0));
        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.ERROR,
                "could not destroy 1 of 2 instances: 1 in use by another isx process.", InstanceStart.BUSY_ADVICE)), busy);
        var both = summarized(new DestroyCommand.DestroyResult(1, 1, 1));
        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.ERROR,
                "could not destroy 2 of 3 instances: 1 in use by another isx process, 1 failed, as shown above.",
                InstanceStart.BUSY_ADVICE)), both);
        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.ERROR,
                "could not destroy 1 of 1 instance: 1 failed, as shown above.")),
                summarized(new DestroyCommand.DestroyResult(0, 0, 1)), "no advice about a busy one when none was");
    }

    /** A busy instance keeps its record, which is not a tool that refused to remove one. */
    @Test
    void aBulkDestroyThatSkippedABusyInstanceStillForgetsInstancesDeletedWithoutIsx() throws Exception {
        var records = Environment.herdrMachinesDir();
        Files.createDirectories(records);
        for (var name : List.of("busy", "free", "gone")) Files.writeString(records.resolve(name), "-\n");
        var daemon = new FakeIncusDaemon()
                .container("busy", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE))
                .container("free", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE));
        var result = new DestroyCommand.DestroyResult[1];
        var locks = new StartStopCommandTest.Locks();
        locks.hold("busy");
        RecordingOutput.during(() -> result[0] = DestroyCommand.destroyNames(daemon.client(), locks, List.of("busy", "free")));
        assertEquals(new DestroyCommand.DestroyResult(1, 1, 0), result[0]);
        assertTrue(Files.exists(records.resolve("busy")));
        assertFalse(Files.exists(records.resolve("gone")), "its record would keep a new instance of the name out of herdr");
    }

    /**
     * A single destroy opens a column-2 header, runs its step at column 4 without repeating the
     * header, and closes at column 2 with {@code ✓ Destroyed <name>}.
     */
    @Test
    void singleDestroyFramesHeaderStepsAndSuccessOnAlignedColumns() {
        var daemon = new FakeIncusDaemon()
                .container("isx-destroy", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE))
                .container("tpl-dev", Map.of(Metadata.TYPE, Metadata.TYPE_BASE));
        var out = new ByteArrayOutputStream();
        var err = new ByteArrayOutputStream();
        var terminal = TerminalOutput.to(
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(err, true, StandardCharsets.UTF_8));
        try (var ignored = BuildOutput.bind(terminal)) {
            assertEquals(0, new DestroyCommand()
                    .destroySingle(daemon.client(), new StartStopCommandTest.Locks(), "isx-destroy")
                    .getResultValue());
        }
        assertEquals("""

                  ● Destroying isx-destroy
                    Deleting instance... done.

                  ✓ Destroyed isx-destroy
                """, BuildOutput.stripAnsi(out.toString(StandardCharsets.UTF_8)));
        assertEquals("", err.toString(StandardCharsets.UTF_8));

        out.reset();
        err.reset();
        try (var ignored = BuildOutput.bind(terminal)) {
            assertEquals(0, new DestroyCommand()
                    .destroySingle(daemon.client(), new StartStopCommandTest.Locks(), "tpl-dev")
                    .getResultValue());
        }
        assertEquals("""

                  ● Destroying tpl-dev
                    Deleting template... done.

                  ✓ Destroyed tpl-dev
                """, BuildOutput.stripAnsi(out.toString(StandardCharsets.UTF_8)));
        assertEquals("""
                    'tpl-dev' is a template: 'isx branch' cannot copy it again until it is rebuilt.
                    The instances already branched from it keep working.
                """, BuildOutput.stripAnsi(err.toString(StandardCharsets.UTF_8)));
    }

    /** Host-tool removals align as {@code ✓} steps under a single destroy and as notes under a bulk step. */
    @Test
    void hostToolRemovalsAlignUnderTheirBlockOrStep() {
        var out = new ByteArrayOutputStream();
        var terminal = TerminalOutput.to(
                new PrintStream(out, true, StandardCharsets.UTF_8),
                new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8));
        try (var ignored = BuildOutput.bind(terminal)) {
            try (var block = BuildOutput.header("Destroying isx-destroy")) {
                BuildOutput.stepStart("Deleting instance");
                BuildOutput.stepDone();
                InstanceDestroyer.saidRemoved(List.of("herdr"), BuildOutput.bound());
                block.success("Destroyed isx-destroy");
            }
            try (var block = BuildOutput.header("Destroying 2 instances")) {
                BuildOutput.stepStart("Destroying isx-a");
                BuildOutput.stepDone();
                InstanceDestroyer.saidRemovedUnderStep(List.of("herdr"), BuildOutput.bound());
                BuildOutput.stepStart("Destroying isx-b");
                BuildOutput.stepDone();
                block.success("Destroyed 2 instances");
            }
        }
        assertEquals("""

                  ● Destroying isx-destroy
                    Deleting instance... done.
                    ✓ Removed from herdr

                  ✓ Destroyed isx-destroy

                  ● Destroying 2 instances
                    Destroying isx-a... done.
                      Removed from herdr
                    Destroying isx-b... done.

                  ✓ Destroyed 2 instances
                """, BuildOutput.stripAnsi(out.toString(StandardCharsets.UTF_8)));
    }

    private static List<RecordingOutput.Event> summarized(DestroyCommand.DestroyResult result) {
        return RecordingOutput.during(() -> {
            try (var block = BuildOutput.header("Destroying instances")) {
                DestroyCommand.summarize(block, result, "instance");
            }
        }).events().stream().filter(e -> e.kind() != RecordingOutput.Kind.HEADER).toList();
    }
}
