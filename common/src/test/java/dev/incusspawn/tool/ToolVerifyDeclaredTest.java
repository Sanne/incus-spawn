package dev.incusspawn.tool;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Every built-in tool that puts something in the image declares a verify command (#1935): a
 * build's Verifying group is where a tool says it works and which version it is, and a new tool
 * without one would leave its line out of that group.
 */
class ToolVerifyDeclaredTest {

    /**
     * Java tools that install something but declare no check, each with why. This list only
     * shrinks: a tool leaves it when a check that writes nothing into the image exists for it.
     */
    static final Map<String, String> NO_CHECK = Map.of(
            "codex", "codex --version leaves helper links and a lock under ~/.codex/tmp, which the image would ship",
            "copilot", "copilot --version unpacks its package, hundreds of MB, into the home the image ships",
            "gemini-cli", "gemini --version leaves temporary files in ~/.gemini, which the image would ship",
            "gh", "gh --version writes a device id that every instance of the image would then share",
            "gh-enterprise", "it only configures gh and Git for a server, and puts no program of its own in the image",
            "opencode", "opencode --version writes its data, cache and state directories into the home the image ships");

    @Test
    void everyBuiltinYamlToolThatInstallsSomethingDeclaresAVerifyCommand() throws Exception {
        var missing = new ArrayList<String>();
        for (var filename : ToolDefLoader.BUILTIN_TOOLS) {
            try (var is = getClass().getClassLoader().getResourceAsStream("tools/" + filename)) {
                assertNotNull(is, "Missing resource: tools/" + filename);
                var def = ToolDef.loadFromStream(is);
                if (installsSomething(def) && (def.getVerify() == null || def.getVerify().isBlank())) {
                    missing.add(def.getName());
                }
            }
        }
        assertEquals(java.util.List.of(), missing,
                "these tools put something in the image but declare no verify: command");
    }

    @Test
    void everyBuiltinJavaToolDeclaresAVerifyCommandOrSaysWhyNot() {
        var missing = new ArrayList<String>();
        for (var tool : ToolDefLoader.CDI_TOOLS) {
            var declared = tool.verifyCommand(Map.of()) != null;
            if (!declared && !NO_CHECK.containsKey(tool.name())) missing.add(tool.name());
            if (declared) {
                assertFalse(NO_CHECK.containsKey(tool.name()),
                        tool.name() + " now declares a verify command: remove it from NO_CHECK");
            }
        }
        assertEquals(java.util.List.of(), missing, "these Java tools declare no verifyCommand and no reason");
    }

    @Test
    void theExemptionsNameRealTools() {
        var names = ToolDefLoader.CDI_TOOLS.stream().map(ToolSetup::name).toList();
        for (var name : NO_CHECK.keySet()) assertTrue(names.contains(name), name + " is no built-in Java tool");
    }

    /** A tool made only of credentials, an MCP server or actions puts nothing in the image to check. */
    private static boolean installsSomething(ToolDef def) {
        return !def.getPackages().isEmpty() || !def.getDownloads().isEmpty() || !def.getRun().isEmpty()
                || !def.getRunAsUser().isEmpty() || !def.getFiles().isEmpty();
    }
}
