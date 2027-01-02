package dev.incusspawn.proxy;

import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tool.GitHubGitCredential;
import dev.incusspawn.tool.PiSetup;
import dev.incusspawn.tool.ToolDef;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A random secret each instance is given at every start, so that a service on the host can
 * identify a caller by <em>address and secret together</em> (#934).
 *
 * <p>The source address stays the identity the proxy relies on, made trustworthy by
 * {@code security.ipv4_filtering}; the secret is a second layer on top of it, never an
 * alternative. It keeps an identity from passing on address reuse or on a misconfigured filter,
 * and gives a host-side service something another instance on the bridge cannot present. Since
 * it is only ever accepted from its bound address, a leaked secret is useless on its own: it is a
 * plain random string with no rotation protocol beyond "every start makes a new one".
 *
 * <p>Except on macOS, where the address identifies nothing (every container arrives from the VM's),
 * so there the proxy accepts the secret alone from a caller whose address is no instance (#1583,
 * {@link InstanceRegistry#identify(String, String, boolean)}).
 *
 * <h3>Where it lives</h3>
 * <ul>
 *   <li>Host side, only its SHA-256 is kept, as {@link Metadata#INSTANCE_SECRET_SHA256} -- read
 *       by {@link InstanceRegistry} in the listing it already makes. The guest can read its own
 *       {@code user.*} keys through {@code /dev/incus}, so the secret itself never goes there.</li>
 *   <li>In the guest, at {@link #GUEST_PATH}, owned by root and readable by the instance user's
 *       group only. {@code /run} is a tmpfs: any reboot, including one isx did not do, leaves
 *       the box without a secret, which fails closed, until isx starts it again or the next
 *       {@code isx shell} notices the reboot and gives it one (#1024). The login
 *       profile exports {@link #FILE_ENV_VAR} pointing at it; the value is not exported, so it
 *       does not travel in the environment of every process or show up in an {@code env} dump.</li>
 *   <li>Never usable from an image: build secrets are revoked and removed before publication,
 *       and a branch is given its own before its
 *       first start, replacing whatever hash its source carried.</li>
 *   <li>Beside it, at {@link #PROOFS_PATH}, the proof tokens derived from the separate stable credential seed ({@link ProofToken}),
 *       which the login profile does export: they take the place of the tools' placeholders.</li>
 * </ul>
 *
 * <p>A caller presents it in {@link #HEADER}; {@link InstanceRegistry#identify} checks it.
 */
public final class InstanceSecret {
    private static final Pattern HEX_64 = Pattern.compile("[0-9a-f]{64}");

    private static final String GUEST_DIR = "/run/isx";
    /** Where the guest finds its secret. */
    public static final String GUEST_PATH = GUEST_DIR + "/instance-secret";
    /** Exported by the guest's login profile, naming {@link #GUEST_PATH}. */
    public static final String FILE_ENV_VAR = "ISX_INSTANCE_SECRET_FILE";
    /** The request header a caller presents the secret in. */
    public static final String HEADER = "X-Isx-Instance-Secret";

    /** The exec environment variable {@link #GUEST_SCRIPT} takes the secret from. */
    public static final String DELIVERY_ENV = "ISX_INSTANCE_SECRET";
    /** The exec environment variable {@link #GUEST_SCRIPT} takes this start's proof exports from. */
    public static final String PROOFS_DELIVERY_ENV = "ISX_PROOF_TOKENS";
    public static final String GENERATION_ENV = "ISX_PROOF_GENERATION";
    /**
     * Where the guest keeps this start's proof exports ({@link ProofToken}), for its login
     * profile to source. In {@code /run} with the secret, so no image or copy carries them.
     */
    public static final String PROOFS_PATH = GUEST_DIR + "/proof-tokens";
    /** The exec environment variable {@link #GUEST_SCRIPT} takes the ChatGPT session's guest content from. */
    public static final String CHATGPT_DELIVERY_ENV = "ISX_CHATGPT_AUTH";
    /**
     * Where the guest keeps this start's ChatGPT session placeholders, for the login profile
     * to write Codex's {@code auth.json} from. In {@code /run} with the secret: no image or
     * copy carries them, and they are proofs, good only while this secret is the instance's.
     */
    public static final String CHATGPT_GUEST_PATH = GUEST_DIR + "/chatgpt-auth";
    /** Written after {@code isx-zz-codex-auth.sh}, so a ChatGPT session's file wins over the API-key one. */
    public static final String CHATGPT_PROFILE_PATH = "/etc/profile.d/isx-zz-codex-chatgpt.sh";
    static final String PI_PROFILE_PATH = "/etc/profile.d/isx-zz-pi-chatgpt.sh";
    /** Sourced after {@code isx-env.sh}, whose static placeholders the proofs replace. */
    static final String PROFILE_PATH = "/etc/profile.d/isx-instance-secret.sh";
    static final String RUN_IS_TMPFS = "grep -qs '^[^ ]* /run tmpfs ' /proc/mounts";
    private static final int BYTES = 32;

    private InstanceSecret() {}

    /** A new secret: 256 random bits, hex-encoded. */
    public static String generate() {
        var bytes = new byte[BYTES];
        // Not a static field: build-time initialization would put it in the native image heap
        new SecureRandom().nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /**
     * A new secret, its hash put in {@code config} under {@link Metadata#INSTANCE_SECRET_SHA256}
     * for the caller to write with whatever else it records, with a fresh credential grant for a new instance.
     */
    public static Delivery stampInto(Map<String, String> config) {
        return stampInto(config, ProofToken.declared());
    }

    public static Delivery stampInto(Map<String, String> config, List<ProofToken.Placeholder> placeholders) {
        return stampInto(config, placeholders, CredentialProof.fresh());
    }

    public record Delivery(String secret, String proofSecret, String proofGeneration, String chatGptAuth) {
        public Delivery(String secret, String proofSecret) { this(secret, proofSecret, "", ""); }
        public Delivery(String secret, String proofSecret, String proofGeneration) { this(secret, proofSecret, proofGeneration, ""); }
        @Override public String toString() { return "InstanceSecret.Delivery[redacted]"; }
    }

    /** An ordinary start leaves an established proof grant alone; changed declarations require a current locked listing. */
    public static Delivery retainInto(Map<String, String> config, io.hyperfoil.tools.jjq.value.JqValue previous,
                                       CredentialProof.Seed seed, String verifier) {
        var secret = generate();
        config.put(Metadata.INSTANCE_SECRET_SHA256, sha256(secret));
        if (!seed.generation().equals(previous.pathText(Metadata.INSTANCE_PROOF_ID, ""))
                || !verifier.equals(previous.pathText(Metadata.INSTANCE_PROOF_SHA256, ""))) {
            config.put(Metadata.INSTANCE_PROOF_ID, seed.generation());
            config.put(Metadata.INSTANCE_PROOF_SHA256, verifier);
        }
        return new Delivery(secret, seed.secret(), seed.generation());
    }

    public static Delivery stampInto(Map<String, String> config, List<ProofToken.Placeholder> placeholders,
                                      CredentialProof.Seed proof) {
        var secret = generate();
        config.put(Metadata.INSTANCE_SECRET_SHA256, sha256(secret));
        CredentialProof.stampInto(config, proof, placeholders);
        return new Delivery(secret, proof.secret(), proof.generation());
    }

    /** What the host records for {@code secret}. */
    public static String sha256(String secret) {
        return ToolDef.sha256hex(secret);
    }

    /**
     * Whether {@code presented} is the secret {@code recordedSha256} was made from. Constant
     * time in the content, and false for anything missing: an instance with no recorded secret
     * never matches, whatever is presented.
     */
    public static boolean matches(String presented, String recordedSha256) {
        var presentedSha256 = presentedSha256(presented);
        if (presentedSha256 == null || recordedSha256 == null || recordedSha256.isEmpty()) return false;
        return MessageDigest.isEqual(presentedSha256.getBytes(StandardCharsets.US_ASCII),
                recordedSha256.getBytes(StandardCharsets.US_ASCII));
    }

    /** What the host would record for a presented secret, surrounding whitespace aside; null when none is. */
    static String presentedSha256(String presented) {
        return presented == null || presented.isBlank() ? null : sha256(presented.strip());
    }

    /**
     * The login profile that writes Codex's {@code auth.json} from this start's ChatGPT
     * placeholders ({@link #CHATGPT_GUEST_PATH}). POSIX sh, silent, no variables left behind;
     * sorted after {@code isx-zz-codex-auth.sh}, so a ChatGPT session's file replaces the
     * API-key one isx may also have written, and never the user's own {@code codex login}:
     * only a file that is absent, holds a placeholder, or holds an earlier delivery's proofs, and
     * never one already holding this delivery's refresh token, which Codex may have refreshed.
     */
    public static final String CHATGPT_PROFILE_SCRIPT = "# Written by isx: a ChatGPT session's placeholders, renewed on every start (#1332)\n"
            + "isx_src=${ISX_CHATGPT_AUTH_FILE:-" + CHATGPT_GUEST_PATH + "}\n"
            + "if [ -r \"$isx_src\" ]; then\n"
            + "  isx_auth=$HOME/.codex/auth.json\n"
            + "  mkdir -p \"$HOME/.codex\" 2>/dev/null\n"
            // A file that already holds this delivery's refresh token is this start's session,
            // perhaps refreshed by Codex since: writing the delivery again would hand Codex back
            // the start's access token and its expiry, and swap the file under a running Codex
            + "  isx_rt=$(sed -n 's/.*\"refresh_token\": *\"\\([^\"]*\\)\".*/\\1/p' \"$isx_src\" 2>/dev/null)\n"
            + "  if [ -n \"$isx_rt\" ] && grep -qF \"\\\"$isx_rt\\\"\" \"$isx_auth\" 2>/dev/null; then\n"
            + "    :\n"
            + "  elif [ ! -f \"$isx_auth\" ] || grep -q 'isx_' \"$isx_auth\" 2>/dev/null || grep -qF '\"OPENAI_API_KEY\": \"sk-placeholder\"' \"$isx_auth\" 2>/dev/null; then\n"
            + "    (umask 077 && cat \"$isx_src\" > \"$isx_auth.isx-$$\" 2>/dev/null) \\\n"
            + "      && mv -f \"$isx_auth.isx-$$\" \"$isx_auth\" 2>/dev/null\n"
            + "    rm -f \"$isx_auth.isx-$$\" 2>/dev/null\n"
            + "  fi\n"
            + "  # The build's config forces API-key login; a ChatGPT session here would be logged out\n"
            + "  # and its auth.json deleted. Only isx's own config is patched, only the forcing line\n"
            + "  # removed: with nothing forced, Codex takes the auth.json it is given\n"
            + "  if [ -f \"$HOME/.codex/config.toml\" ] && [ -w \"$HOME/.codex/config.toml\" ] \\\n"
            + "      && grep -q 'forced_login_method = \"api\"' \"$HOME/.codex/config.toml\" 2>/dev/null \\\n"
            + "      && grep -q 'Running unconstrained in isx' \"$HOME/.codex/config.toml\" 2>/dev/null; then\n"
            // -i with its suffix attached is the one form GNU and BSD sed both read, and the test
            // runs this script on a macOS host too
            + "    sed -i.isx-$$ '/^forced_login_method = \"api\"$/d' \"$HOME/.codex/config.toml\" 2>/dev/null\n"
            + "    rm -f \"$HOME/.codex/config.toml.isx-$$\" 2>/dev/null\n"
            + "  fi\n"
            + "  unset isx_auth isx_rt\n"
            + "fi\n"
            + "unset isx_src\n";

    /**
     * Shell that puts the secret in {@link #guestEnv} in place in a running guest, with this
     * start's proof tokens ({@link ProofToken}) beside it, and the profile lines that name the
     * one and export the other. Idempotent, since it rides in scripts that are retried until
     * they answer. Every step is best-effort: a box left without its secret or its proofs is
     * refused by whatever checks them, which is the safe way for this to fail, and must not stop
     * the start it rides on. The previous proofs go first, so none outlive the secret they were
     * derived from.
     *
     * <p>Both arrive in the exec's environment, never on its command line: any user in the
     * guest can read a process's {@code /proc/<pid>/cmdline}, only its own uid and root its
     * {@code environ}. The script moves them into unexported variables at once, so nothing it
     * runs inherits them, and writes them with the shell's builtin {@code printf}. The proofs are
     * readable by the instance user's group only, like the secret: other users of the guest get
     * neither.
     *
     * <p>A container answers exec as soon as its init runs, possibly before systemd has mounted
     * the tmpfs on /run: a secret written then would land on the rootfs -- hidden by the mount,
     * and carried into copies. The script gives the mount a moment, and skips the write without it.
     *
     * <p>The same exec installs Git's GitHub proof helper, including in older images. Then it
     * brings the Claude Code registration of {@code isx mcp} in line with the
     * instance's {@code mcp-caller} grant ({@link McpClientRegistration}), so every start that
     * delivers a secret reconciles it too. A start that serves a ChatGPT session writes its
     * placeholders and their profile script here too, and one that serves none clears both, so
     * the guest's Codex never keeps a session the host ended (#1332).
     */
    public static final String GUEST_SCRIPT = "isx_secret=$" + DELIVERY_ENV + "; isx_proofs=$" + PROOFS_DELIVERY_ENV
            + "; isx_credential_secret=$" + CredentialProof.DELIVERY_ENV + "; isx_chatgpt=$" + CHATGPT_DELIVERY_ENV
            + "; unset " + DELIVERY_ENV + " " + PROOFS_DELIVERY_ENV + " " + CredentialProof.DELIVERY_ENV + " " + CHATGPT_DELIVERY_ENV + "; "
            + "[ -n \"$isx_secret\" ] && { i=0; until " + RUN_IS_TMPFS + "; do i=$((i+1)); [ $i -ge 60 ] && break; sleep 0.05; done; "
            + RUN_IS_TMPFS + " && install -d -m 755 " + GUEST_DIR
            + " && rm -f " + PROOFS_PATH
            + " && " + writeForInstanceUser("'%s\\n' \"$isx_secret\"", GUEST_PATH)
            + " && " + writeForInstanceUser("'%s\\n' \"$isx_credential_secret\"", CredentialProof.GUEST_PATH)
            + " && " + writeForInstanceUser("'%s' \"$isx_proofs\"", PROOFS_PATH)
            + " && printf '%s' \"$" + GENERATION_ENV + "\" > " + GUEST_DIR + "/proof-generation"
            + " && printf '%s\\n' " + Container.shellQuote("export " + FILE_ENV_VAR + "=" + GUEST_PATH)
            + " " + Container.shellQuote("export " + CredentialProof.FILE_ENV_VAR + "=" + CredentialProof.GUEST_PATH)
            + " " + Container.shellQuote("if [ -r " + PROOFS_PATH + " ]; then . " + PROOFS_PATH + "; fi")
            + " > " + PROFILE_PATH
            + " && " + GitHubGitCredential.INSTALL_SCRIPT
            + " && printf '%s' 4 > " + GUEST_DIR + "/proof-version"
            // The ChatGPT session this start serves, or the end of one an earlier start served:
            // stale placeholders and their profile script go first, so a switched account's
            // API-key rewrite is left alone (#1332)
            + " && rm -f " + CHATGPT_GUEST_PATH + " " + CHATGPT_PROFILE_PATH + " " + PI_PROFILE_PATH
            // Older Pi templates already export the OpenAI placeholder. Install on key starts too,
            // so a switch away from ChatGPT removes the previous start's Pi proofs.
            + " && { if [ -f /home/agentuser/.pi/agent/settings.json ] && grep -qF 'OPENAI_API_KEY=' /etc/profile.d/isx-env.sh; then "
            + "printf '%s' " + Container.shellQuote(PiSetup.CHATGPT_LOGIN) + " > " + PI_PROFILE_PATH + "; fi; }"
            + " && { [ -z \"$isx_chatgpt\" ] || { "
            + writeForInstanceUser("'%s' \"$isx_chatgpt\"", CHATGPT_GUEST_PATH)
            + " && printf '%s\\n' " + Container.shellQuote(CHATGPT_PROFILE_SCRIPT) + " > " + CHATGPT_PROFILE_PATH
            + "; }; }"
            + "; } >/dev/null 2>&1; unset isx_secret isx_proofs isx_credential_secret isx_chatgpt; true\n"
            + McpClientRegistration.GUEST_SCRIPT;

    /**
     * Shell that replaces {@code path} with what {@code printf} prints for {@code printfArgs},
     * root-owned and readable by the instance user's group only, never readable by anyone else
     * on the way.
     */
    private static String writeForInstanceUser(String printfArgs, String path) {
        return "(umask 077 && printf " + printfArgs + " > " + path + ".new)"
                + " && chgrp 1000 " + path + ".new && chmod 440 " + path + ".new"
                + " && mv -f " + path + ".new " + path;
    }

    /** What {@link #GUEST_CHECK} prints for a guest that holds no secret. */
    public static final String MISSING = "isx-instance-secret-missing";

    /**
     * Shell that prints {@link #MISSING} when the guest holds no secret, as after a reboot isx
     * did not do, for a probe that already runs in the guest to ask on the way -- or holds one
     * without its proof tokens ({@link #PROOFS_PATH}): given by an isx that predates them, or a
     * delivery whose proofs write failed. An empty proofs file counts as delivered: no tool
     * declared any. Silent when {@code /run} is no tmpfs: {@link #GUEST_SCRIPT} would not write
     * there, so asking for a new secret on every probe could not help.
     */
    public static final String GUEST_CHECK = RUN_IS_TMPFS + " && { ! [ -s " + GUEST_PATH + " ] || ! [ -e "
            + PROOFS_PATH + " ] || ! [ -s " + CredentialProof.GUEST_PATH + " ] || ! grep -qx 4 " + GUEST_DIR + "/proof-version; } && echo " + MISSING + "; true";

    /** Explicit reset updates credential proofs only; an existing MCP session keeps its boot secret. */
    public static final String RESET_PROOFS_SCRIPT = "isx_credential_secret=$" + CredentialProof.DELIVERY_ENV
            + "; isx_proofs=$" + PROOFS_DELIVERY_ENV
            + "; unset " + CredentialProof.DELIVERY_ENV + " " + PROOFS_DELIVERY_ENV + "; "
            + RUN_IS_TMPFS + " && install -d -m 755 " + GUEST_DIR
            + " && " + writeForInstanceUser("'%s\\n' \"$isx_credential_secret\"", CredentialProof.GUEST_PATH)
            + " && " + writeForInstanceUser("'%s' \"$isx_proofs\"", PROOFS_PATH)
            + " && printf '%s' \"$" + GENERATION_ENV + "\" > " + GUEST_DIR + "/proof-generation"
            + " && printf '%s\\n' " + Container.shellQuote("export " + FILE_ENV_VAR + "=" + GUEST_PATH)
            + " " + Container.shellQuote("export " + CredentialProof.FILE_ENV_VAR + "=" + CredentialProof.GUEST_PATH)
            + " " + Container.shellQuote("if [ -r " + PROOFS_PATH + " ]; then . " + PROOFS_PATH + "; fi")
            + " > " + PROFILE_PATH
            + " && " + GitHubGitCredential.INSTALL_SCRIPT
            + " && printf '%s' 4 > " + GUEST_DIR + "/proof-version"
            + "; isx_result=$?; unset isx_credential_secret isx_proofs; exit $isx_result";

    /** Whether the output of a probe running {@link #GUEST_CHECK} says the guest holds no secret. */
    public static boolean missingIn(String stdout) {
        return stdout != null && stdout.lines().anyMatch(MISSING::equals);
    }

    /** Detect a reset racing a guest delivery during the VM agent probe that already runs. */
    public static String generationCheck(String generation) {
        if (generation == null || !HEX_64.matcher(generation).matches()) return "echo " + MISSING;
        return "grep -qx '" + generation + "' " + GUEST_DIR + "/proof-generation || echo " + MISSING;
    }

    public static Map<String, String> proofEnv(CredentialProof.Seed seed, List<ProofToken.Placeholder> placeholders) {
        return Map.of(CredentialProof.DELIVERY_ENV, requireHex(seed.secret()),
                PROOFS_DELIVERY_ENV, ProofToken.profile(seed.secret(), placeholders), GENERATION_ENV, seed.generation());
    }

    /**
     * The exec environment that hands {@code secret} to {@link #GUEST_SCRIPT}, and says whether
     * the instance holds the {@code mcp-caller} grant ({@link Metadata#isMcpCallerGrant}): the
     * caller reads it from the instance it already holds, never assumes it, since a wrong answer
     * either way would remove a coordinator's registration or leave a copy with one. With them,
     * the proof tokens the stable seed derives for {@code placeholders} ({@link ProofToken#declared}).
     */
    public static Map<String, String> guestEnv(Delivery delivery, boolean mcpCaller,
                                               List<ProofToken.Placeholder> placeholders) {
        return guestEnv(delivery, mcpCaller, false, placeholders);
    }

    /**
     * {@link #guestEnv(Delivery, boolean, List)}, also saying whether the instance holds a
     * {@link Metadata#WORKSHOP_SESSION} ({@link Metadata#isWorkshopInstance}), which registers the
     * workshop's server in its agents and takes it out of every other instance's (#3339). Read
     * from the instance the caller holds, like the grant.
     */
    public static Map<String, String> guestEnv(Delivery delivery, boolean mcpCaller, boolean workshop,
                                               List<ProofToken.Placeholder> placeholders) {
        var env = new java.util.LinkedHashMap<String, String>();
        env.put(DELIVERY_ENV, requireHex(delivery.secret()));
        env.put(McpClientRegistration.ENV, mcpCaller ? "1" : "0");
        env.put(McpClientRegistration.WORKSHOP_ENV, workshop ? "1" : "0");
        env.put(CredentialProof.DELIVERY_ENV, requireHex(delivery.proofSecret()));
        env.put(GENERATION_ENV, delivery.proofGeneration());
        env.put(PROOFS_DELIVERY_ENV, ProofToken.profile(delivery.proofSecret(), placeholders));
        // Empty when this start serves no ChatGPT session: the script then clears what an
        // earlier one left, so the guest's Codex does not keep a session this start ended
        env.put(CHATGPT_DELIVERY_ENV, delivery.chatGptAuth() == null ? "" : delivery.chatGptAuth());
        return env;
    }

    /** Only what {@link #generate} makes is ever handed to the guest as a secret. */
    static String requireHex(String secret) {
        if (!isWellFormed(secret)) throw new IllegalArgumentException("Not an instance secret");
        return secret;
    }

    /** Whether {@code secret} has the shape {@link #generate} gives one: whole bytes of hex, and not empty. */
    public static boolean isWellFormed(String secret) {
        return secret != null && !secret.isEmpty() && secret.length() % 2 == 0
                && secret.chars().allMatch(c -> Character.digit(c, 16) >= 0);
    }
}
