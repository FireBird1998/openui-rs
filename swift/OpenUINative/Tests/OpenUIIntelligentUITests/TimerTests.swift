// Timer counts as upstream's components/Timer does: through TimerField (the
// bound or unbound value) and TimerCountdown (running, the reset value and
// the one-second interval), on a clock the test moves.
import OpenUINative
@testable import OpenUIIntelligentUI
import SwiftTestSupport
import Testing

@MainActor @Suite(NativeTestWatchdog()) struct TimerTests {
    private func program(_ source: String) async throws -> LiveProgram {
        NativeTestWatchdog.beginWaiting("Core to load the Intelligent UI library for TimerTests")
        defer { NativeTestWatchdog.finishedWaiting() }
        let live = try LiveProgram(library: try await Core().intelligentUILibrary())
        NativeTestWatchdog.waitingFor("Core to show the TimerTests program")
        try await live.show(response: source, streaming: false)
        #expect(live.errors.map(\.message) == [])
        return live
    }

    private func timer(_ live: LiveProgram, at index: Int = 0) throws -> TimerField {
        let root = try #require(live.root)
        let child = try #require(root.layoutChildren.compactMap(\.element).filter { $0.typeName == "Timer" }.dropFirst(index).first)
        return TimerField(child, path: try #require(child.path))
    }

    /// Lets the countdown's task reach its next sleep, then wakes it at `ms`.
    private func tick(_ clock: ManualClock, to ms: Int64) async throws {
        try await waitForSleep(clock, until: ms)
        clock.advance(to: ms)
        // The woken task runs on the main actor once this test yields.
        for _ in 0..<20 where clock.deadlines.isEmpty { await Task.yield() }
    }

    private func waitForSleep(_ clock: ManualClock, until ms: Int64) async throws {
        for _ in 0..<1000 where clock.deadlines != [ms] { await Task.yield() }
        #expect(clock.deadlines == [ms], "Timer sleeping until \(clock.deadlines), expected [\(ms)]")
    }

    @Test func clockShowsMinutesAndSecondsOrHoursMinutesAndSeconds() {
        #expect(TimerField.clock(0) == "0:00")
        #expect(TimerField.clock(5) == "0:05")
        #expect(TimerField.clock(65) == "1:05")
        #expect(TimerField.clock(600) == "10:00")
        #expect(TimerField.clock(3599) == "59:59")
        #expect(TimerField.clock(3600) == "1:00:00")
        #expect(TimerField.clock(3725) == "1:02:05")
        #expect(TimerField.clock(36000 + 59) == "10:00:59")
    }

    @Test func secondsAreFlooredNumbersAndNeverNegative() {
        #expect(TimerField.seconds(.number(90.9)) == 90)
        #expect(TimerField.seconds(.number(-4)) == 0)
        #expect(TimerField.seconds(.string(" 42 ")) == 42)
        #expect(TimerField.seconds(.string("soon")) == 0)
        #expect(TimerField.seconds(.bool(true)) == 1)
        #expect(TimerField.seconds(.null) == 0)
        #expect(TimerField.seconds(nil) == 0)
        #expect(TimerField.seconds(.array([.number(7)])) == 7)
        #expect(TimerField.seconds(.array([.number(7), .number(8)])) == 0)
        #expect(TimerField.seconds(.object([])) == 0)
        // Beyond any integer type, as JavaScript's numbers are: no trap.
        #expect(TimerField.seconds(.number(1e300)) == 1e300)
        #expect(TimerField.clock(1e300).hasSuffix(":00"))
    }

    @Test func startCountsTheBoundValueDownOnceASecondAndStopsAtZero() async throws {
        let live = try await program("""
        $left = 3
        root = Col([Timer($left, "Tea"), Text($left == 0 ? "Done" : "Brewing")])
        """)
        let field = try timer(live)
        let clock = ManualClock()
        let countdown = TimerCountdown()
        #expect(field.label == "Tea")
        #expect(countdown.toggleTitle(left: 3) == "Start")
        #expect(!countdown.canReset(live: live))

        countdown.toggle(field, live: live, form: nil, clock: clock)
        #expect(countdown.running)
        #expect(countdown.phase(left: 3) == .running)
        #expect(countdown.toggleTitle(left: 3) == "Pause")
        try await tick(clock, to: 1000)
        #expect(live.value(of: "$left") == .number(2))
        try await tick(clock, to: 2000)
        #expect(live.value(of: "$left") == .number(1))
        try await tick(clock, to: 3000)
        #expect(live.value(of: "$left") == .number(0))
        #expect(!countdown.running)
        #expect(countdown.phase(left: 0) == .done)
        #expect(countdown.toggleTitle(left: 0) == "Start")
        // Disabled at 0, and nothing sleeps any more.
        #expect(!countdown.canToggle(left: 0, live: live))
        for _ in 0..<20 { await Task.yield() }
        #expect(clock.deadlines == [])
        let root = try #require(live.root)
        #expect(root.layoutChildren.compactMap(\.element).last?.prop("text")?.ruleScalar == .string("Done"))
    }

    @Test func pauseStopsTheCountAndResumePicksUpFromTheValueShown() async throws {
        let live = try await program("""
        $left = 10
        root = Col([Timer($left)])
        """)
        let field = try timer(live)
        let clock = ManualClock()
        let countdown = TimerCountdown()
        countdown.toggle(field, live: live, form: nil, clock: clock)
        try await tick(clock, to: 1000)
        #expect(live.value(of: "$left") == .number(9))
        try await waitForSleep(clock, until: 2000)
        countdown.toggle(field, live: live, form: nil, clock: clock)
        #expect(!countdown.running)
        #expect(countdown.toggleTitle(left: 9) == "Resume")
        for _ in 0..<20 { await Task.yield() }
        #expect(clock.deadlines == [])
        clock.advance(to: 5000)
        for _ in 0..<20 { await Task.yield() }
        #expect(live.value(of: "$left") == .number(9))

        // Another statement changes the value; the count goes on from it.
        try live.set("$left", to: .number(4))
        countdown.toggle(field, live: live, form: nil, clock: clock)
        try await tick(clock, to: 6000)
        #expect(live.value(of: "$left") == .number(3))
    }

    @Test func resetRestoresTheValueFromTheFirstStart() async throws {
        let live = try await program("""
        $left = 5
        root = Col([Timer($left)])
        """)
        let field = try timer(live)
        let clock = ManualClock()
        let countdown = TimerCountdown()
        countdown.toggle(field, live: live, form: nil, clock: clock)
        try await tick(clock, to: 1000)
        try await waitForSleep(clock, until: 2000)
        // Pause and resume at 1 s: a new interval, due a second later.
        countdown.toggle(field, live: live, form: nil, clock: clock)
        countdown.toggle(field, live: live, form: nil, clock: clock)
        try await tick(clock, to: 2000)
        #expect(live.value(of: "$left") == .number(3))
        #expect(countdown.canReset(live: live))
        countdown.reset(field, live: live, form: nil)
        #expect(live.value(of: "$left") == .number(5))
        #expect(!countdown.running)
        #expect(countdown.startedAt == nil)
        #expect(countdown.toggleTitle(left: 5) == "Start")
        #expect(!countdown.canReset(live: live))
        for _ in 0..<20 { await Task.yield() }
        #expect(clock.deadlines == [])
    }

    @Test func aRefusedTickAtOneSecondKeepsCountingUntilItsWriteLands() async throws {
        let live = try await program("""
        $left = 1
        root = Col([Timer($left)])
        """)
        let field = try timer(live)
        let clock = ManualClock()
        let countdown = TimerCountdown()
        countdown.toggle(field, live: live, form: nil, clock: clock)
        // The write is refused (the answer streams): nothing changes, and
        // the countdown goes on rather than stopping short of 0.
        live.isStreaming = true
        try await tick(clock, to: 1000)
        #expect(live.value(of: "$left") == .number(1))
        #expect(countdown.running)
        #expect(countdown.toggleTitle(left: 1) == "Pause")
        live.isStreaming = false
        try await tick(clock, to: 2000)
        #expect(live.value(of: "$left") == .number(0))
        #expect(!countdown.running)
    }

    @Test func anUnboundTimerCountsItsOwnField() async throws {
        let live = try await program("""
        root = Col([Timer(2, "Plank")])
        """)
        let field = try timer(live)
        #expect(field.name == "Plank")
        #expect(field.seconds(in: live, form: nil) == 2)
        let clock = ManualClock()
        let countdown = TimerCountdown()
        countdown.toggle(field, live: live, form: nil, clock: clock)
        try await tick(clock, to: 1000)
        #expect(live.field(form: nil, name: "Plank") == .number(1))
        #expect(field.seconds(in: live, form: nil) == 1)
        try await tick(clock, to: 2000)
        #expect(field.seconds(in: live, form: nil) == 0)
        #expect(!countdown.running)
        countdown.reset(field, live: live, form: nil)
        #expect(field.seconds(in: live, form: nil) == 2)
    }

    @Test func whileStreamingStartAndResetAreRefusedAndChangeNothing() async throws {
        let live = try await program("""
        $left = 5
        root = Col([Timer($left)])
        """)
        let field = try timer(live)
        let clock = ManualClock()
        let countdown = TimerCountdown()
        live.isStreaming = true
        #expect(!countdown.canToggle(left: 5, live: live))
        countdown.toggle(field, live: live, form: nil, clock: clock)
        #expect(!countdown.running)
        #expect(countdown.startedAt == nil)
        live.isStreaming = false
        countdown.toggle(field, live: live, form: nil, clock: clock)
        try await waitForSleep(clock, until: 1000)
        countdown.toggle(field, live: live, form: nil, clock: clock)
        live.isStreaming = true
        #expect(!countdown.canReset(live: live))
        countdown.reset(field, live: live, form: nil)
        #expect(countdown.startedAt == 5)
        #expect(live.value(of: "$left") == .number(5))
        // At 0 Start is refused as well.
        live.isStreaming = false
        try live.set("$left", to: .number(0))
        #expect(!countdown.canToggle(left: 0, live: live))
        countdown.toggle(field, live: live, form: nil, clock: clock)
        #expect(!countdown.running)
    }
}
