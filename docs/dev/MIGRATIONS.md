# Host migrations

Maintainer notes on changes an existing host needs by hand, because `isx init` only sets up new hosts.
Each section says how to tell whether a host is affected, what to change, and how to verify it.
This page is not published; once a migration is common enough for users, it moves to `docs/`.

## The Mac's VM gets more memory by default

An isx from before issue 3568 gave the VM on a Mac 40% of the Mac's RAM.
The VM gets 60% at its first start by a newer isx, without asking.
`ISX_VM_MEMORY` is no longer read, so a shell or script that exports it has no effect.

### How to tell

`isx vm status` names the configured size beside the running one while they differ.

### What to change

Nothing, to take the new default.
To keep the old size, set it in `~/.config/incus-spawn/config.yaml`; a size `ISX_VM_MEMORY` gave in MiB goes there with its unit, such as `8192MiB`:

```yaml
vm:
  memory: 40%
```

Then `isx vm restart`, which stops the running instances, applies it.

### How to verify

`isx vm status` shows one size, the one you set.

## Containers made before swap was allowed

A container branched by an isx before issue 3372 keeps the memory ceiling it was given and cannot swap.
This is about Linux hosts: on a Mac a container could always swap, and its Incus refuses a swap size.
isx does not change an existing instance's limits, so a person moves one by hand when it runs short of memory (design/instances.md "A container's ceiling is most of the host's RAM, and it may swap").

### How to tell

```shell
incus config get <name> limits.memory        # a whole number of GB, such as 9GB, is the old default
incus config get <name> limits.memory.swap   # empty means the container cannot swap
```

A ceiling given with `isx branch --memory` shows as typed, so keep it if it is yours.
Swap as a size needs Incus's `instance_memory_swap_bytes` API extension; without it, as on Ubuntu 24.04's Incus 6.0, a size is refused and there is nothing to move:

```shell
incus query /1.0 | grep -c instance_memory_swap_bytes   # 1 means the size form is supported
```

### What to change

The new default ceiling is `ResourceLimits.CONTAINER_MEMORY_SHARE` of the host's `MemTotal`, as whole MiB, and the swap is the host's `MemTotal` in MiB.
For a container on the old default, set both; for a ceiling you chose, set only the swap:

```shell
host_mib=$(( $(awk '/^MemTotal:/ {print $2}' /proc/meminfo) / 1024 ))
incus config set <name> limits.memory=$(( host_mib * 8 / 10 ))MiB limits.memory.swap=${host_mib}MiB
```

Both apply at once to a running container (checked on Incus 6.23), with no restart.

### How to verify

```shell
incus exec <name> -- cat /sys/fs/cgroup/memory.max /sys/fs/cgroup/memory.swap.max
```

The first line is the ceiling in bytes and the second the swap in bytes; a second line of `0` means the container still cannot swap.

## Containers on a Mac made before the ceiling followed the VM

A container branched on a Mac by an isx before issue 3569 has a memory ceiling worked out from the Mac's RAM.
That is more than the VM has, so it does not stop a runaway from taking the whole VM.
isx does not change an existing instance's limits, so a person moves one by hand (design/instances.md "A container's ceiling is most of the host's RAM, and it may swap").
On a Mac, `incus` reaches the VM's Incus with `INCUS_SOCKET=~/.local/state/incus-spawn/vm.incus.sock` set.

### How to tell

```shell
incus config get <name> limits.memory   # a size, such as 26214MiB or 9GB, is an old default; 80% is the new one
```

A ceiling given with `isx branch --memory` shows as typed, so keep it if it is yours.

### What to change

```shell
incus config set <name> limits.memory=80%
```

It applies at once to a running container, with no restart.
The appliance's Incus refuses `limits.memory.swap` beside it, and the container can swap without that key.

### How to verify

```shell
incus exec <name> -- cat /sys/fs/cgroup/memory.max
```

The value is about 78% of the VM's RAM in bytes, since Incus counts the VM's memory slightly low.

## Codex coordinators built without the MCP bridge

Codex coordinator registration requires `/usr/local/lib/isx/mcp-bridge.cjs` in the instance.
If an older template lacks that file, rebuild the template with the updated isx and branch a fresh coordinator.
Run `codex mcp list` in the coordinator to verify the `isx` entry.

