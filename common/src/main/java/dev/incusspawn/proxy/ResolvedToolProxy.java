package dev.incusspawn.proxy;

import dev.incusspawn.tool.ToolDef;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.Map;
import java.util.Set;

/**
 * A fully resolved tool proxy entry ready for the MITM proxy.
 * Contains the domain, auth rule, and actual configuration values
 * (read from config.yaml, not placeholder definitions).
 *
 * @param namespaces the credential namespaces a request must prove before this entry's
 *                   credential is injected ({@link ToolProxyResolver#namespacesOf}); with none it
 *                   never is
 */
public final class ResolvedToolProxy {
    private final String toolName;
    private final String domain;
    private final ToolDef.AuthDef auth;
    private final Map<String, String> configValues;
    private final Set<String> namespaces;
    private final String headerValue;

    public ResolvedToolProxy(String toolName, String domain, ToolDef.AuthDef auth,
                             Map<String, String> configValues, Set<String> namespaces) {
        this.toolName = toolName;
        this.domain = domain;
        this.auth = auth;
        this.configValues = configValues;
        this.namespaces = Set.copyOf(namespaces);
        this.headerValue = resolveHeaderValue(auth, configValues);
    }

    /** An entry no proof authorizes, for lookup alone. */
    public ResolvedToolProxy(String toolName, String domain, ToolDef.AuthDef auth, Map<String, String> configValues) {
        this(toolName, domain, auth, configValues, Set.of());
    }

    public String toolName() { return toolName; }
    public String domain() { return domain; }
    public ToolDef.AuthDef auth() { return auth; }
    public Map<String, String> configValues() { return configValues; }
    public Set<String> namespaces() { return namespaces; }

    @Override
    public boolean equals(Object o) {
        return o instanceof ResolvedToolProxy other
                && java.util.Objects.equals(toolName, other.toolName)
                && java.util.Objects.equals(domain, other.domain)
                && java.util.Objects.equals(auth, other.auth)
                && java.util.Objects.equals(configValues, other.configValues)
                && java.util.Objects.equals(namespaces, other.namespaces);
    }

    @Override
    public int hashCode() {
        return java.util.Objects.hash(toolName, domain, auth, configValues, namespaces);
    }

    @Override
    public String toString() {
        return "ResolvedToolProxy[toolName=" + toolName + ", domain=" + domain
                + ", auth=" + auth + ", configValues=" + configValues + ", namespaces=" + namespaces + "]";
    }

    /**
     * Return the HTTP header name to set.
     * "Authorization" for basic/bearer, or the custom name for header type.
     */
    public String headerName() {
        if (auth == null) return null;
        return "header".equals(auth.getType()) ? auth.getName() : "Authorization";
    }

    /**
     * Whether the given request URI matches this entry's path scope.
     * When no paths are declared, every request matches (backward compatible).
     * When paths are declared, the request path must equal one or start with one followed by '/'
     * ({@link #pathMatchLength}).
     */
    public boolean matchesPath(String requestUri) {
        return pathMatchLength(requestUri) >= 0;
    }

    /**
     * How specific this entry's match of {@code requestUri} is: the length of the longest
     * declared prefix it falls under, 0 when no paths are declared, -1 when none matches. The
     * longest prefix selects among overlapping scopes ({@code /api/admin} over {@code /api}).
     * A path an upstream may serve as another ({@link #mayResolveElsewhere}) matches only the root
     * scope, which covers every path anyway: the target is compared as sent, never normalized
     * (#1453).
     */
    public int pathMatchLength(String requestUri) {
        if (auth == null || auth.getPaths().isEmpty()) return 0;
        var queryIdx = requestUri.indexOf('?');
        int pathEnd = queryIdx >= 0 ? queryIdx : requestUri.length();
        int longest = -1;
        boolean root = false;
        for (var raw : auth.getPaths()) {
            // Without a leading '/' a prefix matches nothing: tool validation rejects it, and an
            // empty one must never widen a scope to every path
            if (raw == null || !raw.startsWith("/")) continue;
            // The root '/' matches every path; a trailing slash is dropped ('/mcp/' is '/mcp')
            if (raw.equals("/")) {
                root = true;
                continue;
            }
            int length = raw.endsWith("/") ? raw.length() - 1 : raw.length();
            boolean matches = length > 1 && pathEnd >= length && requestUri.regionMatches(0, raw, 0, length)
                    && (pathEnd == length || requestUri.charAt(length) == '/');
            if (matches) longest = Math.max(longest, length);
        }
        if (longest > 1 && mayResolveElsewhere(requestUri.substring(0, pathEnd))) longest = -1;
        return root ? Math.max(longest, 1) : longest;
    }

