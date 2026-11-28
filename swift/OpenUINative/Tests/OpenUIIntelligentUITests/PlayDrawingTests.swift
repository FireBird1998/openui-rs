// Flashcard, Celebration and Timer mounted in a window, clicked through
// AppKit as in OpenUINative's ClickTests. Time moves on a ManualClock.
import AppKit
@testable import OpenUIIntelligentUI
import OpenUINative
import SwiftUI
import SwiftTestSupport
import Testing

extension CollectionDrawingTests {
    @Suite(NativeTestWatchdog()) @MainActor struct PlayDrawingTests {
        /// One accessibility node as AppKit reports it. Read through key-value
        /// coding: SwiftUI's nodes don't all bridge to NSAccessibilityProtocol,
        /// and a dynamic `AnyObject` lookup can hand back an NSNumber.
        private struct Control {
            let node: NSObject
            let role: String
            let subrole: String?
            let label: String
            /// AXValue: a toggle's 0 or 1; a button has none.
            let value: String?
            let enabled: Bool
        }

        /// The nodes with `role`, in document order. Each must report its
        /// label and enabled state; a missing one fails the test.
        private func controls(_ role: NSAccessibility.Role, in mounted: CollectionWindow) throws -> [Control] {
            NativeTestWatchdog.beginWaiting("AppKit to read the PlayDrawingTests accessibility tree")
            defer { NativeTestWatchdog.finishedWaiting() }
            var found: [Control] = []
            var pending: [AnyObject] = [mounted.host]
            while let node = pending.popLast() {
                if let object = node as? NSObject {
                    func read(_ key: String) -> Any? {
                        object.responds(to: NSSelectorFromString(key)) ? object.value(forKey: key) : nil
                    }
                    if read("accessibilityRole") as? String == role.rawValue {
                        let label = try #require(read("accessibilityLabel") as? String, "A \(role.rawValue) with no label")
                        let enabled = try #require(read("isAccessibilityEnabled") as? NSNumber,
                                                   "\(role.rawValue) \(label) reports no enabled state")
                        found.append(Control(node: object, role: role.rawValue, subrole: read("accessibilitySubrole") as? String,
                                             label: label, value: read("accessibilityValue").map { String(describing: $0) },
                                             enabled: enabled.boolValue))
                    }
                }
                pending.append(contentsOf: (node.accessibilityChildren?() ?? []).reversed().map { $0 as AnyObject })
            }
            return found
        }

        private func buttons(in mounted: CollectionWindow) throws -> [Control] { try controls(.button, in: mounted) }

        private func button(in mounted: CollectionWindow, labeled label: String) throws -> Control {
            let all = try buttons(in: mounted)
            return try #require(all.first { $0.label == label }, "No button \(label) in \(all.map(\.label))")
        }

        /// Upstream's Flashcard is a `<button aria-pressed>`, a toggle button:
        /// AppKit reports it as a checkbox with the AXToggle subrole whose
        /// value is 0 or 1, as browsers on macOS report aria-pressed. Every
        /// card must report that subrole and a value.
        private func cards(in mounted: CollectionWindow) throws -> [Control] {
            let cards = try controls(.checkBox, in: mounted)
            for card in cards {
                #expect(card.subrole == NSAccessibility.Subrole.toggle.rawValue, "Card \(card.label) subrole \(String(describing: card.subrole))")
                _ = try #require(card.value, "Card \(card.label) reports no value")
            }
            return cards
        }

        private func card(in mounted: CollectionWindow, containing text: String) throws -> Control {
            let all = try cards(in: mounted)
            return try #require(all.first { $0.label.contains(text) }, "No card with \(text) in \(all.map(\.label))")
        }

        private func click(_ control: Control, in mounted: CollectionWindow) async throws {
            let screen = try #require((control.node.value(forKey: "accessibilityFrame") as? NSValue)?.rectValue)
            let rect = mounted.host.convert(mounted.window.convertFromScreen(screen), from: nil)
            try await mounted.click(CGPoint(x: rect.midX, y: rect.midY))
        }

