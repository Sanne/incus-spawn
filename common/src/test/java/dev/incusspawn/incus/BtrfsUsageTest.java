package dev.incusspawn.incus;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BtrfsUsageTest {

    // Representative `btrfs qgroup show -re --raw --sync <mount>`: header, top-level, then per-subvolume
    // rows. Columns are Qgroupid, Referenced, Exclusive — we want Referenced (the middle column).
    private static final String QGROUP = """
            Qgroupid         Referenced        Exclusive
            --------         ----------        ---------
            0/5                   16384            16384
            0/256            1200000000           500000
            0/257            1800000000        300000000
            0/263             900000000         10000000
            1/0              9999999999                0
            """;

    // Representative `btrfs subvolume list <mount>`: instance/VM subvolumes plus an image, a
    // snapshot, and a subvolume nested inside a guest — all of which must be ignored.
    private static final String SUBVOLS = """
            ID 256 gen 30 top level 5 path storage-pools/cow/containers/tpl-minimal
            ID 257 gen 42 top level 5 path storage-pools/cow/containers/tpl-isx
            ID 260 gen 50 top level 5 path storage-pools/cow/images/abcdef0123
            ID 261 gen 51 top level 5 path storage-pools/cow/containers-snapshots/tpl-isx/snap0
            ID 262 gen 52 top level 256 path storage-pools/cow/containers/tpl-minimal/var/nested
            ID 263 gen 53 top level 5 path storage-pools/cow/virtual-machines/tpl-vm
            """;

    @Test
    void joinsReferencedBytesByInstanceName() {
        var byName = BtrfsUsage.parse(QGROUP, SUBVOLS, "cow");
        assertEquals(1_200_000_000L, byName.get("tpl-minimal"));
        assertEquals(1_800_000_000L, byName.get("tpl-isx"));
        assertEquals(900_000_000L, byName.get("tpl-vm"));   // virtual-machines/ subvolumes count too
    }

    @Test
    void ignoresImagesSnapshotsAndNestedSubvolumes() {
        var byName = BtrfsUsage.parse(QGROUP, SUBVOLS, "cow");
        assertEquals(3, byName.size());
        assertNull(byName.get("abcdef0123"));               // image subvolume
        assertNull(byName.get("snap0"));                    // snapshot under containers-snapshots
        assertNull(byName.get("nested"));                   // subvolume nested inside a container
    }

    @Test
    void handlesEmptyOrGarbageOutput() {
        assertTrue(BtrfsUsage.parse("", "", "cow").isEmpty());
        assertTrue(BtrfsUsage.parse("not a table", "no paths here", "cow").isEmpty());
    }

    @Test
    void skipsSubvolumesWithoutAQgroupEntry() {
        // A subvolume present in the list but absent from qgroup output (quota just enabled, not yet
        // rescanned) must not appear with a bogus size.
        var subvols = "ID 999 gen 1 top level 5 path storage-pools/cow/containers/fresh\n";
        assertTrue(BtrfsUsage.parse(QGROUP, subvols, "cow").isEmpty());
    }

    @Test
    void rejectsUnsafePoolNames() {
        assertTrue(BtrfsUsage.isSafePoolName("cow"));
        assertTrue(BtrfsUsage.isSafePoolName("pool-1_2.3"));
        assertTrue(BtrfsUsage.probe("cow; rm -rf /").isEmpty());     // never shells out on a bad name
        assertTrue(BtrfsUsage.probe("../../etc").isEmpty());
    }

    @Test
    void probeReturnsEmptyMapForNullPool() {
        assertEquals(Map.of(), BtrfsUsage.probe(null));
    }

    // --- qgroup accounting status: the trust gate in front of every rfer/exclusive read ---

    @Test
    void parseStatusReadsTheAgentReply() {
        var s = BtrfsUsage.parseStatus("enabled=1\ninconsistent=1\nmode=qgroup\ndrop_subtree_threshold=3\n");
        assertTrue(s.available());
        assertTrue(s.enabled());
        assertTrue(s.inconsistent());
        assertTrue(s.untrusted());
        assertEquals("qgroup", s.mode());
        assertEquals(3, s.dropSubtreeThreshold());

        var ok = BtrfsUsage.parseStatus("enabled=1\ninconsistent=0\nmode=squota\ndrop_subtree_threshold=8");
        assertTrue(ok.available());
        assertFalse(ok.untrusted());
        assertEquals("squota", ok.mode());
    }

    @Test
    void parseStatusTreatsUnknownAsUnavailableNeverAsTrusted() {
        // An agent that predates the verb, a bad-pool rejection, or an "available=0" reply (quota off /
        // no sysfs attributes) all mean "can't assess": behave as before the check existed.
        for (var reply : new String[] {"error: unknown verb", "error: bad pool name", "available=0", "", "garbage"}) {
            var s = BtrfsUsage.parseStatus(reply);
            assertFalse(s.available(), reply);
            assertFalse(s.untrusted(), reply);
        }
        assertFalse(BtrfsUsage.parseStatus(null).available());
    }

    @Test
    void parseStatusToleratesMissingOptionalKeys() {
        var s = BtrfsUsage.parseStatus("enabled=1\ninconsistent=0");
        assertTrue(s.available());
        assertEquals("", s.mode());
        assertEquals(-1, s.dropSubtreeThreshold());
        var bad = BtrfsUsage.parseStatus("enabled=1\ninconsistent=0\ndrop_subtree_threshold=lots");
        assertEquals(-1, bad.dropSubtreeThreshold());
    }

    @Test
    void parseDetailedExtractsUuidsCustomVolumesImagesSnapshotsAndPending() {
        var qgroup = """
                Qgroupid         Referenced        Exclusive
                --------         ----------        ---------
                0/256            135000000            16384
                0/257           3000000000         20000000
                0/258           3500000000        230000000
                0/259           1200000000       1200000000
                0/260            135000000            16384
                0/261            100000000         50000000
                0/999            400000000        400000000   <under deletion>
                """;
        var subvols = """
                ID 256 gen 10 top level 5 parent_uuid aaa0-img uuid uuu1-min path storage-pools/cow/containers/tpl-minimal
                ID 257 gen 11 top level 5 parent_uuid uuu1-min uuid uuu2-base path storage-pools/cow/containers/tpl-isx-base
                ID 258 gen 12 top level 5 parent_uuid uuu-deleted uuid uuu3-inst path storage-pools/cow/containers/isx-claude-1
                ID 259 gen 13 top level 5 parent_uuid - uuid uuu4-dnf path storage-pools/cow/custom/default_dnf-cache
                ID 260 gen 14 top level 5 parent_uuid - uuid aaa0-img path storage-pools/cow/images/deadbeef
                ID 261 gen 15 top level 5 parent_uuid uuu2-base uuid uuu5-snap path storage-pools/cow/containers-snapshots/tpl-isx-base/snap0
                ID 262 gen 16 top level 256 parent_uuid - uuid uuu6-nested path storage-pools/cow/containers/tpl-minimal/var/lib/incus/storage-pools/cow/containers/nested
                """;
        var snap = BtrfsUsage.parseDetailed(qgroup, subvols, "cow");
        assertTrue(snap.hasUuids());
        assertEquals(3, snap.instances().size());
        assertEquals("uuu1-min", snap.instances().get(0).uuid());
        assertEquals("aaa0-img", snap.instances().get(0).parentUuid());
        assertEquals("uuu-deleted", snap.instances().get(2).parentUuid());
        assertEquals(3_500_000_000L, snap.instances().get(2).referencedBytes());
        assertEquals(230_000_000L, snap.instances().get(2).exclusiveBytes());

        assertEquals(1, snap.customVolumes().size());
        assertEquals("default_dnf-cache", snap.customVolumes().get(0).name());
        assertEquals("", snap.customVolumes().get(0).parentUuid());
        assertEquals(1_200_000_000L, snap.customVolumes().get(0).referencedBytes());

        assertEquals(1, snap.images().size());
        assertEquals("aaa0-img", snap.images().get(0).uuid());

        assertEquals(1, snap.snapshots().size());
        assertEquals("tpl-isx-base/snap0", snap.snapshots().get(0).name());

        assertEquals(1, snap.pendingCleanup().subvolumes());
        assertEquals(400_000_000L, snap.pendingCleanup().referencedBytes());
    }

    @Test
    void parseDetailedFallsBackGracefullyWithoutUuids() {
        var snap = BtrfsUsage.parseDetailed(QGROUP, SUBVOLS, "cow");
        assertFalse(snap.hasUuids());
        assertEquals(3, snap.instances().size());
        assertEquals("", snap.instances().get(0).uuid());
        assertEquals("", snap.instances().get(0).parentUuid());
        assertEquals(1, snap.images().size());
        assertEquals(1, snap.snapshots().size());
    }

    @Test
    void quotaOffIsNotUntrusted() {
        // Quotas disabled: nothing to repair, and the rfer probe fails on its own (the pre-existing
        // "no stamp" path). Only a positively-inconsistent, enabled pool counts as untrusted.
        var s = BtrfsUsage.parseStatus("enabled=0\ninconsistent=0");
        assertTrue(s.available());
        assertFalse(s.untrusted());
        assertFalse(BtrfsUsage.parseStatus("enabled=0\ninconsistent=1").untrusted());
    }

    // --- process timeout: this path runs on the TUI reload, so it must never block ---

    @Test
    @org.junit.jupiter.api.Timeout(20)
    void timeoutIsEnforcedEvenWhenTheChildHoldsItsPipeOpen() throws Exception {
        // The regression: a child that writes some output and then hangs without closing stdout.
        // Reading stdout inline with readAllBytes() blocks until EOF, so the bounded wait was never
        // reached and the caller (TUI reload, post-delete repair trigger) hung for as long as the
        // child lived. Draining both streams off-thread is what makes the timeout real.
        var cmd = java.util.List.of("sh", "-c", "echo partial; sleep 60");
        var started = System.nanoTime();
        var result = BtrfsUsage.runProcess(cmd, java.time.Duration.ofMillis(500), null);
        var elapsedSeconds = (System.nanoTime() - started) / 1_000_000_000.0;

        assertNull(result, "a child that outlives the timeout must yield no result");
        assertTrue(elapsedSeconds < 15,
                "must give up near the 500 ms timeout, not wait for the child; took " + elapsedSeconds + "s");
    }

    /**
     * {@code sudo} forks the command it runs, so killing it on a timeout leaves the root
     * {@code btrfs} alive with both pipes open (review, #2061). Here {@code sh} stands in for sudo
     * and its background {@code sleep} for btrfs: the caller must still be back within the timeout
     * and the bounded stop and drain, not when the grandchild ends.
     */
    @Test
    @org.junit.jupiter.api.Timeout(20)
    void timeoutIsEnforcedWhenAGrandchildHoldsThePipesAfterTheChildIsKilled() {
        var cmd = java.util.List.of("sh", "-c", "sleep 30 & wait");
        var started = System.nanoTime();
        var result = BtrfsUsage.runProcess(cmd, java.time.Duration.ofMillis(500), null);
        var elapsedSeconds = (System.nanoTime() - started) / 1_000_000_000.0;

        assertNull(result, "a timed-out child yields no result");
        assertTrue(elapsedSeconds < 5,
                "must return after the 500 ms timeout and the bounded stop and drain, not after the grandchild's 30 s; took "
                        + elapsedSeconds + "s");
    }

    @Test
    @org.junit.jupiter.api.Timeout(20)
    void capturesBothStreamsAndExitCodeOfAWellBehavedProcess() {
        var result = BtrfsUsage.runProcess(java.util.List.of("sh", "-c", "echo to-stdout; echo to-stderr >&2; exit 3"),
                java.time.Duration.ofSeconds(10), null);
        assertEquals(3, result.exit());
        assertEquals("to-stdout", result.stdout().strip());
        assertEquals("to-stderr", result.stderr().strip());   // stderr drives the "in progress" check
    }

    @Test
    @org.junit.jupiter.api.Timeout(20)
    void largeOutputDoesNotDeadlockOnAFullPipe() {
        // Both streams must be drained concurrently: a child filling one pipe while the parent reads
        // the other would deadlock if either were left unread.
        var result = BtrfsUsage.runProcess(java.util.List.of("sh", "-c", "seq 1 200000; seq 1 200000 >&2"),
                java.time.Duration.ofSeconds(15), null);
        assertEquals(0, result.exit());
        assertTrue(result.stdout().endsWith("200000\n"), "stdout must be captured in full");
        assertTrue(result.stderr().endsWith("200000\n"), "stderr's tail must be captured");
    }

    // --- opportunistic throttle: a burst of deletes must cost one check, not one per instance ---

    @Test
    void burstOfDeletesRunsOneCheckNotOnePerDelete() {
        BtrfsUsage.resetThrottleStateForTest();
        var lookups = new java.util.concurrent.atomic.AtomicInteger();
        // Simulate `isx clean` deleting 10 failed builds back to back. The supplier stands in for
        // the caller's pool lookup (an Incus API call) and must not be invoked when throttled.
        for (int i = 0; i < 10; i++) {
            BtrfsUsage.repairIfInconsistentThrottled(() -> { lookups.incrementAndGet(); return null; });
        }
        assertEquals(1, lookups.get(), "a burst of deletes must collapse to a single check");
    }

    @Test
    void throttledCheckSkipsTheExpensivePoolLookupEntirely() {
        BtrfsUsage.resetThrottleStateForTest();
        var first = BtrfsUsage.repairIfInconsistentThrottled(() -> null);
        var second = BtrfsUsage.repairIfInconsistentThrottled(() -> {
            throw new AssertionError("pool lookup must not run while throttled");
        });
        assertTrue(first.isEmpty());        // null pool -> no status, but the check did run
        assertTrue(second.isEmpty());
    }

    @Test
    void consecutiveTriggerBudgetResetsOnceAccountingReadsConsistent() {
        // The budget bounds a *stuck* repair. A long-lived TUI session legitimately repairs many
        // times over a day, so observing consistent accounting must clear the count — otherwise
        // auto-repair silently stops working after MAX_RESCAN_TRIGGERS for the rest of the session.
        BtrfsUsage.resetThrottleStateForTest();
        assertEquals(0, BtrfsUsage.rescanTriggerCountForTest());
        // A name that fails the safety check yields UNAVAILABLE on any host, regardless of
        // the host filesystem (a safe-but-nonexistent name can resolve to the root btrfs mount
        // inside btrfs containers, returning the root's qgroup state instead of UNAVAILABLE).
        BtrfsUsage.repairIfInconsistent("not/a/pool");
        assertEquals(0, BtrfsUsage.rescanTriggerCountForTest());
    }

    @Test
    void statusAndRescanRejectUnsafePoolNames() {
        assertFalse(BtrfsUsage.status("cow; rm -rf /").available());   // never shells out / hits the agent
        assertFalse(BtrfsUsage.rescan("../../etc"));
        assertFalse(BtrfsUsage.status(null).available());
        assertFalse(BtrfsUsage.repairIfInconsistent(null).untrusted());
    }

    // Captured on Incus 6.23 / kernel 7.3 / btrfs-progs 7.1 (#2061). 517 to 521 are copies of a
    // 2.7 GiB instance just deleted with `incus delete`, not yet freed by btrfs-cleaner. 682 was
    // freed already (`btrfs subvolume sync` had returned): its qgroup outlives it until a later
    // commit, with its referenced bytes unchanged.
    private static final String QGROUP_UNDER_DELETION = """
            Qgroupid    Referenced    Exclusive  Max referenced  Max exclusive   Path\s
            --------    ----------    ---------  --------------  -------------   ----\s
            0/5              16384        16384            none           none   <toplevel>
            0/257        122187776       282624            none           none   containers/tpl-minimal
            0/258            16384        16384            none           none   custom/default_dnf-cache
            0/259       2916741120        16384            none           none   containers/workbench
            0/517       2916741120        53248    100000000000           none   <under deletion>
            0/518       2916741120        53248    100000000000           none   <under deletion>
            0/521       2916741120        16384    100000000000           none   <under deletion>
            0/682       2917625856        16384    100000000000           none   <stale>
            """;

    @Test
    void countsOnlyTheQgroupsOfSubvolumesStillBeingFreed() {
        assertEquals(new BtrfsUsage.PendingCleanup(3, 3 * 2916741120L, 2 * 53248 + 16384),
                BtrfsUsage.parsePendingCleanup(QGROUP_UNDER_DELETION));
    }

    @Test
    void aQgroupLeftAfterTheCleanerFinishedIsNoBacklog() {
        var freed = QGROUP_UNDER_DELETION.lines().filter(l -> !l.endsWith("<under deletion>"))
                .reduce("", (a, l) -> a + l + "\n");
        assertEquals(BtrfsUsage.PendingCleanup.NONE, BtrfsUsage.parsePendingCleanup(freed));
        // A btrfs-progs that prints no path column cannot say, so it reports nothing
        assertEquals(BtrfsUsage.PendingCleanup.NONE, BtrfsUsage.parsePendingCleanup(QGROUP));
        assertEquals(BtrfsUsage.PendingCleanup.NONE, BtrfsUsage.parsePendingCleanup(""));
    }

    /** Which pools isx gives threshold 0 before a delete, and which it then settles (#2061). */
    @Test
    void onlyFullAccountingTracesDropsAndOnlyThresholdZeroSkipsThem() {
        var full = new BtrfsUsage.QgroupStatus(true, true, false, "qgroup", 3);
        assertTrue(full.tracesDrops());
        assertFalse(full.skipsDropAccounting());
        var skipping = new BtrfsUsage.QgroupStatus(true, true, false, "qgroup", 0);
        assertFalse(skipping.tracesDrops());
        assertTrue(skipping.skipsDropAccounting());
        // A kernel that reports no mode has only full accounting; one with no threshold traces every drop
        assertTrue(new BtrfsUsage.QgroupStatus(true, true, false, "", -1).tracesDrops());
        for (var none : List.of(new BtrfsUsage.QgroupStatus(true, true, false, "squota", 3),
                new BtrfsUsage.QgroupStatus(true, true, false, "squota", 0),
                new BtrfsUsage.QgroupStatus(true, false, false, "", 3), BtrfsUsage.QgroupStatus.UNAVAILABLE)) {
            assertFalse(none.tracesDrops(), none.toString());
            assertFalse(none.skipsDropAccounting(), none.toString());
        }
    }

    @Test
    void onlyAFilesystemUuidNamesTheThresholdFile() {
        assertTrue(BtrfsUsage.isFsid("4e47dfd0-7cd8-4069-893a-3410114af64f"));
        for (var bad : new String[]{null, "", "*", "4e47dfd0-7cd8-4069-893a-3410114af64f /etc/shadow", "../x",
                "4E47DFD0-7CD8-4069-893A-3410114AF64F"}) {
            assertFalse(BtrfsUsage.isFsid(bad), String.valueOf(bad));
        }
        assertEquals("/sys/fs/btrfs/4e47dfd0-7cd8-4069-893a-3410114af64f/qgroups/drop_subtree_threshold",
                BtrfsUsage.dropThresholdPath("4e47dfd0-7cd8-4069-893a-3410114af64f"));
    }

    /**
     * The agent's settle runs detached, so on macOS only the agent knows whether one still holds the
     * pool at 0 (#2436): its answer, not the read before it, says what this delete put at 0.
     */
    @Test
    void theAgentsAnswerSaysWhatTheSettlePutsBack() {
        var at3 = new BtrfsUsage.QgroupStatus(true, true, false, "qgroup", 3);
        var at0 = at3.withDropSubtreeThreshold(0);
        // The threshold the agent found under its lock, even when the host read 0 during a settle
        var set = BtrfsUsage.agentDropAccounting(at0, "ok 3");
        assertTrue(set.status().skipsDropAccounting());
        assertEquals(3, set.restoreTo());
        // 0 under the agent's lock was left by a killed isx: never put back, but still settled
        var left = BtrfsUsage.agentDropAccounting(at0, "ok 0");
        assertTrue(left.status().skipsDropAccounting());
        assertEquals(-1, left.restoreTo());
        // An agent that predates the lock answers a bare ok, and the read stands in
        assertEquals(3, BtrfsUsage.agentDropAccounting(at3, "ok").restoreTo());
        assertEquals(-1, BtrfsUsage.agentDropAccounting(at0, "ok").restoreTo());
        // Refused: nothing set, and a pool read at 0 is another delete's, so this one is not settled
        for (var reply : List.of(BtrfsUsage.AGENT_SETTLING, BtrfsUsage.AGENT_RESCANNING, "", "ok 9", "ok 33", "error: no qgroups")) {
            assertFalse(BtrfsUsage.agentDropAccounting(at0, reply).status().skipsDropAccounting(), reply);
            var kept = BtrfsUsage.agentDropAccounting(at3, reply);
            assertEquals(at3, kept.status(), reply);
            assertEquals(-1, kept.restoreTo(), reply);
        }
    }

    /** A busy agent is asked again, for as long as a Linux delete would wait for the same thing (#2436). */
    @Test
    void aBusyAgentIsAskedAgainUntilItsWaitRunsOut() {
        var lockWait = java.time.Duration.ofSeconds(300);
        var rescanWait = java.time.Duration.ofSeconds(60);
        long[] now = {0};
        java.util.function.LongSupplier clock = () -> now[0];
        Runnable pause = () -> now[0] += java.time.Duration.ofSeconds(2).toNanos();
        // A settle that releases the lock after three busy answers
        var replies = new java.util.ArrayDeque<>(List.of(BtrfsUsage.AGENT_SETTLING, BtrfsUsage.AGENT_SETTLING,
                BtrfsUsage.AGENT_RESCANNING, "ok 3"));
        assertEquals("ok 3", BtrfsUsage.skipDropsOnAgent(() -> java.util.Optional.of(replies.poll()), clock, lockWait, rescanWait, pause));
        assertTrue(replies.isEmpty());
        // A settle that never lets go, or a rescan that never ends: each gives up at its own wait
        now[0] = 0;
        int[] asked = {0};
        assertEquals(BtrfsUsage.AGENT_SETTLING, BtrfsUsage.skipDropsOnAgent(() -> {
            asked[0]++;
            return java.util.Optional.of(BtrfsUsage.AGENT_SETTLING);
        }, clock, lockWait, rescanWait, pause));
        assertEquals(151, asked[0]);
        now[0] = 0;
        asked[0] = 0;
        assertEquals(BtrfsUsage.AGENT_RESCANNING, BtrfsUsage.skipDropsOnAgent(() -> {
            asked[0]++;
            return java.util.Optional.of(BtrfsUsage.AGENT_RESCANNING);
        }, clock, lockWait, rescanWait, pause));
        assertEquals(31, asked[0]);
        // Any other answer, no answer included, is final at once
        asked[0] = 0;
        assertEquals("", BtrfsUsage.skipDropsOnAgent(() -> {
            asked[0]++;
            return java.util.Optional.empty();
        }, clock, lockWait, rescanWait, pause));
        assertEquals(1, asked[0]);
    }
}
