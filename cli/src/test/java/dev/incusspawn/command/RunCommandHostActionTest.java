package dev.incusspawn.command;

import dev.incusspawn.config.BuildSource;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.HostIntegration;
import dev.incusspawn.lifecycle.HostReads;
import dev.incusspawn.tool.ToolDef;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Eventually;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.RecordingOutput;
import io.hyperfoil.tools.jjq.value.JqValue;
import org.aesh.command.CommandResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An action {@code isx run} runs on the host finds what the host integrations register, such as
 * the instance's machine in herdr: the integrations are finished before it, not only after.
 */
@ExtendWith(IsolatedHome.class)
class RunCommandHostActionTest {

    private static final String NAME = "dev-1";
    private static final String TEMPLATE = "tpl-agent";

    @TempDir
    Path searchPath;

    @Test
    void anActionOnTheHostWaitsForTheIntegrations() throws Exception {
        var registered = searchPath.resolve("registered");
        Files.createDirectories(searchPath.resolve("tools"));
        Files.writeString(searchPath.resolve("tools/agent.yaml"), """
                name: agent
                actions:
                  - label: Open on the host
                    type: command
                    command: test -e '%s'
                    auto_return: true
                """.formatted(registered));
        IsolatedHome.seed("searchPaths:\n  - \"" + searchPath + "\"\n");
        var built = new ImageDef();
        built.setName(TEMPLATE);
        built.setTools(List.of(new ToolDef.ToolRef("agent")));
        var incus = new FakeIncusDaemon().instance(NAME, "container", "Running", Map.of(
                Metadata.TYPE, Metadata.TYPE_CLONE,
                Metadata.PARENT, TEMPLATE,
                Metadata.STATIC_IP, "10.166.11.99",
                Metadata.BUILD_SOURCE, new BuildSource(Map.of(TEMPLATE, built), Map.of("agent", new ToolDef()),
                        Map.of(), Map.of()).toJson())).client();
        var instance = incus.instanceMetadata(NAME);
        var said = new RecordingOutput();
        var command = new RunCommand();
        command.name = NAME;
        command.action = "agent";

        try (var bound = BuildOutput.bind(said)) {
            // Registers only once the command waits for it, so an action run first never finds it
            var integrations = HostIntegration.startedInBackground(
                    List.of(new RegistersWhenAwaited(said, registered)), incus, InstanceName.of(NAME), instance);
            try {
                var result = command.run(incus, new InstancePrep.Prepared(TEMPLATE, instance, null, integrations, HostReads.forActions()));
                assertEquals(CommandResult.SUCCESS, result, () -> "the action ran before the registration: " + said.warnings());
            } finally {
                integrations.finish(said);
            }
        }
    }

    private record RegistersWhenAwaited(RecordingOutput said, Path registered) implements HostIntegration {
        @Override
        public java.nio.file.Path records() {
            throw new UnsupportedOperationException();
        }

        @Override
        public String tool() {
            return "agent";
        }

        @Override
        public boolean done(String name) {
            return false;
        }

        @Override
        public void started(IncusClient incus, InstanceName name, JqValue instance, Output out) {
            try {
                Eventually.await("the command to wait for the integration",
                        () -> !said.events(RecordingOutput.Kind.STEP_START).isEmpty());
                Files.createFile(registered);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }

        @Override
        public String shownName() {
            return "the fake tool";
        }

        @Override
        public Removal removal(InstanceName name, Output out) {
            return Removal.NOTHING_TO_REMOVE;
        }

        @Override
        public boolean registered(String name) {
            return Files.exists(registered);
        }
    }
}
