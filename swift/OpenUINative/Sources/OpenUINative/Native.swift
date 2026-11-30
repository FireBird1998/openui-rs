import Charts
import SwiftUI

/// Draws an element: as the app's own component when the app has one for it,
/// natively when its component is one this package knows and its props make
/// sense, and otherwise as the app's fallback.
///
/// Drawn from a `LiveProgram`, it draws the evaluated tree and redraws when
/// the store changes; buttons run their actions and inputs read and write
/// state. An element drawn on its own (a parse result, or a child an app's
/// component draws) takes the live program from the environment, if any.
/// An element of an evaluated tree knows its own path, so an app's component
/// draws its children with `ElementView(element: child)` and nothing more.
public struct ElementView: View {
    private enum Source {
        case element(Element, path: String)
        case live(LiveProgram)
    }

    private let source: Source
    @Environment(\.elementDrawing) private var drawing
    @Environment(\.liveProgram) private var liveProgram

    /// Draws `element` at its own path in the evaluated tree it came from;
    /// `path` is used only for an element without one (a parse result's).
    public init(element: Element, path: String = ElementPath.root) {
        source = .element(element, path: element.path ?? path)
    }

    /// Draws the live program's evaluated tree; nothing while it has no root.
    public init(live: LiveProgram) {
        source = .live(live)
    }

    public var body: some View {
        switch source {
        case let .element(element, path):
            if let drawn = drawing.view(for: element, path: path, library: liveProgram?.library) {
                drawing.chrome(drawn, element, path)
            } else {
                drawing.fallback(element, path)
            }
        case let .live(live):
            LiveRoot(live: live).id(ObjectIdentifier(live))
        }
    }
}

/// A live program's tree, and the view lifecycle its queries follow: they
/// pause when the last view drawing the program disappears and resume when
/// one appears.
private struct LiveRoot: View {
    let live: LiveProgram

    var body: some View {
        ZStack {
            if let root = live.root {
                ElementView(element: root).environment(\.liveProgram, live)
            }
        }
        .onAppear { live.viewAppeared() }
        .onDisappear { live.viewDisappeared() }
    }
}

/// How an app extends the drawing, set with `.environment(\.elementDrawing, …)`.
public struct ElementDrawing: Sendable {
    public typealias Draw = @MainActor @Sendable (Element, _ path: String) -> AnyView

    /// The app's own components, asked first; nil leaves the element to this package.
    public var component: @MainActor @Sendable (Element, _ path: String) -> AnyView?
    /// Wraps every component drawn, the app's or this package's.
    public var chrome: @MainActor @Sendable (AnyView, Element, _ path: String) -> AnyView
    /// Draws an element nothing else could: an unknown component, or props that make no sense.
    public var fallback: Draw

    @MainActor fileprivate func view(for element: Element, path: String, library: Library?) -> AnyView? {
        if let view = component(element, path) { return view }
        if let library, !library.components.isEmpty,
           let declared = library.components[Data(element.typeName.utf8)] {
            return declared.draw?(element, path)
        }
        return NativeComponents.view(for: element, path: path)
    }

    /// With nothing given: no components of the app's own, no wrapping, and
    /// the component's name where an element couldn't be drawn.
    public init(
        component: @escaping @MainActor @Sendable (Element, _ path: String) -> AnyView? = { _, _ in nil },
        chrome: (@MainActor @Sendable (AnyView, Element, _ path: String) -> AnyView)? = nil,
        fallback: Draw? = nil
    ) {
        self.component = component
        self.chrome = chrome ?? { view, _, path in AnyView(view.id(path)) }
        self.fallback = fallback ?? { element, path in AnyView(UnknownElement(element: element).id(path)) }
    }
}

extension EnvironmentValues {
    @Entry public var elementDrawing = ElementDrawing()
    /// The live program being drawn, for components that read or write its
    /// state or run its actions; nil when drawing a parse result.
    @Entry public var liveProgram: LiveProgram? = nil
    /// The name of the form being drawn, for inputs' fields and actions' events.
    @Entry public var formName: String? = nil
}

/// The default fallback: the component's name, marked as not drawn.
struct UnknownElement: View {
    let element: Element

    var body: some View {
        Label(element.typeName, systemImage: "questionmark.square.dashed")
            .font(.callout.monospaced())
            .foregroundStyle(.secondary)
    }
}

/// The components drawn natively: the most used in upstream's example library.
/// Their child parts (columns, select items, series, slices, tab items) are
/// drawn by their parents.
@MainActor
public enum NativeComponents {
    public static let names: Set<String> = [
        "TextContent", "Stack", "Card", "CardHeader", "Button", "Buttons", "Table", "Form",
        "FormControl", "Input", "Select", "LineChart", "BarChart", "PieChart", "Tabs", "Tag",
        "Callout", "TextCallout", "TextArea", "RadioGroup", "CheckBoxGroup", "Slider", "DatePicker", "Chips", "OptionCards",
    ]

    /// The native view for `element`, or nil to draw it as a labeled box.
    public static func view(for element: Element, path: String) -> AnyView? {
        let props = PropReader(element: element)
        do {
            switch element.typeName {
            case "TextContent": return AnyView(try TextContentView(props))
            case "Stack": return AnyView(try StackView(props, path: path, card: nil))
            case "Card": return AnyView(try StackView(props, path: path, card: props.keyword("variant", "card")))
            case "CardHeader": return AnyView(try CardHeaderView(props))
            case "Button": return AnyView(try ButtonView(props))
            case "Buttons": return AnyView(try ButtonsView(props, path: path))
            case "Table": return AnyView(try TableView(props, path: path))
            case "Form": return AnyView(try FormView(props, path: path))
            case "FormControl": return AnyView(try FormControlView(props, path: path))
            case "Input": return AnyView(try InputView(props))
            case "Select": return AnyView(try SelectView(props))
            case "TextArea", "RadioGroup", "CheckBoxGroup", "Slider", "DatePicker", "Chips", "OptionCards":
                return AnyView(try SystemFieldView(props))
            case "LineChart": return AnyView(try SeriesChart(props, kind: .line))
            case "BarChart": return AnyView(try SeriesChart(props, kind: .bar))
            case "PieChart": return AnyView(try PieChartView(props))
            case "Tabs": return AnyView(try TabsView(props, path: path))
            case "Tag": return AnyView(try TagView(props))
            case "Callout", "TextCallout": return AnyView(try CalloutView(props))
            default: return nil
            }
        } catch {
            return nil
        }
    }
}

