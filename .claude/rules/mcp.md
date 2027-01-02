---
paths:
  - cli/src/main/java/dev/incusspawn/mcp/**
  - cli/src/test/java/dev/incusspawn/mcp/**
  - cli/src/main/java/dev/incusspawn/command/McpCommand.java
  - common/src/main/java/dev/incusspawn/lifecycle/BranchFlow.java
  - common/src/main/java/dev/incusspawn/config/McpConfig.java
  - proxy/src/main/java/dev/incusspawn/proxy/McpBridge.java
  - common/src/main/java/dev/incusspawn/proxy/McpClient*.java
  - cli/src/main/java/dev/incusspawn/command/McpClientGrant.java
  - cli/src/main/java/dev/incusspawn/command/Workshop*.java
  - cli/src/main/java/dev/incusspawn/workshop/**
  - cli/src/main/java/dev/incusspawn/tui/WorkshopModal.java
---

# MCP server (`isx mcp`)

`isx mcp` serves the Model Context Protocol over stdio so an agent on the host can use isx instances -- or, through the proxy, an agent in an instance branched with `--mcp-client`.
design/mcp.md "MCP server: delegating work to isx instances" has the rationale; these are the invariants.
Managed delegation supports Claude Code, Codex, Pi, opencode and Antigravity CLI (`antigravity`, the command `agy`) through the closed `DelegateAgent` registry.
`list_templates.delegate_agents` exposes installed agents, capabilities and permissions; explicit `delegate.agent` selects one, otherwise Claude wins when installed, then Codex, then Pi, then opencode, then Antigravity CLI.
`send_message` keeps the task's recorded agent, including after adoption and idempotent replay.
`send_message` and `delegate(instance=...)` re-check the instance's template with `TemplatePolicy.requireLineage` to select the agent, so follow-ups are refused once that template is unapproved, project-local or has no definition.
The [Codex worker design](../../docs/dev/MCP-CODEX-DELEGATION.md) describes the lifecycle and capability differences.
Codex runs through the bundled guest Node runner (`mcp/codex-runner.cjs`, included in native resources), which saves the thread ID while running and publishes outcome and report files before the exit record.
Task identity is `1 <agent>` in the `identity` file; absence means legacy Claude, while an unknown version or agent refuses continuation.
A Claude run saves `session_id` from its `init` event only once the session's transcript is under `${CLAUDE_CONFIG_DIR:-~/.claude}/projects/` (`TaskScripts.saveClaudeSession`), after Claude Code exits and again in `cancel`, whose sweep may kill the run script first.
A refused resume reports a made-up ID in its result, and a run cut off in its first moments has no transcript, so neither replaces the saved one.
A Claude task without one is not `resumable`, `send_message` refuses it with `wrong_state`, and a run script never passes `--resume ""` (#1866).
Claude Code deletes old transcripts (`cleanupPeriodDays`), so the status script reports `session_gone=1` for a saved Claude session whose transcript is gone (`TaskScripts.claudeTranscriptExists`, `Tasks.Status.sessionGone`).
Such a task is not `resumable` and `send_message` refuses it with `wrong_state`, from the status it already reads; the run script and the join guard check the transcript again before `--resume` (#1902).
The keyed creation stamp `mcp-delegate-agent` preserves selection before the first task exists and is cleared on copies like other MCP stamps.
Every agent runs with full access inside its instance and no turn limit (#1857): `DelegateAgent.permissionMode` is fixed per agent, never configured or a tool argument.
`delegate-max-turns`, `delegate-permission-mode(s)` and `codex.sandbox-mode(s)` in `mcp.yaml` are retired (`McpConfig.RETIRED`): they load, change nothing, and `retiredKeysNotice` names them at `isx mcp` start and in `isx init`; never refuse an agent for policy again.
A `max_turns` argument is refused as `invalid_argument` (`McpTool.Args.has`), not ignored, so a caller relying on it learns its runs are unlimited.
Codex's namespace is `openai`, its approval policy is always `never` and its sandbox `danger-full-access`; it does no paid model preflight.
`ask` requires Claude and is checked before the producer runs against the template's current definition; one without a definition is left to `AskScript`'s in-instance check; do not substitute a tool-enabled Codex as a summarizer.
The [Pi worker design](../../docs/dev/MCP-PI-DELEGATION.md) records how Pi differs.
Pi runs through `mcp/pi-runner.cjs`, which shares `mcp/runner-io.cjs` with the Codex runner (`WorkerRunners.of(agent)` concatenates them).
Run 1 chooses a random session UUID before Pi starts and every run passes `--session-id`; run 1 records the session header's `timestamp` as `session_started`, and a resume whose header differs is stopped, because `--session-id` silently creates a missing session.
Pi writes its session file only when the first user or assistant message is appended, so the runner publishes `session_id` at the record after that `message_end`; a Pi task without one is not `resumable`, and `send_message` refuses it.
`TaskScripts.piSessionCheck` refuses unless `<session_started with : and . as ->_<id>.jsonl` is still in the folder Pi itself uses for the task's recorded cwd (`TaskScripts.PI_PROJECT_SESSIONS`, Pi's `getDefaultSessionDirPath`, or `PI_CODING_AGENT_SESSION_DIR`), as `pi --session-id` would open a new session and write the message into it.
It runs before a join, before a Pi resume in the run script, and in `send_message` (`piSessionStatus`, one exec), which refuses with `wrong_state` and writes nothing.
Pi has no sandbox: it always runs with every tool (`permission_mode: full-access`).
Pi does no model preflight; its namespace is left empty, since only Claude's preflight reads one.
`list_templates` reports Pi's model as `<provider>/<model>` too: `pi-runner.cjs` passes no `--provider`, and Pi then looks for a bare or slashed ID under every provider.
Every `DelegateAgent.probe` reads a CLI's `--help` through `2>&1`: opencode prints it on stderr, and a probe reading stdout alone refused every delegate (`DelegateAgentProbeTest` runs each probe against stand-ins printing on either stream).
The [opencode worker design](../../docs/dev/MCP-OPENCODE-DELEGATION.md) records how opencode differs.
opencode runs through `mcp/opencode-runner.cjs`: `opencode run --format json --auto`, the prompt on stdin, the brief opening run 1's prompt as for Codex, `--session <id>` on a resume.
opencode names its session; the runner saves the `sessionID` of the first event, and `recover`s it from `events-1.jsonl` like Codex's thread ID (`DelegateAgent.recoversSession`).
opencode refuses a missing `--session` (exit 1, no session made), so it needs no session check; a resume whose events name another session is stopped.
A bare `model` gets the provider of `opencode.json`'s `model`, since opencode takes `provider/model`; without one there it fails, asking for that form.
`list_templates` reports opencode's model as `<provider>/<model>` (`IncusInstanceBackend.delegateModel`), since an ID holding a `/` reaches the runner as `provider/model` and a gateway's `zai-org/glm-5-3` would otherwise lose its provider.
The [Antigravity CLI worker design](../../docs/dev/MCP-ANTIGRAVITY-DELEGATION.md) records how agy differs.
agy runs through `mcp/antigravity-runner.cjs`: `agy -p= --input-format stream-json --output-format stream-json --dangerously-skip-permissions`, the prompt on stdin as one `{"event":"user","message":{...}}` line (an argument is capped at 128 KiB), the brief opening run 1's prompt, `--conversation <id>` on a resume.
agy names its conversation in its `init` event, which the runner saves and `recover`s like opencode's session.
`agy --conversation` with an ID it cannot find only warns and opens a new conversation, and prints `init` only after reading the prompt, so the runner and the join guard (`TaskScripts.antigravityConversationExists`) first check `~/.gemini/antigravity-cli/conversations/<id>.db`, and a resume whose `init` names another conversation is stopped.
The `result` event's `usage` and `num_turns` count the whole conversation, so the runner sums the run's own `agent_response` steps; the report is the result's `response`.
The `antigravity` tool installs `nodejs` for the runner alone; a coordinator's agy is not registered with `mcp.isx` (agy expands nothing in `mcp_config.json`).
`instance_activity.model_usage_providers` declares the proxy's Anthropic-only model counters; OpenAI traffic remains in the domain counters.

**No Quarkus extensions for it.**
The protocol is hand-rolled (`JsonRpc`, `McpServer`, `StdioTransport`) because the Quarkus MCP extension, even initialized on demand, added ~1.7 ms (+55%) to every isx command's startup.
Anything new here must not add runtime-init work to other commands: measure native `hyperfine 'isx --help'` against main if in doubt.
Messages are jjq `JqValue` trees, read with `Jjq.parseForeign` (a lone surrogate escape reads as U+FFFD; anything else malformed is a `-32700` parse error saying what and where); no `@RegisterForReflection` DTOs.

**Stdout is the protocol channel.**
`StdioGuard.install()` runs first: the transport owns fd 0/1, `System.out` goes to stderr, `System.in` is empty, `Headless.enable()` turns off `TerminalProgress` animation and makes `Prompts.terminal()` return null.
What the session logs for its client's log goes through `McpLog.log`, the one gate for it as `ProxyLog` is the proxy's (#1703).
A message with its details is one block on stderr, written with one `println`, so another log line or another `System.err` write cannot land inside a stack trace; only its first line starts `isx mcp: `.
Code reachable from a tool must never read the console, call `InitCommand.requireInit()` or anything else that prompts or `System.exit`s -- turn the condition into a `ToolError` saying what to ask the user.
A `ToolError` is an `isError` result for the model; JSON-RPC errors are for protocol faults only.

**Trust model.**
Definitions come from `ImageDef.loadTrusted()` only -- `isx mcp` runs in the agent's repository, whose `.incus-spawn/` must not even override a parent of an approved template -- and are passed to `BranchFlow.preflight`.
Templates: listed in `templates` in `mcp.yaml`, not built from a project-local definition (`BuildSource.usedProjectLocal()`), `TYPE_BASE`, built (`TemplatePolicy`); config re-read on every call.
`mcp.yaml` is written only by `McpConfig.changeTemplates`, which applies a change to the file as it is now under a lock; never add a way to save a loaded `McpConfig`, which would undo an edit made since (#3769).
Policy: `McpMain.policy()` reads the host user's `~/.config/incus-spawn/mcp.yaml` (`McpConfig.load()`) on every call; missing or empty approves nothing, and `McpConfig.Invalid` (unreadable, malformed, unknown key, bad value) is a `refused` error, never a fallback to an earlier policy, to defaults or to the unread `mcp:` section of `config.yaml`, whose presence with no `mcp.yaml`, or a `config.yaml` that does not parse, is itself `Invalid` (#1331).
Instances: created only through `BranchFlow` with `Request.defaults()` -- never expose accounts, GUI, KVM, inbox or resources as tool arguments.
See [network isolation](../../design/mcp.md#mcp-server-delegating-work-to-isx-instances) for the network mode contract.
Forks (`create_instance(from_instance)`, #1013): the source must be held and stopped, its lineage passes `TemplatePolicy.requireLineage` (listed, trusted, not project-local; need not be built), and it goes through `BranchFlow` with the source instance as `source`.
The fork's task records are cleared (`TaskScripts.clear()`) or the fork is removed.
An instance's template is `McpSession.templateOf()` -- `PROFILE`, falling back to `PARENT`, which for a fork names its source.
Every tool naming an instance calls `McpSession.requireOwned()` (registry *and* the `mcp-session` stamp from Incus) once, at the tool boundary, and passes what it checked down -- `requireRunning()` for one that runs something in it, which refuses a stopped instance by naming `start_instance` (and any other non-running state by sending the agent to the user, since `start_instance` starts only a stopped one).
`requireRunning()` also gives the box its instance secret if its boot lacks it (`InstanceBackend.giveSecretIfMissing`, #1975), as does `start_instance` on a running one: a box Incus restored after a host reboot has an empty `/run/isx`, and its agent's calls would get a 401.
`wait_any` takes its ids with `Tasks.requireHeld()`, since waiting copes with an instance it cannot ask.
`metadata()` and `mcpInstances()` carry the Incus status as `InstanceBackend.STATUS` from the same read (and `LAST_USED_AT` and `TYPE`, for the secret check); every task goes through `Tasks.require()`.
The only ways into the registry besides creating are `McpSession.resume()` (an instance session taking back what its own stamp names, below) and `McpSession.adopt()`: same `mcp-owner`, not kept, not busy, template still approved, holder dead (or released it, `Orphans.releasedByHolder`) unless `force`, and the stamp read back after writing it.
`McpNoWritePathTest` forbids config/definition writes, builds, account changes, host processes and host file writes (except the audit log, and the event log's task lines through `EventLogAppender` from `TaskRunLog` alone) in the package -- a change that needs one of those changes the trust model and should have to edit that test.
The one deliberate exception is `HostToolRunner.java`, which may use `ProcessBuilder` to run user-defined commands from `host-tools:` in `mcp.yaml`.
The agent has no influence on the command string: it can only trigger a tool, never pass arguments to it.
When `min-interval` is positive (default 10s), concurrent invocations and calls that come too soon are refused.
When `min-interval` is 0, concurrent calls block until the running one finishes.
A tool name that conflicts with a built-in refuses the config.

**Every result is structured too (#1010).**
Each `McpTool` declares an `outputSchema` (built in `OutputSchemas`, closed objects, shared field names: `instance`, `template`, `task_id`, `state`, `exit_code`, `run`; a task `state` only from `TASK_STATES` and only where it is known (`list_instances` gives `Tasks.Task.state`, as last seen, after the same probe of running tasks `wait_any` makes: `unknown` when nothing read how it ended, e.g. after a `cancel`), `already` for a no-op lifecycle call, no placeholder values), and every successful result is `ToolResult.text(text, structured)` or `ToolResult.json(structured[, note])`; the text for the model stays prose.
A failure is a `ToolError` whose thrower names its `ToolError.Code` (no default constructor; `Args` errors are `invalid_argument`, an escaping `IncusException` is `unavailable`, another isx operation holding the instance is `busy`, a `BranchFlow.preflight` refusal in `create_instance` is `refused` because the user must act, as are `start_instance`'s preparation refusals (`InstancePrep.Refused`: no parent template recorded, the proxy not ready) and a proxy older than `/activity` in `instance_activity` (`ProxyActivity.Outdated`); an instance gone before `start_instance`'s preparation is `not_found`; only `unavailable` and `busy` may succeed on a retry as is) and becomes an `isError` result with **no `structuredContent`** and the code in `_meta["dev.incusspawn/error"]`.
The 1.x TypeScript SDKs validate `structuredContent` even on errors, and Claude Code ships them.
A schema change must update the golden `cli/src/test/resources/mcp/output-schemas.json` (`McpOutputSchemaTest`, `-Dmcp.output-schemas.update=true`); `StructuredResults` (test) checks every result `McpToolsTest`/`DelegationToolsTest` produce against its schema with networknt's 2020-12 validator, and `everyToolReturnsStructuredContentMatchingItsSchema` must reach every tool, so a new tool needs a step there.

**Nothing an agent sends reaches a shell unquoted.**
`ExecScript.quote()` for values, environment names validated, task run scripts sent as base64, instructions and prompts on stdin.
`ExecScript` (`common` `incus/`, shared with `isx exec`) refuses with its own `ExecScript.Refused`, which `McpTools.exec` turns into `invalid_argument`; any other `IllegalArgumentException` is isx's bug, not the client's mistake.
Test hostile input in a real bash (`ExecScriptTest`, `TaskScriptsTest` run the generated scripts locally, the latter with stubs for `sudo`/`systemd-run`/`systemctl`/`su`/`claude`).

**Lifecycles.**
Session id is `<pid>-<start>` (`SessionId`; on Linux `/proc` starttime ticks, see design/mcp.md), or `instance:<name>:<grant>` for a coordinator instance (below), read only for liveness: an instance belongs to its `mcp-owner`.
Names are reserved before the copy, as `mcp-<template>-<hint>-<suffix>` (`McpSession.reserve`): `create_instance` and `delegate(template)` take the same `name_hint`, validated there; a delegate without one is `task`, a create without one has no hint (#1242).
`max-instances` counts the user's instances across sessions (`Orphans.othersOf`), and `max-concurrent-tasks` the user's busy tasks: this session's registry plus `TaskScripts.busy()` asked of each running instance another session holds or orphaned, or kept by a live one (`McpSession.taskInstancesElsewhere`; `InstanceBackend.running()` from the same listing), in parallel, nothing when there are none, recounted on every reservation, each task id once, named per instance in the refusal.
An instance failing counts zero, and one silent past `Tasks.elsewhereTimeout`, or slower than half of it, is not asked for `elsewhereCooldown` and counts zero meanwhile (never a frozen earlier answer).
Every `TaskScripts` read of a task file the host waits on goes through `ifFile` (`readFile` for `cat`; `ifFile(f, "read -r k")` on the poll path, which avoids a subshell), which opens it read-write -- never waiting on a FIFO, not even one swapped in after the path was checked (#1035, #1080) -- and reads only if `/dev/fd/3` is a regular file.
Never `[ -f F ] && cat F`.
Every write the host waits on (`launch`, `cancel`, `recordExit`, `exec`'s pid file) goes through `writeAside`: into a `mktemp` file, then `mv -fT` over the target, which never opens it and fails on a directory (#1074).
The steps are joined by `&&` and a failure removes the temp file, so a failed write (a full disk) puts nothing in place -- an empty `exit-<n>` would read as finished with no code -- and `launch`, under `set -e`, adds `|| exit 1`, since `set -e` ignores a failing `&&` list.
`exec` writes its pid file in a subshell, so `writeAside`'s `w` never replaces a variable the command was given.
`diff()` reads `base.txt` and the index it copies the same way, and runs under the guest's `timeout` (`DIFF_LIMIT_SECONDS`), since git opens repository files no script can check; a diff past it exits non-zero, which `Tasks.run` makes `unavailable` (#1105).
`ExecScript.kill` reads the pid file through `readFile`.
A kill that finds no pid file yet leaves a `<id>.killed` directory (never a file, which a FIFO there could hold open) and the script checks for it after writing its pid file, so an interrupt before the login profile finishes still stops the run (#2467).
`exec` resolves the run directory into the outer shell's `$1` and passes it on as the inner shell's `$0` before the caller's `env` is exported; a variable would be replaceable by an export, a positional parameter is not (#2471).
The probe is `InstanceBackend.probe` (agentuser's uid, no login shell, bounded: see incus.md), never more than one per instance (`Tasks.probing`, which drops a probe before completing it, so a count started once another answered asks afresh, #1223), and `Orphans.probe` uses it too (no answer = in use).
Guest output is read with `TaskScripts.taskIds()`, which ignores anything that is not a task line.
Ending a session never destroys: `release()` (end of input, shutdown hook) stamps `mcp-orphaned`.
`Orphans.sweep` at the next session start stamps orphans nobody stamped and destroys those past `orphan-grace-hours` in `mcp.yaml`, skipping kept, busy, just-adopted and in-use ones (a stopped one is never in use and is not probed, and `destroyIfHeldBy(..., onlyIfStopped)` re-checks under its mark that it is still stopped) (`Orphans.probe`: `Presence` -- a pts process; an unmanaged agent with no terminal holds its conversation but is no person -- or an agent task `TaskScripts.unfinished()` finds running or cannot ask systemd about (not background commands, which may never end; a run a restart cut off reads as over); the sweep destroys through `InstanceBackend.destroyIfHeldBy()` (`InstanceDestroyer.deleteHeldIf`: mark `pending-op`, then re-read the holder) and `adopt()` reads `pending-op` after its stamp and waits for a mark to resolve (`settled`), so the two never both proceed; `mcp-orphaned` is `<time> <session>` and counts only for that holder (`Orphans.orphanedSince`); unreachable counts as in use).
A running orphan past grace kept only for an unfinished delegate (`Orphans.Use`: not attended) is stopped as dormant (#1028) once `Orphans.quiet` finds no task-file write (`TaskScripts.agentIdle()`, in the same probe) and CPU growth under `QUIET_CPU_SHARE` between samples at least `MIN_SAMPLE_GAP` apart (`InstanceBackend.cpuUsage`, sample in `mcp-cpu-sample`; a sweep closer to the last sample neither compares nor records, so the probes' own CPU is not held against a tiny allowance) for `dormant-after-hours` in `mcp.yaml`, through `stopIfHeldBy` (mark, re-read the holder, stamp `mcp-dormant` *before* the stop, and take it back if the stop fails and the instance still runs).
A stopped orphan with a `mcp-dormant` naming its holder (`Orphans.dormantSince`) waits `dormant-grace-hours` in `mcp.yaml` instead of being destroyed at once.
`adopt()` clears `mcp-cpu-sample` and is refused `busy` (holding it) if the sweep's `stopping` mark outlasts `settled`.
`adopt_instance` then calls `McpSession.wakeIfDormant()` on every adoption, a repeat included, which starts a held instance found stopped with any `mcp-dormant` (progress and audit line) and clears the stamp only after, so the retry `unavailable`/`busy` promise is the same call.
A keyed replay wakes a dormant instance too (design/mcp.md "MCP server: delegating work to isx instances"); never let it, a keyed `delegate` on an instance or a keyed `exec(background)` skip reading the tasks of an instance in `Tasks.unread` (`McpTools.readUnreadTasks`), or the repeated call starts a second task.
`start_instance` and `stop_instance` clear a leftover `mcp-dormant` (`McpTools.notDormant`), so an instance its holder started or stopped on purpose is never woken by a later adoption.
Task ids carry a random per-session tag (they outlive the session); `Tasks.adopt()` rebuilds them from `TaskScripts.list()`.
A task is `attached` when `Presence` finds an agent of its own kind resuming its `session_id`, or working in its recorded physical `cwd` without resuming another session by its ID (`Presence.sessionShaped`: a UUID for Claude, Codex and agy, `ses_...` for opencode; a picker search term is not one); `send_message` refuses then.
It leaves `attached` only on an event, never after an idle time (#1995): the holder exits, or `reclaim_task` / `isx shell --task --take` ends it.
`Reclaim` is one guest exec: it refuses while a run is going, records who in the task's `reclaimed`, sends SIGHUP and nothing harder, and waits for the holder and then the lock.
`task_status` reports `attached_tty` and `attached_last_input_at` (the holder's pty atime, the probe's `input` lines) as facts that never change the state.
`isx shell <instance> --task [<id>]`, the TUI's Shift+F2 and `task_status.join_command` go through `TaskJoin`, whose guest command (`TaskScripts.joinGuard`, `cd <cwd>`, then `flock -n -o -E 213 "$D" claude --resume <id>`, `codex resume <id>`, `pi --session-id <id>`, `opencode --session <id>` or `agy --conversation <id>`, with no `exec`, so the shell can report a lock it did not get) starts the agent `Presence` matches; `TaskScriptsTest` runs it against the probe, so change both together.
`TaskJoin` reads the task directories in one exec (`TaskScripts.joinable()`) without a session, never guesses among several, and refuses a task whose run is not over or that a person is already in (the same exec runs the `Presence` probe).
The guest command checks both again just before it starts the agent (`TaskScripts.joinGuard`), and exits on a refusal, leaving the reason for the host under a nonce (`joinRefusal`), so `isx shell --task` exits 1.
Every run and every joined agent starts under `TaskScripts.CONVERSATION_LOCK` (`flock -n -o` on the task directory), so a run and a person who joined through `isx shell --task` (or Shift+F2) never both hold one conversation; one who resumes by hand takes no lock and has only the `attached` check; a run that finds it taken exits 213 (`CONVERSATION_TAKEN`), and one without flock in the guest exits 127 saying so.
Codex resume parsing skips options and their values before reading the positional session ID, even when the person launches from another directory.
Pi overwrites its command line with its title, so `Presence` finds a person's Pi by name and working directory only; that is enough, as Pi's sessions belong to their directory.
A person's opencode is found by its directory and its `--session`/`-s` argument, and a person's agy by its directory and its `--conversation` (one dash or two, the value apart or after `=`).
A delegate's `model` and `effort` (`Tasks.Profile`) live on the task and in its directory, so later runs and adopting sessions keep them; a `max-turns` file an older isx left there is no longer read.
An `effort` must be one of `DelegateAgent.efforts()` for the task's agent; a Claude or opencode task given none takes the template's (`DelegateAgent.keepsEffortPerModel`, `McpTools.forAgent`), since both keep a template's effort per model (#2547).
`TaskScripts.list()` prints `<id> <kind> <run> <state> <model> <effort> <key> <cwd>`, which `Tasks.adopt` splits into eight fields.
That listing is the guest's word: `Tasks.adopt` drops a line whose run count is outside `1..Tasks.MAX_ADOPTED_RUNS` or whose id this session already tracks in another instance, and an adopted task's key matches only in its own instance (`Task.adopted`, `Tasks.keyed`).
A chosen model passes `ModelCheck` in the instance once the run's slot is reserved, before it launches (`Tasks.launch`'s `check`; under `timeout`; cached per template, the account `InstanceBackend.effectiveAccount` resolves the pin to now, and model; refusals not cached; only a `result`/`success` event with exit 0 passes, and a turn naming a model is checked even if it is the task's).
The permission mode is never a tool argument.
`ask` (`AskScript`) runs the producer and a tool-less `claude -p --model <summary-model>` in the instance, never on the host.
Exec has no default timeout; cancellation kills the command's `setsid` session.
Tasks are systemd units in the guest (`TaskScripts`), but `su -` inside the unit goes through PAM, which moves the run into a user session scope.
The unit's cgroup does not contain it, so anything that must find or stop a task's processes (`cancel`, `Presence`) goes by the `ISX_MCP_TASK` environment marker every run exports.
A run becomes `current` only once `systemd-run` succeeded, and a reservation is undone on any failure, building its script included.
Their state is the files under `~/.isx-mcp/tasks/<id>/`, named only through `TaskScripts.TASKS_DIR` and never `$HOME`, which a login profile may change (design/mcp.md "Tasks run as systemd units in the guest"), and unit state is read with `sudo -n systemctl` (an unprivileged session cannot reach the system bus in a container).
Poll with `TaskScripts.states()` (one cheap exec per instance), not `status()`, which carries the output tail.
An `unknown` answer (systemd not reachable) never changes a task's recorded state, and an instance that cannot be probed only loses its tasks once it is gone (`Tasks.forgetInstance`, also called by `destroy_instance`).
Only what the caller's agent asked to run goes through `InstanceBackend.execUnbounded`; a script of isx's own goes through `Tasks.run` or `Tasks.execControl` with a limit, and a read of task states through `Tasks.read` or a `TaskWait` (no login shell).
A script past its limit is never read as lost or as not started: check `Tasks.timedOut` wherever a failure would undo or conclude something (design/mcp.md "An instance that does not answer holds up its own tasks").
"gone" means a 404 (`InstanceBackend.metadata()` throws on any other failure).
A stale task must neither free a slot early nor block every later task.
A state is recorded with the run it was read of (`Tasks.markStates`), so a reading that arrives after the task's next run was launched is dropped.
What the guest answered becomes such a reading only through `Tasks.readingOf`, which says which run it is about, or that it says nothing (design/mcp.md "A late answer never describes a newer state").
A status read must exit 0 even before the run has written anything.
A run is finished when its `exit-<n>` file exists, so it is always written aside and renamed into place (`recordExit`), never seen empty.
A unit that is inactive with no exit file is `lost` -- except while `cancel` sweeps it.
`cancel` stamps `cancelling-<n>` with the time before stopping the unit and records 143 only after the kill sweep, and every state read calls such a run `running` while the stamp is under five minutes old and not in the future (`CANCELLING`; the stop alone may take systemd's 90 s).
Otherwise -- once the exit file has been looked at again, since a cancel records it before removing its stamp and may finish between the two checks -- it is a cancel that died midway and the run is lost after all.
The stamp is guest-writable data: only digits reach the arithmetic (bash evaluates an expression there).
`status()` and `states()` take their state from `RUN_STATE` too, so the rules exist once, in the guest.
`stop_instance` refuses while a task runs unless `force`, which `cancel`s them first (a stopped instance cannot be asked, so a task left `running` would hold its slot).
`start_instance` runs `InstancePrep.prepare()`, which throws `Refused` instead of printing, then `Tasks.adopt()`s the instance's task records (an instance adopted while stopped could not be read).
Destroys signal the proxy once per batch (`InstanceBackend.refreshProxy()`).

**Idempotency keys (#1011).**
`create_instance`, `delegate` and `exec(background)` take an optional `idempotency_key` (`McpSession.checkKey`: 1-64 of `A-Za-z0-9._:-`; anything read back goes through `keyOf`, never trusted).
A call whose key already made something returns it as the original result shape plus `replayed: true` (`OutputSchemas.REPLAYED`, never on `send_message`).
There is no ledger: an instance's key is `Metadata.MCP_IDEMPOTENCY_KEY`, written by the copy request through `McpSession.stamps(purpose, key)` -- a fork never carries its source's, as `BranchFlow.create` gives the copy request an empty value (which unsets) for every `mcp-*` key of the source the caller does not stamp -- and a task's is `~/.isx-mcp/tasks/<id>/key`, written by `TaskScripts.launch` on run 1 and listed by `TaskScripts.list()` before `cwd` as `=<key>` (`-` for none, which is a valid key itself).
Instance keys are matched among this host user's instances (`McpSession.keyed`, over the `Listing` that `reserve` then uses: a keyed create pays no extra request before the copy, and one listing after it); task keys only among this session's tasks (`Tasks.keyed`), so a guest-written key can only answer for a call naming its own instance.
Replay is decided before anything about the instance is compared with the call (`McpSession.replayable`): a copy carries its source's config, `PARENT` included, until `configureBranch`, so an instance still being made -- by this session (`busy`) or a live one (`not_held`, naming `adopt_instance`) -- is refused as such, never as a mismatch whose advice ('use a new key') would make a second one; kept -> `refused`; held here -> as is; an orphan, or one its holder released (`Orphans.releasedByHolder`) -> `adopt()` with all its checks, then `Tasks.adopt`, and a running instance whose tasks cannot be read is let go of again and refused `unavailable` (a repeated delegate would not find its task).
Only then is a key asking for another template/source (`requireSameInstance`), instance or kind of task `invalid_argument`, never redirected; `name_hint`/`purpose` are cosmetic and ignored.
A key whose create or launch is still under way in this session is `busy`, decided under the reservation lock (`reserve`, `Tasks.reserveNow`).
`delegate(template)` refuses a task key used elsewhere before branching (`Tasks.keyed(null, ...)`), and never removes its fresh instance once a repeat started the task there (`Tasks.startedUnder`).
Across sessions every choice between two instances under one key is `McpSession.FIRST_MADE` -- Incus's `created_at` (`InstanceBackend.CREATED_AT`, read with the status), then name; never `user.incus-spawn.created`, which a copy lacks until `configureBranch` writes its own, after the copy is listed -- and a keyed create looks again after its copy (`McpTools.firstMadeUnder`) and, if it was not first, destroys its copy and replays the first.
Incus lists a copy with its stamps from the moment its record is made, so of two racing creates the later one always sees the earlier.
A dead session's copy that never got its `STATIC_IP` (cut off before `configureBranch`) is no instance a create promised and never counts.
A copy never carries its source's address (`IncusClient.copy` unsets it in the request, pinned by `BranchOfABranchTest` and `InterruptedBranchTest`), so the address is what only `configureBranch` gives.
`FakeBackend` lists a copy with its source's config before configuring it, as Incus does: test against that window.
`delegate(template)` replaying an instance with no task under the key starts the task there.
A replay is not refused by `max-concurrent-tasks`: it starts nothing.

**Activity (#898).**
`instance_activity` is a read of the proxy's `/activity` (`ProxyActivity`, `common`) through `InstanceBackend.proxyActivity()`, after `requireOwned()` (a stopped instance has its last counts).
The health address is resolved once and kept until a read fails; an unreachable or older proxy is a `ToolError` naming `isx proxy status`, never an exit.
The result's field names are the contract: `counting_since` (per instance, when the proxy created its counters; absent only for an instance the proxy does not know; a client subtracts two reads only when both carry the same one), `requests`, `requests_in_flight`, `last_request_at`, `last_response_at`, `idle_seconds` (only with nothing in flight), and the API's own `input_tokens`/`output_tokens`/`cache_read_input_tokens`/`cache_creation_input_tokens`, then all its traffic (#935): `traffic_requests`, `traffic_in_flight`, `last_traffic_at`, `traffic_request_bytes`, `traffic_response_bytes`.
Grow it additively.

**Task runs in the event log (#2428).**
`delegate` and `send_message` take an optional `activity` (`McpSession.checkActivity`, a name hint's shape), which belongs to that run alone and is never carried to a later turn.
`Tasks.launch` writes a `kind: task` start line (`TaskRunLog.started`, stamped by `launching()` just before the launch exec) with it and the incarnation from the read the tool made (`Tasks.RunNote`), never an extra Incus request.
Every path that learns a run's state (`status`, `observeWatch`, `probe`, `adopt`, `forgetLocked` for a gone instance) calls `TaskRunLog.seen`, which writes one end line per run this session saw running, whatever the watcher's opt-in.
A run let go of with its instance (`TaskRunLog.released`) is set aside, never dropped, so taking the instance back still writes its end; only the newest `TaskRunLog.MAX_ENDED` are kept.
The line is appended to the proxy's event log by `EventLogAppender` (`common`), in one write; the proxy is never asked, since its health server only reads.
`TaskRuns` (`common`) is the reader's side, through `EventLogReader.Log.runs`.

**Task notifications (#1014).**
`notifications/isx/task_changed` goes only to a client that listed `isx/task_changed` under `capabilities.experimental`; `McpServer`'s `experimental` map starts it after the `initialize` response, and without it nothing polls.
`TaskWatcher` reports a task's state only when it differs from what it last reported, so a path that learns a state for free (`Tasks.launch`, `status`, `forgetInstance`) feeds `observe`/`forget`.
`Tasks.cancel` appends `TaskScripts.watchBody()` to its own exec, because `stop_instance(force)` stops the instance right after and a stopped one cannot be asked.
The poller covers every other task last reported running or never reported (`adopt` leaves it to the next round rather than pay an exec).
`unknown` is never reported.
Forgetting is `lost` (instance gone, reported only for a running task) or `released` (another session holds it, always reported), and is the last word.
A forgotten id is tombstoned (a marked entry, not the `lost` state, which a later run moves on from), so a reading taken before and arriving after is dropped, until `Tasks.adopt` takes the task back (`revive`, which keeps the tombstone's run so a reading of an earlier one is still stale).
Only the newest `TaskWatcher.MAX_TOMBSTONES` tombstones are kept, so a long session does not grow without bound; an entry of a task the session still has is never evicted.
Which of the two comes from `McpSession.whyNotHeld()`/`hold()`.
Every way out of the session's registry is `abandon(name, why)` (`destroy`, a 404 and a failed create are `GONE`, another session's stamp and `release()` are `RELEASED`), so a destroy racing a poll round is never reported as an adoption, and forgetting costs no request.
`Tasks.forgetIfUnheld` decides and forgets under the lock `adopt` takes, and tells the watcher inside it, so an adoption completing meanwhile never has its tasks forgotten behind it.
The poller waits in `Tasks.untilWatchedEnds` until a task it last reported running ends, or one is launched or adopted, and then runs a round (`Tasks.watchRound`): `TaskScripts.watch()`, one exec per instance; its slow rounds, every `SLOW_EVERY` intervals, also cover finished agents (`attached`) and call `McpSession.hold()` per instance, whose one read says held, gone (`lost`) or released.
Every per-instance fan-out of the poller's rounds and `list_instances` goes through `Tasks.forEachInstance`, which caps how many run at once and rethrows what an action threw; never hand-write another executor for one (`busyElsewhere`'s bounded `probeElsewhere` probes are apart).
An instance whose watch exec failed (stopped, unreachable) is skipped until the next slow round (`unanswered`).
Tests run rounds themselves (`autoPoll = false`), never on the timer.

**Waiting for a task (#3745).**
Everything that waits for a task to end goes through `TaskWait`, one exec per instance that blocks in the guest (`TaskScripts.untilOneEnds`); never add a loop that polls.
Its stdin is a `TaskWait.Hold`, which must be released on every way out: that ends the guest's command, and an exec whose stdin never ends returns two seconds late.
A wait's execs are given up on `Tasks.WAIT_EXEC_SLACK` after the time they block (`InstanceBackend.probeHeld`), since a paused guest does not see its stdin end, and need no login shell, since a profile may hang.
The script must keep its own commands off that stdin (it is on descriptor 4), since `sudo` would read it.
A wait records nothing (`markStates`, `TaskRunLog`): it does not know the exit code, and the end line is written once.
The status read after it records the end, and a caller whose status read fails calls `Tasks.recordEnds`.
A blocked exec takes one of `Tasks.MAX_BLOCKED_EXECS` slots without waiting for it, and an instance that gets none is polled.

**A coordinator in an instance (#915).**
`isx branch --mcp-client`, or the TUI branch dialog's MCP control box (#1811), makes a coordinator, as does a branch left to the default of a template that makes coordinators (#1812: `coordinator.isx-control-capability`, else `coordinator.control-over` not being empty, from the nearest layer whose `coordinator:` says either, `ImageDef.resolveCoordinatorDefault`; an explicit false beside a non-empty list warns at load, `ImageDef.coordinatorProblems`; off for a project-local definition or a source built with one, as GUI is).
`BranchFlow.Request.mcpClient` carries the choice (null is the default, taken only from a built template's own definition with a trusted lineage; `Request.defaults`, the MCP path, passes false), and `BranchFlow.preflight` mints a fresh `Metadata.MCP_CALLER` (`mcp-caller`) grant into `extraConfig`, stripping any the caller put there, so the stamp still rides the copy request and survives `configureBranch`; callers read the outcome as `preflight.request().grantsMcpClient()` and run `McpClientGrant.check`.
The default is never baked: `coordinator` is left out of the content fingerprint, and builds keep clearing the grant (`BuildAccounts.grantInto`).
**What a coordinator may control is `McpScope` (common `config/`, #1812)**: `mcp.yaml`'s `templates:` intersected with the `coordinator.control-over` of the nearest layer in its leaf template's chain whose `coordinator:` sets either key (`ImageDef.coordinatorLayer`, the layer that decides the default too), empty when that layer lists none or none says anything, when the definition is missing or project-local, or when its lineage is untrusted.
`McpMain` judges the caller's lineage once per session with `InstanceRegistry.lineageOf` (the proxy's own, public for this; `IncusInstanceBackend.lineage`, one listing) and builds the scope per call from `ImageDef.loadTrusted()`, so a definition edit reaches a running coordinator; the host's stdio session gets `McpScope.host`.
`TemplatePolicy` and `McpSession` take the scope as a `Function<McpConfig, McpScope>` (`TemplatePolicy`'s short constructor means the host's; `McpSession`'s gives an instance session no scope, so a forgotten scope fails closed), so every template check -- `list_templates`, create, fork, adopt, the take-back's release -- asks it, and a refusal is `McpScope.explain`.
Every message about a mismatch comes from `McpScope` (`explain`, `mismatches`, `summary`), so the branch output (`McpClientGrant.reportScope`), the TUI details, `isx doctor` (`mcpClientFindings`: each layer that declares a chain's list, and each `mcp-caller` instance with an empty scope, judged by `lineageOf` over one listing), `list_templates`' `scope_note` and the session log say the same.
The person-facing warnings name `isx mcp setup` as the way to approve (`McpScope.SETUP_COMMAND`), the agent-facing refusals `HOW_TO_APPROVE`, and a scope empty because the template lists nothing under `control-over` links the ready definition in docs/MCP.md "From a fresh install" (`FIRST_COORDINATOR_DOCS`, #2079), which `CoordinatorFromFreshInstallDocsTest` keeps working.
`BranchFlow.preflight` refuses the stamp on an airgapped branch (`mcpClientUnreachable`), whoever asks.
Being an `mcp-` key, `configureBranch` drops it from every copy, and `IncusInstanceBackend.branch` refuses it from the MCP path -- no agent makes a coordinator.
The proxy serves `https://mcp.isx.internal/mcp` (`ProxyConfig.MCP_DOMAIN`, a built-in intercepted domain answered by `McpBridge`, never relayed) to a caller `InstanceRegistry.identifyWithLineage()` identifies with `mcpCaller()` set: address, per-start secret (`X-Isx-Instance-Secret`) and stamp, before any body is read; on macOS, where the address names no instance, the secret alone and the stamp (#1583).
Each session is a host `isx mcp --caller-instance <name>` bridged over stdio (Streamable HTTP: POST answered as an event stream with keepalive comments, notifications on GET, DELETE ends; 404 means initialize again); one per instance, a new `initialize` ending the previous process before the next starts, or two registries would each count only their own instances against `max-instances`.
Whatever `McpBridge` queues for the process is written by `Jjq.toJsonLine`, never `toJsonString`, which can hold a raw newline a guest sent; an id kept past its message is `detached`, or it keeps the whole message in memory.
A process the bridge already ended may still be releasing, so `end()` keeps it in `McpBridge.ending` until it exits and the next `initialize` waits for it: a change to `end()`, `exited()` or `startSession` keeps that (design/mcp.md "MCP server: delegating work to isx instances", its "One process per instance", #3191).
An `initialize` is started only through `McpBridge.initialize`, one per instance on a worker and one waiting without one, the rest 429; never give each its own blocking job (design/mcp.md "MCP server: delegating work to isx instances", its "One start at a time per instance", #3628).
The child re-checks the stamp.
The same contract serves `https://mcp.isx.internal/workshop` (`isx mcp --workshop --caller-instance <name>`) to an instance stamped `Metadata.WORKSHOP_SESSION`, through a second `McpBridge` (`McpBridge.Route.WORKSHOP`, #3337).
Each route admits only its own stamp and refuses an instance holding the other's, so one holding both reaches neither; `isx mcp --caller-instance` refuses a workshop instance too, and `BranchFlow` never makes one holding both.
`isx mcp --workshop` serves `WorkshopTools` alone, bound by `WorkshopBinding` to the session id the instance's own stamp holds, re-read before every call (design/templates.md "What the workshop server lets an agent read and stage", #3338).
A read of a user or `searchPaths` definition goes through `WorkshopTools.grant` (the tier first, then an allowlist entry for that very path, at the entry's own level) and `readSource`, and its text through `scrubDefinition`; never return a definition, a description or a finding without the scrub.
A check (`WorkshopTools.validate`) runs over `checkedDefs` and `visibleTools`, never `host.defs()` or `host.tools()`, and passes an `OverlayValidator.View` (`checkView` for what a delete re-exposes, `describe` for every source a finding names, the real definitions only for the stale-target comparisons), since a finding quotes what it read: a hidden template's repos or path, a hidden tool's parameters or file name.
The workshop's files never apply, answer a read request, raise the tier, discard a session, branch, build, write a host file or read `mcp.yaml` (`WorkshopNoWritePathTest`); the `craft-template` prompt names only its tools (`WorkshopToolsTest`), and `McpToolTextGateTest` reads its texts.
The session id is `instance:<name>:<grant>` (`SessionId.ofInstance`; the grant is the stamp's random value, `Metadata.newMcpCallerGrant()`, so a coordinator recreated under the same name is another session and never holds its predecessor's workers).
`CallerLiveness` says it is alive while the instance exists with that grant (a failed read is alive), `release()` does nothing for it, and `McpSession.resume()` takes back its instances (one listing, before serving; tasks of running ones in the background) -- only those `adopt` would take: one whose template is no longer approved is released instead (`mcp-orphaned` naming the holder, which `Orphans.releasedByHolder` makes an orphan to every session though the holder lives), and a released one is never taken back; a release whose stamp fails is logged and skipped, never failing the take-back.
A take-back that fails is tried again before every tool call until one succeeds (`McpMain.takeBack`, run by `requireInitAndTakeBack`'s wrapper; calls waiting meanwhile share that attempt's outcome, so a failure costs one listing; after one an `Error` ended, each makes its own), and the call fails with its error meanwhile, so none runs without them counted (#1514).
Tools and limits are the stdio ones; never add a tool argument or behaviour that only one transport has.
**The instance's Claude Code, Codex, Pi, opencode and Antigravity CLI are registered from the stamp on every start (#1182)**, never at build time and never by a file a copy could inherit for good: every secret delivery (`InstanceSecret.guestEnv(secret, mcpCaller)` + `GUEST_SCRIPT`) carries `ISX_MCP_CLIENT`, read by each start path from the instance it already holds (no request of its own; the TUI restart from its listing), and `McpClientRegistration` changes Claude Code's registration only when that differs from its root-owned marker (`/var/lib/isx/mcp-client-registered`, holding `ENTRY_VERSION`, a digest of name, scope and entry: change any and existing coordinators re-register) or Claude Code's config lacks the entry (`configHasEntry`: never `claude mcp get`, which connects to the server; root reads the agent's file only under `timeout` and `head -c`, as anything root reads from the agent's home must be bounded -- the readiness exec's limit, `IncusClient.READY_SCRIPT_LIMIT`, is far longer).
The change is an edit of `mcpServers.isx` in `~/.claude.json` in bash 3.2 builtins plus `readlink`, `cp` and `mv`, run as the agent (`CLAUDE_EDIT`; the base image has no awk, Node, Python or jq, and `McpClientRegistrationTest` runs it on a PATH of only those), and `claude mcp add-json`/`remove --scope user isx` run only for a file not laid out as Claude Code and the build write it, so a coordinator's start does not start Claude Code (#3380).
The edit holds Claude Code's own lock, the directory `~/.claude.json.lock`, for its whole read and write: never write that file outside it, or a running Claude Code's next save undoes the change.
Codex's add is followed by `CODEX_TOOL_TIMEOUT_SCRIPT` in the same step, on the host too, and its config check requires `tool_timeout_sec` in the `isx` table: never drop either, or Codex cancels long `exec` calls at its own deadline (design/mcp.md "MCP server: delegating work to isx instances").
Both run only `grep`, `sed`, the shell and coreutils, never awk, which the base image lacks; `McpClientRegistrationTest` and `McpServerEntryTest` run them behind an `awk` that fails (#3396).
Antigravity CLI's entry carries the same limit as `timeoutSeconds`, for the same reason.
Pi is reconciled the same way and independently (`reconcile`): `pi mcp add isx --url ... --header 'X-Isx-Instance-Secret=!cat /run/isx/instance-secret' --exposure direct` (Pi's default `codemode` declares no tool to the model; Pi runs a `!` value per connection, so it reads the rotating secret as the `headersHelper` does) or `pi mcp remove isx`, against its own marker (`mcp-client-registered-pi`, `PI_ENTRY_VERSION`) and `~/.pi/agent/mcp.json`; `pi mcp add` replaces, so it is not preceded by a removal.
The name `isx` is reserved: a tool's own `mcp:` servers are registered by the build under other names (`McpServer.RESERVED_NAME`, `.claude/rules/tools-env.md`), never by this reconcile.
opencode has no removal command and its `mcp add` cannot set `oauth: false`, so `OPENCODE_EDIT`, Node run as the agent, sets or deletes `mcp.isx` in `~/.config/opencode/opencode.json` (its own marker `mcp-client-registered-opencode`); a file that is not JSON is left alone and retried, and nothing runs while `node` is not on the agent's PATH beside `opencode`.
Its header is `{file:/run/isx/instance-secret}`, read once per opencode process (design/mcp.md has the tradeoff).
Whether an agent is there is root's `[ -x ]` along `isx_as_agent`'s PATH (`onAgentPath`), never a process: a start that changes nothing runs nothing as the agent, whichever agents the template has (`McpClientRegistrationTest` records every agent run).
A new agent that can call the endpoint gets its own `reconcile` line, marker and config test, never a branch on an existing one.
A copy gets one removal attempt per agent and then drops that marker, whatever the removal answered.
Only `1` registers; anything else removes, so a copy's first start (the branch's own) takes the registration out.
`claude`, `codex`, `pi` and opencode's `node` run as the agent, never root (the agent owns its binary, or one earlier on its PATH).
A new start path that delivers a secret must say the grant too -- `McpClientRegistrationStartTest` covers each one.
The coordination playbook is the `coordinate` MCP prompt (`McpPrompt`, `prompts/list`/`prompts/get`), never a file in the rootfs; keep it to tools that exist (`McpPromptTest`).
`isx branch --mcp-client` then checks the endpoint from the guest, and that a supported agent's config holds the entry (`ANY_CONFIG_HAS_ENTRY`; `McpClientCheck`, one exec, warns and never fails the branch; guest output through `OutputFormat.oneLine`).
Every start path's bit is pinned both ways, `1` for a coordinator and `0` otherwise (`McpClientRegistrationStartTest`, `InstanceListingMcpCallerTest` for the TUI listing).
The same exec says `ISX_WORKSHOP` from the instance's `workshop-session` stamp, which reconciles the `isx-workshop` entry the same way (`McpClientRegistration.WORKSHOP`, #3339): a start path reads it from the instance it holds (`Metadata.isWorkshopInstance`), and a branch from its request.
A staged tool whose `proxy:` block changes is written only with its `OverlayValidator.ProxyChange.key()` in `confirmedProxy`, which a caller adds only after the person said yes to that change alone (#3341, design/templates.md "Custom tools in the workshop"); never pass a key the person was not asked about, and never confirm a batch as a whole.
`isx workshop` (`WorkshopLaunch`) never mounts the person's checkout: a remote is cloned by the guest from a network URL stripped of its credential, and a local checkout is a `git bundle` of `HEAD`, made by host Git with `core.fsmonitor` off.
What `isx workshop` makes before its agent opens is removed when isx exits (`WorkshopSetup`, #3603): a new step of the setup runs before `setupOver`, and one that asks the person something never runs inside `branching`, which the exit waits for.
`isx workshop --verify-builds` (`WorkshopNested`, #3342) runs the agent's builds in an isx inside the workshop's VM, set to `inherit`: never hand that instance the host's Incus socket, a host build or a credential, and never count a proxy block it built as confirmed (design/templates.md "Verifying builds in a nested isx").
A workshop instance is destroyed by `--discard` only when it is the session's own (`WorkshopSessions.match`: the stamp and the recorded `volatile.uuid`, never the stamp alone, which a person's `incus copy` carries too), and by `isx clean pool` only for a kept session no process has open (`StagingStore.isOpen`), after a yes for that instance alone, which `--skip-confirmation` never gives (design/templates.md "Launching a workshop").

**Set up by `isx init` or `isx mcp setup`.**
The "Agent Access over MCP" step (`InitCommand.setupMcp`, default off, skipped without a console) registers the server with `claude mcp add --scope user isx -- <launch>` when the host has `claude`, and asks, per template whose chain installs a coding agent (`ToolSetup.codingAgent()`), whether to approve it (#2178).
A template with no agent `delegate` runs (`claude`, `codex`, `pi`, `opencode` or `antigravity`) is marked create and exec only in its question.
Without a host `claude` the approvals are the whole step, so approved templates alone count as set up, and the menu's `n` says to choose `t` and approve none (#2078).
Either way, enabling it names `isx mcp config` for any other client.
Templates approved by hand that it does not ask about are kept.
Once registered with approved templates, a re-run asks one menu question instead (#1292): `t` runs the per-template questions, `n` prints how to remove it, Enter or end of input keeps everything.
It names the templates installing `claude` that are not approved, so a new one is not missed.
`isx mcp setup` (`McpCommand.Setup`, `InitCommand.setupMcpAlone`, #2077) runs this step alone; it needs `Prompts.terminal()` (stdin and stdout a terminal), takes no template option, and without one exits 1 having loaded and written nothing.
It shows the header of the same `mcp` `InitStep` init runs (`InitCommand.mcpStep`), and `isx init --plan` names it as the command for the approvals (`MCP_SETUP_COMMAND`, #2073).
`<launch>` is `McpLaunch` (#2189): `<isx> mcp`, or on Linux, with the user in `incus-admin` per the group database and `sg` on the `PATH`, `sg incus-admin -c "exec <isx> mcp"`; without `sg` it stays plain, since `sg` is a safeguard and never a requirement.
`isx mcp register claude|codex|opencode` (`McpCommand.Register`, `Registrar`) runs the client's `mcp remove isx` (Claude's user and local scopes: a local entry overrides the user one in its directory; opencode has no remove, and its add, run from the home directory since it rewrites the `opencode.json` where it runs, replaces the user-wide entry but not one in a project's `opencode.json`), then its `mcp add ... -- <launch>`, through `Privilege.check`; it warns to log in again only for the plain form while `IncusClient.socketDenied()`; `McpRegisterCommandTest` pins the commands.
`isx mcp config` (`McpCommand.Config`) prints the stdio entry (`mcpServers.isx`: the launch's command and arguments) to `BuildOutput.results()` and writes nothing; `McpConfigCommandTest` pins its bytes.
Bare `isx mcp` stays the server; the write stays in `InitCommand`, so `McpNoWritePathTest` holds.
Whether isx is registered is read from Claude Code's `~/.claude.json` (`claudeMcpEntries`, the plan's check too), never with `claude mcp get`, which starts `isx mcp` and so its orphan sweep (#2099).
An entry whose program is gone is offered to be registered again there, and warned of by `isx doctor` for each client `isx mcp register` knows (`McpEntryProbe`, #3563).
A change to what `McpLaunch.command` writes changes `McpLaunch.programOf`, which reads it back; it answers null for anything else, so an entry a person wrote is not warned of.
A file it cannot read stops the step with a warning, as an unreadable `mcp.yaml` does.
Host calls (`claudeConfigDirEnv`, `registerClaudeMcp`, `runSilently`, `isxPath`, `templateBuilt`) are overridable seams; `McpInitFlowTest` drives it, and its `runSilently` throws, as `InitPlanTest`'s does, so a test fails if the step or the plan starts `claude`.
It needs no `INIT_VERSION` bump: nothing on the host changes unless the user opts in.

**Tests.**
`McpServerProtocolTest` (protocol over a captured transport), `McpOutputSchemaTest` (golden output schemas), `McpToolsTest`/`DelegationToolsTest` (tools against `FakeBackend`), `TaskChangedNotificationTest` (notifications, over the protocol), `McpSessionTest`, `OrphansTest`, `ApiActivityTest`/`ApiActivityProxyTest` (proxy: the counting and the wire format `ProxyActivity` reads), `TemplatePolicyTest`, `InstanceSessionTest` (instance sessions), `McpBridgeTest` (proxy module: who reaches it, the bridging), `McpStandingTest` (what `isx list` and the TUI show of a session's instances, #1053: `McpStanding` must agree with `Orphans.othersOf`, and reads nothing beyond the listing it is given), `ExecScriptTest`, `TaskScriptsTest`, `StreamJsonEventsTest`, `TailBufferTest`, `McpNoWritePathTest`.
`InstanceLifecycleRequestBudgetTest` pins that ownership stamps cost no requests.
A change to what Incus does with a request, or to the guest scripts, needs the `validate-on-real-incus` skill too.
