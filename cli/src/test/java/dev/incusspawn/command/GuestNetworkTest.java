package dev.incusspawn.command;

import dev.incusspawn.util.Subprocess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

class GuestNetworkTest {

    @Test
    void mirrorLoopAcceptsAny2xxOr3xxAnswerAndRejects5xx(@TempDir Path dir) throws Exception {
        var bin = Files.createDirectories(dir.resolve("bin"));
        var stubCurl = bin.resolve("curl");
        // Accept 200, 301, 302, 308
        for (var code : List.of("200", "301", "302", "308")) {
            Files.writeString(stubCurl, "#!/bin/sh\nprintf '%s' '" + code + "'\n");
            Files.setPosixFilePermissions(stubCurl, PosixFilePermissions.fromString("rwxr-xr-x"));
            var out = Subprocess.command(List.of("sh", "-c", "PATH=" + bin + ":$PATH; " + GuestNetwork.MIRROR_LOOP))
                    .timeout(Duration.ofSeconds(5)).noInput().capture(1024, 1024).run();
            var exited = assertInstanceOf(Subprocess.Outcome.Exited.class, out);
            assertEquals(0, exited.code(), "expected HTTP " + code + " to be accepted");
        }

        // Reject 503 (using short sleep override so the 10-iteration loop completes immediately)
        Files.writeString(stubCurl, "#!/bin/sh\nprintf '503'\n");
        var stubSleep = bin.resolve("sleep");
        Files.writeString(stubSleep, "#!/bin/sh\nexit 0\n");
        Files.setPosixFilePermissions(stubSleep, PosixFilePermissions.fromString("rwxr-xr-x"));
        var out = Subprocess.command(List.of("sh", "-c", "PATH=" + bin + ":$PATH; " + GuestNetwork.MIRROR_LOOP))
                .timeout(Duration.ofSeconds(5)).noInput().capture(1024, 1024).run();
        var exited = assertInstanceOf(Subprocess.Outcome.Exited.class, out);
        assertEquals(4, exited.code(), "expected HTTP 503 to fail with NO_MIRROR");
    }
}
