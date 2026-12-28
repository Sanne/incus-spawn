# Host resources

How host files and directories reach an instance, and what a project-local template may reach.

## Host Resources

Template images can declare host files and directories to share with containers via the `host-resources` YAML key.
Three modes control how the resource is made available:

**Readonly** (default): a read-only Incus disk device bind mount.
The container can read the host file/directory but cannot modify it.
Simple and safe for config files like `~/.gitconfig`.

**Overlay**: the host directory is attached as a read-only lower layer, with an ephemeral writable upper layer inside the container, combined via Linux overlayfs.
The container sees a normal read-write directory, but writes go to the container-local upper layer — the host is fully protected.
This is the right mode for caches (Maven, OCI) where tools expect to write but you don't need writes to persist back to the host.

**Copy**: the file or directory is copied into the container at build time and becomes part of the template.
Supports local paths and URLs.
No runtime dependency on the host.

An entry takes `source`, `path` and `mode`; any other key is ignored with a warning when the template's file is loaded (#1543, as for any key isx does not read, #1546), and so is a `confined-to` the file sets, which isx sets itself (#765).
`isx templates edit` also reports them in its check of the edited file (`TemplateValidator`), so a file with one is never called valid.
The edit flow loads every definition again after the edit, so it leaves that load's warnings about the edited file to the report, and a key added in the edit is named once.
It is a warning and not a refusal, so a template that built before still builds.
It is a warning at all because an ignored key changes the build: a misnamed `path:` (`target:`, `dest:`) puts the resource at the source's path, and when `path` is unset the warning suggests it.

### Overlay internals

For a host-resource with `mode: overlay` targeting `/home/agentuser/.m2/repository`:

1. **Build time**: the host directory is attached as a read-only Incus disk device at `/var/lib/incus-spawn/overlays/home/agentuser/.m2/repository/lower`, before the build instance starts (see "Devices are attached before start" below).
   Once it is up, the container creates `upper` and `work` siblings, then runs `mount -t overlay` to present the merged view at the target path.
   A systemd service (`incus-spawn-overlays.service`) is installed and enabled to re-apply the overlay mount on boot.
   It never mounts onto a target that already holds a mount, so a second run does not stack a second overlay.
   It still mounts when the lower device is absent, over the empty lower directory, so the instance keeps its upper layer: what the build primed and what the instance wrote there.

2. **After build**: the overlay is unmounted and the disk device is removed from the stopped template.
   The upper and work directories remain as container-local files.
   The full host-resource configuration is stored as JSON in `user.incus-spawn.host-resources` metadata.

3. **At branch time**: `BranchCommand` reads the stored metadata and re-attaches the disk device to the stopped instance before starting it.
   On boot, the systemd service re-mounts the overlay.
   The upper layer — now containing build artifacts — was copied via CoW when the instance was branched, so each instance has its own independent writable layer.

4. **On reboot**: the systemd service fires on every boot and re-mounts overlays.
   This works even if the container is started directly via `incus start` rather than through `isx`.
   The unit is ordered `After=incus-agent.service`: in a VM the lower layers are virtiofs shares, which incus-agent mounts before it signals ready (`Type=notify`).
   Without that ordering the service could run first and overlay an empty lower directory, hiding the host content until the next reboot.
   Containers have no such unit, so the ordering is a no-op there.
   Templates built before this ordering existed pick it up on rebuild.

5. **Derived builds**: a template built from a parent with overlays boots with the parent's service, so the overlays are already mounted when `applyForBuild` gets to them.
   The build-time mount checks the target with `findmnt` and leaves an existing overlay in place.
   Stacking a second one would leave one behind when `removeBuildDevices` unmounts once.

The overlay directory structure mirrors the container path directly under `/var/lib/incus-spawn/overlays/`, so the layout is self-documenting:

```
/var/lib/incus-spawn/overlays/home/agentuser/.m2/repository/
  ├── lower/    ← read-only disk device mount (host directory)
  ├── upper/    ← container-local writable layer (follows CoW branching)
  └── work/     ← overlayfs internal bookkeeping
```

