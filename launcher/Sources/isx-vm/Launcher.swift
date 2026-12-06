// The machine and the relays in front of its vsock ports (#2031).
//
// Every setting here is chosen for isx and is one of the decisions of design/macos-and-vms.md
// "The launcher's machine"; vfkit's choice is named where this one differs.
import Dispatch
import Foundation
import IsxRelay
import IsxVmCore
import Virtualization

// A line written whole and unbuffered, so a script that waits for one sees it when it is said.
@Sendable func write(_ line: String, to descriptor: Int32) {
    let bytes = Array("\(line)\n".utf8)
    _ = bytes.withUnsafeBytes { Darwin.write(descriptor, $0.baseAddress, $0.count) }
}

@Sendable func say(_ line: String) { write(line, to: STDOUT_FILENO) }

@Sendable func complain(_ line: String) { write("isx-vm: \(line)", to: STDERR_FILENO) }

@Sendable func fail(_ message: String, status: Int32) -> Never {
    complain(message)
    exit(status)
}

struct Unusable: Error, CustomStringConvertible {
    let description: String
}

/// The guest connections that are open, by descriptor.
///
/// The framework closes a connection's descriptor when its `VZVirtioSocketConnection` is
/// closed or released, so the object is kept for as long as the relay uses the descriptor and
/// closed through the framework, once. vfkit's library does neither: it copies the descriptor,
/// closes the framework's own and lets the object go.
final class GuestConnections: @unchecked Sendable {
    private let lock = NSLock()
    private var open: [Int32: VZVirtioSocketConnection] = [:]

    func hold(_ connection: VZVirtioSocketConnection) -> Int32 {
        let descriptor = connection.fileDescriptor
        lock.withLock { open[descriptor] = connection }
        return descriptor
    }

    /// Closes the connection on the main queue, as every use of the framework's objects is,
    /// whatever thread calls this (#2207). It returns before the close: a caller has shut the
    /// descriptor down already, so the guest knows the connection ended.
    ///
    /// No caller closes the descriptor itself, so its number cannot name another connection
    /// until this close. It is taken out of the table just before, so it is not in here when
    /// another connection gets that number.
    func hangUp(_ descriptor: Int32) {
        DispatchQueue.main.async {
            MainActor.assumeIsolated {
                let connection = self.lock.withLock { self.open.removeValue(forKey: descriptor) }
                connection?.close()
            }
        }
    }
}

/// What a dial waits for: written before the semaphore is signalled and read after it.
private final class Answer: @unchecked Sendable {
    var descriptor: Int32 = -1
}

/// The machine, the relays and what happens on a wake.
///
/// The framework's objects are used on the main queue alone, which is the queue the machine is
/// made on. Everything else here that changes is touched there too. Each relay's event loop
/// reaches the guest through `dialAsync`, which asks the main queue and delivers the descriptor
/// back to the relay when ready; nothing on the main queue ever waits for a relay.
final class Launcher: NSObject, VZVirtualMachineDelegate, @unchecked Sendable {
    private let spec: VmSpec
    private let machine: VZVirtualMachine
    private let guestSockets: VZVirtioSocketDevice?
    private let connections = GuestConnections()
    /// How many connections to the guest the relays have open at once, all three together.
    ///
    /// The framework runs the machine in a process of its own
    /// (`com.apple.Virtualization.VirtualMachine`), which holds a descriptor for each of them
    /// and has room for 256 descriptors: with 248 held it had none left for the next, and the
    /// machine stopped with "Internal Virtualization error" (#2031). That limit is not this
    /// process's to raise. 192 is three quarters of it: the rest is what that process has
    /// open anyway (8, if the 248 filled it), the files of the home's share, which it opens
    /// too, the clock's own connection after a wake, and connections whose close is still on
    /// its way.
    ///
    /// A relay gives room back after `hangUp` queued the close on the main queue, and the
    /// dial that takes it is queued there later, so the close comes before the connect.
    ///
    /// What it gives up: the connection beyond 192 waits for another to end, whoever asks,
    /// the next `isx` command included. Nothing isx does holds that many.
    private let room = GuestRoom(connections: 192)
    private var served: [(port: UInt32, path: String, relay: Relay)] = []
    private var watch = SleepWatch()
    /// Sets the guest's clock, one wake after another: its agent serves one client at a time.
    private let clockQueue = DispatchQueue(label: "isx-vm.clock")
    private var sources: [any DispatchSourceProtocol] = []
    private var stopping = false

