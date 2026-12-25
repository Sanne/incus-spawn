package dev.incusspawn;

import dev.incusspawn.command.*;
import dev.incusspawn.tui.PreTuiOutput;
import io.quarkus.runtime.annotations.QuarkusMain;
import org.aesh.AeshRuntimeRunner;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.impl.LazyHelp;
import org.aesh.command.option.Option;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import dev.incusspawn.tui.Logo;
import dev.incusspawn.tui.Tui;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.util.LogHostName;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.VirtualThreadPollers;

@QuarkusMain
public class IncusSpawn {

    public static void main(String[] args) {
        // First, before a class builds a script in a static field: the user's locale must not change text programs read (#3631)
        Locale.setDefault(Locale.ROOT);
        // As in run(): the poller mode is read once (#2129)
        VirtualThreadPollers.usePlatformThreads();
        // Before any thread logs: a native image cannot look the name up on a virtual thread (#3030)
        LogHostName.set();
        QuietLogging.apply();
        // Always exit, as Quarkus's main mode did: a stray non-daemon thread must not keep a finished command alive
        System.exit(new IncusSpawn().run(args));
    }

    public static final Set<String> HIDDEN_COMMANDS = Set.of(
            "git-remote-helper", "ssh-proxy"
    );
    /**
     * The commands shell completion never offers: the hidden ones, and {@code completion}, which
     * nobody tab-completes since it sets up tab completion (#1802).
     */
    public static final Set<String> NOT_COMPLETED = java.util.stream.Stream.concat(
            HIDDEN_COMMANDS.stream(), java.util.stream.Stream.of("completion")).collect(Collectors.toUnmodifiableSet());
    private static final Pattern ANSI_ESCAPE = Pattern.compile("\033\\[[^m]*m"); // raw ANSI: matches escapes, writes none

    public int run(String... args) {
        // Before any virtual thread waits on a socket: the poller mode is read once (#2129)
        VirtualThreadPollers.usePlatformThreads();
        // As in main(): before any thread logs (#3030)
        LogHostName.set();
        // A report's header band follows the terminal's theme, asked only when one is drawn
        dev.incusspawn.util.Report.themeProbe(dev.incusspawn.tui.TerminalThemeDetector::probeDark);
        try {
            if (looksLikeHelpQuestion(args)) {
                var question = new ArrayList<>(List.of(args));
                question.remove("--help");
                BuildOutput.error(TerminalText.literal("--help takes no question."),
                        TerminalText.format("Did you mean: isx ask %s", TerminalText.line(String.join(" ", question))),
                        TerminalText.literal("Use 'isx ask <question>' to ask an AI model (uses AI tokens from your account)."),
                        TerminalText.literal("Use 'isx --help' for command usage."));
                return 1;
            }
            if (refuseMacOsOnly(args, Platform.isMacOS())) return 1;
            var topCommand = Platform.isMacOS()
                    ? IncusSpawnCommand.class
                    : IncusSpawnLinuxCommand.class;
            // Colour only where aesh's own runner gives it: not piped, not under NO_COLOR
            if (isTopLevelHelp(args)) {
                var help = LazyHelp.render(topCommand, args, BuildOutput.ansi());
                if (help != null) {
                    BuildOutput.results().println(withLogo(filterHiddenCommands(help), System::getenv));
                    return 0;
                }
            } else if (isSubcommandHelp(args)) {
                var help = LazyHelp.render(topCommand, args, BuildOutput.ansi());
                if (help != null) {
                    BuildOutput.results().println(filterHiddenCommands(help));
                    return 0;
                }
            }
            // A session that predates the user's incus-admin membership runs the command under sg (#2167)
            if (!Platform.isMacOS()) {
                var continued = GroupContinuation.runIfNeeded(args);
                if (continued >= 0) return continued;
            }
            if (args.length == 0) {
                return launchTui() ? 0 : 1;
            }
            if (args[0].equals(Completers.REQUEST)) {
                // A shell's TAB: the words after "--" (#1744).
                var words = java.util.Arrays.asList(args).subList(1, args.length);
                if (!words.isEmpty() && words.getFirst().equals("--")) words = words.subList(1, words.size());
                Completers.answer(topCommand, words, BuildOutput.results());
                return 0;
            }
            var result = AeshRuntimeRunner.builder()
                    .command(topCommand)
                    .args(args)
                    .execute();
            return result != null ? result.getResultValue() : 1;
        } catch (Exception e) {
            // A step the exception cut short must not keep drawing around the error
            BuildOutput.abandonStep();
            BuildOutput.error(TerminalText.lines(BaseCommand.failure(e)));
            return 1;
        }
    }

