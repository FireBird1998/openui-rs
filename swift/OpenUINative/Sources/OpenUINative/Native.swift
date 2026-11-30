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
        /// An element an app edited past the depth `parse` reads, kept
        /// without its props and drawn as the app's fallback.
        case refused(Element, path: String)
        case live(LiveProgram)
    }

    private let source: Source
    @Environment(\.elementDrawing) private var drawing
    @Environment(\.liveProgram) private var liveProgram

    /// Draws `element` at its own path in the evaluated tree it came from;
    /// `path` is used only for an element without one (a parse result's).
    ///
    /// An element an app edited past the depth `parse` reads draws as the
    /// fallback, given it without its props. The view keeps nothing of it,
    /// and what the view was handed is released without a call frame per
    /// level.
    public init(element: Element, path: String = ElementPath.root) {
        let path = element.path ?? path
        if element.nestsTooDeeply() {
            source = .refused(element.withoutProps, path: path)
            Element.release(consume element)
        } else {
            source = .element(element, path: path)
        }
    }

    /// Whether this view refused its element for its depth (for tests).
    var refusedForDepth: Bool {
        if case .refused = source { return true }
        return false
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
        case let .refused(element, path):
            drawing.fallback(element, path)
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
    /// An element an app edited past the depth `parse` reads gets nil.
    public static func view(for element: Element, path: String) -> AnyView? {
        guard !element.nestsTooDeeply() else { return nil }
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
            // The shadow is the card's box only. On the whole card, SwiftUI
            // shadows every element inside it, and nested cards shadowed each
            // other's shadows: each level doubled the drawing work, so 20
            // cards took seconds and the 128 the core admits never finished
            // (#282).
            content
                .padding(16)
                .background {
                    RoundedRectangle(cornerRadius: 12)
                        .fill(.background)
                        .shadow(color: .black.opacity(0.06), radius: 2, y: 1)
                }
                .overlay(RoundedRectangle(cornerRadius: 12).strokeBorder(.separator))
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
                   !(try form.validation.validate(enclosing: element, in: live, formName: formName)) {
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

/// Callout and TextCallout, as the #282 audit records upstream's react-ui
/// drawing them (packages/react-ui/src/genui-lib/Callout/index.tsx and
/// TextCallout/index.tsx at the renderer commit in reference/UPSTREAM).
struct CalloutView: View {
    /// The look drawn, a `Tone` word.
    let variant: String
    let title: TextPiece?
    let description: TextPiece?

    init(_ props: PropReader) throws {
        title = try props.optionalText("title")
        description = try props.optionalText("description")
        if props.element.typeName == "TextCallout" {
            // Every prop is optional: with no text it is an empty callout.
            variant = props.keyword("variant", "neutral")
        } else {
            variant = Self.calloutLook(props.keyword("variant", "info"))
            if title == nil, description == nil, !props.element.partial { throw PropReader.Unusable() }
        }
    }

    init(variant: String, title: TextPiece?, description: TextPiece?) {
        self.variant = variant
        self.title = title
        self.description = description
    }

    /// Callout's look for its variant: "error" takes the warning look, and an
    /// absent or unknown variant the info look.
    static func calloutLook(_ variant: String) -> String {
        switch variant {
        case "info", "warning", "success", "neutral": variant
        case "error": "warning"
        default: "info"
        }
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
            switch data {
            case let .list(items)?:
                cells = items
                isList = true
            case nil where rows == nil && !props.element.partial && !col.partial:
                throw PropReader.Unusable()
            case nil, .scalar(.null)?:
                cells = []
                isList = false
            case let item?:
                cells = [item]
                isList = false
            }
            let colPath = ElementPath.child(of: columnsPath, String(index))
            return Column(label: try reader.text("label").plain, type: reader.keyword("type", "string"),
                          data: cells, dataPath: ElementPath.child(of: colPath, "data"), isList: isList)
        }
        rowCount = columns.lazy.map(\.data.count).max() ?? 0
        rowsPath = ElementPath.child(of: path, "rows")
        element = props.element
    }

    var body: some View {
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
                if let form, !(try form.validation.validate(enclosing: current, in: live, formName: formName)) { return }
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
    private let semiCircular: Bool

    init(_ props: PropReader) throws {
        // Upstream looks for legacy Slice elements in labels when there are
        // no parallel values.
        let labelSlices: [Element]
        if case let .list(labels)? = props.value("labels"),
           try props.optionalList("values")?.isEmpty ?? true {
            labelSlices = labels.compactMap { item in
                guard case let .element(slice) = item, slice.typeName == "Slice" else { return nil }
                return slice
            }
        } else {
            labelSlices = []
        }
        if !labelSlices.isEmpty {
            slices = try labelSlices.enumerated().map { i, slice in
                try Self.slicePoint(slice, id: i)
            }
        } else if props.value("labels") != nil || props.value("values") != nil {
            let labels = try props.strings("labels")
            let values = try props.list("values")
            // react-ui maps over labels. A missing or nonnumeric value is zero.
            slices = values.isEmpty ? [] : labels.enumerated().map { i, label in
                let value: Double
                if case let .scalar(.number(n))? = values.dropFirst(i).first { value = n }
                else { value = 0 }
                return ChartPoint(id: i, series: label, label: "", value: value)
            }
        } else {
            slices = try props.elements("slices", of: "Slice").enumerated().map { i, entry in
                try Self.slicePoint(entry.element, id: i)
            }
        }
        donut = props.keyword("variant", "pie") == "donut"
        semiCircular = props.keyword("appearance", "circular") == "semiCircular"
    }

    private static func slicePoint(_ element: Element, id: Int) throws -> ChartPoint {
        let reader = PropReader(element: element)
        return ChartPoint(id: id, series: try reader.text("category").plain, label: "", value: try reader.number("value"))
    }

    var body: some View {
        if semiCircular {
            if !slices.isEmpty { SemiCircularPie(slices: slices, donut: donut) }
        } else {
            Chart(slices) { slice in
                SectorMark(angle: .value("Value", slice.value), innerRadius: .ratio(donut ? 0.6 : 0), angularInset: 1)
                    .foregroundStyle(by: .value("Category", slice.series))
            }
            .frame(minHeight: 180)
        }
    }
}

private struct SemiCircularPie: View {
    private static let palette: [Color] = [.blue, .green, .orange, .purple, .pink, .teal]
    private static let legendRowHeight: CGFloat = 32
    private let slices: [ChartPoint]
    private let donut: Bool

    init(slices: [ChartPoint], donut: Bool) {
        self.slices = slices.filter { $0.value.isFinite }.sorted { $0.value > $1.value }
        self.donut = donut
    }

    var body: some View {
        // Scale before summing so finite inputs cannot overflow the totals.
        // Only positive values allocate angles. The legend uses all values.
        let scale = slices.lazy.map { abs($0.value) }.max() ?? 0
        let values = slices.map { scale > 0 ? $0.value / scale : 0 }
        let total = values.reduce(0, +)
        let positiveSlices = slices.prefix { $0.value > 0 }
        let largestPositive = slices.first?.value ?? 0
        let positiveTotal = positiveSlices.reduce(0) { $0 + $1.value / largestPositive }
        SemiCircularPieLayout {
            Canvas { context, size in
                guard positiveTotal > 0 else { return }
                let center = CGPoint(x: size.width / 2, y: size.height - 10)
                let radius = size.width * 0.45
                let band = donut ? radius * 0.9 : 0
                let trackBase: Color = context.environment.colorScheme == .dark ? .white : .black
                let track = trackBase.opacity(0.04)
                let count = Double(slices.count)
                let pad = donut ? min(.pi / 360, .pi / count) : 0
                let span = max(0, .pi - pad * count)
                // SwiftUI uses the positive x-axis as zero, so upstream's
                // -90° to 90° around north becomes -180° to 0° here.
                var start = -Double.pi
                for (index, slice) in positiveSlices.enumerated() {
                    let end = start + (slice.value / largestPositive) / positiveTotal * span + pad
                    if donut {
                        context.fill(sector(center, band * 0.28, band, start, end, radius, pad),
                                     with: .color(track))
                    }
                    context.fill(sector(center, band, radius, start, end, radius, pad), with: .color(color(index)))
                    start = end
                }
            }
            .accessibilityHidden(true)

            let rows = VStack(spacing: 0) {
                ForEach(Array(zip(slices, values).enumerated()), id: \.element.0.id) { index, entry in
                    let (slice, value) = entry
                    HStack(spacing: 8) {
                        RoundedRectangle(cornerRadius: 2).fill(color(index))
                            .frame(width: 10, height: 10).frame(width: 32)
                            .accessibilityHidden(true)
                        // Plain String initialisers (a String variable is shown verbatim), so the
                        // rendering differential's Text instrumentation sees the legend text.
                        Text(slice.series).lineLimit(1)
                        Spacer(minLength: 2)
                        Text((total > 0 ? value / total : 0).formatted(.percent.precision(.fractionLength(1))))
                    }
                    .font(.caption)
                    .padding(.horizontal, 8)
                    .frame(height: Self.legendRowHeight)
                    .accessibilityElement(children: .combine)
                }
            }
            if CGFloat(slices.count) * Self.legendRowHeight > SemiCircularPieLayout.sideHeight {
                ScrollView { rows }.frame(height: SemiCircularPieLayout.sideHeight)
            } else {
                rows
            }
        }
    }

    private func color(_ index: Int) -> Color {
        Self.palette.dropFirst(index % Self.palette.count).first ?? .blue
    }

    /// Both donut rings use the plot's outer radius for padding, so the gap
    /// has the same width across the track and colour band.
    private func sector(_ center: CGPoint, _ inner: CGFloat, _ outer: CGFloat,
                        _ start: Double, _ end: Double, _ padRadius: CGFloat, _ pad: Double) -> Path {
        let halfGap = padRadius * sin(pad / 2)
        let outerInset = asin(min(1, halfGap / outer))
        let sweep = end - start - 2 * outerInset
        guard sweep > 0 else { return Path() }
        var path = Path()
        path.addRelativeArc(center: center, radius: outer, startAngle: .radians(start + outerInset),
                            delta: .radians(sweep))
        if inner > 0 {
            let inset = min((end - start) / 2, asin(min(1, halfGap / inner)))
            path.addRelativeArc(center: center, radius: inner, startAngle: .radians(end - inset),
                                delta: .radians(start - end + 2 * inset))
        } else {
            path.addLine(to: center)
        }
        path.closeSubpath()
        return path
    }
}

/// The two children are the plot and its stacked legend. Size the plot from
/// the available column, then allocate its actual half-circle height.
private struct SemiCircularPieLayout: Layout {
    static let sideHeight: CGFloat = 296

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let width = proposal.width.flatMap { $0.isFinite ? $0 : nil } ?? 300
        guard subviews.count == 2, let legend = subviews.last else { return .zero }
        let (_, legendFrame) = frames(width: width, legend: legend)
        return CGSize(width: width, height: width >= 400 ? Self.sideHeight : legendFrame.maxY)
    }

    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        guard subviews.count == 2, let plot = subviews.first, let legend = subviews.last else { return }
        let (plotFrame, legendFrame) = frames(width: bounds.width, legend: legend)
        for (view, frame) in [(plot, plotFrame), (legend, legendFrame)] {
            view.place(at: CGPoint(x: bounds.minX + frame.minX, y: bounds.minY + frame.minY),
                       anchor: .topLeading, proposal: ProposedViewSize(frame.size))
        }
    }

    private func frames(width: CGFloat, legend: LayoutSubview) -> (CGRect, CGRect) {
        let beside = width >= 400
        let gap: CGFloat = 20
        let column = beside ? (width - gap) / 2 : width
        let plotWidth = min(500, max(150, column))
        let plotHeight = plotWidth / 2 + 10
        let legendHeight = legend.sizeThatFits(ProposedViewSize(width: column, height: nil)).height
        let plot = CGRect(x: (column - plotWidth) / 2, y: beside ? (Self.sideHeight - plotHeight) / 2 : 0,
                          width: plotWidth, height: plotHeight)
        let legendFrame = CGRect(x: beside ? column + gap : 0,
                                 y: beside ? (Self.sideHeight - legendHeight) / 2 : plotHeight + gap,
                                 width: column, height: legendHeight)
        return (plot, legendFrame)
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
