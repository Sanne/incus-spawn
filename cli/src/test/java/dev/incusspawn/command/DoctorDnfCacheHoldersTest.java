package dev.incusspawn.command;

import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.lifecycle.DnfCacheDevice;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Doctor names an instance an ended build left holding the shared DNF cache, which
 * {@code isx clean dnf} cannot delete while it does, and leaves a build that is running alone (#2849).
 */
class DoctorDnfCacheHoldersTest {

    private static final Map<String, String> CACHE = Map.of("type", "disk", "pool", "cow",
            "source", DnfCacheDevice.NAME, "path", "/var/cache/libdnf5");

    private static FakeIncusDaemon daemon() {
        return new FakeIncusDaemon().pool("cow", "btrfs").customVolume("cow", DnfCacheDevice.NAME)
                .container("tpl-firefox-failed-build", Map.of())
                .device("tpl-firefox-failed-build", DnfCacheDevice.NAME, CACHE)
                .container("tpl-java-rebuilding", Map.of())
                .device("tpl-java-rebuilding", DnfCacheDevice.NAME, CACHE)
                .container("tpl-dev-rebuilding", Map.of())
                .device("tpl-dev-rebuilding", DnfCacheDevice.NAME, CACHE)
                .container("my-box", Map.of());
    }

    @Test
    void namesEachLeftoverHolderAndTheFixButNotARunningBuild() {
        var daemon = daemon();
        // tpl-java is being built right now; tpl-dev's build ended and left its instance behind
        var findings = DoctorCommand.dnfCacheHolders(daemon.client(), "cow", Set.of("tpl-java")::contains);

        assertEquals(List.of("tpl-firefox-failed-build holds the DNF cache", "tpl-dev-rebuilding holds the DNF cache"),
                findings.stream().map(DoctorCommand.Finding::label).sorted(java.util.Comparator.reverseOrder()).toList());
        var leftover = findings.stream().filter(f -> f.label().startsWith("tpl-dev-rebuilding")).findFirst().orElseThrow();
        assertTrue(leftover.status().isProblem());
        assertTrue(leftover.detail().contains("'isx clean dnf' cannot delete the cache"), leftover.detail());
        assertTrue(leftover.remediation().description().contains("tpl-dev-rebuilding"), leftover.remediation().description());
    }

    @Test
    void itsFixRemovesTheDeviceFromThatInstanceAlone() throws Exception {
        var daemon = daemon();
        var findings = DoctorCommand.dnfCacheHolders(daemon.client(), "cow", template -> false);
        var failed = findings.stream().filter(f -> f.label().startsWith("tpl-firefox-failed-build")).findFirst().orElseThrow();

        failed.remediation().action().run();

        assertFalse(daemon.instanceDevices("tpl-firefox-failed-build").containsKey(DnfCacheDevice.NAME));
        assertTrue(daemon.instanceDevices("tpl-java-rebuilding").containsKey(DnfCacheDevice.NAME));
        assertEquals(2, DoctorCommand.dnfCacheHolders(daemon.client(), "cow", template -> false).size());
    }

    @Test
    void itsFixLeavesTheCacheToABuildThatStartedSinceTheCheck() {
        var daemon = daemon();
        var building = new HashSet<String>();
        var findings = DoctorCommand.dnfCacheHolders(daemon.client(), "cow", building::contains);
        var dev = findings.stream().filter(f -> f.label().startsWith("tpl-dev-rebuilding")).findFirst().orElseThrow();
        building.add("tpl-dev");

        assertThrows(IllegalStateException.class, () -> dev.remediation().action().run());
        assertTrue(daemon.instanceDevices("tpl-dev-rebuilding").containsKey(DnfCacheDevice.NAME));
    }

    @Test
    void sayNothingWithoutTheVolumeOrAHolder() {
        assertTrue(DoctorCommand.dnfCacheHolders(new FakeIncusDaemon().pool("cow", "btrfs").client(), "cow",
                template -> false).isEmpty());
        assertTrue(DoctorCommand.dnfCacheHolders(new FakeIncusDaemon().pool("cow", "btrfs")
                .customVolume("cow", DnfCacheDevice.NAME).client(), "cow", template -> false).isEmpty());
    }
}
