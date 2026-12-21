import dev.incusspawn.util.HostFile;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Measures what a {@code durable()} write of a small host file costs against a
 * {@code remadeWhenLost()} one, the way a new branch's first start writes its {@code known_hosts}
 * pin and its Host block, while the disk is quiet and while something else writes to it.
 *
 * <p>Each sample replaces a file of about 4 KiB, the size of a managed SSH config holding a few
 * dozen Host blocks. The load runs beside the samples on the same file system:
 * <ul>
 *   <li>{@code quiet}: none;</li>
 *   <li>{@code write}: a thread that writes 64 MiB and syncs it, over and over, as a template's
 *       copy or an image import does;</li>
 *   <li>{@code snapshot}: a btrfs subvolume holding 256 MiB snapshotted and deleted in a loop, as
 *       an Incus branch on a btrfs pool does (needs {@code sudo btrfs}, and {@code dir} on btrfs).</li>
 * </ul>
 *
 * <pre>
 * java --class-path common/target/classes:$(cat common/target/bench.classpath) \
 *     bench/HostFileSync.java [dir] [samples]
 * </pre>
 */
public class HostFileSync {

    public static void main(String[] args) throws Exception {
        var base = Path.of(args.length > 0 ? args[0] : System.getProperty("java.io.tmpdir"));
        int samples = args.length > 1 ? Integer.parseInt(args[1]) : 200;
        var dir = Files.createTempDirectory(base, "hostfile-bench");
        var content = "Host isx-bench\n    Hostname 10.0.0.1\n".repeat(110);
        for (var load : List.of("quiet", "write", "snapshot")) {
            var stop = new AtomicBoolean();
            var loader = startLoad(load, dir, stop);
            Thread.sleep(500);
            for (var mode : List.of("durable", "remadeWhenLost")) {
                var file = dir.resolve(mode + ".conf");
                var times = new ArrayList<Long>();
                for (int i = 0; i < samples + 10; i++) {
                    long start = System.nanoTime();
                    var target = HostFile.at(file);
                    (mode.equals("durable") ? target.durable() : target.remadeWhenLost())
                            .notFollowingLinks().ownerOnly().replace(content + i);
                    long took = System.nanoTime() - start;
                    if (i >= 10) times.add(took);
                }
                times.sort(null);
                System.out.printf("%-8s %-15s median %6.2f ms  p90 %6.2f ms  max %6.2f ms%n", load, mode,
                        ms(times.get(times.size() / 2)), ms(times.get(times.size() * 9 / 10)), ms(times.getLast()));
            }
            stop.set(true);
            if (loader != null) loader.join();
        }
        try (var walk = Files.walk(dir)) {
            walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }

    private static double ms(long nanos) {
        return nanos / 1_000_000.0;
    }

    private static Thread startLoad(String load, Path dir, AtomicBoolean stop) throws Exception {
        return switch (load) {
            case "quiet" -> null;
            case "write" -> Thread.ofPlatform().start(() -> {
                var chunk = ByteBuffer.allocateDirect(1 << 20);
                var file = dir.resolve("load.bin");
                try {
                    while (!stop.get()) {
                        try (var ch = FileChannel.open(file, StandardOpenOption.CREATE, StandardOpenOption.WRITE,
                                StandardOpenOption.TRUNCATE_EXISTING)) {
                            for (int i = 0; i < 64 && !stop.get(); i++) {
                                chunk.clear();
                                ch.write(chunk);
                            }
                            ch.force(false);
                        }
                    }
                    Files.deleteIfExists(file);
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            case "snapshot" -> {
                var sv = dir.resolve("sv");
                sudo("btrfs", "subvolume", "create", sv.toString());
                sudo("dd", "if=/dev/urandom", "of=" + sv.resolve("data"), "bs=1M", "count=256", "status=none");
                yield Thread.ofPlatform().start(() -> {
                    try {
                        int n = 0;
                        while (!stop.get()) {
                            var snap = dir.resolve("snap" + n++);
                            sudo("btrfs", "subvolume", "snapshot", sv.toString(), snap.toString());
                            sudo("sh", "-c", "echo x >> " + snap.resolve("data"));
                            sudo("btrfs", "subvolume", "delete", snap.toString());
                        }
                        sudo("btrfs", "subvolume", "delete", sv.toString());
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                });
            }
            default -> throw new IllegalArgumentException(load);
        };
    }

    private static void sudo(String... command) throws Exception {
        var cmd = new ArrayList<String>(List.of("sudo"));
        cmd.addAll(List.of(command));
        var p = new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
        if (p.waitFor() != 0) throw new IllegalStateException("failed: " + cmd);
    }
}
