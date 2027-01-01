#!/bin/sh
# Overload the appliance VM's memory and report what its thrash guard (min_ttl_ms, #3565) does.
#
# Two containers hold more memory than the VM has, though it fits in RAM and swap together, and
# keep touching it. Meanwhile a third container ticks, and Incus's API is timed. For each value
# of min_ttl_ms it prints one row:
#   first kill   seconds until the kernel's count of OOM kills rose ("-": none in the run)
#   kills        how many processes it killed; the list below the table can miss early ones, since
#                each kill logs a long report and the VM's kernel log is small
#   longest gap  the longest the third container went without a tick, which should come every 0.2 s
#   API max      the slowest GET /1.0/instances?recursion=2, failed ones counted beside it
#   memory full  percent of the run in which every runnable task waited for memory (PSI)
#
# THIS STALLS THE VM, and the kernel may kill a process of any instance in it. Run it only on a
# VM whose instances you can lose.
#
# Usage:  INCUS_SOCKET=~/.local/state/incus-spawn/vm.incus.sock bench/vm-thrash.sh <source> [min_ttl_ms...]
#
#   <source>     a stopped container with awk to copy (a built template), or else an image
#   min_ttl_ms   the values to try, 0 being the guard off (default: 0 1000 10000 30000)
#   SECONDS_PER_RUN  how long each overload lasts (default 60)
#   OVERCOMMIT       percent of the VM's RAM the two hold together (default 130)
#
# It puts the VM's own value back at the end, and deletes the containers it made (isx-thrash-*). When
# it is killed before it can, neither happens, but the overload ends by itself (LOAD_LIMIT below).

set -eu