// MARK: Pieces shared by the components

/// A list prop's items: elements drawn as elements, text as text, nulls skipped.
struct Items: View {
    let items: [PropValue]
    /// The list's path; item `i` sits at `<path>/i`.
    let path: String
    let stretch: Bool

    var body: some View {
        ForEach(Array(items.enumerated()), id: \.offset) { i, item in
            Item(value: item, path: ElementPath.child(of: path, String(i)))
                .frame(maxWidth: stretch ? .infinity : nil, alignment: .leading)
        }
    }
}

struct Item: View {
    let value: PropValue
    let path: String

    var body: some View {
        switch value {
        case let .element(element): ElementView(element: element, path: path)
        case .scalar(.null): EmptyView()
        case let .scalar(.string(s)): Text(s)
        case .expression: PieceText(piece: .dynamic(value.summary))
        default: Text(value.summary).font(.body.monospaced()).foregroundStyle(.secondary)
        }
    }
}

struct PieceText: View {
    let piece: TextPiece

    var body: some View {
        switch piece {
        case let .literal(s):
            Text(s)
        case let .dynamic(source):
            Text(source)
                .italic()
                .foregroundStyle(.secondary)
                .help("Not evaluated: its expression failed or was cut (see the runtime errors), or there's no runtime")
        }
    }
}

extension TextPiece {
    var plain: String {
        switch self {
        case let .literal(s): s
        case let .dynamic(source): source
        }
    }
}

enum Spacing {
    static func of(_ gap: String) -> CGFloat {
        switch gap {
        case "none": 0
        case "xs": 4
        case "s": 8
        case "l": 16
        case "xl": 24
        case "2xl": 32
        default: 12
        }
    }
}

enum Tone {
    static func color(_ variant: String) -> Color {
        switch variant {
        case "info": .blue
        case "success": .green
        case "warning": .orange
        case "error", "danger": .red
        default: .gray
        }
    }

    static func symbol(_ variant: String) -> String {
        switch variant {
        case "info": "info.circle.fill"
        case "success": "checkmark.circle.fill"
        case "warning": "exclamationmark.triangle.fill"
        case "error", "danger": "xmark.octagon.fill"
        default: "text.bubble.fill"
        }
    }
}

// MARK: Text and layout

struct TextContentView: View {
    let text: TextPiece
    let size: String

    init(_ props: PropReader) throws {
        text = try props.text("text")
        size = props.keyword("size", "default")
    }

    var body: some View {
        PieceText(piece: text)
            .font(font)
            .fixedSize(horizontal: false, vertical: true)
            .frame(maxWidth: .infinity, alignment: .leading)
    }

    private var font: Font {
        switch size {
        case "small": .callout
        case "large": .title3
        case "small-heavy": .callout.weight(.semibold)
        case "large-heavy": .title.weight(.bold)
        default: .body
        }
    }
}

/// Stack, and Card, which is a stack on a surface.
struct StackView: View {
    let children: [PropValue]
    let path: String
    let row: Bool
    let gap: CGFloat
    let align: String
    let justify: String
    let wrap: Bool
    /// The card variant, or nil for a plain stack.
    let card: String?

    init(_ props: PropReader, path: String, card: String?) throws {
        children = try props.list("children")
        self.path = ElementPath.child(of: path, "children")
        row = props.keyword("direction", "column") == "row"
        gap = Spacing.of(props.keyword("gap", "m"))
        align = props.keyword("align", row ? "start" : "stretch")
        justify = props.keyword("justify", "start")
        wrap = props.bool("wrap")
        self.card = card
    }

    var body: some View {
        surface(stack)
    }

    @ViewBuilder private var stack: some View {
        if row && wrap {
            FlowLayout(spacing: gap) {
                Items(items: children, path: path, stretch: false)
            }
        } else if row {
            HStack(alignment: vertical, spacing: gap) {
                if ["center", "end", "around", "evenly"].contains(justify) { Spacer(minLength: 0) }
                ForEach(Array(children.enumerated()), id: \.offset) { i, child in
                    if i > 0, ["between", "around", "evenly"].contains(justify) { Spacer(minLength: 0) }
                    Item(value: child, path: ElementPath.child(of: path, String(i)))
                        .frame(maxWidth: justify == "start" ? .infinity : nil, alignment: .topLeading)
                }
                if ["center", "around", "evenly"].contains(justify) { Spacer(minLength: 0) }
            }
        } else {
            // Lazy, so only what's on screen is laid out: on the largest corpus
            // program, eager stacks made the worst redraw 267 ms, lazy ones 48
            // (ticket 05).
            LazyVStack(alignment: horizontal, spacing: gap) {
                Items(items: children, path: path, stretch: align == "stretch")
            }
            .frame(maxWidth: .infinity, alignment: Alignment(horizontal: horizontal, vertical: .top))
        }
    }

    private var horizontal: HorizontalAlignment {
        switch align {
        case "center": .center
        case "end": .trailing
        default: .leading
        }
    }

    private var vertical: VerticalAlignment {
        switch align {
        case "center": .center
        case "end": .bottom
        case "baseline": .firstTextBaseline
        default: .top
        }
    }

    @ViewBuilder private func surface(_ content: some View) -> some View {
        switch card {
        case nil:
            content
        case "sunk":
            content.padding(16).background(.quaternary.opacity(0.6), in: RoundedRectangle(cornerRadius: 12))
        case "clear":
            content.padding(4)
        default:
            content
                .padding(16)
                .background(.background, in: RoundedRectangle(cornerRadius: 12))
                .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(.separator))
                .shadow(color: .black.opacity(0.06), radius: 2, y: 1)
        }
    }
}

