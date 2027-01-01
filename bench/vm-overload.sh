#!/usr/bin/env bash
# Overload the Mac's VM with instances that need more memory than it has, and time what a person
# needs to get out of it: Incus's listing, the VM's control agent, and isx on an overloading
# instance (#3564, appliance/DESIGN.md "The daemons' memory").
#
# Two containers hold about twice the VM's RAM, though less than its RAM and swap, and keep touching
# it: a few large processes and many small ones, as builds do. A few large ones alone do not slow
# Incus on a Mac with a fast disk (#3898). Run it once on the released appliance and once on the one
# to compare. The guests need only bash and coreutils, which every template has.
#
# THIS STALLS THE VM, and the kernel may kill a process of any instance in it. Run it only on a VM
# whose instances you can lose.
#
# Usage:  bench/vm-overload.sh <template>
#
#   <template>    a built container template, such as tpl-minimal
#   SECONDS_OVERLOADED  how long the listing and the agent are timed under the overload (default 60),
#                 from when every process holds its memory
#   HOLD_MB       what the two containers hold together (default 200% of the VM's RAM, or 90% of its
#                 RAM and swap when that is less)
#   WRITERS       processes in each container that also write and fsync 64 MB files in a loop, for a
#                 busy disk too (default 0). Each needs 64 MB of the pool. With 100, a plain
#                 isx stop mostly failed and isx branch took up to two minutes, on every
#                 appliance measured
#   SAMPLE_EVERY  seconds between two listings, and between two pings, under the overload (default
#                 10). Frequent ones keep Incus's own memory from being swapped out, which hides most
#                 of what an appliance's protection gives (docs/dev/PERFORMANCE-NOTES.md "The
#                 appliance's daemons and an overload")
#   INCUS_SOCKET, AGENT_SOCKET  default to isx's own on a Mac; no agent is timed when its socket is missing
#   ISX           the isx to time (default isx; empty to leave isx out)
#
# It deletes the containers it made (isx-overload-*). When it is killed before it can, they stay, but
# their processes end by themselves (LOAD_LIMIT below).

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
LARGE=3
SMALL_MB=38
WRITERS="${WRITERS:-0}"
SAMPLE_EVERY="${SAMPLE_EVERY:-10}"
FILL_LIMIT=600
REQUEST_LIMIT=300
# Seconds after which each process of the overload ends by itself, since nothing else stops them when
# this script is killed (#3939). It covers the whole run: filling the memory, the timed window with a
# last request that began just before its end, and half an hour for the isx commands, which took up to
# about six minutes together (docs/dev/PERFORMANCE-NOTES.md).
LOAD_LIMIT=$((FILL_LIMIT + RUN + REQUEST_LIMIT + 1800))
WORK=$(mktemp -d)

for c in $HOGS $NEW; do
    if incus info "$c" < /dev/null > /dev/null 2>&1; then echo "ERROR: $c exists, from another run: delete it first" >&2; exit 1; fi
done

