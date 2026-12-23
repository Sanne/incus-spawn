package dev.incusspawn.tool;

import dev.incusspawn.config.Jjq;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusException;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqNumber;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValues;

import java.util.ArrayList;
import java.util.List;

/**
 * The agents that take a tool's MCP servers ({@link ToolSetup#mcpClient}), each in its own form.
 * Claude Code, Codex and Pi are driven through their own {@code mcp add} and {@code mcp remove},
 * so each CLI stays the authority on its file. opencode's {@code mcp add} has no remove and
 * rewrites the {@code opencode.json} of the directory it runs in, so isx merges its entries into
 * the user config {@link OpencodeSetup} writes. A bearer token is always a variable the agent
 * reads when it connects, never a value written into its config.
 */
public final class McpClients {

    private McpClients() {}

    /** The header a bearer token goes in. */
    static final String AUTHORIZATION = "Authorization";

    /**
     * Claude Code: {@code claude mcp add-json} at user scope, after a removal, since add-json
     * refuses a name already there. A token is sent by a {@code headersHelper}, which Claude Code
     * runs before each request, so it reads the variable as it is then.
     */
    public static final McpClient CLAUDE = new McpClient() {
        @Override public String agent() { return "claude"; }

        @Override public String addScript(McpServer server) {
            return removeScript(server.name()) + " && claude mcp add-json --scope user "
                    + Container.shellQuote(server.name()) + " " + Container.shellQuote(claudeJson(server));
        }

        @Override public String removeScript(String name) {
            return "{ claude mcp remove --scope user " + Container.shellQuote(name) + " >/dev/null 2>&1 || true; }";
        }
    };

    /**
     * The entry {@code claude mcp add-json} takes for {@code server}, its call timeout as
     * {@code timeout} in milliseconds, which overrides {@code MCP_TOOL_TIMEOUT} for this server.
     */
    static String claudeJson(McpServer server) {
        var json = JqObject.builder(5);
        if (server.stdio()) {
            var args = JqArray.arrayBuilder();
            server.command().subList(1, server.command().size()).forEach(args::add);
            var env = JqObject.builder(server.env().size());
            server.env().forEach(env::put);
            json.put("type", "stdio").put("command", server.command().getFirst())
                    .put("args", args.build()).put("env", env.build());
        } else {
            json.put("type", "http").put("url", server.url());
            if (server.bearerTokenEnv() != null) {
                json.put("headersHelper", "printf '{\"" + AUTHORIZATION + "\":\"Bearer %s\"}' \"$"
                        + server.bearerTokenEnv() + "\"");
            }
        }
        millisTimeout(json, server, "timeout");
        return json.build().toJsonString();
    }

    /**
     * Shell that writes {@code tool_timeout_sec = <seconds>} into the table of the server
     * {@code name} in Codex's {@code config.toml} ({@code CODEX_HOME}, else {@code ~/.codex}, as
     * Codex finds it), right after the table's header, unless the table already has the key:
     * {@code codex mcp add} has no option for it, and an add rewrites the table without it, so it
     * runs after every add, for a tool's server at build ({@link #CODEX}) as for isx's own on the
     * host and at each start ({@code McpClientRegistration}). A symlink to the file, such as a
     * dotfiles manager makes on a host, is followed, so the link is kept. The new text goes to a
     * copy beside the file, made by {@code cp -p} under {@code umask 077} so it has the file's
     * mode and is never readable by others, and is renamed over it, so a killed edit never leaves
     * the file cut short. A file without the table fails, and changes nothing. It runs only
     * {@code grep}, {@code sed} and coreutils, which the Fedora base image has, and never awk,
     * which it has not (#3396); the host's {@code sed} may be macOS's.
     *
     * @param name a server name ({@link McpServer#NAME}), which Codex writes as a bare TOML key
     */
    public static String codexToolTimeoutScript(String name, long seconds) {
        if (!McpServer.NAME.matcher(name).matches()) throw new IllegalArgumentException("Not a server name: " + name);
        var table = "[mcp_servers." + name + "]";
        var header = codexTableAddress(name);
        return "umask 077; f=${CODEX_HOME:-$HOME/.codex}/config.toml; "
                + "f=$(realpath \"$f\" 2>/dev/null || printf '%s' \"$f\"); t=$f.isx-$$; "
                + "grep -qxF '" + table + "' \"$f\" || exit 1; "
                + "sed -n '" + header + ",/^\\[/p' \"$f\" | grep -v '^\\[' | grep -q '" + CODEX_TIMEOUT_KEY + "' && exit 0; "
                // The shell's own loop inserts the line, keeping the script on one line: sed's a\ needs a line of its own
                + "cp -p \"$f\" \"$t\" && while IFS= read -r l || [ -n \"$l\" ]; do printf '%s\\n' \"$l\"; "
                + "if [ \"$l\" = '" + table + "' ]; then printf '%s\\n' 'tool_timeout_sec = " + seconds + "'; fi; "
                + "done < \"$f\" > \"$t\" "
                + "&& mv -f \"$t\" \"$f\"; r=$?; rm -f \"$t\"; exit $r";
    }

