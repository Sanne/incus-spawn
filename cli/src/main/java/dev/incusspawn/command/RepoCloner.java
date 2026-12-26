package dev.incusspawn.command;

import dev.incusspawn.incus.HostShare;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.Platform;
import dev.incusspawn.config.HostResourceSetup;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.SecretRedactor;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.git.GitRemoteUtils;
import dev.incusspawn.git.GitCommandException;
import dev.incusspawn.git.GitPreparation;
import dev.incusspawn.git.HostRepoSources;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.CpuInfo;
import dev.incusspawn.util.DerivedName;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.TerminalProgress;
import dev.incusspawn.command.BuildProgress.StepProgress;
import dev.incusspawn.command.BuildProgress.StepState;
import dev.incusspawn.config.ScrubbedText;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReferenceArray;

import static dev.incusspawn.command.BuildProgress.combinedOutput;
import static dev.incusspawn.command.BuildProgress.formatStepLine;
import static dev.incusspawn.command.BuildProgress.lastNonEmptyLine;
import static dev.incusspawn.command.GuestProvisioning.expandHome;
import static dev.incusspawn.incus.Container.shellQuote;
import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;

/**
 * Prepares and clones a template's repositories, then primes them after raw host references are detached.
 */
class RepoCloner {

    private final IncusClient incus;
    private GitPreparation preparation;
    private final java.util.Map<Integer, GitPreparation.Prepared> prepared = new java.util.concurrent.ConcurrentHashMap<>();
    /** By repo: how long each phase of its preparation and clone took, shown only by {@code isx build --verbose}. */
    private final java.util.Map<Integer, String> preparationTimings = new java.util.concurrent.ConcurrentHashMap<>();
    /** Repos whose Git staging area could not be removed yet, for a note after the group. */
    final java.util.Set<Integer> cleanupDeferred = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private boolean showTimings;
    /** By repo: why its Git preparation failed, isx's words then Git's quoted, for a warning after the group. */
    final java.util.Map<Integer, GitCommandException> preparationFailures = new java.util.concurrent.ConcurrentHashMap<>();
    /** By repo: why its clean snapshot, or one its publication evicted, was not kept, so a later build clones it in full again. */
    final java.util.Map<Integer, String> preparationNotRetained = new java.util.concurrent.ConcurrentHashMap<>();
    /** By repo: the host's read of the remote's refs, started beside the guest's access check (#1934). */
    private final java.util.Map<Integer, RemoteRead> remoteReads = new java.util.concurrent.ConcurrentHashMap<>();
    /** Every read started, consumed or cut, so {@link #cloneRepos} returns only once none still touches the cache. */
    private final java.util.Queue<RemoteRead> startedReads = new java.util.concurrent.ConcurrentLinkedQueue<>();
    /** Bounds the host's concurrent {@code ls-remote}s, which outlive the limiter permit they started under. */
    private final java.util.concurrent.Semaphore remoteReadSlots =
            new java.util.concurrent.Semaphore(Math.max(1, CpuInfo.highPerfCores()));

    RepoCloner(IncusClient incus) {
        this.incus = incus;
    }

    RepoCloner(IncusClient incus, GitPreparation preparation) {
        this(incus);
        this.preparation = preparation;
    }

    /** Whether to show each repo's phase timings after the group: a diagnostic, for {@code --verbose}. */
    RepoCloner showTimings(boolean show) {
        this.showTimings = show;
        return this;
    }

    // 4 WebSocket fds (stdin, stdout, stderr, control) + 1 /wait long-poll per non-PTY exec
    private static final int CONNECTIONS_PER_EXEC = 5;
    // Half the 48-connection valve, leaving room for concurrent TUI/status activity
    private static final int MACOS_TUNNEL_BUDGET = 24;

    /** A preparation request, prepared repository, or shallow checkout, attached by the repo's worker. */
    record RepoReference(String deviceName, String containerPath, String source, String skipReason,
                         GitPreparation.Request request, GitPreparation.Prepared prepared) {
        RepoReference(String deviceName, String containerPath, String source, String skipReason) {
            this(deviceName, containerPath, source, skipReason, null, null);
        }
        static RepoReference skipped(String reason) { return new RepoReference(null, null, null, reason); }
        boolean hasDevice() { return deviceName != null; }
    }

    /** How long a clone waits for its reference to be mounted in the guest (#1233). */
    static final int MOUNT_WAIT_SECONDS = 30;

    /** The hotplug slots Incus gives a running VM; each attached reference takes one until detached. */
    static final int VM_HOTPLUG_SLOTS = 8;

    /**
     * The references a VM can hold attached at once. {@link #VM_HOTPLUG_SLOTS} is only where the
     * budget starts: whatever else is hot-plugged takes slots too, so an attach Incus refuses for
     * want of a slot retires one permit for good and waits for another, and only when the budget
     * would reach zero does the repo fall back to the network.
     */
    static final class HotplugSlots {
        private final java.util.concurrent.Semaphore permits;
        private final java.util.concurrent.atomic.AtomicInteger budget;

        HotplugSlots(int budget) {
            this.permits = new java.util.concurrent.Semaphore(budget);
            this.budget = new java.util.concurrent.atomic.AtomicInteger(budget);
        }

        void acquire() { permits.acquireUninterruptibly(); }

        void release() { permits.release(); }

        /** Retire the permit just taken, keeping it from ever being released; false if it is the last one. */
        boolean retire() {
            return budget.getAndUpdate(b -> b > 1 ? b - 1 : b) > 1;
        }
    }

    /**
     * The source name of the tmpfs the {@code podman} tool's rootful mode lays over Incus's
     * {@code /dev/.incus-mounts}, which podman's privileged device scan cannot read (#3010).
     * Its unit in {@code tools/podman.yaml} mounts it under this name, so isx lifts its own mask
     * and never Incus's mount beneath it.
     */
    static final String INCUS_MOUNTS_MASK = "isx-podman-mask";

    /**
     * Unmounts that mask when it is the topmost mount there, printing {@code uncovered}; prints
     * {@code absent} when the mask is not there, and fails when it is there but stays.
     */
    static final String UNCOVER_STAGING_DIRECTORY = "if [ \"$(findmnt -n -o SOURCE --mountpoint /dev/.incus-mounts 2>/dev/null"
            + " | tail -n 1)\" = " + INCUS_MOUNTS_MASK + " ]; then umount /dev/.incus-mounts && echo uncovered; else echo absent; fi";

    /** Lays the mask again, as the podman tool's unit does at boot. */
    static final String COVER_STAGING_DIRECTORY = "mount -t tmpfs -o mode=0755,size=4k " + INCUS_MOUNTS_MASK + " /dev/.incus-mounts";

    /**
     * Whether Incus hot-plugs this disk into a running instance through its staging directory: an
     * unshifted disk into a container, as on macOS. A shifted one is moved in by an idmapped
     * mount, which does not pass there, and a VM has no such directory.
     */
    static boolean passesStagingDirectory(MachineType machineType, java.util.List<String> deviceArgs) {
        return machineType == MachineType.CONTAINER && !deviceArgs.contains("shift=true");
    }

    /** Shifts a reference where the platform can: a test takes a Mac's unshifted references with it. */
    void addShift(java.util.List<String> args, MachineType machineType) {
        HostResourceSetup.addShiftIfSupported(args, machineType);
    }

    /** Attaches and detaches the host references of one {@link #cloneRepos} run. */
    interface ReferenceMounts {
        /** Attach {@code ref}, returning it, or a skipped reference saying why the repo clones from the network. */
        RepoReference attach(int idx, RepoReference ref);

        /** Detach an attached reference; false if it is still mounted. */
        boolean detach(int idx);

        ReferenceMounts NONE = new ReferenceMounts() {
            public RepoReference attach(int idx, RepoReference ref) { return ref; }
            public boolean detach(int idx) { return true; }
        };
    }

    /**
     * Each reference is attached under a hotplug slot, which stays taken until it is detached.
     * Attaches and detaches share one lock: a removal rewrites the whole device map, and a device
     * added meanwhile makes Incus refuse it (#1234). Its retries are bounded, so a burst of
     * parallel attaches could otherwise fail a detach.
     */
    final class DeviceMounts implements ReferenceMounts {
        private final Container container;
        private final RepoReference[] refs;
        private final MachineType machineType;
        private final boolean projectLocal;
        private final HotplugSlots slots;
        private final java.util.Set<Integer> attached = java.util.concurrent.ConcurrentHashMap.newKeySet();

        DeviceMounts(Container container, RepoReference[] refs, MachineType machineType, int planned,
                     boolean projectLocal) {
            this.container = container;
            this.refs = refs;
            this.machineType = machineType;
            this.projectLocal = projectLocal;
            this.slots = new HotplugSlots(machineType == MachineType.VM
                    ? Math.min(planned, VM_HOTPLUG_SLOTS) : Integer.MAX_VALUE);
        }

        public RepoReference attach(int idx, RepoReference ref) {
            var refArgs = new java.util.ArrayList<>(java.util.List.of(
                    "source=" + ref.source(), "path=" + ref.containerPath(), "readonly=true"));
            addShift(refArgs, machineType);
            var staged = passesStagingDirectory(machineType, refArgs);
            while (true) {
                slots.acquire();
                try {
                    synchronized (this) {
                        var uncovered = staged && uncoverStagingDirectory();
                        try {
                            // Asks about the template being built alone: one of the user's own with a
                            // project-local parent or tool still passes (#3843)
                            incus.deviceAdd(container.name(), ref.deviceName(), "disk",
                                    HostShare.withTrusted(projectLocal, "it would read a checkout of the user's"),
                                    refArgs.toArray(String[]::new));
                        } catch (Exception e) {
                            if (uncovered) coverStagingDirectory();
                            throw e;
                        }
                        // Recorded before the mask goes back, so a failure there never leaves the disk unrecorded
                        attached.add(idx);
                        // The disk is in place once the add returns: a prime may run podman --privileged
                        if (uncovered) coverStagingDirectory();
                    }
                    return ref;
                } catch (Exception e) {
                    var noSlot = e instanceof IncusClient.NoHotplugSlotException;
                    if (noSlot && slots.retire()) continue;
                    slots.release();
                    return RepoReference.skipped(noSlot ? "no free PCI hotplug slot for the host reference"
                            : "could not mount the host reference: " + e.getMessage());
                }
            }
        }

