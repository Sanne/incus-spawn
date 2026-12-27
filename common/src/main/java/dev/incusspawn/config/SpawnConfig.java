package dev.incusspawn.config;

import static dev.incusspawn.util.TerminalText.lines;

import io.hyperfoil.tools.jjq.mapper.JqAccess;
import io.hyperfoil.tools.jjq.mapper.JqInclude;
import io.hyperfoil.tools.jjq.mapper.JqEnum;
import io.hyperfoil.tools.jjq.mapper.JqMapped;
import io.hyperfoil.tools.jjq.mapper.JqVisibility;
import io.hyperfoil.tools.jjq.mapper.JqName;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import dev.incusspawn.ClientLog;
import dev.incusspawn.Environment;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.HostLock;

/**
 * Global incus-spawn configuration stored in ~/.config/incus-spawn/config.yaml
 */
@JqMapped
public class SpawnConfig extends UnreadableFile {

    /**
     * This config as a navigable tree.
     *
     * <p>Credential accounts are read off the serialized shape rather than typed fields -- that
     * is what lets a namespace isx has no Java for have accounts at all -- so several callers
     * need this view.
     *
     * <p>Deliberately not cached: this object is mutable, and a stale tree would answer for a
     * credential that had just been changed. Hold the result when doing several lookups.
     */
    public JqValue tree() {
        return Jjq.mapper().toJqValue(this);
    }

    /**
     * The top-level keys this class binds, which a key no tool declares is matched against for what
     * it meant (#2463); {@code EditorSchemasTest} holds it to the schema's keys.
     */
    static final java.util.List<String> KEYS = java.util.List.of("claude", "github", "openai", "bob", "features", "searchPaths",
            "host-path", "host-paths", "repo-paths", "incus-bridge-gateway", "preferred-agent",
            "tui-live-refresh", "disk-hint", "artifact-cache", "git-cache", "git-transfer", "ready-timeouts",
            "host-routes", "exposed-host-ports", "maven-repositories", "confirmed-cache", "maven-mirrors",
            "drivers", "git-identity", "host-ca", "workshop", "host-write-tuning", "rex", "vm");

    private ClaudeConfig claude = new ClaudeConfig();
    private GitHubConfig github = new GitHubConfig();
    private BobConfig bob = new BobConfig();
    private OpenaiConfig openai = new OpenaiConfig();
    private java.util.List<String> features = java.util.List.of();
    private java.util.List<String> searchPaths = java.util.List.of();
    @JqAccess(JqAccess.Access.WRITE_ONLY)
    @JqName("host-path")
    private String hostPath = "";
    @JqName("host-paths")
    private java.util.List<String> hostPaths = java.util.List.of();
    @JqName("repo-paths")
    private Map<String, String> repoPaths = Map.of();
    @JqName("incus-bridge-gateway")
    private String incusBridgeGateway = "";
    // The coding agent the person prefers (#2409): its tool's name, or null when unset, which is never written
    @JqName("preferred-agent")
    @JqInclude(JqInclude.Include.NON_NULL)
    private String preferredAgent;
    // Escape hatch for the TUI's live refresh (Incus event subscription plus its polling
    // fallback). Null means the default, on, and is never written back, so saving a config
    // doesn't pin today's default into every user's file.
    @JqName("tui-live-refresh")
    @JqInclude(JqInclude.Include.NON_NULL)
    private Boolean tuiLiveRefresh;
    // `disk-hint: false` keeps isx branch from naming isx overview as the pool fills (#2563).
    // Null means on, and is never written back.
    @JqName("disk-hint")
    @JqInclude(JqInclude.Include.NON_NULL)
    private Boolean diskHint;
    // How long the proxy trusts a cached Maven/Gradle artifact's last confirmation with
    // upstream (ArtifactCacheConfig). Kept as the raw YAML value, so any shape loads and is
    // written back as it was; null means the defaults, and is never written back.
    @JqName("artifact-cache")
    @JqInclude(JqInclude.Include.NON_NULL)
    private Object artifactCache;
    @JqName("git-cache")
    @JqInclude(JqInclude.Include.NON_NULL)
    private Object gitCache;
    @JqName("git-transfer")
    @JqInclude(JqInclude.Include.NON_NULL)
    private Object gitTransfer;
    @JqName("ready-timeouts")
    @JqInclude(JqInclude.Include.NON_NULL)
    private Object readyTimeouts;
    // Names instances reach that the proxy forwards to a controller on this host (HostRoutes).
    // Raw like artifact-cache, so a mistyped section loads and is written back as it was.
    @JqName("host-routes")
    @JqInclude(JqInclude.Include.NON_NULL)
    private Object hostRoutes;
    // Loopback ports of this host every instance reaches through the proxy (ExposedHostPorts).
    // Raw like host-routes, so a mistyped key loads and is written back as it was.
    @JqName("exposed-host-ports")
    @JqInclude(JqInclude.Include.NON_NULL)
    private Object exposedHostPorts;
    // Maven repositories beyond isx's own whose artifacts the proxy caches (MavenRepositories,
    // #2312). Raw like host-routes, so a mistyped section loads and is written back as it was.
    @JqName("maven-repositories")
    @JqInclude(JqInclude.Include.NON_NULL)
    private Object mavenRepositories;
    // Mirrors the proxy asks first for an artifact its cache does not hold (MavenMirrors, #2304).
    // Raw like host-routes, so a mistyped section loads and is written back as it was.
    @JqName("maven-mirrors")
    @JqInclude(JqInclude.Include.NON_NULL)
    private Object mavenMirrors;
    // Domains whose downloads the proxy caches, each serve confirmed by upstream's 304
    // (ConfirmedCache, #2518). Raw like host-routes, so a mistyped section loads and is written back as it was.
    @JqName("confirmed-cache")
    @JqInclude(JqInclude.Include.NON_NULL)
    private Object confirmedCache;
    // What an external tool that drives isx may do to its instances (Drivers, #1720). Raw like
    // host-routes, so a mistyped section loads and is written back as it was.
    @JqName("drivers")
    @JqInclude(JqInclude.Include.NON_NULL)
    private Object drivers;
    // The name and email agents commit under when no GitHub account gives one (GitIdentity,
    // #2410). Raw like drivers, so a mistyped section loads and is written back as it was.
    @JqName("git-identity")
    @JqInclude(JqInclude.Include.NON_NULL)
    private Object gitIdentity;
    // Whether host CA anchors are propagated into instances (HostCaConfig). Raw like
    // artifact-cache, so a mistyped section loads and is written back as it was.
    @JqName("host-ca")
    @JqInclude(JqInclude.Include.NON_NULL)
    private Object hostCa;
    // Host-side settings for isx workshop, such as the default destination for new templates
    // (WorkshopConfig, #3335). Raw like host-ca, so a mistyped section loads and is written back as it was.
    @JqName("workshop")
    @JqInclude(JqInclude.Include.NON_NULL)
    private Object workshop;
    // Whether isx doctor still offers the host's write tuning (HostWriteTuning, #3370). Raw like
    // workshop, so a mistyped section loads and is written back as it was.
    @JqName("host-write-tuning")
    @JqInclude(JqInclude.Include.NON_NULL)
    private Object hostWriteTuning;
    // Whether each instance's Rex is served at the host's Tailscale address (RexConfig, #3392). Raw
    // like workshop, so a mistyped section loads and is written back as it was.
    @JqName("rex")
    @JqInclude(JqInclude.Include.NON_NULL)
    private Object rex;
    // The size of the VM that runs Incus on macOS (VmConfig, #3568). Raw like workshop, so a
    // mistyped section loads and is written back as it was.
    @JqName("vm")
    @JqInclude(JqInclude.Include.NON_NULL)
    private Object vm;

