package dev.incusspawn.tool;

import dev.incusspawn.config.EnvEntry;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.incus.Container;
import dev.incusspawn.proxy.ProofToken;
import dev.incusspawn.util.Output;

import java.util.List;

/**
 * A tool that can be installed into a template image during build.
 * Implementations are discovered automatically via CDI.
 */
public interface ToolSetup {

    /**
     * The pattern of the {@code model} parameter of an agent that can reach an OpenAI-compatible
     * gateway (Pi, opencode): a model ID as that provider names it. A {@code /} is allowed after
     * the first character, since gateways name their models {@code <org>/<model>}. A quote,
     * backslash, space or control character is not, so the value cannot end the JSON string the
     * setup writes it into. Codex, Gemini CLI and Copilot reach only their vendor's API and keep
     * their native IDs, without {@code /}: isx's Codex has no provider to point elsewhere.
     */
    String MODEL_ID_PATTERN = "^[a-zA-Z0-9][-a-zA-Z0-9._@:/]*$";

    /** Short name for display during build (e.g. "podman", "gh", "claude"). */
    String name();

    /** Human-readable description shown in menus (e.g. "GitHub — a token for Git and gh"). */
    default String description() { return ""; }

    /**
     * Always-true fact about this tool that an agent must know <em>before</em> acting,
     * rendered into the build's agent instructions. Null for most tools.
     * Reserve it for things that cause a wrong action if unknown; procedural how-to
     * content belongs in a skill, which loads on demand instead of every session.
     */
    default String agentNote() { return null; }

    /**
     * Whether this tool is a coding agent a person works with, such as Claude Code: a template that
     * installs one is offered for approval by {@code isx mcp setup} (#2178). False for most tools.
     */
    default boolean codingAgent() { return false; }

    /**
     * Where this tool's agent reads the build's generated instructions: outside agentuser's
     * home, a hardlink to the one stored copy, root-owned; inside it, agentuser's own copy.
     * Prefer a path outside the home, so the user's own file stays theirs, and one the tool
     * never writes, since a write would reach every agent's link. Null for a tool that is not
     * an agent.
     */
    default String environmentContextPath() { return null; }

    /**
     * The file at {@link #environmentContextPath} for an agent that does not read the
     * instructions as Markdown: them, rendered in the format it reads, written in place rather
     * than linked. It starts with the generator's heading, so a later build knows the file as
     * its own. Null, the default, for an agent that reads the stored copy as it is.
     */
    default String renderEnvironmentContext(String instructions) { return null; }

    /**
     * Skills this tool ships, installed when the tool is. Use these for the procedures
     * that drive the tool — they load on demand, unlike {@link #agentNote()}, which is
     * in context for every session. Bare skill names resolve against this definition's
     * own {@code skills.repo}, not the image's.
     */
    default ImageDef.SkillsDef skills() { return ImageDef.SkillsDef.EMPTY; }

    /**
     * The MCP servers this tool provides, for a template that sets {@code resolvedParams}: the
     * build registers each with every agent in the image whose {@link #mcpClient} is not null,
     * once every tool is set up. Empty for most tools; a YAML tool's {@code mcp:} entries.
     */
    default java.util.List<McpServer> mcpServers(java.util.Map<String, String> resolvedParams) {
        return java.util.List.of();
    }

    /**
     * The {@code mcp:} entries this tool repeats over a {@code proxy.configuration} list, one
     * server per item the proxy serves ({@link McpServer#forEach}): the build expands them from
     * the host's {@code config.yaml}, so they are not in {@link #mcpServers}.
     */
    default java.util.List<ToolDef.McpEntry> mcpForEach() {
        return java.util.List.of();
    }

    /**
     * Whether this tool gives an agent MCP servers and no command to run, so the agent
     * instructions name its servers and leave it off the installed tools, where an agent would
     * look for a program on the PATH (#2373).
     */
    default boolean onlyMcpServers() { return false; }

