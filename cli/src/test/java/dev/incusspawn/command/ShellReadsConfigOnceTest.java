package dev.incusspawn.command;

import dev.incusspawn.config.BuildSource;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.incus.ShellSession;
import dev.incusspawn.lifecycle.ZmxSocketForward;
import dev.incusspawn.proxy.HealthEndpoint;
import dev.incusspawn.tool.ToolDef;
import dev.incusspawn.util.RecordingOutput;
import org.aesh.command.CommandResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

/**
 * Into a running instance, {@code isx shell} and {@code isx run} read {@code config.yaml} once, in
 * the preparation ({@link StartReadsConfigOnceTest} has the start of a stopped one): the
 * tools and templates their menu and actions come from are found through that read's search paths.
 * The template and its tool are defined only in a search path, so a resolver that lost it finds no
 * action. Everything runs but the shell itself, which needs a terminal.
 */
@ExtendWith(IsolatedHome.class)
class ShellReadsConfigOnceTest {

    private static final String NAME = "dev-1";
    private static final String TEMPLATE = "tpl-agent";

    @TempDir
    Path searchPath;

    private final FakeIncusDaemon daemon = new FakeIncusDaemon();
    /** The preparation each shell was opened with. */
    private final List<IncusClient.ShellPrep> shells = new ArrayList<>();

    @BeforeEach
    void aRunningCloneOfATemplateInASearchPath() throws Exception {
        IsolatedHome.seed("searchPaths:\n  - \"" + searchPath + "\"\n");
        Files.createDirectories(searchPath.resolve("images"));
        Files.createDirectories(searchPath.resolve("tools"));
        Files.writeString(searchPath.resolve("images/agent.yaml"), """
                name: tpl-agent
                parent: tpl-minimal
                default-action: agent
                tools:
                  - agent
                """);
        Files.writeString(searchPath.resolve("tools/agent.yaml"), """
                name: agent
                actions:
                  - id: go
                    label: Go
                    type: shell
                    command: run-agent
                """);
        var built = new ImageDef();
        built.setName(TEMPLATE);
        built.setTools(List.of(new ToolDef.ToolRef("agent")));
        daemon.instance(NAME, "container", "Running", Map.of(
                        Metadata.TYPE, Metadata.TYPE_CLONE,
                        Metadata.PARENT, TEMPLATE,
                        Metadata.PROFILE, TEMPLATE,
                        Metadata.STATIC_IP, "127.0.0.9",
                        Metadata.ACCOUNT_IDENTITY_VERIFIED, "true",
                        Metadata.BUILD_SOURCE,
                        new BuildSource(Map.of(TEMPLATE, built), Map.of(), Map.of(), Map.of()).toJson()))
                .ipFiltering(NAME, "true")
                .network("incusbr0", Map.of("ipv4.address", "127.0.0.1/24"))
                .execOutput("resolv.conf", "nameserver 127.0.0.1\n");
    }

    @Test
    void aShellReadsConfigOnce() throws Exception {
        var command = new ShellCommand();
        command.name = NAME;
        assertOneConfigRead((incus, prepared) -> command.shell(incus, prepared, ShellSession.DEFAULT));
    }

    @Test
    void runningTheDefaultActionReadsConfigOnce() throws Exception {
        var command = new RunCommand();
        command.name = NAME;
        assertOneConfigRead(command::run);
        assertEquals("run-agent", shells.getFirst().shellCommand(), "the search path's tool, by the search path's template");
    }

    @Test
    void runningANamedActionReadsConfigOnce() throws Exception {
        var command = new RunCommand();
        command.name = NAME;
        command.action = "agent:go";
        assertOneConfigRead(command::run);
        assertEquals("run-agent", shells.getFirst().shellCommand());
    }

    private interface Flow {
        CommandResult enter(IncusClient incus, InstancePrep.Prepared prepared);
    }

    /** Prepares and enters the instance as both commands do, asking for its address nowhere. */
    private void assertOneConfigRead(Flow flow) throws Exception {
        var incus = daemon.client();
        try (var health = HealthEndpoint.serve();
             var terminal = mockStatic(ZmxSocketForward.class, CALLS_REAL_METHODS)) {
            terminal.when(() -> ZmxSocketForward.interactiveShell(any(), any(), any(), any(), any())).thenAnswer(call -> {
                shells.add(call.getArgument(3));
                return null;
            });
            int reads = SpawnConfig.reads();
            RecordingOutput.during(() -> {
                var prepared = InstancePrep.prepareShellWithMetadata(incus, NAME);
                assertNotNull(prepared, "the preparation refused");
                assertEquals(CommandResult.SUCCESS, flow.enter(incus, prepared));
            });
            assertEquals(1, SpawnConfig.reads() - reads, "config.yaml is read once");
        }
        assertEquals(1, shells.size());
        assertEquals(List.of(), daemon.requests().stream().filter(r -> r.endsWith("/state")).toList(),
                "the stamped address is used, not asked for");
    }
}
