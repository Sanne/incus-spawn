# macOS, the appliance and VMs

How isx reaches Incus, on Linux and through the macOS appliance, and how VM instances boot.

## Incus Daemon Connection

The CLI communicates with the Incus daemon via its REST API.
The transport depends on the platform:

**Linux** (direct): The Incus daemon exposes a Unix domain socket at `/run/incus/unix.socket`.
The CLI speaks plain HTTP/1.1 over this socket — no TLS, no authentication (access is governed by Unix socket permissions and the `incus-admin` group).
WebSocket-based exec sessions (for `isx shell`, file push, etc.) use the same socket.

**macOS** (via VM): Incus runs inside a VM that isx's own launcher, `isx-vm`, runs on Virtualization.framework.
The CLI connects via a **vsock tunnel** — a direct host↔VM communication channel that bypasses the IP network entirely:

```
UnixSocketTransport (plain HTTP/1.1)
  → ~/.local/state/incus-spawn/vm.incus.sock  (Unix socket on host)
    → isx-vm's relay to the virtio-vsock device (port 8443)
      → isx-vsock-forwarder listening on vsock 8443 inside VM
        → /run/incus/unix.socket (Incus daemon)
```

`isx-vm` exposes the VM's vsock port 8443 as a Unix domain socket on the host.
Inside the VM, isx's forwarder (`appliance/forwarder/`) bridges the vsock listener to the Incus daemon's local Unix socket.
The result is that the macOS path reuses the same `UnixSocketTransport` as Linux — plain HTTP, no TLS, no certificates.