    /**
     * How a Claude account authenticates. Named for what the credential is, not what isx uses it for.
     * <p>
     * Lenient by design (see {@code onUnknown = NULL}): load() answers a mapping
     * error with a blank SpawnConfig, so a single typo here would otherwise discard
     * host paths, tokens and all -- and the next save would persist those empty
     * defaults over the real file. A null type falls back to
     * {@link ClaudeAccount#effectiveType()}, which infers from the fields that are
     * set; an account that still cannot be identified is dropped by the
     * isComplete() filter.
     * <p>
     * Registered for reflection: jjq reads an enum's {@code @JqEnum} and {@code @JqName} by
     * reflection even under a generated mapping, and unregistered the native image binds every
     * {@code type:} to null ({@code JjqGeneratedMappingTest}).
     */
    @RegisterForReflection
    @JqEnum(normalize = {JqEnum.Normalize.TRIM, JqEnum.Normalize.LOWERCASE,
            JqEnum.Normalize.SEPARATOR_FOLD}, onUnknown = JqEnum.OnUnknown.NULL)
    public enum ClaudeAccountType {
        @JqName("api-key") API_KEY("api-key"),
        @JqName("oauth") OAUTH("oauth"),
        @JqName("vertex") VERTEX("vertex");

        private final String wireName;

        ClaudeAccountType(String wireName) { this.wireName = wireName; }

        public String wireName() { return wireName; }
    }

    /**
     * One Claude credential. Several may be configured at once so that different instances can
     * run as different accounts; {@link ClaudeConfig#account()} picks the one to use.
     */
    @JqInclude(JqInclude.Include.NON_EMPTY)
    @JqVisibility(getters = JqVisibility.Visibility.NONE, isGetters = JqVisibility.Visibility.NONE)
    @JqMapped
    public static class ClaudeAccount extends UndeclaredKeys {
        private ClaudeAccountType type;
        private String apiKey = "";
        private String oauthToken = "";
        private String cloudMlRegion = "";
        private String vertexProjectId = "";

        public ClaudeAccount() {}

        public static ClaudeAccount ofApiKey(String apiKey) {
            var account = new ClaudeAccount();
            account.setType(ClaudeAccountType.API_KEY);
            account.setApiKey(apiKey);
            return account;
        }

        public static ClaudeAccount ofOauth(String oauthToken) {
            var account = new ClaudeAccount();
            account.setType(ClaudeAccountType.OAUTH);
            account.setOauthToken(oauthToken);
            return account;
        }

        public static ClaudeAccount ofVertex(String cloudMlRegion, String vertexProjectId) {
            var account = new ClaudeAccount();
            account.setType(ClaudeAccountType.VERTEX);
            account.setCloudMlRegion(cloudMlRegion);
            account.setVertexProjectId(vertexProjectId);
            return account;
        }

        public void setType(ClaudeAccountType type) { this.type = type; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey == null ? "" : apiKey.strip(); }
        public String getOauthToken() { return oauthToken; }
        public void setOauthToken(String oauthToken) { this.oauthToken = oauthToken == null ? "" : oauthToken.strip(); }
        public String getCloudMlRegion() { return cloudMlRegion; }
        public void setCloudMlRegion(String cloudMlRegion) { this.cloudMlRegion = cloudMlRegion == null ? "" : cloudMlRegion.strip(); }
        public String getVertexProjectId() { return vertexProjectId; }
        public void setVertexProjectId(String vertexProjectId) { this.vertexProjectId = vertexProjectId == null ? "" : vertexProjectId.strip(); }

        /**
         * Infers the type when a hand-written account omits it, so the field stays optional for
         * the unambiguous cases rather than forcing boilerplate.
         */
        public ClaudeAccountType effectiveType() {
            if (type != null) return type;
            if (!vertexProjectId.isBlank() || !cloudMlRegion.isBlank()) return ClaudeAccountType.VERTEX;
            if (!oauthToken.isBlank()) return ClaudeAccountType.OAUTH;
            if (!apiKey.isBlank()) return ClaudeAccountType.API_KEY;
            return null;
        }

        /** True when this account carries the credential its type needs. */
        public boolean isComplete() {
            var resolved = effectiveType();
            if (resolved == null) return false;
            return switch (resolved) {
                case API_KEY -> !apiKey.isBlank();
                case OAUTH -> !oauthToken.isBlank();
                case VERTEX -> !cloudMlRegion.isBlank() && !vertexProjectId.isBlank();
            };
        }

        /**
         * True when isx can call the Anthropic API with this account directly (`isx ask`).
         *
         * <p>An OAuth account cannot: a Claude Pro/Max token is only valid for Claude Code
         * itself, and the Messages API rejects it with an opaque HTTP 429 otherwise. That is a
         * property of the credential, not of any particular feature.
         */
        public boolean servesDirectApi() {
            return isComplete() && effectiveType() != ClaudeAccountType.OAUTH;
        }

        /** Human-readable description of what this account is, for init and doctor. */
        public String describe() {
            var resolved = effectiveType();
            if (resolved == null) return "incomplete account";
            return switch (resolved) {
                case API_KEY -> "Anthropic API key";
                case OAUTH -> "Claude Pro/Max OAuth token";
                case VERTEX -> "Google Cloud Vertex AI (region: " + orNotSet(cloudMlRegion)
                        + ", project: " + orNotSet(vertexProjectId) + ")";
            };
        }

        private static String orNotSet(String value) { return value.isBlank() ? "<not set>" : value; }
    }

    @JqInclude(JqInclude.Include.NON_EMPTY)
    @JqVisibility(getters = JqVisibility.Visibility.NONE, isGetters = JqVisibility.Visibility.NONE)
    @JqMapped
    public static class ClaudeConfig extends NamespaceConfig {
        /** Prefix of tokens minted by 'claude setup-token'. */
        public static final String OAUTH_TOKEN_PREFIX = "sk-ant-oat01-";
        public static final String PLACEHOLDER_OAUTH_TOKEN = OAUTH_TOKEN_PREFIX + "placeholder";

        /** Name the flat credential of a pre-accounts config.yaml presents as. */
        public static final String LEGACY_ACCOUNT_NAME = AccountResolver.FLAT_ACCOUNT_NAME;

        /** Config namespace, matching the {@code config-namespace} ClaudeSetup declares. */
        public static final String NAMESPACE = "claude";

        @Override protected String namespace() { return NAMESPACE; }

        /**
         * {@code key} of the account {@link #account()} resolves to, with its type applied: a field
         * of another type, such as an OAuth account's stale {@code apiKey}, reads as "".
         * The inherited tree read would return it, so a caller following "go through
         * {@code defaultValue()}" could misread a Claude credential.
         *
         * @throws IllegalArgumentException for a key that is not a Claude credential field
         */
        @Override
        public String defaultValue(String key) {
            var account = account();
            if (account == null) return "";
            var type = account.effectiveType();
            return switch (key) {
                case "type" -> type.wireName();
                case "apiKey" -> type == ClaudeAccountType.API_KEY ? account.getApiKey() : "";
                case "oauthToken" -> type == ClaudeAccountType.OAUTH ? account.getOauthToken() : "";
                case "cloudMlRegion" -> type == ClaudeAccountType.VERTEX ? account.getCloudMlRegion() : "";
                case "vertexProjectId" -> type == ClaudeAccountType.VERTEX ? account.getVertexProjectId() : "";
                default -> throw new IllegalArgumentException("'" + key + "' is not a Claude credential field");
            };
        }

