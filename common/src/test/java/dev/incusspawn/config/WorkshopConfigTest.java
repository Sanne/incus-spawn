package dev.incusspawn.config;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WorkshopConfigTest {

    @Test
    void absentSectionReturnsDefaultWithoutWarnings() throws Exception {
        var config = Jjq.spawnConfig("features: []\n");
        var warnings = new ArrayList<String>();
        assertEquals(WorkshopConfig.DEFAULT, config.workshop(warnings::add));
        assertTrue(warnings.isEmpty());
        assertFalse(Jjq.toYaml(config).contains("workshop:"));
    }

    @Test
    void validTemplatesDirParsesAndRoundTrips() throws Exception {
        var config = Jjq.spawnConfig("""
                workshop:
                  templates-dir: ~/incus-spawn-templates/images
                """);
        var warnings = new ArrayList<String>();
        var parsed = config.workshop(warnings::add);
        assertEquals("~/incus-spawn-templates/images", parsed.templatesDir());
        assertTrue(warnings.isEmpty());

        var serialized = Jjq.toYaml(config);
        var reloaded = Jjq.spawnConfig(serialized);
        assertEquals("~/incus-spawn-templates/images", reloaded.workshop(warnings::add).templatesDir());
        assertTrue(warnings.isEmpty());
    }

    /** #3341: tools-dir names where a new tool goes, beside templates-dir. */
    @Test
    void toolsDirParsesAndRoundTrips() throws Exception {
        var config = Jjq.spawnConfig("""
                workshop:
                  templates-dir: ~/team/images
                  tools-dir: ~/team/tools
                """);
        var warnings = new ArrayList<String>();
        var parsed = config.workshop(warnings::add);
        assertEquals("~/team/images", parsed.templatesDir());
        assertEquals("~/team/tools", parsed.toolsDir());
        var reloaded = Jjq.spawnConfig(Jjq.toYaml(config)).workshop(warnings::add);
        assertEquals(parsed, reloaded);
        assertTrue(warnings.isEmpty(), warnings::toString);
        assertInvalid("workshop:\n  tools-dir: 42\n", "expected a directory path");
    }

    @Test
    void unknownKeyOrWrongShapeWarnsAndFallsBackToDefault() throws Exception {
        assertInvalid("workshop: ~/foo\n", "expected templates-dir:");
        assertInvalid("workshop:\n  template-dir: ~/foo\n", "templates-dir");
        assertInvalid("workshop:\n  templates-dir: \"\"\n", "expected a directory path");
        assertInvalid("workshop:\n  templates-dir: 42\n", "expected a directory path");
        assertInvalid("workshop:\n  templates-dir: \"bad\\npath\"\n", "control character");
    }

    private static void assertInvalid(String yaml, String expectedHint) throws Exception {
        var config = Jjq.spawnConfig(yaml);
        var warnings = new ArrayList<String>();
        var parsed = config.workshop(warnings::add);
        assertNull(parsed.templatesDir());
        assertEquals(1, warnings.size(), () -> "expected one warning for: " + yaml);
        assertTrue(warnings.getFirst().contains(expectedHint),
                () -> "warning '" + warnings.getFirst() + "' did not mention '" + expectedHint + "'");
    }
}