    /**
     * How this agent takes the MCP servers the image's tools declare ({@link #mcpServers}), or
     * null for a tool that is not an MCP client. An agent added here gets every tool's servers
     * with no change to those tools.
     */
    default McpClient mcpClient() { return null; }

    /** Proxy definition for credential injection by the MITM proxy. Null if this tool has no proxy config. */
    default ToolDef.ProxyDef proxy() { return null; }

    /**
     * The environment variables this tool reads a proxied credential from, each filled at every
     * start with the instance's proof token for its namespace (#1106) -- a declaration, so the
     * start, the proxy and {@code isx doctor} all read the same one and nothing lists variables
     * by name. Derived from {@link #proxy()}'s {@code placeholders}, in the namespace its
     * credential belongs to; override for a tool that spends another tool's credential without
     * a proxy entry of its own, as pi does. Declaring a variable sets nothing: a start only
     * replaces a variable the build exported.
     */
    default List<ProofToken.Placeholder> placeholders() {
        var proxy = proxy();
        if (proxy == null) return List.of();
        var namespaces = credentialNamespaces();
        // No single namespace: the declarations are refused (ProofToken.Placeholder.problem)
        var namespace = namespaces.size() == 1 ? namespaces.iterator().next() : "";
        return proxy.getPlaceholders().stream()
                .map(p -> new ProofToken.Placeholder(p.getEnv(), p.getPrefix(), namespace))
                .toList();
    }

    /**
     * Whether this tool's {@link #proxy()} configuration is its own credential, rather than
     * borrowing another tool's (e.g. {@code CopilotSetup} reuses the {@code gh} tool's PAT via
     * {@code github.token}). {@code isx init}'s credential menu uses this to avoid listing a
     * "configure X" entry that silently edits some other tool's secret.
     */
    default boolean hasOwnCredentials() { return true; }

    /**
     * What this tool's credential accounts look like: which keys hold the credential, and when an
     * account is unusable. Derived from the {@code secret: true} entries of {@link #proxy()}, so
     * a tool -- including one defined only in YAML -- has to declare nothing further to get named
     * accounts. Override only when usability depends on more than those keys being set, as it
     * does for Claude, whose accounts each carry an auth type.
     */
    default dev.incusspawn.config.AccountShape accountShape() {
        return dev.incusspawn.config.AccountShape.declaredBy(proxy());
    }

    /**
     * An account of this tool's namespace that holds no credential in {@code config.yaml}: a
     * sign-in the proxy keeps on the host once a guest's tool has signed in through it (#2443).
     * {@code isx init} offers it beside the credential the proxy definition declares and saves
     * an account of {@code type}.
     *
     * @param type           the account's {@code type:} value
     * @param label          what the choice is called in {@code isx init}: "Google account"
     * @param description    the lines under that choice: what it needs and when the sign-in happens
     * @param keyDescription the line under the other choice, the credential the tool declares
     * @param help           what to tell the user once the kind is chosen: how the sign-in happens
     * @param outcome        the one line that says what was saved
     * @param tools          the tools that can sign in this way, the only ones a first run offers it to
     */
    record HostedSignIn(String type, String label, String description, String keyDescription,
                        java.util.List<String> help, String outcome, java.util.List<String> tools) {}

    /**
     * A question {@code isx init}'s first run asks about this agent before its account, whose
     * answer is a parameter of the first template (#2536): Pi's and opencode's provider decides
     * which account they spend. Null, the default, for an agent with nothing to ask.
     */
    default FirstRunQuestion firstRunQuestion() { return null; }

    /**
     * A first-run question about one of this tool's parameters.
     *
     * @param parameter the parameter the answer sets, one of {@link #parameters()}
     * @param question  what is asked, shown as given above the numbered choices
     * @param choices   what may be answered, the first the parameter's default
     * @param other     the last choice, a value the person types, or null for none
     */
    record FirstRunQuestion(String parameter, String question, java.util.List<Choice> choices, Choice other) {}