    @MainActor init(_ spec: VmSpec) throws {
        self.spec = spec
        machine = VZVirtualMachine(configuration: try Launcher.configuration(spec))
        guestSockets = machine.socketDevices.first as? VZVirtioSocketDevice
        super.init()
        machine.delegate = self
    }

    @MainActor private static func configuration(_ spec: VmSpec) throws -> VZVirtualMachineConfiguration {
        let configuration = VZVirtualMachineConfiguration()
        configuration.cpuCount = spec.cpus
        configuration.memorySize = spec.memoryMiB << 20

        // No initial ramdisk: the appliance kernel is built without support for one
        // (CONFIG_BLK_DEV_INITRD=n) and the framework does not ask for one. vfkit does.
        let boot = VZLinuxBootLoader(kernelURL: URL(fileURLWithPath: spec.kernel))
        boot.commandLine = spec.commandLine
        configuration.bootLoader = boot

        // Every disk as vfkit attaches it: the host's page cache in front of the image, and a
        // guest flush carried out as fsync(). The measurement compares relays, so the disks
        // must not differ. A policy for each disk (the swap disk needs no durability) needs
        // arguments that say which disk is which, and is the shipping launcher's to choose.
        var disks: [VZStorageDeviceConfiguration] = []
        for path in spec.disks {
            let image = try VZDiskImageStorageDeviceAttachment(
                url: URL(fileURLWithPath: path), readOnly: false,
                cachingMode: .cached, synchronizationMode: .fsync)
            disks.append(VZVirtioBlockDeviceConfiguration(attachment: image))
        }
        configuration.storageDevices = disks

        if let mac = spec.mac {
            let network = VZVirtioNetworkDeviceConfiguration()
            network.attachment = VZNATNetworkDeviceAttachment()
            // isx's fixed address, which the guest's lease on the host's NAT follows.
            guard let address = VZMACAddress(string: mac) else {
                throw Unusable(description: "'\(mac)' is not a MAC address")
            }
            network.macAddress = address
            configuration.networkDevices = [network]
        }

        if let log = spec.consoleLog {
            // Not appended to: isx reads a boot's console from the start of the file.
            let console = VZVirtioConsoleDeviceSerialPortConfiguration()
            console.attachment = try VZFileSerialPortAttachment(url: URL(fileURLWithPath: log), append: false)
            configuration.serialPorts = [console]
        }

        // Read-only at the hypervisor. vfkit shares it writable and only the guest's `-o ro`
        // mount keeps it read-only, which root in the guest can undo (crc-org/vfkit#495).
        var shares: [VZDirectorySharingDeviceConfiguration] = []
        for share in spec.shares {
            try VZVirtioFileSystemDeviceConfiguration.validateTag(share.tag)
            let device = VZVirtioFileSystemDeviceConfiguration(tag: share.tag)
            let directory = VZSharedDirectory(url: URL(fileURLWithPath: share.directory), readOnly: true)
            device.share = VZSingleDirectoryShare(directory: directory)
            shares.append(device)
        }
        configuration.directorySharingDevices = shares

        configuration.socketDevices = [VZVirtioSocketDeviceConfiguration()]

        // The host's randomness for the guest's pool from the first moment of the boot. The
        // appliance kernel has the driver (CONFIG_HW_RANDOM_VIRTIO); vfkit gives it no device.
        configuration.entropyDevices = [VZVirtioEntropyDeviceConfiguration()]

        try configuration.validate()
        return configuration
    }