    /**
     * {@code isx vm} on Linux: the command exists, only not here, so say that rather than let aesh
     * call it unknown (#1441).
     */
    static boolean refuseMacOsOnly(String[] args, boolean macOS) {
        if (macOS || args.length == 0 || !args[0].equals("vm")) return false;
        BuildOutput.error("'isx vm' is macOS only.",
                "On macOS it manages the Linux VM that runs Incus; on Linux, Incus runs on the host itself.");
        return true;
    }

    private static boolean isTopLevelHelp(String[] args) {
        return args.length == 1 && (args[0].equals("--help") || args[0].equals("-h"));
    }

    private static boolean isSubcommandHelp(String[] args) {
        if (args.length < 2 || args[0].equals(Completers.REQUEST)) return false;
        for (var arg : args) {
            if (arg.equals("--")) return false;
            if (arg.equals("--help") || arg.equals("-h")) return true;
        }
        return false;
    }

    /**
     * The top-level help as a person at a terminal sees it: the logo, with the description the
     * help opens with beside its middle row, then the rest. Anywhere else, and for a help that
     * does not open with a description above its usage line, {@code help} as it is, so a script
     * reads what it always read.
     */
    static String withLogo(String help, UnaryOperator<String> env) {
        if (!BuildOutput.ansi()) return help;
        var lines = help.lines().toList();
        if (lines.size() < 2 || !BuildOutput.stripAnsi(lines.get(1)).startsWith("Usage:")) return help;
        var out = new ArrayList<>(Logo.beside(List.of("", lines.getFirst(), ""), env));
        out.add("");
        out.addAll(lines.subList(1, lines.size()));
        return String.join("\n", out);
    }

    /** What {@code isx --version} prints: the logo beside its three lines for a person at a terminal, the lines alone anywhere else. */
    static List<String> versionLines(BuildInfo info, UnaryOperator<String> env) {
        return Logo.beside(List.of(
                "isx " + info.displayVersion() + " (" + info.gitSha() + ")",
                "incus client " + info.incusClient() + ", server " + info.incusServer(),
                info.runtime()), env);
    }

    static String filterHiddenCommands(String help) {
        return help.lines()
                .filter(line -> {
                    var stripped = ANSI_ESCAPE.matcher(line).replaceAll("").stripLeading();
                    return HIDDEN_COMMANDS.stream()
                            .noneMatch(cmd -> stripped.startsWith(cmd + " ") || stripped.equals(cmd));
                })
                .collect(Collectors.joining("\n"));
    }

    private static boolean looksLikeHelpQuestion(String[] args) {
        if (args.length < 2) return false;
        var first = args[0];
        return first.equals("--help") && !args[1].startsWith("-");
    }

    static boolean launchTui() {
        return launchTui(InitCommand::requireInit, Tui::new);
    }

    /** {@link #launchTui()} with its two steps given, so a test can drive the hand-over between them. */
    static boolean launchTui(java.util.function.BooleanSupplier ready,
                             java.util.function.Supplier<Tui> tui) {
        // What isx prints while getting ready (the macOS VM starting, init) would be drawn over
        // by the TUI: hold the warnings for its log, and let it wait for anything else (#1154).
        try (var preTui = PreTuiOutput.begin()) {
            if (!ready.getAsBoolean()) return false;
            return tui.get().run(preTui);
        }
    }

    static CommandResult runTop(boolean versionRequested, String format) {
        // Parsed first: an unknown format is refused whatever else was asked
        var parsed = OutputFormat.parse(format);
        if (format != null && !versionRequested) {
            throw new IllegalArgumentException("--format goes with --version: 'isx --version --format=" + format + "'");
        }
        if (versionRequested) {
            var info = BuildInfo.instance();
            var results = BuildOutput.results();
            if (parsed == OutputFormat.TABLE) versionLines(info, System::getenv).forEach(results::println);
            else parsed.printOne(results, versionRecord(info));
            return CommandResult.SUCCESS;
        }
        return launchTui() ? CommandResult.SUCCESS : CommandResult.valueOf(1);
    }