    /**
     * One answer to a {@link FirstRunQuestion}.
     *
     * @param label  the choice as a person knows it, and a line under it after a newline
     * @param value  the parameter's value, null for the parameter's default (nothing written);
     *               for the typed choice, the question that asks for the value
     */
    record Choice(String label, String value) {}

    /**
     * What a person has to do the first time this agent starts in an instance, beyond opening it:
     * short lines for the end of {@code isx init}'s first run, none when it just starts.
     */
    default java.util.List<String> firstStartNote(dev.incusspawn.config.SpawnConfig config) { return java.util.List.of(); }

    /** The hosted sign-in this tool's namespace accepts, or null when its accounts all hold a credential. */
    default HostedSignIn hostedSignIn() { return null; }

    /**
     * What the proxy answers a proven request with when it spends this namespace's credential
     * and the instance's account holds its credential outside {@code config.yaml}
     * ({@link AccountShape#credentialOutsideConfig}), so there is no key to inject. Nothing is
     * sent upstream either way; this says why, in the terms of the tools that send such a
     * request. Null keeps a generic reason.
     *
     * @param instance the instance that sent it
     * @param account  its account, one that holds its credential outside {@code config.yaml}
     */
    default String signInRefusal(String instance, String account) { return null; }

    /**
     * The credential namespaces this tool spends -- the ones whose account choice matters to an
     * instance that has it. Derived from {@link #proxy()}: each entry's namespace, including one
     * it borrows from another tool (Copilot's {@code github.token}). Override for a tool that
     * uses another tool's credential without declaring a proxy entry of its own.
     */
    default java.util.Set<String> credentialNamespaces() {
        var proxy = proxy();
        var namespaces = new java.util.LinkedHashSet<String>();
        if (proxy == null) return namespaces;
        for (var entry : proxy.getConfiguration().values()) {
            var namespace = proxy.namespaceOf(entry);
            if (!namespace.isBlank()) namespaces.add(namespace);
        }
        return namespaces;
    }

    /**
     * As {@link #credentialNamespaces()}, for a template that sets {@code resolvedParams} --
     * override for a tool whose parameters decide which credential it spends.
     */
    default java.util.Set<String> credentialNamespaces(java.util.Map<String, String> resolvedParams) {
        return credentialNamespaces();
    }

    /**
     * What an instance with this tool would be missing, for its account {@code selection}, beyond
     * the declared {@code secret: true} entries of its credential namespaces -- which are checked
     * for every tool regardless. {@code ""} when nothing. Override when being ready takes more
     * than a key being set, as Claude's typed accounts do.
     */
    default String credentialProblem(dev.incusspawn.config.SpawnConfig config,
                                     java.util.Map<String, String> resolvedParams,
                                     java.util.Map<String, String> selection) {
        return "";
    }

    /**
     * What fixes the problem {@link #credentialProblem} reports, when adding or replacing the
     * namespace's account with {@code isx account add} would not; {@code null} for that step.
     * A remedy is never asked for at {@code isx branch} or {@code isx build}, so a person is not
     * asked for a secret that leaves the branch refused.
     */
    default Remedy credentialRemedy(dev.incusspawn.config.SpawnConfig config,
                                    java.util.Map<String, String> resolvedParams,
                                    java.util.Map<String, String> selection) {
        return null;
    }

    /** The command that fixes a credential problem, and what to say beside it, one sentence each. */
    record Remedy(String command, java.util.List<String> notes) {}

    /**
     * What this tool cannot do with the account {@code selection} resolves its credential to,
     * when other tools can and so nothing refuses it; {@code null} when nothing. Copilot CLI does
     * not take a classic GitHub token, which Git and gh do (#3211). Said at build, branch and
     * account change, never a refusal: the account stays in use. {@code resolvedParams} are the
     * template's, for a tool whose parameters decide which credential it spends.
     */
    default CredentialWarning credentialWarning(dev.incusspawn.config.SpawnConfig config,
                                                java.util.Map<String, String> resolvedParams,
                                                java.util.Map<String, String> selection) {
        return null;
    }

