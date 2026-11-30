import OpenUINative
import SwiftUI

struct TextMetrics {
    var size: CGFloat
    var height: CGFloat?
    var weight: CGFloat = 400
    var tracking: CGFloat = 0

    init(_ size: CGFloat, _ factor: CGFloat? = nil, weight: CGFloat = 400, tracking: CGFloat = 0) {
        self.size = size
        height = factor.map { size * $0 }
        self.weight = weight
        self.tracking = tracking
    }

    static func title(_ size: String?, compact: Bool) -> Self {
        switch size {
        case "sm": Self(15, 1.5, weight: 640)
        case "lg": Self(compact ? 19 : 21, 1.3, weight: 640, tracking: -0.55)
        case "xl": Self(25, 1.2, weight: 640, tracking: -0.8)
        case "2xl": Self(compact ? 28 : 32, 1.15, weight: 640, tracking: -1)
        case "3xl": Self(compact ? 34 : 40, 1.1, weight: 640, tracking: -1.4)
        default: Self(17, 1.4, weight: 640, tracking: -0.2)
        }
    }
}

extension Element {
    func word(_ name: String) -> String? { prop(name)?.ruleScalar?.string }
    func flag(_ name: String) -> Bool { prop(name)?.ruleScalar == .bool(true) }

    /// JavaScript truthiness of an evaluated prop, as a JSX `cond ? a : b`
    /// sees it. Absent props, and props whose evaluation failed, are falsy.
    func truthy(_ name: String) -> Bool {
        switch prop(name) {
        case nil, .expression?: false
        case .element?, .list?, .record?, .binding?, .plan?: true
        case let .scalar(value)?:
            switch value {
            case .null: false
            case let .bool(flag): flag
            case let .number(number): number != 0 && !number.isNaN
            case let .string(text): !text.isEmpty
            case .array, .object: true
            }
        }
    }
}

/// A string compared by its UTF-8 bytes. Swift's `String` and
/// `AttributedString` equality is canonical equivalence, and SwiftUI compares
/// a view's stored properties with it before running its body or updating its
/// native view. A view that stores only the string keeps drawing and selecting
/// the old bytes when the source changes to an equivalent spelling, such as a
/// composed "é" replaced by "e" and a combining accent. Store one of these too.
struct ExactText: Hashable {
    let text: String

    static func == (lhs: Self, rhs: Self) -> Bool {
        guard lhs.text.utf8.count == rhs.text.utf8.count else { return false }
        var a = lhs.text, b = rhs.text
        return a.withUTF8 { x in b.withUTF8 { y in x.baseAddress == y.baseAddress || x.elementsEqual(y) } }
    }

    func hash(into hasher: inout Hasher) {
        hasher.combine(text.utf8.count)
        for byte in text.utf8.prefix(32) { hasher.combine(byte) }
    }
}

/// Carries a text's exact bytes as an attribute. `AttributedString` equality
/// compares attribute values with their own equality, so SwiftUI's comparison
/// of a `Text` made from it sees an equivalent respelling as a change.
enum ExactBytesAttribute: AttributedStringKey {
    typealias Value = ExactText
    static let name = "OpenUIIntelligentUI.exactBytes"
}

extension Text {
    /// Verbatim text that SwiftUI compares by its UTF-8 bytes, for an
    /// accessibility label on a view whose identity owns state, such as a
    /// photo's load or a button's focus, so it cannot take an `.id(ExactText)`.
    /// Not for drawn text: a selectable native text view keeps its old bytes
    /// through this change, so drawn text takes `.id(ExactText)` instead.
    init(exactly text: String) {
        var attributed = AttributedString(text)
        attributed[ExactBytesAttribute.self] = ExactText(text: text)
        self.init(attributed)
    }
}

/// Strings compared by their UTF-8 bytes, in order, as `ExactText` compares one.
struct ExactTexts: Equatable {
    let texts: [String]

    static func == (lhs: Self, rhs: Self) -> Bool {
        sharesStorage(lhs.texts, rhs.texts) || lhs.texts.count == rhs.texts.count
            && zip(lhs.texts, rhs.texts).allSatisfy { ExactText(text: $0) == ExactText(text: $1) }
    }
}

/// Rows of strings compared by their UTF-8 bytes, as `ExactTexts` compares one row.
struct ExactRows: Equatable {
    let rows: [[String]]

