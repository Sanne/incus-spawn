package dev.incusspawn.command;

import dev.incusspawn.ClientLog;
import dev.incusspawn.Environment;
import dev.incusspawn.OwnDirectory;
import dev.incusspawn.proxy.HostRouteSecret;
import dev.incusspawn.config.AccountWarnings;
import dev.incusspawn.config.CredentialCheck;
import dev.incusspawn.config.HostResourceSetup;
import dev.incusspawn.config.AccountResolver;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.McpConfig;
import dev.incusspawn.config.McpScope;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.BridgeSubnetCheck;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.FirewallDetector.DetectionResult;
import dev.incusspawn.incus.FirewallDetector;
import dev.incusspawn.lifecycle.InstanceNetwork;
import dev.incusspawn.incus.BridgeAddress;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.incus.ResourceLimits;
import dev.incusspawn.proxy.CertificateAuthority;
import dev.incusspawn.proxy.McpClientRegistration;
import dev.incusspawn.ssh.SshKeyManager;
import dev.incusspawn.proxy.ProxyConfig;
import dev.incusspawn.proxy.ProxyService;
import dev.incusspawn.tool.BackgroundDownloads;
import dev.incusspawn.tool.DownloadCache;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tool.ToolSetup;
import dev.incusspawn.tool.VscodeProfile;
import dev.incusspawn.RuntimeServices;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.HostLock;
import dev.incusspawn.util.MemorySize;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.Subprocess;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.vm.VmManager;
import dev.incusspawn.Platform;
import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.util.HostPath;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Argument;
import org.aesh.command.option.Option;
import org.aesh.command.option.OptionList;
import dev.incusspawn.util.Privilege;

import java.io.IOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static dev.incusspawn.util.BuildOutput.BOLD;
import static dev.incusspawn.util.BuildOutput.CYAN;
import static dev.incusspawn.util.BuildOutput.DIM;
import static dev.incusspawn.util.BuildOutput.GREEN;
import static dev.incusspawn.util.BuildOutput.YELLOW;
import static dev.incusspawn.util.BuildOutput.stripAnsi;
import static dev.incusspawn.command.CredentialSetup.readInput;
import static dev.incusspawn.util.TerminalText.concat;
import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;
import static dev.incusspawn.util.TerminalText.literal;

@CommandDefinition(
        name = "init",
        description = "Set up isx on the host, or check and repair the setup",
        generateHelp = true
)
public class InitCommand extends BaseCommand {
    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    // The answers to init's questions that are not secrets, for a run with no terminal (#2075).
    // There is no option, variable or stdin path for a secret: a credential is the person's step.
    @OptionList(name = "search-path",
            description = "Add these directories to the template search paths, without asking (comma-separated)")
    List<String> searchPathAnswers;

    @OptionList(name = "code-dir",
            description = "Add these directories to the code directories, without asking (comma-separated)")
    List<String> codeDirAnswers;

    @Option(name = "fork-templates", hasValue = false,
            description = "Fork Sanne/incus-spawn-templates with gh if you do not have a copy, then clone it and add it, without asking")
    boolean forkTemplates;

    @Option(name = "service", hasValue = false,
            description = "Install the proxy (on macOS, the VM and the proxy) as a service, without asking")
    boolean service;

    @Option(name = "no-service", hasValue = false, description = "Do not install the services, and do not ask")
    boolean noService;

    @Option(name = AgentGitIdentityStep.FLAG, hasValue = false,
            description = "Let agents that lack a GitHub account commit under the host's Git name and email, without asking")
    boolean gitIdentityFromHost;

    @Option(name = "no-sudo", hasValue = false,
            description = "Do not run anything as root: write the steps that need root as a script, for you to run before you run init again")
    boolean noSudo;

    @Option(name = "plan", hasValue = false,
            description = "Say what init would change on the host and who must do each step, without changing anything")
    boolean plan;

    @Argument(description = "Run one step alone: agent, credentials, search-paths, code-directories or mcp")
    String only;

    // Output for scripts (#1036): see OutputFormat for what plain and json promise.
    @Option(name = "format", completer = Completers.Format.class,
            description = "The output format: table (default), plain or json; without --plan, plain and json end the run with a summary")
    String format;

    IncusClient incus;

    static final int BOX_WIDTH = 74;
    private static final String BORDER_H = "─".repeat(BOX_WIDTH);

    // Methods, not constants: whether to style is known only at run time, and a static final
    // would be decided when the native image is built.
    private static TerminalText topBorder() { return TerminalText.styled(CYAN, line("╭" + BORDER_H + "╮")); }
    private static TerminalText bottomBorder() { return TerminalText.styled(CYAN, line("╰" + BORDER_H + "╯")); }

    /** A top border that carries {@code title}: {@code ╭─ Welcome to isx ───╮}. */
    private static TerminalText topBorder(String title) {
        return concat(TerminalText.styled(CYAN, literal("╭─ ")), TerminalText.styled(BOLD, line(title)),
                TerminalText.styled(CYAN, line(" " + "─".repeat(BOX_WIDTH - title.length() - 3) + "╮")));
    }

    /**
     * The {@code purpose} of each step {@code isx init --plan} lists, as its hint read before
     * the hints were reworded for people (#2542): output a script reads is a contract.
     */
    private static final Map<String, String> PURPOSES = Map.ofEntries(
            Map.entry("dependencies", "The commands init and isx need on the host: openssl, ssh-keygen and btrfs, installed with the package manager."),
            Map.entry("dns", "Configures the Incus bridge network so that containers resolve intercepted domains (GitHub, Anthropic, etc.) to the proxy gateway. This lets the MITM proxy transparently inject credentials into HTTPS requests without containers needing any special network configuration."),
            Map.entry("search-paths", "Local directories where isx looks for custom image and tool definitions. Definitions found here can extend or override the built-in templates. Each directory should contain images/ and/or tools/ subdirectories with YAML files."),
            Map.entry("code-directories", "Directories on your host containing git repositories (e.g. ~/code). Enables fast reference clones inside containers and automatic git remote management — repos cloned from these paths get a remote named after the instance, to push and pull directly between container and host without round-tripping through GitHub. Your host files are never directly exposed to containers."),
            Map.entry("mcp", "Lets an agent on this machine (Claude Code or another MCP client) use isx itself: create instances from templates you approve here, run commands in them, and hand tasks to the Claude Code, Codex, Pi, opencode or Antigravity CLI inside them. Agents can never approve templates themselves."),
            Map.entry("proxy-service", "The MITM proxy intercepts HTTPS traffic from containers and injects real credentials (API keys, tokens) so that containers only ever hold placeholder values. Installing it as a systemd service means it starts automatically on boot — otherwise you'll need to run 'isx proxy start' before launching containers."),
            Map.entry("macos-services", "Installs the Incus VM and MITM proxy as macOS launch agents so they start automatically on login and survive reboots. Without this you'll need to manually run 'isx vm start' and 'isx proxy start' before launching containers."),
            Map.entry("ca", "Generates a custom Certificate Authority for the MITM proxy. Containers trust this CA so the proxy can intercept HTTPS and inject credentials transparently."),
            Map.entry("ssh-key", "Generates a dedicated SSH key pair used only by isx to connect to containers. This is separate from your personal SSH keys and won't interfere with them. Your ~/.ssh/config is updated automatically."),
            Map.entry("git-remote-helper", "Puts the git-remote-isx helper beside a JVM install of isx, so git can reach instances as remotes."),
            Map.entry("vm", "Incus runs in a small Linux VM on macOS: init downloads its appliance when it is missing and starts it."),
            Map.entry("podman", "Lets instances run containers of their own (podman, Docker, Testcontainers) on a Linux host whose AppArmor restricts user namespaces, as Ubuntu's does. Lifting the restriction applies to every program on the host, so this step asks first."));

    /** Each of {@code wrapped}, lines a wrap made, as one line that cannot drive a terminal. */
    private static TerminalText[] eachLine(List<String> wrapped) {
        return wrapped.stream().map(TerminalText::line).toArray(TerminalText[]::new);
    }

    /** A step's hint, broken into lines that fit under its header. */
    private static String[] hint(String text) {
        return Lines.wrap(text).toArray(String[]::new);
    }

    /**
     * A warning's details: {@code prose} wrapped to the frame's step width, then {@code whole}, a
     * line each, every line as {@link TerminalText#lines} makes it.
     */
    private static TerminalText[] fitted(String prose, String... whole) {
        var lines = new java.util.ArrayList<>(Lines.wrap(prose, Lines.WIDTH - 2));
        lines.addAll(List.of(whole));
        return TerminalText.each(lines.toArray(String[]::new));
    }

    /**
     * How many times the DNS step writes the overrides. Incus applies a bridge's raw.dnsmasq by
     * restarting its dnsmasq, giving the old one 100ms to let go of its sockets and the new one
     * 500ms to stay up; on a busy host that can miss, and Incus then reverts the whole update, so
     * writing again starts from where the first try did. The likely cause of a one-off init
     * failure on CI (#1376); a refusal that persists still fails.
     */
    static final int BRIDGE_DNS_ATTEMPTS = 3;

    private Object host;
    private int totalSteps;
    /** Whether {@link #totalSteps} is final: until Credential Setup, the credentials chosen may still add to it. */
    private boolean totalKnown = true;
    private int currentStep;
    // Not final: a flow test hands in one whose network and host calls are its own
    CredentialSetup credentials = new CredentialSetup();

    private static TerminalText pad(TerminalText s, int width) {
        int vlen = stripAnsi(s.text()).length();
        if (vlen >= width) return s;
        return concat(s, line(" ".repeat(width - vlen)));
    }

    /** {@code content} between the frame's borders, padded to what the terminal draws of it. */
    static TerminalText boxLine(TerminalText content) {
        return concat(TerminalText.styled(CYAN, literal("│")), pad(content, BOX_WIDTH), TerminalText.styled(CYAN, literal("│")));
    }

    /** {@code content}, a line of the box's own text at the box's indent, between the frame's borders. */
    static TerminalText boxLine(String content) {
        return boxLine(line(content));
    }

    /** An empty line of the box. */
    private static TerminalText boxLine() {
        return boxLine(literal(""));
    }

    /** A frame of init's own: laid out here, drawn as given. */
    private static void frame(List<TerminalText> lines) {
        BuildOutput.frame(lines.toArray(TerminalText[]::new));
    }

    private static void printBanner(String title, String subtitle, String info) {
        var out = new ArrayList<TerminalText>();
        out.add(literal(""));
        out.add(topBorder());
        out.add(boxLine());
        out.add(boxLine(concat(literal("   "), TerminalText.styled(BOLD, line(title)))));
        out.add(boxLine("   " + subtitle));
        if (info != null) {
            out.add(boxLine());
            out.add(boxLine(concat(literal("   "), TerminalText.styled(DIM, line(info)))));
        }
        out.add(boxLine());
        out.add(bottomBorder());
        out.add(literal(""));
        frame(out);
    }

    /** The banner's last line under {@code --no-sudo}: the steps that need root are the person's script (#2074). */
    static final String NO_SUDO_INFO = "Nothing runs as root here: your script did that.";

    /**
     * Init re-runs safely on a configured host, so a re-run must not read as a fresh setup that
     * forgot the existing configuration (#1119). Any marker counts, not only a current one
     * ({@link Environment#hasBeenInitialized()}): re-running init after an upgrade is the common case.
     *
     * @param fresh what the banner's last line says on a computer init never set up, or null for none
     * @param again what it says on one init set up before, or null for none
     */
    static void printSetupBanner(String fresh, String again) {
        var configured = isConfigured();
        var computer = Platform.thisComputer();
        printBanner("isx init",
                configured ? "Checks the setup of " + computer + ", and repairs it"
                        : "Sets up " + computer + " to run isx instances",
                configured ? again : fresh);
    }

    /** Whether init ran here before, by any marker or a config file: a re-run, not a first one. */
    static boolean isConfigured() {
        return Files.exists(Environment.initCompleteMarker())
                || Files.exists(Environment.configDir().resolve("config.yaml"));
    }

    /** A line of a step's hint, under its bar. */
    private static TerminalText hintLine(String text) {
        return concat(TerminalText.styled(CYAN, literal("  ┃ ")), TerminalText.styled(DIM, line(text)));
    }

    void startStep(String title, String... hintLines) {
        currentStep++;
        // The number once, in [n/m] (#2528)
        String left = "  " + title;
        String right = "[" + currentStep + "/" + totalSteps + (totalKnown ? "" : "+") + "] ";
        int gap = BOX_WIDTH - left.length() - right.length();

        var out = new ArrayList<TerminalText>();
        out.add(literal(""));
        out.add(topBorder());
        // The first run's recap: what was answered so far, above the question this header opens
        for (var answered : recap) out.add(boxLine(TerminalText.styled(DIM, line(recapLine(answered)))));
        if (!recap.isEmpty()) out.add(boxLine());
        out.add(concat(TerminalText.styled(CYAN, literal("│")), TerminalText.styled(BOLD, line(left)),
                line(" ".repeat(Math.max(1, gap))), TerminalText.styled(DIM, line(right)), TerminalText.styled(CYAN, literal("│"))));
        out.add(bottomBorder());

        if (hintLines.length > 0) {
            for (var hintLine : hintLines) out.add(hintLine(hintLine));
            out.add(literal(""));
        }
        frame(out);
    }

    /**
     * A question of the first run that is answered, for the recap in the next headers (#2528):
     * by its third question a person has scrolled past a token guide and another program's
     * output, and a bare {@code [3/3]} does not say what was decided.
     *
     * @param question what was asked, in two or three words
     * @param answer   what the person chose, or that they left it for later
     * @param mark     whether it was answered, answered with an account saved unchecked, or left for later
     */
    record Answered(String question, String answer, Mark mark) {}

    /**
     * The recap's mark for an answer: a tick only for one whose account, if it saved one, a check
     * verified (#2565, #2587). Each is a glyph that reads the same with no colour.
     */
    enum Mark {
        DONE("\u2713"),
        /** An account saved without a check that passed: its check could not run, or the tool declares none. */
        UNCHECKED("\u26a0"),
        LATER("-");

        final String glyph;

        Mark(String glyph) {
            this.glyph = glyph;
        }
    }

    /** The first run's answers so far, in the order asked; empty outside its questions, so no other header shows one. */
    private final List<Answered> recap = new ArrayList<>();

    /** The widest question of a recap, "Coding agent", and the gap after it. */
    private static final int RECAP_QUESTION = 15;

    /**
     * One recap line as the box holds it: its {@link Mark}, the question in a column and the
     * answer after it, cut to the box when a login or a name is long. The answer is the person's
     * or an account's text, so it is shown through {@code oneLine}.
     */
    static String recapLine(Answered answered) {
        var line = "  " + answered.mark().glyph + " "
                + String.format("%-" + RECAP_QUESTION + "s", answered.question())
                + OutputFormat.oneLine(answered.answer());
        var room = BOX_WIDTH - 2;
        return line.length() <= room ? line : line.substring(0, room - 3) + "...";
    }

    /**
     * The steps that ask the person nothing on the usual path, which a run shows as one block (#2406):
     * the lines the step itself prints as it works and completes (each says what it did), with no
     * header and no hint. Incus Installation, User Namespace Mappings and Storage & Network still ask
     * for a confirmation when they find Incus missing, an unexpected subid entry or no CoW pool: the
     * question then shows the step's header and hint first ({@link #prompts}). The two service steps
     * are not here, since each always asks whether to install.
     */
    static final Set<String> PLUMBING = Set.of("incus", "subids", "storage-network", "firewall", "mitm-proxy",
            "ca", "ssh-key", "dns");

    static boolean isPlumbing(InitStep step) {
        return PLUMBING.contains(step.id());
    }

    private static long numbered(List<InitStep> steps) {
        return steps.stream().filter(s -> !isPlumbing(s)).count();
    }

    /** The open block of plumbing steps, if the last step run was one. */
    private Output.Group plumbingBlock;
    /**
     * Whether a block of plumbing steps was opened in this run, under its header, and no plumbing
     * step's question has broken it since ({@link #announce}).
     */
    private boolean plumbingShown;
    /**
     * Whether a plumbing step's question broke the block in this run ({@link #announce}): a
     * continuation under sg then opens it again under its header, as a first process does.
     */
    private boolean plumbingBroken;

    private void closePlumbingBlock() {
        if (plumbingBlock == null) return;
        plumbingBlock.close();
        plumbingBlock = null;
    }

    /**
     * Shows {@code step}'s header, then runs it.
     * A plumbing step joins the block instead, and prints its hint only if it fails, with its error.
     */
    void begin(InitStep step) throws Exception {
        if (!isPlumbing(step) && !allPlumbing) {
            closePlumbingBlock();
            startStep(step.title(), step.hint());
            step.run().run();
            return;
        }
        // A continuation under sg carries on the block its parent opened, under the parent's header (#2528)
        // A block shown already in this run is carried on without its header: the DNS step, after
        // the questions, prints only when it retries or fails, and a header over nothing read as
        // a second setup that did not happen (#2542)
        if (plumbingBlock == null) plumbingBlock = BuildOutput.group(allPlumbing && continuedInGroup() && !plumbingBroken || plumbingShown
                ? literal("") : format("Installing what isx needs on %s", line(Platform.thisComputer())), literal(""));
        plumbingShown = true;
        unannounced = step;
        try {
            step.run().run();
        } catch (WaitingOnPerson waiting) {
            closePlumbingBlock();
            throw waiting;
        } catch (Exception | Error e) {
            closePlumbingBlock();
            // Its hint, unless the step showed it with a question
            if (unannounced == step) BuildOutput.warn(format("%s failed", line(step.title())), TerminalText.each(step.hint()));
            else BuildOutput.warn(format("%s failed", line(step.title())));
            throw e;
        } finally {
            unannounced = null;
        }
    }

    /** The first run's closing box under {@code title}, then {@code later} under it, at the step indent. */
    private static void printClosing(String title, List<TerminalText> box, List<TerminalText> later) {
        var out = new ArrayList<TerminalText>();
        out.add(literal(""));
        out.add(topBorder(title));
        out.add(boxLine());
        for (var boxed : box) out.add(boxLine(boxed));
        out.add(boxLine());
        out.add(bottomBorder());
        out.add(literal(""));
        for (var after : later) out.add(concat(literal("    "), after));
        out.add(literal(""));
        frame(out);
    }

    private static void printCompletionBox(TerminalText... lines) {
        printCompletionBox(true, lines);
    }

    /**
     * The closing box, with {@link #credentialGapLines} when {@code gaps}: a first run's message
     * names the one account its template lacks itself, and is kept to what a first agent needs.
     */
    private static void printCompletionBox(boolean gaps, TerminalText... lines) {
        var out = new ArrayList<TerminalText>();
        out.add(literal(""));
        out.add(topBorder());
        out.add(boxLine());
        for (var boxed : lines) out.add(boxLine(boxed));
        for (var gap : gaps ? credentialGapLines() : List.<TerminalText>of()) out.add(boxLine(gap));
        out.add(boxLine());
        out.add(bottomBorder());
        out.add(literal(""));
        frame(out);
    }

    /**
     * What the closing box says about each credential a known template needs that is still not
     * configured: init may have skipped one, or failed to verify it, without a word (#1438).
     * Nothing when everything is configured, or when the definitions cannot be read; the build
     * warns again either way.
     */
    private static List<TerminalText> credentialGapLines() {
        try {
            var config = SpawnConfig.load();
            var defs = ImageDef.loadAll(warning -> {});
            // A deprecated template is on its way out; a credential only it needs is not a gap
            var current = defs.values().stream().filter(d -> !d.isDeprecated()).map(ImageDef::getName).toList();
            return credentialGapLines(CredentialCheck.missingByCredential(config, current, defs,
                    new ToolDefLoader(config.getSearchPaths())), defs);
        } catch (RuntimeException e) {
            ClientLog.warn("Missing-credential check skipped: " + e);
            return List.of();
        }
    }

    /**
     * The lines for {@code missing}: each credential, and the templates {@code isx branch} refuses
     * without it. Only the topmost are named, those with no ancestor that needs it too, and the
     * rest are counted, so a credential {@code tpl-dev} needs is not repeated for every template
     * built on it.
     */
    static List<TerminalText> credentialGapLines(Map<CredentialCheck.Missing, List<String>> missing, Map<String, ImageDef> defs) {
        if (missing.isEmpty()) return List.of();
        var lines = new ArrayList<TerminalText>(List.of(literal(""), concat(literal("   "), TerminalText.styled(BOLD + YELLOW, literal("Not configured:")))));
        missing.forEach((credential, templates) -> {
            var topmost = templates.stream()
                    .filter(name -> ImageDef.ancestors(defs.get(name), defs).stream()
                            .noneMatch(ancestor -> templates.contains(ancestor.getName())))
                    .toList();
            var rest = templates.size() - topmost.size();
            var builtOn = rest == 0 ? "" : " and " + rest + (rest == 1 ? " template" : " templates")
                    + " built on " + (topmost.size() == 1 ? "it" : "them");
            var refused = "'isx branch' refuses " + OutputFormat.andList(topmost) + builtOn + ".";
            var bullet = "• ";
            for (var wrapped : OutputFormat.wrap(credential.credential(), BOX_WIDTH - 6)) {
                lines.add(line("   " + bullet + wrapped));
                bullet = "  ";
            }
            for (var wrapped : OutputFormat.wrap(refused, BOX_WIDTH - 6)) lines.add(line("     " + wrapped));
        });
        for (var wrapped : OutputFormat.wrap(CredentialCheck.remedy(missing.keySet()), BOX_WIDTH - 6)) lines.add(line("   " + wrapped));
        return lines;
    }

    /**
     * Check if init has been run. If not, print a warning and auto-launch init.
     * Call this at the top of any command that requires init (build, proxy, TUI, etc.).
     *
     * @return true if init is complete (either already or just ran), false if user aborted
     */
    public static boolean requireInit() {
        if (hasBeenInitialized()) return requireIncusHost();
        // The VM is init's to start: a Mac's first run asks for its memory before that (#3572)

        // The continuation under sg (#1436) carries on from the header its parent printed
        try (var ignored = isContinuation() ? Output.Block.noop() : BuildOutput.header("First-time setup required.", "Running 'isx init'...")) {
            var init = new InitCommand();
            init.automatic = true;
            var result = init.doExecute();
            return result.getResultValue() == 0 && hasBeenInitialized();
        } catch (Exception e) {
            // A missing or blank message would say nothing, and init would fail silently
            BuildOutput.error(lines(failure(e)));
            return false;
        }
    }

    /**
     * Bump this when init gains a new infrastructure step that existing
     * installations need (new dependency, firewall rule, service, etc.).
     * A version mismatch triggers a re-run of init on the next command.
     */
    public static boolean hasBeenInitialized() {
        return Environment.hasBeenInitialized();
    }

    private static void markInitComplete() throws IOException {
        Environment.markInitComplete();
    }

    /**
     * Check that we're running on Linux. Incus is Linux-only, so this tool
     * cannot work on macOS or Windows.
     */
    public static boolean requireLinux() {
        if (!Platform.isLinux()) {
            BuildOutput.error(literal("isx runs only on Linux and macOS."), thisOs(),
                    literal("Incus, which runs the instances, needs a Linux kernel."),
                    literal("Run isx on a Linux host, or in a Linux VM."));
            return false;
        }
        return true;
    }

    /**
     * Ensure an Incus daemon is reachable.
     * On Linux: Incus runs natively.
     * On macOS: auto-start the VM that hosts Incus.
     */
    public static boolean requireIncusHost() {
        if (Platform.isLinux()) {
            return true;
        }
        if (Platform.isMacOS()) {
            return VmManager.ensureRunning();
        }
        BuildOutput.error(literal("isx runs only on Linux and macOS."), thisOs());
        return false;
    }

    /** "This is" the operating system isx runs on, as Java names it. */
    private static TerminalText thisOs() {
        return format("This is %s.", line(System.getProperty("os.name")));
    }

    /** The steps whose question this run skipped, for want of a terminal and of a flag answering it (#2075). */
    final Set<String> skipped = new java.util.LinkedHashSet<>();

    /** The steps whose offer was answered no, typed or by a flag such as {@code --no-service}: nothing is left there. */
    final Set<String> declined = new java.util.LinkedHashSet<>();

    /**
     * The steps whose install or owed restart failed, or {@code mcp} when a failure kept it from asking
     * or saving, which {@link #runOne} exits 1 for, so a re-run's closing box ticks no setup
     * (#2597). A first run's box lists starting the proxy as a step left instead, and does not read it.
     */
    final Set<String> failed = new java.util.LinkedHashSet<>();
    /** An earlier step of this run restarted the service, the firewall's: its answer is still owed (#2619). */
    boolean proxyRestartedEarlier;

    /** The exit of a run that finished with steps left for the person, when a summary was asked for (#2075). */
    static final int EXIT_STEPS_LEFT = 76;

    @Override
    protected CommandResult doExecute() throws Exception {
        var outputFormat = OutputFormat.parse(format);
        if (only != null) {
            if (plan) throw new IllegalArgumentException("--plan reads every step; run it without a step name");
            if (service || noService || noSudo || all || outputFormat != OutputFormat.TABLE) {
                throw new IllegalArgumentException("'isx init " + OutputFormat.oneLine(only) + "' takes only the flags"
                        + " that answer it: --search-path, --code-dir, --fork-templates or --" + AgentGitIdentityStep.FLAG);
            }
            // An unknown name is said as one, not as flags its step would not read
            var foreign = DEFERRED.contains(only) ? flagsNotFor(only) : List.<String>of();
            if (!foreign.isEmpty()) {
                throw new IllegalArgumentException(String.join(", ", foreign)
                        + (foreign.size() == 1 ? " answers a question 'isx init " : " answer questions 'isx init ")
                        + OutputFormat.oneLine(only) + "' does not ask");
            }
            checkAnswers();
            return CommandResult.valueOf(Platform.isMacOS() ? runOneMacOs(only) : runOne(only));
        }
        if (plan) {
            if (all) throw new IllegalArgumentException("--plan already reads every step; run it without --all");
            if (answersGiven()) throw new IllegalArgumentException("--plan only reads; the answers to init's questions go without it");
            return printPlan(outputFormat);
        }
        checkAnswers();
        if (outputFormat == OutputFormat.TABLE) return runInit();
        // A script reads the summary on stdout, so everything on the way there goes to stderr
        var result = withStdoutOnStderr(this::runInit);
        return printSummary(outputFormat, result);
    }

    /**
     * The answer flags given that the step {@code id} does not read, so that none is dropped
     * unsaid: search-paths reads --search-path and --fork-templates, code-directories --code-dir,
     * credentials (followed by the Git identity question) --git-identity-from-host, mcp none.
     */
    List<String> flagsNotFor(String id) {
        var foreign = new ArrayList<String>();
        if (searchPathAnswers != null && !id.equals("search-paths")) foreign.add("--search-path");
        if (forkTemplates && !id.equals("search-paths")) foreign.add("--fork-templates");
        if (codeDirAnswers != null && !id.equals("code-directories")) foreign.add("--code-dir");
        if (gitIdentityFromHost && !id.equals("credentials")) foreign.add("--" + AgentGitIdentityStep.FLAG);
        return foreign;
    }

    private boolean answersGiven() {
        return searchPathAnswers != null || codeDirAnswers != null || forkTemplates || service || noService || gitIdentityFromHost || all;
    }

    /** Refuses answers that contradict each other, or name a directory that is not one, before anything runs. */
    void checkAnswers() {
        if (service && noService) throw new IllegalArgumentException("--service and --no-service contradict each other");
        for (var answers : java.util.Arrays.asList(searchPathAnswers, codeDirAnswers)) {
            if (answers == null) continue;
            for (var dir : answers) {
                // An empty entry would read as the working directory
                if (dir == null || dir.isBlank()) throw new IllegalArgumentException("an empty directory was given");
                if (!Files.isDirectory(Path.of(HostResourceSetup.expandHostTilde(dir)))) {
                    throw new IllegalArgumentException("'" + OutputFormat.oneLine(dir) + "' is not a directory");
                }
            }
        }
    }

    /**
     * The closing summary of a run asked for in a machine format (#2075): each step as
     * {@code isx init --plan} reports it now, in the same fields, then {@code skipped} saying init
     * skipped its question for want of a terminal, and {@code declined} saying the answer was no.
     * A run that finished with steps left for the person (a credential, the MCP approvals, a root
     * step) exits {@link #EXIT_STEPS_LEFT}.
     */
    CommandResult printSummary(OutputFormat outputFormat, CommandResult result) {
        var code = result.getResultValue();
        if (code != 0 && code != EXIT_WAITING_ON_PERSON) return result;
        var entries = planEntries();
        outputFormat.print(BuildOutput.results(), entries.stream().map(e -> summaryRecord(e, skipped.contains(e.step()), declined.contains(e.step()))).toList());
        return code == 0 && leftForThePerson(entries, appliedByScript(), noSudo) ? CommandResult.valueOf(EXIT_STEPS_LEFT) : result;
    }

    /** A step's summary record: the plan's fields, then {@code skipped} and {@code declined}. */
    static Map<String, Object> summaryRecord(InitPlan.Entry entry, boolean skipped, boolean declined) {
        var record = InitPlan.record(entry);
        record.put("skipped", skipped);
        record.put("declined", declined);
        return record;
    }

    /**
     * Whether a step is left that only the person can do: a secret, an approval, or a root change
     * the {@code --no-sudo} script has not recorded as made ({@code applied}). A run with sudo made
     * its root changes itself, so there only one the plan read as still missing is left: one only
     * root can read is not checked, and was written by this run.
     */
    static boolean leftForThePerson(List<InitPlan.Entry> entries, Set<String> applied, boolean noSudo) {
        var root = InitPlan.privileged(entries, applied).stream().filter(p -> noSudo || p.change().checked());
        // A secret or an approval counts while its step is to do; one only offered, as a template
        // the person chose not to approve, is theirs to decline
        return root.findAny().isPresent() || entries.stream().anyMatch(e ->
                e.assessment().state() == InitPlan.State.PENDING && e.assessment().changes().stream()
                        .anyMatch(c -> c.who() == InitPlan.Who.SECRET || c.who() == InitPlan.Who.APPROVAL));
    }

    /** The run itself, in whatever format its summary goes. */
    CommandResult runInit() throws Exception {
        firstRun = isFirstRun();
        rerun = !firstRun && Files.exists(Environment.initCompleteMarker()) && prompts() != null && OutputFormat.parse(format) == OutputFormat.TABLE && !answersGiven();
        // From here this process elevates nothing: every sudo is the script's (#2074)
        if (noSudo) Privilege.forbid();
        // A first run on macOS asks its questions before the VM starts, which can download its appliance
        if (!firstRun && Platform.isMacOS()) sayVmMemory();
        if (!(firstRun && Platform.isMacOS()) && !requireIncusHost()) return CommandResult.valueOf(1);
        ownConfigDirectory(Environment.configDir());
        // On macOS a first run reaches Incus only once its VM runs, after the questions, and a
        // client that failed to connect keeps failing: it is made then, and null until it is
        if (!(firstRun && Platform.isMacOS())) this.incus = RuntimeServices.incus();
        if (Platform.isMacOS()) {
            return firstRun ? runMacOsFirstRun() : doMacOsInit();
        }
        if (!requireLinux()) {
            return CommandResult.valueOf(1);
        }
        var continued = continuedInGroup();
        if (noSudo) {
            var waiting = privilegedStepsLeft();
            if (waiting != null) return waiting;
        }
        if (firstRun) return runLinuxFirstRun();
        return runLinuxAgain(continued);
    }

    /**
     * Linux's run on a computer init set up before, or one without a terminal: the setup, the
     * steps after it, the menu on a re-run at a terminal, and the closing box.
     */
    CommandResult runLinuxAgain(boolean continued) throws Exception {
        if (!continued && noSudo) {
            printSetupBanner(NO_SUDO_INFO, NO_SUDO_INFO);
        } else if (!continued) {
            printSetupBanner("About 3 minutes.", null);

            if (!sudoFirst()) return CommandResult.valueOf(1);

            dependencies().run().run();
        }
        var proxyServiceInstalled = new AtomicBoolean();
        try {
            runLinuxSteps(finalSteps(proxyServiceStep(proxyServiceInstalled)));
        } catch (WaitingOnPerson waiting) {
            return handOver(waiting.changes);
        }

        if (rerun) {
            var profile = wslProfileStep();
            if (profile != null) profile.run().run();
        }
        offerMenu();
        printCompletionBox(linuxClosingSteps(proxyServiceInstalled.get(), continued));
        return CommandResult.SUCCESS;
    }

