import AppKit
import Darwin
@testable import OpenUIIntelligentUI
@testable import OpenUINative
import SwiftUI
import Testing

@Suite @MainActor struct RadarRadialScaleTests {
    private var full: Bool { ProcessInfo.processInfo.environment["OPENUI_POLAR_CHART_ABSOLUTE_MAX"] == "1" }

    @Test(arguments: ["radar", "radial"])
    func streamingEveryByteProducesTheSamePaintAsTheWholeProgram(kind: String) async throws {
        let source = #"root = Chart("\#(kind)", [{n:"A\u0301",v:4,b:6},{n:"A\u0301",v:"2"},{n:"\u6771\n",v:-1}], "n", ["v","b"])"#
        let library = try await Core().intelligentUILibrary()
        let live = try LiveProgram(library: library)
        try await live.show(response: "", streaming: true)
        func draw(_ program: LiveProgram) throws -> NSBitmapImageRep {
            try render(ElementView(live: program).frame(width: 320, height: 460, alignment: .top))
        }
        _ = try draw(live)
        for byte in source.utf8 {
            try await live.append(response: String(decoding: [byte], as: UTF8.self), streaming: true)
            try await live.showResponse(streaming: true)
            _ = try draw(live)
        }
        let completedPreview = try draw(live)
        try await live.showResponse(streaming: false)
        let settled = try draw(live)
        let whole = try LiveProgram(library: library)
        try await whole.show(response: source, streaming: false)
        let expected = try draw(whole)
        let centerX = expected.pixelsWide / 2
        #expect((54..<104).contains { y in
            guard let pixel = expected.colorAt(x: centerX, y: y)?.usingColorSpace(.sRGB) else { return false }
            return pixel.alphaComponent > 0.5 && pixel.blueComponent - pixel.redComponent > 0.12
        }, "Expected series paint above the legend")
        func pixels(_ bitmap: NSBitmapImageRep) throws -> Data {
            try Data(bytes: #require(bitmap.bitmapData), count: bitmap.bytesPerRow * bitmap.pixelsHigh)
        }
        #expect(try pixels(settled) == pixels(expected))
        #expect(try pixels(completedPreview) == pixels(expected))
    }

    @Test func sparseRadarDrawsOneCellAcrossManyRowsAndSeries() throws {
        let count = full ? 65_536 : 4_096
        let start = ContinuousClock.now
        let keys = (0..<count).map { JSONValue.string("series\($0)") }
        var rows: [JSONValue] = [.object([("label", .string("A")), ("series0", .number(1))])]
        rows.append(contentsOf: repeatElement(.object([("label", .string("B"))]), count: count - 1))
        let element = try Element(json: chart(type: "radar", rows: rows, keys: keys))
        let drawing = ContinuousClock.now
        let view = IntelligentChart(element: element).frame(width: 320, height: 340, alignment: .top)
        let bitmap = try render(view)
        let colour = try #require(bitmap.colorAt(x: 160, y: 80)?.usingColorSpace(.sRGB))
        #expect(colour.alphaComponent > 0.65 && colour.blueComponent - colour.redComponent > 0.15)
        metrics("\(count) radar rows and keys with one cell", start: start, drawing: drawing)
    }

    @Test func manyRadialBarsReachTheCanvasFromAnAdmittedToolResult() async throws {
        let count = full ? 100_000 : 4_096
        let start = ContinuousClock.now
        let note = String(repeating: "x", count: 40)
        let keys: [JSONValue] = [.string("value")]
        func row(_ index: Int, note: String) -> JSONValue {
            .object([("label", .string("Row \(index)")), ("value", .number(Double(index % 7 + 1))),
                     ("note", .string(note))])
        }
        var rows = (0..<count).map { row($0, note: note) }
        if full {
            let size = chart(type: "radial", rows: rows, keys: keys).compact.utf8.count
            let remaining = 8_388_606 - size
            try #require(remaining >= 0)
            rows.removeLast()
            rows.append(row(count - 1, note: note + String(repeating: "x", count: remaining)))
        }
        let payload = chart(type: "radial", rows: rows, keys: keys)
        let size = payload.compact.utf8.count
        if full { try #require(size == 8_388_606) }

        let live = try LiveProgram(library: try await Core().intelligentUILibrary())
        let funding = String(repeating: "a", count: full ? 132_000 : 0)
        try live.attachToolProvider { _, _ in payload }
        try await live.show(response: """
        q = Query("chart", {})
        root = q == "\(funding)" ? Chart("radial", []) : q
        """, streaming: false)
        let deadline = ContinuousClock.now + .seconds(180)
        while live.root == nil, live.queries.errors.isEmpty, ContinuousClock.now < deadline {
            try await Task.sleep(for: .milliseconds(20))
        }
        try #require(live.queries.errors.isEmpty)
        try #require(!live.sizeLimited && !live.depthLimited)
        let element = try #require(live.root)
        guard case let .list(actualRows)? = element.prop("data") else {
            Issue.record("The query did not return a Chart")
            return
        }
        try #require(actualRows.count == count)
        let drawing = ContinuousClock.now
        let bitmap = try render(ElementView(live: live).frame(width: 320, height: 320, alignment: .top))
        #expect((60..<110).contains { y in
            guard let paint = bitmap.colorAt(x: 157, y: y)?.usingColorSpace(.sRGB) else { return false }
            return paint.alphaComponent > 0.65 &&
                max(paint.redComponent, paint.greenComponent, paint.blueComponent) -
                min(paint.redComponent, paint.greenComponent, paint.blueComponent) > 0.15
        })
        metrics("\(count) radial bars from a \(size)-byte tool result", start: start, drawing: drawing)
    }

    private func chart(type: String, rows: [JSONValue], keys: [JSONValue]) -> JSONValue {
        .object([
            ("type", .string("element")), ("typeName", .string("Chart")),
            ("props", .object([("type", .string(type)), ("x", .string("label")),
                               ("series", .array(keys)), ("data", .array(rows))])),
            ("partial", .bool(true)), ("hasDynamicProps", .bool(true)),
        ])
    }

    private func render(_ view: some View) throws -> NSBitmapImageRep {
        let image = try #require(ImageRenderer(content: view.intelligentUIMode(.light)).cgImage)
        return NSBitmapImageRep(cgImage: image)
    }

    private func metrics(_ name: String, start: ContinuousClock.Instant, drawing: ContinuousClock.Instant) {
        let end = ContinuousClock.now
        var usage = rusage()
        if getrusage(RUSAGE_SELF, &usage) == 0 {
            print("\(name): prepare \(start.duration(to: drawing)), draw \(drawing.duration(to: end)), " +
                  "total \(start.duration(to: end)), peak RSS \(usage.ru_maxrss) bytes")
        }
    }
}
