package dev.incusspawn.command;

import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.RecordingOutput;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A build the TUI or {@code isx init} runs in-process, refused by the proxy: it fails, and the
 * process that ran it goes on, its interrupted-build hook removed.
 */
@ExtendWith(IsolatedHome.class)
class BuildCommandProxyRefusalTest {

    private final FakeIncusDaemon daemon = new FakeIncusDaemon();
    private int proxyChecks;

    private BuildCommand build() {
        var build = new BuildCommand() {
            @Override IncusClient incusClient() { return daemon.client(); }
            @Override boolean requireInit() { return true; }
            @Override boolean proxyServes() { proxyChecks++; return false; }
        };
        build.names = List.of("tpl-minimal");
        build.yes = true;
        build.skipGitRefresh = true;
        return build;
    }

    @Test
    void aRefusedProxyFailsTheBuildAndLeavesTheProcessAndNoHook() throws Exception {
        // The bridge sends the build's traffic to the proxy, so the build asks whether it answers
        daemon.network("incusbr0", Map.of("raw.dnsmasq", "address=/github.com/10.1.2.1\nlocal=/github.com/"));
        var build = build();
        int result;
        try (var bound = BuildOutput.bind(new RecordingOutput())) {
            result = build.doExecute().getResultValue();
        }
        assertEquals(1, result, "a refused proxy fails the build");
        assertEquals(1, proxyChecks, "the build asked the proxy");
        assertNotNull(build.shutdownHook);
        assertFalse(Runtime.getRuntime().removeShutdownHook(build.shutdownHook),
                "the build's hook is gone once it returned, so repeated builds do not pile them up");
    }
}
