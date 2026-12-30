# What differs from a stock Fedora install

An isx instance is a Fedora system with a few deliberate deviations.
This is where they are listed; a change to what an instance does that a Fedora user would not expect belongs here.
Some come from isx at build time, some from the `tpl-minimal` template, and some from the base image every template starts from.

| What differs | Why | Where |
| --- | --- | --- |
| The isx CA is a system trust anchor | The host proxy signs traffic to intercepted domains with it | `update-ca-trust` |
| Trust variables point runtimes at the system store | A runtime that ships its own root bundle does not read the system anchors | `/etc/profile.d/isx-env.sh`, `/etc/environment.d/00-isx-trust.conf`, `/etc/systemd/system.conf.d/00-isx-trust.conf` |
| JDK and `certifi` bundles are symlinks to the system store | A JDK or `certifi` from outside Fedora ships its own root bundle | `isx-trust-system.path`, `isx-trust-home.path`, `isx-trust` |
| Host CAs are installed beside the isx CA, and the host's distrusted CAs in the blocklist | A host behind TLS inspection, or an isx inside another isx | `host-ca: { propagate: true }` in `config.yaml`, off by default |
| `/tmp` is on disk | Instances restart often and agents clone into `/tmp`, so a `/tmp` in memory would lose their clones at each restart | `tmp.mount` masked in `tpl-minimal` |
| `agentuser` has passwordless sudo | The agent must be free to install what it needs | `/etc/sudoers.d/agentuser` |
| systemd-networkd with a static address | A branch has its address as soon as it boots, and the proxy identifies the branch by that address | `/etc/systemd/network/10-eth0.network`, `isx-network-watchdog.timer` |
| Unprivileged ICMP sockets are open to the group IDs inside the container's ID map, not to every group | Fedora's range names group IDs a container cannot map, so the kernel keeps its default and `ping` works only for root | `/etc/sysctl.d/60-isx-ping.conf` |
| isx writes `/etc/resolv.conf` and drops `resolve` from `nsswitch.conf` | Names resolve at the bridge address, `.local` names included | `/etc/resolv.conf`, `/etc/nsswitch.conf` |
| About twenty units are masked | An instance has no use for time sync, TPM, boot and update units | base image |
| SELinux is off | The filesystem is unlabelled; a VM that enforces SELinux blocks the Incus agent, so isx cannot reach the VM | `/etc/selinux/config` |
| No documentation files, English locale only | A smaller image | base image, build-time `dnf` |
| dnf has no plugins until a template enables a COPR repo | A smaller image; `dnf copr` comes with the first COPR repo | base image, build-time `dnf` |
| Every instance has its own machine ID | Branches are copies of one template, so they would otherwise share its ID | `/etc/machine-id` |
| Generated agent instructions, stored once | Each installed agent reads them at the path it reads instructions from, which is a hardlink to the one file | `/etc/isx/agent-instructions.md`, `/etc/isx/agent-instructions.paths` |
| With a template remote that names `{github.login}`, a record of those remotes | isx fills each one in from the instance's GitHub account whenever that account changes | `/etc/isx/repo-remotes` |
| With Pi or opencode, an `AGENTS.md` at the filesystem root | Pi reads context from every directory above its own, so isx puts its instructions at the root and `~/.pi/agent/AGENTS.md` stays yours; opencode's settings name the same file | `/AGENTS.md`, a link from the `pi` or `opencode` tool |
| With Pi, an isx footer extension | Pi's footer names isx and the instance, as Claude Code's status line does | `/etc/isx/pi/isx-status.ts`, listed in `~/.pi/agent/settings.json` by the `pi` tool |
| With Codex CLI, system requirements | Codex adds them to your own instructions, so `~/.codex/AGENTS.md` and `~/.codex/config.toml` stay yours | `/etc/codex/requirements.toml`, written by the `codex` tool |
| With Antigravity CLI, an isx rule | Antigravity CLI loads every rule in its global rules directory, so your own `~/.gemini/GEMINI.md` and `AGENTS.md` stay yours | `~/.gemini/config/rules/isx.md`, written by the `antigravity` tool |
| With Antigravity CLI, an isx status line script | Antigravity CLI's footer names isx and the instance, as Claude Code's status line does | `/etc/isx/antigravity/statusline.sh`, set as `statusLine` in `~/.gemini/antigravity-cli/settings.json` by the `antigravity` tool |
| With Codex or Antigravity CLI, an MCP bridge | Neither can read the instance secret from its file in its MCP config, so the bridge reads it when it sends each request, and for Antigravity CLI a token when agy starts it | `/usr/local/lib/isx/mcp-bridge.cjs`, written by the `codex` and `antigravity` tools |
| With Antigravity CLI on a Google account, a login script keeps its token file holding placeholders | Antigravity CLI reads its sign-in from a file when there is no keyring, and the proxy holds the session | `/etc/profile.d/isx-zz-antigravity.sh`, written by the `antigravity` tool |
| With Gemini CLI, an isx extension | Gemini CLI loads the extension's context beside your own `~/.gemini/GEMINI.md`, which stays yours | `~/.gemini/extensions/isx/`, a manifest and a copy written by the `gemini-cli` tool |
| With Claude Code, its managed policy | Claude Code loads it before your own `CLAUDE.md` files, which stay yours | `/etc/claude-code/CLAUDE.md`, a link from the `claude` tool |
| With rootful Podman, a tmpfs over `/dev/.incus-mounts` | Podman's privileged mode reads every directory under `/dev`, and the instance's root cannot read Incus's own one there | `isx-podman-incus-mounts.service`, written by the `podman` tool |
| With Docker, Docker's repository and its signing key, and `iptables` provided by `iptables-nft` | Docker Engine comes from Docker's own builds, checked against a key isx holds, and Docker cannot set up its network with legacy iptables in an instance | `/etc/yum.repos.d/docker-ce.repo`, `/etc/pki/rpm-gpg/docker-ce.asc` and the `iptables` alternative, written by the `docker` tool |
| With nested-isx, the incus-spawn COPR repository, Incus and isx set up as on a host, and agentuser lingers | The instance runs an isx of its own, whose builds stay in the instance, and its proxy runs in agentuser's systemd user manager from boot | `/etc/yum.repos.d/`, `/var/lib/systemd/linger/agentuser` and what `isx init` writes, from the `nested-isx` tool |
| With wldk, a desktop launcher | labwc manages Wayland and X11 windows inside the terminal without a host display | `~/.local/bin/wldk`, `/usr/local/bin/wldk-desktop` and `/usr/local/lib/isx/wldk-start` |
| With Rex, agentuser lingers and its Rex server starts at boot with a session | The host's Rex finds the instance's server and a session in it, and both outlive every login | `/var/lib/systemd/linger/agentuser`, `rex.socket` and `isx-rex-session.service` enabled globally in `/etc/systemd/user/` by the `rex` tool |
| With the IntelliJ backend, a clone whose prime runs `idea-warm-up` ignores the IDE's project files | The warm-up opens the project as Gateway would, and its `.idea/` and `*.iml` files would show as changes in every branch | that clone's `.git/info/exclude`, written by `idea-warm-up` from the `idea-backend` tool |
| A system Git credential helper for `https://github.com` | Plain Git presents the instance's GitHub proof token, which the proxy swaps for the real token, even outside a login shell | `/etc/gitconfig`, written when isx gives an instance its credentials and by the `gh` tool |
| With GitHub Enterprise Server, a system Git credential helper for the server, and the server and github.com in gh's hosts | Plain Git presents the instance's proof token to the server its account names, and gh knows both hosts without a token stored for either | `/etc/gitconfig` and `~/.config/gh/hosts.yml`, written by the `gh-enterprise` tool |
| With `git-identity` in `config.yaml`, a system Git identity | Agents with no GitHub account have a name to commit under; a GitHub account's identity in `~/.gitconfig` overrides it | `/etc/gitconfig`, written by the build |
| `dnf history` lists `libeatmydata` installed by the build or an update, though the package is gone | Their package installs skip their disk flushes, and each removes the library it installed before it ends | build-time `dnf`, removed with `rpm -e` |
| The root is mounted `noatime` | Reading a file in a branch does not write its metadata to the branch's disk | a VM's `/etc/fstab`, a container's `raw.lxc` mount hook, run by the host |
| A VM's `dnf` refuses kernel packages | The VM boots the image's own kernel | `/etc/dnf/libdnf5.conf.d/isx-kernel.conf` |

