// What an Svg draws, read from its elements by upstream's rules
// (lib/Svg/*.tsx): each shape's geometry and paint after SvgAttributes'
// checks, and each group's transform and opacity. Building it walks an
// explicit stack, so no nesting of groups adds a call frame.
import CoreGraphics
import OpenUINative

/// A paint a shape's attributes give it, resolved against the theme when drawn.
enum SvgPaint: Equatable {
    /// `currentColor`: the drawing's colour, ink.
    case current
    /// A Color that passed upstream's guard. CSS that names no colour is an
    /// invalid attribute to a browser, so the inherited paint applies.
    case color(ColorValue)
}

struct SvgShape {
    enum Geometry {
        case path(CGPath)
        case text(SvgLabel)
    }

    let geometry: Geometry
    let fill: SvgPaint?
    let stroke: SvgPaint?
    /// SVG's initial stroke width is 1; a negative width is invalid, so 1 too.
    let strokeWidth: CGFloat
    let opacity: Double?
}

struct SvgLabel: Equatable {
    let text: String
    let position: CGPoint
    let size: CGFloat
    let weight: CGFloat
    enum Anchor: String { case start, middle, end }
    let anchor: Anchor
}

/// A drawing's contents: shapes and groups in paint order.
indirect enum SvgItem {
    case shape(SvgShape)
    case group(transform: CGAffineTransform?, opacity: Double?, items: [SvgItem])
}

enum SvgPicture {
    /// The components an Svg draws (upstream's `DRAWABLE`).
    static let drawable: Set<String> = Set(shapeNames + ["G"])

    /// The nesting a group may have inside a drawing; a deeper group draws
    /// nothing. Upstream's schema allows none, but the parser keeps a
    /// nested G, and a browser draws it.
    static let groupDepth = 32

    /// The items a drawing's drawable elements give, in order.
    static func items(_ elements: [Element]) -> [SvgItem] {
        // Each frame is a group still being filled: its items so far, the
        // elements left to read, and what closes it.
        struct Frame {
            var items: [SvgItem] = []
            var pending: [Element]
            var transform: CGAffineTransform?
            var opacity: Double?
        }
        var stack = [Frame(pending: elements.reversed())]
        while let last = stack.indices.last {
            guard let element = stack[last].pending.popLast() else {
                let done = stack.removeLast()
                guard let parent = stack.indices.last else { return done.items }
                stack[parent].items.append(.group(transform: done.transform, opacity: done.opacity, items: done.items))
                continue
            }
            if element.typeName == "G" {
                guard stack.count <= groupDepth else { continue }
                stack.append(Frame(pending: groupChildren(element).reversed(),
                                   transform: SvgAttributes.transform(element.prop("transform")),
                                   opacity: SvgAttributes.opacity(element.prop("opacity"))))
            } else if let shape = shape(element) {
                stack[last].items.append(.shape(shape))
            }
        }
        return []
    }

    /// A group's elements, as `renderNode(props.children)` renders them: a
    /// single element or a list, with nested lists flattened. Anything that
    /// is not a shape or a group is HTML inside an `<svg>` to a browser,
    /// which draws nothing. Walks an explicit stack.
    private static func groupChildren(_ element: Element) -> [Element] {
        var found: [Element] = []
        var pending: [PropValue] = element.prop("children").map { [$0] } ?? []
        while let value = pending.popLast() {
            switch value {
            case let .element(child) where drawable.contains(child.typeName): found.append(child)
            case let .list(items): pending.append(contentsOf: items.reversed())
            default: continue
            }
        }
        return found
    }

    /// One shape, or nil when the element is not one of the shapes.
    static func shape(_ element: Element) -> SvgShape? {
        func number(_ name: String) -> CGFloat? { SvgAttributes.number(element.prop(name)).map { CGFloat($0) } }
        func coordinate(_ name: String) -> CGFloat { number(name) ?? 0 }
        func size(_ name: String) -> CGFloat { max(0, number(name) ?? 0) }

        switch element.typeName {
        case "Circle":
            let r = size("r")
            return painted(element, filled: true,
                           ellipse(center: CGPoint(x: coordinate("cx"), y: coordinate("cy")), rx: r, ry: r))
        case "Ellipse":
            return painted(element, filled: true,
                           ellipse(center: CGPoint(x: coordinate("cx"), y: coordinate("cy")), rx: size("rx"), ry: size("ry")))
        case "Rect":
            return painted(element, filled: true, rect(x: coordinate("x"), y: coordinate("y"),
                                                       width: size("width"), height: size("height"), rx: number("rx")))
        case "Line":
            let path = CGMutablePath()
            path.move(to: CGPoint(x: coordinate("x1"), y: coordinate("y1")))
            path.addLine(to: CGPoint(x: coordinate("x2"), y: coordinate("y2")))
            return painted(element, filled: false, path)
        case "Path":
            let d = SvgAttributes.pathData(element.prop("d"))
            return painted(element, filled: element.prop("fill") != nil, d.map(LucidePath.readUpToError) ?? CGMutablePath())
        case "Polyline", "Polygon":
            let closed = element.typeName == "Polygon"
            let points = SvgAttributes.points(element.prop("points")).map(Self.points) ?? []
            let path = CGMutablePath()
            if let first = points.first {
                path.move(to: first)
                for point in points.dropFirst() { path.addLine(to: point) }
                if closed { path.closeSubpath() }
            }
            return painted(element, filled: closed, path)
        case "SvgText":
            return label(element)
        default:
            return nil
        }
    }

