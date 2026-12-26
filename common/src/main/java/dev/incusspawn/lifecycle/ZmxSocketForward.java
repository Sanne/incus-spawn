package dev.incusspawn.lifecycle;

import dev.incusspawn.incus.HostShare;
import dev.incusspawn.util.HostFile;
import io.hyperfoil.tools.jjq.value.JqValue;
import dev.incusspawn.config.BuildSource;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.InstanceUpdate;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.incus.ShellSession;
import dev.incusspawn.Environment;
import dev.incusspawn.FileTrees;
import dev.incusspawn.OwnDirectory;
import dev.incusspawn.Platform;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Output;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.Callable;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;
import static dev.incusspawn.util.TerminalText.literal;

/**
 * Shares the container's zmx socket directory with the host via an Incus
 * disk device, so host-side {@code zmx list}, {@code zmx attach}, etc.
 * work natively against container sessions.
 *
 * <p>Each instance's directory, {@code ~/.local/state/incus-spawn/zmx/<name>},
 * is bind-mounted at the guest's {@code ~/.zmx}: its sockets and the logs zmx
 * keeps beside them appear on the host immediately, and the tree is the
 * user's alone.  The host zmx dir, which can be a {@code /tmp/zmx-<uid>}
 * another user made first, holds only a link named {@code isx-<container>}
 * to the container's {@code isx} session socket, so it shows up in
 * {@code zmx list} (#1821), and one named {@code isx-<container>.<session>}
 * to each other session the container has (#2059).</p>
 */
public final class ZmxSocketForward {

    private ZmxSocketForward() {}

    static final String DEVICE_NAME = "zmx-sockets";
    private static final String CONTAINER_ZMX_DIR = "/home/agentuser/.zmx";
    private static final String SYMLINK_PREFIX = "isx-";
    /** Between the instance and a session in a link's name: no instance name has a dot (#2059). */
    private static final String SESSION_SEPARATOR = ".";
    /** The session every shell enters by default, linked as {@code isx-<name>}. */
    private static final String DEFAULT_SESSION = "isx";
    /** The most sessions of one instance linked: the guest makes them, so it must not fill the host dir. */
    static final int MAX_SESSION_LINKS = 64;
    private static final int S_IFMT = 0170000;
    private static final int S_IFSOCK = 0140000;
    /** In the instances' directory; no instance name starts with a dot, so none is this one. */
    static final String LINKS_DIR = ".links";
    private static final Set<PosixFilePermission> OWNER_ONLY = PosixFilePermissions.fromString("rwx------");

    /**
     * Where the instances' zmx directories live ({@code instances}), the host
     * zmx dir their links go in ({@code zmx}), and the uid both must belong to.
     */
    record HostDirs(Path instances, Path zmx, Callable<Integer> processUid) {
        static HostDirs of(Path zmx) {
            return new HostDirs(instancesDir(), zmx, OwnDirectory::processUid);
        }

        /** The instance's own directory: the device's source. */
        Path instanceDir(String name) {
            return instances.toAbsolutePath().resolve(name);
        }

        /** Where isx keeps its hard links to the guests' sockets: beside every guest's tree, in none (#1832). */
        Path linksRoot() {
            return instances.toAbsolutePath().resolve(LINKS_DIR);
        }

        /** The instance's hard links, one per session socket isx checked. */
        Path linksDir(String name) {
            return linksRoot().resolve(name);
        }
    }

    /**
     * Resolve the host zmx socket directory using the same priority as zmx
     * itself: {@code ZMX_DIR} > {@code XDG_RUNTIME_DIR/zmx} >
     * {@code TMPDIR/zmx-<uid>} > {@code /tmp/zmx-<uid>}.
     */
    static Path hostZmxDir() {
        return hostZmxDir(System::getenv, InstanceLifecycle::getUid);
    }

    static Path hostZmxDir(UnaryOperator<String> env, Supplier<String> uid) {
        var zmxDir = env.apply("ZMX_DIR");
        if (zmxDir != null && !zmxDir.isBlank()) return Path.of(zmxDir);
        var xdgRuntime = env.apply("XDG_RUNTIME_DIR");
        if (xdgRuntime != null && !xdgRuntime.isBlank()) return Path.of(xdgRuntime, "zmx");
        var tmpdir = env.apply("TMPDIR");
        if (tmpdir != null && !tmpdir.isBlank()) return Path.of(tmpdir, "zmx-" + uid.get());
        return Path.of("/tmp", "zmx-" + uid.get());
    }

    /**
     * The host zmx dir where isx shares zmx sockets, or null on macOS, which
     * shares none.  The platform is checked first because resolving the dir
     * on macOS forks {@code id -u} on the {@code TMPDIR} and {@code /tmp}
     * fallbacks (Linux reads {@code /proc/self/status}), and macOS sets
     * {@code TMPDIR} without {@code XDG_RUNTIME_DIR}: every shell would pay
     * for a process it has no use for.
     */
    private static Path sharedHostZmxDir() {
        return sharedHostZmxDir(Platform.isMacOS(), ZmxSocketForward::hostZmxDir);
    }

    static Path sharedHostZmxDir(boolean macOS, Supplier<Path> hostZmxDir) {
        return macOS ? null : hostZmxDir.get();
    }

    /** Where the instances' zmx directories live on the host: what {@link #mountedDirs} names lies under it. */
    public static Path instancesDir() {
        return Environment.vmStateDir().resolve("zmx");
    }

