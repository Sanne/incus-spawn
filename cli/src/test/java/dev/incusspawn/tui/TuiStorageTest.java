package dev.incusspawn.tui;

import dev.incusspawn.Environment;
import dev.incusspawn.command.CleanCommand;
import dev.incusspawn.command.InstanceListing;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.incus.BtrfsUsage;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceSubvolumes;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tool.ToolDefLoader;
import dev.tamboui.tui.TuiRunner;
import dev.tamboui.tui.event.KeyCode;
import dev.tamboui.tui.event.KeyEvent;
import dev.tamboui.tui.event.TickEvent;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Storage tab rendering and interaction tests: snapshots at 80×24 and 120×40, navigation across
 * section dividers, ghost-parent batch destroy confirmation, orphan guidance, and host cache clean.
 */
@ExtendWith({dev.incusspawn.command.IsolatedHome.class, dev.incusspawn.lifecycle.LinuxBranching.class})
class TuiStorageTest {

    private static final long MIB = 1024L * 1024;
    private static final long GIB = 1024L * MIB;
    private static final LocalDateTime NOW = LocalDateTime.of(2027, 1, 1, 12, 0, 0);
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
    private static final String VERSION = "1.2.3";

    private TuiRunner runner;
    private final List<Thread> started = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setup() throws Exception {
        runner = TuiRunner.create(Tui.runnerConfig().backend(new HeadlessBackend(80, 24))
                .shutdownHook(false).noTick().build());
    }

    @AfterEach
    void teardown() throws InterruptedException {
        try {
            runner.close();
        } finally {
            for (int i = 0; i < started.size(); i++) {
                assertTrue(started.get(i).join(java.time.Duration.ofSeconds(30)));
            }
        }
    }

    private Tui tuiWithStorage(FakeIncusDaemon daemon, StorageModel.Breakdown breakdown) {
        var defs = new LinkedHashMap<String, ImageDef>();
        var minimal = new ImageDef();
        minimal.setName("tpl-minimal");
        minimal.setImage("fedora-45");
        minimal.setDescription("Base OS only");
        defs.put("tpl-minimal", minimal);

        var tui = new Tui() {
            @Override
            dev.incusspawn.proxy.ProxyHealthCheck.ProxyStatus proxyStatus(dev.incusspawn.incus.BridgeRead bridge, dev.incusspawn.config.SpawnConfig config) {
                return dev.incusspawn.proxy.ProxyHealthCheck.ProxyStatus.RUNNING;
            }
            @Override void warnIfFirewallStopped(java.util.function.BiConsumer<String, String> banner) {}
            @Override boolean bridgeSubnetConflicts() { return false; }
            @Override String currentVersion() { return VERSION; }
            @Override String displayVersion() { return VERSION; }
        };
        tui.fullReloadRunner = Runnable::run;
        tui.dialogReader = Runnable::run;
        tui.storageExecutor = Runnable::run;
        tui.storageReader = known -> breakdown;
        tui.useDefinitions(defs, new ToolDefLoader(List.of()), List.of());
        tui.startSession(daemon.client(), new BackgroundTaskManager(task -> started.add(Thread.ofVirtual().start(task))),
                new FlockInstanceLockManager(), InstanceListing.collectEntries(daemon.client().listJson()));
        return tui;
    }

