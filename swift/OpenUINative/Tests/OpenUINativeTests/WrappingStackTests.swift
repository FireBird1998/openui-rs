import OpenUINative
import SwiftUI
import SwiftTestSupport
import Testing

@Suite(NativeTestWatchdog()) @MainActor struct WrappingStackTests {
    @Test(arguments: ["start", "center", "end", "between", "around", "evenly"])
    func justifiesEachWrappedRow(_ justify: String) async throws {
        let frames = try await draw("""
        root = Stack([Tag("short"), Tag("tall"), Tag("last")], "row", "s", "start", "\(justify)", true)
        """, width: 124, childCount: 3, component: Self.alignmentProbe)

        let (firstX, secondX, lastX): (CGFloat, CGFloat, CGFloat) = switch justify {
        case "center": (18, 66, 24)
        case "end": (36, 84, 48)
        case "around": (9, 75, 24)
        case "evenly": (12, 72, 24)
        default: (0, 48, 0) // Upstream maps wrapped "between" to "start".
        }
        #expect(frames == [
            CGRect(x: firstX, y: 0, width: 40, height: 20),
            CGRect(x: secondX, y: 0, width: 40, height: 32),
            CGRect(x: lastX, y: 40, width: 76, height: 16),
        ])
    }

    @Test(arguments: ["start", "center", "end", "stretch", "baseline", "default"])
    func alignsWithinEachWrappedRow(_ align: String) async throws {
        let prop = align == "default" ? "null" : "\"\(align)\""
        let frames = try await draw("""
        root = Stack([Tag("short"), Tag("tall"), Tag("last")], "row", "s", \(prop), "start", true)
        """, width: 124, childCount: 3, component: Self.alignmentProbe)

        let shortY: CGFloat = switch align {
        case "center": 6
        case "end": 12
        case "baseline": 24
        default: 0
        }
        let shortHeight: CGFloat = align == "stretch" || align == "default" ? 32 : 20
        #expect(frames == [
            CGRect(x: 0, y: shortY, width: 40, height: shortHeight),
            CGRect(x: 48, y: 0, width: 40, height: 32),
            CGRect(x: 0, y: align == "baseline" ? 52 : 40, width: 76, height: 16),
        ])
    }

    @Test func shrinksWideTextAndMeasuresItsNewHeightBeforeTheNextRow() async throws {
        let source = """
        root = Stack([wide, Tag("next")], "row", "s", "start", "start", true)
        wide = TextContent("The quick brown fox jumps over the lazy dog again")
        """
        let wideHost = try await draw(source, width: 600)
        let first = try #require(wideHost.first)
        #expect(first.width > 100)

        let narrowHost = try await draw(source, width: 100)
        let shrunk = try #require(narrowHost.first)
        print("Wrapping Stack at 100pt: \(narrowHost)")
        #expect(shrunk.origin == .zero)
        #expect(shrunk.width == 100)
        #expect(shrunk.height > first.height)
        #expect(narrowHost.last?.origin == CGPoint(x: 0, y: shrunk.maxY + 8))
    }

    @Test(arguments: ["start", "center", "end", "between", "around", "evenly"])
    func respectsTheWideChildsMinimumWidth(_ justify: String) async throws {
        let frames = try await draw("""
        root = Stack([Tag("wide")], "row", "s", "start", "\(justify)", true)
        """, width: 100, childCount: 1, component: { _, path in
            guard path == "/children/0" else { return nil }
            return AnyView(Color.red.frame(minWidth: 120, idealWidth: 180, maxWidth: 180).frame(height: 20))
        })
        let x: CGFloat = switch justify {
        case "center": -10
        case "end": -20
        default: 0
        }
        #expect(frames == [CGRect(x: x, y: 0, width: 120, height: 20)])
    }

    private static func alignmentProbe(_ element: Element, _ path: String) -> AnyView? {
        guard element.typeName == "Tag" else { return nil }
        switch path {
        case "/children/0":
            return AnyView(Color.red.frame(width: 40)
                .frame(minHeight: 0, idealHeight: 20, maxHeight: .infinity)
                .alignmentGuide(.firstTextBaseline) { _ in 6 })
        case "/children/1":
            return AnyView(Color.green.frame(width: 40, height: 32)
                .alignmentGuide(.firstTextBaseline) { _ in 30 })
        default:
            return AnyView(Color.blue.frame(width: 76, height: 16))
        }
    }

    private func draw(
        _ source: String, width: CGFloat, childCount: Int = 2,
        component: @escaping @MainActor @Sendable (Element, String) -> AnyView? = { _, _ in nil }
    ) async throws -> [CGRect] {
        var repository = URL(fileURLWithPath: #filePath)
        for _ in 0..<5 { repository.deleteLastPathComponent() }
        let schema = try String(contentsOf: repository.appending(path: "conformance/imported/schemas/react-ui.json"),
                                encoding: .utf8)
        let core = Core()
        let parsed = try await core.parseOneShot(source, library: core.library(schema: schema))
        #expect(parsed.result.meta.errors.map(\.message).isEmpty)
        let root = try #require(parsed.result.root)
        var frames: [String: CGRect] = [:]
        let drawing = ElementDrawing(component: component, chrome: { view, _, path in
            AnyView(view.background {
                GeometryReader { bounds in
                    let _ = frames[path] = bounds.frame(in: .named("stack"))
                    Color.clear
                }
            })
        })
        let view = ElementView(element: root).environment(\.elementDrawing, drawing)
            .frame(width: width, alignment: .topLeading)
            .coordinateSpace(name: "stack")
            .padding(.horizontal, 400)
        // GeometryReader reports each child's full bounds, including overflow.
        try #require(ImageRenderer(content: view).cgImage != nil)
        let children = try (0..<childCount).map { try #require(frames["/children/\($0)"]) }
        let stack = try #require(frames[ElementPath.root])
        #expect(stack == CGRect(x: 0, y: 0, width: width, height: children.map(\.maxY).max() ?? 0))
        return children
    }
}