## Trust

Traffic to intercepted domains passes through the host proxy, which presents certificates signed with the isx CA.
The CA is installed in the system anchors as `/etc/pki/ca-trust/source/anchors/isx-<sha256>.crt` (`update-ca-trust`), so everything that reads the system store trusts it.

A runtime that ships its own root bundle does not read the system store, so isx binds the runtime to the system store, through the environment or by replacing its bundle file.
isx does not turn off verification anywhere: every runtime still verifies chains and hostnames, against the system store.

### Environment bindings

Every login shell (`/etc/profile.d/isx-env.sh`) and systemd user session (`/etc/environment.d/00-isx-trust.conf`) gets these variables.
So does every system service, through the system manager's `DefaultEnvironment=` (`/etc/systemd/system.conf.d/00-isx-trust.conf`).

| Variable | Value |
| --- | --- |
| `SSL_CERT_FILE`, `REQUESTS_CA_BUNDLE`, `CURL_CA_BUNDLE`, `PIP_CERT`, `NODE_EXTRA_CA_CERTS`, `CARGO_HTTP_CAINFO`, `AWS_CA_BUNDLE`, `NIX_SSL_CERT_FILE` | The system bundle, `/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem` |
| `SSL_CERT_DIR` | The bundle's hashed directory beside it |
| `DENO_TLS_CA_STORE` | `system` |
| `UV_NATIVE_TLS` | `1` |

