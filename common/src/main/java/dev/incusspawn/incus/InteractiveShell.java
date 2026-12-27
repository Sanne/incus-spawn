package dev.incusspawn.incus;

import static dev.incusspawn.util.TerminalText.format;
import static dev.incusspawn.util.TerminalText.line;
import static dev.incusspawn.util.TerminalText.number;

import dev.incusspawn.incus.IncusClient.ShellPrep;
import dev.incusspawn.ssh.SshKeyManager;
import dev.incusspawn.tool.ShellMenu;
import dev.incusspawn.util.BuildOutput;
import dev.incusspawn.util.Subprocess;
import dev.incusspawn.util.TerminalStreams;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * The interactive shell into an instance: the PTY session and its reconnects, the host terminal's
 * title, tmux window and terminfo. Split out of {@link IncusClient}, whose
 * {@code interactiveShell} methods open it.
 */
final class InteractiveShell {

    private static final int MAX_RECONNECT_ATTEMPTS = 10;

    private final IncusClient incus;

    InteractiveShell(IncusClient incus) {
        this.incus = incus;
    }

    private static final java.util.regex.Pattern SIMPLE_COMMAND =
            java.util.regex.Pattern.compile("^[a-zA-Z0-9_./ -]+$");

    static String zmxCommand(String shellCommand) {
        if (SIMPLE_COMMAND.matcher(shellCommand).matches()) {
            return shellCommand;
        }
        var escaped = shellCommand.replace("'", "'\\''");
        return "bash -c '" + escaped + "'";
    }

    /**
     * Runs the session, and returns the entry of the bar's menu the person left it through, or
     * null when it ended any other way.
     */
    public ShellStatusBar.Leave interactiveShell(String container, String user, ShellPrep prep, ShellMenu menu) {
        if (!IncusClient.hasTerminal()) throw new NoTerminalForShellException(container);
        return session(container, user, prep, menu, System.getenv("TMUX") != null, System.getenv("TERM"));
    }

    /** What a session with a bridge subnet conflict shows in the host tmux's {@code status-right}. */
    private static final String SUBNET_WARNING = "#[bg=yellow,fg=black,bold] ⚠ Bridge subnet conflict — run 'isx init' #[default]";

    /** The host tmux's values from before the session, put back when it ends; null for one not read. */
    private record TmuxSaved(String windowName, String statusRight) {}

