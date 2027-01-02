# CLI reference

Every isx command, with what `--help` does not say.
`isx <command> --help` lists all of a command's options.
[Scripting isx](#scripting-isx) covers the `plain` and `json` output formats, the fields each query command prints and the exit codes.

## `isx`

Launch the interactive TUI.
When the TUI cannot open, as when stdout is not a terminal, it prints the instance table instead.

```shell
isx
isx --version [--format=table|plain|json]
```

`isx --version` prints the version, the commit it was built from, the Incus client and server, and the runtime.
At a terminal it shows the logo beside them.
A script reads `--format=plain` or `--format=json`, whose fields are in [Scripting isx](#isx---version-fields).

## `isx setup`

Choose the profile isx uses to [open instances in VS Code](TOOLS.md#vs-code-remote-ssh).
Run it again to switch profiles.

## `isx init`

Set up isx on the host, or check and repair the setup.
It installs Incus, its network and firewall rules, the proxy, and your credentials and their [accounts](CONFIGURATION.md#credential-accounts).
Running it again is safe: it checks each step and repairs what is missing.

```shell
isx init [--all] [--no-sudo] [--search-path=<dir>,...] [--code-dir=<dir>,...] [--fork-templates] [--service | --no-service] [--git-identity-from-host] [--format=table|plain|json]
isx init --plan [--format=table|plain|json]
```

### The first run

The first run at a terminal ends with a built template for your agent, and asks only what that needs.
It asks its questions first, so the long work then runs while nobody has to watch:

1. Which coding agent you prefer.
   One found on this host is chosen by Enter, and "None for now" is a choice too.
2. The account that agent uses, which you may skip.
3. As which GitHub account the agent acts: one of its own, your own, or none for now.
4. With no GitHub account, whether the agent may commit under your own Git name and email.
   Enter is No.
5. On a Mac, how much of its memory the VM that runs your instances may use.
   Enter accepts the size shown.
6. On Linux, your sudo password.

Before the first question, the welcome says how to be asked [every step](#every-step) instead.

The downloads start before the first question.
Init then sets up the host and installs the services.
It writes `~/.config/incus-spawn/images/tpl-agent.yaml` for your agent, and builds it.
With no agent it writes nothing and builds `tpl-minimal`.

At the end it asks whether to run the command that opens your first agent.
After a skipped account it does not ask, and the closing message says how to add one.
It also names `isx init`, whose menu lists the steps it left for later.

A Claude Code subscription found on this host is never copied.
Init runs `claude setup-token` to get a token of isx's own, and reads the token it prints.
isx checks the token with Anthropic, then saves it in `config.yaml`.
If isx does not find a token that works, you paste the token instead.

On Linux, isx reads the screen with `script`, which Fedora ships in the `util-linux-script` package.
Without `script`, you paste the token.

### Every step

`isx init --all` asks every step in turn, those the first run leaves for later included, on a first run or a later one.
Typing `a` before Enter at the first run's welcome does the same.
After the first run's questions it asks these, all before the setup starts:

1. Which other coding agents to install beside your preferred one, and each one's account.
   Init lists them after your agent in `tpl-agent.yaml`, and your agent stays the one an instance opens.
   It does not ask when you already have a `tpl-agent` of your own, which it never changes.
2. Which other credentials to set up.
3. Your template search paths, your code directories and agent access over MCP, as the steps by name below ask them.
4. Whether to install the services.
   It does not ask when they are installed, or when you gave `--service` or `--no-service`.
5. Which template to build first: the example, one of your own templates, or none for now.
   Init builds one of your own as it is and writes no `tpl-agent.yaml`.
   It then leaves out the agents you added in step 1, and says so.
   It does not ask when you declined the services or gave `--no-service`: a build needs the proxy.

On a fresh Linux host it adds you to the `incus-admin` group, which other terminals get at your next login or with `newgrp incus-admin`.

At a terminal, a run on a host that completed init once asks none of these questions, and ends with a menu of the steps you can run again.

### One step by name

```shell
isx init agent | credentials | search-paths | code-directories | mcp | podman
```

Each of these runs one step alone and leaves the rest of the host as it is.

`agent` asks for your preferred agent and its account, and writes `tpl-agent.yaml` for it, as the first run does.
It does not build the template: `isx build tpl-agent` does.
If you already have a `tpl-agent`, it asks nothing and leaves yours as it is.

`credentials` adds, renames or removes an account, as `isx account add` does with no name.
`search-paths` adds template directories, and offers to fork the community templates.
`code-directories` adds the directories that hold your repositories.
`mcp` approves the templates an agent on this host may use, as `isx mcp setup` does, and exits 1 when it could not save your answers.

`podman`, on Linux, lets Podman and Docker run inside instances on a host whose AppArmor restricts user namespaces, as Ubuntu's does.
It asks first, since lifting the restriction applies to every program on the host.

The menu, `isx init --plan` and the summary include it only on a host that has the restriction on, or where isx lifted it.
In a container, such as an instance, they leave it out.

The flags that answer a step, such as `--search-path`, work here too.
`isx doctor` notes a step you have not set up, without counting it as a problem.

### Without a terminal

`isx init` can run with no terminal, as an agent runs it.
Each question that is not a secret has a flag that answers it, with or without a terminal:

| Option | What it answers |
|--------|-----------------|
| `--search-path=<dir>,...` | Adds these directories to the template search paths |
| `--code-dir=<dir>,...` | Adds these directories to the code directories |
| `--fork-templates` | Forks the community templates with `gh` if you have no copy, then clones and adds it |
| `--service`, `--no-service` | Whether to install the proxy as a service, and on macOS the VM too; a first run at a terminal installs them unless you pass `--no-service` |
| `--git-identity-from-host` | Lets agents with no GitHub account commit under your own `git config` name and email ([details](CONFIGURATION.md#a-git-identity-for-agents)) |

There is no flag, variable or piped input for a secret.
Adding a missing credential stays your step, which you do with the `isx account add` command.
Approving templates for agents stays your step too, which you do with `isx mcp setup`.
A question no flag answers is skipped when there is no terminal, and the step says how to answer it later.

Without a terminal init builds no template and opens nothing.
On a Mac it gives the VM the default memory, says how much that is, and names [the setting](CONFIGURATION.md#memory-for-the-vm-on-macos) that changes it.

With `--format=json` or `plain`, init ends with a summary on stdout and its progress on stderr.
The summary has a record per step, with the fields `isx init --plan` prints, their values read after the run.
A field `skipped` says that init skipped the step's question because there was no terminal.

The last field, `declined`, says the answer was no, given by you or by a flag such as `--no-service`.

The run then exits 76 when it finished but left a step only you can do, such as a credential, an approval or a step that needs root.
A run that waits on the root script, exit 75, prints the summary too; a run that fails exits 1 and does not print the summary.

`isx init --plan` says what `isx init` would change on this host, and does not change the host.
It does not ask a question, write a file or run sudo, and it asks Incus only to read.
On macOS it does not start the VM, so what Incus holds stays unknown while the VM is stopped.

Its credential step also names the coding agents already set up on this host, and `isx doctor` lists them.
For each one it says whether it is signed in, with which kind of account, and the model chosen, but never a key or a token.

On Linux, `isx init` itself starts with `sudo -v`, so running it needs sudo even when every step is done.

Some of what init checks only root can read, such as the btrfs sudoers rule.
Firewall rules are read without sudo where the host's polkit policy allows it or polkit is not installed, and never in a way that asks for a password.

The plan reports anything it could not read as `unknown`, saying what it skipped and why.
The table calls that state `not checked`.
Its `check_commands` are the sudo commands that let you check what the plan skipped.

The plan lists every step init would take, in its order, with what it is for and its state:

| State | Meaning |
|-------|---------|
| `done` | Nothing left to change |
| `pending` | Init changes something here |
| `optional` | Init only offers a change, which you may decline |
| `unknown` | Not checked: only root can read it here, or the plan could not read it, such as when Incus does not answer |

Each step also says who must do what is left of it:

| Who | Meaning |
|-----|---------|
| `none` | No privilege, secret or approval: an agent may do it for you |
| `sudo` | A command run with sudo |
| `secret` | A credential you type at a terminal, with `isx account add` |
| `approval` | Your choice of the templates agents may create instances from |

With `--format=json` each step is an object with these fields, in order:

| Field | Meaning |
|-------|---------|
| `step` | The step's name, such as `firewall` or `proxy-service` |
| `title` | The step's header in `isx init` |
| `state` | `done`, `pending`, `optional` or `unknown` |
| `who` | `none`, `sudo`, `secret` or `approval`: the most any of its changes needs |
| `asks` | Whether init asks you a question at this step |
| `changes` | What the step would change, one entry each |
| `commands` | The commands those changes run |
| `sudo_commands` | The part of `commands` that runs with sudo |
| `files` | The files those changes write |
| `note` | Why a step is unknown, or what else to know, or `null` |
| `purpose` | What the step is for |
| `check_commands` | For what the plan did not check, the commands you run with sudo to check it |
| `sudo_script` | The step's lines of the `--no-sudo` script, run as root |

`plain` prints the same fields, one step per line, as the formats below describe.
The last field, `sudo_script`, holds the step's lines of the script `isx init --no-sudo` writes.
A step whose lines write a file starts with the definition of `isx_write_root_file`, the function they call, which the script itself defines once at its top.

### Without sudo

`isx init --no-sudo` does not run any step as root, for you or for an agent driving the install.
It writes every step that needs root into one script, `~/.local/state/incus-spawn/init-privileged.sh`, with a comment saying why each is there.
It then exits 75 and names the script.

Read the script, run it as root with `sudo sh`, then run `isx init --no-sudo` again.
The second run checks that each step took effect, then does the rest of the setup as you.
A fresh host needs the script once, unless the second run moves the bridge off a VPN's subnet.

Some of what the script does only root can check afterwards, such as the btrfs sudoers rule.
The script records what it ran in `/var/lib/isx/init-applied`, which the second run reads for those steps.
`isx init --plan` reads that file too, so the plan reports that work as done.

Once nothing needs root any more, the second run removes the script.
When the second run itself finds root work, such as a redirect to move after it moved the bridge off a VPN's subnet, it writes a new script and exits 75 again.

On a host with `apt`, the script refreshes the package lists once, before its first install, as `isx init` with sudo does.
A step isx cannot write as a script, such as installing packages on a host without a package manager it knows, stops the run and names what to do yourself.

On a UFW host the script edits `/etc/ufw/before.rules` itself, keeps a copy, and puts the copy back if UFW refuses the new file.
If the blocks isx marks in that file are broken, the script stops and leaves the file as it was.
On macOS `isx init` needs no administrator, so `--no-sudo` has no effect there.

## `isx build`

Build or rebuild templates.
While another isx builds or updates the same template, the build is refused.
A template that lists a tool isx does not know is refused too, before anything is built.
So is a template with a tool that has no distribution for the host's architecture.

```shell
isx build [<template>...] [options]
```

| Option | What it does |
|--------|--------------|
| `--all` | Rebuild all defined templates |
| `--out-of-sync` | Rebuild templates whose definition or isx version changed, or whose parent was rebuilt after them, with everything inheriting from them |
| `--with-parents` | Rebuild the templates and all their parents unconditionally |
| `--with-descendants` | Rebuild the templates and all templates inheriting from them |
| `--missing` | Build only templates that do not exist yet. As with several named templates, a failure skips what inherits from it, the rest still build, and the command exits 1 naming what it did not build |
| `--skip-missing-accounts` | With `--all`, `--missing` or `--out-of-sync`, skip each template that pins an account this host has not configured, and what inherits from it. The rest build, and a warning names each skipped template |
| `--type <type>` | Instance type: `container`, `vm` or `kvm`, overriding the image definition. `vm` needs an Incus that runs VMs, which the macOS appliance cannot, and `kvm` passthrough is off on macOS |
| `--yes` | Skip interactive confirmations |
| `--skip-git-refresh` | Accepted for compatibility; builds do not refresh host checkouts |
| `--verbose` | Show every command the definitions ran, with its output, once each template's build is over, and how long each repository took to prepare |

Every build keeps the commands its definitions ran in `~/.local/state/incus-spawn/build-logs/<template>.log`, with all that each printed and its exit status.
These are each tool's `run`, `run_as_user` and `verify` commands and each repository's `prime`.
The log is written as each command ends, so `tail -f` follows a build, and a failure report names it.

When a package install, a tool's command, or a repository's clone or `prime` fails, isx also prints the command that starts a [workshop](#isx-workshop) to fix the template.

The command is for a template of your own, on a host whose built `tpl-agent` has an agent the workshop runs.
isx leaves it out when the failure looks like the host's, such as a full disk or a server that does not answer.

isx builds a template as `<name>-rebuilding` and swaps it in once built, and it keeps a failed build as `<name>-failed-build`.
So a template's name must fit within Incus's limit with `-rebuilding` added, and cannot end as either name does.
isx refuses such a name before it builds anything, the template's parents included.

A build refuses to start when an instance isx did not make holds `<name>-rebuilding`.
It leaves one holding `<name>-failed-build` alone, and keeps a failed build as `<name>-rebuilding` instead.
The next build, update or project create of the template deletes that one.
It does the same when `<name>-failed-build` would be too long for Incus.

Several templates build in one invocation:

- With plain names, each builds in turn, a named parent before its child.
  Each gets any parent that is missing or out of sync, so a parent they share builds once.
- With `--with-parents` or `--with-descendants`, they build as one batch with one confirmation, parents before children and every template once.
- With an unknown name anywhere in the list, isx does not build any of them.

A target that fails does not stop the others: isx skips what inherits from it and builds the rest.
The build then exits 1 with one `Some templates failed to build:` line on stderr naming every template it left unbuilt, including a parent that failed to build for a target.

A template whose `accounts:` map pins an account this host has not configured stops the build before anything is built.
Such a pin is likely a mistake.

With `--all`, `--missing` or `--out-of-sync`, `--skip-missing-accounts` skips that template and what inherits from it, and builds the others.
The skips do not make the command exit 1, and a template named on the command line is still refused.

A template whose tools need a credential that is not configured still builds.
At a terminal, isx asks for each such credential before building, once any rebuild is confirmed, with the step `isx account add` runs for it.
Skip one, and the build warns that `isx branch` will refuse the template.
With `--yes` or without a terminal, it only warns.

## `isx branch`

Create a new instance as a copy-on-write clone of a template or of an existing instance.

```shell
isx branch <name> [options]
```

| Option | What it does |
|--------|--------------|
| `--from <source>` | Template or instance to branch from, detected from the current directory if omitted |
| `--gui` | Enable GUI passthrough: Wayland, GPU and audio. The default for a `gui: true` container template when isx runs in a Wayland session, except for a project-local template, one a cloned repository ships in `.incus-spawn/` |
| `--no-gui` | Disable GUI passthrough even if the template has `gui: true` |
| `--kvm` | Enable nested virtualization: the instance gets `/dev/kvm`. The default for a `type: kvm` template, except for a project-local one or one made with `isx project create`. Linux only: refused on macOS |
| `--no-kvm` | Disable nested virtualization, even if the template was built with `type: kvm` |
| `--airgap` | Run the instance without any network: every NIC, InfiniBand device and outbound `proxy` device is masked, and `pci`/`usb` passthrough is refused |
| `--proxy-only` | Restrict the instance's network to the isx proxy and DNS on the host's bridge. A ping reaches only the bridge address and times out for any other, while HTTPS still works to the domains the proxy serves |
| `--inbox <dir>` | Host directory to mount read-only at `~/inbox` inside the instance. A branch of an instance that has an inbox does not get that inbox: repeat `--inbox` to mount it there too |
| `--cpu <N>` | CPU core limit; any count from 1 up to the host's CPUs, so `--cpu 16` gives a VM 16 on a host with at least 16. Default: unlimited for a container; for a VM the host's CPUs minus 2, at most 8, and on a hybrid host at most its top tier's physical cores |
| `--memory <size>` | Memory limit, such as `8GB` or `50%`. A percentage is of the host's RAM, or on macOS of the RAM of the VM that runs the instances. Default: 80% for a container, which may also swap, on Linux up to the host's RAM; for a VM a quarter of the host's RAM, between 4 GiB and 16 GiB, raised to what a trusted template's tools need, at most 60% of the host's RAM |
| `--disk <size>` | Disk size limit (default: `100GB`, a ceiling on a copy-on-write pool, not an allocation) |
| `--no-start` | Do not start the instance after creation |
| `--shell` | Open a plain shell instead of running the default action |
| `--account <ns>=<account>` | Use this [credential account](CONFIGURATION.md#credential-accounts) instead of the template's or the default; repeatable |
| `--owner <name>` | Mark the instance as controlled by an external tool, a program outside isx that drives it, such as `orca`. A lowercase name; `mcp` is reserved. Copies of the instance never inherit the owner |
| `--owner-id <id>` | The owner's own handle for the instance, such as an orchestrator's workspace id. Needs `--owner` |
| `--purpose <text>` | A line of text on what the instance is for, shown by `isx list` and the TUI. Change it later with [`isx purpose`](#isx-purpose). Copies of the instance never inherit it |
| `--mcp-client` | Let the instance drive isx over MCP at `https://mcp.isx.internal/mcp`, as a [coordinator in an instance](MCP.md#a-coordinator-in-an-instance). The default for a template whose `coordinator:` block says so: `isx-control-capability`, true when `control-over` lists templates. Copies of the instance never inherit this permission |
| `--no-mcp-client` | Do not make the instance a coordinator, even if the template makes coordinators by default |
| `--format=<format>` | `table` (the default), `plain` to print only the new name, or `json` to add how to reach it, with progress on stderr and no shell opened. See [Scripting isx](#isx-branch-fields) |

If `--from` names a template that is not built yet, isx offers to build it first and then branch from it.
With `--format`, with `--owner`, or without a terminal, isx refuses it without asking and prints the `isx build` command.

isx refuses a branch that lacks a credential its tools need, naming the command that configures it.
At a terminal, it first asks for the credential with the step `isx account add` runs for it, and goes ahead once it is configured.
With `--format`, with `--owner`, without a terminal, and from `isx mcp` or the TUI, it is refused without a question.

## `isx shell`

Open a shell in an existing instance.

```shell
isx shell <instance>
isx shell <instance> --session <name>
isx shell <instance> --no-attach
isx shell <instance> --task [<task-id>]
isx shell <instance> --task [<task-id>] --take
```

When the instance auto-attaches to zmx or tmux, every `isx shell` enters its session `isx`, so two terminals show the same screen.
`--session <name>` enters another session instead, and creates it when it is missing.
A name is 1 to 32 letters, digits, `-` or `_`, and does not start with `-`.

`--no-attach` opens a plain login shell outside any session.
In the TUI, press `n` on the instance to open a new session instead of attaching to `isx`.

From a host terminal that runs tmux, `isx shell` skips the session `isx` and opens a plain shell, unless you name it with `--session isx`.
When zmx is the one that auto-attaches, a template's [`shell-command`](TEMPLATES.md#shell-defaults) or default action still runs in the session `isx` from there.

With `--task`, it opens the conversation of a task an agent [delegated over MCP](MCP.md) instead of a shell.
The agent resumes the conversation in the directory it worked in, and leaving the conversation ends the session.

Without an id it joins the only task in the instance.
With several tasks, it lists them, each with the command that joins that task, and exits.

isx refuses a task in the middle of a turn until the turn ends.
Plain `isx shell` into an instance `isx mcp` made prints the `--task` command before the prompt.

isx also refuses a task whose conversation another person's agent already holds, however long ago they typed.
`--take` shows that agent's process and its last input, and asks before ending it with SIGHUP and joining.
The conversation stays saved, but whatever that person typed and did not send is lost.

isx cannot tell when the ssh client in front of `isx shell` has died, so the agent behind it keeps the conversation.
Set `ClientAliveInterval` in the sshd of the host you run isx on, and sshd then closes such a session, ending the agent too.

Copying from an agent inside the instance needs an OSC 52-capable host terminal.
See the [FAQ](FAQ.md#why-doesnt-copied-from-an-agent-reach-my-host-clipboard).

isx pins a status bar at the bottom of the terminal.
It shows the instance name and template, then its IP address, its network mode unless that is full, and the names of its repositories.
Press F12 to open a quick-action menu with shortcuts from tool actions that set `shell_menu: true`.

The menu's `d` leaves the session from the host, even when the instance does not answer.
It reads Detach when the shell is in a zmx or tmux session, which keeps running.
Otherwise it reads Disconnect, since the shell ends with whatever runs in it.
A tmux you started by hand also reads Disconnect, since isx cannot see it.

The menu's `r` resets the terminal after a program exited and left it broken, such as with the mouse still reporting, its full screen still up or the cursor hidden.
The session stays open.
It resets the terminal on the host only: when typing shows nothing, type `stty sane` and press Enter.

In a tmux session, detach and attach again instead, since `r` moves tmux's screen away until tmux redraws.

The menu's `c` copies the instance's name to your clipboard, for pasting into an isx command or `ssh` in another terminal.
It needs an OSC 52-capable terminal, and isx cannot tell whether yours accepted it.

When you run isx inside tmux, the menu's `s` opens a second shell into the instance in a new tmux pane below.
That shell is a plain login shell outside any zmx or tmux session, so it never mirrors the first one.
It ends when you close its pane, and leaves nothing running in the instance.

F12 belongs to the menu.
To send F12 to a program in the instance, press it twice: the second press closes the menu and goes to the program.

## `isx start`

Start an instance and make it ready for use, without opening a shell.

```shell
isx start <instance>
```

isx prepares the instance as `isx shell` would, so the instance receives its credential proofs.
An instance already running is checked and left running.
If another isx process is starting or stopping it, `isx start` waits for that first, for up to two minutes.

## `isx stop`

Stop a running instance.

```shell
isx stop <instance> [options]
```

| Option | What it does |
|--------|--------------|
| `--force` | Stop the instance at once, without asking it to shut down. It keeps its disk, but unsaved work in its memory is lost, and in a VM also files saved moments earlier |

`isx stop` asks the instance to shut down, and fails if it does not manage that in time.
An instance that uses up the memory of the host, or of the VM on a Mac, can be too slow for it, and then `--force` still stops it.
isx never forces a stop unless you ask.

For an instance that is a VM, a forced stop is like a power cut: a file saved just before it can be gone.
If you can still run a command in the instance, `sync` writes such files to its disk first.

Stopping an instance that is already stopped succeeds, so a script can repeat it.
A frozen instance cannot shut down, so `isx stop` refuses it with an error, unless you pass `--force`.
If another isx process is starting or stopping it, `isx stop` waits for that first, for up to two minutes.

Just before the stop, isx reads the instance's work for `isx overview` and the TUI's Work tab, which show it while the instance is stopped.
That read is short, and an instance that does not answer is stopped all the same.
With `--force`, isx skips that read, so the overview shows the last one it made while the instance ran.

## `isx exec`

Run a command in a running instance and wait for it to finish.

```shell
isx exec <instance> [options] -- <command> [args...]
```

| Option | What it does |
|--------|--------------|
| `--cwd <dir>` | Directory to run in, relative to the home of `agentuser` unless absolute. Default: the template's workdir |
| `--env NAME=value` | Set a variable for the command; repeatable |
| `-i`, `--stdin` | Pass standard input to the command |

The instance must be running: `isx exec` does not start it, and exits if it is stopped or does not exist.
The command runs as `agentuser` in a login shell, with no terminal.
Its stdout and stderr are those of `isx exec`, and isx reports its own progress on stderr.

`isx exec` exits with the exit code of the command, or 125 when isx fails instead of the command, such as for a stopped instance.
A command a signal ended exits 128 plus the signal's number, as in a shell.

Each word after `--` reaches the command unchanged.
For pipes or `&&`, run a shell:

```shell
isx exec my-box -- bash -c 'make test | tee test.log'
```

Start the instance with [`isx start`](#isx-start) and stop it with [`isx stop`](#isx-stop).

Interrupting `isx exec` ends the command in the instance.
So does closing what reads its stdout, as in `isx exec my-box -- yes | head -1`, and then `isx exec` exits 141.
It waits for a command for up to four hours, then ends it and exits 125.

## `isx purpose`

Show or change a note on what an instance is for.

```shell
isx purpose <instance> [text]
isx purpose <instance> --clear
```

With no text, it prints the current purpose.
With text, it replaces the purpose, on a running or a stopped instance, and does not start it.
The text is one line of at most 200 characters.

`isx branch --purpose "<text>"` sets it when the instance is made.
`isx list` shows it in a PURPOSE column of the table, and in a `purpose` field in `plain` and `json`.

For an instance without one that an `isx mcp` session made, the column shows what the agent said it is for.
The TUI shows it in the instance details and in a PURPOSE column of the instance list, from a 120-column terminal (110 when no instance has an owner).

In the TUI, F6 on an instance opens a dialog that edits its name and its purpose, and `p` opens the same dialog at the purpose.
An empty purpose removes it.
Setting a purpose leaves a running instance running; a new name stops it first, after asking.

The instance details always have a Purpose line, which shows `-` when the instance has no purpose.
The branch dialog has a Purpose field.

A purpose belongs to one instance: a branch of it does not inherit it, and a template cannot set one.
It is separate from the purpose an `isx mcp` session gave.

## `isx run`

Run the default action or a specific action on an instance.

```shell
isx run <instance> [options]
```

| Option | What it does |
|--------|--------------|
| `--action <ref>` | Action to run, as `tool-name` or `tool-name:action-id`. The default is the template's default action, or a shell when it does not have one |

It exits 1 when no action matches or the action fails.

## `isx destroy`

Destroy an instance, or every built template or every instance at once.

```shell
isx destroy <instance>
isx destroy --all-templates      # destroy all built templates (derived first)
isx destroy --all-instances      # destroy all instances
```

| Option | What it does |
|--------|--------------|
| `--all-templates` | Destroy all built templates (reverse order, derived first) |
| `--all-instances` | Destroy all instances |
| `--skip-confirmation` | Skip the confirmation prompt |
| `--owner <name>` | Destroy the instance on behalf of this external tool, and only if that tool owns it. `drivers:` in `config.yaml` must let the tool destroy its instances. Destroying an instance that is already gone succeeds |
| `--owner-id <id>` | Destroy it only if the owner's handle for it is this one. Needs `--owner` |

Destroying an instance an external tool owns without `--owner` asks first.
So does destroying a workshop's instance, which names the workshop session it leaves on the host.
Without a terminal, a script must pass `--skip-confirmation`.

## `isx list`

List the instances isx created, without opening the TUI.

```shell
isx list [options]
```

| Option | What it does |
|--------|--------------|
| `--format=<format>` | `table` (the default, for people), `plain` or `json` (for scripts) |
| `--plain` | Same as `--format=plain`. There is no header line, so a script that skips one loses its first record |
| `-q`, `--quiet` | Print instance names only, one per line |
| `--status=<status>` | Only instances that are `running` or `stopped` |

It does not list templates: `isx templates` lists those.
`--status=running` also keeps an instance whose status is `ready`, which is a running one.
On macOS it starts the VM if the VM is stopped, except with `-q`, which shell completion runs.
See [Scripting isx](#scripting-isx) for the `plain` and `json` formats and the fields.

## `isx overview`

Show what was done in each instance, to tell the ones worth keeping from the ones to destroy.

```shell
isx overview [options]
```

| Option | What it does |
|--------|--------------|
| `--format=<format>` | `table` (the default, for people), `plain` or `json` (for scripts) |
| `--plain` | Same as `--format=plain` |
| `--status=<status>` | Only instances that are `running` or `stopped` |

It shows what the proxy saw each instance do, beside its status, purpose and last start.
That is the tokens its model calls spent, the days it was active, the branches it pushed and the pull requests it opened.

The WORK column says what destroying the instance would lose.
It counts the uncommitted changes, unpushed commits and stashes of each Git clone in the home directory or one level below.
A short script reads them in each running instance and changes nothing.
A failed read shows `unknown`.

isx never starts a stopped instance to read it.
It shows the last reading kept on the host instead, with its age, such as `clean, read 4 days ago`.
That reading is taken every time the overview reads the running instance, and again just before `isx stop`, the TUI or an agent stops it.

Only the reading taken just before such a stop shows the instance as it stopped.
When the instance stopped some other way, such as a host reboot, the cell adds `while it ran`, since the agent may have worked after the reading.
When the instance ran again after that reading, the cell adds `before its last start`.
An instance with no kept reading shows `not read`.

A pull request shows whether it is still open, merged or closed.
isx asks GitHub from the host, with the instance's own GitHub account, in one request per account.
An instance with no usable GitHub account gets no request, and its pull requests show without a state.

Each pull request shows whole, as its repository and number, and those without room are counted, such as `+2`.
In the TUI a pull request is also a link, so a click opens its page in a terminal that supports links.

The proxy keeps this in an event log on the host of about 80 MiB, and the oldest activity drops out first.
A line under the table says since when the log counts, and whether the proxy lost any lines.
That note goes to stderr in `plain` and `json`.

The columns from the event log show only what went through the proxy.
A branch shows as pushed only when GitHub reported it updated.
A branch GitHub refused, such as a push to a protected branch, is left out.

WORK does not see a clone outside the home directory, or files outside any clone.
A clone isx copied from a checkout on the host has no remote, and the commits it was copied with count as saved.
Only commits made in the guest since then count as unpushed.

The DONE column says what the coding agent reported it did, in its own closing message.
The same script reads the newest sessions of every coding agent isx installs in each running instance.

With several sessions, one model call merges their closing messages into one line.
DONE shows that line with how many sessions it read and how old it is.

A stopped instance shows its merged line only when that line merged the sessions its kept reading holds, else its newest session's message.
Without a kept reading, it shows its last merged line.

A message or a merged line can claim more than the agent finished, so check WORK beside it.

The call uses the instance's own Claude account, an API key or Vertex AI.
It is made again only when the instance's sessions or clones changed.
With a Pro/Max subscription, or no account isx may use, there is no call.
DONE then shows the newest message, marked as `newest of` the count.

DONE shows `untouched` only when nothing says the instance was used.
That means no agent session, no work in any clone, and no activity in the event log.
When one agent's sessions cannot be read, DONE names that agent as not read, and the instance is never `untouched`.

The sessions of opencode and Bob are read with `sqlite3`, which their tools install.

The session text is scrubbed of anything shaped like a credential and cut to a bound.

In the TUI, the Work tab shows a shorter table: NAME, IDLE, WORK and TOKENS.
IDLE is the time since the instance last started, or since its last model call, push or pull request if that came later.

WORK is a symbol, such as `✓` for clean or `±3↑1` for 3 changes not committed and 1 commit not pushed.
A second line under a row shows its purpose and its pull requests, each a link to its page.

The selected instance's preview shows the rest in full, including its whole closing message.
It stands beside the table from 110 columns, and `p` shows or hides it.
When it does not all fit, its last row says how many lines are hidden, and `J` and `K` scroll it.

With several sessions, the TUI merges them only for the instance its preview shows.

While the Work tab is shown, the TUI reads an instance again when the proxy sees it call the model, push or open a pull request.
Coming back to the tab reads again only what changed since or was read a while ago, and `r` reads everything.

In the Work tab, Space marks rows and F8 destroys the marked ones.
`o` on the instance list shows the same table.

In the Work tab, `/` also finds an instance by its purpose, its pushed branches and the pull requests it opened.
A number alone, such as `2728`, finds only that whole number, never part of an address.
Shift+F2 or Alt+2 then joins the found instance's task without leaving the search.

F3 also lists each pull request by its full address, as a link, and the branches the instance pushed.

In `plain` and `json` it prints these fields, in this order: `name`, `status`, `purpose`, `last_used`, `model_calls`, `tokens`, `input_tokens`, `output_tokens`, `cache_read_input_tokens`, `cache_creation_input_tokens`, `first_active`, `last_active`, `pushed_branches`, `pull_requests`, `pull_request_states`, `work_state`, `uncommitted_changes`, `unpushed_commits`, `stashes`, `repos`, `unsaved_repos`, `agent_sessions`, `headline`, `headline_from`, `last_session`, `first_ask` and `closing_message`.
After them come `merged_done`, `merged_state`, `merged_pending`, `merged_sessions` and `merged_at`.

Then come `read_at`, `read_before_last_start` and `read_at_stop`, which are `null` unless a stopped instance shows a kept reading.

For a stopped instance with a kept reading, the work and session fields are that reading's, so `work_state` can be `clean` for an instance that is not running.

Those fields are its state as it stopped only when `read_at_stop` is `true` and `read_before_last_start` is `false`.
Otherwise the agent may have worked after the reading, so a script must not take them as its current state.

`tokens` is the sum of the four token counts.
`pushed_branches` lists `<owner>/<repo>:<branch>` for each branch the instance pushed and kept.
`pull_requests` lists `<owner>/<repo>#<number>`.
`headline_from` is `untouched`, `session`, `newest_session` or `merged`, and `null` when there is no headline.

With `merged`, the `merged_` fields hold the model's other three lines, how many sessions it read and when it answered; otherwise they are `null`.
`merged_pending` is the model's inference, not a fact the instance reported.

`pull_request_states` gives each of them, in the same order, as `open`, `merged`, `closed` or `unknown`.
`work_state` is `unsaved`, `clean`, `no_repos`, `unknown` or `not_read`.
The three counts are summed over the clones read, and are `null` when the instance was not read.
`repos` lists the clones read, by path under the home directory, and `unsaved_repos` those holding work.

## `isx update-base`

Check for base image updates and install them.

```shell
isx update-base [<release-tag>] [options]
```

| Option | What it does |
|--------|--------------|
| `--list` | List available versions |
| `--latest` | Track the latest version (remove any pin) |
| `--format=<format>` | With `--list` only: `table` (the default), `plain` or `json` |

Pass a release tag, such as `fedora-45-20261111`, to pin to that version.
The pin is written to `~/.config/incus-spawn/base-image-pin.yaml` and changes only the base image `tpl-minimal` downloads.
For a tag of another Fedora release, such as `fedora-44-...` on an isx that ships Fedora 45, the pin uses that release's own image name and file names.

`--latest` follows the newest release of the built-in's line, never another Fedora or a channel.

## `isx update-all`

Update system packages, npm globals and git-fetched repos in all templates.
Without `--prime`, each repo's checkout stays at the commit the template was built or last primed at.

It does not re-clone repos or reinstall tools: use `isx build` for that.
Each template is updated in a copy that replaces it only once every step succeeded.
If a step fails, the command exits non-zero and that template stays as it was.

```shell
isx update-all [options]
```

| Option | What it does |
|--------|--------------|
| `--prime` | Also fast-forward each repo to the branch it tracks, then re-run prime commands, such as `mvn install -DskipTests`, for repos that define one, those a template inherits from its parents included. A repo on a tag or a detached commit, cloned with its own `depth`, with local changes or with a diverged branch stays where it is |

## `isx templates`

Manage template definitions.
Bare `isx templates` runs `list`.

```shell
isx templates <subcommand>
```

| Subcommand | What it does |
|------------|--------------|
| `list` | List available template names |
| `new` | Create a new template definition |
| `edit` | Edit a template definition in `$EDITOR` |

### `isx templates list`

List the available templates, each with its build status, when it was built, and its description.

```shell
isx templates list [options]
```

| Option | What it does |
|--------|--------------|
| `-v`, `--verbose` | Also show where each definition comes from |
| `--built` | Only show templates that are built; bare `isx templates` takes it too |
| `--unbuilt` | Only show templates that are not built yet; bare `isx templates` takes it too |
| `--format=<format>` | `table` (the default), `plain` or `json`; bare `isx templates` takes it too |

When Incus cannot be reached, `isx templates` still lists the definitions with unknown build status and writes the reason to stderr.
With `--built` or `--unbuilt`, it exits 1 instead so a script does not mistake an unreadable listing for an empty result.

### `isx templates new`

Create a new template definition.
The name is used exactly as given, and the file is named after it: `isx templates new my-app` writes `my-app.yaml`.
isx refuses a name whose file is the one an override of a built-in template uses, such as `dev`.
Without a name, it writes `new-template.yaml` for you to name in the editor.

The file holds a name, a description, a parent and a link to [a template with every field](TEMPLATE-EXAMPLE.md), and `--full` writes that example instead.

```shell
isx templates new [<name>]
isx templates new <name> --from <file>
isx templates new [<name>] --full
```

With `--from`, it takes the whole definition from a file, or from stdin for `-`, and does not open an editor.
It checks the definition as the editor does, then stores the definition only when it has no error.
The definition's `name:` must be the name you give.
It never prompts, so a script or an agent can run it.

| Option | What it does |
|--------|--------------|
| `--project` | Create it in the project-local directory (`.incus-spawn/images/`) |
| `--full` | Start from every field, each with a note and commented out, instead of the short file |
| `--from <file>` | Take the whole definition from this file, or `-` for stdin, check it and store it |
| `--replace` | With `--from`, replace the template's own file when it has one; isx never replaces a built-in template, a template defined in another file, or a file it cannot read |
| `--format=<format>` | With `--from`, `table` (the default), `plain` or `json`; see [Template check fields](#template-check-fields) |

With an invalid definition, isx does not write a file and exits 1.
The check also lists what the template reaches beyond its instance, so you can review a template an agent wrote before you build it.

### `isx templates validate`

Check a template definition without storing or building it.
It takes a file, `-` for stdin, or the name of a template you have.
It runs the same check as `isx templates new --from` and exits 1 when the definition has an error.

It also exits 1 when `isx build` refuses because of that file, and gives the reason.
That covers two files in one directory with the same `name:`, and templates that name each other as `parent`.
isx knows this only of a file in a directory it reads definitions from, such as one on your `searchPaths`.

Earlier versions called such a file valid, so a CI job that passes today may fail after an upgrade.
Rename or remove one of the files, or correct the `parent`.

The check resolves each entry under `tools` as `isx build` does, with the tools it requires.
Parameters the tool refuses and errors in the tool files it uses are errors on that entry.

A tool isx does not know is a warning, so you can save a template before you define its tools.
`isx build` refuses the template until the tool is defined.
A tool behind a feature you have not enabled is a warning.

A tool with no distribution for `x86_64` or `aarch64` is a warning on any host, since `isx build` refuses the template on that architecture.

A tool file that did not load is a warning on `tools` when the template does not use it, since `isx build` refuses every build until it is fixed.
A credential the template's tools need that is not configured is a warning on `tools`, naming the command that configures it.

```shell
isx templates validate <file-or-name>
```

| Option | What it does |
|--------|--------------|
| `--format=<format>` | `table` (the default), `plain` or `json`; see [Template check fields](#template-check-fields) |

### `isx templates edit`

Edit a template definition in `$EDITOR`.
It takes the template's exact name, as `isx build` and `isx branch` do.
Editing a built-in template creates a user-level override of it.

When you stop editing an override that is not valid, isx removes it only while it is still the unchanged copy of the built-in.
Once you have edited it, isx moves it to `<name>.yaml.invalid`, or `<name>.yaml.invalid-2` when that name is taken.
isx does not read that name, so the built-in is used meanwhile and your edits are kept.

```shell
isx templates edit <name>
```

## `isx tools`

List, inspect and create tool definitions.
Bare `isx tools` runs `list`.

```shell
isx tools <subcommand>
```

| Subcommand | What it does |
|------------|--------------|
| `list` | List available tools |
| `show` | Show details of a tool definition |
| `new` | Create a new tool definition |
| `validate` | Check a tool definition without building it |

### `isx tools list`

List the available tools.

```shell
isx tools list [options]
```

| Option | What it does |
|--------|--------------|
| `-v`, `--verbose` | Also show where each definition comes from, and what the tool is for |
| `--format=<format>` | `table` (the default), `plain` or `json`; bare `isx tools` and `isx tools show` take it too |

### `isx tools show`

Show the details of one tool definition.

```shell
isx tools show <name>
```

### `isx tools new`

Create a new tool definition.
The name is used exactly as given, and the file is named after it: `isx tools new my-tool` writes `~/.config/incus-spawn/tools/my-tool.yaml`, where a build finds it.
isx refuses a name that a built-in tool or another tool file already has, including a file that did not load.

The file holds a name, a description and a link to [every field a tool takes](TOOLS.md#tool-schema-fields).
isx opens it in `$EDITOR`, else `$VISUAL`, else `vi`, or `nano` when `vi` is not installed, and checks it as `isx tools validate` does when you close the editor.
Its `name:` must stay the name you gave.

When you run it on a terminal and the check finds an error, isx asks whether to edit the file again.
Without a terminal, or when you answer no, isx moves the file to `<name>.yaml.invalid` and exits 1.

isx does not read that name, so the file keeps what you typed and does not break a build.
When that name is taken, isx adds a number, such as `<name>.yaml.invalid-2`.

```shell
isx tools new <name>
isx tools new <name> --from <file>
```

With `--from`, it takes the whole definition from a file, or from stdin for `-`, and does not open an editor.
It stores the definition only when the check finds no error, and exits 1 otherwise.
The definition's `name:` must be the name you give.
It never prompts, so a script or an agent can run it.

| Option | What it does |
|--------|--------------|
| `--project` | Create it in the project-local directory (`.incus-spawn/tools/`) |
| `--from <file>` | Take the whole definition from this file, or `-` for stdin, check it and store it |
| `--replace` | With `--from`, replace the tool's own file when it has one; isx never replaces a built-in tool, a tool defined in another file, or a file it cannot read |
| `--format=<format>` | With `--from`, `table` (the default), `plain` or `json`, as `isx tools validate` prints; `json` adds `written` |

### `isx tools validate`

Check a tool definition without building it.
It takes a tool file, or the name of a tool you have.
A tool file that does not parse and an entry a build would fail on are errors, and the command then exits 1.
A required tool isx does not know is a warning, since you may define it later.

Two tool files in one directory with the same `name:` are an error too, when isx reads that directory, since `isx build` refuses them.
Earlier versions called such a file valid, so a CI job that passes today may fail after an upgrade.

```shell
isx tools validate <file-or-name>
```

| Option | What it does |
|--------|--------------|
| `--format=<format>` | `table` (the default), `plain` or `json` |

In `json` it prints one object with `name`, `path`, `valid` and `findings`, each finding with `severity` and `message`.
`plain` prints one line per finding: its severity and its message, tab-separated.

## `isx validate`

Check any of isx's YAML files with the loader that reads it, so the errors match what a build or a start reports.
It takes a template, a tool, `config.yaml` or `mcp.yaml`, and `-` reads stdin.
It knows which from the schema line at the top of the file, or else from its name.
A file with neither takes `--kind`.

A template or a tool is checked as `isx templates validate` and `isx tools validate` check it, and prints what they print.

A `config.yaml` or `mcp.yaml` that does not parse, or that `isx mcp` refuses, is an error, and the command exits 1.
Warnings name a git identity, host route, exposed port, repository or mirror isx ignores, a credential key no tool reads, and a dead setting.

A misspelled key names the key it probably meant, in `mcp.yaml` and in each section of `config.yaml`.
A top-level key of `config.yaml` that isx does not read is named only when it is a letter or two off one that isx or a tool reads, since it may belong to a tool you lack.

```shell
isx validate <file>
```

| Option | What it does |
|--------|--------------|
| `--kind=<kind>` | `template`, `tool`, `config` or `mcp`, when the file does not say |
| `--format=<format>` | `table` (the default), `plain` or `json` |

For `config.yaml` and `mcp.yaml`, `json` prints one object with `kind`, `path`, `valid` and `findings`, each finding with `severity` and `message`.
`plain` prints one line per finding: its severity and its message, tab-separated.

## `isx workshop`

Write or improve a template with your coding agent, which runs in an instance of its own.
The agent reads isx's documentation and definitions, tries packages and commands in the instance, and proposes template files.
Nothing it proposes changes your templates until you review it on the host.

Name a template to improve it, or a new one to create it.
If the name is close to one you have, isx asks which you mean.

[Let your agent write an isx template](guides/workshop.md) goes through a workshop step by step.

```shell
isx workshop [<template>] [options]
```

| Option | What it does |
|--------|--------------|
| `--repo=<url>` | A repository the agent clones in the instance and writes the template for: HTTPS, SSH or `git://` |
| `--from=<template>` | The built template the instance is made from (default: `tpl-agent`), which must include Claude Code, Codex, Pi, opencode or Antigravity CLI |
| `--read=<level>` | What the agent may read of your own templates and tools: `builtin`, `metadata` or `full` |
| `--verify-builds` | Run the workshop in a VM with an isx of its own, so the agent builds and tries a template before proposing it |
| `--with-failure-report` | Give the agent the report of the template's last failed build, after you have had the chance to read it |
| `--resume=<instance>` | Go back to the agent of a workshop you kept, or whose terminal closed, instead of starting a new one |

Without `--read`, isx asks, when you have templates or tools of your own.
When you name a template of yours to improve, the agent may read its file, and isx says so without asking.
The agent also sees the names, parents, descriptions and tools of the templates it builds on.

`--read` decides for all of them, the template you name included.
`builtin` keeps them from the agent, `metadata` shows their names, parents, descriptions and tools, and `full` shows the files.

isx names each file it shows whole that holds text that looks like a credential, and the agent reads a marker in its place.

The agent can ask to read more as it works, and you answer in the review.
From another terminal, `isx workshop review` answers while the agent stays open, and an agent waiting for the answer goes on by itself.

Without `--repo`, in a Git checkout, isx offers its remote, which the instance clones, or a copy of its commits.
The copy holds commits only: uncommitted changes, untracked files and ignored files stay on the host.
isx never mounts the checkout, and offers a shallow clone only as its remote.

Without `--from`, the workshop starts from `tpl-agent`, the template `isx init` writes for your agent on its first run, and `isx init agent` at any time.
If `tpl-agent` is not built, isx offers to build it.
If you have no `tpl-agent`, or it has no agent the workshop runs, isx stops and does not pick another template: name one with `--from`.

The agent can also propose a tool, a file of install steps that templates name under `tools:`.
A tool can tell the proxy to add your credentials to requests for its domains.
isx writes such a tool only after you confirm those domains and accounts on their own, even when you apply everything.

New files go to your own templates and tools directories.
To have them go to a search path instead, set `workshop:` in `config.yaml`: [Where the workshop saves new files](CONFIGURATION.md#where-the-workshop-saves-new-files).

With `--verify-builds`, the instance is a VM with an isx of its own, from the [`nested-isx`](TOOLS.md#isx-in-an-instance-nested-isx) tool.
The agent builds the template with that isx and tries it, then proposes the file it built.
That isx uses the workshop's accounts, and does not reach your host's templates or Incus.

The mode needs a Linux host with KVM.
It starts from the template `tpl-workshop-vm`, which isx offers to write and build when you do not have it.
To use another VM template that has `nested-isx` and an agent, name it with `--from`.

With `--with-failure-report`, isx names the report and asks whether to show it to you, give it to the agent or start without it.
isx replaced what looks like a credential in it, but can miss one, so look for anything private first.
When the report is older than the template's last successful build, isx says so and starts without it.

When the agent exits, the review of what it proposed opens, as `isx workshop review` shows it, with `r` to return to the agent.

Once you have applied every proposal in that review, isx destroys the instance.
The last lines are the commands that use what you applied.
After you apply them later with `isx workshop review`, the instance keeps running until you end the session with `--discard`.

After a discard or a failed build, isx offers to return to the agent, keep the instance or end the workshop.
Enter returns to the agent, and ending the workshop is typed, since it destroys the agent's conversation.

When you return right after a failed build, isx asks whether to show you its report, give it to the agent or return without it.
isx does not ask when you come back later with `--resume`.

After you answer the agent's read requests, isx returns to the agent without asking.
If you leave proposals waiting, isx asks whether to keep the instance.

`--resume` continues the agent's last conversation in a kept instance, and starts the instance if it is stopped.
When you exit the agent, the review opens as before.
It takes the instance's name, such as `workshop-7147cfe2`, or the start of the session's id, and no other option.
isx refuses to resume a workshop that is open in another terminal.

If you press Ctrl+C or close the terminal before the agent opens, isx destroys the instance and ends the workshop.
If the setup did not finish for another reason, for example because the host lost power, `--resume` says so and asks before it goes back to the agent.

### `isx workshop list`

List the workshop sessions on this host.

```shell
isx workshop list [--format=<format>] [--fields=<fields>]
```

| State | What it means |
|-------|---------------|
| `open` | The workshop's agent is open in a terminal |
| `kept` | The instance is there, and the agent is not open in a terminal: you kept it, or its terminal closed |
| `instance gone` | The instance was destroyed, and you can still review what the agent proposed |
| `unknown` | isx cannot tell whether the instance is there: Incus did not answer, or only an instance with another name holds the session |

`--format=plain` and `--format=json` print the fields that [Scripting isx](#scripting-isx) lists.
`--fields` [chooses which fields to print](#choosing-fields), in the table too: `isx workshop list --fields=instance,created` prints when each session started.

### `isx workshop review`

Show what a workshop proposed, with each file's diff and what it reaches on the host, and apply, build or discard it.
The agent's requests to read more come first.
A line of a file too long for your terminal is cut at `…`, and `e` opens the whole file in your editor.

```shell
isx workshop review [<session>] [options]
```

`<session>` is the instance's name, the session's id or at least its first four characters.
Without it, isx reviews the session waiting for review, or lists your sessions when none is waiting.
For a kept workshop, `r` returns to its agent, and isx offers the return once you have answered its read requests.

| Option | What it does |
|--------|--------------|
| `--discard` | End the session instead: remove what it proposed and asked for, and destroy its instance |
| `--skip-confirmation` | With `--discard`, do not ask first |

`isx clean pool` asks about each kept workshop on its own, and `--skip-confirmation` does not destroy those.
It also names the instances whose workshop has ended, and leaves them in place, since each may be your own copy.

### The workshop in the TUI

In the TUI, `W` on a template starts a workshop that improves it, as `isx workshop <template>` does.
`N` starts one for a new template, as `isx workshop` does.

While a workshop runs in another terminal, the header counts its proposals and read requests.
It also counts the workshops you kept, or whose terminal closed.

Press `v` to open the review: allow or deny each read request, then save the files, save and build them, or discard them.
For a kept workshop, it also shows the commands that return to its agent and end it.

Once you have saved everything and nothing else waits, isx asks whether to end the workshop.
After "Save and build" it asks when the build has succeeded.
Enter ends it, which destroys the instance, the agent's conversation and every file that is only in the instance.
What you saved stays on the host.

If the workshop's instance now has another name, isx names both, and Enter keeps it.
It may be a backup that you imported, so type `y` to destroy it.

Press `n` to keep the instance, and isx shows the commands that return to it and end it later.
Either way, isx shows how to build the saved templates and branch from them.

To edit a file or apply only some of them, run `isx workshop review`.

## `isx account`

Add, remove or rename credentials, and show or change which [credential account](CONFIGURATION.md#credential-accounts) an instance uses.
Bare `isx account` runs `list`.

```shell
isx account <subcommand>
```

| Subcommand | What it does |
|------------|--------------|
| `list [--verbose]` | Configured accounts per credential, the default, and the instances pinned to each |
| `add [<credential>]` | Add or replace one credential with the step `isx init` runs for it |
| `remove <ns>=<account> [--skip-confirmation]` | Remove the account, after naming the instances and templates that still use it and asking |
| `default <ns>=<account>` | Make the account its credential's default, asking what the instances following the old default do |
| `rename <ns>=<account> <new-name>` | Rename the account and update the instances pinned to it; templates that name the old name are listed, not changed |
| `show <instance>` | The account the instance uses for each credential, and where it comes from |
| `set <instance> <ns>=<account>...` | Pin the instance to these accounts; most changes take effect on its next request (exceptions in [Managing an instance's accounts](CONFIGURATION.md#managing-an-instances-accounts)) |
| `unset <instance> <ns>...` | Remove the pins, so the instance follows the default again |
| `reset-proofs <instance>` | Revoke shared proofs and deliver replacements, waiting for the proxy to acknowledge. Afterwards, restart tools and nested services yourself so they use the new tokens |

`list` counts the instances that follow each default, and `--verbose` names them.

`isx account add` runs that one step and nothing else: no sudo, no other step.
Name the credential by namespace (`github`, `claude`, `openai`) or by tool (`gh`, `codex`); without a name, choose from init's credential menu.

Adding a second account goes through the same account menu.
The proxy applies the change automatically.

`remove` also takes a credential's last account, and says what stops working.
Without a terminal, it removes nothing unless given `--skip-confirmation`.
With it, the instances that follow a removed default switch to the new default without being asked.

## `isx agent`

Show or set the coding agent you prefer, which `config.yaml` keeps as [`preferred-agent`](CONFIGURATION.md#preferred-agent).

```shell
isx agent [<agent> | none] [--format=table|plain|json] [--fields=<fields>]
```

Bare `isx agent` lists the agents isx supports, marks the one you prefer, and says what it found of each on this host.
It reads the agents' own files and changes nothing.
`--fields` [chooses which fields to print](#choosing-fields).
`isx agent <agent>` sets the preference, and `isx agent none` removes it.

The preference changes no template.
A template installs the agent its `tools:` list names, whatever you prefer.

## `isx project`

Manage project templates defined by an `incus-spawn.yaml` file.

```shell
isx project <subcommand>
```

| Subcommand | What it does |
|------------|--------------|
| `create` | Create a project template from `incus-spawn.yaml`, the file in a project's directory that names its parent template, its repositories and its pre-build command |
| `update` | Update a project template's system packages, repositories and dependencies |

### `isx project create`

Create a project template from `incus-spawn.yaml`, the file in a project's directory that names its parent template, its repositories and its pre-build command.

```shell
isx project create <name> [options]
```

| Option | What it does |
|--------|--------------|
| `--config <path>` | Path to `incus-spawn.yaml` (default: detected from the current directory) |

A project name follows the same rule as a template's name, since isx builds it as `<name>-rebuilding` first.
Re-creating an existing template builds the new one alongside it and replaces it only once the build succeeds.
If a repository fails to clone or the pre-build fails, the command exits non-zero, deletes the incomplete build and keeps the previous template.

### `isx project update`

Update an existing project template: its packages, repos and dependencies.

```shell
isx project update <name> [options]
```

| Option | What it does |
|--------|--------------|
| `--config <path>` | Path to `incus-spawn.yaml` (default: detected from the current directory; a detected file must name this template) |

The update runs in a copy that replaces the template only once every step succeeded.
If any step fails (system update, npm update, git fetch, pre-build), the command exits non-zero and keeps the template as it was.

## `isx proxy`

Manage the isx proxy, which adds your credentials to requests leaving an instance.

```shell
isx proxy <subcommand>
```

| Subcommand | What it does |
|------------|--------------|
| `start` | Start the proxy: through its service when one is installed and you give it only default options, otherwise in this terminal |
| `stop` | Stop the proxy, whether it runs as a service or you started it yourself |
| `restart` | Restart the proxy service |
| `status` | Show whether the proxy is running |
| `activity` | What each instance sent through the proxy: requests, in flight, bytes, model calls and tokens. `--by-domain` gives one row per domain, `--format=plain\|json` serves scripts |
| `install` | Install the proxy as a background service that starts automatically: at login, or at boot on Linux once lingering is on |
| `uninstall` | Stop and remove the proxy service |
| `logs` | Follow the proxy log in real time |
| `dump` | Run a pass-through proxy for host-side traffic capture |

### `isx proxy start`

Start the proxy.

```shell
isx proxy start [options]
```

| Option | What it does |
|--------|--------------|
| `--port <port>` | Port the proxy serves instances on (default: `18443`) |
| `--health-port <port>` | Port of the proxy's health check (default: `18080`) |
| `--gateway-ip <ip>` | The bridge address, where instances reach the proxy, for when Incus cannot report it |
| `--debug` | Log every API request and response in full, to inspect the traffic |

On Linux, `--gateway-ip` must be the bridge's own address, which is where every `isx` command looks for the proxy.

When the bridge can be read, the value must be exactly the bridge's gateway address.
When the bridge cannot be read, the value must be a private (RFC 1918) or loopback address that matches the gateway `isx init` recorded, if init recorded one.

On macOS, the value must be the host's VM-facing bridge address.

### `isx proxy dump`

Run a pass-through proxy for host-side traffic capture.

```shell
isx proxy dump [options]
```

| Option | What it does |
|--------|--------------|
| `--port <port>` | Local HTTP port (default: `19080`) |

## `isx doctor`

Diagnose host, proxy, VM and tunnel health, and offer to fix the problems found.

```shell
isx doctor [options]
```

| Option | What it does |
|--------|--------------|
| `--deep` | Run per-instance checks (DNS, TLS, resolv.conf) |
| `--bundle` | Collect findings and logs into a support archive (.tar.gz); implies `--deep` |
| `--explain` | Ask an AI model for a first diagnosis of the material `--bundle` collects (uses AI tokens from your account); implies `--deep` |
| `--account <namespace>=<account>` | With `--explain`, the account that answers, as for `isx ask` |
| `--format=<format>` | `table` (the default), `plain` or `json`; not with `--bundle` or `--explain` |

Each finding carries a mark:

| Mark | Meaning |
|------|---------|
| `✓` | Healthy |
| `⚠` | A warning, which you should check |
| `✗` | Broken |
| `·` | A note, which does not affect the exit code |

On a Linux host at the kernel's defaults, doctor offers to hold changes in memory for up to 10 minutes before writing them.
That applies to every program on the host, and writes less to disk.
A crash can then lose what a program did not flush in those minutes.
[Host write tuning](CONFIGURATION.md#host-write-tuning) says how a no is kept.

A fix in a base image reaches only instances built after it.
So doctor notes the templates on an older base image than a rebuild would use, and the instances branched from them.
That is a note, not an issue to address, unless the older release lacks a known fix a rebuild would bring, such as the network watchdog one.

`--bundle` creates an archive to attach to a GitHub issue.
isx redacts credentials before it writes anything, and `REDACTIONS.txt` in the archive lists what it removed.

`--explain` sends the findings and the archive's redacted files to the account `isx ask` would ask, which is billed for it.
The answer lists the likely causes, the command to run next and the repository a fix belongs in.

The AI model may look things up in the isx documentation before it answers.
Each request this takes sends all of those files again, and is billed.
isx prints the size and the most requests before it sends anything, and asks first when the size is over 100 KB.

The answer is a suggestion, so check it before acting on it.

## `isx clean`

Remove cached data, state or configuration.

```shell
isx clean <subcommand> [options]
```

| Subcommand | What it does |
|------------|--------------|
| `cache` | Remove cached downloads, registry blobs and build caches, and the DNF cache volume in the storage pool |
| `state` | Remove VM state, logs and appliance artifacts |
| `config` | Remove configuration, SSH keys and the CA certificate |
| `pool` | Reclaim space from the storage pool: failed builds, workshop instances that you kept, unused images, DNF cache |
| `dnf` | Remove only the DNF cache volume that builds of your own templates share; the next build downloads its packages again |
| `all` | Remove cache, state and configuration, and on Linux the DNF cache volume |

All subcommands accept these options:

| Option | What it does |
|--------|--------------|
| `--dry-run` | Show what would be deleted without deleting |
| `--skip-confirmation` | Skip the confirmation prompt |

`isx clean config` and `isx clean all` also accept `--no-backup`.

Neither deletes a Git checkout in `~/.config/incus-spawn/`, such as the templates repository `isx init` clones there.
They also keep a directory that `searchPaths` in `config.yaml` names.

Before they delete anything, they write what they will delete from `~/.config/incus-spawn/` to `isx-config-backup-<date>-<time>.tar.gz` in the current directory.
That file holds your credentials, your SSH keys and the CA key, so delete it when you no longer need it.
Pass `--no-backup` to skip the backup.
`--skip-confirmation` only answers the question, so the backup is still written.

On macOS, `isx clean state` keeps the VM's data disk, with every instance, template and image, unless you pass `--delete-instances`.
It refuses to run while the VM runs: stop the VM first with `isx vm stop`.
Run `isx init` afterwards: the VM needs the appliance again before it boots on the kept disk.

On Linux, `isx clean state` and `isx clean all` keep the zmx sessions directory of each running instance, so you can still open a shell in it.

`isx clean cache` and `isx clean all` refuse to run while isx builds or updates a template or downloads a file, because that work needs the cache.
Run them again once it is done.

Every `isx clean` that deletes isx's directories leaves isx's lock files in them, since another isx process may hold one.
They are empty files, so a directory can remain with nothing else in it.

`isx clean pool --base-images` also removes the downloaded base images, which the next build downloads again.

`isx clean all` does not delete any Incus template or instance unless you pass `--delete-instances`, which on macOS also deletes the VM's data disk.
Like `isx clean state`, it refuses to run while the VM runs.

## `isx reset`

Return isx to a freshly installed state.
It removes all instances and built templates, cached images and downloads, the proxy service, the VM on macOS, and all configuration, including SSH keys and the CA certificate.
It shows what it will remove and asks first.
Run `isx init` afterwards to set up again.

It keeps what you wrote, and backs up the configuration it deletes, as `isx clean config` does.
A Git checkout in `~/.config/incus-spawn/` and a directory that `searchPaths` names both stay.
The backup is written to the current directory before anything is destroyed, and a reset that cannot write it removes nothing.

Like `isx clean cache`, it refuses to run while isx builds or updates a template or downloads a file, and keeps isx's lock files.

```shell
isx reset
```

| Option | What it does |
|--------|--------------|
| `--skip-confirmation` | Skip the confirmation prompt |
| `--no-backup` | Do not write the backup of the deleted configuration |

## `isx vm`

Manage the VM that runs Incus on macOS; the command exists only there.

```shell
isx vm <subcommand>
```

| Subcommand | What it does |
|------------|--------------|
| `start` | Start the VM (creates the disk image on first run) |
| `stop` | Stop the VM with a graceful shutdown |
| `restart` | Stop and restart the VM, or start it if it is not running (keeps instances, stops running containers, applies pending appliance and `isx-vm` updates) |
| `status` | Show VM status and system diagnostics |
| `resize` | Grow the VM data disk that backs the storage pool |
| `reset` | Wipe the VM data disk: deletes every instance, template and cached image |
| `console` | Follow VM serial console output |
| `check-version` | Say whether the running appliance matches the installed version, and whether the VM runs the installed `isx-vm`; with `--quiet`, only when a restart would change either |

### When the VM stops answering

When isx cannot reach the VM, run `isx doctor` first.
It starts a stopped VM, and clears leaked connections in the VM's forwarder without a reboot, so running containers keep running.
It offers to restart the VM only when it finds neither of these causes, nor a shortage of memory in the VM.

When the instances together need more memory than the VM has, Incus can take too long to answer while they keep running.
`isx doctor` then says that the VM is short of memory and names the instances that use the most.
Wait, or end a build in one of them: a restart would stop them all.

A restart, by doctor or with `isx vm restart`, keeps your instances and templates.
It stops running containers, and applies any pending appliance update.
If the VM still does not answer, `isx vm console` follows its serial console, and `isx doctor --bundle` collects a support archive to attach to an issue.

**Last resort: `isx vm reset` deletes every instance, template and cached image in the VM, with any work stored only inside them.**
It asks first.
Rebuild your templates afterwards with `isx build --all`.

### Memory for the VM

All instances share the VM's memory.
[Memory for the VM on macOS](CONFIGURATION.md#memory-for-the-vm-on-macos) says how much it gets and how to change it.

### `isx vm stop`

Ask the guest to shut down, and wait up to 30 s for it.
The guest stops Incus and its instances and syncs the disks.

isx warns when the guest did not shut down and had to be stopped with signals, which loses the writes of the last few minutes.
That happens at every stop of an appliance from before the fix for [#881](https://github.com/Sanne/incus-spawn/issues/881), until `isx vm restart` applies a newer appliance.

A VM isx could not stop exits 1, with or without `--require-clean`.
With `--require-clean`, a stop that needed signals also exits 4.

### `isx vm restart`

Stop and restart the VM, applying any pending appliance updates.
It keeps instances and templates, but stops running containers.
When the VM is not running, it starts it, so the VM is up after every restart.
A VM whose launcher isx lost track of counts as running, and is restarted.

Before it stops the VM, it checks that `isx-vm` is installed and downloads a pending appliance.
If either fails, the VM keeps running.
It also restarts the proxy service when it runs another version or an older config, as every start of the VM does.

```shell
isx vm restart [options]
```

| Option | What it does |
|--------|--------------|
| `-y`, `--yes` | Skip the confirmation prompt |

### `isx vm resize`

Grow the VM data disk that backs the storage pool.

```shell
isx vm resize <size>
```

| Option | What it does |
|--------|--------------|
| `-y`, `--yes` | Skip the confirmation prompt |

The size, such as `100G`, must be larger than the current disk: the disk only grows.

### `isx vm reset`

Wipe the VM's storage pool, for when the pool cannot be repaired, as with orphaned subvolumes reported by `isx doctor`.

```shell
isx vm reset [options]
```

| Option | What it does |
|--------|--------------|
| `-y`, `--yes` | Skip the confirmation prompt |

It deletes every instance, template and cached image.
isx starts a stopped VM to list them and asks before it deletes them, and without a terminal it needs `--yes`.
Rebuild your templates afterwards with `isx build --all`.

## `isx ask`

Ask an AI model any question about isx; it uses AI tokens from your account.
It answers with an Anthropic API key, Claude on Vertex AI, an OpenAI API key or a Gemini API key.

A Claude subscription does not answer, since its token works only in Claude Code.
Without such an account, `isx ask` offers to add one at a terminal, and otherwise names `isx account add`.
Claude Max and Team plans include [monthly API credits](https://platform.claude.com/docs/en/about-claude/api-credits-for-subscribers) that pay for an Anthropic API key.

```shell
isx ask <question...>
```

| Option | What it does |
|--------|--------------|
| `--with-templates` | Include your template and tool definitions in what the AI model reads |
| `--account <namespace>=<account>` | Ask this account, such as `claude=work` or `gemini=free` |

isx asks the account that last answered, so an account you name once with `--account` is asked from then on.
With no answer yet, it asks a Claude account with an API key or Vertex AI first, your default if it is one, then OpenAI's, then Gemini's.

An account named with `--account` that is missing, cannot answer or fails is an error, and isx does not ask another one instead.
That error names the other accounts that can answer.

Without `--account`, isx names an account that fails, such as one whose quota is used up.
At a terminal, it then offers to ask another account, or to add one when there is no other.
It asks another account only after your yes, since that account is billed.
Without a terminal, the error names the `--account` to pass, or `isx account add`.

An answer is AI-generated and can be wrong, so isx asks the AI to end the answer with the documentation sections the answer relies on: check the answer against them.
A note on stderr says so after every answer, and stdout holds only the answer.

## `isx mcp`

Serve isx to an agent on this host over the Model Context Protocol, on stdio.
The agent starts it, not you, once `isx mcp register` registered it:

```shell
isx mcp register claude
```

See [Delegating from an agent on your host](MCP.md#delegating-from-an-agent-on-your-host-mcp) for what it offers and how to approve templates.

`isx mcp --caller-instance <name>` serves an instance branched with `--mcp-client` instead.
The proxy runs this command for each connection that instance makes to `https://mcp.isx.internal/mcp`, as [a coordinator in an instance](MCP.md#a-coordinator-in-an-instance).

### `isx mcp setup`

Run the "Agent Access over MCP" step of `isx init` alone: approve the templates agents may use, and register `isx mcp` with Claude Code when it is installed.
It asks the same questions and writes the same `mcp.yaml`.

```shell
isx mcp setup
```

It needs a terminal, and takes no option naming a template.
Without a terminal it does not change `mcp.yaml` and exits 1, since approving templates is a step for you, not for an agent.
It also exits 1 when it cannot read `mcp.yaml` or Claude Code's configuration, or cannot save your answers.

### `isx mcp register`

Register `isx mcp` with Claude Code, Codex or opencode, through that agent's own `mcp add` command.

```shell
isx mcp register claude
isx mcp register codex
isx mcp register opencode
```

It replaces an existing `isx` entry, and exits 1 when the agent is not installed or its command fails.

On Linux the entry runs the server through `sg incus-admin` when the host has `sg` and you are in that group.
An agent started before you joined the group then still reaches Incus.
Without `sg` the entry is plain, and the agent reaches Incus once you start it again from a new login.

### `isx mcp config`

Print the entry that starts `isx mcp`, as the `mcpServers` JSON most MCP clients take in their settings.

```shell
isx mcp config
```

It names the installed `isx` by its full path and does not change any file.
On Linux its command is `sg` with `incus-admin`, as `isx mcp register` writes it, when the host has `sg` and you are in that group.
Paste it into the settings of an agent other than Claude Code, Codex and opencode, such as Cursor or Gemini CLI.

## `isx completion`

Print a shell completion script.

```shell
isx completion [<shell>]
```

| Option | What it does |
|--------|--------------|
| `--install` | Print installation instructions instead of the script |

Supported shells: `bash` (the default), `zsh`, `fish` and `pwsh`.

Every script asks isx itself on every TAB, so it offers only the commands this platform has.
It completes instance names, templates, tools, accounts and option values such as `--format`.
Add `isx completion pwsh | Out-String | Invoke-Expression` to your `$PROFILE` to load the PowerShell one.

The scripts also complete `<namespace>=<account>` for `isx branch --account` and `isx account set`, and the namespaces for `isx account unset`.
For `isx account add` they offer each credential by namespace and by tool, such as `github` and `gh`.
They offer names only, never credentials.
The zsh, fish and PowerShell scripts mark each namespace's default account; bash does not show descriptions.

## Scripting isx

Query commands print `plain` and `json` output that a script can rely on, and exit codes that say what happened.

Query commands take `--format=table|plain|json`: `isx init --plan`, `isx list`, `isx overview`, `isx templates [list]`, `isx templates validate`, `isx tools list`, `isx tools show`, `isx tools validate`, `isx validate`, `isx account list`, `isx account show`, `isx agent`, `isx workshop list`, `isx proxy status`, `isx proxy activity`, `isx doctor`, `isx vm status` (macOS), `isx update-base --list` and `isx branch`.
`isx templates new --from` and `isx tools new --from` take it too, for the check's findings.

### Formats

- `table` is for people.
  It may change in any release, so do not parse it.
- `plain` prints one record per line, its fields tab-separated, with `-` for an empty field.
  There is no header, padding, colour or glyph, and no results means no output.
- `json` prints an array of objects, or one object for a command about one thing (`tools show`, `proxy status`, `vm status`, `branch`).
- Both `plain` and `json` are stable.
  Fields may be added at the end, but are never renamed, removed or reordered.

### Choosing fields

`isx agent` and `isx workshop list` take `--fields`, in every format.
A field has the same name everywhere: the table writes `read_requests` as `READ REQUESTS`.

`--fields` prints exactly the fields you list, in that order: `isx workshop list --fields=instance,updated` prints those two and no other.
Without `--fields`, `plain` and `json` print every field, and the table prints the ones most people need.

In a script, name the fields you read: `plain` then prints those columns alone, whatever fields a later release adds.
An unknown name is an error that lists the names the command has.

### Values

- A list value is an array in `json`, and its elements joined by `,` in `plain`.
- An absent value is `null` in `json` and `-` in `plain`.
- Sizes are in bytes.
- Times are ISO-8601 with their offset: `2026-10-05T12:34:56+02:00`, or `2026-10-05T12:34:56Z` on a host whose zone is UTC, so match both forms.
- An instance stamped by an older isx release may carry only a date, which prints as an ISO-8601 date (`2026-09-01`).
  A time isx cannot read is `null`.

### Control characters

Neither format lets a value write a control character to your terminal.
A value can hold one: an instance stamp set by hand with `incus config set` can carry an escape sequence.

- `plain` keeps each record on one line and safe to print, so every control character in a value becomes a space.
  The original characters are then lost.
- `json` keeps every value unchanged, writing each control character as a JSON escape that any JSON parser turns back into the original.
  Read `json` when you need a value exactly.

The characters `plain` replaces and `json` escapes:

- the C0 controls U+0000 to U+001F, tab, line feed, carriage return, backspace, form feed and ESC among them;
- DEL;
- the 8-bit controls U+0080 to U+009F;
- U+2028 and U+2029;
- the bidirectional embeddings, overrides and isolates U+202A to U+202E and U+2066 to U+2069, which would make your terminal show the rest of the line out of order.

`json` writes `\t`, `\n`, `\r`, `\b` and `\f` for tab, line feed, carriage return, backspace and form feed, and `\uXXXX` for every other one.

### Output streams

- Results go to stdout.
  Errors and diagnostics go to stderr, so stdout holds only results.
- Commands that act (`build`, `branch`, `destroy`, ...) report their steps on stdout and their warnings and notes on stderr.
- A status command's report is its result in every state: `isx proxy status` prints it on stdout whether or not the proxy is healthy, and the exit code says which.
- When isx cannot read what Incus answered, the command fails with exit 1 and the reason on stderr.
  It never prints an empty result.

isx writes colour, clickable links and animated progress only when stdout is a terminal.
When stdout is redirected or piped, or `NO_COLOR` is set to a non-empty value, neither stdout nor stderr holds escape sequences.

isx cannot tell whether stderr alone is a terminal, so `isx build tpl-minimal 2>build.log` run from a terminal still colours the warnings in `build.log`.
For a clean log, redirect both streams or set `NO_COLOR=1`.

### Fields of `isx list`

`isx list` prints `name`, `status` (`running`, `stopped`, ...), `ipv4`, `parent`, `runtime` (`container` or `virtual-machine`), `created`, `mcp_state`, `mcp_purpose`, `base_image`, `owner`, `owner_id`, `mcp_client`, `purpose`, `workshop_session`, `rex_tailscale_url`, `mcp_holder` and `mcp_holder_client`, in that order.
`mcp_state` and `mcp_purpose` are `null` (`-`) unless an [`isx mcp`](MCP.md#delegating-from-an-agent-on-your-host-mcp) session made the instance.
`mcp_purpose` is then what the agent said the instance is for, or `null`, and `mcp_state` is one of:

| `mcp_state` | Meaning |
|-------------|---------|
| `held` | A session holds it |
| `orphaned` | Its session ended and nobody has adopted it yet |
| `kept` | An agent handed it to you with `keep_instance` |

`mcp_holder` is the session that holds the instance, or held it last when `mcp_state` is `orphaned` or `kept`.
It is `isx instance <name>` for a [coordinator](MCP.md#a-coordinator-in-an-instance), and `isx mcp pid <pid>` for a session on your computer.
The pid is that of the `isx mcp` process, which has ended when its session has.

`mcp_holder` is `null` when isx cannot tell which session it was.
`mcp_holder_client` is the name that session's MCP client gave, such as `claude-code`, or `null`.

`base_image` is the base image release the instance was built from, such as `fedora-44-20261001`.
It is `null` when Incus recorded none, as for an instance built from an image of your own.
A fix in a base image reaches only instances built after it, and `isx doctor` names the ones a rebuild would move to a newer release.

`purpose` is what a person wrote with `isx branch --purpose` or `isx purpose`, or `null`.
`owner` and `owner_id` are the external tool that controls the instance and its handle for it, as `isx branch --owner` and `--owner-id` stamped them, or `null`.
The table shows the owner in its `OWNER` column, which also says who holds an instance that [`isx mcp` made](MCP.md#names-and-the-owner-column).

`mcp_client` is `true` for a [coordinator](MCP.md#a-coordinator-in-an-instance), an instance that may drive isx over MCP.
What it may control depends on its template's definition, which `isx list` does not read; the TUI's instance details show it.

`workshop_session` is the id of the workshop session an instance serves, or `null`.
The table shows `workshop` in the `OWNER` column of such an instance.

`isx workshop list` prints `session`, `instance`, `state` (`open`, `kept`, `gone` or `unknown`), `instance_status`, `proposals`, `read_requests`, `created` and `updated`, in that order.

`rex_tailscale_url` is where your other Tailscale devices reach the instance's Rex, or `null` ([Rex on your other devices](CONFIGURATION.md#rex-on-your-other-devices)).

For names alone, use `isx list -q`:

```shell
for name in $(isx list -q --status=stopped); do isx destroy "$name" --skip-confirmation; done
isx list --format=json | jq -r '.[] | select(.parent == "tpl-java") | .name'
```

### Fields of the other commands

The fields of each command, in order:

| Command | Fields |
|---------|--------|
| `isx init --plan` | one record per step: `step`, `title`, `state`, `who`, `asks`, `changes`, `commands`, `sudo_commands`, `files`, `note`, `purpose`, `check_commands`, `sudo_script` ([`isx init`](#isx-init) says what they mean) |
| `isx templates` | `name`, `parent`, `source`, `description`, `built`, `built_at`, `version_outdated`, `definition_changed`, `parent_rebuilt` |
| `isx tools list` | `name`, `source`, `description` |
| `isx tools show <tool>` | `name`, `description`, `source`, `feature`, `requires`, `packages`, `parameters`, `actions` (labels), `downloads` (URLs), `proxy_domains`, `architectures` |
| `isx tools validate` | `name`, `path`, `valid`, `findings` (each `severity`, `message`) |
| `isx tools new --from` | `name`, `path`, `valid`, `findings` (each `severity`, `message`), `written` |
| `isx account list` | one record per account: `namespace`, `account`, `description`, `default`, `problem`, `pinned_by`, `following` |
| `isx account show <instance>` | one record per namespace: `namespace`, `account`, `description`, `chosen_by`, `chosen_in`, `template`, `template_account`, `problem`, `identity_pending`, `template_problem` |
| `isx agent` | one record per agent: `agent`, `title`, `preferred`, `on_host` |
| `isx proxy status` | `status`, `version`, `git_sha`, `runtime`, `dns_overrides`, `drift`, `auth_error`, `health_endpoint`, `mitm_port`, `service_installed`, `managed_by`, `restart_helps`, `check_error`, `pid`, `pid_owner`, `foreign_holder`, `display_version`, `incus_error`, `config_unreadable` |
| `isx proxy activity` | one record per instance: `instance`, `counting_since`, `requests`, `in_flight`, `last_activity_at`, `request_bytes`, `response_bytes`, `model_requests`, `model_in_flight`, `last_model_request_at`, `last_model_response_at`, `input_tokens`, `output_tokens`, `cache_read_input_tokens`, `cache_creation_input_tokens`, `identified_by_proof`, `refused_proofs`, `refused_address_misses`, `registry_stale`, `unplaced_running`, `last_address_miss_at`, `throttled_domains`, `upstream_refusals`, `served_unconfirmed` |
| `isx doctor` | one record per check: `level`, `label`, `detail`, `remediation` |
| `isx vm status` | `running`, `pid`, `rest_api` (always empty since the launcher replaced vfkit), `log`, `appliance`, `appliance_pending`, `vsock_connections`, `incus_reachable`, `incus_error`, `vsock_connections_high`, `launcher`, `control_socket`, `launcher_pending`, `memory_mib`, `memory_configured_mib` |
| `isx update-base --list` | newest first: `tag`, `date`, `latest`, `current`, `pinned`, `listed` |
| `isx branch <name>` | `name` |
| `isx validate` (`config.yaml` and `mcp.yaml`) | `kind`, `path`, `valid`, `findings` (each `severity`, `message`) |
| `isx templates validate`, `isx templates new --from` | `name`, `path`, `valid`, `written`, `findings`, `reach` |

For `isx tools new --from`, `path` is where the tool is stored, or would be, and `valid` is false on any error, such as a name that another tool or file already has.

The sections below explain the fields that need an explanation.

#### `isx templates` fields

| Field | Meaning |
|-------|---------|
| `source` | `built-in` or the file |
| `version_outdated` | Built by another isx version |
| `definition_changed` | Its definition or a tool it uses changed since it was built |
| `parent_rebuilt` | Its parent was built after it, and it was copied from the parent |

`parent_rebuilt` is never set for a VM whose parent is a container, or the reverse, because isx builds such a template from the definitions and does not copy the parent.
`version_outdated`, `definition_changed` and `parent_rebuilt` are `null` for a template that is not built.
Everything from `built` on is `null` when Incus could not be asked, with the reason on stderr.

`isx build --out-of-sync` builds the templates that are not built, rebuilds those with `version_outdated`, `definition_changed` or `parent_rebuilt`, and rebuilds the descendants of every template it builds.

#### Template check fields

`isx templates validate` and `isx templates new --from` print one object in `json`.

| Field | Meaning |
|-------|---------|
| `name` | The name the definition gives, or `null` when it gives none |
| `path` | The file checked, or the file `--from` writes |
| `valid` | Whether the definition has no error |
| `written` | Whether `--from` stored it; always `false` for `validate` |
| `findings` | Each with `severity` (`error` or `warning`), `field` and `message` |
| `reach` | What it reaches beyond its instance, each with `kind`, `field` and `detail` |

A finding's `field` is the key at fault, such as `parent`, `repos[1].depth` or `coordinator.control-over`.
It is `null` when the file does not parse at all.
A `reach` entry's `kind` is `host-image` (a `file://` base image), `kvm` (`type: kvm`), `host-resource`, `host-source`, `gui`, `account` or `coordinator`.
Only the definition's own fields count, not its parent's.

`plain` prints one line per finding, `<severity> <field> <message>`, then one per reach, `reach <field> <detail>`, tab-separated.

#### `isx account list` fields

| Field | Meaning |
|-------|---------|
| `problem` | `incomplete`, or `not-configured` for an account only a pin names |
| `pinned_by` | The instances pinned to the account |
| `following` | The instances that follow the default |

`pinned_by` and `following` are `null` when Incus could not be asked, with the reason on stderr.
`plain` prints that as `-`, like an empty list, so read `json` to tell them apart.

#### `isx account show` fields

| Field | Meaning |
|-------|---------|
| `chosen_by` | `default`, `template`, `explicit`, `copied` or `unknown` |
| `chosen_in` | The template or instance it came from |
| `identity_pending` | The git identity the instance takes on its next start or shell, from its stamps |
| `template_problem` | Why the template's own choice cannot be used |

On that next start or shell, isx also fills in an identity missing from an instance whose template an older isx built, but `identity_pending` does not list that identity.

#### `isx --version` fields

| Field | Meaning |
|-------|---------|
| `display_version` | The version as people read it and as `isx --version` shows it, such as `0.6.0`, or `0.6.1-dev.2+3` for a development build |
| `version` | The version builds are compared by: the same for a release, a placeholder for a development build |
| `commit` | The Git commit isx was built from |
| `incus_client`, `incus_server` | How isx talks to Incus, and the version of the server that answered, `unknown` when none did |
| `runtime` | The Java VM isx runs on, or `native` with its GraalVM version for a native binary |

In `plain` the first field is the version people read, so `isx --version --format=plain | cut -f1` prints it alone.

#### `isx proxy status` fields

| Field | Meaning |
|-------|---------|
| `status` | `running`, `waiting_for_dns`, `not_running`, `stale_dns`, `stale_gateway`, or `unknown` when the state could not be checked |
| `drift` | One string |
| `managed_by` | `systemd`, `launchd` or `manual` |
| `restart_helps` | Whether restarting clears the drift; `null` without drift |
| `check_error` | Why the state is `unknown` |
| `pid`, `pid_owner` | The process of the proxy that answered, and its owner; `null` when it did not say |
| `foreign_holder` | Whether that proxy is not the installed service's process, while `managed_by` still names the service; `null` with no service |
| `display_version` | The running proxy's version as people read it, such as `0.5.0-dev.2+3` for a snapshot, where `version` is the version builds are compared by |
| `incus_error` | Why the proxy cannot read the instance list from Incus; `null` when it can. While it cannot, it injects no credentials. |
| `config_unreadable` | Why the proxy could not read `config.yaml`; `null` when it could. Until it can, it injects no account's credentials. |

The record is printed in every state, and the exit code follows the [exit codes](#exit-codes) table.
So `unknown` exits 1 like `not_running`: read `status` to tell them apart.

#### `isx proxy activity` fields

One record per instance the proxy knows, by name, then one whose `instance` is `null`: traffic from no known instance, which is the host or an address the proxy has not listed.

| Field | Meaning |
|-------|---------|
| `counting_since` | Subtract two reads only when both carry the same value |
| `requests`, `in_flight`, `last_activity_at`, `request_bytes`, `response_bytes` | All traffic, model calls included. `in_flight` counts an open WebSocket too; the byte fields are body bytes, counted as each request ends |
| `model_requests`, `model_in_flight`, `last_model_request_at`, `last_model_response_at`, `input_tokens`, `output_tokens`, `cache_read_input_tokens`, `cache_creation_input_tokens` | Model calls to `api.anthropic.com` alone, those the proxy moves to Vertex AI included. Calls to another provider, such as Codex's to OpenAI or Pi's Gemini calls on Vertex AI, count only in the row above |
| `identified_by_proof` | The instance's proof or secret alone named the instance, not its address; `null` on the unattributed record |
| `refused_proofs` | Proofs the proxy checked that did not match any proof isx gave an instance |
| `refused_address_misses` | Requests from an address that no instance has, whose proofs the proxy never checked |
| `registry_stale` | The proxy's last instance listing failed, or the one under way has hung |
| `unplaced_running` | Running instances with no traffic attributed |
| `last_address_miss_at` | The time of the last address miss |
| `throttled_domains` | Domains whose upstream answered 429 since the proxy started, which is the host's limit and no instance's |
| `upstream_refusals` | The 429s those domains answered |
| `served_unconfirmed` | Cached copies served without upstream's confirmation because of a 429 |

The last eight fields describe the proxy, not one instance: they are set on the unattributed record alone, and are `null` on the others.
The table ends with the refused proofs and a failed listing when there are any, and the unplaced instances when there are address misses.

It also names each domain that answered 429, with its counts, and `isx doctor` warns for 30 minutes after a domain's last 429.

With `--by-domain`, one record per instance and domain: `instance`, `domain`, `counting_since`, `requests`, `in_flight`, `last_activity_at`, `request_bytes`, `response_bytes`.
`domain` is an intercepted domain, a subdomain counted under it, or `(other)`.

It exits 1 when the proxy cannot be read.

#### `isx doctor` fields

`level` is `ok`, `note`, `warn` or `fail`.
`detail` and `remediation` are free text for people: key a script on `level` and `label`.
In a script format, isx does not offer or apply any fix, and `--bundle` cannot be combined with it.

#### `isx vm status` fields

| Field | Meaning |
|-------|---------|
| `appliance_pending` | The installed appliance a restart would apply |
| `launcher_pending` | The installed `isx-vm` a restart would start in place of the one running the VM, when the VM runs another one |
| `memory_mib` | The memory the running VM has |
| `memory_configured_mib` | The memory the next start gives the VM, from [`vm.memory`](CONFIGURATION.md#memory-for-the-vm-on-macos) or its default |
| `vsock_connections_high` | The in-VM forwarder may be leaking streams; `isx doctor` clears them without a reboot |

It exits 1 when Incus is unreachable.

#### `isx update-base --list` fields

| Field | Meaning |
|-------|---------|
| `latest` | The release tracking the latest follows: the newest of the built-in's line |
| `pinned` | The current release is pinned, so builds stay on it |
| `listed` | `false` for the current base image when it is not among the releases fetched |

The current base image is unlisted when it is older than every release fetched, unpublished or deleted.
It then gets a record of its own, last, with no `date`.
The `listed` field alone does not tell you the image's age.

#### `isx branch` fields

`isx branch <name> --format=plain` prints `name` alone.
Progress goes to stderr and no shell is opened, so `name=$(isx branch my-box --from tpl-java --format=plain)` captures the name.
`plain` never gains a field, so that this capture keeps working.

`--format=json` adds the fields a program needs to reach the instance:

| Field | Meaning |
|-------|---------|
| `name` | The new instance |
| `owner` | The `--owner` given, or `null` |
| `owner_id` | The `--owner-id` given, or `null` |
| `ssh_host` | The host to give `ssh`, or `null` when the template has no SSH server |
| `ssh_user` | The user to log in as |
| `ssh_port` | The port, always 22 |
| `ssh_identity_file` | The private key isx manages for its instances |
| `ssh_proxy_command` | The `ProxyCommand` that reaches the instance, starting it first if it is stopped |
| `project_root` | The directory a shell opens in |
| `mcp_client` | Whether the instance is a coordinator that may drive isx over MCP |
| `mcp_scope` | The templates such a coordinator may control, or `null` |

The SSH fields are `null` when the template does not install `sshd`, or when isx cannot create its SSH key.
isx creates the key before printing its path, and authorizes the key in the instance when the instance starts, so a `--no-start` branch is reachable once started.

A plain `ssh <name>` uses the instance's own Host block, which never starts a stopped instance.

### Exit codes

| Code | Meaning |
|------|---------|
| 0 | Success, including a listing with no results |
| 1 | The command failed, with the reason on stderr |
| 2 | The command line could not be parsed, with the usage on stderr |
| 3 | `isx proxy status` only: the proxy runs on an old bridge address |
| 4 | `isx vm stop --require-clean`: the VM is stopped, but with signals rather than a guest shutdown. `isx proxy status`: the proxy holding its ports is another user's |
| 75 | `isx init --no-sudo`: steps that need root are waiting in the script it names, for you to run |
| 76 | `isx init --format=json` or `plain`: it finished, but left steps only you can do, which its summary names |
| 78 | `isx proxy start` cannot run the proxy at all, such as when `isx-proxy` is not installed |
| 125 | `isx exec`: isx failed, not the command |

Exit 1 covers a value the command rejects (`--format=yaml`, `--status=frozen`), Incus unreachable, and the like.
`isx doctor` also exits 1 when a check fails, `isx vm status` when Incus is unreachable, and `isx proxy status` when the proxy is not running; that report is on stdout.

Exit 2 means an unknown option, an option missing its value or a stray argument.
For `isx proxy status` only, 2 also means the proxy is down but its DNS overrides are still active.
