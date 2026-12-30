package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.tool.VscodeProfile;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.Subprocess;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

@CommandDefinition(name = "setup", description = "Choose the VS Code profile for opening instances", generateHelp = true)
public class SetupCommand extends BaseCommand {
    private static final Duration POWERSHELL_LIMIT = Duration.ofSeconds(15);
    private static final Duration WSLPATH_LIMIT = Duration.ofSeconds(5);
    private static final int PATH_OUTPUT = 64 * 1024;
    private static final Pattern DISTRO = Pattern.compile("[a-zA-Z0-9_-][a-zA-Z0-9_. -]*");

    private static final Pattern ACCOUNT = Pattern.compile("[a-zA-Z0-9_][a-zA-Z0-9_.-]*\\$?");

    @FunctionalInterface
    interface WslInstaller {
        String install(String distro) throws IOException;
    }

    @Override
    protected CommandResult doExecute() throws IOException {
        var prompts = Prompts.terminal();
        if (prompts == null) throw new IOException("Run 'isx setup' in a terminal to choose a VS Code profile.");
        configure(prompts, Environment.strippedEnv("WSL_DISTRO_NAME"));
        return CommandResult.SUCCESS;
    }

    static Optional<String> configure(Prompts prompts, String distro) throws IOException {
        return configure(prompts, distro, SetupCommand::installBridge);
    }

    static Optional<String> configure(Prompts prompts, String distro, WslInstaller installer) throws IOException {
        var choice = prompts.chooseDefault("Which VS Code profile should isx use?",
                List.of("A dedicated isx profile", "My usual VS Code profile"),
                distro.isEmpty() ? null : "Windows SSH may miss instance names in your usual profile.", 1);
        while (choice != null && !List.of("", "1", "2").contains(choice.strip())) {
            choice = prompts.ask("Enter 1 or 2: ");
        }
        if (choice == null) return Optional.empty();
        String directory = "";
        if (!choice.strip().equals("2")) {
            directory = distro.isEmpty() ? VscodeProfile.localDirectory().toString() : installer.install(distro);
        }
        InitCommand.ownConfigDirectory(Environment.configDir());
        VscodeProfile.select(directory);
        BuildOutput.step("Saved your VS Code profile choice.");
        return Optional.of(directory);
    }

    private static String installBridge(String distro) throws IOException {
        if (!DISTRO.matcher(distro).matches() || distro.endsWith(".")) {
            throw new IOException("The WSL distribution name cannot be used in the Windows SSH script.");
        }
        var account = VscodeProfile.wslAccount();
        if (!ACCOUNT.matcher(account).matches()) {
            throw new IOException("The Linux account name cannot be used in the Windows SSH script.");
        }
        var appData = output(POWERSHELL_LIMIT, "powershell.exe", "-NoProfile", "-NonInteractive", "-Command",
                "[Console]::OutputEncoding = [Text.UTF8Encoding]::new($false); [Environment]::GetFolderPath('LocalApplicationData')");
        var base = Path.of(output(WSLPATH_LIMIT, "wslpath", "-u", appData));
        if (!base.isAbsolute() || !Files.isDirectory(base)) throw new IOException("Could not locate Windows LocalAppData.");
        var root = base.resolve(VscodeProfile.accountDirectory(distro, account));
        ensureDirectories(base, root);
        var windowsRoot = output(WSLPATH_LIMIT, "wslpath", "-w", root.toString());
        return installBridge(distro, account, root, windowsRoot);
    }

    /** Make only real directories beneath the editor's Windows profile. */
    private static void ensureDirectories(Path base, Path target) throws IOException {
        var current = base;
        for (var component : base.relativize(target)) {
            current = current.resolve(component);
            try {
                Files.createDirectory(current);
            } catch (FileAlreadyExistsException exists) {
                if (!Files.isDirectory(current, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IOException("Cannot set up the VS Code profile because " + current + " is not a directory.", exists);
                }
            }
        }
    }

    static String installBridge(String distro, String account, Path root, String windowsRoot) throws IOException {
        var user = root.resolve("vscode/User");
        ensureDirectories(root, user);
        var script = root.resolve("wsl-ssh.cmd");
        try (var source = SetupCommand.class.getResourceAsStream("/wsl-ssh.cmd")) {
            if (source == null) throw new IOException("The WSL SSH script is missing from isx.");
            var distributionArg = distro.contains(" ") ? "\"" + distro + "\"" : distro;
            var content = new String(source.readAllBytes(), StandardCharsets.UTF_8)
                    .replace("@DISTRO@", distributionArg).replace("@USER@", account);
            var batch = content.lines().collect(java.util.stream.Collectors.joining("\r\n", "", "\r\n"));
            HostFile.at(script).remadeWhenLost().notFollowingLinks().ownerOnly().replace(batch);
            if (HostFile.readStringIfPresent(script).filter(batch::equals).isEmpty()) {
                throw new IOException("Could not verify " + script + ". Run 'isx setup' again.");
            }
        }
        VscodeSettings.setSshPath(user.resolve("settings.json"), windowsRoot + "\\wsl-ssh.cmd");
        return windowsRoot + "\\vscode";
    }

    static String output(Duration limit, String... args) throws IOException {
        var outcome = Subprocess.command(List.of(args)).timeout(limit).noInput().capture(PATH_OUTPUT, 0).run();
        if (outcome instanceof Subprocess.Outcome.TimedOut) {
            throw new IOException(args[0] + " took longer than " + limit.toSeconds() + " seconds to locate the Windows profile.");
        }
        if (outcome instanceof Subprocess.Outcome.Exited exit && exit.code() == 0
                && !exit.out().cutShort() && exit.out().stdoutBytes() <= PATH_OUTPUT) {
            var value = exit.out().stdout().forParsing().strip();
            if (!value.isEmpty()) return value;
        }
        throw new IOException("Could not locate the Windows profile. Check WSL interoperability and run 'isx setup' again.");
    }
}
