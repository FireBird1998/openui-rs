// #346 round 2: an app-built JSONValue deeper than the depth `parse`
// enforces (512, JSON.swift) is refused at every place it enters the
// library, with the error that boundary already reports for over-deep data,
// and the library releases what it was handed without recursing. Each case
// runs in an exit-test child, so a crash fails that case alone and shows
// its signal. The child exits 0 only when the error reached the host and
// nothing changed; another status names what went wrong (see `Outcome`).
import Foundation
@testable import OpenUINative
import SwiftTestSupport
import SwiftUI
import Synchronization
import Testing

private func deepArrays(_ depth: Int) -> JSONValue {
    var value = JSONValue.number(1)
    for _ in 0..<depth { value = .array([value]) }
    return value
}

private let deepSchema = #"""
{"$defs": {
  "TextContent": {"properties": {"text": {"type": "string"}}},
  "Input": {"properties": {"name": {"type": "string"}, "value": {}, "rules": {}}},
  "CustomField": {"properties": {"name": {}, "value": {}, "rules": {}}},
  "Button": {"properties": {"label": {"type": "string"}, "action": {}, "variant": {"type": "string"}}},
  "Buttons": {"properties": {"buttons": {"type": "array"}}},
  "Form": {"properties": {"name": {"type": "string"}, "fields": {"type": "array"}, "buttons": {}}}
}}
"""#

/// Why a child failed, as its exit status.
private enum Outcome: Int32 {
    case refused = 0
    /// No error reached the host: the value was taken.
    case accepted = 10
    /// An error reached the host, but not the boundary's kind.
    case wrongKind = 11
    /// The refusal changed something (the store, the drawing, an event ran).
    case changed = 12
    /// The setup did not reach the boundary.
    case setup = 13
    /// The tool provider ran on the main thread, not the cooperative pool.
    case providerOnMain = 14
    /// After the refusal, a later ordinary write failed: the session holds
    /// what it cannot read back.
    case wedged = 15
    /// A value at the limit was refused, or did not read back as written.
    case notReadBack = 16
}

/// The first element of `type` in the tree, depth first.
@MainActor private func first(_ type: String, in live: LiveProgram) -> Element? {
    guard let root = live.root else { return nil }
    var values: [PropValue] = [.element(root)]
    while let value = values.popLast() {
        switch value {
        case let .element(element):
            if element.typeName == type { return element }
            values += element.props.map(\.value).reversed()
        case let .list(items): values += items.reversed()
        case let .record(fields): values += fields.map(\.value).reversed()
        default: break
        }
    }
    return nil
}

@MainActor private func liveProgram(_ source: String, bindings: [(component: String, prop: String)] = [],
                                    events: @escaping @MainActor (HostEvent) -> Void = { _ in }) async throws -> LiveProgram {
    let core = Core()
    let library = try await core.library(schema: deepSchema)
    let live = try LiveProgram(library: library, bindings: bindings, onHostEvent: events)
    try live.show(try await core.parseOneShot(source, library: library))
    return live
}

/// A throwing boundary: refused with `kind`, the store as it was, read
/// back through the session as well as the drawn snapshot.
@MainActor private func refusal(_ kind: OpenUIError.Kind, _ live: LiveProgram?, _ body: () async throws -> Void) async -> Outcome {
    let before = live?.state
    let failure = live?.failure
    let stored = try? live?.session.snapshot()
    let version = try? live?.session.version()
    do {
        try await body()
        return .accepted
    } catch {
        let error = OpenUIError(error)
        FileHandle.standardError.write(Data("refused: \(error.kind) \(error.message)\n".utf8))
        guard error.kind == kind else { return .wrongKind }
        guard live?.state == before, live?.failure == failure,
              (try? live?.session.snapshot()) == stored, (try? live?.session.version()) == version else { return .changed }
        return .refused
    }
}

/// The app's own values, kept until the child exits: releasing one this deep
/// is the app's job, which this test does not do.
private let kept = Mutex<[JSONValue]>([])

/// The boundaries, by name, so an exit test can carry one to its child.
private enum Boundary {
    @MainActor static func run(_ name: String, depth: Int) async throws -> Outcome {
        switch name {
        case "toolProvider": return try await toolProvider(depth)
        case "fieldReader": return try await fieldReader(depth)
        case "hostFunction": return try await hostFunction(depth)
        default: break
        }
        // The boundaries that borrow the app's value: the app keeps it (here,
        // for the rest of the child, which exits without releasing it).
        let deep = deepArrays(depth)
        kept.withLock { $0.append(deep) }
        switch name {
        case "set":
            let live = try await liveProgram("$v = 0\nroot = TextContent(\"v \" + $v)")
            return await refusal(.invalidJSON, live) { try live.set("$v", to: deep) }
        case "setField":
            let live = try await liveProgram("root = Form(\"f\", [Input(\"x\", null)], Buttons([]))")
            return await refusal(.invalidJSON, live) { try live.setField(form: "f", name: "x", to: deep) }
        case "write":
            let live = try await liveProgram("$v = 0\nroot = Input(\"x\", $v)", bindings: [("Input", "value")])
            guard case let .binding(marker)? = live.root?.props.first(where: { $0.name == "value" })?.value else { return .setup }
            return await refusal(.invalidJSON, live) { try live.write(marker, deep) }
        case "enter":
            let live = try await liveProgram("root = Form(\"f\", [Input(\"x\", null)], Buttons([]))")
            guard let input = first("Input", in: live) else { return .setup }
            return await refusal(.invalidJSON, live) { try live.enter(deep, into: input, form: "f") }
        case "showPersisted":
            let core = Core()
            let library = try await core.library(schema: deepSchema)
            let live = try LiveProgram(library: library)
            let step = try await core.parseOneShot("$v = 0\nroot = TextContent(\"v \" + $v)", library: library)
            try live.show(step)
            return await refusal(.invalidJSON, live) { try live.show(step, persisted: .object([("$v", deep)])) }
        case "buildMessage":
            return await refusal(.limitExceeded, nil) { _ = try await Core().buildMessage(content: "x", context: deep) }
        case "actionMessageFormState":
            return await refusal(.limitExceeded, nil) { _ = try await Core().buildActionUserMessage(label: "x", formState: deep) }
        case "actionMessageContext":
            return await refusal(.limitExceeded, nil) { _ = try await Core().buildActionUserMessage(label: "x", context: deep) }
        case "systemPrompt":
            return await refusal(.invalidPromptSpec, nil) { _ = try await Core().systemPrompt(library: deep) }
        case "cloudConfigBlock":
            return await refusal(.invalidPromptSpec, nil) { _ = try await Core().cloudConfigBlock(library: deep) }
        case "toolInputSchema":
            let options = PromptOptions(tools: [.spec(ToolSpec(name: "t", inputSchema: deep))])
            return await refusal(.invalidPromptSpec, nil) {
                _ = try await Core().systemPrompt(library: .object([("components", .object([]))]), options: options)
            }
        case "toolOutputSchema":
            let options = PromptOptions(tools: [.spec(ToolSpec(name: "t", inputSchema: .object([]), outputSchema: deep))])
            return await refusal(.invalidPromptSpec, nil) {
                _ = try await Core().systemPrompt(library: .object([("components", .object([]))]), options: options)
            }
        default:
            return .setup
        }
    }

    /// The provider builds the value on the cooperative pool and hands it
    /// over: the library holds its last reference. The host sees the call's
    /// tool error in `queries.errors`, as for a result over the core's limits.
    @MainActor static func toolProvider(_ depth: Int) async throws -> Outcome {
        let live = try await liveProgram("q = Query(\"read\", {}, \"none\")\nroot = TextContent(\"Got \" + q)")
        let onMain = Mutex(false)
        try live.attachToolProvider { _, _ in
            if pthread_main_np() != 0 { onMain.withLock { $0 = true } }
            return deepArrays(depth)
        }
        while live.queries.errors.isEmpty {
            await withCheckedContinuation { (next: CheckedContinuation<Void, Never>) in
                DispatchQueue.main.async { next.resume() }
            }
        }
        if onMain.withLock({ $0 }) { return .providerOnMain }
        let issue = live.queries.errors[0]
        FileHandle.standardError.write(Data("tool error: \(issue.code) \(issue.message)\n".utf8))
        guard issue.code == "tool-error", issue.message.contains("depth limit") else { return .wrongKind }
        guard live.queries.values == .object([("q", .string("none"))]) else { return .changed }
        return .refused
    }

    /// #309's round-1 finding 4: a registered reader returns the value, so
    /// the library holds its last reference. The check runs as a primary
    /// button's click runs it (`ButtonView`): inside `attempt`, before the
    /// action, so the host sees the refusal in `failure` and nothing is sent.
    @MainActor static func fieldReader(_ depth: Int) async throws -> Outcome {
        var events: [HostEvent] = []
        let live = try await liveProgram("root = Form(\"f\", [CustomField(\"x\", null, {required: true})], Buttons([Button(\"Send\")]))") {
            events.append($0)
        }
        live.registerValidationComponent("CustomField") { _, _, _ in deepArrays(depth) }
        guard let button = first("Button", in: live) else { return .setup }
        let validation = FormValidation()
        live.attempt {
            guard try validation.validate(enclosing: button, in: live, formName: "f") else { return }
            try live.run("action", of: button, message: "Send", form: "f")
        }
        guard let failure = live.failure else { return events.isEmpty ? .setup : .accepted }
        FileHandle.standardError.write(Data("failure: \(failure)\n".utf8))
        guard failure.contains("nests deeper than 512 levels") else { return .wrongKind }
        return events.isEmpty ? .refused : .changed
    }

    /// An app's function returns the value on the session's callback
    /// thread, so the library holds its last reference. A refused result is
    /// a thrown function, reported in `errors` with the prop as null.
    @MainActor static func hostFunction(_ depth: Int) async throws -> Outcome {
        let deep = defineFunction(name: "Deep", description: "", params: []) { _ in deepArrays(depth) }
        let box = defineComponent(name: "Box", description: "", props: [.init("value", .any)])
        let library = try await Core().createLibrary(components: [box], functions: [deep])
        let live = try LiveProgram(library: library)
        // The tree itself past the core's limit is refused by `show`
        // (`native view JSON nested too deeply`): the result was taken.
        do { try await live.show(response: "root = Box(@Deep())", streaming: false) } catch {
            FileHandle.standardError.write(Data("show threw: \(OpenUIError(error).kind) \(OpenUIError(error).message)\n".utf8))
            return .accepted
        }
        let messages = live.errors.map(\.message)
        FileHandle.standardError.write(Data("errors: \(messages)\n".utf8))
        guard live.rootJSON?["props"]?["value"] == .null else { return .accepted }
        guard messages.contains(where: { $0.contains("@Deep threw") && $0.contains("depth limit") }) else {
            return messages.isEmpty ? .accepted : .wrongKind
        }
        return .refused
    }
}

@Suite(NativeTestWatchdog()) struct DeepBoundaryTests {
    static let cases: [(String, Int)] = [
        ("toolProvider", 2_000), ("toolProvider", 50_000),
        ("fieldReader", 600), ("fieldReader", 50_000),
        ("hostFunction", 600), ("hostFunction", 50_000),
    ] + ["set", "setField", "write", "enter", "showPersisted", "buildMessage", "actionMessageFormState",
         "actionMessageContext", "systemPrompt", "cloudConfigBlock", "toolInputSchema", "toolOutputSchema"]
        .flatMap { [($0, 600), ($0, 50_000)] }

    /// Each boundary refuses a value deeper than `parse` allows with the
    /// error it already reports for over-deep data, the host sees it, and
    /// nothing crashes.
    @Test(arguments: cases)
    func aValueDeeperThanParseAllowsIsRefusedAtTheBoundary(_ boundary: String, depth: Int) async {
        await #expect(processExitsWith: .success, "\(boundary) at \(depth) levels") { [boundary, depth] in
            let outcome = try await Boundary.run(boundary, depth: depth)
            exit(outcome.rawValue)
        }
    }
}

// #346 round 3. The store nests a value `set` or `write` gives it under its
// state variable's name, so the depth that matters is the stored one: a
// refused write leaves the session's store as it was, byte for byte, and a
// later write of another variable still works. (A form field is admitted by
// the core's own evaluation limit, about 255 levels, without changing the
// store, so it never reaches this depth.) A step, an element or a marker an app edits is
// app-built too: each place that takes one refuses it past the limit, and
// nothing the library keeps is freed level by level.

private func deepProps(_ depth: Int) -> PropValue {
    var value = PropValue.scalar(.number(1))
    for _ in 0..<depth { value = .list([value]) }
    return value
}

/// App values kept until the child exits: releasing them is the app's job.
private let keptValues = Mutex<[any Sendable]>([])
private func keep(_ value: any Sendable) { keptValues.withLock { $0.append(value) } }

/// Where a task leaves the value it built. The task holds it only weakly.
private final class Handoff<Value: Sendable>: @unchecked Sendable {
    var value: Value?
}

/// `make()`, built on the cooperative pool. A task keeps a copy of its
/// result until the task itself is freed, which may be after everyone else
/// let the value go, and that copy is then freed level by level. So the
/// task returns nothing: it leaves the value in a handoff it holds weakly,
/// and once it has finished the handoff, held only here, is the value's
/// one holder.
private func builtOffMain<Value: Sendable>(_ make: @escaping @Sendable () -> Value) async -> Value {
    var handoff = Handoff<Value>()
    await Task.detached { [weak handoff] in handoff?.value = make() }.value
    precondition(isKnownUniquelyReferenced(&handoff), "the building task still holds the handoff")
    return handoff.value.take()!
}

private enum StoreBoundary {
    /// `name` at `depth`: `refuse` expects a refusal that leaves the session
    /// unchanged and writable; otherwise the value is taken and reads back.
    @MainActor static func run(_ name: String, depth: Int, refuse: Bool) async throws -> Outcome {
        let deep = deepArrays(depth)
        keep(deep)
        let live: LiveProgram
        let write: () throws -> Void
        let read: () -> JSONValue?
        let after: () throws -> Void
        switch name {
        case "set":
            live = try await liveProgram("$v = 0\n$w = 0\nroot = TextContent(\"v \" + $v)")
            write = { try live.set("$v", to: deep) }
            read = { live.value(of: "$v") }
            after = { try live.set("$w", to: .number(2)) }
        case "write":
            live = try await liveProgram("$v = 0\n$w = 0\nroot = Input(\"x\", $v)", bindings: [("Input", "value")])
            guard case let .binding(marker)? = live.root?.props.first(where: { $0.name == "value" })?.value else { return .setup }
            write = { try live.write(marker, deep) }
            read = { live.value(of: "$v") }
            after = { try live.set("$w", to: .number(2)) }
        default:
            return .setup
        }
        if refuse {
            let outcome = await refusal(.invalidJSON, live) { try write() }
            guard outcome == .refused else { return outcome }
        } else {
            do { try write() } catch {
                FileHandle.standardError.write(Data("refused at the limit: \(OpenUIError(error).message)\n".utf8))
                return .notReadBack
            }
            guard read() == deep else { return .notReadBack }
        }
        do { try after() } catch {
            FileHandle.standardError.write(Data("later write: \(OpenUIError(error).kind) \(OpenUIError(error).message)\n".utf8))
            return .wedged
        }
        return .refused
    }
}

private enum EditedBoundary {
    @MainActor static func run(_ name: String, depth: Int) async throws -> Outcome {
        switch name {
        case "showStep": return try await showStep(depth, editingRoot: false)
        case "showStepRoot": return try await showStep(depth, editingRoot: true)
        case "elementView": return try await elementView(depth)
        case "nativeView": return try await nativeView(depth)
        case "runElement": return try await editedElement(depth, run: true)
        case "enterElement": return try await editedElement(depth, run: false)
        case "writeMarker": return try await writeMarker(depth)
        default: return .setup
        }
    }

    /// An app edits a step's result (its JSON, or its root's props) to a
    /// value built on the cooperative pool, and shows it. Refused: the app
    /// keeps its step and the program still shows. Taken: the app drops its
    /// own copy, so the library holds the last reference, and the next show
    /// replaces the one holding it.
    @MainActor static func showStep(_ depth: Int, editingRoot: Bool) async throws -> Outcome {
        let core = Core()
        let library = try await core.library(schema: deepSchema)
        let live = try LiveProgram(library: library)
        let program = "$v = 0\nroot = TextContent(\"v \" + $v)"
        try live.show(try await core.parseOneShot(program, library: library))
        var step: Step? = try await core.parseOneShot(program, library: library)
        if editingRoot {
            let deep = await builtOffMain { deepProps(depth) }
            guard step?.result.root?.props.isEmpty == false else { return .setup }
            step?.result.root?.props[0].value = deep
        } else {
            step?.result.json = await builtOffMain { deepArrays(depth) }
        }
        guard step != nil else { return .setup }
        let outcome = await refusal(.invalidJSON, live) { try live.show(step!) }
        if outcome == .accepted {
            step = nil
            try live.show(try await core.parseOneShot(program, library: library))
            return .accepted
        }
        keep(step.take()!)
        guard outcome == .refused else { return outcome }
        do { try live.show(try await core.parseOneShot(program, library: library)) } catch { return .wedged }
        return .refused
    }

    /// A parse result's element, its first prop edited to `depth` levels.
    @MainActor static func editedElement(_ typeName: String, props: String, depth: Int) async throws -> Element? {
        let text = #"{"root":{"type":"element","typeName":""# + typeName + #"","props":"# + props
            + #","partial":false,"hasDynamicProps":false},"meta":{}}"#
        guard var element = try ParseResult(json: text, depthLimited: false, sizeLimited: false).root,
              !element.props.isEmpty else { return nil }
        element.props[0].value = await builtOffMain { deepProps(depth) }
        return element
    }

    /// The app hands `ElementView` its only reference to an edited element,
    /// then the view goes: the library holds what it keeps, so the view must
    /// keep nothing that is freed level by level. Nothing between taking the
    /// value from its handoff and handing it to the view can throw.
    @MainActor static func elementView(_ depth: Int) async throws -> Outcome {
        var element = try await editedElement("TextContent", props: #"{"text":"hi"}"#, depth: depth)
        guard element != nil else { return .setup }
        var view: ElementView? = ElementView(element: element.take()!)
        let refused = view?.refusedForDepth == true
        view = nil
        return refused ? .refused : .accepted
    }

    /// `NativeComponents.view` gives nil, its "draw it as a labeled box", for
    /// an element deeper than the limit. The app keeps the element.
    @MainActor static func nativeView(_ depth: Int) async throws -> Outcome {
        guard let element = try await editedElement("Stack", props: #"{"children":[]}"#, depth: depth) else { return .setup }
        keep(element)
        return NativeComponents.view(for: element, path: "/") == nil ? .refused : .accepted
    }

    /// An element of the tree, its props edited deep after a redraw: a click
    /// or a write from it is refused with the store's kind, not compared
    /// level by level against the tree.
    @MainActor static func editedElement(_ depth: Int, run: Bool) async throws -> Outcome {
        let live = try await liveProgram("$v = 0\nroot = Form(\"f\", [Input(\"x\", null)], Buttons([Button(\"Send \" + $v)]))")
        guard var element = first(run ? "Button" : "Input", in: live), !element.props.isEmpty else { return .setup }
        element.props[0].value = await builtOffMain { deepProps(depth) }
        keep(element)
        try live.set("$v", to: .number(1))
        guard !live.isCurrent(element) else { return .setup }
        return await refusal(.invalidJSON, live) {
            if run {
                try live.run("action", of: element, message: "Send", form: "f")
            } else {
                try live.enter(.string("a"), into: element, form: "f")
            }
        }
    }

    /// A binding marker an app edits: its JSON is sent to the session, so it
    /// is refused like the value it writes.
    @MainActor static func writeMarker(_ depth: Int) async throws -> Outcome {
        let live = try await liveProgram("$v = 0\nroot = Input(\"x\", $v)", bindings: [("Input", "value")])
        guard case var .binding(marker)? = live.root?.props.first(where: { $0.name == "value" })?.value else { return .setup }
        marker.json = deepArrays(depth)
        keep(marker)
        return await refusal(.invalidJSON, live) { try live.write(marker, .number(1)) }
    }
}

@Suite(NativeTestWatchdog()) struct DeepStoredValueTests {
    /// Each write at the depth its stored form, one level under the state
    /// variable's name, reaches the limit, and one level less, which is taken.
    static let cases: [(String, Int, Bool)] = [
        ("set", 511, true), ("set", 510, false),
        ("write", 511, true), ("write", 510, false),
    ]

    /// A refused write leaves the session's store as it was, byte for byte,
    /// and writable; one level less is taken and reads back as written.
    @Test(arguments: cases)
    func aWriteTheStoreWouldNestTooDeeplyLeavesTheSessionAsItWas(_ boundary: String, depth: Int, refuse: Bool) async {
        await #expect(processExitsWith: .success, "\(boundary) at \(depth) levels") { [boundary, depth, refuse] in
            exit(try await StoreBoundary.run(boundary, depth: depth, refuse: refuse).rawValue)
        }
    }
}

@Suite(NativeTestWatchdog()) struct DeepEditedValueTests {
    static let cases: [(String, Int)] = [
        ("showStep", 600), ("showStep", 100_000), ("showStepRoot", 600), ("showStepRoot", 100_000),
        ("elementView", 100_000), ("nativeView", 600), ("nativeView", 100_000),
        ("runElement", 600), ("runElement", 100_000), ("enterElement", 600), ("enterElement", 100_000),
        ("writeMarker", 600), ("writeMarker", 50_000),
    ]

    /// A step, an element or a marker an app edits past the limit is refused
    /// where it enters, with nothing changed, and nothing crashes.
    @Test(arguments: cases)
    func anEditedStepElementOrMarkerDeeperThanParseAllowsIsRefused(_ boundary: String, depth: Int) async {
        await #expect(processExitsWith: .success, "\(boundary) at \(depth) levels") { [boundary, depth] in
            exit(try await EditedBoundary.run(boundary, depth: depth).rawValue)
        }
    }
}
