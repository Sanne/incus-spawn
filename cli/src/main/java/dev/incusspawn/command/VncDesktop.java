package dev.incusspawn.command;

import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.incus.GuestExec;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.tool.ToolDefLoader;
import dev.incusspawn.util.BuildOutput;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;

/** Prepare only the running instance, never its template. */
class VncDesktop {
    private final IncusClient incus;
    private final InstanceName name;

    VncDesktop(IncusClient incus, InstanceName name) {
        this.incus = incus;
        this.name = name;
    }

    enum State { RUNNING, READY, NEEDS_RELAY, NEEDS_DESKTOP }

    private static final List<String> RELAY = List.of("nmap-ncat");

    /** A true result means the caller must set a password before starting Xvnc. */
    boolean needsStart(JqValue instance, Prompts prompts, boolean install) throws IOException {
        var state = probe();
        if (state == State.NEEDS_DESKTOP || state == State.NEEDS_RELAY) {
            if (NetworkMode.isAirgapped(instance) || NetworkMode.isProxyOnly(instance)) {
                var mode = NetworkMode.isAirgapped(instance) ? "airgapped" : "proxy-only";
                throw new IOException("This instance is " + mode + ". Add vnc to the template's tools, rebuild it and branch again.");
            }
            var packages = state == State.NEEDS_RELAY ? RELAY : ToolDefLoader.builtinPackages("vnc");
            var names = String.join(" ", packages);
            if (state == State.NEEDS_DESKTOP && prompts == null) throw needTerminal();
            if (!install && (prompts == null || !BaseCommand.askYesNo(prompts,
                    format("Install %s in %s?", line(names), name), false))) {
                throw new IOException("No packages installed. Run isx vnc --install " + name.value() + " to install them.");
            }
            if (!BuildOutput.liveStep(format("Installing packages in %s", name), () -> install(packages))) {
                throw new IOException("Could not install the desktop packages. Check the instance's dnf repositories.");
            }
            state = probe();
        }
        if (state == State.RUNNING) return false;
        if (state != State.READY) throw new IOException("The required desktop tools are still missing after installation.");
        if (prompts == null) throw needTerminal();
        return true;
    }

    private IOException needTerminal() {
        return new IOException("Run isx vnc " + name.value() + " in a terminal to start a desktop and set its password.");
    }

    State probe() throws IOException {
        int code = GuestExec.in(incus, name.value()).within(Duration.ofSeconds(5))
                .as(1000, 1000, WorkState.AGENT_HOME, "bash", "-ec", PROBE).capture(4096).orThrow().exitCode();
        return switch (code) {
            case 0 -> State.RUNNING;
            case 10 -> State.READY;
            case 11 -> State.NEEDS_RELAY;
            case 12 -> State.NEEDS_DESKTOP;
            case 13 -> throw new IOException("Bind the VNC server only to 127.0.0.1:5900 in the instance.");
            case 14 -> throw new IOException("Display :98 is already in use. Start its VNC server on 127.0.0.1:5900.");
            default -> throw new IOException("Cannot check the desktop. Check that ss is installed in the instance.");
        };
    }

    boolean install(List<String> packages) {
        var command = new ArrayList<>(List.of("dnf", "install", "-y", "--setopt=install_weak_deps=False"));
        command.addAll(packages);
        return GuestExec.in(incus, name.value()).within(Duration.ofMinutes(10))
                .root(command.toArray(String[]::new)).captureEnds().orThrow().exitCode() == 0;
    }

    void start() throws IOException {
        if (!BuildOutput.liveStep("Starting the desktop on :98", () -> GuestExec.in(incus, name.value())
                .within(Duration.ofSeconds(20))
                .root("systemd-run", "--quiet", "--collect", "--unit=isx-vnc", "--description=isx VNC desktop",
                        "--property=RuntimeDirectory=isx-vnc", "--property=RuntimeDirectoryMode=0700",
                        "--property=Type=notify", "--property=NotifyAccess=all", "--property=TimeoutStartSec=15s",
                        "--uid=1000", "--gid=1000", "--working-directory=" + WorkState.AGENT_HOME,
                        "--setenv=HOME=" + WorkState.AGENT_HOME, "--setenv=DISPLAY=:98",
                        "--expand-environment=no", "/usr/bin/bash", "-ec", SESSION)
                .captureEnds().orThrow().exitCode() == 0)) {
            throw new IOException("Could not start the desktop. Check journalctl -u isx-vnc in the instance.");
        }
        BuildOutput.note("Run applications with DISPLAY=:98 in the instance.");
    }

    // A listener needs only nc. Never try to replace another server or a busy X display.
    private static final String PROBE = """
            listeners=$(ss -H -ltn 'sport = :5900')
            if [[ -n "$listeners" ]]; then
                while read -r state recv send address rest; do
                    [[ $address == 127.0.0.1:5900 ]] || exit 13
                done <<<"$listeners"
                command -v nc >/dev/null || exit 11
                exit 0
            fi
            sockets=$(ss -H -xl 'src = /tmp/.X11-unix/X98 or src = @/tmp/.X11-unix/X98')
            [[ -z "$sockets" ]] || exit 14
            command -v Xvnc >/dev/null && command -v vncpasswd >/dev/null && command -v nc >/dev/null \
                && command -v xkbcomp >/dev/null && test -f /usr/share/X11/xkb/rules/evdev || exit 12
            exit 10
            """;

    // Xvnc writes the display number only once it can accept clients. Let systemd-run
    // wait for that signal, not the lifetime of the desktop (exec has a four-hour ceiling).
    private static final String SESSION = """
            # Start locked with an independent, unknown password until the host sets the viewer's.
            notify_socket=$NOTIFY_SOCKET
            unset NOTIFY_SOCKET
            set -o pipefail
            (umask 077; head -c 6 /dev/urandom | base64 | vncpasswd -f > /run/isx-vnc/passwd)
            test "$(stat -c %s /run/isx-vnc/passwd)" = 8
            coproc VNC {
                exec Xvnc :98 -displayfd 1 -geometry 1440x900 -depth 24 -nolisten tcp -noreset \
                    -interface 127.0.0.1 -UseIPv6=0 -rfbport 5900 -SecurityTypes VncAuth \
                    -PasswordFile /run/isx-vnc/passwd -AllowOverride=desktop \
                    -SendCutText=0 -AcceptCutText=0 -SendPrimary=0 -SetPrimary=0
            }
            server=$VNC_PID
            read -r display <&"${VNC[0]}"
            [[ $display == 98 ]]
            terminal=(xterm)
            if [[ -s /etc/profile.d/wayland.sh ]]; then
                # The normal bashrc sources the host display profile again. Clear it afterwards.
                cat > /run/isx-vnc/bashrc <<'RC'
            if [[ -f ~/.bashrc ]]; then source ~/.bashrc; fi
            unset WAYLAND_DISPLAY GDK_BACKEND QT_QPA_PLATFORM SDL_VIDEODRIVER
            unset MOZ_ENABLE_WAYLAND ELECTRON_OZONE_PLATFORM_HINT NO_AT_BRIDGE
            RC
                terminal+=(-e bash --rcfile /run/isx-vnc/bashrc)
            fi
            if command -v openbox >/dev/null; then
                if command -v xterm >/dev/null; then openbox --startup "${terminal[*]}" & else openbox & fi
            elif command -v xterm >/dev/null; then
                "${terminal[@]}" &
            fi
            NOTIFY_SOCKET="$notify_socket" systemd-notify --ready
            wait "$server"
            """;
}
