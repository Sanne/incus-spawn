package dev.incusspawn.command;

import dev.incusspawn.Environment;
import dev.incusspawn.config.SpawnConfig;
import dev.incusspawn.incus.BridgeAddress;
import dev.incusspawn.incus.BridgeSubnetCheck;
import dev.incusspawn.incus.BtrfsUsage;
import dev.incusspawn.incus.CidrUtils;
import dev.incusspawn.incus.Container;
import dev.incusspawn.incus.FirewalldCheck;
import dev.incusspawn.incus.FirewallDetector;
import dev.incusspawn.incus.FirewallDetector.DetectionResult;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.UfwCheck;
import dev.incusspawn.lifecycle.InstanceNetwork;
import dev.incusspawn.proxy.CertificateAuthority;
import dev.incusspawn.proxy.ProxyConfig;
import dev.incusspawn.proxy.ProxyService;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.HostFile;
import dev.incusspawn.util.OutputFormat;
import dev.incusspawn.util.RootFile;
import dev.incusspawn.util.TerminalText;
import dev.incusspawn.vm.VmManager;
import dev.incusspawn.Platform;
import dev.incusspawn.config.SecretRedactor;
import io.hyperfoil.tools.jjq.value.JqValue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.function.Predicate;

import static dev.incusspawn.util.BuildOutput.BOLD;
import static dev.incusspawn.util.BuildOutput.YELLOW;
import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.lines;
import static dev.incusspawn.util.TerminalText.literal;
import static dev.incusspawn.command.BaseCommand.askYesNo;

/**
 * The Linux host configuration steps of {@code isx init}: packages, Incus itself, user namespace
 * mappings, the firewall, the MITM proxy's redirect, host sysctls and KSM, the btrfs sudoers rule,
 * and the storage pool, default profile and bridge.
 * <p>
 * Host commands and step headers go through the {@link InitCommand} it is given, so a test that
 * overrides {@code runHostQuiet}, {@code captureOutput} or {@code restartProxyService} there
 * drives these steps too.
 */
class HostSetup {

    private final InitCommand init;
    private boolean useUfw;

    HostSetup(InitCommand init) {
        this.init = init;
    }

    private void restartProxyService() {
        // completeWithProxyService waits for this restart's proxy to answer, as for its own (#2619)
        // Only where to look: init's own service step starts or installs a service left down
        if (init.restartProxyService(() -> new String[] {ProxyService.CHECK_LOGS})) init.proxyRestartedEarlier = true;
    }

    private String captureOutput(String... command) {
        return init.captureOutput(command);
    }

    private boolean ran(String... command) {
        return init.ran(command);
    }

    private int runHostQuiet(String... command) {
        return init.runHostQuiet(command);
    }

    /**
     * Detect the host package manager. Returns the install command prefix
     * (e.g. {"dnf", "install", "-y"}) or null if none is found.
     */
    private String[] detectInstallCommand() {
        return detectInstallCommand(init::hostHasCommand);
    }

    static String[] detectInstallCommand(Predicate<String> has) {
        if (has.test("dnf"))    return new String[]{"dnf", "install", "-y"};
        if (has.test("apt"))    return new String[]{"apt", "install", "-y"};
        if (has.test("zypper")) return new String[]{"zypper", "install", "-y"};
        if (has.test("pacman")) return new String[]{"pacman", "-S", "--noconfirm"};
        return null;
    }

    static final String NO_PACKAGE_MANAGER = "No supported package manager found (dnf, apt, zypper, pacman).";

    /** The command that installs {@code packages} through the host's package manager, or null without one. */
    static List<String> installCommand(Predicate<String> has, String... packages) {
        var installCmd = detectInstallCommand(has);
        if (installCmd == null) return null;
        var cmd = new ArrayList<String>();
        cmd.add("sudo");
        cmd.addAll(List.of(installCmd));
        cmd.addAll(List.of(packages));
        return cmd;
    }

    /**
     * The root script's refresh of apt's package lists, run before its first apt install and not
     * again: a fresh Debian or Ubuntu host may have none, or stale ones that name versions its
     * mirror no longer serves, and the script is one shell, so the variable holds across its steps.
     * A refresh that fails, such as one broken third-party source, only warns: the install then
     * runs from the lists there are, and reports its own error if they will not do.
     */
    static final String APT_REFRESH = "[ -n \"${isx_apt_updated:-}\" ] || { isx_apt_updated=1;"
            + " apt-get update || echo \"" + HostSetup.APT_REFRESH_FAILED + "\" >&2; }";

    /**
     * The change that runs {@code cmd}, an {@link #installCommand}; on apt, its script refreshes the
     * package lists first ({@link #APT_REFRESH}), as the run with sudo does in {@link #install}.
     */
    static InitPlan.Change installChange(String what, List<String> cmd) {
        if (cmd == null) return InitPlan.Change.sudo(what, null);
        var change = InitPlan.Change.sudo(what, String.join(" ", cmd));
        if (!cmd.contains("apt")) return change;
        var lines = new ArrayList<String>();
        lines.add(APT_REFRESH);
        lines.addAll(change.script());
        return change.scripted(lines);
    }

    /** The packages init installs before its steps, as Fedora names them: those whose command is missing. */
    static List<String> missingDependencies(Predicate<String> has) {
        var missing = new ArrayList<String>();
        if (!has.test("openssl"))      missing.add("openssl");
        if (!has.test("ssh-keygen"))  missing.add("openssh-clients");
        if (!has.test("btrfs"))       missing.add("btrfs-progs");
        return missing;
    }

    /** The command installing {@code missing}, as this host's package manager names them; null without one. */
    static List<String> dependencyCommand(Predicate<String> has, List<String> missing) {
        var packages = new ArrayList<>(missing);
        // zypper uses "btrfsprogs" instead of "btrfs-progs"
        if (has.test("zypper")) {
            packages.replaceAll(p -> "btrfs-progs".equals(p) ? "btrfsprogs" : p);
        }
        // Debian/Ubuntu uses "openssh-client" (singular)
        if (has.test("apt")) {
            packages.replaceAll(p -> "openssh-clients".equals(p) ? "openssh-client" : p);
        }
        // Arch/pacman uses "openssh"
        if (has.test("pacman")) {
            packages.replaceAll(p -> "openssh-clients".equals(p) ? "openssh" : p);
        }
        return installCommand(has, packages.toArray(String[]::new));
    }

    /**
     * Where Incus looks for virtiofsd when its PATH has none, and where the Zabbly package keeps its
     * own. Without it Incus shares a VM's disks over 9p, which cannot be hot-plugged, so a VM build
     * fails at its first download or host directory (#853, #3480). Fedora's incus does not pull it in.
     */
    static final List<String> VIRTIOFSD_PATHS = List.of("/usr/libexec/virtiofsd", "/usr/lib/qemu/virtiofsd",
            "/usr/lib/virtiofsd", "/opt/incus/bin/virtiofsd");

    /** The device a host that can run VMs has. */
    static final String KVM_DEVICE = "/dev/kvm";

    /** Whether this host can run VMs and lacks the virtiofsd Incus needs for them. */
    static boolean lacksVirtiofsd(Predicate<String> hasCommand, Predicate<String> exists) {
        return exists.test(KVM_DEVICE) && !hasCommand.test("virtiofsd") && VIRTIOFSD_PATHS.stream().noneMatch(exists);
    }

    /**
     * Debian and Ubuntu releases older than the standalone package ship virtiofsd in this one, as
     * {@code scripts/local-incus.sh} knows: apt installs it when it has no virtiofsd.
     */
    static final String VIRTIOFSD_APT_FALLBACK = "qemu-system-common";

    /** What the plan says on a host that lacks virtiofsd and has no package manager isx knows. */
    static final String VIRTIOFSD_BY_HAND = "VM builds need the virtiofsd package: install it yourself, then run 'sudo systemctl restart incus'.";

    /** What a failed virtiofsd install says, in the run and in the root script. */
    static final String VIRTIOFSD_NOT_INSTALLED = "virtiofsd is not installed, so VM builds fail.";

    /** Incus looks for virtiofsd only as it starts: a daemon already running keeps using 9p. */
    static final String[] RESTART_INCUS = {"sudo", "systemctl", "try-restart", "incus"};

    /** What {@link #installVirtiofsd} would change: the install, then the restart. */
    static InitPlan.Change virtiofsdChange(Predicate<String> has) {
        var cmd = installCommand(has, "virtiofsd");
        var change = installChange("Install virtiofsd, which VMs need, and restart Incus", cmd);
        if (cmd == null) return change;
        var lines = new ArrayList<>(change.script());
        if (cmd.contains("apt")) {
            var fallback = installCommand(has, VIRTIOFSD_APT_FALLBACK);
            lines.set(lines.size() - 1, lines.getLast() + " || " + String.join(" ", fallback.subList(1, fallback.size())));
        }
        // As the run, a failed install only warns: the script runs under set -e, and containers work without it
        lines.set(lines.size() - 1, lines.getLast() + " || echo \"" + VIRTIOFSD_NOT_INSTALLED + "\" >&2");
        lines.add(String.join(" ", List.of(RESTART_INCUS).subList(1, RESTART_INCUS.length)));
        return change.scripted(lines);
    }

    private boolean lacksVirtiofsd() {
        return lacksVirtiofsd(init::hostHasCommand, path -> Files.exists(init.hostFile(path)));
    }

    /**
     * Installs virtiofsd where {@link #lacksVirtiofsd} says so, then restarts Incus. Not asked: like
     * the dependencies, it is part of what Incus needs, and a failure only warns, since containers
     * work without it.
     */
    void installVirtiofsd() {
        if (!lacksVirtiofsd()) return;
        Predicate<String> has = init::hostHasCommand;
        var cmd = installCommand(has, "virtiofsd");
        boolean installed = cmd != null && (install(literal("Installing virtiofsd"), cmd)
                || cmd.contains("apt") && install(format("Installing %s", line(VIRTIOFSD_APT_FALLBACK)),
                        installCommand(has, VIRTIOFSD_APT_FALLBACK)));
        // Read again: on apt the fallback package may hold no virtiofsd on this release
        if (!installed || lacksVirtiofsd()) {
            BuildOutput.warn(literal(VIRTIOFSD_NOT_INSTALLED),
                    fit("Install the virtiofsd package, then run 'sudo systemctl restart incus'."));
            return;
        }
        BuildOutput.liveStep("Restarting Incus", () -> init.runShown(RESTART_INCUS) == 0);
    }

    /** The run's refresh of apt's package lists, as the script's {@link #APT_REFRESH} does it. */
    static final String[] APT_UPDATE = {"sudo", "apt-get", "update"};

    static final String APT_REFRESH_FAILED = "apt-get update failed; installing from the package lists there are.";

    private boolean aptRefreshed;

    /**
     * Runs {@code cmd}, an {@link #installCommand}, under the live step {@code label}, its output in
     * the log. On apt the run's first install refreshes the package lists first, as the script
     * does: a failed refresh only warns, and the install reports its own error if the lists there
     * are will not do.
     */
    boolean install(TerminalText label, List<String> cmd) {
        if (!aptRefreshed && cmd.contains("apt")) {
            aptRefreshed = true;
            if (!BuildOutput.liveStep("Refreshing the package lists", () -> init.runShown(APT_UPDATE) == 0)) {
                BuildOutput.warn(APT_REFRESH_FAILED);
            }
        }
        return BuildOutput.liveStep(label, () -> init.runShown(cmd.toArray(String[]::new)) == 0);
    }

    void installDependencies() {
        Predicate<String> has = init::hostHasCommand;
        var missing = missingDependencies(has);
        var cmd = dependencyCommand(has, missing);
        if (missing.isEmpty() || cmd == null) return;
        // A live step's label does not wrap: the packages alone, so it fits the frame (#2588)
        install(format("Installing %s", line(String.join(", ", missing))), cmd);
    }

    /** What {@link #installDependencies} would install. */
    InitPlan.Assessment planDependencies() {
        var plan = planMissingDependencies();
        var note = init.noSudo() ? NO_SUDO_FIRST : SUDO_FIRST;
        return plan.note() != null ? plan : plan.noting(note);
    }

    /** {@link #SUDO_FIRST} under {@code --no-sudo}, which runs no sudo, not even {@code sudo -v}. */
    static final String NO_SUDO_FIRST = "Under --no-sudo isx runs no sudo, not even sudo -v: the root script does what needs root.";

    /**
     * What every Linux run needs before its first step, done or not: {@code isx init} checks sudo
     * with {@code sudo -v}, which asks for a password unless sudo has one cached.
     */
    static final String SUDO_FIRST = "isx init starts with sudo -v, so running it needs sudo even when every step is done.";

    private InitPlan.Assessment planMissingDependencies() {
        Predicate<String> has = init::hostHasCommand;
        var missing = missingDependencies(has);
        if (missing.isEmpty()) return InitPlan.Assessment.done();
        var cmd = dependencyCommand(has, missing);
        if (cmd == null) {
            // Init skips them, and the steps that need them fail: a person installs them
            return InitPlan.Assessment.of(List.of(InitPlan.Change.sudo(
                    "Install " + String.join(", ", missing) + " yourself", null)))
                    .noting(NO_PACKAGE_MANAGER + " " + (init.noSudo() ? NO_SUDO_FIRST : SUDO_FIRST));
        }
        return InitPlan.Assessment.of(List.of(installChange("Install " + String.join(", ", missing), cmd)));
    }

    /** The first run's hints, shown only when a step asks (#2528): its words, at the frame's width. */
    static final String[] INCUS_FIRST_RUN = {
            "Incus runs instances: full Linux systems, each one",
            "isolated from this computer. This step installs Incus,",
            "starts its service and adds you to the incus-admin group."};
    static final String[] SUBID_FIRST_RUN = {
            "The users inside instances map to users that have no",
            "rights on this computer. This step writes those mappings",
            "to /etc/subuid and /etc/subgid."};
    static final String[] STORAGE_FIRST_RUN = {
            "Instances need a network and a place on disk. With a",
            "btrfs pool, each new instance is a copy made instantly",
            "that shares the files it has not changed."};
    static final String[] FIREWALL_FIRST_RUN = {
            "Instances reach the internet through this computer.",
            "This step lets the firewall pass their traffic and DNS."};
    static final String[] MITM_FIRST_RUN = {
            "The isx proxy adds your credentials to the HTTPS requests",
            "of instances, so instances never hold them. This",
            "step sends that traffic to the proxy and makes its",
            "certificate."};

    /**
     * {@code --plan}'s purposes for a first run's steps, as their hints read when the first run
     * said "isx machine": a contract, so they stay as they were (#2542).
     */
    static final String INCUS_FIRST_RUN_PURPOSE = "Incus runs isx machines: full Linux systems, each one isolated from this computer. This step installs Incus, starts its service and adds you to the incus-admin group.";
    static final String SUBID_FIRST_RUN_PURPOSE = "The users inside isx machines map to users that have no rights on this computer. This step writes those mappings to /etc/subuid and /etc/subgid.";
    static final String STORAGE_FIRST_RUN_PURPOSE = "isx machines need a network and a place on disk. With a btrfs pool, each new isx machine is a copy made instantly that shares the files it has not changed.";
    static final String FIREWALL_FIRST_RUN_PURPOSE = "isx machines reach the internet through this computer. This step lets the firewall pass their traffic and DNS.";
    static final String MITM_FIRST_RUN_PURPOSE = "The isx proxy adds your credentials to the HTTPS requests of isx machines, so isx machines never hold them. This step sends that traffic to the proxy and makes its certificate.";

