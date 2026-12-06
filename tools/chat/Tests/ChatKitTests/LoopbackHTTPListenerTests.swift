import Darwin
import Foundation
import Synchronization
import Testing
@testable import ChatKit

/// The listener's connection rules, fed connected socket pairs so no port is
/// bound. `MCPTests` covers the same rules through a real loopback callback.
@Suite struct LoopbackHTTPListenerTests {
    enum Junk: CaseIterable {
        /// Connects and sends nothing, as a browser's speculative preconnect does.
        case idle
        /// Sends a whole request the handler refuses, such as a favicon request.
        case refusedRequest
    }

    // #289: the callback's listener took 16 connections in all and 8 at once,
    // so 20 junk connections left the real redirect nowhere to land.
    @Test(arguments: Junk.allCases)
    func twentyJunkConnectionsLeaveRoomForTheRealRequest(_ junk: Junk) async throws {
        // Built as MCPCallback.start builds the sign-in listener.
        let listener = LoopbackHTTPListener(port: 0)
        listener.respond { request in
            LoopbackHTTPResponse(status: request.target == "/callback?state=fixture" ? 200 : 400)
        }
        let peers = HeldSockets()
        defer {
            peers.closeAll()
            listener.stop()
        }
        // Each request is in its socket before the listener takes the
        // connection, so the connection's five-second deadline, which runs
        // from that moment, cannot end it while a loaded machine is slow to
        // resume this test between taking it and sending.
        for _ in 0..<20 {
            switch junk {
            case .idle:
                peers.add(try Self.connect(to: listener))
            case .refusedRequest:
                let peer = try Self.connect(to: listener, sending: "GET /favicon.ico HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
                peers.add(peer)
                #expect(await Self.receive(over: peer).hasPrefix("HTTP/1.1 400 "))
            }
        }
        let peer = try Self.connect(to: listener, sending: "GET /callback?state=fixture HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
        peers.add(peer)
        #expect(await Self.receive(over: peer).hasPrefix("HTTP/1.1 200 "))
    }

    // A connection that has sent its whole request is being answered, so a
    // newcomer evicts only connections still waiting for one: the oldest
    // first, and never the one being answered.
    //
    // Only eviction may end a connection here. The connection deadline is
    // left unarmed (the tests below cover it), and the slow request is held
    // until the test lets it go: on a loaded machine (GitHub's three-core
    // runner, where other tests can hold every Swift concurrency thread)
    // this test can be resumed seconds late, and a five-second deadline or
    // wait running out in that gap ended the slow request before the
    // newcomers arrived (#475).
    @Test func aConnectionBeingAnsweredIsNotEvicted() async throws {
        let listener = LoopbackHTTPListener(port: 0, deadlines: { _, _ in {} })
        let release = DispatchSemaphore(value: 0)
        listener.respond { request in
            guard request.target == "/slow" else { return LoopbackHTTPResponse(status: 200) }
            // 200 only if the test let it go; a wait that ran out is a
            // failure. The bound only keeps a failed test from holding a
            // worker for good.
            return LoopbackHTTPResponse(status: release.wait(timeout: .now() + .seconds(Self.patience)) == .success ? 200 : 503)
        }
        let peers = HeldSockets()
        defer {
            peers.closeAll()
            // Frees the handler if the test ended before letting it go.
            release.signal()
            listener.stop()
        }
        let slow = try Self.connect(to: listener)
        peers.add(slow)
        try Self.send("GET /slow HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n", over: slow)
        // Wait until the handler holds the request, then fill every slot.
        try #require(await eventually { listener.answering == 1 })
        var newcomers: [Int32] = []
        for _ in 0..<20 {
            let peer = try Self.connect(to: listener)
            peers.add(peer)
            newcomers.append(peer)
        }
        // Eviction happens as each newcomer is accepted. The slow request
        // keeps one of the 8 slots, so the 7 newest newcomers stay open and
        // the 13 oldest were shut down, which their peers read at once.
        let open = LoopbackHTTPListener.maxConcurrentConnections - 1
        let closed = newcomers.map(Self.wasClosed)
        #expect(closed == Array(repeating: true, count: newcomers.count - open) + Array(repeating: false, count: open))
        #expect(listener.answering == 1)
        // The newest newcomer was admitted, not refused: it is answered
        // while the slow request is still with the handler.
        let newest = try #require(newcomers.last)
        #expect(try await Self.exchange("GET /quick HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n", over: newest)
            .hasPrefix("HTTP/1.1 200 "))
        release.signal()
        #expect(await Self.receive(over: slow).hasPrefix("HTTP/1.1 200 "))
    }

    // #289 review: each connection used to queue a five-second timeout that
    // stayed queued after the connection closed, so short connections piled
    // up timeout work past the listener's descriptor bound. The recorder
    // arms the listener's own default timer for the full five seconds and
    // watches the work it scheduled, not just its callback: once a deadline
    // is cancelled, that work must be released long before it was due. A
    // default whose cancel leaves the work queued, whether or not it would
    // still call back, keeps it alive and shows up here.
    @Test func noDeadlineOutlivesItsConnection() async throws {
        let deadlines = DeadlineRecorder()
        let listener = LoopbackHTTPListener(port: 0, deadlines: { deadlines.arm($0, $1) })
        listener.respond { _ in LoopbackHTTPResponse(status: 200) }
        defer { listener.stop() }
        // More than the 64 descriptors the listener holds at once.
        let count = 100
        var finished = 0
        for _ in 0..<count {
            let peer = try Self.connect(to: listener)
            defer { Darwin.close(peer) }
            // End the request unsent; the worker closes its end, which the
            // peer reads as end of file once the worker is done with it.
            Darwin.shutdown(peer, SHUT_WR)
            if await Self.readsEndOfFile(peer) { finished += 1 }
        }
        #expect(finished == count)
        #expect(listener.held == 0)
        // Every connection armed its five-second deadline through the seam,
        // and every one was cancelled as its connection closed.
        #expect(deadlines.armed == count)
        #expect(deadlines.requested == Array(repeating: .seconds(5), count: count))
        #expect(deadlines.cancelled == count)
        // Cancelled work goes at once. The recorder notes the moment each
        // deadline's work is let go, so a loaded machine that is slow to
        // resume this check cannot fail it, and work released only by
        // running, or kept until it was due, is still caught: it is let go
        // no earlier than its deadline.
        let released = await deadlines.releasedAfterCancel(within: .seconds(Self.patience))
        #expect(released, "\(deadlines.retainedAfterCancel) cancelled deadlines still hold their scheduled work")
        #expect(deadlines.releasedWhenDue == 0, "\(deadlines.releasedWhenDue) cancelled deadlines held their work until it was due")
        #expect(deadlines.fired == 0)
        #expect(deadlines.firedAfterCancel == 0)
        #expect(deadlines.pending == 0)
    }

    // The timer that replaced the queued timeout still ends a connection
    // that sends nothing, five seconds after it was accepted.
    @Test func anIdleConnectionIsClosedAtItsDeadline() async throws {
        let deadlines = DeadlineRecorder()
        let listener = LoopbackHTTPListener(port: 0, deadlines: { deadlines.arm($0, $1) })
        listener.respond { _ in LoopbackHTTPResponse(status: 200) }
        let peers = HeldSockets()
        defer {
            peers.closeAll()
            listener.stop()
        }
        let peer = try Self.connect(to: listener)
        peers.add(peer)
        // The peer's receive timeout is far past the deadline, so only the
        // listener can end this read.
        #expect(await Self.readsEndOfFile(peer))
        #expect(await eventually { listener.held == 0 })
        #expect(deadlines.armed == 1)
        #expect(deadlines.fired == 1)
        #expect(deadlines.firedAfterCancel == 0)
        #expect(deadlines.pending == 0)
        // The worker closes the connection after its deadline fired, which
        // cancels that deadline too, and the timer then lets its work go.
        #expect(deadlines.cancelled == 1)
        #expect(await deadlines.releasedAfterCancel(within: .seconds(Self.patience)))
    }

    /// Seconds a test waits for something the listener will do, far past its
    /// five-second deadline. It only stops a failed test from hanging; no
    /// passing run comes near it.
    private static let patience = 60

    /// Blocking socket reads in these tests run on threads of their own: one
    /// blocked on a Swift concurrency thread takes it from every test running
    /// alongside, and GitHub's runner has only three.
    private static let reads = DispatchQueue(label: "dev.openui-rs.chat.tests.loopback-reads",
                                             attributes: .concurrent)

    private static func blocking<T: Sendable>(_ work: @escaping @Sendable () -> T) async -> T {
        await withCheckedContinuation { continuation in
            reads.async { continuation.resume(returning: work()) }
        }
    }

    /// Hands the listener one end of a new socket pair, with `request`
    /// already written to the other end, and returns that other end.
    private static func connect(to listener: LoopbackHTTPListener, sending request: String? = nil) throws -> Int32 {
        var pair: [Int32] = [-1, -1]
        guard socketpair(AF_UNIX, SOCK_STREAM, 0, &pair) == 0 else { throw MCPFailure.listener }
        var enabled: Int32 = 1
        var timeout = timeval(tv_sec: patience, tv_usec: 0)
        guard setsockopt(pair[1], SOL_SOCKET, SO_NOSIGPIPE, &enabled, socklen_t(MemoryLayout<Int32>.size)) == 0,
              setsockopt(pair[1], SOL_SOCKET, SO_RCVTIMEO, &timeout, socklen_t(MemoryLayout<timeval>.size)) == 0 else {
            Darwin.close(pair[0])
            Darwin.close(pair[1])
            throw MCPFailure.listener
        }
        if let request {
            do {
                try send(request, over: pair[1])
            } catch {
                Darwin.close(pair[0])
                Darwin.close(pair[1])
                throw error
            }
        }
        listener.accept(pair[0])
        return pair[1]
    }

    /// Whether the listener has shut its end down, without waiting: a closed
    /// peer reads end of file at once, an open idle one would block.
    private static func wasClosed(_ fd: Int32) -> Bool {
        var byte: UInt8 = 0
        return recv(fd, &byte, 1, MSG_DONTWAIT) == 0
    }

    private static func send(_ request: String, over fd: Int32) throws {
        let bytes = Array(request.utf8)
        guard bytes.withUnsafeBytes({ Darwin.send(fd, $0.baseAddress, $0.count, 0) }) == bytes.count else {
            throw MCPFailure.connection
        }
    }

    /// What came back before the listener closed the connection, empty if
    /// it was closed unanswered.
    private static func receive(over fd: Int32) async -> String {
        await blocking {
            var reply: [UInt8] = []
            var chunk = [UInt8](repeating: 0, count: 4096)
            for _ in 0..<16 {
                let count = chunk.withUnsafeMutableBytes { recv(fd, $0.baseAddress, $0.count, 0) }
                guard count > 0 else { break }
                reply += chunk.prefix(count)
            }
            return String(decoding: reply, as: UTF8.self)
        }
    }

    /// Waits (up to the socket's receive timeout, `patience`) for the
    /// listener to close the connection without a reply.
    private static func readsEndOfFile(_ fd: Int32) async -> Bool {
        await blocking {
            var byte: UInt8 = 0
            return recv(fd, &byte, 1, 0) == 0
        }
    }

    private static func exchange(_ request: String, over fd: Int32) async throws -> String {
        try send(request, over: fd)
        return await receive(over: fd)
    }
}

/// Arms each of a listener's deadlines on the listener's own default
/// timer, `LoopbackHTTPListener.dispatchDeadlines`, and returns that timer's
/// own cancel, so the default is what it observes. It counts that work apart
/// from the listener's records: each deadline is pending until it is
/// cancelled or fires, and a fire after its cancel is counted, not passed
/// on. The work handed to the default holds a marker that notes the moment
/// the default lets that work go, so when the test reads it does not matter.
final class DeadlineRecorder: Sendable {
    /// Lives exactly as long as the work handed to the default timer.
    private final class Work: Sendable {
        let released: @Sendable () -> Void
        init(released: @escaping @Sendable () -> Void) { self.released = released }
        deinit { released() }
    }

