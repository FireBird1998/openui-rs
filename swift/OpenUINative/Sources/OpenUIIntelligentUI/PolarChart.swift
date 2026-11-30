import Charts
import SwiftUI

// A mounted client can supply hover phases without sending AppKit events.
@Observable @MainActor final class PolarChartHoverInput {
    enum Target: Equatable {
        case plot(HoverPhase)
        case legend(PolarChartData.Label?)
    }

    var target: Target?
}

struct PolarChart: View {
    let kind: PolarChartKind
    let data: PolarChartData
    var hoverInput: PolarChartHoverInput? = nil
    var onPlotHover: ((HoverPhase) -> Void)? = nil
    @State private var hidden: Set<PolarChartData.Label> = []
    @State private var showAll = false
    @State private var activeLabel: PolarChartData.Label?

    var body: some View {
        let hiddenKeys = data.liveHiddenKeys(hidden)
        let visible = data.slices.filter { !hiddenKeys.contains($0.label) }
        let total = kind == .radar ? 0 : data.visibleTotal(hiding: hiddenKeys)
        let chart = Group {
            if kind == .radar {
                layout(beside: false, visible: visible, total: total, hiddenKeys: hiddenKeys)
            } else {
                ViewThatFits(in: .horizontal) {
                    layout(beside: true, visible: visible, total: total, hiddenKeys: hiddenKeys)
                    layout(beside: false, visible: visible, total: total, hiddenKeys: hiddenKeys)
                }
            }
        }
        Group {
            if data.explicitHeight != nil && (kind == .radial || kind == .radar) {
                // The explicit frame can be shorter than the plot. Let the
                // plot and its tooltip reach the enclosing clip boundary.
                chart
            } else {
                chart.clipContainer()
            }
        }
        .transaction {
            $0.animation = nil
            $0.disablesAnimations = true
        }
        .onChange(of: hiddenKeys) { _, current in
            if hidden != current { hidden = current }
        }
        .onChange(of: hoverInput?.target, initial: true) { _, target in
            if case let .legend(label)? = target { activeLabel = label }
        }
    }

    private func layout(beside: Bool, visible: [PolarChartData.Slice], total: Double,
                        hiddenKeys: Set<PolarChartData.Label>) -> some View {
        let toggle: (PolarChartData.Label) -> Void = { label in
            hidden = data.toggling(label, in: hiddenKeys)
        }
        return PolarChartLayout(kind: kind, beside: beside, explicitHeight: data.explicitHeight) {
            PolarPlot(kind: kind, data: data, visible: visible, total: total, activeLabel: $activeLabel,
                      hoverInput: hoverInput, onPlotHover: onPlotHover)
            if kind == .radar {
                RadarLegend(series: data.slices, hidden: hiddenKeys, expanded: $showAll, toggle: toggle)
            } else {
                PolarChartLegend(kind: kind, data: data, total: total, beside: beside, hidden: hiddenKeys, showAll: $showAll,
                                 activeLabel: $activeLabel, tracksPointer: hoverInput == nil, toggle: toggle)
            }
        }
    }
}

private struct PolarChartLayout: Layout {
    let kind: PolarChartKind
    let beside: Bool
    let explicitHeight: CGFloat?
    private let gap: CGFloat = 20

    private func panelWidth(_ width: CGFloat) -> CGFloat {
        beside ? (width - gap) / 2 : width
    }

