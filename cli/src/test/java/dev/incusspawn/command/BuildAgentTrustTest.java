package dev.incusspawn.command;

import dev.incusspawn.config.ImageDef;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.tool.AntigravitySetup;
import dev.incusspawn.tool.ClaudeSetup;
import dev.incusspawn.tool.CodexSetup;
import dev.incusspawn.tool.ToolDef;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

/**
 * Which agents' configs a build touches once the template's repositories are cloned: each agent
 * the template has trusts the clones, and a build spends no exec on an agent it does not have.
 * Both build paths run whole, against a fake guest where every agent's config exists.
 */
@ExtendWith(IsolatedHome.class)
class BuildAgentTrustTest {

    private static final String BUILD = "tpl-child-rebuilding";
    private static final String CLONE = "/home/agentuser/proj";
    private static final String CLONED = "echo the-repos-are-cloned";

    /** Each agent's tool, under the name its own setup gives, and the config that trusts a clone. */
    private static final Map<ToolSetup, String> CONFIGS = new LinkedHashMap<>();
    static {
        CONFIGS.put(new ClaudeSetup(), ClaudeSetup.CLAUDE_JSON_PATH);
        CONFIGS.put(new CodexSetup(), CodexSetup.CONFIG_PATH);
        CONFIGS.put(new AntigravitySetup(), AntigravitySetup.SETTINGS_PATH);
    }

    private final FakeIncusDaemon daemon = new FakeIncusDaemon().servesExecs()
            .execOutput("rpm -q --quiet " + GuestFlushes.PACKAGE, "present");

    @ParameterizedTest
    @CsvSource({
            "none, false", "claude, false", "codex, false", "antigravity, false",
            "none, true", "claude, true", "codex, true", "antigravity, true"})
    void aBuildTrustsTheClonesInTheAgentsItHasAndTouchesNoOther(String agent, boolean fromScratch) throws Exception {
        var tools = Files.createDirectories(ToolDefLoader.userToolsDir());
        for (var entry : CONFIGS.entrySet()) {
            // Only the tool's name counts here: its own setup would download the agent and read its config too
            var name = entry.getKey().name();
            Files.writeString(tools.resolve(name + ".yaml"), "name: " + name + "\n");
            daemon.execOutput(entry.getValue(), "{}");
        }
        var cmd = new BuildCommand() {
            @Override
            void cloneRepos(Container container, ImageDef imageDef, Map<String, ImageDef> defs, MachineType machineType) {
                container.sh(CLONED);
            }
        };
        cmd.incus = spy(daemon.client());
        cmd.toolDefLoader = new ToolDefLoader();
        doReturn("").when(cmd.incus).waitForReady(anyString(), any(), any(), any());

        // A container on a VM template sets up the whole chain itself: the other build path
        var parent = template("tpl-parent", null, fromScratch ? "vm" : null);
        if (fromScratch) parent.setImage("images:fedora/44");
        else daemon.container("tpl-parent", Map.of());
        var child = template("tpl-child", "tpl-parent", fromScratch ? "container" : null);
        if (!agent.equals("none")) child.setTools(List.of(new ToolDef.ToolRef(agent)));
        var repo = new ImageDef.RepoEntry();
        repo.setUrl("https://github.com/example/proj.git");
        repo.setPath("~/proj");
        child.setRepos(List.of(repo));

        cmd.activeBuild = new BuildCommand.ActiveBuild(BUILD, "tpl-child", MachineType.CONTAINER, List::of);
        RecordingOutput.during(() -> cmd.buildInto(child, Map.of("tpl-parent", parent, "tpl-child", child), InstanceName.of(BUILD)));

        var commands = daemon.execs().stream().map(e -> String.join(" ", e.command())).toList();
        var afterClone = commands.subList(commands.lastIndexOf(commands.stream()
                .filter(c -> c.contains(CLONED)).findFirst().orElseThrow()) + 1, commands.size());
        CONFIGS.forEach((setup, config) -> {
            var touching = afterClone.stream().filter(c -> c.contains(config)).toList();
            if (setup.name().equals(agent)) {
                assertTrue(touching.stream().anyMatch(c -> c.contains(CLONE)), () -> config + " trusts the clone: " + touching);
            } else {
                assertEquals(List.of(), touching, "nothing touches the config of " + setup.name());
            }
        });
        if (agent.equals("claude")) {
            assertEquals(2, afterClone.stream().filter(c -> c.contains(ClaudeSetup.CLAUDE_JSON_PATH) && c.contains("cat ")
                    && !c.contains(CLONE)).count(), "read once for the trust and once for the autocompact notice");
        }
    }

    private static ImageDef template(String name, String parent, String type) {
        var def = new ImageDef();
        def.setName(name);
        def.setParent(parent);
        def.setType(type);
        return def;
    }
}
