package dev.incusspawn.lifecycle;

import dev.incusspawn.util.RecordingOutput;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import dev.incusspawn.OwnDirectory;
import dev.incusspawn.Platform;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.Metadata;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ServerSocketChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;
import static org.mockito.Mockito.*;

/**
 * Host side of the {@code zmx-sockets} disk device.  Its source is the
 * instance's own directory, which nobody else can change; the host zmx dir,
 * which another user can have made first, holds only links (#1821).  Incus
 * refuses to start an instance whose disk source is missing, so the repair
 * has to happen before every start — without slowing the common case down.
 */
class ZmxSocketForwardTest {

    private static final String DEVICE = "zmx-sockets";
    private static final String NAME = "demo";
    @TempDir
    Path zmxDir;
    @TempDir
    Path stateDir;

    private FakeIncusDaemon daemon;
    private IncusClient incus;
    private ZmxSocketForward.HostDirs dirs;

    @BeforeEach
    void setUp() {
        assumeFalse(Platform.isMacOS(), "host socket sharing is Linux-only");
        daemon = new FakeIncusDaemon().container(NAME, Map.of());
        incus = daemon.client();
        dirs = new ZmxSocketForward.HostDirs(stateDir.resolve("zmx"), zmxDir, OwnDirectory::processUid);
    }

    private Path containerDir() {
        return dirs.instances().resolve(NAME);
    }

    private Path sessionTarget() {
        return containerDir().resolve("isx");
    }

    /** isx's own hard link to a session's socket, where the host links point (#1832). */
    private Path ownLink(String session) {
        return dirs.linksDir(NAME).resolve(session);
    }

    private Path symlink() {
        return zmxDir.resolve("isx-" + NAME);
    }

    /** An instance as {@code IncusClient.instanceMetadata} returns it. */
    private JqValue instanceWithZmxDevice(String source) {
        var device = JqObject.builder(3).put("type", "disk").put("source", source).put("required", "false").build();
        return JqObject.builder(1)
                .put("devices", JqObject.builder(1).put(DEVICE, device).build())
                .build();
    }

    /** An instance branched before the device was optional (#1044): no {@code required} key. */
    private JqValue legacyInstanceWithZmxDevice(String source) {
        var device = JqObject.builder(2).put("type", "disk").put("source", source).build();
        return JqObject.builder(1)
                .put("devices", JqObject.builder(1).put(DEVICE, device).build())
                .build();
    }

    @Test
    void ensureHostDirForStart_directoryPresent_touchesNothing() throws IOException {
        Files.createDirectories(containerDir());

        ZmxSocketForward.ensureHostDirForStart(incus, InstanceName.of(NAME), dirs,
                instanceWithZmxDevice(containerDir().toAbsolutePath().toString()), RecordingOutput.FAIL_ON_WARN);

        // The healthy path must cost a few stats and no Incus call at all,
        // or every start pays for the repair.
        assertEquals(List.of(), daemon.requests());
    }

    /**
     * A device added before #1044 is required, so a plain {@code incus start}
     * after a reboot fails on the wiped tmpfs.  The isx start that finds it
     * re-adds it as optional, from the metadata it already has.
     */
    @Test
    void ensureHostDirForStart_requiredDevice_upgradesToOptional() throws IOException {
        Files.createDirectories(containerDir());

        ZmxSocketForward.ensureHostDirForStart(incus, InstanceName.of(NAME), dirs,
                legacyInstanceWithZmxDevice(containerDir().toAbsolutePath().toString()), RecordingOutput.FAIL_ON_WARN);

        assertEquals("false", device().get("required"));
    }

    /**
     * A reboot isx did not make can leave the guest's mount over a directory the host lost, and
     * a directory made again since does not mend it (#2915).  Incus leaves a device whose config
     * did not change mounted as it was, so the device has to come off before it is put back.
     */
    @Test
    void remountAfterForeignBoot_takesTheDeviceOffThenPutsItBack() throws IOException {
        Files.createDirectories(containerDir());
        var source = containerDir().toAbsolutePath().toString();
        daemon.device(NAME, DEVICE, Map.of("type", "disk", "source", source,
                "path", "/home/agentuser/.zmx", "required", "false", "shift", "true"));
        var spied = spy(incus);
        var seen = new java.util.ArrayList<String>();
        doAnswer(call -> {
            call.callRealMethod();
            seen.add(device() == null ? "off" : "on " + device().get("source"));
            return null;
        }).when(spied).updateFresh(eq(NAME), any());

        ZmxSocketForward.remountAfterForeignBoot(spied, InstanceName.of(NAME), dirs, daemon.instance(NAME), RecordingOutput.FAIL_ON_WARN);

        assertEquals(List.of("off", "on " + source), seen);
        assertEquals("", daemon.instance(NAME).path("config").pathText(Metadata.ZMX_WITHHELD, ""));
        assertTrue(Files.isSymbolicLink(symlink()));
    }

    /** The directory the host lost is made again, and the device is mounted on it. */
    @Test
    void remountAfterForeignBoot_makesTheLostDirectory() {
        var source = containerDir().toAbsolutePath().toString();
        daemon.device(NAME, DEVICE, Map.of("type", "disk", "source", source,
                "path", "/home/agentuser/.zmx", "required", "false", "shift", "true"));

        ZmxSocketForward.remountAfterForeignBoot(incus, InstanceName.of(NAME), dirs, daemon.instance(NAME), RecordingOutput.FAIL_ON_WARN);

        assertTrue(Files.isDirectory(containerDir()));
        assertEquals(source, device().get("source"));
    }

    @Test
    void remountAfterForeignBoot_noZmxDevice_touchesNothing() {
        ZmxSocketForward.remountAfterForeignBoot(incus, InstanceName.of(NAME), dirs, daemon.instance(NAME), RecordingOutput.FAIL_ON_WARN);

        assertFalse(Files.exists(containerDir()));
        assertEquals(List.of(), daemon.requests());
    }

    @Test
    void ensureHostDirForStart_noZmxDevice_createsNothing() {
        ZmxSocketForward.ensureHostDirForStart(incus, InstanceName.of(NAME), dirs, JqObject.builder(0).build(), RecordingOutput.FAIL_ON_WARN);

        assertFalse(Files.exists(containerDir()),
                "instances without the device must not get a stray directory");
        assertFalse(Files.exists(symlink()));
        assertEquals(List.of(), daemon.requests());
    }

