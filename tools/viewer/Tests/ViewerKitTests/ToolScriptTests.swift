import AppKit
import Foundation
import OpenUINative
import SwiftUI
import Synchronization
import SwiftTestSupport
import Testing
@testable import ViewerKit

/// A monotonic clock that only moves when the test advances it.
private final class ScriptClock: Clock, Sendable {
    struct Instant: InstantProtocol {
        var offset: Duration
        func advanced(by duration: Duration) -> Instant { Instant(offset: offset + duration) }
        func duration(to other: Instant) -> Duration { other.offset - offset }
        static func < (a: Instant, b: Instant) -> Bool { a.offset < b.offset }
    }

    private struct Sleeper {
        let deadline: Instant
        let continuation: CheckedContinuation<Void, any Error>
    }

    private struct State {
        var now = Instant(offset: .zero)
        var next = 0
        var sleepers: [Int: Sleeper] = [:]
        /// Each told once, after the next sleeper starts or ends.
        var watchers: [@Sendable () -> Void] = []

        mutating func takeWatchers() -> [@Sendable () -> Void] {
            defer { watchers = [] }
            return watchers
        }
    }

    private let state = Mutex(State())

    var now: Instant { state.withLock { $0.now } }
    var minimumResolution: Duration { .milliseconds(1) }

    func sleep(until deadline: Instant, tolerance: Duration?) async throws {
        let id = state.withLock { $0.next += 1; return $0.next }
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { (continuation: CheckedContinuation<Void, any Error>) in
                let (immediate, watchers) = state.withLock { state -> (Result<Void, any Error>?, [@Sendable () -> Void]) in
                    if Task.isCancelled { return (.failure(CancellationError()), []) }
                    if deadline <= state.now { return (.success(()), []) }
                    state.sleepers[id] = Sleeper(deadline: deadline, continuation: continuation)
                    return (nil, state.takeWatchers())
                }
                if let immediate { continuation.resume(with: immediate) }
                for watcher in watchers { watcher() }
            }
        } onCancel: {
            let (sleeper, watchers) = state.withLock { state in
                let sleeper = state.sleepers.removeValue(forKey: id)
                return (sleeper, sleeper == nil ? [] : state.takeWatchers())
            }
            sleeper?.continuation.resume(throwing: CancellationError())
            for watcher in watchers { watcher() }
        }
    }

    /// The deadlines someone is sleeping until, in milliseconds since zero.
    var deadlines: [Int64] {
        state.withLock { $0.sleepers.values.map { Int64($0.deadline.offset / .milliseconds(1)) }.sorted() }
    }

    /// Calls `changed` once, after the next sleeper starts or ends.
    func onNextChange(_ changed: @escaping @Sendable () -> Void) {
        state.withLock { $0.watchers.append(changed) }
    }

    /// Moves the clock to `ms` milliseconds and wakes every sleeper now due.
    func advance(to ms: Int64) {
        let (due, watchers) = state.withLock { state in
            state.now = Instant(offset: .milliseconds(ms))
            let due = state.sleepers.filter { $0.value.deadline <= state.now }
            for id in due.keys { state.sleepers[id] = nil }
            return (due.values.map(\.continuation), due.isEmpty ? [] : state.takeWatchers())
        }
        for continuation in due { continuation.resume() }
        for watcher in watchers { watcher() }
    }
}

/// Resumes a continuation the first time it's told to, from any thread.
private final class ResumeOnce: Sendable {
    private let continuation: Mutex<CheckedContinuation<Void, Never>?>

    init(_ continuation: CheckedContinuation<Void, Never>) {
        self.continuation = Mutex(continuation)
    }

    func resume() {
        continuation.withLock { $0.take() }?.resume()
    }
}

/// What a call returned, observed by `wait`.
@MainActor @Observable private final class Outcome {
    var value: JSONValue?
}

/// Waits for `condition`, checking it again after each change it can see:
/// one to an observed property it read, or a sleeper starting or ending on
/// `clock`. Nothing counts the checks; the suite's watchdog bounds the wait
/// and names it if it never ends. Only advance(to:) moves script or refresh
/// time.
@MainActor private func wait(_ description: String, on clock: ScriptClock? = nil,
                             until condition: () -> Bool) async throws {
    NativeTestWatchdog.beginWaiting(description)
    defer { NativeTestWatchdog.finishedWaiting() }
    while !condition() {
        try Task.checkCancellation()
        await withCheckedContinuation { (changed: CheckedContinuation<Void, Never>) in
            let once = ResumeOnce(changed)
            // Watch first, then read: a change after the read wakes the wait.
            clock?.onNextChange { once.resume() }
            if withObservationTracking(condition, onChange: { once.resume() }) { once.resume() }
        }
    }
}

