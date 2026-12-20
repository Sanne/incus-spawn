package dev.incusspawn.tool;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * An MCP server a tool provides, as the build registers it with each agent in the image: a stdio
 * {@code command} with its {@code env}, or an HTTPS {@code url} whose bearer token the agent reads
 * from the variable {@code bearerTokenEnv} each time it connects, never a token written into its
 * config. Declared as {@code mcp:} in a tool's YAML ({@link ToolDef.McpEntry}), with parameters
 * substituted; {@link ToolDefValidator#invalidMcpServers} holds the rules below for a definition.
 *
 * @param description what the server offers, for an agent that shows it to the model (Pi); may be null
 * @param bearerTokenEnv may be null, and is only set with {@code url}
 * @param callTimeout how long an agent waits for one call to the server ({@code call-timeout}),
 *                    or null for each agent's own default; each {@link McpClient} writes it in its
 *                    agent's own form, or says it cannot
 */
public record McpServer(String name, String description, List<String> command, Map<String, String> env,
                        String url, String bearerTokenEnv, Duration callTimeout) {

    /** What a server may be named: one an agent's CLI takes as one argument, and none of their option syntax. */
    public static final Pattern NAME = Pattern.compile("[a-z0-9][a-z0-9_-]{0,63}");
    /** A variable name, as a server's environment and a bearer token's source take it. */
    public static final Pattern ENV_NAME = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /**
     * The name that stays the {@code isx} coordinator's ({@code McpClientRegistration}), which
     * every start reconciles: a tool's server by that name would be added by the build and taken
     * out by the next start of an instance that is not a coordinator.
     */
    public static final String RESERVED_NAME = "isx";

    /** The name that stays the workshop server's, which every start reconciles the same way (#3339). */
    public static final String RESERVED_WORKSHOP_NAME = "isx-workshop";

    /** A parameter placeholder substitution left in place, since the parameter has no value. */
    private static final Pattern UNSET_PARAM = Pattern.compile("\\$\\{param_[^}]*}");

    /**
     * Stands for the template's repositories in a server's {@code env} and {@code command}: their
     * paths across the template chain, comma-separated, or empty when it has none; a command
     * argument that is the placeholder alone becomes one argument per path. Expanded when
     * the build registers the server, after every layer's repos are cloned ({@link #expandRepos}).
     */
    public static final String REPO_PATHS = "${isx_repo_paths}";

    /**
     * The longest {@code call-timeout} an entry may set: a day, what isx's own {@code isx} server
     * is given in Codex. A longer one would only stop an agent ending a call that hangs.
     */
    public static final Duration MAX_CALL_TIMEOUT = Duration.ofDays(1);

    public McpServer {
        command = List.copyOf(command);
        env = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(env));
    }

    /** A server whose calls each agent times out by its own default. */
    public McpServer(String name, String description, List<String> command, Map<String, String> env,
                     String url, String bearerTokenEnv) {
        this(name, description, command, env, url, bearerTokenEnv, null);
    }

    /**
     * {@code call-timeout} as written ({@code 90s}, {@code 30m}, {@code 2h}, {@code 1d}): a whole
     * number with one unit, more than zero and at most {@link #MAX_CALL_TIMEOUT}; null when absent
     * or not such a duration, which {@link #problem} refuses.
     */
    public static Duration parseCallTimeout(String value) {
        var parsed = dev.incusspawn.config.ArtifactCacheConfig.parseDuration(value);
        return parsed == null || parsed.isZero() || parsed.compareTo(MAX_CALL_TIMEOUT) > 0 ? null : parsed;
    }

    public boolean stdio() { return url == null; }

    /** {@code entry} with the tool's resolved parameters substituted. */
    public static McpServer of(ToolDef.McpEntry entry, Map<String, String> params) {
        UnaryOperator<String> sub = s -> ParameterSubstitutor.substitute(s, params);
        var env = new LinkedHashMap<String, String>();
        // An optional parameter left unset is not in params: its placeholder empties the variable
        entry.getEnv().forEach((k, v) -> env.put(k,
                UNSET_PARAM.matcher(sub.apply(v == null ? "" : v)).replaceAll("")));
        return new McpServer(entry.getName(), entry.getDescription(),
                entry.getCommand().stream().map(sub).toList(), env, entry.getUrl(), entry.getBearerTokenEnv(),
                parseCallTimeout(entry.getCallTimeout()));
    }

    /** Every {@code ${...}} reference. */
    private static final Pattern REF = Pattern.compile("\\$\\{([^}]+)}");

    /**
     * {@code entry}, which repeats over a list ({@link ToolDef.McpEntry#getForEach}), as one server
     * per item of {@code items}: each item's values ({@code servers.label}, {@code servers.host})
     * and the tool's parameters substituted. An item whose server would still hold a reference,
     * or break {@link #problem}'s rules, is left out and {@code warn} is told why.
     *
     * @param items each served item's label and non-secret fields, as the proxy serves them
     */
    public static List<McpServer> forEach(ToolDef.McpEntry entry, Map<String, String> params,
                                          List<Map<String, String>> items, java.util.function.Consumer<String> warn) {
        var result = new ArrayList<McpServer>();
        for (var item : items) {
            UnaryOperator<String> sub = s -> {
                if (s == null) return null;
                var text = s;
                for (var value : item.entrySet()) text = text.replace("${" + value.getKey() + "}", value.getValue());
                return ParameterSubstitutor.substitute(text, params);
            };
            var expanded = new ToolDef.McpEntry();
            expanded.setName(sub.apply(entry.getName()));
            expanded.setDescription(sub.apply(entry.getDescription()));
            expanded.setUrl(sub.apply(entry.getUrl()));
            expanded.setBearerTokenEnv(entry.getBearerTokenEnv());
            expanded.setCallTimeout(entry.getCallTimeout());
            var problem = problem(expanded);
            if (problem == null && java.util.stream.Stream.of(expanded.getName(), expanded.getDescription(), expanded.getUrl())
                    .anyMatch(text -> text != null && REF.matcher(text).find())) {
                problem = "it still holds a reference no item value fills";
            }
            if (problem != null) {
                warn.accept("MCP server '" + entry.getName() + "' is not registered for one item: " + problem);
                continue;
            }
            result.add(new McpServer(expanded.getName(), expanded.getDescription(), List.of(), Map.of(),
                    expanded.getUrl(), expanded.getBearerTokenEnv(), parseCallTimeout(expanded.getCallTimeout())));
        }
        return result;
    }

    /** The reference a {@code for-each} server's url names its host by ({@code servers.host}), or null. */
    public static String hostRef(String url) {
        if (url == null || !url.startsWith("https://")) return null;
        var rest = url.substring("https://".length());
        var end = rest.indexOf('/');
        var host = end < 0 ? rest : rest.substring(0, end);
        var m = REF.matcher(host);
        return m.matches() ? m.group(1) : null;
    }

    /**
     * This server as the build registers it: a command argument that is {@link #REPO_PATHS} alone
     * replaced by one argument per path (none when there are none), the placeholder within any other
     * argument or variable by the paths comma-separated, and each variable left empty not set at
     * all, which is what an unset parameter means to the server. The program itself is never split,
     * so a stdio command keeps a first word.
     */
    public McpServer expandRepos(List<String> repoPaths) {
        var joined = String.join(",", repoPaths);
        var args = new ArrayList<String>();
        for (int i = 0; i < command.size(); i++) {
            var arg = command.get(i);
            if (i > 0 && arg.equals(REPO_PATHS)) args.addAll(repoPaths);
            else args.add(arg.replace(REPO_PATHS, joined));
        }
        var expanded = new LinkedHashMap<String, String>();
        env.forEach((k, v) -> {
            var value = v.replace(REPO_PATHS, joined);
            if (!value.isEmpty()) expanded.put(k, value);
        });
        return new McpServer(name, description, args, expanded, url, bearerTokenEnv, callTimeout);
    }

    /**
     * Why {@code entry} cannot be registered, or null when it can. A server's values reach each
     * agent's CLI as arguments, quoted, so these rules are about meaning, not escaping: a name every
     * agent stores as is, exactly one way to reach the server, and a credential only as a variable
     * the agent reads when it connects.
     */
    public static String problem(ToolDef.McpEntry entry) {
        var name = entry.getName();
        if (name == null || !NAME.matcher(name).matches()) {
            return "name must be lowercase letters, digits, '-' and '_', starting with a letter or digit";
        }
        if (RESERVED_NAME.equals(name) || RESERVED_WORKSHOP_NAME.equals(name)) {
            return "name '" + name + "' is reserved for isx's own MCP server";
        }
        var hasCommand = !entry.getCommand().isEmpty();
        var hasUrl = entry.getUrl() != null;
        if (hasCommand == hasUrl) return "must set exactly one of 'command' (stdio) or 'url' (HTTP)";
        if (hasCommand) {
            if (entry.getCommand().stream().anyMatch(a -> a == null || a.isEmpty())) {
                return "'command' must not hold an empty argument";
            }
            if (entry.getBearerTokenEnv() != null) return "'bearer-token-env' applies to a 'url' server only";
        } else {
            if (!entry.getUrl().startsWith("https://") || entry.getUrl().chars().anyMatch(Character::isWhitespace)) {
                return "'url' must be an https:// URL";
            }
            if (!entry.getEnv().isEmpty()) return "'env' applies to a 'command' server only";
            if (entry.getBearerTokenEnv() != null && !ENV_NAME.matcher(entry.getBearerTokenEnv()).matches()) {
                return "'bearer-token-env' must be a variable name";
            }
        }
        for (var key : entry.getEnv().keySet()) {
            if (!ENV_NAME.matcher(key).matches()) return "env key '" + key + "' is not a variable name";
        }
        if (entry.getCallTimeout() != null && parseCallTimeout(entry.getCallTimeout()) == null) {
            return "'call-timeout' must be a whole number with one unit (s, m, h or d), more than zero and at most 1d";
        }
        return null;
    }
}
