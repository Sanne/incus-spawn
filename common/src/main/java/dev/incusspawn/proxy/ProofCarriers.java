package dev.incusspawn.proxy;

import dev.incusspawn.tool.ToolSetup;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/** Authentication carriers declared by trusted tools, resolved without reading any account. */
public final class ProofCarriers {

    private record Carrier(String domain, String namespace, String header, boolean authorizationHeader,
                           List<String> prefixes) {}
    private record WildcardCarrier(String suffix, Carrier carrier) {}

    private final Map<String, List<Carrier>> exactCarriers;
    private final List<WildcardCarrier> wildcardCarriers;
    private record MissingPlaceholders(String tool, String namespace) {
        String warning(java.util.Set<String> domains) {
            var advice = namespace.isBlank()
                    ? " has no credential namespace: set proxy.config-namespace and use config-path entries relative to it, then declare proxy.placeholders"
                    : " has no declared placeholders: declare proxy.placeholders";
            return dev.incusspawn.util.OutputFormat.oneLine("tool '" + tool + "': proxy auth namespace '" + namespace + "'"
                    + advice + " and export its credential variable in env; send that variable with each request."
                    + " Credential injection is disabled for its entries on " + domains + ".");
        }
    }
    private final Map<MissingPlaceholders, java.util.Set<String>> missing;

    public ProofCarriers(Collection<? extends ToolSetup> tools) {
        this(tools, List.of());
    }

    /**
     * @param resolved the entries the proxy serves for any account ({@link ToolProxyResolver#resolveAcrossAccounts}):
     *                 a domain an entry takes from {@code config.yaml} ({@code ${key}}) has a carrier only
     *                 as resolved there, never as its raw {@code ${key}}
     */
    public ProofCarriers(Collection<? extends ToolSetup> tools, Collection<ResolvedToolProxy> resolved) {
        var placeholders = InheritedProof.byNamespace(ProofToken.declaredBy(tools));
        var prefixesByNamespace = new HashMap<String, List<String>>();
        var declared = new ArrayList<Carrier>();
        missing = new LinkedHashMap<>();
        for (var tool : tools) {
            var proxy = tool.proxy();
            if (proxy == null) continue;
            for (var auth : proxy.getAuth()) {
                var namespaces = ToolProxyResolver.namespacesOf(proxy, auth);
                var headers = headersOf(auth);
                for (var namespace : namespaces) {
                    if (!placeholders.containsKey(namespace)) {
                        missing.computeIfAbsent(new MissingPlaceholders(tool.name(), namespace),
                                key -> new java.util.LinkedHashSet<>()).addAll(auth.getDomains());
                    }
                    var prefixes = prefixesByNamespace.computeIfAbsent(namespace, ns -> prefixes(placeholders, ns));
                    for (var domain : auth.getDomains()) {
                        if (ToolProxyResolver.isConfiguredDomain(domain)) continue;
                        for (var header : headers) {
                            declared.add(new Carrier(domain, namespace, header,
                                    header.equalsIgnoreCase("Authorization"), prefixes));
                        }
                    }
                }
            }
        }
        for (var entry : resolved) {
            var auth = entry.auth();
            if (auth == null || auth.getDomains().contains(entry.domain())
                    || auth.getDomains().stream().noneMatch(ToolProxyResolver::isConfiguredDomain)) continue;
            for (var namespace : entry.namespaces()) {
                if (!placeholders.containsKey(namespace)) continue;
                var prefixes = prefixesByNamespace.computeIfAbsent(namespace, ns -> prefixes(placeholders, ns));
                for (var header : headersOf(auth)) {
                    declared.add(new Carrier(entry.domain(), namespace, header,
                            header.equalsIgnoreCase("Authorization"), prefixes));
                }
            }
        }
        // The proxy's own route for Pi's google-vertex provider, which no tool's auth entry declares
        var claude = dev.incusspawn.config.SpawnConfig.ClaudeConfig.NAMESPACE;
        if (placeholders.containsKey(claude)) {
            var prefixes = prefixesByNamespace.computeIfAbsent(claude, ns -> prefixes(placeholders, ns));
            for (var domain : ProxyConfig.GOOGLE_VERTEX_DOMAINS) {
                declared.add(new Carrier(domain, claude, "x-goog-api-key", false, prefixes));
            }
        }
        var exact = new HashMap<String, List<Carrier>>();
        var wildcards = new ArrayList<WildcardCarrier>();
        for (var carrier : declared) {
            var lower = carrier.domain().toLowerCase(Locale.ROOT);
            if (lower.startsWith("*.")) {
                wildcards.add(new WildcardCarrier(lower.substring(1), carrier));
            } else {
                exact.computeIfAbsent(lower, k -> new ArrayList<>()).add(carrier);
            }
        }
        exact.replaceAll((k, v) -> List.copyOf(v));
        exactCarriers = Map.copyOf(exact);
        wildcardCarriers = List.copyOf(wildcards);
    }

    private static List<String> headersOf(dev.incusspawn.tool.ToolDef.AuthDef auth) {
        return switch (String.valueOf(auth.getType())) {
            case "anthropic" -> List.of("Authorization", "x-api-key");
            case "header" -> auth.getName() == null ? List.<String>of() : List.of(auth.getName());
            case "basic", "bearer" -> List.of("Authorization");
            default -> List.<String>of();
        };
    }

    private static List<String> prefixes(Map<String, List<ProofToken.Placeholder>> placeholders, String namespace) {
        return placeholders.getOrDefault(namespace, List.of()).stream()
                .map(ProofToken.Placeholder::prefix)
                .toList();
    }

