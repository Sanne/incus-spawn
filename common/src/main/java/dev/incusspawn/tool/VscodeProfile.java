package dev.incusspawn.tool;

import dev.incusspawn.Environment;
import dev.incusspawn.util.HostFile;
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

/** The VS Code user-data directory in the editor's own path syntax. */
public final class VscodeProfile {
    private VscodeProfile() {}

    public static Path legacyDirectory() {
        return Environment.configDir().resolve("vscode");
    }

    /** Existing editor windows and backups still refer to the first location. */
    public static Path localDirectory() {
        var old = legacyDirectory();
        if (Files.isDirectory(old)) return old;
        return Environment.home().resolve(dev.incusspawn.Platform.isMacOS()
                ? "Library/Application Support/isx-vscode" : ".local/share/isx-vscode");
    }

    public static Optional<String> selection() throws IOException {
        return HostFile.readStringIfPresent(Environment.configDir().resolve("vscode-profile"));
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

    static List<String> command(String cli, String directory, String... args) {
        var command = new ArrayList<String>();
        command.add(cli);
        if (!directory.isEmpty()) Collections.addAll(command, "--user-data-dir", directory);
        Collections.addAll(command, args);
        return command;
    }
}
