package dev.incusspawn.incus;

import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;

import static org.junit.jupiter.api.Assertions.*;

class MetadataTest {

    /** #3224: what a build may delete under its names, by the stamp it wrote, or the marks an older isx left. */
    @Test
    void onlyABuildsOwnInstanceIsMadeByBuild() {
        // Stamped by the request that made it, under this name
        assertTrue(made("web-rebuilding", java.util.Map.of(Metadata.BUILD_NAME, "web-rebuilding")));
        assertTrue(made("web-failed-build", java.util.Map.of(Metadata.BUILD_NAME, "web-failed-build")));
        // A template keeps its stamp after its swap renamed it; renamed again by a person, likewise
        assertFalse(made("web-rebuilding", java.util.Map.of(Metadata.BUILD_NAME, "x-rebuilding",
                Metadata.UNTRUSTED_LINEAGE, Metadata.UNTRUSTED_BUILDING)));
        // An older isx's: its temporary copy untrusted from its first request, its failed build typed so
        assertTrue(made("web-rebuilding", java.util.Map.of(Metadata.TYPE, Metadata.TYPE_BASE,
                Metadata.UNTRUSTED_LINEAGE, Metadata.UNTRUSTED_BUILDING)));
        assertTrue(made("web-rebuilding", java.util.Map.of(Metadata.UNTRUSTED_LINEAGE, Metadata.TYPE_PROJECT)));
        assertTrue(made("web-failed-build", java.util.Map.of(Metadata.TYPE, Metadata.TYPE_FAILED_BUILD, Metadata.PARENT, "web")));
        assertFalse(made("web-failed-build", java.util.Map.of(Metadata.TYPE, Metadata.TYPE_FAILED_BUILD, Metadata.PARENT, "app")));
        // An older isx's promotion that renamed it and then failed to type it
        assertTrue(made("web-failed-build", java.util.Map.of(Metadata.TYPE, Metadata.TYPE_BASE,
                Metadata.UNTRUSTED_LINEAGE, Metadata.UNTRUSTED_BUILDING)));
        assertFalse(made("web-failed-build", java.util.Map.of(Metadata.UNTRUSTED_LINEAGE, Metadata.TYPE_PROJECT)));
        // A promotion stopped between its rename and the stamp's write: typed, still named for its build
        assertTrue(made("web-failed-build", java.util.Map.of(Metadata.BUILD_NAME, "web-rebuilding",
                Metadata.TYPE, Metadata.TYPE_FAILED_BUILD, Metadata.PARENT, "web")));
        // A person's branch, of an untrusted template included, and an instance isx knows nothing of
        assertFalse(made("web-rebuilding", java.util.Map.of(Metadata.TYPE, Metadata.TYPE_CLONE,
                Metadata.UNTRUSTED_LINEAGE, Metadata.TYPE_PROJECT)));
        assertFalse(made("web-failed-build", java.util.Map.of(Metadata.TYPE, Metadata.TYPE_CLONE, Metadata.PARENT, "web")));
        assertFalse(made("web-rebuilding", java.util.Map.of()));
    }

