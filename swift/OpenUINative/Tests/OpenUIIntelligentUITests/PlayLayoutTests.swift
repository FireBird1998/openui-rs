// Flashcard, Celebration and Timer laid out and painted without a window.
@testable import OpenUIIntelligentUI
import OpenUINative
import SwiftUI
import SwiftTestSupport
import Testing

@Suite(NativeTestWatchdog()) @MainActor struct PlayLayoutTests {
    @Test func celebrationTakesNoSpaceInItsColumn() async throws {
        let with = try await LayoutPicture(#"root = Col([Text("A"), Celebration(false), Text("B")], 4)"#)
        let without = try await LayoutPicture(#"root = Col([Text("A"), Text("B")], 4)"#)
        #expect(try with.rect("/children/2").minY == without.rect("/children/1").minY)
        #expect(try with.rect("/children/1").size == .zero)
        // Flow spacing (no gap) follows the component before it, as CSS's
        // sibling selectors skip what renders nothing.
        let flow = try await LayoutPicture(#"root = Col([Title("T"), Celebration(false), Text("B")])"#)
        let plain = try await LayoutPicture(#"root = Col([Title("T"), Text("B")])"#)
        #expect(try flow.rect("/children/2").minY == plain.rect("/children/1").minY)
        let row = try await LayoutPicture(#"root = Row([Text("A"), Celebration(false), Text("B")], 4)"#)
        let pair = try await LayoutPicture(#"root = Row([Text("A"), Text("B")], 4)"#)
        #expect(try row.rect("/children/2").minX == pair.rect("/children/1").minX)
        for container in [#"Box([Text("A"), Celebration(false), Text("B")], "col", 4)"#,
                          #"Card([Text("A"), Celebration(false), Text("B")], "outline", 4)"#] {
            let box = try await LayoutPicture("root = Col([\(container)], 0)")
            let plain = try await LayoutPicture("root = Col([\(container.replacingOccurrences(of: "Celebration(false), ", with: ""))], 0)")
            #expect(try box.rect("/children/0/children/2") == plain.rect("/children/0/children/1"), "\(container)")
            #expect(try box.rect("/children/0") == plain.rect("/children/0"), "\(container)")
        }
    }

    /// Upstream's Card subtitle is `title:first-child + caption/text`, and a
    /// Celebration is absent from the DOM there, wherever it sits.
    @Test func aCelebrationInACardLeavesItsTitleAndSubtitleAlone() async throws {
        let plain = try await LayoutPicture(#"root = Col([Card([Title("Quiz", "sm"), Caption("Five questions")])], 0)"#)
        let plainText = try await LayoutPicture(#"root = Col([Card([Title("Quiz", "sm"), Text("Five questions")])], 0)"#)
        let before = try await LayoutPicture(#"root = Col([Card([Celebration(false), Title("Quiz", "sm"), Caption("Five questions")])], 0)"#)
        let between = try await LayoutPicture(#"root = Col([Card([Title("Quiz", "sm"), Celebration(false), Text("Five questions")])], 0)"#)
        let card = "/children/0/children/"
        #expect(try before.rect(card + "1") == plain.rect(card + "0"))
        #expect(try before.rect(card + "2") == plain.rect(card + "1"))
        #expect(try between.rect(card + "0") == plainText.rect(card + "0"))
        #expect(try between.rect(card + "2") == plainText.rect(card + "1"))
        // A Caption subtitle takes 13/18; a Text subtitle keeps card body
        // size (15/22), as upstream's higher-specificity cardSizedType wins.
        let caption = try plain.rect(card + "1").height, text = try plainText.rect(card + "1").height
        #expect(caption == 18, "Caption subtitle \(caption)")
        #expect(text == 22, "Text subtitle \(text)")
    }

    /// Upstream's photo box is a Box whose photo is its only child; a
    /// Celebration beside it is absent from the DOM.
    @Test func aCelebrationBesideABoxedPhotoKeepsTheMediaRow() async throws {
        let with = try await LayoutPicture(#"""
        root = Row([Box([Image("http://127.0.0.1:1/p.png", "A photo"), Celebration(false)]), Text("Beside")])
        """#, width: 400)
        let without = try await LayoutPicture(#"""
        root = Row([Box([Image("http://127.0.0.1:1/p.png", "A photo")]), Text("Beside")])
        """#, width: 400)
        #expect(try with.rect("/children/0") == without.rect("/children/0"))
        #expect(try with.rect("/children/0/children/0") == without.rect("/children/0/children/0"))
        #expect(try with.rect("/children/1") == without.rect("/children/1"))
    }

    @Test func flashcardFillsItsWidthIsAtLeast168HighAndPaintsOnlyItsFront() async throws {
        let picture = try await LayoutPicture(#"root = Col([Flashcard("Bonjour", "Hello")], 0)"#, height: 200)
        #expect(picture.fallback.isEmpty)
        #expect(try picture.rect("/children/0") == CGRect(x: 0, y: 0, width: 240, height: 168))
        // Inside the face's padding: the front's opaque canvas, with the
        // back's translucent surface fill not drawn over it.
        let theme = IntelligentTheme.light
        let face = try picture.pixel(10, 84)
        #expect(try face == LayoutPicture.swatch(theme.canvas.color))
        #expect(face.alphaComponent == 1)
    }

    @Test func flashcardTakesTheSizeOfItsLargerFace() async throws {
        let picture = try await LayoutPicture("""
        root = Col([Flashcard([Text("Question")], [Text("One"), Text("Two"), Text("Three"), Text("Four"), Text("Five"), Text("Six"), Text("Seven")])], 0)
        """, height: 400)
        let card = try picture.rect("/children/0")
        #expect(card.height > 168, "Card height \(card.height)")
        // The front's one line sits in the middle of the taller card, as a
        // centred face does: its 20-point top and 30-point bottom padding.
        let question = try picture.rect("/children/0/front/0")
        #expect(abs(question.midY - (card.minY + 20 + (card.height - 50) / 2)) < 1, "\(question) in \(card)")
        #expect(abs(question.midX - card.midX) < 1)
    }

    @Test func timerFillsItsWidthAndWrapsItsButtonsWhenNarrow() async throws {
        let wide = try await LayoutPicture(#"""
        $left = 90
        root = Col([Timer($left, "Tea")], 0)
        """#, width: 320)
        #expect(wide.fallback.isEmpty)
        let timer = try wide.rect("/children/0")
        #expect(timer.width == 320)
        let narrow = try await LayoutPicture(#"""
        $left = 90
        root = Col([Timer($left, "Tea")], 0)
        """#, width: 150)
        #expect(try narrow.rect("/children/0").height > timer.height)
    }
}
