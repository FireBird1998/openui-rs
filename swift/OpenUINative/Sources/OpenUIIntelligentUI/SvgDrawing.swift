// Svg and its shapes, drawn with Canvas as upstream's components/Svg and
// lib/Svg draw them: the viewBox scaled to fit ("xMidYMid meet") and
// centred, in the ink colour; a drawing without a width fills its column up
// to 1.5x its viewBox width (at least 280pt). A shape or G outside an Svg
// draws in its own 160pt drawing on the 0 to 100 grid (`standalone.tsx`).
// Page components given to an Svg show below the drawing.
import OpenUINative
import SwiftUI

struct SvgElementView: View {
    let element: Element
    let path: String

    /// `Array.isArray(props.children) ? props.children : []`: anything but a
    /// list draws an empty drawing and shows nothing below it.
    private var children: [(index: Int, value: PropValue)] {
        guard case let .list(values)? = element.prop("children") else { return [] }
        return Array(values.enumerated()).map { ($0.offset, $0.element) }
    }

    private static func isDrawable(_ value: PropValue) -> Bool {
        if case let .element(child) = value { SvgPicture.drawable.contains(child.typeName) } else { false }
    }

    var body: some View {
        let children = children
        let drawn = children.compactMap { child -> Element? in
            guard Self.isDrawable(child.value), case let .element(element) = child.value else { return nil }
            return element
        }
        let rest = children.filter { !Self.isDrawable($0.value) }.flatMap { child in
            Element.layoutChildren(child.value, at: ElementPath.child(of: "children", String(child.index)))
        }
        VStack(alignment: .leading, spacing: 0) {
            SvgView(viewBox: SvgAttributes.viewBox(element.prop("viewBox")),
                    width: SvgView.width(element.prop("width")),
                    height: Length(element.prop("height")),
                    label: element.prop("label")?.ruleScalar?.string,
                    items: SvgPicture.items(drawn))
            ForEach(rest) { $0.draw(in: path) }
        }
    }
}

/// A shape or G placed outside an Svg.
struct StandaloneSvgShape: View {
    let element: Element

    var body: some View {
        SvgView(viewBox: SvgAttributes.ViewBox(box: CGRect(x: 0, y: 0, width: 100, height: 100), natural: 100),
                width: .given(.points(160)), height: nil, label: nil, items: SvgPicture.items([element]))
    }
}

struct SvgView: View {
    /// A drawing's width prop: absent (or null), or given, when a value
    /// upstream's `size` drops leaves the width auto.
    enum Width: Equatable {
        case absent
        case given(Length?)
    }

    let viewBox: SvgAttributes.ViewBox
    let width: Width
    let height: Length?
    let label: String?
    let items: [SvgItem]
    @Environment(\.intelligentTheme) private var theme
    @Environment(\.intelligentViewport) private var viewport

    static func width(_ value: PropValue?) -> Width {
        switch value {
        case nil, .scalar(.null)?: .absent
        case let value?: .given(Length(value))
        }
    }

    var body: some View {
        let label = JSWhitespace.trim(label ?? "")
        let frame = SvgFrame(viewBox: viewBox, width: width, height: height, viewport: viewport)
        frame {
            // The canvas spans the width the drawing is offered, so shapes
            // past the viewBox's sides still show there (`overflow: visible`).
            Canvas { context, size in
                let drawing = frame.drawingSize(in: size.width)
                context.translateBy(x: (size.width - drawing.width) / 2, y: 0)
                SvgRenderer(theme: theme).draw(items, viewBox: viewBox.box, in: &context, size: drawing)
            }
        }
        .accessibilityElement(children: .ignore)
        .accessibilityHidden(label.isEmpty)
        .accessibilityAddTraits(.isImage)
        .accessibilityLabel(Text(verbatim: label))
    }
}

/// Sizes a drawing as upstream's style does: `width: size(width) ?? "100%"`,
/// `max-width` 100% (or the viewBox cap when there is no width),
/// `height: auto` from the viewBox's ratio unless a height is set, centred
/// by `margin-inline: auto` in the space it is offered. The frame takes that
/// whole width; the drawing is centred in it.
struct SvgFrame: Layout {
    let viewBox: SvgAttributes.ViewBox
    let width: SvgView.Width
    let height: Length?
    let viewport: CGSize?

    /// CSS's width for a replaced element with no other size.
    private static let fallbackWidth: CGFloat = 300
    /// CSS's height for a replaced element with no size and no ratio.
    private static let fallbackHeight: CGFloat = 150
    /// The page's font size, for `em` lengths.
    private static let em: CGFloat = 16

    private func container(_ proposal: ProposedViewSize) -> CGFloat? {
        guard let width = proposal.width, width.isFinite else { return nil }
        return layoutPoints(width)
    }