    /**
     * Makes the config directory before any step writes into it, so no umask makes it
     * group-writable (#2136). One an older isx made so is never repaired, since group write it
     * had may have been used: init says so here rather than leaving it to the first build.
     */
    static void ownConfigDirectory(Path configDir) {
        Path dir;
        Integer uid;
        try {
            dir = OwnDirectory.create(configDir).toRealPath();
            // As the build and the proxy judge it, by the uid this process creates files as, but
            // probed afresh: a cached uid would skip the probe that finds a root-owned directory
            uid = HostRouteSecret.probedUid(dir);
        } catch (AccessDeniedException e) {
            // Denied making it, a parent or the probe in it: name the directory that refused,
            // never the file that could not be made there
            var denied = existingAncestor(e.getFile() == null ? configDir : Path.of(e.getFile()));
            refused(configDir, "isx cannot write to " + denied + ownerOf(denied) + " (chown it to yourself, and chmod u+w it)");
            return;
        } catch (IOException e) {
            // Something else in its place, or a read-only file system: said, as for a refusal,
            // rather than ending init before any step
            refused(configDir, "isx cannot make it: " + e.getMessage());
            return;
        }
        ownConfigDirectory(dir, uid);
    }

    /** ", which belongs to uid N", or nothing where that cannot be read. */
    private static String ownerOf(Path dir) {
        try {
            return ", which belongs to uid " + OwnDirectory.uidOf(dir);
        } catch (IOException | RuntimeException e) {
            return "";
        }
    }

    /** {@code path}, or the nearest directory above it that exists, resolved where it can be. */
    private static Path existingAncestor(Path path) {
        var at = path.toAbsolutePath();
        while (at.getParent() != null && !Files.isDirectory(at)) at = at.getParent();
        try {
            // Real, as the other warnings name the directory: macOS's /var is a link to /private/var
            return at.toRealPath();
        } catch (IOException e) {
            return at;
        }
    }

    /** That {@code dir}, real, is {@code uid}'s and nobody else's to write, else a warning saying why. */
    static void ownConfigDirectory(Path dir, Integer uid) {
        try {
            OwnDirectory.require(dir, uid, uid, "isx");
        } catch (OwnDirectory.NotOwn e) {
            // Someone else's, as an earlier sudo isx init may leave it, or writable by others
            refused(dir, "The credential proof host key " + e.getMessage());
        } catch (IOException e) {
            // Its owner or mode unreadable: said, rather than ending init before any step
            refused(dir, "isx cannot read who may write to it: " + e.getMessage());
        }
    }

    private static void refused(Path dir, String why) {
        BuildOutput.warn(format("Builds and host routes will refuse the secrets in %s", line(dir)), format("%s.", lines(why)),
                literal("Check that nothing in it is someone else's first."));
    }

    /**
     * Says what needs sudo, then has it ask for a password once, before any step: the steps that
     * need root run under it. A re-run says only that sudo may ask, since its cached timestamp
     * may ask nothing; a first run's refusal says the setup of this computer did not start. False, said why, when sudo refused.
     */
    boolean sudoFirst() {
        if (firstRun) {
            Lines.step("isx asks for your sudo password now. It installs packages,"
                    + " and configures the firewall and the user IDs of instances.");
        } else {
            BuildOutput.step("Some steps run with sudo, which may ask for your password:");
            BuildOutput.step("packages, the firewall and the user IDs of instances.");
        }
        if (validateSudo() == 0) return true;
        BuildOutput.error(literal("sudo refused, so isx init stopped."),
                firstRun ? format("It did not set up %s.", line(Platform.thisComputer())) : literal("It had not started its steps."),
                literal("Run it again as a user who may use sudo."),
                literal("Or run '" + NO_SUDO_COMMAND + "', which writes the steps"),
                literal("that need root as a script for an administrator."));
        return false;
    }

    /** On macOS, starts the VM that runs Incus and takes this init's client to it; whether it runs. Tests answer it. */
    boolean startIncusVm() {
        if (!requireIncusHost()) return false;
        this.incus = RuntimeServices.incus();
        return true;
    }

    /** Asks sudo for the password at the terminal, its exit code; tests answer it. */
    int validateSudo() {
        return runHost("sudo", "-v");
    }

    /** Whether this run is {@code --no-sudo}: the privileged steps are the person's script (#2074). */
    boolean noSudo() {
        return noSudo;
    }

    /** The exit of {@code --no-sudo} while the person's script has not run: try again once it has (EX_TEMPFAIL). */
    static final int EXIT_WAITING_ON_PERSON = 75;

    /** The command a person runs again once the script ran. */
    static final String NO_SUDO_COMMAND = "isx init --no-sudo";

    /**
     * Under {@code --no-sudo}, the privileged steps the plan finds left (#2074): none, and init
     * carries on (null), or a script holding them for the person, and the exit that says so.
     * A change the script recorded as made but that is still not in effect is reported, not
     * scripted again: running the same lines again would not change it.
     */
    CommandResult privilegedStepsLeft() throws IOException {
        // Always the Linux steps, never the host platform's: init calls this on Linux alone (macOS
        // init needs no administrator), so a test on any host plans what a Linux run would
        var entries = planEntries(planSteps(false));
        var applied = appliedByScript();
        var privileged = InitPlan.privileged(entries, applied);
        // A step with a change the record lacks is scripted whole: its restart or reload, made by
        // an earlier script, applies this change too
        var unrecorded = privileged.stream().filter(p -> !InitPlan.made(p.change(), applied))
                .map(InitPlan.Privileged::entry).collect(Collectors.toSet());
        var left = new ArrayList<InitPlan.Privileged>();
        for (var p : privileged) {
            if (InitPlan.made(p.change(), applied) && !unrecorded.contains(p.entry())) {
                BuildOutput.warn(format("The script ran, but this is still not in effect: %s.", line(p.change().what())),
                        literal("isx init carries on; check it, and make it by hand if it is still missing."));
            } else {
                left.add(p);
            }
        }
        // A kept bridge move made by the script is forgotten; one not yet made is in the plan's MITM step
        host().forgetMadeBridgeMove();
        if (left.isEmpty()) {
            var script = Environment.privilegedInitScript();
            // Nothing is left for root: a script still lying there would only be handed over again
            try {
                if (HostFile.delete(script).insideOwnDirectory().ifPresent()) {
                    BuildOutput.note(format("The root script's work is done, so it was removed: %s", line(script)));
                }
            } catch (IOException e) {
                // Tidying up only: init carries on, as it would with the script gone
                BuildOutput.warn(literal("isx could not remove the root script."),
                        fitted("Its work is done. " + failure(e) + ".", "Remove it yourself: " + script));
            }
            return null;
        }
        return handOver(left);
    }

    /**
     * Thrown by a step under {@code --no-sudo} that finds, as it runs, root work only the person
     * can do: the bridge it moved needs its redirect moved too (#2118). The run hands it over as
     * a script, exit {@link #EXIT_WAITING_ON_PERSON}, rather than finishing on a proxy containers cannot reach.
     */
    static final class WaitingOnPerson extends RuntimeException {
        final transient List<InitPlan.Privileged> changes;

        WaitingOnPerson(List<InitPlan.Privileged> changes) {
            super("root work is left for the person");
            this.changes = List.copyOf(changes);
        }
    }

    /**
     * Hands {@code left} to the person: as one script with the exit that waits on them, or, when
     * one of them cannot be written as a script, as an error naming it.
     */
    CommandResult handOver(List<InitPlan.Privileged> left) throws IOException {
        var manual = left.stream().filter(p -> p.change().script().isEmpty()).map(p -> p.change().what()).toList();
        if (!manual.isEmpty()) {
            var details = new ArrayList<>(manual.stream().map(TerminalText::line).toList());
            details.add(literal(manual.size() == 1 ? "Do it yourself, then run '" + NO_SUDO_COMMAND + "' again."
                    : "Do them yourself, then run '" + NO_SUDO_COMMAND + "' again."));
            BuildOutput.error(literal(manual.size() == 1 ? "isx init --no-sudo cannot write this step as a script:"
                    : "isx init --no-sudo cannot write these steps as a script:"), details.toArray(TerminalText[]::new));
            return CommandResult.valueOf(1);
        }
        var script = Environment.privilegedInitScript();
        Files.createDirectories(script.getParent());
        // Root runs it: durable, so a power loss never leaves a script cut off mid-command
        HostFile.at(script).durable().notFollowingLinks().readable().replace(InitPlan.script(left, NO_SUDO_COMMAND));
        try (var group = BuildOutput.group("isx init --no-sudo runs nothing as root. These steps need root", null)) {
            InitPlan.Entry step = null;
            for (var p : left) {
                if (p.entry() != step) {
                    step = p.entry();
                    BuildOutput.step(line(step.title()));
                }
                BuildOutput.stepNote(line(p.change().what()));
            }
        }
        BuildOutput.step(format("They are written as a script, with a comment for each step: %s", line(script)));
        BuildOutput.step("Read it, then run it as root:");
        BuildOutput.stepNote(format("sudo sh %s", line(script)));
        BuildOutput.step("Then run '" + NO_SUDO_COMMAND + "' again to finish.");
        return CommandResult.valueOf(EXIT_WAITING_ON_PERSON);
    }

    /** The keys the script recorded in {@link InitPlan#APPLIED_RECORD} as it ran; none before it ran. */
    Set<String> appliedByScript() {
        try {
            return Set.copyOf(Files.readAllLines(hostFile(InitPlan.APPLIED_RECORD)).stream()
                    .map(String::strip).filter(l -> !l.isEmpty()).toList());
        } catch (IOException e) {
            return Set.of();
        }
    }

    /**
     * The Linux steps, then {@code finish}. A continuation under {@code sg} starts after Incus
     * Installation, which the process that started it ran.
     */
    void runLinuxSteps(List<InitStep> finish) throws Exception {
        runSteps(linuxSetup(), finish, continuedInGroup() ? 1 : 0);
    }

    /** The Linux steps before Credential Setup, in order. */
    List<InitStep> linuxSetup() {
        var host = host();
        // A first run shows a step's header and hint only when the step asks: in its own words (#2528)
        var first = firstRun;
        return List.of(
                new InitStep("incus", first ? "Incus" : "Incus Installation", first ? HostSetup.INCUS_FIRST_RUN : HostSetup.INCUS_HINT,
                        this::installIncus, host::planIncusInstallation, first ? HostSetup.INCUS_FIRST_RUN_PURPOSE : HostSetup.INCUS_PURPOSE),
                new InitStep("subids", first ? "User Mappings" : "User Namespace Mappings", first ? HostSetup.SUBID_FIRST_RUN : HostSetup.SUBID_HINT,
                        host::configureSubuidSubgid, host::planSubids, first ? HostSetup.SUBID_FIRST_RUN_PURPOSE : HostSetup.SUBID_PURPOSE),
                new InitStep("storage-network", "Storage & Network", first ? HostSetup.STORAGE_FIRST_RUN : HostSetup.STORAGE_HINT,
                        host::initializeIncus, host::planStorageAndNetwork, first ? HostSetup.STORAGE_FIRST_RUN_PURPOSE : HostSetup.STORAGE_PURPOSE),
                new InitStep("firewall", first ? "Firewall" : "Firewall Configuration", first ? HostSetup.FIREWALL_FIRST_RUN : HostSetup.FIREWALL_HINT,
                        host::configureFirewall, host::planFirewall, first ? HostSetup.FIREWALL_FIRST_RUN_PURPOSE : HostSetup.FIREWALL_PURPOSE),
                new InitStep("mitm-proxy", first ? "The isx Proxy" : "MITM Authentication Proxy", first ? HostSetup.MITM_FIRST_RUN : HostSetup.MITM_HINT,
                        host::configureMitmProxy, host::planMitmProxy, first ? HostSetup.MITM_FIRST_RUN_PURPOSE : HostSetup.MITM_PURPOSE),
                sshKeyPair());
    }

    /** What Linux init installs before its numbered steps, with no header of its own. */
    InitStep dependencies() {
        var host = host();
        return new InitStep("dependencies", "Dependencies", hint("isx needs openssl, ssh-keygen and btrfs on "
                + Platform.thisComputer() + ", and installs those missing with its package manager."),
                host::installDependencies, host::planDependencies, PURPOSES.get("dependencies"));
    }

    /**
     * Set in the environment of the init that {@link #installIncus} continues under {@code sg}:
     * the process that started it ran the banner and Incus Installation.
     */
    static final String CONTINUED_ENV = "ISX_INIT_CONTINUED";

    /** The closing box's last lines in a continued init: the session that started it still lacks the group. */
    static List<TerminalText> groupPending() {
        return List.of(literal(""),
                literal("   Your incus-admin group is active once you log in again."),
                literal("   Until then, run 'newgrp incus-admin' in each terminal."));
    }

    boolean continuedInGroup() {
        return isContinuation();
    }

    private static boolean isContinuation() {
        return System.getenv(CONTINUED_ENV) != null;
    }

    /**
     * Incus Installation, which adds the user to {@code incus-admin}. A process only gets its
     * groups at login, so when this one still cannot reach Incus, the rest of init runs under
     * {@code sg incus-admin} and this process exits with it, rather than stopping at Storage &
     * Network to ask for a new login (#1436). Without {@code sg} (Arch-family distros removed it)
     * that step still asks.
     */
    private void installIncus() {
        // Under --no-sudo the script installed it, which the plan confirmed before the steps ran
        if (noSudo()) BuildOutput.note(HostSetup.doneByScript("installed Incus"));
        else host().checkIncusInstalled();
        continueInGroup();
    }

    /** Runs the rest of this command under {@code sg} if {@link #groupContinuation} says to, and exits with it. */
    void continueInGroup() {
        var continuation = groupContinuation();
        if (continuation == null) return;
        BuildOutput.step("Continuing in the incus-admin group, through sg");
        var exitCode = runContinuation(continuation);
        if (exitCode >= 0) exit(exitCode);
    }

    /**
     * The command that runs this one again in the {@code incus-admin} group, or null when it is
     * not needed or cannot help: this process reaches Incus, or is itself the continuation, or the
     * user is not in the group, or {@code sg} is missing. The command line is this process's own,
     * so {@code isx build}'s first-time init carries on into the build.
     */
    List<String> groupContinuation() {
        if (continuedInGroup()) return null;
        var connectivity = incusConnectivity();
        if (connectivity == null || !connectivity.contains("permission denied")) return null;
        var configured = List.of(WHITESPACE.split(captureOutput("id", "-nG", System.getProperty("user.name"))));
        if (!configured.contains("incus-admin") || !hasSg()) return null;
        return GroupContinuation.sgCommand(ownCommandLine(), captureOutput("id", "-gn"));
    }

    /**
     * A fresh probe of the socket, never through {@link IncusClient}'s connection: that one keeps
     * a failed connect for the rest of the process, so a daemon still starting after Incus
     * Installation would decide Storage & Network's own check.
     */
    String incusConnectivity() {
        return IncusClient.diagnoseSocket();
    }

    boolean hasSg() {
        return commandExists("sg");
    }

    /** This process's argv, from {@code /proc}: the native binary, or {@code java} and its arguments. */
    List<String> ownCommandLine() {
        return new GroupContinuation().ownCommandLine();
    }

    /**
     * Runs {@code command} on this terminal, marked as the continuation, and returns its exit
     * code, or -1 when it could not start, which leaves the rest of init to this process.
     */
    int runContinuation(List<String> command) {
        BuildOutput.releaseTerminal();
        // A signal to this process alone must not leave the continuation running on the terminal, as for any command (#2167)
        var ready = GroupContinuation.continuation(command, CONTINUED_ENV);
        if (answers != null) ready.env(ANSWERS_ENV, answers.encode());
        return switch (ready.run()) {
            case Subprocess.Outcome.Exited exited -> exited.code();
            case Subprocess.Outcome.FailedToStart f -> {
                BuildOutput.warn(format("Could not continue through sg: %s", lines(failure(f.cause()))));
                yield -1;
            }
            // Interrupted, its flag set again
            case Subprocess.Outcome.Interrupted _, Subprocess.Outcome.Cancelled _, Subprocess.Outcome.TimedOut _ -> 1;
        };
    }

    void exit(int exitCode) {
        System.exit(exitCode);
    }

    CommandResult doMacOsInit() throws Exception {
        printSetupBanner("About 2 minutes.", null);
        var servicesInstalled = new AtomicBoolean();

        runSteps(macOsSetup(), macOsFinalSteps(macOsServicesStep(servicesInstalled)));
        offerMacOsMenu();

        printCompletionBox(macOsClosingSteps(servicesInstalled.get()));
        return CommandResult.SUCCESS;
    }

    /**
     * What Linux's closing box says of the proxy service: a skipped question names the run that
     * installs it, with {@code --no-sudo} when this run had it, since a re-run without it asks sudo
     * for a password no terminal can type.
     */
    Services linuxServices(boolean installed) {
        if (installed) return Services.INSTALLED;
        if (!skipped.contains("proxy-service")) return Services.START_PROXY;
        return noSudo ? Services.INSTALL_PROXY_NO_SUDO : Services.INSTALL_PROXY;
    }

    /**
     * What the closing box says about the services a branch needs: that they are installed, or
     * the step that starts them.
     */
    enum Services {
        INSTALLED(null, null),
        START_PROXY("Start the proxy", "isx proxy start"),
        START_VM_AND_PROXY("Start VM, proxy", "isx vm start && isx proxy start"),
        /** Skipped for want of a terminal: the flag that installs them, since 'isx proxy start' holds its terminal. */
        INSTALL_PROXY("Install the proxy", "isx init --service"),
        INSTALL_PROXY_NO_SUDO("Install the proxy", "isx init --no-sudo --service"),
        INSTALL_VM_AND_PROXY("Install services", "isx init --service");

        /** What the person does, in a few words, and the command that does it; both null when nothing is left. */
        final String label;
        final String command;
        /** Both on one line, for the walk's closing box. */
        final String step;

        Services(String label, String command) {
            this.label = label;
            this.command = command;
            this.step = label == null ? null : String.format("%-19s%s", label + ":", command);
        }

        /** Whether the step installs the services rather than starting them. */
        boolean installs() {
            return this == INSTALL_PROXY || this == INSTALL_PROXY_NO_SUDO || this == INSTALL_VM_AND_PROXY;
        }

        /** Whether the command keeps its terminal until it is stopped, so the next step needs another. */
        boolean holdsTerminal() {
            return this == START_PROXY || this == START_VM_AND_PROXY;
        }
    }

    /**
     * The closing box: the Quick Start's way to a first agent (#1435), after saying the services
     * are installed, or starting them when nothing does. The template itself is YAML, so the box
     * points at the page that shows it rather than printing it.
     */
    static TerminalText[] nextSteps(Services services) {
        return nextSteps(services, null, false);
    }

    /**
     * As {@link #nextSteps(Services)}, but when {@code failedService} names a service whose install
     * failed (not written, or not started), the header says so rather than ticking the setup
     * (#2597); its step stays first. When {@code templateBuilt}, the host already has a template
     * to branch, so the box lists only what is left on it, never the Quick Start again (#2598).
     */
    static TerminalText[] nextSteps(Services services, String failedService, boolean templateBuilt) {
        return nextSteps(services, failedService, templateBuilt, false, DEFINE_TEMPLATE);
    }

    /**
     * As {@link #nextSteps(Services, String, boolean)}, where {@code declined} says the person
     * answered no to the services: the header then states it without a warning's mark, since a
     * warning must not contradict the person's last answer (.claude/rules/interface-text.md), and
     * {@code templateStep} is the step that gets the person a tpl-agent, null when they have one.
     */
    static TerminalText[] nextSteps(Services services, String failedService, boolean templateBuilt, boolean declined, String templateStep) {
        // A re-run may have changed nothing, so the header says how the computer stands, never that
        // a setup just completed; it is set up only once no service step is left
        var warning = concat(literal("   "), TerminalText.styled(BOLD + YELLOW, literal("!")));
        var tick = concat(literal("   "), TerminalText.styled(BOLD + GREEN, literal("✓")));
        var header = failedService != null
                ? concat(warning, TerminalText.styled(BOLD, format(" Setup finished without %s.", line(failedService))))
                : services.step != null && declined
                ? concat(tick, TerminalText.styled(BOLD, literal(" isx is ready. Start its services when you need them:")))
                : services.step != null
                ? concat(warning, TerminalText.styled(BOLD, literal(services.installs() ? " One step left: install isx's services"
                        : " One step left: start isx's services")))
                : concat(tick, TerminalText.styled(BOLD, literal(" Setup complete")));
        var lines = new ArrayList<TerminalText>(List.of(header, literal("")));
        if (services.step == null) lines.addAll(List.of(literal("   isx's services start on their own."), literal("")));
        var steps = new ArrayList<String>();
        if (services.step != null) {
            if (declined && failedService == null) {
                // The header's colon leads into the service step alone: the template's steps are
                // not ways to start the services, so they follow under a label of their own
                lines.addAll(List.of(line("   " + services.step), literal("")));
            } else {
                steps.add(services.step);
            }
        }
        if (templateBuilt) {
            steps.add("Branch a template: isx branch <name> --from <template>");
        } else {
            if (templateStep != null) steps.add(templateStep);
            steps.add("Build it:          isx build tpl-agent");
            steps.add("Branch it:         isx branch my-first --from tpl-agent");
        }
        if (steps.size() == 1) {
            // A list of one is not numbered: its label lines up with the TUI's below
            lines.add(concat(literal("   "), TerminalText.styled(BOLD, literal("Next step:"))));
            lines.add(line("   " + steps.getFirst()));
            lines.add(literal("   Or launch the TUI: isx"));
        } else {
            lines.add(concat(literal("   "), TerminalText.styled(BOLD, literal(templateBuilt ? "Next steps:" : "Next steps, to a first agent:"))));
            for (int i = 0; i < steps.size(); i++) lines.add(line("   " + (i + 1) + ". " + steps.get(i)));
            lines.add(literal("   Or launch the TUI:    isx"));
        }
        return lines.toArray(TerminalText[]::new);
    }

    /** The step to a tpl-agent for a run without a terminal, where nobody can answer {@code isx init agent}. */
    static final String DEFINE_TEMPLATE = "Define tpl-agent:  https://isx.run/docs#quick-start";

    /** The step to a tpl-agent at a terminal (#3604). */
    static final String WRITE_TEMPLATE = "Write tpl-agent:   isx init agent";

    /** The closing box's step to a tpl-agent, or null when the person has one. */
    private String templateStep() {
        return hasAgentTemplate() ? null : prompts() == null ? DEFINE_TEMPLATE : WRITE_TEMPLATE;
    }

    /** {@code text} with its first letter a capital, to start a sentence. */
    static String capitalized(String text) {
        return text.isEmpty() ? text : Character.toUpperCase(text.charAt(0)) + text.substring(1);
    }

    /** The work of one step of init. */
    @FunctionalInterface
    interface Step {
        void run() throws Exception;
    }

    /** How a step of init reads, without changing anything, what it would change on this host (#2073). */
    @FunctionalInterface
    interface Planner {
        InitPlan.Assessment assess() throws Exception;
    }

    /**
     * One step of init, described once: its header, its work, and what {@code isx init --plan}
     * says it would change. The run shows the header itself ({@link #begin}), so a step shows
     * exactly one, and the plan lists the same steps from the same lists, so the two cannot drift.
     * A credential's own step has no planner: Credential Setup plans the credentials together.
     *
     * @param id      the step's name in {@code --plan}'s formats, a contract
     * @param title   its header, and its {@code title} in those formats: a contract too
     * @param hint    what its header says it is for, reworded freely (#2542)
     * @param purpose its {@code purpose} in those formats, which a hint once read and which
     *                stays as it was when the hint is reworded: output a script reads is a contract
     */
    record InitStep(String id, String title, String[] hint, Step run, Planner plan, String purpose) {
        /** A step whose {@code --plan} purpose is its hint, joined. */
        InitStep(String id, String title, String[] hint, Step run, Planner plan) {
            this(id, title, hint, run, plan, String.join(" ", hint));
        }
    }

    /**
     * Runs init's numbered steps: {@code setup}, Credential Setup, a step for each credential
     * chosen there, then {@code finish}. The total is counted from these lists rather than written
     * down, so {@code [n/N]} adds up on every path and the last step reads {@code [N/N]} (#906).
     * Until the choice is made it counts no credentials, which is what Enter picks, and reads
     * {@code [n/N+]}, so a total that grows at the choice was never shown as final (#1441).
     */
    void runSteps(List<InitStep> setup, List<InitStep> finish) throws Exception {
        runSteps(setup, finish, 0);
    }

    /** As {@link #runSteps(List, List)}, with the first {@code done} steps of {@code setup} run by the process that started this one. */
    void runSteps(List<InitStep> setup, List<InitStep> finish, int done) throws Exception {
        // A re-run at a terminal asks nothing it asked before: those steps are in the menu after it (#2407)
        var asks = !rerun;
        var shown = asks ? finish : finish.stream().filter(s -> !DEFERRED.contains(s.id())).toList();
        currentStep = (int) numbered(setup.subList(0, done));
        totalSteps = (int) (numbered(setup) + (asks ? 1 : 0) + numbered(shown));
        totalKnown = !asks;
        try {
            for (var step : setup.subList(done, setup.size())) begin(step);
            closePlumbingBlock();
            runRest(shown, asks);
        } finally {
            closePlumbingBlock();
        }
    }

    private void runRest(List<InitStep> finish, boolean asks) throws Exception {
        if (asks) {
            var credentialSteps = credentialSteps();
            totalSteps += credentialSteps.size();
            totalKnown = true;
            for (var step : credentialSteps) begin(step);
        }
        credentials.closeHttpClient();
        // A question too: a re-run at a terminal asks it no more than the credentials (#2407)
        if (asks) offerAgentGitIdentity();
        gitRemoteHelper().run().run();
        for (var step : finish) begin(step);
    }

    /**
     * The steps a person runs when they need them, by name ({@code isx init <step>}), and from the
     * menu a re-run shows (#2407): each asks a question only an established user can answer.
     */
    static final List<String> DEFERRED = List.of("agent", "credentials", "search-paths", "code-directories", "mcp", "podman");

    /**
     * The steps of {@link #DEFERRED} this platform has: on macOS not {@code podman}, since the
     * Mac's Linux VM restricts no user namespaces (#3010).
     */
    static List<String> deferred(boolean macOs) {
        return macOs ? DEFERRED.stream().filter(id -> !id.equals("podman")).toList() : DEFERRED;
    }

    /** {@link #deferred(boolean)} for this run's platform. */
    List<String> deferred() {
        return deferred(macOsRun);
    }

    /** What each of {@link #DEFERRED} is for, in one line of the menu. */
    static final Map<String, String> PURPOSE = Map.of(
            "agent", "Your coding agent, its account and its template tpl-agent",
            "credentials", "The accounts isx adds to the requests of instances",
            "search-paths", "Where isx finds templates and tools of your own",
            "code-directories", "Your Git repositories, for fast clones and remotes",
            "mcp", "Templates an agent may make instances from, over MCP",
            "podman", "Podman, Docker and Testcontainers inside instances");

    /** Whether this run is init again at a terminal, which shows {@link #DEFERRED} as a menu rather than asking each. */
    boolean rerun;

    /** Whether a step runs alone ({@link #runOne}): its text then names no command to run it, which is the one just run. */
    boolean alone;

    /** Whether {@link #requireInit} started this run for another command, which then carries on: no menu. */
    boolean automatic;

    /** The macOS subset of {@link #DEFERRED}: no {@code podman}, so macOS binaries prune {@code HostSetup}. */
    private static final List<String> DEFERRED_MACOS = List.of("agent", "credentials", "search-paths", "code-directories", "mcp");

    /** The step of {@link #DEFERRED_MACOS} named {@code id}. */
    InitStep deferredStepMacOs(String id) {
        return switch (id) {
            case "agent" -> agentTemplateStep();
            case "credentials" -> credentialSetup();
            case "mcp" -> mcpStep();
            case "search-paths" -> searchPathsStep();
            case "code-directories" -> codeDirectoriesStep();
            default -> throw new IllegalArgumentException(id);
        };
    }

    /** The step of {@link #DEFERRED} named {@code id}. */
    InitStep deferredStep(String id) {
        return id.equals("podman") ? podmanStep() : deferredStepMacOs(id);
    }

    /**
     * {@code isx init <step>}: runs one of {@link #DEFERRED} alone, and nothing else, as
     * {@code isx mcp setup} runs the approvals.
     *
     * @return the exit code
     */
    int runOne(String id) throws Exception {
        return runOne(id, deferred(), this::deferredStep);
    }

    private int runOneMacOs(String id) throws Exception {
        return runOne(id, DEFERRED_MACOS, this::deferredStepMacOs);
    }

    private int runOne(String id, List<String> allowed, java.util.function.Function<String, InitStep> lookup) throws Exception {
        alone = true;
        if (!allowed.contains(id)) {
            BuildOutput.error(format("'%s' is not a step that runs alone.", line(id)),
                    literal("These steps run alone:"), format("%s.", line(String.join(", ", allowed))));
            return 1;
        }
        if (id.equals("agent")) return setUpAgentTemplate();
        if (id.equals("credentials")) {
            if (prompts() == null) {
                BuildOutput.error("'isx init credentials' needs a terminal to ask in.");
                return 1;
            }
            var code = addCredential(null);
            // Where Credential Setup runs, its Git identity question follows (#2410)
            if (code == 0) offerAgentGitIdentity();
            return code;
        }
        // As 'isx mcp setup': the step says which templates are built, which only Incus knows
        if (id.equals("mcp") && incus == null && prompts() != null) this.incus = RuntimeServices.incus();
        currentStep = 0;
        totalSteps = 1;
        totalKnown = true;
        begin(lookup.apply(id));
        return failed.contains(id) ? 1 : 0;
    }

    /** The step {@code agent}, which {@link #runOne} runs, read for the menu: done once there is a tpl-agent. */
    private InitStep agentTemplateStep() {
        var step = agentStep();
        return new InitStep(step.id(), step.title(), step.hint(), this::setUpAgentTemplate, () -> hasAgentTemplate()
                ? InitPlan.Assessment.done() : new InitPlan.Assessment(InitPlan.State.OPTIONAL, true, List.of(InitPlan.Change.write(
                        "Write " + ExampleTemplate.NAME, InitPlan.Who.NONE, ExampleTemplate.file().toString())), null));
    }

    /** Whether a trusted definition is named tpl-agent, which isx then never writes. */
    private boolean hasAgentTemplate() {
        return trustedTemplates().containsKey(ExampleTemplate.NAME);
    }