    private struct Deadline {
        let requested: DispatchTimeInterval
        /// When the deadline was armed plus what was asked for, on the clock
        /// Dispatch's timers keep, read before the timer was set: no later
        /// than the timer is due.
        let due: SuspendingClock.Instant?
        var released: SuspendingClock.Instant?
        var cancelled = false
        var fired = false
        var firedAfterCancel = false
    }

    private let deadlines = Mutex<[Deadline]>([])

    /// Deadlines armed so far.
    var armed: Int { deadlines.withLock { $0.count } }

    /// The interval the listener asked for, per armed deadline.
    var requested: [DispatchTimeInterval] { deadlines.withLock { $0.map(\.requested) } }

    /// Deadlines whose cancel ran.
    var cancelled: Int { deadlines.withLock { $0.count { $0.cancelled } } }

    /// Deadlines that fired before any cancel.
    var fired: Int { deadlines.withLock { $0.count { $0.fired } } }

    /// Deadlines whose timer fired after the default's cancel had returned.
    var firedAfterCancel: Int { deadlines.withLock { $0.count { $0.firedAfterCancel } } }

    /// Deadlines neither cancelled nor fired.
    var pending: Int { deadlines.withLock { $0.count { !$0.cancelled && !$0.fired } } }

    /// Cancelled deadlines whose work the default still holds.
    var retainedAfterCancel: Int { deadlines.withLock { $0.count { $0.cancelled && $0.released == nil } } }

