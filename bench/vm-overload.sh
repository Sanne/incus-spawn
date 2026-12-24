#!/usr/bin/env bash
# Overload the Mac's VM with instances that need more memory than it has, and time what a person
# needs to get out of it: Incus's listing, the VM's control agent, and isx on an overloading
# instance (#3564, appliance/DESIGN.md "The daemons' memory").
#
# Two containers hold more than the VM's RAM, though less than its RAM and swap, and keep touching
# it. Run it once on the released appliance and once on the one to compare.
#
# THIS STALLS THE VM, and the kernel may kill a process of any instance in it. Run it only on a VM
# whose instances you can lose.
#
# Usage:  bench/vm-overload.sh <template>
#
#   <template>    a built container template with awk, such as tpl-minimal
#   SECONDS_OVERLOADED  how long the listing and the agent are timed under the overload (default 60)
#   HOLD_MB       what the two containers hold together (default 130% of the VM's RAM)
#   INCUS_SOCKET, AGENT_SOCKET  default to isx's own on a Mac; no agent is timed when its socket is missing
#   ISX           the isx to time (default isx; empty to leave isx out)
#
# It deletes the containers it made (isx-overload-*).

set -euo pipefail

SRC="${1:-}"
[ -n "$SRC" ] || { sed -n '2,/^$/s/^# \{0,1\}//p' "$0" >&2; exit 2; }
HERE="$(cd "$(dirname "$0")" && pwd)"
RUN="${SECONDS_OVERLOADED:-60}"
STATE="$HOME/.local/state/incus-spawn"
export INCUS_SOCKET="${INCUS_SOCKET:-$STATE/vm.incus.sock}"
AGENT="${AGENT_SOCKET:-$STATE/vm.agent.sock}"
ISX="${ISX-isx}"
HOGS="isx-overload-a isx-overload-b"
NEW=isx-overload-new
WORKERS=3
WORK=$(mktemp -d)

for c in $HOGS $NEW; do
    if incus info "$c" < /dev/null > /dev/null 2>&1; then echo "ERROR: $c exists, from another run: delete it first" >&2; exit 1; fi
done

cleanup() {
    # shellcheck disable=SC2046 # one PID each
    kill $(jobs -p) 2> /dev/null || true
    for c in $HOGS $NEW; do
        incus info "$c" < /dev/null > /dev/null 2>&1 || continue
        incus delete -f "$c" < /dev/null > /dev/null 2>&1 || echo "WARNING: $c is left" >&2
    done
    rm -rf "$WORK"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

now() { perl -MTime::HiRes=time -e 'printf "%d", time * 1000'; }

# Times "$@" and appends the milliseconds to $1, or "failed" when it did not succeed.
sample() {
    local out="$1" began; shift
    began=$(now)
    if "$@" < /dev/null > /dev/null 2>&1; then echo $(($(now) - began)) >> "$out"; else echo failed >> "$out"; fi
}
listing() { curl -fsS --max-time 300 --unix-socket "$INCUS_SOCKET" 'http://incus/1.0/instances?recursion=2'; }
ping_agent() { [ "$("$HERE/../appliance/agent-call.pl" "$AGENT" ping 300)" = ok ]; }

# Samples both, side by side so that neither waits for the other, for $1 seconds.
watch_for() {
    local end=$(($(date +%s) + $1)) agent=""
    : > "$WORK/listing"; : > "$WORK/agent"
    if [ -S "$AGENT" ]; then
        while [ "$(date +%s)" -lt "$end" ]; do sample "$WORK/agent" ping_agent; sleep 0.5; done &
        agent=$!
    fi
    while [ "$(date +%s)" -lt "$end" ]; do sample "$WORK/listing" listing; sleep 0.5; done
    [ -z "$agent" ] || wait "$agent"
}
report() {
    local what
    for what in listing agent; do
        [ -s "$WORK/$what" ] || continue
        # No sample may have been answered, which must not end the script (pipefail).
        { grep -v failed "$WORK/$what" || true; } | sort -n | awk -v label="$1 $what" -v failed="$(grep -c failed "$WORK/$what" || true)" '
            { t[NR] = $1 }
            END { printf "%-20s  %5d answered  median %6d ms  max %6d ms  %d failed\n", label, NR, t[int((NR + 1) / 2)], t[NR], failed }'
    done
}

for c in $HOGS; do
    if [ -n "$ISX" ]; then "$ISX" branch "$c" --from "$SRC" --no-start < /dev/null > /dev/null; else incus copy --instance-only "$SRC" "$c" < /dev/null; fi
    incus start "$c" < /dev/null
done
# lxcfs shows a container its own limit in /proc/meminfo, so take the VM's RAM from its zones.
RAM_MB=$(incus exec isx-overload-a -- awk '/managed/ {p += $2} END {printf "%d", p / 256}' /proc/zoneinfo < /dev/null)
HOLD_MB="${HOLD_MB:-$((RAM_MB * 130 / 100))}"
EACH_MB=$((HOLD_MB / (2 * WORKERS)))
echo "VM with $RAM_MB MB of RAM; 2 containers x $WORKERS processes x $EACH_MB MB; $RUN s overloaded"

watch_for 5
report "at rest"

# Fills an array to $EACH_MB (about 1 KB an element), then rewrites random elements for good.
HOG='BEGIN {
    srand(); s = sprintf("%900s", "x")
    for (i = 0; i < n; i++) a[i] = s i
    while (1) { k = int(rand() * n); a[k] = substr(a[k], 2) "y" }
}'
for c in $HOGS; do
    for _ in $(seq $WORKERS); do
        incus exec "$c" -- awk -v n=$((EACH_MB * 1000)) "$HOG" < /dev/null > /dev/null 2>&1 &
    done
done
watch_for "$RUN"
report "overloaded"
echo "hogs still running: $(jobs -r | grep -c 'incus exec' || true) of $((2 * WORKERS)) (the kernel killed the others)"

if [ -n "$ISX" ]; then
    timed() { : > "$WORK/one"; sample "$WORK/one" "$@"; printf '%-52s  %s ms\n' "${*/$ISX/isx}" "$(cat "$WORK/one")"; }
    timed "$ISX" branch $NEW --from "$SRC" --no-start
    timed "$ISX" exec isx-overload-a -- true
    timed "$ISX" stop isx-overload-a
fi
