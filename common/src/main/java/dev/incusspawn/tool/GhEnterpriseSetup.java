package dev.incusspawn.tool;

import dev.incusspawn.config.AccountResolver;
import dev.incusspawn.config.EnvEntry;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.proxy.ToolProxyResolver;
import dev.incusspawn.util.BuildOutput;

import java.util.List;
import java.util.Map;

/**
 * A GitHub Enterprise Server account (#2835), beside the github.com one {@link GhSetup} serves.
 *
 * <p>Its own namespace, {@code ghes}, not a host on a {@code github} account: gh reads a GitHub Enterprise
 * Server's token from {@code GH_ENTERPRISE_TOKEN} and github.com's from {@code GH_TOKEN}, so an
 * instance can hold a proof for each and work with both servers at once. The server's host name
 * comes from the account in {@code config.yaml}, a configured domain the proxy resolves and checks
 * like any other ({@link ToolProxyResolver#resolveDomains}), so the token never goes to github.com
 * or a name another tool serves. Copilot, the event log and the git identity stay github.com's.
 */
public class GhEnterpriseSetup implements ToolSetup {

    /** The tool's name, as templates list it. */
    public static final String NAME = "gh-enterprise";

    /** Config namespace, matching the {@code config-namespace} declared in {@link #proxy()}. */
    public static final String NAMESPACE = "ghes";

    /** Where gh reads a GitHub Enterprise Server's token. */
    static final String TOKEN_ENV = "GH_ENTERPRISE_TOKEN";

    private static final String PLACEHOLDER_TOKEN = "gho_placeholder";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String description() {
        return "GitHub Enterprise Server — a token for Git and gh on your organisation's server";
    }

    private static final ToolDef.ProxyDef PROXY = buildProxy();
    private static final dev.incusspawn.config.AccountShape ACCOUNT_SHAPE =
            dev.incusspawn.config.AccountShape.declaredBy(PROXY);

    @Override
    public ToolDef.ProxyDef proxy() {
        return PROXY;
    }

    @Override
    public dev.incusspawn.config.AccountShape accountShape() {
        return ACCOUNT_SHAPE;
    }

    private static ToolDef.ProxyDef buildProxy() {
        var host = new ToolDef.ConfigEntry();
        host.setConfigPath("host");
        host.setDescription("Your server's address");
        host.setHelp(List.of("The address of your GitHub Enterprise Server,", "such as github.example.com."));

        var token = new ToolDef.ConfigEntry();
        token.setConfigPath("token");
        token.setDescription("GHES token");
        token.setHelp(List.of("Create a personal access token on your server:",
                "Settings > Developer settings > Personal access tokens."));
        token.setSecret(true);
        token.setCheck(SecretCheck.none("The server's host name comes from config.yaml, which a check may not send the token to"));

        // The API (/api/v3, /api/graphql) and Git share the one host, and both take Basic with the token as password
        var basicAuth = new ToolDef.AuthDef();
        basicAuth.setDomains(List.of("${host}"));
        basicAuth.setType("basic");
        basicAuth.setUsername("x-access-token");
        basicAuth.setPassword("${token}");

        var proxy = new ToolDef.ProxyDef();
        proxy.setConfigNamespace(NAMESPACE);
        var configuration = new java.util.LinkedHashMap<String, ToolDef.ConfigEntry>();
        configuration.put("host", host);
        configuration.put("token", token);
        proxy.setConfiguration(java.util.Collections.unmodifiableMap(configuration));
        proxy.setAuth(List.of(basicAuth));
        proxy.setPlaceholders(List.of(new ToolDef.PlaceholderDef(TOKEN_ENV, "gho_")));
        return proxy;
    }

    @Override
    public List<String> requires() {
        return List.of("gh");
    }

    @Override
    public List<EnvEntry> envEntries(Map<String, String> resolvedParams) {
        return List.of(EnvEntry.set(TOKEN_ENV, PLACEHOLDER_TOKEN));
    }

    @Override
    public String describeAccount(SpawnConfig config, String accountName) {
        var host = AccountResolver.value(config, NAMESPACE, accountName, "host");
        return host.isBlank() ? "" : "on " + dev.incusspawn.util.OutputFormat.oneLine(host);
    }

    @Override
    public void install(Container c, Map<String, String> resolvedParams) {
        install(c, resolvedParams, Map.of());
    }

    @Override
    public void install(Container c, Map<String, String> resolvedParams, Map<String, String> accountSelection) {
        BuildOutput.stepStart("Configuring GitHub Enterprise Server");
        var config = SpawnConfig.load();
        configure(c, servedHost(config, AccountResolver.effectiveAccount(config, NAMESPACE, accountSelection.get(NAMESPACE))));
        BuildOutput.stepDone();
    }

