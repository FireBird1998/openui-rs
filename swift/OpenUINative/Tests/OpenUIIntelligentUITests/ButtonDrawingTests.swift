import AppKit
@testable import OpenUIIntelligentUI
@testable import OpenUINative
import SwiftUI
import SwiftTestSupport
import Testing

/// Button, IconButton and Pressable mounted in a window: clicks at measured
/// frames, what they draw, and their looks as values.
extension CollectionDrawingTests {
    @Suite(NativeTestWatchdog()) @MainActor struct ButtonDrawingTests {
        final class Events {
            var all: [HostEvent] = []
        }

        /// Draws the three controls as the library does, with hover pinned
        /// through the seam, so the pointer over the window decides nothing.
        static func pinnedHover(_ hover: Bool) -> @MainActor @Sendable (Element, String) -> AnyView? {
            { element, path in
                switch element.typeName {
                case "Button": AnyView(IntelligentButton(element: element).environment(\.controlHoverOverride, hover))
                case "IconButton": AnyView(IntelligentIconButton(element: element).environment(\.controlHoverOverride, hover))
                case "Pressable":
                    AnyView(IntelligentPressable(element: element, path: path).environment(\.controlHoverOverride, hover))
                default: nil
                }
            }
        }

        private func mount(_ program: String, width: CGFloat = 320, height: CGFloat = 240,
                           mode: IntelligentUIMode? = .light, colorSpace: WindowColorSpace? = nil,
                           reduceMotion: Bool? = nil, hover: Bool? = nil) async throws -> (CollectionWindow, Events) {
            let library: @MainActor @Sendable (Element, String) -> AnyView? = { _, _ in nil }
            let mounted = try await CollectionWindow(program, width: width, height: height, mode: mode,
                                                     colorSpace: colorSpace, reduceMotion: reduceMotion,
                                                     component: hover.map { Self.pinnedHover($0) } ?? library)
            let events = Events()
            mounted.live.onHostEvent = { events.all.append($0) }
            return (mounted, events)
        }

        private func centre(_ rect: CGRect) -> CGPoint { CGPoint(x: rect.midX, y: rect.midY) }

        @Test func clicksOnEachDrawnControlRunTheirStepsInOrder() async throws {
            let (mounted, events) = try await mount("""
            $n = 0
            $m = 0
            $k = 0
            root = Col([Button("Go", Action([@Set($n, 1), @Set($n, $n * 10), @ToAssistant("Sent")])), IconButton("plus", Action([@Set($m, 2), @Set($m, $m + 3)]), "More"), Pressable([Text("Tile")], Action([@Set($k, 5), @Set($k, $k - 1)]))], 2)
            """)
            defer { mounted.window.closeForTest() }
            try await mounted.click(centre(try mounted.rect("/children/0")))
            #expect(mounted.live.value(of: "$n") == .number(10))
            #expect(events.all.map(\.humanFriendlyMessage) == ["Sent"])
            #expect(events.all.first?.formState["$n"] == .number(10))
            try await mounted.click(centre(try mounted.rect("/children/1")))
            #expect(mounted.live.value(of: "$m") == .number(5))
            try await mounted.click(centre(try mounted.rect("/children/2")))
            #expect(mounted.live.value(of: "$k") == .number(4))
            #expect(events.all.count == 1)
            #expect(mounted.live.failure == nil)
        }

        @Test func aDrawnButtonWithoutAnActionSendsItsLabel() async throws {
            let (mounted, events) = try await mount(#"root = Col([Button("Plan my trip", null, "outline"), IconButton("plus"), Pressable([Text("Tile")])], 2)"#)
            defer { mounted.window.closeForTest() }
            for index in 0..<3 { try await mounted.click(centre(try mounted.rect("/children/\(index)"))) }
            #expect(events.all.map(\.type) == ["continue_conversation"])
            #expect(events.all.map(\.humanFriendlyMessage) == ["Plan my trip"])
        }

        @Test func allThreeIgnoreClicksWhileTheResponseIsBlocked() async throws {
            let (mounted, events) = try await mount("""
            $n = 0
            root = Col([Button("Go", @Set($n, $n + 1)), IconButton("plus", @Set($n, $n + 10)), Pressable([Text("Tile")], @Set($n, $n + 100)), Button("Ask")], 2)
            """)
            defer { mounted.window.closeForTest() }
            let rects = try (0..<4).map { try mounted.rect("/children/\($0)") }
            mounted.live.isStreaming = true
            await mounted.settle()
            for rect in rects { try await mounted.click(centre(rect)) }
            #expect(mounted.live.value(of: "$n") == .number(0))
            #expect(events.all.isEmpty)
            // The two buttons report themselves disabled, as upstream's
            // disabled attribute does.
            let buttons = mounted.accessibleButtons.filter { ["Go", "plus"].contains($0.accessibilityLabel?() ?? "") }
            #expect(buttons.count == 2)
            #expect(buttons.allSatisfy { $0.isAccessibilityEnabled?() == false })

            mounted.live.isStreaming = false
            await mounted.settle()
            for rect in rects { try await mounted.click(centre(rect)) }
            #expect(mounted.live.value(of: "$n") == .number(111))
            #expect(events.all.map(\.humanFriendlyMessage) == ["Ask"])
        }

        @Test func aClickOnAControlInsideAPressableStaysWithThatControl() async throws {
            let (mounted, _) = try await mount("""
            $a = 0
            $b = 0
            root = Col([Pressable([Row([IconButton("plus", @Set($a, $a + 1), "More"), Text("Tile text")], 2)], @Set($b, $b + 1), null, 3)])
            """)
            defer { mounted.window.closeForTest() }
            try await mounted.click(centre(try mounted.rect("/children/0/children/0/children/0")))
            #expect(mounted.live.value(of: "$a") == .number(1))
            #expect(mounted.live.value(of: "$b") == .number(0))
            try await mounted.click(centre(try mounted.rect("/children/0/children/0/children/1")))
            #expect(mounted.live.value(of: "$a") == .number(1))
            #expect(mounted.live.value(of: "$b") == .number(1))
        }

        @Test func anOverflowingChildCannotPressItsTileFromOutsideIt() async throws {
            // The 120-point tile holds a 260-point Box, which overflows it.
            let (mounted, _) = try await mount("""
            $b = 0
            root = Col([Box([Pressable([Box([Text("Wide")], null, null, null, null, null, null, 260, 40)], @Set($b, $b + 1))], null, null, null, null, null, null, 120)], 0, "start")
            """)
            defer { mounted.window.closeForTest() }
            let tile = try mounted.rect("/children/0/children/0")
            let wide = try mounted.rect("/children/0/children/0/children/0")
            try #require(wide.maxX > tile.maxX + 40)
            try await mounted.click(CGPoint(x: (tile.maxX + wide.maxX) / 2, y: wide.midY))
            #expect(mounted.live.value(of: "$b") == .number(0))
            try await mounted.click(CGPoint(x: tile.midX, y: wide.midY))
            #expect(mounted.live.value(of: "$b") == .number(1))
        }

        @Test func aSubmitButtonInAFormChecksTheFieldsBeforeSending() async throws {
            let (mounted, events) = try await mount("""
            root = Col([Form([Input("", "Email", "text", null, {required: true}), Button("Send", @ToAssistant("Help me"))])])
            """, height: 260)
            defer { mounted.window.closeForTest() }
            let send = try mounted.rect("/children/0/children/1")
            let before = try mounted.rect("/children/0").height
            try await mounted.click(centre(send))
            #expect(events.all.isEmpty)
            // The field's error appears under it.
            try await mounted.waitForLayout("the Email error to show", for: .seconds(5)) {
                try mounted.rect("/children/0").height > before + 10
            }
            #expect(try mounted.rect("/children/0").height > before + 10)
        }

        @Test func buttonsUseUpstreamsMinimumHeightsAndTheIconButtonIsACircle() async throws {
            let (mounted, _) = try await mount(#"root = Col([Button("Small", null, null, null, "sm"), Button("Medium"), Button("Large", null, null, null, "lg"), IconButton("plus"), Button("Icon", null, null, null, "sm", "plus")], 2)"#,
                                               height: 280)
            defer { mounted.window.closeForTest() }
            let heights = try (0..<3).map { try mounted.rect("/children/\($0)").height }
            #expect(heights == [32, 36, 44])
            let round = try mounted.rect("/children/3")
            #expect(round.size == CGSize(width: IconButtonLook.side, height: IconButtonLook.side))
            // The icon adds its 14-point glyph and the gap, not height.
            let small = try mounted.rect("/children/0")
            let icon = try mounted.rect("/children/4")
            #expect(icon.height == 32)
            #expect(icon.width > small.width - 20 + 14)
        }

        @Test func aButtonHugsItsLabelAtTheColumnStartAndBlockFillsTheColumn() async throws {
            // Even a centred column keeps a Button at its start.
            let (mounted, _) = try await mount(#"root = Col([Col([Button("Go"), Button("Go", null, null, null, null, null, null, true)], 2, "center"), Row([Button("Wide", null, null, null, null, null, null, true)])], 2)"#)
            defer { mounted.window.closeForTest() }
            let column = try mounted.rect("/")
            let plain = try mounted.rect("/children/0/children/0")
            let block = try mounted.rect("/children/0/children/1")
            let inRow = try mounted.rect("/children/1/children/0")
            #expect(plain.minX == column.minX)
            #expect(plain.width < column.width / 2)
            #expect(block.minX == column.minX)
            #expect(block.width == column.width)
            #expect(inRow.width == column.width)
        }

        /// Whether a sampled colour is `expected` at `alpha`. The window has
        /// no canvas behind the program, so a fade shows as alpha.
        private func near(_ colour: NSColor, _ expected: NSColor, alpha: CGFloat = 1) -> Bool {
            abs(colour.redComponent - expected.redComponent) < 0.03
                && abs(colour.greenComponent - expected.greenComponent) < 0.03
                && abs(colour.blueComponent - expected.blueComponent) < 0.03
                && abs(colour.alphaComponent - alpha) < 0.03
        }

        @Test(arguments: WindowColorSpace.allCases)
        func aSolidButtonPaintsInkAndADisabledOneFades(space: WindowColorSpace) async throws {
            let (mounted, _) = try await mount(#"root = Col([Button("Go", null, "solid", null, "lg"), Button("Go", null, "solid", null, "lg", null, true), Button("Go", null, "solid", "danger", "lg"), Button("Go", null, "soft", null, "lg"), Button("Go", null, "ghost", null, "lg")], 2)"#,
                                               height: 280, colorSpace: space, hover: false)
            defer { mounted.window.closeForTest() }
            let capture = try MountedViewPixels(capturing: mounted.host, for: "solid buttons", in: space)
            let theme = IntelligentTheme.light
            func fill(_ index: Int) throws -> NSColor {
                let rect = try mounted.rect("/children/\(index)")
                // Inside the 44-point pill's curve, clear of ghost's label at 10.
                return try capture.pixel(at: CGPoint(x: rect.minX + 6, y: rect.midY))
            }
            #expect(near(try fill(0), theme.ink.sRGB))
            #expect(near(try fill(1), theme.ink.sRGB, alpha: ButtonLook.disabledOpacity))
            #expect(near(try fill(2), theme.danger.sRGB))
            var surface = theme.surface
            surface.alpha = 1
            #expect(near(try fill(3), surface.sRGB, alpha: theme.surface.alpha))
            #expect(try fill(4).alphaComponent < 0.01)
        }

        /// Upstream's IconButton does not fade while disabled (streaming):
        /// outline and ghost glyphs turn ink at 20%, outline keeps its
        /// border, ghost gains a 6% border, and solid looks unchanged. The
        /// same window is captured enabled and then disabled, so a glyph's
        /// coverage cancels out: an enabled outline glyph is opaque ink.
        @Test(arguments: ["outline", "ghost", "solid"], WindowColorSpace.allCases)
        func aDisabledIconButtonKeepsUpstreamsLook(variant: String, space: WindowColorSpace) async throws {
            let (mounted, _) = try await mount("""
            $n = 0
            root = Col([IconButton("plus", @Set($n, 1), null, "outline"), IconButton("plus", @Set($n, 1), null, "\(variant)")], 2)
            """, colorSpace: space, hover: false)
            defer { mounted.window.closeForTest() }
            let theme = IntelligentTheme.light
            let reference = try mounted.rect("/children/0")
            let button = try mounted.rect("/children/1")
            let enabled = try MountedViewPixels(capturing: mounted.host, for: "enabled icon buttons", in: space)
            mounted.live.isStreaming = true
            await mounted.settle()
            let disabled = try MountedViewPixels(capturing: mounted.host, for: "disabled icon buttons", in: space)

            /// Every pixel of the 16-point glyph square, in point steps of
            /// half a pixel, except where the plus's two strokes cross: each
            /// stroke composites on its own, as an SVG path's does, so a
            /// translucent glyph is darker there.
            func glyphPoints(_ rect: CGRect) -> [CGPoint] {
                let step = 0.5 / max(enabled.scaleX, 1)
                let side = IconButtonLook.glyph
                let origin = CGPoint(x: rect.midX - side / 2, y: rect.midY - side / 2)
                return stride(from: 0, to: side, by: step).flatMap { dy in
                    stride(from: 0, to: side, by: step).compactMap { dx in
                        abs(dx - side / 2) < 2 && abs(dy - side / 2) < 2 ? nil : CGPoint(x: origin.x + dx, y: origin.y + dy)
                    }
                }
            }
            /// The most opaque glyph pixel, and where it is.
            func peak(_ capture: MountedViewPixels, _ rect: CGRect) throws -> (CGPoint, NSColor) {
                var best = (CGPoint.zero, NSColor.clear)
                for point in glyphPoints(rect) {
                    let pixel = try capture.pixel(at: point)
                    if pixel.alphaComponent > best.1.alphaComponent { best = (point, pixel) }
                }
                return best
            }
            /// The most opaque pixel in the circle's 1-point left edge at its middle.
            func edge(_ capture: MountedViewPixels, _ rect: CGRect) throws -> NSColor {
                let step = 0.5 / max(capture.scaleX, 1)
                return try stride(from: 0, to: 1, by: step).map { try capture.pixel(at: CGPoint(x: rect.minX + $0, y: rect.midY)) }
                    .max { $0.alphaComponent < $1.alphaComponent } ?? .clear
            }

            let (point, opaque) = try peak(enabled, reference)
            // The enabled outline glyph is opaque ink where it covers a pixel.
            try #require(opaque.alphaComponent > 0.5)
            #expect(near(opaque, theme.ink.sRGB, alpha: opaque.alphaComponent))
            let coverage = opaque.alphaComponent
            let offset = CGPoint(x: point.x - reference.minX, y: point.y - reference.minY)
            let same = CGPoint(x: button.minX + offset.x, y: button.minY + offset.y)

            switch variant {
            case "outline", "ghost":
                // Ink at 20%, at the same coverage: not a 40% fade of ink or muted.
                let glyph = try disabled.pixel(at: same)
                #expect(abs(glyph.alphaComponent - IconButtonLook.disabledGlyphAlpha * coverage) < 0.03,
                        "glyph alpha \(glyph.alphaComponent), coverage \(coverage)")
                #expect(abs(glyph.redComponent - theme.ink.sRGB.redComponent) < 0.08)
                let before = try edge(enabled, button)
                let after = try edge(disabled, button)
                if variant == "outline" {
                    // The 8% border stays as it is.
                    #expect(abs(after.alphaComponent - before.alphaComponent) < 0.01,
                            "border alpha \(before.alphaComponent) → \(after.alphaComponent)")
                    #expect(abs(after.alphaComponent - theme.border.alpha) < 0.015)
                } else {
                    // No border while enabled, a 6% border while disabled.
                    #expect(before.alphaComponent < 0.01)
                    #expect(abs(after.alphaComponent - IconButtonLook.disabledGhostBorderAlpha) < 0.015,
                            "ghost border alpha \(after.alphaComponent)")
                }
            default:
                // Solid is unchanged: ink fill, on-ink glyph, every pixel the same.
                var changed = 0
                let step = 0.5 / max(enabled.scaleX, 1)
                for dy in stride(from: 0, to: IconButtonLook.side, by: step) {
                    for dx in stride(from: 0, to: IconButtonLook.side, by: step) {
                        let at = CGPoint(x: button.minX + dx, y: button.minY + dy)
                        let a = try enabled.pixel(at: at), b = try disabled.pixel(at: at)
                        if abs(a.alphaComponent - b.alphaComponent) > 0.01 || abs(a.redComponent - b.redComponent) > 0.01
                            || abs(a.greenComponent - b.greenComponent) > 0.01 || abs(a.blueComponent - b.blueComponent) > 0.01 {
                            changed += 1
                        }
                    }
                }
                #expect(changed == 0)
                #expect(near(try disabled.pixel(at: CGPoint(x: button.minX + 6, y: button.midY)), theme.ink.sRGB))
            }
        }

