// Button, IconButton and Pressable drawn natively: upstream's
// components/{Button,IconButton,Pressable}. A click goes through
// `ActionControl`; the looks are values, so tests read them directly.
import OpenUINative
import SwiftUI

// MARK: Button

/// Button's look for one variant, size and colour (button.styles.ts).
struct ButtonLook: Equatable {
    enum Variant: String { case solid, outline, soft, ghost }
    enum Size: String { case sm, md, lg }
    enum Tone: String { case danger, success }

    var variant: Variant
    var size: Size
    /// danger or success; primary, the default, is no tone.
    var tone: Tone?

    init(variant: Variant = .solid, size: Size = .md, tone: Tone? = nil) {
        self.variant = variant
        self.size = size
        self.tone = tone
    }

    init(_ element: Element) {
        self.init(variant: element.word("variant").flatMap(Variant.init) ?? .solid,
                  size: element.word("size").flatMap(Size.init) ?? .md,
                  tone: element.word("color").flatMap(Tone.init))
    }

    var minHeight: CGFloat {
        switch size {
        case .sm: 32
        case .md: 36
        case .lg: 44
        }
    }

    var fontSize: CGFloat {
        switch size {
        case .sm: 13
        case .md: 14
        case .lg: 15
        }
    }

    static let fontWeight: CGFloat = 560
    static let disabledOpacity = 0.4
    /// react-components' gap between the icon and the label (`--openui-space-xs`).
    static let iconGap: CGFloat = 7

    /// Inline padding: the size's, except ghost's tighter 10.
    var horizontalPadding: CGFloat {
        if variant == .ghost { return 10 }
        switch size {
        case .sm: return 12
        case .md: return 16
        case .lg: return 20
        }
    }

    var iconSide: CGFloat { size == .sm ? 14 : 16 }

    private func toneColor(_ theme: IntelligentTheme) -> ThemeColor? {
        switch tone {
        case .danger?: theme.danger
        case .success?: theme.success
        case nil: nil
        }
    }

    /// The label and icon colour: on ink for solid (the canvas on a tone),
    /// else the tone or ink.
    func label(_ theme: IntelligentTheme) -> ThemeColor {
        if variant == .solid { return tone == nil ? theme.onInk : theme.canvas }
        return toneColor(theme) ?? theme.ink
    }

    /// The fill at rest, hovered or pressed. Outline and soft fill the canvas
    /// and the surface at rest; hover is the kit's 5% wash and press its 8%.
    func fill(_ theme: IntelligentTheme, hovered: Bool, pressed: Bool) -> ThemeColor? {
        if variant == .solid {
            if let tone = toneColor(theme) { return tone }
            return pressed || hovered ? theme.inkHover : theme.ink
        }
        // Soft's highlight is the pressed wash on hover too.
        if pressed || hovered && variant == .soft { return theme.pressed }
        if hovered { return theme.hover }
        switch variant {
        case .outline: return theme.canvas
        case .soft: return theme.surface
        default: return nil
        }
    }

    /// A toned solid button brightens on hover (`brightness(1.08)`).
    func brightens(hovered: Bool) -> Bool { hovered && variant == .solid && tone != nil }

    /// Only outline draws a border.
    func border(_ theme: IntelligentTheme) -> ThemeColor? { variant == .outline ? theme.border : nil }
}

struct IntelligentButton: View {
    let element: Element
    @Environment(\.liveProgram) private var live
    @Environment(\.formName) private var form
    @Environment(\.formContext) private var context
    @Environment(\.isEnabled) private var isEnabled
    @Environment(\.intelligentTheme) private var theme

    var body: some View {
        let control = ActionControl(element)
        let look = ButtonLook(element)
        let label = control.message
        let icon = element.word("icon").flatMap { $0.isEmpty ? nil : $0 }
        let block = element.flag("block")
        Button {
            guard isEnabled else { return }
            control.run(in: live, form: form, validation: context?.validation)
        } label: {
            HStack(spacing: ButtonLook.iconGap) {
                if let icon {
                    LucideDrawing(name: icon, tint: look.label(theme).color)
                        .frame(width: look.iconSide, height: look.iconSide)
                }
                Text(verbatim: label)
                    .font(layoutFont(size: look.fontSize, weight: ButtonLook.fontWeight))
                    .multilineTextAlignment(.center)
                    .fixedSize(horizontal: false, vertical: true)
            }
            .foregroundStyle(look.label(theme).color)
        }
        .buttonStyle(IntelligentButtonStyle(look: look, theme: theme, block: block))
        .disabled(!control.isEnabled(in: live))
        .accessibilityLabel(Text(verbatim: label))
    }
}

