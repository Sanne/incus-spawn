package dev.incusspawn.tui;

import dev.incusspawn.command.InstanceListing;
import dev.incusspawn.command.BaseCommand;
import dev.incusspawn.command.BuildCommand;
import dev.incusspawn.command.MissingDefinition;
import dev.incusspawn.Platform;
import dev.incusspawn.Warnings;
import dev.incusspawn.config.BuildSource;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.TemplateLock;
import dev.incusspawn.proxy.ProxyHealthCheck;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.util.UiThread;
import dev.incusspawn.vm.VmManager;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import static dev.incusspawn.tui.DiskUsageModel.fillMissingReferenced;
import static dev.incusspawn.tui.DiskUsageModel.hasSuspiciousStamps;
import static dev.incusspawn.tui.DiskUsageModel.unstampedBuiltTemplates;
import static dev.incusspawn.tui.DiskUsageModel.nearestStampedAncestorRfer;
import static dev.incusspawn.tui.DiskUsageModel.referencedDelta;
import static dev.incusspawn.tui.DiskUsageModel.stampedSizes;
import static dev.incusspawn.tui.DiskUsageModel.sharedBaseBytes;
import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.lines;
import dev.incusspawn.command.InstanceListing.InstanceInfo;
import dev.incusspawn.command.InstanceListing.TemplateInfo;

/**
 * Loads what the TUI shows: the Incus listing merged with the template definitions, the disk
 * model and its accounting checks, the pool gauge, and the proxy and appliance status. It writes
 * the rows into {@link Tui}, which draws them and keeps the selection; the bookkeeping only the
 * loading needs (stamps, accounting, the pool it measures) is its own.
 */
final class ListingLoader {

    private final Tui tui;

    ListingLoader(Tui tui) {
        this.tui = tui;
    }

    // Live rfer values backfilled in memory by the last full reload; re-applied by light
    // refreshes, which don't probe, so an unstamped template keeps its figure between them.
    private java.util.Map<String, Long> backfilledReferenced = java.util.Map.of();

    // Which unstamped templates the backfill has measured and saved, so each costs that once
    private final ReferencedBackfill referencedBackfill = new ReferencedBackfill();

    /** Per built template, the file its build stamped, and the stamp it was read from. */
    private Map<String, StampedFile> templatesBuiltFrom = Map.of();

    /** Per stored-source template (no definition on disk), its parsed build stamp cached across live refreshes. */
    private Map<String, StampedFile> storedBuiltSources = Map.of();

    /** A template's build stamp and the file it names; the whole stamp is parsed only when asked for. */
    private static final class StampedFile {
        private final String stamp;
        private final String file;
        private BuildSource parsed;
        private boolean isParsed;

        StampedFile(String stamp, String file) {
            this.stamp = stamp;
            this.file = file;
        }

        String stamp() { return stamp; }
        String file() { return file; }

        BuildSource buildSource() {
            // Also remembers a stamp that does not parse, so the view does not retry it every frame
            if (!isParsed) {
                parsed = BuildSource.fromJson(stamp);
                isParsed = true;
            }
            return parsed;
        }
    }

    // Resolved once and cached: the pool name is constant for a TUI session, so we
    // avoid re-probing the storage-pool list (an extra HTTP call) on every reload.
    String usagePoolName;

    // Whether the resolved pool is the CoW (btrfs/zfs) pool. Only then do per-row usage
    // figures mean "exclusive bytes" and the shared base fold below make sense.
    private boolean usagePoolIsCow;

    // Whether the resolved pool is specifically btrfs. Only btrfs exposes per-subvolume referenced
    // (rfer) accounting, so the referenced-delta model is gated on this (see canUseReferencedModel).
    private boolean usagePoolIsBtrfs;

    // The kernel's view of the btrfs pool's qgroup accounting, refreshed each reload (cheap: a sysfs
    // read, or one agent round trip on macOS). While it reads `untrusted()` every size the pool
    // reports — stamped or live, rfer or exclusive — is frozen at some stale value, so no stamp is
    // backfilled and no base weight folded from it; the reload's read also kicks off the
    // background repair. Null only when there is no btrfs pool to ask about (non-btrfs pool, or the
    // pool name isn't resolved yet); a status that simply couldn't be read is a non-null UNAVAILABLE.
    // Both cases are treated as trusted, so sizes are taken at face value as before the check existed.
    private dev.incusspawn.incus.BtrfsUsage.QgroupStatus qgroupStatus;

    // True from the moment inconsistent accounting is seen until it reads consistent again — the
    // transition is what triggers a one-off re-validation of the stamps (revalidateStampsIfNeeded),
    // since any stamp recorded while the counters were frozen is wrong. Deliberately latched across
    // a spell of unreadable status (a flaky agent): we still don't know the repair landed, so the
    // eventual consistent read must still trigger revalidation. It does NOT keep driving the fast
    // poll cadence though — see beginReload.
    private boolean accountingRepairPending;

