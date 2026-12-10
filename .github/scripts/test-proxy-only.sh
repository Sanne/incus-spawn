#!/bin/bash
# Integration test: a --proxy-only branch reaches the isx proxy and nothing else, however it is
# started, and the restriction lives on the host (#1137).
#
# It is an Incus network ACL on the instance's NIC, installed in the host's nftables by Incus at
# every start. FakeIncusDaemon proves isx asks for it; only a real Incus shows that the ACL lets the
# proxy through, drops the rest, and is there again after a start isx did not make (#1311). The
# branches come from tpl-minimal, whose image has no iptables at all (#1312): nothing in the guest
# takes part.
#
# Requires:
#   - tpl-minimal and tpl-test-vm (or PROXY_ONLY_VM_TEMPLATE, below) already built
#   - isx and incus on PATH, and the proxy running
#
# Usage:
#   sg incus-admin -c "bash .github/scripts/test-proxy-only.sh"
#
# PROXY_ONLY_VM_TEMPLATE names the VM template (default tpl-test-vm); empty skips the VM, for a
# host without nested virtualization. PROXY_ONLY_PROBE_URL is what proves the proxy answers
# (default the native job's echo server); any intercepted domain does.

set -euo pipefail

HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
# Every exec goes through guest_exec: Incus can fail to attach to a guest that just started (#2084)
source "$HERE/guest-exec.sh"

STARTED=test-proxy-only
UNSTARTED=test-proxy-only-nostart
VM=test-proxy-only-vm
FULL=test-proxy-only-full
VM_TEMPLATE=${PROXY_ONLY_VM_TEMPLATE-tpl-test-vm}
PROBE_URL=${PROXY_ONLY_PROBE_URL:-https://echo.incus-spawn.test/}

TESTS=0
FAIL=0

check() {
    local desc="$1"; shift
    TESTS=$((TESTS + 1))
    if "$@"; then
        printf '  \033[32mPASS\033[0m  %s\n' "$desc"
    else
        printf '  \033[31mFAIL\033[0m  %s\n' "$desc"
        FAIL=$((FAIL + 1))
    fi
}

# The bridge NIC, whatever its name, as isx finds it
nic() {
    incus query "/1.0/instances/$1" \
        | jq -r '[.expanded_devices[] | select(.type == "nic" and .network == "incusbr0")][0]["security.acls"] // ""'
}

restricted_on_host() { [ "$(nic "$1")" = isx-proxy-only ]; }
not_restricted() { [ -z "$(nic "$1")" ]; }

# incus restart or incus stop, bounded: a guest whose shutdown hangs fails in three minutes, not
# Incus's ten, and first shows why (#3103).
# The exit trap deletes the instance, so a later failure dump cannot see it.
# Three minutes outlasts systemd's default 90 s stop timeout of one unit, so a single stop job systemd
# ends by itself still passes; units that time out one after another can still exceed it.
# What each source shows: the jobs systemd still waits on and the guest's processes, when the guest
# still answers, then Incus's view of the instance, liblxc's log and the guest's console with
# systemd's shutdown messages.
# Each source is bounded too, so the dump adds at most about a minute and a half, and a source that
# failed or hit its bound says so with its exit status (124 for the bound).
# Usage: shutdown_or_dump restart|stop <instance>
shutdown_or_dump() {
    local action=$1; shift
    incus "$action" --timeout 180 "$1" && return 0
    echo "=== $1 did not $action; what it shows ===" >&2
    # The guest first: it goes on shutting down after Incus gave up, and may soon not answer
    echo "--- systemctl list-jobs in $1 ---" >&2
    timeout 20 bash "$HERE/guest-exec.sh" "$1" -- systemctl list-jobs --no-pager >&2 || echo "    (exit $?)" >&2
    echo "--- processes in $1 ---" >&2
    timeout 20 bash "$HERE/guest-exec.sh" "$1" -- ps -eo pid,stat,wchan:24,args >&2 || echo "    (exit $?)" >&2
    echo "--- incus info $1 ---" >&2
    timeout 15 incus info "$1" >&2 || echo "    (exit $?)" >&2
    echo "--- incus info --show-log $1 (liblxc) ---" >&2
    timeout 15 incus info --show-log "$1" 2>&1 | tail -100 >&2 || echo "    (exit $?)" >&2
    echo "--- incus console --show-log $1 (the guest's console) ---" >&2
    timeout 15 incus console --show-log "$1" 2>&1 | tail -200 >&2 || echo "    (exit $?)" >&2
    return 1
}

# A few tries: a branch that just took the address of one deleted moments before can wait on the
# bridge's neighbour entry for the old one. A positive check may retry; the no-egress checks never do.
reaches_internet() {
    for _ in 1 2 3; do
        guest_exec "$1" -- curl -s -m 10 -o /dev/null http://1.1.1.1/ && return 0
        sleep 5
    done
    return 1
}

# curl ran in the guest and could not connect: a no-egress check passes on that alone, never on
# Incus failing to run it (exec exits 1 when Incus cannot reach the instance, 255 when it could not run
# the command there) or on a guest without curl (127).
curl_fails_in_guest() {
    local rc=0
    guest_exec "$@" || rc=$?
    case $rc in
        # Could not resolve, could not connect, timed out, TLS failed, bad interface, connection reset
        6|7|28|35|45|56) return 0 ;;
        *) echo "    curl in $1 exited $rc, which is not a connection refused or dropped" >&2; return 1 ;;
    esac
}

