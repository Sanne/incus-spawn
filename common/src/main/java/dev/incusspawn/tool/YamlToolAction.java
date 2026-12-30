package dev.incusspawn.tool;

import dev.incusspawn.Clipboard;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.HostPath;
import dev.incusspawn.util.Subprocess;
import java.io.IOException;
import java.time.Duration;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * Adapts a YAML-declared action entry into a ToolAction.
 * Handles template variable interpolation and execution for url, command, and copy-to-clipboard types.
 */
public class YamlToolAction implements ToolAction {

    public static final String TYPE_URL = "url";
    public static final String TYPE_COMMAND = "command";
    private static final String TYPE_SHELL = "shell";
    private static final String TYPE_COPY_TO_CLIPBOARD = "copy-to-clipboard";
    public static final String EXPAND_REPOS = "repos";

    private static final String VSCODE_REMOTE = "vscode://vscode-remote/";

    /** How long 'code' has to open a folder before it is taken to be waiting on the window it opened. */
    private static final Duration FOLDER_OPENED = Duration.ofSeconds(5);
    /** How long 'code --list-extensions' may take, and what of its list is kept. */
    private static final Duration EXTENSIONS_LIMIT = Duration.ofSeconds(10);
    private static final int EXTENSIONS_OUTPUT = 256 * 1024;

    private final String toolName;
    private final ToolDef.ActionEntry entry;
    private final ActionContext.RepoInfo repo; // null if not expanded
    private final boolean bringsAppForward; // false for a project-local tool's macos_app

    public YamlToolAction(String toolName, ToolDef.ActionEntry entry) {
        this(toolName, entry, null);
    }

    public YamlToolAction(String toolName, ToolDef.ActionEntry entry, ActionContext.RepoInfo repo) {
        this(toolName, entry, repo, true);
    }

    /** {@code bringsAppForward} false ignores the entry's {@code macos_app}, as for a project's own tool. */
    public YamlToolAction(String toolName, ToolDef.ActionEntry entry, ActionContext.RepoInfo repo,
                          boolean bringsAppForward) {
        this.toolName = toolName;
        this.entry = entry;
        this.repo = repo;
        this.bringsAppForward = bringsAppForward;
    }

    /** The macOS app to bring forward after the URL opens, or null. */
    String macosApp() {
        return bringsAppForward ? entry.getMacosApp() : null;
    }

    @Override
    public String toolName() {
        return toolName;
    }

    @Override
    public java.util.Optional<String> id() {
        var baseId = entry.getId();
        if (baseId == null) return java.util.Optional.empty();
        if (repo != null) return java.util.Optional.of(baseId + "/" + repo.name());
        return java.util.Optional.of(baseId);
    }

    @Override
    public String label() {
        return interpolate(entry.getLabel(), null);
    }

    @Override
    public boolean requiresRunning() {
        return entry.isRequiresRunning();
    }

    @Override
    public boolean isShellMenu() {
        return entry.isShellMenu();
    }

    @Override
    public java.util.Optional<String> shortcut() {
        var s = entry.getShortcut();
        return s == null || s.isBlank() ? java.util.Optional.empty() : java.util.Optional.of(s);
    }

    @Override
    public java.util.Optional<String> type() {
        var t = entry.getType();
        return t == null || t.isBlank() ? java.util.Optional.empty() : java.util.Optional.of(t);
    }

    @Override
    public Object expandedFrom() {
        return entry;
    }

    @Override
    public java.util.Optional<String> repoPath() {
        return repo != null ? java.util.Optional.of(repo.path()) : java.util.Optional.empty();
    }

    public boolean isUrl() {
        return TYPE_URL.equals(entry.getType());
    }

    public String resolveUrl(ActionContext context) {
        return isUrl() ? interpolate(entry.getUrl(), context) : null;
    }

    @Override
    public java.util.Optional<String> shellCommand(ActionContext context) {
        if (!TYPE_SHELL.equals(entry.getType())) return java.util.Optional.empty();
        var cmd = interpolate(entry.getCommand(), context);
        return (cmd == null || cmd.isBlank()) ? java.util.Optional.empty() : java.util.Optional.of(cmd);
    }

