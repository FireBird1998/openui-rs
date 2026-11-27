// How long the main thread stops while a large tool result is delivered
// (#256). This is a tracked number, not a bound: the test prints the longest
// gap between heartbeat ticks and asserts only what makes that number valid.
//
// The measurement stops its main thread for tens of seconds, so it runs in
// an exit-test child. The shared test process's main thread, which every
// queued @MainActor test needs, only runs a heartbeat of its own meanwhile.
import Darwin
import Dispatch
import Foundation
@testable import OpenUINative
import SwiftTestSupport
import Synchronization
import Testing

/// Its own named limit; see `NativeTestWatchdog.Limit.mainThreadStall`.
@Suite @MainActor struct MainThreadStallTests {
    /// Just the props the program and the tool result use.
    static let schema = #"""
    {"$defs": {
      "Chart": {"properties": {"type": {"type": "string"}, "data": {"type": "array"}, "series": {"type": "array"}}}
    }}
    """#

    /// The child's deadline, counted from just before it is launched. The
    /// measurement took about 56 s in-process on a development Mac; 160 s
    /// ends a stuck child before the parent's 180 s `mainThreadStall` limit
    /// fires, so the child's own deadline is the failure reported.
    static let childSeconds: TimeInterval = 160

    /// Runs `measureLargeToolResultDelivery` in an exit-test child and
    /// prints its measurement line. Meanwhile a 2 ms heartbeat on this
    /// process's main queue records how long this process's main thread went
    /// without running. That is printed, not asserted: like the child's gap
    /// it is a tracked number, not a bound. The gate runs this suite on its
    /// own, after the parallel run (see TESTING.md).
    @Test(NativeTestWatchdog(.mainThreadStall)) func largeToolResultDelivery() async throws {
        let body = ContinuousClock.now
        let parentPID = getpid()
        let heartbeat = Heartbeat()
        defer { heartbeat.stop() }
        NativeTestWatchdog.waitingFor("the parent heartbeat to start")
        let first = await heartbeat.tick { true }
        let childDeadline = ProcessInfo.processInfo.systemUptime + Self.childSeconds
        NativeTestWatchdog.waitingFor("the main-thread stall child to exit")
        let result = await #expect(processExitsWith: .success,
                                   observing: [\.standardOutputContent, \.standardErrorContent],
                                   "Measuring the main-thread stall in a child process") {
            [parentPID = parentPID as pid_t, childDeadline = childDeadline as TimeInterval] in
            try await withStallExitDeadline("Main-thread stall", "delivering the 8 MiB tool result",
                                            by: childDeadline) {
                try await MainThreadStallTests.measureLargeToolResultDelivery(parentPID: parentPID)
            }
        }
        NativeTestWatchdog.waitingFor("the parent heartbeat after the child")
        let last = await heartbeat.tick { true }
        let parent = heartbeat.window(fromTick: first, through: last)
        if let result {
            print(String(decoding: result.standardOutputContent, as: UTF8.self), terminator: "")
            print(String(decoding: result.standardErrorContent, as: UTF8.self), terminator: "")
        } else if ProcessInfo.processInfo.systemUptime >= childDeadline {
            // A failed exit test returns no result, so the deadline's message
            // on the child's standard error can't be shown; say it fired.
            Issue.record("The main-thread stall child was still running at its 160 s deadline, so its watchdog ended it")
        }
        print("Main-thread stall parent: longest main-queue gap \(parent.longest) ms (\(parent.ticks) ticks) " +
              "while the child ran, body \(body.duration(to: .now))")
    }

    /// The 8,388,606-byte scatter from
    /// `ChartScaleTests.drawsSparseScatterFromAdmittedToolResult` (its
    /// `OPENUI_CHART_ABSOLUTE_MAX` shape), returned by a tool provider to a
    /// live program with no view attached. Window one runs from the
    /// provider's return until two ticks after the chart is the live root.
    /// Window two opens ten ticks before an edit that re-evaluates the root
    /// and closes two ticks after the edit returns. Runs only in the child,
    /// and every check is a `#require`, so the child's exit status carries it.
    private static func measureLargeToolResultDelivery(parentPID: pid_t) async throws {
        try #require(getpid() != parentPID, "Expected to measure in the exit-test child")
        let body = ContinuousClock.now
        let count = 1_398_080
        let rows = [.array([.number(0)])] + Array<JSONValue>(repeating: .object([]), count: count - 1)
        let series = Array<JSONValue>(repeating: .string(""), count: count + 1)
        let payload = JSONValue.object([
            ("type", .string("element")), ("typeName", .string("Chart")),
            ("props", .object([("type", .string("scatter")), ("data", .array(rows)), ("series", .array(series))])),
            ("partial", .bool(true)), ("hasDynamicProps", .bool(true)),
        ])
        try #require(payload.compact.utf8.count == 8_388_606)

        let core = Core()
        NativeTestWatchdog.waitingFor("Core to load the test library")
        let live = try LiveProgram(library: try await core.library(schema: Self.schema))
        // The same 132,000-byte response as the chart-scale test, which is
        // what lets the session admit an 8 MiB result.
        let funding = String(repeating: "a", count: 132_000)
        let source = """
        $n = 0
        q = Query("chart", {})
        root = q == "\(funding)" ? Chart("scatter", [$n]) : q
        """
        let returned = Mutex<ContinuousClock.Instant?>(nil)
        try live.attachToolProvider { _, _ in
            returned.withLock { $0 = .now }
            return payload
        }

        let heartbeat = Heartbeat()
        defer { heartbeat.stop() }
        NativeTestWatchdog.waitingFor("Core to show the test program")
        try await live.show(response: source, streaming: false)

        // Window one: delivery.
        NativeTestWatchdog.waitingFor("the chart tool result to become the live root")
        let settled = await heartbeat.tick { live.root != nil || !live.queries.errors.isEmpty }
        await heartbeat.tick(settled + 2)
        try #require(live.queries.errors.isEmpty)
        let start = try #require(returned.withLock { $0 }, "The provider was never called")
        let delivery = heartbeat.window(from: start, through: settled + 2)
        try #require(!live.sizeLimited && !live.depthLimited)
        try #require(live.root?.typeName == "Chart")
        try #require(Self.rows(live) == count)

        // Window two: one edit that re-evaluates the root over the result.
        let opened = heartbeat.count
        NativeTestWatchdog.waitingFor("the heartbeat before the edit")
        await heartbeat.tick(opened + 10)
        let before = live.version
        try live.set("$n", to: .number(1))
        try #require(live.version != before)
        let after = heartbeat.count
        NativeTestWatchdog.waitingFor("the heartbeat after the edit")
        await heartbeat.tick(after + 2)
        let interaction = heartbeat.window(fromTick: opened, through: after + 2)
        try #require(!live.sizeLimited && !live.depthLimited)
        try #require(live.queries.errors.isEmpty)
        try #require(Self.rows(live) == count)

        print("Main-thread stall child: delivery \(delivery.longest) ms (\(delivery.ticks) ticks), " +
              "interaction \(interaction.longest) ms (\(interaction.ticks) ticks), body \(body.duration(to: .now))")
        fflush(stdout)
        // Each window must hold enough heartbeat to measure a gap with.
        try #require(delivery.ticks >= 10)
        try #require(interaction.ticks >= 10)
    }

    private static func rows(_ live: LiveProgram) -> Int? {
        guard case let .list(rows)? = live.root?.props.first(where: { $0.name == "data" })?.value else { return nil }
        return rows.count
    }
}

/// The same behaviour as OpenUIIntelligentUITests' `withExitDeadline`, which
/// this target can't reach: a detached watchdog in the exit-test child names
/// the helper on standard error and exits with failure at `deadline` (a
/// `systemUptime`), so a stuck child also ends the exit test.
private func withStallExitDeadline(_ helper: String, _ activity: String, by deadline: TimeInterval,
                                   _ probe: @MainActor @Sendable () async throws -> Void) async throws {
    let watchdog = Task.detached {
        let remaining = max(0, deadline - ProcessInfo.processInfo.systemUptime)
        try await Task.sleep(for: .seconds(remaining))
        let diagnostic = "\(helper) helper PID \(getpid()) was still running at its deadline while \(activity).\n"
        try? FileHandle.standardError.write(contentsOf: Data(diagnostic.utf8))
        Darwin.exit(EXIT_FAILURE)
    }
    defer { watchdog.cancel() }
    try await probe()
}

/// A main-queue timer every 2 ms, with no leeway, that records the
/// continuous-clock instant of each fire. Waits resume from its handler.
@MainActor private final class Heartbeat {
    private var ticks: [ContinuousClock.Instant] = []
    private var waiters: [(ready: () -> Bool, resume: CheckedContinuation<Int, Never>)] = []
    private let timer = DispatchSource.makeTimerSource(queue: .main)

    init() {
        timer.schedule(deadline: .now(), repeating: .milliseconds(2), leeway: .nanoseconds(0))
        timer.setEventHandler { [weak self] in
            MainActor.assumeIsolated { self?.fire() }
        }
        timer.resume()
    }

    func stop() { timer.cancel() }

    var count: Int { ticks.count }

    private func fire() {
        ticks.append(.now)
        let index = ticks.count - 1
        waiters.removeAll { waiter in
            guard waiter.ready() else { return false }
            waiter.resume.resume(returning: index)
            return true
        }
    }

    /// The index of the first tick, from the next one on, at which `ready`
    /// holds.
    @discardableResult func tick(_ ready: @escaping () -> Bool) async -> Int {
        await withCheckedContinuation { waiters.append((ready, $0)) }
    }

    /// Waits until tick `index` has fired.
    func tick(_ index: Int) async {
        await tick { [unowned self] in ticks.count > index }
    }

    /// From the last tick at or before `start` through tick `end`.
    func window(from start: ContinuousClock.Instant, through end: Int) -> (longest: Int, ticks: Int) {
        let first = ticks.lastIndex { $0 <= start } ?? 0
        return window(fromTick: first, through: end)
    }

    /// The longest gap between consecutive ticks in `first...end`, in whole
    /// milliseconds, and how many ticks that is.
    func window(fromTick first: Int, through end: Int) -> (longest: Int, ticks: Int) {
        let span = ticks[first...end]
        let longest = zip(span, span.dropFirst()).map { $0.duration(to: $1) }.max() ?? .zero
        return (Int(longest / .milliseconds(1)), span.count)
    }
}
