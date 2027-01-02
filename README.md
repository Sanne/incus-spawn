# isx

**A safe sandbox for your AI coding agents.**
[isx.run](https://isx.run) is the website, with the full documentation.

An AI agent in your terminal can read your API keys, your GitHub token, your `~/.ssh` and every repo you have checked out.
Your IDE and build tools execute anything the agent writes.

isx is a safe sandbox for them: it gives each agent what you would give a new teammate.

- **A real machine of its own.**
  Each agent gets a full Linux machine: its own filesystem, init system, networking and process tree.
  It can `dnf install`, run Docker Compose, use `strace` and nested containers, because it is a real system, not an app container.
  One flag gives the agent a hardware-isolated KVM virtual machine instead, when you want the strongest isolation.
- **Zero credential exposure.**
  isx never puts an API key or token into the machine.
  A proxy on your host adds them to the agent's requests as the requests leave the machine, so `claude`, `codex`, `pi`, `gh`, `git` and `curl` work unmodified inside it.
  See [Credential Isolation](#credential-isolation).
- **Instant branches.**
  Branch a prepared template like you'd branch a repo: an instant copy-on-write clone.
  Use it, throw it away, branch again from a clean state.
- **Full autonomy, no supervision.**
  Each agent runs without permission prompts, and commits under the identity you assign it.
  It has no credentials to leak, and what it runs, installs or deletes is in its own machine, which you can throw away.

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="site/img/isx-arch-diagram-dark.webp">
  <source media="(prefers-color-scheme: light)" srcset="site/img/isx-arch-diagram-light.webp">
  <img alt="How isx fits together: on your computer, a template branches into a machine for each agent, and their requests reach the internet through the isx proxy, which holds the real credentials" src="site/img/isx-arch-diagram-dark.webp" width="2720" height="1530">
</picture>

Each agent works in its own machine and asks for no approval, so you can run many side by side and build automations that run with nobody watching.
isx runs on Linux (including WSL) and macOS, on your own devices, with no cloud service to sign up for, and your repositories and credentials stay there.

Agents are the main use, not the only one.
The same disposable machines are ideal for triaging untrusted patches, reproducing bug reports and testing on a clean system.

Built with [Quarkus](https://quarkus.io/) and [Tamboui](https://tamboui.dev/), powered by [Incus](https://linuxcontainers.org/incus/) system containers.
Written in Java, compiled to native binaries with [GraalVM](https://www.graalvm.org/).
isx was formerly known as incus-spawn.

## Quick Start

Requires Linux, or macOS 15 (Sequoia) or later ([Installation](#installation)); `isx init` sets up the rest, or [your coding agent can do it all for you](docs/AGENT-INSTALL.md).

<!-- tabs:os -->

#### macOS

```shell
brew install Sanne/tap/incus-spawn
```

#### Fedora / RHEL

```shell
sudo dnf install -y 'dnf5-command(copr)'   # on RHEL 9: 'dnf-command(copr)'
sudo dnf copr enable sanne/incus-spawn
sudo dnf install incus-spawn
```

#### Ubuntu / Debian

```shell
curl -fsSL https://sanne.github.io/isx-apt-releases/public.gpg | sudo gpg --yes --dearmor -o /usr/share/keyrings/incus-spawn.gpg
sudo rm -f /etc/apt/sources.list.d/incus-spawn.list
curl -fsSL https://sanne.github.io/isx-apt-releases/incus-spawn.sources | sudo tee /etc/apt/sources.list.d/incus-spawn.sources >/dev/null
sudo apt update && sudo apt install incus-spawn
```

#### Other Linux

```shell
curl -fsSL https://isx.run | sh
```

#### JBang

```shell
jbang app install isx@Sanne/incus-spawn
jbang app install isx-proxy@Sanne/incus-spawn
```

<!-- tabs:end -->

The package is called `incus-spawn`, and it installs the `isx` command.

```shell
# Set up the host, ending with a first agent
isx init
```

`isx init` asks which coding agent you use, then its account and a GitHub account, each of which you may skip.
It then sets up the host, builds a template for your agent and offers to open it.
On a fresh Linux host, it adds you to the `incus-admin` group, which other terminals get at your next login or with `newgrp incus-admin`.

A template is a machine image you build once: an OS, tools and repos.
For Claude Code, init writes this one to `~/.config/incus-spawn/images/tpl-agent.yaml`, and it is yours to edit:

```yaml
name: tpl-agent
description: Claude Code on a minimal Fedora machine
parent: tpl-minimal
tools:
  - claude
default-action: claude
```
When you give init a GitHub account, it also lists `gh` after the agent, so the machine gets that account's access to GitHub and commits under its name.
```shell
# Branch it: an instant copy-on-write machine of its own, with Claude Code open inside
isx branch my-first --from tpl-agent

# Rebuild it after you edit it
isx build tpl-agent

# The interactive TUI: your templates and branches
isx
```

Claude Code signs in with the Claude credential you set up in `isx init`; `isx account add claude` adds one later.
Claude Code never sees the credential: the proxy adds the credential to each request after the request leaves the instance.
If you declined the services with `--no-service`, start them before building: `isx proxy start` on Linux, `isx vm start && isx proxy start` on macOS.

For another agent, replace `claude` with `codex`, `pi`, `opencode`, `gemini-cli`, `antigravity`, `bob` or `copilot`; see [Agents](#agents).
Pi and opencode use your Claude credential too, unless their `provider` names another API ([Pi](docs/AGENTS.md#pi-coding-agent), [opencode](docs/AGENTS.md#opencode)).
To give the agent a project, add `repos:` ([Declarative Repos](docs/TEMPLATES.md#declarative-repos)).
Its commits come back to your host with `git fetch` ([Git Remotes](#git-remotes)).

## Credential Isolation

The agent must be free to act, so its instance cannot hold anything worth stealing.
isx never puts an API key or token into an instance.
Instead, a proxy on your host (`isx proxy`) adds the real credentials to the agent's requests as the requests leave the instance, so `curl`, `git`, `gh`, `claude`, `codex` and `pi` work unmodified inside it.

How it works:

- The instance's DNS resolves the intercepted domains to the proxy, and the instance trusts the proxy's certificate authority (CA), so the traffic reaches the proxy without any setting in the tool.
- The proxy replaces the placeholder credential that the tool sent with the real credential and forwards the request upstream over TLS.
- Inside the instance, a tool sees only a placeholder such as `sk-ant-placeholder`.
  The placeholder satisfies the tool's local checks, and no service accepts it as a credential.
- Nothing inside the instance yields a real credential: no API, no endpoint, no variable, no file.

What the proxy can sign in as:

| Credential | Who uses it in the instance | What you give `isx init` |
|------------|-----------------------------|--------------------------|
| Anthropic API key | Claude Code (`claude`), Pi (`pi`), opencode (`opencode`) | the key |
| Claude Pro or Max | Claude Code (`claude`), Pi (`pi`), opencode (`opencode`) | the token from `claude setup-token`; the proxy adds the OAuth bearer token. For Pi and opencode an API key is the safer choice: [Anthropic may refuse a subscription there](docs/AGENTS.md#using-a-claude-subscription) |
| Vertex AI | Claude Code (`claude`), Pi (`pi`), opencode (`opencode`) | your project and region; the proxy translates each request and signs it with the host's GCP credentials, which never enter the instance |
| OpenAI API key | Codex CLI (`codex`), Pi (`pi`), opencode (`opencode`) | the key |
| Gemini API key, or a Google account for Antigravity CLI | Gemini CLI (`gemini-cli`), Antigravity CLI (`antigravity`), Pi (`pi`), opencode (`opencode`) | the key, or the session of a sign-in made from an instance |
| IBM API key | Bob Shell (`bob`) | the key |
| GitHub token | `gh`, `git`, GitHub Copilot CLI (`copilot`); for [GitHub Enterprise Server](docs/GITHUB.md#github-enterprise-server), `gh-enterprise` | the token; for GitHub Enterprise Server, your server's address too |
| Atlassian API token | `atlassian-mcp`, for Jira and Confluence through Atlassian's MCP server; `atlassian-jira`, for the [Jira REST API](docs/TOOLS.md#jira-rest-api) of Jira Cloud sites | for `atlassian-mcp`, your account email and a [scoped personal token](docs/TOOLS.md#atlassian-mcp); for `atlassian-jira`, each site's address, your account email and an API token without scopes |
| TypeSafe API key | the `typesafe` tool, for programs that call TypeSafe's API | the key |
| A service of your own | whatever your tool YAML installs | its credential, declared in the YAML's `proxy:` block ([Proxy Credentials](docs/TOOLS.md#proxy-credentials)) |

A credential can have several accounts, for example a personal and a client Claude subscription, or two GitHub identities.
Each template or instance chooses which account it uses: see [Credential accounts](docs/CONFIGURATION.md#credential-accounts).
Git must use HTTPS URLs, not SSH; `gh` defaults to HTTPS.

The proxy must be running for every instance that has a network.
`isx init` installs it as a service, systemd on Linux and launchd on macOS, or you run `isx proxy start` in a terminal of its own.
isx checks that the proxy is reachable and compatible before a build, a branch or a shell.

The proxy also caches container image layers and build artifacts on the host, so the same dependency is never downloaded twice, and the registries see fewer requests from your address ([Caching](docs/CONFIGURATION.md#caching)).

### Credentials reach the login environment

Each start replaces the placeholders with proof tokens unique to the instance and the credential, such as `gho_isx_…` in `GH_TOKEN`, exported by the login profile.
The proxy adds an instance's credentials only to requests carrying its proof token.
The tokens stay the same across stops, starts and reboots, so a nested service you configured with one keeps working.

Only what runs in the instance's login environment receives the proof tokens, so a nested container gets none unless you pass one in.
Plain Git is the exception: for its HTTPS requests to `github.com`, or to the server a GitHub Enterprise Server account names, a credential helper isx installs presents the proof token even outside a login shell.

[Credential proofs](docs/CREDENTIAL-PROOFS.md) says how to share or revoke proof tokens, and what to do after an upgrade.

### Git Configuration

With a GitHub token configured, every instance gets a ready-made `.gitconfig`: your GitHub name and email, the private `@users.noreply.github.com` address when there is one, and sensible defaults.

- **A dedicated agent account** (recommended): give `isx init` the token of a separate GitHub account, so the agent's commits and PRs are clearly its own.
- **Your personal account**: use your own token.
  To use your aliases and settings in the instance, mount `~/.gitconfig` as a [host resource](docs/TEMPLATES.md#host-resources); the mounted file takes precedence over the generated config.

Commit signing is not supported inside an instance yet ([#271](https://github.com/Sanne/incus-spawn/issues/271)).
To sign, fetch the changes to your host through [git remotes](#git-remotes) and rebase there.

## Branching

A branch is an instance made from a template, the way `git branch` makes a branch from a commit: an instant copy-on-write clone.
It has its own filesystem, and nothing it changes reaches the template or another branch.

The storage backend (btrfs, zfs or lvm) shares the unchanged data, so a branch uses disk space only for what it changes.
`isx init` creates a btrfs storage pool if there is none.

```
tpl-agent  (stopped template, ~2GB)
  ├── fix-nasty-bug     (running, uses ~50MB extra)
  ├── review-pr-423     (running, uses ~30MB extra)
  └── experiment        (stopped, uses ~10MB extra)
```

Install packages, break things, and destroy the branch when done.
Sudo works without a password, and the shell sets the terminal title to `isx:<name>`, so you always know which instance you are in.

What a branch can have, each on request:

- GUI and audio passthrough: Wayland and PipeWire with GPU acceleration, Linux only.
- Restricted networking: see [Network Modes](#network-modes).
- An inbox: a read-only mount of a host directory, to give files to the instance.
- Other [credential accounts](docs/CONFIGURATION.md#credential-accounts) than its template's.
- Resource limits for CPU, memory and disk, detected from the host and overridable.

The TUI (`isx` with no arguments) is a Midnight Commander-style view of your templates and branches.
It has dialogs for branching, renaming and building, F3 for an instance's details and F9 for tool actions.

Without function keys, press the digit instead: 1 to 0 stand for F1 to F10, and Alt with a digit stands for Shift with that function key.
On macOS, Alt is Option once the terminal sends Option as Meta.

A storage gauge and per-row disk usage show what is filling the pool.
Sizes are approximate (`~`): the base template carries the shared base image, and each branch only its own data.
Press C to reclaim space, or on macOS grow the disk with `isx vm resize <size>`.

Templates pre-install your baseline tools and repos.
Integrations are installed through the same tool system: VS Code Remote, JetBrains Gateway and agent skills.

### Network Modes

Each branch runs in one of three network modes:

| Mode | Flag | What it means |
|------|------|---------------|
| Full internet | *(default)* | Unrestricted access through NAT, signed in through the proxy |
| Proxy only | `--proxy-only` | Outbound traffic reaches only the proxy; the host enforces the restriction, so root in the instance cannot remove it |
| Airgapped | `--airgap` | No network device at all, and no `pci` or `usb` passthrough |

### Git Remotes

An instance is isolated, but the work done in it has to reach your host.
isx speaks git's remote helper protocol, so plain `git fetch`, `git push` and `git pull` work between a host repo and a repo in an instance:

```shell
# Inside the instance, the agent makes some commits...
# Back on the host:
git fetch fix-auth
git diff main..fix-auth/main    # review exactly what it did
git cherry-pick fix-auth/main   # take what you like
```

This is the intended review workflow: the code you review is the code you take, whatever the agent does afterwards.
You act on fetched commits, which git identifies by a hash of their content, never on a live directory the agent can still change.
The [FAQ](docs/FAQ.md#why-cant-i-mount-a-host-directory-read-write-to-follow-agent-work-in-my-ide) says why there is deliberately no read-write project mount.

#### isx:// URLs

The remote uses the `isx://` URL scheme, where `~` expands to `/home/agentuser`:

```shell
git remote add fix-auth isx://fix-auth/~/quarkus
git fetch fix-auth
git diff main..fix-auth/main
```

An absolute path inside the instance follows a double slash, as in `isx://fix-auth//home/agentuser/quarkus`.
The instance must be running for git operations to work.

#### Automatic remotes

With `host-paths` in `~/.config/incus-spawn/config.yaml`, isx manages the remotes for you:

```yaml
# Base directories where your repos live on the host
# Subdirectories are scanned recursively (up to 4 levels deep),
# so ~/projects finds ~/projects/java/my-repo, ~/projects/go/another-repo, etc.
# If a repo name appears in multiple locations, the checkout whose remote matches is used;
# add an explicit repo-paths entry when more than one matches
host-paths:
  - ~/projects

# Explicit overrides for repos in non-standard locations or to resolve ambiguity
repo-paths:
  quarkus: ~/work/quarkus
  hibernate: /opt/hibernate
```

`isx branch` adds a remote named after the instance to each host repo that matches one in the instance.
SSH and HTTPS URLs of the same repo count as the same.
`isx destroy` removes the remote again.
An instance made by `isx workshop` gets no remote.

## Templates

A template is a machine image you prepare once, in YAML: an OS, packages, tools and repositories.
Templates inherit from one another, and building one builds any missing parent first:

```yaml
name: tpl-maven
description: JDK + Maven
parent: tpl-minimal
packages:
  - java-25-openjdk-devel
tools:
  - maven-3
```

`tpl-minimal`, on a Fedora base, is built in.
Your own templates go in `~/.config/incus-spawn/images/`, or a project's `.incus-spawn/images/`.
`isx templates new <name>` opens a skeleton listing every field, and `isx templates edit <name>` validates what you save.

```shell
isx build tpl-maven                  # builds missing parents first
isx build --out-of-sync              # rebuilds what changed since it was built
```

[Templates](docs/TEMPLATES.md) lists every field: repositories cloned at build time, the working directory and default action, host resources, base image updates and VM templates.

## Agents

An agent is a tool in a template's `tools:` list, set up for unattended work.
It signs in through the proxy with an account you configured in `isx init`, whose menu lists each credential under the tool that owns it, so Pi, opencode, Antigravity CLI and Copilot have no entry of their own:

| Agent | Tool | Signs in with |
|-------|------|---------------|
| Claude Code | `claude` | an Anthropic API key, Claude Pro/Max, or Vertex AI |
| Codex CLI | `codex` | an OpenAI API key, or a ChatGPT plan ([experimental](docs/AGENTS.md#a-chatgpt-plan-experimental)) |
| Pi | `pi` | Claude's credentials, the OpenAI key or the Gemini key |
| opencode | `opencode` | Claude's credentials, the OpenAI key or the Gemini key |
| Gemini CLI | `gemini-cli` | a Gemini API key |
| Antigravity CLI | `antigravity` | the Gemini API key, or a Google account |
| Bob Shell | `bob` | an IBM API key |
| GitHub Copilot CLI | `copilot` | the GitHub token `gh` uses |

[Agents](docs/AGENTS.md) has each agent's parameters (model, reasoning effort, provider), agent skills, and the notes isx writes for an agent about its instance.

## Tools

Templates are made of tools.
`docker`, `gh`, `herdr`, `maven-3`, `orca`, `podman`, `rex`, `sshd`, the VS Code and IntelliJ remote backends, `tmux` and `zmx` [ship with isx](docs/TOOLS.md); `isx tools list -v` lists them all.
Your own tools are YAML files in `~/.config/incus-spawn/tools/` or a project's `.incus-spawn/tools/`: packages, commands, environment variables, TUI actions, and credentials the proxy adds for a service of yours.

## Delegating over MCP

An agent on your host, such as Claude Code, can control isx through `isx mcp`: branch instances from templates you approved, run builds and tests in them, and give whole tasks to a coding agent inside an instance.
`isx mcp` is off by default, because it gives an agent that control; `isx init` offers to set it up.

[Delegating from an agent on your host](docs/MCP.md) says what such an agent can and cannot do, and how to run the coordinating agent in an instance of its own, branched with `isx branch --mcp-client`.
[Driving `isx mcp` from a program](docs/MCP-PROTOCOL.md) is the reference for a program of your own that controls `isx mcp`.

## Configuration

`isx init` writes your settings and credentials to `~/.config/incus-spawn/config.yaml`; your own templates and tools go beside it, in `images/` and `tools/`.
A credential can have several accounts, for example a personal and a client Claude subscription, and each template or instance chooses which account it uses.
[Configuration](docs/CONFIGURATION.md) covers the files, credential accounts and the download caches.

## Installation

isx runs on Linux, on macOS 15 (Sequoia) or later, and on Windows inside WSL 2.
On Windows, use Fedora 45 or Ubuntu 26.04 in WSL; [Does isx run on Windows?](docs/FAQ.md#does-isx-run-on-windows) says what works differently there.

**Linux**: `isx init` installs [Incus](https://linuxcontainers.org/incus/) with your package manager.
It also installs and enables firewalld when the host has neither firewalld nor UFW, since the proxy's redirect needs a firewall.

**macOS**: `isx init` provisions a lightweight Linux VM, which isx's own launcher, `isx-vm`, runs when needed.
`isx vm start|stop|restart|status|resize|reset|console|check-version` manages the VM, and [its reference](docs/CLI.md#when-the-vm-stops-answering) says what to do when the VM stops answering.
Apple Silicon is supported, and Intel Macs are not: v0.4.2 and v0.5.0-dev.2 were the last releases built for them.

On macOS isx runs containers only.
These are Linux-only:

- VM instances (`type: vm`, `--type vm`) and KVM passthrough (`--kvm`, `type: kvm`).
  isx refuses them on macOS before it creates anything, and branches a `type: kvm` template without KVM.
- GUI and audio passthrough (Wayland and PipeWire).
- The `overlay` mode for host resources: use `readonly` or `copy` instead.

**Behind TLS inspection** (a corporate proxy that re-signs HTTPS), isx trusts the host's CA store for its own downloads and for the proxy's upstream connections.

- On Linux that is the system bundle: `/etc/pki/ca-trust`, `/etc/ssl/certs`.
- On macOS it is `/etc/ssl/cert.pem` plus every certificate an administrator or MDM trusts for SSL in the System keychain, which is where inspection agents install their CA.
  A certificate an administrator denied there, or you marked "Never Trust" in your login keychain, is not trusted from any source, and neither is a chain holding it or a cross-signed copy.
- A CA trusted only in your login keychain is not used, because isx leaves the choice of which CAs to trust to an administrator.
  Trust it system-wide, then restart the proxy:

```shell
sudo security add-trusted-cert -d -r trustRoot -k /Library/Keychains/System.keychain ca.pem
isx proxy restart
```

`isx doctor` lists the Keychain CAs isx trusts.

| Installed with ([Quick Start](#quick-start)) | Update with |
|----------------|-------------|
| Homebrew | `brew upgrade incus-spawn` |
| DNF: Fedora 43 and later, RHEL 9 and 10, CentOS Stream 9, AlmaLinux 9, Rocky Linux 9 (via EPEL) | `sudo dnf upgrade` |
| APT | `sudo apt upgrade` |
| `curl -fsSL https://isx.run \| sh` | the same command again |
| JBang | both `jbang app install` commands again |

The `curl` script installs the `isx` and `isx-proxy` native binaries to `~/.local/bin` (set `INSTALL_DIR` to change it), with no JVM needed, and only once every download matches the release's `SHA256SUMS`.
JBang installs need both commands, and `jbang` must stay on your PATH.
On a Mac, a JBang install also needs the VM's launcher: see [the FAQ](docs/FAQ.md#how-do-i-install-isx-vm-with-jbang-on-a-mac).

A source build (`./install.sh` in a checkout) does not change a Homebrew install, since other accounts may use it, so whichever `isx` comes first on your PATH is the one you and your proxy service run.

To uninstall, run `uninstall.sh`:

- It keeps your configuration in `~/.config/incus-spawn/` and the caches in `~/.cache/incus-spawn/` unless you pass `--purge`, which still keeps a Git checkout in the configuration directory.
- On macOS it keeps the VM's data disk, with every instance and template, unless you pass `--delete-instances`.
- `--binaries-only` removes only the binaries, to switch install channel, for example from a source build to Homebrew.

## CLI

| Command | Description |
|---------|-------------|
| [`isx`](docs/CLI.md#isx) | Launch the interactive TUI |
| [`isx init`](docs/CLI.md#isx-init) | Set up isx on the host, or check and repair the setup |
| [`isx setup`](docs/CLI.md#isx-setup) | Choose the VS Code profile for opening instances |
| [`isx build`](docs/CLI.md#isx-build) | Build or rebuild templates |
| [`isx branch`](docs/CLI.md#isx-branch) | Create a CoW clone from a template or instance |
| [`isx shell`](docs/CLI.md#isx-shell) | Open a shell in an instance |
| [`isx start`](docs/CLI.md#isx-start) | Start an instance without opening a shell |
| [`isx stop`](docs/CLI.md#isx-stop) | Stop a running instance |
| [`isx exec`](docs/CLI.md#isx-exec) | Run a command in a running instance and wait for it |
| [`isx purpose`](docs/CLI.md#isx-purpose) | Show or change what an instance is for |
| [`isx run`](docs/CLI.md#isx-run) | Run an action on an instance |
| [`isx destroy`](docs/CLI.md#isx-destroy) | Destroy an instance |
| [`isx list`](docs/CLI.md#isx-list) | List instances, for people or for scripts |
| [`isx overview`](docs/CLI.md#isx-overview) | Show what was done in each instance |
| [`isx update-base`](docs/CLI.md#isx-update-base) | Check for and install base image updates |
| [`isx update-all`](docs/CLI.md#isx-update-all) | Update packages and repos in all templates |
| [`isx templates`](docs/CLI.md#isx-templates) | Manage template definitions |
| [`isx tools`](docs/CLI.md#isx-tools) | List, inspect and create tool definitions |
| [`isx validate`](docs/CLI.md#isx-validate) | Check a template, tool, config or mcp file the way isx reads it |
| [`isx workshop`](docs/CLI.md#isx-workshop) | Write a template with your coding agent in an instance, and review what it proposes |
| [`isx account`](docs/CLI.md#isx-account) | Add, remove or rename credentials, and show or change the accounts an instance uses |
| [`isx agent`](docs/CLI.md#isx-agent) | Show or set your preferred coding agent |
| [`isx project`](docs/CLI.md#isx-project) | Manage project templates |
| [`isx proxy`](docs/CLI.md#isx-proxy) | Manage the isx proxy, which adds your credentials to requests leaving an instance |
| [`isx doctor`](docs/CLI.md#isx-doctor) | Run health checks and offer to fix problems |
| [`isx clean`](docs/CLI.md#isx-clean) | Remove cached data, state, or configuration |
| [`isx reset`](docs/CLI.md#isx-reset) | Reset to a clean slate |
| [`isx vm`](docs/CLI.md#isx-vm) | Manage the VM appliance (macOS only) |
| [`isx ask`](docs/CLI.md#isx-ask) | Ask an AI model any question about isx |
| [`isx mcp`](docs/CLI.md#isx-mcp) | Serve isx to a local agent over MCP |
| [`isx completion`](docs/CLI.md#isx-completion) | Print the shell completion script for bash, zsh, fish or PowerShell |

Scripts read `--format=plain` or `--format=json`, which stay stable: see [Scripting isx](docs/CLI.md#scripting-isx).

## Further reading

- [FAQ](docs/FAQ.md): URL clicks in Codex, the clipboard, and why there is no read-write project mount.
- [isx compared to other sandboxes](docs/SANDBOXES.md): why an isx instance is a whole machine, and how nono, Claude Code's sandbox runtime, NVIDIA OpenShell, dev containers, Docker Sandboxes and a VM you manage compare with it.
- [What differs from a stock Fedora install](docs/FEDORA.md): the few deliberate deviations, mostly so that every runtime trusts the proxy's CA.
- [Vision](docs/VISION.md): where isx is going, from a container manager to mission control for parallel coding agents.
- [DESIGN.md](DESIGN.md): the architecture and why each choice was made.
