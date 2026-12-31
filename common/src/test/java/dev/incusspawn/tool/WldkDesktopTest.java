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
    void removesOnlyCompilerPackagesAddedAfterTheDesktop() {
        var tool = assertInstanceOf(YamlToolSetup.class, new ToolDefLoader().find("wldk"));
        var script = """
                # Simulate the runtime and compiler transactions with GCC already installed.
                packages=gcc.aarch64
                dnf() {
                    [[ " $* " == *' --setopt=install_weak_deps=False '* ]] || exit 10
                    case " $* " in
                        *' labwc '*) packages+=" labwc.aarch64" ;;
                        *' cargo '*) packages+=" cargo.aarch64 rust.aarch64" ;;
                        *) exit 11 ;;
                    esac
                }
                rpm() {
                    case "$1" in
                        -qa) printf '%s\\n' $packages ;;
                        -e) echo "$*" ;;
                        *) exit 12 ;;
                    esac
                }
                runuser() { [[ $2 == agentuser ]] && echo build; }
                """ + String.join("\n", tool.toolDef().getRun());
        var result = Subprocess.command(List.of("bash", "-c", script)).timeout(Duration.ofSeconds(10))
                .noInput().capture(1024, 1024).run().orThrow(IllegalStateException::new);
        assertEquals(0, result.code(), result.out().stderr().forParsing());
        assertEquals("build\n-e -- cargo.aarch64 rust.aarch64\n", result.out().stdout().forParsing());
    }

    @Test
    void aSecondShellUsesTheWindowManagersDisplaysAndPreservesArguments() throws Exception {
        var dir = Files.createDirectories(runtime.resolve("wldk/desktop"));
        Files.writeString(dir.resolve("pid"), "123\n");
        Files.writeString(dir.resolve("labwc-env"), "wayland-7\n:3\nunix:path=/tmp/bus\nwayland\nlabwc:wlroots\n");
        var result = launch("--exec", "bash", "-c",
                "printf '%s\\n' \"$WAYLAND_DISPLAY\" \"$DISPLAY\" \"$DBUS_SESSION_BUS_ADDRESS\" \"$XDG_SESSION_TYPE\" \"$XDG_CURRENT_DESKTOP\" \"$@\"",
                "app", "two words", "$(echo expanded)");
        assertEquals(0, result.code(), result.out().stderr().forParsing());
        assertEquals("wayland-7\n:3\nunix:path=/tmp/bus\nwayland\nlabwc:wlroots\ntwo words\n$(echo expanded)\n",
                result.out().stdout().forParsing());
    }

    @Test
    void noApplicationRunsBeforeTheInnerDesktopIsReady() {
        assertNotEquals(0, launch("--exec", "true").code());
        assertNotEquals(0, launch("--exec").code());
    }

    @Test
    void busActivationUsesTheInnerDisplaysBeforeTheTerminalStarts() throws Exception {
        Files.createDirectories(runtime.resolve("wldk/desktop"));
        var result = run("/usr/local/lib/isx/wldk-start", """
                export XDG_RUNTIME_DIR=$1 WAYLAND_DISPLAY=wayland-7 DISPLAY=:3 DBUS_SESSION_BUS_ADDRESS=unix:path=/tmp/bus
                export XDG_SESSION_TYPE=wayland XDG_CURRENT_DESKTOP=labwc:wlroots
                dbus-update-activation-environment() { echo "$*"; }
                """);
        assertEquals(0, result.code(), result.out().stderr().forParsing());
        assertEquals("WAYLAND_DISPLAY DISPLAY XDG_CURRENT_DESKTOP\nfoot\n", result.out().stdout().forParsing());
    }

    @Test
    void aHostDisplayProfilePreventsStartingTheDesktop() throws Exception {
        Files.writeString(runtime.resolve("wayland.sh"), "export WAYLAND_DISPLAY=/mnt/host-xdg/wayland-0");
        var result = launch();
        assertNotEquals(0, result.code());
        assertTrue(result.out().stderr().forParsing().contains("--no-gui"));
    }

    private Subprocess.Outcome.Exited launch(String... args) {
        return run("/usr/local/bin/wldk-desktop", """
                runtime=$1
                shift
                wldk() { printf 'XDG_RUNTIME_DIR=%s\\nWAYLAND_DISPLAY=wayland-1\\n' "$runtime"; }
                """, args);
    }

    private Subprocess.Outcome.Exited run(String path, String setup, String... args) {
        var tool = assertInstanceOf(YamlToolSetup.class, new ToolDefLoader().find("wldk"));
        var launcher = tool.toolDef().getFiles().stream()
                .filter(file -> file.getPath().equals(path))
                .findFirst().orElseThrow().getContent();
        var script = setup + launcher.replace("/etc/profile.d/wayland.sh", "\"$runtime/wayland.sh\"")
                .replace("exec foot", "echo foot");
        var command = new ArrayList<>(List.of("bash", "-c", script, "wldk-desktop", runtime.toString()));
        command.addAll(List.of(args));
        return Subprocess.command(command).timeout(Duration.ofSeconds(10)).noInput().capture(1024, 1024).run()
                .orThrow(IllegalStateException::new);
    }
}
