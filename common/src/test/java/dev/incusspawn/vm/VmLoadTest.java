package dev.incusspawn.vm;

import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An overloaded VM is told from a broken tunnel (#3562). */
class VmLoadTest {

    private static final long GIB = 1024L * 1024 * 1024;

    private static VmLoad load(boolean serving, long available, double pressure) {
        return new VmLoad(serving, 271, 1000, 6, 12 * GIB, available, 8 * GIB, 0, 0, pressure, List.of());
    }

    /** The agent's own script, on a made-up /proc and cgroup tree, read by the parser isx uses. */
    @Test
    void theAgentsReplyIsReadBack(@TempDir Path dir) throws Exception {
        var script = Files.readString(Path.of("../appliance/root/usr/local/sbin/isx-agent"))
                .replace("PROC=/proc\n", "PROC=" + dir + "/proc\n")
                .replace("CGROUPS=/sys/fs/cgroup\n", "CGROUPS=" + dir + "/cgroup\n");
        assertTrue(script.contains("PROC=" + dir) && script.contains("CGROUPS=" + dir), "the agent's paths moved");
        var agent = Files.writeString(dir.resolve("isx-agent"), script);
        write(dir.resolve("proc/loadavg"), "271.20 242.01 155.30 9/2000 4242\n");
        write(dir.resolve("proc/uptime"), "1234.50 99.00\n");
        write(dir.resolve("proc/stat"), "cpu  1 2 3\ncpu0 1 2 3\ncpu1 1 2 3\nintr 5\n");
        write(dir.resolve("proc/meminfo"), """
                MemTotal:       12582912 kB
                MemFree:            1024 kB
                MemAvailable:     204800 kB
                SwapTotal:      12582912 kB
                SwapFree:        4194304 kB
                """);
        write(dir.resolve("proc/self/smaps"), "Size: 4 kB\nKernelPageSize:       16 kB\n");
        write(dir.resolve("proc/vmstat"), "pswpin 10\npswpout 20\n");
        write(dir.resolve("proc/pressure/memory"), "some avg10=40.00 avg60=1.00\nfull avg10=16.50 avg60=1.00 total=9\n");
        write(dir.resolve("cgroup/lxc.payload.small/memory.stat"), "anon 1000\nfile 900000\nshmem 24\n");
        write(dir.resolve("cgroup/lxc.payload.small/memory.swap.current"), "0\n");
        // Past 2^31, which an awk's %d can cut off
        write(dir.resolve("cgroup/lxc.payload.p1_big/memory.stat"), "anon 5000000000\nfile 1\nshmem 0\n");
        write(dir.resolve("cgroup/lxc.payload.p1_big/memory.swap.current"), "1000000000\n");
        Files.createDirectories(dir.resolve("cgroup/lxc.payload.stopping"));

        var forwarder = "0000: 00000002 00000000 00010000 0001 01 11 /run/isx-forwarder.sock\n";
        write(dir.resolve("proc/net/unix"), forwarder
                + "0000: 00000002 00000000 00010000 0001 01 12 /var/lib/incus/unix.socket\n");
        var reply = askLoad(agent);
        var load = VmLoad.parse(Optional.of(reply)).orElseThrow(() -> new AssertionError(reply));
        assertEquals(new VmLoad(true, 271.20, 1234.50, 2, 12 * GIB, 200L << 20, 8 * GIB, 10 * 16384, 20 * 16384, 16.5,
                List.of(new VmLoad.Instance("p1_big", 6_000_000_000L), new VmLoad.Instance("small", 1024))), load);

        // A connection still open to an incusd that no longer listens
        write(dir.resolve("proc/net/unix"), forwarder
                + "0000: 00000003 00000000 00000000 0001 03 13 /var/lib/incus/unix.socket\n");
        assertFalse(VmLoad.parse(Optional.of(askLoad(agent))).orElseThrow().serving(), "incusd is gone");
    }

    private static String askLoad(Path agent) throws IOException {
        var p = new ProcessBuilder("sh", agent.toString()).redirectErrorStream(true).start();
        p.getOutputStream().write("load\n".getBytes(StandardCharsets.US_ASCII));
        p.getOutputStream().close();
        return new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
    }

    private static void write(Path file, String text) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, text);
    }

    @Test
    void aReplyThatIsNotALoadIsUnavailable() {
        assertEquals(Optional.empty(), VmLoad.parse(Optional.empty()));
        assertEquals(Optional.empty(), VmLoad.parse(Optional.of("error: unknown verb")), "an appliance before the verb");
        assertEquals(Optional.empty(), VmLoad.parse(Optional.of("serving=1\nload=1.0\nuptime=")), "a reply cut off");
    }

    @Test
    void littleAvailableMemoryOrMuchWaitingForItExplainsASlowIncus() {
        assertTrue(load(true, GIB / 5, -1).explainsSlowIncus());
        assertTrue(load(true, 6 * GIB, 16).explainsSlowIncus());
        assertFalse(load(true, 6 * GIB, -1).explainsSlowIncus());
        assertFalse(load(false, GIB / 5, 16).explainsSlowIncus(), "waiting does not bring back a dead incusd");
    }

    @Test
    void twoReadingsGiveTheSwapRate() {
        var first = load(true, 0, -1);
        var later = new VmLoad(true, 271, 1002, 6, 12 * GIB, 0, 8 * GIB, 68L << 20, 172L << 20, -1, List.of());
        assertEquals("It is swapping: 34 MiB/s in and 86 MiB/s out.", later.swappingSince(first).orElseThrow());
        assertEquals(Optional.empty(), first.swappingSince(first));
    }

    /** With 2 connections held on the host and 1 counted in the guest, the counts alone blame the launcher. */
    @Test
    void anUnansweredCommandIsNotToldToRestartAVmShortOfMemory() {
        var launcher = Optional.of(VmManager.leakLayer(2, 1));
        assertEquals(Optional.of(VmManager.LeakLayer.LAUNCHER), launcher);
        var advice = VmManager.unreachableAdvice(() -> Optional.of(load(true, GIB / 5, -1)), Optional::empty,
                () -> launcher).orElseThrow();
        assertTrue(advice.contains("short of memory"), advice);
        assertFalse(advice.contains("isx vm restart"), advice);

        for (var other : List.of(Optional.<VmLoad>empty(), Optional.of(load(true, 6 * GIB, -1)))) {
            var wedged = VmManager.unreachableAdvice(() -> other, Optional::empty, () -> launcher).orElseThrow();
            assertTrue(wedged.contains("isx vm restart"), wedged);
        }
        assertEquals(Optional.empty(), VmManager.unreachableAdvice(() -> Optional.of(load(true, GIB / 5, -1)),
                () -> Optional.of(new VmDisk(0, 60 * GIB, 0)), () -> launcher), "the generic diagnosis explains a full disk");
    }

    @Test
    void recoveryLeavesTheForwarderAloneWhileTheVmIsShortOfMemory() {
        // LAUNCHER too: connections the slow guest has not accepted yet look like a launcher's leak
        for (var layer : VmManager.LeakLayer.values()) {
            var restarts = new AtomicInteger();
            var probes = new ArrayDeque<>(List.of(false, true));
            var recorded = RecordingOutput.during(() -> assertTrue(VmManager.recoverReachability(secs -> probes.poll(),
                    () -> { restarts.incrementAndGet(); return true; },
                    () -> Optional.of(layer), Optional::empty,
                    () -> Optional.of(load(true, GIB / 5, -1)))));
            assertEquals(0, restarts.get(), "a restart cuts the connections still being served");
            assertEquals(1, recorded.events(RecordingOutput.Kind.WARN).size(), recorded::toString);
        }
    }
}
