package dev.incusspawn.tui;

import dev.incusspawn.command.IsolatedHome;
import dev.incusspawn.incus.FakeIncusDaemon;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.tool.ActionContext;
import dev.incusspawn.tool.ShellMenu;
import dev.incusspawn.tool.ToolDefLoader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.spy;

@ExtendWith(IsolatedHome.class)
class ShellLaunchTest {

    @Test
    void shellIntoDoesNotInterruptCurrentThreadWhenProxyHealthLookupFails() {
        var daemon = new FakeIncusDaemon().instance("dev-1", "container", "Running", Map.of());
        var shellRan = new boolean[1];
        var incus = spy(daemon.client());
        doAnswer(inv -> {
            shellRan[0] = true;
            return null;
        }).when(incus).interactiveShell(eq("dev-1"), eq("agentuser"), any(IncusClient.ShellPrep.class), any(ShellMenu.class));
        var tui = new Tui();
        tui.incus = incus;
        tui.toolDefLoader = new ToolDefLoader(List.of());
        tui.cdiTools = List.of();
        tui.imageDefs = Map.of();

        var launch = new ShellLaunch(tui, () -> {
            throw new IncusException("bridge unreachable");
        });
        try {
            launch.shellInto(new ActionContext("dev-1", MachineType.CONTAINER));
            assertTrue(shellRan[0], "interactiveShell should have run");
            assertFalse(Thread.currentThread().isInterrupted(),
                    "failed proxy health lookup must not leave the TUI thread interrupted");
        } finally {
            Thread.interrupted(); // clear in case the assertion failed
        }
    }
}
