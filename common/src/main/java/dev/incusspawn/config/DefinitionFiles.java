package dev.incusspawn.config;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;

/**
 * Every read of a YAML definition file ({@code images/}, {@code tools/}, {@code incus-spawn.yaml}).
 * A cloned repository can put a FIFO, a device, a huge file or a symlink leaving the repository
 * where isx reads a definition, so each read here is bounded, and none of those can hang isx,
 * exhaust its memory or show a host file. {@link #readBytes} is for a file isx found itself,
 * {@link #readNamed} for a path a person named, which may be a pipe.
 */
public final class DefinitionFiles {

    /** Maximum size of a single YAML definition file. */
    public static final int MAX_BYTES = 1024 * 1024;

    /** Why a definition that is not UTF-8 is refused: the loader reads it as UTF-8, or not at all. */
    private static final String NOT_UTF8 = "not valid UTF-8 text";

    private DefinitionFiles() {}

    /**
     * The project root owning {@code projectDefDir}: for {@code <root>/.incus-spawn/<kind>},
     * {@code <root>}; otherwise {@code projectDefDir} itself (for tests pointing directly at a
     * temporary directory).
     */
    public static Path projectRootOf(Path projectDefDir) {
        var root = rootAbove(projectDefDir);
        return root != null ? root : projectDefDir.toAbsolutePath().normalize();
    }

    /** The project whose {@code .incus-spawn/<kind>/} holds {@code file}, or null when none does. */
    private static Path owningProject(Path file) {
        var dir = file.toAbsolutePath().normalize().getParent();
        return dir == null ? null : rootAbove(dir);
    }

    /**
     * Whether {@code project}'s {@code .incus-spawn/} is a search path. Never the working
     * directory's own: the loaders read that one as the project's too, and confine it. Compared on
     * real paths: the working directory has its links resolved, and a search path keeps its own.
     */
    private static boolean isTrustedSearchPath(Path project) {
        if (realOrSelf(project).equals(realOrSelf(Path.of("")))) return false;
        var definitions = realOrSelf(project.resolve(".incus-spawn"));
        return SpawnConfig.load().getSearchPaths().stream()
                .anyMatch(path -> realOrSelf(Path.of(HostResourceSetup.expandHostTilde(path))).equals(definitions));
    }

    /** {@code path} with its links resolved, or as it is, absolute, when it does not exist. */
    static Path realOrSelf(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    /** {@code <root>} for {@code <root>/.incus-spawn/<kind>}, else null. */
    private static Path rootAbove(Path defDir) {
        var parent = defDir.toAbsolutePath().normalize().getParent();
        return parent != null && parent.endsWith(".incus-spawn") ? parent.getParent() : null;
    }

    /**
     * Read {@code file} as raw bytes after proving it is a regular file within {@link #MAX_BYTES}.
     * When {@code confineToRoot} is non-null, its real path must also stay inside
     * {@code confineToRoot}'s real path so symlinks in a project-local directory cannot read files
     * outside the repository.
     */
    public static byte[] readBytes(Path file, Path confineToRoot) throws IOException {
        return readBytes(file, confineToRoot, MAX_BYTES);
    }

    static byte[] readBytes(Path file, Path confineToRoot, int maxBytes) throws IOException {
        var linkAttrs = Files.readAttributes(file, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (!linkAttrs.isSymbolicLink() && !linkAttrs.isRegularFile()) {
            throw new IOException("not a regular file");
        }
        Path target;
        BasicFileAttributes targetAttrs;
        if (confineToRoot != null) {
            var realRoot = confineToRoot.toRealPath();
            target = file.toRealPath();
            if (!target.startsWith(realRoot)) {
                throw new IOException("symlink points outside project directory");
            }
            targetAttrs = Files.readAttributes(target, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        } else {
            target = file;
            targetAttrs = linkAttrs.isSymbolicLink()
                    ? Files.readAttributes(file, BasicFileAttributes.class)
                    : linkAttrs;
        }
        if (!targetAttrs.isRegularFile()) {
            throw new IOException("not a regular file");
        }
        try (var in = Files.newInputStream(target)) {
            return readBounded(in, maxBytes);
        }
    }

    /**
     * Read {@code file}, which a loader found, again and as it was loaded: confined to the project
     * when it is in {@code projectDefDir}, the working directory's own {@code .incus-spawn/<kind>/}.
     * That holds when the directory is a search path too, since the project's layer refuses the file.
     */
    public static byte[] readLoaded(Path file, Path projectDefDir) throws IOException {
        return readBytes(file, isIn(file, projectDefDir) ? projectRootOf(projectDefDir) : null);
    }

    /** Whether {@code file} is directly in {@code dir}, by its path or with the links of the directories resolved. */
    static boolean isIn(Path file, Path dir) {
        var parent = file.toAbsolutePath().normalize().getParent();
        if (dir.toAbsolutePath().normalize().equals(parent)) return true;
        var named = file.toAbsolutePath().getParent();
        return named != null && realOrSelf(named).equals(realOrSelf(dir));
    }

    /**
     * Read a path a person named on the command line. A pipe is read, as process substitution's
     * {@code /dev/fd/63} is one, unless it has a definition's file name, {@code *.yaml} or
     * {@code *.yml}: only a planted one has, and opening it would hang. A file in a project's
     * {@code .incus-spawn/} is confined to that project, whatever directory isx runs from, unless
     * that {@code .incus-spawn/} is a search path of the person's, which the loaders trust.
     */
    public static byte[] readNamed(Path file) throws IOException {
        var name = file.getFileName() == null ? "" : file.getFileName().toString();
        var project = owningProject(file);
        if (project != null && isTrustedSearchPath(project)) project = null;
        if (project != null || name.endsWith(".yaml") || name.endsWith(".yml")) return readBytes(file, project);
        try (var in = Files.newInputStream(file)) {
            return readBounded(in);
        }
    }

    /** The whole of {@code in}, refused past {@link #MAX_BYTES}. */
    public static byte[] readBounded(InputStream in) throws IOException {
        return readBounded(in, MAX_BYTES);
    }

    private static byte[] readBounded(InputStream in, int maxBytes) throws IOException {
        var bytes = in.readNBytes(maxBytes + 1);
        if (bytes.length > maxBytes) {
            throw new IOException("larger than " + (maxBytes >> 10) + " KiB, which no file isx reads is");
        }
        return bytes;
    }

    /** {@link #readBytes(Path, Path)}, {@linkplain #decode decoded}. */
    public static String readString(Path file, Path confineToRoot) throws IOException {
        return decode(readBytes(file, confineToRoot));
    }

    /**
     * {@code bytes} as UTF-8, refused when they are not: a lenient decode would check, and store,
     * U+FFFD in place of what was given.
     */
    public static String decode(byte[] bytes) throws IOException {
        try {
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new IOException(NOT_UTF8, e);
        }
    }
}