    /** A {@code tool_timeout_sec} key's line in Codex's {@code config.toml}, as a basic regular expression. */
    public static final String CODEX_TIMEOUT_KEY = "^[[:blank:]]*tool_timeout_sec[[:blank:]]*=";

    /**
     * The sed address of the header of server {@code name}'s table in Codex's {@code config.toml}:
     * a name ({@link McpServer#NAME}) holds no character a basic regular expression reads, so
     * only the brackets and the dot are escaped.
     */
    public static String codexTableAddress(String name) {
        if (!McpServer.NAME.matcher(name).matches()) throw new IllegalArgumentException("Not a server name: " + name);
        return "/^\\[mcp_servers\\." + name + "\\]$/";
    }

    /**
     * Codex: {@code codex mcp add}, which replaces an entry of the same name and keeps the rest of
     * {@code config.toml}, then the server's {@code call-timeout} as its {@code tool_timeout_sec}
     * ({@link #codexToolTimeoutScript}), which the add cannot set.
     */
    public static final McpClient CODEX = new McpClient() {
        @Override public String agent() { return "codex"; }

        @Override public String addScript(McpServer server) {
            var args = new ArrayList<>(List.of("codex", "mcp", "add", server.name()));
            if (server.stdio()) {
                server.env().forEach((k, v) -> args.addAll(List.of("--env", k + "=" + v)));
                args.add("--");
                args.addAll(server.command());
            } else {
                args.addAll(List.of("--url", server.url()));
                if (server.bearerTokenEnv() != null) args.addAll(List.of("--bearer-token-env-var", server.bearerTokenEnv()));
            }
            var add = McpClient.quoted(args) + " >/dev/null";
            if (server.callTimeout() == null) return add;
            return add + " && sh -c " + Container.shellQuote(codexToolTimeoutScript(server.name(), server.callTimeout().toSeconds()));
        }

        @Override public String removeScript(String name) {
            return "{ codex mcp remove " + Container.shellQuote(name) + " >/dev/null 2>&1 || true; }";
        }
    };

    /**
     * Pi: {@code pi mcp add}, which replaces an entry of the same name. Its tools are
     * {@code direct}, declared to the model as Claude Code declares them, rather than Pi's
     * default of reaching them only from codemode scripts, as {@code isx}'s own entry is.
     */
    public static final McpClient PI = new McpClient() {
        @Override public String agent() { return "pi"; }

        @Override public String addScript(McpServer server) {
            var args = new ArrayList<>(List.of("pi", "mcp", "add", server.name()));
            if (!server.stdio()) {
                args.addAll(List.of("--url", server.url()));
                if (server.bearerTokenEnv() != null) args.addAll(List.of("--bearer-token-env-var", server.bearerTokenEnv()));
            }
            server.env().forEach((k, v) -> args.addAll(List.of("--env", k + "=" + v)));
            args.addAll(List.of("--exposure", "direct"));
            if (server.description() != null && !server.description().isBlank()) {
                args.addAll(List.of("--description", server.description()));
            }
            if (server.stdio()) {
                args.add("--");
                args.addAll(server.command());
            }
            return McpClient.quoted(args) + " >/dev/null";
        }

        @Override public String removeScript(String name) {
            return "{ pi mcp remove " + Container.shellQuote(name) + " >/dev/null 2>&1 || true; }";
        }

        /** The adds, then the call timeouts, which {@code pi mcp add} has no option for, merged into the entries it wrote. */
        @Override public void apply(Container container, List<McpServer> servers, List<String> stale) {
            McpClient.super.apply(container, servers, stale);
            var timed = servers.stream().filter(server -> server.callTimeout() != null).toList();
            if (timed.isEmpty()) return;
            var read = container.exec("cat", PiSetup.MCP_CONFIG_PATH);
            if (!read.success()) {
                throw new IncusException("Could not read " + PiSetup.MCP_CONFIG_PATH + " to set Pi's MCP call timeouts");
            }
            container.writeFile(PiSetup.MCP_CONFIG_PATH, piTimeouts(read.stdout().forParsing(), timed));
            container.chown(PiSetup.MCP_CONFIG_PATH, "agentuser:agentuser");
        }
    };

