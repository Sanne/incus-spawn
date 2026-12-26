package dev.incusspawn.command;

import dev.incusspawn.incus.HostShare;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.incus.GuestExec;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqValues;
import dev.incusspawn.BuildInfo;
import dev.incusspawn.command.BuildTools.ResolvedTool;
import dev.incusspawn.command.BuildTools.ToolResolution;
import dev.incusspawn.config.AgentContextGenerator;
import dev.incusspawn.config.EnvEntry;
import dev.incusspawn.config.EnvResolver;
import dev.incusspawn.config.Printed;
import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.InstanceUpdate;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.DnfCacheDevice;
import dev.incusspawn.tool.AntigravitySetup;
import dev.incusspawn.tool.ClaudeSetup;
import dev.incusspawn.tool.CodexSetup;
import dev.incusspawn.tool.GhSetup;
import dev.incusspawn.git.RepoRemotes;
import dev.incusspawn.tool.ToolVerifier;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.OutputFormat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static dev.incusspawn.tool.ClaudeSetup.CLAUDE_JSON_PATH;
import static dev.incusspawn.command.BuildProgress.dnfCommand;
import static dev.incusspawn.command.BuildProgress.runDnf;
import static dev.incusspawn.command.BuildProgress.runWithSpinner;
import static dev.incusspawn.command.BuildProgress.stepFrom;
import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;

/**
 * The steps a build runs in its guest: packages and their repos, tool setup, the environment
 * and agent context files, SELinux on a VM, the agents' repo trust, and the shared DNF cache.
 */
public class GuestProvisioning {

    private final IncusClient incus;

    GuestProvisioning(IncusClient incus) {
        this.incus = incus;
    }

    static void removePackages(Container container, ImageDef imageDef) {
        var quoted = quotedNames(imageDef.getRemovePackages());
        if (quoted.isEmpty()) return;
        BuildOutput.stepStart("Removing unnecessary packages");
        container.sh(
                "dnf remove -y --setopt=clean_requirements_on_remove=True -- " + quoted + " 2>/dev/null; true");
        BuildOutput.stepDone();
    }

    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    /**
     * The names as shell words, an item such as {@code "a b"} giving two: as one word it would name
     * nothing, and dnf and systemctl would skip it unseen. Blank ones are left out, since a single
     * '' makes {@code systemctl mask} mask nothing.
     */
    private static String quotedNames(List<String> names) {
        return names.stream().flatMap(WHITESPACE::splitAsStream).filter(name -> !name.isEmpty())
                .map(Container::shellQuote).collect(Collectors.joining(" "));
    }

    static final String SELINUX_CONFIG = "/etc/selinux/config";

    /**
     * Pins a VM guest's SELinux to {@code disabled} before any package is installed (#842).
     * The base image ships no policy and a filesystem nothing ever labelled, but a package
     * like {@code perl} pulls in {@code selinux-policy-targeted}, whose {@code %post} writes
     * {@code SELINUX=enforcing}: the next boot then denies the incus-agent's vsock
     * {@code listen} and the instance is unreachable. Relabelling cannot fix that -- the
     * targeted policy has no rule for the agent at all. The {@code %post} only writes the
     * file when it is missing or empty, so a non-empty file seeded here also survives every
     * later install, in the template and in its branches. An existing file is rewritten, not
     * skipped. That cannot rescue a parent whose file already says {@code enforcing}: its copy
     * boots enforcing and the agent is gone before this runs. Such a parent was built by an
     * older isx, so {@code isImageOutdated} has {@code buildChain} rebuild it first.
     */
    static void disableGuestSelinux(Container container) {
        container.sh(disableSelinuxScript(SELINUX_CONFIG))
                .assertSuccess("Failed to disable SELinux in the VM guest");
    }

    static String disableSelinuxScript(String config) {
        return "if grep -q '^[[:space:]]*SELINUX=' " + config + " 2>/dev/null; then "
                + "sed -i 's/^[[:space:]]*SELINUX=.*/SELINUX=disabled/' " + config + "; "
                + "else mkdir -p \"$(dirname " + config + ")\" && "
                + "printf '%s\\n' '# Set by incus-spawn: the guest filesystem is not labelled (issue #842).' "
                + "SELINUX=disabled SELINUXTYPE=targeted >> " + config + "; fi";
    }

    /**
     * Fails the build if the VM guest would boot SELinux enforcing, which kills the
     * incus-agent on the next boot. The build itself runs on the boot before the policy
     * takes effect, so without this the breakage only shows up later, on {@code isx shell}.
     */
    static void assertGuestSelinuxNotEnforcing(Container container) {
        if (!container.sh(selinuxNotEnforcingScript(SELINUX_CONFIG)).success()) {
            throw new IllegalStateException("The VM guest would boot SELinux enforcing: "
                    + SELINUX_CONFIG + " was set to 'enforcing' during the build (a package or "
                    + "tool setup rewrote it). The guest filesystem is not labelled and the "
                    + "policy denies the incus-agent, so the instance would be unreachable.");
        }
    }

    static String selinuxNotEnforcingScript(String config) {
        return "! grep -qiE '^[[:space:]]*SELINUX=[[:space:]]*\"?enforcing' " + config + " 2>/dev/null";
    }

    static void maskServices(Container container, ImageDef imageDef) {
        var quoted = quotedNames(imageDef.getMaskServices());
        if (quoted.isEmpty()) return;
        BuildOutput.stepStart("Masking unnecessary services");
        container.sh(
                "systemctl mask -- " + quoted + " 2>/dev/null; true");
        BuildOutput.stepDone();
    }

    /**
     * Collect all packages from the image definition and its tools,
     * subtract those already installed by ancestor images, and install
     * only the remaining packages. Accepts pre-resolved ancestor tools
     * to avoid redundant resolution.
     */
    static void installAllPackages(GuestFlushes flushes, Container container, ImageDef imageDef,
                                    List<ResolvedTool> tools,
                                    List<ResolvedTool> ancestorTools,
                                    Map<String, ImageDef> defs) {
        var allPackages = new LinkedHashSet<>(imageDef.getPackages());
        for (var tool : tools) {
            allPackages.addAll(tool.setup().packages());
        }
        if (allPackages.isEmpty()) return;

        // Collect packages already installed by ancestor images
        var ancestorPackages = new LinkedHashSet<String>();
        for (var ancestor : ImageDef.ancestors(imageDef, defs)) {
            ancestorPackages.addAll(ancestor.getPackages());
        }
        for (var tool : ancestorTools) {
            ancestorPackages.addAll(tool.setup().packages());
        }

        var totalCount = allPackages.size();
        allPackages.removeAll(ancestorPackages);

        if (allPackages.isEmpty()) {
            BuildOutput.ok(format("All %s packages already installed", TerminalText.number(totalCount)));
            return;
        }

        var alreadyInstalled = totalCount - allPackages.size();
        var toInstall = TerminalText.number(allPackages.size());
        var pkgDetail = alreadyInstalled > 0
                ? format("%s to install (%s already installed)", toInstall, TerminalText.number(alreadyInstalled))
                : format("%s to install", toInstall);
        try (var group = BuildOutput.group(TerminalText.literal("Packages"), pkgDetail)) {
            group.list(allPackages.stream().map(TerminalText::line).toList());
            var rest = new ArrayList<String>(List.of("install", "-y"));
            rest.addAll(allPackages);
            // Label carries no count: the group header states the requested packages, while
            // dnf's own N/M in the spinner detail counts the fully-resolved transaction
            // (requested packages + their dependencies, one step per action phase), so a count
            // here would look like it should match dnf's much larger N when it never will.
            BuildProgress.runTemplateDnf(flushes, container, "Installing packages and dependencies", "Failed to install packages",
                    dnfCommand(rest.toArray(String[]::new)));
        }
    }

