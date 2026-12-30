#!/bin/bash
# Uninstall incus-spawn (isx) from the local system
#
#   --purge             also remove configuration and cache
#   --delete-instances  also remove the macOS VM's data disk: every instance,
#                       template and image (kept by default)
#   --binaries-only     remove only the binaries and a Homebrew override, e.g. to
#                       switch from a source build to Homebrew; keeps everything else
#   --yes               do not ask for confirmation
set -e

INSTALL_DIR="${INSTALL_DIR:-$HOME/.local/bin}"
BINARY_NAME="isx"
SERVICE_NAME="incus-spawn-proxy"

CONFIG_DIR="$HOME/.config/incus-spawn"
LEGACY_EDITOR="$CONFIG_DIR/vscode"
CACHE_DIR="$HOME/.cache/incus-spawn"
STATE_DIR="$HOME/.local/state/incus-spawn"
APPLIANCE_DIR="$HOME/.local/share/incus-spawn"
SYSTEMD_SERVICE="$HOME/.config/systemd/user/${SERVICE_NAME}.service"

# macOS launchd plist paths
LAUNCHD_VM_PLIST="$HOME/Library/LaunchAgents/dev.incusspawn.vm.plist"
LAUNCHD_PROXY_PLIST="$HOME/Library/LaunchAgents/dev.incusspawn.proxy.plist"

# The macOS VM's data disk, mounted at /var/lib/incus in the VM: the Incus
# database and storage pool, so every instance, template and image. Nothing
# else in the state directory is worth keeping, and nothing else is user data.
DATA_DISK="$STATE_DIR/data.img"

# Shell completion paths (installed manually via `isx completion --install`)
ZSH_COMPLETION="$HOME/.zsh/completions/_isx"
BASH_COMPLETION="$HOME/.local/share/bash-completion/completions/isx"
FISH_COMPLETION="$HOME/.config/fish/completions/isx.fish"

IS_MACOS=false
[[ "$(uname)" == "Darwin" ]] && IS_MACOS=true

PURGE=false
YES=false
DELETE_INSTANCES=false
BINARIES_ONLY=false
usage() { echo "Usage: $0 [--purge] [--delete-instances] [--binaries-only] [--yes]"; }
for arg in "$@"; do
    case "$arg" in
        -h|--help)          usage; sed -n '4,10s/^# \{0,1\}//p' "$0"; exit 0 ;;
        --purge)            PURGE=true ;;
        --yes)              YES=true ;;
        --delete-instances) DELETE_INSTANCES=true ;;
        --binaries-only)    BINARIES_ONLY=true ;;
        *) echo "Unknown option: $arg" >&2
           usage >&2
           exit 2 ;;
    esac
done
if $BINARIES_ONLY && { $PURGE || $DELETE_INSTANCES; }; then
    echo "--binaries-only keeps all data; it cannot be combined with --purge or --delete-instances." >&2
    exit 2
fi

# The VM is up when vm.pid names a live isx-vm process, vfkit for a VM isx 0.5.3 or earlier
# started and the Mac has not restarted since, or qemu; without a pid file, the launcher
# started with this state directory's control socket. Sets VM_PID and
# VM_NAME for any live process the pid file names, VM or not.
vm_running() {
    VM_PID="$(cat "$STATE_DIR/vm.pid" 2>/dev/null || true)"
    VM_NAME=""
    # An isx from before the launcher, left open, removes the pid file of a VM isx-vm runs; the
    # launcher is still found by the control socket it was started with, as isx finds it.
    if [ -z "$VM_PID" ] || ! kill -0 "$VM_PID" 2>/dev/null; then
        VM_PID="$(pgrep -f -- "--control $STATE_DIR/vm.control.sock" 2>/dev/null | head -n 1 || true)"
    fi
    [ -n "$VM_PID" ] && kill -0 "$VM_PID" 2>/dev/null || return 1
    VM_NAME="$(ps -p "$VM_PID" -o comm= 2>/dev/null || true)"
    case "$VM_NAME" in *isx-vm*|*vfkit*|*qemu*) return 0 ;; esac
    return 1
}