## The CoW pool is a loop file on a btrfs host

### Why it matters

`isx init` used to create the pool with `incus storage create cow btrfs size=100GiB`, whatever the host filesystem.
Without a `source`, Incus backs it with a sparse file, `/var/lib/incus/disks/cow.img`, attached as a loop device.
On Fedora the host filesystem is btrfs, so the layout is btrfs inside a loop file inside btrfs.
Every write in an instance is copy-on-write in the pool, then the loop's write into `cow.img` is copy-on-write again in the host filesystem.
The file is not nodatacow (`C` in `lsattr`), so it fragments without bound: one host counted 2,974,635 extents for about 187 GB of data.
That host's file also showed `m` (no-compress), but Incus sets neither flag: its `ensureSparseFile` only truncates, so another host's file may be compressed by the host as well.
On that host three quarters of all NVMe writes were filesystem metadata and rewrites rather than data, about 540 GB a day with the machine mostly idle.
Since issue 1656, `isx init` creates the pool as a subvolume on a btrfs host (`CowPoolBacking`), and `isx doctor` flags a loop file on btrfs and links here.
This section is the migration for hosts set up before that, and for a host where the subvolume create failed and init fell back to a loop file.

### How to tell

```shell
incus storage show cow | grep source          # /var/lib/incus/disks/cow.img means a loop file
findmnt -no FSTYPE /var/lib/incus             # btrfs means the host could hold the pool directly
sudo lsattr -d /var/lib/incus/disks/cow.img   # no 'C' means every loop write is copy-on-write
sudo filefrag /var/lib/incus/disks/cow.img    # the extent count is the fragmentation
```

To see the amplification itself, compare what processes write with what the device receives.
Container writes are attributed to their `lxc.payload.<name>` cgroups, on the loop device (`7:0`) and on the NVMe (`259:0`).

```shell
awk '{printf "device: %.1f GB written since boot\n", $7*512/1e9}' /sys/block/nvme0n1/stat
for c in /sys/fs/cgroup/*/; do [ -r "$c/io.stat" ] && cat "$c/io.stat"; done \
  | awk '$1=="259:0"{for(i=1;i<=NF;i++) if($i ~ /^wbytes=/){split($i,kv,"="); w+=kv[2]}} END{printf "attributed: %.1f GB\n", w/1e9}'
```

The gap between the two is kernel filesystem work: btrfs metadata, commits and copy-on-write rewrites.
Measured over two minutes at idle on the host above, the device took 4.9 MB/s while every process together wrote 0.6 MB/s.

### Migration

Instances must be stopped to move.
Templates can be rebuilt instead of moved, since `isx build` reproduces them; moving keeps instance state.
Incus re-caches images in the new pool on its own.

```shell
sudo incus storage create cow2 btrfs source=/var/lib/incus/storage-pools/cow2 </dev/null

for i in $(incus list -c n --format csv); do incus stop "$i" 2>/dev/null; incus move "$i" --storage cow2; done
incus storage volume move cow/dnf-cache cow2/dnf-cache
sudo incus profile device set default root pool=cow2

incus storage show cow | grep -c '/1.0/'       # 0 once nothing uses it
sudo incus storage delete cow                  # removes cow.img
isx init                                       # points disk accounting at cow2
```

The source is the new pool's own mount path, the only path Incus accepts under its own directory, and what `isx init` uses.
Incus creates the subvolume there itself.
Keep it there: isx reads per-instance disk usage from `btrfs subvolume list` and only recognises `storage-pools/<pool>/containers/<name>`.
A subvolume elsewhere, such as `/var/lib/incus-pool`, leaves the TUI without per-template sizes and the orphan check without a listing it trusts.
`incus storage create` reads a config from stdin when stdin is not a terminal, hence the `</dev/null` in a script.

