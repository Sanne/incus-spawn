---
paths:
  - "cli/src/main/java/dev/incusspawn/command/BuildCommand.java"
  - "cli/src/main/java/dev/incusspawn/command/BuildProgress.java"
  - "cli/src/main/java/dev/incusspawn/command/BuildTools.java"
  - "cli/src/main/java/dev/incusspawn/command/GuestProvisioning.java"
  - "cli/src/main/java/dev/incusspawn/command/GuestFlushes.java"
  - "cli/src/main/java/dev/incusspawn/command/RepoCloner.java"
  - "cli/src/main/java/dev/incusspawn/command/SkillInstaller.java"
  - "cli/src/main/java/dev/incusspawn/command/CleanCommand.java"
  - "cli/src/main/java/dev/incusspawn/command/BranchCommand.java"
  - "cli/src/main/java/dev/incusspawn/command/ProjectCommand.java"
  - "cli/src/main/java/dev/incusspawn/command/UpdateAllCommand.java"
  - "cli/src/main/java/dev/incusspawn/command/TemplateUpdate.java"
  - "cli/src/main/java/dev/incusspawn/command/WorkingCopy.java"
  - "cli/src/main/java/dev/incusspawn/command/RemovedAtExit.java"
  - "common/src/main/java/dev/incusspawn/lifecycle/TemplateLock.java"
  - "cli/src/main/java/dev/incusspawn/command/UpdateBaseCommand.java"
  - "cli/src/main/java/dev/incusspawn/baseimage/**"
  - "common/src/main/java/dev/incusspawn/config/HostResourceSetup.java"
  - "common/src/main/java/dev/incusspawn/git/**"
  - "common/src/main/java/dev/incusspawn/incus/**"
  - "common/src/main/java/dev/incusspawn/tool/DownloadCache.java"
  - "common/src/main/java/dev/incusspawn/util/CpuInfo.java"
  - "common/src/main/java/dev/incusspawn/util/DerivedName.java"
  - "common/src/main/java/dev/incusspawn/util/HttpValidator.java"
  - "common/src/main/java/dev/incusspawn/util/TerminalProgress.java"
  - "common/src/main/resources/images/**"
---

# Image Hierarchy and Build System

