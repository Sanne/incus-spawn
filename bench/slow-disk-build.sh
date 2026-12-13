#!/bin/bash
# bench/slow-disk-build.sh — Whole template builds on an emulated slow disk, with and without the guest's flushes (#2861)
#
# A build's dnf steps flush: rpm ends every transaction with a syncfs, and issues about one
# fdatasync per package. On a fast NVMe that costs about 0.3 s per transaction, which says nothing
# about the old laptop a template build is meant to be bearable on. This emulates slower disks and
# times a whole template chain built from scratch on them:
#
#   disk      the pool's block device: a dm-delay device whose flushes wait the profile's delay,
#             read and written at most at the profile's throughput through cgroup io.max
#             (containers: Incus's limits.read and limits.write on the default profile's root
#             disk; VMs: io.max on incus.service, where QEMU runs; see set_limits).
#             Profiles: `sata` (400 MB/s, 5 ms per flush), `poor` (100 MB/s, 20 ms per flush),
#             `none` (the same loop and dm-delay stack with no delay and no cap, as the baseline).
#   layout    `block`: the btrfs pool straight on that device.
#             `loopfile`: an ext4 filesystem on the device holding a file, with the btrfs pool on
#             a loop device over it, as `isx init` makes the pool on a host without a spare disk.
#             Every guest flush then also goes through ext4's journal.
#   type      `container` or `vm`: `isx build --type`.
#   mode      `flushes`: with the guest's flushes. Since #2892 isx drops those of a build's
#             package installs itself, so these rows need an isx built with that taken out
#             (GuestFlushes.beforeTransaction returning at once); the script stops when a
#             build in this mode shows the step that drops them and no note that it kept them.
#             `eatmydata`: every command isx runs in the build instance has libeatmydata
#             preloaded, so fsync, fdatasync, sync_file_range and syncfs return at once. The
#             library is the host's, shared read-only into every instance by a disk device on the
#             default profile and preloaded by `environment.LD_PRELOAD` there, so no isx change is
#             needed. It reaches every command isx execs as root, dnf and rpm included, but not
#             one run as the user through `su -`, which starts from a clean environment, so the
#             build's own clones keep their flushes in both modes.
#             The container and VM rows may not drop the same flushes: a container's init gets
#             the variable too, so its services run preloaded, while in a VM only the agent's
#             execs do, and an exec that starts before the share is mounted runs without it.
#   clone     with --git-repo, a clone of that bare repository (`git clone --no-local`, so it
#             writes a pack) in a copy of the built template, as root, on the same slow pool:
#             with Git's default flushes and with `core.fsync=none`, each followed by `sync -f`
#             (in a VM, the clone's time also covers the guest's own `sync`).
#             This is the Git half of the question, which the build rows cannot answer.
#   atime     with --atime, an offline Maven build of a Quarkus application in fresh branches of
#             one prepared instance, with the branch's root mounted `relatime` (stock Fedora's,
#             and how Incus mounts a container's root) and `noatime` (how isx mounts both kinds
#             of root since #3026), switched by a bind remount inside the guest, which an
#             unprivileged container may do.
#             The prepared instance is an `isx branch` of the template that resolved the build's
#             dependencies online and then dated every file under /root, /usr and /opt as read
#             three days ago with `touch -a`, which also sets the file's ctime to now. `relatime`
#             gives a new read time to a file whose read time is older than its mtime or ctime,
#             or more than a day old, so every one of them is due one by its ctime alone, as an
#             installed package's files are (rpm dates them as the build, their ctime is the
#             install). The 2026-12 rows ran before #3026, when a container booted `relatime`:
#             the files its boot read got their new read time before the build, so neither mode
#             counted them or their writes. A container's root is now remounted `noatime` before
#             its init runs (a VM's fstab mounts it so), so boot's reads get no read time either.
#             Each row is `isx branch` from it with --branch-cpu and
#             --branch-memory (a laptop's), the host's caches dropped (and the VM's own), then
#             `mvn -o package` run by systemd-run (in a VM, followed by the guest's own `sync`),
#             then `sync -f` on the pool. It records the
#             bytes written to the pool's device over the build and the sync, the build's memory
#             peak as systemd reports it, and how many of those files were only read during
#             the build and left with a new read time: zero under `noatime`, or the remount did
#             not take.
#
# Each row is a cold `isx build <template> --with-parents --yes` (every layer from the base
# image), whose time includes the closing stop, followed by `sync -f` on the pool, which a build
# that skipped the guest's flushes would need before it counts as built. The total is the two
# together, in both modes. The first build of each disk, layout and type is a warm-up that is not
# counted: it imports the base image onto the new pool and fills the DNF cache volume, so the
# timed runs download nothing the warm-up did not. The modes alternate within each run, and the
# host's caches are dropped before every build.
#
# Meant for a disposable Linux host where it has root on the block layer: a scratch VM or the
# Linux CI server, never an isx container (no device-mapper, loop or KVM there). It replaces the
# host's storage: the pool it makes has to be the only copy-on-write pool, since isx builds on the
# first one it finds, and it deletes everything on that pool between disks.
#
# Requires: Linux, passwordless sudo, Incus with the incus-admin group (run it through
#           `sg incus-admin -c ...`), `isx` and `isx-proxy` on PATH and `isx proxy start` running,
#           the kernel's dm-delay target, dmsetup, losetup, mkfs.btrfs, mkfs.ext4, jq,
#           libeatmydata (Fedora's package of that name) on the host, and no copy-on-write pool
#           (btrfs, zfs, lvm) other than the one this makes. From a fresh Fedora VM:
#             ./install.sh && scripts/local-incus.sh
#             sg incus-admin -c "isx proxy start" &      # alone, in the background
#             sg incus-admin -c "incus profile device set default root pool=default"   # if `default` is a dir pool
#             sg incus-admin -c "incus storage delete cow"   # after deleting what is on it
#           With --atime and a template that installs gh (tpl-java does), `isx branch` refuses
#           without a GitHub token, and a build with a token it cannot verify fails. A
#           placeholder token with a fixed identity passes both without asking GitHub, in
#           ~/.config/incus-spawn/config.yaml:
#             github: { token: ghp_placeholder, name: Bench, email: bench@example.invalid }
#
# Usage:
#   bench/slow-disk-build.sh tpl-java
#   bench/slow-disk-build.sh tpl-java --disks=none,sata,poor --layouts=block,loopfile --types=container,vm --runs=3
#   bench/slow-disk-build.sh tpl-java --git-repo=$HOME/quarkus.git      # adds the clone rows
#   bench/slow-disk-build.sh tpl-java --atime --modes=none --runs=5       # the atime rows alone
# Results: a table on stdout and every build's log and timing under --out (default /tmp/slow-disk-build).
set -euo pipefail
export LC_ALL=C