    /// Runs `body` on the main queue.
    private nonisolated func onMain(_ body: @escaping @MainActor @Sendable () -> Void) {
        DispatchQueue.main.async { MainActor.assumeIsolated(body) }
    }

    @MainActor func start() {
        machine.start { @Sendable result in
            switch result {
            case .failure(let error):
                fail("the machine did not start: \(error.localizedDescription)", status: 1)
            case .success:
                self.onMain { self.serve() }
            }
        }
    }

    // Once the machine runs, so a start that failed leaves no socket that answers nobody.
    @MainActor private func serve() {
        for socket in spec.sockets {
            let path = socket.path, port = socket.port
            let relay = Relay(
                dialAsync: { done in self.dialAsync(port: port, done) },
                hangUp: { self.connections.hangUp($0) },
                log: { complain("\(path): \($0)") },
                room: room)
            let listener: Int32
            do {
                listener = try Relay.listen(at: path)
            } catch {
                fail("\(error)", status: 1)
            }
            let serving = Relay.detach {
                relay.serve(listener: listener)
                fail("\(path): stopped accepting", status: 1)
            }
            guard serving else { fail("\(path): no thread to accept on", status: 1) }
            served.append((port, path, relay))
        }
        say("relaying \(served.count) sockets to the guest")
        if let control = spec.control { serveControl(at: control) }

        // Asked every two seconds, with some leeway so the wake-up can share another's.
        let timer = DispatchSource.makeTimerSource(queue: .main)
        timer.schedule(deadline: .now() + 2, repeating: 2.0, leeway: .milliseconds(500))
        timer.setEventHandler { self.onMain { self.wakeIfSlept() } }
        timer.resume()
        sources.append(timer)
    }

    /// Opens a connection to a port of the guest asynchronously on the main queue and delivers
    /// its descriptor (or -1) to `done` without blocking the caller's event loop.
    nonisolated func dialAsync(port: UInt32, _ done: @escaping @Sendable (Int32) -> Void) {
        onMain { self.connect(port, done) }
    }

    /// Opens a connection to a port of the guest and returns its descriptor, or -1 when the
    /// guest does not take it. For any thread but the main one, which it waits for.
    nonisolated func dial(port: UInt32) -> Int32 {
        let answered = DispatchSemaphore(value: 0)
        let answer = Answer()
        onMain {
            self.connect(port) { descriptor in
                answer.descriptor = descriptor
                answered.signal()
            }
        }
        answered.wait()
        return answer.descriptor
    }

    @MainActor private func connect(_ port: UInt32, _ done: @escaping @Sendable (Int32) -> Void) {
        guard let guestSockets else { return done(-1) }
        let connections = self.connections
        guestSockets.connect(toPort: port) { @Sendable result in
            switch result {
            case .success(let connection): done(connections.hold(connection))
            case .failure: done(-1)
            }
        }
    }

    // A host that slept: the guest did not run, so its clock is behind by the time asleep.
    //
    // Its connections are left alone (#2851): an open `isx shell` survives the sleep, and its
    // agent with it, since Incus kills a command whose control connection ends. One that died
    // on either side meanwhile is found by isx, which pings its shells and event streams and
    // cuts a silent one, and retries a stale pooled connection.
    @MainActor private func wakeIfSlept() {
        guard let asleep = watch.slept() else { return }
        say("woke after \(asleep.components.seconds) s asleep")
        guard let port = spec.clockPort else { return }
        // In turn: a second wake while the clock is being set waits for that to end, and then
        // sets it again, since the guest stood still once more.
        clockQueue.async { self.setGuestClock(port: port) }
    }

