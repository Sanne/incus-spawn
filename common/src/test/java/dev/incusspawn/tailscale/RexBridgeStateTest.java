package dev.incusspawn.tailscale;

import dev.incusspawn.config.RexConfig;
import dev.incusspawn.incus.CidrUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/** What the proxy's Rex bridge publishes for isx (#3394): read back whole, or not at all. */
class RexBridgeStateTest {

    private static final RexBridgeState STATE = new RexBridgeState("host.tail1234.ts.net",
            CidrUtils.parseCidr("10.51.254.0/24"), new RexConfig.PortRange(41000, 41100));

    @Test
    void anInstancesUrlIsTheHostsNameAndItsPort(@TempDir Path dir) throws Exception {
        var file = dir.resolve("state").resolve("rex-bridge");
        STATE.write(file);
        assertEquals(Optional.of(STATE), RexBridgeState.read(file));
        assertEquals(Optional.of("https://host.tail1234.ts.net:41002"), STATE.url("10.51.254.2"));
        assertEquals(Optional.empty(), STATE.url("10.51.253.2"), "outside the subnet");
        assertEquals(Optional.empty(), STATE.url("10.51.254.200"), "beyond the range");
        RexBridgeState.clear(file);
        assertEquals(Optional.empty(), RexBridgeState.read(file));
    }

    @Test
    void anUnchangedStateIsNotWrittenAgain(@TempDir Path dir) throws Exception {
        var file = dir.resolve("rex-bridge");
        STATE.write(file);
        var before = Files.getLastModifiedTime(file);
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(before.toMillis() - 60_000));
        var aged = Files.getLastModifiedTime(file);
        STATE.write(file);
        assertEquals(aged, Files.getLastModifiedTime(file));
    }

    @Test
    void aFileIsxDidNotWriteReadsAsNothingServed(@TempDir Path dir) throws Exception {
        var file = dir.resolve("rex-bridge");
        Files.writeString(file, "host evil\u001b]0;x\u0007.ts.net\nsubnet 10.51.254.0/24\nports 41000-41100\n");
        assertEquals(Optional.empty(), RexBridgeState.read(file), "a name a terminal could misread is refused");
        Files.writeString(file, "host h.ts.net\nsubnet 10.51.254.0/24\n");
        assertEquals(Optional.empty(), RexBridgeState.read(file), "an incomplete one too");
    }
}
