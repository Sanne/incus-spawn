#!/usr/bin/env bash
set -uo pipefail

# Measure the guest forwarder's copy loop (appliance/forwarder/isx-vsock-forwarder.c), for
# comparing variants of it (#3113): a persistent pending buffer, edge-triggered epoll, splice.
#
#   bench/forwarder-copy.sh [--rounds=5] [--bytes=1073741824] [--shorts=2000] [--timeout=120]
#                           <forwarder.c>...
#
# Each source is compiled with appliance/build.sh's flags against musl, the libc the appliance's
# forwarder is built with in its Alpine chroot, and run in its --listen-unix mode in front of
# bench/forwarder-load.c's server, so the loop is measured with no VM and no vsock. musl's malloc
# costs more than glibc's, so a glibc build understates what fewer allocations save: on a glibc
# host the sources are built with musl-gcc (Fedora's musl-gcc, Debian's musl-tools), given only the
# host's kernel headers. FWD_CC=<compiler> builds them with another, and the summary names it.
# Each round runs every source in turn, in rotating order, through four phases:
#
#   download   the target sends --bytes through the forwarder to one client
#   upload     one client sends --bytes through the forwarder to the target
#   short1     --shorts connections one after another, each a 64-byte echo
#   short32    --shorts connections, 32 at a time
#
# and records, for each phase, the client's wall time and the forwarder's CPU time (user plus
# system, from /proc/<pid>/task/*/schedstat or, without it, sched, in microseconds). Only
# threads still running when a phase ends are counted, so a variant must keep its threads for the
# whole run. A forwarder that exits during a phase fails the run. Prints each source's median
# and range per phase.
#
# Unix sockets on both sides is not what the appliance runs: vsock's own cost is left out, and
# splice cannot be tried here from a vsock socket. The numbers are timings: run it on an idle
# machine, pinned if you can (taskset), and say so where it was not. A phase that takes longer than
# --timeout seconds, a variant that lost an end of file for one, fails the run and names the source.

ROUNDS=5
BYTES=1073741824
SHORTS=2000
TIMEOUT=120
SOURCES=()
for arg in "$@"; do
    case "$arg" in
        --rounds=*) ROUNDS="${arg#*=}" ;;
        --bytes=*) BYTES="${arg#*=}" ;;
        --shorts=*) SHORTS="${arg#*=}" ;;
        --timeout=*) TIMEOUT="${arg#*=}" ;;
        -*) echo "forwarder-copy.sh: unknown option $arg" >&2; exit 2 ;;
        *) SOURCES+=("$arg") ;;
    esac
done
[ "${#SOURCES[@]}" -gt 0 ] || { sed -n '4,32p' "$0" >&2; exit 2; }
for value in "$ROUNDS" "$BYTES" "$SHORTS" "$TIMEOUT"; do
    [[ "$value" =~ ^[1-9][0-9]*$ ]] || {
        echo "forwarder-copy.sh: --rounds, --bytes, --shorts and --timeout take a positive integer, not '$value'" >&2
        exit 2
    }
done
for tool in gcc awk timeout; do
    command -v "$tool" >/dev/null || { echo "forwarder-copy.sh needs $tool" >&2; exit 2; }
done

[ -r /proc/self/schedstat ] || [ -r /proc/self/sched ] || {
    echo "forwarder-copy.sh needs /proc/<pid>/schedstat or /proc/<pid>/sched to read the forwarder's CPU" >&2
    exit 2
}
HERE="$(cd "$(dirname "$0")" && pwd)"
WORK="$(mktemp -d)"
SERVER=""
FWD=""
cleanup() {
    [ -z "$FWD" ] || kill "$FWD" 2>/dev/null
    [ -z "$SERVER" ] || kill "$SERVER" 2>/dev/null
    wait 2>/dev/null
    rm -rf "$WORK"
}
trap cleanup EXIT

FWD_FLAGS=()
if [ -n "${FWD_CC:-}" ]; then
    :
elif [[ "$(gcc -dumpmachine)" == *musl* ]]; then
    FWD_CC=gcc
elif command -v musl-gcc >/dev/null; then
    FWD_CC=musl-gcc
else
    echo "forwarder-copy.sh needs musl-gcc (dnf install musl-gcc, apt install musl-tools), the libc the" >&2
    echo "appliance's forwarder is built with; FWD_CC=gcc measures a glibc build instead" >&2
    exit 2
fi
if [ "$(basename "$FWD_CC")" = musl-gcc ]; then
    # musl-gcc searches musl's headers alone; the forwarder also needs the kernel's (vm_sockets.h),
    # which Alpine's linux-headers give its gcc. Only those directories are added, never glibc's.
    mkdir "$WORK/kernel-headers"
    for dir in linux asm asm-generic; do
        for candidate in "/usr/include/$dir" "/usr/include/$(gcc -dumpmachine)/$dir"; do
            if [ -d "$candidate" ]; then ln -s "$candidate" "$WORK/kernel-headers/$dir"; break; fi
        done
    done
    FWD_FLAGS=(-idirafter "$WORK/kernel-headers")