        /// Clicking a Popover's trigger registers it as open with its form,
        /// so its content's fields count toward a send only then.
        @Test func openingAPopoverInAFormMakesItsFieldsCount() async throws {
            final class Probe { var validation: FormValidation? }
            struct Capture: View {
                let probe: Probe
                @Environment(\.formContext) private var context
                var body: some View {
                    Text("probe").onAppear { probe.validation = context?.validation }
                }
            }
            let probe = Probe()
            let mounted = try await CollectionWindow("""
            root = Col([Form([Popover("Details", [Input("", "Email", "text", null, {required: true})]), Caption("probe"), Button("Send", @ToAssistant("Go"))])], 2, "start")
            """, height: 260, component: { element, _ in
                element.typeName == "Caption" ? AnyView(Capture(probe: probe)) : nil
            })
            defer { mounted.window.closeForTest() }
            let events = Events()
            mounted.live.onHostEvent = { events.all.append($0) }
            let validation = try #require(probe.validation)
            let form = try #require(mounted.live.root?.layoutChildren.first?.element)
            let popover = try #require(form.layoutChildren.first?.element)
            let send = try #require(form.layoutChildren.dropFirst(2).first?.element)
            #expect(validation.openPopovers.isEmpty)

            // Closed: the send goes, as upstream's does.
            try await mounted.click(centre(try mounted.rect("/children/0/children/2")))
            #expect(events.all.map(\.humanFriendlyMessage) == ["Go"])

            let trigger = try mounted.rect("/children/0/children/0")
            let windows = Set(NSApp.windows.map(ObjectIdentifier.init))
            // Only the panel this test opened.
            defer { NSApp.windows.filter { !windows.contains(ObjectIdentifier($0)) }.forEach { $0.closeForTest() } }
            try await mounted.click(centre(trigger))
            try await mounted.waitForLayout("the popover to register as open", for: .seconds(2)) {
                !validation.openPopovers.isEmpty
            }
            #expect(validation.openPopovers == [try #require(popover.path)])
            // Open: the field inside is mounted, so the send stops on it.
            #expect(!ActionControl(send).run(in: mounted.live, form: IntelligentFormScope.name(form), validation: validation))
            #expect(validation.errors["Email"] == "This field is required")
            #expect(events.all.count == 1)
        }

