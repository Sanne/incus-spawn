package dev.incusspawn.vm;

import dev.incusspawn.util.MemorySize;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * How loaded the VM is, as its control agent reports it ({@code load}, #3562). A VM short of memory
 * swaps, and Incus in it is then too slow to answer while nothing is broken: isx says so instead of
 * offering a restart, which would stop every instance (design/macos-and-vms.md "An overloaded VM is
 * not a broken tunnel"). Sizes are in bytes, the swap counters count from the VM's boot, and
 * {@code pressure} is -1 on a kernel that does not report it.
 */
public record VmLoad(boolean serving, double load, double uptime, int cpus, long memTotal, long memAvailable,
                     long swapUsed, long swappedIn, long swappedOut, double pressure, List<Instance> instances) {

    /** An instance, by its cgroup's name, and the memory it holds in RAM and in swap. */
    public record Instance(String name, long bytes) {}

    /** Below this share of the VM's memory available, an Incus that does not answer is taken to be slowed by it. */
    static final double SHORT_AVAILABLE = 0.10;

    /**
     * At this percentage of the time with every task waiting for memory, the VM is short of it
     * whatever is available (the stalls measured on #3565 were at 16% and 35%).
     */
    static final double SHORT_PRESSURE = 10;

    private static final int NAMED_INSTANCES = 3;
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9._-]+");

    /** The agent's reply, or empty for an agent that did not answer or predates the verb. */
    static Optional<VmLoad> parse(Optional<String> reply) {
        if (reply.isEmpty()) return Optional.empty();
        var values = new HashMap<String, String>();
        var instances = new ArrayList<Instance>();
        try {
            for (var line : reply.get().lines().toList()) {
                int eq = line.indexOf('=');
                if (eq < 0) continue;
                var key = line.substring(0, eq);
                var value = line.substring(eq + 1).strip();
                if (!key.equals("instance")) {
                    values.put(key, value);
                    continue;
                }
                int space = value.indexOf(' ');
                if (space < 0 || !NAME.matcher(value.substring(0, space)).matches()) continue;
                instances.add(new Instance(value.substring(0, space), Long.parseLong(value.substring(space + 1))));
            }
            instances.sort(Comparator.comparingLong(Instance::bytes).reversed());
            var load = new VmLoad("1".equals(values.get("serving")), number(values, "load"), number(values, "uptime"),
                    (int) size(values, "cpus"), size(values, "mem_total"), size(values, "mem_available"),
                    size(values, "swap_used"), size(values, "swapped_in"), size(values, "swapped_out"),
                    Double.parseDouble(values.getOrDefault("pressure", "-1")), List.copyOf(instances));
            return load.memTotal() > 0 ? Optional.of(load) : Optional.empty();
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    private static double number(HashMap<String, String> values, String key) {
        return Double.parseDouble(values.getOrDefault(key, "missing"));
    }

    private static long size(HashMap<String, String> values, String key) {
        return Long.parseLong(values.getOrDefault(key, "missing"));
    }

    /** What the agent of the running VM reports, if anything. */
    public static Optional<VmLoad> read() {
        return parse(VmAgentClient.load());
    }

    /**
     * Whether a shortage of memory explains an Incus that is slow or does not answer: never when
     * incusd or the forwarder to it is gone, since neither comes back by waiting.
     */
    public boolean explainsSlowIncus() {
        return serving && (memAvailable < memTotal * SHORT_AVAILABLE || pressure >= SHORT_PRESSURE);
    }

    /** The memory, swap and load, on one line. */
    public String summary() {
        return MemorySize.shown(memAvailable) + " of its " + MemorySize.shown(memTotal) + " of memory is available, "
                + (swapUsed > 0 ? MemorySize.shown(swapUsed) + " is swapped to disk, " : "")
                + String.format(Locale.ROOT, "and its load is %.0f on %d CPUs", load, cpus);
    }

    /** What {@link #explanation} opens with, by which doctor knows it in a connection's diagnosis. */
    public static final String SHORT_OF_MEMORY = "The VM is short of memory, so ";

    /** Why Incus does not answer, and what brings it back, one sentence a line. */
    List<String> explanation() {
        return List.of(SHORT_OF_MEMORY + "Incus is too slow to answer: " + summary() + ".",
                "The instances are still running, and Incus answers again when they need less memory.",
                "'isx doctor' names the instances that use the most.");
    }

    /** How fast the VM swapped since {@code earlier}, or empty when it did not. */
    public Optional<String> swappingSince(VmLoad earlier) {
        double seconds = uptime - earlier.uptime();
        long in = swappedIn - earlier.swappedIn(), out = swappedOut - earlier.swappedOut();
        if (seconds <= 0 || in < 0 || out < 0 || in + out == 0) return Optional.empty();
        return Optional.of(String.format(Locale.ROOT, "It is swapping: %.0f MiB/s in and %.0f MiB/s out.",
                in / seconds / MemorySize.MIB, out / seconds / MemorySize.MIB));
    }

    /** The instances that hold the most memory, or empty when the agent named none. */
    public Optional<String> largestInstances() {
        if (instances.isEmpty()) return Optional.empty();
        return Optional.of("Using the most memory: " + instances.stream().limit(NAMED_INSTANCES)
                .map(i -> i.name() + " (" + MemorySize.shown(i.bytes()) + ")").collect(Collectors.joining(", ")) + ".");
    }
}