    /**
     * Enable package repositories (e.g. COPR) from the image and its tools,
     * skipping any already enabled by ancestor images. Must be called before
     * {@link #installAllPackages}.
     */
    private record RepoKey(String type, String name) {
        RepoKey(ImageDef.PackageRepo repo) { this(repo.getType(), repo.getName()); }
    }

    static void enablePackageRepos(GuestFlushes flushes, Container container, ImageDef imageDef,
                                    List<ResolvedTool> tools,
                                    List<ResolvedTool> ancestorTools,
                                    Map<String, ImageDef> defs) {
        var allRepos = new LinkedHashSet<RepoKey>();
        for (var repo : imageDef.getPackageRepos()) {
            allRepos.add(new RepoKey(repo));
        }
        for (var tool : tools) {
            for (var repo : tool.setup().packageRepos()) {
                allRepos.add(new RepoKey(repo));
            }
        }
        if (allRepos.isEmpty()) return;

        var ancestorRepos = new LinkedHashSet<RepoKey>();
        for (var ancestor : ImageDef.ancestors(imageDef, defs)) {
            for (var repo : ancestor.getPackageRepos()) {
                ancestorRepos.add(new RepoKey(repo));
            }
        }
        for (var tool : ancestorTools) {
            for (var repo : tool.setup().packageRepos()) {
                ancestorRepos.add(new RepoKey(repo));
            }
        }

        allRepos.removeAll(ancestorRepos);
        if (allRepos.isEmpty()) return;

        if (allRepos.stream().anyMatch(key -> "copr".equals(key.type()) && key.name() != null)) {
            ensureCoprPlugin(flushes, container);
        }
        for (var key : allRepos) {
            if (key.name() == null) {
                BuildOutput.warn(key.type() == null ? TerminalText.literal("A package_repos entry is skipped: it sets neither a name nor a type.")
                        : format("A package_repos entry of type '%s' is skipped: it does not set a name.", line(key.type())),
                        TerminalText.literal(key.type() == null
                                ? "Give it the repository's name and the type copr in the template or tool that declares it."
                                : "Give it the repository's name in the template or tool that declares it."));
                continue;
            }
            // A template, project-local included, names its repositories: shown as text (#1610).
            var shownName = OutputFormat.oneLine(key.name());
            switch (Objects.requireNonNullElse(key.type(), "")) {
                case "copr" -> runWithSpinner("Enabling COPR repo " + shownName,
                        "Failed to enable COPR repo " + shownName,
                        state -> state.set(0, stepFrom(
                                container.exec("dnf", "copr", "enable", "-y", key.name()))));
                default -> BuildOutput.warn(key.type() == null
                        ? format("The package repository %s is skipped: it does not set a type.", line(shownName))
                        : format("The package repository %s is skipped: its type '%s' is not one isx knows.",
                                line(shownName), line(key.type())),
                        TerminalText.literal("Set its type to copr, the one type isx enables, in the template or tool that declares it."));
            }
        }
    }

    /** What provides {@code dnf copr} on dnf5, and on dnf4. */
    static final String DNF5_COPR_PLUGIN = "dnf5-command(copr)";
    static final String DNF4_COPR_PLUGIN = "dnf-command(copr)";

    /**
     * Prints the copr plugin the guest's own dnf needs when it is missing, nothing when it is
     * there: one quick rpm query. The provide follows the dnf that runs, since a dnf5 guest
     * can still hold dnf4's plugin from a package that pulled in {@code dnf-plugins-core}.
     */
    static final String MISSING_COPR_PLUGIN = "p='" + DNF4_COPR_PLUGIN + "'; "
            + "if command -v dnf5 >/dev/null 2>&1; then p='" + DNF5_COPR_PLUGIN + "'; fi; "
            + "rpm -q --whatprovides \"$p\" >/dev/null 2>&1 || printf '%s\\n' \"$p\"";

    /**
     * Install the copr plugin of the guest's dnf unless it has it: isx's base images ship
     * dnf5 without its plugins, so {@code dnf copr enable} fails without it (#1736).
     */
    private static void ensureCoprPlugin(GuestFlushes flushes, Container container) {
        var probe = container.sh(MISSING_COPR_PLUGIN);
        var missing = probe.stdout().forParsing().strip();
        if (probe.success() && missing.isEmpty()) return;
        if (!missing.equals(DNF5_COPR_PLUGIN) && !missing.equals(DNF4_COPR_PLUGIN)) {
            throw new IncusException("Could not tell whether dnf's copr plugin is installed: "
                    + OutputFormat.oneLine(probe.stdout() + " " + probe.stderr()).strip());
        }
        runDnf(flushes, container, "Installing the COPR plugin", "Failed to install " + missing,
                dnfCommand("install", "-y", missing));
    }

    /**
     * Run the non-package setup steps for each tool (scripts, files, env, verify).
     * Each tool gets one step in the Tools group, its line built here from {@code resolution}
     * ({@link ToolResolution#line}): it names the tool as a tool and says why a tool the template
     * does not list is there, so a setup never labels its own step (#1935).
     *
     * @return the namespaces whose identity a tool's install or reconfigure baked from
     *         {@code accountSelection} ({@link dev.incusspawn.tool.ToolSetup#setupBakesIdentityOf}),
     *         which the build then does not re-derive (#3300)
     */
    static java.util.Set<String> runToolSetup(Container container, ToolResolution resolution,
                                              Map<String, String> accountSelection) {
        var tools = resolution.effective();
        var baked = new java.util.LinkedHashSet<String>();
        if (tools.isEmpty()) return baked;
        var names = tools.stream().map(ResolvedTool::name).toList();
        try (var group = BuildOutput.group(TerminalText.literal("Tools"), line(String.join(", ", names)))) {
            for (var resolved : tools) {
                group.stepStart(resolution.line(resolved));
                if (resolved.reconfigureOnly()) {
                    resolved.setup().reconfigure(container, resolved.parameters(), accountSelection, group);
                } else {
                    resolved.setup().install(container, resolved.parameters(), accountSelection, group);
                }
                group.stepDone();
                var namespace = resolved.setup().setupBakesIdentityOf();
                if (namespace != null) baked.add(namespace);
            }
        }
        return baked;
    }

