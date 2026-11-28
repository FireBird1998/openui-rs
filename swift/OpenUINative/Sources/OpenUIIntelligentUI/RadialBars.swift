import SwiftUI

extension PolarChartGeometry {
    struct Bar {
        let slice: PolarChartData.Slice
        let inner: Double
        let outer: Double
        let sweep: Double

        var paints: Bool { !sweep.isNaN && abs(sweep) > 1e-12 && outer > inner }

        // Circular d3 arcs use the whole annulus for either sign of a full
        // turn. A shorter arc rounds each of its four tangent joins.
        func path(center: CGPoint) -> Path {
            guard paints else { return Path() }
            let angle = abs(sweep)
            if angle > PolarChartGeometry.turn - 1e-12 {
                var ring = Path()
                ring.addEllipse(in: CGRect(x: center.x - outer, y: center.y - outer,
                                           width: outer * 2, height: outer * 2))
                ring.addEllipse(in: CGRect(x: center.x - inner, y: center.y - inner,
                                           width: inner * 2, height: inner * 2))
                return ring
            }

            let halfSine = sin(angle / 2)
            let corner = min(10, (outer - inner) / 2)
            let limitOuter = angle < .pi ? outer * halfSine / (1 + halfSine) : corner
            let limitInner = angle < .pi ? inner * halfSine / (1 - halfSine) : corner
            let outerCorner = min(corner, limitOuter)
            let innerCorner = min(corner, limitInner)
            let a = min(angle / 2, asin(outerCorner / (outer - outerCorner)))
            let b = min(angle / 2, asin(innerCorner / (inner + innerCorner)))
            let sign = sweep < 0 ? -1.0 : 1.0
            func point(_ bearing: Double, _ radius: Double, _ origin: CGPoint) -> CGPoint {
                CGPoint(x: origin.x + sin(sign * bearing) * radius,
                        y: origin.y - cos(bearing) * radius)
            }

            var path = Path()
            func arc(_ origin: CGPoint, _ radius: Double, from: Double, to: Double) {
                guard to != from else { return }
                path.addRelativeArc(center: origin, radius: radius,
                                    startAngle: .radians(sign * from - .pi / 2),
                                    delta: .radians(sign * (to - from)))
            }
            let outerStart = point(a, outer - outerCorner, center)
            let outerEnd = point(angle - a, outer - outerCorner, center)
            let innerEnd = point(angle - b, inner + innerCorner, center)
            let innerStart = point(b, inner + innerCorner, center)
            path.move(to: point(-.pi / 2, outerCorner, outerStart))
            arc(outerStart, outerCorner, from: -.pi / 2, to: a)
            arc(center, outer, from: a, to: angle - a)
            arc(outerEnd, outerCorner, from: angle - a, to: angle + .pi / 2)
            path.addLine(to: point(angle + .pi / 2, innerCorner, innerEnd))
            arc(innerEnd, innerCorner, from: angle + .pi / 2, to: angle - b + .pi)
            arc(center, inner, from: angle - b, to: b)
            arc(innerStart, innerCorner, from: b + .pi, to: 3 * .pi / 2)
            path.closeSubpath()
            return path
        }
    }

    struct Bars {
        let visible: [PolarChartData.Slice]
        let maximum: Double

        init(visible: [PolarChartData.Slice]) {
            self.visible = visible
            // Categorical rows are already stably sorted by value.
            maximum = max(visible.first?.value ?? 0, 0)
        }

        private static let gap = 2.0

        func band(at index: Int, slice: PolarChartData.Slice, size: CGFloat) -> Bar {
            let base = size * 0.45 * 0.25
            let step = (size * 0.45 - base) / Double(visible.count)
            let inner = base + Double(index) * step + Self.gap
            let outer = base + Double(index + 1) * step
            // d3 swaps the two radii when the gap exceeds a band's step.
            return Bar(slice: slice, inner: min(inner, outer), outer: max(inner, outer),
                       sweep: maximum > 0 ? (slice.value / maximum) * PolarChartGeometry.turn : 0)
        }

        func hit(at point: CGPoint, center: CGPoint, size: CGFloat) -> PolarChartData.Slice? {
            guard maximum > 0, maximum.isFinite, !visible.isEmpty else { return nil }
            let base = size * 0.45 * 0.25
            let step = (size * 0.45 - base) / Double(visible.count)
            let distance = hypot(point.x - center.x, point.y - center.y) - base
            guard step > 0, distance >= 0, distance <= max(size * 0.45 - base, size * 0.45 - base - step + Self.gap),
                  let upper = Int(exactly: floor((distance - min(step, Self.gap)) / step)),
                  let lower = Int(exactly: ceil((distance - max(step, Self.gap)) / step)) else { return nil }
            let last = min(visible.count - 1, upper)
            let first = max(lower, 0)
            guard last >= first else { return nil }
            // Overlapping subpixel bands hit in paint order, outermost first.
            for index in stride(from: last, through: first, by: -1) {
                guard let slice = visible.dropFirst(index).first else { continue }
                let bar = band(at: index, slice: slice, size: size)
                if bar.paints && bar.path(center: center).contains(point, eoFill: true) { return slice }
            }
            return nil
        }
    }
}

struct RadialBarDrawing: View {
    let bars: PolarChartGeometry.Bars
    let activeID: PolarChartData.Slice.ID?
    @Environment(\.intelligentTheme) private var theme

    var body: some View {
        Canvas { context, bounds in
            guard bars.maximum > 0, bars.maximum.isFinite else { return }
            let center = CGPoint(x: bounds.width / 2, y: bounds.height / 2)
            for (index, slice) in bars.visible.enumerated() {
                let bar = bars.band(at: index, slice: slice, size: min(bounds.width, bounds.height))
                guard bar.paints else { continue }
                let colour = ChartPalette.polarColour(slice.colourIndex, in: theme,
                                                    highlighted: slice.id == activeID,
                                                    dimmed: activeID != nil && slice.id != activeID)
                context.fill(bar.path(center: center), with: .color(colour), style: FillStyle(eoFill: true))
            }
        }
        .allowsHitTesting(false)
    }
}
