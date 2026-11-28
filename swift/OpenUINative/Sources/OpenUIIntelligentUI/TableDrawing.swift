// Upstream's lib/Table on #252's table mechanism: shared column tracks, row
// offsets measured up front, and only the rows in view mounted. Cells keep
// to one line (react-components sets white-space: nowrap), so a row's height
// doesn't depend on the width the table is given.
//
// A component is only ever mounted in its drawn cell: a copy kept for
// measuring would run its effects again (a second web view, photo request
// or host onAppear) and keep every component of the table alive. So a
// component reports its size when its row mounts. Until then its row has a
// text row's height and its column its text's width, and the table settles
// in the next layout.
import OpenUINative
import SwiftUI

struct IntelligentTable: View {
    let data: TableData
    @State private var sizing = DataTableSizing()
    @State private var scrollbarHeight: CGFloat = 0
    @Environment(\.intelligentViewport) private var viewport
    @Environment(\.intelligentTheme) private var theme
    @Environment(\.self) private var environment

    init(element: Element, path: String) {
        data = TableData(element: element, path: path)
    }

    var body: some View {
        let style = DataTableStyle(compact: (viewport?.width ?? .infinity) <= 640)
        let shape = RoundedRectangle(cornerRadius: 14)
        DataTableExtent(sizing: sizing, data: data, style: style, environment: environment,
                        components: sizing.componentSizes, scrollbarHeight: scrollbarHeight) {
            GeometryReader { proxy in
                DataTableClip(data: data, sizing: sizing, style: style, size: proxy.size,
                              initialHeight: max(0, min(600, viewport?.height ?? 600))) {
                    scrollbarHeight = $0
                }
            }
            .layoutValue(key: DataTableRole.self, value: .drawing)
            ForEach(Array(data.columns.enumerated()), id: \.offset) { column, value in
                DataTableCell.heading(value, theme: theme)
                    .hidden().accessibilityHidden(true)
                    .layoutValue(key: DataTableRole.self, value: .heading(column))
            }
            MarkdownTableContent.words("Layout sample", metrics: MarkdownTableContent.body, theme: theme)
                .fixedSize()
                .hidden().accessibilityHidden(true)
                .layoutValue(key: DataTableRole.self, value: .sample)
        }
        .clipContainer(to: shape)
        .overlay {
            shape.strokeBorder(theme.border.color, lineWidth: 1).allowsHitTesting(false)
        }
        .accessibilityElement(children: .contain)
    }
}

/// The Markdown table's padding and type, which react-components' table
/// styles (not archived with the pinned library) stand in for.
struct DataTableStyle: Equatable {
    let compact: Bool
    var inset: CGFloat { compact ? 12 : 16 }
    func padding(header: Bool) -> CGFloat { header || compact ? 11 : 13 }
}

/// The text of every cell, and where the components are.
struct DataTableText: Equatable {
    let columns: [String]
    let rows: [[TableData.Cell]]

    init(_ data: TableData) {
        columns = data.columns
        rows = data.rows.map(\.cells)
    }
}

struct DataTableMeasurement: Equatable {
    let text: DataTableText
    /// Each column's least width: its widest cell, padding included.
    let minimums: [CGFloat]
    /// The header row, then each body row.
    let rows: ViewportRows
}

private struct DataTableRole: LayoutValueKey {
    enum Role: Equatable { case unspecified, drawing, heading(Int), sample }
    static let defaultValue = Role.unspecified
}

@MainActor
private struct DataTableExtent: @preconcurrency Layout {
    let sizing: DataTableSizing
    let data: TableData
    let style: DataTableStyle
    let environment: EnvironmentValues
    /// What each mounted component cell reported.
    let components: [String: CGSize]
    let scrollbarHeight: CGFloat

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        // The horizontal scroll view can collapse to zero width. Stack
        // flexibility probes at zero width do not need a row layout.
        guard proposal.width != 0 else { return .zero }
        let width = proposal.width.flatMap { $0.isFinite ? max(0, $0 - 2) : nil }
        let measurement = measure(subviews)
        let tracks = TableTracks(minimums: measurement.minimums, available: width)
        return CGSize(width: (width ?? tracks.width) + 2, height: measurement.rows.height + 2 + scrollbarHeight)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        guard bounds.width > 0 else { return }
        sizing.place(measure(subviews))
        for subview in subviews where subview[DataTableRole.self] == .drawing {
            subview.place(at: bounds.origin, anchor: .topLeading, proposal: ProposedViewSize(bounds.size))
        }
    }

    private func measure(_ subviews: Subviews) -> DataTableMeasurement {
        var headings = [CGSize](repeating: .zero, count: data.columns.count)
        var line: CGFloat = 0
        for subview in subviews {
            switch subview[DataTableRole.self] {
            case let .heading(column) where headings.indices.contains(column):
                headings[column] = subview.sizeThatFits(.unspecified)
            case .sample: line = subview.sizeThatFits(.unspecified).height
            default: break
            }
        }
        return sizing.measurement(of: DataTableText(data), style: style, environment: environment,
                                  headings: headings, line: line, components: components)
    }
}

