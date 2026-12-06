import CoreFoundation
import Darwin
import Foundation
import Synchronization

struct LoopbackHTTPRequest {
    let method: String
    let target: String
    let headers: [String: String]
    let body: Data
}

struct LoopbackHTTPResponse {
    var status: Int
    var headers: [String: String] = [:]
    var body = Data()
    var sent: @Sendable () -> Void = {}

    var wireBytes: Data {
        var header = "HTTP/1.1 \(status) Response\r\nConnection: close\r\nContent-Length: \(body.count)\r\n"
        for (name, value) in headers { header += "\(name): \(value)\r\n" }
        return Data((header + "\r\n").utf8) + body
    }
}

/// The connection budget, header and body bounds apply before parsing.
final class LoopbackHTTPListener: Sendable {
    typealias Shutdown = @Sendable (_ close: @Sendable () -> Void, _ acknowledge: @Sendable () -> Void) -> Void
    private typealias Handler = @Sendable (LoopbackHTTPRequest) -> LoopbackHTTPResponse
    /// Arms a connection's deadline: `fire` runs once `after` has passed,
    /// unless the returned cancel runs first. A seam so tests can count the
    /// timeout work still pending, apart from the listener's own records.
    typealias Deadlines = @Sendable (_ after: DispatchTimeInterval, _ fire: @escaping @Sendable () -> Void)
        -> @Sendable () -> Void

    /// The listener's own queues. Workers block in `recv`, so they run on a
    /// queue of their own rather than a global one: a queue made with a label
    /// gets a thread even when blocked work has taken the global pool, so
    /// neither a connection nor a deadline's timer waits behind other work.
    static let workers = DispatchQueue(label: "dev.openui-rs.chat.loopback", qos: .userInitiated,
                                       attributes: .concurrent)
    private static let timers = DispatchQueue(label: "dev.openui-rs.chat.loopback-deadlines")

    /// A Dispatch timer per connection. Cancelling it drops its work at once.
    static let dispatchDeadlines: Deadlines = { after, fire in
        let timer = DispatchSource.makeTimerSource(queue: timers)
        timer.setEventHandler(handler: fire)
        timer.schedule(deadline: .now() + after)
        // Activated before it can be released: Dispatch traps on releasing
        // a source that was never activated.
        timer.activate()
        return { timer.cancel() }
    }

    private struct Connection {
        let fd: Int32
        /// Cancels the timer that shuts the connection down when its time is
        /// up. The worker calls it as it closes the connection, so no timeout
        /// work outlives a connection.
        let cancelDeadline: @Sendable () -> Void
        /// Still waiting for a whole request, so it can be evicted.
        var reading = true
        var evicted = false
    }

    private struct State {
        /// Connections still to accept; nil for no lifetime budget.
        var remaining: Int?
        var nextID: UInt64 = 0
        var connections: [UInt64: Connection] = [:]
        var handler: Handler?

        var answering: Int { connections.values.count { !$0.reading && !$0.evicted } }
    }

    private struct Lifecycle {
        var socket: CFSocket?
        var stopping = false
        var finished = false
    }

    private let port: UInt16
    private let lifecycle = Mutex(Lifecycle())
    private let stopped = AsyncThrowingStream<Void, any Error>.makeStream()
    private let shutdown: Shutdown
    private let deadlines: Deadlines
    private let state: Mutex<State>
    // Releasing a local socket needs no peer response. Allow a second for
    // dispatch, then invalidate the native socket directly from another queue.
    static let shutdownDeadline: DispatchTimeInterval = .seconds(1)
    private static let connectionDeadline: DispatchTimeInterval = .seconds(5)
    /// Connections served at once. A newcomer past this evicts the oldest
    /// connection still waiting for its request, so connections that send
    /// nothing cannot keep a real request out.
    static let maxConcurrentConnections = 8
    /// Descriptors held at once, counting evicted ones whose worker has yet
    /// to close them.
    private static let maxHeldConnections = 64
    private static let maxHeaderBytes = 16 << 10
    private let maxBodyBytes: Int