Templates are YAML definitions (`common/src/main/resources/images/`) with optional parent inheritance forming a chain: `tpl-minimal` -> `tpl-dev` -> `tpl-java`.
A `deprecated:` definition (#1195) still builds, but `ImageDef.deprecationWarning` gives one warning when the template itself is deprecated or its direct parent is, both in one line when both are (the parent named, its note left out), and none for deprecated templates further up (#1353), which `BuildCommand` prints once per template per run; the TUI shows it in template details, and copies every warning of a build it runs into its warning log (`Output.copying`), since it redraws over the released terminal.
`deprecated` is not fingerprinted.
`tpl-dev` and `tpl-java` are deprecated, to be removed; their copies live in `incus-spawn-templates` under the same names.
Building an image auto-builds missing parents.
Tool parameter validation runs before provisioning and includes any migration guidance from the tool.
Each definition can set `type` (`container`, `vm`, or `kvm` -- the last is a *container* that branches get `/dev/kvm` passed into, not a VM) which inherits through the parent chain via `inheritTypes()` at `ImageDef.loadAll()` time.
VM definitions also support `vm_image_url` and `vm_image_sha256` for a pre-baked VM base image.

`BuildCommand` has two build paths:
- **`buildFromScratch`** (root image, no parent): launches base OS, configures security/DNS/user, installs packages and tools
- **`buildFromParent`** (derived image): copies parent via CoW, applies only the delta (new packages/tools)

For VMs, `buildFromScratch` applies the entire ancestor chain from YAML definitions -- parent Incus instances are not needed.
`buildChain` detects type changes (container->VM) and skips unnecessary parent rebuilds.
Container-specific security config (raw.idmap, nesting, setxattr interception) is skipped for VMs.
Both build paths restore Claude Code, Codex and Antigravity CLI trust for repositories from the whole template chain after tool setup finishes.
A child's Claude or Codex reconfiguration rewrites that tool's config, so it can erase inherited repository trust even when the child declares no repositories.
agy's reconfiguration merges its settings, so it keeps the clones an earlier layer trusted.
Tool downloads use a mount-and-copy strategy instead of file push (vsock can't handle large pushes).
The `--type` CLI flag overrides the definition's type; `effectiveMachineType()` returns the effective `MachineType` considering both the flag and definition.
`BuildCommand.InstanceType` (`container`, `vm`, `kvm`) is the CLI/definition-level enum; `MachineType` (`CONTAINER`, `VM`) is the Incus API-level type -- KVM is a container with `/dev/kvm` passthrough, not an Incus VM.
`ActiveBuild` holds the temp name, canonical name, and resolved `MachineType` for the duration of a build, so `buildFromParent`/`buildFromScratch` and the shutdown hook read it from one place.
While it is set and isx is at a terminal, the first Ctrl+C only warns and a second within five seconds interrupts (`BuildInterrupt`, #1415): a terminal can send Ctrl+C for Ctrl+Shift+C.
Host processes a build waits on run in a session of their own, so that first Ctrl+C does not reach them, and a shutdown hook stops them when isx exits (`OwnSession.start`, #1425): Git preparing repositories (`GitProcess`) and tool setup's archive extraction (`YamlToolSetup`).

**VM guest SELinux** (#842): VM builds pin `/etc/selinux/config` to `SELINUX=disabled` before any dnf run (`disableGuestSelinux`, both build paths) and fail at the end if it reads `enforcing` (`assertGuestSelinuxNotEnforcing`).
The guest filesystem is unlabelled and the targeted policy denies the incus-agent's vsock `listen`, so an enforcing guest builds fine but is unreachable after its next boot.
Seeding works because `selinux-policy`'s `%post` only writes the file when it is missing or empty.
Do not replace this with a relabel: that does not fix the agent denial.

**Swap safety** (#717): `buildSingleImage` builds under `<name>-rebuilding` and swaps it in at the end.
Before anything is created, `reportStrandedStorage` refuses (in `isx project create` too) when either name is an orphaned subvolume or a dangling record (`IncusClient.scanSubvolumes()`), since the swap would otherwise fail only after the whole build.
It first refuses while a QEMU process Incus lost still runs under `<name>-rebuilding` (`reportLeftoverVm`, #3438), since that process fails every launch under the name; it names `sudo kill <pid>` and never runs it (design/templates.md "A VM process Incus lost refuses the build it would fail").
The swap's `IncusClient.rename` checks that the record and the subvolume both moved, and a failure there goes through the build's failure handling (report, promote to `-failed-build`).

**Swapping a template others copy from** (#1212): the swap is a delete and a rename (Incus cannot rename onto an existing name), so between the two the template does not exist.
`TemplateLock.replace` does it holding the template's `HostLock` exclusively (`~/.cache/incus-spawn/locks/templates/<name>.lock`).
Everything that copies from a template holds it shared (`TemplateLock.reading`) from looking the template up until the copy is made, through the start for a branch: `isx branch`, the TUI's branch, `isx mcp`'s `create_instance(template)` and `delegate(template)` (`InstanceBackend.holdTemplate`), `buildFromParent`, `isx build`'s missing-or-outdated check of a parent and of the parent's own parent (`parentNeedsBuild`), its rebuild confirmation's lookup of the chain and `isx project create` from its parent lookup to the copy.
A new path that copies a template takes `TemplateLock.reading` the same way.
`isx project create` builds under `<name>-rebuilding` too and swaps through the same call, so a failed re-create keeps the previous template (a failed swap keeps the build).
`isx update-all` and `isx project update` run in a copy under the same name and swap it in with `TemplateLock.replaceIf` only when every step succeeded and both the template and the copy are still the instances it started with, by `created_at` (`TemplateUpdate`, #1760); any failure deletes the copy and keeps the template.
Both, and `isx project create`, make their copy through `WorkingCopy`, whose exit hook revokes its proofs and deletes it when isx is interrupted (#3620); a new path that starts such a copy does the same, and calls `release` inside the swap's lock, or the hook could delete the copy after the swap deleted the template (design/accounts.md "An isx that exits part way removes the copy").
Builds, `isx project create` and updates of one template are serialized by `TemplateLock.building`, which never waits: they share `<name>-rebuilding`, and each deletes what it finds there only when `Metadata.madeByBuild` says a build made it, and refuses otherwise (#3224).
Every instance they make carries `Metadata.BUILD_NAME` from the request that makes it (`BuildCommand.building`, `ProjectCommand.projectBuild`, `TemplateUpdate`), and a new path that makes or deletes one under a build's name does the same.
Only names Incus accepts get a lock file (a project-local `name:` or an agent's argument is untrusted), and `isx mcp` takes the hold only after `TemplatePolicy.requireListed`.

Package deduplication: `BuildCommand` collects all ancestor packages and subtracts them from the install list so derived images only install what's new.

**Base image version tracking**: The root template (`tpl-minimal`) downloads a pre-baked base image from `Sanne/incus-spawn-images`, whose tag/checksums are baked into `minimal.yaml`.
That built-in tag is only an **offline fallback**.
When the root def is unpinned (`pinned: false`), `BuildCommand.resolveTrackedBaseImage()` (called at the top of `buildFromScratch` on the root def) fetches the newest release of the built-in's line at build time via `baseimage/BaseImageReleases` (`BaseImageAge.newestOnLine`: never another Fedora or a channel, #1994) and returns its tag + per-arch container/VM checksums for the download, so a plain build always tracks the latest base image.
It never rewrites the definition: `definition-sha` and `build-source` fingerprint it as loaded, the tracked tag goes in `build-source`'s `trackedImageTag`, and a newer release being published does not mark the root as changed (#1244).
Any network/API failure falls back to the built-in tag with a `note()`.
`isx update-base` only manages the *pin* -- pinning writes `~/.config/incus-spawn/base-image-pin.yaml` (`BaseImagePin`) with the selected release's `image`, URLs, tag and both `image_sha256`+`vm_image_sha256`; `--latest`/menu option 1 just deletes it to resume build-time tracking (it downloads nothing).
A tag of another release line is pinned under that line's names (`BaseImageReleases.namesFor`, #1967): the alias and both URLs' file names move from the definition's line to the tag's, as `move_line` in `.github/scripts/base-image-sums.sh` moves them for a bump to another line, in either direction, and a name that does not hold the line exactly once is refused rather than guessed.
`ImageDef` applies the pin to the trusted `tpl-minimal` before the project layer, setting `pinned`, so every other field still comes from the definition in effect (#1563).
A pin taken from another release repository than the definition's is ignored with a warning, and one that cannot be read is a parse failure, so `isx build` refuses.
A user `minimal.yaml` with `pinned: true`, only the keys older `isx update-base` wrote, and the built-in's masks and removals where it lists them is a legacy pin (`BaseImagePin.isLegacyPin`): `isx update-base` removes it when it pins or unpins, `isx build` notes it, and any other `minimal.yaml` is never touched.
`BaseImageReleases.fetchChecksums()` reads `SHA256SUMS.v2` when the release has one (else `SHA256SUMS`) and looks checksums up by the exact file names the definition's URLs download (`checksumsFor`), never by markers in a name: `SHA256SUMS` must stay what isx releases before #1255 parse, and they file any name containing `-vm` as the VM image.
A tracked release without the definition's VM image keeps the VM on the built-in release (`BaseImage.vmTag`), tag and checksum together.
`downloadAndAliasImage` reuses an alias only when its fingerprint is the expected checksum (Incus fingerprints a one-tarball import by its sha256), or with none expected when it recorded the same URL (`IMAGE_SOURCE_PROPERTY`), since a release's two VM images share its tag.
`BuildCommand.vmImageAlias` picks the VM alias by file: the stock `-vm.tar.xz` under `<image>-vm`, which isx releases before #1255 share, and `-vm-direct.tar.xz` under `<image>-vm-direct`, which they never read.
Before downloading, an image whose fingerprint is the expected checksum, imported by the same project, is aliased as it is, since Incus keeps one image per fingerprint.
Incus resolves a fingerprint by prefix, so `downloadAndAliasImage` refuses a checksum that is not 64 hex digits before it looks anything up.
The upstream watch (`.github/workflows/upstream-watch.yml`, item `base-image` of `upstream/manifest.yaml`, #2036) opens a PR to bump the built-in fallback when the images repo (`Sanne/incus-spawn-images`) publishes a newer release of the same Fedora line, polled every six hours (design/upstream.md "The model").
Only the tag is taken as given: every checksum comes from the release's `SHA256SUMS`/`SHA256SUMS.v2` for the names the definition's URLs download (`.github/scripts/base-image-sums.sh`, sourced by `upstream/engine/source-github-release.sh`, #1678).
A release of a newer Fedora opens an issue instead of a PR, since every template rebuilds on it; `release_line` and `move_line` move the image alias and both URLs' file names to the tag's line when a person makes that bump (#1862).
That person also runs `git grep -n -i -E 'fedora[-:/ ]?<old>\b'` over the whole tree, site and code comments included, and rewrites each mention that states the old release as current to name where the release is set, leaving history as it is (design/templates.md "Base image").
Fedora 45 releases publish `SHA256SUMS.v2` alone, so `fetch_release_sums` needs only one of the two files.
`upstream-verify` checks `minimal.yaml`'s four checksums against the release on every PR that changes it, and requires the watch's own PR to be exactly the engine's regeneration.
This tracking behavior is unrelated to `INIT_VERSION`.

**DNF output and parallelism**: dnf steps are one live step of the output seam (`BuildProgress.runStep`, #1791) instead of flooding the terminal -- so isx's own warnings stay visible.
Install/upgrade go through `runDnf`, which **streams** dnf's output through a parser (`onDnfLine` + the `DNF_STEP` regex) rather than echoing it: dnf5's non-TTY output prints one `[N/M] <action> <package>` line per completed step (both the download and transaction phases), so the step's detail shows live "N/M -- current package" feedback, read on every frame.
dnf's non-TTY column truncates the version/arch tail off each NEVRA (and it can't be widened -- `COLUMNS`/`terminal_width` are ignored without a TTY, and a PTY only trades the clean per-line format for concurrent ANSI progress-bar redraws), so `shortenNevra` reduces each `name-epoch:ver-rel.arch` to its bare package name for the display detail.
Streaming without terminal echo is provided by `Container.execLines` -> `IncusClient.shellExecStreaming` -> `util/LineOutputStream` (UTF-8 line splitter).
COPR-enable and VM rootfs-expansion use `runWithSpinner` (captured exec, no live detail -- they're single/short ops).
`runStep` turns a thrown exception into a failure with its stack trace as the log, so the failure report keeps the cause.
A step that runs what a template declares marks its command's own failure with `withTemplateCommandFailed` (`runTemplateDnf`, `Container.runDeclared`, `StepProgress.ofTemplateCommand`), never one isx or the host caused: only a marked failure names the workshop that can fix it (design/templates.md "A failed build in the workshop").
Before the first `dnf copr enable`, `ensureCoprPlugin` installs the copr plugin of the guest's own dnf through `runDnf` when `rpm -q --whatprovides` misses it: `dnf5-command(copr)` when `dnf5` is on the path, `dnf-command(copr)` otherwise, since a dnf5 guest can hold dnf4's plugin and still lack `dnf copr`.
isx's base images ship dnf5 without its plugins (#1736).
The VM rootfs dependency install goes through `dnfCommand(...)` too, and is skipped when the resize tools are already present (the prebaked VM image ships them); `dnf copr enable`/`dnf clean` run plain `dnf` (the download/cache flags don't apply).
On failure the step ends in its ✗, the end of dnf's output is one warning under it, and the exception carries all of it for the failure report.
`runDnf` still retries once with `--refresh` on failure (the spinner shows "retrying with --refresh"). dnf has no built-in single-line progress mode -- `-q` would suppress the very lines we parse -- so consuming its native `[N/M]` output is the approach.
Shared dnf flags are added by `dnfCommand(...)`: `keepcache` and `metadata_expire` from `DNF_STATIC_OPTS`, `tsflags=nodocs`, and `max_parallel_downloads` (scaled to `CpuInfo.logicalCores()`, capped at dnf's practical max of 20) to speed the download phase; the rpm transaction itself is serial.
A template update takes them from `dnfUpdateCommand(...)`, which leaves `nodocs` out: never add it there, since an upgrade with it deletes the docs a template's own steps installed.
**A build's package installs skip the guest's flushes** (#2861, design/templates.md "Guest flushes in a template build").
`runDnf` takes the build's `GuestFlushes`, whose first transaction preloads libeatmydata into every command isx then runs as root, through `environment.LD_PRELOAD` on the build instance.
Every way a build ends calls `GuestFlushes.restore` as its last command in the guest, or `clearPreload` on an instance it keeps, so no template or instance a person uses keeps the preload.
A new build path or a new end of one does the same; `GuestFlushesTest` pins the order in both build paths, and `BuildCommandTest` the promotion's.
`isx update-all` and `isx project update` drop the guest's flushes from their `dnf update` on (`GuestUpdate.system`), for every command they then run as root (#3207).
They give the guest's flushes back with `GuestUpdate.restoreFlushes` once every step succeeded, so the copy is swapped in only after it (`UpdateAllCommandTest`, `ProjectCommandTest`).

**Shared DNF cache volume**: trusted builds of **both** instance types mount the `dnf-cache` custom volume at `/var/cache/libdnf5` (`mountDnfCache`) -- containers via bind mount, VMs via virtiofs.
Do not reintroduce a VM exclusion: without the volume every VM build re-downloads full repo metadata.
`isx update-all` mounts it in its copy of a trusted template too (`GuestUpdate.attachDnfCache`), so the invariants below bind an update step as they bind a build's.
Never mount it in an instance that runs a project's code or was copied from one that did (#3744): say so with `attachDnfCache`'s `untrusted`, which marks the instance `Metadata.DNF_CACHE_WITHHELD` instead, and never clear that mark (`DnfCacheUntrustedBuildTest`, `UpdateAllCommandTest`, `ProjectCommandTest`).
An update detaches it whatever its attach reported, and never swaps in a copy that still has the device (`UpdateAllCommandTest`).
Two invariants protect the volume, which every trusted build shares: (1) the volume is attached before the build instance starts (`attachDnfCache`), so a VM's incus-agent has mounted it before the first dnf run (no polling), and `unmountDnfCache` unmounts in the guest *before* `deviceRemove`; (2) `cleanCaches` must never `dnf clean`/`rm -rf` the cache path while it is a mount point in the build instance -- cleaning through a live mount would wipe the volume for every later build.
The check is per-instance and that is sufficient: another build attaching the volume to *its* instance cannot make it a mount point here.
`BuildCommandTest` covers both invariants (the cleanup guard by running the real script against stubbed `mountpoint`/`dnf`).
The volume is an idmapped mount (`DnfCacheDevice.VOLUME_CONFIG`, #2817): never create or attach it without `security.shifted=true`, or Incus shifts its files for one container and refuses to start any other whose ID mapping differs.
A start failure that names the device is the only one that drops it (`DnfCacheDevice.failedStart`, `DnfCacheStartFallbackTest`); see design/templates.md "DNF cache sharing".

# Agent Context File

Every build regenerates the agent instructions via `GuestProvisioning.writeAgentContext()`, called once in **both** build paths, in each case after all layer work (tools, skills, repo clones) is done.
So it sees the fully resolved image rather than one layer at a time, and the repos it lists have actually been cloned.
Content comes from `AgentContextGenerator` (`common/config/`), a pure renderer that takes a template name, tool names, MCP server names, repos and notes, which is what makes the format unit-testable without Incus.
`AgentInstructions` stores them once, in `/etc/isx/agent-instructions.md` (root, 0644), and hardlinks that file into each location a resolved tool declares with `ToolSetup.environmentContextPath` (#1788).
`ClaudeSetup` declares `/etc/claude-code/CLAUDE.md` (`MANAGED_MEMORY_PATH`), so it exists only with the `claude` tool; `PiSetup` declares `/AGENTS.md`.
A location under `/home/agentuser` is never a link (all links share one owner and mode): it gets `agentuser`'s own copy.
A link `ln` cannot make, across filesystems, falls back to a copy.
Every build renames a new store into place and relinks every location; a recorded location (`/etc/isx/agent-instructions.paths`) no tool declares any more, and the three older builds wrote before the record (`AgentInstructions.LEGACY`), are removed when isx wrote them (a link to the store, or the `AgentContextGenerator.HEADING` first line).
`AgentInstructionsTest` runs the script in a real shell; design/templates.md "Agent Context File" lists what a hardlink needs.
A declared location must be one its tool never writes, since a write would reach every link.

When the resolved tools include `gemini-cli`, the same content is copied to `~/.gemini/extensions/isx/GEMINI.md` and owned by `agentuser`.
`GeminiSetup` writes that extension's manifest at install and when Gemini is inherited, and the user's `~/.gemini/GEMINI.md` is never written.
This file is build-owned and regenerated for each child template, including when Gemini is inherited without reconfiguration.
Project context files are untouched and `context.fileName` stays unset.
When they include `pi`, `/AGENTS.md` is a link to the store, with or without the `claude` tool.
Pi loads the `AGENTS.md` of every ancestor of its working directory, so the root's reaches every session and `~/.pi/agent/AGENTS.md` stays the user's.
When they include `codex`, `/etc/codex/requirements.toml` is a file of its own: `CodexSetup` renders the instructions into it with `ToolSetup.renderEnvironmentContext` (#1783).
A rendered file starts with the heading, so stale cleanup knows it; a non-empty one with any other first line is the template's and is kept, which `AgentInstructions.install` reports as a warning.

That path is Claude Code's **managed policy** memory layer: it loads ahead of `~/.claude/CLAUDE.md` and any project `CLAUDE.md`, layers concatenate rather than override, and it can't be suppressed via `claudeMdExcludes`.
So isx never merges with or overwrites a file a user or template owns -- no marker blocks, no read-modify-write.
It sits beside the `managed-settings.json`/`statusline.sh` that `ClaudeSetup` already owns there, and root ownership is correct, so **no chown**.

**What may go in the file**: one test governs every line -- *would omitting it cause a wrong action?*
That admits the framework preamble (passwordless sudo; credentials are in the proxy, not the container; autonomy is for investigation, not scope or outward-facing action; the "already installed / already cloned" lists that stop redundant `dnf install`/`git clone`) plus `agent_note` blocks.
Deliberately excluded: template/tool `description`, env vars (already in every login shell via `/etc/profile.d/isx-env.sh`), and host-resource mount semantics.
Do not "helpfully" add inventory back -- it costs context in every session and, for anything not fingerprinted, can assert something that stopped being true.

**Names and paths, never descriptions**: `ImageDef.contentFingerprint()` covers tool names and repo url/path, so those can't drift from the built image; `description` is deliberately *not* fingerprinted.
`mask_services` and `remove_packages` are fingerprinted as one line per item, sorted and deduplicated, and add nothing when empty, so a template with neither keeps its fingerprint (#1561); `TemplateChanges.definitionChanges` lists a change to either.
`agent_note` **is** fingerprinted on both `ImageDef` and `ToolDef` -- a stale warning baked into an image is worse than an extra rebuild.

The preamble must not assert anything conditionally true.
It says "you are running autonomously here" rather than naming `bypassPermissions`, because that mode comes from `ClaudeSetup`'s managed settings and only when the `claude` tool is installed; passwordless sudo, by contrast, is unconditional (`/etc/sudoers.d/agentuser`, written in `buildFromScratch`).
`Container.writeFile` picks a heredoc delimiter that no line of the content equals (extending `INCUS_EOF` with `_` until it is unambiguous), so user-authored content -- agent notes, tool `files:` blocks, template env, skills -- cannot close the heredoc early and is never mutated to avoid it.
Callers do not escape anything themselves.

# Host Repo Refresh

Builds no longer create or refresh user checkouts for acceleration (#1395); `--skip-git-refresh` is a compatibility no-op.
Explicit `update-all` still calls `HostRepoRefresh` and preserves its managed-shallow policy.
Checkout discovery and instance push/pull linking are unchanged.

# Parallel Repo Cloning

`RepoCloner.cloneRepos()` clones the repos a template declares first in its chain (`ImageDef.chainRepos`, one per destination; an inherited or repeated one is reused, and `ImageDef.repoConflict` refuses a differing redeclaration before the build, #1394; a path-only entry, `RepoEntry.addsToInherited`, is no clone: its layer runs only its prime in the inherited clone, #2828, so code reading the chain's clones uses `chainRepos` or `ImageDef.clonedRepos`, never `getRepos`) concurrently, bounded to `CpuInfo.highPerfCores()` (`util/CpuInfo.java` -- P-core count via macOS `sysctl`/the Linux sysfs scan below, else all logical CPUs).
`CpuInfo` is the single source of CPU-topology counts: `logicalCores()` (real host count, bypassing the native image's `-R:ActiveProcessorCount` cap; `ResourceLimits.hostProcessorCount()` delegates to it), `performanceCores()` (P/big cores, or 0 when indistinguishable; `VmManager.detectCpus()` uses it), `highPerfCores()`, and `hybridTopTierCores()` (on a hybrid host, the top tier's physical cores, SMT threads once; 0 on a host with one tier or unknown tiers; read once per process).
`ResourceLimits.defaultVmCpus()` gives a VM branch `max(1, min(8, host CPUs - 2))`, and on a hybrid host also at most `hybridTopTierCores()` (#1238, Sanne's choice).
Its Linux counts come from one sysfs scan of the online CPUs, whose top tier is taken from the hybrid PMU's `/sys/devices/cpu_core/cpus` where it exists (Intel hybrids with Hyper-Threading report equal `cpu_capacity`), else from `cpu_capacity` where it differs (ARM, Intel hybrids without SMT), else from `cpufreq/cpuinfo_max_freq` where it differs (AMD Zen 5 + Zen 5c hybrids), the top tier being every CPU within 80% of the highest, else all of them.
A physical core is its `core_cpus_list` (`thread_siblings_list` before 5.3), never package and core id, which repeat across clusters on device-tree Arm.
Whatever leaves the tier in doubt (an unreadable capacity, a capacity on some CPUs only, a missing core list) makes it unknown, which the VM default treats as one tier.
The scan of the real sysfs is made once per process.
`CpuInfoTest` pins each source with sysfs fixtures (an i7-12700H, a Ryzen AI 300, an X3D, a three-tier ARM SoC, an RK3588 device-tree layout).
For full network clones, `GitPreparation` selects one ref in owned host staging: the requested branch, else tag, else the branch the remote's HEAD names, with all of its history (#1990).
Its cache is keyed by URL and requested ref, and the host and the guest `ls-remote` only that ref and the tags (`GitPreparation.lsRemotePatterns`).
A new ref with no host checkout borrows objects from a sealed snapshot of another ref of the same URL (`PreparationCache.sibling`, #2050), and the export keeps only the new ref's closure.
It fetches the ref by name into a fresh bare repository, never `clone`, which asks for every annotated tag pointing into its history even with `--no-tags`.
It borrows objects directly from a matching checkout through an alternate, without copying the checkout's packs first.
Then `pack-objects --stdout --revs` walks the ref's closure into one pack, which `index-pack --strict` indexes where it lies, in an empty repository with nothing attached (`GitPreparation.borrow`, `indexBorrowed`, #1991).
It never fetches into or maintains the user's repository.
Only HTTPS, SSH and Git network URLs qualify, with a protocol allowlist blocking local/file transports and remote helpers, including rewritten URLs.
SSH uses batch mode unless the user supplied an SSH command or executable.
The guest checks repository access using the template's accounts, and its own reading must show the snapshot's ref at the snapshot's ID before mounting.
Every object in a snapshot is reachable from its one ref, so the guest receives nothing its account could not fetch.
Once the guest's reading matches, `GitPreparation.withTags` adds to the build's leased copy the tags into that ref's history which the guest's and the host's readings both show at one ID (#2051).
It fetches annotated ones by name into a scratch repository and packs only those tag objects, at the guest's IDs; a tag that moved or lies outside the history is left out.
Its host-reading check keeps a guest's reading from choosing a name the host fetches; when the guest shows a tag the host's early reading did not, the host reads its tags again.
The published snapshot never holds a tag.
If it fails, the guest clones from the network, so tag-reading builds never depend on the path.
On a mismatch the guest reads again, and the snapshot is refreshed incrementally from its leased bytes (`GitPreparation.refresh`) up to `RepoCloner.REF_DRIFT_REFRESHES` times before the guest clones from the network (#1980).
A refresh fetches the snapshot's own ref by name, never one only the guest's reading names, and keeps the result only at the guest's ID: a ref that moved again waits for the next reading, and a reading naming another ref or none ends the refreshes.
It never fetches an ID a reading names, since a protocol v2 server serves any object by ID, even one no ref points at.
It gives up, for the guest's network clone, when following the remote needs a rebuild, such as after a force-push.
All guest access checks finish before any prime can alter guest tools.
The re-reads after a mismatch may run after another repo's prime started, and that is accepted (#1992).
A prime can make the guest read anything, but a forged reading reaches a ref the guest's accounts cannot see only by naming that ref and its current tip, which the guest has no way to learn.
The host's `ls-remote` (`GitPreparation.readRemote`) starts beside the guest's check, and a denied guest discards it unused.
Only that remote's tracking tips are used for negotiation.
A failed reference clone, dissociation or integrity check discards the partial output and retries once without a reference before publication.
A warm snapshot requires the fresh remote's ref at the same ID and object format, plus a valid SHA-256 seal over all repository bytes.
Changed refs first fetch into staging that shares only the verified snapshot's immutable packs, with separate metadata and no automatic maintenance.
Incoming objects and new packs are checked, retained bytes must still match their sealed hashes, and the old tip must remain reachable from the new one.
A fast-forward can therefore reuse old packs without full-history repacking or fsck; the host's own refresh records a ref that moved during its fetch as fetched.
Removed history, a fetch/verification failure or more than 32 packs uses a fresh reference fetch and dissociation instead.
Failed staging is discarded before the rebuild; it never becomes a reference.
Bare dissociation avoids older Git's commit-graph/checkout bug.
A reference clone's strict index replaces the full fsck: it hashes every object, checks its structure and resolves every link inside the export (#1991).
Only when it rejects an object (it makes fsck warnings fatal) is the export indexed without it and the full fsck run, locally, with no clone from the remote.
A clone without a reference skips that fsck only when its `GIT_TRACE` shows every pack came from `index-pack --strict` (`fetch.fsckObjects`) and no object is loose; dumb HTTP, packfile URIs, bundles and user `fetch.fsck.*` settings still get it.
When that strict receive rejects an object (it makes fsck warnings fatal), the clone is repeated without it and the fsck runs.
A host-source export is indexed with `--strict` after its source alternate is removed, which proves it self-contained without a fsck.
`PreparationCache` uses writer locks per URL and requested ref with a two-hour wait for slow preparation, coordinates leased readers, publishes complete generations atomically, and bounds retained snapshots even when a host checkout exists.
Only the clean prepared bare repository is mounted for `clone --no-hardlinks`; guest SHA-256 checks precede priming, and a failed check falls back to the remote.
A prepared full clone starts with its one ref, the tags into its history and a broad future-fetch refspec, and names no `origin/HEAD` for a pinned branch; a network full clone starts with every branch and tag, as `git clone` does.
Shallow clones bypass the snapshot cache and report their depth plus guest/attach/detach timings.
See [Git preparation](../../docs/dev/GIT-PREPARATION.md) for the selection, retention and failure contracts.
Explicit `host-source` entries use `GitPreparation.prepareHost`: local branches/tags select an offline pack, with no remote authentication, refresh or fallback.
They reuse the prepared copy and verification path, retain all branches locally, and remove the temporary origin.
Only trusted templates may export host repositories, and sources must have complete history.
Build metadata records canonical source associations for automatic remotes; host-owned cleanup records survive template changes and instance deletion.

A repo with a `depth` never takes the local fast path (it ignores `--depth`): it clones the reference with `--no-local --depth`, then fetches its branch at that depth from the real origin (`shallowFixupCommand`).
From the network it is `--single-branch --depth`, and its refspec stays narrow (#1344).
Full preparation refuses shallow references and uses a standalone snapshot or the remote.
The shallow fixup then drops the host checkout's own branch and origin/HEAD, leaving a network clone's refs.
A repo's `remote:` renames the clone's `origin` and `remotes:` adds others, in the clone's exec before its prime, never fetched and marked `skipFetchAll` (`RepoRemotes`, #343).
A remote naming `{github.login}` is recorded in `/etc/isx/repo-remotes` and filled after every layer's clones from the build's GitHub account (`GuestProvisioning.setLoginRemotes`), and again by `GhSetup.rebakeForAccount`; without a login its URL keeps the placeholder, never another account's fork (design/templates.md "A repo's remotes").
Clones and `prime` commands use captured (non-streamed) exec so parallel output doesn't garble; progress renders via `util/TerminalProgress.java`, the shared animated braille-spinner display also used by `HostRepoRefresh`'s parallel fetch and by `BuildCommand`'s dnf operations.
Each repo's `prime` commands (one, or a list run in turn that stops at the first failure) run in the same worker once that repo's clone finishes **and every raw shallow host reference is detached** (Cloning -> Waiting to prime -> Priming within one progress line).
The shallow path still mounts the host checkout's working tree, so no prime may run next to any raw shallow reference (#765).
A prepared clone detaches its own clean snapshot before priming, while other clean preparations and copies may continue.
Which repos have a reference is decided on the host up front (`planReference`).
Each worker attaches its own just before its clone and detaches it right after (`DeviceMounts`, #826), both under one lock, because a device removal rewrites the whole device map and would drop an attach that landed meanwhile.
A VM has only 8 PCI hotplug slots, so attaches go through `HotplugSlots`: a budget starting at `min(references, 8)` (unbounded for containers), where an attach Incus refuses for want of a slot (`IncusClient.NoHotplugSlotException`) retires a permit for good and waits for another.
Only when the budget would reach zero does the repo clone from the network, with a `RepoReference.skipped` note on its line.
A VM's incus-agent mounts the share some time after the device add returns (#1233), so the reference clone's exec starts with `awaitMount` (`mountpoint -q` under `timeout`, at most `MOUNT_WAIT_SECONDS`, no extra request; skipped where the guest has no `mountpoint`); a share that never appears exits `Container.WAIT_TIMED_OUT` and the repo clones from the network.
Any other host directory a build shares with a running guest goes through `Container.shareHostDirectory`, never a bare `deviceAdd`: closing it unmounts and detaches (design/host-resources.md "Sharing a directory with a running build is one operation").
A disk hot-plugged into a running VM must have a name no longer than `DerivedName.HOTPLUG_DEVICE` allows: Incus hashes a longer virtiofs tag `incus_<name>` past 36 bytes, but asks incus-agent to mount the unhashed one, so the share never appears (#1513).
So `GitRemoteUtils.referenceDeviceName` and the tool download mounts (`dl-*`) build their names with `DerivedName.HOTPLUG_DEVICE.of`; host resources and other devices attached before start are not affected.
An identifier derived from a name isx was given (a device, a file or a directory named after a path, URL or tool) is built by a `DerivedName.Kind` declared for its target, never by folding or dropping characters or by a short hash such as `String.hashCode`, which let two inputs share one (design/derived-names.md).
A derivation whose names existing instances or files already hold keeps its encoding, and says so in that page's inventory.
A failed clone from a reference also says why on its line (`CloneResult.fallbackReason`): no fallback to the network is silent.
The `referencesDetached` latch counts *planned raw shallow* references, each counted down once in a `finally` after its attach is resolved and anything attached is detached.
A failed detach fails the build, before the count-down.
Concurrency is bounded by a semaphore in `prepareOne` held around clone and prime separately, never while waiting (`repoConcurrency()`).
Holding a slot while waiting would deadlock once referenced repos outnumber slots.
Project-local templates get no references (see `.claude/rules/config.md`).
Clone/prime failures are aggregated and abort the build; once any repo fails, workers whose clone finishes afterward skip launching their prime (best-effort fail-fast -- primes already running finish).

# Host Resources

`HostResourceSetup` (`config/HostResourceSetup.java`) handles sharing host files/directories with containers.
Three modes: `readonly` (Incus disk device), `overlay` (overlayfs with container-local writable upper layer), `copy` (baked into template).
Applied before tools during build so caches are available.
Devices are removed from stopped templates and re-attached at branch time from JSON metadata stored in `user.incus-spawn.host-resources`.
Overlay mounts persist across reboots via a systemd service inside the container.
**Attach before start (#828):** every disk device a build needs (host-resource `readonly` mounts and `overlay` lower layers via `attachBuildDevices`, the DNF cache via `attachDnfCache`) is added in the create→start window; `applyForBuild` does only the in-guest half after start.
On a VM a device present at boot gets its own PCIe port, while a hot-plug takes one of only 8 spare slots, which repo references need; and incus-agent mounts boot-time shares before serving any exec, so nothing polls for them.
Do not move a device attach after `start` (a branch attaches its host resources and inbox pre-start too, in its one write, `BranchDevices`).
Mounts can create `/home/agentuser` before `useradd`, which is why user creation uses `AGENT_HOME_OWNERSHIP` rather than `chown -R`.
Because mounts exist from first boot, `readonly`/`overlay` targets under system directories (`FORBIDDEN_MOUNT_ROOTS`) are rejected at build, validation and branch, but not at start (`requireAllowedMountTarget`).
The same check refuses a target that would break out of the overlay boot service's configuration; `resolveContainerPath` must not refuse, since the TUI calls it while drawing any template.
The overlay unit is ordered `After=incus-agent.service` so a VM's lower layers are mounted before it runs.
See design/host-resources.md "Devices are attached before start" and "Mounts may not target system directories".
File-level resources (not directories) fall back to `copy` mode on VMs since disk devices only support directories.

# Download Caching

`DownloadCache` handles host-side download caching with SHA256 verification.
`download()` accepts only `http(s)` and refuses loopback/wildcard/link-local hosts, checking every redirect hop itself (`Redirect.NEVER`).
A 429/500/502/503/504 or a failed or broken connection is retried four times from the original URL, over about four minutes when every attempt times out on connect and about 100s when it fails at once (`RETRY_DELAYS`, or `Retry-After` up to 60s), re-running the host-local check before each attempt; unresolvable names, TLS failures and local write errors are not retried.
A retry after a body broke off resumes it with `Range`/`If-Range` when the `200` had a strong validator and a length, appending only a `206` whose validator, `Content-Range` and length match (`Partial`, through `HttpValidator.strong` and `continues`, shared with the proxy's `CachingDownload`); a `416` or any other `206` starts over from 0 within the same attempt.
`Listener.retrying()` lets `TransferProgress` reset its rate and show the retry; the next `received()` reports the offset it resumes from, which the rate does not count.
A download in progress is `partial/<cache name>` with a `.response` record (URL, validator, length), held under a `HostLock` in `locks/` for its URL, so a later run continues it and a second process waits for the first (`Listener.waitingForAnother`, up to `LOCK_TIMEOUT`) (#2404).
After the wait it reuses the file when its `sha256` matches, or, without one, when another file was put in its place while it waited (file key, last write and size, never a clock).
A cache name is the URL's full SHA-256 in hex plus its last path segment, cut from the start to fit with `.response` in 255 bytes (`cacheFilename`, #2418): no URL can be crafted to share another's file, which the reuse without a checksum relies on.
Cached files under an older isx's names (a 31-bit `hashCode`, `OLD_NAME`) are swept once nobody has written them for an hour.
Only a download with a `sha256` continues another run's file; a resumed file that fails the checksum is fetched once more from byte 0, and never returned.
Each use of the cache sweeps old `download-*.tmp` files and partial files abandoned for a week; see design/host-resources.md "A download survives the process that started it".
A body that delivers no bytes for `bodyIdleTimeout` (about 60 s, re-armed on each chunk) is cancelled as a connection failure, so the retry and resume path takes over and the holder of the URL's lock ends or retries instead of stalling its waiters (#2417).
A download waiting for another reports that one's progress from its partial file and record (`Listener.anotherReceived`), which `TransferProgress` shows as `another isx download: ...`.
`BuildDownloads.plan` lists a build's downloads (base image, a VM's disk image, each unbuilt layer's `ToolSetup.pinnedDownloads`), and `BackgroundDownloads` fetches them ahead, silently, through `DownloadCache.download` (#2411).
A tool that downloads a pinned file through the cache declares it in `pinnedDownloads`, or it is not fetched ahead; see design/host-resources.md "A build's downloads can start ahead of it".
Errors name the failing hop's host.
`file://` goes only through `downloadAllowingLocalFile()`, which only base images use; see design/host-resources.md "Host-side downloads reach only remote hosts".
A `DownloadCache.Listener` observes a download (cache verification, bytes against `Content-Length`, checksum).
Base images pass `BuildProgress.TransferProgress`, which the `runLiveStep` step's detail formats on each frame into percentage, size, rate and time left (`stepProgress(Supplier)`); the ✓ line then gives the size and time, or `cached`.
The Incus import that follows is a separate spinner showing elapsed time.
YAML tool downloads may be exposed as a file via `destination_file`, extracted, or both.
Containers receive files directly and host-extracted archive contents recursively; VMs use temporary read-only mounts and copy locally to avoid slow incus-agent file transfers over vsock.
A container gets a host directory as one tar stream into its GNU tar, or a file at a time without it (design/templates.md "A directory is pushed as one tar stream").
A tool archive's symlinks go in as symlinks: never push one in a way that reads the file it names on the host, which a crafted archive could point at a host file.
This avoids needing curl inside containers, while `extract_in_container` remains available when extraction must happen there.
