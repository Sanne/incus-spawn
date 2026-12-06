// The launcher's control socket (#2031): how isx asks `isx-vm` its state and counts, and asks
// it to stop the machine.
//
// One request a connection, as the guest's agent takes them: the client writes a verb and a
// newline, the server answers with lines and closes. It replaces vfkit's REST endpoint, which
// isx used for one thing (a stop), and the `lsof` count of host descriptors, which was a guess
// at what the relay holds; the relay now says it. It interprets nothing but its own verbs, and
// the socket is the user's alone (`Relay.listen`).
#if canImport(Glibc)
import Glibc
#else
import Darwin
#endif

public enum Control {
    /// The longest request read; a verb is a word.
    public static let requestLimit = 256

    /// One connection's response: the text sent back, and an optional action run only after the
    /// reply has been written and the client closed (such as stopping the launcher).
    public struct Reply: Sendable {
        public var text: String
        public var after: (@Sendable () -> Void)?

        public init(_ text: String, after: (@Sendable () -> Void)? = nil) {
            self.text = text
            self.after = after
        }
    }

    /// Accepts on `listener` and answers each connection's one line with `answer`, one
    /// connection at a time: every answer is a few lines made at once. A client that sends no
    /// line within two seconds is closed unanswered, so it cannot keep the next one waiting.
    /// Returns only when `listener` no longer accepts.
    public static func serve(listener: Int32, answer: (String) -> String) {
        serve(listener: listener) { Reply(answer($0)) }
    }

    /// Accepts on `listener` and answers each connection's one line with `respond`, running its
    /// `after` action only after the reply has been sent and the client closed.
    public static func serve(listener: Int32, respond: (String) -> Reply) {
        while true {
            let client = accept(listener, nil, nil)
            if client < 0 {
                let code = errno
                if code == EINTR || code == ECONNABORTED { continue }
                if code == EBADF || code == EINVAL || code == ENOTSOCK || code == EOPNOTSUPP { return }
                // Out of descriptors or memory, as `Relay.serve` takes it: the connection stays
                // in the backlog, so wait and take it then, rather than spin or end the launcher.
                usleep(100_000)
                continue
            }
            // Non-blocking on the descriptor, not by `MSG_DONTWAIT` alone: macOS's send(2) does not
            // take that flag, and a send that blocks on a client that stopped reading would hold
            // the loop past the write deadline.
            let flags = fcntl(client, F_GETFL)
            if flags >= 0 { _ = fcntl(client, F_SETFL, flags | O_NONBLOCK) }
            #if !canImport(Glibc)
            var on: Int32 = 1
            setsockopt(client, SOL_SOCKET, SO_NOSIGPIPE, &on, socklen_t(MemoryLayout<Int32>.size))
            #endif
            var after: (() -> Void)?
            if let line = readLine(client) {
                let response = respond(line)
                writeAll(client, Array(response.text.utf8))
                after = response.after
            }
            close(client)
            after?()
        }
    }

    #if canImport(Glibc)
    private static let sendFlags = Int32(MSG_NOSIGNAL | MSG_DONTWAIT)
    #else
    private static let sendFlags = Int32(MSG_DONTWAIT)
    #endif

    /// The request, without its newline, or nil when none came whole within the limits.
    /// The whole request has two seconds, not each chunk: a client trickling one byte at a time
    /// is cut once those two seconds are up.
    private static func readLine(_ client: Int32) -> String? {
        var line: [UInt8] = []
        var buffer = [UInt8](repeating: 0, count: requestLimit)
        let deadline = monotonicNanoseconds() + 2_000_000_000
        while line.count < requestLimit {
            guard wait(client, for: Int16(POLLIN), until: deadline) else { return nil }
            let want = requestLimit - line.count
            let got = recv(client, &buffer, want, Int32(MSG_DONTWAIT))
            if got < 0 && (errno == EINTR || errno == EAGAIN) { continue }
            if got <= 0 { return nil }
            for index in 0..<got {
                let byte = buffer[index]
                if byte == UInt8(ascii: "\n") {
                    return String(decoding: line, as: UTF8.self)
                }
                line.append(byte)
            }
        }
        return nil
    }

    /// Writes `reply` to `client` within two seconds, retrying `EINTR` and `EAGAIN`, so a client
    /// that stops reading cannot hold the control loop.
    private static func writeAll(_ client: Int32, _ reply: [UInt8]) {
        guard !reply.isEmpty else { return }
        let deadline = monotonicNanoseconds() + 2_000_000_000
        var sent = 0
        while sent < reply.count {
            let wrote = reply.withUnsafeBytes {
                send(client, $0.baseAddress! + sent, reply.count - sent, sendFlags)
            }
            if wrote > 0 {
                sent += wrote
                continue
            }
            if wrote < 0 && errno == EINTR { continue }
            if wrote < 0 && errno == EAGAIN {
                guard wait(client, for: Int16(POLLOUT), until: deadline) else { return }
                continue
            }
            return
        }
    }

    private static func wait(_ descriptor: Int32, for events: Int16, until deadline: Int64) -> Bool {
        while true {
            let leftNs = deadline - monotonicNanoseconds()
            guard leftNs > 0 else { return false }
            let leftMs = Int32(clamping: (leftNs + 999_999) / 1_000_000)
            var polled = pollfd(fd: descriptor, events: events, revents: 0)
            let ready = poll(&polled, 1, leftMs)
            if ready > 0 { return true }
            if ready == 0 { return false }
            if errno != EINTR { return false }
        }
    }

    private static func monotonicNanoseconds() -> Int64 {
        var now = timespec()
        clock_gettime(CLOCK_MONOTONIC, &now)
        return Int64(now.tv_sec) * 1_000_000_000 + Int64(now.tv_nsec)
    }
}
