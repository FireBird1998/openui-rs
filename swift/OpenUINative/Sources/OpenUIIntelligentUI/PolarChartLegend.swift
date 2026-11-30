import SwiftUI

struct PolarChartLegend: View {
    nonisolated static let sideHeight: CGFloat = 296
    private static let rowHeight: CGFloat = 32
    private static let previewCount = 6

    let kind: PolarChartKind
    let data: PolarChartData
    let total: Double
    let beside: Bool
    let hidden: Set<PolarChartData.Label>
    @Binding var showAll: Bool
    @Binding var activeLabel: PolarChartData.Label?
    let tracksPointer: Bool
    let toggle: (PolarChartData.Label) -> Void

    @Environment(\.intelligentTheme) private var theme
    @State private var scrollPosition = ScrollPosition()
    @State private var window = ScrollWindow()

    private struct ScrollWindow: Equatable {
        var top: CGFloat = 0
        var maximum: CGFloat = 0
    }

    var body: some View {
        if beside {
            if CGFloat(data.slices.count) * Self.rowHeight > Self.sideHeight {
                VStack(spacing: 0) {
                    scrollHeader
                    ScrollView(.vertical) {
                        LazyVStack(spacing: 0) { rows(data.slices[...]) }
                    }
                    .scrollPosition($scrollPosition)
                    .scrollIndicators(.hidden)
                    .onScrollGeometryChange(for: ScrollWindow.self) { geometry in
                        ScrollWindow(top: max(0, geometry.contentOffset.y),
                                     maximum: max(0, geometry.contentSize.height - geometry.containerSize.height))
                    } action: { _, current in window = current }
                    .clipContainer()
                }
                .frame(height: Self.sideHeight)
            } else {
                VStack(spacing: 0) { rows(data.slices[...]) }
                    .frame(height: Self.sideHeight)
            }
        } else {
            VStack(spacing: 4) {
                LazyVStack(spacing: 0) {
                    rows(showAll ? data.slices[...] : data.slices.prefix(Self.previewCount))
                }
                if data.slices.count > Self.previewCount {
                    Button(showAll ? "Show less" : "Show more") { showAll.toggle() }
                        .frame(maxWidth: .infinity)
                }
            }
        }
    }

    private var scrollHeader: some View {
        HStack(spacing: 6) {
            Text(verbatim: "\(data.slices.count) labels")
                .lineLimit(1)
                .foregroundStyle(theme.muted.color)
            Spacer(minLength: 0)
            scrollButton(up: true).disabled(window.top <= 0.5)
            scrollButton(up: false).disabled(window.top >= window.maximum - 0.5)
        }
        .font(.system(size: 14, design: theme.font))
        .padding(.leading, 18)
        .padding(.trailing, 6)
        .frame(height: Self.rowHeight)
    }

    private func scrollButton(up: Bool) -> some View {
        Button {
            let step = up ? -Self.rowHeight : Self.rowHeight
            scrollPosition.scrollTo(y: max(0, min(window.maximum, window.top + step)))
        } label: {
            // The template image this replaced drew in the label's primary colour.
            if let icon = LucideDrawing(name: up ? "chevron-up" : "chevron-down", tint: .primary) {
                icon.frame(width: 12, height: 12)
            }
        }
        .accessibilityLabel(up ? "Scroll legend up" : "Scroll legend down")
    }

    private func rows(_ slices: ArraySlice<PolarChartData.Slice>) -> some View {
        ForEach(slices) { slice in
            let isHidden = hidden.contains(slice.label)
            let active = activeLabel == slice.label
            let value = data.legendValue(slice, total: total)
            let label = singleLineLabel(slice.label.text)
            Button {
                toggle(slice.label)
            } label: {
                HStack(spacing: 8) {
                    RoundedRectangle(cornerRadius: 2)
                        .fill(ChartPalette.colour(slice.colourIndex, in: theme))
                        .frame(width: 10, height: 10)
                        .scaleEffect(active ? 1.3 : 1)
                        .frame(width: 32)
                        .layoutPriority(kind == .radial ? 1 : 0)
                    Text(verbatim: label).id(ExactText(text: label)).lineLimit(1)
                    Spacer(minLength: 2)
                    Text(verbatim: value).lineLimit(1).fixedSize().layoutPriority(kind == .radial ? 1 : 0)
                }
                .padding(.horizontal, 8)
                .frame(maxWidth: .infinity)
                .frame(height: Self.rowHeight)
                .font(.system(size: 14, design: theme.font))
                .foregroundStyle(theme.ink.color)
                .background(active ? theme.surface.color : .clear, in: RoundedRectangle(cornerRadius: theme.radiusMd))
                .opacity(isHidden ? 0.3 : 1)
                .contentShape(Rectangle())
            }
            .buttonStyle(.plain)
            .accessibilityLabel(Text(exactly: (isHidden ? "Show " : "Hide ") + label + ", " + value))
            .onHover { over in
                guard tracksPointer else { return }
                if over {
                    activeLabel = slice.label
                } else if activeLabel == slice.label {
                    activeLabel = nil
                }
            }
        }
    }

