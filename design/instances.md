# Instances: branching, configuration and lifecycle

What an instance is, how a branch is made and configured, and how its lifecycle is kept consistent.

## Container Model

- **System containers** by default (lightweight, full init system), with a template of `type: vm` for KVM VMs (stronger isolation, separate kernel)
- Containers don't drop capabilities (`lxc.cap.drop =`) and the host kernel relaxes `perf_event_paranoid` to `-1` so profilers work without restrictions; `ptrace_scope` is unrestricted (Yama is not compiled in) and the base image opens `ping_group_range` to the groups a Fedora system creates
- No GUI unless the template asks for it (`gui: true`); Wayland + GPU passthrough available at branch time
- Three network modes at branch time: full internet (default), proxy-only, or airgapped
- Container user: `agentuser` (UID 1000, passwordless sudo)

## System containers vs application containers
System containers run a full init system and present as a complete machine.
This means higher base image size (~200MB vs ~5MB Alpine) and longer first-build time (system upgrade, user creation, tool installation).
However, clones are instant and near-zero cost with CoW storage, which is the common operation — you build once, branch many times.

## Container vs VM Trade-off
- **Containers** (default): share host kernel.
  A kernel exploit could escape.
  Suitable for semi-trusted code (AI agents with scoped permissions, community bug reproducers).
- **VMs** (a template with `type: vm`): hardware-level isolation via KVM.
  Recommended for actively malicious code.
  Separate kernel eliminates kernel exploit as an escape vector. ~10% performance overhead.

## No capability dropping (`lxc.cap.drop =`)
Standard Incus containers drop many Linux capabilities for defense-in-depth.
We don't, because the container *is* the security boundary and developers expect `strace`, `perf`, raw sockets, and `dmesg` to work.
The risk is that a container escape exploit has more host capabilities to abuse.
For the strongest isolation, use a template with `type: vm`: a separate kernel under KVM, so a kernel exploit inside the guest does not reach the host kernel.

## Branching

Like `git branch`, branching creates an instant copy-on-write clone of any template image.
Each branch has its own independent filesystem -- changes in one branch cannot affect the template image or any other branch.
The CoW storage backend (btrfs/zfs/lvm) deduplicates unchanged data transparently at the block level, so branches are instant to create and only consume disk space for their own modifications.