private struct IntelligentButtonStyle: ButtonStyle {
    let look: ButtonLook
    let theme: IntelligentTheme
    let block: Bool

    func makeBody(configuration: Configuration) -> some View {
        Pill(configuration: configuration, look: look, theme: theme, block: block)
    }

    private struct Pill: View {
        let configuration: Configuration
        let look: ButtonLook
        let theme: IntelligentTheme
        let block: Bool
        @Environment(\.isEnabled) private var isEnabled
        @State private var pointer = false
        @Environment(\.controlHoverOverride) private var hoverOverride
        private var hovered: Bool { hoverOverride ?? pointer }

        var body: some View {
            let active = isEnabled && hovered
            let pressed = isEnabled && configuration.isPressed
            configuration.label
                .padding(.horizontal, look.horizontalPadding)
                .padding(.vertical, 4)
                .frame(maxWidth: block ? .infinity : nil, minHeight: look.minHeight)
                .background {
                    if let fill = look.fill(theme, hovered: active, pressed: pressed) {
                        Capsule().fill(fill.color)
                    }
                }
                .overlay {
                    if let border = look.border(theme) { Capsule().strokeBorder(border.color, lineWidth: 1) }
                }
                .brightness(look.brightens(hovered: active) ? 0.08 : 0)
                .contentShape(.interaction, Capsule())
                .opacity(isEnabled ? 1 : ButtonLook.disabledOpacity)
                .onHover { pointer = $0 }
        }
    }
}

// MARK: IconButton

/// IconButton's look (iconButton.styles.ts): a 32-point circle with a
/// 16-point glyph. Outline has a border, ghost is muted, solid is ink.
/// Unlike Button, a disabled IconButton does not fade: react-components'
/// IconButton turns outline and ghost glyphs to `--openui-text-neutral-
/// tertiary` (ink at 20%) and gives ghost a 6% `--openui-border-default`
/// border; solid stays as it is, its `accent-disabled` being ink.
struct IconButtonLook: Equatable {
    enum Variant: String { case outline, ghost, solid }

    var variant: Variant

    init(variant: Variant = .outline) { self.variant = variant }

    init(_ element: Element) {
        self.init(variant: element.word("variant").flatMap(Variant.init) ?? .outline)
    }

    static let side: CGFloat = 32
    static let glyph: CGFloat = 16
    /// react-components' `--openui-text-neutral-tertiary` (defaultTheme.ts).
    static let disabledGlyphAlpha = 0.20
    /// react-components' `--openui-border-default` (defaultTheme.ts).
    static let disabledGhostBorderAlpha = 0.06

    func glyph(_ theme: IntelligentTheme, enabled: Bool = true) -> ThemeColor {
        if variant == .solid { return theme.onInk }
        if !enabled { return theme.ink.mixedWithTransparent(Self.disabledGlyphAlpha) }
        return variant == .ghost ? theme.muted : theme.ink
    }

    func fill(_ theme: IntelligentTheme, hovered: Bool, pressed: Bool) -> ThemeColor? {
        if variant == .solid { return hovered && !pressed ? theme.inkHover : theme.ink }
        return hovered || pressed ? theme.hover : nil
    }

    func border(_ theme: IntelligentTheme, enabled: Bool = true) -> ThemeColor? {
        switch variant {
        case .outline: theme.border
        case .ghost: enabled ? nil : theme.ink.mixedWithTransparent(Self.disabledGhostBorderAlpha)
        case .solid: theme.ink
        }
    }
}

struct IntelligentIconButton: View {
    let element: Element
    @Environment(\.liveProgram) private var live
    @Environment(\.formName) private var form
    @Environment(\.formContext) private var context
    @Environment(\.isEnabled) private var isEnabled
    @Environment(\.intelligentTheme) private var theme