    /**
     * {@code config}, Pi's {@code mcp.json}, with each of {@code servers}' call timeout as its
     * entry's {@code timeout}, in seconds. {@code pi mcp add} replaces an entry whole, so a server
     * whose timeout was dropped needs no edit: its add already took the key out.
     */
    static String piTimeouts(String config, List<McpServer> servers) {
        if (!(Jjq.parseForeign(config, PiSetup.MCP_CONFIG_PATH) instanceof JqObject root)
                || !(root.get("mcpServers") instanceof JqObject mcp)) {
            throw new IncusException(PiSetup.MCP_CONFIG_PATH + " has no mcpServers object");
        }
        for (var server : servers) {
            if (!(mcp.get(server.name()) instanceof JqObject entry)) {
                throw new IncusException(PiSetup.MCP_CONFIG_PATH + " has no entry for " + server.name());
            }
            mcp = mcp.with(server.name(), entry.with("timeout", JqNumber.of(server.callTimeout().toSeconds())));
        }
        return JqValues.toPrettyJsonString(root.with("mcpServers", mcp)) + "\n";
    }

    /**
     * opencode: its entries merged into the {@code mcp} object of the user config isx writes, in
     * the forms opencode 1.x reads. Entries isx did not register are kept as they are.
     */
    public static final McpClient OPENCODE = new McpClient() {
        @Override public String agent() { return "opencode"; }

        @Override public String addScript(McpServer server) {
            throw new UnsupportedOperationException("opencode's entries are merged into its config");
        }

        @Override public String removeScript(String name) {
            throw new UnsupportedOperationException("opencode's entries are merged into its config");
        }

        @Override public void apply(Container container, List<McpServer> servers, List<String> stale) {
            if (servers.isEmpty() && stale.isEmpty()) return;
            var read = container.exec("cat", OpencodeSetup.CONFIG_PATH);
            if (!read.success()) {
                throw new IncusException("Could not read " + OpencodeSetup.CONFIG_PATH + " to register MCP servers with opencode");
            }
            container.writeFile(OpencodeSetup.CONFIG_PATH, opencodeConfig(read.stdout().forParsing(), servers, stale));
            container.chown(OpencodeSetup.CONFIG_PATH, "agentuser:agentuser");
        }
    };

    /** {@code config}, opencode's user config, with {@code servers} put into its {@code mcp} object and {@code stale} taken out. */
    static String opencodeConfig(String config, List<McpServer> servers, List<String> stale) {
        if (!(Jjq.parseForeign(config, OpencodeSetup.CONFIG_PATH) instanceof JqObject root)) {
            throw new IncusException(OpencodeSetup.CONFIG_PATH + " is not a JSON object");
        }
        var mcp = root.get("mcp") instanceof JqObject existing ? existing : JqObject.EMPTY;
        for (var name : stale) mcp = mcp.without(name);
        for (var server : servers) mcp = mcp.with(server.name(), opencodeEntry(server));
        return JqValues.toPrettyJsonString(root.with("mcp", mcp)) + "\n";
    }