        /// Upstream closes an open Popover on the `pointerdown` outside it
        /// (components/Popover/Popover.tsx `onPointer`), so a mouse click on a
        /// form's Send unmounts the content before the click lands, and the
        /// send goes. An activation with no mouse press, such as VoiceOver's,
        /// leaves the Popover open and its field blocks the send.
        @Test(.requiresDisplay)
        func aMouseClickOnSendClosesAnOpenPopoverFirstAndSends() async throws {
            final class Probe { var validation: FormValidation? }
            struct Capture: View {
                let probe: Probe
                @Environment(\.formContext) private var context
                var body: some View {
                    Color.clear.onAppear { probe.validation = context?.validation }
                }
            }
            let probe = Probe()
            let mounted = try await CollectionWindow("""
            root = Form([Popover("i", [Input("", "Email", "text", null, {required: true})]), Button("Send", @ToAssistant("Go"))])
            """, height: 260, component: { element, _ in
                element.typeName == "Button"
                    ? AnyView(IntelligentButton(element: element).background(Capture(probe: probe))) : nil
            })
            defer { mounted.window.closeForTest() }
            let events = Events()
            mounted.live.onHostEvent = { events.all.append($0) }
            let validation = try #require(probe.validation)
            let send = try mounted.rect("/children/1")

            let windows = Set(NSApp.windows.map(ObjectIdentifier.init))
            func panels() -> [NSWindow] {
                NSApp.windows.filter { !windows.contains(ObjectIdentifier($0)) && $0.isVisible }
            }
            // Only the panel this test opened.
            defer { NSApp.windows.filter { !windows.contains(ObjectIdentifier($0)) }.forEach { $0.closeForTest() } }
            try await mounted.click(centre(try mounted.rect("/children/0")), throughApplication: true)
            try await mounted.waitForLayout("the popover panel to open", for: .seconds(2)) {
                !validation.openPopovers.isEmpty && !panels().isEmpty
            }
            try #require(!validation.openPopovers.isEmpty && !panels().isEmpty, "The panel must be open before Send")

            // No mouse press: the panel stays open and the Email field blocks.
            let button = try #require(mounted.accessibleButtons.first { $0.accessibilityLabel?() == "Send" })
            NativeTestWatchdog.waitingFor("SwiftUI to press Send through accessibility")
            #expect(button.accessibilityPerformPress?() == true)
            await mounted.settle()
            #expect(events.all.isEmpty)
            #expect(validation.errors["Email"] == "This field is required")
            #expect(!validation.openPopovers.isEmpty && !panels().isEmpty)

            // A mouse click through the application, down then up with no
            // turn of the run loop between: the down closes the panel first,
            // and the click still reaches Send.
            try await mounted.click(centre(send), throughApplication: true)
            #expect(events.all.map(\.humanFriendlyMessage) == ["Go"])
            try await mounted.waitForLayout("the popover panel to close", for: .seconds(2)) {
                validation.openPopovers.isEmpty && panels().isEmpty
            }
            #expect(validation.openPopovers.isEmpty)
            #expect(panels().isEmpty)
            #expect(events.all.count == 1)
        }

