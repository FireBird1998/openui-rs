// #281: numbers as upstream writes them. A rule's message spells its bound
// as JavaScript's `String(n)` does, in the core's number text, pinned against
// upstream's own messages (conformance/golden/validation-messages.json,
// written by reference/validation-messages.ts). A NaN or infinite number is
// written `null` wherever OpenUINative writes JSON, as `JSON.stringify`
// writes it (the JSON boundary rule ruled for #259).
import Foundation
@testable import OpenUINative
import Testing

private func repositoryRoot() -> URL {
    var directory = URL(fileURLWithPath: #filePath)
    for _ in 0..<5 { directory.deleteLastPathComponent() }
    return directory
}

/// One recorded upstream message: the rule, its bound as float64 bits, the
/// value checked, and what upstream said (nil when the value keeps the rule).
private struct RecordedMessage {
    var rule: String
    var bound: Double
    var text: String
    var value: JSONValue
    var message: String?
}

private func recordedMessages() throws -> [RecordedMessage] {
    let url = repositoryRoot().appendingPathComponent("conformance/golden/validation-messages.json")
    let cases = try #require(try JSONValue.parse(String(contentsOf: url, encoding: .utf8)).array)
    return try cases.map { entry in
        let bits = try #require(entry["bound"]?.string.flatMap { UInt64($0, radix: 16) })
        return RecordedMessage(rule: try #require(entry["rule"]?.string), bound: Double(bitPattern: bits),
                               text: try #require(entry["text"]?.string), value: try #require(entry["value"]),
                               message: entry["message"]?.string)
    }
}

@Suite struct RuleMessageNumbers {
    /// Every recorded bound, for all four rules that print one: today's
    /// "1e-07" and "1e+16" fail here.
    @Test func eachRuleMessageSpellsItsBoundAsUpstreamDoes() throws {
        let recorded = try recordedMessages()
        #expect(recorded.count == 120)
        var mismatches: [String] = []
        for entry in recorded {
            let got = Validation.check(entry.value, [ValidationRule(type: entry.rule, arg: .number(entry.bound))])
            if got != entry.message {
                mismatches.append("\(entry.rule) \(entry.text): want \(entry.message ?? "nil"), got \(got ?? "nil")")
            }
        }
        #expect(mismatches.isEmpty, "\(mismatches.joined(separator: "\n"))")
    }

    /// The issue's four bounds, for min and max, are among the recorded ones,
    /// with the text upstream gives them.
    @Test func theIssuesBoundsAreRecorded() throws {
        let recorded = try recordedMessages()
        for (rule, words) in [("min", "Must be at least"), ("max", "Must be no more than")] {
            for (bound, text) in [(1e-7, "1e-7"), (1e15, "1000000000000000"), (1e16, "10000000000000000"), (1e21, "1e+21")] {
                let entry = try #require(recorded.first { $0.rule == rule && $0.bound.bitPattern == bound.bitPattern })
                #expect(entry.message == "\(words) \(text)")
            }
        }
    }

    /// The same text through a parsed program and a form's check.
    @MainActor @Test func aParsedBoundIsSpelledAsUpstreamDoes() async throws {
        for (rules, value, message) in [
            ("{min: 10000000000000000}", JSONValue.number(0), "Must be at least 10000000000000000"),
            ("{max: 0.0000001}", .number(1), "Must be no more than 1e-7"),
            ("{maxLength: 0.0000001}", .string("ab"), "Must be no more than 1e-7 characters"),
        ] {
            let program = try await live("root = Input(\"x\", \"\", \(rules))")
            let prop = try #require(program.root?.props.first { $0.name == "rules" }?.value)
            let validation = FormValidation()
            validation.validate("x", value: value, rules: Validation.rules(prop))
            #expect(validation.errors["x"] == message)
        }
    }
}

private let nonFinite: [Double] = [.nan, .infinity, -.infinity]

@Suite struct NonFiniteJSON {
    @Test func compactWritesEachNonFiniteNumberAsNull() {
        for n in nonFinite {
            #expect(JSONValue.number(n).compact == "null")
            #expect(JSONValue.number(n).compact(byteLimit: 4) == "null")
            #expect(JSONValue.array([.number(n), .number(1)]).compact == "[null,1]")
            #expect(JSONValue.object([("a", .number(n))]).compact == #"{"a":null}"#)
        }
    }

    /// Upstream's own text (`buildMessage` in reference/lang-core/src/message.ts):
    /// a bare non-finite context is the line `null`, not omitted as JSON null is.
    @Test func aMessageContextWritesNonFiniteNumbersAsUpstreamDoes() async throws {
        let core = Core()
        for n in nonFinite {
            #expect(try await core.buildMessage(content: "a", context: .number(n)) == "]]>openui:content\na\n]]>openui:context\nnull")
        }
        let nested = JSONValue.array(nonFinite.map(JSONValue.number) + [.number(1e16), .number(1e-7)])
        #expect(try await core.buildMessage(content: "a", context: nested)
            == "]]>openui:content\na\n]]>openui:context\n[null,null,null,10000000000000000,1e-7]")
        #expect(try await core.buildMessage(content: "a", context: .object([("a", .number(.nan)), ("b", .array([.number(-.infinity)]))]))
            == "]]>openui:content\na\n]]>openui:context\n{\"a\":null,\"b\":[null]}")
        // JSON null and no context still write no context line.
        #expect(try await core.buildMessage(content: "a", context: .null) == "]]>openui:content\na")
    }

    @Test func anActionUserMessageWritesNonFiniteNumbersAsNull() async throws {
        let core = Core()
        for n in nonFinite {
            let built = try await core.buildActionUserMessage(label: "go", formState: .object([("x", .number(n))]), context: .number(n))
            #expect(built == "]]>openui:content\ngo\n]]>openui:context\n[\"User clicked: go\",{\"x\":null},null]")
        }
    }

    /// A typed prompt call with a non-finite number gives the prompt the
    /// same call with JSON null gives, where today it is refused.
    @Test func aPromptSpecWritesNonFiniteNumbersAsNull() async throws {
        let core = Core()
        let url = repositoryRoot().appendingPathComponent("conformance/prompts/react-ui-schema.json")
        let library = try #require(try JSONValue.parse(String(contentsOf: url, encoding: .utf8))["library"])
        guard case let .object(fields) = library else { Issue.record("library is not an object"); return }
        func schema(_ n: JSONValue) -> JSONValue { .object([("type", .string("number")), ("maximum", n)]) }
        func withExtra(_ n: JSONValue) -> JSONValue { .object(fields + [("x", n)]) }
        let want = try await core.systemPrompt(library: library,
            options: PromptOptions(tools: [.spec(ToolSpec(name: "t", inputSchema: schema(.null)))]))
        let cloudWant = try await core.cloudConfigBlock(library: withExtra(.null))
        for n in nonFinite {
            let got = try await core.systemPrompt(library: library,
                options: PromptOptions(tools: [.spec(ToolSpec(name: "t", inputSchema: schema(.number(n))))]))
            #expect(got == want)
            #expect(try await core.cloudConfigBlock(library: withExtra(.number(n))) == cloudWant)
        }
    }
}

