import AppKit
import SwiftUI

struct RadarPlotGeometry {
    struct SeriesPath {
        let series: PolarChartData.Slice
        let path: Path
    }

    let rows: [CartesianChartData.Row]
    let series: [PolarChartData.Slice]
    let center: CGPoint
    let radius: Double
    let peak: Double
    let spokes: Path
    let rings: [Path]
    let paths: [SeriesPath]
    let labels: [RadarLabel]

    @MainActor init(rows: [CartesianChartData.Row], series: [PolarChartData.Slice], width: CGFloat, size: CGFloat) {
        self.rows = rows
        self.series = series
        let center = CGPoint(x: width / 2, y: size / 2)
        self.center = center
        radius = size * 0.35

        let visibleIDs = Set(series.lazy.map(\.id))
        var peak = 0.0
        // Keep only present, nonzero vertices. Each skipped run of zero
        // vertices contributes at most one trip through the center.
        var vertices: [Int: [(axis: Int, sample: Double)]] = [:]
        for row in rows {
            for cell in row.cells where visibleIDs.contains(cell.series.id) && cell.value != 0 {
                peak = max(peak, cell.value)
                vertices[cell.series.id, default: []].append((row.id, cell.value))
            }
        }
        self.peak = peak > 0 ? peak : 1
        let axes = rows.count
        let chartRadius = radius
        let denominator = self.peak
        paths = axes > 1 ? series.compactMap { item in
            guard let samples = vertices[item.id], let first = samples.first else { return nil }
            var path = Path()
            if first.axis != 0 { path.move(to: center) }
            var previous: Int?
            for sample in samples {
                if let previous, sample.axis - previous > 1 { path.addLine(to: center) }
                let distance = (sample.sample / denominator) * chartRadius
                let point = Self.point(axis: sample.axis, axes: axes,
                                       distance: distance.isFinite ? distance : 0, center: center)
                if previous == nil, first.axis == 0 { path.move(to: point) } else { path.addLine(to: point) }
                previous = sample.axis
            }
            if previous != axes - 1 { path.addLine(to: center) }
            path.closeSubpath()
            return SeriesPath(series: item, path: path)
        } : []

        var spokes = Path()
        for row in rows {
            spokes.move(to: center)
            spokes.addLine(to: Self.point(axis: row.id, axes: axes, distance: radius, center: center))
        }
        self.spokes = spokes
        rings = axes > 1 ? (1...5).map { level in
            let distance = chartRadius * Double(level) / 5
            var path = Path()
            for axis in 0..<axes {
                let point = Self.point(axis: axis, axes: axes, distance: distance, center: center)
                if axis == 0 { path.move(to: point) } else { path.addLine(to: point) }
            }
            path.closeSubpath()
            return path
        } : []
        labels = rows.compactMap {
            RadarLabel(label: $0.label, axis: $0.id, axes: axes, width: width, size: size, radius: chartRadius)
        }
    }

    func position(of row: CartesianChartData.Row, series: PolarChartData.Slice) -> CGPoint {
        let distance = (row.values[series.id, default: 0] / peak) * radius
        return Self.point(axis: row.id, axes: rows.count, distance: distance.isFinite ? distance : 0, center: center)
    }

    func hit(at point: CGPoint) -> CartesianChartData.Row? {
        guard !rows.isEmpty else { return nil }
        let x = point.x - center.x, y = point.y - center.y
        let angle = atan2(y, x) + .pi / 2
        let angleFromNorth = angle < 0 ? angle + PolarChartGeometry.turn : angle
        let sector = angleFromNorth / (PolarChartGeometry.turn / Double(rows.count))
        guard let nearest = Int(exactly: floor(sector + 0.5)),
              let previous = Int(exactly: floor(sector)) else { return nil }
        let spoke = nearest % rows.count
        let end = Self.point(axis: spoke, axes: rows.count, distance: radius, center: center)
        let isSpoke = Self.nearSegment(point, center, end, tolerance: 0.5)
        // In any angular sector only its own grid chord can be under the
        // pointer. The same segment also covers the degenerate two-axis ring.
        let isRing = rows.count > 1 && (1...5).contains { level in
            let distance = radius * Double(level) / 5
            let start = Self.point(axis: previous, axes: rows.count, distance: distance, center: center)
            let end = Self.point(axis: previous + 1, axes: rows.count, distance: distance, center: center)
            return Self.nearSegment(point, start, end, tolerance: 0.5)
        }
        let isMark = isSpoke || isRing || labels.contains { $0.hit(at: point) } || paths.contains {
            // SVG's area polygon receives pointer events even at fill-opacity zero.
            $0.path.boundingRect.insetBy(dx: -1, dy: -1).contains(point) &&
                ($0.path.contains(point) || $0.path.strokedPath(.init(lineWidth: 2)).contains(point))
        }
        return isMark ? rows.dropFirst(spoke).first : nil
    }

