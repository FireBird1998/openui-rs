// #281's deep-value question, answered by #346: a state value deeper than
// `JSONValue.parse` reads (512 levels) but within the core's JSON depth
// (800).
//
// - `set`: refused before the core takes it (.invalidJSON, #346), so the
//   store, the drawing and the version are unchanged, and later sets and
//   shows work. (#281 pinned the earlier behaviour, where the refused set
//   still changed the store and every later set and show failed.)
// - A persisted value: the replacement is refused whole (.invalidJSON at
//   the boundary, #346), nothing changes, and the next `show` works.
import OpenUINative
import Testing

private func nestedArrays(_ depth: Int) -> JSONValue {
    var value = JSONValue.number(1)
    for _ in 0..<depth { value = .array([value]) }
    return value
}

private let deepProgram = """
$v = 0
$n = 1
root = TextContent("n: " + $n)
"""

/// Deeper than the Swift decoder's 512 levels, within the core's 800.
private let deepDepth = 600

@Suite @MainActor struct ADeepStateValue {
    @Test func aDeepSetIsRefusedAndChangesNothing() async throws {
        let core = Core()
        let library = try await core.library(schema: liveSchema)
        let live = try LiveProgram(library: library)
        try live.show(try await core.parseOneShot(deepProgram, library: library))
        let version = live.version

        let refused = #expect(throws: OpenUIError.self) { try live.set("$v", to: nestedArrays(deepDepth)) }
        #expect(refused?.kind == .invalidJSON)
        // Nothing changed: not the store, not the drawing, not the version.
        #expect(live.version == version)
        #expect(live.value(of: "$v") == .number(0))
        #expect(texts(drawing: live) == ["/": "n: 1"])

        // A later set works and redraws.
        try live.set("$n", to: .number(2))
        #expect(live.value(of: "$n") == .number(2))
        #expect(live.value(of: "$v") == .number(0))
        #expect(texts(drawing: live) == ["/": "n: 2"])

        // A later show works.
        let next = try await core.parseOneShot(deepProgram + "\nother = TextContent(\"y\")", library: library)
        try live.show(next)
        #expect(live.value(of: "$v") == .number(0))
    }

    @Test func aDeepPersistedValueIsRefusedWholeAndTheNextShowWorks() async throws {
        let core = Core()
        let library = try await core.library(schema: liveSchema)
        let live = try LiveProgram(library: library)
        let step = try await core.parseOneShot(deepProgram, library: library)
        let refused = #expect(throws: OpenUIError.self) {
            try live.show(step, persisted: .object([("$v", nestedArrays(deepDepth))]))
        }
        #expect(refused?.kind == .invalidJSON)
        #expect(texts(drawing: live).isEmpty)
        #expect(live.value(of: "$n") == nil)

        try live.show(step)
        try live.set("$n", to: .number(3))
        #expect(live.value(of: "$v") == .number(0))
        #expect(texts(drawing: live) == ["/": "n: 3"])
    }

    /// The boundary itself: one level below the decoder's limit is fine.
    @Test func aSetJustInsideTheDecodersDepthIsDrawn() async throws {
        let live = try await live(deepProgram)
        // The store snapshot nests the value one level inside its object.
        try live.set("$v", to: nestedArrays(510))
        try live.set("$n", to: .number(4))
        #expect(texts(drawing: live) == ["/": "n: 4"])
    }
}
