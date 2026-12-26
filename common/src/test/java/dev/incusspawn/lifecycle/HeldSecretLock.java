package dev.incusspawn.lifecycle;

import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.proxy.InstanceSecret;
import dev.incusspawn.proxy.ProofToken;
import dev.incusspawn.util.RecordingOutput;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.util.Map;

/** Rotates a container's secret under its {@link InstanceLifecycle#secretLock}, for tests of the rotation alone. */
final class HeldSecretLock {
    private HeldSecretLock() {}

    static InstanceLifecycle.SecretLock take(IncusClient incus, String name) {
        return InstanceLifecycle.secretLock(incus, name, MachineType.CONTAINER, "testing " + name, RecordingOutput.QUIET);
    }

    static InstanceSecret.Delivery rotate(IncusClient incus, String name) {
        return rotate(incus, name, incus.instanceMetadataOrThrow(name), ProofToken.declaredWithConfig());
    }

    static InstanceSecret.Delivery rotate(IncusClient incus, String name, JqValue instance, ProofToken.Declared declared) {
        try (var lock = take(incus, name)) {
            return InstanceLifecycle.rotateInstanceSecret(lock, incus, name, instance, Map.of(), declared);
        }
    }
}