    private func plotSize(_ width: CGFloat, legendHeight: CGFloat) -> CGFloat {
        let width = panelWidth(width)
        // Omitted dimensions return zero from useContainerSize. The radar
        // orchestrator deducts the legend only when a height was supplied.
        let height = kind == .radar ? explicitHeight : nil
        let availableHeight = (height == 0 ? 300 : height ?? 300) - (height == nil ? 0 : legendHeight)
        let availableWidth = (kind == .radar || kind == .radial) && width == 0 ? 300 : width
        return max(150, min(500, availableWidth, availableHeight))
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let offered = proposal.width.flatMap { $0.isFinite ? layoutPoints($0) : nil } ?? 300
        let width = max(beside ? 400 : 0, offered)
        let legend = subviews.last?.sizeThatFits(.init(width: panelWidth(width), height: nil)).height ?? 0
        let plot = plotSize(width, legendHeight: legend)
        let height: CGFloat
        switch kind {
        case .radar:
            height = explicitHeight ?? plot + legend
        case .radial:
            if beside {
                height = max(explicitHeight ?? plot, PolarChartLegend.sideHeight)
            } else {
                height = explicitHeight ?? plot + gap + legend
            }
        case .pie, .donut:
            height = beside ? max(plot, PolarChartLegend.sideHeight) : plot + gap + legend
        }
        return CGSize(width: width, height: layoutPoints(height))
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        guard let plot = subviews.first, let legend = subviews.last else { return }
        let width = panelWidth(bounds.width)
        let legendHeight = legend.sizeThatFits(.init(width: width, height: nil)).height
        let size = plotSize(bounds.width, legendHeight: legendHeight)
        let plotCenter = CGPoint(x: bounds.minX + width / 2, y: beside ? bounds.midY : bounds.minY + size / 2)
        plot.place(at: plotCenter, anchor: .center, proposal: .init(width: kind == .radar ? width : size, height: size))
        let legendY = beside ? bounds.midY : bounds.minY + size + (kind == .radar ? 0 : gap)
        let legendCenter = CGPoint(x: beside ? bounds.midX + (width + gap) / 2 : bounds.midX, y: legendY)
        legend.place(at: legendCenter, anchor: beside ? .center : .top, proposal: .init(width: width, height: nil))
    }
}

private struct PolarPlot: View {
    let kind: PolarChartKind
    let data: PolarChartData
    let visible: [PolarChartData.Slice]
    let total: Double
    @Binding var activeLabel: PolarChartData.Label?
    let hoverInput: PolarChartHoverInput?
    let onPlotHover: ((HoverPhase) -> Void)?

    var body: some View {
        GeometryReader { bounds in
            let size = kind == .radar ? bounds.size.height : min(bounds.size.width, bounds.size.height)
            PolarPlotInteraction(kind: kind, data: data, visible: visible, total: total,
                                 shape: shape(width: bounds.size.width, size: size), size: size,
                                 activeLabel: $activeLabel, hoverInput: hoverInput, onPlotHover: onPlotHover)
        }
    }

    private func shape(width: CGFloat, size: CGFloat) -> PolarPlotShape {
        switch kind {
        case .pie, .donut: .sectors(PolarChartGeometry(kind: kind, visible: visible))
        case .radial: .bars(PolarChartGeometry.Bars(visible: visible))
        case .radar: .radar(RadarPlotGeometry(rows: data.radar?.rows ?? [], series: visible, width: width, size: size))
        }
    }
}

private enum PolarPlotShape {
    case sectors(PolarChartGeometry)
    case bars(PolarChartGeometry.Bars)
    case radar(RadarPlotGeometry)

    func category(at point: CGPoint, size: CGFloat) -> PolarChartData.Slice? {
        switch self {
        case let .sectors(geometry):
            geometry.hit(at: point, size: size)?.slice
        case let .bars(geometry):
            geometry.hit(at: point, center: CGPoint(x: size / 2, y: size / 2), size: size)
        case .radar:
            nil
        }
    }
}

private struct PolarPlotInteraction: View {
    let kind: PolarChartKind
    let data: PolarChartData
    let visible: [PolarChartData.Slice]
    let total: Double
    let shape: PolarPlotShape
    let size: CGFloat
    @Binding var activeLabel: PolarChartData.Label?
    let hoverInput: PolarChartHoverInput?
    let onPlotHover: ((HoverPhase) -> Void)?
    @Environment(\.locale) private var locale
    @Environment(\.intelligentViewport) private var viewport
    @State private var pointer: CGPoint?

    var body: some View {
        let hit = pointer.flatMap { shape.category(at: $0, size: size) }
        let activeID = hit?.id ?? activeLabel.flatMap { label in visible.first { $0.label == label }?.id }
        let radarHit = radarHover()
        let plot = drawing(activeID: activeID, row: radarHit.row)
            .accessibilityElement(children: .ignore)
            .accessibilityLabel(Text(verbatim: kind.title))
            .overlay {
                Color.clear.contentShape(Rectangle())
                    .onContinuousHover { phase in
                        onPlotHover?(phase)
                        if hoverInput == nil { updateHover(phase) }
                    }
                    .onChange(of: hoverInput?.target, initial: true) { _, target in
                        switch target {
                        case let .plot(phase): updateHover(phase)
                        case .legend: pointer = nil
                        case nil: break
                        }
                    }
            }
        if kind == .pie || kind == .donut {
            plot.overlay(alignment: .topLeading) {
                if let hit { categoricalTooltip(hit) }
            }
            .clipContainer()
        } else {
            plot.overlay(alignment: .topLeading) {
                if let pointer {
                    GeometryReader { bounds in
                        let origin = bounds.frame(in: .global).origin
                        let limits = viewport.map { CGRect(x: -origin.x, y: -origin.y, width: $0.width, height: $0.height) }
                        PolarTooltipPlacement(pointer: pointer, viewport: limits ?? CGRect(origin: .zero, size: bounds.size)) {
                            if let label = radarHit.label {
                                PolarChartTooltip(label: label, items: [])
                            } else if let row = radarHit.row {
                                radarTooltip(row)
                            } else if let hit {
                                categoricalTooltip(hit)
                            }
                        }
                    }
                    .allowsHitTesting(false)
                }
            }
        }
    }

