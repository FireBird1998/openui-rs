import AppKit
import Foundation
@testable import OpenUINative
import SwiftUI
import SwiftTestSupport
import Testing

private func read(_ file: String) throws -> String {
    var repository = URL(fileURLWithPath: #filePath)
    for _ in 0..<5 { repository.deleteLastPathComponent() }
    return try String(contentsOf: repository.appendingPathComponent(file), encoding: .utf8)
}

private func importedLibrary(_ schema: String) async throws -> Library {
    try await Core().library(schema: read("conformance/imported/schemas/\(schema).json"))
}

@Suite @MainActor struct ReactUIDrawingTests {
    @Test(NativeTestWatchdog()) func ghostButtonDrawsWithTheTertiarySurface() async throws {
        let ghost = try await buttonSurface("ghost")
        let tertiary = try await buttonSurface("tertiary")
        #expect(ghost.bounds == tertiary.bounds)
        #expect(ghost.paintedPixels == 0)
        #expect(tertiary.paintedPixels == 0)
    }

    @Test(NativeTestWatchdog()) func anUnknownButtonVariantDrawsWithThePrimarySurface() async throws {
        let unknown = try await buttonSurface("unknown")
        let primary = try await buttonSurface("primary")
        #expect(unknown.bounds == primary.bounds)
        #expect(unknown.pixels == primary.pixels)
        #expect(primary.paintedPixels > 0)
    }

    private func buttonSurface(_ variant: String) async throws
        -> (bounds: CGSize, pixels: Data, paintedPixels: Int) {
        // The react-ui enum lists only the public variants. Preserve the
        // actual value through parsing so this exercises the drawing fallback.
        NativeTestWatchdog.beginWaiting("the core to load the Button test schema")
        defer { NativeTestWatchdog.finishedWaiting() }
        let core = Core()
        let library = try await core.library(schema: liveSchema)
        let source = #"root = Button("        ", null, "\#(variant)")"#
        NativeTestWatchdog.waitingFor("the core to parse the \(variant) Button")
        let step = try await core.parseOneShot(source, library: library)
        let root = try #require(step.result.root)
        let props = PropReader(element: root)
        try #require(props.keyword("variant", "") == variant)

        // A space-only label reserves room without painting glyphs. Any
        // nontransparent pixel is from the style's fill, border or shadow.
        // ImageRenderer substitutes a placeholder for the AppKit-backed
        // borderless button. Capture the hosted view at its fitting size.
        NativeTestWatchdog.waitingFor("AppKit to mount the \(variant) Button")
        _ = NSApplication.shared
        let host = NSHostingView(rootView: ElementView(element: root).fixedSize().padding(8))
        let window = NSWindow(contentRect: CGRect(origin: CGPoint(x: -20000, y: -20000), size: host.fittingSize),
                              styleMask: [.borderless], backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        window.isOpaque = false
        window.backgroundColor = .clear
        window.colorSpace = .sRGB
        window.contentView = host
        defer {
            NativeTestWatchdog.waitingFor("AppKit to close the \(variant) Button's window")
            window.close()
        }
        NativeTestWatchdog.waitingFor("AppKit to lay out the \(variant) Button")
        host.layoutSubtreeIfNeeded()
        let bitmap = try #require(host.bitmapImageRepForCachingDisplay(in: host.bounds))
        NativeTestWatchdog.waitingFor("AppKit to draw the \(variant) Button")
        host.cacheDisplay(in: host.bounds, to: bitmap)
        var paintedPixels = 0
        for y in 0..<bitmap.pixelsHigh {
            for x in 0..<bitmap.pixelsWide {
                let color = try #require(bitmap.colorAt(x: x, y: y))
                if color.alphaComponent > 0 { paintedPixels += 1 }
            }
        }
        let bounds = host.bounds.size
        print("Button \(variant): \(bounds) pt padded, \(bitmap.pixelsWide)x\(bitmap.pixelsHigh) px, \(paintedPixels) painted pixels")
        return (bounds, try #require(bitmap.representation(using: .png, properties: [:])), paintedPixels)
    }

    @Test(arguments: ["react-ui", "bench"])
    func tableDrawsElementCellsAtTheirSourcePaths(_ schema: String) async throws {
        let react = schema == "react-ui"
        let source = react
            ? #"root = Table([Col("Short", [Tag("A")]), Col("Long", [Tag("B"), Tag("C")])])"#
            : #"root = Table([Col("Short"), Col("Long")], [[Tag("A"), Tag("B")], [null, Tag("C")]])"#
        let step = try await Core().parseOneShot(source, library: importedLibrary(schema))
        let root = try #require(step.result.root)
        var paths = Set<String>()
        var placeholders = Set<String>()
        let drawing = ElementDrawing(chrome: { view, element, path in
            if element.typeName == "Tag" { paths.insert(path) }
            return view
        }, fallback: { element, _ in
            placeholders.insert(element.typeName)
            return AnyView(EmptyView())
        })
        let view = ElementView(element: root).environment(\.elementDrawing, drawing)
        _ = ImageRenderer(content: view).cgImage
        #expect(placeholders.isEmpty)
        #expect(paths == (react
            ? ["/columns/0/data/0", "/columns/1/data/0", "/columns/1/data/1"]
            : ["/rows/0/0", "/rows/0/1", "/rows/1/1"]))
    }

    private struct Manifest: Decodable {
        struct Case: Decodable {
            let schema: String
            let file: String
            let root: String?
        }
        let cases: [Case]
    }

    private let parts = [
        "Table.columns": "Col", "BarChart.series": "Series", "LineChart.series": "Series",
        "Tabs.items": "TabItem", "Select.items": "SelectItem", "CheckBoxGroup.items": "CheckBoxItem",
        "RadioGroup.items": "RadioItem", "Chips.items": "ChipItem", "OptionCards.items": "OptionCard",
    ]

    // Include inactive tabs and offscreen cells. Each entry in parts is
    // drawn directly by its parent instead of going through ElementView.
    private func fullyNative(_ root: Element) -> Bool {
        var pending: [(PropValue, String?)] = [(.element(root), nil)]
        while let (value, part) = pending.popLast() {
            switch value {
            case let .element(element):
                if element.typeName != part,
                   NativeComponents.view(for: element, path: element.path ?? "/") == nil { return false }
                for prop in element.props {
                    pending.append((prop.value, parts[element.typeName + "." + prop.name]))
                }
            case let .list(items):
                for item in items { pending.append((item, part)) }
            case let .record(fields):
                for field in fields { pending.append((field.value, nil)) }
            default: break
            }
        }
        return true
    }

    @Test func recordedReactUIProgramsDrawWithoutPlaceholders() async throws {
        let manifest = try JSONDecoder().decode(Manifest.self, from: Data(read("conformance/recorded.json").utf8))
        let programs = manifest.cases.filter { $0.schema == "react-ui" }
        let library = try await importedLibrary("react-ui")
        let spec = try read("conformance/prompts/react-ui-schema.json")
        let core = Core()
        var native = 0
        for program in programs {
            let step = try await core.parseOneShot(read("conformance/" + program.file), library: library, root: program.root)
            let live = try LiveProgram(library: library, promptSpec: spec)
            try live.show(step)
            guard let root = live.root, fullyNative(root) else { continue }
            let asked = Asked()
            let view = ElementView(live: live).environment(\.elementDrawing, ElementDrawing(fallback: { element, _ in
                asked.fallbacks.append(element.typeName)
                return AnyView(EmptyView())
            }))
            let renderer = ImageRenderer(content: view)
            renderer.proposedSize = ProposedViewSize(width: 640, height: nil)
            try #require(renderer.cgImage != nil, "Empty drawing for \(program.file)")
            #expect(asked.fallbacks.isEmpty, "Unexpected placeholder in \(program.file)")
            if asked.fallbacks.isEmpty { native += 1 }
        }
        print("Recorded react-ui programs drawing without a placeholder: \(native)/\(programs.count)")
        #expect(programs.count == 152)
        #expect(native == 18)
    }

    @Test(arguments: ["react-ui", "bench"])
    func pieDrawsOrderedCategoriesAndValuesAsADonut(_ schema: String) async throws {
        let source = schema == "react-ui"
            ? #"root = PieChart(["Peach", "Plum", "Pear"], [7, 3], "donut")"#
            : #"root = PieChart([Slice("Peach", 7), Slice("Plum", 3), Slice("Pear", 0)], "donut")"#
        let step = try await Core().parseOneShot(source, library: importedLibrary(schema))
        let root = try #require(step.result.root)
        let asked = Asked()
        #expect(draw(root, with: ElementDrawing(chrome: { view, element, _ in
            asked.chromed.append(element.typeName)
            return view
        })))
        #expect(asked.chromed.contains("PieChart"))
        let chart = try PieChartView(PropReader(element: root))
        #expect(chart.slices.map(\.series) == ["Peach", "Plum", "Pear"])
        #expect(chart.slices.map(\.value) == [7, 3, 0])
        #expect(chart.donut)
    }

    @Test(arguments: ["", ", []"])
    func pieDrawsSliceLabelsLikeBenchSlices(_ values: String) async throws {
        // The pinned react-ui schema declares labels as string[]. Use a library
        // that admits the legacy elements so the parser passes them to drawing.
        let legacySchema = #"""
        {"$defs": {
          "PieChart": {"properties": {"labels": {"type": "array"}, "values": {"type": "array"}}},
          "Slice": {"properties": {"category": {"type": "string"}, "value": {"type": "number"}}}
        }}
        """#
        let core = Core()
        let legacyLibrary = try await core.library(schema: legacySchema)
        let benchLibrary = try await importedLibrary("bench")
        let labelsSource = #"root = PieChart([Slice("Search", 45), null, Slice("Social", 30), Slice("Direct", 25)]"# + values + ")"
        let benchSource = #"root = PieChart([Slice("Search", 45), Slice("Social", 30), Slice("Direct", 25)])"#
        let labels = try #require(try await core.parseOneShot(labelsSource, library: legacyLibrary).result.root)
        let bench = try #require(try await core.parseOneShot(benchSource, library: benchLibrary).result.root)

        for root in [bench, labels] {
            let chart = try PieChartView(PropReader(element: root))
            #expect(chart.slices.map(\.series) == ["Search", "Social", "Direct"])
            #expect(chart.slices.map(\.value) == [45, 30, 25])
        }

        func picture(_ root: Element) throws -> CGImage {
            let renderer = ImageRenderer(content: ElementView(element: root))
            renderer.proposedSize = ProposedViewSize(width: 400, height: nil)
            return try #require(renderer.cgImage)
        }
        let expected = try picture(bench)
        let actual = try picture(labels)
        #expect(actual.width == expected.width)
        #expect(actual.height == expected.height)
        let expectedPixels = try #require(expected.dataProvider?.data) as Data
        let actualPixels = try #require(actual.dataProvider?.data) as Data
        #expect(actualPixels == expectedPixels)
    }

    @Test func everyDocumentedUnsupportedComponentDrawsItsOwnName() throws {
        let doc = try read("swift/OpenUINative/README.md")
        let heading = try #require(doc.range(of: "## Components drawn as placeholders\n"))
        let nextHeading = doc.range(of: "\n## ", range: heading.upperBound..<doc.endIndex)
        let section = doc[heading.upperBound..<(nextHeading?.lowerBound ?? doc.endIndex)]
        let names = Set(section.split(separator: "`", omittingEmptySubsequences: false).enumerated()
            .compactMap { $0.offset % 2 == 1 ? String($0.element) : nil })
        let schema = try JSONValue.parse(read("conformance/imported/schemas/react-ui.json"))
        guard case let .object(components)? = schema["properties"] else {
            Issue.record("Missing component inventory")
            return
        }
        #expect(names == Set(components.map(\.key)).subtracting(NativeComponents.names).subtracting(parts.values))
        for name in names.sorted() {
            let root = Element(typeName: name, props: [], partial: true, hasDynamicProps: false)
            let label = Label(name, systemImage: "questionmark.square.dashed")
                .font(.callout.monospaced()).foregroundStyle(.secondary)
            let expected = try #require(ImageRenderer(content: label).cgImage?.dataProvider?.data)
            let actual = try #require(ImageRenderer(content: ElementView(element: root)).cgImage?.dataProvider?.data)
            #expect(actual as Data == expected as Data, "Placeholder for \(name)")
        }
    }

    @Test func raggedColumnDataDrawsTheSameGridAsExplicitRows() async throws {
        func pixels(_ source: String, _ schema: String) async throws -> Data {
            let step = try await Core().parseOneShot(source, library: importedLibrary(schema))
            let element = try #require(step.result.root)
            let view = ElementView(element: element)
            return try #require(ImageRenderer(content: view).cgImage?.dataProvider?.data) as Data
        }
        let columns = #"Table([Col("Fruit", ["Peach", "Plum"]), Col("Count", [23, 5, 8], "number"), Col("Note", "sold")])"#
        let rows = #"Table([Col("Fruit"), Col("Count", "number"), Col("Note")], [["Peach",23,"sold"],["Plum",5,null],[null,8,null]])"#
        let expected = try await pixels("root = " + rows, "bench")
        let actual = try await pixels("root = " + columns, "react-ui")
        #expect(actual == expected)
    }

    // MARK: #221, react-ui's own rules for invalid or unusual input

    /// A react-ui program evaluated and drawn below a marker, so a root that
    /// draws nothing still renders. Fails the test if any element is a
    /// placeholder. Evaluation drops a prop whose value is undefined, as
    /// `x.missing` is: that is how a required prop goes missing in a complete
    /// program, since the parser drops a component written without one.
    private func drawn(_ source: String, sourceLocation: SourceLocation = #_sourceLocation) async throws -> (Data, Element) {
        let live = try await LiveProgram(library: importedLibrary("react-ui"))
        try await live.show(response: source, streaming: false)
        let root = try #require(live.root, sourceLocation: sourceLocation)
        let asked = Asked()
        let view = VStack(spacing: 0) {
            Color.red.frame(width: 8, height: 8)
            ElementView(live: live)
        }
        .environment(\.elementDrawing, ElementDrawing(fallback: { element, _ in
            asked.fallbacks.append(element.typeName)
            return AnyView(EmptyView())
        }))
        let data = try #require(ImageRenderer(content: view).cgImage?.dataProvider?.data, sourceLocation: sourceLocation) as Data
        #expect(asked.fallbacks.isEmpty, "Placeholder in \(source)", sourceLocation: sourceLocation)
        return (data, root)
    }

    private func nothing() throws -> Data {
        try #require(ImageRenderer(content: Color.red.frame(width: 8, height: 8)).cgImage?.dataProvider?.data) as Data
    }

    private func column(_ root: Element, _ index: Int) -> Element? {
        guard case let .list(columns)? = root.props.first(where: { $0.name == "columns" })?.value,
              case let .element(column)? = columns.dropFirst(index).first else { return nil }
        return column
    }

    /// Upstream: `data: asArray(c.props?.data ?? [])`.
    @Test func tableColumnWithoutDataDrawsAnEmptyColumn() async throws {
        let (expected, _) = try await drawn(#"root = Table([Col("Fruit", ["Peach", "Plum"]), Col("Note", [])])"#)
        let (actual, root) = try await drawn("x = {a: 1}\n" + #"root = Table([Col("Fruit", ["Peach", "Plum"]), Col("Note", x.missing)])"#)
        let note = try #require(column(root, 1))
        #expect(!note.props.contains { $0.name == "data" })
        #expect(actual == expected)
        // Neither image is blank: the cells and the Note header draw.
        #expect(expected != (try nothing()))
        #expect(expected != (try await drawn(#"root = Table([Col("Fruit", ["", ""]), Col("Note", [])])"#).0))
        #expect(actual != (try await drawn(#"root = Table([Col("Fruit", ["Peach", "Plum"])])"#).0))
    }

    /// Upstream: `label: c.props?.label ?? ""`.
    @Test func tableColumnWithoutLabelDrawsAnEmptyHeader() async throws {
        let (expected, _) = try await drawn(#"root = Table([Col("", ["Peach"]), Col("", ["Plum"])])"#)
        let (actual, root) = try await drawn("x = {n: null}\n" + #"root = Table([Col(x.missing, ["Peach"]), Col(x.n, ["Plum"])])"#)
        let first = try #require(column(root, 0))
        #expect(!first.props.contains { $0.name == "label" })
        #expect(actual == expected)
        // The cells draw, and the headers are empty rather than missing text.
        #expect(actual != (try await drawn(#"root = Table([Col("", [""]), Col("", [""])])"#).0))
        #expect(actual != (try await drawn(#"root = Table([Col("A", ["Peach"]), Col("B", ["Plum"])])"#).0))
    }

    /// Upstream: `if (!colDefs.length) return null`, after dropping null columns.
    @Test(arguments: [#"root = Table([])"#, #"root = Table([null, null])"#])
    func tableWithNoColumnsDrawsNothing(_ source: String) async throws {
        #expect(try await drawn(source).0 == nothing())
    }

    /// Upstream: with no values or no labels there are no slices, and
    /// `PieChart` returns null.
    @Test(arguments: [
        "x = {a: [\"P\"]}\nroot = PieChart(x.a, x.missing)",
        "x = {a: [1]}\nroot = PieChart(x.missing, x.a)",
        #"root = PieChart(["P"], [])"#,
        "x = {a: 1}\nroot = PieChart(x.missing, x.missing)",
        "x = {n: null}\nroot = PieChart(x.n, x.n)",
    ])
    func pieWithoutSlicesDrawsNothing(_ source: String) async throws {
        #expect(try await drawn(source).0 == nothing())
    }

    /// Upstream: an object cell goes through `renderNode`, which draws a
    /// list's elements; each sits at its own path under the cell.
    @Test func tableListCellDrawsItsElementsAtTheirPaths() async throws {
        let source = #"root = Table([Col("Tags", [[Tag("A"), Tag("B")], Tag("C")]), Col("Note", ["x", [Tag("D")]])])"#
        let step = try await Core().parseOneShot(source, library: importedLibrary("react-ui"))
        let root = try #require(step.result.root)
        var paths = Set<String>()
        let asked = Asked()
        let drawing = ElementDrawing(chrome: { view, element, path in
            if element.typeName == "Tag" { paths.insert(path) }
            return view
        }, fallback: { element, _ in
            asked.fallbacks.append(element.typeName)
            return AnyView(EmptyView())
        })
        _ = ImageRenderer(content: ElementView(element: root).environment(\.elementDrawing, drawing)).cgImage
        #expect(asked.fallbacks.isEmpty)
        #expect(paths == ["/columns/0/data/0/0", "/columns/0/data/0/1", "/columns/0/data/1", "/columns/1/data/1/0"])
    }

    /// Upstream: a scalar cell is `String(cell ?? "")`.
    @Test func tableBooleanCellDrawsPlainText() async throws {
        let (expected, _) = try await drawn(#"root = Table([Col("Ok", ["true", "false"])])"#)
        #expect(try await drawn(#"root = Table([Col("Ok", [true, false])])"#).0 == expected)
        // The cells draw their text, in order.
        #expect(expected != (try await drawn(#"root = Table([Col("Ok", ["", ""])])"#).0))
        #expect(expected != (try await drawn(#"root = Table([Col("Ok", ["false", "true"])])"#).0))
    }

    /// Kept on purpose (see CONFORMANCE.md): in a parse result, a column's
    /// unevaluated data is one grey cell with its source, as in bench tables,
    /// not a placeholder.
    @Test func tableUnevaluatedDataDrawsOneSourceCell() async throws {
        let step = try await Core().parseOneShot("x = {a: [1, 2]}\n" + #"root = Table([Col("A", x.a)])"#,
                                                 library: importedLibrary("react-ui"))
        let root = try #require(step.result.root)
        let table = try TableView(PropReader(element: root), path: "/")
        let cells = try #require(table.columns.first?.data)
        #expect(cells.count == 1)
        guard case .expression? = cells.first else {
            Issue.record("Expected the data's source, got \(cells)")
            return
        }
        let summary = try #require(cells.first?.summary)
        #expect(summary.hasPrefix("ƒ "))
        let asked = Asked()
        func image(_ element: Element) throws -> Data {
            let view = ElementView(element: element).environment(\.elementDrawing, ElementDrawing(fallback: { element, _ in
                asked.fallbacks.append(element.typeName)
                return AnyView(EmptyView())
            }))
            return try #require(ImageRenderer(content: view).cgImage?.dataProvider?.data) as Data
        }
        func handTable(_ data: PropValue) -> Element {
            let col = Element(typeName: "Col", props: [Prop(name: "label", value: .scalar(.string("A"))), Prop(name: "data", value: data)],
                              partial: false, hasDynamicProps: false)
            return Element(typeName: "Table", props: [Prop(name: "columns", value: .list([.element(col)]))],
                           partial: false, hasDynamicProps: false)
        }
        let drawn = try image(root)
        #expect(asked.fallbacks.isEmpty)
        // The cell draws: the table isn't the same as one whose one cell is
        // empty text, which has the same rows.
        #expect(drawn != (try image(handTable(.list([.scalar(.string(""))])))))
        // And it draws in grey: the same text in the primary colour differs.
        #expect(drawn != (try image(handTable(.list([.scalar(.string(summary))])))))
    }

    // The parser drops a literal label that isn't a string, and a Slice in a
    // `labels` literal, as lang-core's validateArrayValue does, so these
    // labels arrive through evaluated values, which it doesn't check.

    /// Upstream: with no values, `buildSliceData(props.labels)` reads the
    /// label list's elements.
    @Test(arguments: [
        #"d = {s: [Slice("Peach", 7), null, "skipped", Slice("Plum", 3)]}"# + "\nroot = PieChart(d.s, d.missing)",
        #"d = {s: [Slice("Peach", 7), Slice("Plum", 3)]}"# + "\nroot = PieChart(d.s, [])",
    ])
    func pieDrawsSliceElementsGivenAsLabels(_ source: String) async throws {
        let (actual, root) = try await drawn(source)
        let chart = try PieChartView(PropReader(element: root))
        #expect(chart.slices.map(\.series) == ["Peach", "Plum"])
        #expect(chart.slices.map(\.value) == [7, 3])
        // The chart draws, as the same slices given as labels and values do.
        let (expected, _) = try await drawn(#"root = PieChart(["Peach", "Plum"], [7, 3])"#)
        #expect(expected != (try nothing()))
        #expect(actual == expected)
    }

    nonisolated struct PieCase: Sendable, CustomTestStringConvertible {
        let source: String
        let series: [String]
        let values: [Double]
        var testDescription: String { source }
    }

    nonisolated static let pieCases: [PieCase] = [
        PieCase(source: #"d = {l: [true, null, 2.5, ["a", null, 1], {k: 1}, Tag("T")], v: [1, 2, 3, 4, "5", 6]}"#
                    + "\nroot = PieChart(d.l, d.v)",
                series: ["true", "null", "2.5", "a,,1", "[object Object]", "[object Object]"], values: [1, 2, 3, 4, 0, 6]),
        PieCase(source: "x = {l: \"Only\", v: 4}\nroot = PieChart(x.l, x.v)", series: ["Only"], values: [4]),
        PieCase(source: #"x = {n: null, t: true, one: 1, two: "2", lx: ["x"], l7: [" 7 "], bad: "x"}"#
                    + "\nd = {s: [Slice(x.n, x.t), Slice(x.one, x.two), Slice(x.missing, x.missing), "
                    + #"Slice(x.lx, x.l7), Slice("bad", x.bad)]}"#
                    + "\nroot = PieChart(d.s, [])",
                series: ["null", "1", "undefined", "x", "bad"], values: [1, 2, 0, 7, 0]),
        PieCase(source: "x = {s: Slice(\"One\", 1)}\nroot = PieChart(x.s, [])", series: ["One"], values: [1]),
    ]

    /// Upstream's chart names each slice `String(category)` and sizes it
    /// `Number(value) || 0`.
    @Test(arguments: pieCases)
    func pieNamesAndSizesSlicesAsJavaScriptDoes(_ pie: PieCase) async throws {
        let (source, series, values) = (pie.source, pie.series, pie.values)
        let (actual, root) = try await drawn(source)
        let chart = try PieChartView(PropReader(element: root))
        #expect(chart.slices.map(\.series) == series)
        #expect(chart.slices.map(\.value) == values)
        // The chart draws, as the same names and sizes written as literals do.
        let literal = "root = PieChart([" + series.map { "\"\($0)\"" }.joined(separator: ", ") + "], ["
            + values.map { "\($0)" }.joined(separator: ", ") + "])"
        let (expected, _) = try await drawn(literal)
        #expect(expected != (try nothing()))
        #expect(actual == expected)
    }

    /// Upstream: `Number(value)` of "Infinity" is infinite, and a browser's
    /// pie then draws nothing at all, the finite slices included.
    @Test(arguments: ["Infinity", "-Infinity", "[\"Infinity\"]"])
    func pieWithAnInfiniteSliceValueDrawsNothing(_ value: String) async throws {
        let source = "x = {v: \(value.hasPrefix("[") ? value : "\"\(value)\"")}\n"
            + #"d = {s: [Slice("Peach", 7), Slice("Big", x.v), Slice("Plum", 3)]}"# + "\nroot = PieChart(d.s, [])"
        let (actual, root) = try await drawn(source)
        let chart = try PieChartView(PropReader(element: root))
        #expect(chart.drawsNothing)
        #expect(chart.slices.map(\.series) == ["Peach", "Big", "Plum"])
        #expect(chart.slices.map(\.value.isInfinite) == [false, true, false])
        #expect(actual == (try nothing()))
        // The same pie with a finite value in its place draws.
        let finite = source.replacingOccurrences(of: "x.v", with: "1")
        #expect(try await drawn(finite).0 != (try nothing()))
    }

    /// Upstream: `Number(value) || 0`, so a value that converts to NaN still
    /// counts as 0, and the chart draws.
    @Test(arguments: ["\"NaN\"", "\"x\"", "{k: 1}", "[1, 2]"])
    func pieSliceValueThatIsNotANumberCountsAsZero(_ value: String) async throws {
        let source = "x = {v: \(value)}\n" + #"d = {s: [Slice("Peach", 7), Slice("Odd", x.v)]}"# + "\nroot = PieChart(d.s, [])"
        let (actual, root) = try await drawn(source)
        let chart = try PieChartView(PropReader(element: root))
        #expect(!chart.drawsNothing)
        #expect(chart.slices.map(\.series) == ["Peach", "Odd"])
        #expect(chart.slices.map(\.value) == [7, 0])
        let (expected, _) = try await drawn(#"root = PieChart(["Peach", "Odd"], [7, 0])"#)
        #expect(expected != (try nothing()))
        #expect(actual == expected)
    }

    // MARK: #221 review: the pie's conversions are bounded

    nonisolated static func doubled(_ leaf: PropValue, _ levels: Int) -> PropValue {
        var value = leaf
        for _ in 0..<levels { value = .list([value, value]) }
        return value
    }

    nonisolated static func doubled(_ leaf: JSONValue, _ levels: Int) -> JSONValue {
        var value = leaf
        for _ in 0..<levels { value = .array([value, value]) }
        return value
    }

    nonisolated static func pie(labels: [PropValue], values: [PropValue]) -> Element {
        Element(typeName: "PieChart", props: [Prop(name: "labels", value: .list(labels)), Prop(name: "values", value: .list(values))],
                partial: false, hasDynamicProps: false)
    }

    nonisolated static func slice(_ category: PropValue, _ value: PropValue) -> PropValue {
        .element(Element(typeName: "Slice", props: [Prop(name: "category", value: category), Prop(name: "value", value: value)],
                         partial: false, hasDynamicProps: false))
    }

    nonisolated struct BoundCase: Sendable, CustomTestStringConvertible {
        let name: String
        let element: Element
        var testDescription: String { name }
    }

    /// Each label is small in memory, as a host can build it and hand it to
    /// the drawing API, but its JavaScript string is millions of bytes, or
    /// takes millions of steps. Each label's JSON is large too, so the chart
    /// gets the core's ceilings, 64,000,000 steps and 8 MiB, and each label
    /// is built to go past one of them.
    nonisolated static let unboundedPies: [BoundCase] = [
        // About 32 MiB of text: past the size ceiling.
        BoundCase(name: "a list shared 24 levels deep",
                  element: pie(labels: [doubled(PropValue.scalar(.string("a")), 24)], values: [.scalar(.number(1))])),
        BoundCase(name: "a JSON array shared 24 levels deep",
                  element: pie(labels: [.scalar(doubled(JSONValue.string("a"), 24))], values: [.scalar(.number(1))])),
        // Only commas, 8,388,607 of them, within the size ceiling by one
        // byte, in about 67,000,000 steps: past the work ceiling only.
        BoundCase(name: "an empty string shared 23 levels deep",
                  element: pie(labels: [doubled(PropValue.scalar(.string("")), 23)], values: [.scalar(.number(1))])),
        // 16 MiB in a few hundred steps: past the size ceiling only.
        BoundCase(name: "a 64 KiB string shared 256 times",
                  element: pie(labels: [doubled(PropValue.scalar(.string(String(repeating: "x", count: 1 << 16))), 8)],
                               values: [.scalar(.number(1))])),
        BoundCase(name: "a Slice category shared 24 levels deep",
                  element: pie(labels: [slice(doubled(PropValue.scalar(.string("a")), 24), .scalar(.number(1)))], values: [])),
        BoundCase(name: "a Slice value whose one item is shared 24 levels deep",
                  element: pie(labels: [slice(.scalar(.string("A")), .scalar(.array([doubled(JSONValue.string("1"), 24)])))],
                               values: [])),
    ]

    /// Past the chart's work or size limit, the pie is a placeholder, not a
    /// hang or a label of millions of bytes.
    @Test(arguments: unboundedPies)
    func pieLabelsPastTheLimitAreUnusable(_ pie: BoundCase) throws {
        #expect(throws: PropReader.Unusable.self) { try PieChartView(PropReader(element: pie.element)) }
        let asked = Asked()
        _ = ImageRenderer(content: ElementView(element: pie.element).environment(\.elementDrawing, ElementDrawing(fallback: { element, _ in
            asked.fallbacks.append(element.typeName)
            return AnyView(EmptyView())
        }))).cgImage
        #expect(asked.fallbacks == ["PieChart"])
    }

    /// The chart's limits are the core's default rule on its own input:
    /// work max(1,000,000, 1,000 × bytes) up to 64,000,000, and text
    /// max(64 KiB, 64 × bytes) up to 8 MiB.
    @Test(arguments: [(0, 1_000_000, 65_536), (1_000, 1_000_000, 65_536), (1_024, 1_024_000, 65_536),
                      (5_000, 5_000_000, 320_000), (64_000, 64_000_000, 4_096_000), (64_001, 64_000_000, 4_096_064),
                      (131_072, 64_000_000, 8_388_608), (10_000_000, 64_000_000, 8_388_608), (Int.max, 64_000_000, 8_388_608)])
    func pieBudgetIsTheCoresDefaultRuleOnItsInput(_ input: Int, _ steps: Int, _ bytes: Int) {
        let budget = PieChartView.Budget(inputSize: input)
        #expect(budget.steps == steps)
        #expect(budget.bytes == bytes)
    }

    nonisolated struct OraclePair: Sendable, CustomTestStringConvertible {
        let name: String
        let core: String
        let coreBytes: Int
        let exact: Bool
        var testDescription: String { name }
    }

    /// Props objects and their length as the core writes them, recorded from
    /// the core's own writer by
    /// `cargo run -q -p openui-runtime --example pie_input_oracle`.
    nonisolated static let oraclePairs: [OraclePair] = {
        guard let text = try? read("swift/OpenUINative/Tests/Fixtures/pie-input-oracle.json"),
              case let .array(rows)? = try? JSONValue.parse(text) else { return [] }
        return rows.map { row in
            OraclePair(name: row["class"]?.string ?? "?", core: row["core"]?.string ?? "",
                       coreBytes: Int(row["coreBytes"]?.number ?? -1), exact: row["exact"]?.bool ?? false)
        }
    }()

    nonisolated static func props(_ core: String) throws -> [Prop] {
        guard case let .object(entries) = try JSONValue.parse(core) else { throw PropReader.Unusable() }
        return entries.map { Prop(name: $0.key, value: PropValue(json: $0.value)) }
    }

    /// The input size never exceeds the core's compact JSON length, and
    /// equals it where there's nothing to escape and every number is one digit.
    @Test(arguments: oraclePairs)
    func pieInputSizeNeverExceedsTheCores(_ pair: OraclePair) throws {
        let props = try Self.props(pair.core)
        #expect(pair.core.utf8.count == pair.coreBytes)
        let size = PieChartView.Budget.inputSize(props)
        print("oracle: \(pair.name) | core \(pair.coreBytes) | input size \(size)")
        #expect(size <= pair.coreBytes)
        if pair.exact { #expect(size == pair.coreBytes) }
        // Review finding 1: the core writes each backspace as two bytes.
        if pair.name.hasPrefix("finding 1") { #expect(size < pair.coreBytes) }
    }

    @Test func theOracleCoversEveryClass() {
        let names = Set(Self.oraclePairs.map(\.name))
        #expect(Self.oraclePairs.count == 25)
        for name in ["plain ASCII", "escape \\\"", "escape \\\\", "solidus /", "escape \\b", "escape \\f", "escape \\n",
                     "escape \\r", "escape \\t", "control \\u0001", "DEL \\u007f", "non-ASCII, 2 bytes", "non-ASCII, 3 bytes",
                     "non-ASCII, 4 bytes", "long number", "exponent, large", "negative zero", "integer past 2^53",
                     "nested empty containers", "shared string", "finding 1: 1,024 backspaces"] {
            #expect(names.contains(name), "\(name)")
        }
    }

    /// A string reached many times is charged each time, as the core writes it.
    @Test func aSharedStringIsChargedEachTime() throws {
        let same = String(repeating: "s", count: 4)
        let shared = [Prop(name: "labels", value: .list(Array(repeating: .scalar(.string(same)), count: 3))),
                      Prop(name: "values", value: .list(Array(repeating: .scalar(.number(1)), count: 3)))]
        let pair = try #require(Self.oraclePairs.first { $0.name == "shared string" })
        #expect(PieChartView.Budget.inputSize(shared) == pair.coreBytes)
    }

    /// Review finding 2: 2,700 nested elements sharing one 130,000-byte
    /// statement id. The id isn't measured, so the walk's memory doesn't grow
    /// with it, and the size is far below the core's.
    @Test func anElementsStatementIdIsNotMeasured() throws {
        func chain(_ id: String) -> [Prop] {
            var element = Element(typeName: "Box", props: [], partial: false, hasDynamicProps: false, statementId: id)
            for _ in 1..<2_700 {
                element = Element(typeName: "Box", props: [Prop(name: "child", value: .element(element))],
                                  partial: false, hasDynamicProps: false, statementId: id)
            }
            return [Prop(name: "labels", value: .list([.element(element)]))]
        }
        func inUse() -> Int {
            var stats = malloc_statistics_t()
            malloc_zone_statistics(nil, &stats)
            return stats.size_in_use
        }
        let long = chain(String(repeating: "i", count: 130_000))
        let short = chain("i")
        var frames = (long: 0, short: 0)
        let size = PieChartView.Budget.inputSize(long) { frames.long = max(frames.long, $0) }
        #expect(size == PieChartView.Budget.inputSize(short) { frames.short = max(frames.short, $0) })
        #expect(size < PieChartView.Budget.inputCap)
        #expect(size < 2_700 * 130_000)
        #expect(frames.long == frames.short)
        #expect(frames.long <= 2_700 + 2)
        // Peak memory during the walk, above where it started, sampled every
        // 64 steps (the walk takes about 5,400); the least of three runs,
        // since other tests allocate too.
        var peaks: [Int] = []
        for _ in 0..<3 {
            let start = inUse()
            var peak = 0
            var step = 0
            _ = PieChartView.Budget.inputSize(long) { _ in
                step += 1
                if step % 64 == 0 { peak = max(peak, inUse() - start) }
            }
            peaks.append(max(peak, inUse() - start))
        }
        // Holding the id once per open element would be about 350 MB.
        #expect(peaks.min()! < 4 << 20, "\(peaks)")
    }

    /// The walk stops at the first unit past its cap: a 10 MB string costs
    /// one length read, and a string without contiguous UTF-8 is counted no
    /// further than the cap.
    @Test func theInputSizeStopsAtItsCap() {
        let cap = PieChartView.Budget.inputCap
        #expect(cap == 131_073)
        let native = String(repeating: "x", count: 10_000_000)
        #expect(native.utf8.withContiguousStorageIfAvailable { $0.count } == 10_000_000)
        var steps = 0
        #expect(PieChartView.Budget.inputSize([Prop(name: "labels", value: .scalar(.string(native)))]) { _ in steps += 1 } == cap)
        #expect(steps == 1)
        // An immutable NSString of UTF-16, bridged lazily: its UTF-8 isn't
        // contiguous, so its length is counted no further than the limit.
        let built = NSMutableString()
        for _ in 0..<1_000 { built.append(String(repeating: "é", count: 1_000)) }
        let foreign = NSString(string: built) as String
        print("bridged string has contiguous UTF-8:", foreign.utf8.withContiguousStorageIfAvailable({ _ in true }) ?? false)
        if foreign.utf8.withContiguousStorageIfAvailable({ $0.count }) == nil {
            #expect(PieChartView.Budget.utf8Length(foreign, limit: 100) == 101)
        } else {
            #expect(PieChartView.Budget.utf8Length(foreign, limit: 100) == 2_000_000)
        }
        #expect(PieChartView.Budget.utf8Length(String(repeating: "é", count: 1_000), limit: 100) == 2_000)
        #expect(PieChartView.Budget.inputSize([Prop(name: "labels", value: .scalar(.string(foreign)))]) == cap)
        #expect(PieChartView.Budget.inputSize(Self.pie(labels: [Self.doubled(PropValue.scalar(.string("a")), 40)], values: []).props) == cap)
        #expect(PieChartView.Budget.inputSize(Self.pie(labels: [.scalar(Self.doubled(JSONValue.string("a"), 40))], values: []).props) == cap)
    }

    /// The limits leave room for a large but ordinary label.
    @Test func pieLabelsWithinTheLimitAreNamed() throws {
        let label = Self.doubled(PropValue.scalar(.string("a")), 10)
        let chart = try PieChartView(PropReader(element: Self.pie(labels: [label, .scalar(.string(String(repeating: "y", count: 500_000)))],
                                                                values: [.scalar(.number(1)), .scalar(.number(2))])))
        #expect(chart.slices.map(\.series) == [Array(repeating: "a", count: 1 << 10).joined(separator: ","), String(repeating: "y", count: 500_000)])
        let one = Self.slice(.scalar(.string("A")), .scalar(.array([Self.doubled(JSONValue.string(" 3 "), 0)])))
        #expect(try PieChartView(PropReader(element: Self.pie(labels: [one], values: []))).slices.map(\.value) == [3])
    }

    // MARK: #221 fix round: every path charges what it walks

    nonisolated static func text(_ count: Int, _ fill: Character = "x") -> PropValue {
        .scalar(.string(String(repeating: fill, count: count)))
    }

    nonisolated static func bareSlice(_ props: [Prop]) -> PropValue {
        .element(Element(typeName: "Slice", props: props, partial: false, hasDynamicProps: false))
    }

    nonisolated struct PathCase: Sendable, CustomTestStringConvertible {
        let name: String
        let labels: [PropValue]
        let values: [PropValue]
        /// Past the limit through this path alone: the other dimension is unlimited.
        let over: (steps: Int, bytes: Int)
        /// The same input within a limit, so the fixture is otherwise drawable.
        let within: (steps: Int, bytes: Int)
        var testDescription: String { name }
    }

    nonisolated static let pathCases: [PathCase] = {
        let one: [PropValue] = [.scalar(.number(1))]
        let shared = text(1_000)
        let padded = PropValue.scalar(.string(" 7" + String(repeating: " ", count: 998)))
        let max = Int.max
        return [
            // 1,000 for the list, 2 for each empty label's String.
            PathCase(name: "values path: the labels list", labels: Array(repeating: .scalar(.string("")), count: 1_000), values: one,
                     over: (2_999, max), within: (3_000, max)),
            PathCase(name: "values path: a shared label string", labels: Array(repeating: shared, count: 100), values: one,
                     over: (max, 99_999), within: (max, 100_000)),
            PathCase(name: "values path: a shared label list", labels: [doubled(PropValue.scalar(.string("")), 10)], values: one,
                     over: (5_000, max), within: (100_000, max)),
            PathCase(name: "legacy path: the labels list", labels: Array(repeating: .scalar(.string("")), count: 1_000), values: [],
                     over: (999, max), within: (1_000, max)),
            PathCase(name: "legacy path: looking up a slice's props",
                     labels: [bareSlice(Array(repeating: Prop(name: "x", value: .scalar(.null)), count: 10_000))], values: [],
                     over: (10_000, max), within: (10_001, max)),
            PathCase(name: "legacy path: a missing category", labels: Array(repeating: bareSlice([]), count: 100), values: [],
                     over: (max, 899), within: (max, 900)),
            PathCase(name: "legacy path: a shared category string",
                     labels: Array(repeating: slice(shared, .scalar(.number(1))), count: 100), values: [],
                     over: (max, 99_999), within: (max, 100_000)),
            PathCase(name: "legacy path: a shared category list",
                     labels: [slice(doubled(PropValue.scalar(.string("")), 10), .scalar(.number(1)))], values: [],
                     over: (5_000, max), within: (100_000, max)),
            PathCase(name: "legacy path: a shared value string, read as a number",
                     labels: Array(repeating: slice(.scalar(.string("c")), padded), count: 100), values: [],
                     over: (50_000, max), within: (200_000, max)),
            PathCase(name: "legacy path: a value list of one shared string",
                     labels: Array(repeating: slice(.scalar(.string("c")), .list([padded])), count: 100), values: [],
                     over: (50_000, max), within: (500_000, max)),
            PathCase(name: "legacy path: a value array of one shared string",
                     labels: Array(repeating: slice(.scalar(.string("c")), .scalar(.array([.string(" 7" + String(repeating: " ", count: 998))]))),
                                    count: 100), values: [],
                     over: (50_000, max), within: (500_000, max)),
        ]
    }()

    /// Each path from props to a drawn slice is charged, and a fixture goes
    /// past the limit through that path alone.
    @Test(arguments: pathCases)
    func everyPiePathChargesWhatItWalks(_ path: PathCase) throws {
        var over = PieChartView.Budget(steps: path.over.steps, bytes: path.over.bytes)
        #expect(throws: PropReader.Unusable.self) { try PieChartView.points(labels: path.labels, values: path.values, &over) }
        var within = PieChartView.Budget(steps: path.within.steps, bytes: path.within.bytes)
        #expect(throws: Never.self) { try PieChartView.points(labels: path.labels, values: path.values, &within) }
    }

    /// At the core's ceilings, slices that share one long value string are
    /// refused: each read is charged its bytes as steps.
    @Test func pieSlicesSharingALongValueStringAreUnusable() throws {
        let value = PropValue.scalar(.string(" 7" + String(repeating: " ", count: (1 << 16) - 2)))
        let element = Self.pie(labels: Array(repeating: Self.bareSlice([Prop(name: "value", value: value)]), count: 1_100), values: [])
        #expect(PieChartView.Budget(element.props).steps == 64_000_000)
        #expect(throws: PropReader.Unusable.self) { try PieChartView(PropReader(element: element)) }
        // A thousandth as many draw.
        let few = Self.pie(labels: Array(repeating: Self.bareSlice([Prop(name: "value", value: value)]), count: 2), values: [])
        #expect(try PieChartView(PropReader(element: few)).slices.map(\.value) == [7, 7])
    }

    // MARK: #221 fix round: every number follows one rule

    nonisolated struct NumberCase: Sendable, CustomTestStringConvertible {
        let name: String
        let element: Element
        let drawsNothing: Bool
        let values: [Double]
        var testDescription: String { name }
    }

    nonisolated static func bench(_ value: Double) -> Element {
        func benchSlice(_ category: String, _ value: Double) -> PropValue {
            .element(Element(typeName: "Slice", props: [Prop(name: "category", value: .scalar(.string(category))),
                                                       Prop(name: "value", value: .scalar(.number(value)))],
                             partial: false, hasDynamicProps: false))
        }
        return Element(typeName: "PieChart", props: [Prop(name: "slices", value: .list([benchSlice("A", 2), benchSlice("B", value)]))],
                       partial: false, hasDynamicProps: false)
    }

    nonisolated static let numberCases: [NumberCase] = {
        let a = PropValue.scalar(.string("A")), b = PropValue.scalar(.string("B"))
        func values(_ n: Double) -> Element { pie(labels: [a, b], values: [.scalar(.number(2)), .scalar(.number(n))]) }
        func legacy(_ v: PropValue) -> Element { pie(labels: [slice(a, .scalar(.number(2))), slice(b, v)], values: []) }
        var cases: [NumberCase] = []
        for (sign, n) in [("+", Double.infinity), ("-", -Double.infinity)] {
            cases += [
                NumberCase(name: "values path: \(sign)infinity", element: values(n), drawsNothing: true, values: [2, n]),
                NumberCase(name: "legacy path: \(sign)infinity number", element: legacy(.scalar(.number(n))), drawsNothing: true, values: [2, n]),
                NumberCase(name: "legacy path: \(sign)Infinity string", element: legacy(.scalar(.string("\(sign)Infinity"))),
                           drawsNothing: true, values: [2, n]),
                NumberCase(name: "legacy path: \(sign)Infinity in a list of one",
                           element: legacy(.list([.scalar(.string("\(sign)Infinity"))])), drawsNothing: true, values: [2, n]),
                NumberCase(name: "legacy path: \(sign)Infinity in an array of one",
                           element: legacy(.scalar(.array([.string("\(sign)Infinity")]))), drawsNothing: true, values: [2, n]),
                NumberCase(name: "bench path: \(sign)infinity", element: bench(n), drawsNothing: true, values: [2, n]),
            ]
        }
        cases += [
            NumberCase(name: "values path: NaN", element: values(.nan), drawsNothing: false, values: [2, 0]),
            NumberCase(name: "legacy path: NaN number", element: legacy(.scalar(.number(.nan))), drawsNothing: false, values: [2, 0]),
            NumberCase(name: "legacy path: NaN string", element: legacy(.scalar(.string("NaN"))), drawsNothing: false, values: [2, 0]),
            NumberCase(name: "legacy path: NaN in a list of one", element: legacy(.list([.scalar(.string("NaN"))])),
                       drawsNothing: false, values: [2, 0]),
            NumberCase(name: "bench path: NaN", element: bench(.nan), drawsNothing: false, values: [2, 0]),
        ]
        return cases
    }()

    /// Wherever a number enters the pie, infinity makes it draw nothing and
    /// NaN counts as zero; nothing turns infinity into zero.
    @Test(arguments: numberCases)
    func everyPieNumberFollowsOneRule(_ number: NumberCase) throws {
        let chart = try PieChartView(PropReader(element: number.element))
        #expect(chart.drawsNothing == number.drawsNothing)
        #expect(chart.slices.map(\.value) == number.values)
        let drawn = ImageRenderer(content: VStack(spacing: 0) {
            Color.red.frame(width: 8, height: 8)
            ElementView(element: number.element)
        }).cgImage?.dataProvider?.data as Data?
        #expect((drawn == (try nothing())) == number.drawsNothing)
    }
}

extension NativeUITests {
    @Suite @MainActor struct ReactUITablePages {
        private struct PageButton: PrimitiveButtonStyle {
            @Environment(\.isEnabled) private var enabled
            let observe: (@escaping () -> Void) -> Void

            func makeBody(configuration: Configuration) -> some View {
                if enabled { observe { configuration.trigger() } }
                return Button(configuration).buttonStyle(.bordered)
            }
        }

        @Test func lastPageKeepsItsNestedButtonsAction() async throws {
            let library = try await importedLibrary("react-ui")
            let live = try LiveProgram(library: library)
            let cells = Array(repeating: #""first page""#, count: 10) + [#"Button("Pick", @Set($picked, 1))"#]
            try await live.show(response: "$picked = 0\nroot = Table([Col(\"Choice\", [\(cells.joined(separator: ","))])])", streaming: false)
            // On the first page the only enabled button is Next page.
            var next: (() -> Void)?
            let window = await Window(live, component: { element, path in
                guard element.typeName == "Table", let table = NativeComponents.view(for: element, path: path) else { return nil }
                return AnyView(table.buttonStyle(PageButton { next = $0 }))
            })
            defer { window.close() }
            let goToNextPage = try #require(next)
            goToNextPage()
            await window.settle()
            try await window.click("/columns/0/data/10")
            #expect(live.value(of: "$picked") == .number(1))
        }
    }
}