    @Override
    public boolean needsDeferredExecution() {
        return TYPE_COMMAND.equals(entry.getType());
    }

    public boolean shouldAutoReturn() {
        return entry.isAutoReturn();
    }

    @Override
    public ActionResult execute(ActionContext context) {
        return run(context, null, null);
    }

    @Override
    public ActionResult execute(ActionContext context, UnaryOperator<String> ask) {
        return run(context, ask, null);
    }

    public ActionResult execute(ActionContext context, UnaryOperator<String> ask, VscodeProfile.Chooser choose) {
        return run(context, ask, choose);
    }

    @Override
    public ActionResult executeWithoutPrompting(ActionContext context) {
        // These take the terminal over; nothing that does not own it may run them.
        if (TYPE_COMMAND.equals(entry.getType()) || TYPE_SHELL.equals(entry.getType())) {
            return ActionResult.error("'" + label() + "' takes over the terminal, so it cannot run from this menu."
                    + " Run it with 'isx run' or from the TUI.");
        }
        return run(context, null, null);
    }

    /** {@code ask} shows a question and returns its answer, null at EOF; null itself when nothing may be asked. */
    private ActionResult run(ActionContext context, UnaryOperator<String> ask, VscodeProfile.Chooser choose) {
        var type = entry.getType();
        if (type == null || type.isBlank()) {
            return ActionResult.error("The action '" + label() + "' of the tool " + toolName + " does not set a type.");
        }

        return switch (type) {
            case TYPE_URL -> executeUrl(context, ask, choose);
            case TYPE_COMMAND -> executeCommand(context);
            case TYPE_SHELL -> ActionResult.error("The shell action '" + label() + "' does not set a command.");
            case TYPE_COPY_TO_CLIPBOARD -> executeCopyToClipboard(context);
            default -> ActionResult.error("The action '" + label() + "' has the type '" + type + "', which isx does not know.");
        };
    }

    public static boolean isVscodeSshUrl(String url) {
        return url != null && url.regionMatches(true, 0, VSCODE_REMOTE, 0, VSCODE_REMOTE.length())
                && url.startsWith("ssh-remote+", VSCODE_REMOTE.length());
    }

    String wslDistribution() {
        return dev.incusspawn.Environment.strippedEnv("WSL_DISTRO_NAME");
    }

    private ActionResult executeUrl(ActionContext context, UnaryOperator<String> ask, VscodeProfile.Chooser choose) {
        var url = interpolate(entry.getUrl(), context);
        if (url == null || url.isBlank()) {
            return ActionResult.error("The action '" + label() + "' does not set a URL.");
        }

        String directory = "";
        String distribution = "";
        if (isVscodeSshUrl(url)) {
            distribution = wslDistribution();
            try {
                var saved = VscodeProfile.forDistribution(distribution);
                if (saved.isEmpty()) {
                    if (choose == null) return ActionResult.error("Run 'isx setup' to choose your VS Code profile, then open the instance again.");
                    saved = choose.choose(distribution);
                    if (saved.isEmpty()) return ActionResult.error("No VS Code profile chosen. Open the instance again to choose one.");
                }
                directory = saved.get();
            } catch (IOException e) {
                return ActionResult.error(e.getMessage());
            }
        }
        return openUrl(url, directory, distribution, ask);
    }

    ActionResult openUrl(String url, String directory, String distribution, UnaryOperator<String> ask) {
        var wsl = !distribution.isEmpty();
        if (wsl || !directory.isEmpty()) {
            try {
                List<String> code;
                if (wsl) {
                    code = VscodeProfile.windowsCli();
                } else {
                    var cli = findVscodeCli();
                    if (cli == null) return ActionResult.error("Install the VS Code 'code' command to open the isx profile.");
                    code = List.of(cli);
                }
                if (!isVscodeExtensionInstalled(code, directory, "ms-vscode-remote.remote-ssh")) {
                    if (directory.isEmpty()) return missingRemoteSsh(ask, VscodeProbe.HOST);
                    var where = wsl ? " in Windows PowerShell" : "";
                    return ActionResult.error("Install Remote - SSH by running 'code --user-data-dir \"" + directory
                            + "\" --install-extension ms-vscode-remote.remote-ssh'" + where + ".");
                }
                var opened = openVscodeFolder(code, toVscodeRemoteFolderUri(url), directory);
                if (opened != null) return opened;
            } catch (IOException e) {
                if (!directory.isEmpty()) return ActionResult.error(e.getMessage());
            }
            return openLink(url);
        }

        var prereq = checkUrlPrerequisites(url, ask);
        if (prereq != null) {
            return prereq;
        }

        var cliResult = tryOpenWithVscodeCli(url);
        if (cliResult != null) {
            return cliResult;
        }

        return openLink(url);
    }