    func drawingSize(in container: CGFloat?) -> CGSize {
        let w: CGFloat
        switch width {
        case .absent:
            let cap = viewBox.natural.flatMap { $0 > 0 ? max(280, CGFloat($0) * 1.5) : nil }
            w = min(container ?? cap ?? Self.fallbackWidth, cap ?? .infinity)
        case let .given(length):
            let resolved = length?.points(relativeTo: container, viewport: viewport, em: Self.em)
            w = min(resolved ?? container ?? Self.fallbackWidth, container ?? .infinity)
        }
        let ratio = viewBox.box.flatMap { $0.width > 0 && $0.height > 0 ? $0.height / $0.width : nil }
        // A percentage height has no definite column height to resolve against, so it is auto.
        let h = height?.points(relativeTo: nil, viewport: viewport, em: Self.em)
            ?? ratio.map { w * $0 } ?? Self.fallbackHeight
        return CGSize(width: layoutPoints(w), height: layoutPoints(h))
    }

    func sizeThatFits(proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) -> CGSize {
        let container = container(proposal)
        let size = drawingSize(in: container)
        return CGSize(width: max(size.width, container ?? 0), height: size.height)
    }

    /// The canvas fills the frame; it finds the drawing inside by calling
    /// `drawingSize(in:)` with the frame's width, which gives the same size,
    /// since the frame is the drawing's width or the wider space offered.
    func placeSubviews(in bounds: CGRect, proposal: ProposedViewSize, subviews: Subviews, cache: inout ()) {
        for subview in subviews {
            subview.place(at: bounds.origin, anchor: .topLeading, proposal: ProposedViewSize(bounds.size))
        }
    }
}

/// Paints a drawing's items into a Canvas.
struct SvgRenderer {
    let theme: IntelligentTheme

    /// The largest font size drawn; text larger than this draws at this size.
    static let largestFontSize: CGFloat = 4_096

    func draw(_ items: [SvgItem], viewBox: CGRect?, in context: inout GraphicsContext, size: CGSize) {
        if let box = viewBox {
            // A zero-sized viewBox disables rendering.
            guard box.width > 0, box.height > 0 else { return }
            let scale = min(size.width / box.width, size.height / box.height)
            context.translateBy(x: (size.width - box.width * scale) / 2 - box.minX * scale,
                                y: (size.height - box.height * scale) / 2 - box.minY * scale)
            context.scaleBy(x: scale, y: scale)
        }
        draw(items, in: context)
    }

    // Recursion is bounded: SvgPicture builds groups at most
    // `SvgPicture.groupDepth` deep.
    private func draw(_ items: [SvgItem], in context: GraphicsContext) {
        for item in items {
            switch item {
            case let .shape(shape):
                composited(opacity: shape.opacity, in: context) { draw(shape, in: &$0) }
            case let .group(transform, opacity, inner):
                var group = context
                if let transform { group.concatenate(transform) }
                composited(opacity: opacity, in: group) { draw(inner, in: $0) }
            }
        }
    }

    /// SVG's `opacity` applies to the element as one picture, so its fill
    /// and stroke (or a group's shapes) never show through each other.
    private func composited(opacity: Double?, in context: GraphicsContext, _ body: (inout GraphicsContext) -> Void) {
        var context = context
        guard let opacity, opacity < 1 else { return body(&context) }
        context.opacity = opacity
        context.drawLayer { layer in body(&layer) }
    }

    /// A paint's colour. CSS that names no colour leaves the inherited
    /// paint: black for a fill (SVG's initial fill), none for a stroke.
    private func color(_ paint: SvgPaint?, invalid: ThemeColor?) -> Color? {
        switch paint {
        case nil: return nil
        case .current: return theme.ink.color
        case let .color(value):
            switch theme.paint(value) {
            case let .color(color)?: return color.color
            case .currentColor?: return theme.ink.color
            case nil: return invalid?.color
            }
        }
    }

    private func draw(_ shape: SvgShape, in context: inout GraphicsContext) {
        switch shape.geometry {
        case let .path(cgPath):
            let path = Path(cgPath)
            if let fill = color(shape.fill, invalid: .hex(0x000000)) {
                context.fill(path, with: .color(fill))
            }
            if shape.strokeWidth > 0, let stroke = color(shape.stroke, invalid: nil) {
                context.stroke(path, with: .color(stroke),
                               style: StrokeStyle(lineWidth: shape.strokeWidth, lineCap: .round, lineJoin: .round))
            }
        case let .text(label):
            guard label.size > 0, !label.text.isEmpty,
                  let fill = color(shape.fill, invalid: .hex(0x000000)) else { return }
            let font = layoutFont(size: min(label.size, Self.largestFontSize), weight: label.weight)
            let text = context.resolve(Text(verbatim: label.text).font(font).foregroundStyle(fill))
            let measured = text.measure(in: CGSize(width: CGFloat.infinity, height: .infinity))
            let baseline = text.firstBaseline(in: measured)
            let x = switch label.anchor {
            case .start: label.position.x
            case .middle: label.position.x - measured.width / 2
            case .end: label.position.x - measured.width
            }
            context.draw(text, in: CGRect(x: x, y: label.position.y - baseline,
                                          width: measured.width, height: measured.height))
        }
    }
}
