package dev.incusspawn.config;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** {@code vm:} in config.yaml sizes the VM that runs Incus on macOS (#3568). */
class VmConfigTest {

    @Test
    void aShareOrASizeIsKeptAsWritten() throws Exception {
        for (var size : List.of("50%", "20GiB", "20g", "8192MiB", "150%")) {
            var config = Jjq.spawnConfig("vm: {memory: " + size + "}");
            assertEquals(size, config.vm(w -> fail(w)).memory());
            assertEquals(size, Jjq.spawnConfig(Jjq.toYaml(config)).vm(w -> fail(w)).memory(), "a save keeps it");
        }
    }

    @Test
    void anAbsentSettingIsTheDefault() throws Exception {
        for (var yaml : List.of("{}", "vm:", "vm: {memory: }")) {
            assertEquals(VmConfig.DEFAULT, Jjq.spawnConfig(yaml).vm(w -> fail(w)), yaml);
        }
    }

    @Test
    void aWrongSectionIsTheDefaultWithAWarning() {
        for (var raw : List.of("50%", Map.of("memry", "50%"), Map.of("memory", "lots"), Map.of("memory", ""),
                // Bytes, where a person means MiB or GiB
                Map.of("memory", 8192), Map.of("memory", "8192"))) {
            var warnings = new ArrayList<String>();
            assertEquals(VmConfig.DEFAULT, VmConfig.of(raw, warnings::add), raw.toString());
            assertEquals(1, warnings.size(), raw + ": " + warnings);
            assertTrue(warnings.getFirst().contains("vm"), warnings.toString());
        }
    }
}
