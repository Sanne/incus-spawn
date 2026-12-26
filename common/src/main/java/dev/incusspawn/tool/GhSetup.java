package dev.incusspawn.tool;

import dev.incusspawn.config.EnvEntry;
import dev.incusspawn.config.AccountResolver;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusException;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.incus.Container.shellQuote;

public class GhSetup implements ToolSetup {

    /** Config namespace, matching the {@code config-namespace} declared in {@link #proxy()}. */
    public static final String NAMESPACE = "github";

    private static final String PLACEHOLDER_TOKEN = "gho_placeholder";
    private static final long[] DEFAULT_RETRY_DELAYS_MS = {500, 500, 500, 500};
    long[] retryDelaysMs = DEFAULT_RETRY_DELAYS_MS;

    @Override
    public String name() {
        return "gh";
    }

    @Override
    public String description() {
        return "GitHub — a token for Git and gh";
    }

    private static final ToolDef.ProxyDef PROXY = buildProxy();
    private static final dev.incusspawn.config.AccountShape ACCOUNT_SHAPE =
            dev.incusspawn.config.AccountShape.declared(List.of("token"), List.of("token", "email", "name"));

    @Override
    public ToolDef.ProxyDef proxy() {
        return PROXY;
    }

    private static ToolDef.ProxyDef buildProxy() {
        var token = new ToolDef.ConfigEntry();
        token.setConfigPath("token");
        token.setDescription("GitHub personal access token");
        token.setSecret(true);

        var basicAuth = new ToolDef.AuthDef();
        basicAuth.setDomains(List.of("github.com"));
        basicAuth.setType("basic");
        basicAuth.setUsername("x-access-token");
        basicAuth.setPassword("${token}");

        var bearerAuth = new ToolDef.AuthDef();
        bearerAuth.setDomains(List.of("*.github.com", "*.githubusercontent.com"));
        bearerAuth.setType("bearer");
        bearerAuth.setToken("${token}");

        var proxy = new ToolDef.ProxyDef();
        proxy.setConfigNamespace(NAMESPACE);
        proxy.setConfiguration(Map.of("token", token));
        proxy.setAuth(List.of(basicAuth, bearerAuth));
        proxy.setPlaceholders(List.of(new ToolDef.PlaceholderDef("GH_TOKEN", "gho_")));
        return proxy;
    }

    @Override
    public List<String> packages() {
        return List.of("gh");
    }

    /**
     * The commit email and name belong to an identity as much as the token does, so they move
     * into the account with it. They are not proxy entries -- nothing injects them -- so they
     * have to be named.
     */
    @Override
    public dev.incusspawn.config.AccountShape accountShape() {
        return ACCOUNT_SHAPE;
    }

    /** The configured identity, when the account names one: which identity it is, without the token. */
    @Override
    public String describeAccount(SpawnConfig config, String accountName) {
        var name = AccountResolver.value(config, NAMESPACE, accountName, "name");
        var email = AccountResolver.value(config, NAMESPACE, accountName, "email");
        var hasName = name != null && !name.isBlank();
        var hasEmail = email != null && !email.isBlank();
        if (!hasName && !hasEmail) return "";
        if (hasName && hasEmail) return "commits as " + name + " <" + email + ">";
        return hasName ? "commits as " + name : "commits as " + email;
    }

    /**
     * The account name plus a fingerprint of what the identity is derived from:
     * {@code user.name} and {@code user.email} come from whoever the token belongs to (and the
     * configured email and name, when set), so any change of account is a change of identity --
     * unlike Claude, where two accounts of the same auth mode leave the image identical.
     *
     * <p>The name alone is not enough: replacing an account's token with another user's keeps
     * the name, and the instance would go on committing as the previous user while pushing as
     * the new one (#281). The fingerprint is a truncated hash, never the token.
     *
     * <p>The configured name is included only when non-blank, so an account with no name
     * configured keeps the same fingerprint it had before this field was added.
     */
    @Override
    public String bakedAccountIdentity(SpawnConfig config, String accountName) {
        var account = AccountResolver.effectiveAccount(config, NAMESPACE, accountName);
        if (account.isEmpty()) return "";
        // Whoever the parent instance's account is: a move to or from it re-derives the identity
        if (AccountResolver.INHERIT.equals(account)) return account;
        var token = AccountResolver.value(config, NAMESPACE, account, "token");
        // Nothing to derive an identity from, so nothing is baked: an account with no token --
        // a flat config holding only an email presents as one -- leaves a build without a
        // [user], and claiming its name here would make every use try, and fail, to re-derive.
        if (token.isBlank()) return "";
        var email = AccountResolver.value(config, NAMESPACE, account, "email");
        var name = AccountResolver.value(config, NAMESPACE, account, "name");
        var material = token + "\0" + email + (name.isBlank() ? "" : "\0" + name);
        return account + IDENTITY_FINGERPRINT_SEPARATOR + fingerprint(material);
    }

