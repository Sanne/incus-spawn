package dev.incusspawn.proxy;

import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.format;

import dev.incusspawn.Warnings;
import dev.incusspawn.config.EnvEntry;
import dev.incusspawn.config.NamespaceName;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.Container;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolSetup;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Collection;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What an instance presents where a tool expects its credential: a proof, derived from the
 * instance's stable credential seed ({@link CredentialProof}) and one credential namespace, that the
 * request comes from a process given the instance's login environment (#1106, plan in #1100).
 *
 * <p>The value keeps the shape the tool checks -- a prefix its namespace declares, such as
 * {@code gho_} -- and says whose it is to anyone debugging: {@code gho_isx_<digest>}. The digest
 * is an HMAC-SHA256 keyed with the secret, so it stays stable across starts, differs per namespace,
 * and gives away neither the secret nor another namespace's proof. The seed is separate from the
 * rotating secret the MCP bridge accepts; neither seed nor MCP secret is exported into login
 * environments, while a proof is.
 *
 * <h3>How the guest gets them</h3>
 * Each tool declares which variables carry its placeholder ({@link ToolSetup#placeholders()}). The
 * exec that delivers the secret carries the exports too ({@link InstanceSecret#guestEnv}), and
 * writes them beside it in {@code /run} -- a tmpfs, so they never reach an image or a copy, and
 * readable by the instance user's group only. The login profile sources them after
 * {@code isx-env.sh}, replacing only the variables the build exported: an instance whose Claude
 * is OAuth-configured never grows an {@code ANTHROPIC_API_KEY}. An instance never
 * started by an isx that knows proofs keeps the static placeholder {@code isx-env.sh} holds.
 */
public final class ProofToken {

    /**
     * After the prefix in every static placeholder a build exports ({@code gho_placeholder},
     * {@code ya29.placeholder-for-proxy}): a start replaces only a value that starts so, or an
     * earlier proof, never one somebody else put in the variable.
     */
    public static final String STATIC_MARKER = "placeholder";
    /** Between a placeholder's prefix and its digest, so a proof is recognisably isx's. */
    public static final String MARKER = "isx_";
    /** 128 bits: as long as a guess has to be right, and short enough for any token field. */
    static final int DIGEST_HEX_CHARS = 32;
    /** Separates this use of the secret from any other keyed with it. */
    private static final String CONTEXT = "isx-proof-token:";

    private static final Pattern PREFIX = Pattern.compile("[A-Za-z0-9._-]*");

    /**
     * The part of every proof {@link Placeholder#tokenFor} mints that proves anything, whatever the
     * prefix its namespace declares: the marker and the digest, so a new kind of proof is matched
     * without being listed. What a scrub of untrusted text removes ({@code SecretRedactor}), since
     * a build's own temporary proofs reach the login environment of the commands it records
     * (#1742). The prefix is public and left in place: a pattern that also took it would start
     * with an open-ended run, whose search takes quadratic time over a long line of such characters.
     * Nothing may follow the digest either: a proof printed straight before more hex digits
     * ({@code $GH_TOKEN$(date +%s)}) is a proof all the same.
     */
    public static final Pattern ANY_PROOF = Pattern.compile(Pattern.quote(MARKER)
            + "[0-9a-f]{" + DIGEST_HEX_CHARS + "}");

    private ProofToken() {}

    /**
     * An environment variable that carries {@code namespace}'s credential, and the prefix its
     * tool expects the value to start with.
     */
    public record Placeholder(String env, String prefix, String namespace, String guard) {

        /** A placeholder every image can take a proof in. */
        public Placeholder(String env, String prefix, String namespace) {
            this(env, prefix, namespace, "");
        }

        /**
         * This placeholder, filled only where the shell condition {@code guard} holds in the
         * guest's login -- for a variable whose tool cannot take a new value on every start in an
         * image built before it could (Claude Code's approved keys, before #1108's login script).
         * Code only, never from YAML: it is shell, run in every login.
         */
        public Placeholder onlyWhen(String guard) {
            return new Placeholder(env, prefix, namespace, guard);
        }

        /** What the build exports in the variable until a start fills it: the prefix, then this. */
        public String staticValuePrefix() {
            return prefix + STATIC_MARKER;
        }

        /** This start's value for the variable, from the instance's {@code secret}. */
        public String tokenFor(String secret) {
            return prefix + MARKER + derive(secret, namespace);
        }

        /** Why this declaration cannot be written into a login profile, or {@code ""}. */
        public String problem() {
            if (!EnvEntry.isValidName(env)) return "'" + env + "' is not a variable name";
            if (prefix == null || !PREFIX.matcher(prefix).matches()) {
                return "the prefix of " + env + " may only hold letters, digits, '.', '_' and '-'";
            }
            if (!NamespaceName.isValid(namespace)) {
                return env + " belongs to no single credential namespace";
            }
            return "";
        }
    }

    /**
     * The digest proving an instance holds {@code secret}, for {@code namespace}: hex, the first
     * {@value #DIGEST_HEX_CHARS} characters of HMAC-SHA256 keyed with the secret.
     *
     * @param secret the credential seed derived by {@link CredentialProof} -- the guest's
     *               file content, stripped
     */
    public static String derive(String secret, String namespace) {
        InstanceSecret.requireHex(secret);
        if (!NamespaceName.isValid(namespace)) {
            throw new IllegalArgumentException("Not a credential namespace: " + namespace);
        }
        return hmacSha256Hex(HexFormat.of().parseHex(secret), CONTEXT + namespace).substring(0, DIGEST_HEX_CHARS);
    }

    /** HMAC-SHA256 of {@code context} keyed with {@code key}, as hex: what every proof is made of. */
    static String hmacSha256Hex(byte[] key, String context) {
        try {
            var mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(context.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HmacSHA256 is unavailable", e);
        }
    }

    /**
     * Every placeholder {@code tools} declare, once per variable. A declaration that could not be
     * written safely is dropped, and so is a variable two tools declare differently: guessing
     * which one the image's tool reads would hand it a proof for the wrong namespace. Dropping
     * leaves the build's static placeholder, which proves nothing -- the safe way to be wrong.
     * Declarations that differ only in their guard are one credential: it is filled where every
     * guard holds.
     */
    public static List<Placeholder> declaredBy(Collection<? extends ToolSetup> tools) {
        var byEnv = new LinkedHashMap<String, Placeholder>();
        var conflicting = new HashSet<String>();
        for (var tool : tools) {
            for (var placeholder : tool.placeholders()) {
                var problem = placeholder.problem();
                if (!problem.isEmpty()) {
                    Warnings.warn(format("The tool %s declares a credential placeholder isx cannot fill: %s",
                            line(tool.name()), line(problem)));
                    continue;
                }
                var earlier = byEnv.putIfAbsent(placeholder.env(), placeholder);
                if (earlier == null || earlier.equals(placeholder)) continue;
                if (earlier.prefix().equals(placeholder.prefix()) && earlier.namespace().equals(placeholder.namespace())) {
                    // The same credential, guarded by one tool and not another: what any tool needs holds
                    byEnv.put(placeholder.env(), earlier.onlyWhen(bothGuards(earlier.guard(), placeholder.guard())));
                } else {
                    conflicting.add(placeholder.env());
                }
            }
        }
        for (var env : conflicting) {
            Warnings.warn(format("Several tools declare %s as the placeholder of different credentials,"
                    + " so isx does not fill it in any instance.", line(env)));
            byEnv.remove(env);
        }
        return List.copyOf(byEnv.values());
    }

    private static String bothGuards(String first, String second) {
        if (first.isEmpty() || first.equals(second)) return second;
        if (second.isEmpty()) return first;
        return "{ " + first + "; } && { " + second + "; }";
    }

    /** The placeholders of the tools the proxy serves, and the config they were read from. */
    public record Declared(SpawnConfig settings, List<Placeholder> placeholders) {}

    /**
     * The placeholders of the tools the proxy serves ({@link ToolProxyResolver#proxyToolSetups}):
     * feature-gated tools only when enabled, and never a project's own tool definitions -- the
     * directory isx runs from must not change what a start delivers, and the proxy never sees
     * them. Reads tool definitions from disk.
     */
    public static List<Placeholder> declared() {
        return declaredWithConfig().placeholders();
    }

    /**
     * {@link #declared()} with the config it was read from, so a caller that needs both -- a
     * start, which the config tells which ChatGPT session to serve -- reads it once.
     */
    public static Declared declaredWithConfig() {
        var config = SpawnConfig.load();
        return new Declared(config, declaredBy(ToolProxyResolver.proxyToolSetups(config,
                ToolDefLoader.withoutProjectTools(config.getSearchPaths())).values()));
    }

    /**
     * {@link #declaredWithConfig()}, read asynchronously while the caller prepares the instance,
     * from reads it shares with the command's other steps ({@link dev.incusspawn.lifecycle.HostReads}).
     * The caller joins before writing verifier metadata, which must precede the start or
     * copy, so any unfinished file reads add to preparation time. A failed placeholder read
     * gives no placeholders -- static ones, which prove nothing -- and a warning, but keeps
     * the config: it decides the ChatGPT session a start serves, which one broken tool
     * definition must not end.
     *
     * @param tools the loader the command reads the tools with. A project's own tool in it counts
     *              as the trusted one of its name, or as absent, as in {@link #declaredFrom}
     */
    public static CompletableFuture<Declared> declaredInBackground(Supplier<SpawnConfig> config, Supplier<ToolDefLoader> tools) {
        return CompletableFuture.supplyAsync(() -> {
            var read = config.get();
            return new Declared(read, placeholdersOrNone(() -> ToolProxyResolver.proxyToolSetups(read, tools.get()).values()));
        }).exceptionally(e -> {
            // A config that cannot even be loaded must not fail the start it rides on: it gets
            // no placeholders and no ChatGPT session, which is how an empty config.yaml reads
            Warnings.warn(format("Could not read config.yaml, so for this start the instance cannot use the host's"
                    + " accounts or a ChatGPT session: %s", line(e.getMessage())));
            return new Declared(new SpawnConfig(), List.of());
        });
    }

    /**
     * {@link #declaredWithConfig()} from what the caller already read: {@code config} and the
     * tools the proxy serves under it ({@link ToolProxyResolver#proxyToolSetups}), which take a
     * project's own definition as the trusted one of its name. A branch passes its preflight's,
     * so it reads neither again (#3374). A failure to read the placeholders is taken as
     * {@link #declaredInBackground} takes it.
     */
    public static Declared declaredFrom(SpawnConfig config, Map<String, ? extends ToolSetup> served) {
        return new Declared(config, placeholdersOrNone(served::values));
    }

    /**
     * The placeholders {@code served} declares, or none of them with a warning when they cannot be
     * read: static ones, which prove nothing. The config stays the caller's, apart from this failure.
     */
    private static List<Placeholder> placeholdersOrNone(
            Supplier<? extends Collection<? extends ToolSetup>> served) {
        try {
            return declaredBy(served.get());
        } catch (RuntimeException e) {
            Warnings.warn(format("Could not read the tools' credential placeholders, so for this start the instance"
                    + " cannot use the host's accounts: %s", line(e.getMessage())));
            return List.of();
        }
    }

    /**
     * The shell the login profile sources to export this start's proofs: for each placeholder,
     * its token -- only when the variable holds the build's static placeholder or an earlier
     * proof, so a variable the build did not give this instance stays unset, and a value
     * somebody else put there (a template's own {@code env:}, a user's) stays theirs -- and only
     * where its guard holds.
     */
    static String profile(String secret, List<Placeholder> placeholders) {
        var sb = new StringBuilder();
        for (var placeholder : placeholders) {
            if (!placeholder.problem().isEmpty()) continue;
            var env = placeholder.env();
            var export = "export " + env + "=" + Container.shellQuote(placeholder.tokenFor(secret));
            // The prefix is [A-Za-z0-9._-]: nothing in it is special to a case pattern
            sb.append("case \"${").append(env).append("-}\" in ")
              .append(placeholder.staticValuePrefix()).append("*|").append(placeholder.prefix()).append(MARKER).append("*) ")
              .append(placeholder.guard().isEmpty() ? export : "if " + placeholder.guard() + "; then " + export + "; fi")
              .append(" ;; esac\n");
        }
        return sb.toString();
    }

    private static final Pattern PROFILE_LINE =
            Pattern.compile("^case \"\\$\\{([A-Za-z_][A-Za-z0-9_]*)-}\" in .* export \\1='([^']*)'");

    /**
     * What a {@link #profile} delivered, read back from the proofs file in the guest by
     * {@code isx doctor}: each variable it fills, and the token it gives it. The exact token, not
     * one derived again, so the host's declaration -- which this isx may not share -- is judged
     * by what it did.
     */
    public static Map<String, String> delivered(String profile) {
        var tokens = new LinkedHashMap<String, String>();
        profile.lines().map(PROFILE_LINE::matcher).filter(Matcher::find).forEach(m -> tokens.put(m.group(1), m.group(2)));
        return tokens;
    }
}
