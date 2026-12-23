package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.config.Jjq;
import dev.incusspawn.proxy.McpClientRegistration;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The {@code isx} entries that {@code isx mcp register} and init wrote to the MCP clients on this
 * host, read to find one whose isx is gone, as after isx moved from one install channel to
 * another (#3563): the entry holds isx's full path, and the client can then no longer start it.
 *
 * <p>It only reads the clients' own files. Asking a client, as {@code claude mcp get} does, starts
 * the server it names, and so isx mcp's orphan sweep (#2099).
 */
final class McpEntryProbe {

    private McpEntryProbe() {}

    /**
     * An entry of {@code client}'s, in {@code file} as a person reads it, that runs {@code missing},
     * which is not there. {@code outranks} when the client would still use it after
     * {@code isx mcp register}, which has the client write another file that this one overrides.
     */
    record Gone(McpCommand.Client client, String file, String missing, boolean outranks) {}

    /** A JSON string, kept, or a comment, dropped: opencode's settings may hold comments. */
    private static final Pattern JSONC_COMMENT = Pattern.compile(
            "(\"[^\"\\\\]*+(?:\\\\.[^\"\\\\]*+)*+\")|//[^\n]*+|/\\*.*?\\*/", Pattern.DOTALL);
    /** A JSON string, kept, or a comma that only a closing bracket follows, dropped. */
    private static final Pattern JSONC_TRAILING_COMMA = Pattern.compile(
            "(\"[^\"\\\\]*+(?:\\\\.[^\"\\\\]*+)*+\")|,(?=\\s*[}\\]])", Pattern.DOTALL);

    private static final Pattern TOML_TABLE = Pattern.compile("^\\s*\\[.*");
    private static final Pattern TOML_ISX_TABLE = Pattern.compile(
            "^\\s*\\[\\s*mcp_servers\\s*\\.\\s*[\"']?" + McpClientRegistration.SERVER_NAME + "[\"']?\\s*]\\s*(#.*)?$");
    /** Possessive, as {@link #TOML_ARGS} is: a repeated group that can backtrack overflows the stack on a long string. */
    private static final String TOML_TEXT = "(?:\"\"\"(?:[^\"\\\\\n]|\\\\.|\"(?!\"\"))*+\"\"\"|\"[^\"\\\\\n]*+(?:\\\\.[^\"\\\\\n]*+)*+\"|'[^'\n]*+')";
    /** An escape, kept, or a bare quote, which a string in triple quotes may hold. */
    private static final Pattern TOML_BARE_QUOTE = Pattern.compile("(\\\\.)|\"");
    private static final Pattern TOML_STRING = Pattern.compile(TOML_TEXT);
    private static final Pattern TOML_COMMAND = Pattern.compile("^\\s*command\\s*=\\s*(" + TOML_TEXT + ")", Pattern.MULTILINE);
    private static final Pattern TOML_ARGS = Pattern.compile(
            "^\\s*args\\s*=\\s*\\[((?:\\s*" + TOML_TEXT + "\\s*,?)*+)\\s*]", Pattern.MULTILINE);
    private static final Pattern TOML_DISABLED = Pattern.compile("^\\s*enabled\\s*=\\s*false\\b", Pattern.MULTILINE);

    /** The entries on this host whose isx is gone, a client each at most. */
    static List<Gone> gone() {
        var env = System.getenv();
        return gone(new HostAgentProbe.Host(Environment.home(), env, HostAgentProbe.pathDirs(env.get("PATH"))),
                Path.of("").toAbsolutePath());
    }

    /**
     * {@link #gone()} for {@code host} and a client running in {@code directory}. A client whose
     * command is not on the {@code PATH} is left out, since {@code isx mcp register} needs it, and
     * so is one whose settings cannot be read.
     */
    static List<Gone> gone(HostAgentProbe.Host host, Path directory) {
        var found = new ArrayList<Gone>();
        for (var client : McpCommand.Client.values()) {
            if (!host.onPath(client.tool)) continue;
            try {
                var files = files(client, host);
                for (var file : files) {
                    var commands = commands(client, host.read(file), file, directory);
                    if (commands.isEmpty()) continue;
                    var missing = missing(commands);
                    if (missing != null) {
                        found.add(new Gone(client, host.display(file), missing,
                                files.stream().skip(files.indexOf(file) + 1).anyMatch(Files::exists)));
                    }
                    break; // The files after it are overridden
                }
            } catch (RuntimeException unreadable) {
                // Settings that cannot be read or parsed: nothing can be said of their entry
            }
        }
        return List.copyOf(found);
    }

    /**
     * The user-wide settings files of {@code client}, one that overrides another before it.
     * opencode's {@code mcp add} writes {@code opencode.json} when both of its files exist, though
     * {@code opencode.jsonc} overrides it.
     */
    private static List<Path> files(McpCommand.Client client, HostAgentProbe.Host host) {
        return switch (client) {
            case CLAUDE -> {
                var dir = host.env("CLAUDE_CONFIG_DIR");
                yield List.of((dir == null ? host.home() : Path.of(dir)).resolve(".claude.json"));
            }
            case CODEX -> {
                var dir = host.env("CODEX_HOME");
                yield List.of((dir == null ? host.home().resolve(".codex") : Path.of(dir)).resolve("config.toml"));
            }
            case OPENCODE -> {
                var dir = host.xdg("XDG_CONFIG_HOME", ".config").resolve("opencode");
                yield List.of(dir.resolve("opencode.jsonc"), dir.resolve("opencode.json"));
            }
        };
    }

    private static List<List<String>> commands(McpCommand.Client client, String text, Path file, Path directory) {
        if (text.isBlank()) return List.of();
        return switch (client) {
            case CLAUDE -> claude(Jjq.parseForeign(text, file.toString()), directory);
            case CODEX -> codex(text);
            case OPENCODE -> opencode(Jjq.parseForeign(withoutComments(text), file.toString()));
        };
    }

    /**
     * The command of each {@code isx} entry in Claude Code's {@code .claude.json}: the user scope's,
     * and the local one's, which Claude Code keys by the directory it runs in. Empty when isx is not
     * registered; an entry with no command, such as one with a URL, is an empty list.
     */
    static List<List<String>> claude(JqValue config, Path directory) {
        var found = new ArrayList<List<String>>();
        if (!(config instanceof JqObject root)) return found;
        addEntry(found, root.get("mcpServers"));
        if (root.get("projects") instanceof JqObject projects
                && projects.get(directory.toString()) instanceof JqObject project) {
            addEntry(found, project.get("mcpServers"));
        }
        return found;
    }

    private static void addEntry(List<List<String>> found, JqValue servers) {
        if (!(servers instanceof JqObject all) || !all.asMap().containsKey(McpClientRegistration.SERVER_NAME)) return;
        var command = new ArrayList<String>();
        if (all.get(McpClientRegistration.SERVER_NAME) instanceof JqObject entry
                && entry.get("command") instanceof JqValue program && program.isString()) {
            command.add(program.asText());
            command.addAll(texts(entry.get("args")));
        }
        found.add(command);
    }

    /** opencode's entry, whose {@code command} is the program and its arguments in one list. */
    private static List<List<String>> opencode(JqValue config) {
        if (!(config instanceof JqObject root) || !(root.get("mcp") instanceof JqObject servers)
                || !(servers.get(McpClientRegistration.SERVER_NAME) instanceof JqObject entry)) return List.of();
        var enabled = entry.get("enabled");
        // Turned off, it runs nothing, and still overrides the other file's
        if (enabled != null && enabled.isBoolean() && !enabled.asBoolean(true)) return List.of(List.of());
        return List.of(texts(entry.get("command")));
    }

    /** Codex's entry, read from its table's own lines; TOML in any other form is not read. */
    private static List<List<String>> codex(String text) {
        var table = new StringBuilder();
        var inside = false;
        for (var line : text.lines().toList()) {
            if (TOML_ISX_TABLE.matcher(line).matches()) inside = true;
            else if (inside && TOML_TABLE.matcher(line).matches()) break;
            else if (inside) table.append(line).append('\n');
        }
        var program = TOML_COMMAND.matcher(table);
        if (!program.find() || TOML_DISABLED.matcher(table).find()) return List.of();
        var command = new ArrayList<String>();
        command.add(tomlText(program.group(1)));
        var args = TOML_ARGS.matcher(table);
        if (args.find()) TOML_STRING.matcher(args.group(1)).results().forEach(m -> command.add(tomlText(m.group())));
        return List.of(command);
    }

    /**
     * A TOML string's value; a basic one's escapes that paths and shell words use are JSON's. Codex
     * writes one that holds both kinds of quote, as {@code sg}'s for a path with an apostrophe, in
     * triple quotes.
     */
    private static String tomlText(String quoted) {
        if (quoted.startsWith("\"\"\"")) {
            quoted = "\"" + TOML_BARE_QUOTE.matcher(quoted.substring(3, quoted.length() - 3))
                    .replaceAll(m -> Matcher.quoteReplacement(m.group(1) != null ? m.group() : "\\\"")) + "\"";
        }
        return quoted.startsWith("'") ? quoted.substring(1, quoted.length() - 1)
                : Jjq.parseForeign(quoted, "config.toml").asText();
    }

    private static List<String> texts(JqValue list) {
        var texts = new ArrayList<String>();
        if (list instanceof JqArray array) {
            for (var i = 0; i < array.size(); i++) {
                var item = array.get(i);
                texts.add(item.isString() ? item.asText() : "");
            }
        }
        return texts;
    }

    static String withoutComments(String jsonc) {
        var plain = JSONC_COMMENT.matcher(jsonc).replaceAll("$1");
        return JSONC_TRAILING_COMMA.matcher(plain).replaceAll("$1");
    }

    /** The first program that {@code commands} run and that is not there, or null. */
    static String missing(List<List<String>> commands) {
        for (var command : commands) {
            var program = McpLaunch.programOf(command);
            if (program != null && Files.notExists(program)) return program.toString();
        }
        return null;
    }
}