DISKS="sata,poor"
LAYOUTS="block"
TYPES="container"
MODES="flushes,eatmydata"
RUNS=2
SIZE_GIB=80
BACKING_DIR=/var/tmp
OUT=/tmp/slow-disk-build
POOL=isx-slow
DM=isx-slow
LIB_DIR=/opt/isx-bench-eatmydata
GIT_REPO=
ATIME=0
QUARKUS=4.0.1
BRANCH_CPU=4
BRANCH_MEMORY=8GB

die() { echo "Error: $*" >&2; exit 2; }
usage="Usage: bench/slow-disk-build.sh <template> [--disks=none,sata,poor] [--layouts=block,loopfile] [--types=container,vm] [--modes=flushes,eatmydata|none] [--runs=N] [--size-gib=N] [--backing-dir=DIR] [--git-repo=DIR] [--atime] [--quarkus=VERSION] [--branch-cpu=N] [--branch-memory=SIZE] [--out=DIR]"

TEMPLATE="${1:-}"
[ -n "$TEMPLATE" ] && [ "${TEMPLATE#--}" = "$TEMPLATE" ] || die "$usage"
shift
while [ $# -gt 0 ]; do
    case "$1" in
        --disks=*) DISKS="${1#*=}" ;;
        --layouts=*) LAYOUTS="${1#*=}" ;;
        --types=*) TYPES="${1#*=}" ;;
        --modes=*) MODES="${1#*=}" ;;
        --runs=*) RUNS="${1#*=}" ;;
        --size-gib=*) SIZE_GIB="${1#*=}" ;;
        --backing-dir=*) BACKING_DIR="${1#*=}" ;;
        --out=*) OUT="${1#*=}" ;;
        --git-repo=*) GIT_REPO="${1#*=}" ;;
        --atime) ATIME=1 ;;
        --quarkus=*) QUARKUS="${1#*=}" ;;
        --branch-cpu=*) BRANCH_CPU="${1#*=}" ;;
        --branch-memory=*) BRANCH_MEMORY="${1#*=}" ;;
        *) die "unknown argument $1; $usage" ;;
    esac
    shift