    /**
     * A warning about an account of {@code namespace}: its line and its advice, one sentence
     * each, as {@code BuildOutput.warn} takes them.
     */
    record CredentialWarning(String namespace, String message, java.util.List<String> details) {}

    /**
     * Why this tool, for a template that sets {@code resolvedParams}, needs the credential
     * {@link #credentialProblem} names, and what would do instead; an empty list when that goes
     * without saying (a blank sentence counts as none). Pi spends Claude's account only because of its provider, so it says so and
     * offers another. Not shown when another tool needs that credential regardless. One sentence
     * per element, so one shared by several templates' notes is said once.
     */
    default java.util.List<String> credentialNote(java.util.Map<String, String> resolvedParams) {
        return java.util.List.of();
    }

    /**
     * A short, secret-free description of one of this tool's accounts -- what kind of
     * credential it is, or whose -- for listings such as {@code isx account list}; defaults to
     * the single secret entry's description when there is one, or {@code ""} otherwise. Never
     * include the credential itself.
     */
    default String describeAccount(dev.incusspawn.config.SpawnConfig config, String accountName) {
        var p = proxy();
        if (p == null) return "";
        var secrets = p.getConfiguration().values().stream()
                .filter(ToolDef.ConfigEntry::isSecret)
                .toList();
        if (secrets.size() == 1 && secrets.getFirst().getDescription() != null) {
            return secrets.getFirst().getDescription().strip();
        }
        return "";
    }

    /**
     * What the build <em>derived</em> from this account and wrote into the image, or {@code ""}
     * when the account makes no difference to what gets baked.
     *
     * <p>Credentials themselves never enter a container -- the proxy substitutes them -- so a
     * tool that only has a header injected on its behalf bakes nothing and its accounts are
     * freely interchangeable. Two tools are not like that. Claude's auth mode decides which
     * variables {@code envEntries} writes into {@code isx-env.sh}, so it returns the mode:
     * accounts of the same mode remain interchangeable. GitHub derives {@code user.name} and
     * {@code user.email} from whoever the token belongs to, so it returns the account name with
     * a fingerprint of its token and email: any change of either is a change of identity.
     *
     * <p>The build stamps this under {@link dev.incusspawn.incus.Metadata#accountIdentityKey}.
     * A later re-point compares against it and, when it differs, either asks the tool to bring
     * the instance in line ({@link #rebakeForAccount}) or refuses the swap.
     *
     * @param accountName the account being considered, as named in {@code <ns>.accounts}
     */
    default String bakedAccountIdentity(dev.incusspawn.config.SpawnConfig config, String accountName) {
        return "";
    }

    /**
     * Whether this tool can re-derive what it baked, so a re-point is reconciled rather than
     * refused. Answerable without a container, because selection has to decide before any
     * instance is started.
     */
    default boolean canRebakeForAccount() { return false; }

    /**
     * Whether an instance pinned to an account, whose template stamped nothing for this tool's
     * namespace, is re-derived (once; the stamp is then written). For a tool whose old templates
     * hold nothing to compare a move against, and whose re-derive is idempotent and cheap where
     * the tool is absent. Never for one whose guest state may predate stamps and be right (gh).
     */
    default boolean rederivesWhenUnstamped() { return false; }

    /**
     * The namespace whose re-derive this tool's {@code install} and {@code reconfigure} already
     * do in full, from the account selection they are handed, or null. A build that ran either
     * then skips that namespace's re-derive, which would write the same files again (#3300).
     * The namespace's owner is asked to re-derive, but it may be another tool that writes the
     * files: agy's mode is the {@code gemini} identity.
     */
    default String setupBakesIdentityOf() { return null; }

