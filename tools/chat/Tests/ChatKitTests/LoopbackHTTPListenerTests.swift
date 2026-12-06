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
        for _ in 0..<20 {
            let peer = try Self.connect(to: listener)
            peers.add(peer)
            if junk == .refusedRequest {
                #expect(try await Self.exchange("GET /favicon.ico HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n", over: peer)
                    .hasPrefix("HTTP/1.1 400 "))
            }
        }
        let peer = try Self.connect(to: listener)
        peers.add(peer)
        #expect(try await Self.exchange("GET /callback?state=fixture HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n", over: peer)
            .hasPrefix("HTTP/1.1 200 "))
    }

    // A connection that has sent its whole request is being answered, so a
    // newcomer evicts only connections still waiting for one: the oldest
    // first, and never the one being answered.
    @Test func aConnectionBeingAnsweredIsNotEvicted() async throws {
        let listener = LoopbackHTTPListener(port: 0)
        let release = DispatchSemaphore(value: 0)
        listener.respond { request in
            guard request.target == "/slow" else { return LoopbackHTTPResponse(status: 200) }
            // 200 only if the test let it go; a wait that ran out is a failure.
            return LoopbackHTTPResponse(status: release.wait(timeout: .now() + 5) == .success ? 200 : 503)
        }
        let peers = HeldSockets()
        defer {
            peers.closeAll()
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
        #expect(try await Self.receive(over: slow).hasPrefix("HTTP/1.1 200 "))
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
        // Cancelled work goes at once. Give it a second, then check it all
        // went before the first deadline was due: work released only by
        // running would still be held then, so a slow run here is a failure,
        // not a pass.
        let released = await deadlines.releasedAfterCancel(within: .seconds(1))
        #expect(released, "\(deadlines.retainedAfterCancel) cancelled deadlines still hold their scheduled work")
        let firstDue = try #require(deadlines.firstArmed).advanced(by: .seconds(5))
        #expect(ContinuousClock.now < firstDue, "the check ran too late to tell cancelled work from work that ran")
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
        // Wait past the deadline, so only the listener can end this read.
        var timeout = timeval(tv_sec: 15, tv_usec: 0)
        try #require(setsockopt(peer, SOL_SOCKET, SO_RCVTIMEO, &timeout, socklen_t(MemoryLayout<timeval>.size)) == 0)
        #expect(await Self.readsEndOfFile(peer))
        #expect(await eventually { listener.held == 0 })
        #expect(deadlines.armed == 1)
        #expect(deadlines.fired == 1)
        #expect(deadlines.firedAfterCancel == 0)
        #expect(deadlines.pending == 0)
        // The worker closes the connection after its deadline fired, which
        // cancels that deadline too, and the timer then lets its work go.
        #expect(deadlines.cancelled == 1)
        #expect(await deadlines.releasedAfterCancel(within: .seconds(1)))
    }

    /// Hands the listener one end of a new socket pair and returns the other.
    private static func connect(to listener: LoopbackHTTPListener) throws -> Int32 {
        var pair: [Int32] = [-1, -1]
        guard socketpair(AF_UNIX, SOCK_STREAM, 0, &pair) == 0 else { throw MCPFailure.listener }
        var enabled: Int32 = 1
        var timeout = timeval(tv_sec: 5, tv_usec: 0)
        guard setsockopt(pair[1], SOL_SOCKET, SO_NOSIGPIPE, &enabled, socklen_t(MemoryLayout<Int32>.size)) == 0,
              setsockopt(pair[1], SOL_SOCKET, SO_RCVTIMEO, &timeout, socklen_t(MemoryLayout<timeval>.size)) == 0 else {
            Darwin.close(pair[0])
            Darwin.close(pair[1])
            throw MCPFailure.listener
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
    @concurrent nonisolated private static func receive(over fd: Int32) async throws -> String {
        var reply: [UInt8] = []
        var chunk = [UInt8](repeating: 0, count: 4096)
        for _ in 0..<16 {
            let count = chunk.withUnsafeMutableBytes { recv(fd, $0.baseAddress, $0.count, 0) }
            guard count > 0 else { break }
            reply += chunk.prefix(count)
        }
        return String(decoding: reply, as: UTF8.self)
    }

    /// Waits (up to the socket's five-second receive timeout) for the
    /// listener to close the connection without a reply.
    @concurrent nonisolated private static func readsEndOfFile(_ fd: Int32) async -> Bool {
        var byte: UInt8 = 0
        return recv(fd, &byte, 1, 0) == 0
    }

    @concurrent nonisolated private static func exchange(_ request: String, over fd: Int32) async throws -> String {
        try send(request, over: fd)
        return try await receive(over: fd)
    }
}

/// Arms each of a listener's deadlines on the listener's own default
/// timer, `LoopbackHTTPListener.dispatchDeadlines`, and returns that timer's
/// own cancel, so the default is what it observes. It counts that work apart
/// from the listener's records: each deadline is pending until it is
/// cancelled or fires, and a fire after its cancel is counted, not passed
/// on. The work handed to the default holds a marker the recorder watches
/// weakly, so it can tell when the default lets that work go.
final class DeadlineRecorder: Sendable {
    /// Lives exactly as long as the work handed to the default timer.
    private final class Work: Sendable {}

    private struct Deadline {
        let requested: DispatchTimeInterval
        weak var work: Work?
        var cancelled = false
        var fired = false
        var firedAfterCancel = false
    }

    private let deadlines = Mutex<[Deadline]>([])
    private let first = Mutex<ContinuousClock.Instant?>(nil)

    /// Deadlines armed so far.
    var armed: Int { deadlines.withLock { $0.count } }

    /// When the first deadline was armed.
    var firstArmed: ContinuousClock.Instant? { first.withLock { $0 } }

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
    var retainedAfterCancel: Int { deadlines.withLock { $0.count { $0.cancelled && $0.work != nil } } }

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
        let work = Work()
        let index = deadlines.withLock { deadlines in
            deadlines.append(Deadline(requested: after, work: work))
            return deadlines.count - 1
        }
        first.withLock { $0 = $0 ?? .now }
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
