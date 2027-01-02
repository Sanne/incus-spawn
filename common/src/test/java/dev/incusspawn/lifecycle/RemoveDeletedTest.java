package dev.incusspawn.lifecycle;

import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Eventually;
import dev.incusspawn.util.HostLock;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.FutureTask;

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

    private RecordingOutput sweep(FakeIncusDaemon daemon, String... justDestroyed) {
        return RecordingOutput.during(() -> HostIntegration.removeDeletedFrom(integrations(), daemon.client(),
                List.of(justDestroyed), BuildOutput.bound()));
    }

    private List<String> removals() {
        return host.ran.stream().filter(l -> l.contains(" remove ") || l.contains(" rm ")).toList();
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

        var said = sweep(daemon);

        assertEquals(List.of("herdr machine remove " + ID),
                removals());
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
        assertEquals(List.of(), sweep(daemon).events());
        assertEquals(List.of(), daemon.requests());
        assertEquals(List.of(), host.ran);
    }

    /** Incus failing to answer is never taken for an instance that is gone. */
    @Test
    void nothingIsRemovedWhenIncusCannotAnswer() throws Exception {
        record("herdr", "gone", ID + "\ngone.start.isx");
        record("hc", "gone", "-");
        record("rex", "gone", "-");
        var said = sweep(new FakeIncusDaemon().failInstanceReads(500));
        assertEquals(List.of(), host.ran);
        assertTrue(Files.exists(dir.resolve("herdr/gone")));
        assertEquals(1, said.events(RecordingOutput.Kind.WARN).size(), "said once, not for each tool");
    }

    /** The destroy itself has just warned, and waited for a tool that hangs. */
    @Test
    void aToolThatJustRefusedARemovalIsNotAskedAgain() throws Exception {
        record("herdr", "ws", ID + "\nws.start.isx");
        record("herdr", "older", "0123456789abcdef0123456789abcdef\nolder.start.isx");
        assertEquals(List.of(), sweep(new FakeIncusDaemon(), "ws").events());
        assertEquals(List.of(), host.ran);
    }

    /** An entry herdr keeps refusing to remove would else keep every later one there for good. */
    @Test
    void theSweepGoesOnPastARefusedEntry() throws Exception {
        var refused = "0123456789abcdef0123456789abcdef";
        record("herdr", "a", refused + "\na.start.isx");
        record("herdr", "b", ID + "\nb.start.isx");
        host.answers.put("herdr machine list --json", new HostCommands.Result(0,
                "[{\"id\":\"" + refused + "\"},{\"id\":\"" + ID + "\"}]"));
        host.answers.remove("herdr machine remove");
        host.answers.put("herdr machine remove " + refused, new HostCommands.Result(1, "error: no"));
        host.answers.put("herdr machine remove " + ID, new HostCommands.Result(0, "Removed"));
        assertEquals(1, sweep(new FakeIncusDaemon()).events(RecordingOutput.Kind.WARN).size());
        assertEquals(List.of("herdr machine remove " + refused, "herdr machine remove " + ID), removals());
        assertTrue(Files.exists(dir.resolve("herdr/a")), "tried again by the next destroy");
        assertFalse(Files.exists(dir.resolve("herdr/b")));
    }

    @Test
    void aToolThatDoesNotAnswerEndsItsSweep() throws Exception {
        record("herdr", "a", ID + "\na.start.isx");
        record("herdr", "b", ID + "\nb.start.isx");
        host.answers.put("herdr machine remove", new HostCommands.Result(-1, "timed out after 10 seconds"));
        assertEquals(1, sweep(new FakeIncusDaemon()).events(RecordingOutput.Kind.WARN).size());
        assertEquals(1, removals().size());
    }

    /** Asking about earlier orphans is the only command a record with no machine needs, and it hangs as well. */
    @Test
    void aToolThatHangsOverItsOrphansEndsItsSweep() throws Exception {
        Files.createDirectories(dir.resolve("herdr/.orphaned"));
        Files.writeString(dir.resolve("herdr/.orphaned").resolve(ID), "old\n");
        record("herdr", "a", "-");
        record("herdr", "b", "-");
        host.answers.put("herdr machine list --json", new HostCommands.Result(-1, "timed out after 10 seconds"));
        assertEquals(1, sweep(new FakeIncusDaemon()).events(RecordingOutput.Kind.WARN).size());
        assertEquals(List.of("herdr machine list --json"), host.ran);
    }

    /** Its record is moved aside or deleted all the same, so what is left on disk does not show that Rex hangs. */
    @Test
    void aRexThatDoesNotAnswerIsAskedOnce() throws Exception {
        record("rex", "a", "-");
        record("rex", "b", "host:01a218e9-f7cd-7ec7-b9e3-5dd08f648101");
        record("rex", "c", "host:01a218e9-f7cd-7ec7-b9e3-5dd08f648102");
        for (var left : List.of(3, 2, 1)) {
            assertEquals(left, IntegrationRecord.names(dir.resolve("rex")).size());
            var ran = new ArrayList<String>();
            var hangs = new HostCommands() {
                @Override
                public boolean onPath(String command) {
                    return command.equals("rex");
                }

                @Override
                public Result run(Duration timeout, List<String> command, Path directory) {
                    ran.add(String.join(" ", command));
                    return new Result(-1, "timed out after 10 seconds");
                }
            };
            RecordingOutput.during(() -> HostIntegration.removeDeletedFrom(
                    List.of(new RexIntegration(hangs, () -> dir.resolve("rex"))), new FakeIncusDaemon().client(),
                    List.of(), BuildOutput.bound()));
            assertEquals(List.of("rex version"), ran);
        }
    }

    /** A start that is adding an instance may be adding one of the same name. */
    @Test
    void aToolThatIsAddingAnInstanceIsLeftToTheNextDestroy() throws Exception {
        record("herdr", "gone", ID + "\ngone.start.isx");
        try (var adding = HostLock.acquire(dir.resolve("herdr/.lock"), "adding", waiting -> { })) {
            var sweep = new FutureTask<>(() -> sweep(new FakeIncusDaemon()).events());
            Thread.ofVirtual().start(sweep);
            assertEquals(List.of(), sweep.get());
        }
        assertTrue(Files.exists(dir.resolve("herdr/gone")));
        sweep(new FakeIncusDaemon());
        assertFalse(Files.exists(dir.resolve("herdr/gone")));
    }

    @Test
    void anInstanceWithNoRecordDoesNotWaitForAnothersRemoval() throws Exception {
        record("herdr", "other", ID + "\nother.start.isx");
        var said = new RecordingOutput();
        try (var removing = HostLock.acquire(dir.resolve("herdr/.removing.lock"), "removing", waiting -> { })) {
            var destroy = new FutureTask<>(() -> integrations().getFirst().removal(InstanceName.of("ws"), said));
            Thread.ofVirtual().start(destroy);
            assertEquals(HostIntegration.Removal.NOTHING_TO_REMOVE, destroy.get());
        }
        assertEquals(List.of(), said.events());
    }

    /** A destroy and another's sweep that want the same entry ask the tool to remove it once. */
    @Test
    void twoRemovalsOfOneEntryAskTheToolOnce() throws Exception {
        record("herdr", "ws", ID + "\nws.start.isx");
        var herdr = integrations().getFirst();
        var said = new RecordingOutput();
        var second = new FutureTask<>(() -> herdr.destroyed(InstanceName.of("ws"), said));
        // The first has not deleted the record yet, so without the lock the second would find it and end here
        host.afterRemove = () -> {
            host.afterRemove = () -> { };
            Thread.ofVirtual().start(second);
            try {
                Eventually.await("the second removal to wait for the first",
                        () -> second.isDone() || !said.events().isEmpty());
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        };
        assertTrue(herdr.destroyed(InstanceName.of("ws"), new RecordingOutput()));
        assertFalse(second.get());
        assertEquals(1, removals().size());
    }
}
