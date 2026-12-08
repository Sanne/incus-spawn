package dev.incusspawn.proxy;

import dev.incusspawn.incus.ExecTimeLimitException;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.Metadata;
import io.hyperfoil.tools.jjq.value.JqObject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link ProxyConfig#fixResolvConfIfNeeded}'s read of a running guest's resolv.conf, which root
 * there may have linked to an endless file or replaced with a FIFO: bounded, failing past its
 * byte bound, and replacing a file whose read hung.
 */
class ResolvConfReadTest {

    private static final JqObject INSTANCE = JqObject.ofEntries("config",
            JqObject.ofEntries(Metadata.STATIC_GATEWAY, "10.1.2.1"));

    private static FakeIncusDaemon guestPrinting(String resolvConf) {
        return new FakeIncusDaemon().instance("c1", "container", "Running", Map.of())
                .execOutput("head", resolvConf);
    }

    private static List<String> commands(FakeIncusDaemon daemon) {
        return daemon.execs().stream().map(e -> String.join(" ", e.command())).toList();
    }

    @Test
    void readsAtMostItsBoundOfTheFile() {
        var daemon = guestPrinting("nameserver 10.1.2.1\n");
        assertFalse(ProxyConfig.fixResolvConfIfNeeded(daemon.client(), "c1", INSTANCE), "it already names the gateway");
        assertEquals(List.of("head -c " + ProxyConfig.RESOLV_CONF_READ_BYTES + " /etc/resolv.conf"), commands(daemon));
    }

    @Test
    void aGuestPrintingMoreThanTheBoundFailsTheRead() {
        // A guest whose head prints more than it was asked for, as a replaced binary would
        var daemon = guestPrinting("nameserver 10.1.2.1\n" + "#".repeat(ProxyConfig.RESOLV_CONF_READ_BYTES));
        var e = assertThrows(IncusException.class,
                () -> ProxyConfig.fixResolvConfIfNeeded(daemon.client(), "c1", INSTANCE));
        assertTrue(e.getMessage().contains("more than " + ProxyConfig.RESOLV_CONF_READ_BYTES + " bytes"), e.getMessage());
        assertEquals(1, commands(daemon).size(), "nothing is written on a read that failed: " + commands(daemon));
    }

    @Test
    void aReadThatHangsIsAWrongFileAndIsReplaced() {
        // A FIFO in place of resolv.conf: head waits on it until the read is killed at its limit
        var incus = org.mockito.Mockito.mock(dev.incusspawn.incus.IncusClient.class, call -> {
            if (!call.getMethod().getName().equals("shellExecWithin")) return null;
            if ("head".equals(call.getRawArguments().length > 3 ? ((String[]) call.getRawArguments()[3])[0] : null)) {
                throw new ExecTimeLimitException("exec was killed: it ran past its time limit", true);
            }
            return new dev.incusspawn.incus.IncusClient.ExecResult(0, "", "");
        });
        assertTrue(ProxyConfig.fixResolvConfIfNeeded(incus, "c1", INSTANCE));
        org.mockito.Mockito.verify(incus).shellExecWithin("c1", ProxyConfig.RESOLV_CONF_READ_LIMIT,
                ProxyConfig.RESOLV_CONF_READ_BYTES, "sh", "-c",
                "rm -f /etc/resolv.conf; printf '%s' 'nameserver 10.1.2.1\n' > /etc/resolv.conf");
    }

    @Test
    void aReadGivenUpOnWritesNothing() {
        // The guest did not report even the kill: a write would wait as long again
        var incus = org.mockito.Mockito.mock(dev.incusspawn.incus.IncusClient.class, call -> {
            if (!call.getMethod().getName().equals("shellExecWithin")) return null;
            throw new ExecTimeLimitException("exec did not finish within its time limit; given up on", false);
        });
        assertThrows(ExecTimeLimitException.class, () -> ProxyConfig.fixResolvConfIfNeeded(incus, "c1", INSTANCE));
        org.mockito.Mockito.verify(incus, org.mockito.Mockito.never()).shellExecWithin(
                org.mockito.ArgumentMatchers.eq("c1"), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.eq("sh"),
                org.mockito.ArgumentMatchers.eq("-c"), org.mockito.ArgumentMatchers.anyString());
    }
}