# Whether a process is the isx proxy, by the program it runs, in each way an install
# channel starts it: the native binary, install.sh's java -jar .../quarkus-run.jar, and
# JBang's java -classpath .../isx-proxy-runner.jar.
# -ww, since macOS's ps cuts a line at 79 columns when no terminal says otherwise.
is_proxy() {
    local program arguments
    program="$(ps -ww -p "$1" -o comm= 2>/dev/null)" || return 1
    case "${program##*/}" in
        isx-proxy*|incus-spawn-proxy-*) return 0 ;;
        java) ;;
        *) return 1 ;;
    esac
    arguments="$(ps -ww -p "$1" -o args= 2>/dev/null)" || return 1
    runs_proxy_jar "${arguments#*java }"
}

# Whether java, given these arguments, runs the proxy's jar. Only java's own options are
# read, never those of the program it runs, which may only name the jar.
runs_proxy_jar() {
    local rest="$1 " option entries
    while [ -n "$rest" ]; do
        option="${rest%% *}"
        rest="${rest#* }"
        case "$option" in
            # Up to .jar, not to the next space: ps does not quote a path that holds one
            -jar) is_proxy_jar "${rest%%.jar *}.jar"; return ;;
            -cp|-classpath|--class-path)
                entries="${rest%% *}:"
                while [ -n "$entries" ]; do
                    if is_proxy_jar "${entries%%:*}"; then return 0; fi
                    entries="${entries#*:}"
                done
                rest="${rest#* }" ;;
            --*=*) ;;
            # "--add-opens x" takes the next argument
            --*) case "$rest" in -*) ;; *) rest="${rest#* }" ;; esac ;;
            -*) ;;
            *) return 1 ;; # the main class
        esac
    done
    return 1
}

is_proxy_jar() {
    local application
    case "${1##*/}" in
        isx-proxy*.jar|incus-spawn-proxy-*.jar) return 0 ;;
        quarkus-run.jar) ;;
        *) return 1 ;;
    esac
    # Every Quarkus application has a quarkus-run.jar: the application jar beside it says which
    for application in "${1%/*}"/app/incus-spawn-proxy-*.jar; do
        if [ -e "$application" ]; then return 0; fi
    done
    return 1
}

# The isx being uninstalled, else whichever is on PATH.
find_isx() {
    if [ -x "$INSTALL_DIR/$BINARY_NAME" ]; then echo "$INSTALL_DIR/$BINARY_NAME"
    else command -v "$BINARY_NAME" 2>/dev/null; fi
}

# Run "$@" for at most $1 seconds (macOS ships no timeout(1)).
# A watchdog SIGKILLs it and everything it started, so a command that ignores
# SIGALRM cannot outlast the bound either; the exit status is the command's, or
# 124 when it ran out of time.
bounded() {
    perl -e '
        my $secs = shift;
        my $pid = fork() // exit 127;
        # In a process group of its own, so the watchdog also takes whatever it started
        if (!$pid) { setpgrp(0, 0); exec @ARGV or exit 127 }
        my $stop = sub { kill "KILL", -$pid; waitpid($pid, 0); exit shift };
        $SIG{ALRM} = sub { $stop->(124) };
        $SIG{INT} = $SIG{TERM} = sub { $stop->(130) };
        alarm $secs;
        waitpid($pid, 0);
        exit($? & 127 ? 128 + ($? & 127) : $? >> 8);
    ' "$@"
}

# How long to wait for isx to list what the data disk holds.
LIST_TIMEOUT="${ISX_UNINSTALL_LIST_TIMEOUT:-20}"

