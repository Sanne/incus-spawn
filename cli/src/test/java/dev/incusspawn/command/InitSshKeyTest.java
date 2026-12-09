package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.ssh.SshKeyManager;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

/** isx init does not call SSH access ready while isx cannot read its own key (#3075). */
@ExtendWith(IsolatedHome.class)
class InitSshKeyTest {

    @Test
    void aKeyIsxCannotReadIsAWarningWithItsChown() throws IOException {
        SshKeyManager.ensureKeyPairExists();
        var key = Environment.sshKeyFile();
        Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("---------"));
        try {
            // Root, or any process with CAP_DAC_OVERRIDE, reads a mode 0000 file anyway
            assumeFalse(Files.isReadable(key));
            var out = RecordingOutput.during(() -> new InitCommand().setupSshKeyPair());
            assertEquals(1, out.warnings().size(), out.warnings().toString());
            var warning = out.events(RecordingOutput.Kind.WARN).getFirst();
            assertTrue(warning.text().contains(key.toString()), warning.text());
            // Each command whole on a line of its own, so a person copies it as it is
            var commands = SshKeyManager.unreadableKeyCommands();
            var details = warning.details();
            assertEquals(commands, details.subList(details.size() - commands.size(), details.size()), warning.text());
            // The rest fits the first run's step box, but for a path longer than a line, which keeps one alone
            var lines = new java.util.ArrayList<>(details.subList(0, details.size() - commands.size()));
            lines.add(warning.msg());
            for (var line : lines) {
                assertTrue(line.length() <= Lines.WIDTH || !line.contains(" "), "wider than the box: " + line);
            }
            assertTrue(out.events(RecordingOutput.Kind.OK).isEmpty(), "no 'SSH access ready': " + out.events());
        } finally {
            Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
        }
    }

    @Test
    void aReadableKeyIsReady() {
        var out = RecordingOutput.during(() -> new InitCommand().setupSshKeyPair());
        assertEquals(java.util.List.of(), out.warnings());
        assertTrue(out.events(RecordingOutput.Kind.OK).stream().anyMatch(e -> e.msg().startsWith("SSH access to")),
                out.events().toString());
    }
}