    static func == (lhs: Self, rhs: Self) -> Bool {
        sharesStorage(lhs.rows, rhs.rows) || lhs.rows.count == rhs.rows.count
            && zip(lhs.rows, rhs.rows).allSatisfy { ExactTexts(texts: $0) == ExactTexts(texts: $1) }
    }
}

/// Whether two arrays are one buffer, so their elements are the same values.
/// SwiftUI compares a view's stored arrays whenever its body runs; copies of an
/// unchanged array share a buffer, which keeps that check O(1) instead of a
/// byte comparison of every element.
func sharesStorage<Element>(_ lhs: [Element], _ rhs: [Element]) -> Bool {
    lhs.count == rhs.count && lhs.withUnsafeBufferPointer { a in
        rhs.withUnsafeBufferPointer { b in a.baseAddress == b.baseAddress }
    }
}

struct WordStyle {
    var metrics: TextMetrics
    var color: ThemeColor
    var italic = false
    var strike = false
    var tabular = false
    var strong: CGFloat = 640

    func font(for run: AttributedString.Runs.Run) -> Font {
        let intent = run.inlinePresentationIntent ?? []
        let weight = intent.contains(.stronglyEmphasized) ? strong : metrics.weight
        let code = intent.contains(.code)
        var font = run.font ?? layoutFont(size: code ? metrics.size * 0.88 : metrics.size, weight: weight)
        if code && run.font == nil { font = font.monospaced() }
        if italic || intent.contains(.emphasized) { font = font.italic() }
        if tabular { font = font.monospacedDigit() }
        return font
    }
}

extension EnvironmentValues {
    @Entry var paragraphType: WordStyle? = nil
}

struct StyledWords: View {
    let words: AttributedString
    var style: WordStyle
    var preserveLines: Bool? = false
    /// The words' exact bytes, so SwiftUI sees an equivalent respelling as a change.
    private let exact: ExactText
    @Environment(\.intelligentTheme) private var theme

    @Environment(\.lineHeight) private var inheritedHeight

    init(_ words: AttributedString, style: WordStyle, preserveLines: Bool? = false) {
        self.words = words
        self.style = style
        self.preserveLines = preserveLines
        exact = ExactText(text: String(words.characters))
    }

    init(words: AttributedString, metrics: TextMetrics, color: ThemeColor, strong: CGFloat = 640) {
        self.init(words, style: WordStyle(metrics: metrics, color: color, strong: strong))
    }

    var body: some View {
        let (text, isEmpty) = renderedText(theme: theme)
        return text
            .foregroundStyle(style.color.color)
            .tint(style.color.color)
            .lineHeight(style.metrics.height.map { .exact(points: $0) } ?? inheritedHeight)
            .textSelection(.enabled)
            // Recreate the native text view when the drawn bytes change, even to an
            // equivalent spelling that AttributedString equality treats as unchanged.
            .id(exact)
            .frame(height: isEmpty ? 0 : nil)
    }

    func renderedText(theme: IntelligentTheme) -> (Text, Bool) {
        let visible = preserveLines.map { InlineText.whitespace(words, preserveLines: $0) } ?? words
        var styled = visible
        for run in visible.runs {
            let intent = run.inlinePresentationIntent ?? []
            if intent.contains(.code) { styled[run.range].backgroundColor = theme.surface.color }
            styled[run.range].inlinePresentationIntent = nil
            styled[run.range].font = style.font(for: run)
            if style.strike || intent.contains(.strikethrough) { styled[run.range].strikethroughStyle = .single }
            if run.link != nil { styled[run.range].underlineStyle = .init(pattern: .solid, color: theme.borderStrong.color) }
        }
        return (Text(styled).tracking(style.metrics.tracking), visible.characters.isEmpty)
    }
}

struct TextLeaf: View {
    let element: Element
    let path: String
    @Environment(\.intelligentTheme) private var theme
    @Environment(\.intelligentViewport) private var viewport
    @Environment(\.cardTypography) private var card
    @Environment(\.paragraphType) private var inherited
    @Environment(\.font) private var font
    @Environment(\.fontResolutionContext) private var context
    @Environment(\.colorScheme) private var scheme
    @Environment(\.insidePressable) private var insidePressable