# Print what "$@" writes to stdout, run for at most $LIST_TIMEOUT seconds.
# Through a file, never a pipe: $(...) waits until every process holding the
# pipe has closed it, so a child isx left behind would outlast the bound.
bounded_output() {
    local out status=0
    out="$(mktemp)"
    bounded "$LIST_TIMEOUT" "$@" > "$out" 2>/dev/null </dev/null || status=$?
    [ "$status" -eq 0 ] && cat "$out"
    rm -f "$out"
    return "$status"
}

# What the data disk holds, e.g. "3 instance(s) and 2 built template(s)", or
# why it cannot tell: that needs the VM up and a working isx, and is bounded so
# a wedged VM cannot hang the uninstaller.
describe_data_disk() {
    local unknown="could not tell how many instances and templates" isx instances templates
    vm_running || { echo "$unknown: the VM is not running"; return; }
    isx="$(find_isx)" || { echo "$unknown: no isx to ask"; return; }
    if ! instances="$(bounded_output "$isx" list -q)" \
            || ! templates="$(bounded_output "$isx" templates list --format=plain)"; then
        echo "$unknown: isx could not list them"; return
    fi
    # A template's "built" is empty ("-") when isx could not ask Incus
    if printf '%s\n' "$templates" | awk -F'\t' 'NF && $5 == "-" { found = 1 } END { exit !found }'; then
        echo "$unknown: isx could not list them"; return
    fi
    instances="$(printf '%s\n' "$instances" | grep -c . || true)"
    templates="$(printf '%s\n' "$templates" | awk -F'\t' '$5 == "true"' | grep -c . || true)"
    echo "$instances instance(s) and $templates built template(s)"
}

# A Git checkout in the config directory is the person's own work, such as the templates
# 'isx init' offers to clone there, so --purge keeps it with the directories that lead to it
# (#2666), and the plan names each one before it asks (#2685).
# 'isx reset' and 'isx clean' keep configured search paths too, which a script cannot read.
is_git_checkout='test -e "$1/.git"'

# Each Git checkout below the config directory, one per line; none inside another is listed.
# On macOS the VM client config is removed whole, so a checkout in it is not kept.
config_checkouts() {
    [ -d "$CONFIG_DIR" ] || return 0
    find "$CONFIG_DIR" -mindepth 1 -name vscode -exec test {} = "$LEGACY_EDITOR" \; -prune -o -type d -exec sh -c "$is_git_checkout" _ {} \; -prune -print 2>/dev/null | sort \
        | while IFS= read -r checkout; do
            if $IS_MACOS; then
                case "$checkout" in "$CONFIG_DIR/vm"|"$CONFIG_DIR/vm/"*) continue ;; esac
            fi
            echo "$checkout"
        done
}

echo "incus-spawn uninstaller"
echo "======================="
echo ""

# The data disk (macOS only) is kept, or deleted with --delete-instances.
KEEP_DATA_DISK=false
DELETE_DATA_DISK=false
VM_STOPPED_UNCLEANLY=false
DATA_DISK_HOLDS=""
if [ -f "$DATA_DISK" ] && ! $BINARIES_ONLY; then
    if $DELETE_INSTANCES; then DELETE_DATA_DISK=true; else KEEP_DATA_DISK=true; fi
    DATA_DISK_HOLDS="$(describe_data_disk)"
fi

if $BINARIES_ONLY; then
    echo "This will remove only the binaries:"
    echo "  - Binaries:          $INSTALL_DIR/{$BINARY_NAME,isx-proxy,isx-vm,git-remote-isx}"
    echo "  - Homebrew override: (if install.sh made one; Homebrew's own link is put back when it counts the formula as linked, otherwise the command to link it is named)"
    echo ""
    echo "Kept: instances, templates, configuration, cache, state and services."
    echo "Services that start these binaries are pointed at the isx that remains on PATH."