    /**
     * Verify the tools this build installed, after {@link #writeEnvFile}: a verify runs in the
     * environment the image will have, so one tool may rely on another's (Maven on the JDK's
     * {@code JAVA_HOME}) -- except a {@code verify_as_root} check, which gets root's own
     * environment (see {@link ToolVerifier}). A reconfigure-only tool was verified when its
     * ancestor installed it.
     */
    static void verifyTools(Container container, List<ResolvedTool> tools) {
        verifyTools(container, tools, false);
    }

    /**
     * {@link #verifyTools(Container, List)}, also checking reconfigure-only tools when
     * {@code includeReconfigured}: a scratch build installs the ancestor's tool itself, and
     * {@link BuildCommand#mergeTools} has replaced that entry by the reconfigured one.
     */
    static void verifyTools(Container container, List<ResolvedTool> tools, boolean includeReconfigured) {
        verifyTools(container, tools, includeReconfigured, ToolVerifier.TITLE);
    }

    /** {@link #verifyTools(Container, List, boolean)} under {@code title}, such as {@link ToolVerifier#TITLE_ALL_LAYERS}. */
    static void verifyTools(Container container, List<ResolvedTool> tools, boolean includeReconfigured, TerminalText title) {
        var checks = tools.stream()
                .filter(t -> includeReconfigured || !t.reconfigureOnly())
                .map(t -> new ToolVerifier.Check(t.name(), t.setup().verifyCommand(t.parameters()),
                        t.setup().verifyAsRoot()))
                .filter(check -> check.command() != null)
                .toList();
        ToolVerifier.verifyAll(container, checks, title);
    }

    /** Refreshes what isx owns of each tool this layer inherits without setting it up again. */
    static void refreshInheritedTools(Container container, ToolResolution toolResolution,
                                      Map<String, String> accountSelection) {
        var effectiveNames = toolResolution.effective().stream()
                .map(ResolvedTool::name).collect(java.util.stream.Collectors.toSet());
        for (var tool : toolResolution.ancestors()) {
            if (!effectiveNames.contains(tool.name())) {
                tool.setup().refreshInherited(container, accountSelection);
            }
        }
    }

    static void writeEnvFile(Container container, ImageDef imageDef, Map<String, ImageDef> defs,
                               List<ResolvedTool> allTools, String canonicalName) {
        var resolver = new EnvResolver();

        resolver.add(EnvEntry.set("ISX_CONTAINER", "${HOSTNAME}").expandingAtLogin(), "built-in");
        resolver.add(EnvEntry.set("ISX_TEMPLATE", canonicalName), "built-in");
        // The agents' footers show it, so a snapshot names its commit as isx --version does, not 0.0.0-SNAPSHOT.
        resolver.add(EnvEntry.set("ISX_VERSION", BuildInfo.instance().displayVersion()), "built-in");
        for (var layer : ImageDef.chain(imageDef, defs)) {
            resolver.addAll(layer.getEnv(), "template " + layer.getName());
        }

        // The account the template selected decides which auth mode gets baked, so it has to
        // reach envEntries -- resolving the default here would ignore the template's choice.
        var accountSelection = ImageDef.resolveAccounts(imageDef, defs);
        for (var resolved : allTools) {
            var entries = resolved.setup().envEntries(resolved.parameters(), accountSelection);
            resolver.addAll(entries, "tool " + resolved.name());
        }

        // Added last, as setIfUnset: the first setIfUnset for a name wins, so a template's or
        // tool's own value for the same variable keeps precedence over isx's default.
        TRUST_ENV.forEach((name, value) -> resolver.add(EnvEntry.setIfUnset(name, value), "built-in trust"));

        // Before anything a login shell runs reads TRUST_ENV (verify commands, primes), and in
        // the same exec: a missing store stops the script before isx-env.sh is written.
        var path = EnvResolver.GUEST_PATH;
        var written = container.sh(SYSTEM_STORE_CHECK + Container.writeFileScript(path, resolver.resolve()));
        if (written.exitCode() == MISSING_STORE_EXIT) {
            throw new IncusException("The base image has no system CA store at "
                    + written.stdout() + " (what ca-certificates' update-ca-trust extracts)");
        }
        written.assertSuccess("Failed to write file in container: " + path);
    }

    /**
     * Write the instructions that tell an agent what this box already provides. Runs once
     * per build, after the chain loop, so it sees the fully resolved image rather than one
     * layer at a time.
     *
     * <p>Stored once, and placed where each installed agent reads it
     * ({@link dev.incusspawn.tool.ToolSetup#environmentContextPath}, {@link AgentInstructions}):
     * Claude Code's managed policy {@code /etc/claude-code/CLAUDE.md} and Pi's {@code /AGENTS.md}
     * as hardlinks, Gemini CLI's isx extension {@code ~/.gemini/extensions/isx/GEMINI.md} as
     * agentuser's copy, and Codex's {@code /etc/codex/requirements.toml} rendered as TOML.
     *
     * @param mcpServers what {@link McpServerRegistration#register} returned
     */
    static void writeAgentContext(Container container, ImageDef imageDef, Map<String, ImageDef> defs,
                           List<ResolvedTool> allTools, List<String> mcpServers, String canonicalName) {
        var chain = ImageDef.chain(imageDef, defs);

        // generate() drops blanks and repeats, so collect freely here.
        var notes = new ArrayList<String>();
        for (var layer : chain) {
            notes.add(layer.getAgentNote());
        }
        // Ancestor repos are in the final image too: buildFromScratch clones them
        // per-layer in the chain loop, buildFromParent inherits them with the copy.
        var repos = new ArrayList<AgentContextGenerator.Repo>();
        for (var repo : chainRepos(imageDef, defs)) {
            var forks = RepoRemotes.loginRemotes(List.of(repo), path -> path).stream()
                    .map(RepoRemotes.LoginRemote::name).toList();
            var remote = repo.remoteName().equals(RepoRemotes.DEFAULT_REMOTE) ? null : repo.remoteName();
            repos.add(new AgentContextGenerator.Repo(repo.getPath(), repo.getUrl(), remote, forks));
        }

        var toolNames = new ArrayList<String>(allTools.size());
        for (var resolved : allTools) {
            if (!resolved.setup().onlyMcpServers()) toolNames.add(resolved.name());
            notes.add(resolved.setup().agentNote());
        }

        var content = AgentContextGenerator.generate(canonicalName, toolNames, mcpServers, repos, notes);
        AgentInstructions.install(container, content, AgentInstructions.locations(allTools, content));
    }

