package dev.incusspawn.lifecycle;

import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InstanceDestroyerTest {

    /** What isx destroy says after its step, one line per host tool, depending on its enclosing block. */
    @Test
    void theRemovalIsSaidOnceForEachHostTool() {
        var single = RecordingOutput.during(() ->
                InstanceDestroyer.saidRemoved(List.of("herdr", "Rex"), BuildOutput.bound()));
        assertEquals(List.of(
                new RecordingOutput.Event(RecordingOutput.Kind.OK, "Removed from herdr"),
                new RecordingOutput.Event(RecordingOutput.Kind.OK, "Removed from Rex")),
                single.events());

        var underStep = RecordingOutput.during(() ->
                InstanceDestroyer.saidRemovedUnderStep(List.of("herdr", "Rex"), BuildOutput.bound()));
        assertEquals(List.of(
                new RecordingOutput.Event(RecordingOutput.Kind.STEP_NOTE, "Removed from herdr"),
                new RecordingOutput.Event(RecordingOutput.Kind.STEP_NOTE, "Removed from Rex")),
                underStep.events());

        var named = RecordingOutput.during(() ->
                InstanceDestroyer.saidRemoved(InstanceName.of("ws"), List.of("herdr", "Rex"), BuildOutput.bound()));
        assertEquals(List.of(
                new RecordingOutput.Event(RecordingOutput.Kind.OK, "Removed ws from herdr"),
                new RecordingOutput.Event(RecordingOutput.Kind.OK, "Removed ws from Rex")),
                named.events());
    }

    @Test
    void aGuardedDeleteReadsUnderItsMarkAndTakesTheMarkBackWhenRefused() {
        var daemon = new FakeIncusDaemon().container("orphan", Map.of(Metadata.MCP_SESSION, "3-300"));
        daemon.clearRequests();

        assertFalse(InstanceDestroyer.deleteHeldIf(daemon.client(), InstanceName.of("orphan"),
                instance -> "2-200".equals(instance.path("config").path(Metadata.MCP_SESSION).asText())).isPresent());

        var requests = daemon.requests().stream().filter(r -> !r.startsWith("GET /1.0/operations/")).toList();
        assertEquals(List.of("PATCH /1.0/instances/orphan", "GET /1.0/instances/orphan", "PATCH /1.0/instances/orphan"),
                requests, "mark, then read, then take the mark back");
        var config = daemon.instance("orphan").path("config");
        assertTrue(config.path(Metadata.PENDING_OP).asText("").isEmpty(), config.toString());
        assertEquals("3-300", config.path(Metadata.MCP_SESSION).asText());
    }

    @Test
    void aMarkThatCannotBeWrittenDeletesNothing() {
        var daemon = new FakeIncusDaemon();
        assertThrows(IncusException.class, () -> InstanceDestroyer.deleteHeldIf(daemon.client(), InstanceName.of("gone"), config -> true));
    }

    @Test
    void aFailedReadUnderTheMarkTakesTheMarkBack() {
        var daemon = new FakeIncusDaemon().container("orphan", Map.of(Metadata.MCP_SESSION, "2-200"))
                .failInstanceReads(500);
        assertThrows(IncusException.class, () -> InstanceDestroyer.deleteHeldIf(daemon.client(), InstanceName.of("orphan"), config -> true));
        daemon.failInstanceReads(0);
        // Left behind, the mark would leave the orphan busy for good: never reaped, never adopted.
        assertTrue(daemon.instance("orphan").path("config").path(Metadata.PENDING_OP).asText("").isEmpty());
    }

    @Test
    void deleteHeldIfReusesTheMetadataReadUnderTheMark() {
        var daemon = new FakeIncusDaemon().container("orphan", Map.of(Metadata.MCP_SESSION, "2-200"));
        daemon.clearRequests();

        assertTrue(InstanceDestroyer.deleteHeldIf(daemon.client(), InstanceName.of("orphan"), instance -> true).isPresent());

        long instanceGets = daemon.requests().stream().filter("GET /1.0/instances/orphan"::equals).count();
        assertEquals(1, instanceGets, () -> "should read the instance once under the mark:\n  "
                + String.join("\n  ", daemon.requests()));
    }

    @Test
    void deleteBatchListsStoragePoolsOnceAcrossDeletes() {
        var daemon = new FakeIncusDaemon()
                .container("a", Map.of())
                .container("b", Map.of())
                .container("c", Map.of());
        var incus = daemon.client();
        daemon.clearRequests();

        try (var batch = incus.deleteBatch()) {
            for (var name : List.of("a", "b", "c")) {
                InstanceDestroyer.deleteHeld(incus, InstanceName.of(name));
            }
        }

        long poolGets = daemon.requests().stream().filter("GET /1.0/storage-pools?recursion=1"::equals).count();
        assertEquals(1, poolGets, () -> "a delete batch should list storage pools once:\n  "
                + String.join("\n  ", daemon.requests()));
    }
}
