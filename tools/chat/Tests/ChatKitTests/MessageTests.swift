import Foundation
import Testing
@testable import ChatKit

/// The app's port of lang-core's message protocol and react-ui's action
/// message, against the corpus's goldens (written by upstream's code).
@Suite struct TheMessageProtocol {
    /// conformance/golden/action-messages.json: every case's stored user turn.
    @Test func actionMessagesMatchReactUIs() throws {
        let golden = try JSONValue.parse(conformance("golden/action-messages.json"))
        guard case let .object(cases) = golden else { Issue.record("no cases"); return }
        #expect(cases.count == 7)
        for (name, event) in cases {
            let label = try #require(event["humanFriendlyMessage"]?.string)
            // `params.context` present (even null) is a context; absent is none.
            let context: JSONValue? = if case let .object(params)? = event["params"],
                                         let entry = params.first(where: { $0.key == "context" }) {
                entry.value
            } else {
                nil
            }
            let built = OpenUIMessage.actionUserMessage(label: label, formState: event["formState"], context: context)
            let expected = try #require(event["message"]?.string)
            #expect(Array(built.utf8) == Array(expected.utf8), "\(name)")
        }
    }

    /// conformance/messages.json and golden/messages.json: reading each
    /// stored text, whole and cut after every character while streaming.
    /// Cases whose text leaves ASCII are skipped: the goldens cut by UTF-16
    /// unit and spell lone surrogates, which a Swift string cannot hold.
    /// Where a golden records a JavaScript object quirk (integer-like keys
    /// first, `__proto__`) or a JSON.parse edge (duplicates, `01`, control
    /// characters, overflow, -0) that `JSONValue` reads otherwise, only that
    /// part is not compared.
    @Test func readingMatchesLangCore() throws {
        let inputs = try JSONValue.parse(conformance("messages.json")).array ?? []
        let golden = try JSONValue.parse(conformance("golden/messages.json"))
        var checked = 0
        for input in inputs {
            let name = try #require(input["name"]?.string)
            guard let text = golden[name]?["text"]?.string ?? input["raw"]?.string,
                  text.unicodeScalars.allSatisfy(\.isASCII),
                  let read = golden[name]?["read"] ?? golden[name] else { continue }
            if let complete = read["complete"]?.string {
                try expect(OpenUIMessage.parse(text), equals: complete, "\(name) complete")
            }
            for (cut, expected) in (read["cuts"]?.array ?? []).enumerated() {
                guard let expected = expected.string else { continue }
                let prefix = String(text.utf8.prefix(cut))!
                try expect(OpenUIMessage.parse(prefix, streaming: true), equals: expected, "\(name) cut \(cut)")
            }
            checked += 1
        }
        #expect(checked >= 25, "checked \(checked) cases")
    }

    private static let attributeQuirks: Set = ["empty-and-duplicate-attributes", "writer-own-prototype-attribute"]
    private static let contextQuirks: Set = ["json-own-order-and-duplicates", "json-leading-zero", "json-invalid-string",
                                             "json-number-rounding", "json-infinity"]

    private func expect(_ parsed: ParsedMessage, equals json: String, _ label: String) throws {
        let name = String(label.split(separator: " ").first ?? "")
        let expected = try JSONValue.parse(json)
        #expect(parsed.content == expected["content"]?.string, "\(label) content")
        #expect(parsed.end == expected["end"]?.bool, "\(label) end")
        let attributes: [(key: String, value: JSONValue)] = if case let .object(a)? = expected["attributes"] { a } else { [] }
        if !Self.attributeQuirks.contains(name) {
            #expect(parsed.attributes.map(\.key) == attributes.map(\.key), "\(label) attribute names")
            #expect(parsed.attributes.map(\.value) == attributes.map { $0.value.string ?? "" }, "\(label) attribute values")
        }
        if !Self.contextQuirks.contains(name) {
            #expect(parsed.context == expected["context"], "\(label) context")
        }
    }

    @Test func buildingWritesMarkersAttributesAndContext() {
        let built = OpenUIMessage.build(content: "root = Col([])", context: .array([.number(1)]),
                                        attributes: [("library", "@acme/ui 1.0!")], end: true)
        #expect(built == "]]>openui:content?library=%40acme%2Fui+1.0%21\nroot = Col([])\n]]>openui:context\n[1]\n]]>openui:end")
        let parsed = OpenUIMessage.parse(built)
        #expect(parsed.content == "root = Col([])")
        #expect(parsed.attributes.map(\.value) == ["@acme/ui 1.0!"])
        #expect(parsed.context == .array([.number(1)]))
        #expect(parsed.end)
    }
}
