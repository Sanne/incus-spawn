package dev.incusspawn.config;

import dev.incusspawn.Environment;
import io.hyperfoil.tools.jjq.mapper.JqMapped;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Per-project configuration stored in incus-spawn.yaml in the project repo.
 */
@JqMapped
public class ProjectConfig {

    private static final String CONFIG_FILENAME = "incus-spawn.yaml";
    private String name;
    private String parent = "tpl-java";
    private List<String> repos = List.of();
    private String preBuild;

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }
    public String getParent() { return parent; }
    public void setParent(String parent) { this.parent = parent; }
    public List<String> getRepos() { return repos; }
    public void setRepos(List<String> repos) { this.repos = ImageDef.items(repos); }
    public String getPreBuild() { return preBuild; }
    public void setPreBuild(String preBuild) { this.preBuild = preBuild; }

    /**
     * Try to find incus-spawn.yaml in the given directory or its parents. The file is whatever a
     * cloned repository ships, so it is read only while it stays inside that repository.
     */
    public static ProjectConfig findInDirectory(Path dir) {
        var current = dir.toAbsolutePath();
        while (current != null) {
            var configFile = current.resolve(CONFIG_FILENAME);
            if (Files.exists(configFile)) {
                return load(configFile, () -> DefinitionFiles.readBytes(configFile, repositoryOf(configFile.getParent())));
            }
            current = current.getParent();
        }
        return null;
    }

    /**
     * The Git repository {@code dir} is in, or {@code dir} itself when it is in none. One at the
     * person's home directory or above it, as dotfiles kept in Git are, is not the project's: it
     * would let a project unpacked below it link to any file of theirs.
     */
    private static Path repositoryOf(Path dir) throws IOException {
        // Not every account has its home directory, and a project's config is read without one
        var home = DefinitionFiles.realOrSelf(Environment.home());
        for (var current = dir.toRealPath(); current != null && !home.startsWith(current); current = current.getParent()) {
            // A file in a linked worktree or a submodule
            if (Files.exists(current.resolve(".git"))) return current;
        }
        return dir;
    }

    /** The config at {@code file}, a path a person named: it may link anywhere. */
    public static ProjectConfig load(Path file) {
        return load(file, () -> DefinitionFiles.readNamed(file));
    }

    private interface Read {
        byte[] bytes() throws IOException;
    }

    private static ProjectConfig load(Path file, Read read) {
        try {
            return Jjq.projectConfig(read.bytes());
        } catch (IOException e) {
            throw new RuntimeException(YamlErrors.friendly(file.getFileName().toString(), e), e);
        }
    }
}
