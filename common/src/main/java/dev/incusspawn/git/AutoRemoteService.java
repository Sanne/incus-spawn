package dev.incusspawn.git;

import dev.incusspawn.util.HostFile;
import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;

import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.Semaphore;

public final class AutoRemoteService {

    /**
     * How many {@code git remote add} processes run at once. Each is a short host process that
     * writes one checkout's config, so a handful is enough to hide their start-up cost without
     * flooding a host that has many checkouts.
     */
    static final int PARALLEL_ADDS = 8;

    private AutoRemoteService() {}

    /** What adding the remotes reported, in order, to be said on the caller's {@link Output}. */
    record Message(boolean warning, TerminalText text) {
        static Message step(TerminalText text) { return new Message(false, text); }
        static Message warn(TerminalText text) { return new Message(true, text); }

        void sayOn(Output out) {
            if (warning) out.warn(text);
            else out.step(text);
        }
    }

    /** One remote to add: the host checkout and the path of its clone in the instance. */
    record Target(Path hostPath, String containerPath) {}

    public static void addRemotes(IncusClient incus, InstanceName instanceName, Output out) {
        addRemotes(instanceName, incus.instanceMetadataOrThrow(instanceName.value()), out);
    }

    /**
     * Add a remote named {@code instanceName} in each host checkout of the instance's repositories.
     * {@code out} gets each remote added as a step and each one that could not be as a warning:
     * the TUI reaches this too, so it never prints to the terminal itself.
     */
    public static void addRemotes(InstanceName instanceName, JqValue instance, Output out) {
        addRemotes(instanceName, instance, null, null, out);
    }

    /**
     * As {@link #addRemotes(InstanceName, JqValue, Output)}, reusing an already-loaded {@code config}
     * and {@code defs} to avoid re-reading config.yaml and template definitions on {@code isx branch}.
     */
    public static void addRemotes(InstanceName instanceName, JqValue instance,
                                  SpawnConfig loadedConfig,
                                  java.util.Map<String, dev.incusspawn.config.ImageDef> loadedDefs,
                                  Output out) {
        add(instanceName, instance, loadedConfig, loadedDefs).forEach(m -> m.sayOn(out));
    }

    /**
     * Start adding the remotes of {@link #addRemotes(InstanceName, JqValue, SpawnConfig, java.util.Map, Output)}
     * on a thread of their own, so a branch's start does not wait for the scan of the code
     * directories and the {@code git} processes. It reads only the host's files and {@code instance},
     * never Incus. The caller {@linkplain Pending#finish finishes} it before it returns, its failure
     * paths included, so what it added is reported and a removal of the branch's host integration
     * finds every remote.
     */
    public static Pending addRemotesInBackground(InstanceName instanceName, JqValue instance,
                                                 SpawnConfig loadedConfig,
                                                 java.util.Map<String, dev.incusspawn.config.ImageDef> loadedDefs) {
        var task = new FutureTask<>(() -> {
            try {
                return add(instanceName, instance, loadedConfig, loadedDefs);
            } catch (RuntimeException e) {
                // The remote is a convenience: the branch it is for never fails over it
                return List.of(Message.warn(format("could not set up git remotes for %s: %s", instanceName, line(e.getMessage()))));
            }
        });
        Thread.ofVirtual().name("isx-git-remotes").start(task);
        return new Pending(task);
    }

    /** Remotes being added in the background; {@link #finish} waits for them and reports them. */
    public static final class Pending {
        /** Nothing to wait for: an instance type that gets no remotes. */
        public static final Pending NONE = new Pending(null);

        private final FutureTask<List<Message>> task;
        private boolean finished;

        private Pending(FutureTask<List<Message>> task) {
            this.task = task;
        }

        /**
         * Wait for the remotes, as a live step only when they are not done yet, and report each
         * one added and each one that could not be on {@code out}. Only the first call reports.
         */
        public void finish(Output out) {
            if (task == null || finished) return;
            finished = true;
            List<Message> messages;
            var waited = !task.isDone();
            if (waited) out.stepStart("Adding git remotes");
            try {
                messages = awaitUninterruptibly(task);
            } catch (ExecutionException e) {
                if (waited) out.abandonStep();
                // The task turns every exception into a warning, so only an Error reaches here
                if (e.getCause() instanceof Error error) throw error;
                throw new IllegalStateException(e.getCause());
            }
            if (waited) out.stepDone();
            messages.forEach(m -> m.sayOn(out));
        }

