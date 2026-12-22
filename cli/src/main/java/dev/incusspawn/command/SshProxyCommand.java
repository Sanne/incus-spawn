package dev.incusspawn.command;

import dev.incusspawn.incus.GuestExec;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.util.TerminalOutput;
import dev.incusspawn.util.TerminalStreams;
import org.aesh.command.CommandDefinition;
import org.aesh.command.CommandResult;
import org.aesh.command.option.Argument;
import org.aesh.command.option.Option;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.lifecycle.InstanceLifecycle;
import dev.incusspawn.mcp.StdioGuard;
import dev.incusspawn.tui.InstanceLockManager;

import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;

@CommandDefinition(
        name = "ssh-proxy",
        description = "SSH ProxyCommand that tunnels through the Incus exec API",
        generateHelp = true
)
public class SshProxyCommand extends BaseCommand {

    @Argument(description = "Instance name", required = true)
    String instance;

    @Option(name = "start", hasValue = false,
            description = "Start the instance first if it is stopped, as isx shell does")
    boolean start;

    /** The start {@code --start} makes; {@link InstanceStart.Preparer#FOR_USE} but in tests. */
    InstanceStart.Preparer preparer = InstanceStart.Preparer.FOR_USE;

    @Override
    protected CommandResult doExecute() throws Exception {
        var env = System.getenv();
        var needsStart = starts(start, env);
        return run(dev.incusspawn.RuntimeServices.incus(),
                needsStart ? dev.incusspawn.RuntimeServices.lockManager() : null, env);
    }

    /** {@link #doExecute} with its Incus, its locks and the environment it was started with. */
    CommandResult run(IncusClient incus, InstanceLockManager locks, java.util.Map<String, String> env)
            throws InterruptedException {
        start = starts(start, env);

        if (!start) {
            if (!checkInstanceRunning(incus)) {
                return CommandResult.valueOf(1);
            }
            // ssh's connection: stdin and stdout are the SSH stream, and stderr is what ssh shows its user
            return CommandResult.valueOf(relay(incus, TerminalStreams.in(), TerminalStreams.out(), TerminalStreams.err()));
        }
        // A start prints progress, and stdout is the SSH stream: the guard takes the real stdin and
        // stdout for the connection and sends everything else isx says to stderr (#1720)
        var guard = StdioGuard.install();
        if (!ensureRunning(incus, locks)) {
            return CommandResult.valueOf(1);
        }
        return CommandResult.valueOf(relay(incus, guard.protocolIn, guard.protocolOut, TerminalStreams.err()));
    }

    /**
     * Whether this connection starts a stopped instance: {@code --start}, unless a host integration's
     * command made it ({@link dev.incusspawn.ssh.SshKeyManager#NO_START_ENV}). That command runs from
     * a start preparing the instance, such as herdr adding it (#2038), so it is served as a plain
     * {@code ssh} is: waiting for that start, or preparing it again, would stall both.
     */
    static boolean starts(boolean start, java.util.Map<String, String> env) {
        return start && !"1".equals(env.get(dev.incusspawn.ssh.SshKeyManager.NO_START_ENV));
    }

    /**
     * Runs {@link #guestCommand} with the connection on {@code in} and {@code out}, and shows its
     * stderr on {@code err} as text: ssh passes a ProxyCommand's stderr to the terminal untouched,
     * and whatever runs in the instance decides it.
     */
    int relay(dev.incusspawn.incus.IncusClient incus, InputStream in, OutputStream out, PrintStream err) {
        var guestErr = new GuestStderr(err);
        try {
            return GuestExec.in(incus, instance).unbounded("an ssh connection, open for as long as its client keeps it")
                    .as(0, 0, "/", guestCommand()).piped(in, out, guestErr).orThrow().exitCode();
        } finally {
            guestErr.close();  // a last line without a break, even when the exec fails
        }
    }

