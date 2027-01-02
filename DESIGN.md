# isx design

isx (incus-spawn) manages isolated Incus-based development environments.
They are system containers that behave like bare-metal Linux machines, designed for safely running untrusted AI agents and external reproducers in OSS projects.
This page is the index of the maintainer documentation: why isx is built the way it is.
Its mission and design philosophy are in [docs/dev/CHARACTER.md](docs/dev/CHARACTER.md).

## Why not application containers?

**Application containers**, the kind Docker and Podman run by default, isolate a single process with a minimal filesystem, no init system, and restricted networking.
This is ideal for deploying microservices but poor for development environments where you need:

- A real init system (systemd) for services like podman socket, sshd, or dbus
- Full networking: `ping`, `traceroute`, `tcpdump`, DNS resolution that works like a real machine
- Nested containers: running Podman/Docker inside the environment (Testcontainers, CI pipelines)
- Debugging tools: `strace`, `perf`, `gdb` — all require capabilities or sysctls that application containers strip
- GUI applications via Wayland passthrough with GPU acceleration, and audio via PipeWire

Incus **system containers** run a full Linux userspace with their own init, networking stack, and process tree.
They share the host kernel (like application containers) but present as a complete machine rather than a single process.
For stronger isolation, Incus also supports KVM virtual machines with a separate kernel, at the cost of a modest performance overhead.

The tradeoff: system containers are heavier than application containers (~200MB base vs ~5MB Alpine).
This is acceptable for development environments that persist for hours or days, and copy-on-write storage means clones are cheap regardless of base image size.

The choice is what a sandbox *is*: in isx, a branch of a template, as a container by default or a VM.
Other sandboxes for coding agents make it differently, and `docs/SANDBOXES.md`, "isx compared to other sandboxes", says how.

## Goals

