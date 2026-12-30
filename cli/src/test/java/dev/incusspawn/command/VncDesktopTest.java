package dev.incusspawn.command;

import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.util.RecordingOutput;
import io.hyperfoil.tools.jjq.value.JqObject;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.List;

import static dev.incusspawn.command.VncDesktop.State.*;
import static org.junit.jupiter.api.Assertions.*;

class VncDesktopTest {
    private static final JqObject ONLINE = JqObject.builder(0).build();
    private static final JqObject OFFLINE = JqObject.builder(1).put("config",
            JqObject.builder(1).put(Metadata.NETWORK_MODE, "AIRGAP").build()).build();

    private static final class Desktop extends VncDesktop {
        final ArrayDeque<State> states;
        List<String> installed = List.of();

        Desktop(State... states) {
            super(null, InstanceName.of("box"));
            this.states = new ArrayDeque<>(List.of(states));
        }

        @Override State probe() { return states.remove(); }
        @Override boolean install(List<String> packages) {
            installed = packages;
            return true;
        }
    }

    @Test
    void airgapNeverInstallsEvenWithExplicitApproval() throws IOException {
        for (var missing : List.of(NEEDS_RELAY, NEEDS_DESKTOP)) {
            var desktop = new Desktop(missing);
            var prompts = ScriptedPrompts.lines("y");
            var failure = assertThrows(IOException.class, () -> desktop.needsStart(OFFLINE, prompts, true));
            assertTrue(failure.getMessage().contains("airgapped"));
            assertTrue(failure.getMessage().contains("vnc"));
            assertTrue(prompts.conversation().isEmpty());
            assertTrue(desktop.installed.isEmpty());
        }
        assertFalse(new Desktop(RUNNING).needsStart(OFFLINE, null, false));
        assertTrue(new Desktop(READY).needsStart(OFFLINE, new ScriptedPrompts(), false));
    }

    @Test
    void proxyOnlyUsesInstalledPackagesButNeverOffersToFetchThem() throws IOException {
        var proxyOnly = JqObject.builder(1).put("config",
                JqObject.builder(1).put(Metadata.NETWORK_MODE, "PROXY_ONLY").build()).build();
        var prompts = ScriptedPrompts.lines("yes");
        for (boolean install : new boolean[]{true, false}) {
            var desktop = new Desktop(NEEDS_DESKTOP);
            var failure = assertThrows(IOException.class, () -> desktop.needsStart(proxyOnly, prompts, install));
            assertTrue(failure.getMessage().contains("proxy-only"));
            assertTrue(prompts.conversation().isEmpty());
            assertTrue(desktop.installed.isEmpty());
        }
        assertTrue(new Desktop(READY).needsStart(proxyOnly, prompts, false));
        assertFalse(new Desktop(RUNNING).needsStart(proxyOnly, null, false));
    }

    @Test
    void noApprovalOrNoTerminalDoesNotInstallOrStart() {
        RecordingOutput.during(() -> {
            for (var prompts : List.of(ScriptedPrompts.lines("n"), ScriptedPrompts.lines(""), new ScriptedPrompts())) {
                var desktop = new Desktop(NEEDS_DESKTOP);
                assertThrows(IOException.class, () -> desktop.needsStart(ONLINE, prompts, false));
                assertTrue(desktop.installed.isEmpty());
            }
            for (var state : List.of(NEEDS_DESKTOP, READY)) {
                var desktop = new Desktop(state);
                assertThrows(IOException.class, () -> desktop.needsStart(ONLINE, null, true));
                assertTrue(desktop.installed.isEmpty());
            }
        });
    }

    @Test
    void approvedSetupChecksAgainAndOnlyAddsTheRelayToAnExistingDesktop() {
        RecordingOutput.during(() -> {
            var desktop = new Desktop(NEEDS_DESKTOP, READY);
            assertTrue(desktop.needsStart(ONLINE, ScriptedPrompts.lines("y"), false));
            assertEquals(ToolDefLoader.builtinPackages("vnc"), desktop.installed);
            var relay = new Desktop(NEEDS_RELAY, RUNNING);
            assertFalse(relay.needsStart(ONLINE, new ScriptedPrompts(), true));
            assertEquals(List.of("nmap-ncat"), relay.installed);
            var incomplete = new Desktop(NEEDS_DESKTOP, NEEDS_DESKTOP);
            assertThrows(IOException.class, () -> incomplete.needsStart(ONLINE, new ScriptedPrompts(), true));
        });
    }
}