    /**
     * Whether the instance runs, starting a stopped one with {@code --start}: the ProxyCommand
     * {@code isx branch --format=json} hands an orchestrator (#1720), which reconnects to an
     * instance it believes awake after a host restart or a stop. The Host block a plain {@code ssh}
     * reads has no {@code --start}, so {@code ssh <name>} never starts anything. Why not is an
     * error: ssh shows the ProxyCommand's stderr, and stdout is the connection's stream.
     */
    boolean ensureRunning(IncusClient incus, InstanceLockManager locks) throws InterruptedException {
        if (!start) return checkInstanceRunning(incus);
        var shown = line(instance);
        try {
            // One read: whether it exists, runs, and holds this boot's secret
            var read = incus.instanceMetadataOrThrow(instance);
            if (read == null) {
                BuildOutput.error(format("no instance named '%s' found.", shown), TerminalText.literal("Run 'isx list' to see available instances."));
                return false;
            }
            // Every connection runs this, git and scp included: one already up with this boot's secret,
            // which no isx process is starting or stopping, is used as it is. One Incus restored running
            // after a host reboot has an empty /run/isx, so it is prepared like a stopped one
            var running = "Running".equalsIgnoreCase(read.path("status").asText(""));
            if (running && !locks.isHeldByOther(instance) && InstanceLifecycle.readyForThisBoot(read)) return true;
            // Running but held: a start delivering its proofs, or a stop. Waiting out a stop must not
            // undo it, so an instance that was up when this connection came and is down once it may
            // act is refused, never started again.
            InstanceStart.start(incus, locks, InstanceName.of(instance), BuildOutput.bound(), !running ? preparer : (i, n, out) -> {
                if (!"Running".equalsIgnoreCase(i.getInstanceStatus(n.value()))) {
                    throw new InstancePrep.Refused("'" + n + "' was stopped while this connection waited for it.", false);
                }
                preparer.prepare(i, n, out);
            }, SshProxyCommand::readyForThisBoot, InstanceStart.WAIT);
            return true;
        } catch (InstancePrep.Refused e) {
            if (!e.reported()) InstancePrep.reportRefusal(e.getMessage());
            return false;
        } catch (RuntimeException e) {
            BuildOutput.error(format("could not start '%s': %s", shown, line(failure(e))));
            return false;
        }
    }

    /**
     * After waiting for another connection's start: whether it left the instance up with this
     * boot's secret, as the first read asks, so this connection does not prepare it again.
     */
    private static boolean readyForThisBoot(IncusClient incus, InstanceName name) {
        var read = incus.instanceMetadataOrThrow(name.value());
        return read != null && "Running".equalsIgnoreCase(read.path("status").asText(""))
                && InstanceLifecycle.readyForThisBoot(read);
    }

    /** A socket listening on port 22 (hex {@code 0016}), as a line of {@code /proc/net/tcp} or {@code tcp6} shows it. */
    static final String SSHD_LISTENING = ":0016 [0-9A-F]*:0000 0A";
    /** At most how many seconds the guest waits for sshd to listen before connecting anyway. */
    static final int SSHD_WAIT_SECONDS = 20;

