import AppKit
@testable import OpenUIIntelligentUI
import SwiftUI
import SwiftTestSupport
import Testing

@Suite(NativeTestWatchdog()) @MainActor struct RadarRadialDrawingTests {
    @Test func radarExampleKeepsTheOrderedSeriesColoursInTheLegendAndPlot() async throws {
        let image = try await picture(#"Chart("radar", [{month:"Jan",sales:3,cost:2},{month:"Feb",sales:5,cost:4}])"#)
        let chart = try image.rect("/children/0")
        let center = CGPoint(x: chart.midX, y: chart.minY + 150)
        try expectColour(1, at: center.offset(0, -53), in: image, nearby: 1)
        try expectColour(2, at: center.offset(0, -30), in: image, nearby: 1)
        try expectColour(1, at: center.offset(-43, 169), in: image, nearby: 5)
        try expectColour(2, at: center.offset(15, 169), in: image, nearby: 5)
    }

    @Test func radarLinesUseSignedSpokesAndLeaveTheInteriorClear() async throws {
        let image = try await picture(#"Chart("radar", [{x:"A",v:4,b:-3},{x:"A",v:-2,b:0},{x:"C",b:6},{x:"D",v:"2"},{x:"E",v:"Infinity"},{x:"F",v:"-Infinity"},{x:"G",v:"NaN"},{x:"H",v:0}], "x", ["v","b"])"#)
        let chart = try image.rect("/children/0")
        let center = CGPoint(x: chart.midX, y: chart.minY + 150)
        // Sample the middle of signed polygon segments, away from the grid and dots.
        try expectColour(1, at: center.offset(-12, -23), in: image, nearby: 1)
        try expectColour(1, at: center.offset(-13, 13), in: image, nearby: 1)
        try expectColour(2, at: center.offset(0, 35), in: image, nearby: 1)
        try expectColour(2, at: center.offset(60, 0), in: image, nearby: 1)
        #expect(try image.pixel(Int(center.x - 5), Int(center.y - 26)).alphaComponent < 0.02)
    }

    @Test func radarDrawsFiveLevelsAndNoIdlePointForOneOrZeroValues() async throws {
        let zero = try await picture(#"Chart("radar", [{x:"Top",v:0},{x:"Right",v:0},{x:"Bottom",v:0},{x:"Left",v:0}])"#)
        let chart = try zero.rect("/children/0")
        let center = CGPoint(x: chart.midX, y: chart.minY + 150)
        for level in 1...5 {
            let distance = Double(level) * 10.5
            #expect(try nearby(center.offset(distance, -distance), radius: 1, in: zero) {
                $0.alphaComponent > 0.035
            }, "Expected grid level \(level)")
        }
        let single = try await picture(#"Chart("radar", [{x:"Only",v:3}])"#)
        let frame = try single.rect("/children/0")
        let swatch = try LayoutPicture.swatch(IntelligentTheme.light.chart1.color)
        #expect(try !nearby(CGPoint(x: frame.midX, y: frame.minY + 45), radius: 4, in: single) {
            matches($0, swatch)
        })
        #expect(try nearby(CGPoint(x: frame.midX, y: frame.minY + 95), radius: 1, in: single) {
            $0.alphaComponent > 0.035
        })
        let extreme = try await picture(#"Chart("radar", [{x:"A",v:1e-308},{x:"B",v:-1e308}])"#)
        let finite = try extreme.rect("/children/0")
        try expectColour(1, at: CGPoint(x: finite.midX, y: finite.minY + 95), in: extreme, nearby: 1)
    }

    @Test(arguments: [100, 240, 320, 400, 640])
    func radialUsesTheStackedLegendBreakpointAndInnerPlotSize(width: Int) async throws {
        let image = try await picture(#"Chart("radial", [{x:"Jan",v:3},{x:"Feb",v:5}])"#, width: width)
        let chart = try image.rect("/children/0")
        let beside = width >= 400
        let panel = beside ? (chart.width - 20) / 2 : chart.width
        let size = max(150, min(300, panel))
        let center = CGPoint(x: chart.minX + panel / 2, y: beside ? chart.midY : chart.minY + size / 2)
        try expectColour(1, at: center.offset(0, size * 0.20), in: image)
        try expectColour(2, at: center.offset(size * 0.25, -size * 0.27), in: image)
        #expect(try image.pixel(Int(center.x - size * 0.15), Int(center.y - size * 0.34)).alphaComponent < 0.01)
        let swatchX = beside ? chart.minX + panel + 44 : chart.minX + 24
        let firstY = beside ? chart.midY - 16 : chart.minY + size + 36
        try expectColour(1, at: CGPoint(x: swatchX, y: firstY), in: image, nearby: width == 100 ? 6 : 0)
        try expectColour(2, at: CGPoint(x: swatchX, y: firstY + 32), in: image, nearby: width == 100 ? 6 : 0)
    }

    @Test func radialSortsStablyByTheFirstKeyAndPaintsSignedBarsWithoutTracks() async throws {
        let image = try await picture(#"Chart("radial", [{x:"Z",v:0,b:99},{x:"A",v:"2",b:88},{x:"N",v:-2,b:77},{x:"P",v:4,b:66},{x:"A",v:2,b:55},{x:"C",v:"NaN",b:44}], "x", ["v","b"])"#)
        let chart = try image.rect("/children/0")
        let center = CGPoint(x: chart.midX, y: chart.minY + 150)
        try expectColour(1, at: center.offset(-44, 0), in: image)
        try expectColour(2, at: center.offset(60, 0), in: image)
        try expectColour(3, at: center.offset(77, 0), in: image)
        try expectColour(6, at: center.offset(-126, 0), in: image)
        for point in [center.offset(-10, 60), center.offset(-94, 0), center.offset(126, 0)] {
            #expect(try image.pixel(Int(point.x), Int(point.y)).alphaComponent < 0.01)
        }
    }

    @Test func radialInfinityStringsLeaveOnlyTheLegendAndSinglePositiveFillsItsBand() async throws {
        let infinite = try await picture(#"Chart("radial", [{x:"P",v:4},{x:"E",v:"Infinity"},{x:"F",v:"-Infinity"}])"#)
        let frame = try infinite.rect("/children/0")
        let center = CGPoint(x: frame.midX, y: frame.minY + 150)
        #expect(try infinite.pixel(Int(center.x + 63), Int(center.y)).alphaComponent < 0.01)
        try expectColour(1, at: CGPoint(x: frame.minX + 24, y: frame.minY + 336), in: infinite)
        for value in [0, -2, 3] {
            let image = try await picture(#"Chart("radial", [{x:"P",v:\#(value)}])"#)
            if value > 0 {
                try expectColour(1, at: center.offset(37, 0), in: image)
                try expectColour(1, at: center.offset(133, 0), in: image)
            } else {
                #expect(try image.pixel(Int(center.x + 85), Int(center.y)).alphaComponent < 0.01)
            }
        }
    }

    @Test(arguments: ["radar", "radial"])
    func polarOptionsPreservePaintAndEmptyChartContributesNoGap(kind: String) async throws {
        let rows = #"[{x:"Top",v:4},{x:"Right",v:2},{x:"Bottom",v:3},{x:"Left",v:1}]"#
        let base = #"Chart("\#(kind)", \#(rows), "x", ["v"]"#
        let ordinary = try await picture(base + ")")
        let options = try await picture(base + #", "percent", true)"#)
        for image in [ordinary, options] {
            let frame = try image.rect("/children/0")
            let center = CGPoint(x: frame.midX, y: frame.minY + 150)
            let point = kind == "radar" ? center.offset(26, -52.5) : center.offset(0, 47)
            try expectColour(1, at: point, in: image, nearby: 1)
        }
        #expect(try ordinary.renderedPixels() == options.renderedPixels())
        for empty in ["[]", "[{}]"] {
            let image = try await picture(#"Chart("\#(kind)", \#(empty))"#)
            #expect(try image.rect("/children/1").minY == 0)
        }
    }

    @Test func radarFitsTheMeasuredLegendInAnExplicitHeightAndClampsThePlot() async throws {
        let rows = #"[{x:"Top",v:4},{x:"Right",v:2},{x:"Bottom",v:3},{x:"Left",v:1}]"#
        for (width, height, size) in [(320, 240, 213.0), (320, 120, 150.0), (640, 750, 500.0)] {
            let image = try await picture(#"Chart("radar", \#(rows), "x", ["v"], null, null, \#(height))"#, width: width)
            let chart = try image.rect("/children/0")
            let center = CGPoint(x: chart.midX, y: chart.minY + size / 2)
            try expectColour(1, at: center.offset(size * 0.0875, -size * 0.175), in: image, nearby: 1)
        }
        let radial = try await picture(#"Chart("radial", \#(rows), "x", ["v"], null, null, 120)"#, width: 640)
        let chart = try radial.rect("/children/0")
        try expectColour(1, at: CGPoint(x: chart.minX + 155, y: chart.midY + 47), in: radial)
        try expectColour(1, at: CGPoint(x: chart.minX + 354, y: chart.midY - 48), in: radial)

        let stacked = try await picture(#"Chart("radial", \#(rows), "x", ["v"], null, null, 120)"#)
        let outer = try stacked.rect("/children/0")
        #expect(outer.height == 120)
        try expectColour(1, at: CGPoint(x: outer.midX, y: outer.minY + 102), in: stacked)
    }

    @Test func shortRadialChartPaintsItsFullRingBeyondTheExplicitHeight() async throws {
        let image = try await LayoutPicture(
            #"root = Chart("radial", [{x:"Long single label for tooltip",v:7}], "x", ["v"], null, null, 120)"#,
            width: 320, height: 420)
        #expect(try image.rect("/") == CGRect(x: 0, y: 0, width: 320, height: 120))
        try expectColour(1, at: CGPoint(x: 160, y: 220), in: image)
    }

    @Test func shortRadarChartPaintsItsMinimumSizePlotBeyondTheExplicitHeight() async throws {
        let image = try await LayoutPicture(
            #"root = Chart("radar", [{x:"Top",v:7},{x:"Right",v:7},{x:"Bottom",v:7},{x:"Left",v:7}], "x", ["v"], null, null, 120)"#,
            width: 320, height: 420)
        #expect(try image.rect("/") == CGRect(x: 0, y: 0, width: 320, height: 120))
        // The 150-point plot puts the bottom vertex at (160, 127.5).
        try expectColour(1, at: CGPoint(x: 160, y: 127), in: image, nearby: 1)
    }

    private func picture(_ chart: String, width: Int = 320) async throws -> LayoutPicture {
        try await LayoutPicture("root = Col([\(chart), Divider()], 0)", width: CGFloat(width), height: 560)
    }

    private func expectColour(_ index: Int, at point: CGPoint, in image: LayoutPicture,
                              nearby radius: Int = 0) throws {
        let theme = IntelligentTheme.light
        let colours = [theme.chart1, theme.chart2, theme.chart3, theme.chart4, theme.chart5, theme.chart6]
        let swatch = try LayoutPicture.swatch(try #require(colours.dropFirst(index - 1).first).color)
        #expect(try nearby(point, radius: radius, in: image) { matches($0, swatch) },
                "Expected chart colour \(index) near \(point)")
    }

    private func nearby(_ point: CGPoint, radius: Int, in image: LayoutPicture,
                        matching: (NSColor) -> Bool) throws -> Bool {
        for y in (Int(point.y) - radius)...(Int(point.y) + radius) {
            for x in (Int(point.x) - radius)...(Int(point.x) + radius) {
                if try matching(image.pixel(x, y)) { return true }
            }
        }
        return false
    }

    private func matches(_ pixel: NSColor, _ swatch: NSColor) -> Bool {
        pixel.alphaComponent > 0.7 &&
            abs(pixel.redComponent - swatch.redComponent) < 0.08 &&
            abs(pixel.greenComponent - swatch.greenComponent) < 0.08 &&
            abs(pixel.blueComponent - swatch.blueComponent) < 0.08
    }
}

private extension CGPoint {
    func offset(_ x: CGFloat, _ y: CGFloat) -> CGPoint {
        CGPoint(x: self.x + x, y: self.y + y)
    }
}
