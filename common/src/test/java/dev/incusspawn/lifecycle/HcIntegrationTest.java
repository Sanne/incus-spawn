package dev.incusspawn.lifecycle;

import dev.incusspawn.config.BuildSource;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tool.ToolDef;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The hc half of the herdr tool (#1720): an instance whose template installs herdr is added
 * to the host's {@code hc} once, on its first start, at its own name, and only the machine isx added
 * is removed when it is destroyed. Later starts, stops, and destroys of anything else run nothing.
 * The answers are hc 0.1.23's {@code --json} output.
 */
class HcIntegrationTest {

    private static final String ID = "ae376ca7bf702d2ab8ae75ad49cd411b";
    private static final String USERS = "0123456789abcdef0123456789abcdef";
    private static final String ADD = "hc machine add ws --name ws --install --json";

    @TempDir
    Path records;

    private static String machine(String id, String name, String target) {
        return "{\"host\":\"" + target + "\",\"id\":\"" + id + "\",\"name\":\"" + name + "\",\"session\":\"default\","
                + "\"state\":\"connected\",\"target\":\"" + target + "\",\"temporary\":false,\"version\":\"0.1.23\",\"via\":false}";
    }

    private static HostCommands.Result listing(String... machines) {
        return new HostCommands.Result(0, "{\"machines\":[" + String.join(",", machines) + "]}");
    }

    private static HostCommands.Result error(int exit, String kind, String message) {
        return new HostCommands.Result(exit, "{\"error\":{\"hint\":\"a hint\",\"kind\":\"" + kind + "\",\"message\":\"" + message + "\"}}");
    }

    /** A host with or without hc, answering each command from a script and recording it. */
    static final class FakeHost implements HostCommands {
        final boolean hasHc;
        final List<String> ran = new ArrayList<>();
        final Map<String, Result> answers = new HashMap<>();
        /** Answers given once each, in order, before {@link #answers}. */
        final Map<String, java.util.ArrayDeque<Result>> once = new HashMap<>();
        /** Run after a remove succeeded, before isx deletes its record. */
        Runnable afterRemove = () -> {};
        /** Whether isx has recorded nothing of the instance yet: hc then lists {@link #usersOwn} alone. */
        java.util.function.BooleanSupplier beforeFirstAdd = () -> false;
        String[] usersOwn = {};
        /** Run once hc saved the machine, before isx gets its answer. */
        Runnable duringAdd = () -> {};

        FakeHost(boolean hasHc) {
            this.hasHc = hasHc;
            answers.put("hc machine add", new Result(0, machine(ID, "ws", "ws")));
            answers.put("hc machine ls --json", listing(machine(ID, "ws", "ws")));
            answers.put("hc machine rm", new Result(0, "{\"removed\":\"ws\"}"));
        }

        @Override
        public boolean onPath(String command) {
            return hasHc && command.equals("hc");
        }

        @Override
        public Result run(Duration timeout, List<String> command, java.nio.file.Path directory) {
            var line = String.join(" ", command);
            ran.add(line);
            if (line.startsWith("hc machine rm")) afterRemove.run();
            if (line.startsWith("hc machine add")) duringAdd.run();
            // Nothing is listed before the first add saved it, unless a record says isx added it earlier
            if (line.equals("hc machine ls --json") && beforeFirstAdd.getAsBoolean()) return listing(usersOwn);
            var next = once.entrySet().stream().filter(e -> line.startsWith(e.getKey()) && !e.getValue().isEmpty())
                    .map(e -> e.getValue().poll()).findFirst();
            if (next.isPresent()) return next.get();
            return answers.entrySet().stream().filter(e -> line.startsWith(e.getKey())).map(Map.Entry::getValue)
                    .findFirst().orElse(new Result(127, "not scripted: " + line));
        }
    }

    /** Whether a destroy without hc left a machine to remove. */
    private boolean orphans() {
        var left = records.resolve(".orphaned").toFile().list();
        return left != null && left.length > 0;
    }

    private HcIntegration herdr(FakeHost host) {
        host.beforeFirstAdd = () -> !Files.exists(records.resolve("ws")) && !Files.exists(records.resolve("ws-2")) && !orphans();
        return new HcIntegration(host, () -> records, (name, ip) -> true);
    }

    private static String buildWith(String tool, boolean projectLocal) {
        var tools = new java.util.LinkedHashMap<String, ToolDef>();
        var def = new ToolDef();
        def.setName(tool);
        tools.put(tool, def);
        var source = new BuildSource(Map.of(), tools, null, null);
        if (projectLocal) source.setProjectRoots(Map.of("tpl-herdr", "/home/u/project"));
        return source.toJson();
    }

    private static FakeIncusDaemon daemon(String name, Map<String, String> config) {
        return new FakeIncusDaemon().instance(name, "container", "Running", config);
    }

    private static RecordingOutput started(HcIntegration herdr, FakeIncusDaemon daemon, String name) {
        return RecordingOutput.during(() ->
                herdr.started(daemon.client(), InstanceName.of(name), daemon.client().instanceMetadataOrThrow(name), BuildOutput.bound()));
    }

    private static List<String> steps(RecordingOutput recorded) {
        return recorded.events(RecordingOutput.Kind.STEP).stream().map(RecordingOutput.Event::msg).toList();
    }

    private String recorded(String name) throws Exception {
        return Files.readString(records.resolve(name)).strip();
    }

    @Test
    void theFirstStartAddsTheInstanceAtItsOwnNameAndRecordsItsMachineSoLaterStartsRunNothing() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("herdr", false)));
        var host = new FakeHost(true);
        var herdr = herdr(host);

        var first = started(herdr, daemon, "ws");
        assertEquals(List.of("hc machine ls --json", ADD), host.ran, "the instance's own Host block, never the start alias");
        assertEquals(ID, recorded("ws"));
        assertEquals(List.of("Added ws to hc."), steps(first));
        assertTrue(herdr.done("ws"));
        assertFalse(herdr.done("ws-2"), "a copy, another name, adds itself");

        host.ran.clear();
        RecordingOutput.during(() -> HostIntegration.startedAll(daemon.client(), InstanceName.of("ws"),
                daemon.client().instanceMetadataOrThrow("ws"), BuildOutput.bound()));
        assertEquals(List.of(), host.ran, "a recorded instance runs nothing");
        assertEquals(List.of("GET /1.0/instances/ws"), daemon.requests().subList(daemon.requests().size() - 1,
                daemon.requests().size()), "and writes nothing to Incus");
    }

    /** hc's answer on stdout may follow what it printed on stderr: the JSON line is read, whatever precedes it. */
    @Test
    void theAddsAnswerIsReadPastWhatHcPrintedBeforeIt() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("herdr", false)));
        var host = new FakeHost(true);
        host.answers.put("hc machine add", new HostCommands.Result(0,
                "copying hc to ws\n" + machine(ID, "ws", "ws") + "\n"));
        started(herdr(host), daemon, "ws");
        assertEquals(ID, recorded("ws"));
    }

    @Test
    void nothingRunsWithoutHcOnTheHost() {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("herdr", false)));
        var host = new FakeHost(false);
        var recorded = started(herdr(host), daemon, "ws");
        assertEquals(List.of(), host.ran);
        assertEquals(List.of(), recorded.events());
        assertFalse(Files.exists(records.resolve("ws")));
    }

    /** A project-local tool may be called herdr too: a host command is never run for one, and it is said once. */
    @Test
    void aProjectLocalOrUntrustedBuildIsNeverAddedAndSaidOnce() {
        var cases = List.of(Map.of(Metadata.BUILD_SOURCE, buildWith("herdr", true)),
                Map.of(Metadata.BUILD_SOURCE, buildWith("herdr", false), Metadata.UNTRUSTED_LINEAGE, "failed-build"));
        for (var i = 0; i < cases.size(); i++) {
            var name = "ws" + i;
            var daemon = daemon(name, cases.get(i));
            var host = new FakeHost(true);
            var herdr = herdr(host);
            var recorded = started(herdr, daemon, name);
            assertEquals(List.of(), host.ran, cases.get(i).toString());
            assertEquals(List.of("Not adding " + name + " to hc: its template is project-local or untrusted."), steps(recorded));
            assertTrue(herdr.done(name), "not said again on the next start");
        }
    }

    /**
     * Until ssh &lt;name&gt; reaches the instance through isx's SSH config, hc is not asked: it would
     * resolve the name as any host, a real machine of that name included, and run its core there.
     * Nothing is recorded, so a later start adds it (review of #1823).
     */
    @Test
    void anInstanceSshDoesNotReachThroughIsxIsNotAddedYet() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("herdr", false), Metadata.STATIC_IP, "10.166.11.20"));
        var host = new FakeHost(true);
        var asked = new ArrayList<String>();
        var notYet = new HcIntegration(host, () -> records, (name, ip) -> { asked.add(name + "@" + ip); return false; });

        var recorded = started(notYet, daemon, "ws");

        assertEquals(List.of(), host.ran, "hc is never asked");
        assertEquals(List.of("ws@10.166.11.20"), asked);
        assertFalse(Files.exists(records.resolve("ws")), "nothing recorded, so a later start retries");
        assertEquals(List.of("Not adding ws to hc yet: ssh ws does not reach it through isx's SSH config."), steps(recorded));

        started(herdr(host), daemon, "ws");
        assertEquals(List.of("hc machine ls --json", ADD), host.ran, "added once ssh reaches it");
    }

    @Test
    void anErrorBeforeHcRunsIsAWarningNeverAFailedStart() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("herdr", false)));
        var host = new FakeHost(true);
        var unreadable = new HcIntegration(host, () -> records, (name, ip) -> {
            throw new IllegalStateException("cannot read isx's SSH config");
        });

        var recorded = started(unreadable, daemon, "ws");

        assertEquals(List.of(), host.ran, "hc is never asked");
        assertFalse(Files.exists(records.resolve("ws")), "nothing recorded, so a later start tries again");
        assertEquals(1, recorded.events(RecordingOutput.Kind.WARN).size(), "one warning, not a thrown error");
    }

    /** hc's error message is scrubbed like any program's output: it can quote a URL with its password (#3163). */
    @Test
    void hcsErrorMessageShowsNoPassword() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("herdr", false)));
        var host = new FakeHost(true);
        host.answers.put("hc machine add", error(1, "unreachable", "cannot reach https://me:hunter2secret@ws/ now"));
        var said = steps(started(herdr(host), daemon, "ws")).toString();
        assertTrue(said.contains("cannot reach https://"), said);
        assertFalse(said.contains("hunter2secret"), said);
    }

    /**
     * A failed add (a timeout, a refused connection) is tried once more, on the next start; a second
     * failure is one warning with the command, recorded as not added, and never tried again (Sanne's
     * decision on #1823). The reason is hc's own error message.
     */
    @Test
    void aFailedAddIsRetriedOnceThenWarnedAndRecordedAsNotAdded() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("herdr", false)));
        var host = new FakeHost(true);
        host.answers.put("hc machine add", error(1, "unreachable", "cannot reach ws: the connection closed"));
        var herdr = herdr(host);

        var first = started(herdr, daemon, "ws");
        assertEquals(List.of(), first.events(RecordingOutput.Kind.WARN), "no warning yet");
        assertEquals(List.of("Could not add ws to hc yet (cannot reach ws: the connection closed); isx tries again on its next start."),
                steps(first));
        assertEquals(HcIntegration.RETRY, recorded("ws"));
        assertFalse(herdr.done("ws"));

        var second = started(herdr, daemon, "ws");
        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.WARN,
                "Could not add ws to hc: cannot reach ws: the connection closed", "Add it yourself: hc machine add ws --name ws")),
                second.events(RecordingOutput.Kind.WARN));
        assertEquals(HcIntegration.NOT_ADDED, recorded("ws"));
        assertTrue(herdr.done("ws"));

        started(herdr, daemon, "ws");
        assertEquals(2, host.ran.stream().filter(l -> l.startsWith("hc machine add")).count(), "no third try");
    }

    @Test
    void anAddKilledForItsTimeSaysSo() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("herdr", false)));
        var host = new FakeHost(true);
        host.answers.put("hc machine add", new HostCommands.Result(-1, ""));
        var first = started(herdr(host), daemon, "ws");
        assertEquals(List.of("Could not add ws to hc yet (hc did not answer in time); isx tries again on its next start."), steps(first));
    }

    /** isx exiting in the middle of a host command: nothing after it runs. */
    static final class Killed extends Error {
    }

    /** The start that ends isx while hc adds the machine: hc saves it, and isx records nothing after. */
    private void startCutOffDuringTheAdd(FakeHost host, FakeIncusDaemon daemon) {
        host.duringAdd = () -> { throw new Killed(); };
        assertThrows(Killed.class, () -> started(herdr(host), daemon, "ws"));
        host.duringAdd = () -> {};
        host.answers.put("hc machine add", error(1, "name_taken", "a machine named ws exists"));
        host.ran.clear();
    }

    /** The next start takes the machine a cut-off add saved as isx's own, not the user's (#3458). */
    @Test
    void anAddCutOffByIsxExitingIsFoundByTheNextStart() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("herdr", false)));
        var host = new FakeHost(true);
        startCutOffDuringTheAdd(host, daemon);
        assertEquals(List.of("Added ws to hc."), steps(started(herdr(host), daemon, "ws")));
        assertEquals(ID, recorded("ws"));
    }

    /** The user's own machine at the instance's name is known before the add, so an exit cannot make it isx's. */
    @Test
    void theUsersOwnMachineIsFoundBeforeTheFirstAdd() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("herdr", false)));
        var host = new FakeHost(true);
        host.usersOwn = new String[] {machine(USERS, "ws", "ws")};
        assertEquals(List.of("Not adding ws to hc: it already has a machine of that name."), steps(started(herdr(host), daemon, "ws")));
        assertEquals(List.of("hc machine ls --json"), host.ran, "never added");
        assertEquals(HcIntegration.NOT_ADDED, recorded("ws"));
    }

    /** A destroy with no start in between removes the machine a cut-off add saved (#3458). */
    @Test
    void anAddCutOffByIsxExitingIsRemovedByADestroy() {
        var host = new FakeHost(true);
        startCutOffDuringTheAdd(host, daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("herdr", false))));
        assertTrue(herdr(host).destroyed(InstanceName.of("ws"), BuildOutput.bound()));
        assertEquals("hc machine rm ws --json", host.ran.getLast());
        assertFalse(Files.exists(records.resolve("ws")));
    }

    /** The retry that works records the machine, with no warning. */
    @Test
    void aRetryThatWorksRecordsTheMachine() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("herdr", false)));
        var host = new FakeHost(true);
        Files.writeString(records.resolve("ws"), HcIntegration.RETRY + "\n");
        var recorded = started(herdr(host), daemon, "ws");
        assertEquals(List.of(), recorded.events(RecordingOutput.Kind.WARN));
        assertEquals(ID, recorded("ws"));
    }

    /**
     * The user's own machine of the instance's name is never replaced or removed: isx adds none, and
     * says so once.
     */
    @Test
    void aMachineOfThatNameTheUserHasIsLeftAlone() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("herdr", false)));
        var host = new FakeHost(true);
        host.answers.put("hc machine add", error(1, "name_taken", "\\\"ws\\\" is already a machine here"));
        var herdr = herdr(host);
        var recorded = started(herdr, daemon, "ws");
        assertEquals(List.of("hc machine ls --json", ADD), host.ran, "not listed again: a first add cannot have saved it");
        assertEquals(List.of("Not adding ws to hc: it already has a machine of that name."), steps(recorded));
        assertEquals(HcIntegration.NOT_ADDED, recorded("ws"));
        assertTrue(herdr.done("ws"));
        assertFalse(herdr.registered("ws"));
    }

    /**
     * A first add that hc finished after isx gave up on it leaves the machine saved: the retry finds
     * the name taken by a machine at the instance's own target, and takes it as isx's.
     */
    @Test
    void aRetryThatFindsItsOwnEarlierMachineRecordsIt() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("herdr", false)));
        var host = new FakeHost(true);
        Files.writeString(records.resolve("ws"), HcIntegration.RETRY + "\n");
        host.answers.put("hc machine add", error(1, "name_taken", "taken"));
        var recorded = started(herdr(host), daemon, "ws");
        assertEquals(List.of(ADD, "hc machine ls --json"), host.ran);
        assertEquals(List.of("Added ws to hc."), steps(recorded));
        assertEquals(ID, recorded("ws"));
    }

    @Test
    void aRetryThatFindsTheNameTakenByAnotherTargetLeavesItAlone() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("herdr", false)));
        var host = new FakeHost(true);
        Files.writeString(records.resolve("ws"), HcIntegration.RETRY + "\n");
        host.answers.put("hc machine add", error(1, "name_taken", "taken"));
        host.answers.put("hc machine ls --json", listing(machine(USERS, "ws", "me@ws.example.com")));
        var recorded = started(herdr(host), daemon, "ws");
        assertEquals(List.of("Not adding ws to hc: it already has a machine of that name."), steps(recorded));
        assertEquals(HcIntegration.NOT_ADDED, recorded("ws"));
    }

    /**
     * The instance details say hc lists the instance only while isx's record holds the machine it
     * added: not before the first add, not for a retry or a decision not to add, not after a destroy.
     */
    @Test
    void registeredIsOnlyAnAddedMachineThatIsStillThere() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("herdr", false)));
        var host = new FakeHost(true);
        var herdr = herdr(host);
        assertFalse(herdr.registered("ws"), "nothing recorded");
        started(herdr, daemon, "ws");
        assertTrue(herdr.registered("ws"));
        assertFalse(herdr.registered("ws-2"), "a copy is not");

        Files.writeString(records.resolve("r"), HcIntegration.RETRY + "\n");
        Files.writeString(records.resolve("n"), HcIntegration.NOT_ADDED + "\n");
        assertFalse(herdr.registered("r"));
        assertFalse(herdr.registered("n"));

        RecordingOutput.during(() -> herdr.destroyed(InstanceName.of("ws"), BuildOutput.bound()));
        assertFalse(herdr.registered("ws"));
    }

    @Test
    void aDestroyRemovesOnlyTheMachineIsxAdded() throws Exception {
        var host = new FakeHost(true);
        Files.writeString(records.resolve("ws"), ID + "\n");
        var removed = new boolean[1];
        var recorded = RecordingOutput.during(() -> removed[0] = herdr(host).destroyed(InstanceName.of("ws"), BuildOutput.bound()));
        assertEquals(List.of("hc machine ls --json", "hc machine rm ws --json"), host.ran);
        assertEquals(List.of(), recorded.events(RecordingOutput.Kind.WARN));
        assertTrue(removed[0], "the destroy reports that it removed the machine, for isx destroy to say so");
        assertFalse(Files.exists(records.resolve("ws")));
    }

    /**
     * hc removes a machine by its name, which the user may have changed, and its id is the remote
     * core's, which a copy of the instance shares: isx's machine is the one with the recorded id at
     * the instance's target, under whatever name it has now.
     */
    @Test
    void aDestroyRemovesItsMachineByTheNameItHasNowAndNeverACopysOrTheUsers() throws Exception {
        var host = new FakeHost(true);
        host.answers.put("hc machine ls --json", listing(
                machine(ID, "ws-2", "ws-2"),
                machine(USERS, "ws-real", "ws"),
                machine(ID, "renamed", "ws")));
        Files.writeString(records.resolve("ws"), ID + "\n");
        RecordingOutput.during(() -> herdr(host).destroyed(InstanceName.of("ws"), BuildOutput.bound()));
        assertEquals(List.of("hc machine ls --json", "hc machine rm renamed --json"), host.ran);
    }

    /**
     * hc removed the machine, but isx's record of it could not be deleted: the destroy still says it
     * removed the machine, and warns only about the record.
     */
    @Test
    void aRecordLeftAfterHcRemovedTheMachineIsWarnedAboutAlone() throws Exception {
        var host = new FakeHost(true);
        Files.writeString(records.resolve("ws"), ID + "\n");
        // A non-empty directory where the record was, so deleting the record fails
        host.afterRemove = () -> {
            try {
                Files.delete(records.resolve("ws"));
                Files.createDirectories(records.resolve("ws").resolve("stuck"));
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };
        var removed = new boolean[1];
        var recorded = RecordingOutput.during(() -> removed[0] = herdr(host).destroyed(InstanceName.of("ws"), BuildOutput.bound()));
        assertTrue(removed[0], "hc no longer lists it, so the destroy says it removed it");
        var warnings = recorded.events(RecordingOutput.Kind.WARN);
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().msg().startsWith("Removed ws from hc, but could not delete isx's record of it"),
                warnings.getFirst().msg());
        assertFalse(warnings.getFirst().text().contains("hc machine rm"), "no advice to remove a machine that is gone");
    }

    @Test
    void aFailedRemoveIsWarnedWithTheCommandAndKeepsTheRecord() throws Exception {
        var host = new FakeHost(true);
        host.answers.put("hc machine rm", error(1, "internal", "the core is busy"));
        Files.writeString(records.resolve("ws"), ID + "\n");
        var recorded = RecordingOutput.during(() -> assertFalse(herdr(host).destroyed(InstanceName.of("ws"), BuildOutput.bound())));
        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.WARN,
                "Could not remove ws from hc: the core is busy", "Remove it yourself: hc machine rm ws")),
                recorded.events(RecordingOutput.Kind.WARN));
        assertTrue(Files.exists(records.resolve("ws")));
    }

    @Test
    void aDestroyOfAMachineTheUserRemovedAlreadySaysNothing() throws Exception {
        var host = new FakeHost(true);
        host.answers.put("hc machine ls --json", listing());
        Files.writeString(records.resolve("ws"), ID + "\n");
        var removed = new boolean[] {true};
        var recorded = RecordingOutput.during(() -> removed[0] = herdr(host).destroyed(InstanceName.of("ws"), BuildOutput.bound()));
        assertEquals(List.of("hc machine ls --json"), host.ran);
        assertEquals(List.of(), recorded.events(RecordingOutput.Kind.WARN));
        assertFalse(removed[0], "nothing was removed, so nothing is said");
        assertFalse(Files.exists(records.resolve("ws")));
    }

    /**
     * The user's own machine for a real host called dev survives destroying an isx instance called
     * dev, which isx never added: no record, no command.
     */
    @Test
    void aDestroyOfAnInstanceIsxNeverAddedRunsNothing() {
        var host = new FakeHost(true);
        host.answers.put("hc machine ls --json", listing(machine(USERS, "dev", "dev")));
        herdr(host).destroyed(InstanceName.of("dev"), BuildOutput.bound());
        assertEquals(List.of(), host.ran);
    }

    /** Without hc on the PATH, the machine cannot be removed: its id is kept, and the warning says how (review of #1823). */
    @Test
    void aDestroyWithoutHcKeepsTheMachineIdAndSaysHowToRemoveIt() throws Exception {
        var host = new FakeHost(false);
        Files.writeString(records.resolve("ws"), ID + "\n");
        var recorded = RecordingOutput.during(() -> herdr(host).destroyed(InstanceName.of("ws"), BuildOutput.bound()));
        assertEquals(List.of(), host.ran);
        assertTrue(Files.exists(records.resolve(".orphaned").resolve(ID + ".ws")), "kept, by its machine id and name");
        assertFalse(herdr(host).done("ws"), "not under the name: a new ws is added (review of #1823)");
        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.WARN,
                "Could not remove ws from hc: hc is not on the PATH.", "Remove it yourself: hc machine rm ws")),
                recorded.events(RecordingOutput.Kind.WARN));
    }

    /** A record of no machine, or of an add that saved none, is only forgotten; the user's own machine stays. */
    @Test
    void aRecordWithoutAMachineIsOnlyForgotten() throws Exception {
        var host = new FakeHost(true);
        host.answers.put("hc machine ls --json", listing(machine(USERS, "ws2", "real-host")));
        Files.writeString(records.resolve("ws"), HcIntegration.NOT_ADDED + "\n");
        Files.writeString(records.resolve("ws2"), HcIntegration.RETRY + "\n");
        herdr(host).destroyed(InstanceName.of("ws"), BuildOutput.bound());
        herdr(host).destroyed(InstanceName.of("ws2"), BuildOutput.bound());
        assertEquals(List.of("hc machine ls --json"), host.ran, "asked only for the add that may have saved one");
        assertFalse(Files.exists(records.resolve("ws")));
        assertFalse(Files.exists(records.resolve("ws2")));
    }

    private static final String COPY_ADD = "hc machine add ws-2 --name ws-2 --install --json";
    private static final String READ_CORE = "ssh -o BatchMode=yes ws-2 cat";
    private static final String RESET_CORE = "ssh -o BatchMode=yes ws-2 f=";

    private static HostCommands.Result coreJson(String id) {
        return new HostCommands.Result(0, "{\n  \"id\": \"" + id + "\",\n  \"name\": \"ws\",\n  \"machine_id\": \"m\"\n}\n");
    }

    private static HostCommands.Result alreadyAdded() {
        return new HostCommands.Result(1, "{\"error\":{\"hint\":\"on the copy, stop hc and delete its core.json in hc's state folder, then add it again\","
                + "\"kind\":\"already_added\",\"message\":\"ws-2 answers as ws's core: it looks like a copy of ws\"}}");
    }

    /**
     * isx branch --from copies the instance's home, hc's core id included, so hc refuses the copy as
     * already added. When that id is the one isx recorded for the instance it was copied from, the
     * copy's core gets a new id, as hc's hint says, and the copy is added as a machine of its own.
     */
    @Test
    void aCopyOfAnInstanceIsxAddedGetsItsOwnCoreIdAndIsAdded() throws Exception {
        Files.writeString(records.resolve("ws"), ID + "\n");
        var daemon = daemon("ws-2", Map.of(Metadata.BUILD_SOURCE, buildWith("herdr", false)));
        var host = new FakeHost(true);
        var own = "fedcba9876543210fedcba9876543210";
        host.once.put("hc machine add", new java.util.ArrayDeque<>(List.of(alreadyAdded())));
        host.answers.put("hc machine add", new HostCommands.Result(0, machine(own, "ws-2", "ws-2")));
        host.answers.put(READ_CORE, coreJson(ID));
        host.answers.put(RESET_CORE, new HostCommands.Result(0, ""));

        var recorded = started(herdr(host), daemon, "ws-2");

        assertEquals(List.of("hc machine ls --json", COPY_ADD, READ_CORE, "hc machine ls --json", RESET_CORE, COPY_ADD),
                host.ran.stream().map(l -> l.startsWith(READ_CORE) ? READ_CORE : l.startsWith(RESET_CORE) ? RESET_CORE : l).toList());
        var reset = host.ran.get(4);
        assertTrue(reset.contains("\"" + ID + "\"' \"$f\" || exit 3"), "only while the copy's core still holds that id: " + reset);
        assertTrue(reset.contains("hc server stop"), reset);
        assertEquals(List.of("Giving ws-2 its own id in hc: it is a copy of ws.", "Added ws-2 to hc."), steps(recorded));
        assertEquals(own, recorded("ws-2"));
        assertEquals(ID, recorded("ws"), "the instance copied from keeps its machine");
    }

    /**
     * A core id that isx did not record for another instance is a machine the user added: isx does
     * not touch the copy's core, and the warning passes on hc's hint.
     */
    @Test
    void aCopyOfAMachineIsxDidNotAddIsLeftAloneWithHcsHint() throws Exception {
        var daemon = daemon("ws-2", Map.of(Metadata.BUILD_SOURCE, buildWith("herdr", false)));
        var host = new FakeHost(true);
        host.answers.put("hc machine add", alreadyAdded());
        host.answers.put("hc machine ls --json", listing(machine(USERS, "mine", "me@ws.example.com")));
        host.answers.put(READ_CORE, coreJson(USERS));
        var herdr = herdr(host);

        started(herdr, daemon, "ws-2");
        var second = started(herdr, daemon, "ws-2");

        assertTrue(host.ran.stream().noneMatch(l -> l.startsWith(RESET_CORE)), host.ran.toString());
        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.WARN,
                "Could not add ws-2 to hc: ws-2 answers as ws's core: it looks like a copy of ws",
                "hc says: on the copy, stop hc and delete its core.json in hc's state folder, then add it again: "
                        + "hc machine add ws-2 --name ws-2")),
                second.events(RecordingOutput.Kind.WARN));
        assertEquals(HcIntegration.NOT_ADDED, recorded("ws-2"));
    }

    /** Copies share the machine id, so two destroyed without hc keep two records, and both are removed later. */
    @Test
    void copiesDestroyedWithoutHcAreEachRemovedLater() throws Exception {
        Files.writeString(records.resolve("ws"), ID + "\n");
        Files.writeString(records.resolve("ws-2"), ID + "\n");
        RecordingOutput.during(() -> herdr(new FakeHost(false)).destroyed(InstanceName.of("ws"), BuildOutput.bound()));
        RecordingOutput.during(() -> herdr(new FakeHost(false)).destroyed(InstanceName.of("ws-2"), BuildOutput.bound()));

        var host = new FakeHost(true);
        host.answers.put("hc machine ls --json", listing(machine(ID, "ws", "ws"), machine(ID, "ws-2", "ws-2")));
        // Any later destroy with hc removes them; its own record holds no machine
        Files.writeString(records.resolve("other"), HcIntegration.NOT_ADDED + "\n");
        RecordingOutput.during(() -> herdr(host).destroyed(InstanceName.of("other"), BuildOutput.bound()));

        assertEquals(java.util.Set.of("hc machine rm ws --json", "hc machine rm ws-2 --json"),
                java.util.Set.copyOf(host.ran.stream().filter(l -> l.startsWith("hc machine rm")).toList()));
        try (var left = Files.list(records.resolve(".orphaned"))) {
            assertEquals(List.of(), left.toList());
        }
    }

    /** A later line that only looks like JSON does not hide hc's answer on an earlier one. */
    @Test
    void hcsAnswerIsReadPastALaterLineThatIsNotJson() {
        var answer = HcIntegration.lastJson(machine(ID, "ws", "ws") + "\n{ not json\n");
        assertEquals(ID, answer.pathText("id", ""));
    }

    @Test
    void onlyAnInstanceWhoseBuildInstallsHerdrIsConsidered() {
        assertTrue(BuildSource.installs(buildWith("herdr", false), "herdr"));
        assertFalse(BuildSource.installs(buildWith("zmx", false), "herdr"));
        assertFalse(BuildSource.installs("", "herdr"));
    }

    /**
     * A new instance of a destroyed one's name is added to hc, and once hc is back on the PATH the
     * machine the destroy could not remove is removed and forgotten (review of #1823).
     */
    @Test
    void aMachineLeftByADestroyWithoutHcIsRemovedLaterAndANewInstanceOfTheNameIsAdded() throws Exception {
        Files.writeString(records.resolve("ws"), ID + "\n");
        RecordingOutput.during(() -> herdr(new FakeHost(false)).destroyed(InstanceName.of("ws"), BuildOutput.bound()));

        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("herdr", false)));
        var host = new FakeHost(true);
        var next = "fedcba9876543210fedcba9876543210";
        host.answers.put("hc machine add", new HostCommands.Result(0, machine(next, "ws", "ws")));
        started(herdr(host), daemon, "ws");

        assertEquals(List.of("hc machine ls --json", "hc machine rm ws --json", "hc machine ls --json", ADD), host.ran);
        assertFalse(Files.exists(records.resolve(".orphaned").resolve(ID + ".ws")), "forgotten once removed");
        assertEquals(next, recorded("ws"), "the new ws has its own machine");
    }

    /**
     * herdr's terminal app and its core keep separate machines with their own ids: a host with both
     * gets the instance in both, each recorded apart, and the details name each program.
     */
    @Test
    @org.junit.jupiter.api.extension.ExtendWith(TempHome.class)
    void hcAndTheHerdrAppAreRecordedApartAndNamedApart() {
        assertNotEquals(dev.incusspawn.Environment.herdrMachinesDir(), dev.incusspawn.Environment.hcMachinesDir());
        var herdrs = HostIntegration.BUILT_IN.stream().filter(i -> "herdr".equals(i.tool()))
                .map(HostIntegration::registeredAs).toList();
        assertEquals(List.of("herdr", "hc"), herdrs);
        var rex = HostIntegration.BUILT_IN.stream().filter(i -> "rex".equals(i.tool())).findFirst().orElseThrow();
        assertEquals("rex", rex.registeredAs(), "every other tool is named as it is in templates");
    }

    @Test
    void lifecycleHooksNeverThrowOnHostErrorsOrUnsafeNames() throws Exception {
        var throwingHost = new HostCommands() {
            @Override
            public boolean onPath(String command) { return true; }

            @Override
            public Result run(java.time.Duration timeout, List<String> command, Path workDir) {
                throw new IllegalStateException("host exec failed");
            }
        };
        var herdr = new HcIntegration(throwingHost, () -> records, (name, ip) -> true);
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("herdr", false)));

        // An invalid name must not throw from done() or registered(); destroyed() takes a checked name alone.
        assertFalse(herdr.done("../escape"));
        assertFalse(herdr.registered("../escape"));
        var unsafe = started(herdr, daemon, "ws");
        assertEquals(1, unsafe.events(RecordingOutput.Kind.WARN).size(), "a failing hc is one warning");

        Files.writeString(records.resolve("ws"), ID + "\n");
        var destroyed = RecordingOutput.during(() -> assertFalse(herdr.destroyed(InstanceName.of("ws"), BuildOutput.bound())));
        assertEquals(1, destroyed.events(RecordingOutput.Kind.WARN).size());
    }
}
