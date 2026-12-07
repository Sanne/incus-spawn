package dev.incusspawn.graal;

import dev.incusspawn.Environment;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.ResourceLimits;
import dev.incusspawn.util.CpuInfo;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

class RuntimeOnlyTest {

    @Test
    void allowsHostReadsOutsideImageBuildTime() {
        assertDoesNotThrow(() -> RuntimeOnly.requireRuntime("test"));
    }

    @Test
    void rejectsHostStateReadersDuringNativeImageBuildTime() {
        var previous = System.getProperty(RuntimeOnly.IMAGE_CODE_PROPERTY);
        System.setProperty(RuntimeOnly.IMAGE_CODE_PROPERTY, RuntimeOnly.BUILDTIME);
        try {
            assertThrows(AssertionError.class, Environment::home);
            assertThrows(AssertionError.class, () -> Environment.strippedEnv("HOME"));
            assertThrows(AssertionError.class, Environment::applianceDir);
            assertThrows(AssertionError.class, CpuInfo::logicalCores);
            assertThrows(AssertionError.class, CpuInfo::performanceCores);
            assertThrows(AssertionError.class, ResourceLimits::totalMemoryBytes);
            assertThrows(AssertionError.class, SpawnConfig::load);
        } finally {
            if (previous == null) {
                System.clearProperty(RuntimeOnly.IMAGE_CODE_PROPERTY);
            } else {
                System.setProperty(RuntimeOnly.IMAGE_CODE_PROPERTY, previous);
            }
        }
    }
}