        /**
         * Waits through an interrupt, which it passes on afterwards: a failed branch's cleanup
         * comes next, and must not look for the remotes while some are still being added. The
         * wait is bounded, as every {@code git} it runs has a time limit.
         */
        private static List<Message> awaitUninterruptibly(FutureTask<List<Message>> task) throws ExecutionException {
            var interrupted = false;
            try {
                while (true) {
                    try {
                        return task.get();
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * Adds the remotes, returning what to report rather than reporting it, so any thread may.
     * An {@code isx workshop} instance gets none, and no cleanup record: its template's repositories
     * say nothing about its project (design/git.md "Auto-remote: none for a workshop instance").
     */
    static List<Message> add(InstanceName instanceName, JqValue instance, SpawnConfig loadedConfig,
                             java.util.Map<String, dev.incusspawn.config.ImageDef> loadedDefs) {
        if (Metadata.isWorkshopInstance(instance)) return List.of();
        var messages = new ArrayList<Message>();
        var targets = new ArrayList<Target>();
        var metadata = instance.path("config");
        var sources = HostRepoSources.parse(metadata.path(Metadata.HOST_REPOSITORIES).asText(""));
        for (var source : sources.entrySet()) {
            try {
                var host = Path.of(source.getValue());
                // Recorded before its remote is added, so a cleanup finds whatever got added
                HostRepoSources.remember(instanceName.value(), host);
                targets.add(new Target(host, source.getKey()));
            } catch (Exception e) {
                messages.add(Message.warn(format("could not set up host-source remote: %s", line(e.getMessage()))));
            }
        }
        var cache = new GitRemoteUtils.ConfigCache();
        try {
            var config = loadedConfig != null ? loadedConfig : SpawnConfig.load();
            if (!config.getHostPaths().isEmpty() || !config.getRepoPaths().isEmpty()) {
                collectCodeDirectoryTargets(metadata, config, loadedDefs, cache, targets, messages);
            }
        } catch (RuntimeException e) {
            // The host sources' remotes found above are still added, as they were before
            messages.add(Message.warn(format("could not look for git remotes in the code directories: %s",
                    line(e.getMessage()))));
        }
        messages.addAll(addAll(instanceName, distinctConfigs(targets), cache));
        return messages;
    }

    private static void collectCodeDirectoryTargets(JqValue metadata, SpawnConfig config,
                                                    java.util.Map<String, dev.incusspawn.config.ImageDef> loadedDefs,
                                                    GitRemoteUtils.ConfigCache cache,
                                                    List<Target> targets, List<Message> messages) {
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
                for (var hostPath : urlIndex.getOrDefault(normalizedUrl, List.of())) {
                    targets.add(new Target(hostPath, repo.getPath()));
                }
            } catch (Exception e) {
                messages.add(Message.warn(format("could not set up git remote for %s: %s", line(repo.getUrl()), line(e.getMessage()))));
            }
        }
    }

    /**
     * The first target for each Git config file. Two of the template's repos can match one
     * checkout, and the worktrees of one repository share its config: one remote name can be
     * added to a config file only once, and two {@code git remote add} at once would race for
     * its lock. The first wins, as it did when they were added one after another.
     */
    static List<Target> distinctConfigs(List<Target> targets) {
        var byConfig = new LinkedHashMap<Path, Target>();
        for (var target : targets) byConfig.putIfAbsent(configKey(target.hostPath()), target);
        return List.copyOf(byConfig.values());
    }

    /** The real path of {@code hostPath}'s Git config, or of the checkout when that cannot be read. */
    private static Path configKey(Path hostPath) {
        Path configFile = null;
        try {
            configFile = GitRemoteUtils.resolveGitConfig(hostPath);
        } catch (RuntimeException e) {
            // A .git file naming a path that is not one: its own add says what is wrong
        }
        var path = configFile != null ? configFile : hostPath;
        try {
            // Through any symlink, so two paths to one config are one key
            return path.toRealPath();
        } catch (java.io.IOException | RuntimeException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    /** Adds every target's remote, up to {@link #PARALLEL_ADDS} at once, reporting in their order. */
    private static List<Message> addAll(InstanceName instanceName, List<Target> targets, GitRemoteUtils.ConfigCache cache) {
        if (targets.size() <= 1) {
            return targets.stream().flatMap(t -> addOne(t, instanceName, cache).stream()).toList();
        }
        var messages = new ArrayList<Message>();
        var gate = new Semaphore(PARALLEL_ADDS);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<Future<List<Message>>>();
            for (var target : targets) {
                futures.add(executor.submit(() -> {
                    gate.acquireUninterruptibly();
                    try {
                        return addOne(target, instanceName, cache);
                    } finally {
                        gate.release();
                    }
                }));
            }
            for (var future : futures) {
                try {
                    messages.addAll(future.get());
                } catch (ExecutionException e) {
                    // addOne turns every exception into a warning, so only an Error reaches here
                    if (e.getCause() instanceof Error error) throw error;
                    throw new IllegalStateException(e.getCause());
                } catch (InterruptedException e) {
                    // Nothing interrupts the background thread; were it to, the task's warning says so
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("interrupted", e);
                }
            }
        }
        return messages;
    }

    /** One target's remote; a failure is that checkout's warning, and the others are still added. */
    private static List<Message> addOne(Target target, InstanceName instanceName, GitRemoteUtils.ConfigCache cache) {
        try {
            return addRemoteInHostRepo(target, instanceName, cache);
        } catch (RuntimeException e) {
            return List.of(Message.warn(format("could not set up git remote in %s: %s", line(target.hostPath()), line(e.getMessage()))));
        }
    }

    private static List<Message> addRemoteInHostRepo(Target target, InstanceName instanceName,
                                                     GitRemoteUtils.ConfigCache cache) {
        var hostPath = target.hostPath();
        var isxUrl = "isx://" + instanceName + "/" + target.containerPath();

        var hasRemote = cache.remotes(hostPath).stream()
                .anyMatch(r -> r.name().equals(instanceName.value()));
        if (hasRemote) {
            // A template, project-local included, decides the repository path in the URL (#1624).
            return List.of(Message.warn(format("remote '%s' already exists in %s; to add it manually: git -C %s remote add <name> %s",
                    instanceName, line(hostPath), line(hostPath), line(isxUrl))));
        }

        if (GitRemoteUtils.hostGitExec(hostPath, "remote", "add", instanceName.value(), isxUrl) != null) {
            return List.of(Message.step(format("Added git remote '%s' in %s", instanceName, line(hostPath))));
        }
        return List.of();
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
