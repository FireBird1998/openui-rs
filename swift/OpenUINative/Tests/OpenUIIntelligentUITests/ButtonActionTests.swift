@testable import OpenUINative
@testable import OpenUIIntelligentUI
import SwiftTestSupport
import Testing

/// Button, IconButton and Pressable through their shared action seam,
/// `ActionControl`, which is upstream's `useRunAction` and
/// `useIsStreaming()` (lib/controls.ts, lib/Button, lib/IconButton,
/// lib/Pressable).
@MainActor @Suite(NativeTestWatchdog()) struct ButtonActionTests {
    final class Events {
        var all: [HostEvent] = []
    }

    func program(_ source: String, events: Events? = nil) async throws -> LiveProgram {
        NativeTestWatchdog.beginWaiting("Core to load the Intelligent UI library for ButtonActionTests")
        defer { NativeTestWatchdog.finishedWaiting() }
        let live = try LiveProgram(library: try await Core().intelligentUILibrary()) { events?.all.append($0) }
        NativeTestWatchdog.waitingFor("Core to show the ButtonActionTests program")
        try await live.show(response: source, streaming: false)
        #expect(live.errors.map(\.message) == [])
        return live
    }

    /// The element at `/children/<index>` of the root, or deeper with `then`.
    func element(_ live: LiveProgram, _ indices: Int...) throws -> Element {
        var current = try #require(live.root)
        for index in indices {
            current = try #require(current.layoutChildren.dropFirst(index).first?.element)
        }
        return current
    }

    @Test func aClickRunsTheDeclaredStepsInOrderForAllThree() async throws {
        let events = Events()
        let live = try await program("""
        $n = 0
        $m = 0
        $k = 0
        root = Col([Button("Go", Action([@Set($n, 1), @Set($n, $n * 10), @ToAssistant("Done " + $n)])), IconButton("plus", Action([@Set($m, 2), @Set($m, $m + 3)]), "More"), Pressable([Text("Tile")], Action([@Set($k, 5), @Set($k, $k - 1)]))])
        """, events: events)
        #expect(ActionControl(try element(live, 0)).run(in: live, form: nil, validation: nil))
        // In order: 1, then 1 * 10, then the send, whose store snapshot
        // already holds 10. Reversed, $n would end at 1 and the send would
        // carry 0. The message itself was evaluated when it was drawn.
        #expect(live.value(of: "$n") == .number(10))
        #expect(events.all.map(\.type) == ["continue_conversation"])
        #expect(events.all.map(\.humanFriendlyMessage) == ["Done 0"])
        #expect(events.all.first?.formState["$n"] == .number(10))
        #expect(ActionControl(try element(live, 1)).run(in: live, form: nil, validation: nil))
        #expect(live.value(of: "$m") == .number(5))
        #expect(ActionControl(try element(live, 2)).run(in: live, form: nil, validation: nil))
        #expect(live.value(of: "$k") == .number(4))
        #expect(events.all.count == 1)
    }

    @Test func aButtonWithoutAnActionSendsItsLabelAndTheOthersDoNothing() async throws {
        let events = Events()
        let live = try await program("""
        $n = 0
        root = Col([Button("Plan my trip"), IconButton("plus", null, "More"), Pressable([Text("Tile")])])
        """, events: events)
        #expect(ActionControl(try element(live, 0)).run(in: live, form: nil, validation: nil))
        #expect(events.all.map(\.type) == ["continue_conversation"])
        #expect(events.all.map(\.humanFriendlyMessage) == ["Plan my trip"])
        let version = live.version
        #expect(!ActionControl(try element(live, 1)).run(in: live, form: nil, validation: nil))
        #expect(!ActionControl(try element(live, 2)).run(in: live, form: nil, validation: nil))
        #expect(events.all.count == 1)
        #expect(live.version == version)
        #expect(live.failure == nil)
    }

    @Test func messagesFollowUpstream() async throws {
        let live = try await program("""
        root = Col([Button("Send"), IconButton("plus", null, "More"), IconButton("plus"), IconButton("plus", null, ""), Pressable([Row([Icon("check", "sm"), Text("**Two** eggs", "sm")]), Caption("  and\\n  milk ")]), Pressable([Text("\(String(repeating: "a", count: 130))")])])
        """)
        #expect(ActionControl(try element(live, 0)).message == "Send")
        // aria-label and message: label || icon.
        #expect(ActionControl(try element(live, 1)).message == "More")
        #expect(ActionControl(try element(live, 2)).message == "plus")
        #expect(ActionControl(try element(live, 3)).message == "plus")
        // A tile's rendered text, whitespace collapsed, up to 120 characters.
        #expect(ActionControl(try element(live, 4)).message == "Two eggs and milk")
        #expect(ActionControl(try element(live, 5)).message == String(repeating: "a", count: 120))
    }

    @Test func allThreeAreDisabledWhileTheResponseIsBlockedAndRunNothing() async throws {
        let events = Events()
        let live = try await program("""
        $n = 0
        root = Col([Button("Go", @Set($n, 1)), IconButton("plus", @Set($n, 2)), Pressable([Text("Tile")], @Set($n, 3)), Button("Ask")])
        """, events: events)
        let controls = try (0..<4).map { ActionControl(try element(live, $0)) }
        live.isStreaming = true
        let version = live.version
        for control in controls {
            #expect(!control.isEnabled(in: live))
            #expect(!control.run(in: live, form: nil, validation: nil))
        }
        #expect(live.value(of: "$n") == .number(0))
        #expect(live.version == version)
        #expect(events.all.isEmpty)
        live.isStreaming = false
        for control in controls { #expect(control.isEnabled(in: live)) }
        #expect(controls[2].run(in: live, form: nil, validation: nil))
        #expect(live.value(of: "$n") == .number(3))
    }

    @Test func allThreeAreDisabledInAnInvalidSettledBundle() async throws {
        let events = Events()
        let source = """
        $n = 0
        root = Col([Button("Go", @Set($n, 1)), IconButton("plus", @Set($n, 2)), Pressable([Text("Tile")], @Set($n, 3)), Button("Ask")])
        """
        let live = try await program(source, events: events)
        let bundle = "]]>openui:content?library=bench\n" + source + "\n]]>openui:scripts {\"count\":1}\n["
        try await live.show(response: bundle, streaming: false)
        #expect(live.isBlocked && !live.isStreaming)
        let version = live.version
        for index in 0..<4 {
            let control = ActionControl(try element(live, index))
            #expect(!control.isEnabled(in: live))
            #expect(!control.run(in: live, form: nil, validation: nil))
        }
        #expect(live.value(of: "$n") == .number(0))
        #expect(live.version == version)
        #expect(events.all.isEmpty)
    }

    @Test func withoutALiveProgramNothingIsEnabled() async throws {
        let live = try await program(#"root = Col([Button("Go")])"#)
        let control = ActionControl(try element(live, 0))
        #expect(!control.isEnabled(in: nil))
        #expect(!control.run(in: nil, form: nil, validation: nil))
    }

    @Test func theDisabledPropDisablesOnlyAButton() async throws {
        let live = try await program("""
        $n = 0
        root = Col([Button("Go", @Set($n, 1), null, null, null, null, true), Button("Go", @Set($n, 2), null, null, null, null, false)])
        """)
        let off = ActionControl(try element(live, 0))
        #expect(!off.isEnabled(in: live))
        #expect(!off.run(in: live, form: nil, validation: nil))
        #expect(live.value(of: "$n") == .number(0))
        #expect(ActionControl(try element(live, 1)).run(in: live, form: nil, validation: nil))
        #expect(live.value(of: "$n") == .number(2))
    }

    @Test func aStaleElementRunsNothingAndSaysWhy() async throws {
        let live = try await program("""
        $n = 0
        root = Col([Button("Add " + $n, @Set($n, $n + 1)), IconButton("plus"), Pressable([Text("Tile")])])
        """)
        let drawn = ActionControl(try element(live, 0))
        try live.set("$n", to: .number(5))
        #expect(!drawn.run(in: live, form: nil, validation: nil))
        #expect(live.value(of: "$n") == .number(5))
        let failure = try #require(live.failure)
        // A refused click changes no state, not even the last failure.
        #expect(!ActionControl(try element(live, 1)).run(in: live, form: nil, validation: nil))
        #expect(!ActionControl(try element(live, 2)).run(in: live, form: nil, validation: nil))
        #expect(live.failure == failure)
    }

    @Test func inAFormASendChecksTheFieldsFirstAndASetDoesNot() async throws {
        let events = Events()
        let live = try await program("""
        $count = 0
        root = Col([Form([Input("", "Email", "text", null, {required: true, email: true}), TextArea("", "Notes", null, null, {minLength: 3}), Button("Send", @ToAssistant("Send it")), Button("Ask"), IconButton("plus", @Set($count, $count + 1)), Pressable([Text("Tile")], @Set($count, $count + 10))])])
        """, events: events)
        let form = try element(live, 0)
        let formName = IntelligentFormScope.name(form)
        let validation = FormValidation()
        let send = ActionControl(try element(live, 0, 2))
        let ask = ActionControl(try element(live, 0, 3))
        #expect(!send.run(in: live, form: formName, validation: validation))
        #expect(validation.errors["Email"] == "This field is required")
        // An empty optional field passes minLength, as upstream's rules do.
        #expect(validation.errors["Notes"] == nil)
        #expect(!ask.run(in: live, form: formName, validation: validation))
        #expect(events.all.isEmpty)

        // @Set-only plans skip validation.
        #expect(ActionControl(try element(live, 0, 4)).run(in: live, form: formName, validation: validation))
        #expect(ActionControl(try element(live, 0, 5)).run(in: live, form: formName, validation: validation))
        #expect(live.value(of: "$count") == .number(11))
        #expect(events.all.isEmpty)

        let email = TextInput(try element(live, 0, 0), path: try #require(try element(live, 0, 0).path))
        #expect(email.edit("ada@example.com", in: live, form: formName, validation: validation))
        let notes = TextInput(try element(live, 0, 1), path: try #require(try element(live, 0, 1).path))
        #expect(notes.edit("ab", in: live, form: formName, validation: validation))
        #expect(!send.run(in: live, form: formName, validation: validation))
        #expect(validation.errors["Email"] == nil)
        #expect(validation.errors["Notes"] == "Must be at least 3 characters")
        #expect(notes.edit("abc", in: live, form: formName, validation: validation))
        #expect(send.run(in: live, form: formName, validation: validation))
        #expect(validation.errors.isEmpty)
        #expect(events.all.map(\.humanFriendlyMessage) == ["Send it"])
        #expect(events.all.first?.formName == formName)
    }

    @Test func aNestedFormsFieldsAreNotCheckedByTheOuterFormsSend() async throws {
        let events = Events()
        let live = try await program("""
        root = Col([Form([Form([Input("", "Inner", "text", null, {required: true})]), Input("x", "Outer", "text", null, {required: true}), Button("Send", @ToAssistant("Go"))])])
        """, events: events)
        let form = try element(live, 0)
        let validation = FormValidation()
        #expect(ActionControl(try element(live, 0, 2)).run(in: live, form: IntelligentFormScope.name(form), validation: validation))
        #expect(validation.errors.isEmpty)
        #expect(events.all.count == 1)
    }

    /// Upstream mounts a Popover's content only while it is open
    /// (components/Popover/Popover.tsx `{open && ...}`), so only then do its
    /// fields register with the form and stop a send.
    @Test func aFieldInAClosedPopoverDoesNotStopASendAndAnOpenOneDoes() async throws {
        let events = Events()
        let live = try await program("""
        root = Col([Form([Popover("i", [Input("", "Email", "text", null, {required: true})]), Button("Send", @ToAssistant("Go"))])])
        """, events: events)
        let form = try element(live, 0)
        let formName = IntelligentFormScope.name(form)
        let popover = try element(live, 0, 0)
        #expect(popover.typeName == "Popover")
        let send = ActionControl(try element(live, 0, 1))
        let validation = FormValidation()

        #expect(send.run(in: live, form: formName, validation: validation))
        #expect(validation.errors.isEmpty)
        #expect(events.all.map(\.humanFriendlyMessage) == ["Go"])

        validation.openPopovers.insert(try #require(popover.path))
        #expect(!send.run(in: live, form: formName, validation: validation))
        #expect(validation.errors["Email"] == "This field is required")
        #expect(events.all.count == 1)

        validation.openPopovers.removeAll()
        #expect(send.run(in: live, form: formName, validation: validation))
        #expect(events.all.count == 2)
    }

    /// A field in a Popover's trigger is never mounted upstream: lib/Popover's
    /// `plainTrigger` draws it as its label.
    @Test func aFieldInAPopoverTriggerNeverStopsASend() async throws {
        let events = Events()
        let live = try await program("""
        root = Col([Form([Popover([Input("", "Email", "text", null, {required: true})], "Details"), Button("Send", @ToAssistant("Go"))])])
        """, events: events)
        let form = try element(live, 0)
        let validation = FormValidation()
        validation.openPopovers.insert(try #require(try element(live, 0, 0).path))
        #expect(ActionControl(try element(live, 0, 1)).run(in: live, form: IntelligentFormScope.name(form), validation: validation))
        #expect(validation.errors.isEmpty)
        #expect(events.all.count == 1)
    }

    /// A stale click is refused before the form is checked: no field errors,
    /// and the same "changed since this was drawn" failure as any stale click.
    @Test func aStaleClickInAFormIsRefusedWithoutFieldErrors() async throws {
        let events = Events()
        let live = try await program("""
        $n = 0
        root = Col([Form([Input("", "Email", "text", null, {required: true}), Button("Send " + $n, @ToAssistant("Go"))])])
        """, events: events)
        let formName = IntelligentFormScope.name(try element(live, 0))
        let drawn = ActionControl(try element(live, 0, 1))
        try live.set("$n", to: .number(1))
        let validation = FormValidation()
        #expect(!drawn.run(in: live, form: formName, validation: validation))
        #expect(validation.errors.isEmpty)
        #expect(live.failure?.contains("changed since this was drawn") == true)
        #expect(events.all.isEmpty)
        // The redrawn button still checks the field.
        #expect(!ActionControl(try element(live, 0, 1)).run(in: live, form: formName, validation: validation))
        #expect(validation.errors["Email"] == "This field is required")
    }

    @Test func sendsMatchesUpstream() {
        func step(_ type: String, _ refType: String? = nil) -> JSONValue {
            .object([(key: "type", value: .string(type))] + (refType.map { [(key: "refType", value: .string($0))] } ?? []))
        }
        func plan(_ steps: [JSONValue]) -> PropValue { .plan(ActionPlan(steps: steps)) }
        #expect(ActionControl.sends(nil))
        #expect(ActionControl.sends(.record([])))
        #expect(!ActionControl.sends(plan([])))
        #expect(!ActionControl.sends(plan([step("set")])))
        #expect(ActionControl.sends(plan([step("set"), step("continue_conversation")])))
        #expect(ActionControl.sends(plan([step("custom_action")])))
        #expect(ActionControl.sends(plan([step("run", "mutation")])))
        #expect(!ActionControl.sends(plan([step("run", "query")])))
    }
}