/// Lays children out in rows, wrapping when a row is full.
struct FlowLayout: Layout {
    let spacing: CGFloat

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let rows = arrange(width: proposal.width ?? .infinity, subviews: subviews)
        let height = rows.map(\.height).reduce(0, +) + spacing * CGFloat(max(rows.count - 1, 0))
        let width = rows.map(\.width).max() ?? 0
        return CGSize(width: proposal.width ?? width, height: height)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        var y = bounds.minY
        for row in arrange(width: bounds.width, subviews: subviews) {
            var x = bounds.minX
            for i in row.indices {
                let size = subviews[i].sizeThatFits(.unspecified)
                subviews[i].place(at: CGPoint(x: x, y: y), proposal: ProposedViewSize(size))
                x += size.width + spacing
            }
            y += row.height + spacing
        }
    }

    private struct Row {
        var indices: [Int] = []
        var width: CGFloat = 0
        var height: CGFloat = 0
    }

    private func arrange(width: CGFloat, subviews: Subviews) -> [Row] {
        var rows: [Row] = [Row()]
        for i in subviews.indices {
            let size = subviews[i].sizeThatFits(.unspecified)
            let needed = rows[rows.count - 1].indices.isEmpty ? size.width : rows[rows.count - 1].width + spacing + size.width
            if needed > width, !rows[rows.count - 1].indices.isEmpty {
                rows.append(Row())
            }
            let last = rows.count - 1
            rows[last].width += (rows[last].indices.isEmpty ? 0 : spacing) + size.width
            rows[last].height = max(rows[last].height, size.height)
            rows[last].indices.append(i)
        }
        return rows
    }
}

struct CardHeaderView: View {
    let title: TextPiece?
    let subtitle: TextPiece?

    init(_ props: PropReader) throws {
        title = try props.optionalText("title")
        subtitle = try props.optionalText("subtitle")
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 2) {
            if let title { PieceText(piece: title).font(.headline) }
            if let subtitle { PieceText(piece: subtitle).font(.subheadline).foregroundStyle(.secondary) }
        }
        .frame(maxWidth: .infinity, alignment: .leading)
    }
}

// MARK: Buttons and tags

struct ButtonView: View {
    let label: TextPiece
    let variant: String
    let destructive: Bool
    let size: String
    /// Upstream's primary button, which checks its form's fields first: the
    /// variant is "primary", or falsy and so primary by default.
    let primary: Bool
    /// The element it was drawn from: a click runs this element's action, if
    /// it's still what the tree holds.
    let element: Element
    @Environment(\.liveProgram) private var live
    @Environment(\.formName) private var formName
    @Environment(\.formContext) private var form

    init(_ props: PropReader) throws {
        label = try props.text("label")
        variant = props.keyword("variant", "primary")
        destructive = props.keyword("type", "normal") == "destructive"
        size = props.keyword("size", "medium")
        primary = switch props.value("variant") {
        case nil, .scalar(.string("primary"))?, .scalar(.string(""))?, .scalar(.bool(false))?, .scalar(.number(0))?: true
        default: false
        }
        element = props.element
    }

    var body: some View {
        let button = Button(role: destructive ? .destructive : nil) {
            guard let live, live.acceptsInteractions else { return }
            live.attempt {
                guard let element = live.current(element, form: formName) else { throw LiveProgram.stale }
                if let form, primary, Self.validates(PropReader(element: element).value("action")),
                   !form.validation.validate(enclosing: element, in: live, formName: formName) {
                    return
                }
                try live.run("action", of: element, message: label.plain, form: formName)
            }
        } label: {
            PieceText(piece: label)
        }
        .controlSize(controlSize)
        .disabled(!(live?.acceptsInteractions ?? true))
        switch variant {
        case "secondary": button.buttonStyle(.bordered)
        case "tertiary", "ghost": button.buttonStyle(.borderless)
        default: button.buttonStyle(.borderedProminent).tint(destructive ? .red : .accentColor)
        }
    }

    /// Whether a primary button checks its form before running `action`, as
    /// upstream's does: for a plan, when a step sends something away (a
    /// message to the assistant, a custom action, a mutation); for an older
    /// action object or no action at all, always.
    static func validates(_ action: PropValue?) -> Bool {
        guard case let .plan(plan)? = action else { return true }
        return plan.steps.contains { step in
            switch step["type"]?.string {
            case "continue_conversation", "custom_action": true
            case "run": step["refType"] == .string("mutation")
            default: false
            }
        }
    }

    private var controlSize: ControlSize {
        switch size {
        case "extra-small": .mini
        case "small": .small
        case "large": .large
        default: .regular
        }
    }
}

struct ButtonsView: View {
    let buttons: [PropValue]
    let path: String
    let row: Bool

    init(_ props: PropReader, path: String) throws {
        buttons = try props.list("buttons")
        self.path = ElementPath.child(of: path, "buttons")
        row = props.keyword("direction", "row") == "row"
    }

    var body: some View {
        if row {
            HStack(spacing: 8) { Items(items: buttons, path: path, stretch: false) }
                .frame(maxWidth: .infinity, alignment: .leading)
        } else {
            VStack(alignment: .leading, spacing: 8) { Items(items: buttons, path: path, stretch: false) }
        }
    }
}

struct TagView: View {
    let text: TextPiece
    let size: String
    let variant: String

    init(_ props: PropReader) throws {
        text = try props.text("text")
        size = props.keyword("size", "md")
        variant = props.keyword("variant", "neutral")
    }

    var body: some View {
        PieceText(piece: text)
            .font(size == "sm" ? .caption : size == "lg" ? .body : .callout)
            .padding(.horizontal, 8)
            .padding(.vertical, 2)
            .foregroundStyle(Tone.color(variant))
            .background(Tone.color(variant).opacity(0.15), in: Capsule())
    }
}

struct CalloutView: View {
    let variant: String
    let title: TextPiece?
    let description: TextPiece?

    init(_ props: PropReader) throws {
        variant = props.keyword("variant", "neutral")
        title = try props.optionalText("title")
        description = try props.optionalText("description")
        if title == nil, description == nil, !props.element.partial { throw PropReader.Unusable() }
    }

    var body: some View {
        HStack(alignment: .firstTextBaseline, spacing: 8) {
            Image(systemName: Tone.symbol(variant)).foregroundStyle(Tone.color(variant))
            VStack(alignment: .leading, spacing: 2) {
                if let title { PieceText(piece: title).bold() }
                if let description { PieceText(piece: description).foregroundStyle(.secondary) }
            }
            Spacer(minLength: 0)
        }
        .padding(12)
        .background(Tone.color(variant).opacity(0.1), in: RoundedRectangle(cornerRadius: 8))
        .overlay(RoundedRectangle(cornerRadius: 8).strokeBorder(Tone.color(variant).opacity(0.3)))
    }
}

// MARK: Tables and forms

struct TableView: View {
    struct Column {
        var label: String
        var type: String
        var data: [PropValue]
        var dataPath: String
        var isList: Bool
    }

