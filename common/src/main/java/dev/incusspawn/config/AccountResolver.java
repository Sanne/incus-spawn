package dev.incusspawn.config;

import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Resolves which named credential account a config namespace uses.
 *
 * <p>Accounts are per <em>config namespace</em> -- the {@code config-namespace} a tool
 * declares in its {@link dev.incusspawn.tool.ToolDef.ProxyDef} ({@code claude},
 * {@code github}, ...). A namespace holds its accounts under {@code <ns>.accounts.<name>}
 * and names one of them in {@code <ns>.default}:
 *
 * <pre>
 * github:
 *   accounts:
 *     personal: { token: "ghp_..." }
 *     acme:     { token: "ghp_..." }
 *   default: personal
 * </pre>
 *
 * <p>This operates on the serialized config tree rather than on typed classes, so a tool
 * defined purely in YAML gets named accounts with no Java change. The little a namespace does
 * need to say about itself -- which keys hold its credential, and when an account is unusable --
 * arrives as an {@link AccountShape}, which its tool declares.
 *
 * <h3>A flat credential is the account {@code default}</h3>
 * A namespace written before accounts existed holds its credential directly
 * ({@code github.token}). It presents as a single account named {@code default}: listed,
 * pinnable ({@code --account github=default}) and served like any other. Nothing about that is
 * synthesized into the file -- {@link #value} already falls back from an account's key to the
 * flat one, so an account with no fields of its own reads the flat credential. It is the same
 * rule for every namespace, Claude included, so no caller has to know which layout a file uses.
 *
 * <p>Selection has three layers, each explicit, resolved highest-first:
 * <ol>
 *   <li>per-instance ({@code isx branch --account}, {@code isx account set})</li>
 *   <li>the template's {@code accounts:} map, merged down the inheritance chain</li>
 *   <li>the namespace's own {@code default}</li>
 * </ol>
 * The first two arrive here already collapsed into {@code selected}; this class resolves
 * the third and validates the result.
 */
public final class AccountResolver {

    /** Key naming a namespace's default account, and the key holding the account map. */
    public static final String DEFAULT_KEY = "default";
    public static final String ACCOUNTS_KEY = "accounts";

    /** Name a flat, pre-accounts credential presents as, and the account a fresh one is saved to. */
    public static final String FLAT_ACCOUNT_NAME = "default";

    /**
     * The reserved account that takes a namespace's credential from the isx instance this isx
     * runs in (#1110, {@link dev.incusspawn.proxy.InheritedProof}). Selected like any account,
     * by a pin or as {@code default}; it holds no values here, and an {@code accounts:} entry of
     * that name is never served.
     */
    public static final String INHERIT = "inherit";

    private AccountResolver() {}

    /** Thrown when an instance names an account that is not configured, or cannot be used. */
    public static class UnknownAccountException extends RuntimeException {
        private final String namespace;
        private final String accountName;

        public UnknownAccountException(String namespace, String accountName, String message) {
            super(message);
            this.namespace = namespace;
            this.accountName = accountName;
        }

        public String namespace() { return namespace; }
        public String accountName() { return accountName; }
    }

    /**
     * The account name a namespace resolves to, or {@code ""} when it has no usable account.
     *
     * <p><strong>Fails closed.</strong> A {@code selected} name that is not configured, or is
     * configured but unusable, raises rather than quietly falling back to the default: an
     * instance pinned to a client's account must never silently start spending another's. That
     * is the whole point of <a href="https://github.com/Sanne/incus-spawn/issues/351">#351</a>.
     *
     * <p>With nothing selected, the namespace's {@code default} applies when it names a usable
     * account, and otherwise the first usable account in file order.
     *
     * <p>{@link #INHERIT}, selected or as the default, resolves to itself whatever is configured:
     * whether this isx runs nested is the proxy's question, asked on every request.
     *
     * @param selected the name chosen by instance or template, or null/blank for none
     */
    public static String effectiveAccount(JqValue configTree, String namespace,
                                          AccountShape shape, String selected) {
        if (inherits(configTree, namespace, selected)) return INHERIT;
        var ns = namespaceNode(configTree, namespace);
        var accounts = accounts(ns, shape);
        if (selected != null && !selected.isBlank()) {
            pinned(namespace, selected, accounts, account -> accountProblem(shape, account, ns));
            return selected;
        }
        var configured = defaultName(configTree, namespace);
        var preferred = accounts.get(configured);
        if (preferred != null && accountProblem(shape, preferred, ns).isEmpty()) return configured;
        for (var entry : accounts.entrySet()) {
            if (accountProblem(shape, entry.getValue(), ns).isEmpty()) return entry.getKey();
        }
        return "";
    }

    /**
     * The account {@code selected} names among {@code accounts}, under the fail-closed rule of
     * {@link #effectiveAccount}: a name that is not configured, or whose {@code problem} is not
     * empty, raises. The one home of that rule and its messages, for this class's tree and for a
     * caller that already holds its accounts typed ({@code SpawnConfig.ClaudeConfig}).
     */
    public static <A> A pinned(String namespace, String selected, Map<String, A> accounts,
                               Function<A, String> problem) {
        if (!accounts.containsKey(selected)) {
            throw new UnknownAccountException(namespace, selected, accounts.isEmpty()
                    ? "No '" + namespace + "' accounts are configured, but this instance is"
                            + " pinned to account '" + selected + "'."
                    : "Account '" + selected + "' is not configured under '" + namespace
                            + "'. Configured: " + String.join(", ", accounts.keySet()));
        }
        var account = accounts.get(selected);
        var reason = problem.apply(account);
        if (reason != null && !reason.isEmpty()) {
            throw new UnknownAccountException(namespace, selected,
                    "Account '" + selected + "' under '" + namespace + "' is configured but"
                            + " incomplete: " + reason + ". Repair it with 'isx account add " + namespace
                            + "' or in ~/.config/incus-spawn/config.yaml.");
        }
        return account;
    }

    /**
     * A namespace's accounts in file order: those of its {@code accounts:} block but
     * {@link #INHERIT}, or, when the block is empty, the account {@code default} a flat credential
     * presents as. {@code flat} is asked only then, and may give null for none.
     */
    public static <A> Map<String, A> listing(Map<String, A> block, Supplier<A> flat) {
        var result = new LinkedHashMap<String, A>();
        if (block != null && !block.isEmpty()) {
            block.forEach((name, account) -> {
                if (!INHERIT.equals(name)) result.put(name, account);
            });
        } else {
            var account = flat.get();
            if (account != null) result.put(FLAT_ACCOUNT_NAME, account);
        }
        return result;
    }

    /**
     * Whether {@code namespace} resolves to {@link #INHERIT} for {@code selected}, as
     * {@link #effectiveAccount} would decide it -- without resolving anything else, so it never
     * raises.
     */
    public static boolean inherits(JqValue configTree, String namespace, String selected) {
        return selected == null || selected.isBlank()
                ? INHERIT.equals(defaultName(configTree, namespace))
                : INHERIT.equals(selected);
    }

    // Config-taking forms. Every caller outside the proxy's resolution loop has a SpawnConfig
    // rather than a tree, and having each build its own view was the single most duplicated
    // thing in this feature. They look the namespace's shape up themselves; the tree-taking
    // forms stay for callers that resolve repeatedly against one snapshot and one set of tools.

    /** @see #effectiveAccount(JqValue, String, AccountShape, String) */
    public static String effectiveAccount(SpawnConfig config, String namespace, String selected) {
        return effectiveAccount(config.tree(), namespace, shapeOf(config, namespace), selected);
    }

    /**
     * As {@link #effectiveAccount(SpawnConfig, String, String)}, with {@code ""} for a pin that
     * no longer resolves as well as for none: for advice comparing two states, which must not
     * fail on a stale pin the refusing checks report themselves.
     */
    public static String effectiveAccountOrNone(SpawnConfig config, String namespace, String selected) {
        try {
            return effectiveAccount(config, namespace, selected);
        } catch (UnknownAccountException e) {
            return "";
        }
    }

    /** @see #accountNames(JqValue, String, AccountShape) */
    public static List<String> accountNames(SpawnConfig config, String namespace) {
        return accountNames(config.tree(), namespace, shapeOf(config, namespace));
    }

    /** @see #usableAccountNames(JqValue, String, AccountShape) */
    public static List<String> usableAccountNames(SpawnConfig config, String namespace) {
        return usableAccountNames(config.tree(), namespace, shapeOf(config, namespace));
    }

    /** @see #value(JqValue, String, String, String) */
    public static String value(SpawnConfig config, String namespace, String account, String key) {
        return value(config.tree(), namespace, account, key);
    }

    /**
     * The value of {@code key} for whichever account the namespace resolves to with no
     * selection -- "is this credential configured" for callers that only ever use the default.
     */
    public static String defaultValue(SpawnConfig config, String namespace, String key) {
        var tree = config.tree();
        var account = effectiveAccount(tree, namespace, shapeOf(config, namespace), null);
        return value(tree, namespace, account, key);
    }

    /**
     * Names of every account configured under a namespace, in file order, usable or not -- the
     * account a flat credential presents as included.
     */
    public static List<String> accountNames(JqValue configTree, String namespace, AccountShape shape) {
        return new ArrayList<>(accounts(namespaceNode(configTree, namespace), shape).keySet());
    }

    /** As {@link #accountNames(JqValue, String, AccountShape)}, without the unusable ones. */
    public static List<String> usableAccountNames(JqValue configTree, String namespace, AccountShape shape) {
        var ns = namespaceNode(configTree, namespace);
        var names = new ArrayList<String>();
        accounts(ns, shape).forEach((name, account) -> {
            if (accountProblem(shape, account, ns).isEmpty()) names.add(name);
        });
        return names;
    }

    /** Whether the namespace holds its accounts under {@code accounts:}, rather than flat or not at all. */
    public static boolean hasAccountsBlock(JqValue configTree, String namespace) {
        return accountsNode(namespaceNode(configTree, namespace)) != null;
    }

    /**
     * A value under a namespace, preferring the selected account's copy of the key and falling
     * back to the flat one.
     *
     * <p>The fallback is what makes a flat credential the account {@code default}, but it is not
     * only for pre-accounts configs: a namespace may hold some keys per account (the token) and
     * others globally (an org-wide setting, a licence consent), so an account that omits a key
     * inherits it rather than resolving to blank.
     *
     * @param accountName the resolved account, or blank for none
     */
    public static String value(JqValue configTree, String namespace,
                               String accountName, String key) {
        if (namespace.isBlank() || key.isBlank()) return "";
        // Not even the flat credential: the parent instance's isx holds this one
        if (INHERIT.equals(accountName)) return "";
        if (accountName != null && !accountName.isBlank()) {
            var fromAccount = navigate(configTree, accountSegments(namespace, accountName, key));
            if (!fromAccount.isBlank()) return fromAccount;
        }
        return navigate(configTree, namespace + "." + key);
    }

    /** Shapes of the built-in Java tools, indexed once by namespace at class-init (build time). */
    private static final Map<String, AccountShape> BUILTIN_SHAPES = indexBuiltinShapes();

    private static Map<String, AccountShape> indexBuiltinShapes() {
        var map = new java.util.HashMap<String, AccountShape>();
        for (var tool : dev.incusspawn.tool.ToolDefLoader.CDI_TOOLS) {
            var proxy = tool.proxy();
            if (proxy != null && proxy.getConfigNamespace() != null) {
                map.putIfAbsent(proxy.getConfigNamespace(), tool.accountShape());
            }
        }
        return Map.copyOf(map);
    }

    /**
     * The shape the tool owning {@code namespace} declares.
     *
     * <p>The built-in Java tools are consulted first, because answering from them costs nothing
     * and they own every namespace but a YAML tool's. Only a namespace none of them declares
     * scans for tool definitions -- the same set and feature gate, never a project's
     * {@code .incus-spawn/tools/}, that the proxy resolves against.
     */
    public static AccountShape shapeOf(SpawnConfig config, String namespace) {
        var builtIn = BUILTIN_SHAPES.get(namespace);
        if (builtIn != null) return builtIn;
        var declared = shapeAmong(
                dev.incusspawn.proxy.ToolProxyResolver.proxyToolSetups(config).values(), namespace);
        return declared != null ? declared : AccountShape.UNDECLARED;
    }

    /** The shape among tools the caller already loaded, falling back to the built-in tools. */
    public static AccountShape shapeOf(java.util.Map<String, dev.incusspawn.tool.ToolSetup> toolSetups,
                                       String namespace) {
        var found = shapeAmong(toolSetups.values(), namespace);
        if (found == null) found = BUILTIN_SHAPES.get(namespace);
        return found != null ? found : AccountShape.UNDECLARED;
    }

    private static AccountShape shapeAmong(java.util.Collection<dev.incusspawn.tool.ToolSetup> tools,
                                           String namespace) {
        for (var tool : tools) {
            var proxy = tool.proxy();
            if (proxy != null && namespace.equals(proxy.getConfigNamespace())) return tool.accountShape();
        }
        return null;
    }

    /**
     * Read a dotted path out of a serialized config tree, or {@code ""} when any segment is
     * missing or the leaf is not a value.
     *
     * <p>Lives here rather than in the proxy package because it is a plain config utility with
     * two owners now: tool-proxy credential resolution and every account lookup above.
     */
    public static String navigate(JqValue tree, String path) {
        if (path.indexOf('.') < 0) {
            if (!(tree instanceof JqObject object)) return "";
            int idx = object.indexOfKey(path);
            if (idx < 0) return "";
            return scalarText(object.valueAt(idx));
        }
        return navigate(tree, path.split("\\."));
    }

    /**
     * As {@link #navigate(JqValue, String)}, with the path already split, so a segment such as an
     * account name may hold dots.
     */
    public static String navigate(JqValue tree, String... segments) {
        var node = tree;
        for (int i = 0; i < segments.length; i++) {
            // Jackson parity: node.get() returns null for a missing key (reads as ""),
            // while an explicit null is a NullNode (a value node reading as "null").
            if (!(node instanceof JqObject object)) return "";
            int idx = object.indexOfKey(segments[i]);
            if (idx < 0) return "";
            node = object.valueAt(idx);
        }
        return scalarText(node);
    }

    private static String scalarText(JqValue node) {
        if (node == null) return "";
        if (node.isNull()) return "null";
        return !node.isContainer() ? node.asText() : "";
    }

    /**
     * The path of {@code key} under one account, split into segments: the account name stays one
     * segment whatever it holds, while {@code key} may itself be a dotted path below the account.
     * A hand-written name may hold dots, which a dotted path would read as nesting (#2700).
     */
    public static String[] accountSegments(String namespace, String accountName, String key) {
        if (key.indexOf('.') < 0) {
            return new String[]{namespace, ACCOUNTS_KEY, accountName, key};
        }
        var keySegments = key.split("\\.");
        var segments = new String[3 + keySegments.length];
        segments[0] = namespace;
        segments[1] = ACCOUNTS_KEY;
        segments[2] = accountName;
        System.arraycopy(keySegments, 0, segments, 3, keySegments.length);
        return segments;
    }

    /** The name in {@code <ns>.default}, or {@code ""}. */
    public static String defaultName(JqValue configTree, String namespace) {
        var ns = namespaceNode(configTree, namespace);
        var node = ns.getField(DEFAULT_KEY);
        return node.isString() ? node.asText().strip() : "";
    }

    /**
     * An account, and whether it is the marker for a flat credential rather than a
     * configured one. The marker must be explicit: empty {@link JqObject}s are
     * canonicalized to one instance, so identity cannot tell a genuinely empty
     * account (unusable, must be reported) from the flat one (usable, never asked).
     */
    private record Account(JqValue node, boolean flat) {}

    /**
     * Every account under a namespace, in file order: its {@code accounts:} block, or the
     * account {@code default} when the namespace holds a flat credential instead. That account
     * has no fields of its own -- {@link #value} reads them from the flat level.
     */
    private static Map<String, Account> accounts(JqValue namespace, AccountShape shape) {
        var block = accountsNode(namespace);
        var nodes = new LinkedHashMap<String, Account>();
        if (block != null) block.asMap().forEach((name, node) -> nodes.put(name, new Account(node, false)));
        return listing(nodes, () -> shape.hasFlatCredential(namespace) ? new Account(FLAT_ACCOUNT, true) : null);
    }

    /**
     * The shape's verdict on an account. The flat credential is not asked: the shape already
     * judged it when deciding it was one, and Claude relies on a flat Vertex setup with no region
     * still presenting as an account so the proxy can report exactly that misconfiguration.
     */
    private static String accountProblem(AccountShape shape, Account account, JqValue namespace) {
        if (account.flat()) return "";
        var problem = shape.problem(account.node() == null ? io.hyperfoil.tools.jjq.value.JqNull.NULL
                : account.node(), namespace);
        return problem == null ? "" : problem;
    }

    /** The node of the account a flat credential presents as: it has none of its own, and only {@link Account#flat()} marks it. */
    private static final JqValue FLAT_ACCOUNT = JqObject.EMPTY;

    private static JqValue namespaceNode(JqValue configTree, String namespace) {
        var ns = configTree == null ? null : configTree.getField(namespace);
        return ns != null && ns.isObject() ? ns : JqObject.EMPTY;
    }

    private static JqValue accountsNode(JqValue namespace) {
        if (namespace instanceof JqObject object) {
            var accounts = object.getField(ACCOUNTS_KEY);
            if (accounts instanceof JqObject acc && acc.size() > 0) return acc;
        }
        return null;
    }
}
