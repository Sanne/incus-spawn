package dev.incusspawn.command;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Doctor names the SSH entries whose isx moved away, and changes nothing (#2916). */
class DoctorSshEntryTest {

    @Test
    void entriesRunningAMissingIsxAreAWarning() {
        var missing = new LinkedHashMap<String, String>();
        missing.put("dev", "/home/me/.local/bin/isx");
        missing.put("dev.start.isx", "/home/me/.local/bin/isx");
        var finding = DoctorCommand.sshEntryFinding(missing, "/bin/sh");
        assertEquals(DoctorCommand.Status.WARN, finding.status());
        assertTrue(finding.detail().contains("dev, dev.start.isx"), finding.detail());
        assertTrue(finding.detail().endsWith("not there: /home/me/.local/bin/isx)"), finding.detail());
        assertNull(finding.remediation().action(), "the next start repairs them; doctor only reports");
        assertTrue(finding.remediation().description().contains("at /bin/sh;"), finding.remediation().description());
    }

    @Test
    void anIsxThatIsGoneItselfIsNotPromisedToRepairThem() {
        var finding = DoctorCommand.sshEntryFinding(Map.of("dev", "/gone/bin/isx"), "/also-gone/isx");
        assertTrue(finding.remediation().description().startsWith("No isx is on the PATH"),
                finding.remediation().description());
    }

    @Test
    void noneMissingIsNoFinding() {
        assertNull(DoctorCommand.sshEntryFinding(Map.of(), "/bin/sh"));
    }
}