/// The measurement the layout and the scroll content share. The layout
/// measures; the content reads what was placed last.
@MainActor @Observable
final class DataTableSizing {
    private struct Input: Equatable {
        let text: DataTableText
        let style: DataTableStyle
        let environment: MarkdownTableTextEnvironment
        let headings: [CGSize]
        let line: CGFloat
        let components: [String: CGSize]
    }

    private struct TextInput: Equatable {
        let text: DataTableText
        let environment: MarkdownTableTextEnvironment
    }

    @ObservationIgnored private var input: Input?
    @ObservationIgnored private var measured: DataTableMeasurement?
    @ObservationIgnored private var textInput: TextInput?
    /// Each body cell's text width, by row then column; nil for a component.
    @ObservationIgnored private var textWidths: [[CGFloat?]] = []
    @ObservationIgnored private var placed: DataTableMeasurement?
    @ObservationIgnored private var drawn: DataTableMeasurement?
    @ObservationIgnored private var publishing = false
    private var revision = 0
    /// The ideal size each component cell reported when its row mounted.
    private(set) var componentSizes: [String: CGSize] = [:]

    func report(_ size: CGSize, at path: String) {
        guard componentSizes[path] != size else { return }
        componentSizes[path] = size
    }

    func measurement(of text: DataTableText, style: DataTableStyle, environment: EnvironmentValues,
                     headings: [CGSize], line: CGFloat, components: [String: CGSize]) -> DataTableMeasurement {
        let input = Input(text: text, style: style, environment: MarkdownTableTextEnvironment(environment),
                          headings: headings, line: line, components: components)
        if input == self.input, let measured { return measured }
        let textInput = TextInput(text: text, environment: input.environment)
        if textInput != self.textInput {
            self.textInput = textInput
            textWidths = Self.widths(of: text, environment: environment)
        }
        let result = Self.measure(input, widths: textWidths)
        self.input = input
        measured = result
        return result
    }

    /// What the scroll content draws, for its own text only.
    func drawing(_ text: DataTableText) -> DataTableMeasurement? {
        _ = revision
        drawn = placed
        return placed?.text == text ? placed : nil
    }

    func place(_ measurement: DataTableMeasurement) {
        placed = measurement
        guard measurement != drawn, !publishing else { return }
        publishing = true
        Task { @MainActor [weak self] in
            guard let self else { return }
            // Notify the content after SwiftUI finishes the current placement.
            revision &+= 1
            publishing = false
        }
    }

    private static func measure(_ input: Input, widths: [[CGFloat?]]) -> DataTableMeasurement {
        let text = input.text
        let style = input.style
        let inset = 2 * style.inset
        guard !text.columns.isEmpty else {
            return DataTableMeasurement(text: text, minimums: [],
                                        rows: ViewportRows(heights: text.rows.map { _ in 0 }, first: 0))
        }
        var minimums = input.headings.map { $0.width + inset }
        let rowPadding = 2 * style.padding(header: false)
        var heights: [CGFloat] = []
        heights.reserveCapacity(text.rows.count)
        for (index, row) in text.rows.enumerated() {
            var height: CGFloat = 0
            let rowWidths = widths.dropFirst(index).first ?? []
            for (column, cell) in row.enumerated() where minimums.indices.contains(column) {
                let size: CGSize
                switch cell {
                case .text(""): continue
                case .text:
                    size = CGSize(width: rowWidths.dropFirst(column).first.flatMap { $0 } ?? 0, height: input.line)
                case let .element(path):
                    // Not mounted yet: a text row's height, no width of its own.
                    size = input.components[path] ?? CGSize(width: 0, height: input.line)
                }
                minimums[column] = max(minimums[column], size.width + inset)
                height = max(height, size.height)
            }
            heights.append(height + rowPadding + (index + 1 < text.rows.count ? 1 : 0))
        }
        let headingHeight = (input.headings.map(\.height).max() ?? 0) + 2 * style.padding(header: true) + 1
        return DataTableMeasurement(text: text, minimums: minimums,
                                    rows: ViewportRows(heights: heights, first: headingHeight))
    }

    /// One line of each text cell. Core Text measures plain cells; a single
    /// canvas resolves the rest with SwiftUI's text engine.
    private static func widths(of text: DataTableText, environment: EnvironmentValues) -> [[CGFloat?]] {
        var plain = SingleLineCells(available: .infinity, textCase: environment.textCase)
        var widths: [[CGFloat?]] = []
        var styled: [(row: Int, column: Int, text: String)] = []
        widths.reserveCapacity(text.rows.count)
        for (row, cells) in text.rows.enumerated() {
            widths.append(cells.enumerated().map { column, cell in
                guard case let .text(value) = cell, !value.isEmpty else { return nil }
                if let width = plain.width(value) { return width }
                styled.append((row, column, value))
                return 0
            })
        }
        guard !styled.isEmpty else { return widths }
        let theme = environment.intelligentTheme
        let sample = Canvas { context, _ in
            var measurer = TableTextContext(context: context, theme: theme)
            for cell in styled {
                let width = measurer.size(cell.text, width: nil).width
                if widths.indices.contains(cell.row), widths[cell.row].indices.contains(cell.column) {
                    widths[cell.row][cell.column] = width.rounded(.up)
                }
            }
        }
        .frame(width: 1, height: 1)
        .lineHeight(MarkdownTableContent.body.height.map { .exact(points: $0) })
        .environment(\.self, environment)
        _ = ImageRenderer(content: sample).cgImage
        return widths
    }
}