    let columns: [Column]
    /// Bench supplies rows directly. In react-ui each column owns its cells.
    let rows: [PropValue]?
    let rowsPath: String
    let rowCount: Int
    @State private var page = 0
    private static let pageSize = 10
    /// The table it was drawn from: an action cell runs only while this is
    /// still what the tree holds.
    let element: Element
    @Environment(\.liveProgram) private var live
    @Environment(\.formName) private var formName
    @Environment(\.formContext) private var form

    init(_ props: PropReader, path: String) throws {
        let rows = try props.optionalList("rows")
        self.rows = rows
        let columnsPath = ElementPath.child(of: path, "columns")
        columns = try props.elements("columns", of: "Col").map { index, col in
            let reader = PropReader(element: col)
            let data = col.props.first { $0.name == "data" }?.value
            let cells: [PropValue]
            let isList: Bool
            // react-ui: `asArray(c.props?.data ?? [])`, so a column without
            // data is empty, and `c.props?.label ?? ""`.
            switch data {
            case let .list(items)?:
                cells = items
                isList = true
            case nil, .scalar(.null)?:
                cells = []
                isList = false
            case let item?:
                cells = [item]
                isList = false
            }
            let colPath = ElementPath.child(of: columnsPath, String(index))
            return Column(label: try reader.optionalText("label")?.plain ?? "", type: reader.keyword("type", "string"),
                          data: cells, dataPath: ElementPath.child(of: colPath, "data"), isList: isList)
        }
        rowCount = columns.lazy.map(\.data.count).max() ?? 0
        rowsPath = ElementPath.child(of: path, "rows")
        element = props.element
    }

    var body: some View {
        // react-ui returns null when no column is left once nulls are dropped.
        // A bench table, with rows, keeps its header and divider.
        if columns.isEmpty, rows == nil {
            EmptyView()
        } else {
            grid
        }
    }

    private var grid: some View {
        Grid(alignment: .leading, horizontalSpacing: 16, verticalSpacing: 8) {
            GridRow {
                ForEach(columns.enumerated(), id: \.offset) { _, column in
                    Text(column.label).font(.callout.weight(.semibold)).foregroundStyle(.secondary)
                        .gridColumnAlignment(column.type == "number" ? .trailing : .leading)
                }
            }
            Divider()
            if let rows {
                ForEach(rows.enumerated(), id: \.offset) { r, row in
                    GridRow {
                        if case let .list(cells) = row {
                            ForEach(columns.enumerated(), id: \.offset) { c, column in
                                let value = cells.dropFirst(c).first
                                if case let .scalar(.string(s))? = value, column.type == "action" {
                                    actionCell(s, row: r, column: c)
                                } else {
                                    cell(value, path: ElementPath.child(of: ElementPath.child(of: rowsPath, String(r)), String(c)))
                                }
                            }
                        } else {
                            Text(row.summary).foregroundStyle(.secondary).gridCellColumns(max(columns.count, 1))
                        }
                    }
                }
            } else {
                // Upstream pages column-oriented tables ten rows at a time.
                // A long column beside many short ones never builds a padded matrix.
                let lastPage = max(0, rowCount - 1) / Self.pageSize
                let current = min(page, lastPage)
                let start = current * Self.pageSize
                ForEach(start..<(start + min(Self.pageSize, rowCount - start)), id: \.self) { r in
                    GridRow {
                        ForEach(columns.enumerated(), id: \.offset) { _, column in
                            let value = column.data.dropFirst(r).first
                            cell(value, path: column.isList ? ElementPath.child(of: column.dataPath, String(r)) : column.dataPath)
                        }
                    }
                }
                if lastPage > 0 {
                    HStack {
                        Button("Previous page") { page = max(0, current - 1) }.disabled(current == 0)
                        Text("\(current + 1) / \(lastPage + 1)")
                        Button("Next page") { page = min(lastPage, current + 1) }.disabled(current == lastPage)
                    }
                    .gridCellColumns(max(columns.count, 1))
                }
            }
        }
    }

    /// A bench table's string action cell asks to continue the conversation with its text.
    private func actionCell(_ s: String, row: Int, column: Int) -> some View {
        Button(s) {
            guard let live, live.acceptsInteractions else { return }
            live.attempt {
                guard let current = live.current(element, form: formName) else { throw LiveProgram.stale }
                if let form, !form.validation.validate(enclosing: current, in: live, formName: formName) { return }
                try live.runActionCell(row: row, column: column, of: current, form: formName)
            }
        }
        .controlSize(.small)
        .disabled(!(live?.acceptsInteractions ?? true))
    }

    @ViewBuilder private func cell(_ value: PropValue?, path: @autoclosure () -> String) -> some View {
        switch value {
        case nil, .scalar(.null)?:
            Text("")
        case let .element(element)?:
            ElementView(element: element, path: path())
        case let .scalar(.number(n))?:
            Text(JSONValue.format(n)).monospacedDigit()
        case let .scalar(.string(s))?:
            Text(s)
        case let .scalar(.bool(b))?:
            // react-ui: `String(cell)`.
            Text(b ? "true" : "false")
        case let .list(items)?:
            // react-ui passes an object cell to `renderNode`, which draws a
            // list's items in turn.
            HStack(spacing: 6) { Items(items: items, path: path(), stretch: false) }
        case let value?:
            Text(value.summary).foregroundStyle(.secondary)
        }
    }
}

struct FormView: View {
    let name: String
    let fields: [PropValue]
    let buttons: Element?
    let path: String
    /// The fields' errors from the last check, kept while the form is drawn.
    @State private var validation = FormValidation()

    init(_ props: PropReader, path: String) throws {
        name = try props.text("name").plain
        fields = try props.list("fields")
        buttons = try props.optionalElement("buttons")
        self.path = path
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Items(items: fields, path: ElementPath.child(of: path, "fields"), stretch: true)
            if let buttons {
                ElementView(element: buttons, path: ElementPath.child(of: path, "buttons"))
            }
        }
        .environment(\.formName, name)
        .environment(\.formContext, FormContext(validation: validation))
    }
}

/// A labelled field. Inside a form, as upstream's does, it shows its input's
/// error in place of the hint and marks a field whose rules say `required`.
struct FormControlView: View {
    let label: TextPiece
    let input: Element?
    let hint: TextPiece?
    let path: String
    /// The input's name, which its error is kept under.
    let fieldName: String?
    let required: Bool
    @Environment(\.formContext) private var form