    // Set again off the UI thread when a revalidation could not settle the stamps
    private final java.util.concurrent.atomic.AtomicBoolean stampsSuspect =
            new java.util.concurrent.atomic.AtomicBoolean();

    /** Runs a stamp revalidation off the UI thread; tests swap this to run it when they choose. */
    java.util.function.Consumer<Runnable> revalidationRunner =
            task -> Thread.ofVirtual().name("tui-stamp-revalidation").start(task);

    /** What a pool's name gives the backfill and the revalidation to work on; tests swap it. */
    java.util.function.Function<String, ReferencedBackfill.Pool> accountingPool = this::accountingPool;

    // The "a derived template's stamp equals its parent's" heuristic runs at most once per session:
    // it's how a pool poisoned before this check existed gets healed, but a live probe that comes
    // back identical must not be repeated every refresh.
    private boolean poisonHeuristicSpent;

    private boolean accountingWarningShown;

    // Reloads can come ~1/s during activity, and on macOS the status read is an agent round trip
    // (up to the client's 5s watchdog if the agent is wedged) — so re-read it on a cadence, not
    // per reload: quickly while a repair is pending (to notice the flag clearing), rarely otherwise.
    private long accountingCheckMs;

    private static final long ACCOUNTING_CHECK_INTERVAL_MS = 30_000;

    private static final long ACCOUNTING_REPAIR_POLL_MS = 2_000;

    // Set true once we've shown the low-space warning for the current session,
    // so the reminder doesn't clobber every other status message on each refresh.
    private boolean storageWarningShown;

    private boolean vmRestartFirstLoad = true;

    // Defer the first proxy health check so the TUI renders immediately instead of
    // stalling up to 500ms on the connect timeout when the proxy isn't running.
    private static final long PROXY_AUTH_INITIAL_DEFER_MS = 500;

    private long proxyAuthCheckMs = System.currentTimeMillis()
            - Tui.PROXY_AUTH_CHECK_INTERVAL_MS + PROXY_AUTH_INITIAL_DEFER_MS;

    /**
     * Reload all data from Incus and image definitions, on the calling thread: the first entry
     * of a session, and every re-entry after a shell, which have nothing on screen to keep live.
     * Populates both the template panel (from ImageDef + Incus state) and the instance panel
     * (non-template instances only).
     */
    void reloadData() {
        applyReload(readReload(beginReload()));
    }

    /**
     * What a full reload's read needs from the UI thread, taken when it starts: the pool once
     * resolved, and whether the accounting status is due a read.
     */
    record ReloadRequest(long generation, String pool, boolean poolIsCow, boolean poolIsBtrfs,
                         boolean accountingDue) {}

    /**
     * What a full reload read off the UI thread: the definitions, config.yaml, the listing, the pool and,
     * when it was due, the accounting status. {@code error} is the Incus failure that left the
     * rest unread.
     */
    record ReloadRead(ReloadRequest request,
                      dev.incusspawn.config.LayeredDefinitions<dev.incusspawn.config.ImageDef> layers,
                      dev.incusspawn.tool.ToolDefLoader.Snapshot tools,
                      dev.incusspawn.config.SpawnConfig config,
                      List<InstanceInfo> instances, String pool, boolean poolIsCow, boolean poolIsBtrfs,
                      IncusClient.PoolUsage usage, dev.incusspawn.incus.BtrfsUsage.QgroupStatus qgroup,
                      long qgroupReadMs, RuntimeException error) {}

    /**
     * Start a full reload, on the UI thread. It satisfies every refresh request raised before it,
     * and drops any light refresh already in flight, whose listing it replaces.
     */
    ReloadRequest beginReload() {
        // Requests raised while it runs (events arriving mid-reload) set the flag again and still get served.
        // Start follow-ups stay scheduled: they exist for an IPv4 that appears after this read.
        tui.liveRefreshRequested.set(false);
        tui.needsRefresh.set(false);
        tui.dataGeneration++;
        tui.fullReloadGeneration = tui.dataGeneration;
        // Poll fast only while a repair is pending AND the last read actually told us something.
        // If the status has become unreadable (a wedged agent on macOS, each read costing up to its
        // 5s watchdog), polling every 2s buys nothing and just hammers a failing channel — so back
        // off to the normal cadence until it answers again.
        boolean canObserveRepair = accountingRepairPending && qgroupStatus != null && qgroupStatus.available();
        long interval = canObserveRepair ? ACCOUNTING_REPAIR_POLL_MS : ACCOUNTING_CHECK_INTERVAL_MS;
        boolean accountingDue = qgroupStatus == null || System.currentTimeMillis() - accountingCheckMs >= interval;
        return new ReloadRequest(tui.dataGeneration, usagePoolName, usagePoolIsCow, usagePoolIsBtrfs, accountingDue);
    }

