package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.FileTrees;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.Subprocess;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;

/**
 * The archive of what a reset or a clean deletes from the config directory, written to the
 * directory the command runs in before anything is deleted (#2666).
 *
 * <p>It holds what will be deleted and isx's empty lock files, not what {@link KeptPaths} keeps, and it is read
 * back before the caller deletes: a disk that filled up passes a check that the directory is
 * writeable. It holds every credential of the config directory, so it is created for its owner
 * alone, never replaces a file, and the plan says whose it is to delete. {@code tar} writes it,
 * since the JDK's zip keeps neither a key's mode nor a symlink.
 */
final class ConfigBackup {

    /** Where the archive goes instead of the working directory, for tests; null outside them. */
    static volatile Path directory;

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss", java.util.Locale.ROOT);

    private final Path configDir;
    private final List<Path> members;
    private final Path file;

    private ConfigBackup(Path configDir, List<Path> members, Path file) {
        this.configDir = configDir;
        this.members = members;
        this.file = file;
    }

    /**
     * The archive a command removing {@code removed} and keeping {@code kept} writes first, or
     * null when it deletes nothing from the config directory.
     *
     * @throws IOException when the working directory cannot take it, before anything is asked
     */
    static ConfigBackup plan(Collection<Path> removed, Collection<Path> kept) throws IOException {
        var config = Environment.configDir();
        // A config directory that is a symlink loses the link alone; what it points to stays
        if (!removed.contains(config) || !Files.isDirectory(config, LinkOption.NOFOLLOW_LINKS)) return null;
        if (members(config, kept).isEmpty()) return null;
        // The lock files stay, but are archived: a directory that is not archived whole is restored with
        // the umask's mode, and a sign-in's session is refused in one others can write to (#3702)
        var locks = LockFiles.in(List.of(config));
        var members = members(config, kept.stream().filter(path -> !locks.contains(path)).toList());

        var into = directory != null ? directory : Path.of("").toAbsolutePath();
        var real = into.toRealPath();
        // Inside what is kept the archive is safe: the templates checkout is where a person often stands
        var inKept = false;
        for (var each : kept) inKept |= Files.exists(each) && real.startsWith(each.toRealPath());
        for (var dir : removed) {
            if (!inKept && Files.exists(dir) && real.startsWith(dir.toRealPath())) {
                throw new IOException("the backup of " + config + " would go to " + into
                        + ", which this command deletes. Run it from another directory, or pass --no-backup.");
            }
        }
        if (!Files.isWritable(into)) {
            throw new IOException("the backup of " + config + " cannot be written to " + into
                    + ". Run this from a directory you can write to, or pass --no-backup.");
        }
        var file = into.resolve("isx-config-backup-" + STAMP.format(LocalDateTime.now()) + ".tar.gz");
        if (Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException(file + " already exists, and a backup never replaces a file."
                    + " Run this again, or pass --no-backup.");
        }
        return new ConfigBackup(config, members, file);
    }

    Path file() {
        return file;
    }

    /** The plan's lines: where the archive goes and what it holds. */
    void announce() {
        BuildOutput.step(format("Will first write %s, a backup of what is deleted from %s.", line(file), line(configDir)));
        BuildOutput.stepNote("It holds your credentials, and it is yours to delete. Pass --no-backup to skip the backup.");
        var checkout = gitCheckoutHolding(file);
        if (checkout != null) {
            BuildOutput.warn(format("The backup goes into the Git checkout %s, and it holds your credentials.", line(checkout)),
                    format("Do not commit %s.", line(file.getFileName())));
        }
    }