    private ActionResult openLink(String url) {
        if (dev.incusspawn.Platform.openUrl(url)) {
            // Best effort and in the background: the URL did open, and the app shows its window later.
            if (macosApp() != null) {
                dev.incusspawn.Platform.bringMacAppToFrontSoon(macosApp());
            }
            return ActionResult.ok("Opened " + url);
        } else {
            return ActionResult.error("Could not open " + url + ": the program that opens links on this host did not open it.");
        }
    }

    /**
     * For vscode-remote SSH URLs, launch via the {@code code} CLI with
     * {@code --disable-workspace-trust} to suppress the trust prompt.
     * The remote-side machine setting alone does not suppress it because
     * the prompt is rendered by the local VS Code client.
     *
     * @return an ActionResult if handled (success or failure), null to fall back to Platform.openUrl
     */
    private static ActionResult tryOpenWithVscodeCli(String url) {
        var folderUri = toVscodeRemoteFolderUri(url);
        if (folderUri == null) {
            return null;
        }
        var codePath = findVscodeCli();
        if (codePath == null) {
            return null;
        }
        return openVscodeFolder(List.of(codePath), folderUri, "");
    }

    private static ActionResult openVscodeFolder(List<String> codePath, String folderUri, String directory) {
        try (var p = Subprocess.launch(VscodeProfile.command(codePath, directory, "--folder-uri", folderUri, "--disable-workspace-trust"))
                .noInput().discard().start()) {
            var exit = p.exitWithin(FOLDER_OPENED);
            if (exit.isPresent()) {
                if (exit.getAsInt() == 0) {
                    return ActionResult.ok("Opened " + folderUri);
                }
                return ActionResult.error("VS Code's 'code' command failed with exit code " + exit.getAsInt() + ", so the folder did not open.");
            }
            // Interrupted too: stopping 'code' would close the window it may still wait on, a descendant
            p.detach("'code' may wait on the VS Code window it opened");
            if (Thread.currentThread().isInterrupted()) {
                return ActionResult.error("Interrupted while VS Code was opening the folder.");
            }
            return ActionResult.ok("Opened " + folderUri);
        } catch (IOException e) {
            return directory.isEmpty() ? null : ActionResult.error("Could not open the isx VS Code profile: " + e.getMessage());
        }
    }

    static String toVscodeRemoteFolderUri(String vscodeUrl) {
        if (!vscodeUrl.regionMatches(true, 0, VSCODE_REMOTE, 0, VSCODE_REMOTE.length())) {
            return null;
        }
        return "vscode-remote://" + vscodeUrl.substring(VSCODE_REMOTE.length());
    }

    private ActionResult executeCommand(ActionContext context) {
        var cmd = interpolate(entry.getCommand(), context);
        if (cmd == null || cmd.isBlank()) {
            return ActionResult.error("The action '" + label() + "' does not set a command.");
        }
        BuildOutput.releaseTerminal();
        var outcome = Subprocess.interactive(List.of("sh", "-c", cmd))
                .unbounded("a tool's action the person chose, which runs as long as they use it").wholeTerminal().run();
        return switch (outcome) {
            case Subprocess.Outcome.Exited exited when exited.code() == 0 -> ActionResult.ok("'" + label() + "' finished");
            case Subprocess.Outcome.Exited exited ->
                    ActionResult.error("'" + label() + "' failed with exit code " + exited.code() + ": " + cmd);
            case Subprocess.Outcome.FailedToStart f ->
                    ActionResult.error("Could not start '" + label() + "' (" + cmd + "): " + f.cause().getMessage());
            case Subprocess.Outcome.TimedOut t -> ActionResult.error("'" + label() + "' was interrupted: " + cmd);
            case Subprocess.Outcome.Cancelled c -> ActionResult.error("'" + label() + "' was interrupted: " + cmd);
            case Subprocess.Outcome.Interrupted i -> ActionResult.error("'" + label() + "' was interrupted: " + cmd);
        };
    }

