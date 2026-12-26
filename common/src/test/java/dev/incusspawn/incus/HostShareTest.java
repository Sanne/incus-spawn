package dev.incusspawn.incus;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** What the host shares with an instance through a device is refused unless its caller said who may have it (#3811). */
class HostShareTest {

    private static final Map<String, String> VOLUME = Map.of("type", "disk", "pool", "cow", "source", "shared", "path", "/mnt");

    @Test
    void anUntrustedInstanceIsRefusedWhatOnlyTrustedOnesMayHave() {
        assertThrows(IllegalStateException.class, () -> HostShare.withTrusted(true, "it could change what others read"));
        HostShare.withTrusted(false, "it could change what others read");
    }

    @Test
    void aDiskCannotClaimToShareNothing() {
        var incus = new IncusClient();
        assertThrows(IllegalArgumentException.class,
                () -> new InstanceUpdate().replaceDevice("shared", HostShare.NONE, VOLUME));
        assertThrows(IllegalArgumentException.class,
                () -> incus.deviceAdd("box", "shared", "disk", HostShare.NONE, "source=shared"));
        var plan = new IncusClient.CopyPlan("cow", "btrfs", "cow", true, Map.of());
        assertThrows(IllegalArgumentException.class,
                () -> incus.copy("tpl", "box", plan, Map.of(), Map.of("shared", VOLUME)));
    }

    @Test
    void aMaskSharesNothing() {
        var update = new InstanceUpdate().replaceDevice("eth0", HostShare.NONE, Map.of("type", "none"));
        assertEquals(Map.of("type", "none"), update.replacedDevices().get("eth0"));
    }

    @Test
    void sharingSaysWhy() {
        assertThrows(IllegalArgumentException.class, () -> HostShare.withAny(" "));
        assertThrows(IllegalArgumentException.class, () -> HostShare.withTrusted(false, null));
    }
}