fi

gcc -O2 -std=c11 -Wall -Wextra -Werror -pthread -o "$WORK/load" "$HERE/forwarder-load.c" || exit 2
for i in "${!SOURCES[@]}"; do
    "$FWD_CC" -O2 -std=c11 -Wall -Wextra -Werror ${FWD_FLAGS[@]+"${FWD_FLAGS[@]}"} -o "$WORK/fwd-$i" "${SOURCES[$i]}" \
        || exit 2
done

cpu_us() {
    # The first field of schedstat is the time a thread ran on a CPU, in nanoseconds, user and
    # system alike; /proc/<pid>/stat counts in clock ticks, too coarse for a phase of milliseconds.
    # Every running thread's is summed; a thread that exited takes its time with it.
    # A kernel without CONFIG_SCHEDSTATS, the appliance's among them, has no schedstat; its
    # /proc/<pid>/task/*/sched (CONFIG_SCHED_DEBUG) gives the same time as se.sum_exec_runtime,
    # in milliseconds to the nanosecond.
    if [ -r "/proc/$1/schedstat" ]; then
        awk '{ ns += $1 } END { printf "%d\n", ns / 1000 }' /proc/"$1"/task/*/schedstat
    else
        awk '$1 == "se.sum_exec_runtime" { ms += $3 } END { printf "%d\n", ms * 1000 }' /proc/"$1"/task/*/sched
    fi
}

wait_for_socket() {
    # A connection, not the socket file: the file appears at bind, before the listen.
    for _ in $(seq 100); do
        "$WORK/load" ready "$1" && return 0
        sleep 0.05
    done
    echo "forwarder-copy.sh: $1 never appeared" >&2
    return 1
}

"$WORK/load" serve "$WORK/target.sock" &
SERVER=$!
wait_for_socket "$WORK/target.sock" || exit 2

: > "$WORK/values"
PHASES=(download upload short1 short32)
run_phase() {
    case "$1" in
        download) timeout "$TIMEOUT" "$WORK/load" download "$WORK/fwd.sock" "$BYTES" ;;
        upload) timeout "$TIMEOUT" "$WORK/load" upload "$WORK/fwd.sock" "$BYTES" ;;
        short1) timeout "$TIMEOUT" "$WORK/load" short "$WORK/fwd.sock" "$SHORTS" 1 ;;
        short32) timeout "$TIMEOUT" "$WORK/load" short "$WORK/fwd.sock" "$SHORTS" 32 ;;
    esac
}

n="${#SOURCES[@]}"
for round in $(seq "$ROUNDS"); do
    for k in $(seq 0 $((n - 1))); do
        i=$(( (k + round) % n ))
        rm -f "$WORK/fwd.sock"
        "$WORK/fwd-$i" --listen-unix "$WORK/fwd.sock" --target "$WORK/target.sock" &
        FWD=$!
        wait_for_socket "$WORK/fwd.sock" || exit 2
        for phase in "${PHASES[@]}"; do
            before="$(cpu_us "$FWD")"
            wall="$(run_phase "$phase")"
            status=$?
            if [ "$status" = 124 ]; then
                echo "forwarder-copy.sh: $phase through ${SOURCES[$i]} did not end within ${TIMEOUT}s" >&2
                exit 1
            elif [ "$status" != 0 ]; then
                echo "forwarder-copy.sh: $phase failed through ${SOURCES[$i]}" >&2
                exit 1
            fi
            if ! kill -0 "$FWD" 2>/dev/null; then
                echo "forwarder-copy.sh: ${SOURCES[$i]} exited during $phase" >&2
                exit 1
            fi
            echo "$i $phase $wall $(( $(cpu_us "$FWD") - before ))" >> "$WORK/values"
        done
        kill "$FWD"
        wait "$FWD" 2>/dev/null
        FWD=""
    done
done

median_range() {
    sort -n | awk '{ v[NR] = $1 } END { printf "%d (%d-%d)", (v[int((NR + 1) / 2)] + v[int(NR / 2) + 1]) / 2, v[1], v[NR] }'
}

echo "forwarder cc=$FWD_CC rounds=$ROUNDS bytes=$BYTES shorts=$SHORTS cpus=$(nproc) load=$(cut -d' ' -f1-3 /proc/loadavg)"
printf '%-8s  %-22s  %-22s  %s\n' phase "wall ms" "forwarder cpu us" source
for phase in "${PHASES[@]}"; do
    for i in "${!SOURCES[@]}"; do
        wall="$(awk -v i="$i" -v p="$phase" '$1 == i && $2 == p { print $3 }' "$WORK/values" | median_range)"
        cpu="$(awk -v i="$i" -v p="$phase" '$1 == i && $2 == p { print $4 }' "$WORK/values" | median_range)"
        printf '%-8s  %-22s  %-22s  %s\n' "$phase" "$wall" "$cpu" "${SOURCES[$i]}"
    done
done