cleanup() {
    # shellcheck disable=SC2046 # one PID each
    kill $(jobs -p) 2> /dev/null || true
    # A delete can fail while the other container still overloads the VM, so go round again.
    local c left="$HOGS $NEW" again round
    for round in 1 2 3 4 5; do
        again=""
        for c in $left; do
            incus delete -f "$c" < /dev/null > /dev/null 2> "$WORK/delete-$c" || grep -qi "not found" "$WORK/delete-$c" || again="$again $c"
        done
        left=$again
        [ -n "$left" ] || break
        [ "$round" = 5 ] || sleep 5
    done
    for c in $left; do echo "WARNING: $c is left: $(cat "$WORK/delete-$c")" >&2; done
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
listing() { curl -fsS --max-time "$REQUEST_LIMIT" --unix-socket "$INCUS_SOCKET" 'http://incus/1.0/instances?recursion=2'; }
ping_agent() { [ "$("$HERE/../appliance/agent-call.pl" "$AGENT" ping "$REQUEST_LIMIT")" = ok ]; }

# Samples both every $2 seconds, side by side so that neither waits for the other, for $1 seconds.
watch_for() {
    local end=$(($(date +%s) + $1)) agent=""
    : > "$WORK/listing"; : > "$WORK/agent"
    if [ -S "$AGENT" ]; then
        while [ "$(date +%s)" -lt "$end" ]; do sample "$WORK/agent" ping_agent; sleep "$2"; done &
        agent=$!
    fi
    while [ "$(date +%s)" -lt "$end" ]; do sample "$WORK/listing" listing; sleep "$2"; done
    [ -z "$agent" ] || wait "$agent"
}
report() {
    local what
    for what in listing agent; do
        [ -s "$WORK/$what" ] || continue
        # No sample may have been answered, which must not end the script (pipefail).
        { grep -v failed "$WORK/$what" || true; } | sort -n | awk -v label="$1 $what" -v failed="$(grep -c failed "$WORK/$what" || true)" '
            { t[NR] = $1 }
            END { printf "%-20s  %5d answered  median %6d ms  max %6d ms  %d failed\n", label, NR, (t[int((NR + 1) / 2)] + t[int(NR / 2) + 1]) / 2, t[NR], failed }'
    done
}

for c in $HOGS; do
    if [ -n "$ISX" ]; then "$ISX" branch "$c" --from "$SRC" --no-start < /dev/null > /dev/null; else incus copy --instance-only "$SRC" "$c" < /dev/null; fi
    incus start "$c" < /dev/null
done
# lxcfs shows a container its own limit in /proc/meminfo, so take the VM's RAM from its zones.
RAM_MB=$(incus exec isx-overload-a -- cat /proc/zoneinfo < /dev/null | awk '/managed/ {p += $2} END {printf "%d", p / 256}')
# The appliance's swap disk (rcS), in 512-byte sectors.
SWAP_MB=$(($(incus exec isx-overload-a -- cat /sys/block/vdb/size < /dev/null 2> /dev/null || echo 0) / 2048))
FITS_MB=$(((RAM_MB + SWAP_MB) * 90 / 100))
if [ -z "${HOLD_MB:-}" ]; then
    HOLD_MB=$((RAM_MB * 2))
    [ "$HOLD_MB" -le "$FITS_MB" ] || HOLD_MB=$FITS_MB
    if [ "$HOLD_MB" -le "$RAM_MB" ]; then
        echo "ERROR: the VM has $RAM_MB MB of RAM and only $SWAP_MB MB of swap, so nothing that fits in them overloads it" >&2
        exit 1
    fi
    if [ "$HOLD_MB" -lt $((RAM_MB * 130 / 100)) ]; then
        echo "WARNING: $SWAP_MB MB of swap leaves room for only $((HOLD_MB * 100 / RAM_MB))% of the VM's RAM, which may hardly overload it. isx sizes the swap disk by ISX_VM_SWAP when it creates the disk" >&2
    fi
elif [ "$HOLD_MB" -gt "$FITS_MB" ]; then
    echo "ERROR: HOLD_MB=$HOLD_MB is over 90% of the VM's $RAM_MB MB of RAM and $SWAP_MB MB of swap, so the kernel would kill processes rather than swap: set a lower one" >&2
    exit 1
fi
# Two fifths in the large processes and the rest in the small ones, half of each in each container.
LARGE_MB=$((HOLD_MB * 2 / 5 / (2 * LARGE)))
SMALL=$((HOLD_MB * 3 / 5 / (2 * SMALL_MB)))
echo "VM with $RAM_MB MB of RAM and $SWAP_MB MB of swap; $RUN s overloaded"
echo "2 containers, each with $LARGE processes x $LARGE_MB MB, $SMALL x $SMALL_MB MB and $WRITERS that write"

watch_for 5 0.5
report "at rest"

# Runs in the guest, in one session per container, since each session takes memory in Incus itself.
# A process fills an array with blocks of 256 KB, then reads and rewrites random ones until the limit;
# 2 MB are left for bash itself (measured: with blocks of 1 MB it took 6). The session prints "full"
# for each process that filled its array, and "ended" for each that ended, which before the limit only
# a kill makes them do, each with its PID (wait -p needs bash 5.1). The writers write random bytes,
# since the pool compresses zeros to almost nothing.
# shellcheck disable=SC2016 # expanded by the guest's bash
HOG='
export LC_ALL=C
large=$1 large_mb=$2 small=$3 small_mb=$4 writers=$5 limit=$6
printf -v block "%262138s" x
hold() {
    local n=$(($1 > 2 ? ($1 - 2) * 4 : 1)) i k
    local -a a
    for ((i = 0; i < n; i++)); do a[i]=$block$i; done
    echo "full $BASHPID"
    while ((SECONDS < limit)); do k=$((RANDOM % n)); a[k]=${a[k]:1}y; done
}
write() { while ((SECONDS < limit)); do dd if=/dev/urandom of="/var/tmp/isx-overload-$1" bs=1M count=64 conv=fsync 2> /dev/null || sleep 1; done; }
for ((j = 0; j < large; j++)); do hold "$large_mb" & done
for ((j = 0; j < small; j++)); do hold "$small_mb" & done
for ((j = 0; j < writers; j++)); do write "$j" & echo "writer $!"; done
for ((j = 0; j < large + small + writers; j++)); do wait -n -p pid; echo "ended $pid"; done
'
SESSIONS=""
for c in $HOGS; do
    : > "$WORK/load-$c"
    incus exec "$c" -- bash -c "$HOG" hog $LARGE $LARGE_MB $SMALL $SMALL_MB "$WRITERS" "$LOAD_LIMIT" < /dev/null > "$WORK/load-$c" 2> "$WORK/errors-$c" &
    SESSIONS="$SESSIONS $c:$!"
done
# Until every process holds its memory there is no overload to time.
count() { cat "$WORK"/load-* | grep -c "$1" || true; }
# The processes that filled their memory or were killed, each once: one can do both, and a writer's end
# is none of them.
settled() {
    awk '$1 == "writer" { writer[FILENAME, $2] } $1 == "full" || $1 == "ended" { seen[FILENAME, $2] }
        END { for (p in seen) if (!(p in writer)) n++; print n + 0 }' "$WORK"/load-*
}
HOLDERS=$((2 * (LARGE + SMALL)))
began=$(date +%s)
while [ "$(settled)" -lt "$HOLDERS" ]; do
    for s in $SESSIONS; do kill -0 "${s#*:}" 2> /dev/null || break 2; done
    if [ $(($(date +%s) - began)) -ge "$FILL_LIMIT" ]; then
        echo "WARNING: only $(count full) of $HOLDERS processes hold their memory after $FILL_LIMIT s, so the figures below are not of a full overload" >&2
        break
    fi
    sleep 1
done
echo "$(count full) of $HOLDERS processes held their memory after $(($(date +%s) - began)) s"
watch_for "$RUN" "$SAMPLE_EVERY"
report "overloaded"
echo "processes the kernel killed: $(count ended) of $((HOLDERS + 2 * WRITERS))"
for s in $SESSIONS; do
    kill -0 "${s#*:}" 2> /dev/null && continue
    echo "WARNING: the overload in ${s%:*} ended early, so the figures above are not of a full one:" >&2
    tail -n 3 "$WORK/errors-${s%:*}" >&2
done

if [ -n "$ISX" ]; then
    timed() { : > "$WORK/one"; sample "$WORK/one" "$@"; printf '%-52s  %s ms\n' "${*/$ISX/isx}" "$(cat "$WORK/one")"; }
    timed "$ISX" branch $NEW --from "$SRC" --no-start
    timed "$ISX" exec isx-overload-a -- true
    timed "$ISX" stop isx-overload-a
    # The way out that a failed stop names, while the overload still runs (#3902).
    if grep -q failed "$WORK/one"; then timed "$ISX" stop --force isx-overload-a; fi
    if [ $(($(date +%s) - began)) -ge "$LOAD_LIMIT" ]; then
        echo "WARNING: the overload ended by itself after $LOAD_LIMIT s, before the last isx command did, so the isx times above are not all of an overloaded VM" >&2
    fi
fi