        /** Whether the build was found without the podman tool's mask: it is then never asked again. */
        private boolean unmasked;

        /**
         * Lifts the podman tool's mask from Incus's staging directory, if the build's template
         * laid it there, and says whether it did: Incus moves an unshifted disk into a running
         * container through that directory, so under the mask the reference would not mount
         * (#3010). The caller lays it again once the disk is in place.
         */
        private boolean uncoverStagingDirectory() {
            if (unmasked) return false;
            // A failure to lift shows in the attach that follows, which then clones from the network;
            // only a build found without the mask stops asking, so one failed unmount spoils no later attach
            var out = container.sh(UNCOVER_STAGING_DIRECTORY).stdout();
            if (out.contains("absent")) unmasked = true;
            return out.contains("uncovered");
        }

        /**
         * Lays the mask again, saying so when it cannot: the reference stays attached either way,
         * and the published template lays it at every boot, so only this build's rootful
         * {@code podman --privileged} is affected.
         */
        private void coverStagingDirectory() {
            String why;
            try {
                var result = container.sh(COVER_STAGING_DIRECTORY);
                if (result.success()) return;
                why = "exit " + result.exitCode() + (result.stderr().showsNothing() ? "" : ": " + result.stderr());
            } catch (Exception e) {
                why = e.getMessage();
            }
            BuildOutput.warn(format("The build could not hide /dev/.incus-mounts from Podman again (%s).", line(why)),
                    TerminalText.literal("Rootful 'podman run --privileged' fails in this build; the template hides it again at every boot."));
        }

        public synchronized boolean detach(int idx) {
            if (!attached.contains(idx)) return true;
            try {
                incus.deviceRemove(container.name(), refs[idx].deviceName());
                attached.remove(idx);
                return true;
            } catch (Exception e) {
                return false;
            } finally {
                // Even when the device stays: a permit never released could leave a waiting attach
                // stuck. The slot it still holds only makes a later attach fail and retire one.
                slots.release();
            }
        }

        /** Remove any reference a worker could not detach. */
        synchronized void removeLeftovers() {
            if (attached.isEmpty()) return;
            try {
                incus.devicesRemoveAll(container.name(),
                        attached.stream().map(idx -> refs[idx].deviceName()).toList());
                for (int idx : attached) releasePrepared(idx);
                attached.clear();
            } catch (Exception e) {
                BuildOutput.warn(format("Could not detach the repositories' prepared copies from the build: %s", lines(e.getMessage())));
            }
        }
    }

    /**
     * Clone git repos declared in the image definition as agentuser.
     *
     * <p>Repos are cloned concurrently (bounded to high-performance core count
     * and, on macOS, a vsock tunnel connection budget) with an animated
     * per-repo progress display. Each repo's
     * declared {@code prime} command runs in the same worker once that repo's
     * clone finishes <em>and</em> every raw shallow reference has been detached, so
     * priming pipelines with other clean preparations and network clones. A shallow reference is
     * the host checkout's whole working tree (untracked files, unpushed work),
     * and a prime command is arbitrary code with network access, so no prime may
     * run while one is mounted (#765). Which repos have a reference is decided
     * up front on the host; each worker attaches its own reference just before
     * its clone and detaches it as soon as the clone is done, so a VM never
     * holds more references than it has PCI hotplug slots ({@link HotplugSlots},
     * #826). Attaches and detaches are serialized by a lock, because removing a
     * device rewrites the whole device map, and one added meanwhile makes Incus
     * refuse it (#1234): its retries are bounded, and parallel attaches could
     * exhaust them.
     * A failed detach fails the build rather than prime next to it.
     *
     * <p>Project-local definitions get no host references at all: their repos
     * are cloned from the network, since the reference would hand the host
     * checkout to prime commands the cloned repository itself controls.
     *
     * <p>Full clones mount only a standalone repository prepared from the declared source's authorized refs.
     * Shallow clones retain the transport/fixup path from a discovered checkout.
     */
    void cloneRepos(Container container, ImageDef imageDef, java.util.Map<String, ImageDef> defs,
                    MachineType machineType) {
        // Only the destinations this layer declares first in its chain (#1394): one an ancestor
        // declared is already in the copy, or was cloned by that ancestor's layer in a build from
        // scratch, and a repeat within the template is the same clone.
        var declared = imageDef.getRepos().stream().map(ImageDef::repoDestination).collect(java.util.stream.Collectors.toSet());
        var repos = new ArrayList<ImageDef.RepoEntry>();
        for (var resolved : ImageDef.chainRepos(imageDef, defs)) {
            if (java.util.Objects.equals(resolved.template(), imageDef.getName())) {
                repos.add(resolved.repo());
            } else if (declared.contains(ImageDef.repoDestination(resolved.repo()))) {
                BuildOutput.ok(format("Inherited %s (from %s)", line(repoDisplayName(resolved.repo())), line(resolved.template())));
            }
        }
        // Prime commands this layer adds to a clone an ancestor made (#2828): that clone is in the
        // copy, or this build's earlier layer made it, and its own prime already ran there.
        for (var repo : imageDef.getRepos()) {
            if (repo.addsToInherited()) repos.add(repo);
        }
        if (repos.isEmpty()) return;
        preparationTimings.clear();
        cleanupDeferred.clear();
        preparationFailures.clear();
        preparationNotRetained.clear();

        try (var reposGroup = BuildOutput.group(TerminalText.literal("Repositories"), format("%s to prepare", TerminalText.number(repos.size())))) {

            var config = SpawnConfig.load();

            // Phase 1 (serial, host only): find the host checkout each repo can clone from.
            var refs = new RepoReference[repos.size()];
            // Why a repo's host checkout was left out of its preparation, said with the repo.
            var checkoutProblems = new String[repos.size()];
            var projectLocal = imageDef.getProjectRoot() != null;
            var deviceNames = new java.util.HashSet<String>();
            var hostSources = new java.util.LinkedHashMap<String, String>();
            for (int i = 0; i < repos.size(); i++) {
                var repo = repos.get(i);
                if (repo.sourceProblem() != null) throw new IncusException(repo.sourceProblem());
                if (repo.addsToInherited()) continue;
                if (repo.isHostSource()) {
                    if (projectLocal) throw new IncusException("project-local templates cannot prepare host repositories");
                    try {
                        var source = repo.hostSourcePath().toRealPath();
                        hostSources.put(ImageDef.repoDestination(repo), source.toString());
                        refs[i] = new RepoReference("ref-host-" + i, "/mnt/isx-host-repo-" + i,
                                source.toString(), null);
                    } catch (java.io.IOException e) {
                        throw new IncusException("Cannot read host-source " + repo.getHostSource() + ": " + e.getMessage());
                    }
                } else refs[i] = projectLocal
                        ? RepoReference.skipped("project-local template, host checkouts are not shared")
                        : planReference(repos.get(i).getUrl(), config);
                if (refs[i] != null && refs[i].request() != null) checkoutProblems[i] = refs[i].skipReason();
                // Shallow selection keeps the established transport/fixup path, with no host fetch.
                if (repos.get(i).getDepth() != null && refs[i] != null && refs[i].request() != null) {
                    var r = refs[i];
                    refs[i] = r.request().checkout() == null ? null
                            : new RepoReference(r.deviceName(), r.containerPath(),
                                    HostResourceSetup.translateForVm(r.request().checkout().toString()), null);
                }
                if (refs[i] != null && refs[i].hasDevice() && !deviceNames.add(refs[i].deviceName())) {
                    // Two entries for one URL can prepare different revisions concurrently.
                    // They must not PATCH the same device or remove each other's mount.
                    var r = refs[i];
                    refs[i] = new RepoReference(DerivedName.HOTPLUG_DEVICE.of(r.deviceName() + "\n" + i), r.containerPath() + "-" + i,
                            r.source(), r.skipReason(), r.request(), r.prepared());
                }
            }
            if (!hostSources.isEmpty() || java.util.Arrays.stream(refs).anyMatch(r -> r != null && r.request() != null)) {
                try {
                    preparation = preparation(config);
                } catch (Exception e) {
                    if (!hostSources.isEmpty()) throw new IncusException("Host repository preparation unavailable: " + e.getMessage());
                    for (int i = 0; i < refs.length; i++) {
                        if (refs[i] != null && refs[i].request() != null) {
                            refs[i] = RepoReference.skipped("Git preparation unavailable: " + e.getMessage());
                        }
                    }
                }
            }
            var planned = java.util.Arrays.stream(refs).filter(r -> r != null && r.hasDevice())
                    .map(RepoReference::containerPath).toArray(String[]::new);
            if (planned.length > 0) {
                try {
                    container.exec(java.util.stream.Stream.concat(java.util.stream.Stream.of("mkdir", "-p"),
                            java.util.Arrays.stream(planned)).toArray(String[]::new));
                } catch (Exception e) {
                    var skipped = RepoReference.skipped("could not mount the host reference: " + e.getMessage());
                    for (int i = 0; i < refs.length; i++) {
                        if (refs[i] != null && refs[i].hasDevice()) refs[i] = skipped;
                    }
                    planned = new String[0];
                }
            }
            // Only raw shallow checkouts expose host-private objects. Their gate includes planned
            // mounts, so a prime cannot race a shallow worker that has not attached its checkout yet.
            int rawReferences = (int) java.util.stream.IntStream.range(0, refs.length)
                    .filter(i -> !repos.get(i).isHostSource() && rawReference(refs[i])).count();
            var referencesDetached = new java.util.concurrent.CountDownLatch(rawReferences);
            var mounts = new DeviceMounts(container, refs, machineType, planned.length, projectLocal);

            // Phase 2 (parallel, bounded): clone each repo from its reference (local)
            // or the remote (fallback), restore the fetch refspec, then prime it —
            // all in one worker so priming starts as soon as that repo's clone
            // finishes rather than waiting at a barrier for the whole clone batch.
            var states = new AtomicReferenceArray<StepProgress>(repos.size());
            for (int i = 0; i < repos.size(); i++) {
                states.set(i, StepProgress.running(repos.get(i).addsToInherited() ? "Waiting to prime" : "Cloning"));
            }
            int concurrency = repoConcurrency(repos.size());
            // Bounded here rather than by TerminalProgress: a worker waiting for the references to
            // be detached must not hold a slot, or the clones that detach them could never start.
            var limiter = new java.util.concurrent.Semaphore(concurrency);
            var failureSeen = new AtomicBoolean(false);
            // Complete guest authorization before any untrusted prime can alter the guest's Git/tools.
            // Only these short remote checks synchronize; slow host preparation never gates other primes.
            // A snapshot the remote moved past is matched against a later reading (prepareReference), which
            // may run after another repo's prime started. That is still safe: a prime can only make the guest
            // read differently, and a snapshot is mounted only when the reading equals its exact selection,
            // SHAs of refs the guest's accounts cannot see included, which no prime can learn from the guest.
            var accessChecked = new java.util.concurrent.CountDownLatch(repos.size());
            var labels = repos.stream().map(RepoCloner::repoDisplayName).toList();
            try {
                TerminalProgress.run(repos.size(), repos.size(),
                        idx -> {
                            try {
                                prepareOne(container, repos.get(idx), refs[idx], states, idx, failureSeen,
                                        limiter, referencesDetached, mounts, accessChecked);
                            } catch (Exception | Error e) {
                                // What the worker did not record itself, so the report names it (#2380)
                                failureSeen.set(true);
                                states.set(idx, StepProgress.failed("prepare failed: " + failureText(e), null));
                            }
                        },
                        (idx, frame) -> formatStepLine(labels.get(idx),
                                repos.get(idx).sourceDescription(), states.get(idx), frame, "Ready"),
                        idx -> reportPlain(reposGroup, labels.get(idx), states.get(idx)));
            } finally {
                // Phase 3 (serial): remove any reference a worker could not detach.
                try {
                    mounts.removeLeftovers();
                } finally {
                    // A cut read may still be releasing its lease's work directory.
                    awaitRemoteReads();
                }
            }

            if (showTimings) preparationTimings.forEach((idx, timing) -> reposGroup.note(format("%s: %s", line(labels.get(idx)), line(timing))));
            cleanupDeferred.forEach(idx -> reposGroup.note(format("%s: Git staging cleanup deferred", line(labels.get(idx)))));
            // isx's words, then Git's quoted: the step lines hold one line each.
            preparationFailures.forEach((idx, failed) -> BuildOutput.warn(format(
                    repos.get(idx).isHostSource() ? "%s: %s." : "%s: %s; it is cloned inside the build instead.",
                    line(labels.get(idx)), lines(failed.getMessage())),
                    TerminalText.each(failed.details().toArray(String[]::new))));
            preparationNotRetained.forEach((idx, why) -> BuildOutput.warn(format("%s: %s", line(labels.get(idx)), lines(why))));
            for (int i = 0; i < checkoutProblems.length; i++) {
                if (checkoutProblems[i] != null) BuildOutput.warn(format("%s: %s", line(labels.get(i)), lines(checkoutProblems[i])));
            }

            assertNoStepFailures(repos, states, "prepare");
            if (!hostSources.isEmpty()) HostRepoSources.record(incus, container.name(), hostSources);
            settleIndexes(container, repos, reposGroup);
        }
    }