    var body: some View {
        let control = ActionControl(element)
        let look = IconButtonLook(element)
        let label = ActionControl.text(element.prop("label"))
        // `.disabled` below applies to the button, not to this view's own
        // environment, so the glyph reads the control's state itself.
        let enabled = isEnabled && control.isEnabled(in: live)
        Button {
            guard isEnabled else { return }
            control.run(in: live, form: form, validation: context?.validation)
        } label: {
            ZStack {
                LucideDrawing(name: element.word("icon"), tint: look.glyph(theme, enabled: enabled).color)
            }
            .frame(width: IconButtonLook.glyph, height: IconButtonLook.glyph)
        }
        .buttonStyle(IconButtonStyle(look: look, theme: theme))
        .disabled(!control.isEnabled(in: live))
        .accessibilityLabel(Text(verbatim: control.message))
        .help(label)
    }
}

private struct IconButtonStyle: ButtonStyle {
    let look: IconButtonLook
    let theme: IntelligentTheme

    func makeBody(configuration: Configuration) -> some View {
        Round(configuration: configuration, look: look, theme: theme)
    }

    private struct Round: View {
        let configuration: Configuration
        let look: IconButtonLook
        let theme: IntelligentTheme
        @Environment(\.isEnabled) private var isEnabled
        @State private var pointer = false
        @Environment(\.controlHoverOverride) private var hoverOverride
        private var hovered: Bool { hoverOverride ?? pointer }

        var body: some View {
            configuration.label
                .frame(width: IconButtonLook.side, height: IconButtonLook.side)
                .background {
                    if let fill = look.fill(theme, hovered: isEnabled && hovered, pressed: isEnabled && configuration.isPressed) {
                        Circle().fill(fill.color)
                    }
                }
                .overlay {
                    if let border = look.border(theme, enabled: isEnabled) { Circle().strokeBorder(border.color, lineWidth: 1) }
                }
                .contentShape(.interaction, Circle())
                .onHover { pointer = $0 }
        }
    }
}

// MARK: Pressable

/// Pressable's wash, ring, badge and scale (pressable.styles.ts). A
/// checklist tile, one holding a Row, shows its own check, so selection adds
/// no wash, ring or badge, and it never scales.
struct PressableLook: Equatable {
    var selected: Bool
    var checklist: Bool

    static let badge: CGFloat = 18
    static let badgeInset: CGFloat = 8
    static let tick: CGFloat = 12

    /// The ink wash's opacity.
    func wash(hovered: Bool, pressed: Bool, enabled: Bool) -> Double {
        if selected && checklist { return 0 }
        if enabled && pressed { return 0.08 }
        if enabled && hovered { return 0.05 }
        return selected ? 0.06 : 0
    }

    func scale(hovered: Bool, pressed: Bool, enabled: Bool, reducesMotion: Bool) -> CGFloat {
        guard enabled, !checklist, !reducesMotion else { return 1 }
        if pressed { return 0.98 }
        return hovered ? 1.01 : 1
    }

    var ring: Bool { selected && !checklist }
    var showsBadge: Bool { selected && !checklist }
}

extension EnvironmentValues {
    /// Inside a Pressable, a struck-through Text turns muted.
    @Entry var insidePressable = false
    /// Set only by tests: pins the hover state of Button, IconButton and
    /// Pressable, as the pointer over a test window would otherwise decide
    /// it. Nil, the default, follows the pointer.
    @Entry var controlHoverOverride: Bool? = nil
}

struct IntelligentPressable: View {
    let element: Element
    let path: String
    @Environment(\.liveProgram) private var live
    @Environment(\.formName) private var form
    @Environment(\.formContext) private var context
    @Environment(\.isEnabled) private var isEnabled
    @Environment(\.intelligentTheme) private var theme
    @Environment(\.reducesMotion) private var reducesMotion

    /// The tile's content: a column with no gap, the tile's padding,
    /// background and radius (lg by default), drawn as a Box would be so a
    /// raw background flips the ink inside.
    private var tile: Element {
        var box = element
        box.typeName = "Box"
        box.props = element.props.filter { ["children", "padding", "background", "radius"].contains($0.name) }
        if let template = box.props.first {
            var gap = template
            gap.name = "gap"
            gap.value = .scalar(.number(0))
            box.props.append(gap)
            if Radius(element.prop("radius")?.ruleScalar) == nil {
                var radius = template
                radius.name = "radius"
                radius.value = .scalar(.string(RadiusToken.lg.rawValue))
                box.props.removeAll { $0.name == "radius" }
                box.props.append(radius)
            }
        }
        return box
    }