    init(_ props: PropReader, path: String) throws {
        label = try props.text("label")
        input = try props.element("input")
        hint = try props.optionalText("hint")
        self.path = path
        let inputProps = input.map { PropReader(element: $0) }
        fieldName = switch inputProps?.value("name") {
        case let .scalar(.string(name))?: name
        case let .record(fields)?: fields.first { $0.name == "name" }?.value.json.string
        default: nil
        }
        if case let .record(rules)? = inputProps?.value("rules"),
           case .scalar(.bool(true))? = rules.first(where: { $0.name == "required" })?.value {
            required = true
        } else {
            required = false
        }
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack(spacing: 2) {
                PieceText(piece: label)
                if required { Text("*").foregroundStyle(.red) }
            }
            .font(.callout.weight(.medium))
            if let input {
                ElementView(element: input, path: ElementPath.child(of: path, "input"))
            }
            if let error = fieldName.flatMap({ form?.validation.errors[$0] }) {
                Label(error, systemImage: "exclamationmark.circle")
                    .font(.caption)
                    .foregroundStyle(.red)
            } else if let hint {
                PieceText(piece: hint).font(.caption).foregroundStyle(.secondary)
            }
        }
    }
}

/// What an input or select shows and where typing goes: a binding marker's
/// state variable, or else the form field named by the input's name, which
/// starts as the value prop.
@MainActor struct FieldValue {
    let name: String
    let value: PropValue?
    /// The input it was drawn from; it writes only while that's still the
    /// one in the tree.
    let element: Element

    init(_ props: PropReader, name: String) {
        self.name = name
        value = props.value("value")
        element = props.element
    }

    /// What the field holds: the bound state variable, or the form field
    /// (until it has a value, the value prop).
    func value(in live: LiveProgram?, form: String?, includingCompositeDefaults: Bool = false) -> JSONValue? {
        switch value {
        case let .binding(marker)?: live?.value(of: marker.target)
        case let .scalar(json)?: live?.field(form: form, name: name) ?? json
        case let value? where includingCompositeDefaults: live?.field(form: form, name: name) ?? value.json
        default: live?.field(form: form, name: name)
        }
    }

    func text(in live: LiveProgram?, form: String?) -> String {
        switch value(in: live, form: form) {
        case nil, .null?: return ""
        case let .string(s)?: return s
        case let .number(n)?: return JSONValue.format(n)
        case let other?: return other.compact
        }
    }

    /// Writes what was typed or picked. SwiftUI hands a field's own new value
    /// back when it redraws one that isn't being edited; that changes nothing,
    /// so it isn't written again (through a transform, it would compound).
    /// Returns whether it was written.
    @discardableResult
    func write(_ text: String, to live: LiveProgram?, form: String?) -> Bool {
        guard let live, text != self.text(in: live, form: form) else { return false }
        live.attempt { try live.enter(.string(text), into: element, form: form) }
        return live.failure == nil
    }
}

/// A text field. In a form, as upstream's: focusing it clears its error,
/// typing clears it when it has rules, and leaving it checks them.
struct InputView: View {
    let placeholder: String
    let secure: Bool
    let field: FieldValue
    let rules: [ValidationRule]
    @Environment(\.liveProgram) private var live
    @Environment(\.formName) private var formName
    @Environment(\.formContext) private var form
    @FocusState private var focused: Bool

    init(_ props: PropReader) throws {
        let name = try props.text("name").plain
        placeholder = try props.optionalText("placeholder")?.plain ?? name
        secure = props.keyword("type", "text") == "password"
        field = FieldValue(props, name: name)
        rules = Validation.rules(props.value("rules"))
    }

    var body: some View {
        let text = Binding(
            get: { field.text(in: live, form: formName) },
            set: { typed in
                if field.write(typed, to: live, form: formName), !rules.isEmpty { form?.validation.clear(field.name) }
            }
        )
        Group {
            if secure {
                SecureField(placeholder, text: text)
            } else {
                TextField(placeholder, text: text)
            }
        }
        .focused($focused)
        .disabled(!(live?.acceptsInteractions ?? true))
        .onChange(of: focused) {
            guard let form else { return }
            if focused {
                form.validation.clear(field.name)
            } else if !rules.isEmpty {
                form.validation.validate(field.name, value: field.value(in: live, form: formName), rules: rules)
            }
        }
    }
}

/// A pop-up menu. In a form, picking checks its rules, as upstream's does.
struct SelectView: View {
    let placeholder: String
    let items: [(value: String, label: String)]
    let field: FieldValue
    let rules: [ValidationRule]
    @Environment(\.liveProgram) private var live
    @Environment(\.formName) private var formName
    @Environment(\.formContext) private var form

    init(_ props: PropReader) throws {
        let name = try props.text("name").plain
        placeholder = try props.optionalText("placeholder")?.plain ?? name
        items = try props.elements("items", of: "SelectItem").map { _, item in
            let reader = PropReader(element: item)
            return (try reader.text("value").plain, try reader.text("label").plain)
        }
        field = FieldValue(props, name: name)
        rules = Validation.rules(props.value("rules"))
    }

    var body: some View {
        let selection = Binding(
            get: { field.text(in: live, form: formName) },
            set: { picked in
                if field.write(picked, to: live, form: formName), !rules.isEmpty {
                    form?.validation.validate(field.name, value: field.value(in: live, form: formName), rules: rules)
                }
            }
        )
        Picker(placeholder, selection: selection) {
            Text(placeholder).tag("")
            ForEach(Array(items.enumerated()), id: \.offset) { _, item in
                Text(item.label).tag(item.value)
            }
        }
        .labelsHidden()
        .fixedSize()
        .disabled(!(live?.acceptsInteractions ?? true))
    }
}

// MARK: Charts

struct ChartPoint: Identifiable {
    var id: Int
    var series: String
    var label: String
    var value: Double
}

struct SeriesChart: View {
    enum Kind { case line, bar }

    let kind: Kind
    let points: [ChartPoint]
    let variant: String
    let xLabel: String
    let yLabel: String