    /**
     * The session on the terminal {@link #interactiveShell} checked is there; a seam for tests,
     * which pass {@code inTmux} so a test run in tmux does not rename its window, and the host's
     * {@code term} that a guest without its terminfo is given. The title and the
     * reconnect notice go through the bound output, whose terminal writes the title only on a
     * terminal; the status bar draws on the terminal's own stdout, which the guest is handed.
     */
    ShellStatusBar.Leave session(String container, String user, ShellPrep prep, ShellMenu menu, boolean inTmux, String term) {
        var title = "isx:" + container;
        BuildOutput.pushWindowTitle(line(title));

        // The host tmux's forks run beside opening the shell. The old values are read before the
        // PTY opens, since a guest prompt may name the window; the writes are not waited for until
        // the session ends
        Executor beside = task -> Thread.ofVirtual().name("isx-host-tmux").start(task);
        var tmuxRead = inTmux ? CompletableFuture.supplyAsync(() -> new TmuxSaved(
                hostExecCapture("tmux", "display-message", "-p", "#W"),
                prep.subnetDiagnostic() != null ? hostExecCapture("tmux", "show-option", "-v", "status-right") : null),
                beside) : null;
        // Each is set only when the old one was read (an unset status-right reads empty), so the
        // finally below can put it back
        var tmuxSet = inTmux ? tmuxRead.thenApplyAsync(old -> {
            if (old.windowName() != null) hostExecQuiet("tmux", "rename-window", title);
            if (old.statusRight() != null) hostExecQuiet("tmux", "set-option", "status-right", SUBNET_WARNING);
            return old;
        }, beside) : null;

        try {
            // Inside the try, so a failed propagation still restores the title and tmux window
            if (!prep.terminfoHandled()) {
                propagateTerminfo(container, prep.instanceId(), term);
            }

            var homeDir = "/home/" + user;
            var targetCwd = prep.workdir() != null ? prep.workdir() : homeDir;

            // Built once: each reconnect runs the same script, so a new session's key stays the same
            var innerScript = innerScript(prep, inTmux, newSessionKey());

            // Wrap in su -l so the session goes through PAM, which calls
            // initgroups() (activating supplementary groups like incus-admin)
            // and starts the systemd user instance (needed by rootless podman).
            // -P (--pty) makes su allocate its own PTY with a proper setsid +
            // TIOCSCTTY, giving the inner bash a controlling terminal — without
            // it, tcgetpgrp() returns -1 and bash prints "cannot set terminal
            // process group / no job control in this shell".
            // su -l does cd $HOME, so we prepend cd to restore targetCwd.
            var script = "cd " + Container.shellQuote(targetCwd) + " && "
                    + IncusClient.LOGIN_PATH_PREFIX + innerScript;
            var shellArgs = List.of("su", "-l", "-P", user, "-c", script);

            var env = Map.of("HOME", homeDir);

            var statusBar = statusBar(container, term, menu);
            if (statusBar != null) {
                statusBar.setLeave(leave(prep, inTmux));
                // Only the host's tmux can split the terminal the session is in
                if (inTmux) statusBar.offerSecondShell(secondShell(container, System.getenv("TMUX_PANE")));
            }

            var clearScreen = clearsScreen(prep, inTmux);
            if (inTmux) tmuxRead.join();
            reconnecting(statusBar, () -> {
                var size = IncusApi.terminalSize();
                return incus.http().execPty(container, shellArgs, 0, 0, null, env, size[0], size[1], statusBar, clearScreen);
            }, InteractiveShell::pause, () -> System.nanoTime() / 1_000_000);
            var left = statusBar != null ? statusBar.leftThrough() : null;
            // The guest's last line may be unfinished: what the caller says next starts its own
            if (left != null) TerminalStreams.out().println();
            return left;
        } finally {
            // A second shell split from this one (ShellMenu.SPLIT_KEY) read this session's title
            // and warning as the old values: it puts back nothing, or ending after this one would
            // leave them on the window for good
            if (inTmux) {
                var saved = tmuxSet.join();
                if (saved.windowName() != null && !saved.windowName().equals(title)) {
                    hostExecQuiet("tmux", "rename-window", saved.windowName());
                }
                if (saved.statusRight() != null && !SUBNET_WARNING.equals(saved.statusRight())) {
                    if (saved.statusRight().isEmpty()) {
                        hostExecQuiet("tmux", "set-option", "-u", "status-right");
                    } else {
                        hostExecQuiet("tmux", "set-option", "status-right", saved.statusRight());
                    }
                }
            }
            BuildOutput.popWindowTitle();
        }
    }

    /**
     * The session's status bar, or null on a terminal that does not take its scroll region and
     * cursor moves: a blank or {@code dumb} {@code TERM}, which gets no screen clear either.
     */
    static ShellStatusBar statusBar(String container, String term, ShellMenu menu) {
        if (!IncusApi.canClearScreen(term)) return null;
        var statusBar = new ShellStatusBar(container, TerminalStreams.out());
        statusBar.setMenuActions(menu.actions(), menu.context());
        return statusBar;
    }

    /**
     * The bar's second shell: a split of the host's tmux {@code pane}, running the isx a Host
     * block runs ({@link SshKeyManager#isxPath()}), resolved when the person asks for it.
     */
    static Supplier<String> secondShell(String container, String pane) {
        return () -> TmuxSplit.run(TmuxSplit.command(SshKeyManager.isxPath(), container, pane));
    }

    /**
     * What leaving through the bar's menu does to this session, from what {@link #innerScript}
     * will run: Detach where the shell or the command is in a zmx or tmux session, Disconnect
     * where it is not. The script only learns in the guest whether the multiplexer is there, so
     * whatever isx cannot tell from here is a Disconnect: a session asked for by name counts as
     * kept only on an instance whose zmx or tmux auto-attaches, and one a person started by hand
     * in a plain shell is not seen. Saying Detach for a shell that then ends would lose work;
     * saying Disconnect for one that stays loses nothing.
     */
    static ShellStatusBar.Leave leave(ShellPrep prep, boolean inTmux) {
        var kind = prep.session().kind();
        boolean kept;
        if (kind == ShellSession.Kind.NONE) {
            kept = false;
        } else if (prep.shellCommand() != null) {
            // A command runs in zmx alone, never in tmux
            kept = prep.autoAttachZmx();
        } else if (kind == ShellSession.Kind.DEFAULT) {
            kept = (prep.autoAttachTmux() || prep.autoAttachZmx()) && !inTmux;
        } else {
            kept = prep.autoAttachTmux() || prep.autoAttachZmx();
        }
        return kept ? ShellStatusBar.Leave.DETACH : ShellStatusBar.Leave.DISCONNECT;
    }