    private static final String IDENTITY_FINGERPRINT_SEPARATOR = "#";
    private static final int IDENTITY_FINGERPRINT_LENGTH = 12;
    private static final Pattern IDENTITY_FINGERPRINT = Pattern.compile(Pattern.quote(IDENTITY_FINGERPRINT_SEPARATOR) + "[0-9a-f]{" + IDENTITY_FINGERPRINT_LENGTH + "}");

    /** The fingerprint carries over: the credential it describes is the same one, renamed. */
    @Override
    public String renameBakedIdentity(String baked, String from, String to) {
        if (baked.equals(from)) return to;
        var rest = baked.startsWith(from) ? baked.substring(from.length()) : "";
        return IDENTITY_FINGERPRINT.matcher(rest).matches()
                ? to + rest : null;
    }

    private static String fingerprint(String material) {
        try {
            var digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(material.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest).substring(0, IDENTITY_FINGERPRINT_LENGTH);
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public boolean canRebakeForAccount() { return true; }

    /**
     * Re-derive the git identity for a different account.
     *
     * <p>Clearing first is the whole mechanism: {@link #configureGitIdentity} skips when an
     * identity is already present, so without this the instance would keep committing as the
     * account it was branched from while pushing with the new one's token. The lookup itself
     * needs no account argument beyond the config read -- {@code gh api user} goes through the
     * proxy, which already knows which account this instance uses.
     */
    @Override
    public String rebakeForAccount(Container container, String accountName) {
        // Every build stamps an identity for every namespace, so instances without gh carry
        // one too; there, no git identity was derived and there is nothing to bring in line.
        if (!container.sh("command -v gh").success()) return null;
        var config = SpawnConfig.load();
        // Resolve before overwriting. Clearing first and then failing -- no network, a revoked
        // token, gh missing -- would leave the instance with no author at all, which is worse
        // than the stale one it had: every commit made before the next successful attempt would
        // be unattributed rather than merely attributed to the previous account.
        GitIdentity identity;
        try {
            identity = resolveIdentity(container, config, accountName, true);
        } catch (RuntimeException e) {
            // A guest that did not even answer the kill would hold the removal too, and the next
            // start tries again; one that answered it (GitHub slow, say) gets the removal (#343)
            if (!(e instanceof dev.incusspawn.incus.ExecTimeLimitException held) || held.finished()) {
                removeLoginRemotes(container, e);
            }
            throw e;
        }
        // Written before the login lookup: an identity config.yaml fixes needs no GitHub answer (#2396)
        gitConfig(container, "user.name", identity.name());
        gitConfig(container, "user.email", identity.email());
        // A remote naming {github.login} follows the account, so it never names another's fork (#343).
        // The identity's lookup already asked GitHub for the login, so the fill alone reads the record.
        if (identity.login() != null) {
            fillLoginRemotes(container, identity.login());
        } else if (dev.incusspawn.git.RepoRemotes.hasRecord(container)) {
            // config.yaml fixes both name and email, so GitHub is asked for the login alone. The
            // identity needs no answer (#2396), so a lookup that fails leaves the placeholder and warns.
            String login = null;
            try {
                login = githubLogin(container, config, accountName);
            } catch (dev.incusspawn.incus.ExecTimeLimitException held) {
                // Not GitHub's answer: left unstamped, so the next start asks again. A guest that
                // answered the kill still loses the previous account's login remotes (#343)
                if (held.finished()) {
                    try {
                        fillLoginRemotes(container, null);
                    } catch (RuntimeException fill) {
                        // The lookup's timeout is the one to report
                        held.addSuppressed(fill);
                    }
                }
                throw held;
            } catch (IncusException e) {
                dev.incusspawn.Warnings.warn(format("Could not read the GitHub account's login, so the remotes whose URL names it"
                        + " keep " + dev.incusspawn.git.RepoRemotes.LOGIN + ": %s", line(e.getMessage())));
            }
            fillLoginRemotes(container, login);
        }
        // Git reads its config for every commit, so nothing running needs restarting
        return null;
    }

    /**
     * Fill the remotes from {@code login}. A remote that cannot be set (a recorded clone that is no
     * longer a Git work tree, say) warns, as the build does, rather than failing the re-point: the
     * identity is already written, and a failure would leave the stamp stale, so every later start
     * would re-derive and fail again.
     */
    private static void fillLoginRemotes(Container container, String login) {
        try {
            dev.incusspawn.git.RepoRemotes.fill(container, login);
        } catch (dev.incusspawn.incus.ExecTimeLimitException held) {
            // A guest that held it: left unstamped, so the next start fills them again
            throw held;
        } catch (IncusException e) {
            dev.incusspawn.Warnings.warn(format("Could not set the remotes whose URL names the GitHub account's login: %s",
                    line(e.getMessage())));
        }
    }

    /** No login for the new account, so no remote may go on naming the previous one's fork (#343). */
    private static void removeLoginRemotes(Container container, RuntimeException cause) {
        try {
            if (dev.incusspawn.git.RepoRemotes.hasRecord(container)) dev.incusspawn.git.RepoRemotes.fill(container, null);
        } catch (RuntimeException removal) {
            cause.addSuppressed(removal);
        }
    }

    @Override
    public List<EnvEntry> envEntries(java.util.Map<String, String> resolvedParams) {
        return List.of(EnvEntry.set("GH_TOKEN", PLACEHOLDER_TOKEN));
    }

    @Override
    public void install(Container c, java.util.Map<String, String> resolvedParams) {
        install(c, resolvedParams, java.util.Map.of());
    }

    @Override
    public void install(Container c, java.util.Map<String, String> resolvedParams,
                        java.util.Map<String, String> accountSelection) {
        // Loaded once and threaded down: every lookup below used to re-read and re-serialize
        // config.yaml, so a single install parsed it three times over.
        var config = SpawnConfig.load();
        configureGit(c, config,
                AccountResolver.effectiveAccount(config, NAMESPACE, accountSelection.get(NAMESPACE)));
    }

    @Override
    public String unbakedIdentityWarning(SpawnConfig config, String accountName) {
        // Commits then have the git-identity of config.yaml as their author, which the build names
        // (AgentGitIdentity, #2410); a wrong section is warned about there, not twice
        return config.gitIdentity(warning -> {}) != null ? null : unbakedIdentityWarning(accountName);
    }

    /**
     * A template built before a GitHub token was configured used to get no {@code [user]},
     * silently, and every branch committed without an author. The build now says so, and stamps
     * {@link dev.incusspawn.incus.Metadata#ACCOUNT_IDENTITY_NONE}, which is what makes the last
     * sentence true.
     */
    @Override
    public String unbakedIdentityWarning(String accountName) {
        var add = "'isx account add " + NAMESPACE + "'";
        var why = accountName == null || accountName.isBlank()
                ? "isx takes the author's name and email from a GitHub account, and you have not set one up.\n"
                        + add + " sets one up."
                : "isx takes the author's name and email from the GitHub account '" + accountName
                        + "', which this template uses, and it does not have a token.\n"
                        + add + " adds one, or the template can use another account.";
        // git-identity: is written by a build alone, so it reaches a branch only once the template is rebuilt
        return "Commits made in this template will not have an author.\n" + why
                + "\nAfter that, each branch of it gets the author the next time isx branches it, opens a shell"
                + " in it or runs a command in it.\nOr git-identity: in config.yaml names an author, which the"
                + " template's next build gives it and the branches made after.";
    }

    private void configureGit(Container c, SpawnConfig config, String accountName) {
        c.runQuiet("Could not configure GitHub credentials for Git", "sh", "-c", GitHubGitCredential.INSTALL_SCRIPT);
        boolean existingConfig = c.sh("test -f /home/agentuser/.gitconfig").success();
        configureGitIdentity(c, config, accountName);
        if (!existingConfig) {
            configureGitDefaults(c);
        }
    }

    /**
     * Resolve the git identity from whichever GitHub account applies and write it into
     * {@code .gitconfig}.
     *
     * <p>The identity is derived by asking the API who the token belongs to, through the proxy
     * -- so it follows the account the caller is pinned to without this code knowing which one
     * that is. Skipped when an identity is already present, which is what makes it cheap to
     * call again at branch time; {@link #rebakeForAccount} is how a re-point forces a refresh.
     * Writing nothing -- no token to derive from -- is what the build's
     * {@link #lacksBakedIdentity} check then finds, warns about and stamps.
     */
    void configureGitIdentity(Container c, SpawnConfig config, String accountName) {
        boolean hasName = gitConfigGet(c, "user.name");
        boolean hasEmail = gitConfigGet(c, "user.email");
        if (hasName && hasEmail) {
            return;
        }

        var identity = resolveIdentity(c, config, accountName, false);
        if (identity == null) return;
        var writes = new java.util.ArrayList<String>(2);
        if (!hasName) writes.add(gitConfigCommand("user.name", identity.name()));
        if (!hasEmail) writes.add(gitConfigCommand("user.email", identity.email()));
        c.shAsUser("agentuser", String.join(" && ", writes))
                .assertSuccess("Failed to set git config identity");
    }

    /**
     * Whether gh is in the image and {@code .gitconfig} has no {@code user.name} or no
     * {@code user.email}: one guest exec, which is what the build's stamp and an older template's
     * first reconcile are decided by, rather than by what config.yaml held at the time.
     */
    @Override
    public boolean lacksBakedIdentity(Container container) {
        return !container.shAsUser("agentuser", "! command -v gh >/dev/null"
                + " || { git config --global --get user.name && git config --global --get user.email; } >/dev/null")
                .success();
    }

    /**
     * {@code GH_TOKEN} as a login shell in the instance has it, for a command run from the host:
     * the token of this start once it has one, which changes on every start (#1108), and the
     * build-time placeholder in a build, which has none. A token fixed here would be refused by
     * a proxy that checks it.
     */
    static final String LOGIN_TOKEN = loginToken("/etc/profile");

    static String loginToken(String profile) {
        // Guarded: a '.' of a missing file ends a POSIX shell, and with it the printf. The
        // fallback is outside the shell that sources the profile, which a profile script that
        // exits or fails a special builtin ends early: that leaves the placeholder, never nothing
        return "GH_TOKEN=\"$(t=$({ [ -r " + profile + " ] && . " + profile + "; } </dev/null >/dev/null 2>&1;"
                + " printf %s \"$GH_TOKEN\"); printf %s \"${t:-" + PLACEHOLDER_TOKEN + "}\")\"";
    }

    /**
     * The git identity behind a GitHub account, as the API reports it. {@code login} is what GitHub
     * reported, or null when config.yaml fixed both name and email and GitHub was not asked.
     */
    record GitIdentity(String name, String email, String login) {}

    /**
     * Ask the API who this account's token belongs to.
     *
     * <p>The request carries only the instance's placeholder token: it goes through the MITM proxy, which
     * substitutes the real one for whichever account the caller is pinned to. That is why
     * neither this method nor its callers need the credential itself.
     *
     * @param required when true, a failure throws rather than returning null -- a build must not
     *     produce a template with no identity, and a re-point must not overwrite a good identity
     *     with nothing
     */
    private GitIdentity resolveIdentity(Container c, SpawnConfig config,
                                        String accountName, boolean required) {
        // Both configured: nothing the API says is used, so a lookup that fails (rate limit, no
        // network, no token) must not fail the build or a re-point (#2396)
        var fixedName = AccountResolver.value(config, NAMESPACE, accountName, "name");
        var fixedEmail = AccountResolver.value(config, NAMESPACE, accountName, "email");
        if (!fixedName.isBlank() && !fixedEmail.isBlank()) {
            return new GitIdentity(fixedName, fixedEmail, null);
        }
        var command = LOGIN_TOKEN + " gh api user --jq '[.login, .name, .email] | @tsv'";
        var tokenConfigured = !AccountResolver.value(config, NAMESPACE, accountName, "token").isBlank();
        var result = c.sh(command);
        if (tokenConfigured) {
            for (int attempt = 0; attempt < retryDelaysMs.length
                    && (!result.success() || result.stdout().isBlank()); attempt++) {
                try {
                    Thread.sleep(retryDelaysMs[attempt]);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IncusException("Interrupted while determining git identity from GitHub", e);
                }
                result = c.sh(command);
            }
        }
        if (!result.success() || result.stdout().isBlank()) {
            var detail = result.stderr().showsNothing() ? "" : " (" + result.stderr() + ")";
            if (required || tokenConfigured) {
                throw new IncusException("Could not determine git identity from GitHub" + detail);
            }
            return null;
        }

        var parts = result.stdout().forParsing().lines().findFirst().orElse("").split("\t", -1);
        if (parts[0].isEmpty()) {
            // With a token configured this is a failed lookup like any other, and fails the build:
            // returning null would leave the template without an author and claiming nothing.
            if (required || tokenConfigured) throw new IncusException("GitHub reported no login for this account");
            return null;
        }

        var login = parts[0];
        var configName = AccountResolver.value(config, NAMESPACE, accountName, "name");
        var name = !configName.isBlank() ? configName
                : parts.length >= 2 && !parts[1].isEmpty() ? parts[1] : login;

        var configEmail = AccountResolver.value(config, NAMESPACE, accountName, "email");
        var email = configEmail.isBlank() ? null : configEmail;
        boolean publicEmailHidden = parts.length < 3 || parts[2].isEmpty();
        if (email == null) {
            email = findEmailFromApi(c, publicEmailHidden);
        }
        if (email == null && !publicEmailHidden) {
            email = parts[2];
        }
        if (email == null) {
            email = login + "@users.noreply.github.com";
        }
        return new GitIdentity(name, email, dev.incusspawn.git.RepoRemotes.validLogin(login) ? login : null);
    }

    /**
     * The login of the instance's GitHub account, as the API reports it through the proxy, for the
     * remotes that name {@code {github.login}} (#343). Null when there is none to ask about: an
     * account with no token, unless it is {@code inherit}, whose parent may hold one. A lookup
     * that fails for an account with a token throws, as {@link #resolveIdentity} does.
     */
    public String githubLogin(Container c, SpawnConfig config, String accountName) {
        var account = AccountResolver.effectiveAccount(config, NAMESPACE, accountName);
        var inherit = AccountResolver.INHERIT.equals(account);
        var tokenConfigured = !account.isEmpty() && !inherit
                && !AccountResolver.value(config, NAMESPACE, account, "token").isBlank();
        if (!tokenConfigured && !inherit) return null;
        var command = LOGIN_TOKEN + " gh api user --jq .login";
        var result = c.sh(command);
        for (int attempt = 0; tokenConfigured && attempt < retryDelaysMs.length
                && (!result.success() || result.stdout().isBlank()); attempt++) {
            try {
                Thread.sleep(retryDelaysMs[attempt]);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IncusException("Interrupted while asking GitHub for the account's login", e);
            }
            result = c.sh(command);
        }
        var login = result.success() ? result.stdout().forParsing().strip() : "";
        if (dev.incusspawn.git.RepoRemotes.validLogin(login)) return login;
        if (!tokenConfigured) return null;
        var detail = result.stderr().showsNothing() ? "" : " (" + result.stderr() + ")";
        throw new IncusException("Could not ask GitHub for the account's login" + detail);
    }

    private static final String JQ_NOREPLY = "([.[] | select(.verified and (.email | endswith(\"@users.noreply.github.com\"))) | .email] | first)";
    private static final String JQ_PRIMARY = "([.[] | select(.primary and .verified) | .email] | first)";
    private static final String JQ_ANY_VERIFIED = "([.[] | select(.verified) | .email] | first)";

    private String findEmailFromApi(Container c, boolean preferNoreply) {
        String jq = preferNoreply
                ? JQ_NOREPLY + " // " + JQ_PRIMARY + " // " + JQ_ANY_VERIFIED
                : JQ_PRIMARY + " // " + JQ_ANY_VERIFIED;
        var result = c.sh(LOGIN_TOKEN + " gh api user/emails --jq '" + jq + "'");
        if (!result.success() || result.stdout().isBlank() || result.stdout().forParsing().strip().equals("null")) {
            return null;
        }
        return result.stdout().forParsing().strip();
    }

    /** What every agentuser's Git is given, in the one exec that sets them all. */
    private static final java.util.SequencedMap<String, String> GIT_DEFAULTS = new java.util.LinkedHashMap<>();
    static {
        GIT_DEFAULTS.put("push.default", "current");
        GIT_DEFAULTS.put("pull.ff", "only");
        GIT_DEFAULTS.put("init.defaultBranch", "main");
        GIT_DEFAULTS.put("alias.st", "status");
        GIT_DEFAULTS.put("alias.co", "checkout");
        GIT_DEFAULTS.put("alias.br", "branch --sort=committerdate");
        GIT_DEFAULTS.put("alias.l", "log --pretty=oneline --decorate --abbrev-commit");
        GIT_DEFAULTS.put("alias.uncommit", "reset --soft HEAD^");
        GIT_DEFAULTS.put("alias.fix", "commit --amend --no-edit");
    }

    private void configureGitDefaults(Container c) {
        c.shAsUser("agentuser", String.join(" && ", GIT_DEFAULTS.entrySet().stream()
                        .map(e -> gitConfigCommand(e.getKey(), e.getValue())).toList()))
                .assertSuccess("Failed to set the default git config");
    }

    private boolean gitConfigGet(Container c, String key) {
        return c.shAsUser("agentuser", "git config --global --get " + shellQuote(key)).success();
    }

    private void gitConfig(Container c, String key, String value) {
        c.shAsUser("agentuser", gitConfigCommand(key, value)).assertSuccess("Failed to set git config " + key);
    }

    private static String gitConfigCommand(String key, String value) {
        return "git config --global " + shellQuote(key) + " " + shellQuote(value);
    }
}