    private func updateHover(_ phase: HoverPhase) {
        if case let .active(location) = phase { pointer = location } else { pointer = nil }
        if kind != .radar {
            let label = pointer.flatMap { shape.category(at: $0, size: size)?.label }
            if activeLabel != label { activeLabel = label }
        }
    }

    private func radarHover() -> (row: CartesianChartData.Row?, label: String?) {
        guard let pointer, case let .radar(geometry) = shape else { return (nil, nil) }
        if let label = geometry.labels.last(where: { $0.truncated && $0.bounds.contains(pointer) }) {
            return (nil, label.label)
        }
        return (geometry.hit(at: pointer), nil)
    }

    @ViewBuilder private func drawing(activeID: PolarChartData.Slice.ID?, row: CartesianChartData.Row?) -> some View {
        switch shape {
        case let .sectors(geometry):
            PolarSectorDrawing(geometry: geometry, radius: size * 0.45, activeID: activeID).equatable()
        case let .bars(geometry):
            RadialBarDrawing(bars: geometry, activeID: activeID)
        case let .radar(geometry):
            RadarDrawing(geometry: geometry, activeRow: row)
        }
    }

    private func categoricalTooltip(_ slice: PolarChartData.Slice) -> some View {
        PolarChartTooltip(label: slice.label.text, items: [
            .init(id: slice.id, name: slice.label.text, value: data.tooltipValue(slice, total: total, locale: locale),
                  colourIndex: slice.colourIndex)
        ])
    }

    private func radarTooltip(_ row: CartesianChartData.Row) -> some View {
        let remaining = visible.count > 10 ? visible.count - 5 : 0
        let items = (remaining > 0 ? visible.prefix(5) : visible[...]).map { series in
            PolarChartTooltip.Item(id: series.id, name: series.label.text,
                                   value: PolarChartData.tooltipNumber(row.values[series.id, default: 0], locale: locale),
                                   colourIndex: series.colourIndex)
        }
        return PolarChartTooltip(label: row.label, items: items, remaining: remaining)
    }
}

private struct PolarTooltipPlacement: Layout {
    let pointer: CGPoint
    let viewport: CGRect

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        proposal.replacingUnspecifiedDimensions()
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        guard let tooltip = subviews.first else { return }
        let width = min(260, max(0, viewport.width - 16))
        let ideal = tooltip.sizeThatFits(.unspecified)
        let size = tooltip.sizeThatFits(.init(width: min(ideal.width, width), height: nil))
        let right = pointer.x + 20
        let x = right + size.width <= viewport.maxX ? right : pointer.x - 20 - size.width
        let y = min(pointer.y, viewport.maxY - size.height - 8)
        tooltip.place(at: CGPoint(x: bounds.minX + max(viewport.minX + 8, x),
                                  y: bounds.minY + max(viewport.minY + 8, y)),
                      anchor: .topLeading, proposal: .init(size))
    }
}

private struct PolarChartTooltip: View {
    struct Item: Identifiable {
        let id: Int
        let name: String
        let value: String
        let colourIndex: Int
    }

    let label: String
    let items: [Item]
    var remaining: Int = 0
    /// The label's and names' exact bytes, so SwiftUI sees an equivalent respelling as a change.
    private let exact: ExactTexts
    @Environment(\.intelligentTheme) private var theme

