package dev.incusspawn.proxy;

import dev.incusspawn.incus.ExecTimeLimitException;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.Subprocess;
import io.hyperfoil.tools.jjq.value.JqObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * {@link ProxyConfig#fixResolvConfIfNeeded}: one guest exec that checks a running guest's
 * resolv.conf and writes it only when it is wrong. Root in the guest may have linked the file to
 * an endless one or replaced it with a FIFO, so the read is bounded.
 */
class ResolvConfReadTest {

    private static final JqObject INSTANCE = JqObject.ofEntries("config",
            JqObject.ofEntries(Metadata.STATIC_GATEWAY, "10.1.2.1"));

    private static FakeIncusDaemon guestPrinting(String output) {
        return new FakeIncusDaemon().instance("c1", "container", "Running", Map.of())
                .execOutput("resolv.conf", output);
    }

    @Test
    void aRepairIsOneExecAndIsReported() {
        var daemon = guestPrinting(ProxyConfig.RESOLV_CONF_UPDATED + "\n");
        assertTrue(ProxyConfig.fixResolvConfIfNeeded(daemon.client(), "c1", INSTANCE));
        assertEquals(1, daemon.execs().size(), () -> "the check and the write share an exec: " + daemon.execs());
    }

    @Test
    void aRightFileIsNoRepair() {
        var daemon = guestPrinting("");
        assertFalse(ProxyConfig.fixResolvConfIfNeeded(daemon.client(), "c1", INSTANCE));
        assertEquals(1, daemon.execs().size(), () -> daemon.execs().toString());
    }

    @Test
    void aGuestPrintingMoreThanTheBoundFailsTheRepair() {
        // As a replaced sh would
        var daemon = guestPrinting("#".repeat(ProxyConfig.RESOLV_CONF_READ_BYTES + 1));
        var e = assertThrows(IncusException.class,
                () -> ProxyConfig.fixResolvConfIfNeeded(daemon.client(), "c1", INSTANCE));
        assertTrue(e.getMessage().contains("more than " + ProxyConfig.RESOLV_CONF_READ_BYTES + " bytes"), e.getMessage());
    }

    @Test
    void onlyANumericAddressReachesTheGuestsShell() {
        var daemon = guestPrinting("");
        assertThrows(IncusException.class,
                () -> ProxyConfig.fixResolvConfIfNeeded(daemon.client(), "c1", "10.1.2.1'; reboot; '"));
        assertEquals(List.of(), daemon.execs());
    }

    @Test
    void aCheckKilledAtItsLimitIsRepairedWithTheBoundedReadAlone() {
        // A huge regular file with no line end holds up the shell's own read
        var scripts = new ArrayList<String>();
        var incus = Mockito.mock(IncusClient.class, call -> {
            if (!call.getMethod().getName().equals("shellExecWithin")) return null;
            scripts.add(((String[]) call.getRawArguments()[3])[2]);
            if (scripts.size() == 1) throw new ExecTimeLimitException("killed at its limit", true);
            return new IncusClient.ExecResult(0, "updated\n", "");
        });
        assertTrue(ProxyConfig.fixResolvConfIfNeeded(incus, "c1", INSTANCE));
        assertEquals(List.of(ProxyConfig.resolvConfRepair("10.1.2.1"),
                ProxyConfig.boundedResolvConfRepair("10.1.2.1")), scripts);
    }

    @Test
    void aCheckGivenUpOnIsNotTriedAgain() {
        // The guest did not report even the kill: a second exec would wait as long again
        var execs = new AtomicInteger();
        var incus = Mockito.mock(IncusClient.class, call -> {
            if (!call.getMethod().getName().equals("shellExecWithin")) return null;
            execs.incrementAndGet();
            throw new ExecTimeLimitException("given up on", false);
        });
        assertThrows(ExecTimeLimitException.class, () -> ProxyConfig.fixResolvConfIfNeeded(incus, "c1", INSTANCE));
        assertEquals(1, execs.get());
    }

    /** A bind-mounted file cannot be removed, only written: rm fails, as this one does. */
    @Test
    void aRegularFileThatCannotBeRemovedIsWrittenInPlace(@TempDir Path dir) throws Exception {
        assumeTrue(run("command -v timeout").success(), "this host has no timeout command");
        var file = dir.resolve("resolv.conf");
        var script = "rm() { return 1; }; "
                + ProxyConfig.resolvConfRepair("10.1.2.1").replace("/etc/resolv.conf", file.toString());
        Files.writeString(file, "nameserver 127.0.0.53\n");
        assertEquals("updated\n", run(script).stdout());
        assertEquals("nameserver 10.1.2.1\n", Files.readString(file));

        Files.delete(file);
        assertTrue(run("mkfifo " + file).success());
        assertEquals("", run(script.replace("timeout 5 ", "timeout 0.2 ")).stdout(), "a FIFO is never opened for a write");
    }

    /** The script in a real shell: what it leaves in the file, and that it says so only when it wrote. */
    @Test
    void theRepairWritesOnlyAWrongFileAndSaysSo(@TempDir Path dir) throws Exception {
        // It runs in a Linux guest, whose coreutils have timeout; a Mac host has none
        assumeTrue(run("command -v timeout").success(), "this host has no timeout command");
        var file = dir.resolve("resolv.conf");
        var script = ProxyConfig.resolvConfRepair("10.1.2.1").replace("/etc/resolv.conf", file.toString());
        var isxs = "nameserver 10.1.2.1\n";

        for (var right : List.of(isxs, "search lan\n" + isxs)) {
            Files.writeString(file, right);
            assertEquals("", run(script).stdout(), right);
            assertEquals(right, Files.readString(file), "a file that names the gateway is left as it is");
        }
        // The last names an address the gateway's is only a prefix of
        for (var wrong : List.of("", "nameserver 127.0.0.53\n", "nameserver 10.1.2.10\n")) {
            Files.writeString(file, wrong);
            assertEquals("updated\n", run(script).stdout(), wrong);
            assertEquals(isxs, Files.readString(file));
        }
        Files.delete(file);
        assertEquals("updated\n", run(script).stdout(), "a missing file is written");
        assertEquals(isxs, Files.readString(file));

        Files.delete(file);
        Files.createSymbolicLink(file, Path.of("/dev/zero"));
        assertEquals("updated\n", run(script).stdout(), "an endless file is replaced");
        assertFalse(Files.isSymbolicLink(file));
        assertEquals(isxs, Files.readString(file));

        Files.delete(file);
        assertTrue(run("mkfifo " + file).success());
        assertEquals("updated\n", run(script.replace("timeout 5 ", "timeout 0.2 ")).stdout(), "a FIFO's read is cut short");
        assertEquals(isxs, Files.readString(file));
    }

    private record Ran(int code, String stdout) {
        boolean success() {
            return code == 0;
        }
    }

    private static Ran run(String script) {
        var exited = Subprocess.command(List.of("sh", "-c", script)).timeout(Duration.ofSeconds(30)).noInput()
                .capture(1024, 1024).run().orThrow(IllegalStateException::new);
        return new Ran(exited.code(), exited.out().stdout().forParsing());
    }
}
