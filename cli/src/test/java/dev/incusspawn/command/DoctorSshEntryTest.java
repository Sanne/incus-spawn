package dev.incusspawn.command;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** Doctor names the SSH entries whose isx moved away (#2916) and a key isx cannot read (#3075), and changes nothing. */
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

    @Test
    void anUnreadableKeyIsAWarningNamingTheChown() {
        var key = java.nio.file.Path.of("/home/me/.config/incus-spawn/ssh/id_ed25519");
        var finding = DoctorCommand.sshKeyFinding(key);
        assertEquals(DoctorCommand.Status.WARN, finding.status());
        assertTrue(finding.detail().contains("cannot read its key " + key), finding.detail());
        assertNull(finding.remediation().action(), "only root can give the key back; doctor only reports");
        assertTrue(finding.remediation().description().startsWith("Run sudo chown -R \"$USER\" "),
                finding.remediation().description());
    }

    @Test
    void aReadableKeyIsNoFinding() {
        assertNull(DoctorCommand.sshKeyFinding(null));
    }

    @Test
    @org.junit.jupiter.api.extension.ExtendWith(IsolatedHome.class)
    void theHostConfigLayerReportsAnUnreadableKeyWithoutIncus() throws java.io.IOException {
        var key = dev.incusspawn.Environment.sshKeyFile();
        java.nio.file.Files.createDirectories(key.getParent());
        java.nio.file.Files.writeString(key, "key");
        java.nio.file.Files.setPosixFilePermissions(key, java.nio.file.attribute.PosixFilePermissions.fromString("---------"));
        try {
            // Root, or any process with CAP_DAC_OVERRIDE, reads a mode 0000 file anyway
            org.junit.jupiter.api.Assumptions.assumeFalse(java.nio.file.Files.isReadable(key));
            var labels = new DoctorCommand().checkHostConfig().stream().map(DoctorCommand.Finding::label).toList();
            assertTrue(labels.contains("SSH key unreadable"), labels.toString());
        } finally {
            java.nio.file.Files.setPosixFilePermissions(key, java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"));
        }
    }
}
