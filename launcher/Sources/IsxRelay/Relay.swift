// The relay between a host Unix socket and a guest vsock port (#2031).
//
// isx reaches the Incus daemon in the macOS VM through a Unix socket on the host. Whatever
// serves that socket opens one connection to the guest for each one it accepts and copies bytes
// both ways. vfkit's relay keeps both open until *both* directions have ended and cannot tell
// the guest that the host side closed, so a connection isx closes stays open in the guest until
// the guest gives up on it: the leak of design/macos-and-vms.md "Where the vsock leak comes from".
//
// This relay ends a connection as soon as either side ends, and closes both sides.
// Nothing here knows Virtualization.framework: a connection to the guest is whatever file
// descriptor `dial` returns (on macOS a VZVirtioSocketConnection's, on Linux an AF_VSOCK
// socket to a QEMU guest), and `hangUp` gives it back to whoever owns it.
// One event-loop thread per relay (kqueue on macOS, epoll on Linux) multiplexes all waiting and
// active connections over a single shared scratch buffer, allocating per-direction pending
// buffers only under write backpressure.
// No Foundation: the Linux bridge links what it imports statically, and Foundation is 50 MB of it.
import Synchronization

#if canImport(Glibc)
import Glibc
private let sockStream = Int32(SOCK_STREAM.rawValue)
private let descriptorLimit = __rlimit_resource_t(RLIMIT_NOFILE.rawValue)
#else
import Darwin
private let sockStream = SOCK_STREAM
private let descriptorLimit = RLIMIT_NOFILE
#endif

// The C library's, which `Relay.listen(at:)` hides inside the class.
private func listenOn(_ descriptor: Int32, _ backlog: Int32) -> Int32 { listen(descriptor, backlog) }

public enum RelayError: Error, CustomStringConvertible {
    /// The path does not fit `sockaddr_un`, or is empty. Never truncated: that would bind another path.
    case unusablePath(String)
    /// Something that is not a socket is in the way; a socket left behind is replaced.
    case notASocket(String)
    case system(call: String, path: String, errno: Int32)

    public var description: String {
        switch self {
        case .unusablePath(let path):
            return "'\(path)' is empty or too long for a Unix socket address"
        case .notASocket(let path):
            return "'\(path)' exists and is not a socket"
        case .system(let call, let path, let code):
            return "\(call) '\(path)': \(String(cString: strerror(code)))"
        }
    }
}

/// Room for connections to the guest: how many are open at once, for all the relays of a
/// process that are given the same one.
///
/// On a Mac the machine runs in a process of Virtualization.framework's, which holds one
/// descriptor for every vsock connection and has room for 256 descriptors in all. The
/// connection that does not fit stops the machine, and that limit is another process's, so the
/// launcher cannot raise it. It asks for no more connections than there is room for instead:
/// a host connection beyond that waits, accepted and not dialled, until another one ends.
public final class GuestRoom: Sendable {
    /// The most connections to the guest that are open at once.
    public let connections: Int

    enum TakeResult {
        case granted
        case queued(id: UInt64, becameFull: Bool)
    }

    private struct Waiter {
        let id: UInt64
        let grant: @Sendable (UInt64) -> Void
    }

    private struct State {
        var taken = 0
        var nextID: UInt64 = 1
        var waiters: [Waiter] = []
    }

    private let state = Mutex(State())

    public init(connections: Int) {
        precondition(connections > 0, "room for no connection would keep every one waiting")
        self.connections = connections
    }

    /// Takes room immediately if a slot is free and nobody is ahead in the queue, or enqueues a
    /// non-blocking waiter whose `onGrant` callback will be invoked in FIFO order when a slot is
    /// handed over by `give()`.
    func takeOrEnqueue(onGrant: @escaping @Sendable (UInt64) -> Void) -> TakeResult {
        state.withLock { state in
            if state.taken < connections && state.waiters.isEmpty {
                state.taken += 1
                return .granted
            }
            let becameFull = state.waiters.isEmpty
            let id = state.nextID
            state.nextID &+= 1
            state.waiters.append(Waiter(id: id, grant: onGrant))
            return .queued(id: id, becameFull: becameFull)
        }
    }

    /// Removes a queued waiter before it is granted room. Returns true if removed, or false if a
    /// slot was already transferred to that waiter (in which case its `onGrant` callback will run).
    func cancel(waiterID: UInt64) -> Bool {
        state.withLock { state in
            guard let index = state.waiters.firstIndex(where: { $0.id == waiterID }) else { return false }
            state.waiters.remove(at: index)
            return true
        }
    }

