package dev.incusspawn.config;

import dev.incusspawn.util.BuildOutput;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.yaml.JqYaml;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Removes credentials from anything destined for a support bundle, and owns the marker
 * format that says so.
 *
 * <p>Two mechanisms, deliberately unequal in standing:
 *
 * <ul>
 *   <li><b>Structural redaction</b> ({@link #redactConfig}) is <em>the</em> mechanism for
 *       config.yaml: the config is serialized to a tree and the values at the secret
 *       locations {@link SecretRegistry} knows about are replaced before anything is
 *       written. Nothing is pattern-matched, so nothing depends on a secret looking the way
 *       we expected it to look.
 *   <li><b>Text scrubbing</b> ({@link #scrubText}) is a net, not a mechanism, for artifacts
 *       that have no model to scrub -- log files, {@code instances.json}. It replaces the
 *       exact secret values taken from the config, then known token shapes. A net can miss;
 *       that is why the bundle says so and why the config never relies on it.
 * </ul>
 *
 * <p>A redacted value carries a marker naming the key it replaced
 * ({@code <isx:redacted:github.token>}) rather than becoming an empty string, because empty
 * is itself a legitimate value: without the marker a reader cannot tell a credential that
 * was removed from one that was never configured, and those two describe opposite bugs.
 */
public final class SecretRedactor {

    private SecretRedactor() {}

    public static final String MARKER_PREFIX = "<isx:redacted:";

    /** Exact-match scrubbing is skipped below this length, so a short value cannot mass-replace unrelated text. */
    private static final int MIN_SCRUBBABLE_LENGTH = 8;

    /** Key-name words that mark a value as sensitive when nothing declared it. */
    private static final Set<String> SECRET_NAME_HINTS = Set.of(
            "token", "tokens", "key", "keys", "apikey", "secret", "secrets",
            "password", "passwd", "credential", "credentials", "auth");

    /** Splits camelCase, kebab-case and snake_case keys into words. */
    private static final Pattern WORD_SPLIT =
            Pattern.compile("[^A-Za-z0-9]+|(?<=[a-z0-9])(?=[A-Z])|(?<=[A-Z])(?=[A-Z][a-z])");

    public static String marker(String label) {
        return MARKER_PREFIX + label + ">";
    }

    /**
     * Whether a config key name reads as a credential. The backstop for keys no tool
     * declared -- notably anything hand-added under {@link SpawnConfig}'s catch-all
     * {@code extras} -- so an unknown key errs towards being withheld.
     *
     * <p>Matching is on whole words, not substrings: {@code apiKey}, {@code api-key} and
     * {@code AUTH_TOKEN} are credentials, while {@code monkey} and {@code keyboardLayout}
     * are not. Substring matching would quietly blank out unrelated diagnostics.
     */
    public static boolean looksSecret(String key) {
        if (key == null || key.isBlank()) return false;
        for (var word : WORD_SPLIT.split(key)) {
            if (SECRET_NAME_HINTS.contains(word.toLowerCase(Locale.ROOT))) return true;
        }
        return false;
    }

    /**
     * A redacted config: the YAML to write, the paths that were redacted, and the raw values
     * that were removed (mapped to the path they came from) so the same values can be
     * scrubbed out of unstructured artifacts.
     */
    public record Redaction(String yaml, List<String> redactedPaths, Map<String, String> secretValues) {}

    /** Scrubbed text plus a per-class tally of what was removed. */
    public record Scrubbed(String text, Map<String, Integer> hits) {}

    // ---- Structural config redaction ----

    public static Redaction redactConfig(SpawnConfig config) {
        return redactConfig(config, SecretRegistry.locations(config));
    }

    public static Redaction redactConfig(SpawnConfig config, List<SecretRegistry.SecretLocation> locations) {
        var tree = Jjq.mapper().toJqValue(config);
        if (!(tree instanceof JqObject)) {
            return new Redaction("# could not serialize config\n", List.of(), Map.of());
        }
        // Collect replacements while walking, then fold them in: JqValue trees are
        // immutable, so unlike the old ObjectNode walk nothing is replaced in place.
        // A location recorded by an earlier pass is not recorded again (putIfAbsent below),
        // which is what keeps the name backstop from double-reporting a declared secret.
        // Locations are kept as key/index segments, never re-split from the dotted path they
        // are reported as: a key may itself contain '.' or '[' (#1263 review).
        var replacements = new LinkedHashMap<List<Object>, String>();
        var values = new LinkedHashMap<String, String>();

        for (var location : locations) {
            redactPath(tree, location.path(), replacements, values);
        }
        // Backstop: credential-shaped keys nobody declared. Scoped to the undeclared keys the
        // config keeps: the catch-all extras, where an undeclared tool's config lands, those of
        // each typed namespace and those of each of its accounts — the typed fields are covered by
        // declarations (SecretRedactorTest pins that), and some of them, like repo-paths, are
        // maps whose *keys are user data*. Running a key-name heuristic over those would
        // redact a repository called "secret-sauce" and then scrub its path out of every log
        // line, destroying the diagnostics this bundle exists to carry.
        var root = (JqObject) tree;
        for (var extra : config.getExtras().keySet()) {
            redactUndeclared(root, extra, List.of(extra), replacements, values);
        }
        for (var namespace : config.namespaceConfigs()) {
            if (!(root.getField(namespace.namespace()) instanceof JqObject node)) continue;
            var accountsNode = node.getField(AccountResolver.ACCOUNTS_KEY);
            for (var extra : namespace.getExtras().keySet()) {
                // An accounts block kept as an extra is walked once, by the loop below
                if (AccountResolver.ACCOUNTS_KEY.equals(extra) && accountsNode instanceof JqObject) continue;
                redactUndeclared(node, extra, List.of(namespace.namespace(), extra), replacements, values);
            }
            // Whether a namespace types its accounts (Claude) or keeps them as extras, every key
            // of each account is walked; one the declared pass recorded is not recorded again
            if (!(accountsNode instanceof JqObject accounts)) continue;
            for (var name : accounts.keys()) {
                redactUndeclared(accounts, name, List.of(namespace.namespace(),
                        AccountResolver.ACCOUNTS_KEY, name), replacements, values);
            }
        }

        var redacted = new ArrayList<>(replacements.values());
        var folded = tree;
        for (var entry : replacements.entrySet()) {
            folded = setSegments(folded, entry.getKey(), 0,
                    io.hyperfoil.tools.jjq.value.JqString.of(marker(entry.getValue())));
        }
        try {
            return new Redaction(JqYaml.toYaml(folded), List.copyOf(redacted), Map.copyOf(values));
        } catch (Exception e) {
            return new Redaction("# could not serialize config: " + e.getMessage() + "\n",
                    List.copyOf(redacted), Map.copyOf(values));
        }
    }

    /** Rebuild the tree with the value at {@code at} (keys and indexes) replaced, creating nothing. */
    private static JqValue setSegments(JqValue node, List<Object> at, int i, JqValue leaf) {
        if (i >= at.size()) return leaf;
        if (at.get(i) instanceof Integer index) {
            if (!(node instanceof JqArray array) || index < 0 || index >= array.size()) return node;
            var builder = JqArray.arrayBuilder();
            for (int j = 0; j < array.size(); j++) {
                builder.add(j == index ? setSegments(array.getElement(j), at, i + 1, leaf) : array.getElement(j));
            }
            return builder.build();
        }
        var field = (String) at.get(i);
        if (!(node instanceof JqObject object) || object.indexOfKey(field) < 0) return node;
        var builder = JqObject.builder(object.size());
        object.forEach((key, value) -> builder.put(key,
                key.equals(field) ? setSegments(value, at, i + 1, leaf) : value));
        return builder.build();
    }

    /**
     * The label a location is reported as: dotted, as a reader looks it up, with an index as
     * {@code [i]} and a key that holds '.', '[' or ']' itself written {@code ["..."]}, so two
     * locations never read the same ({@code a.token} the nested key, {@code ["a.token"]} the one
     * key).
     */
    static String label(List<Object> at) {
        var label = new StringBuilder();
        for (var segment : at) {
            if (segment instanceof Integer index) {
                label.append('[').append(index).append(']');
            } else {
                var key = String.valueOf(segment);
                if (key.indexOf('.') >= 0 || key.indexOf('[') >= 0 || key.indexOf(']') >= 0) {
                    label.append("[\"").append(key.replace("\"", "\\\"")).append("\"]");
                } else {
                    if (!label.isEmpty()) label.append('.');
                    label.append(key);
                }
            }
        }
        return label.toString();
    }

    static List<Object> with(List<Object> at, Object segment) {
        var next = new ArrayList<Object>(at.size() + 1);
        next.addAll(at);
        next.add(segment);
        return next;
    }

    /**
     * Redact a declared secret: the exact path, and the same leaf name anywhere else under
     * the tool's namespace.
     *
     * <p>The deep pass is what keeps a declaration true as the config grows a dimension.
     * {@code claude.accounts.<name>.apiKey} arrived when credentials became a named map, and
     * an exact-path-only redactor would have written every account's token into the bundle
     * while reporting that it found no credentials to redact. The tool said "apiKey under
     * claude is a credential"; honouring that wherever it appears under {@code claude} is
     * faithful to the declaration rather than a second list to maintain. It stays narrow
     * because only a declared namespace/leaf pair earns the walk -- a map whose keys are user
     * data, like {@code repo-paths}, is neither.
     */
    private static void redactPath(JqValue root, String path,
                               Map<List<Object>, String> replacements, Map<String, String> values) {
        var segments = path.split("\\.");
        if (segments.length == 0) return;
        JqValue node = root;
        for (int i = 0; i < segments.length - 1; i++) {
            if (!(node instanceof JqObject object)) break;
            node = object.getField(segments[i]);
            if (!(node instanceof JqObject)) break;
        }
        var leaf = segments[segments.length - 1];
        if (node instanceof JqObject parent) {
            redactDeclared(parent, leaf, Arrays.<Object>asList((Object[]) segments), replacements, values);
        }
        if (segments.length > 1 && root instanceof JqObject rootObj) {
            redactNested(rootObj.getField(segments[0]), List.of(segments[0]), leaf, replacements, values);
        }
    }

    /** Redact every occurrence of a declared leaf name below its namespace, at any depth. */
    private static void redactNested(JqValue node, List<Object> at, String leaf,
                                 Map<List<Object>, String> replacements, Map<String, String> values) {
        if (node instanceof JqObject object) {
            for (var field : object.keys()) {
                if (field.equals(leaf)) {
                    redactDeclared(object, field, with(at, field), replacements, values);
                } else {
                    redactNested(object.getField(field), with(at, field), leaf, replacements, values);
                }
            }
        } else if (node instanceof JqArray array) {
            for (int i = 0; i < array.size(); i++) {
                redactNested(array.getElement(i), with(at, i), leaf, replacements, values);
            }
        }
    }

    /**
     * Redact one key that is known to be a secret -- because a tool declared it, or because
     * its name says so. A structured value is redacted leaf by leaf rather than skipped: a
     * credential stored as a list or an object is still a credential, and skipping it would
     * leave it in the bundle *and* out of the manifest, so nobody would know.
     */
    private static void redactDeclared(JqObject parent, String field, List<Object> at,
                                   Map<List<Object>, String> replacements, Map<String, String> values) {
        int idx = parent.indexOfKey(field);
        if (idx < 0) return;
        var child = parent.valueAt(idx);
        if (child.isContainer()) {
            redactSubtree(child, at, replacements, values);
        } else {
            replaceIfSecret(child, at, replacements, values);
        }
    }

    /** Redact every text leaf below a node whose key already marked it secret. */
    private static void redactSubtree(JqValue node, List<Object> at,
                                  Map<List<Object>, String> replacements, Map<String, String> values) {
        if (node instanceof JqArray array) {
            for (int i = 0; i < array.size(); i++) {
                var element = array.getElement(i);
                if (element.isContainer()) {
                    redactSubtree(element, with(at, i), replacements, values);
                } else if (element.isString()) {
                    replaceIfSecret(element, with(at, i), replacements, values);
                }
            }
        } else if (node instanceof JqObject object) {
            for (var field : object.keys()) {
                redactDeclared(object, field, with(at, field), replacements, values);
            }
        }
    }

    /**
     * Walk an undeclared subtree, redacting values whose key name reads as a credential.
     *
     * <p>How far a name's authority reaches depends on what it covers, because <b>the nearest
     * key name governs</b>. A string is redacted. A <em>list</em> inherits the name, since its
     * elements have no names of their own to judge by -- {@code tokens: [...]} is a list of
     * tokens. An <em>object</em> does not: its fields carry their own names, and those are
     * better evidence than the parent's. Blanket-redacting an object cost far more than it
     * protected -- an ordinary {@code auth: {enabled: true, endpoint: ..., timeoutMs: ...}}
     * block lost every field, and the endpoint, now treated as a secret value, was scrubbed
     * out of every log in the archive. That is the {@code repo-paths} failure in another
     * shape: a name-matching false positive destroying the diagnostics the bundle carries.
     *
     * <p>A tool that stores a structured credential should declare it — a declared path is
     * taken at its word and redacted whole, whatever shape it holds.
     */
    private static void redactUndeclared(JqObject parent, String field, List<Object> at,
                                     Map<List<Object>, String> replacements, Map<String, String> values) {
        int idx = parent.indexOfKey(field);
        if (idx < 0) return;
        var child = parent.valueAt(idx);
        if (looksSecret(field) && (child.isString() || child.isArray())) {
            redactDeclared(parent, field, at, replacements, values);
            return;
        }
        if (child instanceof JqObject object) {
            for (var nested : object.keys()) {
                redactUndeclared(object, nested, with(at, nested), replacements, values);
            }
        } else if (child instanceof JqArray array) {
            for (int i = 0; i < array.size(); i++) {
                if (array.getElement(i) instanceof JqObject element) {
                    for (var nested : element.keys()) {
                        redactUndeclared(element, nested, with(with(at, i), nested), replacements, values);
                    }
                }
            }
        }
    }

    /**
     * Record one value's replacement when it holds a non-blank value. Blank stays blank:
     * "configured but removed" and "never configured" must stay distinguishable.
     * An already-recorded path is left alone: the declared pass runs before the name
     * backstop, so the first recording wins and a secret is never double-reported.
     */
    private static void replaceIfSecret(JqValue value, List<Object> at,
                                        Map<List<Object>, String> replacements, Map<String, String> values) {
        if (!isRedactableValue(value)) return;
        // Two keys can hold the same literal secret. Keep the first path — declarations are
        // processed before the name backstop — so the log scrubber labels it with the key a
        // reader can actually look up, rather than whichever happened to be visited last.
        var path = label(at);
        values.putIfAbsent(value.asText(), path);
        replacements.putIfAbsent(List.copyOf(at), path);
    }

    private static boolean isRedactableValue(JqValue value) {
        if (value == null || value.isContainer() || value.isNull()) return false;
        var text = value.asText();
        return !text.isBlank() && !text.startsWith(MARKER_PREFIX);
    }

    // ---- Text scrubbing (logs, instances.json) ----

    /**
     * A credential shape worth catching in text that has no model behind it. Its match is
     * replaced by the marker, but for the surrounding syntax a {@link #keeping} pattern holds in
     * its groups: the text before the secret as group 1, and any after it as group 2 (an
     * {@code Authorization:} header is far more useful in a log when it still reads as one).
     * A match whose groups do not frame it so is redacted whole ({@link #secret}).
     */
    record ScrubPattern(String label, Pattern pattern, java.util.function.Predicate<String> precheck) {
        ScrubPattern {
            int groups = pattern.matcher("").groupCount();
            if (groups > 2) throw new IllegalArgumentException(label + ": only the text around the secret is a group");
        }
        static ScrubPattern whole(String label, String regex) {
            return whole(label, regex, null);
        }
        static ScrubPattern whole(String label, String regex, java.util.function.Predicate<String> precheck) {
            return whole(label, Pattern.compile(regex), precheck); // regex at run time: once per shape, building a static table
        }
        static ScrubPattern whole(String label, Pattern pattern) {
            return whole(label, pattern, null);
        }
        static ScrubPattern whole(String label, Pattern pattern, java.util.function.Predicate<String> precheck) {
            if (pattern.matcher("").groupCount() != 0) throw new IllegalArgumentException(label + ": the whole match is the secret");
            return new ScrubPattern(label, pattern, precheck);
        }
        static ScrubPattern keeping(String label, String regex) {
            return keeping(label, regex, null);
        }
        static ScrubPattern keeping(String label, String regex, java.util.function.Predicate<String> precheck) {
            var pattern = Pattern.compile(regex); // regex at run time: once per shape, building a static table
            if (pattern.matcher("").groupCount() == 0) throw new IllegalArgumentException(label + ": keeps nothing");
            return new ScrubPattern(label, pattern, precheck);
        }

        boolean mayMatch(String text) {
            return precheck == null || precheck.test(text);
        }

        /**
         * The secret in a match, start and end: between what group 1 keeps before it and group 2
         * after it. It fails closed (#1882 review): unless group 1 took part and opens the match,
         * group 2, when there is one, took part and closes it, and something lies between them,
         * the whole match is the secret.
         */
        static int[] secret(Matcher match) {
            int groups = match.groupCount();
            if (groups == 0) return new int[] {match.start(), match.end()};
            boolean framed = match.start(1) == match.start()
                    && (groups < 2 || match.start(2) >= 0 && match.end(2) == match.end());
            int start = framed ? match.end(1) : -1;
            int end = framed ? (groups >= 2 ? match.start(2) : match.end()) : -1;
            return framed && start < end ? new int[] {start, end} : new int[] {match.start(), match.end()};
        }
    }

    /** A quote that closes a string in JSON or in a list as Python prints it, or one a password holds that reads like it. */
    private static final String STRING_END = "[\"'][,:}\\]]";

    /**
     * A {@link #STRING_END} that what follows confirms: another value, another end or the end of the
     * text. For a user, or a port a password may look like, where taking a quote the credential holds
     * for the end of the string would leave the password shown.
     */
    private static final String CONFIRMED_STRING_END = "[\"'](?:[,:](?=\\\\*[\"'\\[{0-9-]|(?:true|false|null)\\b|\\s|\\z)"
            + "|[}\\]](?=\\\\*[\"',}\\]]|\\s|\\z))";

    private static final String KEY_HEADER = "-----BEGIN [A-Z ]*PRIVATE KEY-----";

    /** A header a scrub knows a private key by; its parts apart, so that a secret scanner takes no literal here for a key. */
    static final String KEY_BEGIN_LINE = "-".repeat(5) + "BEGIN PRIVATE KEY" + "-".repeat(5) + "\n";
    private static final Pattern KEY_BEGIN = Pattern.compile(KEY_HEADER);
    private static final Pattern KEY_END = Pattern.compile("-----END [A-Z ]*PRIVATE KEY-----");
    /** A full line of a key's body, and its last one, which may be shorter. */
    private static final Pattern KEY_LINE = Pattern.compile("[A-Za-z0-9+/]{60,76}={0,2}");
    private static final Pattern KEY_LAST_LINE = Pattern.compile("[A-Za-z0-9+/]{1,76}={0,2}");

    /**
     * The whole lines that follow a cut, once scrubbed with the line it fell in, without the rest of a private key whose BEGIN line the cut
     * dropped (#3594): all up to an END line with no BEGIN before it, or, when the END is missing
     * too, the lines the text starts with that read as a key's body.
     */
    static String withoutKeyEnd(String afterCut) {
        int rest = 0;
        var end = KEY_END.matcher(afterCut);
        if (end.find()) {
            var begin = KEY_BEGIN.matcher(afterCut);
            if (!begin.find() || begin.start() > end.start()) rest = end.end();
        }
        boolean ended = rest > 0;
        for (int at = 0; !ended && at < afterCut.length(); ) {
            int lineEnd = at;
            while (lineEnd < afterCut.length() && afterCut.charAt(lineEnd) != '\n' && afterCut.charAt(lineEnd) != '\r') lineEnd++;
            var line = afterCut.substring(at, lineEnd).strip();
            boolean full = KEY_LINE.matcher(line).matches();
            if (full || rest > 0 && KEY_LAST_LINE.matcher(line).matches()) rest = lineEnd;
            // Blank ones may come first, since a cut line's own \r\n leaves its \n, and so may an encrypted key's headers
            ended = !full && !(rest == 0 && (line.isEmpty() || line.startsWith("Proc-Type: ") || line.startsWith("DEK-Info: ")));
            // All of a line's end, which a second terminal in between makes \r\r\n
            at = lineEnd;
            while (at < afterCut.length() && afterCut.charAt(at) == '\r') at++;
            if (at < afterCut.length() && afterCut.charAt(at) == '\n') at++;
        }
        return rest == 0 ? afterCut : marker("private-key") + afterCut.substring(rest);
    }

    /** ASCII-only case-insensitive substring check matching Java regex {@code (?i)} without {@code (?u)}. */
    private static boolean containsAsciiIgnoreCase(String text, String lowerNeedle) {
        int nLen = lowerNeedle.length();
        int limit = text.length() - nLen;
        if (limit < 0) return false;
        char firstLower = lowerNeedle.charAt(0);
        char firstUpper = (char) (firstLower - ('a' - 'A'));
        for (int i = 0; i <= limit; i++) {
            char c = text.charAt(i);
            if (c != firstLower && c != firstUpper) continue;
            int j = 1;
            while (j < nLen) {
                char tc = text.charAt(i + j);
                char nc = lowerNeedle.charAt(j);
                if (tc != nc && (tc < 'A' || tc > 'Z' || (char) (tc + ('a' - 'A')) != nc)) break;
                j++;
            }
            if (j == nLen) return true;
        }
        return false;
    }

    static final List<ScrubPattern> PATTERNS = List.of(
            // First, so an isx proof is named as one whatever the token shape its prefix borrows
            ScrubPattern.whole("isx-proof", dev.incusspawn.proxy.ProofToken.ANY_PROOF,
                    s -> s.indexOf(dev.incusspawn.proxy.ProofToken.MARKER) >= 0),
            // A key runs to its END line, or, cut short, to the next key's header or the end of the
            // text: all of it is secret. No match scans past another key's header, so the search is
            // linear; a lazy .*? to an END that never came was quadratic over guest output. A
            // header's words need no bound: their run ends at the next '-' at the latest, and every
            // header starts with one, so no two attempts read the same run
            ScrubPattern.whole("private-key",
                    "(?s)" + KEY_HEADER + "(?:(?!" + KEY_HEADER + ").)*?"
                            + "(?:-----END [A-Z ]*PRIVATE KEY-----|(?=" + KEY_HEADER + ")|\\z)",
                    s -> s.indexOf("PRIVATE KEY-----") >= 0),
            ScrubPattern.whole("anthropic-key", "sk-ant-[A-Za-z0-9_-]{8,}", s -> s.indexOf("sk-ant-") >= 0),
            ScrubPattern.whole("openai-key", "sk-(?!ant-)[A-Za-z0-9_-]{20,}", s -> s.indexOf("sk-") >= 0),
            ScrubPattern.whole("github-token", "github_pat_[A-Za-z0-9_]{20,}", s -> s.indexOf("github_pat_") >= 0),
            ScrubPattern.whole("github-token", "gh[pousr]_[A-Za-z0-9]{20,}", s -> s.indexOf("gh") >= 0 && s.indexOf('_') >= 0),
            ScrubPattern.whole("google-key", "AIza[A-Za-z0-9_-]{30,}", s -> s.indexOf("AIza") >= 0),
            ScrubPattern.keeping("bearer-token",
                    "(?i)(authorization\\s*[:=]\\s*bearer\\s+)[A-Za-z0-9._~+/-]{8,}=*",
                    s -> containsAsciiIgnoreCase(s, "authorization")),
            ScrubPattern.keeping("basic-auth",
                    "(?i)(authorization\\s*[:=]\\s*basic\\s+)[A-Za-z0-9+/]{8,}=*",
                    s -> containsAsciiIgnoreCase(s, "authorization")),
            // The value scrub runs first, so skip anything it already marked: re-matching a
            // marker would relabel it and lose the name of the key it came from.
            // The password ends at the last @ before the host: one it holds unescaped is part of it.
            // The user before it may hold one too, as an email address does, or be empty. A quote that
            // closes a string ends both, so in compact JSON the fields after the URL stay. With no @
            // before that quote it may be the password's own: all up to the next @ is redacted then,
            // unless what the quote ends is a port. A quote ends the user or a port only where the text
            // after it confirms it, since either may hold one too. The user's group is possessive and
            // the password's lazy, its end found by looking ahead for a later @: a greedy group recurses
            // each time a character's width changes, and a long line of letters and emoji overflows the
            // stack.
            ScrubPattern.keeping("url-credentials",
                    "(?i)(https?://(?:(?!" + CONFIRMED_STRING_END + ")[^/\\s:])*+:)(?!" + Pattern.quote(MARKER_PREFIX) + ")"
                            + "(?:(?:(?!" + STRING_END + ")[^/\\s])+?(?=@(?!(?:(?!" + STRING_END + ")[^/\\s@])*+@))"
                            + "|(?!\\d{1,5}\\\\*" + CONFIRMED_STRING_END + ")[^/\\s@]+)(@)",
                    s -> s.indexOf("://") >= 0 && s.indexOf('@') >= 0)
    );

    /**
     * {@link #PATTERNS} for text isx words itself, where any name may stand: the {@code sk-} of an
     * OpenAI or an Anthropic key counts only where a word starts, since instances named
     * {@code task-fix-the-login-flow} and {@code task-ant-build-cache} hold one too, and only with
     * 16 letters or digits in a row, since {@code sk-learn-pipeline-debugging} starts with it. A
     * colour code may come before it, whose last letter is no part of a word, and so may a
     * character that JSON or a URL escapes: a backslash and a letter, a Unicode escape, {@code %3D}.
     */
    private static final List<ScrubPattern> OWN_TEXT_PATTERNS = PATTERNS.stream()
            .map(p -> switch (p.label()) {
                case "openai-key" -> ownTextKey(p, "sk-(?!ant-)");
                case "anthropic-key" -> ownTextKey(p, "sk-ant-");
                default -> p;
            })
            .toList();

    private static ScrubPattern ownTextKey(ScrubPattern pattern, String prefix) {
        return ScrubPattern.whole(pattern.label(), "(?:(?<![A-Za-z0-9])|(?<=\\x1B\\[[0-9;:]{0,40}m)"
                + "|(?<=\\\\[bfnrt]|\\\\u[0-9A-Fa-f]{4}|%[0-9A-Fa-f]{2}))" + prefix
                + "(?=[A-Za-z0-9_-]{0,200}?[A-Za-z0-9]{16})[A-Za-z0-9_-]{20,}", pattern.precheck());
    }

    /**
     * {@code text}, which isx is about to show or log, with every credential shape in it redacted:
     * the net under the scrub of what programs print ({@link #scrubGuest}), for text nobody knew to
     * hold such output, as an exception's message may (#3163). {@code text} itself when it holds none.
     */
    public static String scrubOwnText(String text) {
        if (text == null || text.isEmpty()) return text;
        var scrubbed = text;
        for (var pattern : OWN_TEXT_PATTERNS) {
            if (!pattern.mayMatch(scrubbed)) continue;
            var matcher = pattern.pattern().matcher(scrubbed);
            StringBuilder out = null;
            int kept = 0;
            while (matcher.find()) {
                if (out == null) out = new StringBuilder(scrubbed.length());
                var secret = ScrubPattern.secret(matcher);
                out.append(scrubbed, kept, secret[0]).append(marker(pattern.label()));
                kept = secret[1];
            }
            if (out != null) scrubbed = out.append(scrubbed, kept, scrubbed.length()).toString();
        }
        return scrubbed;
    }

    /** Whether the text contains anything shaped like a credential (the patterns {@link #scrubText} removes). */
    public static boolean hasSecretShape(String text) {
        if (text == null || text.isEmpty()) return false;
        for (var scrub : PATTERNS) {
            if (scrub.mayMatch(text) && scrub.pattern().matcher(text).find()) return true;
        }
        return false;
    }

    /** Scrub known secret values and credential shapes out of unstructured text. */
    public static Scrubbed scrubText(String text, Map<String, String> secretValues) {
        if (text == null || text.isEmpty()) return new Scrubbed(text == null ? "" : text, Map.of());
        var scrub = scrub(text, secretValues, false);
        return new Scrubbed(scrub.text, Map.copyOf(scrub.hits));
    }

    /** Whether {@link #scrubGuest} renders these pieces row by row, so a test can pin that path. */
    static boolean scrubsRowByRow(String... raw) {
        return rendering(raw, asPrinted(raw)) == Rendering.ROWS;
    }

    /** How {@link #scrubGuest} rebuilds what a terminal shows of the raw pieces. */
    private enum Rendering { NONE, SCREEN, ROWS }

    /**
     * No screen when the cursor never moves back. Rows one at a time when no row can change
     * another (#2376), which keeps a long log with a few progress lines from holding a screen
     * node per character. Otherwise the whole screen.
     */
    private static Rendering rendering(String[] raw, boolean asPrinted) {
        if (asPrinted) return Rendering.NONE;
        for (var piece : raw) {
            if (piece != null && Screen.mayMoveBack(piece)) {
                return Screen.independentRows(raw) ? Rendering.ROWS : Rendering.SCREEN;
            }
        }
        return Rendering.NONE;
    }

    private static boolean asPrinted(String[] raw) {
        for (var piece : raw) if (piece != null && !BuildOutput.showsAsPrinted(piece)) return false;
        return true;
    }

    /**
     * What a guest printed, in {@code raw} pieces, as it is shown ({@link BuildOutput#guestText},
     * each piece on its own) and saved: with every credential shape redacted that a scrub of the
     * raw text or a scrub of the shown text finds (#1878). Neither alone is enough. Colour codes
     * can split a token that only matches once they are gone, while a control byte turned into a
     * space, or a carriage return dropping a key's BEGIN line, hides a shape the raw text shows.
     * What the raw scrub redacts is found in the shown text through {@link BuildOutput.Shown}, and
     * each run of what either redacts becomes one marker. A lone control or a character that
     * draws no cell splits a token in both, so the shown text is also scrubbed with those dropped
     * (#1888, #1900), and the raw text as a terminal's screen shows it ({@link Screen}).
     */
    public static ScrubbedText scrubGuest(String... raw) {
        return new ScrubbedText(scrubPrinted(raw));
    }

    private static String scrubPrinted(String... raw) {
        // Shown as printed, the common case: a raw scrub would find the same spans, so neither
        // the second scrub nor the map from shown to raw characters is needed
        boolean asPrinted = asPrinted(raw);
        boolean drawn = true;
        for (int i = 0; asPrinted && drawn && i < raw.length; i++) {
            if (raw[i] != null && raw[i].codePoints().anyMatch(SecretRedactor::mayDrawNoCell)) drawn = false;
        }
        if (asPrinted && drawn) {
            var printed = new StringBuilder();
            for (var piece : raw) if (piece != null) printed.append(piece);
            return scrubText(printed.toString(), Map.of()).text();
        }
        var rawText = new StringBuilder();
        var shownText = new StringBuilder();
        // Unboxed: guest output can run to megabytes, and showing it never adds a character
        int rawLength = 0;
        for (var piece : raw) rawLength += piece == null ? 0 : piece.length();
        var source = new int[rawLength];
        // A screen shows what the shown text does until the cursor moves back: most output never does
        var rendering = rendering(raw, asPrinted);
        Screen screen = rendering == Rendering.SCREEN ? new Screen(rawLength, true, false, true, false) : null;
        for (var piece : raw) {
            if (piece == null) continue;
            var shown = BuildOutput.shownGuestText(piece);
            var from = shown.source();
            for (int i = 0; i < from.length; i++) source[shownText.length() + i] = rawText.length() + from[i];
            shownText.append(shown.text());
            if (screen != null) screen.print(piece, rawText.length());
            rawText.append(piece);
        }
        var text = shownText.toString();
        if (text.isEmpty()) return text;
        source = Arrays.copyOf(source, text.length());
        var seen = scrub(text, Map.of());
        var spans = new ArrayList<>(seen.spans);
        boolean wider = false;
        // Shown as printed, the raw text is the shown one
        if (!asPrinted) wider = addSpans(rawText, null, null, source, seen.spans, spans);
        if (screen != null && screen.moved()) {
            var view = screen.view();
            wider |= addSpans(view.text, view.start, view.end, source, seen.spans, spans);
        }
        if (rendering == Rendering.ROWS) {
            var view = Screen.viewRows(rawLength, raw);
            if (view != null) wider |= addSpans(view.text, view.start, view.end, source, seen.spans, spans);
        }
        // Where terminals or the screen's start can differ, a screen for each other reading: absolute
        // rows counted from the first one used instead of the top, tab stops set as VTE sets them,
        // rows left where they are by a row shift a terminal may not make, and a cursor that goes
        // above a piece's first row, as on a terminal whose top is above it (#1957). Any reading may
        // send the cursor there, such as an absolute row counted from the first one used, and every
        // reading without headroom is printed before any with it
        boolean aboveFirstRow = screen != null && screen.aboveFirstRowMayDiffer();
        for (int other = 1; screen != null && other < 16; other++) {
            boolean fromTop = (other & 1) == 0;
            boolean vteStops = (other & 2) != 0;
            boolean shiftsRows = (other & 4) == 0;
            boolean headroom = (other & 8) != 0;
            if (!fromTop && !screen.absoluteRowsMayDiffer() || vteStops && !screen.tabStopsMayDiffer()
                    || !shiftsRows && !screen.rowShiftsMayDiffer() || headroom && !aboveFirstRow) continue;
            var otherScreen = new Screen(rawLength, fromTop, vteStops, shiftsRows, headroom);
            int offset = 0;
            for (var piece : raw) {
                if (piece == null) continue;
                otherScreen.print(piece, offset);
                offset += piece.length();
            }
            aboveFirstRow |= otherScreen.aboveFirstRowMayDiffer();
            if (otherScreen.moved()) {
                var view = otherScreen.view();
                wider |= addSpans(view.text, view.start, view.end, source, seen.spans, spans);
            }
        }
        // A lone control the shown text spaces ends a token there, as the control does in the raw
        // text, and a character that draws no cell ends it in both: with them dropped it is whole,
        // as it is on the screen. Showing changes a character only by spacing a control, so a
        // shown character unlike its raw one is such a control
        wider |= addDroppedSpans(text, rawText, source, seen.spans, spans);
        if (!wider) return seen.text;
        // Earliest first, so a run is named by what starts it, and the shown scrub's when both do
        spans.sort(Comparator.comparingInt(Span::start));
        var out = new StringBuilder(text.length());
        int pos = 0;
        for (int i = 0; i < spans.size(); ) {
            var first = spans.get(i);
            int end = first.end();
            for (i++; i < spans.size() && spans.get(i).start() < end; i++) end = Math.max(end, spans.get(i).end());
            out.append(text, pos, first.start()).append(marker(first.label()));
            pos = end;
        }
        out.append(text, pos, text.length());
        // Once more as one text, as a scrub of the shown text would have seen what the raw one marked
        return scrubText(out.toString(), Map.of()).text();
    }

    /**
     * Adds to {@code spans} what a scrub of the shown {@code text} with its lone controls and the
     * characters that may draw no cell ({@link #mayDrawNoCell}) dropped redacts. Whether it redacts a
     * character the shown scrub's {@code seen} spans leave.
     */
    private static boolean addDroppedSpans(String text, CharSequence rawText, int[] source,
                                           List<Span> seen, List<Span> spans) {
        // Most text that is not shown as printed only loses escapes: nothing to build a view for
        int kept = 0;
        for (int i = 0; i < text.length(); ) {
            int c = text.codePointAt(i);
            int width = Character.charCount(c);
            if (c == rawText.charAt(source[i]) || width == 2) {
                if (!mayDrawNoCell(c)) kept += width;
            }
            i += width;
        }
        if (kept == text.length()) return false;
        var dropped = new StringBuilder(kept);
        var droppedFrom = new int[kept];
        for (int i = 0; i < text.length(); ) {
            int c = text.codePointAt(i);
            int width = Character.charCount(c);
            if ((c == rawText.charAt(source[i]) || width == 2) && !mayDrawNoCell(c)) {
                for (int j = i; j < i + width; j++) {
                    droppedFrom[dropped.length()] = source[j];
                    dropped.append(text.charAt(j));
                }
            }
            i += width;
        }
        return addSpans(dropped, droppedFrom, droppedFrom, source, seen, spans);
    }

    /**
     * How many cells a terminal draws {@code c} in: none for a combining mark, a format
     * character (U+200B, a joiner, a byte order mark) or a Hangul medial vowel, two for an East
     * Asian wide or fullwidth character and most emoji, one for every other (#1900). A soft
     * hyphen is drawn, one cell wide, on most terminals. Ranges follow {@code wcwidth}; a
     * terminal that disagrees on one shows it a cell off from the {@link Screen}.
     */
    static int cellWidth(int c) {
        if (c < 0x300) return 1;
        int type = Character.getType(c);
        if (type == Character.NON_SPACING_MARK || type == Character.ENCLOSING_MARK
                || type == Character.FORMAT
                || c >= 0x1160 && c <= 0x11FF || c >= 0xD7B0 && c <= 0xD7FF) {
            return 0;
        }
        for (int i = 0; i < WIDE.length; i += 2) {
            if (c < WIDE[i]) return 1;
            if (c <= WIDE[i + 1]) return 2;
        }
        return 1;
    }

    /**
     * Whether some terminal draws {@code c} in no cell: what {@link #cellWidth} gives none, and a
     * soft hyphen, which most draw one cell wide and some hide. Dropping it can only widen a span.
     */
    static boolean mayDrawNoCell(int c) {
        return c == 0x00AD || cellWidth(c) == 0;
    }

    /** The code points {@link #cellWidth} draws in two cells, in ascending ranges of first and last. */
    private static final int[] WIDE = {
            0x1100, 0x115F, 0x231A, 0x231B, 0x2329, 0x232A, 0x23E9, 0x23EC, 0x23F0, 0x23F0,
            0x23F3, 0x23F3, 0x25FD, 0x25FE, 0x2614, 0x2615, 0x2648, 0x2653, 0x267F, 0x267F,
            0x2693, 0x2693, 0x26A1, 0x26A1, 0x26AA, 0x26AB, 0x26BD, 0x26BE, 0x26C4, 0x26C5,
            0x26CE, 0x26CE, 0x26D4, 0x26D4, 0x26EA, 0x26EA, 0x26F2, 0x26F3, 0x26F5, 0x26F5,
            0x26FA, 0x26FA, 0x26FD, 0x26FD, 0x2705, 0x2705, 0x270A, 0x270B, 0x2728, 0x2728,
            0x274C, 0x274C, 0x274E, 0x274E, 0x2753, 0x2755, 0x2757, 0x2757, 0x2795, 0x2797,
            0x27B0, 0x27B0, 0x27BF, 0x27BF, 0x2B1B, 0x2B1C, 0x2B50, 0x2B50, 0x2B55, 0x2B55,
            0x2E80, 0x303E, 0x3041, 0x33FF, 0x3400, 0x4DBF, 0x4E00, 0x9FFF, 0xA000, 0xA4CF,
            0xA960, 0xA97F, 0xAC00, 0xD7A3, 0xF900, 0xFAFF, 0xFE10, 0xFE19, 0xFE30, 0xFE6F,
            0xFF00, 0xFF60, 0xFFE0, 0xFFE6, 0x16FE0, 0x16FE4, 0x17000, 0x18AFF, 0x1B000, 0x1B2FF,
            0x1F004, 0x1F004, 0x1F0CF, 0x1F0CF, 0x1F18E, 0x1F18E, 0x1F191, 0x1F19A, 0x1F200, 0x1F251,
            0x1F300, 0x1F64F, 0x1F680, 0x1F6FF, 0x1F7E0, 0x1F7EB, 0x1F90C, 0x1F9FF, 0x1FA70, 0x1FAFF,
            0x20000, 0x2FFFD, 0x30000, 0x3FFFD,
    };

    /**
     * The raw text as a terminal's screen shows it once its cursor has moved (#1888, #1900): what
     * a character draws overwrites the cells under it and leaves those to its right. A backspace
     * moves one cell left and a carriage return to the start of the line, never past it; a tab
     * moves to the next tab stop, every eight columns until the guest sets its own (HTS and its
     * 8-bit form, TBC, and CTC as VTE reads it; reset by DECST8C and RIS), a line feed to the
     * next line, a vertical tab, form feed or 8-bit IND down a line, an 8-bit NEL to the next
     * line and RI up one. Of the control sequences, those that move the cursor along a line or
     * up or down it (CUF, HPR, CUB, CHA, HPA, CHT, CBT, CUU, CUD, VPR, CNL, CPL, CUP, VPA) and
     * the escapes DECBI and DECFI do so here, a saved position is restored (DECSC and DECRC,
     * SCOSC and SCORC, xterm's 1048 and 1049), REP repeats the character last drawn, and DCH
     * and ICH shift the cells right of the cursor along its row (#1919); the rest move nothing.
     * Rows are counted from where each piece starts, and the cursor stops at its first row as at a
     * terminal's top; a second screen lets it go a terminal's height above that, into blank rows
     * of its own, as on a terminal the piece starts far below the top of (#1957). An absolute row (CUP, VPA) counts from there
     * too, as if the piece started at the top of the screen, and on a second screen from where
     * the first absolute row is, as output that has scrolled addresses it ({@link #absoluteRow},
     * #1916 review). Where xterm and VTE set tab stops differently, a screen reads them as each
     * does ({@link #vteStops}). The alternate screen (xterm's 47, 1047 and 1049) is a region of
     * rows of its own, with its own saved cursor, so what a program draws there neither
     * overwrites the main screen nor is lost.
     * <p>
     * Each cell redacts every raw character written to it, from its {@code start} to its
     * {@code end}, so an overwritten half of a token is never kept beside a marker, nor one a
     * token drawn whole there once left. A row repainted from further down then also redacts
     * what lies between, which fails closed (#1916). A character
     * that draws no cell ({@link #cellWidth}) joins the cell before the cursor and the one last
     * written, and is left out of the view, so it splits no token. A wide character takes two
     * cells, and overwriting either clears the other. Erasing is not modelled: a cell the screen
     * shows blank never holds a token's character, so what this view keeps there only widens a
     * span. Only written cells are kept, each row a treap of them and of runs of blank cells, and
     * each screen's rows a treap of rows and of runs of blank rows, so what a scrub holds grows
     * with what the guest printed and never with how far it moved the cursor, and a shift of
     * cells (DCH, ICH) or rows (DL, IL, SU, SD) costs a split and a join, never a move of every
     * cell or row past it, and reuses the nodes it drops; REP draws at most {@link #MAX_REPEATS_PER_CHAR} cells for each
     * raw character, the rest no more.
     */
    private static final class Screen {
        /** Wider than any terminal: a real one stops its cursor at its last column. */
        static final int MAX_COLUMN = 4096;
        private static final char ESC = '\u001b'; // raw ANSI: read from guest output, never written
        /**
         * Rows past this are where the cursor stays, so no key overflows. A raw character moves the
         * cursor down at most {@link #MAX_COLUMN} rows, so no text a String holds comes near it: a
         * guest cannot pile its lines onto one row, where a line feed would overwrite the last.
         */
        static final long MAX_ROW = (1L << 48) - 1;
        /** The first row of the alternate screen's region, past every row of the main one. */
        static final long ALTERNATE = MAX_ROW + 1;
        static final int MAX_REPEATS_PER_CHAR = 1;
        /** Taller than any terminal: how far above a piece's first row the cursor goes on a screen that lets it. */
        static final int HEADROOM = 4096;
        private static final byte NARROW = 1, WIDE_HEAD = 2, WIDE_TAIL = 3, CLEARED = 4, GAP = 5, ROW = 6;

        private boolean moved;
        /**
         * Whether tab stops are set and cleared as VTE does, else as xterm: VTE also clears every
         * stop on TBC 2 and 5, and reads CTC, which xterm ignores.
         */
        private final boolean vteStops;
        /** Whether a sequence xterm and VTE read differently set or cleared a tab stop. */
        private boolean stopsDiffer;
        /** Whether absolute rows count from the top of the screen, else from the first one used. */
        private final boolean fromTop;
        /**
         * Whether DL, IL, SU and SD shift rows, else leave them as a terminal does outside its
         * margins, SU and SD then moving the cursor as a screen whose top is above every row does.
         */
        private final boolean shiftsRows;
        /** Whether a guest set scrolling margins (DECSTBM), outside which a terminal shifts no row. */
        private boolean margins;
        /** Whether a row shift was one a terminal may not make: after margins were set, or SU or SD, whose top is a guess. */
        private boolean rowShiftsDiffer;
        /**
         * The rows above the piece's first row the cursor may go to: none, as on a terminal the
         * piece starts at the top of, or {@link #HEADROOM}, as on one it starts far below it (#1957).
         */
        private final int headroom;
        /** Whether the cursor was sent above the piece's first row, so a screen with other headroom differs. */
        private boolean aboveFirstRow;
        /** Whether a first absolute row was not on the piece's first row, so counting the other way differs. */
        private boolean absoluteRowsDiffer;
        /** Where the first absolute row of each screen is, counted from the first one used, or unset. */
        private final long[] firstAbsolute = new long[2];
        private long row;
        private int column;
        /** The saved row of each screen, main then alternate, from the base of its region: xterm keeps one per screen. */
        private final long[] savedRow = new long[2];
        private final int[] savedColumn = new int[2];
        /** The first row of the piece in its region: where an absolute row counts from. */
        private long rowBase;
        private boolean alternate;
        private long mainBase;
        /** The alternate screen's base while what was drawn there stays shown (47 never clears), or -1. */
        private long alternateBase = -1;
        /** The cell last written, where some terminals put a mark that follows a cursor move. */
        private int lastSlot = -1;
        private int lastCodePoint = -1;
        private long repeats;

        /**
         * The tab stops a guest set (HTS, TBC), a bit for each column, or null while they are a
         * terminal's own, every eight columns.
         */
        private long[] stops;

        // Each row's cells in column order, a treap of nodes: a written cell is one column wide and
        // a gap a run of blank ones. A node's place is the width of what lies before it, so DCH and
        // ICH split and join a row and never move the cells past them. A cell is a slot: what it
        // shows and the raw characters written to it. Each screen's rows are a treap of the same
        // nodes, a row one high and a gap a run of rows nothing was written to, so DL, IL, SU and
        // SD split and join it as DCH and ICH do a row (#1927). Node 0 is none
        private int[] left = new int[64];
        private int[] right = new int[64];
        private int[] priority = new int[64];
        /** The columns, or rows, a node and the nodes under it take. */
        private long[] size = new long[64];
        private long[] width = new long[64];
        private int[] codePoint = new int[64];
        /** A row's treap of cells. */
        private int[] cells = new int[64];
        private int[] slotStart = new int[64];
        private int[] slotEnd = new int[64];
        private byte[] kind = new byte[64];
        private int nodes = 1;
        /** Subtrees no row holds any more, whose nodes are taken before new ones: what a shift drops. */
        private int[] free = new int[16];
        private int freeCount;
        private long allocated;
        /** What {@link #split} leaves: the first columns, and the rest. */
        private int splitLeft, splitRight;

        /** The treap of each screen's rows, main then alternate, from the first row of its region. */
        private final int[] regions = new int[2];
        /**
         * The rows DL and SU removed, each run a treap of its own. A token drawn whole on one was
         * shown, and SU keeps it in a terminal's scrollback, so the view keeps them all, never reused.
         */
        private int[] removed = new int[8];
        private int removedCount;
        /** The row last looked up and its node, so writing along a row searches once, until rows shift. */
        private long cachedRow = -1;
        private int cachedNode;
        /** Per scrub, so a guest cannot unbalance a treap. */
        private final long seed = ThreadLocalRandom.current().nextLong();

        Screen(int rawLength, boolean fromTop, boolean vteStops, boolean shiftsRows, boolean headroom) {
            this.fromTop = fromTop;
            this.headroom = headroom ? HEADROOM : 0;
            this.shiftsRows = shiftsRows;
            this.vteStops = vteStops;
            repeats = (long) MAX_REPEATS_PER_CHAR * rawLength + MAX_COLUMN;
        }

        /**
         * Whether {@code piece} holds what can move a cursor back or draw a character twice, a
         * screen's only way to differ from the shown text but for blanks: a carriage return not
         * ending a line, a backspace, an 8-bit RI, or a sequence that moves back, repeats or shifts
         * cells (DCH, ICH) or rows (DL, IL, SU, SD). It only looks, so what it misses a screen would
         * miss as well.
         */
        static boolean mayMoveBack(String piece) {
            for (int i = 0; i < piece.length(); i++) {
                char c = piece.charAt(i);
                if (c == '\b' || c == '\u008d' || c == '\r' && (i + 1 == piece.length() || piece.charAt(i + 1) != '\n')) return true;
            }
            if (piece.indexOf(ESC) < 0 && piece.indexOf('\u009b') < 0) return false;
            var controls = BuildOutput.guestControls(piece);
            while (controls.find()) {
                // A control string moves nothing, and its payload can run to megabytes
                if (BuildOutput.payloadStart(piece, controls.start(), controls.end()) < controls.end()) continue;
                var sequence = BuildOutput.parsedSequence(piece, controls.start(), controls.end());
                char last = sequence.charAt(sequence.length() - 1);
                if (sequence.length() == 2 && sequence.charAt(0) == ESC) {
                    if ("86M".indexOf(last) >= 0) return true;
                } else if ("ADFG`HfZubdP@LMST".indexOf(last) >= 0) {
                    return true;
                } else if (last == 'l' && restoresOrLeaves(sequence, 0, sequence.length())) {
                    return true;
                }
            }
            return false;
        }

        /**
         * A progress line rewritten using carriage returns can only affect its own row.
         * Combining marks can extend the source span of a cell on an earlier row, so
         * keep the full screen for those and for controls beyond the ones listed here.
         */
        static boolean independentRows(String[] raw) {
            for (var piece : raw) {
                if (piece == null) continue;
                for (int i = 0; i < piece.length(); ) {
                    int c = piece.codePointAt(i);
                    if (c != '\r' && c != '\b' && (BuildOutput.actsOnTerminal(c) || cellWidth(c) == 0)) return false;
                    i += Character.charCount(c);
                }
            }
            return true;
        }

        /**
         * Render one row at a time to avoid allocating a screen node for every character
         * in a long command log with a few progress lines. Keep the rows in one view so
         * the scrub can still match credentials that span lines.
         */
        static View viewRows(int rawLength, String[] raw) {
            var view = new View(rawLength);
            boolean moved = false;
            int offset = 0;
            for (var piece : raw) {
                if (piece == null) continue;
                for (int start = 0; start < piece.length(); ) {
                    int end = piece.indexOf('\n', start);
                    if (end < 0) end = piece.length();
                    if (plainRow(piece, start, end)) {
                        view.startRow();
                        for (int i = start; i < end; i++) view.append(piece.charAt(i), offset + i, offset + i);
                    } else if (start < end) {
                        var screen = new Screen(end - start, true, false, true, false);
                        screen.print(piece.substring(start, end), offset + start);
                        moved |= screen.moved();
                        screen.appendView(view);
                    }
                    start = end + 1;
                }
                offset += piece.length();
            }
            return moved ? view : null;
        }

        private static boolean plainRow(String piece, int start, int end) {
            if (start == end || end - start > MAX_COLUMN) return false;
            for (int i = start; i < end; i++) {
                char c = piece.charAt(i);
                if (c < ' ' || c > '~') return false;
            }
            return true;
        }

        /** Whether a sequence is a private mode reset that leaves the alternate screen or restores a cursor xterm saved. */
        private static boolean restoresOrLeaves(String piece, int start, int end) {
            int from = start + (piece.charAt(start) == ESC ? 2 : 1);
            if (from >= end - 1 || piece.charAt(from) != '?') return false;
            for (var mode : piece.substring(from + 1, end - 1).split(";", -1)) {
                int m = mode(mode);
                if (m == 47 || m == 1047 || m == 1048 || m == 1049) return true;
            }
            return false;
        }

        /** A private mode's number as a terminal reads it, leading zeros and all, or -1. */
        private static int mode(String digits) {
            int first = 0;
            while (first < digits.length() && digits.charAt(first) == '0') first++;
            if (digits.length() - first > 6) return -1;
            int value = 0;
            for (int i = first; i < digits.length(); i++) {
                char d = digits.charAt(i);
                if (d < '0' || d > '9') return -1;
                value = value * 10 + d - '0';
            }
            return value;
        }

        /** Whether the cursor ever moved back, or REP drew what the shown text does not show. */
        boolean moved() {
            return moved;
        }

        /** Prints {@code piece}, which starts at {@code offset} in the raw text, on its own rows. */
        void print(String piece, int offset) {
            // A piece starts on a line of its own, below the last
            alternate = false;
            rowBase = Math.min(size[regions[0]] + headroom, MAX_ROW);
            row = rowBase;
            column = 0;
            Arrays.fill(savedRow, 0);
            Arrays.fill(firstAbsolute, Long.MIN_VALUE);
            Arrays.fill(savedColumn, 0);
            lastSlot = -1;
            lastCodePoint = -1;
            var controls = BuildOutput.guestControls(piece);
            int pos = 0;
            while (pos < piece.length()) {
                int next = controls.find(pos) ? controls.start() : piece.length();
                for (int i = pos; i < next; ) {
                    int c = piece.codePointAt(i);
                    int width = Character.charCount(c);
                    put(c, offset + i, offset + i + width - 1);
                    i += width;
                }
                if (next == piece.length()) break;
                // The controls within it, acted on as a terminal reads them, before the sequence ends.
                // A control string moves nothing
                int end = controls.end();
                int payload = BuildOutput.payloadStart(piece, next, end);
                for (int i = next; i < payload; i++) {
                    char c = piece.charAt(i);
                    if (BuildOutput.actsWithinSequence(c)) put(c, offset + i, offset + i);
                }
                if (payload == end) {
                    var sequence = BuildOutput.parsedSequence(piece, next, end);
                    sequence(sequence, 0, sequence.length(), offset + next, offset + end - 1);
                }
                pos = end;
            }
        }

        private void put(int c, int from, int to) {
            switch (c) {
                case '\n' -> {
                    nextLine();
                    return;
                }
                case '\r' -> {
                    move(row, 0);
                    return;
                }
                case '\b' -> {
                    move(row, column - 1);
                    return;
                }
                case '\t' -> {
                    move(row, nextStop(1));
                    return;
                }
                case 0x0B, 0x0C, 0x84 -> {
                    // A vertical tab, a form feed or an 8-bit IND
                    move(row + 1, column);
                    return;
                }
                case 0x85 -> {
                    nextLine();
                    return;
                }
                case 0x8D -> {
                    move(row - 1, column);
                    return;
                }
                case 0x88 -> {
                    // An 8-bit HTS, as ESC H
                    setStop();
                    return;
                }
                default -> {
                }
            }
            if (BuildOutput.actsOnTerminal(c)) return;
            int width = cellWidth(c);
            if (width == 0) {
                // On the cell before the cursor, and on the one last written, which some terminals pick
                if (column > 0) widen(slot(row, column - 1), from, to);
                widen(lastSlot, from, to);
                return;
            }
            if (column + width > MAX_COLUMN) return;
            clear(row, column);
            if (width == 2) clear(row, column + 1);
            lastSlot = write(row, column, c, width == 2 ? WIDE_HEAD : NARROW, from, to);
            if (width == 2) write(row, column + 1, c, WIDE_TAIL, from, to);
            lastCodePoint = c;
            column += width;
        }

        /**
         * A control sequence or escape from {@code start} to {@code end} of {@code piece}, as a
         * terminal parses it ({@link BuildOutput#parsedSequence}), from {@code rawFrom} to {@code rawTo} of the raw text.
         */
        private void sequence(String piece, int start, int end, int rawFrom, int rawTo) {
            char first = piece.charAt(start);
            char last = piece.charAt(end - 1);
            if (first == ESC && end - start == 2) {
                switch (last) {
                    case '7' -> save();
                    case '8' -> restore();
                    case 'M' -> move(row - 1, column);
                    case 'D' -> move(row + 1, column);
                    case 'E' -> nextLine();
                    // DECBI and DECFI: back and forward a column, as xterm moves them
                    case '6' -> move(row, column - 1);
                    case '9' -> move(row, column + 1);
                    case 'H' -> setStop();
                    // RIS: a full reset puts back a terminal's own tab stops
                    case 'c' -> stops = null;
                    default -> {
                    }
                }
                return;
            }
            boolean csi = first == '\u009b' || first == ESC && piece.charAt(start + 1) == '[';
            if (!csi) return;
            int from = start + (first == '\u009b' ? 1 : 2);
            if (from < end - 1 && piece.charAt(from) == '?' && (last == 'h' || last == 'l')) {
                for (var mode : piece.substring(from + 1, end - 1).split(";", -1)) privateMode(mode, last == 'h');
                return;
            }
            // DECST8C: a tab stop every eight columns again
            if (from < end - 1 && piece.charAt(from) == '?' && last == 'W' && mode(piece.substring(from + 1, end - 1)) == 5) {
                stops = null;
                return;
            }
            // Private (?, >, =, <) and intermediate bytes make another sequence of the same letter
            for (int i = from; i < end - 1; i++) {
                char p = piece.charAt(i);
                if (p != ';' && (p < '0' || p > '9')) return;
            }
            var numbers = piece.substring(from, end - 1).split(";", -1);
            int n = number(numbers, 0);
            switch (last) {
                case 'A' -> move(row - n, column);
                case 'B', 'e' -> move(row + n, column);
                case 'C', 'a' -> move(row, column + n);
                case 'I' -> move(row, nextStop(n));
                case 'Z' -> move(row, previousStop(n));
                case 'g' -> clearStops(mode(numbers[0]));
                case 'W' -> tabulationControl(mode(numbers[0]));
                case 'P' -> deleteCells(n);
                case '@' -> insertCells(n);
                // DECSTBM: a terminal shifts no row outside the margins, which are not modelled
                case 'r' -> margins = true;
                // IL and DL put the cursor at the line's start, as xterm does
                case 'L' -> {
                    if (shiftRows(false)) {
                        insertRows(row, n);
                        column = 0;
                    }
                }
                case 'M' -> {
                    if (shiftRows(false)) {
                        deleteRows(row, n);
                        column = 0;
                    }
                }
                // SU and SD scroll from the screen's top and leave the cursor where it is. The
                // highest row the cursor may reach stands for the top, as the piece's first row does
                // for an absolute row, but is not known to be it: the other screen reads the top as
                // above every row, where scrolling moves the cursor along fixed rows instead
                case 'S' -> {
                    if (shiftRows(true)) deleteRows(top(), n);
                    else if (!margins) row = Math.min(row + n, lastRegionRow());
                }
                case 'T' -> {
                    // With more parameters, or an explicit 0, xterm reads it as mouse tracking, VTE as SD 1
                    boolean tracking = !numbers[0].isEmpty() && mode(numbers[0]) == 0;
                    if (numbers.length == 1 && shiftRows(true)) insertRows(top(), n);
                    else if (numbers.length == 1 && !margins && !tracking) move(row - n, column);
                }
                case 'D' -> move(row, column - n);
                case 'E' -> {
                    move(row + n, column);
                    column = 0;
                }
                case 'F' -> move(row - n, 0);
                case 'G', '`' -> move(row, n - 1);
                case 'H', 'f' -> move(absoluteRow(n), number(numbers, 1) - 1);
                case 'd' -> move(absoluteRow(n), column);
                case 's' -> save();
                case 'u' -> restore();
                case 'b' -> repeat(n, rawFrom, rawTo);
                default -> {
                }
            }
        }

        /**
         * Where absolute row {@code n} is. Whether the piece started at the top of the screen is
         * not known: a program that addresses rows usually clears it first, and one whose output
         * has scrolled addresses rows from a top long gone. So one screen counts from the piece's
         * first row and another from where its first absolute row is, and both are scrubbed.
         */
        private long absoluteRow(int n) {
            int screen = alternate ? 1 : 0;
            if (firstAbsolute[screen] == Long.MIN_VALUE) {
                firstAbsolute[screen] = row - (n - 1);
                // Where both count from the same row, the two screens are one
                if (firstAbsolute[screen] != rowBase) absoluteRowsDiffer = true;
            }
            return (fromTop ? rowBase : firstAbsolute[screen]) + n - 1;
        }

        /** Whether a screen counting absolute rows the other way can differ from this one. */
        boolean absoluteRowsMayDiffer() {
            return absoluteRowsDiffer;
        }

        /** Whether this screen makes a row shift, noting one a terminal may not make: {@code uncertain}, or margins are set. */
        private boolean shiftRows(boolean uncertain) {
            if (margins || uncertain) rowShiftsDiffer = true;
            return shiftsRows;
        }

        /** Whether a screen leaving rows where they are can differ from this one. */
        boolean rowShiftsMayDiffer() {
            return rowShiftsDiffer;
        }

        /** An xterm private mode set or reset that saves or restores the cursor or swaps the screen. */
        private void privateMode(String mode, boolean set) {
            switch (mode(mode)) {
                case 1048 -> {
                    if (set) save(); else restore();
                }
                case 1049 -> {
                    if (set) {
                        save();
                        // xterm clears the alternate screen as it enters it
                        if (!alternate) alternateBase = -1;
                        switchScreen(true);
                    } else {
                        switchScreen(false);
                        restore();
                    }
                }
                case 1047 -> {
                    switchScreen(set);
                    // xterm clears the alternate screen as it leaves it
                    if (!set) alternateBase = -1;
                }
                case 47 -> switchScreen(set);
                default -> {
                }
            }
        }

        /**
         * Onto the alternate screen's region, past every row of its own drawn before unless what
         * was drawn there is still shown, or back to the main one. The cursor keeps its place on
         * the screen, and going back may overwrite.
         */
        private void switchScreen(boolean toAlternate) {
            if (alternate == toAlternate) return;
            long fromBase = row - rowBase;
            alternate = toAlternate;
            if (alternate) {
                mainBase = rowBase;
                if (alternateBase < 0) {
                    // A cleared alternate screen: its absolute rows count afresh, never from rows it left
                    alternateBase = Math.min(ALTERNATE + size[regions[1]] + headroom, lastRegionRow());
                    firstAbsolute[1] = Long.MIN_VALUE;
                } else {
                    moved = true;
                }
                rowBase = alternateBase;
            } else {
                rowBase = mainBase;
                moved = true;
            }
            row = Math.min(rowBase + fromBase, lastRegionRow());
        }

        /** The highest row the cursor may reach: blank rows above the piece, never those of a piece before it. */
        private long top() {
            return rowBase - headroom;
        }

        /** Whether a screen with the other headroom can differ from this one. */
        boolean aboveFirstRowMayDiffer() {
            return aboveFirstRow;
        }

        private long lastRegionRow() {
            return alternate ? ALTERNATE + MAX_ROW : MAX_ROW;
        }

        /** REP: the character last drawn, {@code n} times more, as drawn by the sequence itself. */
        private void repeat(int n, int from, int to) {
            moved = true;
            if (lastCodePoint < 0) return;
            for (int i = 0; i < n && repeats > 0; i++, repeats--) put(lastCodePoint, from, to);
        }

        /** Parameter {@code i}, 1 when missing or 0, as a terminal reads it, at most a column's worth. */
        private static int number(String[] numbers, int i) {
            if (i >= numbers.length || numbers[i].isEmpty()) return 1;
            int first = 0;
            while (first < numbers[i].length() && numbers[i].charAt(first) == '0') first++;
            var digits = numbers[i].substring(first);
            if (digits.isEmpty()) return 1;
            return digits.length() > 6 ? MAX_COLUMN : Math.min(Integer.parseInt(digits), MAX_COLUMN);
        }

        /**
         * Moving back, up or left, is what lets a character overwrite another: until something
         * does, the screen shows what the shown text does, with blanks where it moved ahead.
         */
        private void move(long toRow, int toColumn) {
            if (toRow < rowBase) aboveFirstRow = true;
            long newRow = Math.max(top(), Math.min(toRow, lastRegionRow()));
            int newColumn = Math.max(0, Math.min(toColumn, MAX_COLUMN));
            if (newRow < row || newRow == row && newColumn < column) moved = true;
            row = newRow;
            column = newColumn;
        }

        /** A line feed, NEL or CNL: down a line, to its start, overwriting only after a move back up. */
        private void nextLine() {
            row = Math.min(row + 1, lastRegionRow());
            column = 0;
        }

        private void save() {
            int screen = alternate ? 1 : 0;
            savedRow[screen] = row - rowBase;
            savedColumn[screen] = column;
        }

        private void restore() {
            int screen = alternate ? 1 : 0;
            move(rowBase + savedRow[screen], savedColumn[screen]);
        }

        /** The column of the {@code n}th tab stop right of the cursor, or the last column when there are fewer. */
        private int nextStop(int n) {
            if (stops == null) return (int) Math.min((column / 8 + (long) n) * 8, MAX_COLUMN);
            // A word at a time: as many stops as columns cost one count per 64 of them
            int from = column + 1;
            for (int word = from >>> 6; word < stops.length; word++) {
                long bits = stops[word];
                if (word == from >>> 6) bits &= -1L << (from & 63);
                int count = Long.bitCount(bits);
                if (n <= count) {
                    for (int i = 1; i < n; i++) bits &= bits - 1;
                    return word * 64 + Long.numberOfTrailingZeros(bits);
                }
                n -= count;
            }
            return MAX_COLUMN;
        }

        /** The column of the {@code n}th tab stop left of the cursor, or the first when there are fewer. */
        private int previousStop(int n) {
            if (stops == null) return (int) Math.max(((column + 7) / 8 - (long) n) * 8, 0);
            int to = column - 1;
            for (int word = to >>> 6; to >= 0 && word >= 0; word--) {
                long bits = stops[word];
                if (word == to >>> 6 && (to & 63) < 63) bits &= (1L << ((to & 63) + 1)) - 1;
                int count = Long.bitCount(bits);
                if (n <= count) {
                    for (int i = 1; i < n; i++) bits &= ~Long.highestOneBit(bits);
                    return word * 64 + 63 - Long.numberOfLeadingZeros(bits);
                }
                n -= count;
            }
            return 0;
        }

        /** HTS: a tab stop at the cursor's column. */
        private void setStop() {
            if (stops == null) {
                stops = new long[MAX_COLUMN / 64 + 1];
                for (int c = 8; c < MAX_COLUMN; c += 8) stops[c >>> 6] |= 1L << c;
            }
            stops[column >>> 6] |= 1L << column;
        }

        /** TBC: 0 clears the tab stop at the cursor's column and 3 every one, and so do 2 and 5 on VTE. */
        private void clearStops(int which) {
            if (which == 2 || which == 5) stopsDiffer = true;
            if (which == 3 || vteStops && (which == 2 || which == 5)) {
                stops = new long[MAX_COLUMN / 64 + 1];
            } else if (which == 0) {
                clearStop();
            }
        }

        /** CTC, which only VTE reads: 0 sets a tab stop at the cursor's column, 2 clears it, 4 and 5 clear every one. */
        private void tabulationControl(int which) {
            stopsDiffer = true;
            if (!vteStops) return;
            switch (which) {
                case 0 -> setStop();
                case 2 -> clearStop();
                case 4, 5 -> stops = new long[MAX_COLUMN / 64 + 1];
                default -> {
                }
            }
        }

        private void clearStop() {
            setStop();
            stops[column >>> 6] &= ~(1L << column);
        }

        /** Whether a screen setting tab stops as the other terminal does can differ from this one. */
        boolean tabStopsMayDiffer() {
            return stopsDiffer;
        }

        /** DCH: deletes {@code n} cells from the cursor's, and those right of them move left as many. */
        private void deleteCells(int n) {
            int root = root(row);
            if (column >= size[root]) return;
            setRoot(row, delete(root, column, n));
            moved = true;
        }

        /** ICH: {@code n} blank cells at the cursor's, which push those right of them off the line's end. */
        private void insertCells(int n) {
            int root = root(row);
            if (column >= size[root]) return;
            setRoot(row, insert(root, column, n, MAX_COLUMN));
            moved = true;
        }

        /** DL, or SU from {@code atRow}: removes {@code n} rows, kept for the view, and those below move up as many. */
        private void deleteRows(long atRow, int n) {
            int screen = region(atRow);
            long at = atRow - regionStart(screen);
            moved = true;
            if (at >= size[regions[screen]]) return;
            split(regions[screen], at);
            int before = splitLeft;
            split(splitRight, n);
            if (removedCount == removed.length) removed = Arrays.copyOf(removed, removedCount * 2);
            removed[removedCount++] = splitLeft;
            regions[screen] = merge(before, splitRight);
            cachedRow = -1;
        }

        /** IL, or SD from {@code atRow}: {@code n} blank rows, which push those below down as many. */
        private void insertRows(long atRow, int n) {
            int screen = region(atRow);
            long at = atRow - regionStart(screen);
            moved = true;
            if (at >= size[regions[screen]]) return;
            regions[screen] = insert(regions[screen], at, n, MAX_ROW + 1);
            cachedRow = -1;
        }

        /** The screen whose region holds {@code atRow}: 0 for the main one, 1 for the alternate. */
        private static int region(long atRow) {
            return atRow >= ALTERNATE ? 1 : 0;
        }

        private static long regionStart(int screen) {
            return screen == 1 ? ALTERNATE : 0;
        }

        /** Drops {@code n} columns or rows of {@code root}'s from {@code at}, returning its root. */
        private int delete(int root, long at, long n) {
            split(root, at);
            int before = splitLeft;
            split(splitRight, n);
            discard(splitLeft);
            return merge(before, splitRight);
        }

        /** A gap {@code n} wide at {@code at} in {@code root}, dropping what it pushes past {@code limit}, returning its root. */
        private int insert(int root, long at, long n, long limit) {
            split(root, at);
            int after = splitRight;
            root = merge(merge(splitLeft, node(n, GAP)), after);
            if (size[root] > limit) {
                split(root, limit);
                discard(splitRight);
                root = splitLeft;
            }
            return root;
        }

        /** Puts {@code node}, one wide, at {@code at} in {@code root}, where none is, returning its root. */
        private int place(int root, long at, int node) {
            long columns = size[root];
            // Past the last one, after the blanks before it
            if (at >= columns) return merge(root, at > columns ? merge(node(at - columns, GAP), node) : node);
            // In a gap: the blank it takes is dropped
            split(root, at);
            int before = splitLeft;
            split(splitRight, 1);
            discard(splitLeft);
            return merge(merge(before, node), splitRight);
        }

        /** Overwriting either cell of a wide character clears the other. */
        private void clear(long atRow, int at) {
            int slot = slot(atRow, at);
            if (slot < 0) return;
            if (kind[slot] == WIDE_HEAD) {
                int tail = slot(atRow, at + 1);
                if (tail >= 0 && kind[tail] == WIDE_TAIL) kind[tail] = CLEARED;
            } else if (kind[slot] == WIDE_TAIL && at > 0) {
                int head = slot(atRow, at - 1);
                if (head >= 0 && kind[head] == WIDE_HEAD) kind[head] = CLEARED;
            }
        }

        /** Writes {@code c} at a cell, which keeps every raw character written to it: its slot. */
        private int write(long atRow, int at, int c, byte cellKind, int from, int to) {
            int root = root(atRow);
            int slot = slot(atRow, at);
            if (slot >= 0) {
                // Everything it held, from any row: what a token once drawn whole there left is
                // redacted with it, though a row repainted from further down then takes what lies between
                slotStart[slot] = Math.min(slotStart[slot], from);
                slotEnd[slot] = Math.max(slotEnd[slot], to);
            } else {
                slot = node(1, cellKind);
                slotStart[slot] = from;
                slotEnd[slot] = to;
                setRoot(atRow, place(root, at, slot));
            }
            codePoint[slot] = c;
            kind[slot] = cellKind;
            return slot;
        }

        private void widen(int slot, int from, int to) {
            if (slot < 0) return;
            slotStart[slot] = Math.min(slotStart[slot], from);
            slotEnd[slot] = Math.max(slotEnd[slot], to);
        }

        /** The slot written at a cell, or -1. */
        private int slot(long atRow, long at) {
            int node = find(root(atRow), at);
            return node == 0 || kind[node] == GAP ? -1 : node;
        }

        /** The node of {@code root}'s treap that takes column, or row, {@code at}, gap or not, or 0 past its end. */
        private int find(int root, long at) {
            int node = root;
            while (node != 0) {
                long before = size[left[node]];
                if (at < before) {
                    node = left[node];
                } else if (at < before + width[node]) {
                    return node;
                } else {
                    at -= before + width[node];
                    node = right[node];
                }
            }
            return 0;
        }

        /** A node {@code columns} wide, at a priority the guest cannot guess: a discarded one, else a new one. */
        private int node(long columns, byte nodeKind) {
            int node;
            if (freeCount > 0) {
                // Its children, and a row's cells, are freed as it is taken, so dropping a subtree costs nothing at once
                node = free[--freeCount];
                discard(left[node]);
                discard(right[node]);
                if (kind[node] == ROW) discard(cells[node]);
                if (node == lastSlot) lastSlot = -1;
                if (node == cachedNode) cachedRow = -1;
            } else {
                node = newNode();
            }
            left[node] = 0;
            right[node] = 0;
            priority[node] = (int) mix(seed + ++allocated);
            width[node] = columns;
            size[node] = columns;
            kind[node] = nodeKind;
            cells[node] = 0;
            return node;
        }

        /** Gives {@code subtree}'s nodes back, none of which any row holds now. */
        private void discard(int subtree) {
            if (subtree == 0) return;
            if (freeCount == free.length) free = Arrays.copyOf(free, freeCount * 2);
            free[freeCount++] = subtree;
        }

        private int newNode() {
            if (nodes == left.length) {
                int capacity = nodes * 2;
                left = Arrays.copyOf(left, capacity);
                right = Arrays.copyOf(right, capacity);
                priority = Arrays.copyOf(priority, capacity);
                size = Arrays.copyOf(size, capacity);
                width = Arrays.copyOf(width, capacity);
                codePoint = Arrays.copyOf(codePoint, capacity);
                cells = Arrays.copyOf(cells, capacity);
                slotStart = Arrays.copyOf(slotStart, capacity);
                slotEnd = Arrays.copyOf(slotEnd, capacity);
                kind = Arrays.copyOf(kind, capacity);
            }
            return nodes++;
        }

        private void resize(int node) {
            size[node] = size[left[node]] + width[node] + size[right[node]];
        }

        /** {@code a}'s columns, then {@code b}'s. */
        private int merge(int a, int b) {
            if (a == 0) return b;
            if (b == 0) return a;
            if (priority[a] > priority[b]) {
                int joined = merge(right[a], b);
                right[a] = joined;
                resize(a);
                return a;
            }
            int joined = merge(a, left[b]);
            left[b] = joined;
            resize(b);
            return b;
        }

        /** Splits {@code node}'s columns into the first {@code at} and the rest, a gap across them in two. */
        private void split(int node, long at) {
            splitAtBoundary(cut(node, at), at);
        }

        /**
         * Makes {@code at} a node boundary in the treap rooted at {@code root}, returning its root: a
         * gap across it ends there, and the rest goes in as a gap of its own at a fresh priority.
         * Copying the gap's priority instead would keep the heap order but tie every piece of a gap
         * split many times, and a treap of tied priorities is as deep as it holds them.
         */
        private int cut(int root, long at) {
            long rest = shorten(root, at);
            if (rest == 0) return root;
            splitAtBoundary(root, at);
            int before = splitLeft;
            int after = splitRight;
            return merge(merge(before, node(rest, GAP)), after);
        }

        /** Ends the gap across {@code at} there, returning how many columns it lost: 0 when none spans it. */
        private long shorten(int node, long at) {
            if (node == 0) return 0;
            long before = size[left[node]];
            long lost;
            if (at < before) {
                lost = shorten(left[node], at);
            } else if (at >= before + width[node]) {
                lost = shorten(right[node], at - before - width[node]);
            } else if (at == before) {
                return 0;
            } else {
                lost = before + width[node] - at;
                width[node] = at - before;
            }
            size[node] -= lost;
            return lost;
        }

        /** Splits {@code node}'s columns into the first {@code at} and the rest, {@code at} falling between two nodes. */
        private void splitAtBoundary(int node, long at) {
            if (node == 0) {
                splitLeft = 0;
                splitRight = 0;
                return;
            }
            long before = size[left[node]];
            if (at <= before) {
                splitAtBoundary(left[node], at);
                left[node] = splitRight;
                resize(node);
                splitRight = node;
            } else {
                splitAtBoundary(right[node], at - before - width[node]);
                right[node] = splitLeft;
                resize(node);
                splitLeft = node;
            }
        }

        /** The depth of the deepest treap, of rows or of a row's cells. */
        int depth() {
            int deepest = 0;
            for (int region : regions) {
                deepest = Math.max(deepest, depth(region));
                for (int node : rows(region)) deepest = Math.max(deepest, depth(cells[node]));
            }
            return deepest;
        }

        private int depth(int node) {
            return node == 0 ? 0 : 1 + Math.max(depth(left[node]), depth(right[node]));
        }

        /** Whether every treap, of rows or of a row's cells, has no node above one of higher priority, which keeps it shallow. */
        boolean heapOrdered() {
            for (int region : regions) {
                if (region != 0 && !heapOrdered(region)) return false;
                for (int node : rows(region)) if (cells[node] != 0 && !heapOrdered(cells[node])) return false;
            }
            return true;
        }

        private boolean heapOrdered(int node) {
            for (int child : new int[] {left[node], right[node]}) {
                if (child != 0 && (priority[child] > priority[node] || !heapOrdered(child))) return false;
            }
            return true;
        }

        /** The root of {@code atRow}'s treap, 0 while nothing was written there. */
        private int root(long atRow) {
            return cells[row(atRow)];
        }

        private void setRoot(long atRow, int root) {
            int node = row(atRow);
            if (node == 0) {
                int screen = region(atRow);
                node = node(1, ROW);
                regions[screen] = place(regions[screen], atRow - regionStart(screen), node);
                cachedRow = atRow;
                cachedNode = node;
            }
            cells[node] = root;
        }

        /** {@code atRow}'s node, or 0 while nothing was written there. */
        private int row(long atRow) {
            if (atRow == cachedRow) return cachedNode;
            int screen = region(atRow);
            int node = find(regions[screen], atRow - regionStart(screen));
            if (node != 0 && kind[node] != ROW) node = 0;
            if (node != 0) {
                cachedRow = atRow;
                cachedNode = node;
            }
            return node;
        }

        /** The rows of each of {@code roots}, in order, without the gaps between them. */
        private int[] rows(int... roots) {
            var rows = new int[16];
            int count = 0;
            var path = new int[64];
            for (int root : roots) {
                int depth = 0;
                int node = root;
                // The way down kept on a stack: a treap is shallow, not balanced
                while (node != 0 || depth > 0) {
                    while (node != 0) {
                        if (depth == path.length) path = Arrays.copyOf(path, depth * 2);
                        path[depth++] = node;
                        node = left[node];
                    }
                    node = path[--depth];
                    if (kind[node] == ROW) {
                        if (count == rows.length) rows = Arrays.copyOf(rows, count * 2);
                        rows[count++] = node;
                    }
                    node = right[node];
                }
            }
            return Arrays.copyOf(rows, count);
        }

        /** The murmur3 finalizer: every bit of its input reaches every bit of a priority. */
        private static long mix(long h) {
            h ^= h >>> 33;
            h *= 0xff51afd7ed558ccdL;
            h ^= h >>> 33;
            h *= 0xc4ceb9fe1a85ec53L;
            return h ^ h >>> 33;
        }

        /** What the screen shows, row by row, and the raw characters each of its characters redacts. */
        View view() {
            var view = new View(nodes + nodes / 8 + 16);
            appendView(view);
            return view;
        }

        private void appendView(View view) {
            // Each row ends at a line break, so the order rows are taken in joins none
            var roots = Arrays.copyOf(removed, removedCount + 2);
            roots[removedCount] = regions[0];
            roots[removedCount + 1] = regions[1];
            var rows = rows(roots);
            var path = new int[64];
            for (int r = 0; r < rows.length; r++) {
                int node = cells[rows[r]];
                // A row whose cells were all deleted shows nothing
                if (node == 0) continue;
                // Rows nothing was written to show blank, which ends a token as a line break does
                view.startRow();
                boolean blank = false;
                int depth = 0;
                // In column order, the way down kept on a stack: a treap is shallow, not balanced
                while (node != 0 || depth > 0) {
                    while (node != 0) {
                        if (depth == path.length) path = Arrays.copyOf(path, depth * 2);
                        path[depth++] = node;
                        node = left[node];
                    }
                    node = path[--depth];
                    switch (kind[node]) {
                        case NARROW, WIDE_HEAD -> {
                            for (char half : Character.toChars(codePoint[node])) view.append(half, slotStart[node], slotEnd[node]);
                        }
                        case CLEARED -> view.append(' ', slotStart[node], slotEnd[node]);
                        // Cells nothing was written to show blank too, one for any run
                        case GAP -> {
                            if (!blank) view.append(' ', -1, -1);
                        }
                        default -> {
                        }
                    }
                    blank = kind[node] == GAP;
                    node = right[node];
                }
            }
        }
    }

    /** A view of the raw text, and for each character the raw ones it redacts, -1 for none. */
    private static final class View {
        final StringBuilder text;
        int[] start;
        int[] end;
        private boolean hasRow;

        View(int capacity) {
            text = new StringBuilder(capacity);
            start = new int[capacity];
            end = new int[capacity];
        }

        void startRow() {
            if (hasRow) append('\n', -1, -1);
            hasRow = true;
        }

        void append(char c, int from, int to) {
            int i = text.length();
            if (i == start.length) {
                start = Arrays.copyOf(start, i * 2 + 1);
                end = Arrays.copyOf(end, i * 2 + 1);
            }
            start[i] = from;
            end[i] = to;
            text.append(c);
        }
    }

    /**
     * Adds to {@code spans}, in the shown text, what a scrub of {@code view} redacts. Its character
     * {@code i} redacts the raw text from {@code startIn[i]} to {@code endIn[i]}, inclusive, both
     * null for the raw text itself; {@code source} maps the shown text to it. Whether any redacts a
     * character the shown scrub's {@code seen} spans leave.
     */
    private static boolean addSpans(CharSequence view, int[] startIn, int[] endIn, int[] source,
                                    List<Span> seen, List<Span> spans) {
        boolean wider = false;
        // Both earliest first, the shown ones swept once with a cursor as these advance
        int cursor = 0;
        for (var span : scrub(view.toString(), Map.of()).spans) {
            if (span.start() >= span.end()) continue;
            int rawStart = span.start();
            int rawEnd = span.end();
            if (startIn != null) {
                // A view's characters need not be in raw order: a span takes all its cells' sources
                rawStart = Integer.MAX_VALUE;
                rawEnd = 0;
                for (int i = span.start(); i < span.end(); i++) {
                    if (startIn[i] < 0) continue;
                    rawStart = Math.min(rawStart, startIn[i]);
                    rawEnd = Math.max(rawEnd, endIn[i] + 1);
                }
                if (rawStart > rawEnd) continue;
            }
            int start = firstShownFrom(source, rawStart);
            int end = firstShownFrom(source, rawEnd);
            if (start >= end) continue;
            while (cursor < seen.size() && seen.get(cursor).end() <= start) cursor++;
            if (!covered(seen, cursor, start, end)) wider = true;
            spans.add(new Span(start, end, span.label()));
        }
        return wider;
    }

    /** The first shown character at or after {@code rawIndex} in the raw text, or past the last. */
    private static int firstShownFrom(int[] source, int rawIndex) {
        int low = 0, high = source.length;
        while (low < high) {
            int mid = (low + high) >>> 1;
            if (source[mid] < rawIndex) low = mid + 1; else high = mid;
        }
        return low;
    }

    /**
     * Whether {@code sorted}, earliest first, redact every character from {@code start} to
     * {@code end}, looking from {@code from}: none before it ends after {@code start}.
     */
    private static boolean covered(List<Span> sorted, int from, int start, int end) {
        int at = start;
        for (int i = from; i < sorted.size() && sorted.get(i).start() <= at; i++) {
            at = Math.max(at, sorted.get(i).end());
            if (at >= end) return true;
        }
        return at >= end;
    }

    /** A redaction: what it replaced, from {@code start} to {@code end} of the text first given. */
    private record Span(int start, int end, String label) {}

    /**
     * Text being scrubbed, the known values first and then each pattern in turn over what the last
     * left, and what each step redacted of the text first given. Each character keeps where it came
     * from; a marker's span all that it replaced, so a later match that takes in an earlier
     * marker redacts the original text under both.
     */
    private static final class Scrub {
        String text;
        private final boolean trackSpans;
        /** Null while nothing is replaced: each character is then its own origin. */
        int[] from;
        int[] to;
        /**
         * Earliest first. Each claims only redacted characters; two regions of one pass that take in
         * the same marker can overlap, which every reader accepts.
         */
        List<Span> spans = new ArrayList<>();
        final Map<String, Integer> hits = new LinkedHashMap<>();
        /** Spans visited keeping {@link #spans}: linear in the matches, which a test pins. */
        long work;

        Scrub(String text, boolean trackSpans) {
            this.text = text;
            this.trackSpans = trackSpans;
        }

        private int from(int i) {
            return from == null ? i : from[i];
        }

        private int to(int i) {
            return to == null ? i + 1 : to[i];
        }

        /** Replace each of {@code regions}, start and end in the current text, in order and apart, by {@code label}'s marker. */
        void replace(List<int[]> regions, String label) {
            if (regions == null || regions.isEmpty()) return;
            hits.merge(label, regions.size(), Integer::sum);
            var marker = marker(label);
            var next = new StringBuilder(text.length());
            if (!trackSpans) {
                int pos = 0;
                for (var region : regions) {
                    next.append(text, pos, region[0]).append(marker);
                    pos = region[1];
                }
                next.append(text, pos, text.length());
                text = next.toString();
                return;
            }
            var nextFrom = new int[text.length() + regions.size() * marker.length()];
            var nextTo = new int[nextFrom.length];
            int pos = 0;
            int outPos = 0;
            var added = new ArrayList<Span>(regions.size());
            int markerLen = marker.length();
            for (var region : regions) {
                int rStart = region[0];
                int rEnd = region[1];
                next.append(text, pos, rStart);
                if (from == null) {
                    for (int i = pos; i < rStart; i++) {
                        nextFrom[outPos] = i;
                        nextTo[outPos] = i + 1;
                        outPos++;
                    }
                } else {
                    int spanLen = rStart - pos;
                    System.arraycopy(from, pos, nextFrom, outPos, spanLen);
                    System.arraycopy(to, pos, nextTo, outPos, spanLen);
                    outPos += spanLen;
                }
                int start = from(rStart);
                int end = to(rEnd - 1);
                added.add(new Span(start, end, label));
                next.append(marker);
                Arrays.fill(nextFrom, outPos, outPos + markerLen, start);
                Arrays.fill(nextTo, outPos, outPos + markerLen, end);
                outPos += markerLen;
                pos = rEnd;
            }
            int tailLen = text.length() - pos;
            next.append(text, pos, text.length());
            if (from == null) {
                for (int i = pos; i < text.length(); i++) {
                    nextFrom[outPos] = i;
                    nextTo[outPos] = i + 1;
                    outPos++;
                }
            } else {
                System.arraycopy(from, pos, nextFrom, outPos, tailLen);
                System.arraycopy(to, pos, nextTo, outPos, tailLen);
            }
            text = next.toString();
            from = nextFrom;
            to = nextTo;
            spans = merged(spans, added);
        }

        /**
         * {@code old} and {@code added}, both earliest first, in one pass: an old span inside an
         * added one was swallowed by its match, and every other is kept. A match takes in a
         * marker whole, so none overlaps one in part, but one that did would be kept too.
         */
        private List<Span> merged(List<Span> old, List<Span> added) {
            var result = new ArrayList<Span>(old.size() + added.size());
            int i = 0;
            for (var span : added) {
                for (; i < old.size() && old.get(i).start() < span.start(); i++, work++) result.add(old.get(i));
                result.add(span);
                work++;
                for (; i < old.size() && old.get(i).start() < span.end(); i++, work++) {
                    if (old.get(i).end() > span.end()) result.add(old.get(i));
                }
            }
            for (; i < old.size(); i++, work++) result.add(old.get(i));
            return result;
        }
    }

    /** Whether a screen printing {@code raw} keeps its rows heap-ordered treaps, for the test that keeps a shift cheap. */
    static boolean screenRowsHeapOrdered(String raw) {
        var screen = new Screen(raw.length(), true, false, true, false);
        screen.print(raw, 0);
        return screen.heapOrdered();
    }

    /** How deep a screen printing {@code raw} leaves its deepest treap, of rows or of a row's cells, for the test that keeps a shift cheap. */
    static int screenRowDepth(String raw) {
        var screen = new Screen(raw.length(), true, false, true, false);
        screen.print(raw, 0);
        return screen.depth();
    }

    /** How many spans {@code text}'s scrub visited, for the test that keeps it linear. */
    static long scrubWork(String text) {
        return scrub(text, Map.of()).work;
    }

    private static Scrub scrub(String text, Map<String, String> secretValues) {
        return scrub(text, secretValues, true);
    }

    private static Scrub scrub(String text, Map<String, String> secretValues, boolean trackSpans) {
        var scrub = new Scrub(text, trackSpans);
        // Longest first: a secret that contains another must not be half-replaced.
        if (!secretValues.isEmpty()) {
            var byLength = new ArrayList<>(secretValues.keySet());
            byLength.sort((a, b) -> Integer.compare(b.length(), a.length()));
            for (var value : byLength) {
                if (value.length() < MIN_SCRUBBABLE_LENGTH) continue;
                int first = scrub.text.indexOf(value);
                if (first < 0) continue;
                var regions = new ArrayList<int[]>();
                for (int i = first; i >= 0; i = scrub.text.indexOf(value, i + value.length())) {
                    regions.add(new int[] {i, i + value.length()});
                }
                scrub.replace(regions, secretValues.get(value));
            }
        }
        for (var pattern : PATTERNS) {
            if (!pattern.mayMatch(scrub.text)) continue;
            List<int[]> regions = null;
            var matcher = pattern.pattern().matcher(scrub.text);
            while (matcher.find()) {
                // An empty match has nothing to redact, and no character to say where it came from
                if (matcher.end() > matcher.start()) {
                    if (regions == null) regions = new ArrayList<>();
                    regions.add(ScrubPattern.secret(matcher));
                }
            }
            if (regions != null) scrub.replace(regions, pattern.label());
        }
        return scrub;
    }
}