    /**
     * Bring an already-built instance in line with a different account, re-deriving whatever
     * {@link #bakedAccountIdentity} describes. Only called when
     * {@link #canRebakeForAccount()} is true.
     *
     * <p>GitHub clears the git identity and asks the API again, which resolves through the
     * proxy and therefore answers for the new account by itself. Claude declines: its auth mode
     * lives in the environment a running agent has already read.
     *
     * @return what a person has to restart inside the instance for the change to reach a program
     *         already running there, said to them as it is; {@code null} when nothing does, as for
     *         a git identity, which every commit reads again
     */
    default String rebakeForAccount(Container container, String accountName) {
        throw new UnsupportedOperationException(name() + " cannot re-derive its baked identity");
    }

    /**
     * What to tell a person who just moved an instance to {@code account}, when this tool takes
     * it up only at the instance's next start because isx delivers the credential there (Codex's
     * ChatGPT session); {@code null} when the proxy's next request is enough, as for every
     * credential it injects.
     *
     * @param instanceConfig the instance's {@code user.*} keys as read before the move, for what
     *                       its last start delivered and which tools its build installed
     * @param account        the account the instance now resolves to; {@code ""} for none
     * @param stopped        whether the instance is stopped, so that its next start comes anyway
     */
    default String takesEffectAtStart(dev.incusspawn.config.SpawnConfig config,
                                      io.hyperfoil.tools.jjq.value.JqValue instanceConfig,
                                      String instance, String account, boolean stopped) {
        return null;
    }

    /**
     * Whether this tool is in the instance but what {@link #bakedAccountIdentity} describes is
     * not -- gh installed with no git identity. Asks the guest, so it is only called where a
     * guest exec is affordable: once per build, and once on the first use of an instance whose
     * template predates {@link dev.incusspawn.incus.Metadata#ACCOUNT_IDENTITY_VERIFIED}. Only
     * meaningful for a tool that {@linkplain #canRebakeForAccount can re-derive}.
     */
    default boolean lacksBakedIdentity(Container container) { return false; }

    /**
     * What a build says when it ends with this tool's identity missing and no account to supply
     * it ({@link #lacksBakedIdentity}), or {@code null} to say nothing.
     *
     * @param accountName the account the template uses, which has no credential to derive from,
     *                    or {@code ""} when the namespace has no account at all
     */
    default String unbakedIdentityWarning(String accountName) { return null; }

    /**
     * {@link #unbakedIdentityWarning(String)}, knowing the config the build read: an identity
     * config.yaml supplies some other way may make the warning untrue.
     */
    default String unbakedIdentityWarning(dev.incusspawn.config.SpawnConfig config, String accountName) {
        return unbakedIdentityWarning(accountName);
    }

    /**
     * What an {@link #bakedAccountIdentity} stamp becomes when account {@code from} is renamed
     * to {@code to}, or {@code null} when the stamp does not name the account -- a Claude auth
     * mode, which an account's name could coincide with without being it. Pure string work, so
     * it also applies to an account that is incomplete when renamed.
     */
    default String renameBakedIdentity(String baked, String from, String to) {
        return null;
    }

    /** Feature flag that must be enabled for this tool to be available. Null means always available. */
    default String feature() { return null; }

    /**
     * Why this tool cannot be installed on an instance of architecture {@code arch}
     * ({@code x86_64}, {@code aarch64}), as a phrase that follows the tool's name ("supports only
     * x86_64"), or null when it can. A build refuses a template that would install it (#2357).
     */
    default String unsupportedOn(String arch) { return null; }

    /** Packages this tool needs installed via dnf. Used to batch all installs into one call. */
    default java.util.List<String> packages() { return java.util.List.of(); }

