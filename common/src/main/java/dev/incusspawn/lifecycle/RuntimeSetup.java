package dev.incusspawn.lifecycle;

import io.hyperfoil.tools.jjq.value.JqValue;
import dev.incusspawn.Warnings;
import dev.incusspawn.config.BuildSource;
import dev.incusspawn.config.NetworkMode;
import dev.incusspawn.incus.BridgeSubnetCheck;
import dev.incusspawn.incus.CidrUtils;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.IncusException;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.Terminfo;
import dev.incusspawn.incus.Metadata;
import dev.incusspawn.proxy.InstanceSecret;
import dev.incusspawn.proxy.ProofToken;
import dev.incusspawn.ssh.HostKeys;
import dev.incusspawn.ssh.SshKeyManager;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Output;
import dev.incusspawn.util.TerminalText;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;
import static dev.incusspawn.util.TerminalText.literal;
import static dev.incusspawn.util.TerminalText.number;

/**
 * Post-start setup of a new instance: the config prefetched before its start, the setup script,
 * and SSH. Split out of {@link InstanceLifecycle}, which calls it.
 */
public final class RuntimeSetup {

    private RuntimeSetup() {}

    /**
     * Take what {@link #setupRuntime} needs from {@code configured}, the new instance as
     * {@link InstanceLifecycle#configureBranch} returned it, then start it. Used by
     * {@link BranchFlow}, behind both {@code isx branch} and the TUI.
     *
     * <p>Nothing is pushed into the instance between the two: Incus stops its forkfile file
     * server on start, and one still finishing a push makes the start wait a full second.
     * Anything the instance needs goes into the post-start setup script instead -- its secret
     * included.
     */
    public static RuntimeConfig prefetchAndStart(IncusClient incus, InstanceName name, MachineType machineType,
                                                 JqValue configured) {
        return prefetchAndStart(incus, name, machineType, null, false, hostTerminfo(), configured);
    }

    /**
     * As {@link #prefetchAndStart(IncusClient, InstanceName, MachineType, JqValue)}, reusing a subnet
     * conflict diagnostic that {@link BranchFlow#preflight} already computed so it is not probed twice.
     */
    public static RuntimeConfig prefetchAndStart(IncusClient incus, InstanceName name, MachineType machineType,
                                                 String prefetchedSubnetDiagnostic, JqValue configured) {
        return prefetchAndStart(incus, name, machineType, prefetchedSubnetDiagnostic, true, hostTerminfo(), configured);
    }

    /**
     * @param terminfo the host's terminfo read for the terminal, which the start does not wait for:
     *                 begun when the branch began, beside its copy, and taken only by the setup
     *                 script after the start (#3381)
     */
    static RuntimeConfig prefetchAndStart(IncusClient incus, InstanceName name, MachineType machineType,
                                          String prefetchedSubnetDiagnostic, boolean hasSubnetDiag,
                                          CompletableFuture<String> terminfo, JqValue configured) {
        var prefetched = runtimeConfig(incus, configured, prefetchedSubnetDiagnostic, hasSubnetDiag, terminfo);
        BuildOutput.stepStart(machineType == MachineType.VM ? "Starting VM" : "Starting container");
        // The bound output, like the rest of BranchFlow's: the TUI branches on the released terminal
        // and copies its warnings into its log, since the shell after it draws over them.
        InstanceLifecycle.startInstance(incus, name, BuildOutput.bound());
        BuildOutput.stepDone();
        return prefetched;
    }

    /**
     * Pre-fetch instance metadata that setupRuntime needs, while the container
     * is still stopped. Reading config from a stopped container avoids lock
     * contention with the seccomp_notify handler that activates on start.
     */
    public static RuntimeConfig prefetchRuntimeConfig(IncusClient incus, String name) {
        var instance = incus.instanceMetadataOrThrow(name);
        if (instance == null) throw new IncusException("Failed to read config from " + name);
        return runtimeConfig(incus, instance, null, false, hostTerminfo());
    }

    private static CompletableFuture<String> hostTerminfo() {
        return Terminfo.fromHost(System.getenv("TERM"));
    }

