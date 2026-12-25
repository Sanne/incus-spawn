package dev.incusspawn.tui;

import dev.incusspawn.command.InstancePrep;
import dev.incusspawn.command.McpClientGrant;
import dev.incusspawn.incus.IncusClient;
import dev.incusspawn.incus.InstanceName;
import dev.incusspawn.incus.MachineType;
import dev.incusspawn.incus.ShellSession;
import dev.incusspawn.incus.Terminfo;
import dev.incusspawn.lifecycle.ZmxSocketForward;
import dev.incusspawn.lifecycle.BranchFlow;
import dev.incusspawn.lifecycle.GuiPassthrough;
import dev.incusspawn.lifecycle.RuntimeSetup;
import dev.incusspawn.lifecycle.TemplateLock;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.proxy.ProxyHealthCheck;
import dev.incusspawn.tool.ActionContext;
import dev.incusspawn.tool.ActionResolver;
import dev.incusspawn.tool.ShellMenu;
import static dev.incusspawn.tui.UsageFormat.bar;
import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;

/**
 * Opening a shell from the TUI: the repairs an instance may owe first (a static IP from an old
 * bridge, a stale CA, resolv.conf), the start, the shell itself with its auth-error title, and
 * creating a branch from the branch dialog before its shell. Everything here but the repairs runs
 * after {@link Tui} has released the terminal.
 */
final class ShellLaunch {

    private final Tui tui;
    private final java.util.function.Supplier<String> healthAddress;

    ShellLaunch(Tui tui) {
        this(tui, () -> ProxyHealthCheck.healthAddress(tui.incus));
    }

    ShellLaunch(Tui tui, java.util.function.Supplier<String> healthAddress) {
        this.tui = tui;
        this.healthAddress = healthAddress;
    }