    private StorageModel.Breakdown sampleBreakdown(Path cacheRoot) {
        var tMin = new InstanceListing.TemplateInfo("tpl-minimal", "Base OS only", NOW.minusMinutes(12).format(STAMP),
                "container", VERSION, "s1", "", "", 0, 129 * MIB, "container");
        var tBase = new InstanceListing.TemplateInfo("tpl-isx-base", "", NOW.minusMinutes(9).format(STAMP),
                "container", VERSION, "s2", "", "tpl-minimal", 0, 129 * MIB + 2867 * MIB, "container");
        var tClaude = new InstanceListing.TemplateInfo("tpl-isx-claude", "", NOW.minusMinutes(8).format(STAMP),
                "container", VERSION, "s3", "", "tpl-isx-base", 0, 129 * MIB + 2867 * MIB + 350 * MIB, "container");

        var iFresh = new InstanceListing.InstanceInfo("isx-fresh", "Running", "-", "tpl-isx-claude",
                NOW.minusMinutes(3).format(STAMP), "container", "tpl-isx-claude", "", "", "", "", "proxy",
                "x86_64", VERSION, "s3", Metadata.TYPE_CLONE, "", "", "", 136 * 1024, 3346 * MIB, "container",
                false, null, false, null);
        var iOld1 = new InstanceListing.InstanceInfo("isx-claude-1", "Running", "-", "tpl-isx-claude",
                NOW.minusDays(7).format(STAMP), "container", "tpl-isx-claude", "", "", "", "", "proxy",
                "x86_64", VERSION, "s-old", Metadata.TYPE_CLONE, "", "", "", 224 * MIB, 3300 * MIB, "container",
                false, null, false, null);
        var iOld2 = new InstanceListing.InstanceInfo("isx-claude-2", "Stopped", "-", "tpl-isx-claude",
                NOW.minusDays(4).format(STAMP), "container", "tpl-isx-claude", "", "", "", "", "proxy",
                "x86_64", VERSION, "s-old", Metadata.TYPE_CLONE, "", "", "", 3277 * MIB, 3300 * MIB, "container",
                false, null, false, null);

        long oldBase = 3300 * MIB;
        var btrfs = new BtrfsUsage.PoolSnapshot(
                List.of(
                        new BtrfsUsage.SubvolumeInfo(1, "containers", "tpl-minimal", "u-min", "u-img", 129 * MIB, 16384),
                        new BtrfsUsage.SubvolumeInfo(2, "containers", "tpl-isx-base", "u-base", "u-min", 129 * MIB + 2867 * MIB, 16384),
                        new BtrfsUsage.SubvolumeInfo(3, "containers", "tpl-isx-claude", "u-claude", "u-base", 129 * MIB + 2867 * MIB + 350 * MIB, 16384),
                        new BtrfsUsage.SubvolumeInfo(4, "containers", "isx-fresh", "u-fresh", "u-claude", 3346 * MIB + 136 * 1024, 136 * 1024),
                        new BtrfsUsage.SubvolumeInfo(5, "containers", "isx-claude-1", "u-o1", "u-old", oldBase + 224 * MIB, 224 * MIB),
                        new BtrfsUsage.SubvolumeInfo(6, "containers", "isx-claude-2", "u-o2", "u-old", oldBase + 3277 * MIB, 3277 * MIB),
                        new BtrfsUsage.SubvolumeInfo(7, "containers", "stray-orphan", "u-orp", "u-base", 3400 * MIB, 400 * MIB)),
                List.of(new BtrfsUsage.SubvolumeInfo(8, "custom", "default_dnf-cache", "u-dnf", "", 1100 * MIB, 1100 * MIB)),
                List.of(new BtrfsUsage.SubvolumeInfo(0, "images", "deadbeef", "u-img", "", 129 * MIB, 16384)),
                List.of(), BtrfsUsage.PendingCleanup.NONE, true);

        return StorageModel.build(new StorageModel.Input(
                "cow", new IncusClient.PoolUsage(14 * GIB, 60 * GIB), false, true,
                List.of(tMin, tBase, tClaude), List.of(iFresh, iOld1, iOld2),
                Map.of("tpl-isx-base", "tpl-minimal", "tpl-isx-claude", "tpl-isx-base"),
                btrfs, false,
                Set.of(new InstanceSubvolumes.Ref(InstanceSubvolumes.Kind.CONTAINER, "stray-orphan")),
                List.of(),
                List.of(new IncusClient.ImageInfo("deadbeef", 160 * MIB, List.of("fedora-45"))),
                true, GIB, cacheRoot,
                List.of(
                        new CleanCommand.HostCacheBucket("registry", cacheRoot.resolve("registry"), 820 * MIB, 42, false),
                        new CleanCommand.HostCacheBucket("downloads", cacheRoot.resolve("downloads"), 150 * MIB, 6, false)),
                NOW));
    }

    @Test
    void storageTabRendersTreeGhostsOrphansAndHostCaches() {
        var daemon = new FakeIncusDaemon();
        var cfg = new HashMap<String, String>();
        cfg.put(Metadata.TYPE, Metadata.TYPE_BASE);
        cfg.put(Metadata.CREATED, NOW.minusMinutes(12).format(STAMP));
        cfg.put(Metadata.BUILD_VERSION, VERSION);
        daemon.container("tpl-minimal", cfg);

        var tui = tuiWithStorage(daemon, sampleBreakdown(Environment.cacheDir()));
        tui.show(Tui.View.STORAGE);
        tui.handleEvent(TickEvent.of(1), runner);

        assertEquals(Tui.View.STORAGE, tui.view);
        TuiSnapshot.assertMatches("tui-tab-storage-80x24", TuiSnapshot.render(80, 24, tui::render));
        TuiSnapshot.assertMatches("tui-tab-storage-120x40", TuiSnapshot.render(120, 40, tui::render));
    }

