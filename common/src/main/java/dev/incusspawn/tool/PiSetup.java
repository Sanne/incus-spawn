package dev.incusspawn.tool;

import dev.incusspawn.config.ModelIds;
import dev.incusspawn.config.EnvEntry;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.Container;
import dev.incusspawn.proxy.ProofToken;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;

import java.util.ArrayList;
import java.util.List;

public class PiSetup implements ToolSetup {

    public static final String DEFAULT_PROVIDER = "anthropic";
    static final String DEFAULT_MODEL = ModelIds.get("pi-default");

    /**
     * Where Pi finds the environment instructions. Pi has no system-wide layer like Claude Code's
     * managed policy, but it loads the {@code AGENTS.md} of every directory from its working
     * directory up to the root, so the root's reaches every session. The user's own
     * {@code ~/.pi/agent/AGENTS.md} stays theirs, and loads before it.
     */
    public static final String CONTEXT_PATH = "/AGENTS.md";
    /** Pi's user-level MCP config, whose {@code mcpServers} {@code pi mcp add} writes. */
    public static final String MCP_CONFIG_PATH = "/home/agentuser/.pi/agent/mcp.json";

    /**
     * The extension that puts Claude Code's status line in Pi's footer: that this is isx, its
     * version and the instance's name. Root-owned outside the home like Claude Code's
     * {@code statusline.sh}, and loaded by the user settings' {@code extensions} entry, so the
     * user's own {@code ~/.pi/agent/extensions/} stays theirs.
     */
    static final String STATUS_EXTENSION_PATH = "/etc/isx/pi/isx-status.ts";

    /**
     * Reads {@code ISX_VERSION} and {@code ISX_CONTAINER} when Pi starts, never fixed by a build,
     * so a branch shows its own name. They come from the login environment; the hostname is the
     * instance's name too, for a Pi started without one. Every call is guarded: Pi exits when an
     * extension throws while loading, and a footer line is not worth an agent that will not start.
     */
    static final String STATUS_EXTENSION = """
            // Written by isx: Pi's footer says it runs in isx, which version, and in which instance.
            import { hostname } from "node:os";

            // Pi refuses to start when an extension throws, so a Pi whose API moved loses only this line.
            export default function (pi) {
              try {
                pi.on("session_start", async (_event, ctx) => {
                  try {
                    const version = process.env.ISX_VERSION || "dev";
                    const instance = process.env.ISX_CONTAINER || hostname();
                    const theme = ctx.ui.theme;
                    ctx.ui.setStatus("isx", theme.fg("success", theme.bold(`Running unconstrained in isx ${version}`))
                        + theme.fg("success", ` [${instance}]`));
                  } catch {}
                });
              } catch {}
            }
            """;

    @Override
    public boolean codingAgent() { return true; }

    @Override
    public McpClient mcpClient() { return McpClients.PI; }

    @Override
    public String name() {
        return "pi";
    }

    @Override
    public String description() {
        return "Pi — AI coding assistant";
    }

    private static final List<ToolDef.ActionEntry> ACTIONS = buildActions();

    @Override
    public java.util.Map<String, ToolDef.ParameterDef> parameters() {
        return Parameters.ALL;
    }

    /** A model names one provider's model, so a child that changes the provider gets the new provider's default model (#2934). */
    @Override
    public java.util.Map<String, java.util.List<String>> followingParameters() {
        return java.util.Map.of("provider", java.util.List.of("model"));
    }

    private static final class Parameters {
        static final java.util.Map<String, ToolDef.ParameterDef> ALL = build();

