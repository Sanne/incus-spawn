# VM Appliance Design

A minimal Alpine Linux VM image with Incus pre-installed, built from a declarative recipe. Serves two purposes:

1. **Integration testing on CI** -- boots in GitHub Actions via QEMU/KVM to validate the full system (Incus daemon, networking) rather than mocking
2. **macOS support** -- runs as an invisible Linux VM via Apple Virtualization.framework so macOS users get native Incus containers

## Build Pipeline

`build.sh` avoids tools that require block devices or KVM. The entire build runs inside a chroot, making it portable across CI runners, containers, and bare metal:

1. Download the Alpine Linux minirootfs from the official CDN, refused unless it matches the sha256 `build.sh` pins for its arch (#2045)
2. Extract rootfs to a temporary directory
3. Upgrade the minirootfs's packages via chroot (`apk upgrade`), so the branch's security fixes since the point release reach the image
4. Copy overlay files (`root/`) into the rootfs, then install packages (`apk add --no-cache`)
5. Replace `incusd` with one built from the `INCUS_VERSION` release tarball plus the backports in `incus/` (see below)
6. Run `config.sh` to strip bloat and configure the appliance
7. Clean stale state (`/run/*`, `/var/lib/incus/*`) to prevent PID/lock file issues on first boot
8. Pack the rootfs into a zstd-compressed tarball (`rootfs.tar.zst`)
9. Build a custom minimal kernel from vanilla kernel.org source (`kernel/build-kernel.sh`)

Output artifacts: `vmlinuz` (~10.5 MB on aarch64, ~5 MB on x86_64), `rootfs.tar.zst` (~30-40 MB). No initrd.

The two kernel sizes are not a configuration difference: x86_64's `bzImage` decompresses itself at boot, while aarch64's `Image` target is raw -- arm64 has no self-decompressing equivalent, so `CONFIG_KERNEL_ZSTD` is meaningless there and kconfig drops it. The build therefore leaves aarch64 uncompressed (Virtualization.framework and QEMU both want a plain `Image`) and `release.yml` gzips the kernel for distribution instead, roughly halving exactly the download macOS users make (~11 MB to ~5 MB; the absolute figures move with the compiler, the ratio does not). `VmManager.downloadKernel` gunzips it on the way into `~/.isx`. x86_64 is gzipped too, purely so both arches use one asset name and one code path -- its bzImage is already zstd-compressed internally, so the second pass buys about 1%.

No disk images are created during build -- the tarball is unpacked into a btrfs disk image on first use (see Disk Lifecycle below).

### Incus backports (`incus/`)

The appliance installs Alpine's LTS `incus` packages (#2935), and needs fixes Alpine's incusd lacks. The 7.0.2 LTS release, which Alpine's incusd is built from too, carries the fixes for crafted images that read or write host files through symlinks (rootfs, `exec-output`, `metadata.yaml`, `backup.yaml`; #2104), and lxc/incus@2cb2549, which stops one local client that has sent fewer than 8 bytes from stalling every API request behind it (#1313, design/macos-and-vms.md "One silent connection can wedge the whole API"; through vfkit, whose lost closes left such a client open, the stall lasted until the forwarder's 180 s backstop). What it lacks are the advisories below, carried as `incus/*.patch`. So `build.sh` installs Alpine's packages as before, pinned to `ALPINE_INCUS_VERSION` with apk's `~` (any revision of that release, nothing else), and then replaces `/usr/sbin/incusd`, the only file Alpine's `incus` package ships, with one built from `INCUS_VERSION`. `incus/build-incusd.sh` builds it in a second, throwaway Alpine chroot of the same release, so it links against the same musl, lxc and cowsql and the Go toolchain never reaches the image. The source is the release's tarball from linuxcontainers.org, refused unless it matches `INCUS_SHA512`; that sum is taken from the tarball whose `.asc` verifies against Stéphane Graber's key, never from a build log. The tarball vendors every Go module, and the build runs with `-mod=vendor` and `GOPROXY=off`, so nothing else is downloaded. Otherwise it mirrors Alpine's APKBUILD: the `libsqlite3` tag, the same cgo flags, abuild's GOFLAGS and LDFLAGS, and stripped (`-s -w`; `config.sh`'s `strip` finds no `strip` in the image).

Every `incus/*.patch` is applied. Each but `0028` and `0029` is an upstream `stable-7.0` commit, unchanged but for the one marked adapted below, for an advisory 7.0.2 does not fix but the appliance is exposed to: GHSA-v736-5xp3-jghf (a container impersonating another through a forged cgroup name on the guest API, `/dev/incus`, which 7.0.2's backported cgroup fallback opened and 7.0.0 did not have), GHSA-5pgx-q9xx-j3qv (special files, hard links or symlinks in an image's or backup's metadata) and GHSA-3wxw-5gh2-j2x2 (three commits: 7.0.0 and 7.0.2 parse a `config.json` in *any* image's metadata as an OCI spec, so its mounts and environment reach the LXC config, where a line break injects directives such as a hook running as root). A project-local template can import its own image, so a crafted image is reachable here, without isx ever using OCI images. Incus 7.7's batch of advisories (#2739) adds the commits from `incus/0006` on, each for something an instance or a crafted image reaches with no Incus API access other than isx's own calls, but for `0006`, whose route needs glibc (below). Three advisories are carried whole. GHSA-63p9-v6jg-fvvp is a guest API connection answered as another instance once its caller's pid was reused there (adapted: only `GetPeerPidfd` of the `ucred.go` hunk). GHSA-48vp-j46r-q79m is an instance moving a neighbour's bridge forwarding entry to its own port despite `security.ipv4_filtering`, and so receiving its inbound frames (its netdev chain needs two kernel options, below). GHSA-xw8w-vwh3-9w5v is the file API helper opening whatever was at a path, so a device node or FIFO in a stopped container received or hung isx's own pushes (`/etc/machine-id`, the network file). The others are carried in part, each commit for one route. From inside an instance: GHSA-28m6-7v43-rr8m's file API helper resolving locale data and name-service modules from the instance's root (that route needs glibc, and this incusd links musl, which loads neither, so it is carried for the locale pin and the early lookups it adds); GHSA-fg2p-r659-c4q8's 802.1ad-tagged frames past `security.ipv4_filtering` on a NIC whose ACL has an allow rule, as the `--proxy-only` ACL does, and another instance's DNS name taken over with forged DHCP; GHSA-v855-hxm9-5pwg's malformed DHCP lease that crashes incusd, and a failed accept, such as EMFILE once an instance's guest API connections hold incusd's descriptors, ending the local socket's accept loop for good; and four of GHSA-23fc-ggg4-5r2r's unbounded reads (a guest API body or command line, a container's interfaces and addresses, an instance's os-release file). Through a crafted image: GHSA-mmh3-jfjc-6vc2's liblxc config file at the top of the image's volume, loaded as the container's own configuration; GHSA-28m6-7v43-rr8m's DHCP helper PID file at the top of the volume, which every stop read whole, following a symlink; GHSA-f886-r3x9-fp2r's device nodes outside `/dev`, which container root could open because 7.0.2 sets up the devices cgroup only for privileged containers; GHSA-42x8-664j-84w8's metadata files read whole, and template targets that are not regular files rendered; and five of GHSA-v855-hxm9-5pwg's (templates rendered without bound, metadata without properties or with a null template entry crashing incusd, and xz unpacking without a memory limit, which the appliance's GNU tar and XZ Utils accept). The devices cgroup now denies every container all devices but Incus's default list, which keeps `/dev/fuse` and `/dev/net/tun`, and the ones its devices add; Incus 7.7 and later do the same on a Linux host. Not carried: GHSA-hw96-p258-g4jg (`environment.*` keys and an OCI image's `Env` reaching the root start helper), since isx sets `environment.*` only for GUI passthrough, from the host's own variables, and never uses OCI images. GHSA-28m6's syscall interception fixes are not carried either, since isx enables `security.syscalls.intercept.setxattr` only on Linux, nor GHSA-f886's check of a symlinked block file, which only VM images and block volumes unpack. The rest of the batch, the other commits of the partly carried advisories included, needs restricted projects, the HTTPS listener, VMs, OCI images, OIDC, buckets, ZFS, OVN, physical NICs, clustering, `incus rebuild`, a local user on the host other than root, or an Incus API client other than isx, none of which the appliance has. The packaged client, `incus-client`, is Alpine's build of the same release: `isx-agent` and `rcK` use it for listings and shutdown on the local socket. Alpine's `incus-feature` line is not used: it moves to each new feature release, so its client would not match the daemon and every new one would break the build. No `incus-agent` is installed.

`incus/0028` is isx's own change, not a backport, and the one patch for speed (#3199). incusd serves the file API through an SFTP client of its own, connected to the container's `forkfile` server, and left that client at pkg/sftp's 32 KiB packet while the server sends 128 KiB; every packet costs incusd and `forkfile` several system calls and wakeups. With 128 KiB packets a push costs incusd about half the CPU, and on the VM's few vCPUs that CPU is part of what a push from a Mac waits on (docs/dev/PERFORMANCE-NOTES.md "How isx uses Incus on the transfer path (issue #3199)"). It changes only the container driver's client: a download still reads 32 KiB at a time, and the appliance runs no VMs. What it gives up is that the appliance's file API no longer matches a stock incusd's, which no isx code depends on. Remove it once `INCUS_VERSION` is a release that sets the packet itself.

