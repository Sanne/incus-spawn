package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.mcp.McpMain;
import dev.incusspawn.proxy.McpClientRegistration;
import dev.incusspawn.proxy.ProxyService;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.HostPath;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.Privilege;
import dev.incusspawn.util.Subprocess;
import dev.incusspawn.util.TerminalText;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Argument;
import org.aesh.command.option.Option;

import java.io.File;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.literal;
import static dev.incusspawn.util.TerminalText.number;

/**
 * Bare, {@code isx mcp} is the MCP server an agent starts; {@code isx mcp setup} is the person's
 * step of approving what that server may branch (#2077), {@code isx mcp register} registers it
 * with Claude Code, Codex or opencode (#2189, #2214), and {@code isx mcp config} prints the entry any MCP client
 * takes to start it (#2078). The approvals are written by {@link InitCommand}, never by the
 * {@code mcp} package.
 */
@CommandDefinition(
        name = "mcp",
        description = "Serve isx to a local AI agent over MCP (stdio), or set up what it may use",
        generateHelp = true,
        groupCommands = { McpCommand.Setup.class, McpCommand.Register.class, McpCommand.Config.class }
)
public class McpCommand extends BaseCommand {

    @Option(name = "caller-instance", description = "Serve this isx instance, branched with --mcp-client, "
            + "instead of the process that started isx mcp. The proxy runs this for each MCP "
            + "connection to mcp.isx.internal.")
    String callerInstance;

    @Option(name = "workshop", hasValue = false, description = "Serve the workshop server, instead of isx mcp's tools,"
            + " to the isx workshop instance --caller-instance names. The proxy runs this for each MCP "
            + "connection to mcp.isx.internal/workshop.")
    boolean workshop;

    @Override
    protected CommandResult doExecute() throws Exception {
        return CommandResult.valueOf(McpMain.run(InitCommand::hasBeenInitialized, callerInstance, workshop));
    }

    @CommandDefinition(name = "setup",
            description = "Approve the templates agents may use, and register isx mcp with Claude Code if installed (needs a terminal)",
            generateHelp = true)
    public static class Setup extends BaseCommand {
        @Override
        protected CommandResult doExecute() {
            return CommandResult.valueOf(new InitCommand().setupMcpAlone());
        }
    }

    /**
     * {@code isx mcp register <agent>} (#2189): registers {@code isx mcp} with Claude Code, Codex or opencode
     * through the agent's own CLI, in the form {@link McpLaunch} gives this host, so an agent that
     * installed isx runs one command and never chooses the {@code sg} form itself.
     * An existing {@code isx} entry is replaced, since one an agent wrote by hand may lack {@code sg}.
     */
    @CommandDefinition(name = "register",
            description = "Register isx mcp with an agent's MCP client: claude, codex or opencode",
            generateHelp = true)
    public static class Register extends BaseCommand {
        @Argument(description = "The agent to register with: claude, codex or opencode")
        String agent;

        @Override
        protected CommandResult doExecute() {
            return CommandResult.valueOf(new Registrar().register(agent, ProxyService.resolveIsxPath()));
        }
    }

    /** The agents {@code isx mcp register} knows, by the name of their isx tool. */
    enum Client {
        CLAUDE("claude", "Claude Code", List.of("claude", "mcp", "add", "--scope", "user", McpClientRegistration.SERVER_NAME, "--"),
                // A local-scope entry, the default of a bare 'claude mcp add', overrides the user one in its directory
                List.of(List.of("claude", "mcp", "remove", "--scope", "user", McpClientRegistration.SERVER_NAME),
                        List.of("claude", "mcp", "remove", "--scope", "local", McpClientRegistration.SERVER_NAME)), false, List.of()),
        // Its add cannot set how long Codex waits for a call, so the same edit as in an instance follows it
        CODEX("codex", "Codex", List.of("codex", "mcp", "add", McpClientRegistration.SERVER_NAME, "--"),
                List.of(List.of("codex", "mcp", "remove", McpClientRegistration.SERVER_NAME)), false,
                List.of("sh", "-c", McpClientRegistration.CODEX_TOOL_TIMEOUT_SCRIPT)),
        // opencode's add replaces an entry of that name in its user-wide opencode.json(c), and it has no remove.
        // It also rewrites the opencode.json of the directory it runs in, so it runs from the home directory.
        OPENCODE("opencode", "opencode", List.of("opencode", "mcp", "add", McpClientRegistration.SERVER_NAME, "--"), List.of(), true, List.of());

