// Upstream's attribute checks for Svg and its shapes (lib/Svg/helpers.ts,
// Path.tsx, G.tsx, components/Svg/Svg.tsx), then what a browser reads from
// what they pass. No drawing: these need no screen.
import CoreGraphics
@testable import OpenUIIntelligentUI
import OpenUINative
import SwiftTestSupport
import Testing

private func string(_ text: String) -> PropValue { .scalar(.string(text)) }

@Suite(NativeTestWatchdog()) @MainActor struct SvgAttributeTests {
    // MARK: Path data

    @Test(arguments: [
        "", "   ", "M0 0", "M 10 10 L 20 20", "M10,10l5,5h3v-2z", "M0 0 C 1 2 3 4 5 6 S 7 8 9 10",
        "M0 0 Q 1 2 3 4 T 5 6", "M2 2 A 18 18 0 0 1 24 24", "M 0 0 A 1 1 0 01 240 98", "M1e2 2E-1 l.5.5",
        "M0 0 L 1 1 Z", "z", "M 0 0 L 10 10 L 20 0 Z M 5 5 L 6 6", "M+1-2", "M 1. 2.5",
    ])
    func pathDataUpstreamAcceptsIsKept(_ d: String) {
        #expect(SvgAttributes.pathData(string(d)) == d)
    }

    @Test(arguments: [
        // Not path data at all.
        "M 0 0 X 5 5", "M0 0 L 1 1;", "url(#a)", "M 0 0 L 1 1 <script>",
        // The last command cut off mid-stream.
        "M", "M 10", "M 10 10 L 20", "M2 2 A 18 18 0 0 1 24", "M 0 0 C 1 2 3 4 5", "M 0 0 Z 1",
        "M 0 0 L 1 1.", "M 0 0 L 1 1e", "M 0 0 L 1 -", "M 0 0 L 1 +", "M 0 0 A 1 1 0 2 1 4 4",
        "M 0 0 L ..", "M 0 0 L 1 1 L", "M 1. 2.",
    ])
    func pathDataUpstreamRejectsIsDropped(_ d: String) {
        #expect(SvgAttributes.pathData(string(d)) == nil)
    }

    @Test func pathDataAtOrOverTheLengthCapIsDropped() {
        let underCap = "M0 0" + String(repeating: " ", count: SvgAttributes.textLimit - 5)
        #expect(SvgAttributes.pathData(string(underCap)) == underCap)
        #expect(SvgAttributes.pathData(string(underCap + " ")) == nil)
        #expect(SvgAttributes.pathData(.scalar(.number(5))) == nil)
        #expect(SvgAttributes.pathData(nil) == nil)
    }

    @Test func acceptedPathDataDrawsUpToItsFirstError() {
        // A browser draws the segments before an error: here a stray number after Z.
        let path = LucidePath.readUpToError("M 0 0 L 10 0 L 10 10 Z 4 L 50 50")
        #expect(path.boundingBoxOfPath == CGRect(x: 0, y: 0, width: 10, height: 10))
        // Exponents and signs without separators are numbers.
        #expect(LucidePath.readUpToError("M1e1 0L2e1-1e1").boundingBoxOfPath == CGRect(x: 10, y: -10, width: 10, height: 10))
        // Arc flags may touch the next number.
        #expect(!LucidePath.readUpToError("M 0 0 A 10 10 0 0110 10").isEmpty)
        // Data that does not start with a moveto draws nothing.
        #expect(LucidePath.readUpToError("L 10 10 L 20 20").isEmpty)
        #expect(LucidePath.readUpToError("").isEmpty)
        // Only SVG's ASCII spaces separate numbers; a no-break space is an error.
        #expect(LucidePath.readUpToError("M 0 0 L\u{A0}9 9").boundingBoxOfPath.size == .zero)
    }

    // MARK: Points

    @Test func pointsUpstreamAcceptsReadAsPairsUpToTheFirstError() throws {
        #expect(SvgPicture.points(try #require(SvgAttributes.points(string("0,0 10,5 20,0"))))
            == [CGPoint(x: 0, y: 0), CGPoint(x: 10, y: 5), CGPoint(x: 20, y: 0)])
        // An odd last coordinate is dropped.
        #expect(SvgPicture.points("1 2 3") == [CGPoint(x: 1, y: 2)])
        #expect(SvgPicture.points("1e1,-2 .5.5") == [CGPoint(x: 10, y: -2), CGPoint(x: 0.5, y: 0.5)])
        // A token that is not a number ends the list.
        #expect(SvgPicture.points("1 2 3 4 - 5 6") == [CGPoint(x: 1, y: 2), CGPoint(x: 3, y: 4)])
        #expect(SvgPicture.points("").isEmpty)
    }

    @Test(arguments: ["0,0 a,b", "M 0 0", "1;2", "url(x)", "1 2\u{0}"])
    func pointsUpstreamRejectsAreDropped(_ text: String) {
        #expect(SvgAttributes.points(string(text)) == nil)
    }

    // MARK: Numbers and opacity

    @Test func numbersMustBeFiniteAndOpacityIsClamped() {
        #expect(SvgAttributes.number(.scalar(.number(3.5))) == 3.5)
        #expect(SvgAttributes.number(.scalar(.number(.infinity))) == nil)
        #expect(SvgAttributes.number(.scalar(.number(.nan))) == nil)
        #expect(SvgAttributes.number(.scalar(.string("3"))) == nil)
        #expect(SvgAttributes.number(.scalar(.null)) == nil)
        #expect(SvgAttributes.opacity(.scalar(.number(2))) == 1)
        #expect(SvgAttributes.opacity(.scalar(.number(-1))) == 0)
        #expect(SvgAttributes.opacity(.scalar(.number(0.25))) == 0.25)
        #expect(SvgAttributes.opacity(.scalar(.number(.nan))) == nil)
    }

    // MARK: Transforms

    @Test func transformsUpstreamAcceptsComposeLikeSVG() throws {
        func point(_ transform: String, _ p: CGPoint) throws -> CGPoint {
            p.applying(try #require(SvgAttributes.transform(string(transform)), "\(transform) was dropped"))
        }
        func near(_ a: CGPoint, _ b: CGPoint) -> Bool { abs(a.x - b.x) < 1e-9 && abs(a.y - b.y) < 1e-9 }
        #expect(try point("translate(10)", .zero) == CGPoint(x: 10, y: 0))
        #expect(try point("translate(10 5)", .zero) == CGPoint(x: 10, y: 5))
        #expect(try point(" translate( 10 , 5 ) ", .zero) == CGPoint(x: 10, y: 5))
        #expect(try point("scale(2)", CGPoint(x: 1, y: 1)) == CGPoint(x: 2, y: 2))
        #expect(try point("scale(2,3)", CGPoint(x: 1, y: 1)) == CGPoint(x: 2, y: 3))
        #expect(try near(point("rotate(90)", CGPoint(x: 1, y: 0)), CGPoint(x: 0, y: 1)))
        #expect(try near(point("rotate(90 50 50)", CGPoint(x: 60, y: 50)), CGPoint(x: 50, y: 60)))
        #expect(try near(point("skewX(45)", CGPoint(x: 0, y: 1)), CGPoint(x: 1, y: 1)))
        #expect(try near(point("skewY(45)", CGPoint(x: 1, y: 0)), CGPoint(x: 1, y: 1)))
        #expect(try point("matrix(1 0 0 1 7 8)", .zero) == CGPoint(x: 7, y: 8))
        // The rightmost function applies first, as SVG composes a list.
        #expect(try point("translate(10 0) scale(2)", CGPoint(x: 1, y: 0)) == CGPoint(x: 12, y: 0))
        #expect(try point("scale(2)translate(10 0)", CGPoint(x: 1, y: 0)) == CGPoint(x: 22, y: 0))
        #expect(try point("translate(1e1 -.5)", .zero) == CGPoint(x: 10, y: -0.5))
    }

    @Test(arguments: [
        // Wrong argument counts: state not set yet, as upstream's comment has it.
        "rotate( 90 80)", "translate()", "translate(1 2 3)", "scale(1 2 3)", "skewX(1 2)", "matrix(1 2 3 4 5)",
        // Functions upstream does not allow, or letter case it does not match.
        "perspective(5)", "Rotate(30)", "translate3d(1 2 3)",
        // Anything else in the value.
        "rotate(30);", "rotate(30), scale(2)", "rotate (30)", "rotate(30) x", "url(#a)", "", "   ",
        // Arguments that are not finite numbers to upstream, or not numbers to a browser.
        "rotate(Infinity)", "rotate(NaN)", "rotate(1e400)", "translate(0x10)", "rotate(30,)", "translate(1,,2)",
        "rotate(\u{A0}30)", "rotate(calc(30))",
        // Upstream splits arguments on spaces and commas only, so these are NaN to its Number().
        "translate(10-5)", "translate(1.5.5)", "translate(1 2-3)", "scale(.5.5)",
        // A composed matrix that overflows is not finite.
        "scale(1e300) scale(1e300)",
    ])
    func transformsUpstreamOrABrowserRejectsAreDropped(_ transform: String) {
        #expect(SvgAttributes.transform(string(transform)) == nil)
    }

    @Test func transformsOverTheLengthCapAreDropped() {
        let atCap = "translate(1)" + String(repeating: " ", count: SvgAttributes.transformLimit - 12)
        #expect(SvgAttributes.transform(string(atCap)) != nil)
        #expect(SvgAttributes.transform(string(atCap + " ")) == nil)
        #expect(SvgAttributes.transform(.scalar(.number(1))) == nil)
    }

    // MARK: viewBox

    @Test func viewBoxUpstreamAcceptsIsReadAndItsWidthCapsTheDrawing() {
        let box = SvgAttributes.viewBox(string(" 0, 0 240 160 "))
        #expect(box == .init(box: CGRect(x: 0, y: 0, width: 240, height: 160), natural: 240))
        #expect(SvgAttributes.viewBox(string("-10 -10 20 20")).box == CGRect(x: -10, y: -10, width: 20, height: 20))
        // Zero size passes; it disables drawing.
        #expect(SvgAttributes.viewBox(string("0 0 0 10")).box == CGRect(x: 0, y: 0, width: 0, height: 10))
    }

    @Test(arguments: ["", "0 0 240", "0 0 240 160 5", "0 0 1e2 100", "a b c d", "0;0;1;1", "0,,0,1,1"])
    func viewBoxUpstreamRejectsBecomesTheHundredGrid(_ text: String) {
        #expect(SvgAttributes.viewBox(string(text)) == .init(box: CGRect(x: 0, y: 0, width: 100, height: 100), natural: 100))
    }

    @Test func viewBoxUpstreamSendsButABrowserCannotReadIsIgnored() {
        // A negative size invalidates a viewBox; upstream's cap still reads the third field.
        #expect(SvgAttributes.viewBox(string("0 0 -240 160")) == .init(box: nil, natural: -240))
        // "1-2" is two numbers to a browser, so this has five.
        #expect(SvgAttributes.viewBox(string("0 0 1-2 100")) == .init(box: nil, natural: nil))
        #expect(SvgAttributes.viewBox(string("0 0 1.2.3 100")) == .init(box: nil, natural: nil))
        #expect(SvgAttributes.viewBox(string("0\u{A0}0 240 160")) == .init(box: nil, natural: 240))
    }

    // MARK: Paint

    private func elements(_ source: String) async throws -> [Element] {
        NativeTestWatchdog.waitingFor("Core to load the Intelligent UI library for the Svg paint rules")
        let live = try LiveProgram(library: try await Core().intelligentUILibrary())
        NativeTestWatchdog.waitingFor("Core to show the Svg paint rules program")
        try await live.show(response: source, streaming: false)
        try #require(live.errors.isEmpty, "\(live.errors.map(\.message))")
        let root = try #require(live.root)
        guard case let .list(values)? = root.prop("children") else { return [] }
        return values.compactMap { if case let .element(element) = $0 { element } else { nil } }
    }

    private struct Paint: Equatable {
        var fill: SvgPaint?
        var stroke: SvgPaint?
        var width: CGFloat
        var opacity: Double?
    }

    private func paints(_ source: String) async throws -> [Paint] {
        try await elements(source).map { element in
            let shape = try #require(SvgPicture.shape(element), "\(element.typeName) is not a shape")
            return Paint(fill: shape.fill, stroke: shape.stroke, width: shape.strokeWidth, opacity: shape.opacity)
        }
    }

    @Test func filledShapesDefaultToTheTextColourAndStayUnfilledWithOnlyAStroke() async throws {
        let ink = SvgPaint.color(.token(.ink))
        let found = try await paints(#"""
        root = Col([Circle(5, 5, 5), Ellipse(5, 5, 5, 3), Rect(0, 0, 5, 5), Polygon("0,0 5,0 5,5"), Circle(5, 5, 5, null, "ink"), Circle(5, 5, 5, "info", "ink", 3, 0.5), Path("M0 0 L5 5", "ink")])
        """#)
        #expect(found == [
            Paint(fill: .current, stroke: nil, width: 1),
            Paint(fill: .current, stroke: nil, width: 1),
            Paint(fill: .current, stroke: nil, width: 1),
            Paint(fill: .current, stroke: nil, width: 1),
            // A null fill counts as given (`!== undefined`), so it is none.
            Paint(fill: nil, stroke: ink, width: 1),
            Paint(fill: .color(.token(.info)), stroke: ink, width: 3, opacity: 0.5),
            // Path is filled only when fill is set; then a stroke is not added.
            Paint(fill: ink, stroke: nil, width: 1),
        ])
    }

    @Test func unfilledShapesStrokeInTheTextColourTwoWide() async throws {
        let found = try await paints(#"""
        root = Col([Line(0, 0, 5, 5), Polyline("0,0 5,5"), Path("M0 0 L5 5"), Line(0, 0, 5, 5, "danger", 4), Line(0, 0, 5, 5, null, -3), Polyline("0,0 5,5", "info")])
        """#)
        #expect(found == [
            Paint(fill: nil, stroke: .current, width: 2),
            Paint(fill: nil, stroke: .current, width: 2),
            Paint(fill: nil, stroke: .current, width: 2),
            Paint(fill: nil, stroke: .color(.token(.danger)), width: 4),
            // A null stroke is given and refused; a negative width is invalid, so SVG's 1.
            Paint(fill: nil, stroke: nil, width: 1),
            Paint(fill: .color(.token(.info)), stroke: .current, width: 2),
        ])
    }

    @Test func coloursUpstreamRefusesAreIgnored() async throws {
        let found = try await paints(#"""
        root = Col([Circle(5, 5, 5, "url(#a)"), Circle(5, 5, 5, "var(--x)", "red"), Line(0, 0, 5, 5, "attr(x)"), Rect(0, 0, 5, 5, "#ff0000", "expression(1)"), Circle(5, 5, 5, "toString")])
        """#)
        #expect(found == [
            // A refused fill is none, a refused stroke is no stroke.
            Paint(fill: nil, stroke: nil, width: 1),
            Paint(fill: nil, stroke: .color(.css("red")), width: 1),
            Paint(fill: nil, stroke: nil, width: 2),
            Paint(fill: .color(.css("#ff0000")), stroke: nil, width: 1),
            Paint(fill: nil, stroke: nil, width: 1),
        ])
    }

    @Test func svgTextReadsItsPropsWithUpstreamsDefaults() async throws {
        let labels = try await elements(#"""
        root = Col([SvgText("A  b\n c", 10, 20), SvgText("B", 1, 2, 18, "info", "middle", "semibold"), SvgText("C", 0, 0, -4, null, "end", "medium"), SvgText("D", 0, 0, 12, "url(x)")])
        """#).map { element -> (SvgLabel, SvgPaint?) in
            let shape = try #require(SvgPicture.shape(element))
            guard case let .text(label) = shape.geometry else { throw CancellationError() }
            return (label, shape.fill)
        }
        #expect(labels.map(\.0) == [
            SvgLabel(text: "A b c", position: CGPoint(x: 10, y: 20), size: 12, weight: 440, anchor: .start),
            SvgLabel(text: "B", position: CGPoint(x: 1, y: 2), size: 18, weight: 640, anchor: .middle),
            SvgLabel(text: "C", position: .zero, size: 12, weight: 560, anchor: .end),
            SvgLabel(text: "D", position: .zero, size: 12, weight: 440, anchor: .start),
        ])
        // Text's fill falls back to the drawing's colour, null and refused values too.
        #expect(labels.map(\.1) == [.current, .color(.token(.info)), .current, .current])
    }

    @Test func groupsKeepTheirTransformAndOpacityAndDropWhatUpstreamDrops() async throws {
        let groups = try await elements(#"""
        root = Col([G([Circle(1, 1, 1), Text("not drawn"), Rect(0, 0, 1, 1)], "translate(5 6)", 3), G([Circle(1, 1, 1)], "rotate(30 50)", -1)])
        """#)
        let items = SvgPicture.items(groups)
        try #require(items.count == 2)
        guard case let .group(transform, opacity, inner) = items[0], case let .group(dropped, clamped, _) = items[1] else {
            Issue.record("Expected two groups")
            return
        }
        #expect(transform == CGAffineTransform(translationX: 5, y: 6))
        #expect(opacity == 1)
        #expect(inner.count == 2, "The Text inside a group draws nothing")
        #expect(dropped == nil)
        #expect(clamped == 0)
    }

    @Test func nestedGroupsBeyondTheDepthLimitDrawNothing() async throws {
        let depth = SvgPicture.groupDepth + 4
        let source = "root = Col([" + String(repeating: "G([", count: depth) + "Circle(1, 1, 1)"
            + String(repeating: "])", count: depth) + "])"
        var items = SvgPicture.items(try await elements(source))
        var levels = 0
        while case let .group(_, _, inner)? = items.first {
            levels += 1
            items = inner
        }
        #expect(levels == SvgPicture.groupDepth)
        #expect(items.isEmpty)
    }

    // MARK: Fix round 1

    @Test func transformsTrimJavaScriptWhitespaceAtTheEndsAsUpstreamDoes() {
        // Upstream sends `value.trim()`, so no-break spaces around the value never reach the browser.
        #expect(SvgAttributes.transform(string("\u{A0}translate(3 4)\u{A0}")) == CGAffineTransform(translationX: 3, y: 4))
    }

    @Test func repeatedOrLeadingCommasStopThePathAndThePoints() {
        // At most one comma between arguments.
        #expect(LucidePath.readUpToError("M 0 0 L 10,,10").boundingBoxOfPath.size == .zero)
        // None before the first command or right after a command letter.
        #expect(LucidePath.readUpToError(",M0 0 L10 10").isEmpty)
        #expect(LucidePath.readUpToError("M,0 0 L 5 5").isEmpty)
        #expect(LucidePath.readUpToError("M 0 0 L,5 5").boundingBoxOfPath.size == .zero)
        // A single comma, also after the last argument, is a separator.
        #expect(LucidePath.readUpToError("M 0,0, L 10,10,").boundingBoxOfPath == CGRect(x: 0, y: 0, width: 10, height: 10))
        #expect(SvgPicture.points("0,0,,10,10") == [CGPoint(x: 0, y: 0)])
        #expect(SvgPicture.points(",0 0 1 1").isEmpty)
        #expect(SvgPicture.points("0,0, 1,1,") == [CGPoint(x: 0, y: 0), CGPoint(x: 1, y: 1)])
    }

    @Test func noneIsNoPaintForFillStrokeAndText() async throws {
        let found = try await paints(#"""
        root = Col([Circle(50, 50, 20, "none", "#ff0000", 4), Rect(10, 10, 80, 80, " NONE ", "ink"), Line(0, 0, 5, 5, "None"), Path("M0 0 L5 5", "none")])
        """#)
        #expect(found == [
            Paint(fill: nil, stroke: .color(.css("#ff0000")), width: 4),
            Paint(fill: nil, stroke: .color(.token(.ink)), width: 1),
            Paint(fill: nil, stroke: nil, width: 2),
            Paint(fill: nil, stroke: nil, width: 1),
        ])
        let text = try await elements(#"root = Col([SvgText("A", 10, 10, 12, "none")])"#)
        let label = try #require(text.first)
        let shape = try #require(SvgPicture.shape(label))
        #expect(shape.fill == nil)
    }

    // The parser drops a literal of the wrong type, so the values come from state.
    @Test func svgTextShowsNumbersAndBooleansAsStrings() async throws {
        let texts = try await elements(#"""
        $k = 12
        $n = 1.5
        $t = true
        $f = false
        root = Col([SvgText($k, 50, 20), SvgText($n, 0, 0), SvgText($t, 0, 0), SvgText($f, 0, 0)])
        """#).map { element -> String in
            guard case let .text(label)? = SvgPicture.shape(element)?.geometry else { return "<none>" }
            return label.text
        }
        #expect(texts == ["12", "1.5", "true", "false"])
    }

    // The parser drops a literal single child, but an expression can give one.
    @Test func aGroupDrawsASingleChildAndFlattensNestedLists() async throws {
        let groups = try await elements(#"""
        $on = true
        root = Col([G($on ? Circle(50, 50, 3) : Rect(0, 0, 1, 1)), G([Circle(1, 1, 1), @Each([1, 2], "i", Circle(i, i, 1))])])
        """#)
        let counts = SvgPicture.items(groups).map { item -> Int in
            if case let .group(_, _, inner) = item { inner.count } else { -1 }
        }
        #expect(counts == [1, 3])
    }

    // MARK: Fix round 2

    @Test func aDotNeedsADigitAfterItInStrictReads() {
        // Upstream's regex passes these; a browser fails the number at "5.".
        #expect(SvgAttributes.pathData(string("M 1. 2.5")) == "M 1. 2.5")
        #expect(LucidePath.readUpToError("M 1. 2.5 L 9 9").isEmpty)
        #expect(LucidePath.readUpToError("M 0 0 L 5. 5").boundingBoxOfPath.size == .zero)
        #expect(SvgPicture.points("0,0 5.,5 10,10") == [CGPoint(x: 0, y: 0)])
        #expect(SvgAttributes.transform(string("translate(5.)")) == nil)
        #expect(SvgAttributes.viewBox(string("0 0 100. 100")) == .init(box: nil, natural: 100))
        // A digit after the dot still reads.
        #expect(SvgAttributes.transform(string("translate(5.0)")) == CGAffineTransform(translationX: 5, y: 0))
    }

    @Test func anExponentNeedsADigitInStrictReads() {
        // As Chrome and Safari read it: "5e" fails the number, so nothing past it draws.
        #expect(LucidePath.readUpToError("M 0 0 L 5 5e Z").boundingBoxOfPath.size == .zero)
        #expect(SvgPicture.points("0 0 10 10e 20 20") == [CGPoint(x: 0, y: 0)])
        #expect(SvgAttributes.transform(string("translate(5e)")) == nil)
        #expect(SvgPicture.points("0 0 1e+1 2E-1") == [CGPoint(x: 0, y: 0), CGPoint(x: 10, y: 0.2)])
    }

    @Test func anEAtTheEndOrBeforeXOrMEndsTheNumberAsBlinkAndWebKitDo() {
        // No exponent starts: the number ends before the "e", which then errors as the next token.
        #expect(LucidePath.readUpToError("M 0 0 L 5 5e").boundingBoxOfPath == CGRect(x: 0, y: 0, width: 5, height: 5))
        #expect(SvgPicture.points("0 0 10 10e") == [CGPoint(x: 0, y: 0), CGPoint(x: 10, y: 10)])
        #expect(LucidePath.readUpToError("M0 0 L5 5em 9 9").boundingBoxOfPath == CGRect(x: 0, y: 0, width: 5, height: 5))
        #expect(LucidePath.readUpToError("M0 0 L5 5ex 9 9").boundingBoxOfPath == CGRect(x: 0, y: 0, width: 5, height: 5))
    }

    @Test func svgTextShowsListsAndObjectsAsJavaScriptStrings() async throws {
        let texts = try await elements(#"""
        $a = [1, 2]
        $nested = [1, [2, null], "x"]
        $o = {k: 1}
        root = Col([SvgText($a, 0, 10), SvgText($nested, 0, 10), SvgText($o, 0, 10)])
        """#).map { element -> String in
            guard case let .text(label)? = SvgPicture.shape(element)?.geometry else { return "<none>" }
            return label.text
        }
        #expect(texts == ["1,2", "1,2,,x", "[object Object]"])
    }

    // MARK: Robustness

    /// Random and mutated attribute text never crashes a check or a reader,
    /// and a check that refuses leaves nothing to draw.
    @Test func randomAttributeTextNeverCrashes() {
        var generator = SplitMix64(seed: 0x5167)
        let alphabet = Array("MmLlHhVvCcSsQqTtAaZz0123456789 ,.eE+-()\u{A0}\tx;#rotatescl".unicodeScalars)
        let seeds = ["M 0 0 L 10 10 Z", "M2 2 A 18 18 0 0 1 24 24", "rotate(30 50 50)", "0 0 240 160", "0,0 10,5 20,0"]
        for round in 0..<4_000 {
            var scalars = Array(seeds[round % seeds.count].unicodeScalars)
            for _ in 0..<Int(generator.next() % 8) {
                let pick = alphabet[Int(generator.next() % UInt64(alphabet.count))]
                let at = Int(generator.next() % UInt64(scalars.count + 1))
                if generator.next() % 3 == 0, at < scalars.count { scalars.remove(at: at) } else { scalars.insert(pick, at: at) }
            }
            let text = String(String.UnicodeScalarView(scalars))
            let value = PropValue.scalar(.string(text))
            if let d = SvgAttributes.pathData(value) { _ = LucidePath.readUpToError(d) }
            _ = LucidePath.readUpToError(text)
            if let points = SvgAttributes.points(value) { _ = SvgPicture.points(points) }
            _ = SvgPicture.points(text)
            _ = SvgAttributes.transform(value)
            _ = SvgAttributes.viewBox(value)
        }
    }
}

/// A small deterministic generator for the robustness sweep.
private struct SplitMix64 {
    private var state: UInt64
    init(seed: UInt64) { state = seed }
    mutating func next() -> UInt64 {
        state &+= 0x9E37_79B9_7F4A_7C15
        var z = state
        z = (z ^ (z >> 30)) &* 0xBF58_476D_1CE4_E5B9
        z = (z ^ (z >> 27)) &* 0x94D0_49BB_1331_11EB
        return z ^ (z >> 31)
    }
}