    /**
     * The reads of a full reload, safe off the UI thread: they touch no state the TUI draws.
     * Definition warnings go to the TUI's own log, whichever output is bound when they are found.
     */
    ReloadRead readReload(ReloadRequest request) {
        // The instance listing (GET /1.0/instances?recursion=2) is the heaviest single call.
        // Run it in the background while this thread reads the definitions and probes the pool.
        var instancesFuture = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> clearStalePendingOps(collectEntries()));
        // Through Warnings rather than straight into the log: each reload finds the same
        // problems again, and Warnings reports a message once until the user presses 'r'.
        var drawing = tui.drawing;
        var layers = dev.incusspawn.config.ImageDef.loadLayers(message -> Warnings.warn(drawing, lines(message)));
        // Re-read tool defs from disk off the UI thread alongside the image defs, so edited tool YAML
        // is reflected without reading config.yaml or scanning directories on the UI thread.
        var tools = tui.toolDefLoader.readFresh(w -> Warnings.warn(drawing, lines(w)));
        // The template rows' tool fingerprints depend on its feature switches
        var config = dev.incusspawn.config.SpawnConfig.load();

        var pool = request.pool();
        boolean poolIsCow = request.poolIsCow();
        boolean poolIsBtrfs = request.poolIsBtrfs();
        IncusClient.PoolUsage usage = null;
        try {
            if (pool == null) {
                var probe = tui.incus.probeCowPool();
                var cow = probe.poolName();
                pool = cow != null ? cow : tui.incus.findUsablePool();
                poolIsCow = cow != null;
                poolIsBtrfs = probe.isBtrfs();
            }
            if (pool != null) usage = tui.incus.getPoolUsageBytes(pool);
        } catch (Exception e) {
            // The gauge goes blank; the pool is probed again by the next reload
        }

        List<InstanceInfo> instances;
        try {
            instances = instancesFuture.join();
        } catch (java.util.concurrent.CompletionException e) {
            var cause = e.getCause();
            if (cause instanceof Error err) throw err;
            if (cause instanceof RuntimeException re) {
                return new ReloadRead(request, layers, tools, config, null, pool, poolIsCow, poolIsBtrfs, usage, null, 0, re);
            }
            throw new RuntimeException(cause);
        }