    private static boolean made(String name, java.util.Map<String, String> config) {
        return Metadata.madeByBuild(name, config::get);
    }

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 9, 25, 8, 0, 0);

    private static String stamp(LocalDateTime t) {
        return t.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME);
    }

    @Test
    void nowReturnsIsoDateTime() {
        var result = Metadata.now();
        // Should parse as ISO_LOCAL_DATE_TIME without exception
        var parsed = LocalDateTime.parse(result, DateTimeFormatter.ISO_LOCAL_DATE_TIME);
        assertNotNull(parsed);
    }

    @Test
    void ageDescriptionJustNow() {
        assertEquals("just now", Metadata.ageDescription(stamp(NOW.plusSeconds(5)), NOW.plusSeconds(40)));
    }

    @Test
    void ageDescriptionTicksOverAtTheMinuteBoundary() {
        // Created at 07:59:50: one calendar minute later it's "1 min ago", even though only 10s
        // passed -- the text must change exactly when the view re-renders it, not mid-minute.
        var created = stamp(NOW.minusSeconds(10));
        assertEquals("just now", Metadata.ageDescription(created, NOW.minusSeconds(1)));
        assertEquals("1 min ago", Metadata.ageDescription(created, NOW));
    }

    @Test
    void ageDescriptionStampAheadOfClockReadsJustNow() {
        assertEquals("just now", Metadata.ageDescription(stamp(NOW.plusMinutes(2)), NOW));
    }

    @Test
    void ageDescriptionMinutes() {
        assertEquals("1 min ago", Metadata.ageDescription(stamp(NOW.minusMinutes(1)), NOW));
        assertEquals("59 min ago", Metadata.ageDescription(stamp(NOW.minusMinutes(59)), NOW));
    }

    @Test
    void ageDescriptionHours() {
        assertEquals("1h ago", Metadata.ageDescription(stamp(NOW.minusMinutes(60)), NOW));
        assertEquals("23h ago", Metadata.ageDescription(stamp(NOW.minusHours(24).plusMinutes(1)), NOW));
    }

    @Test
    void ageDescriptionLastNightIsHoursNotAWallClockTime() {
        // The motivating case: built at 21:20 yesterday, viewed at 08:00. The old wording read
        // "today 21:20:00" if rendered before midnight and never updated.
        assertEquals("10h ago", Metadata.ageDescription(stamp(NOW.minusDays(1).withHour(21).withMinute(20)), NOW));
    }

    @Test
    void ageDescriptionDaysAgo() {
        assertEquals("1 day ago", Metadata.ageDescription(stamp(NOW.minusDays(1)), NOW));
        assertEquals("4 days ago", Metadata.ageDescription(stamp(NOW.minusDays(4)), NOW));
    }

    @Test
    void ageDescriptionWeeksAgo() {
        assertEquals("1 week ago", Metadata.ageDescription(stamp(NOW.minusDays(7)), NOW));
        assertEquals("2 weeks ago", Metadata.ageDescription(stamp(NOW.minusDays(14)), NOW));
    }

    @Test
    void ageDescriptionMonthsAgo() {
        assertEquals("1 month ago", Metadata.ageDescription(stamp(NOW.minusDays(30)), NOW));
        assertEquals("3 months ago", Metadata.ageDescription(stamp(NOW.minusDays(90)), NOW));
    }

    @Test
    void ageDescriptionLegacyDateOnlyUsesCalendarDays() {
        // A date-only stamp has no time of day, so it must not be rendered as "8h ago".
        assertEquals("today", Metadata.ageDescription("2026-09-25", NOW));
        assertEquals("yesterday", Metadata.ageDescription("2026-09-24", NOW));
        assertEquals("3 days ago", Metadata.ageDescription("2026-09-22", NOW));
    }

    @Test
    void ageDescriptionInvalid() {
        assertEquals("unknown", Metadata.ageDescription("not-a-date", NOW));
    }

    @Test
    void ageDescriptionOnlyChangesWhenRefreshKeyDoes() {
        var created = stamp(NOW.minusHours(3).minusSeconds(17));
        var t = NOW.withSecond(1);
        var key = Metadata.ageRefreshKey(t);
        for (int s = 1; s < 60; s++) {
            var later = t.withSecond(s);
            assertEquals(key, Metadata.ageRefreshKey(later));
            assertEquals(Metadata.ageDescription(created, t), Metadata.ageDescription(created, later));
        }
        assertNotEquals(key, Metadata.ageRefreshKey(t.plusMinutes(1)));
    }

    @Test
    void createdIsoIsAnInstantToTheSecond() {
        var zone = java.time.ZoneOffset.ofHours(2);
        assertEquals("2026-10-05T10:15:30+02:00", Metadata.createdIso("2026-10-05T10:15:30.123456789", zone));
        assertEquals("2026-10-05T11:00:00+02:00", Metadata.createdIso("2026-10-05T11:00", zone));
        assertEquals("2026-09-01", Metadata.createdIso("2026-09-01", zone), "a legacy date-only stamp stays a date");
        assertNull(Metadata.createdIso("garbleTd", zone), "an unreadable stamp is null, never passed through");
        assertNull(Metadata.createdIso("yesterday", zone));
        assertNull(Metadata.createdIso("", zone));
    }
}
