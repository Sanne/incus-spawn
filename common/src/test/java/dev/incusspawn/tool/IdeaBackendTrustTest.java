package dev.incusspawn.tool;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * The built-in {@code idea-backend} trusts every project (#2798): its vmoptions step, run in a
 * local shell, writes the heap and the trust beside the lines already in the file.
 */
class IdeaBackendTrustTest {

    @TempDir
    Path home;

    private static ToolDef definition() throws Exception {
        try (var in = IdeaBackendTrustTest.class.getResourceAsStream("/tools/idea-backend.yaml")) {
            return ToolDef.loadFromStream(in);
        }
    }

    private static String vmOptionsStep(ToolDef def) {
        return def.getRunAsUser().stream().filter(s -> s.contains("idea64.vmoptions")).findFirst().orElseThrow();
    }

    private String runStep(String existing) throws Exception {
        var def = definition();
        var step = vmOptionsStep(def);
        var resolved = ParameterResolver.resolve(def.getParameters(), Map.of("memory", "8g"));
        assertEquals(List.of(), resolved.errors());
        var idea = Files.createDirectories(home.resolve("opt-idea"));
        Files.writeString(idea.resolve("product-info.json"), "{\"dataDirectoryName\": \"IntelliJIdea2026.3\"}");
        var options = home.resolve(".config/JetBrains/IntelliJIdea2026.3/idea64.vmoptions");
        if (existing != null) {
            Files.createDirectories(options.getParent());
            Files.writeString(options, existing);
        }
        var script = ParameterSubstitutor.substitute(step, resolved.resolvedValues()).replace("/opt/idea/", idea + "/");
        GuestShell.run(home, Map.of(), "sh", "-c", script);
        return Files.readString(options);
    }

    @Test
    void aNewFileHoldsTheHeapAndTheTrust() throws Exception {
        assertEquals("-Xmx8g\n-Didea.trust.all.projects=true\n", runStep(null));
    }

    @Test
    void aLineIsxDidNotWriteIsKept() throws Exception {
        assertEquals("-Dsomeone.else=1\n-Xmx8g\n-Didea.trust.all.projects=true\n", runStep("-Dsomeone.else=1\n"));
    }

    @Test
    void aFileWithoutItsLastNewlineGetsOneFirst() throws Exception {
        assertEquals("-Dsomeone.else=1\n-Xmx8g\n-Didea.trust.all.projects=true\n", runStep("-Dsomeone.else=1"));
    }

    /** A backend whose product-info names no data directory fails the step rather than writing elsewhere. */
    @Test
    void aMissingDataDirectoryStopsTheStep() throws Exception {
        var def = definition();
        var resolved = ParameterResolver.resolve(def.getParameters(), Map.of("memory", "8g"));
        var idea = Files.createDirectories(home.resolve("opt-idea"));
        var script = ParameterSubstitutor.substitute(vmOptionsStep(def), resolved.resolvedValues()).replace("/opt/idea/", idea + "/");
        var result = GuestShell.exec(home, Map.of(), "sh", "-c", script);
        assertNotEquals(0, result.exitCode(), result.output());
        assertFalse(Files.exists(home.resolve(".config/JetBrains/idea64.vmoptions")));
    }
}