    /**
     * Record the chain's remotes that name {@code {github.login}} in the guest and fill them in
     * from the build's GitHub account (#343), after every layer's clones. Each build writes the
     * whole chain's record, so it holds only what the definitions declare. Without the gh tool or
     * a GitHub account there is no login, and the remote's URL keeps the placeholder until one is set.
     */
    static void setLoginRemotes(Container container, ImageDef imageDef, Map<String, ImageDef> defs,
                                List<ResolvedTool> allTools) {
        var remotes = RepoRemotes.loginRemotes(chainRepos(imageDef, defs), GuestProvisioning::expandHome);
        container.sh(RepoRemotes.recordScript("", remotes)).assertSuccess("Failed to record the repos' remotes");
        if (remotes.isEmpty()) return;
        String login = null;
        var gh = allTools.stream().map(ResolvedTool::setup).filter(GhSetup.class::isInstance)
                .map(GhSetup.class::cast).findFirst().orElse(null);
        String lookupFailure = null;
        if (gh != null) {
            var config = dev.incusspawn.config.SpawnConfig.load();
            try {
                login = gh.githubLogin(container, config,
                        ImageDef.resolveAccounts(imageDef, defs).get(GhSetup.NAMESPACE));
            } catch (IncusException e) {
                // The remote is optional and the build is not: a lookup that fails never fails it (#2396)
                lookupFailure = OutputFormat.oneLine(e.getMessage());
            }
        }
        try {
            RepoRemotes.fill(container, login);
        } catch (IncusException e) {
            // A recorded clone that is no longer a Git work tree, say: the remote is optional, so is this
            BuildOutput.warn(TerminalText.literal("Could not set the remotes whose URL names the GitHub account's login"),
                    line(e.getMessage()));
            return;
        }
        if (login != null) return;
        var names = remotes.stream().map(r -> "'" + r.name() + "' in " + r.path()).distinct().toList();
        TerminalText[] advice;
        if (gh == null) advice = new TerminalText[] {TerminalText.literal("The gh tool gives a template a GitHub account: add it to the template.")};
        else if (lookupFailure != null) advice = new TerminalText[] {format("%s.", lines(lookupFailure)),
                TerminalText.literal("Rebuilding the template fills it in once GitHub answers.")};
        else advice = new TerminalText[] {TerminalText.literal("A GitHub account with a token gives the login: 'isx account add github' sets one up."),
                TerminalText.literal("Each branch then gets the login the next time isx branches it, opens a shell in it or runs a command in it.")};
        BuildOutput.warn(format(gh == null
                        ? "This template has no gh tool to read a GitHub login with, so the URL still holds "
                                + RepoRemotes.LOGIN + " and names no repository: remote %s"
                        : "This build could not read the GitHub account's login, so the URL still holds "
                                + RepoRemotes.LOGIN + " and names no repository: remote %s",
                line(String.join(", ", names))), advice);
    }

    static final String AGENTUSER_HOME = "/home/agentuser";

    /** Where {@link #trustHelperScript} puts the helper. */
    static final String TRUST_HELPER_PATH = "/usr/local/bin/isx-trust";

    /**
     * The helper's exit status when it found a runtime it could not bind, after a last line naming
     * it (#3097); a run that found nothing to bind exits 0. The helper's {@code UNBOUND} holds the
     * same value, and {@code TrustBindingsTest} is what keeps the two alike.
     */
    static final int TRUST_LEFT_UNBOUND = 3;

    /** How the helper starts the line for each runtime it left unbound, followed by why. */
    static final String TRUST_UNBOUND_LINE = "isx-trust: unbound: ";

    /**
     * Why the helper left each runtime unbound, one entry per runtime, from a run that exited
     * {@link #TRUST_LEFT_UNBOUND}; its last line when it named none.
     */
    static List<String> leftUnbound(IncusClient.ExecResult run) {
        var output = BuildProgress.combinedOutput(run);
        // Scrubbed as printed and as shown, as lastNonEmptyLine's is: these lines are the guest's
        var shown = SecretRedactor.scrubGuest(output).text();
        var whys = shown.lines().map(String::strip).filter(l -> l.startsWith(TRUST_UNBOUND_LINE))
                .map(l -> l.substring(TRUST_UNBOUND_LINE.length()).strip()).distinct().toList();
        return whys.isEmpty() ? List.of(BuildProgress.lastNonEmptyLine(output).text()) : whys;
    }

    /**
     * Warns that the helper left {@code runtimes} unbound {@code where}, each with why, and how to
     * bind them in the template: {@code isx-trust} in a branch binds that branch alone.
     */
    static void warnLeftUnbound(String where, List<String> runtimes, String rebind) {
        var unbound = runtimes.size() == 1 ? TerminalText.literal("a runtime")
                : format("%s runtimes", TerminalText.number(runtimes.size()));
        BuildOutput.warn(format("isx-trust left %s unbound %s: %s", unbound, line(where), line(String.join("; ", runtimes))),
                format("A runtime left unbound does not trust the isx CA, so its HTTPS calls through the proxy fail."
                        + " Fix the cause, then %s; isx-trust in a branch binds that branch alone.", line(rebind)));
    }

    /**
     * The system store as {@code update-ca-trust} extracts it, which every Fedora ships. Not
     * the {@code /etc/pki/tls/certs/ca-bundle.crt} compat link: ca-certificates dropped it, and a
     * variable naming a missing file fails every TLS call it touches (#713).
     */
    static final String SYSTEM_PEM_BUNDLE = "/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem";
    static final String SYSTEM_CERT_DIR = "/etc/pki/ca-trust/extracted/pem/directory-hash";
    /** The Java form of the same store, what {@code isx-trust} links a JDK's cacerts to. */
    static final String SYSTEM_JAVA_STORE = "/etc/pki/ca-trust/extracted/java/cacerts";

    /**
     * Runtimes that read a variable for their root bundle, pointed at the system store that
     * {@code update-ca-trust} keeps the isx CA in. Read at process start, so they cover a
     * runtime installed at any time in any directory. None of them prints a "Picked up" line
     * (what {@code JAVA_TOOL_OPTIONS} did, #464).
     */
    static final Map<String, String> TRUST_ENV = trustEnv();