    /**
     * Whether the session clears the visible terminal before the guest draws (#2569).
     * Actions such as Claude Code render inline from the cursor's row, so without zmx or a status
     * bar to clear the screen first, {@code isx branch}'s own output stays above them in the top
     * half of the display. A shell that zmx attaches starts on a clean screen too, since zmx's
     * attach erases it; isx clears it first so what the branch printed is in the scrollback
     * rather than erased (#3319). Other shells keep the output above their prompt, as before.
     */
    static boolean clearsScreen(ShellPrep prep, boolean inTmux) {
        return prep.shellCommand() != null || attachesZmx(prep, inTmux);
    }

    /**
     * Whether the login shell is entered in zmx, as {@link #innerScript} decides. Only a build whose
     * zmx auto-attaches is known to have it: elsewhere tmux or a plain shell may follow, which keep
     * the screen.
     */
    private static boolean attachesZmx(ShellPrep prep, boolean inTmux) {
        if (!prep.autoAttachZmx() || prep.autoAttachTmux()) return false;
        return switch (prep.session().kind()) {
            case NONE -> false;
            case NAMED, NEW -> true;
            case DEFAULT -> !inTmux;
        };
    }

    /**
     * What the login runs: an action's command, the default {@code isx} session of the
     * multiplexer that auto-attaches, or the session {@link ShellPrep#session()} names (#2059).
     * A session asked for by name or as new is entered even when the host terminal is in tmux,
     * where the default one is skipped: the user asked for it. Its multiplexer is the one that
     * auto-attaches, else zmx, else tmux, whichever the guest has; with neither the shell is a
     * plain login shell, which is independent already.
     */
    static String innerScript(ShellPrep prep, boolean inTmux, String key) {
        var session = prep.session();
        if (prep.shellCommand() != null) {
            // A template's shell command runs in the session asked for, or in none with --no-attach
            var inZmx = switch (session.kind()) {
                case DEFAULT -> prep.autoAttachZmx();
                case NAMED, NEW -> true;
                case NONE -> false;
            };
            var command = underJobControl(prep.shellCommand());
            if (!inZmx) return command;
            return "if command -v zmx >/dev/null 2>&1; then "
                    + zmxAttach(session, zmxCommand(command), key)
                    + "; fi; " + command;
        }
        switch (session.kind()) {
            case NONE -> {
                return "exec bash --login";
            }
            case NAMED, NEW -> {
                var zmx = "if command -v zmx >/dev/null 2>&1; then " + zmxAttach(session, "bash --login", key) + "; fi; ";
                var tmux = "if command -v tmux >/dev/null 2>&1; then " + tmuxSession(session, key) + "; fi; ";
                return (prep.autoAttachTmux() ? tmux + zmx : zmx + tmux) + "exec bash --login";
            }
            case DEFAULT -> { }
        }
        if (prep.autoAttachTmux() && !inTmux) {
            return "if command -v tmux >/dev/null 2>&1; then "
                    + TMUX_TERM + "exec tmux new-session -A -s isx; fi; exec bash --login";
        }
        if (prep.autoAttachZmx() && !inTmux) {
            return "if command -v zmx >/dev/null 2>&1; then "
                    + "exec zmx attach isx bash --login; fi; exec bash --login";
        }
        return "exec bash --login";
    }