    private static RuntimeConfig runtimeConfig(IncusClient incus, JqValue instance,
                                               String prefetchedSubnetDiagnostic, boolean hasSubnetDiag,
                                               CompletableFuture<String> terminfo) {
        var config = IncusClient.configByPrefix(instance, "");
        var buildSourceJson = config.getOrDefault(Metadata.BUILD_SOURCE, "");
        var hasSshKeys = hasSshCapability(config.getOrDefault(Metadata.SSH_SETUP, ""), buildSourceJson);
        var workdir = config.getOrDefault(Metadata.WORKDIR, "");
        var shellCommand = config.getOrDefault(Metadata.SHELL_COMMAND, "");
        var subnetDiag = hasSubnetDiag
                ? prefetchedSubnetDiagnostic
                : (System.getenv("TMUX") != null ? BridgeSubnetCheck.detectConflictDiagnostic(incus) : null);
        return new RuntimeConfig(buildSourceJson, hasSshKeys, workdir, shellCommand,
                subnetDiag, terminfo, config.getOrDefault(Metadata.STATIC_IP, ""),
                config.getOrDefault(Metadata.STATIC_GATEWAY, ""),
                Metadata.templateOf(config), instance);
    }

    /**
     * @param hostTerminfo  the host's terminfo source for the terminal, still being read, or null for none
     * @param staticIp      the address {@code configureBranch} assigned, or "" for none
     * @param staticGateway the bridge gateway {@code configureBranch} recorded, or "" for none
     * @param instance      the instance as read before the start, or null
     */
    public record RuntimeConfig(String buildSourceJson, boolean hasSshKeys,
                                String workdir, String shellCommand,
                                String subnetDiagnostic, CompletableFuture<String> hostTerminfo, String staticIp,
                                String staticGateway, String templateName, JqValue instance) {

        /** The host's terminfo source the setup script installs, waiting for its read, or null for none. */
        public String terminfo() {
            return hostTerminfo == null ? null : hostTerminfo.join();
        }

        public IncusClient.ShellPrep toShellPrep() {
            var id = instance == null ? null : instance.path("config").path(IncusClient.ShellPrep.INSTANCE_ID).asText(null);
            return IncusClient.ShellPrep.fromPrefetched(
                    workdir, shellCommand, buildSourceJson, subnetDiagnostic,
                    terminfo() != null, templateName, id);
        }
    }

    /**
     * How long a branch waits for its new instance to answer the setup script. A run of it may
     * still take {@link #setupRunLimit}, then it is killed.
     */
    static final int SETUP_WAIT_SECONDS = 30;

    /** The longest the setup script waits for the instance's address, polling every 50 ms. */
    static final Duration ADDRESS_WAIT = Duration.ofSeconds(15);

    /**
     * The longest the setup script waits for each tool's {@code ready} check, polling every
     * 200 ms. The check's own run time counts: {@code timeout} ends the wait, a slow check
     * included, and kills what is left {@link #TOOL_READY_KILL_GRACE} later.
     */
    static final Duration TOOL_READY_WAIT = Duration.ofSeconds(15);

    /** How long a tool's ready wait has to end after {@code timeout}'s TERM, before its KILL. */
    static final Duration TOOL_READY_KILL_GRACE = Duration.ofSeconds(1);

    /**
     * What a branch's setup may take of the {@link InstanceLifecycle#secretLock} beyond a start's
     * readiness wait and delivery: its own wait for an answer, its wait for the address, and the
     * ready waits of the two built-in tools that declare one.
     */
    static final Duration SETUP_HOLD = Duration.ofSeconds(SETUP_WAIT_SECONDS).plus(ADDRESS_WAIT)
            .plus(TOOL_READY_WAIT.plus(TOOL_READY_KILL_GRACE).multipliedBy(2));

    /**
     * How long one run of the setup script may take before it is killed: the delivery's limit,
     * plus every wait the script makes itself, so only a guest that blocks it reaches this.
     */
    static Duration setupRunLimit(String buildSourceJson) {
        var buildSource = BuildSource.fromJson(buildSourceJson);
        long tools = buildSource == null ? 0 : buildSource.getTools().values().stream()
                .filter(tool -> tool.getReady() != null && !tool.getReady().isBlank()).count();
        return IncusClient.READY_SCRIPT_LIMIT.plus(ADDRESS_WAIT)
                .plus(TOOL_READY_WAIT.plus(TOOL_READY_KILL_GRACE).multipliedBy(tools));
    }