        // Pre-accounts layout. Still read, and still written until credentials next change,
        // so a config.yaml written by an older isx (or copied between machines) keeps working.
        // NON_DEFAULT rather than NON_EMPTY: a primitive false is not "empty", and a stray
        // 'useVertex: false' alongside an accounts block reads like a contradiction.
        @JqInclude(JqInclude.Include.NON_DEFAULT)
        private boolean useVertex;
        private String cloudMlRegion = "";
        private String vertexProjectId = "";
        private String apiKey = "";
        private String oauthToken = "";

        // Written by isx up to v0.3.8, which serialized isOauthMode() by mistake, and never
        // meant anything: declared so it is dropped on load, not kept as an unread key. @JqName
        // because the mapping skips a private field that has no getter or setter.
        @JqName("oauthMode")
        @JqAccess(JqAccess.Access.WRITE_ONLY)
        private Object oauthMode;

        private Map<String, ClaudeAccount> accounts = new java.util.LinkedHashMap<>();
        @JqName("default")
        private String defaultAccount = "";

        public void setUseVertex(boolean useVertex) { this.useVertex = useVertex; }
        public void setCloudMlRegion(String cloudMlRegion) { this.cloudMlRegion = cloudMlRegion == null ? "" : cloudMlRegion.strip(); }
        public void setVertexProjectId(String vertexProjectId) { this.vertexProjectId = vertexProjectId == null ? "" : vertexProjectId.strip(); }
        public void setApiKey(String apiKey) { this.apiKey = apiKey == null ? "" : apiKey.strip(); }
        public void setOauthToken(String oauthToken) { this.oauthToken = oauthToken == null ? "" : oauthToken.strip(); }

        public Map<String, ClaudeAccount> getAccounts() { return accounts; }
        public void setAccounts(Map<String, ClaudeAccount> accounts) {
            this.accounts = accounts == null ? new java.util.LinkedHashMap<>() : new java.util.LinkedHashMap<>(accounts);
        }

        public String getDefaultAccount() { return defaultAccount; }
        public void setDefaultAccount(String defaultAccount) {
            this.defaultAccount = defaultAccount == null ? "" : defaultAccount.strip();
            edits.choseDefault(NAMESPACE);
        }

        /**
         * Claude's accounts as {@link AccountResolver} sees them.
         *
         * <p>Two things differ from a shape derived from secret keys. The pre-accounts layout
         * holds a Vertex credential that is not a secret at all -- {@code useVertex: true} with a
         * region and project -- and it must present as the account {@code default} even when
         * the region or project is missing, so ProxyMain can report exactly that
         * misconfiguration rather than "no credentials". And whether an account is usable
         * depends on its type: a Vertex account needs a region and a project, the others a key.
         */
        public static final AccountShape ACCOUNT_SHAPE = new AccountShape() {
            @Override
            public boolean hasFlatCredential(JqValue namespace) {
                var flat = bind(namespace, ClaudeConfig.class);
                return flat != null && flat.legacyAccount() != null;
            }

            @Override
            public JqValue flatAccount(JqValue namespace) {
                var flat = bind(namespace, ClaudeConfig.class);
                var legacy = flat == null ? null : flat.legacyAccount();
                return legacy == null
                        ? JqObject.EMPTY
                        : Jjq.mapper().toJqValue(legacy);
            }

            @Override
            public java.util.List<String> flatKeys() {
                return java.util.List.of("useVertex", "cloudMlRegion", "vertexProjectId", "apiKey", "oauthToken");
            }

            @Override
            public java.util.List<String> accountKeys() {
                return java.util.List.of("type", "cloudMlRegion", "vertexProjectId", "apiKey", "oauthToken");
            }

            @Override
            public String problem(JqValue account, JqValue namespace) {
                return problemOf(bind(account, ClaudeAccount.class));
            }
        };

        private static <T> T bind(JqValue node, Class<T> type) {
            if (node == null || !node.isObject()) return null;
            try {
                return Jjq.mapper().fromJqValue(node, type);
            } catch (Exception e) {
                return null;
            }
        }

        /**
         * Every configured account including incomplete ones, in file order. A pre-accounts
         * config.yaml contributes the single account its flat credential presents as, so the rest
         * of isx only ever deals with accounts. Used by the init UI so incomplete accounts are
         * visible and removable; credential resolution should use {@link #effectiveAccounts()}.
         */
        public Map<String, ClaudeAccount> allAccounts() {
            var result = listed();
            result.values().removeIf(java.util.Objects::isNull);
            return result;
        }

        /**
         * Every usable account, in file order -- the subset of {@link #allAccounts()} that
         * {@link AccountResolver} would serve. The flat credential is deliberately never filtered:
         * a flat {@code useVertex: true} with no region or project must still present as a
         * Vertex account so ProxyMain can report exactly that misconfiguration rather than
         * silently turning it into "no credentials".
         */
        public Map<String, ClaudeAccount> effectiveAccounts() {
            var result = listed();
            result.values().removeIf(account -> !problem(account).isEmpty());
            return result;
        }

        /** The accounts as {@link AccountResolver#listing} lists them, read from the typed fields. */
        private Map<String, ClaudeAccount> listed() {
            return AccountResolver.listing(accounts, this::legacyAccount);
        }

        /** {@link #ACCOUNT_SHAPE}'s verdict on a listed account; the flat credential is never asked. */
        private String problem(ClaudeAccount account) {
            return accounts.isEmpty() ? "" : problemOf(account);
        }

        private static String problemOf(ClaudeAccount typed) {
            if (typed == null || typed.effectiveType() == null) return "it holds no credential";
            if (typed.isComplete()) return "";
            return "a " + typed.effectiveType().wireName() + " account is missing the fields its type requires";
        }

        private ClaudeAccount legacyAccount() {
            if (useVertex) return ClaudeAccount.ofVertex(cloudMlRegion, vertexProjectId);
            if (!oauthToken.isBlank()) return ClaudeAccount.ofOauth(oauthToken);
            if (!apiKey.isBlank()) return ClaudeAccount.ofApiKey(apiKey);
            return null;
        }

        /**
         * The account to use when nothing narrower applies: no instance or template selection.
         * None when the default is {@link AccountResolver#INHERIT}: the credential is the parent
         * instance's, never one of these.
         */
        public ClaudeAccount account() {
            return AccountResolver.INHERIT.equals(defaultAccount) ? null : accountFor(a -> true);
        }

        /**
         * The account an instance or template explicitly named, or {@link #account()} when
         * it named none.
         *
         * <p><strong>Fails closed</strong>, through the same {@link AccountResolver} rule every
         * namespace follows: a name that is not configured raises rather than falling back to
         * the default, because an instance pinned to one client's subscription must never quietly
         * start spending another's (#351). An incomplete account is reported as such rather than
         * as missing, because it is easy to overlook in {@code isx init} (#742).
         */
        public ClaudeAccount accountNamed(String name) {
            if (name == null || name.isBlank()) return account();
            if (AccountResolver.INHERIT.equals(name)) return null;
            return AccountResolver.pinned(NAMESPACE, name, listed(), this::problem);
        }