    private ActionResult executeCopyToClipboard(ActionContext context) {
        var text = interpolate(entry.getText(), context);
        if (text == null || text.isBlank()) {
            return ActionResult.error("The action '" + label() + "' does not set a text to copy.");
        }
        if (Clipboard.copy(text)) {
            return ActionResult.ok("Copied to clipboard");
        } else {
            return ActionResult.copyByHand("Copy this text: " + text);
        }
    }

    private String interpolate(String template, ActionContext context) {
        if (template == null) return "";
        var result = template;

        // Repo-specific variables (from expansion)
        if (repo != null) {
            result = result.replace("${repo_name}", repo.name());
            result = result.replace("${repo_path}", repo.path());
            // Host sources have no upstream URL, including when an action never uses this variable.
            result = result.replace("${repo_url}", repo.url() == null ? "" : repo.url());
        }

        // Instance variables (available when executing, not when generating label)
        if (context != null) {
            result = result.replace("${ip}", context.ipv4());
            result = result.replace("${name}", context.instanceName());
            result = result.replace("${parent}", context.parent());
        }

        return result;
    }

    // --- URL scheme prerequisite checks ---

    static ActionResult checkUrlPrerequisites(String url, UnaryOperator<String> ask) {
        var scheme = extractScheme(url);
        if (scheme == null) return null;

        return switch (scheme) {
            case "vscode" -> checkVscodePrerequisites(url, ask, VscodeProbe.HOST);
            case "jetbrains-gateway" -> checkGatewayPrerequisites();
            default -> null;
        };
    }

    static String extractScheme(String url) {
        int idx = url.indexOf("://");
        return idx > 0 ? url.substring(0, idx).toLowerCase(java.util.Locale.ROOT) : null;
    }

    /** What the VS Code checks ask the host, so a test can answer instead. */
    interface VscodeProbe {
        String cli();
        boolean installed();
        boolean hasExtension(String cli, String extensionId) throws IOException;
        boolean open(String url);

        VscodeProbe HOST = new VscodeProbe() {
            @Override public String cli() { return findVscodeCli(); }
            @Override public boolean installed() { return isVscodeInstalled(); }
            @Override public boolean hasExtension(String cli, String extensionId) throws IOException {
                return isVscodeExtensionInstalled(List.of(cli), "", extensionId);
            }
            @Override public boolean open(String url) { return dev.incusspawn.Platform.openUrl(url); }
        };
    }

    static ActionResult checkVscodePrerequisites(String url, UnaryOperator<String> ask, VscodeProbe probe) {
        var codePath = probe.cli();
        if (codePath == null && !probe.installed()) {
            return ActionResult.error(
                    "Could not find VS Code on this host.\n" +
                    "Install it from https://code.visualstudio.com/, then try the action again.");
        }

        if (codePath != null && isVscodeSshUrl(url)) {
            boolean installed;
            try {
                installed = probe.hasExtension(codePath, "ms-vscode-remote.remote-ssh");
            } catch (IOException e) {
                return null; // The usual profile can still open through the desktop URL handler.
            }
            if (!installed) {
                return missingRemoteSsh(ask, probe);
            }
        }

        return null;
    }

    private static ActionResult missingRemoteSsh(UnaryOperator<String> ask, VscodeProbe probe) {
        var notInstalled = ActionResult.error("VS Code's 'Remote - SSH' extension is not installed."
                + " Install ms-vscode-remote.remote-ssh, then try the action again.");
        if (ask == null) return notInstalled;
        BuildOutput.step(
                "This action needs VS Code's 'Remote - SSH' extension, which is not installed.");
        // EOF is nobody confirming: open nothing (#1786)
        if (ask.apply("Press Enter to open the extension in VS Code, where you install it:") == null) return notInstalled;
        // Nothing opened is no installation to wait for
        if (!probe.open("vscode:extension/ms-vscode-remote.remote-ssh")) return notInstalled;
        return ActionResult.error(
                "Once VS Code has installed the extension, try the action again.");
    }

