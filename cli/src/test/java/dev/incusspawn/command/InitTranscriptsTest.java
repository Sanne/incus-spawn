package dev.incusspawn.command;

import dev.incusspawn.config.GitIdentity;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.ForcedAnsi;
import dev.incusspawn.util.TerminalOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import dev.incusspawn.incus.FakeIncusDaemon;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A transcript of each branch of the first run of {@code isx init} (#2528), as a terminal shows
 * it: the real questions and credential steps, drawn by the terminal's own output with escapes
 * on, then reduced to what the terminal draws (a link is its label). The answers typed are shown
 * after each question, a secret as {@code ••••}. Only the host is the test's: what is found on
 * it, what a verification answers, and the plumbing, build and branch, which print a marker.
 * The whole runs ({@code 34}, {@code 34b}, {@code 34c}) run the setup's own steps over a host of
 * the test's instead, and mark only what cannot be faked (#2588); they, and {@code 34d}, also run
 * the real build over that Incus, its downloads answered offline. Each branch is worded for its
 * platform through {@link dev.incusspawn.Platform#wordedAs}, whatever OS runs the test.
 *
 * <p>Each transcript is written to {@code target/init-transcripts/<branch>.txt}, for a person to
 * read, and every line is held to the frame's width (rule 8 of the review on #2528).
 */
@ExtendWith(IsolatedHome.class)
class InitTranscriptsTest {

    static final Path OUT = Path.of("target", "init-transcripts");
    /** The directory a branch runs in: a person's project, never the checkout running the test. */
    static final Path PROJECT_DIRECTORY = Path.of("/home/jane/my-project");
    /** A box is {@link InitCommand#BOX_WIDTH} wide inside its two borders. */
    static final int BOX = InitCommand.BOX_WIDTH + 2;
    /** A line under a step header, its indent included (.claude/rules/interface-text.md "A line fits its frame"). */
    static final int WIDTH = InitCommand.BOX_WIDTH;

    private static final Pattern OSC = Pattern.compile("\u001B\\]8;;[^\u001B\u0007]*(?:\u001B\\\\|\u0007)");
    /**
     * The first run's "Never" words (.claude/rules/interface-text.md "One word for one thing"):
     * "instance" is the one word for what an agent runs in, so "machine", "container" and "box" are not.
     */
    private static final Pattern NEVER = Pattern.compile("(?i)\\b(machines?|containers?|host|hosts|box)\\b");
    private static final Pattern CSI = Pattern.compile("\u001B\\[[0-9;?]*[A-Za-z]");

    static final HostAgentProbe.HostAgent CLAUDE_SUBSCRIPTION = new HostAgentProbe.HostAgent("claude", true,
            HostAgentProbe.Kind.SUBSCRIPTION, "anthropic", "opus", null, null, "~/.claude.json");
    static final HostAgentProbe.HostAgent CLAUDE_API_KEY = new HostAgentProbe.HostAgent("claude", true,
            HostAgentProbe.Kind.API_KEY, "anthropic", null, null, null, "~/.claude.json");
    static final HostAgentProbe.HostAgent CODEX_FOUND = new HostAgentProbe.HostAgent("codex", true,
            HostAgentProbe.Kind.SUBSCRIPTION, "openai", null, null, null, "~/.codex/auth.json");
    static final HostAgentProbe.HostAgent ANTIGRAVITY_FOUND = new HostAgentProbe.HostAgent("antigravity", true,
            HostAgentProbe.Kind.SUBSCRIPTION, "google", null, null, null, "~/.gemini/antigravity-cli/antigravity-oauth-token");
    static final HostAgentProbe.HostAgent COPILOT_FOUND = new HostAgentProbe.HostAgent("copilot", true,
            HostAgentProbe.Kind.SUBSCRIPTION, "github", null, null, null, "~/.copilot/config.json");

    static final String OAUTH_TOKEN = "sk-ant-oat01-" + "a".repeat(95);
    static final String API_KEY = "sk-ant-api03-" + "b".repeat(80);
    static final String GITHUB_TOKEN = "github_pat_" + "c".repeat(82);

    /** The host as a scenario has it: what is installed, in the environment, and what checks answer. */
    static class Host extends CredentialSetup {
        final Map<String, String> env = new HashMap<>();
        final Set<String> commands = new HashSet<>();
        boolean ghLoggedIn;
        String ghToken;
        /** What Anthropic answers a credential: verified or not. */
        boolean anthropicAccepts = true;
        boolean vertexAccepts = true;
        /** What GitHub answers a token: its account, or null for a rejected token. */
        CredentialSetup.GitHubUser gitHub = new CredentialSetup.GitHubUser("jdoe-ai", 81234567, "jdoe-ai@example.org");
        boolean chatGptSignsIn = true;

        @Override String env(String name) { return env.getOrDefault(name, ""); }
        @Override boolean hostHasCommand(String command) { return commands.contains(command); }
        @Override boolean openUrl(String url) { return false; }
        @Override boolean ghCliLoggedIn() { return ghLoggedIn; }
        @Override String readGhAuthToken() { return ghToken; }
        // No transcript pastes a token of gh's own account, and the real one would run gh
        @Override String ghCliLogin() { return null; }

        // Only the network call: the checks around it, a token's shape warning included, are the real ones
        @Override
        AuthResult verifyAnthropicCredential(String headerName, String headerValue, String label) {
            return anthropicAccepts ? new AuthResult(true, label + " verified.")
                    : new AuthResult(false, "Anthropic rejected it (HTTP 401): it may be expired or mistyped.");
        }

        // A tool's declared key check (#2566): accepted, never sent to the real service
        @Override
        AuthResult checkSecret(dev.incusspawn.tool.SecretCheck.Request check) {
            return new AuthResult(true, "Verified.");
        }

        @Override
        AuthResult verifyVertexConfig(String region, String projectId) {
            // As the real check answers with no gcloud on this computer: it could not run
            return vertexAccepts ? new AuthResult(true, "Vertex AI configuration verified.")
                    : AuthResult.unchecked("gcloud is not installed on " + dev.incusspawn.Platform.thisComputer() + ". Install it from"
                    + " https://cloud.google.com/sdk/docs/install, then run 'gcloud auth login'.");
        }

        @Override
        CredentialSetup.GitHubUser fetchGitHubUser(String token) throws Exception {
            if (gitHub == null) throw new GitHubRejected("GitHub rejected it (HTTP 401): it may be expired or mistyped.");
            return gitHub;
        }

        /** What isx reads from 'claude setup-token''s screen: none unless a branch sets it. */
        List<String> screenTokens = List.of();

        @Override
        List<String> runClaudeSetupToken() {
            BuildOutput.step("⟪'claude setup-token' runs here: it opens the browser and prints a token⟫");
            return screenTokens;
        }

        @Override
        dev.incusspawn.proxy.ChatGptSignIn chatGptSignIn() {
            return new dev.incusspawn.proxy.ChatGptSignIn() {
                @Override
                public dev.incusspawn.proxy.ChatGptSessionStore.Tokens signInWithBrowser(Consumer<String> openUrl)
                        throws java.io.IOException {
                    openUrl.accept("https://auth.openai.com/oauth/authorize?client_id=app&state=x");
                    if (!chatGptSignsIn) throw new java.io.IOException("the browser sign-in was cancelled");
                    return new dev.incusspawn.proxy.ChatGptSessionStore.Tokens("id", "access", "refresh", "acct");
                }

                @Override
                public DeviceCode requestDeviceCode() {
                    return new DeviceCode("device", "ABCD-1234", 5, "https://auth.openai.com/codex/device");
                }

                @Override
                public dev.incusspawn.proxy.ChatGptSessionStore.Tokens awaitAuthorization(DeviceCode code, Consumer<String> note)
                        throws java.io.IOException {
                    if (!chatGptSignsIn) throw new java.io.IOException("the code expired");
                    return new dev.incusspawn.proxy.ChatGptSessionStore.Tokens("id", "access", "refresh", "acct");
                }
            };
        }
    }

    /** A first run on this host: its probe, its gh login and Git identity, and markers for what runs elsewhere. */
    static class Init extends InitCommand {
        Prompts prompts;
        List<HostAgentProbe.HostAgent> found = List.of();
        String login;
        GitIdentity identity = new GitIdentity("Jane Doe", "jane@example.org");
        boolean buildFails;
        /** The whole run, its setup steps faked: {@link #runFirstRun} on Linux with {@code --no-sudo}. */
        boolean wholeRun;
        /** In a whole run, the setup step that throws, or null. */
        String failingStep;
        /** The continuation under {@code sg}, which ends the run its parent started. */
        boolean continuation;
        /** A project's {@code .incus-spawn/} in the working directory overrides a tool of the first template. */
        boolean inAProject;
        final List<String> ran = new ArrayList<>();

        String distro = "";
        @Override String wslDistribution() { return distro; }
        @Override void configureWslProfile(Prompts terminal, String distro) throws java.io.IOException {
            SetupCommand.configure(terminal, distro, InitTranscriptsTest::windowsProfile);
        }
        @Override Prompts prompts() { return prompts; }
        /** What the person types at the welcome's pause before Enter: {@code a} for the full walk. */
        String atWelcome = "";
        /** Whether the host's services are installed before the run, so the full walk does not ask about them. */
        boolean servicesThere;
        @Override boolean servicesInstalledAlready() { return servicesThere; }
        @Override Set<String> projectToolsHere() { return inAProject ? Set.of("claude") : Set.of(); }
        /** A project directory of the test's, so a transcript does not depend on where the checkout lives. */
        @Override Path workingDirectory() { return PROJECT_DIRECTORY; }
        @Override InitStep gitRemoteHelper() { return realSetup ? super.gitRemoteHelper() : faked("git-remote-helper"); }
        @Override InitStep dnsStep() { return realSetup ? super.dnsStep() : faked("dns"); }
        @Override List<InitStep> linuxSetup() {
            return realSetup ? super.linuxSetup() : List.of(faked("subids"), faked("storage-network"), faked("mitm-proxy"));
        }

        /**
         * The setup's own steps in place of markers (#2588), over a host of the test's: its files
         * under {@link #root}, its commands recorded and answered, Incus a {@link FakeIncusDaemon}.
         */
        boolean realSetup;
        Path root;
        final List<String> hostCommands = new ArrayList<>();
        /** The host's Incus: on a computer with no Incus, it has no pool and no network until 'incus admin init'. */
        FakeIncusDaemon daemon;
        Set<String> hostCommandsInstalled = new HashSet<>(Set.of("dnf", "incus", "openssl", "ssh-keygen", "btrfs", "firewall-cmd", "sg"));
        /** What a package installs, by the command it is known by. */
        private static final Map<String, String> PACKAGE_COMMANDS = Map.of("incus", "incus", "openssl", "openssl",
                "openssh-clients", "ssh-keygen", "btrfs-progs", "btrfs", "firewalld", "firewall-cmd");
        private boolean inIncusAdmin;

        @Override boolean hostHasCommand(String command) { return realSetup ? hostCommandsInstalled.contains(command) : super.hostHasCommand(command); }
        /** A host of the test's when its setup is real; else the user namespace switch is missing, whatever the computer running the test has. */
        @Override Path hostFile(String path) {
            if (realSetup) return root.resolve(path.substring(1));
            return HostSetup.USERNS_RESTRICTION.equals(path) ? Path.of("/nonexistent/userns-restriction") : super.hostFile(path);
        }
        /** Whether the test's host restricts user namespaces, as Ubuntu's AppArmor does (#3010). */
        boolean userNamespacesRestricted;

        /** A command of the host, recorded and answered as a host that runs it would: it succeeds, and what it installs is there. */
        int ranOnHost(String... command) {
            var line = String.join(" ", command);
            hostCommands.add(line);
            if (line.startsWith("sudo dnf install")) {
                for (var word : command) if (PACKAGE_COMMANDS.containsKey(word)) hostCommandsInstalled.add(PACKAGE_COMMANDS.get(word));
            }
            if (line.startsWith("sudo usermod -aG incus-admin")) inIncusAdmin = true;
            // What a fresh Incus gets from it: a storage pool on btrfs and its bridge
            if (line.equals("sudo incus admin init --minimal")) daemon.pool("default", "btrfs").network("incusbr0", Map.of("ipv4.address", "10.1.2.1/24"));
            return 0;
        }

        @Override int runShown(String... command) { return ranOnHost(command); }
        @Override int runHostQuiet(String... command) { return ranOnHost(command); }
        @Override int runSilently(String... command) { return ranOnHost(command); }
        @Override String captureOutput(String... command) {
            ranOnHost(command);
            return command[0].equals("id") ? "agentuser" + (inIncusAdmin ? " incus-admin" : "") : "";
        }
        @Override Query query(String... command) { hostCommands.add(String.join(" ", command)); return new Query(1, ""); }
        @Override dev.incusspawn.incus.FirewallDetector.DetectionResult runningFirewall() {
            return new dev.incusspawn.incus.FirewallDetector.DetectionResult.UseFirewalld(false);
        }
        @Override boolean incusReachable() { return true; }
        @Override String incusConnectivity() { return null; }
        @Override List<String> hostRoutes() { return List.of(); }
        @Override boolean polkitAllows(String action) { return true; }
        @Override String filesystemOf(Path path) { return "btrfs"; }
        @Override String claudeConfigDirEnv() { return null; }
        @Override boolean proxyServiceActive() { return false; }
        @Override void installGitRemoteShim() { }

        /** The terminal, for a line of the test's own where the run's lines go to the log. */
        PrintStream screen;
        /** Whether the branch is a Mac's. */
        boolean macOs;
        /** In a whole run, whether it is {@code --no-sudo}. */
        boolean noSudoRun = true;

        @Override
        boolean startIncusVm() {
            // The VM's appliance and its boot are macOS's, so a transcript says where they happen
            screen.println("⟪the Incus VM starts here: a first run downloads its appliance, then boots it⟫");
            return true;
        }

        @Override boolean macOsServicesInstalled() { return false; }
        /** A Mac of the test's, whose VM does not run yet. */
        @Override long hostMemoryBytes() { return 32 * dev.incusspawn.util.MemorySize.GIB; }
        @Override boolean vmRunning() { return false; }
        /** What the person types at the Mac's memory question, in turn, before the Enter that accepts the size shown. */
        final java.util.ArrayDeque<String> memoryTyped = new java.util.ArrayDeque<>();

        @Override int validateSudo() { screen.println("⟪sudo asks for the password here⟫"); return 0; }

        @Override
        boolean installProxyService() {
            screen.println(macOs ? "⟪launchd installs and starts the VM and proxy services here⟫"
                    : "⟪systemd installs and starts the proxy service here⟫");
            return true;
        }

        @Override
        InitStep proxyServiceStep(AtomicBoolean installed) {
            if (realSetup) return super.proxyServiceStep(installed);
            return new InitStep("proxy-service", "Proxy Service", new String[0], () -> {
                BuildOutput.step("⟪the proxy service is installed here⟫");
                installed.set(true);
            }, null);
        }

        /** A setup step that prints a marker, or throws when it is {@link #failingStep}. */
        InitStep faked(String id) {
            return new InitStep(id, "Step " + id, new String[]{"What " + id + " does."}, () -> {
                if (id.equals(failingStep)) throw new IllegalStateException(id + " failed for the test");
                BuildOutput.step("⟪setup step " + id + " runs here⟫");
            }, InitPlan.Assessment::done);
        }

        @Override List<HostAgentProbe.HostAgent> probeAgents() { return found; }
        @Override String ghLogin() { return login; }
        @Override GitIdentity hostGitIdentity() { return identity; }
        @Override boolean continuedInGroup() { return false; }
        @Override void startDownloadsAhead(ToolSetup agent) { }
        @Override boolean templateBuilt(String name) { return false; }
        @Override String firstInstanceName() { return "my-first"; }

        @Override
        int buildTemplate(String template) throws Exception {
            if (realSetup) {
                // What the offline downloads change in what the build shows
                screen.println("⟪the build runs over the test's Incus, its downloads answered offline:"
                        + " a first run downloads the base image where this says cached⟫");
                return super.buildTemplate(template);
            }
            BuildOutput.step("⟪isx build " + template + " runs here" + (buildFails ? ", and fails" : "") + "⟫");
            return buildFails ? 1 : 0;
        }

        /** Where a whole run's build finds its downloads: files of the test's, never the network. */
        dev.incusspawn.tool.OfflineDownloads downloads;

        /**
         * The real {@code isx build} of a whole run (#2588), over this host's Incus, its base image
         * and Claude Code answered by {@link #downloads}.
         */
        @Override
        BuildCommand newBuild() {
            var build = new BuildCommand() {
                @Override dev.incusspawn.incus.IncusClient incusClient() { return daemon.client(); }
                // The run marked isx set up; the real check would also start a Mac's VM
                @Override boolean requireInit() { return InitCommand.hasBeenInitialized(); }
                // The proxy's service is one the test cannot start, and says so where it starts
                @Override void requireProxy() { }
                @Override dev.incusspawn.tool.DownloadCache newDownloadCache() { return downloads; }
                // The base image the release pins: the newest release is a question for GitHub
                @Override dev.incusspawn.baseimage.BaseImageReleases baseImageReleases(String imageUrl) { return null; }
            };
            build.toolSetups = dev.incusspawn.tool.OfflineDownloads.over(build.toolSetups, downloads);
            return build;
        }

        @Override
        int openAgent(String template, String instance) {
            BuildOutput.step("⟪isx branch " + instance + " --from " + template + " runs here⟫");
            return 0;
        }

        /** The number the agent list shows for {@code agent} when no agent is found on this computer. */
        int number(String agent) {
            return number(agent, java.util.Set.of());
        }

        /** The number the list shows for {@code agent} when the agents named {@code found} are found: those come first. */
        int number(String agent, java.util.Set<String> found) {
            var agents = InitCommand.agentsInListOrder(codingAgentTools(), found);
            for (int i = 0; i < agents.size(); i++) if (agents.get(i).name().equals(agent)) return i + 1;
            throw new AssertionError(agent);
        }

        int none() {
            return codingAgentTools().size() + 1;
        }
    }

    /** One branch: how the host is, and the answers given, in order. */
    record Branch(String name, String about, Consumer<Init> host, Consumer<Host> credentials, ScriptedPrompts answers,
                  boolean macOs, boolean servicesInstalled) {
        Branch(String name, String about, Consumer<Init> host, Consumer<Host> credentials, ScriptedPrompts answers) {
            this(name, about, host, credentials, answers, true, true);
        }
    }

    /** Answers echoed where the terminal shows them: a line after its question, a secret as dots. */
    static final class Echoing implements Prompts {
        final ScriptedPrompts answers;
        final PrintStream out;

        Echoing(ScriptedPrompts answers, PrintStream out) {
            this.answers = answers;
            this.out = out;
        }

        @Override
        public String readLine() {
            var line = answers.readLine();
            // A typed answer ends in Enter too, so TranscriptGate knows the line holds the person's answer
            out.println(line == null ? "⟪end of input⟫" : line + "⏎");
            return line;
        }

        @Override
        public char[] readPassword() {
            var secret = answers.readPassword();
            out.println(secret == null ? "⟪end of input⟫" : secret.length == 0 ? "⏎" : "••••");
            return secret;
        }
    }

    /**
     * Whether the Linux setup's own steps can run here: only in Linux's role, since they read
     * {@code Platform.isMacOS()} themselves. The Mac's run is the one that runs on either (#2588).
     */
    static final boolean LINUX_ROLE = dev.incusspawn.Platform.isLinux();

    static List<Branch> branches() {
        var b = new ArrayList<Branch>();
        Init probe = new Init();
        var sub = List.of(CLAUDE_SUBSCRIPTION);
        Consumer<Host> claudeHere = h -> h.commands.add("claude");
        var gho = "gho_" + "d".repeat(36);
        var openaiKey = "sk-proj-" + "e".repeat(40);
        var geminiKey = "AIza" + "f".repeat(35);

        // The path Sanne ran: Claude Code with a subscription, a GitHub account of the agent's own
        b.add(new Branch("01-claude-subscription-agent-github", "Claude Code signed in with a subscription; the agent's own GitHub account",
                i -> { i.found = sub; i.login = "jdoe"; }, h -> { h.commands.add("claude"); h.screenTokens = List.of(OAUTH_TOKEN); },
                new ScriptedPrompts().line("", "", "1").secret(GITHUB_TOKEN).line("")));
        b.add(new Branch("01b-mac-memory-typed", "Claude Code; everything given; another size for the VM, after two it cannot have",
                i -> { i.found = sub; i.login = "jdoe"; i.memoryTyped.addAll(List.of("16", "64GiB", "16GiB")); }, h -> { h.commands.add("claude"); h.screenTokens = List.of(OAUTH_TOKEN); },
                new ScriptedPrompts().line("", "", "1").secret(GITHUB_TOKEN).line("")));
        b.add(new Branch("02-claude-subscription-own-github", "Claude Code with a subscription; the token not read from the screen, so pasted; your own GitHub account, from gh",
                i -> { i.found = sub; i.login = "jdoe"; },
                h -> { h.commands.add("claude"); h.ghLoggedIn = true; h.ghToken = gho;
                    h.gitHub = new CredentialSetup.GitHubUser("jdoe", 1234567, "jane@example.org"); },
                new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("2", "2")));
        b.add(new Branch("03-claude-subscription-skipped", "Claude Code with a subscription; its account skipped, GitHub skipped, no Git identity",
                i -> { i.found = sub; i.login = "jdoe"; }, claudeHere,
                new ScriptedPrompts().line("", "s", "3", "")));
        b.add(new Branch("04-claude-api-key-found", "Claude Code signed in with an API key; a key pasted; no gh login",
                i -> i.found = List.of(CLAUDE_API_KEY), claudeHere,
                new ScriptedPrompts().line("", "").secret(API_KEY).line("2", "")));
        b.add(new Branch("05-no-agent-found-claude-not-installed", "No agent found; Claude Code chosen; not installed here; a subscription token",
                i -> { }, h -> { },
                new ScriptedPrompts().line(String.valueOf(probe.number("claude")), "2").secret(OAUTH_TOKEN).line("2", "")));
        b.add(new Branch("06-claude-vertex-fails-saved-anyway", "Claude Code chosen; Vertex AI, whose check fails, saved anyway",
                i -> { }, h -> h.vertexAccepts = false,
                new ScriptedPrompts().line(String.valueOf(probe.number("claude")), "3", "my-project", "us-east5", "u", "2", "")));
        b.add(new Branch("07-claude-token-fails-skipped", "Claude Code with a subscription; run by hand; the pasted token fails, then skipped",
                i -> i.found = sub, h -> { h.commands.add("claude"); h.anthropicAccepts = false; },
                new ScriptedPrompts().line("", "n").secret(OAUTH_TOKEN).line("s", "2", "")));
        b.add(new Branch("08-claude-env-oauth-token", "CLAUDE_CODE_OAUTH_TOKEN in the environment",
                i -> i.found = sub, h -> { h.commands.add("claude"); h.env.put("CLAUDE_CODE_OAUTH_TOKEN", OAUTH_TOKEN); },
                new ScriptedPrompts().line("", "", "2", "")));
        b.add(new Branch("09-claude-env-api-key", "ANTHROPIC_API_KEY in the environment",
                i -> i.found = List.of(CLAUDE_API_KEY), h -> { h.commands.add("claude"); h.env.put("ANTHROPIC_API_KEY", API_KEY); },
                new ScriptedPrompts().line("", "", "2", "")));
        b.add(new Branch("10-claude-env-vertex-incomplete", "Vertex AI's variables in the environment, the project missing; None for now",
                i -> { }, h -> { h.env.put("CLAUDE_CODE_USE_VERTEX", "1"); h.env.put("CLOUD_ML_REGION", "us-east5"); },
                new ScriptedPrompts().line(String.valueOf(probe.number("claude")), "4", "2", "")));
        b.add(new Branch("11-several-agents-found-another-chosen", "Claude Code and Codex found; Codex chosen from the list; an OpenAI API key",
                i -> i.found = List.of(CLAUDE_SUBSCRIPTION, CODEX_FOUND), claudeHere,
                new ScriptedPrompts().line("o", String.valueOf(probe.number("codex", java.util.Set.of("claude", "codex"))), "o", "1").secret(openaiKey).line("2", "")));
        b.add(new Branch("12-codex-chatgpt-browser", "Codex chosen; ChatGPT in the browser, past its notice",
                i -> { }, h -> { },
                new ScriptedPrompts().line(String.valueOf(probe.number("codex")), "2", "y", "2", "")));
        b.add(new Branch("12b-codex-found-chatgpt", "Codex CLI signed in with ChatGPT on this computer; Enter re-asks, y signs in for isx",
                i -> i.found = List.of(CODEX_FOUND), h -> { },
                new ScriptedPrompts().line("", "", "y", "2", "")));
        b.add(new Branch("13-codex-chatgpt-code-fails", "Codex chosen; ChatGPT with a one-time code, which expires; tried again, then skipped",
                i -> { }, h -> h.chatGptSignsIn = false,
                new ScriptedPrompts().line(String.valueOf(probe.number("codex")), "3", "y", "", "s", "2", "")));
        b.add(new Branch("14-codex-none-for-now", "Codex chosen; None for now",
                i -> { }, h -> { },
                new ScriptedPrompts().line(String.valueOf(probe.number("codex")), "4", "2", "")));
        b.add(new Branch("15-pi", "Pi chosen; Enter re-asks, then Claude as its provider; None for now",
                i -> { }, h -> { },
                new ScriptedPrompts().line(String.valueOf(probe.number("pi")), "", "1", "4", "2", "")));
        b.add(new Branch("15-pi-openai", "Pi chosen; OpenAI as its provider; an API key",
                i -> { }, h -> { },
                new ScriptedPrompts().line(String.valueOf(probe.number("pi")), "2", "1").secret(openaiKey).line("2", "")));
        b.add(new Branch("15-pi-other-provider", "Pi chosen; a local or custom-proxied provider",
                i -> { }, h -> { },
                new ScriptedPrompts().line(String.valueOf(probe.number("pi")), "4", "Open Router", "ollama", "2", "")));
        b.add(new Branch("16-opencode", "opencode chosen; Claude as its provider; a Claude API key",
                i -> { }, h -> { },
                new ScriptedPrompts().line(String.valueOf(probe.number("opencode")), "1", "1").secret(API_KEY).line("2", "")));
        b.add(new Branch("16-opencode-subscription", "opencode chosen; Claude as its provider; a Claude subscription, which is warned of",
                i -> { }, h -> { },
                new ScriptedPrompts().line(String.valueOf(probe.number("opencode")), "1", "2").secret(OAUTH_TOKEN).line("2", "")));
        b.add(new Branch("17-copilot", "GitHub Copilot CLI chosen; its account is GitHub's; the agent's own",
                i -> i.login = "jdoe", h -> { },
                new ScriptedPrompts().line(String.valueOf(probe.number("copilot")), "1").secret(GITHUB_TOKEN).line("")));
        b.add(new Branch("17b-copilot-found-classic-gh", "GitHub Copilot CLI signed in; own gh login holds a classic token, warning wrapped",
                i -> { i.found = List.of(COPILOT_FOUND); i.login = "jdoe"; },
                h -> { h.ghLoggedIn = true; h.ghToken = "ghp_" + "d".repeat(36);
                    h.gitHub = new CredentialSetup.GitHubUser("jdoe", 1234567, "jane@example.org"); },
                new ScriptedPrompts().line("", "2", "2", "")));
        b.add(new Branch("18-gemini-api-key", "Gemini CLI chosen; an API key",
                i -> { }, h -> { },
                new ScriptedPrompts().line(String.valueOf(probe.number("gemini-cli")), "1").secret(geminiKey).line("2", "")));
        b.add(new Branch("19-antigravity-google", "Antigravity CLI chosen; a Google sign-in",
                i -> { }, h -> { },
                new ScriptedPrompts().line(String.valueOf(probe.number("antigravity")), "2", "2", "")));
        b.add(new Branch("19b-antigravity-found-google", "Antigravity CLI signed in on this computer; Enter chooses Google sign-in",
                i -> i.found = List.of(ANTIGRAVITY_FOUND), h -> { },
                new ScriptedPrompts().line("", "", "2", "")));
        b.add(new Branch("20-bob", "Bob Shell chosen; its key skipped",
                i -> { }, h -> { },
                new ScriptedPrompts().line(String.valueOf(probe.number("bob"))).secret("").line("2", "")));
        b.add(new Branch("21-none-for-now-identity-yes", "No agent; GitHub None for now; the Git identity of this computer taken",
                i -> i.login = "jdoe", h -> { },
                new ScriptedPrompts().line(String.valueOf(probe.none()), "3", "y")));
        b.add(new Branch("22-github-token-fails", "Claude Code; the agent's GitHub token fails, then skipped",
                i -> i.found = sub, h -> { h.commands.add("claude"); h.gitHub = null; },
                new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("1").secret(GITHUB_TOKEN).line("s", "")));
        b.add(new Branch("23-github-no-email", "Claude Code; the agent's GitHub token shows no email",
                i -> i.found = sub, h -> { h.commands.add("claude"); h.gitHub = new CredentialSetup.GitHubUser("jdoe-ai", 81234567, null); },
                new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("1").secret(GITHUB_TOKEN)));
        b.add(new Branch("24-github-own-account-fails", "Claude Code; your own GitHub account, whose gh token fails; then None for now",
                i -> { i.found = sub; i.login = "jdoe"; },
                h -> { h.commands.add("claude"); h.ghLoggedIn = true; h.ghToken = gho; h.gitHub = null; },
                new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("2", "3", "")));
        b.add(new Branch("25-build-fails", "Claude Code; everything given; the build fails",
                i -> { i.found = sub; i.buildFails = true; }, claudeHere,
                new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("1").secret(GITHUB_TOKEN).line("")));
        b.add(new Branch("26-proxy-not-running", "Claude Code; everything given; the services not installed",
                i -> i.found = sub, claudeHere,
                new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("1").secret(GITHUB_TOKEN).line(""),
                true, false));
        b.add(new Branch("27-linux-ready", "Linux; Claude Code; everything given",
                i -> i.found = sub, claudeHere,
                new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("1").secret(GITHUB_TOKEN).line(""),
                false, true));
        b.add(new Branch("28-go-back", "Claude Code; Enter at the paste goes back; another kind of account; an API key",
                i -> i.found = sub, claudeHere,
                new ScriptedPrompts().line("", "n").secret("").line("o", "1").secret(API_KEY).line("2", "")));
        b.add(new Branch("29-github-address-and-back", "The agent's own GitHub account: the full address asked for, back, then the token; the primary email",
                i -> i.found = sub, claudeHere,
                new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("1").secret("u").secret("").line("1").secret(GITHUB_TOKEN).line("2")));
        b.add(new Branch("31-preferred-agent-in-config", "A preferred agent in config.yaml, before init ever completed",
                i -> seed("preferred-agent: codex\n"), h -> { },
                new ScriptedPrompts().line("", "4", "2", "")));
        b.add(new Branch("32-accounts-already-set-up", "Claude Code preferred, its account and a GitHub account in config.yaml already",
                i -> { i.found = sub; seed("""
                        preferred-agent: claude
                        claude:
                          accounts:
                            default:
                              oauthToken: %s
                          default: default
                        github:
                          accounts:
                            default:
                              token: %s
                              email: jdoe-ai@example.org
                          default: default
                        """.formatted(OAUTH_TOKEN, GITHUB_TOKEN)); },
                claudeHere, new ScriptedPrompts().line("")));
        b.add(new Branch("33-whole-run-setup-fails", "The whole run on Linux with --no-sudo; no agent; a setup step fails",
                i -> { i.wholeRun = true; i.failingStep = "storage-network"; }, h -> { },
                new ScriptedPrompts().line(String.valueOf(probe.none()), "2", ""), false, true));
        b.add(new Branch("34-whole-run-linux-no-sudo", "The whole run on Linux with --no-sudo; Claude Code; everything given",
                i -> { i.wholeRun = true; i.realSetup = LINUX_ROLE; i.found = sub; }, claudeHere,
                new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("1").secret(GITHUB_TOKEN).line("", ""),
                false, true));
        if (LINUX_ROLE) b.add(new Branch("34b-whole-run-linux-clean", "The whole run on Linux, from a computer with no Incus; Claude Code; everything given",
                i -> { i.wholeRun = true; i.realSetup = true; i.noSudoRun = false; i.found = sub;
                    i.hostCommandsInstalled = new HashSet<>(Set.of("dnf", "sg")); i.daemon = new FakeIncusDaemon().noStoragePool(); }, claudeHere,
                new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("1").secret(GITHUB_TOKEN).line("", ""),
                false, true));
        // On a host whose AppArmor restricts user namespaces, the run asks with its questions and its setup lifts it (#3010)
        if (LINUX_ROLE) b.add(new Branch("34e-whole-run-linux-userns", "The whole run on Linux, AppArmor restricting user namespaces; Claude Code; yes to Podman",
                i -> { i.wholeRun = true; i.realSetup = true; i.noSudoRun = false; i.found = sub; i.userNamespacesRestricted = true; }, claudeHere,
                new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("1").secret(GITHUB_TOKEN).line("", "y", ""),
                false, true));
        // A build that warns (#2588): the pool refuses the DNF cache's volume, and the build goes on without it
        if (LINUX_ROLE) b.add(new Branch("34d-whole-run-linux-build-warns", "The whole run on Linux with --no-sudo; Claude Code; the build cannot mount the DNF cache",
                i -> { i.wholeRun = true; i.realSetup = true; i.found = sub;
                    i.daemon = new FakeIncusDaemon().pool("default", "btrfs").network("incusbr0", Map.of("ipv4.address", "10.1.2.1/24"))
                            .refuseVolumeCreation(507, "Not enough space in pool default"); }, claudeHere,
                new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("1").secret(GITHUB_TOKEN).line("", ""),
                false, true));
        b.add(new Branch("34c-whole-run-mac", "The whole run on a Mac, from a Mac with no isx; Claude Code; everything given",
                i -> { i.wholeRun = true; i.realSetup = true; i.found = sub; }, claudeHere,
                new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("1").secret(GITHUB_TOKEN).line("", ""),
                true, true));
        b.add(new Branch("35-continuation-under-sg", "Linux; the end of the run, in the continuation under sg",
                i -> { i.found = sub; i.continuation = true; }, claudeHere,
                new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("1").secret(GITHUB_TOKEN).line(""),
                false, true));
        b.add(new Branch("36-in-a-project-directory", "Claude Code; run in a directory whose .incus-spawn/ overrides the claude tool",
                i -> { i.found = sub; i.inAProject = true; }, claudeHere,
                new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("1").secret(GITHUB_TOKEN).line("")));
        // Seen on a real run (#2528): a token from the environment was never pasted, so no note about a paste
        b.add(new Branch("37-claude-env-short-token", "CLAUDE_CODE_OAUTH_TOKEN in the environment, shorter than one from setup-token",
                i -> i.found = sub, h -> { h.commands.add("claude"); h.env.put("CLAUDE_CODE_OAUTH_TOKEN", OAUTH_TOKEN.substring(0, 49)); },
                new ScriptedPrompts().line("", "", "2", "")));
        // Seen on a real run (#2528): a tpl-agent an earlier run wrote lists gh, and no GitHub account is saved
        b.add(new Branch("38-earlier-tpl-agent-lists-gh", "A tpl-agent.yaml from an earlier run that lists gh; a subscription token; GitHub None for now",
                i -> { i.found = sub; seedTemplate("""
                        name: tpl-agent
                        description: Claude Code on a minimal Fedora machine
                        parent: tpl-minimal
                        tools:
                          - claude
                          - gh
                        default-action: claude
                        """); },
                claudeHere, new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("2", "")));
        // A kept tpl-agent sets the agent's parameters, which the run does not ask again (#2528 review)
        b.add(new Branch("39-kept-pi-on-openai", "A tpl-agent.yaml from an earlier run with Pi on OpenAI; Pi chosen; its account None for now",
                i -> seedTemplate("""
                        name: tpl-agent
                        description: Pi on a minimal Fedora machine
                        parent: tpl-minimal
                        tools:
                          - pi: {provider: openai}
                        default-action: pi
                        """), h -> { },
                new ScriptedPrompts().line(String.valueOf(probe.number("pi")), "2", "2", "")));
        b.add(new Branch("40-kept-copilot-claude-chosen", "A tpl-agent.yaml from an earlier run with Copilot; Claude chosen; a subscription token; GitHub None for now",
                i -> { i.found = sub; seedTemplate("""
                        name: tpl-agent
                        description: GitHub Copilot CLI on a minimal Fedora machine
                        parent: tpl-minimal
                        tools:
                          - copilot
                        default-action: copilot
                        """); },
                claudeHere, new ScriptedPrompts().line("", "2", "")));
        // Seen on a Mac (#2542): --all asks the steps a first run leaves for later, in the first run's words
        b.add(new Branch("41-all-steps", "isx init --all; Claude Code; everything given; every later step skipped",
                i -> { i.found = sub; i.all = true; }, claudeHere,
                new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("", "1").secret(GITHUB_TOKEN).line("", "", "", "", "", "", "", "", "")));
        // The full walk from the welcome's own key: two more agents, one with an account to set up, and the services declined
        b.add(new Branch("42-full-walk-more-agents", "a at the welcome; Claude Code; Codex CLI and Pi added; Codex's account None for now; the services declined",
                i -> { i.found = sub; i.atWelcome = "a"; neverCompleted(); }, claudeHere,
                new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("3,7", "1", "4", "2", "", "", "", "", "", "n", ""),
                true, false));
        // The full walk builds a template of the person's own in place of the example
        b.add(new Branch("43-full-walk-own-template", "isx init --all on Linux; Claude Code; a template of your own built first",
                i -> { i.found = sub; i.all = true; seedTemplate("tpl-mine", """
                        name: tpl-mine
                        description: My project, with Claude Code and the packages it builds with
                        parent: tpl-minimal
                        tools:
                          - claude
                        default-action: claude
                        """); },
                claudeHere, new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("", "2", "", "", "", "", "", "", "2", ""),
                false, true));
        // The full walk leaves the first build for later
        b.add(new Branch("44-full-walk-build-later", "isx init --all; Claude Code; the first template left for later",
                i -> { i.found = sub; i.all = true; }, claudeHere,
                new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("", "2", "", "", "", "", "", "", "2")));
        // An agent added, then a template of the person's own: the walk says the agent is in no template
        b.add(new Branch("45-full-walk-agent-added-own-template", "isx init --all on Linux; Claude Code; Codex CLI added; a template of your own built first",
                i -> { i.found = sub; i.all = true; seedTemplate("tpl-mine", """
                        name: tpl-mine
                        description: My project, with Claude Code and the packages it builds with
                        parent: tpl-minimal
                        tools:
                          - claude
                        default-action: claude
                        """); },
                claudeHere, new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("3", "4", "2", "", "", "", "", "", "", "2", ""),
                false, true));
        // --no-service declines the services as the walk's own question does: no template is asked for
        b.add(new Branch("46-full-walk-no-service", "isx init --all --no-service on Linux; Claude Code; no template question",
                i -> { i.found = sub; i.all = true; i.noService = true; }, claudeHere,
                new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("", "2", "", "", "", "", "", ""),
                false, false));
        // Another command's init builds nothing, so its full walk asks for no template
        b.add(new Branch("47-full-walk-automatic", "isx build starts init; a at the welcome; Claude Code; no template question",
                i -> { i.found = sub; i.automatic = true; i.atWelcome = "a"; neverCompleted(); }, claudeHere,
                new ScriptedPrompts().line("", "").secret(OAUTH_TOKEN).line("", "2", "", "", "", "", "", "")));
        b.add(new Branch("30-linux-no-sudo", "Linux with --no-sudo; no agent; GitHub None for now",
                i -> i.noSudo = true, h -> { },
                new ScriptedPrompts().line(String.valueOf(probe.none()), "2", ""),
                false, true));
        var noAgent = String.valueOf(probe.none());
        b.add(new Branch("wsl-dedicated", "WSL; a dedicated VS Code profile",
                i -> i.distro = "Fedora", h -> {}, new ScriptedPrompts().line(noAgent, "2", "", "1"), false, true));
        b.add(new Branch("wsl-usual", "WSL; the usual VS Code profile",
                i -> i.distro = "Fedora", h -> {}, new ScriptedPrompts().line(noAgent, "2", "", "2"), false, true));
        b.add(new Branch("wsl-eof", "WSL; input ends at the profile question",
                i -> i.distro = "Fedora", h -> {}, new ScriptedPrompts().line(noAgent, "2", ""), false, true));
        return b;
    }

    static String windowsProfile(String distro) throws java.io.IOException {
        var path = dev.incusspawn.tool.VscodeProfile.accountDirectory(distro, dev.incusspawn.tool.VscodeProfile.wslAccount());
        return "C:\\Test Profile\\" + path.resolve("vscode").toString().replace('/', '\\');
    }

    @Test
    void everyBranchIsWrittenAndHeldToTheRulesOfInterfaceText() throws Exception {
        // Only this run's branches: one renamed or gone leaves no stale file behind
        if (Files.isDirectory(OUT)) try (var old = Files.list(OUT)) { for (var f : old.toList()) Files.delete(f); }
        Files.createDirectories(OUT);
        var faults = new ArrayList<String>();
        for (var branch : branches()) {
            IsolatedHome.configFile().toFile().delete();
            forgetTemplates();
            var text = transcript(branch);
            Files.writeString(OUT.resolve(branch.name() + ".txt"), text);
            // The closing message's bridging line is the one place "instance" is said
            faults.addAll(TranscriptGate.faults(branch.name(), text, NEVER, null));
            // Worded for the branch's platform, not the one running the test (#2588); the header line is the test's
            var other = branch.macOs() ? "this computer" : "this Mac";
            if (text.substring(text.indexOf('\n') + 1).contains(other)) faults.add(branch.name() + ": says \"" + other + "\"");
        }
        Files.writeString(OUT.resolve("faults.txt"), String.join("\n", faults) + "\n");
        assertEquals(List.of(), faults, "against .claude/rules/interface-text.md");
    }

    /** {@code text} as one line, its frame's borders dropped, so a check does not depend on where the frame breaks lines. */
    static String flowing(String text) {
        return text.lines().map(l -> l.replaceAll("^\\s*│|│\\s*$", "").strip()).filter(l -> !l.isEmpty())
                .collect(java.util.stream.Collectors.joining(" "));
    }

    /** Removes the templates a branch wrote or seeded, so the next one starts with none of the person's own. */
    static void forgetTemplates() throws java.io.IOException {
        Files.deleteIfExists(ExampleTemplate.file());
        Files.deleteIfExists(ExampleTemplate.file().resolveSibling("tpl-mine.yaml"));
    }

    @Test
    void wslProfileChoicesReachTheFileAndTheRecap() throws Exception {
        assertTrue(transcriptOf("wsl-dedicated").contains("VS Code        dedicated to isx"));
        assertEquals(windowsProfile("Fedora"), dev.incusspawn.tool.VscodeProfile.selection().orElseThrow());
        assertTrue(transcriptOf("wsl-usual").contains("VS Code        your usual profile"));
        assertEquals("", dev.incusspawn.tool.VscodeProfile.selection().orElseThrow());
        assertTrue(transcriptOf("wsl-eof").contains("VS Code        left for later"));
        assertTrue(dev.incusspawn.tool.VscodeProfile.selection().isEmpty());
    }

    /** The branch named {@code name}, run alone from a fresh home. */
    static String transcriptOf(String name) throws Exception {
        IsolatedHome.configFile().toFile().delete();
        forgetTemplates();
        return transcript(branches().stream().filter(b -> b.name().equals(name)).findFirst().orElseThrow());
    }

    /**
     * A whole run shows the setup's own lines, from a computer with no Incus and from a Mac
     * (#2588): what can be faked runs, and the rest is named where it happens.
     */
    @Test
    void aWholeRunShowsTheSetupItRan() throws Exception {
        var mac = transcriptOf("34c-whole-run-mac");
        for (var line : List.of("⟪the Incus VM starts here: a first run downloads its appliance, then boots it⟫",
                "▸ Installing what isx needs on this Mac", "This Mac's own traffic", "✓ SSH access to instances ready",
                "⟪launchd installs and starts the VM and proxy services here⟫")) {
            assertTrue(flowing(mac).contains(line), line + "\n" + mac);
        }
        assertFalse(mac.contains("sudo"), mac);
        if (!LINUX_ROLE) return;

        var linux = transcriptOf("34b-whole-run-linux-clean");
        assertFalse(linux.contains("⟪the host's setup runs here⟫"), linux);
        for (var line : List.of("▸ Installing what isx needs on this computer", "✓ Installing Incus",
                "✓ Adding you to the incus-admin group", "✓ Letting instances through the firewall",
                "✓ Creating the isx proxy's certificate", "✓ SSH access to instances ready",
                "⟪sudo asks for the password here⟫", "⟪systemd installs and starts the proxy service here⟫")) {
            assertTrue(linux.contains(line), line + "\n" + linux);
        }
        // One tick for the certificate: the live step's
        assertFalse(linux.contains("Certificate created"), linux);
    }

    /**
     * A whole run's build is the real one, over the test's Incus (#2588): both templates of the
     * chain, the agent's tools, and the outcome, on Linux from no Incus and on a Mac.
     */
    @Test
    void aWholeRunShowsTheBuildItRan() throws Exception {
        var runs = new ArrayList<String>(List.of("34c-whole-run-mac"));
        if (LINUX_ROLE) runs.add("34b-whole-run-linux-clean");
        for (var run : runs) {
            var text = transcriptOf(run);
            assertFalse(text.contains("⟪isx build"), text);
            for (var line : List.of("● Building tpl-minimal", "✓ Importing base image fedora-45-base into Incus",
                    "✓ tpl-minimal built", "● Building tpl-agent", "✓ Starting from tpl-minimal",
                    "▸ Tools  claude, gh", "✓ Installing the claude tool", "✓ tpl-agent built")) {
                assertTrue(text.contains(line), run + ": " + line + "\n" + text);
            }
            // The build comes after the setup and before the closing box
            assertTrue(text.indexOf("● Building tpl-minimal") < text.indexOf("Setup complete"), text);
            assertFalse(text.contains("Error:"), text);
        }
    }

    /** A transcript names the test's own project directory, never the checkout's, whose path is wider than the frame on some runners (#3267). */
    @Test
    void aProjectDirectoryIsTheTestsOwnNotTheCheckouts() throws Exception {
        var text = transcriptOf("36-in-a-project-directory");
        assertTrue(text.contains("The project in " + PROJECT_DIRECTORY + " defines"), text);
        assertFalse(text.contains(Path.of("").toAbsolutePath().toString()), text);
    }

    /** A build that warns goes on, and its warning fits the build's frame (#2588). */
    @Test
    void aBuildThatWarnsShowsItsWarningInTheFrame() throws Exception {
        if (!LINUX_ROLE) return;
        var text = transcriptOf("34d-whole-run-linux-build-warns");
        assertTrue(text.contains("⚠ Could not mount the DNF cache, so builds are slower."), text);
        assertTrue(text.contains("✓ tpl-agent built"), text);
        assertTrue(text.contains("Setup complete"), text);
        assertEquals(List.of(), TranscriptGate.faults("34d", text, NEVER, null));
    }

    @Test
    void aTokenFromTheEnvironmentIsNeverSaidToBeAPasteCutShort() throws Exception {
        var text = transcriptOf("37-claude-env-short-token");
        assertFalse(text.contains("paste"), text);
        assertTrue(text.contains("Token verified and saved"), text);
    }

    /**
     * Each header after the first recaps what was answered (#2528): a tick and the answer, or a
     * hyphen for a question left for later, above the question the header opens.
     */
    @Test
    void aHeaderRecapsTheAnswersSoFar() throws Exception {
        var text = transcriptOf("01-claude-subscription-agent-github");
        var first = text.indexOf("Your Coding Agent");
        var second = text.indexOf("Claude Code Account");
        var third = text.indexOf("GitHub Account  ");
        assertTrue(first >= 0 && first < second && second < third, text);
        assertFalse(text.substring(0, first).contains("Coding agent   "), "the first header has nothing to recap:\n" + text);
        var agent = "│  \u2713 Coding agent   Claude Code";
        assertTrue(text.substring(first, second).contains(agent), text);
        var beforeThird = text.substring(second, third);
        assertTrue(beforeThird.contains(agent), text);
        assertTrue(beforeThird.contains("│  \u2713 Its account    Claude subscription"), text);
        // The banner that closes the questions shows every answer, the last one too, before the setup
        var done = text.indexOf("─ Questions done ─");
        var setup = text.indexOf("⟪the host's setup runs here⟫");
        assertTrue(third < done && done < setup, text);
        var banner = text.substring(done, setup);
        assertTrue(banner.contains(agent), banner);
        assertTrue(banner.contains("│  \u2713 Its account    Claude subscription"), banner);
        assertTrue(banner.contains("│  \u2713 GitHub         acts as jdoe-ai"), banner);
        assertTrue(flowing(banner).contains("Next, isx installs what it needs on this Mac, and will then build an example template."), banner);
        assertFalse(text.contains("sets up this"), "say what isx does to the computer:\n" + text);
        // The questions' own: the closing box and what follows show none
        assertFalse(text.substring(text.indexOf("Setup complete")).contains("Coding agent   "), text);

        var later = transcriptOf("15-pi");
        assertTrue(later.contains("│  \u2713 Coding agent   Pi (Claude)"), later);
        assertTrue(later.contains("│  - Its account    left for later"), later);

        // Saved after a check that could not run: never ticked (#2587)
        var unverified = transcriptOf("06-claude-vertex-fails-saved-anyway");
        assertTrue(unverified.contains("│  \u26a0 Its account    Vertex AI, not checked"), unverified);

        var chatGpt = transcriptOf("12b-codex-found-chatgpt");
        assertTrue(chatGpt.contains("│  \u2713 Its account    ChatGPT"), chatGpt);

        var google = transcriptOf("19b-antigravity-found-google");
        assertTrue(google.contains("│  \u2713 Its account    Google account"), google);

        var none = transcriptOf("21-none-for-now-identity-yes");
        assertTrue(none.contains("│  - Coding agent   none for now"), none);
    }

    /** The welcome lists only the questions the run asks: the Podman one where it is asked (#3010). */
    @Test
    void theWelcomeNamesThePodmanQuestionWhereTheRunAsksIt() throws Exception {
        org.junit.jupiter.api.Assumptions.assumeTrue(LINUX_ROLE);
        var asked = flowing(transcriptOf("34e-whole-run-linux-userns"));
        assertTrue(asked.contains("1. A few questions about your preferred coding agent, its account, GitHub and Podman in instances."), asked);
        assertFalse(flowing(transcriptOf("34d-whole-run-linux-build-warns")).contains("Podman in instances"));
    }

    @Test
    void aGitHubAccountAnEarlierTemplateListsIsAskedInItsOwnStep() throws Exception {
        var text = transcriptOf("38-earlier-tpl-agent-lists-gh");
        assertTrue(flowing(text).contains("1. A few questions about your preferred coding agent, its account, GitHub and memory for instances."), text);
        assertTrue(text.contains("Claude Code Account                                               [2/4]"), text);
        assertTrue(text.contains("GitHub Account                                                    [3/4]"), text);
        // GitHub's account is not the agent's: the closing box does not ask for it as Claude Code's
        assertFalse(text.contains("Add Claude Code's account"), text);
        // Named on its own, since the build inside init does not warn of it, and the agent is not offered before it
        assertTrue(text.contains("Add a GitHub account:"), text);
        assertTrue(text.contains("isx account add github"), text);
        // Given once, in its step: the identity paragraph does not repeat it
        assertTrue(text.contains("name: a GitHub account gives it one."), text);
        assertFalse(text.contains("Setup complete"), text);
        assertFalse(text.contains("now? (Y/n)"), text);
    }

    /** A kept Pi on OpenAI: its missing OpenAI account is Pi's own, not another tool's. */
    @Test
    void aKeptAgentsAccountIsNamedAsTheAgents() throws Exception {
        var text = transcriptOf("39-kept-pi-on-openai");
        assertTrue(text.contains("Add Pi's account:"), text);
        assertTrue(text.contains("isx account add openai"), text);
        assertFalse(text.contains("other tools need"), text);
    }

    /** A kept Copilot, whatever agent was chosen: its missing GitHub account is Copilot's own. */
    @Test
    void aKeptCopilotsGitHubAccountIsNamedAsItsOwn() throws Exception {
        var text = transcriptOf("40-kept-copilot-claude-chosen");
        assertTrue(text.contains("Add GitHub Copilot CLI's account:"), text);
        assertFalse(text.contains("other tools need"), text);
        assertFalse(text.contains("Add a GitHub account:"), text);
        // Its account is asked, so never said to be set up
        assertFalse(text.contains("set up already"), text);
        // The GitHub menu is asked once, answered "None for now"
        assertEquals(1, text.split("Which GitHub account should GitHub Copilot CLI use\\?", -1).length - 1, text);
    }

    /** An agent the full walk added has a recap line of its own, with what became of its account. */
    @Test
    void anAddedAgentsAccountIsInTheRecap() throws Exception {
        var text = transcriptOf("42-full-walk-more-agents");
        assertTrue(text.contains("- More agent     Codex CLI, account left for later"), text);
        assertTrue(text.contains("\u2713 More agent     Pi (Claude), account set up already"), text);
    }

    /** An agent added before a template of the person's own was chosen is said to be in no template, never shown as done. */
    @Test
    void anAgentAddedBeforeAnOwnTemplateIsSaidToBeLeftOut() throws Exception {
        var text = transcriptOf("45-full-walk-agent-added-own-template");
        assertTrue(flowing(text).contains("isx builds tpl-mine as it is, so it does not install Codex CLI."), text);
        var done = text.substring(text.indexOf("Questions done"));
        assertTrue(done.contains("- More agent     Codex CLI, not in tpl-mine"), done);
        assertFalse(Files.exists(ExampleTemplate.file()), "no tpl-agent.yaml is written beside a template of the person's own");
    }

    /** {@code --no-service} declines the services for the full walk too: no template is asked for and no build promised. */
    @Test
    void noServiceLeavesTheFullWalkWithoutATemplateQuestion() throws Exception {
        var text = transcriptOf("46-full-walk-no-service");
        assertFalse(text.contains("First Template"), text);
        var done = flowing(text.substring(text.indexOf("Questions done")));
        assertTrue(done.contains("- Services       not installed, as --no-service asks"), done);
        assertFalse(done.substring(0, done.indexOf("Next, isx installs") + 80).contains("will then build"), done);
    }

    /** Another command's init builds nothing, so its full walk asks the other steps and no template. */
    @Test
    void anotherCommandsInitAsksForNoTemplate() throws Exception {
        var text = transcriptOf("47-full-walk-automatic");
        assertTrue(text.contains("More Coding Agents"), text);
        assertFalse(text.contains("First Template"), text);
        assertFalse(text.substring(text.indexOf("Questions done")).contains("will then build"), text);
    }

    /** {@code yaml} as the person's own tpl-agent.yaml, as an earlier run writes it. */
    static void seedTemplate(String yaml) {
        seedTemplate("tpl-agent", yaml);
    }

    /** A computer where init never completed, so the run shows the welcome: an earlier branch of this test completed it. */
    static void neverCompleted() {
        try {
            Files.deleteIfExists(dev.incusspawn.Environment.initCompleteMarker());
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** A template of the person's own, which a branch's cleanup removes: {@link #forgetTemplates}. */
    static void seedTemplate(String name, String yaml) {
        try {
            var dir = dev.incusspawn.config.ImageDef.userImagesDir();
            java.nio.file.Files.createDirectories(dir);
            java.nio.file.Files.writeString(dir.resolve(name + ".yaml"), yaml);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    static void seed(String yaml) {
        try {
            IsolatedHome.seed(yaml);
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** {@code branch} run from its first question to the end of the run, as the terminal shows it. */
    static String transcript(Branch branch) throws Exception {
        Files.deleteIfExists(dev.incusspawn.Environment.configDir().resolve("vscode-profile"));
        var bytes = new ByteArrayOutputStream();
        var out = new PrintStream(bytes, true, StandardCharsets.UTF_8);
        var init = new Init();
        var host = new Host();
        branch.host().accept(init);
        branch.credentials().accept(host);
        init.credentials = host;
        var echoing = new Echoing(branch.answers(), out);
        init.prompts = new Prompts() {
            boolean atWelcome;
            boolean atMemory;
            @Override public String readLine() {
                // Every branch presses Enter at the welcome's pause: no script lists it
                if (atWelcome) {
                    atWelcome = false;
                    out.println(init.atWelcome + "⏎");
                    return init.atWelcome;
                }
                // And Enter at the Mac's memory question, which accepts the size shown
                if (atMemory) {
                    atMemory = false;
                    var typed = init.memoryTyped.isEmpty() ? "" : init.memoryTyped.poll();
                    out.println(typed + "⏎");
                    return typed;
                }
                return echoing.readLine();
            }
            @Override public char[] readPassword() { return echoing.readPassword(); }
            @Override public void show(dev.incusspawn.util.TerminalText question) {
                atWelcome = question.text().equals(InitCommand.BEGIN_PROMPT);
                atMemory = question.text().startsWith("Memory [");
                branch.answers().show(question);
            }
            @Override public void say(dev.incusspawn.util.TerminalText line) { branch.answers().say(line); }
        };
        try (var ansi = ForcedAnsi.on(); var bound = BuildOutput.bind(TerminalOutput.to(out, out))) {
            // The branch's platform in its words, whatever OS the test runs on: the role stays this OS's
            dev.incusspawn.Platform.wordedAs(branch.macOs(), () -> run(branch, init, out));
        } catch (Exception | AssertionError e) {
            out.println("⟪the run threw: " + e + "⟫");
        } finally {
            dev.incusspawn.util.Privilege.allow();
            if (init.root != null) dev.incusspawn.FileTrees.deleteQuietly(init.root);
            if (init.realSetup) {
                // A test may read one branch before the test that writes them all made the directory
                Files.createDirectories(OUT);
                Files.write(OUT.resolve(branch.name() + ".host-commands.txt"), init.hostCommands);
            }
        }
        out.flush();
        return drawn(bytes.toString(StandardCharsets.UTF_8));
    }

    private static Void run(Branch branch, Init init, PrintStream out) throws Exception {
        out.println("⟪" + branch.about() + (branch.macOs() ? ", on a Mac" : ", on Linux") + "⟫");
        if (init.realSetup) prepareHost(init);
        init.screen = out;
        init.macOs = branch.macOs();
        if (init.wholeRun) {
            init.noSudo = !branch.macOs() && init.noSudoRun;
            init.runFirstRun(branch.macOs());
        } else {
            init.printFirstRunIntro(branch.macOs());
            init.waitToBegin();
            init.askFirstRunQuestions();
            init.printQuestionsDone(branch.macOs());
            out.println();
            out.println("⟪the host's setup runs here⟫");
            init.finishFirstRun(branch.macOs(), branch.servicesInstalled(), init.continuation);
        }
        return null;
    }

    /**
     * The host of a run whose setup steps are the real ones: its files under a directory of the
     * test's, Incus a {@link FakeIncusDaemon} unless the run gave one, downloads answered offline.
     */
    static void prepareHost(Init init) throws Exception {
        // Every host command goes through the test's seams: one that escapes them and elevates fails the run
        dev.incusspawn.util.Privilege.forbid();
        init.root = Files.createTempDirectory("init-transcript-host");
        // A clean state: no certificate or SSH key an earlier branch made, and the user IDs a fresh Fedora gives
        dev.incusspawn.FileTrees.deleteQuietly(IsolatedHome.configFile().getParent());
        Files.createDirectories(init.root.resolve("etc"));
        for (var file : List.of("etc/subuid", "etc/subgid")) Files.writeString(init.root.resolve(file), "jdoe:524288:65536\n");
        // And what a fresh Fedora has that the setup looks at: NetworkManager's settings, and KSM off
        Files.createDirectories(init.root.resolve("etc/NetworkManager/conf.d"));
        Files.createDirectories(init.root.resolve("sys/kernel/mm/ksm"));
        Files.writeString(init.root.resolve("sys/kernel/mm/ksm/run"), "0\n");
        if (init.userNamespacesRestricted) {
            var restriction = init.root.resolve(HostSetup.USERNS_RESTRICTION.substring(1));
            Files.createDirectories(restriction.getParent());
            Files.writeString(restriction, "1\n");
        }
        if (init.daemon == null) init.daemon = new FakeIncusDaemon().pool("default", "btrfs")
                .network("incusbr0", Map.of("ipv4.address", "10.1.2.1/24"));
        // The guest answers the build's readiness probe, and every other command with nothing
        init.daemon.servesExecs().execOutput("echo ready", "ready\n");
        init.incus = init.daemon.client();
        init.downloads = new dev.incusspawn.tool.OfflineDownloads(init.root.resolve("downloads"));
    }

    /** What a terminal draws of {@code text}: no colour, an OSC 8 link as its label, a carriage return's last write. */
    static String drawn(String text) {
        var lines = new ArrayList<String>();
        for (var line : OSC.matcher(text).replaceAll("").split("\n", -1)) {
            var cr = line.lastIndexOf('\r');
            var shown = cr >= 0 && cr < line.length() - 1 ? line.substring(cr + 1) : line.replace("\r", "");
            lines.add(CSI.matcher(shown).replaceAll("").stripTrailing());
        }
        return String.join("\n", lines);
    }
}