    /**
     * Refreshes each clone's index once the clock has left the second it was written in (#2627).
     * A clone writes its index in the second it checks out most of its files, so Git holds those
     * entries racily clean and hashes every one of them again on each {@code git status} that
     * cannot write the index back, as the overview's read ({@link WorkState}) never does. Once
     * refreshed here, every branch of the template starts with an index that matches its files.
     * It waits at most a second and a half for the whole build, and its failure only costs the speed.
     */
    private static void settleIndexes(Container container, List<ImageDef.RepoEntry> repos, Output.Group reposGroup) {
        try {
            container.shAsUser("agentuser", settleIndexScript(repos.stream().map(r -> expandHome(r.getPath())).toList()));
        } catch (RuntimeException e) {
            reposGroup.note(format("Git indexes not refreshed: %s", lines(failureText(e))));
        }
    }

    /**
     * {@link #settleIndexes}'s script: the wait is bounded, should the clock be behind an index.
     * It waits until a tenth of a second past the index's second, not just into the next one: a
     * file's time comes from the kernel's coarse clock, a tick or more behind what {@code date}
     * reads, so an index written just as {@code date} turns the second can still get the old one
     * (#3169).
     */
    static String settleIndexScript(List<String> paths) {
        var dirs = String.join(" ", paths.stream().map(Container::shellQuote).toList());
        return """
                m=0
                for d in %s; do t=$(stat -c %%Y "$d/.git/index" 2>/dev/null) && [ "$t" -gt "$m" ] && m=$t; done
                i=0
                while [ "$(date +%%s%%3N)" -lt "$((m * 1000 + 1100))" ] && [ "$i" -lt 15 ]; do sleep 0.1; i=$((i+1)); done
                for d in %s; do [ -f "$d/.git/index" ] && git -C "$d" update-index -q --refresh >/dev/null 2>&1; done
                true
                """.formatted(dirs, dirs);
    }

    /** Clone a repo and, on success, immediately prime it — recording progress/failure
     *  in {@code states[idx]} rather than throwing. {@code failureSeen} is a shared
     *  best-effort fail-fast flag: once any repo has failed the build will abort, so a
     *  clone that finishes afterwards skips its (potentially expensive) prime rather
     *  than doing work that will be thrown away. Primes already in flight run to
     *  completion — this only gates launching new ones. */
    void prepareOne(Container container, ImageDef.RepoEntry repo, RepoReference ref,
                    AtomicReferenceArray<StepProgress> states, int idx, AtomicBoolean failureSeen) {
        prepareOne(container, repo, ref, states, idx, failureSeen,
                new java.util.concurrent.Semaphore(1), new java.util.concurrent.CountDownLatch(0), ReferenceMounts.NONE);
    }

    /** As above, with the coordination {@link #cloneRepos} needs: {@code limiter} bounds the
     *  concurrent clones and primes, {@code mounts} attaches this repo's host reference just before
     *  its clone and detaches it once the clone is done, and no prime starts before
     *  {@code referencesDetached} reaches zero. */
    void prepareOne(Container container, ImageDef.RepoEntry repo, RepoReference planned,
                    AtomicReferenceArray<StepProgress> states, int idx, AtomicBoolean failureSeen,
                    java.util.concurrent.Semaphore limiter, java.util.concurrent.CountDownLatch referencesDetached,
                    ReferenceMounts mounts) {
        prepareOne(container, repo, planned, states, idx, failureSeen, limiter, referencesDetached, mounts,
                new java.util.concurrent.CountDownLatch(1));
    }