    private static Map<String, String> trustEnv() {
        var env = new LinkedHashMap<String, String>();
        env.put("SSL_CERT_FILE", SYSTEM_PEM_BUNDLE);
        env.put("SSL_CERT_DIR", SYSTEM_CERT_DIR);
        env.put("REQUESTS_CA_BUNDLE", SYSTEM_PEM_BUNDLE);
        env.put("CURL_CA_BUNDLE", SYSTEM_PEM_BUNDLE);
        env.put("PIP_CERT", SYSTEM_PEM_BUNDLE);
        env.put("NODE_EXTRA_CA_CERTS", SYSTEM_PEM_BUNDLE);
        env.put("CARGO_HTTP_CAINFO", SYSTEM_PEM_BUNDLE);
        env.put("AWS_CA_BUNDLE", SYSTEM_PEM_BUNDLE);
        env.put("NIX_SSL_CERT_FILE", SYSTEM_PEM_BUNDLE);
        env.put("DENO_TLS_CA_STORE", "system");
        env.put("UV_NATIVE_TLS", "1");
        return Collections.unmodifiableMap(env);
    }

    /** How {@link #SYSTEM_STORE_CHECK} exits when a store is missing, the store's path on its stdout. */
    static final int MISSING_STORE_EXIT = 66;

    /**
     * Stops the script that follows it, printing the first store the base image lacks: the
     * bundle {@link #TRUST_ENV} points at, which would make every TLS call that reads those
     * variables fail, or the Java store {@code isx-trust} links JDKs to, which would leave every
     * JDK it finds on its vendor roots (#713). {@code update-ca-trust} writes both on every
     * Fedora. A missing {@link #SYSTEM_CERT_DIR} is only skipped by OpenSSL, so it is not checked.
     */
    static final String SYSTEM_STORE_CHECK = "for s in " + Container.shellQuote(SYSTEM_PEM_BUNDLE) + " "
            + Container.shellQuote(SYSTEM_JAVA_STORE) + "; do test -s \"$s\" || { printf '%s\\n' \"$s\"; exit "
            + MISSING_STORE_EXIT + "; }; done; ";