    /**
     * The host directory each instance of {@code instances} (a listing with config and devices)
     * has mounted as its zmx sessions, by name: every instance not stopped that has the device.
     * Deleting one leaves the guest's {@code ~/.zmx} on a deleted directory, and its shells hang
     * until it restarts (#2926).
     */
    public static Map<String, Path> mountedDirs(JqValue instances) {
        var mounted = new TreeMap<String, Path>();
        for (var instance : instances.asList()) {
            if ("Stopped".equals(instance.path("status").asText(""))) continue;
            var source = instance.path("devices").path(DEVICE_NAME).path("source").asText("");
            if (!source.isEmpty()) mounted.put(instance.path("name").asText(""), Path.of(source));
        }
        return mounted;
    }

    /** Where isx keeps its links to the sessions of {@code name} on the host: under {@link #instancesDir}. */
    public static Path linksDir(String name) {
        return instancesDir().resolve(LINKS_DIR).resolve(name);
    }

    public static boolean isZmxInstalled(String buildSourceJson) {
        return BuildSource.installs(buildSourceJson, "zmx");
    }

    /**
     * {@link #configure} for a new or renamed instance, when it is a container
     * whose build installed zmx. A VM never gets the device: its {@code shift}
     * is a container-only feature in Incus, and a host Unix socket cannot be
     * shared over a VM's virtiofs mount.
     */
    public static void configureIfShared(IncusClient incus, InstanceName name, MachineType machineType,
                                         String buildSourceJson, Output out) {
        var zmxDir = sharedHostZmxDir();
        if (zmxDir != null) configureIfShared(incus, name, machineType, buildSourceJson, HostDirs.of(zmxDir), out);
    }

    /** Whether the device was added. */
    static boolean configureIfShared(IncusClient incus, InstanceName name, MachineType machineType,
                                     String buildSourceJson, HostDirs dirs, Output out) {
        if (machineType != MachineType.CONTAINER || !isZmxInstalled(buildSourceJson)) return false;
        return configure(incus, name, dirs, out);
    }

    /**
     * {@link #configureIfShared} for a new branch, into {@code update}, its one write (#3375).
     *
     * @return what to do once the write is made: link the device's directory or say why there is
     *         none; null when the branch gets no device
     */
    static Runnable planIfShared(InstanceName name, MachineType machineType, String buildSourceJson, InstanceUpdate update) {
        var zmxDir = sharedHostZmxDir();
        return zmxDir == null ? null : planIfShared(name, machineType, buildSourceJson, HostDirs.of(zmxDir), update);
    }

    static Runnable planIfShared(InstanceName name, MachineType machineType, String buildSourceJson, HostDirs dirs,
                                 InstanceUpdate update) {
        if (machineType != MachineType.CONTAINER || !isZmxInstalled(buildSourceJson)) return null;
        int uid;
        Path instanceDir;
        try {
            uid = dirs.processUid().call();
            instanceDir = ownInstanceDir(dirs, name.value(), uid);
        } catch (Exception e) {
            // Fails closed: a guest's sessions go nowhere others can reach
            update.removeDevice(DEVICE_NAME).config(Metadata.ZMX_WITHHELD, "true");
            return () -> warnNotShared(name, e, BuildOutput.bound());
        }
        update.unset(Metadata.ZMX_WITHHELD).replaceDevice(DEVICE_NAME, OWN_DIRECTORY, device(instanceDir));
        return () -> {
            // Quiet: the shell that follows warns of a link it cannot make (ensureSymlink)
            try {
                link(dirs, name.value(), instanceDir, uid, true);
            } catch (IOException ignored) {
            }
        };
    }

    /**
     * Configure a disk device that shares the instance's own host directory
     * at the container's zmx socket path, and link it from the host zmx dir
     * so the default {@code isx} session is visible to host zmx.
     *
     * <p>When that directory is not the user's alone, the instance gets no
     * device, is stamped {@link Metadata#ZMX_WITHHELD} so a later start tries
     * again, and {@code out} is told why.  Returns whether the device was added.</p>
     */
    static boolean configure(IncusClient incus, InstanceName name, HostDirs dirs, Output out) {
        return configure(incus, name, dirs, false, out);
    }

    /** {@code withheld}: the instance already has no device and the stamp, so a refusal writes nothing. */
    private static boolean configure(IncusClient incus, InstanceName name, HostDirs dirs, boolean withheld, Output out) {
        int uid;
        Path instanceDir;
        try {
            uid = dirs.processUid().call();
            instanceDir = ownInstanceDir(dirs, name.value(), uid);
        } catch (Exception e) {
            // Said first, so a failed write below still leaves why
            warnNotShared(name, e, out);
            // Fails closed: a guest's sessions go nowhere others can reach
            if (!withheld) {
                incus.updateFresh(name.value(), new InstanceUpdate().removeDevice(DEVICE_NAME)
                        .config(Metadata.ZMX_WITHHELD, "true"));
            }
            return false;
        }

        // One write: the device whole, and the stamp of an earlier refusal gone
        incus.updateFresh(name.value(), new InstanceUpdate().unset(Metadata.ZMX_WITHHELD).replaceDevice(DEVICE_NAME, OWN_DIRECTORY, device(instanceDir)));

        // Quiet: the shell that follows warns of a link it cannot make (ensureSymlink)
        try {
            link(dirs, name.value(), instanceDir, uid, true);
        } catch (IOException ignored) {
        }
        return true;
    }

    private static final HostShare OWN_DIRECTORY = HostShare.withAny("a directory made for this instance alone");

    /** The device that shares {@code instanceDir} at the container's zmx socket path. */
    private static Map<String, String> device(Path instanceDir) {
        return Map.of(
                "type", "disk",
                "source", instanceDir.toString(),
                "path", CONTAINER_ZMX_DIR,
                // isx recreates a missing source before its own starts, and a
                // start that bypasses isx (plain `incus start`, boot.autostart)
                // must not fail on one either (#1044)
                "required", "false",
                // Linux only, where every container mount is shifted
                "shift", "true");
    }