else
    echo "This will remove:"
    echo "  - Binary:            $INSTALL_DIR/$BINARY_NAME"
    echo "  - Git remote helper: $INSTALL_DIR/git-remote-isx"
    if $KEEP_DATA_DISK; then
        echo "  - State:             $STATE_DIR/  (all but the data disk, see below)"
    else
        echo "  - State:             $STATE_DIR/"
    fi
    echo "  - Appliance:         $APPLIANCE_DIR/"
    if $IS_MACOS; then
        echo "  - VM:                stop running VM, remove its root disk and logs"
        echo "  - LaunchAgents:      VM and proxy services"
        echo "  - VM client config:  $CONFIG_DIR/vm/"
        echo "  - TCC permissions:   reset home folder and local network approvals"
    else
        echo "  - Systemd service:   $SYSTEMD_SERVICE"
    fi
    echo "  - Shell completions: (if installed)"
    if $DELETE_DATA_DISK; then
        echo "  - Data disk:         $DATA_DISK  (--delete-instances)"
        echo "                       EVERY instance, template and image: $DATA_DISK_HOLDS"
    fi
    if $PURGE; then
        echo "  - Cache:             $CACHE_DIR/  (--purge)"
        echo "  - Config:            $CONFIG_DIR/  (--purge)"
        if [ -d "$LEGACY_EDITOR" ]; then
            echo "Kept:                  $LEGACY_EDITOR (your VS Code profile)"
        fi
        KEPT_CHECKOUTS="$(config_checkouts)"
        if [ -n "$KEPT_CHECKOUTS" ]; then
            echo ""
            while IFS= read -r checkout; do echo "Kept:                  $checkout"; done <<< "$KEPT_CHECKOUTS"
            echo "  your Git checkouts in the configuration directory, uncommitted changes included;"
            echo "  delete them yourself if you no longer want them"
        fi
    else
        echo ""
        echo "Preserved:             $CONFIG_DIR/"
        echo "                       $CACHE_DIR/"
        echo "  (use --purge to also remove configuration and cache)"
    fi
    if $KEEP_DATA_DISK; then
        echo ""
        echo "Kept:                  $DATA_DISK"
        echo "  the VM's data disk, with every instance, template and image"
        echo "  ($DATA_DISK_HOLDS);"
        echo "  reinstalling isx picks them up again (use --delete-instances to remove it)"
    fi
    echo ""
    echo "To only switch install channel (e.g. a source build to Homebrew), use --binaries-only."
fi
echo ""

if ! $YES; then
    read -rp "Proceed? [y/N] " confirm
    case "$confirm" in
        [yY]|[yY][eE][sS]) ;;
        *) echo "Aborted."; exit 0 ;;
    esac
fi

# ── macOS: stop VM and remove launchd services ─────────────────────────────