    /** Gemini CLI: {@code mcpServers} in its {@code settings.json}, which expands {@code ${VAR}} when it loads the file. */
    public static final McpClient GEMINI = jsonFile("gemini", GeminiSetup.CONFIG_PATH, false, McpClients::geminiEntry);

    /**
     * Bob Shell, a Gemini CLI fork that reads its servers from {@code mcpServers} in
     * {@code ~/.bob/settings/mcp.json}, never from its {@code settings.json} (#2868), a remote one
     * under {@code url}, and expands a variable in a header only as {@code ${env:VAR}}, sending a
     * bare {@code ${VAR}} as written (#2870).
     */
    public static final McpClient BOB = jsonFile("bob", BobSetup.MCP_PATH, true, McpClients::bobEntry);

    static JqObject geminiEntry(McpServer server) {
        return geminiForm(server, "httpUrl", "${");
    }

    static JqObject bobEntry(McpServer server) {
        return geminiForm(server, "url", "${env:");
    }

    /**
     * Gemini CLI's entry, a remote server's address under {@code urlKey} and its bearer token's
     * variable opened by {@code variableOpening}.
     */
    private static JqObject geminiForm(McpServer server, String urlKey, String variableOpening) {
        var entry = JqObject.builder(5);
        if (server.stdio()) {
            stdio(entry, server);
        } else {
            entry.put(urlKey, server.url());
            bearerHeader(entry, server, variableOpening);
        }
        millisTimeout(entry, server, "timeout");
        return entry.build();
    }

    /**
     * Antigravity CLI: {@code mcpServers} in {@code ~/.gemini/config/mcp_config.json}, a remote
     * server under {@code serverUrl}, as {@code agy mcp add} writes it. It expands no variable in
     * that file (its own plugin guide says so, and a {@code ${VAR}} header reaches the server as
     * written), so a server whose bearer token is read from a variable is registered as a stdio
     * server running {@link McpStdioBridge}, which reads the variable it was started with: the
     * token is never written there (#2476).
     */
    public static final McpClient ANTIGRAVITY = withBridge(
            jsonFile("antigravity", AntigravitySetup.MCP_CONFIG_PATH, true, McpClients::antigravityEntry));

    static JqObject antigravityEntry(McpServer server) {
        var entry = JqObject.builder(5);
        if (server.stdio()) {
            stdio(entry, server);
        } else if (server.bearerTokenEnv() != null) {
            // agy hands its own environment to the server it starts, so the variable is read there
            stdio(entry, new McpServer(server.name(), null, McpStdioBridge.commandForBearer(server.url(), server.bearerTokenEnv()),
                    java.util.Map.of(), null, null));
        } else {
            entry.put("serverUrl", server.url());
        }
        // In seconds; it replaces agy's connect and list limit too, which a call timeout outlasts
        if (server.callTimeout() != null) entry.put("timeoutSeconds", JqNumber.of(server.callTimeout().toSeconds()));
        return entry.build();
    }

    /** {@code client}, putting the bridge in the guest first when a server needs it. */
    private static McpClient withBridge(McpClient client) {
        return new McpClient() {
            @Override public String agent() { return client.agent(); }

            @Override public String addScript(McpServer server) { return client.addScript(server); }

            @Override public String removeScript(String name) { return client.removeScript(name); }

            @Override public void apply(Container container, List<McpServer> servers, List<String> stale) {
                if (servers.stream().anyMatch(s -> s.bearerTokenEnv() != null)) McpStdioBridge.install(container);
                client.apply(container, servers, stale);
            }
        };
    }

    /** Copilot CLI: {@code mcpServers} in {@code ~/.copilot/mcp-config.json}, a file it does not create until asked. */
    public static final McpClient COPILOT = jsonFile("copilot", CopilotSetup.MCP_CONFIG_PATH, true, McpClients::copilotEntry);

    static JqObject copilotEntry(McpServer server) {
        var entry = JqObject.builder(6);
        if (server.stdio()) {
            entry.put("type", "local");
            stdio(entry, server);
        } else {
            entry.put("type", "http").put("url", server.url());
            bearerHeader(entry, server, "${");
        }
        millisTimeout(entry, server, "timeout");
        return entry.put("tools", JqArray.arrayBuilder().add("*").build()).build();
    }