        /**
         * Name of the account {@link #account()} resolves to, or "" when none is configured. With
         * the default {@link AccountResolver#INHERIT}, which {@code account()} gives none for, the
         * account {@code isx init} offers to edit: the first configured.
         */
        public String accountName() {
            return accountNameFor(a -> true);
        }

        /**
         * The configured default when it can do the job, otherwise the first account that can.
         * A Pro/Max default still serves instances while 'isx ask' quietly uses an API-key or
         * Vertex account, without either having to be designated for that purpose.
         */
        public ClaudeAccount accountFor(java.util.function.Predicate<ClaudeAccount> usable) {
            var available = effectiveAccounts();
            var name = accountNameIn(available, usable);
            return name.isEmpty() ? null : available.get(name);
        }

        /**
         * {@code effectiveAccounts()} rebuilds its map on every call, so resolve against a single
         * snapshot rather than deriving it once to pick a name and again to look that name up.
         */
        public String accountNameFor(java.util.function.Predicate<ClaudeAccount> usable) {
            return accountNameIn(effectiveAccounts(), usable);
        }

        private String accountNameIn(Map<String, ClaudeAccount> available,
                                     java.util.function.Predicate<ClaudeAccount> usable) {
            if (available.isEmpty()) return "";
            var preferred = available.get(defaultAccount);
            if (preferred != null && usable.test(preferred)) return defaultAccount;
            for (var entry : available.entrySet()) {
                if (usable.test(entry.getValue())) return entry.getKey();
            }
            return "";
        }

        /** Replaces every configured account with a single one, keeping the file in one shape. */
        public void setSingleAccount(String name, ClaudeAccount account) {
            edits.replacedAll(NAMESPACE, allAccounts().keySet(), name);
            clearAuth();
            accounts.put(name, account);
            edits.wrote(NAMESPACE, name);
            defaultAccount = name;
        }

        public void putAccount(String name, ClaudeAccount account) {
            // Materialize any pre-accounts credential first: clearLegacyFields() below would
            // otherwise delete it outright, switching every instance to the newcomer -- the
            // opposite of what "add another account" promises.
            adoptLegacyAccount();
            // Adding an account must not silently re-point the default at it.
            if (accounts.isEmpty() && defaultAccount.isBlank()) {
                defaultAccount = name;
                edits.pickedDefault(NAMESPACE);
            }
            // Rewriting an account's credential keeps the keys isx does not declare in it, as
            // NamespaceAccounts.put does for every other namespace (#1876)
            var previous = accounts.get(name);
            if (previous != null && previous != account) {
                previous.getExtras().forEach(account.getExtras()::putIfAbsent);
            }
            accounts.put(name, account);
            edits.wrote(NAMESPACE, name);
            clearLegacyFields();
        }

        /**
         * Moves a pre-accounts credential into {@code accounts.default}, the account it already
         * presents as, before the first typed write: the equivalent of
         * {@link NamespaceAccounts#materialize} for writes made through this typed API.
         */
        private void adoptLegacyAccount() {
            if (!accounts.isEmpty()) return;
            var legacy = legacyAccount();
            if (legacy == null || !legacy.isComplete()) return;
            accounts.put(LEGACY_ACCOUNT_NAME, legacy);
            // As NamespaceAccounts.materialize: a name no account has would start serving once one is added
            if (!AccountResolver.INHERIT.equals(defaultAccount.strip())) defaultAccount = LEGACY_ACCOUNT_NAME;
            clearLegacyFields();
        }

        // Effective accessors. Kept so callers that only ever need "the" account -- container
        // env, the proxy, doctor -- read the resolved one without knowing about the map.
        public boolean isUseVertex() {
            var account = account();
            return account != null && account.effectiveType() == ClaudeAccountType.VERTEX;
        }

        public String getCloudMlRegion() {
            var account = account();
            return account == null ? "" : account.getCloudMlRegion();
        }

        public String getVertexProjectId() {
            var account = account();
            return account == null ? "" : account.getVertexProjectId();
        }

        public String getApiKey() {
            var account = account();
            return account == null || account.effectiveType() != ClaudeAccountType.API_KEY
                    ? "" : account.getApiKey();
        }

        public String getOauthToken() {
            var account = account();
            return account == null || account.effectiveType() != ClaudeAccountType.OAUTH
                    ? "" : account.getOauthToken();
        }

        public boolean hasAuth() { return account() != null; }

        /** True when the container's tools should authenticate via a Claude Pro/Max OAuth token rather than a direct API key. */
        public boolean isOauthMode() {
            var account = account();
            return account != null && account.effectiveType() == ClaudeAccountType.OAUTH;
        }

        public void clearAuth() {
            accounts.clear();
            defaultAccount = "";
            clearLegacyFields();
        }

        private void clearLegacyFields() {
            useVertex = false;
            apiKey = "";
            oauthToken = "";
            cloudMlRegion = "";
            vertexProjectId = "";
        }
    }

    /**
     * Base for the credential namespaces that have a typed class, preserving any key the class
     * does not declare -- notably an {@code accounts:} block.
     *
     * <p>Without this, a namespace's named accounts would deserialize to nothing and then be
     * <em>deleted</em> by the next save, destroying credentials exactly the way the
     * {@code putAccount} bug found in review did. Namespaces with no Java class at all (a tool
     * defined purely in YAML) are already safe: they land in {@link SpawnConfig#getExtras()}.
     *
     * <p>Accounts are read generically off the serialized tree by {@link AccountResolver}, so
     * nothing here needs to know their shape.
     */
    public abstract static class NamespaceConfig extends UndeclaredKeys {
        /** The {@link SpawnConfig}'s, for a class that writes accounts itself; {@code transient} as {@link UndeclaredKeys}' map is. */
        transient AccountEdits edits = new AccountEdits();

        /** The config namespace this class holds, matching its tool's {@code config-namespace}. */
        protected abstract String namespace();

        /**
         * {@code key} for the account this namespace resolves to by default, whether the
         * credential is saved under {@code accounts:} or in the flat, pre-accounts layout.
         *
         * <p>The typed getters read only the flat field, which is empty once a credential lives in
         * an account; asking "is this configured" of them would say no for every file written
         * since. Resolved against the built-in tool's shape, which every typed namespace has, so
         * this never scans for tool definitions.
         */
        public String defaultValue(String key) {
            var namespace = namespace();
            var tree = JqObject.ofEntries(namespace, Jjq.mapper().toJqValue(this));
            var shape = AccountResolver.shapeOf(Map.of(), namespace);
            var account = AccountResolver.effectiveAccount(tree, namespace, shape, null);
            return AccountResolver.value(tree, namespace, account, key);
        }
    }

    // NON_EMPTY, like ClaudeConfig: once a credential moves into an account the flat fields
    // are blank, and writing them back as "" makes an older isx read the namespace as
    // configured-but-empty rather than simply absent.
    @JqInclude(JqInclude.Include.NON_EMPTY)
    @JqMapped
    public static class GitHubConfig extends NamespaceConfig {
        private String token = "";
        private String email = "";