    private void prepareOne(Container container, ImageDef.RepoEntry repo, RepoReference planned,
                            AtomicReferenceArray<StepProgress> states, int idx, AtomicBoolean failureSeen,
                            java.util.concurrent.Semaphore limiter, java.util.concurrent.CountDownLatch referencesDetached,
                            ReferenceMounts mounts, java.util.concurrent.CountDownLatch accessChecked) {
        if (repo.addsToInherited()) {
            // Nothing to clone, so nothing to check; its prime still waits for every other repo's check.
            accessChecked.countDown();
            awaitUninterruptibly(accessChecked);
            primeAndFinish(container, repo, states, idx, failureSeen, limiter, referencesDetached,
                    "in the inherited clone", false);
            return;
        }
        var clone = CloneResult.FAILED;
        var detachedOk = true;
        var ref = planned;
        var hasReference = planned != null && planned.hasDevice();
        String advertisement = null;
        try {
            if (hasReference && planned.request() != null) {
                limiter.acquireUninterruptibly();
                try {
                    // Neither check needs the other to start; the selections are compared before mounting.
                    if (!repo.isHostSource() && preparation != null) {
                        var read = RemoteRead.start(preparation, repo.getUrl(), repo.getBranch(), remoteReadSlots);
                        startedReads.add(read);
                        remoteReads.put(idx, read);
                    }
                    advertisement = checkTemplateAccess(container, repo, states, idx);
                    if (advertisement == null) ref = RepoReference.skipped("template account could not access the repository");
                } catch (Exception e) {
                    ref = RepoReference.skipped("could not check template repository access");
                } finally { limiter.release(); }
                // A denied guest never uses the host's read, which fetched nothing.
                if (advertisement == null) discardRemoteRead(idx);
            }
        } finally { accessChecked.countDown(); }
        awaitUninterruptibly(accessChecked);
        var attached = false;
        try {
            limiter.acquireUninterruptibly();
            try {
                if (repo.isHostSource() && hasReference && ref.hasDevice()) {
                    ref = prepareHostReference(repo, planned, states, idx);
                    if (ref.prepared() != null) prepared.put(idx, ref.prepared());
                } else if (hasReference && ref.hasDevice() && planned.request() != null) {
                    ref = prepareReference(repo, planned, states, idx, advertisement,
                            () -> readTemplateRefs(container, repo));
                    if (ref.prepared() != null) prepared.put(idx, ref.prepared());
                }
                long attaching = System.nanoTime();
                if (hasReference && ref.hasDevice()) {
                    ref = mounts.attach(idx, ref);
                    attached = ref.hasDevice();
                }
                long attachMillis = (System.nanoTime() - attaching) / 1_000_000;
                long start = System.nanoTime();
                // Never leave a preparation phase or its frozen progress up while the guest clones.
                states.set(idx, StepProgress.running("Cloning"));
                clone = cloneOne(container, repo, ref, states, idx);
                var snapshot = prepared.get(idx);
                preparationTimings.merge(idx, (snapshot == null ? "" : snapshot.timingSummary() + ", ")
                        + "attach=" + attachMillis + "ms, guest=" + (System.nanoTime() - start) / 1_000_000 + "ms",
                        (a, b) -> a + ", " + b);
            } finally {
                limiter.release();
            }
        } finally {
            discardRemoteRead(idx);
            if (hasReference) {
                try {
                    long detaching = System.nanoTime();
                    if (attached) {
                        // False until the removal answers: a detach that throws leaves the device mounted
                        detachedOk = false;
                        detachedOk = mounts.detach(idx);
                    }
                    preparationTimings.merge(idx,
                            "detach=" + (System.nanoTime() - detaching) / 1_000_000 + "ms", (a, b) -> a + ", " + b);
                    if (detachedOk) releasePrepared(idx);
                } finally {
                    // Before the count-down, so a prime woken by it already sees the failure, a
                    // clone or detach that threw included (#2380).
                    if (!detachedOk || !clone.success()) failureSeen.set(true);
                    if (!repo.isHostSource() && rawReference(planned)) referencesDetached.countDown();
                }
            }
        }
        if (!detachedOk) {
            states.set(idx, StepProgress.failed("could not detach host reference " + ref.deviceName()
                    + "; refusing to run prime commands while it is mounted", null));
            return;
        }
        if (!clone.success()) {
            failureSeen.set(true);
            return; // failure already recorded in states[idx]
        }

        // Why the repo was cloned from the network rather than a reference, if one was meant to be used.
        var reason = clone.usedReference() ? null
                : clone.fallbackReason() != null ? clone.fallbackReason()
                : ref != null ? ref.skipReason() : null;
        // A planned request's own skip reason is a host checkout it prepares without.
        var withoutCheckout = clone.usedReference() && ref.prepared() != null && planned != null
                && planned.request() != null && planned.skipReason() != null;
        String note = clone.usedReference()
                ? ref.prepared() == null ? "via host reference (shallow, depth " + repo.getDepth() + ")"
                    : "via " + ref.prepared().strategy() + (withoutCheckout ? "; host checkout not used" : "")
                : reason != null ? reason : repo.getDepth() != null ? "via remote (shallow, depth " + repo.getDepth() + ")" : null;
        boolean highlight = reason != null || withoutCheckout;
        primeAndFinish(container, repo, states, idx, failureSeen, limiter, referencesDetached, note, highlight);
    }

    /**
     * Primes a repo whose clone is in place, once every raw shallow reference is detached, and
     * records it done with {@code note}, or the failure; another repo's failure skips the prime.
     */
    private void primeAndFinish(Container container, ImageDef.RepoEntry repo, AtomicReferenceArray<StepProgress> states,
                                int idx, AtomicBoolean failureSeen, java.util.concurrent.Semaphore limiter,
                                java.util.concurrent.CountDownLatch referencesDetached, String note, boolean highlight) {
        if (repo.hasPrime()) {
            if (referencesDetached.getCount() > 0) {
                states.set(idx, StepProgress.running("Waiting to prime"));
                awaitUninterruptibly(referencesDetached);
            }
            if (failureSeen.get()) {
                // Another repo already failed; don't start priming a build that's
                // going to abort. The clone itself succeeded, so say so.
                var skipNote = note == null ? "priming skipped" : note + "; priming skipped";
                states.set(idx, highlight ? StepProgress.doneHighlight(skipNote)
                        : StepProgress.done(skipNote));
                return;
            }
            states.set(idx, StepProgress.running("Priming"));
            boolean primed;
            limiter.acquireUninterruptibly();
            try {
                primed = primeOne(container, repo, states, idx);
            } finally {
                limiter.release();
            }
            if (!primed) {
                failureSeen.set(true);
                return; // failure recorded
            }
        }
        states.set(idx, highlight ? StepProgress.doneHighlight(note) : StepProgress.done(note));
    }

    private static boolean rawReference(RepoReference ref) {
        return ref != null && ref.hasDevice() && ref.request() == null && ref.prepared() == null;
    }

    String checkTemplateAccess(Container container, ImageDef.RepoEntry repo,
                                   AtomicReferenceArray<StepProgress> states, int idx) {
        states.set(idx, StepProgress.running("Checking template repository access"));
        long start = System.nanoTime();
        var refs = readTemplateRefs(container, repo);
        preparationTimings.put(idx, "access=" + (System.nanoTime() - start) / 1_000_000 + "ms");
        return refs;
    }

    /**
     * The requested ref as the template's own accounts see it, from the guest; null when it is denied.
     * It asks for the same refs as the host's reading (#1990): the requested ref and the tags, never every branch.
     */
    String readTemplateRefs(Container container, ImageDef.RepoEntry repo) {
        var access = container.shAsUser("agentuser", "export GIT_TERMINAL_PROMPT=0; "
                + "if [ -z \"${GIT_SSH_COMMAND+x}${GIT_SSH+x}\" ]; then export GIT_SSH_COMMAND='ssh -o BatchMode=yes'; fi; "
                + "git -c protocol.allow=never -c protocol.https.allow=always -c protocol.ssh.allow=always"
                + " -c protocol.git.allow=always -c protocol.file.allow=never ls-remote --symref -- "
                + shellQuote(repo.getUrl()) + GitPreparation.lsRemotePatterns(repo.getBranch()).stream()
                        .map(pattern -> " " + shellQuote(pattern)).collect(java.util.stream.Collectors.joining()));
        return access.success() ? access.stdout().forParsing() : null;
    }

    /** How many times a snapshot may be refreshed; the guest's refs are read again once more than that (#1980). */
    static final int REF_DRIFT_REFRESHES = 3;

    /**
     * {@code advertisement} is the guest's reading from its access check; {@code guestRefs} reads again.
     * A long preparation of a busy repository outlives that first reading, so a mismatch reads the guest's
     * refs again and, while they still differ, brings the snapshot up to that reading with an incremental
     * fetch (#1980). These readings may run after another repo's prime started: see {@code accessChecked}.
     */
    RepoReference prepareReference(ImageDef.RepoEntry repo, RepoReference ref,
                                   AtomicReferenceArray<StepProgress> states, int idx, String advertisement,
                                   java.util.function.Supplier<String> guestRefs) {
        try {
            var request = new GitPreparation.Request(repo.getUrl(), repo.getBranch(), ref.request().checkout());
            var phases = new GitPreparation.Phases() {
                @Override public void accept(String phase) { states.set(idx, StepProgress.running(phase)); }
                // Git's progress goes after the repo's name, which a narrow terminal must not cut off.
                @Override public void progress(String phase, String detail) {
                    states.set(idx, StepProgress.running(phase, detail));
                }
            };
            var early = remoteReads.remove(idx);
            if (early != null) phases.accept("Reading remote refs");
            var result = early == null ? preparation.prepare(request, phases)
                    : preparation.prepare(request, early.await(), phases);
            boolean accepted = false;
            try {
                boolean matched = result.matchesAdvertisement(advertisement);
                var matchedReading = advertisement;
                // A refresh's publish reports only itself: keep what the first one lost.
                var notRetained = result.notRetained();
                // Each reading may be followed by one refresh towards it; the last one is final.
                for (int read = 0; !matched && read <= REF_DRIFT_REFRESHES; read++) {
                    states.set(idx, StepProgress.running("Checking template repository refs"));
                    var seen = guestRefs.get();
                    if (seen == null) return RepoReference.skipped("could not read template repository refs again");
                    matched = result.matchesAdvertisement(seen);
                    matchedReading = seen;
                    if (matched || read == REF_DRIFT_REFRESHES) break;
                    var next = refreshSnapshot(request, result, seen, phases, idx);
                    if (next == null) break; // no later reading would settle it: the guest clones from the network
                    if (next == result) continue; // the ref moved again before the host fetched it: read the guest again
                    var stale = result;
                    result = next;
                    if (next.notRetained() != null) notRetained = next.notRetained();
                    closeStale(stale, idx);
                    matched = result.matchesAdvertisement(seen);
                }
                if (!matched) return RepoReference.skipped("template and host repository refs differ");
                // The tags into the ref's history this reading shows, as a network clone has them (#2051). A
                // failure clones from the network rather than mount a copy whose build could differ.
                result = preparation.withTags(request, result, matchedReading, phases);
                var ready = new RepoReference(ref.deviceName(), ref.containerPath(),
                        HostResourceSetup.translateForVm(result.repository().toString()), null, null, result);
                if (notRetained != null) preparationNotRetained.put(idx, notRetained);
                accepted = true;
                return ready;
            } finally {
                if (!accepted) result.close();
            }
        } catch (Exception e) {
            if (e instanceof GitCommandException failed && !failed.details().isEmpty()) preparationFailures.put(idx, failed);
            return RepoReference.skipped("Git preparation unavailable: " + e.getMessage());
        }
    }

    /** See {@link GitPreparation#refresh}; a failure is null, after which the guest clones from the network. */
    private GitPreparation.Prepared refreshSnapshot(GitPreparation.Request request, GitPreparation.Prepared prior,
                                                    String seen, GitPreparation.Phases phases, int idx)
            throws java.io.InterruptedIOException {
        try {
            return preparation.refresh(request, prior, seen, phases);
        } catch (java.io.IOException e) {
            if (e instanceof java.io.InterruptedIOException interrupted) throw interrupted;
            // Git's own words, as for a failed preparation, rather than a bare "refs differ".
            if (e instanceof GitCommandException failed && !failed.details().isEmpty()) preparationFailures.put(idx, failed);
            return null;
        }
    }