    /// `maxConnections` is a lifetime budget; nil, the default, sets none.
    /// The sign-in callback sets none: refused requests would use it up, and
    /// its two-minute wait, the per-connection deadline and the concurrency
    /// bound already bound its work.
    init(port: UInt16 = 0, maxConnections: Int? = nil, maxBodyBytes: Int = 0,
         shutdown: @escaping Shutdown = { close, acknowledge in
             close()
             acknowledge()
         },
         deadlines: @escaping Deadlines = LoopbackHTTPListener.dispatchDeadlines) {
        self.port = port
        self.shutdown = shutdown
        self.deadlines = deadlines
        state = Mutex(State(remaining: maxConnections))
        self.maxBodyBytes = maxBodyBytes
    }

    deinit { closeSocket() }

    /// Connections whose whole request is with the handler or being answered.
    var answering: Int { state.withLock { $0.answering } }

    /// Connections held, counting evicted ones whose worker has yet to close them.
    var held: Int { state.withLock { $0.connections.count } }

    func respond(_ handler: @escaping @Sendable (LoopbackHTTPRequest) -> LoopbackHTTPResponse) {
        state.withLock { $0.handler = handler }
    }

    func start() throws -> URL {
        try Task.checkCancellation()
        return try lifecycle.withLock { lifecycle in
            guard !lifecycle.stopping, lifecycle.socket == nil else { throw MCPFailure.listener }
            let (fd, origin) = try Self.bind(port)
            // The socket owns its descriptor. Keep only a weak target in its
            // callback context so abandoning the listener also releases it.
            let target = AcceptTarget(self)
            var context = CFSocketContext(version: 0, info: Unmanaged.passUnretained(target).toOpaque(),
                                          retain: { pointer in
                guard let pointer else { return nil }
                _ = Unmanaged<AcceptTarget>.fromOpaque(pointer).retain()
                return pointer
            }, release: { pointer in
                if let pointer { Unmanaged<AcceptTarget>.fromOpaque(pointer).release() }
            }, copyDescription: nil)
            guard let socket = CFSocketCreateWithNative(nil, fd, CFSocketCallBackType.acceptCallBack.rawValue,
                                                       { _, _, _, data, info in
                guard let data else { return }
                let accepted = data.load(as: CFSocketNativeHandle.self)
                if let info, let listener = Unmanaged<AcceptTarget>.fromOpaque(info).takeUnretainedValue().listener {
                    listener.accept(accepted)
                } else {
                    Darwin.close(accepted)
                }
            }, &context) else {
                Darwin.close(fd)
                throw MCPFailure.listener
            }
            CFSocketSetSocketFlags(socket, CFSocketGetSocketFlags(socket) | CFOptionFlags(kCFSocketCloseOnInvalidate))
            guard let source = CFSocketCreateRunLoopSource(nil, socket, 0) else {
                CFSocketInvalidate(socket)
                throw MCPFailure.listener
            }
            lifecycle.socket = socket
            CFRunLoopAddSource(CFRunLoopGetMain(), source, .commonModes)
            return origin
        }
    }

    private final class AcceptTarget {
        weak var listener: LoopbackHTTPListener?
        init(_ listener: LoopbackHTTPListener) { self.listener = listener }
    }

