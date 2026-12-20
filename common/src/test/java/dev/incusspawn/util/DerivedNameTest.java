package dev.incusspawn.util;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;

class DerivedNameTest {

    private static final DerivedName.Kind HOTPLUG = DerivedName.HOTPLUG_DEVICE;

    /** What Incus takes as a device name ({@code validate.IsDeviceName}). */
    private static final Pattern INCUS_DEVICE_NAME = Pattern.compile("[A-Za-z0-9._-]{1,64}");
    private static final Pattern LOWER_BASE32 = Pattern.compile("[a-z2-7]+");

    @Test
    void aNameTheTargetTakesIsKept() {
        assertEquals("dl-file-maven-3", HOTPLUG.of("dl-file-maven-3"));
        assertEquals("dl-maven.3", HOTPLUG.of("dl-maven.3"));
    }

    @Test
    void whatTheTargetForbidsIsEscapedNotFolded() {
        assertEquals("dl-a_2fb", HOTPLUG.of("dl-a/b"));
        assertEquals("dl-a_5fb", HOTPLUG.of("dl-a_b"));
        assertEquals("dl-_c3_a9", HOTPLUG.of("dl-é"));
    }

    @Test
    void distinctInputsNeverMeet() {
        var inputs = List.of(
                // punctuation
                "dl-a.b", "dl-a-b", "dl-a_b", "dl-a/b", "dl-a b", "dl-a_2eb", "dl-a_2fb", "dl-a__b",
                // case
                "dl-Maven", "dl-maven", "dl-MAVEN",
                // separators and empty parts
                "dl-", "dl--", "dl-\n", "dl-a\n0", "dl-a\n1", "dl-a0", "dl-a-0",
                // long inputs that differ only after the cut, or only in case after it
                "dl-file-" + "x".repeat(40) + "a", "dl-file-" + "x".repeat(40) + "b",
                "dl-file-" + "x".repeat(40) + "B",
                // a readable form one short of the limit, at the limit, and one past it
                "x".repeat(29), "x".repeat(30), "x".repeat(31),
                // a readable input shaped like a hashed form
                "ref-" + DerivedName.hash("ref-a"), "ref-a" + "x".repeat(40));
        var seen = new HashMap<String, String>();
        for (var input : inputs) {
            var name = HOTPLUG.of(input);
            var other = seen.put(name, input);
            assertNull(other, () -> "'" + other + "' and '" + input + "' both became " + name);
        }
    }

    @Test
    void everyNameFitsItsTarget() {
        assertThrows(IllegalArgumentException.class, () -> HOTPLUG.of(""));
        for (var input : List.of("a", "dl-" + "é".repeat(40), "x".repeat(29), "x".repeat(30), "y".repeat(500))) {
            var name = HOTPLUG.of(input);
            assertTrue(name.length() <= HOTPLUG.maxLength(), name);
            assertTrue(INCUS_DEVICE_NAME.matcher(name).matches(), name);
        }
    }

    @Test
    void aLongInputKeepsItsStartAndIsExactlyTheLimit() {
        var name = HOTPLUG.of("ref-isx-presentations-and-more");
        assertEquals(HOTPLUG.maxLength(), name.length(), name);
        assertTrue(name.startsWith("ref-"), name);
        assertTrue(name.endsWith(DerivedName.hash("ref-isx-presentations-and-more")), name);
    }

    @Test
    void theHashIs128BitsInLowerCaseBase32() {
        var hash = DerivedName.hash("https://github.com/Sanne/incus-spawn");
        assertEquals(DerivedName.HASH_LENGTH, hash.length());
        assertEquals(26, DerivedName.HASH_LENGTH);
        assertTrue(LOWER_BASE32.matcher(hash).matches(), hash);
        // Its last character holds the last 3 of the 128 bits and two zero bits.
        assertTrue("aeimquy4".indexOf(hash.charAt(hash.length() - 1)) >= 0, hash);
        assertNotEquals(hash, DerivedName.hash("https://github.com/Sanne/incus-spawn/"));
    }

    @Test
    void aKindMustHaveRoomForTheHash() {
        assertThrows(IllegalArgumentException.class, () -> new DerivedName.Kind("tiny", 20, ".-"));
        assertThrows(IllegalArgumentException.class, () -> new DerivedName.Kind("escaping", 64, "-_"));
        assertThrows(IllegalArgumentException.class, () -> new DerivedName.Kind("no dash", 64, "."));
    }

    @Test
    void caseApartKeepsALowerCaseNameAsItIs() {
        assertEquals("org/apache/maven/maven-core/3.9.9/maven-core-3.9.9.jar",
                DerivedName.caseApart("org/apache/maven/maven-core/3.9.9/maven-core-3.9.9.jar"));
        assertEquals("@types/node/-/node-20.0.0.tgz", DerivedName.caseApart("@types/node/-/node-20.0.0.tgz"));
    }

    @Test
    void caseApartNamesNeverMeetOnACaseInsensitiveDisk() {
        var inputs = List.of("JSONStream", "jsonstream", "JsonStream", "^json^stream", "^jsonstream",
                "^^jsonstream", "jsonstream^", "caf\u00e9", "cafe\u0301", "CAF\u00c9", "caf^{e9}", "a\u212a", "ak",
                "a\nb", "a^{a}b", "\ud83d\ude00", "\ud83d");
        var seen = new HashMap<String, String>();
        for (var input : inputs) {
            var name = DerivedName.caseApart(input);
            assertEquals(name.toLowerCase(java.util.Locale.ROOT), name, input);
            assertTrue(name.chars().allMatch(c -> c >= 0x20 && c <= 0x7e), name);
            var previous = seen.put(name, input);
            assertNull(previous, input + " and " + previous + " both became " + name);
        }
        assertEquals("^j^s^o^n^stream", DerivedName.caseApart("JSONStream"));
        assertEquals("caf^{e9}", DerivedName.caseApart("caf\u00e9"));
        assertEquals("^^", DerivedName.caseApart("^"));
    }
}