        @Test(arguments: WindowColorSpace.allCases)
        func hoverRepaintsThroughTheSeam(space: WindowColorSpace) async throws {
            let program = #"root = Col([Button("Go", null, "solid", null, "lg"), Button("Go", null, "ghost", null, "lg")], 2)"#
            let (mounted, _) = try await mount(program, colorSpace: space, hover: true)
            defer { mounted.window.closeForTest() }
            let capture = try MountedViewPixels(capturing: mounted.host, for: "hovered buttons", in: space)
            let theme = IntelligentTheme.light
            func fill(_ index: Int) throws -> NSColor {
                let rect = try mounted.rect("/children/\(index)")
                return try capture.pixel(at: CGPoint(x: rect.minX + 6, y: rect.midY))
            }
            #expect(near(try fill(0), theme.inkHover.sRGB))
            // The 5% ink wash.
            #expect(abs(try fill(1).alphaComponent - theme.hover.alpha) < 0.03)
        }

        @Test(arguments: WindowColorSpace.allCases)
        func aSelectedTileShowsItsBadgeAndRingButAChecklistLineDoesNot(space: WindowColorSpace) async throws {
            let (mounted, _) = try await mount("""
            root = Col([Pressable([Text("Picked")], @Set($x, 1), true, 4), Pressable([Text("Plain")], @Set($x, 1), false, 4), Pressable([Row([Text("Done", "sm", null, null, false, true)])], @Set($x, 1), true, 4)], 2)
            """, height: 260, colorSpace: space, reduceMotion: true, hover: false)
            defer { mounted.window.closeForTest() }
            let capture = try MountedViewPixels(capturing: mounted.host, for: "pressable tiles", in: space)
            let ink = IntelligentTheme.light.ink.sRGB
            func badgeCentre(_ index: Int) throws -> NSColor {
                let rect = try mounted.rect("/children/\(index)")
                let inset = PressableLook.badgeInset + PressableLook.badge / 2
                // Beside the tick, inside the badge's circle.
                return try capture.pixel(at: CGPoint(x: rect.maxX - inset - 5, y: rect.minY + inset + 4))
            }
            #expect(near(try badgeCentre(0), ink))
            #expect(try badgeCentre(1).alphaComponent < 0.01)
            #expect(try badgeCentre(2).alphaComponent < 0.01)
            // The selected tile keeps a 6% ink wash; the plain tile and the
            // ticked checklist line keep none.
            func middle(_ index: Int) throws -> NSColor {
                let rect = try mounted.rect("/children/\(index)")
                return try capture.pixel(at: CGPoint(x: rect.midX + 40, y: rect.maxY - 3))
            }
            #expect(abs(try middle(0).alphaComponent - 0.06) < 0.02)
            #expect(try middle(1).alphaComponent < 0.01)
            #expect(try middle(2).alphaComponent < 0.01)
        }

