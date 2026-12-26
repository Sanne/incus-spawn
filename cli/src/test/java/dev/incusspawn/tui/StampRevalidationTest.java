package dev.incusspawn.tui;

import dev.incusspawn.command.InstanceListing;
import dev.incusspawn.command.IsolatedHome;
import dev.incusspawn.config.ImageDef;
import dev.incusspawn.config.LayeredDefinitions;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.tui.StampRevalidation.Outcome;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import static org.junit.jupiter.api.Assertions.*;

/** Which suspect stamps the TUI corrects, under what conditions, and on which thread (#3627). */
@ExtendWith(IsolatedHome.class)
class StampRevalidationTest {

    private final ReferencedBackfillTest.ScriptedPool pool = new ReferencedBackfillTest.ScriptedPool();

    @Test
    void onlyStampsThatDifferAreCorrectedWhileHeld() {
        // ScriptedPool fails a stamp written with no template held
        assertEquals(Outcome.CORRECTED, StampRevalidation.run(Map.of("tpl-a", 100L, "tpl-b", 100L), pool));
        assertEquals(List.of("status before", "probe sync", "status after", "stamp tpl-b"), pool.events);
        assertEquals(Map.of("tpl-b", 200L), pool.stamped);
        assertEquals(0, pool.heldNow, "a hold outlived the revalidation");
    }

    @Test
    void aTemplateBeingSwappedKeepsItsStamp() {
        pool.swapping.add("tpl-b");
        assertEquals(Outcome.CORRECTED, StampRevalidation.run(Map.of("tpl-a", 1L, "tpl-b", 1L), pool));
        assertEquals(Map.of("tpl-a", 100L), pool.stamped);
    }

    @Test
    void inconsistentAccountingCorrectsNothingAndLeavesTheStampsSuspect() {
        pool.inconsistentBefore = true;
        assertEquals(Outcome.UNTRUSTED, StampRevalidation.run(Map.of("tpl-a", 1L), pool));
        pool.inconsistentBefore = false;
        pool.inconsistentAfter = true;
        assertEquals(Outcome.UNTRUSTED, StampRevalidation.run(Map.of("tpl-a", 1L), pool));
        assertTrue(pool.stamped.isEmpty());
        assertEquals(0, pool.heldNow);
    }

    @Test
    void aStampThatCannotBeWrittenStaysSuspect() {
        pool.stampFails = true;
        assertEquals(Outcome.UNSAVED, StampRevalidation.run(Map.of("tpl-a", 1L), pool));
        assertTrue(pool.stamped.isEmpty());
        assertEquals(0, pool.heldNow);
    }

    @Test
    void aSizeTheReadLacksKeepsTheStamp() {
        pool.sizes = Map.of("tpl-a", 0L);
        assertEquals(Outcome.UNCHANGED, StampRevalidation.run(Map.of("tpl-a", 1L, "tpl-b", 1L), pool));
        assertTrue(pool.stamped.isEmpty());
    }

    @Test
    void aFullReloadLeavesTheRevalidationToItsRunnerAndThenAsksForARefresh() {
        var queued = new ArrayList<Runnable>();
        var tui = tui(queued);
        reload(tui);

        assertEquals(1, queued.size());
        assertTrue(pool.events.isEmpty(), "read or stamped the pool on the UI thread: " + pool.events);
        assertFalse(tui.needsRefresh.get());

        queued.getFirst().run();
        assertEquals(Map.of("tpl-b", 200L), pool.stamped);
        assertTrue(tui.needsRefresh.get(), "the corrected size is never shown");
    }

    /** One that ends in an Error leaves the stamps suspect, so the next full reload checks them again (#3663). */
    @Test
    void aRevalidationThatEndsInAnErrorRunsAgainAtTheNextReload() {
        var queued = new ArrayList<Runnable>();
        var tui = tui(queued);
        pool.probeError = new StackOverflowError("test");
        reload(tui);
        queued.removeFirst().run();
        assertTrue(pool.stamped.isEmpty());

        pool.probeError = null;
        reload(tui);
        assertEquals(1, queued.size(), "the stamps are no longer checked");
        queued.getFirst().run();
        assertEquals(Map.of("tpl-b", 200L), pool.stamped);
    }

    private Tui tui(List<Runnable> queued) {
        var tui = new Tui() {
            @Override void refreshHealth() {}
        };
        tui.useDefinitions(new HashMap<>(), new ToolDefLoader(List.of()), List.of());
        tui.loader.revalidationRunner = queued::add;
        tui.loader.accountingPool = name -> pool;
        return tui;
    }

    /** A full reload that lists a child stamped with its parent's size: the signature of stamps taken from frozen accounting. */
    private static void reload(Tui tui) {
        var parent = new ImageDef();
        parent.setName("tpl-a");
        var child = new ImageDef();
        child.setName("tpl-b");
        child.setParent("tpl-a");
        var daemon = new FakeIncusDaemon()
                .container("tpl-a", Map.of(Metadata.TYPE, Metadata.TYPE_BASE, Metadata.DISK_REFERENCED, "100"))
                .container("tpl-b", Map.of(Metadata.TYPE, Metadata.TYPE_BASE, Metadata.PARENT, "tpl-a",
                        Metadata.DISK_REFERENCED, "100"));
        var request = tui.loader.beginReload();
        tui.loader.applyReload(new ListingLoader.ReloadRead(request, layers(parent, child),
                tui.toolDefLoader.readFresh(null), new dev.incusspawn.config.SpawnConfig(),
                InstanceListing.collectEntries(daemon.client().listJson()), "default", true, true, null, null, 0, null));
    }

    private static LayeredDefinitions<ImageDef> layers(ImageDef... defs) {
        var layers = new LayeredDefinitions<ImageDef>("template");
        for (var def : defs) layers.putBuiltin(def.getName(), def);
        return layers;
    }
}
