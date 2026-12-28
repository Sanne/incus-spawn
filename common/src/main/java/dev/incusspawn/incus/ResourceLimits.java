package dev.incusspawn.incus;

import dev.incusspawn.util.CpuInfo;
import dev.incusspawn.util.MemorySize;
import dev.incusspawn.util.Subprocess;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Detects host resources and computes adaptive container limits.
 */
public final class ResourceLimits {
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    private ResourceLimits() {}

    /**
     * Reads the actual host CPU count from the OS, bypassing
     * Runtime.availableProcessors() which is capped by
     * -R:ActiveProcessorCount in the native image.
     */
    public static int hostProcessorCount() {
        return CpuInfo.logicalCores();
    }

    /**
     * The host figures a VM's default CPU and memory limits are worked out from. On macOS each is
     * a {@code sysctl} process, so the TUI reads them off its UI thread before its branch dialog
     * opens (#3359).
     *
     * @param cpus {@link #defaultVmCpus()}
     * @param totalMemoryBytes {@link #totalMemoryBytes()}
     */
    public record VmHost(int cpus, long totalMemoryBytes) {
        /** This host's figures, read now. */
        public static VmHost read() {
            return new VmHost(defaultVmCpus(), ResourceLimits.totalMemoryBytes());
        }

        /** {@link #defaultVmMemoryLimit()} on this host. */
        public String memoryLimit() {
            return vmMemoryLimitFor(totalMemoryBytes);
        }

        /** {@link #defaultVmMemoryLimit(long)} on this host. */
        public String memoryLimit(long needBytes) {
            return vmMemoryLimitFor(totalMemoryBytes, needBytes);
        }
    }

    /** The most vCPUs a VM gets by default (#1238, decided by Sanne); {@code --cpu} sets more. */
    static final int VM_CPU_CAP = 8;

    /**
     * Default vCPUs for a VM (#1238, decided by Sanne): every host CPU but two, at most
     * {@value #VM_CPU_CAP}, and on a hybrid host at most its top tier's physical cores; at least
     * 1. A default, not a ceiling: {@code --cpu} sets any count.
     *
     * <p>Firmware and kernel boot time grow with the vCPU count, and a VM gains little from
     * efficiency cores next to its performance ones.
     */
    public static int defaultVmCpus() {
        return vmCpusFor(hostProcessorCount(), CpuInfo.hybridTopTierCores());
    }

    /**
     * {@link #defaultVmCpus()} for a host with {@code logical} CPUs; {@code hybridTopTier} is the
     * top tier's physical cores on a hybrid host, 0 on any other (or one whose tiers are unknown).
     */
    static int vmCpusFor(int logical, int hybridTopTier) {
        int vcpus = Math.min(VM_CPU_CAP, logical - 2);
        if (hybridTopTier > 0) vcpus = Math.min(vcpus, hybridTopTier);
        return Math.max(1, vcpus);
    }

    /**
     * The share a container may use by default of the RAM of the machine it runs on (#3372,
     * decided by Sanne): the host, or on macOS the VM (#3569). A ceiling, not a reservation: it
     * stops one runaway from taking that machine down.
     */
    public static final double CONTAINER_MEMORY_SHARE = 0.8;

    /** The ceiling a container gets when the host's RAM cannot be read. */
    static final String UNKNOWN_HOST_MEMORY_LIMIT = "4GiB";

    /** The {@code limits.memory.swap} key, which Incus reads only for a container. */
    public static final String SWAP_KEY = "limits.memory.swap";

    /**
     * The Incus API extension that lets {@link #SWAP_KEY} take a size. Without it, as in Incus 6.0
     * (Ubuntu 24.04's), the key takes only a boolean, which gives no swap under a hard limit.
     */
    public static final String SWAP_BYTES_EXTENSION = "instance_memory_swap_bytes";

    /**
     * Default {@code limits.memory} for a container: {@value #CONTAINER_MEMORY_SHARE} of the host's
     * RAM, to the MiB. On macOS it is that share as a percentage, which Incus reads against the RAM
     * of the VM it runs in (#3569), so isx needs neither the VM's size nor the Mac's.
     */
    public static String adaptiveMemoryLimit(boolean macOS) {
        return macOS ? Math.round(CONTAINER_MEMORY_SHARE * 100) + "%" : containerMemoryLimitFor(totalMemoryBytes());
    }

    static String containerMemoryLimitFor(long totalBytes) {
        if (totalBytes <= 0) return UNKNOWN_HOST_MEMORY_LIMIT;
        return mibLimit((long) (totalBytes * CONTAINER_MEMORY_SHARE));
    }

    /**
     * {@code limits.memory.swap} for a container given a memory limit (#3372): the host's RAM, or
     * null on a host whose RAM cannot be read. Incus gives a container with a hard memory limit a
     * swap limit of 0 unless this key is a size, which it adds to the ceiling, so the host's own
     * swap is then the real bound.
     *
     * <p>Null on macOS too: the appliance's Incus finds no swap accounting (appliance/DESIGN.md
     * "Expected Console Warnings"), so it refuses a size beside a memory limit, which would fail
     * every branch, and leaves a container without the key free to swap.
     */
    public static String containerSwapLimit() {
        return containerSwapLimit(dev.incusspawn.Platform.isMacOS());
    }

