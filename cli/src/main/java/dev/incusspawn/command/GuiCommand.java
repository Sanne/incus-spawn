package dev.incusspawn.command;

import dev.incusspawn.RuntimeServices;
import dev.incusspawn.incus.GuestExec;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.BuildOutput;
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

@CommandDefinition(name = "gui", description = "Connect a VNC viewer to a running desktop (experimental)",
        generateHelp = true)
public class GuiCommand extends BaseCommand {
    @Argument(completer = Completers.Instance.class, description = "Running instance with a VNC password", required = true)
    String instance;

    @Option(name = "set-password", hasValue = false, description = "Choose a temporary VNC password instead of generating one")
    boolean setPassword;

    @Override
    protected CommandResult doExecute() throws IOException {
        var name = InstanceName.of(instance);
        var incus = RuntimeServices.incus();
        if (!running(incus, name)) return CommandResult.FAILURE;
        try (var listener = listen();
             var password = GuiPassword.prepare(incus, name, setPassword)) {
            BuildOutput.results().println(format("vnc://127.0.0.1:%s", number(listener.getLocalPort())));
            BuildOutput.note("Open this address in Screen Sharing. Press Ctrl+C here to stop sharing the connection.");
            while (true) {
                try (var viewer = listener.accept()) {
                    if (!running(incus, name)) return CommandResult.FAILURE;
                    relay(incus, name, viewer);
                }
            }
        }
    }

    static ServerSocket listen() throws IOException {
        return new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"));
    }

    static boolean running(IncusClient incus, InstanceName name) {
        var read = incus.instanceMetadataOrThrow(name.value());
        if (read == null || read.path("config").pathText(Metadata.PARENT, "").isBlank()
                || !"Running".equalsIgnoreCase(read.path("status").asText(""))) {
            BuildOutput.error(format("'%s' must be a running isx instance.", name));
            return false;
        }
        return true;
    }

    static void relay(IncusClient incus, InstanceName name, Socket viewer) {
        try {
            var vnc = new VncHandshake(viewer);
            GuestExec.in(incus, name.value()).unbounded("a VNC session held open by its viewer")
                    .as(1000, 1000, WorkState.AGENT_HOME, "sh", "-c", RELAY)
                    .piped(vnc.fromViewer(), vnc, OutputStream.nullOutputStream()).orThrow();
            if (vnc.ready()) return;
        } catch (IOException | RuntimeException ignored) {
            // Neither guest diagnostics nor the failed connection's data belong on the terminal.
        }
        BuildOutput.warn("Could not connect the viewer. Check that TigerVNC uses VncAuth on 127.0.0.1:5900 in the instance.");
    }

    // Quit on stdin EOF even when the desktop has nothing more to send.
    static final String RELAY = """
            if nc -h 2>&1 | grep -q -- '-q '; then exec nc -q 0 127.0.0.1 5900; fi
            if ! command -v python3 >/dev/null; then exec nc 127.0.0.1 5900; fi
            exec python3 -I -c '
            import os, select, socket, sys
            with socket.create_connection(("127.0.0.1", 5900), 5) as s:
                s.settimeout(None)
                s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                while True:
                    for src in select.select([0, s], [], [])[0]:
                        data = os.read(0, 65536) if src == 0 else s.recv(65536)
                        if not data: sys.exit()
                        if src == 0: s.sendall(data)
                        else:
                            sys.stdout.buffer.write(data)
                            sys.stdout.buffer.flush()
            '
            """;
}