        private static java.util.Map<String, ToolDef.ParameterDef> build() {
            var params = new java.util.LinkedHashMap<String, ToolDef.ParameterDef>();

            var provider = new ToolDef.ParameterDef();
            provider.setType("string");
            provider.setDescription("Pi provider (e.g. anthropic, openai, google, google-vertex)");
            provider.setPattern("^[a-z][a-z0-9_-]*$");
            provider.setOptional(true);
            provider.setReconfigurable(true);
            provider.setDefault(DEFAULT_PROVIDER);
            params.put("provider", provider);
            params.put(PROVIDERS, providersParameter("Pi", MANAGED_PROVIDERS));

            var model = new ToolDef.ParameterDef();
            model.setType("string");
            model.setDescription("Model ID (e.g. " + ModelIds.get("example-claude-sonnet") + ", " + ModelIds.get("example-openai")
                    + ", " + ModelIds.get("example-gemini-flash") + "); omitted, "
                    + DEFAULT_MODEL + " for " + DEFAULT_PROVIDER + ", " + ModelIds.get("pi-chatgpt")
                    + " for ChatGPT and Pi's own default otherwise");
            model.setPattern(MODEL_ID_PATTERN);
            model.setOptional(true);
            model.setReconfigurable(true);
            // No declared default: one would be resolved before the build, so configureSettings could
            // not tell it from a model the template chose, and every provider would get a Claude model.
            params.put("model", model);

            var effort = new ToolDef.ParameterDef();
            effort.setType("string");
            effort.setDescription("Thinking level (off, minimal, low, medium, high, xhigh); omitted, Pi's own default");
            effort.setPattern("^(off|minimal|low|medium|high|xhigh)$");
            effort.setOptional(true);
            effort.setReconfigurable(true);
            params.put("effort", effort);

            return java.util.Collections.unmodifiableMap(params);
        }
    }

    @Override
    public List<ToolDef.ActionEntry> actions() {
        return ACTIONS;
    }

    private static List<ToolDef.ActionEntry> buildActions() {
        var a = new ToolDef.ActionEntry();
        a.setLabel("Pi Coding Agent");
        a.setType("shell");
        a.setCommand("d=$(find ~/.pi/agent/sessions -name '*.jsonl' -printf '%T@ %p\\n' 2>/dev/null | sort -rn | head -1 | cut -d' ' -f2-); if [ -n \"$d\" ]; then c=$(grep -m1 -o '\"cwd\":\"[^\"]*\"' \"$d\" | cut -d'\"' -f4); [ -n \"$c\" ] && [ -d \"$c\" ] && cd \"$c\"; pi --continue || pi; else pi; fi");
        a.setAutoReturn(true);
        return List.of(a);
    }

    /** Its version, shown on its line under Verifying (#1935). */
    @Override
    public String verifyCommand(java.util.Map<String, String> resolvedParams) {
        return "pi --version";
    }

    @Override
    public List<String> packages() {
        // fd-find (provides 'fd') and ripgrep (provides 'rg') are pre-installed so
        // pi's tools-manager finds them in PATH and skips downloading them on first run.
        return List.of("nodejs", "fd-find", "ripgrep");
    }

    static final String GEMINI_NAMESPACE = "gemini";

    private static final java.util.Set<String> CREDENTIAL_NAMESPACES = java.util.Collections.unmodifiableSet(
            new java.util.LinkedHashSet<>(List.of(SpawnConfig.ClaudeConfig.NAMESPACE, "openai", GEMINI_NAMESPACE)));

    /**
     * Pi spends Claude Code's credential, OpenAI's with {@code provider: openai}, or Gemini's with
     * {@code provider: google}, through the proxy entries those tools declare -- it has none of its
     * own. All are listed: which one a template uses is a parameter, and offering one account
     * choice too many is harmless.
     */
    @Override
    public java.util.Set<String> credentialNamespaces() {
        return CREDENTIAL_NAMESPACES;
    }

    /**
     * What Pi's google-vertex provider sends as its API key ({@code x-goog-api-key}): the claude
     * namespace's proof, which the proxy swaps for the host's gcloud token in the Vertex account's
     * project and region (#1114). The prefix is a Google API key's; nothing checks it.
     */
    static final ProofToken.Placeholder VERTEX_KEY =
            new ProofToken.Placeholder("GOOGLE_CLOUD_API_KEY", "AIza", SpawnConfig.ClaudeConfig.NAMESPACE);