done
for d in ${DISKS//,/ }; do case "$d" in none|sata|poor) ;; *) die "unknown disk $d" ;; esac; done
for l in ${LAYOUTS//,/ }; do case "$l" in block|loopfile) ;; *) die "unknown layout $l" ;; esac; done
for t in ${TYPES//,/ }; do case "$t" in container|vm) ;; *) die "unknown type $t" ;; esac; done
# --modes=none: no build rows, only the warm-up build the clone and atime rows start from.
[ "$MODES" = none ] && MODES=
for m in ${MODES//,/ }; do case "$m" in flushes|eatmydata) ;; *) die "unknown mode $m" ;; esac; done
if [ -n "$GIT_REPO" ]; then
    GIT_REPO=$(realpath "$GIT_REPO")
    [ -f "$GIT_REPO/HEAD" ] && [ -d "$GIT_REPO/objects" ] || die "--git-repo must be a bare repository: $GIT_REPO"
fi

# The disk profiles: MB/s (0: no cap) and ms per flush.
disk_mbps() { case "$1" in sata) echo 400 ;; poor) echo 100 ;; none) echo 0 ;; esac; }
disk_flush_ms() { case "$1" in sata) echo 5 ;; poor) echo 20 ;; none) echo 0 ;; esac; }

[ "$(uname -s)" = Linux ] || die "Linux only"
sudo -n true 2>/dev/null || die "needs passwordless sudo"
for c in incus isx jq dmsetup losetup mkfs.btrfs mkfs.ext4; do
    command -v "$c" >/dev/null || die "needs $c"
