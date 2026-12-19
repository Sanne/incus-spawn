package dev.incusspawn.command;

import dev.incusspawn.config.ImageDef;
import dev.incusspawn.incus.Container;
import dev.incusspawn.tool.BobSetup;
import dev.incusspawn.tool.ToolDef;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.tool.YamlToolSetup;
import dev.incusspawn.util.RecordingOutput;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class BuildToolsTest {

    @Test
    void rejectsNegativeBobTurnsWithMigrationGuidance() {
        var image = new ImageDef();
        image.setName("tpl-bob");
        image.setTools(List.of(new ToolDef.ToolRef("bob", Map.of("max-session-turns", "-1"))));

        var error = assertThrows(IllegalArgumentException.class,
                () -> BuildTools.resolveTools(image, mock(ToolDefLoader.class), List.of(new BobSetup()), true));

        assertEquals("""
                Error in tool 'bob' parameters:
                  Parameter 'max-session-turns' value -1 is less than minimum: 0. Use 0 for unlimited turns.""",
                error.getMessage());
    }

    @Test
    void rejectsBobCheckpointingWithRemovalGuidance() {
        var image = new ImageDef();
        image.setName("tpl-bob");
        var loader = mock(ToolDefLoader.class);
        var tools = List.<ToolSetup>of(new BobSetup());
        for (var value : List.of("true", "false")) {
            image.setTools(List.of(new ToolDef.ToolRef("bob", Map.of("checkpointing", value))));

            var error = assertThrows(IllegalArgumentException.class,
                    () -> BuildTools.resolveTools(image, loader, tools, true));

            assertEquals("""
                    Error in tool 'bob' parameters:
                      Unknown parameter: checkpointing. Bob Shell 2.1 does not support checkpointing. Remove it from the bob tool parameters.""",
                    error.getMessage());
        }
    }

    // --- conflictingTools ---

    /** docker lists podman under conflicts: a template listing both is refused once, the declaring tool named first. */
    @Test
    void dockerAndPodmanInOneTemplateConflict() throws Exception {
        var template = ImageDef.parseYaml("name: tpl-both\ntools:\n  - podman\n  - docker\n");

        var lines = BuildTools.conflictingTools(template, Map.of("tpl-both", template), new ToolDefLoader(), List.of());

        assertEquals(List.of("template 'tpl-both' installs both 'docker' and 'podman', which cannot share an image:"
                + " 'docker' lists 'podman' under 'conflicts'."), lines);
    }

    /** The whole chain counts: a parent's podman clashes with the child's docker, and the line names the parent. */
    @Test
    void anAncestorsToolConflictsWithTheChilds() throws Exception {
        var parent = ImageDef.parseYaml("name: tpl-parent\ntools:\n  - podman: {compose: true}\n");
        var child = ImageDef.parseYaml("name: tpl-child\nparent: tpl-parent\ntools:\n  - docker\n");

        var lines = BuildTools.conflictingTools(child, Map.of("tpl-parent", parent, "tpl-child", child),
                new ToolDefLoader(), List.of());

        assertEquals(List.of("template 'tpl-child' installs both 'docker' and 'podman' (from 'tpl-parent'),"
                + " which cannot share an image: 'docker' lists 'podman' under 'conflicts'."), lines);
    }

    @Test
    void dockerAloneConflictsWithNothing() throws Exception {
        var template = ImageDef.parseYaml("name: tpl-docker\ntools:\n  - docker: {compose: true}\n");

        assertEquals(List.of(), BuildTools.conflictingTools(template, Map.of("tpl-docker", template),
                new ToolDefLoader(), List.of()));
    }

    // --- collectEffectiveTools ---

    @Test
    void collectEffectiveToolsNoTools() {
        var imageDef = new ImageDef();
        imageDef.setName("tpl-empty");

        var toolDefLoader = mock(ToolDefLoader.class);
        var result = BuildTools.collectEffectiveTools(imageDef, java.util.Map.of(),
                toolDefLoader, java.util.List.of());
        assertTrue(result.effective().isEmpty());
        assertTrue(result.ancestors().isEmpty());
    }

    @Test
    void collectEffectiveToolsNoParent() {
        var tool = BuildCommandTest.simpleToolSetup("maven");
        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("maven")).thenReturn(tool);

        var imageDef = new ImageDef();
        imageDef.setName("tpl-root");
        imageDef.setTools(List.of(new ToolDef.ToolRef("maven")));

        var result = BuildTools.collectEffectiveTools(imageDef, java.util.Map.of(),
                toolDefLoader, java.util.List.of());
        assertEquals(1, result.effective().size());
        assertEquals("maven", result.effective().get(0).name());
        assertTrue(result.ancestors().isEmpty());
    }

    @Test
    void collectEffectiveToolsDeduplicatesSameParams() {
        var tool = BuildCommandTest.simpleToolSetup("maven");
        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("maven")).thenReturn(tool);

        var parent = new ImageDef();
        parent.setName("tpl-parent");
        parent.setTools(List.of(new ToolDef.ToolRef("maven")));

        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");
        child.setTools(List.of(new ToolDef.ToolRef("maven")));

        var defs = java.util.Map.of("tpl-parent", parent, "tpl-child", child);
        var result = BuildTools.collectEffectiveTools(child, defs,
                toolDefLoader, java.util.List.of());
        assertTrue(result.effective().isEmpty(),
                "Tool 'maven' already in parent should be excluded");
        assertEquals(1, result.ancestors().size());
        assertEquals("maven", result.ancestors().get(0).name());
    }

    @Test
    void collectEffectiveToolsDeduplicatesAcrossGrandparent() {
        var tool1 = BuildCommandTest.simpleToolSetup("maven");
        var tool2 = BuildCommandTest.simpleToolSetup("gh");
        var tool3 = BuildCommandTest.simpleToolSetup("podman");
        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("maven")).thenReturn(tool1);
        when(toolDefLoader.find("gh")).thenReturn(tool2);
        when(toolDefLoader.find("podman")).thenReturn(tool3);

        var grandparent = new ImageDef();
        grandparent.setName("tpl-grandparent");
        grandparent.setTools(List.of(new ToolDef.ToolRef("maven")));

        var parent = new ImageDef();
        parent.setName("tpl-parent");
        parent.setParent("tpl-grandparent");
        parent.setTools(List.of(new ToolDef.ToolRef("gh")));

        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");
        child.setTools(List.of(new ToolDef.ToolRef("maven"), new ToolDef.ToolRef("gh"),
                new ToolDef.ToolRef("podman")));

        var defs = java.util.Map.of(
                "tpl-grandparent", grandparent,
                "tpl-parent", parent,
                "tpl-child", child);
        var result = BuildTools.collectEffectiveTools(child, defs,
                toolDefLoader, java.util.List.of());
        assertEquals(1, result.effective().size());
        assertEquals("podman", result.effective().get(0).name(),
                "Only podman should remain after deduplication");
        assertEquals(2, result.ancestors().size());
    }

    @Test
    void collectEffectiveToolsErrorsOnDifferentParams() {
        var memParam = new ToolDef.ParameterDef();
        memParam.setType("string");

        var tool = new ToolSetup() {
            @Override public String name() { return "idea-backend"; }
            @Override public void install(Container container, java.util.Map<String, String> params) {}
            @Override public java.util.Map<String, ToolDef.ParameterDef> parameters() {
                return java.util.Map.of("memory", memParam);
            }
        };
        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("idea-backend")).thenReturn(tool);

        var parent = new ImageDef();
        parent.setName("tpl-parent");
        parent.setTools(List.of(new ToolDef.ToolRef("idea-backend",
                java.util.Map.of("memory", "4g"))));

        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");
        child.setTools(List.of(new ToolDef.ToolRef("idea-backend",
                java.util.Map.of("memory", "8g"))));

        var defs = java.util.Map.of("tpl-parent", parent, "tpl-child", child);
        var ex = assertThrows(IllegalArgumentException.class,
                () -> BuildTools.collectEffectiveTools(child, defs,
                        toolDefLoader, java.util.List.of()));
        assertTrue(ex.getMessage().contains("idea-backend"));
        assertTrue(ex.getMessage().contains("tpl-parent"));
        assertTrue(ex.getMessage().contains("different parameters"));
    }

    @Test
    void collectEffectiveToolsAllowsReconfigurableParamOverride() {
        var modelParam = new ToolDef.ParameterDef();
        modelParam.setType("string");
        modelParam.setOptional(true);
        modelParam.setReconfigurable(true);

        var tool = new ToolSetup() {
            @Override public String name() { return "claude"; }
            @Override public void install(Container container, java.util.Map<String, String> params) {}
            @Override public java.util.Map<String, ToolDef.ParameterDef> parameters() {
                return java.util.Map.of("model", modelParam);
            }
        };
        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("claude")).thenReturn(tool);

        var parent = new ImageDef();
        parent.setName("tpl-parent");
        parent.setTools(List.of(new ToolDef.ToolRef("claude")));

        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");
        child.setTools(List.of(new ToolDef.ToolRef("claude",
                java.util.Map.of("model", "claude-sonnet-4-6"))));

        var defs = java.util.Map.of("tpl-parent", parent, "tpl-child", child);
        var result = BuildTools.collectEffectiveTools(child, defs,
                toolDefLoader, java.util.List.of());
        assertEquals(1, result.effective().size());
        assertEquals("claude", result.effective().get(0).name());
        assertTrue(result.effective().get(0).reconfigureOnly(),
                "Override of reconfigurable param should be marked reconfigureOnly");
        assertEquals("claude-sonnet-4-6", result.effective().get(0).parameters().get("model"));
    }

    /**
     * The reproduction of #2829: a child setting only the heap of a parent's {@code idea-backend}
     * with {@code index-mcp: true} reconfigures the heap, and keeps the plugin, which it cannot
     * change, rather than failing over a default it never set.
     */
    @Test
    void aChildSetsTheHeapOfItsParentsIdeaBackend() throws Exception {
        var parent = ImageDef.parseYaml("name: tpl-parent\ntools:\n  - idea-backend: {index-mcp: true}\n");
        var child = ImageDef.parseYaml("name: tpl-child\nparent: tpl-parent\ntools:\n  - idea-backend: {memory: 8g}\n");
        var loader = new ToolDefLoader();

        var result = BuildTools.collectEffectiveTools(child, Map.of("tpl-parent", parent, "tpl-child", child),
                loader, List.of());

        var idea = result.effective().stream().filter(t -> t.name().equals("idea-backend")).findFirst().orElseThrow();
        assertTrue(idea.reconfigureOnly());
        assertEquals(Map.of("memory", "8g", "index-mcp", "true"), idea.parameters());
    }

    /**
     * The reproduction of #2934: a child changing {@code mode} of a parent's YAML tool keeps the
     * {@code size} the parent set, which has no default, so the tool's steps never read it empty;
     * a grandparent's value carries down past a parent that leaves it out the same way.
     */
    @Test
    void aChildKeepsTheParentsValueOfADefaultlessReconfigurableParameter() throws Exception {
        var tool = ToolDef.loadFromStream(new java.io.ByteArrayInputStream("""
                name: sized
                parameters:
                  size: {type: string, reconfigurable: true}
                  mode: {type: string, default: a, reconfigurable: true}
                run_as_user:
                  - echo ${param_size}-${param_mode} > ~/v
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var loader = mock(ToolDefLoader.class);
        when(loader.find("sized")).thenReturn(new YamlToolSetup(tool));
        var gp = ImageDef.parseYaml("name: tpl-gp\ntools:\n  - sized: {size: \"4\"}\n");
        var parent = ImageDef.parseYaml("name: tpl-parent\nparent: tpl-gp\ntools:\n  - sized: {mode: c}\n");
        var child = ImageDef.parseYaml("name: tpl-child\nparent: tpl-parent\ntools:\n  - sized: {mode: b}\n");

        var direct = BuildTools.collectEffectiveTools(parent, Map.of("tpl-gp", gp, "tpl-parent", parent),
                loader, List.of()).effective().getFirst();
        var past = BuildTools.collectEffectiveTools(child, Map.of("tpl-gp", gp, "tpl-parent", parent, "tpl-child", child),
                loader, List.of()).effective().getFirst();

        assertTrue(direct.reconfigureOnly());
        assertEquals(Map.of("size", "4", "mode", "c"), direct.parameters());
        assertEquals(Map.of("size", "4", "mode", "b"), past.parameters());
    }

    /** {@code sized}, a YAML tool with a defaultless {@code size} and a defaulted {@code mode}, and {@code needs-8} and {@code needs-b}, requiring it with one of them each. */
    private static ToolDefLoader sizedTools() throws Exception {
        var tool = ToolDef.loadFromStream(new java.io.ByteArrayInputStream("""
                name: sized
                parameters:
                  size: {type: string, reconfigurable: true}
                  mode: {type: string, default: a, reconfigurable: true}
                """.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        var loader = mock(ToolDefLoader.class);
        when(loader.find("sized")).thenReturn(new YamlToolSetup(tool));
        when(loader.find("needs-8")).thenReturn(yamlToolRequiring("needs-8", new ToolDef.ToolRef("sized", Map.of("size", "8"))));
        when(loader.find("needs-b")).thenReturn(yamlToolRequiring("needs-b", new ToolDef.ToolRef("sized", Map.of("mode", "b"))));
        return loader;
    }

    /**
     * One precedence per parameter (#2934), three layers deep: a grandparent lists {@code sized}
     * with a mode, and a parent reaches it through a requires entry that writes a size. The parent
     * set the size up, since no explicit entry writes one, and a child changing the mode keeps it.
     */
    @Test
    void aRequiresEntrysParameterNoExplicitEntryWritesCarriesDownEveryLayer() throws Exception {
        var loader = sizedTools();
        var gp = ImageDef.parseYaml("name: tpl-gp\ntools:\n  - sized: {mode: c}\n");
        var parent = ImageDef.parseYaml("name: tpl-parent\nparent: tpl-gp\ntools:\n  - needs-8\n");
        var child = ImageDef.parseYaml("name: tpl-child\nparent: tpl-parent\ntools:\n  - sized: {mode: d}\n");
        var defs = Map.of("tpl-gp", gp, "tpl-parent", parent, "tpl-child", child);

        var parentSized = BuildTools.collectEffectiveTools(parent, defs, loader, List.of()).effective().stream()
                .filter(t -> t.name().equals("sized")).findFirst().orElseThrow();
        var childResult = BuildTools.collectEffectiveTools(child, defs, loader, List.of());

        assertEquals(Map.of("size", "8", "mode", "c"), parentSized.parameters(), "the parent sets the size up");
        assertEquals(Map.of("size", "8", "mode", "c"), childResult.ancestors().stream()
                .filter(t -> t.name().equals("sized")).findFirst().orElseThrow().parameters());
        assertEquals(Map.of("size", "8", "mode", "d"), childResult.effective().getFirst().parameters());
    }

    /** A requires entry reached through a Java tool's dependencies decides what it writes, as one reached through a YAML tool's does. */
    @Test
    void aRequiresEntryReachedThroughAJavaToolDecidesWhatItWrites() throws Exception {
        var loader = sizedTools();
        var javaTool = new ToolSetup() {
            @Override public String name() { return "java-needs-8"; }
            @Override public void install(Container container, java.util.Map<String, String> params) {}
            @Override public List<String> requires() { return List.of("needs-8"); }
        };
        var mixed = ImageDef.parseYaml("name: tpl-mixed\ntools:\n  - java-needs-8\n  - sized: {mode: d}\n");

        var sized = BuildTools.collectEffectiveTools(mixed, Map.of("tpl-mixed", mixed), loader, List.of(javaTool))
                .effective().stream().filter(t -> t.name().equals("sized")).findFirst().orElseThrow();

        assertEquals(Map.of("size", "8", "mode", "d"), sized.parameters());
    }

    /**
     * A requires entry with parameters over an ancestor's requires entry is merged per parameter
     * (#2934): the child's {@code mode} changes the mode alone, and the parent's size stays.
     */
    @Test
    void aRequiresEntryOverAnAncestorsRequiresEntryChangesOnlyWhatItWrites() throws Exception {
        var loader = sizedTools();
        var parent = ImageDef.parseYaml("name: tpl-parent\ntools:\n  - needs-8\n");
        var child = ImageDef.parseYaml("name: tpl-child\nparent: tpl-parent\ntools:\n  - needs-b\n");

        var sized = BuildTools.collectEffectiveTools(child, Map.of("tpl-parent", parent, "tpl-child", child), loader, List.of())
                .effective().stream().filter(t -> t.name().equals("sized")).findFirst().orElseThrow();

        assertTrue(sized.reconfigureOnly());
        assertEquals(Map.of("size", "8", "mode", "b"), sized.parameters());
    }

    /**
     * In one template, an explicit entry and a requires entry each decide what they write: the
     * explicit mode and the required size are merged, with nothing reported, and two requires
     * entries writing different parameters do not conflict.
     */
    @Test
    void entriesOfOneTemplateEachDecideWhatTheyWrite() throws Exception {
        var loader = sizedTools();
        var mixed = ImageDef.parseYaml("name: tpl-mixed\ntools:\n  - needs-8\n  - sized: {mode: d}\n");
        var both = ImageDef.parseYaml("name: tpl-both\ntools:\n  - needs-8\n  - needs-b\n");

        var recorded = RecordingOutput.during(() -> {
            var sized = BuildTools.collectEffectiveTools(mixed, Map.of("tpl-mixed", mixed), loader, List.of())
                    .effective().stream().filter(t -> t.name().equals("sized")).findFirst().orElseThrow();
            assertEquals(Map.of("size", "8", "mode", "d"), sized.parameters());
            var fromBoth = BuildTools.collectEffectiveTools(both, Map.of("tpl-both", both), loader, List.of())
                    .effective().stream().filter(t -> t.name().equals("sized")).findFirst().orElseThrow();
            assertEquals(Map.of("size", "8", "mode", "b"), fromBoth.parameters());
        });
        assertEquals(List.of(), recorded.warnings());
    }

    /**
     * The build source records what the build kept: a child listing a parent's tmux with
     * {@code auto_attach: true} bare keeps auto-attach, which a child cannot change, so its shell
     * still attaches rather than reading the default the child never wrote.
     */
    @Test
    void theBuildSourceRecordsTheParentsFixedParameters() throws Exception {
        var grandparent = ImageDef.parseYaml("name: tpl-gp\ntools:\n  - tmux: {auto_attach: true}\n");
        var parent = ImageDef.parseYaml("name: tpl-parent\nparent: tpl-gp\ntools:\n  - tmux\n");
        var child = ImageDef.parseYaml("name: tpl-child\nparent: tpl-parent\ntools:\n  - tmux\n");
        var defs = Map.of("tpl-gp", grandparent, "tpl-parent", parent, "tpl-child", child);
        var cmd = new BuildCommand();
        cmd.toolDefLoader = new ToolDefLoader();
        cmd.toolSetups = List.of();

        var source = cmd.collectBuildSource(child, defs);

        assertEquals("true", source.getToolInstances().get("tmux").getParameterValues().get("auto_attach"));
    }

    /**
     * Three layers, the grandparent enabling {@code index-mcp} and the parent setting only the
     * heap: the plugin carries down past the parent, so a child that writes {@code index-mcp: true}
     * builds, one that writes {@code false} is refused, and one that leaves it out keeps it, the
     * build source recording what the build reconfigures with.
     */
    @Test
    void aFixedParameterCarriesDownEveryLayer() throws Exception {
        var gp = ImageDef.parseYaml("name: tpl-gp\ntools:\n  - idea-backend: {index-mcp: true}\n");
        var parent = ImageDef.parseYaml("name: tpl-parent\nparent: tpl-gp\ntools:\n  - idea-backend: {memory: 8g}\n");
        var cmd = new BuildCommand();
        cmd.toolDefLoader = new ToolDefLoader();
        cmd.toolSetups = List.of();

        for (var entry : List.of("{memory: 4g, index-mcp: true}", "{memory: 4g}")) {
            var child = ImageDef.parseYaml("name: tpl-child\nparent: tpl-parent\ntools:\n  - idea-backend: " + entry + "\n");
            var defs = Map.of("tpl-gp", gp, "tpl-parent", parent, "tpl-child", child);

            var idea = cmd.collectEffectiveTools(child, defs).effective().stream()
                    .filter(t -> t.name().equals("idea-backend")).findFirst().orElseThrow();

            assertTrue(idea.reconfigureOnly(), entry);
            assertEquals(Map.of("memory", "4g", "index-mcp", "true"), idea.parameters(), entry);
            assertEquals(idea.parameters(), cmd.collectBuildSource(child, defs).getToolInstances()
                    .get("idea-backend").getParameterValues(), entry + ": the build source records what the build used");
        }

        var child = ImageDef.parseYaml("name: tpl-child\nparent: tpl-parent\ntools:\n  - idea-backend: {memory: 4g, index-mcp: false}\n");
        var ex = assertThrows(IllegalArgumentException.class, () -> cmd.collectEffectiveTools(child,
                Map.of("tpl-gp", gp, "tpl-parent", parent, "tpl-child", child)));
        assertTrue(ex.getMessage().contains("different parameters"), ex.getMessage());
    }

    /** Listing the tool again with nothing it may change set differently does not set it up again. */
    @Test
    void aChildListingTheParentsIdeaBackendAsItIsReconfiguresNothing() throws Exception {
        var parent = ImageDef.parseYaml("name: tpl-parent\ntools:\n  - idea-backend: {index-mcp: true}\n");
        var child = ImageDef.parseYaml("name: tpl-child\nparent: tpl-parent\ntools:\n  - idea-backend\n");

        var result = BuildTools.collectEffectiveTools(child, Map.of("tpl-parent", parent, "tpl-child", child),
                new ToolDefLoader(), List.of());

        assertTrue(result.effective().stream().noneMatch(t -> t.name().equals("idea-backend")), result.effective().toString());
    }

    /**
     * A child's entry changes only what it writes, for a Java tool as for a YAML one (#2934): a
     * child listing Pi with only a model keeps the parent's provider, and one changing only Claude's
     * effort keeps the model and advisor model its parent chose.
     */
    @Test
    void aChildsEntryChangesOnlyWhatItWrites() throws Exception {
        var parent = ImageDef.parseYaml("name: tpl-parent\ntools:\n  - pi: {provider: openai, model: gpt-x}\n"
                + "  - claude: {model: claude-sonnet-5-5, advisor-model: opus}\n");
        var child = ImageDef.parseYaml("name: tpl-child\nparent: tpl-parent\ntools:\n  - pi: {model: zai-org/glm-5-3}\n"
                + "  - claude: {effort: high}\n");
        var result = BuildTools.collectEffectiveTools(child, Map.of("tpl-parent", parent, "tpl-child", child),
                mock(ToolDefLoader.class), List.of(new dev.incusspawn.tool.PiSetup(), new dev.incusspawn.tool.ClaudeSetup()));

        var pi = result.effective().stream().filter(t -> t.name().equals("pi")).findFirst().orElseThrow();
        assertTrue(pi.reconfigureOnly());
        assertEquals("openai", pi.parameters().get("provider"));
        assertEquals("zai-org/glm-5-3", pi.parameters().get("model"));
        var claude = result.effective().stream().filter(t -> t.name().equals("claude")).findFirst().orElseThrow();
        assertEquals("claude-sonnet-5-5", claude.parameters().get("model"));
        assertEquals("opus", claude.parameters().get("advisor-model"));
        assertEquals("high", claude.parameters().get("effort"));
    }

    /**
     * Pi's model follows its provider (#2934): a child changing only the effort keeps the parent's
     * provider and model together, and one changing the provider gets that provider's default
     * model, never the parent's model on another provider.
     */
    @Test
    void piKeepsItsModelWithItsProviderAndDropsItWhenTheProviderChanges() throws Exception {
        var parent = ImageDef.parseYaml("name: tpl-parent\ntools:\n  - pi: {provider: openai, model: gpt-x}\n");
        for (var entry : List.of("{effort: high}", "{provider: anthropic}")) {
            var child = ImageDef.parseYaml("name: tpl-child\nparent: tpl-parent\ntools:\n  - pi: " + entry + "\n");
            var pi = BuildTools.collectEffectiveTools(child, Map.of("tpl-parent", parent, "tpl-child", child),
                    mock(ToolDefLoader.class), List.of(new dev.incusspawn.tool.PiSetup()))
                    .effective().stream().filter(t -> t.name().equals("pi")).findFirst().orElseThrow();
            if (entry.contains("effort")) {
                assertEquals("openai", pi.parameters().get("provider"), entry);
                assertEquals("gpt-x", pi.parameters().get("model"), entry);
                assertEquals("high", pi.parameters().get("effort"), entry);
            } else {
                assertEquals("anthropic", pi.parameters().get("provider"), entry);
                assertFalse(pi.parameters().containsKey("model"), entry + ": " + pi.parameters());
            }
        }
    }

    /**
     * opencode's model, small model and effort follow its provider (#2934): a child changing only
     * the provider gets the new provider's defaults for all three, so a parent's effort with no
     * model does not fail the child's build off {@code anthropic}.
     */
    @Test
    void opencodesModelsAndEffortFollowItsProvider() throws Exception {
        var parent = ImageDef.parseYaml("name: tpl-parent\ntools:\n  - opencode: {model: claude-x, small-model: claude-y, effort: high}\n");
        var child = ImageDef.parseYaml("name: tpl-child\nparent: tpl-parent\ntools:\n  - opencode: {provider: openai}\n");
        var opencode = BuildTools.collectEffectiveTools(child, Map.of("tpl-parent", parent, "tpl-child", child),
                mock(ToolDefLoader.class), List.of(new dev.incusspawn.tool.OpencodeSetup()))
                .effective().stream().filter(t -> t.name().equals("opencode")).findFirst().orElseThrow();
        assertEquals("openai", opencode.parameters().get("provider"));
        for (var key : List.of("model", "small-model", "effort")) {
            assertFalse(opencode.parameters().containsKey(key), key + ": " + opencode.parameters());
        }
    }

    /** A written null resets a parameter to the tool's default, so a child can drop what an ancestor set (#2934). */
    @Test
    void aNullResetsAParameterToItsDefault() throws Exception {
        var parent = ImageDef.parseYaml("name: tpl-parent\ntools:\n  - claude: {model: claude-sonnet-5-5, effort: high}\n");
        var child = ImageDef.parseYaml("name: tpl-child\nparent: tpl-parent\ntools:\n  - claude: {model: null, effort: null}\n");
        var claude = BuildTools.collectEffectiveTools(child, Map.of("tpl-parent", parent, "tpl-child", child),
                mock(ToolDefLoader.class), List.of(new dev.incusspawn.tool.ClaudeSetup()))
                .effective().stream().filter(t -> t.name().equals("claude")).findFirst().orElseThrow();
        assertTrue(claude.reconfigureOnly());
        assertFalse(claude.parameters().containsKey("model"), claude.parameters().toString());
        assertFalse(claude.parameters().containsKey("effort"), claude.parameters().toString());
    }

    /** A tool with one parameter, {@code model}, defaulting to {@code stock}, reconfigurable or not. */
    static ToolSetup toolWithModel(String name, boolean reconfigurable) {
        var modelParam = new ToolDef.ParameterDef();
        modelParam.setType("string");
        modelParam.setDefault("stock");
        modelParam.setReconfigurable(reconfigurable);
        return new ToolSetup() {
            @Override public String name() { return name; }
            @Override public void install(Container container, java.util.Map<String, String> params) {}
            @Override public java.util.Map<String, ToolDef.ParameterDef> parameters() {
                return java.util.Map.of("model", modelParam);
            }
        };
    }

    /** A YAML tool requiring each of {@code requires}. */
    static ToolSetup yamlToolRequiring(String name, ToolDef.ToolRef... requires) {
        var def = new ToolDef();
        def.setName(name);
        def.setRequires(List.of(requires));
        return new YamlToolSetup(def);
    }

    /** Parent pins {@code sshd}'s model and lists {@code orca}; the child lists {@code orca}, requiring {@code sshd} as given. */
    private static BuildTools.ToolResolution childReachingPinnedSshd(boolean reconfigurable,
                                                                      ToolDef.ToolRef orcaRequires) {
        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("sshd")).thenReturn(toolWithModel("sshd", reconfigurable));
        when(toolDefLoader.find("orca")).thenReturn(yamlToolRequiring("orca", orcaRequires));

        var parent = new ImageDef();
        parent.setName("tpl-p");
        parent.setTools(List.of(new ToolDef.ToolRef("sshd", java.util.Map.of("model", "pinned")),
                new ToolDef.ToolRef("orca")));

        var child = new ImageDef();
        child.setName("tpl-c");
        child.setParent("tpl-p");
        child.setTools(List.of(new ToolDef.ToolRef("orca")));

        return BuildTools.collectEffectiveTools(child, java.util.Map.of("tpl-p", parent, "tpl-c", child),
                toolDefLoader, List.of());
    }

    /**
     * A dependency the child reaches only through a {@code requires} entry without parameters
     * only has to be installed: the parent's pin stays, rather than being reconfigured back to
     * the defaults (#1906).
     */
    @Test
    void aParameterlessTransitiveDependencyKeepsTheParentsReconfigurablePin() {
        var result = childReachingPinnedSshd(true, new ToolDef.ToolRef("sshd"));
        assertEquals(List.of(), result.effective().stream().map(BuildTools.ResolvedTool::name).toList(),
                "sshd and orca are inherited unchanged");
    }

    /** Nor is it an error when the parent's parameter cannot be reconfigured. */
    @Test
    void aParameterlessTransitiveDependencyAcceptsTheParentsFixedParameters() {
        var result = childReachingPinnedSshd(false, new ToolDef.ToolRef("sshd"));
        assertTrue(result.effective().isEmpty());
    }

    /** An ancestor's explicit entry beats a {@code requires} entry with parameters of an unchanged tool (#1909). */
    @Test
    void anAncestorsExplicitPinBeatsATransitiveDependencyWithParameters() {
        var result = childReachingPinnedSshd(true,
                new ToolDef.ToolRef("sshd", java.util.Map.of("model", "other")));
        assertTrue(result.effective().isEmpty(), "nothing is set up again");
        var sshd = result.ancestors().stream().filter(t -> t.name().equals("sshd")).findFirst().orElseThrow();
        assertEquals(java.util.Map.of("model", "pinned"), sshd.parameters());
    }

    /** The same holds for a parameter that is not reconfigurable: the build succeeds. */
    @Test
    void anAncestorsExplicitPinBeatsAFixedTransitiveParameterWithoutError() {
        var result = childReachingPinnedSshd(false,
                new ToolDef.ToolRef("sshd", java.util.Map.of("model", "other")));
        assertTrue(result.effective().isEmpty());
    }

    /**
     * A parent lists the tool bare, and a child's dependency requires it with another value of a
     * parameter. One a child cannot change keeps the installed value with a warning, rather than
     * failing the build over a dependency's wish (#1909); a reconfigurable one is the requires
     * entry's to decide, since no explicit entry writes it (#2934).
     */
    @Test
    void aBareAncestorEntryKeepsAFixedParameterOnlyAChildsRequiresEntryWrites() {
        for (var reconfigurable : List.of(false, true)) {
            var toolDefLoader = mock(ToolDefLoader.class);
            when(toolDefLoader.find("sshd")).thenReturn(toolWithModel("sshd", reconfigurable));
            when(toolDefLoader.find("orca")).thenReturn(yamlToolRequiring("orca",
                    new ToolDef.ToolRef("sshd", java.util.Map.of("model", "other"))));
            var parent = new ImageDef();
            parent.setName("tpl-p");
            parent.setTools(List.of(new ToolDef.ToolRef("sshd")));
            var child = new ImageDef();
            child.setName("tpl-c");
            child.setParent("tpl-p");
            child.setTools(List.of(new ToolDef.ToolRef("orca")));

            var result = new BuildTools.ToolResolution[1];
            var recorded = RecordingOutput.during(() -> result[0] = BuildTools.collectEffectiveTools(child,
                    java.util.Map.of("tpl-p", parent, "tpl-c", child), toolDefLoader, List.of()));
            var sshd = result[0].effective().stream().filter(t -> t.name().equals("sshd")).findFirst();
            if (reconfigurable) {
                assertEquals(java.util.Map.of("model", "other"), sshd.orElseThrow().parameters());
                assertEquals(List.of(), recorded.warnings());
            } else {
                assertTrue(sshd.isEmpty(), result[0].effective().toString());
                assertEquals(List.of("The tool sshd keeps the parameters {model=stock} that template tpl-p set up, not the"
                        + " {model=other} a requires entry asks for. A child template cannot change model, so set it in the tools of template tpl-p."),
                        recorded.warnings());
            }
        }
    }

    /**
     * A grandchild sees the fixed value its parent kept back from a requires entry, the one the
     * image holds, in the build and in every reader of the chain's parameters.
     */
    @Test
    void aGrandchildSeesTheFixedValueItsParentKept() {
        var toolDefLoader = mock(ToolDefLoader.class);
        var sshdTool = toolWithModel("sshd", false);
        when(toolDefLoader.find("sshd")).thenReturn(sshdTool);
        when(toolDefLoader.find("orca")).thenReturn(yamlToolRequiring("orca",
                new ToolDef.ToolRef("sshd", java.util.Map.of("model", "other"))));
        var parent = new ImageDef();
        parent.setName("tpl-p");
        parent.setTools(List.of(new ToolDef.ToolRef("sshd")));
        var child = new ImageDef();
        child.setName("tpl-c");
        child.setParent("tpl-p");
        child.setTools(List.of(new ToolDef.ToolRef("orca")));
        var grandchild = new ImageDef();
        grandchild.setName("tpl-g");
        grandchild.setParent("tpl-c");
        grandchild.setTools(List.of(new ToolDef.ToolRef("sshd")));
        var defs = java.util.Map.of("tpl-p", parent, "tpl-c", child, "tpl-g", grandchild);

        var result = new BuildTools.ToolResolution[1];
        RecordingOutput.during(() -> result[0] = BuildTools.collectEffectiveTools(grandchild, defs, toolDefLoader, List.of()));
        var sshd = result[0].ancestors().stream().filter(t -> t.name().equals("sshd")).findFirst().orElseThrow();
        assertEquals(java.util.Map.of("model", "stock"), sshd.parameters());
        assertEquals(List.of(), result[0].effective());
        var find = BuildTools.finder(toolDefLoader, List.of());
        assertEquals(java.util.Map.of(), dev.incusspawn.tool.ChainParameters.chosen(grandchild, defs, sshdTool, find));
    }

    /**
     * A template that lists the tool already is told to set a parameter it can change on its entry,
     * not to list the tool; one it cannot change is the ancestor's to set.
     */
    @Test
    void theWarningNamesTheEntryWhenTheTemplateListsTheToolAlready() {
        for (var reconfigurable : List.of(true, false)) {
            var toolDefLoader = mock(ToolDefLoader.class);
            when(toolDefLoader.find("sshd")).thenReturn(toolWithModel("sshd", reconfigurable));
            when(toolDefLoader.find("orca")).thenReturn(yamlToolRequiring("orca",
                    new ToolDef.ToolRef("sshd", java.util.Map.of("model", "other"))));
            var parent = new ImageDef();
            parent.setName("tpl-p");
            parent.setTools(List.of(new ToolDef.ToolRef("sshd", java.util.Map.of("model", "pinned"))));
            var child = new ImageDef();
            child.setName("tpl-c");
            child.setParent("tpl-p");
            child.setTools(List.of(new ToolDef.ToolRef("sshd"), new ToolDef.ToolRef("orca")));

            var recorded = RecordingOutput.during(() -> assertEquals(List.of("orca"), BuildTools.collectEffectiveTools(child,
                    java.util.Map.of("tpl-p", parent, "tpl-c", child), toolDefLoader, List.of()).effective().stream()
                    .map(BuildTools.ResolvedTool::name).toList()));
            assertEquals(List.of("The tool sshd keeps the parameters {model=pinned} that template tpl-p set up, not the"
                    + " {model=other} a requires entry asks for. " + (reconfigurable
                            ? "To change them, set model on its entry in this template's tools."
                            : "A child template cannot change model, so set it in the tools of template tpl-p.")),
                    recorded.warnings());
        }
    }

    /** A requires entry's reset of a fixed parameter an ancestor pinned is kept back with the same warning, never silently. */
    @Test
    void anOverriddenRequiresResetIsWarnedAbout() {
        var reset = new java.util.HashMap<String, String>();
        reset.put("model", null);
        var recorded = RecordingOutput.during(() -> assertTrue(childReachingPinnedSshd(false,
                new ToolDef.ToolRef("sshd", reset)).effective().isEmpty()));
        assertEquals(List.of("The tool sshd keeps the parameters {model=pinned} that template tpl-p set up, not the"
                + " {model=null} a requires entry asks for. A child template cannot change model, so set it in the tools of template tpl-p."),
                recorded.warnings());
    }

    /**
     * A kept fixed parameter keeps the parameters that follow it as installed too, rather than
     * the defaults the requires entry's write of it reset them to.
     */
    @Test
    void aKeptFixedParameterKeepsItsFollowers() {
        var leader = new ToolDef.ParameterDef();
        leader.setType("string");
        leader.setDefault("a");
        var follower = new ToolDef.ParameterDef();
        follower.setType("string");
        follower.setOptional(true);
        follower.setReconfigurable(true);
        var tool = new ToolSetup() {
            @Override public String name() { return "led"; }
            @Override public void install(Container container, java.util.Map<String, String> params) {}
            @Override public java.util.Map<String, ToolDef.ParameterDef> parameters() {
                return java.util.Map.of("leader", leader, "follower", follower);
            }
            @Override public java.util.Map<String, List<String>> followingParameters() {
                return java.util.Map.of("leader", List.of("follower"));
            }
        };
        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("led")).thenReturn(tool);
        when(toolDefLoader.find("needs-led")).thenReturn(yamlToolRequiring("needs-led",
                new ToolDef.ToolRef("led", java.util.Map.of("leader", "b"))));
        when(toolDefLoader.find("needs-x")).thenReturn(yamlToolRequiring("needs-x",
                new ToolDef.ToolRef("led", java.util.Map.of("follower", "x"))));
        // The parent lists led bare, and its follower comes from a requires entry, which the child's would outrank
        var parent = new ImageDef();
        parent.setName("tpl-p");
        parent.setTools(List.of(new ToolDef.ToolRef("led"), new ToolDef.ToolRef("needs-x")));
        var child = new ImageDef();
        child.setName("tpl-c");
        child.setParent("tpl-p");
        child.setTools(List.of(new ToolDef.ToolRef("needs-led")));

        var result = RecordingOutput.during(() -> assertTrue(BuildTools.collectEffectiveTools(child,
                java.util.Map.of("tpl-p", parent, "tpl-c", child), toolDefLoader, List.of()).effective().stream()
                .noneMatch(t -> t.name().equals("led")), "the installation stays as it is"));
        assertEquals(1, result.warnings().size(), result.warnings().toString());
    }

    /** The child is told why its requires entry's parameters were not applied, and how to apply them. */
    @Test
    void anAncestorsExplicitPinOverATransitiveDependencyIsWarnedAbout() {
        var recorded = RecordingOutput.during(() -> childReachingPinnedSshd(true,
                new ToolDef.ToolRef("sshd", java.util.Map.of("model", "other"))));
        assertEquals(List.of("The tool sshd keeps the parameters {model=pinned} that template tpl-p set up, not the"
                + " {model=other} a requires entry asks for. To change them, list sshd in this template's tools."),
                recorded.warnings());
    }

    /**
     * A tool listed twice with different parameters is an error, even when a requires entry
     * reached it first with the first listing's parameters.
     */
    @Test
    void aToolListedTwiceAfterAMatchingRequiresEntryIsStillAnError() {
        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("sshd")).thenReturn(toolWithModel("sshd", true));
        when(toolDefLoader.find("orca")).thenReturn(
                yamlToolRequiring("orca", new ToolDef.ToolRef("sshd", java.util.Map.of("model", "other"))));
        var imageDef = new ImageDef();
        imageDef.setTools(List.of(new ToolDef.ToolRef("orca"),
                new ToolDef.ToolRef("sshd", java.util.Map.of("model", "other")),
                new ToolDef.ToolRef("sshd", java.util.Map.of("model", "pinned"))));
        var e = assertThrows(IllegalArgumentException.class,
                () -> BuildTools.resolveTools(imageDef, toolDefLoader, true));
        assertTrue(e.getMessage().contains("specified multiple times"), e.getMessage());
    }

    /**
     * A middle template's requires entry with parameters did not reconfigure the grandparent's
     * explicit pin, so the grandchild compares against the pin, not the middle one's parameters (#1909).
     */
    @Test
    void aFartherExplicitPinOutranksANearerTransitiveDependencyWithParameters() {
        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("sshd")).thenReturn(toolWithModel("sshd", true));
        when(toolDefLoader.find("orca")).thenReturn(
                yamlToolRequiring("orca", new ToolDef.ToolRef("sshd", java.util.Map.of("model", "other"))));

        var grandparent = new ImageDef();
        grandparent.setName("tpl-g");
        grandparent.setTools(List.of(new ToolDef.ToolRef("sshd", java.util.Map.of("model", "pinned"))));
        var parent = new ImageDef();
        parent.setName("tpl-p");
        parent.setParent("tpl-g");
        parent.setTools(List.of(new ToolDef.ToolRef("orca")));
        var child = new ImageDef();
        child.setName("tpl-c");
        child.setParent("tpl-p");
        child.setTools(List.of(new ToolDef.ToolRef("sshd", java.util.Map.of("model", "pinned"))));
        var defs = java.util.Map.of("tpl-g", grandparent, "tpl-p", parent, "tpl-c", child);

        var result = BuildTools.collectEffectiveTools(child, defs, toolDefLoader, List.of());
        var sshd = result.ancestors().stream().filter(t -> t.name().equals("sshd")).findFirst().orElseThrow();
        assertEquals(java.util.Map.of("model", "pinned"), sshd.parameters());
        assertTrue(result.effective().isEmpty(), "the child's entry matches what is installed");
    }

    /**
     * A middle template that only implies the tool kept the grandparent's pin, so the grandchild
     * compares against that pin, not the defaults the middle one resolved: a bare entry keeps it,
     * and a reset to the default reconfigures it.
     */
    @Test
    void aMiddleTemplateThatOnlyImpliesAToolKeepsTheGrandparentsPinForTheChild() {
        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("sshd")).thenReturn(toolWithModel("sshd", true));
        when(toolDefLoader.find("orca")).thenReturn(yamlToolRequiring("orca", new ToolDef.ToolRef("sshd")));

        var grandparent = new ImageDef();
        grandparent.setName("tpl-g");
        grandparent.setTools(List.of(new ToolDef.ToolRef("sshd", java.util.Map.of("model", "pinned"))));

        var parent = new ImageDef();
        parent.setName("tpl-p");
        parent.setParent("tpl-g");
        parent.setTools(List.of(new ToolDef.ToolRef("orca")));

        var defaults = new ImageDef();
        defaults.setName("tpl-c");
        defaults.setParent("tpl-p");
        var reset = new java.util.HashMap<String, String>();
        reset.put("model", null);
        defaults.setTools(List.of(new ToolDef.ToolRef("sshd", reset)));
        var defs = java.util.Map.of("tpl-g", grandparent, "tpl-p", parent, "tpl-c", defaults);

        var result = BuildTools.collectEffectiveTools(defaults, defs, toolDefLoader, List.of());
        var sshdAncestor = result.ancestors().stream().filter(t -> t.name().equals("sshd")).findFirst().orElseThrow();
        assertEquals(java.util.Map.of("model", "pinned"), sshdAncestor.parameters());
        assertEquals(1, result.effective().size(), "the default the child resets to reconfigures the pin");
        assertTrue(result.effective().get(0).reconfigureOnly());
        assertEquals(java.util.Map.of("model", "stock"), result.effective().get(0).parameters());

        var bare = new ImageDef();
        bare.setName("tpl-b");
        bare.setParent("tpl-p");
        bare.setTools(List.of(new ToolDef.ToolRef("sshd")));
        var bareDefs = java.util.Map.of("tpl-g", grandparent, "tpl-p", parent, "tpl-b", bare);
        assertTrue(BuildTools.collectEffectiveTools(bare, bareDefs, toolDefLoader, List.of()).effective().isEmpty(),
                "a bare entry writes nothing, so the pin stays");

        var same = new ImageDef();
        same.setName("tpl-s");
        same.setParent("tpl-p");
        same.setTools(List.of(new ToolDef.ToolRef("sshd", java.util.Map.of("model", "pinned"))));
        var sameDefs = java.util.Map.of("tpl-g", grandparent, "tpl-p", parent, "tpl-s", same);
        assertTrue(BuildTools.collectEffectiveTools(same, sameDefs, toolDefLoader, List.of()).effective().isEmpty(),
                "the pin the child repeats is already installed");
    }

    /**
     * Within one template too, a parameterless {@code requires} entry is satisfied by another
     * one that sets parameters, in either order, rather than conflicting with it.
     */
    @Test
    void aParameterlessRequiresEntryYieldsToOneWithParametersInTheSameTemplate() {
        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("sshd")).thenReturn(toolWithModel("sshd", true));
        when(toolDefLoader.find("orca")).thenReturn(yamlToolRequiring("orca", new ToolDef.ToolRef("sshd")));
        when(toolDefLoader.find("ide")).thenReturn(
                yamlToolRequiring("ide", new ToolDef.ToolRef("sshd", java.util.Map.of("model", "other"))));

        for (var order : List.of(List.of("orca", "ide"), List.of("ide", "orca"))) {
            var imageDef = new ImageDef();
            imageDef.setName("tpl-t");
            imageDef.setTools(order.stream().map(ToolDef.ToolRef::new).toList());

            var sshd = BuildTools.resolveTools(imageDef, toolDefLoader, true).stream()
                    .filter(t -> t.name().equals("sshd")).findFirst().orElseThrow();
            assertEquals(java.util.Map.of("model", "other"), sshd.parameters(), "order " + order);
            assertFalse(sshd.implied(), "order " + order);
        }
    }

    /** An explicit entry in the child still reconfigures it, even when a dependency also implies it: here a reset to the default. */
    @Test
    void anExplicitEntryBesideAnImpliedOneStillReconfiguresTheParentsTool() {
        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("sshd")).thenReturn(toolWithModel("sshd", true));
        when(toolDefLoader.find("orca")).thenReturn(yamlToolRequiring("orca", new ToolDef.ToolRef("sshd")));

        var parent = new ImageDef();
        parent.setName("tpl-p");
        parent.setTools(List.of(new ToolDef.ToolRef("sshd", java.util.Map.of("model", "pinned"))));

        var child = new ImageDef();
        child.setName("tpl-c");
        child.setParent("tpl-p");
        var reset = new java.util.HashMap<String, String>();
        reset.put("model", null);
        child.setTools(List.of(new ToolDef.ToolRef("orca"), new ToolDef.ToolRef("sshd", reset)));

        var result = BuildTools.collectEffectiveTools(child, java.util.Map.of("tpl-p", parent, "tpl-c", child),
                toolDefLoader, List.of());
        var sshd = result.effective().stream().filter(t -> t.name().equals("sshd")).findFirst().orElseThrow();
        assertTrue(sshd.reconfigureOnly());
        assertEquals(java.util.Map.of("model", "stock"), sshd.parameters());
    }

    @Test
    void collectEffectiveToolsErrorsOnMixedReconfigurableParams() {
        var memParam = new ToolDef.ParameterDef();
        memParam.setType("string");

        var modelParam = new ToolDef.ParameterDef();
        modelParam.setType("string");
        modelParam.setReconfigurable(true);

        var tool = new ToolSetup() {
            @Override public String name() { return "my-tool"; }
            @Override public void install(Container container, java.util.Map<String, String> params) {}
            @Override public java.util.Map<String, ToolDef.ParameterDef> parameters() {
                return java.util.Map.of("memory", memParam, "model", modelParam);
            }
        };
        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("my-tool")).thenReturn(tool);

        var parent = new ImageDef();
        parent.setName("tpl-parent");
        parent.setTools(List.of(new ToolDef.ToolRef("my-tool",
                java.util.Map.of("memory", "4g", "model", "a"))));

        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");
        child.setTools(List.of(new ToolDef.ToolRef("my-tool",
                java.util.Map.of("memory", "8g", "model", "b"))));

        var defs = java.util.Map.of("tpl-parent", parent, "tpl-child", child);
        var ex = assertThrows(IllegalArgumentException.class,
                () -> BuildTools.collectEffectiveTools(child, defs,
                        toolDefLoader, java.util.List.of()));
        assertTrue(ex.getMessage().contains("different parameters"));
    }

    @Test
    void collectEffectiveToolsNewToolPassesThrough() {
        var tool1 = BuildCommandTest.simpleToolSetup("maven");
        var tool2 = BuildCommandTest.simpleToolSetup("podman");
        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("maven")).thenReturn(tool1);
        when(toolDefLoader.find("podman")).thenReturn(tool2);

        var parent = new ImageDef();
        parent.setName("tpl-parent");
        parent.setTools(List.of(new ToolDef.ToolRef("maven")));

        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");
        child.setTools(List.of(new ToolDef.ToolRef("podman")));

        var defs = java.util.Map.of("tpl-parent", parent, "tpl-child", child);
        var result = BuildTools.collectEffectiveTools(child, defs,
                toolDefLoader, java.util.List.of());
        assertEquals(1, result.effective().size());
        assertEquals("podman", result.effective().get(0).name());
        assertEquals(1, result.ancestors().size());
        assertEquals("maven", result.ancestors().get(0).name());
    }

    // --- resolveTools ---

    @Test
    void resolveToolsFindsCdiTools() {
        var cdiTool = BuildCommandTest.simpleToolSetup("gh");

        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("gh")).thenReturn(cdiTool);

        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setTools(List.of(new ToolDef.ToolRef("gh")));

        var resolved = BuildTools.resolveTools(imageDef, toolDefLoader, true);
        assertEquals(1, resolved.size(), "CDI tool 'gh' should be resolved");
        assertEquals("gh", resolved.get(0).name());
    }

    @Test
    void resolveToolsFindsYamlTools() {
        var yamlTool = BuildCommandTest.simpleToolSetup("podman");

        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("podman")).thenReturn(yamlTool);

        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setTools(List.of(new ToolDef.ToolRef("podman")));

        var resolved = BuildTools.resolveTools(imageDef, toolDefLoader, true);
        assertEquals(1, resolved.size(), "YAML tool 'podman' should be resolved");
        assertEquals("podman", resolved.get(0).name());
    }

    @Test
    void resolveToolsFindsMixOfYamlAndCdiTools() {
        var cdiTool = BuildCommandTest.simpleToolSetup("claude");
        var yamlTool = BuildCommandTest.simpleToolSetup("sshd");

        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("claude")).thenReturn(cdiTool);
        when(toolDefLoader.find("sshd")).thenReturn(yamlTool);

        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setTools(List.of(new ToolDef.ToolRef("sshd"), new ToolDef.ToolRef("claude")));

        var resolved = BuildTools.resolveTools(imageDef, toolDefLoader, true);
        assertEquals(2, resolved.size(), "Both YAML and CDI tools should be resolved");
        var names = resolved.stream().map(r -> r.name()).toList();
        assertTrue(names.contains("sshd"), "YAML tool 'sshd' should be present");
        assertTrue(names.contains("claude"), "CDI tool 'claude' should be present");
    }

    @Test
    void resolveToolsExplicitParamsWinOverTransitiveDep() {
        var modelParam = new ToolDef.ParameterDef();
        modelParam.setType("string");
        modelParam.setDefault("default-model");

        var claude = new ToolSetup() {
            @Override public String name() { return "claude"; }
            @Override public void install(Container container, java.util.Map<String, String> params) {}
            @Override public java.util.Map<String, ToolDef.ParameterDef> parameters() {
                return java.util.Map.of("model", modelParam);
            }
        };
        var headroom = new ToolSetup() {
            @Override public String name() { return "headroom"; }
            @Override public void install(Container container, java.util.Map<String, String> params) {}
            @Override public java.util.List<String> requires() { return java.util.List.of("claude"); }
        };

        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("claude")).thenReturn(claude);
        when(toolDefLoader.find("headroom")).thenReturn(headroom);

        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setTools(List.of(
            new ToolDef.ToolRef("claude", java.util.Map.of("model", "claude-opus-4-6")),
            new ToolDef.ToolRef("headroom")
        ));

        var resolved = BuildTools.resolveTools(imageDef, toolDefLoader, true);
        assertEquals(2, resolved.size());
        var claudeResolved = resolved.stream().filter(r -> r.name().equals("claude")).findFirst().orElseThrow();
        assertEquals("claude-opus-4-6", claudeResolved.parameters().get("model"));
    }

    @Test
    void resolveToolsExplicitParamsWinOverTransitiveDepReversedOrder() {
        var modelParam = new ToolDef.ParameterDef();
        modelParam.setType("string");
        modelParam.setDefault("default-model");

        var claude = new ToolSetup() {
            @Override public String name() { return "claude"; }
            @Override public void install(Container container, java.util.Map<String, String> params) {}
            @Override public java.util.Map<String, ToolDef.ParameterDef> parameters() {
                return java.util.Map.of("model", modelParam);
            }
        };
        var headroom = new ToolSetup() {
            @Override public String name() { return "headroom"; }
            @Override public void install(Container container, java.util.Map<String, String> params) {}
            @Override public java.util.List<String> requires() { return java.util.List.of("claude"); }
        };

        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("claude")).thenReturn(claude);
        when(toolDefLoader.find("headroom")).thenReturn(headroom);

        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setTools(List.of(
            new ToolDef.ToolRef("headroom"),
            new ToolDef.ToolRef("claude", java.util.Map.of("model", "claude-opus-4-6"))
        ));

        var resolved = BuildTools.resolveTools(imageDef, toolDefLoader, true);
        assertEquals(2, resolved.size());
        var claudeResolved = resolved.stream().filter(r -> r.name().equals("claude")).findFirst().orElseThrow();
        assertEquals("claude-opus-4-6", claudeResolved.parameters().get("model"),
            "Explicit params should win even when transitive dep is resolved first");
    }

    @Test
    void resolveToolsExplicitWinsOverYamlTransitiveDepWithParams() {
        var modelParam = new ToolDef.ParameterDef();
        modelParam.setType("string");
        modelParam.setDefault("default-model");

        var claude = new ToolSetup() {
            @Override public String name() { return "claude"; }
            @Override public void install(Container container, java.util.Map<String, String> params) {}
            @Override public java.util.Map<String, ToolDef.ParameterDef> parameters() {
                return java.util.Map.of("model", modelParam);
            }
        };

        var headroomDef = new ToolDef();
        headroomDef.setName("headroom");
        headroomDef.setRequires(java.util.List.of(
            new ToolDef.ToolRef("claude", java.util.Map.of("model", "dep-model"))
        ));
        var headroom = new YamlToolSetup(headroomDef);

        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("claude")).thenReturn(claude);
        when(toolDefLoader.find("headroom")).thenReturn(headroom);

        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setTools(List.of(
            new ToolDef.ToolRef("headroom"),
            new ToolDef.ToolRef("claude", java.util.Map.of("model", "claude-opus-4-6"))
        ));

        var resolved = BuildTools.resolveTools(imageDef, toolDefLoader, true);
        assertEquals(2, resolved.size());
        var claudeResolved = resolved.stream().filter(r -> r.name().equals("claude")).findFirst().orElseThrow();
        assertEquals("claude-opus-4-6", claudeResolved.parameters().get("model"),
            "Explicit params should win over YAML transitive dep params");
    }

    /**
     * A warning is said once per destination, so it names its template: otherwise a build of
     * several templates warns of the first one's unknown tool and skips the second's silently.
     */
    @Test
    void anUnknownToolIsReportedForEachTemplateThatNamesIt() {
        var toolDefLoader = mock(ToolDefLoader.class);
        var first = new ImageDef();
        first.setName("tpl-one");
        first.setTools(List.of(new ToolDef.ToolRef("nonesuch")));
        var second = new ImageDef();
        second.setName("tpl-two");
        second.setTools(List.of(new ToolDef.ToolRef("nonesuch")));

        var recorded = RecordingOutput.during(() -> {
            assertTrue(BuildTools.resolveTools(first, toolDefLoader, false).isEmpty());
            assertTrue(BuildTools.resolveTools(second, toolDefLoader, false).isEmpty());
        });
        assertEquals(List.of("Unknown tool 'nonesuch' in template 'tpl-one', skipping.",
                "Unknown tool 'nonesuch' in template 'tpl-two', skipping."), recorded.warnings());
    }

    @Test
    void resolveToolsWarnsWhenExplicitOverridesTransitiveDepWithParams() {
        var modelParam = new ToolDef.ParameterDef();
        modelParam.setType("string");
        modelParam.setDefault("default-model");

        var claude = new ToolSetup() {
            @Override public String name() { return "claude"; }
            @Override public void install(Container container, java.util.Map<String, String> params) {}
            @Override public java.util.Map<String, ToolDef.ParameterDef> parameters() {
                return java.util.Map.of("model", modelParam);
            }
        };

        var headroomDef = new ToolDef();
        headroomDef.setName("headroom");
        headroomDef.setRequires(java.util.List.of(
            new ToolDef.ToolRef("claude", java.util.Map.of("model", "dep-model"))
        ));
        var headroom = new YamlToolSetup(headroomDef);

        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("claude")).thenReturn(claude);
        when(toolDefLoader.find("headroom")).thenReturn(headroom);

        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setTools(List.of(
            new ToolDef.ToolRef("headroom"),
            new ToolDef.ToolRef("claude", java.util.Map.of("model", "claude-opus-4-6"))
        ));

        var recorded = RecordingOutput.during(() ->
                assertEquals(2, BuildTools.resolveTools(imageDef, toolDefLoader, false).size()));
        assertTrue(recorded.warnings().stream().anyMatch(w -> w.contains("overriding")),
            "Should warn when explicit overrides transitive dep with params");
    }

    @Test
    void aDependencySharedByTwoToolsIsNotedOnce() {
        var child = new ImageDef();
        child.setTools(List.of(new ToolDef.ToolRef("herdr"), new ToolDef.ToolRef("orca")));
        var herdr = tool("herdr", List.of(), List.of("sshd"));
        assertEquals(List.of("Installing the sshd tool, which the herdr and orca tools require"),
                autoAddNotes(new ImageDef(), child, SSHD, herdr, ORCA));
    }

    /**
     * Resolution prints nothing: the note belongs to the Tools group, which renders it (#1935).
     * Printed here, it landed after whatever step ran last and before the Packages group.
     */
    @Test
    void resolvingADependencyPrintsNothing() {
        var child = new ImageDef();
        child.setTools(List.of(new ToolDef.ToolRef("orca")));
        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("sshd")).thenReturn(SSHD);
        when(toolDefLoader.find("orca")).thenReturn(ORCA);
        child.setName("tpl-child");
        var recorded = RecordingOutput.during(() ->
                BuildTools.collectEffectiveTools(child, Map.of("tpl-child", child), toolDefLoader, List.of()));
        assertEquals(List.of(), recorded.events());
    }

    @Test
    void theNoteNamesEachDefinitionAsATool() {
        assertEquals("which the herdr tool requires",
                new BuildTools.AutoAdded("sshd", List.of("herdr")).reason());
        assertEquals("which the herdr and orca tools require",
                new BuildTools.AutoAdded("sshd", List.of("herdr", "orca")).reason());
        assertEquals("which the herdr, orca and pi tools require",
                new BuildTools.AutoAdded("sshd", List.of("herdr", "orca", "pi")).reason());
    }

    @Test
    void aDependencyAnAncestorInstalledIsNotAnnouncedAsAdded() {
        var sshd = BuildCommandTest.simpleToolSetup("sshd");
        var git = BuildCommandTest.simpleToolSetup("git");
        var herdr = tool("herdr", List.of(), List.of("sshd"));
        var orca = tool("orca", List.of(), List.of("sshd", "git"));
        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("sshd")).thenReturn(sshd);
        when(toolDefLoader.find("git")).thenReturn(git);
        when(toolDefLoader.find("herdr")).thenReturn(herdr);
        when(toolDefLoader.find("orca")).thenReturn(orca);

        var parent = new ImageDef();
        parent.setName("tpl-parent");
        parent.setTools(List.of(new ToolDef.ToolRef("herdr")));
        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");
        child.setTools(List.of(new ToolDef.ToolRef("orca")));

        var defs = Map.of("tpl-parent", parent, "tpl-child", child);
        var result = BuildTools.collectEffectiveTools(child, defs, toolDefLoader, List.of());
        assertEquals(List.of("git", "orca"), result.effective().stream().map(t -> t.name()).toList());
        var notes = autoAddedLines(result);
        assertEquals(List.of("Installing the git tool, which the orca tool requires"), notes,
            "sshd is inherited from tpl-parent, so only git is added");
    }

    /**
     * sshd is reconfigured, but orca is re-listed unchanged from the parent: this build does not set it up, so the note leaves it out.
     * Only a {@code requires} entry with parameters reconfigures a dependency an ancestor installed only
     * through {@code requires} (#1906, #1909).
     */
    @Test
    void aReconfiguredDependencyNamesOnlyTheDependentsThisBuildSetsUp() {
        var sshd = toolWithModel("sshd", true);
        var orca = yamlToolRequiring("orca", new ToolDef.ToolRef("sshd"));
        var headroom = yamlToolRequiring("headroom", new ToolDef.ToolRef("sshd", Map.of("model", "other")));
        var pinner = yamlToolRequiring("pinner", new ToolDef.ToolRef("sshd", Map.of("model", "pinned")));
        var parent = new ImageDef();
        parent.setTools(List.of(new ToolDef.ToolRef("pinner"), new ToolDef.ToolRef("orca")));
        var child = new ImageDef();
        child.setTools(List.of(new ToolDef.ToolRef("orca"), new ToolDef.ToolRef("headroom")));
        assertEquals(List.of("Configuring the sshd tool (installed by tpl-parent), which the headroom tool requires"),
                autoAddNotes(parent, child, sshd, orca, headroom, pinner));
    }

    /** When none of a reconfigured dependency's dependents is set up, the note still says why it is added. */
    @Test
    void aReconfiguredDependencyWithNoDependentSetUpNamesThemAll() {
        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("sshd")).thenReturn(toolWithModel("sshd", true));
        when(toolDefLoader.find("orca")).thenReturn(
                yamlToolRequiring("orca", new ToolDef.ToolRef("sshd", Map.of("model", "other"))));
        when(toolDefLoader.find("pinner")).thenReturn(
                yamlToolRequiring("pinner", new ToolDef.ToolRef("sshd", Map.of("model", "pinned"))));
        // The grandparent installs orca with sshd's "other"; the parent's pinner reconfigures it to "pinned"
        var grandparent = new ImageDef();
        grandparent.setName("tpl-g");
        grandparent.setTools(List.of(new ToolDef.ToolRef("orca")));
        var parent = new ImageDef();
        parent.setName("tpl-p");
        parent.setParent("tpl-g");
        parent.setTools(List.of(new ToolDef.ToolRef("pinner")));
        var child = new ImageDef();
        child.setName("tpl-c");
        child.setParent("tpl-p");
        child.setTools(List.of(new ToolDef.ToolRef("orca")));
        var defs = Map.of("tpl-g", grandparent, "tpl-p", parent, "tpl-c", child);
        assertEquals(List.of("Configuring the sshd tool (installed by tpl-g), which the orca tool requires"),
                autoAddedLines(BuildTools.collectEffectiveTools(child, defs, toolDefLoader, List.of())));
    }

    /** The edge that closes a cycle is skipped, so it does not name a dependent. */
    @Test
    void aCycleBackEdgeIsNotNamedAsRequiringTheDependency() {
        var herdr = tool("herdr", List.of(), List.of("sshd"));
        var sshd = tool("sshd", List.of(), List.of("git"));
        var git = tool("git", List.of(), List.of("sshd"));
        var child = new ImageDef();
        child.setTools(List.of(new ToolDef.ToolRef("herdr")));
        assertEquals(List.of("Installing the sshd tool, which the herdr tool requires",
                        "Installing the git tool, which the sshd tool requires"),
                autoAddNotes(new ImageDef(), child, herdr, sshd, git));
    }

    private static ToolSetup tool(String name, List<String> packages, List<String> requires) {
        return new ToolSetup() {
            @Override public String name() { return name; }
            @Override public void install(Container container, java.util.Map<String, String> params) {}
            @Override public List<String> packages() { return packages; }
            @Override public List<String> requires() { return requires; }
        };
    }

    /** The notes the Tools group shows for what {@code collectEffectiveTools} auto-adds to {@code child} (parent: {@code tpl-parent}). */
    private static List<String> autoAddNotes(ImageDef parent, ImageDef child, ToolSetup... tools) {
        var toolDefLoader = mock(ToolDefLoader.class);
        for (var tool : tools) when(toolDefLoader.find(tool.name())).thenReturn(tool);
        parent.setName("tpl-parent");
        child.setName("tpl-child");
        child.setParent("tpl-parent");
        var defs = Map.of("tpl-parent", parent, "tpl-child", child);
        return autoAddedLines(BuildTools.collectEffectiveTools(child, defs, toolDefLoader, List.of()));
    }

    /** The Tools group's line for each tool {@code resolution} auto-added, in its order. */
    private static List<String> autoAddedLines(BuildTools.ToolResolution resolution) {
        return resolution.autoAdded().stream()
                .map(added -> resolution.effective().stream().filter(t -> t.name().equals(added.tool())).findFirst().orElseThrow())
                .map(tool -> dev.incusspawn.util.TerminalText.textOf(resolution.line(tool))).toList();
    }

    private static final ToolSetup SSHD = tool("sshd", List.of("openssh-server", "nmap-ncat"), List.of());
    private static final ToolSetup ORCA = tool("orca", List.of("tar", "gawk"), List.of("sshd"));

    /** sshd is still added and its setup still enables an SSH server, so the note stays true. */
    @Test
    void aDependencyWhosePackagesAreInstalledAnywayIsStillAnnounced() {
        var parent = new ImageDef();
        parent.setPackages(List.of("nmap-ncat", "openssh-server"));
        var child = new ImageDef();
        child.setTools(List.of(new ToolDef.ToolRef("orca")));
        assertEquals(List.of("Installing the sshd tool, which the orca tool requires"),
                autoAddNotes(parent, child, SSHD, ORCA));
    }

    /** Reconfiguring a parent's tool runs its setup again, so the dependency is still added. */
    @Test
    void aDependencyAParentInstalledWithOtherParametersIsAnnouncedWhenReconfigured() {
        var claude = toolWithModel("claude", true);
        var headroom = yamlToolRequiring("headroom", new ToolDef.ToolRef("claude", Map.of("model", "dep-model")));
        var pinner = yamlToolRequiring("pinner", new ToolDef.ToolRef("claude", Map.of("model", "parent-model")));
        var parent = new ImageDef();
        parent.setTools(List.of(new ToolDef.ToolRef("pinner")));
        var child = new ImageDef();
        child.setTools(List.of(new ToolDef.ToolRef("headroom")));
        assertEquals(List.of("Configuring the claude tool (installed by tpl-parent), which the headroom tool requires"),
                autoAddNotes(parent, child, claude, headroom, pinner));
    }

    @Test
    void anUnresolvedDependencyIsWarnedAboutNotAnnouncedAsAdded() {
        var herdr = tool("herdr", List.of(), List.of("no-such-tool"));
        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("herdr")).thenReturn(herdr);

        var imageDef = new ImageDef();
        imageDef.setName("tpl-unresolved-dep");
        imageDef.setTools(List.of(new ToolDef.ToolRef("herdr")));

        var recorded = RecordingOutput.during(() -> {
            var result = BuildTools.collectEffectiveTools(imageDef, Map.of(), toolDefLoader, List.of());
            assertEquals(1, result.effective().size());
            assertEquals(List.of(), result.autoAdded(),
                "a dependency that did not resolve must not be announced as added");
        });
        assertTrue(recorded.warnings().stream().anyMatch(w -> w.contains("no-such-tool")));
    }

    @Test
    void recordingTheBuildSourceDoesNotRepeatTheDependencyNotes() {
        var sshd = BuildCommandTest.simpleToolSetup("sshd");
        var herdr = tool("herdr", List.of(), List.of("sshd"));
        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("sshd")).thenReturn(sshd);
        when(toolDefLoader.find("herdr")).thenReturn(herdr);

        var parent = new ImageDef();
        parent.setName("tpl-parent");
        parent.setTools(List.of(new ToolDef.ToolRef("herdr")));
        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");
        child.setTools(List.of(new ToolDef.ToolRef("herdr")));

        var cmd = new BuildCommand();
        cmd.toolDefLoader = toolDefLoader;
        cmd.toolSetups = List.of();
        var recorded = RecordingOutput.during(() ->
                cmd.collectBuildSource(child, Map.of("tpl-parent", parent, "tpl-child", child)));
        assertTrue(recorded.events(RecordingOutput.Kind.NOTE).isEmpty(),
            "the build already reported its dependencies; stamping must not repeat them");
    }

    @Test
    void resolveToolsNoWarningWhenTransitiveDepHasNoExplicitParams() {
        var modelParam = new ToolDef.ParameterDef();
        modelParam.setType("string");
        modelParam.setDefault("default-model");

        var claude = new ToolSetup() {
            @Override public String name() { return "claude"; }
            @Override public void install(Container container, java.util.Map<String, String> params) {}
            @Override public java.util.Map<String, ToolDef.ParameterDef> parameters() {
                return java.util.Map.of("model", modelParam);
            }
        };
        var headroom = new ToolSetup() {
            @Override public String name() { return "headroom"; }
            @Override public void install(Container container, java.util.Map<String, String> params) {}
            @Override public java.util.List<String> requires() { return java.util.List.of("claude"); }
        };

        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("claude")).thenReturn(claude);
        when(toolDefLoader.find("headroom")).thenReturn(headroom);

        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setTools(List.of(
            new ToolDef.ToolRef("headroom"),
            new ToolDef.ToolRef("claude", java.util.Map.of("model", "claude-opus-4-6"))
        ));

        var recorded = RecordingOutput.during(() ->
                assertEquals(2, BuildTools.resolveTools(imageDef, toolDefLoader, false).size()));
        assertFalse(recorded.warnings().stream().anyMatch(w -> w.contains("overriding")),
            "Should not warn when transitive dep has no explicit params");
    }

    @Test
    void resolveToolsDuplicateExplicitWithDifferentParamsStillErrors() {
        var modelParam = new ToolDef.ParameterDef();
        modelParam.setType("string");

        var tool = new ToolSetup() {
            @Override public String name() { return "my-tool"; }
            @Override public void install(Container container, java.util.Map<String, String> params) {}
            @Override public java.util.Map<String, ToolDef.ParameterDef> parameters() {
                return java.util.Map.of("model", modelParam);
            }
        };

        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("my-tool")).thenReturn(tool);

        var imageDef = new ImageDef();
        imageDef.setName("tpl-test");
        imageDef.setTools(List.of(
            new ToolDef.ToolRef("my-tool", java.util.Map.of("model", "a")),
            new ToolDef.ToolRef("my-tool", java.util.Map.of("model", "b"))
        ));

        var ex = assertThrows(IllegalArgumentException.class,
            () -> BuildTools.resolveTools(imageDef, toolDefLoader, true));
        assertTrue(ex.getMessage().contains("my-tool"));
        assertTrue(ex.getMessage().contains("different parameters"));
    }


    // --- memoryNeed (#2355) ---

    private static ToolSetup yamlTool(String yaml) throws Exception {
        return new YamlToolSetup(ToolDef.loadFromStream(
                new java.io.ByteArrayInputStream(yaml.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
    }

    private static ToolDefLoader ideAndIndexer() throws Exception {
        var toolDefLoader = mock(ToolDefLoader.class);
        var ide = yamlTool("""
                name: ide
                parameters:
                  memory: { type: string, default: "2g" }
                resources:
                  memory:
                    resident: { parameter: memory, plus: 1GiB }
                """);
        var indexer = yamlTool("""
                name: indexer
                resources:
                  memory:
                    peak: 3GiB
                """);
        when(toolDefLoader.find("ide")).thenReturn(ide);
        when(toolDefLoader.find("indexer")).thenReturn(indexer);
        return toolDefLoader;
    }

    private static final long GIB = 1024L * 1024 * 1024;

    @Test
    void aChildLayersToolAddsToTheParentsNeed() throws Exception {
        var parent = new ImageDef();
        parent.setName("tpl-parent");
        parent.setTools(List.of(new ToolDef.ToolRef("ide")));
        var child = new ImageDef();
        child.setName("tpl-child");
        child.setParent("tpl-parent");
        child.setTools(List.of(new ToolDef.ToolRef("indexer")));
        var defs = Map.of("tpl-parent", parent, "tpl-child", child);

        var need = BuildTools.memoryNeed(child, defs, ideAndIndexer(), List.of());

        assertEquals(dev.incusspawn.tool.MemoryNeed.GUEST_BASELINE + 3 * GIB + 3 * GIB, need.total());
        assertEquals(List.of("ide", "indexer"), need.parts().stream().map(p -> p.tool()).sorted().toList());
    }

    @Test
    void theTemplatesParameterSizesTheTool() throws Exception {
        var template = new ImageDef();
        template.setName("tpl-ide");
        template.setTools(List.of(new ToolDef.ToolRef("ide", Map.of("memory", "8g"))));

        var need = BuildTools.memoryNeed(template, Map.of("tpl-ide", template), ideAndIndexer(), List.of());

        assertEquals(dev.incusspawn.tool.MemoryNeed.GUEST_BASELINE + 9 * GIB, need.total());
    }

    @Test
    void aTemplateWhoseToolsDeclareNothingHasNoNeed() throws Exception {
        var toolDefLoader = mock(ToolDefLoader.class);
        when(toolDefLoader.find("plain")).thenReturn(yamlTool("name: plain\n"));
        var template = new ImageDef();
        template.setName("tpl-plain");
        template.setTools(List.of(new ToolDef.ToolRef("plain")));
        assertNull(BuildTools.memoryNeed(template, Map.of("tpl-plain", template), toolDefLoader, List.of()));
    }
}