    init(_ props: PropReader, kind: Kind) throws {
        self.kind = kind
        let labels = try props.strings("labels")
        var points: [ChartPoint] = []
        for (_, series) in try props.elements("series", of: "Series") {
            let reader = PropReader(element: series)
            let category = try reader.text("category").plain
            for (i, value) in try reader.numbers("values").enumerated() where i < labels.count {
                points.append(ChartPoint(id: points.count, series: category, label: labels[i], value: value))
            }
        }
        self.points = points
        variant = props.keyword("variant", kind == .line ? "natural" : "grouped")
        xLabel = props.keyword("xLabel", "")
        yLabel = props.keyword("yLabel", "")
    }

    private var interpolation: InterpolationMethod {
        switch variant {
        case "linear": .linear
        case "step": .stepCenter
        default: .monotone
        }
    }

    private struct StackEnd: Hashable {
        let label: String
        let isNegative: Bool
    }

    private var stackedBarTips: Set<Int> {
        // Swift Charts stacks each sign away from zero in series order.
        var last: [StackEnd: Int] = [:]
        for point in points where point.value != 0 {
            last[StackEnd(label: point.label, isNegative: point.value < 0)] = point.id
        }
        return Set(last.values)
    }

    var body: some View {
        let spansNegative = points.contains { $0.value < 0 }
        let grouped = variant == "grouped"
        let stackTips = kind == .bar && !grouped ? stackedBarTips : []
        Chart(points) { point in
            switch kind {
            case .line:
                LineMark(x: .value("x", point.label), y: .value("y", point.value))
                    .foregroundStyle(by: .value("Series", point.series))
                    .interpolationMethod(interpolation)
                    .lineStyle(StrokeStyle(lineWidth: 2))
            case .bar:
                let mark = BarMark(x: .value("x", point.label), y: .value("y", point.value))
                    .foregroundStyle(by: .value("Series", point.series))
                    .cornerRadius(0)
                let tip = BarTip(isNegative: point.value < 0)
                if grouped {
                    mark
                        .position(by: .value("Series", point.series))
                        .clipShape(tip)
                } else if stackTips.contains(point.id) {
                    mark.clipShape(tip)
                } else {
                    mark
                }
            }
        }
        .chartXAxis {
            AxisMarks {
                AxisTick()
                AxisValueLabel()
            }
        }
        .chartYAxis {
            AxisMarks { tick in
                let solid = spansNegative && tick.as(Double.self) == 0
                AxisGridLine(stroke: StrokeStyle(lineWidth: 1, dash: solid ? [] : [3, 3]))
                    .foregroundStyle(Color.primary.opacity(0.06))
                AxisTick()
                AxisValueLabel()
            }
        }
        .modifier(AxisTitles(x: xLabel, y: yLabel))
        .frame(minHeight: 180)
    }
}

private struct BarTip: Shape {
    let isNegative: Bool

    func path(in rect: CGRect) -> Path {
        // Upstream squares short or narrow bars and clamps the tip radius to
        // the size of the mark after the plot is laid out.
        guard rect.width >= 2, rect.height >= 7 else { return Path(rect) }
        let radius = min(4, rect.width / 2, rect.height / 2)
        let top = isNegative ? 0 : radius
        let bottom = isNegative ? radius : 0
        return UnevenRoundedRectangle(topLeadingRadius: top, bottomLeadingRadius: bottom,
                                      bottomTrailingRadius: bottom, topTrailingRadius: top,
                                      style: .circular).path(in: rect)
    }
}

/// Axis titles, only where the program gives them.
struct AxisTitles: ViewModifier {
    let x: String
    let y: String

    func body(content: Content) -> some View {
        switch (x.isEmpty, y.isEmpty) {
        case (true, true): content
        case (false, true): content.chartXAxisLabel(x)
        case (true, false): content.chartYAxisLabel(y)
        case (false, false): content.chartXAxisLabel(x).chartYAxisLabel(y)
        }
    }
}

struct PieChartView: View {
    let slices: [ChartPoint]
    let donut: Bool
    /// react-ui's chart returns null when it has no slices; the bench chart
    /// draws an empty plot.
    let drawsNothing: Bool

    init(_ props: PropReader) throws {
        // react-ui's props are labels and values; bench's is slices. A
        // complete react-ui pie whose labels and values both evaluated to
        // nothing has none of them, and upstream draws nothing for it.
        let reactUI = props.value("labels") != nil || props.value("values") != nil
            || (props.value("slices") == nil && !props.element.partial)
        if reactUI {
            let labels = try Self.asArray(props.value("labels"))
            let values = try Self.asArray(props.value("values"))
            var budget = Budget(props.element.props)
            slices = try Self.points(labels: labels, values: values, &budget)
            drawsNothing = slices.isEmpty || slices.contains { $0.value.isInfinite }
        } else {
            slices = try props.elements("slices", of: "Slice").enumerated().map { i, entry in
                try Self.slicePoint(entry.element, id: i)
            }
            // Bench slices follow the same number rule as react-ui's.
            drawsNothing = slices.contains { $0.value.isInfinite }
        }
        donut = props.keyword("variant", "pie") == "donut"
    }

    /// The react-ui pie's slices. Every container walked is charged to
    /// `budget` before it is walked, so a chart past its limit is refused
    /// before the work. Every number follows one rule (`finite`): NaN counts
    /// as zero, and an infinite value is kept, so the chart draws nothing, as
    /// a browser's pie does.
    static func points(labels: [PropValue], values: [PropValue], _ budget: inout Budget) throws(PropReader.Unusable) -> [ChartPoint] {
        // Each point is appended on one line to `points`, the form the
        // rendering differential (tools/viewer/Checks) instruments.
        var points: [ChartPoint] = []
        try budget.spend(labels.count)
        if !labels.isEmpty, !values.isEmpty {
            // react-ui maps over labels: `typeof values[i] === "number" ? values[i] : 0`.
            points.reserveCapacity(labels.count)
            for (i, label) in labels.enumerated() {
                let value: Double
                if case let .scalar(.number(n))? = values.dropFirst(i).first { value = finite(n) }
                else { value = 0 }
                points.append(ChartPoint(id: i, series: try Self.string(label, &budget), label: "", value: value))
            }
        } else {
            // react-ui's `buildSliceData(props.labels)`: the labels'
            // elements, of any type, by their category and value props.
            for case let .element(slice) in labels {
                try budget.spend(slice.props.count)
                var category: PropValue?
                var value: PropValue?
                for prop in slice.props {
                    if prop.name == "category", category == nil { category = prop.value }
                    if prop.name == "value", value == nil { value = prop.value }
                }
                var series = ""
                if let category { series = try Self.string(category, &budget) }
                else { try budget.append("undefined", to: &series) }
                let size = try Self.number(value, &budget)
                points.append(ChartPoint(id: points.count, series: series, label: "", value: size))
            }
        }
        return points
    }