    static func angle(axis: Int, axes: Int) -> Double {
        PolarChartGeometry.turn * Double(axis) / Double(axes) - .pi / 2
    }

    private static func point(axis: Int, axes: Int, distance: Double, center: CGPoint) -> CGPoint {
        let angle = angle(axis: axis, axes: axes)
        return CGPoint(x: center.x + distance * cos(angle), y: center.y + distance * sin(angle))
    }

    private static func nearSegment(_ point: CGPoint, _ start: CGPoint, _ end: CGPoint, tolerance: CGFloat) -> Bool {
        let dx = end.x - start.x, dy = end.y - start.y
        let lengthSquared = dx * dx + dy * dy
        guard lengthSquared > 0 else { return false }
        let fraction = ((point.x - start.x) * dx + (point.y - start.y) * dy) / lengthSquared
        guard (0...1).contains(fraction) else { return false }
        return hypot(point.x - start.x - fraction * dx, point.y - start.y - fraction * dy) <= tolerance
    }
}

struct RadarLabel {
    let label: String
    let lines: [String]
    let anchor: CGPoint
    let alignment: UnitPoint
    let bounds: CGRect
    let truncated: Bool
    private let lineWidths: [CGFloat]

    static let lineHeight: CGFloat = 15

    @MainActor init?(label: String, axis: Int, axes: Int, width: CGFloat, size: CGFloat, radius: CGFloat) {
        let angle = RadarPlotGeometry.angle(axis: axis, axes: axes)
        let padding = min(16, max(6, 0.15 * size - Self.lineHeight))
        let x = cos(angle) * (radius + padding)
        let y = sin(angle) * (radius + padding)
        let budgetWidth = max(width, size)
        let remaining = budgetWidth / 2 - abs(x) - 4
        let middle = abs(cos(angle)) < 0.1
        let budget = middle ? 2 * remaining : remaining
        guard budget >= 12, !label.isEmpty else { return nil }
        let hAlign = middle ? 0.5 : (x > 0 ? 0.0 : 1.0)
        let vAlign = sin(angle) < -0.3 ? 1.0 : (sin(angle) > 0.3 ? 0.0 : 0.5)
        let anchor = CGPoint(x: width / 2 + x, y: size / 2 + y)
        let maxLines = abs(sin(angle)) >= 0.7 ? 1 : 2
        let lines = Self.wrap(label, width: budget, maxLines: maxLines)
        let blockHeight = Self.lineHeight * CGFloat(lines.count)
        lineWidths = lines.map { Self.measure($0) }
        let blockWidth = lineWidths.max() ?? 0
        self.label = label
        self.lines = lines
        self.anchor = anchor
        alignment = UnitPoint(x: hAlign, y: vAlign)
        bounds = CGRect(x: anchor.x - hAlign * blockWidth, y: anchor.y - vAlign * blockHeight,
                        width: blockWidth, height: blockHeight)
        truncated = lines.contains { $0.hasSuffix("…") }
    }

    func hit(at point: CGPoint) -> Bool {
        guard bounds.contains(point) else { return false }
        if truncated { return true }
        guard let index = Int(exactly: floor((point.y - bounds.minY) / Self.lineHeight)),
              index >= 0, let width = lineWidths.dropFirst(index).first else { return false }
        let start = anchor.x - alignment.x * width
        return (start...start + width).contains(point.x)
    }