    /// Gives back a slot once the connection it was for is closed or never made, handing it
    /// directly to the oldest queued waiter (if any) without releasing the slot in between.
    func give() {
        let next: Waiter? = state.withLock { state in
            if !state.waiters.isEmpty {
                return state.waiters.removeFirst()
            }
            state.taken -= 1
            return nil
        }
        if let next {
            next.grant(next.id)
        }
    }
}

public final class Relay: Sendable {
    public struct Counts: Sendable, Equatable, CustomStringConvertible {
        /// Host connections accepted whose guest connection is not open yet: each is waiting
        /// for room for it, or is inside `dial`.
        public var waiting: Int
        /// Connections being relayed now: one host connection and one guest connection each.
        public var held: Int
        /// Connections relayed since the start, the held ones included.
        public var total: Int
        /// Host connections closed unanswered: the guest could not be dialled, there was no
        /// thread to dial on or no event loop, or the host's side ended while it waited for room.
        public var refused: Int

        public init(waiting: Int = 0, held: Int = 0, total: Int = 0, refused: Int = 0) {
            self.waiting = waiting
            self.held = held
            self.total = total
            self.refused = refused
        }

        /// One line, the form a script reads after SIGUSR1.
        public var description: String {
            "waiting \(waiting) held \(held) total \(total) refused \(refused)"
        }
    }

    fileprivate struct State {
        var counts = Counts()
        /// The guest's descriptor of every connection being relayed, by the host's descriptor.
        /// An entry leaves here before either descriptor is closed, so both are open while it is here.
        var live: [Int32: Int32] = [:]
    }

    fileprivate final class SharedState: Sendable {
        let lock = Mutex(State())
        func withLock<T>(_ body: (inout State) -> sending T) -> sending T { lock.withLock(body) }
    }

    private let log: @Sendable (String) -> Void
    private let state = SharedState()
    private let reactor: Reactor?

    /// Synchronous-dial initializer: `dial` may block and is run off the event loop so it never
    /// stalls active connections; once connected, the connection is multiplexed on the relay's
    /// single event-loop thread.
    ///
    /// - Parameters:
    ///   - dial: opens a connection to the guest and returns its descriptor, or a negative
    ///     number when the guest does not answer. It may block. The descriptor is a connected
    ///     stream socket, blocking or not: the relay never waits inside a read or a write of it.
    ///   - hangUp: closes a descriptor `dial` returned, at once or later: isx-vm hands the
    ///     close to its main queue, so `held` may fall a moment before the descriptor is free.
    ///     Called once for each, after the relay has shut it down and let go of it.
    ///   - log: where an accept failure is reported, and a room that is full.
    ///   - room: when given, `dial` is called only with room taken in it, which is given back
    ///     after `hangUp` returned or when the dial failed. Without one, every connection is
    ///     dialled as it is accepted.
    public convenience init(dial: @escaping @Sendable () -> Int32,
                            hangUp: @escaping @Sendable (Int32) -> Void,
                            log: @escaping @Sendable (String) -> Void = { _ in },
                            room: GuestRoom? = nil) {
        self.init(
            dialAsync: { done in
                if !Relay.detach({ done(dial()) }) {
                    log("no thread to dial a connection, closed it")
                    done(-1)
                }
            },
            hangUp: hangUp,
            log: log,
            room: room)
    }

    /// Asynchronous-dial initializer: `dialAsync` must not block the event loop and invokes its
    /// completion closure once with the guest descriptor, or a negative number when the guest
    /// does not answer.
    public init(dialAsync: @escaping @Sendable (@escaping @Sendable (Int32) -> Void) -> Void,
                hangUp: @escaping @Sendable (Int32) -> Void,
                log: @escaping @Sendable (String) -> Void = { _ in },
                room: GuestRoom? = nil) {
        self.log = log
        self.reactor = Reactor(state: state, dialAsync: dialAsync, hangUp: hangUp, log: log, room: room)
    }

    deinit {
        reactor?.stopAndJoin()
    }

    public var counts: Counts { state.withLock { $0.counts } }

    /// Ends the connections being relayed now, as if both of their sides had closed, and
    /// returns how many it ended. A connection still waiting in `dial` is left alone. Nothing
    /// in the launcher calls it since a wake no longer ends connections (#2851); a test ends
    /// with it what it left open.
    @discardableResult
    public func dropAll() -> Int {
        guard let reactor else { return 0 }
        return reactor.dropAll()
    }