A value already exported, or set by the template or a tool, takes precedence in a login shell.
In a systemd user session any other `environment.d` file overrides isx's drop-in, because the drop-in is named `00-isx-trust.conf` and sorts first.
`~/.config/environment.d/10-mine.conf` is such a file.

For a system service, a unit's own `Environment=` overrides a variable, and so does a later `system.conf.d` file such as `10-mine.conf`.
A change to `system.conf.d` reaches a service when the service next starts after a `systemctl daemon-reload` or a restart of the instance.

Java is never bound through a variable: `JAVA_TOOL_OPTIONS` prints a "Picked up" line that breaks tools parsing `java -version`.

### File bindings

isx replaces a JDK's `lib/security/cacerts` and an installed Python `certifi`'s `site-packages/certifi/cacert.pem` with a symlink to the system store (`/etc/pki/ca-trust/extracted/java/cacerts`, `/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem`).
The `certifi` copy a package vendors under `site-packages`, pip's included, is bound the same way; a source checkout is never touched.
Such a runtime then trusts the Fedora/Mozilla root set plus the isx CA instead of its vendor's bundle.

Fedora's own JDK and `python3-certifi` already use the system store, so this changes only a runtime from outside Fedora.

The build binds what the image already carries.
After that, two systemd path units watch the directories where runtimes are installed and bind each new runtime within seconds, and no process stays running to do it.

| Unit | Runs as | Watches |
| --- | --- | --- |
| `isx-trust-system.path` | root | `/usr/lib/jvm`, `/opt`, `/usr/local` |
| `isx-trust-home.path` | `agentuser` | `~/opt`, `~/.jdks`, `~/.sdkman/candidates/java`, `~/.gradle/jdks`, `~/.jbang/cache/jdks`, `~/.local/share/mise/installs/java`, `~/.asdf/installs/java` |

A watch is not recursive, so it sees a runtime when the runtime is installed directly in one of those directories.
Each watched directory costs one inotify instance.

A watch binds a new runtime shortly after the runtime is installed, so a command that downloads a JDK and uses it at once can run the JDK before the watch binds it.
In a template's prime, isx then binds the new runtime and runs the failed prime command again (see [Templates](TEMPLATES.md#runtimes-a-prime-downloads)).
Elsewhere, run `isx-trust` and repeat the command.

`isx-trust` binds runtimes by hand, for a runtime a watch missed or a runtime outside the watched directories.
You can run it again safely: it skips what is already bound, and it uses `sudo` only where it cannot write.

When `isx-trust` leaves a runtime unbound, it says which runtime and why, and exits with a non-zero status.
A watch's run that does so shows as a failed `isx-trust-system.service` or `isx-trust-home.service`.

| Command | Binds |
| --- | --- |
| `isx-trust` | Every runtime in the watched directories above |
| `isx-trust <dir>...` | Every runtime under each directory |

```sh
isx-trust ~/tools/jdk-21
isx-trust ~/project/.venv
```

The symptoms of an unbound runtime are `certificate_unknown`, `PKIX path building failed` or `CERTIFICATE_VERIFY_FAILED`, and the generated agent instructions name `isx-trust <dir>` as the fix for them.

### Host CAs (opt-in)