    /**
     * Post-start setup: home ownership, SSH keys. A proxy-only instance's network is restricted
     * on the host before it starts ({@link ProxyOnlyAcl}), so nothing here restricts it.
     * GUI and the inbox are NOT handled here — they must be configured before start.
     *
     * @param prefetched config read before start to avoid seccomp lock contention
     * @param secret     the instance secret to put in place (#934), or null for none
     * @param mcpCaller  whether the instance holds the {@code mcp-caller} grant, which the same
     *                   exec reconciles its Claude Code registration with (#1182)
     * @param workshop   whether it holds a workshop session, whose server the same exec registers (#3339)
     * @param placeholders the variables to give the secret's proof tokens in (#1106)
     * @param out        where the wait is shown, and a setup that may be incomplete is reported,
     *                   rather than bare stderr: the TUI keeps a branch's in its log (#1646)
     * @return the instance's SSH Host entry and host-key pin, being written while the caller goes on
     *         with the start; the caller finishes it before the host integrations and before any
     *         cleanup of a failed branch ({@link SshHostEntry#finish})
     */
    public static SshHostEntry setupRuntime(IncusClient incus, InstanceName name,
                                   NetworkMode networkMode, RuntimeConfig prefetched, InstanceSecret.Delivery secret,
                                   boolean mcpCaller, boolean workshop, List<ProofToken.Placeholder> placeholders,
                                   Output out) {
        // Build a single setup script that handles readiness polling, home
        // ownership, terminfo, and tool readiness — all in one exec call.
        // Each additional exec round trip blocks for seconds due to
        // seccomp_notify lock contention during container startup.
        var sshKeys = prefetched.hasSshKeys() ? sshKeysToInject(out) : List.<String>of();
        var setupScript = buildSetupScript(prefetched, prefetched.buildSourceJson(), networkMode, sshKeys, secret != null,
                GuestHostname.script(name.value(), prefetched.instance()));
        out.stepStart("Waiting for the instance to start");
        var env = secret != null ? InstanceSecret.guestEnv(secret, mcpCaller, workshop, placeholders) : Map.<String, String>of();
        long waiting = System.nanoTime();
        var answer = incus.pollUntilReadyOutput(name.value(), SETUP_WAIT_SECONDS,
                setupRunLimit(prefetched.buildSourceJson()), env, "sh", "-c", setupScript);
        if (answer == null) {
            out.stepBreak();
            // What was waited, which a run of the script started near the end can take past SETUP_WAIT_SECONDS
            long waited = Math.max(SETUP_WAIT_SECONDS, (System.nanoTime() - waiting) / 1_000_000_000L);
            out.warn(format("The start-up setup of %s did not finish within %s seconds, so it may not be complete.",
                    name, number(waited)));
        } else {
            out.stepDone();
        }

        return configureSshHostEntry(name, prefetched.hasSshKeys(), prefetched.staticIp(), HostKeys.parse(answer));
    }

    /**
     * Build a shell script that performs all post-start setup in one exec: SSH keys, terminfo,
     * the instance secret, home ownership, network readiness and tool readiness. Batching avoids multiple exec round
     * trips that each block due to seccomp_notify lock contention during container startup.
     *
     * <p>SSH keys and terminfo travel inside the script rather than being pushed into the
     * stopped instance beforehand. A start stops Incus's forkfile helper (which serves file
     * pushes to a stopped instance) and, if a push is still finishing, forkfile re-checks only
     * once a second -- so a push just before the start cost a full second of every branch.
     *
     * <p>The script may run more than once ({@code pollUntilReady} retries it), so every step
     * is idempotent.
     */
    static String buildSetupScript(RuntimeConfig prefetched, String buildSourceJson,
                                   NetworkMode networkMode, List<String> sshKeys) {
        return buildSetupScript(prefetched, buildSourceJson, networkMode, sshKeys, false);
    }

    /** @param deliverSecret whether the script puts in place the secret its exec environment carries */
    static String buildSetupScript(RuntimeConfig prefetched, String buildSourceJson,
                                   NetworkMode networkMode, List<String> sshKeys, boolean deliverSecret) {
        return buildSetupScript(prefetched, buildSourceJson, networkMode, sshKeys, deliverSecret, "");
    }