    private func singleLineLabel(_ text: String) -> String {
        // CSS nowrap collapses spaces, tabs and line breaks, preserving
        // nonbreaking spaces and the original category key.
        text.unicodeScalars.split { scalar in
            scalar == " " || scalar == "\t" || scalar == "\n" || scalar == "\r"
        }.map(String.init).joined(separator: " ")
    }
}

struct RadarLegend: View {
    let series: [PolarChartData.Slice]
    let hidden: Set<PolarChartData.Label>
    @Binding var expanded: Bool
    let toggle: (PolarChartData.Label) -> Void
    @Environment(\.intelligentTheme) private var theme

    var body: some View {
        if !series.isEmpty {
            Group {
                if expanded {
                    RadarLegendRows {
                        ForEach(series) { item($0) }
                        disclosure("Show Less")
                    }
                } else {
                    let line = RadarLegendLine(series: series)
                    line {
                        GeometryReader { bounds in
                            let count = line.visibleCount(width: bounds.size.width)
                            HStack(spacing: 12) {
                                ForEach(series.prefix(count)) { item($0) }
                                if count < series.count {
                                    disclosure("\(series.count - count) more")
                                        .fixedSize()
                                }
                            }
                            .frame(maxWidth: .infinity, maxHeight: .infinity)
                        }
                    }
                    .clipContainer()
                }
            }
            .padding(.top, 12)
        }
    }

    private func item(_ slice: PolarChartData.Slice) -> some View {
        let hidden = hidden.contains(slice.label)
        return Button { toggle(slice.label) } label: {
            HStack(spacing: 6) {
                RoundedRectangle(cornerRadius: 2)
                    .fill(ChartPalette.colour(slice.colourIndex, in: theme))
                    .frame(width: 10, height: 10)
                Text(verbatim: slice.label.text).id(ExactText(text: slice.label.text))
                    .lineLimit(1)
                    .font(.system(size: 12, design: theme.font))
                    .foregroundStyle(theme.muted.color)
            }
            .opacity(hidden ? 0.3 : 1)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(Text(exactly: (hidden ? "Show " : "Hide ") + slice.label.text))
    }

    private func disclosure(_ title: String) -> some View {
        Button {
            expanded.toggle()
        } label: {
            HStack(spacing: 6) {
                Text(verbatim: title)
                // The template image this replaced drew in the label's ink colour.
                if let icon = LucideDrawing(name: expanded ? "chevron-up" : "chevron-down", tint: theme.ink.color) {
                    icon.frame(width: 14, height: 14)
                }
            }
            .font(.system(size: 14, design: theme.font))
            .foregroundStyle(theme.ink.color)
            .padding(.horizontal, 11)
            .frame(height: RadarLegendLine.buttonHeight)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .accessibilityLabel(Text(verbatim: title))
    }
}

private struct RadarLegendLine: Layout {
    let series: [PolarChartData.Slice]
    static let buttonHeight: CGFloat = 32

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.width ?? 300
        let height = visibleCount(width: width) < series.count ? Self.buttonHeight : RadarLabel.lineHeight
        return CGSize(width: width, height: height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        subviews.first?.place(at: bounds.origin, anchor: .topLeading, proposal: .init(bounds.size))
    }

    func visibleCount(width: CGFloat) -> Int {
        func fit(reserving button: CGFloat) -> Int {
            var used = button
            var count = 0
            for item in series {
                used += RadarLabel.measure(item.label.text) + 22 + (count == 0 ? 0 : 12)
                if used > width { break }
                count += 1
            }
            return max(1, count)
        }
        var count = fit(reserving: 0)
        if count == series.count { return count }
        while count > 1 {
            let buttonWidth = RadarLabel.measure("\(series.count - count) more", size: 14) + 42
            let fitting = fit(reserving: buttonWidth)
            // A changed button width can only reduce the visible prefix.
            if fitting >= count { break }
            count = fitting
        }
        return count
    }
}

private struct RadarLegendRows: Layout {
    private let gap: CGFloat = 12

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.width ?? 300
        let rows = rows(width: width, subviews: subviews)
        return CGSize(width: width, height: rows.reduce(0) { $0 + $1.height } + CGFloat(max(0, rows.count - 1)) * gap)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        var y = bounds.minY
        for row in rows(width: bounds.width, subviews: subviews) {
            var x = bounds.midX - row.width / 2
            for (view, size) in row.items {
                view.place(at: CGPoint(x: x, y: y + row.height / 2), anchor: .leading, proposal: .init(size))
                x += size.width + gap
            }
            y += row.height + gap
        }
    }

    private struct Row {
        var width: CGFloat = 0
        var height: CGFloat = 0
        var items: [(LayoutSubview, CGSize)] = []
    }

    private func rows(width: CGFloat, subviews: Subviews) -> [Row] {
        var rows: [Row] = []
        var row = Row()
        for view in subviews {
            let ideal = view.sizeThatFits(.unspecified)
            let size = view.sizeThatFits(.init(width: min(width, ideal.width), height: nil))
            if !row.items.isEmpty, row.width + gap + size.width > width {
                rows.append(row)
                row = Row()
            }
            row.width += (row.items.isEmpty ? 0 : gap) + size.width
            row.height = max(row.height, size.height)
            row.items.append((view, size))
        }
        if !row.items.isEmpty { rows.append(row) }
        return rows
    }
}