    /// The pie's one number rule: NaN counts as zero; infinity is kept.
    static func finite(_ n: Double) -> Double { n.isNaN ? 0 : n }

    private static func slicePoint(_ element: Element, id: Int) throws -> ChartPoint {
        let reader = PropReader(element: element)
        return ChartPoint(id: id, series: try reader.text("category").plain, label: "", value: finite(try reader.number("value")))
    }

    var body: some View {
        if drawsNothing {
            EmptyView()
        } else {
            Chart(slices) { slice in
                SectorMark(angle: .value("Value", slice.value), innerRadius: .ratio(donut ? 0.6 : 0), angularInset: 1)
                    .foregroundStyle(by: .value("Category", slice.series))
            }
            .frame(minHeight: 180)
        }
    }

    /// react-ui's `asArray`: a list as it is, nothing as empty, anything else
    /// as a list of one. A value that wasn't evaluated can't be drawn.
    private static func asArray(_ value: PropValue?) throws(PropReader.Unusable) -> [PropValue] {
        switch value {
        case nil: return []
        case let .list(items)?: return items
        case .expression?: throw PropReader.Unusable()
        case let value?: return [value]
        }
    }

    /// What one chart may spend naming and sizing its slices. A host can
    /// hand the drawing API a label that holds one list many times over, at
    /// many levels, so its JavaScript string grows exponentially with its
    /// size in memory. Past either limit the chart can't be drawn.
    ///
    /// The limits are the core's default work and result-size rule
    /// (`Limits::work_for` and `Limits::result_size_for`) applied to the
    /// chart's input size, `inputSize`: a lower bound on the core's compact
    /// JSON size of the chart's evaluated props, never more than it. It is
    /// not the core's byte count. The six constants carry the core's names
    /// and values, and scripts/check-runtime-binding-api.py fails if they
    /// differ from crates/openui-lang/src/limits.rs and lib.rs. A host's own
    /// `with_work`/`with_result_size` limits aren't honoured until #463.
    struct Budget {
        static let MIN_WORK = 1_000_000
        static let WORK_PER_BYTE = 1_000
        static let MAX_WORK = 64_000_000
        static let MIN_RESULT_SIZE = 64 * 1024
        static let MAX_AMPLIFICATION = 64
        static let MAX_RESULT_SIZE = 8 * 1024 * 1024
        /// Past this input size both limits are at their ceilings, so the
        /// input is measured no further.
        static let inputCap = max(MAX_WORK / WORK_PER_BYTE, MAX_RESULT_SIZE / MAX_AMPLIFICATION) + 1
        var steps: Int
        var bytes: Int

        init(inputSize: Int) {
            let input = min(max(inputSize, 0), Self.inputCap)
            steps = min(max(Self.MIN_WORK, Self.WORK_PER_BYTE * input), Self.MAX_WORK)
            bytes = min(max(Self.MIN_RESULT_SIZE, Self.MAX_AMPLIFICATION * input), Self.MAX_RESULT_SIZE)
        }

        init(_ props: [Prop]) {
            self.init(inputSize: Self.inputSize(props))
        }

        /// A budget with exact limits, for tests of what each path charges.
        init(steps: Int, bytes: Int) {
            self.steps = steps
            self.bytes = bytes
        }

        /// A string's UTF-8 length, read once: O(1) for a native string,
        /// whose UTF-8 is contiguous; otherwise counted no further than
        /// `limit + 1`.
        static func utf8Length(_ text: String, limit: Int) -> Int {
            if let count = text.utf8.withContiguousStorageIfAvailable({ $0.count }) { return count }
            return text.utf8.prefix(max(limit, 0) + 1).count
        }

        /// One open container: its items, and the next one to measure.
        private enum Frame {
            case members([Prop], Int)
            case items([PropValue], Int)
            case jsonItems([JSONValue], Int)
            case jsonMembers([(key: String, value: JSONValue)], Int)
        }

        /// The chart's input size: a lower bound on the core's compact JSON
        /// size of `props`, the props object, counted up to `inputCap`.
        ///
        /// - a string or key: its UTF-8 bytes + 2 quotes, with no escape
        ///   expansion;
        /// - a number: 1; `true`, `false`, `null`: 4, 5, 4;
        /// - an array: 2 + a comma between items + the items; an object:
        ///   2 + each member's key + 1 colon + a comma between members +
        ///   the values;
        /// - an element in the props: an object of its `typeName` and its
        ///   `props` only. Its `type`, `partial`, `hasDynamicProps` and
        ///   `statementId` aren't measured.
        ///
        /// A shared string or list is charged each time it is reached. One
        /// frame per open container, holding its array (not a copy) and an
        /// index, so memory grows with depth only; nothing is written out.
        /// Stops at the first unit past `inputCap`.
        /// `observe`, for tests, is called after each step with the number
        /// of open frames.
        static func inputSize(_ props: [Prop], observe: ((Int) -> Void)? = nil) -> Int {
            var total = 2
            var stack: [Frame] = [.members(props, 0)]
            func json(_ value: JSONValue) {
                switch value {
                case .null: total += 4
                case let .bool(b): total += b ? 4 : 5
                case .number: total += 1
                case let .string(text): total += utf8Length(text, limit: inputCap - total) + 2
                case let .array(items):
                    total += 2
                    stack.append(.jsonItems(items, 0))
                case let .object(entries):
                    total += 2
                    stack.append(.jsonMembers(entries, 0))
                }
            }
            func key(_ name: String, first: Bool) {
                total += (first ? 0 : 1) + utf8Length(name, limit: inputCap - total) + 2 + 1
            }
            // Charges a value; pushes a frame for a container.
            func value(_ value: PropValue) {
                switch value {
                case let .element(element):
                    // {"typeName":<name>,"props":{…}}
                    total += 2 + (10 + 1) + utf8Length(element.typeName, limit: inputCap - total) + 2 + 1 + (7 + 1) + 2
                    stack.append(.members(element.props, 0))
                case let .list(items):
                    total += 2
                    stack.append(.items(items, 0))
                case let .record(fields):
                    total += 2
                    stack.append(.members(fields, 0))
                case let .binding(marker): json(marker.json)
                case let .plan(plan):
                    // {"steps":[…]}
                    total += 2 + (7 + 1) + 2
                    stack.append(.jsonItems(plan.steps, 0))
                case let .expression(scalar), let .scalar(scalar): json(scalar)
                }
            }
            while total <= inputCap, let frame = stack.popLast() {
                switch frame {
                case let .members(fields, i) where i < fields.count:
                    stack.append(.members(fields, i + 1))
                    key(fields[i].name, first: i == 0)
                    value(fields[i].value)
                case let .items(items, i) where i < items.count:
                    stack.append(.items(items, i + 1))
                    total += i == 0 ? 0 : 1
                    value(items[i])
                case let .jsonItems(items, i) where i < items.count:
                    stack.append(.jsonItems(items, i + 1))
                    total += i == 0 ? 0 : 1
                    json(items[i])
                case let .jsonMembers(entries, i) where i < entries.count:
                    stack.append(.jsonMembers(entries, i + 1))
                    key(entries[i].key, first: i == 0)
                    json(entries[i].value)
                default:
                    break
                }
                observe?(stack.count)
            }
            return min(total, inputCap)
        }