    static String containerSwapLimit(boolean macOS) {
        // The platform first: reading a Mac's RAM forks sysctl, for a value that would not be used
        return macOS ? null : containerSwapLimitFor(totalMemoryBytes());
    }

    static String containerSwapLimitFor(long totalBytes) {
        return totalBytes <= 0 ? null : mibLimit(totalBytes);
    }

    private static final long GIB = MemorySize.GIB;
    static final long VM_MEMORY_CEILING = 16 * GIB;
    static final long VM_MEMORY_FLOOR = 4 * GIB;

    /**
     * The share of the host's RAM that bounds a VM's defaults: the floor on a small host and the
     * raise to its tools' need. A VM's {@code limits.memory} is its RAM size, not a ceiling, so it
     * did not follow the container default to {@value #CONTAINER_MEMORY_SHARE} (#3372).
     */
    public static final double VM_MEMORY_SHARE = 0.6;

    /**
     * Default guest RAM for a VM: 25% of host RAM, capped at 16 GiB, at least 4 GiB (or
     * {@value #VM_MEMORY_SHARE} of host RAM on hosts too small for that).
     *
     * <p>Unlike a container's {@code limits.memory}, which is a cgroup ceiling, a VM's is its RAM
     * size: the guest fills it with page cache, and QEMU keeps whatever the guest touched. The
     * container default ({@link #adaptiveMemoryLimit}) given to every VM overcommits the host
     * as soon as two of them run.
     */
    public static String defaultVmMemoryLimit() {
        return vmMemoryLimitFor(totalMemoryBytes());
    }

    static String vmMemoryLimitFor(long totalBytes) {
        if (totalBytes <= 0) {
            return VM_MEMORY_FLOOR / GIB + "GiB";
        }
        long floor = Math.min(VM_MEMORY_FLOOR, (long) (totalBytes * VM_MEMORY_SHARE));
        long bytes = Math.max(floor, Math.min(VM_MEMORY_CEILING, totalBytes / 4));
        return mibLimit(bytes);
    }

    /** {@code bytes}, rounded down to a whole MiB, as a {@code limits.memory} value. */
    private static String mibLimit(long bytes) {
        long mib = bytes / MemorySize.MIB;
        return mib % 1024 == 0 ? mib / 1024 + "GiB" : mib + "MiB";
    }

    /**
     * Default guest RAM for a VM whose tools are expected to need {@code needBytes} (#2355): the
     * {@linkplain #defaultVmMemoryLimit() default}, or the need rounded up to a whole GiB when that
     * is more, at most {@value #VM_MEMORY_SHARE} of host RAM. A need of 0 or less is no need,
     * and a host whose RAM cannot be read gets no raise.
     */
    public static String defaultVmMemoryLimit(long needBytes) {
        return vmMemoryLimitFor(totalMemoryBytes(), needBytes);
    }

    static String vmMemoryLimitFor(long totalBytes, long needBytes) {
        var standard = vmMemoryLimitFor(totalBytes);
        // On a host whose RAM cannot be read there is no share to cap the raise at: no raise
        if (needBytes <= 0 || totalBytes <= 0) return standard;
        var standardBytes = MemorySize.parse(standard);
        long wanted = Math.min((needBytes + GIB - 1) / GIB * GIB, (long) (totalBytes * VM_MEMORY_SHARE));
        if (wanted <= standardBytes) return standard;
        return mibLimit(wanted);
    }

    /**
     * Default disk limit for containers. This is a ceiling, not an allocation —
     * with COW storage (btrfs/zfs) actual usage is thin-provisioned.
     */
    public static String defaultDiskLimit() {
        return "100GB";
    }

    /** This computer's RAM once read; 0 until then. */
    private static volatile long cachedTotalMemoryBytes;

    /** This computer's RAM, or -1 when it cannot be read, which is not kept: the next call reads again. */
    public static long totalMemoryBytes() {
        dev.incusspawn.graal.RuntimeOnly.requireRuntime("ResourceLimits.totalMemoryBytes()");
        var cached = cachedTotalMemoryBytes;
        if (cached > 0) return cached;
        long total = readTotalMemoryBytes();
        if (total > 0) cachedTotalMemoryBytes = total;
        return total;
    }

    private static long readTotalMemoryBytes() {
        if (dev.incusspawn.Platform.isLinux()) {
            try {
                var meminfo = Files.readString(Path.of("/proc/meminfo"));
                for (var line : meminfo.split("\n")) {
                    if (line.startsWith("MemTotal:")) {
                        var parts = WHITESPACE.split(line.trim());
                        return Long.parseLong(parts[1]) * 1024; // /proc/meminfo is in kB
                    }
                }
            } catch (IOException | NumberFormatException e) {
                // fall through
            }
        }
        if (dev.incusspawn.Platform.isMacOS()
                && Subprocess.probe(List.of("sysctl", "-n", "hw.memsize")).run() instanceof Subprocess.Outcome.Exited e
                && e.code() == 0 && !e.out().stdout().isBlank()) {
            try {
                return Long.parseLong(e.out().stdout().forParsing().strip());
            } catch (NumberFormatException notANumber) {
                // fall through
            }
        }
        return -1;
    }
}
