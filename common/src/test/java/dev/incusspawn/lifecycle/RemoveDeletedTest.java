package dev.incusspawn.lifecycle;

import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** What isx added to a host tool for an instance Incus no longer has is removed, whichever tool it is. */
class RemoveDeletedTest {

    private static final String ID = "ae376ca7bf702d2ab8ae75ad49cd411b";

    @TempDir
    Path dir;

    private final HerdrIntegrationTest.FakeHost host = new HerdrIntegrationTest.FakeHost(true);

    private List<HostIntegration> integrations() {
        return List.of(new HerdrIntegration(host, () -> dir.resolve("herdr")),
                new HcIntegration(host, () -> dir.resolve("hc")), new RexIntegration(host, () -> dir.resolve("rex")));
    }

    private void record(String tool, String name, String content) throws Exception {
        Files.createDirectories(dir.resolve(tool));
        Files.writeString(dir.resolve(tool).resolve(name), content + "\n");
    }

    private RecordingOutput sweep(FakeIncusDaemon daemon, boolean removes) {
        return RecordingOutput.during(() ->
                assertEquals(removes, HostIntegration.removeDeleted(integrations(), daemon.client(), BuildOutput.bound())));
    }

    @Test
    void onlyEntriesOfDeletedInstancesAreRemoved() throws Exception {
        record("herdr", "gone", ID + "\ngone.start.isx");
        record("herdr", "kept", "0123456789abcdef0123456789abcdef\nkept.start.isx");
        record("herdr", ".lock", "");
        // Not added, in tools the host may not even have: the record alone would block a new instance of the name
        record("hc", "gone", "-");
        record("rex", "gone", "-");
        record("rex", "kept", "-");
        var daemon = new FakeIncusDaemon().container("kept", Map.of());
        daemon.clearRequests();

        var said = sweep(daemon, true);

        assertEquals(List.of("herdr machine remove " + ID),
                host.ran.stream().filter(l -> l.contains(" remove ") || l.contains(" rm ")).toList());
        assertEquals(List.of("Removed from herdr, since the instances no longer exist: gone"),
                said.events().stream().map(RecordingOutput.Event::msg).toList());
        for (var tool : List.of("herdr", "hc", "rex")) assertFalse(Files.exists(dir.resolve(tool).resolve("gone")), tool);
        assertTrue(Files.exists(dir.resolve("herdr/kept")));
        assertTrue(Files.exists(dir.resolve("rex/kept")));
        assertEquals(1, daemon.requests().stream().filter("GET /1.0/instances"::equals).count(), "one listing for every tool");
    }

    @Test
    void nothingIsAskedWithoutARecord() {
        var daemon = new FakeIncusDaemon();
        assertEquals(List.of(), sweep(daemon, false).events());
        assertEquals(List.of(), daemon.requests());
        assertEquals(List.of(), host.ran);
    }

    /** Incus failing to answer is never taken for an instance that is gone. */
    @Test
    void nothingIsRemovedWhenIncusCannotAnswer() throws Exception {
        record("herdr", "gone", ID + "\ngone.start.isx");
        var said = sweep(new FakeIncusDaemon().failInstanceReads(500), false);
        assertEquals(List.of(), host.ran);
        assertTrue(Files.exists(dir.resolve("herdr/gone")));
        assertEquals(1, said.events(RecordingOutput.Kind.WARN).size());
    }
}