    var body: some View {
        let control = ActionControl(element)
        let look = PressableLook(selected: element.flag("selected"),
                                 checklist: element.layoutChildren.contains { $0.element?.typeName == "Row" })
        let radius = Radius(element.prop("radius")?.ruleScalar).map(theme.radius) ?? theme.radiusLg
        // A Button, so a press is tracked and a nested control keeps its own
        // clicks: the innermost button takes them.
        Button {
            guard isEnabled else { return }
            control.run(in: live, form: form, validation: context?.validation)
        } label: {
            LayoutContainer(element: tile, path: path)
                .environment(\.insidePressable, true)
        }
        .buttonStyle(PressableStyle(look: look, theme: theme,
                                    ink: element.prop("background")?.ruleScalar?.string.flatMap(onColor),
                                    shape: RoundedRectangle(cornerRadius: layoutPoints(radius), style: .circular),
                                    reducesMotion: reducesMotion))
        .disabled(!control.isEnabled(in: live))
        .accessibilityAddTraits(look.selected ? .isSelected : [])
        .accessibilityLabel(Text(verbatim: control.message))
    }
}

private struct PressableStyle: ButtonStyle {
    let look: PressableLook
    let theme: IntelligentTheme
    /// The flipped ink on a raw background, which the wash, ring and badge use.
    let ink: ThemeColor?
    let shape: RoundedRectangle
    let reducesMotion: Bool

    func makeBody(configuration: Configuration) -> some View {
        Tile(configuration: configuration, style: self)
    }

    private struct Tile: View {
        let configuration: Configuration
        let style: PressableStyle
        @Environment(\.isEnabled) private var isEnabled
        @State private var pointer = false
        @Environment(\.controlHoverOverride) private var hoverOverride
        private var hovered: Bool { hoverOverride ?? pointer }

        var body: some View {
            let look = style.look
            let badgeInk = style.ink ?? style.theme.ink
            // On a raw background the tick contrasts with the flipped ink.
            let tickInk = style.ink.map { $0 == .hex(0xffffff) ? ThemeColor.hex(0x0d0d0d) : ThemeColor.hex(0xffffff) }
                ?? style.theme.onInk
            let pressed = configuration.isPressed
            configuration.label
                .overlay {
                    style.shape.fill(badgeInk.color.opacity(look.wash(hovered: hovered, pressed: pressed, enabled: isEnabled)))
                        .allowsHitTesting(false)
                }
                .overlay {
                    if look.ring {
                        style.shape.strokeBorder(badgeInk.mixedWithTransparent(0.2).color, lineWidth: 1)
                            .allowsHitTesting(false)
                    }
                }
                .overlay(alignment: .topTrailing) {
                    if look.showsBadge {
                        PressableBadge(fill: badgeInk.color, tick: tickInk.color)
                            .padding(PressableLook.badgeInset)
                            .allowsHitTesting(false)
                    }
                }
                .contentShape(.interaction, style.shape)
                .scaleEffect(look.scale(hovered: hovered, pressed: pressed, enabled: isEnabled,
                                        reducesMotion: style.reducesMotion))
                .animation(style.reducesMotion ? nil : .easeOut(duration: 0.12), value: hovered)
                .animation(style.reducesMotion ? nil : .easeOut(duration: 0.12), value: pressed)
                .onHover { pointer = $0 }
        }
    }
}

/// The selected tile's 18-point ink badge with upstream's 12-point tick.
private struct PressableBadge: View {
    let fill: Color
    let tick: Color

    var body: some View {
        Circle()
            .fill(fill)
            .frame(width: PressableLook.badge, height: PressableLook.badge)
            .overlay {
                Canvas { context, size in
                    let scale = PressableLook.tick / 12
                    context.translateBy(x: (size.width - PressableLook.tick) / 2, y: (size.height - PressableLook.tick) / 2)
                    var tickPath = Path()
                    tickPath.move(to: CGPoint(x: 2.5 * scale, y: 6.2 * scale))
                    tickPath.addLine(to: CGPoint(x: 4.8 * scale, y: 8.5 * scale))
                    tickPath.addLine(to: CGPoint(x: 9.5 * scale, y: 3.5 * scale))
                    context.stroke(tickPath, with: .color(tick),
                                   style: StrokeStyle(lineWidth: 1.8 * scale, lineCap: .round, lineJoin: .round))
                }
            }
            .accessibilityHidden(true)
    }
}
