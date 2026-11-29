// The display traits of the gallery's window tests: the same conditions and
// skip reasons as OpenUIIntelligentUITests/CollectionWindow.swift's
// `.requiresDisplay` and `.requiresWindowMinimise`, which this package can't
// import (they live in another package's test target). The gate,
// scripts/check-swift-tests.py, matches the reasons word for word.
import AppKit
import Synchronization
import SwiftTestSupport
import Testing

/// Whether this process has a display that is awake and producing frames,
/// sampled afresh on every read.
@MainActor enum DisplayFrames {
    enum State: Equatable { case absent, asleep, ticking }

    nonisolated static let noDisplayReason: Comment = "No macOS display is available"
    nonisolated static let asleepReason: Comment = "display asleep, no frames"
    nonisolated static let sleptDuringRun: Comment = "display slept during run"

    static var state: State {
        if NSScreen.screens.isEmpty { return .absent }
        return mainDisplayIsAsleep || ticks(for: .milliseconds(150)) == 0 ? .asleep : .ticking
    }

    static var mainDisplayIsAsleep: Bool { CGDisplayIsAsleep(CGMainDisplayID()) != 0 }

    nonisolated static var asleepNow: Bool { CGDisplayIsAsleep(CGMainDisplayID()) != 0 }

    private final class Counter: NSObject {
        var ticks = 0
        @objc func tick(_ link: CADisplayLink) { ticks += 1 }
    }

    /// The main screen's display-link callbacks until the first, or `duration`.
    static func ticks(for duration: Duration) -> Int {
        guard let screen = NSScreen.screens.first else { return 0 }
        let counter = Counter()
        let link = screen.displayLink(target: counter, selector: #selector(Counter.tick(_:)))
        let mode = RunLoop.Mode("org.openui.tests.display-frames")
        link.add(to: .main, forMode: mode)
        defer { link.invalidate() }
        let seconds = Double(duration.components.seconds) + Double(duration.components.attoseconds) / 1e18
        let deadline = Date(timeIntervalSinceNow: seconds)
        while Date() < deadline, counter.ticks == 0 {
            RunLoop.main.run(mode: mode, before: deadline)
        }
        return counter.ticks
    }
}

/// Skips a test unless a display is awake and producing frames, naming which
/// is missing; samples again as the test starts and cancels it with the same
/// reason; and turns issues recorded while the display is asleep into one
/// "display slept during run" failure.
struct RequiresDisplayFrames: TestTrait, TestScoping {
    func prepare(for test: Test) async throws {
        switch await DisplayFrames.state {
        case .absent: try await ConditionTrait.disabled(DisplayFrames.noDisplayReason).prepare(for: test)
        case .asleep: try await ConditionTrait.disabled(DisplayFrames.asleepReason).prepare(for: test)
        case .ticking: break
        }
    }

    private final class Slept: Sendable {
        let value = Mutex(false)
    }

    func provideScope(for test: Test, testCase: Test.Case?,
                      performing function: @Sendable () async throws -> Void) async throws {
        let reason: Comment? = switch await DisplayFrames.state {
        case .absent: DisplayFrames.noDisplayReason
        case .asleep: DisplayFrames.asleepReason
        case .ticking: nil
        }
        if let reason {
            if test.isParameterized { withKnownIssue(reason) { Issue.record(reason) } }
            try Test.cancel(reason)
        }
        let slept = Slept()
        try await withKnownIssue(DisplayFrames.sleptDuringRun, isIntermittent: true) {
            try await function()
        } matching: { _ in
            guard DisplayFrames.asleepNow else { return false }
            slept.value.withLock { $0 = true }
            return true
        }
        if slept.value.withLock({ $0 }) {
            Issue.record(DisplayFrames.sleptDuringRun)
        }
    }
}

extension Trait where Self == RequiresDisplayFrames {
    static var requiresDisplay: Self { RequiresDisplayFrames() }
}

/// Whether AppKit minimises a window in this process, measured once with a
/// small probe window, as the gate's probe does.
@MainActor enum WindowMinimise {
    static let refusedReason: Comment = "AppKit refused to minimise a window in this process (unbundled test host)"

    private static var cached: Bool?

    static var works: Bool {
        get async {
            if let cached { return cached }
            let decided = await probe()
            cached = decided
            return decided
        }
    }

    private static func probe() async -> Bool {
        NativeTestWatchdog.beginWaiting("AppKit to minimise the probe window")
        defer { NativeTestWatchdog.finishedWaiting() }
        _ = NSApplication.shared
        let window = NSWindow(contentRect: CGRect(x: 0, y: 0, width: 48, height: 48),
                              styleMask: [.titled, .miniaturizable], backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        defer { window.close() }
        window.orderFrontRegardless()
        let clock = ContinuousClock()
        let shown = clock.now + .seconds(1)
        while !window.occlusionState.contains(.visible), clock.now < shown {
            try? await Task.sleep(for: .milliseconds(20))
        }
        try? await Task.sleep(for: .milliseconds(100))
        window.miniaturize(nil)
        let deadline = clock.now + .seconds(3)
        while !window.isMiniaturized, clock.now < deadline {
            try? await Task.sleep(for: .milliseconds(20))
        }
        let minimised = window.isMiniaturized
        if minimised { window.deminiaturize(nil) }
        return minimised
    }
}

struct RequiresWindowMinimise: TestTrait {
    func prepare(for test: Test) async throws {
        if await !WindowMinimise.works {
            try await ConditionTrait.disabled(WindowMinimise.refusedReason).prepare(for: test)
        }
    }
}

extension Trait where Self == RequiresWindowMinimise {
    static var requiresWindowMinimise: Self { RequiresWindowMinimise() }
}
