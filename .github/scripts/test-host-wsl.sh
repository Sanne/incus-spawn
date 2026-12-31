#!/bin/bash
# What only WSL needs of the host-wsl jobs: isx in a WSL2 distribution of a Windows runner, as a
# person on Windows installs it. The phases a Linux host shares are test-host-distro.sh's, which
# the job runs directly, one per wsl.exe session; this script sets the distribution up for them
# and tests what a Linux host never does: WSL stops a distribution whose last session ended, and
# starts it again at the next command.
#
#   test-host-wsl.sh setup          # as root, from the checkout: the user, the scripts, isx
#   test-host-wsl.sh before-stop    # a running instance, and a mark that a stop removes
#   test-host-wsl.sh after-restart  # in the first session after 'wsl --terminate'
#   test-host-wsl.sh logs           # what a failed job needs to be read

set -euo pipefail

HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
TEST_USER=tester
# In /run, which a distribution that was stopped starts without
MARKER=/run/isx-host-wsl-running

# The image is left as its publisher ships it, wsl.conf included: only what the test itself runs
# is installed, so isx init meets the packages a new distribution has.
setup() {
    if command -v apt-get >/dev/null; then
        export DEBIAN_FRONTEND=noninteractive
        apt-get update -qq
        apt-get install -y -qq sudo curl python3
    else
        # shellcheck source=SCRIPTDIR/net-retry.sh
        source .github/scripts/net-retry.sh
        retry_download_outage dnf install -y -q sudo curl python3
    fi
    id "$TEST_USER" >/dev/null 2>&1 || useradd -m -s /bin/bash "$TEST_USER"
    echo "$TEST_USER ALL=(ALL) NOPASSWD:ALL" > "/etc/sudoers.d/$TEST_USER"
    chmod 440 "/etc/sudoers.d/$TEST_USER"
    # Every script, so one that sources another finds it
    install -d -o "$TEST_USER" -g "$TEST_USER" "/home/$TEST_USER/isx-test"
    install -o "$TEST_USER" -g "$TEST_USER" -m 644 .github/scripts/*.sh bench/isxbench.py "/home/$TEST_USER/isx-test/"
    install -m 755 native-cli/incus-spawn-*-runner /usr/local/bin/isx
    install -m 755 native-proxy/incus-spawn-proxy-*-runner /usr/local/bin/isx-proxy
    echo "=== wsl.conf as the image ships it ==="
    cat /etc/wsl.conf 2>/dev/null || echo "(none)"
    isx --version
}

# test-host-distro.sh's checks, without running a phase of it
load_checks() {
    # shellcheck source=SCRIPTDIR/test-host-distro.sh
    source "$HERE/test-host-distro.sh"
    # Its phases' instance is destroyed by now; this one is the restart test's own
    INSTANCE=host-wsl
}

before_stop() {
    load_checks
    echo "=== An instance for WSL to stop under ==="
    isx branch "$INSTANCE" --from tpl-minimal
    check "it runs" status_is "$INSTANCE" RUNNING
    sudo touch "$MARKER"
    finish
}

stopped_in_between() { [ ! -e "$MARKER" ]; }

# Up to a minute for what the distribution's boot starts
within_a_minute() {
    for _ in $(seq 1 60); do
        "$@" && return 0
        sleep 1
    done
    return 1
}

# Nothing started it: the unit is enabled and the user lingers, which isx proxy install set up.
# proxy_healthy waits by itself, so it is asked once.
proxy_comes_back() {
    within_a_minute systemctl --user is-active --quiet incus-spawn-proxy && proxy_healthy
}

# Incus restores what ran when it stopped. Asked before isx start, which would hide that it did not.
instance_comes_back() {
    within_a_minute status_is "$INSTANCE" RUNNING && return 0
    echo "  $INSTANCE is $(incus list "^$INSTANCE\$" -c s -f csv)"
    return 1
}

after_restart() {
    load_checks
    echo "=== After WSL stopped the distribution and started it again ==="
    check "the distribution was stopped" stopped_in_between
    check "the instance came back by itself" instance_comes_back
    check "the proxy service came back by itself" proxy_comes_back
    isx start "$INSTANCE"
    check "isx start leaves the instance running" status_is "$INSTANCE" RUNNING
    check "isx shell reaches a prompt" to_prompt isx shell "$INSTANCE"
    check "it reaches the internet through NAT" reaches_internet "$INSTANCE"
    check "isx doctor finds nothing failing" isx doctor
    isx destroy "$INSTANCE" --skip-confirmation
    check "isx destroy removes it" gone "$INSTANCE"
    finish
}

logs() {
    set +e
    echo "=== Kernel and distribution ==="; uname -r; grep -E '^(PRETTY_NAME|VERSION_ID)=' /etc/os-release
    echo "=== systemd ==="; systemctl is-system-running; systemctl --failed --no-pager | head -20
    echo "=== Memory and disk ==="; free -m; df -h /
    command -v incus >/dev/null || return 0
    echo "=== Incus ==="; incus version; incus storage list; incus network list; incus list
    echo "=== Build failure reports ==="; tail -n 120 ~/.local/state/incus-spawn/build-failures/*.log
    echo "=== Firewall ==="; sudo nft list ruleset | head -150
    echo "=== Proxy log ==="; tail -100 ~/.local/state/incus-spawn/proxy.log
    echo "=== Incus logs ==="; bash "$HERE/dump-incus-logs.sh"
    echo "=== Journal ==="; sudo journalctl -b --no-pager -n 200
}

phase=${1:-}
case "$phase" in
    setup)         setup ;;
    before-stop)   before_stop ;;
    after-restart) after_restart ;;
    logs)          logs 2>&1 ;;
    *)             echo "usage: $0 setup|before-stop|after-restart|logs" >&2; exit 2 ;;
esac
