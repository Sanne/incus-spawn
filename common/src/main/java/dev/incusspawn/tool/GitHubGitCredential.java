package dev.incusspawn.tool;

import dev.incusspawn.incus.Container;
import dev.incusspawn.proxy.InstanceSecret;

/** Presents the guest's GitHub proof to Git, which does not read GH_TOKEN itself (#1420). */
public final class GitHubGitCredential {
    private GitHubGitCredential() {}

    /**
     * Git appends get/store/erase to this shell helper. Read the current delivery on every get,
     * including from a non-login process or an old shell after a proof reset. Sourcing the
     * delivery preserves an explicitly supplied token, just as the login profile does.
     * No credential is stored in Git's configuration or persisted by store/erase.
     */
    static final String HELPER = helper("isx_github_credential", "github.com", "GH_TOKEN");

    /**
     * Root installs a URL-scoped default without touching the user's .gitconfig or other
     * helpers. Replace only our own entry, so retries and upgrades do not accumulate helpers.
     * A template may explicitly reset the helper list in its own Git configuration.
     */
    public static final String INSTALL_SCRIPT = "if command -v git >/dev/null 2>&1; then "
            + "git config --system --replace-all credential.https://github.com.helper "
            + Container.shellQuote(HELPER) + " '^!isx_github_credential'; fi";

    /** The helper function {@link #enterpriseInstallScript} installs, by which it finds its own entries again. */
    static final String ENTERPRISE_FUNCTION = "isx_github_enterprise_credential";

    /**
     * The helper for the GitHub Enterprise Server at {@code host}, presenting the proof in
     * {@code GH_ENTERPRISE_TOKEN} (#2835). {@code host} is a host name the proxy serves, which
     * {@link GhEnterpriseSetup} checked, so it holds nothing a shell pattern reads specially.
     */
    static String enterpriseHelper(String host) {
        return helper(ENTERPRISE_FUNCTION, host, GhEnterpriseSetup.TOKEN_ENV);
    }

    /**
     * Shell that scopes the enterprise helper to {@code https://<host>} alone, or to no server
     * when {@code host} is null: every entry an earlier build or account installed for another
     * host is removed first, so the helper never presents the proof to a server the account no
     * longer names.
     */
    static String enterpriseInstallScript(String host) {
        var remove = "for k in $(git config --system --name-only --get-regexp '^credential\\..*\\.helper$' '^!"
                + ENTERPRISE_FUNCTION + "'); do git config --system --unset-all \"$k\" '^!" + ENTERPRISE_FUNCTION + "' || :; done";
        var add = host == null ? "" : "; git config --system --replace-all "
                + Container.shellQuote("credential.https://" + host + ".helper") + " "
                + Container.shellQuote(enterpriseHelper(host)) + " '^!" + ENTERPRISE_FUNCTION + "'";
        return "if command -v git >/dev/null 2>&1; then " + remove + add + "; fi";
    }

    private static String helper(String function, String host, String variable) {
        return "!" + function + "() { "
                + "[ \"$1\" = get ] || return 0; "
                + "protocol= host=; while IFS= read -r line && [ -n \"$line\" ]; do "
                + "case \"$line\" in protocol=*) protocol=${line#protocol=} ;; host=*) host=${line#host=} ;; esac; done; "
                + "[ \"$protocol\" = https ] || return 0; "
                + "case \"$host\" in " + host + "|" + host + ":443) ;; *) return 0 ;; esac; "
                + variable + "=${" + variable + ":-gho_placeholder}; "
                + "if [ -r " + InstanceSecret.PROOFS_PATH + " ]; then . " + InstanceSecret.PROOFS_PATH + "; fi; "
                + "case \"$" + variable + "\" in ''|gho_placeholder*) return 0 ;; esac; "
                + "printf '%s\\n' username=x-access-token \"password=$" + variable + "\"; "
                + "}; " + function;
    }
}
