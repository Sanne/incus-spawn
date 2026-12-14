package dev.incusspawn.tool;

import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * A child template changing the built-in {@code idea-backend}'s {@code memory} (#2829): its
 * reconfigure runs the heap step alone, never the install that extracts the IDE again, and the
 * step replaces the heap the parent wrote rather than adding a second one.
 */
class IdeaBackendHeapTest {

    private static final String CONTAINER = "test-container";
    private static final IncusClient.ExecResult OK = new IncusClient.ExecResult(0, "", "");

    @TempDir
    Path home;

    @Test
    void reconfiguringTheHeapRunsOnlyTheHeapStep() throws Exception {
        var incus = guest();

        var downloads = mock(DownloadCache.class);
        when(downloads.download(anyString(), anyString())).thenThrow(new AssertionError("reconfigure downloaded the IDE again"));

        new YamlToolSetup(definition(), downloads).reconfigure(Container.forBuildSteps(incus, CONTAINER), params("8g"));

        verifyNoInteractions(downloads);
        verify(incus, never()).shellExec(anyString(), any(String[].class));
        var scripts = userScripts(incus);
        assertEquals(1, scripts.size(), String.join("\n---\n", scripts));
        assertTrue(scripts.get(0).contains("-Xmx8g"), scripts.get(0));
    }

    @Test
    void theHeapStepReplacesTheHeapItWroteBefore() throws Exception {
        var vmoptions = home.resolve(".config/JetBrains/IntelliJIdea2026.3/idea64.vmoptions");
        Files.createDirectories(vmoptions.getParent());
        Files.writeString(vmoptions, "-Dsome.user.option=1\n");

        runHeapStep(install("2g"));
        runHeapStep(reconfigure("8g"));

        assertEquals("-Dsome.user.option=1\n-Xmx8g\n-Didea.trust.all.projects=true\n", Files.readString(vmoptions));
    }

    /** A file holding only what the step wrote, where grep keeps no line and exits 1, still gets the new heap. */
    @Test
    void theHeapStepRewritesAFileHoldingOnlyItsOwnLines() throws Exception {
        var vmoptions = home.resolve(".config/JetBrains/IntelliJIdea2026.3/idea64.vmoptions");

        runHeapStep(install("2g"));
        runHeapStep(reconfigure("8g"));

        assertEquals("-Xmx8g\n-Didea.trust.all.projects=true\n", Files.readString(vmoptions));
    }

    /** The heap step install() hands the guest with {@code memory}. */
    private String install(String memory) throws Exception {
        var def = definition();
        def.setDownloads(List.of());
        var incus = guest();
        new YamlToolSetup(def).install(Container.forBuildSteps(incus, CONTAINER), params(memory));
        return userScripts(incus).stream().filter(s -> s.contains("-Xmx")).findFirst().orElseThrow();
    }

    /** The heap step reconfigure() hands the guest with {@code memory}. */
    private String reconfigure(String memory) throws Exception {
        var incus = guest();
        new YamlToolSetup(definition(), mock(DownloadCache.class)).reconfigure(Container.forBuildSteps(incus, CONTAINER), params(memory));
        return userScripts(incus).getFirst();
    }

    /** {@code step} run locally, the guest's IDE replaced by a product-info.json under the test's home. */
    private void runHeapStep(String step) throws Exception {
        assertFalse(step.contains("${param_"), step);
        var idea = Files.createDirectories(home.resolve("opt-idea"));
        Files.writeString(idea.resolve("product-info.json"), "{\"dataDirectoryName\": \"IntelliJIdea2026.3\"}");
        GuestShell.run(home, Map.of(), "sh", "-c", step.replace("/opt/idea/", idea + "/"));
    }

    private static IncusClient guest() {
        var incus = mock(IncusClient.class);
        when(incus.getInstanceArchitecture(CONTAINER)).thenReturn("x86_64");
        when(incus.shellExec(anyString(), any(String[].class))).thenReturn(OK);
        when(incus.execInContainer(anyString(), anyString(), anyString())).thenReturn(OK);
        return incus;
    }

    private static List<String> userScripts(IncusClient incus) {
        var scripts = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(incus, atLeastOnce()).execInContainer(eq(CONTAINER), eq("agentuser"), scripts.capture());
        return scripts.getAllValues();
    }

    private static ToolDef definition() throws Exception {
        try (var in = IdeaBackendHeapTest.class.getResourceAsStream("/tools/idea-backend.yaml")) {
            return ToolDef.loadFromStream(in);
        }
    }

    private static Map<String, String> params(String memory) throws Exception {
        var result = ParameterResolver.resolve(definition().getParameters(), Map.of("memory", memory, "index-mcp", "true"));
        assertEquals(List.of(), result.errors());
        return result.resolvedValues();
    }
}