    static final String[] INCUS_HINT = {
            "Incus runs instances: full Linux systems, each isolated",
            "from this computer. This step installs Incus, starts its",
            "service and adds you to the incus-admin group."};
    /** {@code --plan}'s purpose for the step, as the hint once read it: a contract (#2542). */
    static final String INCUS_PURPOSE = "Incus provides full Linux system containers — lightweight VMs with near-native performance. This step installs the Incus package, enables its systemd service, and adds your user to the incus-admin group for unprivileged access.";

    private static final Pattern WHITESPACE = Pattern.compile("\\s+");

    /** What {@link #checkIncusInstalled} would change. */
    InitPlan.Assessment planIncusInstallation() {
        var user = System.getProperty("user.name");
        var changes = new ArrayList<InitPlan.Change>();
        var asks = false;
        String note = null;
        if (!init.hostHasCommand("incus")) {
            var cmd = installCommand(init::hostHasCommand, "incus");
            changes.add(installChange("Install the incus package", cmd));
            changes.add(InitPlan.Change.sudo("Enable the incus service", "sudo systemctl enable --now incus"));
            // It asks before installing, and stops where it cannot
            if (cmd == null) note = NO_PACKAGE_MANAGER + " Install Incus yourself, then run 'isx init'.";
            else asks = true;
        } else if (init.query("systemctl", "is-active", "--quiet", "incus").exitCode() != 0) {
            changes.add(InitPlan.Change.sudo("Enable and start the incus service", "sudo systemctl enable --now incus"));
        }
        if (lacksVirtiofsd()) {
            // Without a package manager no script can install it: the run only warns, so the plan only notes
            if (installCommand(init::hostHasCommand, "virtiofsd") != null) changes.add(virtiofsdChange(init::hostHasCommand));
            else note = note == null ? VIRTIOFSD_BY_HAND : note + " " + VIRTIOFSD_BY_HAND;
        }
        // The group database, as the step reads it: a membership added since login counts, as sg uses it
        if (!List.of(WHITESPACE.split(init.query("id", "-nG", user).output())).contains("incus-admin")) {
            changes.add(InitPlan.Change.sudo("Add " + user + " to the incus-admin group",
                    "sudo usermod -aG incus-admin " + user));
        }
        var plan = InitPlan.Assessment.of(changes).noting(note);
        return asks ? plan.asking() : plan;
    }

    void checkIncusInstalled() {
        if (!init.hostHasCommand("incus")) {
            var installCmd = detectInstallCommand();
            if (installCmd != null && init.firstRun) {
                // The first run said it installs what the host lacks, and asks nothing here
                BuildOutput.step(format("Incus is not installed, so isx installs it with %s.", line(installCmd[0])));
            } else if (installCmd != null) {
                stepFit("Incus is not installed. isx installs it with " + installCmd[0] + ", starts its service"
                        + " and adds you to the incus-admin group, all with sudo.");
                BuildOutput.step("To install it yourself instead, press Ctrl+C now and run:");
                if ("apt".equals(installCmd[0])) BuildOutput.stepNote(line(String.join(" ", APT_UPDATE)));
                BuildOutput.stepNote(format("sudo %s incus", line(String.join(" ", installCmd))));
            } else {
                stepFit("Incus is not installed, and isx did not find a package manager it can install it with"
                        + " (dnf, apt, zypper or pacman).");
                // The link first, so it does not read as the first command to run
                BuildOutput.step("Install it as this guide says:");
                BuildOutput.step(TerminalText.link("https://linuxcontainers.org/incus/docs/main/installing/"));
                BuildOutput.step("Once it is installed, run:");
            }
            if (!(installCmd != null && init.firstRun)) {
                BuildOutput.stepNote("sudo systemctl enable --now incus");
                BuildOutput.stepNote(format("sudo usermod -aG incus-admin %s", line(System.getProperty("user.name"))));
                BuildOutput.step("Then run 'isx init' again.");
            }

            if (installCmd == null) {
                BuildOutput.error("isx init stopped, since it needs Incus.");
                System.exit(1);
            }

            var prompts = init.prompts();
            // A first run asked its questions before sudo, which was its last (#2412): installing is what it said it does
            if (prompts != null && !init.firstRun) {
                if (!askYesNo(prompts, "Install Incus now?", true)) {
                    BuildOutput.step("Not installed, so isx init stopped.");
                    System.exit(0);
                }
            }

            install(literal("Installing Incus"), installCommand(init::hostHasCommand, "incus"));
            BuildOutput.liveStep("Starting Incus", () -> init.runShown("sudo", "systemctl", "enable", "--now", "incus") == 0);
            BuildOutput.liveStep("Adding you to the incus-admin group",
                    () -> init.runShown("sudo", "usermod", "-aG", "incus-admin", System.getProperty("user.name")) == 0);
            if (!init.firstRun) {
                BuildOutput.step("The group applies from your next login, or in a shell");
                BuildOutput.step("started with:");
                BuildOutput.stepNote("newgrp incus-admin");
            }
        } else {
            BuildOutput.step("Incus is installed.");
            var serviceActive = init.runShown("systemctl", "is-active", "--quiet", "incus");
            if (serviceActive != 0) {
                BuildOutput.step("The Incus service is not running.");
                if (!BuildOutput.liveStep("Starting Incus",
                        () -> init.runShown("sudo", "systemctl", "enable", "--now", "incus") == 0)) {
                    BuildOutput.error("Incus did not start, so isx init stopped.",
                            "'sudo systemctl status incus' says why.",
                            "Then start it with: sudo systemctl enable --now incus",
                            "and run 'isx init' again.");
                    System.exit(1);
                }
            }
        }

        installVirtiofsd();

        // Always ensure current user is in incus-admin group, as the group database has it: a
        // membership added since this login counts, and the continuation under sg takes it up
        try {
            var groups = init.captureOutput("id", "-nG", System.getProperty("user.name"));
            // captureOutput answers nothing when id could not run: that is not a missing membership
            if (groups.isEmpty()) {
                BuildOutput.warn(literal(NOT_IN_GROUP_CHECKED), fit("'id -nG' printed nothing. Without the group, isx cannot reach Incus."));
            } else if (!groups.contains("incus-admin")) {
                if (BuildOutput.liveStep("Adding you to the incus-admin group",
                        () -> init.runShown("sudo", "usermod", "-aG", "incus-admin", System.getProperty("user.name")) == 0)) {
                    BuildOutput.stepNote("Active after the next login.");
                }
            }
        } catch (Exception e) {
            BuildOutput.warn(literal(NOT_IN_GROUP_CHECKED), fit(BaseCommand.failure(e) + ". Without the group, isx cannot reach Incus."));
        }
    }

    private static final String NOT_IN_GROUP_CHECKED = "isx could not check your incus-admin membership.";

    static final String[] FIREWALL_HINT = {
            "Instances reach the internet through this computer. This",
            "step lets the firewall pass their traffic and DNS, with",
            "firewalld or UFW, and installs firewalld if neither runs."};
    /** {@code --plan}'s purpose for the step, as the hint once read it: a contract (#2542). */
    static final String FIREWALL_PURPOSE = "Configures the host firewall so containers can reach the internet and resolve DNS. Detects whether firewalld or UFW is active (and installs firewalld when neither is), adds the Incus bridge to a trusted zone, enables NAT masquerading, and sets up FORWARD rules.";

    // The firewalld commands the firewall step runs and the plan names, written once
    private static final String[] FWD_LIST_TRUSTED = {"firewall-cmd", "--zone=trusted", "--list-all"};
    private static final String[] FWD_LIST_DIRECT = {"firewall-cmd", "--direct", "--get-all-rules"};
    private static final String[] FWD_TRUST_BRIDGE = {"sudo", "firewall-cmd", "--zone=trusted", "--change-interface=incusbr0", "--permanent"};
    private static final String[] FWD_MASQUERADE = {"sudo", "firewall-cmd", "--zone=trusted", "--add-masquerade", "--permanent"};
    private static final String[] FWD_FORWARD_IN = {"sudo", "firewall-cmd", "--permanent", "--direct",
            "--add-rule", "ipv4", "filter", "FORWARD", "0", "-i", "incusbr0", "-j", "ACCEPT"};
    private static final String[] FWD_FORWARD_OUT = {"sudo", "firewall-cmd", "--permanent", "--direct",
            "--add-rule", "ipv4", "filter", "FORWARD", "0",
            "-o", "incusbr0", "-m", "conntrack", "--ctstate", "RELATED,ESTABLISHED", "-j", "ACCEPT"};
    private static final String[] FWD_RELOAD = {"sudo", "firewall-cmd", "--reload"};
    private static final String[] ENABLE_FIREWALLD = {"sudo", "systemctl", "enable", "--now", "firewalld"};
    private static final String[] UFW_ALLOW_BRIDGE = {"sudo", "ufw", "allow", "in", "on", "incusbr0"};
    private static final String[] UFW_RELOAD = {"sudo", "ufw", "reload"};

    private static String[] sudo(String[] command) {
        var withSudo = new String[command.length + 1];
        withSudo[0] = "sudo";
        System.arraycopy(command, 0, withSudo, 1, command.length);
        return withSudo;
    }

    private static InitPlan.Change sudoChange(String what, String[] command) {
        return InitPlan.Change.sudo(what, String.join(" ", command));
    }

    /**
     * What firewalld says to a read without sudo, or null when it would not answer this user: the
     * run asks it through sudo, which the plan never uses.
     */
    private String firewalldRead(String[] command) {
        // Where polkit is installed it is asked first, without interaction; without it no agent can ask.
        // Installed without pkcheck it cannot be asked, so the rules are not read.
        if (init.hostHasCommand("pkcheck")) {
            if (!FIREWALLD_READS.stream().allMatch(init::polkitAllows)) return null;
        } else if (Files.isDirectory(init.hostFile(POLKIT_ACTIONS))) {
            return null;
        }
        var result = init.query(command);
        return result.exitCode() == 0 ? result.output() : null;
    }

    /**
     * The polkit actions firewalld checks for the plan's two listings. Fedora's desktop policy
     * grants them to every user; its server policy wants an administrator, which a polkit agent
     * would ask for in a dialog, so the plan asks polkit first, without interaction.
     */
    /** Where polkit keeps its actions: there whenever polkit is installed. */
    private static final String POLKIT_ACTIONS = "/usr/share/polkit-1/actions";

    private static final List<String> FIREWALLD_READS = List.of(
            "org.fedoraproject.FirewallD1.config.info", "org.fedoraproject.FirewallD1.direct.info");

    /**
     * Rules only root can read here: not checked, with what the run may change there, which needs
     * sudo, and the reads a person runs to check them (Sanne on #2091: say what is skipped and why).
     */
    private static InitPlan.Assessment unreadable(String why, String what, List<String> checks, List<String> lines) {
        return InitPlan.Assessment.notChecked(why, InitPlan.Change.sudo(what, null).scripted(lines), checks);
    }

    /** As root, without sudo: a line of the script. */
    private static String asRoot(String[] command) {
        return String.join(" ", command).substring("sudo ".length());
    }

    /**
     * Every rule the firewall step adds, for a firewalld whose rules the plan could not read:
     * firewalld leaves a rule that is already there as it is, so adding all of them is safe.
     */
    private static final List<String> FIREWALLD_ALL_RULES = List.of(asRoot(FWD_TRUST_BRIDGE), asRoot(FWD_MASQUERADE),
            asRoot(FWD_FORWARD_IN), asRoot(FWD_FORWARD_OUT), asRoot(FWD_RELOAD));

    /** The redirect to {@code gateway} (a literal, or a shell variable the script set), as the step adds it. */
    private static List<String> redirectLines(String gateway) {
        return List.of(asRoot(fwdRedirect("--add-rule", gateway)), asRoot(fwdRedirect("--remove-rule", null)),
                asRoot(FWD_RELOAD));
    }

    private static final String FIREWALLD_UNREADABLE = "Not checked: firewalld's policy on this host lets only an"
            + " administrator read its rules, and the plan never runs sudo or raises a password dialog."
            + " isx init reads them with sudo and adds those missing.";
    private static final String UFW_UNREADABLE = "Not checked: only root can read /etc/ufw/before.rules, and the plan"
            + " never runs sudo. isx init reads it with sudo and adds the rules missing.";
    /** The reads the run makes with sudo, for a person to make the same check. */
    private static final List<String> FIREWALLD_CHECKS = List.of(
            String.join(" ", sudo(FWD_LIST_TRUSTED)), String.join(" ", sudo(FWD_LIST_DIRECT)));
    private static final List<String> FIREWALLD_REDIRECT_CHECKS = List.of(String.join(" ", sudo(FWD_LIST_DIRECT)));
    private static final List<String> UFW_CHECKS = List.of("sudo cat " + UfwCheck.BEFORE_RULES);

    /**
     * What {@link #configureFirewall} would change, as {@link FirewallDetector} chooses the
     * firewall. Rules are read without sudo where the firewall allows it, and are otherwise unknown.
     */
    InitPlan.Assessment planFirewall() {
        var parts = new ArrayList<InitPlan.Assessment>();
        switch (init.runningFirewall()) {
            case DetectionResult.UseFirewalld fwd when fwd.needsStart() -> {
                parts.add(InitPlan.Assessment.of(List.of(sudoChange("Start and enable firewalld", ENABLE_FIREWALLD))));
                // As the step does when init has run; else its last step restarts it, and plans that restart
                if (init.proxyServiceActive() && Environment.hasBeenInitialized()) {
                    parts.add(InitPlan.Assessment.of(List.of(InitPlan.Change.run(
                            "Restart the proxy service, to pick up the restored firewall rules", InitPlan.Who.NONE,
                            "systemctl --user restart " + Environment.PROXY_SERVICE_NAME))));
                }
                // Its rules cannot be read until it runs: all of them, of which init adds those missing
                parts.add(firewalldRuleChanges("", "")
                        .noting("firewalld is not running, so its rules cannot be read; init adds those missing once it is."));
            }
            case DetectionResult.UseFirewalld fwd -> {
                // One listing it will not show is enough to leave the rules unchecked: the other is not asked
                var trusted = firewalldRead(FWD_LIST_TRUSTED);
                parts.add(firewalldRuleChanges(trusted, trusted == null ? null : firewalldRead(FWD_LIST_DIRECT)));
            }
            case DetectionResult.UseUfw u -> parts.add(planUfw());
            case DetectionResult.NeitherInstalled n -> {
                var install = installCommand(init::hostHasCommand, "firewalld");
                if (install == null) {
                    // The step stops at once
                    parts.add(InitPlan.Assessment.of(List.of(InitPlan.Change.sudo("Install a firewall yourself", null)))
                            .noting(NO_PACKAGE_MANAGER));
                } else {
                    parts.add(InitPlan.Assessment.of(List.of(
                            installChange("Install firewalld", install),
                            sudoChange("Start firewalld", ENABLE_FIREWALLD))));
                    parts.add(firewalldRuleChanges("", ""));
                }
            }
        }
        parts.add(planNetworkManager(init.hostFile(NM_CONF_DIR)));
        return InitPlan.combine(parts);
    }