        /** The flat, pre-accounts token; see {@link #defaultValue} for the one actually in use. */
        public String getToken() { return token; }
        public void setToken(String token) { this.token = token == null ? "" : token.strip(); }
        public String getEmail() { return email; }
        public void setEmail(String email) { this.email = email == null ? "" : email; }
        @Override protected String namespace() { return "github"; }
    }

    @JqInclude(JqInclude.Include.NON_EMPTY)
    @JqMapped
    public static class BobConfig extends NamespaceConfig {
        private String apiKey = "";
        private boolean licenseConsent;

        /** The flat, pre-accounts key; see {@link #effectiveApiKey} for the one actually in use. */
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey == null ? "" : apiKey.strip(); }
        /** The key of the account Bob resolves to by default, flat or under {@code accounts:}. */
        public String effectiveApiKey() { return defaultValue("apiKey"); }
        public boolean hasAuth() { return !effectiveApiKey().isBlank(); }
        /** Shared by every account: consenting to the licence is not a property of one key. */
        public boolean isLicenseConsent() { return licenseConsent; }
        public void setLicenseConsent(boolean licenseConsent) { this.licenseConsent = licenseConsent; }
        @Override protected String namespace() { return "bob"; }
    }

    @JqInclude(JqInclude.Include.NON_EMPTY)
    @JqMapped
    public static class OpenaiConfig extends NamespaceConfig {
        private String apiKey = "";

        /** The flat, pre-accounts key; see {@link #effectiveApiKey} for the one actually in use. */
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey == null ? "" : apiKey.strip(); }
        /** The key of the account OpenAI resolves to by default, flat or under {@code accounts:}. */
        public String effectiveApiKey() { return defaultValue("apiKey"); }
        public boolean hasAuth() { return !effectiveApiKey().isBlank(); }
        @Override protected String namespace() { return "openai"; }
    }

    public java.util.List<String> getFeatures() { return features; }
    public void setFeatures(java.util.List<String> features) { this.features = features == null ? java.util.List.of() : features; }
    public boolean isFeatureEnabled(String feature) {
        return features.contains(feature);
    }

    public ClaudeConfig getClaude() {
        // Every change of the tree binds a new one, so the record is handed over here
        if (claude != null) claude.edits = edits;
        return claude;
    }
    public void setClaude(ClaudeConfig claude) { this.claude = claude; }
    public GitHubConfig getGithub() { return github; }
    public void setGithub(GitHubConfig github) { this.github = github; }
    public BobConfig getBob() { return bob; }
    public void setBob(BobConfig bob) { this.bob = bob; }
    public OpenaiConfig getOpenai() { return openai; }
    public void setOpenai(OpenaiConfig openai) { this.openai = openai; }

    /** Every typed credential namespace, for code that must visit each one's undeclared keys. */
    public java.util.List<NamespaceConfig> namespaceConfigs() {
        return java.util.List.of(claude, github, bob, openai);
    }
    public java.util.List<String> getSearchPaths() { return searchPaths; }
    public void setSearchPaths(java.util.List<String> searchPaths) { this.searchPaths = searchPaths == null ? java.util.List.of() : searchPaths; }
    public String getHostPath() { return hostPath; }
    public void setHostPath(String hostPath) { this.hostPath = hostPath == null ? "" : hostPath; }
    public java.util.List<String> getHostPaths() {
        if (!hostPaths.isEmpty()) {
            return hostPaths;
        }
        if (!hostPath.isEmpty()) {
            return java.util.List.of(hostPath);
        }
        return java.util.List.of();
    }
    public void setHostPaths(java.util.List<String> hostPaths) { this.hostPaths = hostPaths == null ? java.util.List.of() : hostPaths; }
    public Map<String, String> getRepoPaths() { return repoPaths; }
    public void setRepoPaths(Map<String, String> repoPaths) { this.repoPaths = repoPaths == null ? Map.of() : repoPaths; }
    /** The coding agent the person prefers, by its tool's name, or null when unset. */
    public String getPreferredAgent() { return preferredAgent; }
    public void setPreferredAgent(String preferredAgent) { this.preferredAgent = preferredAgent == null || preferredAgent.isBlank() ? null : preferredAgent; }
    public String getIncusBridgeGateway() { return incusBridgeGateway; }
    public void setIncusBridgeGateway(String incusBridgeGateway) { this.incusBridgeGateway = incusBridgeGateway == null ? "" : incusBridgeGateway; }

    // Deliberately not a bean getter: Jackson would serialize its boolean, writing the default out.
    public boolean tuiLiveRefreshEnabled() { return tuiLiveRefresh == null || tuiLiveRefresh; }
    public void setTuiLiveRefresh(Boolean enabled) { this.tuiLiveRefresh = enabled; }
    /** Whether {@code isx branch} names {@code isx overview} as the pool fills; on unless {@code disk-hint: false}. */
    public boolean diskHintEnabled() { return diskHint == null || diskHint; }
    public void setDiskHint(Boolean enabled) { this.diskHint = enabled; }
    /** The {@code artifact-cache:} section, or null when there is none. */
    public ArtifactCacheConfig artifactCache() { return ArtifactCacheConfig.of(artifactCache); }
    /** Bounded, immutable remote-derived Git snapshots. */
    public GitCacheConfig gitCache() { return GitCacheConfig.of(gitCache); }
    /** Stall and total bounds for host-side Git transfers. */
    public GitTransferConfig gitTransfer() { return GitTransferConfig.of(gitTransfer); }
    /** The {@code ready-timeouts:} section, or null when there is none. */
    public ReadyTimeoutsConfig readyTimeouts() { return ReadyTimeoutsConfig.of(readyTimeouts); }
    /** The {@code host-routes:} section; it has no routes when there is none. */
    public HostRoutes hostRoutes() { return HostRoutes.of(hostRoutes); }

    /** The {@code exposed-host-ports:} key; it exposes nothing when there is none. */
    public ExposedHostPorts exposedHostPorts() { return ExposedHostPorts.of(exposedHostPorts); }

    /** The {@code maven-repositories:} section; it declares none when there is none. */
    public MavenRepositories mavenRepositories() { return MavenRepositories.of(mavenRepositories); }

    /** The {@code maven-mirrors:} section; it names no mirror when there is none. */
    public MavenMirrors mavenMirrors() { return MavenMirrors.of(mavenMirrors); }

    /** The {@code confirmed-cache:} key; it caches nothing when there is none. */
    public ConfirmedCache confirmedCache() { return ConfirmedCache.of(confirmedCache); }

    /** The {@code drivers:} section; it grants nothing when there is none. */
    public Drivers drivers() { return Drivers.of(drivers); }

    /** The {@code git-identity:} section, or null when there is none or it is wrong (said through {@code warn}). */
    public GitIdentity gitIdentity(java.util.function.Consumer<String> warn) { return GitIdentity.of(gitIdentity, warn); }

    /** {@link #gitIdentity(java.util.function.Consumer)}, a wrong section said through {@code Warnings}. */
    public GitIdentity gitIdentity() { return gitIdentity(w -> dev.incusspawn.Warnings.warn(lines(w))); }

    /** Sets {@code git-identity:}; only after a person's explicit yes ({@link GitIdentity}). */
    public void useGitIdentity(GitIdentity identity) { this.gitIdentity = identity == null ? null : identity.toYaml(); }

    /** The {@code host-ca:} section, or its defaults (disabled) when absent. */
    public HostCaConfig hostCa() { return HostCaConfig.of(hostCa); }

    /** The {@code workshop:} section, or its defaults when absent or wrong (said through {@code warn}). */
    public WorkshopConfig workshop(java.util.function.Consumer<String> warn) { return WorkshopConfig.of(workshop, warn); }

    /** {@link #workshop(java.util.function.Consumer)}, a wrong section said through {@code Warnings}. */
    public WorkshopConfig workshop() { return workshop(w -> dev.incusspawn.Warnings.warn(lines(w))); }

    /** Sets {@code workshop:}; null clears the section so saving writes nothing. */
    public void useWorkshop(WorkshopConfig config) { this.workshop = config == null ? null : config.toYaml(); }

    /** The {@code rex:} section, or its defaults ({@code auto}) when absent; a wrong value turns the bridge off (said through {@code warn}). */
    public RexConfig rex(java.util.function.Consumer<String> warn) { return RexConfig.of(rex, warn); }

    /** {@link #rex(java.util.function.Consumer)}, a wrong section said through {@code Warnings}. */
    public RexConfig rex() { return rex(w -> dev.incusspawn.Warnings.warn(lines(w))); }

    /** The {@code vm:} section, or its default when absent or wrong (said through {@code warn}). */
    public VmConfig vm(java.util.function.Consumer<String> warn) { return VmConfig.of(vm, warn); }

    /** Sets {@code vm:}; {@link VmConfig#DEFAULT} clears the section so saving writes nothing. */
    public void useVm(VmConfig config) { this.vm = config.toYaml(); }

    /** The {@code host-write-tuning:} section, or its default (offer) when absent or wrong (said through {@code warn}). */
    public HostWriteTuning hostWriteTuning(java.util.function.Consumer<String> warn) { return HostWriteTuning.of(hostWriteTuning, warn); }

    /** Sets {@code host-write-tuning:}; the default clears the section so saving writes nothing. */
    public void useHostWriteTuning(HostWriteTuning tuning) { this.hostWriteTuning = tuning.toYaml(); }

    /**
     * Whether an {@code mcp:} section is left over from before {@code mcp.yaml} (#1331). It is
     * kept like any unknown key and never read: only for telling the user to move it.
     */
    public boolean hasLegacyMcpSection() {
        // An empty one (`mcp:` or `mcp: {}`) set nothing the defaults would widen.
        var section = getExtras().get("mcp");
        return section != null && !(section instanceof Map<?, ?> map && map.isEmpty());
    }

    /**
     * Remove a dotted config path, and any ancestor left empty by the removal.
     *
     * <p>The counterpart to {@link #setConfigByPath}: blanking a key would leave an empty
     * string behind, which reads back as a configured-but-empty credential rather than as
     * absent. Pruning empty parents is what keeps a removed account from lingering as
     * {@code accounts: {acme: {}}}, which {@code AccountResolver} would still list.
     */
    public void removeConfigPath(String dotPath) {
        removeConfigPath(dotPath.split("\\."), dotPath);
    }

    /**
     * As {@link #removeConfigPath(String)}, with the path already split, so a segment such as an
     * account name may hold dots.
     */
    public void removeConfigSegments(String... segments) {
        removeConfigPath(segments, String.join(".", segments));
    }

    private void removeConfigPath(String[] segments, String dotPath) {
        if (segments.length == 0) return;
        if (!walkable(tree(), segments)) return;
        var pruned = removePath(tree(), segments, 0);
        // Re-read the pruned tree into a fresh instance and copy it over this one,
        // so a removed key cannot survive as a stale field.
        var next = pruned == null ? JqObject.builder(0).build() : pruned;
        try {
            copyFrom(Jjq.mapper().fromJqValue(next, SpawnConfig.class));
        } catch (Exception e) {
            throw new RuntimeException("Failed to remove config path " + dotPath, e);
        }
    }

    /** Whether every intermediate of the path is an object (a failed walk is a no-op). */
    private static boolean walkable(JqValue node, String[] segments) {
        for (int i = 0; i < segments.length - 1; i++) {
            if (!(node instanceof JqObject object)) return false;
            node = object.getField(segments[i]);
        }
        return node instanceof JqObject;
    }

    /**
     * Remove {@code segments[i..]} below an object, pruning objects left empty.
     * Returns the rebuilt node, or null when it pruned away entirely. The caller
     * verified the walk first ({@link #walkable}), so intermediates are objects.
     */
    private static JqValue removePath(JqValue node, String[] segments, int i) {
        if (!(node instanceof JqObject object)) return node;
        if (i == segments.length - 1) {
            var rebuilt = withoutKey(object, segments[i]);
            return rebuilt.size() == 0 ? null : rebuilt;
        }
        var child = object.getField(segments[i]);
        if (!(child instanceof JqObject)) return node;
        var pruned = removePath(child, segments, i + 1);
        var builder = JqObject.builder(object.size());
        object.forEach((key, value) -> {
            if (key.equals(segments[i])) {
                if (pruned != null) builder.put(key, pruned);
            } else {
                builder.put(key, value);
            }
        });
        var rebuilt = builder.build();
        return rebuilt.size() == 0 ? null : rebuilt;
    }

    private static JqObject withoutKey(JqObject object, String key) {
        var builder = JqObject.builder(object.size());
        object.forEach((k, v) -> {
            if (!k.equals(key)) builder.put(k, v);
        });
        return builder.build();
    }

    /**
     * Rename one key of the object at {@code parentPath}, keeping its value -- types and nesting
     * intact -- and its position among its siblings. File order is meaningful for accounts: with
     * no usable default, the first usable one in file order is served. No-op when the key is
     * absent; refuses to overwrite an existing {@code to}.
     */
    public void renameConfigKey(String parentPath, String from, String to) {
        var node = tree();
        for (var segment : parentPath.split("\\.")) {
            node = node.getField(segment);
            if (!(node instanceof JqObject)) return;
        }
        var parent = (JqObject) node;
        if (!hasKey(parent, from) || from.equals(to)) return;
        if (hasKey(parent, to)) {
            throw new IllegalArgumentException("'" + to + "' already exists under " + parentPath);
        }
        var renamed = renameKey(parent, from, to);
        var segments = parentPath.split("\\.");
        var rebuilt = segments.length == 0 || (segments.length == 1 && segments[0].isEmpty())
                ? renamed : setChild(tree(), segments, 0, renamed);
        try {
            copyFrom(Jjq.mapper().fromJqValue(rebuilt, SpawnConfig.class));
        } catch (Exception e) {
            throw new RuntimeException("Failed to rename " + parentPath + "." + from, e);
        }
    }

    private static boolean hasKey(JqObject object, String key) {
        return object.keys().contains(key);
    }

    private static JqObject renameKey(JqObject parent, String from, String to) {
        var builder = JqObject.builder(parent.size());
        parent.forEach((key, value) -> builder.put(key.equals(from) ? to : key, value));
        return builder.build();
    }

    /** Rebuild the tree with {@code segments[i..]} replaced by {@code leaf}. */
    private static JqValue setChild(JqValue node, String[] segments, int i, JqValue leaf) {
        if (!(node instanceof JqObject object)) return node;
        var builder = JqObject.builder(object.size());
        object.forEach((key, value) -> {
            if (key.equals(segments[i]) && i == segments.length - 1) {
                builder.put(key, leaf);
            } else if (key.equals(segments[i])) {
                builder.put(key, setChild(value, segments, i + 1, leaf));
            } else {
                builder.put(key, value);
            }
        });
        return builder.build();
    }

    /** Overwrite every field from another instance, for a whole-tree replacement. */
    private void copyFrom(SpawnConfig other) {
        this.claude = other.claude;
        this.github = other.github;
        this.bob = other.bob;
        this.openai = other.openai;
        this.features = other.features;
        this.searchPaths = other.searchPaths;
        this.hostPath = other.hostPath;
        this.hostPaths = other.hostPaths;
        this.repoPaths = other.repoPaths;
        this.incusBridgeGateway = other.incusBridgeGateway;
        this.preferredAgent = other.preferredAgent;
        this.tuiLiveRefresh = other.tuiLiveRefresh;
        this.diskHint = other.diskHint;
        this.artifactCache = other.artifactCache;
        this.gitCache = other.gitCache;
        this.gitTransfer = other.gitTransfer;
        this.readyTimeouts = other.readyTimeouts;
        this.hostRoutes = other.hostRoutes;
        this.exposedHostPorts = other.exposedHostPorts;
        this.mavenRepositories = other.mavenRepositories;
        this.mavenMirrors = other.mavenMirrors;
        this.confirmedCache = other.confirmedCache;
        this.drivers = other.drivers;
        this.gitIdentity = other.gitIdentity;
        this.hostCa = other.hostCa;
        this.workshop = other.workshop;
        this.hostWriteTuning = other.hostWriteTuning;
        this.rex = other.rex;
        this.vm = other.vm;
        getExtras().clear();
        getExtras().putAll(other.getExtras());
    }

    public void setConfigByPath(String dotPath, String value) {
        setConfigSegments(dotPath.split("\\."), value);
    }

    /**
     * As {@link #setConfigByPath(String, String)}, with the path already split, so a segment such
     * as an account name may hold dots.
     */
    public void setConfigSegments(String[] segments, String value) {
        if (segments.length == 0) return;
        var dotPath = String.join(".", segments);
        var tree = setLeaf(tree(), segments, 0, value);
        try {
            // Merge semantics: only the addressed keys change, everything else stays.
            copyFrom(Jjq.mapper().fromJqValue(tree, SpawnConfig.class));
        } catch (Exception e) {
            throw new RuntimeException("Failed to apply config path " + dotPath, e);
        }
    }

    /** Rebuild the tree with the dotted path set to a string, creating intermediate objects. */
    private static JqValue setLeaf(JqValue node, String[] segments, int i, String value) {
        var leaf = i == segments.length - 1
                ? (JqValue) JqString.of(value)
                : setLeaf(childAt(node, segments[i]), segments, i + 1, value);
        if (!(node instanceof JqObject object)) {
            return JqObject.builder(1).put(segments[i], leaf).build();
        }
        var builder = JqObject.builder(object.size() + 1);
        var placed = false;
        for (var key : object.keys()) {
            if (key.equals(segments[i])) {
                builder.put(key, leaf);
                placed = true;
            } else {
                builder.put(key, object.getField(key));
            }
        }
        if (!placed) builder.put(segments[i], leaf);
        return builder.build();
    }

    private static JqValue childAt(JqValue node, String segment) {
        if (node instanceof JqObject object) {
            var child = object.getField(segment);
            if (child instanceof JqObject) return child;
        }
        return JqObject.builder(0).build();
    }

    public static Path configDir() {
        return Environment.configDir();
    }

    /**
     * The config.yaml a benchmark proxy reads instead of the user's ({@code ISX_BENCH_CONFIG}, set
     * only by {@code bench/run.sh}), so its model loads get accounts of their own without an edit
     * to the user's file. Null everywhere else.
     */
    private static volatile Path benchFile;

    /** Reads {@code file} as config.yaml from now on, in this process only; see {@link #benchFile}. */
    public static void useBenchFile(Path file) {
        benchFile = file;
    }

    public static Path file() {
        return file(configDir());
    }

    /**
     * The config.yaml read for {@code configDir}: its own, unless a benchmark named another, which
     * is then the answer for every directory, {@code configDir} ignored. The bench file stands in for
     * this process's one configuration, so a caller asking about any directory gets what was read.
     */
    public static Path file(Path configDir) {
        var bench = benchFile;
        return bench != null ? bench : configDir.resolve("config.yaml");
    }

    /**
     * config.yaml, or an empty configuration when it cannot be read or parsed. That empty one
     * refuses {@link #save}, since saving it would replace every account in the file (#2523): a
     * caller that changes the file reads it with {@link #loadToChange} instead.
     * <p>
     * The empty stand-in drops every setting, so the person is told (#2848): through
     * {@link dev.incusspawn.Warnings}, once per output however often a command reads the file, to
     * stderr on a terminal, to the TUI's warnings while it draws and to the proxy's log.
     */
    public static SpawnConfig load() {
        dev.incusspawn.graal.RuntimeOnly.requireRuntime("SpawnConfig.load()");
        try {
            return loadStrict();
        } catch (IOException e) {
            var reason = YamlErrors.friendly("config.yaml", e);
            ClientLog.warn(reason);
            dev.incusspawn.Warnings.warn(lines(notReadWarning(reason)));
            var empty = new SpawnConfig();
            empty.unreadable = reason;
            return empty;
        }
    }

    /** What {@link #load} warns when config.yaml could not be read: {@code reason} is why. */
    static String notReadWarning(String reason) {
        return "config.yaml cannot be read, so isx ignores every setting in it, accounts and search paths included: " + reason;
    }

    /**
     * config.yaml, read to be changed and saved: a file that cannot be read or parsed stops the
     * caller before it asks anything, and is left as it is. {@code again} says what to run once
     * the file is fixed, such as {@code "run 'isx init' again"}.
     */
    public static SpawnConfig loadToChange(String again) {
        try {
            return loadStrict();
        } catch (IOException e) {
            throw new IllegalStateException(YamlErrors.friendly("config.yaml", e)
                    + "; it is left as it is, so fix it and " + again, e);
        }
    }

    /**
     * How many times this process has read config.yaml: a branch reads it once and hands that
     * read on (#3374), which {@code BranchReadsConfigOnceTest} counts here.
     */
    private static final java.util.concurrent.atomic.AtomicInteger READS = new java.util.concurrent.atomic.AtomicInteger();

    /** {@link #READS}: how many times this process has read config.yaml. */
    public static int reads() {
        return READS.get();
    }

    /** As {@link #load}, but a file that cannot be read or parsed throws instead of reading as empty. */
    public static SpawnConfig loadStrict() throws IOException {
        dev.incusspawn.util.UiThread.check("a read of config.yaml", "SpawnConfig.load");
        READS.incrementAndGet();
        var configFile = file();
        return parsed(bytesOf(configFile));
    }

    private static final byte[] ABSENT = {};

    /** Starts with a dot, which no instance name does: an instance's own lock is {@code <name>.lock} in the same directory. */
    private static final String LOCK_FILE = ".config.lock";

    /** The file's bytes, none when it is not there. */
    private static byte[] bytesOf(Path configFile) throws IOException {
        return HostFile.isAbsent(configFile) ? ABSENT : Files.readAllBytes(configFile);
    }

    private static SpawnConfig parsed(byte[] yaml) throws IOException {
        var config = yaml == ABSENT ? new SpawnConfig() : Jjq.spawnConfig(yaml);
        config.migrateHostPath();
        config.loaded = yaml;
        return config;
    }

    void migrateHostPath() {
        if (hostPath.isEmpty()) return;
        if (hostPaths.isEmpty()) {
            hostPaths = java.util.List.of(hostPath);
        } else if (!hostPaths.contains(hostPath)) {
            var merged = new java.util.ArrayList<>(hostPaths);
            merged.add(0, hostPath);
            hostPaths = java.util.List.copyOf(merged);
        }
        hostPath = "";
    }

    /**
     * Writes this configuration to config.yaml. A file that changed since this was loaded keeps
     * those changes: only what was changed here is applied to it, and this object then holds the
     * result (#3618, {@link ConfigMerge}). So a caller may load, ask a person for as long as they
     * take, and save.
     */
    public void save() {
        if (unreadable != null) {
            throw new IllegalStateException(unreadable + "; it is left as it is, so fix it and try again");
        }
        try (var lock = HostLock.acquireOrDegrade(Environment.lockDir().resolve(LOCK_FILE), "saving config.yaml",
                waiting -> dev.incusspawn.Warnings.warnNow(lines(waiting)),
                degraded -> dev.incusspawn.Warnings.warn(lines(degraded)))) {
            migrateHostPath();
            var configFile = file();
            var warnings = keepChangesSinceLoaded(configFile);
            var yaml = Jjq.toYaml(this, SchemaModeline.CONFIG);
            // Owner-only from the first byte (config contains tokens) and swapped in whole,
            // so concurrent CLI/TUI/proxy readers never see a truncated file.
            HostFile.at(configFile).durable().followingLinks().ownerOnly().replace(yaml);
            loaded = yaml.getBytes(StandardCharsets.UTF_8);
            edits.saved();
            for (var warning : warnings) dev.incusspawn.Warnings.warn(lines(warning));
        } catch (IOException e) {
            // A HostFile.Failure already names the file and what fixes it
            throw new RuntimeException(e instanceof HostFile.Failure ? e.getMessage() : "Failed to save config: " + e.getMessage(), e);
        }
    }

    /**
     * Takes into this configuration what changed in the file since it was loaded.
     *
     * @return what to warn of once it is saved
     */
    private java.util.List<String> keepChangesSinceLoaded(Path configFile) throws IOException {
        // One made in memory, never loaded, is the whole file
        if (loaded == null) return java.util.List.of();
        // Not bytesOf: an editor may move the file away between its look and its read
        var current = HostFile.readIfPresent(configFile).orElse(ABSENT);
        if (Arrays.equals(current, loaded)) return java.util.List.of();
        SpawnConfig now;
        try {
            now = parsed(current);
        } catch (IOException e) {
            throw new IllegalStateException(YamlErrors.friendly("config.yaml", e)
                    + "; it changed while isx was running and is left as it is, so nothing was saved: fix it and try again", e);
        }
        var before = parsed(loaded);
        if (holdsNothing(current)) {
            // An editor that empties the file before it writes it, or moves it away first, removed
            // no account: a file isx saved without one still has its keys
            return before.tree().equals(new SpawnConfig().tree()) ? java.util.List.of() : java.util.List.of(EMPTIED_WARNING);
        }
        NamespaceAccounts.alignLayouts(before, this, now);
        var movedAway = NamespaceAccounts.alignRenames(before, this, now);
        NamespaceAccounts.dropPickedDefaults(before, this, now);
        movedAway.addAll(NamespaceAccounts.forgetRewritten(before, this, now));
        var mine = tree();
        var merged = ConfigMerge.merge(before.tree(), mine, now.tree());
        var defaults = new java.util.LinkedHashMap<String, String>();
        for (var namespace : NamespaceAccounts.withAccounts(this, now)) {
            var name = AccountResolver.defaultName(merged.tree(), namespace);
            if (hasAccount(tree(), namespace, name) || hasAccount(now.tree(), namespace, name)) defaults.put(namespace, name);
        }
        copyFrom(Jjq.mapper().fromJqValue(merged.tree(), SpawnConfig.class));
        var warnings = new java.util.ArrayList<String>();
        var replaced = new java.util.ArrayList<>(movedAway);
        replaced.addAll(merged.replaced());
        if (!replaced.isEmpty()) warnings.add(replacedWarning(replaced));
        for (var namespace : NamespaceAccounts.withAccounts(this)) {
            NamespaceAccounts.sameButForCase(tree(), namespace).stream()
                    .filter(pair -> !(hasAccount(mine, namespace, pair.get(0)) && hasAccount(mine, namespace, pair.get(1)))
                            && !(hasAccount(now.tree(), namespace, pair.get(0)) && hasAccount(now.tree(), namespace, pair.get(1))))
                    .forEach(pair -> warnings.add(sameButForCaseWarning(namespace, pair.get(0), pair.get(1))));
        }
        // One side made an account the default while the other removed it
        defaults.forEach((namespace, name) -> {
            if (hasAccount(tree(), namespace, name)) return;
            NamespaceAccounts.moveDefault(this, namespace, AccountResolver.shapeOf(this, namespace),
                    AccountResolver.defaultName(now.tree(), namespace), AccountResolver.defaultName(mine, namespace));
            warnings.add(movedDefaultWarning(namespace, name, AccountResolver.defaultName(tree(), namespace)));
        });
        return warnings;
    }

    /** Whether the file is missing, empty or only comments. */
    private static boolean holdsNothing(byte[] yaml) {
        return new String(yaml, StandardCharsets.UTF_8).lines().map(String::strip)
                .allMatch(line -> line.isEmpty() || line.startsWith("#") || line.equals("---"));
    }

    static final String EMPTIED_WARNING = "config.yaml was missing or empty when this command saved it, "
            + "so isx wrote back every setting it had read from it, accounts included, with what this command set. "
            + "If you emptied it on purpose, remove them again.";

    private static boolean hasAccount(JqValue tree, String namespace, String name) {
        return !name.isEmpty() && AccountResolver.hasAccountsBlock(tree, namespace)
                && tree.getField(namespace).getField(AccountResolver.ACCOUNTS_KEY) instanceof JqObject accounts
                && accounts.has(name);
    }

    /** What {@link #save} warns when the default account was removed by one command while another chose it. */
    static String movedDefaultWarning(String namespace, String removed, String now) {
        return "config.yaml was changed by another command or an editor while this one was running. "
                + "The default " + namespace + " account '" + removed + "' was removed, "
                + (now.isEmpty() ? "and no " + namespace + " account is left." : "so the default is now '" + now + "'.");
    }

    /** What {@link #save} warns when each side added an account and only the case of their names differs (#3225). */
    static String sameButForCaseWarning(String namespace, String first, String second) {
        return "config.yaml was changed by another command or an editor while this one was running. "
                + "It now has the " + namespace + " accounts '" + first + "' and '" + second
                + "', which differ only in case, and on a Mac two such accounts share one sign-in. "
                + "Rename one with 'isx account rename " + namespace + "=" + second + " <new-name>', "
                + "and if they are sign-ins, sign in to both again.";
    }

    /** What {@link #save} warns when it replaced another's change to the same keys, which it names without their values. */
    static String replacedWarning(java.util.List<String> keys) {
        return "config.yaml was changed by another command or an editor while this one was running. "
                + "Both changed " + String.join(", ", keys) + ", and isx saved what this command set.";
    }
}
