package dev.incusspawn.incus;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ResourceLimitsTest {

    private static final long GIB = 1024L * 1024 * 1024;

    // MemTotal of an 8 GB, a 16 GB and a 96 GB host, as /proc/meminfo reads them, in bytes
    private static final long HOST_8 = 7_969_600L * 1024;
    private static final long HOST_16 = 16_024_228L * 1024;
    private static final long HOST_96 = 98_765_432L * 1024;

    @Test
    void aContainersCeilingIsEightyPercentOfTheHostToTheMib() {
        // #3372: 60% rounded down to whole GiB and written as decimal GB gave 49% on an 8 GB host
        assertEquals("6226MiB", ResourceLimits.containerMemoryLimitFor(HOST_8));
        assertEquals("12518MiB", ResourceLimits.containerMemoryLimitFor(HOST_16));
        assertEquals("77160MiB", ResourceLimits.containerMemoryLimitFor(HOST_96));
        assertEquals("4GiB", ResourceLimits.containerMemoryLimitFor(-1));
    }

    @Test
    void aContainerMaySwapUpToTheHostsRam() {
        assertEquals("7782MiB", ResourceLimits.containerSwapLimitFor(HOST_8));
        assertEquals("96450MiB", ResourceLimits.containerSwapLimitFor(HOST_96));
        assertEquals("16GiB", ResourceLimits.containerSwapLimitFor(16 * GIB));
        assertNull(ResourceLimits.containerSwapLimitFor(-1), "no size to give without the host's RAM");
    }

    @Test
    void aContainerOnAMacGetsTheShareAsAPercentage() {
        // #3569: Incus works it out from the VM's RAM. A size from the Mac's RAM was more than the VM has
        assertEquals("80%", ResourceLimits.adaptiveMemoryLimit(true));
    }

    @Test
    void aContainerOnAMacGetsNoSwapSize() {
        // The appliance's Incus refuses a swap size beside a memory limit, so every branch failed (#3372)
        assertNull(ResourceLimits.containerSwapLimit(true));
    }

    // vmCpusFor(host CPUs, the top tier's physical cores on a hybrid host, else 0)

    @Test
    void aHomogeneousHostGetsItsCpusButTwoUpToEight() {
        // A 16-core, 32-thread desktop
        assertEquals(8, ResourceLimits.vmCpusFor(32, 0));
        // A 4-core, 8-thread host keeps 6: its cores do not limit it, only a hybrid's top tier does
        assertEquals(6, ResourceLimits.vmCpusFor(8, 0));
        // A 4-core host without SMT
        assertEquals(2, ResourceLimits.vmCpusFor(4, 0));
    }

    @Test
    void aHybridHostIsAlsoLimitedToItsTopTiersPhysicalCores() {
        // 6 P-cores among 22 threads, an i7-12700H's shape
        assertEquals(6, ResourceLimits.vmCpusFor(22, 6));
    }

    @Test
    void aHybridHostWithMoreThanEightTopTierCoresIsCappedAtEight() {
        // An i9-13900K: 8 P-cores among 32 threads; a 12-P-core part
        assertEquals(8, ResourceLimits.vmCpusFor(32, 8));
        assertEquals(8, ResourceLimits.vmCpusFor(40, 12));
    }

    @Test
    void anUnknownTopologyFollowsTheHomogeneousRule() {
        // A hybrid whose tiers cannot be told apart reports hybridTopTier 0
        // (CpuInfoTest#anUndetectableHybridIsTreatedAsHomogeneous): an i7-12700H's 20 threads
        // then give min(8, 18), not its 6 P-cores
        assertEquals(8, ResourceLimits.vmCpusFor(20, 0));
    }

    @Test
    void vmCpusNeverFallBelowOne() {
        assertEquals(1, ResourceLimits.vmCpusFor(2, 0));
        assertEquals(1, ResourceLimits.vmCpusFor(1, 1));
    }

    @Test
    void vmMemoryIsAQuarterOfTheHost() {
        assertEquals("8GiB", ResourceLimits.vmMemoryLimitFor(32 * GIB));
    }

    @Test
    void vmMemoryIsCappedSoSeveralVmsFitOnALargeHost() {
        assertEquals("16GiB", ResourceLimits.vmMemoryLimitFor(92 * GIB));
        assertEquals("16GiB", ResourceLimits.vmMemoryLimitFor(512 * GIB));
    }

    @Test
    void vmMemoryHasAFloorOnSmallHosts() {
        assertEquals("4GiB", ResourceLimits.vmMemoryLimitFor(8 * GIB));
    }

    @Test
    void vmMemoryFloorNeverExceedsSixtyPercentOnTinyHosts() {
        assertEquals("2457MiB", ResourceLimits.vmMemoryLimitFor(4 * GIB));
    }

    @Test
    void vmMemoryFallsBackToTheFloorWhenHostMemoryIsUnknown() {
        assertEquals("4GiB", ResourceLimits.vmMemoryLimitFor(-1));
    }

    // vmMemoryLimitFor(host RAM, what the template's tools are expected to need), #2355

    @Test
    void aVmIsRaisedToItsToolsNeedRoundedUpToAWholeGib() {
        // 32 GiB host: default 8 GiB, need 10.2 GiB
        assertEquals("11GiB", ResourceLimits.vmMemoryLimitFor(32 * GIB, 10 * GIB + GIB / 5));
    }

    @Test
    void aNeedBelowTheDefaultKeepsTheDefault() {
        assertEquals("8GiB", ResourceLimits.vmMemoryLimitFor(32 * GIB, 3 * GIB));
        assertEquals("8GiB", ResourceLimits.vmMemoryLimitFor(32 * GIB, 0));
    }

    @Test
    void theRaiseStopsAt60PercentOfTheHost() {
        // 16 GiB host: 60% is 9.6 GiB, below a 12 GiB need
        assertEquals("9830MiB", ResourceLimits.vmMemoryLimitFor(16 * GIB, 12 * GIB));
    }

    @Test
    void aHostOfUnknownSizeGetsNoRaise() {
        // There is no share of it to cap the raise at, so a 64 GiB heap cannot ask for a 66 GiB VM
        assertEquals("4GiB", ResourceLimits.vmMemoryLimitFor(-1, 66 * GIB));
    }
}