**Why vsock instead of HTTPS:** The original macOS transport used HTTPS over TCP to the VM's DHCP-assigned IP (192.168.64.0/24 subnet).
This required client certificate generation, server certificate capture, hostname verification bypass (the self-signed cert doesn't include the DHCP IP), and IP rediscovery on VM restart.
More critically, corporate VPN software (notably Cisco AnyConnect) installs a macOS socket filter that blocks non-Apple-signed binaries from TCP connections to the VM subnet — even when the VPN is disconnected.
Since `isx` is an ad-hoc-signed GraalVM native binary, AnyConnect blocks it from reaching the VM over TCP.
vsock bypasses this entirely because it operates outside the IP network stack (`AF_VSOCK`, not `AF_INET`), so socket filters that target TCP connections cannot intercept it.
The MITM proxy is unaffected because its traffic flows in the opposite direction — containers inside the VM connect outward to the host, which arrives as inbound traffic to the proxy process, not as an outbound `connect()` from `isx`.

**No HTTPS fallback:** `IncusApi.tryConnect()` selects a transport in order: Linux Unix sockets → vsock Unix socket.
The earlier HTTPS-over-TCP path (mutual TLS to the VM's DHCP IP) has been removed.
It reintroduced exactly the problems vsock exists to avoid (macOS Local Network permission prompts and VPN socket-filter blocking, described above).
Maintaining two transports made field issues hard to diagnose because it was unknowable which path a given user was actually on.

**An operation is done when it says so, not when its wait returns.**
State changes (start, copy, create, image import) answer 202 with an operation, and `IncusApi.waitForOperation` long-polls its `/wait?timeout=120`.
A poll that times out answers HTTP 200 with the operation still `Running` -- a full copy onto a non-CoW pool, an image Incus is still downloading, a large import over the macOS tunnel all outlast it -- so the wait asks again while the status is `Running`, `Pending` or `Cancelling`, up to a ceiling as long as the exec wait's (4 hours), and past that throws rather than return (#1089).
A `Cancelled` operation throws like a `Failure`.
Taking the timed-out poll (or a cancellation) for success, as it once did, sent callers on against a missing or half-written instance.
A fast operation still costs one wait, which the request budgets pin; `OperationWaitTest` pins the re-poll and the ceiling.

## macOS vsock robustness

The vsock tunnel as vfkit ran it (`AF_VSOCK` across `host unix socket → vfkit → in-VM socat → Incus`) did **not reliably propagate connection close/EOF** — particularly after macOS sleep/resume, when in-flight streams were left half-open.
Since #2031 isx runs the VM with its own launcher, `isx-vm`, whose relay closes both sides of a connection on the first EOF; the compensations below stay until each is retired with Mac evidence.
Where the host-to-guest half of it comes from is in "Where the vsock leak comes from" below, and the relay that replaced vfkit's is in "The launcher's relay".
That single fault surfaced in two directions and shaped several design choices:

- **Exec completion is derived from the operation, not the socket.**
  WebSocket exec (`isx shell`, package installs, git) originally read stdout/stderr until the server closed the fds.
  When close frames are dropped, `readPayload()` blocks forever.
  The fix (`IncusApi.execWebSocket`) unifies capture/stream/bidirectional exec and takes the operation `/wait` endpoint — the daemon's operation state, over a normal HTTP request — as the authoritative completion + exit-code signal, then drains and force-closes the data sockets.
  Completion no longer depends on close-frame delivery.
  Every exec fd is keepalive-pinged (each is a separate forwarder connection that the inactivity backstop would otherwise collect on a quiet command).
  That includes stdin, which carries no output back, so an `isx ssh-proxy` session nobody types into for 180 s would otherwise lose its input (#1647).
  Its pongs are drained.
  Its stdin socket is opened beside the others, and the caller's input is read only once all of them are open, so a refused handshake fails the exec at once and consumes none of it.
  It closes when the input ends or cannot be read, so the command never waits for input that will not come, and at the latest when the exec ends.
  The close frame that ends stdin carries status 1000, normal closure (`UnixWsConnection.sendClose`).
  Incus 7.7 takes a stdin socket that ends with any other status, an empty close frame's 1005 included, for truncated input, and sends the command SIGPIPE.
  Every Incus release since 6.0 reads status 1000 as the end of input, so the command reads its stdin to the end and keeps running.
  A command that answers after its input ends depends on it: git ends the remote helper's stdin as soon as the pack is sent, and receive-pack answers afterwards.
  An exec or shell keepalive stops on a flag, never an interrupt (`IncusApi.Keepalive`): an interrupt that lands during a channel write closes the socket and discards output still unread in it.
  Keepalive ticks and per-request deadlines (`UnixSocketTransport`, `VmAgentClient`) share one lazily created daemon scheduler, `TransportTimer`, instead of spawning a sleeping virtual thread per request or exec.
  A fast exec finishes before the first keepalive interval and spawns no ping thread at all; a slow one still dispatches the ping on a virtual thread so a blocked socket write never stalls the timer thread.
  Stopping does not wait for a ping in flight either, since one can be stuck behind a stdin write the guest stopped reading.
  So the socket drops a ping that would follow its close frame (`UnixWsConnection.sendPing`).
  The post-exit drain is **adaptive**: it waits a short minimum for bytes in flight, extends while output is still arriving (so trailing output isn't truncated), and closes shortly after it goes idle (`OutputDrain`).
  Idle is counted only while the drain was watching.
  When the host process pauses (a VM's vCPU descheduled, a GC), the first poll after the pause used to read the pause as quiet output and close the sockets before the reader threads, paused with it, had taken what arrived meanwhile -- truncating the output (#1062, #1084, seen on macOS CI runners).
  So a gap between two polls counts as idle for at most half the window, and a late poll ends the drain only if the poll before it already found the output idle, which gives the readers the sleep between the two polls to catch up.
  (Restarting the whole window on each late poll, the first form of this, held every drain to its ceiling on the macOS runners, where polls come late again and again: #1122.)
  The ceiling stays wall time, so pauses never hold the caller past it.
  The drain also waits for bytes that reached the host but that no reader has taken yet.
  Closing a socket discards what is queued in it, so a reader held up by a slow sink or woken late lost the end of output that had already arrived (#1208).
  Any byte waiting unread in a data socket counts as output arriving now (`WsConnection.hasUnread`: the bytes read ahead plus the socket's `available()`); the ceiling still bounds a sink that never takes it.
  A caller that asks a guest it cannot trust to answer (`isx mcp` counting another session's tasks, or sweeping orphans) passes a limit (`execStreamWithin`, `IncusClient.execProbe`, which also skips the login shell).
  The wait's long-polls shrink to it, the process is then sent SIGKILL over the control fd, and after a short grace the caller is released either way, since a killed process whose child still holds its output keeps the operation open.
  The kill goes out on every way the bounded wait can end before the command was reported finished -- a `/wait` that overran its slack (likely over the vsock tunnel), an operation lost, an interrupt -- so giving up on a bounded exec never leaves its command running unowned.
  (An unbounded one keeps its old behaviour: it waits, up to its four-hour ceiling.)
  A captured exec holds what the guest printed in bounded memory, whatever the guest does (`CapturedOutput`).
  Root in a guest can link a file isx reads to `/dev/zero`, and a capture that kept every byte ran isx out of memory, which in `isx mcp` ended every session at once.
  So each stream keeps its first and last `CapturedOutput.KEPT` bytes and counts what lies between, with a line in the output saying how much was left out.
  The cost is a build's command printing more than twice that: its failure report loses the middle, never the end where the error is.
  A capture has no time limit of its own, since a build's commands run for as long as they need.
  A read of a running guest whose answer isx waits on goes through `IncusClient.shellExecWithin` instead: it is killed at its limit, as a probe is, and fails once a stream carries more than its own small bound.
  It takes no slot among the probes (`BOUNDED_EXECS`, below), as the capture it replaced took none, so a start never waits behind the overview's reads.
  A probe (`IncusClient.execProbe`) writes into its caller's buffer instead, so it hands on at most its own bound and fails past it the same way.
  The resolv.conf check, at start, at `isx shell` and in `isx doctor`, and the MCP client check after `isx branch --mcp-client` use `shellExecWithin`.
  The start's and the shell's check replaces a wrong resolv.conf in the same exec, and its script cuts its own read short, well within that limit, so a file whose read hangs counts as a wrong one.
  The shell's check first reads a regular file with no bound of its own, so one that is huge or never answers is killed at that limit, and a second exec with only the bounded read replaces it.
  A FIFO in its place is how a read hangs, and `rm -f` removes it without reading it.
  Any other failure throws.
  `isx branch` then fails, while a start or `isx shell` goes on and leaves the guest's resolv.conf as it is.
  `isx doctor` reports a failed read, a hung one included, as a warning, and so does the MCP client check.
  Three root scripts in a running guest use `shellExecWithin` too: the secret's delivery, which takes the secret in its environment, a VM's agent probe (design/accounts.md "A guest cannot hold the shell's execs") and the CA reconcile (design/proxy.md "Host CA propagation").
  So do these root commands isx waits on in a running guest, each under a limit of its own above what its command needs.
  The terminfo check and install before an interactive `isx shell` (`InteractiveShell.TERMINFO_LIMIT`) are best effort: one cut off leaves the guest without the entry, and the shell opens.
  A VM's `networkctl reload` after its pending network file is pushed (`InstanceNetwork.EXEC_LIMIT`) counts as failed when cut off, so the push stays owed and is warned of.
  `isx doctor`'s DNS interception and TLS checks (`DoctorCommand.DNS_CHECK_LIMIT`, `TLS_CHECK_LIMIT`) report one cut off as a warning.
  The diagnostics `isx doctor`, `isx vm status` and a failed build's report read in the first running instance, its memory, uptime, inotify limit and kernel log, are bounded too (`IncusDiagnostics.READ_LIMIT`).
  An uptime or kernel log read cut off in `isx vm status` says it did not finish within that limit.
  A kernel log read cut off in a failed build's report counts as not read, and the report leaves the kernel log out.
  An inotify read cut off counts as not read: `isx doctor` says it could not read the limit, and a failed build's report leaves inotify out of its causes.
  A memory read cut off falls back to what `/1.0/resources` reports, which has no swap, and a failed build's report then leaves memory out.
  `isx account reset-proofs`' delivery has its own limit too (design/accounts.md "Proof tokens: address and proof authorize credential injection (#1100, #1107)").
  An interactive `isx shell` has no operation to wait on, and Incus never times one out, so a link that went silent with isx still running held the session, and the guest's shell, forever (#1996).
  Its control fd's keepalive therefore also watches for silence: Incus answers each ping with a pong, so once `EXEC_SILENCE_LIMIT_MS` (50 s) passes with nothing received, the link is gone.
  The check runs at each ping, so the cut comes up to one ping interval (15 s) later.
  The keepalive then closes control, which ends the session as a lost connection, and the shell's reconnect loop starts a fresh one.
  Incus kills the command once that close reaches it; across a link that stays half-open it may not, and the old shell lingers until it does.
  Only control is watched, because fd "0"'s reader also waits on the terminal, and a stalled terminal is no dead link.
  A control socket that ends is either the shell's exit or a cut on its way, since Incus closes control with no close frame when the command exits (#2851).
  A connection reset says no more than an end of stream: on Linux, closing a Unix socket that holds an unread ping resets it, so a shell's exit can read as one (#3741).
  So the session asks the operation, in one `/wait` of at most `IncusApi.SHELL_END_WAIT_SECONDS`, once fd "0" is closed, which is what lets Incus finish it.
  When fd "0" ends first, control gets a grace window (`IncusApi.PTY_CONTROL_END_GRACE_MS`) to end too, then the session closes it and asks the operation the same way.
  An operation that finished is an exit, and one that is gone with its instance still up, cannot be asked, or still runs is a lost connection, which the reconnect loop retries.
  A restarted VM, launcher or daemon is such a cut, and a shell in zmx or tmux is back in its session after it.
  What it gives up: a cut that leaves the daemon up gets the command killed by Incus, whose operation then finishes with 137, so that shell ends as an exit when control reads as an end of stream; reading 137 as a cut there was rejected, since a shell's own exit can carry it.
  When control ended in a connection reset or another read error, 137 is read as that kill and the shell reconnects, so a shell that itself exits with 137 as a ping arrives is reconnected by mistake.
  The `/wait` cost a logout nothing measurable against a real Incus on Linux (docs/dev/PERFORMANCE-NOTES.md "An `isx shell` that ends, against a real Incus, on Linux").
  So byte-stream reads count what arrives, pongs included, in `millisSinceLastReceived()`, while still never writing.

- **The forwarder leaks, so it needs a backstop and a recovery path.**
  The same close-propagation gap means the in-VM forwarder never ends connections whose close didn't cross the boundary.
  They piled up as vfkit-held host fds and degraded every new connection (observed: hundreds of leaked streams, `list` latency from sub-second to ~30s).
  Mitigations: the forwarder's **inactivity timeout** closes orphaned connections (set in `isx-start-vsock-forwarder`, sized above the 120s `/wait` long-poll, with keepalives so live connections are never reaped); a **keep-alive connection cache** (`ConnectionPool`/`KeepAliveConnection`, via `requestPooled`) reuses a warm connection for short request-path calls (`get`/`post`/`/wait`) instead of reconnecting each time, cutting the churn that feeds the leak (exec WebSocket fds are per-operation and not poolable); and a per-process connection gauge + high-water mark in `UnixSocketTransport` makes accumulation visible.

- **A cut-off exchange is an error, never a smaller success.**
  A tunnel that drops connections mid-exchange turns any parser that reads EOF as "end of line" or "end of headers" into a source of silent data loss.
  The one-shot request path used to: a response cut off in its headers came back as a 200 with an empty body, a cut-off chunked body spun until the watchdog fired, and a WebSocket upgrade the peer hung up on "succeeded" -- handing exec a dead fd whose output then came back empty while the exit code (from `/wait`) looked fine.
  So there is one strict parser, `HttpResponseReader`, shared by the one-shot path, `KeepAliveConnection` and the WebSocket handshake.
  It reads a head a byte at a time, so every path hands it the socket through `UnixSocketTransport.socketInput`, the read-ahead WebSocket frames use (#1650).
  A bare channel stream cost a read call per head byte: `isx list -q` made 331 one-byte reads for its one request.
  A pooled connection keeps the read-ahead it opened with for its whole life, since what it read past one response belongs to the next.
  Every early EOF is an `EOFException` (EOF before the first byte is `NoResponseException`), and malformed numbers are `IOException`s rather than runtime exceptions that escape callers' handlers.
  A connection that closed with no answer does not show that the request did not run: Incus may have run it and restarted, or the tunnel dropped the answer.
  So the keep-alive path sends a request once more only when its write failed, since Incus then never received the whole of it, or when running it twice does no harm.
  That is a read, the forced stop before a delete, or an exec: Incus starts its command only once the client connects its sockets, which takes the secrets in the lost answer.
  A change whose answer was lost fails instead, and the person sees an error for something that may have happened, which is better than doing it twice unseen.
  A reused connection is no exception: before a change goes out on one, isx asks the socket, without waiting, whether the peer closed it while it was idle, and takes another if so.
  This gives up the retry for a connection that closes between that check and Incus reading the request.
  WebSocket frames follow the same rule (EOF inside a frame is an error; EOF between frames is end-of-stream).
  The WebSocket connect + handshake is bounded by the transport timeout like any request, since a wedged tunnel accepts the connection and then never answers.
  Only the handshake is bounded -- an open exec or shell socket legitimately stays quiet, and its liveness comes from the keepalive pings.
  A file's upload is bounded by inactivity instead: each chunk that goes out renews the timeout, and the last leaves it whole for the answer, so a slow host finishes and a stalled daemon is still given up on (#3623).
  The cost is that a daemon taking a trickle is waited for as long as it trickles.

- **A bulk exec stream is framed large and read ahead (#1643).**
  `isx ssh-proxy` relays scp and every other ssh byte through an exec's fds, and git's pack exchange does the same.
  Each frame and each socket read costs the same however small it is.
  So stdin goes in frames of up to `IncusApi.STDIN_CHUNK` (a read returns what is there, so a typed key still goes at once).
  Its size is the fewest frames among those measured equally fast on a Mac (docs/dev/PERFORMANCE-NOTES.md "Frame and buffer sizes on a Mac").
  What this gives up: an upload goes in twice as many frames as at 64 KiB.
  Linux uploaded faster with them all the same (the same section).
  Each client frame is masked a word at a time and written in one write (`UnixSocketTransport.wsSendMasked`).
  Received frames are parsed from a read-ahead (`SocketInput`), not a read per header byte.
  It starts at 4 KiB and grows to 64 KiB once a read fills it or a frame wants more, so a socket that reads only its handshake and control messages never zeroes 64 KiB.
  An exec's output (`wsWriteTo`), a shell without the status bar and a socket read only to be emptied (`drainQuietly`) stream each payload out of that read-ahead to its destination (`WsConnection.readPayloadTo`).
  They do not allocate and copy an array per frame (docs/dev/PERFORMANCE-NOTES.md "Exec downloads streamed without a copy per frame").
  The shell with the status bar still reads whole frames (`readPayload`), since the bar repaints after each write and would otherwise repaint once per piece of a frame.
  What this gives up: a frame cut off midway now leaves its first part in the destination, where a whole-frame read let none of it through.
  That holds for a connection that ends mid-frame and for one the post-exit drain closes mid-frame alike.
  The exec ends either way, so a reader sees a truncated stream in both cases.
  At 4 KiB frames in three writes each, an upload kept the relay near a full core and incusd at twice its work, for 240 to 275 MiB/s; it then relayed 375 to 420 MiB/s at under half the CPU, measured with 64 KiB frames, not the frame `IncusApi.STDIN_CHUNK` sets now (native `-Os` builds, before PGO; docs/dev/PERFORMANCE-NOTES.md).
  The read-ahead is not a `BufferedInputStream`: its lock would hold the drain's `hasUnread()` behind a reader parked in `read()`, the very wait the drain must see past.

- **On a Mac isx's sockets to Incus ask for a larger send buffer (#3181).**
  On macOS only the sender's buffer bounds a Unix stream socket ("The launcher's relay"), and its default is 8 KiB.
  So an upload reached the launcher's relay in pieces of 8 KiB, a read for each.
  `UnixSocketTransport.openChannel` asks for `MAC_SEND_BUFFER` on every channel to the Incus socket: one-shot requests, pooled connections and WebSockets.
  At 64 KiB it saved the launcher 16% of its CPU per GiB isx uploaded, and 28% for a client writing from memory, and did not make an upload faster, since Incus sets the pace (docs/dev/PERFORMANCE-NOTES.md "What caps a transfer through the Mac's tunnel (issue #3173)").
  256 KiB measured no better.
  A size the kernel refuses (`kern.ipc.maxsockbuf`) leaves the default, which works, so a failed `setsockopt` does not stop the request.
  On Linux isx leaves the buffer alone, since its default is larger already.
  What it gives up is kernel memory: up to that size rather than 8 KiB queued per connection, only while the relay does not keep up.

- **One silent connection can wedge the whole API.**
  Before lxc/incus@2cb2549, incusd wraps its local Unix listener in a `StarttlsListener` whose `Accept()` peeks 8 bytes to detect a STARTTLS upgrade, synchronously and with no deadline.
  So a connection that has sent nothing blocks every connection behind it until it speaks or closes (found by the vsock-bridged CI boot: a new request completed exactly when a silent one finally sent its first bytes).
  On Linux a client's close reaches incusd at once and unblocks the peek.
  Through vfkit it often never arrived, and then the forwarder kept the silent connection open until the forwarder's inactivity backstop (then `socat -T`) reaped it -- up to 180s with no API at all, which read exactly like the field "wedged tunnel" that `forwarder-restart` cleared instantly by killing the forwarder's child.
  isx therefore never opens a tunnel connection without writing a request straight away.
  The one place that used to (the vsock branch of `diagnoseConnectionFailure`, a connect-and-close reachability check that ran precisely when the tunnel was struggling) now sends a real `GET /1.0` under the probe timeout.
  The server-side fix belongs upstream.
  LXD fixed the identical code (canonical/lxd#18705, peek moved off the accept loop with a read deadline).
  Incus followed after 7.5.1 (lxc/incus@2cb2549, for lxc/incus#4082): each connection is classified in its own goroutine, with a 3s deadline on the first read.
  No release had it when #1313 needed it, so the appliance build carried it as a backport onto Alpine's Incus, 7.0.0 on Alpine 3.24.
  The 7.0.2 LTS release has it, and the appliance's incusd is now built from that release (#2104, `appliance/incus/`, see `appliance/DESIGN.md`).
  On an appliance built since then, a silent or partial connection stalls nothing, and incusd closes it after 3s, well before the forwarder's backstop.
  An older appliance is still affected, so the rule above stays.
  incusd also closes idle keep-alive connections after 30s (`IdleTimeout`), a close vfkit did not always deliver either.
  So `ConnectionPool`'s TTL (5s) must stay well under it.

- **The forwarder's accept queue must absorb one exec.**
  A vsock listener with a full accept queue refuses the connection rather than letting it wait, and socat's default backlog was 5.
  One exec opens four fd WebSockets plus `/wait` at once, so any overlap with other traffic was refused; CI measured 3 of 16 and 12 of 32 concurrent connects refused.
  Both guest listeners set a larger backlog: the Incus forwarder in `isx-start-vsock-forwarder`, the agent's `socat` in `incus-spawn-vm-init`.

- **The Incus forwarder is one process, not a fork per connection.**
  socat forked a child for every connection, so a busy `isx overview` started about 150 processes in the guest.
  `isx-vsock-forwarder` (`appliance/forwarder/`) serves every connection from one `epoll` loop, holds no buffer for an idle connection, and closes a connection idle past its backstop.
  It keeps socat's behaviour on the tunnel: the first EOF ends both sides once the bytes already read are written, and a refused write drops only that direction, so an answer the target sent first still arrives.
  It does not keep socat's half-second wait for the other direction after an EOF, so a client that half-closes loses its answer, as it already did at the launcher's relay.
  When the bytes a slow reader held back are all written, it reads their source again in the same turn, rather than re-arming the source in `epoll` and waiting a whole `epoll_wait` round for each chunk.
  It ends a connection with `close()` alone, with no `shutdown()` or `EPOLL_CTL_DEL` first: it never forks, dups or passes on a connection's descriptors, so the close drops the last reference, which ends the connection for the peer and takes the descriptor out of `epoll`.
  `build.sh` compiles it in the Incus build chroot and runs `appliance/forwarder/test-forwarder.c` against the binary before it enters the image.
  What it gives up: isx maintains a C daemon of its own on the only path to Incus on a Mac, and a bug in it drops every connection at once where a socat child dropped one.
  On a Mac it opens a connection about 35 µs faster than socat, so `isx overview` takes about 6 ms (8%) less and a burst of 50 `isx exec` about 25 ms (3%) less; on a connection already open the two are the same (docs/dev/PERFORMANCE-NOTES.md, "The guest's Incus forwarder", #3002).
  isx takes on that code for this gain (decided 2026-12-07): small savings on every Mac command compound with the rest of the efficiency work.
  On Linux, a `GET /1.0` still took 1.7 ms with 3,992 leaked socat children in the guest ("vfkit can stop serving one socket (P2)" below), so the forks alone may cost little.
  The agent's listener stays on socat, since it answers one short verb per connection.

- **Diagnosis and layer-aware recovery.**
  The tunnel has two independent failure points: the host-side relay of the launcher (link 2) and the guest-side vsock forwarder (link 3).
  `isx doctor` and the automatic recovery in `VmManager.ensureRunning()` both compare the connections the launcher's relay holds on the Incus socket (its control socket's `counts`, `VmControl`) against the in-VM forwarder's count (agent `socat-count` verb: one for the forwarder plus one per open connection, read from its status socket, as socat's process count was) to localize the wedge via `leakLayer()`: if the guest count is low while the host count is high, the launcher is holding closed connections (LAUNCHER); if both are high, the forwarder is holding connections whose close was lost (FORWARDER); if the guest count is zero, the forwarder is not running (always FORWARDER — restarting it is the correct fix regardless of host count).
  Until #2031 the host count was `lsof`'s count of vfkit's descriptors on the socket, a guess at what its relay held.
  `isx doctor` spends an agent round trip only where it changes the finding: it asks for the guest count only when the host count reports a leak or cannot be measured, and pings the agent before offering `forwarder-restart` only when that count did not come back, since a count that did already proves the agent lane (#1214).
  The forwarder finding is made before the "Incus not reachable" (or "slow") one: when it offers `forwarder-restart`, the Incus finding offers no VM restart and does not point at the VM, so a user answering the prompts in order does not reboot for a fault the no-reboot restart clears (#1277).
  When it offers the VM restart instead (a leak in the launcher, or one it cannot locate while the agent does not answer), the Incus finding offers none either, and the appliance and launcher findings do the same (`offersVmRestart`), each saying which offered restart covers it.
  Whatever pair of findings has it, doctor's fix loop offers the VM restart once, by the first, and tells a later one that accepting it also fixes that one (`DoctorCommand.offered`): accepting a second would stop every instance twice.
  The recovery decision tree in `recoverReachability()`: 10s grace probe → for a VM short of memory with no leak counted, wait without a restart ("An overloaded VM is not a broken tunnel" below) → `detectLeakLayer()` → for a LAUNCHER wedge, fail fast with "run `isx vm restart`" (a forwarder restart cannot fix a host-side problem); for FORWARDER or unknown layer, restart the forwarder via the agent → 15s post-restart probe → 30s backstop.
  `probeTunnelHealth()` provides the same detection as a public API for proactive TUI/build-time checks, returning `HEALTHY`/`LAUNCHER_WEDGED`/`FORWARDER_ISSUE`/`UNKNOWN`.
  Recovery is provided by a small **allowlisted in-VM control agent** (`isx-agent`) on its own vsock port — verbs `ping`, `version`, `socat-count`, `sshd-status`, `forwarder-restart`, `btrfs-usage`, `btrfs-status`, `btrfs-rescan`, `btrfs-skip-drop-accounting` and `btrfs-settle` (#2061), and `load` (#3562), no arbitrary exec — reached over an independent channel so it works even when the Incus tunnel is wedged.
  `forwarder-restart` drops and relaunches the forwarder **without rebooting the VM or stopping containers**, and verifies the new forwarder answers status queries (4×0.5s) before confirming; stderr goes to `/dev/console` (the virtio-serial feeding `vm.log`) so startup errors are visible.
  See appliance/DESIGN.md for the in-VM side.

- **An overloaded VM is not a broken tunnel** (#3562).
  Eleven instances once needed more memory than their VM had, and Incus took 16 s to answer `GET /1.0`, which isx's probe gives up on after 3 s.
  Doctor blamed the tunnel and offered the VM restart, which would have stopped every instance, though Incus answered again minutes later by itself.
  So when Incus is slow or silent and no leak is counted, doctor asks the agent for the VM's `load` (`VmLoad`), over the port that still answers then.
  Little available memory, or much time spent with every task waiting for memory on a kernel that reports it, makes the finding "The VM is short of memory".
  It names the instances that hold the most, read from their cgroups since Incus is too slow to say, and offers no fix.
  The hints about an outdated appliance or launcher then name `isx vm restart` instead of asking to run it.
  `recoverReachability()` leaves the forwarder alone in the same state, since restarting it would only cut the connections still being served.
  The advice every other command prints when Incus does not answer (`VmManager.unreachableAdvice`) says to wait too, and does not name the restart.
  Both ask for the load before they compare the connection counts, since a guest too slow to accept a connection looks like a launcher that holds it.
  A shortage is not blamed when waiting cannot help: `incusd` or the forwarder is gone, the launcher's Incus socket was removed, or the disk is full.
  When the agent cannot report the load, as on an appliance from before the verb, doctor names a shortage as a possible cause and still offers the restart.
  What it gives up: Incus can be wedged for another reason in a VM that is also short of memory, and isx then says to wait, with the restart named as the last resort.
  The available memory below which isx decides so (`VmLoad.SHORT_AVAILABLE`) is a judgement from that one stall, not a measured limit.

## Where the vsock leak comes from

The mitigations above treat the tunnel's lost closes as a given.
Most of the bridge that loses them is open source, and reading it points to a concrete cause for the host-to-guest direction.
That cause is confirmed: a relay with vfkit's logic in front of a real vsock on Linux fails the same two checks, with the same counts, as vfkit does on a Mac.
This section is the record of every tunnel fault isx worked around under vfkit, who owns the code at fault, and what follows (#785, #2030, #2031).
It does not list the bugs fixed under #774: those were isx's own parsers, which read an EOF from a lossy tunnel as a normal end.

### Who owns which part of the tunnel

```
isx  -- unix socket -->  vfkit  -->  Virtualization.framework  -- virtio-vsock -->  guest kernel  -->  forwarder  -->  Incus
```

| layer | project | where to engage |
|---|---|---|
| host client | isx (`UnixSocketTransport`, `KeepAliveConnection`, `IncusApi`) | here |
| host Unix socket to vsock bridge | crc-org/vfkit `pkg/vf/vsock.go` (v0.6.4, Apache-2.0) | GitHub |
| the proxy loop inside that bridge | inetaf/tcpproxy, which vfkit pins at `c4b9df0` (Apache-2.0) | GitHub |
| Go bindings to Apple's framework | Code-Hex/vz v3.7.1, which vfkit pins (MIT) | GitHub |
| the hypervisor's vsock device | Apple Virtualization.framework (`VZVirtioSocketDevice`), closed source | Feedback Assistant only |
| guest vsock and forwarder | the appliance kernel and `isx-vsock-forwarder` (`isx-start-vsock-forwarder`), socat before it | here |

So "Apple's vsock is brittle" is not established.
Three of the four layers between isx and the guest are open source, and the one fault that has been pinned down is in them.

### The faults, and what isx does about each

| # | symptom | seen in | what isx did about it under vfkit |
|---|---|---|---|
| P1 | A connection the host closes does not close in the guest. The forwarder's `socat` children and vfkit's fds on `vm.incus.sock` pile up, and new connections slow down (a sub-second `isx list` took about 30 s). | #253, #676, #791, #2031 | the `socat -T 180` backstop; `ConnectionPool` to cut churn; `isx doctor`'s leak localization; the agent's `forwarder-restart` |
| P2 | vfkit stopped serving `vm.incus.sock` while the agent socket on the same vsock device worked. `connect()` succeeded, then no byte arrived, and the guest never saw the connection. Only a VM restart recovered. | #253, #676, #791, #1874 | leak-layer detection (`LeakLayer.LAUNCHER` today); fail fast with "run `isx vm restart`" |
| P3 | Exec WebSocket close frames do not arrive, and an interactive shell's teardown stalls about 8 s. | #254 | completion from the operation's `/wait`; the adaptive drain and force-close; keepalive pings on every fd |
| P4 | Streams go half-open across macOS sleep and resume. Reads block forever and shells die. | #248, #253 | keepalive pings; the event stream's silence limit (50 s); request watchdogs; reconnect in `InstanceEventWatcher` |
| P5 | The guest clock ran 32 h behind after a wake. #204 and #290 blamed vfkit's `--timesync`, but the guest agent never listened (it bound to the host's CID), so vfkit had nothing to reach (#2282). | #204, #290, #2282 | chrony in the guest; the `isx.time` seed at boot; the agent on any CID, with `/dev/rtc0` in the kernel |

### A close from isx never reaches the guest (P1)

vfkit relays each connection on `vm.incus.sock` to the guest with `inetaf/tcpproxy` (`pkg/vf/vsock.go`, `connectVsock`).
Two behaviours combine:

1. **tcpproxy waits for both directions.**
   Since its half-close change (inetaf/tcpproxy#38, 2023), `DialProxy.HandleConn` closes neither socket until both copy directions have ended.
   When one direction reaches EOF, it only half-closes the other socket, through `CloseWrite()`, and only when the connection implements it.
   vfkit has used this version since v0.5.1 (its go.mod bump `a371dff`, January 2024), so every vfkit isx has shipped with behaves this way.
2. **The vsock side cannot half-close.**
   Code-Hex/vz's `VirtioSocketConnection` keeps the real `*net.UnixConn` in a private field and exposes no `CloseWrite()`.
   tcpproxy's type assertion fails, so its half-close of the vsock side does nothing.

So when isx closes a tunnel connection, the unix-to-vsock copy ends and nothing is sent to the guest.
The vsock-to-unix copy keeps blocking on its read, and vfkit holds both fds.
The guest's forwarder does not learn of it until incusd closes its side (30s `IdleTimeout` on a keep-alive connection) or its inactivity backstop reaps it.
Connections opened faster than those timeouts reap them pile up as vfkit-held host fds, which is the leak the section above describes.

isx never half-closes on purpose: `UnixSocketTransport` must not call `shutdownOutput()`, because Incus cancels the request on a half-close.
So the tunnel has no use for half-close, and closing both sides on the first EOF is correct for it.

**On a Mac the loss is one-directional.**
A close the host makes is lost, and a close the guest makes crosses (Apple M2 Pro, vfkit v0.6.4, 2026-09-27, #791).
A keep-alive `GET /1.0` that the host then closed left its forwarder child until about 30 s later, incusd's idle close, which is a guest-side close.
A connection the host opened and closed without sending a byte held the whole Incus API for about 179 s, until `socat -T 180` reaped it.
That was an appliance from before #1313, whose incusd waited on a silent connection.
Since 2026-10-23 the Mac runner fails two checks of `appliance/test-tunnel.sh` through vfkit on every run, with every other check passing:

```
forwarder children exit with their connections (count 52, baseline 4)
their forwarder children exited with them (count 58, baseline 4)
```

**Those two failures were allowed while a Mac ran vfkit** (#2031, decided 2026-11-13).
Without that, every Mac boot of a kernel change failed on a leak that isx fixed by leaving vfkit, so `kernel-mac-verified` could not pass.
`test-boot.sh` told `test-tunnel.sh` that the bridge was vfkit (`TUNNEL_KNOWN_LEAK=vfkit`), and each of the two checks printed a `KNOWN` line with its counts in place of `FAIL`.
The allowance was bounded: at most one child could be left for each request made since the baseline, which is what vfkit's leak gives.
The exception went with vfkit when the launcher shipped (stage 3), so both checks are strict on a Mac as in CI.

**The same counts come out on Linux, from the relay's logic alone** (2026-11-11, #2031).
The v0.5.0 appliance was booted under QEMU with `vhost-vsock-pci`, as `integration-tests` boots it, and the unmodified `test-tunnel.sh` was run through different bridges:

| bridge between the host sockets and the guest's vsock ports | the two forwarder checks |
|---|---|
| `socat UNIX-LISTEN:…,fork VSOCK-CONNECT:3:<port>`, CI's bridge until #2031 | pass, count 1, baseline 1 |
| tcpproxy's `DialProxy` at vfkit v0.6.4's commit, the vsock side wrapped as vz v3.7.1 wraps it | fail, 52/4 and 58/4 |
| the same `socat` with `ignoreeof` on the listening side | fail, 52/4 and 58/4 |
| the same tcpproxy, the vsock side given `CloseWrite()` and `CloseRead()` | pass, 1/1 |
| a relay that closes both sides on the first EOF, in Go and in Swift | pass, 1/1 |

The numbers are arithmetic.
The baseline is read after three API requests, so 4 is the listener and three leaked children.
52 adds the 48 requests of the two bursts (16 and 32), and 58 adds the six requests of the next section.
Through the vfkit-like relay a leaked child lived about 32 s, until incusd's idle close, as on the Mac.
So P1 needs no fault in Virtualization.framework, and either change to the relay clears it.

### vfkit can stop serving one socket (P2)

This one is read from source and seen on a Mac, and it is not reproduced on Linux.

tcpproxy's `serveListener` returns on the first `Accept()` error and never accepts again.
The error is reported only through `Proxy.Wait()`.
vfkit starts one proxy per vsock socket, keeps only its `Close()` and never calls `Wait()`, so the error is neither logged nor acted on (`cmd/vfkit/main.go`, `pkg/vf/vsock.go`).
The listening socket stays open, so a client's `connect()` still succeeds into the backlog and nothing serves it.
The agent socket has a proxy of its own and keeps working, which is the picture of #676.
Which `Accept()` error would start it is unknown: Go already retries `ECONNABORTED` and raises `RLIMIT_NOFILE`, and vfkit logs nothing.

On the Mac, about 70 concurrent `GET /1.0` wedged vfkit's side of the tunnel (2026-09-27, #791).
`forwarder-restart` reset the guest's count and the API stayed unreachable, with vfkit holding 6 fds on `vm.incus.sock` against 2 forwarder processes in the guest.
Only `isx vm restart` cleared it.
A later run wedged at bursts of 32, 3 times in 24 runs of `test-tunnel.sh`, and in 4 more runs a burst lost one request without a wedge (2026-10-31, #1874).
About one request in a burst of 32 came back as `Empty reply from server` within 0.1 ms (#1313).

None of this happens on Linux through the vfkit-like relay.
Bursts of 32, 70, 100 and 120 concurrent requests, repeated, never lost one, and with 3,992 leaked children in the guest a `GET /1.0` still took 1.7 ms.
So the wedge, the lost requests and the slow `isx list` are not the relay's close logic.
They are in vfkit's or vz's process, or in the framework, and only a Mac shows them.

### A second suspect: who owns the vsock fd

vz duplicates the framework's fd (`net.FileConn`) and then closes the original itself (`socket.go`, `newVirtioSocketConnection`).
Apple's API closes a connection with `VZVirtioSocketConnection.close()`, after which `fileDescriptor` reads `-1`.
The documentation does not say whether the framework also closes the fd when the connection object is deallocated.
If it does, it may close a reused fd number that now belongs to another connection, which would show up as unexplained EOFs or hangs.
This is unconfirmed.

### What may still be Virtualization.framework's

Whether the framework carries a close the host makes on its descriptor to the guest could not be read from source, and no relay could repair it if it did not.
vfkit never made that close, so its Mac data could not answer it.
The same held for sleep and resume: the half-open streams of P4 might have been a separate fault of the framework, or the leak above made visible by a backlog built up while the Mac slept.
Both were measured on a Mac with `isx-vm`, whose relay does close (#2031, stages 2 and 3).
A host-side close reached the guest, and every tunnel check passed.
Across a sleep, the launcher ended all 20 connections held before it, and the API answered 40 ms after the wake, where vfkit had kept all 20 open (docs/dev/PERFORMANCE-NOTES.md "The launcher's machine after a sleep, with the agent fixed, on a Mac").
That measurement did not ask whether the 20 would still have worked, and since #2851 the launcher ends none on a wake (see "The launcher's machine").

### What follows

- **isx replaces vfkit with a launcher of its own** (#2031, done).
  A small Swift program on Virtualization.framework, `isx-vm`, boots the VM and relays its two vsock ports with the relay of the next section.
  It removes vfkit, vz and tcpproxy from the path, so P1, P2 and P5 are no longer another project's code.
  It landed in three stages: the relay, tested on Linux and used as CI's bridge; a prototype measured against vfkit on the Mac runner, which was the go or no-go; then the shipped launcher.
  The cost is a third macOS binary to build, sign with the `com.apple.security.virtualization` entitlement and ship, and the session handling `VmManager` does for it.
- **No report is filed with vfkit** (decided 2026-11-13).
  isx is moving away from vfkit, so a fix there would not reach an isx user.
  The fix is known all the same: adding `CloseWrite()` and `CloseRead()` to vz's `VirtioSocketConnection` fixes P1 for every vfkit user, if the framework turns `shutdown(SHUT_WR)` into a vsock shutdown.
  Closing both sides on the first EOF does not depend on that.
  The Linux reproduction above is the record of the fault; no report existed in vfkit, vz or tcpproxy when searched (2026-09-26).
  A fix would also have to pass a vz release, a vfkit release and Homebrew, and isx pins no minimum vfkit version.
- **The test exception went with vfkit.**
  `TUNNEL_KNOWN_LEAK` and the `KNOWN` outcome of `appliance/test-tunnel.sh` let vfkit's leak pass on a Mac until the launcher became the Mac's relay; stage 3 removed them, so both forwarder checks are strict on a Mac as in CI.
- **No compensation is retired because a fix shipped.**
  `/wait`-based completion, the request and handshake watchdogs and strict parsing are correct on any transport and stay.
  The forwarder's inactivity backstop, the leak-layer diagnosis, the pool's TTL and `forwarder-restart` exist only because of P1 and P2.
  Each is retired by itself, with Mac evidence, once the launcher is the only relay a supported isx runs.

vfkit itself is maintained but slow: in the year to November 2026 it had 19 commits by people, all from its two maintainers, and outside pull requests waited months.
No fork is more active.
The alternatives fit less well: krunkit is a different engine that hardcodes a writable virtio-fs share as well, and Lima and Tart are whole VM managers.

## The launcher's relay

A connection isx closes is closed in the guest at once, so nothing piles up for a timeout to reap.
That is what the relay in `launcher/` is for (#2031).
A Mac runs it in `isx-vm` ("The launcher's machine"), and CI runs it as the bridge to the appliance's vsock ports.

`launcher/` is a Swift package, outside the Maven build.
Its module `IsxRelay` holds the relay and imports no framework, only the C library and `Synchronization` for one mutex.
A connection to the guest is whatever file descriptor a `dial` function returns, and `hangUp` gives it back to whoever owns it.
On a Mac those two will be Virtualization.framework's `connect(toPort:)` and `VZVirtioSocketConnection.close()`.
On Linux they are an `AF_VSOCK` socket to a QEMU guest and `close()`, in `isx-vsock-bridge`, which CI runs.
So the code that decides when a connection ends is the same in both places.

- **The first side to end ends the connection.**
  When a read from either side returns EOF or an error, the relay stops copying, calls `shutdown(SHUT_RDWR)` on the guest's descriptor and closes both descriptors, each once.
  The shutdown tells the guest at once, whatever `hangUp` then does with the descriptor.
  What was read from a side is written whole before that side is read again, so a reply the guest sent just before closing arrives complete.
- **A write that fails does not end it.**
  The side that refused the write has stopped reading, and it may have answered first: Incus does that when it turns an upload down while isx is still sending.
  The relay's write to the guest then fails before the other direction has carried the answer to the host.
  So that direction reads on and drops what it reads, and the connection ends when either side's read ends.
  A relay that closed both sides at the failed write lost the answer in about one of five such connections (`testAnAnswerArrivesFromAGuestThatClosesWhileTheHostStillSends`).
  What this gives up: the sender is not told at once that its bytes go nowhere, only when the side that refused them ends.
- **It gives up half-close.**
  A client that shut down its write side and waited for a reply would lose the reply.
  No client of the tunnel does that: `UnixSocketTransport` never half-closes, since Incus cancels a request on one, and `VmAgentClient` keeps its write side open until the agent hangs up.
  A new tunnel client must do the same.
  The first run of `isx-vm` on a Mac met one that did not: the appliance's tunnel checks made their agent calls through `nc`, and Apple's `nc` shuts its write side down at the end of its input.
  Every agent call under `isx-vm` came back empty, while under vfkit the same calls had always passed, since vfkit's relay did not carry that half-close to the guest.
  The checks now call the agent with `appliance/agent-call.pl`, which keeps its write side open on every host, and `appliance/test-agent-call.sh` holds it to that in CI on Linux and macOS.
  The relay was left as it is: one that passed the half-close on would still lose the answer of `forwarder-restart`, since the agent's `socat` in the guest waits only half a second after an EOF, and one that held the EOF back would be vfkit's relay again.
  In return the relay does not depend on the framework carrying `SHUT_WR`, which nobody has measured.
- **On a Mac its sockets have a send buffer of one chunk** (#3113, #3198).
  macOS gives a Unix stream socket 8 KiB, so a download wrote each chunk the relay read from the guest (`Relay.chunk`) in pieces of 8 KiB.
  The relay sets `SO_SNDBUF` to one chunk on each socket it accepts, which saved the launcher about 12% of its CPU on downloads (docs/dev/PERFORMANCE-NOTES.md "The Mac relay's Unix-socket buffers (issue #3113)").
  The descriptor the framework hands over for a guest connection is a Unix stream socket as well, and an upload writes to it, so the relay sets the same size there.
  That made an upload about 45% faster on the relay and vsock alone and about 36% faster through Incus (docs/dev/PERFORMANCE-NOTES.md "How `isx-vm` uses Virtualization.framework on the transfer path (issue #3198)").
  It also cut the launcher's CPU per GiB uploaded by about a third, measured with a client that kept macOS's 8 KiB send buffer.
  isx's own client sets 64 KiB, and with it the descriptor's share of the launcher's CPU is at most about 130 ms per GiB, so isx saves less than that third.
  Only the sender's buffer counts on macOS (#3173).
  XNU's `uipc_send` appends a stream's data to the peer's receive buffer past its size, and lowers the sender's send buffer by what is queued there; `uipc_rcvd` gives it back as the peer reads.
  So the receiver's `SO_RCVBUF` is never consulted, and the relay does not set it.
  On an upload the client's buffer, `curl`'s or isx's, sets how much the relay reads at a time, never the relay's own.
  On the client socket it made no transfer faster on the Mac measured; it is insurance for what was not measured, such as many bulk transfers at once or a Mac under heavy load.
  256 KiB, measured on the client socket alone, saved no more and would add 192 KiB to each of a connection's two sockets in the worst case below, about 75 MB more.
  A size the kernel refuses (`kern.ipc.maxsockbuf`) leaves the default, which works, so a failed `setsockopt` does not end the connection.
  On Linux the relay leaves the buffers alone, since their default is larger already.
  What it gives up is kernel memory, used only for data queued while a reader does not keep up, so the size is a ceiling and not a reservation.
  The worst case is every guest connection `GuestRoom` admits, stalled with both directions full: a chunk queued toward each client and the client's own send buffer toward the relay.
  That is about 14 MB while clients keep macOS's default send buffer of 8 KiB, by arithmetic and not measured.
  A client that raises its own send buffer raises it by the difference times the connections `GuestRoom` admits.
  isx raises its own (`UnixSocketTransport.MAC_SEND_BUFFER`, "macOS vsock robustness"); at 64 KiB that makes about 25 MB when every connection is isx's.
  The framework's descriptor adds up to 56 KiB more per connection queued toward the guest, about 11 MB more by the same arithmetic.
  And up to a chunk rather than 8 KiB can queue toward a client before the relay stops reading the guest.
  The relay's own pending buffer is unchanged: it is allocated only while a write would block, and the launcher's memory measured the same at every socket size.
  `testAClientThatIsSlowToReadHasRoomQueuedForIt` holds the direction toward the client to that: a guest gets about 80 KiB out to a client that has stopped reading, where it got 24 KiB at 8 KiB.
  Measured through the tunnel, Incus sets a download's pace, and an upload ran at about half a download's rate before it reached the forwarder (docs/dev/PERFORMANCE-NOTES.md "What caps a transfer through the Mac's tunnel (issue #3173)"), until the framework's descriptor got its chunk of send buffer (#3198).
  Incus's own share is the CPU its file API spends per SFTP packet, not isx's requests, and the VM has few vCPUs to spend it on.
  So the appliance's incusd sends larger packets (`appliance/incus/0028`, appliance/DESIGN.md "Incus backports"; docs/dev/PERFORMANCE-NOTES.md "How isx uses Incus on the transfer path (issue #3199)").
  A 64 KiB send buffer on the client saved the launcher 16 to 28% of its CPU on an upload without making it faster through Incus, so isx sets one on its own sockets ("macOS vsock robustness").
- **The accept loop does not end on an error.**
  It retries `EINTR` and `ECONNABORTED` at once.
  When the process is out of descriptors or memory it reports the error once, waits 100 ms and accepts again, so the connection waiting in the backlog is served when there is room.
  It returns only when the listener is no longer a listening socket or the relay's event loop has ended, and the caller treats that as fatal.
  An event loop whose wait fails closes every connection it holds or was handed, so none is left accepted and unserved.
  A loop that ends on its first error leaves a socket that accepts connections and serves none, which is the suspected cause of P2.
- **One event-loop thread per relay multiplexes every waiting and active connection (`kqueue` on macOS, `epoll` on Linux).**
  The loop carries both directions of every connection on non-blocking descriptors (`O_NONBLOCK`, since macOS's `send` does not take `MSG_DONTWAIT`), so no call of one thread has to end a call of another.
  The first version did depend on that: a thread per direction, each in a blocking `read()`, and a `shutdown()` to end the other's read.
  On macOS it kept a connection the guest had closed, the host still sending into it, in 3 of 600 rounds, until the host closed too.
  That is the fault this relay exists to remove, and Linux never showed it.
  The cause is in XNU, read in the published source (xnu-11417): `soreceive()` on a Unix socket can release the socket's lock in `uipc_rcvd()` just before it sleeps, and then sleeps without looking at the socket's state again.
  A `shutdown()` from another thread in that window wakes nobody, and what the peer sends afterwards is dropped without a wakeup.
  The second version used one thread and two buffers of `Relay.chunk` per connection in `poll()`, so a full room held a thread and two buffers for every connection in it.
  One reactor thread shares a single scratch buffer of `Relay.chunk` across all connections and allocates a per-direction pending buffer only while a write hits `EAGAIN`, releasing it as soon as it drains.
  What it gives up: a call that blocks on the loop delays every connection of that relay, where a thread per connection kept a stall to one.
  So every socket call on it must return at once, and the callbacks it runs (`log`, `hangUp`) must not wait for anything.
- **It watches only descriptors a direction needs next.**
  A direction waits for its source to be readable or, while bytes it read are still unwritten, for its destination to be writable.
  When neither direction watches a descriptor, it is removed from `epoll` or `kqueue`.
  A side that closed is reported on every `epoll_wait` even with an empty event mask, so leaving it registered while its unwritten bytes wait would spin (`testWhatAHostSentBeforeClosingWaitsForAGuestThatReadsLate`).
  When a connection ends, the guest's descriptor is removed before `hangUp`, because on a Mac `hangUp` closes it later, on the main queue.
  The client's descriptor is removed by its `close()` alone: the relay accepted it and never duplicates it, and both `epoll` and `kqueue` drop a descriptor whose last copy is closed.
- **Only the hand-over that finds the loop's inbox empty wakes the loop.**
  The accept loop, a dial and a grant of room hand their connection to the loop through one inbox under a mutex, and the loop takes the inbox whole after every wait, before it waits again.
  So while the inbox holds anything, a wake is still pending or the loop has yet to take the inbox, and a hand-over to a non-empty inbox needs no wake of its own (`testConnectionsHandedOverFromManyThreadsAtOnceAreAllServed`).
- **Long-lived threads are never a Dispatch queue's.**
  Each accept loop and event loop runs on a pthread of its own, because a Dispatch queue's pool is bounded and long-lived waiters would starve other work.
  When no thread can be made for a synchronous dial, the connection is closed and counted as refused.
- **It counts what it holds.**
  `waiting`, `held`, `total` and `refused` per socket are what the launcher's control socket will report in place of the `lsof` guess in `leakLayer()` (stage 3).
  `waiting` is the host connections whose `dial` has not returned: a guest that stopped answering shows there, where `held` stays at zero.
  The bridge prints them on `SIGUSR1`.
- **The socket is the user's alone.**
  `Relay.listen` sets mode `0600` before it listens, replaces a socket a killed process left behind, and refuses to remove anything that is not a socket.
  It does not check whether a live process still listens there, so running one launcher per VM is the caller's job (stage 3).
  A path too long for a socket address is an error, never truncated to another path.

The package's tests drive the relay over socket pairs, with no VM (`swift test` in `launcher-linux`, the bundle under `xcrun xctest` in `launcher-macos`).
A test of the relay that has not finished after 60 s ends the run and is named, since a test blocked in a read, a write or a close cannot be failed from another thread (#2265).
The regression test is `testAHostCloseReachesTheGuest`: the guest's end must see the end within a second of the host closing.
With the relay changed to vfkit's logic that test fails, and so do the guest-close test and the burst test, which finds 128 connections still held.
`testAnAnswerArrivesFromAGuestThatClosesWhileTheHostStillSends` runs 400 rounds, which is what showed the macOS fault above in `launcher-macos`.
Over a real vsock, `integration-tests` runs the unmodified `appliance/test-tunnel.sh` through the bridge, then requires that the bridge holds no connection and none is waiting.
The `macos-role` job bridges with it too, so isx's own requests cross the relay: `isx init`, two template builds, branches and an MCP session.
Linux differs from macOS in one place the tests allow for: Linux reserves a descriptor for `accept()` before it blocks, so at the limit an accept already waiting still takes one connection.
They also differ in how a listener closes under a blocked `accept()`.
On Linux `shutdown()` ends that `accept()`; on macOS it does not, and `close()` waits for the `accept()` to return.
A stack sample on a macOS runner caught that wait, which at times lasted over a minute: it was the hang of #2265.
So the tests close a listener on a thread of their own and connect to it every 50 ms until the close returns, since a connection makes `accept()` return.
The test's guest refuses every dial from then on, so a connection the relay accepts there leaves no guest end open and no dial waiting.
The relay itself never closes its listener, but a launcher that stops serving a socket must not close it under `serve()` either.

What CI cannot show is the framework's half: that a close on its descriptor reaches the guest, and how the relay behaves under bursts, held connections and sleep on a Mac.
Those were measured against vfkit on the Mac runner before the launcher shipped, with its prototype ("The measurement and the rule").

## The launcher's machine

`isx-vm` starts isx's VM on Virtualization.framework with the relay above in front of its vsock ports (#2031).
Every macOS release ships it as `isx-vm-macos-aarch64`, and the Homebrew formula installs it beside `isx`.
It replaced vfkit after its prototype was measured against vfkit on one Mac (docs/dev/PERFORMANCE-NOTES.md, the launcher's sections).

isx is its only caller, so it takes arguments of its own, each with one value (`VmManager.launcherCommand`, read by `VmSpec`): `--disk` (or `--disk-nosync` for swap) for each disk in the guest's order, `--nat <mac>`, `--console`, `--share <tag>=<dir>`, `--vsock <port>=<path>`, `--clock-port` and `--control`.
An option it does not know is refused by name with exit code 64, so a device isx asked for is never missing from the machine without a word.
An `isx-vm` older than `--disk-nosync` refuses it that way, and one on the PATH or in `~/.local/bin`, such as a JBang install's, is not replaced by an upgrade of isx.
So each start first asks the launcher for that option alone, and one that refuses it by name gets the swap disk as a plain `--disk` and a warning to update it (`VmManager.launcherNosync`).
One that does not answer in time, or cannot be asked, gets a plain `--disk` with no warning, since that costs one boot's swap flushes, while `--disk-nosync` sent to an older launcher would stop the VM from starting.
The arguments and what a wake needs are in the module `IsxVmCore`, which imports no framework and is tested on Linux as well (`VmSpecTests`, `WakeTests`).
The machine itself is `launcher/Sources/isx-vm`, which only a Mac compiles.

**isx finds it beside itself, and starts it from the app bundle.**
`VmManager.findLauncher` takes the `isx-vm` beside the `isx` on the `PATH` (Homebrew and `install.sh` install both in one directory), then `~/.local/bin`, then the `PATH`.
The VM's app bundle (`incus-spawn-vm.app` in the VM's state directory) links `Contents/MacOS/isx-vm` to it, so macOS takes the permission dialogs' text from the bundle's `Info.plist`.
Its own output goes to `isx-vm.log`, never `vm.log`, which it writes the console to.
A JBang install has no `isx-vm`: on a Mac, a JBang user downloads `isx-vm-macos-aarch64` from the release, or uses Homebrew.

**The control socket replaces vfkit's REST endpoint and the `lsof` guess.**
`vm.control.sock` in the VM's state directory, for this user alone, takes one verb a connection, as the guest's agent does (`Control`, `VmControl`).
`state` answers `running` or `stopping` with the launcher's pid, `counts` gives each relay's `waiting`, `held`, `total` and `refused`, and `stop` stops the machine as `SIGTERM` does.
Both the request read and the reply write are bounded by a monotonic deadline that `Control` sets, so a stalled peer cannot hold the loop.
`stop` runs only after the reply is written and the client closed, so `exit(0)` cannot race with `"stopping\n"`.
isx reads the Incus relay's `held` as the forwarder connection count (`isx vm status`, `isx doctor`, `leakLayer()`), where it once counted vfkit's descriptors with `lsof`.
A stop asks the guest's agent first; a guest that did not go down by itself is stopped on the control socket, with `SIGTERM` as the fallback, and either cuts the disks off as a power cut would.
It can do no more than a signal from the same user could, and it interprets no other bytes.

**A launcher isx lost track of is still the VM, and no second one starts on its disks.**
`isRunning()` reads `vm.pid` alone, so a pid file lost while the launcher runs (an older isx still open, a crash, a cleaned state directory) would let a start put a second `isx-vm` on the same disks.
So the last step before a launch looks for an `isx-vm` of this user whose arguments name this state directory's `disk.img`, adopts it as the VM, and launches nothing (`adoptHypervisorOnDisks`).
A VM that isx 0.5.3 or earlier started under vfkit is still running on a Mac that has not rebooted or run `isx vm restart` since (#2378).
isx no longer adopts, stops or moves it.
But while a vfkit process names this `disk.img` in its `virtio-blk,path=` argument (`VmManager.DiskHolders`), every start, stop, restart and disk change refuses, and says to reboot or stop it with the previous release.
They all ask `runningOrAdopted()` first, and that is where the refusal is.
Its pid file and sockets are kept, since that release stops it by them; `uninstall.sh` still takes it for the VM and kills it.
It costs no process listing of its own, since the one that looks for an `isx-vm` on these disks matches vfkit too, and it gives up only the automatic move to `isx-vm`, which a reboot does instead.
`isRunning()` does the same when `vm.pid` names no VM, before it removes the VM's sockets as stale, so a restart can still ask that guest to shut down.
It lists processes, so it runs only before a launch and when `vm.pid` names no VM, never on the branch, start or shell path of a running VM.
The other way round holds too: an older isx still running after the upgrade, an open TUI or an `isx mcp` session, takes an `isx-vm` pid for a stale one and deletes `vm.pid` and the vsock sockets.
The control socket survives, since that isx never knew it, and its `state` names the launcher's pid, so `isRunning()` records it again (`adoptRunningLauncher`) rather than let the next start put a second VM on the same disks.
Incus stays unreachable until `isx vm restart` brings the sockets back.
So every launch of the VM, the automatic one included, first restarts a drifted proxy service, one of another version or an older config (`ProxyHealthCheck.restartDriftedBeforeVmStart`, #2552): after `brew upgrade` the service still runs the old proxy, which reaches the same cleanup on its registry reads.
It costs one health request on the loopback, against a launch of seconds.
A restart asks it once, only after nothing else can stop the restart, since it cuts the instances' connections, and its start does not ask again.
The TUI and `isx mcp` cannot be restarted for the user.

**The first restart after the upgrade does everything that can fail before it stops the VM** (#2552).
It changes three things at once: the launcher, the kernel and the root disk of the new release.
So it looks for `isx-vm` first, and a missing one (a JBang install) fails the restart with the VM still running and the install advice for how this isx was installed (`VmManager.launcherMissing`): the formula's `brew reinstall`, `install.sh`, or the release's asset checked against its `SHA256SUMS`.
It then downloads the new kernel and disk image while the old VM runs, which boots from memory, so replacing its files is safe.
A download that fails stops nothing, and a start whose download fails warns and boots the old root disk with the kernel it came with, so an offline dev build still starts, and an old image is never extracted under the new version's stamp.
Both files download beside the current ones and move into place only once both arrived, and the appliance's `version` file is written last, so a partial download is retried in full.
macOS may ask again for the home folder and the local network, since the program asking is new.
`isx-vm` is signed ad hoc, so its designated requirement is the binary's hash; whether each release asks again is for the Mac to show.
When the host side is at fault and the VM is not short of memory, an unreachable Incus is answered with `isx vm restart` (`VmManager.unreachableAdvice`), never the Linux remedies of the generic diagnosis.
A removed Incus socket goes straight to that advice, since no forwarder restart brings a host socket back.
A control socket that exists and does not answer is not taken for a dead launcher: the launcher started with that socket is looked for among the user's processes before anything is cleaned up as stale.
A launcher that answers `stopping` still holds the disks, so it is adopted too, and a stop waits for it rather than signalling it at once; only one whose pid is `vm.pid`'s is asked to stop, never another machine's.
The Incus socket counts as removed only while the control socket answers: the launcher makes that one last, so a booting VM, which has neither yet, is not told to restart.

vfkit's defaults are not the specification.
Each setting is chosen for isx, and where it is vfkit's own that is a decision too:

| Setting | `isx-vm` | vfkit, as isx runs it | Why, and what it gives up |
|---|---|---|---|
| Disks | host page cache; a guest flush is an `fsync()` on the root and data disks (`--disk`), and nothing on the swap disk (`--disk-nosync`, `synchronizationMode: .none`) | host page cache, a guest flush is an `fsync()` on every disk | No boot reads what an earlier one swapped out, so the swap disk needs no durability. A later boot reads only the swap header the first boot's `mkswap` wrote, and `rcS` writes it again when `blkid` finds no swap signature. It gives up the swap writes a host crash catches in the page cache, and the launcher and vfkit no longer run on identical disks. A header such a crash tore is refused by `swapon`, and `rcS` then writes a new one rather than stop the boot. It was taken without a measurement, because the swap disk needs no flush at all (PR #2991); Linux rarely asks a swap device for one, so the time saved may be small. |
| Initial ramdisk | none | required, so isx wrote an empty one | The appliance kernel is built without support for one (`CONFIG_BLK_DEV_INITRD=n`) and the framework does not ask for one. Nothing is given up. |
| Network | the host's NAT, with isx's fixed MAC address | the same | isx finds the VM's address in the host's DHCP leases by that MAC address (`VmNetwork`). |
| Console | written to a file that is not appended to | the same | isx reads a boot's console from the start of the file. |
| Home share | read-only at the hypervisor | writable; only the guest's `-o ro` mount keeps it read-only | Root in the guest can remount a share, and cannot change what the hypervisor refuses. It gives up nothing isx does: the guest never writes there. |
| Entropy device | present | absent (isx passes no `virtio-rng`) | The guest's random numbers come from the host from the first moment of a boot; the kernel has the driver (`CONFIG_HW_RANDOM_VIRTIO`). One more device in the machine; the measurement records when the guest's pool is ready under each. |
| Memory balloon | absent | absent (isx passes no `virtio-balloon`) | Nothing in isx would ask the guest for memory back, and a device nobody drives is only surface. The framework's balloon takes only a target size the host sets (`targetVirtualMachineMemorySize`), and its configuration offers no free page reporting, so the guest freeing memory does not return it to the Mac. On a Mac a lower target takes the memory from the guest but at first gives back only a small part of the machine process's footprint, and more of it, over cache the guest had freed, only when macOS runs short of memory. A guest that needs more than the target gets it only slowly, as the balloon deflates (docs/dev/PERFORMANCE-NOTES.md, "What a balloon target gives back on a Mac", #2741). |
| Open descriptors | the limit is raised at start as far as the process may go (`Relay.raiseDescriptorLimit`) | the same, by Go's runtime | A connection holds two descriptors in the relay, and macOS starts a program with room for 256, so about 120 connections. Above that the accept loop only waits and retries, and later connections sit in the backlog. Nothing is given up. |
| Control endpoint | a control socket: state, the relays' counts, stop | a REST socket | isx asks the guest's own agent to shut down first, and the appliance has nothing behind the power button vfkit's endpoint presses. What isx needs of the launcher is its counts and a stop. |
| Stop | `stop` on the control socket, `SIGTERM` or `SIGINT` stops the machine at once | presses the power button, waits five seconds, then stops it | isx asks for it only after the guest was asked and did not end. |
| Guest clock | set after each wake, on a new connection to the guest agent | set after each wake, on one connection kept for the process's life | See below. |
| Guest connections | each `VZVirtioSocketConnection` is kept while its descriptor is in use, and closed through the framework once | the descriptor is copied, the framework's own closed and the object let go | The framework closes a connection's descriptor when its object is closed or released, so the relay hands back exactly what it was given (`GuestConnections`). |
| Guest connections at once | at most 192, the three relays together; the next waits for one to end (`GuestRoom`) | no limit | The framework's own process holds a descriptor for each and has room for 256; the one that does not fit stops the machine. See below. |

The signature is ad hoc and carries one entitlement, `com.apple.security.virtualization`, which the framework requires before it starts a machine (`launcher/build-isx-vm.sh`, `launcher/isx-vm.entitlements`).
It needs no certificate, key or Apple account, and CI makes it.
vfkit's entitlements file also lists the two network entitlements of the App Sandbox, which mean nothing to a program outside that sandbox.
The build script reads the entitlements back from the signature and fails unless they are exactly that one.

**On a wake the launcher sets the guest's clock and leaves every connection open** (#2851).
An open `isx shell` therefore survives a sleep, and so does the agent in it: Incus kills a command whose control connection ends, so ending the connections on a wake killed every agent in a shell.
That is what the launcher did from #2031 until #2851, on the reasoning that a connection may have died on either side while the host slept.
No measurement showed a benefit: the API answered as fast after a wake under vfkit, which ended nothing, as under the launcher that ended every connection (docs/dev/PERFORMANCE-NOTES.md "The launcher's machine after a sleep, with the agent fixed, on a Mac").
A connection that did die is found by isx as before: shells and event streams are cut after `EXEC_SILENCE_LIMIT_MS` and `EVENTS_SILENCE_LIMIT_MS` without even a pong, requests have watchdogs, and a pooled connection that closed is replaced, a request sent whole being sent again only when running it twice does no harm.
What this gives up: a connection left half-open by a sleep is noticed only after that silence limit, where it was cut at once; the shell then reconnects, and its agent survives only inside zmx or tmux.
An `isx ssh-proxy` stream has no silence limit of its own, so a half-open one lasts until the person ends `ssh`, as it did under vfkit.
Whether every connection survives a long sleep under `isx-vm` is what `bench/vm-launcher-compare.sh --sleep` measures (`wake_streams_delivered`, `wake_shell_survived`): on a Mac all 20 streams and an open shell survived 60 s and 600 s of sleep, as under vfkit (docs/dev/PERFORMANCE-NOTES.md "The launcher's machine keeps its connections across a sleep, on a Mac").
The guest does not run while its host sleeps, so its clock is behind by the time asleep.
The launcher sends the host's time to the guest agent (`guest-set-time`), on a connection of its own for each wake, tried up to five times a second apart since the guest is waking too.
vfkit kept one connection for all wakes and stopped setting the clock for good when that one could not be made.
The clock is set for one wake at a time, on a serial queue, since the guest agent serves one client at a time.
The appliance's agent listens since #2282, and on a Mac it answered `guest-set-time` under vfkit as well.
With an appliance from before that fix, after a sleep of 62 s the guest was 59 s behind 10 s after the wake, with vfkit as with `isx-vm` (docs/dev/PERFORMANCE-NOTES.md "The launcher's machine with 192 connections held, and after a sleep, on a Mac").
With the fixed appliance, the guest's clock was set after a 62 s sleep under `isx-vm`; vfkit's VM came back 61 s behind in the same round, but its tunnel had wedged earlier in it, and outside a bench round vfkit set the clock within a second (docs/dev/PERFORMANCE-NOTES.md "The launcher's machine after a sleep, with the agent fixed, on a Mac").
A second wake while the first is still being served sets the clock again afterwards, since the guest stood still once more.
The launcher learns of a wake from two clocks, one that counts the time asleep and one that does not (`SleepWatch`), read every two seconds.
That needs no system notification, so no AppKit and no IOKit in a program with no other use for them.
What it gives up: the wake is noticed up to two and a half seconds late, and the process wakes every two seconds to ask.

**The relays have at most 192 connections to the guest open at once, all three together.**
A host connection beyond that is accepted and waits, and is dialled when another one ends.
The limit is not the launcher's own.
Virtualization.framework runs the machine in a process of its own, `com.apple.Virtualization.VirtualMachine`, which holds one descriptor for every vsock connection.
That process has room for 256 descriptors, and the connection that does not fit stops the machine.
On the Mac `isx-vm` accepted 248 of 400 connections asked for, and the framework then stopped the machine with "Internal Virtualization error" (docs/dev/PERFORMANCE-NOTES.md "The launcher's machine stops at 248 held connections, on a Mac").
`isx-vm`'s own limit was raised and had room, and it cannot raise another process's.
vfkit runs the machine on the same framework and limits nothing, so the same load would stop its machine too; that was not measured, since vfkit's tunnel fails earlier.
192 is three quarters of the 256.
The rest is for what that process has open anyway (8, if the 248 filled it), for the files of the home's share, which it opens as well, for the clock's own connection after a wake, and for connections whose close is still on its way to the main queue.
How many descriptors a busy share takes is not known: the measurement records that process's count, with connections held and after the share was read under isx.
With the limit the machine stayed up on the Mac with 192 held, and between 47 and 56 of the 256 were left, since the count read that day is an upper bound (the same section of the notes).
The room is one non-blocking FIFO queue for the process (`GuestRoom`), since the three sockets' connections are counted together in that other process.
A connection that waits holds no thread and is counted as `waiting`, as one inside a dial is, and the relay says once that the room is full.
One whose client left while it waited is closed without a dial and counted as `refused`: its request would otherwise reach the guest after its sender gave up on the answer.
The relay's event loop watches waiting clients for peer close (`EV_EOF` on macOS, `EPOLLRDHUP` on Linux) while the room is full, so callers that give up are dropped at once rather than accumulating descriptors.
On Linux a waiter that only half-closed keeps its place and is dialled when given room: the guest gets what it sent, and the client gets no reply, as with the per-connection threads this loop replaced.
On macOS `poll` reports a half-close as a hang-up, so such a waiter is refused like one that closed.
What the limit gives up: with 192 connections held, the next one waits for as long as they stay, whoever asks, the next `isx` command and `isx doctor` included.
Refusing it at once was the alternative, and lost: a burst of short requests beyond the room would then fail where it now only takes longer, and one isx process holds at most 150 of the 192 (its own cap, below).

**One isx process also caps its own connections, at 150 on macOS** (`UnixSocketTransport`).
The cap predates the launcher: it was 48, to keep one process from piling streams onto vfkit's forwarder, and it fails open after 10 s rather than wedge a burst.
It was set well above one operation's need, which stopped being true once the overview ran an exec in every running instance (#2527).
Each exec then held five connections, so with 30 instances running the execs took every permit, and a finished command's `/wait` waited past the 5 s Incus keeps a finished operation.
So a bounded exec is now admitted before it is posted, and only as many run at once as fit in the cap with all their connections each (`IncusApi.BOUNDED_EXECS`).
Since #2626 an exec holds four, so the window below is (150 − 4 − 1) / 4 = 36.
What this gives up: the reads run in a rolling window of 36 on macOS, so N reads take about N/36 times one read, not the time of the slowest one.
For 30 instances whose reads all time out, that is one wave of 13 s (the 10 s limit and the 3 s kill grace).
Only probes wait in the window: the overview's reads, and `isx mcp`'s probes of instances other sessions hold (`probeElsewhere`), of its own tasks' states and of the task a person joins (`TaskJoin`).
So with more instances to ask than there are slots (36 on macOS, 62 on Linux), a task start waits for the waves before its own.
The execs that `isx mcp`'s waits hold open for as long as a task runs are not admitted, so they have a cap of their own, `Tasks.MAX_BLOCKED_EXECS` (design/mcp.md "A wait blocks in the guest").
The window does not count the connections of those execs, five each since their stdin stays open, so with every one of them blocked the probes and the execs together can ask for more than the cap.
On macOS that takes a task start that asks about 27 or more instances other sessions hold.
The end of such a probe can then come too late to be read, and the tasks running in its instance are not counted against `max-concurrent-tasks` for that start.
Making the window smaller by those connections was the alternative, and would slow every overview, which holds no such exec.
On Linux there is no forwarder for the cap to protect: the socket is incusd's own, so its cap is 256, a brake on a runaway that leaves most of the 1024 descriptors a process's soft limit commonly allows.
That was 50 execs at once, so the overview read 50 instances in one wave: with 40 instances whose reads took 1.5 s each, 2.5 s instead of 8.7 s (docs/dev/PERFORMANCE-NOTES.md "The overview's reads against the connection cap, on Linux").
On a Mac the launcher's 192 is the real limit, and it holds every process's connections at once.
So the macOS cap is 150, which gives 36 execs at once: one process stays under the room, with 42 left for the next command.
Those 42 are shared with what stays open meanwhile, an `isx shell`'s exec sockets and the proxy's connections included.
At the old 48 the overview read 31 guests whose reads took 1.5 s each in 7.1 s; at 96 and at 128 it took 3.9 s, and neither lost a read (docs/dev/PERFORMANCE-NOTES.md "The overview's reads against the connection cap, on a Mac").
At 150 the native build read them in 1.2 s, and two overviews at once took 1.4 s each, holding 191 of the 192 and losing nothing.
What 150 gives up: two fan-outs at once, two overviews or an overview and a TUI refresh, can ask for more than 192 together.
The connection past the room then waits in the launcher until another ends.
When the guests answer, as in that run, the second command only takes longer.
When they hang, each read holds its connections for its 10 s limit and the 3 s kill grace.
Incus gives an exec 10 s for its websockets to connect, so a connection that waits in the launcher longer fails its exec, and that read comes back `unknown`.
96, half the room, was the alternative that leaves room for two.
It gives 22 execs at once since #2626, so 150 reads 23 to 36 instances in one wave where 96 takes two.

**A batch of probes shares one operation subscription, and an exec opens its sockets at once** (#2626).
An exec in a probe batch (`IncusClient.probeBatch`, opened by the overview's `GuestRead.readEach`) learns when its command ended from one `/1.0/events?type=operation` subscription the batch holds (`OperationWatcher`), not from a `/wait` of its own.
It registers its operation's id right after the post, before its sockets open, and Incus starts the command only once they are connected, so the end cannot come before the registration.
An operation that ends before anyone registered it is kept among the last 256 ends.
The exec then opens control, stdout and stderr at once, and connects and closes stdin beside them (`IncusApi.openExecSockets`), so over the tunnel the four vsock connects overlap instead of following one another.
If one handshake fails, the others are closed once theirs end, so no connection outlives the failure.
An exec therefore holds at most four connections: control, stdout, stderr, and either stdin's handshake or a `/wait`.
So `CONCURRENT_EXECS` is the cap less the pool's idle connections and the batch's subscription, divided by four: 36 on macOS and 62 on Linux (at the old cap of 48 it was 10 on macOS, three waves instead of four for 30 instances).
A probe discards its stderr, so its drain waits for stdout alone and closes stderr once stdout is done, rather than waiting up to `OutputDrain.IDLE_MS` for a close frame that never comes.

What the subscription gives up: when it ends while execs wait, each of them asks `/wait` from then on, and one whose command ended more than 5 s earlier gets a 404 and no exit code.
A subscription that goes silent without ending is not noticed before the probe's limit: the probe is then killed, and its end asked of `/wait`, so a command that did end in the last 5 s is still reported, as killed.
The batch is short, one read of the overview, and its subscription is pinged like the TUI's, so both are rare.
A `/wait` for each exec was the alternative, and costs one connection and one request per exec, as well as the 404 when a finished command's `/wait` waits for a connection.
Unbatched execs, the task status poll and builds, keep their `/wait`.
On Linux the batch measured no faster, since incusd's own socket makes a handshake cheap and 30 probes fit in one wave (docs/dev/PERFORMANCE-NOTES.md "Probe batches on one operation subscription, on Linux").
The gain is the Mac's: with 31 guests whose reads take about 1.5 s each, `isx overview` went from 6.7 s to 5.1 s (docs/dev/PERFORMANCE-NOTES.md "Probe batches on one operation subscription, on a Mac").

The framework's objects are used on the main queue alone, the queue the machine is made on.
Each relay reaches the guest through `dialAsync`, which asks the main queue to connect and delivers the descriptor back to the relay's event loop when ready.
No thread is spawned and no semaphore blocked for it, and nothing on the main queue waits for a relay.
A connection that ends is closed there too: `hangUp` hands the close to the main queue and returns before it, since the relay has already shut the descriptor down.
The relay decrements `held` after `hangUp` and before returning room to `GuestRoom`, so the close is queued on the main queue before the next connect and `held` never exceeds the room limit.
Apple's page for `VZVirtioSocketConnection.close()` names no queue, so the launcher keeps to its rule rather than lean on that silence.
What it gives up: a guest descriptor stays open for a moment after the relay has counted its connection as ended, until the main queue reaches the close.

### The measurement and the rule

Stage 2 measured the prototype against vfkit on the Mac runner, through the stage's own script, which ran `isx-vm` in vfkit's place on vfkit's command line.
The rule was the design's: go when a host-side close reaches the guest, and failures and latency are no worse than vfkit's.
A host-side close reached the guest, `isx-vm` passed every tunnel check where vfkit failed them, and its one slower row, a branch to its prompt at 455 against 387 ms, was accepted (docs/dev/PERFORMANCE-NOTES.md, the launcher's sections; the records are on PR #2197).
That script went with vfkit's command line.

### Comparing the shipped launcher with vfkit

`bench/vm-launcher-compare.sh --old=<isx> --new=<isx>` compares the Mac's own VM under two isx builds: one that runs vfkit, such as the previous release, and one that runs `isx-vm`.
It needs no vfkit code in this repository, since the old build brings its own.
Each round restarts the VM under each build in turn, in alternating order, and measures the start and the stop, idle memory and CPU of the launcher and of the framework's machine process, the machine's descriptors, a branch to its prompt, exec, disk, share and network throughput in an instance, and the tunnel under load (`appliance/measure-tunnel.sh` on the VM's sockets).
With `--sleep` it also puts the Mac to sleep for a minute under each, which needs `sudo -n pmset`.
It prints each metric's median, range and count, and flags the new build where its median is worse by more than a tenth.
Every exec in its probe instance is bounded (`PROBE_TIMEOUT`, 150 s, above the download's own limit), since one stalled vfkit exec once held a side's later samples for 16 minutes; a cut exec is counted as `probe_timeouts` and leaves its sample out.
The bound sends `SIGTERM`, then `SIGKILL`: a bare alarm does not end `incus`, whose Go runtime takes `SIGALRM`, and a stalled exec ran 1666 s under one on the Mac.
Each build boots the appliance of its own version, so a release against a build of another version replaces the VM's root disk at every switch, and idle memory then compares guests as much as launchers (#2579).
The script records the appliance each start booted and whether it replaced the disk, and its summary says when the two sides did not run one appliance; two development builds resolve the same one.
At idle it also saves the machine process's `footprint` and `vmmap -summary` and the guest's own memory in use, so a difference in resident memory can be taken apart.
The download is the first 100 MiB of a kernel tarball from kernel.org's CDN, since Cloudflare's speed test answered 403 from the VM under both launchers.
A download that is not one (a refusal or a challenge page) counts as `net_failed` and never as 0 MB/s.
`measure-tunnel.sh` takes no latency at a count held at the relay's room (`ROOM`, 192), where every new connection waits for a held one to end.
It leaves the VM under the new build.

## The VM's memory

Every instance on a Mac shares the memory of one VM.
Its default was once a lower share than now, with no recorded reason, and eleven instances overloaded a VM of 12.8 GiB on a 32 GiB Mac while 19 GiB stayed outside it (#3562).
The default is now one share of the Mac's RAM, `VmManager.DEFAULT_MEMORY`, with no lower value for a small Mac (#3568).

**What it gives up is the desktop's memory.**
The VM's memory is its RAM size, not a ceiling: what the guest has touched, the Mac does not get back while the VM runs, since the machine has no balloon ("The launcher's machine").
On an 8 GiB Mac the VM can hold 4.8 GiB, which leaves macOS 3.2 GiB.
How a small Mac's desktop fares beside a build has not been measured; a lower share or a floor kept for macOS would need that measurement.

**`vm.memory` in `config.yaml` is the only override** (`VmConfig`).
An environment variable once set the size, and the isx that happened to start the VM read it, so the VM's size depended on the shell, the TUI or the login agent that started it.
The setting is host config alone, so no template or cloned project can size the VM.
A value out of range is moved into it with a warning rather than refused, so a typo does not leave a person without a VM.
A number without a unit is ignored with a warning, since it would mean bytes.

**A Mac's first setup shows the size and asks** (#3572).
Before that a person learned of the setting from the docs, or once the Mac ran short of memory, when changing it stops every running instance.
So the question is one of the first run's, answered before the VM's first start (`InitCommand.vmMemoryUndecided`).
Enter accepts the default and writes nothing: writing it would pin that person to today's value.
Nothing records that it was accepted either; the init-complete marker keeps a later run from asking.
What it gives up is an existing user's choice: Sanne decided that a Mac init set up before gets no new question.
A run stopped before it completed asks again, unless a size was typed or its VM already runs.
Without a terminal init takes the default and names the setting, and `isx init --plan` says the same in the VM step's note.

**A changed size waits for a restart, which only the person starts**, since it stops every running instance.
`isx vm status` shows the running size and, when it differs, the configured one and the command that applies it.
It is not a `RestartReason`: those are for an upgrade the person may not know of, and the TUI's header would show it to everyone whose VM an older isx started.

**The running size is read from the launcher's own `--memory` argument**, as its disks are (`DiskHolders`).
A state file beside `vm.pid` would know nothing of a VM an older isx started, which is the case every upgrade to the new default meets.
Asking the control socket would need a new verb, which a launcher already running does not answer.
It gives up the size when macOS does not show the process's arguments; the text then leaves the line out and `memory_mib` is empty.

## The macOS VM outlives whatever started it

The launcher is started as the leader of a new session, not as a plain child of `isx`.
A plain child stays in the starting command's process group and on its terminal, and both take it down.
Closing the terminal hangs up every process on it.
Ctrl+C reaches the whole foreground group, so interrupting the command that happened to start the VM stopped the VM.
And launchd kills whatever is left in a job's process group once the job exits, so the login agent, whose `isx vm start` exits as soon as the VM is up, killed its own VM a few seconds later (#971).

Java has no `setsid`, and macOS ships no `setsid` command, so the VM is started through `/usr/bin/perl -MPOSIX=setsid -e 'setsid(); exec …'`: perl replaces itself with the launcher, so the pid `isx` records is the VM's.
Linux has util-linux's `setsid`, which execs the command in its own place too when, as a child of the JVM, it is not a process group leader; `OwnSession` prefers it and falls back to perl.
Ignoring SIGHUP (`nohup`) was rejected because it covers one of the three cases; `AbandonProcessGroup` in the agent's plist covers another one only.
Launching the app bundle through LaunchServices (`open`) would detach it too, but returns no pid.
If perl is ever gone from macOS the command is run as before, and this has to be solved again.
The perl wrapper starts without the user's `PERL5OPT`, `PERL5LIB` and `PERLLIB`, which could stop it from loading, and puts them back before the exec: whatever it starts keeps them, a Git credential helper in perl among them.

A build's host Git is started the same way (#1425), but unlike the VM it must not outlive isx: see design/templates.md "A running build takes two Ctrl+C".

The launcher's own stdout/stderr (perl's diagnostics if the exec above fails; otherwise whatever the launcher itself prints) go to `Environment.launcherLogFile()`, never to `vm.log`: the launcher opens `vm.log` itself, non-append, for the VM's console.
A second writer appending to the same file corrupts both — the launcher's own lines (a wake, the guest's clock) land at EOF over console bytes `isx vm console` has already read past, and the console's next write lands over those in turn.
A separate file also keeps `vm.log`'s absence a reliable signal of a first launch, which gates the one-time TCC permissions note.
Before the split, a perl failure still created `vm.log` (the append-mode redirect creates the file as soon as the process starts), so a retry after a perl failure saw `vm.log` already there and silently dropped the note.

## A running launcher outlives an upgrade

The launcher runs for as long as the VM does, so an upgrade of isx does not replace the `isx-vm` that is running.
`ensureAppBundle` links the bundle to the installed binary only at the next start of the VM.
Until then every fix to the launcher is installed and not in use.
After #2863 stopped `isx-vm` cutting every connection on a wake from sleep (#2851), a person installed it, rebuilt templates and instances, and still lost every shell on wake: the old launcher was still relaying, and nothing said so.

isx tells the person instead of restarting the VM itself.
A restart stops every running instance, and an upgrade can land while agents are working in them, so only the person can choose when.
The hint is a reason to restart like the appliance's (`VmManager.restartReasons`, `RestartReason`), so it reaches the same places: `isx vm status` and its `launcher_pending` field, `isx vm check-version`, which `install.sh` runs after an install, `isx doctor` with the restart as its remedy, and the TUI's header, which names every reason at once (`restartBanner`).
Each banner is about as long as the appliance's alone, which fits beside the storage gauge at 120 columns; the header drops a label that does not fit whole, so where even that does not fit it says only "Restart VM" (`MainScreen.RESTART_VM_SHORT`).
A process that finds the VM running checks the launcher at most once per `SKEW_WARN_INTERVAL_MS`, since only an install changes it and `install.sh` reports one at once.
That throttle is kept in memory, so a current launcher costs no write; a marker file, written only with a warning, keeps other processes from repeating it within the interval.
Each command is its own process, so the check runs on every command's start path; it takes the pid and process `isRunning` just read (`RunningVm`).
It reads the record, finds the installed `isx-vm` (`findLauncher`: beside the running isx, else a scan of the PATH, which a JVM install always needs) and reads that binary's attributes.

Each launch records the launcher's pid and the binary it runs in `Environment.vmLauncherRecord()`: its real path, size, modification time and SHA-256.
The record is written once `vm.pid` names the launcher, since another isx that reads no VM before that removes the VM's stale files, the record among them.
A check takes the record as the running VM's only when its pid is the one `vm.pid` names, so a record another launch left is never this VM's answer.
A check compares that record with what `findLauncher` finds now (`launcherCheck`).
The same path, size and time are taken as the same binary, with no read of its bytes.
Otherwise the bytes decide, and a match at the recorded path rewrites the record so the next check is cheap again.
A match at another path, the same build installed twice, leaves the record naming the binary the VM runs, and is remembered beside it (`LaunchRecord.sameBytes`, as many as `LaunchRecord.SAME_BYTES_KEPT`, the latest first), so neither install hashes again.
The rewrite happens only while the record still holds what the check read, so a stop that removed it during the hash, or a start that replaced it, wins.
`install.sh` copies `isx-vm` into place on every install, which gives an unchanged build a new modification time, and a Homebrew install and an `install.sh` one of the same build hold the same bytes at two paths: neither is a hint.
The check reads files alone, with no Incus request and no process started.
It answers current, changed or unknown, and `isx doctor` says which, with what it could not read.
A stop removes the record with the VM's other files, and the next launch writes it again, so a restart clears the hint.

What the check gives up: a VM started by an isx that writes no record is not known, whatever its launcher.
That isx may be one from before the record, a downgrade, or an older TUI still open; its start leaves no record or an earlier launch's, with another pid, and its stop leaves the record in place.
`isx doctor` shows such a VM's launcher as unknown, and no hint appears until a newer isx restarts it.
The pid alone ties the record to its launch, so an older isx's restart whose new launcher gets the old one's pid from macOS would read the stale record.
That needs a pid reused at once, which isx accepts rather than recording more.
isx does not read the running process's executable instead: it names the app bundle's link, not the binary behind it.
Two installs of different builds each compare the VM with their own `isx-vm`, so each one's hint is true of a restart by that isx, and a restart by one makes the other's appear.
A binary replaced by other bytes of the same path, size and modification time is not seen, which no install does.

## VM Appliance

A minimal Alpine Linux VM image with Incus pre-installed, providing CI integration testing and macOS support.
Uses BusyBox init (not systemd or OpenRC) for fastest possible boot.
Custom kernel from kernel.org source (zero modules, no initrd) with musl libc for fast dynamic linking.
The build produces a rootfs tarball (~30-40 MB) and kernel (~10.5 MB on aarch64, ~5 MB on x86_64, both gzipped to ~5 MB for release download); a writable btrfs disk image is created on first boot.
See [`appliance/DESIGN.md`](../appliance/DESIGN.md) for full architecture details.

### No VM instances or KVM passthrough on macOS, yet

On macOS isx runs containers only, and says so before anything is created (#1254).
`isx build` refuses a VM template when the appliance's Incus lists no `virtual-machine` instance type (#1391).
`BranchFlow.vmUnsupportedOnMacOs` and `kvmUnsupportedOnMacOs` refuse a branch of a VM and an explicit `--kvm`, for `isx branch`, `isx mcp` and the TUI's branch dialog alike.
A template's own `type: kvm` is how it was built, not the branch's request, so on macOS its branches go without KVM and say so, as GUI does outside a Wayland session.
`isx mcp` has no `--no-kvm` to ask for that itself, so refusing would leave such a template unusable there.
`isx doctor` states the limit as a note.
Before this, each path failed in a lower layer: the build in QEMU's absence inside the appliance, and `--kvm` with a `/dev/kvm` message that described a Linux host.

It is not ruled out.
It has not been done because nobody has needed it yet.
It needs four layers, listed in [`appliance/DESIGN.md`](../appliance/DESIGN.md) "No nested virtualization": the appliance kernel, nested virtualization in `isx-vm`, QEMU and its firmware in the appliance, and isx's own `/dev/kvm` check.
It would also raise the hardware floor to an M3 or later on macOS 15, and grow the appliance by roughly 150 MB.
A VM in the appliance sits two hypervisor levels down, where #1240 measured a 49 s boot under one level of nesting (docs/dev/PERFORMANCE-NOTES.md "VM boot: where the wait goes").
So the VM image boot work on Sanne/incus-spawn-images#12 is a prerequisite for it being usable at all.

## The VM image's boot chain (#1255)

The VM base image isx uses (`-vm-direct.tar.xz`, from the first incus-spawn-images release that has it and the `minimal.yaml` bump that follows) boots in three steps: OVMF (AAVMF on aarch64), the kernel, systemd.
- **No boot loader.**
  The disk is a GPT with an ESP holding one file, the kernel, as `EFI/BOOT/BOOTX64.EFI` (`BOOTAA64.EFI`), which the firmware starts by the removable-media path with no NVRAM entry.
  Its command line is built in, so nothing has to pass one: `root=PARTLABEL=isx-root rootfstype=ext4 rootwait ro console=ttyS0 loglevel=5 TERM=dumb` on x86_64 (`CMDLINE_OVERRIDE`), the same with `console=ttyAMA0` on aarch64 (`CMDLINE_FORCE`).
  GRUB and shim exist to choose among kernels and to carry a Secure Boot chain; this image has one kernel, and Secure Boot is off for every VM (#1240, docs/dev/PERFORMANCE-NOTES.md "VM boot: where the wait goes"), so they would only add their time.
  That kernel is not signed: with Secure Boot on, OVMF would refuse it.
  isx turns Secure Boot off on every VM build (`prepareVmBuild`), every branch (`configureBranch`) and every start for use (`startForUse`); a template built before #1240 that keeps it on through a template update or an agent recovery still has its stock-based disk, built before this image existed.
  isx releases that turn none of it off are never given this image (below).
- **No initrd.**
  An initrd is needed when the root's drivers are modules: Fedora's kernel has virtio-scsi, Incus's default root bus, as one.
  This kernel has no modules at all; virtio-blk and ext4 are built in, and the kernel finds the root by its GPT partition name.
  isx puts every VM build's root disk on virtio-blk (`InstanceLifecycle.prepareVmBuild`), and branches copy that device.
  Dropping the initrd removes systemd running twice and `switch-root`: 2.1 s of the 6.0 s to `basic.target` measured at one level of virtualization on #1255.
- **One pinned kernel.**
  The kernel is built from kernel.org source, checksummed, by `appliance/kernel/build-kernel.sh vm` at the incus-spawn commit the images repo pins (`fedora/build-vm-kernel.sh`), so its config has one home and reaches the image only through a bump of that pin.
  The image carries no kernel package, no `/boot`, and no module files: `/usr/lib/modules/<release>/` holds only the index of built-in drivers, so `modprobe` of one succeeds (a nested Incus needs `modprobe vhost_vsock`).
  dnf in the image refuses kernel packages (`/etc/dnf/libdnf5.conf.d/isx-kernel.conf`), since a Fedora kernel would land in a `/boot` nothing boots.
  So a template cannot upgrade or replace the kernel of this image, by design: `dnf upgrade` leaves it alone, and `dnf install kernel-core` answers "matches only excluded packages" (seen on #1217); a new kernel comes with a bump of the pin.
  The stock-based image (`-vm.tar.xz`, for older isx, last released for Fedora 44) still takes kernel upgrades, and from incus-spawn-images#27 on boots the newest one: its later kernels' boot entries share the image's own entry id (`KERNEL_INSTALL_MACHINE_ID` in `/etc/machine-info`), so GRUB's order no longer depends on the template build's random machine-id (#1217).
  **Kernel fixes do not arrive with the ten-day rebuild.**
  The image is rebuilt every ten days, which brings Fedora's userspace updates, but its kernel is the version `KERNEL_VERSION` and `KERNEL_SHA256` in `appliance/kernel/build-kernel.sh` name, at the incus-spawn commit `ISX_REF` pins in the images repo, and the images CI caches the built kernel by that pin: every rebuild ships the same kernel until both are bumped.
  The stock-based image got Fedora's kernel updates with every rebuild, so this would be a step back if nothing moved the pin; the upstream watch does (#1355, #2036, "Kernel updates" below).
  A kernel security fix reaches VMs when that bump merges, then `ISX_REF` in the images repo follows, and an images release ships it.
  The same pin builds the macOS appliance's kernel, which already works this way.
  Kernel development happens in a nested VM inside a `--kvm` branch, never by replacing the box's own kernel.
  What a template needs from the kernel goes into `vm.config` when a template asks for it.
  The `vm` build fails when any option of its fragments stops applying, `isx.config` included, since the VM kernel relies on it too (#2005).
  So each fragment holds only options its arches can take, and the build expects none to skip.
- **How it ships.**
  Every isx release before the reader of `SHA256SUMS.v2` tracks the newest release's `-vm.tar.xz` and starts it with Secure Boot on and the root on virtio-scsi, which this image cannot boot.
  So a Fedora 44 release keeps that stock-based image and `SHA256SUMS` exactly as they were and adds this one as `-vm-direct.tar.xz`, listed only in `SHA256SUMS.v2` (see design/templates.md "Base image").
  Fedora 45 releases carry this one alone, with `SHA256SUMS.v2` as their only manifest (#1862).
  The images repo's release job publishes it only when the boot test (`appliance/test-vm-kernel.sh`) passed on it, and checks every line of `SHA256SUMS.v2` against the file published under its name.

This image reaches an exec in about half the time the stock-based one takes, and the firmware is what remains (docs/dev/PERFORMANCE-NOTES.md "The direct-boot VM image").
A trimmed OVMF saved too little to ship (below).

### Kernel updates (#1355)

The VM base image and the macOS appliance build one kernel, the version `appliance/kernel/build-kernel.sh` pins, and a stable fix reaches neither until that pin moves.
The upstream watch moves it, as a proposal (#2036, design/upstream.md "The model"): its `kernel` item takes the newest point release of the pinned series and its sum from kernel.org's `sha256sums.asc`, through `appliance/kernel/update-kernel-pin.sh releases` and `sum`, waits a day after the release, and keeps one PR, `upstream/kernel`, on it.
A newer release replaces that PR's commit and title rather than opening a second PR, so a stale bump never waits beside a current one; a release whose PR was closed unmerged is not proposed again; a PR that `main` has overtaken is closed, and one ahead of the newest release the signed sums list stays as it is, since that file can lag.
The engine reads what the open PR proposes from its branch, and a declined release from a marker in the closed PR's body, so editing a title has no effect; the branch is pushed again only for a newer release or when `main`'s `build-kernel.sh` has changed under it, since each push discards the PR's Mac boot; the PR is marked pending before the push and names the release only after it, so a failure between the two never leaves a PR naming one release over another's commit.
A new series is never proposed: when kernel.org lists one, the watch opens `[upstream] kernel: series <s> available`, and when it ends the pinned one, `[upstream] kernel: series <s> is EOL`, since its fragments, both boot paths and the Mac boot need a person.
A failed run opens `[upstream] watch failing`, which the next good run closes, so a failure is not only in an Actions log.
The bump goes through CI and a Mac boot (ci.md, #791), and merges only as the engine's proven regeneration: `upstream-verify` and `kernel-mac-verified` green, then the bot's merge script, never a person's reading of the diff (design/upstream.md "The model").
These are the rules `update-kernel.yml` and its `bot/kernel-bump` PR had (#1355), kept in `upstream/engine/pr.sh` for every item.

**The Mac boot is recorded against what it booted.**
The `kernel-mac-verified` check fails any PR, by anyone, whose merge changes the appliance kernel's inputs, until a Mac boot of a build with those inputs is recorded (`.claude/rules/ci.md`).
The inputs are `appliance/build.sh`, `build-kernel.sh` and the appliance fragments, hashed by their git blobs into a fingerprint.
The build says what it built: `build-appliance.yml` writes the commit into `kernel-inputs` beside the image, and on a PR that commit is the merge, not the head.
The Mac boots it only if that is the PR's merge as GitHub has it now, fingerprints that merge, checks the kernel's own `Linux version` banner against its `KERNEL_VERSION`, and sets a status on the PR's head with the fingerprint.
The check compares it with the fingerprint of the PR merged into its base as it is when the check runs, so a rebase that leaves the kernel alone keeps the boot, while a change to any input, on the PR or under it on the base, needs another; the check and the Mac both fingerprint with `main`'s script, never the PR's.
**Alternatives:** a status on the commit alone, which a rebase or an unrelated push would discard and send every bump back to the Mac queue; the head's fingerprint, which misses a kernel change the base brought in and is not what the PR build compiled; a comment a reviewer compares by eye, the habit this replaces; the PR's own copy of the check, which a PR could edit to pass, so it runs on `pull_request_target` from the base branch.
**What it does not cover:** the compiler, which `appliance/build.sh` installs at build time from the Fedora container image it names, so a new compiler there changes the kernel without changing its fingerprint, and only the pre-release Mac run sees it; a base that moves after the check passed, which only branch protection's "require branches to be up to date" catches; and the artifact is the PR's own build, so the check proves a boot happened, not that a PR's workflow was honest, which review still does.
The verifiers are Sanne and the bot account the Mac runner uses, which the worker boxes use too.

**The Mac boots only what Sanne or the bot pushed (#1385).**
A PR's appliance image is built by that PR's own `build-appliance.yml`, so an external PR's image is its author's.
The boot runs it under isx's VM manager, which shares the Mac user's whole home with the guest, and that home holds the `gh` token that records a boot.
So `test-kernel-on-mac.sh` refuses a PR whose author or head repository is anyone else, with no flag to override it, and Sanne re-pushes an external kernel change as her own branch to have it booted.
It also runs only from a clean checkout of `origin/main`: run from a PR's branch, it would run that PR's scripts with the verifier's credentials and fingerprint with the PR's input lists.
**Alternatives:** an override flag for a reviewed external PR, which a misled verifier could pass as easily as Sanne; booting external images with no credentials in the shared home, which is still open for trusted PRs as well (#1385).

**A failed Mac boot keeps what decides it (#2033).**
The Mac runner boots PRs unattended, so the person reading a failure has only the record and what the Mac kept.
The record names each failed check with its counts, since a tail of the log does not, which is what tells a known tunnel fault (#785) from a regression.
The full logs, the guest's serial console included, stay on the Mac, in the run's work directory and per PR under `~/.cache/incus-spawn/kernel-mac/`, but of the artifact only `kernel-inputs` does, or an unattended Mac would fill up with copies of the artifact.
The record is public, so the work directory, home, host name and user name are scrubbed from what it quotes.
**Alternatives:** posting the whole log, which the guest writes and which buries the failed checks; keeping the whole work directory, a few gigabytes per failure.

**Where the sum comes from.**
`update-kernel-pin.sh` verifies `sha256sums.asc` with `gpgv` against `appliance/kernel/kernel.org-autosigner.asc`, the kernel.org checksum autosigner's key, and also requires the one valid signature to be by `AUTOSIGNER_FPR`, the same key's fingerprint pinned in the script.
It reads only the text gpgv reports as signed, so a line added after the signature never counts.
The pin moves only forward, within its series.
`check` re-derives the pinned version's sum and fails on any other, and `kernel-pin-signed.yml` runs `main`'s copy, with `main`'s key, on the pin of every PR that changes `appliance/kernel/`, so a bump by hand meets the same rule as the bot's, and a PR that swapped the key and the script along with the pin cannot vouch for itself.
**Alternatives:** `releases.json` or git tags with the downloaded tarball's own hash, which is trust on download, what #1128 removed; the key fetched from WKD or a keyserver on every run, which would accept a rotated or spoofed key without anyone seeing it; automerge on plain green, which would leave no proof between kernel.org and the kernel every macOS container runs on; the bot merges only a PR that `upstream-verify` proved to be the engine's regeneration of the signed sum, after a Mac boot (design/upstream.md "What is never done").

**The key is committed, and changed only by hand.**
It was taken from the signed `pgpkeys.git` on git.kernel.org, and the same fingerprint, `B8868C80BA62A1FFFAF5FDA9632D3A06589DA6B1`, is served by kernel.org's WKD (`gpg --locate-keys autosigner@kernel.org`) and keys.openpgp.org; kernel.org's signature page describes the autosigner without printing it.
A change is a two-place edit, the key file and `AUTOSIGNER_FPR`, made only after the new fingerprint has been checked against those three sources; `KernelPinUpdateTest` fails when the two places disagree or the file holds another key.
The key has no expiry today.
When kernel.org rotates it, the watch fails closed and opens `[upstream] watch failing`.

## The VM base image's own kernel (#1255)

How the image's kernel came about, in the order #1255 built it; "The VM image's boot chain" above is what ships.
The kernel is built from the appliance's source pin, and OVMF starts it straight from the ESP.
`appliance/kernel/build-kernel.sh vm` builds that kernel, and `appliance/test-vm-kernel.sh` boots it.
The `vm` role layers `vm.config` and `vm-<arch>.config` over the appliance fragments.
They add an ext4 root on virtio-blk, the EFI stub, autofs, MSI, nested KVM with vhost-net and vhost-vsock, and 9p for the agent's config share.
The command line is built in, since nothing passes one: the root is found by its GPT partition name, `isx-root`, which the kernel resolves itself, with no udev.
A feature goes in when a template asks for it, and what is deliberately absent is listed in the fragment's header.

`test-vm-kernel.sh` boots a copy of a VM image's disk under QEMU with the kernel as the ESP's only file, OVMF or AAVMF with Secure Boot off, 8 vCPUs and 4 GiB.
It asserts the guest reaches `basic.target` with no virtio device on a legacy interrupt line, and prints firmware, kernel, userspace and ready times, `critical-chain`, `blame` and on request the plot.
It prepares the copy with `sgdisk`, `mtools` and `debugfs`, so it needs neither root nor a loop device, and the firmware is a parameter, so a trimmed OVMF build is measured by the same harness.
`test-vm-kernel.yml` runs it in CI, x86_64 under KVM and aarch64 under TCG, on the VM image `minimal.yaml` pins: the stock-based one until the base-image bump moves the built-in to `-vm-direct`, then the image built from scratch, which the images repo's own CI also boots before every release.

Measured on 2026-10-11 under nested KVM (the same host as docs/dev/PERFORMANCE-NOTES.md "VM boot: where the wait goes", inside an isx VM), on `fedora-44-20261011`, median of five boots: firmware 2.6 s, kernel 0.76 s, userspace to `basic.target` 1.24 s, ready 4.6 s.
Firmware here includes QEMU's own start.
Two options the plan asked to measure did not show at this level of nesting, where the kernel time alone varied by ±0.15 s between runs (on the stock image of 2026-10-09).
`DEFERRED_STRUCT_PAGE_INIT` averaged 0.58 s of kernel time against 0.66 s over eight interleaved pairs, so it is left out.
Turning `CPU_MITIGATIONS` back on measured no worse either, so the vm role keeps the appliance's `n` on x86_64, the only arch that can switch it off (`isx-x86_64.config`).
Both are for step 6 to measure again on bare metal.
aarch64 boots to `basic.target` under TCG with this kernel and AAVMF, which no one had tried before.

The host side is step 4.
VM builds put the root disk on virtio-blk (see design/host-resources.md "VM behavior"), and grow the root wherever it is attached.
Before any image release, it is exercised with the from-scratch image built locally (incus-spawn-images `fedora/build-vm-scratch.sh`) and named by a project-local template, `image_url` and `vm_image_url` pointing at the tarballs with `file://`.
A template built and branched that way found the three kernel options `appliance/DESIGN.md` lists for it: online `resize2fs`, PCI hotplug, the power button.
The CI integration step for VMs (`test-instance.sh`, `test-accounts.sh`) then passed on the image of incus-spawn-images `4bc90f5`, and three more gaps showed, in the kernel and in what the image carries for it.
Without `PCI_MSI` all virtio devices share one legacy interrupt line, and under nested KVM the agent's setup took 5.5 s, its 9p copy alone 5.1 s against 0.9 s on Fedora's kernel: `isx branch` took 18 s on that image, 12.6 s once its kernel had MSI, and 22 s on the stock image.
A nested Incus refused VMs twice: `modprobe vhost_vsock` failed, since the image had no index of built-in drivers, and QEMU could not create an irqchip without `KVM_IOAPIC`; `KVM_SMM` came in with it, for Secure Boot guests.
With those, a nested Incus ran a container, a VM with Secure Boot off and a Fedora VM with it on.
`bench/vm-boot.sh --isx` times `isx branch` itself: under nested KVM, about 2 s pass between the agent going active and `isx branch` returning, on the stock image and the new one alike.
`InstanceLifecycleRequestBudgetTest` counts that part of a VM branch: 9 requests, one of them an exec (the single batched `setupRuntime` script carrying the secret, network check and `resolv.conf` fix), with the `.network` push, one instance read and one bridge read.
Counted first, it was 17 (then 15 once the CA and `resolv.conf` checks reused the push's read, then 9 once `resolv.conf` rode inside `setupRuntime`).

A trimmed OVMF was measured with the same harness before anything is built for it (#1255, step 8).
EDK2 `edk2-stable202608`, the release Fedora's `edk2-20260812` packages, was built for `OvmfPkgX64` twice: with its defaults, and with `NETWORK_ENABLE`, `SECURE_BOOT_ENABLE`, `TPM2_ENABLE`, `TPM1_ENABLE`, `BUILD_SHELL` and `SMM_REQUIRE` all `FALSE`.
Nine interleaved boots each, same kernel and root, mean firmware time: Fedora's `OVMF_CODE.fd` 2.51 s, upstream defaults 2.43 s, trimmed 2.25 s.
So trimming saves about a quarter of a second under nested KVM, where the firmware takes about 2.5 times the 1.0 s it took at one level of virtualization, which suggests about 0.1 s there.
That is short of the several hundred milliseconds the plan asked for before shipping a firmware build, so nothing is shipped.
A boot on Sanne's host with `FIRMWARE_CODE` pointed at the trimmed build would settle it.
USB has no build flag and was left in.

## A VM's hostname is set at each start (#2334)

Every name the guest shows reads its hostname: `ISX_CONTAINER` expands `${HOSTNAME}` at login, and the terminal title, the agents' status lines and starship's module read that.
Incus sets a container's hostname to the instance name, and sets nothing in a VM.
A VM kept the base image's `fedora`, unless a DHCP answer from the bridge happened to name it on a first boot, and a VM that boots its static `.network` file asks DHCP nothing.
So two VMs open at once could not be told apart from inside, and a tab running `isx shell` on one was titled `isx:fedora`.

isx writes the instance name to `/proc/sys/kernel/hostname` in the exec that gives each boot its secret (`GuestHostname`): a start or restart for use (`awaitReady`), a branch's setup script, the agent recovery's restart, and the repair of a reboot isx did not do (`giveSecretHeld`).
It is never written at build: the name has to be the branch's own, which is why `ISX_CONTAINER` is expanded at login.
It is never written to `/etc/hostname` either, which a copy would carry under its source's name until its own first start.

What this gives up: the name lasts one boot.
A VM that reboots by itself shows `fedora` until isx next reaches it, which the first `isx shell`, plain `ssh` or `isx mcp` call does, since each repairs a boot without its secret.
A boot unit in the base image that read the name from `/dev/incus` would cover that gap too, but it would also need a base image release and would set the name a second way beside the one isx already owns.

The alternative was a file in `/run/isx` that every consumer reads instead of the hostname.
It would leave `hostname` and every `gethostname()` saying `fedora`, and every consumer would have to change.

## Considered and deferred

### Address-based caller identity on macOS

On macOS every container reaches the proxy from the VM's one address, so the proxy identifies a caller there by the proof or per-start secret it presents, not by where it comes from (#1582, #1583).
Restoring per-container addresses was considered: the appliance would REDIRECT `:443` to an in-VM relay that prefixes a PROXY protocol v2 header, the proxy would trust that header only from the VM, and a FORWARD rule would stop containers forging it.
It is deferred because proof-only identity is simpler and sufficient for now.
What it would close is replay of one instance's tokens from another, which needs that instance to leak them first, and it would cost a long-lived relay on the data path, PROXY protocol in the native proxy, the anti-forgery rule and validation on a real Mac.
It is worth revisiting for full per-instance traffic accounting on macOS (cached Maven or npm traffic carries no proof), or for a threat model where one user's instances are mutually adversarial.
The full reasoning is in #1584.

### A Linux appliance mode

On Linux isx drives the host's own Incus, and the appliance VM runs only under `isx-vm` on macOS.
A Linux appliance mode, with isx booting and managing the same VM as on a Mac, is a possible future: for a host whose Incus cannot be installed or upgraded, or to develop the appliance on Linux with isx in the loop.
`VmManager` once had a QEMU backend for it, but no released isx could reach it: `isx vm` is registered only on macOS, and every other caller of `VmManager` is behind a macOS check.
It was removed so that fixes stop landing on a path no user runs (#1695).
PR #1754 removed it, so its diff shows the code: `startQemu` and `qemuDriveArgs` in `VmManager`, with `Backend.QEMU` and the Linux branch of `detectBackend`.
`0434e17e` on `main` still has it, and `git log -S startQemu` finds the commit that removed it.
That is the starting point, not the design: the mode would also need vsock wiring to the forwarder, a reachable entry point such as `isx vm` on Linux, and a CI job that boots it through isx.

### An NVMe or host-cached root disk (#810)

A VM's root disk stays on virtio-blk, and isx sets no `io.cache` on it, so Incus picks the mode by the pool.
On btrfs and ZFS that is `writeback`: Incus avoids `O_DIRECT` on a disk file there, citing btrfs checksum errors and ZFS lockups (docs/dev/PERFORMANCE-NOTES.md "VM disk cache mode, per context").
On `dir` it is `none`, which reaches the host's disk on every flush the guest issues.
So on the btrfs pool `isx init` makes, every VM already reads and writes through the host's page cache, and the guest's flushes still reach the disk.
Measured under nested KVM, NVMe was no faster on a git clone, unpacked a tree 30-40% slower and does not change boot time (docs/dev/PERFORMANCE-NOTES.md "VM root disk: bus and host cache mode").
It would also need NVMe built into the VM base image's own kernel, which has virtio-blk alone.
isx does not override Incus's choice in either direction.
Setting `none` on btrfs would take the `O_DIRECT` path Incus avoids for checksum errors.
Setting `writeback` on `dir` gave direct reads more speed but no clone or unpack any faster, and costs host memory.
`unsafe` also ignores the guest's flushes, so a host crash can lose writes the guest was told were on disk and corrupt its filesystem.

Three places where `writeback` or `unsafe` might still pay were measured, and none is taken (#2198):
- **A `/tmp` of its own on `unsafe`** halves an rpm install and a tar unpack written there against today's `/tmp`, and saves nothing on a Maven build.
  It would add a volume, its attachment and a format to every VM branch, and it speeds up only work in `/tmp` that issues many flushes.
- **Branches do not share their template's blocks in the host's cache.**
  A copy's image is a separate file on btrfs, and the page cache is per file, so each branch caches its own copy of what it reads, and keeps it after it stops.
  Reading all of `/usr` and a Maven build left 2.5 GiB of each of four branches' images cached, and the fourth read no faster than the first.
  This is the cost of the `writeback` mode VMs already run on btrfs; `none` would avoid it but takes the path Incus avoids.
- **A template build on `unsafe`, flushed after a clean stop and switched back before any branch,** saves about 2.4 s per 700 MiB of packages installed, and the flush costs 0.37 s of it.
  A failed build is discarded anyway, but a host crash between the build's end and the flush would leave a corrupt template that looks built, so the flush would have to come before the build counts as done.
  #2198 settled that VMs keep the mode Incus picks; a build drops its package installs' flushes inside the guest instead (design/templates.md "Guest flushes in a template build").

NVMe is worth measuring again on bare metal or on ZFS, which #810 did not cover.

### Other framework settings on the transfer path (#3198)

The audit of how `isx-vm` uses Virtualization.framework on the transfer path found one cap, the framework's descriptor's send buffer, which the relay now sets ("The launcher's relay").
The rest were measured on a Mac and left as they are (docs/dev/PERFORMANCE-NOTES.md "How `isx-vm` uses Virtualization.framework on the transfer path (issue #3198)"):
- A guest vsock window of 1 MiB instead of the kernel's default (`VSOCK_DEFAULT_BUFFER_SIZE`) moved neither direction, so the forwarder does not set one.
- The guest's 4 KiB receive buffers, a constant of the kernel's source, did not saturate a guest CPU on an upload, so no kernel patch is carried for them.
- `.automatic` caching on the data disk and 4 vCPUs instead of 2 measured the same as today's.
- macOS 27's custom virtio devices could carry a transfer with no vsock and no socket on the Mac's side; they need macOS 27 and a guest driver of isx's own.
  So they belong with the decision on bypassing the tunnel, as does staging an upload in the read-only home share, which the guest reads at about four times a vsock download.

### Other copy loops for the guest forwarder (#3113)

Three variants of the forwarder's copy loop were measured against it, each passing its test suite and built against musl as the appliance's forwarder is, on Unix sockets inside the Mac's VM (docs/dev/PERFORMANCE-NOTES.md "The guest forwarder's copy loop: a kept pending buffer, edge-triggered epoll, splice (issue #3113)").
Keeping each direction's pending buffer for the connection's life, and edge-triggered epoll with each socket added once, changed nothing measurable, and edge triggering needs every read to go on to `EAGAIN`, which gives up the loop's cap on chunks per turn (`MAX_CHUNKS_PER_TURN`); both are deferred for that.
`splice` is deferred because the forwarder is a small part of a transfer's cost, so it cannot save much:
- A 1 GiB transfer through `vm.incus.sock` takes about 1.7 s down and 2.2 s up.
  The launcher's relay uses about 30% of one core for it, so it is not CPU-bound.
  The forwarder took about 80 ms of CPU per GiB in the harness, roughly 5% of that time, if the real path costs it the same.
- `splice` saves about 52 ms of the forwarder's CPU per GiB.
- On a short connection it costs about 2.5 µs more for the two pipes it makes, which is nothing beside an Incus API call of milliseconds.
  The ranges overlap for connections one at a time, but not for 32 at a time.

Measured through the real vsock path on a Mac (#3173), `splice` saved none of the forwarder's CPU on a GiB either way, and still cost a short connection about 20% more (docs/dev/PERFORMANCE-NOTES.md "What caps a transfer through the Mac's tunnel (issue #3173)").
So a hybrid that moves a connection to `splice` only after it has carried some data, which was not built, has nothing to keep.
Worth revisiting only if a measurement shows the forwarder setting a transfer's pace, which neither direction did.