Host CA propagation is for a host behind TLS inspection, or an isx inside another isx: the outer proxy's CA must be trusted for the domains the inner one does not intercept.
It is off by default, and while it is off instances trust only the isx CA beside Fedora's roots.
To turn it on, put this in `~/.config/incus-spawn/config.yaml`:

```yaml
host-ca:
  propagate: true
```

With that, isx installs the host's own CAs beside the isx CA in every instance, of every template, as `isx-<sha256>.crt`.
It reads them from each distro's directory for added CAs, wherever one exists on the host:

| Host | Directories |
|---|---|
| Fedora, RHEL | `/etc/pki/ca-trust/source/anchors/`, `/usr/share/pki/ca-trust-source/anchors/` |
| Debian, Ubuntu | `/usr/local/share/ca-certificates/` and its subdirectories, `*.crt` files only |
| Arch | `/etc/ca-certificates/trust-source/anchors/`, `/usr/share/ca-certificates/trust-source/anchors/` |
| SUSE | `/etc/pki/trust/anchors/`, `/usr/share/pki/trust/anchors/` |

In an `anchors/` directory isx reads the `.crt` and `.pem` files.
It does not read a distro's bundle of public roots, so an instance keeps Fedora's own.

A certificate in the host's p11-kit blocklist is distrusted in every instance too.
isx reads each `blocklist/` or older `blacklist/` directory beside those `anchors/` directories, and leaves a CA listed there out of instances.

It writes each listed certificate to the instance's `/etc/pki/ca-trust/source/blocklist/` as `isx-<sha256>.crt`, so a Fedora root the host distrusts is distrusted there as well.
The isx CA is the exception: isx warns and keeps trusting it, since the proxy cannot work without it.

On macOS, isx reads none of these directories.
The CAs an administrator trusts for SSL in the Keychain are installed instead, the same ones isx itself trusts there.
They are trusted for TLS alone, as the Keychain trusts them.

A CA that only your own trust settings trust, not an administrator's, is not installed, and neither is one the Keychain denies.
A deny does not remove the instance's own Fedora roots, though.

isx copies only certificates from the host to an instance, re-encoded from each file; it refuses an anchor file holding anything else, such as a private key, with a warning.

Builds install this set of certificates.
A branch, `isx shell`, `isx run` and the TUI bring each instance up to date on use, which also removes a CA removed from the host, or every host CA and blocklist entry once propagation is turned off.
An `--airgap` instance keeps the certificates its template was built with.

In an instance's anchors directory isx owns only `incus-spawn-mitm.crt` and names of exactly the form `isx-` + 64 lowercase hex digits + `.crt`.
In its blocklist directory isx owns only names of that form.
isx does not change or remove any other file in either, such as an `isx-company.crt` a template adds.

## `/tmp` is on disk

Fedora mounts a tmpfs on `/tmp`, which every restart empties.
An instance restarts more often than a desktop install (F7 in the TUI, `incus restart`, autostart after the host reboots), and agents clone into `/tmp`.
So `tpl-minimal` masks `tmp.mount` and every template inherits a `/tmp` on the instance's disk.

Files there survive restarts, count against disk instead of memory, and are removed by `systemd-tmpfiles-clean` once untouched for 10 days, as on stock Fedora.

Before a template is saved (`isx build`, `isx update-all`, `isx project create` and `update`), isx empties `/tmp` and `/var/tmp`, hidden files included.
A base image pinned by an `isx update-base <tag>` from before this deviation keeps the tmpfs until `isx update-base <tag>` pins it again, or `isx update-base --latest` unpins it.
A template that wants the tmpfs back can install a tool whose `run` is `systemctl unmask tmp.mount`.

## The root is mounted `noatime`

Reading a file in a branch does not write its metadata to the branch's disk.
On stock Fedora's `relatime`, the first read of each file after a branch writes a new read time into the branch.
A Maven build reads thousands of files, and a slow disk pays for each of those writes.

A VM's `/etc/fstab` mounts its root `noatime`.
A container's root is mounted by Incus, which mounts it `relatime` whatever the host's options are.
So isx adds a mount hook to every container template's Incus `raw.lxc` setting.
The host runs it at each start to remount the root `noatime` before the container's init, and installs nothing in the container.

In exchange, the cleanup of `/var/tmp`, and of `/tmp` where a template keeps it on disk as `tpl-minimal` does, counts a file's age from its last change, not its last read.
A container template that wants read times back needs a unit of its own that runs `mount -o remount,bind,relatime /` at each boot.
A tool's `run` can write and enable that unit.

## The agent user

