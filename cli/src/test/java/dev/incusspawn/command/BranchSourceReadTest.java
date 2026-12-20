package dev.incusspawn.command;

import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.Metadata;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@code isx branch} reads its source once: the read that finds it exists is the one its
 * preflight checks the machine type, accounts and pool against. It reads config.yaml and scans
 * the tool directories once too, for its definitions and its preflight alike (#3374).
 */
@ExtendWith(IsolatedHome.class)
class BranchSourceReadTest {

    @Test
    void aBranchReadsItsSourceOnce() {
        var daemon = new FakeIncusDaemon().container("tpl-dev", Map.of(Metadata.TYPE, Metadata.TYPE_BASE));
        var command = new BranchCommand();
        command.incus = daemon.client();
        command.name = "dev-1";
        command.noStart = true;
        command.airgap = true;

        assertNotNull(command.create("tpl-dev"), () -> String.join("\n", daemon.requests()));

        assertEquals(1, daemon.requests().stream().filter("GET /1.0/instances/tpl-dev"::equals).count(),
                () -> "the source is read once:\n  " + String.join("\n  ", daemon.requests()));
    }

    @Test
    void aBranchReadsConfigOnceAndScansToolsOnce() {
        var daemon = new FakeIncusDaemon().container("tpl-dev", Map.of(Metadata.TYPE, Metadata.TYPE_BASE));
        var command = new BranchCommand();
        command.incus = daemon.client();
        command.name = "dev-1";
        command.noStart = true;
        command.airgap = true;
        int reads = dev.incusspawn.config.SpawnConfig.reads();
        int scans = dev.incusspawn.tool.ToolDefLoader.scans();

        assertNotNull(command.create("tpl-dev"), () -> String.join("\n", daemon.requests()));

        assertEquals(1, dev.incusspawn.config.SpawnConfig.reads() - reads, "config.yaml is read once");
        assertEquals(1, dev.incusspawn.tool.ToolDefLoader.scans() - scans, "the tool directories are scanned once");
    }
}
