// What upstream's lib/Table draws, before any view: its columns, the rows
// that are lists, one cell per column, and which columns align right.
import OpenUINative

struct TableData {
    enum Cell: Equatable {
        /// Text through upstream's `inline()` Markdown, or a formatted number.
        case text(String)
        /// A component, drawn at its own path.
        case element(path: String)
    }

    struct Row: Equatable {
        /// The row's index in `rows`, counting the dropped ones.
        let index: Int
        /// At most one cell per column, in column order. A short row's
        /// missing cells draw empty.
        let cells: [Cell]
    }

    let columns: [String]
    let rows: [Row]
    let rightAligned: [Bool]
    /// The component cells by path. Kept apart, since elements aren't Equatable.
    let elements: [String: Element]

    init(element: Element, path: String) {
        if case let .list(items)? = element.prop("columns") {
            columns = items.map { TextPart(id: "", value: $0).string }
        } else {
            columns = []
        }
        // Rows that are not lists are dropped. Only as many cells as there
        // are columns are drawn; a short row's missing cells draw empty.
        // Nothing here visits a cell the input doesn't hold.
        let count = columns.count
        let rowsPath = ElementPath.child(of: path, "rows")
        var elements: [String: Element] = [:]
        var rows: [Row] = []
        var counted = [Bool](repeating: false, count: count)
        var left = [Bool](repeating: false, count: count)
        if case let .list(items)? = element.prop("rows") {
            for (index, item) in items.enumerated() {
                guard case let .list(values) = item else { continue }
                let rowPath = ElementPath.child(of: rowsPath, String(index))
                var cells: [Cell] = []
                cells.reserveCapacity(min(count, values.count))
                for (column, value) in values.prefix(count).enumerated() {
                    switch Self.alignment(of: value) {
                    case .ignored: break
                    case .number: if counted.indices.contains(column) { counted[column] = true }
                    case .other: if left.indices.contains(column) { left[column] = true }
                    }
                    switch value {
                    case let .element(child):
                        let cellPath = ElementPath.child(of: rowPath, String(column))
                        elements[cellPath] = child
                        cells.append(.element(path: cellPath))
                    case let .scalar(.number(number)):
                        cells.append(.text(Self.numberText(number)))
                    default:
                        cells.append(.text(TextPart(id: "", value: value).string))
                    }
                }
                rows.append(Row(index: index, cells: cells))
            }
        }
        self.rows = rows
        rightAligned = zip(counted, left).map { $0 && !$1 }
        self.elements = elements
    }

    /// `value.toLocaleString("en-US", {maximumFractionDigits: 2})`.
    static func numberText(_ value: Double) -> String {
        if value.isNaN { return "NaN" }
        if value.isInfinite { return value < 0 ? "-∞" : "∞" }
        return upstreamLocaleNumber(value)
    }

    enum Alignment { case ignored, number, other }

    /// A column aligns right, header too, when every cell that is not empty
    /// is a number or an amount. Missing, null and "" cells, and "n/a", "—",
    /// "–" and "-" (trimmed, any case), are ignored. A column of only
    /// ignored cells aligns left.
    static func alignment(of cell: PropValue) -> Alignment {
        switch cell {
        case .scalar(.null), .scalar(.string("")): return .ignored
        case .scalar(.number): return .number
        case let .scalar(.string(text)):
            let trimmed = Array(JavaScript.trim(text))
            if isEmptyMarker(trimmed) { return .ignored }
            return isAmount(trimmed) ? .number : .other
        default: return .other
        }
    }

    /// `/^(n\/a|—|–|-)$/i`.
    static func isEmptyMarker(_ units: [UInt16]) -> Bool {
        switch units.map({ (65...90).contains($0) ? $0 + 32 : $0 }) {
        case [0x6E, 0x2F, 0x61], [0x2014], [0x2013], [0x2D]: true
        default: false
        }
    }

    /// Upstream's NUMERIC, `/^[-+−]?[$€£¥₹]?\s?\d[\d,]*(\.\d+)?\s?(%|[kKmMbB]|bn)?$/`,
    /// on UTF-16 units: `\d` is ASCII and `\s` is JavaScript's whitespace.
    /// No part can match what the next part starts with, so one greedy pass
    /// decides it.
    static func isAmount(_ units: [UInt16]) -> Bool {
        var rest = units[...]
        func take(_ matches: (UInt16) -> Bool) -> Bool {
            guard let unit = rest.first, matches(unit) else { return false }
            rest.removeFirst()
            return true
        }
        func digit(_ unit: UInt16) -> Bool { (0x30...0x39).contains(unit) }
        _ = take { $0 == 0x2D || $0 == 0x2B || $0 == 0x2212 }
        _ = take { [0x24, 0x20AC, 0xA3, 0xA5, 0x20B9].contains($0) }
        _ = take(JavaScript.isWhitespace)
        guard take(digit) else { return false }
        while take({ digit($0) || $0 == 0x2C }) {}
        if rest.first == 0x2E, rest.dropFirst().first.map(digit) == true {
            rest.removeFirst()
            while take(digit) {}
        }
        _ = take(JavaScript.isWhitespace)
        switch Array(rest) {
        case [], [0x25], [0x6B], [0x4B], [0x6D], [0x4D], [0x62], [0x42], [0x62, 0x6E]: return true
        default: return false
        }
    }
}