    /** The snapshot a refresh replaced: failing to release its lease must not cost the refreshed one. */
    private void closeStale(GitPreparation.Prepared stale, int idx) {
        try { stale.close(); }
        catch (Exception e) { cleanupDeferred.add(idx); }
    }

    private RepoReference prepareHostReference(ImageDef.RepoEntry repo, RepoReference ref,
                                               AtomicReferenceArray<StepProgress> states, int idx) {
        try {
            var result = preparation.prepareHost(java.nio.file.Path.of(ref.source()), repo.getBranch(),
                    phase -> states.set(idx, StepProgress.running(phase)));
            return new RepoReference(ref.deviceName(), ref.containerPath(),
                    HostResourceSetup.translateForVm(result.repository().toString()), null, null, result);
        } catch (Exception e) {
            if (e instanceof GitCommandException failed && !failed.details().isEmpty()) preparationFailures.put(idx, failed);
            return RepoReference.skipped("Host source export failed: " + e.getMessage());
        }
    }

    /** The host's Git preparation for {@link #cloneRepos}; a test supplies its own. */
    GitPreparation preparation(SpawnConfig config) throws java.io.IOException {
        return new GitPreparation(config.gitCache(), config.gitTransfer());
    }

    /** Waits for every read's thread to end; each worker has already consumed or discarded its read.
     *  A test calling {@link #prepareOne} directly calls it too, before its cache is removed (#2102). */
    void awaitRemoteReads() {
        for (RemoteRead read; (read = startedReads.poll()) != null; ) read.awaitEnd();
    }

    private void discardRemoteRead(int idx) {
        var read = remoteReads.remove(idx);
        if (read != null) read.discard();
    }

    /** The host's {@code ls-remote} on its own thread, so the guest's access check need not wait for it. */
    private static final class RemoteRead {
        private final java.util.concurrent.CompletableFuture<GitPreparation.RemoteRefs> refs =
                new java.util.concurrent.CompletableFuture<>();
        private Thread thread;

        static RemoteRead start(GitPreparation preparation, String url, String branch, java.util.concurrent.Semaphore slots) {
            var read = new RemoteRead();
            // Its phases stay quiet: the repo's line shows the guest's access check meanwhile.
            read.thread = Thread.ofVirtual().name("isx-git-remote-refs").start(() -> {
                try {
                    // Interruptibly: a discard while it waits for a slot ends it.
                    slots.acquire();
                    GitPreparation.RemoteRefs result;
                    try {
                        result = preparation.readRemote(url, branch, phase -> {});
                    } finally {
                        slots.release();
                    }
                    // Discarded meanwhile: nobody else will release its lease.
                    if (!read.refs.complete(result)) result.close();
                } catch (Throwable e) {
                    read.refs.completeExceptionally(e);
                }
            });
            return read;
        }

        GitPreparation.RemoteRefs await() throws java.io.IOException {
            try {
                return refs.get();
            } catch (InterruptedException e) {
                discard();
                Thread.currentThread().interrupt();
                throw new java.io.InterruptedIOException("Interrupted while reading remote refs");
            } catch (java.util.concurrent.ExecutionException e) {
                if (e.getCause() instanceof java.io.IOException io) throw io;
                if (e.getCause() instanceof RuntimeException runtime) throw runtime;
                throw new java.io.IOException(e.getCause());
            }
        }

        /** Waits for the read's thread, which a discard has interrupted if it was still running. */
        void awaitEnd() {
            var interrupted = false;
            while (true) {
                try {
                    thread.join();
                    break;
                } catch (InterruptedException e) {
                    interrupted = true;
                }
            }
            if (interrupted) Thread.currentThread().interrupt();
        }

        /** Stops a read still running; closes one that has finished. */
        void discard() {
            if (refs.cancel(false)) {
                thread.interrupt();
                return;
            }
            try {
                if (!refs.isCompletedExceptionally()) refs.join().close();
            } catch (Exception ignored) {
                // Releasing an unused lease only; a stale one is reaped with the cache's work.
            }
        }
    }

    private void releasePrepared(int idx) {
        var result = prepared.remove(idx);
        if (result != null) {
            try { result.close(); }
            catch (Exception e) { cleanupDeferred.add(idx); }
        }
    }

    /** How many repos clone or prime at once: high-performance cores, and on macOS the vsock tunnel budget. */
    int repoConcurrency(int repoCount) {
        int maxFromTunnel = Platform.isMacOS()
                ? MACOS_TUNNEL_BUDGET / CONNECTIONS_PER_EXEC
                : Integer.MAX_VALUE;
        return Math.min(repoCount, Math.min(CpuInfo.highPerfCores(), maxFromTunnel));
    }