    /**
     * {@code command} as the first job of an interactive bash (#2333). Ctrl+Z then stops it at
     * that shell's prompt and {@code fg} resumes it, as in any terminal. Run directly under
     * {@code su -c} or zmx, its process group has no job-control shell above it, so the kernel
     * discards the stop: Claude Code has already handed the terminal back and waits for a
     * {@code SIGCONT} that never comes, and the session is lost. The session ends when the
     * command succeeds, and stays in the shell when it fails or was suspended. The command
     * travels in a variable, so no quoting of it can break the constant rcfile. The rcfile is a
     * quoted here-document, not a here-string: the login shell that reads this need not be bash
     * (dash refuses {@code <<<} as a syntax error, and runs nothing).
     */
    static String underJobControl(String command) {
        return "ISX_ACTION=" + Container.shellQuote(command)
                + " exec bash --rcfile /dev/fd/3 -i 3<<'ISX_RC'\n" + ACTION_RC + "\nISX_RC\n";
    }

    /**
     * Job control is on only once the startup files have run, so {@code set -m} turns it on first.
     * The command gets the login's exported variables, as before; a function or alias a profile
     * script defined without exporting it does not reach it, since the shell is a new one.
     * {@code ~/.bashrc} is read only for the prompt that follows, so starting it costs nothing more.
     * The shell exits only when no job is stopped: a command such as {@code claude; echo bye} goes
     * on after Ctrl+Z and succeeds, and leaving then would hang up the suspended job.
     */
    private static final String ACTION_RC = "exec 3<&-; __isx_action=$ISX_ACTION; unset ISX_ACTION; set -m; "
            + "eval \"$__isx_action\" && [ -z \"$(jobs -s)\" ] && exit; unset __isx_action; "
            + "[ -f ~/.bashrc ] && . ~/.bashrc";

    /** tmux refuses a {@code TERM} the guest has no terminfo for. */
    private static final String TMUX_TERM = "infocmp \"$TERM\" >/dev/null 2>&1 || export TERM=xterm-256color; ";

    /**
     * What names one shell's new session across its reconnects: hex digits only. Not a secret, and
     * no {@code Random} is held in a field, which the native image would bake in.
     */
    static String newSessionKey() {
        return Long.toHexString(java.util.concurrent.ThreadLocalRandom.current().nextLong() | Long.MIN_VALUE);
    }

    /**
     * {@code $n}: the session number this shell chose, read back on a reconnect so it re-enters the
     * session it was in rather than a fresh one; else the first from 2 that {@code taken} (a test
     * on {@code $n}) does not hold, kept under {@code key} in the guest's runtime directory.
     */
    private static String firstFree(String taken, String key) {
        return "f=\"${XDG_RUNTIME_DIR:-/tmp}/isx-session-" + key + "\"; n=; "
                + "[ -r \"$f\" ] && read -r n < \"$f\"; "
                + "if [ -z \"$n\" ]; then n=2; while " + taken + "; do n=$((n+1)); done; "
                + "echo \"$n\" > \"$f\"; fi; ";
    }

    /**
     * {@code command} in {@code session} of zmx: the default {@code isx}, a named or a new one. A
     * name is {@link ShellSession#NAME}, so needs no quoting.
     */
    private static String zmxAttach(ShellSession session, String command, String key) {
        return switch (session.kind()) {
            case NAMED -> "exec zmx attach " + session.name() + " " + command;
            case NEW -> firstFree("zmx list --short 2>/dev/null | grep -qxF \"$n\"", key)
                    + "exec zmx attach \"$n\" " + command;
            case DEFAULT, NONE -> "exec zmx attach isx " + command;
        };
    }

    /** {@code session}, a named or new one, entered in tmux; {@code =} matches a session name exactly. */
    private static String tmuxSession(ShellSession session, String key) {
        if (session.kind() == ShellSession.Kind.NAMED) {
            return TMUX_TERM + "exec tmux new-session -A -s " + session.name();
        }
        return firstFree("tmux has-session -t \"=$n\" 2>/dev/null", key)
                + TMUX_TERM + "exec tmux new-session -A -s \"$n\"";
    }

    /** One connection to the guest's PTY: true when it was lost after the session ran, false when the session ended. */
    @FunctionalInterface
    interface Connection {
        boolean run();
    }

    /** The wait before a reconnect: false when it was interrupted, which ends the shell. */
    @FunctionalInterface
    interface Pause {
        boolean sleep(long millis);
    }

    /** The longest wait between reconnects; a session that stayed up longer was a working shell. */
    static final long LONGEST_WAIT_MS = 10_000;

