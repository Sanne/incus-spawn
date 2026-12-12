package dev.incusspawn.command;

import dev.incusspawn.vm.VmManager;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** #1391: {@code isx vm check-version} says what it found, whatever it found. */
class VmCheckVersionTest {

    @Test
    void aStoppedVmIsSaidToBeStopped() {
        assertEquals("The VM is not running: there is no running appliance to check.",
                VmCommand.CheckVersion.verdict(false, null, null, false));
    }

    @Test
    void aMatchingApplianceIsNamed() {
        assertEquals("The VM is running appliance 0.3.12; a restart would not change it.",
                VmCommand.CheckVersion.verdict(true, "0.3.12", null, false));
    }

    /** The launcher's hint follows: "a restart would not change it" then "run 'isx vm restart'" contradicted itself. */
    @Test
    void aMatchingApplianceBeforeALauncherHintIsTheApplianceAlone() {
        assertEquals("The VM is running appliance 0.3.12, the installed one.",
                VmCommand.CheckVersion.verdict(true, "0.3.12", null, true));
    }

    @Test
    void anUnreadableVersionIsSaidToBeUnreadable() {
        assertEquals("Could not read the running appliance's version.",
                VmCommand.CheckVersion.verdict(true, null, null, false));
    }

    @Test
    void skewIsReportedWithItsRestartHint() {
        var skew = new VmManager.ApplianceSkew("0.3.11", "0.3.12");
        assertEquals(skew.message(), VmCommand.CheckVersion.verdict(true, "0.3.11", skew, false));
    }

    /** install.sh runs it with --quiet on every macOS install: no skew, no line. */
    @Test
    void quietPrintsNothingUnlessARestartWouldChangeTheAppliance() {
        assertNull(VmCommand.CheckVersion.line(true, false, null, null, false));
        assertNull(VmCommand.CheckVersion.line(true, true, "0.3.12", null, false));
        assertNull(VmCommand.CheckVersion.line(true, true, null, null, false));
        var skew = new VmManager.ApplianceSkew("0.3.11", "0.3.12");
        assertEquals(skew.message(), VmCommand.CheckVersion.line(true, true, "0.3.11", skew, false));
    }

    @Test
    void withoutQuietEveryCaseHasItsLine() {
        assertEquals(VmCommand.CheckVersion.verdict(false, null, null, false), VmCommand.CheckVersion.line(false, false, null, null, false));
        assertEquals(VmCommand.CheckVersion.verdict(true, "0.3.12", null, false), VmCommand.CheckVersion.line(false, true, "0.3.12", null, false));
    }
}