done
incus info >/dev/null 2>&1 || die "cannot reach Incus; run this through: sg incus-admin -c '...'"
isx proxy status >/dev/null 2>&1 || die "the isx proxy is not running; start it alone: sg incus-admin -c 'isx proxy start' &"
sudo modprobe dm-delay 2>/dev/null || true
grep -q '^delay' <<<"$(sudo dmsetup targets)" || die "the kernel has no dm-delay target"
EATMYDATA=$(ls /usr/lib64/libeatmydata.so* /usr/lib/*/libeatmydata.so* 2>/dev/null | head -n1 || true)
case ",$MODES," in *,eatmydata,*) [ -n "$EATMYDATA" ] || die "needs libeatmydata on the host (dnf install libeatmydata)" ;; esac
other_cow=$(incus storage list -f json | jq -r --arg p "$POOL" '.[] | select(.name != $p and (.driver == "btrfs" or .driver == "zfs" or .driver == "lvm")) | .name')
[ -z "$other_cow" ] || die "isx builds on the first copy-on-write pool, and this host has another: $other_cow. Delete it first (this is meant for a disposable host)"
incus storage show "$POOL" >/dev/null 2>&1 && die "pool $POOL exists from an earlier run; delete it, or run teardown by hand"
mkdir -p "$OUT"

# Restore the default profile however the run ends: the eatmydata device and variable and the
# disk limits must never reach anything after the bench. A run that was killed before its trap
# ran leaves them there, and saving that profile as the original would keep them for good.
profile=$(incus profile show default)
if grep -qE 'isx-bench-eatmydata|environment\.LD_PRELOAD|limits\.(read|write)' <<<"$profile"; then
    die "the default profile still holds the bench's preload or disk limits, likely from a killed run; remove the isx-bench-eatmydata device, environment.LD_PRELOAD and the root disk's limits.read and limits.write first"
fi
printf '%s\n' "$profile" > "$OUT/default-profile.yaml"
LOOPS=()
MOUNTED=
POOL_DEV=
QEMU_CGROUP=/sys/fs/cgroup/system.slice/incus.service
cleanup() {
    set +e
    teardown_pool
}
trap cleanup EXIT

now() { echo "$EPOCHREALTIME"; }
since() { awk -v a="$1" -v b="$(now)" 'BEGIN { printf "%.2f\n", b - a }'; }
median() { grep . | sort -g | awk '{ v[NR] = $1 } END { if (NR == 0) print "-"; else if (NR % 2) print v[(NR + 1) / 2]; else print (v[NR / 2] + v[NR / 2 + 1]) / 2 }'; }
host_drop() { sync; echo 3 | sudo tee /proc/sys/vm/drop_caches >/dev/null; }

# Everything on the pool goes: the templates the builds made, the DNF cache volume, the imported
# images. Then the pool, the loop devices and the device-mapper device under it.
teardown_pool() {
    # Incus refuses to move the profile's root disk off a pool while instances use it, and to
    # delete a pool a profile still names: so the pool is emptied first, then the default profile
    # goes back, then the pool goes.
    if incus storage show "$POOL" >/dev/null 2>&1; then
        # Instances first, so no custom volume or image is still attached when its turn comes.
        incus storage volume list "$POOL" -f json |
        jq -r 'sort_by(if .type == "container" or .type == "virtual-machine" then 0 else 1 end) | .[] | "\(.type) \(.name)"' |
        while read -r type name; do
            case "$type" in
                container|virtual-machine) incus delete -f "${name%%/*}" >/dev/null 2>&1 ;;
                image) incus image delete "$name" >/dev/null 2>&1 ;;
                custom) incus storage volume delete "$POOL" "$name" >/dev/null 2>&1 ;;
            esac
        done
    fi
    incus profile edit default < "$OUT/default-profile.yaml"
    clear_qemu_limit
    if incus storage show "$POOL" >/dev/null 2>&1; then
        incus storage delete "$POOL" || echo "Warning: could not delete pool $POOL" >&2
    fi
    local i
    for ((i = ${#LOOPS[@]} - 1; i >= 0; i--)); do
        # The pool's loop device sits on the mount, so it goes before the umount.
        [ "${LOOPS[i]}" = umount ] && { sudo umount "$MOUNTED"; continue; }
        sudo losetup -d "${LOOPS[i]}" 2>/dev/null
    done
    LOOPS=()
    POOL_DEV=
    sudo dmsetup remove "$DM" 2>/dev/null
    sudo rm -f "$BACKING_DIR/isx-slow.img"
    [ -z "$MOUNTED" ] || sudo rmdir "$MOUNTED" 2>/dev/null
    MOUNTED=
}

# The slow device: a sparse file on a loop device with direct I/O (so the host's page cache does
# not absorb what the emulation slows down), under dm-delay with the profile's flush delay.
make_pool() {   # $1 = disk, $2 = layout
    local flush_ms backing loop sectors
    flush_ms=$(disk_flush_ms "$1")
    backing="$BACKING_DIR/isx-slow.img"
    sudo truncate -s "${SIZE_GIB}G" "$backing"
    loop=$(sudo losetup -f --show --direct-io=on "$backing")
    LOOPS+=("$loop")
    sectors=$(sudo blockdev --getsz "$loop")
    # delay <dev> <off> <read ms> <write dev> <off> <write ms> <flush dev> <off> <flush ms>
    sudo dmsetup create "$DM" --table "0 $sectors delay $loop 0 0 $loop 0 0 $loop 0 $flush_ms"
    POOL_DEV=/dev/mapper/$DM
    if [ "$2" = loopfile ]; then
        MOUNTED=/mnt/isx-slow
        sudo mkfs.ext4 -q -F "$POOL_DEV"
        sudo mkdir -p "$MOUNTED"
        sudo mount "$POOL_DEV" "$MOUNTED"
        LOOPS+=(umount)
        sudo truncate -s "$((SIZE_GIB - 4))G" "$MOUNTED/pool.img"
        # Incus attaches its own loop pools with direct I/O, as isx init's pool has it.
        POOL_DEV=$(sudo losetup -f --show --direct-io=on "$MOUNTED/pool.img")
        LOOPS+=("$POOL_DEV")
    fi
    incus storage create "$POOL" btrfs source="$POOL_DEV" >/dev/null
}

# The default profile's root disk on the pool, capped at the profile's throughput.
# Containers: Incus's limits.read and limits.write on the root disk, which Incus applies as the
# container's io.max. VMs: io.max on incus.service, the cgroup QEMU runs in, for the device the
# pool sits on. Incus's own limits cannot be used for a VM: it applies them through QEMU's
# block_set_io_throttle, which fails on the virtio-blk root bus isx gives a VM ("Device does not
# have a block device backend", Incus 6.23, QEMU 11.1), so the build would not start. io.max on
# incus.service also slows the daemon's own I/O on that device, as a slow disk would.
set_limits() {   # $1 = disk, $2 = type
    local mbps bytes
    mbps=$(disk_mbps "$1")
    incus profile device set default root pool="$POOL"
    incus profile device unset default root limits.read 2>/dev/null || true
    incus profile device unset default root limits.write 2>/dev/null || true
    clear_qemu_limit
    [ "$mbps" -gt 0 ] || return 0
    if [ "$2" = vm ]; then
        [ -e "$QEMU_CGROUP/io.max" ] || die "$QEMU_CGROUP has no io.max; enable the io controller for system.slice"
        bytes=$((mbps * 1000 * 1000))
        echo "$(dev_numbers "$POOL_DEV") rbps=$bytes wbps=$bytes" | sudo tee "$QEMU_CGROUP/io.max" >/dev/null
    else
        incus profile device set default root limits.read="${mbps}MB" limits.write="${mbps}MB"
    fi
}

dev_numbers() {   # $1 = block device; prints major:minor
    local real
    real=$(readlink -f "$1")
    echo "$((16#$(stat -c %t "$real"))):$((16#$(stat -c %T "$real")))"
}

clear_qemu_limit() {
    [ -n "$POOL_DEV" ] && [ -e "$POOL_DEV" ] || return 0
    echo "$(dev_numbers "$POOL_DEV") rbps=max wbps=max" | sudo tee "$QEMU_CGROUP/io.max" >/dev/null 2>&1 || true
}

set_mode() {   # $1 = mode
    incus profile device remove default isx-bench-eatmydata >/dev/null 2>&1 || true
    incus profile unset default environment.LD_PRELOAD 2>/dev/null || true
    [ "$1" = eatmydata ] || return 0
    sudo mkdir -p "$OUT/eatmydata"
    sudo cp "$EATMYDATA" "$OUT/eatmydata/libeatmydata.so"
    sudo chmod 0755 "$OUT/eatmydata" && sudo chmod 0644 "$OUT/eatmydata/libeatmydata.so"
    incus profile device add default isx-bench-eatmydata disk source="$OUT/eatmydata" path="$LIB_DIR" readonly=true >/dev/null
    incus profile set default environment.LD_PRELOAD="$LIB_DIR/libeatmydata.so"
}

# Starts a copy of the template just built and waits until exec answers and, when asked, the
# shared library is there (a VM's agent answers before it has mounted the share).
start_probe() {   # $1 = name, $2 = path that must exist, or empty
    incus copy "$TEMPLATE" "$1" >/dev/null
    incus start "$1"
    for _ in $(seq 1 120); do
        incus exec "$1" -- test -e "${2:-/}" >/dev/null 2>&1 && return 0
        sleep 1
    done
    die "$1 did not come up with ${2:-/} within two minutes"
}

# Proves, on a probe of the given type, that the profile's throughput cap is in place (a
# container's cgroup io.max, or incus.service's for a VM, with QEMU in that cgroup) and, when
# asked, that the preload reaches an exec'd command.
check_probe() {   # $1 = type, $2 = disk, $3 = "preload" to check the preload
    local probe=isx-slow-probe maps='' iomax='' pid
    if [ "${3:-}" = preload ]; then
        start_probe "$probe" "$LIB_DIR/libeatmydata.so"
        maps=$(incus exec "$probe" -- cat /proc/self/maps 2>&1 || true)
    else
        start_probe "$probe" ""
    fi
    if [ "$(disk_mbps "$2")" -gt 0 ] && [ "$1" = vm ]; then
        # The cap is written by set_limits itself, so what needs proving is that QEMU runs under it.
        pid=$(incus query "/1.0/instances/$probe/state" | jq -r .pid)
        if grep -q '/system.slice/incus.service' "/proc/$pid/cgroup" 2>/dev/null; then
            iomax=$(cat "$QEMU_CGROUP/io.max")
        fi
    elif [ "$(disk_mbps "$2")" -gt 0 ]; then
        iomax=$(sudo find /sys/fs/cgroup -maxdepth 3 -path "*lxc.payload.$probe*" -name io.max -exec cat {} + 2>/dev/null || true)
    fi
    incus delete -f "$probe" >/dev/null
    [ "${3:-}" != preload ] || grep -q libeatmydata <<<"$maps" || die "a $1 did not preload libeatmydata; the eatmydata rows would measure nothing"
    if [ "$(disk_mbps "$2")" -gt 0 ]; then
        grep -q 'wbps=[0-9]' <<<"$iomax" || die "the $2 throughput cap did not reach the $1's io.max; the $2 rows would differ from none only by the flush delay"
    fi
}

# Times clones of --git-repo in a copy of the template, with Git's default flushes and with
# core.fsync=none, alternating which goes first. Prints CSV rows.
clone_rows() {   # $1 = disk, $2 = layout, $3 = type
    local probe=isx-slow-clone run gmodes gmode t0 c s fsync_args
    start_probe "$probe" ""
    incus config device add "$probe" isx-bench-repo disk source="$GIT_REPO" path=/srv/bench-repo.git readonly=true >/dev/null
    for _ in $(seq 1 120); do incus exec "$probe" -- test -f /srv/bench-repo.git/HEAD >/dev/null 2>&1 && break; sleep 1; done
    incus exec "$probe" -- test -f /srv/bench-repo.git/HEAD || die "$GIT_REPO did not appear in $probe within two minutes"
    for run in $(seq 1 "$RUNS"); do
        gmodes="flushes nofsync"
        (( run % 2 )) || gmodes="nofsync flushes"
        for gmode in $gmodes; do
            fsync_args=()
            [ "$gmode" = nofsync ] && fsync_args=(-c core.fsync=none)
            incus exec "$probe" -- rm -rf /root/bench-clone
            # A VM keeps its own page cache: flush it and drop it too, or the first clone alone
            # reads the repository cold.
            [ "$3" = vm ] && incus exec "$probe" -- sh -c 'sync && echo 3 > /proc/sys/vm/drop_caches'
            host_drop
            t0=$(now)
            # The share belongs to another user as the guest sees it, so Git is told to trust it.
            incus exec "$probe" -- git -c safe.directory='*' "${fsync_args[@]}" clone -q --no-local \
                file:///srv/bench-repo.git /root/bench-clone >&2
            # A VM's dirty pages stay in the guest, out of reach of the host's sync -f, so the
            # guest's own sync belongs to the clone; without it core.fsync=none would look free.
            [ "$3" = vm ] && incus exec "$probe" -- sync
            c=$(since "$t0")
            s=$(pool_sync)
            echo "clone,$1,$2,$3,$gmode,$run,$c,$s,$(awk -v a="$c" -v b="$s" 'BEGIN { printf "%.2f\n", a + b }'),,,"
            echo "  $3 clone $gmode run $run: clone ${c}s, sync ${s}s" >&2
        done
    done
    incus delete -f "$probe" >/dev/null
}

pool_written() {   # prints the bytes written to the pool's device so far (/proc/diskstats)
    local dev
    dev=$(basename "$(readlink -f "$POOL_DEV")")
    awk -v d="$dev" '$3 == d { printf "%.0f\n", $10 * 512 }' /proc/diskstats
}

# Branches of one prepared instance, each running the same offline Maven build with the root
# mounted relatime or noatime, alternating which goes first. Prints CSV rows.
atime_rows() {   # $1 = disk, $2 = layout, $3 = type
    local src=isx-slow-atime-src run amodes amode name log t0 c s w0 w1 written opts peak touched
    log="$OUT/$1-$2-$3-atime-prepare.log"
    isx branch "$src" --from "$TEMPLATE" --format plain >"$log" 2>&1 \
        || { echo "Error: isx branch $src failed, see $log" >&2; return 1; }
    # Online, through the proxy: create the application, resolve everything an offline package
    # needs, then remove what the build made, so every branch compiles from scratch.
    incus exec "$src" -- bash -lc "set -e
        mkdir -p /root/bench && cd /root/bench
        mvn -B -q io.quarkus.platform:quarkus-maven-plugin:$QUARKUS:create -DprojectGroupId=bench \
            -DprojectArtifactId=app -Dextensions=rest-jackson,hibernate-orm-panache,jdbc-postgresql,smallrye-openapi
        cd app && mvn -B -q package -DskipTests && rm -rf target
        find /root /usr /opt -xdev -type f -exec touch -a -d '3 days ago' {} +
        touch /root/atime-mark" >>"$log" 2>&1 \
        || { echo "Error: preparing $src failed, see $log" >&2; return 1; }
    isx stop "$src" >>"$log" 2>&1 || { echo "Error: isx stop $src failed, see $log" >&2; return 1; }
    for run in $(seq 1 "$RUNS"); do
        amodes="relatime noatime"
        (( run % 2 )) || amodes="noatime relatime"
        for amode in $amodes; do
            name="isx-slow-atime-$run-$amode"
            log="$OUT/$1-$2-$3-atime-$amode-$run.log"
            isx branch "$name" --from "$src" --cpu "$BRANCH_CPU" --memory "$BRANCH_MEMORY" --format plain >"$log" 2>&1 \
                || { echo "Error: isx branch $name failed, see $log" >&2; return 1; }
            # Once boot is done, so what boot reads is left out of both modes alike.
            incus exec "$name" -- timeout 120 systemctl is-system-running --wait >/dev/null 2>&1 || true
            # Per mount, so it leaves the filesystem's own options alone.
            incus exec "$name" -- mount -o "remount,bind,$amode" /
            opts=$(incus exec "$name" -- findmnt -no OPTIONS /)
            [[ ",$opts," == *",$amode,"* ]] || die "$name's root is mounted $opts after asking for $amode"
            # The build's own mark: only what is read after it is counted.
            incus exec "$name" -- touch /root/atime-build
            [ "$3" = vm ] && incus exec "$name" -- sh -c 'sync && echo 3 > /proc/sys/vm/drop_caches'
            host_drop
            w0=$(pool_written)
            t0=$(now)
            incus exec "$name" -- systemd-run --wait --pipe --working-directory=/root/bench/app \
                -- bash -lc 'mvn -B -o -q package -DskipTests' >>"$log" 2>&1 \
                || { echo "Error: the offline build in $name failed, see $log" >&2; return 1; }
            # A VM's dirty pages stay in the guest, out of reach of the host's sync -f and of the
            # pool's write count, so the guest's own sync belongs to the build.
            [ "$3" = vm ] && incus exec "$name" -- sync
            c=$(since "$t0")
            s=$(pool_sync)
            w1=$(pool_written)
            peak=$(sed -n 's/.*Memory peak: *\([^ ]*\).*/\1/p' "$log" | tail -n1)
            # Read since the build's mark and not changed since the prepare's: what the build, and
            # anything else in the guest during it, only read.
            touched=$(incus exec "$name" -- find /root /usr /opt -xdev -type f -anewer /root/atime-build ! -newer /root/atime-mark | wc -l)
            written=$(awk -v a="$w0" -v b="$w1" 'BEGIN { printf "%.2f\n", (b - a) / 1048576 }')
            echo "atime,$1,$2,$3,$amode,$run,$c,$s,$(awk -v a="$c" -v b="$s" 'BEGIN { printf "%.2f\n", a + b }'),$written,${peak:--},$touched"
            echo "  $3 atime $amode run $run: build ${c}s, sync ${s}s, $written MiB written, $touched files read anew, peak ${peak:--}" >&2
            incus delete -f "$name" >/dev/null
        done
    done
    incus delete -f "$src" >/dev/null
}