    private static ActionResult checkGatewayPrerequisites() {
        if (!isSchemeHandlerAvailable("jetbrains-gateway")) {
            return ActionResult.error(
                    "Could not find JetBrains Gateway on this host.\n" +
                    "Install it from https://www.jetbrains.com/remote-development/gateway/, then try the action again.");
        }
        return null;
    }

    static String findVscodeCli() {
        if (isCommandAvailable("code")) {
            return "code";
        }
        if (dev.incusspawn.Platform.isMacOS()) {
            var bundled = "/Applications/Visual Studio Code.app/Contents/Resources/app/bin/code";
            if (new java.io.File(bundled).canExecute()) {
                return bundled;
            }
        }
        return null;
    }

    private static boolean isVscodeInstalled() {
        if (findVscodeCli() != null) return true;
        if (dev.incusspawn.Platform.isMacOS()) {
            return isMacAppInstalled("Visual Studio Code");
        }
        if (dev.incusspawn.Platform.isLinux()) {
            return isSchemeHandlerAvailable("vscode");
        }
        return false;
    }

    static boolean isCommandAvailable(String command) {
        return HostPath.isOnPath(command);
    }

    static boolean isVscodeExtensionInstalled(List<String> codePath, String directory, String extensionId) throws IOException {
        var outcome = Subprocess.command(VscodeProfile.command(codePath, directory, "--list-extensions"))
                .timeout(EXTENSIONS_LIMIT).noInput().capture(EXTENSIONS_OUTPUT, 4096).run();
        if (outcome instanceof Subprocess.Outcome.FailedToStart failure) {
            throw new IOException("Could not start the VS Code CLI: " + failure.cause().getMessage(), failure.cause());
        }
        // A timeout or incomplete list cannot establish that the extension is missing.
        if (!(outcome instanceof Subprocess.Outcome.Exited exited)) return true;
        var out = exited.out();
        if (exited.code() != 0) {
            var detail = out.stderr().toString();
            throw new IOException("The VS Code CLI failed to list extensions (exit code " + exited.code() + ")."
                    + (detail.isEmpty() ? "" : "\n" + detail));
        }
        return out.cutShort() || out.stdoutBytes() > EXTENSIONS_OUTPUT
                || out.stdout().forParsing().lines().anyMatch(line -> line.trim().equalsIgnoreCase(extensionId));
    }

    static boolean isSchemeHandlerAvailable(String scheme) {
        if (dev.incusspawn.Platform.isLinux()) {
            var outcome = Subprocess.probe(List.of("xdg-mime", "query", "default", "x-scheme-handler/" + scheme)).run();
            return !(outcome instanceof Subprocess.Outcome.Exited exited) || !exited.out().stdout().forParsing().trim().isEmpty();
        }
        if (dev.incusspawn.Platform.isMacOS()) {
            return isMacSchemeHandlerAvailable(scheme);
        }
        return true;
    }

    private static boolean isMacSchemeHandlerAvailable(String scheme) {
        var script = "ObjC.import('AppKit');" +
                "var ws = $.NSWorkspace.sharedWorkspace;" +
                "var url = $.NSURL.URLWithString('" + scheme + "://x');" +
                "var r = '';" +
                "try { r = ws.URLForApplicationToOpenURL(url).path.js; } catch(e) {}" +
                "r;";
        var outcome = Subprocess.probe(List.of("osascript", "-l", "JavaScript", "-e", script)).run();
        return !(outcome instanceof Subprocess.Outcome.Exited exited) || exited.code() != 0
                || !exited.out().stdout().forParsing().trim().isEmpty();
    }

    private static boolean isMacAppInstalled(String appName) {
        return switch (Subprocess.probe(List.of("open", "-Ra", appName)).run()) {
            case Subprocess.Outcome.Exited exited -> exited.code() == 0;
            case Subprocess.Outcome.TimedOut t -> false;
            // When it cannot tell, it says installed: the action is offered rather than hidden
            case Subprocess.Outcome.Cancelled c -> true;
            case Subprocess.Outcome.Interrupted i -> true;
            case Subprocess.Outcome.FailedToStart f -> true;
        };
    }
}