    /**
     * The server is baked into Git's and gh's configuration, so a move to an account on another
     * server re-derives it ({@link #rebakeForAccount}); accounts on one server stay interchangeable.
     * An account that names no server -- no host, no token, or {@code inherit}, whose server the
     * parent's config.yaml holds -- bakes {@link Metadata#ACCOUNT_IDENTITY_NONE}, never nothing: a
     * blank identity is never compared, so a move from a server to none would leave the old
     * server's helper in place.
     */
    @Override
    public String bakedAccountIdentity(SpawnConfig config, String accountName) {
        var account = AccountResolver.effectiveAccount(config, NAMESPACE, accountName);
        if (account.isEmpty()) return "";
        if (AccountResolver.INHERIT.equals(account)) return Metadata.ACCOUNT_IDENTITY_NONE;
        // Read from the account alone, never through the proxy's resolution: this runs for every
        // namespace on each shell and start, where loading the tool definitions would be a disk read
        if (AccountResolver.value(config, NAMESPACE, account, "token").isBlank()) return Metadata.ACCOUNT_IDENTITY_NONE;
        var host = AccountResolver.value(config, NAMESPACE, account, "host").strip().toLowerCase(java.util.Locale.ROOT);
        return host.isEmpty() ? Metadata.ACCOUNT_IDENTITY_NONE : host;
    }

    @Override
    public boolean canRebakeForAccount() { return true; }

    /** Shell that succeeds where this tool was built in: gh, and the placeholder its build exported. */
    private static final String INSTALLED = "command -v gh >/dev/null && grep -qs '" + TOKEN_ENV + "=' " + dev.incusspawn.config.EnvResolver.GUEST_PATH;

    /**
     * The tool is in the image and Git has no helper for any server: built while no account named
     * one. The build then stamps {@link Metadata#ACCOUNT_IDENTITY_NONE}, so an account added
     * later differs from it and is derived into every branch on its next use.
     */
    @Override
    public boolean lacksBakedIdentity(Container container) {
        return container.sh(LACKS_HELPER).success();
    }

    static final String LACKS_HELPER = INSTALLED + " && ! git config --system --get-regexp '^credential\\..*\\.helper$' '^!"
            + GitHubGitCredential.ENTERPRISE_FUNCTION + "' >/dev/null";

    @Override
    public String rebakeForAccount(Container container, String accountName) {
        // Every build stamps every namespace, so an instance built without this tool is asked too
        if (!container.sh(INSTALLED).success()) return null;
        var config = SpawnConfig.load();
        configure(container, servedHost(config, AccountResolver.effectiveAccount(config, NAMESPACE, accountName)));
        // Git and gh read their configuration on every call, so nothing running needs restarting
        return null;
    }

    /**
     * The host the proxy serves this account's token at: the first name its {@code host} resolves
     * to, after every check the proxy makes, so the guest never names a server the proxy refused.
     * Null when it serves none, an account with no host or no token included.
     */
    static String servedHost(SpawnConfig config, String account) {
        if (account.isEmpty() || AccountResolver.INHERIT.equals(account)) return null;
        var tools = ToolProxyResolver.proxyToolSetups(config);
        for (var resolved : ToolProxyResolver.resolve(config, tools, Map.of(NAMESPACE, account))) {
            if (NAME.equals(resolved.toolName())) return resolved.domain();
        }
        return null;
    }

    /**
     * Git's helper for {@code host} alone, and gh told of the host beside github.com: gh takes the
     * only host it knows as its default, so without github.com's entry a {@code gh api} outside a
     * clone would go to the enterprise server. An entry already there is left as it is.
     */
    private static void configure(Container c, String host) {
        c.runQuiet("Could not configure GitHub Enterprise credentials for Git", "sh", "-c",
                GitHubGitCredential.enterpriseInstallScript(host));
        if (host == null) return;
        c.shAsUser("agentuser", ghHostsScript(host)).assertSuccess("Could not tell gh about " + host);
    }

    static String ghHostsScript(String host) {
        var hosts = "\"${GH_CONFIG_DIR:-$HOME/.config/gh}/hosts.yml\"";
        var script = new StringBuilder();
        for (var name : List.of("github.com", host)) {
            if (!script.isEmpty()) script.append(" && ");
            // github.com keeps the protocol gh was given for every host; the server's helper serves HTTPS alone
            var protocol = name.equals("github.com") ? "\"$(gh config get git_protocol 2>/dev/null || echo https)\"" : "https";
            script.append("{ grep -qx ").append(Container.shellQuote(name.replace(".", "\\.") + ":")).append(' ').append(hosts)
                    .append(" 2>/dev/null || gh config set -h ").append(Container.shellQuote(name)).append(" git_protocol ")
                    .append(protocol).append("; }");
        }
        return script.toString();
    }
}