    private static void warnNotShared(InstanceName name, Exception e, Output out) {
        var why = e instanceof OwnDirectory.NotOwn ? "its directory " + e.getMessage()
                : "could not make its directory: " + e;
        out.warn(format("The zmx sessions of %s are not shared with the host: %s", name, lines(why)),
                "isx keeps them only in a directory that only you can change.",
                "Once that is fixed, its next start through isx shares them.");
    }

    /**
     * The instance's directory, made {@code 0700} where missing, and checked
     * to be the user's alone, as is the directory that holds it.
     */
    private static Path ownInstanceDir(HostDirs dirs, String name, int uid) throws IOException {
        var dir = dirs.instanceDir(name);
        Files.createDirectories(dir.getParent().getParent());
        createPrivate(dir.getParent());
        createPrivate(dir);
        secureInstanceDir(dir, uid);
        return dir;
    }

    /**
     * That the instance's directory and the one holding it are the user's
     * alone, making the one holding it {@code 0700} again if it was opened
     * up, wherever this runs: adding the device, every start, every shell.  The guest owns its own directory through the shifted
     * mount and can open that to anyone, so {@code zmx/} is what keeps
     * other users out of its sessions and logs.
     */
    private static void secureInstanceDir(Path dir, int uid) throws IOException {
        var instances = dir.getParent();
        // A user-private group (gid == uid) may write, as umask 002 lets it;
        // for zmx/ that only spares a refusal, as it is closed right after
        OwnDirectory.require(instances, uid, uid, "isx");
        closeToOthers(instances);
        OwnDirectory.require(dir, uid, uid, "isx");
    }

    /** {@code dir}, just found to be a real directory of the user's, made {@code 0700} if group or others have any access. */
    private static void closeToOthers(Path dir) throws IOException {
        var view = Files.getFileAttributeView(dir, PosixFileAttributeView.class, LinkOption.NOFOLLOW_LINKS);
        if (view == null) return;
        if (!view.readAttributes().permissions().equals(OWNER_ONLY)) view.setPermissions(OWNER_ONLY);
    }

    /**
     * {@code dir} as a new directory only its owner can enter; an existing path is left to the
     * check that follows.  Returns whether it was made.
     */
    private static boolean createPrivate(Path dir) throws IOException {
        try {
            Files.createDirectory(dir, PosixFilePermissions.asFileAttribute(OWNER_ONLY));
            return true;
        } catch (FileAlreadyExistsException checkedNext) {
            return false;
        }
    }

    /**
     * Restore the host side of the {@code zmx-sockets} device before start.
     *
     * <p>A rename, an {@code isx clean state}, or a device from before
     * #1821, which pointed into the host zmx dir, leaves the device pointing
     * at a directory that is gone or not the instance's own.  Incus would
     * then refuse to start it with {@code Missing source path}, or mount
     * whatever is there.  A device withheld by an earlier start is added
     * once the directory is the user's alone again.</p>
     *
     * <p>Costs a few stats while the directory is right, and no Incus
     * request; the repair reuses {@link #configure}.</p>
     *
     * @param instanceMetadata the instance as fetched by
     *        {@link IncusClient#instanceMetadata} — shared with the other
     *        pre-start repairs so a start pays for only one round-trip
     */
    public static void ensureHostDirForStart(IncusClient incus, InstanceName name,
                                             JqValue instanceMetadata, Output out) {
        var zmxDir = sharedHostZmxDir();
        if (zmxDir != null) ensureHostDirForStart(incus, name, HostDirs.of(zmxDir), instanceMetadata, out);
    }

    static void ensureHostDirForStart(IncusClient incus, InstanceName name, HostDirs dirs,
                                      JqValue instanceMetadata, Output out) {
        if (IncusClient.machineType(instanceMetadata) != MachineType.CONTAINER) return;
        var device = instanceMetadata.path("devices").path(DEVICE_NAME);
        var source = device.path("source").asText("");
        if (source.isEmpty()) {
            if (instanceMetadata.path("config").path(Metadata.ZMX_WITHHELD).asText("").isEmpty()) return;
            configure(incus, name, dirs, true, out);
            return;
        }

        // Healthy only if the device points at this name's directory and that
        // directory is there and still the user's alone: a source left over
        // from a rename can still exist (it may belong to another instance by
        // now), and the right directory can exist while the device points
        // elsewhere.  A device added before it was optional (#1044) is
        // upgraded too.  Anything else is handed to configure(), which is
        // idempotent and withholds the device from a directory others can change.
        var instanceDir = dirs.instanceDir(name.value());
        var optional = "false".equals(device.path("required").asText(""));
        if (optional && source.equals(instanceDir.toString())) {
            try {
                secureInstanceDir(instanceDir, dirs.processUid().call());
                return;
            } catch (Exception missingOrNotOwn) {
                // configure() makes it, or checks again and says why
            }
        }

        configure(incus, name, dirs, out);
    }

    /**
     * Mount the {@code zmx-sockets} device again in a running container that booted without isx
     * (#2915): a host reboot whose {@code boot.autostart} brought it up, say.  Its guest may hold
     * the mount over a directory the host lost, which a guest sees as a directory with no links,
     * and zmx then hangs every shell without a word.  The host directory is made again where it
     * is missing, and the device is taken off and put back, since Incus leaves a device whose
     * config did not change mounted as it was: replacing it alone would mount nothing.
     *
     * <p>The removal stamps {@link Metadata#ZMX_WITHHELD}, which the add clears, so a failed add
     * leaves the instance for its next start through isx to share again
     * ({@link #ensureHostDirForStart}).  An instance without the device is left alone.</p>
     *
     * @param instanceMetadata the instance as already read
     */
    public static void remountAfterForeignBoot(IncusClient incus, InstanceName name,
                                               JqValue instanceMetadata, Output out) {
        var zmxDir = sharedHostZmxDir();
        if (zmxDir != null) remountAfterForeignBoot(incus, name, HostDirs.of(zmxDir), instanceMetadata, out);
    }