# Root in the guest takes another address on the bridge and tries from it. The ACL is on the
# host side of the NIC, whatever address a packet carries, and spoofing protection drops it too.
no_egress_from_another_address() {
    local spare
    spare=$(guest_exec "$1" -- ip -4 -o addr show eth0 | awk '{print $4}' | sed -E 's#\.[0-9]+/#.250/#')
    # Within check, a failing command does not stop the function: without the address there is no test
    [ -n "$spare" ] && guest_exec "$1" -- ip addr add "$spare" dev eth0 || return 1
    curl_fails_in_guest "$1" -- curl -s -m 5 -o /dev/null --interface "${spare%/*}" http://1.1.1.1/
}

# Any HTTP answer is the proxy's: an intercepted domain resolves to the gateway, and a 401 for
# the missing credential still proves the connection got through.
# Right after a restart the guest's address is configured before its resolver and the bridge's
# neighbour entry for it are settled (#2234), so a positive check waits up to 30 s for the first
# answer, like reaches_internet. Only this check waits: the no-egress checks never retry.
reaches_proxy() {
    local code deadline=$((SECONDS + 30))
    while :; do
        code=$(guest_exec "$1" -- curl -s -m 5 -o /dev/null -w '%{http_code}' "$PROBE_URL" || true)
        [ -n "$code" ] && [ "$code" != 000 ] && return 0
        [ "$SECONDS" -ge "$deadline" ] && return 1
        sleep 2
    done
}
resolves() { guest_exec "$1" -- getent hosts example.com >/dev/null; }
no_direct_ipv4() { curl_fails_in_guest "$1" -- curl -s -m 5 -o /dev/null http://1.1.1.1/; }
no_direct_https() { curl_fails_in_guest "$1" -- curl -s -m 5 -o /dev/null https://example.com/; }
no_direct_ipv6() { curl_fails_in_guest "$1" -- curl -6 -s -m 5 -o /dev/null 'http://[2606:4700:4700::1111]/'; }

wait_for_ipv4() {
    guest_exec "$1" -- bash -c '
        systemctl start systemd-networkd 2>/dev/null
        for i in $(seq 1 30); do
            ip -4 -o addr show scope global | grep -q inet && exit 0
            sleep 0.5
        done
        exit 1'
}

wait_for_agent() {
    for _ in $(seq 1 90); do
        guest_exec "$1" -- true 2>/dev/null && return 0
        sleep 1
    done
    return 1
}

restricted() {
    check "$2: the proxy answers" reaches_proxy "$1"
    check "$2: DNS resolves" resolves "$1"
    check "$2: no direct IPv4 egress" no_direct_ipv4 "$1"
    check "$2: no direct HTTPS to a domain the proxy does not intercept" no_direct_https "$1"
    check "$2: no direct IPv6 egress" no_direct_ipv6 "$1"
}

cleanup() { incus delete -f "$STARTED" "$UNSTARTED" "$VM" "$FULL" >/dev/null 2>&1 || true; }
trap cleanup EXIT

# NIC ACLs need Incus's nftables firewall driver; under xtables isx refuses --proxy-only
incus info | grep -E '^ *firewall:' || true

echo "=== A proxy-only branch of an image without iptables ==="
isx branch "$STARTED" --from tpl-minimal --proxy-only
check "its NIC carries the host ACL" restricted_on_host "$STARTED"
guest_exec "$STARTED" -- sh -c '! command -v iptables' && echo "  (no iptables in the guest)"
wait_for_ipv4 "$STARTED"
restricted "$STARTED" "after isx branch"

check "after isx branch: root in the guest gains nothing from another address" no_egress_from_another_address "$STARTED"

echo "=== After a restart isx did not make (#1311) ==="
shutdown_or_dump restart "$STARTED"
wait_for_ipv4 "$STARTED"
restricted "$STARTED" "after incus restart"

echo "=== A --no-start branch, first started by Incus ==="
isx branch "$UNSTARTED" --from tpl-minimal --proxy-only --no-start
check "its NIC carries the host ACL before any start" restricted_on_host "$UNSTARTED"
incus start "$UNSTARTED"
wait_for_ipv4 "$UNSTARTED"
restricted "$UNSTARTED" "after incus start"
incus delete -f "$UNSTARTED"

echo "=== A branch with full network of a proxy-only instance ==="
shutdown_or_dump stop "$STARTED"
isx branch "$FULL" --from "$STARTED"
check "its NIC carries no ACL" not_restricted "$FULL"
wait_for_ipv4 "$FULL"
check "it reaches the internet" reaches_internet "$FULL"
incus delete -f "$FULL"

if [ -n "$VM_TEMPLATE" ]; then
    echo "=== A VM ==="
    isx branch "$VM" --from "$VM_TEMPLATE" --proxy-only
    check "its NIC carries the host ACL" restricted_on_host "$VM"
    check "its agent answers" wait_for_agent "$VM"
    restricted "$VM" "VM"
fi

echo
echo "$((TESTS - FAIL))/$TESTS passed"
[ "$FAIL" -eq 0 ]
