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

extension NativeUITests {
    @Suite @MainActor struct StackControlSizing {
        @Test(.requiresDisplay, .enabled("display asleep, no frames") { @MainActor in
            NSScreen.screens.isEmpty || CGDisplayIsAsleep(CGMainDisplayID()) == 0
        }, arguments: ["default", "stretch", "start"])
        func controlsFollowColumnAlignment(_ alignment: String) async throws {
            try await checkColumn(alignment)
        }

        private func checkColumn(_ alignment: String) async throws {
            let library = try await importedLibrary("react-ui")
            let spec = try read("conformance/prompts/react-ui-schema.json")
            let live = try LiveProgram(library: library, promptSpec: spec)
            let alignProp = alignment == "default" ? "" : ", \"\(alignment)\""
            let step = try await Core().parseOneShot("""
            root = Stack([Button("Go"), Select("Choice", [SelectItem("a", "A")]), filled, empty, tabs], "column", "s"\(alignProp))
            $day = "2026-11-17"
            filled = DatePicker("Filled", "single", null, $day)
            empty = DatePicker("Empty")
            tabs = Tabs([TabItem("one", "One", []), TabItem("two", "Two", [])])
            """, library: library)
            try live.show(step)
            try #require(live.errors.isEmpty, "\(live.errors.map(\.message))")
            let contentRect = CGRect(x: 60, y: 60, width: 500, height: 240)
            let window = NSWindow(contentRect: contentRect, styleMask: [.titled], backing: .buffered, defer: false)
            window.isReleasedWhenClosed = false
            defer { window.close() }
            let host = NSHostingView(rootView: ElementView(live: live)
                .environment(\.accessibilityEnabled, true)
                .environment(\.timeZone, .gmt)
                .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .topLeading))
            window.contentView = host
            window.orderFrontRegardless()
            await layoutOnMainQueue(host)

            let wide = try controlFrames(in: host, window: window)
            window.setContentSize(CGSize(width: 360, height: 240))
            await layoutOnMainQueue(host)
            let narrow = try controlFrames(in: host, window: window)
            for name in wide.keys.sorted() {
                let first = try #require(wide[name])
                let second = try #require(narrow[name])
                print("Stack \(alignment), \(name): \(first) at 500 pt → \(second) at 360 pt")
                if alignment == "start" {
                    #expect(first == second, "\(name) keeps its natural frame as the column resizes")
                    #expect(first.width > 0 && first.maxX < 360, "\(name) fits at the start")
                    if name != "filled date editor" { #expect(first.minX == 0) }
                } else {
                    #expect(first.minX == 0 && first.width == 500, "\(name) fills the wider column")
                    #expect(second.minX == 0 && second.width == 360, "\(name) fills the resized column")
                }
            }

            let date = try #require(views(in: host).compactMap { $0 as? NSDatePicker }.first)
            date.dateValue = try #require(ISO8601DateFormatter().date(from: "2026-11-19T00:00:00Z"))
            #expect(date.sendAction(date.action, to: date.target))
            #expect(live.failure == nil)
            #expect(live.value(of: "$day") == .string("2026-11-19T00:00:00.000Z"))
        }

        private func views(in host: NSView) -> [NSView] {
            var pending = host.subviews
            var views: [NSView] = []
            while let view = pending.popLast() {
                views.append(view)
                pending.append(contentsOf: view.subviews)
            }
            return views
        }

        private func controlFrames(in host: NSView, window: NSWindow) throws -> [String: CGRect] {
            var controls: [NSAccessibility.Role: CGRect] = [:]
            var pending = [host as AnyObject]
            while let node = pending.popLast() {
                if let role = node.accessibilityRole?(),
                   role == .button || role == .popUpButton,
                   let rect = node.accessibilityFrame?() {
                    controls[role] = host.convert(window.convertFromScreen(rect), from: nil)
                }
                pending.append(contentsOf: (node.accessibilityChildren?() ?? []).map { $0 as AnyObject })
            }
            let native = views(in: host)
            let date = try #require(native.compactMap { $0 as? NSDatePicker }.first)
            let empty = try #require(native.compactMap { $0 as? NSTextField }.first { $0.placeholderString == "Empty" })
            let tabs = try #require(native.compactMap { $0 as? NSSegmentedControl }.first)
            return [
                "button": try #require(controls[.button]),
                "select trigger": try #require(controls[.popUpButton]),
                "filled date editor": date.convert(date.bounds, to: host),
                "empty date editor": empty.convert(empty.bounds, to: host),
                "segmented picker": tabs.convert(tabs.bounds, to: host),
            ]
        }
    }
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