    /// Runs `body` on a thread of its own, or returns false when there is none to be had. Never
    /// a Dispatch queue: its pool is bounded, and a long-lived caller must not starve others.
    public static func detach(_ body: @escaping @Sendable () -> Void) -> Bool {
        final class Body {
            let run: @Sendable () -> Void
            init(_ run: @escaping @Sendable () -> Void) { self.run = run }
        }
        let boxed = Unmanaged.passRetained(Body(body))
        #if canImport(Glibc)
        var thread = pthread_t()
        let created = pthread_create(&thread, nil, { argument in
            Unmanaged<Body>.fromOpaque(argument!).takeRetainedValue().run()
            return nil
        }, boxed.toOpaque())
        guard created == 0 else {
            boxed.release()
            return false
        }
        pthread_detach(thread)
        #else
        var thread: pthread_t?
        let created = pthread_create(&thread, nil, { argument in
            Unmanaged<Body>.fromOpaque(argument).takeRetainedValue().run()
            return nil
        }, boxed.toOpaque())
        guard created == 0, let thread else {
            boxed.release()
            return false
        }
        pthread_detach(thread)
        #endif
        return true
    }

    /// Raises this process's limit on open descriptors as far as it may go, and returns the
    /// limit it then has. A connection holds two descriptors, and a program on macOS starts
    /// with room for 256: without this the relay would hold some 120 connections and leave
    /// every later one waiting in the backlog. vfkit gets the same from Go's runtime.
    @discardableResult
    public static func raiseDescriptorLimit() -> UInt64 {
        var limit = rlimit()
        guard getrlimit(descriptorLimit, &limit) == 0 else { return 0 }
        var most = limit.rlim_max
        #if canImport(Darwin)
        // macOS's hard limit is "unlimited" by default, and it refuses a soft limit above
        // kern.maxfilesperproc. 10240 is OPEN_MAX, which it always allows.
        var perProcess: Int32 = 0
        var size = MemoryLayout<Int32>.size
        if sysctlbyname("kern.maxfilesperproc", &perProcess, &size, nil, 0) != 0 || perProcess <= 0 {
            perProcess = 10240
        }
        most = min(most, rlim_t(perProcess))
        #endif
        guard most > limit.rlim_cur else { return UInt64(limit.rlim_cur) }
        var raised = limit
        raised.rlim_cur = most
        return setrlimit(descriptorLimit, &raised) == 0 ? UInt64(most) : UInt64(limit.rlim_cur)
    }

