import Foundation
import IsxRelay
import XCTest

#if canImport(Glibc)
import Glibc
private let sockStream = Int32(SOCK_STREAM.rawValue)
#else
import Darwin
private let sockStream = SOCK_STREAM
#endif

/// A listening socket in a directory of its own, and the thread that serves it.
///
/// A test that serves a socket does it through this type, which keeps the descriptor to itself:
/// closing a listener under a running accept() hung one test class (#2265) and sent another's
/// requests to the wrong test (#3708).
final class TestServer: Sendable {
    let directory: String
    let path: String
    private let listener: Int32
    /// Signalled when `serve` returns.
    private let served = DispatchSemaphore(value: 0)

    /// `serve` accepts on the descriptor it is given until that is closed, and must not close it.
    init(_ name: String, serve: @escaping @Sendable (Int32) -> Void) throws {
        // Under /tmp and not the user's temporary directory, which on macOS is too long a path.
        var template = Array("/tmp/isx-\(name)-XXXXXX".utf8CString)
        guard mkdtemp(&template) != nil else { throw RelayError.system(call: "mkdtemp", path: "/tmp", errno: errno) }
        directory = template.withUnsafeBufferPointer { String(cString: $0.baseAddress!) }
        path = directory + "/\(name).sock"
        listener = try Relay.listen(at: path)
        let listener = self.listener, served = self.served
        Thread.detachNewThread {
            serve(listener)
            served.signal()
        }
    }

    func connected() throws -> Int32 {
        let client = socket(AF_UNIX, sockStream, 0)
        guard client >= 0, connect(client) else {
            throw RelayError.system(call: "connect", path: path, errno: errno)
        }
        return client
    }

    /// Closes the listener and waits for `serve` to return, failing the test when it does not.
    func close() {
        // On Linux shutdown() ends serve()'s accept(). On macOS it does not, and close() waits
        // for that accept() to return, which at times it did not do for over a minute: the hang
        // of #2265. So the listener is closed on a thread of its own, and until that close
        // returns, a connection every 50 ms makes the accept() return.
        shutdown(listener, Int32(SHUT_RDWR))
        let closed = DispatchSemaphore(value: 0)
        let listener = self.listener
        Thread.detachNewThread {
            _ = Foundation.close(listener)
            closed.signal()
        }
        while closed.wait(timeout: .now() + 0.05) == .timedOut {
            let poke = socket(AF_UNIX, sockStream, 0)
            _ = connect(poke)
            _ = Foundation.close(poke)
        }
        // Not before serve() has returned: where closing the listener ends accept() with an
        // error serve() retries, it would accept on whatever socket takes this descriptor's
        // number next, which is the next test's listener (#3708).
        XCTAssertEqual(served.wait(timeout: .now() + 2), .success, "serve() still runs after its listener closed")
        unlink(path)
        rmdir(directory)
    }

    func connect(_ client: Int32) -> Bool {
        var address = sockaddr_un()
        address.sun_family = sa_family_t(AF_UNIX)
        withUnsafeMutableBytes(of: &address.sun_path) { $0.copyBytes(from: Array(path.utf8)) }
        return withUnsafePointer(to: &address) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Foundation.connect(client, $0, socklen_t(MemoryLayout<sockaddr_un>.size)) == 0
            }
        }
    }
}