    /**
     * @param hostname {@link GuestHostname#script}, after the secret's delivery, which unsets the
     *                 variables carrying it, so nothing it runs inherits them
     */
    static String buildSetupScript(RuntimeConfig prefetched, String buildSourceJson,
                                   NetworkMode networkMode, List<String> sshKeys, boolean deliverSecret,
                                   String hostname) {
        var sb = new StringBuilder();
        // The static .network config is pushed into the stopped container before start
        // (see configureBranch). A container applies it first thing rather than waiting ~200 ms
        // for networkd, which is ordered after udev, to come up and apply it (#801); a VM's
        // address is DHCP's until then, and there already. Airgap branches have no NIC, so they
        // drop the static file copied from their source instead.
        if (networkMode != NetworkMode.AIRGAP) {
            sb.append(InstanceNetwork.APPLY_STATIC_ADDRESS).append('\n');
            var resolvFix = resolvConfFix(prefetched != null ? prefetched.staticGateway() : null);
            if (resolvFix != null) sb.append(resolvFix).append('\n');
        } else {
            sb.append(InstanceNetwork.DROP_STATIC_ADDRESS).append('\n');
        }
        if (prefetched != null && prefetched.terminfo() != null) {
            sb.append(Container.heredoc("tic -x - 2>/dev/null", prefetched.terminfo())).append('\n');
        }
        if (deliverSecret) sb.append(InstanceSecret.GUEST_SCRIPT).append('\n');
        sb.append(hostname);
        // Best-effort like the other steps: only the address check below decides whether
        // the script succeeded, which is what pollUntilReady retries on.
        sb.append("chown agentuser:agentuser /home/agentuser || true");
        if (!sshKeys.isEmpty()) {
            // As agentuser, so after the home is theirs: a branch of an instance copies the ~/.ssh
            // agentuser owns, so a symlink there must not steer a root write (#1698). The closing
            // true takes the next step's separator, which may not follow a heredoc's end.
            sb.append('\n').append(Container.heredoc(asAgentuser(WRITE_KEYS), String.join("\n", sshKeys)))
              .append("\ntrue");
            // The host keys to pin (#1863), on the answer this exec gives anyway. Before the
            // address check below, which alone decides whether the script succeeded.
            sb.append('\n').append(HostKeys.GUEST_SCRIPT);
        }
        // Confirm the address is up, polled every 50 ms, since a coarser interval is paid in
        // full by every branch that waits. Airgap branches have no NIC, so the wait would always
        // time out — skip it. An address that never came up ends the script with the check's
        // failure, so the tool waits after it, which never fail it, cannot turn it into an answer
        // (pollUntilReadyOutput tries it again while the wait lasts) nor hold up that retry.
        if (networkMode != NetworkMode.AIRGAP) {
            var addressUp = addressUpCheck(prefetched != null ? prefetched.staticIp() : null);
            sb.append("\n{ ")
              .append("for i in $(seq 1 ").append(ADDRESS_WAIT.toMillis() / 50).append("); do ")
              .append(addressUp).append(" && break; sleep 0.05; done; ")
              .append(addressUp).append("; } || exit");
        }
        var buildSource = BuildSource.fromJson(buildSourceJson);
        if (buildSource != null) {
            for (var tool : buildSource.getTools().values()) {
                if (tool.getReady() == null || tool.getReady().isBlank()) continue;
                // Bounded by time, the check's own runs included, so setupRunLimit covers it;
                // a tool not ready in time does not fail the script, as before
                var wait = "while ! (" + tool.getReady() + ") >/dev/null 2>&1; do sleep 0.2; done";
                sb.append("; timeout -k ").append(TOOL_READY_KILL_GRACE.toSeconds()).append(' ')
                  .append(TOOL_READY_WAIT.toSeconds()).append(" sh -c ").append(Container.shellQuote(wait))
                  .append(" || true");
            }
        }
        return sb.toString();
    }