    /// Listens on a Unix socket at `path`, for this user only, replacing a socket a killed
    /// process left there.
    public static func listen(at path: String, backlog: Int32 = 128) throws -> Int32 {
        var addr = sockaddr_un()
        addr.sun_family = sa_family_t(AF_UNIX)
        let bytes = Array(path.utf8)
        // One byte stays zero: the address is NUL-terminated.
        guard !bytes.isEmpty, bytes.count < MemoryLayout.size(ofValue: addr.sun_path) else {
            throw RelayError.unusablePath(path)
        }
        withUnsafeMutableBytes(of: &addr.sun_path) { $0.copyBytes(from: bytes) }

        var existing = stat()
        if lstat(path, &existing) == 0 {
            guard existing.st_mode & S_IFMT == S_IFSOCK else { throw RelayError.notASocket(path) }
            unlink(path)
        }
        let fd = socket(AF_UNIX, sockStream, 0)
        guard fd >= 0 else { throw RelayError.system(call: "socket", path: path, errno: errno) }
        func fail(_ call: String) -> RelayError {
            let code = errno
            close(fd)
            return .system(call: call, path: path, errno: code)
        }
        let bound = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                bind(fd, $0, socklen_t(MemoryLayout<sockaddr_un>.size))
            }
        }
        guard bound == 0 else { throw fail("bind") }
        // The socket at the path is now this one, so a failure from here on takes it away again.
        func failBound(_ call: String) -> RelayError {
            let error = fail(call)
            unlink(path)
            return error
        }
        // Before listen(), so nobody connects while the mode is still the umask's.
        guard chmod(path, 0o600) == 0 else { throw failBound("chmod") }
        guard listenOn(fd, backlog) == 0 else { throw failBound("listen") }
        return fd
    }

    /// Accepts on `listener` and hands each connection to the relay's event loop. It returns only
    /// when `listener` is no longer a listening socket or the relay has no event loop to relay
    /// on, which a caller treats as fatal: a failed accept is otherwise tried again, because a
    /// loop that ends on one leaves a socket that still takes connections and serves none of them.
    public func serve(listener: Int32) {
        guard let reactor else {
            log("no event loop to relay on, not accepting")
            return
        }
        var reported: Int32 = 0
        while true {
            let client = accept(listener, nil, nil)
            if client >= 0 {
                reported = 0
                if !reactor.enqueueAccept(client) {
                    log("the event loop ended, no longer accepting")
                    return
                }
                continue
            }
            let code = errno
            if code == EINTR || code == ECONNABORTED { continue }
            if code == EBADF || code == EINVAL || code == ENOTSOCK || code == EOPNOTSUPP {
                log("accept: \(String(cString: strerror(code))), no longer listening")
                return
            }
            // Out of descriptors or memory: the connection stays in the backlog, so wait and
            // take it then. Said once per run of failures, not ten times a second.
            if code != reported {
                reported = code
                log("accept: \(String(cString: strerror(code))), trying again")
            }
            usleep(100_000)
        }
    }

    // Whether the other side of `descriptor` has closed, whatever it sent before that is
    // still unread. Asked without waiting.
    fileprivate static func hasEnded(_ descriptor: Int32) -> Bool {
        var polled = pollfd(fd: descriptor, events: Int16(POLLIN), revents: 0)
        return poll(&polled, 1, 0) > 0 && polled.revents & Int16(POLLHUP | POLLERR) != 0
    }

    fileprivate static let chunk = 65536

    // Every write on the loop must return at once. `MSG_DONTWAIT` alone does not see to that:
    // macOS's send(2) does not take it, so one side that stopped reading would hold the loop
    // and every connection on it.
    fileprivate static func nonBlocking(_ fd: Int32) {
        let flags = fcntl(fd, F_GETFL)
        if flags >= 0 { _ = fcntl(fd, F_SETFL, flags | O_NONBLOCK) }
    }

    // A write to a side that already closed must fail, not raise SIGPIPE and end the process,
    // and one to a side that is not reading must fail with EAGAIN, not wait.
    #if canImport(Glibc)
    fileprivate static func write(_ fd: Int32, _ bytes: UnsafeRawPointer, _ count: Int) -> Int {
        send(fd, bytes, count, Int32(MSG_NOSIGNAL) | Int32(MSG_DONTWAIT))
    }
    fileprivate static func noSigPipe(_ fd: Int32) {}
    fileprivate static func hostBuffers(_ fd: Int32) {}
    #else
    fileprivate static func write(_ fd: Int32, _ bytes: UnsafeRawPointer, _ count: Int) -> Int {
        send(fd, bytes, count, Int32(MSG_DONTWAIT))
    }
    fileprivate static func noSigPipe(_ fd: Int32) {
        var on: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &on, socklen_t(MemoryLayout<Int32>.size))
    }

    // macOS gives a Unix stream socket 8 KiB of send buffer (net.local.stream.sendspace), and
    // only the sender's buffer bounds what a stream connection holds in flight, so a download
    // wrote each 64 KiB chunk in eight pieces, and an upload too (#3198). 64 KiB, a chunk,
    // saved the launcher about 12% of its CPU on downloads; 256 KiB saved no more (#3113,
    // design/macos-and-vms.md "The launcher's relay"). SO_RCVBUF is not set: XNU never
    // consults the receiver's size for a stream (#3173). A size the kernel refuses
    // (kern.ipc.maxsockbuf) leaves the default, which works. Linux's default is larger already,
    // so it is left alone.
    fileprivate static func hostBuffers(_ fd: Int32) {
        var size = Int32(chunk)
        setsockopt(fd, SOL_SOCKET, SO_SNDBUF, &size, socklen_t(MemoryLayout<Int32>.size))
    }
    #endif
}

// One direction of an active connection. Holds no heap buffer unless a write hits EAGAIN.
private struct Way {
    var pending: [UInt8] = []
    var offset = 0
    /// False once `to` refused a write: what is read from then on is dropped so an answer sent
    /// by `to` before closing still arrives in the other direction.
    var taken = true

    var hasPending: Bool { offset < pending.count }
}

private final class Connection {
    let client: Int32
    let guest: Int32
    let hasRoom: Bool
    var clientToGuest = Way()
    var guestToClient = Way()
    var clientWatch: Watch = []
    var guestWatch: Watch = []
    var closed = false

    init(client: Int32, guest: Int32, hasRoom: Bool) {
        self.client = client
        self.guest = guest
        self.hasRoom = hasRoom
    }
}

