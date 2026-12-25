#!/bin/bash
# scripts/check-native-binary.sh — Verify a built Linux native isx CLI binary in a foreign
# environment (different HOME, USER, /etc/passwd pw_dir, and working directory from the build host).
#
# Catches three classes of native-image regressions that tests on the build machine miss:
#   1. Baked build-machine paths: runs the copied binary inside a private mount namespace with a
#      synthetic /etc/passwd whose home is a throwaway directory, proving that runtime user.home
#      resolution (getpwuid on Linux) reads the foreign home and zero syscalls touch the builder's
#      HOME or CWD.
#   2. Short-lived fast-path & os.name regressions: asserts `--help` triggers no getcwd(), uname(),
#      /etc/passwd read, or config.yaml read, and asserts none of the checked commands call uname().
#   3. Escape codes in captured output: asserts `--help` holds none when piped, nor on a terminal
#      under NO_COLOR, whose value must be read at run time rather than when the image was built,
#      and that a piped usage error, which aesh prints itself, holds none under FORCE_COLOR.
#
# Usage:
#   scripts/check-native-binary.sh <path-to-isx-binary> [builder-home] [builder-cwd]
set -euo pipefail

if [ $# -lt 1 ] || [ $# -gt 3 ]; then
    echo "Usage: $0 <path-to-isx-binary> [builder-home] [builder-cwd]" >&2
    exit 2
fi

BINARY="$1"
BUILDER_HOME="${2:-$HOME}"
BUILDER_CWD="${3:-$(pwd)}"
BUILDER_HOME="${BUILDER_HOME%/}"
BUILDER_CWD="${BUILDER_CWD%/}"

[ -x "$BINARY" ] || { echo "Error: binary is not executable: $BINARY" >&2; exit 2; }

# Resolved once to an absolute path: each command runs under env -i with a minimal PATH,
# where a strace outside /usr/bin and /bin would not be found.
HAVE_STRACE=0
STRACE=""
if STRACE=$(type -P strace) && [ -n "$STRACE" ]; then
    # A relative PATH entry yields a relative path, which the commands' own working directory would break.
    case "$STRACE" in /*) ;; *) STRACE="$PWD/$STRACE" ;; esac
    HAVE_STRACE=1
elif [ "${REQUIRE_STRACE:-0}" = "1" ]; then
    echo "Error: REQUIRE_STRACE=1 but strace is not on PATH" >&2
    exit 1
else
    echo "Warning: strace not found; running functional foreign-HOME checks only (set REQUIRE_STRACE=1 to fail)" >&2
fi

# Choose how to mount a synthetic /etc/passwd in a private mount namespace without touching the host:
#   - userns: unprivileged `unshare -Urm` (Fedora/Debian/Arch)
#   - sudo:   `sudo -n unshare -m` + `setpriv` (Ubuntu 24.04+ with AppArmor userns restriction)
#   - none:   no mount namespace available (only possible when foreign /etc/passwd is skipped)
NS_MODE="none"
if [ "${FORCE_NS_MODE:-}" = "sudo" ]; then
    NS_MODE="sudo"
elif command -v unshare >/dev/null 2>&1 && unshare -Urm true 2>/dev/null; then
    NS_MODE="userns"
elif command -v unshare >/dev/null 2>&1 && command -v setpriv >/dev/null 2>&1 \
        && sudo -n unshare -m true 2>/dev/null; then
    NS_MODE="sudo"
elif [ "${REQUIRE_STRACE:-0}" = "1" ]; then
    echo "Error: neither unprivileged 'unshare -Urm' nor 'sudo -n unshare -m' is available to isolate /etc/passwd" >&2
    exit 1
else
    echo "Warning: cannot isolate /etc/passwd via unshare; skipping foreign-passwd home override" >&2
fi

# Without a namespace the binary reads its home from the real /etc/passwd entry. When that is
# BUILDER_HOME (a developer building as themselves), a trace naming it proves nothing, so only
# then is the builder HOME check skipped; a different builder home (/root in the builder
# container) is still checked.
SKIP_BUILDER_HOME=0
if [ "$NS_MODE" = "none" ]; then
    PASSWD_HOME=$(getent passwd "$(id -u)" 2>/dev/null | cut -d: -f6 || true)
    if [ "${PASSWD_HOME%/}" = "$BUILDER_HOME" ]; then
        SKIP_BUILDER_HOME=1
        echo "Warning: builder HOME ($BUILDER_HOME) is this user's own home; skipping the builder HOME check" >&2
    fi
fi

WORK=$(mktemp -d /tmp/isx-foreign-check.XXXXXX)
cleanup() {
    if [ "$NS_MODE" = "sudo" ]; then
        sudo -n rm -rf "$WORK" 2>/dev/null || rm -rf "$WORK"
    else
        rm -rf "$WORK"
    fi
}
trap cleanup EXIT

chmod 0755 "$WORK"
mkdir -p "$WORK/bin" "$WORK/home/.config/incus-spawn/images" "$WORK/cwd" "$WORK/traces" "$WORK/out"
cp "$BINARY" "$WORK/bin/isx"
chmod 0755 "$WORK/bin/isx"

# Seed a user template in the foreign HOME to prove runtime resolution reads the foreign HOME
# rather than anything baked from the build host.
cat > "$WORK/home/.config/incus-spawn/images/foreign-smoke.yaml" <<'YAML'
name: tpl-foreign-smoke
parent: tpl-minimal
description: Foreign HOME smoke check
YAML

# Synthetic /etc/passwd for the private mount namespace: maps the inner UID to isxforeign
# with pw_dir=$WORK/home so Java/GraalVM getpwuid(getuid()) resolves user.home to $WORK/home.
if [ "$NS_MODE" = "userns" ]; then
    printf 'isxforeign:x:0:0:Foreign Check:%s/home:/bin/sh\n' "$WORK" > "$WORK/passwd"
elif [ "$NS_MODE" = "sudo" ]; then
    printf 'isxforeign:x:65534:65534:Foreign Check:%s/home:/bin/sh\n' "$WORK" > "$WORK/passwd"
    chmod -R a+rX "$WORK"
    sudo -n chown -R 65534:65534 "$WORK/home" "$WORK/cwd" "$WORK/traces"
fi

failures=0
fail() {
    echo "FAIL: $*" >&2
    failures=$((failures + 1))
}

check_no_builder_paths() {
    local label="$1" trace="$2"
    if [ "$SKIP_BUILDER_HOME" -eq 0 ] && [ -n "$BUILDER_HOME" ] && [ "$BUILDER_HOME" != "/" ]; then
        if grep -F -- "$BUILDER_HOME" "$trace" >/dev/null; then
            fail "$label touched builder HOME ($BUILDER_HOME):"
            grep -F -- "$BUILDER_HOME" "$trace" | head -n 10 | sed 's/^/  /' >&2
        fi
    fi
    if [ -n "$BUILDER_CWD" ] && [ "$BUILDER_CWD" != "/" ] && [ "$BUILDER_CWD" != "$BUILDER_HOME" ]; then
        if grep -F -- "$BUILDER_CWD" "$trace" >/dev/null; then
            fail "$label touched builder CWD ($BUILDER_CWD):"
            grep -F -- "$BUILDER_CWD" "$trace" | head -n 10 | sed 's/^/  /' >&2
        fi
    fi
}

check_no_uname() {
    local label="$1" trace="$2"
    if grep -E '(^|[[:space:]])uname\(' "$trace" >/dev/null; then
        fail "$label called uname() (os.name should be baked at build time):"
        grep -E '(^|[[:space:]])uname\(' "$trace" | head -n 5 | sed 's/^/  /' >&2
    fi
}

run_traced() {
    local trace="$1" out="$2"
    shift 2
    local cmd=()
    if [ "$HAVE_STRACE" -eq 1 ]; then
        cmd=("$STRACE" -f -e trace=file,uname,getcwd -o "$trace" "$WORK/bin/isx" "$@")
    else
        cmd=("$WORK/bin/isx" "$@")
    fi

    # ISX_GROUP_CONTINUED=1 disables GroupContinuation's setuid `sg incus-admin` re-exec, which
    # cannot elevate groups under ptrace/strace on hosts where an Incus socket exists.
    local env_cmd=(env -i HOME="$WORK/home" USER="isxforeign" PATH="/usr/bin:/bin" ISX_GROUP_CONTINUED=1 "${cmd[@]}")

    case "$NS_MODE" in
        userns)
            unshare -Urm sh -eu -c '
                mount --bind "$1" /etc/passwd
                cd "$2"
                shift 2
                exec "$@"
            ' _ "$WORK/passwd" "$WORK/cwd" "${env_cmd[@]}" >"$out" 2>&1
            ;;
        sudo)
            sudo -n unshare -m sh -eu -c '
                mount --bind "$1" /etc/passwd
                cd "$2"
                shift 2
                exec setpriv --reuid=65534 --regid=65534 --clear-groups "$@"
            ' _ "$WORK/passwd" "$WORK/cwd" "${env_cmd[@]}" >"$out" 2>&1
            ;;
        none)
            (cd "$WORK/cwd" && "${env_cmd[@]}" >"$out" 2>&1)
            ;;
    esac
}

ESC=$'\033'
check_no_escapes() {
    local label="$1" out="$2"
    if grep -F -- "$ESC" "$out" >/dev/null; then
        fail "$label printed escape codes:"
        grep -F -- "$ESC" "$out" | head -n 5 | cat -v | sed 's/^/  /' >&2
    fi
}

# 1. Fast-path command: --help (LazyHelp, bypasses Aesh, zero host probes)
trace="$WORK/traces/help.log"
out="$WORK/out/help.out"
if ! run_traced "$trace" "$out" --help; then
    fail "isx --help exited non-zero"
    cat "$out" >&2
else
    check_no_escapes "isx --help, piped," "$out"
    if [ "$HAVE_STRACE" -eq 1 ]; then
        check_no_builder_paths "isx --help" "$trace"
        check_no_uname "isx --help" "$trace"
        if grep -E '(^|[[:space:]])getcwd\(' "$trace" >/dev/null; then
            fail "isx --help called getcwd():"
            grep -E '(^|[[:space:]])getcwd\(' "$trace" | head -n 5 | sed 's/^/  /' >&2
        fi
        if grep -F '/etc/passwd' "$trace" >/dev/null; then
            fail "isx --help read /etc/passwd (getpwuid):"
            grep -F '/etc/passwd' "$trace" | head -n 5 | sed 's/^/  /' >&2
        fi
        if grep -F 'config.yaml' "$trace" >/dev/null; then
            fail "isx --help accessed config.yaml on the fast path:"
            grep -F 'config.yaml' "$trace" | head -n 5 | sed 's/^/  /' >&2
        fi
    fi
    echo "ok   isx --help (zero builder paths, zero getcwd/uname/passwd/config)"
fi

# On a terminal of its own, which script(1) gives it, --help is coloured unless NO_COLOR is set.
# The coloured run shows that isx saw a terminal, so the other one is NO_COLOR's doing.
help_on_terminal() {
    env -i HOME="$WORK/home" PATH="/usr/bin:/bin" TERM=xterm-256color "$@" \
        script -qec "$WORK/bin/isx --help" /dev/null </dev/null >"$out" 2>&1
}
if command -v script >/dev/null 2>&1; then
    out="$WORK/out/help-terminal.out"
    if ! help_on_terminal; then
        fail "isx --help on a terminal exited non-zero"
        cat "$out" >&2
    elif ! grep -F -- "$ESC" "$out" >/dev/null; then
        fail "isx --help on a terminal printed no colour, so the NO_COLOR check proves nothing"
    fi
    out="$WORK/out/help-no-color.out"
    if ! help_on_terminal NO_COLOR=1; then
        fail "NO_COLOR=1 isx --help on a terminal exited non-zero"
        cat "$out" >&2
    else
        check_no_escapes "NO_COLOR=1 isx --help, on a terminal," "$out"
    fi
    echo "ok   isx --help (colour on a terminal only, none under NO_COLOR)"
elif [ "${REQUIRE_STRACE:-0}" = "1" ]; then
    fail "script(1) is not on PATH, so --help under NO_COLOR on a terminal was not checked"
else
    echo "Warning: script(1) not found; skipping the NO_COLOR check on a terminal" >&2
fi

# aesh prints a usage error itself, on stderr, and FORCE_COLOR would colour it: isx's own rule holds
out="$WORK/out/usage-error.out"
if env -i HOME="$WORK/home" PATH="/usr/bin:/bin" ISX_GROUP_CONTINUED=1 FORCE_COLOR=1 \
        "$WORK/bin/isx" list --no-such-option </dev/null >"$out" 2>&1; then
    fail "isx list --no-such-option exited zero"
elif ! grep -F -- "Usage:" "$out" >/dev/null; then
    fail "isx list --no-such-option printed no usage, so its colour was not checked:"
    cat "$out" >&2
else
    check_no_escapes "FORCE_COLOR=1 isx list --no-such-option, piped," "$out"
    echo "ok   isx list --no-such-option (no colour when piped)"
fi

# 2. Version command: --version (zero builder paths, zero uname, zero config.yaml)
trace="$WORK/traces/version.log"
out="$WORK/out/version.out"
if ! run_traced "$trace" "$out" --version; then
    fail "isx --version exited non-zero"
    cat "$out" >&2
else
    if [ "$HAVE_STRACE" -eq 1 ]; then
        check_no_builder_paths "isx --version" "$trace"
        check_no_uname "isx --version" "$trace"
        if grep -F 'config.yaml' "$trace" >/dev/null; then
            fail "isx --version accessed config.yaml:"
            grep -F 'config.yaml' "$trace" | head -n 5 | sed 's/^/  /' >&2
        fi
    fi
    echo "ok   isx --version (zero builder paths, zero uname/config)"
fi

# 3. Host-state-reading commands: templates list and tools list
trace="$WORK/traces/templates.log"
out="$WORK/out/templates.out"
if ! run_traced "$trace" "$out" templates list; then
    fail "isx templates list exited non-zero"
    cat "$out" >&2
else
    if [ "$NS_MODE" != "none" ] && ! grep -F 'tpl-foreign-smoke' "$out" >/dev/null; then
        fail "isx templates list did not load template from foreign HOME ($WORK/home):"
        cat "$out" >&2
    fi
    if [ "$HAVE_STRACE" -eq 1 ]; then
        check_no_builder_paths "isx templates list" "$trace"
        check_no_uname "isx templates list" "$trace"
    fi
    echo "ok   isx templates list (foreign HOME resolved via $NS_MODE, zero builder paths)"
fi

trace="$WORK/traces/tools.log"
out="$WORK/out/tools.out"
if ! run_traced "$trace" "$out" tools list; then
    fail "isx tools list exited non-zero"
    cat "$out" >&2
else
    if [ "$HAVE_STRACE" -eq 1 ]; then
        check_no_builder_paths "isx tools list" "$trace"
        check_no_uname "isx tools list" "$trace"
    fi
    echo "ok   isx tools list (zero builder paths, zero uname)"
fi

if [ "$failures" -ne 0 ]; then
    echo "$failures check(s) failed" >&2
    exit 1
fi
