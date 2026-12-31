# Host processes

How isx starts a process on the host and makes sure it does not outlive the call that started it.

## Host processes go through Subprocess

Starting a host process correctly takes several decisions, and when one is missed, a process outlives the call that started it, a call hangs, or a timeout is reported as something else (#2796).
#2780 fixed three such mistakes in `HostToolRunner`: the tool's children survived a timeout, an interrupt was swallowed, and `exitValue()` was read from a process still alive.
`Subprocess` (`common/util`) makes those decisions part of the code that starts the process, so the compiler holds them rather than a reviewer.

**The choices that matter are stages.**
`Subprocess.command(cmd)` returns the first of three stages: when the process is stopped (`timeout`, `untilCancelled` or `unbounded(why)`), what it reads (`noInput`, `input(bytes)` or `input(file)`), and where its output goes (`capture`, `discard`, `toFile`, `merged` or `stream`).
`run()` exists only on the stage after all three, so leaving one out does not compile.
`toFile` writes stdout to a file the caller made, keeping its permissions, and keeps a bounded tail of stderr, so a backup written for its owner alone is never held in memory.
`merged` and `toFile` also take a stream of the caller's, which receives the output as it comes, so a caller can show progress while the process runs.
`stream` writes stdout and stderr each to a stream of the caller's as they come, so Git preparation reads a Git command's stdout without a temporary file.
Each such stream must bound what it keeps, since `Subprocess` writes to it whatever the process prints and does not limit it.
Git preparation's `stream` keeps a Git command's whole stdout, as its reading of the temporary file did before, and fails on output that is not UTF-8.
When reading stdout fails, or a caller's stream throws, before the stop, `Output.cutShort` says so, and Git preparation fails on it rather than read a shorter list of refs.
A descendant still holding a pipe after the process exited, such as an SSH `ControlPersist` master, does not set it.
When the process exits, the JDK hands the reader what the pipe holds, or the reader has already taken it, so the process's own output is whole.
A reader that such a descendant keeps waiting is stopped after the drain wait, and the process's output is not lost.
`capture` and `discard` are bounded in memory, and so is what `toFile` keeps of stderr.
The directory, the environment, `ownSession()`, `cancelOn` and `watch` stay optional, since their defaults are safe.
`environment(whole)` replaces isx's own environment, for a caller that must not pass on what isx inherited.
`watch(every, watch)` looks at the running process at a fixed interval, on the waiting thread, and stops its tree when the watch says so: `GitProcess` reports Git's progress and stops a stalled transfer this way.
`unbounded` takes a reason, so a wait with no limit shows in review and can be searched for.
`probe(cmd)` is the preset for a short host check: a short limit (`Subprocess.PROBE_LIMIT`), no input, merged output.
`onIsxExit(stop, rest)` is for a process that needs its own way of stopping when isx exits while it runs.
On isx's exit hook it hands `stop` the process, and `rest` says what then happens to the rest of its tree.
`Rest.LEAVE` leaves it running, for a caller whose stop hands what the process started to that process's own shutdown.
`Rest.stopWithin(grace)` stops what still runs after `grace`, even when `stop` fails.
That tree is listed before `stop` runs, since the children of a root that exited are no longer its descendants.
The foreground proxy gets a longer grace this way, and what it started, each instance's `isx mcp`, gets the time it has to release its instances (`ProxyService.MCP_RELEASE_GRACE`).
An `sg` continuation is stopped from the continued isx up and the rest is left, so that isx stops its own children in order and what it detached, an editor or a browser it opened, outlives it.
The hook is added before the process starts, which happens under the hook's lock, so a process is never started that isx's exit would not stop.

**Two other entry points start what `command` does not.**
`Subprocess.interactive(cmd)` hands a child the terminal, such as a person's editor or a log followed on the screen.
It has the same time limit stage, then `wholeTerminal()`, which gives the child all three streams, or `keyboard()`, which gives it stdin alone and goes on to the usual output stage, as `stty size` needs.
`relayed(stdout)` gives it the keyboard and its stderr the terminal, and writes its stdout to the caller's stream as it comes.
`SetupTokenCapture` shows Claude Code's screen this way while it reads the token from it.
Only the files `RawOutputGateTest.MAY_INHERIT_TERMINAL` names may call it, since a child drawing on the terminal while the TUI or a live step draws scrambles both.
It refuses `ownSession()`, since a session of its own has no controlling terminal.
`Subprocess.launch(cmd)` starts a process that runs beside isx rather than within one call, and returns a `Running` handle.
It reads nothing, and its output is discarded or appended to a log, so it has no pipe that someone must read.
The exception is `pipes()`, for a process isx talks to: the caller writes to its stdin and must read its stdout to the end.
Its stderr is discarded or is isx's own (`inheritStderr()`), which the terminal gate counts as handing over the terminal.
`McpBridge` runs each instance's `isx mcp` this way.
Closing the handle stops its tree the same way `run()` does.
`Running.stop(grace)` stops it with a longer wait between the SIGTERM and the SIGKILL, for a process whose own shutdown must not be cut short: `isx mcp` releases the instances it holds before it exits.
`Running.stopInBackground(grace)` sends the whole tree its SIGTERM at once and leaves the wait to a virtual thread, for `McpBridge`, which ends a session on the event loop.
`Running.detach(why)` leaves it running instead, and its reason shows in review like `unbounded`'s.
The VM's launcher detaches once its pid is recorded, since isx stops it by that pid later.
`Platform`'s desktop notification detaches at once.
Its URL opener detaches when it has not exited within a few seconds, since some `xdg-open` setups wait for the browser they opened.

**What a process ended in is a sealed `Outcome`.**
An exit code exists only on `Exited`; a timeout, a cancel, an interrupt and a failure to start are cases of their own, so code cannot read an exit code after a timeout.
A `switch` over it without a `default` handles every case or does not compile.
`Interrupted` is returned with the thread's flag already set again, since a checked `InterruptedException` forces a catch but not that the catch restores the flag, which is how `HostToolRunner` lost one before #2780.
`orThrow` is for a caller that wants only an exit, and its message still names what happened instead.

**Stopping the tree is not a choice.**
Whatever case other than `Exited` `run()` returns, the process and its descendants have been stopped and waited for, with a bound.
A child that a process which exited by itself left running in the background is no longer its descendant, and is not stopped.
`OwnSession.stop` is the tree-kill isx shares: SIGTERM to the process and every descendant it lists, a short wait, then SIGKILL for what is left, then a bounded wait, through interrupts.
Before the SIGKILL it lists the descendants of what is still alive again, so a command a shell started during the SIGTERM wait is stopped too.
`Subprocess` calls it, where `SystemHostCommands` and `HostToolRunner` each once had their own.
What a process writes once isx has begun stopping it is not kept, in `Output` or a caller's stream: it is what the stop made it print, such as macOS sh's `Terminated: 15` for a killed job (#2114), not what it said.
A `relayed` run is the exception: its relay to the terminal passes on what the stop makes the process print, since that is a TUI or `script` putting the screen back.
The cut is made when the output is read, not when it was written, so what the process wrote just before the stop and isx had not read yet is missing too.
After the process exits by itself, its output is still read for a short bound (`Subprocess.DRAIN`), so a daemon it left holding a pipe open does not hold the caller.
Of SSH masters, only one started with `-v` holds a pipe, and it costs its first fetch the whole bound (docs/dev/PERFORMANCE-NOTES.md "A process that leaves its pipe open").
Past that bound it closes its ends of the pipes, so a long-lived `isx mcp` does not keep two descriptors for each such call.

**A gate keeps new code on it.**
The compiler cannot reject a `new ProcessBuilder`, so `SubprocessGateTest` fails a `ProcessBuilder`, `startPipeline` or `Runtime.exec` anywhere but in `Subprocess` and the files its `EXEMPT` map names, each with why.
Every site that existed before `Subprocess` has moved to it, so the map is empty; an entry that no longer starts a process fails the gate, so it cannot go stale.
A site on the branch, start or shell path uses `ownSession()` only with its cost traced by `bench/trace-branch.sh`, since it adds an exec.

**What it gives up.**
A daemon that double-forks, or a process forked after the descendants were listed, escapes the tree kill, as it did each implementation before; catching those needs a cgroup or a subreaper.
A process in D state survives SIGKILL; the bound keeps it from holding the call, but it stays.
A command run as root under sudo that ignores SIGTERM survives too: sudo relays SIGTERM to it, but the SIGKILL that follows stops sudo alone, so isx reports a timeout while the command still runs.
`unbounded(why)` only makes the escape visible, and review judges the reason.
Output limits are a number at each site rather than one project-wide default, since what a caller can carry differs: an MCP tool result is bounded by what a model reads, a probe by a line or two.

## Guest commands take a time limit too

Root in an instance can make any command isx runs there never end, and isx then waits for it as long as the call does (#3193).
Whether a call waited forever used to be decided call by call: `IncusClient.shellExec` had no limit, and `shellExecWithin` was the bounded form a caller had to remember.
#3093 and #3138 bounded the start path's execs one at a time, and nothing kept the next caller from being unbounded.
`GuestExec` (`common/incus`) makes the choice part of the code that runs the command, in the shape `Subprocess` has, so a contributor learns one model.

**The limit is the first stage, with no default.**
`GuestExec.in(incus, name)` returns a stage whose only ways on are `within(limit)` and `unbounded(why)`.
The second stage says what runs and as whom: `root`, `loginShell` (`su -`, with isx's `PATH`) or `as(uid, gid, home)`.
The third says where the output goes: `capture(maxBytes)`, `captureEnds()` (the start and end of a long stream, `CapturedOutput`), `stream`, `piped` with a stdin, or `terminal()`, which writes it to the terminal for a command the person watches.
`unbounded` takes a reason, so a wait with no limit shows in review and can be searched for.
A build step names itself as the reason, `GuestExec.BUILD_STEP`: it runs as long as it needs, which is why #3138 rejected a default limit on `shellExec`.
The person's own command (`isx exec`, `isx mcp`'s `exec`) and a transfer that its client holds open (`isx ssh-proxy`, the Git remote helper) are unbounded for the same reason: a cancel or the client ends them, not isx.

**What a command ended in is a sealed `Outcome`.**
An exit code exists only on `Exited`; a command killed at its limit is `TimedOut`, which says whether its end was reported or isx gave up on it.
`orThrow()` gives `Exited`'s result or throws `ExecTimeLimitException`, for a caller whose failure path already catches it.
An exec Incus cannot run, and output past `capture`'s bound, still throw, as they did.

**Each choice runs through the older entry point that does the same.**
`GuestExec` calls `shellExec`, `shellExecWithin`, `execInContainer` and the rest where one matches, so the tests that stub them answer it too.
A stub must return a result, since `GuestExec` reads it even where the caller does not.
A choice none of them makes, such as a bounded `stream`, `piped` or `terminal()`, runs through `IncusClient.guestExec`, which takes the same limit and the tests' cap (`capBoundedExecs`).
A limit is a deadline in the client, so it adds no request to the branch, start or shell path.
A bounded run through `IncusClient.guestExec` takes no slot of `IncusApi.BOUNDED_EXECS`, as a bounded capture takes none: only probes, which fan out, are admitted, so a fan-out of guest commands uses `IncusClient.execProbe`.

**A `Container` makes the choice once, when it is made.**
Its helpers (`exec`, `sh`, `runQuiet`, `shAsUser`, `runAsUser` and the rest) run every build step, and a tool's setup code calls them on whatever `Container` it is given.
`ToolSetup.rebakeForAccount` and `lacksBakedIdentity` run in a build and on a start's account re-derive alike, so the helper cannot say which it is; the `Container` does.
`Container.forBuildSteps` waits on each command as long as it runs, with `GuestExec.BUILD_STEP` as the reason.
`Container.within(limit)` kills each command at the limit and bounds its captured output, for work outside a build: the start path's account re-derive uses it (`InstanceLifecycle.IDENTITY_STEP_LIMIT`).
There is no constructor, so a new `Container` names one of the two.

**A method that wraps an unbounded exec takes the reason from its caller (#3839).**
`isx mcp`'s one exec method gave its own reason, that a cancel ends it.
That held for the `exec` tool, but isx's control scripts called the same method, and no cancel ends those (#3621).
The gate below could not see it: it checks where `GuestExec` is called, not who calls the method around it.
So `InstanceBackend` has no plain `exec`: a caller picks `execWithin`, with a limit, or `execUnbounded`, with why none is right for it.
A wrapper whose every caller is a build or update step may give `GuestExec.BUILD_STEP` itself, since that is true of all of them.
No gate holds this rule, because telling whether a reason is true of each caller takes reading them.
It gives up catching a false reason, which is left to review.

**A gate keeps new code on it.**
`GuestExecGateTest` fails a call of an older entry point anywhere but `IncusClient`, `GuestExec` and the files its `EXEMPT` map names, each with why; an entry that no longer calls one fails too.
`EXEMPT` is empty, and no caller may be added to it.
`IncusClient.execProbe` takes its limit already, and the gate does not count it.

**A second gate keeps awk out of guest commands** (#3473).
The Fedora container base image has no `awk`, and a command that uses one fails quietly: a check warns falsely, or a figure goes missing.
That was fixed twice, each time after a user met it (#3396, #3445), since no unit test runs a guest's shell.
The VM base image has one, but only because `cloud-utils-growpart` requires `gawk`, and isx runs the same guest commands in both.
`GuestAwkGateTest` fails any string literal or resource of the three modules that names `awk`, `gawk`, `mawk` or `nawk`, rather than follow each exec call to its script, which is often a constant in another file.
So a script that runs on the host fails it too, and its file goes in the test's `EXEMPT` with why, as does a tool that installs awk itself.
An exempt file is not read at all, so a guest command added to one is not caught.

The gate does not read the repository's own scripts, such as those in `bench/` and `.github/scripts/` (#3914).
They run `awk` on the host in most of their uses, often in the same line as a guest command, and reach the guest through helpers each script names for itself.
A check would have to follow shell quoting and those helpers, or exempt most of the files and so not read them.
Only maintainers and CI run these scripts, so a breach costs a measurement or a failed job, never a user's instance.
The rule for a script that runs in a container is kept by hand: the guest prints what it read and the host does the arithmetic, or the script checks for `awk` in the guest before it starts, as `bench/vm-thrash.sh` does.
This gives up catching the next one in `mvn test`.
`bench/vm-boot.sh`, `bench/vm-disk-bus.sh` and `bench/vm-disk-cache.sh` run only on VMs, and use the VM image's `awk`.

**What it gives up.**
A `Container` has one limit for every command, not one per command: a re-derive whose step must wait longer than the others raises the limit of them all.
A limit bounds how long isx waits, not what the guest keeps running: a command the guest's root moved out of the exec's reach outlives the kill.

## isx's own HTTP requests limit the wait for the body

`HttpRequest.timeout` looks like a limit on a request, but the JDK ends it once the response headers arrive.
A server that went silent after them held the command until a person interrupted it, with `BodyHandlers.ofString()` and `ofByteArray()` too, since `HttpClient.send` then waits for the body itself (#3642).
This was fixed one site at a time in downloads, AI answers and GitHub's answers (#2417, #3622, #3693), and ten other requests still had it.

**`BoundedHttp` (`common/util`) sends every such request.**
`send` takes the limit as an argument, so a request without one does not compile.
The limit is how long the server may take to answer, and then how long it may send nothing while the body is read.
`body` reads a whole answer up to a size the caller gives, `arrived` reads what came of an error's body, so a stall there does not lose the status, and `stream` is for an answer read as it comes.
`BoundedHttpGateTest` fails a `BodyHandler`, a `BodySubscriber` or `sendAsync` anywhere but in `BoundedHttp` and the files its `EXEMPT` map names, each with why.

**The limit is on silence, not on the whole exchange.**
A long answer over a slow connection is not a fault, and a limit on the whole would fail it.
This gives up a time limit on a server that keeps sending in small parts; the size limit ends that only once enough has arrived.
A connection made through `HttpURLConnection`, as the proxy health check's is, sets its own read timeout, and the gate does not see it.

## A guest command Incus could not attach is run again

Right after a container starts, Incus sometimes fails to attach a command to it (#3414).
It ends the exec's operation as failed, with one of two messages.
`Timed out attaching to the instance` comes from Incus 7.8 and later, when the attach stalls for 30 s.
`Failed to retrieve PID of executing child process` comes from every version, when forkexec ends without reporting a PID.
The stall is inside liblxc, and it is likelier on a busy host, with several builds, branches or agents starting at once.
Running the next exec into the same container then works.

**isx runs such an exec again, up to `IncusApi.ATTACH_RETRIES` more times, after a short pause.**
From Incus 7.8 the attached child waits on a gate pipe before it runs the command, and both errors close the gate unwritten (`driver_lxc.go`, `forkexec_run_command`).
So there the command never ran, and running it again is safe for any command.
Before 7.8 the PID error almost always means liblxc's attach failed, so forkexec exited without writing a PID and the command never ran.
It also follows a forkexec that died after the attach succeeded and before it wrote the PID, and then the command may have started.
That window is a few instructions wide, and isx cannot tell the two apart from the error.
Only an exec with no stdin is run again, since the forwarder may have read some of the input into the exec that failed; every build step is of that kind.
A bounded exec is run again only while its limit has not passed, and the retries share that one limit.
Any other reason Incus gives for a failed operation is not retried, since the command may have run.

**An exec left with no exit code says why.**
`ExecResult.noExit` and `GuestExec.Outcome.Exited.noExit` carry Incus's reason, so `assertSuccess` and `Container`'s failed steps name it rather than printing an empty message or `exit code -1`.

**What it gives up.**
On Incus 7.8 each failed attach still costs its 30 s, so a build that hits one is that much slower.
An exec with stdin that fails to attach is still a failure, now one that names its cause.
On Incus before 7.8, a command that started in that narrow window is run a second time.

## A guest file isx wrote is found by its absolute path

Some scripts isx runs in a guest start from a login shell, and others, the probes, read no profile.
A login profile, or the `env` of an agent's command, may change `HOME`, so two scripts that name one file through `$HOME` can look in two places.
The one that reads then finds nothing, and takes that for "there is nothing".
That was fixed one site at a time: a cancel that missed its command's pid file (#2471), and tasks the orphan sweep did not see (#3766).

**A path isx chose is named from `/home/agentuser`, never through `$HOME` or `~`.**
isx builds every instance with that home, and its clones, skills and agent settings are written there whatever a profile says.
So `isx update-all` looks for the clones there, and `delegate` looks there for a skill (#3781).
Two scripts that always run in the same kind of shell may share `$HOME`, as the run and the kill of `isx exec` do.

**A path an agent chose follows the agent's own `HOME`.**
A login script that edits an agent's settings, and the check that a task's conversation is still there, run in the shell the agent runs in, so `$HOME` is right there.

**No gate holds this.**
A gate would have to tell the two kinds of path apart, and in the text of a script they look the same.
Most uses of `$HOME` are of the second kind, so its list of exempt files would be longer than what it guards.
One definition of isx's own guest paths would not have prevented most of them either: the pid files' and the tasks' directories each had one already, and its value was wrong.

**What it gives up.**
`isx overview` and the TUI's Work tab look for the agents' sessions under `/home/agentuser`, so they do not find those of an agent whose profile moved `HOME`.
The instance then shows `no sessions`, and never `untouched` once the event log saw a model call from it.
Finding them needs either the login profile, which a probe never runs since it can hang, or a write on every way into an instance to record the shell's `HOME`.
Such an agent also starts without the settings isx wrote for it, so moving `HOME` in a profile is not a setup isx supports.
