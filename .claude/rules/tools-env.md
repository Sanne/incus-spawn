---
paths:
  - "common/src/main/java/dev/incusspawn/tool/**"
  - "common/src/main/resources/tools/**"
  - "common/src/main/java/dev/incusspawn/config/Env*.java"
  - "common/src/main/java/dev/incusspawn/lifecycle/*Integration*.java"
  - "cli/src/main/java/dev/incusspawn/command/McpServerRegistration.java"
---

# Tool System

Read the parameters a template chain gives a tool through `ChainParameters` (or `BuildTools.Installed` in a build), never from the nearest layer listing the tool: an entry changes only what it writes, so the nearest entry alone disagrees with the build (#2934, design/templates.md "A template's entry changes only what it writes").
A tool whose parameter names something of another, as a model names its provider's model, declares it in `ToolSetup.followingParameters`, so a child that changes the one gets the default of the other.

`ToolSetup` interface with two implementations:
- **YAML tools** (`ToolDef` + `YamlToolSetup`): declarative definitions in `common/src/main/resources/tools/`.
  Download entries may set `extract`, `destination_file`, or both; `~/` destinations resolve under `/home/agentuser`.
  Execution order: packages -> downloads -> run -> run_as_user -> files, then `ToolVerifier` runs each `verify` after `writeEnvFile()` -- as `agentuser` in a login shell unless the tool sets `verify_as_root: true` (root-only checks such as `sshd -t`), which then run in root's own environment (`env -i`, `HOME=/root`, root's default `PATH`) **without** `isx-env.sh`, so nothing they do lands in agentuser's home.
  There is no ownership repair afterwards; do not add one back (#931).
  A child's change of a reconfigurable parameter runs only the `reconfigure:` section's `run` and `run_as_user` when the tool has one, else the whole install again (#2829); a step it reruns must replace what it wrote before, and `files:` are not rewritten (`ToolDefValidator.unappliedReconfigures` warns on a reconfigurable parameter that a step or file outside the section reads).
  A `files:` entry replaces its file, unless it sets `merge: json`: then `JsonFileMerge` deep-merges its content into the JSON object already there (jjq's `deepMerge`: objects key by key, arrays replaced) and writes the content alone when there is no file or an empty one (#2347).
  An existing file that is not a JSON object fails the build; `ToolDefValidator.invalidFileMerges` refuses, where definitions load, another `merge:` value or content that is not a JSON object with each declared `${param_*}` read as a number.
  A `files:` entry's `mode:` is `chmod`ed after the write and the `chown`; `ToolDefValidator.invalidFileModes` refuses anything but three octal digits (so no setuid, setgid or sticky bit) and a mode on a `merge: json` entry (#3287).
  The base image ships no system bus, so logind is opt-in per tool (#1520): a tool that lingers or installs a systemd user unit lists `dbus-broker` and `systemd-pam` in `packages:` and writes `/var/lib/systemd/linger/agentuser` directly (podman, headroom); `loginctl enable-linger` fails at build time, and `ToolDefValidator.lingersThroughLoginctl` warns on it, from the loader too.
  `ToolDefValidationTest` checks the built-ins.
  A step never runs `chown -R` on the home or a hidden directory in it, where a template may mount a read-only host resource: create the files in `run_as_user`, or name each path (`ToolDefValidator.ownsHomeRecursively`, #3705); a Java tool uses `Container.chown`.
  Environment variables are declared via `env:` entries and collected centrally by `GuestProvisioning.writeEnvFile()`.
- **Java tools** (classes implementing `ToolSetup`, listed in `ToolDefLoader.CDI_TOOLS`): for tools needing programmatic logic (`ClaudeSetup`, `CodexSetup`, `CopilotSetup`, `GhSetup`, `GhEnterpriseSetup`, `PiSetup`, `BobSetup`, `GeminiSetup`, `OpencodeSetup`, `AntigravitySetup`).
  Declare env vars via `envEntries(Map<String,String>)` method.
  Tools can declare a `feature()` to gate themselves behind an opt-in feature flag in `SpawnConfig.features` (no built-in tool does today: `codex` graduated out of the `openai` flag, and `typesafe` out of its own).
- Bob Shell 2.1 reads `session.maxTurns` and `session.compactionThresholdPercent` in its user settings.
  Parameter resolution rejects negative turn limits and the legacy `checkpointing` parameter with migration guidance (design/templates.md "Bob Shell session settings").
- npm CLIs install through `NpmGlobalInstall`.
  `CodexSetup` and `CopilotSetup` declare a `PlatformSplitCli`: their real binaries are optional platform packages, which npm silently skips on a failed download (exit 0, launcher only -- #808).
  After install, and after `npm update -g` in `update-all`/`project update` (`NpmUpdate`), the platform package is resolved with node as root, reinstalled if missing, then the step fails.
  Reinstalls after the first, and npm installs or updates that fail with E404 or ETARGET, wait out `REGISTRY_RETRY_DELAYS` (one budget per npm command or repair pass): a new release's platform builds land minutes after its launcher (#1757).
  Never verify by running the CLI: that writes caches into the template.
  The same holds for a tool's `verifyCommand`: one whose `--version` writes into agentuser's home has none, and `ToolVerifyDeclaredTest.NO_CHECK` says why.
  A new CLI with this package shape adds itself to `PLATFORM_SPLIT_CLIS`.
  Codex's footer uses `tui.status_line = ["model-with-reasoning", "current-dir", "permissions"]` and a full-access named permission profile, plus `web_search = "live"`: a custom profile does not get the live search `danger-full-access` implies.
  Full access rests on Codex classifying that profile as unsandboxed, which `@openai/codex` upgrades (unpinned, moved by `npm update -g`) can change: re-check it on an upgrade; `test-codex.sh` asserts `codex exec` reports `sandbox: danger-full-access`.
  Codex 0.162.1 renders the profile name verbatim, so its name carries `Running unconstrained in isx [version] [container]` without a patched binary.
  `/etc/profile.d/isx-zz-codex-footer.sh` refreshes that name from `ISX_VERSION` and `ISX_CONTAINER` at login, preserving other settings and any user-selected permission profile.
  Pi's footer shows the same message through a root-owned extension, `/etc/isx/pi/isx-status.ts`, listed in `~/.pi/agent/settings.json`'s `extensions`; it reads both variables when Pi starts.
  It writes `defaultThinkingLevel` there only when `effort` is set, so Pi keeps its own default otherwise (#2548).
  `OpencodeSetup` is not a `PlatformSplitCli`: after its `--ignore-scripts` install it runs `opencode-ai`'s `postinstall.mjs` (`LINK_SCRIPT`), which replaces the stub launcher with the platform binary and fails when it cannot.
  The script runs the binary, so it gets a scratch `HOME` and `TMPDIR`: a root-owned `/tmp/opencode` would lock agentuser's opencode out.

`ClaudeSetup` (`claude`) accepts Claude Code's model aliases (`opus`, `sonnet`, `haiku`, `fable`, `best`, `opusplan`, `opus[1m]`, `sonnet[1m]`, `fable[1m]`) as well as `claude-*` IDs in `model`, and writes `effort` under `modelSettings.<model>.effortLevel` in `~/.claude/settings.json` (#2534, #2548).
Claude Code resolves an alias key there to the model that alias selects on the active provider, while a canonical entry `/effort` saves later takes precedence.

`OpencodeSetup` (`opencode`) writes `~/.config/opencode/opencode.json` in opencode 1.x's forms: `permission`, `autoupdate: false`, `share: disabled`, `instructions: ["/AGENTS.md"]` and a pinned `model` (by default the `anthropic` one `opencode-default` names in `models.yaml`), and a `small_model` only from the separate `small-model` parameter, never from `model` (#2220).
Its `effort` parameter is written as the `variant` of the `build` and `plan` agents, each naming the template's model, since opencode applies an agent's variant only on its own model; it needs a model, which the `anthropic` default supplies (#2530).
Its `permission` allows only what opencode asks about by default, so the plan agent keeps its edit deny.
Like Pi it has a `provider` parameter (`anthropic`, `openai`, `google`, or one isx does not manage) and no credential of its own.
For `anthropic` it reads its own placeholder, `OPENCODE_ANTHROPIC_API_KEY` (claude namespace), through `provider.anthropic.options.apiKey: "{env:...}"`, never `ANTHROPIC_API_KEY`, which would change Claude Code's auth.
`openai` and `google` reuse Codex's `OPENAI_API_KEY` and Gemini's `GEMINI_API_KEY` placeholders.
Its action resumes the latest top-level session in its directory, read from `~/.local/share/opencode/opencode.db` with `sqlite3`, as Bob's does.
Pi and opencode also take `providers` (#2674), a space separated list of providers isx manages (a comma is taken too, but YAML splits at one inside `{...}`), whose models a session can change to.
Each listed provider gets its placeholder and spends its namespace exactly as `provider` does, so a missing account refuses the branch; `provider` alone decides the default provider, model and effort.
A provider isx does not manage is refused there by the parameter's pattern, since isx would add nothing for it.

`GeminiSetup` (`gemini-cli`) installs `@google/gemini-cli` and writes `~/.gemini/settings.json` with optional `model.name`.
Its `effort` parameter is written as a `modelConfigs.customOverrides` entry matched on that model, setting `thinkingConfig.thinkingLevel` in upper case, so Gemini CLI's helper requests on other models keep their thinking budget; it needs `model` (#2530).
It disables telemetry, usage statistics, self-updates and notifications, startup tips, the banner and home-directory warnings, folder trust prompts, and inner sandboxing.
It writes `~/.gemini/policies/isx-auto-approve.toml`, a priority-zero allow-all user policy for default, auto-edit, and YOLO modes.
The policy also applies to direct and headless launches, excludes plan mode, and permits higher-priority user overrides.
At the end of either build path, `GuestProvisioning.writeAgentContext()` copies the resolved environment instructions to `~/.gemini/extensions/isx/GEMINI.md` as `agentuser`, the context file of the `isx` extension whose manifest `GeminiSetup` writes, so the user's `~/.gemini/GEMINI.md` stays theirs.
It reads that path from `ToolSetup.environmentContextPath`, which `PiSetup` (`/AGENTS.md`) and `ClaudeSetup` (`/etc/claude-code/CLAUDE.md`) declare too; theirs are hardlinks to one stored copy (`AgentInstructions`).
`CodexSetup` declares `/etc/codex/requirements.toml` and renders the instructions into it as TOML (`renderEnvironmentContext`).
The tool leaves `context.fileName` unset.
It selects `security.auth.selectedType: gemini-api-key` and exports only `GEMINI_API_KEY=gemini-placeholder` at build time.
Its `proxy.placeholders` declaration fills that variable with the stable `gemini` namespace proof at login; Gemini reads it when launched, without a credential file or wrapper.
The generic header route injects the selected host account's `apiKey` into `x-goog-api-key` for exactly `generativelanguage.googleapis.com`, after proof verification.
The `gemini` namespace uses the generic account menu and config tree, so no typed `SpawnConfig` class or special proxy branch is needed.
Install, reconfigure and `refreshInherited` remove the old `/etc/profile.d/isx-gemini-login.sh` notice.
Inherited-tool refresh sets the API-key auth selection while preserving the parent's model and other settings; interactive Gemini requires this selection even with `GEMINI_API_KEY` set.
Existing instances need a template rebuild and a new branch; the action keeps `bash -lc gemini` so their legacy login notice still guards launches through zmx until then.
Google OAuth remains outside Gemini CLI's integration; Antigravity CLI's Google sign-in is served apart (#2443, below).
`AntigravitySetup` (`antigravity`) installs Google's `agy` from a tarball pinned by sha256 (the release manifest's sha512 checked when the pin was taken), links `/usr/local/bin/agy`, and exports `AGY_CLI_DISABLE_AUTO_UPDATE=true` so the pin is what runs.
It has no proxy entry: it spends the `gemini` namespace through Gemini CLI's, exporting the same `GEMINI_API_KEY` placeholder, which agy sends as `X-Goog-Api-Key` to `generativelanguage.googleapis.com` with `modelProvider: gemini` (#2366).
With a `gemini` account of `type: google` (#2443) the build leaves `modelProvider` out and writes `/etc/profile.d/isx-zz-antigravity.sh`, which seeds agy's file token store (`~/.gemini/antigravity-cli/antigravity-oauth-token`, used when there is no keyring) with `ya29.isx_<digest>` and `1//isx_<digest>` from `GEMINI_API_KEY`, and patches an isx look-alike of another digest; agy then signs in through the proxy (`GoogleAuthRoute`, `proxy.md`).
The mode is the `gemini` namespace's baked identity (`google` or `api-key`, `AntigravitySetup.accountMode`), declared and re-derived by `GeminiSetup`, the namespace's owner, because account selection never asks a tool without a proxy entry (`AntigravityAccountModeTest`), and its re-derive returns the restart a running agy needs, which `isx account set` and the TUI warn with; `install(c, params, selection)` and `reconfigure(c, params, selection)` read the template's account, so a child template's own `accounts:` give its inherited copy the mode its stamp names.
`GeminiSetup.ACCOUNT_SHAPE` holds the namespace's typed accounts (`type` and `apiKey`), `hostedSignIn()` offers the Google account in `isx init`, and `describeAccount` names the session's email.
Its ADC mode would keep a credential in the guest and stays unconfigured.
It merges its settings into `~/.gemini/antigravity-cli/settings.json` (every tool call proceeds, no terminal sandbox, the home trusted), writes `cache/onboarding.json` when missing, and takes the instructions as an always-on rule, `~/.gemini/config/rules/isx.md`, with front matter before the heading.
After tool setup the build adds each of the chain's clones to that file's `trustedWorkspaces` (`GuestProvisioning.updateAntigravityTrust`, #2465).
Its MCP client merges `~/.gemini/config/mcp_config.json`; agy expands no variable there, so a server with `bearer-token-env` is written as a stdio server running `McpStdioBridge`, which reads the variable (#2476).
Its skills directory, `~/.gemini/config/skills`, is a link to `~/.agents/skills`, made in the same exec as its directories (`AntigravitySetup.linkSkillsScript`), since agy reads no `~/.agents/skills`; `SkillInstaller` repairs it beside `~/.claude/skills` when a layer installs skills (#2472).
Pi's `google` provider is the Gemini API too: `PiSetup` exports the same `GEMINI_API_KEY` placeholder and spends the `gemini` namespace (#1114).
Its `google-vertex` provider (isx's `vertex` is written as Pi's `google-vertex`) spends the Claude Vertex AI account through `GOOGLE_CLOUD_API_KEY`, whose prefix is `AIza` and namespace `claude`; see `proxy.md`.

Tools can declare an `agent_note:` (exposed uniformly via `ToolSetup.agentNote()`, overridden in `YamlToolSetup`; Java tools may override it too).
It is an always-true fact that must be known *before* the first relevant action, rendered by the build into the agent instructions (see `.claude/rules/build.md`).
It travels with the tool, so every template installing it inherits the note.
Unlike `description` it **is** part of `contentFingerprint()`, so editing one rebuilds -- and mind the blast radius: a tool note marks **every template installing that tool** out of sync, not just one.
A note costs tokens in every session and the agent follows it in every session, including tasks it wasn't written for, so add one only when leaving it out would cause a wrong action.
Procedural how-to content belongs in a skill, which loads on demand rather than in every session.
Tools can declare `skills:` themselves (same `SkillsDef` shape as images, exposed via `ToolSetup.skills()`, installed by `installSkills` alongside the image's and deduped against them).
Bare skill names in a tool resolve against the **tool's** `skills.repo`, not the image's.
Tools the layer only *reconfigures* are skipped.
An ancestor installed them, so their skills are already in the image, and re-fetching would make a parameter-only rebuild depend on the skill source still being reachable -- the same reason `collectEffectiveSkills` subtracts ancestor skills.
A `skills` block with `ref` (a tag), `commit` (the commit it names) and `path` reads its bare names at that commit, each as its whole directory, through `PinnedSkills` (#2354, design/templates.md "A tool's own skills are pinned to its release").
Every file is read at the commit and checked against its tree's blob ID, a moved tag fails, and the cache is keyed by commit; a re-pin `rm -rf`s the old directory before `filePushRecursive`.
`SkillsDefConverter.pinProblem` refuses a `ref` without its full `commit`, and the pin is fingerprinted only when set.
Both fields are opt-in and most built-ins declare neither; `mvnd` carries a note because the bare name gives an agent no reason to prefer it over `mvn`, while `zmx`/`starship` need nothing.
Don't restate the tool's `description`, and don't list what's installed -- the generated file already does that.
Notes are best written reactively, after observing an agent get something wrong; speculative ones tend to spend context on advice nobody needed.

**Tools declare MCP servers once** (#2206, design/mcp.md "Tools declare MCP servers for every agent").
A tool's `mcp:` entries (`ToolDef.McpEntry`, `ToolSetup.mcpServers`, resolved into `McpServer`) are a stdio `command` with `env`, or an HTTPS `url` with `bearer-token-env`; no key belongs to one agent.
`McpServerRegistration.register` runs once per build, in both build paths, after every tool's setup and every layer's clones, over the whole chain's tools (an ancestor's tool a layer reconfigures counts once, with the layer's parameters).
It registers every server with every agent whose `ToolSetup.mcpClient()` is set (`McpClients`: Claude Code, Codex and Pi through their own `mcp add`/`mcp remove` as agentuser, opencode, Gemini CLI, Antigravity CLI, Copilot and Bob by a merge into their JSON config, Antigravity CLI through `McpStdioBridge` for a server whose token is a variable), so a tool declares its server there rather than calling an agent's CLI from `run_as_user` or its own install (`headroom`, Claude-only by design, and `idea-backend`'s loopback `http://` server, which `mcp:` does not take, still do).
A new agent implements `mcpClient()`; nothing else changes.
The agent instructions name the servers every agent got (`McpServerRegistration.register`'s result) on a line of their own, and leave a tool that only gives servers (`ToolSetup.onlyMcpServers`) off the installed tools.
An entry's optional `call-timeout` (`McpServer.callTimeout`, #3221) is written by every adapter into its agent's own per-server key, in the unit that agent reads; a new adapter writes it too, and never through a global setting, which would change every server's deadline.
Root's record `/var/lib/isx/mcp-servers` (`<agent> <server>` lines) lets a later build remove a server no tool declares any more; an entry isx did not record is left alone.
A build with no agent does not read the record: a copied rootfs never loses a tool, so only a child built from a parent image older than a definition that dropped its agent keeps that agent's entries, until the stale parent is rebuilt.
A stdio command not on agentuser's login PATH fails the build, and so do two tools declaring one server name.
`ToolDefValidator.invalidMcpServers` refuses, where definitions load, an entry that is neither form, a `call-timeout` outside `McpServer.parseCallTimeout`'s bounds, a URL that is not HTTPS, a name outside `McpServer.NAME` or the reserved `isx`, an `env` key `SecretRedactor.looksSecret` names, a `bearer-token-env` that is not one of the tool's own exported `proxy.placeholders`, and a bearer URL whose host is none of its `proxy.auth` domains.
A `for-each` entry instead names its item by `${<list>.label}` and its host by the lone `${<list>.<field>}` domain of a `for-each` auth entry over the same list (`forEachProblem`); `McpServerRegistration.servedItems` expands it from the proxy's resolution, so no server is registered for a host the proxy dropped.
A credential travels only as that proof, which each agent reads when it connects and the proxy checks before it injects.
`${isx_repo_paths}` in an entry's `command` or `env` becomes the chain's repository paths, as design/mcp.md "Tools declare MCP servers for every agent" says; `jasolo`'s `git_roots` defaults to it, so it scans the template's clones unconfigured.
The entries are part of `contentFingerprint()`.

**Tools declare the memory they need** (#2355, design/templates.md "Tools declare the memory they need").
`resources.memory` holds `resident` and `peak`, each a size or `{ parameter, plus }` (`ToolDef.Resources`, `ResourcesConverter`, `ToolSetup.resources()`); `ToolDefValidator.invalidResources` refuses a parameter the tool does not declare or whose default is missing or not a size.
`BuildTools.memoryNeed` sums the chain's `resident`, adds the largest `peak` and `MemoryNeed.GUEST_BASELINE`, and `tagTemplateMetadata` stamps it as `Metadata.MEMORY_NEED`, which every copy keeps.
`BranchFlow.defaultsFor` reads the stamp from the source it already read: a trusted VM's default RAM is raised to it, up to 60% of the host, and `warnIfMemoryShort` warns when the branch gets less; `BuildCommand.vmBuildMemory` does the same for a VM build.
Every figure comes from a measurement in docs/dev/PERFORMANCE-NOTES.md.

Resolution via `ToolDefLoader` (later overrides earlier): built-in YAML -> user YAML -> search paths -> project-local YAML.
Java CDI tools are used as fallback when no YAML tool matches.
The Java tool instances themselves live in `ToolDefLoader.CDI_TOOLS`; what they may hold, since it is initialized at native-image build time, is in `.claude/rules/native-image.md`.

Tools can declare runtime actions (`ActionEntry`) shown in the TUI's F9 actions menu and available via `RunCommand` (`isx run`).
Both YAML tools (via `actions:` in the YAML) and Java/CDI tools (via `ToolSetup.actions()`) can contribute actions.
A YAML tool's `ToolSetup.actions()` returns its `actions:` too, which is what `isx tools show` lists (#1226); the action resolvers still read the `ToolDef` directly and walk only `CDI_TOOLS` through `actions()`, so nothing is listed twice.
An action with `shell_menu: true` and a one-key `shortcut` also appears in the shell status bar's F12 menu (`ShellMenu.of`, url actions only; see `.claude/rules/incus.md`).
F9 runs in-process actions through `ToolAction.executeWithoutPrompting` (#982, `TuiActionDispatchTest`); `execute`, which may ask only through the `Prompts` it is handed (`isx run` passes `Prompts.terminal()`, so with no terminal it errors instead of proceeding unconfirmed, #1786), is only for `isx run` and deferred `command` actions.
Templates select a default action via `ImageDef.defaultAction` (`default-action` in YAML), which is run on Enter in the TUI or when executing `isx run <instance>`.
The reference format is `tool-name` (single action) or `tool-name:action-id` (multiple actions).
A shell action or `shell-command` runs as the first job of an interactive bash (`InteractiveShell.underJobControl`, #2333), so Ctrl+Z stops it at a prompt and `fg` resumes it (design/instances.md).
Without a job-control shell above it the kernel discards Claude Code's `SIGTSTP`, and the session is lost.
A reference that does not resolve is named with why, in the same words in the TUI's status line on Enter and on `isx run`'s stderr before it opens a shell (`ActionResolver.unresolvedReason`, #1444): `tool not found`, `action id not found or ambiguous`, or `ambiguous, use tool:action-id`; only a template with no reference gets "No default action configured".
`default-action` inherits through the parent chain (child overrides parent, and `-`, `ImageDef.NO_DEFAULT_ACTION`, clears it for a shell, #2058) and is intentionally excluded from `contentFingerprint()` so changing it doesn't trigger template rebuilds.
Its metadata stamp (`user.incus-spawn.default-action`, the fallback when the YAML is gone) is instead reconciled onto every up-to-date template at the end of each `isx build` by `BuildCommand.syncDefaultActions()` (see design/instances.md "Metadata outside the fingerprint").

Action resolution logic is centralized in `ActionResolver`, shared by both `Tui` and `RunCommand` (CLI).
The TUI's `InstanceActions` (what F9 offers and what Enter runs) only builds `ActionResolver`'s inputs from the listing, with no Incus client and so no request; it keeps no resolution rule of its own (#1158); only `collectAutoDeps`, the dependencies the new-template dialog lists, still walks `requires` itself, in its own order.
A YAML tool shadows the same-named CDI tool, so only the YAML definition's `feature` gates it, as the build decides (`BuildTools.findTool`); the shadowed CDI tool's own actions, offered when the YAML definition declares none, are offered only while its `feature` is on.
`ActionResolver` handles discovering actions from installed tools, resolving default actions from template inheritance chains, finding specific actions by reference, and building `ActionContext` for execution.
For instances (clones), the installed-tools set comes from `BUILD_SOURCE` metadata (baked at build time) so that action resolution reflects what is actually installed — the current YAML chain may reference tools added after the instance was branched.
A clone's repos, which `expand: repos` actions are offered for, also come from its `BUILD_SOURCE` (`ActionResolver.collectRepos`), so a repo added to the YAML after branching is not offered for a directory the clone does not have (#1445).
For templates, the YAML chain is authoritative -- unless it is gone (the YAML deleted after the build), when the template's own `BUILD_SOURCE` snapshot stands in, as the `default-action` stamp does for the ref.
A layer of the chain whose YAML alone is gone (a deleted parent) takes its tools and repos from the instance's own `BUILD_SOURCE`, which records every layer it was built from, and the ref falls back to the stamp when no layer still on disk sets one; a blank stamp means a plain shell, since every build sets or unsets it (#1158).
The `default-action` ref itself still comes from YAML (YAML-first, metadata fallback) so users can switch between already-installed tools without rebuilding.
Switching to a tool not yet installed produces a "tool not found" error instead of trying to execute a missing binary.
The action a new branch opens with is `ActionResolver.defaultCommandForBranch`, the one rule for `isx branch` and the TUI's branch dialog (#868).
It takes the source and its leaf template as `BranchFlow.preflight` read them (`Preflight.sourceInstance`, `Preflight.template`), so it makes no Incus request, and falls back to a plain shell where the ref names a tool the source was not built with.

**Tool-contributed proxy definitions**: Tools declare proxy entries via a `proxy:` block (YAML `ProxyDef` or `ToolSetup.proxy()` for CDI tools) that registers domains with the MITM proxy for credential injection.
A `ProxyDef` has shared `configuration:` (a map of `ConfigEntry` entries) and a list of `auth:` entries (`AuthDef`), each with a `domains:` list, an optional `paths:` list, and an auth type (`basic`, `bearer`, `header`, or `anthropic`).
When `paths:` is set, the credential is injected only for requests whose path equals a listed prefix or starts with one followed by `/`; query strings are stripped before matching.
Two tools can claim the same domain with non-overlapping `paths:` scopes; an unscoped collision still warns and uses first-wins.
`ConfigEntry` has `config-path` (dot-path into config.yaml, e.g. `"github.token"`), `value` (hardcoded literal), `secret` (boolean), `type` ("string" or "confirm" for y/n prompts like license acceptance), and `description`.
A secret's `check:` (`ToolDef.CheckDef`, #2566) is how `isx init` checks a pasted key: `url`, one `GET` sent with the header the tool's own auth entry for that literal host injects (`SecretCheck`, `CredentialSetup.checkSecret`), or `none` with why nothing can.
`SecretCheckTest` requires one on every built-in secret a generic or Codex step asks for, and `ToolDefValidator` refuses a url whose host is not such a domain.
The check is read from the definition the proxy uses (`CredentialSetup.toolsOf`, without the project's `.incus-spawn/tools/`), never from the one the step was handed, so a cloned repository cannot name where a pasted key goes.
Resolution: `value` > `config-path`.
User-defined tools use arbitrary config paths (e.g. `"myTool.apiKey"`) which are stored via `SpawnConfig.setConfigByPath()` and round-tripped through `@JsonAnySetter`/`@JsonAnyGetter`.
Auth fields use `${configKey}` template references resolved against the shared configuration map -- literals like `"x-access-token"` are passed through unchanged.
Built-in proxy tools are CDI tools declaring `proxy()` directly: `ClaudeSetup` (1 auth entry: `api.anthropic.com` with `type: anthropic`), `GhSetup` (2 auth entries: `github.com` Basic with literal username `"x-access-token"`, `*.github.com`+`*.githubusercontent.com` Bearer), `GhEnterpriseSetup` (`gh-enterprise`, namespace `ghes`: 1 Basic entry on the configured `${host}`, placeholder `GH_ENTERPRISE_TOKEN`; the build scopes Git's helper and gh's `hosts.yml` to the host the proxy resolved for the account, never the raw value, design/accounts.md "A GitHub Enterprise Server is a namespace of its own"), `BobSetup` (1 auth entry for `bob.ibm.com` and regional domains, Header type), `CodexSetup` (1 auth entry: `api.openai.com` Bearer), and `CopilotSetup` (1 auth entry: `*.githubcopilot.com`+`api.individual.githubcopilot.com`+`api.business.githubcopilot.com`+`api.enterprise.githubcopilot.com` Bearer -- the last three are exact domains, not folded into the `*.githubcopilot.com` wildcard, because TLS wildcard certs only match one label and each has two ahead of `githubcopilot.com`; its `token` config entry points at `github.token`, not its own namespace, so it reuses the `gh` tool's PAT instead of prompting separately -- installed independently of `gh` via `npm install -g @github/copilot` since newer `gh` versions ship a `copilot` built-in that only offers an interactive-only downloader).
`type: anthropic` means the domain is handled by MitmProxy's hardcoded Anthropic auth logic (three-way routing: Vertex, OAuth, API key) -- the generic tool proxy injection path does not apply.
Anthropic entries use relaxed resolution (at least one credential present, matching `ClaudeConfig.hasAuth()` semantics) and are excluded from MitmProxy's domain maps; a change to their credentials is still config drift, since it changes `config.yaml`.
A `ProxyDef` also declares `placeholders:` (`PlaceholderDef`: `env`, `prefix`), the variables its credential's placeholder travels in, which every start fills with a proof token (`ToolSetup.placeholders()`, `ProofToken`; see `proxy.md`).
A tool that exports a static credential placeholder declares it there -- `ProofTokenTest` fails for a built-in that does not.
A YAML tool's placeholder must name a variable its own `env:` entries set, to a value starting with its prefix and `placeholder` (`ToolDefValidator` errors; `YamlToolSetup.placeholders()` drops the former, and a start never replaces another value).
`ToolDefValidator.embeddedTokens` checks exactly a tool's declared placeholders, and guesses from names only for a tool that declares none.
`ToolDefLoader` refuses a tool whose credential namespace (`config-namespace`, or one a `config-path` borrows) is not an identifier (`ToolDefValidator.invalidNamespace`, #1266): it records it with the parse failures, so `isx build` refuses, and skips it among a template's stored definitions.
It refuses a tool whose `name:` is not an identifier by the same rule the same way (`ToolDefValidator.invalidName`, #1778), first among the refusals, and a stored definition whose name or key is not one.
It refuses a tool with a bare key under `parameters:` or `proxy.configuration:` the same way (`ToolDefValidator.bareKeys`, #1475): `validateDef` reports every refusal, except that a refused name is the only error it reports, since every later message names the tool (`anInvalidNameIsTheOnlyErrorReported`); `refusal` names an invalid name first and a bare key next, every refusal check tolerates a bare (null) entry, and the checks that read those entries are skipped while a bare key is present.
`ToolProxyResolver` (in `common`) handles configuration resolution.
Its `fingerprint(List<ResolvedToolProxy>)` (a SHA-256 of the resolved proxy config) is used only by tests -- nothing in production compares it, so it does not drive restarts.
`findUnresolved()` returns configuration entries that could not be resolved (excluding `type: anthropic`); `ProxyMain` displays a warning for these at startup.
`missingSecrets()` is the account-aware counterpart for one instance, used by `CredentialCheck` at branch time.
Judged as `resolve()` judges it, a tool is missing credentials only when none of its auth entries would be served for the selection, and the unresolved keys those entries reference are reported.
Config drift detection uses file stamps: `MitmProxy.hasConfigChangedSinceLoad()` compares a fresh `ConfigFingerprint` (mtime and size of `config.yaml` and each tool definition in `tools/` and in every search path's `tools/`, #890) against the one `ConfigFingerprint.load()` took before reading the config, avoiding re-parsing on every `/health` poll.
Read the proxy's config through `ConfigFingerprint.load()`, never `SpawnConfig.load()` alone.
`ToolProxyResolver.proxyToolSetups(config)` reads tools from that config's search paths, never a second `config.yaml` read, and `ConfigWatcher` watches the same tool directories.
Drift means "differs", never "newer than the load time" (#818; see design/proxy.md).
`ProxyHealthCheck.checkDrift()` consolidates version and config drift checks; `warnIfDrifted()` auto-restarts the proxy service when drift is detected.
It restarts through `ProxyService.reinstallIfChanged(incus, info)`, which rewrites stale service files first and reuses the already-fetched info.
The exception: `DriftRestartRecord` shows that the service was already restarted onto this installed `isx-proxy` for this CLI build.
The version drift then cannot be cleared by a restart, so it only warns (#798).
The record is written wherever the service is known to start onto the binary its files exec: `reinstallIfChanged()`, `upgradeIfNeeded()`, and `install()` of a stopped service.
Never execute the installed proxy to learn its build: pre-v0.3.2 releases ignore `--version` and start a second proxy.
`ProxyHealthCheck.assessDrift()` returns a `DriftReport(drifts, futileReason)`, which is the single decision for every consumer: `warnIfDrifted`, `reinstallIfChanged()`'s gate, `isx doctor`, `isx proxy status` and `isx proxy install`.
Add new drift consumers through it rather than calling `checkDrift()` alone.
`MitmProxy.buildRouting()` (called when a `ConfigState` is built) warns on domain collisions between tools (first tool wins); `ToolDefValidator` warns when tool proxy domains shadow built-in intercepted domains.

**Dynamic credential menu**: `isx init` builds its credential menu dynamically from tool setups (via `ToolDefLoader.allToolSetups()`).
Tools with proxy configuration are discovered, filtered by `ToolSetup.hasOwnCredentials()` (default `true`; a tool overrides it to `false` when its `proxy()` configuration borrows another tool's credential rather than declaring its own — `CopilotSetup` does this since its `token` entry points at `github.token` -- so it doesn't get a redundant "configure X" entry that silently edits a different tool's secret), and sorted (known tools first: claude, gh, bob, codex; then alphabetically).
Each entry, asked through `Prompts.chooseSeveral`, shows the tool's title with what follows the dash of `ToolSetup.description()` on a line under it, and a `(set up already)` tag.
Known tools dispatch to specialized setup methods (`setupClaudeAuth`, `setupGitHubAuth`); all other tools (including Bob and Codex) use `setupGenericToolCredentials()` which iterates `proxy.getConfiguration()` directly, respects `ConfigEntry.isSecret()` and `ConfigEntry.isConfirm()`, and saves via `SpawnConfig.setConfigByPath()` using the entry's `config-path`.

**Important**: Built-in YAML files are listed in a hardcoded `BUILTIN_FILES` constant (not classpath scanning) because GraalVM native image makes classpath directory listing unreliable.
When adding a built-in image or tool, you must update the corresponding `BUILTIN_FILES` list.

# Environment Variable System

`EnvEntry` (`config/EnvEntry.java`) models a declarative env var with four strategies: `SET`, `SET_IF_UNSET`, `PREPEND`, `APPEND`.
YAML is parsed by a custom `EnvEntryListConverter` that accepts only structured maps and rejects shell strings (`- export FOO=bar`) with the structured equivalent in the error.
There is no raw/verbatim entry: built-in code declares env vars through the same factories, so everything is conflict-checked.
For a value the shell must expand at login (`$HOME` in `ClaudeSetup`'s PATH prepend, `$HOSTNAME` for `ISX_CONTAINER` in `GuestProvisioning.writeEnvFile()`), call `.expandingAtLogin()` -- code-only (no setter, not parsed from YAML).
`$HOSTNAME` is the instance name because Incus sets a container's and isx sets a VM's, in every exec that delivers a boot's secret (`lifecycle/GuestHostname`, #2334); a new such exec runs `GuestHostname.afterSecret`, which appends it to `InstanceSecret.GUEST_SCRIPT`.
Only plain `$NAME`/`${NAME}` references stay live.
Any other `$`, quotes, backslashes and backticks are still escaped.
Both `ToolDef.env` and `ImageDef.env` use this model.

A tool's credential placeholder (an env value the proxy will check, #1108) must be read by the tool when it runs.
`ToolDefLoader` warns, through `ToolDefValidator.embeddedTokens`, when a tool with a `proxy:` entry copies the value of one of its own env entries into a `files:` entry or a build step, counting the tool's declared `placeholders:` (#1106) or, for a tool that declares none, an entry named as a credential (`SecretRedactor.looksSecret`) whose value is no path, URL or phrase, so those are not taken for tokens.
The loader is the check's only caller, so each finding is reported once per load.
Built-in Java tools whose CLI reads a file instead write an `/etc/profile.d/isx-zz-*` login script that rewrites it from the variable (see `.claude/rules/proxy.md`).

`EnvResolver` (`config/EnvResolver.java`) collects sourced entries from the template parent chain and all tools, validates consistency (set+set with different values -> `EnvConflictException` naming both sources), and generates the shell script for `/etc/profile.d/isx-env.sh`.

`GuestProvisioning.writeEnvFile()` orchestrates collection: built-in entries (`ISX_CONTAINER`, `ISX_TEMPLATE`) -> template chain env -> tool `envEntries()`.
Called after `runToolSetup()` in both `buildFromScratch` and `buildFromParent`.
`writeAgentContext()` runs later in both paths, after all layer work (see `.claude/rules/build.md`); note that env vars are deliberately *not* repeated in the agent context file, precisely because this one already puts them in every login shell.
`GuestProvisioning.TrustBinding.bindTrustStores()` runs after `writeEnvFile()` and installs `/usr/local/bin/isx-trust` (resource `isx-trust`), writes `/etc/environment.d/00-isx-trust.conf` and `/etc/systemd/system.conf.d/00-isx-trust.conf` (`DefaultEnvironment=`, for system services, #2748), installs and enables the `isx-trust-system.path`/`isx-trust-home.path` units, then runs the helper on `TRUST_SYSTEM_DIRS` (root) and `TRUST_HOME_DIRS` (`agentuser`): any JDK `cacerts` there becomes a symlink to the system store (`/etc/pki/ca-trust/extracted/java/cacerts`, not the `/etc/pki/java/cacerts` compat link), and any certifi `cacert.pem` one to the system bundle, so non-Fedora JDKs (GraalVM, labsjdk, SDKMAN's, etc.) trust the MITM CA without `JAVA_TOOL_OPTIONS` (#464).
A prime that fails with an untrusted-certificate symptom (`GuestProvisioning.untrustedCertificate`) gets `runTrustHelper` and one more run of that command (in a list, the commands before it do not run again), in a build and `isx update-all --prime` alike (`RepoCloner.runPrime`, #1746): a runtime the prime downloads and uses at once beats the path units.
The path units watch the same two tables, so a new landing directory is one line there; each costs one inotify instance per running instance (`IncusDiagnostics.INOTIFY_INSTANCES_PER_CONTAINER`).
`TRUST_ENV` is the table of convention variables (`SSL_CERT_FILE`, `REQUESTS_CA_BUNDLE`, `NODE_EXTRA_CA_CERTS`, ...) that `writeEnvFile()` exports `setIfUnset`; add a runtime by adding a line, and list the deviation in `docs/FEDORA.md`, "What differs from a stock Fedora install".

# Host integrations

A tool may have a host half: what isx does on the host for an instance whose build installed it (#1720), such as the `herdr` tool adding each instance to the host's herdr and `hc` as an SSH machine.
It is a `HostIntegration` (`common/lifecycle`), built-in Java only and listed in `HostIntegration.BUILT_IN`, never declared by a definition: a tool a cloned repository ships must not make isx run host commands.
An instance whose build used a project-local definition, or whose lineage is untrusted, gets none (`HostIntegration.trusted`), since a project-local tool may share a built-in's name.
`started` runs once a branch's SSH entry is written (`BranchFlow`), since herdr reads it, and in `InstancePrep.readyForUse`, so every start for use reaches it; `done(name)` is asked first and must cost nothing once done.
It runs on a thread of its own, beside the shell (`HostIntegration.startedAllInBackground`, #3376), and reports into a held output, so it must never draw on the terminal or ask a question.
Its caller finishes the `HostIntegration.Pending` on every path, and a branch starts it only after its last step that can fail, so a failed branch's cleanup never races it: `BranchFlow.create` and `readyForUse` do, and the callers that open a shell (`createHoldingIntegrations`, `readyForShell`, `prepareShellWithMetadata`) do after it.
herdr's is a host-side record per instance name (`Environment.herdrMachinesDir()`): the machine id isx added with its target on a second line, `-` when it added none (an untrusted build, a second failed add), or `retry`, written before the add and kept when it failed or never answered, so the next start or a destroy looks for the machine it may have left (#3458) and a start then tries once more (Sanne's decision), or `full` when herdr's list had no room, which is warned about once and tried on every start; nothing else is retried or said again on every start.
The target is `SshKeyManager.startAlias(name)` (`<name>.start.isx`), whose Host block runs `isx ssh-proxy --start`, so herdr reconnecting starts a stopped instance (#2038); an id with no target is a machine an older isx added for the bare name, which the next start replaces once.
`HostCommands.SYSTEM` sets `SshKeyManager.NO_START_ENV` for every command it runs, so the ssh of herdr's add, made from a start, never starts the instance again; `RuntimeSetup.ensureSshHostEntry` rewrites the alias whenever it is not current while an integration `usesStartAlias`, whether or not the instance's own block was.
herdr is asked only when `ssh <name>` reaches the instance through isx's SSH config (`SshKeyManager.hasHostEntry` for its static address, `hasSshConfigInclude`, and `hasHostKeys`, since herdr forces `StrictHostKeyChecking=yes`, #1863); until then nothing is recorded.
`destroyed` removes only the recorded id, so a machine the user added for a real host of the same name survives, and a destroy with no record runs nothing; without herdr on the PATH the machine id moves to `.orphaned/<id>` beside the records (no instance name starts with a dot) and a warning says how to remove it; a later destroy or start with herdr removes those machines, and a new instance of the name is added as any other.
`destroyed` runs from `InstanceLifecycle.removeHostIntegration` on every delete, a TUI rename's old name included.
`HostIntegration.removeDeleted` runs `destroyed` for every name in `records()` that Incus no longer has, after a destroy and when herdr's list first turns out full (design/mcp.md "Entries of deleted instances").
A new integration names its directory in `records()` and gets that cleanup, never one of its own, so its `destroyed` must be safe for an instance deleted long ago and must go through `IntegrationRecord.removing`, and its adds must hold `.lock` in that directory.
Its `removal` answers `NO_ANSWER` only when the tool did not answer, which ends the sweep, and `REFUSED` when it would not remove this one entry, which does not.
A new destroy path ends with `HostIntegration.removeDeletedAll`, given only the names it deleted; never run the sweep on a start that has nothing to add.
`stopping` runs before every stop isx makes, under its mark (`HostIntegration.stoppingAll`, or `stopAll` around a bare stop: `StopCommand`, the TUI's `stopInBackground` and its stop before a rename, `IncusInstanceBackend.stop` and `stopIfHeldBy`), and `stopFailed` after one that failed while the instance still runs (#2041).
herdr's disables the recorded machine and adds `disabled` as the record's third line, so herdr does not reconnect and start the instance again; `done` is then false, and the next start's `started` enables it once and drops the line.
A new stop path calls the same hook, and its cost with nothing to do is one read of the record.
hc's (`HcIntegration`, records in `Environment.hcMachinesDir()`) is the same tool's second host half, for herdr's core, `hc`, which the herdr desktop app runs on; it runs alone when the host has only `hc`, and beside herdr's when it has both, each with its own records and machine ids.
Never point its machine at the start alias, since hc reconnects by itself and would start every stopped instance again; it has no `stopping`.
Treat a machine as isx's only with the recorded id and the instance's name as its target, since a copy shares the core's id, and reset a copy's core only when its id is one isx recorded for another instance.
The mechanism is design/mcp.md "herdr's core, hc".
Rex's (`RexIntegration`, #2647, records in `Environment.rexHostsDir()`) runs `rex hosts add <name> ssh://<name>` and records the id `rex hosts list --json` gives it, `-` or `retry`.
Its endpoint is the instance's own Host block, never the start alias, since Rex cannot be told to leave a stopped instance alone, so it has no `stopping`.
It runs `rex` only once `rex version` names Superlogical's Rex (`rex <version>` and an `api: revision` line), since Debian's and CPAN's `rex` is a Perl tool that loads `./Rexfile` as code, and always in `.cwd` under the records directory (`HostCommands.run(timeout, command, directory)`), never isx's own working directory.
A label the user already has is recorded `-` and never touched, a destroy removes the host listed under the recorded id by its label, and a destroy without a `rex` isx finds keeps the id in `.orphaned/<uuid>` as herdr's does.
Find `rex` once per operation through `RexIntegration.find`, never `onPath` alone, and pass what it found to every command: on a Mac it is often only inside the Rex app, and one installed meanwhile was never checked (design/mcp.md "Rex: the same host half, with no start on connect").
`registered(name)` reads the same host state, never a command or Incus, and the TUI's instance details (F3) list the tools that answer yes (`HostIntegration.registeredWith`), read once when they open.
Host programs go through `HostCommands` (`HostPath.isOnPath`, and a run bounded in time, its output read included, so a daemon it leaves holding the pipe cannot hold isx), which tests replace.
A run past its time reports the last line the command printed before the kill, never what the kill made it print, such as macOS sh's `Killed: 9` (#2070).