    /**
     * Writes the archive and reads it back.
     *
     * @throws IOException when it could not be written whole; the file is removed and the caller deletes nothing
     */
    void write() throws IOException {
        BuildOutput.stepStart(format("Writing the backup %s", line(file)));
        Path archive = null;
        var created = false;
        try {
            // tar fills a scratch file beside it, owner-only from its creation (createTempFile's 0600),
            // which HostFile then syncs and links into place, never over a file: no reader finds half an
            // archive at the backup's name, and a power loss never keeps the deletion but not the backup.
            // Not hidden: a scratch file a kill left holds the credentials too, so the person must see it
            archive = Files.createTempFile(file.getParent(), file.getFileName() + ".", ".partial");
            var parent = configDir.getParent();
            var names = new StringBuilder();
            for (var member : members) names.append(parent.relativize(member)).append('\0');
            // The names on stdin, so nothing but the archive is written
            run(tar(List.of("-czf", "-", "-C", parent.toString(), "--null", "-T", "-"),
                    names.toString().getBytes(StandardCharsets.UTF_8)).toFile(archive, TAR_MESSAGES), true);
            // Linked into place itself, never copied: no second, hidden copy and no second archive's space
            created = HostFile.at(file).durable().notFollowingLinks().ownerOnly().createOnceFrom(archive);
            if (!created) throw new IOException(file + " already exists, and a backup never replaces a file");
            run(tar(List.of("-tzf", file.toString()), null).toFile(DEV_NULL, TAR_MESSAGES), false);
            if (Files.size(file) == 0) throw new IOException("tar wrote an empty archive");
        } catch (IOException e) {
            // Only the file this call created: one that was already there is not ours to remove
            if (created) HostFile.delete(file).madeHere().ifPresent();
            BuildOutput.stepBreak();
            // A HostFile.Failure names the file and the command that fixes it
            var why = e instanceof HostFile.Failure ? e.getMessage() + " So"
                    : "the backup " + file + " could not be written (" + e.getMessage() + "), so";
            throw new IOException(why + " nothing was deleted. Pass --no-backup to go on without one.", e);
        } finally {
            if (archive != null) HostFile.delete(archive).madeHere().ifPresent();
        }
        BuildOutput.stepDone();
    }

    private static final Path DEV_NULL = Path.of("/dev/null");
    /** The most of tar's messages kept for the error. */
    private static final int TAR_MESSAGES = 64 * 1024;

    /** tar with {@code args}, reading {@code input}, or nothing when it is null, at the output stage. */
    private static Subprocess.OutputStage tar(List<String> args, byte[] input) {
        var command = new ArrayList<String>(List.of("tar"));
        command.addAll(args);
        var limited = Subprocess.command(command)
                .unbounded("reads only the local config directory, so it ends by itself; a limit would refuse a large one");
        return input == null ? limited.noInput() : limited.input(input);
    }

    /** GNU tar's report of a file written while it was read, such as a certificate the proxy added. */
    private static final String CHANGED = "file changed as we read it";

    /**
     * Runs {@code command}; any exit but 0 throws. With {@code changesAllowed}, GNU tar's exit 1
     * passes when every line it printed is {@link #CHANGED}: the archive is whole, and the read
     * back that follows proves it.
     */
    static void run(Subprocess.Ready command, boolean changesAllowed) throws IOException {
        var exited = switch (command.run()) {
            case Subprocess.Outcome.Exited e -> e;
            case Subprocess.Outcome.FailedToStart f -> throw f.cause();
            case Subprocess.Outcome.Interrupted i -> throw new IOException("interrupted");
            case Subprocess.Outcome.TimedOut t -> throw new IOException("tar timed out"); // unbounded: never
            case Subprocess.Outcome.Cancelled c -> throw new IOException("cancelled"); // no cancel source: never
        };
        var errors = exited.out().stderr().toString();
        int exit = exited.code();
        if (exit == 0) return;
        // Past the limit these are whole lines too: Printed leaves out one whose start was dropped
        var onlyChanges = exit == 1 && !errors.isEmpty() && errors.lines().allMatch(line -> line.contains(CHANGED));
        if (changesAllowed && onlyChanges) return;
        throw new IOException(errors.isEmpty() ? "tar exited with " + exit : errors);
    }

    /**
     * The outermost entries of {@code dir} that are deleted whole, so that an archive of them
     * leaves out {@code kept} and holds everything else.
     */
    private static List<Path> members(Path dir, Collection<Path> kept) throws IOException {
        var result = new ArrayList<Path>();
        try (var children = Files.list(dir)) {
            for (var child : children.sorted().toList()) {
                if (kept.contains(child)) continue;
                if (Files.isDirectory(child, LinkOption.NOFOLLOW_LINKS) && FileTrees.leadsToAny(child, kept)) {
                    result.addAll(members(child, kept));
                } else {
                    result.add(child);
                }
            }
        }
        return result;
    }

    private static Path gitCheckoutHolding(Path file) {
        for (var dir = file.getParent(); dir != null; dir = dir.getParent()) {
            if (Files.exists(dir.resolve(".git"), LinkOption.NOFOLLOW_LINKS)) return dir;
        }
        return null;
    }
}