    /// Cancelled deadlines, never fired, whose work the default let go only
    /// once it was due, or still holds: work kept for its timer rather than
    /// dropped by the cancel.
    var releasedWhenDue: Int {
        deadlines.withLock { deadlines in
            deadlines.count { deadline in
                guard deadline.cancelled, !deadline.fired else { return false }
                guard let released = deadline.released, let due = deadline.due else { return true }
                return released >= due
            }
        }
    }

    /// Whether every cancelled deadline's work is released within `limit`.
    func releasedAfterCancel(within limit: Duration) async -> Bool {
        let end = ContinuousClock.now.advanced(by: limit)
        while retainedAfterCancel > 0 {
            guard ContinuousClock.now < end else { return false }
            try? await Task.sleep(for: .milliseconds(5))
        }
        return true
    }

    func arm(_ after: DispatchTimeInterval, _ fire: @escaping @Sendable () -> Void) -> @Sendable () -> Void {
        let index = deadlines.withLock { deadlines in
            deadlines.append(Deadline(requested: after, due: Self.duration(after).map { .now + $0 }))
            return deadlines.count - 1
        }
        let work = Work { [self] in
            let now = SuspendingClock.now
            deadlines.withLock { $0[index].released = $0[index].released ?? now }
        }
        let cancelTimer = LoopbackHTTPListener.dispatchDeadlines(after) { [self] in
            withExtendedLifetime(work) {
                if noteFire(index) { fire() }
            }
        }
        return { [self] in
            // The default's cancel first: only a fire that starts after it
            // has returned is counted as outliving its cancel.
            cancelTimer()
            deadlines.withLock { $0[index].cancelled = true }
        }
    }

    private static func duration(_ interval: DispatchTimeInterval) -> Duration? {
        switch interval {
        case let .seconds(count): .seconds(count)
        case let .milliseconds(count): .milliseconds(count)
        case let .microseconds(count): .microseconds(count)
        case let .nanoseconds(count): .nanoseconds(count)
        case .never: nil
        @unknown default: nil
        }
    }

    /// True for a deadline's first fire before any cancel, which the
    /// listener then sees.
    private func noteFire(_ index: Int) -> Bool {
        deadlines.withLock { deadlines in
            if deadlines[index].cancelled {
                deadlines[index].firedAfterCancel = true
                return false
            }
            guard !deadlines[index].fired else { return false }
            deadlines[index].fired = true
            return true
        }
    }
}