Every instance has one user, `agentuser` (UID 1000), and no password for it or for root: isx enters through Incus, never a login prompt.
`agentuser` has passwordless sudo (`/etc/sudoers.d/agentuser`), reads the journal (group `systemd-journal`) and owns `~/inbox`.
Its `.bashrc` sets the terminal title to `isx:<hostname>` and sources bash completion.
The hostname is the instance's name, in a VM too.

`agentuser` holds the subordinate ID range `100000:65536` in `/etc/subuid` and `/etc/subgid`, for rootless containers inside the instance.

## Networking

systemd-networkd manages the network; NetworkManager is not installed.
Each branch gets a static address, gateway and DNS in `/etc/systemd/network/10-eth0.network`, written into a container before its first boot, so the container boots with its address and needs no DHCP exchange.
The proxy identifies an instance by that address, which is why isx owns the file.

A container does not wait for systemd-networkd to apply that file.
isx sets the address and default route with `ip` as soon as the container answers, and systemd-networkd adopts them when it starts.

isx pushes a VM's file once the VM is running.
The file applies at the VM's next boot or `networkctl reload`, and matches the VM's NIC by MAC address rather than by name.

A watchdog (`isx-network-watchdog.timer`, 10 seconds after boot and every 30 seconds) restarts systemd-networkd when the address is missing or the gateway does not answer, as happens after the host sleeps.

isx removes the static file from an airgapped instance when it branches or starts it, and keeps a DHCP file.

The watchdog in base images before `fedora-44-20261009` reads the address of `eth0` with `awk`.
The container image has no `awk`, and a VM's network interface is not named `eth0`, so that watchdog reads no address, in containers and in VMs alike.
Their watchdog restarts systemd-networkd on every run, and logs `IP mismatch` with an empty current address each time (`journalctl -t isx-watchdog`).

An instance keeps its base image as long as it exists, so to get the fix, rebuild its template and branch the template again.
`isx doctor` warns about the templates and instances on such a base image when a rebuild would bring the fix.

Nothing in the instance manages `/etc/resolv.conf`: isx writes it, naming the bridge address as the one nameserver, and checks it on use.
The `resolve` entry is removed from `/etc/nsswitch.conf`, so `.local` names go to the DNS at the bridge address instead of multicast DNS.

`ping` works for `agentuser` because the base image sets `net.ipv4.ping_group_range` to `0 65535` in `/etc/sysctl.d/60-isx-ping.conf`.
Fedora's `ping` has no raw socket capability and uses the ICMP sockets this range opens to ordinary groups.
Stock Fedora opens them to every group ID, which a container refuses, since the range's last ID is not mapped into it.

A VM has its own kernel and no ID map, so Fedora's own range would work there too, but the same file applies and the range is `0 65535` in a VM as well.

Base images before `fedora-45-20261202` lack this file.
On them, `ping` run by `agentuser` fails with `socket: Operation not permitted`, while `sudo ping` works.

Rebuild the template and branch it again to get the fix.
`isx doctor` warns about the templates and containers on such a Fedora 45 base image.
Until then, `echo "0 65535" | sudo tee /proc/sys/net/ipv4/ping_group_range` fixes the running instance until it restarts.

A base image pinned by an `isx update-base <tag>` from before this file keeps the old behaviour until `isx update-base <tag>` pins a newer one, or `isx update-base --latest` unpins it.

## Masked units

The base image masks units an instance has no use for, which would otherwise fail at every boot and leave the instance degraded.

| Masked | What it means |
| --- | --- |
| `systemd-timesyncd`, `systemd-time-wait-sync` | No time sync in the instance; a container has the host's clock |
| `systemd-homed`, `systemd-homed-firstboot`, `systemd-firstboot` | No home-directory service, no first-boot prompts |
| `systemd-pcrlock-*`, `systemd-tpm2-clear` | No TPM measurement |
| `systemd-boot-update`, `systemd-boot-check-no-failures`, `systemd-boot-clear-sysfail`, `systemd-sysupdate.timer`, `systemd-sysupdate-reboot.timer`, `systemd-sysupdate-update.timer` | No boot loader or system update management |
| `dnf-makecache.timer` | `dnf` refreshes its metadata when it runs, not in the background |
| `fstrim.timer`, `unbound-anchor.timer`, `selinux-autorelabel-mark` | Nothing to trim, anchor or relabel |
| `console-getty` (containers) | No login prompt on the console |
| `systemd-machine-id-commit` (VMs) | The machine ID is taken afresh at every boot, see below |

