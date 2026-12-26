package dev.incusspawn.config;

import dev.incusspawn.Environment;
import dev.incusspawn.Warnings;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.HostLock;
import io.hyperfoil.tools.jjq.mapper.JqAnySetter;
import io.hyperfoil.tools.jjq.mapper.JqConverter;
import io.hyperfoil.tools.jjq.mapper.JqInclude;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqName;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static dev.incusspawn.util.TerminalText.lines;

/**
 * {@code ~/.config/incus-spawn/mcp.yaml}: what {@code isx mcp} lets a local agent do. Only a
 * person edits it -- the MCP server reads it on every call and has no way to write it.
 *
 * <pre>
 * templates: [tpl-java, tpl-dev]   # the only templates an agent may branch from
 * max-instances: 8                 # per host user, across sessions, counting creates in flight
 * max-concurrent-tasks: 8          # background commands and delegated agents, per host user, across sessions
 * orphan-grace-hours: 24           # how long an instance outlives the session that held it
 * dormant-after-hours: 24          # past that, an orphan kept only for a task that shows no
 *                                  # activity this long is stopped, not destroyed
 * dormant-grace-hours: 168         # and destroyed this long after it was stopped
 * summary-model: haiku             # the model that answers a tool's `ask`, inside the instance
 * host-tools:                      # user-defined MCP tools that run a command on the host
 *   instance-inventory:
 *     command: ~/incus-spawn/scripts/instance-inventory.sh
 *     description: Read-only inventory of stopped isx instances
 *     timeout: 300                 # seconds; default 60, 0 = no limit
 *     min-interval: 10             # seconds between invocations; default 10, 0 = no limit
 * </pre>
 *
 * A missing or empty file approves nothing. One that cannot be read, does not parse, or holds
 * a key or value isx does not know is {@link Invalid}: nothing that depends on the policy may
 * run until it is fixed, so a mistyped restriction is never dropped in silence (#1331). An
 * {@code mcp:} section left in {@code config.yaml} is never read.
 *
 * Delegates run with full access inside their instance, which is the boundary (#1857): the
 * keys that once narrowed them ({@link #RETIRED}) still load, have no effect, and are named by
 * {@link #retiredKeysNotice()} so the user can delete them.
 *
 * Unset limits are never written back, so a saved file does not pin today's defaults.
 */
@JqInclude(JqInclude.Include.NON_NULL)
@JqMapped
public class McpConfig extends McpUndeclaredKeys {

    public static final String FILE_NAME = "mcp.yaml";

    /** Why the policy file cannot be used; its message names the file and says what is wrong. */
    public static final class Invalid extends IllegalStateException {
        private final String why;

        Invalid(String why, String message) {
            super(message);
            this.why = why;
        }

        /** What is wrong, without what refusing the live file means for {@code isx mcp}: for a draft checked before use. */
        public String why() {
            return why;
        }
    }

