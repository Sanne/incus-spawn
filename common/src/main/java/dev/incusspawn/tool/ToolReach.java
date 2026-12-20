package dev.incusspawn.tool;

import dev.incusspawn.config.TemplateReach;
import dev.incusspawn.proxy.ToolProxyResolver;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * What a tool definition reaches beyond the instance it is installed in (#3341), as
 * {@link TemplateReach} says it of a template: which requests the host's proxy adds a credential
 * to and from which accounts, the MCP servers it registers, what it downloads and adds as package
 * repositories, and the commands it runs at build. Each item is a {@link TemplateReach}, the
 * review's one shape for a line of reach.
 *
 * <p>A tool's {@code proxy:} block is the one part that reaches the host itself: it tells the
 * proxy where to send the host's credentials. {@link #proxy} summarizes it for a person, and its
 * {@link Proxy#fingerprint()} tells one block from another, every field included.
 */
public final class ToolReach {

    private ToolReach() {}

    /** A {@code ${key}} reference's key, up to its first dot: the configuration entry it reads. */
    private static final Pattern REF = Pattern.compile("\\$\\{([^}.]+)");

    /**
     * What a {@code proxy:} block does, for a person to confirm.
     *
     * @param domains     the domains the proxy adds a credential to requests for, as the tool writes them
     * @param namespaces  the credential namespaces whose accounts those credentials come from
     * @param borrowed    the {@code config.yaml} paths it reads from another namespace than its own
     * @param fingerprint every field of the block, so two blocks differ exactly when it does;
     *                    empty when the tool has no block, or an empty one
     * @param sources     for each domain taken from {@code config.yaml} (a {@code ${key}}), where there
     *                    it comes from, as a person reads it
     */
    public record Proxy(List<String> domains, List<String> namespaces, List<String> borrowed, String fingerprint,
                        Map<String, String> sources) {
        public static final Proxy NONE = new Proxy(List.of(), List.of(), List.of(), "");

        public Proxy {
            domains = List.copyOf(domains);
            namespaces = List.copyOf(namespaces);
            borrowed = List.copyOf(borrowed);
            sources = Map.copyOf(sources);
        }

        public Proxy(List<String> domains, List<String> namespaces, List<String> borrowed, String fingerprint) {
            this(domains, namespaces, borrowed, fingerprint, Map.of());
        }

        public boolean isEmpty() {
            return fingerprint.isEmpty();
        }

        /** Each domain as a person reads it: one taken from config.yaml says where it comes from. */
        public List<String> shownDomains() {
            return domains.stream().map(d -> sources.containsKey(d) ? d + " (" + sources.get(d) + ")" : d).toList();
        }
    }

    /** Every reach of {@code def}, its proxy's first. */
    public static List<TemplateReach> of(ToolDef def) {
        if (def == null) return List.of();
        var reach = new ArrayList<>(ofProxy(def.getProxy()));
        var mcp = def.getMcp();
        for (int i = 0; i < mcp.size(); i++) {
            var m = mcp.get(i);
            var where = m.getUrl() != null && !m.getUrl().isBlank()
                    ? "at " + m.getUrl()
                    : "running '" + String.join(" ", m.getCommand()) + "'";
            reach.add(new TemplateReach("mcp", "mcp[" + i + "]",
                    "registers the MCP server '" + m.getName() + "' " + where + " with every agent in the instance"
                            + (m.getBearerTokenEnv() == null || m.getBearerTokenEnv().isBlank() ? ""
                            : ", sending it " + m.getBearerTokenEnv())));
        }
        var downloads = def.getDownloads();
        for (int i = 0; i < downloads.size(); i++) {
            var d = downloads.get(i);
            var sha = d.getSha256();
            reach.add(new TemplateReach("download", "downloads[" + i + "]", "downloads " + d.getUrl()
                    + (sha == null || sha.isBlank() ? " without a sha256 to check it against" : ", checked against its sha256")));
        }
        var repos = def.getPackageRepos();
        for (int i = 0; i < repos.size(); i++) {
            var r = repos.get(i);
            reach.add(new TemplateReach("package-repo", "package_repos[" + i + "]",
                    "adds the " + r.getType() + " package repository " + r.getName()));
        }
        steps(reach, "run", def.getRun(), "as root");
        steps(reach, "run_as_user", def.getRunAsUser(), "as the agent's user");
        if (def.getReconfigure() != null) {
            steps(reach, "reconfigure.run", def.getReconfigure().getRun(), "as root when its parameters change");
            steps(reach, "reconfigure.run_as_user", def.getReconfigure().getRunAsUser(),
                    "as the agent's user when its parameters change");
        }
        return List.copyOf(reach);
    }

    /** The reach of a tool isx defines in code: its proxy block's alone, since its steps are isx's own. */
    public static List<TemplateReach> of(ToolSetup setup) {
        if (setup == null) return List.of();
        if (setup instanceof YamlToolSetup yaml) return of(yaml.toolDef());
        return ofProxy(setup.proxy());
    }

    private static void steps(List<TemplateReach> reach, String field, List<String> commands, String how) {
        if (commands == null || commands.isEmpty()) return;
        reach.add(new TemplateReach("run", field, "runs " + commands.size()
                + (commands.size() == 1 ? " command " : " commands ") + how + " at build"));
    }

    /** The reach of a {@code proxy:} block: one line per auth entry, its namespace and each borrowed path. */
    private static List<TemplateReach> ofProxy(ToolDef.ProxyDef proxy) {
        if (proxy == null) return List.of();
        var reach = new ArrayList<TemplateReach>();
        if (!proxy.getConfigNamespace().isBlank()) {
            reach.add(new TemplateReach("proxy-namespace", "proxy.config-namespace",
                    "takes its credentials from the host's '" + proxy.getConfigNamespace() + "' accounts"));
        }
        new TreeMap<>(proxy.getConfiguration()).forEach((key, entry) -> {
            if (entry == null) return;
            var borrowed = borrowedPath(proxy, entry);
            if (borrowed != null) {
                reach.add(new TemplateReach("proxy-borrowed", "proxy.configuration." + key,
                        "reads config.yaml's " + borrowed + ", a credential of the '" + proxy.namespaceOf(entry)
                                + "' namespace, which it does not declare as its own"));
            }
        });
        var auth = proxy.getAuth();
        for (int i = 0; i < auth.size(); i++) {
            var a = auth.get(i);
            var namespaces = authNamespaces(proxy, a);
            var from = namespaces.isEmpty() ? "" : " from the host's " + String.join(", ", namespaces.stream()
                    .map(ns -> "'" + ns + "'").toList()) + (namespaces.size() == 1 ? " account" : " accounts");
            var paths = a.getPaths().isEmpty() ? "" : " (paths " + String.join(", ", a.getPaths()) + ")";
            reach.add(new TemplateReach("proxy-auth", "proxy.auth[" + i + "]",
                    "the host's proxy adds a " + (a.getType() == null ? "" : a.getType() + " ")
                            + "credential" + from + " to requests for " + domainsOf(a) + paths));
        }
        return List.copyOf(reach);
    }

    /** {@code a}'s domains as written, one taken from config.yaml said as such. */
    private static String domainsOf(ToolDef.AuthDef a) {
        if (a.getDomains().isEmpty()) return "no domain";
        return String.join(", ", a.getDomains().stream()
                .map(d -> ToolProxyResolver.isConfiguredDomain(d) ? d + " (a domain config.yaml sets)" : d).toList());
    }

    /** What {@code proxy} does, for a person to confirm; {@link Proxy#NONE} for a missing or empty block. */
    public static Proxy proxy(ToolDef.ProxyDef proxy) {
        var fingerprint = fingerprint(proxy);
        if (fingerprint.isEmpty()) return Proxy.NONE;
        var domains = new LinkedHashSet<String>();
        var namespaces = new LinkedHashSet<String>();
        var borrowed = new ArrayList<String>();
        if (!proxy.getConfigNamespace().isBlank()) namespaces.add(proxy.getConfigNamespace());
        for (var entry : new TreeMap<>(proxy.getConfiguration()).values()) {
            if (entry == null) continue;
            var ns = proxy.namespaceOf(entry);
            if (!ns.isBlank()) namespaces.add(ns);
            var path = borrowedPath(proxy, entry);
            if (path != null) borrowed.add(path);
        }
        var sources = new java.util.LinkedHashMap<String, String>();
        for (var a : proxy.getAuth()) {
            domains.addAll(a.getDomains());
            namespaces.addAll(authNamespaces(proxy, a));
            for (var d : a.getDomains()) {
                if (ToolProxyResolver.isConfiguredDomain(d)) sources.putIfAbsent(d, sourceOf(proxy, d));
            }
        }
        return new Proxy(List.copyOf(domains), List.copyOf(namespaces), borrowed, fingerprint, sources);
    }

    /** Where in config.yaml the {@code ${key}} domain {@code domain} is read from. */
    private static String sourceOf(ToolDef.ProxyDef proxy, String domain) {
        var m = REF.matcher(domain);
        var entry = m.find() ? proxy.getConfiguration().get(m.group(1)) : null;
        if (entry == null) return "a value config.yaml does not hold";
        if (entry.getValue() != null && !entry.getValue().isBlank()) return "set in the tool to " + entry.getValue();
        var path = entry.getConfigPath();
        if (path == null || path.isBlank()) return "a value config.yaml does not hold";
        if (!proxy.getConfigNamespace().isBlank()) {
            return "the '" + path + "' of your '" + proxy.getConfigNamespace() + "' account in config.yaml";
        }
        return "config.yaml's " + path;
    }

    /** {@link #proxy(ToolDef.ProxyDef)} of {@code setup}'s block; {@link Proxy#NONE} when it has none. */
    public static Proxy proxy(ToolSetup setup) {
        if (setup == null) return Proxy.NONE;
        return proxy(setup instanceof YamlToolSetup yaml ? yaml.toolDef().getProxy() : setup.proxy());
    }

    /**
     * The {@code config.yaml} path {@code entry} reads when the tool declares no namespace of its
     * own and names another's fully, as copilot names {@code github.token}; else null.
     */
    private static String borrowedPath(ToolDef.ProxyDef proxy, ToolDef.ConfigEntry entry) {
        if (!proxy.getConfigNamespace().isBlank()) return null;
        return proxy.namespaceOf(entry).isBlank() ? null : entry.getConfigPath();
    }

    /** The namespaces of the configuration entries {@code a} reads, in the order it names them. */
    private static List<String> authNamespaces(ToolDef.ProxyDef proxy, ToolDef.AuthDef a) {
        var namespaces = new LinkedHashSet<String>();
        var texts = new ArrayList<String>(a.getDomains());
        for (var t : new String[]{a.getToken(), a.getUsername(), a.getPassword(), a.getValue()}) {
            if (t != null) texts.add(t);
        }
        if (a.getForEach() != null) texts.add("${" + a.getForEach() + "}");
        for (var text : texts) {
            var m = REF.matcher(text);
            while (m.find()) {
                var entry = proxy.getConfiguration().get(m.group(1));
                if (entry == null) continue;
                var ns = proxy.namespaceOf(entry);
                if (!ns.isBlank()) namespaces.add(ns);
            }
        }
        return List.copyOf(namespaces);
    }

    /**
     * Every field of {@code proxy} in one canonical text: equal for two blocks exactly when they
     * direct the proxy the same way. Empty for a missing block and for one that sets nothing.
     */
    static String fingerprint(ToolDef.ProxyDef proxy) {
        if (proxy == null) return "";
        if (proxy.getConfigNamespace().isBlank() && proxy.getConfiguration().isEmpty()
                && proxy.getAuth().isEmpty() && proxy.getPlaceholders().isEmpty()) {
            return "";
        }
        var sb = new StringBuilder();
        sb.append("namespace=").append(quoted(proxy.getConfigNamespace())).append('\n');
        new TreeMap<>(proxy.getConfiguration()).forEach((key, e) -> {
            sb.append("config=").append(quoted(key));
            if (e != null) {
                sb.append(" type=").append(quoted(e.getType()))
                        .append(" secret=").append(e.isSecret())
                        .append(" path=").append(quoted(e.getConfigPath()))
                        .append(" value=").append(quoted(e.getValue()));
                for (Map.Entry<String, ToolDef.ListField> f : new TreeMap<>(e.getForEach()).entrySet()) {
                    sb.append(" field=").append(quoted(f.getKey()));
                    if (f.getValue() != null) {
                        sb.append(':').append(quoted(f.getValue().getConfigPath())).append(':').append(f.getValue().isSecret());
                    }
                }
                if (e.getCheck() != null) {
                    sb.append(" check=").append(quoted(e.getCheck().getUrl())).append(':').append(quoted(e.getCheck().getNone()));
                }
            }
            sb.append('\n');
        });
        for (var a : proxy.getAuth()) {
            sb.append("auth domains=").append(quoted(String.join("\u0000", a.getDomains())))
                    .append(" paths=").append(quoted(String.join("\u0000", a.getPaths())))
                    .append(" type=").append(quoted(a.getType()))
                    .append(" user=").append(quoted(a.getUsername()))
                    .append(" pass=").append(quoted(a.getPassword()))
                    .append(" token=").append(quoted(a.getToken()))
                    .append(" name=").append(quoted(a.getName()))
                    .append(" value=").append(quoted(a.getValue()))
                    .append(" for-each=").append(quoted(a.getForEach()))
                    .append('\n');
        }
        for (var p : proxy.getPlaceholders()) {
            sb.append("placeholder env=").append(quoted(p.getEnv())).append(" prefix=").append(quoted(p.getPrefix())).append('\n');
        }
        return sb.toString();
    }

    /** {@code s} with its length in front, so no value can pass for two; null as {@code -}. */
    private static String quoted(String s) {
        return s == null ? "-" : s.length() + ":" + s;
    }
}