    /**
     * Run {@code connection} until its session ends, reconnecting after a lost connection.
     * A connection that fails to come back, or comes back and drops again before
     * {@link #LONGEST_WAIT_MS}, is retried with a growing wait, up to
     * {@link #MAX_RECONNECT_ATTEMPTS} times. A session that stayed up longer and then dropped is
     * a loss of its own, which starts the count again. Each loss is one warning, which a TUI
     * shell's log keeps; a retry is a note, so a flaky link does not fill the log with copies of
     * one event. {@code clock} is in milliseconds. Once no reconnect follows, however that came
     * about, {@code statusBar} (null for none) puts the terminal back; before a reconnect it must
     * not, since the program may still run, and draws on as if nothing happened.
     * A signal that ends isx runs no {@code finally}, during a connection or in the wait between
     * two, where the terminal takes Ctrl-C again: a shutdown hook covers both.
     */
    static void reconnecting(ShellStatusBar statusBar, Connection connection, Pause pause, LongSupplier clock) {
        if (statusBar == null) {
            untilOver(connection, pause, clock);
            return;
        }
        // A connection may still be up, whose own hook runs beside this one in no set order
        var hook = new Thread(statusBar::sessionOver);
        Runtime.getRuntime().addShutdownHook(hook);
        try {
            untilOver(connection, pause, clock);
        } finally {
            statusBar.sessionOver();
            try {
                Runtime.getRuntime().removeShutdownHook(hook);
            } catch (IllegalStateException ignored) {
                // isx is ending already, and the hook runs
            }
        }
    }

    private static void untilOver(Connection connection, Pause pause, LongSupplier clock) {
        int attempt = 0;
        while (true) {
            long started = clock.getAsLong();
            try {
                if (!connection.run()) return;
                if (clock.getAsLong() - started >= LONGEST_WAIT_MS) attempt = 0;
            } catch (IncusException e) {
                if (!hasIOExceptionCause(e) || attempt >= MAX_RECONNECT_ATTEMPTS) throw e;
            }
            if (attempt >= MAX_RECONNECT_ATTEMPTS) {
                throw new IncusException("The shell's connection dropped again each time it came back");
            }
            if (attempt == 0) {
                // The guest's last line may be unfinished: start the notice on a line of its own
                TerminalStreams.out().println();
                BuildOutput.warn("The connection to the instance dropped. Reconnecting.");
            } else {
                BuildOutput.note(format("Reconnecting, attempt %s of %s", number(attempt + 1), number(MAX_RECONNECT_ATTEMPTS)));
            }
            if (!pause.sleep(Math.min(1000L << attempt, LONGEST_WAIT_MS))) return;
            attempt++;
        }
    }

