package dev.incusspawn;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class PlatformTest {

    /**
     * A JVM's {@code os.name} is whatever its command line says, so on Linux it must not make isx
     * take macOS's role, whose proxy identifies a caller by its proof without its address (#1800).
     */
    @Test
    void anOsNameOverrideOnLinuxStaysLinux(@TempDir Path dir) throws Exception {
        var ostype = Files.writeString(dir.resolve("ostype"), "Linux\n");
        var plist = Files.writeString(dir.resolve("SystemVersion.plist"), "<plist/>");
        assertEquals("linux", Platform.osName("Mac OS X", ostype, dir.resolve("absent")));
        assertEquals("linux", Platform.osName("Mac OS X", ostype, plist), "the kernel outweighs a planted plist");
        assertEquals("linux", Platform.osName("Linux", ostype, dir.resolve("absent")));
    }

    @Test
    void macOsIsTakenOnlyWhereMacOsShows(@TempDir Path dir) throws Exception {
        var plist = Files.writeString(dir.resolve("SystemVersion.plist"), "<plist/>");
        var absent = dir.resolve("absent");
        assertEquals("mac os x", Platform.osName("Mac OS X", absent, plist));
        assertEquals("mac os x", Platform.osName("Mac OS X", Files.writeString(dir.resolve("ostype"), "Darwin\n"), plist));
        // A claim of macOS where neither shows: isx takes no role, and does not start
        assertThrows(IllegalStateException.class, () -> Platform.osName("Mac OS X", absent, absent));
        var dirOnly = Files.createDirectory(dir.resolve("dir"));
        assertThrows(IllegalStateException.class, () -> Platform.osName("Mac OS X", absent, dirOnly));
    }

    @Test
    void thisJvmHasTheRoleOfTheKernelItRunsOn() {
        assertEquals(Files.exists(Path.of("/proc/sys/kernel/ostype")), Platform.isLinux());
    }

    @Test
    void theFrontAppIsReadByItsWholeBundleId() {
        assertEquals("com.jetbrains.gateway", Platform.bundleIdIn("\"CFBundleIdentifier\"=\"com.jetbrains.gateway\"\n"));
        assertNull(Platform.bundleIdIn("\"CFBundleIdentifier\"=[ NULL ]\n"));
    }

    /** macOS 27's lsappinfo prints a block with {@code bundleID="<id>"} for {@code -only bundleid}. */
    @Test
    void theFrontAppIsReadFromMacOs27Output() {
        var front = """
                [ NULL ]  ASN:0x0-0xaf5af5: (in front)\s
                    bundleID="com.jetbrains.gateway"
                    bundle path=[ NULL ]\s
                    executable path=[ NULL ]\s
                 !cgsConnection !signalled type=[ NULL ]  flavor=[ NULL ]  Version=[ NULL ]  Arch=!!none\s
                """;
        assertEquals("com.jetbrains.gateway", Platform.bundleIdIn(front));
        assertNull(Platform.bundleIdIn(front.replace("\"com.jetbrains.gateway\"", "[ NULL ]")));
    }

    /** An attempt never takes the screen from an app the person switched to after the URL opened. */
    @Test
    void anAppIsBroughtForwardOnlyOverTheAppThatWasInFront() {
        var gateway = "com.jetbrains.gateway";
        var terminal = "com.apple.Terminal";
        assertTrue(Platform.shouldBringForward(terminal, terminal, gateway));
        assertFalse(Platform.shouldBringForward(terminal, gateway, gateway), "already in front");
        assertFalse(Platform.shouldBringForward(terminal, "com.google.Chrome", gateway), "the person switched");
        assertTrue(Platform.shouldBringForward(null, "com.google.Chrome", gateway), "no first reading to compare");
        assertTrue(Platform.shouldBringForward(terminal, null, gateway), "unreadable now");
    }

    @Test
    void aBundleIdNeverReadsAsAnOption() {
        assertTrue(Platform.isMacBundleId("com.jetbrains.cwm.guest"));
        assertFalse(Platform.isMacBundleId("-a"));
        assertFalse(Platform.isMacBundleId("com.example app"));
        assertFalse(Platform.isMacBundleId(""));
        assertFalse(Platform.isMacBundleId(null));
    }
}