if $IS_MACOS && ! $BINARIES_ONLY; then
    UID_VAL="$(id -u)"

    # Stop the VM first. A data disk that is kept should be shut down cleanly, so
    # 'isx vm stop' asks the guest first, through its agent, and waits for it to
    # power off. If it had to stop the launcher instead, --require-clean makes it exit
    # 4: that is every stop of an appliance or an isx from before #881. Signals
    # here are only the fallback. Either way the kept disk was cut off, and the
    # script says so.
    unclean_stop() {
        VM_STOPPED_UNCLEANLY=true
        echo "Warning: ${1:-the VM did not shut down cleanly; it was stopped with signals.}"
        echo "  The kept data disk may need filesystem recovery when the VM next boots."
    }
    if vm_running && $KEEP_DATA_DISK && ISX="$(find_isx)"; then
        STOP_STATUS=0
        bounded 60 "$ISX" vm stop --require-clean </dev/null || STOP_STATUS=$?
        if [ "$STOP_STATUS" -eq 2 ]; then
            # An isx from before --require-clean: it can stop the VM but not say how
            bounded 60 "$ISX" vm stop </dev/null || true
            if ! vm_running; then
                unclean_stop "this isx cannot say whether the VM shut down cleanly (before #881 it never did)."
            fi
        elif [ "$STOP_STATUS" -eq 4 ]; then
            unclean_stop
        fi
    fi
    if vm_running; then
        if $KEEP_DATA_DISK && ! $VM_STOPPED_UNCLEANLY; then unclean_stop; fi
        echo "Stopping VM (pid=$VM_PID, $VM_NAME)..."
        kill "$VM_PID" 2>/dev/null || true
        sleep 2
        kill -0 "$VM_PID" 2>/dev/null && kill -9 "$VM_PID" 2>/dev/null || true
    elif [ -n "$VM_NAME" ]; then
        echo "Warning: PID $VM_PID is not a VM process ($VM_NAME), skipping kill"
    fi

    # Stop and remove launchd services
    if [ -f "$LAUNCHD_PROXY_PLIST" ]; then
        echo "Stopping and removing proxy service..."
        launchctl bootout "gui/$UID_VAL" "$LAUNCHD_PROXY_PLIST" 2>/dev/null || true
        rm -f "$LAUNCHD_PROXY_PLIST"
    fi

    if [ -f "$LAUNCHD_VM_PLIST" ]; then
        echo "Stopping and removing VM service..."
        launchctl bootout "gui/$UID_VAL" "$LAUNCHD_VM_PLIST" 2>/dev/null || true
        rm -f "$LAUNCHD_VM_PLIST"
    fi

    # Stop a proxy still listening on the health port. Listeners only: without
    # -sTCP:LISTEN, lsof also names every client connected to port 18080 of any host.
    for pid in $(lsof -nP -t -iTCP:18080 -sTCP:LISTEN 2>/dev/null || true); do
        if is_proxy "$pid"; then
            echo "Stopping proxy (pid=$pid)..."
            kill "$pid" 2>/dev/null || true
        elif kill -0 "$pid" 2>/dev/null; then
            echo "Warning: did not stop process $pid, which listens on port 18080: it is not recognized as the isx proxy."
            echo "  See what it is with: ps -o user,pid,args -p $pid"
        fi
    done

    # Remove VM client config (certs, remote config)
    VM_CONFIG="$CONFIG_DIR/vm"
    if [ -d "$VM_CONFIG" ]; then
        echo "Removing VM client config ($VM_CONFIG/)..."
        rm -rf "$VM_CONFIG"
    fi

    # Reset TCC permissions so dialogs appear on next install.
    # Home folder access: tracked per TCC service category (not per-app for CLI tools).
    # Local network access: tracked in /Library/Preferences/com.apple.networkextension.plist
    # (requires sudo to modify directly, so we prompt the user if needed).
    echo "Resetting macOS permissions..."
    tccutil reset All dev.incusspawn.vm 2>/dev/null || true
    tccutil reset SystemPolicyAllFiles dev.incusspawn.vm 2>/dev/null || true
    tccutil reset SystemPolicyDocumentsFolder dev.incusspawn.vm 2>/dev/null || true
    tccutil reset SystemPolicyDesktopFolder dev.incusspawn.vm 2>/dev/null || true
    tccutil reset SystemPolicyDownloadsFolder dev.incusspawn.vm 2>/dev/null || true

    # Local network permissions are in a system plist (not TCC).
    # Removing the entries requires sudo.
    if grep -q "incus-spawn" /Library/Preferences/com.apple.networkextension.plist 2>/dev/null; then
        echo ""
        echo "Local network permissions require sudo to reset."
        echo "To reset manually, run:"
        echo "  sudo defaults delete /Library/Preferences/com.apple.networkextension"
        echo "  (this resets local network permissions for ALL apps)"
        echo ""
    fi
fi

# ── Linux: stop and remove systemd proxy service ──────────────────────────

