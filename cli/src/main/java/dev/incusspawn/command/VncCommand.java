package dev.incusspawn.command;

import dev.incusspawn.RuntimeServices;
import dev.incusspawn.incus.GuestExec;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.lifecycle.InstanceLifecycle;
import dev.incusspawn.util.BuildOutput;
import io.hyperfoil.tools.jjq.value.JqValue;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Argument;
import org.aesh.command.option.Option;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.number;

@CommandDefinition(name = "vnc", description = "Start or reconnect to a VNC desktop in an instance (experimental)",
        generateHelp = true)
public class VncCommand extends BaseCommand {
    @Argument(completer = Completers.Instance.class, description = "Running isx instance", required = true)
    String instance;

    @Option(name = "set-password", hasValue = false, description = "Choose a temporary VNC password instead of generating one")
    boolean setPassword;

    @Option(name = "install", hasValue = false, description = "Install missing desktop packages in the instance without asking")
    boolean install;

    @Override
    protected CommandResult doExecute() throws IOException {
        var name = InstanceName.of(instance);
        var incus = RuntimeServices.incus();
        var metadata = prepare(incus, name);
        if (metadata == null) return CommandResult.FAILURE;
        var prompts = Prompts.terminal();
        if (setPassword && prompts == null) throw new IOException("Run isx vnc --set-password in a terminal.");
        var desktop = new VncDesktop(incus, name);
        boolean start = desktop.needsStart(metadata, prompts, install);
        try (var listener = listen();
             var password = VncPassword.prepare(incus, name, prompts, setPassword, start ? desktop : null)) {
            if (start && "true".equals(metadata.path("config").pathText(Metadata.GUI_ENABLED, ""))) {
                BuildOutput.note("Use the desktop's xterm. In another shell, clear the Wayland settings before using DISPLAY=:98.");
            } else if (start) {
                BuildOutput.note("Run applications with DISPLAY=:98 in the instance.");
            }
            BuildOutput.results().println(format("vnc://127.0.0.1:%s", number(listener.getLocalPort())));
            BuildOutput.note("Open this address in Screen Sharing. Press Ctrl+C here to stop sharing the connection.");
            while (true) {
                try (var viewer = listener.accept()) {
                    if (running(incus, name) == null) return CommandResult.FAILURE;
                    relay(incus, name, viewer);
                }
            }
        }
    }

    static ServerSocket listen() throws IOException {
        return new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
    }

    // Incus may have restarted the instance without isx. Restore proofs once, not on each viewer connection.
    static JqValue prepare(IncusClient incus, InstanceName name) {
        var instance = running(incus, name);
        if (instance == null) return null;
        try {
            InstanceLifecycle.giveSecretIfMissing(incus, name, instance, BuildOutput.bound());
        } catch (RuntimeException e) {
            BuildOutput.warn(InstanceLifecycle.secretNotGiven(name, failure(e)), InstanceLifecycle.secretNotGivenAdvice(name));
        }
        return instance;
    }

    static JqValue running(IncusClient incus, InstanceName name) {
        var read = incus.instanceMetadataOrThrow(name.value());
        if (read == null || read.path("config").pathText(Metadata.PARENT, "").isBlank()
                || !"Running".equalsIgnoreCase(read.path("status").asText(""))) {
            BuildOutput.error(format("'%s' must be a running isx instance.", name));
            return null;
        }
        return read;
    }

    static void relay(IncusClient incus, InstanceName name, Socket viewer) {
        try {
            var vnc = new VncHandshake(viewer);
            GuestExec.in(incus, name.value()).unbounded("a VNC session held open by its viewer")
                    .as(1000, 1000, WorkState.AGENT_HOME, "nc", "127.0.0.1", "5900")
                    .piped(vnc.fromViewer(), vnc, OutputStream.nullOutputStream()).orThrow();
            if (vnc.ready()) return;
        } catch (IOException | RuntimeException ignored) {
            // Neither guest diagnostics nor the failed connection's data belong on the terminal.
        }
        BuildOutput.warn("Could not connect the viewer. After repeated wrong passwords, wait before retrying.",
                "Otherwise check that the instance has nc and TigerVNC uses VncAuth on 127.0.0.1:5900.");
    }
}