        private func install(in mounted: CollectionWindow, timer: ManualClock? = nil, celebration: ManualClock? = nil) async {
            var root = mounted.host.rootView
            if let timer { root = AnyView(root.environment(\.timerClock, timer)) }
            if let celebration { root = AnyView(root.environment(\.celebrationClock, celebration)) }
            mounted.host.rootView = root
            await mounted.settle()
        }

        // MARK: Flashcard

        @Test(.requiresDisplay)
        func flashcardFlipsBetweenItsFacesWhenClicked() async throws {
            let mounted = try await CollectionWindow(#"root = Col([Flashcard("**Bonjour**", "Hello")], 0)"#,
                                                    mode: .light, reduceMotion: true)
            defer { mounted.window.closeForTest() }
            let card = try mounted.rect("/children/0")
            #expect(card.height == 168, "Flashcard height \(card.height)")
            #expect(card.width == 320)
            // One control, named by the shown face and its hint, not pressed.
            let front = try cards(in: mounted)
            #expect(front.count == 1)
            #expect(front.first?.label == "Bonjour, Tap to flip", "\(front.map(\.label))")
            #expect(front.first?.value == "0")
            #expect(front.first?.enabled == true)

            try await mounted.click(CGPoint(x: card.midX, y: card.midY))
            let back = try cards(in: mounted)
            #expect(back.map(\.label) == ["Hello"])
            #expect(back.first?.value == "1")
            #expect(try mounted.rect("/children/0") == card)

            try await click(try self.card(in: mounted, containing: "Hello"), in: mounted)
            let again = try cards(in: mounted)
            #expect(again.map(\.label) == ["Bonjour, Tap to flip"])
            #expect(again.first?.value == "0")
        }

        @Test(.requiresDisplay)
        func flashcardHintDefaultsToTapToFlip() async throws {
            let mounted = try await CollectionWindow(#"root = Col([Flashcard("Gato", "Cat", "Say it aloud"), Flashcard("Perro", "Dog", "")], 0)"#,
                                                    mode: .light, reduceMotion: true)
            defer { mounted.window.closeForTest() }
            #expect(try cards(in: mounted).map(\.label) == ["Gato, Say it aloud", "Perro, Tap to flip"])
        }