**Static IP assignment**: Each branch receives a deterministic static IP on the bridge subnet at creation time.
`StaticIpAllocator` scans all existing instances for claimed `ipv4.address` values on NIC devices and picks the lowest free host address (`.2`–`.254`).
The IP is set on the Incus NIC device (so Incus is authoritative) and a `systemd-networkd` `.network` file is pushed into the stopped container before start, so the interface comes up statically at boot with no DHCP lease to expire.
A container does not wait for networkd to apply it (#801).
networkd is ordered after udev and configures eth0 about 200 ms into boot, while exec answers at about 80 ms, and every branch used to wait out the difference.
So the first exec after a start, the branch's setup script or the readiness probe of a stopped container's start, applies the file with `ip` (`InstanceNetwork.APPLY_STATIC_ADDRESS`).
That also gives a cold start what a branch has: its address before the shell is handed over, where it used to win a race against networkd by about 45 ms.
networkd adopts both when it comes up, since they are what it would have configured: the address is set with `brd +` and the route with `proto static`, without which systemd 262 deletes and re-adds each (docs/dev/PERFORMANCE-NOTES.md "Branch setup: the static address").
The file stays the one source of truth, so subnet migration, copies and existing instances need no extra handling.
Only a file for `eth0` with one address is applied: a VM's matches its NIC by MAC, and DHCP gives it the address before its agent answers.
`raw.lxc` `lxc.net.0.ipv4.*` keys would be as fast but were rejected: LXC numbers NICs in device order, so an added NIC puts the address on the wrong one, and naming `lxc.net.0` on a masked NIC (airgap) fails the start.
It is pushed root-owned `0644` explicitly: pushed with the local temp file's `0600`, `systemd-networkd` (which runs as `systemd-network`) could not read it, and only templates that already carried a `10-eth0.network` hid that, since overwriting keeps a file's mode.
Nothing reserves an address between the listing that finds it free and the write that sets it, so `StaticIpAllocator.claim()` holds a `HostLock` (`~/.cache/incus-spawn/locks/.static-ip.lock`; see "Lifecycle locking") from the listing until the caller's write returns (#815).
The name is dot-prefixed because the TUI's per-instance locks share that directory as `<instance>.lock`: an instance called `static-ip` would otherwise open, close and delete the claim's file.
The listing fails closed: one that cannot be read must not make every address look free.
Everything that does not depend on the address is read before the claim, so concurrent branches wait on each other only for one listing, the `.network` push and the write.
That includes the bridge, read once as a `BridgeAddress` (gateway, subnet, prefix length): branching used to read it three times, for the gateway, the allocation and the prefix.
The lock is per user, since it lives under `$HOME`.
Where it cannot be taken at all -- a home on NFS without lockd -- the claim warns once and goes on with only the in-process lock (`HostLock.acquireOrDegrade`) rather than failing every branch.
Incus's check below turns a collision into a failed branch, not a shared address, which is what `main` did before the lock existed.
A holder that never lets go still times out; only an unusable file degrades.
The claim and the stale-subnet repair report through the `Output` their caller hands them, so the TUI -- which runs that repair on its own screen before a shell -- captures them into its warning log instead of printing over itself (see design/terminal.md "Warnings while the TUI owns the terminal").
Writers it cannot see -- `sudo isx`, another host user's isx on the same daemon, a manual `incus config device set` -- are mostly caught by Incus itself, which refuses a second NIC with the same `ipv4.address` on the bridge (409) and so fails the branch rather than sharing an address.
Mostly, because Incus validates before it commits and two concurrent writes can both pass; only the lock closes that window.
Nor does that check cover copies.
Incus deliberately creates a copy whose NIC conflicts with another and only logs it.
So a branch of a branch used to start with its source's NIC address and `static-ip` metadata.
The proxy then mapped the address to whichever of the two it listed last, and a copy left behind by an interrupted branch kept it for good.
`IncusClient.copy()` now drops both in the copy request itself (a device in the request replaces the source's whole; an empty config value unsets), from the source read `planCopy` already makes.
An address only ever enters an instance through `claim()`.
Duplicates made before this, or by a manual `incus copy`, can still exist.
So the proxy's `InstanceRegistry` no longer lets listing order pick the owner of a shared `static-ip`.
Incus will not start an instance whose NIC address another NIC holds, so the one running claimant owns it, and with none or several running the address maps to nobody (with a warning) rather than to whoever was listed last.
The lock is on the host rather than in the proxy: the address must be claimed in the branch's one write (#804), full-internet branches need no proxy, and the proxy only rebuilds its view from Incus anyway.
Templates do not have baked-in addresses — all CoW branches share the template filesystem, so a static address in the template would collide.
Every build container holds a claimed address only while it builds, so the proxy can serve it its template's accounts, and keeps DHCP in the guest.
Its claim also skips every address the bridge's DHCP server has leased (see design/accounts.md "Builds are served their template's accounts").
The base image (from `Sanne/incus-spawn-images`) provides `systemd-networkd` and bakes in a connectivity watchdog (30s systemd timer) that detects IP loss after host sleep/wake and restarts `systemd-networkd` to recover; `isx` only supplies the per-branch address.

**Machine-id**: Every instance has an `/etc/machine-id` of its own (#1305).
A copy carries its source's, and without this every branch of a template would be one host to the journal, to a DHCP server's DUID and to anything derived with `systemd-id128`.
`BranchFlow` pushes a stopped container branch a fresh ID (`MachineId.giveOwn`) right after the copy, a random v4 UUID without dashes, as systemd writes it.
A failed push only warns: the branch works, and shares its source's ID unless that was cleared.
A VM takes its ID from its SMBIOS UUID instead, at every boot (#1483).
systemd does that in a VM (KVM, and QEMU under TCG) whenever `/etc/machine-id` is empty, and the VM image keeps it empty: it ships the file empty and masks `systemd-machine-id-commit`, so the ID systemd mounts over the file is never written to disk.
That also rests on the root being read-only when PID 1 sets the ID up (the kernel's built-in `ro`): on a writable root PID 1 writes the ID straight into the file, and every copy would share it again.
The VM kernel has DMI for it (`appliance/kernel/vm.config`); without DMI systemd falls back to a random ID.
Incus makes a new `volatile.uuid` for every copy and keeps it across restarts, so each VM's ID is its own and stable, whatever it was copied from (a branch that has booted too) and however.
An instance that keeps its `volatile.uuid` (restored from a backup or an export beside the original) keeps the original's ID too, as it would any disk image of the same machine.
`appliance/test-vm-kernel.sh` boots the kernel with a new SMBIOS UUID each time and checks the guest's ID is that UUID, still mounted over the file rather than written to it.
**Why not a fresh ID and a reboot at a VM branch's first start**: a stopped VM takes no file push, and the guest does not run anything before PID 1 reads the file, so isx could only write a new ID once the agent answers and then reboot.
That adds a second boot (about 12 s under nested KVM, where a VM branch takes about 15 s), needs a stamp saying which sources were cleared and a pending mark for `--no-start` and for VMs started outside isx, and the first boot still sends DHCP and writes the journal under the source's ID.
A per-branch `systemd.machine_id=` would need no reboot, but this kernel's command line is built in; `systemd.machine_id=firmware` and the `system.machine_id` credential apply only while the file is empty.
**Why not the same for containers**: a container's systemd sees no per-copy UUID (PID 1 gets only `container=lxc` and its credentials directory), so isx would still have to make the ID up, and the push into the stopped copy costs about 15 ms and no boot.
Every template build and project build still empties the file in the guest before its last stop (`BuildAccounts.clearGuestProofs`), for a container branch whose push fails, and for VM images that commit the ID: those from before this, and the stock-based `-vm.tar.xz` for older isx.
Their branches of a template get an ID of their own (random without DMI), but a VM branched from another branch or a kept failed build still shares its source's until its template is rebuilt on the current image.
It unmounts the file first, since a transient ID systemd never committed is mounted over the one on disk, and is best effort like the push: a template that keeps its ID still works.
An empty file boots as any other boot.
`uninitialized`, the other value machine-id(5) offers for images, makes the boot a first boot.
On Fedora a first boot runs a full `preset-all`, which disables every unit the image and the template build enabled against Fedora's presets: `systemd-networkd`, its sockets, `systemd-networkd-wait-online` and the image's network watchdog timer (checked by booting the base image's rootfs with each value).
So `ConditionFirstBoot` units do not run again in a branch; on the base image those are only `systemd-firstboot` and `systemd-homed-firstboot`, which it masks, and `first-boot-complete.target`.

**VM deferred file pushes**: File push to a stopped VM is not possible (it requires the running `incus-agent` inside the VM).
For VMs, `BranchFlow` (behind both `isx branch` and the TUI) skips pre-start file pushes (network config, SSH keys, terminfo) and instead call `InstanceNetwork.pushDeferredVmFiles()` after starting the VM and waiting for the agent to become ready.
The network config (IP, gateway and the NIC's MAC address) is read from one instance GET at push time.
A VM's file matches its NIC by `PermanentMACAddress=` (the device's `hwaddr`, else `volatile.<nic>.hwaddr`), never by name -- the permanent address, so a VLAN or bridge built on the NIC, which takes over its MAC, does not match too.
Incus renames a container's NIC to the device's `name` (`eth0`).
But a VM guest keeps its kernel's predictable name (`enp5s0` on Incus's PCIe layout).
So the `Name=eth0` file a VM used to get did not match any interface and the VM ran on the base image's own DHCP config (#997).
That DHCP config still covers the first boot -- Incus's DHCP server hands out the NIC's `ipv4.address`, so the address is the same -- and the pushed file takes over from the next one.
A VM whose MAC cannot be read keeps DHCP rather than get a file matching no link or every link (a nested `docker0` included).
Because the file now applies, a stale-subnet repair must reach the guest too, or the VM would come up on its old address, which IP filtering drops.
The repair marks the VM `network-push-pending` in the same config write.
`isx init` and `isx doctor` (`migrateAllInstancesToNewSubnet`) cannot repair a running instance in place.
Incus validates a running instance's NIC update against the address it holds now, which the subnet change left off the bridge's subnet.
So it refuses the very update that would move it (#1009).
They stop it, warning that they do, move it, and start it again through `startForUse` (new secret, host devices); a container boots its new file, and a VM gets its file once its agent answers.
A guest that ignores the shutdown is never forced, and a frozen instance is not stopped (a stop waits on a guest that cannot answer).
Both are left as they were, with a warning to repair them again once stopped or resumed.
Any other VM gets it at its next `isx shell` or TUI shell.
`ensureReady` reads the mark from the same instance GET that gives it the status, and pushes whatever the status, since a VM started outside isx after the repair (`incus start`, autostart after a host reboot) is already running and has booted its old file.
A VM branched with `--no-start` owes its file the same way, since the push after start never ran.
`configureBranch` marks it (`BranchSettings.startsNow` false) in its one write, the one that claims its address.
So the mark costs no request.
Its first start through `ensureReady` -- `isx shell`, `isx run`, the TUI's shell, or MCP `start_instance` (`InstancePrep.prepare`) -- delivers the file, as for a repair (a start that does not go through it, such as `isx project update`'s bare `incus.start` or a plain `incus start`, boots it on DHCP with the same address until the next one that does).
Without it such a VM stayed on DHCP for good, with the lease-expiry-over-sleep/wake problem static addresses exist to avoid (#1004).
A started branch is not marked: it gets its file right after the start, and marking it would cost a write to clear.
The mark is not a reassignment, so it does not bring back the "Network address moved" banner, which only `fixStaticIpIfNeeded`'s actual reassignment shows.
The mark clears once the file is pushed and `networkctl reload` succeeded -- a failed reload leaves the guest on its dropped address, so it stays owed and the user is told -- or when there is no file to push (no readable MAC: DHCP covers the VM).
A copy drops it with `static-ip`, since it is owed to the source's guest.
The reload needs no interface name either: it re-reads the files and reconfigures every link whose file changed.
For the same reason the post-start setup script waits for the instance's assigned address on any link (`RuntimeSetup.addressUpCheck`) rather than for an address on `eth0` (with no recorded address, for a default route, which a nested `docker0` does not add).
On a VM that wait never succeeded.
Every VM branch spent both of `pollUntilReady`'s runs (~35 s) on it before warning that setup may not be complete.
Waiting for the assigned address rather than any address also keeps a nested bridge that comes up first from passing for the instance's network.

The TUI branch modal supports:
- Custom name
- GUI and audio passthrough (Wayland + PipeWire + GPU)
- Network mode selection (full internet / proxy-only / airgapped) via three-state radio
- Inbox mount (read-only host directory for sharing files into the container)
- VM resource limits (CPU, memory, disk)

The modal only collects inputs.
The branch itself is made by `BranchFlow`, the same `preflight()`/`create()` as `isx branch`.
So a TUI branch gets the template's and source's account selection, the proxy refresh before start, and the CA, `resolv.conf` and identity repairs after it.
It used to be a hand-kept copy of the flow that skipped all of those, so a branch reusing a destroyed instance's static IP could be served that instance's credential account (#800).
Its initial values come from `BranchFlow.defaultsFor()` too -- the one rule `create()` applies to whatever a request leaves null: GUI and KVM on when the source's definition sets `gui: true` / `type: kvm` or the source itself has GUI or KVM (GUI only for a container, since passthrough's GPU device would keep a VM from starting; only from a Wayland session, by the checks `configureGui` makes).
Neither is on by default for an untrusted source ([host-resources.md](host-resources.md) "Project-local templates are confined to their project").
Where the source asks for GUI or KVM but does not get it by default, a note says why -- printed by `create()` with the branch's progress, for the dialog too, which leaves an untouched box to the default -- rather than errors.
`Request.defaults()`, `isx mcp`'s request, pins GUI off whatever the template says, which `BranchDefaultsTest` holds.
The adaptive CPU, memory and disk limits for the source's machine type are defaults too, worked out only when asked for (on macOS the memory default forks `sysctl`).
MCP control follows the same rule from the definition's `coordinator:` alone (#1812), since no copy inherits the grant, and `Request.defaults()` pins it off too.
The dialog used to compute its own, and its KVM rule already differed from the CLI's, which ignored the definition (#869).
For KVM, "the source itself" means a template's (built or project) `instance-mode: kvm`, but any other source's own `kvm-enabled` stamp: a branch inherits its template's `instance-mode` even when made with `--no-kvm`, which would otherwise hand `/dev/kvm` back to that branch's own branches (#1034).
`create()` takes those defaults, its machine type and the copy plan from the source read `preflight()` already made (`Preflight.sourceInstance`), and the dialog reads the source once for its defaults and account rows.
The action the new branch's shell opens with is shared the same way, `ActionResolver.defaultCommandForBranch` from that same read (#868).
The dialog used to resolve it by hand, without feature gates, transitive dependencies or `expand: repos`, and with three reads of its own.
Its reference comes from the current YAML, so changing it needs no rebuild.
But it is matched against the tools the source was built with (`BUILD_SOURCE`), which fails safe.
A tool added to the YAML and not yet built gives a plain shell rather than a launch of a binary that is not there.

**Branching from an unbuilt template**: When `isx branch --from <name>` finds no instance in Incus under `<name>`, it checks the loaded template definitions before reporting the name unknown.
If `<name>` is a defined template, `BranchCommand` distinguishes that from a typo or a missing instance so a person who saw it in `isx templates` is not told it does not exist.
At an interactive terminal in `table` format without `--owner`, it offers to build the template first and then branch from it, matching the TUI's branch action.
It releases `TemplateLock.reading` before prompting or calling `BuildCommand` (whose swap needs the template's lock exclusively), checks whether the target branch name already exists before asking so a build is not wasted on an existing name, and re-acquires the shared lock once the build finishes to branch from the new template.
With `--format`, with `--owner`, or without a terminal, it refuses without asking and names `isx build <name>`, since scripts and orchestrators must fail fast rather than wait on a prompt or spend minutes building.
The happy path where the source already exists in Incus still reads the source once under `TemplateLock.reading` and never pays for this check.

## Why a branch is configured in one write

Between the copy and the start, a branch used to change the instance's settings in nine separate writes: resource limits and the root disk size, the proxy-only keys, the NIC address, IP spoofing protection, the static IP metadata, type/parent/created, the account pins, and the removal of inherited KVM passthrough (a full PUT even when there was nothing to remove).
Each step did its own read-modify-write, and each write costs Incus ~11-13 ms on btrfs, mostly rewriting the instance's backup file (`UpdateInstanceBackupFile`) -- ~110 ms of the ~250 ms before start (#804).
The same write costs 6-10 ms inside the macOS appliance; the vsock tunnel adds about a tenth of a millisecond to it (see docs/dev/PERFORMANCE-NOTES.md "CLI latency on macOS").

`InstanceLifecycle.configureBranch()`, shared by `isx branch` and the TUI, reads the instance once and collects every change into an `InstanceUpdate` (config sets and unsets, device properties, device removals), which `IncusClient.update()` sends as **one PATCH**.
PATCH cannot remove a device, so when the copy inherited KVM devices the write is **one PUT** of the whole instance carrying all the other changes as well.
A removal of a device the instance does not declare is dropped rather than forcing that PUT (which also makes `devicesRemoveAll` of absent devices a read only).
Devices are sent complete -- their expanded config with the new properties merged in -- so a profile device such as `root` or `eth0` is overridden, not replaced by a fragment Incus rejects.
`InstanceLifecycleRequestBudgetTest` pins the one write.
Its read also gives the host checkouts' git remotes the host repositories and template the copy carried, so a branch does not read the copy again for them.
`configureBranch` returns that read with every config change of the write laid over it, and the start takes its config from it instead of reading the instance again.
Device changes are not laid over it: the snapshot's `devices` and `expanded_devices` do not show what the write changed, so code that needs the branch's devices must read the instance.
What this gives up: a config key that Incus or another process changes between that read and the start is not seen by the steps that use the snapshot.

One write cannot say which of its settings Incus refused, and the old separate writes existed partly to keep two apart: failing to pin the address is fatal, failing to enable `security.ipv4_filtering` only warns.
Incus rolls a refused write back whole, so on failure the write is retried once without filtering: failure surfaces the real error.
Success does not prove filtering was the problem -- the first failure may have been transient -- so filtering is then enabled separately with `applyIpFiltering()`, which warns as before if Incus refuses it.
The source address is what identifies an instance to the proxy, so a first failure must not quietly leave the branch without it.
Both extra writes happen only on the failure path.

Airgap rides in the same write: it masks each network device with `type: none` (`InstanceUpdate.replaceDevice`), which a PATCH can carry since it replaces a device whole.
Branching with network from an airgapped instance reads the profiles and writes their network devices over the masks airgap stamped, in that same write.
The devices a branch takes from its template and its request ride in the same write too (`BranchDevices`, #3375): the host resources and the zmx device, planned from that read, KVM passthrough and the `--inbox` directory.
Each was a settings write of its own after the branch's one, about 10 ms each before the start.
A copy carries its source's inbox, which that write removes, with the remembered source of a missing one (#3858).
A person named that directory for the source alone, and a branch that read it too would share a private directory with nobody told.
The branch warns that it left the inbox out, and somebody who wants it there repeats `--inbox`.
A project-local template's host resource is still checked against its project (`verifyConfined`) before its device is planned, and a refused mount target fails the branch before the write.
What each reports, and the zmx directory's links on the host, follow the write, once, since a write retried after a conflict plans again from its new read.
Only GUI passthrough still adds its devices in a write of its own, before this one, since it may push files.

## Why nothing is pushed into an instance just before it starts

`bench/trace-branch.sh` showed a full second of every 2.2 s branch spent idle inside Incus's start operation, right after it logged "Stopping forkfile".
Forkfile is the helper Incus runs to serve file pushes to a stopped container.
On start, Incus sends it SIGINT and waits for it to exit; forkfile exits once no transfer is open, but it re-checks only **once a second** (`cmd/incusd/main_forkfile.go`, Incus 6.23).
A transfer still counts as open until forkfile has finished `syncfs` on the root filesystem, which can outlast the HTTP response to the push.
So a start issued immediately after a push races that flush, and losing costs exactly one second (measured: 1149 ms against 142 ms with a 200 ms pause, same host).
isx pushed terminfo, and for SSH-capable templates the authorized keys, 1 ms before every branch start.

Both now travel inside the post-start setup script as heredocs (`buildSetupScript`), which costs no extra request, and `RuntimeSetup.prefetchAndStart()` -- shared by `isx branch` and the TUI -- does not push any file between reading the config and starting.
The terminal types in `InteractiveShell.STOCK_TERMS`, all in Fedora's `ncurses-base`, skip `infocmp`/`tic` entirely because they are already in the guest image.
What this gives up: a template whose `image_url` is not Fedora-based and lacks one of them in its base terminfo gets no copy pushed, so curses programs there report an unknown terminal until the template installs it.
For any other terminal type, the host's `infocmp -x` runs once per isx process, in the background (`Terminfo`, #3381).
A branch starts it before the copy, and only the setup script, built after the start, waits for it, so the start never waits for the fork.
Every way to open a shell in an existing instance (`isx shell`, `isx run`, the TUI, a workshop) starts the same read beside the instance's preparation.
The shell then waits for the host's answer: with no entry on the host the guest is not asked, and otherwise one guest exec checks for the entry and installs it when it is missing.
What this gives up: the shell waits for the host's `infocmp` even when the guest already has the entry, which matters only when that read outlasts the preparation.
An `infocmp` that hangs delays each shell by up to `Terminfo.READ_LIMIT`, since a failed read is not kept.
In a host tmux, the window's old name is read beside the terminfo step and waited for before the PTY opens, since a guest prompt may name the window and isx would then restore the guest's name.
The rename itself runs in the background and is waited for only when the session ends, so the window may show its old name for a moment after the shell opens.
On `isx shell` the guest's own `infocmp` check is skipped when this process already saw that instance hold the entry, keyed by Incus's `volatile.uuid`, which a copy and a re-created instance get anew.
So in the TUI only the first shell into an instance pays for the check.
Only an answer is kept: the entry, or `infocmp` saying the host has none.
A read that timed out or failed is read again by the next branch or shell, and a guest is remembered as needing nothing only after a real answer.
What this gives up: a host terminfo entry installed while the TUI runs, and a guest's entry removed meanwhile, are seen only by the next isx process.
Two related savings on the same path: `GuiPassthrough.removeGui()` returns after one read when the instance has no GUI state (it used to rewrite devices and config and push two empty files on every branch) and folds device and config unsets into one update when GUI state is present, and the setup script polls for the network address every 50 ms rather than every 0.5 s, which was ~400 ms of idle time per branch.
On the `isx shell`, `isx run` and `isx start` path, `InstancePrep.prepareWithInstance()` reads the instance and `config.yaml` once each, passing both through repairs, `readyForUse`, GUI health, `ShellPrep` and `ActionResolver`, only re-reading the instance if a repair or start mutated it.
The tools and templates `isx shell` and `isx run` resolve actions from are found through that config's search paths, so entering a running instance reads the file once.
Starting a stopped one takes the proofs it delivers, and how long to wait until the guest is ready, from the same read and the same scan of the tool directories (`HostReads`, #3637).
A command that waited for another isx to let go of the instance reads config.yaml and the tools again for what it delivers, since that wait can last minutes.
How long it waits for the guest stays as first read.
A start by `isx start` or `isx mcp` never reads a project's own tools, and a shell's proofs take only the trusted definition of each name, so the directory isx runs from does not decide what a started instance is given.
What reading it before the start gives up: an account changed in another terminal while a stopped instance starts is not seen by this shell's account reconcile, so Git in the instance keeps the old author until the next `isx shell`, while the proxy already uses the new account's token.
The CA check has the same window: an instance started while `host-ca: propagate` is turned off elsewhere keeps the host's CAs until its next use.
The TUI's shell reads `config.yaml` again after its repairs, which are what start a stopped instance with network, so it has these windows only for an airgapped one.
`isx branch` accepts the same window.
A clone's tools and repositories come from its `build-source` stamp, and `ActionResolver` loads the template definitions only when that record is missing or incomplete, or to look up the default action of `isx run`.
`isx run` takes the instance's stamped address rather than asking `/state`, as `isx shell` does, and does not hold a shell back for the host integrations.
An action that runs on the host waits for them, since it may use what they register, such as the instance's machine in herdr.

Three kinds of file still go in before the start, because they must be in place at boot: a container's own `/etc/machine-id`, the static `.network` file, and the Wayland profile.d/tmpfiles.d files of a `--gui` branch (or the empty files that clear them, when a branch drops GUI state it inherited).
All are pushed well before the start.
The machine-id goes in first, right after the copy.
GUI setup follows it, and `configureBranch()` pushes the `.network` file just before its combined settings write, leaving that write, host integration and the runtime prefetch between it and the start.
That has been enough to finish the flush; if a trace ever shows the one-second gap again, the `.network` push is the next candidate.

## The interactive path ends where a person can type

A person branches when they have an idea, and the wait between the idea and typing about it is what they judge isx by.
So the path isx keeps short runs from the command to the first moment the instance's default action accepts input.
For a template whose default action is an agent, that moment is the agent's first screen.
The copy finishing, the start finishing and a shell prompt are steps on the way, and a figure that stops at one of them leaves out part of the wait.

Each piece of work on the path belongs to one of three classes, and its class decides where it runs.

- Work the start needs, such as the settings write and the files that must be in place at boot, runs before the start, collected into as few requests as it can be.
- Work the first screen needs, such as the secret and the proofs, runs in the one setup exec after the start.
- Everything else runs beside the start or after the person can type.
  The branch waits for it before it returns only when its own cleanup depends on it, as it does for the host's Git remotes (design/git.md "Auto-remote: added while the branch starts").
  The host halves of a template's tools (herdr, hc, Rex) start once the branch's SSH entry is written and run beside the shell that follows, on `isx shell` and the TUI's shell too (#3376).
  So do the last two steps of a branch's own start: the durable writes of its SSH entry, and the read and write that record its boot (#3750).
  The integrations wait for the SSH entry on their own thread, since they read it.
  Their messages, the `SSH access: ssh <name>` line included, are held and printed when the person leaves the shell, and a command without a shell, such as `isx branch --format=json` or `isx mcp`, waits for them before it returns.
  They start after the branch's last step that can fail, so a failed branch's cleanup never runs while one of them is still adding the instance to its tool.

A branch reads config.yaml and scans the tool directories once, in its preflight, and hands that read to every later step: the proofs, the CA check, the account-identity reconcile and the action's resolver (#3374).
A step that read them again would make the person wait for the same files several times in a row.
What this gives up: a change to config.yaml made while the branch runs reaches it only at its next start.
Its preflight also loads the CA and, with host CA propagation on, reads the host's own CAs and blocklist once, and the CA check after the start compares the branch's stamp with that read (#3382).
Only a stamp that does not match it makes the check read them again, under the trust lock, before it repairs the instance.
A preflight that asked the person a question keeps no set, so the check reads it afresh.
What this gives up: a host CA added or blocklisted while the branch copies reaches the branch at its next use, as it reaches every other instance.

A check that guards against a rare fault follows the same rule.
It runs beside the start, or only when something isx already read shows the fault, and it does not add a step that every branch waits for.

What this gives up: work moved off the path reports later, so its messages come after the start's steps and its failure is a warning about an instance that already runs, never the branch's failure.
An SSH entry that could not be written is such a warning.
If isx is killed in the few milliseconds before the boot is recorded, the next `isx shell` gives the instance a new secret, as it does after a reboot isx did not make.
Code that overlaps the start is harder to reason about than code that runs in sequence, and needs a test for the order it no longer guarantees.
A feature that would be one line before the start costs more to write this way.

`InstanceLifecycleRequestBudgetTest` pins the Incus requests of these flows, `BranchReadsConfigOnceTest`, `ShellReadsConfigOnceTest` and `StartReadsConfigOnceTest` the reads of config.yaml and the tool scans, and `bench/cli.sh`, `bench/trace-branch.sh` and `bench/claude-start.sh` measure the wait against a real Incus.
The measurements are in docs/dev/PERFORMANCE-NOTES.md "CLI latency baseline" and "Claude Code's first screen".

## Resource Limits (Adaptive)

Detected at branch time from host resources (`ResourceLimits`):

- **CPU**: VMs get `available_cores - 2` (host keeps 2 cores), no more than 8, and on a hybrid host no more than its top tier's physical cores, minimum 1 (#1238, see docs/dev/PERFORMANCE-NOTES.md "VM boot: where the wait goes"); containers are not pinned
- **Memory**: containers a ceiling of `ResourceLimits.CONTAINER_MEMORY_SHARE` of total RAM, to the MiB, with swap allowed up to total RAM (on macOS that share of the VM's RAM, as a percentage, and no swap limit); VMs 25% of total RAM, capped at 16 GiB, at least 4 GiB (but never more than `ResourceLimits.VM_MEMORY_SHARE` of it, on hosts too small for that floor)
- **Disk**: 100GB root disk (a ceiling: CoW storage is thin-provisioned)

Overridable with `isx branch --cpu/--memory/--disk` and via the TUI branch modal (for VMs, all three fields are shown).

**Why VMs get a separate, smaller memory default.**
`limits.memory` means two different things.
On a container it is a cgroup ceiling: nothing is reserved, and the ceiling just stops one runaway from taking the host down.
On a VM it is the guest's RAM size.
QEMU allocates lazily, but the guest kernel treats all of it as its own and grows its page cache into it, so after one large build a VM holds most of its `limits.memory` on the host.
Two VMs at the container's share each overcommit the host.
Idle vCPUs cost almost nothing, so the CPU default is not held to the same standard.

**A container's ceiling is most of the host's RAM, and it may swap** (#3372, decided by Sanne).
The ceiling is `ResourceLimits.CONTAINER_MEMORY_SHARE` of the bytes the host reports, written as whole MiB (`ResourceLimits.adaptiveMemoryLimit`), never rounded to a GiB or written in decimal `GB`, which Incus reads as 1000s.
On a small host such as an 8 GB laptop, a project's build and tests then have room, and a JVM's default heap, a quarter of the ceiling, grows with it.
Incus gives a container with a hard `limits.memory` a swap limit of 0 unless `limits.memory.swap` is a size; unset, `true` and `false` all give 0 (measured on Incus 6.23).
So every container given a memory limit, by default or by `--memory`, also gets `limits.memory.swap` set to the host's RAM (`ResourceLimits.containerSwapLimit`), and the host's own swap is the real bound.
Both keys go in the write `configureBranch()` already makes, at no extra request.
The ceiling stays hard: `limits.memory.enforce=soft` would only slow a runaway, and stopping a runaway is what the ceiling is for.
What it gives up: a runaway can fill the host's swap as well as its ceiling, which makes a desktop that swaps to a slow disk sluggish where the runaway's process used to be killed.
One instance at its ceiling leaves less of the host's RAM for the desktop.
Several instances at their ceiling overcommit the host sooner, though a ceiling reserves nothing, so that was already so.
On a host whose RAM cannot be read, a container gets a fixed ceiling and no swap key, since there is no size to give.
An Incus without the `instance_memory_swap_bytes` API extension, such as Incus 6.0 in Ubuntu 24.04, refuses a size for the key, so there a container gets the ceiling and no swap key (`IncusClient.takesSwapSize`, read from the `/1.0` a connect already holds, and remembered only once the daemon answered).

On macOS a container gets the ceiling and no swap key (measured on a 16 GiB Mac, Incus 7.0.2).
The appliance's Incus finds no swap accounting (appliance/DESIGN.md "Expected Console Warnings"), so it refuses a swap size beside a memory limit with "Cgroup controller is missing", which failed every branch.
For the same reason it sets no swap limit of 0 there: without the key `memory.swap.max` is `max`, and a container that allocated 8 GB in a 6.3 GiB VM put 2.4 GiB of it in the VM's swap.
Chosen: no key on macOS.
Alternative: make the appliance's Incus find the accounting, by giving it an `init.scope` cgroup to look in; its containers without the key would then get a swap limit of 0, existing ones included.
The cgroup that protects the appliance's daemons is laid out so that Incus still finds none (appliance/DESIGN.md "The daemons' memory").

**On macOS the ceiling is a percentage, which Incus reads against the VM's RAM** (#3569, decided by Sanne).
A size worked out from the Mac's RAM was larger than the VM, so the ceiling never bound: one runaway could take all of the VM's RAM and swap, and the VM's kernel then chose which process of which instance to kill.
isx writes `ResourceLimits.CONTAINER_MEMORY_SHARE` as `limits.memory=<n>%`, and Incus works out the bytes at each start from the RAM of the machine it runs in, the VM.
So a branch needs neither the VM's size nor a request for it, and the ceiling follows the VM when its size changes.
Incus multiplies the VM's `MemTotal`, which the kernel counts in KiB, by 1000 instead of 1024, so the ceiling is about 2% below the share: 78% of `MemTotal` for a share of 80% (measured on Incus 7.0.2).
Alternative: a size, from the VM's RAM recorded in a state file when the VM starts; it would be exact, but wrong after the VM's size changes, and a second record of what the VM has.
What it gives up: a build that needs nearly all of the VM's RAM now reclaims and swaps at the ceiling, where before it could use the rest of the RAM first.
An instance's ceiling also changes when the VM's size does, without anyone touching the instance.
The warning that a branch has less memory than its tools need reads a percentage against the VM too, the default's and a person's own `--memory 50%` alike (`VmManager.memoryBytes`).
A `--memory` that reaches the VM's RAM is a ceiling that never binds, so when the tools need that much the warning asks for a larger VM instead.
It counts a few percent of the VM's RAM as the kernel's (`BranchFlow.MAC_VM_USABLE_SHARE`), an estimate, since the exact figure would cost a request.

The values apply to new instances only (Sanne's decision on #3372).
A branch's own write sets them, so a branch or fork made from now on has them, a branch of a template built earlier included, and no template needs a rebuild.
An instance made before keeps its ceiling and gets no swap: isx does not rewrite it at a start, and `isx doctor` does not report it.
Chosen: new instances only, so isx never changes the limits of an instance someone is using.
Alternatives: rewriting an instance at its next start, which would also change a ceiling a person chose, unless isx guessed which values were its own default.
A person moves an instance by hand, as docs/dev/MIGRATIONS.md "Containers made before swap was allowed" says.
A VM's two shares, its floor on a small host and the raise to its tools' need, stay at `ResourceLimits.VM_MEMORY_SHARE`: a VM's `limits.memory` is its RAM size, held by QEMU once touched, so it did not follow the container's ceiling.

**Free page reporting.**
VMs also get virtio-balloon free page reporting, set through `raw.qemu.conf` (`[device "qemu_balloon"] free-page-reporting = "on"`, which Incus merges into its own balloon device).
Without it QEMU keeps every page the guest ever touched until the VM stops, unless a balloon target takes it.
With it, pages the guest frees are returned to the host, so memory freed after a build is given back instead of lingering until shutdown.
Page cache still counts as used, so this complements the smaller default rather than replacing it.
`InstanceLifecycle.prepareVmBuild()` applies it at VM build and at derive (whose parent may predate it).
At branch (whose template may predate it) `configureBranch()` adds it to its one write, at no extra request.
A `raw.qemu.conf` someone else set is left alone, because a merge that breaks the QEMU config leaves a VM that won't start.
QEMU rejects unknown device properties, so this needs QEMU 5.1 or later.

**What free page reporting leaves on the host, and the ways to give it back** (#2741).
With reporting on, a VM holds on the host what the guest uses, its kernel's and processes' memory and its page cache, and gives back what it frees (docs/dev/PERFORMANCE-NOTES.md "What free page reporting gives back, and what it leaves, on Linux").
Of that, clean page cache is the part left to return, and the guest's own reclaim returns it: what `memory.reclaim` or `drop_caches` frees is reported once it forms free blocks of a huge page's size, and dropped by QEMU.
The options differ in who decides and what the guest can still grow to:
- *Reclaim in the guest* (`memory.reclaim` on the root cgroup, or `drop_caches`) leaves the guest's size alone, so the `--memory` a person picks and the memory tools declare (#2355) stay what it can grow to.
  It gives up the cache: the next build reads those files from disk again.
  It needs reporting on, which a VM instance on Linux has unless someone else set its `raw.qemu.conf`.
- *A balloon target* caps the guest at the target until the host raises it again, unless the device offers deflate on OOM, as the Mac's does: then a guest that runs short deflates the balloon itself, slowly.
  On Linux, QEMU returns that memory to the host whether the guest freed it or not.
  On a Mac, a lower target takes the memory from the guest but at first gives back only a small part of the machine process's footprint.
  Over cache the guest had freed, macOS takes back about a quarter of what the balloon took once the Mac runs short of memory, and only then (docs/dev/PERFORMANCE-NOTES.md "What a balloon target gives back on a Mac").
  Something on the host has to decide the target and raise it before the guest needs the memory, which isx does not do today.
  On Linux the only process isx always keeps running is the proxy, and on macOS the launcher, `isx-vm`, runs beside the VM and is where a target would be set.
- *Free page hinting* (`free-page-hint`) serves only migration: QEMU reads the hints while it copies a VM to another host, and returns nothing to the host otherwise.
- *virtio-mem* changes the guest's size by plugging memory blocks, so something on the host has to decide the size, as with a balloon; it was not tried.

None of them is applied yet: which to build, and when it runs, is open on #2741.

## Container Configuration

**Capabilities**: `lxc.cap.drop =` (don't drop any — the container is the security boundary).

**The root is mounted `noatime`** by a mount hook in the same `raw.lxc` (design/templates.md "A container's root is mounted `noatime`").

**The podman tool masks `/dev/.incus-mounts` in rootful mode** (#3010).
Incus mounts its staging directory for hot-plugged disks there, owned by the host's root (which maps to `nobody` inside the instance) with mode 0711, so the instance's root cannot list it.
Rootful podman's `--privileged` (Testcontainers' Ryuk) opens every directory under `/dev`, and fails on that one: podman skips LXD's `.lxd-mounts` but not `.incus-mounts`.
The tool's `isx-podman-incus-mounts.service` lays a small tmpfs named `isx-podman-mask` over it at every boot, before podman can start, and does nothing outside an Incus container.
What it gives up: Incus moves an unshifted disk into a running container through that directory, so such a hot-plug fails under the mask.
isx's own hot-plugs into running containers are shifted on Linux, and an idmapped mount does not pass there.
On macOS a build's repository references are unshifted, so the build lifts the mask, by that name and never Incus's mount beneath it, for each one it attaches, and lays it again once the disk is in place (`RepoCloner.UNCOVER_STAGING_DIRECTORY`).
Primes of other repositories run meanwhile, so a prime that starts rootful `podman --privileged` while a reference attaches can fail.
That needs a Mac, rootful Podman, two repositories and a container in a prime, and the mask is off for one attach at a time.
A mask that cannot go back is a warning: the reference stays attached and is detached as usual, and only that build's rootful `podman --privileged` fails, since the template lays the mask at every boot.
It lives in the podman tool, not in every image, until a podman that skips `.incus-mounts` ships; rootless podman does not need it.

**AppArmor's user namespace restriction** (`/etc/sysctl.d/99-incus-spawn-userns.conf`, written by `isx init` only after a yes, #3010).
Ubuntu 24.04 and later set `kernel.apparmor_restrict_unprivileged_userns=1`, which refuses user namespaces to unconfined programs.
Incus adds `userns` to each container's AppArmor profile, but `security.nesting=true` stacks profiles and the nested runtime runs unconfined, so podman fails with `clone: Permission denied`.
The switch is the host's, so lifting it removes the restriction for every program there, not only in instances.
So isx lifts it only after a question that says so, where Enter and no terminal are no (`HostSetup.askToLiftUserNamespaces`).
A first run on a host that has it on asks with its other questions; how its setup acts on the answer is in design/init.md "Nothing is taken from experienced users".
Later, the step `isx init podman` asks, from the menu or alone, and `isx doctor` notes it until someone answers yes.
A Mac has neither the step nor the question, since its Linux VM restricts no user namespaces.
The setup itself never asks.
A yes is kept in its own file, which the proxy step of later runs applies again without asking.
A host without AppArmor has no such switch, and is not asked.
An isx that runs in a container, such as one inside an instance, reads the switch of the kernel it shares, which no sudo there can write (`HostSetup.inContainer`).
So it never asks, ignores a yes given there, and both the step and `isx doctor` say that only the outermost host can lift it.

**Host sysctl relaxation** (`/etc/sysctl.d/99-incus-spawn.conf`, applied by `isx init`):
- `kernel.perf_event_paranoid = -1` — unrestricted perf profiling (kernel-inclusive sampling, hardware counters where available)

**Kernel same-page merging** (`/etc/tmpfiles.d/incus-spawn-ksm.conf`, applied by `isx init` on Linux): sets `/sys/kernel/mm/ksm/run` to 1.
QEMU marks guest RAM `MADV_MERGEABLE` by default, and VMs branched from one template hold many identical pages (kernel, JDK, libraries, page cache of the same files), so KSM lets them share one copy.
It costs some host CPU for scanning, bounded by the kernel defaults (`pages_to_scan`, `sleep_millisecs`, and `smart_scan` on 6.7+), which isx does not tune.
Containers are unaffected, because their processes do not opt in.
KSM breaks transparent huge pages it merges into 4K pages, trading some TLB efficiency for memory on the shared pages only.
Init leaves KSM alone when `ksmtuned` is active, since that daemon owns the knob.

These are host-wide because they are not namespace-aware.
`kernel.dmesg_restrict = 0` and `kernel.yama.ptrace_scope = 0` hold by default (`dmesg_restrict`'s default is 0; Yama is not compiled into the appliance kernel, so ptrace is unrestricted).

**Unprivileged ping** (`net.ipv4.ping_group_range`): the range is per network namespace, not host-wide, and the kernel's default (`1 0`, read as `65534 65534` in a container) admits no group.
Fedora's `ping` carries no `cap_net_raw` and relies on that range, while `CAP_NET_RAW` in the container helps only root.
Fedora's `50-default.conf` opens the range to every group ID, but in a container the kernel accepts only a range whose first and last group IDs are both in the container's ID map, so that write fails and is ignored.
The base image sets `0 65535` instead (`/etc/sysctl.d/60-isx-ping.conf`, `fedora/configure-base.sh` in incus-spawn-images), which covers every user and group Fedora creates and stays well inside the map's size (`security.idmap.size` in `BuildCommand`).
It does not take the map's exact size, which is set in this repository, so the range holds as long as the map keeps at least 65536 IDs.
Its line has no `-`, so if the map ever shrinks below that, `systemd-sysctl.service` fails and the instance shows degraded rather than `ping` failing silently.
Writing the range at every start would fix older instances without a rebuild, but it adds work to the start path for a setting that belongs to the image.
`setcap cap_net_raw+p` on `ping` is not used: a file capability in an unprivileged container is tied to the namespace's root ID, and it gives every user raw sockets rather than ICMP echo.

**DNS**: systemd-resolved disabled, `/etc/resolv.conf` points at Incus bridge gateway (`incusbr0`).

**Terminal title**: The host terminal title is set to `isx:<containername>` during `isx shell` sessions (via OSC escape sequences), and to `isx` while the TUI holds the terminal.
Each first saves the title it found on xterm's title stack (`Output.pushWindowTitle`) and restores it when it ends, so leaving a shell gives back the TUI's title and quitting the TUI gives back the terminal's own.
A terminal without a title stack ignores the save and the restore, so a shell leaves it with no title, as every terminal was before, and quitting the TUI now clears the title it used to keep when no shell was opened; the TUI sets its title again whenever a shell returns to it.
Inside containers, `PROMPT_COMMAND` in `.bashrc` overrides Fedora's default title-setting to maintain the `isx:<hostname>` title.
Claude Code's built-in terminal title override is also suppressed so the container name stays visible.

**Interactive shells need a terminal, and only a lost session is retried.**
The PTY session reads keystrokes from `/dev/tty` and writes to stdout, so with no terminal there is no session to have.
`IncusClient.interactiveShell()` refuses up front (`hasTerminal()`: stdin and stdout a terminal, `Console.isTerminal()`) with a `NoTerminalForShellException`.
`execPty` opens `/dev/tty` before it posts the exec, so a missing controlling terminal is refused the same way rather than after a process was started in the guest.
The reconnect loop retries only an I/O failure of a session that could run; it never retries `NoTerminalForShellException`.
Before #1027 a script or agent running `isx branch` hit the failed `/dev/tty` open after the exec, which read as a lost connection: ten reconnects and ~76 s, each starting another exec, then `PTY exec failed`.
Since the branch itself had succeeded, `isx branch` now reports it, says how to connect, and exits 0 without a shell; `isx shell` refuses before starting the instance, with exit status 1.
Requiring stdout too means `isx shell <name> | tee log` is refused, where it used to work: it is the convention `confirmDestructive` already uses, and a shell whose output is not a terminal cannot be drawn correctly anyway.

**A shell names the session it enters** (#2059).
With zmx or tmux auto-attaching, every shell entered the session `isx`, so a second terminal mirrored the first.
`ShellPrep` now carries a `ShellSession`: the default `isx`, a named one (`isx shell --session <name>`), a new one (the TUI's `n`), or none (`--no-attach`); `InteractiveShell.innerScript` turns it into the login's script.
A new session is named in the guest, by the first free number from 2 that `zmx list --short` or `tmux has-session` does not hold, so naming it costs no round trip.
The shell keeps the number it chose in the guest's runtime directory under a key made once per shell, so a reconnect, which runs the same script, re-enters that session rather than taking the next number and leaving it behind.
Two `n` presses at the same moment can still pick the same number; that race was judged too rare to lock against.
A session asked for is entered even when the host terminal is in tmux, where the default one is skipped, since the user asked for it.
Its multiplexer is the one that auto-attaches, else zmx, else tmux; with neither, the plain login shell is independent already.
A template's `shell-command` runs in the session asked for, in zmx as before, and outside any session with `--no-attach`.
A name is held to `ShellSession.NAME` (1 to 32 of `[A-Za-z0-9_-]`, never a leading `-`, which zmx and tmux would read as an option) and checked before anything reaches Incus, so the script needs no quoting and the host link (`isx-<name>.<session>`, design/host-resources.md) stays unambiguous.
Alternatives: only `--no-attach` loses persistence, the reason zmx is installed; a host-chosen name needs a second path where the host cannot see the sockets (macOS, tmux); Ctrl or Alt+F2 are unreliable across terminals, while `n` already means "new" on a template row.
In the TUI, the instance context line and F3 details hint `n New shell` only when `IncusClient.ShellPrep.autoAttachesSession` reads zmx or tmux auto-attach from the instance's `BuildSource` stamp, since without auto-attach F2 already opens an independent shell and 80-column screens have no room for a redundant hint.
F3 still handles `n` on every instance, and drops only the `n` hint when it would clip `F3/Esc Close` on a narrow terminal.
The context line likewise drops its `n` hint when it would push `Space Mark` past the screen's width, since at 80 columns that line is the only place Space is hinted.
`AboutModal` lists `n` right under `F2/2` as a second shell that does not mirror F2's, and again below as a new template that builds on the selected one, each saying what the person gets rather than naming a session or a tab.

**Ctrl+Z in an action leaves a shell that `fg` resumes it from** (#2333).
An action or a template's `shell-command` used to run as `su -c "<command> || exec bash --login"`, or as `bash -c` inside zmx.
Neither shell has job control, so the command's process group has no parent in its session outside the group, which makes it orphaned.
Claude Code suspends by handing the terminal back and sending `SIGTSTP` to its process group, and the kernel discards that signal for an orphaned group.
Claude Code then waited for a `SIGCONT` that never came, with nothing reading the terminal, and the session was lost.
`InteractiveShell.underJobControl` now runs the command as the first job of `bash -i`; the rcfile turns job control on with `set -m`, since bash enables it only after its startup files.
The command keeps the login's exported variables, as before, and the rcfile reads `~/.bashrc` only after it, for the prompt.
A function or alias a profile script defined without exporting it no longer reaches the command, since the shell is a new one.
The extra shell adds 0.0-0.3 ms to a launch of about 77 ms (docs/dev/PERFORMANCE-NOTES.md "The job-control shell around the action").
Ctrl+Z then stops the command at that shell's prompt, and `fg` resumes it.
The command travels in the variable `ISX_ACTION`, so no quoting of the command can break the constant rcfile, which the shell reads from a quoted here-document on fd 3, since a login shell other than bash refuses a here-string.
The session still ends when the command succeeds and no job is stopped, and stays in a shell when it fails; what it gives up is that ending after a suspension, a `fg` and a clean exit leaves the user in that shell instead of returning.
A task join (`TaskJoin.guestCommand`) ends with `exit $rc`, so it does not exit while its agent is a stopped job (`jobs -s`); an agent that itself exits with 148 still ends the join with that status.
The fallback is now an interactive shell, not a login shell, since the environment around it already comes from a login.
`InteractiveShellJobControlTest` runs the script on a real terminal (util-linux `script`) and skips where that is missing, as on macOS.

**An action clears the visible screen before its guest draws** (#2569).
Coding agents such as Claude Code render inline from the cursor's row rather than on the alternate screen.
Without zmx or the status bar to clear the display first, `isx branch` and its progress lines stayed in the top half of the screen while the agent drew in the bottom half.
`IncusApi.execPty` now writes `ESC[2J ESC[H` once the session's WebSockets are open and the terminal is raw, whenever `InteractiveShell.clearsScreen` is true: for an action, and for a shell that zmx attaches.
It skips that write when `ShellStatusBar` is active, because `setup` already clears inside its scroll region, and when the host `TERM` is blank or `dumb`.
It writes `2J`, never `3J` and never the alternate screen, so scrollback stays intact and the conversation remains visible on exit (#888).
Plain shells (`isx shell`, `isx branch --shell`) keep prior output above their prompt as before.
What an action gives up is keeping branch progress lines on screen once the agent starts.

**What a branch printed is scrolled into the scrollback before a clear** (#3319).
Most terminals keep nothing of an erased screen, so the branch's steps were lost, the `Added git remote` lines that name the checkouts it changed among them.
zmx's attach erases the screen too (`ESC[2J ESC[H`), so a plain shell in zmx lost them the same way, and isx clears the screen for it as for an action.
Before the clear, `ShellStatusBar.scrollAway` writes a carriage return and one index (`ESC D`) fewer than the screen's rows, before any scroll region is set.
From the cursor's row that scrolls exactly the rows above it off the top of the whole screen, where terminals keep scrolled rows, and adds no blank row.
A terminal that also pushes erased rows to the scrollback, such as VTE, adds the cleared screen's blank rows after them, as it did before.
tmux keeps the screen on the alternate screen, so a shell it attaches is not cleared.

**Shell status bar**: `ShellStatusBar` pins a bar at the bottom of the terminal during every `isx shell` session, showing instance name, template, IP and network mode.
Its `setup` clears the screen only for a session `InteractiveShell.clearsScreen` names, as above; for a plain shell it scrolls up by the bar's rows (`ShellStatusBar.BAR_LINES`) only where the cursor stands on them, so what was above the prompt stays.
A terminal size query in characters (CSI 18 t, or CSI 19 t for the screen) gets the same dimensions as the guest PTY.
Otherwise tmux can replace the PTY height with the host terminal's full height and draw over the bar.
isx sends that answer itself, so it can reach the guest before the terminal's answers to queries the program sent ahead of it.
tmux matches each answer by its form, but a program that pairs answers with queries in order would pair them wrongly.
The answer is sent beside the person's keystrokes, so it can also land between two parts of a long paste.
While the guest does not read its input, only a few answers wait to be sent (the queue in `IncusApi`), and later ones are dropped, so a flood of queries cannot grow isx's memory.
After each frame of the program's output the bar draws its rows again, and sets its scroll region again only while the program has none of its own.
A region the program set with a bottom row within its rows lies above the bar, and replacing it would make tmux's panes or apt's progress line scroll in the wrong place.
The repaint's cost per frame is measured in docs/dev/PERFORMANCE-NOTES.md "The shell status bar's repaint per output frame (PR #2976)".
What keeping it gives up: the terminal holds one region, so a line feed on the shell's last row, below the program's region, moves the cursor onto the bar's rows, where a terminal of the shell's own height would keep it in place.
Programs that keep a region (tmux's status line, apt's progress line) draw below it by moving the cursor, so only a program that also writes line feeds below its region meets it.
A region reaching the bar's rows is taken back, and so is any region after a resize, a terminal reset (`reset`'s RIS, or DECSTR), DECSCL or DECCOLM, until the program sets its own again.
A resize still clears the visible screen, in a plain shell too: after the terminal reflows, the old bar rows may be anywhere, and the program in the shell redraws on its own `SIGWINCH`.
A host `TERM` that is blank or `dumb` gets no bar, as it gets no screen clear, since the bar's scroll region and cursor moves would reach it as raw bytes.
A terminal too short for the bar (`ShellStatusBar.fits`) gets no bar either, and the shell gets every row; growing taller draws it again.
Some serial consoles and `script` ptys report 0 rows, and a terminal ignores a scroll region of one row, so the shell's output would scroll the bar away.
There F12 opens no menu and goes to the shell, and a shrink to that size closes an open menu and gives the keys back to the shell.
It was opt-in behind the `shell-status-bar` feature until it had proven itself; it is always on now and has no setting to turn it off, so a `features:` list that still names it changes nothing.
Its menu adds no request: `isx shell` and the TUI build it from the read their shell's config comes from, and a branch from the read made before its start.
Loading the tool definitions it needs is paid on every `isx shell` instead.
The template definitions are loaded only when the instance's build record is missing or incomplete (docs/dev/PERFORMANCE-NOTES.md "Definitions the shell status bar's menu loads (PR #2976)").
It shows the static address stamped at creation rather than asking `/state`; only a networked instance without the stamp is asked.
It is asked only when the read shows it running, so a branch, whose menu comes from the read before its start, shows no address without the stamp.
An action's `${ip}` is the stamped address too, in the menu and in `isx run`.
The live state is not a safe substitute, since it also lists the guest's own bridges, and Docker's `docker0` comes before `eth0` (#3790).
What this gives up: an address changed by hand inside the instance is not used.
F12 opens a quick-action menu populated from tool actions with `shell_menu: true` and a `shortcut` -- only `url` actions, because the menu runs them while the session owns the terminal in raw mode, and a `command` action's process would share that tty with the shell (fighting it for keystrokes and writing past the bar).
Actions run on a virtual thread, so a slow URL launcher never holds up keystrokes, and through `ToolAction.executeWithoutPrompting`, which returns an error where `execute` would ask the user something (VS Code's missing Remote-SSH extension) and by default refuses, so a new action is safe until it says it never prompts.
A prompt would be drawn over the session and its Enter would go to the shell.
The TUI's F9 menu runs its in-process actions (url, clipboard) through it too, since the TUI still owns the terminal there (#982); only `isx run` and a `command` action deferred until the TUI has quit call `execute`, and may prompt.
The menu's first entry of its own, on `ShellMenu.LEAVE_KEY`, leaves the session from the host's side: it closes isx's end of the connection, as a closed terminal does, so it works when the guest is hung or a program holds the terminal.
Incus then ends the exec's command, so a zmx or tmux client dies and its session stays, while a plain shell is hung up.
The entry is therefore labelled Detach or Disconnect (`InteractiveShell.leave`), from what `innerScript` will run.
That script only learns in the guest whether the multiplexer is there, so every case isx cannot tell from the host is a Disconnect: a session asked for by name on an instance where neither zmx nor tmux auto-attaches, and a multiplexer a person started by hand.
A wrong Detach would lose work and a wrong Disconnect loses nothing; asking the guest on the key would be exact, and would fail on the hung guest the entry is for.
`execPty` returns such a session as ended, never as a lost connection, so no reconnect follows, and does not wait for Incus to report the command finished.
The program in the guest is cut off and resets nothing, so `cleanup()` first writes `ShellStatusBar.RESET_MODES`: the normal screen, no kitty key encoding, mouse reports or bracketed paste, a visible cursor.
A program that entered its full screen with mode 1049, as tmux and vim do, is left with 1049 too (`OutputBoundary.onSavedScreen`), which puts the cursor back where the person's own screen had it; without it what isx says next was written over the middle of that screen.
Any other program is left with 1047, since 1049 would move the cursor to a position nobody saved.
A reconnect keeps that knowledge, since the cut connection reset nothing on the host terminal and a reattach need not enter the full screen again.
A program is cut off as well when its instance is stopped or destroyed from elsewhere, as an agent is whose workshop is ended in another terminal (#3599).
The same reset is then written once no reconnect follows (`ShellStatusBar.sessionOver`), and only when `OutputBoundary` saw the program change a mode and not put it back, so a shell that ends by itself writes nothing more.
The choice does not rest on the exit code, since a killed program and a shell that returned that code look alike.
Between a dropped connection and its reconnect the modes stay as they are, because the program may still be running and would not set them again.
A signal that ends isx puts them back as well, in the wait between two connections too, where Ctrl-C is how a person gives up on the retries.
What it gives up: a program that changed only the key encoding, which `OutputBoundary` does not follow, is not noticed.
The entry is drawn before the tools' actions, so a narrow terminal cuts an action short and never the words that say whether the shell ends.
The commands say which entry was taken in their closing lines (`ShellFarewell`), never that the shell ended, which a Disconnect of a session isx could not see does not do.
No tool's action may take the key, nor the keys of the three entries below: `ShellMenu.ownEntryFor` names them for `ShellMenu.of`, which leaves such an action out with a warning, and for the validator.
What it gives up: with this entry every bar has a menu, so F12 is always the bar's, and a program in the guest that binds the plain key (mc) gets it only as a second press, which closes the open menu and goes through with its repeats and release (`EscapeSequenceParser.giveF12Back`); a modified F12 still reaches the guest.
A bar that offers neither the entry nor an action (`ShellStatusBar` without `setLeave`) does not intercept F12 at all.
Three more entries of its own follow the tools' actions, so a narrow terminal cuts them before an action the template chose to offer (#3364).
`ShellMenu.RESET_KEY` writes `RESET_MODES` (1049 or 1047 as above) for a session that goes on, after a CAN when the child's output stopped inside a sequence, and then reads the output afresh.
It is for a program that exited and left the terminal broken.
Pressed over a running tmux, it moves tmux's frame to the normal screen, where it draws into the scrollback, and turns off the mouse and cursor-key modes tmux still believes are on, until tmux redraws.
The bar cannot skip it there, since only the guest's script learns whether the session is tmux or zmx, which passes a program's modes straight through; the docs tell a person in tmux to detach and attach again.
It resets only the host terminal: a program that turned off echo on the guest's pty left that there, and only `stty sane` in the guest puts it back.
`ShellMenu.COPY_KEY` sends the instance's name with OSC 52, written at a boundary like a paint.
Nothing answers OSC 52, so the bar says what it sent and never that it arrived.
`ShellMenu.SPLIT_KEY` opens a second shell in a split of the host's tmux, and is offered only when isx runs inside tmux.
Its key is reserved everywhere, so a tool's key means the same in every terminal.
The pane runs `isx shell <name> --no-attach` (`TmuxSplit`), a plain login shell whatever session the first one is in.
So the two panes never show one session twice, and closing the pane leaves nothing running in the guest.
The alternative was a session of its own that outlives the pane; it would leave a shell nobody sees on the instance, for a split a person meant to close.
tmux gets the pane's command as separate arguments, so the person's `default-shell` never parses it, which needs tmux 3.0 or later.
It splits the session's own pane (`TMUX_PANE`) in tmux's default direction, a pane below at full width, where the menu keeps its room.
The pane's isx is the one a Host block runs (`SshKeyManager.isxPath`), and when that isx fails, the pane waits for Enter so its error can be read.
That isx gets the tmux server's environment, not the first isx's.
So a variable set only in the first shell's pane, such as `ISX_APPLIANCE_DIR` on a Mac, does not reach the second shell.
Both shells rename the same tmux window, and the second reads the first one's title as the name to put back.
So a session whose saved name and `status-right` are its own title and warning puts nothing back, and the first shell's restore stands whichever ends last.
Comparing with what tmux shows at exit was the alternative; it costs two tmux calls on every exit and keeps a name the guest set under `allow-rename` on the window for good.
A `url` action may name the macOS app its URL ends up in (`macos_app`, a bundle identifier), because on a Mac that app may show its window behind the terminal.
JetBrains Gateway does: `open` hands Toolbox the `jetbrains-gateway://` URL, and Gateway shows its connection dialog without becoming the active app, so the person has to find it by hand.
After the URL opens, isx runs `open -b <id>`, which activates the app and starts it when it is not running, at the times `Platform.ACTIVATE_AT` lists, on a background thread so neither F9, F12 nor the TUI waits.
There are several attempts because the app shows its window some time after it got the URL, and an attempt made before then leaves the window behind.
The app in front is read with `lsappinfo` before the first attempt and before each one, and the attempts stop once the target, or any app other than the one in front before the first attempt, is in front, so a switch the person made is not undone.
`isx run` exits right after its action, which would end the thread, so it waits for the attempts, up to `RunCommand.MAC_APP_WAIT`.
A value not shaped like a bundle identifier is ignored, so it can never read as an option of `open`.
A tool from a project's `.incus-spawn/tools/` gets its `macos_app` ignored (`ActionResolver`), since `open -b` starts any installed app, which is more than its URL's scheme reaches.
So does a stored copy of a tool that the TUI reads from the build stamp of a template a project's definitions built, since that may be the project's tool too (`ToolDefLoader.projectToolNames`).
What it gives up: a person who switches back to the terminal itself before the next attempt is brought back to the app, since isx cannot tell that from the app's window not having shown yet.
An app slower than the last attempt still opens behind the terminal, and in the TUI or an `isx shell` the attempts end if isx exits first.
`open -b` on a running app with no window sends it a reopen event, so an early attempt may open the app's own start window before the URL's.
When `lsappinfo` cannot be read, every attempt runs.
The menu is a `ShellMenu` (actions plus the `ActionContext` they run against, whose `parent` is also the bar's template label), resolved by `ActionResolver.shellMenu` from a single context, which `buildActionContext` builds from one instance read, plus `/state` for the address of a running or frozen guest without the stamp (#979, pinned in `ActionResolverRequestBudgetTest`).
An `expand: repos` action is offered once, for the repo the session's workdir is in (or below).
Each entry needs its own one-key shortcut (printable ASCII, case-insensitively unique).
`ShellMenu.of` drops, with a `Warnings.warn`, an action the menu could not dispatch or one whose key an earlier action already takes.
So what the menu shows, what a key runs and whether F12 is intercepted all agree.
With the flag off every caller passes `ShellMenu.NONE` and makes no extra Incus request -- the bar is opt-in, so its cost must be too (pinned in `ShellMenuTest`).
The bar uses a scroll region (`\e[1;{h-2}r`) to confine child output above it, and reports `effectiveHeight()` (real height minus bar lines) as the PTY height so the child never draws into the bar area.
Every paint -- after a child write, and for the menu, a flash or a resize alike -- goes through one method that draws only where the child's output stands between escape sequences and characters.
A frame can end inside a CSI, an OSC or a UTF-8 character, and writing there would cut it short.
So `OutputBoundary` tracks just enough of the stream to know, and a paint asked for mid-sequence happens after the next frame that ends on a boundary -- except that a paint the user is waiting for (the menu, a hint, an action's result) is drawn anyway after 150 ms, since a child gone quiet inside a sequence sends no next frame and the parser is already swallowing keys for the menu.
A resize arriving mid-sequence drops its clear, which would land after the child's SIGWINCH redraw and blank it.
`OutputBoundary` follows the terminal on CAN/SUB (abort) and on an ESC that restarts a sequence, and bar text is cut to display columns (wide characters take two), so a row never wraps.
All output goes through a `BufferedOutputStream` so child data, scroll region fixup and bar repaint reach the terminal in one `write()` syscall (one rendering frame), avoiding visible intermediate states.
Cursor position is preserved across the fixup with a single DECSC/DECRC pair wrapping the scroll region and bar rendering.
`emitLine` does not save/restore the cursor itself, since DECSC is a single slot and a nested save would clobber the outer one.
`cleanup()` (on exit and in the SIGTERM shutdown hook) closes the bar.
It erases both bar rows and resets the scroll region between a cursor save and restore (after a CAN if the child left a sequence open), so the host prompt follows the session's last output.
From then on nothing draws until the next `setup()` -- not a frame still in flight when SIGTERM's hook runs, not a flash timer, not an action that finishes after the session, which in the TUI path would draw over the TUI.
Known limits of the scroll-region approach: the repaint restores the bar's own scroll region over any a child program set (vim splits, less, tmux), its DECSC overwrites the child's one saved cursor, and setup and resize clear the screen.
The bar stays on the main screen rather than the alternate screen, which would cost the session its scrollback and erase its output on exit (measured in #888).
`EscapeSequenceParser` recognizes legacy F12 and kitty’s parameterized F12 directly in the input stream.
The menu matches encoded shortcuts by key code even when a guest requests associated text.
It consumes their encoded releases after the menu closes, since the guest never saw the press.
It also accepts kitty's alternate-key fields (`key:shifted:base`) and matches on the key code.
With Shift alone held, the shortcut is the shifted character the field names, and the key's repeats and release are consumed.
Only a press toggles the menu, and Caps Lock and Num Lock do not change the shortcut.
The parser consumes repeats and the release of an F12 press that toggled the menu, even if the modifiers change while the key is down.
A modified F12 press goes to the guest with its repeats and release.
Outside the menu, other input passes through, including long mouse reports and a bare Esc at the end of a read so vim sees it immediately.
An Esc inside an unfinished CSI or SS3 sequence starts a new sequence, so an F12 right after an aborted one is still seen, and outside the menu the aborted bytes are forwarded.
Two Escs in a row stay the guest's, since Alt+F12 arrives as Esc followed by F12's sequence.
The open menu accepts printable shortcuts and Esc in both plain and kitty encodings and discards navigation sequences such as SS3 arrows.
An Esc in menu mode consumes only itself, so a key typed right after it (or Alt+key) reaches the shell once the menu closes.
`OutputBoundary` lets BEL end only an OSC: DCS, APC, PM and SOS end at ST.
Each result reports how many bytes it consumed, and the caller feeds the rest of the read again.

## Filesystem Isolation
- Inbox mount is strictly read-only
- Host resources default to read-only; overlay mode provides an ephemeral writable layer but the host directory is never modified
- Clone filesystems are independent CoW copies — changes in one clone don't affect others or the template image

## SSH Key Management

incus-spawn manages a dedicated SSH key pair, per-instance SSH configuration and each instance's pinned host keys, so tools like JetBrains Gateway, `ssh` and herdr work without passphrase prompts or host key warnings:

```
~/.config/incus-spawn/ssh/
    id_ed25519          # managed private key (mode 600, no passphrase)
    id_ed25519.pub      # managed public key
    config              # per-instance Host blocks (managed by isx)
    known_hosts         # each instance's pinned host keys (managed by isx)
```

**Lifecycle:**

1. **`isx init`** generates the ed25519 key pair (via `ssh-keygen`) and prepends an `Include ~/.config/incus-spawn/ssh/config` directive to `~/.ssh/config` (idempotent, resolves symlinks for dotfile managers).
   Only top-level options outside `SshKeyManager.HOST_BLOCK_OPTIONS`, and not `ProxyJump`, may precede it: ssh keeps the first value it reads, so a global `User` there would override the block.
   Another `Include` may not either, since isx does not read its file, which can set the same options or a `Host *` block.
   Such a config counts as not including it, and init, or a branch or start that writes a Host block, prepends the Include again rather than editing the user's line.
   The key pair is also created lazily at first branch for users upgrading from older versions.
   A private key whose public half is missing gets that half derived again, since every instance trusts the old key.
   isx replaces a key `ssh-keygen -y` refuses for any reason other than an incorrect passphrase, a key whose permissions are too open included.
   A key isx cannot open, such as one a `sudo isx` left owned by root, is kept, and isx says which file it is and the `chown` that fixes it (#3053).
   A key with a passphrase is kept too, since `ssh-keygen` cannot ask for it without a terminal, and isx names the command that removes the passphrase (#3081).
   isx tells such a key from a damaged one by how the key file says it is encrypted: OpenSSH's cipher and KDF fields, or the PEM and PKCS#8 markers.
   isx passes `ssh-keygen` an empty passphrase so it never prompts.
   A key `ssh-keygen` then refuses as having a passphrase or being damaged, which it cannot tell apart, is kept too, and isx names both ways out (#3081).
   A pair whose `.pub` is there counts as present even when isx cannot read the private key, so instances still accept it and `ssh` fails with `Permission denied`.
   `isx init`, `isx doctor`, and each branch or start that gives an instance its Host block, then warn (#3075).
   Those warnings and #3053's error advise a `chown -R` of the whole SSH directory, since the `sudo isx` that left the key root's may have left the Host block config and the host-key pins root's too.
2. **`isx branch`** (`RuntimeSetup.acceptedKeys`): injects the managed public key and the user's first default key (`~/.ssh/id_ed25519.pub`, `id_ecdsa.pub` or `id_rsa.pub`) into the container's `authorized_keys`.
   The setup script writes that file whole as agentuser through `runuser` (`RuntimeSetup.WRITE_KEYS`), never as root (#1698).
   A branch of an instance copies the `~/.ssh` agentuser owns, so a symlink planted there must not steer a root write in the copy.
   It runs after the home's chown and under `env -i`, since agentuser can read the environment of its own processes.
   The secret delivery before it already unsets what it delivered, so `env -i` keeps out whatever else the exec carries.
   A file agentuser does not own, which the root write used to repair, is removed first, as agentuser may in its own `~/.ssh`; a root-owned `~/.ssh` itself is not repaired.
   Then, once the instance is up (`RuntimeSetup.configureSshHostEntry`), it writes a `Host <instance-name>` block to the managed config with `Hostname <address>`, `ProxyCommand isx ssh-proxy <instance-name>`, `User agentuser`, `IdentityFile`, `IdentitiesOnly yes`, `HostKeyAlias <instance-name>`, `HashKnownHosts no`, `StrictHostKeyChecking no` and `UserKnownHostsFile` naming the managed `known_hosts` by its absolute path.
   Before the block, it pins the host keys the setup script printed (`HostKeys.GUEST_SCRIPT`, on the answer `pollUntilReadyOutput` returns), so the setup exec carries them (#1863).
   The address in both is the static one `configureBranch` stamped, as on a start, so this costs no Incus request.
   It is never one the guest reports: the guest owns its interfaces, and pinning an address takes it off every other instance's line.
   An airgapped branch has no address, so its block has no `Hostname` and its keys are pinned under its name alone.
   After this, `ssh <instance-name>` just works, and so does a client that forces strict host key checking.
   An instance added to herdr also gets a `Host <instance-name>.start.isx` block (`SshKeyManager.addStartEntry`), the same but for `ProxyCommand isx ssh-proxy --start` and no `Hostname`, so herdr's connection starts it when it is stopped (#2038).
3. **Every later start for use** (`InstanceLifecycle.startForUse`, behind `isx shell`, `isx run` and the TUI) does the same for an instance with SSH, so a `--no-start` branch is reachable after its first start (#1640).
   The keys ride in the readiness probe's guest script (`RuntimeSetup.sshStartScript`), which adds only the ones `authorized_keys` lacks, so a key added inside the box survives.
   A TUI restart (`restartForUse`) adds them to its probe the same way, from its listing.
   A key counts as present by its base64 blob, so a copy the user restricted with `from="..."` is not added again unrestricted.
   That script writes as agentuser through `runuser`, never as root, since agentuser owns `~/.ssh` and a symlink there must not steer a root write.
   Root first only reads the file, so the usual start, with every key in place, skips the user switch.
   That read is bounded to two seconds, and a timeout counts as a key missing, since agentuser controls the file and the probe exec's limit, `IncusClient.READY_SCRIPT_LIMIT`, is far longer.
   It is skipped when `~/.ssh` or the file is a symlink, or the file is not a regular one.
   agentuser can still swap one in between that test and the read, which then only tells root whether another file holds a public key, within the same bound.
   A commented-out line does not count as the key.
   The probe also prints sshd's host keys, which `waitForReady` returns as its answer, and the start pins them before it checks the block (#1863).
   The Host block is written only when the managed config has none, one with another `Hostname`, one from before host keys were pinned, or one that runs an isx that is gone, from the stamped static address.
   It is also written while any other block runs an isx that is gone, since that write repoints them (#2916).
   The pin is rewritten only when it differs from what the probe reported.
   So a start pays no Incus request and no write for either.
   A TUI restart pins from its probe the same way.
4. **`isx destroy`** (and TUI delete): removes the Host block, and the start alias's, from the managed config, and the instance's lines from the managed `known_hosts`.
   A rename removes them under the old name; the stopped instance is pinned under the new one on its next start.

**Design decisions:**

- **`ProxyCommand` through the exec API** (a1086a1e, #128): `isx ssh-proxy` carries the connection over an Incus exec, so a client needs no route to the instance's address.
  That is what makes it work on macOS, where the address is inside the appliance VM.
  Its throughput is the exec relay's: see design/macos-and-vms.md "A bulk exec stream is framed large and read ahead".
  ssh shows a ProxyCommand's stderr on the terminal untouched, and the guest decides it, so it goes through `GuestStderr`, as `isx git-remote-helper`'s does.
- **A fresh `sshd -i` answers, not the running server** (#2998): once port 22 listens and `sshd -t` passes, the exec runs `sshd -i` on its own pipes.
  Before, `nc localhost 22` copied every byte to the running server over loopback, in 8 KiB chunks, which capped an `scp` (docs/dev/PERFORMANCE-NOTES.md "The `ssh-proxy` relay (issue #1643)").
  The fresh server sees the client's address as `UNKNOWN`, not loopback.
  So an authorized_keys `from=`, a `Match Address` block or an `AllowUsers user@host` judges another address, and may refuse a login the running server let in.
  It sees no local address or port either, so a `Match LocalAddress` or `Match LocalPort` block does not match where it matched `127.0.0.1:22`.
  `$SSH_CONNECTION` and `$SSH_CLIENT` in the session read `UNKNOWN 65535 UNKNOWN 65535`.
  isx's own readers, the clipboard and the TUI's terminal theme probe, only ask whether the variable is set, so they still see an SSH session.
  The service unit's options, environment and sandboxing are not applied, such as Fedora's `/etc/sysconfig/sshd`.
  With `UsePAM yes`, as on Fedora and Ubuntu, `pam_systemd` moves the session into its own `session-N.scope`, so restarting incus-agent leaves it running (the VM run checked a detached tmux).
  A guest without `pam_systemd` keeps the session in the exec's cgroup, where an incus-agent restart ends it.
  It reads `sshd_config` as it stands on disk, so an edit that was never reloaded applies at once.
  A server on port 22 other than this OpenSSH, such as dropbear or an sshd started with `-f`, is passed over whenever an OpenSSH `sshd` with a valid config is installed.
  isx's own setup relies on none of these: it writes no `from=`, `Match` block or unit option.
  The guard is `sshd -t` on each connection, whose cost is in docs/dev/PERFORMANCE-NOTES.md "`sshd -i` in place of `nc` in the guest".
  A config with an error, missing host keys or a missing privilege separation directory sends the connection to `nc` and the running server instead.
  That covers Ubuntu's socket-activated `ssh.socket`, whose `/run/sshd` is missing until its first connection.
  `sshd -i` failing after it starts cannot fall back, since it has already read ssh's banner from the exec's stdin, so it ends the connection.
  Containers, on Linux and in the Mac's appliance, are faster both ways (docs/dev/PERFORMANCE-NOTES.md "`sshd -i` in place of `nc` in the guest").
  On a nested VM, an Incus VM inside a KVM guest, an upload was slower, with `sshd -i` reading straight from incus-agent's stdin pipe (docs/dev/PERFORMANCE-NOTES.md "Through `isx ssh-proxy` against real instances").
  That was accepted for VMs too: it was not measured one virtualization level down, and the Mac did not show it.
  Keeping `nc` was the alternative: no change in behaviour, at the copy's cost on every transfer.
- **The ProxyCommand waits for sshd, the start does not** (#1699): a start returns about a second before sshd listens, so `ssh` straight after `isx run` was refused.
  The guest side first polls `/proc/net/tcp` for a socket listening on port 22, and only then hands the connection on.
  It polls only while `systemctl is-system-running` says the guest is still starting, and for at most 20 s by the wall clock.
  After boot, a stopped or failed sshd will not come, so the refusal is reported at once, as before.
  Waiting on the sshd tool's `ready:` check at every start was the alternative, but it would charge that second to starts that never use SSH.
  Retrying the exec after a refusal cannot work, since ssh has already written its banner into the first one's stdin.
  The probe reads the socket table rather than connecting, so a ready instance pays one `grep` and sshd does not log a connection.
- **A block follows isx when it moves** (#2916): a Host block runs isx by the absolute path `SshKeyManager.isxPath()` resolves, the first `isx` on the `PATH`.
  When a person moves between install channels, such as a build in `~/.local/bin` swapped for the package in `/usr/bin`, the old path is gone and `ssh <name>` fails with "No such file or directory".
  So a block whose isx is gone counts as stale, and every write of a block also points every other such block at the current isx, in the same locked write.
  A block running another isx that is still there stays as it is, so an isx started with another `PATH`, such as a GUI app's, never rewrites working blocks to its own path, or to a fallback that is not there.
  A start writes its own block while any block runs an isx that is gone, even when its own block is current, as for an instance branched since the move.
  So the first instance isx starts after a move heals the ones already running, which no start would reach.
  An isx that is gone itself, such as the `~/.local/bin/isx` fallback of one whose `PATH` lists none, repoints nothing, since it would only swap one missing path for another.
  `isx doctor` names the blocks whose isx is missing and changes nothing.
  The path is normalized and never made canonical: Homebrew's link in its prefix stays put across upgrades, while the versioned Cellar path it points at does not.
- **`Hostname` as a label** (4e271acb, #211): JetBrains Gateway resolves the host before it runs the `ProxyCommand`, and without the line it reported the instance name as not resolvable.
  It never dials that address: Gateway 2026.2 runs the `ProxyCommand` on macOS too, and logs the connection as `<Hostname>:<Port>` (#1600).
- **Host keys pinned by the instance's name** (#1863): `StrictHostKeyChecking no` alone leaves a client that forces `yes` on its command line with nothing to check.
  herdr 0.9.5 does, and its `-o` beats the config file, so with `UserKnownHostsFile /dev/null` it could never connect.
  The block keeps `no`, so plain `ssh` and Gateway behave as before and isx never prompts, and points at a managed `known_hosts` that holds the key.
  `HostKeyAlias <instance-name>` looks the key up by the name routing goes by.
  An address alone is no identity: `StaticIpAllocator` recycles addresses, and every branch of a template shares the host keys its build generated (`ssh-keygen -A` in the `sshd` tool), so an address-keyed pin would eventually report `REMOTE HOST IDENTIFICATION HAS CHANGED` (#1630 proposed that and was declined).
  Each line also names the address, `<name>,<address> <type> <key> isx:<name>`, for a client that ignores `HostKeyAlias` and dials `Hostname`; pinning an address takes it off any other instance's line, which keeps its name.
  Every key type sshd has is pinned, so no `HostKeyAlgorithms` restriction is needed.
  `test-ssh-host-keys.sh` in `isx-integration-tests-native` connects with herdr's options against a real Incus and sshd, by name and by address, after a key change and a start, and checks destroy removes the pins.
  Its key checks give the banner 60 s rather than herdr's 10: a branch's first connection reads `sshd-session` through a cold page cache, which a busy CI disk stretched past 10 s (#2119).
  The keys come from the guest on the readiness exec a start already makes, never from a build: a template rebuild does not change the keys of existing branches, and a key regenerated inside an instance is pinned again on its next start.
  The guest is not trusted with the host's files: `HostKeys.parse` takes only a checked type and a base64 blob that decodes to a key of that type, at most eight of them, and isx writes the host field itself.
  A pin that has gone stale shows ssh's warning to plain `ssh`, which still logs in, and is replaced on the next start.
  Until then that `ssh` also turns off port, agent and X11 forwarding, which `/dev/null` never did, so an IDE's forwards stop working.
  A sibling branch of the same template passes another's pin, since they share keys; the `ProxyCommand` still reaches the instance by name through Incus, which authenticates the channel.
  An earlier design kept a managed `known_hosts` and copied entries into `~/.ssh/known_hosts`, on the belief that Gateway honoured neither `Include` nor `UserKnownHostsFile`; a1086a1e removed it, and Gateway 2026.2 honours both.
- **Both keys injected**: the managed key (passphraseless) ensures tools always work, while the user's personal key is also injected so interactive SSH sessions can use their preferred key.
- **Atomic writes**: config updates use temp-file-then-rename with restrictive permissions to avoid partial writes, and a config that would not change is not rewritten.
  A rename does not stop two isx processes from each rewriting the managed config from the same old copy, so a Host block is added or removed under a `HostLock` (`.ssh-config.lock`), held from the read to the rename (#1632).
  Key generation runs under `.ssh-key.lock` in a temporary directory, removing one a killed run left.
  The private key is moved into place before the public one, so two isx processes never prompt `ssh-keygen` to overwrite and an unlocked `exists()` never sees half a pair.
- **Non-fatal**: SSH setup failures never block init or branching.
  `SshKeyManager` reports them through `Warnings`; the fallback is a manual `ssh agentuser@<ip>`.

## Remote IDE Access

The built-in `idea-backend` tool installs the JetBrains IntelliJ IDEA remote development backend and registers the container for JetBrains Gateway discovery.
It uses the `requires` field to automatically pull in the `sshd` tool, which configures an OpenSSH server with pubkey-only authentication.
SSH key injection is handled automatically by the SSH key management subsystem (see above), so Gateway connections work without any manual key setup.
This enables IDE-based development inside containers: Gateway connects over SSH and runs the IntelliJ backend process inside the container, with the full project available.

The Gateway action's URL names the instance (`host=${name}`), never its address.
Gateway matches that host against the `Host` lines of `~/.ssh/config`, which name instances, so it takes `User`, `IdentityFile` and the `ProxyCommand` from the instance's block.
A host that names no block, such as the instance's IP typed into Gateway's connection dialog, gets none of them: Gateway dials it directly, which on macOS times out inside the appliance VM (#1600).

Its `index-mcp` parameter (default `false`) installs the third-party IDE Index MCP Server plugin and registers it in Claude Code at user scope as `intellij-index` (`http://127.0.0.1:29170/index-mcp/streamable-http`).
It is opt-in because it is a third-party download every build would otherwise depend on: the Marketplace's build-matched URL it first used began answering 404, which failed every `idea-backend` build.
The plugin comes from the author's GitHub release, pinned to the sha256 GitHub publishes for that asset; the Marketplace publishes no checksum, and its copy is re-signed, so it differs.
The plugin is unpacked into the IDE's data directory itself, which is its `idea.plugins.path` on Linux (#3578).
`mcp-plugin.xml` pins `serverPort` to the port the registration names, so the two agree by construction rather than through the plugin's per-IDE default.
The registration is a build step, not start-time reconciliation like `McpClientRegistration`: `claude mcp add` needs Claude Code already installed (a parent template or earlier in the tool list), and the step fails the build rather than skip it, since `run_as_user` output is discarded on success and a skip would go unseen.
`ClaudeSetup` lays its own keys of `~/.claude.json` over the file a parent left rather than rewriting it, so a child template that reconfigures `claude` (a different `model`, say) keeps the registration (#1638).
`IdeaBackendIndexMcpTest` runs the substituted step against stub commands, for both values of the parameter.

## GUI and Audio Passthrough

Enables GUI applications and audio inside containers.
A branch gets it with `--gui`, or by default when its template sets `gui: true` (or its source has it) and it is a container branched from a Wayland session; `--no-gui` opts out.
`isx mcp`'s branches never get it.
- GPU device passed through for hardware-accelerated rendering
- The host's Wayland socket and, where present, its PipeWire and PulseAudio sockets are each bind-mounted on their own under `/mnt/host-xdg`, at the path they hold in the host's `XDG_RUNTIME_DIR`
- The whole `XDG_RUNTIME_DIR` is not mounted: it also holds the host user's session D-Bus, podman, ssh-agent and keyring sockets, which the guest, sharing that user's uid, would otherwise reach
- A GUI instance made by an isx before #1521 keeps its whole-directory `xdg-runtime` mount on every start, so its guest still reaches those sockets.
  An affected instance lists an `xdg-runtime` device in `incus config device list <name>`.
  A start does not rewrite it (#1523: a release note, not a start-time repair).
  A branch of it, GUI or not, drops the device (`GUI_DEVICES`), so the remedy is to branch it again and destroy the old instance
- Environment variables set on the instance and written to `/etc/profile.d/wayland.sh` (`WAYLAND_DISPLAY`, `XDG_RUNTIME_DIR`, toolkit backends, and `PIPEWIRE_REMOTE` / `PULSE_SERVER` for each audio socket mounted, since clients look for theirs in the guest's own `XDG_RUNTIME_DIR`)

## Metadata Tracking

Containers tagged via Incus `user.*` config keys:

```
user.incus-spawn.type=base
user.incus-spawn.profile=tpl-java
user.incus-spawn.parent=tpl-dev
user.incus-spawn.created=2026-04-07
user.incus-spawn.build-version=0.1.11        # isx version that built the template
user.incus-spawn.build-sha=c434ef9           # git commit SHA of isx at build time
user.incus-spawn.definition-sha=a1b2c3d4     # fingerprint of image def + tool defs
user.incus-spawn.ca-fingerprint=AB:CD:EF:... # CA certificate fingerprint
user.incus-spawn.build-source={...}          # (JSON, full image + tool defs: shows a template whose definition is not loaded, never rebuilds it)
user.incus-spawn.network-mode=PROXY_ONLY     # (proxy-only branches only)
user.incus-spawn.proxy-gateway=10.166.11.1   # (proxy-only branches only)
user.incus-spawn.airgap-masked=eth0,ib0      # (airgapped branches only, the devices airgap masked; "," for none)
user.incus-spawn.static-ip=10.166.11.2       # (branches only, assigned at creation)
user.incus-spawn.host-resources=[...]        # (JSON, when host-resources declared)
```

**Metadata outside the fingerprint**: `default-action` does not change the image, so it is left out of `definition-sha` and editing it does not make a template outdated.
Its stamp (`user.incus-spawn.default-action`, which `ActionResolver` falls back to when a layer of the YAML chain is gone and no layer on disk sets one) was then only ever written by a rebuild, and diverged silently from the YAML (#284).
So every `isx build` that returns, successfully or with a failed template build, ends with `syncDefaultActions()`: one `GET /1.0/instances?recursion=1` covers every existing template, and a stamp is written only where it differs from the definition chain.
Because the value is inherited, the guard covers the whole chain, not just the template's own definition: the chain must reach a root in the loaded definitions (with a parent's YAML gone the inherited value is unknown, and the stamp is exactly the fallback for that case), the template's own `definition-sha` must be current, and its `build-source` must record every ancestor with the content and project root it has now.
So an outdated template, or a child built before its parent added a tool, keeps the stamp matching what it has installed until it is rebuilt.
Ancestors are compared by their own definitions, not their tools' YAML: a child built before a parent's tool gained an action can take a `default-action` naming that action, the same ref the YAML-first path already resolves for it.
A project-local definition, parent overrides included, never reaches a template built from elsewhere (see design/host-resources.md "Project-local templates are confined to their project").
A template whose YAML is gone has only its build-source snapshot, which is shown and branched but never rebuilt, so the stamp sync does not use it either: it can be older than the template it describes.
Hooking each skip branch instead (a parent `buildChain` leaves alone, the untouched templates of `--out-of-sync`) was tried first: it missed `--missing`, the type-change path and templates outside the chain built, and cost a round trip per template.
Folding `default-action` into the fingerprint was rejected: a whole rebuild to change one metadata key.
A layer's `default-action: -` (#2058) is none, nearer than any parent's: the walk stops there, and the build and the sync unset the stamp, so the layer-gone fallback also opens a shell.
It is a `-` rather than a blank value, since a blank value is a mistake the loader warns about rather than a choice.

**Staleness detection**: The TUI uses `build-version`, `definition-sha` and `created` to display staleness indicators next to template names, and `isx templates --format=plain|json` reports the same three as fields.
Both come from `TemplateStaleness.assess` (`cli/.../command/`), which is also what `isx build --out-of-sync` rebuilds on.
It reads the same one instance listing (`InstanceListing.builtTemplates`), so judging staleness costs one request whatever the number of templates (#1142).
A defined template not in the listing is rebuilt.
A listing Incus cannot give is thrown, never read as "nothing is built".
The parents of a named build are checked by `BuildCommand.isImageOutdated` with the same rules, one instance read each.
There, a parent that is not built is not rebuilt, but Incus failing to answer is thrown, never read as current.
Every caller fingerprints a definition's tools with `TemplateStaleness.toolFingerprints`, the build's stamp included.
A tool whose feature is off is left out, since it is not installed.
A tool in a `requires` cycle is resolved from itself, so fingerprinting one template's tools or all of them gives it the same value.
Any one of the three makes a template out of sync (`Staleness.outOfSync()`), which is also the TUI's count for "Rebuild out of sync templates".
`↑` counts since #1130: a child copied from its parent's previous build does not have what the parent has now, and before, nothing short of rebuilding the parent again repaired it.
It applies only to a template copied from its parent, which is one of the same machine type as Incus reports it (`TemplateStaleness.Built.machineType`, so a `--type` override counts).
A VM over a container parent (`tpl-isx-vm` over `tpl-isx`) is built from the definitions alone (`buildChain` skips its parent for the same reason), so its parent's builds are nothing to it.
A change to the parent's definition already reaches it through the descendant cascade.
Counting it would rebuild the VM, for minutes, after every rebuild of its parent.
It stays its own mark so the detail view can say why.
Only `build` acts on it; branch, start and the proxy do not:
- `!` — template was built with a different isx version than the running CLI
- `△` — the image definition or its tool definitions have changed since the last build (fingerprint mismatch)
- `↑` — a parent template was rebuilt more recently than this template

**Build source storage**: `build-source` stores the full image definition hierarchy and tool definitions as JSON.
This lets a template built from a definition that is no longer in scope (e.g. a project-local definition from a different working directory) still be shown and branched, but never rebuilt (design/templates.md "A template with no definition here is never rebuilt").

## Lifecycle locking

Multiple `isx` processes can modify VM or proxy state concurrently (e.g. `isx vm restart` in one terminal while `ensureRunning()` auto-starts in another).
`VmManager`, `ProxyService` and static IP allocation all guard their critical sections with one `HostLock`: an `fcntl` advisory file lock (`FileChannel.tryLock()`), auto-released on process death, behind a per-path in-process lock.
The in-process half is what makes it safe for a multi-threaded TUI: a second `tryLock` from the same JVM throws instead of waiting, and closing any channel on the file drops every lock the process holds on it.
Each lock used to be open-coded, and only the newest had that half.
`HostLock` is `AutoCloseable` and not reentrant, so public methods (`start`, `stop`, `restart`, `ensureRunning`, `install`, etc.) acquire it then delegate to private `*Locked()` variants.
A method that calls another mutating method (e.g. `restart` → `stopLocked` + `startLocked`) uses the locked variant.
Lock files live at `~/.local/state/incus-spawn/vm.lock` (VM), `~/.config/incus-spawn/proxy.lock` (proxy), `~/.cache/incus-spawn/locks/.static-ip.lock` and `~/.cache/incus-spawn/locks/btrfs-pool/<pool>.lock` (a btrfs pool's delete accounting, `PoolQgroupLock`, whose waiters give up after five minutes rather than 30 seconds).
The TUI's lock of an instance is `<instance>.lock` in that same `locks` directory, and its file is deleted when it is released.
So isx's own locks there are in a subdirectory or start with a dot, which no instance name can, or an instance named `ca` would share the CA's lock (#3775).
`HostLock` refuses any other name there (design/derived-names.md "Names isx fixes and names a person gives").
What the dot gave up: an isx from before it and one from after it, running side by side, do not hold each other off for the CA, the SSH key pair or the SSH config.
A waiter prints one wait message and blocks in the kernel (`fcntl(F_SETLKW)`) until the lock is free, and times out after 30 seconds.
So a waiting process takes the lock within a fraction of a millisecond of its release, where the poll it replaced took up to 50 ms (#3271, docs/dev/PERFORMANCE-NOTES.md "Waiting for a host lock another process holds").
In a fan-out of eight branches that poll stretched the static IP claims from 96 ms of holding to 334 ms.
The wait blocks on a platform thread of its own, and the caller ends it at the deadline or on an interrupt by closing the channel.
A virtual thread cannot block there itself, since the close would then wait forever for a call its signal never reached.
Where the kernel refuses to block, the waiter tries once after a pause, from 10 ms up to 50 ms, and then blocks again (`FileLocks`).
It does not poll on, since the kernel wakes the blocked waiters at a release and a waiter that only polled would lose every release to them.
That is `EDEADLK`, which the kernel returns when it sees a cycle between processes, though another thread of one of them may be about to let go.
Locks are kept per process, so a process with one thread blocked counts as waiting as a whole.
The other blocking waits, the TUI's global lock, `InstanceStart`'s per-instance wait (`FlockInstanceLockManager.acquire`) and a sign-in session's, pause and block again on `EDEADLK` the same way, since a `HostLock` waiter can now close such a cycle where a poll never did.
That per-instance lock's file is deleted at a release, so a waiter granted the lock keeps it only when the path still names the file it waited on, as after a holder that was killed, and tries again otherwise.
Letting go of a good one to try again would show the instance as in use to a process that tries once, for a holder that is only a waiter.
Every wait ends with a try, the one the deadline ended included, so a waiter suspended past its deadline still takes a free instance.
The pause's cap is low for fairness, not only speed.
`fcntl` keeps no queue, so whoever asks first after a release wins, and a waiter backed off to half a second kept losing to newcomers polling every 10 ms until it timed out.
The in-process lock is keyed by the lock file's real path, since `fcntl` locks a file rather than a path spelling.
It is counted by its holders and waiters and dropped with the last of them, so a long-lived process (the proxy, the TUI, `isx mcp`) keeps no entry for an instance that is gone.
Dropping it any earlier would give the next thread a lock of its own for a file this process still holds.
A holder can pass the lock to work on another thread without letting go of it (`HostLock.handOver`), as a branch does for the record of its boot (#3750), so the in-process lock is one no thread owns (`StampedLock`).
Releasing it for the other thread to take again would let in whoever already waits, here a second `isx shell`, before that work is done.
What this gives up: nested taking by the thread it was handed to is not refused at once, but times out.

**Emptying the cache while isx works in it (#3616).**
The locks above are in the cache directory, which `isx clean cache`, `isx clean all` and `isx reset` delete.
Deleting a lock file does not release its lock: the holder keeps a lock on a file nobody can find any more, and the next process locks a new file of the same name.
A second build of a template then took the first one's `-rebuilding` instance for a leftover and deleted it.
So these commands always leave the lock files and the directories they go in, and count a cache holding only them as clean (`LockFiles`).
That holds for a lock directory that is not there yet too, since a build that starts during the delete makes it.
They also refuse while a template's build lock, a Git preparation lease or a download's lock is held, since that work reads the files they delete.
Skipping only the files in use was the alternative, but a build does not record which cached files it will still read.
They ask before the question, so nobody answers in vain, and again after it, since it can stand for minutes.
A build that starts during the delete itself is not held off, and may fail for a cached file that is gone; its locks still work, so it is run again.
Holding it off would take a lock on the cache that every build, download and Git preparation shares, for a window of seconds.

**Lock files outside the cache (#3702).**
The state and config directories hold locks too: the proxy's, the VM's, a workshop session's, a sign-in session's, a rolling log's and the records of Rex, herdr and hc.
`isx clean state`, `isx clean config`, `isx clean all` and `isx reset` leave those as well.
#3616 had listed the cache's lock files, and a list is only as complete as the last person to add a lock made it.
So there a lock file is known by what it is: an empty file named `lock` or ending in `.lock` (`HostLock.isLockFile`).
`HostLock` refuses to lock a file of any other name, so a new lock is kept with nothing to remember.
The delete checks each file when it reaches it, so a lock file made after the question stays too.
The instances' zmx directories are left out: an instance writes in its own, and isx keeps no lock there.
The cache keeps its list, since unpacked archives and Git repositories there hold empty `.lock` files of their own, and one left in a deleted Git snapshot would make it look like a snapshot still.
Moving every lock under `Environment.lockDir()` was the alternative.
It would leave one path to spare, but an isx from before the move and one from after it would not hold each other off, and a workshop session holds its lock for as long as its terminal is open.
What this gives up: a person's own empty `.lock` file in those directories stays behind, and a clean or a reset leaves directories that hold nothing but lock files.
When `~/.config/incus-spawn` is itself a symlink, a clean still removes the link, and with it the path to a `proxy.lock` that may be held.

**Replacing a template that others copy from (#1212).**
A rebuild (`isx build`, `isx project create`) builds under `<name>-rebuilding` and swaps it in only on success, so a failed rebuild keeps the previous template.
Incus cannot rename onto an existing name, and has no atomic swap: the swap is a delete and a rename, and between the two the template does not exist.
Reordering the requests doesn't close that gap.
Renaming the old template aside first still leaves a moment with nothing under the name.
A lock that only the swap took would not help either, because readers don't ask for the template once.
`isx branch` checks that it exists, `BranchFlow.preflight` reads it, and the copy request names it, and a gap that falls anywhere among them fails the branch ("does not exist", or a copy whose source vanished mid-request).
So the lock is a read-write one.
`TemplateLock.replace` holds the template's `HostLock` exclusively for the delete and the rename.
Every path that copies from a template holds it shared, from the lookup until the copy is made: `isx branch`, the TUI's branch, `isx mcp`'s `create_instance(template)` and `delegate(template)`, and a build or project create copying its parent.
`isx build`'s check of whether a parent is missing or outdated (`parentNeedsBuild`) holds it and its own parent too, or a parent caught mid-swap would read as missing and be rebuilt a second time, racing the first (and a grandparent caught mid-swap would make the parent look current); so does the chain's lookup before the rebuild confirmation, or a template in the gap would be replaced without asking.
A reader that arrives during the gap waits the two requests out and then finds the new template.
Readers never hold each other off, so concurrent branches of one template, such as a coordinator's fan-out, cost each other nothing; the lock adds a few file syscalls and no Incus request to the branch path.
The lock file is `~/.cache/incus-spawn/locks/templates/<name>.lock`, one per name and never deleted, since deleting it would let two processes lock different files.
Before it releases the lock, a swap sets the lock file's modification time (`TemplateLock.swapMark`).
The TUI's branch dialog reads the template when it opens, and the branch takes that read only while the mark has not moved (#3378).
Incus's event for the swap could still be in transit when the person presses Enter, so the event feed alone does not prove the read current.
A lock file that cannot be touched leaves the mark in place, and the branch then relies on that event.
A profile's update, rename or delete also makes the branch read the source again, since the read holds the devices and config its profiles give and no instance event says they changed.
So does any instance's rename, since its event names only the new name.
Names come from untrusted places (a project-local `name:`, an agent's `template` argument), so only a name Incus would accept for an instance gets a file (any other cannot be a template, and is held by nothing), and `isx mcp` holds only templates the user listed under `templates` in `mcp.yaml`.
`isx branch` cannot do the same.
Whether its `--from` names a template is only known from a lookup, which has to be made under the hold, so a mistyped `--from`, or a branch of a plain instance, leaves a lock file behind.
That is an empty file per name the user typed, against a branch that never has to wait out a swap.
A template's name leaves room for `<name>-rebuilding` within Incus's limit (`BuildCommand.MAX_TEMPLATE_NAME_LENGTH`), since `isx build` and `isx project create` both build it under that name first.
It may not end in `-rebuilding` or `-failed-build`, since listings, `isx update-all` and `isx doctor` take such a template for a build's own instance.
Both commands refuse such a name before doing anything (`BuildCommand.templateNameProblem`).

**A build deletes only the instances it made (#3224).**
A build, an update and a project create work under `<name>-rebuilding`, and a failed build is kept as `<name>-failed-build`.
Each deleted whatever held those names, so a person's branch named `web-failed-build` was lost to a failed `isx build web`.
Now the instance each makes carries the name it was made under (`Metadata.BUILD_NAME`), from the request that makes it, and no copy inherits it.
Only an instance under its own stamped name is deleted as theirs (`Metadata.madeByBuild`).
What an older isx left counts by the marks it has: a failed build by its type and parent, or untyped by its `building` lineage, a temporary copy by its untrusted lineage, and neither when typed a clone.
An untyped one is replaced by the next failed build but not listed by `isx clean`, so docs/dev/MIGRATIONS.md has how to find and destroy it.
A build, update or create that finds another instance under its temporary name refuses, naming it.
A failed build that finds `<name>-failed-build` taken, or unreadable, stays under `<name>-rebuilding`, typed as a failed build.
The next build, update or project create of the template deletes it, since each works under that name.
So does one whose `<name>-failed-build` would be longer than Incus allows: the limit leaves room for `-rebuilding` alone, so no template that built before is refused now.
A failed create or copy diagnoses, keeps or deletes only an instance it made, so one refused because another instance took the name meanwhile leaves that instance alone.
A promotion types the build a failed build before renaming it and stamps the new name after, so one stopped between still counts as its template's failed build.
`isx clean` deletes a failed build only while it still is one, holding the template's build lock for one under `-rebuilding`, since a build may otherwise take that name over meanwhile.
`isx clean` and `isx doctor` tell failed builds by that type, never by the name.
What it gives up: a person must rename or destroy their instance before the template's next build, rather than names being reserved for builds.
A template keeps its stamp after the swap, harmless since the swap renamed it away from the stamped name.
A process holds one shared `fcntl` lock for all its readers, released with the last of them (`HostLock.acquireShared`), because closing any channel on the file drops every lock the process holds on it.

What it costs.
A branch's readers hold the lock through the whole branch, start included (`BranchFlow.create`), so a swap waits for branches under way, a VM's start among them; its timeout is ten minutes rather than the usual thirty seconds, since timing out fails a build whose work is done.
`fcntl` has no queue, so a steady overlap of readers can delay a swap until they stop.
The lock covers only isx processes of this user on this host: a raw `incus copy`, `sudo isx`, or isx on another host against the same Incus can still meet the gap.
An unusable lock file (a home without working `fcntl` locks) degrades both sides to the in-process lock with one warning, as the static IP claim does, rather than failing builds or branches.

**Post-launch readiness.**
`startLocked()` only spawns the hypervisor process — it cannot detect an immediate crash or a guest that never reaches Incus.
Every code path that launches the VM verifies readiness within the lock scope: `start()`, `restart()`, `ensureRunningLocked()` and `resetDataDisk()` call `awaitReady()`, which polls `waitUntilReady()` and reports one `BuildOutput` step.
A VM that already ran and does not answer goes through `recoverReachability()` instead.
The pause between two checks (`READY_POLL_INTERVAL_MS`) is time a person can wait after the VM is ready, so it is short (#3747).
On a Mac, a start ended within 0.1 s of Incus answering with 100 ms, which made it 61 to 374 ms shorter than with 1 s; 50 ms made it no shorter still (docs/dev/PERFORMANCE-NOTES.md "The pause between two checks for a started VM, on a Mac").
What it gives up: a booting VM is asked more often, and each check it refuses opens connections through the launcher and can add a line to `client.log`.
A plain request that the launcher refused took about 0.5 ms on a Mac; isx's own check was not timed (same section).
The guest announcing its readiness to the launcher would remove the pause altogether, but it needs a change in the launcher and in the appliance, with a fallback for an older one of either, to save what is left of a short pause.
`startLocked()` returns a `StartResult` enum (`LAUNCHED`/`ALREADY_RUNNING`/`FAILED`) so callers can distinguish a fresh launch (needs readiness wait) from a no-op (VM was already up).

## Attaching a desktop: `isx vnc`

This experiment makes no change to the instance network or the host display.
The optional `vnc` tool lets a template pay the installation cost once, before a branch loses access to package mirrors.
It installs only packages, so a branch inherits neither a running service nor a desktop password.
The on-demand installer reads the same package list directly from the built-in tool.
A project can override a tool for its own build but cannot supply arguments to dnf in an unrelated instance.
A listener on guest loopback needs only `nc`, so attaching to an existing server never installs a second desktop.
Otherwise a bounded probe checks for TigerVNC and its keyboard tools before offering to install packages with the guest's own dnf.
Only a yes or `--install` authorizes that change, and neither permits it on an airgapped or proxy-only instance.
A second probe checks what the transaction actually provided.

Like `isx exec`, the command restores missing proofs for a managed instance that Incus restarted on its own.
A failure warns without blocking the desktop, and the proxy still refuses requests without proofs.
The probe checks listening X sockets rather than files a killed Xvnc may have left behind.
Xvnc itself arbitrates the display lock.
The system manager in the guest starts `isx-vnc.service` as user 1000.
The transient service survives closing the viewer or the host command without holding an Incus exec open past its four-hour limit.
It ends when the instance stops and never starts at boot.
The X server listens only on a local socket, and the VNC server disables clipboard exchange.

Openbox starts xterm after it is ready to manage the first window, or the service starts xterm directly if Openbox is absent.
On a branch with host display sharing, the xterm shell clears the Wayland overrides after its startup files run so applications stay on display `:98`.
Only the password writer needs a private file mask.
Only the readiness signal gets the notify socket, so applications cannot accidentally stop the service with their own notifications.

The unit owns a private runtime directory at `/run/isx-vnc`, so the last logout cannot remove the password as it could in `/dev/shm`.
Stopping the unit removes the directory, so a later server does not inherit it.
The service starts with a random password and the host replaces it before offering the connection.
TigerVNC rereads the file for each connection, so a new interactive bridge replaces it atomically without ending the desktop.
The bridge keeps the same password for viewer reconnects and generates a new one on the next invocation rather than storing it on the host.
Classic VNC uses only eight bytes, so `--set-password` asks for exactly eight ASCII letters or digits without echo and never takes a value on the command line.
Only the guest filter and, on `c`, the local clipboard command receive the password on stdin.
The keyboard keeps signal handling so Ctrl+C can restore the terminal even while the viewer holds the relay open.
The foreground command binds an ephemeral IPv4 loopback port and accepts one viewer at a time.
Each connection checks for a running isx instance again and runs a fixed relay as uid and gid 1000 through the Incus exec streams.
The destination is always the guest's own `127.0.0.1:5900`, never an address from either peer.
The relay runs `nc` directly, as the SSH proxy does when it connects to the running server.
On Fedora, Ncat closes its write side when the viewer disconnects, so TigerVNC ends the connection and the relay exits without a shell or interpreter.

Loopback excludes remote clients, not other local users.
The host checks the RFB version and password authentication on the connection it forwards, so a separate probe cannot approve a different server.
A viewer that accepts the server's 3.8 banner must choose VncAuth from a list containing only that type.
Screen Sharing can reply with 3.3 instead.
In that framing the server selects VncAuth with a single four byte integer in network order, and the viewer sends no selection byte.
A guest can still lie about authentication or send hostile viewer data.
The viewer and server handle the password exchange, and no bytes from the relay go to the terminal.
The host cannot rely on the server's clipboard settings: any program in the instance could replace the server.
After the VncAuth response and ClientInit, the relay reads whole viewer messages and discards both forms of ClientCutText.
The relay removes the extended mouse button encoding from negotiation because it cannot distinguish the longer pointer event from a new message.
Unknown framing closes the connection rather than risking a clipboard payload crossing the boundary.
The reverse direction carries encoded framebuffer updates, so filtering ServerCutText would require understanding each negotiated encoding.
The viewer must still refuse clipboard writes from the guest.

## Running one command: `isx exec`

`isx exec <instance> -- <command> [args...]` (`ExecCommand`) runs one command in a running instance and waits for it.
- One read checks that the instance exists and runs, and gives its workdir.
- A running box whose boot lacks its secret is given it (`InstanceLifecycle.giveSecretIfMissing`), as a plain `ssh` does, so its credential proofs work.
  As with `ssh`, only an instance isx made (a `parent` stamp) is given one, and a delivery that fails is warned and never refuses the command.
- The command runs through `ExecScript` (`common` `incus/`, shared with `isx mcp`'s `exec` and tasks), as `agentuser` in a login shell, in its own session.
- Its stdout and stderr are isx's own (`TerminalStreams`); isx's own messages go to stderr.

**It neither starts nor stops the instance.**
Those are `isx start`'s and `isx stop`'s, so `isx exec` never changes an instance's state, and a stopped or missing one exits 125.

**The command is an argv.**
Each word is shell-quoted (`Container.shellQuote`) before the guest's `bash -c`, so isx expands nothing.

**No terminal, and stdin only with `-i`.**
Opt-in stdin keeps a loop reading a file from having its input consumed by `isx exec`.

**The exit code is the command's; isx's own failures exit 125** (`ExecCommand.ISX_FAILED`), so they cannot pass for the command's exit 1.
An exec that fails under the command also exits 125: Incus refuses it, its sockets do not open, or the instance stops before it starts.
So does an exec whose exit code Incus lost or gave up on at `IncusApi`'s four-hour ceiling.
A command a signal ended exits 128 plus the signal's number, as a shell reports it, so an OOM kill is 137.
The session's inner shell waits for the command rather than exec'ing it, since a `setsid --wait` that forked would pass on the bare signal number, which looks like the command's own exit 9.

**Whenever isx stops waiting, it ends the command.**
`ExecScript.kill` in the guest ends the command's session, so nothing runs on with nobody waiting for it.
It signals every process `/proc` names in that session, not only the session's process group, since `timeout` moves itself and the command into a group of their own.
It walks `/proc` with bash builtins rather than `pkill -s`, because a template may remove procps-ng.
A shutdown hook, removed once the command returns, runs it when isx is interrupted.
isx runs it itself when the exec failed, when there is no exit code, and when what reads its stdout has gone.
That last case is `ExecCommand.ClosedOutputGuard`: a `PrintStream` keeps a failed write to itself and the JVM ignores SIGPIPE, so without it `isx exec box -- yes | head -1` would run until the ceiling.
After the first failed write the guard discards the output, so the exec's sockets keep draining while the kill runs, and isx exits 141, as a shell reports a command SIGPIPE ended.
A closed stderr is only discarded and ends nothing, since a shell's SIGPIPE ends only the process writing to the closed stream: `isx exec box -- make 2>&- > build.log` still builds.

**Every run has its own id, and its pid file goes when it ends.**
The run id is `cli-<pid>-<random>`, distinct from `isx mcp`'s `exec-<pid>-<n>`; a pid alone repeats, since the host reuses pids.
`ExecScript.build`'s shell removes `~/.isx-mcp/run/<id>.pid` on exit, for `isx mcp`'s runs too.
A stale one would name a session id the guest may since have given to another session, for a later kill to signal.
