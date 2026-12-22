package dev.incusspawn.lifecycle;

import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.ssh.SshKeyManager;
import dev.incusspawn.util.RecordingOutput;
import io.hyperfoil.tools.jjq.value.JqValues;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/**
 * A key pair whose private half isx cannot read, as a {@code sudo isx} leaves it, is counted as
 * present and accepted by every instance, so ssh fails with {@code Permission denied}: a start
 * and a branch say so, with the chown that fixes it (#3075).
 */
class UnreadableSshKeyTest {

    @TempDir
    Path tempDir;

    private String originalHome;
    private Path keyFile;

    @BeforeEach
    void setUp() {
        originalHome = System.getProperty("user.home");
        System.setProperty("user.home", tempDir.toString());
        SshKeyManager.ensureKeyPairExists();
        keyFile = tempDir.resolve(".config/incus-spawn/ssh/id_ed25519");
    }

    @AfterEach
    void tearDown() throws IOException {
        try {
            if (keyFile != null && Files.exists(keyFile)) {
                Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("rw-------"));
            }
        } finally {
            System.setProperty("user.home", originalHome);
        }
    }

    private void makeKeyUnreadable() throws IOException {
        Files.setPosixFilePermissions(keyFile, PosixFilePermissions.fromString("---------"));
        // Root, or any process with CAP_DAC_OVERRIDE, reads a mode 0000 file anyway
        assumeFalse(Files.isReadable(keyFile));
    }

    private static final String INSTANCE = "{\"config\":{\"user.incus-spawn.static-ip\":\"10.0.0.5\"}}";

    @Test
    void aStartWarnsWithTheChownThatFixesIt() throws IOException {
        makeKeyUnreadable();
        var out = new RecordingOutput();
        RuntimeSetup.ensureSshHostEntry(InstanceName.of("dev"), JqValues.parse(INSTANCE), null, out);
        assertUnreadableKeyWarning(out.warnings());
    }

    @Test
    void aStartWarnsAlsoWhenThePublicKeyIsGone() throws IOException {
        Files.delete(keyFile.resolveSibling("id_ed25519.pub"));
        makeKeyUnreadable();
        var out = new RecordingOutput();
        RuntimeSetup.ensureSshHostEntry(InstanceName.of("dev"), JqValues.parse(INSTANCE), null, out);
        assertUnreadableKeyWarning(out.warnings());
    }

    @Test
    void aBranchWarnsWithTheChownThatFixesIt() throws IOException {
        makeKeyUnreadable();
        var out = new RecordingOutput();
        var printed = RecordingOutput.during(() -> RuntimeSetup.configureSshHostEntry(InstanceName.of("dev"), true, "10.0.0.5", List.of()).finish(out));
        assertUnreadableKeyWarning(out.warnings());
        assertEquals(List.of("Connect with: isx shell dev"),
                printed.events(RecordingOutput.Kind.STEP).stream().map(RecordingOutput.Event::msg).toList(),
                "the warning says 'ssh' fails, so no line offers it");
    }

    @Test
    void aReadableKeyIsNoWarning() {
        var out = new RecordingOutput();
        RuntimeSetup.ensureSshHostEntry(InstanceName.of("dev"), JqValues.parse(INSTANCE), null, out);
        assertEquals(List.of(), out.warnings());
        assertNull(SshKeyManager.unreadableKey());
    }

    private void assertUnreadableKeyWarning(List<String> warnings) {
        assertEquals(1, warnings.size(), warnings.toString());
        var warning = warnings.getFirst();
        assertTrue(warning.contains(keyFile.toString()), warning);
        assertTrue(warning.contains("'ssh dev' fails"), warning);
        assertTrue(warning.contains("sudo chown -R \"$USER\" '" + keyFile.getParent() + "' && chmod 600 '" + keyFile + "'"),
                warning);
    }
}
