// Thin OS event-multiplexer used by `Relay`'s single event-loop thread: `epoll` + `eventfd` on
// Linux, `kqueue` + `EVFILT_USER` on macOS.
// No Foundation: `isx-vsock-bridge` links statically on Linux.
#if canImport(Glibc)
import CIsxEpoll
import Glibc
#else
import Darwin

// `kevent` names both Darwin's struct and its function, and `Darwin.kevent` finds only the struct,
// so a call through it is read as the struct's initializer. Unqualified, a call of six unlabelled
// arguments can only be the function.
private func keventCall(
    _ kq: Int32,
    _ changes: UnsafePointer<kevent>?,
    _ changeCount: Int32,
    _ events: UnsafeMutablePointer<kevent>?,
    _ eventCount: Int32,
    _ timeout: UnsafePointer<timespec>?
) -> Int32 {
    kevent(kq, changes, changeCount, events, eventCount, timeout)
}
#endif

struct Watch: OptionSet, Equatable {
    let rawValue: UInt8
    static let read = Watch(rawValue: 1 << 0)
    static let write = Watch(rawValue: 1 << 1)
}

enum PollEvent {
    case wakeup
    case fd(Int32, readable: Bool, writable: Bool, peerClosed: Bool)
}

final class Poller: @unchecked Sendable {
    #if canImport(Glibc)
    private let epfd: Int32
    private let wakeFd: Int32
    private var events = [isx_epoll_event_t](repeating: isx_epoll_event_t(), count: 64)

    init?() {
        let epfd = isx_epoll_create()
        guard epfd >= 0 else { return nil }
        let wakeFd = isx_eventfd_create()
        guard wakeFd >= 0 else {
            Glibc.close(epfd)
            return nil
        }
        guard isx_epoll_ctl(epfd, ISX_EPOLL_CTL_ADD, wakeFd, ISX_EPOLLIN) == 0 else {
            Glibc.close(wakeFd)
            Glibc.close(epfd)
            return nil
        }
        self.epfd = epfd
        self.wakeFd = wakeFd
    }

    func close() {
        Glibc.close(wakeFd)
        Glibc.close(epfd)
    }

    func wake() {
        var one: UInt64 = 1
        _ = Glibc.write(wakeFd, &one, MemoryLayout<UInt64>.size)
    }

    func update(fd: Int32, from old: Watch, to new: Watch) {
        guard old != new else { return }
        if new.isEmpty {
            _ = isx_epoll_ctl(epfd, ISX_EPOLL_CTL_DEL, fd, 0)
            return
        }
        var mask: UInt32 = 0
        if new.contains(.read) { mask |= ISX_EPOLLIN }
        if new.contains(.write) { mask |= ISX_EPOLLOUT }
        let op = old.isEmpty ? ISX_EPOLL_CTL_ADD : ISX_EPOLL_CTL_MOD
        _ = isx_epoll_ctl(epfd, op, fd, mask)
    }

    /// Both sides of a connection: epoll takes one descriptor a call.
    func update(_ first: (fd: Int32, old: Watch, new: Watch), _ second: (fd: Int32, old: Watch, new: Watch)) {
        update(fd: first.fd, from: first.old, to: first.new)
        update(fd: second.fd, from: second.old, to: second.new)
    }

    func watchPeerClose(fd: Int32) {
        // Watching EPOLLRDHUP without EPOLLIN detects peer close even with unread bytes in the
        // receive buffer, without waking on unread data while the client waits for room.
        _ = isx_epoll_ctl(epfd, ISX_EPOLL_CTL_ADD, fd, ISX_EPOLLRDHUP)
    }

    func unwatchPeerClose(fd: Int32) {
        _ = isx_epoll_ctl(epfd, ISX_EPOLL_CTL_DEL, fd, 0)
    }

    /// After a half-close: an empty mask stops EPOLLRDHUP from firing again, while epoll still
    /// reports EPOLLHUP once the client closes fully. `unwatchPeerClose` still removes it.
    func watchFullCloseOnly(fd: Int32) {
        _ = isx_epoll_ctl(epfd, ISX_EPOLL_CTL_MOD, fd, 0)
    }

    func wait(_ handle: (PollEvent) -> Void) -> Bool {
        let ready = isx_epoll_wait(epfd, &events, Int32(events.count), -1)
        if ready < 0 {
            return errno == EINTR
        }
        let wakeFd = self.wakeFd
        for index in 0..<Int(ready) {
            let ev = events[index]
            let fd = ev.fd
            if fd == wakeFd {
                // Not a semaphore eventfd: one read takes the whole count and resets it to zero,
                // so a second read would only fail with EAGAIN.
                var drained: UInt64 = 0
                _ = Glibc.read(wakeFd, &drained, MemoryLayout<UInt64>.size)
                handle(.wakeup)
            } else {
                let flags = ev.events
                let hupOrErr = (flags & (ISX_EPOLLHUP | ISX_EPOLLERR)) != 0
                let readable = (flags & ISX_EPOLLIN) != 0 || hupOrErr
                let writable = (flags & ISX_EPOLLOUT) != 0 || hupOrErr
                let peerClosed = (flags & ISX_EPOLLRDHUP) != 0 || hupOrErr
                handle(.fd(fd, readable: readable, writable: writable, peerClosed: peerClosed))
            }
        }
        return true
    }