Incus disk device names are derived from the container path for readability (e.g. `hr-home-agentuser--m2-repository`).
That name turns every character but a letter or digit into `-`, so two paths that differ only in punctuation, such as `a.b` and `a-b`, would share one device and lose a mount (#3100).
Such resources each take the name shortened and ended with a hash of their container path (`HostResourceSetup.HostDeviceNames`).
An older instance holds one device under the shared name: a branch removes it, and a start removes it when its own source is gone.
Every other resource keeps its readable name, so existing templates and instances need no change, at the cost of a name that depends on the whole list.
They are removed from stopped templates to avoid host-path dependencies and re-attached at branch time.

### Devices are attached before start

Every disk device a build or branch attaches from the host is added while the instance is still **stopped**: the `readonly` mounts, the `overlay` lower layers and the DNF cache volume (`HostResourceSetup.attachBuildDevices` and `GuestProvisioning.attachDnfCache`, both in the create→start window of `buildFromScratch` and `buildFromParent`), and the host resources re-attached at branch time and the `--inbox` directory, both in the branch's one settings write before `prefetchAndStart` (`BranchDevices`).
Only the in-guest work waits for start: `copy` pushes, the `mount -t overlay` over the attached lower layer, and `installOverlayService`, all in `HostResourceSetup.applyForBuild` (#828).
The reasons:

- **VMs can hot-plug only 8 devices.**
  Incus's QEMU driver gives each device present at start its own PCIe root port, then allocates exactly 8 spare ports for hot-plugging.
  Measured on Incus 6.23: a VM created with 40 directory disks boots with all 40 mounted and all 8 hotplug slots still free.
  So a boot-time device costs nothing from that pool, while each hot-plug into a running VM takes a slot.
  Repo references (#826) are hot-plugged mid-build, because each one is detached as soon as its clone finishes.
  Each worker attaches its own just before its clone, under a slot budget (see design/git.md "Parallel cloning"), so more references than slots take turns rather than lose.
  Host resources and the DNF cache used to be hot-plugged too, which pushed a template with 8 repo references past the limit.
  Attached before start, they leave all 8 slots to repo references.
  The inbox moved for the same reason: it used to leave a running instance with 7.
- **Nothing has to wait for a VM mount.**
  A hot-plugged virtiofs share is mounted by incus-agent asynchronously, so the build used to poll `mountpoint -q` for up to 15 seconds per overlay and for the DNF cache, with a degraded fallback for each timeout.
  Boot-time shares are different: incus-agent mounts everything in its `agent-mounts.json` synchronously, *before* it starts the server every `exec` goes through (`cmd/incus-agent/main_agent.go`).
  Once a build can run anything in the guest, the mounts are there.
  Both waits, and their timeout branches, are gone.
  The agent still only *logs* a share it fails to mount, so the overlay mount checks `mountpoint -q` on its lower layer in the same exec, without waiting, and warns instead of silently overlaying an empty directory.
  The DNF cache needs no such check: `cleanCaches` already refuses to clean through a live mount, and an unmounted cache only makes the build slower.
- **A missing source is skipped, not attached.**
  Incus refuses to start an instance whose disk `source` is missing (`Missing source path`), so `attachBuildDevices` attaches only sources that exist.
  `applyForBuild` then warns about the rest once the instance is up.
  That is the same warn-and-skip as "Missing sources" below, and the reason `prepareForStart` exists for later starts.
  That pre-start repair reads the instance once and fixes every device isx added: host resources whose source is gone (`removeStaleDevices`), the zmx socket directory, and the `--inbox` device (`removeStaleInbox`, #854).
  The inbox has no entry in `user.incus-spawn.host-resources`, so it needs its own check.
  A deleted inbox directory is removed from the instance with a warning, since the user asked for that mount.
  Its source is kept in `user.incus-spawn.inbox-source`, written in the same update that removes the device, and the first start that finds the directory back mounts it again, says so, and clears the key (#1139).
  The warning used to name an `incus config device add`, which the macOS host has no CLI to run; now it says to recreate the directory, which the next start mounts.
  The check maps the device source back to a host path (`hostPathOfDeviceSource`, the inverse of the macOS `/host` translation), and skips a macOS source outside the shared home, which the host cannot check.
  The TUI starts an instance while it still owns the terminal, where a stderr warning would be drawn over and lost, so it passes `InstancePrep.repairBeforeUse` its warning log as the sink for the start and the static-IP repair alike.
  The log announces them on the status line when the shell returns to the TUI, and keeps them for the `w` dialog.
  A plain `incus start` still fails on such a device; isx cannot intercept it.
  The zmx device is the exception: it is added with `required=false`.
  It is added to containers only (`ZmxSocketForward.configureIfShared`), since its `shift=true` is a container-only feature in Incus and a host Unix socket cannot be shared over a VM's virtiofs mount.
  A start that bypasses isx (`incus start`, `boot.autostart`) skips a missing source, and the guest has no host-visible zmx sockets until isx itself starts the stopped instance and repairs the device first (#1044).
  An instance already running, such as one `boot.autostart` brought up after a reboot, is repaired at its first use through isx instead (#2915).
  Its boot carries no stamp of isx's (`user.incus-spawn.instance-secret-boot`), which `ensureReady`, `isx mcp` and `isx ssh-proxy` already read to give it a new secret, so finding it costs no request.
  The guest may hold the mount over a directory the host lost, which it sees as a directory with no links, and zmx then hangs every shell without a word.
  So that delivery also makes the directory again and takes the device off before it puts it back (`ZmxSocketForward.remountAfterForeignBoot`), since Incus leaves a device whose config did not change mounted as it was.
  The removal stamps `user.incus-spawn.zmx-withheld`, so a failed add is repaired by the next start through isx.
  Only a stamp naming another boot counts: an empty one, which a failed delivery or `isx account reset-proofs` leaves on the same boot, never takes the device off under sessions in use.
  This costs two writes once per boot isx did not make.
  The device's source is the instance's own directory, `~/.local/state/incus-spawn/zmx/<name>`, not the host zmx dir (#1821).
  zmx's own dir falls back to `/tmp/zmx-<uid>` without `ZMX_DIR` and `XDG_RUNTIME_DIR`, and another local user can make that first.
  So the guest's sockets and logs stay where only the user can reach them, and the source no longer follows the environment of whichever isx started the instance last.
  isx makes `zmx/` and each `<name>` mode `0700` and requires both to be the user's alone (`OwnDirectory`, shared with host-route secrets) when it adds the device and on every start, at a few stats and no request.
  A `zmx/` that grants group or others any access is set back to `0700` at the same points and on every shell: the guest owns `<name>` through the shifted mount and can open it to anyone, so `zmx/` is what keeps other users out of its sessions and logs.
  When they are not, the instance gets no device, says why, and is stamped `user.incus-spawn.zmx-withheld`; the first start that finds the directory right adds the device back and clears the stamp.
  The host zmx dir holds only the absolute `isx-<name>` links, so host `zmx list` and `zmx attach` need no configuration.
  isx itself only links sockets and never runs zmx on the host, but the user's host zmx speaks the guest daemon's protocol through those links.
  zmx 0.8.1 and 1.0.1 do not interoperate in either direction: `zmx list` shows the other's session as `status=unreachable`, and `attach`, `run` and `kill` wait without an error.
  zmx 1.0 froze its IPC protocol, so a host zmx of 1.0 or later reaches every instance built with 1.0 or later; one built with 0.8.1 is reached only by a host zmx of 0.8.
  Inside an instance the daemon and client are always the same binary: a template rebuild changes neither an instance branched before it nor that instance's running sessions.
  Every other session socket in the instance's directory is linked as `isx-<name>.<session>` (#2059), each time `isx shell` or the TUI opens a shell and again when it returns, so a session the guest named itself shows up too.
  An instance name has no dot, so `isx-<name>.` is that instance's alone, and destroy never removes another instance's links.
  The guest chooses these names, so only an entry that is itself a socket (`lstat`, never a link it made) with a name `ShellSession.NAME` accepts is linked, at most `MAX_SESSION_LINKS` (64) of them, the first by name, and a link whose socket is gone is dropped.
  No host link resolves through the guest's tree, which the guest can change at any time (#1832).
  Each one points into `zmx/.links/<name>/`, where isx keeps a hard link to each session socket it checked, inside the private `zmx/` and outside every guest's mount.
  isx makes that hard link under a temporary name, checks that its own new entry is a socket the user owns, and renames it into place (`ZmxSocketForward.syncSession`).
  A check of the guest's own entry would be check-then-use: the guest can swap it for a link to any host socket after the check, and host zmx connects whenever the user runs it.
  `link()` does not follow a final symlink and an inode's type never changes, so the new entry is either a socket the guest bound in its own tree or something isx removes.
  `fs.protected_hardlinks` refuses a guest socket of another uid, which the user could not connect to anyway.
  An entry whose inode isx already holds writes nothing, so a re-attach costs two `lstat`s and a connect.
  A link is kept only while something listens on it, which every pass but the watch's asks with a non-blocking connect to isx's own entry and no write.
  A path too long for a socket address, as a long instance name and session name together make, is asked through a short link in a private directory of the probe's own, since `connect()` follows a link with no such limit.
  The watch's passes ask only of a new entry: zmx 1.0.1 logs each connection as a client connecting and leaving, in the session's own log, and the watch would add one each pass.
  A daemon killed with a boot leaves its socket in the guest's directory, at the inode isx already holds when nobody saw it die (a host reboot, a plain `incus stop`), and a dead socket refuses the connect at once.
  A directory whose `isx` entry the guest cannot replace cannot be built: zmx unlinks and binds `isx` again for every new session, so the guest needs write access to the directory holding it.
  A hard link pins one socket, and the guest's zmx makes a new one for each session.
  So isx removes its hard link once the guest's session is gone, and at every stop and restart it makes, and leaves `isx-<name>` dangling.
  A stop or restart that fails may leave the instance running, so its links are made again then (`ZmxSocketForward.aroundStop`).
  Passes over one instance can overlap, as two shells' watches do, so a pass removes a link only when the guest's socket is gone or is another inode than isx holds, and one whose listing missed a session never undoes another's link.
  With zmx 1.0.1, host `zmx run` on a dangling link fails, while on a link to a dead socket it makes a host session under the instance's name.
  isx looks before each shell and after it, and while a shell runs it watches the instance's directory, at most one pass each `WATCH_PAUSE`, or a pass each `POLL_PAUSE` where no watch registers.
  Every shell isx opens goes through `ZmxSocketForward.interactiveShell` for this (`ZmxShellGateTest`), since the shell makes or replaces its own zmx session, and a shell past it would leave host zmx without a link to that session.
  This gives up the sessions that change while no isx looks: one that ends leaves a dead hard link until isx next touches the instance, and one made then shows up only at that point.
  A live endpoint would close that gap, at the cost of a relay per instance, and #3278 weighs it.
  The first isx that makes `.links` replaces the links an older isx made into the guest's tree, for every instance whose directory remains, and removes the rest.
  isx makes that dir `0700` when it is missing, and links only from one that is the user's alone; otherwise the shell warns and the device stays, since its directory is private.
  Destroy and rename remove the instance's directory with everything zmx wrote in it, its `logs/` included, and follow no symlink (#1772).
  They walk it only through a `zmx/` that is the user's alone; otherwise the directory stays and they warn.
  `isx clean state`, `isx clean all` and `isx reset` keep the directory of every instance not stopped that has the device mounted, and its `.links/<name>`, from one listing of instances, asked only when `zmx/` exists (`CleanCommand.zmxInUse`, #2926).
  Deleted, it leaves the guest's `~/.zmx` on a deleted directory, and every shell into it hangs until it restarts, since its boot stamp still matches and the repair above does not run.
  A stopped instance's directory goes, as its next start through isx makes it again.
  When Incus cannot say which instances run, the clean keeps all of `zmx/` and warns.
  The other choices were to warn that those shells hang, or to remount each instance after the clean.
  Keeping gives up little: the directory holds only the sessions' sockets and zmx's logs.
  The pre-start repair also re-adds a device from before that change, which costs no request when the device is already optional.
- **The attach is quiet.**
  It runs inside the "Launching…"/"Deriving…" progress line, so the per-resource "Mounted …" notes and warnings come from `applyForBuild` after start, and a DNF cache failure is returned by `attachDnfCache` and printed once the step is done.
  A start that Incus fails on the DNF cache is warned about by the start itself, inside the step, as the IP-filtering fallback is (design/templates.md "DNF cache sharing").
- **The agent's home may already exist.**
  A mount under `/home/agentuser` makes Incus (or incus-agent) create the directory, as root, before a from-scratch build on an image without `agentuser` gets to `useradd -m`.
  `useradd` then succeeds but silently skips `/etc/skel`, and a `chown -R` of the home fails on the read-only mount.
  So user creation runs `BuildCommand.AGENT_HOME_OWNERSHIP`.
  It copies skel with `cp -an` (no clobbering) and ignores the copy's exit status, because GNU coreutils 9.2 to 9.4 exit 1 whenever `-n` leaves a file alone, which after a normal `useradd -m` is every file (#981).
  Only the copy is best-effort: the ownership and mode steps after it still fail the build.
  It then chowns everything except mount points (which belong to the host), and sets the home to the `0700` that `useradd -m` would have given it (a directory created by a mount is `0755`).
  The chown is `Container.chownOutsideMounts`, which skips a mount point by asking `mountpoint -q`, so a bind mount from the same filesystem is skipped too, where `find -xdev` would visit it.
  A tool's `Container.chown` of its config directory, or `Container.chownScript` in a script that does several steps in one exec, falls back to it when `chown -R` fails, since a read-only host resource can sit under `~/.claude` or another agent's directory; a failure outside the mounts still fails the build.
  A YAML tool's steps are plain shell and do not reach that fallback, so `ToolDefValidator.ownsHomeRecursively` warns on a `chown -R` of the home or a hidden directory in it, where a template mounts configuration (#3705).
  It holds the built-in YAML tools through `ToolDefValidationTest`, and a user's through `isx tools validate`.
  The loader does not repeat it, unlike the `loginctl` one (design/templates.md "logind is opt-in per tool"): that step fails every build, this one only a build with such a mount.
  This gives up what a pattern cannot see, such as a path in a variable, and a tool's own visible directory (`~/actions-runner`), where a mount is unlikely and a recursive chown of an unpacked download is right.
  **Alternatives:** a helper command that steps call (something to install in every build and to keep working for users' tools, when creating the files in `run_as_user` needs no chown at all); no check (the kind was fixed three times, #2781, #3119 and #3697).
  The `claude` tool's link of `~/.claude/skills` to `~/.agents/skills` tries the same first, and only when that fails on a `~/.agents` that is itself a mount point does it leave that mount alone.
  It does not create anything in it or change its owner, so a read-only one does not fail the build.
  On a fresh home this does exactly what `useradd -m` plus `chown -R` did.
- **Host resources are not best-effort; repo references are.**
  A repo reference has a correct fallback, a network clone that is slower but gives the same result, so #826 degrades to it when slots run out, saying so on the repo's progress line.
  A host-resource mount *is* what the template declared.
  Skipping one would hand the user an instance missing a directory, and they would find out later in confusing ways.
  So a failed host-resource attach fails loudly (`deviceAdd` throws).
  The design keeps it off the hotplug pool so that this does not happen.
  Any future attach against a *running* instance must keep failing loudly on slot exhaustion rather than warn and skip.

### Sharing a directory with a running build is one operation

A VM's incus-agent mounts a hot-plugged share some time after Incus has answered the request to add it, and unmounts it some time after the request to remove it.
Two bugs came from a build step that did not allow for that: a clone read an empty directory (#1233), and a tool download took the previous download's directory for its own (#3682).
So a build attaches such a directory with `Container.shareHostDirectory`, which returns once the share is mounted and, when closed, unmounts it in the guest before it removes the device (#3706).
`Container` offers no separate way to attach, wait or detach.
A share whose mount point cannot be cleared first is refused, and the build fails: what is in the way is an earlier share, whose files would be copied in place of the new ones.
What it gives up: a share takes a few guest commands of its own around the one that uses it.

Two kinds of disk stay outside it:

- **Repo references.**
  Their wait runs in the clone's own guest command, which saves a request per repo, and their detach shares a lock and a slot budget with other clones (design/git.md "Parallel cloning").
  They use the same wait, `Container.waitUntil`.
- **Disks attached before start.**
  They are mounted before the first guest command, as above, so nothing waits for them.
  The DNF cache is still detached from a running build, and is unmounted first with the same script, `Container.unmountIfMounted`.

### Mounts may not target system directories

Attaching before start means a from-scratch build has its host resources mounted from first boot, before `dnf upgrade`, user creation and every boot-time service.
A read-only mount over a path the system writes to would break those steps, where it used to be added only after them.
So `HostResourceSetup.requireAllowedMountTarget` rejects a `readonly` or `overlay` target of `/` or anything under `/etc`, `/usr`, `/bin`, `/sbin`, `/lib`, `/lib64`, `/boot`, `/var`, `/run`, `/tmp`, `/proc`, `/sys` or `/dev` (`FORBIDDEN_MOUNT_ROOTS`).
The package-managed trees are there because dnf writes them.
`/var`, `/run` and `/tmp` are there because services write them at boot, and the virtual filesystems because a mount there never makes sense.
The target is checked after normalizing, so `/opt/../etc` does not slip through.
The rules:

- **`copy` is not limited.**
  It writes files rather than mounting, so a template may still place `/etc/containers/storage.conf` that way.
- **Checked on the effective list.**
  `collectEffective` enforces it after merging the chain, so a child that overrides a parent's `/etc` mount with `copy` builds fine.
  The build preflight reports it before anything is created, and `TemplateValidator` shows the same error while the file is being edited.
- **Branching from an older template fails.**
  A template built before the rule can still carry such a mount in `user.incus-spawn.host-resources`.
  `requireBranchableTemplate` refuses to branch from it before `incus copy`, so no half-made branch is left behind, and the error says to fix and rebuild the template.
  `planForInstance` checks again before planning any device, as a backstop.
- **A target may not hold what separates overlay settings.**
  A root boot service in the instance reads each overlay from a line of `/etc/incus-spawn/overlay-mounts.conf`, its fields separated by `|`.
  A line break in a target would add a line of the template's choosing, which that service would mount, and `,` or `:` would change the mount options.
  So a line break or a NUL is refused in every mode, and `|`, `,`, `:` and `\` in an `overlay` target.
  The backslash is refused because overlayfs drops it from a layer's path, so it would read `/\.\./x` as `/../x`, past the check on `..` below.
  Whitespace at the end of an `overlay` target is refused because writing the file strips it, so `"/etc "` would pass the system directory check and be mounted at `/etc` at the next boot.
  The directory of an overlay's layers is refused the same way where it is computed (`overlayDir`), as a backstop.
  This gives up overlay targets with those characters, which `readonly` and `copy` still take.
- **An overlay target's `..` may not climb above `/`.**
  The kernel stops at `/`, so `/../../dpkg` mounts at `/dpkg`, but the overlay's layers are kept at the path as written, which here would be `/var/lib/dpkg`.
  Normalizing the path instead would attach a new branch's host files at another directory than the one its template's boot service reads.
- **Existing instances still start.**
  The start path (`prepareForStart`) does not check: such an instance has been working with that mount, and failing its start would be a surprise with no rebuild on that path.
- **An absolute source without `path:` is also its target.**
  A resource that relies on that default and lives under one of these roots (a project checked out under `/tmp`, say) needs an explicit `path:`.

### VM behavior

File-level host resources (individual files rather than directories) automatically fall back to `copy` mode on VMs, since Incus disk devices only support directory mounts for virtual machines.
The fallback is logged: "VM: falling back to copy mode for file ...".

### A source on overlayfs is mounted unshifted

A container's `readonly` and `overlay` devices are added with `shift=true`, so the source's files keep their owners inside.
A kernel that cannot make an idmapped mount of overlayfs makes Incus refuse such a device with "Required idmapping abilities not available" (#595).
That is what happened when a template with an overlay `~/.m2/repository` was built inside an isx instance (`tpl-incus-spawn`): there the source is the outer instance's overlay mount.
So `HostResourceSetup.addShiftIfSupported` leaves `shift=true` off for a source on `overlay` that `agentuser`'s uid owns (`HostResourceSetup.IDMAPPED_UID`).
Unshifted, the `raw.idmap` a container build sets (`HostResourceSetup.RAW_IDMAP`, mapping that uid to itself) shows its files as `agentuser`'s, as the shift would.
What this gives up: a file inside owned by another uid shows as `nobody`, and in `overlay` mode it cannot be copied up, so writing it fails.
It gives that up on every kernel, since isx cannot ask the kernel without making the mount.
Kernel 7.3.5 with Incus 6.23 shifts an overlay source, over an ext4 or a virtiofs lower layer, so the refusal belongs to the kernel of the report and others like it.
A source owned by another uid keeps its shift: on a kernel that shifts it, the shift is what makes it readable, and on one that refuses it nothing worked before either.
The type and owner are a mount-table read and a `stat` on the host, once per device on build and branch, and none for a VM or on macOS, which never shift (docs/dev/PERFORMANCE-NOTES.md "A host resource's filesystem type and owner, on Linux").

### Missing sources

If a host path doesn't exist at build or branch time, the entry is skipped with a warning.
The build/branch proceeds without it.

### Inheritance

Host resources compose additively across the parent chain, with override-by-container-path.
If a parent declares `~/.gitconfig` as `readonly` and a child declares `~/.gitconfig` as `copy`, the child's mode wins.
This follows the same last-write-wins pattern as package deduplication.

### Project-local templates are confined to their project

A project-local template (`.incus-spawn/images/`) is whatever the cloned repository shipped, and the same repository controls the template's `prime` commands and tools, which have network access.
If it could name any host path, running `isx build` in a cloned directory would be enough to copy `~/.ssh` into a template that every branch inherits, bypassing the credential isolation isx exists for (#765).
So `ImageDef.loadFromDirectory` stamps project-local definitions with their `projectRoot` (never read from YAML), and `HostResourceSetup.collectEffective()` confines each of their non-URL sources to that directory.
Trusted layers (user, search paths, built-in) are unaffected, and so are a project-local template's trusted ancestors.

- **Checked on real paths.**
  The source is resolved against the project root, then through its symlinks.
  For a path that does not exist yet, that means its longest existing prefix, and dangling links are followed to their targets.
  So `~`, absolute paths, `..`, and symlinks all get the same treatment.
  For `copy` of a directory the tree is walked too, because the host-side push follows file symlinks.
  Mounts need no walk: symlinks inside a mount resolve inside the container.
- **Rewritten to the checked path.**
  The effective resource carries the absolute real source, an explicit container path, and `confined-to: <root>`.
  A relative source would otherwise be re-resolved against the CWD of a later `isx branch`, so `source: .ssh` checked as `<project>/.ssh` would become `~/.ssh` when branching from home.
  `collectEffective` rebuilds every entry, so a `confined-to` written in YAML is discarded.
- **Re-checked at every use.**
  The project is a working tree, and a later `git pull` can turn a checked directory into a symlink.
  `verifyConfined()` runs again in `attachBuildDevices` and `applyForBuild`, `planForInstance` (branch), and `removeStaleDevices` (every start).
  There a violation removes the device and warns instead of failing the start.
- **Enforced before the build starts.**
  `BuildCommand.buildSingleImage` calls `collectEffective` before creating anything, so a rejected template leaves no half-built container.
  The `isx templates new/edit --project` validator reports the same error while the file is still open.
- **Covers `file://` base images too.**
  `image_url`/`vm_image_url` accept `file://` (the incus-spawn-images local-testing workflow), so the build preflight applies the same check to a project-local template's resolved base image URL (`HostResourceSetup.requireConfinedBaseImages`).
  The template check reports it on `image_url` or `vm_image_url`, so `isx templates validate` and `isx templates new --from` never pass what the build refuses (#2095).
- **Its definition files are read as untrusted files too.**
  A repository can ship a FIFO, a link to a device, a huge file or a symlink to a host file where isx reads a definition.
  Opened as it is, the first hangs every command that loads definitions, `isx list` included, and the last puts a host file's text in a parse error.
  So every definition, in every layer, is read through `DefinitionFiles`: a regular file of bounded size, or it is skipped as one that does not parse is.
  A project-local file must also resolve inside its project, and an `incus-spawn.yaml` isx finds from the working directory inside its Git repository (its own directory when there is none).
  A Git repository at the home directory or above it, as dotfiles kept in Git are, does not count: a project unpacked below it could link to any file in the home.
  A path a person names, to `isx templates validate`, `isx tools validate`, `--from` or `--config`, may be a pipe, since process substitution passes one.
  A pipe named `*.yaml` or `*.yml` is still refused, because the check of a cloned repository's files must not hang on a planted one; that gives up a named pipe a person made with such a name.
  A named file inside a project's `.incus-spawn/` is confined to that project, so a check never passes what a build there refuses.
  That holds through a link to the directory too (`templates` linking to `.incus-spawn/images`), so a file reached that way is checked as the project's.
  The exception is a `.incus-spawn/` the person listed as a search path, which the loader trusts.
  So is a file named in the config directory's or a search path's own `images/` or `tools/`, when that directory is a link into a project.
  The working directory's own is never that exception, by path or by name, since the project's layer confines it whatever the search paths say.
- **No GUI by default.**
  A branch's GUI passthrough mounts the host's Wayland and audio sockets and hands over its GPU.
  So a project-local `gui: true` (the definition's own, any ancestor in its chain, or any the source was built from via `BuildSource.usedProjectLocal()`) or an untrusted lineage does not turn it on by default.
  `BranchFlow.defaultsFor()` leaves it off with a note, and `--gui` still turns it on (#869).
- **No KVM by default.**
  KVM passthrough hands over `/dev/vhost-vsock` beside `/dev/kvm`, and vsock addresses (CIDs) are shared by the whole host.
  A VM started inside the branch could connect to services the host listens for on vsock, or take a CID another VM would use.
  So `type: kvm` follows the same rule as `gui: true`, and only `--kvm` or the branch dialog's box turns it on (#3859).
  Both nodes are withheld, not the vsock one alone, since KVM without it runs plain QEMU but no nested Incus VM.
  What this gives up: every branch of a project's KVM template, or of an `isx project` template made from one, needs `--kvm` to run VMs.
  A branch made with KVM keeps it, but a branch of that branch asks again.
- **Survives being shown and branched from metadata.**
  `BuildSource` records `projectRoots` alongside `sources`, so a template whose definition is out of scope stays confined when it is shown or branched from its `build-source` stamp.
  It is never rebuilt from that stamp (design/templates.md "A template with no definition here is never rebuilt").
  For metadata written before the field existed, the root is inferred from a `…/.incus-spawn/images/*.yaml` source.

### A device says who may have it

A feature that attached a host path or a shared volume had to remember to ask whether the instance is untrusted, and nothing failed when it did not.
That went wrong twice: a project-local template could mount any host path (#765), and its builds mounted the DNF cache that every trusted build reads (#3744).
So `IncusClient.deviceAdd` and `InstanceUpdate.replaceDevice`, which put a device on an instance, take a `HostShare` with no default (#3811), as `GuestExec` takes a time limit.
`HostShare.withTrusted(untrusted, why)` asks the caller for the fact and throws for an untrusted instance, so a check missed earlier ends in no device.
`HostShare.withAny(why)` lets an untrusted instance have the device, and its reason is there for the review to read and to search for.
`HostShare.NONE` is for a NIC or a mask, and is refused for any other type; the devices a copy request carries are held to it too.

What this gives up: `withAny`'s reason is a statement, which no code checks.
Its callers rest on a check made elsewhere, such as `verifyConfined`, or on what the device is, such as `/dev/net/tun`.
Changing one property of a device an instance already has (`InstanceUpdate.device`, `deviceConfigSet`) asks for nothing.
The devices a copy inherits from its source are not checked either: Incus copies them without isx naming them, so a source that still holds a shared volume passes it on.
A file pushed into an instance is not a device, so a `copy` resource rests on its confinement alone.
Reading the instance's own stamp in `deviceAdd` was rejected: it costs a request per device, and every build container is stamped untrusted while it is built.
A gate test over the sources was rejected as well, since a missing argument already fails the compile.

### Project-local templates never touch host checkouts

A project-local template's `repos:` get no host reference mount, and `HostRepoRefresh.collectAllRepos()` leaves them out of the host-side fetch.
Otherwise a cloned repository could list the URL of a repo you have checked out and get your working tree mounted into a build it controls.
Their repos are cloned from the network inside the container, which is slower but does not reach anything of the host's.
Trusted ancestors of a project-local template keep their references.

### Project-local templates cannot swap shared base images

Local image aliases (`fedora-<release>-base`) are shared by every template on the host.
Before this, a project-local template could declare `image: fedora-<release>-base` with its own `image_url` and the genuine `image_tag`.
The build replaced your image with the attacker's rootfs, and every later trusted build reported it "up to date" and ran on it.
So every import is stamped with the `incus-spawn.project` image property: the importing project's root, or empty for a trusted definition.
The stamp is written after import, so a value shipped in the tarball's own metadata never survives, and it is read back before the alias is created, because `setImageProperty` fails silently and an unstamped project import would pass as trusted.
The rules:

- **A project-local template may only replace an image its own project imported.**
  Anything else fails the build with instructions to use its own image name.
- **A trusted template with an `image_url` re-imports a project-owned image even when the tag matches.**
- **`requireImageTrustedFor()` runs just before launch.**
  A build may only start from a local image stamped empty or with its own project.
  This covers trusted templates that name an alias without an `image_url` and so never reach the import path.
  Images imported before the stamp existed read as trusted; the check cannot tell whether one of them was already swapped.
- **Every provenance lookup fails closed.**
  They use `imageAliasTargetOrThrow()`/`imagePropertyOrThrow()`, where only an explicit 404 or a missing property means "absent".
  The lenient `imageAliasTarget()`/`getImageProperty()` return null on any failure, and a transient Incus error would otherwise read as "imported by a trusted definition".

### Host-side downloads reach only remote hosts

Every `DownloadCache.download()` runs on the host on behalf of a definition, and the result goes into a container.
This covers YAML tool downloads, Java tool setups, `copy` host-resources with a URL source, and appliance images.
So it applies to all definitions, trusted or not:

- **Only `http(s)`.**
  `file://` would copy host files for any tool, and no tool needs it: a local artifact belongs in a host-resource.
  Base images are the one legitimate `file://` user, and they go through `downloadAllowingLocalFile()` instead.
- **No host-local addresses.**
  Hosts resolving to loopback, the wildcard address, or link-local (which includes the `169.254.169.254` cloud metadata service) are refused.
  Those reach services only the host can see, such as the isx proxy, local dev servers, and instance credentials.
  Private LAN ranges stay allowed, since internal mirrors are legitimate.
- **Redirects checked hop by hop.**
  `HttpClient` runs with `Redirect.NEVER`, and `fetch()` follows up to 10 hops itself.
  Each hop goes through the same check and the same no-https-downgrade rule as `Redirect.NORMAL`, because a public URL could otherwise redirect to `127.0.0.1`.
  The check comes before the cache lookup.
- **Retries start over, and are checked again.**
  A 429, 500, 502, 503 or 504, or a connection that fails or breaks mid-body, is retried four times (after 2s, 8s, 30s, then 60s; a longer `Retry-After` is honoured up to 60s).
  That is because GitHub release downloads have been seen to answer 500 transiently, around when a new base image had just been published and was first pulled, and a CI runner to be unable to connect to github.com for 100s (#1572).
  With those 30s connect timeouts the attempts span about four minutes, while a connection refused at once gets the 100s of pauses; a name that does not resolve is not retried, so a machine without DNS still fails at once.
  Each attempt starts again at the original URL and runs the host-local check on it again just before connecting.
  A retry comes seconds to minutes after the first check, by when the JDK's address cache may have let a rebinding domain move to `127.0.0.1`.
  Starting over also means a short-lived signed redirect target is never reused.
  What another attempt cannot fix fails at once: other statuses, these rules' refusals, an unresolvable name, a TLS handshake or certificate failure, a malformed response, and anything on this side of the connection (a failed write to the cache, a throwing `Listener`).
  `CountingSubscriber` tells the two apart once the body has started, since only the connection signals `onError`.
  The error names each distinct failure with its host, since behind a redirect the failing host is not the one in the URL.
- **A broken body is resumed, checked by isx rather than by the server.**
  When a `200`'s body breaks off, the next attempt keeps the partial file and asks for the rest with `Range: bytes=<size>-` and `If-Range`.
  It still starts at the original URL, so the host-local check and a fresh signed redirect target come with it; the `Range` goes on every hop, since only the answer says which hop serves the file, and a redirect ignores it.
  `If-Range` is not relied on: GitHub's asset store answers `206` to a mismatched one (measured for #900).
  So only a `206` that carries the first response's validator, a `Content-Range` from the byte on disk to the end of the same length, and the matching `Content-Length` is appended.
  A `200` replaces the partial file; a `416` or any other `206` starts over from byte 0 in the same attempt, without using up a retry.
  A download is resumable only when its `200` had a validator a `206` can be checked against (a strong `ETag`, or a `Last-Modified` at least a second older than its `Date` when there is no `ETag`, the same rule as the proxy's `CachingDownload`), a length, and no `Content-Encoding`; otherwise it restarts from byte 0.
  That matters most for downloads without a `sha256` (appliance artifacts, some tools), which have only this check.
  Every large download (base images, the macOS appliance VM artifacts, tool tarballs, the Claude binary) goes through `DownloadCache`, and one that moves off it should keep its retries and resume rather than grow its own.
- **A download survives the process that started it** (#2404).
  It is written to `partial/<cache name>`, under a `HostLock` named for its URL, so a second isx process asking for the same URL waits for the first (`Listener.waitingForAnother`).
  It then takes the first one's file when that file matches its `sha256`, or, without a `sha256`, when another file was put in its place while the second waited.
  The wait is bounded at an hour; past that, or when the cache cannot be locked, a process downloads into a temporary file of its own.
  When a resumable `200` starts, the partial file is emptied and then its response is recorded beside it (`<name>.response`: the URL, the validator and the length), so the record never describes bytes from another response, even if the process is killed in between.
  A later run that finds a partial file whose record names the same URL continues it as a retry would, with the same checks on the `206`.
  This holds only for a download with a `sha256`, since a host crash can leave a zero-filled tail that only the checksum would catch; a download without one starts from byte 0.
  A file that fails its checksum is deleted, and fetched once more from byte 0 when it held bytes from more than one response; a file fetched whole that fails is wrong at its source, so it fails at once.
  A failure leaves a resumable partial file for the next run, and deletes anything else.
  A body that delivers no bytes for about 60 seconds is cancelled as a connection failure (#2417).
  The timer restarts on each chunk, so a slow link that keeps delivering never trips it, and the retry and resume path above takes over.
  Without it, a connection that went silent would hold the URL's lock for the whole hour, and every waiter with it.
  The first use of each cache instance deletes `download-*.tmp` files (an older isx's, or those of a download that could not take its lock) that nobody has written to for an hour, and partial files nobody has continued for a week whose lock is free.
  It also deletes a build's staging directories (`isx-extract-<pid>-*`, `isx-mount-<pid>-*`) whose process is no longer running, which a killed build leaves beside the cache.
  Each name also records when that process started, so a pid that a reboot gave to another process does not keep the directory.
  On Linux that start is the boot id and the clock ticks since boot (`DownloadCache.processStart`), because the JDK's reading moves when the clock is stepped, as a VM's is after its host slept.
  Unlike `/tmp`, the cache is not cleared by a reboot, so this sweep is what removes them.
  It first gives each directory its owner's write, since an archive can unpack read-only directories.
  A download that waits for another reports how far that one has got (`Listener.anotherReceived`): about every 250 ms it reads the size of the partial file, and the length from its record, only when the record names its own URL.
  So a build that waits for a file fetched ahead, by this process or another, shows that download's progress instead of a bare wait.
- **A file is hashed once per process while it stays the same.**
  A download with a `sha256` fetched over HTTP(S) is hashed as its body arrives, so a fresh file is not read back to be checked.
  A `file://` source is copied, then hashed from the copy.
  A resumed download is hashed from disk once it is complete, since hashing the part already there would hold up the response while the server's body waits unread.
  A cached file is hashed in full the first time a process asks for it, and the process then remembers it by real path, file key, last write, size, last status change (ctime) and checksum (`DownloadCache.Verified`).
  A later request in the same process, such as the build's after `BackgroundDownloads` fetched the file ahead, finds it remembered and does not read it again.
  A file whose key, last write, size or ctime changed is hashed again, and the process does not remember a file past its exit, so every isx run checks each file it uses at least once.
  The ctime is there because no write can set it back, and the TUI and `isx mcp` run for days.
  A copy that keeps times, or a restore, can put back the last write of a file rewritten at the same size, which the other fields alone would miss.
  Where a file system does not give a file key or ctime, the process does not remember the file.
  What this gives up: on a file system whose timestamps are as coarse as a kernel tick, a rewrite within the tick of the last change can keep the ctime and the last write.
  If it also keeps the size, the process trusts the file until it exits.
- **A cache name belongs to one URL** (#2418).
  It is the SHA-256 of the whole URL in hex, then the URL's last path segment, which people read and extraction takes the archive type from.
  A long segment keeps its end, cut so that the name and its record's suffix fit in 255 bytes.
  An older isx named a file by a 31-bit `String.hashCode`, which anyone can collide.
  A project-local definition could then name a URL whose download replaced a trusted build's file between its download and its use, or that a trusted download without a `sha256` took after waiting for the lock.
  With the digest no URL can be crafted to share another's file, so the files, partial files and locks of two URLs never meet.
  Renaming cost every user one download of each cached file; the files under the old names are deleted once nobody has written them for an hour.
- **A build's downloads can start ahead of it** (#2411).
  `BuildDownloads.plan` lists what a build of a template will download: the base image, or for a VM whose root has a disk image that image alone, and each layer's tools' pinned downloads (`ToolSetup.pinnedDownloads`), down to the first layer already built.
  It lists only a file with a checksum at an `http(s)` URL, since a build downloads any other file again, and a `file://` base image is a local copy that gains nothing.
  It resolves a tracked base image as the build does, without its notes (`BuildCommand.trackedBaseImageQuietly`), so the two fetch the same release.
  `BackgroundDownloads` fetches that list into the cache on a daemon thread, one file at a time, and reports nothing, progress and failure alike, since a question may be on screen.
  It fetches through `DownloadCache.download`, so the limits on a definition's URL hold here too: `http(s)` only, and no host-local address.
  The build then finds a cache hit, or waits for a file still being fetched under its URL's lock, or fetches again a file that failed and reports why, continuing what was fetched when the server can resume it.
  This gives up some bandwidth: a person who stops before the build has fetched files it never uses, and a project-local template's files are fetched before the build checks its base image may replace the alias.
  On macOS the appliance's kernel and disk image are not in the plan: they are downloaded without a checksum, so a copy fetched ahead could not be reused.
  `isx build` itself fetches each layer's tools' pinned downloads ahead while that layer's instance boots and installs its packages (`BuildCommand.downloadsAhead`), and stops fetching when the layer is built.
  A layer whose parent is of another machine type, such as a VM over a container template, is built from scratch, so its ancestors' tools' downloads are fetched ahead with its own.
  It plans on the build's thread, since the build's `ToolDefLoader` is not safe to share, and leaves the base image out, which the build fetches first thing.
- **DNS rebinding cannot split check from connect.**
  A rebinding domain answers with a public address for the check and `127.0.0.1` for the connection.
  But both resolve through the JDK's in-process address cache, which keeps a successful lookup for 30 seconds whatever TTL the DNS answer carries, so the connection a few milliseconds after the check sees the same address.
  In the native image that policy is fixed at image build time (`sun.net.InetAddressCachePolicy` is build-time initialized).
  Measured on GraalVM 25: `-Dsun.net.inetaddr.ttl=0`, `-Dnetworkaddress.cache.ttl=0` and `JAVA_TOOL_OPTIONS` at runtime all leave it at 30s, and only the same flag passed to `native-image` changes it.
  So never pass `sun.net.inetaddr.ttl` or `networkaddress.cache.ttl` to the native build.
  On the JVM build, only whoever launches isx can lower it.

This follows `ToolProxyResolver.proxyToolSetups()`: project-local definitions get the capabilities that stay within the project, and anything that reaches the rest of the host belongs in a location the user owns.
There a tool a project's `.incus-spawn/tools/` defines counts as the trusted definition of its name, or as absent when there is none (`ToolDefLoader.trustedToolSetups`).
So a cloned repository's file of a trusted tool's name cannot drop that tool's proxy entry or namespace from what preflight, the TUI, account selection and the proxy see, and it cannot add one either.
Secret redaction takes the union instead, since a location only adds redaction (`SecretRegistry.locations`).