    private static final List<ProofToken.Placeholder> PLACEHOLDERS = List.of(
            new ProofToken.Placeholder("ANTHROPIC_OAUTH_TOKEN",
                    SpawnConfig.ClaudeConfig.OAUTH_TOKEN_PREFIX, SpawnConfig.ClaudeConfig.NAMESPACE),
            VERTEX_KEY);

    /**
     * Pi reads {@code ANTHROPIC_API_KEY}, {@code OPENAI_API_KEY} and {@code GEMINI_API_KEY} as
     * Claude Code, Codex and Gemini CLI do, which declare them; Claude's OAuth token and the
     * Vertex key under names of their own, declared here.
     */
    @Override
    public List<ProofToken.Placeholder> placeholders() {
        return PLACEHOLDERS;
    }

    /**
     * Only those its {@code provider} and {@code providers} spend, once the template has said
     * which. Claude's comes first: it is the one {@link #credentialProblem} judges, and the
     * credential check books a tool's problem to its first namespace.
     */
    @Override
    public java.util.Set<String> credentialNamespaces(java.util.Map<String, String> resolvedParams) {
        var credentials = credentials(resolvedParams);
        var namespaces = new java.util.LinkedHashSet<String>();
        if (credentials.contains(Credential.ANTHROPIC) || credentials.contains(Credential.VERTEX)) {
            namespaces.add(SpawnConfig.ClaudeConfig.NAMESPACE);
        }
        if (credentials.contains(Credential.OPENAI)) namespaces.add("openai");
        if (credentials.contains(Credential.GEMINI)) namespaces.add(GEMINI_NAMESPACE);
        return namespaces;
    }

    /** The parameter naming the providers a template gives beside the default one (#2674). */
    static final String PROVIDERS = "providers";

    /** The providers isx holds a credential for, which are the ones {@code providers} takes. */
    private static final List<String> MANAGED_PROVIDERS = List.of("anthropic", "openai", "google", PiSetup.GOOGLE_VERTEX, "vertex");

    /**
     * The {@code providers} parameter of Pi and opencode: providers whose account the instance
     * may spend beside {@code provider}'s, so a session can change to their models. Only
     * {@code managed} ones, since isx gives a provider it does not know nothing to add.
     */
    static ToolDef.ParameterDef providersParameter(String title, List<String> managed) {
        var names = String.join("|", managed);
        var providers = new ToolDef.ParameterDef();
        providers.setType("string");
        providers.setDescription("More providers " + title + " can use beside provider, separated by spaces ("
                + String.join(", ", managed) + "); each needs its account, as provider does");
        // Spaces, since YAML ends a value at a comma inside the braces isx writes ('- pi: {provider: openai}');
        // a comma is taken too, for a value on a line of its own or in quotes
        providers.setPattern("^ *(" + names + ")( *[ ,] *(" + names + "))* *$");
        providers.setOptional(true);
        providers.setReconfigurable(true);
        return providers;
    }

    /** The default provider, then each of {@code providers} not yet named, in the template's order. */
    static List<String> allProviders(String provider, String providers) {
        var all = new java.util.LinkedHashSet<String>();
        all.add(provider);
        if (providers != null && !providers.isBlank()) all.addAll(List.of(SEPARATOR.split(providers.strip())));
        return List.copyOf(all);
    }

    private static final java.util.regex.Pattern SEPARATOR = java.util.regex.Pattern.compile("[ ,]+");

    /** Which provider, so the first run sets up that provider's account, or none (#2536). */
    @Override
    public FirstRunQuestion firstRunQuestion() {
        return providerQuestion("Pi");
    }