    init(label: String, items: [Item], remaining: Int = 0) {
        self.label = label
        self.items = items
        self.remaining = remaining
        exact = ExactTexts(texts: [label] + items.map(\.name))
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text(verbatim: label)
                .id(ExactText(text: label))
                .fontWeight(.semibold)
                .accessibilityAddTraits(.isHeader)
            ForEach(items) { item in
                HStack(alignment: .top, spacing: 4) {
                    RoundedRectangle(cornerRadius: 2)
                        .fill(ChartPalette.colour(item.colourIndex, in: theme))
                        .frame(width: 10, height: 10)
                        .padding(.top, 2)
                        .accessibilityHidden(true)
                    if items.count + remaining <= 2 {
                        VStack(alignment: .leading, spacing: 4) {
                            Text(verbatim: item.name).id(ExactText(text: item.name))
                            Text(verbatim: item.value)
                        }
                    } else {
                        Text(verbatim: item.name).id(ExactText(text: item.name))
                        Spacer(minLength: 8)
                        Text(verbatim: item.value)
                    }
                }
            }
            if remaining > 0 {
                Text(verbatim: "Click to view all \(remaining)")
            }
        }
        .font(.caption)
        .padding(6)
        .background(.regularMaterial, in: RoundedRectangle(cornerRadius: 4))
        .allowsHitTesting(false)
    }
}

// Pointer movement within a wedge updates the tooltip without rebuilding all
// of the sector marks. The active wedge is drawn separately, over the rest.
private struct PolarSectorDrawing: View, Equatable {
    private struct Paint {
        let sector: PolarChartGeometry.Sector
        let colour: Color
        let inset: CGFloat

        var start: Double { sector.start }
        var end: Double { sector.end }
    }

    let geometry: PolarChartGeometry
    let radius: CGFloat
    let activeID: PolarChartData.Slice.ID?
    @Environment(\.intelligentTheme) private var theme

    nonisolated static func == (lhs: Self, rhs: Self) -> Bool {
        lhs.radius == rhs.radius && lhs.activeID == rhs.activeID && lhs.geometry == rhs.geometry
    }

    var body: some View {
        sectors(geometry.sectors, highlight: false)
            .overlay {
                if let activeID, let active = geometry.sectors.first(where: { $0.slice.id == activeID }) {
                    sectors([active], highlight: true)
                        .offset(active.hoverOffset)
                }
            }
            .allowsHitTesting(false)
    }

    private func sectors(_ sectors: [PolarChartGeometry.Sector], highlight: Bool) -> some View {
        let inset = geometry.inset(radius: radius)
        let donut = geometry.kind == .donut
        let paints = sectors.compactMap { sector -> Paint? in
            if !highlight, sector.slice.id == activeID { return nil }
            let colour = ChartPalette.polarColour(sector.slice.colourIndex, in: theme,
                                                 highlighted: highlight, dimmed: !highlight && activeID != nil)
            return Paint(sector: sector, colour: colour, inset: sector.isFullCircle ? 0 : inset)
        }
        let band = donut ? radius * PolarChartGeometry.bandInner : 0
        let hole = radius * PolarChartGeometry.hole
        let track = theme.surface.color.opacity(!highlight && activeID != nil ? 0.4 : 1)
        let center = CGPoint(x: radius / 0.45, y: radius / 0.45)
        var bandPaints: [Paint] = []
        var trackPaints: [Paint] = []
        var tapered: [(Path, Color)] = []
        if donut {
            for paint in paints {
                if let path = paint.sector.collapsedPath(center: center, inner: band, outer: radius, inset: paint.inset) {
                    tapered.append((path, paint.colour))
                } else {
                    bandPaints.append(paint)
                }
                if let path = paint.sector.collapsedPath(center: center, inner: hole, outer: band, inset: paint.inset) {
                    tapered.append((path, track))
                } else {
                    trackPaints.append(paint)
                }
            }
        } else {
            bandPaints = paints
        }
        let tips = tapered
        return Chart {
            // Include the full turn in the scale even when only the highlight
            // is drawn or zero-weight rows occupy part of the donut's padding.
            SectorMark(angle: .value("Angle", 0..<PolarChartGeometry.turn), outerRadius: .fixed(0))
                .foregroundStyle(Color.clear)
            if donut {
                SectorPlot(trackPaints, angle: .value("Angle", \.start, \.end),
                           innerRadius: .fixed(hole), outerRadius: .fixed(band), angularInset: \.inset)
                    .foregroundStyle(track)
            }
            SectorPlot(bandPaints, angle: .value("Angle", \.start, \.end),
                       innerRadius: .fixed(band), outerRadius: .fixed(radius), angularInset: \.inset)
                .foregroundStyle(\.colour)
        }
        .chartLegend(.hidden)
        .overlay {
            if !tips.isEmpty {
                Canvas { context, _ in
                    for (path, colour) in tips { context.fill(path, with: .color(colour)) }
                }
            }
        }
    }
}