    private static void awaitUninterruptibly(java.util.concurrent.CountDownLatch latch) {
        var interrupted = false;
        while (true) {
            try {
                latch.await();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
    }

    /** {@code fallbackReason} says why an attached reference was not cloned from, or is null. */
    private record CloneResult(boolean success, boolean usedReference, String fallbackReason) {
        static final CloneResult FAILED = new CloneResult(false, false, null);
    }

    /** Clone a single repo. On failure records it in {@code states[idx]} and returns
     *  {@link CloneResult#FAILED}; on success returns without setting a terminal state
     *  (the caller finalizes it once priming, if any, is done). */
    private CloneResult cloneOne(Container container, ImageDef.RepoEntry repo, RepoReference ref,
                                 AtomicReferenceArray<StepProgress> states, int idx) {
        try {
            boolean usedReference = false;
            String fallbackReason = null;

            if (ref != null && ref.hasDevice()) {
                var expandedPath = expandHome(repo.getPath());
                var clone = container.shAsUser("agentuser", freshDestination(expandedPath) + " && "
                        + awaitMount(ref.containerPath()) + " && " + (ref.prepared() == null
                                ? buildCloneCommand(repo, ref.containerPath()) : preparedCloneCommand(repo, ref)));
                var last = clone;
                if (clone.success() && ref.prepared() != null) {
                    usedReference = true;
                } else if (clone.success() && repo.getDepth() != null) {
                    last = container.shAsUser("agentuser", shallowFixupCommand(repo));
                    usedReference = last.success();
                }
                if (!usedReference) {
                    var error = last.exitCode() == Container.WAIT_TIMED_OUT && last == clone
                            ? "not mounted in the guest within " + MOUNT_WAIT_SECONDS + "s" : gitError(last);
                    fallbackReason = "could not use the host reference" + (error.isEmpty() ? "" : ": " + error);
                    // Only what this attempt cloned: a checkout that was already there is not ours to remove.
                    if (!(last == clone && last.exitCode() == DESTINATION_EXISTS_EXIT)) {
                        container.shAsUser("agentuser", "rm -rf " + shellQuote(expandedPath));
                    }
                }
            }

            if (!usedReference) {
                if (repo.isHostSource()) {
                    states.set(idx, StepProgress.failed(fallbackReason != null ? fallbackReason
                            : ref != null ? ref.skipReason() : "Host source was not prepared", null));
                    return CloneResult.FAILED;
                }
                var clone = container.shAsUser("agentuser", networkCloneCommand(repo));
                if (!clone.success()) {
                    states.set(idx, StepProgress.failed(gitError(clone), combinedOutput(clone))
                            .ofTemplateCommand(Container.exitedWithError(clone.exitCode())));
                    return CloneResult.FAILED;
                }
            }

            // Before the prime, which may use them; never fetched, so a missing fork fails nothing (#343).
            // A remote naming {github.login} is not among them: GuestProvisioning.setLoginRemotes adds it after every prime.
            var remotes = dev.incusspawn.git.RepoRemotes.cloneScript(repo, expandHome(repo.getPath()));
            if (remotes != null) {
                var set = container.shAsUser("agentuser", remotes);
                if (!set.success()) {
                    states.set(idx, StepProgress.failed("could not set up the remotes: " + gitError(set), combinedOutput(set)));
                    return CloneResult.FAILED;
                }
            }
            return new CloneResult(true, usedReference, fallbackReason);
        } catch (Exception e) {
            states.set(idx, StepProgress.failed(e.getMessage(), null));
            return CloneResult.FAILED;
        }
    }

    /** Exit status of a shell command that does not exist: no isx-trust in the template. */
    static final int COMMAND_NOT_FOUND = 127;

    /** The label of a command still failing on an untrusted certificate after isx-trust. */
    static final String STILL_UNTRUSTED = "still untrusted after isx-trust";

    /** What is left once isx-trust ran on the landing directories, added to the command's output. */
    static final String UNTRUSTED_AFTER_BIND = "isx-trust ran on the runtimes in its landing directories, and the"
            + " command still met an untrusted certificate. A runtime it could not bind there stays untrusted until"
            + " the cause isx-trust names is fixed. A runtime elsewhere needs `isx-trust <dir>` in the"
            + " prime, before the command that uses it. A JVM daemon the first run started (Gradle, mvnd) keeps"
            + " its old store until it stops: run `./gradlew --stop` first. Otherwise the server's own"
            + " certificate is not trusted.";

    /**
     * How a prime went: on failure, the command that failed, its output and a one-line label
     * for it, whether that command ran again after isx-trust, whether it then met an
     * untrusted certificate again, and whether the command's own exit is what failed.
     */
    record PrimeRun(boolean success, String command, String output, String label, boolean retried,
                    boolean stillUntrusted, boolean ownFailure) {
        static final PrimeRun OK = new PrimeRun(true, null, "", "", false, false, false);

        static PrimeRun failed(String command, String output, String label, boolean retried) {
            return new PrimeRun(false, command, output, label, retried, false, false);
        }

        /** This failure as the command's own, when it exited with {@code exitCode}, rather than isx's around it. */
        PrimeRun exitedWith(int exitCode) {
            return new PrimeRun(success, command, output, label, retried, stillUntrusted, Container.exitedWithError(exitCode));
        }
    }

    /**
     * Runs a repo's prime commands in turn as agentuser, stopping at the first that fails, for a
     * build and {@code isx update-all --prime} alike. A command that downloads a runtime and uses
     * it at once ({@code mise x -- ./gradlew ...}) runs it before the isx-trust path unit binds
     * it (#1746): when a command fails on an untrusted certificate, bind what landed and run that
     * command once more, after {@code onRetry}; the commands before it succeeded and do not run
     * again. The helper is not installed here: a build installed it before the primes, and
     * rewriting it could cut short another prime running it; a template that predates it says so.
     */
    static PrimeRun runPrime(Container container, ImageDef.RepoEntry repo, Runnable onRetry) {
        var dir = shellQuote(expandHome(repo.getPath()));
        for (var command : repo.getPrime()) {
            var run = runPrimeCommand(container, "repo '" + repoDisplayName(repo) + "' prime", command,
                    "cd " + dir + " && " + command, onRetry);
            if (!run.success()) return run;
        }
        return PrimeRun.OK;
    }

    private static PrimeRun runPrimeCommand(Container container, String step, String command, String prime,
                                            Runnable onRetry) {
        var result = container.shDeclaredAsUser(step, "agentuser", prime);
        if (result.success()) return PrimeRun.OK;
        // Prime output is not git, so use the last meaningful line for the
        // concise inline label; the full log is preserved and printed on failure.
        var first = combinedOutput(result);
        if (!GuestProvisioning.untrustedCertificate(result)) {
            return PrimeRun.failed(command, first, lastNonEmptyLine(first).text(), false).exitedWith(result.exitCode());
        }
        onRetry.run();
        // A runtime the helper left unbound may not be the prime's: run it again all the same, and
        // keep what the helper said for a second failure (#3097).
        var leftUnbound = "";
        try {
            var runs = GuestProvisioning.runTrustHelper(container);
            var failed = runs.stream()
                    .filter(r -> !r.success() && r.exitCode() != GuestProvisioning.TRUST_LEFT_UNBOUND).findFirst();
            if (failed.isPresent()) {
                return PrimeRun.failed(command, first.strip() + "\n--- isx-trust ---\n" + combinedOutput(failed.get()),
                        failed.get().exitCode() == COMMAND_NOT_FOUND
                                ? "isx-trust is missing (a template built before it has none: rebuild it)"
                                : "isx-trust failed", true);
            }
            leftUnbound = runs.stream().filter(r -> r.exitCode() == GuestProvisioning.TRUST_LEFT_UNBOUND)
                    .map(r -> "\n--- isx-trust left a runtime unbound ---\n" + combinedOutput(r).strip())
                    .collect(java.util.stream.Collectors.joining());
        } catch (RuntimeException e) {
            return PrimeRun.failed(command, first, "isx-trust could not run: " + e.getMessage(), true);
        }
        try {
            result = container.shDeclaredAsUser(step, "agentuser", prime);
        } catch (RuntimeException e) {
            return PrimeRun.failed(command, first, "the prime's second run failed: " + e.getMessage(), true);
        }
        if (result.success()) return PrimeRun.OK;
        // Both runs: the second may fail for another reason, and the first says why it ran.
        var second = combinedOutput(result);
        var both = first.strip() + leftUnbound + "\n--- isx-trust ran; the prime's second run ---\n" + second;
        return GuestProvisioning.untrustedCertificate(result)
                ? new PrimeRun(false, command, both.strip() + "\n--- isx ---\n" + UNTRUSTED_AFTER_BIND, STILL_UNTRUSTED, true, true, false).exitedWith(result.exitCode())
                // The label is the second run's last line, from the log it ends, scrubbed whole (#1893 review)
                : PrimeRun.failed(command, both, second.isBlank() ? "" : lastNonEmptyLine(both).text(), true)
                        .exitedWith(result.exitCode());
    }

    /** Run a repo's prime commands in turn, stopping at the first that fails. Returns true on
     *  success; on failure records it in {@code states[idx]} and returns false. */
    private boolean primeOne(Container container, ImageDef.RepoEntry repo,
                             AtomicReferenceArray<StepProgress> states, int idx) {
        try {
            var run = runPrime(container, repo, () -> states.set(idx,
                    StepProgress.running("Binding new runtimes to the isx CA, priming again")));
            if (run.success()) return true;
            // Name the step and its command (#1742): the batch reports as "prepare", and
            // a repo's prime is the one step whose command the template, not isx, wrote.
            // The failure line shows a long or multi-line command shortened, so the reason
            // after it survives the terminal's width; the output shows it whole.
            var command = commandText(run.command()).text();
            var failed = "prime `" + shortCommand(command) + "` failed";
            // StepProgress scrubs the command itself, from the text the template wrote
            states.set(idx, StepProgress.failed("prime", run.command(),
                    run.label().isBlank() ? failed : failed + ": " + run.label(), run.output()).ofTemplateCommand(run.ownFailure()));
            return false;
        } catch (Exception | Error e) {
            // An Error too: the build log's hook runs on this path once the prime has succeeded (#2380)
            states.set(idx, StepProgress.failed("prime", null, "prime failed: " + failureText(e), null));
            return false;
        }
    }

    /**
     * What a worker met, for its failure line: an exception's message, or its class when it has
     * none; an {@link Error}'s class and message, since its message alone ("Java heap space") does
     * not say what happened.
     */
    static String failureText(Throwable e) {
        var message = e.getMessage();
        var why = e instanceof Error ? e.toString()
                : message == null || message.isBlank() ? e.getClass().getName() : message;
        return why.replace('\r', ' ');
    }

    /**
     * A prime command as text, its lines and tabs kept: a template wrote it, so a carriage return
     * shows as a space rather than drawing over what the line names before it, and escapes go as
     * they do from a guest's output. It is scrubbed before and after it is shown, as what it
     * printed is: a control byte shown as a space can end a credential's shape early (#1886).
     */
    static ScrubbedText commandText(String command) {
        return SecretRedactor.scrubGuest(commandSource(command));
    }

    /**
     * A prime command before it is shown, for the scrub of {@link #commandText}. A carriage return,
     * form feed or vertical tab becomes another control that shows as a space but, unlike one, does
     * not end a credential's shape in the raw scrub: a shell keeps each inside the word it splits,
     * while the scrub's patterns read all three as whitespace.
     */
    static String commandSource(String command) {
        return SHELL_KEPT_WHITESPACE.matcher(command.strip()).replaceAll("\u0001");
    }

    private static final java.util.regex.Pattern SHELL_KEPT_WHITESPACE = java.util.regex.Pattern.compile("[\\r\\x0B\\f]");

    /** {@code command} as a shell shows it: {@code $ } before it, {@code > } before each line it continues on. */
    static String prompted(String command) {
        return "$ " + command.strip().replace("\n", "\n> ");
    }

    /** A prime command's first line, cut to {@value #SHORT_COMMAND} characters, whole ones. */
    static String shortCommand(String command) {
        var lines = command.strip().split("\n", 2);
        var first = lines[0].strip();
        return first.codePointCount(0, first.length()) > SHORT_COMMAND
                ? first.substring(0, first.offsetByCodePoints(0, SHORT_COMMAND - 1)) + "…"
                : lines.length > 1 ? first + " …" : first;
    }

    private static final int SHORT_COMMAND = 40;

    private static void assertNoStepFailures(List<ImageDef.RepoEntry> repos,
                                             AtomicReferenceArray<StepProgress> states, String verb) {
        var errors = new ArrayList<String>();
        var output = new StringBuilder();
        // One repository that failed for isx's or the host's reason, and a change to the template is not enough
        boolean allOfTemplateCommands = true;
        for (int i = 0; i < repos.size(); i++) {
            var progress = states.get(i);
            // Require an explicit DONE: a step left RUNNING or unset (e.g. a task that
            // returned without recording a result) is a failure, not a silent success.
            if (progress != null && progress.state() == StepState.DONE) continue;

            var name = repoDisplayName(repos.get(i));
            var detail = progress == null || progress.detail() == null || progress.detail().isEmpty()
                    ? verb + " failed" : progress.detail();
            errors.add(name + ": " + detail);
            // The whole log: the output kept below is its last lines, which a long stack trace can fill
            allOfTemplateCommands &= progress != null && progress.templateCommandFailed()
                    && (progress.log() == null || !WorkshopFailure.namesHostFault(progress.log().text()));

            // Collect the full captured output for the failure report and print it
            // to stderr. Done here, after the animated batch, to avoid interleaving
            // multi-line logs with the live progress display.
            if (progress != null && (progress.command() != null || progress.log() != null && !progress.log().isBlank())) {
                var step = progress.step() != null ? progress.step() : verb;
                var header = "─── " + step + " output: " + name + " ───";
                var footer = "─── end " + step + " output: " + name + " ───";
                // The command leads the output, and the report keeps it however long that is.
                var command = progress.command() == null ? "" : prompted(progress.command().text()) + "\n";
                var log = progress.log();
                // The command's start, then the end of its log as a guest's lines, under one warning;
                // the report keeps more.
                var shownLines = new ArrayList<TerminalText>();
                for (var commandLine : firstOf(command.strip().lines().toList())) shownLines.add(line(commandLine));
                shownLines.addAll(List.of(TerminalText.lastOf(TerminalText.guestLines(log))));
                BuildOutput.warn(format("%s output: %s", line(step), line(name)), shownLines.toArray(TerminalText[]::new));
                output.append(header).append('\n');
                output.append((command + log.lastLines(100).text()).strip()).append('\n');
                output.append(footer).append("\n\n");
            }
        }
        if (!errors.isEmpty()) {
            throw new IncusException("Failed to " + verb + " " + errors.size()
                    + (errors.size() == 1 ? " repository" : " repositories") + ":\n  " + String.join("\n  ", errors))
                    .withStepOutput(output.toString()).withTemplateCommandFailed(allOfTemplateCommands);
        }
    }

    /** How many lines of a failed prime's command its warning shows: the report keeps it whole. */
    private static final int SHOWN_COMMAND_LINES = 10;

    /** The first {@link #SHOWN_COMMAND_LINES} of {@code lines}, then a line saying how many more there are. */
    private static List<String> firstOf(List<String> lines) {
        // One line more is shown whole: the marker would take its place and save nothing
        if (lines.size() <= SHOWN_COMMAND_LINES + 1) return lines;
        var kept = new ArrayList<>(lines.subList(0, SHOWN_COMMAND_LINES));
        kept.add("(" + (lines.size() - SHOWN_COMMAND_LINES) + " more lines of the command not shown)");
        return kept;
    }

    /**
     * Off an ANSI terminal, how one repository's preparation ended, as it ends: a step when it is
     * ready, a warning, with why, when it failed; why the batch failed is reported once it is over.
     */
    private static void reportPlain(Output.Group reposGroup, String label, StepProgress progress) {
        if (progress != null && progress.state() == StepState.DONE) {
            reposGroup.step(progress.note() != null && !progress.note().isEmpty()
                    ? format("Ready %s (%s)", line(label), line(progress.note())) : format("Ready %s", line(label)));
        } else {
            BuildOutput.warn(progress == null || progress.detail() == null || progress.detail().isEmpty()
                    ? format("Preparing %s failed", line(label))
                    : format("Preparing %s failed: %s", line(label), line(progress.detail())));
        }
    }

    /** A repository's label, as text: a template, project-local included, decides its URL (#1610). */
    private static String repoDisplayName(ImageDef.RepoEntry repo) {
        var name = repo.sourceName();
        return OutputFormat.oneLine(name.isEmpty() ? java.util.Objects.requireNonNullElse(repo.sourceDescription(), "") : name);
    }

    /**
     * Extract a concise error line from a failed git exec, from both streams scrubbed together as
     * its log is: alone, a key's body on stderr has no BEGIN header when stdout printed it, and the
     * host-reference fallback note has no log to take its line from (#1893 review).
     */
    static String gitError(IncusClient.ExecResult result) {
        return firstGitError(combinedOutput(result));
    }

    /**
     * First fatal:/error: line from git output, else the last non-empty line, as the build log
     * saves it: from the whole output scrubbed as printed and as shown, as the step's log is, so
     * the line quoted in the failure message keeps no secret its log redacts (#1890).
     */
    static String firstGitError(String text) {
        if (text == null || text.isEmpty()) return "";
        String lastNonEmpty = "";
        for (var line : SecretRedactor.scrubGuest(text).text().split("\n")) {
            var trimmed = line.strip();
            if (trimmed.isEmpty()) continue;
            if (trimmed.startsWith("fatal:") || trimmed.startsWith("error:")) return trimmed;
            lastNonEmpty = trimmed;
        }
        return lastNonEmpty;
    }

    /**
     * Shell that waits until {@code path} is a mount point, exiting {@link Container#WAIT_TIMED_OUT} after
     * {@link #MOUNT_WAIT_SECONDS}. A VM's incus-agent mounts a hot-plugged share some time after
     * Incus has added the device, so a clone started at once found an empty directory (#1233); a
     * container's disk is mounted by the add, so there the loop ends at its first check. Run in the
     * clone's own exec, it costs no request.
     */
    static String awaitMount(String path) {
        return awaitMount(path, MOUNT_WAIT_SECONDS);
    }

    /** As above, with its limit given; a guest without {@code mountpoint} cannot be waited on,
     *  so it is not: the clone runs at once, as it always did. */
    static String awaitMount(String path, int seconds) {
        return "{ ! command -v mountpoint >/dev/null 2>&1 || "
                + Container.waitUntil("mountpoint -q", path, seconds) + "; }";
    }

    /** Exit status of {@link #freshDestination} when the clone's destination already exists. */
    static final int DESTINATION_EXISTS_EXIT = 3;

    /** Fails with {@link #DESTINATION_EXISTS_EXIT} when {@code path} exists and is not an empty
     *  directory (which git clones into), so a failed clone's cleanup never removes a checkout it
     *  did not create. */
    static String freshDestination(String path) {
        var p = shellQuote(path);
        return "{ [ ! -e " + p + " ] || { [ -d " + p + " ] && [ -z \"$(ls -A " + p + ")\" ]; } || { echo " + shellQuote("fatal: destination path '" + path
                + "' already exists") + " >&2; exit " + DESTINATION_EXISTS_EXIT + "; }; }";
    }

    /**
     * A clone from the remote itself, in one login shell. A full clone then widens its refspec
     * to every branch, tag pins included, so a later fetch sees them; a shallow one keeps its
     * narrow refspec, so a later fetch won't pull other histories.
     */
    static String networkCloneCommand(ImageDef.RepoEntry repo) {
        var clone = buildCloneCommand(repo, null);
        if (repo.getDepth() != null) return clone;
        return clone + " && git -C " + shellQuote(expandHome(repo.getPath())) + " remote set-branches origin '*'";
    }

    private static String buildCloneCommand(ImageDef.RepoEntry repo, String referencePath) {
        var cmd = new StringBuilder("git clone");
        if (referencePath != null) {
            // Only shallow clones use a raw host reference. Full clones use preparedCloneCommand.
            cmd.append(" --no-local --depth ").append(repo.getDepth());
        } else {
            if (repo.getDepth() != null) cmd.append(" --single-branch");
            if (repo.getDepth() != null) cmd.append(" --depth ").append(repo.getDepth());
            if (repo.hasBranch()) {
                cmd.append(" --branch ").append(shellQuote(repo.getBranch()));
            }
        }
        cmd.append(" -- ").append(shellQuote(referencePath != null ? referencePath : repo.getUrl()));
        var path = shellQuote(expandHome(repo.getPath()));
        cmd.append(" ").append(path);
        return cmd.toString();
    }

    /** Copy an already selected store; verify the independent bytes before any prime can run. */
    static String preparedCloneCommand(ImageDef.RepoEntry repo, RepoReference ref) {
        var path = shellQuote(expandHome(repo.getPath()));
        // An unshifted macOS mount shows the snapshot owned by an unmapped uid, which Git refuses (#1590).
        // Trust only this snapshot, only for this clone: -c keeps the exception out of the template.
        var command = new StringBuilder("git -c ").append(shellQuote("safe.directory=" + ref.containerPath()))
                .append(" clone --no-hardlinks");
        if (repo.hasBranch()) command.append(" --branch ").append(shellQuote(repo.getBranch()));
        command.append(" -- ").append(shellQuote(ref.containerPath())).append(' ').append(path)
                .append(repo.isHostSource() ? "" : " && git -C " + path + " remote set-url origin " + shellQuote(repo.getUrl()))
                .append(" && { g=$(git -C ").append(path).append(" rev-parse --absolute-git-dir) && ")
                .append("[ ! -e \"$g/objects/info/alternates\" ] && ")
                .append("{ [ \"$(find \"$g/objects\" -type f | wc -l)\" -eq ")
                .append(ref.prepared().checksums().size()).append(" ] || { echo 'fatal: prepared Git object inventory changed' >&2; false; }; } && (cd \"$g\" && ");
        if (ref.prepared().checksums().isEmpty()) command.append("true");
        else {
            var checksums = new StringBuilder();
            ref.prepared().checksums().entrySet().stream().sorted(java.util.Map.Entry.comparingByKey())
                    .forEach(e -> checksums.append(e.getValue()).append("  ").append(e.getKey()).append('\n'));
            // BSD sha256sum requires an explicit input file: '-' reads the piped manifest.
            command.append("printf '%s' ").append(shellQuote(checksums.toString()))
                    .append(" | { if command -v sha256sum >/dev/null 2>&1; then sha256sum -c -;")
                    .append(" else shasum -a 256 -c -; fi; } >/dev/null")
                    .append(" || { echo 'fatal: prepared Git pack checksum failed' >&2; false; }");
        }
        command.append("); }");
        if (repo.hasBranch() && !repo.isHostSource()) {
            // The snapshot's HEAD is the pinned ref, which need not be the remote's default branch: name none
            // rather than a wrong one. A later fetch brings every other branch, as the refspec stays broad.
            command.append(" && { ! git -C ").append(path).append(" symbolic-ref -q refs/remotes/origin/HEAD >/dev/null")
                    .append(" || git -C ").append(path).append(" symbolic-ref --delete refs/remotes/origin/HEAD; }");
        }
        if (repo.isHostSource()) {
            // Preserve every exported branch as a local branch before removing the temporary origin.
            // No remote points at the host mount or at its corporate upstream in the finished guest.
            // One update-ref reads every branch's two refs. The host still holds these tips, so refs/isx/host/
            // keeps them and overview excludes them from the unpushed count (#2273).
            // One logical line: each line ending in a backslash joins the next.
            command.append(" && ").append("""
                    { refs=$(%1$s for-each-ref --format='%%(refname:lstrip=3) %%(objectname)' refs/remotes/origin/) \
                    && printf '%%s\\n' "$refs" | while IFS=' ' read -r branch oid; do \
                    [ -z "$branch" ] || [ "$branch" = HEAD ] && continue; \
                    printf 'update refs/heads/%%s %%s\\nupdate refs/isx/host/%%s %%s\\n' "$branch" "$oid" "$branch" "$oid"; \
                    done | %1$s update-ref --stdin; } && %1$s remote remove origin""".formatted("git -C " + path));
        }
        return command.toString();
    }

    /**
     * After a shallow clone from a host reference: point origin at the real remote, narrow its
     * refspec to the configured branch (else the remote's default), fetch that branch at the
     * repo's depth and check it out, then keep only the refs a shallow network clone would have.
     * Commits the reference already has do not travel again.
     */
    private static String shallowFixupCommand(ImageDef.RepoEntry repo) {
        var git = "git -C " + shellQuote(expandHome(repo.getPath()));
        return git + " remote set-url origin " + shellQuote(repo.getUrl())
                // The clone copied the host branch's tags too; a tag on unpushed work would keep it.
                // The fetch below follows the remote's own, as a network clone does.
                + " && " + deleteRefs(git, "refs/tags", "")
                + " && " + resolveBranch(repo, "$(" + git + " ls-remote --symref origin HEAD"
                        + " | sed -n 's|^ref: refs/heads/\\([^[:space:]]*\\)[[:space:]]*HEAD$|\\1|p')")
                + " && [ -n \"$b\" ]"
                // k is the branch, else empty for a tag (#1350): a configured name origin has no branch
                // of (ls-remote exit 2; any other failure is the remote's), which keeps only its own refspec.
                + (repo.hasBranch()
                        ? " && { k=\"$b\"; " + git + " ls-remote --quiet --exit-code origin \"refs/heads/$b\" >/dev/null"
                                + " || { [ $? = 2 ] && k=; }; }"
                        : " && k=\"$b\"")
                + " && if [ -n \"$k\" ]; then " + git + " remote set-branches origin \"$b\";"
                + " else " + git + " config remote.origin.fetch " + TAG_REFSPEC + "; fi"
                + (repo.hasBranch()
                        ? " && " + namingBranchOrTag(git + NO_AUTO_GC + " fetch --quiet --depth " + repo.getDepth() + " origin")
                                + " && " + checkoutBranchOrTag(git, "[ -n \"$k\" ]")
                        : " && " + git + NO_AUTO_GC + " fetch --quiet --depth " + repo.getDepth() + " origin"
                                + " && " + checkoutTracking(git))
                // Drop what the clone took over from the host checkout (its own branch, which may
                // hold unpushed work, and its origin/HEAD), leaving the refs a network clone has
                // (for a tag, no branch at all: an empty k matches no ref),
                + " && { " + git + " remote set-head origin -d >/dev/null 2>&1; true; }"
                + " && " + deleteOtherBranches(git)
                + " && " + deleteRefs(git, "refs/remotes", " | grep -vxF \"delete refs/remotes/origin/$k\"")
                + (repo.hasBranch() ? "" : " && " + git + " remote set-head origin \"$b\"")
                // and the objects only those refs reached.
                + " && " + stripUnreachableObjects(git);
    }

    /**
     * Shell deleting the refs under {@code namespaces}, but those {@code keep} (a pipe stage, or
     * empty) filters out of its {@code delete <ref>} lines. They are listed first, so a failing
     * for-each-ref fails the command instead of leaving every ref in place; not pipefail, which
     * would also fail on a {@code keep} grep that filtered out every line.
     */
    private static String deleteRefs(String git, String namespaces, String keep) {
        return "d=$(" + git + " for-each-ref --format='delete %(refname)' " + namespaces + ")"
                + " && { [ -z \"$d\" ] || printf '%s\\n' \"$d\"" + keep + " | " + git + " update-ref --stdin; }";
    }

    /**
     * Shell deleting every local branch but the one HEAD is on (all of them when it is detached)
     * with {@code branch -D}, which also drops their config sections: a host checkout's branch
     * name can say what it was working on. Listed first, as in {@link #deleteRefs}.
     */
    private static String deleteOtherBranches(String git) {
        return "l=$(" + git + " for-each-ref --format='%(if)%(HEAD)%(then)%(else)%(refname:strip=2)%(end)' refs/heads)"
                + " && { [ -z \"$l\" ] || " + git + " branch -q -D -- $l; }";
    }

    /**
     * Shell leaving in a clone's object store only what its refs reach, as a network clone has
     * (#1362). A clone from a host checkout copies the host's whole store: its unpushed commits,
     * stash and once-staged blobs, its commit-graph naming them, and any stray file there (a
     * {@code tmp_pack_*} an interrupted fetch left), and its branches' values in packed-refs,
     * shadowed by origin's but still naming its commits. Run it last, once the refs are a network
     * clone's: it keeps whatever they reach. It writes one pack of those objects into a new
     * store and swaps it in, so nothing copied survives, then fails unless that store is the one
     * pack, holding exactly as many objects as the refs reach, and every shallow boundary is in
     * it; the caller then falls back to a network clone. A store with alternates or promisor
     * packs, which no pack of its own makes whole, is refused.
     */
    static String stripUnreachableObjects(String git) {
        return "g=$(" + git + " rev-parse --absolute-git-dir) && o=\"$g/objects\" && n=\"$g/objects.strip\""
                + " && [ ! -e \"$o/info/alternates\" ] && ! { ls -d \"$o\"/pack/*.promisor 2>/dev/null | grep -q .; }"
                + " && " + git + " reflog expire --expire=now --all"
                // packed-refs keeps what a loose ref shadows: the host's main, ahead of origin's.
                + " && " + git + " pack-refs --all"
                // prune drops the shallow boundaries the refs no longer reach, the host's among them.
                + " && { [ ! -e \"$g/shallow\" ] || " + git + " prune --expire=now; }"
                + " && rm -rf \"$n\" && mkdir -p \"$n/pack\""
                + " && " + git + " pack-objects --all --reflog --indexed-objects --delta-base-offset -q \"$n/pack/pack\" </dev/null >/dev/null"
                + " && rm -rf \"$o\" && mv \"$n\" \"$o\""
                + " && [ \"$(ls -A \"$o\")\" = pack ] && [ \"$(ls -A \"$o/pack\" | sed 's/\\.[a-z]*$//' | sort -u | sed -n '$=')\" = 1 ]"
                + " && c=$(" + git + " count-objects -v) && r=$(" + git + " rev-list --objects --all --reflog --indexed-objects --count)"
                + " && [ \"$(printf '%s\\n' \"$c\" | sed -n 's/^in-pack: //p')\" = \"$r\" ]"
                + " && { [ ! -e \"$g/shallow\" ] || { s=$(" + git + " cat-file --batch-check < \"$g/shallow\")"
                + " && ! printf '%s\\n' \"$s\" | grep -q ' missing$'; }; }";
    }

    /** Between {@code git} and its command: no automatic gc, which would write objects behind the strip. */
    private static final String NO_AUTO_GC = " -c gc.auto=0 -c maintenance.auto=false";

    /** Shell setting {@code b} to the repo's configured branch, else to {@code remoteDefault}'s output. */
    private static String resolveBranch(ImageDef.RepoEntry repo, String remoteDefault) {
        return "b=" + (repo.hasBranch() ? shellQuote(repo.getBranch()) : remoteDefault);
    }

    /** The refspec of tag {@code $b} alone, as {@code clone --single-branch --branch <tag>} sets it. */
    private static final String TAG_REFSPEC = "\"+refs/tags/$b:refs/tags/$b\"";

    /** The error for a configured name that is neither a branch nor a tag of origin's. */
    private static final String NO_BRANCH_OR_TAG = "fatal: origin has no branch or tag '$b'";

    /** Check out branch {@code $b} tracking origin's. */
    private static String checkoutTracking(String git) {
        return git + " checkout -B \"$b\" --track \"origin/$b\"";
    }

    /**
     * Check out a configured {@code $b} as {@code clone --branch} does: a branch tracking origin's
     * when {@code isBranch} succeeds, else the tag detached.
     */
    private static String checkoutBranchOrTag(String git, String isBranch) {
        return "if " + isBranch + "; then " + checkoutTracking(git) + ";"
                + " else " + git + " checkout -q --detach \"refs/tags/$b\"; fi";
    }

    /**
     * Runs {@code fetch}, a fetch of {@code $b} as a branch or a tag; when the remote has no such ref
     * its error names both, rather than only the tag a misspelt branch was last tried as (git's
     * message is matched in the C locale).
     */
    private static String namingBranchOrTag(String fetch) {
        return "{ e=$(LC_ALL=C " + fetch + " 2>&1) || { case \"$e\" in"
                + " *\"couldn't find remote ref\"*) echo \"" + NO_BRANCH_OR_TAG + "\" >&2 ;;"
                + " *) printf '%s\\n' \"$e\" >&2 ;; esac; false; }; }";
    }

    /** The host checkout {@code cloneUrl} can clone from, decided on the host alone: a planned
     *  reference, a skipped one saying why there is none, or null where none is configured.
     *  The checkout only lends objects, so a lookup that fails drops the checkout, never the
     *  preparation from the remote; the planned reference's skip reason then says why. */
    RepoReference planReference(String cloneUrl, SpawnConfig config) {
        try {
            if (!GitPreparation.isRemoteUrl(cloneUrl)) return RepoReference.skipped("host preparation requires a network Git remote");
            var repoName = GitRemoteUtils.repoNameFromUrl(cloneUrl);
            if (repoName.isEmpty()) return null;

            java.nio.file.Path hostPath;
            String checkoutProblem = null;
            try {
                hostPath = GitRemoteUtils.resolveHostRepoPath(repoName, cloneUrl, config);
                if (hostPath != null && (!Files.isDirectory(hostPath) || !GitRemoteUtils.isGitRepo(hostPath)
                        || !GitRemoteUtils.anyRemoteMatches(hostPath, cloneUrl))) {
                    hostPath = null;
                }
            } catch (Exception e) {
                hostPath = null;
                checkoutProblem = "host checkout not used: " + (e.getMessage() != null ? e.getMessage() : e.toString());
            }

            return new RepoReference(GitRemoteUtils.referenceDeviceName(repoName, cloneUrl),
                    GitRemoteUtils.referenceContainerPath(repoName, cloneUrl),
                    hostPath == null ? null : HostResourceSetup.translateForVm(hostPath.toString()), checkoutProblem,
                    new GitPreparation.Request(cloneUrl, null, hostPath), null);
        } catch (Exception e) {
            return RepoReference.skipped("could not plan Git preparation: " + e.getMessage());
        }
    }
}
