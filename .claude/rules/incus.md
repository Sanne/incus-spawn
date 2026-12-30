---
paths:
  - "common/src/main/java/dev/incusspawn/incus/**"
  - "common/src/main/java/dev/incusspawn/vm/**"
  - "common/src/main/java/dev/incusspawn/util/HostLock.java"
  - "common/src/main/java/dev/incusspawn/util/FileLocks.java"
  - "common/src/main/java/dev/incusspawn/util/OwnSession.java"
  - "common/src/main/java/dev/incusspawn/lifecycle/**"
  - "common/src/main/java/dev/incusspawn/ClientLog.java"
  - "appliance/**"
  - "launcher/**"
  - "cli/src/main/java/dev/incusspawn/command/BuildCommand.java"
  - "cli/src/main/java/dev/incusspawn/command/CowPoolBacking.java"
  - "cli/src/main/java/dev/incusspawn/command/BuildProgress.java"
  - "cli/src/main/java/dev/incusspawn/command/BuildTools.java"
  - "cli/src/main/java/dev/incusspawn/command/GuestProvisioning.java"
  - "cli/src/main/java/dev/incusspawn/command/GuestUpdate.java"
  - "cli/src/main/java/dev/incusspawn/command/RepoCloner.java"
  - "cli/src/main/java/dev/incusspawn/command/SkillInstaller.java"
  - "cli/src/main/java/dev/incusspawn/command/BranchCommand.java"
  - "cli/src/main/java/dev/incusspawn/command/DoctorCommand.java"
---

# Incus Interaction