build() {   # $1 = type, $2 = log; prints the build's seconds
    local t0 type_args=()
    [ "$1" = vm ] && type_args=(--type vm)
    t0=$(now)
    isx build "$TEMPLATE" --with-parents --yes "${type_args[@]}" > "$2" 2>&1 \
        || { echo "Error: the build failed, see $2" >&2; return 1; }
    since "$t0"
}

# isx drops the flushes of a build's package installs itself (GuestFlushes, #2892): a build that
# should keep them and shows that step means the flushes rows would measure the preload as well.
kept_flushes() {   # $1 = a build's log
    # isx prints the step before it knows it can drop them, and a note when it keeps them after all.
    if grep -q 'Preparing package installs' "$1" && ! grep -q 'Package installs flush to disk as usual' "$1"; then
        die "this isx drops the guest's flushes in its own builds ($1), so the flushes rows would measure nothing; run it with an isx whose GuestFlushes.beforeTransaction returns at once"
    fi
}

pool_sync() {   # prints the seconds `sync -f` on the pool takes
    local t0
    t0=$(now)
    sudo sync -f "/var/lib/incus/storage-pools/$POOL"
    since "$t0"
}

RESULTS="$OUT/results.csv"
echo "step,disk,layout,type,mode,run,time_s,sync_s,total_s,written_mib,memory_peak,atime_files" > "$RESULTS"
for disk in ${DISKS//,/ }; do
    for layout in ${LAYOUTS//,/ }; do
        echo "==> $disk disk, $layout pool"
        make_pool "$disk" "$layout"
        for type in ${TYPES//,/ }; do
            set_limits "$disk" "$type"
            echo "  warm-up build ($type)"
            set_mode flushes
            build "$type" "$OUT/$disk-$layout-$type-warmup.log" >/dev/null
            case ",$MODES," in *,flushes,*) kept_flushes "$OUT/$disk-$layout-$type-warmup.log" ;; esac
            pool_sync >/dev/null
            case ",$MODES," in
                *,eatmydata,*) set_mode eatmydata; check_probe "$type" "$disk" preload ;;
                *) check_probe "$type" "$disk" ;;
            esac
            for run in $(seq 1 "$RUNS"); do
                # Alternate which mode goes first, so neither always follows the other's build.
                modes=${MODES//,/ }
                (( run % 2 )) || modes=$(tr ' ' '\n' <<<"$modes" | tac | tr '\n' ' ')
                for mode in $modes; do
                    set_mode "$mode"
                    host_drop
                    b=$(build "$type" "$OUT/$disk-$layout-$type-$mode-$run.log")
                    [ "$mode" != flushes ] || kept_flushes "$OUT/$disk-$layout-$type-$mode-$run.log"
                    s=$(pool_sync)
                    total=$(awk -v a="$b" -v c="$s" 'BEGIN { printf "%.2f\n", a + c }')
                    echo "build,$disk,$layout,$type,$mode,$run,$b,$s,$total,,," >> "$RESULTS"
                    echo "  $type $mode run $run: build ${b}s, sync ${s}s"
                done
            done
            if [ -n "$GIT_REPO" ]; then
                set_mode flushes
                clone_rows "$disk" "$layout" "$type" >> "$RESULTS"
            fi
            if [ "$ATIME" = 1 ]; then
                set_mode flushes
                atime_rows "$disk" "$layout" "$type" >> "$RESULTS"
            fi
        done
        # Best effort, with errexit off inside: a step that fails here must not stop the rest
        # of the teardown, and a device left behind fails the check below instead.
        teardown_pool || true
        if sudo dmsetup info "$DM" >/dev/null 2>&1; then die "could not remove $DM; tear it down by hand"; fi
    done
done

echo
echo "Medians of $RUNS runs, seconds; total is the build or clone plus sync -f on the pool,"
echo "range its lowest and highest, written the MiB the pool's device took (atime rows only):"
printf '%-6s %-6s %-9s %-10s %-10s %8s %8s %8s %15s %8s\n' step disk layout type mode time sync total range written
tail -n +2 "$RESULTS" | cut -d, -f1-5 | sort -u | while IFS=, read -r st d l t m; do
    rows=$(awk -F, -v st="$st" -v d="$d" -v l="$l" -v t="$t" -v m="$m" '$1 == st && $2 == d && $3 == l && $4 == t && $5 == m' "$RESULTS")
    printf '%-6s %-6s %-9s %-10s %-10s %8s %8s %8s %15s %8s\n' "$st" "$d" "$l" "$t" "$m" \
        "$(cut -d, -f7 <<<"$rows" | median)" "$(cut -d, -f8 <<<"$rows" | median)" "$(cut -d, -f9 <<<"$rows" | median)" \
        "$(cut -d, -f9 <<<"$rows" | sort -g | sed -n '1h;${H;x;s/\n/-/;p}')" "$(cut -d, -f10 <<<"$rows" | median)"
done
echo "Raw timings: $RESULTS"
