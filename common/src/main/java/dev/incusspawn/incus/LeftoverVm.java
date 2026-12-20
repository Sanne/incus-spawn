package dev.incusspawn.incus;

import dev.incusspawn.Platform;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * A VM process, or a device mount, that Incus left behind for an instance it does not run (#3438).
 *
 * <p>Incus 6.23 has been seen to lose the PID of a VM it was starting and tear the start down
 * around a QEMU that kept running. That process holds the instance's config drive mount
 * ({@code /var/lib/incus/devices/<name>/config.mount}) open, so every later start under that
 * name fails to clean the mount, with "device or resource busy". A build starts every VM under
 * one name, {@code <template>-rebuilding}, so one lost process fails every later build of that
 * template. Only root can signal it, as it runs as {@code nobody}; isx can only name it.
 *
 * @param instance the name the process or the mounts are for
 * @param pids the QEMU processes started for {@code instance}, empty when none runs
 * @param mounts the mount points under {@code instance}'s device directory
 */
public record LeftoverVm(String instance, List<Long> pids, List<String> mounts) {

    /** Where Incus mounts an instance's devices, one directory per instance. */
    public static final String DEVICES_DIR = "/var/lib/incus/devices/";

    /** The command that ends the processes, which needs root. */
    public String killCommand() {
        return "sudo kill " + pids.stream().map(String::valueOf).collect(Collectors.joining(" "));
    }

    /**
     * The command that names whatever holds {@code mount} open, which needs root to see a VM's: the
     * PID of every process whose working directory or an open file lies under it. Never
     * {@code fuser -m}, which names every process on the filesystem the mount's source lies on, the
     * host's root filesystem when the pool is on it, so its {@code -k} would end them all.
     */
    public static String holdersCommand(String mount) {
        return "sudo find /proc/[0-9]*/cwd /proc/[0-9]*/fd -lname \"" + mount + "*\"";
    }

    /**
     * Whether {@code message}, an Incus error, says that the device directory of {@code instance}
     * could not be unmounted because something holds it open.
     */
    public static boolean busyDeviceMount(String message, String instance) {
        return message != null && message.contains(DEVICES_DIR + instance + "/")
                && message.contains("device or resource busy");
    }

    /**
     * What this host shows of Incus's VM processes and device mounts, readable without privilege.
     *
     * @param mounts the mount points under {@link #DEVICES_DIR}, by instance
     * @param qemus the PIDs of the QEMU processes Incus started, by the instance they were started for
     */
    public record Host(Map<String, List<String>> mounts, Map<String, List<Long>> qemus) {

        /** A host where nothing shows, such as a Mac, whose Incus runs inside its own VM. */
        public static final Host NONE = new Host(Map.of(), Map.of());

        /** This host's, or {@link #NONE} off Linux, or when {@code /proc} cannot be read. */
        public static Host read() {
            return Platform.isLinux() ? read(Path.of("/proc")) : NONE;
        }

        static Host read(Path proc) {
            try {
                var mountinfo = proc.resolve("self/mountinfo");
                // Decoded leniently: a mount point elsewhere may hold bytes that are not UTF-8, and a
                // strict read would throw and hide every QEMU and device mount with it
                var lines = Files.isRegularFile(mountinfo)
                        ? new String(Files.readAllBytes(mountinfo), StandardCharsets.UTF_8).lines().toList()
                        : List.<String>of();
                return new Host(deviceMounts(lines), qemuProcesses(proc));
            } catch (IOException | RuntimeException e) {
                return NONE;
            }
        }

        /**
         * The leftovers for each instance {@code notRunning} says Incus does not run, the
         * instances with neither a process nor a mount here never asked about.
         */
        public List<LeftoverVm> leftovers(Predicate<String> notRunning) {
            var names = new TreeSet<String>(mounts.keySet());
            names.addAll(qemus.keySet());
            var found = new ArrayList<LeftoverVm>();
            for (var name : names) {
                // Incus names an instance outside the default project <project>_<name> on disk, and
                // an instance name cannot hold '_': isx works in the default project alone
                if (name.contains("_") || !notRunning.test(name)) continue;
                found.add(new LeftoverVm(name, qemus.getOrDefault(name, List.of()), mounts.getOrDefault(name, List.of())));
            }
            return found;
        }
    }

    /** How long {@link #lasting} waits before it looks again. */
    public static final long SECOND_LOOK_MS = 2_000;

    /**
     * The leftovers {@code host} shows for the instances {@code notRunning} names, those that are
     * still there when both are read again after {@code pauseMs}: Incus mounts a VM's devices and
     * starts its QEMU before it reports the VM running, so one look can catch a start in progress.
     * Pauses only when the first look found something.
     */
    public static List<LeftoverVm> lasting(java.util.function.Supplier<Host> host, Predicate<String> notRunning,
                                           long pauseMs) {
        var first = host.get().leftovers(notRunning);
        if (first.isEmpty()) return first;
        try {
            Thread.sleep(pauseMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return List.of();
        }
        var again = host.get().leftovers(notRunning);
        var lasting = new ArrayList<LeftoverVm>();
        for (var before : first) {
            for (var now : again) {
                if (!now.instance().equals(before.instance())) continue;
                // A process that ended and another that started are not the same leftover
                var pids = now.pids().stream().filter(before.pids()::contains).toList();
                var mounts = now.mounts().stream().filter(before.mounts()::contains).toList();
                if (!pids.isEmpty() || !mounts.isEmpty()) lasting.add(new LeftoverVm(now.instance(), pids, mounts));
            }
        }
        return lasting;
    }

    /** The mount points under {@link #DEVICES_DIR} in {@code mountinfo}, by instance. */
    static Map<String, List<String>> deviceMounts(List<String> mountinfo) {
        var byInstance = new TreeMap<String, List<String>>();
        for (var line : mountinfo) {
            // mountID parentID major:minor root mountpoint options ...
            var fields = line.split(" ");
            if (fields.length < 5) continue;
            var mountPoint = BtrfsSysfs.unescape(fields[4]);
            if (!mountPoint.startsWith(DEVICES_DIR)) continue;
            var rest = mountPoint.substring(DEVICES_DIR.length());
            int slash = rest.indexOf('/');
            var name = slash < 0 ? rest : rest.substring(0, slash);
            if (name.isEmpty()) continue;
            byInstance.computeIfAbsent(name, k -> new ArrayList<>()).add(mountPoint);
        }
        return byInstance;
    }

    /** Every QEMU process Incus started in {@code proc}, by the instance it runs. */
    private static Map<String, List<Long>> qemuProcesses(Path proc) throws IOException {
        var byInstance = new TreeMap<String, List<Long>>();
        try (var entries = Files.list(proc)) {
            for (var dir : (Iterable<Path>) entries::iterator) {
                long pid;
                try {
                    pid = Long.parseLong(dir.getFileName().toString());
                } catch (NumberFormatException notAProcess) {
                    continue;
                }
                byte[] cmdline;
                try {
                    cmdline = Files.readAllBytes(dir.resolve("cmdline"));
                } catch (IOException goneOrHidden) {
                    continue;
                }
                var name = qemuInstance(List.of(new String(cmdline, StandardCharsets.UTF_8).split("\0")));
                if (name != null) byInstance.computeIfAbsent(name, k -> new ArrayList<>()).add(pid);
            }
        }
        byInstance.values().forEach(pids -> pids.sort(null));
        return byInstance;
    }

    /** Where Incus keeps a running VM's files, one directory per instance, named as on disk. */
    static final String RUN_DIR = "/run/incus/";

    /**
     * The instance {@code argv}, a process's arguments, is a QEMU Incus started for, or null when
     * it is not a QEMU Incus started. Incus hands QEMU its configuration as
     * {@code -readconfig /run/incus/<name>/qemu.conf}, whose directory is the instance's name as on
     * disk ({@code <project>_<name>} outside the default project), as its device directory is. A
     * QEMU libvirt or a person started has no such argument and is never counted.
     */
    static String qemuInstance(List<String> argv) {
        if (argv.isEmpty()) return null;
        // A process may set its argv[0] to anything, "/" or "" included, which has no file name
        var program = Path.of(argv.getFirst()).getFileName();
        if (program == null || !program.toString().startsWith("qemu-system")) return null;
        int at = argv.indexOf("-readconfig");
        if (at < 0 || at + 1 >= argv.size()) return null;
        var config = argv.get(at + 1);
        if (!config.startsWith(RUN_DIR)) return null;
        var rest = config.substring(RUN_DIR.length());
        int slash = rest.indexOf('/');
        return slash <= 0 ? null : rest.substring(0, slash);
    }
}