    /**
     * The files {@link #install} fetches through {@link DownloadCache} with a checksum, for an
     * instance of {@code arch} ({@code x86_64}, {@code aarch64}), so they can be fetched ahead of
     * the build (#2411). A download whose version is only known at build time is not listed.
     */
    default java.util.List<DownloadCache.Pinned> pinnedDownloads(String arch) { return java.util.List.of(); }

    /** Package repositories this tool needs enabled before packages are installed. */
    default java.util.List<ImageDef.PackageRepo> packageRepos() { return java.util.List.of(); }

    /** Other tools that must be installed before this one. */
    default java.util.List<String> requires() { return java.util.List.of(); }

    /**
     * Tools that cannot be installed in the same template chain as this one, such as two that
     * install the same command. Either side declaring it is enough: a build refuses a chain that
     * holds both before it creates anything (design/templates.md "Tools that cannot share an image").
     */
    default java.util.List<String> conflicts() { return java.util.List.of(); }

    /**
     * Adds {@code name} and everything it (transitively) {@linkplain #requires requires} to
     * {@code into}. A name missing from {@code allTools} is still added, just not expanded.
     */
    static void addWithRequires(String name, java.util.Map<String, ToolSetup> allTools,
                                java.util.Set<String> into) {
        if (!into.add(name)) return; // already visited -- also guards against a requires cycle
        var tool = allTools.get(name);
        if (tool == null) return;
        for (var dep : tool.requires()) {
            addWithRequires(dep, allTools, into);
        }
    }

    /**
     * Parameters a template entry resets when it writes the key's parameter without them, each
     * key mapped to the parameters that follow it (#2934): Pi's {@code model} follows its
     * {@code provider}, so a child that changes the provider gets the new provider's default model,
     * never the ancestor's model on another provider. Empty by default: an entry changes only
     * what it writes ({@link ChainParameters}).
     */
    default java.util.Map<String, java.util.List<String>> followingParameters() {
        return java.util.Map.of();
    }

    /**
     * Parameter definitions for this tool. Returns an empty map by default.
     * Tools can override this to declare parameters with validation rules.
     */
    default java.util.Map<String, ToolDef.ParameterDef> parameters() {
        return java.util.Map.of();
    }

    /** Tool-specific guidance appended when a parameter name or value fails validation. */
    default String parameterErrorHint(String parameter) {
        return "";
    }

    /** What this tool needs of the instance it runs in, memory alone so far (#2355, {@link MemoryNeed}). */
    default ToolDef.Resources resources() {
        return ToolDef.Resources.NONE;
    }

    /** Runtime actions this tool contributes to the TUI actions menu. */
    default java.util.List<ToolDef.ActionEntry> actions() { return java.util.List.of(); }

    /**
     * Environment for a build that selected particular credential accounts.
     *
     * <p>Only tools whose baked environment depends on which account is in use need this --
     * Claude, whose auth mode decides the variable set. Everything else ignores the selection
     * and the default delegates, so a tool that does not care is unaffected.
     *
     * @param accountSelection config namespace → account name; a namespace absent from it
     *     uses the configured default
     */
    default java.util.List<EnvEntry> envEntries(java.util.Map<String, String> resolvedParams,
                                                java.util.Map<String, String> accountSelection) {
        return envEntries(resolvedParams);
    }

    /**
     * Install against a build that selected particular credential accounts. Only tools that
     * derive something from the account need this; the default ignores it.
     */
    default void install(Container container, java.util.Map<String, String> resolvedParams,
                         java.util.Map<String, String> accountSelection) {
        install(container, resolvedParams);
    }

    /**
     * {@link #install(Container, java.util.Map, java.util.Map)} as the build runs it, in its step of
     * the Tools group: {@code tools} is that group, and the only place a setup writes its progress
     * ({@code tools.stepProgress}), so no line of a setup can land outside the section it is about
     * (#1935). The build opens and closes the step itself, so a setup never labels it. A setup
     * that reports no progress keeps the default.
     */
    default void install(Container container, java.util.Map<String, String> resolvedParams,
                         java.util.Map<String, String> accountSelection, Output.Group tools) {
        install(container, resolvedParams, accountSelection);
    }