    private func piePicture(_ source: String, width: CGFloat, scheme: ColorScheme = .light) async throws -> NSBitmapImageRep {
        let step = try await Core().parseOneShot(source, library: importedLibrary("react-ui"))
        let root = try #require(step.result.root)
        // Include space outside the chart so overflowing paint is observable.
        let renderer = ImageRenderer(content: ElementView(element: root).padding(8).environment(\.colorScheme, scheme))
        renderer.proposedSize = ProposedViewSize(width: width + 16, height: nil)
        renderer.scale = 4
        return NSBitmapImageRep(cgImage: try #require(renderer.cgImage))
    }

    @Test(arguments: ["pie", "donut"], [ColorScheme.light, .dark])
    func semiCircularPieRecordsItsFrameAndSliceAngles(_ variant: String, _ scheme: ColorScheme) async throws {
        let picture = try await piePicture(
            "root = PieChart([\"Plum\", \"Peach\"], [1, 2], \"\(variant)\", \"semiCircular\")", width: 240, scheme: scheme
        )
        // Upstream: plot 240 × 130, center (120, 120), radius 108, then a
        // 20-point gap and two 32-point legend rows.
        #expect(picture.pixelsWide == 256 * 4)
        #expect(picture.pixelsHigh == 230 * 4)

        func pixel(_ x: CGFloat, _ y: CGFloat) throws -> NSColor {
            try #require(picture.colorAt(x: Int((x + 8) * 4), y: Int((y + 8) * 4)))
        }
        func sector(_ angle: Double, radius: Double = 103) throws -> NSColor {
            let radians = angle * .pi / 180
            return try pixel(120 + sin(radians) * radius, 120 - cos(radians) * radius)
        }
        let peach = try sector(0)
        let plum = try sector(60)
        #expect(peach.alphaComponent == 1)
        #expect(plum.alphaComponent == 1)
        #expect(peach != plum)
        // Upstream sorts by descending value, so the 2/3 slice goes from
        // -90° to 30°, and the 1/3 slice goes from 30° to 90°.
        #expect(try sector(-89) == peach)
        #expect(try sector(29) == peach)
        #expect(try sector(31) == plum)
        #expect(try sector(89) == plum)
        #expect(try sector(-91).alphaComponent == 0)
        #expect(try sector(91).alphaComponent == 0)
        #expect(try pixel(120, 11).alphaComponent == 0)
        #expect(try pixel(120, 13) == peach)
        #expect(try pixel(120, 109).alphaComponent == (variant == "donut" ? 0 : 1))
        if variant == "donut" {
            let track = try sector(0, radius: 80)
            // Allow one 8-bit alpha step for rasterization.
            #expect(abs(track.alphaComponent - 0.04) <= 1.0 / 255)
            let base: CGFloat = scheme == .dark ? 1 : 0
            #expect(track.redComponent == base)
            #expect(track.greenComponent == base)
            #expect(track.blueComponent == base)
            #expect(track == (try sector(60, radius: 80)))
            // Two 0.5° pads leave 179° of sweep for the values. The
            // center of the gap is -90° + 179° × 2/3 + 0.5°.
            let gap = 29 + 5.0 / 6
            #expect(try sector(gap).alphaComponent == 0)
            #expect(try sector(gap, radius: 80).alphaComponent == 0)
            #expect(try sector(0, radius: 27).alphaComponent == 0)
            #expect(try sector(0, radius: 28) == track)
        } else {
            #expect(try sector(0, radius: 80) == peach)
        }
        #expect(try pixel(24, 166) == peach)
        #expect(try pixel(24, 198) == plum)
    }

    @Test func semiCircularPieMovesItsLegendBesideThePlotAtFourHundredPoints() async throws {
        let picture = try await piePicture(
            #"root = PieChart(["Plum", "Peach"], [1, 2], "pie", "semiCircular")"#, width: 400
        )
        // Two 190-point columns with a 20-point gap, vertically centered in
        // the 296-point row. The plot's center is at (95, 190.5).
        #expect(picture.pixelsWide == 416 * 4)
        #expect(picture.pixelsHigh == 312 * 4)
        func pixel(_ x: CGFloat, _ y: CGFloat) throws -> NSColor {
            try #require(picture.colorAt(x: Int((x + 8) * 4), y: Int((y + 8) * 4)))
        }
        let peach = try pixel(95, 115)
        #expect(peach.alphaComponent == 1)
        #expect(try pixel(95, 104).alphaComponent == 0)
        #expect(try pixel(95, 106) == peach)
        #expect(try pixel(95, 189) == peach)
        #expect(try pixel(95, 191).alphaComponent == 0)
        #expect(try pixel(234, 132) == peach)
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