        final String tool;
        final String label;
        /** The add command, to which the launch command is appended. */
        final List<String> add;
        /** The commands that remove an existing entry, each in a scope the client reads. */
        final List<List<String>> remove;
        /** Whether its commands run from the home directory rather than the caller's, which they would change. */
        final boolean fromHome;
        /** The command that sets the call timeout in the entry the add wrote, or none where the add sets everything. */
        final List<String> timeout;

        Client(String tool, String label, List<String> add, List<List<String>> remove, boolean fromHome, List<String> timeout) {
            this.tool = tool;
            this.label = label;
            this.add = add;
            this.remove = remove;
            this.fromHome = fromHome;
            this.timeout = timeout;
        }

        static Client named(String name) {
            for (var client : values()) if (client.tool.equals(name)) return client;
            return null;
        }

        /** The isx command that registers {@code isx mcp} with this client, replacing an entry it has. */
        String registerCommand() {
            return "isx mcp register " + tool;
        }

        /** The command that registers {@code launch} with this client. */
        List<String> addCommand(List<String> launch) {
            return McpLaunch.after(add, launch);
        }
    }

    /** {@code isx mcp register}'s work, with the host behind overridable seams for tests. */
    static class Registrar {
        McpLaunch launch = new McpLaunch();

        record Ran(int exit, String output) {}

        int register(String agent, String isxPath) {
            var client = Client.named(agent);
            if (client == null) {
                BuildOutput.error(agent == null || agent.isBlank() ? literal("Name the agent to register with: claude, codex or opencode.")
                                : format("isx mcp register knows claude, codex and opencode, not '%s'.", line(agent)),
                        "For any other agent, add the entry 'isx mcp config' prints to its user-wide MCP settings.");
                return 1;
            }
            if (isxPath == null) {
                BuildOutput.error("Could not find the installed isx binary.", "Install it (see https://isx.run), then run this again.");
                return 1;
            }
            if (!hasCommand(client.tool)) {
                BuildOutput.error(format("%s is not installed on this host: '%s' is not on the PATH.", line(client.label), line(client.tool)));
                return 1;
            }
            var form = launch.form();
            var add = client.addCommand(McpLaunch.command(isxPath, form));
            // An entry by that name, from an earlier register or by hand, would make the add fail
            var directory = client.fromHome ? Environment.home().toFile() : null;
            var replaced = false;
            for (var remove : client.remove) replaced |= run(remove, directory).exit() == 0;
            var added = run(add, directory);
            if (added.exit() != 0) {
                var details = new ArrayList<TerminalText>();
                if (!added.output().isBlank()) details.addAll(List.of(TerminalText.guestLines(SecretRedactor.scrubGuest(added.output()).strip())));
                if (replaced) details.add(literal("The earlier '" + McpClientRegistration.SERVER_NAME + "' entry was already removed."));
                details.add(format("Register it yourself: %s", line(McpLaunch.display(add))));
                BuildOutput.error(format("%s could not register isx (exit %s).", line(client.label), number(added.exit())),
                        details.toArray(TerminalText[]::new));
                return 1;
            }
            BuildOutput.ok(format(replaced ? "Replaced the registration of '" + McpClientRegistration.SERVER_NAME + "' with %s: %s"
                            : "Registered '" + McpClientRegistration.SERVER_NAME + "' with %s: %s",
                    line(client.label), line(McpLaunch.display(McpLaunch.command(isxPath, form)))));
            if (form == McpLaunch.Form.SG) {
                BuildOutput.stepNote("It runs under sg " + McpLaunch.GROUP + ", so it reaches Incus from a session older than that group.");
            } else if (launch.sessionRefused(form)) {
                BuildOutput.warn(format("sg is not installed, so isx mcp runs with the groups of %s's session, which lacks "
                                + McpLaunch.GROUP + ".", line(client.label)),
                        format("Start %s again from a new login, or log out and in, before using isx over MCP.", line(client.label)));
            }
            if (!client.timeout.isEmpty() && run(client.timeout, directory).exit() != 0) {
                BuildOutput.warn(format("The entry works, but %s still ends any isx call after its own default time limit,"
                                + " so a long wait or command through isx will time out.", line(client.label)),
                        format("Add 'tool_timeout_sec = " + McpClientRegistration.CALL_TIMEOUT_SECONDS + "' under ["
                                + "mcp_servers." + McpClientRegistration.SERVER_NAME + "] in %s's config.toml, or run this again.",
                                line(client.label)));
            }
            BuildOutput.stepNote(format("%s may load it only in a new session.", line(client.label)));
            return 0;
        }

