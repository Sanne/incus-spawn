# Host processes

How isx starts a process on the host and makes sure it does not outlive the call that started it.

## Host processes go through Subprocess

Starting a host process correctly takes several decisions, and when one is missed, a process outlives the call that started it, a call hangs, or a timeout is reported as something else (#2796).
#2780 fixed three such mistakes in `HostToolRunner`: the tool's children survived a timeout, an interrupt was swallowed, and `exitValue()` was read from a process still alive.
`Subprocess` (`common/util`) makes those decisions part of the code that starts the process, so the compiler holds them rather than a reviewer.

**The choices that matter are stages.**
`Subprocess.command(cmd)` returns the first of three stages: when the process is stopped (`timeout`, `untilCancelled` or `unbounded(why)`), what it reads (`noInput`, `input(bytes)` or `input(file)`), and where its output goes (`capture`, `merged`, `discard` or `toFile`, each bounded in memory).
`run()` exists only on the stage after all three, so leaving one out does not compile.
`toFile` writes stdout to a file the caller made, keeping its permissions, and keeps a bounded tail of stderr, so a backup written for its owner alone is never held in memory.
`merged` and `toFile` also take a stream of the caller's, which receives the output as it comes, so a caller can show progress while the process runs.
That stream must bound what it keeps, since `Subprocess` writes to it whatever the process prints and does not limit it.
The directory, the environment, `ownSession()`, `cancelOn` and `watch` stay optional, since their defaults are safe.
`environment(whole)` replaces isx's own environment, for a caller that must not pass on what isx inherited.
`watch(every, watch)` looks at the running process at a fixed interval, on the waiting thread, and stops its tree when the watch says so: `GitProcess` reports Git's progress and stops a stalled transfer this way.
`unbounded` takes a reason, so a wait with no limit shows in review and can be searched for.
`probe(cmd)` is the preset for a short host check: a short limit (`Subprocess.PROBE_LIMIT`), no input, merged output.

**Two other entry points start what `command` does not.**
`Subprocess.interactive(cmd)` hands a child the terminal, such as a person's editor or a log followed on the screen.
It has the same time limit stage, then `wholeTerminal()`, which gives the child all three streams, or `keyboard()`, which gives it stdin alone and goes on to the usual output stage, as `stty size` needs.
Only the files `RawOutputGateTest.MAY_INHERIT_TERMINAL` names may call it, since a child drawing on the terminal while the TUI or a live step draws scrambles both.
It refuses `ownSession()`, since a session of its own has no controlling terminal.
`Subprocess.launch(cmd)` starts a process that runs beside isx rather than within one call, and returns a `Running` handle.
It reads nothing, and its output is discarded or appended to a log, so it has no pipe that someone must read.
Closing the handle stops its tree the same way `run()` does.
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
`OwnSession.stop` is the tree-kill isx shares (`SetupTokenCapture` still has its own): SIGTERM to the process and every descendant it lists, a short wait, then SIGKILL for what is left, then a bounded wait, through interrupts.
Before the SIGKILL it lists the descendants of what is still alive again, so a command a shell started during the SIGTERM wait is stopped too.
`Subprocess` calls it, where `SystemHostCommands` and `HostToolRunner` each once had their own.
What a process writes once isx has begun stopping it is not kept, in `Output` or a caller's stream: it is what the stop made it print, such as macOS sh's `Terminated: 15` for a killed job (#2114), not what it said.
The cut is made when the output is read, not when it was written, so what the process wrote just before the stop and isx had not read yet is missing too.
After the process exits by itself, its output is still read for a short bound (`Subprocess.DRAIN`), so a daemon it left holding a pipe open does not hold the caller.
Past that bound it closes its ends of the pipes, so a long-lived `isx mcp` does not keep two descriptors for each such call.

**A gate keeps new code on it.**
The compiler cannot reject a `new ProcessBuilder`, so `SubprocessGateTest` fails a `ProcessBuilder`, `startPipeline` or `Runtime.exec` anywhere but in `Subprocess` and the files its `EXEMPT` map names, each with why.
Every site that existed before `Subprocess` is listed there and moves to it by area, the unbounded `waitFor()` sites first; an entry that no longer starts a process fails the gate, so the list only shrinks.
A site on the branch, start or shell path moves only with its cost traced by `bench/trace-branch.sh`, since `ownSession()` adds an exec.
A file that hands a child the terminal stays exempt until it moves to `interactive`, and `McpBridge`, which talks to `isx mcp` over its pipes, until `launch` gives pipes.

**What it gives up.**
A daemon that double-forks, or a process forked after the descendants were listed, escapes the tree kill, as it did each implementation before; catching those needs a cgroup or a subreaper.
A process in D state survives SIGKILL; the bound keeps it from holding the call, but it stays.
A command run as root under sudo that ignores SIGTERM survives too: sudo relays SIGTERM to it, but the SIGKILL that follows stops sudo alone, so isx reports a timeout while the command still runs.
`unbounded(why)` only makes the escape visible, and review judges the reason.
Output limits are a number at each site rather than one project-wide default, since what a caller can carry differs: an MCP tool result is bounded by what a model reads, a probe by a line or two.