@Suite @MainActor struct NonFiniteLiveWrites {
    static let program = """
    $v = 1
    $total = 1
    root = Stack([TextContent("v: " + $v), Input("amount", $total)])
    """

    @Test func setStoresNull() async throws {
        for n in nonFinite {
            let live = try await live(Self.program)
            try live.set("$v", to: .number(n))
            #expect(live.value(of: "$v") == .null)
            let null = try await OpenUINativeTests.live(Self.program)
            try null.set("$v", to: .null)
            #expect(texts(drawing: live) == texts(drawing: null))
            try live.set("$v", to: .array([.number(n)]))
            #expect(live.value(of: "$v") == .array([.null]))
        }
    }

    @Test func aBindingWriteStoresNull() async throws {
        for n in nonFinite {
            let live = try await live(Self.program)
            guard case let .list(children)? = live.root?.props.first(where: { $0.name == "children" })?.value,
                  children.count == 2, case let .element(input) = children[1],
                  case let .binding(marker)? = input.props.first(where: { $0.name == "value" })?.value
            else { Issue.record("no binding marker"); return }
            try live.write(marker, .number(n))
            // As the same write of JSON null leaves it.
            let null = try await OpenUINativeTests.live(Self.program)
            guard case let .list(nullChildren)? = null.root?.props.first(where: { $0.name == "children" })?.value,
                  nullChildren.count == 2, case let .element(nullInput) = nullChildren[1],
                  case let .binding(nullMarker)? = nullInput.props.first(where: { $0.name == "value" })?.value
            else { Issue.record("no binding marker"); return }
            try null.write(nullMarker, .null)
            #expect(live.value(of: "$total") == null.value(of: "$total"))
            #expect(live.value(of: "$total") != .number(1))
        }
    }