SRC="${1:-}"
[ -n "$SRC" ] || { sed -n '2,/^$/s/^# \{0,1\}//p' "$0" >&2; exit 2; }
shift
[ $# -gt 0 ] || set -- 0 1000 10000 30000
RUN="${SECONDS_PER_RUN:-60}"
OVERCOMMIT="${OVERCOMMIT:-130}"
WORKERS=3
# Seconds after which each process of an overload ends by itself, since nothing else stops them when
# this script is killed: the run, and half an hour for a request to Incus that stalls past its end.
LOAD_LIMIT=$((RUN + 1800))
CTL=isx-thrash-ctl
TICK=isx-thrash-tick
HOGS="isx-thrash-a isx-thrash-b"
OLD=""
MADE=""
WORK=$(mktemp -d)

guest() { name=$1; shift; incus exec "$name" -- sh -c "$@" < /dev/null; }

cleanup() {
    [ -z "$OLD" ] || guest $CTL "echo $OLD > /mnt/lru_gen/min_ttl_ms" || echo "WARNING: min_ttl_ms was not put back to $OLD" >&2
    for c in $MADE; do incus delete -f "$c" < /dev/null > /dev/null 2>&1 || echo "WARNING: $c is left" >&2; done
    rm -rf "$WORK"
}
trap cleanup EXIT
trap 'exit 130' INT TERM

make() {
    if incus info "$SRC" < /dev/null > /dev/null 2>&1; then
        incus copy --instance-only "$SRC" "$1" < /dev/null
    else
        incus init "$SRC" "$1" < /dev/null > /dev/null
    fi
    MADE="$MADE $1"
}

for c in $CTL $TICK $HOGS; do
    if incus info "$c" < /dev/null > /dev/null 2>&1; then echo "ERROR: $c exists, from another run: delete it first" >&2; exit 1; fi
done
for c in $CTL $TICK $HOGS; do make "$c"; done
# Root of the VM itself, for the guard's file and the kernel log.
incus config set $CTL security.privileged=true < /dev/null
incus config device add $CTL lru disk source=/sys/kernel/mm/lru_gen path=/mnt/lru_gen < /dev/null > /dev/null
incus start $CTL $TICK < /dev/null
guest $CTL "command -v awk > /dev/null" || { echo "ERROR: $SRC has no awk, which this needs: use a template with gawk in its packages" >&2; exit 1; }

OLD=$(guest $CTL "cat /mnt/lru_gen/min_ttl_ms")
# lxcfs shows a container's own limit in /proc/meminfo, so take the VM's RAM from its zones.
RAM_MB=$(guest $CTL "awk '/managed/ {p += \$2} END {printf \"%d\", p / 256}' /proc/zoneinfo")
EACH_MB=$((RAM_MB * OVERCOMMIT / 100 / (2 * WORKERS)))
# The appliance's swap disk (rcS), in 512-byte sectors. An overload that does not fit in RAM and swap
# is killed at once even with the guard off, which would say nothing about the guard.
SWAP_MB=$(($(guest $CTL "cat /sys/block/vdb/size 2>/dev/null || echo 0") / 2048))
if [ $((EACH_MB * 2 * WORKERS)) -ge $((RAM_MB + SWAP_MB)) ]; then
    echo "ERROR: OVERCOMMIT=$OVERCOMMIT does not fit in the VM's $RAM_MB MB of RAM and $SWAP_MB MB of swap: set a lower one" >&2
    exit 1
fi
echo "VM with $RAM_MB MB of RAM; 2 containers x $WORKERS processes x $EACH_MB MB; $RUN s a run; min_ttl_ms was $OLD"

# Fills an array to $EACH_MB (about 1 KB an element), then rewrites random elements until the
# limit (systime is in gawk, mawk and BusyBox awk).
# exec, so that the process the kernel kills is awk and not a shell around it.
HOG='exec awk -v limit='$LOAD_LIMIT' -v n='$((EACH_MB * 1000))' "BEGIN {
    end = systime() + limit; srand(); s = sprintf(\"%900s\", \"x\")
    for (i = 0; i < n; i++) a[i] = s i
    while (systime() < end) { k = int(rand() * n); a[k] = substr(a[k], 2) \"y\" }
}"'
counter() { guest $CTL "awk '/^oom_kill / {print \$2}' /proc/vmstat"; }
# Microseconds in which every runnable task waited for memory, since boot.
stalled() { guest $CTL "sed -n 's/^full.*total=//p' /proc/pressure/memory"; }
# The kernel log's processes killed after second $1 of the VM's uptime. By time and not by line
# count, since the log drops its oldest lines as it fills.
killed_since() { guest $CTL "dmesg | awk -F'[][]' -v since=$1 '/Killed process/ && \$2 + 0 > since'"; }

printf '%-10s  %-10s  %-5s  %-11s  %-16s  %s\n' min_ttl_ms "first kill" kills "longest gap" "API max (failed)" "memory full"
for ttl in "$@"; do
    # shellcheck disable=SC2086 # two names
    incus start $HOGS < /dev/null
    guest $CTL "echo $ttl > /mnt/lru_gen/min_ttl_ms"
    kills=$(counter)
    full=$(stalled)
    began=$(date +%s)
    logged=$(guest $CTL "dmesg | awk -F'[][]' '\$2 + 0 > t {t = \$2 + 0} END {printf \"%f\", t}'")
    # Both watchers run in the VM, so what they saw does not depend on the host's connection.
    guest $CTL "end=\$((\$(date +%s) + $RUN)); s=\$(date +%s)
        while [ \$(date +%s) -lt \$end ]; do
            [ \$(awk '/^oom_kill / {print \$2}' /proc/vmstat) -gt $kills ] && { echo \$((\$(date +%s) - s)); exit 0; }
            sleep 0.5
        done; echo -" > "$WORK/first" &
    watch=$!
    guest $TICK "end=\$((\$(date +%s) + $RUN)); last=\$(date +%s); max=0
        while [ \$last -lt \$end ]; do
            sleep 0.2; now=\$(date +%s); gap=\$((now - last)); last=\$now
            [ \$gap -le \$max ] || max=\$gap
        done; echo \$max" > "$WORK/gap" &
    tick=$!
    for c in $HOGS; do
        i=0
        while [ $i -lt $WORKERS ]; do
            incus exec "$c" -- sh -c "$HOG" < /dev/null > /dev/null 2>&1 &
            i=$((i + 1))
        done
    done
    end=$(($(date +%s) + RUN)) api=0 failed=0
    while t=$(date +%s); [ "$t" -lt "$end" ]; do
        incus query '/1.0/instances?recursion=2' < /dev/null > /dev/null 2>&1 || failed=$((failed + 1))
        took=$(($(date +%s) - t))
        [ $took -le $api ] || api=$took
        sleep 1
    done
    wait $watch $tick || true
    # Over the time it really took: a stalled request can hold the loop above far past $RUN.
    if ! now=$(stalled) || ! count=$(counter); then
        echo "ERROR: Incus stopped answering with min_ttl_ms $ttl: the kernel may have killed incusd, which the VM's console log shows" >&2
        exit 1
    fi
    full=$(((now - full) / 10000 / ($(date +%s) - began)))
    killed=$((count - kills))
    # shellcheck disable=SC2086
    incus stop -f $HOGS < /dev/null
    wait
    printf '%-10s  %-10s  %-5s  %-11s  %-16s  %s\n' "$ttl" "$(cat "$WORK/first")" $killed "$(cat "$WORK/gap")" "$api ($failed)" "$full%"
    killed_since "$logged" | sed "s/^/$ttl: /" >> "$WORK/killed" || true
done
echo
echo "Killed, by the min_ttl_ms it ran with:"
cat "$WORK/killed"