    static void remountAfterForeignBoot(IncusClient incus, InstanceName name, HostDirs dirs,
                                        JqValue instanceMetadata, Output out) {
        if (IncusClient.machineType(instanceMetadata) != MachineType.CONTAINER) return;
        if (instanceMetadata.path("devices").path(DEVICE_NAME).path("source").asText("").isEmpty()) return;
        incus.updateFresh(name.value(), new InstanceUpdate().removeDevice(DEVICE_NAME).config(Metadata.ZMX_WITHHELD, "true"));
        // Withheld already: a directory refused now costs no second write
        configure(incus, name, dirs, true, out);
    }

    /**
     * (Re-)create the link from the host zmx dir to the container's
     * {@code isx} session socket, for an instance that shares its sessions.
     * Cheap — no API calls.  Warns when the host zmx dir is not the user's
     * alone: the link is not made there, and host zmx cannot see the instance.
     */
    public static void ensureSymlink(InstanceName name, Output out) {
        var zmxDir = sharedHostZmxDir();
        if (zmxDir != null) ensureSymlink(name, HostDirs.of(zmxDir), out);
    }

    /**
     * Open the interactive shell into {@code name}, keeping host zmx's links to its sessions
     * current while it runs and once it returns.  Every shell isx opens goes through here
     * ({@code ZmxShellGateTest}): a shell's own zmx session is made or replaced by the shell, and
     * a shell opened any other way leaves host zmx with no link to it, or a link to the session
     * it replaced.
     *
     * <p>While the shell runs, a watch on the instance's directory (inotify on Linux) brings the
     * session the shell makes (the first after a boot, or after {@code exit}) into host zmx at
     * once, and drops the link of one that ends.  The guest causes those events, so the watch
     * makes at most one pass over the links every {@link #WATCH_PAUSE}; where it cannot be
     * registered, a pass runs every {@link #POLL_PAUSE} instead.  It runs on a virtual thread of
     * its own, so the shell waits for none of it.  One quiet pass follows the shell, for a session
     * it made or ended (#2059): the shell's preparation already said whatever is wrong.</p>
     *
     * @return the entry of the bar's menu the person left the session through, or null
     */
    public static dev.incusspawn.incus.ShellStatusBar.Leave interactiveShell(IncusClient incus, InstanceName name, String user,
                                        IncusClient.ShellPrep prep, dev.incusspawn.tool.ShellMenu menu) {
        var through = new java.util.concurrent.atomic.AtomicReference<dev.incusspawn.incus.ShellStatusBar.Leave>();
        Runnable shell = () -> through.set(incus.interactiveShell(name.value(), user, prep, menu));
        var zmxDir = sharedHostZmxDir();
        if (zmxDir == null) {
            shell.run();
        } else {
            watched(name, HostDirs.of(zmxDir), shell);
        }
        return through.get();
    }

    /** {@code shell} with the instance's links kept current while it runs and once it returns. */
    static void watched(InstanceName name, HostDirs dirs, Runnable shell) {
        try (var watch = watch(name, dirs, WATCH_PAUSE, POLL_PAUSE, false)) {
            shell.run();
        } finally {
            ensureSymlink(name, dirs, Output.diagnosticsTo(said -> { }));
        }
    }

    /** The least time between two passes of the watch during a shell. */
    static final java.time.Duration WATCH_PAUSE = java.time.Duration.ofMillis(250);
    /** Between two passes during a shell where no watch could be registered. */
    static final java.time.Duration POLL_PAUSE = java.time.Duration.ofSeconds(2);

    /** {@code poll}: a seam for tests, which take the fallback without a watch that fails. */
    static Watch watch(InstanceName name, HostDirs dirs, java.time.Duration pause, java.time.Duration pollPause, boolean poll) {
        var watch = new Watch();
        watch.thread = Thread.ofVirtual().name("zmx-links-" + name).start(() -> watch.run(name, dirs, pause, pollPause, poll));
        return watch;
    }

    /** A running watch of an instance's sessions, during a shell. */
    static final class Watch implements AutoCloseable {

        private volatile boolean closed;
        private volatile java.nio.file.WatchService service;
        private Thread thread;

        private Watch() {}

        private void run(InstanceName name, HostDirs dirs, java.time.Duration pause, java.time.Duration pollPause, boolean poll) {
            var dir = dirs.instanceDir(name.value());
            // One stat for an instance that shares no sessions
            if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return;
            Runnable pass = () -> ensureSymlink(name, dirs, false, Output.diagnosticsTo(said -> { }));
            if (!poll) {
                try (var watcher = dir.getFileSystem().newWatchService()) {
                    service = watcher;
                    if (closed) return;
                    dir.register(watcher, java.nio.file.StandardWatchEventKinds.ENTRY_CREATE,
                            java.nio.file.StandardWatchEventKinds.ENTRY_DELETE);
                    // What changed between the shell's own pass and the registration
                    pass.run();
                    while (!closed) {
                        var key = watcher.take();
                        // What else the guest does meanwhile joins this pass
                        Thread.sleep(pause);
                        key.pollEvents();
                        // Its one directory: a key left invalid by its removal ends the watch
                        if (!key.reset()) return;
                        if (!closed) pass.run();
                    }
                    return;
                } catch (java.nio.file.ClosedWatchServiceException | InterruptedException closing) {
                    return;
                } catch (IOException | RuntimeException noWatch) {
                    // Polled instead, below
                }
            }
            try {
                while (!closed) {
                    Thread.sleep(pollPause);
                    if (!closed) pass.run();
                }
            } catch (InterruptedException closing) {
            }
        }

