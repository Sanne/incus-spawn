package dev.incusspawn.mcp;

import dev.incusspawn.BuildInfo;
import dev.incusspawn.RuntimeServices;
import dev.incusspawn.workshop.StagingStore;

import java.util.Map;

/**
 * {@code isx mcp --workshop --caller-instance <name>} (#3338): the workshop server, which the
 * proxy runs for each MCP connection an {@code isx workshop} instance makes to
 * {@code mcp.isx.internal/workshop}, its stdio bridged to that connection.
 *
 * <p>It serves {@link WorkshopTools} alone, never a coordinator's tools, to the one session the
 * instance's stamp names ({@link WorkshopBinding}).
 */
final class WorkshopMain {

    static final String INSTRUCTIONS = """
            You run in an isx workshop: a disposable isx instance where you help the user write isx \
            templates, the YAML files isx builds instances from. Through these tools you read isx's \
            documentation and schemas, the built-in templates and tools, and as much of the user's own \
            templates and tools as the user allowed. You propose changes with stage_template, stage_tool, \
            stage_delete_template and stage_delete_tool, and the user reviews and applies them on the host; nothing you stage \
            changes the host before that. Verify packages and commands in this instance before you stage \
            them. The craft-template prompt holds the method, and the verify-builds prompt how to build a \
            candidate with the isx inside this instance, when the workshop has one.""";

    private WorkshopMain() {}

    /** Serve until end of input; returns the process exit code. */
    static int run(StdioGuard guard, String callerInstance) throws Exception {
        var backend = new IncusInstanceBackend(RuntimeServices.incus(), RuntimeServices.lockManager());
        var store = new StagingStore();
        WorkshopBinding binding;
        try {
            binding = WorkshopBinding.bind(backend::metadata, callerInstance, store);
        } catch (WorkshopBinding.Refused e) {
            McpLog.log(e.getMessage());
            return 78;
        }
        McpLog.log("serving the workshop session of instance " + binding.instance());
        var tools = WorkshopTools.bound(new WorkshopTools(binding, backend, store, WorkshopDocs::bundled).all(), binding);
        var server = new McpServer(new StdioTransport(guard.protocolIn, guard.protocolOut), tools, McpPrompt.WORKSHOP,
                BuildInfo.instance().version(), INSTRUCTIONS, null, Map.of());
        server.run();
        return 0;
    }
}