    /** The server's call timeout as {@code key}, in milliseconds, the unit every agent but Codex, Pi and Antigravity CLI reads. */
    private static void millisTimeout(JqObject.Builder entry, McpServer server, String key) {
        if (server.callTimeout() != null) entry.put(key, JqNumber.of(server.callTimeout().toMillis()));
    }

    private static void stdio(JqObject.Builder entry, McpServer server) {
        var args = JqArray.arrayBuilder();
        server.command().subList(1, server.command().size()).forEach(args::add);
        var env = JqObject.builder(server.env().size());
        server.env().forEach(env::put);
        entry.put("command", server.command().getFirst()).put("args", args.build()).put("env", env.build());
    }

    /**
     * The bearer token as a reference to its variable, the name between {@code variableOpening}
     * and a closing brace, which the agent resolves when it connects.
     */
    private static void bearerHeader(JqObject.Builder entry, McpServer server, String variableOpening) {
        if (server.bearerTokenEnv() == null) return;
        entry.put("headers", JqObject.builder(1)
                .put(AUTHORIZATION, "Bearer " + variableOpening + server.bearerTokenEnv() + "}").build());
    }

    /**
     * An agent whose servers are the {@code mcpServers} object of one JSON file, merged as
     * opencode's are: what isx did not register stays. {@code optional} files may be missing.
     */
    private static McpClient jsonFile(String agent, String path, boolean optional,
                                      java.util.function.Function<McpServer, JqObject> entry) {
        return new McpClient() {
            @Override public String agent() { return agent; }

            @Override public String addScript(McpServer server) {
                throw new UnsupportedOperationException(agent + "'s entries are merged into its config");
            }

            @Override public String removeScript(String name) {
                throw new UnsupportedOperationException(agent + "'s entries are merged into its config");
            }

            @Override public void apply(Container container, List<McpServer> servers, List<String> stale) {
                if (servers.isEmpty() && stale.isEmpty()) return;
                var read = container.sh(optional ? "if [ -f " + path + " ]; then cat " + path + "; fi"
                        : "cat " + path);
                if (!read.success()) {
                    throw new IncusException("Could not read " + path + " to register MCP servers with " + agent);
                }
                var text = read.stdout().isBlank() ? "{}" : read.stdout().forParsing();
                container.shAsUser("agentuser", "mkdir -p \"$(dirname " + path + ")\"").assertSuccess("Failed to create the directory of " + path);
                container.writeFile(path, mergeServers(text, path, servers, stale, entry));
                container.chown(path, "agentuser:agentuser");
            }
        };
    }

    /** {@code config} with {@code servers} put into its {@code mcpServers} object, as {@code entry} renders them, and {@code stale} taken out. */
    static String mergeServers(String config, String path, List<McpServer> servers, List<String> stale,
                               java.util.function.Function<McpServer, JqObject> entry) {
        if (!(Jjq.parseForeign(config, path) instanceof JqObject root)) {
            throw new IncusException(path + " is not a JSON object");
        }
        var mcp = root.get("mcpServers") instanceof JqObject existing ? existing : JqObject.EMPTY;
        for (var name : stale) mcp = mcp.without(name);
        for (var server : servers) mcp = mcp.with(server.name(), entry.apply(server));
        return JqValues.toPrettyJsonString(root.with("mcpServers", mcp)) + "\n";
    }

    private static JqObject opencodeEntry(McpServer server) {
        var entry = JqObject.builder(5);
        if (server.stdio()) {
            var command = JqArray.arrayBuilder();
            server.command().forEach(command::add);
            var env = JqObject.builder(server.env().size());
            server.env().forEach(env::put);
            entry.put("type", "local").put("command", command.build()).put("environment", env.build());
        } else {
            entry.put("type", "remote").put("url", server.url());
            if (server.bearerTokenEnv() != null) {
                entry.put("headers", JqObject.builder(1)
                        .put(AUTHORIZATION, "Bearer {env:" + server.bearerTokenEnv() + "}").build());
            }
        }
        // It also bounds connecting and listing the tools, which a call timeout outlasts
        millisTimeout(entry, server, "timeout");
        return entry.put("enabled", true).build();
    }
}
