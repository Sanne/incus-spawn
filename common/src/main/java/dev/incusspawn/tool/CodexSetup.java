package dev.incusspawn.tool;

import dev.incusspawn.config.AccountResolver;
import dev.incusspawn.config.AccountShape;
import dev.incusspawn.config.ModelIds;
import dev.incusspawn.config.AgentContextGenerator;
import dev.incusspawn.config.BuildSource;
import dev.incusspawn.config.EnvEntry;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.proxy.ChatGptAccounts;
import dev.incusspawn.proxy.ChatGptPlaceholders;
import dev.incusspawn.proxy.ChatGptSessionStore;
import dev.incusspawn.proxy.ChatGptStart;
import dev.incusspawn.proxy.InstanceSecret;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class CodexSetup implements ToolSetup {

    static final NpmGlobalInstall.PlatformSplitCli NPM_CLI = new NpmGlobalInstall.PlatformSplitCli(
            "Codex CLI", "@openai/codex", "codex", "@openai/codex-");

    @Override
    public boolean codingAgent() { return true; }

    @Override
    public McpClient mcpClient() { return McpClients.CODEX; }

    @Override
    public String name() {
        return "codex";
    }

    @Override
    public String description() {
        return "Codex CLI — OpenAI coding assistant";
    }

    /**
     * An {@code openai} account's {@code type} says how it authenticates -- a ChatGPT session
     * (#1332) or an API key -- which belongs to the identity like Claude's auth type does:
     * unread-key warnings and the account menus must accept it beside the key itself. A
     * {@code type: chatgpt} account's credential is the session the host keeps, never a key here.
     */
    static final AccountShape ACCOUNT_SHAPE = AccountShape.keyOrSignIn(ChatGptAccounts.TYPE);

    @Override
    public AccountShape accountShape() { return ACCOUNT_SHAPE; }

    /** A ChatGPT sign-in (with its email when signed in), or an OpenAI API key. */
    @Override
    public String describeAccount(SpawnConfig config, String accountName) {
        if (!ChatGptAccounts.isChatGpt(config.tree().path(ChatGptAccounts.NAMESPACE)
                .path(AccountResolver.ACCOUNTS_KEY).path(accountName))) {
            return "OpenAI API key";
        }
        return describeChatGptAccount(new ChatGptSessionStore(), accountName);
    }

    public static String describeChatGptAccount(ChatGptSessionStore store, String accountName) {
        ChatGptSessionStore.Tokens tokens;
        try {
            var session = store.read(accountName);
            tokens = session == null ? null : session.tokens();
        } catch (RuntimeException e) {
            return "ChatGPT sign-in, session file unreadable";
        }
        if (tokens == null) return "ChatGPT sign-in, not signed in yet: run isx account add openai";
        var email = ChatGptPlaceholders.email(tokens.idToken());
        return email.isEmpty() ? "ChatGPT sign-in, signed in" : "ChatGPT sign-in, signed in as " + email;
    }

    /**
     * An API key request from an instance on a ChatGPT account: Pi, opencode and tools reading
     * {@code OPENAI_API_KEY} need an API key account, while Codex uses ChatGPT through its own route.
     * The switch moves the instance's Codex onto the key as well, so it says so. Codex itself sends
     * one only before the instance's start delivered its ChatGPT session, which a restart fixes.
     */
    @Override
    public String signInRefusal(String instance, String account) {
        return "isx did not send this request to OpenAI: instance '" + instance + "' uses the openai account '" + account
                + "', a ChatGPT account, which does not hold an API key for it."
                + " If Codex sent it, its ChatGPT session has not reached the instance yet:"
                + " restart the instance with 'isx stop " + instance + "' and 'isx shell " + instance + "'."
                + " Other tools that call api.openai.com need an API key account: 'isx account set " + instance
                + " openai=<an API key account>'. That also moves this instance's Codex off ChatGPT and onto the key,"
                + " which OpenAI bills.";
    }

    /**
     * A move to, from or between ChatGPT accounts: only a start delivers or removes the session
     * ({@link ChatGptStart}). One API key account for another is the proxy's to swap, so it is not
     * mentioned, nor is a move back to the session the running instance still holds.
     */
    @Override
    public String takesEffectAtStart(SpawnConfig config, JqValue instanceConfig, String instance, String account,
                                     boolean stopped) {
        if (account.isEmpty()) return null;
        var delivered = instanceConfig.pathText(Metadata.CHATGPT_SESSION, "");
        var chatGpt = ChatGptAccounts.isChatGpt(config.tree().path(ChatGptAccounts.NAMESPACE)
                .path(AccountResolver.ACCOUNTS_KEY).path(account));
        if (!chatGpt && delivered.isEmpty()) return null;
        if (!stopped && chatGpt && ChatGptStart.isDelivered(delivered, account, new ChatGptSessionStore())) return null;
        // Older instances can lack a build record. Keep the Codex advice for those.
        var build = BuildSource.fromJson(instanceConfig.pathText(Metadata.BUILD_SOURCE, ""));
        boolean codex = build == null || build.listedTools().contains(name());
        var pi = build == null ? null : build.getToolInstances().get("pi");
        boolean piOpenAi = pi != null && PiSetup.usesOpenAi(pi.getParameterValues());
        if (!codex && !piOpenAi) return null;
        String agent = piOpenAi ? (codex ? "Codex and Pi" : "Pi") : "Codex";

        // A start delivers nothing for an account with no session, so it alone would not help.
        // The command comes first: the TUI cuts a stopped instance's note at the terminal's width
        if (chatGpt && !ChatGptStart.isSignedIn(account, new ChatGptSessionStore())) {
            return "Run 'isx account add openai' to sign in the openai account '" + account + "'"
                    + (stopped ? " before you start " + instance
                            : ", then 'isx stop " + instance + "' and 'isx start " + instance + "'")
                    + ": " + agent + " in " + instance + " cannot use it until then.";
        }
        if (stopped) {
            return agent + " in " + instance + " will use the openai account '" + account + "' when " + instance
                    + " next starts.";
        }
        return agent + " in " + instance + " will use the openai account '" + account + "' only after you stop and start "
                + instance + ": run 'isx stop " + instance + "', then 'isx start " + instance + "'."
                + (codex ? " Then start a new Codex session in it and enter /status to check the account." : "");
    }

    private static final ToolDef.ProxyDef PROXY = buildProxy();
    private static final List<ToolDef.ActionEntry> ACTIONS = buildActions();
    private static final Map<String, ToolDef.ParameterDef> PARAMETERS = buildParameters();

    @Override
    public ToolDef.ProxyDef proxy() {
        return PROXY;
    }

    private static ToolDef.ProxyDef buildProxy() {
        var apiKey = new ToolDef.ConfigEntry();
        apiKey.setConfigPath("apiKey");
        apiKey.setDescription("OpenAI API key");
        apiKey.setSecret(true);
        apiKey.setCheck(SecretCheck.url("https://api.openai.com/v1/models"));
        apiKey.setHelp(List.of(
                "To create an API key:",
                "  1. Go to https://platform.openai.com/api-keys",
                "  2. Click 'Create new secret key'",
                "  3. Copy the generated key (it is only shown once)",
                "",
                "Note: API usage requires billing credits, even on free accounts.",
                "Add credits at https://platform.openai.com/settings/organization/billing"));

        var auth = new ToolDef.AuthDef();
        auth.setDomains(List.of("api.openai.com"));
        auth.setType("bearer");
        auth.setToken("${api-key}");

        var proxy = new ToolDef.ProxyDef();
        proxy.setConfigNamespace("openai");
        proxy.setConfiguration(Map.of("api-key", apiKey));
        proxy.setAuth(List.of(auth));
        proxy.setPlaceholders(List.of(new ToolDef.PlaceholderDef("OPENAI_API_KEY", "sk-")));
        return proxy;
    }

    @Override
    public List<ToolDef.ActionEntry> actions() {
        return ACTIONS;
    }

    private static List<ToolDef.ActionEntry> buildActions() {
        var a = new ToolDef.ActionEntry();
        a.setLabel("Codex CLI");
        a.setType("shell");
        a.setCommand("d=$(find ~/.codex/sessions -name '*.jsonl' -printf '%T@ %p\\n' 2>/dev/null | sort -rn | head -1 | cut -d' ' -f2-); if [ -n \"$d\" ]; then c=$(grep -m1 -o '\"cwd\":\"[^\"]*\"' \"$d\" | cut -d'\"' -f4); [ -n \"$c\" ] && [ -d \"$c\" ] && cd \"$c\"; codex resume --last || codex; else codex; fi");
        a.setAutoReturn(true);
        return List.of(a);
    }

    /**
     * Codex's system requirements layer: it reads no Markdown file outside the user's own
     * {@code ~/.codex/AGENTS.md}, but sends {@code additional_developer_instructions} from here as
     * a developer message of their own, after the user's instructions rather than in place of
     * them, in the TUI and {@code codex exec} alike (#1783). {@code developer_instructions} in
     * {@code /etc/codex/config.toml} would be replaced by a user's own.
     */
    @Override
    public String environmentContextPath() { return REQUIREMENTS_PATH; }

    @Override
    public String renderEnvironmentContext(String instructions) {
        return requirementsToml(instructions);
    }

    @Override
    public List<String> packages() {
        return List.of("nodejs");
    }

    @Override
    public Map<String, ToolDef.ParameterDef> parameters() {
        return PARAMETERS;
    }

    private static Map<String, ToolDef.ParameterDef> buildParameters() {
        var params = new java.util.LinkedHashMap<String, ToolDef.ParameterDef>();

        // Neither parameter declares a default: see configureSettings().
        var model = new ToolDef.ParameterDef();
        model.setType("string");
        model.setDescription("OpenAI model ID (e.g. " + ModelIds.get("example-codex") + ", " + ModelIds.get("example-codex-fast") + ")");
        model.setPattern("^[a-zA-Z0-9][-a-zA-Z0-9._@:]*$");
        model.setOptional(true);
        model.setReconfigurable(true);
        params.put("model", model);

        var effort = new ToolDef.ParameterDef();
        effort.setType("string");
        effort.setDescription("Model reasoning effort (minimal, low, medium, high, xhigh)");
        effort.setPattern("^(minimal|low|medium|high|xhigh)$");
        effort.setOptional(true);
        effort.setReconfigurable(true);
        params.put("effort", effort);

        return java.util.Collections.unmodifiableMap(params);
    }

    @Override
    public List<EnvEntry> envEntries(java.util.Map<String, String> resolvedParams) {
        var entries = new ArrayList<EnvEntry>();
        entries.add(EnvEntry.set("OPENAI_API_KEY", PLACEHOLDER_API_KEY));
        return entries;
    }

    @Override
    public void install(Container c, java.util.Map<String, String> resolvedParams) {
        install(c, resolvedParams, java.util.Map.of(), ToolSetup.outsideBuild(c));
    }

    @Override
    public void install(Container c, java.util.Map<String, String> resolvedParams, java.util.Map<String, String> accountSelection,
                        Output.Group tools) {
        installBinary(c);
        configureSettings(c, resolvedParams, tools);
    }

    @Override
    public void reconfigure(Container c, java.util.Map<String, String> resolvedParams) {
        reconfigure(c, resolvedParams, java.util.Map.of(), ToolSetup.outsideBuild(c));
    }

    @Override
    public void reconfigure(Container c, java.util.Map<String, String> resolvedParams, java.util.Map<String, String> accountSelection,
                            Output.Group tools) {
        configureSettings(c, resolvedParams, tools);
    }

    @Override
    public void refreshInherited(Container c) {
        McpStdioBridge.install(c);
        c.writeFile(LOGIN_AUTH_PATH, LOGIN_AUTH_SCRIPT);
        c.writeFile(LOGIN_FOOTER_PATH, LOGIN_FOOTER_SCRIPT);
    }

    private void installBinary(Container c) {
        NpmGlobalInstall.install(c, NPM_CLI);
    }

    static final String PLACEHOLDER_API_KEY = "sk-placeholder";

    public static final String CONFIG_PATH = "/home/agentuser/.codex/config.toml";
    public static final String REQUIREMENTS_PATH = "/etc/codex/requirements.toml";

    /**
     * Codex caps {@code additional_developer_instructions} at 10,000 tokens it estimates at four
     * bytes each, its own markers included; this leaves those markers room.
     */
    static final int MAX_INSTRUCTIONS_BYTES = 39_000;
    static final String AUTH_PATH = "/home/agentuser/.codex/auth.json";

    /**
     * Writes Codex's config. Model and reasoning effort appear only when the template asked
     * for them: Codex resolves both from a server-side catalog that moves, so a slug baked in
     * here would silently override whatever OpenAI currently promotes -- and would age exactly
     * the way the old {@code o4-mini} default did. Same reasoning as the claude tool.
     */
    private void configureSettings(Container c, Map<String, String> resolvedParams, Output.Group tools) {
        tools.stepProgress(TerminalText.literal("configuring"));
        var configToml = configToml(resolvedParams);
        var authJson = """
                {
                  "auth_mode": "apikey",
                  "OPENAI_API_KEY": "%s"
                }
                """.formatted(PLACEHOLDER_API_KEY);
        c.sh("set -e\n"
                + "mkdir -p /home/agentuser/.codex\n"
                + Container.writeFileScript(CONFIG_PATH, configToml) + "\n"
                + Container.writeFileScript(AUTH_PATH, authJson) + "\n"
                + Container.chownScript("/home/agentuser/.codex", "agentuser:agentuser"))
                .assertSuccess("Failed to configure Codex settings");
        refreshInherited(c);
    }

    static String configToml(Map<String, String> resolvedParams) {
        var settings = new StringBuilder();
        appendIfPresent(settings, resolvedParams, "model", "model");
        appendIfPresent(settings, resolvedParams, "effort", "model_reasoning_effort");
        settings.append("""
                approval_policy = "never"
                default_permissions = "Running unconstrained in isx dev [container]"
                forced_login_method = "api"
                check_for_update_on_startup = false
                web_search = "live"

                [notice]
                hide_full_access_warning = true

                [tui]
                show_tooltips = false
                status_line = ["model-with-reasoning", "current-dir", "permissions"]

                [permissions."Running unconstrained in isx dev [container]".filesystem]
                ":root" = "write"

                [permissions."Running unconstrained in isx dev [container]".network]
                enabled = true

                [projects."/home/agentuser"]
                trust_level = "trusted"
                """);
        return settings.toString();
    }

    static final String LOGIN_FOOTER_PATH = "/etc/profile.d/isx-zz-codex-footer.sh";

    /**
     * Codex renders a named permission profile verbatim in its permissions footer item (0.162.1).
     * Refresh only our profile name at login, after isx-env.sh: a clone must show its own name,
     * not its template's. Keep user settings, including a different selected profile, intact.
     */
    static final String LOGIN_FOOTER_SCRIPT = """
            # Written by isx: the permissions footer shows the selected profile's name
            if [ -f "$HOME/.codex/config.toml" ] && [ -w "$HOME/.codex/config.toml" ]; then
              isx_codex_version=${ISX_VERSION:-dev}
              isx_codex_container=${ISX_CONTAINER:-container}
              # These identifiers go into both TOML strings and a sed replacement.
              case $isx_codex_version$isx_codex_container in
                *[!A-Za-z0-9._+-]*) ;;
                *)
                  isx_codex_label="Running unconstrained in isx $isx_codex_version [$isx_codex_container]"
                  # Rewrite while any isx reference, the selection or a table, still has another name.
                  if grep -e '^default_permissions = "Running unconstrained in isx ' -e '^\\[permissions\\."Running unconstrained in isx ' "$HOME/.codex/config.toml" \\
                      | grep -qvF "\\"$isx_codex_label\\""; then
                    cp -p "$HOME/.codex/config.toml" "$HOME/.codex/config.toml.isx-footer-$$" 2>/dev/null \\
                      && sed -e "/^default_permissions = /s/Running unconstrained in isx [^\\\"]*/$isx_codex_label/" \\
                          -e "/^\\\\[permissions\\\\./s/Running unconstrained in isx [^\\\"]*/$isx_codex_label/" \\
                          "$HOME/.codex/config.toml" > "$HOME/.codex/config.toml.isx-footer-$$" 2>/dev/null \\
                      && mv -f "$HOME/.codex/config.toml.isx-footer-$$" "$HOME/.codex/config.toml" 2>/dev/null
                    rm -f "$HOME/.codex/config.toml.isx-footer-$$"
                  fi
                  unset isx_codex_label
                  ;;
              esac
              unset isx_codex_version isx_codex_container
            fi
            """;

    /** Sorts after every other {@code isx-*.sh}, so it sees the key a start exports (#1106). */
    static final String LOGIN_AUTH_PATH = "/etc/profile.d/isx-zz-codex-auth.sh";

    /**
     * Brings {@code auth.json} in line with the {@code OPENAI_API_KEY} a login exports, which
     * changes on every start (#1108). Codex sends the key in {@code auth.json} and never reads
     * the variable, and the built-in {@code openai} provider cannot be pointed at one. Only a
     * file still holding a key isx put there is rewritten -- the build's placeholder or a
     * start's -- so a {@code codex login} of the user's own is left alone, and so is a file
     * holding a ChatGPT session isx delivered while the account still has one: the profile
     * script that owns that file rewrites it instead, and while it is there this script never
     * touches the file. A session whose account has left ChatGPT for this key is the
     * exception: its profile script went with the session and its proofs died with it, so this
     * rewrite replaces them. Sourced by every login shell: POSIX sh, silent, a grep when
     * nothing changed, no variables left behind.
     */
    static final String LOGIN_AUTH_SCRIPT = """
            # Written by isx: Codex reads its key from auth.json, and the key changes on every start (#1108)
            if [ -n "${OPENAI_API_KEY:-}" ] && [ -f "$HOME/.codex/auth.json" ] && [ -w "$HOME/.codex/auth.json" ]; then
              case $OPENAI_API_KEY in
                *[!A-Za-z0-9_-]*) ;;
                *)
                  if ! grep -qF "\\"OPENAI_API_KEY\\": \\"$OPENAI_API_KEY\\"" "$HOME/.codex/auth.json" 2>/dev/null; then
                    isx_key=$(sed -n 's/^ *"OPENAI_API_KEY": *"\\([^"]*\\)".*$/\\1/p' "$HOME/.codex/auth.json" 2>/dev/null)
                    case $isx_key in
                      %s|*isx_*)
                        if grep -q '"auth_mode": *"apikey"' "$HOME/.codex/auth.json" 2>/dev/null; then
                          (umask 077 && printf '{\\n  "auth_mode": "apikey",\\n  "OPENAI_API_KEY": "%%s"\\n}\\n' \\
                              "$OPENAI_API_KEY" > "$HOME/.codex/auth.json.isx-$$") 2>/dev/null \\
                            && mv -f "$HOME/.codex/auth.json.isx-$$" "$HOME/.codex/auth.json" 2>/dev/null
                          rm -f "$HOME/.codex/auth.json.isx-$$"
                        fi
                        ;;
                      *)
                        # A ChatGPT session isx delivered: its tokens carry isx's marker, and
                        # the account may have left ChatGPT for this key -- the profile script
                        # that wrote them went with the session, so the dead proofs are isx's
                        # to replace, never a codex login of the user's own. Only while no
                        # session is delivered, which is that profile script's absence: while
                        # one is, the file is the profile's to write after this script, and
                        # flipping it to an API key on the way would hand a Codex in another
                        # shell a file that is neither credential, and lose the session
                        # outright if the profile's write then failed
                        if [ ! -e '%s' ] && grep -q isx_ "$HOME/.codex/auth.json" 2>/dev/null; then
                          (umask 077 && printf '{\\n  "auth_mode": "apikey",\\n  "OPENAI_API_KEY": "%%s"\\n}\\n' \\
                              "$OPENAI_API_KEY" > "$HOME/.codex/auth.json.isx-$$") 2>/dev/null \\
                            && mv -f "$HOME/.codex/auth.json.isx-$$" "$HOME/.codex/auth.json" 2>/dev/null
                          rm -f "$HOME/.codex/auth.json.isx-$$"
                        fi
                        ;;
                    esac
                    unset isx_key
                  fi
                  ;;
              esac
            fi
            """.formatted(PLACEHOLDER_API_KEY, InstanceSecret.CHATGPT_PROFILE_PATH);

    /**
     * The instructions as Codex's requirements file. The heading leads as a TOML comment, so a
     * later build knows the file as its own; the value is a multi-line basic string with every
     * quote and backslash escaped, so no content can close it early.
     */
    static String requirementsToml(String instructions) {
        var text = instructions.strip();
        var bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (bytes > MAX_INSTRUCTIONS_BYTES) {
            // Codex refuses to load any config past its limit, so it would not start at all.
            throw new IllegalStateException("The environment instructions are " + bytes + " bytes, more than the "
                    + MAX_INSTRUCTIONS_BYTES + " Codex accepts as managed developer instructions: shorten the agent notes");
        }
        var toml = new StringBuilder(AgentContextGenerator.HEADING).append('\n');
        toml.append("# Written by isx at each build: the environment instructions, as Codex's managed developer instructions\n");
        toml.append("additional_developer_instructions = \"\"\"\n");
        appendEscaped(toml, text, true);
        return toml.append("\n\"\"\"\n").toString();
    }

    /**
     * {@code text} as a TOML basic string, quotes included: a quote, a backslash and every control
     * character escaped, so a value such as a repository path holding {@code "} or {@code \}
     * cannot end the string early and leave a file Codex refuses to load.
     */
    public static String tomlString(String text) {
        var toml = new StringBuilder("\"");
        appendEscaped(toml, text, false);
        return toml.append('"').toString();
    }

    /**
     * Appends {@code text} escaped for the inside of a TOML basic string. A multi-line one keeps
     * its line feeds and tabs as they are, which only it may hold raw.
     */
    private static void appendEscaped(StringBuilder toml, String text, boolean multiLine) {
        text.codePoints().forEach(c -> {
            switch (c) {
                case '\\' -> toml.append("\\\\");
                case '"' -> toml.append("\\\"");
                default -> {
                    if (multiLine && (c == '\n' || c == '\t')) {
                        toml.appendCodePoint(c);
                    } else if (Character.isSurrogate((char) c)) {
                        // A lone one: TOML holds only scalar values, and UTF-8 cannot encode it.
                        toml.append("\\uFFFD");
                    } else if (c < 0x20 || c == 0x7f) {
                        toml.append(String.format("\\u%04X", c));
                    } else {
                        toml.appendCodePoint(c);
                    }
                }
            }
        });
    }

    private static void appendIfPresent(StringBuilder toml, Map<String, String> params,
                                        String paramKey, String tomlKey) {
        var value = params.get(paramKey);
        if (value != null) {
            toml.append(tomlKey).append(" = \"").append(value).append("\"\n");
        }
    }

}