    @Test func aFormFieldStoresNull() async throws {
        for n in nonFinite {
            let live = try await live(Self.program)
            try live.setField(form: nil, name: "x", to: .array([.number(n), .number(2)]))
            #expect(live.field(form: nil, name: "x") == .array([.null, .number(2)]))
        }
    }

    @Test func aPersistedValueIsNull() async throws {
        let core = Core()
        let library = try await core.library(schema: liveSchema)
        let step = try await core.parseOneShot(Self.program, library: library)
        for n in nonFinite {
            let live = try LiveProgram(library: library)
            try live.show(step, persisted: .object([("$v", .number(n))]))
            #expect(live.value(of: "$v") == .null)
        }
    }

    @Test func aFunctionResultIsNull() async throws {
        let box = defineComponent(name: "Box", description: "", props: [.init("value", .any)])
        let bare = defineFunction(name: "Bare", description: "", params: [.init("i", .number)]) { args in
            .number(nonFinite[Int(args["i"]?.number ?? 0)])
        }
        let nested = defineFunction(name: "Nested", description: "", params: []) { _ in
            .object([("all", .array(nonFinite.map(JSONValue.number)))])
        }
        let library = try await Core().createLibrary(components: [box], functions: [bare, nested])
        let live = try LiveProgram(library: library)
        for i in nonFinite.indices {
            try await live.show(response: "root = Box(@Bare(\(i)))", streaming: false)
            #expect(live.rootJSON?["props"]?["value"] == .null)
            #expect(live.errors.isEmpty)
        }
        try await live.show(response: "root = Box(@Nested())", streaming: false)
        #expect(live.rootJSON?["props"]?["value"] == .object([("all", .array([.null, .null, .null]))]))
        #expect(live.errors.isEmpty)
    }

    @Test func aToolResultIsNull() async throws {
        let core = Core()
        let library = try await core.library(schema: liveSchema)
        let live = try LiveProgram(library: library)
        try live.attachToolProvider { _, _ in .array(nonFinite.map(JSONValue.number) + [.number(1)]) }
        try await live.show(response: "q = Query(\"t\", {}, \"waiting\")\nroot = TextContent(\"q\")", streaming: false)
        // A bounded wait for the provider's answer to settle the query.
        var polls = 0
        while live.queries.values["q"] == .string("waiting") || live.queries.values["q"] == nil || !live.queries.loading.isEmpty {
            polls += 1
            guard polls <= 2_000 else { Issue.record("the query never settled"); return }
            try await Task.sleep(for: .milliseconds(5))
        }
        #expect(live.queries.values["q"] == .array([.null, .null, .null, .number(1)]))
        #expect(live.queries.errors.isEmpty)
    }
}