        // Its repair, a background `btrfs quota rescan`, is throttled inside BtrfsUsage
        dev.incusspawn.incus.BtrfsUsage.QgroupStatus qgroup = null;
        long qgroupReadMs = 0;
        if (poolIsBtrfs && pool != null && request.accountingDue()) {
            qgroupReadMs = System.currentTimeMillis();
            qgroup = dev.incusspawn.incus.BtrfsUsage.repairIfInconsistent(pool);
        }
        return new ReloadRead(request, layers, tools, config, instances, pool, poolIsCow, poolIsBtrfs, usage, qgroup, qgroupReadMs, null);
    }

    /**
     * Put what a full reload read on screen, on the UI thread: the definitions, the merged rows and
     * the disk model. Throws the Incus failure that left the listing unread, after the definitions
     * are in.
     */
    void applyReload(ReloadRead read) {
        tui.lastDataLoadMs = System.currentTimeMillis();
        // Publish the freshly read tool defs atomically before addFallbacks() runs in mergeInstances(),
        // so an event handler never observes an empty cache and reads no tool file.
        tui.toolDefLoader.publish(read.tools());
        tui.definitionsConfig = read.config();
        tui.imageLayers = read.layers();
        tui.imageDefs = tui.imageLayers.defs();
        mergedFromStamps.clear();
        // Tool conflicts don't flow through image loadAll; surface them here too so
        // the TUI warns about duplicate tool names instead of only failing at build.
        for (var conflict : tui.toolDefLoader.conflicts()) {
            Warnings.warn(lines(conflict.shortMessage()));
        }

        usagePoolName = read.pool();
        usagePoolIsCow = read.poolIsCow();
        usagePoolIsBtrfs = read.poolIsBtrfs();
        applyPoolUsage(read.usage());
        if (read.error() != null) throw read.error();

        mergeInstances(read.instances());

        refreshHealth();
        applyAccountingStatus(read);
        applyDiskModel(true);
        tui.publishRows();
    }

    /**
     * Swap in the instance listing from a light refresh (see {@link #startLiveRefresh}). Unlike
     * {@link #reloadData()} it re-reads nothing from disk and runs no probes: the definitions
     * can't have changed because an instance did, and the accounting reads keep their cadence.
     */
    void applyLiveInstances(List<InstanceInfo> allInstances, IncusClient.PoolUsage usage) {
        tui.lastDataLoadMs = System.currentTimeMillis();
        if (usage != null) applyPoolUsage(usage);
        mergeInstances(allInstances);
        applyDiskModel(false);
        tui.publishRows();
    }

    /**
     * Clear a pending-op marker no process holds the lock for: the process that set it crashed.
     * Returns the listing with those markers blanked, so the UI doesn't render stale indicators
     * until the next reload. Safe off the UI thread (lock files and Incus calls only).
     */
    List<InstanceInfo> clearStalePendingOps(List<InstanceInfo> allInstances) {
        var clearedInstances = new java.util.HashSet<String>();
        for (var inst : allInstances) {
            if (!inst.pendingOp().isEmpty()
                    && !tui.backgroundTasks.hasRunningTask(inst.name())
                    && !tui.lockManager.isHeldByOther(inst.name())) {
                try {
                    var cleanupLock = tui.lockManager.tryAcquire(inst.name(), "cleanup");
                    if (cleanupLock.isPresent()) {
                        try (var lock = cleanupLock.get()) {
                            tui.incus.clearPendingOperation(inst.name());
                            clearedInstances.add(inst.name());
                        }
                    }
                } catch (java.io.UncheckedIOException ignored) {}
            }
        }
        // Override pendingOp in allInstances for entries we just cleared,
        // so the UI doesn't render stale indicators until the next reload.
        if (!clearedInstances.isEmpty()) {
            allInstances = allInstances.stream()
                    .map(inst -> clearedInstances.contains(inst.name())
                            ? new InstanceInfo(inst.name(), inst.status(), inst.project(), inst.profile(),
                                    inst.created(), inst.runtime(), inst.parent(), inst.limitsCpu(),
                                    inst.limitsMemory(), inst.rootSize(), inst.ipv4(), inst.networkMode(),
                                    inst.architecture(), inst.buildVersion(), inst.definitionSha(),
                                    inst.type(), inst.buildSourceJson(), "", inst.defaultAction(),
                                    inst.diskUsage(), inst.referencedBytes(), inst.instanceMode(),
                                    inst.kvmEnabled(), inst.mcp(), inst.mcpCaller(), inst.metadata())
                            : inst)
                    .toList();
        }

        return allInstances;
    }

    /** The file a built template's build stamped, or null. */
    String builtFrom(String template) {
        var stamped = templatesBuiltFrom.get(template);
        return stamped == null ? null : stamped.file();
    }

    /**
     * The definitions this load of the TUI took from build stamps, which are no definitions: a
     * live refresh merges into the same map, and must not list them as loaded.
     */
    private final java.util.Set<String> mergedFromStamps = new java.util.HashSet<>();

    /** The definitions and tools a built template's build stamped, or null. */
    BuildSource buildSource(String template) {
        var stamped = templatesBuiltFrom.get(template);
        return stamped == null ? null : stamped.buildSource();
    }

    /** Merge the Incus listing with the image definitions into the two panels' entry lists. */
    // Package-private, with buildTemplateRowData and buildContextLine, for the wiring tests
    void mergeInstances(List<InstanceInfo> allInstances) {
        tui.listingMissedRefresh = false;
        var byName = new java.util.HashMap<String, InstanceInfo>(Math.max(16, allInstances.size() * 2));
        for (var inst : allInstances) {
            byName.put(inst.name(), inst);
        }

        // Build template panel data by merging ImageDef definitions with Incus state
        tui.templateEntries = new ArrayList<>();
        var templateNames = new java.util.HashSet<String>();
        var builtFrom = new java.util.HashMap<String, StampedFile>();
        for (var def : tui.imageDefs.values()) {
            var name = def.getName();
            // A stamp's definition an earlier merge added is no definition: its template is listed below
            if (mergedFromStamps.contains(name)) continue;
            // Find matching Incus instance
            var match = byName.get(name);
            if (match != null) {
                tui.templateEntries.add(new TemplateInfo(name, def.getDescription(),
                        match.created().isEmpty() ? "built" : match.created(), match.runtime(),
                        match.buildVersion(), match.definitionSha(), match.pendingOp(),
                        match.parent(), match.diskUsage(), match.referencedBytes(), match.instanceMode(), match.incusCreated(), match.rootPool()));
                templateNames.add(name);
                // A live refresh brings the same stamp again: parse it only when it changed
                var json = match.buildSourceJson();
                var previous = templatesBuiltFrom.get(name);
                builtFrom.put(name, previous != null && java.util.Objects.equals(json, previous.stamp())
                        ? previous : new StampedFile(json, BuildSource.sourceOf(json, name)));
            } else {
                tui.templateEntries.add(new TemplateInfo(name, def.getDescription(), "not built", "", "", "", "", "", -1, -1, ""));
            }
        }
        // Add templates with no loaded definition (#2057): built, still branchable, never rebuilt.
        // What is loaded leaves out the stamps' definitions an earlier merge of this load added.
        var loaded = new java.util.HashMap<String, dev.incusspawn.config.ImageDef>(tui.imageDefs);
        loaded.keySet().removeAll(mergedFromStamps);
        var storedNames = new java.util.HashSet<String>();
        var missing = new java.util.HashMap<String, MissingDefinition>();
        var nextStored = new java.util.HashMap<String, StampedFile>();
        for (var inst : allInstances) {
            if (templateNames.contains(inst.name())) continue;
            if (inst.name().endsWith(BuildCommand.REBUILDING_SUFFIX)) continue;
            if (!Metadata.TYPE_BASE.equals(inst.type())) continue;

            var json = inst.buildSourceJson();
            var previous = storedBuiltSources.get(inst.name());
            var stamped = previous != null && java.util.Objects.equals(json, previous.stamp())
                    ? previous : new StampedFile(json, null);
            var buildSource = stamped.buildSource();
            if (buildSource == null) continue;
            nextStored.put(inst.name(), stamped);

            for (var entry : buildSource.getDefinitions().entrySet()) {
                if (tui.imageDefs.putIfAbsent(entry.getKey(), entry.getValue()) == null) {
                    mergedFromStamps.add(entry.getKey());
                }
            }
            tui.toolDefLoader.addFallbacks(buildSource.getTools(), buildSource.builtFromProject());
            var why = MissingDefinition.ofStamp(inst.name(), buildSource, loaded);
            if (why != null) missing.put(inst.name(), why);

            tui.templateEntries.add(new TemplateInfo(inst.name(), buildSource.descriptionFor(inst.name()),
                    inst.created().isEmpty() ? "built" : inst.created(), inst.runtime(),
                    inst.buildVersion(), inst.definitionSha(), inst.pendingOp(), inst.parent(), inst.diskUsage(),
                    inst.referencedBytes(), inst.instanceMode(), inst.incusCreated(), inst.rootPool()));
            templateNames.add(inst.name());
            storedNames.add(inst.name());
        }
        tui.storedSourceTemplates = storedNames;
        tui.missingDefinitions = missing;
        templatesBuiltFrom = builtFrom;
        storedBuiltSources = nextStored;

        // Instance panel: exclude template instances (they're shown in the template panel)
        tui.entries = new ArrayList<>();
        tui.actionsCache = new java.util.HashMap<>();
        tui.defaultActionRef = new java.util.HashMap<>();
        for (var inst : allInstances) {
            if (!templateNames.contains(inst.name())) {
                tui.entries.add(inst);
                tui.actionsCache.put(inst.name(), tui.instanceActions.resolveActionsForInstance(inst));
                var defAction = tui.instanceActions.resolveDefaultActionRef(inst);
                if (defAction != null) {
                    tui.defaultActionRef.put(inst.name(), defAction);
                }
            }
        }

        tui.liveInstanceNames = java.util.Set.copyOf(byName.keySet());
    }

    /**
     * Attribute disk weight to the rows. {@code probe} allows the live reads (stamp revalidation,
     * rfer backfill); a light refresh passes false and reuses the last backfill instead.
     */
    private void applyDiskModel(boolean probe) {
        // Stamps taken from consistent accounting stay valid whatever the flag says now (templates
        // are immutable), so the delta model keeps running through a repair. What must wait for the
        // counters to be trustworthy is anything *read live*: backfilling a missing stamp, healing a
        // suspect one, or folding the pool's shared remainder onto the root.
        boolean accountingTrusted = qgroupStatus == null || !qgroupStatus.untrusted();
        if (probe) {
            backfilledReferenced = java.util.Map.of();
            if (accountingTrusted) {
                revalidateStampsIfNeeded();
                fillMissingReferencedSizes();
            }
        } else if (accountingTrusted && !backfilledReferenced.isEmpty()) {
            tui.templateEntries = fillMissingReferenced(tui.templateEntries, backfilledReferenced);
        }
        if (canUseReferencedModel()) {
            applyReferencedTemplateDeltas();
        } else if (accountingTrusted) {
            foldBaseWeightIntoRootTemplate();
        } else {
            tui.baseTemplateName = null;
        }
    }

    /**
     * Take the pool usage for the gauge, and raise a one-shot status warning when the pool
     * crosses the critical threshold. The pool read prefers a CoW pool but falls back to any
     * usable pool, so the gauge also works on dir pools.
     */
    private void applyPoolUsage(IncusClient.PoolUsage usage) {
        tui.poolUsage = usage;
        if (tui.poolUsage == null || tui.poolUsage.totalBytes() == 0) {
            storageWarningShown = false;
            return;
        }
        if (tui.poolUsage.isCritical()) {
            if (!storageWarningShown) {
                storageWarningShown = tui.statusLine.offer("⚠ Storage " + tui.poolUsage.percent()
                        + "% full — press C to reclaim space (stale templates, unused images, caches)"
                        + (Platform.isMacOS() ? ", or grow it with 'isx vm resize'" : ""));
            }
        } else {
            storageWarningShown = false;
        }
    }

    private final InFlight proxyAuthRead = new InFlight();
    private final InFlight vmRestartRead = new InFlight();

    /**
     * The proxy's health and what a restart of the macOS VM would update (its appliance or
     * launcher), each read on a virtual thread with a repaint only when it changed. Run by every full reload and every task-completion refresh.
     */
    void refreshHealth() {
        refreshProxyAuthError();
        refreshVmRestartReasons();
    }

    private void refreshProxyAuthError() {
        long now = System.currentTimeMillis();
        if (now - proxyAuthCheckMs < Tui.PROXY_AUTH_CHECK_INTERVAL_MS) return;
        if (proxyAuthRead.running()) return;
        proxyAuthCheckMs = now;
        var client = tui.incus;
        proxyAuthRead.start(r -> Thread.ofVirtual().name("tui-proxy-health").start(r), () -> {
            try {
                var prev = tui.proxyInfo;
                var info = ProxyHealthCheck.fetchProxyInfo(ProxyHealthCheck.healthAddress(client), 500);
                tui.proxyInfo = info;
                // Once per reason in the warnings, as for any other configuration problem (#2848)
                if (info != null && info.hasConfigUnreadable()) {
                    Warnings.warn(tui.drawing, lines(ProxyHealthCheck.configUnreadableWarning(info)));
                }
                if (!java.util.Objects.equals(prev, info)) tui.needsRepaint.set(true);
            } catch (Exception e) {
                if (tui.proxyInfo != null) {
                    tui.proxyInfo = null;
                    tui.needsRepaint.set(true);
                }
            }
        });
    }

    private void refreshVmRestartReasons() {
        if (!Platform.isMacOS()) { tui.vmRestartMessage = null; return; }
        if (vmRestartFirstLoad) { vmRestartFirstLoad = false; return; }
        vmRestartRead.start(r -> Thread.ofVirtual().name("tui-vm-restart").start(r), () -> {
            try {
                var prev = tui.vmRestartMessage;
                var next = VmManager.restartBanner(VmManager.restartReasons());
                tui.vmRestartMessage = next;
                if (!java.util.Objects.equals(prev, next)) tui.needsRepaint.set(true);
            } catch (Exception e) {
                if (tui.vmRestartMessage != null) {
                    tui.vmRestartMessage = null;
                    tui.needsRepaint.set(true);
                }
            }
        });
    }

    /**
     * Attribute the pool's shared base weight to the root template. btrfs reports each row's usage
     * as <em>exclusive</em> (blocks unique to that one subvolume), so the imported base image and
     * every block shared down a CoW chain belong to no row — they surface only in the pool total.
     * We fold that remainder ({@code pool.used} minus the sum of every row's unique usage) into the
     * single root template (the built template with no parent), so the base reads at its real weight
     * and the rows roughly reconcile with the gauge. Only for CoW pools; skipped when usage is
     * unknown or the root is ambiguous (zero or several templates with no parent), rather than
     * misattributing the bytes to the wrong row.
     */
    private void foldBaseWeightIntoRootTemplate() {
        tui.baseTemplateName = null;
        if (!usagePoolIsCow || tui.poolUsage == null || tui.poolUsage.usedBytes() <= 0) return;

        long unique = 0;
        for (var t : tui.templateEntries) if (t.diskUsage() > 0) unique += t.diskUsage();
        for (var e : tui.entries) if (e.diskUsage() > 0) unique += e.diskUsage();
        long base = sharedBaseBytes(tui.poolUsage.usedBytes(), unique);
        if (base <= 0) return;

        int rootIdx = -1;
        for (int i = 0; i < tui.templateEntries.size(); i++) {
            var t = tui.templateEntries.get(i);
            if (t.diskUsage() < 0) continue;                            // not built — no subvolume yet
            if (!t.isRoot()) continue;                                  // derived — not a root
            if (rootIdx >= 0) return;                                   // ambiguous: >1 root, don't guess
            rootIdx = i;
        }
        if (rootIdx < 0) return;

        var r = tui.templateEntries.get(rootIdx);
        long folded = (r.diskUsage() < 0 ? 0 : r.diskUsage()) + base;
        tui.templateEntries.set(rootIdx, r.withDiskUsage(folded));
        tui.baseTemplateName = r.name();
    }

    /**
     * Attribute disk weight using each template's stamped btrfs <em>referenced</em> size (rfer),
     * shown as a delta from its parent: {@code delta = rfer(node) − rfer(parent)}, and for the root
     * template (no template parent) the delta is its own rfer — which is the base-image weight, so
     * the base reads at its real size and derived templates show only what they added (e.g. a tools
     * layer). Unlike {@link #foldBaseWeightIntoRootTemplate}, no shared remainder is dumped onto the
     * root: rfer already distributes it correctly down the chain. Instances are left on their
     * exclusive usage — for a branch with no descendants that already equals its delta from the
     * template, and it comes free from the Incus API.
     *
     * <p>Only used when every built template carries the {@link Metadata#DISK_REFERENCED} stamp (see
     * {@link #canUseReferencedModel}); otherwise the fold fallback runs. Sets {@link #baseTemplateName}
     * to the root template so the CoW delete note and {@code ~} marker still apply.
     */
    private void applyReferencedTemplateDeltas() {
        tui.baseTemplateName = null;
        var rferOf = new java.util.HashMap<String, Long>();
        for (var t : tui.templateEntries) if (t.referencedBytes() >= 0) rferOf.put(t.name(), t.referencedBytes());

        // Definitional parent links (from on-disk YAML) survive template deletion, unlike the built
        // rows: if an intermediate template is deleted, its immediate parent row is gone but the chain
        // is still walkable, so we can subtract the nearest *surviving* ancestor instead of over-
        // subtracting a phantom parent. See nearestStampedAncestorRfer.
        var defParentOf = new java.util.HashMap<String, String>();
        if (tui.imageDefs != null) {
            for (var e : tui.imageDefs.entrySet()) defParentOf.put(e.getKey(), e.getValue().getParent());
        }

        String rootName = null;
        boolean rootAmbiguous = false;
        for (int i = 0; i < tui.templateEntries.size(); i++) {
            var t = tui.templateEntries.get(i);
            // Unstamped: either not built, or a built derived template whose stamp is missing (e.g. a
            // transient btrfs read failure at build time). Leave its diskUsage on the exclusive value
            // set at load — a per-row fallback, rather than dropping the whole model to the fold.
            if (t.referencedBytes() < 0) continue;
            var p = t.parent();
            boolean isRoot = t.isRoot();
            if (isRoot) {
                if (rootName != null) rootAmbiguous = true;
                rootName = t.name();
            }
            Long parentRfer = isRoot ? null : nearestStampedAncestorRfer(p, rferOf, defParentOf);
            long delta = referencedDelta(t.referencedBytes(), parentRfer, isRoot);
            tui.templateEntries.set(i, t.withDiskUsage(delta));
        }
        if (!rootAmbiguous) tui.baseTemplateName = rootName;
    }

    private boolean canUseReferencedModel() {
        // usagePoolIsBtrfs already implies a named CoW pool (it's set from probe.isBtrfs()).
        return DiskUsageModel.canUseReferencedModel(usagePoolIsBtrfs, tui.templateEntries);
    }

    /**
     * Backfill any built template that's missing its {@link Metadata#DISK_REFERENCED} stamp with a
     * single <em>live</em> btrfs read, so the referenced-delta model still applies to that row (and,
     * if the missing one is the root, to the whole panel) instead of falling back to the shared-base
     * fold. This heals pre-feature templates (built before rfer stamping) and every build that left
     * its template unstamped because the accounting was being repaired: a build never waits for that.
     *
     * <p>A template's first backfill is also saved as its stamp, so it is measured that way once
     * ({@link ReferencedBackfill}, which says under what conditions). It never waits: a template a
     * rebuild is swapping right now keeps its gap until a later reload. An existing stamp is never
     * overwritten here ({@link #revalidateStampsIfNeeded} heals suspect ones). If the read is
     * unavailable (dir pool, no sudoers rule, agent down) the gap stays and the fold fallback
     * handles it.
     */
    private void fillMissingReferencedSizes() {
        if (!usagePoolIsBtrfs || usagePoolName == null) return;
        // design/terminal.md "A cheap refresh path": the rare rfer probe stays on the UI thread,
        // a choice weighed again and kept in #3363
        var live = UiThread.allowBlocking(
                "the rare referenced-size probe of a template never measured, kept on the UI thread by design",
                () -> referencedBackfill.fill(unstampedBuiltTemplates(tui.templateEntries), accountingPool.apply(usagePoolName)));
        if (live.isEmpty()) return;
        backfilledReferenced = live;
        tui.templateEntries = fillMissingReferenced(tui.templateEntries, live);
    }

    /** The real pool, locks and stamps {@link ReferencedBackfill} and {@link StampRevalidation} work on. */
    private ReferencedBackfill.Pool accountingPool(String pool) {
        var incus = tui.incus;
        return new ReferencedBackfill.Pool() {
            @Override
            public boolean repairIfInconsistent() {
                return dev.incusspawn.incus.BtrfsUsage.repairIfInconsistent(pool).untrusted();
            }

            @Override
            public boolean untrusted() {
                return dev.incusspawn.incus.BtrfsUsage.status(pool).untrusted();
            }

            @Override
            public java.util.Map<String, Long> probe(boolean sync) {
                return dev.incusspawn.incus.BtrfsUsage.probe(pool, sync);
            }

            @Override
            public java.util.Optional<TemplateLock.Held> tryHold(String template) {
                return TemplateLock.tryReading(template);
            }

            @Override
            public boolean stamp(String template, long referenced) {
                return BuildCommand.stampReferencedSize(incus, template, referenced);
            }
        };
    }

    /**
     * Take the pool's qgroup accounting status a reload read, which also started the repair when
     * it was inconsistent. The kernel clears the flag when the rescan completes (seconds on a
     * developer-sized pool); the reload that first sees it consistent again marks the stamps
     * suspect, because any recorded while the counters were frozen are wrong.
     */
    private void applyAccountingStatus(ReloadRead read) {
        if (!usagePoolIsBtrfs || usagePoolName == null) {
            qgroupStatus = null;
            return;
        }
        // Not due on this reload's cadence: the last status stands
        if (read.qgroup() == null) return;
        accountingCheckMs = read.qgroupReadMs();
        qgroupStatus = read.qgroup();
        if (qgroupStatus.untrusted()) {
            accountingRepairPending = true;
            if (!accountingWarningShown) {
                accountingWarningShown = tui.statusLine.offer(
                        "Repairing disk accounting (btrfs quota rescan) — sizes may be stale for a moment");
            }
        } else if (accountingRepairPending && qgroupStatus.available()) {
            accountingRepairPending = false;
            stampsSuspect.set(true);
        }
    }

    /**
     * Re-validate stamped referenced sizes against one live read and re-stamp any that differ
     * ({@link StampRevalidation}), off the UI thread: the rows keep the old sizes until a light
     * refresh lists the corrected stamps.
     * Runs only when there's reason to doubt them: right after a repair observed this session
     * (the stamps may have been recorded from frozen counters), or — at most once per session —
     * when they <em>look</em> poisoned: a built derived template stamped with exactly its parent's
     * value (see {@link DiskUsageModel#hasSuspiciousStamps}). That second trigger is what heals a
     * pool that went inconsistent before this check existed, without a rebuild. Corrected stamps are
     * persisted so the next launch doesn't probe again; the privileged read stays out of the healthy
     * path. One that meets inconsistent accounting, or cannot write a stamp, leaves the stamps
     * suspect for a later full reload.
     */
    private void revalidateStampsIfNeeded() {
        if (!usagePoolIsBtrfs || usagePoolName == null) return;
        boolean run = stampsSuspect.getAndSet(false);
        if (!run && !poisonHeuristicSpent && hasSuspiciousStamps(tui.templateEntries)) {
            run = true;
            poisonHeuristicSpent = true;
        }
        if (!run) return;
        var stamped = stampedSizes(tui.templateEntries);
        var drawing = tui.drawing;
        var pool = accountingPool.apply(usagePoolName);
        revalidationRunner.accept(UiThread.leaving(() -> {
            // To the TUI's own log, since a shell may have the terminal by now. Never dropped: an
            // unusable lock is reported once per process, so no later build or branch would say it
            var warnings = new ArrayList<TerminalText>();
            StampRevalidation.Outcome outcome;
            try {
                outcome = Warnings.collected(warnings, () -> StampRevalidation.run(stamped, pool));
            } catch (RuntimeException | Error e) {
                // It may have corrected some before it ended
                outcome = StampRevalidation.Outcome.UNSAVED;
                warnings.add(format("Could not check the templates' sizes: %s", lines(BaseCommand.failure(e))));
            }
            warnings.forEach(warning -> Warnings.warn(drawing, warning));
            switch (outcome) {
                case CORRECTED -> tui.needsRefresh.set(true);
                case UNTRUSTED -> stampsSuspect.set(true);
                case UNSAVED -> {
                    stampsSuspect.set(true);
                    tui.needsRefresh.set(true);
                }
                case UNCHANGED -> {}
            }
        }));
    }

    List<InstanceInfo> collectEntries() {
        return InstanceListing.collectEntries(tui.incus.listJson());
    }
}
