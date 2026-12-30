package dev.incusspawn.tool;

import dev.incusspawn.Environment;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.HostPath;
import dev.incusspawn.util.Subprocess;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/** The VS Code user-data directory in the editor's own path syntax. */
public final class VscodeProfile {
    // code.cmd pins the active build on installations that keep successive versions side by side.
    private static final Pattern WINDOWS_CLI_SCRIPT = Pattern.compile(
            Pattern.quote("\"%~dp0..\\") + "(?:([0-9a-fA-F]+)" + Pattern.quote("\\") + ")?"
                    + Pattern.quote("resources\\app\\out\\cli.js\""));

    private VscodeProfile() {}

    public static Path localDirectory() {
        return Environment.home().resolve(dev.incusspawn.Platform.isMacOS()
                ? "Library/Application Support/isx-vscode" : ".local/share/isx-vscode");
    }

    public static Optional<String> selection() throws IOException {
        return HostFile.readStringIfPresent(Environment.configDir().resolve("vscode-profile"));
    }

    /** A terminal that can ask for and save a profile. Empty means it closed before a choice. */
    @FunctionalInterface
    public interface Chooser {
        Optional<String> choose(String distribution) throws IOException;
    }

    /** A missing choice defaults to the usual editor outside WSL. In WSL it needs an answer. */
    static Optional<String> forDistribution(String distribution) throws IOException {
        var saved = selection();
        if (distribution.isEmpty()) return Optional.of(saved.orElse(""));
        if (saved.isPresent() && currentForWsl(saved.get(), distribution)) return saved;
        return Optional.empty();
    }

    public static boolean needsChoice(String distribution) throws IOException {
        return !distribution.isEmpty() && forDistribution(distribution).isEmpty();
    }

    public static void select(String directory) throws IOException {
        HostFile.at(Environment.configDir().resolve("vscode-profile")).durable().notFollowingLinks()
                .ownerOnly().replace(directory);
    }

    public static String wslAccount() throws IOException {
        var result = Subprocess.probe(List.of("id", "-un")).run();
        if (result instanceof Subprocess.Outcome.Exited exit && exit.code() == 0) {
            var name = exit.out().stdout().forParsing().strip();
            if (!name.isEmpty()) return name;
        }
        throw new IOException("Could not identify the Linux account for VS Code.");
    }

    /** Relative to LocalAppData. Hex keeps Linux accounts distinct on case-insensitive Windows volumes. */
    public static Path accountDirectory(String distribution, String account) {
        var id = HexFormat.of().formatHex(account.getBytes(StandardCharsets.UTF_8));
        return Path.of("incus-spawn", distribution, "accounts", "user-" + id);
    }

    public static boolean currentForWsl(String directory, String distribution) throws IOException {
        return directory.isEmpty() || distribution.isEmpty() || belongsTo(directory, distribution, wslAccount());
    }

    static boolean belongsTo(String directory, String distribution, String account) {
        var suffix = "\\" + accountDirectory(distribution, account).resolve("vscode").toString().replace('/', '\\');
        return directory.regionMatches(true, directory.length() - suffix.length(), suffix, 0, suffix.length());
    }

    /** Launch the same CLI as Windows bin/code.cmd without passing instance arguments through cmd.exe. */
    static List<String> windowsCli() throws IOException {
        var bin = HostPath.find("code.cmd");
        if (bin == null) throw new IOException("Add the Windows VS Code bin directory to the WSL PATH.");
        var launcher = Path.of(bin).toRealPath();
        var install = launcher.getParent().getParent();
        var exe = install.resolve("Code.exe");
        var cli = windowsScript(launcher);
        if (!Files.isExecutable(exe) || !Files.isRegularFile(cli)) {
            throw new IOException("Could not find the Windows VS Code CLI beside " + bin + ".");
        }
        var result = Subprocess.probe(List.of("wslpath", "-w", cli.toString())).run();
        if (result instanceof Subprocess.Outcome.Exited exit && exit.code() == 0) {
            var windowsPath = exit.out().stdout().forParsing().strip();
            if (!windowsPath.isEmpty()) return windowsCli(exe, windowsPath, Environment.strippedEnv("WSLENV"));
        }
        throw new IOException("Could not translate the Windows VS Code CLI path with wslpath.");
    }

    static Path windowsScript(Path launcher) throws IOException {
        var match = WINDOWS_CLI_SCRIPT.matcher(Files.readString(launcher));
        if (!match.find()) throw new IOException("Could not find the Windows VS Code CLI script named by " + launcher + ".");
        var install = launcher.getParent().getParent();
        var version = match.group(1);
        return (version == null ? install : install.resolve(version)).resolve("resources/app/out/cli.js");
    }

    static List<String> windowsCli(Path executable, String script, String wslenv) {
        var export = "WSLENV=ELECTRON_RUN_AS_NODE/w" + (wslenv.isEmpty() ? "" : ":" + wslenv);
        return List.of("/usr/bin/env", "ELECTRON_RUN_AS_NODE=1", export, executable.toString(), script);
    }

    static List<String> command(List<String> cli, String directory, String... args) {
        var command = new ArrayList<>(cli);
        if (!directory.isEmpty()) Collections.addAll(command, "--user-data-dir", directory);
        Collections.addAll(command, args);
        return command;
    }
}