    private static boolean pause(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    private static boolean hasIOExceptionCause(Throwable t) {
        while (t != null) {
            if (t instanceof java.io.IOException) return true;
            t = t.getCause();
        }
        return false;
    }

    /** How long a host command whose answer is read may take: tmux and infocmp answer at once. */
    private static final java.time.Duration CAPTURE_LIMIT = java.time.Duration.ofSeconds(5);
    /** The most of its stdout kept: a terminfo description is a few KiB. */
    private static final int CAPTURE_OUTPUT = 64 * 1024;
    /** The most of its stderr kept, which is never read: a warning of a line or two. */
    private static final int CAPTURE_ERRORS = 4 * 1024;

    /**
     * What a short host command printed on stdout, stripped, or null when it failed, did not end in
     * time or printed too much. An interrupt that came before it does not stop it, as for
     * {@link #hostExecQuiet}: otherwise the window name read before a rename would be missing, and the
     * rename never undone. The flag is set again after.
     */
    private static String hostExecCapture(String... command) {
        boolean interrupted = Thread.interrupted();
        try {
            return capture(command);
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /**
     * What a short host command printed on stdout, stripped, or null when it failed, did not end in
     * time, printed too much or was interrupted. Stderr is left out: a warning {@code infocmp -x}
     * prints there is not terminfo source, and the guest's {@code tic} would read it as such.
     */
    static String capture(String... command) {
        return Subprocess.command(List.of(command)).timeout(CAPTURE_LIMIT).noInput().capture(CAPTURE_OUTPUT, CAPTURE_ERRORS)
                .run() instanceof Subprocess.Outcome.Exited e
                && e.code() == 0 && e.out().stdoutBytes() <= CAPTURE_OUTPUT ? e.out().stdout().forParsing().strip() : null;
    }

    /** How long a host command run for its effect alone may take: tmux answers at once. */
    private static final java.time.Duration QUIET_LIMIT = java.time.Duration.ofSeconds(5);

    /**
     * Runs a short host command for its effect alone: best-effort, and nothing of its output is read.
     * An interrupt that came before it does not stop it, so a session's {@code finally} still puts
     * tmux's window name and status bar back; the flag is set again after.
     */
    private static void hostExecQuiet(String... command) {
        boolean interrupted = Thread.interrupted();
        try {
            Subprocess.command(List.of(command)).timeout(QUIET_LIMIT).noInput().discard().run();
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    /**
     * Terminfo names guaranteed to exist in Fedora's {@code ncurses-base}, which every isx guest
     * image carries; skipping {@code infocmp} for these avoids a guest exec on {@code isx shell}
     * and a host fork + {@code tic} on {@code isx branch}.
     */
    public static final java.util.Set<String> STOCK_TERMS = java.util.Set.of(
            "xterm", "xterm-256color", "screen", "screen-256color",
            "tmux", "tmux-256color", "vt100", "vt220", "linux", "dumb", "ansi");

    public static boolean isStockTerm(String term) {
        return term != null && STOCK_TERMS.contains(term);
    }

    /**
     * How long the guest command of {@link #propagateTerminfo} may take before it is killed and
     * the shell goes on without the entry: root in the guest can block what it runs.
     * {@code infocmp} and {@code tic} each read or write one small file.
     */
    static final java.time.Duration TERMINFO_LIMIT = java.time.Duration.ofSeconds(10);
    /** What is kept of the output of the guest's {@code tic}, which is not read; {@code infocmp}'s is discarded there. */
    private static final int TERMINFO_OUTPUT_BYTES = 64 * 1024;

    private void propagateTerminfo(String container, String instanceId, String term) {
        propagateTerminfo(incus, container, instanceId, term);
    }

    static void propagateTerminfo(IncusClient incus, String container, String term) {
        propagateTerminfo(incus, container, null, term);
    }

    /**
     * Install the host's terminfo entry for {@code term} in the guest when it lacks one. Best
     * effort: a guest command that fails, runs past {@link #TERMINFO_LIMIT} or prints too much
     * leaves the guest without it, and the shell opens all the same. An exec Incus cannot run at
     * all, such as one to a VM whose agent is down, still throws: the shell could not open either.
     *
     * <p>An instance this process already saw hold the entry, or that the host has none to give,
     * is not asked again: in the TUI only its first shell pays for the check (#3381).
     *
     * @param instanceId the instance's {@code volatile.uuid}, or null to check it every time
     */
    static void propagateTerminfo(IncusClient incus, String container, String instanceId, String term) {
        propagateTerminfo(incus, container, instanceId, term, null);
    }

    /** @param read how the host is read the first time, or null for its {@code infocmp} */
    static void propagateTerminfo(IncusClient incus, String container, String instanceId, String term,
                                  java.util.function.Function<String, Terminfo.HostAnswer> read) {
        if (term == null || term.isEmpty() || isStockTerm(term)) return;
        if (Terminfo.known(instanceId, term)) return;
        // Read the host first (often already started beside instance prep): when the host has no
        // entry to give, there is nothing to install and no guest exec is needed.
        var host = (read == null ? Terminfo.answer(term) : Terminfo.answer(term, read)).join();
        // infocmp said the host has none: no later shell can give it one either. A read that
        // failed is not an answer, and the next shell asks again
        if (host instanceof Terminfo.NoEntry) {
            Terminfo.remember(instanceId, term);
            return;
        }
        String terminfo = host.source();
        if (terminfo == null) return;
        try {
            var script = "infocmp " + Container.shellQuote(term) + " >/dev/null 2>&1 || "
                    + Container.heredoc("tic -x -", terminfo);
            var installed = GuestExec.in(incus, container).within(TERMINFO_LIMIT)
                    .root("sh", "-c", script).capture(TERMINFO_OUTPUT_BYTES);
            if (installed instanceof GuestExec.Outcome.Exited done && done.success()) {
                Terminfo.remember(instanceId, term);
            }
        } catch (ExecOutputTooLargeException guestHeldIt) {
            // It printed more than isx reads: its shell works without the entry
        }
    }
}
