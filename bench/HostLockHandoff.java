import dev.incusspawn.util.HostLock;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * Measures how long a lock held by one isx process stays free before the next waiting process
 * takes it, the way a fan-out of branches meets the static IP claim's lock.
 *
 * <p>Each round starts {@code procs} processes at one instant; each takes the lock once, holds it
 * for {@code holdMs} and releases it. The gap is the time from one release to the next acquire,
 * on the host's monotonic clock, which every process on Linux shares.
 *
 * <pre>
 * java --class-path common/target/classes:$(cat common/target/bench.classpath) \
 *     bench/HostLockHandoff.java [procs] [rounds] [holdMs]
 * </pre>
 */
public class HostLockHandoff {

    public static void main(String[] args) throws Exception {
        if (args.length > 0 && args[0].equals("child")) {
            child(Path.of(args[1]), Long.parseLong(args[2]), Long.parseLong(args[3]));
            return;
        }
        int procs = args.length > 0 ? Integer.parseInt(args[0]) : 8;
        int rounds = args.length > 1 ? Integer.parseInt(args[1]) : 20;
        long holdMs = args.length > 2 ? Long.parseLong(args[2]) : 12;
        var dir = Files.createTempDirectory("hostlock-bench");
        var lockFile = dir.resolve("bench.lock");
        var java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        var classpath = System.getProperty("java.class.path");
        var source = Path.of(System.getProperty("jdk.launcher.sourcefile",
                "bench/HostLockHandoff.java")).toString();
        var gaps = new ArrayList<Long>();
        var bursts = new ArrayList<Long>();
        for (int r = 0; r < rounds; r++) {
            // Long enough for every JVM to start and be sleeping toward the same instant
            long goAt = System.currentTimeMillis() + 1000 + 250L * procs;
            var children = new ArrayList<Process>();
            for (int p = 0; p < procs; p++) {
                children.add(new ProcessBuilder(java, "--class-path", classpath, source, "child",
                        lockFile.toString(), Long.toString(goAt), Long.toString(holdMs))
                        .redirectError(ProcessBuilder.Redirect.INHERIT).start());
            }
            var spans = new ArrayList<long[]>();
            for (var child : children) {
                var line = new String(child.getInputStream().readAllBytes()).trim();
                if (child.waitFor() != 0) throw new IllegalStateException("child failed: " + line);
                var parts = line.split(" ");
                spans.add(new long[] {Long.parseLong(parts[0]), Long.parseLong(parts[1])});
            }
            spans.sort((a, b) -> Long.compare(a[0], b[0]));
            for (int i = 1; i < spans.size(); i++) gaps.add(spans.get(i)[0] - spans.get(i - 1)[1]);
            bursts.add(spans.getLast()[1] - spans.getFirst()[0]);
        }
        gaps.sort(null);
        bursts.sort(null);
        System.out.printf("procs=%d rounds=%d hold=%dms handoffs=%d%n", procs, rounds, holdMs, gaps.size());
        System.out.printf("handoff gap ms: median %.2f  p90 %.2f  max %.2f  mean %.2f%n",
                ms(pct(gaps, 50)), ms(pct(gaps, 90)), ms(gaps.getLast()),
                ms((long) gaps.stream().mapToLong(Long::longValue).average().orElse(0)));
        System.out.printf("burst ms (first acquire to last release): median %.1f  max %.1f  ideal %d%n",
                ms(pct(bursts, 50)), ms(bursts.getLast()), procs * holdMs);
    }

    private static void child(Path lockFile, long goAt, long holdMs) throws Exception {
        long wait = goAt - System.currentTimeMillis();
        if (wait > 0) Thread.sleep(wait);
        long acquired;
        long released;
        try (var lock = HostLock.acquire(lockFile, "benchmarking", s -> {})) {
            acquired = System.nanoTime();
            Thread.sleep(holdMs);
            released = System.nanoTime();
        }
        System.out.println(acquired + " " + released);
    }

    private static long pct(List<Long> sorted, int p) {
        return sorted.get(Math.min(sorted.size() - 1, sorted.size() * p / 100));
    }

    private static double ms(long nanos) {
        return nanos / 1_000_000.0;
    }
}