// Single event-loop thread multiplexing all waiting and active connections of one `Relay`.
//
// The first side to end is the end of the connection, and both sides are closed once any bytes
// already read from the closing side have been written to its peer. Because all socket I/O runs
// non-blocking on this single thread (never two threads in blocking read/shutdown), it also
// avoids the XNU soreceive()/uipc_rcvd() wake-up race on macOS.
private final class Reactor: @unchecked Sendable {
    private enum Action {
        case accept(Int32)
        case roomGranted(UInt64)
        case dialCompleted(client: Int32, guest: Int32, hasRoom: Bool)
        case drop([(client: Int32, guest: Int32)])
        case stop
    }

    private struct Inbox {
        var items: [Action] = []
        var stopped = false
    }

    /// Hands `action` to the loop, or returns false when the loop has ended.
    ///
    /// Only the action that finds the inbox empty wakes the loop. The loop takes the inbox whole
    /// under this lock, and it takes it again after every wait, before it waits once more. So
    /// while the inbox holds anything, either the wake that its first action sent has not been
    /// consumed yet, or the loop has consumed it and has still to take the inbox: either way
    /// what is added now is taken without a wake of its own.
    private func submit(_ action: Action) -> Bool {
        inbox.withLock { inbox -> Bool in
            guard !inbox.stopped else { return false }
            let wasEmpty = inbox.items.isEmpty
            inbox.items.append(action)
            if wasEmpty { poller.wake() }
            return true
        }
    }

    private let poller: Poller
    private let state: Relay.SharedState
    private let dialAsync: @Sendable (@escaping @Sendable (Int32) -> Void) -> Void
    private let hangUp: @Sendable (Int32) -> Void
    private let log: @Sendable (String) -> Void
    private let room: GuestRoom?
    private let inbox = Mutex(Inbox())
    /// The loop's own array, swapped with the inbox's each pass, so taking what was handed over
    /// allocates nothing once both have grown to the largest batch.
    private var taken: [Action] = []

    #if canImport(Glibc)
    private var thread = pthread_t()
    #else
    private var thread: pthread_t?
    #endif
    private var threadStarted = false

    // Accessed only on the reactor thread.
    private var waitingByID: [UInt64: Int32] = [:]
    private var waitingByFd: [Int32: UInt64] = [:]
    private var connectionsByFd: [Int32: Connection] = [:]

    init?(state: Relay.SharedState,
          dialAsync: @escaping @Sendable (@escaping @Sendable (Int32) -> Void) -> Void,
          hangUp: @escaping @Sendable (Int32) -> Void,
          log: @escaping @Sendable (String) -> Void,
          room: GuestRoom?) {
        guard let poller = Poller() else { return nil }
        self.poller = poller
        self.state = state
        self.dialAsync = dialAsync
        self.hangUp = hangUp
        self.log = log
        self.room = room

        let unretained = Unmanaged.passUnretained(self).toOpaque()
        #if canImport(Glibc)
        var handle = pthread_t()
        let created = pthread_create(&handle, nil, { argument in
            Unmanaged<Reactor>.fromOpaque(argument!).takeUnretainedValue().run()
            return nil
        }, unretained)
        guard created == 0 else {
            poller.close()
            return nil
        }
        self.thread = handle
        self.threadStarted = true
        #else
        var handle: pthread_t?
        let created = pthread_create(&handle, nil, { argument in
            Unmanaged<Reactor>.fromOpaque(argument).takeUnretainedValue().run()
            return nil
        }, unretained)
        guard created == 0, let handle else {
            poller.close()
            return nil
        }
        self.thread = handle
        self.threadStarted = true
        #endif
    }

    func stopAndJoin() {
        inbox.withLock { inbox in
            // A loop that ended after a failed wait already set `stopped` and returned: it is
            // still joined and its poller still closed below.
            guard !inbox.stopped else { return }
            inbox.stopped = true
            let wasEmpty = inbox.items.isEmpty
            inbox.items.append(.stop)
            if wasEmpty { poller.wake() }
        }
        if threadStarted {
            #if canImport(Glibc)
            pthread_join(thread, nil)
            #else
            if let thread { pthread_join(thread, nil) }
            #endif
            threadStarted = false
        }
        poller.close()
    }

    /// Hands `client` to the loop, or closes it and returns false when the loop has ended.
    @discardableResult
    func enqueueAccept(_ client: Int32) -> Bool {
        state.withLock { $0.counts.waiting += 1 }
        let accepted = submit(.accept(client))
        if !accepted {
            close(client)
            state.withLock {
                $0.counts.waiting -= 1
                $0.counts.refused += 1
            }
        }
        return accepted
    }

    private func enqueueRoomGrant(_ waiterID: UInt64) {
        let accepted = submit(.roomGranted(waiterID))
        if !accepted {
            room?.give()
        }
    }