    /**
     * {@code isx init agent} (#3604): the first run's agent and account questions and the
     * {@code tpl-agent.yaml} it writes, on a host whose init completed without them. It builds
     * nothing, and asks nothing when there is a tpl-agent, which is the person's.
     *
     * @return the exit code
     */
    private int setUpAgentTemplate() throws Exception {
        var name = ExampleTemplate.NAME;
        if (prompts() == null) {
            BuildOutput.error("'isx init agent' needs a terminal to ask in.");
            return 1;
        }
        // Before the first question, as a first run: a broken config.yaml also hides the search paths a tpl-agent may be in
        var config = SpawnConfig.loadToChange("run 'isx init agent' again");
        if (hasAgentTemplate()) {
            BuildOutput.step(format("You already have %s, and isx never changes it.", line(name)));
            BuildOutput.step(format("'isx templates edit %s' opens it in your editor.", line(name)));
            return 0;
        }
        // Before any question: isx writes over no file, one it cannot read as tpl-agent included
        if (Files.exists(ExampleTemplate.file(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) return refuseTemplateFile(ExampleTemplate.file());
        // Nor beside one in a search path or under another file name: the build refuses until that one is fixed
        for (var failed : ImageDef.loadTrustedLayers(config.getSearchPaths(), warning -> {}).parseFailures()) {
            if (name.equals(WorkshopLaunch.likelyName(failed, null))) return refuseTemplateFile(failed);
        }
        currentStep = 0;
        totalSteps = 1;
        totalKnown = false;
        // Which kinds of account an agent can use, as the first run offers them
        credentials.firstRun = true;
        try {
            begin(agentStep());
            totalKnown = true;
            if (chosenAgent == null) return 0;
            if (agentGaps().isEmpty()) {
                sayAccountNotAsked();
            } else {
                totalSteps++;
                begin(agentCredentialStep(chosenAgent));
            }
            warnOfFirstTemplateAccounts();
            if (!ExampleTemplate.write(ExampleTemplate.file(), chosenAgent, ExampleTemplate.hasGitHubAccount(SpawnConfig.load()), agentParams)) {
                return refuseTemplateFile(ExampleTemplate.file());
            }
            BuildOutput.gap();
            BuildOutput.ok(format("Wrote %s, a template with %s", line(name), line(ExampleTemplate.title(chosenAgent))));
            BuildOutput.step(format("'isx build %s' builds it.", line(name)));
            return 0;
        } finally {
            credentials.firstRun = false;
            credentials.closeHttpClient();
            // The menu's next step is not about this agent
            chosenAgent = null;
        }
    }

    /** Refuses to write tpl-agent.yaml for {@code file}, which is there already and which isx does not read as a tpl-agent. */
    private static int refuseTemplateFile(Path file) {
        BuildOutput.error(format("isx did not write %s: its file is there already.", line(ExampleTemplate.NAME)),
                fitted("isx cannot read a template named " + ExampleTemplate.NAME + " from it. Fix it or move it away,"
                        + " then run 'isx init agent' again.", file.toString()));
        return 1;
    }

    @FunctionalInterface
    private interface StepRunner {
        int run(String id) throws Exception;
    }

    /** The menu of {@link #DEFERRED} on a re-run at a terminal, until the person presses Enter. */
    void offerMenu() throws Exception {
        offerMenu(deferred(), this::deferredStep, this::runOne);
    }

    private void offerMacOsMenu() throws Exception {
        offerMenu(DEFERRED_MACOS, this::deferredStepMacOs, this::runOneMacOs);
    }

    private void offerMenu(List<String> allowed, java.util.function.Function<String, InitStep> lookup, StepRunner runner) throws Exception {
        if (!rerun || automatic) return;
        var prompts = prompts();
        if (prompts == null) return;
        while (true) {
            var entries = planEntries(allowed.stream().map(lookup).toList());
            try (var ignored = BuildOutput.section("More setup, each step also run alone as 'isx init <step>'")) {
                for (int i = 0; i < entries.size(); i++) menuLines(i + 1, entries.get(i)).forEach(prompts::say);
                var answer = readInput(prompts.ask("Step to run, by number or name, or Enter to finish: "));
                if (answer.isEmpty()) return;
                var id = menuChoice(answer, allowed);
                if (id == null) {
                    prompts.say("Type a number from 1 to " + entries.size() + ", or a step's name.");
                    continue;
                }
                try {
                    runner.run(id);
                } catch (Exception e) {
                    // One step failing leaves init done and the menu open for the others
                    BuildOutput.error(lines(failure(e)));
                }
            }
        }
    }

    /**
     * A step of the menu: its number, its name and where it stands, then what it is for under
     * them, so each line fits the frame (#2542).
     */
    static List<String> menuLines(int number, InitPlan.Entry entry) {
        return List.of(String.format("%d  %-17s %s", number, entry.step(), menuState(entry.assessment())),
                "   " + PURPOSE.get(entry.step()));
    }

    /** Where a step of the menu stands, in a person's words: {@code --plan}'s labels name who acts, which the menu does not need. */
    static String menuState(InitPlan.Assessment assessment) {
        return switch (assessment.state()) {
            case DONE -> "set up";
            case PENDING -> "to do";
            case OPTIONAL -> "not set up";
            case UNKNOWN -> "not checked";
        };
    }

    /** The step of {@link #DEFERRED} that {@code answer}, a number from the menu or a name, chooses; null for none. */
    static String menuChoice(String answer, List<String> steps) {
        answer = answer.toLowerCase(java.util.Locale.ROOT);
        if (steps.contains(answer)) return answer;
        try {
            var n = Integer.parseInt(answer);
            return n >= 1 && n <= steps.size() ? steps.get(n - 1) : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Once the credentials are set: this host's Git identity for agents no GitHub account names (#2410). */
    void offerAgentGitIdentity() {
        SpawnConfig config;
        try {
            // Strict: load() reads a broken config.yaml as empty, and saving that would drop every account in it.
            // Not loadToChange: the offer is optional and comes last, so a broken file skips it rather than failing init.
            config = SpawnConfig.loadStrict();
        } catch (IOException e) {
            BuildOutput.warn(format("Did not offer agents a Git identity: %s", lines(dev.incusspawn.config.YamlErrors.friendly("config.yaml", e))),
                    literal("Fix config.yaml, then run 'isx init credentials'."));
            return;
        }
        AgentGitIdentityStep.offer(config, prompts(), gitIdentityFromHost, this::hostGitIdentity,
                "instances", !firstRun || chosenAgent != null);
    }

    /** This host's Git identity, or null; tests answer it instead. */
    dev.incusspawn.config.GitIdentity hostGitIdentity() {
        return AgentGitIdentityStep.fromHost();
    }

    // --- The first run (#2412) ---

    @Option(name = "all", hasValue = false,
            description = "Ask every step in turn, those a first run leaves for later included")
    boolean all;

    /**
     * Set in the continuation's environment beside {@link #CONTINUED_ENV}: the first run's answers
     * that store nothing, so the continuation asks no question again. None is a secret.
     */
    static final String ANSWERS_ENV = "ISX_INIT_ANSWERS";

    /**
     * What a first run's questions were answered that config.yaml does not hold: "none for now",
     * the agent's credential declined, the GitHub account skipped, the Git identity answered No.
     */
    record FirstRunAnswers(boolean noAgent, boolean noCredential, boolean noGitHub, boolean noIdentity,
                           Map<String, String> agentParams, List<String> walk) {
        FirstRunAnswers {
            agentParams = agentParams == null ? Map.of() : Map.copyOf(agentParams);
            walk = walk == null ? List.of() : List.copyOf(walk);
        }

        FirstRunAnswers(boolean noAgent, boolean noCredential, boolean noGitHub, boolean noIdentity) {
            this(noAgent, noCredential, noGitHub, noIdentity, Map.of());
        }

        FirstRunAnswers(boolean noAgent, boolean noCredential, boolean noGitHub, boolean noIdentity, Map<String, String> agentParams) {
            this(noAgent, noCredential, noGitHub, noIdentity, agentParams, List.of());
        }

        /** The words of {@link #walk} that start with {@code key}, less it, in the order given. */
        List<String> walk(String key) {
            return walk.stream().filter(w -> w.startsWith(key)).map(w -> w.substring(key.length())).toList();
        }

        String encode() {
            var words = new ArrayList<>(List.of("asked"));
            if (noAgent) words.add("no-agent");
            if (noCredential) words.add("no-credential");
            if (noGitHub) words.add("no-github");
            if (noIdentity) words.add("no-identity");
            // The agent's own answer (#2536): its parameter's pattern keeps ',' and '=' out of it
            new java.util.TreeMap<>(agentParams).forEach((k, v) -> words.add("param:" + k + "=" + v));
            // What the full walk decided (WALK_*): a tool's or a template's name, and a parameter's value, hold no ','
            for (var word : walk) words.add("walk:" + word);
            return String.join(",", words);
        }

        /** The answers {@link #encode} wrote, or null when {@code value} holds none. */
        static FirstRunAnswers decode(String value) {
            if (value == null) return null;
            var inOrder = List.of(value.split(","));
            var words = Set.copyOf(inOrder);
            if (!words.contains("asked")) return null;
            var walk = inOrder.stream().filter(w -> w.startsWith("walk:")).map(w -> w.substring("walk:".length())).toList();
            var params = new LinkedHashMap<String, String>();
            for (var word : words) {
                var eq = word.indexOf('=');
                if (word.startsWith("param:") && eq > "param:".length()) {
                    params.put(word.substring("param:".length(), eq), word.substring(eq + 1));
                }
            }
            return new FirstRunAnswers(words.contains("no-agent"), words.contains("no-credential"),
                    words.contains("no-github"), words.contains("no-identity"), params, walk);
        }
    }

    /** The words of {@link FirstRunAnswers#walk}: that every step was asked, and what its own steps were answered. */
    static final String WALK_ALL = "all", WALK_NO_SERVICES = "no-services", WALK_BUILD_LATER = "build-later",
            WALK_TEMPLATE = "template=", WALK_AGENT = "agent=", WALK_AGENT_PARAM = "agent-param=";

    /** The word of {@link FirstRunAnswers#walk} for a yes to lifting AppArmor's user namespace restriction (#3010). */
    static final String WALK_LIFT_USERNS = "lift-userns";

    /**
     * The agents the full walk added beside {@link #chosenAgent}, with each one's parameters: the
     * example template lists them after it.
     */
    List<ExampleTemplate.More> moreAgents = List.of();

    /** Whether the full walk's services question was answered No: the setup then installs none. */
    boolean servicesDeclined;

    /** The template of the person's own that the full walk chose to build first; null for the example. */
    String ownTemplate;

    /** Whether the full walk left the first template's build for later. */
    boolean buildLater;

    /** The template the first run builds for an agent: the person's choice in the full walk, else the example. */
    String firstTemplateName() {
        return ownTemplate != null ? ownTemplate : ExampleTemplate.NAME;
    }

    /** What the full walk decided, as {@link FirstRunAnswers#walk} hands it to the continuation. */
    List<String> walkWords() {
        var words = new ArrayList<String>();
        if (all) words.add(WALK_ALL);
        if (liftUserNamespaces) words.add(WALK_LIFT_USERNS);
        if (servicesDeclined) words.add(WALK_NO_SERVICES);
        if (buildLater) words.add(WALK_BUILD_LATER);
        if (ownTemplate != null) words.add(WALK_TEMPLATE + ownTemplate);
        for (var more : moreAgents) {
            words.add(WALK_AGENT + more.agent().name());
            new java.util.TreeMap<>(more.params()).forEach((k, v) -> words.add(WALK_AGENT_PARAM + more.agent().name() + "/" + k + "/" + v));
        }
        return words;
    }

    /** Takes over what the full walk decided in the process that started this continuation. */
    void takeWalk(FirstRunAnswers given) {
        all |= given.walk().contains(WALK_ALL);
        liftUserNamespaces = given.walk().contains(WALK_LIFT_USERNS);
        servicesDeclined = given.walk().contains(WALK_NO_SERVICES);
        buildLater = given.walk().contains(WALK_BUILD_LATER);
        ownTemplate = given.walk(WALK_TEMPLATE).stream().findFirst().orElse(null);
        var agents = codingAgentTools();
        var more = new ArrayList<ExampleTemplate.More>();
        for (var name : given.walk(WALK_AGENT)) {
            var agent = agents.stream().filter(a -> a.name().equals(name)).findFirst().orElse(null);
            if (agent == null) continue;
            var params = new LinkedHashMap<String, String>();
            for (var param : given.walk(WALK_AGENT_PARAM + name + "/")) {
                var slash = param.indexOf('/');
                if (slash > 0) params.put(param.substring(0, slash), param.substring(slash + 1));
            }
            more.add(new ExampleTemplate.More(agent, params));
        }
        moreAgents = List.copyOf(more);
    }

    /** Whether this run is a first run, {@link #runFirstRun}: decided once, at the start of the run. */
    boolean firstRun;

    /** The agent chosen at the first run's question, or null for "none for now". */
    ToolSetup chosenAgent;

    /** The first run's answers that store nothing, once its questions were asked or handed over. */
    FirstRunAnswers answers;

    /** The command that adds the account the chosen agent still lacks, or null when it has one. */
    List<String> agentAccountCommands = List.of();
    /** The accounts the first template's other tools lack, GitHub's when it is not the agent's own (#2528). */
    List<String> otherAccountCommands = List.of();
    private static final String ACCOUNT_ADD = "isx account add ";

    private final List<BackgroundDownloads> downloadsAhead = new ArrayList<>();

    /**
     * Whether this run is a first run: at a terminal, in the table format, on a host where init
     * never completed, or with {@code --all}. A host that completed init once gets the menu
     * instead, and a run with no terminal keeps the walk it always had. The continuation under
     * {@code sg} is one when its parent passed it the answers.
     */
    boolean isFirstRun() {
        if (continuedInGroup()) return continuationAnswers() != null;
        return prompts() != null && OutputFormat.parse(format) == OutputFormat.TABLE
                && (all || !Files.exists(Environment.initCompleteMarker()));
    }

    /** The answers the process that started this continuation passed it, or null. */
    FirstRunAnswers continuationAnswers() {
        return FirstRunAnswers.decode(System.getenv(ANSWERS_ENV));
    }

    /**
     * The first run on either platform: the questions first, then the host's plumbing as one
     * block and its services, then the first template's build and the offer to open it. The
     * continuation under {@code sg} asks none of the questions: its parent asked them, wrote what
     * is a setting to config.yaml and passed the rest in {@link #ANSWERS_ENV}.
     */
    CommandResult runFirstRun(boolean macOs) throws Exception {
        return macOs ? runMacOsFirstRun() : runLinuxFirstRun();
    }

    private CommandResult runMacOsFirstRun() throws Exception {
        macOsRun = true;
        try {
            printFirstRunIntro(true, false);
            // Before the pause: the base image comes down while the person reads the welcome
            startDownloadsAhead(null);
            if (!waitToBegin()) return CommandResult.valueOf(0);
            askFirstRunQuestions(() -> {});
            printQuestionsDone(true);
            if (!startIncusVm()) return CommandResult.valueOf(1);
            var servicesInstalled = new AtomicBoolean();
            var waiting = runFirstRunPlumbing(macOsFirstRunPlumbing(servicesInstalled), 0);
            if (waiting != null) return waiting;
            return finishFirstRun(true, servicesInstalled.get(), false);
        } finally {
            downloadsAhead.forEach(BackgroundDownloads::close);
        }
    }

    String wslDistribution() {
        return Environment.strippedEnv("WSL_DISTRO_NAME");
    }

    void configureWslProfile(Prompts terminal, String distro) throws IOException {
        SetupCommand.configure(terminal, distro);
    }

    /** The optional editor question belongs to an interactive WSL run with no saved choice. */
    private InitStep wslProfileStep() {
        var distro = wslDistribution();
        if (distro.isEmpty() || automatic || macOsRun || prompts() == null) return null;
        try {
            var selected = VscodeProfile.selection();
            if (selected.isPresent() && VscodeProfile.currentForWsl(selected.get(), distro)) return null;
        } catch (IOException e) {
            BuildOutput.warn(lines(e.getMessage()));
            return null;
        }
        return new InitStep("vscode-profile", "VS Code Profile", hint(
                "You can change this choice later with 'isx setup'."), () -> {
            var answer = new Answered("VS Code", "left for later", Mark.LATER);
            try {
                configureWslProfile(prompts(), distro);
                var saved = VscodeProfile.selection();
                if (saved.isPresent() && VscodeProfile.currentForWsl(saved.get(), distro)) answer = new Answered("VS Code",
                        saved.get().isEmpty() ? "your usual profile" : "dedicated to isx", Mark.DONE);
            } catch (IOException e) {
                BuildOutput.warn(lines(e.getMessage()));
            }
            if (firstRun) recap.add(answer);
        }, null);
    }

    private CommandResult runLinuxFirstRun() throws Exception {
        macOsRun = false;
        var continued = continuedInGroup();
        try {
            if (continued) {
                answers = continuationAnswers();
                takeWalk(answers);
                chosenAgent = answers.noAgent() ? null : preferredAgentTool();
                // The provider its parent asked for, which the first template it writes names (#2536)
                agentParams = answers.agentParams();
                recordFirstTemplateWarningsSaid();
            } else {
                printFirstRunIntro(false, asksAboutPodman());
                // Before the pause: the base image comes down while the person reads the welcome
                startDownloadsAhead(null);
                if (!waitToBegin()) return CommandResult.valueOf(0);
                askFirstRunQuestions(this::offerUserNamespaces);
                printQuestionsDone(false);
                if (!noSudo) {
                    // The one sudo prompt the intro promised, said before it asks (#2528)
                    BuildOutput.gap();
                    if (!sudoFirst()) return CommandResult.valueOf(1);
                }
            }
            var servicesInstalled = new AtomicBoolean();
            // A continuation starts after Incus Installation, which its parent ran
            // The dependencies open the block of setup, which a continuation enters after Incus Installation
            var steps = linuxFirstRunPlumbing(servicesInstalled);
            if (!noSudo && !continued) steps.addFirst(dependencies());
            var waiting = runFirstRunPlumbing(steps, continued ? 1 : 0);
            if (waiting != null) return waiting;
            return finishFirstRun(false, servicesInstalled.get(), continued);
        } finally {
            downloadsAhead.forEach(BackgroundDownloads::close);
        }
    }

    private CommandResult runFirstRunPlumbing(List<InitStep> steps, int done) throws Exception {
        // The plumbing's gateway save stops on a config.yaml that does not parse, but only after earlier
        // steps ran: check here first, since a continuation under sg, or a file edited while sudo and
        // the install ran, was never read strictly
        firstRunConfig();
        try {
            runPlumbing(steps, done);
            // The paths and settings the steps wrote are in the log, not on the screen (#2528)
            var log = Environment.clientLogFile().toString();
            var home = System.getProperty("user.home");
            BuildOutput.note("Details of this setup are in its log:");
            BuildOutput.step(line(log.startsWith(home + "/") ? "~" + log.substring(home.length()) : log));
            return null;
        } catch (WaitingOnPerson waiting) {
            return handOver(waiting.changes);
        } catch (Exception e) {
            // The failure is reported by the command; what to do about a run that stopped half way is said here
            BuildOutput.step("Setup stopped before it finished.");
            // Only what this run kept is named: an account counts when one was given or was there (#2528)
            var accounts = answers != null && (!answers.noGitHub() || chosenAgent != null && !answers.noCredential());
            var restart = "Fix the error below, then run 'isx init' again.";
            if (chosenAgent != null && accounts) {
                Lines.step("Your agent and your accounts are saved. " + restart
                        + " Enter keeps your agent, and it asks only for the accounts you skipped.");
            } else if (chosenAgent != null) {
                Lines.step("Your agent is saved. " + restart + " Enter keeps your agent.");
            } else if (accounts) {
                Lines.step("Your accounts are saved. " + restart + " It asks its questions again, and keeps those accounts.");
            } else {
                Lines.step(restart + " It asks its questions again.");
            }
            throw e;
        }
    }

    /** What the agent runs in, as every flow names it: "instances", which the first run's intro explains (#2542). */
    String machines() {
        return "instances";
    }

    /**
     * What a first run shows before its first question (#2528): the logo beside a welcome that
     * says what the person came for and how long it takes at most, then the run as three numbered stages, each a
     * sentence. An earlier form labelled the rows "You answer", "isx then" and "You get", which
     * read as orders, and a longer one said more than a first screen needs: what isx installs
     * and what a template is for are said where they happen. The first stage lists only the
     * questions this run asks. A re-run, on a computer init configured before, keeps its own
     * banner.
     */
    void printFirstRunIntro(boolean macOs) {
        macOsRun = macOs;
        printFirstRunIntro(macOs, !macOs && asksAboutPodman());
    }

    private void printFirstRunIntro(boolean macOs, boolean askPodman) {
        macOsRun = macOs;
        // Only a computer where init completed is a re-run: a config.yaml written by 'isx account
        // add', or by a first run that stopped, still gets the map
        if (Files.exists(Environment.initCompleteMarker())) {
            printSetupBanner(null, noSudo ? NO_SUDO_INFO : null);
            return;
        }
        var config = SpawnConfig.load();
        var needsGitHub = dev.incusspawn.config.AccountResolver.usableAccountNames(config, dev.incusspawn.tool.GhSetup.NAMESPACE).isEmpty();
        // The questions for the agent the run offers first; with none to offer, those of an agent with an account to set up
        var suggested = suggestedAgent();
        var questions = suggested == null ? new Questions(true, false, needsGitHub) : questionsFor(suggested, needsGitHub);
        var out = new ArrayList<TerminalText>();
        out.add(literal(""));
        out.add(topBorder());
        out.add(boxLine());
        // The logo beside the welcome: three rows, three lines, so it costs the box one line
        for (var row : dev.incusspawn.tui.Logo.rowsBesideText(List.of(literal("Welcome to isx."),
                literal("Let's get your coding agent running."), literal("It won't take more than 5 minutes.")), System::getenv)) {
            out.add(boxLine(concat(literal(INTRO_INDENT), row)));
        }
        out.add(boxLine());
        var stages = List.of(introQuestions(questions, askPodman, asksAboutVmMemory(), wslProfileStep() != null), introSetup(macOs, noSudo),
                "Your agent is ready to open in an instance: its own isolated Linux system.");
        for (int n = 0; n < stages.size(); n++) {
            var lines = Lines.wrap(stages.get(n), BOX_WIDTH - 2 * INTRO_INDENT.length() - INTRO_INDENT.length());
            for (int l = 0; l < lines.size(); l++) {
                out.add(boxLine(INTRO_INDENT + (l == 0 ? (n + 1) + ". " : INTRO_INDENT) + lines.get(l)));
            }
        }
        out.add(boxLine());
        out.add(bottomBorder());
        frame(out);
    }

    /**
     * Waits for the person after the welcome (#2528): the first question's header would
     * otherwise be drawn straight under it, and a person answers what is asked before reading
     * what is above. Enter begins, as does end of input, which every later question answers
     * for itself; a person who types that they do not want to (n, no, q, quit, exit) leaves with
     * nothing asked. A re-run, which shows its own banner and no welcome, does not wait.
     *
     * @return false when the person chose to leave
     */
    boolean waitToBegin() {
        if (Files.exists(Environment.initCompleteMarker())) return true;
        var prompts = prompts();
        if (prompts == null) return true;
        // A line apart from the box, as a step's question is from its hint
        BuildOutput.gap();
        // The way to every step, said where a person who wants it looks for it: before the first question
        if (!all) for (var line : FULL_WALK_OFFER) prompts.say(line);
        var answer = prompts.ask(BEGIN_PROMPT);
        if (answer == null) return true;
        var typed = answer.strip().toLowerCase(java.util.Locale.ROOT);
        if (LEAVE.contains(typed)) {
            BuildOutput.step("Stopped before the first question. Run 'isx init' when you are ready.");
            return false;
        }
        // As 'isx init --all': the questions below, and those a first run leaves for later
        if (FULL_WALK.contains(typed)) all = true;
        return true;
    }

    /** What the welcome says of the full walk, above {@link #BEGIN_PROMPT}. */
    static final List<String> FULL_WALK_OFFER = List.of(
            "To also choose more agents and accounts, your own",
            "templates and isx's services, type a before Enter.", "");

    /** What a person types at {@link #BEGIN_PROMPT} for the full walk, {@code isx init --all}. */
    private static final java.util.Set<String> FULL_WALK = java.util.Set.of("a", "all");

    /** The welcome's pause, which also says how to leave before isx asks or changes anything. */
    static final String BEGIN_PROMPT = "Press Enter to begin, or Ctrl+C to leave: ";

    /** What a person types at {@link #BEGIN_PROMPT} to say no, where Ctrl+C is what the prompt names. */
    private static final java.util.Set<String> LEAVE = java.util.Set.of("n", "no", "q", "quit", "exit");

    /** The intro's margin inside the box, and the width of a stage's number, "1. ". */
    private static final String INTRO_INDENT = "   ";

    /**
     * The intro's first stage: the questions this run asks, the agent's among them always, and
     * {@code podman}, the question about AppArmor's user namespace restriction, and {@code memory},
     * the one about the Mac's VM, each when it is asked.
     */
    static String introQuestions(Questions questions, boolean podman, boolean memory, boolean profile) {
        var asked = new ArrayList<>(List.of("your preferred coding agent"));
        if (questions.accountIsGitHub()) asked.add("its GitHub account");
        else if (questions.account()) asked.add("its account");
        if (questions.gitHub()) asked.add("GitHub");
        if (podman) asked.add("Podman in instances");
        if (memory) asked.add("memory for instances");
        if (profile) asked.add("your VS Code profile");
        if (asked.size() == 1) return "A question about " + asked.getFirst() + ".";
        return "A few questions about " + String.join(", ", asked.subList(0, asked.size() - 1))
                + " and " + asked.getLast() + ".";
    }

    /**
     * The intro's second stage: isx installs what it needs on this computer, then builds a
     * template, called an example since the person changes or replaces it. "Sets up this Mac"
     * said nothing of what happens to the computer (#2528). Of what is installed, only what the
     * person must be ready for is said: the sudo password on Linux.
     */
    static String introSetup(boolean macOs, boolean noSudo) {
        return "isx installs " + whatItNeeds(macOs, noSudo) + (macOs || noSudo ? "" : " (it asks for your sudo password)")
                + ", and will then build an example template.";
    }

    /**
     * What isx installs before the build, and where, for the intro and the banner that closes
     * the questions: after {@code --no-sudo}'s script, which installed the root's part, the rest.
     */
    static String whatItNeeds(boolean macOs, boolean noSudo) {
        if (macOs) return "what it needs on this Mac";
        return noSudo ? "the rest of what it needs on this computer" : "what it needs on this computer";
    }

    /** The preferred agent in config.yaml, as a coding agent's tool, or null. */
    ToolSetup preferredAgentTool() {
        var preferred = SpawnConfig.load().getPreferredAgent();
        return codingAgentTools().stream().filter(a -> a.name().equals(preferred)).findFirst().orElse(null);
    }

    /** The coding agents init offers, in the order isx lists its tools. */
    List<ToolSetup> codingAgentTools() {
        return AgentCommand.agents(RuntimeServices.toolSetups());
    }

    /** The agents found on this host; tests answer it instead. */
    List<HostAgentProbe.HostAgent> probeAgents() {
        return HostAgentProbe.probe();
    }

    /** The host's {@code gh} login, or null; tests answer it instead. */
    String ghLogin() {
        return getGhLogin();
    }

    /**
     * Starts fetching, in the background and silently, what the first template's build downloads:
     * with no agent, {@code tpl-minimal}'s base image, and with one, the agent's own downloads.
     */
    void startDownloadsAhead(ToolSetup agent) {
        downloadsAhead.add(BackgroundDownloads.start(new DownloadCache(), () -> {
            var planned = firstTemplateDownloads(agent);
            if (agent == null) return planned;
            var started = firstTemplateDownloads(null).stream().map(DownloadCache.Pinned::url).collect(Collectors.toSet());
            return planned.stream().filter(p -> !started.contains(p.url())).toList();
        }));
    }

    /**
     * What the build of the first template for {@code agent} downloads, on a host with nothing
     * built. Only trusted definitions count: a project's {@code .incus-spawn/} in the working
     * directory is a cloned repository's, never the person's first template.
     */
    static List<DownloadCache.Pinned> firstTemplateDownloads(ToolSetup agent) throws IOException {
        var config = SpawnConfig.load();
        var defs = new LinkedHashMap<>(ImageDef.loadTrusted(warning -> {}));
        var template = agent == null ? defs.get("tpl-minimal") : firstTemplate(defs, agent, config);
        if (template == null) return List.of();
        defs.putIfAbsent(template.getName(), template);
        // Trusted tools too: a project's own tool is not fetched for a template init would not build with it
        return BuildDownloads.plan(template, defs, template.machineType(), ImageDef.hostArch(), name -> false,
                BuildCommand::trackedBaseImageQuietly, ToolDefLoader.withoutProjectTools(config.getSearchPaths()),
                RuntimeServices.toolSetups());
    }

    /** The first template for {@code agent} among {@code trusted}: the person's own tpl-agent, kept, else the one init writes. */
    static ImageDef firstTemplate(Map<String, ImageDef> trusted, ToolSetup agent, SpawnConfig config) throws IOException {
        return firstTemplate(trusted, agent, Map.of(), config);
    }

    /** As {@link #firstTemplate(Map, ToolSetup, SpawnConfig)}, the one init writes with the agent's {@code params}. */
    static ImageDef firstTemplate(Map<String, ImageDef> trusted, ToolSetup agent, Map<String, String> params,
                                  SpawnConfig config) throws IOException {
        return firstTemplate(trusted, agent, params, List.of(), config);
    }

    /** As {@link #firstTemplate(Map, ToolSetup, Map, SpawnConfig)}, with the agents the full walk added beside {@code agent}. */
    static ImageDef firstTemplate(Map<String, ImageDef> trusted, ToolSetup agent, Map<String, String> params,
                                  List<ExampleTemplate.More> more, SpawnConfig config) throws IOException {
        var own = trusted.get(ExampleTemplate.NAME);
        return own != null ? own : ImageDef.parseYaml(ExampleTemplate.text(agent, ExampleTemplate.hasGitHubAccount(config), params, more));
    }

    /** The trusted definitions, which decide the first template; tests answer them instead. */
    Map<String, ImageDef> trustedTemplates() {
        return ImageDef.loadTrusted(warning -> {});
    }

    /** The definitions a build in this directory reads, a project's {@code .incus-spawn/} included; tests answer them instead. */
    Map<String, ImageDef> templatesHere() {
        return ImageDef.loadAll(warning -> {});
    }

    /**
     * The agent the first template installs: {@link #chosenAgent}, or the first coding agent a
     * kept tpl-agent of the person's own names, which may be another (an earlier run's).
     */
    ToolSetup templateAgent() {
        return chosenAgent == null && ownTemplate == null ? null : templateAgent(trustedTemplates());
    }

    /** As {@link #templateAgent()}, from the {@code trusted} definitions the caller already loaded. */
    private ToolSetup templateAgent(Map<String, ImageDef> trusted) {
        if (chosenAgent == null && ownTemplate == null) return null;
        var own = trusted.get(firstTemplateName());
        if (own == null) return chosenAgent;
        var chain = ImageDef.chain(own, trusted);
        // With what they require, as a build installs them; an agent the chain lists itself comes first
        var names = chainTools(chain, trustedToolLoader().allToolSetups());
        if (chosenAgent != null && names.contains(chosenAgent.name())) return chosenAgent;
        var listed = new java.util.HashSet<String>();
        for (var layer : chain) layer.getTools().forEach(t -> listed.add(t.getName()));
        var agents = codingAgentTools();
        return agents.stream().filter(a -> listed.contains(a.name())).findFirst()
                .or(() -> agents.stream().filter(a -> names.contains(a.name())).findFirst())
                // A template the person chose to build that installs no agent makes plain instances
                .orElse(ownTemplate != null ? null : chosenAgent);
    }

    /**
     * The namespaces {@code agent}, the {@link #templateAgent}, spends, with the parameters the
     * first template sets for it: a kept tpl-agent's ({@code - pi: {provider: openai}}), never this run's answers, which a
     * kept template leaves unasked, or another agent's (#2528).
     */
    java.util.Set<String> templateAgentNamespaces(ToolSetup agent) {
        return templateAgentNamespaces(agent, trustedTemplates());
    }

    /** As {@link #templateAgentNamespaces(ToolSetup)}, from the {@code trusted} definitions the caller already loaded. */
    private java.util.Set<String> templateAgentNamespaces(ToolSetup agent, Map<String, ImageDef> trusted) {
        if (agent == null) return java.util.Set.of();
        var own = trusted.get(firstTemplateName());
        if (own == null) return agent.credentialNamespaces(agentParams);
        // Folded as a build folds them: each parameter the nearest entry writing it decides (#2934)
        var tools = trustedToolLoader().allToolSetups();
        var given = dev.incusspawn.tool.ChainParameters.chosen(own, trusted, agent, tools::get);
        return agent.credentialNamespaces(dev.incusspawn.tool.ParameterResolver.resolve(agent.parameters(), given).resolvedValues());
    }

    /**
     * The first run's questions, before any work: the agent, its account, a GitHub account (and,
     * when it is skipped, the Git identity). With {@code --all} the steps a first run leaves for
     * later follow, and a step whose answer flag was given runs with that answer.
     */
    void askFirstRunQuestions() throws Exception {
        askFirstRunQuestions(this::offerUserNamespaces);
    }

    private void askFirstRunQuestions(Runnable offerPodman) throws Exception {
        currentStep = 0;
        // Its questions use the first run's words, and leave some questions to later (#2528)
        firstRun = true;
        credentials.firstRun = true;
        // A broken config.yaml stops the run before its first question, rather than at a step that saves
        var gitHub = firstRunConfig();
        var needsGitHub = dev.incusspawn.config.AccountResolver.usableAccountNames(gitHub, dev.incusspawn.tool.GhSetup.NAMESPACE).isEmpty();
        var later = new ArrayList<InitStep>();
        var profile = wslProfileStep();
        if (profile != null) later.add(profile);
        if (all || searchPathAnswers != null || forkTemplates) later.add(searchPathsStep());
        if (all || codeDirAnswers != null) later.add(codeDirectoriesStep());
        if (all) later.add(mcpStep());
        // Counted for the agent offered first, as the intro's first stage is; with none to
        // offer, the most a run can ask (the agent, its account, GitHub), so the total can only
        // drop at the next header and never reads "+" (#2528)
        // The full walk's own steps: the services, unless a flag answered or they are installed, and the template
        var askServices = all && !service && !noService && !servicesInstalledAlready();
        // Declined by the flag as by the walk's own question: without the proxy nothing is built
        var declinedByFlag = noService && !servicesInstalledAlready();
        // Not for another command's init, which builds nothing: that command carries on with its own template
        var askTemplate = all && !automatic && !declinedByFlag;
        var askVmMemory = asksAboutVmMemory();
        var extra = (all ? 1 : 0) + later.size() + (askTemplate ? 1 : 0) + (askServices ? 1 : 0) + (askVmMemory ? 1 : 0);
        moreAgents = List.of();
        moreAnswers.clear();
        servicesDeclined = declinedByFlag;
        ownTemplate = null;
        buildLater = false;
        var suggested = suggestedAgent();
        totalSteps = (suggested == null ? new Questions(true, false, needsGitHub) : questionsFor(suggested, needsGitHub)).count() + extra;
        totalKnown = !all;
        var noCredential = false;
        recap.clear();
        credentials.savedUnchecked.clear();
        credentials.accountWarnings = new AccountWarnings();
        try {
            begin(agentStep());
            // With the answer to the agent's own question, such as Pi's provider (#2536)
            recap.add(chosenAgent == null ? new Answered("Coding agent", "none for now", Mark.LATER)
                    : new Answered("Coding agent", ExampleTemplate.title(chosenAgent)
                            + (agentAnswer == null ? "" : " (" + agentAnswer + ")"), Mark.DONE));
            if (chosenAgent != null) startDownloadsAhead(chosenAgent);
            // Counted again for the agent chosen, before the next header shows it
            totalSteps = questionsFor(chosenAgent, needsGitHub).count() + extra;
            totalKnown = !all;
            var gaps = chosenAgent == null ? Map.<CredentialCheck.Missing, List<String>>of() : agentGaps();
            if (gaps.isEmpty()) {
                if (chosenAgent != null) recap.add(new Answered("Its account", sayAccountNotAsked(), Mark.DONE));
            } else {
                begin(agentCredentialStep(templateAgent()));
                noCredential = !agentGaps().isEmpty();
                recap.add(noCredential ? new Answered("Its account", "left for later", Mark.LATER)
                        : checkedAnswer("Its account", accountAnswer(), accountNamespaces));
            }
            if (all && offersMoreAgents()) {
                totalSteps++;
                begin(moreAgentsStep());
                if (moreAgents.isEmpty()) recap.add(new Answered("More agents", "none for now", Mark.LATER));
                moreLines.clear();
                for (var more : moreAgents) {
                    startDownloadsAhead(more.agent());
                    var title = ExampleTemplate.title(more.agent());
                    // With the answer to its own question, as the preferred agent's line
                    var answer = moreAnswers.get(more.agent().name());
                    var label = title + (answer == null ? "" : " (" + answer + ")");
                    Answered line;
                    if (asAgent(more, () -> agentGaps().isEmpty())) {
                        var managed = !more.agent().credentialNamespaces(more.params()).isEmpty();
                        line = new Answered(MORE_AGENT, label + (managed ? ", account set up already" : ", account not managed here"), Mark.DONE);
                    } else {
                        totalSteps++;
                        var outcome = new java.util.concurrent.atomic.AtomicReference<Answered>();
                        begin(new InitStep("agent-credential", title + " Account", accountHint(title), () -> asAgent(more, () -> {
                            setUpAgentCredential();
                            // Read here: what the step filled is put back for the preferred agent when it ends
                            var spendsGitHub = accountNamespaces.contains(dev.incusspawn.tool.GhSetup.NAMESPACE);
                            outcome.set(agentGaps().isEmpty() ? checkedAnswer(MORE_AGENT, label + ", " + accountAnswer(spendsGitHub), Set.copyOf(accountNamespaces))
                                    : new Answered(MORE_AGENT, label + ", account left for later", Mark.LATER));
                            return null;
                        }), null));
                        line = outcome.get() != null ? outcome.get() : new Answered(MORE_AGENT, label + ", account left for later", Mark.LATER);
                    }
                    moreLines.put(recap.size(), label);
                    recap.add(line);
                }
            }
            warnOfFirstTemplateAccounts();
            var noGitHub = false;
            var noIdentity = false;
            // Read again: the agent's own account may be GitHub's (Copilot), set up just now
            var gitHubNow = dev.incusspawn.config.AccountResolver.usableAccountNames(SpawnConfig.load(),
                    dev.incusspawn.tool.GhSetup.NAMESPACE).isEmpty();
            // Asked already when GitHub's is the account the agent spends (Copilot): never twice
            if (needsGitHub && gitHubNow) {
                if (!gitHubAsked) {
                    var saved = new AtomicBoolean();
                    begin(gitHubStep(saved));
                    noGitHub = !saved.get();
                } else {
                    noGitHub = true;
                }
                dev.incusspawn.config.GitIdentity identity = null;
                if (noGitHub) {
                    offerAgentGitIdentity();
                    identity = SpawnConfig.load().gitIdentity();
                    noIdentity = identity == null;
                }
                // Asked in a step of its own; as the agent's account (Copilot), that line says it
                if (!gitHubAsked) recap.add(noGitHub ? new Answered("GitHub", "none for now", Mark.LATER)
                        : checkedAnswer("GitHub", gitHubAnswer(), Set.of(dev.incusspawn.tool.GhSetup.NAMESPACE)));
                // The answer to the question a skipped GitHub account leads to, so the banner shows every answer
                if (identity != null) recap.add(new Answered("Commits as", identity.toString(), Mark.DONE));
            } else if (!all && !gitHubAsked) {
                // Not after the agent's own step, which asked for it and said it was saved
                BuildOutput.note("A GitHub account is set up already.");
                recap.add(new Answered("GitHub", "set up already", Mark.DONE));
            }
            if (all) {
                for (var step : credentialSteps()) {
                    totalSteps++;
                    begin(step);
                }
                totalKnown = true;
            }
            offerPodman.run();
            if (askVmMemory) begin(vmMemoryStep());
            for (var step : later) begin(step);
            if (askServices) {
                begin(servicesQuestionStep());
                recap.add(servicesDeclined ? new Answered("Services", "not installed", Mark.LATER)
                        : new Answered("Services", "installed with the setup", Mark.DONE));
            }
            // The flag's answer among the walk's, so the box shows why no template is asked for
            if (all && declinedByFlag) recap.add(new Answered("Services", "not installed, as --no-service asks", Mark.LATER));
            // Not after the services were declined: nothing is built without the proxy
            if (askTemplate && servicesDeclined) totalSteps--;
            if (askTemplate && !servicesDeclined) {
                begin(firstTemplateStep());
                // One of the person's own is built as it is: the agents added are in no template
                if (ownTemplate != null) {
                    for (var at : moreLines.keySet()) {
                        recap.set(at, new Answered(MORE_AGENT, moreLines.get(at) + ", not in " + ownTemplate, Mark.LATER));
                    }
                }
                recap.add(buildLater ? new Answered("Template", "left for later", Mark.LATER)
                        : new Answered("Template", chosenAgent == null && ownTemplate == null ? "tpl-minimal" : firstTemplateName(), Mark.DONE));
            }
            // Again for what the later steps changed: an account of the full walk, or a template of the person's own
            warnOfFirstTemplateAccounts();
            answers = new FirstRunAnswers(chosenAgent == null, noCredential, noGitHub, noIdentity, agentParams, walkWords());
        } finally {
            // The recap is the questions' own: a header the setup shows later has none. The
            // banner that closes the questions shows it whole, once
            answered = List.copyOf(recap);
            recap.clear();
            credentials.closeHttpClient();
        }
    }

    /**
     * Whether a first run's question was answered yes to lifting AppArmor's user namespace
     * restriction (#3010): the proxy step lifts it, as root, after the run's one sudo prompt.
     */
    boolean liftUserNamespaces;

    /** Whether this first run asks about the restriction, which its welcome then names. */
    private boolean asksAboutPodman() {
        return !macOsRun && !noSudo && prompts() != null && host().asksAboutUserNamespaces();
    }

    /**
     * The first run's question about AppArmor's user namespace restriction, on a Linux host that
     * has it on: asked with the other questions, never in the setup, which acts on the answer.
     * Under --no-sudo it is not asked, since the setup's script never lifts it; the setup names
     * the step that asks.
     */
    private void offerUserNamespaces() {
        if (!asksAboutPodman()) return;
        liftUserNamespaces = host().askToLiftUserNamespaces(prompts());
        recap.add(liftUserNamespaces ? new Answered("Podman", "allowed for every program on " + Platform.thisComputer(), Mark.DONE)
                : new Answered("Podman", "left for later", Mark.LATER));
    }

    /**
     * Whether this first run asks how much memory the Mac's VM gets (#3572): with the other
     * questions, so before the VM's first start, which a later change would need a restart for.
     */
    private boolean asksAboutVmMemory() {
        return macOsRun && prompts() != null && vmMemoryUndecided();
    }

    /**
     * Whether a Mac being set up for the first time has a VM to size: init never completed, no
     * size is in config.yaml and no VM runs. An accepted default is not recorded, since writing it
     * would pin it: once init completes, its marker keeps the question from being asked again.
     */
    private boolean vmMemoryUndecided() {
        return !Files.exists(Environment.initCompleteMarker()) && hostMemoryBytes() > 0
                && SpawnConfig.load().vm(w -> {}).memory() == null && !vmRunning();
    }

    /** This computer's RAM, 0 or less when it cannot be read; tests choose it. */
    long hostMemoryBytes() {
        return ResourceLimits.totalMemoryBytes();
    }

    /** Whether the Mac's VM runs; tests answer it. */
    boolean vmRunning() {
        // The platform's constant, not macOsRun: it is what keeps the VM's code out of the Linux binary
        return Platform.isMacOS() && VmManager.isRunning();
    }

    /** The first run's question about the memory of the Mac's VM, with its line in the recap. */
    private InitStep vmMemoryStep() {
        return new InitStep("vm-memory", "Memory for Instances", Lines.wrap("All your instances share one Linux VM on "
                + Platform.thisComputer() + ". Memory the VM has used returns to " + Platform.thisComputer()
                + " only when the VM stops.").toArray(String[]::new), () -> {
            var host = hostMemoryBytes();
            var bytes = VmMemoryStep.ask(prompts(), host);
            recap.add(new Answered("Memory", MemorySize.shown(bytes) + " of " + MemorySize.shown(host), Mark.DONE));
        }, null);
    }

    /** What a Mac's first setup says where it cannot ask: the size the VM gets, and the setting that changes it. */
    void sayVmMemory() {
        if (vmMemoryUndecided()) for (var text : Lines.wrap(vmMemoryNote())) BuildOutput.note(line(text));
    }

    private String vmMemoryNote() {
        var host = hostMemoryBytes();
        return "The VM that runs your instances gets " + MemorySize.shown(VmMemoryStep.defaultBytes(host)) + " of the "
                + MemorySize.shown(host) + " of memory on " + Platform.thisComputer() + ". " + VmMemoryStep.CHANGE_LATER;
    }

    /** Every answer of the questions that just ended, for {@link #printQuestionsDone}. */
    private List<Answered> answered = List.of();

    /**
     * The banner between the questions and the work (#2528): every answer with its mark, the
     * last one included, which no header showed, and one sentence saying what isx does now.
     * Without it the setup's first line (on a Mac, the VM starting) followed straight on the
     * last answer, and nothing said the questions were over.
     */
    void printQuestionsDone(boolean macOs) {
        if (answered.isEmpty()) return;
        var out = new ArrayList<TerminalText>();
        out.add(literal(""));
        out.add(topBorder("Questions done"));
        for (var answer : answered) out.add(boxLine(recapLine(answer)));
        out.add(boxLine());
        var template = ownTemplate != null ? ownTemplate : chosenAgent == null ? "a first template" : "an example template";
        // With the services declined nothing is built either: a build needs the proxy
        var then = buildLater || servicesDeclined || automatic ? "." : ", and will then build " + template + ".";
        for (var line : Lines.wrap("Next, isx installs " + whatItNeeds(macOs, noSudo) + then, BOX_WIDTH - 4)) {
            out.add(boxLine("  " + line));
        }
        out.add(bottomBorder());
        frame(out);
    }

    /**
     * What the recap says of the agent's account once it is set up: GitHub's when that is the
     * account the agent uses (Copilot), the kind of Claude account when the step set one up and
     * config.yaml holds a single one, else that it is saved. It goes by the namespace the step
     * filled ({@link #accountNamespaces}), so a Pi user who chose OpenAI and has a Claude
     * account from before never reads "Claude subscription". Never a credential.
     */
    String accountAnswer() {
        return accountAnswer(gitHubAsked);
    }

    /** As {@link #accountAnswer()}, for the step that just ran: {@code gitHub} when GitHub's is the account it asked for. */
    String accountAnswer(boolean gitHub) {
        if (gitHub) return "GitHub, " + gitHubAnswer();
        try {
            var config = SpawnConfig.load();
            if (accountNamespaces.contains(SpawnConfig.ClaudeConfig.NAMESPACE)) {
                var accounts = config.getClaude().allAccounts();
                var type = accounts.size() == 1 ? accounts.values().iterator().next().effectiveType() : null;
                if (type != null) {
                    return switch (type) {
                        case API_KEY -> "Anthropic API key";
                        case OAUTH -> "Claude subscription";
                        case VERTEX -> "Vertex AI";
                    };
                }
            }
            var tree = config.tree();
            if (accountNamespaces.contains("openai")) {
                var name = dev.incusspawn.config.NamespaceAccounts.defaultName(config, "openai");
                return dev.incusspawn.proxy.ChatGptAccounts.isChatGpt(tree.path("openai").path("accounts").path(name))
                        ? "ChatGPT" : "OpenAI API key";
            }
            if (accountNamespaces.contains("gemini")) {
                var name = dev.incusspawn.config.NamespaceAccounts.defaultName(config, "gemini");
                return dev.incusspawn.proxy.GoogleAccounts.isGoogle(tree.path("gemini").path("accounts").path(name))
                        ? "Google account" : "Gemini API key";
            }
            if (accountNamespaces.contains("bob")) return "IBM Bob API key";
        } catch (RuntimeException e) {
            // A recap line is never worth a failed run
        }
        return "saved";
    }

    /**
     * The recap line of an account just saved in one of {@code namespaces}: a tick when a check
     * verified it, else the warning mark and words that say it was not checked (#2587). The step's
     * own "unverified" line said so above it, but a later question's screen may no longer show it.
     */
    Answered checkedAnswer(String question, String answer, Set<String> namespaces) {
        var unchecked = namespaces.stream().anyMatch(credentials.savedUnchecked::contains);
        return unchecked ? new Answered(question, answer + ", not checked", Mark.UNCHECKED)
                : new Answered(question, answer, Mark.DONE);
    }

    /** What the recap says of the GitHub account saved in this run: whose it is, when GitHub named it. */
    String gitHubAnswer() {
        var login = credentials.savedGitHubLogin;
        return login == null || login.isBlank() ? "saved" : "acts as " + login;
    }

    /** What {@link #probeAgents} found, read once a run: the intro and the agent question both ask. */
    private List<HostAgentProbe.HostAgent> probed;

    private List<HostAgentProbe.HostAgent> probed() {
        if (probed == null) probed = probeAgents();
        return probed;
    }

    /** The agent the question offers first: the one preferred in config.yaml, else one found signed in, else one found. */
    ToolSetup suggestedAgent() {
        var preferred = preferredAgentTool();
        if (preferred != null) return preferred;
        var agents = codingAgentTools();
        return probed().stream()
                .sorted(java.util.Comparator.comparing(a -> !a.signedIn()))
                .map(a -> agents.stream().filter(t -> t.name().equals(a.agent())).findFirst().orElse(null))
                .filter(java.util.Objects::nonNull).findFirst().orElse(null);
    }

    /**
     * Which questions the run asks for {@code agent} (null for none), after the agent's own:
     * its account, whether that account is GitHub's (Copilot), so the GitHub question is that
     * step, and the GitHub question apart from it.
     */
    record Questions(boolean account, boolean accountIsGitHub, boolean gitHub) {
        int count() {
            return 1 + (account ? 1 : 0) + (gitHub ? 1 : 0);
        }
    }

    Questions questionsFor(ToolSetup agent, boolean needsGitHub) {
        if (agent == null) return new Questions(false, false, needsGitHub);
        var chosen = chosenAgent;
        chosenAgent = agent;
        try {
            var gaps = agentGaps();
            var tools = trustedToolLoader().allToolSetups();
            // The account step asks the GitHub question itself when GitHub's is among the accounts it sets up
            var steps = gaps.keySet().stream().map(g -> CredentialCheck.stepTool(g, tools)).toList();
            var gitHubOnly = !steps.isEmpty() && steps.stream().allMatch("gh"::equals);
            return new Questions(!gaps.isEmpty(), gitHubOnly, needsGitHub && !steps.contains("gh"));
        } catch (RuntimeException e) {
            return new Questions(true, false, needsGitHub);
        } finally {
            chosenAgent = chosen;
        }
    }

    /** Whether the services the full walk asks about are installed already, so it does not ask. */
    boolean servicesInstalledAlready() {
        return macOsRun ? macOsServicesInstalled() : proxyServiceStarting();
    }

    /** Whether this first run is a Mac's, as {@link #runFirstRun} and the welcome were told: the full walk's own steps read it. */
    boolean macOsRun = Platform.isMacOS();

    /**
     * Whether the full walk offers more agents: an agent was chosen, the example template is
     * isx's to write (a tpl-agent of the person's own is never written over) and there is another agent.
     */
    boolean offersMoreAgents() {
        return chosenAgent != null && !trustedTemplates().containsKey(ExampleTemplate.NAME) && codingAgentTools().size() > 1;
    }

    /** The full walk's question after the agent's account: which other agents the example template installs. */
    InitStep moreAgentsStep() {
        var title = ExampleTemplate.title(chosenAgent);
        return new InitStep("more-agents", "More Coding Agents", Lines.wrap("Other agents to install beside " + title
                + ", in the same instances. " + title + " stays the one an instance opens.").toArray(String[]::new),
                this::askMoreAgents, null);
    }

    /** Asks which other agents to add, then each one's own question (Pi's provider). Enter adds none. */
    void askMoreAgents() {
        var prompts = prompts();
        if (prompts == null) return;
        var found = probed().stream().map(HostAgentProbe.HostAgent::agent).collect(Collectors.toSet());
        var listed = agentsInListOrder(codingAgentTools().stream().filter(a -> a != chosenAgent).toList(), found);
        var options = listed.stream().map(a -> ExampleTemplate.title(a)
                + (found.contains(a.name()) ? " (found on " + Platform.thisComputer() + ")" : "")).toList();
        var input = CredentialSetup.readInput(prompts.chooseSeveral("Which other agents should isx set up?", options, "skip"));
        var chosen = new ArrayList<ToolSetup>();
        if (input.equalsIgnoreCase("all")) {
            chosen.addAll(listed);
        } else {
            for (var part : input.split(",")) {
                try {
                    int n = Integer.parseInt(part.strip());
                    if (n >= 1 && n <= listed.size() && !chosen.contains(listed.get(n - 1))) chosen.add(listed.get(n - 1));
                } catch (NumberFormatException e) {
                    // Not a number of the list: left out
                }
            }
        }
        if (chosen.isEmpty()) {
            Lines.wrap("Skipped. 'isx templates edit " + ExampleTemplate.NAME + "' adds an agent later.").forEach(l -> BuildOutput.note(line(l)));
            return;
        }
        var more = new ArrayList<ExampleTemplate.More>();
        for (var agent : chosen) {
            BuildOutput.ok(format("Added %s", line(ExampleTemplate.title(agent))));
            // Its own question, as the preferred agent's: the answer is its parameter in the template
            more.add(asAgent(new ExampleTemplate.More(agent, Map.of()), () -> {
                askAgentQuestion(prompts);
                if (agentAnswer != null) moreAnswers.put(agent.name(), agentAnswer);
                return new ExampleTemplate.More(agent, agentParams);
            }));
        }
        moreAgents = List.copyOf(more);
    }

    /** The recap's question for each agent the full walk added. */
    private static final String MORE_AGENT = "More agent";

    /** What each added agent answered to its own question (Pi's provider), by tool name, for the recap. */
    private final Map<String, String> moreAnswers = new java.util.HashMap<>();

    /** Each added agent's recap line: where it is in the recap, and the agent with its answer. */
    private final Map<Integer, String> moreLines = new java.util.LinkedHashMap<>();

    /** A piece of the first run's agent steps, which can fail as a credential step can. */
    interface AgentWork<T> {
        T run() throws Exception;
    }

    /**
     * Runs {@code work} with {@code more} in the preferred agent's place, alone in the example
     * template, so the steps written for {@link #chosenAgent} ask its question and set up its
     * account; what they recorded for the preferred agent is put back afterwards.
     */
    <T> T asAgent(ExampleTemplate.More more, AgentWork<T> work) {
        var agent = chosenAgent;
        var params = agentParams;
        var asked = agentQuestionAsked;
        var answer = agentAnswer;
        var others = moreAgents;
        var namespaces = List.copyOf(accountNamespaces);
        chosenAgent = more.agent();
        agentParams = more.params();
        agentQuestionAsked = false;
        moreAgents = List.of();
        try {
            return work.run();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        } finally {
            chosenAgent = agent;
            agentParams = params;
            agentQuestionAsked = asked;
            agentAnswer = answer;
            moreAgents = others;
            accountNamespaces.clear();
            accountNamespaces.addAll(namespaces);
        }
    }

    /** The full walk's services question, asked with the others, before the setup that installs them. */
    InitStep servicesQuestionStep() {
        return new InitStep("services-question", macOsRun ? "Services" : "Service",
                macOsRun ? macOsServicesHint() : proxyServiceHint(), () -> {
            var prompts = prompts();
            if (prompts == null) return;
            var mac = macOsRun;
            if (askYesNo(prompts, mac ? "Install the VM and proxy services?" : "Install the proxy service?", true)) {
                BuildOutput.step(mac ? "isx installs them with the rest of the setup." : "isx installs it with the rest of the setup.");
            } else {
                servicesDeclined = true;
                BuildOutput.step("Not installed. isx builds a template once the proxy runs.");
            }
        }, null);
    }

    /** The full walk's last question: which template the setup builds first. */
    InitStep firstTemplateStep() {
        return new InitStep("first-template", "First Template", Lines.wrap("A template is an image isx builds once."
                + " Each instance starts as a copy of it, so the first build takes minutes and an instance does not.")
                .toArray(String[]::new), this::askFirstTemplate, null);
    }

    /** The templates of the person's own that the full walk offers to build first: trusted, not built in, by name. */
    List<ImageDef> ownTemplates() {
        return trustedTemplates().values().stream()
                .filter(d -> !d.isBuiltIn() && !d.isDeprecated() && !ExampleTemplate.NAME.equals(d.getName()))
                .sorted(java.util.Comparator.comparing(ImageDef::getName)).toList();
    }

    /** Asks which template to build first: the example, which Enter takes, one of the person's own, or none for now. */
    void askFirstTemplate() {
        var prompts = prompts();
        if (prompts == null) return;
        var kept = trustedTemplates().get(ExampleTemplate.NAME);
        var example = chosenAgent == null ? "tpl-minimal" : ExampleTemplate.NAME;
        var agents = new ArrayList<String>();
        if (chosenAgent != null) agents.add(ExampleTemplate.title(chosenAgent));
        for (var more : moreAgents) agents.add(ExampleTemplate.title(more.agent()));
        var about = chosenAgent == null ? "A plain Linux system, without an agent."
                : kept != null ? "Your own, kept as it is."
                : OutputFormat.andList(agents) + " on a minimal Linux system. isx writes it, and it is yours to change.";
        var own = ownTemplates();
        var options = new ArrayList<String>();
        options.add(option(example + (chosenAgent != null && kept == null ? ", an example" : ""), about));
        for (var def : own) {
            var description = def.getDescription() == null || def.getDescription().isBlank() ? "Your own template."
                    : OutputFormat.oneLine(def.getDescription());
            options.add(option(OutputFormat.oneLine(def.getName()), description));
        }
        options.add(option("None for now", "Run 'isx build " + example + "' when you want it."));
        var answer = prompts.chooseDefault("Which template should isx build first?", options, null, 1);
        while (true) {
            if (answer == null) return;
            try {
                var n = answer.isBlank() ? 1 : Integer.parseInt(answer.strip());
                if (n == 1) return;
                if (n >= 2 && n <= own.size() + 1) {
                    ownTemplate = own.get(n - 2).getName();
                    if (!moreAgents.isEmpty()) {
                        // Said here, where it is decided: the agents added above were for the example
                        var added = OutputFormat.andList(moreAgents.stream().map(m -> ExampleTemplate.title(m.agent())).toList());
                        var name = OutputFormat.oneLine(ownTemplate);
                        Lines.wrap("isx builds " + name + " as it is, so it does not install " + added
                                + ". 'isx templates edit " + name + "' adds " + (moreAgents.size() == 1 ? "it" : "them")
                                + ". An account saved above is kept.").forEach(l -> BuildOutput.note(line(l)));
                    }
                    return;
                }
                if (n == options.size()) {
                    buildLater = true;
                    return;
                }
            } catch (NumberFormatException e) {
                // Asked again
            }
            prompts.say("Type a number from 1 to " + options.size() + ".");
            answer = prompts.ask(Prompts.choiceEnterTakes("1"));
        }
    }

    /** An option of a list: its label, then {@code about} under it, wrapped to the list's width. */
    private static String option(String label, String about) {
        return label + "\n" + String.join("\n", Lines.wrap(about, BOX_WIDTH - 12));
    }

    /** The first question: which agent isx sets this host up for. */
    InitStep agentStep() {
        return new InitStep("agent", "Your Coding Agent", new String[]{
                "Which coding agent do you prefer?",
                "You can change it later with 'isx agent'."}, this::askAgent, null);
    }

    /**
     * Asks for the agent. One found on this host is offered first and chosen by Enter; with none
     * found, the list is shown and Enter chooses nothing. "None for now" stores nothing.
     */
    void askAgent() {
        var prompts = prompts();
        var agents = codingAgentTools();
        var found = probed();
        var suggested = suggestedAgent();
        chosenAgent = suggested == null ? chooseAgent(prompts, agents) : confirmAgent(prompts, agents, suggested, found);
        if (chosenAgent == null) {
            BuildOutput.step("Skipped the agent for now.");
            BuildOutput.step(alone ? "isx did not write a template." : "Your first instance is a plain Linux system.");
            return;
        }
        var config = firstRunConfig();
        config.setPreferredAgent(chosenAgent.name());
        config.save();
        BuildOutput.ok(format("Preferred agent: %s", line(ExampleTemplate.title(chosenAgent))));
        askAgentQuestion(prompts);
    }

    /**
     * The first template's parameters the person chose for {@link #chosenAgent}: the answer to its
     * {@link ToolSetup#firstRunQuestion()}, empty for the defaults (#2536).
     */
    Map<String, String> agentParams = Map.of();

    /** Whether the agent's own question was asked, so its account step no longer says how to choose another provider. */
    private boolean agentQuestionAsked;

    /**
     * The answer to the agent's own question as the person gave it, for the recap: the label of
     * the choice they picked ("OpenAI"), or the name they typed. Null when nothing was asked or
     * answered. Not the parameter's value, which the person never saw.
     */
    private String agentAnswer;

    /**
     * Asks the chosen agent's own question (Pi's provider), which decides the account the next
     * step sets up. Not for a kept tpl-agent, which init does not write: its tools say already.
     */
    private void askAgentQuestion(Prompts prompts) {
        agentParams = Map.of();
        agentQuestionAsked = false;
        agentAnswer = null;
        var question = chosenAgent.firstRunQuestion();
        if (question == null || prompts == null || trustedTemplates().containsKey(ExampleTemplate.NAME)) return;
        agentQuestionAsked = true;
        var options = new ArrayList<>(question.choices().stream().map(ToolSetup.Choice::label).toList());
        if (question.other() != null) options.add(question.other().label());
        var def = chosenAgent.parameters().get(question.parameter());
        while (true) {
            // Enter chooses nothing, as on the agent list: isx never picks a vendor for the person
            var answer = prompts.choose(question.question(), options, null, null);
            if (answer == null) return;
            int n = -1;
            try {
                if (!answer.isBlank()) n = Integer.parseInt(answer.strip());
            } catch (NumberFormatException ignored) {
            }
            if (n >= 1 && n <= question.choices().size()) {
                var choice = question.choices().get(n - 1);
                var value = choice.value();
                if (value != null) agentParams = Map.of(question.parameter(), value);
                // The label the person picked from the list, its first line
                agentAnswer = choice.label().lines().findFirst().orElse(null);
                return;
            }
            if (question.other() != null && n == options.size()) {
                var value = askParameterValue(prompts, question.other().value(), question.parameter(), def);
                if (value == null) return;
                if (!value.isEmpty()) {
                    agentParams = Map.of(question.parameter(), value);
                    // A name the person typed is shown as typed
                    agentAnswer = value;
                    return;
                }
                continue;
            }
            prompts.say("Type a number from 1 to " + options.size() + ".");
        }
    }

    /** Words a YAML reader takes for null or a boolean, which tpl-agent.yaml writes unquoted. */
    private static final Set<String> YAML_NON_STRINGS = Set.of("null", "true", "false", "yes", "no", "on", "off", "y", "n");

    /** A value typed for {@code parameter}, until {@code def} takes it: empty to choose again, null at EOF. */
    private static String askParameterValue(Prompts prompts, String ask, String parameter,
                                             dev.incusspawn.tool.ToolDef.ParameterDef def) {
        while (true) {
            var answer = prompts.ask(ask);
            if (answer == null) return null;
            var value = answer.strip();
            if (value.isEmpty()) return "";
            // A plain YAML word the template would read as no string ('null', 'true') is not a name
            if (YAML_NON_STRINGS.contains(value)) {
                prompts.say("'" + value + "' is not a name " + parameter + " can take.");
                continue;
            }
            if (def == null || dev.incusspawn.tool.ParameterResolver.validateValue(parameter, value, def).isEmpty()) return value;
            prompts.say("Use lowercase letters, digits, - and _, a letter first.");
        }
    }

    private ToolSetup confirmAgent(Prompts prompts, List<ToolSetup> agents, ToolSetup suggested,
                                   List<HostAgentProbe.HostAgent> found) {
        var title = ExampleTemplate.title(suggested);
        var seen = found.stream().filter(a -> a.agent().equals(suggested.name())).findFirst();
        prompts.say(seen.isPresent() ? "Found " + title + " on " + dev.incusspawn.Platform.thisComputer() + "."
                : "Your preferred agent is " + title + ".");
        BuildOutput.gap();
        // Each answer says what it does, as the account step's do (#2528)
        prompts.say("Use " + title + "?");
        prompts.say("  Y  yes");
        prompts.say("  o  choose another agent");
        prompts.say("  n  no agent for now");
        while (true) {
            var answer = prompts.ask(Prompts.choiceEnterTakes("Y"));
            if (answer == null) return null;
            switch (answer.strip().toLowerCase(java.util.Locale.ROOT)) {
                case "", "y", "yes" -> {
                    return suggested;
                }
                case "n", "no" -> {
                    return null;
                }
                case "o", "other" -> {
                    return chooseAgent(prompts, agents);
                }
                default -> prompts.say("Please answer y, o or n.");
            }
        }
    }

    /**
     * The list of agents and "None for now", shown once, until one is chosen: an answer that is
     * no number of the list is asked again, and EOF chooses none.
     */
    private ToolSetup chooseAgent(Prompts prompts, List<ToolSetup> agents) {
        var found = probed().stream().map(HostAgentProbe.HostAgent::agent).collect(Collectors.toSet());
        var listed = agentsInListOrder(agents, found);
        var options = new ArrayList<String>();
        for (var agent : listed) {
            options.add(ExampleTemplate.title(agent)
                    + (found.contains(agent.name()) ? " (found on " + dev.incusspawn.Platform.thisComputer() + ")" : ""));
        }
        options.add("None for now\n" + (alone ? "isx does not write a template." : "A plain instance, without an agent or an account."));
        var answer = prompts.choose("isx can set up these agents:", options, null, null);
        while (true) {
            if (answer == null) return null;
            try {
                var n = Integer.parseInt(answer.strip());
                if (n >= 1 && n <= listed.size()) return listed.get(n - 1);
                if (n == listed.size() + 1) return null;
            } catch (NumberFormatException e) {
                // Asked again
            }
            prompts.say("Type a number from 1 to " + options.size() + ".");
            answer = prompts.ask(Prompts.choice());
        }
    }

    /**
     * The agents as the list shows them: those found on this computer first, then the others,
     * each group by the name shown, so a person finds theirs without reading every line and no
     * order of isx's own ranks one above another (#2528).
     */
    static List<ToolSetup> agentsInListOrder(List<ToolSetup> agents, java.util.Set<String> found) {
        return agents.stream()
                .sorted(java.util.Comparator.comparing((ToolSetup a) -> !found.contains(a.name()))
                        .thenComparing(ExampleTemplate::title, String.CASE_INSENSITIVE_ORDER))
                .toList();
    }

    /**
     * The credentials the first template for {@link #chosenAgent} lacks, as a build of it would
     * find them: through the credentials its tools declare, so no agent's namespace is named here.
     */
    Map<CredentialCheck.Missing, List<String>> agentGaps() {
        return templateGaps(false);
    }

    /**
     * The GitHub account the first template lacks when it is not the agent's own, which
     * {@link #agentGaps} leaves to the GitHub step: a tpl-agent an earlier run wrote can list gh,
     * and the build inside init does not warn of it, so the closing box names it (#2528).
     */
    String gitHubGapCommand() {
        if (chosenAgent == null) return null;
        return templateGaps(true).keySet().stream().map(CredentialCheck.Missing::command).findFirst().orElse(null);
    }

    /** The first template's gaps: the agent's own when {@code gitHub} is false, else GitHub's alone. */
    private Map<CredentialCheck.Missing, List<String>> templateGaps(boolean gitHub) {
        try {
            var config = SpawnConfig.load();
            var trusted = trustedTemplates();
            var defs = withFirstTemplate(trusted, config);
            var loader = ToolDefLoader.withoutProjectTools(config.getSearchPaths());
            var gaps = new LinkedHashMap<>(CredentialCheck.missingByCredential(config, List.of(firstTemplateName()), defs, loader));
            // GitHub's account is the GitHub step's, with a header of its own, unless it is the only
            // account the agent spends (Copilot): a tpl-agent an earlier run wrote can list gh (#2528).
            // The agent is the one the template installs, a kept Copilot when Claude was chosen, as the closing box sorts them
            var agentNamespaces = templateAgentNamespaces(templateAgent(trusted), trusted);
            if (chosenAgent != null && !agentNamespaces.contains(dev.incusspawn.tool.GhSetup.NAMESPACE)) {
                var tools = loader.allToolSetups();
                gaps.keySet().removeIf(g -> "gh".equals(CredentialCheck.stepTool(g, tools)) != gitHub);
            } else if (gitHub) {
                gaps.clear();
            }
            return gaps;
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /**
     * {@code trusted} with the first template among them, as init will write it when it is not there yet.
     * Trusted only, as the first template is: a project's tpl-agent never decides an account here.
     */
    private Map<String, ImageDef> withFirstTemplate(Map<String, ImageDef> trusted, SpawnConfig config) throws IOException {
        var defs = new LinkedHashMap<>(trusted);
        if (ownTemplate == null) defs.putIfAbsent(ExampleTemplate.NAME, firstTemplate(defs, chosenAgent, agentParams, moreAgents, config));
        return defs;
    }

    private static final String CLAUDE_SUBSCRIPTION_GUIDE =
            "https://isx.run/docs/agents#using-a-claude-subscription";

    /**
     * Says, among the questions, what a tool of the first template cannot do with an account it
     * is given: Pi or opencode on a Claude subscription. The build inside init would say it only
     * once the questions are over; it is handed what was said here, and says the rest.
     */
    private void warnOfFirstTemplateAccounts() {
        if (chosenAgent == null && ownTemplate == null) return;
        credentials.accountWarnings.sayOfTemplates(this::firstTemplateWarnings, (warning, templates) -> {
            if (!SpawnConfig.ClaudeConfig.NAMESPACE.equals(warning.namespace())) {
                Lines.warnWrapped(warning.message(), warning.details().toArray(String[]::new));
                return;
            }
            // Its other details change and build a template, which this run has not explained yet
            var details = new ArrayList<TerminalText>();
            var wrapped = Lines.wrap(warning.message(), Lines.WIDTH - 2);
            for (var line : wrapped.subList(1, wrapped.size())) details.add(line(line));
            for (var line : Lines.wrap(warning.details().getFirst(), Lines.WIDTH - 2)) details.add(line(line));
            details.add(literal("To use an API key instead, see:"));
            details.add(line(CLAUDE_SUBSCRIPTION_GUIDE));
            BuildOutput.warn(line(wrapped.getFirst()), details.toArray(TerminalText[]::new));
        });
    }

    /**
     * In the continuation under {@code sg}: its parent ended the questions with
     * {@link #warnOfFirstTemplateAccounts}, so its build does not say the same again (#3614).
     */
    private void recordFirstTemplateWarningsSaid() {
        if (chosenAgent == null && ownTemplate == null) return;
        credentials.accountWarnings.sayOfTemplates(this::firstTemplateWarnings, (warning, templates) -> { });
    }

    private Map<ToolSetup.CredentialWarning, List<String>> firstTemplateWarnings() throws IOException {
        var config = SpawnConfig.load();
        return CredentialCheck.warningsByTemplate(config, List.of(firstTemplateName()),
                withFirstTemplate(trustedTemplates(), config), trustedToolLoader().allToolSetups());
    }

    /** Says why {@link #chosenAgent}'s account is not asked for, when it lacks none; returns the recap's word for it. */
    private String sayAccountNotAsked() {
        if (agentQuestionAsked && chosenAgent.credentialNamespaces(agentParams).isEmpty()) {
            // A local provider or another gateway: warn against pasting keys inside the machine
            var provider = OutputFormat.oneLine(agentParams.getOrDefault("provider", "that provider"));
            // In plain words: the first run has not introduced the proxy (#2528)
            Lines.step("If " + provider + " uses an API key, keep it on " + dev.incusspawn.Platform.thisComputer()
                    + ". A custom isx tool can add it to each request from there:");
            BuildOutput.step(TerminalText.link("https://isx.run/docs/tools#proxy-credentials"));
            return "not managed here";
        }
        BuildOutput.note(format("%s's account is set up already.", line(ExampleTemplate.title(templateAgent()))));
        return "set up already";
    }

    /** The step that sets up the account {@code agent} spends, and verifies it; the person may skip it. */
    InitStep agentCredentialStep(ToolSetup agent) {
        var title = ExampleTemplate.title(agent);
        return new InitStep("agent-credential", title + " Account", accountHint(title), this::setUpAgentCredential, null);
    }

    /** The agent account step's hint: whose account it is, and where its credential stays (#2528). */
    static String[] accountHint(String title) {
        var stays = "Its credential stays on " + dev.incusspawn.Platform.thisComputer() + ".";
        var never = "Instances never get it.";
        var first = "The account " + title + " uses inside instances.";
        // One line when it fits the frame under the hint's bar: on neither platform with today's words
        return (stays + " " + never).length() <= BOX_WIDTH - 4 ? new String[]{first, stays + " " + never}
                : new String[]{first, stays, never};
    }

    /**
     * Runs the credential step of each account the first template lacks, as {@code isx account
     * add} runs it. A subscription login of Claude Code found on this host answers which kind of
     * account to set up, and is re-issued with {@code claude setup-token}, never copied.
     */
    void setUpAgentCredential() throws Exception {
        var tools = trustedToolLoader().allToolSetups();
        var agent = templateAgent();
        // An account kind only another agent can use is not offered (#2528); only in this step,
        // so a later step of --all decides it for its own tool
        credentials.agent = agent.name();
        try {
            setUpAgentCredential(agent, tools);
        } finally {
            credentials.agent = null;
        }
    }

    private void setUpAgentCredential(ToolSetup agent, Map<String, ToolSetup> tools) throws Exception {
        var ran = new java.util.HashSet<String>();
        accountNamespaces.clear();
        // A kept template that names providers itself asked for its accounts: they are no default (#2674)
        var templateChose = !templateAgentNamespaces(agent).equals(agent.credentialNamespaces(Map.of()));
        for (var gap : agentGaps().keySet()) {
            var step = CredentialCheck.stepTool(gap, tools);
            if (step != null && !ran.add(step)) continue;
            if (step != null) accountNamespaces.add(namespaceOf(tools.get(step), step));
            if (step != null && !step.equals(agent.name()) && !"antigravity".equals(agent.name())) {
                sayWhoseAccount(agent, tools.get(step), step, agentQuestionAsked || templateChose);
            }
            if (step == null) {
                BuildOutput.note(format("%s: %s", line(gap.credential()), line(CredentialCheck.remedy(List.of(gap)))));
            } else if (step.equals("gh")) {
                // The first run's GitHub question, which then is not asked a second time
                gitHubAsked = true;
                offerGitHub();
            } else if (step.equals("claude") && claudeSubscriptionFound()) {
                var prompts = consoleOrExplain();
                if (prompts != null) credentials.setupClaudeSubscription(firstRunConfig(), prompts);
            } else if (step.equals("claude") && "claude".equals(agent.name()) && localAgentSignIn("claude", HostAgentProbe.Kind.API_KEY)) {
                var prompts = consoleOrExplain();
                if (prompts != null) credentials.setupClaudeLocalApiKey(firstRunConfig(), prompts);
            } else if (step.equals("codex") && "codex".equals(agent.name()) && localAgentSignIn("codex", HostAgentProbe.Kind.SUBSCRIPTION)) {
                var prompts = consoleOrExplain();
                if (prompts != null) credentials.setupCodexLocalChatGpt(firstRunConfig(), prompts);
            } else if (step.equals("codex") && "codex".equals(agent.name()) && localAgentSignIn("codex", HostAgentProbe.Kind.API_KEY)) {
                var prompts = consoleOrExplain();
                if (prompts != null) credentials.setupCodexLocalApiKey(firstRunConfig(), prompts);
            } else if (step.equals("gemini-cli") && "antigravity".equals(agent.name()) && localAgentSignIn("antigravity", HostAgentProbe.Kind.SUBSCRIPTION)) {
                var prompts = consoleOrExplain();
                if (prompts != null) credentials.setupAntigravityLocalGoogle(firstRunConfig(), prompts);
            } else {
                credentialStep(step, tools.get(step), tools, SpawnConfig.load()).run().run();
            }
        }
    }

    /** Whether the GitHub question was asked as the agent's own account, so it is not asked again. */
    private boolean gitHubAsked;

    /**
     * The credential namespaces the account step asked for in this run, for the recap: what the
     * step filled, never what the agent could use. Pi can use three providers' accounts and
     * the step sets up one.
     */
    private final Set<String> accountNamespaces = new java.util.LinkedHashSet<>();

    /** The namespace {@code step}'s tool keeps its credential in, the step's own name when it declares none. */
    private static String namespaceOf(ToolSetup owner, String step) {
        var proxy = owner == null ? null : owner.proxy();
        return proxy == null || proxy.getConfigNamespace().isBlank() ? step : proxy.getConfigNamespace();
    }

    /**
     * Before the step of an account that is not the agent's own: whose it is, since the questions
     * that follow name another product (Pi is asked about Claude), and for an agent with a
     * {@code provider}, how to spend another provider's account instead.
     */
    private static void sayWhoseAccount(ToolSetup agent, ToolSetup owner, String step, boolean providerChosen) {
        var title = ExampleTemplate.title(agent);
        var proxy = owner == null ? null : owner.proxy();
        var namespace = proxy == null || proxy.getConfigNamespace().isBlank() ? step : proxy.getConfigNamespace();
        // Another tool of a kept template (gh beside Claude Code) lacks its own account, not the agent's
        if (!agent.credentialNamespaces().contains(namespace)) return;
        // Only the account the agent spends with no provider set is its default: a kept template may name another
        // and one the person just chose needs no word on choosing another (#2536)
        var byDefault = !providerChosen && agent.parameters().containsKey("provider")
                && agent.credentialNamespaces(Map.of()).contains(namespace);
        var shown = CredentialSetup.accountName(namespace);
        // "an OpenAI account", "a Claude account"
        var article = "AEIOUaeiou".indexOf(shown.charAt(0)) >= 0 ? "an " : "a ";
        if (byDefault) {
            BuildOutput.step(format("%s works with several providers, and isx sets it up", line(title)));
            BuildOutput.step(format("with %s account first. To use another provider,", line(article + shown)));
            BuildOutput.step("choose None for now here, then see:");
            var anchor = agent.name().equals("pi") ? "pi-coding-agent" : agent.name();
            BuildOutput.step(TerminalText.link("https://isx.run/docs/agents#" + anchor));
        } else {
            Lines.step(shown.equals("GitHub")
                    ? title + " signs in with a GitHub account. Everything the agent does on GitHub is published"
                            + " under that same account's name."
                    : title + " uses " + article + shown + " account.");
        }
        // The question that follows opens with a gap of its own
    }


    /**
     * config.yaml for a first-run step that saves it, read strictly: {@code load()} reads a broken
     * file as empty, and saving that would drop every account in it. The run reads it before its
     * first question, and each step that saves reads it again itself, since the file can change
     * while a question waits on the person.
     */
    static SpawnConfig firstRunConfig() {
        return SpawnConfig.loadToChange("run 'isx init' again");
    }

    /** Whether Claude Code on this host is signed in with a subscription. */
    boolean claudeSubscriptionFound() {
        return localAgentSignIn("claude", HostAgentProbe.Kind.SUBSCRIPTION);
    }

    /** Whether {@link #probeAgents} found {@code agent} signed in on this computer with {@code kind}. */
    boolean localAgentSignIn(String agent, HostAgentProbe.Kind kind) {
        // A key in the environment is not a sign-in of the agent's: its step would say so falsely
        return probed().stream().anyMatch(a -> a.agent().equals(agent) && a.signedIn() && a.kind() == kind
                && (a.foundIn() == null || !a.foundIn().startsWith("$")));
    }

    /** Whether {@link #probeAgents} found {@code agent} signed in with {@code kind}, its environment included. */
    private boolean agentSignedIn(String agent, HostAgentProbe.Kind kind) {
        return probed().stream().anyMatch(a -> a.agent().equals(agent) && a.signedIn() && a.kind() == kind);
    }

    /** The GitHub question: an account for the agent, which the person may skip. */
    boolean offerGitHub() {
        var prompts = consoleOrExplain();
        credentials.noAgent = firstRun && chosenAgent == null;
        // The agent the build installs decides the Copilot guidance, not the one chosen
        var agent = templateAgent();
        credentials.forCopilot = isCopilot(agent);
        credentials.copilotSignedInHere = credentials.forCopilot && agentSignedIn("copilot", HostAgentProbe.Kind.SUBSCRIPTION);
        try {
            return prompts != null && credentials.offerGitHubForAgent(firstRunConfig(), prompts, ghLogin());
        } finally {
            credentials.copilotSignedInHere = false;
        }
    }

    /**
     * The host's plumbing in a first run, in order, the services last: what today's walk runs
     * that asks nothing. DNS is among them, since no step before it adds a search path.
     */
    List<InitStep> firstRunPlumbing(boolean macOs, AtomicBoolean installed) {
        return macOs ? macOsFirstRunPlumbing(installed) : linuxFirstRunPlumbing(installed);
    }

    private List<InitStep> macOsFirstRunPlumbing(AtomicBoolean installed) {
        var steps = new ArrayList<>(macOsSetup());
        steps.addAll(List.of(gitRemoteHelper(), dnsStep(), macOsServicesStep(installed)));
        return steps;
    }

    private List<InitStep> linuxFirstRunPlumbing(AtomicBoolean installed) {
        var steps = new ArrayList<>(linuxSetup());
        steps.addAll(List.of(gitRemoteHelper(), dnsStep(), proxyServiceStep(installed)));
        return steps;
    }

    /**
     * Every step a first run runs, for the test that holds none is dropped: the questions, the
     * dependencies on Linux or the VM on macOS, then the plumbing. The agent's account is listed
     * for the first coding agent.
     */
    List<InitStep> firstRunSteps(boolean macOs) {
        var steps = new ArrayList<>(List.of(agentStep(), agentCredentialStep(codingAgentTools().getFirst()),
                gitHubStep(new AtomicBoolean())));
        steps.add(macOs ? incusVm() : dependencies());
        steps.addAll(firstRunPlumbing(macOs, new AtomicBoolean()));
        return steps;
    }

    /**
     * The GitHub question, which records in {@code saved} whether an account was saved. Its hint
     * says what the account is to other people, the name everything is published under, and
     * with it the reason for the option the list recommends, before the list (#2528): "acts on
     * GitHub as this account" named no account yet, and "its name" could be the agent's.
     */
    InitStep gitHubStep(AtomicBoolean saved) {
        return new InitStep("github", "GitHub Account", Lines.wrap(chosenAgent == null
                ? "Everything done on GitHub from an instance is published under one account's name: commits,"
                        + " pull requests, issues, comments. With a separate account, other people can tell that work from yours."
                : "Everything the agent does on GitHub is published under one account's name: commits, pull requests,"
                        + " issues, comments. With a separate account for the agent, other people can tell what the agent"
                        + " wrote from what you wrote.").toArray(String[]::new),
                () -> saved.set(offerGitHub()), null);
    }

    /** Runs {@code steps} from the {@code done}th in the one block of plumbing, since none asks. */
    void runPlumbing(List<InitStep> steps, int done) throws Exception {
        allPlumbing = true;
        // One line per outcome on the screen, the details and the host commands' output in the log (#2528)
        // The proxy service's lifecycle lines stay in its log, not between the steps
        var quiet = dev.incusspawn.proxy.ProxyLog.setSuppressStderr(true);
        try (var details = BuildOutput.bind(dev.incusspawn.util.Output.detailsLogged(BuildOutput.current(), ClientLog::debug))) {
            try {
                for (var step : steps.subList(done, steps.size())) begin(step);
            } finally {
                closePlumbingBlock();
            }
        } finally {
            dev.incusspawn.proxy.ProxyLog.setSuppressStderr(quiet);
            allPlumbing = false;
        }
    }

    /** Whether {@link #begin} shows every step in the block of plumbing, as a first run's do. */
    private boolean allPlumbing;

    /**
     * After the plumbing: the first template written and built, the completion message, then the
     * offer to open the agent. Another command's init ({@link #requireInit}) writes the template
     * and builds nothing, and nothing is built while the proxy is not running.
     */
    CommandResult finishFirstRun(boolean macOs, boolean servicesInstalled, boolean continued) throws Exception {
        var template = prepareFirstTemplate();
        var agent = templateAgent();
        var project = projectLayer(template);
        // Every account the template lacks, not only the one skipped: the build inside init does not warn of them (#2528)
        if (chosenAgent != null || ownTemplate != null) {
            try {
                // The agent's own accounts apart from those another tool of a kept tpl-agent needs, GitHub's included
                var namespaces = templateAgentNamespaces(agent);
                var own = new ArrayList<String>();
                var other = new ArrayList<String>();
                for (var gap : agentGaps().keySet()) {
                    var command = gap.command();
                    // A remedy that is not an account step (isx init) stays with the agent's
                    var list = !command.startsWith(ACCOUNT_ADD) || namespaces.contains(command.substring(ACCOUNT_ADD.length())) ? own : other;
                    if (!list.contains(command)) list.add(command);
                }
                var gitHub = gitHubGapCommand();
                // Only when the template's agent does not spend GitHub: a kept Copilot's is among its own gaps above
                if (gitHub != null && !own.contains(gitHub) && !other.contains(gitHub)) other.add(gitHub);
                agentAccountCommands = List.copyOf(own);
                otherAccountCommands = List.copyOf(other);
            } catch (RuntimeException e) {
                // Only advice, as the build's own check is: the branch reports a missing account itself
                ClientLog.warn("Missing-credential check skipped: " + e);
            }
        }
        var built = false;
        // Whether the box says it is built: so when init holds back one built before, which it does not open here
        var shownBuilt = false;
        var buildFailed = false;
        if (automatic) {
            // The command that started init carries on with its own work
        } else if (buildLater) {
            // The full walk's answer: the closing box names the build command
            shownBuilt = templateBuilt(template);
        } else if (project != null) {
            // A build here would read the cloned repository's definition in place of the person's
            var builtAlready = templateBuilt(template);
            // The details at the width of the frame, under the warning's indent (#2528)
            var details = new ArrayList<>(Lines.wrap("The project in " + project
                    + " defines a template or tool that " + template + " uses, and a build in this directory would use"
                    + " the project's in place of yours.", Lines.WIDTH - 2));
            details.addAll(Lines.wrap((builtAlready ? "Open it with 'isx branch <name> --from " : "Run 'isx build ")
                    + template + "' from a directory without its own .incus-spawn/.", Lines.WIDTH - 2));
            BuildOutput.warn(format(builtAlready ? "%s is built, and isx does not open it here" : "isx did not build %s here",
                    line(template)), eachLine(details));
            built = false;
            shownBuilt = builtAlready;
        } else if (!servicesInstalled) {
            // One built before is still said to be built, though nothing opens it without the proxy
            shownBuilt = templateBuilt(template);
            BuildOutput.note(format(shownBuilt ? "%s is built. isx does not open it: the proxy is not running."
                    : "isx did not build %s: the proxy is not running.", line(template)));
        } else if (templateBuilt(template)) {
            built = true;
        } else {
            buildFailed = buildTemplate(template) != 0;
            built = !buildFailed;
        }
        var services = macOs ? (servicesInstalled ? Services.INSTALLED : Services.START_VM_AND_PROXY)
                : linuxServices(servicesInstalled);
        // The name the offer branches, so the command printed is the one that works
        var instance = firstInstanceName();
        var message = firstRunNextSteps(new Closing(services, template, built || shownBuilt, buildFailed,
                agent == null ? null : ExampleTemplate.title(agent), agentAccountCommands, otherAccountCommands,
                agent == null ? List.of() : agent.firstStartNote(SpawnConfig.load()),
                answers.noIdentity(), instance, !all));
        var lines = new ArrayList<>(message.box());
        if (project != null) {
            // In this directory the commands would read the project's definitions, as the warning says
            // Under each command a build here would read the project for: the build and the branch
            for (var command : List.of(line("isx build " + template).text(), line("isx branch " + instance).text())) {
                var at = lines.indexOf(lines.stream().filter(l -> l.text().contains(command)).findFirst().orElse(null));
                if (at < 0) continue;
                // At the command's indent, which is deeper when the steps are numbered
                var shown = lines.get(at).text();
                lines.add(at + 1, line(shown.substring(0, shown.indexOf(command)) + "(from a directory without its own .incus-spawn/)"));
            }
        }
        if (continued) lines.addAll(groupPending());
        printClosing(message.title(), lines, message.later());
        var prompts = prompts();
        if (built && agent != null && agentAccountCommands.isEmpty() && otherAccountCommands.isEmpty() && !automatic && prompts != null
                && askYesNo(prompts, "Run 'isx branch " + instance + " --from " + template + "' now?", true)) {
            return CommandResult.valueOf(openAgent(template, instance));
        }
        return CommandResult.valueOf(buildFailed ? 1 : 0);
    }

    /**
     * The project directory whose {@code .incus-spawn/} defines a layer of {@code template}'s chain
     * as a build in the working directory reads it, or null when none does. init then builds and
     * opens nothing: that layer is a cloned repository's, not the person's.
     */
    java.nio.file.Path projectLayer(String template) {
        var here = templatesHere();
        var def = here.get(template);
        if (def == null) return null;
        var chain = ImageDef.chain(def, here);
        var layer = chain.stream().map(ImageDef::getProjectRoot)
                .filter(java.util.Objects::nonNull).findFirst().orElse(null);
        if (layer != null) return layer;
        // A project's .incus-spawn/tools/ overrides a tool of the chain for a build here as well,
        // one a listed tool requires included (Antigravity CLI's agent-cli-tools)
        var projectTools = projectToolsHere();
        for (var tool : chainTools(chain, toolsHere())) {
            if (projectTools.contains(tool)) return workingDirectory();
        }
        return null;
    }

    /** The directory isx runs in, whose project a build here reads; tests answer a fixed one, so no transcript names the checkout. */
    Path workingDirectory() {
        return Path.of("").toAbsolutePath();
    }

    /** Every tool a build of {@code chain} installs: each layer's own, and what they require, resolved through {@code tools}. */
    static Set<String> chainTools(List<ImageDef> chain, Map<String, ToolSetup> tools) {
        var names = new LinkedHashSet<String>();
        for (var layer : chain) {
            for (var tool : layer.getTools()) ToolSetup.addWithRequires(tool.getName(), tools, names);
        }
        return names;
    }

    /** The tools a build in this directory reads, a project's own included; tests answer them instead. */
    Map<String, ToolSetup> toolsHere() {
        return new ToolDefLoader(SpawnConfig.load().getSearchPaths()).allToolSetups();
    }

    /** The tools a build in this directory reads from a project's {@code .incus-spawn/tools/}; tests answer them instead. */
    Set<String> projectToolsHere() {
        return new ToolDefLoader(SpawnConfig.load().getSearchPaths()).projectLocalToolNames();
    }

    /**
     * Writes {@code tpl-agent.yaml} for the chosen agent, unless a trusted definition of that
     * name exists, which is then the one built: a second would make the build refuse both.
     *
     * @return the template to build: {@code tpl-agent}, or {@code tpl-minimal} with no agent
     */
    String prepareFirstTemplate() throws IOException {
        // One of the person's own, chosen in the full walk: built as it is, and nothing is written
        if (ownTemplate != null) return ownTemplate;
        if (chosenAgent == null) return "tpl-minimal";
        if (trustedTemplates().containsKey(ExampleTemplate.NAME)) {
            var agent = templateAgent();
            // Said only when it changes what the person gets: one that installs the agent chosen goes unsaid (#2528)
            if (agent != chosenAgent) {
                // Within the frame, as every line of the first run (#2528)
                var lines = Lines.wrap("Kept your own " + ExampleTemplate.NAME + " as it is; it installs "
                        + ExampleTemplate.title(agent) + ", not " + ExampleTemplate.title(chosenAgent) + ".");
                lines.forEach(l -> BuildOutput.note(line(l)));
            }
        } else {
            // The closing box says what it is and how to change it (#2528); it lists gh with a GitHub account (#2535)
            ExampleTemplate.write(ExampleTemplate.file(), chosenAgent, ExampleTemplate.hasGitHubAccount(SpawnConfig.load()), agentParams, moreAgents);
        }
        return ExampleTemplate.NAME;
    }

    /** Builds {@code template} as {@code isx build} does, asking for no account: the run just asked. Tests record it instead. */
    int buildTemplate(String template) throws Exception {
        var build = newBuild();
        build.names = List.of(template);
        build.askForAccounts = false;
        build.warnMissingAccounts = false;
        build.accountWarnings = credentials.accountWarnings;
        // As the block of setup: one line per outcome, the details in the log (#2528)
        var quiet = dev.incusspawn.proxy.ProxyLog.setSuppressStderr(true);
        try (var details = BuildOutput.bind(dev.incusspawn.util.Output.detailsLogged(BuildOutput.current(), ClientLog::debug))) {
            return build.doExecute().getResultValue();
        } finally {
            dev.incusspawn.proxy.ProxyLog.setSuppressStderr(quiet);
        }
    }

    /** The build {@link #buildTemplate} runs; a transcript's runs over a host of the test's. */
    BuildCommand newBuild() {
        return new BuildCommand();
    }

    /** Branches the first instance of {@code template}, which opens its agent; tests record it instead. */
    int openAgent(String template, String instance) throws Exception {
        var branch = newBranch();
        branch.name = instance;
        branch.source = template;
        branch.accountWarnings = credentials.accountWarnings;
        return branch.doExecute().getResultValue();
    }

    /** The branch {@link #openAgent} runs; overridden by tests. */
    BranchCommand newBranch() {
        return new BranchCommand();
    }

    /** {@code my-first}, or the first {@code my-first-<n>} no instance has. */
    String firstInstanceName() {
        for (int n = 1; ; n++) {
            var name = n == 1 ? "my-first" : "my-first-" + n;
            try {
                if (!incus.exists(name)) return name;
            } catch (RuntimeException e) {
                // Incus does not answer: the branch says so itself
                return name;
            }
        }
    }

    /** What a first run's closing message is told of the run. */
    record Closing(Services services, String template, boolean built, boolean buildFailed, String agent,
                   List<String> accountCommands, List<String> otherCommands, List<String> firstStart, boolean noIdentity, String instance, boolean listLater) {}

    /** The closing message: the box's title and lines, then the lines under it, for later. */
    record ClosingMessage(String title, List<TerminalText> box, List<TerminalText> later) {}

    /** The guide the closing message links: what to set up after a first run, each with its own guide. */
    static final String NEXT_GUIDE = "https://isx.run/guides/next";

    /**
     * The first run's closing message (#2528). The box holds the result and the one next
     * command; when more is left, the steps in the order they have to be done, one command to
     * a line: start the services, build the template, add the agent's account, open it.
     * Under the box, what the person may want later, and the one line that bridges "isx
     * machine" to the "instance" of isx's commands and docs.
     */
    static ClosingMessage firstRunNextSteps(Closing c) {
        var plain = c.agent() == null;
        var steps = new ArrayList<List<String>>();
        if (c.services().label != null) {
            // The first run's own words for what the short label of the other boxes says
            var label = c.services() == Services.START_VM_AND_PROXY ? "Start the VM and the proxy" : c.services().label;
            var start = new ArrayList<>(List.of(label + ":", c.services().command));
            if (c.services().holdsTerminal()) start.add("(the proxy keeps this terminal: open another one)");
            steps.add(start);
        }
        if (!c.built()) {
            steps.add(List.of(c.buildFailed() ? "Fix the error above, then build " + c.template() + ":" : "Build " + c.template() + ":",
                    "isx build " + c.template()));
        }
        if (!c.accountCommands().isEmpty()) {
            var add = new ArrayList<>(List.of("Add " + c.agent() + (c.accountCommands().size() == 1 ? "'s account:" : "'s accounts:")));
            add.addAll(c.accountCommands());
            steps.add(add);
        }
        var gitHubStep = c.otherCommands().equals(List.of(ACCOUNT_ADD + "github"));
        if (!c.otherCommands().isEmpty()) {
            var add = new ArrayList<>(List.of(gitHubStep ? "Add a GitHub account:"
                    : "Add the " + (c.otherCommands().size() == 1 ? "account " : "accounts ") + c.template() + "'s other tools need:"));
            add.addAll(c.otherCommands());
            steps.add(add);
        }
        var open = new ArrayList<>(List.of(plain ? "Open a new instance:" : "Open " + c.agent() + " in a new instance:",
                "isx branch " + c.instance() + " --from " + c.template()));
        open.addAll(c.firstStart());
        steps.add(open);

        var ready = steps.size() == 1;
        var box = new ArrayList<TerminalText>();
        if (!c.built()) {
            // Where "template" is explained, built or not (#2528)
            var what = c.template() + (c.buildFailed() ? " did not build. It is" : " is") + " a template that makes "
                    + (plain ? "plain instances." : "instances with " + c.agent() + ".");
            for (var line : Lines.wrap(what, BOX_WIDTH - 6)) box.add(line("   " + line));
        } else {
            // Where "template" is explained (#2528)
            box.add(line("   " + c.template() + " is built: a template that makes "
                    + (plain ? "plain" : "instances")));
            box.add(line("   " + (plain ? "instances." : "with " + c.agent() + ".")));
        }
        // The title counts what is left; the steps follow it
        for (int i = 0; i < steps.size(); i++) {
            var step = steps.get(i);
            if (i > 0 || !box.isEmpty()) box.add(literal(""));
            // Numbered only when there is an order to keep
            var number = ready ? "" : (i + 1) + ". ";
            box.add(line("   " + number + step.getFirst()));
            for (var more : step.subList(1, step.size())) box.add(line("   " + " ".repeat(number.length()) + "  " + more));
        }
        if (c.noIdentity()) {
            box.add(literal(""));
            box.add(literal("   Git in instances refuses to commit until it has a"));
            // A step above already gives the command
            box.add(literal(c.otherCommands().contains(ACCOUNT_ADD + "github") || c.accountCommands().contains(ACCOUNT_ADD + "github")
                    ? "   name: a GitHub account gives it one." : "   name: 'isx account add github' gives it one."));
        }

        var later = new ArrayList<TerminalText>();
        later.add(literal("Later:"));
        later.add(laterLine("Return to it", line("isx shell " + c.instance())));
        later.add(laterLine("See your instances", literal("isx")));
        if (!plain) later.add(laterLine("Change " + c.template(), line("isx templates edit " + c.template())));
        // The agent writes a template of the person's project with them (#3339), when the workshop runs it
        if (!plain && WorkshopAgent.titled(c.agent()) != null) {
            // Without --from it starts from tpl-agent alone, which one who chose another template need not have (#3520)
            later.add(laterLine("Let it write a template", WorkshopLaunch.DEFAULT_SOURCE.equals(c.template())
                    ? literal("isx workshop") : line("isx workshop --from " + c.template())));
        }
        // One page that routes to the rest, a template of the person's own first (design/init.md "The completion message")
        later.add(laterLine("What to set up next", TerminalText.link(NEXT_GUIDE)));
        if (c.listLater()) later.add(laterLine("Set up more", literal("isx init")));
        // Titled by what is left, never "set up" above a list of what is not (#2528)
        var title = ready ? "Setup complete" : steps.size() + " steps left";
        return new ClosingMessage(title, box, later);
    }

    /** A line under the closing box: what for, in a column, then its command. */
    private static TerminalText laterLine(String what, TerminalText command) {
        return concat(line(String.format("  %-26s", what)), command);
    }

    /** The steps chosen at Credential Setup, which {@link #credentialSteps} runs. */
    private List<InitStep> chosenCredentials = List.of();

    /** Credential Setup, which returns a step for each credential chosen. */
    List<InitStep> credentialSteps() throws Exception {
        begin(credentialSetup());
        return chosenCredentials;
    }

    /** Credential Setup itself: the choice of credentials, whose steps follow it. */
    InitStep credentialSetup() {
        return new InitStep("credentials", "Credential Setup", Lines.wrap("Choose the accounts your isx instances can use."
                + " They stay on " + Platform.thisComputer() + ": isx adds them to requests on the way out.").toArray(String[]::new),
                () -> {
                    var tools = new ToolDefLoader().allToolSetups();
                    chosenCredentials = selectCredentialSteps(tools);
                },
                // Its --plan purpose is a contract, so it keeps the words the hint had
                this::planCredentials, "Choose the credentials your instances may use. Each stays on " + Platform.thisComputer()
                        + ": isx adds it to requests as they leave an instance, and never puts it inside one.");
    }

    /**
     * A credential step's hint: {@code point}, what the person sets up, then where the credential
     * stays, worded as Credential Setup's hint, wrapped to the hint bar's width (.claude/rules/interface-text.md
     * "A line fits its frame").
     */
    static String[] credentialHint(String point) {
        return Lines.wrap(point + " It stays on " + Platform.thisComputer() + ": isx adds it to requests on the way out.")
                .toArray(String[]::new);
    }

    /**
     * The step that configures {@code toolName}'s credential, as {@code isx account add} and init's
     * walk show it; {@code tools} are every tool, so the step names each that spends the credential,
     * and {@code config} decides which of them a feature gate leaves out.
     */
    private InitStep credentialStep(String toolName, ToolSetup tool, Map<String, ToolSetup> tools, SpawnConfig config) {
        var title = credentialTitle(toolName, tool);
        return switch (toolName) {
            case "claude" -> new InitStep(toolName, title, credentialHint(
                    "The Claude account your " + machines() + " use: an API key, a subscription (Pro, Max or Team)"
                            + " or Google Cloud Vertex AI."), this::setupClaudeAuth, null);
            case "gh" -> new InitStep(toolName, title, credentialHint(
                    "The GitHub account Git and gh use in your " + machines() + "."
                            + " Everything they do on GitHub is published under that account's name."), this::setupGitHubAuth, null);
            case "codex" -> new InitStep(toolName, title, credentialHint(
                    "The OpenAI account Codex uses in your " + machines() + ": a ChatGPT plan, signed in"
                            + " through your browser, or an OpenAI API key."), this::setupCodexAuth, null);
            default -> {
                var spending = spending(toolName, tool, tools, config);
                yield new InitStep(toolName, title, credentialHint("The credential " + OutputFormat.andList(spending)
                                + (spending.size() == 1 ? " uses" : " use") + " in your " + machines() + "."),
                        () -> setupGenericToolCredentials(toolName, tool), null);
            }
        };
    }

    /**
     * The title of {@code toolName}'s credential step, which Credential Setup's list shows too: the
     * account it sets up for the built-in agents whose step asks for one, else the tool's title,
     * definition text made one line.
     */
    static String credentialTitle(String toolName, ToolSetup tool) {
        return switch (toolName) {
            case "claude" -> "Claude Account";
            case "gh" -> "GitHub Account";
            case "codex" -> "OpenAI Account";
            case "gemini-cli" -> "Gemini Account";
            default -> OutputFormat.oneLine(ExampleTemplate.title(tool));
        };
    }

    /**
     * The tools that spend the credential {@code toolName}'s step sets up, by title: that tool
     * first, then each other tool that spends its namespace, such as Antigravity CLI and Pi for
     * Gemini CLI's. A credential only one tool spends names that tool alone.
     */
    static List<String> spending(String toolName, ToolSetup tool, Map<String, ToolSetup> tools, SpawnConfig config) {
        var names = new ArrayList<String>();
        names.add(OutputFormat.oneLine(ExampleTemplate.title(tool)));
        var namespace = tool.proxy() == null ? "" : tool.proxy().getConfigNamespace();
        if (namespace.isBlank()) return names;
        // A tool behind a feature gate that is off is not offered, so it is not named either (#1441);
        // decided by the config Credential Setup's list decides it by, so the two cannot differ
        tools.entrySet().stream().filter(e -> !e.getKey().equals(toolName))
                .filter(e -> e.getValue().credentialNamespaces().contains(namespace))
                .filter(e -> !BuildTools.isFeatureGated(e.getValue(), config))
                .map(e -> OutputFormat.oneLine(ExampleTemplate.title(e.getValue())))
                .sorted().forEach(name -> { if (!names.contains(name)) names.add(name); });
        return names;
    }

    /**
     * What Credential Setup leaves for a person: each credential a known template needs that is
     * not configured, as the closing box names them. Only a person types one, at a terminal.
     */
    InitPlan.Assessment planCredentials() {
        var config = SpawnConfig.load();
        var defs = ImageDef.loadAll(warning -> {});
        var current = defs.values().stream().filter(d -> !d.isDeprecated()).map(ImageDef::getName).toList();
        var missing = CredentialCheck.missingByCredential(config, current, defs, new ToolDefLoader(config.getSearchPaths()));
        var changes = missing.entrySet().stream().map(e -> InitPlan.Change.run(
                e.getKey().credential() + ", which " + OutputFormat.andList(e.getValue()) + " need",
                InitPlan.Who.SECRET, e.getKey().command())).toList();
        return InitPlan.Assessment.of(changes).asking().noting(HostAgentProbe.note(HostAgentProbe.probe()));
    }

    /**
     * {@code isx account add}: the step that configures one credential, exactly as init runs it,
     * and nothing else (#1469); with no {@code name}, Credential Setup and the steps it picks.
     * Nothing has to be restarted: the proxy reloads when {@code config.yaml} changes.
     *
     * @param name a credential namespace ({@code github}) or the tool that owns it ({@code gh})
     * @return the exit code
     */
    int addCredential(String name) throws Exception {
        return addCredential(name, new ToolDefLoader());
    }

    /**
     * {@link #addCredential(String)}, whose step comes from {@code loader}'s tools: a flow that names
     * the credential itself takes {@link #trustedToolLoader}, so a cloned repository's tool of the
     * same name decides neither what is asked nor where the answer is saved.
     */
    int addCredential(String name, ToolDefLoader loader) throws Exception {
        if (prompts() == null) {
            BuildOutput.error("'isx account add' needs a terminal to ask in.");
            return 1;
        }
        currentStep = 0;
        List<InitStep> steps;
        if (name == null) {
            totalSteps = 1;
            totalKnown = false;
            steps = credentialSteps();
            totalKnown = true;
        } else {
            var tools = loader.allToolSetups();
            var toolName = CredentialCheck.credentialTool(name, tools);
            if (toolName == null) {
                var shown = OutputFormat.oneLine(name);
                // A tool that spends others' credentials (copilot spends github's, pi claude's,
                // openai's and gemini's) names every one of them
                var owners = tools.containsKey(name) ? tools.get(name).credentialNamespaces().stream()
                        .filter(ns -> CredentialCheck.credentialTool(ns, tools) != null)
                        .toList() : List.<String>of();
                if (owners.size() == 1) {
                    var ns = owners.getFirst();
                    BuildOutput.error(format("%s has no credential of its own.", line(shown)),
                            format("It uses %s's: run 'isx account add %s'.", line(ns), line(ns)));
                } else if (!owners.isEmpty()) {
                    BuildOutput.error(format("%s has no credential of its own.", line(shown)),
                            eachLine(Lines.wrap("It uses the credentials of " + String.join(", ", owners.subList(0, owners.size() - 1))
                                    + " and " + owners.getLast() + ": run 'isx account add' with the name of each.",
                                    Lines.WIDTH - 2)));
                } else {
                    // Wrapped to the frame under the error's indent, since the list grows with the tools
                    BuildOutput.error(format("'isx account add' does not know '%s'.", line(shown)),
                            // A no-break space inside each name, so "github (gh)" stays on one line
                            eachLine(Lines.wrap("It sets up these credentials: " + String.join(", ", credentialNames(tools).stream()
                                            .map(n -> n.replace(' ', '\u00A0')).toList()) + ".", Lines.WIDTH - 2).stream()
                                    .map(l -> l.replace('\u00A0', ' ')).toList()));
                }
                return 1;
            }
            steps = List.of(credentialStep(toolName, tools.get(toolName), tools, SpawnConfig.load()));
        }
        totalSteps = currentStep + steps.size();
        var before = SpawnConfig.load();
        try {
            for (var step : steps) begin(step);
        } finally {
            credentials.closeHttpClient();
        }
        warnOfChangedAccounts(before, credentials.accountWarnings);
        return 0;
    }

    /**
     * Says what a template's tool cannot do with an account this command changed, though nothing
     * refuses it (#3211): Copilot CLI on a GitHub account now holding a classic token. A template
     * is named only when the account it resolves to, or that account's entry, differs from
     * {@code before}: adding another account beside an unchanged default is not this command's
     * to warn about. What {@code said} holds is not said again: the GitHub step warns of a classic
     * token as it saves it.
     */
    static void warnOfChangedAccounts(SpawnConfig before, AccountWarnings said) {
        said.sayOfTemplates(() -> {
            var config = SpawnConfig.load();
            var defs = ImageDef.loadAll(warning -> { });
            var tools = new ToolDefLoader(config.getSearchPaths()).allToolSetups();
            var byWarning = new LinkedHashMap<ToolSetup.CredentialWarning, List<String>>();
            for (var name : defs.keySet()) {
                var template = defs.get(name);
                // As init's plan: a deprecated template is not offered, so it is not named
                if (template.isDeprecated()) continue;
                var selection = ImageDef.resolveAccounts(template, defs);
                for (var warning : CredentialCheck.warnings(config, template, defs, selection, tools)) {
                    if (accountChanged(before, config, warning.namespace(), selection.get(warning.namespace()))) {
                        byWarning.computeIfAbsent(warning, w -> new ArrayList<>()).add(name);
                    }
                }
            }
            return byWarning;
        }, BuildCommand::warnAccount);
    }

    /**
     * Whether {@code selected} resolves to another account of {@code namespace} in {@code after}
     * than in {@code before}, or to the same one holding different values.
     */
    static boolean accountChanged(SpawnConfig before, SpawnConfig after, String namespace, String selected) {
        var account = AccountResolver.effectiveAccountOrNone(after, namespace, selected);
        if (!account.equals(AccountResolver.effectiveAccountOrNone(before, namespace, selected))) return true;
        return !accountValues(before, namespace, account).equals(accountValues(after, namespace, account));
    }

    /**
     * The values of the account's keys, as its namespace's shape declares them: read from its entry
     * under {@code accounts:} or from a flat credential alike, so moving a flat credential into
     * {@code accounts.default} changes nothing, and neither does another key of the namespace.
     */
    private static List<String> accountValues(SpawnConfig config, String namespace, String account) {
        return AccountResolver.shapeOf(config, namespace).flatKeys().stream()
                .map(key -> AccountResolver.value(config, namespace, account, key)).toList();
    }

    /**
     * Asks, one after another, for each account in {@code missing} that a step configures, and
     * runs that step as {@code isx account add} runs it when the person says yes (#2405). Without
     * a terminal nothing is asked. Each step is asked for once, naming every template that needs
     * it, and a credential only {@code isx init} configures is left to the caller's warning.
     *
     * <p>The steps come only from tools a project cannot define, so a cloned repository's tool
     * never turns into a question for a secret: a gap only such a tool closes is not asked for.
     *
     * @param missing each missing credential, mapped to the templates that need it
     * @param said    the caller's, to which a step adds what it warns of itself
     * @return whether any step ran, so the caller's check is worth making again
     */
    boolean askForMissing(Map<CredentialCheck.Missing, List<String>> missing, AccountWarnings said) throws Exception {
        credentials.accountWarnings = said;
        if (missing.isEmpty()) return false;
        var prompts = prompts();
        if (prompts == null) return false;
        var tools = trustedToolLoader().allToolSetups();
        var steps = new LinkedHashMap<String, LinkedHashSet<String>>();
        missing.forEach((credential, templates) -> {
            var step = CredentialCheck.stepTool(credential, tools);
            if (step != null) steps.computeIfAbsent(step, s -> new LinkedHashSet<>()).addAll(templates);
        });
        if (steps.isEmpty()) return false;
        var config = SpawnConfig.load();
        currentStep = 0;
        totalSteps = steps.size();
        totalKnown = true;
        var ran = false;
        try {
            for (var entry : steps.entrySet()) {
                var tool = tools.get(entry.getKey());
                var needing = entry.getValue().stream().map(t -> "'" + OutputFormat.oneLine(t) + "'").toList();
                var question = (needing.size() == 1 ? "Template " : "Templates ") + OutputFormat.andList(needing)
                        + (needing.size() == 1 ? " needs" : " need") + " a credential that is not configured: "
                        + CredentialSetup.describeTool(entry.getKey(), tool) + ". Set it up now?";
                if (!askYesNo(prompts, question, true)) {
                    // Counted all the same, so each step's header says where it is among those asked for
                    currentStep++;
                    continue;
                }
                begin(credentialStep(entry.getKey(), tool, tools, config));
                ran = true;
            }
        } finally {
            credentials.closeHttpClient();
        }
        return ran;
    }

    /**
     * Where {@link #askForMissing} takes its steps from: every tool but a project's own
     * ({@code .incus-spawn/tools/}), which a cloned repository defines.
     */
    ToolDefLoader trustedToolLoader() {
        return ToolDefLoader.withoutProjectTools(SpawnConfig.load().getSearchPaths());
    }

    /**
     * What {@code isx account add} takes: for each credential step, the name that reaches it, and
     * its tool when that differs -- its namespace when it owns that, else the tool's own name.
     */
    static List<String> credentialNames(Map<String, ToolSetup> tools) {
        var prefix = "isx account add ";
        var names = new ArrayList<String>();
        tools.forEach((toolName, tool) -> {
            if (!CredentialCheck.hasCredentialStep(tool)) return;
            var command = CredentialCheck.stepCommand(toolName, tools);
            if (!command.startsWith(prefix)) return;
            var name = command.substring(prefix.length());
            names.add(name.equals(toolName) ? toolName : name + " (" + toolName + ")");
        });
        names.sort(null);
        return names;
    }

    /** The steps both platforms end with, the last being {@code service}. */
    List<InitStep> finalSteps(InitStep service) {
        return linuxFinalSteps(service);
    }

    /** {@link #finalSteps(InitStep)} on {@code macOs}'s platform, whose walk has no Podman step. */
    List<InitStep> finalSteps(InitStep service, boolean macOs) {
        return macOs ? macOsFinalSteps(service) : linuxFinalSteps(service);
    }

    private List<InitStep> macOsFinalSteps(InitStep service) {
        return new ArrayList<>(List.of(searchPathsStep(), codeDirectoriesStep(), mcpStep(), dnsStep(), service));
    }

    private List<InitStep> linuxFinalSteps(InitStep service) {
        return new ArrayList<>(List.of(searchPathsStep(), codeDirectoriesStep(), mcpStep(), podmanStep(), dnsStep(), service));
    }

    InitStep dnsStep() {
        return new InitStep("dns", "DNS Configuration", hint("In " + machines() + ", the names of the services that get your"
                + " credentials, such as github.com, lead to the isx proxy. This step sets that up in the DNS of their network."),
                this::setupBridgeDns, this::planBridgeDns, PURPOSES.get("dns"));
    }

    InitStep searchPathsStep() {
        return new InitStep("search-paths", "Template Search Paths", hint("Directories where isx finds templates and tools"
                + " of your own, beside the built-in ones. One of the same name replaces the built-in one."
                + " A directory holds images/ for templates, tools/ for tools, or both, with YAML files in them."),
                this::setupSearchPaths, this::planSearchPaths, PURPOSES.get("search-paths"));
    }

    InitStep codeDirectoriesStep() {
        return new InitStep("code-directories", "Code Directories", hint("Directories that hold your Git repositories,"
                + " such as ~/code. Repositories from them clone into an instance in seconds, and you can push and pull"
                + " between your checkout and the instance without GitHub."),
                this::setupHostPaths, this::planHostPaths, PURPOSES.get("code-directories"));
    }

    /** Agent Access over MCP, which {@code isx mcp setup} also runs alone (#2077). */
    InitStep mcpStep() {
        return new InitStep("mcp", "Agent Access over MCP", hint("Lets an agent on " + Platform.thisComputer()
                + ", such as Claude Code, use isx: create " + machines() + " from the templates you approve here,"
                + " run commands in them, and hand tasks to the agents inside them."
                + " An agent cannot approve a template itself."),
                this::setupMcp, this::planMcp, PURPOSES.get("mcp"));
    }

    /**
     * Podman and Docker (#3010): whether to lift AppArmor's user namespace restriction, which
     * containers inside instances need, on a host that has it on. A first run leaves it for the
     * menu, as it does the steps after Credential Setup: it writes as root, and the first run's one
     * sudo prompt comes after its questions.
     */
    InitStep podmanStep() {
        return new InitStep("podman", "Podman and Docker", hint("Podman, Docker and Testcontainers inside "
                + machines() + " need user namespaces. On a host whose AppArmor restricts them, as Ubuntu's does,"
                + " this step asks whether to lift that restriction, which applies to every program on the host."),
                () -> host().offerUserNamespaces(prompts()), () -> host().planUserNamespaces(), PURPOSES.get("podman"));
    }

    /** What the proxy service is for, under Linux's service step and the full walk's question about it. */
    String[] proxyServiceHint() {
        return hint("The isx proxy adds your credentials to the HTTPS"
                + " requests of " + machines() + ", so " + machines() + " never hold them."
                + " As a systemd service it starts with " + Platform.thisComputer() + "."
                + " Without the service, run 'isx proxy start' first, in a terminal of its own.");
    }

    /** As {@link #proxyServiceHint}, for macOS's two services. */
    String[] macOsServicesHint() {
        return hint("The Incus VM runs your " + machines()
                + ", and the isx proxy adds your credentials to their requests."
                + " As services, both start when you log in."
                + " Without them, run 'isx vm start', then 'isx proxy start' in a terminal of its own.");
    }

    /** Linux's last step, which records in {@code installed} whether the service is installed once it ends. */
    InitStep proxyServiceStep(AtomicBoolean installed) {
        return new InitStep("proxy-service", "Proxy Service", proxyServiceHint(),
                () -> installed.set(completeWithProxyService(prompts())), this::planProxyService, PURPOSES.get("proxy-service"));
    }

    /** macOS's last step, as {@link #proxyServiceStep} is Linux's. */
    InitStep macOsServicesStep(AtomicBoolean installed) {
        return new InitStep("macos-services", "macOS Services", macOsServicesHint(),
                () -> installed.set(completeWithMacOsServices(prompts())), this::planMacOsServices, PURPOSES.get("macos-services"));
    }

    /** The macOS steps before Credential Setup, in order. */
    List<InitStep> macOsSetup() {
        return List.of(
                new InitStep("ca", "MITM CA Certificate", hint("The isx proxy's certificate, which " + machines()
                        + " trust, so the proxy can open their HTTPS requests and add your credentials."),
                        this::setupMacOsCa, this::planMacOsCa, PURPOSES.get("ca")),
                sshKeyPair());
    }

    InitStep sshKeyPair() {
        return new InitStep("ssh-key", "SSH Key Pair", hint("A key of isx's own, which it uses only to reach "
                + machines() + " over SSH. Your own SSH keys stay as they are, and isx adds what it needs"
                + " to ~/.ssh/config."),
                this::setupSshKeyPair, this::planSshKeyPair, PURPOSES.get("ssh-key"));
    }

    /** Writes the git remote helper beside a JVM isx, between the credentials and the last steps; no header. */
    InitStep gitRemoteHelper() {
        return new InitStep("git-remote-helper", "Git Remote Helper", hint("Puts the git-remote-isx helper beside"
                + " a JVM install of isx, so Git can reach " + machines() + " as remotes."),
                this::installGitRemoteShim, this::planGitRemoteShim, PURPOSES.get("git-remote-helper"));
    }

    /** On macOS, the VM init needs before anything else, which {@link #requireIncusHost} starts; no header. */
    InitStep incusVm() {
        return new InitStep("vm", "Incus VM", hint("Incus runs in a small Linux VM on macOS: isx init downloads"
                + " its appliance when it is missing, and starts it."),
                () -> {}, this::planIncusVm, PURPOSES.get("vm"));
    }

    /**
     * DNS Configuration, which writes the whole block from the configuration the earlier steps
     * saved. Never the built-in domains alone: the proxy's reload has just written the tool
     * domains too, and nothing would write them back until it restarts (#1354).
     */
    void setupBridgeDns() {
        var config = SpawnConfig.load();
        var domains = ProxyConfig.bridgeDnsDomains(config);
        var gatewayIp = ProxyConfig.resolveGatewayIp(incus);
        var hostAddress = ProxyConfig.bridgeDnsHostAddress(config, gatewayIp);
        for (int attempt = 1; ; attempt++) {
            try {
                ProxyConfig.writeBridgeDns(incus, domains, gatewayIp, hostAddress);
                // For the log the first run names, not for the screen (#2528)
                dev.incusspawn.ClientLog.debug("DNS overrides: " + domains.size() + " domains -> " + gatewayIp + " (via bridge dnsmasq)");
                return;
            } catch (IncusException e) {
                if (attempt == BRIDGE_DNS_ATTEMPTS) throw e;
                // Progress, not a problem yet: the next write usually takes
                BuildOutput.note(format("%s; trying again", lines(failure(e))));
                try {
                    pauseBeforeBridgeDnsRetry();
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    e.addSuppressed(ie);
                    throw e;
                }
            }
        }
    }

    void pauseBeforeBridgeDnsRetry() throws InterruptedException {
        Thread.sleep(2000);
    }

    private void setupMacOsCa() {
        // Checked before the bridge is made, so a config.yaml that does not parse stops the step before it changes anything
        var again = "run 'isx init' again";
        SpawnConfig.loadToChange(again);
        incus.createBridgeIfMissing("incusbr0", VmManager.gatewayIp());
        var gatewayIp = ProxyConfig.resolveGatewayIp(incus);
        // Read again after the Incus calls, so an account added from another terminal meanwhile is kept
        var config = SpawnConfig.loadToChange(again);
        config.setIncusBridgeGateway(gatewayIp);
        config.save();
        if (CertificateAuthority.exists()) {
            BuildOutput.ok("Proxy certificate ready");
        } else {
            CertificateAuthority.loadOrCreate();
            reportCertificateCreated();
        }
    }

    /**
     * What the certificate is for, once, where it is made (#2528): under the live step's tick that
     * {@link CertificateAuthority#loadOrCreate} leaves, which is its one outcome line (#2588), in
     * the block of setup, two levels in.
     */
    void reportCertificateCreated() {
        var computer = dev.incusspawn.Platform.thisComputer();
        for (var line : Lines.wrap("The proxy uses it to open the HTTPS requests that " + machines()
                + " send to your accounts' services, and adds your credentials. "
                + capitalized(computer)
                + "'s own traffic does not go through the proxy.", Lines.WIDTH - 4)) {
            BuildOutput.stepNote(line(line));
        }
    }

    static boolean commandExists(String command) {
        return HostPath.isOnPath(command);
    }

    /** The terminal, or null after saying why interactive setup cannot run without one. */
    private Prompts consoleOrExplain() {
        var prompts = prompts();
        if (prompts == null) BuildOutput.error("This step asks for a credential, so it needs a terminal.");
        return prompts;
    }

    /** Where init's questions read their answers, its credential and host steps' alike: the terminal, or null without one. */
    Prompts prompts() {
        // A terminal, never a console whose stdin is piped: that would answer a credential or an
        // approval from whatever an agent pipes in (#2075; a JVM under -Djdk.console=jdk.internal.le)
        return announcing(Prompts.terminal());
    }

    /**
     * {@code prompts}, which first shows the header and hint of the plumbing step running, if any,
     * when that step asks something: a step that asks keeps its header and hint (#2406).
     * Null stays null.
     */
    Prompts announcing(Prompts prompts) {
        if (prompts == null) return null;
        return new Prompts() {
            @Override
            public String readLine() {
                return prompts.readLine();
            }

            @Override
            public char[] readPassword() {
                return prompts.readPassword();
            }

            @Override
            public void show(TerminalText question) {
                announce();
                prompts.show(question);
            }

            @Override
            public void say(TerminalText line) {
                announce();
                prompts.say(line);
            }
        };
    }

    /** The plumbing step running whose header is not shown yet; null outside one. */
    private InitStep unannounced;

    /** Shows {@link #unannounced}'s header and hint, unnumbered, outside the block, once. */
    private void announce() {
        var step = unannounced;
        if (step == null) return;
        unannounced = null;
        closePlumbingBlock();
        // The block is broken by the step's own frame, so the next plumbing step opens it again under its header
        plumbingShown = false;
        plumbingBroken = true;
        var out = new ArrayList<TerminalText>();
        out.add(literal(""));
        out.add(TerminalText.styled(BOLD, line("  " + step.title())));
        for (var hintLine : step.hint()) out.add(hintLine(hintLine));
        out.add(literal(""));
        frame(out);
    }

    boolean hostHasCommand(String command) {
        return commandExists(command);
    }

    /** Runs a host command with its output in the log, as {@link #runHost} does; tests record it instead. */
    int runShown(String... command) {
        return runHost(command);
    }

    boolean proxyServiceActive() {
        return ProxyService.isActive();
    }

    /** What to run after a restart left the proxy service down (#2620). */
    String[] notRestartedAdvice() {
        return ProxyService.notRestartedAdvice();
    }

    /** Whether the proxy service runs or systemd is still bringing it up (#2619). */
    boolean proxyServiceStarting() {
        return ProxyService.isActiveOrStarting();
    }

    boolean macOsServicesInstalled() {
        return ProxyService.isMacOsServiceInstalled();
    }

    /** Brings a running service's files up to date, restarting it when they changed. */
    boolean upgradeProxyService() {
        return ProxyService.upgradeIfNeeded();
    }

    /** Waits for a restarted proxy service to answer, as {@code isx proxy install} does; whether it did. */
    boolean proxyServiceAnswers() {
        return ProxyService.awaitStarted(ProxyService.configuredStartWaitSeconds());
    }

    /** Whether what answers is this user's service rather than another proxy on its ports (#1570); reports one that is not. */
    boolean answeringIsTheProxyService() {
        return ProxyService.answeringIsTheService();
    }

    /** Why the restarted proxy service did not answer: a configuration error, or nothing answering. */
    ProxyService.NotAnswering proxyServiceNotAnswering() {
        return ProxyService.notAnsweringAfterRestart();
    }

    /**
     * Restarts the proxy service; whether systemd runs it or is still bringing it up, which only
     * {@link #proxyServiceAnswers} confirms (#2619).
     */
    boolean restartProxyService() {
        return restartProxyService(this::notRestartedAdvice);
    }

    /** {@link #restartProxyService()}, its warning's advice asked only when the restart failed (#2620). */
    boolean restartProxyService(Supplier<String[]> advice) {
        return ProxyService.restart(BuildOutput.bound(), advice);
    }

    /** Installs and starts the proxy service; on macOS, the VM launch agent with it. */
    boolean installProxyService() {
        return ProxyService.install();
    }

    /** The Linux host configuration steps; they read this init's Incus client when they run. */
    HostSetup host() {
        if (host == null) host = new HostSetup(this);
        return (HostSetup) host;
    }

    /** {@code isx doctor}'s remedy for a bridge subnet conflict (#1203); see {@link #moveBridgeOff}. */
    static void moveBridgeOffSubnetConflict(IncusClient incus) {
        var init = new InitCommand();
        init.incus = incus;
        init.moveBridgeOff(BridgeSubnetCheck.detect(incus));
    }

    /**
     * Init's move and instance migration, then only what names the bridge's address
     * ({@link HostSetup#followBridgeMove}), without the rest of {@code isx init}. {@code conflict}
     * is read when the user agreed, since the routes may have changed while they read the finding,
     * and it is the one read the move acts on. With no running firewall, or without sudo, nothing
     * moves; a long
     * migration can outlast sudo's timestamp, so the firewall step may ask again. Throws when a
     * step did not complete, so doctor does not report it done.
     */
    void moveBridgeOff(BridgeSubnetCheck.ConflictResult conflict) {
        if (!conflict.conflictDetected()) {
            BuildOutput.step("The bridge no longer overlaps a host route; nothing to move.");
            return;
        }
        var subnet = conflict.newSubnet();
        if (subnet == null) {
            throw new IllegalStateException("host routes now cover every subnet isx would move the bridge to");
        }
        var firewall = runningFirewall();
        if (!(firewall instanceof DetectionResult.UseUfw)
                && !(firewall instanceof DetectionResult.UseFirewalld fwd && !fwd.needsStart())) {
            throw new IllegalStateException("no firewall is running for the proxy's redirect to follow the"
                    + " bridge; nothing was changed. Run 'isx init', which sets one up and moves the bridge");
        }
        // The move ends by saving the new gateway: a config.yaml that does not parse stops it before anything moves
        SpawnConfig.loadToChange("run 'isx doctor' again");
        if (!sudoValidated()) {
            throw new IllegalStateException("sudo authentication failed; nothing was changed");
        }
        incus.networkConfigSet(BridgeAddress.BRIDGE, "ipv4.address", subnet);
        // A change to this computer, so an outcome the first run's block shows (#2528)
        BuildOutput.ok(format("Moved the bridge from %s to %s", line(conflict.oldSubnet()), line(subnet)));
        try {
            var migrated = migrateInstances();
            if (migrated > 0) {
                BuildOutput.step(format(migrated == 1 ? "Migrated %s instance." : "Migrated %s instances.", TerminalText.number(migrated)));
            }
        } catch (RuntimeException e) {
            // The redirect still follows the bridge; the stale check below fails the remedy
            BuildOutput.warn(format("Could not migrate instances: %s", lines(failure(e))));
        }
        if (!followBridgeMove(subnet.substring(0, subnet.indexOf('/')), firewall)) {
            throw new IllegalStateException("the bridge moved, but its firewall redirect was not updated"
                    + " (see above); run 'isx init' to finish it");
        }
        var stale = staleInstances();
        if (!stale.isEmpty()) {
            throw new IllegalStateException(stale.size() + " instance(s) still on the old subnet ("
                    + String.join(", ", stale) + "); re-run 'isx doctor' to migrate them");
        }
        // The proxy follows the move itself (#966): it exits on a moved bridge within a minute, and
        // the service's Restart=on-failure binds it to the new gateway. A restart here would be a second one.
        BuildOutput.step("The proxy moves to the new gateway by itself within a minute;"
                + " one started in a terminal stops instead, and needs 'isx proxy start' again.");
        BuildOutput.step("Re-run 'isx doctor' to check the bridge's firewall and DNS findings again.");
    }

    boolean sudoValidated() {
        return runHost("sudo", "-v") == 0;
    }

    int migrateInstances() {
        return InstanceNetwork.migrateAllInstancesToNewSubnet(incus);
    }

    List<String> staleInstances() {
        return InstanceNetwork.findStaleSubnetInstances(incus);
    }

    DetectionResult runningFirewall() {
        return FirewallDetector.detect();
    }

    boolean followBridgeMove(String gatewayIp, DetectionResult firewall) {
        return host().followBridgeMove(gatewayIp, firewall);
    }

    void setupSshKeyPair() {
        try {
            if (!SshKeyManager.exists()) SshKeyManager.ensureKeyPairExists();
            boolean included = SshKeyManager.ensureSshConfigInclude();
            // A pair isx counts as present whose private key it cannot read, as a sudo isx leaves
            // it: every 'ssh <instance>' fails, so init does not say SSH access is ready (#3075)
            var unreadable = SshKeyManager.unreadableKey();
            if (unreadable != null) {
                // Within the step box: the prose wrapped, each command whole on a line of its own
                BuildOutput.warn(literal("'ssh <instance>' fails: isx cannot read its SSH key."),
                        fitted("The key is " + unreadable + ". Run these to make isx's SSH files yours again:",
                                SshKeyManager.unreadableKeyCommands().toArray(String[]::new)));
            } else if (included) {
                BuildOutput.ok(format("SSH access to %s ready", line(machines())));
            } else {
                BuildOutput.warn(literal("'ssh <instance>' does not reach instances yet."),
                        literal("isx could not add its settings to ~/.ssh/config."),
                        literal("Add this line to it yourself:"),
                        literal("Include ~/.config/incus-spawn/ssh/config"));
            }
        } catch (Exception e) {
            BuildOutput.warn(format("isx could not set up SSH access to %s.", line(machines())), fitted(failure(e) + ".",
                    "They accept your own SSH key instead, when you have one.",
                    "Run 'isx init' again to retry."));
        }
    }

    /** {@code label}, then {@code names} wrapped under it, since template names can be long (#2772). */
    private static void sayTemplates(TerminalText label, List<String> names) {
        BuildOutput.step(label);
        templateNotes(names);
    }

    /** {@code names} as notes wrapped to the step width, a list that ends with a full stop. */
    private static void templateNotes(List<String> names) {
        Lines.wrap(String.join(", ", names) + ".", Lines.WIDTH - 2).forEach(l -> BuildOutput.stepNote(line(l)));
    }

    /**
     * Credential Setup's list, then a step for each credential chosen, both from one read of
     * {@code config.yaml}, so the list and the steps' hints apply the same feature gates.
     */
    private List<InitStep> selectCredentialSteps(Map<String, ToolSetup> allTools) {
        var prompts = prompts();
        if (prompts == null) {
            // No answer to a credential comes from anywhere but a person at a terminal (#2075)
            skipped.add("credentials");
            skippedWithoutTerminal(literal("'isx account add' sets one up at a terminal."));
            return List.of();
        }
        var config = credentialConfig();
        return credentials.selectCredentials(allTools, config, prompts).stream()
                .map(name -> credentialStep(name, allTools.get(name), allTools, config)).toList();
    }

    /**
     * config.yaml for a credential step, which saves it: a file that does not parse stops the step
     * before it asks for a secret, rather than losing every account to the save (#2523).
     */
    private static SpawnConfig credentialConfig() {
        // isx init, isx account add and a build's question all run it, so both commands are named
        return SpawnConfig.loadToChange("run 'isx init credentials' or 'isx account add' again");
    }

    private void setupClaudeAuth() {
        var prompts = consoleOrExplain();
        if (prompts != null) credentials.setupClaudeAuth(credentialConfig(), prompts);
    }

    private void setupGitHubAuth() {
        var prompts = consoleOrExplain();
        if (prompts == null) return;
        // The menu has no template to build: the preferred agent decides
        credentials.forCopilot = isCopilot(preferredAgentTool());
        credentials.setupGitHubAuth(credentialConfig(), prompts);
    }

    /** Whether {@code agent} is GitHub Copilot CLI, which spends the GitHub account's token. */
    static boolean isCopilot(ToolSetup agent) {
        return agent != null && agent.name().equals(dev.incusspawn.tool.CopilotSetup.NAME);
    }

    private void setupCodexAuth() {
        var prompts = consoleOrExplain();
        if (prompts != null) credentials.setupCodexAuth(credentialConfig(), prompts);
    }

    private void setupGenericToolCredentials(String toolName, ToolSetup tool) {
        var prompts = consoleOrExplain();
        if (prompts != null) credentials.setupGenericToolCredentials(toolName, tool, credentialConfig(), prompts);
    }

    private void setupPathList(
            java.util.function.Function<SpawnConfig, java.util.List<String>> getter,
            java.util.function.BiConsumer<SpawnConfig, java.util.List<String>> setter,
            String skipMessage, String step, List<String> answers, String flag) {
        var config = SpawnConfig.loadToChange("run 'isx init " + step + "' again");
        if (answers != null) {
            addPaths(getter, setter, config, answers);
            return;
        }
        var prompts = prompts();
        if (prompts != null) {
            credentials.setupPathList(getter, setter, skipMessage, config, prompts);
        } else {
            skippedWithoutTerminal(format("%s adds them without asking,", line(flag)), format("and 'isx init %s' asks at a terminal.", line(step)));
            skipped.add(step);
            credentials.printCurrentPaths(getter.apply(config));
        }
    }

    /**
     * A question this run could not ask, with no terminal to ask it in, and {@code then}: what
     * asks it or answers it later, a line each, written to fit the frame whole, since a command
     * broken across two lines cannot be copied.
     */
    static void skippedWithoutTerminal(TerminalText... then) {
        BuildOutput.note("Skipped: this run has no terminal to ask in.");
        for (var said : then) BuildOutput.note(said);
    }

    /** Adds {@code answers} to a path list, as the question would have: each a directory, resolved, once. */
    static void addPaths(java.util.function.Function<SpawnConfig, java.util.List<String>> getter,
                         java.util.function.BiConsumer<SpawnConfig, java.util.List<String>> setter,
                         SpawnConfig config, List<String> answers) {
        var paths = new ArrayList<>(getter.apply(config));
        for (var answer : answers) {
            var resolved = Path.of(HostResourceSetup.expandHostTilde(answer)).toAbsolutePath().normalize().toString();
            if (paths.contains(resolved)) {
                BuildOutput.step(format("Already in the list: %s", line(resolved)));
            } else {
                paths.add(resolved);
                BuildOutput.step(format("Added: %s", line(resolved)));
            }
        }
        if (!paths.equals(getter.apply(config))) {
            setter.accept(config, paths);
            config.save();
            BuildOutput.ok("Saved the list in config.yaml");
        }
    }

    private void setupMcp() {
        var prompts = prompts();
        if (prompts == null) {
            skipped.add("mcp");
            skippedWithoutTerminal(literal("'" + MCP_SETUP_COMMAND + "' sets it up at a terminal."));
            return;
        }
        // Run again from the menu, its last run counts
        if (setupMcp(prompts, trustedDefinitions())) failed.remove("mcp");
        else failed.add("mcp");
    }

    /** The step's header, from its {@link InitStep}: {@code isx mcp setup} shows it as init does. */
    private void startMcpStep() {
        var step = mcpStep();
        startStep(step.title(), step.hint());
    }

    /** The command that runs the step above alone, for a person at a terminal (#2077). */
    static final String MCP_SETUP_COMMAND = McpScope.SETUP_COMMAND;

    /** The command that prints the client entry for {@code isx mcp}, for any MCP client (#2078). */
    static final String MCP_CONFIG_COMMAND = "isx mcp config";

    /** The command that registers {@code isx mcp} with Claude Code, replacing an entry it has (#2189). */
    static final String MCP_REGISTER_CLAUDE_COMMAND = "isx mcp register claude";

    /**
     * {@code isx mcp setup}: init's "Agent Access over MCP" step and nothing else. It asks which
     * templates agents may use, so it runs only when stdin and stdout are a terminal: an agent
     * driving the install hands this step to the person rather than answering it (#2072).
     */
    int setupMcpAlone() {
        var prompts = Prompts.terminal();
        if (prompts != null) this.incus = RuntimeServices.incus();
        return setupMcpAlone(prompts, this::trustedDefinitions);
    }

    /** {@link #setupMcpAlone()} with its terminal given: null when there is none, which refuses. */
    int setupMcpAlone(Prompts prompts, java.util.function.Supplier<java.util.Map<String, ImageDef>> defs) {
        if (prompts == null) {
            BuildOutput.error("'" + MCP_SETUP_COMMAND + "' needs a person at a terminal.",
                    "Only a person approves the templates agents may use.",
                    "It did not change the approvals.");
            return 1;
        }
        currentStep = 0;
        totalSteps = 1;
        startMcpStep();
        var finished = setupMcp(prompts, defs.get());
        // init runs this step before it finishes; alone, the server it registered still waits for init.
        if (!hasBeenInitialized()) BuildOutput.note("isx mcp serves agents once 'isx init' has run.");
        return finished ? 0 : 1;
    }

    /**
     * Offer to register {@code isx mcp} with Claude Code when it is installed, then ask about each template that
     * installs a coding agent whether agents may use it; one with an agent {@code delegate} cannot
     * run (Gemini CLI, Bob Shell, Copilot CLI) is marked create and exec only (#2178). Templates
     * already approved by hand that install none of them are left as they are.
     * The approvals live in {@code mcp.yaml}; one that cannot be read is reported and left alone.
     * Without Claude Code the approvals are the whole step: any other client is registered by the
     * person, with the entry {@code isx mcp config} prints (#2078).
     *
     * @return false when a failure, which it reports, kept it from asking or from saving the answers
     */
    boolean setupMcp(Prompts prompts, java.util.Map<String, ImageDef> defs) {
        var claude = hostHasCommand("claude");
        McpConfig mcp;
        try {
            mcp = McpConfig.load();
        } catch (McpConfig.Invalid e) {
            BuildOutput.warn(format("%s.", lines(failure(e))), literal("Fix it, then run '" + MCP_SETUP_COMMAND + "'."));
            return false;
        }
        var legacy = McpConfig.legacySectionNotice(SpawnConfig.load());
        if (legacy != null) BuildOutput.step(format("%s.", line(capitalized(legacy))));
        var retired = mcp.retiredKeysNotice();
        if (retired != null) BuildOutput.warn(format("%s.", line(retired)), literal("Saving the approvals here removes them too."));
        // Never 'claude mcp get', which starts the server it names: isx mcp would then sweep orphans (#2099)
        List<List<String>> entries;
        try {
            entries = claude ? claudeMcpEntries() : List.of();
        } catch (IOException | IllegalArgumentException e) {
            BuildOutput.warn(format("Could not read Claude Code's configuration: %s", lines(failure(e))),
                    literal("Fix it, then run '" + MCP_SETUP_COMMAND + "'."));
            return false;
        }
        var registered = !entries.isEmpty();
        var missing = McpEntryProbe.missing(entries);
        var approved = mcp.templates();
        var candidates = mcpCandidates(defs);
        var enabled = registered || !approved.isEmpty();
        if (enabled) {
            if (missing != null) offerToRegisterAgain(prompts, missing);
            else if (claude) BuildOutput.step(registered ? "isx mcp is registered with Claude Code."
                    : "isx mcp is not registered with Claude Code.");
            if (approved.isEmpty()) BuildOutput.step("You have not approved a template.");
            else sayTemplates(literal("Approved templates:"), approved);
        }
        // Fully set up: a re-run of init for something else costs one Enter, as credentials do (#1292).
        boolean proceed;
        if ((registered || !claude) && !approved.isEmpty()) {
            var unasked = candidates.stream().filter(n -> !approved.contains(n)).toList();
            if (!unasked.isEmpty()) {
                sayTemplates(literal("Not approved:"), unasked);
            }
            var choice = mcpSetupChoice(prompts);
            if (choice.isEmpty()) {
                BuildOutput.step("Left as it is.");
                return true;
            }
            proceed = choice.equals("t");
        } else {
            proceed = askYesNo(prompts, "Let agents on " + Platform.thisComputer() + " use isx over MCP?", enabled);
        }
        if (!proceed) {
            if (registered) {
                BuildOutput.step("Left as it is. To remove it, run:");
                BuildOutput.stepNote("claude mcp remove --scope user " + McpClientRegistration.SERVER_NAME);
            } else if (!claude && !approved.isEmpty()) {
                // Without Claude Code the approvals are the setup, so turning it off is approving none.
                Lines.step("Left as it is. To turn it off, choose 't' and decline every template,"
                        + " then remove '" + McpClientRegistration.SERVER_NAME + "' from your MCP client's settings.");
            }
            return true;
        }

        if (!claude) {
            Lines.wrap("Claude Code is not installed on " + Platform.thisComputer() + ", so isx did not register isx mcp with it.")
                    .forEach(l -> BuildOutput.note(line(l)));
        } else if (!registered) {
            var isx = isxPath();
            if (isx == null) {
                Lines.step("isx did not find its installed binary, so register isx mcp yourself:");
                BuildOutput.stepNote(line(McpLaunch.display(claudeMcpAddCommand(mcpLaunch(McpLaunch.PLACEHOLDER)))));
            } else if (registerClaudeMcp(isx)) {
                BuildOutput.ok("Registered with Claude Code as '" + McpClientRegistration.SERVER_NAME + "' (all projects)");
            } else {
                Lines.step("Claude Code did not register isx mcp, so register it yourself:");
                BuildOutput.stepNote(line(McpLaunch.display(claudeMcpAddCommand(mcpLaunch(isx)))));
            }
        }
        Lines.wrap("For another MCP client, add the entry '" + MCP_CONFIG_COMMAND + "' prints to its settings.", Lines.WIDTH - 2)
                .forEach(l -> BuildOutput.stepNote(line(l)));

        if (candidates.isEmpty()) {
            // The command keeps a line of its own, so it can be copied whole
            Lines.wrap("Your templates do not install a coding agent yet, so you cannot approve one.")
                    .forEach(l -> BuildOutput.step(line(l)));
            BuildOutput.step("Define one that does, then run '" + MCP_SETUP_COMMAND + "',");
            BuildOutput.step(format("or edit %s.", line(homeAbbreviated(McpConfig.file().toString()))));
            return true;
        }
        var chosen = new java.util.ArrayList<String>();
        try (var group = BuildOutput.group("Approve the templates agents may create instances from", null)) {
            for (var name : candidates) {
                var note = templateBuilt(name) ? "" : " (not built yet: isx build " + name + ")";
                // The note goes before a question it would carry past the frame, with its indent and answers (#2542)
                if (!note.isEmpty() && (name + note + "? (y/N): ").length() > BOX_WIDTH - 6) {
                    // The command keeps a line of its own, so a long name cannot carry it past the frame
                    Lines.wrap(name + " is not built yet. To build it, run:", Lines.WIDTH - 2).forEach(prompts::say);
                    BuildOutput.stepNote(format("isx build %s", line(name)));
                    note = "";
                }
                if (!installsAny(defs.get(name), defs, DELEGATE_AGENTS)) {
                    // Said before its question, which it would carry past the frame (#2542)
                    Lines.wrap(name + " does not install an agent that delegate runs (Claude Code, Codex, Pi, opencode"
                            + " or Antigravity CLI), so agents may only create instances from it and run commands in them.",
                            Lines.WIDTH - 2)
                            .forEach(prompts::say);
                }
                // End of input keeps the existing answer: a closed terminal must not drop an approval.
                var current = approved.contains(name);
                if (askYesNo(prompts, format("%s%s?", line(name), note.isEmpty() ? literal("") : TerminalText.styled(DIM, line(note))),
                        current, current)) chosen.add(name);
            }
        }
        // Only the answers that change an approval: templates this step does not ask about are kept,
        // and one removed from the file since it was read is not approved again by an unchanged answer (#3769).
        var approve = chosen.stream().filter(n -> !approved.contains(n)).toList();
        var withdraw = candidates.stream().filter(n -> approved.contains(n) && !chosen.contains(n)).toList();
        if (approve.isEmpty() && withdraw.isEmpty()) {
            if (!sayApprovalsKept(approved)) return false;
        } else {
            List<String> updated;
            try {
                updated = McpConfig.changeTemplates(mcp, approve, withdraw).templates();
            } catch (McpConfig.Invalid e) {
                BuildOutput.warn(format("%s.", lines(failure(e))), literal("Your answers were not saved."),
                        literal("Fix it, then run '" + MCP_SETUP_COMMAND + "'."));
                return false;
            } catch (HostLock.HostLockException e) {
                BuildOutput.warn(lines(failure(e)), literal("Your answers were not saved."),
                        literal("Run '" + MCP_SETUP_COMMAND + "' again."));
                return false;
            }
            if (updated.isEmpty()) {
                BuildOutput.ok("Saved: you have not approved a template");
            } else {
                // The list wrapped under its line, since template names can be long (#2772)
                BuildOutput.ok("Approved templates saved");
                templateNotes(updated);
            }
        }
        if (claude) Lines.wrap("Claude Code's permissions can keep an agent to the tools of isx mcp: https://isx.run/docs/mcp",
                Lines.WIDTH - 2).forEach(l -> BuildOutput.stepNote(line(l)));
        return true;
    }

    /**
     * No answer changed an approval: says so, or what mcp.yaml approves now when it was edited since
     * {@code shown} was read, so a No is never followed by silence about a template it approves (#3769).
     *
     * @return false when the file cannot be read, which it reports
     */
    private static boolean sayApprovalsKept(List<String> shown) {
        List<String> now;
        try {
            now = McpConfig.load().templates();
        } catch (McpConfig.Invalid e) {
            BuildOutput.warn(format("%s.", lines(failure(e))), literal("Fix it, then run '" + MCP_SETUP_COMMAND + "'."));
            return false;
        }
        if (Set.copyOf(now).equals(Set.copyOf(shown))) {
            BuildOutput.step("The approved templates stay as they were.");
        } else if (now.isEmpty()) {
            BuildOutput.step("mcp.yaml changed meanwhile: it approves no template now.");
        } else {
            sayTemplates(literal("mcp.yaml changed meanwhile. Approved templates now:"), now);
        }
        return true;
    }

    /**
     * Claude Code's entry runs {@code missing}, which is not there, as after isx moved from one
     * install channel to another (#3563): offer to replace it, as {@code isx mcp register} does.
     */
    private void offerToRegisterAgain(Prompts prompts, String missing) {
        BuildOutput.warn(format("Claude Code cannot start isx mcp: its entry runs %s, which is not there.",
                line(homeAbbreviated(missing))));
        var isx = isxPath();
        if (isx == null) {
            Lines.step("isx did not find its installed binary. Once isx is on the PATH, run:");
            BuildOutput.stepNote(MCP_REGISTER_CLAUDE_COMMAND);
        } else if (askYesNo(prompts, "Register isx mcp with Claude Code again?", true, false)) {
            // Says itself what it did, or why it could not
            registerClaudeMcpAgain(isx);
        } else {
            BuildOutput.step("Left as it is. To register it again later, run:");
            BuildOutput.stepNote(MCP_REGISTER_CLAUDE_COMMAND);
        }
    }

    /** Enter (or end of input) to keep the MCP setup, {@code t} to change templates, {@code n} for how to turn it off. */
    private static String mcpSetupChoice(Prompts prompts) {
        while (true) {
            prompts.say("t. Change the approved templates");
            prompts.say("n. How to turn it off");
            var choice = readInput(prompts.ask(Prompts.choiceEnterDoes("keep it as it is"))).toLowerCase(java.util.Locale.ROOT);
            if (choice.isEmpty() || choice.equals("t") || choice.equals("n")) return choice;
        }
    }

    /** The installed isx, for Claude Code to start; null if none is found. */
    String isxPath() {
        return ProxyService.resolveIsxPath();
    }

    /**
     * The command of each entry that registers isx's MCP server in Claude Code's user configuration,
     * empty when none does, read from its file:
     * {@code ~/.claude.json}, or {@code .claude.json} in {@code CLAUDE_CONFIG_DIR} when that is set,
     * whose top-level {@code mcpServers} holds the servers of the user scope, and
     * {@code projects.<directory>.mcpServers} those of the local scope. A project's {@code .mcp.json}
     * is not read: the run's own registration is the user scope. Unlike {@code claude mcp get}, which
     * starts the server it names, it starts nothing. A missing file registers nothing.
     *
     * @throws IllegalArgumentException when the file is not JSON
     */
    List<List<String>> claudeMcpEntries() throws IOException {
        var dir = claudeConfigDirEnv();
        var file = (dir == null || dir.isBlank() ? Environment.home() : Path.of(dir)).resolve(".claude.json");
        if (!Files.exists(file)) return List.of();
        return McpEntryProbe.claude(dev.incusspawn.config.Jjq.parseForeign(Files.readAllBytes(file), file.toString()),
                workingDirectory());
    }

    /** {@code CLAUDE_CONFIG_DIR}, where Claude Code keeps its configuration when set. */
    String claudeConfigDirEnv() {
        return System.getenv("CLAUDE_CONFIG_DIR");
    }

    /** Register {@code isx mcp} with Claude Code for every project; true on success. */
    boolean registerClaudeMcp(String isxPath) {
        return runSilently(claudeMcpAddCommand(mcpLaunch(isxPath)).toArray(String[]::new)) == 0;
    }

    /** Replace Claude Code's entry for {@code isx mcp}, reporting it, as {@code isx mcp register claude} does. */
    void registerClaudeMcpAgain(String isxPath) {
        new McpCommand.Registrar().register(McpCommand.Client.CLAUDE.tool, isxPath);
    }

    /** The command a client runs to start {@code isx mcp} on this host, {@code sg} included where it helps (#2189). */
    List<String> mcpLaunch(String isxPath) {
        return new McpLaunch().command(isxPath);
    }

    /**
     * The command that registers {@code launch} with Claude Code for every project, which the run,
     * its advice, the plan and {@code isx mcp register} all name.
     */
    static List<String> claudeMcpAddCommand(List<String> launch) {
        return McpCommand.Client.CLAUDE.addCommand(launch);
    }

    /** Run a host command for its exit code alone, showing nothing and reading no input. */
    int runSilently(String... command) {
        dev.incusspawn.util.Privilege.check(command);
        var outcome = Subprocess.command(List.of(command)).timeout(Duration.ofMinutes(1)).noInput().discard().run();
        return outcome instanceof Subprocess.Outcome.Exited exited ? exited.code() : -1;
    }

    /** Whether a template has been built (exists in Incus as a base image). */
    boolean templateBuilt(String name) {
        try {
            return incus != null && Metadata.TYPE_BASE.equals(Metadata.getType(incus, name));
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Whether any template is built on this host, a project's included, from one config-only
     * listing, so a re-run's closing box leaves out the way to a first one (#2598). One mid-rebuild
     * does not count. A listing that cannot be read shows the Quick Start, which is never wrong,
     * only more than such a host needs.
     */
    boolean anyTemplateBuilt() {
        try {
            return incus != null && InstanceListing.collectEntries(incus.listJsonConfig()).stream()
                    .anyMatch(i -> (Metadata.TYPE_BASE.equals(i.type()) || Metadata.TYPE_PROJECT.equals(i.type()))
                            && !i.name().endsWith(BuildCommand.REBUILDING_SUFFIX));
        } catch (RuntimeException e) {
            return false;
        }
    }

    private static final String TEMPLATES_REPO = "incus-spawn-templates";
    private static final String TEMPLATES_UPSTREAM = "Sanne/" + TEMPLATES_REPO;
    private static final String TEMPLATES_URL = "https://github.com/" + TEMPLATES_UPSTREAM;

    private void setupSearchPaths() {
        // Every branch ends by saving config.yaml: one that does not parse stops the step before it asks, forks or clones
        var again = "run 'isx init search-paths' again";
        var paths = SpawnConfig.loadToChange(again).getSearchPaths();
        if (forkTemplates) {
            forkAndCloneTemplates(paths);
        } else if (searchPathAnswers == null && !hasExistingTemplatesSearchPath(paths)) {
            offerTemplatesRepo();
        }

        // --fork-templates answered the step once the templates it cloned are among the paths
        var answers = searchPathAnswers == null && forkTemplates
                && hasExistingTemplatesSearchPath(SpawnConfig.loadToChange(again).getSearchPaths()) ? List.<String>of() : searchPathAnswers;
        setupPathList(
                SpawnConfig::getSearchPaths,
                SpawnConfig::setSearchPaths,
                alone ? "You have not added a search path." : "You have not added a search path. 'isx init search-paths' adds one later.",
                "search-paths", answers, "--search-path");
    }

    static boolean hasExistingTemplatesSearchPath(java.util.List<String> searchPaths) {
        return searchPaths.stream()
                .anyMatch(p -> Path.of(p).getFileName().toString().equals(TEMPLATES_REPO));
    }

    /**
     * {@code --fork-templates}: what the offer does on a yes, asking nothing. The clone goes to the
     * default path, which the offer only confirms; it needs a logged-in {@code gh}, or it says why not.
     */
    private void forkAndCloneTemplates(List<String> searchPaths) {
        if (hasExistingTemplatesSearchPath(searchPaths)) {
            BuildOutput.step("A templates repository is already among the search paths.");
            return;
        }
        var login = commandExists("gh") && commandExists("git") ? getGhLogin() : null;
        if (login == null) {
            BuildOutput.warn("isx did not fork or clone the templates.",
                    "--fork-templates needs gh and git, and gh logged in",
                    "with 'gh auth login'.");
            return;
        }
        var nwo = login + "/" + TEMPLATES_REPO;
        if (!ghRepoExists(nwo)) {
            BuildOutput.stepStart("Forking " + TEMPLATES_UPSTREAM);
            if (runHostCapturingExit("gh", "repo", "fork", TEMPLATES_UPSTREAM, "--clone=false") != 0) {
                BuildOutput.stepBreak();
                BuildOutput.warn(FORK_FAILED, "Fork it yourself at:", TEMPLATES_URL + "/fork");
                return;
            }
            BuildOutput.stepDone(line(nwo));
        }
        cloneAndAddSearchPath(null, nwo, defaultClonePath(), true);
    }

    private void offerTemplatesRepo() {
        var login = commandExists("gh") && commandExists("git") ? getGhLogin() : null;
        var prompts = login == null ? null : prompts();
        if (prompts == null) {
            pointAt("Community templates are in this repository. To use them, clone it and add the path of the clone:");
            return;
        }

        if (ghRepoExists(login + "/" + TEMPLATES_REPO)) {
            offerCloneTemplates(prompts, login);
        } else {
            offerForkAndCloneTemplates(prompts, login);
        }
    }

    /** {@code lead}, then the link to the upstream templates repository. */
    private static void pointAt(String lead) {
        Lines.wrap(lead).forEach(l -> BuildOutput.step(line(l)));
        BuildOutput.step(TerminalText.link(TEMPLATES_URL));
    }

    private String getGhLogin() {
        return credentials.ghCliLogin();
    }

    private boolean ghRepoExists(String nwo) {
        var outcome = Subprocess.command(List.of("gh", "api", "repos/" + nwo, "--silent"))
                .timeout(Duration.ofSeconds(30)).noInput().discard().run();
        return outcome instanceof Subprocess.Outcome.Exited exited && exited.code() == 0;
    }

    private void offerCloneTemplates(Prompts prompts, String login) {
        BuildOutput.step(format("Found %s on GitHub.", TerminalText.styled(BOLD, line(login + "/" + TEMPLATES_REPO))));
        var defaultPath = defaultClonePath();
        var clonePath = askClonePath(prompts, defaultPath);
        if (clonePath == null) return;
        cloneAndAddSearchPath(prompts, login + "/" + TEMPLATES_REPO, clonePath, clonePath.equals(defaultPath));
    }

    private static final String FORK_FAILED = "isx could not fork the templates repository.";

    private void offerForkAndCloneTemplates(Prompts prompts, String login) {
        BuildOutput.step("Your GitHub account does not have a copy of");
        BuildOutput.step(concat(TerminalText.styled(BOLD, literal(TEMPLATES_REPO)), literal(" yet.")));
        if (!askYesNo(prompts, "Fork " + TEMPLATES_UPSTREAM + " to your account?", true)) {
            pointAt("Not forked. Fork it yourself from:");
            return;
        }

        BuildOutput.stepStart("Forking " + TEMPLATES_UPSTREAM);
        var forkResult = runHostCapturingExit("gh", "repo", "fork", TEMPLATES_UPSTREAM, "--clone=false");
        if (forkResult != 0) {
            BuildOutput.stepBreak();
            // The URL as text: a warning's details are made safe, which a hyperlink's escapes are not
            BuildOutput.warn(FORK_FAILED, "Fork it yourself at:", TEMPLATES_URL + "/fork");
            return;
        }
        BuildOutput.stepDone(line(login + "/" + TEMPLATES_REPO));

        var defaultPath = defaultClonePath();
        var clonePath = askClonePath(prompts, defaultPath);
        if (clonePath == null) {
            BuildOutput.step("Not cloned. Clone it later with:");
            BuildOutput.stepNote(format("gh repo clone %s", line(login + "/" + TEMPLATES_REPO)));
            return;
        }
        cloneAndAddSearchPath(prompts, login + "/" + TEMPLATES_REPO, clonePath, clonePath.equals(defaultPath));
    }

    private static String defaultClonePath() {
        return Environment.configDir().resolve(TEMPLATES_REPO).toString();
    }

    static String askClonePath(Prompts prompts, String defaultPath) {
        sayCloneTarget(prompts, defaultPath);
        var answer = readInput(prompts.ask("(Y/n, or type another directory): "));
        // A person may type the word for Y or n, which is never taken as a directory name
        if (answer.equalsIgnoreCase("n") || answer.equalsIgnoreCase("no")) return null;
        if (answer.isEmpty() || answer.equalsIgnoreCase("y") || answer.equalsIgnoreCase("yes")) return defaultPath;
        return HostResourceSetup.expandHostTilde(answer);
    }

    /** {@code path} with the home directory written as {@code ~}, to keep a line short. */
    static String homeAbbreviated(String path) {
        var home = Environment.home().toString();
        return path.startsWith(home + "/") ? "~" + path.substring(home.length()) : path;
    }

    /**
     * "Clone your templates to {@code path}?", the home as ~: on one line when it fits the frame, and
     * otherwise with the directory on a line of its own (.claude/rules/interface-text.md "A line fits its frame").
     */
    static void sayCloneTarget(Prompts prompts, String path) {
        var question = "Clone your templates to " + homeAbbreviated(path) + "?";
        if (question.length() <= BOX_WIDTH - 4) {
            prompts.say(question);
        } else {
            prompts.say("Clone your templates to");
            prompts.say("  " + homeAbbreviated(path) + "?");
        }
    }

    /** Whether the person confirms cloning into {@code target}, a directory they typed or one isx adjusted. */
    static boolean confirmCloneTarget(Prompts prompts, Path target) {
        sayCloneTarget(prompts, target.toString());
        return askYesNo(prompts, "Clone them there?", true);
    }

    private void cloneAndAddSearchPath(Prompts prompts, String nwo, String targetPath, boolean alreadyConfirmed) {
        var target = Path.of(targetPath).toAbsolutePath().normalize();
        var adjusted = false;
        if (Files.isDirectory(target) && !target.getFileName().toString().equals(TEMPLATES_REPO)) {
            target = target.resolve(TEMPLATES_REPO);
            adjusted = true;
        }
        if (Files.isDirectory(target)) {
            BuildOutput.step("The directory exists already, so isx adds it as it is:");
            BuildOutput.step(line(target));
            addToSearchPaths(target.toString());
            return;
        }

        if ((!alreadyConfirmed || adjusted) && !confirmCloneTarget(prompts, target)) {
            Lines.step("Not cloned. You can type the path of a clone of your own below.");
            return;
        }

        BuildOutput.stepStart(format("Cloning %s", line(nwo)));
        var result = runHostCapturingExit("gh", "repo", "clone", nwo, target.toString());
        if (result != 0) {
            BuildOutput.stepBreak();
            BuildOutput.warn(literal("isx could not clone your templates."), literal("Clone this repository yourself, and type its path below:"), line(nwo));
            return;
        }
        BuildOutput.stepDone(line(target));
        addToSearchPaths(target.toString());
    }

    private void addToSearchPaths(String path) {
        var config = SpawnConfig.loadToChange("run 'isx init search-paths' again");
        var paths = new java.util.ArrayList<>(config.getSearchPaths());
        if (!paths.contains(path)) {
            paths.add(path);
            config.setSearchPaths(paths);
            config.save();
            BuildOutput.step("Added to search paths.");
        }
    }

    static int runHostCapturingExit(String... command) {
        dev.incusspawn.util.Privilege.check(command);
        var outcome = Subprocess.command(List.of(command))
                .unbounded("gh clones over the network, which takes as long as it takes; with no input, nothing here waits for a person")
                .noInput().discard().run();
        return outcome instanceof Subprocess.Outcome.Exited exited ? exited.code() : 1;
    }

    private void setupHostPaths() {
        setupPathList(
                SpawnConfig::getHostPaths,
                SpawnConfig::setHostPaths,
                alone ? "You have not added a code directory." : "'isx init code-directories' adds a code directory later.",
                "code-directories", codeDirAnswers, "--code-dir");
    }

    /**
     * The last step of the macOS flow: asks about the launch agents, marks init complete, and
     * only then installs them.
     * <p>
     * The marker comes before the install because {@code isx-proxy} exits
     * {@link ProxyService#EXIT_CONFIG} until init has completed, so a service installed ahead of
     * it fails its first start and init reports a proxy that is not responding (#938; design/native-image.md
     * has the full account). It comes after the question so that an init abandoned at the prompt
     * is still run again. The services are optional: declining them leaves init complete.
     *
     * @return whether the services are installed once this returns: found so, or installed now
     */
    boolean completeWithMacOsServices(Prompts prompts) throws IOException {
        var present = macOsServicesInstalled();
        if (present) BuildOutput.step("The VM and proxy services are installed.");
        var install = !present && wantsMacOsServices(prompts);
        markInitComplete();
        return present || install && installed("macos-services");
    }

    private boolean wantsMacOsServices(Prompts prompts) {
        if (service) return true;
        if (noService) {
            declined.add("macos-services");
            BuildOutput.step("Not installed, as --no-service asks.");
            return false;
        }
        // The full walk asked with its other questions, and the answer was No
        if (servicesDeclined) {
            declined.add("macos-services");
            BuildOutput.step("Not installed.");
            return false;
        }
        // A first run installs them without asking: nearly everyone wants them (#2412)
        if (firstRun && prompts != null) return true;
        if (prompts == null) {
            skipped.add("macos-services");
            skippedWithoutTerminal(literal("'isx init --service' installs the services,"), literal("and --no-service declines them."));
            return false;
        }
        if (!askYesNo(prompts, "Install the VM and proxy services?", true)) {
            declined.add("macos-services");
            BuildOutput.step("Not installed.");
            return false;
        }
        return true;
    }

    /**
     * The last step of the Linux flow, in the order {@link #completeWithMacOsServices} explains.
     * A service that is already running is covered too: on a re-run after an
     * {@code INIT_VERSION} bump, a restart by the upgrade would otherwise meet an outdated marker.
     * <p>
     * A running service found with an outdated marker is restarted once the marker is written,
     * unless the upgrade did it: the firewall step leaves its restart here, and nothing else could
     * make one while the marker was stale (#1048). Read from the marker rather than remembered, so
     * a restart owed by an earlier run that stopped before this step is still made. The upgrade's
     * restart is checked like an owed one: either fails the step when it leaves the service down
     * (#2604), with a warning that says what to run next (#2620), and counts only once the proxy
     * answers (#2619).
     */
    boolean completeWithProxyService(Prompts prompts) throws IOException {
        var active = proxyServiceActive();
        var install = !active && wantsProxyService(prompts);
        var restartOwed = active && !Environment.hasBeenInitialized();
        markInitComplete();
        if (active) {
            // A restart that failed, the upgrade's or an owed one, leaves the service down, so the
            // closing box ticks no setup (#2597, #2604). restartProxyService warns of its own failure.
            var upgraded = upgradeProxyService();
            if (!upgraded && restartOwed && !restartProxyService()) {
                failed.add("proxy-service");
                return false;
            }
            // The upgrade says only that it restarted; a unit it left down fails at once, unwaited.
            // One still coming up, systemd waiting out RestartSec included, is waited on below.
            if (upgraded && !proxyServiceStarting()) {
                ProxyService.warnNotRestarted(BuildOutput.bound(), notRestartedAdvice());
                failed.add("proxy-service");
                return false;
            }
            // A restarted Type=simple unit reads active before its new proxy can exit, so only an
            // answer counts (#2619).
            var restarted = upgraded || restartOwed || proxyRestartedEarlier;
            if (restarted) {
                BuildOutput.stepStart("Waiting for the proxy to answer");
                if (!proxyServiceAnswers()) {
                    BuildOutput.stepBreak();
                    var why = proxyServiceNotAnswering();
                    BuildOutput.warn(lines(why.message()), TerminalText.each(why.details()));
                    failed.add("proxy-service");
                    return false;
                }
                BuildOutput.stepDone();
            }
            // An answer may be another proxy's, which holds the ports the restarted unit needs (#1570).
            if (restarted && !answeringIsTheProxyService()) {
                failed.add("proxy-service");
                return false;
            }
            BuildOutput.step("The proxy service is running.");
            return true;
        }
        return install && installed("proxy-service");
    }

    /** Linux's closing box after a re-run: the next steps, naming a service whose install failed (#2597). */
    TerminalText[] linuxClosingSteps(boolean serviceInstalled, boolean continued) {
        var next = new ArrayList<>(List.of(nextSteps(linuxServices(serviceInstalled), failedService(), anyTemplateBuilt(),
                declined.contains("proxy-service"), templateStep())));
        if (continued) next.addAll(groupPending());
        return next.toArray(TerminalText[]::new);
    }

    /** macOS's closing box after a re-run, as {@link #linuxClosingSteps} is Linux's. */
    TerminalText[] macOsClosingSteps(boolean servicesInstalled) {
        return nextSteps(servicesInstalled ? Services.INSTALLED
                : skipped.contains("macos-services") ? Services.INSTALL_VM_AND_PROXY : Services.START_VM_AND_PROXY,
                failedService(), anyTemplateBuilt(), declined.contains("macos-services"), templateStep());
    }

    /** What the closing box names as not set up, when this run's service install failed; else null. */
    String failedService() {
        if (failed.contains("proxy-service")) return "the proxy service";
        if (failed.contains("macos-services")) return "the VM and proxy services";
        return null;
    }

    /** Installs the services for the step {@code id}, recording a failure for the closing box. */
    private boolean installed(String id) {
        if (installProxyService()) return true;
        failed.add(id);
        return false;
    }

    private boolean wantsProxyService(Prompts prompts) {
        if (service) return true;
        if (noService) {
            declined.add("proxy-service");
            BuildOutput.step("Not installed, as --no-service asks.");
            return false;
        }
        // The full walk asked with its other questions, and the answer was No
        if (servicesDeclined) {
            declined.add("proxy-service");
            BuildOutput.step("Not installed.");
            return false;
        }
        // A first run installs them without asking: nearly everyone wants them (#2412)
        if (firstRun && prompts != null) return true;
        if (prompts == null) {
            skipped.add("proxy-service");
            skippedWithoutTerminal(literal(noSudo ? "'isx init --no-sudo --service' installs the service," : "'isx init --service' installs the service,"),
                    literal("and --no-service declines it."));
            return false;
        }
        if (!askYesNo(prompts, "Install the proxy service?", true)) {
            declined.add("proxy-service");
            BuildOutput.step("Not installed.");
            return false;
        }
        return true;
    }

    void installGitRemoteShim() {
        var dir = gitRemoteShimDir();
        if (dir != null) installGitRemoteShim(dir);
    }

    /** Where a JVM isx gets its git remote helper: beside the isx on the PATH; null for a native one. */
    private static java.nio.file.Path gitRemoteShimDir() {
        if (System.getProperty("org.graalvm.version") != null) return null;
        var isxPath = HostPath.find("isx");
        return isxPath == null ? null : java.nio.file.Path.of(isxPath).getParent();
    }

    /** What {@link #installGitRemoteShim(java.nio.file.Path)} would write. */
    InitPlan.Assessment planGitRemoteShim() {
        var dir = gitRemoteShimDir();
        if (dir == null) return InitPlan.Assessment.done();
        var shimPath = dir.resolve("git-remote-isx");
        if (Files.exists(shimPath, java.nio.file.LinkOption.NOFOLLOW_LINKS) || !Files.isWritable(dir)) {
            return InitPlan.Assessment.done();
        }
        return InitPlan.Assessment.of(List.of(InitPlan.Change.write("Install the git remote helper",
                InitPlan.Who.NONE, shimPath.toString())));
    }

    /**
     * Writes the helper beside {@code isx} in {@code dir}, unless one is there. A directory the user
     * cannot write, such as a package's {@code /usr/bin}, is skipped quietly: warning there would
     * repeat on every init of such an install, and nothing the user does in init changes it.
     */
    void installGitRemoteShim(java.nio.file.Path dir) {
        try {
            var shimPath = dir.resolve("git-remote-isx");
            if (Files.exists(shimPath, java.nio.file.LinkOption.NOFOLLOW_LINKS) || !Files.isWritable(dir)) return;

            try (var is = getClass().getClassLoader().getResourceAsStream("git-remote-isx")) {
                if (is == null) return;
                // Durable: a helper a crash emptied would be kept, since the check above keeps one at the name
                HostFile.at(shimPath).durable().notFollowingLinks().executable().replace(is.readAllBytes());
                BuildOutput.step("Installed the Git remote helper:");
                BuildOutput.stepNote(line(shimPath));
            }
        } catch (Exception e) {
            BuildOutput.warn(format("Git cannot reach %s as remotes yet.", line(machines())), e instanceof HostFile.Failure written
                    ? fitted(written.getMessage())
                    : fitted("isx could not put git-remote-isx beside isx: " + failure(e) + "."));
        }
    }

    // --- isx init --plan (#2073) ---

    /**
     * {@code isx init --plan}: every step init would take on this host, from the same step lists
     * the run takes, each read without changing anything. No sudo, no prompt, no Incus write, and
     * on macOS no VM start: a VM that is not running leaves what Incus holds unknown.
     */
    CommandResult printPlan(OutputFormat outputFormat) {
        if (!Platform.isLinux() && !Platform.isMacOS()) {
            BuildOutput.error(literal("isx runs only on Linux and macOS."), thisOs());
            return CommandResult.valueOf(1);
        }
        if (incus == null && (Platform.isLinux() || VmManager.isRunning() && IncusClient.isReachable())) {
            incus = RuntimeServices.incus();
        }
        var entries = planEntries();
        if (outputFormat == OutputFormat.TABLE) {
            InitPlan.printTable(BuildOutput.results(), entries);
        } else {
            outputFormat.print(BuildOutput.results(), entries.stream().map(InitPlan::record).toList());
        }
        return CommandResult.SUCCESS;
    }

    /**
     * The steps in the order the run takes them, unnumbered ones included: Linux installs its
     * dependencies and macOS starts its VM first, and the git remote helper comes between the
     * credentials and the last steps.
     */
    List<InitStep> planSteps() {
        return Platform.isMacOS() ? macOsPlanSteps() : linuxPlanSteps();
    }

    List<InitStep> planSteps(boolean macOS) {
        return macOS ? macOsPlanSteps() : linuxPlanSteps();
    }

    private List<InitStep> macOsPlanSteps() {
        var steps = new ArrayList<InitStep>();
        steps.add(incusVm());
        steps.addAll(macOsSetup());
        steps.add(credentialSetup());
        steps.add(gitRemoteHelper());
        steps.addAll(macOsFinalSteps(macOsServicesStep(new AtomicBoolean())));
        return steps;
    }

    private List<InitStep> linuxPlanSteps() {
        var steps = new ArrayList<InitStep>();
        steps.add(dependencies());
        steps.addAll(linuxSetup());
        steps.add(credentialSetup());
        steps.add(gitRemoteHelper());
        steps.addAll(linuxFinalSteps(proxyServiceStep(new AtomicBoolean())));
        return steps;
    }

    /**
     * {@link #planSteps}, each with its standing on this host (a read that failed leaves its step
     * unknown), what only root can check counted
     * as done when the {@code --no-sudo} script recorded making it: the plan and the summary read
     * the record as {@code --no-sudo} does, so they never report its work as left (#2081).
     */
    List<InitPlan.Entry> planEntries() {
        return InitPlan.withRecord(planEntries(planSteps()), appliedByScript());
    }

    /** How the note of a step whose reading failed starts. */
    static final String PLAN_FAILED = "Could not read this step: ";

    static List<InitPlan.Entry> planEntries(List<InitStep> steps) {
        return steps.stream().map(step -> {
            InitPlan.Assessment assessment;
            try {
                assessment = step.plan().assess();
            } catch (Exception e) {
                assessment = InitPlan.Assessment.unknown(PLAN_FAILED + failure(e));
            }
            return new InitPlan.Entry(step.id(), step.title(), step.purpose(), String.join(" ", step.hint()), assessment);
        }).toList();
    }

    /** What a read-only host command answered: its exit code and output, stderr included. */
    record Query(int exitCode, String output) {}

    /**
     * Runs a host command the plan reads from, with no input, so it can never ask anything. Never
     * through sudo, in any form (Sanne on #2091): what only root can read is reported as not checked.
     */
    Query query(String... command) {
        if (command[0].equals("sudo")) {
            throw new IllegalArgumentException("the plan never runs sudo: " + String.join(" ", command));
        }
        var outcome = Subprocess.command(List.of(command)).timeout(Duration.ofSeconds(30)).noInput().merged(HOST_OUTPUT).run();
        return outcome instanceof Subprocess.Outcome.Exited exited
                ? new Query(exited.code(), exited.out().stdout().forParsing().strip()) : new Query(-1, "");
    }

    /** All a host command init reads prints, a firewall's rules included, and more. */
    private static final int HOST_OUTPUT = 1024 * 1024;

    /**
     * Whether polkit grants this user {@code action} as it stands, asked without interaction so
     * that no agent shows a password dialog. Asked only where {@code pkcheck} is installed.
     */
    boolean polkitAllows(String action) {
        return query("pkcheck", "--action-id", action, "--process", String.valueOf(ProcessHandle.current().pid()))
                .exitCode() == 0;
    }

    /** The filesystem holding {@code path}, as {@link CowPoolBacking#filesystemOf} reads it; tests choose it. */
    String filesystemOf(Path path) {
        return CowPoolBacking.filesystemOf(path);
    }

    /** The host's routes, which the plan checks the bridge against as doctor does; tests give their own. */
    List<String> hostRoutes() {
        return BridgeSubnetCheck.getHostRoutes();
    }

    /** A file of the host's, for the plan to read; tests point it elsewhere. */
    Path hostFile(String path) {
        return Path.of(path);
    }

    /** Whether Incus answers: on macOS, only when the VM is up and the plan holds a client. */
    private boolean incusReadable() {
        return incus != null && incusReachable();
    }

    /** Whether the Incus socket accepts this process, asked afresh as {@link #incusConnectivity} is. */
    boolean incusReachable() {
        return IncusClient.isReachable();
    }

    InitPlan.Assessment planSshKeyPair() {
        var changes = new ArrayList<InitPlan.Change>();
        if (!SshKeyManager.exists()) {
            changes.add(InitPlan.Change.write("Generate isx's own SSH key pair", InitPlan.Who.NONE,
                    Environment.sshKeyFile().toString()));
        }
        if (!SshKeyManager.hasSshConfigInclude()) {
            changes.add(InitPlan.Change.write("Include isx's SSH configuration in yours", InitPlan.Who.NONE,
                    Environment.home().resolve(".ssh/config").toString()));
        }
        return InitPlan.Assessment.of(changes);
    }

    /** Where config.yaml is, as a plan names it. */
    static String configFile() {
        return Environment.configDir().resolve("config.yaml").toString();
    }

    /**
     * What a step that asks for directories would offer: adding some when there are none, and
     * {@code offers} besides. Nothing needs it, so a step with something to offer is optional.
     */
    private static InitPlan.Assessment planPathList(List<String> paths, List<InitPlan.Change> offers, String what) {
        var changes = new ArrayList<>(offers);
        if (paths.isEmpty()) changes.add(InitPlan.Change.write("Add the " + what + " you name", InitPlan.Who.NONE, configFile()));
        var state = changes.isEmpty() ? InitPlan.State.DONE : InitPlan.State.OPTIONAL;
        return new InitPlan.Assessment(state, true, changes, null);
    }

    /** What {@link #setupSearchPaths} would offer. */
    InitPlan.Assessment planSearchPaths() {
        var paths = SpawnConfig.load().getSearchPaths();
        var offers = new ArrayList<InitPlan.Change>();
        // As offerTemplatesRepo decides, but for the gh login it asks GitHub for
        if (!hasExistingTemplatesSearchPath(paths) && hostHasCommand("gh") && hostHasCommand("git")) {
            offers.add(InitPlan.Change.write("Offer to fork and clone " + TEMPLATES_UPSTREAM + " with gh",
                    InitPlan.Who.NONE, defaultClonePath()));
        }
        return planPathList(paths, offers, "template directories");
    }

    /** What {@link #setupHostPaths} would offer. */
    InitPlan.Assessment planHostPaths() {
        return planPathList(SpawnConfig.load().getHostPaths(), List.of(), "code directories");
    }

    /** The trusted definitions, which the MCP step asks about; tests give their own. */
    Map<String, ImageDef> trustedDefinitions() {
        return ImageDef.loadTrusted();
    }

    /**
     * The built-in tools that are coding agents, by name: Claude Code, Codex, Pi, opencode, Gemini CLI, Bob Shell, Copilot CLI.
     * Read per call, never held in a static field: that would initialize the run-time-initialized
     * {@code RuntimeConstants} while the native image is built and bake its host paths in.
     */
    private static java.util.Set<String> codingAgents() {
        return RuntimeServices.toolSetups().stream()
                .filter(ToolSetup::codingAgent).map(ToolSetup::name).collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    /** The tools {@code delegate} can run in an instance ({@code mcp.DelegateAgent}); a template with another agent gets create and exec only. */
    private static final List<String> DELEGATE_AGENTS = List.of("claude", "codex", "pi", "opencode", "antigravity");

    /**
     * Templates that install a coding agent, whichever it is (#2178): an agent on the host uses
     * such a template however it runs, and {@code delegate} hands a task to the ones it can run.
     */
    private static List<String> mcpCandidates(Map<String, ImageDef> defs) {
        var agents = codingAgents();
        return defs.values().stream()
                .filter(def -> installsAny(def, defs, agents))
                .map(ImageDef::getName)
                .sorted()
                .toList();
    }

    private static boolean installsAny(ImageDef def, Map<String, ImageDef> defs, java.util.Collection<String> tools) {
        return ImageDef.chain(def, defs).stream().anyMatch(d -> d.getTools().stream().anyMatch(t -> tools.contains(t.getName())));
    }

    /** What {@link #setupMcp(Prompts, Map)} would offer: registering isx with Claude Code, and the approvals that are the person's. */
    InitPlan.Assessment planMcp() {
        // Without Claude Code the step still asks for the approvals, which another MCP client uses (#2078)
        var claude = hostHasCommand("claude");
        McpConfig mcp;
        try {
            mcp = McpConfig.load();
        } catch (McpConfig.Invalid e) {
            return InitPlan.Assessment.unknown(e.getMessage() + ".");
        }
        // Never 'claude mcp get', which starts the server it names: isx mcp would then sweep orphans
        List<List<String>> entries;
        try {
            entries = claude ? claudeMcpEntries() : List.of();
        } catch (IOException | IllegalArgumentException e) {
            return InitPlan.Assessment.unknown("Could not read Claude Code's configuration: " + failure(e));
        }
        var approved = mcp.templates();
        var candidates = mcpCandidates(trustedDefinitions());
        // The run asks about every candidate, but one already approved keeps its answer: only the rest is a change (#2130)
        var toApprove = candidates.stream().filter(n -> !approved.contains(n)).toList();
        var offers = new ArrayList<InitPlan.Change>();
        var missing = McpEntryProbe.missing(entries);
        if (missing != null) {
            offers.add(InitPlan.Change.run("Register isx mcp with Claude Code again, since its entry runs " + homeAbbreviated(missing)
                    + ", which is not there", InitPlan.Who.NONE, MCP_REGISTER_CLAUDE_COMMAND));
        } else if (claude && entries.isEmpty()) {
            var isx = isxPath();
            offers.add(InitPlan.Change.run("Register isx mcp with Claude Code for every project", InitPlan.Who.NONE,
                    McpLaunch.display(claudeMcpAddCommand(mcpLaunch(isx == null ? McpLaunch.PLACEHOLDER : isx)))));
        }
        if (!toApprove.isEmpty()) {
            // The person's step, which they can run alone, at a terminal (#2077)
            offers.add(new InitPlan.Change("Approve which of " + OutputFormat.andList(toApprove)
                    + " agents may create instances from", InitPlan.Who.APPROVAL, MCP_SETUP_COMMAND,
                    McpConfig.file().toString()));
        }
        // Registered, with no template to approve: the step asks, and has nothing to change
        if (offers.isEmpty()) return InitPlan.Assessment.done().asking();
        // With no template approved yet, no agent can use isx until the person approves one: to do
        var state = approved.isEmpty() && !candidates.isEmpty() ? InitPlan.State.PENDING : InitPlan.State.OPTIONAL;
        return new InitPlan.Assessment(state, true, offers, null);
    }

    InitPlan.Assessment planBridgeDns() {
        var write = List.of(InitPlan.Change.run("Point the intercepted domains at the proxy in incusbr0's DNS",
                InitPlan.Who.NONE, null));
        if (!incusReadable()) {
            if (Platform.isLinux() && !hostHasCommand("incus") || Platform.isMacOS() && incus == null) {
                return InitPlan.Assessment.of(write).noting("Read once Incus is set up.");
            }
            return InitPlan.Assessment.unknown("Incus does not answer this process.");
        }
        if (!incus.networkExists(dev.incusspawn.incus.BridgeAddress.BRIDGE)) return InitPlan.Assessment.of(write);
        // The config, not its domains alone: the block's host.isx.internal line is what
        // setupBridgeDns writes too while exposed-host-ports: lists a port
        return ProxyConfig.isBridgeDnsComplete(incus, SpawnConfig.load())
                ? InitPlan.Assessment.done() : InitPlan.Assessment.of(write);
    }

    /** Init's mark of completion, which its last step writes before it starts the service (#938). */
    private static List<InitPlan.Change> initMarker() {
        if (Environment.hasBeenInitialized()) return List.of();
        return List.of(InitPlan.Change.write("Mark init complete for this version of isx", InitPlan.Who.NONE,
                Environment.initCompleteMarker().toString()));
    }

    /** What {@link #completeWithProxyService} would change. */
    InitPlan.Assessment planProxyService() {
        var marker = InitPlan.Assessment.of(initMarker());
        if (proxyServiceActive()) {
            var changes = new ArrayList<InitPlan.Change>();
            var stale = ProxyService.serviceFilesStale();
            if (stale || !Environment.hasBeenInitialized()) {
                changes.add(InitPlan.Change.run("Restart the proxy service" + (stale
                        ? ", with its files brought up to date" : ""), InitPlan.Who.NONE,
                        "systemctl --user restart " + Environment.PROXY_SERVICE_NAME));
            }
            return InitPlan.combine(List.of(marker, InitPlan.Assessment.of(changes)));
        }
        var user = System.getProperty("user.name");
        var offers = new ArrayList<InitPlan.Change>(List.of(
                InitPlan.Change.write("Install the proxy as a systemd user service", InitPlan.Who.NONE,
                        Environment.proxyServiceFile().toString()),
                InitPlan.Change.run("Start it", InitPlan.Who.NONE,
                        "systemctl --user enable --now " + Environment.PROXY_SERVICE_NAME)));
        if (!Files.exists(hostFile("/var/lib/systemd/linger/" + user))) {
            offers.add(InitPlan.Change.sudo("Keep it running after you log out", "sudo loginctl enable-linger " + user));
        }
        return InitPlan.combine(List.of(marker, new InitPlan.Assessment(InitPlan.State.OPTIONAL, true, offers, SERVICE_NOTE)));
    }

    /**
     * What the plan and the summary say of a service not installed: the flag that installs it
     * without a terminal. 'isx proxy start' runs the proxy in the foreground, holding its caller,
     * which an agent took for the way to start it (#2081).
     */
    static final String SERVICE_NOTE = "Install the service with 'isx init --service', or decline it with --no-service;"
            + " 'isx proxy start' runs the proxy in the foreground instead, holding its terminal.";

    /** What {@link #completeWithMacOsServices} would change. */
    InitPlan.Assessment planMacOsServices() {
        var marker = InitPlan.Assessment.of(initMarker());
        if (macOsServicesInstalled()) return marker;
        return InitPlan.combine(List.of(marker, new InitPlan.Assessment(InitPlan.State.OPTIONAL, true, List.of(
                InitPlan.Change.write("Install the VM and the proxy as launch agents", InitPlan.Who.NONE,
                        Environment.home().resolve("Library/LaunchAgents").toString())), SERVICE_NOTE)));
    }

    /** What {@link #requireIncusHost} does on macOS before init: download the appliance if missing, start the VM. */
    InitPlan.Assessment planIncusVm() {
        if (incus != null) return InitPlan.Assessment.done();
        var changes = new ArrayList<InitPlan.Change>();
        if (!Files.exists(Environment.applianceKernel())
                || !Files.exists(Environment.applianceDiskImage()) && !Files.exists(Environment.vmDiskImage())) {
            changes.add(InitPlan.Change.write("Download the VM appliance", InitPlan.Who.NONE,
                    Environment.applianceDir().toString()));
        }
        changes.add(InitPlan.Change.run("Start the VM", InitPlan.Who.NONE, "isx vm start"));
        return InitPlan.Assessment.of(changes).noting(vmMemoryUndecided() ? vmMemoryNote() : null);
    }

    /** What {@link #setupMacOsCa} would change. */
    InitPlan.Assessment planMacOsCa() {
        var changes = new ArrayList<InitPlan.Change>();
        String note = null;
        if (incus == null) {
            changes.add(InitPlan.Change.write("Record the bridge's gateway", InitPlan.Who.NONE, configFile()));
            note = "The VM is not running, so what Incus holds is read once it is.";
        } else {
            if (!incus.networkExists(dev.incusspawn.incus.BridgeAddress.BRIDGE)) {
                changes.add(InitPlan.Change.run("Create the incusbr0 bridge", InitPlan.Who.NONE, null));
            }
            var gatewayIp = ProxyConfig.resolveGatewayIp(incus);
            if (!gatewayIp.equals(SpawnConfig.load().getIncusBridgeGateway())) {
                changes.add(InitPlan.Change.write("Record the bridge's gateway " + gatewayIp, InitPlan.Who.NONE, configFile()));
            }
        }
        if (!CertificateAuthority.exists()) {
            changes.add(InitPlan.Change.write("Generate the MITM CA certificate", InitPlan.Who.NONE,
                    Environment.configDir().resolve("ca.crt").toString()));
        }
        return InitPlan.Assessment.of(changes).noting(note);
    }

    /** The lines of a failed command's output shown under its step, the rest in the log. */
    static final int FAILED_OUTPUT_LINES = 10;

    /**
     * {@code command} with its output in the log, not on the screen, so a live step around it
     * keeps its one line (#2595). Its input is empty, so a package manager's question fails the
     * step rather than wait, unseen, behind its spinner; sudo asks on the tty, and only a sudo
     * that would ask freezes the line first, so its prompt is never drawn over. A failed
     * command's last lines are step notes, shown before the warning that follows.
     */
    static int runHost(String... command) {
        dev.incusspawn.util.Privilege.check(command);
        try {
            var ran = dev.incusspawn.util.SudoPrompt.run(stage -> stage
                    .unbounded("a package install ends by itself, and stopping it midway leaves it half done")
                    .noInput(), command);
            var output = ran.output();
            var exit = ran.exit();
            ClientLog.debug("$ " + dev.incusspawn.util.RootFile.shown(command) + " (exit " + exit + ")");
            output.toString().lines().map(String::strip).filter(l -> !l.isEmpty()).forEach(ClientLog::debug);
            if (exit != 0) {
                var lines = output.scrubbed().filledLines();
                for (var line : lines.subList(Math.max(0, lines.size() - FAILED_OUTPUT_LINES), lines.size())) {
                    BuildOutput.stepNote(TerminalText.guest(line));
                }
            }
            return exit;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            BuildOutput.warn(format("Failed to run: %s: %s", line(dev.incusspawn.util.RootFile.shown(command)), lines(failure(e))));
            return 1;
        }
    }

    String captureOutput(String... command) {
        dev.incusspawn.util.Privilege.check(command);
        var outcome = Subprocess.command(List.of(command))
                .unbounded("sudo may ask the person for their password on the terminal")
                .noInput().merged(HOST_OUTPUT).run();
        return outcome instanceof Subprocess.Outcome.Exited exited ? exited.out().stdout().forParsing().strip() : "";
    }

    /**
     * Run one host command of a step and say which one failed, so the step can withhold its
     * success line: a step reports what it did, not what it attempted (#1102).
     */
    boolean ran(String... command) {
        if (runHostQuiet(command) == 0) return true;
        BuildOutput.warn(format("Failed: %s", line(dev.incusspawn.util.RootFile.shown(command))));
        return false;
    }

    /**
     * Run a host command with its output captured, shown only when it fails, as
     * {@code Container.runQuiet()} does during build: firewall-cmd's {@code ALREADY_ENABLED} and
     * {@code NOT_ENABLED} warnings on a successful call are noise in the step (#906). The caller
     * reports the outcome.
     */
    int runHostQuiet(String... command) {
        dev.incusspawn.util.Privilege.check(command);
        try {
            // sudo may ask for a password on the tty, which a live step line would be drawn over:
            // only then is the line frozen, since a frozen line stays on the screen as a stale
            // "… label" above the step's mark (#2595). Its input is empty: its output is captured,
            // so a question of the command's own would wait unseen, and sudo asks on the tty
            var ran = dev.incusspawn.util.SudoPrompt.run(dev.incusspawn.util.SudoPrompt.SHORT, command);
            var output = ran.output();
            var exitCode = ran.exit();
            if (exitCode != 0) {
                // The host's own text, shown as text: notes, which the caller's report of the failure follows
                output.scrubbed().filledLines()
                        .forEach(line -> BuildOutput.note(TerminalText.guest(line)));
            }
            return exitCode;
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            BuildOutput.warn(format("Failed to run: %s: %s", line(dev.incusspawn.util.RootFile.shown(command)), lines(failure(e))));
            return 1;
        }
    }
}