    /**
     * The section a setup reports into when it runs outside a build's Tools group (a test, or
     * an entry point that never opened one): the output its container reports through.
     */
    static Output.Group outsideBuild(Container container) {
        return Output.Group.of(container.out(), () -> {});
    }

    /**
     * Environment variable declarations contributed by this tool.
     * Returned entries are collected by the build system, merged with template
     * env entries, validated for conflicts, and written to
     * {@code /etc/profile.d/isx-env.sh}.
     */
    default java.util.List<EnvEntry> envEntries(java.util.Map<String, String> resolvedParams) {
        return java.util.List.of();
    }

    /**
     * Install and configure this tool inside the given container. Packages are already installed.
     *
     * @param container the container to install into
     * @param resolvedParams parameter values (already validated and with defaults applied)
     */
    void install(Container container, java.util.Map<String, String> resolvedParams);

    /**
     * A command that exits 0 when this tool works, its first output line reported as the
     * version -- or {@code null} for none. It runs after every tool is installed, as the image's
     * user in a login shell that loads {@code isx-env.sh}, so it may rely on another tool's
     * environment -- unless {@link #verifyAsRoot} says it needs root, when it gets root's own
     * environment instead and cannot; see {@link ToolVerifier}.
     */
    default String verifyCommand(java.util.Map<String, String> resolvedParams) {
        return null;
    }

    /**
     * Whether {@link #verifyCommand} needs root. By default it runs as the image's user in a login
     * shell -- what that user gets, and nothing a root-only run could leave behind in their home.
     * A check that reads root-only files (sshd's host keys) says so, and then runs in root's own
     * environment, without {@code isx-env.sh}: it cannot rely on another tool's env entries.
     */
    default boolean verifyAsRoot() {
        return false;
    }

    /**
     * Apply only reconfigurable parameter changes without a full reinstall.
     * Called when a child template overrides reconfigurable parameters of a
     * tool already installed by an ancestor. Defaults to {@link #install}.
     */
    default void reconfigure(Container container, java.util.Map<String, String> resolvedParams) {
        install(container, resolvedParams);
    }

    /**
     * {@link #reconfigure(Container, java.util.Map)} against a build that selected particular
     * credential accounts, as {@link #install(Container, java.util.Map, java.util.Map)} is: a
     * child template's own {@code accounts:} decide what a tool derives from the account there
     * too. Only tools that derive something from the account need this; the default ignores it.
     */
    default void reconfigure(Container container, java.util.Map<String, String> resolvedParams,
                             java.util.Map<String, String> accountSelection) {
        reconfigure(container, resolvedParams);
    }

    /**
     * {@link #reconfigure(Container, java.util.Map, java.util.Map)} in its step of the Tools group,
     * as {@link #install(Container, java.util.Map, java.util.Map, Output.Group)} is.
     */
    default void reconfigure(Container container, java.util.Map<String, String> resolvedParams,
                             java.util.Map<String, String> accountSelection, Output.Group tools) {
        reconfigure(container, resolvedParams, accountSelection);
    }

    /**
     * Brings the guest files isx owns for this tool up to date in a child build that inherits the
     * tool from an ancestor without installing or reconfiguring it, so a parent built by an older
     * isx does not hand its children files this one writes differently (#1108). Each call rewrites
     * them; a tool whose files never change keeps the default, which does nothing.
     */
    default void refreshInherited(Container container) {}

    /**
     * {@link #refreshInherited(Container)} against a build that selected particular credential
     * accounts, as {@link #install(Container, java.util.Map, java.util.Map)} is: a tool that
     * derives a file from the account derives it from the child's selection. The default
     * ignores it.
     */
    default void refreshInherited(Container container, java.util.Map<String, String> accountSelection) {
        refreshInherited(container);
    }
}