    private func enqueueDialCompleted(client: Int32, guest: Int32, hasRoom: Bool) {
        let accepted = submit(.dialCompleted(client: client, guest: guest, hasRoom: hasRoom))
        if !accepted {
            close(client)
            if guest >= 0 {
                shutdown(guest, Int32(SHUT_RDWR))
                hangUp(guest)
            }
            state.withLock {
                $0.counts.waiting -= 1
                $0.counts.refused += 1
            }
            if hasRoom { room?.give() }
        }
    }

    func dropAll() -> Int {
        // With each guest descriptor: by the time the loop reads this, a client's number may
        // name a newer connection, which must not be ended in its place.
        let clients: [(client: Int32, guest: Int32)] = state.withLock { state in
            for (client, guest) in state.live {
                shutdown(client, Int32(SHUT_RDWR))
                shutdown(guest, Int32(SHUT_RDWR))
            }
            return state.live.map { (client: $0.key, guest: $0.value) }
        }
        if !clients.isEmpty {
            _ = submit(.drop(clients))
        }
        return clients.count
    }

    private func run() {
        let scratch = UnsafeMutableRawPointer.allocate(byteCount: Relay.chunk, alignment: 16)
        defer { scratch.deallocate() }

        while true {
            if !drainInbox() { return }
            let ok = poller.wait { event in
                switch event {
                case .wakeup:
                    break
                case .fd(let fd, let readable, let writable, let peerClosed):
                    if let waiterID = waitingByFd[fd] {
                        if peerClosed {
                            if Relay.hasEnded(fd) {
                                cancelWaiting(fd: fd, waiterID: waiterID)
                            } else {
                                // Only its write side ended (EPOLLRDHUP and EV_EOF also mean a
                                // half-close). It keeps its place, watched now only for a full
                                // close, and is dialled when given room: the guest gets what it
                                // sent, and the relay ends both sides at that first EOF, so the
                                // client gets no reply, as with the per-connection threads this
                                // loop replaced.
                                poller.watchFullCloseOnly(fd: fd)
                            }
                        }
                    } else if let conn = connectionsByFd[fd], !conn.closed {
                        handleIO(conn, fd: fd, readable: readable, writable: writable, scratch: scratch)
                    }
                }
            }
            if !ok {
                log("event loop: \(String(cString: strerror(errno))), no longer relaying")
                endAfterFailure()
                return
            }
        }
    }

    // The loop cannot wait any more: nothing is taken from now on, and everything it holds or
    // was handed is closed, so no connection is left accepted and never served.
    private func endAfterFailure() {
        let items: [Action] = inbox.withLock { inbox in
            inbox.stopped = true
            let pending = inbox.items
            inbox.items.removeAll()
            return pending
        }
        refuse(items)
        shutdownAll()
    }

    // Closes what `items` handed the loop without dialling any of it: the loop is ending.
    private func refuse(_ items: [Action]) {
        for action in items {
            switch action {
            case .accept(let client):
                close(client)
                state.withLock {
                    $0.counts.waiting -= 1
                    $0.counts.refused += 1
                }
            case .roomGranted(let waiterID):
                if let client = waitingByID.removeValue(forKey: waiterID) {
                    waitingByFd.removeValue(forKey: client)
                    // Closing it ends its peer-close watch.
                    close(client)
                    state.withLock {
                        $0.counts.waiting -= 1
                        $0.counts.refused += 1
                    }
                }
                room?.give()
            case .dialCompleted(let client, let guest, let hasRoom):
                // Hang up before handleDialCompleted gives back GuestRoom, so the close is queued
                // ahead of the next connect.
                if guest >= 0 {
                    shutdown(guest, Int32(SHUT_RDWR))
                    hangUp(guest)
                }
                handleDialCompleted(client: client, guest: -1, hasRoom: hasRoom)
            case .drop, .stop:
                break
            }
        }
    }

    private func drainInbox() -> Bool {
        // `taken` is empty here, so the inbox is left an empty array with the capacity the
        // previous pass used. `taken` is emptied only once nothing else refers to its buffer,
        // so neither side allocates.
        inbox.withLock { inbox in swap(&inbox.items, &self.taken) }
        // Handed over before `.stop`: refused, never dialled only to be hung up at once.
        if taken.contains(where: { if case .stop = $0 { true } else { false } }) {
            refuse(taken)
            taken.removeAll()
            shutdownAll()
            return false
        }
        for action in taken {
            switch action {
            case .accept(let client):
                handleAccept(client)
            case .roomGranted(let waiterID):
                handleRoomGranted(waiterID)
            case .dialCompleted(let client, let guest, let hasRoom):
                handleDialCompleted(client: client, guest: guest, hasRoom: hasRoom)
            case .drop(let clients):
                for (client, guest) in clients {
                    if let conn = connectionsByFd[client], conn.client == client, conn.guest == guest, !conn.closed {
                        closeConnection(conn)
                    }
                }
            case .stop:
                // Never reached: a batch holding `.stop` is refused above.
                break
            }
        }
        taken.removeAll(keepingCapacity: true)
        return true
    }

