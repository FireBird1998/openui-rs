import Foundation
@testable import GalleryKit
import OpenUINative
import SwiftTestSupport
import SwiftUI
import Testing

@Suite(NativeTestWatchdog()) @MainActor struct CoreExamples {
    private static let library = Task { try await GalleryLibrary.core.makeLibrary(using: Core()) }

    @Test func everyComponentTheCoreLibraryDrawsHasAnExample() throws {
        let examples = try GalleryExample.bundled(for: .core)
        let covered = Set(examples.map(\.component))
        let missing = NativeComponents.names.subtracting(covered).sorted()
        #expect(!NativeComponents.names.isEmpty)
        #expect(missing == [], "Add Examples/Core/<Component>-1.oui for each of these")
        #expect(covered.subtracting(NativeComponents.names).isEmpty)
        for (component, examples) in Dictionary(grouping: examples, by: \.component) {
            #expect(examples.map(\.number) == Array(1...examples.count), "\(component)'s examples are not numbered from 1")
        }
    }

    @Test func theBundledSchemaMatchesThePinnedReactUISchema() throws {
        var repository = URL(fileURLWithPath: #filePath)
        for _ in 0..<5 { repository.deleteLastPathComponent() }
        let expected = try Data(contentsOf: repository.appending(path: "conformance/imported/schemas/react-ui.json"))
        #expect(Data(try GalleryLibrary.coreSchema().utf8) == expected)
    }

    @Test(arguments: [
        ("Card", "variant", ["card", "sunk", "clear"], "card"),
        ("Callout", "variant", ["info", "warning", "error", "success", "neutral"], ""),
        ("TextCallout", "variant", ["info", "warning", "danger", "success", "neutral"], ""),
        ("Tag", "size", ["sm", "md", "lg"], "md"),
    ])
    func eachLookHasItsOwnExample(_ component: String, _ prop: String, _ expected: [String], _ defaultValue: String)
        async throws {
        let examples = try GalleryExample.bundled(for: .core).filter { $0.component == component }
        let live = try LiveProgram(library: await Self.library.value)
        var looks = Set<String>()
        for example in examples {
            try await live.show(response: example.program, streaming: false)
            if let root = live.root, root.typeName == component {
                looks.insert(stringProp(prop, in: root) ?? defaultValue)
            }
        }
        #expect(Set(expected).isSubset(of: looks))
    }

    @Test func stackExamplesIncludeAMixedRowAndTwoToOneOverflow() async throws {
        let examples = try GalleryExample.bundled(for: .core)
        let mixed = try #require(examples.first { $0.id == "Stack-1" })
        let overflow = try #require(examples.first { $0.id == "Stack-2" })
        let live = try LiveProgram(library: await Self.library.value)

        try await live.show(response: mixed.program, streaming: false)
        let mixedItems = try rowItems(live.root)
        #expect(mixedItems.map(\.typeName) == ["Card", "Tag", "Callout", "Stack"])

        try await live.show(response: overflow.program, streaming: false)
        let overflowItems = try rowItems(live.root)
        #expect(overflowItems.map(\.typeName) == ["TextContent", "TextContent"])
        let first = try #require(stringProp("text", in: overflowItems.first))
        let second = try #require(stringProp("text", in: overflowItems.dropFirst().first))
        #expect(!second.isEmpty)
        #expect(first == "\(second) \(second)")
    }

    private func rowItems(_ root: Element?) throws -> [Element] {
        let row = try #require(root)
        #expect(row.typeName == "Stack")
        #expect(stringProp("direction", in: row) == "row")
        let children = try #require(row.props.first { $0.name == "children" }?.value)
        guard case let .list(items) = children else {
            Issue.record("A Stack row should have a list of children")
            return []
        }
        return items.compactMap { if case let .element(element) = $0 { element } else { nil } }
    }

    private func stringProp(_ name: String, in element: Element?) -> String? {
        guard case let .scalar(.string(text))? = element?.props.first(where: { $0.name == name })?.value else {
            return nil
        }
        return text
    }

    @Test(arguments: try GalleryExample.bundled(for: .core))
    func parsesAndDrawsTheNamedComponentInLightAndDark(_ example: GalleryExample) async throws {
        let live = try LiveProgram(library: await Self.library.value)
        NativeTestWatchdog.waitingFor("Core to show \(example.id)")
        let step = try await live.show(response: example.program, streaming: false)
        #expect(step.result.meta.errors.map(\.message) == [])
        #expect(step.result.meta.unresolved == [])
        #expect(step.result.meta.incomplete == false)
        #expect(live.errors.map(\.message) == [])
        #expect(componentTypes(in: live.root).contains(example.component))

        for scheme in [ColorScheme.light, .dark] {
            let record = DrawingRecord()
            NativeTestWatchdog.waitingFor("SwiftUI to draw \(example.id) off-screen in \(scheme)")
            let image = record.render(ElementView(live: live).environment(\.colorScheme, scheme))
            #expect((image?.size.width ?? 0) > 0 && (image?.size.height ?? 0) > 0)
            #expect(record.drawn.contains { $0.component == example.component })
            #expect(record.fallback == [])
            #expect(record.placeholders == [])
        }
    }

    @Test(arguments: try GalleryExample.bundled(for: .core))
    func replaysCoreExamplesAsAStream(_ example: GalleryExample) async throws {
        let live = try LiveProgram(library: await Self.library.value)
        var shown = ""
        NativeTestWatchdog.waitingFor("Core to stream \(example.id)")
        for chunk in GalleryReplay.chunks(of: example.program) {
            shown += chunk
            try await live.show(response: shown, streaming: true)
        }
        #expect(shown == example.program)
        try await live.show(response: shown, streaming: false)
        #expect(componentTypes(in: live.root).contains(example.component))
        #expect(live.errors.map(\.message) == [])
    }
}