    /**
     * {@code isx --version --format=plain|json}: the version for a script, which the three lines
     * people read are not. A contract like every such record: fields are added at the end, never
     * renamed, removed or reordered. {@code display_version} is the one people read and
     * {@code version} the one builds are compared by, as {@code isx proxy status} names them.
     */
    static Map<String, Object> versionRecord(BuildInfo info) {
        var record = new LinkedHashMap<String, Object>();
        // First, since it is the one a script wants from 'cut -f1': in a development build
        // version() is the build's placeholder, 0.0.0-SNAPSHOT
        record.put("display_version", info.displayVersion());
        record.put("version", info.version());
        record.put("commit", info.gitSha());
        record.put("incus_client", info.incusClient());
        record.put("incus_server", info.incusServer());
        record.put("runtime", info.runtime());
        return record;
    }

    // macOS variant: includes the `vm` appliance command group.
    @CommandDefinition(name = "isx",
            description = "Safe sandboxes for AI coding agents",
            groupCommands = {
                InitCommand.class, BuildCommand.class, ProjectCommand.class,
                BranchCommand.class, ShellCommand.class, StartCommand.class, StopCommand.class, ExecCommand.class, PurposeCommand.class,
                RunCommand.class, ListCommand.class, OverviewCommand.class,
                DestroyCommand.class, UpdateAllCommand.class, ProxyCommand.class,
                CleanCommand.class, ResetCommand.class, CompletionCommand.class, TemplatesCommand.class,
                GitRemoteHelperCommand.class, SshProxyCommand.class,
                VmCommand.class, UpdateBaseCommand.class, DoctorCommand.class,
                AskCommand.class, ToolsCommand.class, AccountCommand.class, AgentCommand.class, McpCommand.class,
                ValidateCommand.class, WorkshopCommand.class
            }, generateHelp = true)
    public static class IncusSpawnCommand extends BaseCommand {
        @Option(shortName = 'V', name = "version", hasValue = false, description = "Display version info")
        boolean versionRequested;
        @Option(name = "format", completer = dev.incusspawn.command.Completers.Format.class,
                description = "With --version: table (default), plain or json")
        String format;
        @Override
        protected CommandResult doExecute() {
            return runTop(versionRequested, format);
        }
    }

    // Linux variant: identical to {@link IncusSpawnCommand} but without the macOS-only `vm` group,
    // so `isx vm` never appears in `isx --help` on Linux; {@link #refuseMacOsOnly} says it is macOS only.
    @CommandDefinition(name = "isx",
            description = "Safe sandboxes for AI coding agents",
            groupCommands = {
                InitCommand.class, BuildCommand.class, ProjectCommand.class,
                BranchCommand.class, ShellCommand.class, StartCommand.class, StopCommand.class, ExecCommand.class, PurposeCommand.class,
                RunCommand.class, ListCommand.class, OverviewCommand.class,
                DestroyCommand.class, UpdateAllCommand.class, ProxyCommand.class,
                CleanCommand.class, ResetCommand.class, CompletionCommand.class, TemplatesCommand.class,
                GitRemoteHelperCommand.class, SshProxyCommand.class,
                UpdateBaseCommand.class, DoctorCommand.class,
                AskCommand.class, ToolsCommand.class, AccountCommand.class, AgentCommand.class, McpCommand.class,
                ValidateCommand.class, WorkshopCommand.class
            }, generateHelp = true)
    public static class IncusSpawnLinuxCommand extends BaseCommand {
        @Option(shortName = 'V', name = "version", hasValue = false, description = "Display version info")
        boolean versionRequested;
        @Option(name = "format", completer = dev.incusspawn.command.Completers.Format.class,
                description = "With --version: table (default), plain or json")
        String format;
        @Override
        protected CommandResult doExecute() {
            return runTop(versionRequested, format);
        }
    }
}