    private func handleAccept(_ client: Int32) {
        if let room {
            // A client given room at once is dialled even when it already closed, so what it
            // sent before closing still reaches the guest; only one that left while it waited
            // for room is refused.
            switch room.takeOrEnqueue(onGrant: { [weak self] waiterID in
                if let self {
                    self.enqueueRoomGrant(waiterID)
                } else {
                    room.give()
                }
            }) {
            case .granted:
                startDial(client, hasRoom: true)
            case .queued(let id, let becameFull):
                waitingByID[id] = client
                waitingByFd[client] = id
                poller.watchPeerClose(fd: client)
                if becameFull {
                    log("\(room.connections) connections to the guest are open, the most there is room for: the next waits for one to end")
                }
            }
        } else {
            startDial(client, hasRoom: false)
        }
    }

    private func cancelWaiting(fd: Int32, waiterID: UInt64) {
        // Closing it below ends its peer-close watch.
        waitingByFd.removeValue(forKey: fd)
        waitingByID.removeValue(forKey: waiterID)
        close(fd)
        state.withLock {
            $0.counts.waiting -= 1
            $0.counts.refused += 1
        }
        // If `cancel` returns false, a slot was already handed to this waiter and its
        // `.roomGranted(waiterID)` action will see `waitingByID[waiterID] == nil` and call `give()`.
        _ = room?.cancel(waiterID: waiterID)
    }

    private func handleRoomGranted(_ waiterID: UInt64) {
        guard let client = waitingByID.removeValue(forKey: waiterID) else {
            room?.give()
            return
        }
        waitingByFd.removeValue(forKey: client)
        poller.unwatchPeerClose(fd: client)
        if Relay.hasEnded(client) {
            close(client)
            state.withLock {
                $0.counts.waiting -= 1
                $0.counts.refused += 1
            }
            room?.give()
            return
        }
        startDial(client, hasRoom: true)
    }

    private func startDial(_ client: Int32, hasRoom: Bool) {
        dialAsync { guest in
            self.enqueueDialCompleted(client: client, guest: guest, hasRoom: hasRoom)
        }
    }

    private func handleDialCompleted(client: Int32, guest: Int32, hasRoom: Bool) {
        guard guest >= 0 else {
            close(client)
            state.withLock {
                $0.counts.waiting -= 1
                $0.counts.refused += 1
            }
            if hasRoom { room?.give() }
            return
        }
        Relay.noSigPipe(client)
        Relay.noSigPipe(guest)
        Relay.hostBuffers(client)
        // The framework's descriptor is a Unix socket too, and an upload writes to it, so at
        // macOS's 8 KiB each chunk would take eight writes (#3198, design/macos-and-vms.md
        // "The launcher's relay").
        Relay.hostBuffers(guest)
        Relay.nonBlocking(client)
        Relay.nonBlocking(guest)
        let conn = Connection(client: client, guest: guest, hasRoom: hasRoom)
        connectionsByFd[client] = conn
        connectionsByFd[guest] = conn
        state.withLock {
            $0.counts.waiting -= 1
            $0.counts.held += 1
            $0.counts.total += 1
            $0.live[client] = guest
        }
        syncWatch(conn)
    }

    private func handleIO(_ conn: Connection, fd: Int32, readable: Bool, writable: Bool, scratch: UnsafeMutableRawPointer) {
        let isClient = (fd == conn.client)
        if writable {
            if isClient && conn.guestToClient.hasPending {
                flushPending(&conn.guestToClient, to: conn.client)
            } else if !isClient && conn.clientToGuest.hasPending {
                flushPending(&conn.clientToGuest, to: conn.guest)
            }
        }
        if readable {
            if isClient && !conn.clientToGuest.hasPending {
                if !pumpRead(&conn.clientToGuest, from: conn.client, to: conn.guest, scratch: scratch) {
                    closeConnection(conn)
                    return
                }
            } else if !isClient && !conn.guestToClient.hasPending {
                if !pumpRead(&conn.guestToClient, from: conn.guest, to: conn.client, scratch: scratch) {
                    closeConnection(conn)
                    return
                }
            }
        }
        syncWatch(conn)
    }