        boolean hasCommand(String command) {
            return HostPath.isOnPath(command);
        }

        /**
         * Runs {@code command} with no input in {@code directory} (null: this process's), for its exit
         * code and its output, stderr included.
         */
        Ran run(List<String> command, File directory) {
            Privilege.check(command);
            var ready = Subprocess.command(command).timeout(CLIENT_LIMIT).noInput().merged(CLIENT_OUTPUT_LIMIT);
            if (directory != null) ready.directory(directory.toPath());
            return switch (ready.run()) {
                case Subprocess.Outcome.Exited e -> new Ran(e.code(), e.out().stdout().toString());
                case Subprocess.Outcome.TimedOut t -> new Ran(-1, (t.partial().stdout() + "\ngave no answer in "
                        + t.after().toSeconds() + " seconds").strip());
                case Subprocess.Outcome.Cancelled c -> new Ran(-1, "cancelled");
                case Subprocess.Outcome.Interrupted i -> new Ran(-1, "interrupted");
                case Subprocess.Outcome.FailedToStart f -> new Ran(-1, f.cause().getMessage() == null ? "" : f.cause().getMessage());
            };
        }

        /** How long a client's CLI may take to add or remove an entry: it writes one settings file, in a second or two. */
        static final Duration CLIENT_LIMIT = Duration.ofMinutes(2);
        /** The most of a client's answer kept, its end: only its last words are shown. */
        private static final int CLIENT_OUTPUT_LIMIT = 64 * 1024;
    }

    /**
     * {@code isx mcp config} (#2078): the stdio entry that starts {@code isx mcp}, as the
     * {@code mcpServers} JSON most MCP clients take in their settings, in the form
     * {@link McpLaunch} gives this host (#2189). It only prints: a client whose settings isx does
     * not know is set up by pasting it.
     */
    @CommandDefinition(name = "config",
            description = "Print the MCP client entry that starts isx mcp, to paste into an agent's settings",
            generateHelp = true)
    public static class Config extends BaseCommand {
        @Override
        protected CommandResult doExecute() {
            var isx = ProxyService.resolveIsxPath();
            return CommandResult.valueOf(print(isx, isx == null ? McpLaunch.Form.PLAIN : new McpLaunch().form()));
        }

        /** Print the entry for the {@code isx} at {@code isxPath}; null, when none is installed, fails. */
        static int print(String isxPath, McpLaunch.Form form) {
            if (isxPath == null) {
                BuildOutput.error("Could not find the installed isx binary.",
                        "Install it (see https://isx.run), or write the entry by hand with its path as the command and [\"mcp\"] as the args.");
                return 1;
            }
            var launch = McpLaunch.command(isxPath, form);
            var server = new LinkedHashMap<String, Object>();
            server.put("command", launch.getFirst());
            server.put("args", launch.subList(1, launch.size()));
            OutputFormat.printJson(BuildOutput.results(),
                    Map.of("mcpServers", Map.of(McpClientRegistration.SERVER_NAME, server)));
            return 0;
        }
    }
}