    /**
     * The trust, masquerade and FORWARD rules {@link #configureFirewalld} would add, given what
     * firewalld listed: null when it would not answer, and empty for one with none of them yet.
     */
    private InitPlan.Assessment firewalldRuleChanges(String trustedZone, String directRules) {
        if (trustedZone == null || directRules == null) return unreadable(FIREWALLD_UNREADABLE, "Add the firewall rules that are missing, if any", FIREWALLD_CHECKS,
                FIREWALLD_ALL_RULES);
        var changes = new ArrayList<InitPlan.Change>();
        if (!trustedZone.contains("incusbr0")) changes.add(sudoChange("Add incusbr0 to the trusted zone", FWD_TRUST_BRIDGE));
        if (!trustedZone.contains("masquerade: yes")) changes.add(sudoChange("Enable masquerading (NAT) in the trusted zone", FWD_MASQUERADE));
        if (!FirewalldCheck.isForwardRulePresent(directRules, "-i", "incusbr0")) {
            changes.add(sudoChange("Accept forwarded traffic from incusbr0", FWD_FORWARD_IN));
        }
        if (!FirewalldCheck.isForwardRulePresent(directRules, "-o", "incusbr0")) {
            changes.add(sudoChange("Accept replies forwarded to incusbr0", FWD_FORWARD_OUT));
        }
        if (!changes.isEmpty()) changes.add(sudoChange("Reload firewalld", FWD_RELOAD));
        return InitPlan.Assessment.of(changes);
    }

    /** What {@link #configureUfw} would change, when {@code before.rules} can be read without sudo. */
    private InitPlan.Assessment planUfw() {
        var beforeRules = readIfReadable(init.hostFile(UfwCheck.BEFORE_RULES.toString()));
        if (beforeRules == null) return unreadable(UFW_UNREADABLE, "Add the firewall rules that are missing, if any", UFW_CHECKS,
                UfwScript.firewallLines());
        String subnet;
        try {
            subnet = CidrUtils.deriveSubnet(ProxyConfig.resolveGatewayIp(init.incus));
        } catch (RuntimeException e) {
            return InitPlan.Assessment.unknown("The bridge's subnet is not known yet: " + BaseCommand.failure(e));
        }
        var adding = new ArrayList<String>();
        if (!UfwCheck.hasMasquerade(beforeRules, subnet)) adding.add("NAT masquerading");
        if (!UfwCheck.hasForwardRules(beforeRules)) adding.add("FORWARD rules for incusbr0");
        if (adding.isEmpty()) return InitPlan.Assessment.done();
        // One change: the script edits before.rules as it runs, by UfwScript's lines, and reloads UFW
        return InitPlan.Assessment.of(List.of(new InitPlan.Change("Allow traffic in on incusbr0, add "
                + String.join(" and ", adding) + " to before.rules, and reload UFW", InitPlan.Who.SUDO,
                null, UfwCheck.BEFORE_RULES.toString()).scripted(UfwScript.forReading("For the subnet " + subnet,
                UfwScript.firewallLines()))));
    }

    /**
     * What a step's root part says under {@code --no-sudo}, where the script made it (#2074):
     * {@code what} the script did, as the outcome line the step prints with sudo.
     */
    static TerminalText doneByScript(String what) {
        return format("Your script %s.", line(what));
    }

    void configureFirewall() {
        if (init.noSudo()) {
            BuildOutput.note(doneByScript("set up the firewall for instances"));
            return;
        }

        var detection = FirewallDetector.detect();
        switch (detection) {
            case DetectionResult.UseFirewalld fwd -> {
                if (fwd.needsStart()) {
                    BuildOutput.step("firewalld is installed but not running.");
                    if (!BuildOutput.liveStep("Starting and enabling firewalld",
                            () -> init.runShown(ENABLE_FIREWALLD) == 0)) {
                        BuildOutput.warn(networkAtRisk(), fit("firewalld did not start. 'sudo systemctl status firewalld' says why. Start it with:",
                                "sudo systemctl enable --now firewalld", "Then run 'isx init' again."));
                        return;
                    }
                    if (ProxyService.isActive()) {
                        if (Environment.hasBeenInitialized()) {
                            // Not a live step: the restart reports its own
                            BuildOutput.step("Restarting the proxy service so it picks up the restored firewall rules");
                            restartProxyService();
                        } else {
                            // Restarted before the marker, it would refuse to start (#1048);
                            // completeWithProxyService restarts it once the marker is written.
                            BuildOutput.step("The proxy service will be restarted once init completes, to pick up the restored firewall rules.");
                        }
                    }
                }
                configureFirewalld();
            }
            case DetectionResult.UseUfw u -> {
                useUfw = true;
                configureUfw(ProxyConfig.resolveGatewayIp(init.incus), UfwCheck.readBeforeRules());
            }
            case DetectionResult.NeitherInstalled n -> {
                var cmd = installCommand(init::hostHasCommand, "firewalld");
                if (cmd == null) {
                    BuildOutput.warn(networkAtRisk(), fit("isx did not find a firewall, or a package manager to install firewalld with.",
                            "Install firewalld or UFW, then run 'isx init' again."));
                    return;
                }
                BuildOutput.step("isx did not find a firewall, so it installs firewalld.");
                if (!install(literal("Installing firewalld"), cmd)) {
                    BuildOutput.warn(networkAtRisk(), fit("firewalld did not install.",
                            "Install firewalld or UFW, then run 'isx init' again."));
                    return;
                }
                if (!BuildOutput.liveStep("Starting firewalld", () -> init.runShown(ENABLE_FIREWALLD) == 0)) {
                    BuildOutput.warn(networkAtRisk(), fit("firewalld did not start.",
                            "'sudo systemctl status firewalld' says why.", "Then run 'isx init' again."));
                    return;
                }
                configureFirewalld();
            }
        }
        configureNetworkManager();
    }

    void configureFirewalld() {
        var trustedZoneOutput = captureOutput(sudo(FWD_LIST_TRUSTED));
        boolean hasInterface = trustedZoneOutput.contains("incusbr0");
        boolean hasMasquerade = trustedZoneOutput.contains("masquerade: yes");

        var directRulesOutput = captureOutput(sudo(FWD_LIST_DIRECT));
        boolean hasForwardIn = FirewalldCheck.isForwardRulePresent(directRulesOutput, "-i", "incusbr0");
        boolean hasForwardOut = FirewalldCheck.isForwardRulePresent(directRulesOutput, "-o", "incusbr0");

        if (hasInterface && hasMasquerade && hasForwardIn && hasForwardOut) {
            firewallReady("firewalld");
            return;
        }

        if (!hasInterface) {
            if (!BuildOutput.liveStep(format("Letting %s through the firewall", line(init.machines())),
                    () -> runHostQuiet(FWD_TRUST_BRIDGE) == 0)) {
                BuildOutput.warn(networkAtRisk(),
                        fit("firewalld did not add incusbr0 to its trusted zone, so DNS may fail too. Add it by hand with:",
                        "sudo firewall-cmd --zone=trusted --change-interface=incusbr0 --permanent",
                        "sudo firewall-cmd --zone=trusted --add-masquerade --permanent",
                        "sudo firewall-cmd --reload"));
                return;
            }
        }
        boolean ok = true;
        if (!hasMasquerade) {
            ok &= BuildOutput.liveStep(format("Enabling NAT, so %s reach the internet", line(init.machines())),
                    () -> ran(FWD_MASQUERADE));
        }
        if (!hasForwardIn || !hasForwardOut) {
            ok &= BuildOutput.liveStep(format("Keeping Docker's rules from blocking %s", line(init.machines())), () -> {
                // Both rules, even when the first fails: the step reports what it did
                boolean added = true;
                if (!hasForwardIn) {
                    added &= ran(FWD_FORWARD_IN);
                }
                if (!hasForwardOut) {
                    added &= ran(FWD_FORWARD_OUT);
                }
                return added;
            });
        }

        var reloadResult = runHostQuiet(FWD_RELOAD);
        if (reloadResult != 0) {
            BuildOutput.warn(RULES_NOT_LOADED, "Load them with: sudo firewall-cmd --reload");
            if (!ok) warnFirewallIncomplete();
            return;
        }
        if (!ok) {
            warnFirewallIncomplete();
            return;
        }
        firewallReady("firewalld");
    }

    void configureUfw(String gatewayIp, String beforeRules) {
        var subnet = CidrUtils.deriveSubnet(gatewayIp);

        if (beforeRules.isEmpty()) {
            BuildOutput.warn(networkAtRisk(), fit("isx could not read /etc/ufw/before.rules, so it left UFW as it is"
                    + " rather than overwrite its rules."));
            return;
        }
        boolean hasForward = UfwCheck.hasForwardRules(beforeRules);
        boolean hasMasquerade = UfwCheck.hasMasquerade(beforeRules, subnet);

        if (hasForward && hasMasquerade) {
            firewallReady("UFW");
            return;
        }

        boolean ok = BuildOutput.liveStep("Allowing traffic on incusbr0", () -> ran(UFW_ALLOW_BRIDGE));

        var content = beforeRules;
        var adding = new ArrayList<String>();
        if (!hasMasquerade) {
            adding.add("NAT masquerading");
            var natBlock = UfwCheck.generateNatBlockWithoutRedirect(subnet);
            content = UfwCheck.insertNatBlock(content, natBlock);
        }
        if (!hasForward) {
            adding.add("FORWARD rules for Incus bridge");
            var filterInsert = UfwCheck.generateFilterInsert();
            content = UfwCheck.insertFilterRules(content, filterInsert);
        }

        if (!content.equals(beforeRules)) {
            var written = content;
            ok &= BuildOutput.liveStep(format("Adding %s to UFW before.rules", line(String.join(" and ", adding))), () -> writeBeforeRules(written));
            var reloadResult = runHostQuiet(UFW_RELOAD);
            if (reloadResult != 0) {
                BuildOutput.warn(RULES_NOT_LOADED, "Load them with: sudo ufw reload");
                if (!ok) warnFirewallIncomplete();
                return;
            }
        }
        if (!ok) {
            warnFirewallIncomplete();
            return;
        }
        firewallReady("UFW");
    }

    /** A line of the setup block, its indent one level under the step's: at most this wide (.claude/rules/interface-text.md). */
    private static final int BLOCK_WIDTH = Lines.WIDTH - 2;

    /** {@code text} as steps of the setup block, wrapped to its frame. */
    private static void stepFit(String text) {
        for (var each : Lines.wrap(text, BLOCK_WIDTH)) BuildOutput.step(line(each));
    }

    /**
     * A warning's details in the setup block: {@code prose} wrapped to the frame, then each of
     * {@code whole} on a line of its own, since a command broken across two lines cannot be copied.
     */
    private static TerminalText[] fit(String prose, String... whole) {
        var lines = new ArrayList<>(Lines.wrap(prose, BLOCK_WIDTH - 2));
        lines.addAll(List.of(whole));
        return TerminalText.each(lines.toArray(String[]::new));
    }

    /** What a firewall that is not set up means for the person. */
    private TerminalText networkAtRisk() {
        return format("Your %s may not reach the network.", line(init.machines()));
    }

    /** The firewall step's one outcome line, the same whether it changed the rules or found them in place. */
    private void firewallReady(String firewall) {
        stepFit("The firewall lets " + init.machines() + " reach the internet (" + firewall + ").");
    }

    /** A firewall whose new rules are written but not loaded. */
    private static final String RULES_NOT_LOADED = "The new firewall rules are not loaded yet.";

    private void warnFirewallIncomplete() {
        warnIncomplete(literal("The firewall is only partly set up."), "Your " + init.machines() + " may not reach the network or DNS.");
    }

    private static void warnIncomplete(TerminalText what, String consequence) {
        BuildOutput.warn(what, fit(consequence, "Fix the problem above, then run 'isx init' again."));
    }

    /** Whether the new rules reached {@code before.rules}. */
    private boolean writeBeforeRules(String content) {
        try (var staged = RootFile.stage(content)) {
            if (runHostQuiet(staged.replaceKeepingMode(UfwCheck.BEFORE_RULES.toString())) == 0) return true;
            BuildOutput.warn("isx could not write /etc/ufw/before.rules.");
            return false;
        } catch (java.io.IOException e) {
            BuildOutput.warn(literal("isx could not write /etc/ufw/before.rules."), fit(BaseCommand.failure(e) + "."));
            return false;
        }
    }

    private void configureNetworkManager() {
        configureNetworkManager(init.hostFile(NM_CONF_DIR), Path.of(NM_CONF_DIR));
    }

    /**
     * A change applying a file the step just wrote, which the step only warns about when it fails:
     * it applies after a reboot. The script carries on past it, as the step does.
     */
    private static InitPlan.Change tolerated(InitPlan.Change change) {
        return change.scripted(change.script().stream()
                .map(line -> line + " || echo 'Could not apply this now; it applies after a reboot.' >&2").toList());
    }

    static final String NM_CONF_DIR = "/etc/NetworkManager/conf.d";
    private static final String NM_CONF_FILE = "99-unmanaged-veth.conf";
    private static final String NM_CONF = "[keyfile]\nunmanaged-devices=interface-name:veth*\n";

    /** What {@link #configureNetworkManager(Path)} would write in {@code confDir}. */
    InitPlan.Assessment planNetworkManager(Path confDir) {
        if (!Files.isDirectory(confDir) || Files.exists(confDir.resolve(NM_CONF_FILE))) return InitPlan.Assessment.done();
        var file = Path.of(NM_CONF_DIR, NM_CONF_FILE).toString();
        return InitPlan.Assessment.of(List.of(
                InitPlan.Change.rootFile("Tell NetworkManager to leave veth devices alone", file, "0644", NM_CONF),
                tolerated(InitPlan.Change.sudo("Reload NetworkManager", "sudo nmcli general reload"))));
    }

    void configureNetworkManager(Path confDir) {
        configureNetworkManager(confDir, confDir);
    }

    /** Reads what is in place in {@code readDir}, the host's directory or a test's copy of it, and installs into {@code confDir}. */
    private void configureNetworkManager(Path readDir, Path confDir) {
        if (!Files.isDirectory(readDir)) return;
        var confFile = confDir.resolve(NM_CONF_FILE);
        if (Files.exists(readDir.resolve(NM_CONF_FILE))) return;
        try {
            if (installHostFile(NM_CONF, confFile.toString()) != 0) {
                BuildOutput.warn(format("NetworkManager may take over %s' devices.", line(init.machines())),
                        fit("isx could not write the settings that keep it off them to " + confFile + "."));
                return;
            }
            if (runHostQuiet("sudo", "nmcli", "general", "reload") != 0) {
                BuildOutput.warn(literal("New NetworkManager settings apply at the next reboot."),
                        fit("They keep NetworkManager off the network devices of " + init.machines() + ". isx wrote them to "
                                + confFile + ", but could not reload NetworkManager now."));
            } else {
                BuildOutput.step(format("NetworkManager leaves %s' network devices alone.", line(init.machines())));
            }
        } catch (IOException e) {
            BuildOutput.warn(format("NetworkManager may take over %s' devices.", line(init.machines())),
                    fit("isx could not write the settings that keep it off them: " + BaseCommand.failure(e) + "."));
        }
    }

    /**
     * Put a config file of isx's own in place as root, world-readable like the rest of {@code /etc}
     * whatever mode an earlier release gave it, so the next run can read it back to see whether it
     * changed (#821). It is renamed into place whole by root (design/host-files.md).
     */
    private int installHostFile(String content, String destination) throws IOException {
        try (var staged = RootFile.stage(content)) {
            return runHostQuiet(staged.replace(destination, "0644"));
        }
    }