    /// `paintAttrs(props, filled)`. A prop given as null still counts as
    /// given, as `!== undefined` counts it.
    private static func painted(_ element: Element, filled: Bool, _ path: CGPath) -> SvgShape {
        let fillProp = element.prop("fill"), strokeProp = element.prop("stroke")
        let fill: SvgPaint? = if let fillProp {
            given(fillProp)
        } else {
            filled && strokeProp == nil ? .current : nil
        }
        let stroke: SvgPaint? = if let strokeProp {
            given(strokeProp)
        } else {
            filled ? nil : .current
        }
        let width = SvgAttributes.number(element.prop("strokeWidth")) ?? (filled ? 1 : 2)
        return SvgShape(geometry: .path(path), fill: fill, stroke: stroke,
                        strokeWidth: width < 0 ? 1 : CGFloat(width),
                        opacity: SvgAttributes.opacity(element.prop("opacity")))
    }

    /// A paint prop that was given: `fg(value)`, where a refused value and
    /// CSS `none` (any ASCII case) both paint nothing.
    private static func given(_ value: PropValue) -> SvgPaint? {
        guard let color = ColorValue.foreground(value) else { return nil }
        if case let .css(text) = color, isNone(text) { return nil }
        return .color(color)
    }

    private static func isNone(_ css: String) -> Bool {
        String(String.UnicodeScalarView(css.unicodeScalars.map(ASCII.lowercased))) == "none"
    }

    private static func ellipse(center: CGPoint, rx: CGFloat, ry: CGFloat) -> CGPath {
        // SVG draws nothing for a zero radius, not even a stroke.
        guard rx > 0, ry > 0 else { return CGMutablePath() }
        return CGPath(ellipseIn: CGRect(x: center.x - rx, y: center.y - ry, width: 2 * rx, height: 2 * ry), transform: nil)
    }

    private static func rect(x: CGFloat, y: CGFloat, width: CGFloat, height: CGFloat, rx: CGFloat?) -> CGPath {
        guard width > 0, height > 0 else { return CGMutablePath() }
        let frame = CGRect(x: x, y: y, width: width, height: height)
        // A negative rx is invalid and ignored; ry follows rx; both stop at half the side.
        let corner = max(0, rx ?? 0)
        let cornerX = min(corner, width / 2), cornerY = min(corner, height / 2)
        guard cornerX > 0, cornerY > 0 else { return CGPath(rect: frame, transform: nil) }
        return CGPath(roundedRect: frame, cornerWidth: cornerX, cornerHeight: cornerY, transform: nil)
    }

    /// A points list as a browser reads it: pairs up to the first error,
    /// without an odd last coordinate.
    static func points(_ text: String) -> [CGPoint] {
        var input = SVGNumberInput(text, strict: true)
        var numbers: [CGFloat] = []
        // Each pass reads a number or ends.
        for _ in 0...text.utf8.count {
            if input.atEnd { break }
            guard let number = input.number() else { break }
            numbers.append(number)
        }
        return stride(from: 0, to: numbers.count - 1, by: 2).map { CGPoint(x: numbers[$0], y: numbers[$0 + 1]) }
    }

    private static func label(_ element: Element) -> SvgShape {
        let weight: CGFloat = switch element.word("weight") {
        case "semibold": 640
        case "medium": 560
        default: 440
        }
        let size = SvgAttributes.number(element.prop("size")) ?? 12
        // `fg(props.fill) ?? "currentColor"`: unlike a shape's paint, a null
        // or refused fill gives the drawing's colour.
        // `none` paints nothing, here too.
        let fill: SvgPaint? = switch ColorValue.foreground(element.prop("fill")) {
        case nil: .current
        case let .css(text)? where isNone(text): nil
        case let color?: .color(color)
        }
        let label = SvgLabel(
            text: collapsed(element.prop("text")),
            position: CGPoint(x: SvgAttributes.number(element.prop("x")) ?? 0, y: SvgAttributes.number(element.prop("y")) ?? 0),
            // A negative font size is invalid and ignored; this drawing then uses 12.
            size: CGFloat(size < 0 ? 12 : size),
            weight: weight,
            anchor: element.word("anchor").flatMap(SvgLabel.Anchor.init) ?? .start)
        return SvgShape(geometry: .text(label), fill: fill, stroke: nil, strokeWidth: 1, opacity: nil)
    }

    /// `String(props.text ?? "")` as SVG lays it out: runs of spaces, tabs
    /// and line breaks become one space, and the ends are trimmed. Lists
    /// join on commas and objects are "[object Object]", as the text
    /// components' `TextPart.string` gives them.
    private static func collapsed(_ value: PropValue?) -> String {
        let text = value.map { TextPart(id: "text", value: $0).string } ?? ""
        return text.unicodeScalars.split { " \t\n\r\u{0c}".unicodeScalars.contains($0) }
            .map { String(String.UnicodeScalarView($0)) }.joined(separator: " ")
    }
}