    private static func bind(_ port: UInt16) throws -> (Int32, URL) {
        let fd = socket(AF_INET, SOCK_STREAM, IPPROTO_TCP)
        guard fd >= 0 else { throw MCPFailure.listener }
        var transferred = false
        defer { if !transferred { Darwin.close(fd) } }
        var enabled: Int32 = 1
        guard fcntl(fd, F_SETFD, FD_CLOEXEC) != -1,
              setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &enabled, socklen_t(MemoryLayout<Int32>.size)) == 0
        else { throw MCPFailure.listener }
        var address = sockaddr_in()
        address.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        address.sin_family = sa_family_t(AF_INET)
        address.sin_port = port.bigEndian
        address.sin_addr.s_addr = INADDR_LOOPBACK.bigEndian
        var size = socklen_t(address.sin_len)
        let result = withUnsafeMutablePointer(to: &address) { pointer in
            pointer.withMemoryRebound(to: sockaddr.self, capacity: 1) { address in
                Darwin.bind(fd, address, size) == 0 &&
                listen(fd, SOMAXCONN) == 0 &&
                getsockname(fd, address, &size) == 0
            }
        }
        guard result, let origin = URL(string: "http://127.0.0.1:\(UInt16(bigEndian: address.sin_port))")
        else { throw MCPFailure.listener }
        transferred = true
        return (fd, origin)
    }

    func stop() {
        let deadline = DispatchTime.now() + Self.shutdownDeadline
        let first = lifecycle.withLock { lifecycle in
            guard !lifecycle.stopping else { return false }
            lifecycle.stopping = true
            return true
        }
        guard first else { return }
        Self.timers.asyncAfter(deadline: deadline) { [weak self] in
            self?.finishShutdown(timedOut: true)
        }
        Self.workers.async {
            self.shutdown({ self.closeSocket() }, { self.finishShutdown(timedOut: false) })
        }
    }

    func stopAndWait() async throws {
        stop()
        // Caller cancellation starts shutdown, but must not cancel the wait
        // for the port to be released.
        try await Task {
            var iterator = stopped.stream.makeAsyncIterator()
            _ = try await iterator.next()
        }.value
    }

    private func finishShutdown(timedOut: Bool) {
        closeConnections()
        lifecycle.withLock { lifecycle in
            guard !lifecycle.finished else { return }
            if let socket = lifecycle.socket { CFSocketInvalidate(socket) }
            lifecycle.socket = nil
            lifecycle.finished = true
            stopped.continuation.finish(throwing: timedOut ? MCPFailure.listenerShutdownTimeout : nil)
        }
    }

    private func closeSocket() {
        closeConnections()
        lifecycle.withLock { lifecycle in
            if let socket = lifecycle.socket { CFSocketInvalidate(socket) }
            lifecycle.socket = nil
        }
    }

    private func closeConnections() {
        state.withLock { state in
            state.remaining = 0
            for connection in state.connections.values { Darwin.shutdown(connection.fd, SHUT_RDWR) }
        }
    }

    /// Takes one connection the socket accepted. Internal so tests can hand
    /// it connected socket pairs, which need no port.
    func accept(_ fd: Int32) {
        var enabled: Int32 = 1
        guard fcntl(fd, F_SETFD, FD_CLOEXEC) != -1,
              fcntl(fd, F_SETFL, 0) != -1,
              setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &enabled, socklen_t(MemoryLayout<Int32>.size)) == 0
        else { Darwin.close(fd); return }

        let accepted = state.withLock { state -> UInt64? in
            guard state.remaining.map({ $0 > 0 }) != false,
                  state.connections.count < Self.maxHeldConnections else { return nil }
            // At most maxHeldConnections entries, so this scan is bounded.
            var live = 0
            var oldestReading: UInt64?
            for (key, connection) in state.connections where !connection.evicted {
                live += 1
                if connection.reading, oldestReading.map({ key < $0 }) != false { oldestReading = key }
            }
            if live >= Self.maxConcurrentConnections {
                guard let oldest = oldestReading, let victim = state.connections[oldest] else { return nil }
                // Its worker wakes, finds no request and closes it.
                state.connections[oldest]?.evicted = true
                Darwin.shutdown(victim.fd, SHUT_RDWR)
            }
            if let remaining = state.remaining { state.remaining = remaining - 1 }
            let id = state.nextID
            state.nextID &+= 1
            // Armed only for an admitted connection, and it never fires while
            // this lock is held.
            let cancelDeadline = deadlines(Self.connectionDeadline) { [weak self] in
                self?.state.withLock { state in
                    if let connection = state.connections[id] { Darwin.shutdown(connection.fd, SHUT_RDWR) }
                }
            }
            state.connections[id] = Connection(fd: fd, cancelDeadline: cancelDeadline)
            return id
        }
        guard let id = accepted else { Darwin.close(fd); return }
        // Each worker handles one bounded request. Shutdown wakes both recv
        // and send, and only the worker closes the descriptor.
        Self.workers.async {
            defer {
                self.state.withLock { state in
                    state.connections.removeValue(forKey: id)?.cancelDeadline()
                    Darwin.close(fd)
                }
            }
            guard let request = self.read(fd) else { return }
            // A request read in full can no longer be evicted. One evicted
            // as it completed is dropped unanswered, before the handler can
            // act on a reply that would never be sent.
            let respond = self.state.withLock { state -> Handler? in
                guard state.connections[id]?.evicted == false else { return nil }
                state.connections[id]?.reading = false
                return state.handler
            }
            guard let respond else { return }
            let response = respond(request)
            if Self.send(response.wireBytes, through: fd) { response.sent() }
        }
    }

    private func read(_ fd: Int32) -> LoopbackHTTPRequest? {
        let separator = Data("\r\n\r\n".utf8)
        var buffer = Data()
        // Every receive consumes at least one byte or ends the request.
        for _ in 0..<(Self.maxHeaderBytes + maxBodyBytes) {
            guard let bytes = Self.receive(from: fd) else { return nil }
            buffer.append(bytes)
            if let end = buffer.range(of: separator) {
                guard end.lowerBound <= Self.maxHeaderBytes,
                      let head = String(data: buffer.prefix(upTo: end.lowerBound), encoding: .utf8),
                      let parsed = Self.parse(head), parsed.length <= maxBodyBytes else { return nil }
                let prefix = buffer.suffix(from: end.upperBound)
                guard prefix.count <= parsed.length else { return nil }
                var body = Data(prefix)
                for _ in 0..<(parsed.length - body.count) {
                    if body.count == parsed.length { break }
                    guard let chunk = Self.receive(from: fd),
                          chunk.count <= parsed.length - body.count else { return nil }
                    body.append(chunk)
                }
                return LoopbackHTTPRequest(method: parsed.method, target: parsed.target, headers: parsed.headers, body: body)
            }
            if buffer.count >= Self.maxHeaderBytes { return nil }
        }
        return nil
    }

    private static func parse(_ head: String) -> (method: String, target: String, headers: [String: String], length: Int)? {
        let lines = head.components(separatedBy: "\r\n")
        let request = lines.first?.split(separator: " ") ?? []
        guard request.count == 3, let method = request.first,
              let target = request.dropFirst().first, target.hasPrefix("/") else { return nil }
        var headers: [String: String] = [:]
        for line in lines.dropFirst() {
            let pieces = line.split(separator: ":", maxSplits: 1, omittingEmptySubsequences: false)
            guard pieces.count == 2, let key = pieces.first?.lowercased(), let value = pieces.last,
                  headers[key] == nil else { return nil }
            headers[key] = value.trimmingCharacters(in: .whitespaces)
        }
        guard headers["transfer-encoding"] == nil,
              let length = Int(headers["content-length"] ?? "0"), length >= 0 else { return nil }
        return (String(method), String(target), headers, length)
    }

    private static func receive(from fd: Int32) -> Data? {
        var bytes = Data(count: 4096)
        let count = bytes.withUnsafeMutableBytes { recv(fd, $0.baseAddress, $0.count, 0) }
        return count > 0 ? bytes.prefix(count) : nil
    }

    private static func send(_ data: Data, through fd: Int32) -> Bool {
        data.withUnsafeBytes { bytes in
            guard let start = bytes.baseAddress else { return false }
            var sent = 0
            // Each successful write consumes at least one byte.
            for _ in 0..<bytes.count {
                let count = Darwin.send(fd, start.advanced(by: sent), bytes.count - sent, 0)
                guard count > 0 else { return false }
                sent += count
                if sent == bytes.count { return true }
            }
            return false
        }
    }
}