`IncusClient` communicates with the Incus daemon via its REST API.
On Linux, requests go over a Unix domain socket (`UnixSocketTransport`); on macOS, over a vsock tunnel exposed as a Unix socket (same `UnixSocketTransport`).
`IncusApi.tryConnect()` selects Linux Unix sockets -> vsock Unix socket.
Under surefire it finds neither (#3864): a live test connects with `LiveIncus.connect()`, which names the real sockets, and hands that to `new IncusClient(api)`.
An `IncusClient` keeps a connection once made, so the branch/start/shell path connects once per process.
A failed connection is not kept (#2386): the first call after `IncusClient.RECONNECT_INTERVAL_MS` (2 s) tries one `tryConnect` again, and a call meanwhile fails at once.
Its error is the diagnosis taken right after that attempt, never a fresh probe, which would call the socket "accessible" while this client holds no connection.
It names no relative time, since a caller may keep it (the proxy's registry does).
A long-lived client (the proxy above all, also the TUI and `isx mcp`) thus recovers once Incus answers; `IncusClientReconnectTest` drives it through the package-private connector and clock seam.
There is no HTTPS fallback (the old HTTPS-over-TCP path was removed -- it hit macOS Local Network prompts and VPN socket filters, and two transports made field issues undiagnosable).
`IncusApi` handles request serialization, async operation waiting, and WebSocket-based exec (capture, stream, PTY).
An operation `/wait` that times out answers 200 with the operation still `Running`, so `waitForOperation` re-polls while it is `Running`/`Pending`/`Cancelling`, up to a 4-hour ceiling, then throws (a `Cancelled` one throws too) -- never treats a timed-out poll as done (#1089; `OperationWaitTest`).
A write that removes a device is a GET and a whole-instance PUT (PATCH cannot remove a device), so it is always an `IncusClient.update` against a `readInstance` (metadata and `ETag` from the same GET): the PUT carries the `ETag` as `If-Match`, and a 412 (another writer got in between) throws `InstanceChangedException`.
The flow then re-reads and rebuilds its `InstanceUpdate` under `IncusClient.retryWhileChanged`, bounded by `CONFLICT_ATTEMPTS` (`devicesRemoveAll`, #1234; `configureBranch`, `releaseBuildAddress`, #1276; `DeviceRemovalConflictTest`, `DeviceRemovingUpdateConflictTest`).
Such a write is conditional whenever Incus sends an `ETag`, which it does on every instance GET and every transport keeps: a new removing flow reads with `readInstance` and retries the same way.
`readInstance` turns a rejected read into a missing node, since Incus's error body carries `"metadata": null` (a `NullNode`), so a removal from an instance that cannot be read fails rather than writing nothing and succeeding.
The transports keep the `ETag` header on `RawResponse`/`ApiResponse`; `FakeIncusDaemon` sends one and refuses a stale `If-Match`, and `writeAfterRead` stages a concurrent write.
**`--proxy-only` is a host-side Incus network ACL** (`ProxyOnlyAcl`, #1137; design/network.md "Network Modes"): `isx-proxy-only` on the bridge NIC, egress default `drop`, ingress default `allow`.
Never enforce it, or add to it, from inside the guest: root there can undo anything the guest holds, and the tests must exercise the boundary that actually holds.
Incus accepts NIC ACLs only under its nftables firewall driver and with the `network_bridge_acl_devices` API extension (Incus 6.9, 6.0.4; #1979); anything else refuses proxy-only (preflight, and every start of an existing one through `prepareForStart`/`ensureReady`), never falls back.
A proxy-only branch's copy request already carries the NIC's ACL keys and the `network-mode` stamp, so a branch killed before `configureBranch` leaves a restricted copy (#2009).
An airgapped branch's copy request likewise carries the `type: none` masks, `network-mode` and `airgap-masked` (`InstanceNetwork.masks`, #2014), so a killed one leaves a copy with no network device.
A proxy-only branch that fails after its copy deletes the copy (`BranchFlow.removeFailedCopy`).
A new `Metadata` key about one instance alone is unset by the copy request, and a device chosen for one instance is removed by `configureBranch` with the key beside it: Incus copies both (#3884).
`BranchKeepsOnlyListedKeysTest` fails for a key a branch keeps that it does not list; it sees no device, so one with no key beside it is yours to remember.
A new path that starts an instance for use goes through `prepareForStart`, or proxy-only instances from before #1137 start unrestricted, and airgapped ones start with any network device a profile gained since their branch (`AirgapGuard`, #1518).
What counts as a way out is `IncusClient.isNetworkDevice` (masked by airgap, refused by proxy-only) and `isPassthrough` (`pci`/`usb`, refused by both); a new device type that can reach a network goes in one of them, not in a mode's own check.
The `startInstance` IP-filtering fallback must not touch a NIC with the ACL keys (`InstanceNetwork.disableIpFiltering`).
`InstanceUpdate.device(name, key, null)` removes a device property (`IncusApi.update` sends the device whole).

`Container` is a helper for running commands inside a specific container (`exec`, `runAsUser`, `runInteractive`).
The `incus` CLI binary is not required at runtime.

**The macOS VM runs in a session of its own** (`OwnSession`, #971): the launcher, `isx-vm`, is started through a perl `setsid(); exec` (on Linux, util-linux's `setsid`), so it is the leader of a new session under the pid the caller recorded.
As a plain child it stayed in the starting command's process group and on its terminal, and died with them.
Closing the terminal hangs up everything on it, Ctrl+C reaches the foreground group, and launchd kills what is left in a job's process group when the job exits, which is how the login agent's `isx vm start` took its own VM down a few seconds after starting it.
Anything else that has to outlive the command starting it, or must not get the terminal's Ctrl+C, needs the same: host processes a build waits on do (Git in `GitProcess`, tool setup's `tar`/`unzip`/`chmod`, #1425), through `OwnSession.start`, whose shutdown hook stops them when isx exits first.
Without `setsid` or `/usr/bin/perl` the command is left as it is.
The launcher's own stdout/stderr go to `Environment.launcherLogFile()` (`isx-vm.log`), not `vm.log`: the launcher opens `vm.log` itself, non-append, for the VM's console, and a second append-mode writer on the same file corrupts both.

**The launcher's control socket** (`Environment.vmControlSocket()`, `vm.control.sock`; #2031) replaces vfkit's REST endpoint.
It takes one verb a connection, as the guest's agent does, so `VmControl` sends it through `VmAgentClient.send(Path, String)`: `state`, `counts` (each relay's `waiting`, `held`, `total`, `refused`) and `stop`.
`VmManager.launcherCommand` builds the launcher's command line, `findLauncher` finds `isx-vm` beside `isx`, and `ensureAppBundle` links it into the VM's app bundle.
`vsockForwarderConnectionCount()` is the Incus relay's `held`, read there, never an `lsof` count.
A launcher whose `vm.pid` an older isx deleted is found again through the control socket's `state`, which names its pid (`adoptRunningLauncher`); never start a VM while one answers there.
Before any launch, `startLocked` also adopts an `isx-vm` process whose arguments name this user's `disk.img` (`adoptHypervisorOnDisks`): `vm.pid` alone must never decide that the disks are free.
A vfkit VM an isx before the launcher started on those disks is never adopted, but `runningOrAdopted()` and `startLocked` refuse beside it and `runningVm()` and `state()` keep its files (`VmManager.DiskHolders`, `refuseBeside`); keep that refusal, and a new command that stops the VM or changes its disks asks `runningOrAdopted()` first, since two VMs on one pool corrupt it.
Every command that stops the VM or changes its disks asks `VmManager.runningOrAdopted()` the same way (stop, restart, `isx vm resize` and `reset`, `isx reset`, `isx clean` of the VM's files), and `isx vm restart` starts a VM that is not running.
`isRunning()` also adopts one when `vm.pid` names no VM, before `cleanupStaleFiles` would remove its sockets.
HTTP over a Unix socket to a peer that is not Incus is no longer needed by anything; should one come back, it goes through `UnixSocketTransport`, whose watchdog and strict response parser are the tested ones.
Every response is read through `UnixSocketTransport.socketInput` (#1650): `HttpResponseReader` parses a head a byte at a time, and a bare channel stream made each byte a read call.
A `KeepAliveConnection` keeps its one read-ahead for life, since bytes read past one response belong to the next.

**macOS vsock robustness**: the vsock tunnel as vfkit ran it did not reliably propagate connection close/EOF, which drove several design choices (see design/macos-and-vms.md "macOS vsock robustness" and appliance/DESIGN.md):
- **Exec completion via `/wait` or an operation event, not close frames.**
  `IncusApi.execWebSocket` unifies capture/stream/bidirectional exec and takes the operation `/wait` endpoint (daemon operation state over HTTP), or in a probe batch the operation's event, as the authoritative completion + exit-code signal, then drains and force-closes the data sockets -- so a lost close frame can't hang exec.
  Every exec fd is keepalive-pinged, stdin included (#1647).
  `IncusApi.Keepalive` stops on a flag, never an interrupt or a wait for the ping in flight; a socket sends no ping after its close frame.
  The drain is adaptive (`OutputDrain`), and counts idle only while it was watching: a gap between polls counts for at most half the idle window, and a late poll ends the drain only after an idle poll before it, since a pause of the host process is no sign the output stopped (#1062, #1084) -- but polls late again and again must not hold it to its ceiling (#1122).
  Bytes waiting unread in a data socket count as output arriving now, since the force-close would discard them and a reader late to take them is no sign the output stopped either (#1208, `WsConnection.hasUnread`).
  They include the bytes `SocketInput` has read ahead, and its `available()` takes no lock, so the drain is never held behind a parked reader (never swap it for a `BufferedInputStream`).
  `execStreamWithin` (`IncusClient.execProbe`: a uid, no `su -`, so no login profile) bounds an exec in a guest that may never answer.
  At the limit it sends `signalMessage(9)` on the control fd, then gives up `KILL_GRACE_SECONDS` later whether or not the operation ended (a child holding the output can keep it open), throwing.
  Any other exit before the command finished (a `/wait` overrunning its slack, a lost op, an interrupt) sends the kill too, from `waitForExecOp`'s `finally`.
  `IncusApiLossyTunnelTest` pins all three.
  A command isx runs in a guest goes through `GuestExec` (#3193), never `IncusClient`'s older exec entry points (`GuestExecGateTest`): one it waits on in a running guest takes `within(limit)`, and only a build step, a person's own command or a transfer its client holds open takes `unbounded(why)`.
  A method that wraps an unbounded one takes `why` from its caller, as `InstanceBackend.execUnbounded` does, unless one reason is true of every caller (#3839).
  A guest command never uses `awk`, which the base image lacks: use `grep`, `sed`, `cut` or the shell (`GuestAwkGateTest`, design/host-processes.md "Guest commands take a time limit too").
  A script names a guest file whose path isx chose from `/home/agentuser` (`GuestProvisioning.expandHome`), never through `$HOME` or `~`, which a login profile may change; a path an agent chose follows `$HOME` (design/host-processes.md "A guest file isx wrote is found by its absolute path").
  A `Container` is made `forBuildSteps` only for a build's or a template update's own steps; anything else, such as the start path's account re-derive, makes it `within(limit)`, since a tool's setup code calls the same helpers on either.
  A caller that must tell a guest that misbehaved from a dead VM agent matches `GuestExec.Outcome.TimedOut`, or catches `ExecTimeLimitException` after `orThrow()`, and catches `ExecOutputTooLargeException`.
  A new `GuestExec` choice that no older entry point runs goes through `IncusClient.guestExec`, which honours `capBoundedExecs`.
  A bounded exec (`execStreamWithin`) waits for a slot in `IncusApi.BOUNDED_EXECS` before it is posted (#2527, `ExecAdmissionTest`).
  A bounded capture (`execCaptureWithin`, `IncusClient.shellExecWithin`) and any other bounded `GuestExec` run (`IncusApi.execGuest`) take no slot (design/macos-and-vms.md "macOS vsock robustness"), so a fan-out of guest commands goes through `IncusClient.execProbe`.
  `UnixSocketTransport.CONCURRENT_EXECS` slots exist: the cap less the pool's idle connections and a probe batch's subscription, divided by the four connections one exec holds, which is 62 on Linux and 36 on macOS.
  An exec opens control, stdout and stderr at once and connects and closes stdin beside them (`IncusApi.openExecSockets`, #2626); a failed handshake closes the others, and its `/wait` comes only after, so it holds at most four.
  Never send a close frame without status 1000 (`UnixWsConnection.sendClose`): Incus 7.7 kills the command of a stdin socket that ends with any other status (design/macos-and-vms.md "macOS vsock robustness", which covers the exec path on every platform).
  Inside an `IncusClient.probeBatch()` (the overview's `GuestRead.readEach`) a bounded exec takes its end from the batch's one `/1.0/events?type=operation` subscription (`OperationWatcher`), registered right after its post, and asks `/wait` only once the subscription is lost or the command was killed.
  A probe's discarded stderr is not drained: it is closed once stdout is done (`drainThenClose`).
  An exec's limit starts once it has its slot.
  Unadmitted, the overview's read of every running instance took every connection permit with its sockets, and a finished command's `/wait` waited for one past the 5 s Incus keeps a finished operation: a 404, `unknown` work state.
  So a lost operation's warning names the instance, the time since the post and the time spent waiting for a connection.
  Unbounded execs are not admitted: one may hold its slot for hours.
  The cap is the platform's, fail-open after 10 s: 256 on Linux, where the socket is incusd's own and the cap only keeps a runaway off the descriptors, and 150 on macOS, under the 192 guest connections the launcher holds for every process at once (`GuestRoom`).
  Two fan-outs at once on a Mac can fill that room, and the next connection then waits in the launcher (docs/dev/PERFORMANCE-NOTES.md "The overview's reads against the connection cap, on a Mac").
  With guests that answer, that only slows the second command; with hung guests a connection can wait past the 10 s Incus gives an exec's websockets to connect, and that read comes back `unknown`.
  `execPty` (`isx shell`) has no `/wait` to end it, so its control keepalive closes control at its first ping after `EXEC_SILENCE_LIMIT_MS` (50s) with nothing received, not even a pong, and returns as a lost connection, which the reconnect loop retries (#1996).
  Never read the end of control as the shell's exit, nor a connection reset there as a lost connection, by itself: Incus's close at an exit and a cut link can each read as either (#3741), so `commandFinished` asks the operation in one bounded `/wait` after fd "0" is closed (#2851), and takes a 137 as Incus's kill of a cut command only after a read error on control.
  Only control is watched: fd "0"'s reader also blocks on the terminal.
- **Bulk exec streams are framed large (#1643).**
  Stdin goes in frames of up to `IncusApi.STDIN_CHUNK`, each masked a word at a time and written in one write (`wsSendMasked`), and frames are parsed from a read-ahead that grows from 4 to 64 KiB once a read fills it or a frame wants more.
  This is `isx ssh-proxy`'s scp throughput: `ExecRelayFramingTest` pins it, and design/macos-and-vms.md "A bulk exec stream is framed large and read ahead" has the figures.
- **Long-lived event subscription.**
  `IncusApi.openEvents(types)` (public via `IncusClient.openLifecycleEvents()`, returning `IncusEventStream`) is the one WebSocket meant to stay open indefinitely (the TUI's `InstanceEventWatcher`).
  Incus pings its event listeners about every 10s and drops those that never answer, so `readMessage()` answers PINGs with PONGs (`ControlFrames`) and reassembles fragmented frames (one JSON document per message).
  **`readPayload()` -- the exec/shell path -- deliberately never writes**: it counts PINGs and PONGs as received but never answers them, because a PONG sent from the reader thread would queue behind a stdin write holding `writeLock`, and Incus, which pings every exec socket each 10 s, sets no read deadline and so never waits for the answer.
  Keep the two paths separate.
  The event stream also pings every 15s, which keeps the guest forwarder's inactivity backstop from reaping it.
  Its `IncusApi.Keepalive` ends after 50s with nothing received (`millisSinceLastReceived()`, fed by both reads), on a failed ping, or on any failure to start or schedule one.
  However it ends, other than by `stop()`, its `onEnded` closes the socket, so a half-open vsock stream reads as end-of-stream instead of blocking forever.
  Exec and shell sockets pass no `onEnded`: closing one on a failed ping would discard output still unread in it.
  Reconnect policy (bounded; gives up for the session) lives in the TUI's `InstanceEventWatcher`.
- **An interactive shell needs a terminal, and only a lost session is retried.**
  `IncusClient.interactiveShell()` throws `NoTerminalForShellException` (an `IncusException`) unless `IncusClient.hasTerminal()` (stdin and stdout a terminal), and `execPty` opens `/dev/tty` *before* posting the exec, so neither case starts a guest process.
  The reconnect loop (`MAX_RECONNECT_ATTEMPTS`, 1-2-4-8-10s backoff) never retries `NoTerminalForShellException`: before #1027 the failed `/dev/tty` open read as a lost connection and looped for ~76s.
  Callers that can do without the shell (`isx branch`) check `hasTerminal()` first and skip it.
  An action session, or a shell zmx attaches (`InteractiveShell.clearsScreen`), clears the visible display (`ESC[2J ESC[H`, never `3J` or alternate screen) in `execPty` once connected and raw, unless `ShellStatusBar` already clears or host `TERM` is blank/`dumb` (#2569).
  Every such clear first scrolls the rows above the cursor into the scrollback (`ShellStatusBar.scrollAway`), with no scroll region set, or what the branch printed is lost (#3319).
- **Keep-alive connection cache.**
  Short request-path calls (`get`/`post`/`/wait`) reuse a warm connection via `requestPooled` -> `ConnectionPool`/`KeepAliveConnection` instead of reconnecting per call; the exec WebSocket fds are per-operation and not pooled.
- **One strict HTTP parser.**
  `HttpResponseReader` parses every response on the Unix-socket paths (one-shot, `KeepAliveConnection`, WebSocket handshake).
  EOF anywhere before the response is complete is an `EOFException`, never a shorter success (`NoResponseException` = nothing received); only close-framed bodies may end at EOF.
  No answer means the request may have run, never that it did not.
  `requestPooled` sends a request once more only when its write failed (`StaleConnectionException.sentWhole()` is false) or running it twice does no harm (a `GET` or `HEAD`, or a caller's `requestReplayable`).
  Two callers use it.
  The exec POST does, since `wait-for-websocket` means a command whose answer was lost never starts.
  The forced stop in `IncusClient.delete` does, since that delete ignores a failed stop and Incus refuses to delete a running instance.
  Any other request first checks that a reused connection is still open (`KeepAliveConnection.stillOpen`), since it is not retried after that.
  `wsReadFrame` applies the same rule inside a frame.
  `openWebSocket` bounds connect + handshake with the transport timeout via `Watchdog`, whose `cancel()` returning false means the deadline won and the channel must not be handed on.
  Do not add a second parser, or read EOF as a blank line -- that is how a dropped upgrade became an exec with silently empty output.
- **Tested without a Mac.**
  `LossyIncusServer` (test scope) is a fake Incus on a real Unix socket that misbehaves like the vfkit tunnel (no close frames/EOF, output after exit, accept-then-silent, stalls, dropped idle connections, truncated bodies).
  `IncusApiLossyTunnelTest`, `UnixSocketTransportTest`, `ConnectionPoolTest` and `KeepAliveConnectionTest` run against it in `unit-tests`.
  A change to any compensation above needs a test there.
  Tests that shorten production intervals use the package-private seams (`IncusApi(transport, pingIntervalMs)`, `ConnectionPool(idleTtlNanos)`, `IncusApi.tryConnect(List)`) rather than sleeping, and output that must arrive within the drain's window is timed by the drain's own polls (`IncusApi(transport, pingIntervalMs, DrainClock)`), never by a sleep in the fake.
  A late wakeup of the fake's sender stretched a gap past the window on a macOS runner (#1208).
  Every test asserts `UnixSocketTransport.openConnectionCount()` returns to its baseline, so a leaked permit on a failure path fails the build.
  The guest half (the in-VM forwarder, `isx-agent`, its inactivity backstop, recovery) runs in `integration-tests` against the real appliance over a vsock-bridged QEMU boot (`appliance/test-tunnel.sh`, see `ci.md`).
  The bridge there is the launcher's relay (`launcher/`, below), so only Virtualization.framework is untested, and cannot be on hosted runners (#774, #2031).
- **Never open a tunnel connection without sending a request.**
  Without lxc/incus@2cb2549, incusd's local listener (`StarttlsListener`) peeks 8 bytes inside `Accept()` with no deadline, so one connection that has sent fewer than 8 bytes stalls *every new* API connection until it speaks or closes.
  On Linux the close arrives at once; through vfkit it may not, and then the forwarder holds that silent connection until its inactivity backstop reaps it -- the whole API wedged for up to 180s, cleared early only by `forwarder-restart`.
  Appliances built since #1313 have the fix: each connection is classified in its own goroutine under a 3s read deadline, so a silent one stalls nothing and incusd closes it after 3s.
  `appliance/build.sh` replaces Alpine's incusd with one built from the LTS release's signed tarball (`INCUS_VERSION`, #2104), which has it, plus the security backports of `appliance/incus/*.patch`, and records what it built in `/etc/isx-incus`; the smoke test prints that file.
  The patches are upstream `stable-7.0` security fixes 7.0.2 lacks (GHSA-v736-5xp3-jghf, GHSA-5pgx-q9xx-j3qv, GHSA-3wxw-5gh2-j2x2; the last is reachable through any crafted image, not only OCI ones); drop each once an `INCUS_VERSION` contains it.
  Incus 7.7's batch added the fixes an instance or a crafted image reaches with no API access but isx's own (`0006` on, #2739).
  `appliance/DESIGN.md` names which advisories are carried whole or in part, what each leaves out, and why.
  The GHSA-48vp fix filters source MACs in a `netdev` ingress chain, so the appliance kernel needs `CONFIG_NF_TABLES_NETDEV` and `CONFIG_NETFILTER_INGRESS`, which the smoke test checks: without them every filtered start fails and isx starts it with filtering off.
  Alpine's LTS `incus` packages stay pinned to `ALPINE_INCUS_VERSION`, so a new Alpine Incus fails the build rather than drifting; the upstream watch moves `INCUS_VERSION` alone, so the two may name different releases of the LTS line.
  The rule stays, because an appliance built before #1313 is still affected.
  So no bare connect-and-close probes: `IncusApi.diagnoseVsock` sends a real `GET /1.0` (`IncusApiLossyTunnelTest` asserts the request arrives).
  Upstream: LXD fixed the same code (canonical/lxd#18705), incus after 7.5.1 (lxc/incus#4082).
  incusd also closes idle keep-alive connections after 30s (`IdleTimeout`), which is why `ConnectionPool`'s 5s TTL must stay well under it.
- **Forwarder leak + recovery.**
  The same close-propagation gap makes the in-VM forwarder (`isx-vsock-forwarder`, `appliance/forwarder/`) leak connections.
  Its inactivity backstop reaps them, and both guest listeners set a backlog well above socat's default of 5, which refused concurrent connects while one exec opens about five (values in `isx-start-vsock-forwarder` and `incus-spawn-vm-init`).
  A change to the forwarder keeps the tunnel's invariants its header lists and adds a case to `appliance/forwarder/test-forwarder.c`, which `build.sh` runs before the binary enters the image.
  `isx doctor` diagnoses it (host-side connection gauge in `UnixSocketTransport` / `vm status` vs the agent's `socat-count`, one plus the forwarder's open connections, localizing the launcher vs forwarder) and can restart the forwarder via the agent **without rebooting the VM**.
  `ClientLog` is the diagnostic log for expected-but-noisy events like stale-connection recycling: its lines go to a file, never to the terminal.
  Never rely on a call to it staying off the screen: a failed rollover of its file warns through `Warnings`, which the bound output shows (`RollingLog`).
  The leak's source was vfkit's relay, which waited for both directions to end and could not tell the guest that the host closed (design/macos-and-vms.md "Where the vsock leak comes from", reproduced on Linux).
  The replacement is the relay in `launcher/` (Swift package, module `IsxRelay`, #2031): it ends a connection as soon as either side ends and closes both sides, and its accept loop goes on after a failed accept.
  It gives up half-close, which isx never sends, so do not add one to a tunnel client.
  A script's `nc` is such a client on a Mac, whose `nc` always shuts its write side down after its input: the appliance's scripts call the agent with `appliance/agent-call.pl` instead (`test-agent-call.sh`).
  A connection holds two descriptors there, so a program that runs the relay raises its descriptor limit first (`Relay.raiseDescriptorLimit`): macOS starts one with 256.
  `isx-vm` (`launcher/Sources/isx-vm`) puts that relay in front of Virtualization.framework and runs the Mac's VM; `bench/vm-launcher-compare.sh` compares it with an isx that ran vfkit (design/macos-and-vms.md "The launcher's machine").
  Its relays have at most 192 connections to the guest open at once, all together (`GuestRoom`), and the next one waits for one to end.
  The framework's own process holds a descriptor for each and has room for 256, and the one that does not fit stops the machine; no program can raise that for it.
  Every compensation above stays now that the launcher ships, and each is retired by itself with Mac evidence (#785).
  `appliance/test-tunnel.sh`'s two forwarder-count checks are strict on a Mac as in CI: the `KNOWN` exception for vfkit's leak went with vfkit.
  The agent (`appliance/root/usr/local/sbin/isx-agent`, host side `VmAgentClient`) is an allowlisted one-verb-per-connection dispatcher -- `ping`, `version` (returns the appliance version from `/etc/isx-version`, cached by `VmAgentClient.applianceVersion()`; used to detect CLI↔appliance version skew in `ensureRunning`, `isx doctor`, `isx vm status`, and the TUI, all through `VmManager.applianceSkew()`, which the TUI and `isx vm restart` read through `VmManager.restartReasons()` beside the launcher's hint, and which reports skew only when a restart would re-extract the root disk -- i.e. `disk.version` differs from the installed version -- so a locally built `0.0.0-SNAPSHOT` appliance is not told to restart for a release it would not get), `socat-count`, `sshd-status`, `forwarder-restart` (answers `error: forwarder not started yet` until `/run/isx-forwarder-started` exists, which `isx-start-vsock-forwarder` writes before its `exec`, since the agent now answers from before vm-init's wait for Incus; a boot whose wait gives up gets no forwarder, as vm-init set up nothing after it, #2555), `disk-free` (`<free> <total> <reserve>` bytes of the data disk, `VmDisk`, which `recoverReachability`, `awaitReady` and `IncusApi.diagnoseVsock` read when Incus does not answer, since a full disk stops Incus, #2555), `load` (`key=value` lines read by `VmLoad`, which doctor and `recoverReachability` ask for before blaming the tunnel, #3562; keep it to few forks, since it is asked while the VM thrashes), `btrfs-usage <pool> [sync]` (returns the pool's `btrfs qgroup show`/`subvolume list` output for disk accounting, since only the in-VM root agent can read the pool; the allowlisted `sync` second token forces a commit first), `btrfs-status <pool>` (the kernel's qgroup accounting flags from sysfs as `key=value` lines -- `enabled`, `inconsistent`, `mode`, `drop_subtree_threshold` -- resolved via the same mountinfo-source-device lookup as `BtrfsSysfs.java`; keep the two in step), `btrfs-rescan <pool>` (starts a background `btrfs quota rescan`, replying `started`/`running`/`error: ...`) and `btrfs-orphan-delete <pool> <kind> <name>` (deletes one orphaned top-level subvolume -- `kind` is `containers` or `virtual-machines` -- after re-checking, from inside the VM and in every Incus project, that nothing still references it; a separate trust boundary from the host's own scan, since that scan can be stale by the time a user confirms `isx doctor`'s remediation.
  `name` rejects a leading `.` or `-` as well as any character outside `A-Za-z0-9._-`.
  `.` and `..` are themselves valid under that charset alone, and `..` resolved against the pool root -- itself a btrfs subvolume -- would recursively delete the whole pool (review, #874).
  On-disk names outside the default project are `<project>_<name>`, so the agent lists each project's bare instance and volume names and joins them back before comparing.
  The project listing strips the ` (current)` suffix `incus project list -f csv` still appends to the active project, or the unquoted word-split loop below it iterates that as a project of its own (review, #874).
  The volume listing's type filter is positional (`type=$itype` before `--project`), not a `--type` flag -- Incus 6.23 has no such flag (same review).
  Replies `deleted` or `error: ...`.
  `VmAgentClient.supportsOrphanDelete` probes with a name no subvolume has (expecting `error: not a subvolume`) so `isx doctor` offers this remediation only where the verb exists, keeping `isx vm reset` as the fallback on an older appliance -- `DoctorCommand.checkSubvolumes` wires the probe in, `DoctorCommand.deleteOrphans` does the deletes and tells a timeout (`Optional.empty()`, no answer at all) apart from the literal `error: unknown verb` the agent itself replies with) -- intentionally NOT a general guest-exec channel.
  Pool-name validation is shared by the four `btrfs-*` verbs (`valid_pool`).

**VM lifecycle locking**: `VmManager` guards mutating operations (`start`, `stop`, `restart`, `ensureRunning`) with a `HostLock` (`vm.lock` in `vmStateDir()`).
Public methods acquire the lock then delegate to private `*Locked()` variants, because `HostLock` is not reentrant: re-acquiring on the same thread throws.
When adding new operations that modify VM state, follow the same pattern: public wrapper with `acquireVmLock()` in try-with-resources, private `*Locked()` implementation.
If an operation calls another mutating method (e.g. `restart` calls `stopLocked` + `startLocked`), use the locked variant directly.
`resetDataDisk` (`isx vm reset`) follows the same shape: stop, wait for the hypervisor to exit, replace the data disk with a blank one of the same size, start, all under one lock.

**Host locks**: every cross-process mutex goes through `HostLock.acquire(file, activity, log)` (`common/.../util/`): an `fcntl` file lock behind a per-path in-process lock (a second `tryLock` from one JVM throws rather than waits, and closing any channel on the file drops the process's lock), keyed by the file's real path, blocking in `F_SETLKW` on a platform thread the caller ends at its 30 s timeout or an interrupt (design/instances.md "Lifecycle locking").
`waited()` says whether another holder, thread or process, had it, so a caller whose work that holder may have done re-checks only then (the instance secret lock, #1065).
A contended wait is logged for a process at once (`Another isx process is`) and for a thread after half a second (`Another isx operation is`), since some callers log through `Warnings::warn`.
The lock is per user (under `$HOME`).
`HostLock.acquireShared` takes it shared (a read-write lock in process, one shared `fcntl` lock per process released with its last holder, degrading like `acquireOrDegrade`); the template swap is its user (`TemplateLock`, see `build.md`).
Do not open-code another `FileChannel.tryLock` loop.
A blocking `fcntl` wait outside `HostLock` goes through `FileLocks.lock(channel, shared)`, never `FileChannel.lock()`: while a `HostLock` waiter blocks, the kernel counts its whole process as waiting, so another process's plain `lock()` on a file that process holds can fail with `EDEADLK` (`FileLocksTest`).
`FlockInstanceLockManager` (cli, per-instance TUI locks) is a different shape and stays separate.

**Static IP claims are locked**: the proxy identifies an instance by its source address, so no two NICs may share an `ipv4.address`.
Addresses come only from `StaticIpAllocator.claim(incus, bridge, ip -> write)`, which holds a `HostLock` (`.static-ip.lock` in `Environment.lockDir()`: dot-prefixed so no instance's TUI lock, `<instance>.lock` in the same directory, can be the same file) from the listing until the callback's NIC write returns (#815).
A nested claim throws: the outer address is not written yet, so the inner one would get the same.
`IncusClient.copy()` is the other half: the copy request drops `ipv4.address` from the source's own NICs and unsets `static-ip`/`static-gateway` (`CopyPlan.addressedNics`, from the source read `planCopy` already makes), since Incus accepts a copy whose NIC conflicts with another -- it only logs it -- and a branch of a branch would otherwise hold its source's address until `configureBranch`, or for good if that never runs.
**Read the bridge once**: `BridgeAddress.read/require` gives gateway, subnet and prefix length from one request; a flow needing more than one of them passes the record along rather than calling `ProxyConfig.resolveGatewayIp` and `bridgePrefixLen` separately.
`isx shell` and a branch hand one `BridgeRead` to every step that asks (design/network.md); a new step there takes it, never `BridgeAddress.read(incus)`.
Every isx of this user queues on this lock, so read everything that does not depend on the address before the claim.
The listing fails closed; an unusable lock file does not: `HostLock.acquireOrDegrade` warns once and keeps only the in-process lock, since Incus's 409 still refuses the collision.
**A bridge move redoes what names its address**: `isx doctor`'s bridge subnet remedy (`InitCommand.moveBridgeOff`, #1203) rewrites the cached gateway and the PREROUTING redirect on the running firewall (`HostSetup.followBridgeMove`), and leaves the proxy to follow by itself (#966).
Anything the claim or the stale-subnet repair reports goes through the `Output` (`common/util`) its caller hands it, never straight to stdout/stderr: the TUI runs that repair on its own screen.
The static `.network` is pushed root `0644` explicitly (`systemd-networkd` cannot read `0600`).
**A container applies it at the first exec** (`InstanceNetwork.APPLY_STATIC_ADDRESS`, #801): the setup script and the readiness probe of a container's start put the address and route in place with `ip` rather than waiting ~200 ms for networkd.
Keep `brd +` and `proto static`: they make both identical to networkd's own, so it adopts them instead of deleting and re-adding each.
Never move the address into `raw.lxc` (design/instances.md "Static IP assignment").
**`raw.lxc` has one writer**: Incus replaces the whole value, so a container's is only ever `BuildCommand.CONTAINER_RAW_LXC`, the capability line and the hook that mounts the root `noatime` (#3026).
A line it needs goes into that constant, never into a second write; its hook ends in `|| true`, since a failing hook refuses the start (design/templates.md "A container's root is mounted `noatime`").
**Never assume a VM's root disk is `sda`**: VM builds put it on virtio-blk (`vda`, #1255), templates built before stay on virtio-scsi (`sda`), so a guest command derives the device from the root's mount (`BuildCommand.VM_ROOT_EXPANSION`).

**Never assume the guest NIC is `eth0`**: Incus names a container's NIC after the device, but a VM keeps its kernel's predictable name (`enp5s0`), so a VM's `.network` matches `PermanentMACAddress=` (device `hwaddr`, else `volatile.<nic>.hwaddr`; `InstanceNetwork.pushVmNetworkConfig`), a deferred re-push uses `networkctl reload` (no interface name), a VM's subnet repair, and a VM branched `--no-start` (in `configureBranch`'s one write, #1004), set `Metadata.NETWORK_PUSH_PENDING` until its file is pushed (by `ensureReady`, running or stopped), `migrateAllInstancesToNewSubnet` stops a running instance, with a warning, and starts it again, since Incus refuses to change a running NIC whose current address is off the new subnet (#1009; `FakeIncusDaemon` refuses it too), and the setup script waits for the assigned address on any link (`addressUpCheck`), never on a named interface (#997).
`eth0` stays only in container-only code (`BuildCommand.waitForIpv4`).
Incus's own 409 on a duplicate address covers writers outside the lock.
Build containers that pin an account claim one too, for the length of the build (`lifecycle/BuildAccounts.start`, `InstanceNetwork.assignBuildAddress`/`releaseBuildAddress`, #903), so the proxy serves them their template's accounts.
Their guest keeps DHCP, so their claim also skips the bridge's DHCP leases (`StaticIpAllocator.claim(..., alsoTaken, ...)`): dnsmasq will not hand out a reservation another MAC still has leased, typically the parent build's just-released address.
`InstanceNetwork.requireBuildAddress` fails the build plainly if the guest got another address anyway.
Tests that reach `claim()` through `configureBranch` or `assignBuildAddress` run under `@ExtendWith(TempHome.class)` so they never take the developer's real lock.
See design/instances.md "Static IP assignment".

**Post-launch readiness**: every code path that freshly launches the VM must verify it actually booted — `startLocked()` only spawns the hypervisor process and cannot detect an immediate crash or a guest that fails to reach Incus.
Callers use the `StartResult` enum to distinguish `LAUNCHED` (needs readiness wait) from `ALREADY_RUNNING` (VM process exists, no launch happened).
Call `awaitReady()` (or the equivalent `waitUntilReady()` loop) for `LAUNCHED` within the lock scope so a concurrent `restart()` cannot kill the VM mid-boot.
The `ALREADY_RUNNING` path does not probe Incus — that is `ensureRunning()`'s job, with its own recovery logic.

**Ask `InstanceStatus.isRunning` whether an instance runs** (#3878), never compare its status with `Running`.
A guest that sends `Ready` over `/dev/incus` still runs, and Incus then reports `Ready` as its status.

**Instance readiness**: `IncusClient.waitForReady` is the only "wait until it answers exec" -- do not reintroduce a private copy (BuildCommand had one).
Containers default to 30s, VMs to 120s; both are configurable via `ready-timeouts:` in config.yaml (`ReadyTimeoutsConfig`), taken from the config.yaml the flow already read (`IncusClient.readyTimeoutsFrom`) or read when first needed.
Every caller passes the known `MachineType` (#953): builds pass `activeBuild.machineType()`, VM-only code passes `MachineType.VM`, and callers on existing instances pass `incus.machineType(name)`.
The no-arg overload still learns the type dynamically, but callers should not rely on it -- Incus can return a non-exception failure for a VM whose agent is booting, bypassing the detection.
For a VM it polls the console log for `VmAgentFailure` signatures and fails fast (after a 20s restart grace) with the matched lines (`VmAgentFailure`, reusable by a future `isx doctor` check).
Every VM failure names the agent (#844) and the console log it saved on the host (`VmAgentFailure.save`, `Environment.consoleLogFile`), never `incus console` (#1139).
A VM is exec-probed only once `GET /state` reports `processes >= 0` (its agent connected; #954), and a probe counts only if it printed `ready`, not on exit 0 alone.
While the gate is shut exec still gets one probe per `gatedProbeInterval` (5s), since Incus also reports -1 when its query to a connected agent fails.
Each probe and each run of a branch's setup script runs within a limit (`IncusClient.probeLimit`): a bare probe within what is left of the wait, kept between `IncusClient.PROBE_FLOOR` and `PROBE_CEILING`, a script for at least `IncusClient.READY_SCRIPT_LIMIT`, minutes past the wait; whatever a script adds must still be bounded far below that and must not trust paths agentuser controls.
`startForUse` adds an SSH-capable instance's keys to it (#1640): root only reads `authorized_keys` under a two-second `timeout`, and the write runs as agentuser (`RuntimeSetup.authorizeKeysScript`).
A branch's setup script writes the keys as agentuser too (`RuntimeSetup.WRITE_KEYS`, #1698): root never touches `~/.ssh`, which a branch of an instance copies from its source.
A state without `processes` falls back to plain probing, and containers never read `/state`.
Timings are a `ReadyTimeouts` record that `WaitForReadyTest` shortens through the package-private setter.
A VM that reads `Stopped`, and whose QEMU monitor log's first `SHUTDOWN` is `host-qmp-quit` (`HostSideStartFailure.hostQuitFirst`, `IncusClient.qmpLogOrNull`), throws `HostSideStartFailure` (#2675): Incus told a healthy QEMU to quit, which Incus 6.23 does about once in 150 starts.
An empty console alone proves nothing, since Incus writes `console.log` only when it is read while the VM runs, and an `Error` VM is never retried.
Code that owns a start wraps its wait in `lifecycle/HostSideStart.retryOnce` with its own start, which says so, waits for the failed start's teardown (#3438), starts the VM once more and waits again; `waitForReady` itself never retries, and neither does `VmAgentRecovery`'s once-per-boot restart.
A running VM whose agent does not answer on `isx shell`/`isx run`/the TUI goes through `InstanceLifecycle.ensureReady` -> `lifecycle/VmAgentRecovery.restartForAgent` -- never a bare `forceStop` + start.
It refuses when the console log shows a `VmAgentFailure` the agent has not since recovered from (`unrecoveredLines`, after `waitForReady`'s grace), restarts at most once per boot (the restarted boot's `IncusClient.pid` is stamped as `Metadata.AGENT_RESTART_BOOT`), and stops gracefully before forcing (#843).

**Storage pool awareness**: On a CoW-capable pool (btrfs/zfs/lvm), Incus implements a same-pool `type: copy` as a native snapshot (e.g. `btrfs subvolume snapshot`) -- no explicit snapshot API call is needed.
Full copies only happen when (1) there is no CoW pool (the `dir` driver rsyncs), or (2) the source's root disk is on a different pool than the copy target (cross-pool migration).
A CoW pool is **required** for instance creation and copying -- `requireCowPool()` throws with a specific diagnostic (pool listing failed vs. no CoW pool found) instead of silently falling back to the profile default.
`findCowPool()` (nullable) remains for callers that handle absence gracefully (cleanup, diagnostics, TUI display, image import).
`IncusClient.copy()` follows the source's pool via `planCopy()`: if the source's root disk is on a CoW pool, the copy targets the same pool; otherwise it targets the first CoW pool (cross-pool full copy).
`planCopy()` also throws if no CoW pool exists.
`importImage()` sends `X-Incus-Pool` targeting the CoW pool so base images don't pile up on a non-CoW default.
`isx branch` and `BuildCommand.buildFromParent()` warn when a copy will be full (non-CoW), and `isx doctor` surfaces three cases -- no CoW pool (FAIL with Linux remediation), default profile root disk on a non-CoW pool (WARN with auto-fix remediation), and instances on non-CoW pools (WARN with rebuild/move guidance).
`isCowDriver()` and `rootDiskPoolFromDevices()` are the unit-testable helpers.
**A full pool is refused before it happens** (#2555, `PoolSpace`): `BranchFlow.preflight` refuses a branch once its source's pool has under 2 GiB free (`PoolUsage.isExhausted`) and warns at critical, and `BuildCommand.reportPoolTooFull` refuses a build at either, each with one read of the pool's `/resources` (`BranchPoolSpaceTest` pins the branch's).
Before that, `isx branch` notes the pool's use and names `isx overview` and the Work tab once it reaches the hint level (`PoolUsage.isHint`: 85% used and under 10 GiB free), from the same read.
It shows at most once a day unless the level rises, at a terminal only, and is off with `disk-hint: false` (`DiskHint`, #2563).
On macOS a full data disk stops Incus, so the appliance keeps a reserve it releases at boot, and the agent's `disk-free` lets isx name the fix while Incus is down (design/storage.md "A full disk is refused before it happens").

**Pool backing** (#1656, `CowPoolBacking` in `cli/command`): on a host whose `/var/lib/incus/storage-pools` is on btrfs, `isx init` creates `cow` with `source=/var/lib/incus/storage-pools/cow` (Incus makes the subvolume; no size cap), never a loop file, which would make every write copy-on-write twice.
If the subvolume create fails, init and doctor's remediation fall back to a loop without compression (`CowPoolBacking.create`).
Elsewhere it keeps the 100 GiB loop file with `btrfs.mount_options=user_subvol_rm_allowed,noatime,commit=300,compress=zstd:1`.
`isx doctor` warns about a loop file on btrfs (linking the migration in `docs/dev/MIGRATIONS.md`, `CowPoolBacking.MIGRATION_NOTES`), offers the loop mount options, and offers a resize only for a loop file (a `.img` source, `CowPoolBacking.isLoopFile`).
On a subvolume pool Incus's lazy `btrfs quota enable` covers the whole host filesystem, and any `btrfs.mount_options` remount the host filesystem, so isx sets none there; see design/storage.md "How the pool is backed".

**Default profile pool upgrade**: When Incus is set up before `isx init` (common on Ubuntu, where `incus admin init --minimal` creates a `default` dir pool), the default profile's root disk may point to the `dir` pool even after init creates a `cow` btrfs pool.
`ensureDefaultProfile()` now detects this: after ensuring the profile has a root disk and NIC, `upgradeProfilePoolIfNeeded()` checks whether the existing root disk is on a non-CoW pool while a CoW pool is available, and updates it.
This only upgrades (non-CoW -> CoW), never downgrades.
`IncusClient.updateProfileRootDiskPool()` handles the PATCH, finding the root disk device by type rather than assuming a conventional name.

**A cleaner backlog slowed every branch under full qgroups** (#2061): `btrfs-cleaner` accounts each extent a deleted subvolume shared, and a new snapshot waits for it, for minutes after a bulk delete.
isx's root `size` is what makes Incus enable full qgroups, and isx keeps full mode.
`IncusClient.delete` sets the pool's `drop_subtree_threshold` to 0 first (`BtrfsUsage.skipDropAccounting`), so the delete is not traced and marks the accounting inconsistent, and then settles it (`BtrfsUsage.settleDeletes`: commit, wait for the cleaner, put the old threshold back, wait for any running rescan, commit, rescan).
While it is inconsistent no root `size` is enforced, so a new delete path goes through `IncusClient.delete`, and a loop of deletes holds an `IncusClient.deleteBatch()` so each pool it deleted from settles once, after the last.
Prepare and settle of a pool are one critical section across processes under `PoolQgroupLock` (`locks/btrfs-pool/<pool>.lock`, #2435): a rescan trigger takes it only if free, and a second delete waits and reads the pool again.
`IncusClient.PoolAccounting` is the seam: `FakeIncusDaemon` records it and never runs the host's, which uses sudo.
On Linux the sudoers rule's `tee` names the pool filesystem's UUID in full (`HostSetup.thresholdEntry`); on macOS the agent's `btrfs-skip-drop-accounting` and `btrfs-settle` verbs do it.
The agent's settle runs detached, past the host's lock, so the agent holds a lock of its own per pool (`/run/isx-agent/btrfs-<pool>.lock`, #2436) from before its reply until its rescan has started.
`btrfs-skip-drop-accounting` waits for it, the host asks it even when the pool reads 0 and asks again while it answers busy, and its `ok <n>` names the threshold the settle puts back.
`isx doctor` names the backlog as a note (`BtrfsUsage.pendingCleanup`: the qgroups `qgroup show` paths as `<under deletion>`, never `<stale>` ones, which keep their bytes after the cleaner is done), from the read the sudoers rule and the agent's `btrfs-usage` verb already allow; see design/storage.md.

**Orphaned subvolumes and dangling records** (#717): `InstanceSubvolumes` compares a btrfs pool's top-level instance subvolumes (names-only parse of `btrfs subvolume list` via `BtrfsUsage.subvolumeList`, anchored at the pool so a guest's nested Incus pool is ignored) with Incus's volumes (all projects, `<project>_<name>` on disk) and instances.
`IncusClient.scanSubvolumes()` returns the comparison for the CoW pool; `IncusClient.delete` refuses a record whose subvolume is missing (`DanglingRecordException`, before any DELETE), `IncusClient.rename` fails when the record moved but the subvolume did not, and `storageOnDisk(name)` answers the same question for one instance.
A new path that renames or moves an instance goes through `IncusClient.rename` or `moveToPool`, whose `RenameGeneration` token tells an open delete batch in any isx process to list the pool afresh (#3298).
`BtrfsUsage.parse` places subvolumes with the same anchored parser, so rfer sizes and the orphan scan agree on names.
All of it **fails open** when the pool cannot be listed.
Do not reuse `BtrfsUsage.parse` for this: it drops subvolumes without a qgroup row.
See design/storage.md "Orphaned subvolumes and dangling records".

**Request budgets**: each Incus round trip on the start/shell/branch path adds latency the user waits through.
`InstanceLifecycleRequestBudgetTest` (and `ActionResolverRequestBudgetTest` for action contexts) pins exact request counts using `FakeIncusDaemon` (test scope, an in-memory `IncusTransport`, reachable from `cli` tests through common's test-jar).
A change that adds requests to a covered flow fails it, and one that removes requests must lower the budget.
`FakeIncusDaemon` serves no exec unless asked: `servesExecs()` and `execOutput(needle, stdout)` make each exec exit 0, recording its POST, a `WS` per fd and its wait, so a flow that runs commands in the guest can be counted too.
While it serves execs it also serves `/1.0/events?type=operation`, announcing each exec's end once its four fds are connected (`execRunsFor`, `refusesOperationEvents`, `dropOperationEvents`), so a probe batch records one `WS /1.0/events?type=operation` and no wait.
Give a new user-facing flow in `common` a budget, and prefer one `instanceMetadata`/`configByPrefix` read over several `configGet` calls.
See design/testing.md "Request budgets".

**Shell status bar** (`ShellStatusBar` + `EscapeSequenceParser`), on in every shell.
Its F12 menu must not add a request: a shell opens through `ActionResolver.prepareShell`, given the one instance read its preparation made (`InstancePrep`) for its config and the menu alike, and a branch resolves it with `ActionResolver.shellMenu(name, instance, ...)` from the instance prefetched before its start.
Why the menu takes the `STATIC_IP` stamp rather than asking `/state` is in design/instances.md "Shell status bar".
`ShellMenuTest`, `ActionResolverRequestBudgetTest` and `InstancePrepTest` pin the requests.
Everything the bar writes goes through its one buffered stream inside the render lock, each fixup wrapped in a single DECSC/DECRC pair (never nested: DECSC has one slot), and only where `OutputBoundary` says the child's output is between sequences and characters -- frame fixups, menu, flashes and resizes alike, except that a user-awaited paint is forced after `FORCED_PAINT_DELAY_MS` (a quiet child sends no next frame) and a mid-sequence resize skips its clear.
Timers act only if still current, under the lock.
The menu offers only `url` actions, run off the stdin thread, and four entries of its own, on `ShellMenu.LEAVE_KEY`, `RESET_KEY`, `COPY_KEY` and `SPLIT_KEY`, which no tool's action may take (`ShellMenu.ownEntryFor`).
`SPLIT_KEY` is offered only inside the host's tmux (`ShellStatusBar.offerSecondShell`), and its pane must run `isx shell --no-attach` (`TmuxSplit`), never a command that joins the first shell's session.
F12 in the open menu closes it and sends that press to the shell (`IncusApi.relayInput`, `giveF12Back`).
The reset and the clipboard's OSC 52 go through the bar's stream like every other write: the reset after a CAN when the child stopped mid-sequence, the OSC 52 only at a boundary (`pendingWrite`).
The leave entry ends the session by closing isx's side of the connection; `execPty` must return it as ended, never as a lost connection, or the shell reconnects.
Its label (`InteractiveShell.leave`) says Detach only where `innerScript` enters a zmx or tmux session, and Disconnect for everything isx cannot tell from the host (`InteractiveShellSessionTest`).
`cleanup()` closes the bar: it must leave nothing behind, on exit and from the shutdown hook alike, and nothing may draw after it until the next `setup()` (every paint goes through `paintUnsync`, which checks).
What a cut-off program left on the terminal is put back by `sessionOver()`, only once no reconnect follows (`InteractiveShell.reconnecting` and the shutdown hook it holds across the waits between connections): a mode added to `RESET_MODES` is added to `OutputBoundary.mode` too.
Menu actions run through `executeWithoutPrompting`, whose default refuses; F12 is intercepted only when the menu has an entry, which every shell's has since the leave entry.
The TUI resolves its menu fresh (`ActionResolver.shellMenu`), not from its list cache.
The input parser forwards everything that is not F12, a bare Esc at the end of a read immediately, swallows CSI and SS3 keys whole while the menu is open, and reports `consumed` so no byte after an event is lost.
See design/instances.md "Shell status bar".

**Batch instance writes**: every instance PATCH/PUT costs Incus a backup-file rewrite (~11-13 ms on btrfs).
So a flow making several changes collects them in an `InstanceUpdate` and sends one `IncusClient.update()` against a single `instanceMetadata` read -- a PATCH, or one PUT only when a device the instance declares must be removed.
`InstanceLifecycle.configureBranch` configures every new branch (CLI and TUI) this way in one write; add new pre-start branch settings there rather than as another write.
See design/instances.md "Why a branch is configured in one write".
Every branch, from `isx branch` or the TUI, goes through `lifecycle/BranchFlow` (`preflight()` refuses before anything exists, `create()` copies, configures and starts).
A front end supplies only its inputs and what follows (the shell), never its own copy of the steps -- the TUI's used to be one, and skipped the account selection and proxy refresh (#800).
Defaults likewise: a null `Request` field means `BranchFlow.defaultsFor()`, which also fills the TUI dialog (#869); `Request.defaults()` (`isx mcp`) pins GUI off.
The credential check runs on the selection the branch will be stamped with (template, source pins, `--account`) against the source's leaf template; the TUI's branch dialog asks the same question through `BranchFlow.credentialProblem()` before releasing the terminal (#793, `config/CredentialCheck`).
`isx build` asks the same check of each template it may build, through `CredentialCheck.missingByCredential`, and only warns: the build goes ahead (#1438).
At a terminal both first ask for what is missing (#2405): the build through `BuildCommand.warnUnbranchable` (off under `--yes` or `askForAccounts = false`; a batch that asks "Build them?" asks after it, `preflightBeforeConfirm`, and a run that asks "Rebuild <name>?" per template asks once its first build goes ahead, `pendingAccountAsk`), the branch through the `BranchFlow.MissingAccounts` that only `BranchCommand` passes to `preflight`, and not with `--format` or `--owner`, so `isx mcp`, the TUI and orchestrators never ask.
Each runs `InitCommand.askForMissing`, then checks again from a fresh `config.yaml`.
What a tool cannot do with an account it is given is said through `AccountWarnings`: a path that leads into another (init, a build, a branch, a workshop) hands its own on, and never turns the check off to avoid a repeat (design/accounts.md "An account a tool cannot use is warned about, never refused").
Metadata a caller must stamp on its branch goes in `BranchFlow.Request.extraConfig`, which rides both the copy request (`IncusClient.copy(..., configOverrides)`: Incus lays the request's `config` over the source's, so the instance never exists unstamped) and `BranchSettings.extraConfig` in the one write.
`isx mcp` branches through it too, stamping its session this way, and both the copy request (an empty value unsets) and `configureBranch` clear copied `mcp-*` keys a caller did not re-stamp.
So a user's branch of an agent's instance is never taken for that session's orphan, and a fork is never listed with its source's idempotency key, even before it is configured (#1011).
Deletion goes through `lifecycle/InstanceDestroyer.deleteHeld()` with the caller holding the instance lock (or `deleteHeldIf()`, which re-reads the instance under its `pending-op` mark and deletes only if a predicate still holds -- the `isx mcp` orphan sweep racing an adoption), then one `refreshProxy()` per batch (the TUI, which refreshes its view mid-delete, does the steps itself and calls `refreshProxy()` after).
Failed builds hold a static IP and pins too (#903), so `isx clean`, `isx clean pool` and the `isx doctor` remediation delete them through `CleanCommand.deleteFailedBuilds`/`deleteFailedBuild`, which signal the proxy the same way.

**No file push right before a start**: Incus's forkfile (which serves file pushes to a stopped container) must exit before the instance starts, and re-checks only once a second while a push is still flushing.
So a push immediately before `start` costs a full second.
Put anything the instance needs after start into `buildSetupScript` (one exec, heredocs via `Container.heredoc`), and keep `RuntimeSetup.prefetchAndStart()` push-free.
A file that must exist at boot (a container's `/etc/machine-id`, the static `.network`, GUI passthrough files) is pushed early in the branch flow, never as its last pre-start step.
**Every instance has its own machine-id** (#1305, `lifecycle/MachineId`): a container branch is pushed a fresh one right after the copy.
A VM on the current VM image takes its SMBIOS UUID, which Incus makes anew for every copy (#1483): the VM image keeps the file empty and never commits it, and the VM kernel keeps DMI (`appliance/kernel/vm.config`) so systemd can read the UUID.
Builds still empty the file before their last stop (`MachineId.CLEAR_SCRIPT`), for a container whose push fails and for VM images that commit the ID.
Never fix a VM's ID with a reboot at first start.
Never write `uninitialized`: a first boot runs Fedora's full `preset-all`, which disables `systemd-networkd` and every other unit the image or template enabled (design/instances.md "Branching").
See design/instances.md "Why nothing is pushed into an instance just before it starts".
