package dev.incusspawn.lifecycle;

import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * A start that Incus fails on the shared DNF cache goes on without it (#2817): Incus accepts the
 * volume's idmapped mount when it is set and finds out only at the start that the host cannot
 * provide it, and an older volume can still be held for another container's ID mapping.
 */
class DnfCacheStartFallbackTest {

    private static final String NAME = "tpl-dev-rebuilding";

    /** What the reporting host's Incus 6.23 said, with the operation's prefix isx adds. */
    private static final String IDMAP_CONFLICT = "Failed to start device \"dnf-cache\": Failed mounting volume: "
            + "Failed shifting custom storage volume \"dnf-cache\" on storage pool \"default\": "
            + "Idmaps of container \"dev-rebuilding\" and storage volume \"dnf-cache\" are not identical";

    /** Incus 6.23's own wording when the host cannot idmap the volume's mount (driver_lxc.go). */
    private static final String NO_IDMAPPED_MOUNTS = "Failed to setup device mount \"dnf-cache\": "
            + "idmapping abilities are required but aren't supported on system";

    private static FakeIncusDaemon withCache(String failure) {
        return new FakeIncusDaemon().container(NAME, Map.of())
                .device(NAME, DnfCacheDevice.NAME, Map.of("type", "disk", "pool", "default",
                        "source", DnfCacheDevice.NAME, "path", "/var/cache/libdnf5"))
                .failStartWithDevice(DnfCacheDevice.NAME, failure);
    }

    @Test
    void aStartThatFailsOnTheCacheStartsAgainWithoutIt() {
        for (var failure : List.of(IDMAP_CONFLICT, NO_IDMAPPED_MOUNTS)) {
            var daemon = withCache(failure);
            var out = new RecordingOutput();

            InstanceLifecycle.startInstance(daemon.client(), InstanceName.of(NAME), out);

            assertFalse(daemon.instanceDevices(NAME).containsKey(DnfCacheDevice.NAME), failure);
            assertEquals(List.of(NAME + " start", NAME + " start"), daemon.stateActions(), failure);
            var warning = out.events().stream().filter(e -> e.kind() == RecordingOutput.Kind.WARN).toList();
            assertEquals(1, warning.size(), out.events().toString());
            assertEquals("Could not mount the DNF cache, so builds are slower.", warning.getFirst().msg());
            assertTrue(String.join(" ", warning.getFirst().details()).contains(failure.substring(0, 40)),
                    warning.getFirst().details().toString());
        }
    }

    /** On the start path, where the whole start failure is the reason, a clash names the other instance. */
    @Test
    void aStartThatFailsOnAnIdMappingClashNamesTheOtherInstance() {
        var out = new RecordingOutput();

        InstanceLifecycle.startInstance(withCache(IDMAP_CONFLICT).client(), InstanceName.of(NAME), out);

        var details = out.events().stream().filter(e -> e.kind() == RecordingOutput.Kind.WARN)
                .findFirst().orElseThrow().details();
        assertTrue(details.getFirst().startsWith("The instance dev-rebuilding also uses the cache"), details.toString());
        assertTrue(String.join(" ", details).contains("If it is a failed build you no longer need"), details.toString());
    }

    @Test
    void aStartThatFailsOnAnotherDeviceKeepsTheCacheAndFails() {
        var daemon = new FakeIncusDaemon().container(NAME, Map.of())
                .device(NAME, DnfCacheDevice.NAME, Map.of("type", "disk", "pool", "default",
                        "source", DnfCacheDevice.NAME, "path", "/var/cache/libdnf5"))
                .device(NAME, "repo", Map.of("type", "disk", "source", "/src", "path", "/repo"))
                .failStartWithDevice("repo", "Failed to start device \"repo\": Missing source path \"/src\"");

        var e = assertThrows(IncusException.class,
                () -> InstanceLifecycle.startInstance(daemon.client(), InstanceName.of(NAME), RecordingOutput.FAIL_ON_WARN));

        assertTrue(e.getMessage().contains("\"repo\""), e.getMessage());
        assertTrue(daemon.instanceDevices(NAME).containsKey(DnfCacheDevice.NAME));
        assertEquals(List.of(NAME + " start"), daemon.stateActions());
    }

    @Test
    void aHostThatNeedsBothFallbacksGetsBoth() {
        // A host without idmapped mounts may also lack the ebtables filter table: dropping the
        // cache must not use up the start's one retry
        var incus = mock(IncusClient.class);
        when(incus.findNic(eq(NAME), anyString())).thenReturn(new IncusClient.NicDevice("eth0",
                Map.of("security.ipv4_filtering", "true")));
        doThrow(new IncusException(NO_IDMAPPED_MOUNTS))
                .doThrow(new IncusException("Failed to start device \"eth0\": Failed to run: ebtables -t filter"))
                .doNothing().when(incus).start(NAME);

        InstanceLifecycle.startInstance(incus, InstanceName.of(NAME), new RecordingOutput());

        verify(incus).deviceRemove(NAME, DnfCacheDevice.NAME);
        verify(incus).deviceConfigSet(NAME, "eth0", "security.ipv4_filtering", "false");
        verify(incus, times(3)).start(NAME);
    }
}
