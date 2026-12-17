package dev.incusspawn.git;

import dev.incusspawn.util.HostFile;
import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;

import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.Output;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.nio.file.Path;

public final class AutoRemoteService {

    private AutoRemoteService() {}

    public static void addRemotes(IncusClient incus, String instanceName, Output out) {
        addRemotes(instanceName, incus.instanceMetadataOrThrow(instanceName), out);
    }

    /**
     * Add a remote named {@code instanceName} in each host checkout of the instance's repositories.
     * {@code out} gets each remote added as a step and each one that could not be as a warning:
     * the TUI reaches this too, so it never prints to the terminal itself.
     */
    public static void addRemotes(String instanceName, JqValue instance, Output out) {
        addRemotes(instanceName, instance, null, null, out);
    }

    /**
     * As {@link #addRemotes(String, JqValue, Output)}, reusing an already-loaded {@code config}
     * and {@code defs} to avoid re-reading config.yaml and template definitions on {@code isx branch}.
     */
    public static void addRemotes(String instanceName, JqValue instance,
                                  SpawnConfig loadedConfig,
                                  java.util.Map<String, dev.incusspawn.config.ImageDef> loadedDefs,
                                  Output out) {
        var config = loadedConfig != null ? loadedConfig : SpawnConfig.load();
        var cache = new GitRemoteUtils.ConfigCache();
        var metadata = instance.path("config");
        var sources = HostRepoSources.parse(metadata.path(Metadata.HOST_REPOSITORIES).asText(""));
        for (var source : sources.entrySet()) {
            try {
                var host = Path.of(source.getValue());
                HostRepoSources.remember(instanceName, host);
                addRemoteInHostRepo(host, instanceName, source.getKey(), out, cache);
            } catch (Exception e) {
                out.warn(format("could not set up host-source remote: %s", line(e.getMessage())));
            }
        }
        if (config.getHostPaths().isEmpty() && config.getRepoPaths().isEmpty()) return;
        var template = metadata.path(Metadata.PROFILE).asText("");
        if (template.isEmpty()) template = metadata.path(Metadata.PARENT).asText("");
        var repos = loadedDefs != null
                ? GitRemoteUtils.collectReposForTemplate(template, loadedDefs)
                : GitRemoteUtils.collectReposForTemplate(template);
        if (repos.isEmpty()) return;

        var candidateDirs = GitRemoteUtils.findAllCandidateRepoDirs(config);
        var urlIndex = GitRemoteUtils.buildUrlIndex(candidateDirs, cache);

        for (var repo : repos) {
            if (repo.isHostSource()) continue;
            try {
                var normalizedUrl = GitRemoteUtils.normalizeGitUrl(repo.getUrl());
                var matchingDirs = urlIndex.getOrDefault(normalizedUrl, java.util.List.of());
                for (var hostPath : matchingDirs) {
                    addRemoteInHostRepo(hostPath, instanceName, repo.getPath(), out, cache);
                }
            } catch (Exception e) {
                out.warn(format("could not set up git remote for %s: %s", line(repo.getUrl()), line(e.getMessage())));
            }
        }
    }

    private static void addRemoteInHostRepo(Path hostPath, String instanceName,
                                             String containerPath, Output out, GitRemoteUtils.ConfigCache cache) {
        var isxUrl = "isx://" + instanceName + "/" + containerPath;

        var hasRemote = cache.remotes(hostPath).stream()
                .anyMatch(r -> r.name().equals(instanceName));
        if (hasRemote) {
            // A template, project-local included, decides the repository path in the URL (#1624).
            out.warn(format("remote '%s' already exists in %s; to add it manually: git -C %s remote add <name> %s",
                    line(instanceName), line(hostPath), line(hostPath), line(isxUrl)));
            return;
        }

        if (GitRemoteUtils.hostGitExec(hostPath, "remote", "add", instanceName, isxUrl) != null) {
            out.step(format("Added git remote '%s' in %s", line(instanceName), line(hostPath)));
        }
    }

    /** Removes {@code instanceName}'s remotes, each one removed a step on {@code out}, what failed a warning. */
    public static void removeRemotes(String instanceName, Output out) {
        var config = SpawnConfig.load();
        var candidates = new java.util.LinkedHashSet<>(GitRemoteUtils.findAllCandidateRepoDirs(config));
        boolean failed = false;
        try {
            HostRepoSources.remembered(instanceName).values().stream().map(Path::of).forEach(candidates::add);
        } catch (Exception e) {
            failed = true;
            out.warn(format("could not read host-source remote cleanup record: %s", line(e.getMessage())));
        }
        var isxPrefix = "isx://" + instanceName + "/";

        for (var dir : candidates) {
            try {
                removeMatchingRemotes(dir, isxPrefix, out);
            } catch (Exception e) {
                failed = true;
                out.warn(format("remote cleanup failed for %s: %s", line(dir), line(e.getMessage())));
            }
        }
        if (!failed) {
            try { HostFile.delete(HostRepoSources.cleanupFile(instanceName)).insideOwnDirectory().ifPresent(); }
            catch (java.io.IOException e) { out.warn(format("could not remove remote cleanup record: %s", line(e.getMessage()))); }
        }
    }

    private static void removeMatchingRemotes(Path repoDir, String isxUrlPrefix, Output out) {
        for (var remote : GitRemoteUtils.parseGitRemotes(repoDir)) {
            if (remote.url().startsWith(isxUrlPrefix)) {
                if (GitRemoteUtils.hostGitExec(repoDir, "remote", "remove", remote.name()) == null) {
                    throw new IllegalStateException("could not remove remote '" + remote.name() + "'");
                }
                out.step(format("Removed git remote '%s' from %s", line(remote.name()), line(repoDir)));
            }
        }
    }

}
