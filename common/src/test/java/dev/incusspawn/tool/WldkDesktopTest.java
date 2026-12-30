package dev.incusspawn.tool;

import dev.incusspawn.util.Subprocess;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class WldkDesktopTest {
    @TempDir Path runtime;

    @Test
    void aSecondShellUsesTheWindowManagersDisplaysAndPreservesArguments() throws Exception {
        var dir = Files.createDirectories(runtime.resolve("wldk/desktop"));
        Files.writeString(dir.resolve("pid"), "123\n");
        Files.writeString(dir.resolve("labwc-env"), "wayland-7\n:3\nunix:path=/tmp/bus\n");
        var result = launch("--exec", "bash", "-c",
                "printf '%s\\n' \"$WAYLAND_DISPLAY\" \"$DISPLAY\" \"$DBUS_SESSION_BUS_ADDRESS\" \"$@\"",
                "app", "two words", "$(echo expanded)");
        assertEquals(0, result.code(), result.out().stderr().forParsing());
        assertEquals("wayland-7\n:3\nunix:path=/tmp/bus\ntwo words\n$(echo expanded)\n",
                result.out().stdout().forParsing());
    }

    @Test
    void noApplicationRunsBeforeTheInnerDesktopIsReady() {
        assertNotEquals(0, launch("--exec", "true").code());
        assertNotEquals(0, launch("--exec").code());
    }

    private Subprocess.Outcome.Exited launch(String... args) {
        var tool = assertInstanceOf(YamlToolSetup.class, new ToolDefLoader().find("wldk"));
        var launcher = tool.toolDef().getFiles().stream()
                .filter(file -> file.getPath().equals("/usr/local/bin/wldk-desktop"))
                .findFirst().orElseThrow().getContent();
        var script = """
                runtime=$1
                shift
                wldk() { printf 'XDG_RUNTIME_DIR=%s\\nWAYLAND_DISPLAY=wayland-1\\n' "$runtime"; }
                """ + launcher;
        var command = new ArrayList<>(List.of("bash", "-c", script, "wldk-desktop", runtime.toString()));
        command.addAll(List.of(args));
        return Subprocess.command(command).timeout(Duration.ofSeconds(10)).noInput().capture(1024, 1024).run()
                .orThrow(IllegalStateException::new);
    }
}
