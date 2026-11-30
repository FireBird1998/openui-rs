// #281's deep-value question, answered: a state value deeper than
// `JSONValue.parse` reads (512 levels) but within the core's JSON depth
// (800). These tests pin what happens today; whether to raise the decoder's
// depth or record the behaviour is the maintainer's call, so when that is
// decided these expectations change with it.
//
// - `set`: the core admits the value, then the redraw cannot read the
//   store's snapshot back, so `set` throws (.decode) although the store has
//   changed. Every later `set` and `show` fails the same way while the value
//   is held, and the sets that throw still change the store; setting the
//   deep value to a shallow one ends it.
// - A persisted value: the replacement is refused whole (.limitExceeded,
//   the native view's depth check before commit), nothing changes, and the
//   next `show` works.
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
    @Test func aDeepSetMakesEveryLaterShowFailUntilTheValueIsReplaced() async throws {
        let core = Core()
        let library = try await core.library(schema: liveSchema)
        let live = try LiveProgram(library: library)
        try live.show(try await core.parseOneShot(deepProgram, library: library))
        let version = live.version

        let first = #expect(throws: OpenUIError.self) { try live.set("$v", to: nestedArrays(deepDepth)) }
        #expect(first?.kind == .decode)
        #expect(first?.description.contains("nested too deeply") == true)
        // The drawing and its state are the last ones decoded.
        #expect(live.version == version)
        #expect(live.value(of: "$v") == .number(0))
        #expect(texts(drawing: live) == ["/": "n: 1"])

        // A later set throws too, and a later show is refused.
        let later = #expect(throws: OpenUIError.self) { try live.set("$n", to: .number(2)) }
        #expect(later?.kind == .decode)
        #expect(texts(drawing: live) == ["/": "n: 1"])
        let next = try await core.parseOneShot(deepProgram + "\nother = TextContent(\"y\")", library: library)
        let shown = #expect(throws: OpenUIError.self) { try live.show(next) }
        #expect(shown?.kind == .limitExceeded)
        #expect(texts(drawing: live) == ["/": "n: 1"])

        // Replacing the deep value ends it, and shows that the set of $n
        // that threw had changed the store.
        try live.set("$v", to: .number(0))
        #expect(live.value(of: "$n") == .number(2))
        #expect(texts(drawing: live) == ["/": "n: 2"])
    }

    @Test func aDeepPersistedValueIsRefusedWholeAndTheNextShowWorks() async throws {
        let core = Core()
        let library = try await core.library(schema: liveSchema)
        let live = try LiveProgram(library: library)
        let step = try await core.parseOneShot(deepProgram, library: library)
        let refused = #expect(throws: OpenUIError.self) {
            try live.show(step, persisted: .object([("$v", nestedArrays(deepDepth))]))
        }
        #expect(refused?.kind == .limitExceeded)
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
