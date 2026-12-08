package dev.incusspawn.tool;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ActionResolverMacosAppTest {

    private static String tool(String name) {
        return """
                name: %s
                actions:
                  - id: open
                    label: Open
                    type: url
                    url: "https://example.com"
                    macos_app: com.example.app
                """.formatted(name);
    }

    /** `open -b` starts any installed app, so a project's own tool never gets to name one. */
    @Test
    void aProjectToolsMacAppIsIgnored(@TempDir Path dir) throws Exception {
        var search = Files.createDirectories(dir.resolve("search/tools"));
        var project = Files.createDirectories(dir.resolve("proj/.incus-spawn/tools"));
        Files.writeString(search.resolve("trusted.yaml"), tool("trusted"));
        Files.writeString(project.resolve("local.yaml"), tool("local"));
        var loader = new ToolDefLoader();
        loader.setSearchPaths(List.of(search.getParent().toString()));
        loader.setProjectToolsDir(project);

        var actions = new ActionResolver(null, loader, List.of(), Map.of())
                .resolveActionsForInstance("box", null, Set.of("trusted", "local"), List.of());

        var byTool = actions.stream().collect(java.util.stream.Collectors.toMap(
                ToolAction::toolName, a -> (YamlToolAction) a));
        assertEquals("com.example.app", byTool.get("trusted").macosApp());
        assertNull(byTool.get("local").macosApp());
    }

    /** The TUI away from the project reads its tool from the template's stamp, and it stays the project's. */
    @Test
    void aStoredToolFromAProjectBuildIsIgnoredToo(@TempDir Path dir) throws Exception {
        var loader = new ToolDefLoader();
        loader.setSearchPaths(List.of(dir.toString()));
        loader.addFallbacks(Map.of("stored", ToolDef.loadFromStream(stream(tool("stored")))), true);
        loader.addFallbacks(Map.of("kept", ToolDef.loadFromStream(stream(tool("kept")))), false);

        var actions = new ActionResolver(null, loader, List.of(), Map.of())
                .resolveActionsForInstance("box", null, Set.of("stored", "kept"), List.of());

        var byTool = actions.stream().collect(java.util.stream.Collectors.toMap(
                ToolAction::toolName, a -> (YamlToolAction) a));
        assertNull(byTool.get("stored").macosApp());
        assertEquals("com.example.app", byTool.get("kept").macosApp());
    }

    private static java.io.InputStream stream(String yaml) {
        return new java.io.ByteArrayInputStream(yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
}