    /** Configuration diagnostics, emitted once per load, never on the request path. */
    public List<String> warnings() {
        return missing.entrySet().stream().map(entry -> entry.getKey().warning(entry.getValue())).toList();
    }

    /** A single-tool validator cannot judge declarations supplied by a borrowed namespace's owner. */
    public List<String> warningsForNamespace(String namespace) {
        return missing.entrySet().stream().filter(entry -> entry.getKey().namespace().equals(namespace))
                .map(entry -> entry.getKey().warning(entry.getValue())).toList();
    }

    /**
     * The proofs a request carries for each namespace the destination's carriers declare, an
     * empty list for one it carries none for. Which of them must verify depends on the entry the
     * request selects: the proxy injects an entry only when every namespace of its own verified.
     */
    public record Presented(Map<String, List<String>> digests, boolean claimsProof) {}

    public Presented read(String domain, Function<String, List<String>> headers) {
        if (domain == null) return new Presented(Map.of(), false);
        var lower = asciiLower(domain);
        var exact = exactCarriers.get(lower);
        Map<String, List<String>> result = null;
        boolean claimsProof = false;
        if (exact != null) {
            result = new LinkedHashMap<>();
            for (var carrier : exact) {
                claimsProof = scanCarrier(carrier, headers, result, claimsProof);
            }
        }
        for (var wc : wildcardCarriers) {
            if (!lower.endsWith(wc.suffix())) continue;
            if (result == null) result = new LinkedHashMap<>();
            claimsProof = scanCarrier(wc.carrier(), headers, result, claimsProof);
        }
        return new Presented(result == null ? Map.of() : result, claimsProof);
    }

    /** Whether {@code value}, sent to {@code domain} in {@code header}, holds a proof a carrier there reads. */
    public boolean holdsProof(String domain, String header, String value) {
        return read(domain, name -> name.equalsIgnoreCase(header) ? List.of(value) : List.of())
                .digests().values().stream().anyMatch(found -> !found.isEmpty());
    }

    private static String asciiLower(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= 'A' && c <= 'Z' || c >= 0x80) return s.toLowerCase(Locale.ROOT);
        }
        return s;
    }

    private static boolean scanCarrier(Carrier carrier, Function<String, List<String>> headers,
                                       Map<String, List<String>> result, boolean claimsProof) {
        var existing = result.putIfAbsent(carrier.namespace(), List.of());
        ArrayList<String> found = existing instanceof ArrayList<String> list ? list : null;
        var prefixes = carrier.prefixes();
        if (prefixes.isEmpty()) return claimsProof;
        int markerLen = ProofToken.MARKER.length();
        for (var value : headers.apply(carrier.header())) {
            if (value == null || value.length() > 16384) continue;
            if (carrier.authorizationHeader() && value.regionMatches(true, 0, "Basic ", 0, 6)) {
                try {
                    value = new String(Base64.getDecoder().decode(value.substring(6).strip()), StandardCharsets.UTF_8);
                } catch (IllegalArgumentException ignored) {
                    continue;
                }
            }
            int idx = value.indexOf(ProofToken.MARKER);
            if (idx >= 0) {
                do {
                    for (int p = 0; p < prefixes.size(); p++) {
                        var prefix = prefixes.get(p);
                        int start = idx - prefix.length();
                        if (start < 0) continue;
                        if (start > 0 && isTokenChar(value.charAt(start - 1))) continue;
                        if (!value.regionMatches(start, prefix, 0, prefix.length())) continue;
                        // Matches (?<![A-Za-z0-9._-])<prefix>isx_ — counts as a proof claim immediately.
                        claimsProof = true;
                        int digestStart = idx + markerLen;
                        int digestEnd = digestStart + ProofToken.DIGEST_HEX_CHARS;
                        if (digestEnd <= value.length()
                                && (digestEnd == value.length() || !isTokenChar(value.charAt(digestEnd)))
                                && isLowerHex(value, digestStart, digestEnd)) {
                            if (found == null) {
                                found = new ArrayList<>();
                                result.put(carrier.namespace(), found);
                            }
                            found.add(value.substring(digestStart, digestEnd));
                        }
                    }
                    idx = value.indexOf(ProofToken.MARKER, idx + 1);
                } while (idx >= 0);
            }
            if (!claimsProof) {
                int pIdx = value.indexOf(ProofToken.STATIC_MARKER);
                while (pIdx >= 0 && !claimsProof) {
                    for (int p = 0; p < prefixes.size(); p++) {
                        var prefix = prefixes.get(p);
                        int start = pIdx - prefix.length();
                        if (start < 0) continue;
                        if (start > 0 && isTokenChar(value.charAt(start - 1))) continue;
                        if (value.regionMatches(start, prefix, 0, prefix.length())) {
                            claimsProof = true;
                            break;
                        }
                    }
                    pIdx = value.indexOf(ProofToken.STATIC_MARKER, pIdx + 1);
                }
            }
        }
        return claimsProof;
    }

    private static boolean isTokenChar(char c) {
        return (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                || c == '.' || c == '_' || c == '-';
    }

    private static boolean isLowerHex(String s, int from, int to) {
        for (int i = from; i < to; i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return false;
        }
        return true;
    }

    /** Whether {@code domain} is the auth entry domain {@code declared}, or under its {@code *.} wildcard. */
    public static boolean matchesDomain(String declared, String domain) {
        return declared.equalsIgnoreCase(domain) || declared.startsWith("*.")
                && domain.toLowerCase(java.util.Locale.ROOT).endsWith(declared.substring(1).toLowerCase(java.util.Locale.ROOT));
    }
}