    @MainActor private static func wrap(_ text: String, width: CGFloat, maxLines: Int) -> [String] {
        if maxLines == 1 {
            let line = text.split(whereSeparator: \.isWhitespace).joined(separator: " ")
            return [measure(line) <= width ? line : ellipsize(line, width: width)]
        }
        var lines: [String] = []
        var line = ""
        for part in text.split(whereSeparator: \.isWhitespace) {
            let word = String(part)
            let candidate = line.isEmpty ? word : line + " " + word
            if measure(candidate) <= width {
                line = candidate
            } else if measure(word) <= width {
                lines.append(line)
                if lines.count == maxLines { break }
                line = word
            } else {
                // Work in Unicode scalars, as the SVG wrapping helper does.
                // Measure prefixes, so a long unbroken word does not require
                // reshaping every prefix before finding the visible lines.
                var remaining = Array(word.unicodeScalars)[...]
                while !remaining.isEmpty && lines.count < maxLines {
                    let fitting = fittingPrefix(remaining, before: line, after: "", width: width)
                    let take = line.isEmpty ? max(1, fitting) : fitting
                    line += String(String.UnicodeScalarView(remaining.prefix(take)))
                    remaining = remaining.dropFirst(take)
                    if !remaining.isEmpty {
                        lines.append(line)
                        line = ""
                    }
                }
                if lines.count == maxLines { break }
            }
        }
        if lines.count == maxLines, let last = lines.popLast() {
            lines.append(ellipsize(last, width: width))
        } else if !line.isEmpty {
            lines.append(line)
        }
        return lines.isEmpty ? [""] : lines
    }

    @MainActor private static func ellipsize(_ text: String, width: CGFloat) -> String {
        let scalars = Array(text.unicodeScalars)[...]
        let count = fittingPrefix(scalars, before: "", after: "…", width: width)
        let prefix = String(String.UnicodeScalarView(scalars.prefix(count)))
        return prefix.trimmingCharacters(in: .whitespacesAndNewlines) + "…"
    }

    @MainActor private static func fittingPrefix(_ scalars: ArraySlice<Unicode.Scalar>, before: String,
                                                  after: String, width: CGFloat) -> Int {
        var low = 0, high = scalars.count
        while low < high {
            let middle = low + (high - low + 1) / 2
            let prefix = String(String.UnicodeScalarView(scalars.prefix(middle)))
            if measure(before + prefix + after) <= width { low = middle } else { high = middle - 1 }
        }
        return low
    }

    static func measure(_ text: String, size: CGFloat = 12) -> CGFloat {
        (text as NSString).size(withAttributes: [.font: NSFont.systemFont(ofSize: size)]).width
    }
}

struct RadarDrawing: View {
    let geometry: RadarPlotGeometry
    let activeRow: CartesianChartData.Row?
    @Environment(\.intelligentTheme) private var theme

    var body: some View {
        Canvas { context, _ in
            for path in geometry.rings { context.stroke(path, with: .color(theme.borderStrong.color)) }
            context.stroke(geometry.spokes, with: .color(theme.borderStrong.color))
            for series in geometry.paths {
                context.stroke(series.path, with: .color(ChartPalette.colour(series.series.colourIndex, in: theme)),
                               lineWidth: 2)
            }
            if let activeRow {
                for series in geometry.series {
                    let point = geometry.position(of: activeRow, series: series)
                    let outer = Path(ellipseIn: CGRect(x: point.x - 4, y: point.y - 4, width: 8, height: 8))
                    let inner = Path(ellipseIn: CGRect(x: point.x - 2, y: point.y - 2, width: 4, height: 4))
                    context.fill(outer, with: .color(theme.canvas.color))
                    context.stroke(outer, with: .color(theme.border.color))
                    context.fill(inner, with: .color(ChartPalette.colour(series.colourIndex, in: theme)))
                }
            }
            for label in geometry.labels {
                for (index, line) in label.lines.enumerated() {
                    let text = Text(verbatim: line)
                        .font(.system(size: 12, design: theme.font))
                        .foregroundStyle(theme.muted.color)
                    let y = label.bounds.minY + (Double(index) + 0.5) * RadarLabel.lineHeight
                    context.draw(text, at: CGPoint(x: label.anchor.x, y: y),
                                 anchor: UnitPoint(x: label.alignment.x, y: 0.5))
                }
            }
        }
        .allowsHitTesting(false)
    }
}