    #else
    private typealias KEvent = Darwin.kevent
    private static let wakeIdent: UInt = 1

    private let kq: Int32
    private var events = [KEvent](repeating: KEvent(), count: 64)

    init?() {
        let kq = Darwin.kqueue()
        guard kq >= 0 else { return nil }
        _ = fcntl(kq, F_SETFD, FD_CLOEXEC)
        var reg = KEvent(
            ident: Poller.wakeIdent,
            filter: Int16(EVFILT_USER),
            flags: UInt16(EV_ADD | EV_CLEAR),
            fflags: 0,
            data: 0,
            udata: nil
        )
        guard keventCall(kq, &reg, 1, nil, 0, nil) == 0 else {
            Darwin.close(kq)
            return nil
        }
        self.kq = kq
    }

    func close() {
        Darwin.close(kq)
    }

    func wake() {
        var trigger = KEvent(
            ident: Poller.wakeIdent,
            filter: Int16(EVFILT_USER),
            flags: 0,
            fflags: UInt32(NOTE_TRIGGER),
            data: 0,
            udata: nil
        )
        _ = keventCall(kq, &trigger, 1, nil, 0, nil)
    }

    func update(fd: Int32, from old: Watch, to new: Watch) {
        update((fd: fd, old: old, new: new), (fd: -1, old: [], new: []))
    }

    /// Both sides of a connection in one `kevent` call. Each change carries `EV_RECEIPT`, so a
    /// change that fails is reported in a receipt of its own and the changes after it are still
    /// applied, and the call returns the receipts without taking any pending event.
    func update(_ first: (fd: Int32, old: Watch, new: Watch), _ second: (fd: Int32, old: Watch, new: Watch)) {
        var changes = (KEvent(), KEvent(), KEvent(), KEvent())
        var receipts = (KEvent(), KEvent(), KEvent(), KEvent())
        var count = 0
        withUnsafeMutablePointer(to: &changes) { changeTuple in
            changeTuple.withMemoryRebound(to: KEvent.self, capacity: 4) { list in
                func change(_ fd: Int32, _ filter: Int32, _ watched: Bool) {
                    list[count] = KEvent(
                        ident: UInt(fd),
                        filter: Int16(filter),
                        flags: UInt16((watched ? EV_ADD : EV_DELETE) | EV_RECEIPT),
                        fflags: 0,
                        data: 0,
                        udata: nil
                    )
                    count += 1
                }
                func side(_ fd: Int32, _ old: Watch, _ new: Watch) {
                    guard fd >= 0 else { return }
                    if old.contains(.read) != new.contains(.read) {
                        change(fd, Int32(EVFILT_READ), new.contains(.read))
                    }
                    if old.contains(.write) != new.contains(.write) {
                        change(fd, Int32(EVFILT_WRITE), new.contains(.write))
                    }
                }
                side(first.fd, first.old, first.new)
                side(second.fd, second.old, second.new)
                guard count > 0 else { return }
                withUnsafeMutablePointer(to: &receipts) { receiptTuple in
                    receiptTuple.withMemoryRebound(to: KEvent.self, capacity: 4) { out in
                        _ = keventCall(kq, list, Int32(count), out, Int32(count), nil)
                    }
                }
            }
        }
    }

    func watchPeerClose(fd: Int32) {
        // EV_CLEAR delivers once if data arrives (where EV_EOF is clear) and again when the peer
        // closes (with EV_EOF set), avoiding level-triggered spinning on unread bytes.
        var ev = KEvent(
            ident: UInt(fd),
            filter: Int16(EVFILT_READ),
            flags: UInt16(EV_ADD | EV_CLEAR),
            fflags: 0,
            data: 0,
            udata: nil
        )
        _ = keventCall(kq, &ev, 1, nil, 0, nil)
    }

    func unwatchPeerClose(fd: Int32) {
        var ev = KEvent(
            ident: UInt(fd),
            filter: Int16(EVFILT_READ),
            flags: UInt16(EV_DELETE),
            fflags: 0,
            data: 0,
            udata: nil
        )
        _ = keventCall(kq, &ev, 1, nil, 0, nil)
    }

    /// On macOS a half-close already reads as ended (`poll` reports `POLLHUP` on `EV_EOF`), so
    /// this is reached only by a client that has not fully closed; nothing more is watched.
    func watchFullCloseOnly(fd: Int32) {
        unwatchPeerClose(fd: fd)
    }

    func wait(_ handle: (PollEvent) -> Void) -> Bool {
        let ready = keventCall(kq, nil, 0, &events, Int32(events.count), nil)
        if ready < 0 {
            return errno == EINTR
        }
        for index in 0..<Int(ready) {
            let ev = events[index]
            if ev.filter == Int16(EVFILT_USER) {
                handle(.wakeup)
            } else {
                let fd = Int32(ev.ident)
                let peerClosed = (ev.flags & UInt16(EV_EOF | EV_ERROR)) != 0
                let readable = ev.filter == Int16(EVFILT_READ)
                let writable = ev.filter == Int16(EVFILT_WRITE)
                handle(.fd(fd, readable: readable, writable: writable, peerClosed: peerClosed))
            }
        }
        return true
    }
    #endif
}