        @Test(.requiresDisplay)
        func flashcardFacesOfComponentsShareTheLargerSizeAndFlipOnAClickOnTheirText() async throws {
            let mounted = try await CollectionWindow("""
            root = Col([Flashcard([Text("Question")], [Text("One"), Text("Two"), Text("Three"), Text("Four"), Text("Five"), Text("Six")])], 0)
            """, height: 400, mode: .light, reduceMotion: true)
            defer { mounted.window.closeForTest() }
            let card = try mounted.rect("/children/0")
            #expect(card.height > 168, "The back's six lines make the card taller: \(card.height)")
            let question = try mounted.rect("/children/0/front/0")
            let front = try cards(in: mounted).map(\.label)
            #expect(front.count == 1 && front[0].contains("Question") && !front[0].contains("Six"), "\(front)")

            try await mounted.click(CGPoint(x: question.midX, y: question.midY))
            let back = try cards(in: mounted)
            #expect(back.count == 1 && back[0].label.contains("Six") && !back[0].label.contains("Question"),
                    "\(back.map(\.label))")
            #expect(back.first?.value == "1")
            #expect(try mounted.rect("/children/0") == card)
        }

        @Test(.requiresDisplay)
        func flashcardOverflowCannotBeClickedOutsideTheCard() async throws {
            var presentations = 0
            let mounted = try await CollectionWindow("""
            root = Col([Box([Flashcard([wide], "Back")], null, null, null, null, null, null, 140)], 0, "start")
            wide = Box([Popover("Term", [Caption("Meaning")])], null, 0, null, "red", null, null, 300, 40)
            """, width: 320, mode: .light, reduceMotion: true, component: { element, _ in
                guard element.typeName == "Caption" else { return nil }
                return AnyView(Text("Meaning").onAppear { presentations += 1 })
            })
            defer { mounted.window.closeForTest() }
            let card = try mounted.rect("/children/0/children/0")
            #expect(card.width == 140)
            let overflow = try mounted.rect("/children/0/children/0/front/0")
            #expect(overflow.maxX > card.maxX + 50, "The wide Box overflows the card: \(overflow) in \(card)")
            // Past the card's right edge, on the overflowing Box and its trigger row.
            try await mounted.click(CGPoint(x: card.maxX + 30, y: overflow.midY))
            #expect(presentations == 0)
            #expect(try cards(in: mounted).map(\.value) == ["0"])
            let unflipped = try cards(in: mounted)
            #expect(!unflipped.contains { $0.label.contains("Back") }, "\(unflipped.map(\.label))")
            // Inside the card, below the Box: the card flips.
            try await mounted.click(CGPoint(x: card.midX, y: card.maxY - 12))
            #expect(try cards(in: mounted).map(\.label) == ["Back"])
            #expect(try cards(in: mounted).map(\.value) == ["1"])
        }

        // MARK: Celebration

        private static let quiz = """
        $score = 0
        root = Col([Text("Quiz"), Celebration($score == 5)], 4)
        """

        private func panels(_ mounted: CollectionWindow) -> [NSPanel] {
            (mounted.window.childWindows ?? []).compactMap { $0 as? NSPanel }
        }

        /// A click on the window's empty lower half, through the application
        /// as the person's click would come.
        private func act(in mounted: CollectionWindow) async throws {
            try await mounted.click(CGPoint(x: 300, y: 180), throughApplication: true)
        }

        @Test(.requiresDisplay)
        func celebrationBurstsSeventyPiecesOverTheWindowWhenItsConditionTurnsTrue() async throws {
            let clock = ManualClock()
            let mounted = try await CollectionWindow(Self.quiz, mode: .light, reduceMotion: false)
            defer { mounted.window.closeForTest() }
            await install(in: mounted, celebration: clock)
            #expect(panels(mounted).isEmpty)
            try await act(in: mounted)
            try mounted.live.set("$score", to: .number(5))
            #expect(try await mounted.waitForLayout("the confetti to show", for: .seconds(2)) { !panels(mounted).isEmpty },
                    "Gave up waiting for the confetti to show")
            let panel = try #require(panels(mounted).first)
            #expect(panels(mounted).count == 1)
            #expect(panel.ignoresMouseEvents)
            #expect(!panel.isOpaque)
            let content = try #require(mounted.window.contentView)
            #expect(panel.frame == mounted.window.convertToScreen(content.convert(content.bounds, to: nil)))
            let host = try #require(panel.contentView as? NSHostingView<ConfettiView>)
            #expect(host.rootView.pieces.count == 70)
            let theme = IntelligentTheme.light
            #expect(host.rootView.colors == [theme.chart1, theme.chart2, theme.chart3, theme.chart4, theme.chart5, theme.chart6].map(\.color))

            // Removed after 2.2 seconds.
            #expect(try await mounted.waitForLayout("the burst to sleep", for: .seconds(2)) { clock.deadlines == [2200] },
                    "Gave up waiting for the burst to sleep")
            clock.advance(to: 2100)
            await mounted.settle()
            #expect(panels(mounted).count == 1)
            clock.advance(to: 2200)
            #expect(try await mounted.waitForLayout("the confetti to go", for: .seconds(2)) { panels(mounted).isEmpty },
                    "Gave up waiting for the confetti to go")
            #expect(panels(mounted).isEmpty)
        }

        @Test(.requiresDisplay)
        func withReducedMotionTheCelebrationDoesNotAnimate() async throws {
            let clock = ManualClock()
            let mounted = try await CollectionWindow(Self.quiz, mode: .light, reduceMotion: true)
            defer { mounted.window.closeForTest() }
            await install(in: mounted, celebration: clock)
            try await act(in: mounted)
            try mounted.live.set("$score", to: .number(5))
            // The burst happens (its 2.2 s lifetime starts) but nothing is shown.
            #expect(try await mounted.waitForLayout("the burst to sleep", for: .seconds(2)) { clock.deadlines == [2200] },
                    "Gave up waiting for the burst to sleep")
            #expect(panels(mounted).isEmpty)
            clock.advance(to: 2200)
            await mounted.settle()
            #expect(panels(mounted).isEmpty)
        }

        @Test(.requiresDisplay)
        func celebrationNeedsAnActionAChangeToTrueAndASettledAnswer() async throws {
            let clock = ManualClock()
            let mounted = try await CollectionWindow(Self.quiz, mode: .light, reduceMotion: false)
            defer { mounted.window.closeForTest() }
            await install(in: mounted, celebration: clock)
            // No press since it appeared: a restored answer does not replay it.
            try mounted.live.set("$score", to: .number(5))
            await mounted.settle()
            #expect(panels(mounted).isEmpty)
            try mounted.live.set("$score", to: .number(0))
            await mounted.settle()
            // While streaming the change is ignored, then shows once it settles.
            try await act(in: mounted)
            mounted.live.isStreaming = true
            await mounted.settle()
            try mounted.live.set("$score", to: .number(5))
            await mounted.settle()
            #expect(panels(mounted).isEmpty)
            mounted.live.isStreaming = false
            #expect(try await mounted.waitForLayout("the confetti to show once settled", for: .seconds(2)) { !panels(mounted).isEmpty },
                    "Gave up waiting for the confetti to show once settled")
            #expect(panels(mounted).count == 1)
        }

        @Test(.requiresDisplay)
        func celebrationAlreadyTrueWhenItAppearsDoesNotBurst() async throws {
            let mounted = try await CollectionWindow("root = Col([Celebration(true)])", mode: .light, reduceMotion: false)
            defer { mounted.window.closeForTest() }
            try await act(in: mounted)
            await mounted.settle()
            #expect(panels(mounted).isEmpty)
        }

        // MARK: Timer

        @Test(.requiresDisplay)
        func timerDrawsItsLabelTimeAndButtonsAndCountsDownWhenStarted() async throws {
            let clock = ManualClock()
            let mounted = try await CollectionWindow("""
            $left = 65
            root = Col([Timer($left, "Tea")], 0)
            """, mode: .light)
            defer { mounted.window.closeForTest() }
            await install(in: mounted, timer: clock)
            func states() throws -> [String] { try buttons(in: mounted).map { "\($0.label) \($0.enabled ? "on" : "off")" } }
            #expect(try states() == ["Start on", "Reset off"])
            let timer = try mounted.rect("/children/0")
            #expect(timer.width == 320)

            try await click(try button(in: mounted, labeled: "Start"), in: mounted)
            #expect(try states() == ["Pause on", "Reset on"])
            #expect(try await mounted.waitForLayout("the countdown to sleep", for: .seconds(2)) { clock.deadlines == [1000] },
                    "Gave up waiting for the countdown to sleep")
            clock.advance(to: 1000)
            #expect(try await mounted.waitForLayout("the first tick", for: .seconds(2)) { mounted.live.value(of: "$left") == .number(64) },
                    "Gave up waiting for the first tick")
            #expect(mounted.live.value(of: "$left") == .number(64))

            try await click(try button(in: mounted, labeled: "Pause"), in: mounted)
            #expect(try states() == ["Resume on", "Reset on"])
            try await click(try button(in: mounted, labeled: "Reset"), in: mounted)
            #expect(mounted.live.value(of: "$left") == .number(65))
            #expect(try states() == ["Start on", "Reset off"])
        }

        @Test(.requiresDisplay)
        func timerStartIsDisabledAtZeroAndWhileStreaming() async throws {
            let mounted = try await CollectionWindow("""
            $left = 0
            $more = 30
            root = Col([Timer($left), Timer($more)], 0)
            """, mode: .light)
            defer { mounted.window.closeForTest() }
            let starts = try buttons(in: mounted).filter { $0.label == "Start" }
            #expect(starts.map(\.enabled) == [false, true])
            // A click on the disabled Start changes nothing.
            try await click(starts[0], in: mounted)
            #expect(try buttons(in: mounted).map(\.label) == ["Start", "Reset", "Start", "Reset"])
            try await click(starts[1], in: mounted)
            #expect(try buttons(in: mounted).map(\.label) == ["Start", "Reset", "Pause", "Reset"])
            mounted.live.isStreaming = true
            await mounted.settle()
            #expect(try buttons(in: mounted).map(\.enabled) == [false, false, false, false])
        }
    }
}
