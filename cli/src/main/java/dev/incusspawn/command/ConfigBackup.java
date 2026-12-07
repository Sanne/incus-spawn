package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.FileTrees;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Subprocess;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * The archive of what a reset or a clean deletes from the config directory, written to the
 * directory the command runs in before anything is deleted (#2666).
 *
 * <p>It holds exactly what will be deleted, so not what {@link KeptPaths} keeps, and it is read
 * back before the caller deletes: a disk that filled up passes a check that the directory is
 * writeable. It holds every credential of the config directory, so it is created for its owner
 * alone, never replaces a file, and the plan says whose it is to delete. {@code tar} writes it,
 * since the JDK's zip keeps neither a key's mode nor a symlink.
 */
final class ConfigBackup {

    /** Where the archive goes instead of the working directory, for tests; null outside them. */
    static volatile Path directory;

    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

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
        var members = members(config, kept);
        if (members.isEmpty()) return null;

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
        BuildOutput.step("Will first write " + file + ", a backup of what is deleted from " + configDir + ".");
        BuildOutput.stepNote("It holds your credentials, and it is yours to delete. Pass --no-backup to skip the backup.");
        var checkout = gitCheckoutHolding(file);
        if (checkout != null) {
            BuildOutput.warn("The backup goes into the Git checkout " + checkout + ", and it holds your credentials.",
                    "Do not commit " + file.getFileName() + ".");
        }
    }

    /**
     * Writes the archive and reads it back.
     *
     * @throws IOException when it could not be written whole; the file is removed and the caller deletes nothing
     */
    void write() throws IOException {
        BuildOutput.stepStart("Writing the backup " + file);
        Path list = null;
        var created = false;
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            created = true;
            list = Files.createTempFile("isx-backup-members", ".list");
            var parent = configDir.getParent();
            var names = new StringBuilder();
            for (var member : members) names.append(parent.relativize(member)).append('\0');
            Files.writeString(list, names, StandardCharsets.UTF_8);
            // To stdout, so the file created above for its owner alone is the one written
            run(tar(List.of("-czf", "-", "-C", parent.toString(), "--null", "-T", list.toString())).toFile(file, TAR_MESSAGES), true);
            run(tar(List.of("-tzf", file.toString())).toFile(DEV_NULL, TAR_MESSAGES), false);
            if (Files.size(file) == 0) throw new IOException("tar wrote an empty archive");
        } catch (IOException e) {
            // Only the file this call created: one that was already there is not ours to remove
            if (created) Files.deleteIfExists(file);
            BuildOutput.stepBreak();
            throw new IOException("the backup " + file + " could not be written (" + e.getMessage()
                    + "), so nothing was deleted. Pass --no-backup to go on without one.", e);
        } finally {
            if (list != null) Files.deleteIfExists(list);
        }
        BuildOutput.stepDone();
    }

    private static final Path DEV_NULL = Path.of("/dev/null");
    /** The most of tar's messages kept for the error. */
    private static final int TAR_MESSAGES = 64 * 1024;

    /** tar with {@code args}, reading nothing, at the output stage. */
    private static Subprocess.OutputStage tar(List<String> args) {
        var command = new ArrayList<String>(List.of("tar"));
        command.addAll(args);
        return Subprocess.command(command)
                .unbounded("reads only the local config directory, so it ends by itself; a limit would refuse a large one")
                .noInput();
    }

    /** GNU tar's report of a file written while it was read, such as a certificate the proxy added. */
    private static final String CHANGED = "file changed as we read it";

    /**
     * Runs {@code command}; any exit but 0 throws. With {@code changesAllowed}, GNU tar's exit 1
     * passes when every line it printed is {@link #CHANGED}: the archive is whole, and the read
     * back that follows proves it.
     */
    private static void run(Subprocess.Ready command, boolean changesAllowed) throws IOException {
        var exited = switch (command.run()) {
            case Subprocess.Outcome.Exited e -> e;
            case Subprocess.Outcome.FailedToStart f -> throw f.cause();
            case Subprocess.Outcome.Interrupted i -> throw new IOException("interrupted");
            case Subprocess.Outcome.TimedOut t -> throw new IOException("tar timed out"); // unbounded: never
            case Subprocess.Outcome.Cancelled c -> throw new IOException("cancelled"); // no cancel source: never
        };
        var errors = exited.out().stderr().strip();
        int exit = exited.code();
        if (exit == 0) return;
        // Past the limit the first line kept may be the end of a cut one, which says nothing
        var whole = errors.lines().skip(exited.out().truncated() ? 1 : 0).toList();
        var onlyChanges = exit == 1 && !whole.isEmpty() && whole.stream().allMatch(line -> line.contains(CHANGED));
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