    private func flushPending(_ way: inout Way, to: Int32) {
        while way.offset < way.pending.count {
            let written = way.pending.withUnsafeBytes {
                Relay.write(to, $0.baseAddress! + way.offset, way.pending.count - way.offset)
            }
            if written > 0 {
                way.offset += written
                continue
            }
            if written < 0 && errno == EINTR { continue }
            if written < 0 && errno == EAGAIN { return }
            way.taken = false
            way.pending.removeAll(keepingCapacity: false)
            way.offset = 0
            return
        }
        way.pending.removeAll(keepingCapacity: false)
        way.offset = 0
    }

    private func pumpRead(_ way: inout Way, from: Int32, to: Int32, scratch: UnsafeMutableRawPointer) -> Bool {
        for _ in 0..<4 {
            let read = recv(from, scratch, Relay.chunk, Int32(MSG_DONTWAIT))
            if read < 0 {
                if errno == EINTR { continue }
                if errno == EAGAIN { return true }
                return false
            }
            if read == 0 { return false }
            if !way.taken {
                if read < Relay.chunk { return true }
                continue
            }
            var offset = 0
            while offset < read {
                let written = Relay.write(to, scratch + offset, read - offset)
                if written > 0 {
                    offset += written
                    continue
                }
                if written < 0 && errno == EINTR { continue }
                if written < 0 && errno == EAGAIN {
                    let remaining = UnsafeRawBufferPointer(start: scratch + offset, count: read - offset)
                    way.pending = Array(remaining)
                    way.offset = 0
                    return true
                }
                way.taken = false
                break
            }
            if read < Relay.chunk { return true }
        }
        return true
    }

    private func syncWatch(_ conn: Connection) {
        var wantClient: Watch = []
        if !conn.clientToGuest.hasPending { wantClient.insert(.read) }
        if conn.guestToClient.hasPending { wantClient.insert(.write) }

        var wantGuest: Watch = []
        if !conn.guestToClient.hasPending { wantGuest.insert(.read) }
        if conn.clientToGuest.hasPending { wantGuest.insert(.write) }

        guard wantClient != conn.clientWatch || wantGuest != conn.guestWatch else { return }
        // Under backpressure both sides change at once; on macOS that is one `kevent` call.
        poller.update((fd: conn.client, old: conn.clientWatch, new: wantClient),
                      (fd: conn.guest, old: conn.guestWatch, new: wantGuest))
        conn.clientWatch = wantClient
        conn.guestWatch = wantGuest
    }

    private func closeConnection(_ conn: Connection) {
        guard !conn.closed else { return }
        conn.closed = true
        // The guest's descriptor is unregistered before `hangUp`: on macOS `hangUp` closes it
        // asynchronously on the main queue, and until then it would report its end on every
        // wait. The client's is not: the relay alone holds it (accepted here, never duplicated),
        // and closing it below removes it from epoll and kqueue alike.
        poller.update(fd: conn.guest, from: conn.guestWatch, to: [])
        conn.clientWatch = []
        conn.guestWatch = []
        connectionsByFd.removeValue(forKey: conn.client)
        connectionsByFd.removeValue(forKey: conn.guest)

        // Remove from `live` before closing either descriptor so `dropAll` never touches a
        // reused descriptor; decrement `held` after `hangUp` (so `held == 0` means `hangUp` has
        // run) and before `room?.give()` (so `held` never exceeds `room.connections`).
        state.withLock { $0.live[conn.client] = nil }
        // The guest is told now, whatever `hangUp` then does with the descriptor.
        shutdown(conn.guest, Int32(SHUT_RDWR))
        close(conn.client)
        hangUp(conn.guest)
        state.withLock { $0.counts.held -= 1 }
        if conn.hasRoom {
            room?.give()
        }
    }

    private func shutdownAll() {
        // Each connection is in the map twice; `closeConnection` ends it once.
        for conn in Array(connectionsByFd.values) where !conn.closed {
            closeConnection(conn)
        }
        for (waiterID, client) in waitingByID {
            // Closing it ends its peer-close watch.
            close(client)
            state.withLock {
                $0.counts.waiting -= 1
                $0.counts.refused += 1
            }
            // Any in-flight grant not already processed before `.stop` will see `inbox.stopped`
            // and return its slot directly.
            _ = room?.cancel(waiterID: waiterID)
        }
        waitingByID.removeAll()
        waitingByFd.removeAll()
    }
}
