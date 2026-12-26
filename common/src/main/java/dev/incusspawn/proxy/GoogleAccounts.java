package dev.incusspawn.proxy;

import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.util.Set;

/**
 * Which config makes the proxy keep Google sign-ins on the host (#2443), for everything that has
 * to agree on it: the proxy's route and the bridge DNS block the CLI rewrites.
 *
 * <p>A {@code gemini} account of {@code type: google} holds no key in {@code config.yaml}: its
 * credential is the Google session Antigravity CLI signs in to through the proxy, kept in
 * {@link GoogleSessionStore}. While any such account exists, the hosts below are intercepted
 * for every instance; an instance whose {@code gemini} account is an API key only ever gets the relay.
 */
public final class GoogleAccounts {

    /** The credential namespace whose accounts may be {@code type: google}. */
    public static final String NAMESPACE = "gemini";
    /** The account type: a Google sign-in held on the host. */
    public static final String TYPE = "google";
    /** Google's token endpoint: the sign-in's code exchange, refreshes and revocations. */
    public static final String TOKEN = "oauth2.googleapis.com";
    /** Where Antigravity CLI asks who signed in ({@code GET /oauth2/v2/userinfo}). */
    public static final String USERINFO = "www.googleapis.com";
    /** Google's Security Token Service: Workforce Identity sign-ins exchange their code here (#2715). */
    public static final String STS = "sts.googleapis.com";
    /** The Code Assist backend Antigravity CLI's personal plans use. */
    public static final String BACKEND = "daily-cloudcode-pa.googleapis.com";
    /** The production Code Assist host, which Gemini CLI uses and agy may fall back to. */
    public static final String BACKEND_PROD = "cloudcode-pa.googleapis.com";
    /**
     * Where Antigravity CLI looks up business plans while it signs in. The session's token never goes
     * there: intercepted so that a look-alike sent to it, which carries the instance's proof, is
     * refused by the proxy rather than reaching Google (#3805).
     */
    public static final String BUSINESS = "businessaicode.googleapis.com";
    /**
     * The hosts the proxy intercepts while any such account exists, for every instance.
     * {@code accounts.google.com} is left out on purpose: intercepting it would open it to every
     * {@code --proxy-only} instance, for a deprecated token endpoint (design/proxy.md, #2715).
     */
    public static final Set<String> DOMAINS = Set.of(TOKEN, USERINFO, STS, BACKEND, BACKEND_PROD, BUSINESS);
    /** The hosts a proven request is relayed to with the session's token. */
    public static final Set<String> BACKENDS = Set.of(BACKEND, BACKEND_PROD);

    /** The OAuth client id agy signed in with before 1.5.30, public in every sign-in URL it printed. */
    public static final String LEGACY_CLIENT_ID = "1071006060591-tmhssin2h21lcre235vtolojh4g403ep.apps.googleusercontent.com";
    /** The OAuth client id of agy's unified sign-in, since 1.5.30 (#3805). */
    public static final String UNIFIED_CLIENT_ID = "884354919052-36trc1jjb3tguiac32ov6cod268c5blh.apps.googleusercontent.com";

    private GoogleAccounts() {}

    /** Whether {@code account}, a {@code gemini} account's node, is a Google sign-in. */
    public static boolean isGoogle(JqValue account) {
        return account != null && TYPE.equals(account.pathText("type", ""));
    }

    /** Whether {@code tree} configures any {@code gemini} account of {@code type: google}. */
    public static boolean enabledBy(JqValue tree) {
        return googleAccounts(tree).length > 0;
    }

    /** The names of every {@code gemini} account of {@code type: google} in {@code tree}, in file order. */
    public static String[] googleAccounts(JqValue tree) {
        if (tree == null || !(tree.path(NAMESPACE).path("accounts") instanceof JqObject accounts)) return new String[0];
        var names = new java.util.ArrayList<String>();
        accounts.forEach((name, account) -> { if (isGoogle(account)) names.add(name); });
        return names.toArray(String[]::new);
    }

    /** Whether the {@code gemini} account {@code name} in {@code tree} is a Google sign-in. */
    public static boolean isGoogleAccount(JqValue tree, String name) {
        return tree != null && name != null && !name.isBlank()
                && isGoogle(tree.path(NAMESPACE).path("accounts").path(name));
    }
}