        @Test func controlsReadTheirNamesAloud() async throws {
            let (mounted, _) = try await mount(#"root = Col([Button("Save", null, null, null, null, "check"), IconButton("plus", null, "Add one"), IconButton("minus"), Pressable([Text("Tile **one**")], null, true)], 2)"#)
            defer { mounted.window.closeForTest() }
            let labels = mounted.buttonLabels
            #expect(labels.contains("Save"))
            #expect(labels.contains("Add one"))
            #expect(labels.contains("minus"))
            #expect(labels.contains("Tile one"))
        }

        @Test func aStruckTextInsideATileTurnsMuted() async throws {
            let picture = try await LayoutPicture(
                #"root = Col([Pressable([Row([Text("Done", null, null, null, false, true)])], null, true), Text("Done", null, null, null, false, true), Pressable([Row([Text("Done", null, null, null, false, false)])], null, true)], 0)"#,
                width: 240, height: 120)
            // The darkest glyph pixel, composited over white.
            func darkest(_ path: String) throws -> CGFloat {
                let rect = try picture.rect(path).integral
                var least: CGFloat = 1
                for y in Int(rect.minY)..<Int(rect.maxY) {
                    for x in Int(rect.minX)..<Int(rect.maxX) {
                        let pixel = try picture.pixel(x, y)
                        least = min(least, pixel.redComponent * pixel.alphaComponent + 1 - pixel.alphaComponent)
                    }
                }
                return least
            }
            let struckInTile = try darkest("/children/0/children/0/children/0")
            let struckOutside = try darkest("/children/1")
            let plainInTile = try darkest("/children/2/children/0/children/0")
            #expect(struckInTile > struckOutside + 0.15)
            #expect(struckInTile > plainInTile + 0.15)
        }

        @Test func looksFollowUpstreamsValues() {
            let theme = IntelligentTheme.light
            #expect(ButtonLook(size: .sm).fontSize == 13)
            #expect(ButtonLook().fontSize == 14)
            #expect(ButtonLook(size: .lg).fontSize == 15)
            #expect([ButtonLook.Size.sm, .md, .lg].map { ButtonLook(size: $0).horizontalPadding } == [12, 16, 20])
            #expect(ButtonLook(variant: .ghost, size: .lg).horizontalPadding == 10)
            #expect(ButtonLook(size: .sm).iconSide == 14)
            #expect(ButtonLook(size: .lg).iconSide == 16)
            #expect(ButtonLook().label(theme) == theme.onInk)
            #expect(ButtonLook(tone: .danger).label(theme) == theme.canvas)
            #expect(ButtonLook(variant: .outline, tone: .success).label(theme) == theme.success)
            #expect(ButtonLook(variant: .ghost).label(theme) == theme.ink)
            #expect(ButtonLook().fill(theme, hovered: true, pressed: false) == theme.inkHover)
            #expect(ButtonLook(tone: .danger).fill(theme, hovered: true, pressed: false) == theme.danger)
            #expect(ButtonLook(tone: .danger).brightens(hovered: true))
            #expect(!ButtonLook().brightens(hovered: true))
            #expect(ButtonLook(variant: .outline).fill(theme, hovered: false, pressed: false) == theme.canvas)
            #expect(ButtonLook(variant: .outline).fill(theme, hovered: true, pressed: false) == theme.hover)
            #expect(ButtonLook(variant: .outline).fill(theme, hovered: true, pressed: true) == theme.pressed)
            #expect(ButtonLook(variant: .soft).fill(theme, hovered: false, pressed: false) == theme.surface)
            #expect(ButtonLook(variant: .soft).fill(theme, hovered: true, pressed: false) == theme.pressed)
            #expect(ButtonLook(variant: .ghost).fill(theme, hovered: false, pressed: false) == nil)
            #expect(ButtonLook(variant: .ghost).fill(theme, hovered: true, pressed: false) == theme.hover)
            #expect(ButtonLook(variant: .outline).border(theme) == theme.border)
            #expect([ButtonLook.Variant.solid, .soft, .ghost].allSatisfy { ButtonLook(variant: $0).border(theme) == nil })

            #expect(IconButtonLook().glyph(theme) == theme.ink)
            #expect(IconButtonLook(variant: .ghost).glyph(theme) == theme.muted)
            #expect(IconButtonLook(variant: .solid).glyph(theme) == theme.onInk)
            #expect(IconButtonLook(variant: .solid).fill(theme, hovered: false, pressed: false) == theme.ink)
            // Disabled: no fade (react-components iconButton.styles.ts, defaultTheme.ts).
            #expect(IconButtonLook().glyph(theme, enabled: false) == theme.ink.mixedWithTransparent(0.20))
            #expect(IconButtonLook(variant: .ghost).glyph(theme, enabled: false) == theme.ink.mixedWithTransparent(0.20))
            #expect(IconButtonLook(variant: .solid).glyph(theme, enabled: false) == theme.onInk)
            #expect(IconButtonLook().border(theme, enabled: false) == theme.border)
            #expect(IconButtonLook(variant: .ghost).border(theme) == nil)
            #expect(IconButtonLook(variant: .ghost).border(theme, enabled: false) == theme.ink.mixedWithTransparent(0.06))
            #expect(IconButtonLook(variant: .solid).border(theme, enabled: false) == theme.ink)

            let tile = PressableLook(selected: false, checklist: false)
            #expect(tile.wash(hovered: false, pressed: false, enabled: true) == 0)
            #expect(tile.wash(hovered: true, pressed: false, enabled: true) == 0.05)
            #expect(tile.wash(hovered: true, pressed: true, enabled: true) == 0.08)
            #expect(tile.wash(hovered: true, pressed: true, enabled: false) == 0)
            #expect(tile.scale(hovered: true, pressed: false, enabled: true, reducesMotion: false) == 1.01)
            #expect(tile.scale(hovered: true, pressed: true, enabled: true, reducesMotion: false) == 0.98)
            #expect(tile.scale(hovered: true, pressed: true, enabled: true, reducesMotion: true) == 1)
            #expect(tile.scale(hovered: true, pressed: true, enabled: false, reducesMotion: false) == 1)
            let selected = PressableLook(selected: true, checklist: false)
            #expect(selected.wash(hovered: false, pressed: false, enabled: true) == 0.06)
            #expect(selected.wash(hovered: true, pressed: false, enabled: true) == 0.05)
            #expect(selected.ring && selected.showsBadge)
            let line = PressableLook(selected: true, checklist: true)
            #expect(line.wash(hovered: true, pressed: true, enabled: true) == 0)
            #expect(!line.ring && !line.showsBadge)
            #expect(line.scale(hovered: true, pressed: true, enabled: true, reducesMotion: false) == 1)
            #expect(PressableLook(selected: false, checklist: true).wash(hovered: true, pressed: false, enabled: true) == 0.05)
        }
    }
}
