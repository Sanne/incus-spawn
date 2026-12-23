package dev.incusspawn.tool;

import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.literal;

import dev.incusspawn.config.ModelIds;
import dev.incusspawn.config.EnvEntry;
import dev.incusspawn.config.Jjq;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.proxy.ProofToken;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Output;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

public class ClaudeSetup implements ToolSetup {
    private static final Pattern SHA256_HEX = Pattern.compile("[a-fA-F0-9]{64}");
    private static final Pattern SAFE_VERSION = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._+-]{0,63}");

    private static final String DOWNLOAD_BASE_URL = "https://downloads.claude.ai/claude-code-releases";

    private final DownloadCache downloadCache;

    public ClaudeSetup() {
        this(null);
    }

    ClaudeSetup(DownloadCache downloadCache) {
        this.downloadCache = downloadCache;
    }

    private DownloadCache downloadCache() {
        return downloadCache != null ? downloadCache : new DownloadCache();
    }

    @Override
    public boolean codingAgent() { return true; }

    @Override
    public McpClient mcpClient() { return McpClients.CLAUDE; }

    @Override
    public String name() {
        return "claude";
    }

    @Override
    public String description() {
        return "Claude Code — AI coding assistant";
    }

    /** Its version, shown under Verifying beside the other tools' (#1935). */
    @Override
    public String verifyCommand(Map<String, String> resolvedParams) {
        return "claude --version";
    }

    @Override
    public String credentialProblem(SpawnConfig config, Map<String, String> resolvedParams,
                                    Map<String, String> selection) {
        return missingAccount(config, selection);
    }

    /**
     * {@code ""} when the Claude account {@code selection} resolves to is complete, else what is
     * missing. Complete, not merely present: a pre-accounts 'useVertex: true' with no region or
     * project still presents as an account, and fails every request.
     */
    static String missingAccount(SpawnConfig config, Map<String, String> selection) {
        var account = config.getClaude().accountNamed(selection.get(SpawnConfig.ClaudeConfig.NAMESPACE));
        return account != null && account.isComplete() ? "" : "Anthropic API key, OAuth token, or Vertex AI";
    }

    private static final ToolDef.ProxyDef PROXY = buildProxy();
    private static final List<ToolDef.ActionEntry> ACTIONS = buildActions();
    private static final Map<String, ToolDef.ParameterDef> PARAMETERS = buildParameters();

    /** Derived from {@link #PROXY}'s placeholders once per instance, so the two never drift. */
    private final List<ProofToken.Placeholder> placeholders = derivePlaceholders();

    /**
     * {@code ANTHROPIC_API_KEY} gets a proof only where Claude Code can take a key that changes
     * on every start: an image whose {@link #LOGIN_AUTH_PATH} approves each login's key, or one
     * with no {@code ~/.claude.json} to approve it in (pi without Claude Code). An image built
     * before that script approves only the static placeholder, and would ask about every new
     * key, defaulting to no: it keeps the placeholder until it is rebuilt.
     */
    private List<ProofToken.Placeholder> derivePlaceholders() {
        return ToolSetup.super.placeholders().stream()
                .map(p -> p.env().equals("ANTHROPIC_API_KEY")
                        ? p.onlyWhen("[ -e " + LOGIN_AUTH_PATH + " ] || ! [ -e \"$HOME/.claude.json\" ]")
                        : p)
                .toList();
    }

    @Override
    public List<ProofToken.Placeholder> placeholders() {
        return placeholders;
    }

    @Override
    public ToolDef.ProxyDef proxy() {
        return PROXY;
    }

    private static ToolDef.ProxyDef buildProxy() {
        var apiKey = new ToolDef.ConfigEntry();
        apiKey.setConfigPath("apiKey");
        apiKey.setDescription("Anthropic API key");
        apiKey.setSecret(true);

        var oauthToken = new ToolDef.ConfigEntry();
        oauthToken.setConfigPath("oauthToken");
        oauthToken.setDescription("Claude Pro/Max OAuth token");
        oauthToken.setSecret(true);

        var auth = new ToolDef.AuthDef();
        auth.setDomains(List.of("api.anthropic.com"));
        auth.setType("anthropic");

        var proxy = new ToolDef.ProxyDef();
        proxy.setConfigNamespace(SpawnConfig.ClaudeConfig.NAMESPACE);
        proxy.setConfiguration(Map.of("api-key", apiKey, "oauth-token", oauthToken));
        proxy.setAuth(List.of(auth));
        // One per auth mode: the build exports the one its account's mode reads. Vertex's is the
        // token a login script puts in ANTHROPIC_CUSTOM_HEADERS and the gcloud stub prints (#1108)
        proxy.setPlaceholders(List.of(
                new ToolDef.PlaceholderDef("ANTHROPIC_API_KEY", "sk-ant-"),
                new ToolDef.PlaceholderDef("CLAUDE_CODE_OAUTH_TOKEN", SpawnConfig.ClaudeConfig.OAUTH_TOKEN_PREFIX),
                new ToolDef.PlaceholderDef(VERTEX_TOKEN_ENV, "ya29.")));
        return proxy;
    }

    @Override
    public dev.incusspawn.config.AccountShape accountShape() {
        return SpawnConfig.ClaudeConfig.ACCOUNT_SHAPE;
    }

    @Override
    public String describeAccount(SpawnConfig config, String accountName) {
        var account = config.getClaude().allAccounts().get(accountName);
        return account == null ? "" : account.describe();
    }

    /**
     * The auth mode, not the account name: {@code envEntries} writes a different set of
     * variables for each mode, so vertex/oauth/api-key accounts are not interchangeable on a
     * container that has already been built -- but two accounts of the same mode are, since
     * nothing in the image distinguishes them.
     *
     * <p>No {@code rebakeForAccount}: the variables live in {@code /etc/profile.d}, which an
     * already-running agent has read, so rewriting them would describe a mode the live process
     * is not using. A cross-mode move means branching from a template built for it.
     */
    @Override
    public String bakedAccountIdentity(SpawnConfig config, String accountName) {
        var account = config.getClaude().accountNamed(accountName);
        if (account == null) return "";
        var type = account.effectiveType();
        return type == null ? "" : type.wireName();
    }

    @Override
    public List<ToolDef.ActionEntry> actions() {
        return ACTIONS;
    }

    private static List<ToolDef.ActionEntry> buildActions() {
        var a = new ToolDef.ActionEntry();
        a.setLabel("Claude Code");
        a.setType("shell");
        a.setCommand(actionCommand("claude --continue", "claude"));
        a.setAutoReturn(true);
        return List.of(a);
    }

    /**
     * The Claude Code action: {@code resume} continues the newest session from the directory it
     * ran in (from the home directory when its transcript names none), else {@code fresh} starts
     * one. {@code claude --continue} looks for a session of the current directory, so when that
     * directory is gone it would find none and exit, and the action would end in a shell instead
     * of Claude Code.
     */
    public static String actionCommand(String resume, String fresh) {
        return "d=$(find ~/.claude/projects -name '*.jsonl' -printf '%T@ %p\\n' 2>/dev/null | sort -rn | head -1 | cut -d' ' -f2-); r=; "
                + "if [ -n \"$d\" ]; then r=1; c=$(grep -m1 -o '\"cwd\":\"[^\"]*\"' \"$d\" | cut -d'\"' -f4); "
                + "[ -n \"$c\" ] && { [ -d \"$c\" ] && cd \"$c\" || r=; }; fi; "
                + "if [ -n \"$r\" ]; then " + resume + "; else " + fresh + "; fi";
    }

    @Override
    public Map<String, ToolDef.ParameterDef> parameters() {
        return PARAMETERS;
    }

    private static Map<String, ToolDef.ParameterDef> buildParameters() {
        var params = new java.util.LinkedHashMap<String, ToolDef.ParameterDef>();

        var model = new ToolDef.ParameterDef();
        model.setType("string");
        model.setDescription("Claude model ID or alias (e.g. opus, sonnet, haiku, fable, or "
                + ModelIds.get("example-claude-opus") + ", " + ModelIds.get("example-claude-sonnet")
                + ", " + ModelIds.get("example-claude-haiku") + ")");
        model.setPattern("^((opus|sonnet|fable)(\\[1m\\])?|haiku|best|opusplan|claude-[a-z0-9][-a-z0-9.]*(@[0-9]+)?(\\[1m\\])?)$");
        model.setOptional(true);
        model.setReconfigurable(true);
        params.put("model", model);

        var effort = new ToolDef.ParameterDef();
        effort.setType("string");
        effort.setDescription("Reasoning effort for the model (low, medium, high, xhigh); needs model. max is session-only, so it is not accepted");
        effort.setPattern("^(low|medium|high|xhigh)$");
        effort.setOptional(true);
        effort.setReconfigurable(true);
        params.put("effort", effort);

        var advisorModel = new ToolDef.ParameterDef();
        advisorModel.setType("string");
        advisorModel.setDescription("Advisor model Claude Code consults (e.g. opus, or a Claude model ID such as " + ModelIds.get("example-claude-opus") + ")");
        advisorModel.setPattern("^(opus|sonnet|haiku|fable|claude-[a-z0-9][-a-z0-9.]*(@[0-9]+)?)$");
        advisorModel.setOptional(true);
        advisorModel.setReconfigurable(true);
        params.put("advisor-model", advisorModel);

        var attributionCommit = new ToolDef.ParameterDef();
        attributionCommit.setType("string");
        attributionCommit.setDescription("Git commit attribution trailer (e.g. 'Assisted-By: Claude Code <noreply@anthropic.com>')");
        attributionCommit.setOptional(true);
        attributionCommit.setReconfigurable(true);
        params.put("attribution-commit", attributionCommit);

        var attributionPr = new ToolDef.ParameterDef();
        attributionPr.setType("string");
        attributionPr.setDescription("Pull request attribution text (empty string to omit)");
        attributionPr.setOptional(true);
        attributionPr.setReconfigurable(true);
        params.put("attribution-pr", attributionPr);

        var theme = new ToolDef.ParameterDef();
        theme.setType("string");
        theme.setDescription("Color theme (dark, light, dark-daltonized, light-daltonized)");
        theme.setPattern("^(dark|light|dark-daltonized|light-daltonized)$");
        theme.setOptional(true);
        theme.setReconfigurable(true);
        params.put("theme", theme);

        var editorMode = new ToolDef.ParameterDef();
        editorMode.setType("string");
        editorMode.setDescription("Input editor mode (normal, vim)");
        editorMode.setPattern("^(normal|vim)$");
        editorMode.setOptional(true);
        editorMode.setReconfigurable(true);
        params.put("editor-mode", editorMode);

        var outputStyle = new ToolDef.ParameterDef();
        outputStyle.setType("string");
        outputStyle.setDescription("Response style (Default, Proactive, Explanatory, Learning)");
        outputStyle.setOptional(true);
        outputStyle.setReconfigurable(true);
        params.put("output-style", outputStyle);

        return java.util.Collections.unmodifiableMap(params);
    }

    @Override
    public List<EnvEntry> envEntries(Map<String, String> resolvedParams) {
        return envEntries(resolvedParams, Map.of());
    }

    /**
     * The auth mode baked into the container comes from the account the <em>template</em>
     * selected, not from the global default -- otherwise a template pinned to a Vertex
     * account would build a container configured for an API key.
     */
    @Override
    public List<EnvEntry> envEntries(Map<String, String> resolvedParams,
                                     Map<String, String> accountSelection) {
        var account = selectedAccount(accountSelection);
        var type = account == null ? null : account.effectiveType();
        var entries = new ArrayList<EnvEntry>();
        entries.add(EnvEntry.prepend("PATH", "$HOME/.local/bin", ":").expandingAtLogin());
        if (type == SpawnConfig.ClaudeAccountType.VERTEX) {
            entries.add(EnvEntry.set("CLAUDE_CODE_USE_VERTEX", "1"));
            entries.add(EnvEntry.set("CLAUDE_CODE_SKIP_VERTEX_AUTH", "1"));
            entries.add(EnvEntry.set("CLOUD_ML_REGION", account.getCloudMlRegion()));
            entries.add(EnvEntry.set("ANTHROPIC_VERTEX_PROJECT_ID", account.getVertexProjectId()));
            entries.add(EnvEntry.set("ANTHROPIC_VERTEX_BASE_URL", "https://api.anthropic.com/v1"));
            entries.add(EnvEntry.set(VERTEX_TOKEN_ENV, VERTEX_PLACEHOLDER_TOKEN));
        } else if (type == SpawnConfig.ClaudeAccountType.OAUTH) {
            entries.add(EnvEntry.set("CLAUDE_CODE_OAUTH_TOKEN", SpawnConfig.ClaudeConfig.PLACEHOLDER_OAUTH_TOKEN));
        } else {
            entries.add(EnvEntry.set("ANTHROPIC_API_KEY", "sk-ant-placeholder"));
        }
        return entries;
    }

    @Override
    public void install(Container c, Map<String, String> resolvedParams) {
        install(c, resolvedParams, Map.of());
    }

    @Override
    public void install(Container c, Map<String, String> resolvedParams, Map<String, String> accountSelection) {
        install(c, resolvedParams, accountSelection, ToolSetup.outsideBuild(c));
    }

    @Override
    public void install(Container c, Map<String, String> resolvedParams, Map<String, String> accountSelection,
                        Output.Group tools) {
        installBinary(c);
        linkSkillsDir(c);
        var type = selectedAccountType(accountSelection);
        syncGcloudStub(c, type == SpawnConfig.ClaudeAccountType.VERTEX);
        configureSettings(c, type, resolvedParams, tools);
    }

    @Override
    public void refreshInherited(Container c) {
        refreshInherited(c, Map.of());
    }

    /**
     * A child that only inherits Claude keeps the stub its own account selection calls for, as
     * {@link #envEntries(Map, Map)} bakes that selection's variables: a child of a Vertex-pinned
     * parent would otherwise lose the stub whenever the host default is not Vertex.
     */
    @Override
    public void refreshInherited(Container c, Map<String, String> accountSelection) {
        syncGcloudStub(c, selectedAccountType(accountSelection) == SpawnConfig.ClaudeAccountType.VERTEX);
        c.writeFile(LOGIN_AUTH_PATH, LOGIN_AUTH_SCRIPT);
    }

    /**
     * Points {@code ~/.claude/skills} at the skills directory every agent shares, in one exec.
     * It creates {@code ~/.agents/skills} and owns {@code ~/.agents} to the agent; when
     * {@code chown -R} fails because a host resource sits below it, it is owned again around the
     * mounts ({@link Container#chownOutsideMounts}), as {@link Container#chown} does. Only when
     * that fails too and {@code ~/.agents} is itself a mount point, a read-only host resource, is
     * it left as the host made it; a writable one (an {@code overlay}) is created in and owned.
     */
    static String linkSkillsScript() {
        return "mkdir -p /home/agentuser/.claude"
                + " && { { mkdir -p /home/agentuser/.agents/skills"
                + " && { chown -R agentuser:agentuser /home/agentuser/.agents 2>/dev/null || { "
                + Container.chownOutsideMounts("/home/agentuser/.agents", "agentuser:agentuser") + "; }; }; }"
                + " || mountpoint -q /home/agentuser/.agents; }"
                // Replace a pre-existing .claude/skills directory (from builds before the shared path)
                + " && if [ -d /home/agentuser/.claude/skills ] && [ ! -L /home/agentuser/.claude/skills ]; then"
                + " rm -rf /home/agentuser/.claude/skills; fi"
                + " && ln -sfn /home/agentuser/.agents/skills /home/agentuser/.claude/skills";
    }

    private static void linkSkillsDir(Container c) {
        c.sh(linkSkillsScript()).assertSuccess("Failed to link Claude skills directory");
    }

    @Override
    public void reconfigure(Container c, Map<String, String> resolvedParams) {
        reconfigure(c, resolvedParams, Map.of());
    }

    @Override
    public void reconfigure(Container c, Map<String, String> resolvedParams, Map<String, String> accountSelection) {
        reconfigure(c, resolvedParams, accountSelection, ToolSetup.outsideBuild(c));
    }

    @Override
    public void reconfigure(Container c, Map<String, String> resolvedParams, Map<String, String> accountSelection,
                            Output.Group tools) {
        var type = selectedAccountType(accountSelection);
        syncGcloudStub(c, type == SpawnConfig.ClaudeAccountType.VERTEX);
        configureSettings(c, type, resolvedParams, tools);
    }

    /** The Claude account a build selected, or the default when it selected none; null when there is none. */
    private static SpawnConfig.ClaudeAccount selectedAccount(Map<String, String> accountSelection) {
        return SpawnConfig.load().getClaude()
                .accountNamed(accountSelection.get(SpawnConfig.ClaudeConfig.NAMESPACE));
    }

    private static SpawnConfig.ClaudeAccountType selectedAccountType(Map<String, String> accountSelection) {
        var account = selectedAccount(accountSelection);
        return account == null ? null : account.effectiveType();
    }

    void installBinary(Container c) {
        try {
            var cache = downloadCache();
            var version = validateVersion(Files.readString(
                    cache.download(DOWNLOAD_BASE_URL + "/latest", null)).strip());

            var platform = detectPlatform(c.getArchitecture());
            var manifestJson = Files.readString(
                    cache.download(DOWNLOAD_BASE_URL + "/" + version + "/manifest.json", null));
            var sha256 = extractChecksum(manifestJson, platform);

            var binaryUrl = DOWNLOAD_BASE_URL + "/" + version + "/" + platform + "/claude";
            var cached = cache.download(binaryUrl, sha256);

            var versionBin = "/home/agentuser/.local/share/claude/versions/" + version;
            c.sh("mkdir -p /home/agentuser/.local/bin /home/agentuser/.local/share/claude/versions"
                    + " /home/agentuser/.local/state/claude/locks"
                    + " /home/agentuser/.cache/claude/staging");
            if (c.machineType() == MachineType.VM) {
                YamlToolSetup.copyFileViaMount("claude", cached, versionBin, Path.of(versionBin).getParent(), c);
            } else {
                c.filePush(cached.toString(), versionBin);
            }
            c.exec("chmod", "+x", versionBin);
            c.sh("ln -sf -- " + Container.shellQuote(versionBin) + " /home/agentuser/.local/bin/claude");
            c.chown("/home/agentuser/.local", "agentuser:agentuser");
            c.chown("/home/agentuser/.cache", "agentuser:agentuser");
        } catch (IOException e) {
            throw new RuntimeException("Failed to install Claude Code: " + e.getMessage(), e);
        }
    }

    static String validateVersion(String version) {
        if (version == null || !SAFE_VERSION.matcher(version).matches() || version.contains("..")) {
            throw new IllegalStateException("Unexpected Claude Code version from release feed: " + version);
        }
        return version;
    }

    static final String GCLOUD_STUB_PATH = "/usr/local/bin/gcloud";

    /**
     * Carries the token a Vertex instance presents to the proxy. Claude Code cannot read it
     * itself: under {@code CLAUDE_CODE_SKIP_VERTEX_AUTH} it sends no Authorization header of
     * its own, only what {@code ANTHROPIC_CUSTOM_HEADERS} holds, which {@link #LOGIN_AUTH_SCRIPT}
     * fills from this at login.
     */
    static final String VERTEX_TOKEN_ENV = "ISX_VERTEX_ACCESS_TOKEN";
    /** In every stub isx wrote, before #1108 too: how {@link #syncGcloudStub} tells its own. */
    private static final String STUB_MARKER = "placeholder-for-proxy";
    /** What {@link #VERTEX_TOKEN_ENV} holds until a start exports the instance's own. */
    static final String VERTEX_PLACEHOLDER_TOKEN = "ya29." + STUB_MARKER;
    /**
     * Succeeds when {@code stub} is one isx wrote, before #1108 too. Tested at the stub's own path,
     * not on PATH, so another gcloud resolving first cannot hide a stale stub.
     */
    static String isxStubCheck(String stub) {
        return "grep -q '" + STUB_MARKER + "' " + stub + " 2>/dev/null";
    }

    /**
     * Succeeds when no stub needs writing at {@code stub}: it already reads {@link #VERTEX_TOKEN_ENV},
     * or it is not isx's and some gcloud is installed. A pre-#1108 stub, which prints a fixed token,
     * fails it, so a reconfigure or a child build replaces it.
     */
    static String keepGcloudCheck(String stub) {
        return "if " + isxStubCheck(stub) + "; then grep -q '" + VERTEX_TOKEN_ENV + "' " + stub
                + "; else command -v gcloud >/dev/null; fi";
    }

    /**
     * Prints the token of the environment it is called from, never one fixed at build time: the
     * one a start exports changes on every start (#1108). The fallback carries the stub marker.
     */
    static final String GCLOUD_STUB_SCRIPT = """
            #!/bin/sh
            case "$*" in
              *auth*print-access-token*) printf '%%s\\n' "${%s:-%s}" ;;
              *) echo "gcloud stub: unsupported command: $*" >&2; exit 1 ;;
            esac
            """.formatted(VERTEX_TOKEN_ENV, VERTEX_PLACEHOLDER_TOKEN);

    /**
     * Ensure the gcloud stub state matches the current Vertex config.
     * In Vertex mode: install a stub that satisfies credential-refresh attempts
     * inside the container with the instance's own token, which the MITM proxy
     * replaces with a real one.  Replaces an older stub of isx's own, never a real gcloud.
     * Outside Vertex mode: remove a leftover stub (from a parent built with Vertex)
     * so it doesn't shadow a real gcloud installed later.
     */
    public void syncGcloudStub(Container c, boolean useVertex) {
        if (useVertex) {
            if (c.sh(keepGcloudCheck(GCLOUD_STUB_PATH)).success()) {
                return;
            }
            c.writeFile(GCLOUD_STUB_PATH, GCLOUD_STUB_SCRIPT);
            c.exec("chmod", "+x", GCLOUD_STUB_PATH).assertSuccess("Failed to mark gcloud stub executable");
        } else {
            c.sh(isxStubCheck(GCLOUD_STUB_PATH) + " && rm -f " + GCLOUD_STUB_PATH);
        }
    }

    static String detectPlatform(String containerArch) {
        return switch (containerArch) {
            case "amd64", "x86_64" -> "linux-x64";
            case "aarch64", "arm64" -> "linux-arm64";
            default -> throw new RuntimeException("Unsupported architecture: " + containerArch);
        };
    }

    static String extractChecksum(String manifestJson, String platform) throws IOException {
        var root = Jjq.parseForeign(manifestJson, "the Claude Code release manifest");
        var checksum = root.getField("platforms").getField(platform).pathText("checksum", null);
        if (checksum == null) {
            throw new IOException("Platform " + platform + " not found in manifest");
        }
        if (!SHA256_HEX.matcher(checksum).matches()) {
            throw new IOException("Invalid checksum for platform " + platform + ": " + checksum);
        }
        return checksum;
    }

    static final String MANAGED_SETTINGS_PATH = "/etc/claude-code/managed-settings.json";
    /**
     * Claude Code's managed-policy memory layer. Written once per build by
     * {@code GuestProvisioning.writeAgentContext} (it needs the fully resolved image, which a
     * per-tool install step cannot see), but the path belongs here beside the rest of
     * {@code /etc/claude-code}.
     */
    public static final String MANAGED_MEMORY_PATH = "/etc/claude-code/CLAUDE.md";

    @Override
    public String environmentContextPath() { return MANAGED_MEMORY_PATH; }
    static final String USER_SETTINGS_PATH = "/home/agentuser/.claude/settings.json";
    public static final String CLAUDE_JSON_PATH = "/home/agentuser/.claude.json";
    private static final String API_KEY_RESPONSES = "customApiKeyResponses";
    /** The last line {@link #LOGIN_AUTH_SCRIPT} writes when it approves a start's key. */
    private static final Pattern LOGIN_APPROVAL = Pattern.compile("(?m)^,\"customApiKeyResponses\":\\{.*}}\\s*\\z");
    private static final String STATUSLINE_PATH = "/etc/claude-code/statusline.sh";

    void configureSettings(Container c, SpawnConfig.ClaudeConfig claudeConfig) {
        configureSettings(c, claudeConfig, Map.of());
    }

    void configureSettings(Container c, SpawnConfig.ClaudeConfig claudeConfig, Map<String, String> params) {
        var type = claudeConfig.isUseVertex() ? SpawnConfig.ClaudeAccountType.VERTEX
                : claudeConfig.isOauthMode() ? SpawnConfig.ClaudeAccountType.OAUTH
                : SpawnConfig.ClaudeAccountType.API_KEY;
        configureSettings(c, type, params, ToolSetup.outsideBuild(c));
    }

    private void configureSettings(Container c, SpawnConfig.ClaudeAccountType accountType, Map<String, String> params,
                                   Output.Group tools) {
        tools.stepProgress(literal("configuring"));
        // Claude Code's telemetry stays on, deliberately (ClaudeSetupTest pins it).
        // DO_NOT_TRACK, DISABLE_TELEMETRY and CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC each
        // also switch off the advisor and other server-flagged features (Claude Code 2.1.322),
        // and managed settings cannot be overridden from user settings.
        // None of the flags below is a telemetry flag.
        var managedSettingsJson = """
                {
                  "permissions": {
                    "defaultMode": "bypassPermissions",
                    "allow": [
                      "Bash(*)",
                      "Read(**)",
                      "Edit(**)",
                      "WebFetch",
                      "WebSearch",
                      "Agent(*)"
                    ]
                  },
                  "env": {
                    "DISABLE_AUTOUPDATER": "1",
                    "DISABLE_ERROR_REPORTING": "1",
                    "CLAUDE_CODE_DISABLE_TERMINAL_TITLE": "1",
                    "CLAUDE_CODE_DISABLE_FEEDBACK_SURVEY": "1",
                    "CLAUDE_CODE_SKIP_AUTO_UPDATE": "1",
                    "CLAUDE_CODE_SANDBOXED": "true"
                  },
                  "skipDangerousModePermissionPrompt": true,
                  "sandbox": {
                    "enabled": false
                  },
                  "statusLine": {
                    "type": "command",
                    "command": "%s"
                  }
                }
                """.formatted(STATUSLINE_PATH);
        c.sh("mkdir -p /etc/claude-code").assertSuccess("Failed to create /etc/claude-code");
        c.writeFile(MANAGED_SETTINGS_PATH, managedSettingsJson);
        c.writeFile(STATUSLINE_PATH, STATUSLINE_SH);
        c.exec("chmod", "+x", STATUSLINE_PATH).assertSuccess("Failed to mark Claude statusline executable");
        c.writeFile(LOGIN_AUTH_PATH, LOGIN_AUTH_SCRIPT);

        var settingsJson = buildUserSettings(params);
        var claudeJsonBuilder = new StringBuilder();
        claudeJsonBuilder.append("""
                {
                  "hasCompletedOnboarding": true,
                  "hasAcceptedTerms": true,
                  "hasSeenTasksHint": true,
                  "numStartups": 1,
                  "autoUpdates": false,
                  "installMethod": "native",
                  "officialMarketplaceAutoInstallAttempted": true,
                  "officialMarketplaceAutoInstalled": true,
                """);
        if (accountType != SpawnConfig.ClaudeAccountType.VERTEX
                && accountType != SpawnConfig.ClaudeAccountType.OAUTH) {
            claudeJsonBuilder.append("""
                  "customApiKeyResponses": {
                    "approved": ["sk-ant-placeholder"],
                    "rejected": []
                  },
                """);
        }
        claudeJsonBuilder.append("""
                  "projects": {
                    "/home/agentuser": {
                      "allowedTools": [],
                      "hasTrustDialogAccepted": true
                    }
                  }
                }
                """);
        var claudeJson = mergeClaudeJson(c.sh("[ ! -e " + CLAUDE_JSON_PATH + " ] || cat " + CLAUDE_JSON_PATH),
                claudeJsonBuilder.toString());
        c.sh("mkdir -p /home/agentuser/.claude").assertSuccess("Failed to create /home/agentuser/.claude");
        c.writeFile(USER_SETTINGS_PATH, settingsJson);
        c.writeFile(CLAUDE_JSON_PATH, claudeJson);
        c.chown("/home/agentuser/.claude", "agentuser:agentuser");
        c.chown(CLAUDE_JSON_PATH, "agentuser:agentuser");
    }

    /**
     * isx's keys of {@code ~/.claude.json} laid over the file a parent image left (#1638).
     * A child template that reconfigures Claude must keep what its ancestors' tools put there,
     * such as the {@code mcpServers} that {@code claude mcp add --scope user} writes. An
     * approval of the placeholder API key is isx's own, so it goes when isx no longer writes it.
     * A missing file gets isx's keys alone, as does an unreadable one, with a warning.
     *
     * @param existing the file's content, empty when there is none
     */
    static String mergeClaudeJson(IncusClient.ExecResult existing, String isxJson) {
        if (existing.success() && existing.stdout().isBlank()) return isxJson;
        String why;
        if (!existing.success()) {
            why = "Could not read " + CLAUDE_JSON_PATH;
        } else {
            try {
                if (parseClaudeJson(existing.stdout().forParsing()) instanceof JqObject previous) {
                    var isx = (JqObject) JqValues.parseStrict(isxJson);
                    return JqValues.toPrettyJsonString(previous.without(API_KEY_RESPONSES).deepMerge(isx)) + "\n";
                }
                why = CLAUDE_JSON_PATH + " is not a JSON object";
            } catch (IllegalArgumentException e) {
                why = Jjq.brief(e);
                // A parser that says nothing still leaves the file unread: the warning must show
                if (why.isBlank()) why = CLAUDE_JSON_PATH + " is not valid JSON";
            }
        }
        BuildOutput.warn(line(why), literal("The file is written anew, so it drops what the templates this one is built on put there."));
        return isxJson;
    }

    /**
     * {@code ~/.claude.json} read strictly, less the approval a login appended. The login script
     * approves a start's key by repeating the field on the last line, which JSON.parse takes and
     * a strict parser refuses. Its readers run only at build, where the line can only approve the
     * build's own temporary proof, so dropping it is safe; a branch's first login approves its own.
     * ClaudeCallTimeTokenTest runs the script, so this cannot drift from what it writes.
     * Claude Code writes the file, so it is read as {@link Jjq#parseForeign}: a lone surrogate
     * escape reads as U+FFFD, and a merge that could not read the file would drop what earlier
     * layers put there.
     *
     * @throws IllegalArgumentException when the rest is not JSON, saying where
     */
    public static JqValue parseClaudeJson(String json) {
        return Jjq.parseForeign(LOGIN_APPROVAL.matcher(json).replaceFirst("}"), CLAUDE_JSON_PATH);
    }

    /** The key of {@code ~/.claude.json} that holds the device ID Claude Code made on its first run. */
    private static final String DEVICE_ID = "userID";
    /** The only form of {@link #DEVICE_ID} Claude Code uses; it replaces any other with a new ID. */
    private static final Pattern DEVICE_ID_FORM = Pattern.compile("[0-9a-f]{64}");
    /** The IDs Claude Code has shown its notice of a lower autocompact default to (#3052). */
    private static final String AUTOCOMPACT_NOTICE_ASKED = "lowerAutoWindowAskedOf";

    /**
     * {@code ~/.claude.json} with the device ID in {@code userID} added to
     * {@code lowerAutoWindowAskedOf}, so Claude Code does not ask about its lower autocompact
     * default (#3052); {@code null} when there is no such ID or it is listed already.
     * Why: design/templates.md, "Build Flow".
     *
     * @throws IllegalArgumentException when the file is not JSON, as {@link #parseClaudeJson}
     */
    public static String withAutocompactNoticeShown(String json) {
        if (!(parseClaudeJson(json) instanceof JqObject root)) return null;
        var device = root.getField(DEVICE_ID);
        if (!device.isString() || !DEVICE_ID_FORM.matcher(device.asText()).matches()) return null;
        var asked = root.getField(AUTOCOMPACT_NOTICE_ASKED);
        var entries = JqArray.arrayBuilder();
        if (asked.isArray()) {
            for (var id : asked.asList()) {
                if (id.isString() && id.asText().equals(device.asText())) return null;
                entries.add(id);
            }
        } else if (!asked.isNull()) {
            return null;
        }
        entries.add(device.asText());
        var updated = JqObject.builder(root.keys().size() + 1);
        root.forEach(updated::put);
        updated.put(AUTOCOMPACT_NOTICE_ASKED, entries.build());
        return JqValues.toPrettyJsonString(updated.build()) + "\n";
    }

    /**
     * Sorts after every other {@code isx-*.sh} in {@code /etc/profile.d}, so it sees the tokens
     * a start exports (#1106) rather than the build-time placeholders.
     */
    public static final String LOGIN_AUTH_PATH = "/etc/profile.d/isx-zz-claude-auth.sh";

    /**
     * Adapts the instance's Claude tokens, as exported at login, to what Claude Code reads (#1108).
     * They change on every start, so nothing fixed at build time can hold them:
     * <ul>
     *   <li>Vertex: Claude Code under {@code CLAUDE_CODE_SKIP_VERTEX_AUTH} sends only the
     *       headers in {@code ANTHROPIC_CUSTOM_HEADERS}, so the token goes there, on a line of
     *       its own after any headers a template or an earlier profile script set. It replaces
     *       any Authorization line already there, which can only be a stale token, so it is sent
     *       once however often the script is sourced. Builtins only: no fork per login.</li>
     *   <li>API key: an interactive Claude Code asks before using an {@code ANTHROPIC_API_KEY}
     *       whose last 20 characters are not in {@code customApiKeyResponses.approved} of
     *       {@code ~/.claude.json}, defaulting to no. The key of this start is approved by
     *       appending the field after the last one, or replacing the one an earlier start
     *       appended if Claude Code has not rewritten the file since: {@code JSON.parse} keeps
     *       the last of a repeated key, and Claude Code rewrites the file with one. Only a file shaped as
     *       Claude Code writes it is touched, and only when the key is not in it yet, so the
     *       steady state is a grep; anything unexpected leaves the prompt, never a broken file.
     *       Approvals of earlier starts' keys are dropped with it.</li>
     * </ul>
     * Sourced by every login shell, so POSIX sh, silent, and leaves no variables behind.
     */
    static final String LOGIN_AUTH_SCRIPT = """
            # Written by isx: Claude Code's tokens change on every start (#1108)
            if [ "${CLAUDE_CODE_USE_VERTEX:-}" = 1 ] && [ -n "${%1$s:-}" ]; then
              isx_nl='
            '
              isx_rest=${ANTHROPIC_CUSTOM_HEADERS:-} isx_kept=
              while [ -n "$isx_rest" ]; do
                isx_line=${isx_rest%%%%"$isx_nl"*}
                case $isx_rest in *"$isx_nl"*) isx_rest=${isx_rest#*"$isx_nl"} ;; *) isx_rest= ;; esac
                case $isx_line in
                  ''|[Aa][Uu][Tt][Hh][Oo][Rr][Ii][Zz][Aa][Tt][Ii][Oo][Nn]:*) ;;
                  *) isx_kept=${isx_kept:+$isx_kept$isx_nl}$isx_line ;;
                esac
              done
              export ANTHROPIC_CUSTOM_HEADERS="${isx_kept:+$isx_kept$isx_nl}Authorization: Bearer $%1$s"
              unset isx_nl isx_rest isx_kept isx_line
            fi
            if [ -n "${ANTHROPIC_API_KEY:-}" ] && [ -f "$HOME/.claude.json" ] && [ -w "$HOME/.claude.json" ]; then
              isx_tail=${ANTHROPIC_API_KEY#"${ANTHROPIC_API_KEY%%????????????????????}"}
              [ -n "$isx_tail" ] || isx_tail=$ANTHROPIC_API_KEY
              case $isx_tail in
                ''|*[!A-Za-z0-9_-]*) ;;
                *)
                  if ! grep -qF "\\"$isx_tail\\"" "$HOME/.claude.json" 2>/dev/null \
                      && [ "$(head -n 1 "$HOME/.claude.json")" = "{" ] \
                      && case $(tail -n 1 "$HOME/.claude.json") in '}'|',"customApiKeyResponses":{'*'}}') true ;; *) false ;; esac; then
                    cp -p "$HOME/.claude.json" "$HOME/.claude.json.isx-$$" 2>/dev/null \
                      && sed '$ s/^.*}$/,"customApiKeyResponses":{"approved":["'"$isx_tail"'"],"rejected":[]}}/' \
                          "$HOME/.claude.json" > "$HOME/.claude.json.isx-$$" 2>/dev/null \
                      && mv -f "$HOME/.claude.json.isx-$$" "$HOME/.claude.json" 2>/dev/null
                    rm -f "$HOME/.claude.json.isx-$$"
                  fi
                  ;;
              esac
              unset isx_tail
            fi
            """.formatted(VERTEX_TOKEN_ENV);

    /** The unconstrained banner, Claude Code's status line and Antigravity CLI's beneath its own. */
    static final String STATUSLINE_SH = """
            #!/bin/bash
            printf '\\033[1;32mRunning unconstrained in isx %s \\033[22m[%s]\\033[0m' "${ISX_VERSION:-dev}" "${ISX_CONTAINER:-container}"
            """;

    static String buildUserSettings(Map<String, String> params) {
        var root = JqObject.builder(7)
                .put("disableDeepLinkRegistration", "disable");

        putIfPresent(root, params, "model", "model");
        putIfPresent(root, params, "advisor-model", "advisorModel");
        var effort = params.get("effort");
        if (effort != null) {
            // The per-model form is what /effort writes; the top-level effortLevel is ignored by
            // Opus 5.5 and later models. Claude Code resolves an alias key here to the model that
            // alias selects on the active provider, while a canonical entry /effort saves later
            // still wins over it.
            var model = params.get("model");
            if (model == null) {
                throw new IllegalStateException("The claude tool's effort parameter needs a model, "
                        + "because Claude Code keeps it per model: set model too");
            }
            root.put("modelSettings", JqObject.builder(1)
                    .put(model, JqObject.builder(1).put("effortLevel", effort).build())
                    .build());
        }
        putIfPresent(root, params, "theme", "theme");
        putIfPresent(root, params, "editor-mode", "editorMode");
        putIfPresent(root, params, "output-style", "outputStyle");

        var commitTrailer = params.get("attribution-commit");
        var prAttribution = params.get("attribution-pr");
        if (commitTrailer != null || prAttribution != null) {
            var attribution = JqObject.builder(2);
            if (commitTrailer != null) attribution.put("commit", commitTrailer);
            if (prAttribution != null) attribution.put("pr", prAttribution);
            root.put("attribution", attribution.build());
        }

        // Pretty style differs from Jackson's ("k": v vs "k" : v); this file is
        // machine-read inside the container, so only the parsed shape matters.
        return io.hyperfoil.tools.jjq.value.JqValues.toPrettyJsonString(root.build()) + "\n";
    }

    private static void putIfPresent(JqObject.Builder builder,
                                     Map<String, String> params, String paramKey, String jsonKey) {
        var value = params.get(paramKey);
        if (value != null) {
            builder.put(jsonKey, value);
        }
    }

}
