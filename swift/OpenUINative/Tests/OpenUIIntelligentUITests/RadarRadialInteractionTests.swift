import AppKit
@testable import OpenUIIntelligentUI
import OpenUINative
import SwiftUI
import SwiftTestSupport
import Testing

extension CollectionDrawingTests {
    @Suite(NativeTestWatchdog()) @MainActor struct RadarRadialInteractionTests {
        private let signed = #"Chart("radial", [{x:"A",v:2},{x:"N",v:-2},{x:"P",v:4},{x:"A",v:1},{x:"Z",v:0}])"#
        private let shortRadial = #"Chart("radial", [{x:"Long single label for tooltip",v:7}], "x", ["v"], null, null, 120)"#

        @Test func shortRadialTooltipPaintsBeyondTheExplicitHeight() async throws {
            let hover = PolarChartHoverInput()
            let window = try await CollectionWindow("root = \(shortRadial)", width: 320, height: 420,
                                                    component: hoverSeam(.radial, at: "/", by: hover))
            defer { window.window.closeForTest() }
            let chart = try window.rect("/")
            let plot = try plotFrame("Radial chart", in: window)
            #expect(chart.size == CGSize(width: 320, height: 120))
            #expect(plot == CGRect(x: 10, y: 0, width: 300, height: 300))
            let probe = CGPoint(x: 22, y: 136)
            let idle = try pixel(probe, in: window)
            #expect(idle.alphaComponent < 0.02)
            try await movePlotHover(to: CGPoint(x: 160, y: 90), plot: plot, hover: hover, in: window)
            let value = try #require(text(in: window).first { $0.value == "7" })
            #expect(value.frame.minY > chart.maxY)
            let hovered = try pixel(probe, in: window)
            #expect(hovered.alphaComponent > 0.7)
        }

        @Test func cardClipsTheOverflowingRadialRingAndLegendClicks() async throws {
            let chart = #"Chart("radial", [{x:"A",v:7},{x:"B",v:7}], "x", ["v"], null, null, 120)"#
            let label = "Hide A, 50.0%"
            let first = try LayoutPicture.swatch(IntelligentTheme.light.chart1.color)
            let second = try LayoutPicture.swatch(IntelligentTheme.light.chart2.color)
            let uncontained = try await CollectionWindow("root = \(chart)", width: 320, height: 420)
            defer { uncontained.window.closeForTest() }
            let ring = CGPoint(x: 160, y: 220)
            try expectColour(first, at: ring, in: uncontained)
            let freeLegend = try frame(of: button(label, in: uncontained), in: uncontained)
            #expect(freeLegend.minY > (try uncontained.rect("/")).maxY)
            try await click(label, in: uncontained)
            #expect(uncontained.buttonLabels.contains("Show A, 100.0%"))
            try expectColour(second, at: ring, in: uncontained)

            let contained = try await CollectionWindow(#"root = Card([\#(chart)], "outline", 0, 0)"#,
                                                       width: 320, height: 420)
            defer { contained.window.closeForTest() }
            let card = try contained.rect("/")
            #expect(card.maxY < ring.y)
            try expectColour(first, at: CGPoint(x: 160, y: 90), in: contained)
            #expect(try pixel(ring, in: contained).alphaComponent < 0.02)
            let clippedLegend = try frame(of: button(label, in: contained), in: contained)
            #expect(clippedLegend.minY > card.maxY)
            try await click(label, in: contained)
            #expect(contained.buttonLabels.contains(label))
        }

        @Test func radialLegendTogglesRepeatedBarsAndRescalesToTheVisibleMaximum() async throws {
            let window = try await mount(signed)
            defer { window.window.closeForTest() }
            let plot = try plotFrame("Radial chart", in: window)
            let a = point(in: plot, dx: 65, dy: 0)
            #expect(try pixel(a, in: window).alphaComponent > 0.95)
            #expect(window.buttonLabels.contains("Hide P, 80.0%"))
            #expect(window.buttonLabels.contains("Hide A, 40.0%"))
            #expect(window.buttonLabels.contains("Hide A, 20.0%"))
            try await click("Hide P, 80.0%", in: window)
            #expect(window.buttonLabels.contains("Show P, 400.0%"))
            #expect(window.buttonLabels.contains("Hide A, 200.0%"))
            #expect(window.buttonLabels.contains("Hide A, 100.0%"))
            #expect(window.buttonLabels.contains("Hide N, -200.0%"))
            let expandedArc = point(in: plot, dx: -49, dy: 0)
            let secondArc = point(in: plot, dx: 72, dy: 0)
            #expect(try pixel(expandedArc, in: window).alphaComponent > 0.95)
            #expect(try pixel(secondArc, in: window).alphaComponent > 0.95)
            try await click("Hide A, 100.0%", in: window)
            #expect(window.buttonLabels.contains("Show A, 0.0%"))
            #expect(window.buttonLabels.filter { $0 == "Show A, 0.0%" }.count == 2)
            #expect(try pixel(expandedArc, in: window).alphaComponent < 0.02)
            #expect(try pixel(secondArc, in: window).alphaComponent < 0.02)
            try await click("Show A, 0.0%", in: window)
            #expect(try pixel(expandedArc, in: window).alphaComponent > 0.95)
            #expect(try pixel(secondArc, in: window).alphaComponent > 0.95)
        }

        @Test func radialPlotAndLegendHoverDrivePaintAndOnlyThePlotShowsATooltip() async throws {
            let hover = PolarChartHoverInput()
            let window = try await mount(signed, kind: .radial, hover: hover)
            defer { window.window.closeForTest() }
            let plot = try plotFrame("Radial chart", in: window)
            let positive = point(in: plot, dx: 45, dy: 0)
            let negative = point(in: plot, dx: -126, dy: 0)
            let before = try pixel(negative, in: window)
            #expect(before.alphaComponent > 0.95)
            #expect(try pixel(positive, in: window).alphaComponent > 0.95)
            try await hoverLegendRow("Hide Z, 0.0%", label: "Z", hover: hover, in: window)
            #expect(abs(try pixel(positive, in: window).alphaComponent - 0.4) < 0.03)
            #expect(abs(try pixel(negative, in: window).alphaComponent - 0.4) < 0.03)
            #expect(try text(in: window).isEmpty)
            let debt = try frame(of: button("Hide N, -40.0%", in: window), in: window)
            let swatch = CGPoint(x: debt.minX + 24, y: debt.midY + 5.5)
            let inactiveSwatch = try pixel(swatch, in: window)
            try await movePlotHover(to: negative, plot: plot, hover: hover, in: window)
            #expect(abs(try pixel(positive, in: window).alphaComponent - 0.4) < 0.03)
            let bright = try pixel(negative, in: window)
            #expect(max(bright.redComponent - before.redComponent,
                        bright.greenComponent - before.greenComponent,
                        bright.blueComponent - before.blueComponent) > 0.02)
            #expect(try pixel(swatch, in: window).alphaComponent > inactiveSwatch.alphaComponent + 0.25)
            let tooltip = try text(in: window)
            #expect(tooltip.map(\.value).sorted() == ["-2", "N", "N"])
            let heading = try #require(tooltip.filter { $0.value == "N" }.min { $0.frame.minY < $1.frame.minY })
            #expect(abs(heading.frame.minY - negative.y) < 20)
            #expect(heading.frame.minX > negative.x + 15)
            let indicator = try pixel(CGPoint(x: heading.frame.minX + 5, y: heading.frame.maxY + 10), in: window)
            #expect(abs(indicator.blueComponent - before.blueComponent) < 0.1)
            try await movePlotHover(to: point(in: plot, dx: 126, dy: 0), plot: plot, hover: hover, in: window)
            #expect(try text(in: window).isEmpty)
            #expect(try pixel(positive, in: window).alphaComponent > 0.95)
        }

        @Test func radarHoverOnPaintedSpokesShowsZeroDotsAndClearsOnBlankSpace() async throws {
            let hover = PolarChartHoverInput()
            let window = try await mount(#"Chart("radar", [{x:"Top",v:0},{x:"Right",v:0},{x:"Bottom",v:0},{x:"Left",v:0}])"#,
                                         kind: .radar, hover: hover)
            defer { window.window.closeForTest() }
            let plot = try plotFrame("Radar chart", in: window)
            let center = point(in: plot, dx: 0, dy: 0)
            let rest = try pixel(center, in: window)
            try await movePlotHover(to: point(in: plot, dx: 32, dy: -23), plot: plot, hover: hover, in: window)
            #expect(try !text(in: window).contains { $0.value == "0" })
            try await movePlotHover(to: point(in: plot, dx: 0, dy: -66), plot: plot, hover: hover, in: window)
            let active = try pixel(center, in: window)
            #expect(active.blueComponent > rest.blueComponent + 0.1 || active.alphaComponent > rest.alphaComponent + 0.5)
            #expect(try Set(text(in: window).map(\.value)).isSuperset(of: ["Top", "v", "0"]))
            try await movePlotHover(to: center, plot: plot, hover: hover, in: window)
            #expect(try text(in: window).contains { $0.value == "0" })
            try await movePlotHover(to: point(in: plot, dx: 32, dy: -23), plot: plot, hover: hover, in: window)
            #expect(try !text(in: window).contains { $0.value == "0" })
            #expect(abs(try pixel(center, in: window).alphaComponent - rest.alphaComponent) < 0.02)
        }

        @Test func radarHoverAddressesRepeatedLabelsBySpokeAndPaintsTheSignedDot() async throws {
            let hover = PolarChartHoverInput()
            let window = try await mount(#"Chart("radar", [{x:"A",v:4},{x:"A",v:-2},{x:"C",v:6},{x:"D"},{x:"E",v:"Infinity"},{x:"F",v:"-Infinity"},{x:"G",v:"NaN"},{x:"H",v:"2"}])"#,
                                         kind: .radar, hover: hover)
            defer { window.window.closeForTest() }
            let plot = try plotFrame("Radar chart", in: window)
            try await movePlotHover(to: point(in: plot, dx: 0, dy: -95), plot: plot, hover: hover, in: window)
            #expect(try Set(text(in: window).map(\.value)).isSuperset(of: ["A", "4"]))
            try await movePlotHover(to: point(in: plot, dx: 50, dy: -50), plot: plot, hover: hover, in: window)
            #expect(try Set(text(in: window).map(\.value)).isSuperset(of: ["A", "-2"]))
            let dot = point(in: plot, dx: -24, dy: 24)
            try expectColour(try LayoutPicture.swatch(IntelligentTheme.light.chart1.color), at: dot, in: window)
            try await movePlotHover(to: point(in: plot, dx: -50, dy: -50), plot: plot, hover: hover, in: window)
            #expect(try Set(text(in: window).map(\.value)).isSuperset(of: ["H", "0"]))
        }

        @Test func radialLegendAnnouncesSharesOfCoercedValuesAndNaNTotals() async throws {
            let finite = try await mount(#"Chart("radial", [{x:"A",v:4},{x:"B",v:"2"},{x:"C"},{x:"D",v:"NaN"}])"#)
            defer { finite.window.closeForTest() }
            #expect(Set(finite.buttonLabels) == ["Hide A, 66.7%", "Hide B, 33.3%", "Hide C, 0.0%", "Hide D, 0.0%"])
            let infinite = try await mount(#"Chart("radial", [{x:"A",v:4},{x:"E",v:"Infinity"},{x:"F",v:"-Infinity"}])"#)
            defer { infinite.window.closeForTest() }
            let ordered = try ["E", "A", "F"].map {
                try frame(of: button("Hide " + $0 + ", 0.0%", in: infinite), in: infinite).midY
            }
            #expect(ordered == ordered.sorted())
        }

        @Test func radarLegendHidesTheSeriesAndRepositionsTheSurvivors() async throws {
            let window = try await mount(#"Chart("radar", [{x:"A",v:4,b:8},{x:"B",v:0,b:0},{x:"C",v:0,b:0},{x:"D",v:0,b:0}])"#)
            defer { window.window.closeForTest() }
            let plot = try plotFrame("Radar chart", in: window)
            let probe = point(in: plot, dx: 0, dy: -77)
            let first = try LayoutPicture.swatch(IntelligentTheme.light.chart1.color)
            let second = try LayoutPicture.swatch(IntelligentTheme.light.chart2.color)
            try expectColour(second, at: probe, in: window)
            let legend = try frame(of: button("Hide b", in: window), in: window)
            try await window.click(CGPoint(x: legend.midX, y: legend.maxY + 4))
            #expect(window.buttonLabels.contains("Hide b"))
            try expectColour(second, at: probe, in: window)
            try await click("Hide b", in: window)
            #expect(window.buttonLabels.contains("Show b"))
            try expectColour(first, at: probe, in: window)
        }

        @Test func radarTooltipUsesCompactValuesAndDisclosesTheRemainingItems() async throws {
            let keys = (1...11).map { "Series\($0)" }
            let cells = keys.enumerated().map { i, key in
                "\(key):" + (i == 0 ? "1234.5678" : i == 1 ? "-125456.78" : String(i + 1))
            }.joined(separator: ",")
            let hover = PolarChartHoverInput()
            let window = try await mount(#"Chart("radar", [{x:"Only",\#(cells)}])"#, width: 320, kind: .radar, hover: hover)
            defer { window.window.closeForTest() }
            let plot = try plotFrame("Radar chart", in: window)
            try await movePlotHover(to: point(in: plot, dx: 0, dy: -55), plot: plot, hover: hover, in: window)
            let values = try text(in: window).map(\.value)
            #expect(Set(values).isSuperset(of: ["Only", "1,234.568", "-125.4K", "Series5", "Click to view all 6"]))
            #expect(!values.contains("Series6"))
            let more = try #require(window.buttonLabels.first { $0.hasSuffix(" more") })
            #expect(!window.buttonLabels.contains("Hide Series11"))
            try await click(more, in: window)
            #expect(window.buttonLabels.contains("Hide Series11"))
            try await click("Show Less", in: window)
            #expect(!window.buttonLabels.contains("Hide Series11"))
        }

        @Test func radarLabelBudgetsUseEachAnchorAndTruncatedLabelsShowTheirFullText() async throws {
            let label = "Quarterly revenue by distribution channel North America 東京 🚀 é for managed enterprise accounts and other regional partners"
            let chart = #"Chart("radar", [{x:"Top",v:4},{x:"\#(label)",v:2},{x:"Bottom",v:3},{x:"Left",v:1}])"#
            let hover = PolarChartHoverInput()
            let window = try await mount(chart, width: 640, kind: .radar, hover: hover)
            defer { window.window.closeForTest() }
            let plot = try plotFrame("Radar chart", in: window)
            try await movePlotHover(to: point(in: plot, dx: 125, dy: 0), plot: plot, hover: hover, in: window)
            #expect(try text(in: window).map(\.value) == [label])
            window.window.setContentSize(NSSize(width: 100, height: 540))
            await window.settle()
            let narrow = try plotFrame("Radar chart", in: window)
            try await movePlotHover(to: point(in: narrow, dx: 47, dy: 9), plot: narrow, hover: hover, in: window)
            #expect(try text(in: window).isEmpty)
        }

        @Test func narrowRadialLegendDisclosesAndTogglesItsSeventhBar() async throws {
            let rows = (1...7).map { #"{x:"Row \#($0)",v:1}"# }.joined(separator: ",")
            let window = try await mount(#"Chart("radial", [\#(rows)])"#)
            defer { window.window.closeForTest() }
            let plot = try plotFrame("Radial chart", in: window)
            let outerBar = point(in: plot, dx: 130, dy: 0)
            #expect(try pixel(outerBar, in: window).alphaComponent > 0.95)
            #expect(!window.buttonLabels.contains("Hide Row 7, 14.3%"))
            try await click("Show more", in: window)
            try await click("Hide Row 7, 14.3%", in: window)
            #expect(window.buttonLabels.contains("Show Row 7, 16.7%"))
            // A rescaled visible ring now covers the sample. It takes colour 6.
            let swatch = try LayoutPicture.swatch(IntelligentTheme.light.chart6.color)
            try expectColour(swatch, at: outerBar, in: window)
            try await click("Show less", in: window)
            #expect(!window.buttonLabels.contains("Show Row 7, 16.7%"))
        }

        // Without a hover input this draws the library's own Chart. With one,
        // it draws the same PolarChart through the hover seam the Polar suites
        // use, as AppKit mouse moves do not reach SwiftUI's hover unless the
        // test window is key, the app active and the real pointer over it.
        private func mount(_ chart: String, width: CGFloat = 320, kind: PolarChartKind? = nil,
                           hover: PolarChartHoverInput? = nil) async throws -> CollectionWindow {
            guard let kind, let hover else {
                return try await CollectionWindow("root = Col([\(chart)], 0)", width: width, height: 560)
            }
            return try await CollectionWindow("root = Col([\(chart)], 0)", width: width, height: 560,
                                              component: hoverSeam(kind, at: "/children/0", by: hover))
        }

        private func hoverSeam(_ kind: PolarChartKind, at chartPath: String, by hover: PolarChartHoverInput)
            -> @MainActor @Sendable (Element, String) -> AnyView? {
            { element, path in
                guard path == chartPath, let data = PolarChartData(element) else { return nil }
                return AnyView(PolarChart(kind: kind, data: data, hoverInput: hover))
            }
        }

        private func movePlotHover(to point: CGPoint, plot: CGRect, hover: PolarChartHoverInput,
                                   in window: CollectionWindow) async throws {
            // A real pointer reaches the plot's hover only inside its frame.
            try #require(plot.contains(point), "Expected \(point) inside the plot \(plot)")
            hover.target = .plot(.active(CGPoint(x: point.x - plot.minX, y: point.y - plot.minY)))
            await window.settle()
        }

        private func hoverLegendRow(_ button: String, label: String, hover: PolarChartHoverInput,
                                    in window: CollectionWindow) async throws {
            let row = try frame(of: self.button(button, in: window), in: window)
            try #require(!row.isEmpty && window.host.bounds.contains(CGPoint(x: row.midX, y: row.midY)))
            hover.target = .legend(PolarChartData.Label(label))
            await window.settle()
        }

        private func point(in plot: CGRect, dx: CGFloat, dy: CGFloat) -> CGPoint {
            CGPoint(x: plot.midX + dx, y: plot.midY + dy)
        }

        private func plotFrame(_ label: String, in window: CollectionWindow) throws -> CGRect {
            try frame(of: #require(nodes(in: window).first { $0.accessibilityLabel?() == label }), in: window)
        }

        private func button(_ label: String, in window: CollectionWindow) throws -> AnyObject {
            try #require(window.accessibleButtons.first { $0.accessibilityLabel?() == label },
                         "Expected \(label) among \(window.buttonLabels)")
        }

        private func frame(of node: AnyObject, in window: CollectionWindow) throws -> CGRect {
            let screen = try #require(node.accessibilityFrame?())
            return window.host.convert(window.window.convertFromScreen(screen), from: nil)
        }

        private func click(_ label: String, in window: CollectionWindow) async throws {
            let rect = try frame(of: button(label, in: window), in: window)
            try await window.click(CGPoint(x: rect.midX, y: rect.midY))
        }

        private func nodes(in window: CollectionWindow) -> [AnyObject] {
            var pending: [AnyObject] = [window.host]
            var nodes: [AnyObject] = []
            while let node = pending.popLast() {
                nodes.append(node)
                pending.append(contentsOf: (node.accessibilityChildren?() ?? []).map { $0 as AnyObject })
            }
            return nodes
        }

        private func text(in window: CollectionWindow) throws -> [(value: String, frame: CGRect)] {
            try nodes(in: window).compactMap { node in
                let role = node.accessibilityRole?()
                guard role == .staticText || role?.rawValue == "AXHeading" else { return nil }
                let value: String? = node.accessibilityValue?()
                guard let text = value ?? node.accessibilityLabel?() else { return nil }
                return (text, try frame(of: node, in: window))
            }
        }

        private func pixel(_ point: CGPoint, in window: CollectionWindow) throws -> NSColor {
            try MountedViewPixels(capturing: window.host, for: "the chart around \(point)").pixel(at: point)
        }

        private func expectColour(_ colour: NSColor, at point: CGPoint, in window: CollectionWindow) throws {
            let paint = try pixel(point, in: window)
            #expect(paint.alphaComponent > 0.7)
            #expect(abs(paint.redComponent - colour.redComponent) < 0.1)
            #expect(abs(paint.greenComponent - colour.greenComponent) < 0.1)
            #expect(abs(paint.blueComponent - colour.blueComponent) < 0.1)
        }
    }
}
