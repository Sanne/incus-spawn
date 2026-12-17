package dev.incusspawn.util;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * A root-owned host file isx writes through sudo, such as a sysctl drop-in or UFW's
 * {@code before.rules} (#3114 group E, design/host-files.md "Root-owned host files are renamed
 * into place by root").
 *
 * <p>{@link HostFile} cannot write these, since this process is not root. So the content is staged
 * in a private directory of the user's, and one sudo runs {@link #SCRIPT}: it installs the staged
 * copy beside the target under a name the target's reader ignores, syncs it, renames it over the
 * target and syncs the directory. A power loss leaves the old file or the new one, never an empty
 * or half-written one, and a failure of any step, the last sync included, is a failed write.
 *
 * <p>This class only builds the command; each caller runs it through its own runner, which asks
 * {@link Privilege} first ({@code PrivilegeGateTest}).
 */
public final class RootFile implements AutoCloseable {

    /** The script's {@code $0}, which a shell names in its own errors and a test double matches. */
    public static final String NAME = "isx-write-root-file";

    /** The suffix of the copy beside the target: no reader of a {@code *.conf}, sudoers or rules file takes it. */
    static final String NEW = ".isx-new";

    /**
     * Installs {@code $1} as {@code .<name>.<random>.isx-new} beside the target {@code $2}, a name
     * {@code mktemp} makes so that two writes of one target never share a copy, root-owned with
     * mode {@code $3}, or with the target's own owner and mode when {@code $4} is {@code keep} and
     * the target is there; checks it with {@code visudo -cf} when {@code $5} is {@code visudo}; syncs it, renames it over the target, and syncs the directory. The copy
     * is removed when a step fails or the script is stopped by a signal, such as a time limit's. {@code -T} keeps a directory at either name from taking the file.
     */
    static final String SCRIPT = String.join("\n",
            "set -eu",
            "dir=$(dirname -- \"$2\")",
            "new=",
            "trap '[ -z \"$new\" ] || rm -f -- \"$new\"' EXIT",
            // dash, Debian's and Ubuntu's sh, skips the EXIT trap on a fatal signal it does not trap
            "trap 'exit 1' HUP INT TERM",
            // Only a name: install creates the file, after new holds it, so a signal at any point removes it.
            // Safe in every directory this writes, which only root may write to
            "new=$(mktemp -u -- \"$dir/.$(basename -- \"$2\").XXXXXXXX" + NEW + "\")",
            "install -T -m \"$3\" -o root -g root -- \"$1\" \"$new\"",
            "if [ \"$4\" = keep ] && [ -e \"$2\" ]; then chown --reference=\"$2\" -- \"$new\"; chmod --reference=\"$2\" -- \"$new\"; fi",
            "if [ \"$5\" = visudo ]; then visudo -cf \"$new\"; fi",
            "sync -- \"$new\"",
            "mv -fT -- \"$new\" \"$2\"",
            "sync -- \"$dir\"");

    /** The shell function {@link #SHELL_FUNCTION} defines, for a script that already runs as root. */
    public static final String FUNCTION = "isx_write_root_file";

    /**
     * A shell function for a script run as root, such as the one {@code isx init --no-sudo} hands the
     * person: {@code isx_write_root_file <target> <mode> <set|keep> <visudo|->} writes its input to
     * {@code target} as {@link #SCRIPT} does under sudo. Its {@code install} reads the input from
     * {@code /dev/stdin}, so nothing is staged that a stopped script could leave behind. The
     * arguments after the target are the script's: {@link #replace}, {@link #replaceKeepingMode} and
     * {@link #replaceSudoers} pass {@code <mode> set -}, {@code 0600 keep -} and {@code 0440 set visudo}.
     */
    public static final String SHELL_FUNCTION = FUNCTION + "() {\n  sh -c '" + SCRIPT.replace("'", "'\"'\"'")
            + "' " + NAME + " /dev/stdin \"$@\"\n}";

    private final Path dir;
    private final Path staged;

    private RootFile(Path dir, Path staged) {
        this.dir = dir;
        this.staged = staged;
    }

    /**
     * Stages {@code content} in a new directory only this user can enter, for one or more of the
     * commands below; {@link #close} removes it.
     */
    public static RootFile stage(String content) throws IOException {
        var dir = Files.createTempDirectory("isx-root-file-");
        var staged = dir.resolve("content");
        try {
            HostFile.at(staged).remadeWhenLost().notFollowingLinks().ownerOnly().replace(content);
        } catch (IOException e) {
            removeQuietly(staged, dir);
            throw e;
        }
        return new RootFile(dir, staged);
    }

    /**
     * The sudo command that puts the staged content at {@code target}, owned by root with
     * {@code mode} (such as {@code 0644}), whatever mode the target had: for a file of isx's own,
     * such as a drop-in in {@code /etc/sysctl.d}.
     */
    public String[] replace(String target, String mode) {
        return command(target, mode, "set");
    }

    /**
     * The sudo command that puts the staged content at {@code target} with the owner and mode the
     * target has, or root's {@code 0600} when it is not there: for a file of the system's that isx
     * edits, such as UFW's {@code before.rules}.
     */
    public String[] replaceKeepingMode(String target) {
        return command(target, "0600", "keep");
    }

    /**
     * The sudo command that puts the staged content at {@code target} as a sudoers rule, root's
     * 0440, once {@code visudo -cf} has checked the root-owned copy beside it: the file checked is
     * the file the rename puts in place, never one this user could change in between.
     */
    public String[] replaceSudoers(String target) {
        return command(target, "0440", "set", "visudo");
    }

    private String[] command(String target, String mode, String keep) {
        return command(target, mode, keep, "-");
    }

    private String[] command(String target, String mode, String keep, String check) {
        return List.of("sudo", "sh", "-c", SCRIPT, NAME, staged.toString(), target, mode, keep, check).toArray(String[]::new);
    }


    /**
     * {@code command} as a person reads it in a failure: a command of this class as its name and
     * target, never its script's lines; any other joined by spaces.
     */
    public static String shown(String... command) {
        var words = List.of(command);
        return words.contains(NAME) ? "sudo " + NAME + " " + targetOf(words) : String.join(" ", command);
    }

    /** The staged content's path, where a test double reads what the command would write. */
    public static Path stagedIn(List<String> command) {
        return Path.of(command.get(command.indexOf(NAME) + 1));
    }

    /** The target a command of this class writes, for a test double. */
    public static String targetOf(List<String> command) {
        return command.get(command.indexOf(NAME) + 2);
    }

    @Override
    public void close() {
        removeQuietly(staged, dir);
    }

    private static void removeQuietly(Path staged, Path dir) {
        try {
            HostFile.removeLeftovers(staged);
            HostFile.delete(staged).madeHere().ifPresent();
            HostFile.delete(dir).madeHere().ifPresent();
        } catch (IOException ignored) {
            // A private directory in the temporary directory, holding only what root was given anyway
        }
    }
}
