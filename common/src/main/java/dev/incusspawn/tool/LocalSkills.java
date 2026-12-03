package dev.incusspawn.tool;

import java.io.IOException;
import java.nio.channels.Channels;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SecureDirectoryStream;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

/** Stages only regular files from a local catalog for transfer into the guest. */
public final class LocalSkills {
    private LocalSkills() {}

    /** The caller has resolved the source and, for project-local definitions, checked its confinement. */
    public static Map<String, Path> stage(Path root, String declaredName, Path staging) throws IOException {
        var result = new LinkedHashMap<String, Path>();
        if (Files.isRegularFile(root.resolve("SKILL.md"), NOFOLLOW_LINKS)) {
            if (PinnedSkills.pathProblem(declaredName) != null || declaredName.isEmpty() || declaredName.contains("/")) {
                throw new IOException("Invalid local skill name: " + declaredName);
            }
            result.put(declaredName, root);
        } else {
            var dirs = new LinkedHashMap<String, String>();
            scan(root, root, dirs, 0);
            for (var dir : dirs.entrySet()) result.put(dir.getKey(), root.resolve(dir.getValue()));
        }
        if (result.isEmpty()) throw new IOException("No SKILL.md files found in " + root);
        for (var skill : result.entrySet()) {
            if (staging.toRealPath().startsWith(skill.getValue())) {
                throw new IOException("The temporary directory is inside skill " + skill.getValue());
            }
            var target = staging.resolve(skill.getKey());
            try (var dir = openDirectory(skill.getValue())) {
                copy(dir, target);
            }
            if (!Files.isRegularFile(target.resolve("SKILL.md"))) throw new IOException("Missing SKILL.md in " + skill.getValue());
            skill.setValue(target);
        }
        return result;
    }

    /** Open each component relative to an already-open parent so a checkout changing under us cannot redirect a read. */
    private static SecureDirectoryStream<Path> openDirectory(Path path) throws IOException {
        if (path.getParent() == null) {
            var root = Files.newDirectoryStream(path);
            if (root instanceof SecureDirectoryStream<Path> secure) return secure;
            root.close();
            throw new IOException("Cannot open local skills securely on " + path);
        }
        try (var parent = openDirectory(path.getParent())) {
            return parent.newDirectoryStream(path.getFileName(), NOFOLLOW_LINKS);
        }
    }

    private static void copy(SecureDirectoryStream<Path> dir, Path target) throws IOException {
        Files.createDirectory(target);
        for (var child : dir) {
            var name = child.getFileName();
            var dest = target.resolve(name);
            var attrs = dir.getFileAttributeView(name, PosixFileAttributeView.class, NOFOLLOW_LINKS).readAttributes();
            if (attrs.isDirectory()) {
                try (var subdir = dir.newDirectoryStream(name, NOFOLLOW_LINKS)) {
                    copy(subdir, dest);
                }
            } else if (attrs.isRegularFile()) {
                try (var channel = dir.newByteChannel(name, Set.of(StandardOpenOption.READ, NOFOLLOW_LINKS))) {
                    Files.copy(Channels.newInputStream(channel), dest);
                }
                Files.setPosixFilePermissions(dest, attrs.permissions());
            } else {
                throw new IOException("Skill contains a link or special file: " + child);
            }
        }
    }

    private static void scan(Path root, Path parent, Map<String, String> dirs, int depth) throws IOException {
        try (var entries = Files.list(parent)) {
            for (var child : entries.sorted().toList()) {
                var marker = child.resolve("SKILL.md");
                boolean descend = depth == 1 || (depth == 0 && child.getFileName().toString().equals("skills"));
                if (Files.isSymbolicLink(child) && Files.isDirectory(child)
                        && (descend || Files.isRegularFile(marker, NOFOLLOW_LINKS))) {
                    throw new IOException("Local skill catalog contains a directory link: " + child);
                }
                if (!Files.isDirectory(child, NOFOLLOW_LINKS)) continue;
                if (Files.isRegularFile(marker, NOFOLLOW_LINKS)) {
                    SkillsCache.discover(dirs, root.relativize(marker).toString());
                    continue;
                }
                if (descend) {
                    scan(root, child, dirs, depth + 1);
                }
            }
        }
    }
}