    /**
     * The provider question of Pi and opencode, which name the managed providers alike: Claude's
     * is the default, so choosing it writes no {@code provider}.
     */
    static FirstRunQuestion providerQuestion(String title) {
        return new FirstRunQuestion("provider", "Which provider should " + title + " use?", List.of(
                new Choice("Claude\nYour Claude account, set up next.", null),
                new Choice("OpenAI\nYour OpenAI account, set up next.", "openai"),
                new Choice("Gemini\nYour Gemini API key, set up next.", "google")),
                new Choice("A local provider, or another gateway\nSuch as ollama, or a gateway whose key a custom\nisx tool adds from " + dev.incusspawn.Platform.thisComputer() + ".\nNever put an API key inside an instance.",
                        "Provider ID, or Enter to go back: "));
    }

    /** ChatGPT serves Pi through Codex's route. Google's sign-in still gives Pi no Gemini key. */
    @Override
    public String credentialProblem(SpawnConfig config, java.util.Map<String, String> resolvedParams,
                                    java.util.Map<String, String> selection) {
        var claude = claudeProblem(config, resolvedParams, selection);
        if (!claude.isEmpty()) return claude;
        var credentials = credentials(resolvedParams);
        return credentials.contains(Credential.GEMINI) ? ApiKeyAccounts.geminiKeyProblem(config, selection) : "";
    }

    /** The Claude account's problem when a provider spends it, unless the parent instance answers for it. */
    private String claudeProblem(SpawnConfig config, java.util.Map<String, String> resolvedParams,
                                 java.util.Map<String, String> selection) {
        var claude = claudeCredential(resolvedParams);
        if (claude != Credential.ANTHROPIC && claude != Credential.VERTEX) return "";
        // An inherited Claude account is the parent instance's, whatever this config holds. The
        // credential check skips a tool all of whose accounts are inherited, not one of several,
        // so only a template with several is looked up here: the branch path reads the config once.
        if (credentialNamespaces(resolvedParams).size() > 1
                && dev.incusspawn.config.AccountResolver.inherits(config.tree(), SpawnConfig.ClaudeConfig.NAMESPACE,
                        selection.get(SpawnConfig.ClaudeConfig.NAMESPACE))) {
            return "";
        }
        if (claude == Credential.ANTHROPIC) return ClaudeSetup.missingAccount(config, selection);
        var account = config.getClaude().accountNamed(selection.get(SpawnConfig.ClaudeConfig.NAMESPACE));
        return account != null && account.isComplete()
                && account.effectiveType() == SpawnConfig.ClaudeAccountType.VERTEX
                ? "" : "Vertex AI configuration";
    }

    @Override
    public Remedy credentialRemedy(SpawnConfig config, java.util.Map<String, String> resolvedParams,
                                   java.util.Map<String, String> selection) {
        if (!claudeProblem(config, resolvedParams, selection).isEmpty()) return null;
        var credentials = credentials(resolvedParams);
        return credentials.contains(Credential.GEMINI) ? ApiKeyAccounts.geminiKeyRemedy(config, selection) : null;
    }

    @Override
    public CredentialWarning credentialWarning(SpawnConfig config, java.util.Map<String, String> resolvedParams,
                                               java.util.Map<String, String> selection) {
        // Not beside a Vertex provider, which needs a Vertex AI account: an API key would not do either
        return claudeCredential(resolvedParams) == Credential.ANTHROPIC
                ? ClaudeSubscription.warning("Pi", config, selection) : null;
    }

    /**
     * The first provider that needs a Claude account, which decides what is asked of it: Gemini
     * on Vertex needs a Vertex AI one, where {@code anthropic} takes any. Else the default's.
     */
    private static Credential claudeCredential(java.util.Map<String, String> resolvedParams) {
        var credentials = credentials(resolvedParams);
        if (credentials.contains(Credential.VERTEX)) return Credential.VERTEX;
        if (credentials.contains(Credential.ANTHROPIC)) return Credential.ANTHROPIC;
        return credentials.getFirst();
    }