        /** Stop watching, once any pass under way has ended. */
        @Override
        public void close() {
            closed = true;
            if (thread == null) return;
            var watcher = service;
            if (watcher != null) {
                try {
                    watcher.close();
                } catch (IOException ignored) {
                }
            }
            thread.interrupt();
            try {
                thread.join(1000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Before a stop or restart isx makes: the guest's sessions end with it, so isx's links to
     * them go, and host zmx finds its links dangling rather than at a dead socket, which it would
     * replace with a session of the host's under the instance's name.  The next shell links
     * whatever sessions the instance has then.
     */
    public static void stopping(String name) {
        var zmxDir = sharedHostZmxDir();
        if (zmxDir != null) stopping(name, HostDirs.of(zmxDir));
    }

    /**
     * {@code stop}, a stop or restart of the instance, after {@link #stopping}: when it throws, the
     * instance may well still run, so its links are made again before the exception goes on.
     */
    public static void aroundStop(InstanceName name, Runnable stop) {
        var zmxDir = sharedHostZmxDir();
        if (zmxDir == null) {
            stop.run();
        } else {
            aroundStop(name, HostDirs.of(zmxDir), stop);
        }
    }

    static void aroundStop(InstanceName name, HostDirs dirs, Runnable stop) {
        stopping(name.value(), dirs);
        try {
            stop.run();
        } catch (RuntimeException | Error e) {
            ensureSymlink(name, dirs, Output.diagnosticsTo(said -> { }));
            throw e;
        }
    }

    static void stopping(String name, HostDirs dirs) {
        var links = dirs.linksDir(name);
        // One stat for an instance with no links
        if (!Files.isDirectory(links, LinkOption.NOFOLLOW_LINKS)) return;
        try (var held = Files.newDirectoryStream(links)) {
            for (var link : held) deleteQuietly(link);
        } catch (IOException | RuntimeException unread) {
            // Its next shell drops whatever is dead
        }
    }

    static void ensureSymlink(InstanceName name, HostDirs dirs, Output out) {
        ensureSymlink(name, dirs, true, out);
    }

    /**
     * {@code recheck}: whether a link isx already holds is asked again whether anything still
     * listens on it.  The watch's own passes do not ask: each connection is a client connecting
     * and leaving in the session's own log, and the watch would make one a pass, every pass.
     */
    private static void ensureSymlink(InstanceName name, HostDirs dirs, boolean recheck, Output out) {
        var instanceDir = dirs.instanceDir(name.value());
        // One stat for an instance that shares no sessions
        if (!Files.isDirectory(instanceDir, LinkOption.NOFOLLOW_LINKS)) return;
        int uid;
        try {
            uid = dirs.processUid().call();
            // Not into a directory others can change: its start withheld the device and said so
            secureInstanceDir(instanceDir, uid);
        } catch (Exception withheld) {
            return;
        }
        try {
            link(dirs, name.value(), instanceDir, uid, recheck);
        } catch (OwnDirectory.NotOwn e) {
            out.warn(format("zmx on the host cannot see the sessions of %s: its directory %s", name, lines(e.getMessage())),
                    literal("isx links them only into a directory that only you can change."),
                    format("Set ZMX_DIR to a directory of your own, or remove %s if it is not yours.", line(dirs.zmx())));
        } catch (Exception ignored) {
        }
    }

    /**
     * Link {@code isx-<name>} in the host zmx dir to isx's own link of the instance's default
     * session, by absolute path, making the dir {@code 0700} where missing, and every other session
     * the instance has as {@code isx-<name>.<session>} (#2059).  Only in a dir that is the user's
     * alone: anyone else could swap the link.
     *
     * <p>No host link resolves through the guest's tree, which the guest can change at any time
     * (#1832): each one points into {@code <instances>/.links/<name>/}, where isx keeps a hard
     * link to each socket it checked ({@link #syncSession}).</p>
     */
    private static void link(HostDirs dirs, String name, Path instanceDir, int uid, boolean recheck) throws IOException {
        var zmxDir = dirs.zmx();
        var dir = ownDir(zmxDir, uid);
        if (dir == null) {
            if (zmxDir.getParent() != null) Files.createDirectories(zmxDir.getParent());
            createPrivate(zmxDir);
            dir = ownDir(zmxDir, uid);
            if (dir == null) return;
        }
        var root = dirs.linksRoot();
        if (createPrivate(root) && !sweepOldLinks(dir, dirs, uid)) {
            // Unread: removed again, so the next link sweeps rather than leaving old links for good
            deleteQuietly(root);
        }
        linkInstance(dir, dirs, name, instanceDir, uid, recheck);
    }

    /** {@link #link} once the host zmx dir is the user's real {@code dir} and {@code .links} exists. */
    private static void linkInstance(Path dir, HostDirs dirs, String name, Path instanceDir, int uid,
                                     boolean recheck) throws IOException {
        var root = dirs.linksRoot();
        requirePrivate(root, uid);
        var links = dirs.linksDir(name);
        createPrivate(links);
        requirePrivate(links, uid);
        syncSession(instanceDir.resolve(DEFAULT_SESSION), links.resolve(DEFAULT_SESSION), uid, recheck);
        // Made even while it dangles: host zmx then refuses the name rather than making a
        // host session under it
        linkTo(dir.resolve(SYMLINK_PREFIX + name), links.resolve(DEFAULT_SESSION));
        linkSessions(dir, name, instanceDir, links, uid, recheck);
    }

    /** {@code dir} as a real directory of the user's alone, closed to others if it was opened up. */
    private static void requirePrivate(Path dir, int uid) throws IOException {
        OwnDirectory.require(dir, uid, uid, "isx");
        closeToOthers(dir);
    }

    /**
     * Make {@code own} isx's hard link to the socket the guest has at {@code guest}, or remove it.
     * Returns whether {@code own} holds a socket afterwards.
     *
     * <p>The check is on isx's own new entry, never the guest's name, which the guest can swap
     * any time after a check: {@code link()} does not follow a final symlink, and an inode's type
     * never changes, so whatever the guest does meanwhile, the new entry is either a socket the
     * guest bound in its own tree, or something isx removes.  The same inode as {@code own}
     * already holds writes nothing while a daemon still listens on it: that is every re-attach.
     * With {@code recheck}, as on every pass but the watch's, a socket nobody serves is removed,
     * so a session whose daemon died unseen (a host reboot, a plain {@code incus stop}) loses its
     * link before and after the next shell.</p>
     */
    static boolean syncSession(Path guest, Path own, int uid, boolean recheck) {
        var seen = attributes(guest);
        if (seen == null || !isSocket(seen)) {
            deleteQuietly(own);
            return false;
        }
        var held = attributes(own);
        if (held != null && isSocket(held) && sameInode(seen, held)) {
            // Written nothing for: the same session, unless its daemon died unseen, as with a host reboot
            if (!recheck || !refused(own)) return true;
            deleteQuietly(own);
            return false;
        }
        // A dot never starts a session's name, so this is no session's entry
        var temp = own.resolveSibling("." + own.getFileName() + "." + Long.toHexString(java.util.concurrent.ThreadLocalRandom.current().nextLong()));
        try {
            Files.createLink(temp, guest);
            var made = attributes(temp);
            if (made == null || !isSocket(made) || !Integer.valueOf(uid).equals(made.get("uid")) || refused(temp)) {
                deleteQuietly(own);
                return false;
            }
            Files.move(temp, own, StandardCopyOption.ATOMIC_MOVE);
            return true;
        } catch (IOException | RuntimeException notLinked) {
            // Gone meanwhile, or another uid's socket that fs.protected_hardlinks refuses
            deleteQuietly(own);
            return false;
        } finally {
            deleteQuietly(temp);
        }
    }

    /**
     * Whether nothing listens on isx's own link {@code own}: a session whose daemon died with the
     * instance's last boot leaves its socket behind, and host zmx would replace a link to it with
     * a session of the host's.  Asked of every new link, and of every link on a pass with
     * {@code recheck}, without blocking and without writing to the session: a dead socket refuses
     * at once.  A path too long for a socket address is asked through a short link in a private
     * directory of the probe's own.  Anything but that refusal counts as served.
     */
    private static boolean refused(Path own) {
        var path = own.toAbsolutePath();
        if (path.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length <= SOCKET_PATH_MAX) {
            return refusedAt(path);
        }
        // Past what a socket address holds, as a long instance and session name together are:
        // asked through a short link of isx's own, which connect() follows with no such limit
        Path dir = null;
        try {
            dir = Files.createTempDirectory(shortTempBase(), "isx-", PosixFilePermissions.asFileAttribute(OWNER_ONLY));
            return refusedAt(Files.createSymbolicLink(dir.resolve("s"), path));
        } catch (IOException | RuntimeException unknown) {
            return false;
        } finally {
            if (dir != null) {
                deleteQuietly(dir.resolve("s"));
                deleteQuietly(dir);
            }
        }
    }

    /** The bytes of a path a Unix socket address holds on Linux: 108, less the closing NUL. */
    static final int SOCKET_PATH_MAX = 107;

    /** A short directory to make the probe's private directory in: the user's runtime dir, else {@code /tmp}. */
    private static Path shortTempBase() {
        var runtime = System.getenv("XDG_RUNTIME_DIR");
        return runtime != null && !runtime.isBlank() && runtime.length() < 40 ? Path.of(runtime) : Path.of("/tmp");
    }

    private static boolean refusedAt(Path path) {
        try (var channel = java.nio.channels.SocketChannel.open(java.net.StandardProtocolFamily.UNIX)) {
            channel.configureBlocking(false);
            channel.connect(java.net.UnixDomainSocketAddress.of(path));
            return false;
        } catch (java.net.ConnectException deadSocket) {
            return true;
        } catch (IOException | RuntimeException unknown) {
            return false;
        }
    }

    /** {@code path}'s own type, inode and owner, never what a link there points to; null when it cannot be read. */
    private static Map<String, Object> attributes(Path path) {
        try {
            return Files.readAttributes(path, "unix:mode,ino,dev,uid", LinkOption.NOFOLLOW_LINKS);
        } catch (IOException | UnsupportedOperationException | IllegalArgumentException e) {
            return null;
        }
    }

    private static boolean isSocket(Map<String, Object> attributes) {
        return attributes.get("mode") instanceof Integer mode && (mode & S_IFMT) == S_IFSOCK;
    }

    private static boolean sameInode(Map<String, Object> a, Map<String, Object> b) {
        return a.get("ino") != null && a.get("ino").equals(b.get("ino")) && a.get("dev") != null && a.get("dev").equals(b.get("dev"));
    }

    /**
     * Once, when {@code .links} is first made: the links an older isx made point into the guest's
     * tree, absolute into {@code <instances>/<name>/} or relative into {@code containers/<name>/}.
     * Each goes, and every instance whose directory is still there is linked again the new way,
     * so an instance nobody shells into again does not keep the old link (#1832).  Returns
     * whether the host zmx dir could be read.
     */
    private static boolean sweepOldLinks(Path dir, HostDirs dirs, int uid) {
        var instances = dirs.instances().toAbsolutePath();
        var legacy = dir.resolve("containers");
        var names = new TreeSet<String>();
        try (var entries = Files.newDirectoryStream(dir, entry -> entry.getFileName().toString().startsWith(SYMLINK_PREFIX))) {
            for (var entry : entries) {
                if (!Files.isSymbolicLink(entry)) continue;
                var target = dir.resolve(Files.readSymbolicLink(entry)).normalize();
                Path base = target.startsWith(instances) ? instances : target.startsWith(legacy) ? legacy : null;
                if (base == null || target.startsWith(dirs.linksRoot())) continue;
                deleteLinkQuietly(entry);
                if (target.getParent() != null && base.equals(target.getParent().getParent())) {
                    names.add(target.getParent().getFileName().toString());
                }
            }
        } catch (IOException | RuntimeException unread) {
            return false;
        }
        for (var name : names) {
            var instanceDir = dirs.instanceDir(name);
            if (!Files.isDirectory(instanceDir, LinkOption.NOFOLLOW_LINKS)) continue;
            try {
                secureInstanceDir(instanceDir, uid);
                linkInstance(dir, dirs, name, instanceDir, uid, true);
            } catch (Exception notLinked) {
                // Its next shell links it, or says why not
            }
        }
        return true;
    }

    /** {@code link} pointing at {@code target}, unless something that is not a link is in its way. */
    private static void linkTo(Path link, Path target) throws IOException {
        var seen = HostFile.look(link);
        if (seen.link()) {
            if (target.equals(Files.readSymbolicLink(link))) return;
            HostFile.delete(link).because(OWN_LINK, seen).ifPresent();
        } else if (seen.present()) {
            return;
        }
        Files.createSymbolicLink(link, target);
    }

    /**
     * Link each session socket in the instance's directory but its default one, and drop the
     * links of sessions that are gone, isx's hard links in {@code links} and the host's links
     * alike.  The guest names these, so only a socket with a name a shell could ask for
     * ({@link ShellSession#NAME}, no dot) is linked, and at most {@link #MAX_SESSION_LINKS} of
     * them.  An instance name has no dot, so {@code isx-<name>.} is this instance's alone:
     * {@code web}'s links are never {@code web-2}'s.
     */
    private static void linkSessions(Path dir, String name, Path instanceDir, Path links, int uid,
                                     boolean recheck) throws IOException {
        var prefix = sessionLinkPrefix(name);
        // Sorted, so the same sessions are linked every time when there are more than the bound
        var live = new TreeSet<String>();
        try (var entries = Files.newDirectoryStream(instanceDir)) {
            for (var entry : entries) {
                var session = entry.getFileName().toString();
                if (DEFAULT_SESSION.equals(session) || !ShellSession.isValidName(session)) continue;
                var seen = attributes(entry);
                if (seen != null && isSocket(seen)) live.add(session);
            }
        }
        while (live.size() > MAX_SESSION_LINKS) live.pollLast();
        var linked = new TreeSet<String>();
        for (var session : live) {
            if (!syncSession(instanceDir.resolve(session), links.resolve(session), uid, recheck)) continue;
            linked.add(session);
            try {
                linkTo(dir.resolve(prefix + session), links.resolve(session));
            } catch (IOException oneLink) {
                // The others are still linked, and stale ones still dropped
            }
        }
        dropStale(dir, name, instanceDir, links, linked);
    }

    /**
     * Drop the links of the instance's sessions other than {@code linked}, isx's own and the
     * host's, unless the guest's socket is still the inode isx holds: then another pass, which saw
     * a session this one's listing missed, linked it meanwhile (two shells, or a watch's pass and
     * the one after its shell), and a dead one is dropped by the next pass that asks.  Only as
     * many are spared as {@link #MAX_SESSION_LINKS} leaves room for beside {@code linked}, the
     * first by name: otherwise a guest that keeps making sessions whose names sort first would
     * have every earlier one stay linked, and the host dir would grow without bound.
     */
    static void dropStale(Path dir, String name, Path instanceDir, Path links, Set<String> linked) throws IOException {
        var prefix = sessionLinkPrefix(name);
        var room = Math.max(0, MAX_SESSION_LINKS - linked.size());
        // A name with a dot is another isx's link being made: it removes its own
        var stale = new TreeSet<String>();
        try (var held = Files.newDirectoryStream(links, entry -> {
            var session = entry.getFileName().toString();
            return !session.startsWith(".") && !DEFAULT_SESSION.equals(session) && !linked.contains(session);
        })) {
            for (var each : held) stale.add(each.getFileName().toString());
        }
        var spared = new TreeSet<String>();
        for (var session : stale) {
            if (spared.size() < room && stillHeld(instanceDir, links, session)) {
                spared.add(session);
            } else {
                deleteQuietly(links.resolve(session));
            }
        }
        try (var hostLinks = Files.newDirectoryStream(dir, entry -> entry.getFileName().toString().startsWith(prefix))) {
            for (var link : hostLinks) {
                var session = link.getFileName().toString().substring(prefix.length());
                if (linked.contains(session) || spared.contains(session) || !Files.isSymbolicLink(link)) continue;
                // Linked by another pass after the listing above, while there is still room
                if (spared.size() < room && stillHeld(instanceDir, links, session)) {
                    spared.add(session);
                } else {
                    deleteLinkQuietly(link);
                }
            }
        }
    }

    /** Whether the guest's {@code session} is a socket at the very inode isx holds a link to. */
    private static boolean stillHeld(Path instanceDir, Path links, String session) {
        if (!ShellSession.isValidName(session)) return false;
        var guest = attributes(instanceDir.resolve(session));
        var held = attributes(links.resolve(session));
        return guest != null && held != null && isSocket(guest) && isSocket(held) && sameInode(guest, held);
    }

    private static String sessionLinkPrefix(String name) {
        return SYMLINK_PREFIX + name + SESSION_SEPARATOR;
    }

    /** Every {@code isx-<name>.<session>} link in {@code dir}: links only, never what they point to. */
    private static void deleteSessionLinks(Path dir, String name) throws IOException {
        var prefix = sessionLinkPrefix(name);
        try (var links = Files.newDirectoryStream(dir, entry -> entry.getFileName().toString().startsWith(prefix))) {
            for (var link : links) {
                deleteLinkQuietly(link);
            }
        }
    }

    /**
     * Remove host-side artifacts after an instance is destroyed: the
     * instance's directory, with the logs zmx keeps there, and the link.
     * The disk device itself is auto-removed by Incus on instance deletion.
     */
    public static void cleanup(InstanceName name, Output out) {
        var zmxDir = sharedHostZmxDir();
        if (zmxDir != null) cleanup(name, HostDirs.of(zmxDir), out);
    }

    static void cleanup(InstanceName name, HostDirs dirs, Output out) {
        var zmxDir = dirs.zmx();
        var link = SYMLINK_PREFIX + name;
        var instanceDir = dirs.instanceDir(name.value());
        var links = dirs.linksDir(name.value());
        // Only a stat each: nothing of this instance's, nothing to check or say
        if (!Files.exists(zmxDir.resolve(link), LinkOption.NOFOLLOW_LINKS)
                && !Files.exists(instanceDir, LinkOption.NOFOLLOW_LINKS)
                && !Files.exists(links, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        // The recursive delete below goes only through directories nobody
        // else can change, so none can be swapped under it
        int uid;
        try {
            uid = dirs.processUid().call();
        } catch (Exception e) {
            // Fails closed: no uid, no walk (id -u would fall back to a guess)
            out.warn(format("The zmx sessions of %s stay on the host: could not read which user isx runs as: %s", name, lines(e.getMessage())));
            return;
        }
        // On the /tmp fallback another user can have made the host zmx dir,
        // or planted links in it.  deleteIfExists removes a link, never what
        // it points to, and in a real dir of the user's nobody else can put
        // a link in its way.
        try {
            if (Files.isDirectory(zmxDir, LinkOption.NOFOLLOW_LINKS) && uid == OwnDirectory.uidOf(zmxDir)) {
                deleteLinkQuietly(zmxDir.resolve(link));
                deleteSessionLinks(zmxDir, name.value());
            } else {
                var dir = ownDir(zmxDir, uid);
                if (dir != null) {
                    deleteLinkQuietly(dir.resolve(link));
                    deleteSessionLinks(dir, name.value());
                }
            }
        } catch (IOException | RuntimeException notOurs) {
            // Not the user's to tidy: the link was never made there
        }
        try {
            if (!Files.exists(instanceDir, LinkOption.NOFOLLOW_LINKS) && !Files.exists(links, LinkOption.NOFOLLOW_LINKS)) return;
            OwnDirectory.require(instanceDir.getParent(), uid, uid, "isx");
        } catch (NoSuchFileException gone) {
            return;
        } catch (OwnDirectory.NotOwn e) {
            // zmx/ gone since the stat above, as by a second cleanup: nothing left to say
            if (!Files.exists(instanceDir.getParent(), LinkOption.NOFOLLOW_LINKS)) return;
            out.warn(format("The zmx sessions of %s stay on the host: their directory %s", name, lines(e.getMessage())),
                    "isx deletes them only through directories that only you can change.");
            return;
        } catch (IOException | RuntimeException e) {
            out.warn(format("The zmx sessions of %s stay on the host: could not check their directory: %s", name, lines(e)));
            return;
        }
        // isx's own hard links go with it, as no guest can reach them
        try {
            HostFile.delete(links).under(dirs.instances()).tree();
        } catch (IOException e) {
            out.warn(format("Could not remove the zmx links of %s, %s: %s", name, line(links), lines(e.getMessage())));
        }
        // zmx keeps its logs/ in the shared dir, so the tree goes, and no
        // symlink a guest left in it is followed (#1772)
        try {
            HostFile.delete(instanceDir).under(dirs.instances()).tree();
        } catch (IOException e) {
            out.warn(format("Could not remove the directory of the zmx sessions of %s, %s: %s", name, line(instanceDir), lines(e.getMessage())),
                    literal("A guest whose user is not yours on the host can leave files you cannot delete."),
                    format("Remove what is left with: sudo rm -r %s", line(instanceDir)));
        }
    }

    /**
     * Deletes an entry isx made, a failure ignored: a hard link in its own links directory, a link
     * it was about to move into place, or the probe's directory. What isx deletes in the zmx
     * directory, which is the person's, goes through {@link #deleteLinkQuietly}.
     */
    private static void deleteQuietly(Path link) {
        HostFile.delete(link).madeHere().quietly();
    }

    /** Why isx deletes an {@code isx-} link in the zmx directory, which is the person's. */
    private static final String OWN_LINK = "it is a link isx made there to an instance's zmx sessions";

    /**
     * Deletes {@code link} in the zmx directory, which is the person's, only while it is a symbolic
     * link, the very one isx looked at: a socket or file of theirs at the name stays. A failure is
     * ignored, as by {@link #deleteQuietly}.
     */
    private static void deleteLinkQuietly(Path link) {
        try {
            var seen = HostFile.look(link);
            if (seen.link()) HostFile.delete(link).because(OWN_LINK, seen).quietly();
        } catch (HostFile.Failure unread) {
            // Its next cleanup tries again
        }
    }

    /**
     * The zmx dir as a real directory that is the user's alone, or null when
     * there is none.  A user's {@code ZMX_DIR} may be a link of their own, to
     * such a directory; a link of anyone else's is refused.
     */
    private static Path ownDir(Path zmxDir, int uid) throws IOException {
        if (!Files.exists(zmxDir, LinkOption.NOFOLLOW_LINKS)) return null;
        var dir = zmxDir;
        if (Files.isSymbolicLink(zmxDir) && uid == OwnDirectory.uidOf(zmxDir)) {
            if (!Files.exists(zmxDir)) return null;
            dir = zmxDir.toRealPath();
        }
        OwnDirectory.require(dir, uid, uid, "isx");
        return dir;
    }
}
