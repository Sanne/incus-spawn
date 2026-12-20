package dev.incusspawn.tailscale;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class TailscaleInstallTest {

    @Test
    void aStoppedTailscaledLeavesItsBinaryAndUnitBehind() {
        assertEquals(TailscaleInstall.Kind.DAEMON,
                TailscaleInstall.find(false, Set.of(Path.of("/usr/sbin/tailscaled"))::contains));
        assertEquals(TailscaleInstall.Kind.DAEMON,
                TailscaleInstall.find(false, Set.of(Path.of("/usr/lib/systemd/system/tailscaled.service"))::contains));
        assertEquals(TailscaleInstall.Kind.NONE, TailscaleInstall.find(false, p -> false));
    }

    @Test
    void onAMacTheAppComesBeforeHomebrew() {
        assertEquals(TailscaleInstall.Kind.MAC_APP, TailscaleInstall.find(true, p -> true));
        assertEquals(TailscaleInstall.Kind.HOMEBREW,
                TailscaleInstall.find(true, Set.of(Path.of("/opt/homebrew/bin/tailscaled"))::contains));
        assertEquals(TailscaleInstall.Kind.NONE,
                TailscaleInstall.find(true, Set.of(Path.of("/usr/sbin/tailscaled"))::contains), "Linux's paths count on Linux alone");
    }
}