        mutating func spend(_ cost: Int) throws(PropReader.Unusable) {
            guard cost <= steps else { throw PropReader.Unusable() }
            steps -= cost
        }

        mutating func append(_ piece: String, to out: inout String) throws(PropReader.Unusable) {
            let count = piece.utf8.count
            guard count <= bytes else { throw PropReader.Unusable() }
            bytes -= count
            out += piece
        }
    }

    private enum StringStep {
        case comma
        case value(PropValue, nested: Bool)
        case json(JSONValue, nested: Bool)
    }

    /// JavaScript's `String(x)`, which the chart names each slice with.
    /// Lists, and arrays in scalars, join on commas with null items empty;
    /// objects (elements and records included) are "[object Object]". Walks
    /// an explicit stack and charges every step and byte to `budget`.
    static func string(_ value: PropValue, _ budget: inout Budget) throws(PropReader.Unusable) -> String {
        var out = ""
        var work: [StringStep] = [.value(value, nested: false)]
        while let step = work.popLast() {
            try budget.spend(1)
            switch step {
            case .comma:
                try budget.append(",", to: &out)
            case let .value(.list(items), _):
                // Charged before pushing, so a long list shared many times
                // over can't grow the stack past what the budget allows.
                try budget.spend(2 * items.count)
                for (i, item) in items.enumerated().reversed() {
                    work.append(.value(item, nested: true))
                    if i > 0 { work.append(.comma) }
                }
            case let .value(.scalar(json), nested):
                work.append(.json(json, nested: nested))
            case .value(.expression, _):
                throw PropReader.Unusable()
            case .value:
                try budget.append("[object Object]", to: &out)
            case let .json(.array(items), _):
                try budget.spend(2 * items.count)
                for (i, item) in items.enumerated().reversed() {
                    work.append(.json(item, nested: true))
                    if i > 0 { work.append(.comma) }
                }
            case .json(.null, true):
                break
            case let .json(json, _):
                // Not an array, so `JS.string` doesn't recurse.
                try budget.append(JS.string(json), to: &out)
            }
        }
        return out
    }

    /// The chart's `Number(value) || 0`: NaN counts as zero, and an
    /// infinite value stays infinite, so the chart draws nothing, as a
    /// browser's pie does. `Number` of an array is `Number` of its `String`
    /// when it has one item, and that string is charged to `budget`.
    /// Reading a number scans its text once, so the text's bytes are
    /// charged as steps before it is read.
    static func number(_ value: PropValue?, _ budget: inout Budget) throws(PropReader.Unusable) -> Double {
        func read(_ text: String) throws(PropReader.Unusable) -> Double {
            try budget.spend(text.utf8.count)
            return JS.number(text) ?? .nan
        }
        let n: Double
        switch value {
        case nil: n = .nan
        case let .scalar(.array(items))?:
            n = items.isEmpty ? 0 : items.count == 1 ? try read(try string(.scalar(.array(items)), &budget)) : .nan
        case let .scalar(.string(text))?: n = try read(text)
        case let .scalar(json)?: n = JS.number(json)
        case let .list(items)?:
            n = items.isEmpty ? 0 : items.count == 1 ? try read(try string(.list(items), &budget)) : .nan
        case .expression?: throw PropReader.Unusable()
        default: n = .nan
        }
        return finite(n)
    }
}

// MARK: Tabs

struct TabsView: View {
    struct Tab {
        var trigger: TextPiece
        var content: [PropValue]
        /// The tab item's index, for its content's paths.
        var index: Int
    }

    let tabs: [Tab]
    let path: String
    @State private var selected = 0
    @State private var previewSelected = 0
    @Environment(\.liveProgram) private var live
    private var isPreview: Bool { live?.showingPreview ?? false }
    private var displayedSelection: Int { isPreview ? previewSelected : selected }
    @Environment(\.formContext) private var form

    init(_ props: PropReader, path: String) throws {
        tabs = try props.elements("items", of: "TabItem").map { index, item in
            let reader = PropReader(element: item)
            return Tab(trigger: try reader.text("trigger"), content: try reader.list("content"), index: index)
        }
        self.path = ElementPath.child(of: path, "items")
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Picker("", selection: Binding(get: { displayedSelection }, set: {
                if isPreview { previewSelected = $0 }
                else {
                    selected = $0
                    form?.validation.selectedTabs[path] = $0
                }
            })) {
                ForEach(Array(tabs.enumerated()), id: \.offset) { i, tab in
                    Text(tab.trigger.plain).tag(i)
                }
            }
            .onAppear { form?.validation.selectedTabs[path] = selected }
            .onDisappear { form?.validation.selectedTabs[path] = nil }
            .onChange(of: isPreview) {
                if !isPreview { previewSelected = 0 }
                form?.validation.selectedTabs[path] = selected
            }
            .pickerStyle(.segmented)
            .labelsHidden()
            .fixedSize()
            if tabs.indices.contains(displayedSelection) {
                let tab = tabs[displayedSelection]
                VStack(alignment: .leading, spacing: 12) {
                    Items(
                        items: tab.content,
                        path: ElementPath.child(of: ElementPath.child(of: path, String(tab.index)), "content"),
                        stretch: true
                    )
                }
            }
        }
    }
}
