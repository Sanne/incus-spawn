package dev.incusspawn.command;

import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** How {@code isx shell} and {@code isx run} say why an instance cannot be prepared (#1703). */
class InstancePrepRefusalTest {

    /** One error, its advice under it, which the TUI's log and a recorder keep, never raw stderr lines. */
    @Test
    void aMissingInstanceIsAnErrorWithItsAdvice() {
        var incus = mock(IncusClient.class);
        when(incus.instanceMetadataOrThrow("box")).thenReturn(null);
        var recorded = RecordingOutput.during(() -> assertNull(InstancePrep.prepareInstance(incus, "box")));
        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.ERROR,
                "no instance named 'box' found.", "Run 'isx list' to see available instances.")),
                recorded.events(RecordingOutput.Kind.ERROR));
    }

    /** A name Incus would refuse is said as one that is not there, and never asked for. */
    @Test
    void aNameIncusWouldNotAcceptIsAMissingInstance() {
        var incus = mock(IncusClient.class);
        var recorded = RecordingOutput.during(() -> {
            assertNull(InstancePrep.prepareInstanceWithMetadata(incus, "my_box"));
            assertNull(InstancePrep.prepareShellWithMetadata(incus, "my_box"));
        });
        assertEquals(List.of("no instance named 'my_box' found.", "no instance named 'my_box' found."),
                recorded.events(RecordingOutput.Kind.ERROR).stream().map(RecordingOutput.Event::msg).toList());
        verifyNoInteractions(incus);
    }
}