    /**
     * Idempotent check-and-write of {@code /etc/resolv.conf} for {@code staticGateway}, run inside
     * the post-start setup script so a branch does not pay a second guest exec just to verify DNS.
     * Returns null unless {@code staticGateway} parses as a numeric IP address.
     */
    static String resolvConfFix(String staticGateway) {
        if (staticGateway == null || staticGateway.isBlank()) return null;
        try {
            var gw = java.net.InetAddress.ofLiteral(staticGateway.strip()).getHostAddress();
            // Bounded like ProxyConfig.readResolvConf: root in the guest may have put a FIFO or a
            // link to an endless file there, and this runs in every start's readiness exec, whose
            // limit, IncusClient.READY_SCRIPT_LIMIT, is far longer. A read cut short is rewritten
            // like any wrong file, only once rm removed it, so a FIFO rm cannot remove (one
            // bind-mounted there) is never opened for a write, which would block as long as the read.
            return "timeout 5 head -c 4096 /etc/resolv.conf 2>/dev/null"
                    + " | grep -qxF 'nameserver " + gw + "'"
                    + " || { rm -f /etc/resolv.conf && printf 'nameserver %s\\n' '" + gw + "' > /etc/resolv.conf; }";
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * The setup script's test for the instance's network being up. It looks for the address,
     * not at an interface: a VM's NIC keeps its kernel's predictable name rather than eth0
     * (#997), and the assigned address is the one the proxy identifies the instance by, where
     * any address would also take a nested docker0's.
     */
    static String addressUpCheck(String staticIp) {
        try {
            // Normalized, so only digits and dots reach the shell
            var ip = CidrUtils.longToIp(CidrUtils.ipToLong(staticIp));
            return "ip -4 -o addr show | grep -qF ' inet " + ip + "/'";
        } catch (RuntimeException noAddress) {
            // Nothing to look for: a default route, which a nested docker0 does not add
            return "ip -4 route show default | grep -q .";
        }
    }

    /**
     * The public keys an SSH-capable instance should accept: the isx-managed key (created on
     * first use) plus the user's own default key, if any. Host-side only; empty, with a
     * notice, when there is none.
     */
    static List<String> sshKeysToInject(Output out) {
        // Ensure managed key infrastructure exists (creates lazily for pre-existing installs)
        try {
            if (!SshKeyManager.exists()) {
                SshKeyManager.ensureKeyPairExists();
            }
        } catch (Exception e) {
            // Said, not swallowed: an unreadable key's error names the chown that fixes it (#3053)
            out.warn(literal("The instance will not accept isx's SSH key"),
                    lines(e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName()));
        }

        var keys = acceptedKeys();
        if (keys.isEmpty()) {
            out.step("SSH is available but no public key found.");
        }
        return keys;
    }

    /**
     * The isx-managed key and the user's own default key, those that exist, read without creating
     * either and without a word: the start path, which the TUI reaches, may not print.
     */
    static List<String> acceptedKeys() {
        var keys = new java.util.ArrayList<String>();

        if (SshKeyManager.exists()) {
            try {
                keys.add(SshKeyManager.publicKeyContent());
            } catch (Exception ignored) {}
        }

        var home = System.getProperty("user.home");
        for (var keyName : List.of("id_ed25519.pub", "id_ecdsa.pub", "id_rsa.pub")) {
            var candidate = Path.of(home, ".ssh", keyName);
            if (Files.exists(candidate)) {
                try {
                    var personalKey = Files.readString(candidate).strip();
                    if (!personalKey.isEmpty() && !keys.contains(personalKey)) {
                        keys.add(personalKey);
                    }
                } catch (IOException ignored) {}
                break;
            }
        }
        return keys;
    }

    /**
     * What a start for use of an SSH-capable instance adds to the guest script its readiness probe
     * runs (#1640): the accepted keys, so a {@code --no-start} branch is reachable after its first
     * start as a started branch is, and sshd's host keys, printed for the probe's answer to pin
     * (#1863). Empty when there are none, when no key isx holds logs in.
     */
    static String sshStartScript() {
        var keys = acceptedKeys();
        return keys.isEmpty() ? "" : "\n" + authorizeKeysScript(keys) + "\n" + HostKeys.GUEST_SCRIPT;
    }

    /**
     * Shell setting {@code b} to the base64 blob of the key line in {@code k}: a key is the same
     * key whatever its comment or options, so a user's {@code from="..."} copy of one counts.
     */
    private static final String KEY_BLOB = "b=${k#* }; b=${b%% *};";

    /** Shell, run as agentuser with its home as {@code $1}, that sets {@code f} and makes a 0700 {@code ~/.ssh}. */
    private static final String KEYS_DIR = "d=\"$1/.ssh\"; f=\"$d/authorized_keys\"; umask 077;"
            + " mkdir -p \"$d\" && chmod 700 \"$d\"";

    /**
     * Shell, run as agentuser with its home as {@code $1}, that makes {@code authorized_keys} hold
     * exactly the keys on its stdin, 0600: a branch's keys replace what its source held. A file
     * agentuser does not own, which root's write used to repair, is removed first, as agentuser
     * may in its own {@code ~/.ssh}.
     */
    static final String WRITE_KEYS = KEYS_DIR + " && { [ ! -e \"$f\" ] || [ -O \"$f\" ] || rm -f \"$f\"; }"
            + " && cat > \"$f\" && chmod 600 \"$f\"";

    /**
     * Shell, run as agentuser with its home as {@code $1}, that adds each key on its stdin which
     * {@code authorized_keys} lacks, keeping what it already accepts: unlike a branch, whose file
     * {@link #WRITE_KEYS} writes whole, a started instance may hold keys its user added.
     */
    static final String APPEND_KEYS = KEYS_DIR + ";"
            + " [ -s $f ] && [ -n \"$(tail -c1 $f)\" ] && echo >> $f;"
            + " while IFS= read -r k; do " + KEY_BLOB + " [ -n \"$b\" ] && ! " + activeLinesHold("$f")
            + " && printf \"%s\\n\" \"$k\" >> $f; done; chmod 600 $f";

    /**
     * Shell running {@code script} on its stdin as agentuser, never as root, with its home as
     * {@code $1}. Bounded, since agentuser controls the file the script writes and may make it a
     * FIFO. Its environment is cleared, since agentuser can read it while it runs: nothing the exec
     * carries reaches agentuser, whatever a later step adds or forgets to unset. Best-effort and
     * quiet, like the steps around it.
     */
    private static String asAgentuser(String script) {
        return "(cd /home/agentuser && timeout 10 runuser -u agentuser -- env -i HOME=/home/agentuser"
                + " PATH=/usr/bin:/bin sh -c '" + script + "' isx-keys /home/agentuser) >/dev/null 2>&1";
    }

    /**
     * Shell, run as root on the keys on its stdin, that succeeds only when {@code file} holds every
     * one on a line that is not commented out. agentuser controls that file, so the read is
     * bounded in time: a huge line or a FIFO swapped in fails it, which counts as a key missing and
     * leaves the decision to {@link #APPEND_KEYS}, under its own bound.
     */
    static String keysPresentCheck(String file) {
        return "timeout -k 1 2 sh -c 'while IFS= read -r k; do " + KEY_BLOB
                + " [ -z \"$b\" ] || " + activeLinesHold("\"$1\"") + " || exit 1; done' isx-check " + file;
    }

    /** Shell testing whether a line of {@code file} that is not a comment holds the key blob {@code $b}. */
    private static String activeLinesHold(String file) {
        return "grep -v \"^[[:space:]]*#\" " + file + " 2>/dev/null | grep -qF -- \"$b\"";
    }

    /**
     * Add {@code keys} to agentuser's {@code authorized_keys} ({@link #APPEND_KEYS}). As agentuser,
     * never as root: the user owns that directory, and a symlink there must not steer a root write
     * (#1640). Root first only reads, under a time bound ({@link #keysPresentCheck}), to skip the
     * user switch on the usual start, where every key is already there. It skips a symlinked
     * {@code ~/.ssh} or file and anything but a regular file. agentuser can still swap one in
     * between that test and the read, which then only tells root whether another file holds a
     * public key, within the same bound. Idempotent and never fails, as a readiness probe's script
     * must be.
     */
    static String authorizeKeysScript(List<String> keys) {
        var d = "/home/agentuser/.ssh";
        var f = d + "/authorized_keys";
        return "{ [ -d /home/agentuser ] && { " + Container.heredoc("keys=$(cat", String.join("\n", keys)) + "\n);"
                + " { [ ! -L " + d + " ] && [ ! -L " + f + " ] && [ -f " + f + " ]"
                + " && printf '%s\\n' \"$keys\" | " + keysPresentCheck(f) + "; }"
                + " || printf '%s\\n' \"$keys\" | " + asAgentuser(APPEND_KEYS) + "; }; } >/dev/null 2>&1; true";
    }

    /**
     * Give a started SSH-capable instance its {@code Host} entry if it has none, one for an
     * address it no longer has (#1640) or one running an isx that is gone (#2916), writing it
     * again too while another block runs a gone isx, which that write repoints, and pin the
     * host keys its probe reported (#1863). Local file reads when both are current, so the start
     * path pays nothing on every later start; the address is the one {@code configureBranch}
     * stamped, so it costs no request either.
     *
     * @param probeAnswer what the readiness probe's guest script printed ({@link HostKeys#parse});
     *     null or without keys pins nothing, and the block still works for a client that does not
     *     insist on checking
     * @param out where a private key isx cannot read is warned about, on every start while it lasts
     */
    static void ensureSshHostEntry(InstanceName name, JqValue instance, String probeAnswer, Output out) {
        // Before the pair's check: a key whose .pub is gone too still fails every ssh, and a start
        // makes no key, so nothing else would say so
        warnIfKeyUnreadable(name, out);
        if (!SshKeyManager.exists()) return;
        var address = instance.path("config").pathText(Metadata.STATIC_IP, "");
        // The pin first, so a strict client never meets a block whose key is not there yet
        SshKeyManager.pinHostKeys(name, address, HostKeys.parse(probeAnswer));
        // A block running an isx that is gone is stale too, the instance's or another's: isx moved,
        // and the write repoints them all (#2916)
        var isx = SshKeyManager.isxPath();
        if (SshKeyManager.hostEntryNeedsWrite(name.value(), address, isx)) {
            SshKeyManager.ensureSshConfigInclude();
            SshKeyManager.addHostEntry(name.value(), address, isx);
        }
        // herdr's machine targets the start alias (#2038), whose block may be lost or stale with the
        // instance's or alone. Only for an instance herdr reaches that way: one record read, then the
        // config read a current block costs
        if (HostIntegration.anyUsesStartAlias(name.value()) && !SshKeyManager.hasStartEntry(name.value(), isx)) {
            SshKeyManager.addStartEntry(name.value(), isx);
        }
    }

    /**
     * Configure the SSH host entry with Hostname directive, and pin the host keys the setup
     * reported (#1863), on a virtual thread: neither the shell nor anything else on the branch's
     * path reads them, and their two durable writes cost a branch 10 to 18 ms of syncs
     * (docs/dev/PERFORMANCE-NOTES.md "Durable host files on a branch's first start").
     *
     * @param staticIp the address {@code configureBranch} stamped, or "" for none (airgapped): the
     *     block's {@code Hostname} and the pin both name it, as on a start
     *     ({@link #ensureSshHostEntry}), so this costs no request. Never one the guest reports,
     *     since its interfaces are its own and pinning an address takes it off every other
     *     instance's line.
     */
    static SshHostEntry configureSshHostEntry(InstanceName name, boolean hasSsh, String staticIp,
                                              List<HostKeys.HostKey> hostKeys) {
        if (!SshKeyManager.exists() || !hasSsh) return SshHostEntry.NONE;
        // The writes' own warnings (a lock wait, a pin not written) are kept for finish, so they
        // print beside the SSH line rather than under whichever step is live meanwhile
        var task = new FutureTask<>(() -> {
            var warnings = new ArrayList<TerminalText>();
            // Notices of a lock wait too: a shell may own the terminal by now
            return Warnings.collectedWithWaits(warnings, () -> {
                boolean includeConfigured = false;
                try {
                    includeConfigured = SshKeyManager.ensureSshConfigInclude();
                    SshKeyManager.pinHostKeys(name, staticIp, hostKeys);
                    return new SshHostEntry.Written(includeConfigured, SshKeyManager.addHostEntry(name.value(), staticIp), null, warnings);
                } catch (RuntimeException e) {
                    return new SshHostEntry.Written(includeConfigured, false, e.getMessage(), warnings);
                }
            });
        });
        Thread.ofVirtual().name("isx-ssh-entry").start(task);
        return new SshHostEntry(name, task);
    }

    /**
     * A started branch's Host entry and host-key pin, being written beside the rest of its start;
     * {@link #finish} waits for them and says how to connect.
     */
    public static final class SshHostEntry {
        /** Nothing to wait for: an instance without SSH, or a host without isx's key pair. */
        public static final SshHostEntry NONE = new SshHostEntry(null, null);

        record Written(boolean includeConfigured, boolean hostConfigured, String failure, List<TerminalText> warnings) {}

        private final InstanceName name;
        private final FutureTask<Written> task;
        private boolean finished;

        private SshHostEntry(InstanceName name, FutureTask<Written> task) {
            this.name = name;
            this.task = task;
        }

        /**
         * Wait for the writes ({@link #await}) and report on {@code out} how to connect, or why ssh
         * fails. Only the first call reports.
         */
        public void finish(Output out) {
            if (task == null || finished) return;
            finished = true;
            var written = await();
            written.warnings().forEach(warning -> Warnings.warn(out, warning));
            boolean keyUnreadable = warnIfKeyUnreadable(name, out);
            if (written.failure() != null) {
                out.warn(InstanceLifecycle.sshEntryNotWritten(name, written.failure()), InstanceLifecycle.sshEntryNotWrittenAdvice(name));
            }
            if (keyUnreadable) {
                // The warning above says 'ssh' fails, so no line here offers it or calls SSH available
                out.step(format("Connect with: isx shell %s", name));
            } else if (written.hostConfigured() && written.includeConfigured()) {
                out.step(format("SSH access: ssh %s", name));
            } else if (written.hostConfigured()) {
                out.step(format("SSH access: ssh -F ~/.config/incus-spawn/ssh/config %s", name));
            } else {
                out.step(format("SSH is available — connect with: isx shell %s", name));
            }
        }

        /**
         * Wait for the writes, reporting nothing: for a branch that failed, whose cleanup comes
         * next. An interrupt is waited through and passed on afterwards, since the writes are bounded
         * by their lock's timeout and the cleanup must not remove the entry while it is being written.
         *
         * @return what was written; null when there was nothing to write
         */
        Written await() {
            if (task == null) return null;
            Written written;
            boolean interrupted = false;
            try {
                while (true) {
                    try {
                        written = task.get();
                        break;
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
            } catch (ExecutionException e) {
                // What the writes throw as a RuntimeException is their failure, so only an Error is left
                if (e.getCause() instanceof Error error) throw error;
                if (e.getCause() instanceof RuntimeException failure) throw failure;
                throw new IllegalStateException(e.getCause());
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
            return written;
        }
    }

    /**
     * A key pair isx counts as present, whose private half it cannot read, gets the instance's
     * entry and is accepted by it, but every ssh fails with {@code Permission denied}: said, with
     * the chown that fixes it, rather than left to ssh (#3075).
     *
     * @return whether it warned
     */
    private static boolean warnIfKeyUnreadable(InstanceName name, Output out) {
        var key = SshKeyManager.unreadableKey();
        if (key == null) return false;
        out.warn(format("isx cannot read its SSH key %s, so 'ssh %s' fails", line(key), name),
                line(SshKeyManager.unreadableKeyAdvice()));
        return true;
    }

    /** {@link #hasSshCapability(String, String)} from the instance the caller already read; false for null. */
    public static boolean hasSshCapability(JqValue instance) {
        if (instance == null) return false;
        var config = instance.path("config");
        return hasSshCapability(config.pathText(Metadata.SSH_SETUP, ""), config.pathText(Metadata.BUILD_SOURCE, ""));
    }

    /**
     * Whether an instance was built with SSH capability (sshd tool or explicit ssh-setup
     * config), from config values the caller already read. Used to avoid advertising SSH
     * access for containers that don't have sshd installed.
     */
    public static boolean hasSshCapability(String sshSetup, String buildSourceJson) {
        return !sshSetup.isEmpty() || hasSshdTool(buildSourceJson);
    }

    static boolean hasSshdTool(String buildSourceJson) {
        return BuildSource.installs(buildSourceJson, "sshd");
    }
}
