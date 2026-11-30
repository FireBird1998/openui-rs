import AppKit
import Charts
import Foundation
import OpenUINative
import SwiftUI
import Testing

@Suite @MainActor struct SeriesChartDrawingTests {
    // Keep these programs usable as OpenUICompose fixtures when it draws charts.
    private static let line = #"""
        root = LineChart(["A", "B", "C"], [Series("Trend", [2, 8, 2]), Series("Target", [-3, -3, -3])])
        """#
    private static let bars = #"""
        root = BarChart(["A", "B", "C"], [Series("Trend", [8, 4, 6]), Series("Target", [3, -4, 2])])
        """#
    private static let signedBars = #"""
        root = BarChart(["A", "B"], [Series("Trend", [8, -4])])
        """#

    @Test func lineDefaultsToMonotoneXWithATwoPointStroke() async throws {
        let picture = try await picture(Self.line)
        let x = try picture.x("A") + (picture.x("B") - picture.x("A")) / 2
        let start = try picture.y(2)
        let end = try picture.y(8)
        let painted = try #require(picture.column(x, between: end...start, ink: .blue))
        let y = (painted.lowerBound + painted.upperBound) / 2
        // D3 monotone-X uses slope 1.5 times the secant at A and zero at B.
        let expected = try picture.y(6.125)
        let linear = (start + end) / 2
        print("Line midpoint \(y), upstream \(expected), linear \(linear)")
        #expect(abs(y - expected) < 1)

        let target = try picture.y(-3)
        let stroke = try #require(picture.column(x, between: (target - 5)...(target + 5), ink: .red))
        let width = stroke.upperBound - stroke.lowerBound
        print("Line stroke \(width) pt")
        #expect(abs(width - 2) <= Picture.pixel)
    }

    @Test func barsDefaultToGroupsSharingTheZeroLine() async throws {
        let picture = try await picture(Self.bars)
        let left = try picture.x("A")
        let right = try picture.x("B")
        let firstBand = (left - (right - left) / 2 + 1)...((left + right) / 2 - 1)
        let y = try picture.y(1.5)
        let blue = picture.row(y, between: firstBand, ink: .blue)
        let red = picture.row(y, between: firstBand, ink: .red)
        print("Bar spans above zero in first band, blue \(String(describing: blue)), red \(String(describing: red))")
        #expect(try #require(blue).upperBound < #require(red).lowerBound)

        let stacked = try await self.picture(String(Self.bars.dropLast()) + #", "stacked")"#)
        let join = try stacked.x("A")
        #expect(stacked.hasInk(at: CGPoint(x: join, y: try stacked.y(1.5)), .blue))
        #expect(stacked.hasInk(at: CGPoint(x: join, y: try stacked.y(9)), .red))
    }

    @Test func barsRoundTheirPositiveAndNegativeTipsByFourPoints() async throws {
        let picture = try await picture(Self.signedBars)
        let zero = try picture.y(0)
        for (label, value, direction) in [("A", 8.0, 1.0), ("B", -4.0, -1.0)] {
            let center = try picture.x(label)
            let tip = try picture.y(value)
            let band = (center - 60)...(center + 60)
            let body = try #require(picture.row((tip + zero) / 2, between: band, ink: .blue))
            let end = try #require(picture.row(tip + direction * 0.5, between: band, ink: .blue))
            let base = try #require(picture.row(zero - direction * 0.5, between: band, ink: .blue))
            let leftInset = end.lowerBound - body.lowerBound
            let rightInset = body.upperBound - end.upperBound
            print("Bar \(label) tip insets \(leftInset), \(rightInset) pt at 0.5 pt from the end")
            // The circular corner cuts about 2.1 points off each side half
            // a point from the tip. Its extent reaches 4 points down the side.
            #expect((1.75...2.625).contains(leftInset))
            #expect((1.75...2.625).contains(rightInset))
            #expect(base == body)
            let shoulder = try #require(picture.row(tip + direction * 4.5, between: band, ink: .blue))
            #expect(shoulder == body)
        }

        let short = try await self.picture(#"root = BarChart(["A", "B"], [Series("Trend", [0.2, 8])])"#)
        let center = try short.x("A")
        let range = (center - 60)...(center + 60)
        let tip = try short.y(0.2)
        let baseline = try short.y(0)
        try #require((1..<7).contains(baseline - tip))
        let atTip = try #require(short.row(tip + 0.25, between: range, ink: .blue))
        let atBase = try #require(short.row(baseline - 0.5, between: range, ink: .blue))
        print("Short bar tip \(atTip), base \(atBase), height \(baseline - tip) pt")
        #expect(atTip == atBase)
    }

    @Test func lineAndBarDrawTheHorizontalGridAndSeriesLegend() async throws {
        for source in [Self.line, Self.bars] {
            let picture = try await picture(source)
            let plot = picture.record.plot
            let zero = try picture.y(0)
            let gridProbe = (plot.minX + 6)...(plot.minX + 24)
            let zeroPaint = picture.gridSamples(at: zero, between: gridProbe)
            let grid = try #require(picture.horizontalGridRow(between: gridProbe, excluding: zero))
            let dashPaint = picture.gridSamples(at: grid, between: gridProbe)
            let verticalInk = picture.verticalGrid(at: try picture.x("A") + (picture.x("B") - picture.x("A")) / 2)
            let legend = picture.legendColours()
            print("Chart grid zero \(zeroPaint), dashed \(dashPaint), vertical span \(verticalInk), legend \(legend)")
            #expect(zeroPaint == 19)
            #expect((6...13).contains(dashPaint))
            #expect(verticalInk < 12)
            #expect(legend == Set([.blue, .red]))
        }
    }

    private func picture(_ source: String) async throws -> Picture {
        var root = URL(fileURLWithPath: #filePath)
        for _ in 0..<5 { root.deleteLastPathComponent() }
        let schema = try String(contentsOf: root.appendingPathComponent("conformance/imported/schemas/react-ui.json"),
                                encoding: .utf8)
        let core = Core()
        let step = try await core.parseOneShot(source, library: core.library(schema: schema))
        #expect(step.result.meta.errors.isEmpty)
        let element = try #require(step.result.root)
        let record = Plot()
        let drawing = ElementDrawing(chrome: { view, _, _ in
            AnyView(view.chartOverlay { proxy in
                GeometryReader { bounds in
                    let _ = record.read(proxy, in: bounds)
                    Color.clear
                }
            })
        }, fallback: { element, _ in
            Issue.record("Unexpected fallback for \(element.typeName)")
            return AnyView(EmptyView())
        })
        let view = ElementView(element: element)
            .environment(\.elementDrawing, drawing)
            .chartForegroundStyleScale(["Trend": Color.blue, "Target": Color.red])
            .environment(\.colorScheme, .light)
            .frame(width: 360, height: 260)
        let renderer = ImageRenderer(content: view)
        renderer.scale = 1 / Picture.pixel
        let image = try #require(renderer.cgImage)
        try #require(!record.plot.isEmpty)
        return Picture(bitmap: NSBitmapImageRep(cgImage: image), record: record)
    }

    @MainActor private final class Plot {
        var plot = CGRect.zero
        var xs: [String: CGFloat] = [:]
        var ys: [Double: CGFloat] = [:]

        func read(_ proxy: ChartProxy, in bounds: GeometryProxy) {
            guard let anchor = proxy.plotFrame else { return }
            plot = bounds[anchor]
            for label in ["A", "B", "C"] {
                xs[label] = proxy.position(forX: label).map { plot.minX + $0 }
            }
            for value in [-4.0, -3, 0, 0.2, 1.5, 2, 6.125, 8, 9] {
                ys[value] = proxy.position(forY: value).map { plot.minY + $0 }
            }
        }
    }

    private enum Ink { case blue, red }

    @MainActor private struct Picture {
        static let pixel: CGFloat = 0.125
        let bitmap: NSBitmapImageRep
        let record: Plot

        func x(_ label: String) throws -> CGFloat { try #require(record.xs[label]) }
        func y(_ value: Double) throws -> CGFloat { try #require(record.ys[value]) }

        private func color(_ x: Int, _ y: Int) -> NSColor? {
            guard (0..<bitmap.pixelsWide).contains(x), (0..<bitmap.pixelsHigh).contains(y) else { return nil }
            return bitmap.colorAt(x: x, y: y)?.usingColorSpace(.sRGB)
        }

        private func ink(_ x: Int, _ y: Int) -> Ink? {
            guard let c = color(x, y), c.alphaComponent > 0.5 else { return nil }
            if c.blueComponent > c.redComponent + 0.3 { return .blue }
            if c.redComponent > c.blueComponent + 0.3 { return .red }
            return nil
        }

        func hasInk(at point: CGPoint, _ ink: Ink) -> Bool {
            self.ink(Int(point.x / Self.pixel), Int(point.y / Self.pixel)) == ink
        }

        private func span(_ limits: ClosedRange<CGFloat>, matching: (Int) -> Bool) -> ClosedRange<CGFloat>? {
            let range = Int((limits.lowerBound / Self.pixel).rounded(.up))...Int(limits.upperBound / Self.pixel)
            guard let first = range.first(where: matching), let last = range.last(where: matching) else { return nil }
            return (CGFloat(first) * Self.pixel)...(CGFloat(last + 1) * Self.pixel)
        }

        func row(_ y: CGFloat, between limits: ClosedRange<CGFloat>, ink: Ink) -> ClosedRange<CGFloat>? {
            span(limits) { self.ink($0, Int(y / Self.pixel)) == ink }
        }

        func column(_ x: CGFloat, between limits: ClosedRange<CGFloat>, ink: Ink) -> ClosedRange<CGFloat>? {
            span(limits) { self.ink(Int(x / Self.pixel), $0) == ink }
        }

        private func hasGrid(at x: CGFloat, y: CGFloat) -> Bool {
            let ix = Int(x / Self.pixel)
            let iy = Int(y / Self.pixel)
            return (-1...1).contains { offset in
                guard let c = color(ix, iy + offset), ink(ix, iy + offset) == nil else { return false }
                return c.alphaComponent > 0.025
            }
        }

        func gridSamples(at y: CGFloat, between limits: ClosedRange<CGFloat>) -> Int {
            (Int(limits.lowerBound)...Int(limits.upperBound)).count { hasGrid(at: CGFloat($0), y: y) }
        }

        func horizontalGridRow(between limits: ClosedRange<CGFloat>, excluding zero: CGFloat) -> CGFloat? {
            let ys = Int(record.plot.minY + 4)..<Int(record.plot.maxY - 4)
            return ys.lazy.map(CGFloat.init).first {
                abs($0 - zero) > 2 && gridSamples(at: $0, between: limits) >= 6
            }
        }

        func verticalGrid(at x: CGFloat) -> Int {
            (Int(record.plot.minY + 4)..<Int(record.plot.maxY - 4)).count { hasGrid(at: x, y: CGFloat($0)) }
        }

        func legendColours() -> Set<Ink> {
            var colours: Set<Ink> = []
            let ys = Int(record.plot.maxY.rounded(.up))..<Int(CGFloat(bitmap.pixelsHigh) * Self.pixel)
            for y in ys {
                for x in 0..<100 {
                    if let ink = ink(Int(CGFloat(x) / Self.pixel), Int(CGFloat(y) / Self.pixel)) { colours.insert(ink) }
                }
            }
            return colours
        }
    }
}
