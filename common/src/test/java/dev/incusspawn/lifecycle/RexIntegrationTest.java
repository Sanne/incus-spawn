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
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The host half of the rex tool (#2647): an instance whose template installs Rex is added to the
 * host's Rex hosts once, on its first start, at {@code ssh://<name>}, and only the host isx added is
 * removed when it is destroyed.
 */
class RexIntegrationTest {

    @TempDir
    Path records;
    @TempDir
    Path state;
    /** Where the proxy would publish what its bridge serves; nothing there unless a test writes it. */
    Path bridgeState;

    @org.junit.jupiter.api.BeforeEach
    void noBridge() {
        bridgeState = state.resolve("rex-bridge");
    }

    /** A host whose rex keeps a list of hosts, as {@code rex hosts} does, recording each command. */
    static final class FakeRex implements HostCommands {
        boolean onPath = true;
        HostCommands.Result failAdd;
        HostCommands.Result failList;
        /** An add that saves the host and still reports this, as one killed for its time after saving does. */
        HostCommands.Result savedThenFailed;
        final List<String> ran = new ArrayList<>();
        /** Run after a remove succeeded, before isx deletes its record. */
        Runnable afterRemove = () -> {};
        /** Label to {id, endpoint...}. */
        final Map<String, String[]> hosts = new LinkedHashMap<>();
        private int next = 1;
        HostCommands.Result failEdit;
        /** Thrown from the next edit, as a start killed while rex runs never returns from it. */
        Error killDuringEdit;
        /** Thrown from the next add once it saved the host. */
        Error killAfterAdd;

        String add(String label, String... endpoints) {
            var id = "host:01a218e9-f7cd-7ec7-b9e3-5dd08f6481%02x".formatted(next++);
            var entry = new String[endpoints.length + 1];
            entry[0] = id;
            System.arraycopy(endpoints, 0, entry, 1, endpoints.length);
            hosts.put(label, entry);
            return id;
        }

        /** The endpoints of the host labelled {@code label}. */
        List<String> endpointsOf(String label) {
            var entry = hosts.get(label);
            return entry == null ? null : List.of(entry).subList(1, entry.length);
        }

        @Override
        public boolean onPath(String command) {
            return onPath && command.equals("rex");
        }

        /** The files that are there and executable, as the Rex app's CLI is on a Mac. */
        final List<Path> executables = new ArrayList<>();

        @Override
        public boolean executable(Path file) {
            return executables.contains(file);
        }

        /** What {@code rex version} prints: Superlogical's Rex unless a test swaps in another. */
        HostCommands.Result version = new HostCommands.Result(0,
                "rex 0.1.0-preview.25\ncommit: b070aae645f5cbfac65d65d031a8b712b2ebca36\napi: revision 24 (supports 0 to 24)\n");
        /** What {@code version} prints for one program alone, by the name it is run under. */
        final Map<String, HostCommands.Result> versions = new LinkedHashMap<>();
        /** Run after each {@code rex version}. */
        Runnable afterVersion = () -> {};
        final List<Path> directories = new ArrayList<>();

        @Override
        public Result run(Duration timeout, List<String> command, Path directory) {
            directories.add(directory);
            var args = command.subList(1, command.size()).stream().filter(a -> !a.equals("--")).toList();
            if (args.size() >= 2 && args.subList(0, 2).equals(List.of("hosts", "edit"))) {
                ran.add(String.join(" ", command));
                if (killDuringEdit != null) {
                    var killed = killDuringEdit;
                    killDuringEdit = null;
                    throw killed;
                }
                if (failEdit != null) return failEdit;
                // rex hosts edit --endpoint E... -- LABEL: --endpoint replaces them all
                var endpoints = new ArrayList<String>();
                for (int i = 2; i < args.size() - 1; i += 2) {
                    if (!args.get(i).equals("--endpoint")) return new Result(2, "not scripted: " + command);
                    endpoints.add(args.get(i + 1));
                }
                var label = args.getLast();
                var entry = hosts.get(label);
                if (entry == null) return new Result(1, "Error: no host has that label: \"" + label + "\"");
                var edited = new String[endpoints.size() + 1];
                edited[0] = entry[0];
                for (int i = 0; i < endpoints.size(); i++) edited[i + 1] = endpoints.get(i);
                hosts.put(label, edited);
                return new Result(0, "Changed " + label + ".");
            }
            if (args.equals(List.of("version"))) {
                var answer = versions.getOrDefault(command.getFirst(), version);
                afterVersion.run();
                return answer;
            }
            ran.add(String.join(" ", command));
            if (args.equals(List.of("hosts", "list", "--json"))) {
                if (failList != null) return failList;
                var json = new StringBuilder("{\"home\":{\"this_machine\":true},\"hosts\":[");
                var first = true;
                for (var e : hosts.entrySet()) {
                    if (!first) json.append(',');
                    first = false;
                    var endpoints = String.join("\",\"", List.of(e.getValue()).subList(1, e.getValue().length));
                    json.append("{\"host\":{\"id\":\"").append(e.getValue()[0]).append("\",\"label\":\"").append(e.getKey())
                            .append("\",\"endpoints\":[\"").append(endpoints).append("\"]},\"from\":\"home\",\"held\":false}");
                }
                return new Result(0, json.append("],\"warnings\":[]}").toString());
            }
            if (args.size() >= 4 && args.subList(0, 2).equals(List.of("hosts", "add"))) {
                var endpoints = args.subList(3, args.size()).toArray(String[]::new);
                if (failAdd != null) return failAdd;
                if (savedThenFailed != null) {
                    var failed = savedThenFailed;
                    savedThenFailed = null;
                    add(args.get(2), endpoints);
                    return failed;
                }
                if (hosts.containsKey(args.get(2))) {
                    return new Result(1, "Error: a host named \"" + args.get(2) + "\" already exists (" + hosts.get(args.get(2))[1] + ").");
                }
                add(args.get(2), endpoints);
                if (killAfterAdd != null) {
                    var killed = killAfterAdd;
                    killAfterAdd = null;
                    throw killed;
                }
                return new Result(0, "Added " + args.get(2) + ".");
            }
            if (args.size() == 3 && args.subList(0, 2).equals(List.of("hosts", "remove"))) {
                if (hosts.remove(args.get(2)) == null) return new Result(1, "Error: no host has that label: \"" + args.get(2) + "\"");
                afterRemove.run();
                return new Result(0, "Removed " + args.get(2) + ".");
            }
            return new Result(127, "not scripted: " + command);
        }
    }

    private RexIntegration rex(FakeRex host) {
        return new RexIntegration(host, () -> records, (name, ip) -> true, () -> bridgeState);
    }

    private static String buildWith(String tool, boolean projectLocal) {
        var tools = new LinkedHashMap<String, ToolDef>();
        var def = new ToolDef();
        def.setName(tool);
        tools.put(tool, def);
        var source = new BuildSource(Map.of(), tools, null, null);
        if (projectLocal) source.setProjectRoots(Map.of("tpl-rex", "/home/u/project"));
        return source.toJson();
    }

    private static FakeIncusDaemon daemon(String name, Map<String, String> config) {
        return new FakeIncusDaemon().instance(name, "container", "Running", config);
    }

    private static RecordingOutput started(RexIntegration rex, FakeIncusDaemon daemon, String name) {
        return RecordingOutput.during(() ->
                rex.started(daemon.client(), InstanceName.of(name), daemon.client().instanceMetadataOrThrow(name), BuildOutput.bound()));
    }

    private static List<String> steps(RecordingOutput recorded) {
        return recorded.events(RecordingOutput.Kind.STEP).stream().map(RecordingOutput.Event::msg).toList();
    }

    private String recorded(String name) throws Exception {
        return Files.readString(records.resolve(name)).strip().lines().findFirst().orElse("");
    }

    @Test
    void theFirstStartAddsTheInstanceAtItsOwnHostBlockAndLaterStartsRunNothing() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = new FakeRex();
        var rex = rex(host);

        var first = started(rex, daemon, "ws");
        assertEquals(List.of("rex hosts list --json", "rex hosts add -- ws ssh://ws", "rex hosts list --json"), host.ran);
        assertEquals("ssh://ws", host.hosts.get("ws")[1], "never the start alias: Rex must not start a stopped instance");
        assertEquals(host.hosts.get("ws")[0], recorded("ws"));
        assertEquals(List.of("Added ws to Rex."), steps(first));
        assertFalse(first.events().toString().contains("Rex app"), "only a Mac has the app: " + first.events());
        assertTrue(rex.done("ws"));
        assertTrue(rex.registered("ws"));
        assertFalse(rex.done("ws-2"), "a copy, another name, adds itself");

        host.ran.clear();
        started(rex, daemon, "ws");
        assertEquals(List.of(), host.ran, "a recorded instance runs nothing");
    }

    /** An add Rex made is never later taken for the user's own host of that label. */
    @Test
    void aListFailingAfterTheAddIsNotTakenForTheUsersHostOnTheNextStart() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = new FakeRex();
        host.failList = new HostCommands.Result(1, "Error: home server busy");
        var rex = rex(host);

        var first = started(rex, daemon, "ws");
        assertEquals(RexIntegration.NOT_ADDED, recorded("ws"), "recorded, so the next start does not add it again");
        assertEquals(1, first.events(RecordingOutput.Kind.WARN).size());
        assertTrue(first.events(RecordingOutput.Kind.WARN).getFirst().msg().startsWith("Added ws to Rex"));

        host.ran.clear();
        started(rex, daemon, "ws");
        assertEquals(List.of(), host.ran);
    }

    @Test
    void nothingRunsWithoutRexOnTheHost() {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = new FakeRex();
        host.onPath = false;
        var recorded = started(rex(host), daemon, "ws");
        assertEquals(List.of(), host.ran);
        assertEquals(List.of(), recorded.events());
        assertFalse(Files.exists(records.resolve("ws")), "a later start with Rex adds it");
    }

    /** The Rex app's own installer puts no rex on the PATH: isx runs the one inside the app. */
    @Test
    void theRexAppsCliIsRunWhenNoRexIsOnThePath() {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = new FakeRex();
        host.onPath = false;
        var system = Path.of("/Applications").resolve(RexIntegration.APP_CLI);
        var users = Path.of("/Users/me/Applications").resolve(RexIntegration.APP_CLI);
        host.executables.add(users);
        var rex = new RexIntegration(host, () -> records, (name, ip) -> true, () -> bridgeState, () -> List.of(system, users), true);
        var recorded = started(rex, daemon, "ws");
        assertEquals(List.of("Added ws to Rex."), steps(recorded));
        // The app lists its own hosts, which no rex command fills
        assertTrue(recorded.events().toString().contains("To see it in the Rex app too, choose Add Remote Host there and enter ssh://ws"),
                recorded.events().toString());
        assertEquals(List.of(users + " hosts list --json", users + " hosts add -- ws ssh://ws", users + " hosts list --json"), host.ran);
        assertTrue(rex.registered("ws"));

        // A destroy from the same terminal finds it again and removes the host
        host.ran.clear();
        assertTrue(rex.destroyed(InstanceName.of("ws"), new RecordingOutput()));
        assertEquals(List.of(users + " hosts list --json", users + " hosts remove -- ws"), host.ran);
    }

    /** No PATH has the app's rex, so a suggested command names it by its path, quoted for its space. */
    @Test
    void aSuggestedCommandNamesTheAppsRexByItsPath() {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = new FakeRex();
        host.onPath = false;
        var app = Path.of("/Applications").resolve(RexIntegration.APP_CLI);
        host.executables.add(app);
        host.failAdd = new HostCommands.Result(1, "Error: connecting to home: timed out");
        var rex = new RexIntegration(host, () -> records, (name, ip) -> true, () -> bridgeState, () -> List.of(app), true);
        started(rex, daemon, "ws");
        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.WARN,
                "Could not add ws to Rex: Error: connecting to home: timed out",
                "Add it yourself: '" + app + "' hosts add -- ws ssh://ws")),
                started(rex, daemon, "ws").events(RecordingOutput.Kind.WARN));
    }

    private static final HostCommands.Result PERL_REX = new HostCommands.Result(1, "No Rexfile found.");
    private static final Path APP = Path.of("/Applications").resolve(RexIntegration.APP_CLI);

    /** A Mac with the Rex app, whose PATH has the Perl rex when {@code perlOnPath}. */
    private static FakeRex macWithTheApp(boolean perlOnPath) {
        var host = new FakeRex();
        host.onPath = perlOnPath;
        host.versions.put("rex", PERL_REX);
        host.executables.add(APP);
        return host;
    }

    private RexIntegration rexOnMac(FakeRex host) {
        return new RexIntegration(host, () -> records, (name, ip) -> true, () -> bridgeState, () -> List.of(APP), true);
    }

    private static final List<String> ADDED_BY_THE_APP =
            List.of(APP + " hosts list --json", APP + " hosts add -- ws ssh://ws", APP + " hosts list --json");

    /** The Perl rex on the PATH says nothing of the Rex app, whose rex adds and removes the instance. */
    @Test
    void anotherRexOnThePathIsPassedOverForTheApps() {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = macWithTheApp(true);
        var rex = rexOnMac(host);
        assertEquals(List.of("Added ws to Rex."), steps(started(rex, daemon, "ws")));
        assertEquals(ADDED_BY_THE_APP, host.ran);

        host.ran.clear();
        assertTrue(rex.destroyed(InstanceName.of("ws"), new RecordingOutput()));
        assertEquals(List.of(APP + " hosts list --json", APP + " hosts remove -- ws"), host.ran);
    }

    /** A rex on the PATH that did not answer may be the user's Rex: nothing is decided, and the app's is not asked instead. */
    @Test
    void aRexOnThePathThatDidNotAnswerIsNotPassedOver() {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = macWithTheApp(true);
        host.versions.put("rex", new HostCommands.Result(-1, "timed out"));
        started(rexOnMac(host), daemon, "ws");
        assertEquals(List.of(), host.ran);
        assertFalse(Files.exists(records.resolve("ws")), "the next start asks again");
    }

    /** The app's own rex that fails, as in the middle of an update, is not taken for another program. */
    @Test
    void theAppsRexThatFailsIsAskedAgainOnTheNextStart() {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = macWithTheApp(true);
        host.versions.put(APP.toString(), new HostCommands.Result(134, "dyld: Library not loaded"));
        var rex = rexOnMac(host);
        started(rex, daemon, "ws");
        assertEquals(List.of(), host.ran);
        assertFalse(Files.exists(records.resolve("ws")), "nothing is decided");

        host.versions.remove(APP.toString());
        assertEquals(List.of("Added ws to Rex."), steps(started(rex, daemon, "ws")));
        assertEquals(ADDED_BY_THE_APP, host.ran);
    }

    /** The app's server CLI that fails leaves the one inside the app to be used. */
    @Test
    void theAppsRexThatFailsIsPassedOverForTheAppsNext() {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = macWithTheApp(false);
        var server = Path.of("/Users/me").resolve(RexIntegration.SERVER_CLI);
        host.executables.add(server);
        host.versions.put(server.toString(), new HostCommands.Result(134, "dyld: Library not loaded"));
        started(new RexIntegration(host, () -> records, (name, ip) -> true, () -> bridgeState, () -> List.of(server, APP), true), daemon, "ws");
        assertEquals(ADDED_BY_THE_APP, host.ran);
    }

    /** In one long isx, such as the TUI: the app's answer does not vouch for a rex installed on the PATH since. */
    @Test
    void anotherRexAppearingOnThePathIsCheckedItself() {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = macWithTheApp(false);
        var rex = rexOnMac(host);
        started(rex, daemon, "ws");
        host.ran.clear();

        host.onPath = true;
        assertTrue(rex.destroyed(InstanceName.of("ws"), new RecordingOutput()));
        assertEquals(List.of(APP + " hosts list --json", APP + " hosts remove -- ws"), host.ran, "the PATH's was asked its version alone");
    }

    /** Within one start, the rex that was checked is the one every command runs, whatever the PATH gains meanwhile. */
    @Test
    void aRexInstalledDuringAStartIsNotRunUnchecked() {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = macWithTheApp(false);
        host.afterVersion = () -> host.onPath = true;
        started(rexOnMac(host), daemon, "ws");
        assertEquals(ADDED_BY_THE_APP, host.ran);
    }

    /** A rex on the PATH is the one the user chose: the app's is not looked for. */
    @Test
    void aRexOnThePathComesBeforeTheApps() {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = new FakeRex();
        var app = Path.of("/Applications").resolve(RexIntegration.APP_CLI);
        host.executables.add(app);
        started(new RexIntegration(host, () -> records, (name, ip) -> true, () -> bridgeState, () -> List.of(app), true), daemon, "ws");
        assertEquals(List.of("rex hosts list --json", "rex hosts add -- ws ssh://ws", "rex hosts list --json"), host.ran);
    }

    @Test
    void aProjectLocalOrUntrustedBuildIsNeverAdded() {
        var cases = List.of(Map.of(Metadata.BUILD_SOURCE, buildWith("rex", true)),
                Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false), Metadata.UNTRUSTED_LINEAGE, "failed-build"));
        for (var i = 0; i < cases.size(); i++) {
            var name = "ws" + i;
            var host = new FakeRex();
            var rex = rex(host);
            var recorded = started(rex, daemon(name, cases.get(i)), name);
            assertEquals(List.of(), host.ran, cases.get(i).toString());
            assertEquals(List.of("Not adding " + name + " to Rex: its template is project-local or untrusted."), steps(recorded));
            assertTrue(rex.done(name), "not said again on the next start");
            assertFalse(rex.registered(name));
        }
    }

    /** Rex's ssh runs in BatchMode: until ssh &lt;name&gt; reaches the instance through isx's config, nothing is added. */
    @Test
    void anInstanceSshDoesNotReachYetIsAddedOnALaterStart() {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false), Metadata.STATIC_IP, "10.166.11.20"));
        var host = new FakeRex();
        var asked = new ArrayList<String>();
        var notYet = new RexIntegration(host, () -> records, (name, ip) -> { asked.add(name + "@" + ip); return false; }, () -> bridgeState);

        var recorded = started(notYet, daemon, "ws");
        assertEquals(List.of(), host.ran);
        assertEquals(List.of("ws@10.166.11.20"), asked);
        assertEquals(List.of("Not adding ws to Rex yet: ssh ws does not reach it through isx's SSH config."), steps(recorded));
        assertFalse(Files.exists(records.resolve("ws")));

        started(rex(host), daemon, "ws");
        assertTrue(host.hosts.containsKey("ws"));
    }

    /** A host the user added under the instance's name is theirs: never replaced, never removed. */
    @Test
    void aHostOfTheUsersOwnWithTheNameIsLeftAlone() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = new FakeRex();
        host.add("ws", "ssh://me@ws.example.com");
        var rex = rex(host);

        var recorded = started(rex, daemon, "ws");
        assertEquals(List.of("Not adding ws to Rex: it already has a host of that name."), steps(recorded));
        assertEquals(RexIntegration.NOT_ADDED, recorded("ws"));
        assertFalse(rex.registered("ws"));

        host.ran.clear();
        RecordingOutput.during(() -> rex.destroyed(InstanceName.of("ws"), BuildOutput.bound()));
        assertEquals(List.of(), host.ran, "the user's host is never asked about");
        assertEquals("ssh://me@ws.example.com", host.hosts.get("ws")[1]);
        assertFalse(Files.exists(records.resolve("ws")));
    }

    @Test
    void aDestroyRemovesTheRecordedHostOnly() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = new FakeRex();
        var rex = rex(host);
        started(rex, daemon, "ws");

        var removed = new boolean[1];
        var recorded = RecordingOutput.during(() -> removed[0] = rex.destroyed(InstanceName.of("ws"), BuildOutput.bound()));
        assertEquals(List.of(), recorded.events(RecordingOutput.Kind.WARN));
        assertTrue(removed[0], "the destroy reports that it removed the host, for isx destroy to say so");
        assertFalse(host.hosts.containsKey("ws"));
        assertFalse(Files.exists(records.resolve("ws")));

        // The user removed isx's host and added one of their own under the name: it stays
        started(rex, daemon, "ws");
        host.hosts.remove("ws");
        host.add("ws", "ssh://me@elsewhere");
        RecordingOutput.during(() -> removed[0] = rex.destroyed(InstanceName.of("ws"), BuildOutput.bound()));
        assertFalse(removed[0], "nothing was removed, so nothing is said");
        assertEquals("ssh://me@elsewhere", host.hosts.get("ws")[1]);
        assertFalse(Files.exists(records.resolve("ws")));

        host.ran.clear();
        RecordingOutput.during(() -> rex.destroyed(InstanceName.of("other"), BuildOutput.bound()));
        assertEquals(List.of(), host.ran, "a destroy with no record runs nothing");
    }

    /**
     * Rex removed the host, but isx's record of it could not be deleted: the destroy still says
     * it removed the host, and warns only about the record, never asking the user to remove a
     * host Rex no longer lists.
     */
    @Test
    void aRecordLeftAfterRexRemovedTheHostIsWarnedAboutAlone() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = new FakeRex();
        var rex = rex(host);
        started(rex, daemon, "ws");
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
        var recorded = RecordingOutput.during(() -> removed[0] = rex.destroyed(InstanceName.of("ws"), BuildOutput.bound()));
        assertTrue(removed[0], "Rex no longer lists it, so the destroy says it removed it");
        assertFalse(host.hosts.containsKey("ws"));
        var warnings = recorded.events(RecordingOutput.Kind.WARN);
        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.getFirst().msg().startsWith("Removed ws from Rex, but could not delete isx's record of it"),
                warnings.getFirst().msg());
        assertFalse(warnings.getFirst().text().contains("rex hosts remove"), "no advice to remove a host that is gone");
    }

    /** Destroyed while rex is not on the PATH: kept apart from the name, and removed by a later isx with Rex. */
    @Test
    void aHostLeftByADestroyWithoutRexIsRemovedLater() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = new FakeRex();
        var rex = rex(host);
        started(rex, daemon, "ws");

        host.onPath = false;
        var recorded = RecordingOutput.during(() -> rex.destroyed(InstanceName.of("ws"), BuildOutput.bound()));
        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.WARN,
                "Could not remove ws from Rex: Superlogical's rex is not on the PATH.", "Remove it yourself: rex hosts remove ws")),
                recorded.events(RecordingOutput.Kind.WARN));
        assertFalse(Files.exists(records.resolve("ws")), "a new instance of the name is not taken as added");
        assertTrue(host.hosts.containsKey("ws"));

        host.onPath = true;
        var other = daemon("ws2", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        started(rex, other, "ws2");
        assertFalse(host.hosts.containsKey("ws"), "the destroyed instance's host is gone");
        assertTrue(host.hosts.containsKey("ws2"));
        try (var left = Files.list(records.resolve(".orphaned"))) {
            assertEquals(0, left.count());
        }
    }

    @Test
    void aFailedAddIsRetriedOnceThenWarnedAndNotTriedAgain() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = new FakeRex();
        host.failAdd = new HostCommands.Result(1, "Error: connecting to home: timed out");
        var rex = rex(host);

        var first = started(rex, daemon, "ws");
        assertEquals(List.of(), first.events(RecordingOutput.Kind.WARN));
        assertEquals(List.of("Could not add ws to Rex yet (Error: connecting to home: timed out); isx tries again on its next start."),
                steps(first));
        assertFalse(rex.done("ws"));

        var second = started(rex, daemon, "ws");
        assertEquals(List.of(new RecordingOutput.Event(RecordingOutput.Kind.WARN,
                "Could not add ws to Rex: Error: connecting to home: timed out", "Add it yourself: rex hosts add -- ws ssh://ws")),
                second.events(RecordingOutput.Kind.WARN));
        assertEquals(RexIntegration.NOT_ADDED, recorded("ws"));

        started(rex, daemon, "ws");
        assertEquals(2, host.ran.stream().filter(l -> l.startsWith("rex hosts add")).count(), "no third try");
    }

    /**
     * Debian's, Ubuntu's and CPAN's rex is a Perl deployment tool that loads ./Rexfile as code on
     * every command: isx never runs a hosts command with it, and says so once.
     */
    @Test
    void anotherProgramNamedRexIsNeverAskedToAddOrRemove() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = new FakeRex();
        host.version = new HostCommands.Result(1, "No Rexfile found.\nUsage: rex [<options>] [-H <host>] [-G <group>] <task> [<task-options>]");
        var rex = rex(host);

        var recorded = started(rex, daemon, "ws");
        assertEquals(List.of(), host.ran, "only rex version ran");
        assertEquals(List.of("Not adding ws to Rex: the rex on the PATH is not Superlogical's Rex."), steps(recorded));
        assertEquals(RexIntegration.NOT_ADDED, recorded("ws"));
        assertTrue(rex.done("ws"), "not asked again on the next start");

        // An earlier record of a host isx added, destroyed while another rex is first on the PATH
        Files.writeString(records.resolve("ws2"), "host:01a218e9-f7cd-7ec7-b9e3-5dd08f6481aa\n");
        RecordingOutput.during(() -> rex.destroyed(InstanceName.of("ws2"), BuildOutput.bound()));
        assertEquals(List.of(), host.ran);
        assertTrue(Files.exists(records.resolve(".orphaned/01a218e9-f7cd-7ec7-b9e3-5dd08f6481aa")), "kept for a later isx with Rex");
    }

    /**
     * A Rexfile in the directory isx was started in is never read: every rex runs in an empty
     * directory under isx's records, where not even the record of an instance named Rexfile is.
     */
    @Test
    void everyRexCommandRunsInTheRecordsDirectory() {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = new FakeRex();
        var rex = rex(host);
        started(rex, daemon, "ws");
        RecordingOutput.during(() -> rex.destroyed(InstanceName.of("ws"), BuildOutput.bound()));
        assertFalse(host.directories.isEmpty());
        var working = records.resolve(RexIntegration.WORKING_DIRECTORY);
        assertTrue(host.directories.stream().allMatch(working::equals), host.directories.toString());
    }

    /** The start that ends isx once Rex saved the host: isx records nothing after. */
    private void startCutOffDuringTheAdd(FakeRex host, FakeIncusDaemon daemon) {
        host.killAfterAdd = new Error("isx exits");
        assertThrows(Error.class, () -> started(rex(host), daemon, "ws"));
        assertNotNull(host.hosts.get("ws"));
        host.ran.clear();
    }

    /** The next start takes the host a cut-off add saved as isx's own, not the user's (#3458). */
    @Test
    void anAddCutOffByIsxExitingIsFoundByTheNextStart() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = new FakeRex();
        startCutOffDuringTheAdd(host, daemon);
        assertEquals(List.of("Added ws to Rex."), steps(started(rex(host), daemon, "ws")));
        assertEquals(host.hosts.get("ws")[0], recorded("ws"));
    }

    /** The user's own host at the instance's endpoint is known before the add, so an exit cannot make it isx's. */
    @Test
    void theUsersOwnHostIsFoundBeforeTheFirstAdd() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = new FakeRex();
        host.add("ws", "ssh://ws");
        assertEquals(List.of("Not adding ws to Rex: it already has a host of that name."), steps(started(rex(host), daemon, "ws")));
        assertEquals(List.of("rex hosts list --json"), host.ran, "never added");
        assertEquals(RexIntegration.NOT_ADDED, recorded("ws"));
    }

    /** A destroy with no start in between removes the host a cut-off add saved (#3458). */
    @Test
    void anAddCutOffByIsxExitingIsRemovedByADestroy() {
        var host = new FakeRex();
        startCutOffDuringTheAdd(host, daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false))));
        assertTrue(rex(host).destroyed(InstanceName.of("ws"), BuildOutput.bound()));
        assertEquals(Map.of(), host.hosts);
        assertFalse(Files.exists(records.resolve("ws")));
    }

    /** An add killed for its time after Rex saved the host: the retry takes it as isx's own, so a destroy removes it. */
    @Test
    void anAddThatTimedOutAfterSavingIsRecordedOnTheRetry() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = new FakeRex();
        host.savedThenFailed = new HostCommands.Result(-1, "timed out after 20 seconds");
        var rex = rex(host);

        started(rex, daemon, "ws");
        assertEquals(RexIntegration.RETRY, recorded("ws"));

        var second = started(rex, daemon, "ws");
        assertEquals(List.of("Added ws to Rex."), steps(second));
        assertEquals(host.hosts.get("ws")[0], recorded("ws"));

        RecordingOutput.during(() -> rex.destroyed(InstanceName.of("ws"), BuildOutput.bound()));
        assertFalse(host.hosts.containsKey("ws"), "isx's own host is removed with the instance");
    }

    /** A rex version that did not answer decides nothing: the next start asks again and adds it. */
    @Test
    void aRexVersionThatTimedOutIsAskedAgain() throws Exception {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, buildWith("rex", false)));
        var host = new FakeRex();
        var answer = host.version;
        host.version = new HostCommands.Result(-1, "timed out after 20 seconds");
        var rex = rex(host);

        started(rex, daemon, "ws");
        assertFalse(Files.exists(records.resolve("ws")), "not recorded as another rex");
        assertEquals(List.of(), host.ran);

        host.version = answer;
        started(rex, daemon, "ws");
        assertTrue(host.hosts.containsKey("ws"));
        assertTrue(rex.registered("ws"));
    }

    /** Only a template that installs rex is added, through the built-in list every start goes through. */
    @Test
    void theBuiltInListHasRex() {
        assertTrue(HostIntegration.BUILT_IN.stream().anyMatch(i -> i.tool().equals("rex")));
    }

    // The Rex bridge over Tailscale (#3394)

    private static final String URL = "https://host.tail1234.ts.net:41002";

    /** A build of today's rex tool, which installs socat, its tailscale parameter as given (null: a build from before it). */
    private static String rexBuild(String tailscale) {
        var tools = new LinkedHashMap<String, ToolDef>();
        var def = new ToolDef();
        def.setName("rex");
        def.setPackages(List.of("systemd-pam", "dbus-broker", "socat"));
        tools.put("rex", def);
        var instances = new LinkedHashMap<String, BuildSource.ToolInstance>();
        if (tailscale != null) instances.put("rex", new BuildSource.ToolInstance("rex", Map.of("session", "true", "tailscale", tailscale)));
        return new BuildSource(Map.of(), tools, instances, null).toJson();
    }

    private static FakeIncusDaemon bridged(String name, String build) {
        return daemon(name, Map.of(Metadata.BUILD_SOURCE, build, Metadata.STATIC_IP, "10.51.254.2"));
    }

    /** The proxy publishing that its bridge serves this host's instances. */
    private void bridgeServes() throws Exception {
        new dev.incusspawn.tailscale.RexBridgeState("host.tail1234.ts.net",
                dev.incusspawn.incus.CidrUtils.parseCidr("10.51.254.0/24"), dev.incusspawn.config.RexConfig.DEFAULT_PORT_RANGE)
                .write(bridgeState);
    }

    @Test
    void theFirstStartTheBridgeServesSaysTheUrlWithoutRexOnTheHostAndLaterStartsSayNothing() throws Exception {
        bridgeServes();
        var daemon = bridged("ws", rexBuild("true"));
        var host = new FakeRex();
        host.onPath = false;
        var rex = rex(host);

        var first = started(rex, daemon, "ws");
        assertEquals(List.of("Your other Tailscale devices reach ws's Rex at " + URL), steps(first));
        assertEquals(List.of("To add it to Rex on one of them: rex hosts add -- ws " + URL),
                first.events(RecordingOutput.Kind.STEP_NOTE).stream().map(RecordingOutput.Event::msg).toList());

        assertTrue(steps(started(rex, daemon, "ws")).isEmpty(), "said once");
        assertTrue(host.ran.isEmpty(), "no rex without Rex on the host");
    }

    @Test
    void aTemplateThatKeepsItsInstancesLocalGetsNoUrlAndRexOnlyItsHostBlock() throws Exception {
        bridgeServes();
        var daemon = bridged("ws", rexBuild("false"));
        var host = new FakeRex();
        var rex = rex(host);

        assertEquals(List.of("Added ws to Rex."), steps(started(rex, daemon, "ws")));
        assertEquals(List.of("ssh://ws"), host.endpointsOf("ws"));
        assertTrue(rex.done("ws"));
    }

    @Test
    void theFirstAddGivesRexBothEndpointsAndRecordsThem() throws Exception {
        bridgeServes();
        var daemon = bridged("ws", rexBuild("true"));
        var host = new FakeRex();
        var rex = rex(host);

        var first = started(rex, daemon, "ws");
        assertEquals(List.of("Your other Tailscale devices reach ws's Rex at " + URL, "Added ws to Rex."), steps(first));
        assertEquals(List.of("ssh://ws", URL), host.endpointsOf("ws"));
        assertEquals(List.of(host.hosts.get("ws")[0], "ssh://ws " + URL), Files.readString(records.resolve("ws")).strip().lines().toList());
        assertTrue(rex.done("ws"), "nothing left to do while the bridge serves the same");

        host.ran.clear();
        assertTrue(steps(started(rex, daemon, "ws")).isEmpty());
        assertTrue(host.ran.isEmpty(), host.ran.toString());
    }

    @Test
    void aStartAfterTheBridgeCameUpEditsIsxsOwnHostWithEveryEndpointAndOneAfterItWentAwayEditsItBack() throws Exception {
        var daemon = bridged("ws", rexBuild("true"));
        var host = new FakeRex();
        var rex = rex(host);
        // Added before the bridge existed, as every instance before #3394 was
        assertEquals(List.of("Added ws to Rex."), steps(started(rex, daemon, "ws")));
        var id = recorded("ws");

        bridgeServes();
        assertFalse(rex.done("ws"), "the bridge changed");
        var edited = started(rex, daemon, "ws");
        assertEquals(List.of("Your other Tailscale devices reach ws's Rex at " + URL, "Updated how Rex reaches ws."), steps(edited));
        assertEquals(List.of("ssh://ws", URL), host.endpointsOf("ws"));
        assertTrue(host.ran.contains("rex hosts edit --endpoint ssh://ws --endpoint " + URL + " -- ws"), host.ran.toString());
        assertEquals(id, recorded("ws"), "the same host, edited");

        Files.delete(bridgeState);
        assertEquals(List.of("Updated how Rex reaches ws."), steps(started(rex, daemon, "ws")));
        assertEquals(List.of("ssh://ws"), host.endpointsOf("ws"), "a stale URL is not left on every device");
        assertTrue(rex.done("ws"));
    }

    @Test
    void aHostThePersonPutUnderTheInstancesNameIsNeverEdited() throws Exception {
        var daemon = bridged("ws", rexBuild("true"));
        var host = new FakeRex();
        var rex = rex(host);
        started(rex, daemon, "ws");
        // The person removed isx's host and added their own under the same label
        host.hosts.remove("ws");
        host.add("ws", "ssh://my-own-ws");

        bridgeServes();
        var started = started(rex, daemon, "ws");
        assertTrue(steps(started).contains("Not updating ws in Rex: the host of that name there is not the one isx added."), steps(started).toString());
        assertEquals(List.of("ssh://my-own-ws"), host.endpointsOf("ws"));
        assertTrue(host.ran.stream().noneMatch(c -> c.contains("hosts edit")), host.ran.toString());
        assertEquals(RexIntegration.NOT_ADDED, recorded("ws"));

        // Nor removed on destroy, since isx recorded it as not its own
        rex.destroyed(InstanceName.of("ws"), BuildOutput.bound());
        assertEquals(List.of("ssh://my-own-ws"), host.endpointsOf("ws"));
    }

    @Test
    void aFailedEditIsWarnedAndTriedAgainOnTheNextStart() throws Exception {
        var daemon = bridged("ws", rexBuild("true"));
        var host = new FakeRex();
        var rex = rex(host);
        started(rex, daemon, "ws");
        bridgeServes();
        host.failEdit = new HostCommands.Result(1, "Error: connecting to home: timed out");

        var failed = started(rex, daemon, "ws");
        assertEquals(1, failed.events(RecordingOutput.Kind.WARN).size());
        assertEquals(List.of("ssh://ws"), host.endpointsOf("ws"));
        assertFalse(rex.done("ws"));

        host.failEdit = null;
        assertEquals(List.of("Updated how Rex reaches ws."), steps(started(rex, daemon, "ws")));
        assertEquals(List.of("ssh://ws", URL), host.endpointsOf("ws"));
    }

    @Test
    void aDestroyForgetsTheUrlItShowed() throws Exception {
        bridgeServes();
        var daemon = bridged("ws", rexBuild("true"));
        var host = new FakeRex();
        var rex = rex(host);
        started(rex, daemon, "ws");
        assertTrue(Files.exists(records.resolve(RexIntegration.TAILSCALE).resolve("ws")));

        rex.destroyed(InstanceName.of("ws"), BuildOutput.bound());
        assertFalse(Files.exists(records.resolve(RexIntegration.TAILSCALE).resolve("ws")));
        assertNull(host.endpointsOf("ws"));
    }

    /** A start killed after it said the URL and before Rex was edited (Ctrl-C during rex hosts edit). */
    static final class Killed extends Error {
        Killed() {
            super("killed");
        }
    }

    @Test
    void aStartKilledBeforeRexWasEditedLeavesTheEditToTheNextStart() throws Exception {
        var daemon = bridged("ws", rexBuild("true"));
        var host = new FakeRex();
        var rex = rex(host);
        started(rex, daemon, "ws");

        bridgeServes();
        host.killDuringEdit = new Killed();
        assertThrows(Killed.class, () -> rex.started(daemon.client(), InstanceName.of("ws"),
                daemon.client().instanceMetadataOrThrow("ws"), BuildOutput.bound()));
        assertEquals(List.of("ssh://ws"), host.endpointsOf("ws"));
        assertFalse(rex.done("ws"), "the bridge's change is not settled while Rex has the old endpoints");

        var next = started(rex, daemon, "ws");
        assertEquals(List.of("Updated how Rex reaches ws."), steps(next), "the URL was said already, the edit is made now");
        assertEquals(List.of("ssh://ws", URL), host.endpointsOf("ws"));
        assertTrue(rex.done("ws"));
    }

    @Test
    void anotherRexOnThePathSettlesABridgeChangeSoLaterStartsAskItNothing() throws Exception {
        var daemon = bridged("ws", rexBuild("true"));
        var host = new FakeRex();
        started(rex(host), daemon, "ws");

        bridgeServes();
        // The Perl deployment tool now comes first on the PATH; a new process asks it again
        host.version = new HostCommands.Result(0, "(R)?ex 1.14.3\n");
        var rex = rex(host);
        started(rex, daemon, "ws");
        assertTrue(rex.done("ws"), "isx never edits through another rex, so nothing is left to do");
        assertTrue(host.ran.stream().noneMatch(c -> c.contains("hosts edit")), host.ran.toString());
    }

    @Test
    void aStartWithoutRexOnThePathLeavesABridgeChangeForTheNextStartWithIt() throws Exception {
        var daemon = bridged("ws", rexBuild("true"));
        var host = new FakeRex();
        var rex = rex(host);
        started(rex, daemon, "ws");

        bridgeServes();
        host.onPath = false;
        started(rex, daemon, "ws");
        assertFalse(rex.done("ws"), "Rex still has the old endpoints");

        // A start that finds the change still unsettled writes nothing again
        var seen = records.resolve(".tailscale").resolve("ws");
        var before = Files.readString(seen);
        Files.setLastModifiedTime(seen, FileTime.fromMillis(0));
        started(rex, daemon, "ws");
        assertEquals(before, Files.readString(seen));
        assertEquals(FileTime.fromMillis(0), Files.getLastModifiedTime(seen), "the record was written again");

        host.onPath = true;
        assertEquals(List.of("Updated how Rex reaches ws."), steps(started(rex, daemon, "ws")));
        assertEquals(List.of("ssh://ws", URL), host.endpointsOf("ws"));
    }

    @Test
    void aRetriedAddFindsIsxsOwnHostThoughTheBridgeMovedSinceTheFirstTry() throws Exception {
        var daemon = bridged("ws", rexBuild("true"));
        var host = new FakeRex();
        var rex = rex(host);
        host.savedThenFailed = new HostCommands.Result(-1, "timed out");
        started(rex, daemon, "ws");
        assertEquals(RexIntegration.RETRY, recorded("ws"));
        var id = host.hosts.get("ws")[0];

        bridgeServes();
        var retried = started(rex, daemon, "ws");
        assertTrue(steps(retried).contains("Added ws to Rex."), steps(retried).toString());
        assertEquals(id, recorded("ws"), "isx's own host, never taken for the person's");
        assertFalse(rex.done("ws"));
        assertEquals(List.of("Updated how Rex reaches ws."), steps(started(rex, daemon, "ws")));
        assertEquals(List.of("ssh://ws", URL), host.endpointsOf("ws"));
    }

    @Test
    void theBridgeServesOnlyTrustedBuildsOfTodaysToolThatDidNotKeepThemLocal() {
        assertEquals(RexIntegration.Bridging.BRIDGED, bridging(rexBuild("true")));
        assertEquals(RexIntegration.Bridging.BRIDGED, bridging(rexBuild(null)), "a build from before the parameter");
        assertEquals(RexIntegration.Bridging.KEPT_LOCAL, bridging(rexBuild("false")));
        assertEquals(RexIntegration.Bridging.NO_RELAY, bridging(buildWith("rex", false)), "built before rex.yaml installed socat");
        assertEquals(RexIntegration.Bridging.UNTRUSTED, bridging(buildWith("rex", true)));
        assertEquals(RexIntegration.Bridging.NOT_REX, bridging(buildWith("herdr", false)));
    }

    private static RexIntegration.Bridging bridging(String build) {
        var daemon = daemon("ws", Map.of(Metadata.BUILD_SOURCE, build));
        return RexIntegration.Bridging.of(daemon.client().instanceMetadataOrThrow("ws").path("config"));
    }
}