    /** The provider, of those the template gives Pi, that spends {@code credential}. */
    private static String providerSpending(Credential credential, java.util.Map<String, String> resolvedParams) {
        return allProviders(provider(resolvedParams), resolvedParams.get(PROVIDERS)).stream()
                .filter(p -> credentialFor(p) == credential).findFirst().orElse(provider(resolvedParams));
    }

    /**
     * Names pi and its provider, since a template that lists only pi would not otherwise say why
     * it needs a Claude account, and offers another provider (#1750).
     */
    @Override
    public List<String> credentialNote(java.util.Map<String, String> resolvedParams) {
        var claude = claudeCredential(resolvedParams);
        var account = switch (claude) {
            case ANTHROPIC -> "a Claude account";
            case VERTEX -> "a Vertex AI Claude account";
            case OPENAI, GEMINI, NONE -> "";
        };
        if (account.isEmpty()) return List.of();
        var spending = providerSpending(claude, resolvedParams);
        // Changing the one named is not enough when another provider spends Claude's account too
        var others = new ArrayList<String>();
        for (var other : allProviders(provider(resolvedParams), resolvedParams.get(PROVIDERS))) {
            if (other.equals(spending)) continue;
            var otherAccount = switch (credentialFor(other)) {
                case ANTHROPIC -> "a Claude account, of any type";
                case VERTEX -> "a Vertex AI Claude account";
                case OPENAI, GEMINI, NONE -> "";
            };
            if (otherAccount.isEmpty()) continue;
            others.add((other.equals(provider(resolvedParams)) ? "Its provider '" : "Its listed provider '")
                    + other + "' still needs " + otherAccount + ".");
        }
        var note = new ArrayList<String>();
        if (!spending.equals(provider(resolvedParams))) {
            note.addAll(listedProviderNote("Pi", account, spending));
        } else {
            note.add("Pi needs " + account + " for its provider '" + spending + "'.");
            note.add("To use another provider, set it in the template's tools, run 'isx build' on the template"
                    + " and branch from it:"
                    + " '- pi: {provider: openai}' uses an OpenAI API key or ChatGPT sign-in,"
                    + " or add a custom tool with a proxy rule for another gateway.");
        }
        note.addAll(others);
        return List.copyOf(note);
    }

    /** The note for a Claude account that one of {@code providers} needs, not the default provider. */
    static List<String> listedProviderNote(String title, String account, String provider) {
        return List.of(title + " needs " + account + " for '" + provider + "', which the template's providers lists.",
                "To do without it, remove '" + provider + "' from providers in the template's tools,"
                        + " run 'isx build' on the template and branch from it.");
    }

    /** The isx-managed credential a pi provider spends. */
    private enum Credential {
        /** Claude's account, whatever its type. */
        ANTHROPIC,
        /** Claude's account, which must be a Vertex AI one, for Gemini on Vertex. */
        VERTEX,
        /** The {@code openai} namespace's API key or ChatGPT session. */
        OPENAI,
        /** The {@code gemini} namespace's API key, for the Gemini API. */
        GEMINI,
        /** None isx manages: pi brings its own for a provider isx does not know. */
        NONE
    }

    /** The credential of each provider the template gives Pi, the default's first, each once. */
    private static List<Credential> credentials(java.util.Map<String, String> resolvedParams) {
        return allProviders(provider(resolvedParams), resolvedParams.get(PROVIDERS)).stream()
                .map(PiSetup::credentialFor).distinct().toList();
    }

    /** Which credential pi spends for {@code provider}. */
    private static Credential credentialFor(String provider) {
        return switch (provider) {
            case "anthropic" -> Credential.ANTHROPIC;
            case "vertex", GOOGLE_VERTEX -> Credential.VERTEX;
            case "google" -> Credential.GEMINI;
            case "openai" -> Credential.OPENAI;
            default -> Credential.NONE;
        };
    }

    /** Pi's name for Gemini on Vertex AI; isx also takes {@code vertex}, which Pi does not know. */
    static final String GOOGLE_VERTEX = "google-vertex";