    public static final int DEFAULT_MAX_INSTANCES = 8;
    public static final int DEFAULT_MAX_CONCURRENT_TASKS = 8;
    /**
     * Settings removed in #1857, accepted so a file that still sets them keeps working. A
     * {@code codex:} section is one only while it holds nothing but its sandbox settings.
     */
    static final Set<String> RETIRED = Set.of(
            "delegate-max-turns", "delegate-permission-mode", "delegate-permission-modes", "codex");
    /** The settings mcp.yaml takes, which an unknown key is matched against for what it meant (#2463). */
    static final List<String> KEYS = List.of("templates", "max-instances", "max-concurrent-tasks",
            "orphan-grace-hours", "dormant-after-hours", "dormant-grace-hours", "summary-model", "host-tools");
    private static final Set<String> RETIRED_CODEX = Set.of("sandbox-mode", "sandbox-modes");
    public static final int DEFAULT_ORPHAN_GRACE_HOURS = 24;
    public static final int DEFAULT_DORMANT_AFTER_HOURS = 24;
    public static final int DEFAULT_DORMANT_GRACE_HOURS = 168;
    /**
     * A Claude Code model alias, so a template that maps its models elsewhere (Vertex, Bedrock)
     * through {@code ANTHROPIC_DEFAULT_HAIKU_MODEL} is followed.
     */
    public static final String DEFAULT_SUMMARY_MODEL = "haiku";
    /**
     * Model names are passed to {@code claude}; nothing else is allowed.
     * A model starts with a letter or digit, so it cannot be read as an option.
     */
    private static final Pattern MODEL = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._:@/\\[\\]-]{0,119}");

    @JqName("templates")
    private List<String> templates;
    @JqName("max-instances")
    @JqConverter(IntegerConverter.class)
    private Integer maxInstances;
    @JqName("max-concurrent-tasks")
    @JqConverter(IntegerConverter.class)
    private Integer maxConcurrentTasks;
    @JqName("orphan-grace-hours")
    @JqConverter(IntegerConverter.class)
    private Integer orphanGraceHours;
    @JqName("dormant-after-hours")
    @JqConverter(IntegerConverter.class)
    private Integer dormantAfterHours;
    @JqName("dormant-grace-hours")
    @JqConverter(IntegerConverter.class)
    private Integer dormantGraceHours;
    @JqName("summary-model")
    private String summaryModel;

    @JqName("host-tools")
    @JqInclude(JqInclude.Include.NON_NULL)
    private Object hostToolsRaw;

    @JqAnySetter
    public void setUnknown(String key, Object value) {
        if (!RETIRED.contains(key)) {
            unknown.add(key);
        } else if (!key.equals("codex") || value == null || value instanceof Map<?, ?> m && m.isEmpty()) {
            retired.add(key);
        } else if (value instanceof Map<?, ?> codex) {
            for (var k : codex.keySet()) {
                if (RETIRED_CODEX.contains(String.valueOf(k))) retired.add("codex." + k);
                else unknown.add("codex." + k);
            }
        } else {
            unknown.add(key);
        }
    }

    /**
     * A user-defined host tool: a command the user wrote, exposed as an MCP tool an agent can
     * trigger.
     * The agent has no influence on the command string (v1 has no arguments).
     *
     * @param name the YAML key (hyphens allowed); the MCP tool name replaces hyphens with underscores
     * @param command run via {@code bash -c}; tilde expansion works
     * @param description shown to the model
     * @param timeout seconds; 0 = no limit
     * @param minInterval seconds between invocations; 0 = no limit.
     *                    A positive interval also forbids concurrent invocations.
     */
    public record HostTool(String name, String command, String description,
                           int timeout, int minInterval) {
        public static final int DEFAULT_TIMEOUT = 60;
        public static final int MAX_TIMEOUT = 600;
        public static final int DEFAULT_MIN_INTERVAL = 10;
        public static final int MAX_MIN_INTERVAL = 3600;

        public String toolName() {
            return name.replace('-', '_');
        }
    }

    private static final Pattern HOST_TOOL_KEY = Pattern.compile("[a-z][a-z0-9-]{0,39}");
    private static final Set<String> HOST_TOOL_KEYS = Set.of(
            "command", "description", "timeout", "min-interval");

    /**
     * The host tools from {@code host-tools:}, each checked on its own; a wrong entry is dropped
     * with a warning naming it, so one typo never widens what a tool does.
     * Keyed by the YAML key (hyphens), not the MCP tool name (underscores).
     */
    public Map<String, HostTool> hostTools(Consumer<String> warn) {
        if (hostToolsRaw == null) return Map.of();
        if (!(hostToolsRaw instanceof Map<?, ?> map)) {
            warn.accept("Ignoring host-tools: in mcp.yaml (expected a name per tool, each with command: and description:)");
            return Map.of();
        }
        var result = new LinkedHashMap<String, HostTool>();
        map.forEach((key, value) -> {
            var tool = hostTool(String.valueOf(key), value, warn);
            if (tool != null) {
                if (result.containsKey(tool.name())) {
                    warn.accept(ignoringHostTool(tool.name()) + ": it is written more than once");
                } else {
                    result.put(tool.name(), tool);
                }
            }
        });
        return java.util.Collections.unmodifiableMap(result);
    }

    private static HostTool hostTool(String key, Object value, Consumer<String> warn) {
        var name = key.strip().toLowerCase(Locale.ROOT);
        if (!HOST_TOOL_KEY.matcher(name).matches()) {
            warn.accept(ignoringHostTool(key) + ": a host-tool name is 1-40 lowercase letters, digits and hyphens, "
                    + "starting with a letter");
            return null;
        }
        if (!(value instanceof Map<?, ?> fields)) {
            warn.accept(ignoringHostTool(key) + ": expected command: and description: under it");
            return null;
        }
        for (var field : fields.keySet()) {
            if (!HOST_TOOL_KEYS.contains(String.valueOf(field))) {
                warn.accept(ignoringHostTool(key) + ": " + MappedDefinition.unknownKey(field, HOST_TOOL_KEYS, ""));
                return null;
            }
        }
        var command = fields.get("command");
        if (!(command instanceof String cmd) || cmd.isBlank()) {
            warn.accept(ignoringHostTool(key) + ": command: is required and must be a non-empty string");
            return null;
        }
        var description = fields.get("description");
        if (!(description instanceof String desc) || desc.isBlank()) {
            warn.accept(ignoringHostTool(key) + ": description: is required and must be a non-empty string");
            return null;
        }
        int timeout = HostTool.DEFAULT_TIMEOUT;
        if (fields.containsKey("timeout")) {
            var t = asPositiveInt(fields.get("timeout"));
            if (t == null || (t > HostTool.MAX_TIMEOUT && t != 0)) {
                warn.accept(ignoringHostTool(key) + ": timeout must be 0 (no limit) or 1-" + HostTool.MAX_TIMEOUT);
                return null;
            }
            timeout = t;
        }
        int minInterval = HostTool.DEFAULT_MIN_INTERVAL;
        if (fields.containsKey("min-interval")) {
            var mi = asPositiveInt(fields.get("min-interval"));
            if (mi == null || (mi > HostTool.MAX_MIN_INTERVAL && mi != 0)) {
                warn.accept(ignoringHostTool(key) + ": min-interval must be 0 (no limit) or 1-" + HostTool.MAX_MIN_INTERVAL);
                return null;
            }
            minInterval = mi;
        }
        return new HostTool(name, cmd.strip(), desc.strip(), timeout, minInterval);
    }

    private static Integer asPositiveInt(Object value) {
        if (value instanceof Integer i) return i >= 0 ? i : null;
        if (value instanceof Long l) return l >= 0 && l <= Integer.MAX_VALUE ? l.intValue() : null;
        if (value instanceof Short s) return s >= 0 ? s.intValue() : null;
        if (value instanceof Byte b) return b >= 0 ? b.intValue() : null;
        if (value instanceof BigInteger bi) {
            return bi.signum() >= 0 && bi.compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) <= 0
                    ? bi.intValueExact() : null;
        }
        return null;
    }

    private static String ignoringHostTool(String name) {
        return "Ignoring host tool '" + name + "' in mcp.yaml";
    }

    public static Path file() {
        return Environment.configDir().resolve(FILE_NAME);
    }

    /**
     * The policy in {@link #file()}, read now: defaults (nothing approved) when there is none.
     * While config.yaml still has the {@code mcp:} section this file replaced and there is no
     * file yet, it is {@link Invalid} instead: the defaults would widen what the user wrote there
     * (a longer orphan grace, fewer instances), and an {@code isx init} saving its
     * approvals would make that permanent. Nothing is read from the section.
     */
    public static McpConfig load() {
        var file = file();
        var config = read(file);
        if (config != null) {
            config.fromFile = true;
            return config;
        }
        if (hasLegacySection()) {
            throw invalid(file + " does not exist, and the mcp: section of config.yaml it replaced is no longer "
                    + "read; move that section's contents to " + file + ", without the enclosing mcp: key");
        }
        return new McpConfig();
    }

    /**
     * Whether config.yaml still has the old section. One that does not parse cannot say, and
     * {@link SpawnConfig#load} would read it as empty, so it is {@link Invalid} too.
     */
    private static boolean hasLegacySection() {
        try {
            return SpawnConfig.loadStrict().hasLegacyMcpSection();
        } catch (IOException e) {
            throw invalid(file() + " does not exist, and " + YamlErrors.friendly(SpawnConfig.file().toString(), e)
                    + ", so whether it still has the mcp: section that " + FILE_NAME + " replaced cannot be told; "
                    + "fix config.yaml or create " + FILE_NAME);
        }
    }

    static McpConfig load(Path file) {
        var config = read(file);
        return config != null ? config : new McpConfig();
    }

    /** Null when there is no file. */
    private static McpConfig read(Path file) {
        String yaml;
        try {
            yaml = Files.readString(file);
        } catch (NoSuchFileException e) {
            return null;
        } catch (IOException e) {
            throw invalid(file + ": cannot be read (" + e.getMessage() + ")");
        }
        return parse(yaml, file.toString());
    }

    /** {@code yaml} as the contents of {@code name}, validated: what {@link #load} returns. */
    public static McpConfig parse(String yaml, String name) {
        McpConfig config;
        try {
            config = Jjq.mcpConfig(yaml);
        } catch (IOException e) {
            throw invalid(YamlErrors.friendly(name, e));
        }
        if (config == null) return new McpConfig();
        try {
            config.validate();
        } catch (IllegalArgumentException e) {
            throw invalid(name + ": " + e.getMessage());
        }
        return config;
    }

    private static Invalid invalid(String why) {
        return new Invalid(why, why + "; isx mcp refuses everything that depends on it until it is fixed");
    }

    /** Every value checked on use, checked at once, so no call runs on part of a policy. */
    private void validate() {
        if (templates != null && templates.stream().anyMatch(t -> t == null || t.isBlank())) {
            throw new IllegalArgumentException("templates has an empty entry");
        }
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException(unknown.contains("mcp")
                    ? "the settings go at the top level of mcp.yaml, without an enclosing mcp: key"
                    : "unknown key " + String.join(", ", unknown.stream().map(McpConfig::withMeant).toList()));
        }
        summaryModel();
    }

    /** {@code key}, followed by the setting it most likely meant when there is one; never a retired one. */
    private static String withMeant(String key) {
        var meant = key.contains(".") ? null : MappedDefinition.closest(key, KEYS);
        var shown = dev.incusspawn.util.OutputFormat.oneLine(key);
        return meant == null ? shown : shown + " (did you mean '" + meant + "'?)";
    }

    /**
     * What to tell the user while the file still sets settings that no longer have any effect,
     * or null when it sets none.
     */
    public String retiredKeysNotice() {
        return retiredKeysNotice(file().toString());
    }

    /** As {@link #retiredKeysNotice()}, naming {@code name} as the file that sets them. */
    public String retiredKeysNotice(String name) {
        return retired.isEmpty() ? null
                : name + " sets " + String.join(", ", retired) + ", which no longer "
                        + (retired.size() == 1 ? "has" : "have") + " any effect: delegated agents run with full access "
                        + "inside their instance; delete " + (retired.size() == 1 ? "it" : "them");
    }

    /**
     * What to tell the user while {@code config} still has the {@code mcp:} section this file
     * replaced, or null when it has none.
     */
    public static String legacySectionNotice(SpawnConfig config) {
        return config.hasLegacyMcpSection()
                ? "the mcp: section of config.yaml is no longer read; move its contents to " + file()
                        + ", without the enclosing mcp: key"
                : null;
    }

    /**
     * Approve {@code approve} and withdraw {@code withdraw} in {@link #file()} as it is now, read and
     * written under a lock, and return what was saved. The one way to write the file: it takes the
     * change, never a policy read earlier, so an edit made while a person answered stays (#3769).
     * Only {@code isx init}'s step calls this; nothing in {@code isx mcp} may ({@code McpNoWritePathTest}).
     *
     * @param shown the policy the person answered about, read only for whether there was a file: one
     *              that is gone since took its limits with it, and a save would put the defaults there
     * @throws Invalid when the file cannot be used now or is gone; nothing is written
     */
    public static McpConfig changeTemplates(McpConfig shown, Collection<String> approve, Collection<String> withdraw) {
        // Dot-prefixed, so it is not the TUI's <instance>.lock of an instance named mcp in the same directory
        try (var lock = HostLock.acquireOrDegrade(Environment.lockDir().resolve(".mcp.lock"), "saving " + FILE_NAME,
                waiting -> Warnings.warnNow(lines(waiting)), degraded -> Warnings.warn(lines(degraded)))) {
            var current = load();
            if (shown.fromFile && !current.fromFile) {
                var why = file() + " was removed after isx read it, and its limits with it; put it back to keep them";
                throw new Invalid(why, why);
            }
            var templates = new LinkedHashSet<>(current.templates());
            templates.removeAll(withdraw);
            templates.addAll(approve);
            current.setTemplates(List.copyOf(templates));
            current.write();
            return current;
        }
    }

    /** Owner-only, also when the file was not before. */
    private void write() {
        var file = file();
        try {
            // Owner-only from the first byte, and swapped in whole: a session reading it meanwhile
            // sees the old policy or the new one, never an empty or half-written file.
            HostFile.at(file).durable().followingLinks().ownerOnly().replace(Jjq.toYaml(this, SchemaModeline.MCP));
        } catch (IOException e) {
            // A HostFile.Failure already names the file and what fixes it
            throw new RuntimeException(e instanceof HostFile.Failure ? e.getMessage() : "Failed to save " + file + ": " + e.getMessage(), e);
        }
    }

    public List<String> templates() {
        return templates == null ? List.of() : List.copyOf(templates);
    }

    public int maxInstances() {
        return maxInstances == null ? DEFAULT_MAX_INSTANCES : Math.max(0, maxInstances);
    }

    public int maxConcurrentTasks() {
        return maxConcurrentTasks == null ? DEFAULT_MAX_CONCURRENT_TASKS : Math.max(0, maxConcurrentTasks);
    }

    public int orphanGraceHours() {
        return orphanGraceHours == null ? DEFAULT_ORPHAN_GRACE_HOURS : Math.max(0, orphanGraceHours);
    }

    /**
     * How long an orphan past its grace period, kept only because a delegated agent has not
     * finished, must show no activity before the sweep stops it (#1028).
     */
    public int dormantAfterHours() {
        return dormantAfterHours == null ? DEFAULT_DORMANT_AFTER_HOURS : Math.max(0, dormantAfterHours);
    }

    /** How long an instance the sweep stopped as dormant waits, stopped, before it is destroyed. */
    public int dormantGraceHours() {
        return dormantGraceHours == null ? DEFAULT_DORMANT_GRACE_HOURS : Math.max(0, dormantGraceHours);
    }

    public String summaryModel() {
        if (summaryModel == null) return DEFAULT_SUMMARY_MODEL;
        if (!isModelName(summaryModel)) {
            throw new IllegalArgumentException("summary-model '" + summaryModel + "' is not a model name");
        }
        return summaryModel;
    }

    /**
     * Whether {@code model} can be passed to {@code claude --model}: a model id or alias, never
     * anything a shell or an option parser would read as more.
     */
    public static boolean isModelName(String model) {
        return model != null && MODEL.matcher(model).matches();
    }

    public void setTemplates(List<String> templates) { this.templates = templates; }
    public void setMaxInstances(Integer maxInstances) { this.maxInstances = maxInstances; }
    public void setMaxConcurrentTasks(Integer n) { this.maxConcurrentTasks = n; }
    public void setOrphanGraceHours(Integer hours) { this.orphanGraceHours = hours; }
    public void setDormantAfterHours(Integer hours) { this.dormantAfterHours = hours; }
    public void setDormantGraceHours(Integer hours) { this.dormantGraceHours = hours; }
    public void setSummaryModel(String model) { this.summaryModel = model; }
}
