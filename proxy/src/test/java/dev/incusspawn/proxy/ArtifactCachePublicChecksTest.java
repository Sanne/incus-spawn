package dev.incusspawn.proxy;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** The map of when each manifest was last checked for being public stays bounded. */
class ArtifactCachePublicChecksTest {

    @Test
    void aFullMapDropsTheCheckLongestAgoAndKeepsEveryOtherInterval() {
        var handler = new ArtifactCacheHandler(null, null);
        long start = 1_000_000_000L;
        for (int i = 0; i < ArtifactCacheHandler.MAX_PUBLIC_CHECKS; i++) {
            assertTrue(handler.claimPublicCheck("m" + i, start + i));
        }
        long later = start + ArtifactCacheHandler.MAX_PUBLIC_CHECKS + TimeUnit.MINUTES.toNanos(1);

        assertTrue(handler.claimPublicCheck("new", later), "a manifest never checked is checked");
        assertEquals(ArtifactCacheHandler.MAX_PUBLIC_CHECKS, handler.publicChecks.size());
        assertFalse(handler.publicChecks.containsKey("m0"), "the oldest check gave way");
        assertFalse(handler.claimPublicCheck("m1", later), "the others keep their interval");
        assertFalse(handler.claimPublicCheck("new", later), "nor is the new one checked again");
    }

    @Test
    void expiredChecksGoFirst() {
        var handler = new ArtifactCacheHandler(null, null);
        long start = 1_000_000_000L;
        for (int i = 0; i < ArtifactCacheHandler.MAX_PUBLIC_CHECKS; i++) {
            assertTrue(handler.claimPublicCheck("m" + i, start + (i == 5 ? 0 : TimeUnit.HOURS.toNanos(5))));
        }
        long later = start + TimeUnit.HOURS.toNanos(6) + 1;

        assertTrue(handler.claimPublicCheck("new", later));
        assertFalse(handler.publicChecks.containsKey("m5"), "the expired check is removed");
        assertTrue(handler.publicChecks.containsKey("m0"));
    }
}