private struct DataTableClip: View {
    let data: TableData
    let sizing: DataTableSizing
    let style: DataTableStyle
    let size: CGSize
    let initialHeight: CGFloat
    var scrollbarHeightChanged: (CGFloat) -> Void
    @State private var visible: Range<CGFloat>?
    @State private var selectedRow: Int?

    var body: some View {
        let measurement = sizing.drawing(DataTableText(data))
        ScrollView(.horizontal) {
            if let measurement {
                let tracks = TableTracks(minimums: measurement.minimums, available: max(0, size.width - 2))
                DataTableRows(data: data, sizing: sizing, rows: measurement.rows, tracks: tracks, style: style,
                              visible: visible ?? 0..<initialHeight, selectedRow: selectedRow)
                    .padding(1)
                    .background {
                        ViewportReader { reading in
                            visible = reading?.range
                            selectedRow = reading?.selectedY.flatMap { measurement.rows.row(at: $0 - 1) }
                        }
                        .accessibilityHidden(true)
                    }
            }
        }
        // A legacy horizontal scrollbar adds to the ideal height. Let the
        // scroll view take that height and include it in the table's extent.
        .fixedSize(horizontal: false, vertical: true)
        .frame(width: size.width)
        .onGeometryChange(for: CGFloat?.self) { proxy in
            measurement.map { max(0, proxy.size.height - ($0.rows.height + 2)) }
        } action: { height in
            if let height { scrollbarHeightChanged(height) }
        }
    }
}

private struct DataTableRows: View {
    let data: TableData
    let sizing: DataTableSizing
    let rows: ViewportRows
    let tracks: TableTracks
    let style: DataTableStyle
    let visible: Range<CGFloat>
    let selectedRow: Int?

    var body: some View {
        // Convert from the scroll document to coordinates inside its border.
        let viewport = (visible.lowerBound - 1)..<(visible.upperBound - 1)
        ViewportRowStack(rows: rows, visible: viewport, retaining: selectedRow) { i, height in
            if i == 0 {
                DataTableRow(cells: data.columns.map(DataTableCell.Content.heading), data: data, sizing: sizing, tracks: tracks,
                             style: style, height: height, header: true, divider: true)
            } else if let row = data.rows.dropFirst(i - 1).first {
                DataTableRow(cells: row.cells.map(DataTableCell.Content.body), data: data, sizing: sizing, tracks: tracks,
                             style: style, height: height, header: false, divider: i < data.rows.count)
            }
        }
        .frame(width: tracks.width, alignment: .leading)
    }
}

private struct DataTableRow: View {
    let cells: [DataTableCell.Content]
    let data: TableData
    let sizing: DataTableSizing
    let tracks: TableTracks
    let style: DataTableStyle
    let height: CGFloat
    let header: Bool
    let divider: Bool
    @Environment(\.intelligentTheme) private var theme

    var body: some View {
        let cellHeight = max(0, height - (divider ? 1 : 0))
        VStack(spacing: 0) {
            HStack(spacing: 0) {
                ForEach(Array(zip(cells, tracks.widths).enumerated()), id: \.offset) { column, pair in
                    let right = data.rightAligned.dropFirst(column).first ?? false
                    DataTableCell(content: pair.0, data: data, sizing: sizing)
                        .padding(.horizontal, style.inset)
                        .frame(width: pair.1, height: cellHeight, alignment: right ? .trailing : .leading)
                        .background(header ? theme.surface.color : .clear)
                }
            }
            .frame(width: tracks.width, height: cellHeight, alignment: .leading)
            if divider {
                Rectangle().fill(theme.border.color).frame(height: 1)
                    .allowsHitTesting(false).accessibilityHidden(true)
            }
        }
    }
}

private struct DataTableCell: View {
    enum Content {
        case heading(String)
        case body(TableData.Cell)
    }

    let content: Content
    let data: TableData
    let sizing: DataTableSizing
    @Environment(\.intelligentTheme) private var theme

    var body: some View {
        switch content {
        case let .heading(text): Self.heading(text, theme: theme)
        case let .body(.text(text)):
            MarkdownTableContent.words(text, metrics: MarkdownTableContent.body, theme: theme).fixedSize()
        case let .body(.element(path)):
            if let element = data.elements[path] {
                ElementView(element: element, path: path).fixedSize()
                    .onGeometryChange(for: CGSize.self) { $0.size } action: { sizing.report($0, at: path) }
            }
        }
    }

    /// A header shows its text as it is: upstream doesn't pass it through Markdown.
    static func heading(_ text: String, theme: IntelligentTheme) -> some View {
        StyledWords(words: AttributedString(text), metrics: MarkdownTableContent.heading, color: theme.ink).fixedSize()
    }
}