    @Test
    void ensureHostDirForStart_missingDirectory_recreatesDirectoryAndSymlink() throws IOException {
        ZmxSocketForward.ensureHostDirForStart(incus, InstanceName.of(NAME), dirs,
                instanceWithZmxDevice(containerDir().toAbsolutePath().toString()), RecordingOutput.FAIL_ON_WARN);

        assertTrue(Files.isDirectory(containerDir()));
        assertTrue(Files.isSymbolicLink(symlink()));
        assertEquals(ownLink("isx"), Files.readSymbolicLink(symlink()));
        assertEquals(containerDir().toString(), device().get("source"));
    }

    @Test
    void ensureHostDirForStart_staleSourceAfterRename_repointsDevice() {
        var oldDir = dirs.instances().resolve("previous-name");

        ZmxSocketForward.ensureHostDirForStart(incus, InstanceName.of(NAME), dirs,
                instanceWithZmxDevice(oldDir.toString()), RecordingOutput.FAIL_ON_WARN);

        assertTrue(Files.isDirectory(containerDir()));
        assertEquals(containerDir().toString(), device().get("source"));
    }

    /**
     * The directory for this name exists but the device still points at the
     * one a rename left behind: Incus would fail start validation, so the
     * present directory must not be taken as proof of health.
     */
    @Test
    void ensureHostDirForStart_rightDirectoryWrongSource_repointsDevice() throws IOException {
        Files.createDirectories(containerDir());
        var oldDir = dirs.instances().resolve("previous-name");

        ZmxSocketForward.ensureHostDirForStart(incus, InstanceName.of(NAME), dirs,
                instanceWithZmxDevice(oldDir.toString()), RecordingOutput.FAIL_ON_WARN);

        assertEquals(containerDir().toString(), device().get("source"));
    }

    /**
     * A stale source that still exists on disk — the old name was recreated
     * since — would otherwise let the instance start against another
     * instance's sockets.
     */
    @Test
    void ensureHostDirForStart_staleSourceStillOnDisk_repointsDevice() throws IOException {
        var oldDir = dirs.instances().resolve("previous-name");
        Files.createDirectories(oldDir);

        ZmxSocketForward.ensureHostDirForStart(incus, InstanceName.of(NAME), dirs,
                instanceWithZmxDevice(oldDir.toString()), RecordingOutput.FAIL_ON_WARN);

        assertTrue(Files.isDirectory(containerDir()));
        assertEquals(containerDir().toString(), device().get("source"));
    }

    @Test
    void configure_addsDiskDeviceForContainerZmxDir() throws IOException {
        ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);