`incus/0029` is isx's own change too: it lets `incusd` run where the OOM killer cannot take it, while what runs in the containers stays killable ([The daemons' memory](#the-daemons-memory), #3565).
Remove it once `INCUS_VERSION` is a release that resets the score itself.

What was built is recorded in `/etc/isx-incus`: the package and its revision, the source and its sha512, each patch with its sha256, and the Go version. The smoke test prints it to the console, and checks the behaviour lxc/incus@2cb2549 fixes on both arches; `build-incusd.sh` fails the build if a patch does not apply. When a 7.0 release contains a patch's commit (all of them but `0028` and `0029` are on `stable-7.0`, so the next one, which is not out yet), bump `INCUS_VERSION` and `INCUS_SHA512` to it and delete the patch; a release that still lacks one needs it rebased instead. `0028` and `0029` go only once a release does the same itself, and are rebased onto each bump until then. A new Incus in the pinned Alpine release fails the build at `apk add`, and then `ALPINE_INCUS_VERSION` follows it. The upstream watch moves `INCUS_VERSION` alone, so the two are the same LTS line but not always the same release. 7.0.2 has the same database schema as 7.0.0, so an existing appliance disk upgrades in place and an older appliance can still open it.

## Custom Kernel

The appliance uses a custom kernel built from vanilla kernel.org source (`kernel/build-kernel.sh`). Every required driver and subsystem is compiled built-in -- there are no loadable modules and no initrd. The kernel boots directly to the root filesystem.

### Kernel source is pinned by checksum

`build-kernel.sh` downloads `linux-<version>.tar.xz` from cdn.kernel.org only and refuses it unless it matches `KERNEL_SHA256`, pinned next to `KERNEL_VERSION` (#1128). The check runs on a cache hit too, since CI restores the cache dir from earlier runs, and a tarball that fails it is deleted. There is no fallback mirror: the GitHub archive of a stable tag is a different tarball (a `.tar.gz` generated from git) that would need its own pinned sum. A version bump updates both lines, and the sum comes from kernel.org's signed `sha256sums.asc` (`https://cdn.kernel.org/pub/linux/kernel/v<major>.x/sha256sums.asc`, signed by the kernel.org checksum autosigner), never from a build log. CI keys its kernel-source cache on the sum as well (see `.claude/rules/ci.md`). `update-kernel-pin.sh` does that verification: `bump` writes both lines from the signed file, which it checks against the committed `kernel.org-autosigner.asc` and its pinned fingerprint, and `check` fails a pin that differs. The upstream watch proposes a bump, checking kernel.org every six hours (design/macos-and-vms.md "Kernel updates", design/upstream.md "The model").

### Config Fragments (`kernel/isx.config` + `kernel/isx-<arch>.config`)

Applied on top of `allnoconfig`. `build-kernel.sh` concatenates the shared `isx.config` with the matching `isx-x86_64.config` or `isx-aarch64.config` and passes the result as `KCONFIG_ALLCONFIG`; the arch fragment comes last so it can override a shared default.

The split exists because a single fragment can only express the *union* of both arches. That was not merely untidy: `CONFIG_SERIAL_8250=y` applied cleanly on aarch64 even though no aarch64 target has a 16550 UART, because `serial8250_isa_init_ports()` registers `CONFIG_SERIAL_8250_NR_UARTS` ports whether or not hardware answers -- leaving `/dev/ttyS0..3` as backing-less stubs that accept writes and drop them. Options genuinely absent on the other arch also produced a WARN line per build, which trained readers to ignore the validator. With the split, aarch64 warns only about options arm64 forces on regardless, and x86_64 reports `0 skipped`.

**The phantom-tty hazard is not solved by the split, and must not be assumed away.** x86_64 legitimately keeps the 8250 driver, so `/dev/ttyS0..3` stubs still appear there -- including on any x86_64 VM whose real console is `hvc0`, as it is under `isx-vm` on Apple silicon. Any code that needs the *actual* console therefore reads the `console=` token from `/proc/cmdline` rather than taking the first tty node that exists; `incus-spawn-diag` and `incus-spawn-smoke-test` both do.

Writing to a stub fails differently per arch, and neither way is recoverable:

| | phantom `/dev/ttyS0` open | consequence |
|---|---|---|
| aarch64 | succeeds | every write silently discarded |
| x86_64 | fails | `exec >` error exits the script; under `rcS`'s `set -eu` the boot aborts before `ISX READY` |

Both were measured under QEMU against the shipped kernels. The reason this is worth a rule rather than a comment is that the loudest symptom is an absence: `diag.sh` boots the VM with `isx.diag` and polls its console log for an `=== end diagnostics ===` sentinel, so a dump sent to a stub means a 60-second wait and an empty report -- from the one tool you reach for when the VM will not boot.

**Enabled (built-in)**:
- **Virtio**: PCI, MMIO, block, network, console, balloon, vsock (host↔VM API tunnel)
- **Filesystems**: btrfs, overlayfs (Incus containers), fuse (lxcfs), tmpfs, procfs, sysfs, devtmpfs
- **Networking**: TCP/UDP/IPv4/IPv6, UNIX sockets, packet sockets, bridge (with VLAN filtering), veth, macvlan, 802.1Q VLANs, netfilter/iptables (NAT, REDIRECT, CHECKSUM, MASQUERADE, conntrack, connection marks, the raw table), nftables `bridge` family (`CONFIG_NF_TABLES_BRIDGE`, which enforces `security.ipv4_filtering`) with bridge conntrack (`CONFIG_NF_CONNTRACK_BRIDGE`, for the proxy-only ACL; see below), nftables `netdev` ingress hooks (`CONFIG_NF_TABLES_NETDEV`, `CONFIG_NETFILTER_INGRESS`, for the source MAC filter; see below)
- **Container isolation**: all namespace types (including time), cgroups v2 (cpu with CFS bandwidth, io with iocost, memory with zswap, pids, cpuset, hugetlb), seccomp
- **Console**: HVC (hvc0, `isx-vm`) shared; serial 8250 (ttyS0) on x86_64 only, AMBA PL011 (ttyAMA0) on aarch64 only. No virtual terminals (`CONFIG_VT=n`) -- there is no display adapter or keyboard, so VT could only bind the dummy console while publishing 64 unusable `/dev/tty0..63` nodes and dragging in the input core that `drivers/tty/Kconfig` selects with it. Every boot path passes an explicit `console=`.
- **Block**: loop devices (Incus btrfs storage pool)
- **Memory**: compaction, migration and swap, and transparent huge pages in `madvise` mode (#2858). Only memory a process marks with `madvise(MADV_HUGEPAGE)` gets huge pages, as a JVM started with `-XX:+UseTransparentHugePages` marks its heap; every other process keeps 4 KB pages. `always` would give them to every process, with the resident growth and the compaction stalls under memory pressure that come with that, so it is not the default; Fedora's own kernel makes the same choice. The VM base image's kernel reads this fragment too, so a VM instance has them the same way once its base image is built from a commit that includes it. What they cost the kernel image, and that they apply only to marked memory, are measured in docs/dev/PERFORMANCE-NOTES.md "Transparent huge pages: the kernel, and JVM builds on Linux". No tool or template turns the JVM flag on, since on a Linux host it bought a build little or nothing for more compaction and a higher peak RSS (the same section).
- **Memory pressure**: the multi-gen LRU, on from boot, for its thrash guard, and pressure-stall information (PSI). See [When the VM runs out of memory](#when-the-vm-runs-out-of-memory).
- **System**: POSIX timers, file locking, BPF JIT, audit

**Stripped at compile time**:
- All hardware drivers except virtio (no SCSI, SATA, NVMe, USB, GPU, sound, wireless, bluetooth, input, I2C, SPI, GPIO, DMA, IOMMU, hwmon, media, InfiniBand, firewire, thunderbolt, NFC). Measured on aarch64, all of `drivers/` is ~1 MB of a ~10.5 MB image, and `drivers/net/` is 131 KB holding exactly virtio_net, tun, veth, macvlan, net_failover and loopback -- there are no vendor NIC drivers to remove. What remains beyond virtio and the console is force-`select`ed by `arch/arm64/Kconfig` (POWER_SUPPLY, GIC v2/v3/v5, COMMON_CLK, OF) and cannot be turned off from a fragment. The image's weight is in `net/` (2.5 MB), `kernel/` (2.5 MB) and `fs/` (2.0 MB, of which btrfs is 1.0 MB), not drivers.
- Virtual terminals (`CONFIG_VT`), which also removes the input core
- CPU mitigations (`CONFIG_CPU_MITIGATIONS=n`) -- trusted appliance VM; untrusted workloads are isolated in Incus containers. The symbol only takes on x86_64, but aarch64 ends up close to it regardless: KPTI and the BHB mitigation are not compiled in there either. What remains is per-CPU rather than per-build (see Config Validation)
- All filesystems except btrfs, overlayfs, fuse, tmpfs, proc, sysfs, devtmpfs
- All network protocols except TCP/UDP/IPv4/IPv6/UNIX/packet/netlink
- Module support, initrd support, kexec, hibernation, suspend, RAID/MD/DM

### The VM base image's kernel (`build-kernel.sh vm`)

The same script builds a second kernel, for the VM base image (#1255): `build-kernel.sh vm [output-dir] [arch]` concatenates `isx.config`, `isx-<arch>.config`, `vm.config` and `vm-<arch>.config`, in that order, so a vm fragment can override an appliance default. The role defaults to `appliance`, and a `vm` build without an output directory writes to `appliance/build/vm-kernel`, never `appliance/build`: `build.sh` reuses a `vmlinuz` found there, and the vm kernel does not boot the appliance. The older `build-kernel.sh [output-dir] [arch]` form still builds the appliance kernel; the appliance never reads a vm fragment, and the appliance image's CI cache key leaves them out. The expected validation applies every option its four fragments set, with `0 skipped`. A `vm` build also writes `modules.builtin`, `modules.builtin.modinfo` and `kernelrelease` beside the `vmlinuz`: the image build (incus-spawn-images `build-vm-scratch.sh`, once its pin includes this) installs the first two in `/usr/lib/modules/<kernelrelease>/` and runs `depmod` there, so `modprobe` of a built-in driver succeeds. A `vm` build also fails when any option of its fragments does not apply, the appliance pair's included, where an `appliance` build only warns: the VM kernel relies on `isx.config` too, for instance on its conntrack and raw-table options for rootful Podman and Docker (#2003, #2005). Incus checks `modprobe vhost_vsock` before it runs VMs, and a built-in `vhost_vsock` has no `/sys/module` entry it could find instead.

The VM kernel is an EFI application: the firmware (OVMF, AAVMF) starts it from the ESP as `EFI/BOOT/BOOTX64.EFI` (`BOOTAA64.EFI`), with no boot loader, no initrd and no modules. `vm.config` adds an ext4 root, the GPT partition names the kernel resolves `root=PARTLABEL=isx-root` from, autofs, nested KVM with vhost-net and vhost-vsock, and 9p for the Incus agent's config share. Building a template with isx on it added three more (#1255, step 4): writes to the mounted root, which `resize2fs` needs to grow it online; PCIe and ACPI PCI hotplug, without which a running VM never lets go of a disk device Incus detaches; and the ACPI power button with evdev, which a stop without `--force` presses. Testing on that image under Incus found three more options, and the index above (#1255): `PCI_MSI`, without which every virtio device shares one legacy interrupt line and the agent's 9p copy of `incus-agent` took 5.1 s instead of 0.9 s; and, on x86_64, `KVM_IOAPIC` and `KVM_SMM`, which default to y but `allnoconfig` turns off, and without which a nested Incus cannot create a VM, or a Secure Boot one. `vm-x86_64.config` adds the EFI stub with its handover protocol and the vendor KVM drivers; `vm-aarch64.config` adds ACPI, which AAVMF describes the machine with, and the EFI RTC. Each arch fragment builds the command line in and makes it the only one (`CMDLINE_OVERRIDE`, `CMDLINE_FORCE`), since nothing else passes one. What is deliberately absent (modules, device-mapper, XFS, NVMe, VFAT, VT) is listed in `vm.config`'s header, with the rule: a feature goes in when a template asks for it.

`test-vm-kernel.sh <vmlinuz> <disk> [arch]` boots a copy of a VM image's disk with that kernel as the ESP's only file, Secure Boot off, and asserts it reaches `basic.target` with every virtio interrupt delivered by MSI, printing firmware, kernel, userspace and ready times and `systemd-analyze` output. It edits the copy with `sgdisk`, `mtools` and `debugfs`, so it runs without root or loop devices; `FIRMWARE_CODE`/`FIRMWARE_VARS` swap in another firmware build. CI runs it in `test-vm-kernel.yml` on the VM image `minimal.yaml` pins. The root design/macos-and-vms.md ("The VM base image's own kernel") has the measurements.

### Config Validation

`build-kernel.sh` validates the merged fragment after applying it: every `CONFIG_*=y` option is checked against the generated `.config`, and every `=n` is checked not to have come back on. Options silently dropped by kconfig (unknown name or unmet dependency) are reported as warnings. The expected output counts one applied option per `CONFIG_` line of the two fragments, with `0 skipped`, so any warning means a fragment and the kernel have drifted apart -- treat it as a finding, not as background noise; the `vm` role fails on it. Keeping the floor at zero is the point of the per-arch split, which is why `CPU_MITIGATIONS=n` lives in `isx-x86_64.config` (below): the old shared fragment emitted a warning per option the other arch didn't have, which trained readers to skim past the block.

The validator sees only options a fragment names, so it cannot see a feature that was built unconditionally and becomes an option in a new release: `allnoconfig` turns the new option off, and nothing warns. 7.3 did this to Syscall User Dispatch, always built on x86_64 with `GENERIC_SYSCALL` until then, which is why `isx-x86_64.config` now sets `CONFIG_SYSCALL_USER_DISPATCH=y`. So a move to a new minor release also compares the resolved `.config` of the old and new kernel for every role and arch, including the `is not set` lines, and reads every option new to the release that comes out unset.

Note that `CONFIG_CPU_MITIGATIONS=n` cannot take on aarch64, where arm64 forces the symbol on, so only `isx-x86_64.config` sets it. In `isx.config` it was the one expected warning on aarch64, and a `vm` build that fails on any warning could not keep it there (#2005). Leaving it on matters less than it reads, because on aarch64 the symbol gates almost nothing that is compiled in:

- **KPTI (`UNMAP_KERNEL_AT_EL0`) and the BHB mitigation (`MITIGATE_SPECTRE_BRANCH_HISTORY`) are already absent.** Both are `bool "..." if EXPERT` with `default y`, and `isx.config` sets `CONFIG_EXPERT=y` -- which makes the prompt visible, so `allnoconfig` answers `n`. They are off as a side effect of the EXPERT+allnoconfig combination, not by decision. Anything that changes `CONFIG_EXPERT` silently changes this.
- **The one entry that does report a mitigation cannot be switched off by this flag.** arm64's `cpu_show_spectre_v1()` returns a hardcoded string; `__user` pointer sanitization is unconditional inline code, not gated by `cpu_mitigations_off()`.
- **What is left is per-CPU, so it is not a property of the build.** The remaining runtime-gated callers on arm64 are `spectre_v2_mitigations_off()`, `spectre_v4_mitigations_off()` and `bpf_bypass_spec_v1/v4()`. Whether the first two install anything depends on the host core's MIDR and ID registers, not on this config. The BPF pair controls verifier-inserted speculation barriers and short-circuits for any caller holding `CAP_PERFMON` -- which incusd does, as root -- on every CPU.

So the compile-time half of the answer is universal (the costly mitigations are not in the image on any arm64 host) and the runtime half must be read per machine, with `/sys/devices/system/cpu/vulnerabilities/`. On Apple silicon -- the only hardware the *macOS* appliance runs on -- a live appliance VM (`CPU implementer 0x61`) reports `meltdown: Not affected`, `spectre_v2: Mitigation: CSV2, but not BHB` and `spec_store_bypass: Vulnerable`: CSV2 is a hardware property, so no software v2 mitigation is installed and none can be removed, and v4 is not active either. `mitigations=off` therefore buys nothing on a Mac, and should not be added expecting a speedup. That result does **not** transfer to the aarch64 Linux hosts that also run this kernel (CI on `ubuntu-24.04-arm`, Ampere/Neoverse-class cores), where v2 hardening or SSBD may well be active -- measure there before claiming anything about them.

A consequence worth knowing runs the other way: `but not BHB` means branch-history attacks are unmitigated in a kernel that containers share, and that one *is* universal, since it comes from the compiled-out `MITIGATE_SPECTRE_BRANCH_HISTORY` rather than from any CPU's properties. It followed from allnoconfig, not from a threat-model decision; revisit it there if the container boundary is ever meant to hold against a speculative-execution attacker.

Two options are sized rather than merely enabled, and both are easy to regress:
- `CONFIG_LOG_BUF_SHIFT=16` -- the printk ring buffer's descriptor arrays are statically sized from this and land in `.data`, so the shift costs image bytes, not just run-time memory. kconfig's default of 17 spends 360 KB on `struct printk_info` plus 96 KB of descriptors plus a 128 KB `.bss` buffer; 16 halves that and still holds several full boots of dmesg. Leaving it unset is a silent 456 KB.
- `CONFIG_KALLSYMS=y` -- deliberately kept despite costing ~950 KB of `.data` (`kallsyms_seqs_of_names` 473 KB, `kallsyms_names` 362 KB, `kallsyms_offsets` 119 KB). With `CONFIG_PANIC_ON_OOPS=y` and `CONFIG_PANIC_TIMEOUT=-1`, a kernel bug panics and hangs, and the console trace is the only artifact anyone gets. No debug symbols ship with the release, so without kallsyms that trace is raw hex that cannot be resolved after the fact -- appliance kernel bugs would be undiagnosable in the field. It also symbolizes kernel frames in profiles and BPF programs.
- `CONFIG_PERF_EVENTS=y` (115 KB) -- kept because removing it makes `perf_event_open()` return `ENOSYS`, which fails `perf record`/`top`/`stat` and every sampling profiler outright, including async-profiler's perf-backed modes. This matters on macOS specifically: there the appliance *is* the kernel every container shares, and the root `DESIGN.md` commits to `perf` working inside instances as a stated difference from Docker.

  Measured on a live appliance VM, what this actually buys is **software-event sampling**: `PERF_COUNT_SW_CPU_CLOCK`, `SW_TASK_CLOCK` and `SW_PAGE_FAULTS` all open successfully (userspace-scoped), which is what wall/CPU profilers use. Hardware counters do **not** work and never did -- Virtualization.framework exposes no PMU to the guest (`/sys/bus/event_source/devices/` holds only `software` and `breakpoint`), so `HW_CPU_CYCLES` and `HW_INSTRUCTIONS` fail with `ENOENT` regardless of this option. Do not read "no hardware counters" as a reason to drop `PERF_EVENTS`; the sampling path is the one profilers rely on, and it works.

  `kernel.perf_event_paranoid` is set to `-1` in `/etc/sysctl.d/99-incus-spawn.conf` (loaded at boot), removing all restrictions on `perf_event_open()`. This is not namespace-aware, so it must be set VM-wide rather than per container — the appliance is single-purpose, so that is fine. On Linux hosts, `isx init` writes the same sysctl to the host's `/etc/sysctl.d/99-incus-spawn.conf`.

- `CONFIG_FTRACE=y` + `CONFIG_KPROBES=y` + `CONFIG_KPROBE_EVENTS=y` + `CONFIG_UPROBE_EVENTS=y` -- the tracing stack. `DYNAMIC_FTRACE` patches mcount calls to NOPs so overhead is zero until a tracer activates. This enables: tracepoint-based `perf` events (`sched:*`, `syscalls:*`, etc.), `perf probe` for dynamic kernel probes, `perf trace` for syscall tracing, `perf sched`/`lock`/`irq` analysis, and BPF kprobe/uprobe attachment (bpftrace, BCC tools). Uprobe events are particularly important — they let `perf probe -x` instrument userspace functions (JVM, libc) without recompilation and are the mechanism behind BPF uprobe programs. `CONFIG_DEBUG_FS=y` is required to expose the tracefs mount at `/sys/kernel/debug/tracing`. The `__mcount_loc` table and kprobe infrastructure add to image size (measure after a build, similar to how PERF_EVENTS and KALLSYMS were measured).

Together these cost about 389 KB of the *download* for PERF_EVENTS + KALLSYMS (the raw `.data` figures compress well); the ftrace/kprobe additions need measuring after the next appliance build.

Key dependencies discovered during development:
- `CONFIG_64BIT=y` -- `allnoconfig` on x86 defaults to 32-bit
- `CONFIG_FILE_LOCKING=y` -- required by lxcfs PID file locking; without it `flock()` returns ENOSYS
- `CONFIG_POSIX_TIMERS=y` -- required by dbus metrics; without it `clock_gettime()` fails with assertion crash
- `CONFIG_FAIR_GROUP_SCHED=y` -- dependency for `CONFIG_CFS_BANDWIDTH` (cgroup cpu.weight/cpu.max)
- `CONFIG_SCHED_CORE=y` (with its dependency `CONFIG_SCHED_SMT=y`) -- Incus 7 sets `lxc.sched.core=1` on every container, unconditionally, and liblxc aborts the start with `The kernel does not support core scheduling` without it (#2045). No Incus setting turns it off. The VM base image's kernel reads `isx.config` too, so both kernels take it once that image moves its pin of this repository. The smoke test asserts the kernel has it.
- `CONFIG_VLAN_8021Q=y` -- dependency for `CONFIG_BRIDGE_VLAN_FILTERING` (Incus bridge)
- `CONFIG_NETFILTER_XTABLES_LEGACY=y` -- dependency for iptables filter/nat/mangle in kernel 7.x
- `CONFIG_NETFILTER_XT_TARGET_CHECKSUM=y` -- required by Incus for DHCP checksum fixup on bridge
- `CONFIG_NF_TABLES_BRIDGE=y` -- required to enforce `security.ipv4_filtering` (#905). Alpine's `incus-feature` (6.21 on 3.23, when this was measured) shipped both firewall drivers and picks one at startup; `incus info` reports `firewall: nftables` here, because the only `ebtables` on the appliance is the nft shim from the `iptables` package, which disqualifies the xtables driver. Its per-NIC anti-spoofing rules go into `table bridge incus` (`in.<instance>.<nic>` / `fwd.<instance>.<nic>` chains). Without the family Incus accepts the setting but fails every start with `Failed adding bridge filter rules ... Could not process rule: Not supported`, and isx falls back to starting with filtering off, so any instance could spoof a neighbour's address and spend its credential account. The rules need only core nf_tables expressions. The smoke test asserts the family exists.
- `CONFIG_NF_CONNTRACK_BRIDGE=y` -- `--proxy-only` is an Incus network ACL on the instance's NIC (#1137), and Incus puts `ct state established,related accept` in those same per-NIC chains, which nft accepts in the bridge family only with bridge conntrack. Without it every proxy-only start fails (closed, but unusable on a Mac). `NFT_BRIDGE_REJECT` stays out: the ACL drops rather than rejects. The smoke test asserts a `ct state` rule is accepted.
- `CONFIG_NETFILTER_INGRESS=y` + `CONFIG_NF_TABLES_NETDEV=y` -- the backport of GHSA-48vp-j46r-q79m (`incus/0012`, #2739) has incusd add a `netdev`-family chain on the ingress hook of each filtered NIC's host-side device, dropping a frame whose source MAC is not the instance's before the bridge learns where that MAC is. The bridge-family rules above run only after the bridge has learned it, so an instance could move a neighbour's forwarding entry to its own port and receive the neighbour's inbound frames. Without the options every filtered start fails, and isx then starts the instance with filtering off. The smoke test adds the same chain on a veth pair of its own.
- `CONFIG_NF_CONNTRACK_MARK=y` -- `ct mark` in nft. Rootful Podman's netavark accepts forwarded traffic with `ct mark & 0x1000 == 0x1000 accept`, and nft refuses the whole ruleset without it (`Operation not supported`), so no container in an instance starts on a bridge network (#2003). The VM base image's kernel reads `isx.config` too, so both kernels take it. The smoke test asserts a `ct mark` rule is accepted.
- `CONFIG_IP_NF_RAW=y`, `CONFIG_IP6_NF_RAW=y` -- the legacy iptables `raw` table. Docker drops traffic to a container's address from outside its bridge there (`-t raw -A PREROUTING -d <ip> ! -i docker0 -j DROP`), and through legacy iptables no container in an instance starts on Docker's default bridge without it (#2003). Fedora's `incus` package pulls in `iptables-legacy`, so an instance with Incus installed has it, and the `iptables` alternative may pick it. iptables-nft does not need the option.
- `CONFIG_BRIDGE_NETFILTER` is left out of the appliance (`isx.config` sets it to `n`, #3465). With it, the kernel defaults `net.bridge.bridge-nf-call-iptables` to 1, iptables runs during the bridge's prerouting, so the gateway's DNAT of :443 to the host's proxy rewrites the destination before Incus's per-NIC chains see it, and the proxy-only ACL, which allows the gateway's 443, drops every connection to the proxy (#1137, seen on a Mac). The DNAT matches `-i incusbr0` on the routed path and works without it. Until 7.4 the option was built in and `99-incus-spawn.conf` switched it off at boot; from 7.4 the kernel no longer hooks a bridge made in a user namespace and logs that br_netfilter is slated for removal in 2027, so nothing in the appliance used it. isx's own filtering never did: the per-NIC rules above are nft bridge-family and netdev chains. A bridge that Docker makes inside a container on the appliance is not run through iptables. The smoke test asserts the sysctl does not exist. The VM kernel keeps the option (`vm.config`): a VM instance's own software, such as Docker's inter-container filtering, may use it, and the VM image does not switch it off.

### Root Device

Without initrd, the kernel can't resolve `root=LABEL=...` (label resolution requires udev). The kernel cmdline uses `root=/dev/vda` instead -- the virtio-blk device is always `/dev/vda` since there is exactly one disk. `CONFIG_DEVTMPFS_MOUNT=y` ensures `/dev/vda` exists at boot.

The cmdline also passes `rootfstype=btrfs`. Without it the kernel probes `fuseblk` (we ship FUSE for virtiofs/lxcfs) before `btrfs` at root mount, which prints a harmless `fuseblk: Unknown parameter 'commit'` since `fuseblk` rejects the `commit` rootflag. `rootfstype=btrfs` skips the probing. It must live on the bootloader cmdline, not the kernel's built-in `CONFIG_CMDLINE`: arm64 only offers `CMDLINE_FROM_BOOTLOADER`/`CMDLINE_FORCE` (no `EXTEND`), so a built-in line is ignored once a bootloader cmdline is present, and `FORCE` would discard the dynamic `isx.*` params. Mitigations, by contrast, *are* compiled off (`CONFIG_CPU_MITIGATIONS=n`), so no `mitigations=off` is passed. That is literally true on x86_64 only -- arm64 forces the symbol on -- but adding the boot parameter there would still be pointless, because the mitigations it gates are either compiled out or inert on the hardware (see Config Validation above).

### Expected Console Warnings

These appear during boot and are **expected** — deliberate tradeoffs, not faults:

- **`AppArmor support has been disabled because of lack of kernel support`** — the minimal kernel omits `CONFIG_SECURITY_APPARMOR`. Container isolation relies on the VM boundary, user namespaces, and seccomp; we do not ship AppArmor (it would also require the `apparmor` userspace). A deliberate choice for this single-tenant dev appliance.
- **`Instance type not operational … KVM support is missing (no /dev/kvm)`** — there is no nested virtualization (the host hypervisor, e.g. Apple Virtualization.framework, does not expose it). Not fixable in the guest kernel: on macOS isx runs **containers** only, and `isx build` refuses a VM build (a `type: vm` template, or `--type vm`) up front when Incus says it cannot run VMs: `/1.0` lists no `virtual-machine` instance type or, where it does not list them (as Incus 6.21 did in the appliance before #2045), its `driver` has no `qemu` (#1391).
- **`Couldn't find the CGroup memory swap accounting, swap limits will be ignored`** — **misleading**. The kernel has `CONFIG_MEMCG` + `CONFIG_SWAP`, and `memory.swap.*` files are present in cgroup v2 (verified), so the kernel can limit swap. Incus looks for them in its own cgroup, which here is one without a memory controller of its own ([The daemons' memory](#the-daemons-memory)), and in systemd's `init.scope`, which the appliance does not have. So Incus neither limits a container's swap nor accepts a size for `limits.memory.swap` beside a memory limit, and isx sets none on macOS (design/instances.md "A container's ceiling is most of the host's RAM, and it may swap").

## Init System

The appliance uses **BusyBox init** as PID 1, not systemd or OpenRC. This is the simplest possible init for a single-purpose appliance:

- **`/etc/inittab`** -- declares the boot sequence (`sysinit`), shutdown handler, and serial console gettys (`respawn`)
- **`/etc/init.d/rcS`** -- linear startup script that starts services in dependency order
- **`/etc/init.d/rcK`** -- graceful shutdown script

BusyBox init handles PID 1 responsibilities (zombie reaping, signal forwarding) and automatically respawns gettys on serial consoles. The startup script is ~50 lines and the service ordering is fixed — no dependency resolver needed.

### Boot Sequence (`rcS`)

1. Mount virtual filesystems (`/proc`, `/sys`, `/dev`, `/dev/pts`, `/dev/shm`, `/run`, `/tmp`); then join the daemons' cgroup and take their OOM score, which everything `rcS` starts inherits ([The daemons' memory](#the-daemons-memory))
2. Remount root with `noatime,commit=300,compress=zstd:1,discard=async`
3. Set hostname
4. Apply sysctl settings (IP forwarding for Incus bridge NAT)
5. Enable the swap disk (`/dev/vdb`, `mkswap` on first boot, and again when `swapon` refuses a torn header), discarding its old pages once (`swapon --discard=once`), when the disk is attached: both isx backends attach it, CI's `vm.sh` test boot does not; then set the thrash guard ([When the VM runs out of memory](#when-the-vm-runs-out-of-memory))
6. Mount the data disk (`/dev/vdc`, `mkfs.btrfs` on first boot) on `/var/lib/incus` with the root disk's options, then grow it to the device size, when the disk is attached (as for swap); then keep its reserve (`/var/lib/incus/.isx-reserve`, 1 GiB, `fallocate`d and never written): deleted when under 2 GiB is free, so `incusd` can start on a full disk, and made again once 6 GiB is free (#2555, design/storage.md "A full disk is refused before it happens")
7. Bring up loopback and DHCP on the first network interface (`udhcpc`)
8. Seed clock from kernel cmdline (`isx.time`) and start `qemu-ga` for the host's `guest-set-time`
9. Start `chronyd` for NTP clock sync (see [Clock Synchronization](#clock-synchronization))
10. Start `dbus-daemon` (required by Incus)
11. Start `lxcfs` (required by Incus for /proc virtualization)
12. Start `incusd`
13. Run `incus-spawn-vm-init` (bridge, storage pool, iptables), which starts the control agent before it waits for `incusd`, so the agent answers even when Incus cannot start on a full data disk (#2555); its `forwarder-restart` answers `error: forwarder not started yet` until the Incus forwarder has started once, so a restart in that window cannot leave two forwarders on one port: `isx-start-vsock-forwarder` writes `/run/isx-forwarder-started` just before its `exec`. A boot whose wait for Incus gives up gets no forwarder at all, since vm-init never set up the bridge, the pool or the redirect to the proxy; a VM restart brings Incus back. When `incus-spawn-vm-init` fails, `rcS` logs its exit code and goes on, so the boot still reaches the diagnostics and the serial console
14. Run smoke test if `isx.smoke_test` is on kernel cmdline
15. Dump diagnostics and power off if `isx.diag` is on kernel cmdline
16. Start a getty on each serial console
17. Echo the `=== ISX READY ===` marker, or `=== ISX INIT FAILED: ... ===` when `incus-spawn-vm-init` failed

### The daemons' memory

When the instances together need more memory than the VM has, the kernel used to page out the VM's own daemons along with the builds.
Incus then stopped answering for minutes, so a person could not list, enter or stop the instance that caused it (#3564, seen in #3562).
The protection below keeps Incus answering, but it does not cover the instance's own processes, which are still swapped out.
**A clean `isx stop` of that instance first got worse**: on a Mac overloaded by many processes, it worked on the last appliance without the protection and in no run on v0.6.7, the first with it, whose kernel is newer too (#3902).
With the thrash guard below it worked in 3 of 3 runs, in 2 to 4 s.
When the instances also write to the disk all the time, it can still fail.
The way out is then `isx stop --force`, which does not ask the guest and never failed in these runs (design/instances.md "Stopping at once: `isx stop --force`", docs/dev/PERFORMANCE-NOTES.md "The appliance's daemons and an overload").

`rcS` now moves itself into the cgroup `isx-system/daemons` and gives itself an OOM score of -1000 before it starts anything.
Every daemon it starts inherits both: `qemu-ga`, `chronyd`, `dbus-daemon`, `lxcfs`, `incusd`, the control agent's `socat` with each `isx-agent` it runs, and the vsock forwarder, one that the agent restarts included.

- **`isx-system` has a `memory.min`**, the memory the kernel does not reclaim from it.
  With ten running instances and a session open in each, the daemons' own memory took less than two thirds of the value on a Mac (docs/dev/PERFORMANCE-NOTES.md "The appliance's daemons and an overload").
  Each running instance and each open session adds to it, since Incus keeps a process for each.
- **What it gives up**: the memory the daemons hold is not available to instances under pressure.
  Only what they use is held back, never the unused part of `memory.min`.
  File cache counts as used: what a build or an image import read or wrote through `incusd` stays charged to the group, so after a build most of the value may be cache (measured on a Mac).
  A group that outgrows the value is protected up to it.
- **The containers stay outside.**
  liblxc makes `lxc.payload.<name>` and `lxc.monitor.<name>` beside PID 1's cgroup, not beside `incusd`'s.
  So PID 1 must stay in the root cgroup: moved into `isx-system`, it would take every container under the daemons' `memory.min`.
- **The daemons are one level down so that a container may still swap.**
  Incus looks for `memory.swap.current` in its own cgroup.
  In `isx-system` it finds it, and then gives every container with a memory limit and no swap size a swap limit of 0, existing instances included (measured).
  `isx-system` does not hand the memory controller to `daemons`, so `daemons` has no `memory.*` files, its memory counts as `isx-system`'s, and Incus behaves as it did in the root cgroup.
  Never enable the memory controller in `isx-system/cgroup.subtree_control`.
- **`incusd` is patched so that the containers do not inherit its OOM score** (`incus/0029`, #3565).
  A process started through `incus exec`, as every isx shell, build step and agent is, inherits the score of the `incusd` that starts it (measured).
  So does what a container's init starts before Incus resets init's own score.
  With -1000 and no patch, the OOM killer could take none of them; the patch resets the score to 0 before anything starts in a container.
  A container's monitor process gets 0 as well, as it had before.
  It gives up one more patch to carry to each release, and the OOM killer can no longer end an `incusd` that itself uses too much memory.
  The same holds for the other helpers `incusd` starts, such as those that unpack an image or serve the file API (`forkfile`): they inherit -1000, where they had 0 before.
  Alternative: `incusd` with a score of 0, as #3589 first had it.
  The kernel then killed `incusd` in an overload made of many small processes, and nothing starts it again before the VM restarts (docs/dev/PERFORMANCE-NOTES.md "The Mac's VM out of memory, under emulation").

A boot where a step of this fails goes on without the protection and says so on the console; the smoke test fails on it.
`bench/vm-overload.sh` overloads a Mac's VM and times the listing, the agent and `isx`.

### Clock Synchronization

A VM's RTC is emulated and not trusted to be right: `isx-vm`'s machine has none, and QEMU's keeps the host's time at start. Three layers keep the guest clock accurate:

1. **Boot-time seed**: The kernel cmdline carries `isx.time=<epoch>` (stamped by the host at VM start). `rcS` sets the system clock from this immediately, so TLS works before NTP is reachable.

2. **QEMU Guest Agent**: `qemu-ga` listens on virtio-vsock port 1024, on any CID, since a guest has no transport at the host's address.
   The host sends `guest-set-time` on a wake: `isx-vm` does (vfkit, before it, had `--timesync`).
   The agent then runs `hwclock -w`, which needs `/dev/rtc0`, so the kernel sets `CONFIG_RTC_INTF_DEV`; without it the clock is set and the reply is an error.
   Until #2282 the agent was started on CID 2, never bound, and exited at every boot, so no host ever reached it.
   Under `isx-vm` a Mac's sleep test found the guest's clock set after the wake (#2031, docs/dev/PERFORMANCE-NOTES.md "The launcher's machine after a sleep, with the agent fixed, on a Mac").
   `rcS` reports at boot whether the agent runs, and when it does not, the agent's log for that boot.

3. **chrony (NTP)**: `chronyd` polls `pool.ntp.org` and steps the clock whenever the offset exceeds 1 second (`makestep 1 -1`). After a host sleep, the guest network recovers within ~30 seconds (udhcpc DHCP), then chrony detects the drift and corrects it within a few seconds via `iburst`. This is the primary post-resume clock correction mechanism and works whether or not the host reaches the agent.

On QEMU with KVM, `kvmclock` (CONFIG_PARAVIRT_CLOCK) keeps the guest in sync natively. chrony provides an additional safety net and handles non-KVM QEMU scenarios.

## Image Stripping

Alpine Linux is minimal by default — no GPU libraries, QEMU tools, or scripting runtimes are pulled in as Incus dependencies. `config.sh` performs light cleanup:

- Strip debug symbols from binaries and shared libraries
- Remove `/boot/*` and `/usr/lib/modules` (custom kernel is built separately)
- Remove man pages, docs, locale data
- Remove `apk` package manager (appliance is immutable)

## Disk Lifecycle

Disk images are not created during build. Instead, the rootfs tarball is unpacked into a btrfs disk image on first use. This two-stage approach avoids the need for block devices during build and lets each environment choose its own disk size.

**On macOS** (via `podman machine ssh`):
```
truncate -s 60G disk.img
mkfs.btrfs -q -L isxroot disk.img        # formats file directly, no loop device
sudo mount -o loop disk.img /mnt          # kernel creates loop device via loop-control
sudo tar xf rootfs.tar.zst -C /mnt
sudo chmod 755 /mnt                       # container rootfs has 700 on /
sudo umount /mnt
```

**On Linux** (direct):
```
truncate -s $SIZE disk.img
LOOP=$(losetup --find --show disk.img)
mkfs.btrfs -q -L isxroot $LOOP
mount $LOOP /mnt && tar xf rootfs.tar.zst -C /mnt
chmod 755 /mnt
umount /mnt && losetup -d $LOOP
```

The `chmod 755` is required because the container rootfs root directory has `drwx------` (700) permissions, which prevents any non-root service from traversing the filesystem.

Disk images are sparse: a 60 GB image consumes ~540 MB actual disk space on APFS (macOS) or any CoW filesystem.

### What the disks cost the Mac (#1673)

All three disks reach the Mac's SSD as writes to sparse raw files on APFS.
Two questions matter: does space come back when the guest frees it, and how much does swap write.
Measured on a 16 GB Mac with the VM at 6.4 GB, kernel 7.2.9 and vfkit, on 2026-10-25.
It holds for vfkit, for `isx-vm`, which attaches the disks as vfkit did, and for `vm.sh`'s QEMU, which attaches with `discard=unmap`; `test-boot.sh` does not, so trim is lost there.

- **Trim reaches the image already.**
  All three virtio-blk devices advertise discard (`discard_max_bytes` is the device size).
  btrfs mounts a discard-capable device with `discard=async` by default since Linux 6.2, so the measurement below needed no option of its own.
  Virtualization.framework turns the guest's discards into holes in the raw file.
  Writing a 2 GiB file in an instance grew `data.img` from 392 MB to 2.44 GB on disk (`du`).
  Two minutes after deleting it the image was back at 391 MB, with no `fstrim`.
  A manual `fstrim` afterwards returned only 22 MB more.
  Deleted instances therefore give their space back to the Mac by themselves, and `isx vm` runs no `fstrim`.
  `rcS` and the fstab still name `discard=async` on both disks, so a kernel that changed its default or a mount line that gained an option cannot turn reclaiming off unseen.
- **Swap stays a plain disk, without zswap.**
  The VM does not swap at rest (`pswpout 0`).
  Forcing it, by filling 12 GB of tmpfs with copies of `/usr` and reading them back, wrote 10.2 GB to the swap disk.
  The same run with zswap on wrote 8.1 GB, about a fifth less, while its pool held 1.15 GB of the guest's 6.4 GB.
  The compressor was lzo, the only one this kernel has: there is no `CRYPTO_LZ4` or `CRYPTO_ZSTD`, so `zswap.compressor=lz4` would fall back to it.
  A fifth fewer swap writes for a sixth of the VM's memory, and nothing for a VM that does not swap, is not worth turning on.
  `CONFIG_ZSWAP=y` stays for the cgroup `memory.zswap.*` controls.
- **Swap space comes back at the next boot.**
  Without discard, `swap.img` kept its high-water mark until `isx vm reset`: 7.9 GB after the run above, with the swap empty again, and 12 GB at worst.
  `rcS` now runs `swapon --discard=once`, which discards the whole device when swap is enabled; nothing in swap survives a boot anyway.
  Measured: `swap.img` went from 12.0 GB on disk to 12 KB across one restart, and the kernel log flags the swap `Ds`.
  The discard of a fully allocated 12 GB image did not show in the boot: swap was on at 0.74 s and `ISX READY` came at 3.50 s.
  Discarding freed pages as they are freed (`--discard=pages`) is left off: it would turn swap churn into APFS hole punches while the VM runs.

## Boot Backends

### `isx-vm` (macOS)

Uses Apple Virtualization.framework through `isx-vm`, isx's own launcher (`launcher/`, #2031; design/macos-and-vms.md "The launcher's machine"). It replaced [vfkit](https://github.com/crc-org/vfkit), whose relay held a connection open after isx had closed it. Direct kernel boot with virtio devices, as `VmManager.launcherCommand` writes it:

```
isx-vm --cpus 2 --memory 2048 \
  --kernel vmlinuz \
  --cmdline "root=/dev/vda rw rootflags=commit=300 console=hvc0 quiet ..." \
  --disk disk.img --disk-nosync swap.img --disk data.img \
  --nat 4a:53:58:00:00:01 \
  --console vm.log \
  --share hostfs=$HOME \
  --vsock 8443=~/.local/state/incus-spawn/vm.incus.sock \
  --vsock 1025=~/.local/state/incus-spawn/vm.agent.sock \
  --clock-port 1024 \
  --control ~/.local/state/incus-spawn/vm.control.sock
```

- No initrd -- kernel has all drivers built-in
- Console on `hvc0` (virtio-console), not `ttyS0`
- A control socket for lifecycle management (`state`, `counts` and `stop`), reachable only by the user who owns the state directory. `vm.sh` passes one too
- NAT networking with DHCP and a fixed MAC (interface appears as `enp0s1`)
- The home share is read-only at the hypervisor, not only through the guest's `-o ro` mount
- **vsock tunnel**: the launcher's relay exposes the VM's vsock port 8443 as a Unix domain socket on the host, and ends a connection as soon as either side ends. Inside the VM, `isx-vsock-forwarder` bridges this to the Incus daemon's Unix socket, giving the host direct plain-HTTP access to the Incus API without TCP or TLS. This bypasses corporate VPN socket filters (e.g. Cisco AnyConnect) that block non-Apple-signed binaries from TCP connections to the VM subnet
- **control agent channel**: a second relayed vsock port (1025 → `vm.agent.sock`) exposes the allowlisted in-VM control agent on an independent channel, so the host can introspect and recover the forwarder even when the Incus tunnel itself is wedged. See "Control agent and forwarder recovery" below.

### No nested virtualization

The appliance runs containers only, so isx on macOS has no VM instances and no KVM passthrough (#1254, design/macos-and-vms.md "No VM instances or KVM passthrough on macOS, yet").
Adding them is not ruled out; it would take all four of these:

1. **Kernel**: `CONFIG_VIRTUALIZATION` and `CONFIG_KVM` (arm64), `CONFIG_VHOST_NET`, and `CONFIG_VHOST_VSOCK`, which the Incus agent needs on the host side of every VM.
2. **Nested virtualization in `isx-vm`**: the launcher does not enable it (Virtualization.framework's `isNestedVirtualizationEnabled`).
   It needs macOS 15 and an M3 or later.
   Without it the appliance has no virtualization extensions, whatever the kernel says.
3. **Userspace** (`build.sh`): `qemu-system-*`, `qemu-img`, AAVMF firmware, `virtiofsd` and `swtpm`, roughly 150 MB.
4. **isx's `/dev/kvm` check**: `KvmPassthrough.addKvm` looks on the machine running isx, which on macOS is the Mac, not the appliance.

### QEMU (Linux / CI)

isx boots the appliance only under `isx-vm`, on macOS.
On Linux it runs under QEMU from `vm.sh`, `test-boot.sh` and CI, each with its own command line.
`VmManager`'s QEMU backend was removed in #1695; see the root design/macos-and-vms.md "A Linux appliance mode".

## When the VM runs out of memory

All instances share the VM's RAM and swap.
When together they keep using more than its RAM, the VM can spend its time swapping: every process is alive, and hardly any makes progress.
On 2026-12-23 that lasted about 15 minutes (#3562), and the kernel's OOM killer did not end it, since there was still swap to use.

So the kernel ends one process instead (#3565, decided by Sanne: "end one").
It is built with the multi-gen LRU (`CONFIG_LRU_GEN`, `CONFIG_LRU_GEN_ENABLED`), and `rcS` writes a time to `/sys/kernel/mm/lru_gen/min_ttl_ms`.
While the kernel reclaims memory and finds that it could only take pages used within that time, it calls the OOM killer, which picks by memory use.
It repeats until what is left fits.

- **It does not fire while any instance still has older pages to reclaim.**
  An idle instance's memory goes to swap first, and nothing is killed for it.
  The daemons' protected memory does not count, so it does not hold the guard back ([The daemons' memory](#the-daemons-memory)).
- **It does not end every stall.**
  With 200 processes that need twice the VM's RAM it kept ending some of them, and the waiting for memory went on.
  Memory that goes through swap more slowly than that time leaves pages that count as old, and the VM swaps on.
  How fast it goes depends on the VM's RAM and on the disk, so the value has to fit both.
  A larger value covers more of these, and kills sooner in a spike that swap would have absorbed.
- **The value is 5000 ms, measured on a Mac** (docs/dev/PERFORMANCE-NOTES.md "The Mac's VM out of memory, on a Mac").
  It is the smallest value tried that ended a process every time two containers kept all of 130% of the VM's RAM in use; 1000 and 2000 ms did not always.
  Four native-image builds at once swapped out about 40 GB and all finished, probably because a build leaves much of its memory unused for longer than that.
  `bench/vm-thrash.sh` repeats the measurement.
- **It can act before anything stalls.**
  When programs keep nearly all the VM's RAM in constant use, it ends one within seconds, though swap is nearly empty and other instances still answer.
  Even 100 ms did so at 100% of the RAM, where it did not end the larger overload.
- **What it gives up**: a build is killed, and its work lost, where it might have finished after a long wait.
  The process killed is a large one, not necessarily the one that caused the overload.
  It is never `incusd` or another of the VM's own daemons ([The daemons' memory](#the-daemons-memory)).
- **Alternatives**: ending nothing, which keeps every build and leaves every instance stuck for as long as the overload lasts; a daemon such as `systemd-oomd` in the appliance, one more process that has to run while the VM thrashes.

PSI (`CONFIG_PSI`) adds `/proc/pressure/` and each cgroup's `memory.pressure`, which say how long processes waited for memory.
The agent's `load` verb reports the VM's figure as `pressure`, from which `isx doctor` tells a VM short of memory from a broken tunnel (design/macos-and-vms.md "An overloaded VM is not a broken tunnel").
With them, `systemd-oomd` also starts in the instances, where Fedora enables it but its unit asks for `/proc/pressure/memory`.
It does not kill anything there: no unit in the base image sets `ManagedOOMSwap=` or `ManagedOOMMemoryPressure=`, and Fedora's `systemd-oomd-defaults`, which does, is not installed.
That is as on a Linux host, whose kernel has PSI.

The VM base image's kernel reads the same fragment, so a VM instance gets the multi-gen LRU and PSI once its base image is built from it, as Fedora's own kernel has them.
The guard stays off there, since only the appliance's `rcS` sets it.

## VM Management (`vm.sh`)

Lifecycle script with subcommands: `start`, `stop`, `status`, `console`.

**State files** in `~/.local/state/incus-spawn/`:
- `disk.img` -- btrfs disk image (created on first start)
- `vm.pid` -- `isx-vm`/QEMU process ID
- `vm.log` -- serial console output
- `vm.control.sock` -- the launcher's control socket (macOS only): `state`, `counts` and `stop`
- `vm.incus.sock` -- vsock Unix socket for Incus API (macOS only, created by `isx-vm`, cleaned up on stop; `vm.sh` does not pass it)
- `vm.agent.sock` -- vsock Unix socket for the in-VM control agent (macOS only, as `vm.incus.sock`)

**Configuration** via environment variables (overrides adaptive defaults):
- `ISX_VM_DISK` -- disk size (default: `60G`)
- `ISX_VM_CPUS` -- vCPU count (default: `vm.sh`'s `detect_cpus()`)
- `ISX_GATEWAY` -- Incus bridge gateway IP (default: `10.166.11.1`), passed via kernel cmdline
- `ISX_MITM_PORT` -- MITM proxy port (default: `18443`), passed via kernel cmdline
- `APPLIANCE_DIR` -- path to build artifacts (default: `appliance/build`)

The memory has no variable: `vm.sh` sizes its VM in `detect_memory()`, and isx takes `vm.memory` from `config.yaml`, with its default in `VmManager.DEFAULT_MEMORY` (design/macos-and-vms.md "The VM's memory").

**Stop sequence** (`VmManager.stopLocked`):
1. Ask the guest to shut itself down: the agent's `shutdown` verb. It runs `poweroff`, so BusyBox init runs `rcK` (`incus admin shutdown --timeout 10`, `sync`), ends what is left and powers the machine off; the hypervisor then exits by itself. Wait up to 30 seconds for that. An idle guest takes about 4 seconds, and so did one with two running containers.
2. If the hypervisor is still running: ask `isx-vm` on its control socket to stop the machine, which cuts the disks off as a power cut would, and wait up to 5 seconds.
3. If the hypervisor is still running, which includes a guest that agreed and then hung: `SIGTERM`, wait up to 1 second, then `SIGKILL`. `isx vm stop` warns when it got as far as a signal, and `--require-clean` exits 4.

**Why the guest has to be asked through the agent (#881).** vfkit, which ran the VM before `isx-vm`, stopped it with a power-button press, and nothing in this guest listens for one: the aarch64 kernel has no ACPI and no input core, and there is no `acpid` on x86_64 either. Until the verb existed every `isx vm stop` on a Mac therefore ran to the signals after its 5 second wait: a hard power-off, with `rcK` never run. The disks are mounted `commit=300`, so up to five minutes of btrfs changes were only in memory, while Incus's database, which fsyncs, was already on disk. Measured on a Mac before the fix: an instance deleted seconds before `isx vm stop` came back after the restart as an orphaned subvolume with no record (the orphans of #717), and one created seconds before kept its record but lost its subvolume and could not start. Every boot after such a stop replayed the data disk's tree log. With the verb, neither happens and no log is replayed. A stop that is about to delete the disks (`isx reset`, `isx vm reset`) skips step 1.

## First-Boot Initialization

`incus-spawn-vm-init` runs from `rcS` after `incusd` is started. It reads configuration from kernel command line parameters (`isx.gateway`, `isx.mitm_port`, `isx.shared`, `isx.vsock_incus`, `isx.agent_vsock`) and:

1. Waits for DNS readiness (nameserver entry in `/etc/resolv.conf`, populated by `udhcpc`)
2. Waits for the Incus daemon to become ready (up to 30 seconds)
3. Creates the `incusbr0` bridge network with the configured gateway IP and NAT
4. Creates the btrfs storage pool (`cow`) as a subvolume of the data disk (`source=/var/lib/incus/storage-pools/cow`), so it has no loop file and no size of its own: it grows with the data disk, which `isx vm resize` enlarges
5. Installs an iptables PREROUTING redirect rule (port 443 -> MITM proxy port) on the bridge interface
6. Starts the vsock forwarder if `isx.vsock_incus` is set — via the shared `isx-start-vsock-forwarder` launcher, which runs `isx-vsock-forwarder` on that port in front of `/var/lib/incus/unix.socket` with the idle timeout, backlog and status socket it sets
7. Test only: if `isx.test_silent_vsock` is set, starts the same launcher on that port in front of `/run/isx-test-silent.sock`, a `socat -u ... OPEN:/dev/null` listener that accepts and never answers, with no timeout of its own. `test-tunnel.sh` times the forwarder's inactivity backstop against it, since incusd now closes a silent connection after 3 s. isx never sets the parameter
8. Starts the control agent if `isx.agent_vsock` is set (`socat -T 30 VSOCK-LISTEN:<port>,reuseaddr,fork EXEC:/usr/local/sbin/isx-agent`)
9. Symlinks the `isx` binary from the shared directory if available

On subsequent boots, the script detects existing configuration and skips creation steps.

## Control agent and forwarder recovery

The host reaches Incus through `host → isx-vm's vsock relay → in-VM isx-vsock-forwarder → /var/lib/incus/unix.socket`. vfkit's relay, before `isx-vm`, did not reliably propagate connection close/EOF, so the previous `socat ... fork` forwarder accumulated leaked child processes, each pinning a host-side vfkit fd, degrading new-connection latency until cleared. `isx-vm`'s relay ends both sides as soon as either ends (#2031), and the guest forwarder is now a single-process C11 `epoll` daemon (`appliance/forwarder/isx-vsock-forwarder.c`, built and unit-tested inside the Alpine build chroot by `build.sh`) that serves every connection from one process and holds no buffer for an idle connection, where socat forked a child per connection. Two appliance-side mechanisms remain for a connection whose close is lost anyway:

- **Inactivity backstop.** The forwarder runs with an idle timeout, set in `isx-start-vsock-forwarder`: any connection idle that long is reaped, and an idle forwarder sleeps with no periodic wakeup. The floor sits above the Incus operation `/wait` long-poll (up to 120 s of legitimate silence) and the client request watchdog (150 s), and the host keepalive-pings every live exec fd, so the timeout only ever collects genuinely-dead connections. socat's `-T` did the same before. The forwarder launch lives in one place (`isx-start-vsock-forwarder`) so boot and recovery share the exact invocation. It mattered most for a connection that never sent a byte: before #1313 incusd's local listener peeked 8 bytes inside `Accept()` with no deadline, so such a connection stalled every new API connection, and the backstop was what eventually released it (see design/macos-and-vms.md "One silent connection can wedge the whole API"). The appliance's incusd now closes such a connection itself after 3 s (see "Incus backports"); the backstop remains for connections that sent their request and then lost their close. Both vsock listeners set a backlog far above socat's default of 5, which refused concurrent connects while one isx exec opens about five (the values are in `isx-start-vsock-forwarder` and `incus-spawn-vm-init`).

- **Allowlisted control agent (`isx-agent`).** A tiny POSIX-shell agent, fronted by `socat ... EXEC:` on its own vsock port (1025), dispatches a **fixed verb allowlist only** — `ping`, `version`, `socat-count`, `sshd-status`, `forwarder-restart`, `shutdown`, `disk-free`, `load`, `btrfs-usage`, `btrfs-status`, `btrfs-rescan`, `btrfs-skip-drop-accounting`, `btrfs-settle`, `btrfs-orphan-delete` — never arbitrary input (the verb is matched against `case` arms, never `eval`'d). It's reached over an independent vsock channel, so it works even when the Incus tunnel is wedged. `forwarder-restart` signals the forwarder, waits for it to exit (killing it if it does not) and relaunches it, freeing its streams and the host fds held for them, via `isx-start-vsock-forwarder`, detached with `setsid` so the new forwarder doesn't inherit the agent connection's fds — recovering the tunnel **without rebooting the VM or stopping running containers**. Before confirming, the handler polls `isx-vsock-forwarder --query /run/isx-forwarder.sock` (4×0.5s) to verify the new forwarder started and answers status queries; stderr goes to `/dev/console` (the virtio-serial feeding `vm.log`) so startup errors are visible. A caller hanging up mid-restart cannot leave the guest without a forwarder (#1127): the handler catches `HUP`/`TERM`/`PIPE` with a no-op trap, so the `socat` tearing the connection down no longer stops it between the signal and the relaunch—caught rather than ignored, because an ignored signal stays ignored across `exec` and the next restart's signal could not stop the new forwarder. `disk-free` answers `<free> <total> <reserve>` in bytes for `/var/lib/incus`, which the host reads when Incus does not answer, since a full data disk stops Incus while the agent still answers (#2555). `load` answers the VM's load, memory, swap counters and each instance's memory as `key=value` lines, in one `awk` since every fork is slow in the overloaded VM it is asked about (#3562, design/macos-and-vms.md "Diagnosis and layer-aware recovery"). `socat-count` queries the forwarder's `/run/isx-forwarder.sock` status socket and reports `1 + active_connections` (or `0` when down), preserving the baseline-1 contract that `isx doctor` and the automatic recovery in `VmManager.recoverReachability()` compare against the host-side connection count to localize a leak (launcher vs forwarder) — see design/macos-and-vms.md "Diagnosis and layer-aware recovery" for the decision tree. `btrfs-orphan-delete <pool> <kind> <name>` (#874) deletes one top-level orphaned subvolume so `isx doctor` can offer that instead of wiping the whole pool with `isx vm reset`: it validates `pool`, `kind` (`containers`/`virtual-machines`) and `name` the same way the other `btrfs-*` verbs validate `pool` — `name` additionally rejects any leading `.` or `-`, not just characters outside `A-Za-z0-9._-`, because `.` and `..` are themselves valid strings in that charset and `..` resolved against the pool root (itself a btrfs subvolume) would delete every instance, image and snapshot on the pool, not just the one orphan (review, #874) — confirms the path is still a subvolume (`btrfs subvolume show`, not just "exists" — Incus 6.23 can recreate a plain directory at a dangling record's path), then re-derives the on-disk name of every instance and volume in every Incus project and refuses if any of them matches — this agent-side check is a separate trust boundary from whatever `isx doctor`'s host-side scan believed, which can be stale by the time a user confirms the remediation. The project listing strips the ` (current)` suffix `incus project list` appends to the active project even under `-f csv`; left in, the unquoted word-split loop iterates it as a project of its own and every `incus` call against it fails (review, #874, confirmed against Incus 6.23). The volume listing's type filter is positional (`type=$itype`), not a `--type` flag, which Incus 6.23 does not have (same review). `btrfs-settle` runs detached, so it holds a per-pool `flock` (`/run/isx-agent/btrfs-<pool>.lock`) from before its reply until its rescan has started, and `btrfs-skip-drop-accounting` waits for it within the host's 5 s reply timeout, answering `error: settle running` otherwise; that verb's optional `previous` argument has it answer `ok <the threshold it replaced>` (#2436, design/storage.md). The lock needs util-linux's `flock` (`-w`), which Alpine's `util-linux` brings in as its `flock` subpackage (`install_if`), replacing busybox's applet, which has no timeout; `appliance/test-tunnel.sh` fails when the verb still answers busy once the settle is done. See design/storage.md "Orphaned subvolumes and dangling records" for the host side, including the probe (`VmAgentClient.supportsOrphanDelete`) that checks the verb exists before `isx doctor` ever offers the live remediation. `appliance/test-tunnel.sh` asserts every verb answers, that the agent rejects bad arguments (now including `.`, `..` and a leading `-`), and that the no-reboot recovery restores the tunnel; `btrfs-orphan-delete`'s own argument validation is covered there too, but refusing a name Incus still holds needs a real instance or volume, which a bare-tunnel boot has none of — untested until a template exists.

## Testing

### Local (`test-boot.sh`)

Boots the appliance image and verifies three checks:

1. Btrfs root filesystem mounted
2. Incus daemon activated
3. Appliance ready (`ISX READY` marker — implies network, bridge, and storage pool all succeeded)

Backend selection: `isx-vm` on macOS, QEMU on Linux (with KVM when available). Creates a 4 GB test disk from the rootfs tarball if one doesn't already exist. Under `isx-vm` it also runs `test-tunnel.sh` against the forwarded sockets, with `TUNNEL_SHUTDOWN=1`, and then requires that `isx-vm` exited by itself with `rcK`'s line in the console log (#881).

On macOS `ISX_VM=<program>` names the launcher to boot with, which is otherwise built from the same checkout (`launcher/build-isx-vm.sh`); `HYPERVISOR_LOG=<file>` keeps what the launcher prints. `WHILE_UP=<program>` runs `<program> <incus-socket> <agent-socket> <silent-socket>` once the guest is up and before the tunnel checks, with the hypervisor's pid in `HYPERVISOR_PID`; its exit code is printed and fails nothing.

### Tunnel (`test-tunnel.sh`)

Takes the two host-side Unix sockets (Incus and agent), however they were bridged to the guest's vsock ports, and checks the forwarder and agent: API reachability, every agent verb and its argument validation, 16 and 32 concurrent connections all accepted with every forwarder connection ending afterwards, and no-reboot recovery, including by a caller that hangs up mid-restart. Its agent client keeps the write side open until the agent hangs up, as `VmAgentClient` does: a half-close gives each `socat` on the way only its `-t` (0.5 s) to pass the reply back, and `forwarder-restart` answers after more than a second. No `nc` does this on every host: OpenBSD's (Ubuntu) does by default, nmap's `ncat` (Fedora's `nc`) only with `--no-shutdown`, and Apple's never, which the first boot under `isx-vm` showed, since the launcher's relay ends a connection at a half-close where vfkit's did not carry one (#2031). So the client is `agent-call.pl`, a few lines of perl that are the same on every host and give up after 8 s without a byte from the agent; `test-agent-call.sh` holds it to that against a stand-in agent that answers late, and runs in CI on Linux and macOS. `TUNNEL_SHUTDOWN=1` adds, last because it ends the guest, the `shutdown` verb: the agent must accept it and then stop answering. An always-on section holds connections that sent nothing or 7 bytes (`GET /1.`), alone and eight at once, and requires that other requests are served well inside incusd's 3 s initial-read deadline (a request that waited for it would take at least 3 s), that incusd then closes them near that deadline, and that their forwarder connections end (#1313). `TUNNEL_BACKSTOP=1` adds the inactivity backstop check (about three minutes): a silent connection must outlive the floor and be reaped, and the API must answer meanwhile. incusd no longer holds a silent connection, so this check takes a third socket, the host side of the test-only silent endpoint (`isx.test_silent_vsock`, see "First-Boot Initialization"), and times the reap by when its held connection closes. The held connections are made with `socat`, or OpenBSD `nc`, both of which exit when the far end closes; `ncat` waits for its stdin instead, so it is refused. That wait prints a progress line every 30 s, so a run cut short inside it reads as cut short, not hung (#1093). The launcher, `isx-vm`, bridges the sockets on macOS (`test-boot.sh`); in CI, its relay does (`isx-vsock-bridge`, built from `launcher/`, #2031). Both checks that every forwarder connection ends are strict on either: the `KNOWN` exception that let vfkit's own leak (#785) pass on a Mac went with vfkit.

### The tunnel under load (`measure-tunnel.sh`)

Takes the same sockets as `test-tunnel.sh` and measures where that one checks: how many of 24 runs of `test-tunnel.sh` fail, how many of the requests in bursts of 70 and 120 go unanswered or get an empty reply, the latency of `GET /1.0` on a new and on a kept connection while 0 and 150 connections are held open (`tunnel-hold.pl` holds them as event streams), how many of 400 asked for are held at once (a Mac's machine holds fewer, and the launcher's relays hold 192: no latency is taken there, since a new connection would wait), and how long the guest's forwarder holds connections the host closed. It stops with exit code 3 when the tunnel no longer answers. It prints a summary and, with `OUT=<dir>`, keeps every log and a `values` file of `key=value` lines. It compares two programs carrying the tunnel, on a machine that does nothing else: its numbers are timings.

### The launcher against vfkit (`bench/vm-launcher-compare.sh`)

Mac only. Compares the Mac's own VM under an isx that runs vfkit and one that runs `isx-vm`, in alternating rounds, and runs `measure-tunnel.sh` on the VM's sockets as one of its measurements (#2031; the main `design/macos-and-vms.md`, "Comparing the shipped launcher with vfkit"). The stage 2 script that ran the prototype in vfkit's place on vfkit's command line went with that command line.

### Remote proxy data path (`test-proxy-remote.sh`)

Boots the appliance as isx boots it on macOS, with `isx.proxy=remote`, and checks the path from a container to a proxy outside the VM (#1585). A tap device stands in for `isx-vm`'s NAT: the host holds its first address and leases the VM another over DHCP, so the guest's default route is the host. A `socat` listener on the host's MITM port stands in for `isx-proxy` and answers with the peer address and first line it read. Two containers from a busybox image built on the host, at static addresses with `security.ipv4_filtering`, connect to the bridge gateway's port 443: both must reach the listener through the DNAT, and both must arrive from the VM's leased address, never their own, which is why the macOS proxy identifies callers by their proof. Needs root; boots the disk with `snapshot=on`. With `VSOCK_BRIDGE` set, as in CI, the Incus API is reached through the launcher's relay, else through socat. The real proxy on this path is `test-macos-role.sh`'s.

### macOS roles (`test-macos-role.sh`)

Runs `isx` and `isx-proxy` in their macOS roles against the appliance, from the macOS-role test build (`scripts/macos-role-build.sh`, never released, #1800). The appliance boots as `VmManager` boots it under `isx-vm`: its kernel command line, the VM's MAC, a swap and a data disk. QEMU stands in for `isx-vm` (the launcher's relay, `VSOCK_BRIDGE`, bridges the Incus and agent vsock ports onto isx's sockets, or socat when it is not given, and `vm.pid` names QEMU), and a tap device with DHCP, DNS and NAT for its network, so the builds reach the internet and every container reaches the proxy from the VM's address. The lease goes in `/var/db/dhcpd_leases`, where the proxy looks for the VM, and a `/usr/bin/security` answers the Keychain's trust settings; it refuses to run where either exists. `.github/scripts/echo-server.py` plays GitHub's API, trusted only through that Keychain. It builds `tpl-minimal` and a template that runs `gh` on its own account, then checks that each caller was served the account it should be, that no known instance's proof was refused, that an `--mcp-client` branch reaches `isx mcp`, and that a forged proof and the host's own request get no credential. Needs root, KVM and internet access; runs isx as `RUN_AS` under a home of its own, and takes about a minute.

### CI (`.github/workflows/`)

**Build** (`build-appliance.yml`): separate jobs for x86_64 (`ubuntu-26.04`) and aarch64 (`ubuntu-24.04-arm`). Artifacts cached by version + content hash of `appliance/**` files (excluding `appliance/test-*.sh`, the agent client `agent-call.pl`, the measurement scripts `measure-tunnel.sh` and `tunnel-hold.pl`, and `appliance/*.md`, which never enter the image) (release builds get a unique cache key per version so two releases with identical appliance sources don't share a stale image). The release workflow passes the tag via a `version` input; `build.sh` embeds it in `/etc/isx-version`, and a post-build step verifies the embedded version matches. Includes kernel compilation (~3-5 minutes with minimal config).

**Integration** (`test-integration.yml`): one matrix leg per arch. Each restores cached build artifacts, creates a btrfs disk image from the tarball, boots via QEMU (KVM on x86_64; TCG on aarch64, whose runners have no `/dev/kvm`) with a `vhost-vsock-pci` device, verifies the VM reaches `ISX READY` state and passes the Incus smoke test, then bridges the vsock ports with the launcher's relay (`isx-vsock-bridge`, #2031) and runs `test-tunnel.sh`. Both then boot again in `remote` proxy mode for `test-proxy-remote.sh`. The `macos-role` job boots the x86_64 appliance once more for `test-macos-role.sh`. x86_64 adds the backstop check and the native `isx` through the bridged socket. This covers the relay and everything either side of it, but not `isx-vm`'s machine or Virtualization.framework, which hosted macOS runners cannot run.

### Smoke Test

`incus-spawn-smoke-test` runs from `rcS` when the kernel cmdline parameter `isx.smoke_test=1` is present. It verifies:

1. Incus daemon is responsive (`incus info`)
2. Storage pool `cow` exists
3. Bridge `incusbr0` exists
4. The default profile has a root disk and a NIC
5. The inotify instance limit took, the thrash guard is on (the multi-gen LRU and `min_ttl_ms`), and memory pressure is reported, for the VM and per cgroup
6. The nft `bridge` family is available (`nft add table bridge ...`), so `security.ipv4_filtering` can be enforced. Without it Incus fails every filtered start and isx silently falls back to no filtering, which nothing else here would notice (#905). A `ct state` rule is accepted in that family (bridge conntrack), which the proxy-only ACL's chains need (#1137); and bridged frames skip iptables (the kernel has no bridge netfilter, so `bridge-nf-call-iptables` does not exist), so that ACL sees the gateway's 443 before the DNAT to the host
7. The daemons are in `isx-system/daemons` with their OOM scores, and `isx-system` has a `memory.min`. A container starts, from an image of the appliance's own busybox so that nothing is fetched; its init is outside that cgroup, its init, a process that starts at once and one of `incus exec` have an OOM score of 0, and it may swap beside a memory limit ([The daemons' memory](#the-daemons-memory))
8. On the local socket, requests are served next to connections that sent nothing or 7 bytes, alone and eight at once, well inside incusd's 3 s initial-read deadline; incusd closes those connections near the deadline; and a request completed 1 s after its first bytes is still served (#1313). It prints `/etc/isx-incus` first, and adds about 16 s to a test boot

Output goes to the serial console as `=== SMOKE TEST PASSED ===` or `=== SMOKE TEST FAILED: <reason> ===`. CI checks for this marker.

## Services

The appliance runs a minimal set of daemons, started sequentially by `rcS`:

- **udhcpc** — DHCP on the virtio-net interface (BusyBox built-in)
- **dbus-daemon** — D-Bus system bus (required by Incus)
- **lxcfs** — per-container /proc virtualization (required by Incus)
- **incusd** — container daemon
- **getty** — serial console for debugging (respawned by BusyBox init)

No SSH, no syslog daemon, no logind, no polkit. The appliance is headless and accessed only through the Incus API.

## Boot Timeline

With the custom kernel (no initrd, no modules), musl libc, and BusyBox init on bare metal with KVM:

```
0.73s   rcS starts (kernel → init → mount filesystems)
0.81s   network up (udhcpc DHCP lease)
0.82s   incusd forked
2.35s   ISX READY (incusd ready, bridge configured, storage pool online)
```

First boot is ~3.9s (creates bridge and storage pool). Subsequent boots are ~2.4s (skips creation).

The 1.5s gap between incusd fork and ISX READY is `incus admin waitready` — Go runtime and SQLite database initialization. This is the floor.

## Boot Diagnostics

`incus-spawn-diag` collects diagnostic information: process list, kernel messages, Incus status, network interfaces, and DNS configuration.

Two ways to run it:

- **From the host** (no login required): `sudo ./appliance/diag.sh` — boots in diagnostic mode, prints results, exits. Disk is not modified.
- **From inside the VM**: `incus-spawn-diag`
- **On smoke test failure**: diagnostics are dumped automatically.

## Debugging

### Interactive serial console

```
sudo ./appliance/vm.sh shell
```

Boots the VM with an interactive serial console. Log in as `root` (no password). Exit with `Ctrl-A X`. Requires stopping a background VM first (`vm.sh stop`).

### Manual QEMU boot

For full control, boot QEMU directly:

```
sudo qemu-system-x86_64 \
  -machine pc -enable-kvm -cpu host \
  -m 2048 -nographic -no-reboot -nodefaults -serial stdio \
  -kernel appliance/build/vmlinuz \
  -drive file=appliance/build/disk.img,format=raw,if=virtio \
  -netdev user,id=net0 -device virtio-net-pci,netdev=net0 \
  -append "root=/dev/vda rw console=ttyS0"
```

Note: the `-netdev` line is required for `incus-spawn-vm-init` to succeed -- without networking, dnsmasq cannot bind its DHCP socket to the bridge interface.

### Inspecting the disk image

```
sudo mount -o loop appliance/build/disk.img /mnt/isx-disk
# inspect files...
sudo umount /mnt/isx-disk
```

If mount fails with "failed to setup loop device", clean stale loop devices first: `sudo losetup -D`

### Creating a fresh disk from tarball

```
sudo bash -c '
truncate -s 4G appliance/build/disk.img
LOOP=$(losetup --find --show appliance/build/disk.img)
mkfs.btrfs -q -L isxroot "$LOOP"
mkdir -p /mnt/isx-disk
mount "$LOOP" /mnt/isx-disk
zstd -d appliance/build/rootfs.tar.zst --stdout | tar xf - -C /mnt/isx-disk
chmod 755 /mnt/isx-disk
umount /mnt/isx-disk
losetup -d "$LOOP"
'
```

### Kernel config validation

After modifying any fragment, validate for both architectures in a container. Each arch is checked against its own merged fragment, the same concatenation `build-kernel.sh` performs -- checking against `isx.config` alone would miss every per-arch option:

```
podman run --rm -v $PWD/appliance:/appliance:ro fedora:45 bash -c '
dnf install -y -q make gcc flex bison bc findutils
mkdir -p /tmp/ks
tar xf /appliance/build/linux-*.tar.xz -C /tmp/ks --strip-components=1
cd /tmp/ks
for PAIR in x86:x86_64 arm64:aarch64; do
    ARCH=${PAIR%%:*}; BARCH=${PAIR##*:}
    echo "=== $ARCH ==="
    cat /appliance/kernel/isx.config /appliance/kernel/isx-$BARCH.config > /tmp/merged.config
    make -s ARCH=$ARCH mrproper
    KCONFIG_ALLCONFIG=/tmp/merged.config make -s ARCH=$ARCH allnoconfig
    make -s ARCH=$ARCH olddefconfig
    grep "^CONFIG_" /tmp/merged.config | grep "=y" | while read line; do
        key=${line%%=*}
        grep -q "^${key}=y" .config || echo "  NOT APPLIED: $line"
    done
done
'
```

A full build checks the same thing for either arch from one host: `kernel/build-kernel.sh <out-dir> <arch>` cross-compiles when `<arch>` is not the host's, picking `<arch>-linux-gnu-` as `CROSS_COMPILE` unless one is set (Fedora packages `gcc-<arch>-linux-gnu` and `binutils-<arch>-linux-gnu`).

Both arches should print nothing (this loop only looks at `=y` lines -- `build-kernel.sh` checks both directions). Anything else is drift between a fragment and the kernel version.

### Enabling auto-login (`enable-console.sh`)

Patches a disk image for auto-login shell on serial consoles (bypasses BusyBox `login`):

```
sudo ./enable-console.sh appliance/build/disk.img
```

Modifies `/etc/inittab` getty entries to use `-n -l /bin/sh` flags and removes the root password. After patching, boot with QEMU `-serial stdio` and press Enter to get a root shell.