- **Secure by default**: isolated environments that prevent untrusted code from accessing host credentials or resources
- **Bare-metal experience**: containers with full init, real networking, working developer tools — developers shouldn't notice they're inside a container
- **Extensible without Java**: image definitions and tool installations defined in YAML; Java only needed for tools requiring programmatic logic
- **Ephemeral and cheap**: copy-on-write clones mean spinning up a new environment costs seconds and minimal disk space
- **Familiar**: CLI patterns inspired by git workflows (branch-name-style naming, auto-detection from cwd)
- **Idempotent setup**: `isx init` can be re-run safely at any time — each step checks whether its work is already done and skips without making changes, never disrupting running containers or reloading services unnecessarily.
  A re-run should not walk through every answer again.
  So a configured credential or MCP setup (#1292) asks one question, and Enter keeps it.
  Init completion is tracked by a versioned sentinel (`~/.config/incus-spawn/.init-complete` containing `INIT_VERSION`).
  When `INIT_VERSION` is bumped (new infrastructure step added), existing installations automatically re-run init on the next command.
  On Linux, init writes sysctl overrides (`/etc/sysctl.d/99-incus-spawn.conf`) to raise per-UID inotify limits (`max_user_instances=8192`, `max_user_watches=524288`), preventing inotify exhaustion when running many containers.
  Files init places under `/etc` are given mode `0644` whatever an earlier release left, so a re-run can read them back to check whether they changed (design/host-files.md "Root-owned host files are renamed into place by root").
  A file it cannot read counts as needing a rewrite, which repairs the `0600` files older releases wrote (#821).
  Init finishes in one run on a fresh Linux host, though its first step adds the user to `incus-admin` and a process gets its groups only at login (#1436).
  When the socket then refuses this process and the group database lists the user, `InitCommand.groupContinuation` runs the same command line again under `sg incus-admin`, marked by `ISX_INIT_CONTINUED`, and exits with its code.
  The probe connects afresh rather than through `IncusClient`, which keeps a failed connect for the rest of the process, so a daemon still starting does not decide Storage & Network's own check.
  The continuation skips the banner and the first step, so the counter reads on, and its closing box says the group needs a new login or `newgrp` elsewhere.
  An inner `sg <primary group>` gives back the primary group the outer one took, so the files init writes stay in the user's group, with `incus-admin` kept as a supplementary one.
  Without `sg`, which Arch-family distros removed, Storage & Network still stops and asks for a new login.
  Talking to the socket through `sudo` was rejected: it needs a relay such as `socat`, which a fresh host may not have.
  Every other command that may reach Incus does the same through `GroupContinuation`, `isx mcp` included, since an agent started before the root script cannot log in again (#2167).
  `completion`, `setup`, `tools` and `validate` never reach Incus, so they run directly, without the check of the socket (`GroupContinuation.SKIP_CONTINUATION`).
  `IncusSpawn.run` asks it before any command runs, so stdin and stdout pass to the continuation untouched.
  On the way to a working socket it costs a `stat` and an `access(2)` per socket path (`IncusClient.socketDenied`); `id` and `sg` run only when the socket refuses this process.
  Init is left to its own continuation, which knows its steps, and `ISX_GROUP_CONTINUED` stops a second one.
  `isx init --plan` (#2073) says what a run would change and who must do each part (nobody, sudo, a secret typed by a person, or a person's approval) without changing anything.
  Each step is described once, its header, work and planner together (`InitCommand.InitStep`), and the plan lists the run's own step lists, so it cannot name a step the run does not take.
  A planner reads what the run's checks read and names the commands the run would run, from the same constants; what only root can read, such as firewall rules where polkit refuses or the btrfs sudoers rule, is reported as not checked rather than guessed, with why and the sudo commands that check it, and the plan never runs sudo (Sanne on #2091).
  The plan serves both a cautious person and an agent driving the install, which must know which steps are its own (#2072).
  A run shows the steps that ask nothing as one block, with no header or hint, and a failing one prints its hint with its error (#2406); `--plan` keeps every hint.
  The steps only an established user can answer (accounts, search paths, code directories, MCP approvals) run alone as `isx init <step>`, and a re-run at a terminal offers them as a menu read from their planners rather than asking each again (#2407).
  This gives up the tour a re-run used to give: a person who wants a step again picks it from the menu.
  The person's preferred agent is one key, `preferred-agent`, set with `isx agent` (#2409); there is no template syntax for it, so a template still names a concrete agent.
  The example template isx writes for it (`ExampleTemplate`) names that agent outright, and is the person's file from then on: isx never writes over it.
  Credential Setup's plan also notes the coding agents already set up on the host (`HostAgentProbe`, #2408), and `isx doctor` lists them as notes: for each agent isx supports, whether it is installed and signed in, the kind of account, its cloud project and region, and the model chosen.
  The probe only reads the agents' files and the environment; it runs no agent, `gh` or `gcloud`, which could refresh a session, and never opens the macOS Keychain.
  It returns no secret: a sign-in is reported by where it was seen, a file or a variable's name, and a model, project or region is kept only when it cannot be a token.
  A file it cannot read or parse makes its agent not found, with no error.
  A first run of init offers the agent it found, and asks the rest of what a first agent needs before any work (design/init.md).
  `isx init --no-sudo` (#2074) turns the plan's sudo changes into one root script for the person and does not run any step as root itself; a process-wide guard (`Privilege`) refuses any command that elevates.
  The script is the plan's `sudo_script`, so what the person reads is what the plan reported, and it records what it ran in `/var/lib/isx/init-applied` for the checks only root could make.
  One script serves a fresh host: the redirect reads the bridge's gateway as the script runs, rather than waiting for a second round trip after Incus exists.
  On UFW the script edits `before.rules` as it runs, since only root can read it ahead: a shell `awk` edit that a test holds to the Java's for every `awk` at hand, with a copy put back if UFW refuses the result.
  Copying the file out for isx to compute the edit was rejected: it would show the person's firewall rules to the user's processes, and take a second round.
  A step that finds root work as it runs, such as the redirect of a bridge the run moved off a VPN's subnet, hands it over as a new script (`InitCommand.WaitingOnPerson`) rather than finishing on a proxy no container reaches; the bridge's old gateway is kept on disk until the script's record shows the redirect moved after it, so a rerun or a newer script cannot lose the move.
  Without a terminal (#2075), flags answer init's questions that are not secrets, and a summary in the plan's fields says what is left and for whom, exiting 76 when it is the person's.
  A secret has no flag, variable or stdin path, so an agent driving the install is never handed one, and the distinct exit is only for a run that asked for the summary, so `isx init </dev/null` keeps exiting 0.
  An `ANTHROPIC_API_KEY` in the environment is still offered only in the interactive Claude step; a run without a terminal reads no credential from anywhere.
  The Template Search Paths step uses `gh` to auto-detect the user's GitHub identity and offer to fork/clone `incus-spawn-templates` — every failure path (no gh, no auth, API error) degrades gracefully to the existing manual flow

## Where the design lives

Each area has its own page under [`design/`](design/), listed below with its sections.
A citation names the page and a heading or a bold lead-in, such as design/proxy.md "Host routes".
Measurements, with the conditions they were taken under, are in [docs/dev/PERFORMANCE-NOTES.md](docs/dev/PERFORMANCE-NOTES.md).

- [Modules and native images](design/native-image.md)
  - Module Structure
  - Every install channel ships both binaries
  - Native image CPU baseline
  - aarch64: `+aes`
  - Why the CLI takes the same flag
  - Profile-guided optimization
  - Proxy garbage collector per platform
  - The minimum macOS is set by the build
  - Intel Macs are not shipped
  - One GraalVM line
  - The install script verifies its downloads
  - Build-time initialization must not capture host paths
  - Java deserialization is not compiled in
  - Regular expressions are compiled once
  - Socket wakeups come from platform threads
  - Log records never look up the host name
  - The user's locale does not change what isx writes
  - jjq rather than Jackson
  - Considered and deferred
- [Host setup: the first run of `isx init`](design/init.md)
  - The first run asks first, then works (#2412)
  - Skipping the agent's credential
  - A GitHub account in the first run
  - The first run's words (#2528)
  - The continuation under `sg` asks nothing
  - The full walk
  - Nothing is taken from experienced users
  - A reset keeps what a person wrote (#2666)
  - Incus gets virtiofsd on a host that can run VMs (#3480)
  - VS Code on WSL
- [Templates, tools and builds](design/templates.md)
  - Template Image Hierarchy
  - A schema for editors
  - Tool System
  - Tools declare the memory they need
  - A directory is pushed as one tar stream
  - A tool archive is unpacked on the host within limits
  - YAML tools vs a full plugin system (Packer, Ansible, etc.)
  - Hardcoded built-in tool list vs classpath scanning
  - Host Repo Refresh
  - A repo's remotes
  - Build Flow
  - Guest flushes in a template build
  - A container's root is mounted `noatime`
  - A template with no definition here is never rebuilt
  - Agent Context File
  - Which base image an instance runs
  - Fedora-specific
  - Workshop staging, destination policy and overlay validation
  - Reviewing a workshop session on the host
  - Launching a workshop
  - The workshop in the TUI
  - What the workshop server lets an agent read and stage
  - Custom tools in the workshop
  - Verifying builds in a nested isx
- [Instances: branching, configuration and lifecycle](design/instances.md)
  - Container Model
  - System containers vs application containers
  - Container vs VM Trade-off
  - No capability dropping (`lxc.cap.drop =`)
  - Branching
  - Why a branch is configured in one write
  - Why nothing is pushed into an instance just before it starts
  - The interactive path ends where a person can type
  - Resource Limits (Adaptive)
  - Container Configuration
  - Filesystem Isolation
  - SSH Key Management
  - Remote IDE Access
  - GUI and Audio Passthrough
  - Metadata Tracking
  - Lifecycle locking
  - Stopping at once: `isx stop --force`
  - Running one command: `isx exec`
- [Terminal output and the TUI](design/terminal.md)
  - Terminal Output Visual Language
  - Reports
  - One layout for a question with several choices
  - Output for scripts: `--format=table|plain|json`
  - Shell completion asks the running binary
  - Keeping a long-lived TUI current
  - Warnings while the TUI owns the terminal
  - The main screen's tabs
  - Terminals the TUI cannot assume
  - The overview of what each instance did
  - Interface text has rules of its own
  - Interactive shell resize and status bar rendering
- [The TUI's visual language](design/visual-language.md)
  - What the rules are for
  - Colour
  - Text
  - Glyphs
  - Layout
  - Motion
  - Trying a change
  - Adding to the TUI
- [Network](design/network.md)
  - Network Modes
  - The bridge's subnet stays off the host's routes
  - DNS: static resolv.conf + bridge dnsmasq
- [The MITM TLS proxy](design/proxy.md)
  - Credential isolation via MITM TLS proxy
  - Auth & Security: MITM TLS Proxy
  - Credential Isolation
  - The proxy holds no configuration of its own
  - A tool's domains can come from config.yaml (#1419)
  - How many connections one host may have
  - What may hold a shared worker (#3644)
  - Upstream rate limits are counted per domain (#2303)
  - The event log (#2241)
  - The socket transport: epoll on Linux
  - Host routes
  - A cache that confirms every serve (#2518)
  - Exposed host ports
  - The host's Tailscale
  - The Rex bridge over Tailscale
  - Each instance's Tailscale URL is shown from what the bridge publishes
  - A throttled answer reaches the client as upstream sent it (#2309)
  - Vertex AI: container in Vertex mode vs standard mode
- [Credential accounts and proofs](design/accounts.md)
  - Credential accounts
  - A GitHub Enterprise Server is a namespace of its own (#2835)
  - A Git identity no account supplies (#2410)
  - An account a tool cannot use is warned about, never refused (#3211)
  - The help assistant (`isx ask`)
- [Host resources](design/host-resources.md)
  - Host Resources
- [Host processes](design/host-processes.md)
  - Host processes go through Subprocess
  - Guest commands take a time limit too
  - isx's own HTTP requests limit the wait for the body
  - A guest command Incus could not attach is run again
  - A guest file isx wrote is found by its absolute path
- [Host files](design/host-files.md)
  - Host files go through HostFile
  - Saving config.yaml keeps what changed meanwhile
  - A delete says why the path is isx's
- [Identifiers derived from names](design/derived-names.md)
  - One encoding that cannot collide
  - File names on a case-insensitive disk
  - Names isx fixes and names a person gives
  - Where isx derives an identifier, and which can collide
- [Storage and copy-on-write](design/storage.md)
  - Storage and COW
- [Git: clones, remotes and the remote helper](design/git.md)
  - Repo Cloning and Reference Optimization
  - Clone selection and future fetches
  - Git Remote Helper
  - Git remote helper: bash + Java split
  - Auto-remote: stateless cleanup vs state tracking
  - Auto-remote: opt-in via configuration
  - Auto-remote: none for a workshop instance
  - Auto-remote: added while the branch starts
- [MCP and external orchestrators](design/mcp.md)
  - MCP server: delegating work to isx instances
  - Agents driving isx over MCP
  - External orchestrators: owners, start, stop and destroy
  - Tools declare MCP servers for every agent
  - Considered and deferred
- [macOS, the appliance and VMs](design/macos-and-vms.md)
  - Incus Daemon Connection
  - macOS vsock robustness
  - Where the vsock leak comes from
  - The launcher's relay
  - The launcher's machine
  - The VM's memory
  - The macOS VM outlives whatever started it
  - A running launcher outlives an upgrade
  - VM Appliance
  - The VM image's boot chain (#1255)
  - The VM base image's own kernel (#1255)
  - A VM's hostname is set at each start (#2334)
  - Considered and deferred
- [Testing](design/testing.md)
  - What earns a test
  - Guest scripts see only the test's own processes
  - Waiting for another thread or process
  - Reading a response's body where it arrives
  - A test moves the clock instead of waiting it out
  - Site previews: built without secrets, deployed without PR code
  - The Mac Mini runs the trusted macOS jobs
  - A fresh isx instance runs unit-tests for trusted code
  - CI runs the jobs a change can affect
- [Doctor, support bundles and secret scanning](design/doctor.md)
  - Doctor: a finding that is neither healthy nor broken
  - Doctor and build remediations act through isx, never name an `incus` command
  - The host's write tuning is offered, never applied unasked
  - Doctor reads the host's Tailscale, and only reads it
  - Support bundles: redaction by construction
  - `isx doctor --explain`: the bundle, read by AI Help
  - Secret Scanning in CI
- [The upstream watch](design/upstream.md)
  - The model: a manifest, an engine, two workflows and a merge gate
  - The items
  - The github-asset source type
  - The antigravity source type
  - The signed-file source type
  - The rpm-repo source type
  - The apt-repo source type
  - The github-action source type
  - COPR is published without its client
  - The maven-central source type
  - The model-deprecations source type
  - The git-main-paths source type
  - Sibling repositories
  - The review class
  - Threat model
  - Why not Sanne's own token
  - Why not approving from Actions
  - Why not GitHub auto-merge
  - Why not Dependabot
  - Why not one engine copy per repo
  - What is never done