        assertTrue(Files.isDirectory(containerDir()));
        assertEquals(ownLink("isx"), Files.readSymbolicLink(symlink()));
        assertEquals(
                Map.of("type", "disk",
                        "source", containerDir().toString(),
                        "path", "/home/agentuser/.zmx",
                        // A start that bypasses isx must not fail on a missing source (#1044)
                        "required", "false",
                        "shift", "true"),
                device());
    }

    /**
     * The pre-start hook runs both repairs — a host-resource source that
     * vanished and the zmx directory — off a single instance fetch, since
     * either one failing start validation is what it exists to prevent.
     */
    @Test
    void prepareForStart_bothRepairsShareOneFetch() {
        // A name no real host directory can collide with: this call resolves
        // the zmx dir from the environment, unlike the tests above.
        var name = "wiring-" + java.util.UUID.randomUUID();
        var instance = JqObject.builder(1)
                .put("config", JqObject.builder(1).put(Metadata.HOST_RESOURCES, "").build())
                .build();
        var incus = mock(IncusClient.class);
        when(incus.instanceMetadata(name)).thenReturn(instance);

        InstanceLifecycle.prepareForStart(incus, InstanceName.of(name));

        verify(incus).instanceMetadata(name);
        verifyNoMoreInteractions(incus);
    }

    private Map<String, String> device() {
        return daemon.instanceDevices(NAME).get(DEVICE);
    }

    /** The host dir resolves as zmx 0.6.0, 0.8.1 and 1.0.1 resolve their socket dir, {@code $TMPDIR/zmx-<uid>} included. */
    @Test
    void hostZmxDirResolvesAsZmxDoes() {
        Supplier<String> uid = () -> "1000";
        var all = Map.of("ZMX_DIR", "/z", "XDG_RUNTIME_DIR", "/run/user/1000", "TMPDIR", "/tmp/td");
        assertEquals(Path.of("/z"), ZmxSocketForward.hostZmxDir(all::get, uid));
        var blankZmxDir = Map.of("ZMX_DIR", " ", "XDG_RUNTIME_DIR", "/run/user/1000", "TMPDIR", "/tmp/td");
        assertEquals(Path.of("/run/user/1000", "zmx"), ZmxSocketForward.hostZmxDir(blankZmxDir::get, uid));
        var tmpdirOnly = Map.of("TMPDIR", "/tmp/td");
        assertEquals(Path.of("/tmp/td", "zmx-1000"), ZmxSocketForward.hostZmxDir(tmpdirOnly::get, uid));
        assertEquals(Path.of("/tmp", "zmx-1000"), ZmxSocketForward.hostZmxDir(Map.<String, String>of()::get, uid));
    }

    /** macOS shares no zmx sockets, so it must not resolve the dir, which can fork {@code id -u}. */
    @Test
    void sharedHostZmxDirResolvesNothingOnMacOS() {
        assertNull(ZmxSocketForward.sharedHostZmxDir(true, () -> fail("host zmx dir resolved on macOS")));
        assertEquals(zmxDir, ZmxSocketForward.sharedHostZmxDir(false, () -> zmxDir));
    }

    /**
     * zmx writes {@code logs/} under its dir, the instance's directory, after
     * any session, so cleanup has to remove it recursively, and through no
     * symlink a guest left there (#1772).
     */
    @Test
    void cleanupRemovesTheSessionLogsWithoutFollowingSymlinks(@TempDir Path outside) throws IOException {
        var kept = Files.writeString(outside.resolve("kept"), "x");
        var logs = Files.createDirectories(containerDir().resolve("logs"));
        Files.writeString(logs.resolve("zmx.log"), "log");
        Files.writeString(logs.resolve("isx.log"), "log");
        Files.createSymbolicLink(containerDir().resolve("escape"), outside);
        Files.createSymbolicLink(symlink(), sessionTarget());

        var out = new RecordingOutput();
        ZmxSocketForward.cleanup(InstanceName.of(NAME), dirs, out);

        assertEquals(List.of(), out.warnings());
        assertFalse(Files.exists(containerDir(), LinkOption.NOFOLLOW_LINKS), "container dir left behind");
        assertFalse(Files.exists(symlink(), LinkOption.NOFOLLOW_LINKS), "session symlink left behind");
        assertTrue(Files.exists(kept), "cleanup followed a symlink out of the container dir");
    }

    /** A user's ZMX_DIR may be a link of theirs, and cleanup still removes the session link through it. */
    @Test
    void cleanupGoesThroughTheUsersOwnLink(@TempDir Path elsewhere) throws IOException {
        Files.createDirectories(containerDir());
        Files.createSymbolicLink(symlink(), sessionTarget());
        var link = Files.createSymbolicLink(elsewhere.resolve("zmx"), zmxDir);

        var out = new RecordingOutput();
        ZmxSocketForward.cleanup(InstanceName.of(NAME), new ZmxSocketForward.HostDirs(dirs.instances(), link, OwnDirectory::processUid), out);

        assertEquals(List.of(), out.warnings());
        assertFalse(Files.exists(symlink(), LinkOption.NOFOLLOW_LINKS), "session symlink left behind");
        assertFalse(Files.exists(containerDir()), "container dir left behind");
    }

    /**
     * A host zmx dir another user made is not tidied, and does not stop the
     * instance's own directory from going: the two are separate (#1821).
     */
    @Test
    void cleanupRemovesTheInstanceDirWhateverTheHostZmxDirIs() throws IOException {
        Files.createDirectories(containerDir().resolve("logs"));
        Files.createSymbolicLink(symlink(), sessionTarget());
        Files.setPosixFilePermissions(zmxDir, PosixFilePermissions.fromString("rwxrwxrwx"));

        var out = new RecordingOutput();
        ZmxSocketForward.cleanup(InstanceName.of(NAME), dirs, out);

        assertEquals(List.of(), out.warnings());
        assertFalse(Files.exists(containerDir()), "container dir left behind");
        // The dir is the user's, so nobody else can have put the link in its way
        assertFalse(Files.exists(symlink(), LinkOption.NOFOLLOW_LINKS), "session symlink left behind");
    }

    /** An instance that never shared zmx sessions has nothing to warn of, whatever the dirs are like. */
    @Test
    void cleanupSaysNothingOfAnInstanceWithoutZmxSessions() throws IOException {
        Files.createDirectories(dirs.instances().resolve("other"));
        Files.setPosixFilePermissions(dirs.instances(), PosixFilePermissions.fromString("rwxrwxrwx"));

        var out = new RecordingOutput();
        ZmxSocketForward.cleanup(InstanceName.of(NAME), dirs, out);

        assertEquals(List.of(), out.warnings());
    }

    /** Nor through a directory of instances others can write to, where they could swap the instance's dir for a link. */
    @Test
    void cleanupDoesNotWalkAnInstancesDirOthersCanWrite() throws IOException {
        var logs = Files.createDirectories(containerDir().resolve("logs"));
        Files.writeString(logs.resolve("zmx.log"), "log");
        Files.setPosixFilePermissions(dirs.instances(), PosixFilePermissions.fromString("rwxrwxrwx"));

        var out = new RecordingOutput();
        ZmxSocketForward.cleanup(InstanceName.of(NAME), dirs, out);

        assertTrue(Files.exists(logs.resolve("zmx.log")), "cleanup walked an instances dir others can write to");
        assertTrue(out.warnings().getFirst().contains("which others can write to"), out.warnings().toString());
    }

    /** Nor one that is a link, which isx did not make. */
    @Test
    void cleanupDoesNotWalkAnInstancesLink(@TempDir Path elsewhere) throws IOException {
        var kept = Files.writeString(Files.createDirectories(elsewhere.resolve(NAME)).resolve("kept"), "x");
        Files.createSymbolicLink(dirs.instances(), elsewhere);

        var out = new RecordingOutput();
        ZmxSocketForward.cleanup(InstanceName.of(NAME), dirs, out);

        assertTrue(Files.exists(kept), "cleanup deleted through a link");
        assertTrue(out.warnings().getFirst().contains("which is a link (to "), out.warnings().toString());
    }

    /**
     * Ownership is checked against the uid isx runs as, never a guess: a uid
     * that cannot be read walks nothing, and a dir of another uid's is refused.
     */
    @Test
    void cleanupWalksNothingWithoutTheProcessUid() throws IOException {
        var logs = Files.createDirectories(containerDir().resolve("logs"));
        Files.writeString(logs.resolve("zmx.log"), "log");
        Files.createSymbolicLink(symlink(), sessionTarget());

        var unreadable = new RecordingOutput();
        ZmxSocketForward.cleanup(InstanceName.of(NAME), withUid(() -> { throw new IOException("no /proc"); }), unreadable);
        var another = new RecordingOutput();
        ZmxSocketForward.cleanup(InstanceName.of(NAME), withUid(() -> OwnDirectory.processUid() + 1), another);

        assertTrue(Files.exists(logs.resolve("zmx.log")), "cleanup walked a dir without knowing whose it is");
        assertTrue(Files.exists(symlink(), LinkOption.NOFOLLOW_LINKS), "session symlink removed from another uid's dir");
        assertTrue(unreadable.warnings().getFirst().contains("could not read which user isx runs as"), unreadable.warnings().toString());
        assertTrue(another.warnings().getFirst().contains("which belongs to uid"), another.warnings().toString());
    }

    private ZmxSocketForward.HostDirs withUid(java.util.concurrent.Callable<Integer> uid) {
        return new ZmxSocketForward.HostDirs(dirs.instances(), zmxDir, uid);
    }

    /**
     * #1821: on the {@code /tmp/zmx-<uid>} fallback another user can make the
     * host zmx dir first.  The guest's sessions never go there: the device
     * stays, mounting the instance's own directory, and no link is made in a
     * dir someone else can change, which the shell says.
     */
    @Test
    void aHostZmxDirOthersCanWriteKeepsTheDeviceButGetsNoLink() throws IOException {
        Files.setPosixFilePermissions(zmxDir, PosixFilePermissions.fromString("rwxrwxrwx"));

        assertTrue(ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN));
        var out = new RecordingOutput();
        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, out);

        assertEquals(containerDir().toString(), device().get("source"));
        assertFalse(Files.exists(symlink(), LinkOption.NOFOLLOW_LINKS), "linked from a dir others can write to");
        assertTrue(out.warnings().getFirst().contains("zmx on the host cannot see the sessions of demo"), out.warnings().toString());
        assertTrue(out.warnings().getFirst().contains("which others can write to"), out.warnings().toString());
    }

    /** The instances' directory and each instance's are made private, and a missing host zmx dir too. */
    @Test
    void configureMakesEveryDirectoryItCreatesPrivate() throws IOException {
        Files.delete(zmxDir);

        ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);

        for (var dir : List.of(dirs.instances(), containerDir(), zmxDir)) {
            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)), dir.toString());
        }
        assertEquals(ownLink("isx"), Files.readSymbolicLink(symlink()));
    }

    /**
     * The guest owns its directory through the shifted mount and can open it
     * to anyone, so {@code zmx/} has to stay closed: one that grants others
     * any access is made {@code 0700} again, on the start's healthy path
     * too, where it costs no Incus request.
     */
    @Test
    void aReadableInstancesDirIsClosedAgain() throws IOException {
        Files.createDirectories(containerDir());
        Files.setPosixFilePermissions(containerDir(), PosixFilePermissions.fromString("rwxr-xr-x"));
        Files.setPosixFilePermissions(dirs.instances(), PosixFilePermissions.fromString("rwxr-xr-x"));

        ZmxSocketForward.ensureHostDirForStart(incus, InstanceName.of(NAME), dirs,
                instanceWithZmxDevice(containerDir().toString()), RecordingOutput.FAIL_ON_WARN);

        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dirs.instances())));
        assertEquals(List.of(), daemon.requests());

        // Group access alone, which the ownership check lets through, is closed too
        Files.setPosixFilePermissions(dirs.instances(), PosixFilePermissions.fromString("rwxr-x---"));
        ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);

        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dirs.instances())));
        assertEquals(containerDir().toString(), device().get("source"));
    }

    /** An instance that shares no sessions gets no link, and its shell creates nothing. */
    @Test
    void ensureSymlinkLeavesAnInstanceWithoutZmxAlone() throws IOException {
        Files.delete(zmxDir);

        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);

        assertFalse(Files.exists(zmxDir, LinkOption.NOFOLLOW_LINKS));
    }

    /** A device from before #1821 points into the host zmx dir, and the next start moves it to the instance's own. */
    @Test
    void ensureHostDirForStart_deviceInTheHostZmxDir_movesToTheInstancesOwn() {
        var legacy = zmxDir.resolve("containers").resolve(NAME);

        ZmxSocketForward.ensureHostDirForStart(incus, InstanceName.of(NAME), dirs,
                instanceWithZmxDevice(legacy.toString()), RecordingOutput.FAIL_ON_WARN);

        assertEquals(containerDir().toString(), device().get("source"));
    }

    /**
     * When the instance's own directory is not the user's alone either, it is
     * option (a) of #1821: the start goes ahead without the device, and says
     * why.  The stamp lets the first start that finds the directory right add
     * it back, and a start that still finds it wrong writes nothing.
     */
    @Test
    void anInstanceDirOthersCanWriteWithholdsTheDeviceUntilItIsFixed() throws IOException {
        Files.createDirectories(containerDir());
        daemon.device(NAME, DEVICE, Map.of("type", "disk", "source", containerDir().toString(),
                "path", "/home/agentuser/.zmx", "required", "false"));
        var instances = dirs.instances();
        Files.setPosixFilePermissions(instances, PosixFilePermissions.fromString("rwxrwxrwx"));

        var refused = new RecordingOutput();
        ZmxSocketForward.ensureHostDirForStart(incus, InstanceName.of(NAME), dirs, incus.instanceMetadata(NAME), refused);

        assertFalse(daemon.instanceDevices(NAME).containsKey(DEVICE), "device mounted from a dir others can write to");
        assertEquals("true", daemon.instance(NAME).path("config").path("user.incus-spawn.zmx-withheld").asText(""));
        assertTrue(refused.warnings().getFirst().contains("The zmx sessions of demo are not shared with the host"),
                refused.warnings().toString());
        assertTrue(refused.warnings().getFirst().contains("which others can write to"), refused.warnings().toString());

        daemon.clearRequests();
        var again = new RecordingOutput();
        ZmxSocketForward.ensureHostDirForStart(incus, InstanceName.of(NAME), dirs, incus.instanceMetadata(NAME), again);
        assertFalse(again.warnings().isEmpty());
        assertTrue(daemon.requests().stream().noneMatch(r -> r.startsWith("PUT") || r.startsWith("PATCH")),
                daemon.requests().toString());

        Files.setPosixFilePermissions(instances, PosixFilePermissions.fromString("rwx------"));
        ZmxSocketForward.ensureHostDirForStart(incus, InstanceName.of(NAME), dirs, incus.instanceMetadata(NAME), RecordingOutput.FAIL_ON_WARN);

        assertEquals(containerDir().toString(), daemon.instanceDevices(NAME).get(DEVICE).get("source"));
        assertEquals("", daemon.instance(NAME).path("config").path("user.incus-spawn.zmx-withheld").asText(""));
    }

    /** A withheld instance's directory is not linked either: others can change what it holds. */
    @Test
    void ensureSymlinkDoesNotLinkIntoAnInstanceDirOthersCanWrite() throws IOException {
        Files.createDirectories(containerDir());
        Files.setPosixFilePermissions(containerDir(), PosixFilePermissions.fromString("rwxrwxrwx"));

        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);

        assertFalse(Files.exists(symlink(), LinkOption.NOFOLLOW_LINKS));
    }

    /** An instance of the user's own that someone else could change is not mounted either, even on the healthy path. */
    @Test
    void ensureHostDirForStart_healthyLookingDirOthersCanWrite_withholdsTheDevice() throws IOException {
        Files.createDirectories(containerDir());
        Files.setPosixFilePermissions(containerDir(), PosixFilePermissions.fromString("rwxrwxrwx"));
        daemon.device(NAME, DEVICE, Map.of("type", "disk", "source", containerDir().toString(),
                "path", "/home/agentuser/.zmx", "required", "false"));

        var out = new RecordingOutput();
        ZmxSocketForward.ensureHostDirForStart(incus, InstanceName.of(NAME), dirs, incus.instanceMetadata(NAME), out);

        assertFalse(daemon.instanceDevices(NAME).containsKey(DEVICE));
        assertTrue(out.warnings().getFirst().contains("which others can write to"), out.warnings().toString());
    }

    /** The sessions' daemons, listening until the test ends. */
    private final List<ServerSocketChannel> listening = new java.util.ArrayList<>();

    @AfterEach
    void stopListening() throws IOException {
        for (var channel : listening) channel.close();
    }

    /** A real Unix socket at {@code path} that a daemon listens on, as zmx makes one per session. */
    private ServerSocketChannel socket(Path path) throws IOException {
        var channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        listening.add(channel);
        channel.bind(UnixDomainSocketAddress.of(path));
        return channel;
    }

    /** A socket nobody listens on any more, as a session's daemon that died with a boot leaves behind. */
    private static void deadSocket(Path path) throws IOException {
        try (var channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            channel.bind(UnixDomainSocketAddress.of(path));
        }
    }

    private Path sessionLink(String instance, String session) {
        return zmxDir.resolve("isx-" + instance + "." + session);
    }

    /**
     * Every session of an instance shows in host zmx, not only its default one (#2059): each socket
     * gets {@code isx-<name>.<session>}, and only a socket with a name a shell could ask for.
     */
    @Test
    void everySessionSocketIsLinkedBesideTheDefaultOne(@TempDir Path outside) throws IOException {
        ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        socket(containerDir().resolve("isx"));
        socket(containerDir().resolve("work"));
        socket(containerDir().resolve("2"));
        socket(containerDir().resolve("a.b"));
        Files.writeString(containerDir().resolve("notes"), "not a socket");
        socket(outside.resolve("elsewhere"));
        Files.createSymbolicLink(containerDir().resolve("escape"), outside.resolve("elsewhere"));
        Files.createDirectories(containerDir().resolve("logs"));

        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);

        assertEquals(ownLink("isx"), Files.readSymbolicLink(symlink()));
        assertEquals(ownLink("work"), Files.readSymbolicLink(sessionLink(NAME, "work")));
        assertEquals(ownLink("2"), Files.readSymbolicLink(sessionLink(NAME, "2")));
        for (var none : List.of("isx", "a.b", "notes", "escape", "logs")) {
            assertFalse(Files.exists(sessionLink(NAME, none), LinkOption.NOFOLLOW_LINKS), none + " was linked");
        }
    }

    /** A session that ended loses its link at the next shell; the default one keeps its own. */
    @Test
    void theLinkOfASessionThatEndedIsDropped() throws IOException {
        ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        socket(containerDir().resolve("work"));
        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        assertTrue(Files.isSymbolicLink(sessionLink(NAME, "work")));

        Files.delete(containerDir().resolve("work"));
        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);

        assertFalse(Files.exists(sessionLink(NAME, "work"), LinkOption.NOFOLLOW_LINKS));
        assertTrue(Files.isSymbolicLink(symlink()));
    }

    /** The guest makes the sessions, so it cannot fill the host zmx dir with links. */
    @Test
    void sessionLinksAreBounded() throws IOException {
        ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        for (int i = 0; i < ZmxSocketForward.MAX_SESSION_LINKS + 5; i++) socket(containerDir().resolve("s" + i));

        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);

        try (var links = Files.list(zmxDir)) {
            assertEquals(ZmxSocketForward.MAX_SESSION_LINKS,
                    links.filter(link -> link.getFileName().toString().startsWith("isx-" + NAME + ".")).count());
        }
    }

    /**
     * Destroy removes every session link of the instance, and none of another whose name starts
     * the same: {@code demo-2} is not a session of {@code demo}.
     */
    @Test
    void cleanupRemovesEverySessionLinkAndNoOtherInstances() throws IOException {
        Files.createDirectories(containerDir());
        Files.createSymbolicLink(symlink(), sessionTarget());
        Files.createSymbolicLink(sessionLink(NAME, "work"), containerDir().resolve("work"));
        Files.createSymbolicLink(sessionLink(NAME, "2"), containerDir().resolve("2"));
        var other = Files.createSymbolicLink(zmxDir.resolve("isx-" + NAME + "-2"), dirs.instanceDir(NAME + "-2").resolve("isx"));
        var othersSession = Files.createSymbolicLink(sessionLink(NAME + "-2", "work"), dirs.instanceDir(NAME + "-2").resolve("work"));

        var out = new RecordingOutput();
        ZmxSocketForward.cleanup(InstanceName.of(NAME), dirs, out);

        assertEquals(List.of(), out.warnings());
        assertFalse(Files.exists(symlink(), LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(sessionLink(NAME, "work"), LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(sessionLink(NAME, "2"), LinkOption.NOFOLLOW_LINKS));
        assertTrue(Files.isSymbolicLink(other));
        assertTrue(Files.isSymbolicLink(othersSession));
    }

    /**
     * The zmx directory is the person's: an {@code isx-<name>} entry there that is not a link,
     * such as a session of their own by that name, stays through a destroy.
     */
    @Test
    void cleanupLeavesWhatIsNotALinkInTheZmxDirectory() throws IOException {
        Files.createDirectories(containerDir());
        var theirs = Files.writeString(symlink(), "a session of the person's own");

        ZmxSocketForward.cleanup(InstanceName.of(NAME), dirs, new RecordingOutput());

        assertEquals("a session of the person's own", Files.readString(theirs));
    }

    // -- host links never resolve through the guest's tree (#1832) --

    /** The inode a path resolves to, through any links: what host zmx would {@code connect()} to. */
    private static Object inodeOf(Path path) throws IOException {
        return Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class).fileKey();
    }

    /** Replace the guest's {@code entry} with a symlink to {@code target}, as root in the guest can at any time. */
    private static void swapForSymlink(Path entry, Path target) throws IOException {
        Files.deleteIfExists(entry);
        Files.createSymbolicLink(entry, target);
    }

    /** A guest that makes {@code ~/.zmx/isx} a link to a host socket gets no host link to it. */
    @Test
    void aGuestSymlinkLeadsHostZmxNowhere(@TempDir Path outside) throws IOException {
        ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        var hostSocket = outside.resolve("bus");
        socket(hostSocket);
        swapForSymlink(sessionTarget(), hostSocket);

        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);

        assertFalse(Files.exists(symlink()), "isx-demo resolves");
        assertFalse(Files.exists(ownLink("isx"), LinkOption.NOFOLLOW_LINKS));
        assertTrue(Files.exists(hostSocket));
    }

    /** Once linked, a swap of the guest's entry changes nothing host zmx reaches, with no isx running. */
    @Test
    void theHostLinkSurvivesTheGuestSwappingItsEntry(@TempDir Path outside) throws IOException {
        ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        socket(sessionTarget());
        var session = inodeOf(sessionTarget());
        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        socket(outside.resolve("bus"));

        swapForSymlink(sessionTarget(), outside.resolve("bus"));

        assertTrue(symlink().toRealPath().startsWith(dirs.linksRoot().toRealPath()), symlink().toRealPath().toString());
        assertEquals(session, inodeOf(symlink()));
    }

    /** As the default session's, so each other session's link (#2059). */
    @Test
    void aSessionLinkSurvivesTheSwapToo(@TempDir Path outside) throws IOException {
        ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        socket(containerDir().resolve("work"));
        var session = inodeOf(containerDir().resolve("work"));
        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        socket(outside.resolve("bus"));

        swapForSymlink(containerDir().resolve("work"), outside.resolve("bus"));

        assertTrue(sessionLink(NAME, "work").toRealPath().startsWith(dirs.linksRoot().toRealPath()));
        assertEquals(session, inodeOf(sessionLink(NAME, "work")));
    }

    /** A file or a directory where the guest's socket should be is not linked. */
    @Test
    void onlyASocketIsPublished() throws IOException {
        ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        Files.writeString(sessionTarget(), "not a socket");
        Files.createDirectories(containerDir().resolve("work"));

        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);

        assertFalse(Files.exists(ownLink("isx"), LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(ownLink("work"), LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(sessionLink(NAME, "work"), LinkOption.NOFOLLOW_LINKS));
    }

    /**
     * A session that ended loses isx's link and leaves {@code isx-<name>} dangling: host zmx then
     * refuses the name, where a link to a dead socket would have it make a host session under it.
     */
    @Test
    void anEndedSessionLeavesADanglingLink() throws IOException {
        ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        socket(sessionTarget());
        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        assertTrue(Files.exists(symlink()));

        Files.delete(sessionTarget());
        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);

        assertFalse(Files.exists(ownLink("isx"), LinkOption.NOFOLLOW_LINKS));
        assertEquals(ownLink("isx"), Files.readSymbolicLink(symlink()));
        assertFalse(Files.exists(symlink()), "isx-demo still resolves");
    }

    /**
     * The sockets of sessions whose daemons died with the last boot stay in the guest's directory
     * until a new session takes the name, and a stop isx made removed their links: they are not
     * linked again, so host zmx finds the name dangling.
     */
    @Test
    void aSocketNobodyServesIsNotLinked() throws IOException {
        ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        deadSocket(sessionTarget());
        deadSocket(containerDir().resolve("work"));

        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);

        assertFalse(Files.exists(ownLink("isx"), LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(ownLink("work"), LinkOption.NOFOLLOW_LINKS));
        assertEquals(ownLink("isx"), Files.readSymbolicLink(symlink()));
        assertFalse(Files.exists(sessionLink(NAME, "work"), LinkOption.NOFOLLOW_LINKS));
    }

    /**
     * An instance name and a session name of the most characters they may have put isx's own
     * entries past what a socket address holds: the probe still tells a dead session from a live
     * one, rather than taking the error for a live one.
     */
    @Test
    void theProbeReachesALongInstanceAndSessionName(@TempDir Path shortDir) throws IOException {
        var name = "a".repeat(63);
        var session = "s".repeat(32);
        var instanceDir = dirs.instanceDir(name);
        Files.createDirectories(instanceDir);
        Files.setPosixFilePermissions(dirs.instances(), PosixFilePermissions.fromString("rwx------"));
        Files.setPosixFilePermissions(instanceDir, PosixFilePermissions.fromString("rwx------"));
        var entry = instanceDir.resolve(session);
        assertTrue(dirs.linksDir(name).resolve(session).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                > ZmxSocketForward.SOCKET_PATH_MAX, "not past the limit: " + dirs.linksDir(name));
        // Bound where a socket address reaches it, then moved: the daemon listens on the inode
        var daemon = socket(shortDir.resolve("s"));
        Files.move(shortDir.resolve("s"), entry);

        ZmxSocketForward.ensureSymlink(InstanceName.of(name), dirs, RecordingOutput.FAIL_ON_WARN);
        assertEquals(inodeOf(entry), inodeOf(zmxDir.resolve("isx-" + name + "." + session)), "a live session is linked");

        daemon.close();
        ZmxSocketForward.ensureSymlink(InstanceName.of(name), dirs, RecordingOutput.FAIL_ON_WARN);

        assertFalse(Files.exists(dirs.linksDir(name).resolve(session), LinkOption.NOFOLLOW_LINKS), "a dead session kept its link");
        assertFalse(Files.exists(zmxDir.resolve("isx-" + name + "." + session), LinkOption.NOFOLLOW_LINKS));
    }

    /**
     * A daemon that died unseen, as with a host reboot or a plain {@code incus stop}, leaves its
     * socket in place, the inode isx already holds: the next pass drops the link all the same,
     * and the session's name dangles until it runs again.
     */
    @Test
    void aSessionThatDiedUnseenLosesItsLink() throws IOException {
        ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        var isx = socket(sessionTarget());
        var work = socket(containerDir().resolve("work"));
        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        assertTrue(Files.exists(symlink()));
        assertTrue(Files.exists(sessionLink(NAME, "work")));

        isx.close();
        work.close();
        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);

        assertFalse(Files.exists(ownLink("isx"), LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(ownLink("work"), LinkOption.NOFOLLOW_LINKS));
        assertEquals(ownLink("isx"), Files.readSymbolicLink(symlink()));
        assertFalse(Files.exists(sessionLink(NAME, "work"), LinkOption.NOFOLLOW_LINKS));
    }

    /**
     * The shell every front end opens goes through one helper: the session the shell makes is in
     * host zmx while it runs, and one it made and ended or replaced is in step once it returns.
     */
    @Test
    void aShellKeepsTheLinksCurrentWhileItRunsAndOnceItReturns() throws Exception {
        ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        var replaced = socket(sessionTarget());
        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        var before = inodeOf(ownLink("isx"));

        ZmxSocketForward.watched(InstanceName.of(NAME), dirs, () -> {
            try {
                // The shell replaces the session isx linked before it, as zmx does after a boot
                replaced.close();
                Files.delete(sessionTarget());
                socket(sessionTarget());
                dev.incusspawn.util.Eventually.await("the shell's new session is linked while it runs",
                        () -> Files.exists(symlink()) && !before.equals(inodeOf(symlink())));
                // Made just before the shell returns: the pass after it links it
                socket(containerDir().resolve("work"));
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });

        assertEquals(inodeOf(sessionTarget()), inodeOf(symlink()));
        assertEquals(inodeOf(containerDir().resolve("work")), inodeOf(sessionLink(NAME, "work")));
    }

    /** A re-attach to the same session writes nothing. */
    @Test
    void anUnchangedSessionWritesNothing() throws Exception {
        ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        socket(sessionTarget());
        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        var inode = inodeOf(ownLink("isx"));
        // Long ago, so any write would show
        Files.setLastModifiedTime(dirs.linksDir(NAME), java.nio.file.attribute.FileTime.fromMillis(1_000_000_000_000L));
        var changed = Files.getLastModifiedTime(dirs.linksDir(NAME));

        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);

        assertEquals(inode, inodeOf(ownLink("isx")));
        assertEquals(changed, Files.getLastModifiedTime(dirs.linksDir(NAME)));
    }

    /** A new session of the same name is linked in place of the old one. */
    @Test
    void aNewSessionReplacesTheLink() throws IOException {
        ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        socket(sessionTarget());
        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);

        Files.delete(sessionTarget());
        socket(sessionTarget());
        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);

        assertEquals(inodeOf(sessionTarget()), inodeOf(ownLink("isx")));
        assertEquals(inodeOf(sessionTarget()), inodeOf(symlink()));
    }

    /** During a shell, a session the guest makes is linked and one that ends is dropped, with no other isx call. */
    @Test
    void theWatchLinksASessionMadeDuringAnAttach() throws Exception {
        watchLinksAndDrops(false);
    }

    /** The same where no watch can be registered: the bounded poll. */
    @Test
    void thePollLinksAndDropsWithoutAWatch() throws Exception {
        watchLinksAndDrops(true);
    }

    private void watchLinksAndDrops(boolean poll) throws Exception {
        ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        try (var watch = ZmxSocketForward.watch(InstanceName.of(NAME), dirs, java.time.Duration.ofMillis(10),
                java.time.Duration.ofMillis(20), poll)) {
            // The watch registers on its own thread; a socket made before it would wait for the next pass
            dev.incusspawn.util.Eventually.await("a session made during the shell is linked", () -> {
                if (!Files.exists(sessionTarget())) socket(sessionTarget());
                return Files.exists(symlink());
            });
            Files.delete(sessionTarget());
            dev.incusspawn.util.Eventually.await("an ended session's link is dropped",
                    () -> !Files.exists(ownLink("isx"), LinkOption.NOFOLLOW_LINKS));
        }
    }

    /** Links an older isx made into the guest's tree are made again the new way, or removed with their instance. */
    @Test
    void migrationRepointsOldLinks() throws IOException {
        Files.createDirectories(containerDir());
        socket(sessionTarget());
        socket(containerDir().resolve("2"));
        var other = Files.createDirectories(dirs.instanceDir("other"));
        socket(other.resolve("isx"));
        Files.createSymbolicLink(symlink(), sessionTarget());
        Files.createSymbolicLink(sessionLink(NAME, "2"), containerDir().resolve("2"));
        Files.createSymbolicLink(zmxDir.resolve("isx-other"), other.resolve("isx"));
        Files.createSymbolicLink(zmxDir.resolve("isx-gone"), dirs.instanceDir("gone").resolve("isx"));
        Files.createSymbolicLink(zmxDir.resolve("isx-legacy"), Path.of("containers", "legacy", "isx"));
        var unrelated = Files.createSymbolicLink(zmxDir.resolve("isx-mine"), Path.of("/somewhere"));

        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);

        assertEquals(ownLink("isx"), Files.readSymbolicLink(symlink()));
        assertEquals(ownLink("2"), Files.readSymbolicLink(sessionLink(NAME, "2")));
        // Not shelled into, and still linked the new way
        assertEquals(dirs.linksDir("other").resolve("isx"), Files.readSymbolicLink(zmxDir.resolve("isx-other")));
        assertEquals(inodeOf(other.resolve("isx")), inodeOf(zmxDir.resolve("isx-other")));
        assertFalse(Files.exists(zmxDir.resolve("isx-gone"), LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(zmxDir.resolve("isx-legacy"), LinkOption.NOFOLLOW_LINKS));
        // Not isx's to judge
        assertTrue(Files.isSymbolicLink(unrelated));
    }

    /** Destroy and rename remove isx's links with the instance's directory. */
    @Test
    void cleanupRemovesTheHardLinks() throws IOException {
        ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        socket(sessionTarget());
        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        assertTrue(Files.exists(ownLink("isx"), LinkOption.NOFOLLOW_LINKS));

        var out = new RecordingOutput();
        ZmxSocketForward.cleanup(InstanceName.of(NAME), dirs, out);

        assertEquals(List.of(), out.warnings());
        assertFalse(Files.exists(dirs.linksDir(NAME), LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(symlink(), LinkOption.NOFOLLOW_LINKS));
    }

    /**
     * Two passes over one instance can overlap, as two shells' watches can: one whose listing
     * missed a session the other just linked leaves that link alone, and drops only the link of
     * a session whose socket is gone.
     */
    @Test
    void aPassThatMissedASessionLeavesAnotherPassesLink() throws IOException {
        ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        socket(containerDir().resolve("work"));
        socket(containerDir().resolve("gone"));
        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        Files.delete(containerDir().resolve("gone"));

        // The end of a pass that listed the directory before either session was there
        ZmxSocketForward.dropStale(zmxDir, NAME, containerDir(), dirs.linksDir(NAME), java.util.Set.of());

        assertEquals(inodeOf(containerDir().resolve("work")), inodeOf(sessionLink(NAME, "work")));
        assertFalse(Files.exists(ownLink("gone"), LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(sessionLink(NAME, "gone"), LinkOption.NOFOLLOW_LINKS));
    }

    /** Sessions pushed out of the bound by ones whose names sort first lose their links: the bound holds across passes. */
    @Test
    void sessionLinksStayBoundedAcrossPasses() throws IOException {
        ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        for (int i = 0; i < ZmxSocketForward.MAX_SESSION_LINKS; i++) socket(containerDir().resolve("s" + i));
        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        for (int i = 0; i < ZmxSocketForward.MAX_SESSION_LINKS; i++) socket(containerDir().resolve("a" + i));

        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);

        try (var links = Files.list(zmxDir); var held = Files.list(dirs.linksDir(NAME))) {
            assertEquals(ZmxSocketForward.MAX_SESSION_LINKS,
                    links.filter(link -> link.getFileName().toString().startsWith("isx-" + NAME + ".")).count());
            assertEquals(ZmxSocketForward.MAX_SESSION_LINKS,
                    held.filter(link -> !link.getFileName().toString().equals("isx")).count());
        }
    }

    /** A stop or restart that fails leaves the instance running, so its links are made again. */
    @Test
    void aFailedStopLinksTheSessionsAgain() throws IOException {
        ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        socket(sessionTarget());
        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);

        assertThrows(IllegalStateException.class, () -> ZmxSocketForward.aroundStop(InstanceName.of(NAME), dirs, () -> {
            assertFalse(Files.exists(ownLink("isx"), LinkOption.NOFOLLOW_LINKS), "linked while it stops");
            throw new IllegalStateException("did not stop in time");
        }));

        assertEquals(inodeOf(sessionTarget()), inodeOf(symlink()));
    }

    /** A stop removes isx's links and leaves the host's dangling, so host zmx makes no session under the name. */
    @Test
    void aStopRemovesTheLinksAndLeavesTheSymlinksDangling() throws IOException {
        ZmxSocketForward.configure(incus, InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);
        socket(sessionTarget());
        socket(containerDir().resolve("work"));
        ZmxSocketForward.ensureSymlink(InstanceName.of(NAME), dirs, RecordingOutput.FAIL_ON_WARN);

        ZmxSocketForward.stopping(NAME, dirs);

        assertFalse(Files.exists(ownLink("isx"), LinkOption.NOFOLLOW_LINKS));
        assertFalse(Files.exists(ownLink("work"), LinkOption.NOFOLLOW_LINKS));
        assertTrue(Files.isSymbolicLink(symlink()));
        assertFalse(Files.exists(symlink()));
    }

    /** A {@code BUILD_SOURCE} stamp as a build that installed zmx writes it. */
    private static final String ZMX_BUILD = "{\"tools\":{\"zmx\":{}}}";

    @Test
    void configureIfShared_containerWithZmx_getsTheDevice() {
        assertTrue(ZmxSocketForward.configureIfShared(incus, InstanceName.of(NAME), MachineType.CONTAINER, ZMX_BUILD,
                dirs, RecordingOutput.FAIL_ON_WARN));
        assertEquals("true", daemon.instance(NAME).path("devices").path(DEVICE).path("shift").asText(""));
    }

    @Test
    void configureIfShared_containerWithoutZmx_getsNoDevice() {
        assertFalse(ZmxSocketForward.configureIfShared(incus, InstanceName.of(NAME), MachineType.CONTAINER, "{\"tools\":{}}",
                dirs, RecordingOutput.FAIL_ON_WARN));
        assertTrue(daemon.instance(NAME).path("devices").path(DEVICE).path("type").asText("").isEmpty());
    }

    /** Incus refuses {@code shift} on a VM's disk, so a VM with zmx must branch and rename without the device. */
    @Test
    void configureIfShared_vmWithZmx_getsNoDevice() {
        var vm = new FakeIncusDaemon().instance("vm-box", "virtual-machine", "Stopped",
                Map.of(Metadata.BUILD_SOURCE, ZMX_BUILD));
        var vmClient = vm.client();
        assertFalse(ZmxSocketForward.configureIfShared(vmClient, InstanceName.of("vm-box"), MachineType.VM, ZMX_BUILD,
                dirs, RecordingOutput.FAIL_ON_WARN));
        // A VM read that, were it a container, both repairs would act on: a device and a withheld stamp
        var device = JqObject.builder(3).put("type", "disk")
                .put("source", dirs.instanceDir("old-name").toString()).put("required", "false").build();
        var read = JqObject.builder(3).put("type", "virtual-machine")
                .put("config", JqObject.builder(1).put(Metadata.ZMX_WITHHELD, "true").build())
                .put("devices", JqObject.builder(1).put(DEVICE, device).build())
                .build();
        ZmxSocketForward.ensureHostDirForStart(vmClient, InstanceName.of("vm-box"), dirs, read, RecordingOutput.FAIL_ON_WARN);
        ZmxSocketForward.remountAfterForeignBoot(vmClient, InstanceName.of("vm-box"), dirs, read, RecordingOutput.FAIL_ON_WARN);
        assertEquals(List.of(), vm.requests());
        assertTrue(vm.instance("vm-box").path("devices").path(DEVICE).path("type").asText("").isEmpty());
        assertFalse(Files.exists(dirs.instances().resolve("vm-box")));
    }
}