    // A connection of its own for each wake, tried again for a few seconds: the guest is
    // waking too. vfkit keeps one connection for all of them, and stops for good when that
    // one cannot be made.
    private nonisolated func setGuestClock(port: UInt32) {
        for _ in 0..<5 {
            let agent = dial(port: port)
            if agent >= 0 {
                let reply = GuestClock.set(on: agent)
                shutdown(agent, Int32(SHUT_RDWR))
                connections.hangUp(agent)
                if let reply {
                    if GuestClock.accepted(reply) {
                        say("set the guest's clock")
                    } else {
                        complain("the guest agent did not set the clock: \(reply)")
                    }
                    return
                }
            }
            sleep(1)
        }
        complain("the guest's clock is not set: its agent on vsock port \(port) did not answer")
    }

    /// The counts of every relay, one line each, as `isx-vsock-bridge` prints them.
    @MainActor private func report() {
        for one in served { say("\(one.path) \(one.relay.counts)") }
    }

    // isx's questions, on a thread of their own. The answers that read the machine's state ask
    // the main queue, which never waits for this thread.
    //
    // state   running, or stopping once a stop was asked for, then this process's pid
    // counts  one line for each relayed port: `<port> waiting N held N total N refused N`
    // stop    stopping; the machine is stopped as on SIGTERM, and the launcher exits
    @MainActor private func serveControl(at path: String) {
        let listener: Int32
        do {
            listener = try Relay.listen(at: path, backlog: 16)
        } catch {
            fail("\(error)", status: 1)
        }
        let serving = Relay.detach {
            Control.serve(listener: listener) { verb in self.answer(verb) }
            fail("\(path): stopped accepting", status: 1)
        }
        guard serving else { fail("\(path): no thread to accept on", status: 1) }
    }

    private nonisolated func answer(_ verb: String) -> Control.Reply {
        DispatchQueue.main.sync {
            MainActor.assumeIsolated {
                switch verb {
                case "state":
                    // With the pid, so an isx that lost the pid file finds the VM again.
                    return Control.Reply("\(stopping ? "stopping" : "running") \(getpid())\n")
                case "counts":
                    return Control.Reply(served.map { "\($0.port) \($0.relay.counts)\n" }.joined())
                case "stop":
                    // Started only after Control.serve has written the reply and closed the client,
                    // so exit(0) cannot race with sending "stopping\n".
                    return Control.Reply("stopping\n") { self.onMain { self.stop() } }
                default:
                    return Control.Reply("unknown verb\n")
                }
            }
        }
    }

    // The guest is not asked: isx asks it through its own agent first and sends a signal only
    // when that did not end it. vfkit presses a power button the appliance does not have and
    // waits five seconds before it does this.
    //
    // A second signal while that stop is under way is not a reason to leave before it ends.
    @MainActor private func stop() {
        if stopping { return }
        guard machine.canStop else { exit(0) }
        stopping = true
        machine.stop { @Sendable error in
            if let error { fail("stopping the machine: \(error.localizedDescription)", status: 1) }
            exit(0)
        }
    }

    /// SIGTERM and SIGINT stop the machine, SIGUSR1 prints the relays' counts.
    @MainActor func watchSignals() {
        // Ignored first, so the source below is all that takes one.
        for number in [SIGTERM, SIGINT, SIGUSR1] { signal(number, SIG_IGN) }
        func on(_ number: Int32, _ body: @escaping @MainActor @Sendable () -> Void) {
            let source = DispatchSource.makeSignalSource(signal: number, queue: .main)
            source.setEventHandler { self.onMain(body) }
            source.resume()
            sources.append(source)
        }
        on(SIGTERM) { self.stop() }
        on(SIGINT) { self.stop() }
        on(SIGUSR1) { self.report() }
    }

    // The launcher lives as long as its machine: isx waits for this process to know that the
    // guest has powered off.
    func guestDidStop(_ virtualMachine: VZVirtualMachine) {
        exit(0)
    }

    func virtualMachine(_ virtualMachine: VZVirtualMachine, didStopWithError error: any Error) {
        fail("the machine stopped: \(error.localizedDescription)", status: 1)
    }
}