    /**
     * The file's content, or {@code null} when it is missing or unreadable -- either way it needs
     * (re)writing. Files earlier releases wrote {@code 0600 root} fall in the second case, so
     * re-running {@code isx init} repairs them.
     */
    static String readIfReadable(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException e) {
            return null;
        }
    }

    private static final String SYSCTL_CONF = "/etc/sysctl.d/99-incus-spawn.conf";

    private void configureHostSysctls() {
        configureHostSysctls(init.hostFile(SYSCTL_CONF), SYSCTL_CONF);
    }

    /** What {@link #configureHostSysctls(Path)} would write and apply. */
    InitPlan.Assessment planHostSysctls(Path sysctlPath) {
        if (SYSCTL_CONTENT.equals(readIfReadable(sysctlPath))) return InitPlan.Assessment.done();
        return InitPlan.Assessment.of(List.of(
                InitPlan.Change.rootFile("Raise the inotify limits and allow perf in containers", SYSCTL_CONF, "0644", SYSCTL_CONTENT),
                tolerated(InitPlan.Change.sudo("Apply the sysctls", "sudo sysctl -p " + SYSCTL_CONF))));
    }

    void configureHostSysctls(Path sysctlPath) {
        configureHostSysctls(sysctlPath, sysctlPath.toString());
    }

    /** Reads what is in place at {@code sysctlPath}, the host's file or a test's copy of it, and installs {@code sysctlConf}. */
    private void configureHostSysctls(Path sysctlPath, String sysctlConf) {
        var content = SYSCTL_CONTENT;
        try {
            if (content.equals(readIfReadable(sysctlPath))) {
                return;
            }
            if (installHostFile(content, sysctlConf) != 0) {
                BuildOutput.warn(literal(LIMITS_UNCHANGED), fit("isx could not write " + sysctlConf + "."));
            } else if (runHostQuiet("sudo", "sysctl", "-p", sysctlConf) != 0) {
                BuildOutput.warn(literal("File-watch and perf limits change at the next reboot."),
                        fit("isx wrote them to " + sysctlConf + ", but could not apply them now."));
            } else {
                BuildOutput.step(format("%s may watch more files, and use perf.", line(InitCommand.capitalized(init.machines()))));
            }
        } catch (IOException e) {
            BuildOutput.warn(literal(LIMITS_UNCHANGED), fit("isx could not write " + sysctlConf + ": " + BaseCommand.failure(e) + "."));
        }
    }

    private static final String LIMITS_UNCHANGED = "The file-watch and perf limits stay as they were.";

    static final String SYSCTL_CONTENT = """
                # All containers share one host UID range, so they draw on the same
                # per-UID inotify budget.  The kernel default (128 instances) runs out
                # around the tenth concurrent container and the next one's systemd dies
                # before it can log anything.
                fs.inotify.max_user_instances=8192
                fs.inotify.max_user_watches=524288

                # Allow kernel-inclusive profiling from unprivileged containers. The
                # default (2) restricts perf_event_open() to userspace-only, which blocks
                # perf record/stat with kernel samples and narrows what async-profiler can
                # see. -1 removes all restrictions -- the container is the security
                # boundary, not this sysctl.
                kernel.perf_event_paranoid=-1
                """;

    /**
     * AppArmor's switch that refuses user namespaces to unconfined programs, on by default on
     * Ubuntu 24.04 and later; a kernel without AppArmor has no such file. Containers inside an
     * instance need it off: {@code security.nesting} stacks AppArmor profiles, so the nested
     * runtime runs unconfined, whatever the instance's own profile allows (#3010).
     */
    static final String USERNS_RESTRICTION = "/proc/sys/kernel/apparmor_restrict_unprivileged_userns";

    /** isx's file for that switch, apart from {@link #SYSCTL_CONF}: it is written only after a person's yes. */
    static final String USERNS_CONF = "/etc/sysctl.d/99-incus-spawn-userns.conf";

    static final String USERNS_CONTENT = """
                # Written by isx init after you agreed to it: podman, Docker and
                # Testcontainers inside an instance need user namespaces, and AppArmor
                # refuses them to the unconfined programs Incus's nesting runs them as.
                # It applies to every program on this host, not only to instances.
                # Delete this file and reboot to restore the restriction.
                kernel.apparmor_restrict_unprivileged_userns=0
                """;

    /** This process's user ID map: a container's maps a range, the host's the whole of it. */
    static final String UID_MAP = "/proc/self/uid_map";

    /** The file systemd's container managers, Incus's included, write in a container. */
    static final String CONTAINER_MARKER = "/run/systemd/container";

    /**
     * Every file that says this is a container: systemd's, and those Podman and Docker write,
     * whose rootful containers map the whole range and run no systemd.
     */
    static final List<String> CONTAINER_MARKERS = List.of(CONTAINER_MARKER, "/run/.containerenv", "/.dockerenv");

    /** The host's own user ID map, the whole range onto itself. */
    private static final Pattern WHOLE_UID_MAP = Pattern.compile("\\A\\s*0\\s+0\\s+4294967295\\s*\\z");

    /**
     * Whether this isx runs in a container, as it does inside an isx instance. The user namespace
     * switch is then the kernel's, the outermost host's: no sudo here can write it, so isx
     * neither asks about it nor promises it (#3010).
     */
    static boolean inContainer(Path uidMap, Path... markers) {
        for (var marker : markers) if (Files.exists(marker)) return true;
        var map = readIfReadable(uidMap);
        return map != null && !WHOLE_UID_MAP.matcher(map).find();
    }

    /** What the Podman step finds about AppArmor's user namespace restriction. */
    enum UserNamespaces {
        /** Off, or lifted by a yes given before: nothing to ask. */
        FREE,
        /** On, and nobody agreed to lifting it: the step asks, and {@code isx doctor} notes it. */
        ASKS,
        /** On, and this isx runs in a container: only the outermost host can lift it. */
        OUTER_HOST
    }

    /** {@link UserNamespaces} on a host whose files are at these paths. */
    static UserNamespaces userNamespaces(Path restriction, Path conf, Path uidMap, Path... markers) {
        var value = readIfReadable(restriction);
        if (value == null || "0".equals(value.strip())) return UserNamespaces.FREE;
        if (inContainer(uidMap, markers)) return UserNamespaces.OUTER_HOST;
        return USERNS_CONTENT.equals(readIfReadable(conf)) ? UserNamespaces.FREE : UserNamespaces.ASKS;
    }

    /** {@link UserNamespaces} on this host, read through {@link InitCommand#hostFile}. */
    UserNamespaces userNamespaces() {
        return userNamespaces(init.hostFile(USERNS_RESTRICTION), init.hostFile(USERNS_CONF),
                init.hostFile(UID_MAP), CONTAINER_MARKERS.stream().map(init::hostFile).toArray(Path[]::new));
    }

    /** Whether the restriction is on in a container, where nothing isx runs can lift it. */
    private boolean restrictedByOuterHost() {
        return userNamespaces() == UserNamespaces.OUTER_HOST;
    }

    /** Whether AppArmor refuses user namespaces to unconfined programs now; false on a kernel without AppArmor. */
    boolean userNamespacesRestricted() {
        var value = readIfReadable(init.hostFile(USERNS_RESTRICTION));
        return value != null && !"0".equals(value.strip());
    }

    /** Whether a person agreed to lifting the restriction in an earlier run: isx's file is in place. */
    private boolean userNamespacesAllowedByIsx() {
        return USERNS_CONTENT.equals(readIfReadable(init.hostFile(USERNS_CONF)));
    }

    /** What {@link #applyAgreedUserNamespaces} would do: apply a yes given before, if it is not in effect. */
    InitPlan.Assessment planAgreedUserNamespaces() {
        if (!userNamespacesRestricted() || !userNamespacesAllowedByIsx() || restrictedByOuterHost()) return InitPlan.Assessment.done();
        return InitPlan.Assessment.of(List.of(tolerated(InitPlan.Change.sudo(
                "Lift AppArmor's user namespace restriction, as you agreed before", "sudo sysctl -p " + USERNS_CONF))));
    }

    /**
     * Part of the proxy step, which asks nothing (design/init.md): applies a yes given before to
     * lifting AppArmor's user namespace restriction, or to a first run's question, which comes
     * with that run's other questions. It asks nothing itself.
     */
    void applyAgreedUserNamespaces() {
        if (!userNamespacesRestricted() || restrictedByOuterHost()) return;
        if (userNamespacesAllowedByIsx()) applyUserNamespaces();
        // The yes a first run's question gave, before its one sudo prompt
        else if (init.liftUserNamespaces) liftUserNamespaces();
    }

    /**
     * Whether the Podman step concerns this host: its AppArmor restricts user namespaces, or isx
     * lifted that here after a yes. Elsewhere, and in a container, which cannot lift it, the walk,
     * the menu and {@code --plan} leave the step out. A yes keeps it, so the summary after the run
     * has its record, and a yes that could not be applied can be tried again.
     */
    boolean podmanStepApplies() {
        return (userNamespacesRestricted() || userNamespacesAllowedByIsx()) && !restrictedByOuterHost();
    }

    /** Whether a first run asks about the restriction: on a host that has it on, with nobody's yes yet. */
    boolean asksAboutUserNamespaces() {
        return userNamespaces() == UserNamespaces.ASKS;
    }

    /** On a first run under --no-sudo, which does not ask: where Podman fails in instances, which step asks. */
    private void pointAtNestedContainers() {
        if (!init.firstRun || !asksAboutUserNamespaces()) return;
        BuildOutput.note(format("Podman and Docker inside %s need '" + NESTED_CONTAINERS_COMMAND + "' first.", line(init.machines())));
    }

    /** Who lifts the restriction for an isx in a container: the kernel's switch is the outermost host's. */
    static final String OUTER_HOST_LIFTS = "only the outermost host can lift that restriction, with '"
            + "isx init podman' there";

    /** The command that runs the Podman step alone. */
    static final String NESTED_CONTAINERS_COMMAND = "isx init podman";

    /** The Podman step's plan: whether it would ask, which only a host with the restriction on does. */
    InitPlan.Assessment planUserNamespaces() {
        if (restrictedByOuterHost()) return InitPlan.Assessment.done(OUTER_HOST_LIFTS);
        if (!userNamespacesRestricted() || userNamespacesAllowedByIsx()) return InitPlan.Assessment.done();
        // The person's choice, never the --no-sudo script's: it is not a sudo change
        return new InitPlan.Assessment(InitPlan.State.OPTIONAL, !init.noSudo(), List.of(new InitPlan.Change(
                "Lift AppArmor's user namespace restriction for every program on the host", InitPlan.Who.APPROVAL,
                NESTED_CONTAINERS_COMMAND, USERNS_CONF)), null);
    }

    /**
     * The Podman step (#3010): offers to lift AppArmor's user namespace restriction,
     * only on a host that has it on. It applies to every program on the host, so it is lifted only
     * after a person's yes, which the question asks with that said; Enter, n and no terminal leave
     * it on. A yes is kept in {@link #USERNS_CONF}, which the proxy step applies again on later runs.
     *
     * @param prompts the terminal, or null without one
     */
    void offerUserNamespaces(Prompts prompts) {
        if (!userNamespacesRestricted()) {
            stepFit("The host does not restrict user namespaces, so Podman and Docker can run inside " + init.machines() + ".");
            return;
        }
        if (restrictedByOuterHost()) {
            stepFit("AppArmor restricts user namespaces, which Podman and Docker inside " + init.machines() + " need."
                    + " This isx runs in a container, and " + OUTER_HOST_LIFTS + ".");
            return;
        }
        if (userNamespacesAllowedByIsx()) {
            // Under --no-sudo the root script applies it, from the proxy step's plan
            if (!init.noSudo()) applyUserNamespaces();
            return;
        }
        if (prompts == null || init.noSudo()) {
            // The machine-format summary's "skipped": its question was not asked for want of a terminal
            if (prompts == null) init.skipped.add("podman");
            noteUserNamespacesByHand(init.noSudo() ? "'" + NESTED_CONTAINERS_COMMAND + "'"
                    : "'" + NESTED_CONTAINERS_COMMAND + "' at a terminal");
            return;
        }
        if (askToLiftUserNamespaces(prompts)) liftUserNamespaces();
        else init.declined.add("podman");
    }

    /**
     * The question of the Podman step, and of a first run on a host that restricts user
     * namespaces, where it comes with the other questions and the setup acts on the answer.
     * It says the change is the whole host's; Enter and end of input are no.
     */
    boolean askToLiftUserNamespaces(Prompts prompts) {
        // The first run's words for the host (.claude/rules/interface-text.md)
        var here = init.firstRun ? Platform.thisComputer() : "the host";
        BuildOutput.gap();
        prompts.say("Should Podman and Docker run inside " + init.machines() + "?");
        for (var line : Lines.wrap("They need user namespaces, which AppArmor on " + here + " restricts.")) prompts.say(line);
        prompts.say("");
        answer(prompts, "y", "yes: isx lifts that restriction for every program on " + here
                + ", not only in " + init.machines() + ". The restriction makes kernel bugs harder"
                + " for a program without privileges to reach.");
        answer(prompts, "N", "no: Podman and Docker inside " + init.machines() + " fail with 'clone: Permission denied'."
                + " '" + NESTED_CONTAINERS_COMMAND + "' asks again.");
        return BaseCommand.yesWhereEnterIsNo(prompts);
    }

    /** Lifts the restriction a person agreed to lift: isx's file, then applied now. */
    void liftUserNamespaces() {
        try {
            if (installHostFile(USERNS_CONTENT, USERNS_CONF) != 0) {
                BuildOutput.warn(literal(USERNS_KEPT), fit("isx could not write " + USERNS_CONF + "."));
                return;
            }
        } catch (IOException e) {
            BuildOutput.warn(literal(USERNS_KEPT), fit("isx could not write " + USERNS_CONF + ": " + BaseCommand.failure(e) + "."));
            return;
        }
        applyUserNamespaces();
    }

    private void applyUserNamespaces() {
        if (runHostQuiet("sudo", "sysctl", "-p", USERNS_CONF) != 0) {
            BuildOutput.warn(literal("AppArmor's user namespace restriction is lifted at the next reboot."),
                    fit("isx wrote " + USERNS_CONF + ", but could not apply it now."));
            return;
        }
        stepFit("Podman and Docker may run inside " + init.machines() + ".");
    }

    private static final String USERNS_KEPT = "AppArmor's user namespace restriction stays on.";

    /** One answer of the offer: its key, then what it does, wrapped under its own text. */
    private static void answer(Prompts prompts, String key, String does) {
        var lines = Lines.wrap(does, Lines.WIDTH - 5);
        prompts.say("  " + key + "  " + lines.getFirst());
        for (var line : lines.subList(1, lines.size())) prompts.say("     " + line);
    }

    /** Where nobody can be asked: what containers inside instances need, and how to give it by hand. */
    private void noteUserNamespacesByHand(String toBeAsked) {
        BuildOutput.note("AppArmor's user namespace restriction is on.");
        stepFit("Podman and Docker inside " + init.machines() + " fail while it is. Lifting it applies to every program on"
                + " the host. Run " + toBeAsked + " to be asked, or lift it yourself until the next reboot:");
        BuildOutput.stepNote("sudo sysctl -w kernel.apparmor_restrict_unprivileged_userns=0");
    }

    private static final String KSM_RUN = "/sys/kernel/mm/ksm/run";
    private static final String KSM_TMPFILES = "/etc/tmpfiles.d/incus-spawn-ksm.conf";

    private static final String KSM_CONTENT = """
            # Written by isx init: share identical memory pages between VMs.
            w %s - - - - 1
            """.formatted(KSM_RUN);

    /** What {@link #configureKsm} would write and apply. */
    InitPlan.Assessment planKsm() {
        var run = init.hostFile(KSM_RUN);
        if (!Files.exists(run) || "active".equals(init.query("systemctl", "is-active", "ksmtuned").output())) {
            return InitPlan.Assessment.done();
        }
        var live = readIfReadable(run);
        if (KSM_CONTENT.equals(readIfReadable(init.hostFile(KSM_TMPFILES))) && live != null && "1".equals(live.strip())) {
            return InitPlan.Assessment.done();
        }
        return InitPlan.Assessment.of(List.of(
                InitPlan.Change.rootFile("Turn on kernel same-page merging (KSM) for VMs", KSM_TMPFILES, "0644", KSM_CONTENT),
                tolerated(InitPlan.Change.sudo("Apply it", "sudo systemd-tmpfiles --create " + KSM_TMPFILES))));
    }

    /**
     * Turn on kernel same-page merging. QEMU marks guest RAM mergeable, and branches of one
     * template hold many identical pages (kernel, JDK, libraries), so VMs share them instead of
     * each holding a copy. Containers are unaffected: their processes do not opt in. Persisted as
     * a tmpfiles.d {@code w} line, which only writes when the file exists.
     */
    private void configureKsm() {
        var run = init.hostFile(KSM_RUN);
        if (!Files.exists(run)) {
            return; // kernel built without CONFIG_KSM
        }
        if ("active".equals(captureOutput("systemctl", "is-active", "ksmtuned"))) {
            BuildOutput.step("KSM is managed by ksmtuned; leaving it alone.");
            return;
        }
        var content = KSM_CONTENT;
        var confPath = init.hostFile(KSM_TMPFILES);
        try {
            // Also check the live value: a written config whose apply failed must be retried
            if (content.equals(readIfReadable(confPath))
                    && "1".equals(Files.readString(run).strip())) {
                return;
            }
            if (installHostFile(content, KSM_TMPFILES) != 0) {
                BuildOutput.warn(literal("Kernel same-page merging stays off."),
                        fit("It saves memory for VMs (KSM). isx could not write " + KSM_TMPFILES + "."));
            } else if (runHostQuiet("sudo", "systemd-tmpfiles", "--create", KSM_TMPFILES) != 0) {
                BuildOutput.warn(literal("Kernel same-page merging starts at the next reboot."),
                        fit("It saves memory for VMs (KSM). isx could not turn it on now."));
            } else {
                BuildOutput.step("Kernel same-page merging (KSM) is on, to save VM memory.");
            }
        } catch (IOException e) {
            BuildOutput.warn(literal("Kernel same-page merging stays off."),
                    fit("It saves memory for VMs (KSM). isx could not turn it on: " + BaseCommand.failure(e) + "."));
        }
    }

    /** Set when the redirect is known not to be in effect though the script ran it: the step then says so, never that it is done. */
    private boolean redirectNotInEffect;

    /**
     * The move of the redirect off the gateway a {@code --no-sudo} run moved the bridge from, this
     * run or an earlier one ({@link Environment#initBridgeMovedFile}), until the script's record
     * shows the move made. Kept on disk so a script written over the move, or not run, does not
     * lose it; {@code privilegedStepsLeft} hands it over with the rest. On UFW the lines rewrite
     * isx's NAT block, under a comment naming the old gateway: without it they are the redirect's
     * own lines, which the first script's record already holds.
     */
    List<InitPlan.Privileged> movedRedirect() {
        var from = movedFromGateway;
        if (from == null) {
            try {
                var file = Environment.initBridgeMovedFile();
                if (Files.exists(file)) from = Files.readString(file).strip();
            } catch (IOException e) {
                from = null;
            }
        }
        if (from == null || from.isEmpty()) return List.of();
        var step = new InitPlan.Entry("mitm-proxy", "MITM Authentication Proxy", MITM_PURPOSE,
                InitPlan.Assessment.done());
        var move = InitPlan.Change.sudo("Move the redirect to the proxy from the old gateway " + from
                + " to the bridge's new one, which a run moved off a host route", null);
        var lines = new ArrayList<String>();
        if (init.runningFirewall() instanceof DetectionResult.UseUfw) {
            // isx's NAT block is replaced whole, so the old gateway's redirect goes with it
            lines.addAll(UfwScript.forReading("Off the old gateway " + from, UfwScript.redirectLines()));
        } else {
            lines.add(asRoot(fwdRedirect("--remove-rule", from)));
            lines.addAll(bridgeRedirectLines());
        }
        var scripted = move.scripted(lines);
        // Read only, as the plan is: the file goes once a run sees the move made (forgetMadeBridgeMove)
        if (InitPlan.made(scripted, init.appliedByScript())) return List.of();
        return List.of(new InitPlan.Privileged(step, scripted));
    }

    /** Under {@code --no-sudo}: forgets a kept move the script's record shows made. */
    void forgetMadeBridgeMove() {
        if (movedFromGateway == null && movedRedirect().isEmpty() && Files.exists(Environment.initBridgeMovedFile())) {
            forgetBridgeMove();
        }
    }

    /** The redirect followed the bridge: the move is no longer the person's. */
    private void forgetBridgeMove() {
        movedFromGateway = null;
        try {
            HostFile.delete(Environment.initBridgeMovedFile()).insideOwnDirectory().ifPresent();
        } catch (IOException e) {
            // Left behind, it names a move whose record holds it, which movedRedirect drops again
        }
    }

    /**
     * Under {@code --no-sudo}, the redirect changes left for the person once the steps ran: moving
     * it when this run moved the bridge, or adding it when firewalld shows it missing for
     * {@code gatewayIp}. None when it is in place, or when it cannot be read and the bridge did not
     * move: the script made it, by its record.
     */
    List<InitPlan.Privileged> redirectLeftUnderNoSudo(String gatewayIp) {
        var step = new InitPlan.Entry("mitm-proxy", "MITM Authentication Proxy", MITM_PURPOSE,
                InitPlan.Assessment.done());
        var firewall = init.runningFirewall();
        forgetMadeBridgeMove();
        var move = movedRedirect();
        if (!move.isEmpty()) return move;
        if (firewall instanceof DetectionResult.UseFirewalld fwd && !fwd.needsStart()) {
            var rules = firewalldRead(FWD_LIST_DIRECT);
            if (rules != null) {
                var plan = planRedirectFirewalld(gatewayIp, rules);
                var applied = init.appliedByScript();
                // Run once already and still not in effect: the same lines would not change it. A
                // change the record lacks takes the rest with it, as its reload makes it take effect
                if (!plan.changes().isEmpty() && plan.changes().stream().allMatch(c -> InitPlan.made(c, applied))) {
                    BuildOutput.warn("The script ran, but the redirect to the proxy is still not in effect.",
                            "isx init carries on; check it with: sudo firewall-cmd --direct --get-all-rules");
                    redirectNotInEffect = true;
                    return List.of();
                }
                return plan.changes().stream().map(c -> new InitPlan.Privileged(step, c)).toList();
            }
        }
        return List.of();
    }

    void configureMitmProxy() {

        var gatewayIp = ProxyConfig.resolveGatewayIp(init.incus);
        var config = SpawnConfig.loadToChange("run 'isx init' again");
        if (!gatewayIp.equals(config.getIncusBridgeGateway())) {
            config.setIncusBridgeGateway(gatewayIp);
            config.save();
        }

        // Under --no-sudo the script made the redirect, the sysctls and KSM (#2074)
        var redirected = true;
        if (init.noSudo()) {
            // Unless the redirect is not where the gateway now is: then it is the person's again
            var redirect = redirectLeftUnderNoSudo(gatewayIp);
            if (!redirect.isEmpty()) throw new InitCommand.WaitingOnPerson(redirect);
            if (redirectNotInEffect) redirected = false;
            else BuildOutput.note(doneByScript("sent the HTTPS of instances to the proxy"));
            // The script applies only a yes given before, as a run with sudo does
            pointAtNestedContainers();
        } else {
            redirected = useUfw
                    ? configureMitmProxyUfw(gatewayIp, UfwCheck.readBeforeRules())
                    : configureMitmProxyFirewalld(gatewayIp);
            // With sudo the redirect followed the gateway here, whatever an earlier --no-sudo run left
            if (redirected) forgetBridgeMove();
            configureHostSysctls();
            configureKsm();
            applyAgreedUserNamespaces();
        }

        // Generate CA certificate if it doesn't exist
        if (CertificateAuthority.exists()) {
            BuildOutput.ok("Proxy certificate ready");
        } else {
            CertificateAuthority.loadOrCreate();
            init.reportCertificateCreated();
        }
        if (!redirected) {
            warnIncomplete(literal("Some HTTPS does not go to the proxy."), "isx could not send all HTTPS of " + init.machines()
                    + " to the proxy, so the proxy may not add your credentials to it.");
            return;
        }
        BuildOutput.ok("The isx proxy is set up");
    }

    /** Whether every command updating the PREROUTING redirect, stale-rule removals included, succeeded. */
    boolean configureMitmProxyFirewalld(String gatewayIp) {
        var rulesOutput = captureOutput(sudo(FWD_LIST_DIRECT));
        boolean hasRedirect = FirewalldCheck.isPreRoutingRulePresent(rulesOutput, ProxyConfig.DEFAULT_MITM_PORT, gatewayIp);

        boolean ok = true;
        if (hasRedirect) {
            stepFit("The HTTPS of " + init.machines() + " goes to the proxy (" + gatewayIp + ":443 -> "
                    + ProxyConfig.DEFAULT_MITM_PORT + ").");
        } else {
            // Remove stale redirect rule pointing to a previous gateway IP
            var staleIp = FirewalldCheck.extractRedirectGatewayIp(rulesOutput, ProxyConfig.DEFAULT_MITM_PORT);
            if (staleIp != null) {
                ok &= BuildOutput.liveStep(format("Removing stale PREROUTING redirect (old gateway %s)", line(staleIp)),
                        () -> ran(fwdRedirect("--remove-rule", staleIp)));
            }
            // Every command runs, even after one failed (&, not &&): the step reports what it did
            ok &= BuildOutput.liveStep(format("Sending the HTTPS of %s to the proxy", line(init.machines())),
                    () -> ran(fwdRedirect("--add-rule", gatewayIp))
                            & ran(fwdRedirect("--remove-rule", null))
                            & ran(FWD_RELOAD));
        }
        return ok;
    }

    /**
     * The firewalld command adding or removing ({@code op}) the redirect of the containers' HTTPS
     * to the proxy, for {@code gatewayIp}, or for any address when it is null: the rule releases
     * before the gateway was part of it wrote.
     */
    private static String[] fwdRedirect(String op, String gatewayIp) {
        var cmd = new ArrayList<>(List.of("sudo", "firewall-cmd", "--permanent", "--direct",
                op, "ipv4", "nat", "PREROUTING", "0", "-i", "incusbr0"));
        if (gatewayIp != null) cmd.addAll(List.of("-d", gatewayIp));
        cmd.addAll(List.of("-p", "tcp", "--dport", String.valueOf(ProxyConfig.CONTAINER_FACING_PORT),
                "-j", "REDIRECT", "--to-port", String.valueOf(ProxyConfig.DEFAULT_MITM_PORT)));
        return cmd.toArray(String[]::new);
    }

    /** What {@link #configureMitmProxyFirewalld} would change, from rules read without sudo; null when unreadable. */
    InitPlan.Assessment planRedirectFirewalld(String gatewayIp, String rulesOutput) {
        if (rulesOutput == null) return unreadable(FIREWALLD_UNREADABLE, "Add the redirect to the proxy, if it is missing", FIREWALLD_REDIRECT_CHECKS,
                bridgeRedirectLines());
        if (FirewalldCheck.isPreRoutingRulePresent(rulesOutput, ProxyConfig.DEFAULT_MITM_PORT, gatewayIp)) {
            return InitPlan.Assessment.done();
        }
        var changes = new ArrayList<InitPlan.Change>();
        var staleIp = FirewalldCheck.extractRedirectGatewayIp(rulesOutput, ProxyConfig.DEFAULT_MITM_PORT);
        if (staleIp != null) {
            changes.add(sudoChange("Remove the redirect to the old gateway " + staleIp, fwdRedirect("--remove-rule", staleIp)));
        }
        changes.add(sudoChange("Redirect the containers' HTTPS on " + gatewayIp + " to the proxy", fwdRedirect("--add-rule", gatewayIp)));
        changes.add(sudoChange("Remove a redirect for any address, as older releases wrote", fwdRedirect("--remove-rule", null)));
        changes.add(sudoChange("Reload firewalld", FWD_RELOAD));
        return InitPlan.Assessment.of(changes);
    }

    /** What {@link #configureMitmProxyUfw} would change, when {@code before.rules} can be read without sudo. */
    private InitPlan.Assessment planRedirectUfw(String gatewayIp) {
        var beforeRules = readIfReadable(init.hostFile(UfwCheck.BEFORE_RULES.toString()));
        if (beforeRules == null) return unreadable(UFW_UNREADABLE, "Add the redirect to the proxy, if it is missing", UFW_CHECKS,
                UfwScript.redirectLines());
        if (UfwCheck.hasPreRoutingRedirect(beforeRules, ProxyConfig.DEFAULT_MITM_PORT, gatewayIp)) {
            return InitPlan.Assessment.done();
        }
        return InitPlan.Assessment.of(List.of(new InitPlan.Change("Redirect the containers' HTTPS on " + gatewayIp
                + " to the proxy in before.rules, and reload UFW", InitPlan.Who.SUDO, null,
                UfwCheck.BEFORE_RULES.toString()).scripted(UfwScript.forReading("For the gateway " + gatewayIp,
                UfwScript.redirectLines()))));
    }

    static final String[] MITM_HINT = {
            "The isx proxy adds your credentials to the HTTPS requests",
            "of instances, so instances never hold them. This step",
            "sends that traffic to the proxy and makes its certificate."};
    /** {@code --plan}'s purpose for the step, as the hint once read it: a contract (#2542). */
    static final String MITM_PURPOSE = "The MITM proxy intercepts HTTPS from containers and injects your real API credentials, so containers never hold sensitive tokens directly. This step sets up iptables port redirection and generates a custom CA certificate trusted by containers.";

    /**
     * The redirect for the script, which reads the gateway from the bridge as it runs: the bridge
     * {@code incus admin init} made, or one made as {@link IncusClient#createBridgeIfMissing}
     * makes it when that did not. The same lines whether or not the gateway is known yet, so the
     * script's record of them still holds once it is.
     */
    private static List<String> bridgeRedirectLines() {
        var lines = new ArrayList<>(bridgeGatewayLines());
        lines.addAll(redirectLines("\"$gw\""));
        return lines;
    }

    /** The script's lines setting {@code gw} from the bridge, made as {@link IncusClient#createBridgeIfMissing} makes it when missing. */
    static List<String> bridgeGatewayLines() {
        return List.of(
                "incus network show " + BridgeAddress.BRIDGE + " >/dev/null 2>&1 || incus network create " + BridgeAddress.BRIDGE
                        + " ipv4.address=" + VmManager.gatewayIp() + "/24 ipv4.nat=true ipv6.address=none",
                "gw=$(incus network get " + BridgeAddress.BRIDGE + " ipv4.address)",
                "gw=${gw%/*}");
    }

    /** What {@link #configureMitmProxy} would change. */
    InitPlan.Assessment planMitmProxy() {
        var parts = new ArrayList<InitPlan.Assessment>();
        String gatewayIp = null;
        String unreadable = null;
        try {
            gatewayIp = ProxyConfig.resolveGatewayIp(init.incus);
        } catch (RuntimeException e) {
            unreadable = BaseCommand.failure(e);
        }
        var firewall = init.runningFirewall();
        // Before Incus is installed the gateway read is only the recorded or default one: admin init chooses its own
        if (gatewayIp == null || !init.hostHasCommand("incus")) {
            if (init.hostHasCommand("incus")) {
                parts.add(InitPlan.Assessment.unknown("The bridge's gateway cannot be read: " + unreadable));
            } else {
                parts.add(InitPlan.Assessment.of(List.of(
                        InitPlan.Change.write("Record the bridge's gateway", InitPlan.Who.NONE, configFile()),
                        InitPlan.Change.sudo("Redirect the containers' HTTPS on the bridge's gateway to the proxy", null)
                                .scripted(firewall instanceof DetectionResult.UseUfw ? UfwScript.redirectLines() : bridgeRedirectLines())))
                        .noting("The gateway is known once Incus is set up."));
            }
        } else {
            if (!gatewayIp.equals(SpawnConfig.load().getIncusBridgeGateway())) {
                parts.add(InitPlan.Assessment.of(List.of(
                        InitPlan.Change.write("Record the bridge's gateway " + gatewayIp, InitPlan.Who.NONE, configFile()))));
            }
            // A kept move of the bridge carries the new gateway's redirect with it
            var move = movedRedirect();
            if (!move.isEmpty()) parts.add(InitPlan.Assessment.of(move.stream().map(InitPlan.Privileged::change).toList()));
            else parts.add(switch (firewall) {
                case DetectionResult.UseUfw u -> planRedirectUfw(gatewayIp);
                // Read once it runs, which the firewall step sees to: until then it has no rules to read
                case DetectionResult.UseFirewalld fwd when !fwd.needsStart() -> planRedirectFirewalld(gatewayIp, firewalldRead(FWD_LIST_DIRECT));
                default -> planRedirectFirewalld(gatewayIp, "");
            });
        }
        parts.add(planHostSysctls(init.hostFile(SYSCTL_CONF)));
        parts.add(planKsm());
        parts.add(planAgreedUserNamespaces());
        if (!CertificateAuthority.exists()) {
            parts.add(InitPlan.Assessment.of(List.of(InitPlan.Change.write("Generate the MITM CA certificate",
                    InitPlan.Who.NONE, Environment.configDir().resolve("ca.crt").toString()))));
        }
        return InitPlan.combine(parts);
    }

    static String configFile() {
        return InitCommand.configFile();
    }

    /** Whether the PREROUTING redirect was written and applied. */
    boolean configureMitmProxyUfw(String gatewayIp, String beforeRules) {
        if (beforeRules.isEmpty()) {
            BuildOutput.warn(format("The HTTPS of %s may not go to the proxy.", line(init.machines())),
                    fit("isx could not read /etc/ufw/before.rules, so it did not add the redirect there."));
            return false;
        }
        boolean hasRedirect = UfwCheck.hasPreRoutingRedirect(beforeRules, ProxyConfig.DEFAULT_MITM_PORT, gatewayIp);

        if (hasRedirect) {
            stepFit("The HTTPS of " + init.machines() + " goes to the proxy (" + gatewayIp + ":443 -> "
                    + ProxyConfig.DEFAULT_MITM_PORT + ").");
        } else {
            var staleIp = UfwCheck.extractRedirectGatewayIp(beforeRules, ProxyConfig.DEFAULT_MITM_PORT);
            if (staleIp != null) {
                BuildOutput.note(format("Replacing the stale PREROUTING redirect (old gateway %s)", line(staleIp)));
            }
            var subnet = CidrUtils.deriveSubnet(gatewayIp);
            var natBlock = UfwCheck.generateNatBlock(gatewayIp, subnet,
                    ProxyConfig.CONTAINER_FACING_PORT, ProxyConfig.DEFAULT_MITM_PORT);
            var content = UfwCheck.insertNatBlock(beforeRules, natBlock);
            // The reload runs even when the write failed (&, not &&)
            return BuildOutput.liveStep(format("Sending the HTTPS of %s to the proxy", line(init.machines())),
                    () -> writeBeforeRules(content) & ran("sudo", "ufw", "reload"));
        }
        return true;
    }

    static final String[] SUBID_HINT = {
            "The users inside instances map to users that have no",
            "rights on this computer. This step writes those mappings",
            "to /etc/subuid and /etc/subgid."};
    /** {@code --plan}'s purpose for the step, as the hint once read it: a contract (#2542). */
    static final String SUBID_PURPOSE = "Containers use Linux user namespaces to isolate processes. This configures /etc/subuid and /etc/subgid so the container's root user maps to an unprivileged UID range on the host, preventing privilege escalation.";

    static final List<String> SUBID_FILES = List.of("/etc/subuid", "/etc/subgid");

    /**
     * Each entry the mappings need, and the older one it replaces: the second aligns with Zabbly
     * Incus packages, which set root:1000000:1000000000.
     */
    static final List<String[]> SUBID_ENTRIES = List.of(
            new String[]{"root:1000:1", null},
            new String[]{"root:1000000:1000000000", "root:1000000:65536"});

    /** What {@link #configureSubuidSubgid} would change, from the same {@link #computeSubidUpdate}. */
    InitPlan.Assessment planSubids() {
        var changes = new ArrayList<InitPlan.Change>();
        var asks = false;
        for (var path : SUBID_FILES) {
            var original = readIfReadable(init.hostFile(path));
            if (original == null) return InitPlan.Assessment.unknown("Could not read " + path + ".");
            var content = original;
            var whats = new ArrayList<String>();
            for (var entry : SUBID_ENTRIES) {
                var result = computeSubidUpdate(content, entry[0], entry[1]);
                switch (result.action()) {
                    case UNCHANGED -> {}
                    case UPDATED -> {
                        content = result.newContent();
                        whats.add("Add " + entry[0] + " to " + path);
                    }
                    case NEEDS_CONFIRMATION -> {
                        asks = true;
                        content = replaceSubidLine(content, result.conflictingEntry(), entry[0]);
                        whats.add("Replace " + result.conflictingEntry() + " with " + entry[0] + " in " + path + ", if you agree");
                    }
                }
            }
            if (!whats.isEmpty()) {
                changes.add(new InitPlan.Change(String.join("; ", whats), InitPlan.Who.SUDO, null, path)
                        .scripted(subidWrite(path, content)));
            }
        }
        if (!changes.isEmpty()) {
            changes.add(InitPlan.Change.sudo("Restart Incus to apply the mappings", "sudo systemctl restart incus"));
        }
        var plan = InitPlan.Assessment.of(changes);
        return asks ? plan.asking() : plan;
    }

    /** The root lines writing {@code content} to {@code path} as {@link #writeSubidFile} does: its owner and mode kept, renamed into place whole. */
    private static List<String> subidWrite(String path, String content) {
        var delimiter = InitPlan.Change.delimiter(content);
        var lines = new ArrayList<String>();
        lines.add(RootFile.FUNCTION + " " + path + " 0600 keep - <<'" + delimiter + "'");
        lines.addAll(content.lines().toList());
        lines.add(delimiter);
        return lines;
    }

    void configureSubuidSubgid() {
        if (init.noSudo()) {
            BuildOutput.note(doneByScript("set up the user IDs of instances"));
            return;
        }
        boolean changed = false;
        for (var path : SUBID_FILES) {
            for (var entry : SUBID_ENTRIES) changed |= ensureSubidEntry(path, entry[0], entry[1]);
        }
        if (changed) {
            BuildOutput.liveStep(format("Restarting Incus with user IDs for %s", line(init.machines())), () -> init.runShown("sudo", "systemctl", "restart", "incus") == 0);
        }
        BuildOutput.step(format("The user IDs of %s are set up.", line(init.machines())));
    }

    enum SubidAction { UNCHANGED, UPDATED, NEEDS_CONFIRMATION }

    record SubidUpdateResult(SubidAction action, String newContent, String conflictingEntry) {
        static SubidUpdateResult unchanged() {
            return new SubidUpdateResult(SubidAction.UNCHANGED, null, null);
        }
        static SubidUpdateResult updated(String newContent) {
            return new SubidUpdateResult(SubidAction.UPDATED, newContent, null);
        }
        static SubidUpdateResult needsConfirmation(String conflictingEntry) {
            return new SubidUpdateResult(SubidAction.NEEDS_CONFIRMATION, null, conflictingEntry);
        }
    }

    static SubidUpdateResult computeSubidUpdate(String content, String entry, String oldEntry) {
        if (content.lines().anyMatch(l -> l.equals(entry))) {
            return SubidUpdateResult.unchanged();
        }

        if (oldEntry != null && content.lines().anyMatch(l -> l.equals(oldEntry))) {
            return SubidUpdateResult.updated(replaceSubidLine(content, oldEntry, entry));
        }

        var prefix = entry.substring(0, entry.lastIndexOf(':') + 1);
        var existing = content.lines().filter(l -> l.startsWith(prefix)).findFirst();

        if (existing.isEmpty()) {
            String appended = content.endsWith("\n") ? content + entry + "\n" : content + "\n" + entry + "\n";
            return SubidUpdateResult.updated(appended);
        }

        String[] entryParts = entry.split(":");
        long neededBase = Long.parseLong(entryParts[1]);
        long neededCount = Long.parseLong(entryParts[2]);
        if (subidRangeCovers(existing.get(), entryParts[0], neededBase, neededCount)) {
            return SubidUpdateResult.unchanged();
        }

        return SubidUpdateResult.needsConfirmation(existing.get());
    }

    static String replaceSubidLine(String content, String oldLine, String newLine) {
        return content.replaceAll("(?m)^" + Pattern.quote(oldLine) + "$", Matcher.quoteReplacement(newLine)); // regex at run time: the line to replace
    }

    /** What user IDs left unset mean for the person, as a warning's title that fits the frame. */
    private TerminalText subidsLeft() {
        return format("%s may not start correctly.", line(InitCommand.capitalized(init.machines())));
    }

    private boolean ensureSubidEntry(String path, String entry, String oldEntry) {
        String content;
        try {
            content = Files.readString(init.hostFile(path));
        } catch (IOException e) {
            BuildOutput.warn(subidsLeft(), fit("isx left " + path + " as it is, since it could not read it: " + BaseCommand.failure(e) + "."));
            return false;
        }

        var result = computeSubidUpdate(content, entry, oldEntry);

        return switch (result.action()) {
            case UNCHANGED -> false;
            case UPDATED -> writeSubidFile(path, result.newContent());
            case NEEDS_CONFIRMATION -> {
                // The entry is the host file's own text: shown as text
                var conflicting = BuildOutput.guestText(result.conflictingEntry());
                var prompts = init.prompts();
                if (prompts != null) {
                    prompts.say(path + " contains an unexpected entry: " + conflicting);
                    prompts.say("isx expects: " + entry);
                    if (askYesNo(prompts, TerminalText.styled(BOLD + YELLOW, literal("Replace it?")), false)) {
                        yield writeSubidFile(path, replaceSubidLine(content, result.conflictingEntry(), entry));
                    }
                    // The entries were just shown with the question
                    BuildOutput.warn(subidsLeft(), format("isx left %s as it is.", line(path)));
                } else {
                    BuildOutput.warn(subidsLeft(), format("isx left %s as it is.", line(path)),
                            format("It holds %s; isx expects: %s", line(result.conflictingEntry()), line(entry)));
                }
                yield false;
            }
        };
    }

    /** Puts {@code content} at {@code path} whole, its owner and mode kept, renamed into place by root (design/host-files.md). */
    private boolean writeSubidFile(String path, String content) {
        try (var staged = RootFile.stage(content)) {
            if (runHostQuiet(staged.replaceKeepingMode(path)) == 0) return true;
            BuildOutput.warn(subidsLeft(), format("isx could not write %s.", line(path)));
            return false;
        } catch (java.io.IOException e) {
            BuildOutput.warn(subidsLeft(), fit("isx could not write " + path + ": " + BaseCommand.failure(e) + "."));
            return false;
        }
    }

    static boolean subidRangeCovers(String line, String user, long base, long count) {
        String[] parts = line.split(":");
        if (parts.length < 3 || !parts[0].equals(user)) return false;
        try {
            long existingBase = Long.parseLong(parts[1].trim());
            long existingCount = Long.parseLong(parts[2].trim());
            return existingBase <= base && existingBase + existingCount >= base + count;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    void initializeIncus() {

        // Check if we can talk to the Incus daemon
        var connectivity = init.incus.checkConnectivity();
        if (connectivity != null) {
            if (connectivity.contains("not running") || connectivity.contains("Connection refused")
                    || connectivity.contains("not accepting connections")) {
                BuildOutput.error("isx cannot reach Incus, so isx init stopped.",
                        "The Incus service is not running. Start it with:",
                        "sudo systemctl enable --now incus",
                        "Then run 'isx init' again.");
                System.exit(1);
            } else if (connectivity.contains("permission denied") || connectivity.contains("newgrp")) {
                BuildOutput.error("isx cannot reach Incus, so isx init stopped.",
                        "This shell is likely not in the incus-admin group yet.",
                        "Log out and back in, or run 'newgrp incus-admin',",
                        "then run 'isx init' again.");
                System.exit(1);
            }
            // Unknown error — continue anyway (daemon may start during init)
        }

        // Skip admin init only if Incus genuinely already has a storage pool. Note: probeCowPool()
        // .listed() means "the list call succeeded", NOT "a pool exists" — using it here skipped
        // admin init on every fresh daemon, leaving no default profile / no incusbr0 bridge.
        if (init.incus.hasStoragePool()) {
            BuildOutput.step("Incus has a storage pool.");
        } else if (init.noSudo()) {
            // The root script ran it, by its record, yet Incus has no pool: nothing below can work without one
            throw new IllegalStateException("Incus has no storage pool, though the root script was to make one."
                    + " Run '" + ADMIN_INIT + "' yourself, then '" + InitCommand.NO_SUDO_COMMAND + "' again.");
        } else {
            var exitCode = init.runShown("sudo", "incus", "admin", "init", "--minimal");
            if (exitCode == 0) {
                BuildOutput.step("isx gave Incus a storage pool and a network.");
            } else {
                BuildOutput.warn("'incus admin init' failed, so Incus may lack a storage pool or a network.",
                        "'incus storage list' and 'incus network list' show what it has.");
            }
        }

        // 'incus admin init --minimal' normally creates the incusbr0 bridge, but on some
        // distros/versions it doesn't — and when a storage pool already exists we skip the
        // admin init entirely, so the bridge may never be created. Later steps (bridge subnet
        // check, MITM proxy) hard-fail without it. Ensure it exists here; this is a no-op when
        // the bridge is already present, and checkBridgeSubnet() fixes any VPN subnet conflict.
        if (init.incus.createBridgeIfMissing("incusbr0", VmManager.gatewayIp())) {
            stepFit("Incus had no network for " + init.machines() + ", so isx created incusbr0 ("
                    + VmManager.gatewayIp() + "/24).");
        }

        checkStorageDriver();
        configureBtrfsUsageAccess();
        ensureDefaultProfile();
        checkBridgeSubnet();
    }

    private static final String BTRFS_SUDOERS = "/etc/sudoers.d/incus-spawn-btrfs";

    /** The commands the btrfs sudoers rule permits on {@code pool}'s mount, one entry each. */
    static List<String> btrfsUsageCommands(String pool) {
        return btrfsUsageCommands(pool, btrfsPath());
    }

    /**
     * Where the rule says btrfs is: the first in {@link #BTRFS_SEARCH}, else {@link #BTRFS_FALLBACK}.
     * The same search the root script runs, whatever the PATH of the shell isx runs in, so the rule
     * the run, the plan and the script write is one text. sudo matches a command by the file it
     * names, so any path to the binary serves (Fedora's /usr/sbin is /usr/bin).
     */
    static String btrfsPath() {
        for (var dir : BTRFS_SEARCH.split(":")) {
            var candidate = Path.of(dir, "btrfs");
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) return candidate.toString();
        }
        return BTRFS_FALLBACK;
    }

    /**
     * Where the root script looks for btrfs: the root-owned system directories first, bin before
     * sbin, and /usr/local last, so that a /usr/local handed to the user cannot decide the command
     * the NOPASSWD rule lets run as root.
     */
    private static final String BTRFS_SEARCH = "/usr/bin:/usr/sbin:/bin:/sbin:/usr/local/bin:/usr/local/sbin";

    /** Where btrfs is taken to be when no {@code btrfs} is on the PATH. */
    private static final String BTRFS_FALLBACK = "/usr/sbin/btrfs";

    /** {@link #btrfsUsageCommands(String)} with btrfs at {@code btrfsPath}. */
    static List<String> btrfsUsageCommands(String pool, String btrfsPath) {
        var mount = "/var/lib/incus/storage-pools/" + pool;
        // Permit both flavours of the qgroup read: the plain form (cheap, for periodic sampling) and
        // the --sync form (forces a commit, for the accuracy-critical read right after a build). sudo
        // matches the argument vector exactly, so each form needs its own entry. `quota rescan` is
        // the one non-read: it only rebuilds the accounting counters (never touches data) and is how
        // isx repairs the `inconsistent` state that would otherwise freeze every size it shows.
        // `subvolume sync` and `quota rescan -W` only wait, for btrfs to free what was deleted and for a
        // rescan already running, so that the rescan after a batch of deletes starts once nothing it
        // rebuilds can be undone (#2061); -W never starts one.
        return List.of(
                btrfsPath + " qgroup show -re --raw " + mount,
                btrfsPath + " qgroup show -re --raw --sync " + mount,
                btrfsPath + " subvolume list " + mount,
                btrfsPath + " subvolume list -u -q " + mount,
                btrfsPath + " quota rescan " + mount,
                btrfsPath + " subvolume sync " + mount,
                btrfsPath + " quota rescan -W " + mount);
    }

    /**
     * The rule's entry that lets isx set the pool's {@code drop_subtree_threshold} before a delete
     * (#2061, {@link dev.incusspawn.incus.BtrfsUsage#skipDropAccounting}), joined to the list, or
     * nothing when the pool's filesystem is not found. The path names the filesystem by its UUID,
     * written out: sudo's {@code *} also matches spaces, so a wildcard would let {@code tee} write
     * any file. sudo matches the arguments exactly, so {@code tee} gets no option and no other file,
     * and the kernel takes only 0 to 8 there.
     */
    static String thresholdEntry(String fsid) {
        return BtrfsUsage.isFsid(fsid)
                ? ", " + BtrfsUsage.TEE + " " + BtrfsUsage.dropThresholdPath(fsid)
                : "";
    }

    static String btrfsSudoersContent(String pool) {
        return btrfsSudoersContent(btrfsUsageCommands(pool),
                thresholdEntry(BtrfsUsage.fsid(pool).orElse(null)));
    }

    private static String btrfsSudoersContent(List<String> commands, String thresholdEntry) {
        return System.getProperty("user.name") + " ALL=(root) NOPASSWD: " + String.join(", ", commands)
                + thresholdEntry + "\n";
    }

    /**
     * Whether the btrfs rule is in place for {@code pool}, or null when it was not checked: the file
     * is {@code 0440 root}, and the plan never runs sudo to read it (Sanne on #2091), so it says so
     * instead ({@link #btrfsRuleNotChecked}). The run rewrites a rule it cannot read, to the same text.
     */
    Boolean btrfsUsageGranted(String pool) {
        var content = readIfReadable(init.hostFile(BTRFS_SUDOERS));
        return content == null ? null : content.equals(btrfsSudoersContent(pool));
    }

    /** The rule the plan could not read: what was skipped and why, what it should hold, and how to check it. */
    static InitPlan.Assessment btrfsRuleNotChecked(String pool) {
        return InitPlan.Assessment.notChecked("Not checked: only root can read " + BTRFS_SUDOERS
                        + ", and the plan never runs sudo. It should hold '" + btrfsSudoersContent(pool).strip()
                        + "'. isx init writes it with sudo whenever it cannot read it.",
                btrfsAccess(pool), List.of("sudo cat " + BTRFS_SUDOERS));
    }

    static final String[] STORAGE_HINT = {
            "Instances need a network and a place on disk. With a",
            "btrfs pool, each new instance is a copy made instantly",
            "that shares the files it has not changed."};
    /** {@code --plan}'s purpose for the step, as the hint once read it: a contract (#2542). */
    static final String STORAGE_PURPOSE = "Initializes the Incus daemon with a network bridge and storage pool. If no copy-on-write (btrfs) pool exists, one is created — enabling instant, space-efficient clones when you branch containers.";

    private static final String ADMIN_INIT = "sudo incus admin init --minimal";
    /** The pool {@link #ADMIN_INIT} makes, and gives the default profile's root disk. */
    private static final String ADMIN_INIT_POOL = "default";

    /** The move {@link #upgradeProfilePoolIfNeeded} makes, onto a CoW pool that exists or the run creates. */
    private static InitPlan.Change moveRootDisk(String from, String to) {
        return InitPlan.Change.run("Move the default profile's root disk from pool '" + from + "' to '" + to + "'",
                InitPlan.Who.NONE, null);
    }

    /** What the script's pool create appends, so a failed create warns and the script carries on. */
    private static final String COW_CREATE_TOLERATED =
            " || echo 'Could not create the copy-on-write pool: run isx doctor for why.' >&2";

    private InitPlan.Change createCowPool(boolean skipTrim) {
        var hostFs = init.filesystemOf(CowPoolBacking.POOLS_DIR);
        var command = CowPoolBacking.createCommand(hostFs, skipTrim);
        var change = InitPlan.Change.sudo("Create the copy-on-write storage pool '" + CowPoolBacking.POOL_NAME + "'",
                String.join(" ", command));
        // A loop file goes in the disks directory, which the run makes first. The run carries on
        // without a CoW pool when the create fails, warning, and so does the script
        var create = asRoot(command) + COW_CREATE_TOLERATED;
        return change.scripted("btrfs".equals(hostFs) ? List.of(create)
                : List.of("mkdir -p " + CowPoolBacking.DISKS_DIR, create));
    }

    /** The pool a host gets once the run made one: the one admin init makes on btrfs, else the CoW pool beside it. */
    private String poolToCome() {
        return "btrfs".equals(init.filesystemOf(CowPoolBacking.POOLS_DIR)) ? ADMIN_INIT_POOL : CowPoolBacking.POOL_NAME;
    }

    /**
     * The btrfs sudoers rule for {@code pool}, as {@link #configureBtrfsUsageAccess} installs it: checked by
     * {@code visudo} before it is put in place, since a malformed rule can lock the user out of sudo.
     */
    static InitPlan.Change btrfsAccess(String pool) {
        // The rule names btrfs as btrfsPath() finds it, by the same search: run as the script runs,
        // after it installed btrfs-progs, never before, so a host without the package needs one
        // script, and the lines, the script's record of them, stay the same once it is there
        var content = btrfsSudoersContent(btrfsUsageCommands(pool, "${btrfs}"), "${threshold_entry}");
        var delimiter = InitPlan.Change.delimiter(content);
        var lines = new ArrayList<String>();
        lines.add("btrfs=" + BTRFS_FALLBACK);
        // A fixed search, the root-owned system directories first and /usr/local last, never the PATH of this
        // shell: another shell's PATH would change the lines, and with them the script's record
        lines.add("path=" + Container.shellQuote(BTRFS_SEARCH));
        // Split on ':' without globbing; only absolute entries, since sudoers takes no relative command
        lines.add("old_ifs=$IFS; IFS=:; set -f");
        lines.add("for dir in $path; do case $dir in /*) if [ -f \"$dir/btrfs\" ] && [ -x \"$dir/btrfs\" ]; then btrfs=$dir/btrfs; break; fi;; esac; done");
        lines.add("set +f; IFS=$old_ifs");
        // The pool's filesystem UUID, found as BtrfsSysfs and the appliance's isx-agent find it: the
        // source of the longest btrfs mount over the pool, then the sysfs directory listing that device;
        // where there is no mountinfo (the script's test on macOS), no UUID and so no entry
        lines.add("src=$(awk -v p=" + Container.shellQuote(BtrfsUsage.POOL_MOUNT_PREFIX + pool)
                + " '{ mp = $5; i = index($0, \" - \"); split(substr($0, i + 3), r, \" \"); if (r[1] != \"btrfs\") next;"
                + " if (p == mp || mp == \"/\" || index(p, mp \"/\") == 1) { if (length(mp) > best) { best = length(mp); s = r[2] } } }"
                + " END { print s }' /proc/self/mountinfo 2>/dev/null || true)");
        lines.add("fsid=");
        lines.add("if [ -n \"$src\" ]; then name=$(basename \"$(readlink -f \"$src\" 2>/dev/null || echo \"$src\")\");"
                + " for d in /sys/fs/btrfs/*/devices/\"$name\"; do if [ -e \"$d\" ]; then fsid=$(basename \"$(dirname \"$(dirname \"$d\")\")\"); break; fi; done; fi");
        // Only a UUID goes into the rule, as thresholdEntry() holds it
        lines.add("case $fsid in *[!0-9a-f-]*|'') threshold_entry= ;; ????????-????-????-????-????????????) threshold_entry=\", "
                + BtrfsUsage.TEE + " /sys/fs/btrfs/$fsid/qgroups/drop_subtree_threshold\" ;; *) threshold_entry= ;; esac");
        // Checked by visudo as the copy that lands, as RootFile.replaceSudoers does.
        // Unquoted: the expansions are ${btrfs} and ${threshold_entry}; the user and the pool's mount hold no shell syntax
        lines.add(RootFile.FUNCTION + " " + BTRFS_SUDOERS + " 0440 set visudo <<" + delimiter);
        lines.addAll(content.lines().toList());
        lines.add(delimiter);
        return new InitPlan.Change("Let isx read the pool's btrfs disk usage without a password",
                InitPlan.Who.SUDO, null, BTRFS_SUDOERS).scripted(lines);
    }

    /** What {@link #initializeIncus} would change, read through the Incus API alone. */
    InitPlan.Assessment planStorageAndNetwork() {
        if (!init.hostHasCommand("incus")) {
            var changes = new ArrayList<>(List.of(
                    InitPlan.Change.sudo("Initialize Incus with a storage pool and the incusbr0 bridge", ADMIN_INIT)));
            // On btrfs the pool that makes is btrfs already; elsewhere it is a directory, beside which init makes one
            if (!"btrfs".equals(init.filesystemOf(CowPoolBacking.POOLS_DIR))) {
                changes.add(createCowPool(false));
                changes.add(moveRootDisk(ADMIN_INIT_POOL, CowPoolBacking.POOL_NAME));
            }
            changes.add(btrfsAccess(poolToCome()));
            return InitPlan.Assessment.of(changes)
                    .noting("Incus is not installed yet; the rest of its setup is read once it is.");
        }
        if (!init.incusReachable()) {
            return InitPlan.Assessment.unknown("Incus does not answer this process: " + init.incusConnectivity().strip());
        }
        try {
            var incus = init.incus;
            InitPlan.Assessment btrfsUnchecked = null;
            var changes = new ArrayList<InitPlan.Change>();
            var hasPool = incus.hasStoragePool();
            if (!hasPool) {
                changes.add(InitPlan.Change.sudo("Initialize Incus with a storage pool and the incusbr0 bridge", ADMIN_INIT));
            } else if (!incus.networkExists(BridgeAddress.BRIDGE)) {
                changes.add(InitPlan.Change.run("Create the incusbr0 bridge (" + VmManager.gatewayIp() + "/24)",
                        InitPlan.Who.NONE, null));
            }
            // One read of the default profile, for the root-disk checks below
            var devices = hasPool ? incus.profileDevices("default") : null;
            var cow = incus.probeCowPool();
            if (cow.listed() && cow.poolName() == null) {
                // With no pool yet, admin init makes one, btrfs already on a btrfs host, as above
                if (hasPool || !"btrfs".equals(init.filesystemOf(CowPoolBacking.POOLS_DIR))) {
                    changes.add(createCowPool(incus.hasApiExtension(STORAGE_CREATE_OPTIONS_EXTENSION)));
                    // The default profile then follows it: findUsablePool picks it, and the profile check moves the disk
                    var rootPool = hasPool ? IncusClient.rootDiskPoolFromDevices(devices) : ADMIN_INIT_POOL;
                    if (rootPool != null) changes.add(moveRootDisk(rootPool, CowPoolBacking.POOL_NAME));
                }
                changes.add(btrfsAccess(hasPool ? CowPoolBacking.POOL_NAME : poolToCome()));
            } else if (cow.poolName() != null && cow.isBtrfs()) {
                var granted = btrfsUsageGranted(cow.poolName());
                if (granted == null) btrfsUnchecked = btrfsRuleNotChecked(cow.poolName());
                else if (!granted) changes.add(btrfsAccess(cow.poolName()));
            }
            var pool = incus.findUsablePool();
            if (pool != null && hasPool) {
                var missing = incus.missingProfileDevices("default", pool, BridgeAddress.BRIDGE);
                if (!missing.isEmpty()) {
                    changes.add(InitPlan.Change.run("Add " + String.join(" and ", missing.keySet())
                            + " to the default profile", InitPlan.Who.NONE, null));
                }
                var upgrade = profilePoolUpgrade(pool, devices);
                if (upgrade != null) changes.add(moveRootDisk(upgrade.from(), upgrade.to()));
            }
            if (incus.networkExists(BridgeAddress.BRIDGE)) {
                var conflict = BridgeSubnetCheck.detect(incus, init.hostRoutes());
                if (conflict.conflictDetected() && conflict.newSubnet() != null) {
                    changes.add(InitPlan.Change.run("Move the bridge from " + conflict.oldSubnet() + " to "
                            + conflict.newSubnet() + ", off the route " + conflict.conflictingRoute()
                            + ", and the instances on it", InitPlan.Who.NONE, null));
                } else if (conflict.conflictDetected()) {
                    // The step finds no free subnet and stops init: the overlap stays for a person to resolve
                    changes.add(InitPlan.Change.run("Move the bridge from " + conflict.oldSubnet() + " off the route "
                            + conflict.conflictingRoute() + " yourself: no free subnet was found", InitPlan.Who.NONE, null));
                }
            }
            var plan = InitPlan.Assessment.of(changes);
            return btrfsUnchecked == null ? plan : InitPlan.combine(List.of(plan, btrfsUnchecked));
        } catch (RuntimeException e) {
            return InitPlan.Assessment.unknown("Could not read Incus: " + BaseCommand.failure(e));
        }
    }

    /** What a btrfs rule that is not installed means for the person: sudo -n fails, and the TUI shows exclusive use. */
    private static final String DISK_USE_PARTIAL = "isx shows template disk use without shared data.";

    /**
     * Install a tightly-scoped NOPASSWD sudoers rule so the (non-root) TUI/build can read btrfs
     * <em>referenced</em> sizes for the CoW pool — the data behind per-template disk deltas (see
     * {@link dev.incusspawn.incus.BtrfsUsage}). Reading qgroups needs CAP_SYS_ADMIN and the pool dir
     * is root-only, and Incus exposes no API for rfer, so a privileged read is unavoidable; a
     * password prompt on TUI refresh isn't acceptable, hence NOPASSWD. The rule permits ONLY the
     * read-only qgroup/subvolume listings, {@code quota rescan} (rebuilds accounting counters,
     * never touches data) and {@code subvolume sync} (waits for deleted subvolumes to be freed)
     * against this pool's mount — no wildcards, no other btrfs subcommands — and {@code tee} to the
     * one sysfs file holding the filesystem's {@code drop_subtree_threshold} (#2061).
     *
     * <p>Linux only (on macOS the pool lives in the appliance VM and the in-VM agent reads it as
     * root). Best-effort: if it can't be installed, rfer stamping simply fails and the TUI falls
     * back to exclusive-usage display.
     */
    void configureBtrfsUsageAccess() {
        // Root's file, which the script wrote under --no-sudo (#2074)
        if (Platform.isMacOS() || init.noSudo()) return;
        var probe = init.incus.probeCowPool();
        if (probe.poolName() == null || !probe.isBtrfs()) return;
        var pool = probe.poolName();

        var content = btrfsSudoersContent(pool);

        try {
            var installed = init.hostFile(BTRFS_SUDOERS);
            if (Files.exists(installed) && content.equals(Files.readString(installed))) {
                return;                                             // already installed, up to date
            }
        } catch (IOException ignored) {
            // unreadable (root-owned 0440) — fall through and (re)install
        }

        try (var staged = RootFile.stage(content)) {
            // A malformed sudoers file can lock the user out of sudo: visudo checks it as root, as
            // the copy the rename puts in place, and one it refuses never lands, its words shown as notes
            if (runHostQuiet(staged.replaceSudoers(BTRFS_SUDOERS)) == 0) {
                BuildOutput.step("isx reads the disk use of templates without a password.");
            } else {
                BuildOutput.warn(literal(DISK_USE_PARTIAL), fit("isx could not write the sudoers rule that reads the full disk use to " + BTRFS_SUDOERS + "."));
            }
        } catch (IOException e) {
            BuildOutput.warn(literal(DISK_USE_PARTIAL), fit("isx could not write the sudoers rule that reads the full disk use: " + BaseCommand.failure(e) + "."));
        }
    }

    /**
     * The default profile gets its root disk and NIC from 'incus admin init --minimal', which is
     * skipped whenever a storage pool already exists — and if it failed, checkStorageDriver() and
     * createBridgeIfMissing() still produce a pool and a bridge, so init looked like it succeeded
     * while every instance creation failed with "No root device could be found". Repair it here,
     * after the pool and bridge are known to exist.
     */
    private void ensureDefaultProfile() {
        // Never guess a pool name here. A root disk pointing at a pool that does not exist leaves
        // the profile worse than an empty one, and "default" is not guaranteed to be present.
        var pool = init.incus.findUsablePool();
        if (pool == null) {
            BuildOutput.warn("isx did not check Incus's default profile.", "Incus has no storage pool.");
            return;
        }
        try {
            var added = init.incus.ensureDefaultProfileDevices(pool, "incusbr0");
            if (!added.isEmpty()) {
                // The pool only for the root disk: a NIC added alone is on no pool
                stepFit("Incus's default profile lacked " + OutputFormat.andList(added) + ", so isx added "
                        + (added.size() == 1 ? "it" : "them")
                        + (added.contains("root") ? " (root disk on pool " + pool + ")" : "") + ".");
            }
            upgradeProfilePoolIfNeeded(pool);
        } catch (Exception e) {
            var details = new ArrayList<>(Lines.wrap("isx could not repair it: " + BaseCommand.failure(e) + "."
                    + " When creating an instance fails with 'No root device could be found', run:", BLOCK_WIDTH - 2));
            details.add("incus profile device add default root disk path=/ pool=" + pool);
            details.addAll(Lines.wrap("When an instance starts without a network, also run:", BLOCK_WIDTH - 2));
            details.add("incus profile device add default eth0 nic network=incusbr0");
            BuildOutput.warn(literal("Incus's default profile may be incomplete."), TerminalText.each(details.toArray(String[]::new)));
        }
    }

    private void upgradeProfilePoolIfNeeded(String desiredPool) {
        var devices = init.incus.profileDevices("default");
        var upgrade = profilePoolUpgrade(desiredPool, devices);
        if (upgrade != null && init.incus.updateProfileRootDiskPool("default", devices, desiredPool)) {
            BuildOutput.step(format("Default profile root disk upgraded from pool '%s' (%s) to '%s' (%s).",
                    line(upgrade.from()), line(upgrade.fromDriver()), line(upgrade.to()), line(upgrade.toDriver())));
        }
    }

    /** A move of the default profile's root disk to a pool with copy-on-write. */
    record PoolUpgrade(String from, String fromDriver, String to, String toDriver) {}

    /**
     * The move of the default profile's root disk to {@code desiredPool}, or null when it stays:
     * only a disk on a pool without copy-on-write moves, and only to one with it.
     */
    private PoolUpgrade profilePoolUpgrade(String desiredPool, JqValue devices) {
        var currentPool = IncusClient.rootDiskPoolFromDevices(devices);
        if (currentPool == null || currentPool.equals(desiredPool)) return null;

        var pools = init.incus.listPools();
        var currentDriver = pools.getOrDefault(currentPool, "");
        var desiredDriver = pools.getOrDefault(desiredPool, "");
        if (IncusClient.isCowDriver(currentDriver) || !IncusClient.isCowDriver(desiredDriver)) return null;
        return new PoolUpgrade(currentPool, currentDriver, desiredPool, desiredDriver);
    }

    /**
     * The Incus API extension that added {@code btrfs.create_options} (Incus 7.1). Older daemons,
     * such as the 6.x in Fedora's and Ubuntu's repositories, reject the whole pool creation over
     * the unknown key (#820).
     */
    static final String STORAGE_CREATE_OPTIONS_EXTENSION = "storage_create_options";

    private void checkStorageDriver() {
        var cowProbe = init.incus.probeCowPool();
        // Guard against transient/permission/daemon errors: if we can't list pools, don't
        // misinterpret that as "no CoW pool" and spuriously try to create one.
        if (!cowProbe.listed()) return;
        var anyCow = cowProbe.poolName() != null;

        if (!anyCow && init.noSudo()) {
            // The script tolerates a failed create, as the run does; creating it again is root's.
            // Its lines, as root: on a loop-file host the disks directory comes first
            var details = new ArrayList<>(List.of("Clones and branches are full copies until there is one. Create it as root:"));
            details.addAll(createCowPool(init.incus.hasApiExtension(STORAGE_CREATE_OPTIONS_EXTENSION)).script().stream()
                    .map(line -> line.replace(COW_CREATE_TOLERATED, ""))
                    .toList());
            details.add("Run 'isx doctor' for why it failed.");
            BuildOutput.warn(literal("No copy-on-write storage pool: the root script could not create one."), TerminalText.each(details.toArray(String[]::new)));
            return;
        }
        if (!anyCow) {
            BuildOutput.step("No copy-on-write storage pool detected.");
            var hostFs = CowPoolBacking.filesystemOf(CowPoolBacking.POOLS_DIR);
            // Its output is captured, so the line is frozen only when its sudo asks for a password (#2595)
            BuildOutput.stepStart("Creating a copy-on-write storage pool");
            var created = CowPoolBacking.create(CowPoolBacking::filesystemOf,
                    () -> init.incus.hasApiExtension(STORAGE_CREATE_OPTIONS_EXTENSION),
                    CowPoolBacking::runCapturingStderr,
                    () -> runHostQuiet("sudo", "mkdir", "-p", CowPoolBacking.DISKS_DIR),
                    // The explanation can quote what the command printed: shown as text
                    (msg, details) -> BuildOutput.warn(lines(msg), TerminalText.guestLines(SecretRedactor.scrubGuest(String.join("\n", details)))));
            var create = created.result();
            if (create.exitCode() == 0) {
                BuildOutput.stepDone();
                if (created.subvolume()) {
                    // At the frame's width under the plumbing block's group, two columns deeper than a step
                    for (var line : Lines.wrap("Created btrfs storage pool 'cow' as a subvolume of the filesystem of "
                            + dev.incusspawn.Platform.thisComputer() + ".", Lines.WIDTH - 2)) BuildOutput.step(line(line));
                    BuildOutput.step("It has no size cap of its own: it shares that filesystem's free space.");
                } else {
                    BuildOutput.step("Created btrfs storage pool 'cow' (100 GiB, thin-provisioned).");
                    BuildOutput.step("Resize with: sudo incus storage set cow size=200GiB");
                }
                BuildOutput.step(format("New %s use it automatically.", line(init.machines())));
            } else {
                BuildOutput.abandonOwnStep();
                // The banner prints its lines as given, and the explanation can quote what the command printed
                var lines = new ArrayList<TerminalText>(List.of(TerminalText.guestLines(
                        SecretRedactor.scrubGuest(String.join("\n", CowPoolBacking.failureExplanation(create.stderr()))))));
                lines.add(literal(""));
                lines.add(literal("Without a copy-on-write pool, copying a template makes a full"));
                lines.add(literal("copy, using much more disk space and time."));
                lines.add(literal(""));
                lines.add(literal("You can create one manually later:"));
                lines.add(TerminalText.styled(BOLD, line(String.join(" ", CowPoolBacking.createCommand(hostFs, false)))));
                lines.add(format("isx uses it automatically for new %s.", line(init.machines())));
                BuildOutput.warnBanner(literal("Failed to create btrfs storage pool!"), lines.toArray(TerminalText[]::new));

                var prompts = init.prompts();
                if (prompts != null) {
                    if (!askYesNo(prompts, TerminalText.styled(BOLD + YELLOW, literal("Continue without copy-on-write storage?")), false)) {
                        BuildOutput.step("Aborted. Run 'isx init' again after creating a storage pool.");
                        System.exit(0);
                    }
                }
            }
        }
    }

    /**
     * The gateway the bridge had before this run moved it off a host route, or null when it did not:
     * under {@code --no-sudo} the redirect is root's to move, so the MITM step hands it to the person.
     */
    private String movedFromGateway;

    /** Keeps the gateway the bridge moved from until the redirect follows it (see {@link #movedRedirect}). */
    private static void rememberBridgeMove(String from) {
        try {
            var file = Environment.initBridgeMovedFile();
            Files.createDirectories(file.getParent());
            // An older move still unmade stays the one to undo: the redirect is still on that gateway
            HostFile.at(file).durable().notFollowingLinks().ownerOnly().createOnce(from + "\n");
        } catch (IOException e) {
            BuildOutput.warn(format("Could not keep the bridge's old gateway: %s", lines(BaseCommand.failure(e))),
                    format("If this run stops before the redirect is moved, move it yourself from %s.", line(from)));
        }
    }

    /**
     * Moves the bridge off a host route it overlaps, to a subnet isx found free. When there is
     * none, init stops here (#3294): the overlap can cut the host off from the VPN's network, its
     * DNS included, so a build after it would fail with an error that names neither.
     */
    void checkBridgeSubnet() {
        BuildOutput.stepStart(format("Checking the network of %s against VPNs", line(init.machines())));
        BridgeSubnetCheck.ConflictResult result;
        try {
            result = BridgeSubnetCheck.detectAndFix(init.incus, init.hostRoutes());
            BuildOutput.stepDone();
        } catch (Exception e) {
            BuildOutput.abandonStep();
            BuildOutput.warn(format("Could not check bridge subnet: %s", lines(BaseCommand.failure(e))));
            return;
        }
        if (!result.conflictDetected()) return;
        BuildOutput.step(format("Detected subnet conflict: bridge %s overlaps with route: %s",
                line(result.oldSubnet()), line(result.conflictingRoute())));
        if (result.newSubnet() == null) {
            stopOnBridgeConflict(result);
            return;
        }
        movedFromGateway = result.oldSubnet().substring(0, result.oldSubnet().indexOf('/'));
        if (init.noSudo()) rememberBridgeMove(movedFromGateway);
        BuildOutput.step(format("Reconfigured bridge to %s to avoid conflict.", line(result.newSubnet())));
        try {
            var migrated = InstanceNetwork.migrateAllInstancesToNewSubnet(init.incus);
            if (migrated > 0) {
                BuildOutput.step(format(migrated == 1 ? "Migrated network config for %s instance." : "Migrated network config for %s instances.",
                        TerminalText.number(migrated)));
            }
        } catch (RuntimeException e) {
            BuildOutput.warn(format("Could not migrate instances to the new subnet: %s", lines(BaseCommand.failure(e))),
                    literal("'isx doctor' migrates them."));
        }
    }

    /** Says what holds every subnet the bridge could move to and what to do, then stops init. */
    private static void stopOnBridgeConflict(BridgeSubnetCheck.ConflictResult result) {
        var details = new ArrayList<String>();
        details.add("While it overlaps, " + Platform.thisComputer() + " can lose its own access to that"
                + " part of the VPN's network, DNS included, so isx init stopped before building anything.");
        details.addAll(BridgeSubnetCheck.noFreeSubnet(result));
        details.add("Free one of them, then run 'isx init' again.");
        BuildOutput.warn(literal("The bridge still overlaps a host route."), TerminalText.each(details.toArray(String[]::new)));
        throw new IllegalStateException("the bridge " + result.oldSubnet() + " overlaps the host route "
                + result.conflictingRoute() + ", and routes cover every subnet isx would move it to");
    }

    /**
     * After {@code isx doctor} moved the bridge so its gateway is {@code gatewayIp} (#1203): redo
     * only what names the bridge's address -- the gateway {@code config.yaml} caches and the
     * PREROUTING redirect -- on {@code firewall}, the one already running, chosen as init chooses it.
     * Installing or enabling a firewall stays init's. The redirect comes first, so a config.yaml
     * that stopped parsing during the migration cannot strand it; the gateway is then saved to the
     * file as it is now, so an account added from another terminal meanwhile is kept (#2523).
     * Whether the redirect was written. Either failing names {@code isx init}, since the bridge has
     * moved already: {@code isx doctor} then finds no conflict and would never save the gateway.
     */
    boolean followBridgeMove(String gatewayIp, DetectionResult firewall) {
        boolean redirected;
        try {
            redirected = redirectToMovedGateway(gatewayIp, firewall, UfwCheck::readBeforeRules);
        } catch (RuntimeException e) {
            throw new IllegalStateException("the bridge moved, but its firewall redirect was not updated: "
                    + BaseCommand.failure(e) + "; run 'isx init' to finish the move", e);
        }
        var config = SpawnConfig.loadToChange("run 'isx init' to finish the move");
        config.setIncusBridgeGateway(gatewayIp);
        config.save();
        return redirected;
    }

    /**
     * The redirect half of {@link #followBridgeMove}. On UFW the isx NAT block is replaced whole,
     * so the old gateway's redirect and the old subnet's masquerade go with it; on firewalld the
     * stale redirect is removed. The FORWARD and trust rules name the interface, not the address.
     */
    boolean redirectToMovedGateway(String gatewayIp, DetectionResult firewall,
                                   java.util.function.Supplier<String> beforeRules) {
        return switch (firewall) {
            case DetectionResult.UseFirewalld fwd when !fwd.needsStart() -> configureMitmProxyFirewalld(gatewayIp);
            case DetectionResult.UseUfw u -> configureMitmProxyUfw(gatewayIp, beforeRules.get());
            default -> {
                BuildOutput.warn("No firewall is running to redirect the proxy's port on the new gateway.");
                yield false;
            }
        };
    }
}