@Suite(NativeTestWatchdog()) @MainActor struct ScriptedToolOutcomes {
    @Test func rejectsAmbiguousOutcomesAndInvalidDelays() throws {
        for json in [
            "[]", #"{"t":[]}"#, #"{"t":{}}"#, #"{"t":[0]}"#, #"{"t":[{}]}"#,
            #"{"t":[{"value":1}],"t":[{"value":2}]}"#, #"{"t":[{"value":1,"value":2}]}"#,
            #"{"t":[{"value":1,"failed":"no"}]}"#, #"{"t":[{"error":false}]}"#,
            #"{"t":[{"failed":null}]}"#, #"{"t":[{"value":3,"typo":1}]}"#,
            #"{"t":[{"value":1,"delayMs":-1}]}"#, #"{"t":[{"value":1,"delayMs":1.5}]}"#,
            #"{"t":[{"value":1,"delayMs":2147483648}]}"#, #"{"t":[{"value":1,"delayMs":"10"}]}"#
        ] {
            #expect(throws: DecodeError.self, "\(json)") { try ToolScript(json: json) }
        }
    }

    @Test func importingUTF8WithABOMReadsTheScriptAndReportsErrorsInItsJSON() async throws {
        let url = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)
        defer { try? FileManager.default.removeItem(at: url) }
        let bom = "\u{FEFF}"
        try Data((bom + #"{"read":[{"value":"ready"}]}"#).utf8).write(to: url)
        let script = try ToolScript(contentsOf: url)
        #expect(try await script.provider(clock: ScriptClock())("read", nil) == .string("ready"))

        try Data((bom + "{}!").utf8).write(to: url)
        let diagnostic = #expect(throws: JSONError.self) { try ToolScript(contentsOf: url) }
        #expect(diagnostic?.description == "JSON error at byte 2: trailing text")
    }

    @Test func concurrentCallsReserveOutcomesBeforeWaitingAndRepeatTheLast() async throws {
        let script = try ToolScript(json: #"""
        {"read":[{"value":{"first":[true]},"delayMs":100},{"value":null,"delayMs":20}],
         "write":[{"error":"rejected"},{"failed":"offline"}]}
        """#)
        let clock = ScriptClock()
        let provider = script.provider(clock: clock)
        let first = Task { try await provider("read", .number(1)) }
        defer { first.cancel() }
        try await wait("first delay", on: clock) { clock.deadlines == [100] }
        let second = Task { try await provider("read", .number(2)) }
        defer { second.cancel() }
        try await wait("second call before the first returns", on: clock) { clock.deadlines == [20, 100] }
        clock.advance(to: 20)
        #expect(try await second.value == .null)
        let third = Task { try await provider("read", nil) }
        defer { third.cancel() }
        try await wait("repeated last outcome", on: clock) { clock.deadlines == [40, 100] }
        clock.advance(to: 40)
        #expect(try await third.value == .null)
        await #expect(throws: ToolProviderError.toolReported("rejected")) { try await provider("write", nil) }
        await #expect(throws: ToolProviderError.failed("offline")) { try await provider("write", nil) }
        clock.advance(to: 100)
        #expect(try await first.value == .object([("first", .array([.bool(true)]))]))
    }

    @Test func missingToolReportsTheScriptedNamesInFileOrder() async throws {
        let script = try ToolScript(json: #"{"z":[{"value":1}],"a":[{"value":2}]}"#)
        let model = CorpusModel(corpus: try Corpus.load())
        let request = ProgramRequest(title: "Missing tool", text: """
            q = Query("absent")
            root = TextContent(q)
            """, library: .corpus("bench"), toolScript: script)
        await model.open(request, clock: ScriptClock())
        let live = try #require(model.playback?.live)
        try await wait("missing tool issue") { !live.queries.errors.isEmpty }
        let issue = try #require(live.queries.errors.first)
        #expect(issue.code == "tool-not-found")
        #expect(issue.statementId == "q")
        #expect(issue.hint == "Available tools: z, a")
    }

    @Test func resumingAQueryUsesTheOutcomeAfterTheCancelledDelay() async throws {
        let model = CorpusModel(corpus: try Corpus.load())
        let clock = ScriptClock()
        let script = try ToolScript(json: #"{"read":[{"delayMs":100,"value":"first"},{"value":"second"}]}"#)
        let request = ProgramRequest(title: "Paused script", text: """
            q = Query("read")
            root = TextContent(q)
            """, library: .corpus("bench"), toolScript: script)
        await model.open(request, clock: clock)
        let live = try #require(model.playback?.live)
        defer { try? live.detachToolProvider() }
        try await wait("first outcome's delay", on: clock) { clock.deadlines == [100] }

        try live.pauseQueries()
        try await wait("cancelled delay", on: clock) { clock.deadlines.isEmpty }
        try live.resumeQueries()
        try await wait("second outcome after resume") { live.queries.values["q"] == .string("second") }
    }

    @Test func cancellingOverlappingCallsKeepsTheSharedToolCursor() async throws {
        let script = try ToolScript(json: #"""
        {"read":[{"delayMs":100,"value":"first"},{"delayMs":200,"value":"second"},{"value":"third"}]}
        """#)
        let clock = ScriptClock()
        let provider = script.provider(clock: clock)
        let first = Task { try await provider("read", .number(1)) }
        defer { first.cancel() }
        try await wait("first delay", on: clock) { clock.deadlines == [100] }
        let second = Task { try await provider("read", .number(2)) }
        defer { second.cancel() }
        try await wait("overlapping delays", on: clock) { clock.deadlines == [100, 200] }

        first.cancel()
        second.cancel()
        await #expect(throws: CancellationError.self) { try await first.value }
        await #expect(throws: CancellationError.self) { try await second.value }

        let outcome = Outcome()
        let next = Task { outcome.value = try await provider("read", .number(1)) }
        defer { next.cancel() }
        try await wait("next call to return or start a delay", on: clock) {
            outcome.value != nil || !clock.deadlines.isEmpty
        }
        #expect(outcome.value == .string("third"))
    }

    @Test func previewDefersTheFirstCallAndReloadRestartsTheScript() async throws {
        let model = CorpusModel(corpus: try Corpus.load())
        let clock = ScriptClock()
        let request = ProgramRequest(title: "Preview", text: """
            q = Query("read")
            root = TextContent(q)
            """, library: .corpus("bench"), toolScript: try ToolScript(json: #"{"read":[{"value":"one"},{"value":"two"}]}"#))
        await model.open(request, clock: clock)
        let playback = try #require(model.playback)
        let original = try #require(playback.live)
        try await wait("first draw") { original.queries.values["q"] == .string("one") }
        let source = ReplaySource(program: request.text, sizes: [request.text.unicodeScalars.count - 1, 1])
        await playback.load(source, resumeAt: request.text.unicodeScalars.count - 1)
        let reloaded = try #require(playback.live)
        #expect(reloaded !== original)
        #expect(reloaded.isStreaming)
        #expect(reloaded.hasToolProvider)
        #expect(reloaded.queries == QueryStatus())
        await playback.move(to: playback.chunks.count)
        try await wait("first result on the fresh runtime") { reloaded.queries.values["q"] == .string("one") }
    }

    /// No view draws either program here, so nothing hides the original when
    /// the reload replaces it and its queries keep running. In the app a view
    /// does: `ScriptedToolOutcomesInAWindow` covers that path, where the
    /// reload pauses the original's queries and its mutation never finishes.
    @Test func aMutationOfAProgramNoViewDrawsFinishesDuringReloadAndKeepsItsHostEvent() async throws {
        let model = CorpusModel(corpus: try Corpus.load())
        let clock = ScriptClock()
        let request = ProgramRequest(title: "Publish", text: """
            save = Mutation("publish")
            root = Button("Publish", Action([@Run(save), @ToAssistant("Published")]))
            """, library: .corpus("bench"), toolScript: try ToolScript(json: #"{"publish":[{"delayMs":50,"value":true}]}"#))
        await model.open(request, clock: clock)
        let playback = try #require(model.playback)
        let original = try #require(playback.live)
        try original.run("action", of: #require(original.root), message: "Publish")
        try await wait("pending mutation", on: clock) { clock.deadlines == [50] }
        await playback.load(ReplaySource(program: request.text, chunkSize: 16), resumeAt: 16)
        #expect(playback.live !== original)
        clock.advance(to: 50)
        try await wait("original mutation finished") { original.queries.values["save"]?["status"] == .string("success") }
        #expect(playback.hostEvents.isEmpty)
        #expect(playback.restoreComplete(reporting: "replacement refused"))
        #expect(playback.live === original)
        #expect(playback.hostEvents.map(\.humanFriendlyMessage) == ["Published"])
    }

    @Test func aToolReportedMutationErrorStopsItsPlanAndOffersNoQueryRetry() async throws {
        let model = CorpusModel(corpus: try Corpus.load())
        let request = ProgramRequest(title: "Declined", text: """
            $saved = false
            save = Mutation("publish")
            root = Button("Publish", Action([@Run(save), @Set($saved, true)]))
            """, library: .corpus("bench"), toolScript: try ToolScript(json: #"{"publish":[{"error":"declined"}]}"#))
        await model.open(request, clock: ScriptClock())
        let live = try #require(model.playback?.live)
        try live.run("action", of: #require(live.root), message: "Publish")
        try await wait("mutation error") { !live.queries.errors.isEmpty }
        let issue = try #require(live.queries.errors.first)
        #expect(issue.code == "mcp-error" && issue.statementId == "save")
        #expect(issue.message.contains("declined"))
        #expect(live.value(of: "$saved") == .bool(false))
        #expect(QueriesPanel(live: live).retry == nil)
    }

    /// Children as they reach ElementView(live:), including the actual action-bearing buttons.
    private func children(_ playback: Playback) -> [Element] {
        guard case let .list(items)? = playback.drawnRoot?.props.first?.value else { return [] }
        return items.compactMap { if case let .element(child) = $0 { child } else { nil } }
    }

    @Test func newsDeskLoadsRetriesRefreshesAndPublishesThroughTheDrawing() async throws {
        let clock = ScriptClock()
        let model = CorpusModel(corpus: try Corpus.load())
        await model.open(try .newsDesk(), clock: clock)
        let playback = try #require(model.playback)
        let live = try #require(playback.live)
        defer { try? live.detachToolProvider() }
        #expect(playback.step?.result.meta.errors.isEmpty == true)
        #expect(Set(live.queries.loading) == ["desk", "headline"])
        #expect(live.queries.refetching.isEmpty)
        #expect(live.queries.values["__openui_loading"] == nil)
        #expect(live.queries.values["__openui_refetching"] == nil)
        #expect(live.queries.values["__openui_errors"] == nil)
        try await wait("both first loads and the refresh interval", on: clock) { clock.deadlines == [600, 900, 8000] }
        clock.advance(to: 900)
        func draws(_ text: String) -> Bool {
            children(playback).contains { element in
                guard element.typeName == "TextContent", case let .scalar(value)? = element.props.first?.value else { return false }
                return value == .string(text)
            }
        }
        try await wait("headline and desk failure") { draws("Morning edition") && !live.queries.errors.isEmpty }
        let error = try #require(live.queries.errors.first)
        #expect(error.statementId == "desk" && error.code == "tool-error")
        #expect(error.message.contains("Desk is offline"))
        let panel = QueriesPanel(live: live)
        let interaction = live.suspendInteractions()
        #expect(panel.retry == nil)
        interaction.release()
        let retry = try #require(panel.retry)
        try retry()
        try await wait("retry delay", on: clock) { clock.deadlines == [1500, 8000] }
        clock.advance(to: 1500)
        try await wait("recovered desk") { live.queries.errors.isEmpty && draws("Desk connected") }
        #expect(panel.retry == nil)
        clock.advance(to: 8000)
        try await wait("scheduled refresh", on: clock) { clock.deadlines == [8900, 16000] }
        #expect(live.queries.refetching == ["headline"])
        #expect(draws("Morning edition"))
        clock.advance(to: 8900)
        try await wait("refreshed drawing") { draws("Updated edition") }

        func click(_ id: String) throws {
            let button = try #require(children(playback).first { $0.statementId == id && $0.typeName == "Button" })
            try live.run("action", of: button, message: id)
        }
        try click("publish")
        try await wait("publish delay", on: clock) { clock.deadlines == [9600, 16000] }
        #expect(live.queries.values["save"]?["status"] == .string("loading"))
        #expect(StoreRow.rows(of: live).first { $0.name == "$published" }?.json == "0")
        clock.advance(to: 9600)
        try await wait("refetch after publishing", on: clock) { clock.deadlines == [10500, 16000] }
        #expect(live.queries.values["save"]?["status"] == .string("success"))
        #expect(StoreRow.rows(of: live).first { $0.name == "$published" }?.json == "1")
        clock.advance(to: 10500)
        try await wait("published edition") { draws("Latest edition") }
        try click("refresh")
        try await wait("manual refresh", on: clock) { clock.deadlines == [11400, 16000] }
        #expect(live.queries.refetching == ["headline"])
        clock.advance(to: 11400)
        try await wait("manual refresh finished") { live.queries.loading.isEmpty }

        var rendered: [String] = []
        let drawing = ElementDrawing(chrome: { view, element, _ in
            if element.typeName == "TextContent", case let .scalar(.string(text))? = element.props.first?.value {
                rendered.append(text)
            }
            return view
        })
        let renderer = ImageRenderer(content: PlaybackDrawing(playback: playback).environment(\.elementDrawing, drawing))
        renderer.proposedSize = ProposedViewSize(width: 400, height: nil)
        #expect(renderer.nsImage != nil)
        #expect(rendered.contains("Latest edition"))
        #expect(rendered.contains("Desk connected"))
    }
}

extension ViewerWindowTests {
/// A scripted mutation through a reload with the drawing mounted in a window,
/// as the app's playback pane mounts it. Needs a screen.
@Suite(NativeTestWatchdog()) @MainActor struct ScriptedToolOutcomesInAWindow {
    /// The reload draws a new runtime in the original's place, so the
    /// original's view disappears and its queries pause (`PlaybackDrawing`).
    /// That cancels its mutation's call and ends the plan before
    /// `@ToAssistant`, as pausing does (#117). Restoring the original draws it
    /// again, with no host event, and the replacement's view goes. Each
    /// program's live view is seen to mount: an element drawn inside it
    /// appears with that program as its `liveProgram`, which only
    /// `ElementView(live:)` sets.
    @Test func reloadingHidesTheOriginalProgramWhichEndsItsMutationWithoutItsHostEvent() async throws {
        let model = CorpusModel(corpus: try Corpus.load())
        let clock = ScriptClock()
        let request = ProgramRequest(title: "Publish", text: """
            save = Mutation("publish")
            root = Button("Publish", Action([@Run(save), @ToAssistant("Published")]))
            """, library: .corpus("bench"), toolScript: try ToolScript(json: #"{"publish":[{"delayMs":50,"value":true}]}"#))
        await model.open(request, clock: clock)
        let playback = try #require(model.playback)
        let original = try #require(playback.live)

        let mounted = MountedLivePrograms()
        let inspecting = ElementDrawing.inspecting
        let drawing = ElementDrawing(component: inspecting.component, chrome: { view, element, path in
            AnyView(RecordsLiveProgram(content: inspecting.chrome(view, element, path), mounted: mounted))
        }, fallback: inspecting.fallback)
        let host = NSHostingView(rootView: PlaybackDrawing(playback: playback).environment(\.elementDrawing, drawing))
        let window = NSWindow(contentRect: NSRect(x: -20000, y: -20000, width: 400, height: 200),
                              styleMask: [.borderless], backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        defer { window.close() }
        window.contentView = host
        window.orderFrontRegardless()
        await layoutOnMainQueue(host)
        try await wait("the original program's live view to mount") { mounted.programs.contains(ObjectIdentifier(original)) }
        #expect(!original.queriesPaused)

        try original.run("action", of: #require(original.root), message: "Publish")
        try await wait("pending mutation", on: clock) { clock.deadlines == [50] }
        // Resumes mid-stream, so the original stays the complete program to
        // restore, at the fourth step: the first whose partial root,
        // `Button("Publish", Action([@Run`, the replacement's live view draws.
        await playback.load(ReplaySource(program: request.text, chunkSize: 16), resumeAt: 64)
        let replacement = try #require(playback.live)
        #expect(replacement !== original)
        #expect(!replacement.queriesPaused)
        await layoutOnMainQueue(host)
        try await wait("the reload to hide the original program and cancel its call", on: clock) {
            original.queriesPaused && clock.deadlines.isEmpty && original.failure != nil
        }
        try await wait("the replacement's live view to mount") { mounted.programs.contains(ObjectIdentifier(replacement)) }
        #expect(!replacement.queriesPaused)
        #expect(original.failure?.contains("the rest of the action did not run") == true)
        #expect(original.queries.values["save"] == nil)

        clock.advance(to: 50)
        #expect(playback.restoreComplete(reporting: "replacement refused"))
        #expect(playback.live === original)
        await layoutOnMainQueue(host)
        try await wait("the restored program to be drawn again and the replacement's view to go") {
            !original.queriesPaused && replacement.queriesPaused
        }
        #expect(original.queries.values["save"]?["status"] == .string("idle"))
        #expect(playback.hostEvents.isEmpty)
    }
}
}

/// Every live program an element has appeared inside, in order.
@MainActor @Observable private final class MountedLivePrograms {
    var programs: [ObjectIdentifier] = []
}

/// Records the live program its content is drawn for when it appears.
/// `liveProgram` is set only inside `ElementView(live:)`, so a parse result
/// or a placeholder drawn instead records nothing.
private struct RecordsLiveProgram: View {
    let content: AnyView
    let mounted: MountedLivePrograms
    @Environment(\.liveProgram) private var live

    var body: some View {
        content.onAppear {
            if let live { mounted.programs.append(ObjectIdentifier(live)) }
        }
    }
}