    /**
     * What the exec runs in the instance: the end of the ssh connection.
     * <p>
     * A start returns once the guest answers an exec, about a second before sshd listens, so an
     * immediate {@code ssh} would be refused (#1699). The wait is here rather than on every start:
     * only an SSH connection pays it. It has to happen before the connection is handed on, since
     * ssh has already written its banner to stdin and a retried exec would lose it. The probe reads
     * the kernel's socket table, so it logs no connection in sshd. It waits only while systemd is
     * still starting the guest, which includes the moment right after a start when
     * {@code systemctl} cannot reach the system bus yet and prints nothing; a guest without
     * {@code systemctl} is not waited for. After that a stopped or
     * failed sshd will not come, and {@code nc} reports the refusal at once, as before. The
     * deadline is wall clock, since early in boot a {@code systemctl} call to a busy PID 1 can take
     * far longer than a pass's sleep; it is set on the first miss, so a ready instance forks no
     * {@code date}.
     * <p>
     * Once port 22 is listening, an {@code sshd} on {@code PATH} answers the connection itself in
     * inetd mode ({@code -i}) on the exec's pipes, rather than {@code nc} copying every byte to it
     * over loopback. It does so only after {@code sshd -t} passes, since an exec'd sshd that
     * fails takes the connection with it. A config edited into an error or a missing
     * privilege separation directory (Ubuntu's socket-activated sshd before its first connection)
     * goes to {@code nc} and the running server instead. What this gives up is in
     * design/instances.md "SSH Key Management"; what the probe and the guard cost is in
     * docs/dev/PERFORMANCE-NOTES.md "`sshd -i` in place of `nc` in the guest".
     */
    static String[] guestCommand() {
        return new String[]{"sh", "-c",
                "end=; up=0; while :; do"
                        + " if grep -qs '" + SSHD_LISTENING + "' /proc/net/tcp6 /proc/net/tcp; then up=1; break; fi;"
                        + " case $(systemctl is-system-running 2>/dev/null) in initializing|starting) ;;"
                        + " '') command -v systemctl >/dev/null || break ;; *) break ;; esac;"
                        + " now=$(date +%s); : ${end:=$((now + " + SSHD_WAIT_SECONDS + "))}; [ $now -ge $end ] && break;"
                        + " sleep 0.1; done;"
                        + " if [ \"$up\" = 1 ] && s=$(command -v sshd 2>/dev/null)"
                        + " && \"$s\" -t </dev/null >/dev/null 2>&1; then exec \"$s\" -i; fi;"
                        + " exec nc localhost 22"};
    }

    /** Where giving a missed boot its secret reports: stderr only, as stdout is the connection's stream. */
    Output secretOutput() {
        return TerminalOutput.stderrOnly();
    }

    /**
     * Whether the instance runs, saying why not as an error: ssh shows the ProxyCommand's stderr,
     * and an error writes nothing to stdout, which is the connection's stream. A running one whose
     * boot lacks its secret is given it, as {@code isx mcp} gives one (#1975); one read when it holds it.
     */
    boolean checkInstanceRunning(dev.incusspawn.incus.IncusClient incus) {
        var shown = line(instance);
        try {
            var read = incus.instanceMetadataOrThrow(instance);
            var status = read == null ? "" : read.path("status").asText("");
            if (status.isEmpty()) {
                BuildOutput.error(format("no instance named '%s' found.", shown), TerminalText.literal("Run 'isx list' to see available instances."));
                return false;
            }
            if (!"Running".equalsIgnoreCase(status)) {
                BuildOutput.error(format("'%s' is not running: its status is %s.", shown, line(status)),
                        format("Start it with 'isx start %s', then connect again.", shown));
                return false;
            }
            // Restored running by Incus after a host reboot, it has an empty /run/isx: give it its
            // secret and proofs, or its shell's agent gets a 401. Never a start. Free for a container
            // whose boot holds them; stdout is the connection's stream, so what it says goes to stderr.
            // A delivery that fails is warned, and never refuses the connection. One isx did not make
            // (no parent stamp, which isx shell refuses) is never written isx's secret
            if (read.path("config").pathText(Metadata.PARENT, "").isEmpty()) return true;
            var out = secretOutput();
            var box = InstanceName.of(instance);
            try {
                InstanceLifecycle.giveSecretIfMissing(incus, box, read, out);
            } catch (RuntimeException e) {
                out.warn(InstanceLifecycle.secretNotGiven(box, failure(e)), InstanceLifecycle.secretNotGivenAdvice(box));
            }
            return true;
        } catch (Exception e) {
            BuildOutput.error(format("could not read the status of '%s': %s", shown, line(failure(e))));
            return false;
        }
    }
}