    private var metrics: TextMetrics {
        let size = element.word("size")
        let em = font?.resolve(in: context).pointSize ?? 16
        var result: TextMetrics
        switch element.typeName {
        case "Title": result = .title(size, compact: viewport.map { $0.width <= 640 } ?? false)
        case "Caption": result = TextMetrics(12, 1.6)
        case "Label": result = TextMetrics(16, 1.5, weight: scheme == .dark ? 420 : 440, tracking: -0.16)
        case "Link": result = inherited?.metrics ?? TextMetrics(em)
        default:
            switch size {
            case "xs": result = TextMetrics(12, 1.6)
            case "sm": result = TextMetrics(14, 1.55)
            case "md": result = TextMetrics(16, 1.6)
            case "lg": result = TextMetrics(18, 1.55)
            default: result = TextMetrics(inherited?.metrics.size ?? em, 1.6)
            }
            result.weight = inherited?.metrics.weight ?? result.weight
        }
        if let card {
            result.size = card.font.resolve(in: context).pointSize
            result.height = card.lineHeight
            result.tracking = card.tracking ?? result.tracking
            if element.typeName == "Title", result.size == 14 { result.weight = 560 }
        }
        guard element.typeName == "Text" else { return result }
        switch element.word("weight") {
        case "normal": result.weight = 440
        case "medium": result.weight = 560
        case "semibold": result.weight = 640
        default: break
        }
        return result
    }

    private var foregroundPaint: CSSPaint? {
        ColorValue.foreground(element.prop("color")).flatMap(theme.paint)
    }

    private var color: ThemeColor {
        let parentInk = inherited?.color ?? theme.ink
        if element.typeName == "Link" { return parentInk }
        guard ["Title", "Text", "Caption"].contains(element.typeName) else { return theme.ink }
        switch foregroundPaint {
        case let .color(color): return color
        case .currentColor: return parentInk
        case nil:
            if element.typeName == "Caption" || card?.muted == true { return theme.muted }
            // A ticked checklist line inside a Pressable (#174).
            if insidePressable && element.typeName == "Text" && element.flag("lineThrough") { return theme.muted }
            return element.typeName == "Text" ? parentInk : theme.ink
        }
    }

    private var maxLines: Int? {
        guard case let .number(n)? = element.prop("maxLines")?.ruleScalar, n.isFinite, n.rounded() >= 1 else { return nil }
        return Int(exactly: n.rounded())
    }

    private var style: WordStyle {
        let paragraph = element.typeName == "Text"
        return WordStyle(metrics: metrics, color: color,
                         italic: inherited?.italic == true || paragraph && element.flag("italic"),
                         strike: inherited?.strike == true || paragraph && element.flag("lineThrough"),
                         tabular: inherited?.tabular == true || element.typeName == "Title" || paragraph && element.flag("tabularNums"),
                         strong: element.typeName == "Title" ? 900 : 640)
    }

    private func styled(_ value: AttributedString, preserveLines: Bool? = false) -> StyledWords {
        StyledWords(value, style: style, preserveLines: preserveLines)
    }

    var body: some View {
        let string = element.word("text") ?? ""
        switch element.typeName {
        case "Title":
            let size = element.word("size") ?? "md"
            styled(InlineText.parse(string)).accessibilityHeading(size == "sm" ? .h4 : size == "md" ? .h3 : size == "3xl" ? .h1 : .h2)
        case "Label":
            styled(AttributedString(string))
        case "Link":
            styled(linkLabel(string))
        case "Text":
            if case .list? = element.prop("text") {
                let parts = TextPart.parts(element, key: "text", path: path)
                if parts.contains(where: { $0.element != nil }) {
                    let type = style
                    let foreground: ThemeColor? = if case let .color(color) = foregroundPaint { color } else { nil }
                    InlineParagraph(parts: parts, style: type, limit: maxLines)
                    .font(layoutFont(size: type.metrics.size, weight: type.metrics.weight))
                    .intelligentForegroundStyle(foreground)
                    .environment(\.cardTypography, nil)
                    .environment(\.paragraphType, type)
                } else {
                    let joined = parts.reduce(into: AttributedString()) { $0.append(InlineText.parse($1.string)) }
                    styled(joined, preserveLines: true).lineLimit(maxLines)
                }
            } else {
                styled(InlineText.parse(string), preserveLines: true).lineLimit(maxLines)
            }
        default:
            styled(InlineText.parse(string))
        }
    }

    private func linkLabel(_ label: String) -> AttributedString {
        guard let url = webURL(element.word("url") ?? "") else { return AttributedString(label) }
        let host = URLComponents(url: url, resolvingAgainstBaseURL: false)?.encodedHost ?? ""
        var text = AttributedString(label.isEmpty ? host : label)
        var arrow = AttributedString(" ↗")
        arrow.font = .system(size: metrics.size * 0.85)
        text.append(arrow)
        text.link = url
        return text
    }
}
