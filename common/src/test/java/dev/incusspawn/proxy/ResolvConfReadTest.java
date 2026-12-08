package dev.incusspawn.proxy;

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
 * there may have linked to an endless file: bounded, and failing past its bound.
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
}