In a container, `systemd-logind` runs only once a template installs a system bus (`dbus-broker`), as the `podman` tool does; until then it is skipped, not failed.
The VM image ships `dbus-broker` and `systemd-pam`, so logind and `systemctl --user` work there from the start.
A template adds its own masks with `mask_services:`, as `tpl-minimal` masks `tmp.mount`.

## SELinux is off

The base image ships no SELinux policy, so nothing on the filesystem is labelled, and `/etc/selinux/config` says `SELINUX=disabled`.
A package that pulls a policy in later, as `perl` does, cannot turn SELinux on: `/etc/selinux/config` is only written when missing or empty.
In a container the setting has no effect anyway.

In a VM the setting matters: every VM build rewrites the file before installing anything and fails if the file ends up `enforcing`.
A VM that enforces SELinux blocks the Incus agent, the program through which isx reaches the VM, so isx cannot reach such a VM.

## No documentation files

The base image installs its packages without weak dependencies and without documentation, and strips `/usr/share/doc`, `man`, `info`, `licenses` and `groff`.
Packages a template installs during a build come without documentation too.
A `dnf install` you run inside an instance installs the documentation files, as on stock Fedora.

Only the English locale is installed (`glibc-langpack-en`).
Packages install only their English message translations, as in Fedora's own container image.
That holds for a `dnf install` inside an instance too, so an instance set to another language shows English messages.

The setting is `%_install_langs en_US` in `/etc/rpm/macros.image-language-conf`.
To get a language back, delete that file, install its `glibc-langpack-<lang>` and reinstall the packages whose messages you want translated.

## dnf plugins

The base image ships dnf without its plugins, which stock Fedora includes.
So `dnf copr` and the other plugin commands are missing at first.
When a template enables a COPR repository, isx first installs dnf's copr plugin, from `dnf5-plugins`.
Inside an instance, `sudo dnf install 'dnf5-command(copr)'` adds it by hand.

## Package installs during a build or an update

A build installs packages without waiting for each write to reach the disk, which is faster on a slow disk.
It installs `libeatmydata` for that and loads it only into the commands the build runs.
`isx update-all` and `isx project update` do the same, from their system update until just before they end.

Before the build or the update ends, it removes the library and flushes the instance's disk.
So an instance does not load it, and keeps every flush a stock Fedora makes.
The library stays when the template asks for it, or a package it installs needs it.

## Machine ID

Every branch is a copy of its template, so unless isx prevented it, every branch would share one `/etc/machine-id`.
All branches would then be one host to the journal and one DHCP client identity.

The base image ships the file empty, isx empties it again before saving a template, and gives each container branch a fresh ID before its first boot.

A VM takes its ID at every boot from its SMBIOS UUID, which Incus makes anew for every copy.

## Containers

Device nodes such as `/dev/net/tun` and `/dev/fuse` are provided by Incus and cannot have their permissions changed inside the container.
So `/etc/tmpfiles.d/static-nodes-permissions.conf` is an empty override, and isx overrides every `tmpfiles.d` file that names those devices the same way, which keeps package scriptlets from failing on them.

## VMs

A VM boots the image's own kernel, built with no modules and no initrd, started by the firmware straight from the EFI partition.
`/etc/dnf/libdnf5.conf.d/isx-kernel.conf` excludes `kernel`, `kernel-core`, `kernel-modules` and every other package that carries a kernel or its modules; `kernel-headers` and `kernel-devel` stay installable.
`dnf install kernel-core` answers that it matches only excluded packages.

`dnf --setopt=excludepkgs= install ...` lifts the exclusion for one command and deleting the file lifts it permanently, but neither makes the VM boot the kernel you install.
Kernel updates arrive with a new base image.

The root filesystem is found by its GPT partition name (`PARTLABEL=isx-root`) and there is no `/boot/efi` mount: Linux never mounts the EFI partition.
The image's `/etc/systemd/network/enp5s0.network` asks for DHCP on the first NIC; isx's static file, matched by MAC, takes precedence.

A stock VM keeps the hostname `fedora`, since Incus sets the hostname of a container only.
isx sets a VM's hostname to the instance's name every time it starts the VM or gives it new credentials after a reboot.

isx does not write `/etc/hostname`, so a branch never carries its source's name.
A VM that restarts on its own shows `fedora` until the next `isx shell`, `ssh` or `isx mcp` call reaches it.