    @Test
    void f8OnGhostOpensBatchDeleteForPinnedInstancesAndOrphanShowsDoctorHint() {
        var daemon = new FakeIncusDaemon();
        daemon.instance("isx-claude-1", "container", "Running", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.PARENT, "tpl-isx-claude"))
                .instance("isx-claude-2", "container", "Stopped", Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.PARENT, "tpl-isx-claude"));
        var tui = tuiWithStorage(daemon, sampleBreakdown(Environment.cacheDir()));
        tui.show(Tui.View.STORAGE);
        tui.handleEvent(TickEvent.of(1), runner);

        // Move to the orphan row
        while (tui.storageView.selectedRow().kind() != StorageModel.RowKind.ORPHAN) {
            tui.handleEvent(KeyEvent.ofKey(KeyCode.DOWN), runner);
        }
        tui.handleEvent(KeyEvent.ofKey(KeyCode.F8), runner);
        assertEquals(Tui.Mode.BROWSE, tui.mode());
        assertTrue(tui.statusMessage().contains("isx doctor"), tui.statusMessage());

        // Move to the ghost row and press F8 -> opens CONFIRM_DELETE for the 2 pinned instances
        while (tui.storageView.selectedRow().kind() != StorageModel.RowKind.GHOST) {
            tui.handleEvent(KeyEvent.ofKey(KeyCode.DOWN), runner);
        }
        tui.handleEvent(KeyEvent.ofKey(KeyCode.F8), runner);
        assertEquals(Tui.Mode.CONFIRM_DELETE, tui.mode());
        tui.handleEvent(KeyEvent.ofKey(KeyCode.ESCAPE), runner);
        assertEquals(Tui.Mode.BROWSE, tui.mode());
    }

    /** A build that starts while its downloads are being deleted would lose what it just fetched, so nothing starts until the clean ends. */
    @Test
    void aHostCacheCleanKeepsABuildFromStarting() throws Exception {
        var file = Environment.cacheDir().resolve("downloads").resolve("tool.tar.gz");
        for (boolean fails : List.of(false, true)) {
            Files.createDirectories(file.getParent());
            Files.writeString(file, "cached bytes");
            var tui = tuiWithStorage(new FakeIncusDaemon(), sampleBreakdown(fails ? Path.of("/not-the-cache") : Environment.cacheDir()));
            tui.show(Tui.View.STORAGE);
            tui.handleEvent(TickEvent.of(1), runner);
            var scans = new java.util.ArrayList<Boolean>();
            var shownBefore = tui.storageView.breakdown();
            tui.storageReader = known -> {
                scans.add(known == null);
                return shownBefore;
            };
            select(tui, "downloads");
            var cleans = new java.util.ArrayList<Runnable>();
            tui.dialogReader = cleans::add;
            tui.handleEvent(KeyEvent.ofKey(KeyCode.F8), runner);
            assertEquals(Tui.Mode.CONFIRM_STORAGE_CLEAN, tui.mode());
            tui.handleEvent(KeyEvent.ofChar('y'), runner);
            for (var key : List.of(KeyCode.LEFT, KeyCode.F5, KeyCode.ENTER, KeyCode.ESCAPE)) {
                tui.handleEvent(KeyEvent.ofKey(key), runner);
                assertEquals(Tui.Mode.CLEANING, tui.mode(), key.toString());
            }
            assertTrue(screen(tui).contains("Cleaning the host caches"), screen(tui));
            assertEquals(1, cleans.size());
            assertTrue(Files.exists(file));

            cleans.removeFirst().run();
            tui.handleEvent(TickEvent.of(2), runner);
            assertEquals(Tui.Mode.BROWSE, tui.mode());
            assertEquals(fails, Files.exists(file));
            var shown = screen(tui);
            assertTrue(shown.contains(fails ? "Failed to clean downloads" : "Cleaned downloads"), shown);
            assertEquals(List.of(true), scans, "the host caches are measured again, after a failure too");
        }
    }

    /** Deleting a link to a cache on another disk would free nothing and say "Cleaned"; each cache under it can still be cleaned. */
    @Test
    void aLinkedHostCacheIsCleanedOneCacheAtATime() throws Exception {
        var cache = Environment.cacheDir();
        var disk = Files.createDirectories(Environment.home().resolve("big-disk"));
        Files.createDirectories(cache.getParent());
        Files.createSymbolicLink(cache, disk);
        var blob = Files.createDirectories(disk.resolve("registry")).resolve("blob");
        Files.writeString(blob, "cached bytes");
        var other = Files.writeString(disk.resolve("photo"), "not isx's");

        assertThrows(IllegalStateException.class, () -> CleanCommand.cleanHostCache(cache));
        assertTrue(Files.isSymbolicLink(cache) && Files.exists(blob));

        CleanCommand.cleanHostCache(cache.resolve("registry"));
        assertFalse(Files.exists(blob));
        assertTrue(Files.isSymbolicLink(cache) && Files.exists(other));
    }

    /** A session that starts after a shell, a build or an edit keeps the tab, and measures again what that may have changed. */
    @Test
    void theStorageTabStaysAfterAnAction() {
        var daemon = new FakeIncusDaemon().instance("isx-claude-2", "container", "Stopped", branch());
        var sample = sampleBreakdown(Environment.cacheDir());
        var tui = tuiWithStorage(daemon, sample);
        tui.show(Tui.View.STORAGE);
        tui.handleEvent(TickEvent.of(1), runner);
        select(tui, "isx-claude-2");
        var measured = new java.util.ArrayList<Boolean>();
        tui.storageReader = known -> {
            measured.add(known == null);
            return sample;
        };
        for (boolean toInstance : List.of(true, false)) {
            if (toInstance) tui.leaveFor("isx-claude-2");
            tui.enterSession(null);
            tui.handleEvent(TickEvent.of(2), runner);
            assertEquals(Tui.View.STORAGE, tui.view);
            assertEquals("isx-claude-2", tui.storageView.selectedRow().name());
            assertEquals(toInstance ? Tui.Panel.INSTANCES : Tui.Panel.TEMPLATES, tui.focusedPanel);
        }
        assertEquals(List.of(true, true), measured);

        // No rows to scan with: a scan would replace the tree with an empty one
        tui.clearListingAfterError();
        tui.enterSession("Incus daemon unreachable");
        assertEquals(Tui.View.STORAGE, tui.view);
        assertEquals(2, measured.size());
        // Nor does entering the tab again scan, until a reload brings the rows back (the first key closes the error)
        tui.handleEvent(KeyEvent.ofKey(KeyCode.ESCAPE), runner);
        tui.show(Tui.View.WORK);
        tui.show(Tui.View.STORAGE);
        assertEquals(2, measured.size());
        assertEquals("isx-claude-2", tui.storageView.selectedRow().name());
        tui.handleEvent(KeyEvent.ofChar('r'), runner);
        assertEquals(List.of(true, true, true), measured);
    }

    /** As in the instance table: the nearest row still listed, below first, never the root template for the next F8. */
    @Test
    void aRowThatIsGoneLeavesTheCursorOnItsNeighbour() {
        var sample = sampleBreakdown(Environment.cacheDir());
        var view = new StorageView();
        view.update(sample);
        while (!"isx-claude-1".equals(view.selectedRow().name())) view.move(1);
        view.update(without(sample, "isx-claude-1"));
        assertEquals("isx-claude-2", view.selectedRow().name());

        view.selectLast();
        assertEquals("downloads", view.selectedRow().name());
        view.update(without(sample, "downloads"));
        assertEquals("registry", view.selectedRow().name());
    }

    private static StorageModel.Breakdown without(StorageModel.Breakdown b, String name) {
        return new StorageModel.Breakdown(b.poolName(), b.poolUsage(), b.sharesHostDisk(), b.qgroupsUntrusted(),
                b.rows().stream().filter(r -> !name.equals(r.name())).toList(), b.hostCaches());
    }

    private void select(Tui tui, String name) {
        tui.handleEvent(KeyEvent.ofKey(KeyCode.HOME), runner);
        for (int i = 0; i < tui.storageView.breakdown().rows().size() && !name.equals(tui.storageView.selectedRow().name()); i++) {
            tui.handleEvent(KeyEvent.ofKey(KeyCode.DOWN), runner);
        }
        assertEquals(name, tui.storageView.selectedRow().name());
    }

    private static String screen(Tui tui) {
        return TuiSnapshot.toText(TuiSnapshot.render(100, 30, tui::render));
    }

    private static Map<String, String> branch() {
        return Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.PARENT, "tpl-isx-claude");
    }

    /** The details and their keys use the instance table's selected row, so F3 moves it, past a search that hides it. */
    @Test
    void f3OpensTheDetailsOfTheStorageRowsInstance() {
        for (boolean hiddenBySearch : List.of(false, true)) {
            var daemon = new FakeIncusDaemon().instance("aaa-first", "container", "Stopped", branch())
                    .instance("isx-claude-2", "container", "Stopped", branch());
            var tui = tuiWithStorage(daemon, sampleBreakdown(Environment.cacheDir()));
            tui.show(Tui.View.INSTANCES);
            tui.handleEvent(KeyEvent.ofKey(KeyCode.HOME), runner);
            assertEquals("aaa-first", tui.selectedInstance().name());
            if (hiddenBySearch) {
                for (char c : "/aaa".toCharArray()) tui.handleEvent(KeyEvent.ofChar(c), runner);
                tui.handleEvent(KeyEvent.ofKey(KeyCode.ENTER), runner);
            }
            tui.show(Tui.View.STORAGE);
            tui.handleEvent(TickEvent.of(1), runner);
            select(tui, "isx-claude-2");
            tui.handleEvent(KeyEvent.ofKey(KeyCode.F3), runner);

            assertEquals(Tui.Mode.INSTANCE_DETAIL, tui.mode());
            assertEquals("isx-claude-2", tui.selectedInstance().name());
            var shown = screen(tui);
            assertTrue(shown.contains("isx-claude-2") && !shown.contains("aaa-first"), shown);
        }
    }

    /** An image a build starts from must not be deleted beside that build (#3448), and a clean that had no pool to clean says so. */
    @Test
    void aPoolCleanKeepsEverythingElseFromStarting() {
        for (boolean cowPool : List.of(true, false)) {
            var daemon = new FakeIncusDaemon().pool("default", cowPool ? "btrfs" : "dir");
            if (cowPool) daemon.customVolume("default", dev.incusspawn.lifecycle.DnfCacheDevice.NAME);
            var tui = tuiWithStorage(daemon, sampleBreakdown(Environment.cacheDir()));
            tui.show(Tui.View.STORAGE);
            tui.handleEvent(TickEvent.of(1), runner);
            select(tui, "DNF build cache");
            var reads = new java.util.ArrayList<Runnable>();
            tui.dialogReader = reads::add;
            tui.handleEvent(KeyEvent.ofKey(KeyCode.F8), runner);
            tui.handleEvent(KeyEvent.ofChar('y'), runner);
            tui.handleEvent(KeyEvent.ofKey(KeyCode.F5), runner);
            assertEquals(Tui.Mode.CLEANING, tui.mode());
            assertEquals(1, reads.size());

            reads.removeFirst().run();
            tui.handleEvent(TickEvent.of(2), runner);
            var shown = screen(tui);
            if (cowPool) {
                assertEquals(Tui.Mode.CLEAN_RESULT, tui.mode());
                assertTrue(shown.contains("Deleted DNF cache volume"), shown);
                assertFalse(daemon.hasCustomVolume("default", dev.incusspawn.lifecycle.DnfCacheDevice.NAME));
            } else {
                assertEquals(Tui.Mode.BROWSE, tui.mode());
                assertTrue(shown.contains("There is no copy-on-write storage pool to clean."), shown);
            }
        }
    }

    /** An Incus event does not change the host caches, which are slow to walk; r measures them, with the listing it read. */
    @Test
    void onlyEnteringTheTabAndRMeasureTheHostCaches() {
        var daemon = new FakeIncusDaemon().instance("isx-claude-1", "container", "Stopped", branch());
        var sample = sampleBreakdown(Environment.cacheDir());
        var tui = tuiWithStorage(daemon, sample);
        var measured = new java.util.ArrayList<Boolean>();
        var listed = new java.util.ArrayList<Boolean>();
        tui.storageReader = known -> {
            measured.add(known == null);
            if (known != null) assertEquals(sample.hostCaches(), known);
            listed.add(tui.findInstance("made-elsewhere") != null);
            return sample;
        };
        tui.show(Tui.View.STORAGE);
        tui.handleEvent(TickEvent.of(1), runner);
        tui.readStorage();
        tui.handleEvent(TickEvent.of(2), runner);
        assertEquals(List.of(true, false), measured);

        daemon.instance("made-elsewhere", "container", "Stopped", branch());
        tui.handleEvent(KeyEvent.ofChar('r'), runner);
        tui.handleEvent(TickEvent.of(3), runner);
        assertEquals(List.of(true, false, true), measured);
        assertEquals(List.of(false, false, true), listed);
    }

    /** A scan may start once the last one ended but before its answer is shown: it still gets the host caches that one measured. */
    @Test
    void aScanBeforeTheLastOneIsShownKeepsItsHostCaches() {
        var sample = sampleBreakdown(Environment.cacheDir());
        var tui = tuiWithStorage(new FakeIncusDaemon(), sample);
        var given = new java.util.ArrayList<List<CleanCommand.HostCacheBucket>>();
        tui.storageReader = known -> {
            given.add(known);
            return sample;
        };
        tui.show(Tui.View.STORAGE);
        tui.readStorage();
        assertEquals(2, given.size());
        assertNull(given.getFirst());
        assertEquals(sample.hostCaches(), given.getLast());
    }

    /** Destroying the others would not free the deleted parent while the busy one holds it. */
    @Test
    void f8OnAGhostWaitsForABusyInstance() {
        var busy = new HashMap<>(branch());
        busy.put(Metadata.PENDING_OP, Metadata.OP_STOPPING);
        var daemon = new FakeIncusDaemon().instance("isx-claude-1", "container", "Running", busy)
                .instance("isx-claude-2", "container", "Stopped", branch());
        var tui = tuiWithStorage(daemon, sampleBreakdown(Environment.cacheDir()));
        tui.show(Tui.View.STORAGE);
        tui.handleEvent(TickEvent.of(1), runner);
        select(tui, "tpl-isx-claude (previous build)");
        tui.handleEvent(KeyEvent.ofKey(KeyCode.F8), runner);
        assertEquals(Tui.Mode.BROWSE, tui.mode());
        assertTrue(tui.statusMessage().contains("isx-claude-1"), tui.statusMessage());
    }

    /** The clean refuses without a copy-on-write pool, so the tab offers none there. */
    @Test
    void cleansAreOfferedOnlyOnACopyOnWritePool() {
        for (boolean cow : List.of(true, false)) {
            var daemon = new FakeIncusDaemon().pool("default", cow ? "zfs" : "dir")
                    .customVolume("default", dev.incusspawn.lifecycle.DnfCacheDevice.NAME);
            var scanned = StorageScanner.scan(daemon.client(), List.of(), List.of(), Map.of(), null, List.of());
            assertEquals(cow, scanned.rows().stream().anyMatch(r -> r.kind() == StorageModel.RowKind.DNF_CACHE));
            assertEquals(cow, scanned.rows().stream().anyMatch(StorageView::isCleanableBucket));
        }
    }

    /** A listing of the pools that failed is no host without one: the scan fails, and the tab keeps what it showed. */
    @Test
    void aFailedPoolListingIsNotAHostWithoutAPool() {
        var client = new IncusClient() {
            @Override
            public Map<String, PoolInfo> listPoolInfo() {
                throw new dev.incusspawn.incus.IncusException("Failed to list storage pools");
            }
        };
        var sample = sampleBreakdown(Environment.cacheDir());
        var tui = tuiWithStorage(new FakeIncusDaemon(), sample);
        tui.show(Tui.View.STORAGE);
        tui.handleEvent(TickEvent.of(1), runner);
        tui.storageReader = known -> StorageScanner.scan(client, List.of(), List.of(), Map.of(), null, known);
        tui.readStorage();
        tui.handleEvent(TickEvent.of(2), runner);
        assertSame(sample, tui.storageView.breakdown());
        assertTrue(tui.statusMessage().contains("Failed to list storage pools"), tui.statusMessage());
    }

    /** The dialog says "any key: Cancel", as every confirm dialog does. */
    @Test
    void anyOtherKeyCancelsAClean() {
        var tui = tuiWithStorage(new FakeIncusDaemon(), sampleBreakdown(Environment.cacheDir()));
        tui.show(Tui.View.STORAGE);
        tui.handleEvent(TickEvent.of(1), runner);
        select(tui, "downloads");
        for (var key : List.of(KeyEvent.ofChar('x'), KeyEvent.ofChar('n'), KeyEvent.ofKey(KeyCode.ESCAPE))) {
            tui.handleEvent(KeyEvent.ofKey(KeyCode.F8), runner);
            assertEquals(Tui.Mode.CONFIRM_STORAGE_CLEAN, tui.mode());
            tui.handleEvent(key, runner);
            assertEquals(Tui.Mode.BROWSE, tui.mode(), key.toString());
        }
    }

    /** The marks are the other tabs': destroying a deleted parent's instances acts on none of them. */
    @Test
    void destroyingAGhostsInstancesKeepsTheOtherMarks() {
        var daemon = new FakeIncusDaemon().instance("aaa-marked", "container", "Stopped", branch())
                .instance("isx-claude-1", "container", "Stopped", branch())
                .instance("isx-claude-2", "container", "Stopped", branch());
        var tui = tuiWithStorage(daemon, sampleBreakdown(Environment.cacheDir()));
        tui.show(Tui.View.INSTANCES);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.HOME), runner);
        assertEquals("aaa-marked", tui.selectedInstance().name());
        tui.handleEvent(KeyEvent.ofChar(' '), runner);
        tui.show(Tui.View.STORAGE);
        tui.handleEvent(TickEvent.of(1), runner);
        select(tui, "tpl-isx-claude (previous build)");
        tui.handleEvent(KeyEvent.ofKey(KeyCode.F8), runner);
        assertEquals(Tui.Mode.CONFIRM_DELETE, tui.mode());
        tui.handleEvent(KeyEvent.ofChar('y'), runner);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.ESCAPE), runner);
        assertEquals("Cleared 1 mark", tui.statusMessage());
    }

    /** Each Incus event scans again: a failure is said once, again when a person asks, and goes once a scan succeeds. */
    @Test
    void aFailedScanIsSaidOnceAndWithdrawn() {
        var sample = sampleBreakdown(Environment.cacheDir());
        var tui = tuiWithStorage(new FakeIncusDaemon(), sample);
        tui.storageReader = known -> { throw new IllegalStateException(); };
        tui.show(Tui.View.STORAGE);
        tui.handleEvent(TickEvent.of(1), runner);
        assertEquals("Could not scan storage: java.lang.IllegalStateException", tui.statusMessage());
        screen(tui);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.DOWN), runner);
        assertNull(tui.statusMessage());
        tui.readStorage();
        tui.handleEvent(TickEvent.of(2), runner);
        assertNull(tui.statusMessage());
        tui.handleEvent(KeyEvent.ofChar('r'), runner);
        tui.handleEvent(TickEvent.of(3), runner);
        assertNotNull(tui.statusMessage());
        tui.storageReader = known -> sample;
        tui.readStorage();
        tui.handleEvent(TickEvent.of(4), runner);
        assertNull(tui.statusMessage());
    }

    /** The cursor skips the note above the first row and the one below the last, so they scroll in with those rows. */
    @Test
    void theNotesAtEitherEndScrollIntoView() {
        var tui = tuiWithStorage(new FakeIncusDaemon(), null);
        var rows = new java.util.ArrayList<StorageModel.StorageRow>();
        rows.add(row("top note", false));
        for (int i = 0; i < 40; i++) rows.add(row("row-" + i, true));
        rows.add(row("bottom note", false));
        tui.storageReader = known -> new StorageModel.Breakdown("cow", null, false, false, rows, List.of());
        tui.show(Tui.View.STORAGE);
        tui.handleEvent(TickEvent.of(1), runner);
        assertTrue(screen(tui).contains("top note"));
        tui.handleEvent(KeyEvent.ofKey(KeyCode.END), runner);
        var end = screen(tui);
        assertTrue(end.contains("bottom note") && end.contains("row-39") && !end.contains("top note"), end);
        tui.handleEvent(KeyEvent.ofKey(KeyCode.HOME), runner);
        var home = screen(tui);
        assertTrue(home.contains("top note") && home.contains("row-0"), home);
    }

    private static StorageModel.StorageRow row(String name, boolean selectable) {
        return new StorageModel.StorageRow(selectable ? StorageModel.RowKind.SNAPSHOTS : StorageModel.RowKind.EMPTY_NOTE,
                name, "", "", name, -1, false, "", null, List.of(), -1, null, selectable, false, false);
    }
}
