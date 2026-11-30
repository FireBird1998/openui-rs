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

    private struct ChartHeightCase: Sendable {
        let source: String
        let height: Int

        init(_ chart: String, height: Int? = nil) {
            let size = height.map { ", null, null, null, \($0)" } ?? ""
            source = #"root = \#(chart)(["May", "June"], [Series("Sales", [7, 3])]\#(size))"#
            self.height = height ?? 296
        }
    }

    private static let chartHeights = [
        ChartHeightCase("LineChart"), ChartHeightCase("LineChart", height: 144),
        ChartHeightCase("LineChart", height: 360),
        ChartHeightCase("BarChart"), ChartHeightCase("BarChart", height: 144),
        ChartHeightCase("BarChart", height: 360),
    ]

    @Test func cartesianChartsRenderAtTheirRecordedHeights() async throws {
        let core = Core()
        let library = try await importedLibrary("react-ui")
        for recorded in Self.chartHeights {
            let step = try await core.parseOneShot(recorded.source, library: library)
            let root = try #require(step.result.root)
            try #require(NativeComponents.view(for: root, path: "/") != nil)
            let renderer = ImageRenderer(content: ElementView(element: root))
            renderer.scale = 1
            renderer.proposedSize = ProposedViewSize(width: 500, height: nil)
            let image = try #require(renderer.cgImage, "\(recorded.source)")
            #expect(image.height == recorded.height, "\(recorded.source)")
        }
    }

    @Test(.requiresDisplay) func mountedCartesianChartsKeepTheirRecordedFrameHeights() async throws {
        let core = Core()
        let library = try await importedLibrary("react-ui")
        for recorded in Self.chartHeights {
            let live = try LiveProgram(library: library)
            try live.show(try await core.parseOneShot(recorded.source, library: library))
            var height: CGFloat?
            let window = await Window(live, component: { element, path in
                NativeComponents.view(for: element, path: path).map { view in
                    AnyView(view.onGeometryChange(for: CGFloat.self) { $0.size.height } action: { height = $0 }
                        .frame(height: 400))
                }
            })
            defer { window.close() }
            let drawn = try #require(height, "\(recorded.source)")
            #expect(drawn == CGFloat(recorded.height), "\(recorded.source)")
        }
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