    /**
     * Whether an upstream may serve {@code path} as another path than its literal text:
     * <ul>
     * <li>a raw character outside RFC 3986 {@code pchar} and {@code /}: a backslash some read as
     * {@code /}, a {@code #} some drop with what follows, a control, a space, any byte above
     * ASCII (a raw overlong {@code .});</li>
     * <li>a percent-escape that is malformed, or decodes to an unreserved character, {@code /},
     * {@code \}, {@code ;}, {@code %} (a second decoding), {@code ?}, {@code #}, a control or DEL ({@code %2e},
     * {@code %2f}, {@code %5c}, {@code %3b}, {@code %61}, {@code %25}, {@code %00});</li>
     * <li>escaped bytes that are not strict UTF-8 (the overlong {@code %c0%ae}), or decode to a
     * character other than a letter, digit or mark, to a solidus overlay mark ({@code U+0338}), or
     * to text whose NFKC form has other ASCII than its NFC form (the fullwidth {@code %ef%bc%8e});</li>
     * <li>a segment whose ASCII, once every non-ASCII character is dropped and {@code +} (also
     * {@code %2B}) read as a space, is only dots and spaces ({@code ..}, {@code ...},
     * {@code ..%20}, {@code ..+}, {@code ..%CC%81}), also before a {@code ;} parameter
     * ({@code ..;}), which servers that trim or drop marks read as {@code ..};</li>
     * <li>a segment of only combining marks or Hangul fillers, or an empty segment other than a
     * trailing slash, which some servers collapse.</li>
     * </ul>
     */
    public static boolean mayResolveElsewhere(String path) {
        boolean hasPercent = false;
        for (int i = 0, n = path.length(); i < n; i++) {
            char c = path.charAt(i);
            if (c >= 128 || !PATH_CHAR_TABLE[c]) return true;
            if (c == '%') hasPercent = true;
        }
        String decoded;
        boolean asciiOnly = true;
        if (!hasPercent) {
            decoded = path;
        } else {
            for (int i = path.indexOf('%'); i >= 0; i = path.indexOf('%', i + 3)) {
                int c = escapedByte(path, i);
                if (c < 0 || (c < 0x80 && !ESCAPABLE_TABLE[c])) return true;
                if (c >= 0x80) asciiOnly = false;
            }
            try {
                decoded = decode(path);
            } catch (CharacterCodingException e) {
                return true;
            }
        }
        if (!asciiOnly) {
            if (!decoded.codePoints().filter(c -> c >= 0x80).allMatch(ResolvedToolProxy::isLiteral)) return true;
            // Compatibility mappings fold into ASCII ('．' to '.', 'ﬁ' to "fi"); composition alone never does
            if (!ascii(Normalizer.normalize(decoded, Normalizer.Form.NFKC))
                    .equals(ascii(Normalizer.normalize(decoded, Normalizer.Form.NFC)))) {
                return true;
            }
        }
        // No escape decodes to '/' or ';', so the decoded path splits as the raw one does
        int len = decoded.length();
        int segStart = decoded.indexOf('/') + 1;
        if (segStart == 0) return false;
        while (true) {
            int slash = decoded.indexOf('/', segStart);
            boolean last = slash < 0;
            int segEnd = last ? len : slash;
            int semi = decoded.indexOf(';', segStart);
            boolean hasSemi = semi >= 0 && semi < segEnd;
            int nameEnd = hasSemi ? semi : segEnd;
            if (nameEnd == segStart) {
                if (hasSemi || !last) return true;
            } else if (asciiOnly ? isAsciiDotLike(decoded, segStart, nameEnd)
                    : isDotLike(decoded.substring(segStart, nameEnd))) {
                return true;
            }
            if (last) break;
            segStart = slash + 1;
        }
        return false;
    }

    private static boolean isAsciiDotLike(String text, int start, int end) {
        for (int i = start; i < end; i++) {
            char c = text.charAt(i);
            if (c != '.' && c != ' ' && c != '+') return false;
        }
        return true;
    }

    /**
     * Whether an upstream that drops marks and fillers, trims, and reads {@code +} as a space may
     * see a segment of dots or nothing: its ASCII is only dots and spaces ({@code ..%CC%81},
     * {@code ..+}), or it has no ASCII and renders as nothing. Any other non-ASCII is dropped too,
     * so an invisible letter no list names fails closed.
     */
    private static boolean isDotLike(String name) {
        var ascii = ascii(name);
        return ascii.isEmpty()
                ? name.codePoints().allMatch(ResolvedToolProxy::isInvisible)
                : ascii.chars().allMatch(c -> c == '.' || c == ' ' || c == '+');
    }

