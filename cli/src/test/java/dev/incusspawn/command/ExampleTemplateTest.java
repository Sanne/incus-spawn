package dev.incusspawn.command;

import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.TemplateValidator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.file.Files;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/** The template isx writes for a preferred agent (#2409), for every agent isx supports. */
@ExtendWith(IsolatedHome.class)
class ExampleTemplateTest {

    @Test
    void everyAgentsTemplateLoadsAndValidates() throws Exception {
        var agents = AgentCommand.agents(ToolDefLoader.CDI_TOOLS);
        assertFalse(agents.isEmpty());
        var known = ImageDef.loadAll();
        for (var agent : agents) {
            var text = ExampleTemplate.text(agent);
            assertTrue(text.startsWith("# yaml-language-server: $schema=https://isx.run/schema/template.json\n"), text);
            var def = ImageDef.parseYaml(text);
            assertEquals("tpl-agent", def.getName(), agent.name());
            assertEquals("tpl-minimal", def.getParent(), agent.name());
            assertEquals(List.of(agent.name()), def.getTools().stream().map(t -> t.getName()).toList(), agent.name());
            // Its default-action names the agent's own action, or is left out for an agent with none
            assertEquals(agent.actions().isEmpty() ? null : agent.name(), def.getDefaultAction(), agent.name());
            var result = TemplateValidator.validate(text, ExampleTemplate.file(), known);
            assertFalse(result.hasErrors(), agent.name() + ": " + result.errors());
            assertFalse(result.hasWarnings(), agent.name() + ": " + result.warnings());
            var withGh = TemplateValidator.validate(ExampleTemplate.text(agent, true), ExampleTemplate.file(), known);
            assertFalse(withGh.hasErrors(), agent.name() + " with gh: " + withGh.errors());
            assertFalse(withGh.hasWarnings(), agent.name() + " with gh: " + withGh.warnings());
        }
    }

    /** The agents the full walk adds come after the preferred one, which stays the default action, and the template validates. */
    @Test
    void theAgentsAddedAreListedAfterThePreferredOne() throws Exception {
        var agents = AgentCommand.agents(ToolDefLoader.CDI_TOOLS);
        var claude = agents.stream().filter(a -> a.name().equals("claude")).findFirst().orElseThrow();
        var codex = agents.stream().filter(a -> a.name().equals("codex")).findFirst().orElseThrow();
        var pi = agents.stream().filter(a -> a.name().equals("pi")).findFirst().orElseThrow();
        var more = List.of(new ExampleTemplate.More(codex, java.util.Map.of()),
                new ExampleTemplate.More(pi, java.util.Map.of("provider", "openai")));

        var text = ExampleTemplate.text(claude, true, java.util.Map.of(), more);

        var def = ImageDef.parseYaml(text);
        assertEquals(List.of("claude", "codex", "pi", "gh"), def.getTools().stream().map(t -> t.getName()).toList(), text);
        assertEquals(java.util.Map.of("provider", "openai"), def.getTools().get(2).getParams(), text);
        assertEquals("claude", def.getDefaultAction(), text);
        assertEquals("Claude Code, Codex CLI and Pi on a minimal Fedora machine", def.getDescription(), text);
        var result = TemplateValidator.validate(text, ExampleTemplate.file(), ImageDef.loadAll());
        assertFalse(result.hasErrors(), result.errors().toString());
        assertFalse(result.hasWarnings(), result.warnings().toString());
        // With none added it is the text every first run writes
        assertEquals(ExampleTemplate.text(claude, true), ExampleTemplate.text(claude, true, java.util.Map.of(), List.of()));
    }

    /** The first run's answer to an agent's own question is the agent's parameter, and validates (#2536). */
    @Test
    void anAgentsAnswerIsItsParameter() throws Exception {
        var known = ImageDef.loadAll();
        for (var agent : AgentCommand.agents(ToolDefLoader.CDI_TOOLS)) {
            var question = agent.firstRunQuestion();
            if (question == null) continue;
            assertTrue(agent.parameters().containsKey(question.parameter()), agent.name());
            for (var choice : question.choices()) {
                if (choice.value() == null) continue;
                var params = java.util.Map.of(question.parameter(), choice.value());
                var text = ExampleTemplate.text(agent, true, params);
                assertEquals(params, ImageDef.parseYaml(text).getTools().getFirst().getParams(), text);
                var result = TemplateValidator.validate(text, ExampleTemplate.file(), known);
                assertFalse(result.hasErrors(), agent.name() + ": " + result.errors());
                assertFalse(result.hasWarnings(), agent.name() + ": " + result.warnings());
            }
        }
    }

    @Test
    void anExistingFileIsLeftUntouched() throws Exception {
        var claude = AgentCommand.agents(ToolDefLoader.CDI_TOOLS).stream().filter(a -> a.name().equals("claude")).findFirst().orElseThrow();
        var file = ExampleTemplate.file();
        assertTrue(ExampleTemplate.write(file, claude, false));
        assertEquals(ExampleTemplate.text(claude), Files.readString(file));
        Files.writeString(file, "name: tpl-agent\n# mine\n");
        assertFalse(ExampleTemplate.write(file, claude, false));
        assertEquals("name: tpl-agent\n# mine\n", Files.readString(file));
    }

    @Test
    void aLinkIntoADotfilesCheckoutNotThereYetIsLeftAlone() throws Exception {
        var claude = AgentCommand.agents(ToolDefLoader.CDI_TOOLS).stream().filter(a -> a.name().equals("claude")).findFirst().orElseThrow();
        var file = ExampleTemplate.file();
        Files.createDirectories(file.getParent());
        var dotfiles = file.getParent().getParent().resolve("dotfiles");
        Files.createSymbolicLink(file, dotfiles.resolve("tpl-agent.yaml"));
        assertFalse(ExampleTemplate.write(file, claude, false));
        assertTrue(Files.isSymbolicLink(file), "the person's link stays a link");
        assertFalse(Files.exists(dotfiles), "nothing is made where a later clone of the checkout goes");
    }

    @Test
    void theGhToolIsListedOnlyWithAGitHubAccount() throws Exception {
        var claude = AgentCommand.agents(ToolDefLoader.CDI_TOOLS).stream().filter(a -> a.name().equals("claude")).findFirst().orElseThrow();
        var with = ImageDef.parseYaml(ExampleTemplate.text(claude, true));
        assertEquals(List.of("claude", "gh"), with.getTools().stream().map(t -> t.getName()).toList());
        var result = TemplateValidator.validate(ExampleTemplate.text(claude, true), ExampleTemplate.file(), ImageDef.loadAll());
        assertFalse(result.hasErrors(), result.errors().toString());
        var without = ImageDef.parseYaml(ExampleTemplate.text(claude, false));
        assertEquals(List.of("claude"), without.getTools().stream().map(t -> t.getName()).toList());
    }
}
