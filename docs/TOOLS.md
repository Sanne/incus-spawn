# Tools

Templates are made of tools: packages, downloads and setup that any template can add by name.
This page lists the tools that ship with isx and shows how to define your own.
You need it when a template lacks something, or when a tool must carry a credential of its own.

## Built-in Tools

These tools ship with isx; a template's `tools:` list names them.
The last column links to what each one sets up in an instance.

| Tool | Description | More |
|------|-------------|------|
| `claude` | Claude Code: AI coding assistant | [Claude Code](AGENTS.md#claude-code) |
| `gh` | GitHub: a token for Git and gh | [Git Configuration](../README.md#git-configuration), [GitHub accounts](GITHUB.md) |
| `gh-enterprise` | GitHub Enterprise Server: a token for Git and gh on your organisation's server | [GitHub Enterprise Server](GITHUB.md#github-enterprise-server) |
| `pi` | Pi: AI coding assistant | [Pi Coding Agent](AGENTS.md#pi-coding-agent) |
| `opencode` | opencode: AI coding assistant | [opencode](AGENTS.md#opencode) |
| `gemini-cli` | Gemini CLI: Google coding assistant (proxied Gemini API key) | [Gemini CLI](AGENTS.md#gemini-cli) |
| `antigravity` | Antigravity CLI (`agy`): Google coding agent (uses the Gemini API key or a Google account) | [Antigravity CLI](AGENTS.md#antigravity-cli) |
| `bob` | Bob Shell: IBM AI coding assistant | [Bob Shell](AGENTS.md#bob-shell) |
| `codex` | Codex CLI: OpenAI coding assistant | [Codex CLI](AGENTS.md#codex-cli) |
| `copilot` | GitHub Copilot CLI: AI coding assistant (shares `gh` token) | [GitHub Copilot CLI](AGENTS.md#github-copilot-cli) |
| `atlassian-mcp` | Atlassian MCP server for Jira and Confluence | [Atlassian MCP](#atlassian-mcp) |
| `atlassian-jira` | Jira REST API: an API token for each of your Atlassian sites | [Jira REST API](#jira-rest-api) |
| `typesafe` | TypeSafe Jev: an API key for TypeSafe's decision model | [TypeSafe](#typesafe-jev-typesafe) |
| `jasolo` | jasolo MCP server: the Java sources of dependencies, from the template's clones and `~/.m2` | [Java sources](#java-sources-of-dependencies-jasolo) |
| `maven-3` | Apache Maven | [Maven](#maven-maven-3-and-mvnd) |
| `mvnd` | Apache Maven Daemon | [Maven](#maven-maven-3-and-mvnd) |
| `graalvm` | GraalVM Community Edition JDK with `native-image`, for native builds | [Native builds](#native-builds-graalvm) |
| `podman` | Podman container runtime configured for Testcontainers | [Containers](#containers-in-an-instance-podman) |
| `docker` | Docker Engine from Docker's own repository, configured for Testcontainers | [Docker](#docker-in-an-instance-docker) |
| `nested-isx` | isx and an Incus of its own inside a VM instance, for builds that leave your templates alone | [isx in an instance](#isx-in-an-instance-nested-isx) |
| `agent-cli-tools` | `rg`, `fd`, `jq`, `yq`, `tree`, `ast-grep` and `difft`, which `antigravity` installs with it | [Command line tools](#command-line-tools-for-agents-agent-cli-tools) |
| `perf` | Linux perf tools and tracing utilities for performance analysis | [Performance analysis](#performance-analysis-perf) |
| `sshd` | OpenSSH server for remote access | [SSH access](#ssh-access-sshd) |
| `idea-backend` | JetBrains IntelliJ IDEA Remote Development backend | [IntelliJ](#jetbrains-intellij-gateway) |
| `vscode-remote` | VS Code Remote Development via SSH | [VS Code](#vs-code-remote-ssh) |
| `starship` | Starship cross-shell prompt with an isx indicator | [Shell prompt](#shell-prompt-starship) |
| `tmux` | Terminal multiplexer with isx session integration | [tmux sessions](#sessions-in-tmux) |
| `wldk` | Wayland and X11 applications in your terminal | [Graphical desktop](#graphical-desktop-wldk) |
| `zmx` | zmx: session attach/detach for the terminal | [zmx sessions](#terminal-session-persistence-zmx) |
| `herdr` | herdr terminal workspace manager and its core, `hc`, with each instance added to the host's herdr and `hc` | [herdr](#agents-from-the-hosts-herdr) |
| `rex` | Rex terminal multiplexer, with each instance added to the host's Rex | [Rex](#rex-sessions-from-the-hosts-rex) |
| `orca` | What the Orca agent orchestrator needs to run its server over SSH | [Orca](#orca-workspaces) |
| `headroom` | Headroom context optimization for Claude Code | [Headroom](#context-optimization-headroom) |

Run `isx tools list -v` to see all available tools, including user-defined definitions and project-local definitions, which a cloned repository ships in `.incus-spawn/`.
Use `isx tools show <name>` to inspect a tool's dependencies, packages, configurable parameters, downloads, TUI actions, proxy domains and the architectures it can be installed on.
Use `isx tools new <name>` to create a tool definition, and `isx tools validate <file-or-name>` to check one before a build uses it.

## Atlassian MCP

Add `atlassian-mcp` to your template's `tools:` list to let your agent use Jira or Confluence.

If the Jira admin cannot find your Atlassian account, open the Jira site and sign in from the profile menu.
Then ask the admin to grant your account the Jira User role on that site.
Ask an organisation admin to enable API token authentication under **Connectors → Atlassian MCP server → Authentication**.
[Atlassian app access](https://support.atlassian.com/user-management/docs/give-users-access-to-products/) · [MCP authentication settings](https://support.atlassian.com/security-and-access-policies/docs/control-atlassian-mcp-server-settings/)

Create a [scoped personal token for Atlassian MCP v2](https://id.atlassian.com/manage-profile/security/api-tokens?autofillToken&expiryDays=max&appId=mcp-v2).
Select both discovery scopes and the scopes for the apps you use.

| Use | Scopes |
|-----|--------|
| Identify the account and discover sites | `read:me`, `read:account` |
| Read and search Jira | `read:jira:agent-interface`, `search:jira:agent-interface` |
| Read and search Confluence | `read:confluence:agent-interface`, `search:confluence:agent-interface` |

Find write scopes in [Atlassian's supported tools reference](https://support.atlassian.com/atlassian-ai-gateway/docs/supported-tools/).

Run `isx account add atlassian` on the host and enter the token owner's email and personal token.
Give the agent the site URL to use as `cloudId`.
If `getAccessibleAtlassianResources` succeeds but leaves out your site, check the token owner's app access on that site.

## Jira REST API

Add `atlassian-jira` to your template's `tools:` list to let your agent call the Jira REST API of your Jira Cloud sites.
Choose it when your organisation allows API tokens on your site but not on Atlassian's MCP server.
Choose it also when your agent needs a Jira operation that the MCP server does not offer.

Otherwise prefer [`atlassian-mcp`](#atlassian-mcp), whose token is limited to the scopes you select.

Create an [API token](https://id.atlassian.com/manage-profile/security/api-tokens) for your Atlassian account.
Choose "Create API token" there, not "Create API token with scopes".
A token with scopes works only through `api.atlassian.com`, so Jira refuses it at your site's address.
Give this tool a token of its own: the one you made for `atlassian-mcp` is for the MCP server alone.

A token without scopes can do whatever your account can, on every Atlassian site your account can open.
The proxy limits where the token is sent, not what it can do there.

Run `isx account add atlassian-jira` on the host.
For each site it asks for a short name, the site's address without `https://`, such as `example.atlassian.net`, your account email and the token.
You can add several sites, each with its own email and token.

To change the sites, run the command again and answer No to "Keep current?".
The sites you enter then replace the saved ones, so enter again every site you want to keep.

In the instance, the agent sends `$ATLASSIAN_JIRA_AUTH` where the token would go:

```shell
curl -H "Authorization: Bearer $ATLASSIAN_JIRA_AUTH" https://example.atlassian.net/rest/api/3/myself
```

The proxy replaces it with that site's email and token, for paths under `/rest` on a site you added.
A request without the variable goes out as it is, so Jira treats it as not signed in.

isx does not check a site's email and token when you enter them.
A wrong email, token or address shows only in the instance, where Jira answers 401.
The proxy skips an address that is not a plain host name, such as one starting with `https://`, and logs a warning.

The tool has these limits.

- It serves Jira Cloud alone.
  Jira Data Center takes a different kind of token, which this tool does not send.
- It does not serve Confluence, whose REST API is under `/wiki`, outside `/rest`.
  Use `atlassian-mcp` for Confluence.

## Custom Tools

A custom tool is a YAML file that any template can name in its `tools:` list.
`isx tools new <name>` creates one in `~/.config/incus-spawn/tools/`, or with `--project` in `.incus-spawn/tools/`, opens it in your editor and checks it when you close the editor ([`isx tools new`](CLI.md#isx-tools-new)).

Template inheritance forms a single chain: a template has exactly one parent.
Tools provide composition: reusable capabilities that any template can mix in independently.

A `gradle` tool can be added to a Java template, a Kotlin template or a project-local template without duplicating definitions or creating diamond inheritance.
An image definition names a tool in `tools:`:

```yaml
# .incus-spawn/tools/gradle.yaml
name: gradle
description: Gradle 9.4.1

downloads:
  - url: https://services.gradle.org/distributions/gradle-9.4.1-bin.zip
    sha256: 2ab2958f2a1e51120c326cad6f385153bb11ee93b3c216c5fccebfdfbb7ec6cb
    extract: /opt
    links:
      /opt/gradle-9.4.1/bin/gradle: /usr/local/bin/gradle

verify: gradle --version

```

isx caches these downloads on the host at `~/.cache/incus-spawn/downloads/`, so a rebuild does not download an unchanged artifact again.
isx extracts the archives on the host, so the instance needs no `tar`, `unzip` or `curl`.

#### Tool schema fields

Every field is optional except `name`.

| Field | What it does |
|-------|--------------|
| `description` | One line shown by `isx tools` and in build output |
| `packages` | dnf packages to install |
| `package_repos` | Additional package repositories to enable, as in a template |
| `downloads` | Artifacts to download, cache on the host, and copy or extract into the instance |
| `requires` | Other tools that must be installed first; an entry is a name, or a map such as `idea-backend: {memory: "8g"}` to pass parameters |
| `conflicts` | Tools that cannot be installed in the same template chain as this one; `isx build` refuses a template whose chain holds both |
| `run` | Shell commands run as root |
| `run_as_user` | Shell commands run as agentuser |
| `files` | Files to write, see [File entry fields](#file-entry-fields) |
| `reconfigure` | The `run` and `run_as_user` commands a child template's change of a `reconfigurable` parameter runs, in place of the whole install; see [Tool Parameters](#tool-parameters) |
| `env` | Environment variables written to `/etc/profile.d/isx-env.sh` |
| `verify` | Verification command, logged and non-fatal |
| `verify_as_root` | `true` when the verify needs root |
| `ready` | Command each start polls until it succeeds, for up to 15 seconds, before handing the instance over; a tool that is not ready in time only warns |
| `parameters` | Build-time parameters a template sets in its `tools:` list, see [Tool Parameters](#tool-parameters) |
| `feature` | A feature flag the tool needs; a build skips the tool, with a warning, until the flag is listed under `features:` in `config.yaml` |
| `architectures` | The architectures the tool can be installed on, `x86_64`, `aarch64` or both; see below |
| `actions` | Runtime actions the TUI offers when the tool is installed, see [Tool Actions](#tool-actions) |
| `agent_note` | An always-true fact about this tool that an agent must know before acting |
| `skills` | Skills to install alongside the tool, teaching an agent how to drive it |
| `proxy` | Credential injection rules for the MITM proxy, see [Proxy Credentials](#proxy-credentials) |
| `mcp` | MCP servers the tool provides, registered with every coding agent in the image, see [MCP Servers](#mcp-servers) |
| `resources` | The memory the tool needs while it runs, see [Memory a Tool Needs](#memory-a-tool-needs) |

isx resolves `requires` transitively, and detects and rejects a circular dependency.
An entry without parameters only asks for the tool to be installed.
So when an ancestor template already installed it, the child keeps the ancestor's parameters.

An entry with parameters decides only the parameters it writes, and only those no `tools:` entry writes.
For each parameter, isx takes the nearest `tools:` entry that writes it, else the nearest `requires` entry that writes it, else its default.

When a `requires` entry loses a parameter to an ancestor's `tools:` entry, isx warns.
It also loses, with the same warning, a parameter that is not `reconfigurable` of a tool an ancestor lists.

`env` supports structured entries with merge strategies, see [Environment Variables](#environment-variables).

`verify` runs after every tool is installed, as `agentuser` in a login shell with the image environment (`/etc/profile.d/isx-env.sh`) loaded.
So it may rely on another tool's variables, such as `JAVA_HOME`.
The build shows its first line of output as the tool's version under Verifying, reading standard error only when standard output is empty.
A verify that prints nothing shows `works, does not report its version`.

`verify_as_root: true` is for a verify that needs root, such as `sshd -t`, which reads the host keys.
It then runs as root in root's own environment (`HOME=/root`, the default `PATH`), without the environment file, so it cannot rely on another tool's variables.

`architectures` lists the architectures a tool has a distribution for.
Without it, a tool whose every download sets an `arch` supports only those architectures.
On any other, `isx build` refuses every template that installs the tool, before it builds anything, and names the tool.
It does not skip the tool, so an image never lacks a tool its template lists.

`isx templates validate` warns about such a tool on a host of either architecture.

`agent_note` is explained in [Agent Environment Context](AGENTS.md#agent-environment-context).

`skills` takes the same forms as the image-level field, but bare names resolve against this tool's own `skills.repo`.
A tool that ships its own skills pins them to the release its binary comes from, with `ref`, `commit` and `path`, as [Agent Skills](AGENTS.md#agent-skills) shows.

A tool file takes the first line `# yaml-language-server: $schema=https://isx.run/schema/tool.json`, which gives an editor completion and a description of each key (see [Editor completion](CONFIGURATION.md#editor-completion)).

isx ignores a key it does not know, at the top level of a tool file or inside one of its entries, with a warning when the tool loads.
The warning names where the key is (`downloads[0].sha265`) and the key you probably meant.

isx skips a tool file with a warning when its `name:` is missing or blank, holds anything but letters, digits, `.`, `-` and `_`, or starts with `.`, `-` or `_`.
`isx build` refuses to build until the file is fixed, since the file may have been meant to replace a tool of the same name from another layer.

#### Download entry fields

`url` is required and `sha256` is recommended; the other fields are optional.

| Field | What it does |
|-------|--------------|
| `url` | The `http://` or `https://` download URL; a local address such as `localhost` is refused |
| `sha256` | SHA-256 checksum; enables cache reuse and verifies integrity |
| `extract` | Directory in the instance to extract into |
| `destination_file` | Exact path at which to expose the downloaded file in the instance; `~/` resolves to `/home/agentuser/` |
| `extract_in_container` | Extract inside the instance with its `tar` instead of on the host; a VM ignores it and always extracts on the host |
| `arch` | `x86_64` or `aarch64`; isx skips the download when the instance has another architecture |
| `links` | Map of `source_path: symlink_path` to create after extraction |

Each download must set `extract`, `destination_file`, or both.
Setting both preserves the downloaded archive at `destination_file` and also exposes its extracted contents.
Supported archive formats for `extract` are `.tar.gz`/`.tgz`, `.tar.bz2`, `.tar.xz`, `.zip`.

The build fails when one archive unpacks to more than 8 GB or 100,000 files, directories and links, which keeps a crafted archive from filling the host's disk.

For a larger tool, download and unpack the archive in a `run` step instead, which runs inside the instance.
A container can also set `extract_in_container`, which has no such limit; a VM ignores it.

A JDK ships its own root store, and its HTTPS calls fail until isx binds it to the system store.
isx binds a runtime extracted under `/opt`, `/usr/local`, `/usr/lib/jvm` or one of the home directories that [File bindings](FEDORA.md#file-bindings) lists.

Extract a JDK into one of those directories; a template's prime or a shell in the instance binds a JDK in any other directory with `isx-trust <dir>`.

#### File entry fields

Every entry sets `path` and `content`; the other fields are optional.

| Field | What it does |
|-------|--------------|
| `path` | Where the file goes in the instance |
| `content` | What the file holds; `${param_<name>}` takes a parameter's value |
| `owner` | `user:group` to give the file, and its parent directories in that user's home that root owns |
| `mode` | Octal permission bits to give the file, such as `"0755"` for a script; not with `merge` |
| `merge` | `json` to add the content to the JSON file already at `path` instead of replacing it |

A file entry replaces the whole file at its path, which deletes what another tool or an earlier template wrote there.
With `merge: json` isx deep-merges the content into the file instead.
Objects merge key by key, and the entry's value wins everywhere else, so its arrays replace the file's.
Keys the entry does not name keep their values.

```yaml
files:
  - path: /home/agentuser/.pi/agent/models.json
    merge: json
    owner: agentuser:agentuser
    content: |
      {"providers": {"my-gateway": {"baseUrl": "https://llm.example.com/v1"}}}
```

When the file does not exist or is empty, isx writes the content as it stands.
When it holds anything but a JSON object, the build fails and names the file.
isx refuses to load a tool whose merge is not `json`, or whose content is not a JSON object.

A launcher script needs `mode`, since isx writes the files after the tool's `run` commands.
A `chmod` there would find no file yet.

```yaml
files:
  - path: /usr/local/bin/qraven
    mode: "0755"
    content: |
      #!/bin/sh
      exec java -cp '/opt/qraven/lib/*' "$(cat /opt/qraven/main-class)" "$@"
```

A mode is three octal digits, with an optional leading `0`.
isx refuses the setuid, setgid and sticky bits, and a mode on a merged file, which keeps the mode it has.

#### Install order

A tool installs in this order: packages → downloads → `run` → `run_as_user` → `files`.
After install, isx collects the environment variables from all tools and the template chain and writes them to one file, `/etc/profile.d/isx-env.sh`.
Each tool's `verify` runs after that.

isx loads tool definitions in the same order as template definitions (see [Search paths](CONFIGURATION.md#search-paths-for-templates-and-tools)).

A tool that needs logind, to linger or to run a systemd user unit, lists `dbus-broker` and `systemd-pam` in `packages`.
The base image ships no system bus, and without one logind does not start.

Enable lingering with `mkdir -p /var/lib/systemd/linger && touch /var/lib/systemd/linger/agentuser` in `run`.
`loginctl enable-linger` fails during the build, and isx warns about it when it loads the tool.
The built-in `podman` and `headroom` tools do both.

Create files in agentuser's home in `run_as_user`, so they need no `chown`.
A `chown -R` in `run` fails the build when a template mounts a read-only host resource below that directory, since the mount cannot be owned.
Where `run` must create the files, name each one in a `chown` without `-R`.

`isx tools validate` warns about a `chown -R` of the home or of a hidden directory in it, such as `~/.config`.

#### Environment Variables

Environment variables support four merge strategies:

```yaml
env:
  # Simple set (default strategy):
  - name: MAVEN_HOME
    value: /opt/apache-maven-3.10.1

  # Set only if not already defined:
  - name: DOCKER_HOST
    value: "unix:///var/run/docker.sock"
    strategy: set-if-unset

  # Prepend to existing value (with separator):
  - name: MAVEN_OPTS
    value: "-Xmx2g"
    strategy: prepend
    separator: " "

  # Append to existing value:
  - name: PATH
    value: /opt/bin
    strategy: append
    separator: ":"
```

The build collects all env entries from the template chain and installed tools and writes them to `/etc/profile.d/isx-env.sh`.
Every entry must use the structured `name`/`value` form.
isx rejects a shell string such as `- export FOO=bar` when it loads the definition.

The build catches conflicting definitions.
If two tools both `set` the same variable to different values, the build fails with an error naming both sources.

Templates can also declare environment variables directly:

```yaml
name: tpl-my-project
parent: tpl-minimal
env:
  - name: MY_DEBUG
    value: "true"
    strategy: set-if-unset
```

#### Proxy Credentials

A tool can register domains with the [MITM proxy](../README.md#credential-isolation), which adds the credentials as the requests leave the instance.
This gives any HTTPS API authentication without a secret inside the instance.
The built-in `claude`, `gh`, `gh-enterprise`, `bob`, `codex`, `copilot`, `gemini-cli`, `atlassian-mcp`, `atlassian-jira` and `typesafe` tools use this mechanism, and your own tools can declare the same.

A `proxy:` block declares four keys.

| Key | What it declares |
|-----|------------------|
| `config-namespace` | The namespace that scopes the config paths |
| `configuration` | The host credentials |
| `auth` | Entries mapping domains to authentication rules |
| `placeholders` | The guest variables that carry proofs |

The namespace uses letters, digits, `.`, `-` and `_`, starting with a letter or digit.
A proof is the per-instance value the instance sends in place of the credential; the proxy recognizes the proof and replaces it with the real credential.

A configuration entry can also use `value` for a hardcoded literal, which `isx init` does not prompt for, and `type: confirm` for a yes/no prompt such as license acceptance.
A `help` list of lines is printed before the prompt in place of the description.

```yaml
# ~/.config/incus-spawn/tools/artifactory.yaml
name: artifactory
description: JFrog Artifactory

env:
  - name: ARTIFACTORY_TOKEN
    value: artifactory_placeholder

proxy:
  config-namespace: artifactory
  placeholders:
    - env: ARTIFACTORY_TOKEN
      prefix: artifactory_
  configuration:
    token:
      config-path: "token"
      description: "Artifactory API token"
      secret: true
  auth:
    - domains:
        - artifactory.internal.example.com
      type: bearer
      token: "${token}"
```

After placing this file, `isx init` prompts for the Artifactory token alongside other credentials.
isx stores the token in `~/.config/incus-spawn/config.yaml` under the `artifactory` namespace's selected account.

Add the tool to your template's `tools:` list and rebuild the template so the instance exports `ARTIFACTORY_TOKEN`.
Each start replaces `artifactory_placeholder` with that instance's current proof in a login shell.
Send the proof in the declared authentication header:

```shell
curl -H "Authorization: Bearer $ARTIFACTORY_TOKEN" https://artifactory.internal.example.com/
```

The proxy verifies that proof and replaces it with the selected host account's real token.
The `env:` value must start with the declared prefix followed by `placeholder`.

Tools must read the variable when they run: a build proof is revoked before publication, and an explicit reset replaces an instance's proofs.
Tools that read an auth file must refresh it from the variable at login or launch.

##### Checking a pasted key

A `secret: true` entry may say how `isx init` checks a pasted key before saving it.
With `check.url`, isx sends one `GET` there, with the key in the header the tool's auth entry for that host injects.
Its host must be a literal domain of an auth entry that reads the key, on the default port and under that entry's `paths:`.

```yaml
    token:
      config-path: "token"
      description: "Artifactory API token"
      secret: true
      check:
        url: "https://artifactory.internal.example.com/access/api/v1/tokens"
```

Pick a URL that answers only a request carrying a valid key, or every key verifies.
A project's own definition in `.incus-spawn/tools/` never runs a check: isx checks a key only as the definition the proxy uses declares it.

A 2xx answer verifies the key, and a 401 rejects it, as does a 400 that calls the key invalid or expired: you try again or skip it.
After any other answer, or none, isx also offers to save it unverified.
When no request can check the key, write `check: { none: "<why>" }`.
A key with neither is saved as not checked.

##### Placeholder declarations

The proxy injects a credential only for a namespace with declared placeholders, under these rules.

- A proxied auth namespace without declared `placeholders:` cannot authorize credential injection.
  The proxy logs a warning when loading its configuration, and tool definition validation reports missing declarations for the tool's own namespace.
- A tool borrowing a namespace through an absolute `config-path`, such as `github.token` without `config-namespace`, can reuse that namespace's proof declarations.
  Install the tool supplying those declarations and send its current proof with each request.
- The proxy checks declarations across all loaded tools and warns if the borrowed namespace has none.
- An unscoped top-level credential needs a `config-namespace` and relative config paths before it can declare placeholders.
- Another tool sharing that domain is not affected: a request needs only the proofs of the entry it selects.
- The proxy forwards a request without valid proofs with the request's own authentication unchanged.

##### Auth types

Three auth types are supported:

| Type | Injected header | Required fields |
|------|----------------|-----------------|
| `bearer` | `Authorization: Bearer <token>` | `token` |
| `basic` | `Authorization: Basic <base64(username:password)>` | `username`, `password` |
| `header` | Custom header | `name`, `value` |

An auth field holds a literal value (`username: "deploy-bot"`) or a `${configKey}` reference, resolved against the `configuration` map.
A tool with all three types:

```yaml
name: my-service
env:
  - name: MY_SERVICE_TOKEN
    value: myservice_placeholder
proxy:
  config-namespace: myService
  placeholders:
    - env: MY_SERVICE_TOKEN
      prefix: myservice_
  configuration:
    api-key:
      config-path: "apiKey"
      description: "API key for myservice.com"
      secret: true
    password:
      config-path: "password"
      description: "Registry password"
      secret: true
  auth:
    - domains:
        - api.myservice.com
      type: bearer
      token: "${api-key}"
    - domains:
        - registry.myservice.com
      type: basic
      username: "deploy-bot"
      password: "${password}"
    - domains:
        - "*.internal.myservice.com"
      type: header
      name: X-API-Key
      value: "${api-key}"
```

Wildcard domains (`*.internal.myservice.com`) match any subdomain.
An entry for the exact domain is tried first.
The most specific wildcard wins when multiple tools register overlapping suffixes.
In this example, send `$MY_SERVICE_TOKEN` as the bearer token, Basic password or `X-API-Key` value for the corresponding domain.

##### Domains from config.yaml

A tool shared across organisations can let each user name their own server.
Write a `${configKey}` reference in `domains:`, and the user sets the value in `config.yaml` like a credential.
When the entry is the reference alone, a comma separated value names several servers, which then share the entry's credential.

```yaml
  configuration:
    instances:
      config-path: "instances"
      description: "Develocity servers, comma separated"
  auth:
    - domains:
        - "${instances}"
      type: bearer
      token: "${token}"
```

The proxy skips a configured domain in these cases, so a mistyped value never sends the credential elsewhere.

- The value is not a plain host name: an IP address, a wildcard or a comma in an entry with text around the reference.
  A configured domain is never a wildcard, even when the definition writes `*.` before the reference, which the tool validation refuses.
- isx or another tool already serves that name, such as `github.com` or a name under `.internal`, or another tool configured it first.
  The proxy logs a warning for each skipped name.
- The reference names a `secret: true` entry, which the tool validation also refuses.
  A domain appears in DNS, certificates and logs.

Until the value is set, `isx branch` names it as missing.
A nested isx whose account is `inherit` does not intercept configured domains, since the value lives in the host's `config.yaml`.

##### One entry per server, each with its own key

When each server has its own key, declare a list in `configuration:` with `for-each:` fields.
In `config.yaml` the user names each server with a short label and gives its fields.
An auth entry with `for-each:` is repeated for every server, so each key is sent to its own host alone.

```yaml
  configuration:
    servers:
      config-path: servers
      description: "Develocity servers"
      for-each:
        host: { description: "Server host" }
        access-key: { config-path: accessKey, description: "Access key", secret: true }
  auth:
    - for-each: servers
      domains: ["${servers.host}"]
      paths: [/mcp]
      type: bearer
      token: "${servers.access-key}"
```

```yaml
# config.yaml
develocity:
  servers:
    quarkus: { host: ge.quarkus.io, accessKey: "..." }
    commonhaus: { host: develocity.commonhaus.dev, accessKey: "..." }
```

`${servers.label}` is the server's label, and `${servers.<field>}` one of its fields.
Each domain of a repeated entry must be one field alone, and every host gets the checks above.
A host another server of the list already has is skipped, so no host carries two keys.
A label is lowercase letters, digits, `-` and `_`.

The list may also sit in a named account, as `develocity.accounts.<name>.servers`.
`isx init` asks for one server after another, and `isx branch` names an empty list as missing.

##### Path-scoped injection

An auth entry can restrict credential injection to specific request paths with `paths:`.
When `paths:` is set, the proxy injects the credential only for requests whose path equals one of the listed prefixes or starts with one followed by `/`.
The proxy strips query strings before matching.
Without `paths:`, the proxy injects the credential for every request to the domain.

```yaml
# Only inject the credential for MCP requests, not for other API paths
name: develocity-mcp
description: Develocity MCP server

env:
  - name: DEVELOCITY_TOKEN
    value: develocity_placeholder

proxy:
  config-namespace: develocity
  placeholders:
    - env: DEVELOCITY_TOKEN
      prefix: develocity_
  configuration:
    token:
      config-path: "token"
      description: "Develocity access key"
      secret: true
  auth:
    - domains:
        - develocity.example.com
      paths:
        - /mcp
      type: bearer
      token: "${token}"
```

Here, a request to `develocity.example.com/mcp` or `develocity.example.com/mcp/messages` receives the credential.
A request to `develocity.example.com/api/build-scan` does not.

When several entries cover one domain, the proxy picks one by these rules.

- Two tools can register auth entries for the same domain with different path scopes.
- The proxy tries path-scoped entries first, as they are more specific, then unscoped entries.
- When path scopes overlap, the longest matching prefix wins.
  With `/api` and `/api/admin`, a request to `/api/admin/users` gets the `/api/admin` entry's credential, whichever tool was loaded first.
- A prefix matches whole path segments, so `/api` does not match `/apis`.
- When two tools register unscoped entries for the same domain, the first one loaded wins and the proxy logs a warning.
- A trailing slash in a prefix is normalized: `/mcp/` is treated as `/mcp`.
  A root scope of `/` matches every path.
- The proxy compares the request path as sent, never normalized.
  A path an upstream may serve as another path therefore matches only the root scope.

Such a path has any of these:
- a raw character outside RFC 3986 `pchar` and `/`: a backslash, `#`, a space, a control, any non-ASCII byte
- a segment of only dots and spaces (`..`, `...`, `..%20`, `..+`, also as `..;`), counted once every non-ASCII character is dropped (`..%CC%81`, so also `日.`)
- a segment of only combining marks or Hangul fillers, or an empty segment such as `//`
- a percent-escape of an unreserved character, `/`, `\`, `;`, `%`, `?`, `#`, a control or DEL (`/mcp/%2e%2e/admin`, `/api/%61dmin`, `..%00`), or a malformed one
- escapes that are not strict UTF-8 (the overlong `%c0%ae`)
- an escaped character other than a letter, digit or combining mark (`%e2%88%95`, `%e2%80%8b`), or a solidus overlay mark (`%cc%b8`)
- escaped text whose NFKC form has other ASCII than its NFC form (the fullwidth `%ef%bc%8e`, the ligature `%ef%ac%81`)

Such a request, and a prefix of such a form, are handled by these rules.

- The proxy serves such a request as if no scoped entry matched.
- An entry that serves every path injects its credential when the request proves its namespace.
  That is an entry unscoped or scoped to `/`, on the domain or else on a wildcard covering it.
  Otherwise the proxy relays the request with the request's own authentication.
- Each prefix is a literal path starting with `/`, without a query, wildcard, whitespace, `;`, empty segment, `.`/`..` segment or any other form listed above.
- isx refuses a tool definition with any other prefix when definitions load, with a warning, and `isx build` refuses to build until the definition is fixed.
  Such a prefix could never match, and servers that drop `;` path parameters would serve another path.

When tools with different credential namespaces share a domain, these rules apply.

- A request needs only the proof of the entry its path selects.
  A proof it does carry for another namespace must still be valid.
- This rule holds only when the tools declare distinct placeholder prefixes.
  When two such tools send their proofs in the same header under the same prefix, the proxy cannot tell which namespace a proof is for, and a request must carry both.
- The proxy never injects an entry's credential for a request that did not prove its own namespace.
  With an `/mcp` request carrying only the other tool's proof, or one that falls back to an unscoped entry of another tool, the proxy relays the request with the request's own authentication and logs a warning.

##### Where the token lives

If the tool insists on having a token locally before it will send a request, give it a placeholder through `env:` and let it read that variable whenever it runs.

Never copy the value into a file with `files:` or a build step.
The token is unique to an instance and can be explicitly reset, so a copy made at build time is revoked before publication, and isx warns when it finds one.

Tool YAML files with `proxy:` blocks must be placed in `~/.config/incus-spawn/tools/` or a configured search path.
Project-local tools (`.incus-spawn/tools/`) cannot declare proxy rules, because the proxy runs independently of any project directory.
So a project-local tool cannot grant access to host credentials.

### Remote IDE Access

Both VS Code and JetBrains IntelliJ can connect to an instance with their UI running natively on the host and all backend processing (indexing, builds, terminals, extensions) running inside the instance.

isx manages the SSH keys: `isx init` generates a dedicated passphraseless key pair at `~/.config/incus-spawn/ssh/`.
Each start of an instance with an SSH server injects that key into the instance, along with your personal `~/.ssh` key: the first of `id_ed25519.pub`, `id_ecdsa.pub` and `id_rsa.pub`.

isx writes a `Host` entry per instance to `~/.config/incus-spawn/ssh/config`, included from your `~/.ssh/config`.
Each start records the instance's host keys in `known_hosts`, in the same directory.
So `ssh <instance-name>` connects without a prompt, even for a client that insists on checking host keys.
isx removes the `Host` entry and the recorded host keys when it destroys an instance.

The `vscode-remote` and `idea-backend` tools both declare TUI actions: press F9 on a running instance to open a repo directly in your IDE.

#### VS Code (Remote SSH)

The built-in `vscode-remote` tool provides one-click "Open in VS Code" actions.
It declares `requires: [sshd]`, so the SSH server is installed automatically.
No backend is pre-installed in the instance: VS Code downloads its own server component on first connect.

On the host, install the [Remote SSH](https://marketplace.visualstudio.com/items?itemName=ms-vscode-remote.remote-ssh) extension in VS Code.

isx supports running inside WSL on a best-effort basis.
Automated tests cover the launcher and bridge setup, but a connection from Windows VS Code needs a manual test.

On WSL, the first time you open an instance in VS Code, isx asks whether to use your usual profile or a dedicated profile.
The dedicated profile runs SSH as your Linux user so Windows VS Code can find instance names.
Run `isx setup` to change your choice or to choose a profile before using the menu inside `isx shell`.

```yaml
name: tpl-java-vscode
parent: tpl-java
tools:
  - vscode-remote    # auto-installs sshd via requires
```

#### JetBrains IntelliJ (Gateway)

The built-in `idea-backend` tool installs the JetBrains IntelliJ IDEA remote development backend in the instance.
It declares `requires: [sshd]`, so the SSH server is installed automatically.

On the host, install [JetBrains Gateway](https://www.jetbrains.com/remote-development/gateway/).

Press F9 on a running instance and choose **Open repo '*name*' in Gateway**, one entry per repository, to open it.
Gateway connects with isx's managed SSH key through the instance's entry in `~/.ssh/config`, so no key or host setup is needed.

In `isx shell`, `g` in the F12 menu opens the repository the session starts in, or else the first one.

If Gateway shows its connection dialog, keep the instance name as the host.
The instance's IP does not match any entry in `~/.ssh/config`, and on macOS the host cannot reach it.

```yaml
name: tpl-java-ide
parent: tpl-java
tools:
  - idea-backend    # auto-installs sshd via requires
```

The `idea-backend` tool accepts a `memory` parameter to control the JVM heap size (default `2g`).
Use the map form to customize it:

```yaml
tools:
  - idea-backend:
      memory: "8g"
```

A child template may set `memory` on an `idea-backend` its parent installed.
Its build rewrites only the heap, and keeps the parent's `index-mcp`.

The `index-mcp` parameter gives the agent the IDE's code intelligence: find references, go to definition and diagnostics.
With `index-mcp: true`, isx installs the [IDE Index MCP Server](https://plugins.jetbrains.com/plugin/29174-ide-index-mcp-server) plugin and registers it in Claude Code as `intellij-index`.
The server runs while the IDE backend runs, which is while a Gateway session is open.
`index-mcp` defaults to `false`.

```yaml
tools:
  - claude
  - idea-backend:
      index-mcp: true
```

Claude Code must be installed first, in a parent template or earlier in the list, or the build fails.

The IDE backend trusts every project it opens, so Gateway does not ask whether you trust a repository.
The agents in the instance already run its build scripts, and the instance is what keeps them from your host.

The first Gateway session in an instance imports and indexes the project, which can take minutes on a large repository.
To index a repository once, when the template is built, add `idea-warm-up` to its `prime`:

```yaml
tools:
  - idea-backend
repos:
  - url: https://github.com/quarkusio/quarkus.git
    prime:
      - ./mvnw -B -q dependency:go-offline
      - idea-warm-up
  - url: https://github.com/example/small-lib.git   # not indexed
```

Every instance branched from the template then starts with the indexes.
Indexing adds build time and template size, so list it only for the repositories you open in the IDE.
To index a repository a parent template clones, see [More prime commands in a child template](TEMPLATES.md#more-prime-commands-in-a-child-template).

### Agents from the host's herdr

[herdr](https://herdr.dev) runs coding agents in terminal workspaces, on your machine or on SSH machines it lists.
The `herdr` tool installs herdr and herdr's core, the `hc` command, in the template, so neither host program installs itself over SSH.
It also adds `sshd`, which herdr connects through.

```yaml
name: tpl-herdr
parent: tpl-minimal
tools:
  - herdr
```

When `herdr` is installed on the host too, isx adds each instance of such a template to the host's herdr as a machine, on the instance's first start.
isx removes the machine again when it destroys the instance.
herdr then lists the instance by its name, and `herdr --machine <name> agent list` reaches it.

When isx stops the instance, it disables the machine in herdr, so herdr does not start it again.
Its next start through isx enables it.

When `hc` is installed on the host, isx adds each instance to `hc` as a machine the same way, and removes it on destroy.
The herdr desktop app runs on `hc`, so it lists the instance too.

`hc` does not start a stopped instance, and reconnects to it by itself after isx starts it.
A host with both programs gets the instance in both.

isx never adds an instance of a template built from project-local definitions.

See [Use herdr with isx sandboxes](guides/herdr.md), and [Driving isx from other tools](INTEGRATIONS.md#herdr) for what isx does to herdr's machines.

### Rex sessions from the host's Rex

[Rex](https://pkgs.superlogical.com/rex/) is a terminal multiplexer whose client reaches servers on other machines over SSH.
The `rex` tool installs Rex in the template and starts its server in each instance at boot.
It also adds `sshd`, which the host's Rex connects through.

```yaml
name: tpl-rex
parent: tpl-minimal
tools:
  - rex
```

The server starts a session named `main` when it has none, so the host's Rex finds one to attach to.
Set `session: false` to start no session.

When your host runs Tailscale, the proxy serves the instance's Rex to your other devices ([Rex on your other devices](CONFIGURATION.md#rex-on-your-other-devices)).
Set `tailscale: false` to keep this template's instances reachable from this computer alone.
The parameter can only turn that off; `config.yaml` decides whether it runs at all.

When `rex` is installed on the host too, on Linux or macOS, isx adds each instance to the host's Rex hosts on its first start.
`rex -S <name>` then reaches the instance, and isx removes the host when it destroys the instance.
A stopped instance stays stopped when Rex tries to reach it: start it with `isx start <name>`.

See [Driving isx from other tools](INTEGRATIONS.md#rex).

### Orca workspaces

The `orca` tool adds what [Orca](https://github.com/stablyai/orca) needs to run its server in an instance: `sshd`, `tar` and `gawk`.
[Run Orca workspaces in isx sandboxes](guides/orca.md) sets up the recipe that gives each Orca workspace an instance of its own.

The `orca` tool's `server-cache` parameter names a directory in the template that holds a saved Orca server, so new instances skip installing it.
[Faster first connections](guides/orca.md#faster-first-connections-experimental) in the guide shows how to save one.

### Graphical desktop (wldk)

Add `wldk` to your template's `tools` to run a desktop inside a terminal that supports Kitty graphics, such as Rex, Ghostty or kitty.
The build compiles [wldk](https://github.com/lebr0nli/wldk) from source and removes only the build packages it added.
Choose wldk to keep windows in a terminal pane, or a VNC viewer for a separate desktop window.

The desktop works offline.
Make the branch with `--no-gui`.
With `--gui`, a new shell would send Wayland applications to the host display, so `wldk-desktop` refuses to start.

Open a plain shell with `isx shell --no-attach NAME` to bypass tmux or zmx.
Run `wldk-desktop` inside it.
The labwc window manager opens a foot terminal where you can start Wayland and X11 applications.
From another shell in the same instance, run `wldk-desktop --exec COMMAND [ARGS...]` to open an application on that desktop.

Press `Ctrl+\` to detach and run `wldk-desktop` to reconnect.
Use `wldk-desktop --no-resize` to fit the existing screen into a smaller pane, or `wldk-desktop --scale 1` to override automatic scaling.
`wldk stop -s desktop` ends the desktop session.

### Terminal Session Persistence (zmx)

[zmx](https://zmx.sh) provides session attach/detach for the terminal: persistent shell sessions that survive disconnections, with native scrollback and multi-client support.
Unlike tmux, it delegates window management to your OS rather than reimplementing it.
[Keep agent sessions alive with zmx and isx](guides/zmx.md) goes from a template to an agent that outlives a closed terminal, step by step.

```yaml
name: tpl-zmx
parent: tpl-minimal
tools:
  - zmx
```

By default, `auto_attach` is enabled: shelling into the instance automatically attaches to a persistent zmx session named `isx`.
To install zmx without auto-attaching:

```yaml
tools:
  - zmx:
      auto_attach: "false"
```

Every terminal attached to `isx` shows the same screen.
For a second, independent terminal, run `isx shell <instance> --session <name>`, or press `n` on the instance in the TUI.
`n` opens a new session, named by the first free number from 2.
`--no-attach` opens a plain shell outside zmx.

On Linux, isx shares a container's zmx socket directory with the host through a disk device.
A virtual machine does not share it, so its sessions are reached only through `isx shell`.
That directory is under `~/.local/state/incus-spawn/zmx`, and no other user can access it.
Instance sessions appear in your native zmx socket directory with an `isx-` prefix, with no configuration needed:

```bash
zmx list                              # shows isx-my-branch alongside local sessions
zmx attach isx-my-branch              # attach to the container's session from the host
zmx history isx-my-branch             # view scrollback from the container
zmx run isx-my-branch git status      # run a command in the container's session
zmx attach isx-my-branch.work         # attach to its session named work
```

Each other session of the instance appears as `isx-<instance>.<session>`.
isx links the sessions it finds while a shell is open, and removes the links of sessions that ended.
One that starts or ends with no isx shell open is linked or removed at the next shell.
Until then, attaching to one that ended starts a host session under its name.

All zmx commands work natively, including interactive `zmx attach`.

isx installs zmx 1.0 or later, and host zmx reaches its sessions only when it is 1.0 or later too.
An instance built with 0.8 keeps it until replaced: host `zmx list` shows its sessions as unreachable, and attaching waits without an error.
`isx shell` attaches inside it; a branch of the template rebuilt with `isx build --out-of-sync` gets 1.0.

On macOS, where Incus runs inside a VM, host-side socket sharing is not available.
zmx sessions still work inside instances: `isx shell` (or Enter in the TUI) auto-attaches, and sessions persist across disconnections.

isx links a session only from a zmx directory nobody else can change, and warns otherwise.
That can happen when `/tmp/zmx-<uid>` was made by another user; set `ZMX_DIR` to a directory of your own.

### Context Optimization (headroom)

The built-in `headroom` tool installs [Headroom](https://github.com/nicobrenner/headroom), a context optimization proxy for Claude Code.
It runs as a local proxy on port 8787 that compresses conversation context, reducing token usage and improving response quality on long sessions.
The tool also registers an MCP server with Claude Code for direct integration.

```yaml
name: tpl-headroom
parent: tpl-minimal
tools:
  - headroom    # auto-installs claude via requires
```

The tool sets `ANTHROPIC_BASE_URL=http://localhost:8787` so Claude Code routes through the optimization proxy.
The proxy runs as a systemd user service and starts automatically when the instance boots.

### Java Sources of Dependencies (jasolo)

The `jasolo` tool gives every coding agent in the instance the jasolo MCP server.
An agent asks it for the source of a class in a dependency, at the version the project uses.

It reads the template's own clones with `git show`, so a checkout is never touched.
Otherwise it reads the `-sources.jar` files in `~/.m2/repository`.
When a sources jar is missing there, jasolo downloads it with `mvn`.
That download asks Maven Central and the repositories in `~/.m2/settings.xml`, not those a project's `pom.xml` adds.

It needs a JDK 21 or newer on the `PATH`, and Maven for those downloads; `tpl-java` and its children have both.

```yaml
tools:
  - jasolo
```

It scans every repository the template and its parents clone, with no configuration.
Set its `git_roots` parameter to scan other directories instead, separated by commas.
A version jasolo finds no tag or branch for in a clone is read from the sources jar.

### Sessions in tmux

The `tmux` tool installs [tmux](https://github.com/tmux/tmux), so a shell or an agent in the instance keeps running after you close your terminal.
Its configuration turns on extended keys, so an agent's screen receives key combinations such as Shift+Enter.

`isx shell <instance> --session <name>` enters a tmux session of that name, and creates it when it is missing.
A plain `isx shell` opens a shell outside tmux, unless you set `auto_attach`:

```yaml
tools:
  - tmux:
      auto_attach: "true"
```

Every `isx shell` then enters the session `isx`, and `--no-attach` opens a plain shell instead.
From a host terminal that itself runs tmux, isx skips that session, so you do not get one tmux inside another.
A template with both `tmux` and `zmx` uses the one that auto-attaches, and zmx when neither does.
[`isx shell`](CLI.md#isx-shell) lists the session options.

### Shell prompt (starship)

The `starship` tool installs the [Starship](https://starship.rs) prompt for the instance's user, in bash.
The prompt starts with the instance's name in brackets, so you can tell an instance's shell from your host's.
After it come the directory, the Git branch and status, and the time a long command took.
Its configuration is `~/.config/starship.toml` in the instance.

### SSH access (sshd)

The `sshd` tool installs an OpenSSH server that starts with the instance and accepts keys only, never a password.
isx adds its own key and your public key on each start, and writes a `Host` entry on your host, so `ssh <instance-name>` connects.
[Remote IDE Access](#remote-ide-access) says where isx keeps the key and the entries.

The tools that reach an instance over SSH, such as `vscode-remote`, `idea-backend`, `herdr`, `rex` and `orca`, add `sshd` themselves.

### Containers in an instance (podman)

The `podman` tool installs Podman with the `docker` command and a Docker socket, so a tool that expects Docker, such as Testcontainers, works unchanged.
It sets `DOCKER_HOST` to that socket, and lets the Testcontainers cleanup container run privileged.

In rootful mode it lays a small tmpfs over `/dev/.incus-mounts` at each boot, since Podman's privileged mode cannot read the directory Incus keeps there.
Incus moves an unshifted disk added to a running instance through that directory, so with the mask such a disk does not mount.

On a Linux host whose AppArmor restricts user namespaces, as Ubuntu's does by default, containers in an instance fail until `isx init` lifts the restriction, which it asks before doing.

The proxy caches image layers and manifests on your host, as [Caching](CONFIGURATION.md#caching) describes.
A nested container gets no credential unless you pass one to it: [Credential proofs](CREDENTIAL-PROOFS.md).

| Parameter | Values | What it sets |
|-----------|--------|--------------|
| `mode` | `rootful` (default), `rootless` | Whether the socket is the system's, shared by every user, or the instance user's own |
| `short-names` | `enforcing` (default), `permissive` | Whether an image name with no registry is refused or taken from `docker.io` |
| `compose` | `false` (default), `true` | Whether to install `podman-compose` |

### Docker in an instance (docker)

The `docker` tool installs Docker Engine and the Buildx plugin from Docker's own repository for Fedora.
dnf checks every Docker package against Docker's signing key, which the tool holds.
That includes the updates a later `dnf upgrade` takes from Docker's repository.

Testcontainers and other tools that expect Docker find it at `/var/run/docker.sock`, and agentuser reaches it through the `docker` group.

The daemon starts on the first connection to its socket, so an instance that never runs a container does not pay for it.
A container with a restart policy therefore comes back after a reboot only once something uses Docker.
The tool installs `iptables-nft`, since Docker cannot set up its network with the legacy iptables in an instance.

`docker` and `podman` cannot share an image, since both install the `docker` command and its socket.
`isx build` refuses a template that lists both, or whose parent installs the other.
As with Podman, a Linux host whose AppArmor restricts user namespaces needs `isx init podman` first.

The proxy caches image layers and manifests on your host, as [Caching](CONFIGURATION.md#caching) describes.
A nested container gets no credential unless you pass one to it: [Credential proofs](CREDENTIAL-PROOFS.md).

| Parameter | Values | What it sets |
|-----------|--------|--------------|
| `compose` | `false` (default), `true` | Whether to install the Docker Compose plugin, `docker compose` |

### isx in an instance (nested-isx)

The `nested-isx` tool installs isx from the same COPR repository a Fedora host uses, and runs `isx init` at build time.
Every instance then starts with an isx and an Incus of its own, which are separate from your host's.
It is what [`isx workshop --verify-builds`](CLI.md#isx-workshop) needs, so that the agent can build a template before proposing it.

It works only in a template of `type: vm`, since an isx inside a container instance cannot run instances yet.
A VM needs a Linux host with KVM, so macOS cannot use the tool.
The instance's isx is the latest release, which may differ from the version on your host.

When the workshop starts, `isx workshop --verify-builds` starts that isx's proxy.
It also makes `inherit` its default account for each credential you have an account for.

That isx holds no credential: its instances use the workshop's own accounts through your host's proxy.
[Inheriting the outer instance's account](CONFIGURATION.md#inheriting-the-outer-instances-account) says what that shares.
A tool whose domains come from `config.yaml`, such as `gh-enterprise`, gets no credential there: [Domains from config.yaml](#domains-from-configyaml) says why.

A build inside the instance downloads its base image and builds its parents, so it takes the VM's memory and disk.
The VM gets the memory [`isx branch --memory`](CLI.md#isx-branch) gives a VM by default, and its disk grows with each image the isx inside keeps.

### Performance analysis (perf)

The `perf` tool installs `perf`, `bpftrace` and the BCC tools, for profiling and tracing what runs in the instance.
It configures nothing else.

### Native builds (graalvm)

The `graalvm` tool installs GraalVM Community Edition under `/opt/graalvm`, with the C toolchain `native-image` links against.
It puts `native-image` on the `PATH` and sets `GRAALVM_HOME`.
It does not set `JAVA_HOME`, so your template chooses the JDK that `java` and Maven run on.
`isx tools show graalvm` names the version.

A native build needs several gigabytes of memory while it runs, which the tool declares.
isx warns when you give an instance less, as [Memory a Tool Needs](#memory-a-tool-needs) describes.

### Maven (maven-3 and mvnd)

The `maven-3` tool installs Apache Maven as `mvn`, and `mvnd` installs the Maven Daemon, which keeps a JVM running between builds.
Both add bash completion, and neither installs a JDK, so add one in your template's `packages:`.
The `mvnd` tool also tells each agent in the instance to prefer `mvnd` for repeated builds, through an [agent note](AGENTS.md#agent-environment-context).

Instances share the Maven artifacts the proxy caches on your host: [Caching](CONFIGURATION.md#caching).

### Command line tools for agents (agent-cli-tools)

The `agent-cli-tools` tool installs the search, query and diff commands coding agents reach for: `rg`, `fd`, `jq`, `yq`, `tree`, `ast-grep` and `difft`.
isx tells each agent in the instance that they are on the `PATH`, so it uses them instead of installing them.
`ast-grep` comes from npm, so the tool also installs Node.js.
The `antigravity` tool adds this tool itself.

### TypeSafe Jev (typesafe)

The `typesafe` tool lets a program in the instance call TypeSafe's API for Jev, its decision model, with a key that stays on your host.
It installs nothing: it sets `TYPESAFE_API_KEY` in the instance to a placeholder, and the proxy adds your real key to requests for `api.typesafe.ai`.

`isx account add typesafe` asks for the key and says where to create it.
Install TypeSafe's SDK or client yourself, in your template.

### Tool Parameters

A tool can define parameters for build-time configuration.

| Type | Options |
|------|---------|
| `string` | optional `pattern` |
| `integer` | `min`, `max` |
| `boolean` | none |
| `enum` | `options` |

Every parameter also takes `default`, `description`, `optional` and `reconfigurable`.
A parameter with no value and no default is an error unless it is `optional` or `reconfigurable`.
A child template may change a `reconfigurable` parameter of a tool an ancestor installed; changing any other parameter of that tool in a child template is an error.

A template's entry for a tool changes only the parameters it writes, for every tool.
Every other parameter keeps the value the template's ancestors gave it, or its default when none did.
To reset a parameter to its default, write it as `null`, such as `- claude: {model: null}`.

A child's change to a `reconfigurable` parameter runs the tool's `reconfigure` commands when it has them, and otherwise the whole install again, downloads included.

A parameter `memory` is `${param_memory}` in `run`, `run_as_user`, `verify`, env values and file paths and content:

```yaml
# tools/my-server.yaml
name: my-server
parameters:
  memory:
    type: string
    default: "2g"
    pattern: "^[0-9]+[gGmM]$"
env:
  - name: SERVER_MEMORY
    value: ${param_memory}
```

Pass parameter values using the map form in image definitions (the `idea-backend` memory example above shows this pattern).

### Memory a Tool Needs

A tool can say how much memory it needs, so isx can warn when an instance gets too little.
`resident` is what the tool holds for as long as it runs.
`peak` is what it needs on top of that for a short while, such as while it builds an index.

```yaml
# tools/idea-backend.yaml
resources:
  memory:
    resident: { parameter: memory, plus: 1GiB }
```

Each amount is a size such as `768MiB` or `2GiB`.
It can also be the size one of the tool's parameters holds, plus a size on top.
That parameter needs a default size.
Take every figure from a measurement of the tool, never from a guess.

isx adds the needs of every tool in the template and its parents when it builds the template.
It counts every `resident` amount, the largest single `peak`, and about 160 MiB for the system itself.
The total is an estimate, since tools rarely all need their peak at once.

When a branch gets less memory than that, isx warns, names the tools that ask for the most, and gives the `--memory` size to pass.
A VM gets at least the total by default, up to 60% of the host's memory.
A template from a cloned project gets the warning, but never more memory than the usual default.

On macOS, a container cannot get more memory than the VM that runs the instances has.
When that VM is too small for the tools, the warning says so, and how to give the VM more if the Mac has enough.

### MCP Servers

A tool declares each MCP server it provides once, under `mcp:`.
The build registers every server with every coding agent in the image, from Claude Code to Bob Shell.
The order of the tools does not matter, and neither does the template that installed an agent.
A child template that adds Codex gets its ancestors' servers too.

```yaml
# tools/my-mcp.yaml
name: my-mcp
mcp:
  - name: my-mcp
    description: What the server offers, shown to Pi's model
    command: [my-mcp-server, --stdio]
    env:
      MY_MCP_ROOTS: "${isx_repo_paths}"
  - name: my-remote
    url: https://mcp.example.com/mcp
    bearer-token-env: MY_REMOTE_TOKEN
    call-timeout: 30m
```

A server is either a stdio `command` with an optional `env`, or an `https://` `url`.
The command must be on agentuser's `PATH` when the build ends, or the build fails.

`${isx_repo_paths}` in `command` or `env` becomes the paths of the template's repositories, separated by commas.
A variable whose value ends up empty is not set.

A `command` argument after the program that is the placeholder alone becomes one argument per path, and none without repositories.
So write a flag's value as `--root=${isx_repo_paths}`, which keeps the paths in one argument.
As its own argument after `--root`, the paths follow the flag as separate words, and the flag gets no value when there are none.

An HTTP server gets its credential from `bearer-token-env`, the variable each agent reads when it connects, as `Authorization: Bearer`.
It must be one of the tool's own `proxy.placeholders`, and the URL's host one of its `proxy.auth` domains, as in `atlassian-mcp`.
So the proxy checks the proof before it adds the credential.

An HTTP server can also be repeated for each server of a list, with `for-each:` as in "One entry per server" above.
Its name holds `${servers.label}`, and its URL starts with `https://${servers.host}`, a field a repeated auth entry serves.

The build registers one server for each host the proxy serves, so a skipped host gets no server.
A server added to `config.yaml` reaches an agent at the next template build.

Each agent gives up on a call to a server after its own default time, which differs between agents.
Codex, for one, ends any call after a few minutes, even while the server reports progress.

`call-timeout` sets how long every agent waits for one call to this server: a whole number with one unit (`90s`, `30m`, `2h`, `1d`), at most a day.
Without it, each agent keeps its default.

The longer the timeout, the longer a call that hangs keeps its agent waiting, unless the user cancels it.
Some agents also apply this time to starting the server and listing its tools.

A tool whose `env` names a credential is refused, so no credential is written into any agent's config.
The name `isx` is reserved for isx's own server.

A server that a tool no longer declares is removed from each agent at the next build.
An entry you add to an agent yourself is left alone.
Antigravity CLI reads no variable in its MCP config, so a server with `bearer-token-env` reaches it through a small stdio bridge that reads the variable when agy starts it.

### Tool Actions

A tool can declare runtime actions that appear in the TUI: press F9 on a running instance, or Enter to run the template's default action.
From the CLI, `isx run <instance> --action <tool:action-id>` invokes one.
Running `isx run <instance>` with no `--action` flag executes the template's default action.

Actions can be declared in YAML tool definitions or programmatically by Java tools.
The built-in `claude`, `pi`, `opencode`, `gemini-cli`, `antigravity`, `bob` and `codex` tools each contribute a shell action that launches the agent when a template's `tools` list includes them.

#### Action entry fields

`label` and `type` are required; the other fields are optional.

| Field | What it does |
|-------|--------------|
| `label` | Display text shown in the F9 menu; only the repo variables apply, not `${ip}`, `${name}` or `${parent}` |
| `type` | One of `url`, `command`, `shell`, `copy-to-clipboard` |
| `id` | Stable identifier for referencing from `default-action: tool:action-id` |
| `requires_running` | Whether the instance must be running (default `true`) |
| `expand` | Set to `repos` to generate one action per declared repository |
| `auto_return` | Return without waiting for a key after the action completes (default `false`); a `shell` action never waits, and the TUI never waits after a `url` or `copy-to-clipboard` action |

Each type takes one field of its own.

| Type | Field | What it holds |
|------|-------|---------------|
| `url` | `url` | URL to open in the host browser |
| `command` | `command` | Shell command to run on the host |
| `shell` | `command` | Command to run inside the instance as an interactive terminal session |
| `copy-to-clipboard` | `text` | Text to copy to the host clipboard; shown instead where isx reaches none, such as over SSH |

Two fields control where else an action shows.

- `shell_menu`: when `true`, the action also appears in the F12 shell status bar menu during `isx shell` sessions.
  Only `url` actions can appear in that menu, as they open on the host without taking over the terminal.
- `shortcut`: the single key that runs the action from that menu.
  It is one printable ASCII character, not shared with another menu action (case-insensitively); an action without a usable shortcut is left out of the menu with a warning.
  The menu keeps `d`, `r`, `c` and `s` for [its own entries](CLI.md#isx-shell), such as leaving the session.

A `url` action may also set `macos_app`, the bundle identifier of the macOS app the URL ends up in, such as `com.jetbrains.gateway`.
In the seconds after the URL opens, isx brings that app to the front a few times, for an app that would otherwise show its window behind the terminal.
It has no effect on Linux.

isx ignores `macos_app` on a tool from a project's `.incus-spawn/tools/`.

Template variables available in `url`, `command`, and `text`: `${ip}`, `${name}`, `${parent}`.
When `expand: repos` is set, repo-specific variables are also available: `${repo_name}`, `${repo_path}`, `${repo_url}`.

```yaml
actions:
  - label: "Open repo '${repo_name}' in Gateway"
    type: url
    expand: repos
    url: "jetbrains-gateway://connect#idePath=%2Fopt%2Fidea&host=${name}&port=22&user=agentuser&type=ssh&deploy=false&projectPath=${repo_path}"
  - label: "Launch agent"
    id: launch
    type: shell
    command: "my-agent --continue"
    auto_return: true
```