    private static final String TRUST_ENVIRONMENT_D_CONTENT = buildTrustEnvironmentD();
    private static final String TRUST_SYSTEM_CONF_D_CONTENT = "[Manager]\nDefaultEnvironment="
            + TRUST_ENV.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue())
                    .collect(java.util.stream.Collectors.joining(" "))
            + "\n";
    // Read in the image builder: a module that defers this class must include its resources (NativeImageInitializationTest).
    static final String TRUST_HELPER_SCRIPT = loadTrustHelperScript();

    private static String buildTrustEnvironmentD() {
        var sb = new StringBuilder();
        TRUST_ENV.forEach((name, value) -> sb.append(name).append('=').append(value).append('\n'));
        return sb.toString();
    }

    private static String loadTrustHelperScript() {
        try (var is = GuestProvisioning.class.getClassLoader().getResourceAsStream("isx-trust")) {
            if (is == null) throw new IllegalStateException("isx-trust resource missing");
            return new String(is.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /**
     * Writes {@link #TRUST_ENV} for systemd: as plain assignments in {@code environment.d}'s
     * {@code 00-isx-trust.conf} for user sessions, and as the system manager's
     * {@code DefaultEnvironment=} in {@code system.conf.d}'s {@code 00-isx-trust.conf} for system
     * services, which read neither a login shell's files nor {@code environment.d} (#2748).
     * Both directories are applied in filename order and the last assignment of a name wins, so
     * the first-sorting name lets any other file (a user's {@code ~/.config/environment.d/10-*.conf},
     * an admin's {@code system.conf.d/10-*.conf}) override these defaults, and a unit's own
     * {@code Environment=} overrides the manager's. ({@code NAME=${NAME:-value}} would say the
     * same but broke rootless podman's registry pulls in the integration run.) Login shells get
     * the same names from {@code isx-env.sh} (see {@link #writeEnvFile}). The system manager reads
     * its drop-in when it starts, so a branch's services have the variables from its first boot.
     */
    static String trustEnvironmentDScript() {
        return Container.writeFileScript(TRUST_ENVIRONMENT_D, TRUST_ENVIRONMENT_D_CONTENT) + "\n"
                + Container.writeFileScript(TRUST_SYSTEM_CONF_D, TRUST_SYSTEM_CONF_D_CONTENT);
    }

    static final String TRUST_ENVIRONMENT_D = "/etc/environment.d/00-isx-trust.conf";
    static final String TRUST_SYSTEM_CONF_D = "/etc/systemd/system.conf.d/00-isx-trust.conf";

    /** Installs {@code isx-trust}, the one helper that applies the file bindings. */
    private static String trustHelperScript() {
        return Container.writeFileScript(TRUST_HELPER_PATH, TRUST_HELPER_SCRIPT) + "\n"
                + "chmod 755 " + Container.shellQuote(TRUST_HELPER_PATH);
    }

    /**
     * Where runtimes with their own root store land, by owner: by hand ({@code /opt},
     * {@code ~/opt}), or through SDKMAN, Gradle toolchains, jbang, mise, asdf and IntelliJ.
     * The build binds what is already there, and an {@code isx-trust-<group>.path} unit watches
     * each directory and binds what lands in it later (#515). A watch is not recursive and costs
     * one inotify instance, so this lists landing directories, not trees.
     */
    static final List<String> TRUST_SYSTEM_DIRS = List.of("/usr/lib/jvm", "/opt", "/usr/local");
    static final List<String> TRUST_HOME_DIRS = List.of(
            AGENTUSER_HOME + "/opt",
            AGENTUSER_HOME + "/.jdks",
            AGENTUSER_HOME + "/.sdkman/candidates/java",
            AGENTUSER_HOME + "/.gradle/jdks",
            AGENTUSER_HOME + "/.jbang/cache/jdks",
            AGENTUSER_HOME + "/.local/share/mise/installs/java",
            AGENTUSER_HOME + "/.asdf/installs/java");

    static final String TRUST_UNIT_DIR = "/etc/systemd/system";

    /**
     * One build's binding of runtimes to the system trust store. It writes the helper once, however
     * many times it binds, and each bind is one exec: the files it writes and the helper's two runs.
     */
    static final class TrustBinding {
        private final Container container;
        private boolean helperInstalled;
        /** The unbound runtimes this build named: one stays unbound at every later bind. */
        private final java.util.Set<String> warned = new java.util.HashSet<>();

        TrustBinding(Container container) {
            this.container = container;
        }

        /**
         * Installs the helper and binds what is on disk now, nothing else, when {@code layer} has
         * prime commands; a layer without any is not bound here. A build runs it before the layer's
         * primes, so a vendor JDK the layer's tools just installed already trusts the isx CA when a
         * prime uses it; {@link #bindTrustStores} follows the primes, for what they download.
         */
        void bindInstalledRuntimes(ImageDef layer) {
            if (layer.getRepos().stream().noneMatch(ImageDef.RepoEntry::hasPrime)) return;
            bind(helperInstalled ? "Failed to run " + TRUST_HELPER_PATH : "Failed to install " + TRUST_HELPER_PATH);
        }

        /**
         * Installs the helper, the environment drop-in and the path units, then applies the file
         * bindings to what the image carries: a JDK under {@code /usr/lib/jvm} or {@code /opt}
         * (GraalVM, labsjdk, ...) trusts the isx CA without {@code JAVA_TOOL_OPTIONS}. The home
         * directories are bound as {@code agentuser}, who owns them.
         */
        void bindTrustStores() {
            bind("Failed to install the isx-trust helper, its environment and its path units",
                    trustEnvironmentDScript(), trustPathUnitsScript());
        }

        /**
         * Writes the helper unless this build did, then {@code files}, then runs the helper. The
         * writes print nothing unless one fails, which ends the exec and fails the build, so the
         * helper's frames hold only its runs. A run that fails warns and the build goes on, as
         * {@code isx update-all} does after its primes: a JDK in the directories it walks may then
         * not trust the isx CA.
         */
        private void bind(String failure, String... files) {
            var script = new ArrayList<String>();
            script.add("set -e");
            if (!helperInstalled) script.add(trustHelperScript());
            script.addAll(List.of(files));
            script.add("set +e");
            script.add(RUN_TRUST_HELPER);
            var exec = container.sh(String.join("\n", script)).assertSuccess(failure);
            helperInstalled = true;
            // Only a run whose frame says it failed: the exec succeeded, so the script ran through
            warnIfFailed(framed(exec.stdout()), "as root on " + String.join(", ", TRUST_SYSTEM_DIRS));
            warnIfFailed(framed(exec.stderr()), "as agentuser on " + String.join(", ", TRUST_HOME_DIRS));
        }

        private void warnIfFailed(IncusClient.ExecResult run, String where) {
            if (run == null || run.success()) return;
            if (run.exitCode() == TRUST_LEFT_UNBOUND) {
                var named = leftUnbound(run).stream().filter(why -> warned.add(where + why)).toList();
                if (!named.isEmpty()) warnLeftUnbound(where, named, "build the template again");
                return;
            }
            BuildOutput.warn(format("isx-trust failed %s (exit status %s): %s", line(where), TerminalText.number(run.exitCode()),
                            TerminalText.guest(BuildProgress.lastNonEmptyLine(BuildProgress.combinedOutput(run)))),
                    TerminalText.literal("A JDK there may not trust the isx CA; run sudo isx-trust in a branch."));
        }
    }

    /**
     * How a runtime on its own root bundle fails to trust the isx CA: JSSE's alert and
     * validator, and Python's ssl. The agent context names the same symptoms.
     */
    static final List<String> UNTRUSTED_CERTIFICATE = List.of(
            "certificate_unknown", "PKIX path building failed", "CERTIFICATE_VERIFY_FAILED");

    /**
     * Whether {@code result} shows a TLS call that failed for want of a trusted root: read from what was
     * printed, since what is shown of an output that was cut may leave the reason out (#3594).
     */
    static boolean untrustedCertificate(IncusClient.ExecResult result) {
        return UNTRUSTED_CERTIFICATE.stream().anyMatch(why -> result.stdout().contains(why) || result.stderr().contains(why));
    }

    /**
     * Runs the installed helper on the landing directories, root's and then agentuser's, in one
     * exec, and returns both results. A prime that failed on {@link #untrustedCertificate} runs it
     * before its second try, for a runtime it downloaded and used at once (#1746).
     */
    static List<IncusClient.ExecResult> runTrustHelper(Container container) {
        return trustHelperResults(container.sh(RUN_TRUST_HELPER));
    }

    /**
     * The helper's two runs, each result framed as its output, a line feed and its exit status, so
     * a stray line before the output stays part of it: root's on stdout, agentuser's on stderr.
     * agentuser's runs in a {@code su -} login shell with isx's PATH in front, as
     * {@link Container#shAsUser} gives it.
     */
    static final String RUN_TRUST_HELPER = String.join("\n",
            "out=$(" + TRUST_HELPER_PATH + " " + String.join(" ", TRUST_SYSTEM_DIRS)
                    + " 2>&1); rc=$?",
            "printf '%s\\n%s' \"$out\" \"$rc\"",
            "out=$(" + IncusClient.loginCommandLine("agentuser",
                    TRUST_HELPER_PATH + " " + String.join(" ", TRUST_HOME_DIRS.stream().map(Container::shellQuote).toList()))
                    + " 2>&1); rc=$?",
            "printf '%s\\n%s' \"$out\" \"$rc\" >&2");

    /**
     * Root's result and agentuser's from one exec of {@link #RUN_TRUST_HELPER}; the exec's own
     * result alone, as a failure, when it did not run the script to its end.
     */
    static List<IncusClient.ExecResult> trustHelperResults(IncusClient.ExecResult exec) {
        var root = framed(exec.stdout());
        var home = framed(exec.stderr());
        if (!exec.success() || root == null || home == null) {
            return List.of(new IncusClient.ExecResult(exec.success() ? 1 : exec.exitCode(), exec.stdout(), exec.stderr(), exec.noExit()));
        }
        return List.of(root, home);
    }

    private static IncusClient.ExecResult framed(Printed printed) {
        var output = printed.forParsing();
        var end = output.lastIndexOf('\n');
        if (end < 0) return null;
        try {
            return new IncusClient.ExecResult(Integer.parseInt(output.substring(end + 1)), printed.withoutLastLine(), Printed.of(""), null);
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static final String TRUST_SYSTEM_PATH_UNIT = trustPathUnit(TRUST_SYSTEM_DIRS);
    private static final String TRUST_SYSTEM_SERVICE_UNIT = trustServiceUnit(null, TRUST_SYSTEM_DIRS);
    private static final String TRUST_HOME_PATH_UNIT = trustPathUnit(TRUST_HOME_DIRS);
    private static final String TRUST_HOME_SERVICE_UNIT = trustServiceUnit("agentuser", TRUST_HOME_DIRS);

    /**
     * Two path units, one per owner, run {@code isx-trust --settle} on their directories when an
     * entry appears in one of them: root for the system directories, {@code agentuser} for the
     * home ones. No resident process: systemd holds the watches.
     */
    private static String trustPathUnitsScript() {
        return String.join("\n",
                Container.writeFileScript(TRUST_UNIT_DIR + "/isx-trust-system.path", TRUST_SYSTEM_PATH_UNIT),
                Container.writeFileScript(TRUST_UNIT_DIR + "/isx-trust-system.service", TRUST_SYSTEM_SERVICE_UNIT),
                Container.writeFileScript(TRUST_UNIT_DIR + "/isx-trust-home.path", TRUST_HOME_PATH_UNIT),
                Container.writeFileScript(TRUST_UNIT_DIR + "/isx-trust-home.service", TRUST_HOME_SERVICE_UNIT),
                // --quiet: its "Created symlink" lines go to stderr, agentuser's frame
                "systemctl enable --quiet isx-trust-system.path isx-trust-home.path");
    }

    private static String trustPathUnit(List<String> dirs) {
        var watches = new StringBuilder();
        dirs.forEach(dir -> watches.append("PathChanged=").append(dir).append('\n'));
        return """
                [Unit]
                Description=Watch where runtimes land, to bind them to the system trust store (isx-trust)

                [Path]
                %s
                [Install]
                WantedBy=paths.target
                """.formatted(watches);
    }

    private static String trustServiceUnit(String user, List<String> dirs) {
        return """
                [Unit]
                Description=Bind runtimes that just landed to the system trust store (isx-trust)

                [Service]
                Type=oneshot
                %sExecStart=%s --settle %s
                """.formatted(user == null ? "" : "User=" + user + "\n", TRUST_HELPER_PATH, String.join(" ", dirs));
    }

    /**
     * Mount a shared DNF cache volume into the container. This shares
     * metadata and downloaded packages across builds, avoiding redundant
     * downloads when building a parent→child image chain.
     */
    static final String DNF_CACHE_VOLUME = DnfCacheDevice.NAME;

    static final String DNF_CACHE_PATH = "/var/cache/libdnf5";

    void cleanCaches(String container) {
        BuildOutput.stepStart("Cleaning up caches");
        // If the shared cache volume is somehow still mounted, dnf clean / rm -rf would
        // wipe it for every later build, not just this image: clean only /tmp then.
        GuestExec.in(incus, container).unbounded(GuestExec.BUILD_STEP).root("sh", "-c",
                GuestUpdate.CLEAN_CACHES_SCRIPT + "; true").captureEnds();
        BuildOutput.stepDone();
    }

    /**
     * Attach the DNF cache volume to a stopped build instance or update copy. Returns why it could
     * not be attached, or null: a build is inside a progress line and reports it after the step.
     * A reason does not mean the device is absent, since Incus may have applied a request whose
     * answer was lost: a caller always removes it ({@link #unmountDnfCache}).
     *
     * <p>With {@code untrusted} code to run in it, the instance is marked instead and gets no
     * device (#3744), losing one it was copied with, as from a failed build. A mark that cannot be
     * written fails the build or update: without it, a later update would mount the cache beside
     * what that code left.
     */
    String attachDnfCache(String container, boolean untrusted) {
        if (untrusted) {
            incus.updateFresh(container, new InstanceUpdate()
                    .config(Metadata.DNF_CACHE_WITHHELD, "true").removeDevice(DnfCacheDevice.NAME));
            return null;
        }
        try {
            var pool = incus.findCowPool();
            if (pool == null) return null;
            incus.ensureStorageVolume(pool, DNF_CACHE_VOLUME, DnfCacheDevice.VOLUME_CONFIG);
            incus.deviceAdd(container, DnfCacheDevice.NAME, "disk",
                    HostShare.withTrusted(untrusted, "it could change what every later build reads (#3744)"),
                    "pool=" + pool,
                    "source=" + DNF_CACHE_VOLUME,
                    "path=" + DNF_CACHE_PATH);
            return null;
        } catch (Exception e) {
            return e.getMessage();
        }
    }

    static void warnDnfCacheUnavailable(String reason) {
        // Incus's reason runs long, so it is its own detail, wrapped to the build's frame (#2588)
        DnfCacheDevice.warnUnavailable(BuildOutput.bound(), reason);
    }

    void unmountDnfCache(String container, MachineType machineType) {
        // Before the device goes, so cleanCaches can't run against a mount incus-agent has yet to remove
        if (machineType == MachineType.VM) {
            GuestExec.in(incus, container).unbounded(GuestExec.BUILD_STEP).root("sh", "-c",
                    Container.unmountIfMounted(DNF_CACHE_PATH)).captureEnds();
        }
        // Safe even if mountDnfCache was skipped: deviceRemove is a read-modify-write
        // that filters the device map — a missing device is a no-op, not an error.
        incus.deviceRemove(container, DnfCacheDevice.NAME);
    }

    private static final String CODEX_CONFIG_PATH = CodexSetup.CONFIG_PATH;

    /**
     * Repos declared across the template chain, one per destination ({@link ImageDef#chainRepos}).
     * Tool setup in a child layer can rewrite Claude's or Codex's config, or install an agent after
     * a parent cloned its repos, so trust is restored for all of them after it, Antigravity CLI's
     * included, not just for the current layer's.
     */
    static List<ImageDef.RepoEntry> chainRepos(ImageDef imageDef, Map<String, ImageDef> defs) {
        return ImageDef.chainRepos(imageDef, defs).stream().map(ImageDef.ChainRepo::repo).toList();
    }

    static void updateCodexTrust(Container container, ImageDef imageDef, Map<String, ImageDef> defs) {
        trustInCodex(container, chainRepos(imageDef, defs));
    }

    /** {@link #updateCodexTrust} for {@code repos} as given. */
    static void trustInCodex(Container container, List<ImageDef.RepoEntry> repos) {
        if (repos.isEmpty()) return;

        var catResult = container.readIfPresent(CODEX_CONFIG_PATH);
        if (!catResult.success()) return;

        var existing = catResult.stdout().forParsing();
        var sb = new StringBuilder();

        for (var repo : repos) {
            var expandedPath = expandHome(repo.getPath());
            var section = "[projects." + CodexSetup.tomlString(expandedPath) + "]";
            if (!existing.contains(section)) {
                sb.append("\n").append(section).append("\n");
                sb.append("trust_level = \"trusted\"\n");
            }
        }

        if (sb.isEmpty()) return;

        container.writeFile(CODEX_CONFIG_PATH, existing + sb);
        container.chown(CODEX_CONFIG_PATH, "agentuser:agentuser");
    }

    /**
     * Trust the chain's clones in Antigravity CLI's settings, which it otherwise asks about the
     * first time it starts in each one (#2465). Only where agy is configured; a file that is not
     * a JSON object is left alone with a warning, as Claude's is.
     */
    static void updateAntigravityTrust(Container container, ImageDef imageDef, Map<String, ImageDef> defs) {
        trustInAntigravity(container, chainRepos(imageDef, defs));
    }

    /** {@link #updateAntigravityTrust} for {@code repos} as given. */
    static void trustInAntigravity(Container container, List<ImageDef.RepoEntry> repos) {
        if (repos.isEmpty()) return;

        var path = AntigravitySetup.SETTINGS_PATH;
        var read = container.sh("[ ! -f " + path + " ] || cat " + path);
        if (!read.success()) {
            BuildOutput.warn(format("Antigravity CLI may ask whether to trust the template's repositories:"
                    + " could not read %s", line(path)));
            return;
        }
        if (read.stdout().isBlank()) return;
        try {
            var folders = repos.stream().map(repo -> expandHome(repo.getPath())).toList();
            var updated = AntigravitySetup.withTrustedWorkspaces(read.stdout().forParsing(), folders);
            if (updated == null) return;
            container.writeFile(path, updated);
            container.chown(path, "agentuser:agentuser");
        } catch (Exception e) {
            BuildOutput.warn(format("Antigravity CLI may ask whether to trust the template's repositories:"
                    + " could not update %s", line(path)), lines(BaseCommand.failure(e)));
        }
    }

    /**
     * Marks Claude Code's notice of its lower autocompact default as shown to the device the
     * build's runs of {@code claude} made (#3052, {@link ClaudeSetup#withAutocompactNoticeShown}).
     * Runs after the build's last {@code claude}, {@link McpServerRegistration#register}'s; a
     * template whose build never ran it has no device yet, and Claude Code's own first run marks it.
     */
    static void markClaudeAutocompactNoticeShown(Container container) {
        var read = container.sh("[ ! -f " + CLAUDE_JSON_PATH + " ] || cat " + CLAUDE_JSON_PATH);
        if (!read.success()) {
            BuildOutput.warn("Claude Code may ask at launch whether to keep its new autocompact default:"
                    + " could not read " + CLAUDE_JSON_PATH);
            return;
        }
        if (read.stdout().isBlank()) return;
        try {
            var updated = ClaudeSetup.withAutocompactNoticeShown(read.stdout().forParsing());
            if (updated == null) return;
            container.writeFile(CLAUDE_JSON_PATH, updated);
            container.chown(CLAUDE_JSON_PATH, "agentuser:agentuser");
        } catch (Exception e) {
            BuildOutput.warn(TerminalText.literal("Claude Code may ask at launch whether to keep its new autocompact default:"
                    + " could not update " + CLAUDE_JSON_PATH), lines(BaseCommand.failure(e)));
        }
    }

    /**
     * Update .claude.json to pre-trust cloned repo directories and register GitHub repo paths.
     */
    static void updateClaudeJsonTrust(Container container, ImageDef imageDef, Map<String, ImageDef> defs) {
        trustInClaude(container, chainRepos(imageDef, defs));
    }

    /** {@link #updateClaudeJsonTrust} for {@code repos} as given. */
    static void trustInClaude(Container container, List<ImageDef.RepoEntry> repos) {
        if (repos.isEmpty()) return;

        var catResult = container.readIfPresent(CLAUDE_JSON_PATH);
        if (catResult.exitCode() == Container.ABSENT) return;
        if (!catResult.success()) {
            BuildOutput.warn("Claude Code may ask whether to trust the template's repositories:"
                    + " could not read " + CLAUDE_JSON_PATH);
            return;
        }

        try {
            // Like the old casts: a file that is not the shape Claude Code writes is left alone,
            // never rewritten from the part that could be read.
            if (!(ClaudeSetup.parseClaudeJson(catResult.stdout().forParsing()) instanceof JqObject root)) {
                throw new IllegalStateException("not a JSON object");
            }
            var projects = objectOrEmpty(root, "projects");
            var githubRepoPaths = objectOrEmpty(root, "githubRepoPaths");

            var projectsBuilder = JqObject.builder(8);
            projects.forEach(projectsBuilder::put);
            var pathsBuilder = JqObject.builder(8);
            githubRepoPaths.forEach(pathsBuilder::put);

            // Inherited repos are usually trusted already: skip the write when nothing changes.
            boolean changed = false;
            for (var repo : repos) {
                var expandedPath = expandHome(repo.getPath());

                if (!projectsBuilder.build().keys().contains(expandedPath)) {
                    projectsBuilder.put(expandedPath, JqObject.builder(2)
                            .put("allowedTools", JqArray.arrayBuilder().build())
                            .put("hasTrustDialogAccepted", true)
                            .build());
                    changed = true;
                }

                var ownerRepo = parseGitHubOwnerRepo(repo.getUrl());
                if (ownerRepo != null) {
                    var existing = pathsBuilder.build().getField(ownerRepo);
                    var entries = JqArray.arrayBuilder();
                    if (existing.isArray()) {
                        existing.asList().forEach(entries::add);
                    } else if (!existing.isNull()) {
                        // Like the old cast: a non-array here is corrupt; warn instead of writing.
                        throw new IllegalStateException(ownerRepo + " is not an array in " + CLAUDE_JSON_PATH);
                    }
                    boolean found = false;
                    for (var node : entries.build().asList()) {
                        if (expandedPath.equals(node.asDisplayText(""))) {
                            found = true;
                            break;
                        }
                    }
                    if (!found) {
                        entries.add(expandedPath);
                        pathsBuilder.put(ownerRepo, entries.build());
                        changed = true;
                    }
                }
            }
            if (!changed) return;

            var updated = JqObject.builder(4);
            root.forEach((key, value) -> {
                if (!key.equals("projects") && !key.equals("githubRepoPaths")) updated.put(key, value);
            });
            updated.put("projects", projectsBuilder.build());
            updated.put("githubRepoPaths", pathsBuilder.build());
            // Pretty style differs from Jackson's; Claude Code parses the file, so only the shape matters.
            var updatedJson = JqValues.toPrettyJsonString(updated.build());
            container.writeFile(CLAUDE_JSON_PATH, updatedJson);
            container.chown(CLAUDE_JSON_PATH, "agentuser:agentuser");
        } catch (Exception e) {
            BuildOutput.warn(TerminalText.literal("Claude Code may ask whether to trust the template's repositories:"
                    + " could not update " + CLAUDE_JSON_PATH), lines(BaseCommand.failure(e)));
        }
    }

    /** The object under {@code key}, empty when absent; anything else there is corrupt. */
    private static JqObject objectOrEmpty(JqObject root, String key) {
        if (!root.keys().contains(key)) return JqObject.builder(0).build();
        var value = root.getField(key);
        if (value instanceof JqObject object) return object;
        throw new IllegalStateException("'" + key + "' is not an object in " + CLAUDE_JSON_PATH);
    }

    public static String expandHome(String path) {
        if (path.startsWith("~/")) {
            return AGENTUSER_HOME + path.substring(1);
        }
        if (path.equals("~")) {
            return AGENTUSER_HOME;
        }
        return path;
    }

    static String parseGitHubOwnerRepo(String url) {
        if (url == null) return null;
        var prefix = "https://github.com/";
        if (!url.startsWith(prefix)) return null;
        var rest = url.substring(prefix.length());
        if (rest.endsWith(".git")) {
            rest = rest.substring(0, rest.length() - 4);
        }
        if (rest.endsWith("/")) {
            rest = rest.substring(0, rest.length() - 1);
        }
        var parts = rest.split("/");
        if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()) {
            return null;
        }
        return parts[0] + "/" + parts[1];
    }
}