    private Thread startAuthTitleMonitor(InstanceName containerName) {
        var baseTitle = format("isx:%s", containerName);
        String healthAddr;
        try {
            healthAddr = healthAddress.get();
        } catch (Exception e) {
            return null;
        }
        var thread = new Thread(() -> {
            boolean wasError = false;
            while (!Thread.interrupted()) {
                try { Thread.sleep(Tui.PROXY_AUTH_CHECK_INTERVAL_MS); }
                catch (InterruptedException e) { break; }
                try {
                    var info = ProxyHealthCheck.fetchProxyInfo(healthAddr, 500);
                    boolean isError = info != null && info.hasAuthError();
                    if (Thread.currentThread().isInterrupted()) break;
                    if (isError && !wasError) {
                        BuildOutput.windowTitle(format("⚠ %s — %s", line(info.authRemediationHint()), baseTitle));
                    } else if (!isError && wasError) {
                        BuildOutput.windowTitle(baseTitle);
                    }
                    wasError = isError;
                } catch (Exception ignored) {}
            }
        }, "auth-title-monitor");
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    private ShellMenu shellMenu(String instanceName, io.hyperfoil.tools.jjq.value.JqValue instance,
                                IncusClient.ShellPrep prep) {
        return new ActionResolver(tui.incus, tui.toolDefLoader, tui.cdiTools, tui.imageDefs)
                .shellMenu(instanceName, instance, prep.templateName(), prep.workdir());
    }

    /**
     * Branch through {@link BranchFlow}, as {@code isx branch} does, so a TUI branch gets the same
     * account selection, proxy refresh, CA and identity repairs (#800). Only the inputs (the
     * modal's fields) and the shell that follows are the TUI's own.
     */
    void createBranchFromModal(InstanceName name) {
        var request = tui.branch.request(name.value());
        var source = request.source();

        BranchFlow.Preflight preflight;
        RuntimeSetup.RuntimeConfig prefetched;
        BranchFlow.Created branch = null;
        try {
            // Held through the branch's start, so a rebuild cannot swap the template away meanwhile (#1212).
            // The bound output: the TUI has released the terminal for the branch and the shell after it.
            // The shell draws over what the branch printed; the TUI's binding keeps its warnings in the log.
            try (var held = TemplateLock.reading(source, BuildOutput.bound())) {
                // The dialog's read of the source, as isx branch passes its own, unless a swap or an
                // event says the source changed since: then preflight reads it
                var known = tui.branchSourceIfCurrent(source);
                preflight = BranchFlow.preflight(tui.incus, request, tui.imageDefs, null, known, tui.branchBridge);
                try (var block = BuildOutput.branchHeader(name.shown(), InstanceName.of(source).shown())) {
                    branch = BranchFlow.createHoldingIntegrations(tui.incus, preflight);
                    prefetched = branch.runtime();
                    held.close();

                    // As isx branch --mcp-client does: the terminal is released, so the user sees what it found
                    if (preflight.request().grantsMcpClient()) {
                        McpClientGrant.reportScope(McpClientGrant.scope(preflight));
                        McpClientGrant.check(tui.incus, name);
                    }
                    block.success(format("%s ready", name));
                }
            }
            var shellPrep = prefetched.toShellPrep();
            var defaultCmd = new ActionResolver(tui.incus, tui.toolDefLoader, tui.cdiTools, preflight.defs())
                    .defaultCommandForBranch(preflight.template(), preflight.sourceInstance());
            if (defaultCmd != null) {
                shellPrep = shellPrep.withActionCommand(defaultCmd);
            }
            // From the instance read before its start, as isx branch does: no request of its own
            ZmxSocketForward.interactiveShell(tui.incus, name, "agentuser", shellPrep,
                    shellMenu(name.value(), prefetched.instance(), shellPrep));
        } finally {
            // After the shell, which does not wait for herdr, hc or Rex (#3376); the TUI's
            // binding keeps what they said in its log
            if (branch != null) branch.integrations().finish(BuildOutput.bound());
        }
    }

    /**
     * The repairs before a shell, through {@link InstancePrep#repairBeforeUse} as {@code isx shell}
     * makes them. Runs on the TUI's own screen, where printing would draw over it: a warning (a
     * mount dropped because its host directory is gone, #852; spoofing protection refused; an
     * unusable allocation lock) goes to the warning log, which the status line announces when
     * the shell returns to the TUI, and progress goes nowhere. It runs off the UI thread, before
     * the key's shell goes ahead (#3363).
     */
    void repairBeforeUse(InstanceName name, MachineType machineType) {
        InstancePrep.repairBeforeUse(tui.incus, name, machineType, new InstancePrep.Notices(tui.drawing,
                (title, detail) -> tui.setStatusMessage(title.text() + ": " + detail.text())));
    }

    void shellInto(ActionContext target) {
        shellInto(target, null, false, ShellSession.DEFAULT);
    }

    /** A login shell in {@code session} rather than the instance's default one (#2059). */
    void shellInto(ActionContext target, ShellSession session) {
        shellInto(target, null, false, session);
    }

    void shellInto(ActionContext target, String commandOverride, boolean commandOnly) {
        shellInto(target, commandOverride, commandOnly, ShellSession.DEFAULT);
    }

    /**
     * A shell running {@code commandOverride} instead of the login shell when not null; with
     * {@code commandOnly} outside the instance's tmux or zmx session, which would otherwise be
     * entered instead (a joined task's conversation, #1509).
     */
    private void shellInto(ActionContext target, String commandOverride, boolean commandOnly, ShellSession session) {
        // Begun here so it runs beside the preparation: the shell waits for the host's answer
        Terminfo.fromHost(System.getenv("TERM"));
        var name = target.name();
        var machineType = target.machineType();
        // Read after repairBeforeUse, so a VM it just reassigned is seen to owe its file
        var instance = tui.incus.instanceMetadata(name);
        var status = instance.path("status").asText("");
        // An empty status means any failed lookup, not just a missing instance, so confirm before
        // giving up: a daemon hiccup must not cancel a shell on an instance that's still there.
        if (status.isEmpty() && !tui.incus.exists(name)) {
            // Deleted between the TUI's check and now: report it back in the TUI (which reloads
            // on re-entry) instead of failing on a start or exec against a missing instance.
            tui.statusMessage = name + " no longer exists";
            return;
        }
        // Runs after the TUI has released the terminal, so the reconcile prints its own warnings,
        // and the TUI's binding keeps a copy in the log: a failed one would otherwise scroll away
        // under the shell.
        boolean wasStopped = "Stopped".equalsIgnoreCase(status);
        // Not waiting for herdr, hc or Rex (#3376): finished after the shell
        var integrations = InstancePrep.readyForShell(tui.incus, InstanceName.of(name), instance, machineType, BuildOutput.bound()).integrations();
        try {
            shellIntoReady(InstanceName.of(name), instance, status, wasStopped, commandOverride, commandOnly, session);
        } finally {
            integrations.finish(BuildOutput.bound());
        }
    }

    /** {@link #shellInto(ActionContext, String, boolean, ShellSession)} once the instance is ready for use. */
    private void shellIntoReady(InstanceName name, io.hyperfoil.tools.jjq.value.JqValue instance, String status, boolean wasStopped,
                                String commandOverride, boolean commandOnly, ShellSession session) {
        // A start changed its status, and a read that failed above holds nothing to prepare from
        if (wasStopped || status.isEmpty()) {
            instance = tui.incus.instanceMetadata(name.value());
        }
        checkGuiHealth(instance, name);
        BuildOutput.step(format("Connecting to %s", name));
        var titleMonitor = startAuthTitleMonitor(name);
        try {
            // The shell's config and the status bar's menu from the read above, made after any start
            var shell = new ActionResolver(tui.incus, tui.toolDefLoader, tui.cdiTools, tui.imageDefs)
                    .prepareShell(name.value(), instance);
            var prep = shell.prep();
            if (commandOverride != null) {
                prep = commandOnly ? prep.withCommandOnly(commandOverride) : prep.withActionCommand(commandOverride);
            } else {
                prep = prep.withSession(session);
            }
            ZmxSocketForward.interactiveShell(tui.incus, name, "agentuser", prep, shell.menu());
        } finally {
            if (titleMonitor != null) {
                titleMonitor.interrupt();
                // So no write of the shell's title lands after the TUI's
                try { titleMonitor.join(1000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }
        }
    }

    private void checkGuiHealth(io.hyperfoil.tools.jjq.value.JqValue instance, InstanceName name) {
        // The released terminal: the TUI's binding keeps the warning in its log
        GuiPassthrough.checkGuiHealth(instance, name, BuildOutput.bound());
    }
}
