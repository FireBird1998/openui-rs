// What Svg and its shapes put on screen, captured through LayoutPicture
// (ImageRenderer, no window): these need no screen.
import AppKit
@testable import OpenUIIntelligentUI
import OpenUINative
import SwiftUI
import SwiftTestSupport
import Testing

@Suite(NativeTestWatchdog()) @MainActor struct SvgDrawingTests {
    private func matches(_ pixel: NSColor, _ color: NSColor, tolerance: CGFloat = 0.06) -> Bool {
        pixel.alphaComponent > 0.95 &&
            abs(pixel.redComponent - color.redComponent) < tolerance &&
            abs(pixel.greenComponent - color.greenComponent) < tolerance &&
            abs(pixel.blueComponent - color.blueComponent) < tolerance
    }

    private func expectColor(_ picture: LayoutPicture, _ point: CGPoint, _ color: NSColor,
                             _ comment: String, sourceLocation: SourceLocation = #_sourceLocation) throws {
        let pixel = try picture.pixel(Int(point.x), Int(point.y))
        #expect(matches(pixel, color), "\(comment) at \(point): \(pixel)", sourceLocation: sourceLocation)
    }

    private func expectClear(_ picture: LayoutPicture, _ point: CGPoint,
                             _ comment: String, sourceLocation: SourceLocation = #_sourceLocation) throws {
        let pixel = try picture.pixel(Int(point.x), Int(point.y))
        #expect(pixel.alphaComponent < 1.0 / 255, "\(comment) at \(point): \(pixel)", sourceLocation: sourceLocation)
    }

    /// Points below are in the drawing's coordinates; its measured frame starts at the picture's origin.
    private func requireDrawingAtOrigin(_ picture: LayoutPicture,
                                        sourceLocation: SourceLocation = #_sourceLocation) throws {
        let frame = try picture.rect("/children/0")
        try #require(frame.origin == .zero, "The drawing is at \(frame)", sourceLocation: sourceLocation)
    }

    private func srgb(_ hex: Int) -> NSColor {
        NSColor(srgbRed: CGFloat(hex >> 16 & 0xff) / 255, green: CGFloat(hex >> 8 & 0xff) / 255,
                blue: CGFloat(hex & 0xff) / 255, alpha: 1)
    }

    /// Pixels in `frame` whose colour matches.
    private func count(_ picture: LayoutPicture, in frame: CGRect, matching color: NSColor) throws -> Int {
        var found = 0
        for y in Int(frame.minY)..<Int(frame.maxY) {
            for x in Int(frame.minX)..<Int(frame.maxX) where try matches(picture.pixel(x, y), color, tolerance: 0.25) {
                found += 1
            }
        }
        return found
    }

    // The viewBox matches the 240-point column, so a drawing unit is a point.
    @Test func aDrawingWithEveryShapeDrawsEachOne() async throws {
        let picture = try await LayoutPicture(#"""
        root = Col([Svg([Circle(30, 30, 20, "#ff0000"), Ellipse(90, 30, 25, 15, "#00ff00"), Rect(130, 10, 40, 40, "#0000ff", null, null, null, 6), Line(190, 10, 230, 50, "#ff00ff", 8), Path("M 10 80 L 50 80 L 50 120 Z", "#00ffff"), Polyline("70,100 110,100", null, "#808000", 8), Polygon("130,80 170,80 170,120 130,120", "#800080"), SvgText("WWW", 190, 110, 24, "#008000"), G([Rect(0, 0, 20, 20, "#ff8000")], "translate(10 130)")], "0 0 240 160", "Every shape")], 0)
        """#)
        let frame = try picture.rect("/children/0")
        #expect(frame == CGRect(x: 0, y: 0, width: 240, height: 160))
        try expectColor(picture, CGPoint(x: 30, y: 30), srgb(0xff0000), "Circle")
        try expectClear(picture, CGPoint(x: 30, y: 52), "Outside the circle")
        try expectColor(picture, CGPoint(x: 90, y: 30), srgb(0x00ff00), "Ellipse")
        try expectColor(picture, CGPoint(x: 110, y: 30), srgb(0x00ff00), "Ellipse along its long radius")
        try expectClear(picture, CGPoint(x: 90, y: 48), "Beyond the ellipse's short radius")
        try expectColor(picture, CGPoint(x: 150, y: 30), srgb(0x0000ff), "Rect")
        try expectClear(picture, CGPoint(x: 130, y: 10), "Rect's rounded corner")
        try expectColor(picture, CGPoint(x: 210, y: 30), srgb(0xff00ff), "Line")
        try expectClear(picture, CGPoint(x: 225, y: 15), "Beside the line")
        try expectColor(picture, CGPoint(x: 42, y: 88), srgb(0x00ffff), "Path")
        try expectClear(picture, CGPoint(x: 15, y: 115), "Outside the path's triangle")
        try expectColor(picture, CGPoint(x: 90, y: 100), srgb(0x808000), "Polyline")
        try expectClear(picture, CGPoint(x: 90, y: 90), "Polyline is not filled")
        try expectColor(picture, CGPoint(x: 150, y: 100), srgb(0x800080), "Polygon")
        #expect(try count(picture, in: CGRect(x: 186, y: 84, width: 54, height: 30), matching: srgb(0x008000)) > 40,
                "SvgText draws its letters")
        try expectClear(picture, CGPoint(x: 210, y: 70), "Above the text's line")
        try expectColor(picture, CGPoint(x: 20, y: 140), srgb(0xff8000), "G's rect, translated")
        try expectClear(picture, CGPoint(x: 5, y: 5), "G's rect without the translation")
    }

    @Test func shapesDefaultToTheInkColourAndFollowTheMode() async throws {
        for (mode, theme) in [(IntelligentUIMode.light, IntelligentTheme.light), (.dark, .dark)] {
            let picture = try await LayoutPicture(#"""
            root = Col([Svg([Circle(30, 30, 20), Line(60, 30, 120, 30, null, 6), Circle(170, 30, 20, null, "info", 4), SvgText("WWW", 10, 120, 30)], "0 0 240 160")], 0)
            """#, mode: mode)
            try expectColor(picture, CGPoint(x: 30, y: 30), theme.ink.sRGB, "Filled by default in \(mode)")
            // Line's null stroke is given and refused, so it draws nothing.
            try expectClear(picture, CGPoint(x: 90, y: 30), "Line with a null stroke in \(mode)")
            try expectClear(picture, CGPoint(x: 170, y: 30), "Circle with only a stroke stays unfilled in \(mode)")
            try expectColor(picture, CGPoint(x: 170, y: 10), theme.info.sRGB, "Its stroke in \(mode)")
            #expect(try count(picture, in: CGRect(x: 0, y: 90, width: 120, height: 40), matching: theme.ink.sRGB) > 40,
                    "Text in ink in \(mode)")
        }
    }

    @Test func pathDataUpstreamAcceptsDrawsAndMalformedDataDrawsNothing() async throws {
        let square = "M 20 20 h 40 v 40 h -40 z"
        let arc = "M 100 40 A 20 20 0 1 1 140 40 A 20 20 0 1 1 100 40 Z"
        let curve = "M180 20 C 180 20 220 20 220 20 S 220 60 220 60 L 180 60 Z"
        let picture = try await LayoutPicture(#"""
        root = Col([Svg([Path("\#(square)", "#ff0000"), Path("\#(arc)", "#00ff00"), Path("\#(curve)", "#0000ff"), Path("M 20 100 L 60 100 L 60 140 L 20 140 Z 9", "#ff0000"), Path("M 100 100 L 140 100 L 140 140 L", "#ff0000"), Path("M 180 100 L 220 100 X 220 140 Z", "#ff0000"), Path("M 100 120 L 2", "#ff0000"), Path("L 180 120 L 220 140", "#ff0000", "#ff0000")], "0 0 240 160")], 0)
        """#)
        try requireDrawingAtOrigin(picture)
        try expectColor(picture, CGPoint(x: 40, y: 40), srgb(0xff0000), "Relative lines")
        try expectColor(picture, CGPoint(x: 120, y: 40), srgb(0x00ff00), "Arcs")
        try expectColor(picture, CGPoint(x: 200, y: 40), srgb(0x0000ff), "Curves")
        // A stray number after the last command, a cut-off command, a letter
        // that is not a command, data with no moveto: each draws nothing.
        try expectClear(picture, CGPoint(x: 40, y: 120), "Path whose last command has a stray number")
        try expectClear(picture, CGPoint(x: 120, y: 120), "Path cut off mid-stream")
        try expectClear(picture, CGPoint(x: 120, y: 110), "Path cut off mid-stream, upper half")
        try expectClear(picture, CGPoint(x: 200, y: 110), "Path with a letter that is not a command")
        try expectClear(picture, CGPoint(x: 200, y: 130), "Path that does not start with a moveto")
    }

    @Test func aPathStreamedInDrawsNothingWhileItsLastCommandIsCutOff() async throws {
        let d = "M 20 20 L 220 20 L 220 140 L 20 140 Z"
        var cutOff: [String] = []
        for end in 1...d.count {
            let prefix = String(d.prefix(end))
            let picture = try await LayoutPicture(#"""
            root = Col([Svg([Path("\#(prefix)", "#ff0000")], "0 0 240 160")], 0)
            """#)
            try requireDrawingAtOrigin(picture)
            if SvgAttributes.pathData(.scalar(.string(prefix))) == nil {
                // Inside the triangle the first three points make: nothing,
                // even once those points are whole.
                try expectClear(picture, CGPoint(x: 200, y: 40), "Cut-off prefix \(prefix)")
                cutOff.append(prefix)
            } else if prefix.count >= "M 20 20 L 220 20 L 220 140".count {
                try expectColor(picture, CGPoint(x: 200, y: 40), srgb(0xff0000), "Whole prefix \(prefix)")
            }
        }
        #expect(cutOff.contains("M 20 20 L 220 20 L 220 140 L 2"))
        #expect(cutOff.contains("M 20 20 L 220 20 L 220 140 L"))
        let whole = try await LayoutPicture(#"""
        root = Col([Svg([Path("\#(d)", "#ff0000")], "0 0 240 160")], 0)
        """#)
        try requireDrawingAtOrigin(whole)
        try expectColor(whole, CGPoint(x: 60, y: 100), srgb(0xff0000), "The whole path")
    }

    @Test func attributesUpstreamRejectsAreIgnored() async throws {
        let picture = try await LayoutPicture(#"""
        root = Col([Svg([G([Rect(0, 0, 40, 40, "#ff0000")], "rotate( 90 80)"), G([Rect(60, 0, 40, 40, "#00ff00")], "translate(0x10)", 0.5), Circle(150, 20, 20, "url(#evil)"), Circle(210, 20, 20, "#0000ff", "var(--x)", 6), Polygon("20,80 60,80 60,120 a", "#ff0000"), Polyline("80,100 120,100", null, "#ff00ff", 8), Rect(140, 80, 40, 40, "#0000ff", null, null, null, -5), SvgText("WWW", 190, 120, 24, "expression(alert(1))")], "0 0 240 160")], 0)
        """#)
        try requireDrawingAtOrigin(picture)
        // A group transform with the wrong argument count, or one a browser cannot read, is dropped.
        try expectColor(picture, CGPoint(x: 20, y: 20), srgb(0xff0000), "Group with a dropped transform")
        let halfGreen = try picture.pixel(80, 20)
        #expect(halfGreen.alphaComponent > 0.45 && halfGreen.alphaComponent < 0.55, "Its opacity still applies: \(halfGreen)")
        // A refused fill is none; with no stroke nothing draws.
        try expectClear(picture, CGPoint(x: 150, y: 20), "Circle with a refused fill")
        // A refused stroke is no stroke; the fill stays.
        try expectColor(picture, CGPoint(x: 210, y: 20), srgb(0x0000ff), "Circle with a refused stroke")
        try expectClear(picture, CGPoint(x: 210, y: 41), "No stroke outside the circle")
        // Points upstream refuses draw nothing.
        try expectClear(picture, CGPoint(x: 50, y: 100), "Polygon with refused points")
        try expectColor(picture, CGPoint(x: 100, y: 100), srgb(0xff00ff), "Polyline with accepted points")
        // A negative rx is ignored: square corners.
        try expectColor(picture, CGPoint(x: 141, y: 81), srgb(0x0000ff), "Rect with a negative rx")
        // A refused text fill gives the drawing's colour.
        let ink = IntelligentTheme.light.ink.sRGB
        #expect(try count(picture, in: CGRect(x: 186, y: 94, width: 54, height: 30), matching: ink) > 40,
                "Text with a refused fill draws in ink")
    }

    @Test func groupTransformAndOpacityApplyToTheGroupAsOnePicture() async throws {
        let picture = try await LayoutPicture(#"""
        root = Col([Svg([G([Rect(0, 0, 40, 40, "#0000ff"), Rect(20, 0, 40, 40, "#0000ff")], "translate(10 10)", 0.5), G([Rect(0, 0, 20, 20, "#ff0000")], "rotate(45 130 30) translate(120 20)"), Circle(200, 30, 20, "#00ff00", "#00ff00", 10, 0.5)], "0 0 240 160")], 0)
        """#)
        try requireDrawingAtOrigin(picture)
        // Where the group's two rects overlap the picture is still half opaque, not three quarters.
        let alone = try picture.pixel(20, 30), overlap = try picture.pixel(40, 30)
        #expect(abs(alone.alphaComponent - 0.5) < 0.03 && abs(overlap.alphaComponent - 0.5) < 0.03,
                "Group opacity: \(alone) and \(overlap)")
        try expectClear(picture, CGPoint(x: 5, y: 5), "Before the group's translation")
        // Rotated 45 degrees about its centre, the square reaches out to its diagonal.
        try expectColor(picture, CGPoint(x: 130, y: 30 - 13), srgb(0xff0000), "Rotated square's top corner")
        try expectClear(picture, CGPoint(x: 121, y: 21), "Rotated square's old corner")
        // A shape's fill and stroke share one opacity.
        let ring = try picture.pixel(200, 30 - 20)
        #expect(abs(ring.alphaComponent - 0.5) < 0.03, "Fill under stroke stays half opaque: \(ring)")
    }

    @Test func svgTextAnchorSetsWhichEndSitsOnX() async throws {
        let picture = try await LayoutPicture(#"""
        root = Col([Svg([SvgText("MMMM", 120, 40, 20, "#ff0000"), SvgText("MMMM", 120, 80, 20, "#ff0000", "middle"), SvgText("MMMM", 120, 120, 20, "#ff0000", "end")], "0 0 240 160")], 0)
        """#)
        try requireDrawingAtOrigin(picture)
        let red = srgb(0xff0000)
        func span(_ baseline: CGFloat) throws -> (CGFloat, CGFloat) {
            var columns: [Int] = []
            for x in 0..<240 where try count(picture, in: CGRect(x: CGFloat(x), y: baseline - 14, width: 1, height: 14), matching: red) > 0 {
                columns.append(x)
            }
            let first = try #require(columns.first), last = try #require(columns.last)
            return (CGFloat(first), CGFloat(last + 1))
        }
        let start = try span(40), middle = try span(80), end = try span(120)
        #expect(abs(start.0 - 120) <= 3, "start begins at x: \(start)")
        #expect(abs((middle.0 + middle.1) / 2 - 120) <= 3, "middle centres on x: \(middle)")
        #expect(abs(end.1 - 120) <= 3, "end finishes at x: \(end)")
        // The baseline sits on y: nothing of these capitals hangs below it.
        #expect(try count(picture, in: CGRect(x: 0, y: 42, width: 240, height: 8), matching: red) == 0)
    }

    @Test func drawingsSizeLikeUpstream() async throws {
        let picture = try await LayoutPicture(#"""
        root = Col([Svg([], "0 0 100 50"), Svg([], "0 0 100 50", null, 120), Svg([], "0 0 100 50", null, null, 30), Svg([], "garbage"), Svg([], "0 0 -5 5"), Svg([], "0 0 100 50", null, "50%", "auto")], 0)
        """#, width: 400, height: 900)
        // No width: the column, up to max(280, 1.5 x 100), with the viewBox's ratio.
        #expect(try picture.rect("/children/0") == CGRect(x: 0, y: 0, width: 400, height: 140))
        // A width is used as given; the drawing is centred in its column.
        #expect(try picture.rect("/children/1").height == 60)
        // A height is used as given with the column-capped width.
        #expect(try picture.rect("/children/2").height == 30)
        // A viewBox upstream refuses becomes 0 0 100 100.
        #expect(try picture.rect("/children/3").height == 280)
        // A viewBox a browser ignores leaves no ratio: CSS's 150.
        #expect(try picture.rect("/children/4").height == 150)
        // A percentage width is of the column; height auto keeps the ratio.
        #expect(try picture.rect("/children/5").height == 100)
    }

    @Test func aWidthCentresTheDrawingAndTheViewBoxFitsInside() async throws {
        let picture = try await LayoutPicture(#"""
        root = Col([Svg([Rect(0, 0, 100, 100, "#ff0000")], "0 0 100 100", null, 100, 50)], 0)
        """#)
        try requireDrawingAtOrigin(picture)
        // A 100 x 50 box centred in 240 points; the square fits its height, centred: x 95 to 145.
        try expectColor(picture, CGPoint(x: 120, y: 25), srgb(0xff0000), "Centre of the fitted square")
        try expectColor(picture, CGPoint(x: 96, y: 25), srgb(0xff0000), "Fitted square's left edge")
        try expectClear(picture, CGPoint(x: 93, y: 25), "Left of the fitted square")
        try expectClear(picture, CGPoint(x: 147, y: 25), "Right of the fitted square")
    }

    @Test func aShapeOutsideAnSvgDrawsInItsOwnHundredGridDrawing() async throws {
        let picture = try await LayoutPicture(#"""
        root = Col([Circle(50, 50, 25, "#ff0000"), G([Rect(0, 0, 50, 50, "#0000ff")], "translate(50 0)")], 0)
        """#, width: 300, height: 400)
        let circle = try picture.rect("/children/0"), group = try picture.rect("/children/1")
        #expect(circle.height == 160 && group.height == 160)
        // 160 points wide, centred in the 300-point column: 1.6 points per unit.
        try expectColor(picture, CGPoint(x: circle.midX, y: circle.minY + 80), srgb(0xff0000), "Standalone circle")
        try expectClear(picture, CGPoint(x: circle.midX, y: circle.minY + 80 - 45), "Outside the standalone circle")
        try expectColor(picture, CGPoint(x: group.midX + 40, y: group.minY + 40), srgb(0x0000ff), "Standalone group")
        try expectClear(picture, CGPoint(x: group.midX - 40, y: group.minY + 40), "Standalone group's translation")
    }

    @Test func pageComponentsGivenToAnSvgShowBelowIt() async throws {
        let picture = try await LayoutPicture(#"""
        root = Col([Svg([Rect(0, 0, 100, 50, "#ff0000"), Box([], null, 0, 0, "#0000ff", null, false, 40, 20)], "0 0 100 50", null, 240)], 0)
        """#)
        try requireDrawingAtOrigin(picture)
        try expectColor(picture, CGPoint(x: 120, y: 60), srgb(0xff0000), "The drawing")
        try expectColor(picture, CGPoint(x: 20, y: 130), srgb(0x0000ff), "The Box, below the drawing")
        #expect(try picture.rect("/children/0/children/1") == CGRect(x: 0, y: 120, width: 40, height: 20))
    }

    @Test func extremeValuesDrawWithoutCrashing() async throws {
        let huge = "1e300"
        let picture = try await LayoutPicture(#"""
        root = Col([Svg([Circle(\#(huge), -\#(huge), \#(huge)), Rect(0, 0, \#(huge), \#(huge), null, "ink", \#(huge), 1, \#(huge)), Path("M 0 0 L \#(huge) \#(huge) A \#(huge) 1e-300 0 1 1 5 5 Z"), Polyline("0,0 \#(huge),-\#(huge) 1e-320,0"), SvgText("Huge", 0, 0, \#(huge)), G([Line(0, 0, 10, 10)], "matrix(0 0 0 0 0 0) scale(\#(huge))"), Rect(0, 0, 10, 10, "#ff0000")], "0 0 0.0000001 0.0000001"), Svg([Rect(0, 0, 10, 10, "#ff0000")], "-100000000000000000000 0 100000000000000000000 100000000000000000000", null, "1000000000px", "1000000000px")], 0)
        """#)
        // The tiny viewBox scales its last rect up to cover the whole drawing.
        try expectColor(picture, CGPoint(x: 120, y: 80), srgb(0xff0000), "The tiny viewBox's rect")
    }

    @Test func shapesOutsideTheViewBoxStillShow() async throws {
        let picture = try await LayoutPicture(#"""
        root = Col([Svg([Rect(-50, 0, 50, 50, "#ff0000"), Rect(0, 0, 100, 100, "#0000ff")], "0 0 100 100", null, 100)], 0)
        """#)
        try requireDrawingAtOrigin(picture)
        try expectColor(picture, CGPoint(x: 120, y: 50), srgb(0x0000ff), "Inside the viewBox")
        // overflow: visible, as upstream's style sets it.
        try expectColor(picture, CGPoint(x: 45, y: 25), srgb(0xff0000), "Left of the drawing")
    }

    @Test func noneFillOrStrokePaintsNothing() async throws {
        let picture = try await LayoutPicture(#"""
        root = Col([Svg([Circle(40, 40, 20, "none", "#ff0000", 4), Rect(100, 10, 60, 60, "none", "ink", 4), SvgText("WWW", 180, 60, 24, "none"), Circle(40, 120, 20, "#0000ff", "none", 6)], "0 0 240 160")], 0)
        """#)
        try requireDrawingAtOrigin(picture)
        try expectColor(picture, CGPoint(x: 40, y: 20), srgb(0xff0000), "The ring")
        try expectClear(picture, CGPoint(x: 40, y: 40), "The ring's centre")
        try expectColor(picture, CGPoint(x: 130, y: 10), IntelligentTheme.light.ink.sRGB, "The rect's outline")
        try expectClear(picture, CGPoint(x: 130, y: 40), "The rect's inside")
        #expect(try picture.alpha(in: CGRect(x: 176, y: 30, width: 64, height: 40)).allSatisfy { $0 == 0 }, "Text with fill none")
        try expectColor(picture, CGPoint(x: 40, y: 120), srgb(0x0000ff), "Fill with stroke none")
        try expectClear(picture, CGPoint(x: 40, y: 98), "No stroke outside the fill")
    }

    // The parser drops literal non-list children; expressions can still give them.
    @Test func anSvgWhoseChildrenAreNotAListDrawsNothing() async throws {
        let picture = try await LayoutPicture(#"""
        $on = true
        $words = "words words words"
        root = Col([Svg($on ? Circle(5, 5, 5, "#ff0000") : Rect(0, 0, 10, 10, "#ff0000"), "0 0 10 10", null, 100), Svg($words, "0 0 10 10", null, 100)], 0)
        """#, height: 400)
        let shape = try picture.rect("/children/0"), words = try picture.rect("/children/1")
        #expect(try picture.alpha(in: shape).allSatisfy { $0 == 0 }, "A single element is not a list: \(shape)")
        #expect(try picture.alpha(in: words).allSatisfy { $0 == 0 }, "Nor is a string: \(words)")
        #expect(words.height == 100, "Each is just an empty drawing")
    }

    @Test func numbersABrowserFailsStopTheDrawingThere() async throws {
        let picture = try await LayoutPicture(#"""
        root = Col([Svg([G([Rect(0, 0, 40, 40, "#ff0000")], "translate(5.)"), Polyline("60,20 100.,20 140,20", null, "#0000ff", 8), Path("M 160 20 L 200 20 L 200 60e Z", null, "#00ff00", 8)], "0 0 240 160")], 0)
        """#)
        try requireDrawingAtOrigin(picture)
        try expectColor(picture, CGPoint(x: 2, y: 2), srgb(0xff0000), "Group with an unread transform is untransformed")
        try expectClear(picture, CGPoint(x: 80, y: 20), "Polyline stops before 100.")
        // "60e" fails its lineto, so the path keeps only its first segment.
        try expectColor(picture, CGPoint(x: 180, y: 20), srgb(0x00ff00), "Path before the failed number")
        try expectClear(picture, CGPoint(x: 200, y: 45), "The lineto whose number fails")
    }
}