if ! $IS_MACOS && ! $BINARIES_ONLY; then
    if systemctl --user is-active "$SERVICE_NAME" &>/dev/null; then
        echo "Stopping proxy service..."
        systemctl --user stop "$SERVICE_NAME"
    fi

    if [ -f "$SYSTEMD_SERVICE" ]; then
        echo "Disabling and removing proxy service..."
        systemctl --user disable "$SERVICE_NAME" 2>/dev/null || true
        rm -f "$SYSTEMD_SERVICE"
        systemctl --user daemon-reload
    fi
fi

# ── Remove the binary ─────────────────────────────────────────────────────

if [ -f "$INSTALL_DIR/$BINARY_NAME" ]; then
    echo "Removing $INSTALL_DIR/$BINARY_NAME..."
    rm -f "$INSTALL_DIR/$BINARY_NAME"
else
    echo "Binary not found at $INSTALL_DIR/$BINARY_NAME (skipping)"
fi

for f in isx-proxy isx-vm git-remote-isx; do
    if [ -f "$INSTALL_DIR/$f" ]; then
        echo "Removing $INSTALL_DIR/$f..."
        rm -f "$INSTALL_DIR/$f"
    fi
done

# ── Undo install.sh's Homebrew override ───────────────────────────────────
# install.sh before #1614 pointed the brew prefix bin entries at our build (a
# symlink into $INSTALL_DIR; still older installs left a real-file copy).
# Remove only our own override, and point each removed link back into the
# formula's keg when Homebrew counts it as linked, so `isx` resolves to the
# Homebrew-managed version again. Not `brew link`: it answers "Already linked"
# for such a keg, and --overwrite would replace links we did not make.
# Our own is a symlink to our binary or into this user's home (an earlier
# INSTALL_DIR), or a legacy copy when the formula is no longer installed.
# install.sh reverts its own links by the same rule: keep the two in sync.
BREW_FORMULA="incus-spawn"   # formula name differs from the binary name (isx)
# A brew that cannot name its prefix skips this part: the rest is still to be removed.
if command -v brew >/dev/null 2>&1 \
    && BREW_PREFIX="$(brew --prefix)" && BREW_BIN="$BREW_PREFIX/bin"; then
    if [ "$INSTALL_DIR" != "$BREW_BIN" ]; then
        # The linked keg, relative to the prefix's opt/ and so to its bin/ too.
        # The tap's incus-spawn-dev installs the same binaries, and the two conflict:
        # both may be installed with one unlinked, so the linked one is chosen.
        # One installed but unlinked gets no links back by hand: it may be unlinked on
        # purpose, or by a `brew upgrade` whose link step an old override made fail,
        # so the warning below names `brew link` and leaves the choice to the user.
        KEG=""
        for formula in incus-spawn incus-spawn-dev; do
            if [ -e "$BREW_PREFIX/var/homebrew/linked/$formula" ]; then
                BREW_FORMULA="$formula"
                KEG="$(readlink "$BREW_PREFIX/opt/$formula" || true)"
                break
            fi
        done
        # Installed at all: a dangling opt/ link counts, so a file that may be
        # Homebrew's is never taken for a legacy copy.
        # With none linked, the first one installed is the remedy a warning names.
        FORMULA_INSTALLED=false
        UNLINKED=""
        for formula in incus-spawn incus-spawn-dev; do
            if [ -L "$BREW_PREFIX/opt/$formula" ] || [ -e "$BREW_PREFIX/opt/$formula" ]; then
                FORMULA_INSTALLED=true
                [ -n "$KEG" ] || [ -n "$UNLINKED" ] || UNLINKED="$formula"
            fi
        done
        LINK_REMEDY=false
        # An empty or "/" HOME names nobody's home, so it makes no link our own.
        OWN_HOME="${HOME%/}"
        for f in "$BINARY_NAME" isx-proxy git-remote-isx; do
            target="$(readlink "$BREW_BIN/$f" 2>/dev/null || true)"
            # By name, or its directory by -ef as install.sh compares the file:
            # $INSTALL_DIR/$f is already removed above, but any spelling still counts.
            if [ -n "$target" ] && { [ "$target" = "$INSTALL_DIR/$f" ] \
                || { [ "${target##*/}" = "$f" ] && [ "${target%/*}" -ef "$INSTALL_DIR" ]; } \
                || { [ -n "$OWN_HOME" ] && [[ "$target" == "$OWN_HOME"/* && "$target" != "$BREW_PREFIX"/* ]]; }; }; then
                echo "Removing Homebrew override symlink: $BREW_BIN/$f"
                if ! rm -f "$BREW_BIN/$f"; then
                    echo "Warning: could not remove $BREW_BIN/$f; every user of this prefix still runs $target." >&2
                elif [ -n "$KEG" ] && [ -e "$BREW_PREFIX/opt/$BREW_FORMULA/bin/$f" ]; then
                    if ln -s "$KEG/bin/$f" "$BREW_BIN/$f"; then
                        echo "Restored Homebrew-managed $BREW_BIN/$f"
                    else
                        echo "Warning: could not restore $BREW_BIN/$f; run: brew unlink $BREW_FORMULA && brew link $BREW_FORMULA" >&2
                    fi
                elif $FORMULA_INSTALLED; then
                    # Without any formula, removing it is all an uninstall asks for.
                    echo "Warning: nothing replaces $BREW_BIN/$f: no linked Homebrew keg has it, so no user of this prefix has it there now." >&2
                    if [ -n "$UNLINKED" ] && [ -e "$BREW_PREFIX/opt/$UNLINKED/bin/$f" ]; then
                        LINK_REMEDY=true
                    fi
                fi
            elif [ -f "$BREW_BIN/$f" ] && [ ! -L "$BREW_BIN/$f" ] && ! $FORMULA_INSTALLED; then
                # Legacy real-file copy left by an older install.sh.
                echo "Removing Homebrew copy: $BREW_BIN/$f"
                rm -f "$BREW_BIN/$f" || echo "Warning: could not remove $BREW_BIN/$f." >&2
            fi
        done
        if $LINK_REMEDY; then
            echo "  $UNLINKED is installed but not linked; to link it, run: brew link $UNLINKED" >&2
            echo "  It stops at any link outside Homebrew still in its way; 'brew link --overwrite $UNLINKED' replaces those too, another user's included." >&2
        fi
    fi
elif command -v brew >/dev/null 2>&1; then
    echo "Warning: 'brew --prefix' failed, so Homebrew's bin directory was not checked for links to the removed isx." >&2
    echo "  Once brew works, run this uninstall again to remove any that an earlier install.sh made." >&2
fi

if $BINARIES_ONLY; then
    echo ""
    echo "isx binaries removed; instances, templates, configuration and state are untouched."
    # The macOS launch agents name the binaries by path. isx itself repairs only the
    # proxy's, and only once it sees a proxy of another version running; the VM agent
    # is left naming a file that is gone, and fails at the next login. 'isx proxy
    # install' writes both, but only for a service that is not loaded: on a loaded
    # one it rewrites the proxy's alone. Hence the stop first.
    services_stale() {
        grep -qsF "$INSTALL_DIR/" "$LAUNCHD_PROXY_PLIST" || grep -qsF "$INSTALL_DIR/" "$LAUNCHD_VM_PLIST"
    }
    REPAIR="isx proxy stop && isx proxy install"
    if command -v "$BINARY_NAME" >/dev/null 2>&1; then
        echo "isx now resolves to $(command -v "$BINARY_NAME")"
        if services_stale; then
            echo "Pointing the proxy and VM services at it ($REPAIR)..."
            bounded 60 "$BINARY_NAME" proxy stop </dev/null || true
            bounded 120 "$BINARY_NAME" proxy install </dev/null || true
            if services_stale; then
                echo "Warning: the services still start the removed binaries. Run: $REPAIR"
            fi
        fi
    else
        echo "No other isx is on PATH: install one, e.g. brew install Sanne/tap/incus-spawn"
        if services_stale; then
            echo "The proxy and VM services still start the removed binaries. Then run: $REPAIR"
        fi
    fi
    exit 0
fi

# ── Remove shell completions ──────────────────────────────────────────────

for f in "$ZSH_COMPLETION" "$BASH_COMPLETION" "$FISH_COMPLETION"; do
    if [ -f "$f" ]; then
        echo "Removing completion: $f"
        rm -f "$f"
    fi
done

# ── Remove state directory (VM disks, logs, app bundle) ───────────────────

if [ -d "$STATE_DIR" ]; then
    if $KEEP_DATA_DISK; then
        echo "Removing $STATE_DIR/ except the data disk..."
        find "$STATE_DIR" -mindepth 1 -maxdepth 1 ! -name data.img -exec rm -rf {} +
    else
        echo "Removing $STATE_DIR/..."
        rm -rf "$STATE_DIR"
    fi
fi

# ── Remove appliance artifacts (kernel, compressed disk) ──────────────────

if [ -d "$APPLIANCE_DIR" ]; then
    echo "Removing $APPLIANCE_DIR/..."
    rm -rf "$APPLIANCE_DIR"
fi

# ── Remove cache and config (only with --purge) ──────────────────────────

purge_config() {
    if [ ! -d "$LEGACY_EDITOR" ] && [ -z "$(find "$CONFIG_DIR" -mindepth 2 -name .git -print -quit 2>/dev/null)" ]; then
        rm -rf "$CONFIG_DIR"
        return
    fi
    find "$CONFIG_DIR" -mindepth 1 \
        \( -name vscode -exec test {} = "$LEGACY_EDITOR" \; -prune \) -o \( -type d -exec sh -c "$is_git_checkout" _ {} \; -prune -exec echo "Kept {}: a Git checkout." \; \) \
        -o \( ! -type d -exec rm -f {} + \)
    # Deepest first, and rmdir leaves a directory that still leads to a checkout
    find "$CONFIG_DIR" -mindepth 1 \( -name vscode -exec test {} = "$LEGACY_EDITOR" \; -prune \) -o \( -type d -exec sh -c "$is_git_checkout" _ {} \; -prune \) -o \( -type d -print \) \
        | sort -r | while IFS= read -r dir; do rmdir "$dir" 2>/dev/null || true; done
}

if $PURGE; then
    if [ -d "$CACHE_DIR" ]; then
        echo "Removing $CACHE_DIR/..."
        rm -rf "$CACHE_DIR"
    fi
    if [ -d "$CONFIG_DIR" ]; then
        echo "Removing $CONFIG_DIR/..."
        purge_config
    fi
fi

echo ""
echo "incus-spawn has been uninstalled."
if ! $PURGE; then
    [ -d "$CONFIG_DIR" ] && echo "Configuration preserved in $CONFIG_DIR/"
    [ -d "$CACHE_DIR" ]  && echo "Cache preserved in $CACHE_DIR/"
fi
if $KEEP_DATA_DISK; then
    echo "Data disk preserved in $DATA_DISK (every instance, template and image)"
    echo "  to delete it: rm $DATA_DISK"
    if $VM_STOPPED_UNCLEANLY; then
        echo "  The VM did not shut down cleanly: on the next boot the guest may need"
        echo "  to recover the disk, and the newest writes may be lost."
    fi
fi
if $IS_MACOS; then
    echo ""
    echo "To reinstall: brew install Sanne/tap/incus-spawn && isx init"
else
    echo ""
    echo "Note: Incus containers and images created by isx are still present."
    echo "Run 'incus list' to see them, and 'incus delete <name>' to remove them."
fi
