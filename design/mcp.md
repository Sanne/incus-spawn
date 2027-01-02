# MCP and external orchestrators

How agents and orchestrators drive isx: the MCP server, and the ordinary commands an orchestrator calls.

## MCP server: delegating work to isx instances

`isx mcp` lets an agent on the host -- the user's own Claude Code -- use isx the way the user does: create disposable instances from approved templates, run commands in them, and hand whole tasks to Claude Code, Codex, Pi, opencode or Antigravity CLI inside one.
The host agent plans and reviews; instances do the work, with the same isolation and credential injection as any branch.

Managed delegation selects the installed worker agent independently of the MCP client.
The [Codex worker design](../docs/dev/MCP-CODEX-DELEGATION.md) describes agent discovery, durable continuation, adoption, and explicit capability differences.
Existing Claude-only calls retain their defaults; mixed templates default to Claude, then Codex, and Pi-only templates default to Pi.
The [Pi worker design](../docs/dev/MCP-PI-DELEGATION.md) records what differs for Pi.
Pi resumes by an exact session ID isx chooses before launch, so nothing has to be captured; but `--session-id` silently creates a missing session, so a resume checks that the session header's creation time is run 1's.
Pi has no sandbox or permission modes, so it always runs with every tool.
The [opencode worker design](../docs/dev/MCP-OPENCODE-DELEGATION.md) records what differs for opencode, which comes after Pi in the default order so that no template that delegated before changes its default.
opencode names its own session, which the runner saves from the first event as Codex's does; it refuses a `--session` it cannot find instead of creating one, so a resume needs none of Pi's checks.
The [Antigravity CLI worker design](../docs/dev/MCP-ANTIGRAVITY-DELEGATION.md) records what differs for `agy` (#2366), which comes last of all.
agy names its conversation in its `init` event, saved and recovered as opencode's session is; but `--conversation` with an ID it cannot find only warns and opens a new conversation, and agy prints `init` only after it read the prompt.
So a resume, and a person's join, first check that the conversation's file is still there, and a resume whose `init` names another conversation is stopped.
The prompt goes on stdin as one stream-json message, since `-p` takes the prompt as an argument, capped at 128 KiB.
agy is a Go binary, so the tool installs Node for the runner alone; the alternative, a runner in shell with no JSON parser in a minimal image, would have to parse agy's events by hand.
A coordinator's agy reaches the isx server through a stdio bridge: agy expands nothing in `mcp_config.json`, so the entry runs `McpStdioBridge`, which reads the rotating instance secret from its file for each request (#2476).

**Workers run with full access, bounded by the instance (#1857).**
Claude runs in `bypassPermissions`, Codex in `danger-full-access` with `approval_policy=never`, Pi with every tool, opencode with `--auto`, Antigravity CLI with `--dangerously-skip-permissions`, and none has a turn limit (`DelegateAgent.permissionMode`).
`mcp.yaml` once had `delegate-permission-mode(s)`, `delegate-max-turns` and `codex.sandbox-mode(s)`, and a delegate's `max_turns`.
They added policy surface and refusals that coupled the agents: Codex and Pi were refused while a Claude mode was restrictive or a turn ceiling set, since neither could honour it.
The isolation boundary is the instance itself, its proxy account bounding what credentials reach, so a narrower mode inside it protected nothing the instance does not.
The keys stay readable (`McpConfig.RETIRED`) because an unknown key makes the whole policy `Invalid`, which would have broken every MCP call for anyone who set one; they have no effect, `isx mcp` logs once at start and `isx init` warns, and a save drops them.
A `max_turns` argument is refused as `invalid_argument` rather than ignored, so a caller that relied on a budget learns it has none; the output schemas lost `supports_max_turns`, `refusal`, `delegate_max_turns` and `max_turns`, a deliberate removal in a contract that otherwise only grows.

**Hand-rolled protocol, measured.**
The Quarkus MCP extension was tried first, initialized only on demand (`quarkus.mcp.server.stdio.initialization-enabled=false`, started explicitly by the command).
It still cost every isx command.
Native `isx --help` went from 3.2 to 4.9 ms (+55%; Vert.x alone was +0.7 ms), the binary grew 11% and RSS 5 MB, because the extension's config mappings and metadata are built at runtime init whether or not MCP is served.
What isx needs of the protocol is small -- `initialize`, `ping`, `tools/list`, `tools/call`, cancellation, progress -- so `cli/.../mcp/` implements it over jjq `JqValue` trees (no reflection registration), and startup is unchanged.
`McpTransport` is the seam for a later HTTP transport.

**Stdout is the protocol.**
Much of isx prints progress to `System.out`.
Rather than teach every helper about MCP, `StdioGuard` hands the raw fd 0/1 to the transport, points `System.out` at stderr (which the client logs) and empties `System.in`.
The `Headless` flag makes `TerminalProgress` stop animating and `Prompts.terminal()` return nothing, so no prompt can consume protocol bytes.
The MCP path never calls `requireInit()` or anything that `System.exit`s: each becomes a tool error telling the agent what to ask the user.
What the session logs itself goes through `McpLog`, its one gate to stderr as `ProxyLog` is the proxy's (#1703).
It makes each block safe with `TerminalText.plain`, since an error can quote what a guest printed and a person may read the log on a terminal; a stack trace keeps its lines and tabs.
It writes a message and its details as one block with one `println`, its first line prefixed `isx mcp: `, so another `System.err` write cannot land inside a stack trace.

**Who is calling.**
Over stdio there is no endpoint: the client spawned `isx mcp` and holds both pipes, so authentication is the OS user -- anyone who could reach the server could run `isx` anyway.
A session is the `isx mcp` process, identified as `<pid>-<start>`; the start makes the id safe to test for liveness after the pid is reused.
On Linux it is the kernel's `starttime` in clock ticks since boot, not the JDK's start instant: that is derived from `/proc/stat`'s `btime`, which moves when NTP steps the clock, so a later process could compute a different start for a live holder and treat its instances as orphans -- adoptable without `force`, then destroyed. macOS records the start instant once, at fork, so it uses the JDK's.
The client's self-reported name, its pid and working directory are stamped too, for display only.

**Owned by the user, held by a session (#898).**
The first version tied an instance to the process that created it: destroyed when that process ended, unreachable through MCP once kept, reaped on sight by the next session.
That fits one agent using isx from its shell, and fails the consumer it was built for -- a coordinating agent that dispatches issues to workers and restarts (its context fills, it crashes, the machine reboots) while those workers wait on CI or a person's reply.
Every restart stranded or destroyed them.
Keeping everything was no way out: kept instances were unreachable and nothing cleaned them up.
So an instance now *belongs* to the host user (`mcp-owner`) and carries a free-text `mcp-purpose`; `mcp-session` says which session *holds* it, and that session's liveness is all it is read for.
`adopt_instance` lets any session of the same user take over an instance whose holder is dead (or, with `force`, a stuck live one).
It re-stamps the holder in one write and reads it back, so of two sessions adopting at once only the last writer passes, and the loser's next `requireOwned` fails.
The task state was always in the instance (`~/.isx-mcp/tasks/<id>/`, now with each task's physical `cwd`), so adoption rebuilds the task registry from it and the ids keep working.
Task ids carry a random per-session tag rather than the pid, so they cannot collide with the adopting session's.
Those records were written in the guest, so adoption trusts them only for that instance.
A key read from them matches only in its own instance, so a guest cannot refuse or redirect a key used in another instance.
An id this session already tracks in another instance is not taken, and a run count is bounded, so a guest cannot take over another task or overflow the next run's number.
`max-instances` counts per user across sessions -- one listing per create -- including orphans, which are still using the machine; kept instances are the user's and never count.
`max-concurrent-tasks` counts per user the same way (#1015), and for the same reason.
The machine runs every task whichever process holds it, and a controller is one session running ten tasks, which a per-session cap sized for an editor stopped at once.
The truth about a task is in its instance (its files and systemd unit).
So a reservation asks each running instance of the user's that another session holds or that is orphaned, with one exec in parallel (`TaskScripts.busy()`), and makes no exec when there is none.
A kept instance counts while a live session still holds it (that session can go on starting tasks there) and stops counting with it, as for `max-instances`.
The count is taken again after a delegate's instance is branched, since other sessions may have started tasks meanwhile.
A host-side ledger lost: each session's own belief goes stale-high as soon as its tasks finish unobserved, and would block the others for nothing.
An instance that cannot be asked adds no tasks to the count, so it cannot block every later task; `max-instances` still bounds it.
Nor can one that never answers hold up every task start or pile up processes.
The probe runs isx's script as agentuser's uid without a login shell (`IncusClient.execProbe`), so a profile that hangs `su -` -- which an agent in the instance can arrange -- never runs; and it is a bounded exec (`execStreamWithin`, killed at ten seconds and given up on shortly after), so even a guest whose own binaries hang releases the host.
There is never more than one probe per instance.
One that did not answer in time, or answered but took more than half of it (a FIFO a loop feeds just in time would otherwise cost every task start nearly ten seconds), is not asked for ten minutes and adds no tasks to the count meanwhile.
Counting its last answer instead was tried and lost.
A count frozen for ten minutes goes stale-high and blocks starts for nothing, which is what asking the guest exists to avoid.
The undercount is the same one the timeout path accepts, and `max-instances` bounds it.
Every script the host waits on reads only regular task files (`TaskScripts.ifFile`), so a FIFO in place of a task file holds neither these probes nor an `adopt_instance`, `task_status` or `task_result` (#1035).
Checking the path before opening it is not enough, as a FIFO can be swapped in between the check and the open (#1080).
The file is opened read-write, which never waits on a FIFO, and the type of what was opened is checked (`[ -f /dev/fd/3 ]`).
The path is still checked first, since a read-write open creates a missing file.
Writes never open the file they write: `launch`, `cancel`, every exit record and `exec`'s pid file write into a file `mktemp` creates in the same directory and rename it into place, which replaces a FIFO without opening it (#1074).
A kill that finds no pid file yet leaves a `<id>.killed` directory, which the run checks for after writing its pid file, so an interrupt during the login profile still stops the command (#2467).
`exec` resolves its run directory into `$1` before the agent's `env` is exported, so an `env` that sets `HOME` moves neither the pid file nor the marker away from the kill's (#2471).
Run ids carry a random part per `isx mcp` process, so a later process with a reused pid never meets that marker.
Bounding these execs instead was the alternative, and it would turn a stalled read into a slow one rather than none.
They are bounded as well, since a login profile or a guest that hangs stalls a script before it reads any file.

**An instance that does not answer holds up its own tasks, not the session's others (#3621).**
isx's own scripts ran through the unbounded exec that the `exec` tool uses, which only a cancel ends, and nothing cancels a script of isx's.
So one instance whose login profile hung stopped `list_instances`, every wait and every notification of the session.
Each script now has a time limit, set in `Tasks` by what it does.
The polls that ask how tasks are also run without a login shell, as the count of other sessions' tasks does, so a hanging profile does not hide a task's state.
The other scripts keep the login shell, since they read the user's environment (`CLAUDE_CONFIG_DIR`, the agent's `PATH`), and fail as `unavailable` in such an instance.
A timeout says nothing about a task: its state stays as last seen, its slot stays counted, and `wait_any` calls it `unknown`.
A script that changes something may have done so before its limit, so each such caller treats the result as not known:
- A launch keeps its task, and the error names it, so a repeat under the same `idempotency_key` finds it rather than starting a second one.
  An instance that `delegate` made for that task alone, with no key, is removed instead, which settles it.
  Killing the exec ends its `su`, not the shell under it, so before it starts the unit the script checks that its parent is still the one it began with, and otherwise starts nothing.
  A small window remains: a launch that stalls inside `sudo` or `systemd-run`, past that check, can still start its unit after isx read the turn as lost.
  Asking systemd about the unit first would not close it, since the unit can start just after the answer.
  A later turn that never started reads as `lost`, so the result of the turn before does not pass for its own, and a client told of task changes hears it.
- A cancel leaves the task as last seen, and the next read says how it ended.
  It makes the launch's check of its parent before it reads which run is current, as `reclaim_task` does before it looks for a holder, so one held up by a slow profile does not end a later turn.
  A forced `stop_instance` goes on to stop the instance, which ends the tasks.
  That stop is the usual clean shutdown, so it fails in a guest that ignores the shutdown; the audit log then still names the cancel that timed out.
- A fork whose copied task records were not cleared in time is removed, as when clearing them fails.

What this gives up: a fan-out still waits for its slowest instance, so one that does not answer at all delays the others' states by up to the poll's limit, once per slow round for the notifications.
A wait ("A wait blocks in the guest" below) gives it only `TaskWait.ANSWER_GRACE_MS` after another task ended.
Asking each instance on its own schedule would avoid that delay, at the cost of a poller per instance.
`task_diff` (and `ask` on a diff) also has a limit in the guest (#1105).
Its own reads go through the same helper, `base.txt` and the copy of the index included, but git then opens the repository's files, and anyone in the instance can replace one of those with a FIFO.
So the diff runs under the guest's `timeout` (five minutes, which a diff against a copied index never needs), and one that does not finish fails as `unavailable` rather than holding the call.
The orphan sweep asks whether an orphan is in use the same way, and takes no answer as in use.
What the guest reports is counted once per task id, and the refusal names the instances the count came from, so a controller can see which one to look at.
Between one session's count (up to ten seconds old by its check) and another's launch, both can take the last slot, as with `max-instances`.
Both limits are a net against runaway creation, not a budget, and a host lock held across a guest exec is not worth closing that.
The defaults (8 and 8) are sized for that net, not for one editor's task or two; the only cost of a high number is host memory.

**Ownership is stamped by the copy.**
`BranchFlow.Request.extraConfig` rides the `POST /1.0/instances` copy request (Incus lays the request's `config` over the source's) and `configureBranch`'s one write, so an agent's instance never exists without its owner and costs no extra request.
Every tool that names an instance checks the session's registry *and* the stamp read back from Incus, which refuses a user's instance recreated under a name the session once used, and one another session has since adopted.
`configureBranch` drops copied `mcp-*` keys a caller does not re-stamp, so a user's branch of an agent's instance is never mistaken for an orphan.

**A person sees what the agent sees (#1053).**
`isx list` and the TUI's instance details say which instances a session made, what for, and whether they are `held`, `orphaned` or `kept`, so a person can tell an agent's worker from their own instance before destroying or entering it.
`McpStanding` decides the state with `list_instances`' rules (`Orphans.othersOf`, kept first), and a test holds the two together.
It does not read anything beyond the listing it is given.
A process session's liveness is a local `/proc` read, and a coordinator instance's is whether that instance is in the same listing with the same grant, so the state costs `isx list` no request of its own.
The TUI shows it in the table's `OWNER` column, which appears only when some instance has an owner and the table is wide enough, and in the detail pane.
`OWNER` says who has the instance and how it stands, the holder first, and `PURPOSE` what it is for (#3895).
It used to show the state and the purpose, which did not say which coordinator an instance belonged to.
The session stamp stays on an orphaned or a kept instance, so the cell still names who had it, also after that coordinator was destroyed.
A coordinator is shown by its instance's name.
A session on the host is shown by its MCP client, "on this computer" and the pid of its `isx mcp` process, since `claude-code` alone could as well be one running in an instance (Sanne on #3895).
That pid is labelled as `isx mcp`'s: the client's own pid is not shown, because `sg` can be the parent process that `mcp-client-pid` records.
A session that no longer holds the instance is shown without a pid, which by then names no process or another one.
The session's directory can hold a user name, so it stays in the detail pane, and no output shows the coordinator's grant.
What this gives up is width: the cell for a session on the host is long, and in the TUI other columns make room for it.
A separate state column would be easier to scan, but it takes width that the TUI does not have.
An orphan a sweep stopped as dormant (#1028) is still `orphaned` there, as in `list_instances`; the detail pane says when it was stopped and that `dormant-grace-hours` in `mcp.yaml`, not the orphan grace, comes next.
`isx list --format=plain|json` has `mcp_state`, `mcp_purpose`, `mcp_holder` and `mcp_holder_client`, and its table gains an `OWNER` column only when some instance has an owner, an `isx mcp` session or an external `--owner`.
Human output flattens control characters in these stamps: `isx mcp` refuses them in a purpose, but `incus config set` does not.

**Orphans are quarantined, not reaped.**
A name is registered before its copy starts, so a session ending mid-create still covers it.
On end of input or SIGTERM a session does not destroy any instance: it stamps `mcp-orphaned` with the time on what it holds.
After a SIGKILL nobody stamps that, so the first later session to see the dead holder stamps it then.
Either way, the grace period starts when the orphan is first known, without a per-call heartbeat write (each instance write costs Incus a backup-file rewrite).
Each new session sweeps this user's orphans and destroys those past `orphan-grace-hours` in `mcp.yaml` (default 24: long enough to outlast a night's CI wait, short enough that forgotten instances do not pile up) -- never kept ones, never ones in a pending operation, never one being adopted, never one a person is working in, and never one whose delegated agent is still running.
That check is one exec: a probe (`Presence`) reading `/proc` for a process on a pseudo-terminal (an `isx shell`, including a tmux or zmx session left detached), and `TaskScripts.unfinished()`, which asks systemd about every agent task whose current run has no exit file.
A coding agent with no controlling terminal is no one's: a leftover after a hangup still holds its conversation, but does not keep its instance (#1995).
Background commands do not count: a dev server never finishes, and would keep its orphan forever.
`Presence` deliberately ignores a task's own processes, so without the second half a delegate still working when its coordinator's grace period ran out was destroyed with its unpushed work.
A coordinator that never comes back leaves such an instance until the task ends, and the next sweep after that reaps it.
A running instance the probe cannot reach, or whose systemd cannot answer, counts as in use: what cannot be looked into is left for the user.
A *stopped* one is not probed at all: nobody can be in it and no task can be running, and counting it as in use leaked every orphan a session stopped before it died -- which `stop_instance` made routine (#1013).
Its status comes from the listing the sweep already makes, so the delete re-checks under its mark that it is still stopped: one started since (an `isx shell`) was never looked into.
An instance adopted while stopped cannot have its task records read; `start_instance` reads them, so their ids work again.
"Still running" means what systemd says.
A run cut off by an instance restart left no exit file, but its unit is gone, so it reads as over -- like a finished run, whose uncommitted work the sweep does not protect either.
A coordinator that wants that work adopts the instance within the grace period.
Adoption and the sweep can meet: the sweep runs as a session starts, which is when a restarted coordinator adopts.
So each writes its own mark before reading the other's.
The sweep, holding the instance's delete lock, stamps `pending-op: deleting` and then re-reads `mcp-session` (`InstanceDestroyer.deleteHeldIf`), backing off (and taking the mark back) if it changed.
`adopt_instance` stamps `mcp-session` and then reads `pending-op`.
Incus orders the two writes, so at least one side sees the other.
A mark after the stamp does not say which way the sweep went, so adoption waits (up to 30 s) for it to go and answers from what is left: gone, taken by another session, or held -- never reported adopted while being deleted, and never left stamped as this session's without being held.
A failed re-read under the mark takes the mark back, and taking it back is strict, since a mark left behind would leave the orphan busy for good.
The `mcp-orphaned` stamp names the session it was written for (`<time> <session>`): a sweep stamping a killed holder's orphan just as another session adopts it leaves a stamp for the old holder, which never starts the new holder's grace period.

**Dormant orphans are stopped, not kept forever (#1028).**
The rules above leave one case open-ended: an orphan "in use" with nobody coming back -- a delegate hung on a dead API call, or one waiting longer than anyone will.
It cannot be destroyed (the sweep cannot tell hung from waiting, and its unpushed work is on the disk), but keeping it running holds its memory forever.
So a third outcome sits between keep and destroy.
An orphan past its grace period that the sweep would keep *only* because a delegated agent has not finished (or systemd cannot say) -- never one a person is in -- is **stopped** once nothing in it has moved for `dormant-after-hours` in `mcp.yaml` (default 24), and stamped `mcp-dormant: <time> <session>`, in the shape of `mcp-orphaned`.
"Nothing moved" needs two quiet signals, both free of new machinery: the newest mtime among delegated agents' task files (`TaskScripts.agentIdle()`, in the same probe exec, as seconds by the guest's own clock), and the CPU time in the instance's Incus state (`IncusClient.cpuUsage`, one GET, no exec) compared with the sample the previous sweep recorded on the instance (`mcp-cpu-sample: <time> <cpu-nanos> <quiet-since>`).
The CPU counts as quiet while it grows by under 1% of one CPU between two samples (`Orphans.QUIET_CPU_SHARE`), taken at least an hour apart (`MIN_SAMPLE_GAP`, or the window if shorter).
Sessions starting seconds apart would otherwise hold the probes' own CPU against an allowance of milliseconds and keep a hung delegate forever, so a sweep that close to the last sample neither compares nor records.
More starts the window again, and so does a first look, a counter that went back (a restart) or a state Incus cannot give -- so a stop always needs two sweeps at least `dormant-after-hours` apart.
A delegate polling CI writes no events but burns CPU; one hung on a dead call does neither.
The stop goes through `InstanceBackend.stopIfHeldBy`, the guard the delete uses: mark `pending-op: stopping`, re-read the holder, then stamp and stop -- stamped first, since a stopped orphan without the stamp is destroyed by the next sweep, and taken back if the stop fails and the instance still runs, so a later stop by anything else is not given the dormant clock.
A dormant orphan is then destroyed without being looked into once `dormant-grace-hours` in `mcp.yaml` (default 168) have passed since its stop.
A stopped orphan without the stamp, or with one naming an earlier holder, is destroyed past its orphan grace period as before -- the dormant clock only ever adds time.
Stop rather than freeze: a frozen instance returns no memory, the resource that matters on the appliance VM, and a frozen Claude Code loses its in-flight API call on thaw anyway, so stopping is no worse and reuses `stop_instance`'s machinery.
`adopt_instance` starts a dormant instance again (`McpSession.wakeIfDormant`, with a progress notification and an audit line) before `Tasks.adopt` reads its tasks: any instance it holds and finds stopped with an `mcp-dormant` stamp -- its own, or one a sweep wrote for the previous holder just after the adoption's stamp -- and clears the stamp only once started.
Adoption itself clears `mcp-cpu-sample` but leaves that stamp, so a repeated `adopt_instance` on an instance the session already holds still does the start.
A start that fails is `unavailable`, with the instance held, and the retry `unavailable` promises is the same call.
A start refused as `refused` or `not_found` keeps its code, since no retry can succeed until the user acts.
`start_instance` and `stop_instance` clear a stamp left that way: once the holder has started or stopped the instance itself, a later adoption must not start what an agent stopped on purpose.
The delegate's run was cut off, so it reads as over, and `send_message` resumes its conversation from the recorded `session_id`.
A keyed `create_instance` or `delegate` that repeats the call which made a dormant instance wakes it the same way before it reads its tasks (`McpTools.adoptForReplay`), and a failure there says to repeat that call.
A replay whose task read fails keeps the instance held, with its tasks unread.
A repeated `delegate` is then refused `unavailable` until a read succeeds, since without the tasks it would start a second one; a `create_instance` gets a warning instead.
Every read of an instance's tasks marks them unread from its start until one succeeds (`Tasks.unread`), whichever call reads them.
`adopt_instance` and a replay mark them once they hold the instance, so an adoption or a wake that fails after taking the hold leaves them unread.
The take-back after a restart marks every instance it holds again, before its background read of a running one begins, so a stopped one started outside `isx mcp` is read by its first keyed replay.
A replay of an instance whose tasks are unread reads them itself first.
So does a keyed `delegate` that names the instance, a keyed `exec(background)`, and `start_instance` on one already running, since something outside `isx mcp` may have started it.
The sweep's stop can outlast adoption's 30 s wait for its mark (the stop alone may take Incus's 30 s graceful timeout): reported adopted then, the instance would be stopped under its new holder with nothing saying so.
So an adoption that still finds the sweep's `stopping` mark after the wait holds the instance (it is stamped as the session's) but is refused `busy`, and the repeat starts it once the stop is done.
`list_instances` adds `dormant_since` and `dormant_until` to such an orphan, which stays `state: orphaned`.
Nothing an agent can call changed: the stop is the sweep's, an instance write like its delete.

**A person in the box is a task state.**
Taking over a worker's conversation (`isx shell <instance> --task`, below) is how a person steers a design, so it must not race the coordinator's `send_message`, which runs `claude -p --resume` on the same session.
The task status script runs the same probe and reports the coding agent of the task's own kind that resumes the task's `session_id`, or works in its recorded `cwd` (where `--continue` or the resume picker would find the conversation), excluding processes that carry a task's `ISX_MCP_TASK` marker.
Another kind of agent in that directory cannot resume this conversation, so it does not hold it (#1995).
Nor does one of the same kind there that resumes another session by its ID: that is a person's other conversation, and a reclaim must not end it.
Only a value of the agent's ID shape counts as another session, a UUID for Claude Code and Codex and `ses_...` for opencode (`Presence.sessionShaped`).
A picker search term (`claude --resume fix`) or a session's name can still lead to this conversation, so such an agent still holds it.
What that gives up: a reclaim can end a session resumed by name, which `--take` shows and asks about first.
`task_status` then says `attached`, and `send_message` refuses.
The check is made when a message is sent, so a person joining in the following seconds is not seen; the alternative was every client racing its own `pgrep` before each wake.

**A task leaves `attached` only on an event, never because time passed** (#1995).
`attached` answers two questions.
Is the conversation in use: a leftover `claude --resume` holds the conversation's lock whether anyone types or not.
So a `finished` reported after an idle threshold would let `send_message` through to fail on the lock, or, for a holder matched by its directory alone, run a second agent on the conversation.
Is a person here: that matters only to orphan cleanup, where a wrong yes keeps an instance longer and loses nothing.
So `task_status` reports facts and no verdict: `attached_tty`, whether the holder has a controlling pty, and `attached_last_input_at`, that pty's access time.
The kernel moves that time on input and not on output, at about 8 s granularity.
The probe prints them as their own line kind (`input <pid> <epoch>`), so the readers of its other lines are unchanged.
Leaving `attached` is an explicit act: `reclaim_task`, or `isx shell <instance> --task <id> --take` for a person, which shows the holder's pid and last input and asks first.
One guest exec (`Reclaim.script`) does it all.
It refuses while a run of the task is going, and finds the holder as `Presence` does: for `--take`, or a `reclaim_task` given `attached_pid`, only the pid its caller was shown.
It appends who and when to the task directory's `reclaimed`, sends SIGHUP, and waits up to 10 s for the holder to exit and then for the conversation's lock.
A holder that does not exit is refused as `wrong_state`, and nothing harder is sent: the caller decides what to do next.
Any holder may be reclaimed, with or without a tty.
The conversation stays on disk for `--resume`, so a wrong reclaim costs a person a restart of their agent and whatever they had typed and not sent.
What this gives up: an unattended coordinator still needs a rule for when to reclaim, likely a threshold on `attached_last_input_at`.
A poor one can interrupt a person who is reading and not typing.
That timeout belongs to the coordinator (Sanne/isx-workflow#69), where it is a decision an actor takes and logs, and isx's own state stays a function of what exists in the guest.
A dead ssh client in front of `isx shell` is not visible to isx; sshd's `ClientAliveInterval` on the host covers it.
A silent link to Incus already tears the guest session down (#1996).

**Joining a task is a mode of `isx shell`.**
`isx shell <instance> --task [<id>]` opens the task's conversation instead of a login shell (#1509).
It is the same path as `isx shell` (instance start, container or VM, `agentuser`), with the login shell replaced by the guard below, a `cd` to the recorded cwd, and the resume under the conversation's lock: `flock -n -o -E 213 "$D" claude --resume <session_id>`, or `codex resume <session_id>`, with no `exec`, so the shell stays to report a lock it did not get.
The agent it starts has the argv and physical `cwd` `Presence` looks for, so `attached` holds by construction while the person is in it, and `send_message` stays refused.
A test runs the built command and asserts the probe finds it, so the two cannot drift apart.
`TaskJoin` reads every task directory in one exec as agentuser (`TaskScripts.joinable()`), with no `isx mcp` session, so an orphan's task can be joined; joining changes no ownership and no TTL.
A new verb (`isx join`) was rejected: the task is a property of the instance, and `shell` is already the door a person uses.
`isx mcp join` was rejected too: `isx mcp` is the stdio server an agent runs, and mixing a person's interactive action into it blurs the two audiences.
With several resumable tasks and no id, it prints a table, each row with its ready command, and exits 1: guessing the newest would sometimes land in the wrong conversation.
A task mid-turn, or one systemd cannot say is over, is refused with the last things it did; waiting for the turn to end would race the owner's next `send_message`.
A conversation a person is already in is refused too: the same read runs the `Presence` probe.
That read is a snapshot seconds before the agent starts, so the guest command decides again in the shell that then execs the agent (`TaskScripts.joinGuard`).
It refuses, and exits rather than falling back to a login shell, while any unit of the task is active, systemd cannot say, or an agent isx did not start holds the session or the directory.
Every unit is asked about, whatever `current` says, because `current` is written only after `systemd-run` has started a run.
A refusal waits for Enter on a terminal, so the TUI does not redraw over it.
The host cannot see the shell's exit status (the PTY session ends without waiting for Incus to finalize the exec, about 8 s), so the guard leaves its reason in the task directory under a nonce the host chose (`TaskScripts.joinRefusal`), and `isx shell --task` reads it after the session and exits 1.
These checks are snapshots: on the VM, a `send_message` started 0-0.2 s after a join ran its turn beside the person's agent in 4 of 8 trials, because its presence check comes 170-250 ms before `systemd-run`.
So the conversation has a lock: every run and every joined agent starts under `flock -n -o` on the task directory (`TaskScripts.CONVERSATION_LOCK`), and the second of two that coincide does not start.
A run that finds a person there exits 213 (a value no agent gives, unlike 75) with a line saying why, which `task_status` shows as its stderr; a join that finds the lock taken is refused like any other.
A guest without flock (util-linux) holds no lock, so its runs and joins refuse with that reason rather than run unlocked.
`-o` keeps the lock with flock itself while the agent runs, not with what the agent starts, which could outlive it and hold the conversation after it.
The lock is on the directory, which cannot be swapped for a FIFO that would hold the open (#1080).
A person who resumes by hand (`claude --resume` in an `isx shell`) takes no lock; for them the `Presence` check at `send_message` is all there is, as before.
The read is bounded (10 s, `IncusClient.execProbe`), so a guest that never answers cannot freeze the TUI at the keypress.
So is the read of what a busy task did lately, which `isx shell --task` shows beside its refusal (`TaskJoin.recent`), and it runs no login profile either.
The joined command runs outside the instance's tmux or zmx session (`ShellPrep.withCommandOnly`), since attaching to one that already exists would enter it instead.
Plain `isx shell` on an instance with the `isx mcp` stamp prints one hint line with the command, at the cost of one guest exec; other instances pay nothing.
`task_status.join_command` holds the same host command, so a coordinator relays it verbatim.
The TUI's Shift+F2 does the same, reading the tasks on the keypress rather than while rendering, with a picker for several.
Guest text (the instruction's first line, an agent's recent activity) is printed through `OutputFormat.oneLine`.

**Results stay small.**
The coordinator's context is the scarce resource.
`task_result` returns the report capped (`max_bytes`, default 16 KB) and the event tail only on request.
`get_diff(stat)` is `git diff --numstat` plus `--shortstat` per repository, small and exact, which is what a coordinator needs to keep new dispatches from overlapping work in flight.
Past a bound on its records (`TaskScripts.STAT_MAX_BYTES`), it lists only the whole records that fit and counts the files left out (`stat_truncated`, `files_left_out`), so a task that touched a vast tree still gets an answer, though no longer an exact one (#3281).
The bound leaves room for the largest patch within what isx reads of a task script, which it refuses whole past its own cap.
`ask` on `exec`, `task_result` and `get_diff` goes further.
The text is produced in the instance and piped, there, into `claude -p --model <summary-model> --tools '' --no-session-persistence` in an empty directory with the question, and only the answer (plus what was read: lines and bytes) comes back.
A fresh one-shot rather than the worker's session, which would spend the worker's context and inherit its framing; no tools, because the text is untrusted and may carry instructions; the default model is the alias `haiku`, so a template whose Claude Code maps models elsewhere (Vertex, Bedrock) is followed.
The model has a time limit in the guest (`AskScript.MODEL_LIMIT_SECONDS`), and `ask` on `task_result` and `get_diff` is bounded on the host as well, since no cancel ends those (#3839).
A summary past its limit is answered as failed, and the agent can still read the text itself.
The answer is as untrusted as any output and lossy besides, so the tool descriptions say never to gate a merge on it.

**Fewer calls per tick.**
`wait_any` blocks until any of several tasks finishes, instead of the coordinator polling N tasks in turn.
How it waits is "A wait blocks in the guest" below.
Its longest wait, which is also its default and the longest `task_status` wait, is set by `McpTools.MAX_WAIT_SECONDS`, a minute under Codex's default deadline for one MCP call (#3218).
Codex's clock starts first and progress notifications do not extend it, so a wait as long as that deadline would reach the model as a failed call instead of an answer that nothing has finished.
The registration below raises the deadline only in the entries isx writes, and the margin covers one a person wrote or copied from `isx mcp config`.
opencode waits hours by default, and Pi starts its deadline again at each progress notification, which isx sends every second when asked.
What this gives up: an idle coordinator calls the wait a little more often.
`delegate(skill, args)` runs `/<skill> <args>` so that the brief lives in the instance, versioned with the template, and the coordinator sends a name.
The delegate's permission mode is always passed explicitly (`--permission-mode bypassPermissions`, as isx's managed settings already set).
A headless agent that meets a permission prompt has nobody to answer it.
The refusals it does meet are surfaced from the result event's `permission_denials` in `task_status` and `task_result` instead of failing silently.

**Activity from the proxy (#898).**
"Working", "stuck" and "finished but never reported" look alike from outside: a task is `running` in all three.
Asking the instance costs an exec and reads what the agent says about itself.
The proxy already sees every model call and knows which instance made it, so `instance_activity` asks the proxy instead -- VISION.md's "the proxy is the control plane" applied to its first consumer.
`MitmProxy` counts, per instance, the Messages API creates (`/v1/messages`, and Vertex `:rawPredict`/`:streamRawPredict`; not `count_tokens`, batches, settings or telemetry, which an idle Claude Code keeps sending): requests made and in flight, when the last one started and ended, and the tokens their 2xx responses report in `usage`.
The usage is read off the relayed stream (`ApiActivity.UsageTap`, one SSE line held at a time, a plain JSON body up to 4 MB).
What it holds is parsed in the array holding it, which saves a second copy of up to the bound on the event loop (docs/dev/PERFORMANCE-NOTES.md "The usage tap's JSON body").
A stream reports it in `message_start` and, cumulatively, in `message_delta`, so each field keeps its largest value rather than summing.
Those calls are sent upstream with `Accept-Encoding: identity`, since a compressed answer would hide its usage; a response compressed anyway is relayed and not counted.
A call ends once, on the client response's end or close, so a failed or abandoned call never stays in flight.
The proxy serves the counts as `/activity` on the health port, to host callers only (`isHostCaller`, as `/health`'s pid), a container getting a 404: what its neighbours do is not its business.
Counts live in memory, so every way they can start over must be visible to a client subtracting two reads.
`counting_since` is therefore per instance -- when the proxy created that instance's counters, at the first read or call after it learned of the instance -- not the proxy's start.
A read drops the counters of an instance the registry no longer lists, so those of destroyed instances do not pile up, and the registry can also miss a live one for a moment (an address two instances claim, a listing entry that failed to parse).
A proxy-wide `counting_since` would let a dropped instance's counts start again from zero under an unchanged stamp, and a before/after subtraction would read a wrong or negative spend (found in review of #1052).
With it per instance, counters made again carry a later stamp.
Since only idle counters are dropped -- atomically per key with `begin`, so a call never lands on counters the map no longer holds -- `requests_in_flight` is never undercounted.
A task's spend is the difference of two reads with the same `counting_since`, and nothing else: a read creates counters for every instance the registry knows, so a known instance always carries one.
An earlier rule that also let a first read without one count as zero was unsafe -- counters created after it could be dropped and made again before the second read, and the subtraction would undercount without a sign.
Dropping on a read is also not enough on its own: a hand-named instance destroyed and branched again before anything reads `/activity` would carry on from the old one's counts under its stamp (#1063).
So counters also belong to one incarnation of a name, the instance's Incus `created_at`, which the registry already reads in its listing and keeps beside the address (not in `InstanceAccounts`, which the proxy caches by value).
A call or read naming another incarnation starts fresh counters (and `requests_in_flight` counts that incarnation's calls only).
A call's incarnation is read in the same registry lookup that names its instance (`InstanceRegistry.resolve`, carried in `RequestContext`), so a call is never paired with another instance's `created_at`.
A call and an `/activity` read can still see different snapshots, so each listing the registry parses gets a higher *view*, and counters never go back to an earlier view.
A call identified before the name changed hands is counted nowhere, and a read from an older listing neither replaces nor prunes counters a newer one made, or the two would reset them in turn.
Views, not `created_at`, order them: a rename keeps the instance's own `created_at`, so a name can pass to an instance created before the one that had it.
Per-task baselines kept by the session were rejected: they would not survive the adoption that #898 exists for, and the subtraction is the client's to do.
The contract can grow additively (a `task_id`, other domains) without changing what is there.

**All traffic, by domain (#935).**
Model calls say whether an agent is thinking; a build pulling dependencies, a clone or an open WebSocket is work too, and a coordinator telling working from stuck needs to see it.
So `/activity` also counts every request and WebSocket through the MITM listener, model calls included, on the same per-incarnation counters (and so under the same `counting_since`, pruning and views): requests, in flight, request and response body bytes, and when one last started or ended, in all and per domain.
What comes from no known instance -- the host itself, or an address the registry has not listed -- is counted as `unattributed`, from the proxy's start.
The domain is the intercepted one a request is relayed for: a subdomain reached through dnsmasq's wildcard counts under its closest intercepted parent, and any other name under `(other)`, since the Host header is the guest's to write and a key per made-up name would grow without bound.
A request ends on its response's `bodyEndHandler` or its connection's `closeHandler`, the two handlers nothing else on the path sets (the relay, the cache and the model-call count each set the response's single end and close handlers); an HTTP/1.1 connection answers one request at a time, so its close ends the one in progress.
A model call ends with its request's flow, on the same reading of the clock (`Flow.carries`, #1281): Vert.x runs the body-end and end handlers one after the other, and two readings could put the call's `last_response_at` after the `last_activity_at` of its own domain.
Its own end and close handlers stay as the backstop.
A WebSocket ends on its close and adds its frames' bytes as they pass.
An open stream is in flight for as long as it is open, whatever passes on it -- a WebSocket, or the MCP stream an `--mcp-client` instance holds to `mcp.isx.internal` -- so a reader telling working from idle by `in_flight` looks at the domains, which is why they are kept apart.
Bytes and the last activity move when a request starts and ends, not per chunk: an open stream shows as in flight, which is what stuck detection reads, and the event loop takes one short lock per request rather than one per chunk.
The fields are added, never renamed: `isx mcp`'s `instance_activity` gains `traffic_*` fields beside the model-call ones, and `isx proxy activity` prints both, one record per instance and the unattributed one last (`--by-domain` for one per instance and domain).
The health server answers only `GET` and `HEAD` (405 for anything else) and `/activity` only to the host, whatever the method: it is the one listener every container reaches, so it never gets a write endpoint (next section).

**Task runs in the event log, with an activity (#2428).**
A warm instance does several kinds of work in its life: an implementation, then a round of review fixes by `send_message`, then perhaps a failing check.
A label on the instance books all of it as one thing, so what each kind of work cost is a property of a task's run, not of the box.
`delegate` and `send_message` therefore take an optional `activity`, a tag of the client's own (`implement`, `pr-review`, `review-fixes`), of a name hint's shape (`McpSession.checkActivity`).
isx gives it no meaning, and it belongs to the one run it was given with: unlike `model`, a later turn does not carry it over, or a review-fixes turn would be booked as the implementation.
`isx mcp` writes a `kind: task` line to the proxy's event log when a run starts and when it sees one end (`TaskRunLog`), for commands as well as agents.
The start line is written once the launch returned, with the activity and the incarnation from the read the tool already made, so it costs no Incus request.
Its time is taken just before the launch exec is sent, so a model call the run makes before the exec returns lies inside the run.
The end line is written once per run, by whichever read first sees the run no longer running: a status, a watch, a state probe, the probe of an adoption, or the instance found gone.
It carries the time `isx mcp` saw it, so a call between the run's real end and that moment is booked to the run.
It gives up that precision for no guest timestamp in the log: no other run of the task starts before that moment, and no other agent of the session in that instance.
A session that adopts an instance writes the end of a run it found running; the start line, which another session wrote, is what names its activity.
A session that takes back an instance another session held also writes the end of its own run that ended meanwhile, since the other session may not have looked; when both write one, the reader takes the earlier.
A run that ends unseen, because the session died or nobody asked, has no end line.
The reader books each model call to the run whose start and end enclose it, by instance name and time and by incarnation when both lines carry one (`TaskRuns`, read with the rest of the log by `EventLogReader`).
A start line from a fresh instance carries no incarnation, since its create returned none, so the run takes the one its first call names.
A run without an end is closed at the next start of a run of its kind in its instance, or of another incarnation of the name, else at the last call its incarnation made.
A background command started beside an agent therefore never cuts the agent's run short.
An end seen before the launch returned waits for the start line, so a run's end is never written before its start.
An agent's run takes a call before a command's, since a background build beside an agent rarely calls a model itself.
A call two runs of the same rank enclose, such as two sessions' agents in one box, is booked as `shared`, never split or guessed; one no run encloses is the instance's alone.
A day's sum of calls that the fold left (`model_sum`, #2429) is booked to a run only when its first and last call both lie in that run.
One whose span crosses a run's start or end is booked as `folded`: the fold kept when the day's calls began and ended, not which run made each.
The agent's rank decides first here too: a sum inside an agent's run is the agent's though it crosses a background command's run.
A person working in the box during a run is booked to that run; `attached` transitions could bound that later.
Booking keeps every model call of a read in memory until its end: about 65 ms more on the largest log the proxy keeps (docs/dev/PERFORMANCE-NOTES.md "Reading the event log with task runs booked").
Why `isx mcp` writes the line itself, not the proxy: the proxy cannot see a task's transitions, and the health server is the one listener every container reaches, so it never gets a write endpoint to be told of them.
The line goes into the proxy's own file, appended in one write (`EventLogAppender`), so it rolls with the calls it covers and no join across two retentions is needed.
The proxy's rollover then counts a few hundred bytes too few per run, which moves a rollover by as much.
Rejected: tagging each model call with its task from inside the instance, which needs the cooperation of the agent the proxy exists not to trust (#322), and leaving each client to log its own task table and join it with the event log.

**Structured results for programs (#1010).**
A daemon driving `isx mcp` is a client that is not a model, and it should not have to parse a sentence to find a task id or a state: the wording of those sentences changes in nearly every follow-up.
So every tool declares an `outputSchema` in `tools/list` and returns a matching `structuredContent` object (MCP 2025-06-18), while the text the model reads stays as it was.
The five tools that already answered in JSON print the structure itself, followed by guidance that is not part of it.
Field names are shared across tools (`instance`, `template`, `task_id`, `state`, `exit_code`, `run`, matching the `isx/task_changed` notification).
One word means one thing everywhere: a task's `state` is always from `OutputSchemas.TASK_STATES` (the notification adds `released` and never says `unknown`; `McpOutputSchemaTest` pins both), including a task entry in `list_instances`, which gives the state as the session last saw it, after asking each instance with a task believed running which have finished (one exec per instance, #1278) -- `unknown` when nothing read how it ended, as after a `cancel` (a boolean `running` there would have been frozen at release: once the session knew more, saying it would take a second field for the same fact), a no-op lifecycle call says `already: true` (`stop`, `start`, `destroy`), and a field isx cannot fill truthfully is left out rather than given a placeholder.
Every schema object is closed, and the schemas live in `OutputSchemas`, built only when `isx mcp` lists its tools.
They are a contract, so `McpOutputSchemaTest` keeps a golden copy (a change is a deliberate diff), compiles each one against the 2020-12 metaschema with networknt's validator -- the one the official MCP Java SDK uses -- and refuses a `$schema` naming another dialect, since clients dispatch on it.
`StructuredResults` validates every result the tool tests produce, and one test drives every tool.
A refusal carries **no** `structuredContent` at all.
Its `{code, message, instance?, task_id?}` goes in the result's `_meta` under `dev.incusspawn/error`, with `code` from a small `ToolError.Code` set (`invalid_argument`, `not_approved`, `not_found`, `not_held`, `wrong_state`, `busy`, `limit`, `unavailable`, `task_failed`, `refused`, `internal`), which every throw site names -- there is no default, so a new refusal cannot go unclassified -- and an `IncusException` escaping a tool is `unavailable`, not `internal`.
`busy` also answers a call repeating one with the same `idempotency_key` that is still under way, `not_held` one whose instance another live session holds or is still making, and `invalid_argument` a key repeated for something other than what it made (#1011).
`unavailable` also answers an `adopt_instance` that took a dormant instance but could not start it again, and `busy` one that took an instance the orphan sweep is still stopping (#1028).
The instance is held then, either way, and the retry is the same call, which starts it.
`unavailable` and `busy` are the codes that may succeed on a retry as is (not every `unavailable` does: an instance that cannot do what was asked fails the same way again).
A `create_instance` refused by `BranchFlow.preflight` (a missing credential, a template built with a different CA, the name in use, the proxy down) is `refused`, since the user has to act first, as is an `instance_activity` asked of a proxy older than `/activity` (`ProxyActivity.Outdated`), which answers the same until restarted.
Do not move it into `structuredContent`.
The 1.x TypeScript SDKs validate `structuredContent` against the tool's output schema even on an error result (2.x and the Python SDK do not), and Claude Code ships both generations, so an error object there would turn every refusal into a client-side failure.
`get_diff` reads `git diff --numstat -z --no-renames`, so no file name can forge a record and a rename reports both paths it touched.
Its text is rendered from the parsed structure, with a path holding a control character C-quoted as git quotes it (the structure keeps it verbatim), and `ask` hands the in-guest model git's own quoted, line-based `--numstat`, so no name forges a line in either.
`task_status` adds when the run started and last wrote output, from the mtimes of its `current` and output files in the same exec.

**A wait blocks in the guest (#3745).**
`task_status` with a wait, `wait_any` and the watcher below learn that a task ended from one exec per instance, which returns when the first of its tasks ends (`TaskWait`, `TaskScripts.untilOneEnds`).
A run is a systemd unit, so the guest waits for the unit's main process with util-linux's `waitpid`, and then reads the states by the same rules as every other read.
The alternative was the poll this replaces: an exec in each instance every two seconds, which told the coordinator a second late on average (docs/dev/PERFORMANCE-NOTES.md "Waiting for a task in the guest, against the two-second poll").
The script reads the states before it blocks too, so a wait that finds a task already over costs the one exec.
The first task to end ends the wait, and the other instances' execs with it.
It runs without a login shell, as the other reads of task states do, so a login profile that hangs does not hide a task's end.
Each blocked exec is held by its stdin, which carries nothing: isx closes it when the wait is over or the client cancels, and it closes by itself when isx dies, so no blocked command stays in the guest.
A second exec that kills the first was the alternative, and would leave the command behind when isx is killed.
An instance is polled every two seconds, as before, when its guest has no `waitpid`, when a unit has no main process (a cancel is sweeping), or when no slot is free.
The slots are `Tasks.MAX_BLOCKED_EXECS`, shared by all of a session's waits and its watcher, because each blocked exec holds its connections to Incus for as long as it blocks.
On macOS those come out of the ones the launcher allows every isx process and the person's shells together (design/macos-and-vms.md "The launcher's machine").
A blocked exec also has a time limit, `Tasks.WAIT_EXEC_SLACK` past the time it blocks, since a paused guest does not see its stdin end and would keep the slot for good.
Until that exec returns, later waits poll the instance (`TaskWait.Slots`), so a paused one keeps one slot however many waits follow.
Once the wait is over, each instance is given time for a last answer: as long as any read of task states (`Tasks.READ_LIMIT`) when the time ran out, and the shorter `TaskWait.ANSWER_GRACE_MS` when a task ended, so that a silent instance does not hold up that news for long.
An instance that does not answer in it is not known, whatever it said before: `wait_any` calls its tasks `unknown`, and `task_status` fails as `unavailable`.
What this gives up: those connections, and a prompt answer from the instances past the slots.
The wait records nothing of a task that ended, since it does not know the exit code; the status read or the watcher's round that follows does.
When that status read fails, as with a login profile that hangs, one read without a login shell records the end without its exit code, so that a run that finished is not logged as `lost` once its instance is destroyed.

**Told, for a client that asks (#1014).**
A daemon driving `isx mcp` would rather be told than hold a `wait_any`: `notifications/isx/task_changed` (`{task_id, instance, run, state, exit_code?}`, state `running`, `finished`, `lost`, `attached` or `released`) is sent on every transition.
Server and client both list `isx/task_changed` under `capabilities.experimental` to switch it on; it starts only once the `initialize` response is out.
A client that does not ask -- Claude Code -- gets no notification and costs nothing.
The server only learns task states when asked, so notifying means asking, and an always-on watcher would hold an exec in each instance for messages that are dropped.
`TaskWatcher` keeps the last state it reported per task and the paths that learn one anyway feed it (launch, `task_status`, forgetting an instance), so a transition is reported once whichever path saw it first.
The poller fills in the rest, including a task never reported (adopted) or last reported running (cancelled since): a round runs as soon as one of them ends or is adopted.
Only after such a round that changed nothing does the next one wait out the two seconds, so a task that ended and cannot be read does not make the poller spin.
A cancel in progress must not read as a loss.
It stops the unit, sweeps the task's processes for two seconds and only then records exit 143, and a unit that is inactive with no exit file is otherwise `lost`.
So `cancel` stamps `cancelling-<n>` before the stop.
Every state read calls the run `running` while that stamp is under five minutes old -- still true, its processes are being killed, and the stop alone may wait systemd's 90 s -- so a poll landing in the sweep does not report a change and the client hears one `finished 143`.
A stamp older than that (or from the future) is a cancel that died midway, and the run is lost after all -- once the exit file has been looked at again, since a cancel records its exit before removing its stamp and may finish between a reader's two checks.
Every state read means `status()` too: it now prints the guest's own `RUN_STATE` rather than the raw unit state for Java to interpret, so the rules are written once.
A cancel is also the one path that reports at once, and costs nothing: the watch script rides the cancel's own exec, because `stop_instance(force)` stops the instance straight after and a stopped instance cannot be asked.
An instance the poller cannot exec into (stopped behind the session's back, unreachable) is left until the next slow round rather than costing a failed exec every two seconds.
A round runs `TaskScripts.watch()`, one exec per instance, which reads the exit file again after asking systemd, so a run that just ended is never called lost, and scans for `Presence` only when a finished agent is among the tasks.
Every ten seconds a slow round also looks at finished agents, whose conversation a person may join or leave, and asks whether the session still holds each instance.
No process exit tells either, so that round stays a poll.
The instances of one round and of `list_instances` are asked in parallel, at most `Tasks.MAX_CONCURRENT_PROBES` at once, so a session holding many instances does not send an exec to each at the same moment.
On macOS those execs share the VM's guest connections with the person's own shells.
What one probe threw is thrown once all have ended, as with a single instance, so a failed probe is never read as a finished task.
`unknown` is never reported, as it never changes a recorded state.
A task whose instance is gone is `lost` if it was running (a finished task lost nothing).
One whose instance another session adopted is `released`, whatever its state, because its id no longer works here and calling it lost would claim the run died.
Which of the two is not asked of Incus when the session has already let go.
Every place that drops an instance knows why (`destroy_instance` and a 404 mean gone, another session's stamp means adopted) and the session remembers it, since by the time a poll round asks, an instance destroyed a moment earlier would read as merely not held.
Either is the last word for the task: the watcher tombstones its id, so a `task_status` or poll that read the task just before and reports just after cannot tell the client the session still has it.

**The agent gets `isx branch`, not arbitrary options (#2872).**
Instances are created through `BranchFlow` with `Request.defaults()`: account pins, KVM and resource defaults, no GUI, no inbox.
`create_instance` accepts an optional `network_mode` (`"full"` or `"airgap"`; #2872).
An air-gapped instance gets no network devices and bypasses proxy checks, while PCI and USB passthrough devices are refused before creation.
`create_instance` returns the network mode isx stamped and the instance type.
`list_instances` reads both from the current Incus listing.
An instance without a network mode stamp has `"full"` networking.
The other recognized modes are `"airgap"` and `"proxy-only"`.
An unrecognized stamp, a missing listing entry or an instance still being created is reported as `"unknown"`.
The instance type is `"container"` or `"virtual-machine"`.
The tools show the template's agent capabilities when the mode is unknown.
For an air-gapped instance, the tools omit `delegate_agents` and refuse `delegate` and `ask` because the agent cannot reach a model.
An `ask` refusal comes before running the command or reading the task output or diff.
Repeating a keyed create checks the requested network mode against the instance's stamp.
A keyed `delegate(template)` replay expects full networking and checks the mode before adopting the instance.
A keyed fork without an explicit mode checks against its source's current mode while the source exists.
After the source is deleted, the fork's own stamp supplies the mode for an omitted argument.
For air-gapped instances, replay uses the creation stamp to distinguish a configured instance from an unfinished copy.
The copy request clears the source's stamp so only the new branch's own configuration can supply it.
Template approval lives in `~/.config/incus-spawn/mcp.yaml`, read on every call; a template must be listed, not built from a project-local definition (`BuildSource.usedProjectLocal()`), and built.
Definitions come from `ImageDef.loadTrusted()`, which leaves out the working directory's `.incus-spawn/`.
`isx mcp` runs in whatever repository the agent was started in, and a definition there must not reach an agent's instance even by overriding a parent of an approved template (which would decide, among other things, which credential accounts it gets).
Nothing in the package can write config or definitions; `McpNoWritePathTest` pins that at the source level, so widening it means deleting a line of that test.

**The policy has a file of its own (#1331).**
Every MCP setting lives at the top level of `mcp.yaml` in the host user's configuration directory, with the names, meanings and defaults the `mcp:` section of `config.yaml` had.
That section is no longer read at all: it stays in `config.yaml` as any unknown key does, so a save does not delete what the user wrote, and `isx mcp` and `isx init` say to move it.
Its presence alone, with no `mcp.yaml` yet, makes the policy `Invalid`: the defaults would replace what the user wrote there (a longer orphan grace, fewer instances), so the first session after an upgrade would sweep orphans early and release a coordinator's instances, and `isx init` saving approvals would make the wider policy permanent.
Nothing is taken from the section; it only stops isx guessing.
An empty section (`mcp:` or `mcp: {}`) set nothing the defaults would widen, so it does not count.
A `config.yaml` that does not parse counts the same, since `SpawnConfig.load()` would read it as empty and hide the section.
A coordinator session whose resume meets an invalid policy does not hold any instance until it reconnects, and says so on stderr.
MCP was experimental, so this is a clean break: no fallback, no merging and no migration, because a policy assembled from two files is one nobody can review in one place.
`McpConfig.load()` reads the file on every call, as before.
A missing file or an empty document does not approve any template.
One that cannot be read, does not parse, or holds a key or value isx does not know throws `McpConfig.Invalid`, naming the file; `isx mcp` turns that into a `refused` error for the call that needed the policy, never an earlier policy and never defaults.
Unknown keys are refused rather than ignored because ignoring them drops a restriction in silence: a mistyped `max-instance: 2`, or the old section pasted with its `mcp:` line, would otherwise leave the defaults in force.
Retired keys (`McpConfig.RETIRED`) are the one exception: they restricted nothing that still exists, so they load and are named instead.
Values that were only checked on use (the summary model) are checked at load for the same reason, so a bad one stops every call rather than only the one that reads it.
`isx init`'s step is the only writer, run by `isx mcp setup` too: it writes the file only when an approval changes, owner-only into a temporary file renamed over it (over a symlink's target, so a dotfiles link stays a link) (a session reading meanwhile sees one policy or the other, never a truncated file), and leaves an invalid one alone.
A save applies the approvals the person changed to the file as it is then, read and written under a lock (`McpConfig.changeTemplates`), never the policy read before the questions (#3769).
So a limit edited while the questions waited stays, and a template removed meanwhile is not approved again unless this run approved it anew.
A file that was there before the questions and is gone at the save is not made again: its limits went with it, and the defaults in their place would be wider.
The person who meant to remove it runs setup again.
That is the file's only writer, and it takes the change rather than a loaded policy, so no caller can write an old copy back.
What it gives up: an editor takes no lock, so an edit saved in the instant between the read and the rename is still lost; and a template approved in the file meanwhile stays approved, even when the person answered No to it here, since the answer changed nothing they were shown.
The step lists the approvals the file holds after the save, and after answers that changed none when they are no longer those it showed, so the person sees both.
`isx mcp setup` runs that step alone (#2077), so an agent-driven install (#2072) can end by handing the person this one step instead of all of `isx init`.
The step offers every template that installs a coding agent (`ToolSetup.codingAgent()`), not only those `delegate` can run (#2178).
The agent-driven install builds a template with the installing agent in it, whichever agent that is, and the person must be able to approve it.
A template whose agent `delegate` cannot run is marked create and exec only, so the person knows what they approve.
It needs stdin and stdout to be a terminal (`Prompts.terminal()`), so an agent cannot pipe its own answers in, and it takes no option naming a template.
An agent with a shell can still do what its user can; the command only means the install path never asks an agent to approve anything.
It is a subcommand of `isx mcp` because it sets up exactly what that server serves; bare `isx mcp`, which agents run, is unchanged.
The approvals do not depend on Claude Code (#2078): a person approves templates whichever client they use.
`isx mcp register claude|codex|opencode` (#2189) registers the server through that client's own CLI (`claude mcp add --scope user`, `codex mcp add`, `opencode mcp add`), after removing an `isx` entry it may already have, in Claude's local scope too, which overrides the user scope in its directory.
opencode has no remove command, and its add replaces an entry by that name in its user-wide settings (#2214).
It runs from the home directory, since it also rewrites the `opencode.json` of the directory it runs in.
What this gives up: an `isx` entry in a project's own `opencode.json` still overrides the user-wide one there, and isx does not remove it.
It exists because agents installing isx wrote the registration themselves and got the Linux form wrong: Claude Code twice registered the plain `isx mcp`, which a session from before `isx init`'s root script runs without `incus-admin`, so the Incus socket refused every call.
The command chooses the form (`McpLaunch`), so an agent runs one command per client and never reads a table.
On Linux, when the group database lists the user in `incus-admin` and `sg` is on the `PATH`, the launch is `sg incus-admin -c "exec <isx> mcp"`.
`sg` is a safeguard, never a requirement (Sanne on #2189): Arch-family hosts do not ship it, and there the launch is the plain `<isx> mcp`, with a warning to log in again only when this process's socket check refuses it.
The plain `isx mcp` also re-runs itself under `sg` when the socket refuses it (`GroupContinuation`, #2167), so the wrapper is a second safeguard that also covers a client which starts the server from another session.
The wrapper keeps `incus-admin` as the primary group, unlike `GroupContinuation`'s inner `sg <primary>`, so the entry stays readable; the group is root's equal on the host, so files the server writes under it give its members nothing new.
Init's registration, its advice and `isx init --plan` give the same command (`InitCommand.claudeMcpAddCommand`, built from `McpCommand.Client.CLAUDE`), so the plan no longer suggests a form `llms.txt` warns against.
Any other client is set up from `isx mcp config`, which prints the same launch as the `mcpServers` JSON most clients take, with the resolved `isx` path.
It prints rather than writes because another program's settings file is its own: isx does not know its format's other keys, and an entry it wrote would be one it must also find and undo.
Claude Code, Codex and opencode are different because their CLIs own those files, so isx writes nothing of theirs itself.
The entry holds isx's full path, so moving isx from one install channel to another leaves the client running a path that is gone (#3563).
`isx init`, its plan and `isx mcp setup` check Claude Code's entry and offer to register it again; `isx doctor` checks Claude Code's, Codex's and opencode's and names `isx mcp register`.
They read the clients' settings files and warn only when an absolute path the entry runs is certainly not there, so an entry a person wrote with another command that exists stays theirs.
What this gives up: a local-scope Claude Code entry of a directory other than the current one, an entry in a project's own settings, and one of a client whose command is not on the `PATH` are not checked.
What this gives up: a registration made on a host with `sg` names `sg`, and stops working if `sg` is later removed; `isx mcp register` run again then writes the plain form.
`host-routes:` stays in `config.yaml`: it is proxy routing that a controller without MCP may use, and its template list answers who may reach a service, not which templates an agent may create instances from, so neither list is derived from the other.
The split organizes the configuration; it is not a new security boundary, since both files belong to the same host user.

**Host tools are read on every call, and a coordinator needs a template (#2801).**
A host tool runs a command the user wrote in `mcp.yaml` on the host, so it is the one reach into the host that a coordinator in a box has beyond isx itself.
`tools/list` names the host tools `mcp.yaml` held when the session started, but each call reads the file again and runs the tool as it is defined now (`McpTools.runHostTool`).
A tool removed since is refused, and so is one whose description changed, since the model chose it by the description it was shown; an invalid file refuses every call, as for the rest of the policy.
A coordinator may run host tools only while its scope holds a template (`McpScope.mayRunHostTools`), checked on each call and never at registration, so an approval or a narrowing reaches a running coordinator on its next call.
A coordinator that controls no template has no purpose on the host that a person approved, and its agent reads untrusted text all day.
It is one from a project-local definition or an untrusted lineage, one whose template lists no `control-over`, or one whose `control-over` names no template `mcp.yaml` approves.
The host itself is not limited, since its agent already runs with the user's shell.
What this gives up: a coordinator meant only for host chores must still control a template to run them.

**Forks: prepare once, try N things (#1013).**
A review that builds a PR once and then runs several specialist reviewers wants each in an identical, warm environment -- the built checkout, the primed `~/.m2`, the compiled `target/` -- without rebuilding per specialist or sharing one `target/` and one failure domain.
`create_instance(from_instance)` is `isx branch --from <instance>` through the same `BranchFlow`, which already resolves a branch of a branch: the leaf template from `PROFILE`, the source's account pins on top of the template's, credentials checked against the source's recorded build.
So the trust boundary does not move: the source must be held by this session, its lineage must still be approved and trusted (`TemplatePolicy.requireLineage`, which, like adoption, does not need the template built: a fork copies the instance, not the image), accounts are resolved from policy, and `network_mode` inherits the source's unless specified (#2872).
The source must be **stopped**.
A running instance can be copied, but only crash-consistently (a half-written `target/`, a live lock in `.m2`).
So `stop_instance` and `start_instance` exist, and `stop_instance` is refused while a task runs unless `force`, which cancels the tasks first so none stays recorded as running in an instance nobody can ask.
Having the fork stop and restart the source by itself would pay a restart per fork and hide a state change from the client.
A fork is stamped, counted against `max-instances`, orphaned and reaped like any instance; `configureBranch` drops the `mcp-*` keys it copied, so a fork of a kept instance is not kept.
Two things a copy carries had to be undone: the guest's `~/.isx-mcp/tasks/`, which would let adopting the fork claim the source's task ids, is cleared with one exec after the start (a fork whose tasks cannot be cleared is removed); and the template of an MCP instance is read from `PROFILE`, not `PARENT`, which for a fork names the source instance and made forks impossible to adopt.

**Idempotency keys: repeating a call is safe by construction (#1011).**
A controller recovers from a crash by re-running every intent with no recorded result.
So it needs "did my `create_instance` happen before I died?" answered by the thing it drives, not by a lookup by `purpose` whose race and convention it owns.
`create_instance`, `delegate` and `exec(background)` take an optional `idempotency_key`.
A call whose key already made something gets it back -- the original result shape, rebuilt from what Incus and the task's files hold, plus `replayed: true` -- instead of a second one.
- *The key lives exactly as long as what it made.*
  On the instance it is `user.incus-spawn.mcp-idempotency-key`, stamped by the copy request with the other ownership stamps: host-side config the guest cannot change, and no request of its own.
  On a task it is `~/.isx-mcp/tasks/<id>/key`, which `TaskScripts.list()` reads back, so it survives a server restart, a session replacement and an adoption.
  A host-side ledger would also remember keys past a destroy.
  But the only thing it could add is "that key made an instance that is now gone", to which a controller's right answer is to create again -- which a forgotten key does.
  It would be host state that `McpNoWritePathTest` forbids and that would need reconciling with Incus.
  Every destroy is deliberate (the controller, a person, or the orphan sweep, which already defines an abandoned instance as gone with all it held).
- *Scope.*
  An instance key is matched among the host user's instances (`mcp-owner`).
  A task key is matched only among the session's tasks, and a guest-written key only answers for a call naming its own instance.
  The call that starts a task names the instance anyway, and a user-wide match would let one instance's agent plant a key and capture a keyed `delegate` meant for another.
  `delegate(template)` gets user-wide scope through the instance stamp.
  A replay is decided before the call is compared with what the key made (`McpSession.replayable`): one still being made -- this session's create under way (`busy`), or a live session's (`not_held`, pointing at `adopt_instance`) -- cannot be compared yet, because a copy carries its source's config, its parent included, until it is configured, and a mismatch's advice to use a new key would make a second instance.
  One this session holds is returned as it is.
  An orphan, or one its holder released, is adopted with all of `adopt()`'s checks, tasks included (a running instance whose tasks cannot be read is let go of again and the call refused as `unavailable`: a repeated `delegate` would not find its task and would start a second agent).
  A kept one is refused.
- *The same key asking for something else is refused, not redirected:* another template or source, another instance, a command where an agent was started.
  `name_hint` and `purpose` only describe, so a retry that rewords them still replays -- the reason not to hash every parameter, Stripe-style.
- *Two calls in one session* cannot both make one: the key is registered with the reservation, under its lock, and a second call while the first is under way is `busy` ("call again"), never a duplicate.
- *Two sessions* can: a crashed session's copy that Incus finishes after a new session looked, or two live ones racing.
  A keyed create therefore looks again once its copy exists, and of two instances under one key the one Incus recorded first stays; the other destroys its copy and replays it.
  The order is Incus's `created_at`, then the name, the same comparison everywhere one is chosen (`McpSession.FIRST_MADE`).
  Measured against Incus 6.23: a copy is listed, with the config its request stamped, from the moment its record exists -- while its files are still being copied -- and `created_at` is set then and never changes.
  So if only one of two racing creates sees the other, it was made after the other looked, it is the later of the two, and it gives way: exactly one of them destroys its copy.
  `user.incus-spawn.created` cannot serve: a copy has none until `configureBranch` writes its own, and that value is taken before the write that a reader would see.
  A copy whose session died before `configureBranch` (no `static-ip`, which a copy never carries from its source -- the copy request unsets it -- and which only `configureBranch` gives; never started) is not what a create promises.
  So it never answers for its key, and the orphan sweep removes it.
- *Partial intent.*
  `delegate(template)` whose keyed instance exists without its task (the call was cut off between the two) starts the task there, finishing the intent instead of making a second box.
- *Forks.*
  A copy brings its source's `user.*` config, the key included, and `configureBranch` drops the `mcp-*` keys it did not stamp only once the copy is already listed.
  So `BranchFlow.create` applies the same rule in the copy request itself: every `mcp-*` key of the source the caller does not stamp gets an empty value, which Incus takes as removing it.
  That covers every ownership key, not just this one, at no extra request.

**Exec has no server-imposed time limit.**
How long a build may run is the controlling agent's call: `timeout_seconds` is optional with no default.
What matters is that a command nobody waits for does not keep running: `exec` runs the command in its own session (`setsid`) and records the session id, and a cancelled call kills that session's process tree from a second exec.
That second exec has a time limit and no login shell, so a login profile that hangs cannot keep the command alive.
The run does have a login shell, whose profile may change `HOME`, so both are given one absolute directory for the pid file.
Output is bounded to the tail (`TailBuffer`), which is about the size of a tool result, not about how long a command runs.

**Tasks run as systemd units in the guest.**
`exec(background)` and `delegate` start a transient unit (`sudo -n systemd-run`, each run `isx-task-<id>-<n>`) writing into `~/.isx-mcp/tasks/<id>/`.
The scripts name that directory by its absolute path, never `$HOME`: a launch runs in a login shell, whose profile may change `HOME`, while the task count of another session, the orphan sweep and `isx shell --task` look for the task without one (#3766).
When the kernel kills one of its processes for memory, the rest of the run goes on (`OOMPolicy=continue`): systemd's default would end an agent together with the build it started, before it could report the failure or try again.
They outlive the call, the connection and the session's process; only destroying the instance ends them, and a person can inspect one with `isx shell`.
The files and the unit are the task's state: nothing about a task is kept on the host beyond which session owns it.
Instructions and prompts arrive on stdin and run scripts as base64, so nothing an agent sends is interpolated into a shell.
The unit's cgroup is not where the run ends up: `su -` goes through PAM, which moves it into a user session scope, so stopping the unit left a delegated `claude` running (seen on a real instance).
Every run therefore exports `ISX_MCP_TASK=<id>`, inherited by all it starts, and `cancel_task` signals every process carrying it after stopping the unit.
Unit state is read through `sudo` too: an unprivileged login session in a container cannot reach systemd's system bus, and read directly every running task looked lost.

**Delegation.**
The inner agent is `claude -p --output-format stream-json`, resumed with `--resume <session_id>` for each `send_message`.
The ID is saved only from the `init` event, and only once Claude Code has written that session's transcript (#1866).
A cancelled run used to leave none, since the cancel kills the run script before it reads the events, and the next run then started `claude --resume ""`.
Claude Code fails that at once, with exit 1, no turns and a made-up session ID in its result, which was saved, so every later message failed the same way.
Now `cancel` saves the session itself, a refused resume never replaces the saved ID, and a task without one is not `resumable`: `send_message` refuses it rather than launch a run that can only fail.
A saved session can still go later: Claude Code deletes transcripts older than `cleanupPeriodDays` (30 days by default), and resuming one fails the same way (#1902).
So the status script, the run script and the join guard look for the transcript too, as Pi's resume looks for its session file.
The status script's check is one `ls` in an exec `task_status` and `send_message` make anyway, so refusing costs no extra request.
The appended brief frames the role -- a delegate reporting to a coordinator -- and does not forbid anything: what a delegate can reach is bounded by the credentials the template's proxy account carries, what it does by the instruction.
That is what makes "fix it, don't push" -> review `get_diff` -> "push and open the PR" a controlled flow rather than a prompt-level honour system.
`get_diff` compares against the commit each repository was at when the task started, using a throwaway index so untracked files are included and the instance's own index is untouched.
One agent per instance, because two would clash in one working tree; `delegate(template=...)` gives parallelism instead.

**Per-task profiles (#1012).**
A coordinator spends tokens per kind of work -- a small model for a rebase, a large one for a design -- so `delegate` and `send_message` take `model`, passed as `--model`.
Without it nothing changes: no `--model`, so the template's `settings.json` model applies (`list_templates` shows it as `delegate_model`: the `model` the chain gives the `claude` tool, folded as the build folds it, design/templates.md "A template's entry changes only what it writes").
For opencode and Pi it shows the folded `provider` in front, `<provider>/<model>` (Pi's own name, `google-vertex` for `vertex`), since their runners pass no provider and a gateway's `zai-org/glm-5-3` passed back alone would leave the template's provider (`IncusInstanceBackend.delegateModel`).
The alternative, a template per model, made every profile a build.
A turn budget (`max_turns`, capped by `delegate-max-turns`) was part of it until #1857 removed it with the other delegate policies.
Two bounds:
- *The model is the account's.*
  A model the template's credential cannot use must fail the call, not the task, which would cost a branch and a poll to discover.
  The check (`ModelCheck`) is a one-turn, tool-less `claude -p --model <m>` in the instance, through its proxy account: the same path the task takes, so it answers alike for a model id, an alias (`haiku`, `opus[1m]`) and a Vertex account's naming.
  A host-side list or the Models API would cover neither aliases nor Vertex.
  It costs one tiny request per (template, account, model) per session -- the account being the one the instance's pin, or the configured default, resolves to at the call, so a default changed meanwhile is checked again; a success is remembered, a refusal is not, since the user may fix the account -- and nothing when no model is chosen.
  It runs once the task's slot is reserved (a refusal gives the slot back), so a call refused anyway -- a busy task, a full session -- spends no request, and under `timeout`, since Claude Code retries an overloaded API for minutes while the call waits.
  A fresh instance's pin is the one its branch stamped (`CreatedInstance.accounts`), not read back from Incus.
  On `delegate(template=...)` the fresh instance is destroyed with the refusal, as for any failed start.
  The cache is per template, not per instance.
  Instances of one template share its Claude Code, except one branched before the template was rebuilt with another version, which could resolve an alias differently.
  A pass on the newer one then spares the older one its check, and a model it cannot use fails in its task.
  Keying on the instance would re-check every fresh `delegate(template=...)` instead, the case the cache exists for.
  A chosen model stays chosen for the task's later turns: Claude Code has no flag meaning "the template's own", so going back to it is naming it or a new task.
- *The permission mode is not part of it* (#858): what a delegate may do stays the template's.

`effort` is the other half of a profile (#2547), checked against the levels the selected agent's own flag takes (`DelegateAgent.efforts`) and refused with that list.
Each agent gets it its own way: Claude Code's `--effort`, Codex's `-c model_reasoning_effort=`, Pi's `--thinking`, opencode's `--variant` and agy's `--effort`.
Claude's list holds `max`, which Claude Code keeps for a session alone: a template cannot set it, and a task is one session.
Without one, the agent's own configuration applies, which the template's `effort` wrote.
Claude Code keeps that per model, under `modelSettings.<template model>`, so a task on another model or an alias would find no entry and run at Claude Code's default without saying so.
opencode does the same: the build writes the effort as the variant of agents that name the template's model, and opencode applies it only while an agent runs that model (`OpencodeSetup.agentLine`).
So a Claude or opencode task given no effort takes the template's into its profile, at `delegate` and at a `send_message` to a task that has none (`DelegateAgent.keepsEffortPerModel`, `McpTools.forAgent`).
Codex, Pi and agy keep the template's effort whatever the model, so theirs is left to their configuration.
`list_templates.delegate_agents` reports each agent's template `effort` (`IncusInstanceBackend.delegateEffort`, the same layer as its model) and its `efforts`.
Rejected: one shared list of levels, which would accept for one agent what its flag refuses, so the task would fail instead of the call.

The model passes `McpConfig.isModelName()` (also what `summary-model` must match; it starts with a letter or digit, so it cannot read as an option) and is shell-quoted.
A task's profile is recorded with the task, in `~/.isx-mcp/tasks/<id>/model` and `effort`, where all its state lives, and `TaskScripts.list()` reports it, so an adopting session keeps it.
Read back from the instance, the model is taken only if it is still a model name, and the effort only if the task's agent takes it.
Once adopted, the recorded profile is advisory: the delegate could have rewritten those files, so a later turn that names no model may run on one the coordinator did not choose, shown by `task_status` as the task's.
A turn that names one is always checked, even when it names the recorded one (the account may have changed too); the cache makes the repeat free.
That is no escalation: the guest can run `claude --model` itself through the same account.

**A coordinator in a box (#915).**
The coordinating agent runs untrusted text all day -- reports and triage lines come out of the boxes it drives -- and on the host it acts with the user's shell and the user's `gh` login.
So it may run in an isx instance instead, holding only that instance's credentials (a bot's), with the MCP tool list as its only reach into the host.
The pieces, and why each is the way it is:

- *Who may call: a stamp the user sets.*
  `isx branch --mcp-client` stamps `user.incus-spawn.mcp-caller` on the branch it makes (`mcp-client` was the name proposed, but that key already holds the client's display name).
  The TUI's branch dialog has the same grant as its MCP control box (#1811), not offered on an Airgapped network: a person at the TUI is the one who would type the flag, so it needs no gate of its own.
  Whether a branch coordinates is a property of its kind, so a trusted template can make it the default (`coordinator: {control-over: [...]}`, #1812), beside `gui:` and under the same rules: never from a project-local definition or a source built with one (#765), never baked into the image (it is not fingerprinted, and builds clear the grant), and an airgapped branch goes without it with a warning rather than a refusal.
  `--no-mcp-client`, or unticking the box, which starts from that default, opts out.
  Unlike GUI, the dialog always sends the box's value rather than leaving an untouched box to the default: a capability grant is what the person saw, not what the source says at Enter, which a rebuild meanwhile may have changed.
  So the dialog gives the project-local note in the box's row, and `create` gives it only for a choice left to the default: an explicit no, `--no-mcp-client` or `isx mcp`'s own request, needs no reason.
  Which tool launches a branch does not change it (Sanne on #1869): `isx branch --owner orca`, Orca's recipe, gets the template's default like any branch, and only the person's explicit choice overrides it, which for Orca is the template the recipe names.
  The block is named for the kind, `coordinator:`, not the protocol, and Sanne chose its shape on #1869: `isx-control-capability` is the switch and defaults to true exactly when `control-over` lists a template, so a template that says what its coordinators control needs one key, and an explicit `false` beside a list is warned of at load as the likely mistake it is.
  The nearest layer whose `coordinator:` says either decides alone, so a child never pairs its parent's list with its own switch.
  The default is read only for a built template (`type` base or project) whose lineage is trusted, never for an instance that merely shares a definition's name.
  `BranchFlow.Request` carries the choice, null for the default, and `preflight` mints a fresh grant per branch into the request's `extraConfig`, replacing or stripping any a caller put there, so both front ends get the stamp and the check below from one place and cannot drift.
  `Request.defaults`, the MCP path, says no, so a template's default never lets a coordinator make another.
  `BranchFlow.preflight` refuses the stamp on an airgapped branch (`mcpClientUnreachable`) before any Incus request, so no caller can make a coordinator that cannot reach its endpoint.
  It is an `mcp-` key, so `configureBranch` drops it from every copy: `isx branch --from coord` makes an ordinary instance, and so does an agent's fork.
  The MCP create path refuses it outright (`IncusInstanceBackend.branch`), so a coordinator cannot make another one.
  Like account pins it is the user's act, never an agent's: a guest can read its own `user.*` keys, never write them.
- *How a caller is known: address and secret.*
  The proxy already identifies instances by source address (`security.ipv4_filtering` makes that trustworthy), and #934 added the per-start secret for exactly this kind of host-side service.
  The proxy (`InstanceRegistry.identifyWithLineage()` and its `mcpCaller()`) admits a caller only when the address, the secret in `X-Isx-Instance-Secret` and the stamp all name one instance, read from the listing the proxy makes anyway.
  A refusal is decided before the body is read, and a refusal right after a start is worth one throttled refresh, as for `identify()`.
  A bearer token issued to the box (#859's sketch) was rejected: it is a secret the box would hold for good, where the start secret is useless from any other address and dies with the start.
- *Where it is served: by the proxy, as a name.*
  `mcp.isx.internal` is a built-in intercepted domain, so bridge DNS sends it to the gateway, the 443 redirect to the proxy, and it works in proxy-only mode, whose rules allow only the gateway.
  No new port, and no new service to install on either platform.
  `.internal` is reserved for private use, so no real host answers to it; the proxy answers it itself and never relays it.
  A request is claimed when either its `Host` or its TLS name is `mcp.isx.internal`, and served only when both are, else 421, as for a host route.
  A connection opened for a credential domain then cannot carry a request to `isx mcp`, nor the reverse.
  More than one `Host` or secret header is a 400, as for a host route, so the secret checked is the only one the request carries.
- *What serves it: a host `isx mcp` per instance.*
  The MCP server lives in the CLI, which the proxy (a separate binary, the only one with Vert.x) cannot run in process; moving it would move most of `cli` into `common`.
  So `McpBridge` speaks MCP's Streamable HTTP and runs `isx mcp --caller-instance <name>` per session, bridging each POSTed message to a line on its stdin and each line back to the POST that asked.
  It matches an answer by the id the bridge gave the request, and answers the POST under the client's own id.
  A message is passed on as the bytes it came in with only its id replaced (`Jjq.parseForeignLazily`), since a message may be megabytes and a POST is handled on the event loop every other connection waits for (docs/dev/PERFORMANCE-NOTES.md "The MCP bridge's messages").
  What the process is sent goes through `Jjq.toJsonLine`: jjq accepts a raw newline inside a string and writes it back as it was, which would start a second message, past the bridge's ids and bounds.
  Anything else (notifications, and `isx mcp`'s own requests to the client) goes to the GET stream.
  While no stream is open, at most `MAX_BUFFERED` of these lines are kept for one, the oldest dropped first.
  A request of `isx mcp` dropped this way is answered to it with an error, so its tool call does not wait forever.
  The `isx` is the one beside `isx-proxy`, else `~/.local/bin/isx`, else PATH.
  The child re-checks the stamp before serving.
  A request is answered as an event stream with a comment every 30 s, below the MITM server's 120 s idle timeout, because `exec` has no time limit.
- *What waits for the process is bounded.*
  The process reads its stdin one line at a time, and the proxy answers a notification 202 as soon as it is queued, so a guest posting faster than the process reads would grow the shared proxy's heap until every instance lost its proxy.
  So a session holds at most `McpBridge.MAX_QUEUED` messages, and `MAX_QUEUED_BYTES` of them, that the process has not read, and at most `MAX_PENDING` requests waiting for answers.
  A message past any of these bounds is answered 429, and nothing of it is queued, except a `notifications/cancelled`.
  Bodies still arriving count too: an instance's POSTs hold at most `MAX_QUEUED_BYTES` of body between them while they are read, so many slow uploads at once cannot grow the heap either.
  A POST whose body would pass that bound is answered 429 with `Retry-After` before its message is read, whatever the message is.
  What it gives up: a response to a request of `isx mcp` refused there is never seen as one, so `isx mcp` is not sent the error `RESPONSE_REFUSED` sends.
  `isx mcp` sends its client no requests today, so no tool call waits on one; one that did would wait until the session ends.
  A backlog the process has not read adds `Retry-After` and too many waiting requests do not, since a request waiting for its answer may hold its slot for as long as its tool runs.
  A response, a `notifications/cancelled` or `notifications/initialized` may pass both bounds by `RESERVED_QUEUED` and `RESERVED_QUEUED_BYTES`, since each frees what waits rather than adding to it.
  A `notifications/cancelled` whose body was read is always answered 202 and frees its request's slot, since sent again it would find no request waiting.
  One the reserve has no room for is logged and never reaches `isx mcp`, so that request's tool runs on until it ends.
  Only a response to a request `isx mcp` sent counts as a response, since the bridge records the ids of those; any other is answered 202 and dropped, as `isx mcp` would drop it.
  A response that does not fit even the reserve is answered 429 (`RESPONSE_REFUSED`), and `isx mcp` is sent an error for its request in its place, past the bounds, so its tool call does not wait forever (#3102).
  That error is as small as the id `isx mcp` wrote and each request is answered once, so what passes the bounds is no more than `isx mcp` asked.
  What it gives up: the client's answer is lost, and the tool call that asked fails instead of retrying it.
  A request frees its slot when its POST's connection closes or when the client cancels it, a cancelled POST ending with no response, so requests isx mcp never answers do not lock the session out.
  429 rather than 503, because the backlog is the caller's own: its session alone has one process, and other instances are not slowed.
  What it gives up: a coordinator that sends many large messages at once gets some of them refused, and must send them again.
- *An abandoned or duplicate request is never left waiting.*
  A POST whose connection closes is cancelled in `isx mcp` with the `notifications/cancelled` its client would have sent, so an `exec` nobody waits for does not keep running.
  MCP's Streamable HTTP says a disconnection should not by itself cancel a request, so that a client can resume the stream; the bridge gives no event ids to resume from, so the answer could never reach anyone.
  A request whose id is that of one still waiting is answered 409 and not sent, since the answer could reach only one of the two POSTs and the other would wait outside `MAX_PENDING`.
  What it gives up: a coordinator whose connection drops during a long `exec` loses the command as well as its answer.
- *An answer reaches only the request it was written for* (#3107).
  The bridge forgets a request as soon as its POST is abandoned or cancelled, while `isx mcp` may already have written that request's answer.
  A client request reaches `isx mcp` under a new id of the bridge's own, and its answer goes back under the client's id.
  So when the client reuses an id, the old answer finds no request waiting for it and is dropped.
  Keeping the client's id reserved instead would not work, since `isx mcp` never answers a request it cancelled.
  The client's `notifications/cancelled` is passed on under the bridge's id, and only while its request still waits.
  The ids of the requests `isx mcp` sends the client are not rewritten.
  What it gives up: the ids in `isx mcp`'s own log are not the ones the client sent.
- *One process per instance.*
  A new `initialize` from an instance ends its previous process first (SIGTERM, then SIGKILL after 10 s) and only then starts the next.
  A process the bridge already ended, by a `DELETE`, a lost `mcp-caller` stamp or a client that left its `initialize`, may still be releasing its instances, so the next waits for it to exit too.
  Two processes serving one instance session would each count only the instances in their own registry against `max-instances`: a coordinator could multiply its cap by opening connections.
  What it gives up: an `initialize` after an ended session can wait the grace and a few seconds more before it is answered.
  That wait holds up only the instance's own starts: other instances' `initialize` and the proxy's stop do not wait behind it.
  A client that left its `initialize` is noticed only when the proxy sees its connection close before the answer is written (#3765).
  After that the proxy cannot tell it from a client that read the answer and then closed its connection, which may still use the session.
  So that process stays, unused, until the instance's next `initialize` ends it, or until the instance is gone or loses its stamp.
- *One start at a time per instance, and one waiting* (#3628).
  A start holds a worker thread for as long as the previous process takes to end, and TLS handshakes and cache disk work of every instance run on the same workers.
  So while an instance's `initialize` starts, its next one waits without a worker, and any further one is answered 429 with `Retry-After`.
  One that waits loses its place when its client leaves, so a client that gave up and tries again is not refused because of its own earlier request.
  What it gives up: when three or more agents in one instance connect at the same moment, some must send their `initialize` again.
  isx's stdio bridge, which Codex and Antigravity CLI use, does so by itself for a bounded time (`INITIALIZE_WAIT_SECONDS` in `isx-mcp-bridge.cjs`), and a call after a renewal that failed tries to renew again.
  A build writes that bridge into the image, so an image built before this keeps the one that gives up.
- *The session is the instance -- this one, not its name.*
  `mcp-caller` holds a random grant id (`Metadata.newMcpCallerGrant()`, 128 bits), and `SessionId.ofInstance()` stamps `instance:<name>:<grant>` as the holder.
  The name alone would let a coordinator destroyed and recreated under the same name take over its predecessor's workers: hold them again, stop their orphan clocks and count them against its cap.
  Incus's own `volatile.uuid` would do as well but is not among the `user.*` keys every read here already carries; the grant costs nothing.
  It is not a secret (the guest can read it), since who calls is settled by address and per-start secret.
  The session is alive while the instance exists and carries that grant (`CallerLiveness`: one read per instance, remembered 5 s; a failed read counts as alive, so it never orphans anything) -- running or stopped, because a coordinator box being restarted has not let go of its workers.
  So nothing is released when a connection ends (`release()` does nothing for it), and a new connection takes back what the instance holds (`McpSession.resume()`, one listing before the first tool call so the cap counts them, then the running ones' tasks in the background) -- only what `adopt` would take.
  A take-back that fails (`mcp.yaml` refused, Incus unreachable, `isx init` not yet run) is tried again before every tool call until one succeeds (`McpMain.takeBack`, #1514), never left to a reconnect, and the call fails with its error meanwhile: the stamp says the session holds them, so no other session lists them as orphans, and a call run without them would neither list them nor count them against the cap.
  An instance whose template is no longer approved is released instead, its `mcp-orphaned` stamp naming the session (`Orphans.releasedByHolder`), which every session counts as an orphan though the holder lives on.
  So withdrawing approval reaches a coordinator as it does a host session that ends.
  Once the coordinator is destroyed or its stamp removed, its workers are orphans like a dead process's, and the proxy ends its session at the next keepalive tick.
  Older isx versions read an `instance:` stamp as unparseable, which they treat as held.
- *What it may control: two consents (#1812).*
  A coordinator may use a template only when both `mcp.yaml`'s `templates:` and its own template's `coordinator.control-over` list it (`McpScope`).
  The two files answer different questions: the definition says what this coordinator is for, and `mcp.yaml` which templates any agent may ever touch.
  Isx instances are not only for agents, so a template holding secrets the person never lists in `mcp.yaml` stays out of every agent's reach, whatever a fetched or edited definition says; and a new coordinator template for templates already approved needs no second edit.
  Neither list can widen the other.
  Deny by default, with no fallback to the global list: no `coordinator.control-over`, a missing or project-local definition, or an untrusted lineage gives an empty scope, so a forgotten list is a warned refusal rather than silent access.
  The scope is keyed on the leaf template, judged by the same `InstanceRegistry.lineageOf` host routes use (#936), read once per session; the definition is read live from the trusted layers on every call, never stamped, so an edit reaches a running coordinator at once and nothing goes stale.
  The nearest layer whose `coordinator:` sets either key decides alone, as it decides the default: its list replaces its parent's, so a child never silently widens a parent's scope, and the coordinators of a child that sets only `isx-control-capability` cannot control any template until it lists some.
  Everything that asks which templates a session may use asks the scope: `list_templates`, `create_instance`, `from_instance`, `adopt_instance` and the take-back's release rule, so narrowing either list releases the workers it no longer covers.
  Each mismatch is said by one function, naming the list, file and key to change, wherever it surfaces: `isx branch` and the TUI branch, a refusal and `list_templates`' `scope_note`, the session log, `isx doctor`, and the TUI's instance details; `isx list` shows only `mcp_client`, since it loads no definitions.
- *The workshop route: a second capability, never shared with the first (#3337).*
  An `isx workshop` instance runs an agent that proposes template changes, and reaches a server of its own at `https://mcp.isx.internal/workshop`, which runs `isx mcp --workshop --caller-instance <name>`.
  The host stamps `user.incus-spawn.workshop-session` on it when it branches it, holding the session's id (`Metadata.newWorkshopSession()`, 128 random bits), which also names the session's staging directory.
  The proxy admits a caller there by the same address, secret and macOS secret-alone rule as `/mcp`, with `InstanceRegistry.Identified.workshopSession()` in place of `mcpCaller()`.
  Each route admits only its own stamp and refuses the other's (`McpBridge.Route.admits`): a coordinator never reaches the workshop server, and a workshop instance never gets the coordinator's tools, which branch, exec in and destroy instances.
  An instance holding both is refused on both routes, and `BranchFlow` never makes one: a workshop branch takes no coordinator default, and asking for both is refused.
  The child re-checks too: `isx mcp --caller-instance` refuses a workshop instance whatever its grant.
  Each route is its own `McpBridge`, so its sessions, its bounds and its one process per instance are apart from the other's, and a session id from one route is unknown on the other.
  A workshop bridge session belongs to the workshop session id that opened it, not to the instance's name.
  Once the stamp is replaced or removed, its `Mcp-Session-Id` is unknown, and the next keepalive tick ends its process (`Route.stillAdmits`).
  The `isx mcp --workshop` child is given only the name, so it binds itself to the id it reads from the instance's metadata.
  Like the grant, the stamp is an ownership key that no copy carries, the MCP create path refuses it, and a build clears it.
  What it gives up: a second bridge in the proxy beside the coordinator's, and a workshop agent that cannot also coordinate.
  What it gets: the separation needs no new port, service or long-lived guest token.
  `coordinator:` is an object so per-caller limits can join it later as keys that only narrow `mcp.yaml`'s global values, the same intersection.
  It is deliberately apart from #1720's `drivers:`: that names host programs already running as the user with the full CLI, a guard rail on `isx destroy`; this restricts guests the proxy identified, a security boundary, and merging them would give `isx mcp` a reason to read `config.yaml`.
- *How its Claude Code, Codex, Pi, opencode or Antigravity CLI finds the server: registered from the stamp on every start (#1182).*
  Branching with `--mcp-client` is the only per-instance act.
  The exec that delivers each start's secret (`InstanceSecret.GUEST_SCRIPT`, root in the guest) also gets `ISX_MCP_CLIENT` (`InstanceSecret.guestEnv(secret, mcpCaller)`), which every start path reads from the instance it already holds, so it costs no request.
  `McpClientRegistration` compares it with a root-owned marker in the rootfs (`/var/lib/isx/mcp-client-registered`, holding a digest of the entry it registered, `ENTRY_VERSION`, so an isx that changes the entry re-registers existing coordinators on their next start), and checks that Claude Code's own config still holds the entry (`configHasEntry`, so an entry the agent removed comes back; root reads that agent-owned file through `timeout -k 1 2 head -c 16MiB`, since the agent may swap in a FIFO or a vast sparse file and the readiness exec's limit, `IncusClient.READY_SCRIPT_LIMIT`, is far longer -- a read cut short answers "no entry", which costs a re-registration, never a hang).
  A copy gets one removal attempt, whatever it answers: an entry it cannot remove cannot reach the MCP server without the stamp, and retrying it would cost every later start; only when either says otherwise, sets or deletes the `isx` entry of `mcpServers` in `~/.claude.json`, the user-scope entry `claude mcp add-json --scope user isx` writes, and updates the marker.
  The edit is bash, run as the agent, keeping every other key (`CLAUDE_EDIT`, #3380): each Claude Code command is a full start of Claude Code, two on a coordinator's first start, on the path to the person typing.
  The base image has no awk, Node, Python or jq, and `claude` is a native binary, so the edit works on lines with bash's builtins, and only on the layout Claude Code and the build both write: two spaces per level, one key per line.
  A file laid out otherwise is left to Claude Code's own `claude mcp add-json` and `claude mcp remove`, as before.
  The edit takes the lock Claude Code takes for its own saves, the directory `~/.claude.json.lock`, and Claude Code reads the file again under it before it writes, so a Claude Code running meanwhile keeps the entry.
  A lock still held after two seconds is left to Claude Code's commands too.
  What this gives up: isx depends on that layout where it used Claude Code's command; the build already writes the file (`ClaudeSetup`), and the fallback keeps an unexpected layout working.
  So the registration is the standard one (`claude mcp list` and `/mcp` show it, and every way of launching Claude Code finds it), a steady-state start runs no Claude Code at all, and a reboot isx did not do does not change the registration.
  Nothing is inherited for good: a copy of a coordinator carries the registration until its first isx start, which a branch always is, removes it.
  Only `1` switches it on; a missing or unknown value removes, so a start path that forgot to say would fail closed.
  `claude` lives in the agent's home, where the agent can replace it, so the script runs it and the edit as the agent and never as root; the marker is root's, so only the script decides what isx believes it registered.
  The registration is not the capability -- the proxy still checks address, secret and stamp -- so one left behind or added by hand cannot reach the MCP server.
  The secret rotates every start while the registration is written once, so the entry carries a `headersHelper` that reads `/run/isx/instance-secret` by its absolute path: a `claude -p` under a systemd unit never read the login profile that names it.
  Codex registers the stdio bridge with `codex mcp add isx` so it can read the current header from the secret file on each request.
  Its marker is `/var/lib/isx/mcp-client-registered-codex`.
  Its config check looks for the endpoint in the `mcp_servers.isx` table because a custom bridge may already use the same endpoint under another name.
  Codex ends every MCP call at its own default deadline, which progress notifications do not extend.
  A foreground `exec` that outlasts that deadline is cancelled by Codex and killed with its work.
  So the registration adds `tool_timeout_sec` to that table, set by `McpClientRegistration.CALL_TIMEOUT_SECONDS`: longer than any wait, and than most commands.
  `codex mcp add` has no option for it and drops it when it rewrites the table, so `CODEX_TOOL_TIMEOUT_SCRIPT` writes the line after each add, and the config check also requires the key, so a start repairs an entry a hand-run add replaced.
  `isx mcp register codex` runs the same script on the host.
  Antigravity CLI ends a call after three minutes unless the server's entry sets `timeoutSeconds`, so the entry isx writes for it sets the same value there.
  What this gives up: neither agent ends a hung isx call by itself any longer; cancelling the call still ends it, and isx kills an `exec`'s commands when it is cancelled.
  In Antigravity CLI the value also replaces its limit of five minutes for connecting to the server and listing its tools, so it waits as long for a server that never answers.
  Pi gets the same treatment, beside Claude Code and independent of it, so a coordinator may run either.
  The script runs `pi mcp add isx` with the URL and an `X-Isx-Instance-Secret` header whose value is `!cat /run/isx/instance-secret`, which Pi runs on each connection, so it too reads the current secret.
  It has its own marker (`/var/lib/isx/mcp-client-registered-pi`, `PI_ENTRY_VERSION`) and config test (`~/.pi/agent/mcp.json`), so a template with only one of the two agents leaves the other's marker absent.
  Whether an agent is there at all is root's `[ -x ]` along the PATH `isx_as_agent` runs it with (`onAgentPath`), never a process: a coordinator with one agent asks about the other on every start, and a `runuser` for that costs a few milliseconds each time.
  The test only stats the path, so nothing the agent puts there can block root; a binary root sees as executable and the agent cannot run just fails its command, leaving the marker as any failure does.
  `pi mcp add` replaces an entry by that name, so unlike `add-json` it needs no removal first.
  Codex and Pi keep their own commands: `codex mcp add` is a native command that does not start a session, and Pi's `mcp.json` layout is Pi's own.
  Pi's entry is `--exposure direct`: Pi's default, `codemode`, declares no tool to the model and reaches them only from scripts, while driving isx is a coordinator's main job and the set is small.
  opencode is reconciled the same way, against its own marker (`mcp-client-registered-opencode`, `OPENCODE_ENTRY_VERSION`) and its config, `~/.config/opencode/opencode.json`.
  opencode has no command that removes a server, and its `mcp add` cannot turn off OAuth, so a short Node script run as the agent sets or deletes `mcp.isx` in that file (`OPENCODE_EDIT`).
  It parses the file as JSON, which is what the build writes; a file a person gave comments is left as it is, and its marker absent, so the next start tries again.
  The entry's header is `{file:/run/isx/instance-secret}`, which opencode reads when it loads its config, once per process, since it has nothing that runs per connection.
  That gives up two things: an opencode started before a rotation would keep the old secret, and opencode does not start at all while the file is missing.
  Neither costs in practice: a rotation is the start of a stopped instance, which no process outlives, and every way into the instance through isx or `ssh` delivers the secret first (#1975).
- *A workshop instance's agents find the workshop server the same way (#3339).*
  The same exec also gets `ISX_WORKSHOP`, `1` when the instance holds a `workshop-session` stamp, read from the instance the start already holds, as the grant is.
  The script reconciles a second entry in each agent from it, named `isx-workshop` at `https://mcp.isx.internal/workshop`, with markers of its own (`/var/lib/isx/mcp-workshop-registered` and one per agent), so neither entry's reconcile ever touches the other's (`McpClientRegistration.Server`).
  A copy of a workshop instance holds no stamp, so its first start removes the entry, as a coordinator's copy loses `isx`.
  Both names are reserved: a tool's MCP server may not take either (`McpServer.problem`).
  What it costs a start of any other instance: a few more of root's file tests, and no process.
- *The playbook is served, not installed.*
  `isx mcp` offers the coordination workflow (create, delegate, `wait_any`, `get_diff`, review, destroy; limits; orphans) as an MCP prompt, `coordinate` (`McpPrompt`), which Claude Code shows as a slash command; `INSTRUCTIONS` stays the tool contract every client reads.
  A skill file in the rootfs was rejected: copies would inherit it, and it would drift from the server it describes, where a prompt exists only where the server is reachable and changes with it.
  `McpPromptTest` fails if it names a tool the server does not have.
- *The branch checks the result.*
  After the start, `isx branch --mcp-client` runs one `initialize` and one `tools/list` from inside the guest against `mcp.isx.internal` (`McpClientCheck`: curl, with the secret in a root-only header file, never on a command line), ends that session, and prints the server's version and tool count or why it was not reached -- and whether Claude Code's own user config (`~/.claude.json`) or Pi's (`~/.pi/agent/mcp.json`) or opencode's (`~/.config/opencode/opencode.json`) holds an entry for the endpoint, by the same tests the reconcile makes (`ANY_CONFIG_HAS_ENTRY`), read as a file because `claude mcp get` connects to the server and can hang.
  A reachable endpoint with no registration is the very failure #1182 was filed for.
  What the guest returns (curl's errors, the server's version) passes through `OutputFormat.oneLine` before it is printed.
  It is a warning, never a failure: the branch is made either way, and the user sees a coordinator that cannot work while still there to fix it.
  One exec, only for `--mcp-client` branches, the dialog's included.
- *A first coordinator is a ready definition, not a feature (#2079).*
  From a fresh install the shortest path is four commands (docs/MCP.md "From a fresh install"): `isx templates new tpl-coordinator --from -` with a definition the page gives, a build, `isx mcp setup` and a branch.
  The definition is a child of the Quick Start's `tpl-agent` that lists it under `control-over`, so the coordinator inherits Claude Code and its default action, and every start registers the server.
  It is a page's block rather than a built-in template: built-in templates are being retired (#1195), and a fixed one could only name a worker isx guessed at.
  It is not an option that fills in `control-over` either (#2076 dropped single-field options), and the two consents stay exactly as they were: the definition's list, and the person's approval in `mcp.yaml`.
  `CoordinatorFromFreshInstallDocsTest` runs the page's own definition through `isx templates new --from` and checks the coordinator it makes controls `tpl-agent` once approved and nothing before.
  The one hint isx adds is where a coordinator cannot control any template because its template lists none (`isx branch --mcp-client` on a plain template, say): that warning names the page.

The tool contract is the stdio one, unchanged: the same tools, approved templates, `mcp.yaml` limits and audit log, the session's host-side stamps (`mcp-cwd`, `mcp-client-pid`) simply absent.
Out of scope: gating outward actions such as pushes at the proxy (the complement to this), and reaching Incus on another host.

**The audit log rolls over at a size.**
`mcp.log` gets one line per tool call, and a coordinator that polls runs for months, so a file that only grew would fill the host's disk.
`McpAuditLog` appends through `RollingLog` (`common` `util/`): at `MAX_FILE_BYTES` the file becomes `mcp.log.1`, each older one moves up a number, and the one at `KEPT` is replaced by the one moving onto it.
Several `isx mcp` processes append to it at once, so a rollover takes a `HostLock` on `mcp.log.lock` and rolls only if the file is still full under it.
Without that, two processes that found the file full together would each roll it, and the second would move the fresh file over the full one the first had just rolled, losing the newest older file.
With it, no line is lost.
The lock costs only the call that finds the file full, once per full file, never the others: a lock per tool call would cost every call a file lock.
Where the lock file cannot be locked at all, `HostLock` degrades with a warning and that race is back.
A caller that finds the lock held does not wait for it: the holder is rolling the file, so the caller appends its line and leaves the rollover to it.
So a process stuck while holding the lock costs no call a wait, at the cost of a file that grows past its size until that process ends.
A rollover that fails, on a file it cannot move, warns and appends to the full file the same way, keeping its line.
Each file replaces the one above it, so a rollover that failed halfway and is retried by the next call finds the gap it left and removes no older file.
Each line opens the file for append, reads its size from that open file and closes it after writing.
A file kept open between lines would cost fewer calls, but once another process rolled the file it would write into `mcp.log.1`.

## Agents driving isx over MCP

`isx mcp` exposes a deliberately narrow surface: approved, trusted, built templates only; each instance usable only by the host user's session holding it (another session of that user must adopt it first, never another user's); no host command execution and no host file access; results returned as text.
It runs as the user, so that boundary holds for the MCP tools, not for an agent that may also run `isx` or edit `~/.config/incus-spawn` through its shell.
`docs/MCP.md` gives the Claude Code permission rules that close that path.
Text coming back from an instance (command output, a delegate's report, a diff) is produced inside the sandbox and may try to instruct the host agent; tool descriptions say to treat it as data.
The same holds for `ask` answers, which a model wrote after reading that text: the summarising Claude Code gets no tools, so injected instructions cannot make it act, only mislead, and its answers are never a basis for merging.
A delegated agent can do anything its template's credentials allow, which is why those are the user's choice per template and not the agent's.
A coordinator in an instance (`isx branch --mcp-client`, #915) closes the shell path altogether.
Its only reach into the host is the tool list, granted by a stamp the user sets and no copy inherits, and checked by address, per-start secret and stamp together.

Idempotency keys (#1011) add no capability: a replay goes through `requireOwned` or `adopt()`, never around them.
What a controller must know: a replay naming another instance (or template, or kind of task) than the call that used the key is refused, not redirected, so a controller that picks the instance at run time must record that choice as part of its intent; and a key whose instance was kept is refused, the one outcome to handle by looking the instance up rather than retrying.
Task keys are written inside the guest and so are untrusted: they are read only if they match the key charset, exactly, and answer only for a call naming the instance that holds them.
An agent there could plant one, which misdirects a keyed call on an instance it already controls; and, while this session holds that instance, it could make a keyed call naming another instance be refused as a mismatch -- a refusal, never a capture.

## External orchestrators: owners, start, stop and destroy

Tools that orchestrate coding agents (Orca, herdr, Coder Mux and others) want a disposable machine per task (#1720).
They fall in two kinds, decided by what the tool can do, never by the user.
One has lifecycle hooks: it runs a command to create a machine and another to destroy it, and isx must be drivable from outside.
The other only keeps a list of SSH machines, and isx must register its instances there; that half is a tool's host integration, a later change.

The first kind needs four operations and an SSH target, and isx already had every piece except the commands.
`isx branch --owner <name> [--owner-id <id>]` stamps `user.incus-spawn.owner` and `owner-id` on the copy request.
They are ownership keys (`Metadata.isOwnershipKey`), as `isx mcp`'s are: the copy request unsets them and `configureBranch` drops them, so a user's branch of an orchestrator's instance is the user's from its copy on.
The name is a short lowercase word (`mcp` is reserved for `isx mcp`'s own), the id an opaque handle of a fixed charset, so neither carries anything a shell or a terminal reads.
`isx branch --format=json` then says how to reach the instance: the managed key, `agentuser`, and the ProxyCommand with `--start`, read from the source preflight already read, so it costs no request.

`isx start` and `isx stop` existed only as side effects (`isx shell`) and as MCP tools.
A start is `isx shell`'s preparation (`InstancePrep.prepare`), never a bare Incus start: that would leave the guest without this start's secret and credential proofs, and an agent in it with empty placeholders.
It runs under the instance's `starting` lock, as `start_instance` does, and waits up to two minutes for another holder rather than failing: an orchestrator resuming a workspace while a connection starts it should not see an error.
It then prepares the instance itself instead of taking `Running` for ready, since an instance is running before its start has delivered the proofs.
A stop is `stop_instance`'s, through the one helper they share (`InstanceDestroyer.stopMarkedIf`): under the lock and the `stopping` mark, and a stopped instance is success, so a repeated suspend is harmless.

`isx ssh-proxy --start` starts a stopped instance the same way before connecting.
Every connection of an orchestrator runs it, `git` and `scp` included, so a running container that no isx process holds, and whose boot is stamped as holding its secret (`InstanceLifecycle.readyForThisBoot`), is used as it is, for one read.
One that Incus restored running after a host reboot has an empty `/run/isx`, so it is prepared like a stopped one, as is a running VM, whose secret only its guest can answer for.
Only a stopped one, or one another isx process is starting or stopping, pays for the preparation.
A connection that waited for another's start reads the instance once more, and uses it as it is when that start left this boot holding its secret.
So connections an IDE opens at once to a stopped instance do not each prepare it again in turn (docs/dev/PERFORMANCE-NOTES.md "Parallel ssh-proxy connections to a stopped instance").
Without `--start`, the Host block a plain `ssh` reads, nothing is started, but a running box whose boot lacks its secret is still given it (`InstanceLifecycle.giveSecretIfMissing`, design/accounts.md, #1975).
A connection that waited out a stop does not undo it: an instance that was up when it came and is down once it may act is refused, never started again.
An orchestrator records a workspace as awake until it suspends it, and reconnects on its own after a host restart.
Only the ProxyCommand handed to a program carries `--start`; the Host block a plain `ssh <name>` reads never does, so typing `ssh` never starts anything.
With `--start`, `ssh-proxy` installs `StdioGuard`, as `isx mcp` does, and relays the guard's stdin and stdout, because they are the SSH connection and a start prints progress.

**Who may destroy.**
`isx mcp` never destroys what it does not control, and an external tool may destroy only what the user let it.
`isx destroy <name> --owner <tool>` deletes only for a tool listed under `drivers:` in `config.yaml` with `destroy: true`, and only while the instance still carries that owner (and `--owner-id`'s handle), checked under the deleting mark (`InstanceDestroyer.deleteHeldIf`).
The grant lives in the user's file, as `isx mcp`'s approval lives in `mcp.yaml`, so no process grants itself the right to delete; a flag the tool passes would have been exactly that.
A missing instance is success, since an orchestrator repeats a destroy that failed after the delete.
A plain `isx destroy` of an owned instance asks, and refuses without a terminal unless `--skip-confirmation`: deleting it under the tool breaks the tool's view of it.
`drivers:` is a raw section like `host-routes:`, and an entry isx cannot read does not grant any permission.

**Who owns what is one column.**
`isx list` has one `OWNER` column, into which `isx mcp`'s standing folds (`<holder> (held)`) beside a tool's name, and its formats append `owner` and `owner_id`.
The TUI's instance table shows the same `OWNER` column from a 100-column terminal (`MainScreen.OWNER_COLUMN_MIN_WIDTH`) and leaves it out when narrower; the instance details show the owner either way (Sanne's decision).
The width dates from when columns shared the table by minimum widths and the column clipped the others; it remains so that a narrower table keeps RUNTIME, IP, DISK and PARENT before it shows an owner.
Each row carries the owner cell, and the table draws as many cells as it has columns, so the choice is made per frame, on a resize too, with no rebuild.
Whether any instance is owned is read from every instance, not the search's matches, so the column does not come and go while typing a search.

A person's purpose for an instance (#2239) is `user.incus-spawn.purpose`, a key of its own beside `mcp-purpose`, so a guest-driven coordinator never rewrites what the person wrote.
`isx branch --purpose` stamps it on the copy request, and `isx purpose <name> [text|--clear]` changes it on a running or a stopped instance with one metadata write.
It is an ownership key, so no copy inherits it, and no template definition can set one: it is an instance-only concern (Sanne on #2239).
It is untrusted text: one line of at most 200 characters on write, and `oneLine` when shown, cut to 60 characters in the `PURPOSE` table column, which appears only when an instance has one.
That column, in `isx overview` too, shows the agent's `mcp-purpose` when the person gave none (#3895); the two stay separate fields.
`isx list`'s formats append `purpose`, and the TUI's instance details show it.
The TUI's instance table has the same `PURPOSE` column, only when an instance has one and from 118 inner columns (`MainScreen.PURPOSE_COLUMN_MIN_WIDTH`), or from 108 (`PURPOSE_ALONE_MIN_WIDTH`) when no `OWNER` column takes room beside it.
A narrower table leaves it out, and the details still show it.
F6 on an instance opens one dialog for its name and its purpose, `p` opens it at the purpose, and the branch dialog has a Purpose field, so a person never leaves the TUI to set one (#2621).
The purpose sits beside the name because F6 is where a person looked for it, and a purpose alone is written to a running instance without stopping it; only a new name asks to stop it first.
The instance details always have a Purpose line, `-` when unset, since a line shown only when set left a person searching for where it goes.

**Orchestrators with no hooks: a tool's host half.**
herdr keeps a list of SSH machines and has no lifecycle hooks, so nothing in it can call isx.
isx tells it instead: the `herdr` tool installs herdr in the template, and its host half (`HerdrIntegration`, a `HostIntegration`) runs `herdr machine add <name>` on the instance's first start and `herdr machine remove` when it is destroyed, when the host has `herdr`.
Installed in the template, herdr's first connection finds it and starts its server; without it herdr offers to install itself over SSH, which is the step Sanne did not want.
`herdr machine add` runs without a terminal (checked against herdr 0.9.5: about a second, the remote server started and the machine saved).
The target is the instance's start alias, `<name>.start.isx`, which a Host block of its own in isx's managed SSH config resolves (#2038).
That block is the instance's with `isx ssh-proxy --start`, so herdr's connection starts a stopped instance, as an orchestrator's ProxyCommand from `isx branch --format=json` does.
herdr keeps its machines across a stop and cannot start one, and the instance's own block never starts it (#1720), so the machine sat dead in herdr's sidebar.
Its label is the instance's name, so `herdr --machine <name>` still finds it.
Unregistering on stop and adding again on start was the alternative; Sanne chose to keep the machine and start on connect.
herdr's client reconnects to a lost machine by itself, every 0.5 s to 2 minutes, so while one is open it would start a stopped instance again (#2041).
So every stop isx makes (`isx stop`, the TUI's, `isx mcp`'s) first runs `HostIntegration.stoppingAll` under the stop mark, and herdr's `stopping` runs `herdr machine disable` on the recorded machine and records `disabled` as a third line.
herdr applies it to open clients, draws the machine dimmed and does not reconnect to it.
Disabling before the stop rather than after closes the window in which herdr would reconnect and wait for the stop's lock to start the instance again.
The next start isx makes enables it again: the record is then not done, so `started` runs `herdr machine enable` once and drops the line, and a later start reads the record and runs nothing, which keeps the start path free.
A failed enable is warned and forgotten, so a machine the user removed is not asked for on every start; a stop that failed and left the instance running enables it again (`stopFailed`).
What this gives up: while the machine is disabled, `herdr --machine <name>` refuses it (herdr 0.9.5's `resolve_machine`), rather than starting the instance through the alias.
herdr has no groups of machines, so a dimmed machine is as close to a "stopped instances" group as isx can get without a change in herdr.
A stop isx does not see, a guest's poweroff or the host's reboot, leaves the machine enabled, and an open herdr starts the instance again.
Only a machine targeting the start alias is disabled: one an older isx added for the name never starts the instance.
herdr's own add runs from a start that is preparing the instance, so every command a host integration runs has `ISX_SSH_PROXY_NO_START=1` in its environment (`SshKeyManager.NO_START_ENV`), which ssh hands its ProxyCommand: that connection does not start an instance.
A nested start would wait for the start's lock, or, on a path holding none, prepare the instance again, a VM always, and wait for the herdr records lock its parent holds.
A connection marked that way can only do less than one without the mark, so any host process may set it.
A lost or stale config loses the alias with the instance's block, or the alias alone, so every start writes the alias again when it is not current and herdr's record targets it (`HostIntegration.usesStartAlias`).
herdr is asked only once that holds: the managed config has the instance's block for its address, `~/.ssh/config` includes it, and the instance's host key is pinned (`HerdrIntegration.SshAlias`).
herdr connects with `StrictHostKeyChecking=yes` on its command line, so without the pin it saves a machine it can never reach again (#1863, design/instances.md "Host keys pinned by the instance's name").
Its `machine add` probe does not force strict checking, which is how that went unnoticed.
Otherwise herdr would resolve the name as any host, a real machine of that name included, and install and start its server there; nothing is recorded, so a later start adds it.
What isx did is recorded on the host, one file per instance name: the id of the machine it added and its target, or `-` when it added none.
A record with an id and no target is a machine an older isx added for the name, which never starts the instance.
herdr cannot change a machine's target, so the next start removes that machine and adds the instance again, once; one it cannot remove is kept, warned about once and recorded as reaching the name.
So later starts check one file and run no command, a copy or a renamed instance gets a record of its own, and an untrusted build is not retried or reported again on every start.
A failed add (a timeout, a refused connection) is tried once more, on the next start, since the guest's sshd may not have been up; a second failure warns with the command to run and is recorded as not added (Sanne's decision on #1823).
An add herdr refuses because its list is full is neither: herdr has a fixed limit (`MAX_PROFILES` in its source), and room may come later.
The first time, isx removes the machines of deleted instances (see "Entries of deleted instances" below), for one Incus listing, and adds again.
If the list is still full, it warns once, records `full`, and tries on every later start, without looking for deleted instances again; herdr checks for room before it connects, so such a try costs two local commands beside the shell.
Advising `herdr machine add` there would be wrong: it fails the same way, and isx would never disable or remove a machine added by hand.
Stopped instances keep their machines and so count towards the limit, which is the price of starting them from herdr (#2038).
`retry` is recorded before the add, not after it failed, because the add runs beside the shell and isx may exit before herdr answers, such as when the person closes the terminal (#3458).
herdr may have saved the machine by then, and a second `machine add` of the same target saves a second machine.
So a start or destroy that finds `retry` or `full` first asks `herdr machine list` for a machine at the start alias, and records or removes that one.
Only isx makes that alias, but a user can add a machine at it by hand before isx's own add succeeds, and isx then takes that machine as its own.
That gives up never removing a machine the user added, for this one target: it reaches only this instance, so after a destroy it reaches nothing, and adding a second one would take another place in a list that was just full.
A start that cannot list the machines adds nothing and leaves `retry` for the next start.
hc and Rex record `retry` before their add too, and find the machine or host it left by the instance's name and target.
A user can have given an entry of their own both, so isx lists hc's machines and Rex's hosts once before the first add, and records `-` when such an entry is already there.
That is one more local command on an instance's first start, beside the shell, and without it a destroy after a cut-off add could remove the user's entry.
What this gives up: an add that was cut off counts as the first of the two tries, so a failure on the next start is final and warned.
A destroy removes only the machine isx added: herdr may hold a machine the user added for a real host that shares the instance's name, which a match on the SSH target alone would have removed.
The TUI's instance details name the tools that registered the instance, from the same records, read when they open rather than on every frame.
A stamp on the instance was the first version: a copy carries it, it is gone once the instance is, and writing it cost a request on the start path.
A host half is built-in Java, never a definition's: a cloned repository's tool must not make isx run host commands, and an instance built from a project-local definition gets none, since such a tool may share a built-in's name.
zmx's host-side socket sharing predates the seam and could move onto it.

**herdr's core, hc: a second host half of the same tool, with no start on connect.**
herdr's newer work is split in two: herdr-core, whose command is `hc`, a headless core that keeps SSH machines and runs terminals on them, and the herdr desktop app built on it.
The `herdr` terminal app still ships beside them, and nothing upstream retires it, so the `herdr` tool installs both programs in the guest and has two host halves: `HerdrIntegration` when the host has `herdr`, `HcIntegration` when it has `hc`, each with its own records (`hc-machines`), since the two keep separate machines with their own ids.
A host with both gets the instance in both.
`HcIntegration` runs `hc machine add <name> --name <name> --install --json` and reads hc's last JSON line, its error included.
This was checked against the hc that `tools/herdr.yaml` pins: no terminal is needed, a second add answers `name_taken`, and `--install` copies nothing when the guest has `herdr-core`.
Its target is the instance's own Host block, never the start alias: hc's core reconnects to a lost machine in the background (docs/dev/PERFORMANCE-NOTES.md "hc reconnecting to a lost machine") and has no way to disable a machine.
So the alias would start every stopped instance again soon after each stop, and nothing like `stoppingAll` could prevent it.
What this gives up: hc shows the machine unreachable while the instance is stopped, and a person starts it with isx rather than from the herdr app.
hc's machine id is the remote core's, which a copy of the instance's home shares, so a machine is isx's only with the recorded id and the instance's name as its target.
A destroy removes it by the name hc lists now, since `hc machine rm` takes no id and the user may have renamed it.
A first add that timed out or was cut off after hc saved the machine answers `name_taken` on the retry; the listed machine of that name and target is then adopted, and any other machine of the name is the user's, recorded `-` and never touched.
A copy made by `isx branch --from` or `create_instance(from_instance)` carries the core's id in its home, and hc answers its add with `already_added`.
When the copy's id, read over ssh, is the one isx recorded for another instance's machine, isx stops the copy's core and deletes its `core.json`, as hc's own hint says, and adds it again.
The core makes itself a new id and keeps its terminals, so the copy is a machine of its own.
A core id isx did not record belongs to a machine the user added, so isx leaves the copy's core alone and passes on hc's hint.
A template build never starts the core, so a branch of a template has no id to share.
A destroy while hc is not on the PATH keeps `.orphaned/<id>.<name>`, one file per instance, since copies share the id.

**Rex: the same host half, with no start on connect.**
Rex's client keeps a list of hosts and reaches each one's server over SSH, so the `rex` tool takes the same seam (#2647).
`RexIntegration` runs `rex hosts add <name> ssh://<name>` on the first start and `rex hosts remove` on destroy, when the host has `rex`, on Linux and macOS alike.
The Rex app for macOS keeps its `rex` inside the app, on the `PATH` only of the terminals it opens itself, and only a Homebrew install links it into a `PATH` directory.
So on a Mac whose `PATH` has no Superlogical `rex`, isx runs the one of the server the app installed under the user's `Library/Application Support`, which is the one those terminals run, else the one in `Rex.app` under `/Applications` or the user's `Applications` (`RexIntegration.appClis`), after the same `rex version` check.
A Superlogical `rex` on the `PATH` comes first, since it is the one the user chose.
The unrelated Perl `rex` there is no such choice, so isx passes it over for the app's, which costs one more `rex version`.
`rex hosts add` fills the hosts of the CLI alone: the Rex app (1.0.2) lists its own, and its `client.host.add` action takes no address and needs the app's Remote Control setting, which is off by default.
So on a Mac the add also says what to enter in the app's Add Remote Host, and isx does not touch the app's list.
What this gives up: isx runs a program from a path it names itself, which whoever can write the user's `Library` or `Applications` directory can replace, as they could a `PATH` directory.
When the proxy's Rex bridge serves the instance over Tailscale, the host is given that URL too and kept in step with it (design/proxy.md "Each instance's Tailscale URL is shown from what the bridge publishes").
`rex hosts add` only writes to the user's home server and connects to nothing, so it costs a few milliseconds and never reaches the guest from a start.
The endpoint is the instance's own Host block, which never starts it, rather than the start alias herdr gets.
Rex has nothing like herdr's `machine disable`, so with the alias any Rex client that reached its hosts would start every stopped instance it lists, with no way for a stop to tell it otherwise.
What this gives up: `rex -S <name>` fails on a stopped instance until `isx start` or `isx shell` starts it.
Debian, Ubuntu and CPAN ship an unrelated `rex`, the Perl deployment tool, whose every command loads `./Rexfile` as Perl code.
So isx runs `rex` only after `rex version` printed Superlogical's `rex <version>` and `api: revision` lines, and runs every `rex` in an empty directory under its records, never the directory isx was started in (`HostCommands.run` with a directory).
When the `rex` on the `PATH` is another program and isx finds no Superlogical `rex` in the Rex app either, the instance is recorded `-` with one note, and a destroy keeps a recorded id for a later isx with Rex.
Rex runs ssh with `BatchMode=yes`, so the add waits, like herdr's, until the instance's Host block, the Include and its pinned host key are in place.
The record holds the id Rex gave the host (`host:<uuid>`), `-` or `retry`; a destroy removes the host Rex lists under that id, or for `retry` the one with both the name and isx's endpoint, never the label alone, so a host the user added under the instance's name survives.
An add Rex refuses because that label is taken is recorded as `-` and never retried.
In the guest, the tool enables the package's `rex.socket` for every user and lingers agentuser, so the server starts with the user manager at boot and outlives every login.
`isx-rex-session.service` then starts a session named `main` when the server has none, because a server with no session lists nothing for the host's Rex to attach to; the server keeps its sessions across its own restarts, so the session is made once.
Rex comes from Superlogical's preview channel, pinned by the sha256 its signed repository metadata lists, since the stable channel holds no package yet.

**Entries of deleted instances: one sweep for every host tool.**
An instance deleted without isx, such as with `incus delete`, leaves its entry in herdr, hc or Rex, and its record, which would keep a new instance of that name from being added.
`HostIntegration.removeDeleted` compares the names each integration recorded (the files in `records()`) with Incus's instances, and calls the integration's own `destroyed` for those that are gone.
So a tool brings no cleanup of its own, and the sweep removes only what a destroy would.
An instance counts as gone only when Incus lists no such name and then answers that it does not exist, so a daemon that cannot answer removes nothing.
It runs after `isx destroy` and the TUI's destroys, for one Incus listing when anything is recorded, and for herdr when an instance's first add finds its list full.
It runs on no other start, since that is the interactive path, nor after `isx mcp`'s destroys.
It holds the `.lock` an add holds, so no start registers an instance of a name between the check for it and the removal, and it skips a tool whose lock is held rather than wait.
Removals of one tool also take turns (`.removing.lock`), since a destroy and another process's sweep may want the same entry.
A tool that has just refused to remove an instance this destroy deleted is not asked again; an instance the destroy skipped, such as a busy one, does not count.
The sweep goes on past an entry the tool refuses to remove, since every sweep starts at the same one and would never reach those after it.
It ends once the tool does not answer (`HostIntegration.Removal`), so a tool that hangs does not cost a wait for each entry.
What this gives up: an entry stays until the next destroy, or until the tool is full.

**Orca: a recipe over the commands, as a first version.**
Orca's environment recipes are four host commands and a strict JSON contract: `create` prints one object naming an SSH target and a project root, and the others read a lifecycle payload on stdin.
`integrations/orca/isx-orca-recipe` speaks that contract over `isx branch --owner orca --format=json`, `isx stop`, `isx start` and `isx destroy --owner orca`, translating with `jq`, so isx has no Orca code.
It names the instance after Orca's runtime id (`orca-<12 hex of its sha256>`), and acts on a payload only when its instance is that name for its runtime.
Orca destroys only what a result named, so a create takes back, through `isx destroy --owner`, both the instance an earlier attempt for the runtime left and its own on any failure or interrupt once it exists.
It covers Orca's worktree mode only, takes the template from the recipe line, and needs the repository cloned as the template's workdir: setup Sanne accepted for a first version, ahead of a smoother one (the `orca` tool's host half writing an Orca plugin, which needs a decision on where the adapter lives).
The `orca` tool installs what Orca's server needs over SSH (`tar`, `gawk`, with `sshd`), from the contributor's branch.
`docs/INTEGRATIONS.md` is the landing page for both kinds of tool.

**Alternatives.**
A dedicated `isx sandbox create|suspend|resume|destroy` group with its own JSON contract would be a second lifecycle surface to keep in step with `branch` and `destroy`.
A built-in `isx orca` (the contributor's branch) ties the surface to one tool's contract and a Java package per orchestrator; its generic pieces are what this takes.
MCP as the integration API would leave out every user and orchestrator that does not want MCP.
A plugin system loaded at run time is not trivial in a native image, and nothing here needs code outside isx.

## Tools declare MCP servers for every agent

A tool declares the MCP servers it provides once, as `mcp:` entries (#2206).
Each entry is either a stdio `command` with an `env`, or an HTTPS `url` with an optional `bearer-token-env`, and none of its keys belongs to one agent.
An agent takes part by implementing `ToolSetup.mcpClient()` (`McpClients`), so a new agent gets every tool's servers, and a new tool reaches every agent, with no change to the other side.
Claude Code, Codex, Pi, opencode, Gemini CLI, Antigravity CLI, Copilot and Bob implement it, and a template whose servers no agent takes is warned about.
jasolo, the first built-in that needs it, is an ordinary tool with one entry.

**Chosen:** one build step, `McpServerRegistration`, run once per build in both build paths, after every tool's setup and every layer's repositories, over the tools of the whole template chain.
It registers every server with every agent the image has, so the order of the tools and the layer that installed an agent decide nothing.
A child template that adds Codex gets its ancestors' servers, and Codex or opencode rewriting its config whole during setup costs nothing, since the step runs after.
Claude Code, Codex and Pi are driven through their own `mcp add` and `mcp remove`, as agentuser, so each CLI stays the authority on its own file.
opencode's `mcp add` has no remove and rewrites the `opencode.json` of the directory it runs in, so isx merges its entries into the user config `OpencodeSetup` already writes.
Gemini CLI, Bob Shell and Copilot are merged the same way, into the `mcpServers` of `~/.gemini/settings.json`, `~/.bob/settings/mcp.json` and `~/.copilot/mcp-config.json`, with every other key kept.
Bob reads its servers from that file alone, never from its `settings.json`, and a remote one under `url` where Gemini CLI writes `httpUrl` (#2868).
Gemini's `gemini mcp add` would expand a token into the file, which the merge avoids.
Antigravity CLI is merged into `~/.gemini/config/mcp_config.json`, a remote server under `serverUrl`, as its own `agy mcp add` writes it.
It expands no variable there, so a server with `bearer-token-env` is written as a stdio server running `McpStdioBridge`, which reads the variable when agy starts it, and no token is written into the file (#2476, docs/dev/MCP-ANTIGRAVITY-DELEGATION.md).
Pi gets `--exposure direct`, as `isx`'s own entry does, so the tools are declared to its model as Claude Code declares them; that choice is the adapter's, never the tool's.
Root records what it registered in `/var/lib/isx/mcp-servers`, one `<agent> <server>` per line, so a later build removes a server no tool declares any more and leaves an entry isx did not make alone.
A stdio command not on agentuser's PATH fails the build, since every agent would list a server that cannot start and say so only when a session tries it.

**The agent instructions name the servers apart from the installed tools** (#2373).
Listed as installed, jasolo was looked for on the PATH, where it has no command.
So the step returns the servers every agent in the image got, and the instructions name those as tools to call.
A server one agent refused is left out for all of them, since the agents share one text.
A tool that declares servers and no package, root step, file, linked download or `PATH` entry is taken to have no command, and is left off the installed list.
What it gives up: a tool whose `run_as_user` installs a command beside its server is left off too, and names the command in its `agent_note`.

**jasolo fetches a missing sources jar itself** (#2373).
Its entry turns on jasolo's own on-demand fetch, which runs the guest's `mvn dependency:get` and so goes through the proxy and its Maven cache like any build.
jasolo would start Maven in the agent's directory, usually a project, and Maven would first load that project and download its build extensions.
In a Quarkus checkout with nothing cached, the call had no answer when it was stopped, so the entry starts Maven from `/`, where the same fetch takes seconds (docs/dev/PERFORMANCE-NOTES.md "jasolo fetching a missing sources jar").
What it gives up: a repository declared only in a project's pom is not asked, while one in `~/.m2/settings.xml` is.
The entry also sets a `call-timeout`, since jasolo gives the fetch no time limit and an agent's default can end the call first.
The tool's `agent_note` gives the command to run in the project when that fetch fails, since jasolo remembers a failure and does not try again until it restarts.
Making that command the only way was the alternative: it costs a failed call for every missing jar and depends on the agent following it.

**A credential never enters an entry.**
An HTTP server reaches one only through `bearer-token-env`, a variable each agent reads when it connects: Claude Code's `headersHelper`, Codex's and Pi's `--bearer-token-env-var`, opencode's `{env:...}`, and `Bearer ${VAR}` in the header of Gemini CLI and Copilot and `Bearer ${env:VAR}` in Bob Shell's, which resolve it when they connect.
Pointed at the tool's proof placeholder, as `atlassian-mcp`'s is, that variable carries a proof the proxy checks before it injects the account's credential, as for any other tool.
The loader refuses a `bearer-token-env` that is not one of the tool's own exported `proxy.placeholders`, or a URL whose host is none of its `proxy.auth` domains, so every token a server receives is a proof the proxy checks.
An entry with `for-each:` is registered once per item of a `proxy.configuration` list, only for an item whose host the proxy serves through a `for-each` auth entry over the same list, which its URL's host must name; the build takes those items from the proxy's own resolution for the template's accounts (design/proxy.md "One entry per server: `for-each` lists").
It also refuses an entry whose `env` names a credential (`SecretRedactor.looksSecret`), an entry that is neither one form nor the other, a URL that is not HTTPS, and a server named `isx`, which the per-start coordinator registration owns.
A project-local tool gains nothing by it: a stdio server runs inside the guest, as its `run_as_user` already could, and an HTTP one is reached through the proxy like every other guest request.

**`${isx_repo_paths}`** in an entry's `command` or `env` becomes the paths of the chain's repositories, comma-separated, when the step runs, after every layer's clones.
So jasolo scans the clones the template made for it with no configuration, and a child template that adds a repository rebuilds into a server that sees it.
A `command` argument after the program that is the placeholder alone becomes one argument per path, as a server taking its roots as arguments wants, and none when there are none (#2871).
A variable left empty is not set, which is what an unset parameter means to a server.

**A server's call timeout is the entry's, written in each agent's own form** (#3221).
Every agent ends a call to a server at a default deadline of its own, and they differ; Codex's is one that progress notifications do not extend.
So a server whose calls run long declares `call-timeout:`, a duration as `config.yaml` writes one, carried on `McpServer.callTimeout` and in the tool's fingerprint, so a changed value rebuilds the template.
Each adapter writes it where its agent reads a per-server deadline: Claude Code's `timeout`, opencode's, Gemini CLI's, Bob Shell's and Copilot's `timeout` in milliseconds, Antigravity CLI's `timeoutSeconds`, Pi's `timeout` in seconds and Codex's `tool_timeout_sec`.
`codex mcp add` and `pi mcp add` have no option for it.
So Codex's adapter runs the edit the coordinator entry already needed (`McpClients.codexToolTimeoutScript`, which `McpClientRegistration` calls for `isx`), and Pi's merges the key into the entry its add wrote.
Both adds replace an entry whole, and every build registers every server again, so a dropped `call-timeout` leaves no key behind although the record names servers only.
Where a stdio bridge carries the server, it adds no deadline of its own (docs/dev/MCP-ANTIGRAVITY-DELEGATION.md "MCP servers: a stdio bridge").
Without the key no entry names a deadline, so each agent keeps its default, and no agent's global setting is ever changed for one server's sake.
It is at most a day, what `isx` itself gets in Codex, and the loader refuses a value outside its bounds.
What it gives up: past its own default, an agent no longer ends a hung call by itself.
Several agents also spend the same deadline on their other requests to the server, such as listing its tools, so a server that never answers is waited for that long; the entry's author takes that on.
A project-local tool may set it too, since it only changes how long an agent in the guest waits.

**Alternatives:**
- *Each tool's `run_as_user` calling each agent's CLI*, as `atlassian-mcp` and pinchtab did: every tool repeats the code for every agent, a tool listed before an agent finds no CLI, and a server never reaches an agent a child template adds.
- *Registering at each tool's own install*: the same two gaps, plus Codex and opencode losing the entries when their setup rewrites the config.
- *Reconciling at every start*, as `McpClientRegistration` does for the coordinator entry: file tests on the branch, start and shell path for state the build already fixes; only the coordinator entry needs a start, for its rotating secret.
- *isx writing every agent's file itself*: four file formats to track where three CLIs already offer a non-interactive add and remove.
- *One shared `/etc/isx/mcp.json`*: none of the agents reads a system-wide list without a flag, so it would need launch wrappers.

## Considered and deferred

### MCP `ask` answered from the host

`ask` runs its producer and a tool-less `claude -p` inside the instance, so a template without Claude Code cannot answer it, and every answer spends Claude Code quota.
A host-side answerer was considered: the bulky output would come back to the host `isx mcp` process, which would ask the Messages API through the accounts AI Help uses.
It is deferred because it reverses the rule that `ask` runs in the instance, never on the host.
Up to 400 KB of untrusted guest output would pass through a host process, and the call would bypass the proxy, so `instance_activity` would not count it.
It is worth revisiting when Codex-only coordinator targets lose real work to the missing `ask`, or when an answerer without Claude Code can run in the instance through its own proxied connection.
The proposal is in #1676.