    /** The provider Pi's settings name for {@code provider}: its own name for isx's {@code vertex}. */
    public static String piProvider(String provider) {
        return "vertex".equals(provider) ? GOOGLE_VERTEX : provider;
    }

    /** Match the provider selected at login when a coordinator passes the listed model back to Pi. */
    public static String delegateProvider(String provider, java.util.Map<String, String> accounts) {
        if ("openai".equals(provider) && !ApiKeyAccounts.chatGptInUse(SpawnConfig.load(), accounts).isEmpty())
            return "openai-codex";
        return piProvider(provider);
    }

    static boolean usesOpenAi(java.util.Map<String, String> params) {
        return credentials(params).contains(Credential.OPENAI);
    }

    /** The {@code provider} in pi's resolved parameters; a null one is the default. */
    private static String provider(java.util.Map<String, String> resolvedParams) {
        var provider = resolvedParams.get("provider");
        return provider != null ? provider : DEFAULT_PROVIDER;
    }

    @Override
    public List<EnvEntry> envEntries(java.util.Map<String, String> resolvedParams) {
        return envEntries(resolvedParams, java.util.Map.of());
    }

    /**
     * Pi authenticates with the same Claude credential as Claude Code, so it has to resolve the
     * same account -- the template's, not the global default. Both write into one
     * {@code isx-env.sh}, so disagreeing here would describe two different auth modes at once.
     */
    @Override
    public List<EnvEntry> envEntries(java.util.Map<String, String> resolvedParams,
                                     java.util.Map<String, String> accountSelection) {
        var entries = new ArrayList<EnvEntry>();
        var credentials = credentials(resolvedParams);
        var account = SpawnConfig.load().getClaude()
                .accountNamed(accountSelection.get(SpawnConfig.ClaudeConfig.NAMESPACE));
        var type = account == null ? null : account.effectiveType();

        // One placeholder per provider the template gives Pi: Pi offers the models of every
        // provider whose key it finds, so each of these can be chosen in a session (#2674).
        // OpenAI and Gemini have their own credentials; the Claude account is irrelevant to them.
        if (credentials.contains(Credential.OPENAI)) entries.add(EnvEntry.set("OPENAI_API_KEY", "sk-placeholder"));
        // An API key puts Pi on Vertex's express form, which the proxy moves into the account's project
        if (credentials.contains(Credential.VERTEX)) entries.add(EnvEntry.set(VERTEX_KEY.env(), VERTEX_KEY.staticValuePrefix()));
        if (credentials.contains(Credential.GEMINI)) entries.add(EnvEntry.set("GEMINI_API_KEY", GeminiSetup.PLACEHOLDER_API_KEY));
        // ANTHROPIC, and a lone NONE too: a placeholder is harmless to a provider that ignores it.
        if (credentials.contains(Credential.ANTHROPIC) || entries.isEmpty()) {
            entries.add(type == SpawnConfig.ClaudeAccountType.OAUTH
                    ? EnvEntry.set("ANTHROPIC_OAUTH_TOKEN", SpawnConfig.ClaudeConfig.PLACEHOLDER_OAUTH_TOKEN)
                    : EnvEntry.set("ANTHROPIC_API_KEY", "sk-ant-placeholder"));
        }
        entries.add(EnvEntry.set("PI_SKIP_VERSION_CHECK", "1"));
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

    private void installBinary(Container c) {
        NpmGlobalInstall.install(c, "Pi coding agent", "@earendil-works/pi-coding-agent");
    }

    /**
     * A hardlink to the build's one stored copy, like Claude Code's managed policy: Pi depends
     * neither on the claude tool nor on where Claude Code keeps its files. Pi never writes it.
     */
    @Override
    public String environmentContextPath() { return CONTEXT_PATH; }

    // The branch can pin a different account from the build. Only touch isx's own OAuth entry.
    public static final String CHATGPT_LOGIN = """
            if [ "$(id -un)" = agentuser ] && [ -d "$HOME/.pi/agent" ] &&
               { [ -r /run/isx/chatgpt-auth ] || grep -qF 'rt.isx_' "$HOME/.pi/agent/auth.json" 2>/dev/null; }; then
              if [ -r /run/isx/chatgpt-auth ]; then
                case ${OPENAI_API_KEY:-} in sk-isx_*|sk-placeholder) unset OPENAI_API_KEY ;; esac
              fi
              /usr/bin/node 2>/dev/null <<'ISX_PI' || echo 'isx could not update Pi login settings.' >&2
            const fs = require('node:fs');
            const dir = process.env.HOME + '/.pi/agent/';
            const source = '/run/isx/chatgpt-auth';
            const read = path => JSON.parse(fs.readFileSync(path, 'utf8'));
            function save(name, value) {
              const tmp = dir + name + '.' + process.pid;
              fs.writeFileSync(tmp, JSON.stringify(value, null, 2) + '\\n', {mode: 0o600, flag: 'wx'});
              fs.renameSync(tmp, dir + name);
            }
            const codex = 'openai-codex';
            const auth = fs.existsSync(dir + 'auth.json') ? read(dir + 'auth.json') : {};
            const previous = auth[codex];
            const tokens = fs.existsSync(source) ? read(source).tokens : null;
            if ((!previous && tokens) || previous?.refresh?.startsWith('rt.isx_')) {
              if (!tokens) {
                delete auth[codex];
                save('auth.json', auth);
              } else if (previous?.refresh !== tokens.refresh_token) {
                const claims = JSON.parse(Buffer.from(tokens.access_token.split('.')[1], 'base64url'));
                auth[codex] = {type: 'oauth', access: tokens.access_token, refresh: tokens.refresh_token,
                               expires: claims.exp * 1000, accountId: tokens.account_id};
                save('auth.json', auth);
              }
              const settings = read(dir + 'settings.json');
              if (settings.defaultProvider === (tokens ? 'openai' : codex)) {
                settings.defaultProvider = tokens ? codex : 'openai';
                // Pi ignores defaultProvider without a model when other providers are available.
                settings.defaultModel ??= '%s';
                save('settings.json', settings);
              }
            }
            ISX_PI
            fi
            """.formatted(ModelIds.get("pi-chatgpt"));

    private void configureSettings(Container c, java.util.Map<String, String> resolvedParams, Output.Group tools) {
        tools.stepProgress(TerminalText.literal("configuring"));
        var provider = piProvider(provider(resolvedParams));
        var model = defaultModel(provider, resolvedParams.get("model"));
        var modelLine = model == null ? "" : "  \"defaultModel\": \"" + model + "\",\n";
        var effort = resolvedParams.get("effort");
        var thinkingLine = effort == null ? "" : "  \"defaultThinkingLevel\": \"" + effort + "\",\n";
        var settingsJson = """
                {
                  "enableInstallTelemetry": false,
                  "quietStartup": true,
                  "defaultProvider": "%s",
                %s%s  "extensions": ["%s"]
                }
                """.formatted(provider, modelLine, thinkingLine, STATUS_EXTENSION_PATH);
        c.sh("mkdir -p /etc/isx/pi /home/agentuser/.pi/agent");
        c.writeFile(STATUS_EXTENSION_PATH, STATUS_EXTENSION);
        c.writeFile("/home/agentuser/.pi/agent/settings.json", settingsJson);
        c.chown("/home/agentuser/.pi", "agentuser:agentuser");
    }

    /**
     * The template's model, or {@link #DEFAULT_MODEL} for the {@code anthropic} provider. Another
     * provider without one gets none, so Pi picks a model that provider serves: a Claude model
     * named to Vertex's Gemini path or to OpenAI is a 404 (#1918).
     */
    static String defaultModel(String provider, String model) {
        if (model != null) return model;
        return DEFAULT_PROVIDER.equals(provider) ? DEFAULT_MODEL : null;
    }

}