    private static String ascii(String text) {
        var ascii = new StringBuilder(text.length());
        text.chars().filter(c -> c < 0x80).forEach(c -> ascii.append((char) c));
        return ascii.toString();
    }

    /** RFC 3986 {@code pchar} and {@code /}: unreserved, sub-delims, {@code :}, {@code @}, {@code %}. */
    private static final String PATH_CHARS =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-._~!$&'()*+,;=:@%/";
    private static final boolean[] PATH_CHAR_TABLE = asciiTable(PATH_CHARS);

    /**
     * The ASCII an escape may decode to: printable characters that are not unreserved, {@code /},
     * {@code \}, {@code ;}, {@code %}, or the {@code ?} and {@code #} a second parse would end the
     * path at. A control, DEL or anything else is refused.
     */
    private static final String ESCAPABLE = " !\"$&'()*+,:<=>@[]^`{|}";
    private static final boolean[] ESCAPABLE_TABLE = asciiTable(ESCAPABLE);

    private static boolean[] asciiTable(String chars) {
        var table = new boolean[128];
        for (int i = 0; i < chars.length(); i++) table[chars.charAt(i)] = true;
        return table;
    }

    /** The byte the escape at {@code i} encodes, or -1 when it is not {@code %} and two hex digits. */
    private static int escapedByte(String path, int i) {
        int high = i + 2 < path.length() ? Character.digit(path.charAt(i + 1), 16) : -1;
        int low = high >= 0 ? Character.digit(path.charAt(i + 2), 16) : -1;
        return low < 0 ? -1 : high << 4 | low;
    }

    /** The ASCII path with its escapes decoded as strict UTF-8, which refuses overlong forms. */
    private static String decode(String path) throws CharacterCodingException {
        if (path.indexOf('%') < 0) return path;
        var bytes = new ByteArrayOutputStream(path.length());
        for (int i = 0; i < path.length(); i++) {
            if (path.charAt(i) == '%') {
                bytes.write(escapedByte(path, i));
                i += 2;
            } else {
                bytes.write(path.charAt(i));
            }
        }
        return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes.toByteArray())).toString();
    }

    /**
     * Whether a trimming or best-fit upstream reads the decoded non-ASCII {@code c} as itself: a
     * letter, digit or combining mark, never whitespace, a control, a format character, a symbol
     * a best-fit conversion turns into a separator ({@code U+2215}) or a solidus overlay.
     */
    private static boolean isLiteral(int c) {
        return (Character.isLetterOrDigit(c) || isMark(c)) && SOLIDUS_OVERLAYS.indexOf(c) < 0;
    }

    /** The combining overlays that render as {@code /} or {@code \} over a letter. */
    private static final String SOLIDUS_OVERLAYS = "\u0337\u0338\u20e5\u20eb";

    /** A combining mark or a Hangul filler: an upstream that drops what renders as nothing drops it. */
    private static boolean isInvisible(int c) {
        return isMark(c) || c == 0x115f || c == 0x1160 || c == 0x3164 || c == 0xffa0;
    }

    private static boolean isMark(int c) {
        int type = Character.getType(c);
        return type == Character.NON_SPACING_MARK || type == Character.ENCLOSING_MARK
                || type == Character.COMBINING_SPACING_MARK;
    }

    /**
     * Return the precomputed HTTP header value from the auth rule and configuration values.
     * Auth fields use ${configKey} template references resolved against configValues once at construction.
     */
    public String computeHeaderValue() {
        return headerValue;
    }

    private static String resolveHeaderValue(ToolDef.AuthDef auth, Map<String, String> configValues) {
        if (auth == null) return null;
        return switch (auth.getType()) {
            case "basic" -> {
                var user = substituteRefs(auth.getUsername(), configValues);
                var pass = substituteRefs(auth.getPassword(), configValues);
                if (user.isEmpty() && pass.isEmpty()) yield null;
                var encoded = java.util.Base64.getEncoder()
                        .encodeToString((user + ":" + pass).getBytes(StandardCharsets.UTF_8));
                yield "Basic " + encoded;
            }
            case "bearer" -> {
                var token = substituteRefs(auth.getToken(), configValues);
                yield token.isEmpty() ? null : "Bearer " + token;
            }
            case "header" -> {
                var result = substituteRefs(auth.getValue(), configValues);
                yield result.isEmpty() ? null : result;
            }
            default -> null;
        };
    }

    private static String substituteRefs(String template, Map<String, String> configValues) {
        if (template == null) return "";
        var result = template;
        for (var entry : configValues.entrySet()) {
            result = result.replace("${" + entry.getKey() + "}", entry.getValue());
        }
        return result;
    }
}