Set no `btrfs.mount_options` on the new pool.
For a path source, Incus bind-mounts it and then remounts with the pool's options, `MS_REMOUNT` without `MS_BIND`, which changes the options of the whole host filesystem until its next mount.
That makes them host tuning: choose it deliberately in [Host write tuning](#host-write-tuning), through `/etc/fstab`.
Even with none set, Incus remounts the host filesystem with its default, `user_subvol_rm_allowed`, when it mounts the pool on the host; it skips that inside a container and when the pool is already mounted.
A host migrated with an earlier version of this page, which set them, undoes it with `sudo incus storage unset cow2 btrfs.mount_options`.

Nothing in isx depends on the pool's name: `CowPoolBacking` only uses `cow` when it creates one, and the pool probe accepts any btrfs pool.
The final `isx init` rewrites the disk-accounting sudoers rule, which names the pool's mount path.
It takes the first btrfs, zfs or lvm pool Incus lists, so with another CoW pool still present, check that `/etc/sudoers.d/incus-spawn-btrfs` names `storage-pools/cow2`.
If SELinux denies Incus the new path, `sudo restorecon -R /var/lib/incus/storage-pools`.
Do not defragment `cow.img` in place instead: it would write the whole file once and fragment again immediately.
A member of `incus-admin` needs no `sudo` for the `incus` commands above.

Two leftovers can stop the move loop or the pool deletion; both were met on a host migrated on 2026-10-26.

An instance last started before a reboot or logout can refuse to move with `Missing source path "/run/user/<uid>/zmx/containers/<name>" for disk "zmx-sockets"`.
Its `zmx-sockets` device points at a directory on a tmpfs that is gone.
isx recreates it before a start (`ZmxSocketForward.ensureHostDirForStart`), but a move never reaches that repair.
Recreate it by hand and move again:

```shell
mkdir -p /run/user/$(id -u)/zmx/containers/<name> && incus move <name> --storage cow2
```

A failed `isx build` can leave a container volume with no instance behind it, such as `tpl-quarkus-failed-build` beside an instance record in state ERROR.
`isx doctor` reports the record as an instance without storage, and `incus delete` removes it.
The volume stays in the pool's `used_by` and blocks `incus storage delete`.
The storage API refuses to delete a container volume (`Storage volumes of type "container" cannot be deleted with the storage API`), so the row goes out of the database directly, after checking that no instance of that name exists:

```shell
incus admin sql global "SELECT id, name FROM instances WHERE name = '<volume>'"          # must be empty
incus admin sql global "SELECT id FROM storage_volumes WHERE name = '<volume>'"
incus admin sql global "DELETE FROM storage_volumes WHERE id = <id> AND name = '<volume>'"
```

Its data lives in the old pool and goes with it.

### Pool mount options where a loop stays

A host whose filesystem is not btrfs keeps the loop file.
`isx init` creates new loop pools with these options, and `isx doctor` offers them for an existing one, both leaving out compression where the file's filesystem is btrfs or cannot be read; by hand:

```shell
sudo incus storage set cow btrfs.mount_options user_subvol_rm_allowed,noatime,commit=300,compress=zstd:1
```

Keep `user_subvol_rm_allowed`: it is Incus's default, and a value set here replaces it.
A pool set with an earlier version of this page lacks it; `isx doctor` offers to put it back.
Incus applies a changed value at once, by remounting the pool, except when it runs inside a container.
Compression in the pool is safe where the host filesystem does not compress.
On a btrfs host leave it out: Incus marks nothing no-compress, so the host may compress the same bytes again, and such a host should move to a subvolume anyway.
The appliance already mounts its btrfs with `noatime,commit=300,compress=zstd:1` (`appliance/config.sh`).

## Host write tuning

These change the whole operating system; they are advice for a host that runs many instances.
On Linux, `isx doctor` offers to write the sysctl half below, only on a host still at the kernel's defaults and only after a yes (design/doctor.md "The host's write tuning is offered, never applied unasked").
The `/etc/fstab` half stays by hand.
Instances are throw-away scratch pads, so the trade is a few minutes of unsynced scratch lost on a crash in exchange for most short-lived files never reaching the disk.
Data that was fsynced is safe either way.

A small file costs disk twice under Fedora's defaults.
Its data pages are flushed once older than 30 seconds (`vm.dirty_expire_centisecs`), and its inode goes out with the next btrfs transaction commit, also every 30 seconds (`commit=`).
Anything that lives longer than half a minute is written, and its deletion is written too.
Neither knob costs memory: dirty pages occupy page cache either way, bounded by `vm.dirty_bytes`.

```shell
sudo tee /etc/sysctl.d/91-isx-writeback.conf >/dev/null <<'SYSCTL'
# isx: let short-lived build and agent scratch die in the page cache
vm.dirty_expire_centisecs = 60000
vm.dirty_writeback_centisecs = 3000
SYSCTL
sudo sysctl --system
```

To undo it, delete `/etc/sysctl.d/91-isx-writeback.conf` and restart the host: `sudo sysctl --system` sets only the values a file names, so it leaves these as they are.

Add `noatime,commit=300` to the btrfs lines of `/etc/fstab`, then apply without a reboot:

```shell
sudo mount -o remount,noatime,commit=300 /
sudo mount -o remount,noatime,commit=300 /home
```

Leave `vm.dirty_background_bytes` alone unless builds still show heavy writes: once that much is dirty, flushing starts regardless of age, which is what bounds a writeback stall.

Verify with `/sys/fs/btrfs/<uuid>/commit_stats` (one commit per five minutes at idle) and the device and cgroup counters above over the same window.

## Instances built from base images before fedora-44-20261009

Those images' network watchdog read the address of `eth0` with `awk`, so it restarted systemd-networkd every 30 seconds for the instance's whole life (issue 1657).
The container image has no `awk`, and a VM's NIC is not named `eth0`, so containers and VMs alike are affected.
`fedora-44-20261009` is the first release with the fix (incus-spawn-images `2f77305`, from `git tag --contains`).
`isx doctor` warns about the templates and instances still on such an image.
An affected instance shows a steady `isx-watchdog: IP mismatch: expected=<ip> current=, restarting networkd` in its journal.

```shell
incus exec <name> -- journalctl -t isx-watchdog --since -1h | wc -l    # about 120 means every run
incus exec <name> -- systemctl disable --now isx-network-watchdog.timer  # stop the loop now
```

Then rebuild the template from a current base image and branch again.

## zmx sockets shared under `$TMPDIR/zmx`

On a host with `TMPDIR` set and neither `ZMX_DIR` nor `XDG_RUNTIME_DIR`, isx used to share instance zmx sockets under `$TMPDIR/zmx` (issue 1771).
Host zmx looks in `$TMPDIR/zmx-<uid>`, so `zmx attach isx-<name>` found nothing there.
isx now uses `$TMPDIR/zmx-<uid>`, and each instance's `zmx-sockets` device is moved there the next time isx starts it.
A running instance keeps the old source until then, so stop it and open a shell on it again.
The old directory is no longer read or cleaned up by isx.

```shell
ls "${TMPDIR:?}/zmx/containers"  # instances shared under the old directory
incus stop <name> && isx shell <name>
incus config device get <name> zmx-sockets source   # must no longer name $TMPDIR/zmx
rm -rf "${TMPDIR:?}/zmx"        # once no instance's device names it
```

## zmx sockets moved out of the host zmx dir

isx used to share each instance's zmx sockets and logs under `<zmx dir>/containers/<name>`, in the host zmx dir (issue 1821).
On a host without `ZMX_DIR` and `XDG_RUNTIME_DIR` that is `/tmp/zmx-<uid>`, which another local user can make first.
The source is now `~/.local/state/incus-spawn/zmx/<name>`, and each instance's `zmx-sockets` device moves there the next time isx starts it.
A running instance keeps the old source until then, so stop it and open a shell on it again.
The old `containers/` tree is no longer read or cleaned up by isx; on a tmpfs it goes at the next reboot.

```shell
zmxdir=${ZMX_DIR:-${XDG_RUNTIME_DIR:+$XDG_RUNTIME_DIR/zmx}}
zmxdir=${zmxdir:-${TMPDIR:-/tmp}/zmx-$(id -u)}
ls "$zmxdir/containers"         # instances shared under the old directory
incus stop <name> && isx shell <name>
incus config device get <name> zmx-sockets source   # must name ~/.local/state/incus-spawn/zmx/<name>
rm -r "$zmxdir/containers"      # once no instance's device names it
```

## Host zmx older than 1.0

The built-in `zmx` tool moved from 0.8.1 to 1.0.1 (issue 2108), and 1.0 does not speak 0.8's IPC protocol in either direction.
A host zmx of 0.8 cannot reach the sessions of an instance built with 1.0, and a host zmx of 1.0 cannot reach those of an instance built with 0.8.
`zmx list` on the host shows such a session as `status=unreachable`, and `zmx attach`, `run` and `kill` wait without an error.
`isx shell` is unaffected: inside an instance the daemon and client are always the same binary.

Upgrade the host's zmx to 1.0 or later.
An instance branched before the bump keeps 0.8 until it is replaced, so rebuild its template and branch a new instance to reach its sessions from the host again.

```shell
zmx version | head -1                  # the host's zmx; 1.0 or later
zmx list | grep 'status=unreachable'   # instance sessions the host zmx cannot reach
isx build --out-of-sync                # rebuild templates whose zmx definition changed
```

## A user tool whose name is not an identifier

Since issue 1778, isx refuses a tool whose `name:` is not letters, digits, `.`, `-` and `_`, starting with a letter or digit.
That covers user tools in `~/.config/incus-spawn/tools/` and a search path's `tools/`, as well as project-local ones.
Such a tool used to load, so a host may hold one that worked: `c++`, `_internal`, `node@20` or a name with a space.
Every built-in tool and every template in incus-spawn-templates already has such a name.

### How to tell

Any isx command that loads definitions warns once per refused file, and `isx build` refuses until it is fixed.
This section is for a warning that names the `tool name`; one that names `config-namespace` is the namespace rule, which predates it.

```text
⚠ cpp.yaml: tool name 'c++' is not an identifier (letters, digits, '.', '-' and '_', starting with a letter or digit); it is skipped, and isx build refuses until it is fixed
```

```shell
isx tools list >/dev/null      # the warnings go to stderr
```

### Migration

Rename the tool's `name:`, for example `c++` to `cpp`, and the same name in every template's `tools:` entry and every tool's `requires:` entry that names it.
If the tool declares a proxy credential, its accounts live under its `config-namespace`, which the rename does not change.
Then rebuild the templates that use it with `isx build <template>`.
A template built before the rename stored the tool under its old name, and isx skips that stored definition too, so rebuild it rather than wait.

### How to verify

`isx tools list` prints the new name and no warning, and `isx build <template>` runs.

## A user tool or template with `: ` or ` #` inside quotes

Since issue 3242, isx ends an unquoted YAML value where YAML does, even inside quotes further along the line.
This affects tools and templates a person wrote, when a value does not start with a quote but holds `: ` or ` #` inside one.
A `config.yaml` or `mcp.yaml` with `: ` inside such quotes still loads as before, with two exceptions.

- In a list written on its parent's line, `- - say "a: b"` reads as a mapping.
- Inside `[...]` or `{...}`, as in `[say "a: b"]`, isx refuses the file and says `nested mapping in single-line value`.
  Until it is fixed, isx ignores every setting in that `config.yaml`, or refuses what depends on that `mcp.yaml`.
  Put quotes around the whole item: `['say "a: b"']`.

A hand-written ` #` is cut in these two files too, as described below, and the next command that saves `config.yaml` writes the shorter value, so the rest of the text is lost.
Look for such a line, and quote it, before you run `isx init` or `isx account` with the new version.

- With `: `, as in `- sed -n 's/^Main-Class: x//p' f`, the item reads as a mapping, and isx refuses the file and names the item.
- With ` #`, as in `- sed -i 's/ #.*//' /etc/foo.conf`, the item is cut to `sed -i 's/`, and **isx does not report it**: the command fails in the build, or does something else.
- A list in a list on one line, as in `- - 'a: b'`, reads as a mapping even when the text is quoted, which is a fault in jjq 0.3.1 (Hyperfoil/jjq#338).
  Write the inner list on its own lines, below a `-` alone.

### How to tell

`isx templates validate <file>` and `isx tools validate <file>` report the first kind.
For the second, look at each line this lists, in your definitions and in each search path's:

```shell
grep -rnE "^ *(- +)*([^ \"'#]+: +)?([^\"'# |>-]|-[^ ]).*[\"'].* #" --include='*.yaml' --include='*.yml' ~/.config/incus-spawn
```

It also lists lines inside a `|` block, and lines where every quote closes before the ` #`, and those are fine.

### What to change

Quote the whole value, or put it in a block, where nothing needs escaping:

```yaml
run:
  - |
    sed -i 's/ #.*//' /etc/foo.conf
```

Then rebuild the templates that use it with `isx build <template>`.

## Shell completion installed before `isx instances` was removed

Completion scripts generated by releases before issue 1036 list instance names with `isx instances`.
That command was deprecated then and is now removed (issue 1802).
Such a script fails quietly: it sends the error to `/dev/null`, so `isx shell <Tab>` and the like offer no instance names.
Only a script saved to a file is affected; `eval "$(isx completion <shell>)"` in a shell's startup file regenerates it each time.

```shell
grep -l 'isx instances' ~/.zsh/completions/_isx ~/.local/share/bash-completion/completions/isx ~/.config/fish/completions/isx.fish 2>/dev/null
```

That covers the paths `isx completion --install` suggests; grep a script saved anywhere else, such as another `$fpath` entry, the same way.
Regenerate each file it lists with the command `isx completion --install` gives for that shell, for example `isx completion zsh > ~/.zsh/completions/_isx`.
Then open a new shell and check that `isx shell <Tab>` offers your instances.

## Shell completion saved before it asked isx

Since issue 1842, the bash, zsh and fish scripts answer every TAB with `isx --aesh-complete`, as the PowerShell one already did.
A script saved to a file by an earlier release still works: it calls `isx account list --completion` and `isx account add --completion`, which stay for it.
But it keeps its own lists of commands and options, so it misses what later releases add, and its zsh version completes nothing after `isx init`, `isx update-all` or `isx mcp`.

```shell
grep -L 'aesh-complete' ~/.zsh/completions/_isx ~/.local/share/bash-completion/completions/isx ~/.config/fish/completions/isx.fish 2>/dev/null
```

Each file it lists is an old script; regenerate it as in the section above, then check that `isx mcp --<Tab>` offers `--caller-instance`.
Once no saved script calls them, the two `--completion` flags can go.

## Every config.yaml holds auto-clone-repos

The `auto-clone-repos` setting is retired (issue 1789), because no command cloned a missing host checkout any more.
Every isx release before then, through v0.5.0-dev.1, wrote the key on each save, so nearly every `config.yaml` holds it, usually as `auto-clone-repos: ""`.
Finding it does not mean anyone set it.
isx ignores its value, whatever it is, and the file still loads.
A save keeps the line as written.

Nothing has to change: the line may stay or be deleted.
Builds behave as before, since the clone path it governed had no caller left.
A host checkout of a template's repository is made by hand, such as `git clone <url>` in a directory of `host-paths`.
`isx update-all` fetches the checkouts that exist, and existing shallow checkouts an earlier isx cloned keep their managed depth.

## A coordinator controls nothing until its template lists what it may

Before issue 1812, an instance branched with `--mcp-client` could use every template `templates` in `mcp.yaml` approves.
It now uses only those that its own template's `coordinator.control-over` lists as well, and none when that lists none.
There is no compatibility path: the feature had almost no users.
When such a coordinator next connects, the workers it held are released as orphans, and destroyed after `orphan-grace-hours` unless adopted.
List the templates before upgrading, or adopt the workers within that time.

### How to tell

`isx doctor` warns `Coordinator <instance>` for each coordinator that controls no template, including one branched with `--mcp-client` from a template with no `coordinator:` block.
It also warns `Coordinator template <name>` for a template that declares `coordinator:` without a usable list.
A coordinator's own `list_templates` comes back empty with a `scope_note` naming the file to edit, and `create_instance` refuses with the same.
The TUI's instance details show `MCP control: nothing` for it.

### What to change

In the definition of the template the coordinator was branched from, list what it may control:

```yaml
coordinator:
  control-over: [tpl-java, tpl-dev]
```

Only the templates also under `templates` in `~/.config/incus-spawn/mcp.yaml` count.
A non-empty list also makes every branch of that template a coordinator by default; `isx-control-capability: false` beside it keeps them plain unless chosen.
Nothing needs a rebuild or a restart: `isx mcp` reads the definition on every call.

### How to verify

`isx doctor` no longer warns for that template, and the coordinator's `list_templates` lists the templates.

## UFW forward rules written into the stock COMMIT comment

On ufw's stock `before.rules`, `isx init` used to write its forward block into the comment above the `*filter` section's `COMMIT` (issue 1932).
The text left after the block is not valid `iptables-restore` input, so ufw could not load its rules and the host dropped loopback and reply traffic.
ufw may also have disabled itself, so `isx init` stops at "UFW is not active" before reaching its repair.
An affected file names the block right after `the '`:

```shell
sudo grep -c "the '# BEGIN incus-spawn-forward" /etc/ufw/before.rules   # 1 means affected
sudo perl -0pi -e 's/(?<=the \x27)# BEGIN incus-spawn-forward\n.*?# END incus-spawn-forward\n//s' /etc/ufw/before.rules
sudo grep -n "the 'COMMIT' line" /etc/ufw/before.rules                   # the comment is whole again
sudo ufw enable && isx init                                               # init writes the block before COMMIT
```

An `isx init` with ufw still active repairs the file by itself.
`isx doctor` names an affected file under "UFW forward rules", whether ufw is active or not.

## A config directory made group-writable under a umask of 002

isx used to create `~/.config/incus-spawn` with the login umask, so a umask of 002 left it group-writable.
That is Ubuntu's default for a user with a private group (`pam_umask` with `USERGROUPS_ENAB yes`), and Fedora's.
The proxy and `isx build` accept group write on that directory only when its gid equals the user's uid (issue 2136).
So a host whose user has a gid other than their uid, such as `ubuntu` (uid 1000, gid 1001) on Ubuntu's cloud images, fails every build with `Cannot use credential proof host key: is in ~/.config/incus-spawn, which others can write to (chmod go-w it)`.
isx now creates the directory without group write, whatever the umask, but it never repairs an existing one: group write it already had may have been used.

### How to tell

```shell
stat -c '%A %U:%G (gid %g, uid %u)' ~/.config/incus-spawn
```

A `w` in the group or other position, with a gid other than the uid, is affected.

### What to change

Look for anything you did not put there, then remove the write bits:

```shell
ls -la ~/.config/incus-spawn
chmod go-w ~/.config/incus-spawn
```

### How to verify

`stat` shows `drwxr-xr-x` (or narrower), and `isx build tpl-minimal` gets past the credential proof host key.

## The btrfs sudoers rule from before issue 2061

Since issue 2061, isx sets a btrfs pool's `drop_subtree_threshold` to 0 before each delete and settles the pool after it, so that a bulk delete no longer slows the branches after it for minutes.
On Linux that takes three more entries in `/etc/sudoers.d/incus-spawn-btrfs`, which `isx init` writes.
A rule written before then lacks them, and isx keeps working without them: deletes behave as before, and `isx doctor` notes "Deletes slow down later branches".
Re-run `isx init` to rewrite the rule:

```shell
isx init
sudo cat /etc/sudoers.d/incus-spawn-btrfs   # ends with: /usr/bin/tee /sys/fs/btrfs/<uuid>/qgroups/drop_subtree_threshold
```

The entry names the pool's filesystem by its UUID, so a pool re-created later needs `isx init` again.
On macOS the appliance's agent does the same, and an appliance from before then answers neither verb, so deletes behave as before until the appliance is updated.

## Antigravity CLI templates built before the gemini mode stamp

### Why it matters

Antigravity CLI runs in an API key mode or a Google account mode, set from the instance's `gemini` account.
Builds before the fix stamped no `gemini` identity, so nothing records which mode a template or instance has.
On such an instance `isx account set <instance> gemini=<account>` moves the credential but leaves `agy` in its old mode.
A Google account then gets API key requests, which the proxy now refuses with a 403 that names the account.

### How to tell

```shell
incus config get <template-or-instance> user.incus-spawn.account-identity.gemini   # empty means built before the stamp
```

Only templates whose tools include `antigravity` matter; for the rest the missing stamp changes nothing.

### What to change

Rebuild each such template with `isx build <template>`, and branch new instances from it.
For one instance that has to keep its state, delete the `"modelProvider"` line from `~/.gemini/antigravity-cli/settings.json` as agentuser to put `agy` in the Google account mode by hand.
That instance still lacks `/etc/profile.d/isx-zz-antigravity.sh`, so after a proxy restart, a copy or `isx account reset-proofs`, `agy` asks to sign in again.

### How to verify

`incus config get <template> user.incus-spawn.account-identity.gemini` prints `google` or `api-key`.
In a new instance on a Google account, `~/.gemini/antigravity-cli/settings.json` has no `modelProvider`, and `/etc/profile.d/isx-zz-antigravity.sh` exists.

## Antigravity CLI 1.5.30 or later signed in to Google before isx kept its sign-in

### Why it matters

Before issue 3805, isx did not know the OAuth client Antigravity CLI signs in with since 1.5.30.
On a `gemini` account of `type: google`, that sign-in left Google's real tokens in the instance, and every new instance asked for its own.
A newer isx does not remove a real token from an instance that has one.

### How to tell

In an instance on such an account:

```shell
grep -L isx_ ~/.gemini/antigravity-cli/antigravity-oauth-token*   # a token file it names holds a real token
```

The empty `antigravity-oauth-token-unified-session` is listed too and holds nothing.

### What to change

Rebuild each template that has the `antigravity` tool with `isx build <template>`, and branch new instances from it.
Destroy the affected instances, or run `/logout` in their `agy` and stop using `agy` there.
Do not sign in again from an instance built before the change: it keeps the old login script, which does not update the new token file.
Its `agy` would stop working after a day, or as soon as the proxy restarts.
Then remove Antigravity's access at <https://myaccount.google.com/connections>, which ends every token it issued, and sign in once from a new instance.

### How to verify

After one sign-in, `agy` in a second new instance opens signed in, and the token files of both hold `isx_`.

## Container templates built before the noatime mount hook

### Why it matters

Since issue 3026, `isx build` gives every container template a mount hook in its `raw.lxc` that remounts the root `noatime` before the container's init runs.
The setting lives on the template, so a template built before that keeps a `relatime` root, and so does every branch of it.
Its branches then write a new read time into their disk for each file they read first, which is what the hook saves.
Nothing breaks: such a template behaves as every container did before.

### How to tell

```shell
incus config get <template> raw.lxc       # no lxc.hook.mount line means built before the hook
incus exec <instance> -- findmnt -no OPTIONS /   # relatime rather than noatime in a branch of it
```

VM templates are not affected: their fstab mounts the root `noatime`, and they have no `raw.lxc`.

### What to change

Rebuild each such template with `isx build <template>`, or all of them with `isx build --out-of-sync`, which rebuilds every template an older isx built.
`isx update-all` and `isx project update` do not add the hook: they keep the `raw.lxc` the template had (issue 3150).
An existing instance keeps its own `raw.lxc`; branch it again from the rebuilt template to get the hook.

### How to verify

`incus config get <template> raw.lxc` prints `lxc.cap.drop =` and an `lxc.hook.mount` line.
In a new branch, `findmnt -no OPTIONS /` shows `noatime`.

## A Linux CI runner whose template took GraalVM from incus-spawn-templates

Since issue 2730, `tpl-isx-ci-linux` takes isx's built-in `graalvm` tool, GraalVM Community Edition.
docs/dev/LINUX-CI-SETUP.md used to list `~/incus-spawn-templates` in `searchPaths` beside the runner's definitions.
A search path's `graalvm` overrides the built-in without a warning, so a server set up that way still builds the template on that repository's GraalVM.

### How to tell

```shell
isx tools show graalvm   # its source is built-in, not tools/graalvm.yaml
```

### Migration

Remove `~/incus-spawn-templates` from `searchPaths`, or pull a checkout of it that no longer defines `graalvm`.
Then rebuild the template with `isx build tpl-isx-ci-linux`.

### How to verify

A `unit-tests` job on the server prints `/opt/graalvm` as its GraalVM home in its "Use the instance's GraalVM" step.

## A failed build an older isx kept without its type

Until #3224, a failed build was renamed to `<template>-failed-build` first and typed as a failed build after, and that second write could fail.
Since #3224, `isx clean` and `isx doctor` find failed builds by that type, so they no longer list such an instance.
The template's next failed build still replaces it, by the `building` lineage it kept.

### How to tell

```shell
incus list --format csv -c n | grep -- '-failed-build$' | while read -r n; do
  printf '%s %s\n' "$n" "$(incus config get "$n" user.incus-spawn.type)"
done
```

A name with an empty type, or one other than `failed-build` and `clone`, is affected when `incus config get <name> user.incus-spawn.untrusted-lineage` prints `building`.

### What to change

Run `isx destroy <name>` for each affected instance once nothing in it is needed.

### How to verify

`isx clean` and `isx doctor` list no failed build of that name, and `incus list` no longer shows it.
