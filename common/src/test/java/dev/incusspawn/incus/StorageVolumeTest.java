package dev.incusspawn.incus;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A custom volume read or delete tells "absent" from "Incus could not say", and keeps Incus's reason. */
class StorageVolumeTest {

    private static final Map<String, String> SHIFTED = Map.of("security.shifted", "true");

    @Test
    void anAbsentVolumeIsNotAnError() {
        var daemon = new FakeIncusDaemon().customVolume("cow", "dnf-cache");
        var incus = daemon.client();

        assertTrue(incus.storageVolumeExists("cow", "dnf-cache"));
        assertFalse(incus.storageVolumeExists("cow", "other"));
        assertTrue(incus.deleteStorageVolume("cow", "dnf-cache"));
        assertFalse(daemon.hasCustomVolume("cow", "dnf-cache"));
        assertFalse(incus.deleteStorageVolume("cow", "dnf-cache"));
    }

    @Test
    void aFailedReadIsNotAbsent() {
        // A 500 used to read as "no volume", so isx clean dnf reported nothing to clean
        var incus = new FakeIncusDaemon().customVolume("cow", "dnf-cache")
                .customVolumesFail(500, "database is locked").client();

        var e = assertThrows(IncusException.class, () -> incus.storageVolumeExists("cow", "dnf-cache"));

        assertTrue(e.getMessage().contains("database is locked"), e.getMessage());
    }

    @Test
    void aFailedDeleteSaysWhy() {
        // The DNF cache's "in use by a running build" warning matches on Incus's reason
        var incus = new FakeIncusDaemon().customVolume("cow", "dnf-cache")
                .customVolumesFail(400, "Storage volume is still in use").client();

        var e = assertThrows(IncusException.class, () -> incus.deleteStorageVolume("cow", "dnf-cache"));

        assertTrue(e.getMessage().contains("in use"), e.getMessage());
    }

    @Test
    void ensuringAVolumeStillTriesWhenTheLookupFails() {
        // A build's DNF cache attach must not stop at a lookup it can recover from by creating
        var daemon = new FakeIncusDaemon().customVolumesFail(503, "temporarily unavailable");

        daemon.client().ensureStorageVolume("cow", "dnf-cache", SHIFTED);

        assertTrue(daemon.requests().stream().anyMatch(r -> r.startsWith("POST /1.0/storage-pools/cow/volumes")),
                String.join("\n", daemon.requests()));
    }

    @Test
    void aNewVolumeIsCreatedWithItsConfig() {
        var daemon = new FakeIncusDaemon();

        daemon.client().ensureStorageVolume("cow", "dnf-cache", SHIFTED);

        assertEquals(SHIFTED, daemon.customVolumeConfig("cow", "dnf-cache"));
    }

    @Test
    void anExistingVolumeGainsTheConfigItLacksAndKeepsTheRest() {
        // #2817: a DNF cache an older isx created is moved to an idmapped mount in place
        var daemon = new FakeIncusDaemon().customVolume("cow", "dnf-cache", Map.of("user.note", "kept"));

        daemon.client().ensureStorageVolume("cow", "dnf-cache", SHIFTED);

        assertEquals(Map.of("user.note", "kept", "security.shifted", "true"), daemon.customVolumeConfig("cow", "dnf-cache"));
    }

    @Test
    void aVolumeThatHasItsConfigIsNotWritten() {
        var daemon = new FakeIncusDaemon().customVolume("cow", "dnf-cache", SHIFTED);

        daemon.client().ensureStorageVolume("cow", "dnf-cache", SHIFTED);

        assertFalse(daemon.requests().stream().anyMatch(r -> !r.startsWith("GET ")), String.join("\n", daemon.requests()));
    }

    @Test
    void aRefusedChangeSaysWhy() {
        var daemon = new FakeIncusDaemon().customVolume("cow", "dnf-cache", Map.of())
                .refuseVolumeUpdate(400, "Cannot modify shifting with running instances using the volume");

        var e = assertThrows(IncusException.class,
                () -> daemon.client().ensureStorageVolume("cow", "dnf-cache", SHIFTED));

        assertTrue(e.getMessage().contains("running instances using the volume"), e.getMessage());
    }
}
