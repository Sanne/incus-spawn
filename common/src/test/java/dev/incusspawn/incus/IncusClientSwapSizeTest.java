package dev.incusspawn.incus;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@link IncusClient#takesSwapSize()} remembers only an answer the daemon gave (#3372). */
class IncusClientSwapSizeTest {

    @Test
    void aDaemonThatCouldNotBeAskedIsAskedAgain() {
        var up = new AtomicBoolean(false);
        // Past the client's wait between connection attempts each time it is read
        var clock = new AtomicLong();
        var client = new FakeIncusDaemon().clientReachableWhen(up::get, () -> clock.addAndGet(3_600_000_000_000L));
        assertFalse(client.takesSwapSize(), "no answer, so no swap size this time");
        up.set(true);
        assertTrue(client.takesSwapSize(), "one failed read must not cost the session its swap");
    }

    @Test
    void anAnswerWithoutTheExtensionIsKept() {
        var daemon = new FakeIncusDaemon().apiExtensions("network_bridge_acl_devices");
        var client = daemon.clientReachableWhen(() -> true, System::nanoTime);
        assertFalse(client.takesSwapSize());
        daemon.apiExtensions("network_bridge_acl_devices", "instance_memory_swap_bytes");
        assertFalse(client.takesSwapSize(), "asked once per client");
    }
}
