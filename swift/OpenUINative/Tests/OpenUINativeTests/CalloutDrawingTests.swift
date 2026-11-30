import CoreGraphics
import Foundation
@testable import OpenUINative
import SwiftUI
import Testing

// #282. Upstream's react-ui component library at the pinned renderer commit
// (reference/UPSTREAM):
// https://github.com/thesysdev/openui/blob/47b9cae0d3b26a8c9d7514d5887a6d6608801ac9/packages/react-ui/src/genui-lib/Callout/index.tsx
// https://github.com/thesysdev/openui/blob/47b9cae0d3b26a8c9d7514d5887a6d6608801ac9/packages/react-ui/src/genui-lib/TextCallout/index.tsx
// As the #282 audit of those files records: Callout draws "error" with its
// warning look and an absent or unknown variant with its info look, and
// TextCallout draws without a title or a description, as an empty callout.
// react-ui's source is not vendored under reference/, so these looks follow
// the audit's reading of it.

private func read(_ file: String) throws -> String {
    var repository = URL(fileURLWithPath: #filePath)
    for _ in 0..<5 { repository.deleteLastPathComponent() }
    return try String(contentsOf: repository.appendingPathComponent(file), encoding: .utf8)
}

@MainActor private func reactUIRoot(_ program: String) async throws -> Element {
    let core = Core()
    let library = try await core.library(schema: read("conformance/imported/schemas/react-ui.json"))
    return try #require(try await core.parseOneShot(program, library: library).result.root)
}

/// The element drawn natively at a fixed width, and what fell back.
@MainActor private func pixels(_ element: Element) throws -> (Data, fallbacks: [String]) {
    let asked = Asked()
    let view = ElementView(element: element).environment(\.elementDrawing, ElementDrawing(fallback: { element, _ in
        asked.fallbacks.append(element.typeName)
        return AnyView(EmptyView())
    }))
    let renderer = ImageRenderer(content: view)
    renderer.proposedSize = ProposedViewSize(width: 400, height: nil)
    let data = try #require(renderer.cgImage?.dataProvider?.data) as Data
    return (data, asked.fallbacks)
}

@Suite @MainActor struct CalloutDrawingTests {
    @Test func anErrorCalloutTakesTheWarningLook() async throws {
        let (actual, actualFallbacks) = try await pixels(reactUIRoot(#"root = Callout("error", "Failed", "No server.")"#))
        let (expected, expectedFallbacks) = try await pixels(reactUIRoot(#"root = Callout("warning", "Failed", "No server.")"#))
        #expect(actualFallbacks.isEmpty && expectedFallbacks.isEmpty)
        #expect(actual == expected)
    }

    /// The core drops a Callout whose required variant is null or not one of
    /// its words, as upstream's parser does, so an absent or unknown variant
    /// reaches the drawing through an evaluated value.
    @Test(arguments: [#""bogus""#, #""danger""#, #""ERROR""#, "null", "3", "true"])
    func anUnknownOrAbsentEvaluatedVariantTakesTheInfoLook(_ variant: String) async throws {
        let core = Core()
        let library = try await core.library(schema: read("conformance/imported/schemas/react-ui.json"))
        let live = try LiveProgram(library: library)
        try await live.show(response: "$v = \(variant)\nroot = Callout($v, \"Failed\", \"No server.\")", streaming: false)
        let root = try #require(live.root)
        let (actual, actualFallbacks) = try pixels(root)
        let (expected, expectedFallbacks) = try await pixels(reactUIRoot(#"root = Callout("info", "Failed", "No server.")"#))
        #expect(actualFallbacks.isEmpty && expectedFallbacks.isEmpty)
        #expect(actual == expected, "Callout(\(variant), ...) should draw as info")
    }

    /// The same at the view's own seam, for an element built directly: no
    /// variant prop, a null, a number, a list and an unknown word.
    @Test(arguments: [nil, PropValue.scalar(.null), .scalar(.number(3)), .list([]), .scalar(.string("bogus"))])
    func aCalloutElementWithAnUnknownOrAbsentVariantTakesTheInfoLook(_ variant: PropValue?) async throws {
        let text = [Prop(name: "title", value: .scalar(.string("T"))), Prop(name: "description", value: .scalar(.string("D")))]
        func callout(_ variant: PropValue?) -> Element {
            Element(typeName: "Callout", props: (variant.map { [Prop(name: "variant", value: $0)] } ?? []) + text,
                    partial: false, hasDynamicProps: false)
        }
        #expect(try CalloutView(PropReader(element: callout(variant))).variant == "info")
        #expect(try pixels(callout(variant)).0 == pixels(callout(.scalar(.string("info")))).0)
    }

    /// The four variants upstream draws as themselves stay distinct, and
    /// "error" is no longer a look of its own.
    @Test func calloutsKnownVariantsKeepTheirOwnLooks() async throws {
        var looks: [String: Data] = [:]
        for variant in ["info", "warning", "success", "neutral"] {
            looks[variant] = try await pixels(reactUIRoot(#"root = Callout("\#(variant)", "T", "D")"#)).0
        }
        #expect(Set(looks.values).count == 4)
        #expect(try await CalloutView(PropReader(element: reactUIRoot(#"root = Callout("error", "T", "D")"#))).variant == "warning")
    }

    /// TextCallout's own variants are unchanged: "danger" stays its own look.
    @Test func textCalloutKeepsItsOwnVariants() async throws {
        let danger = try await pixels(reactUIRoot(#"root = TextCallout("danger", "T", "D")"#)).0
        let warning = try await pixels(reactUIRoot(#"root = TextCallout("warning", "T", "D")"#)).0
        let neutral = try await pixels(reactUIRoot(#"root = TextCallout(null, "T", "D")"#)).0
        let explicitNeutral = try await pixels(reactUIRoot(#"root = TextCallout("neutral", "T", "D")"#)).0
        #expect(danger != warning)
        #expect(neutral == explicitNeutral)
    }

    @Test(arguments: ["TextCallout()", #"TextCallout("info")"#, "TextCallout(null, null, null)"])
    func aTextCalloutWithNoTextDrawsAnEmptyCallout(_ program: String) async throws {
        let element = try await reactUIRoot("root = " + program)
        #expect(!element.partial)
        #expect(NativeComponents.view(for: element, path: "/") != nil)
        let (drawn, fallbacks) = try pixels(element)
        #expect(fallbacks.isEmpty)
        // Drawn as the callout view itself with no text.
        let empty = CalloutView(variant: program.contains("info") ? "info" : "neutral", title: nil, description: nil)
        let renderer = ImageRenderer(content: empty)
        renderer.proposedSize = ProposedViewSize(width: 400, height: nil)
        #expect(drawn == (try #require(renderer.cgImage?.dataProvider?.data) as Data))
        // And that view is not blank: its frame and its icon, checked on the
        // pixels alone. The frame's fill is the tone at 0.1 and its border at
        // 0.3, so only the icon is near opaque.
        let image = try #require(rgba(element))
        #expect(image.width == 400 * image.scale)
        let height = image.height / image.scale
        #expect(height >= 24 + 12, "a 12-point padding round an icon, \(height) points high")
        let middle = image.height / 2
        let border = image.alpha(x: 0, y: middle), fill = image.alpha(x: image.width / 2, y: 2 * image.scale)
        #expect(fill > 0.05 && fill < 0.2, "the frame's fill: \(fill)")
        #expect(border > fill + 0.15 && border < 0.6, "the frame's border: \(border) against its fill \(fill)")
        let corner = image.alpha(x: 0, y: 0)
        #expect(corner < fill, "the frame's rounded corner: \(corner)")
        let icon = image.opaque(minimumAlpha: 0.8)
        #expect(icon.count >= 20 * image.scale * image.scale, "the icon's opaque pixels: \(icon.count)")
        // All within the icon's place: the leading 12-point padding, a
        // symbol about a line high.
        #expect(icon.allSatisfy { $0.x >= 12 * image.scale && $0.x < 40 * image.scale }, "the icon's place")
        let tone = image.meanColor(of: icon)
        if program.contains("info") {
            #expect(tone.blue > tone.red + 0.3 && tone.blue > tone.green, "an info icon is blue: \(tone)")
        } else {
            #expect(abs(tone.red - tone.blue) < 0.1 && abs(tone.red - tone.green) < 0.1, "a neutral icon is gray: \(tone)")
        }
    }
}

/// An ImageRenderer picture at 400 points wide, redrawn into known 8-bit
/// premultiplied RGBA so its pixels can be read.
private struct RGBA {
    let width: Int, height: Int, scale: Int
    let bytes: [UInt8]

    func alpha(x: Int, y: Int) -> Double {
        guard x >= 0, y >= 0, x < width, y < height else { return 0 }
        return Double(bytes[(y * width + x) * 4 + 3]) / 255
    }

    func opaque(minimumAlpha: Double) -> [(x: Int, y: Int)] {
        var found: [(x: Int, y: Int)] = []
        for y in 0..<height {
            for x in 0..<width where alpha(x: x, y: y) >= minimumAlpha { found.append((x, y)) }
        }
        return found
    }

    /// The unpremultiplied mean colour of `points`.
    func meanColor(of points: [(x: Int, y: Int)]) -> (red: Double, green: Double, blue: Double) {
        var red = 0.0, green = 0.0, blue = 0.0
        for point in points {
            let at = (point.y * width + point.x) * 4
            let alpha = max(Double(bytes[at + 3]), 1)
            red += Double(bytes[at]) / alpha
            green += Double(bytes[at + 1]) / alpha
            blue += Double(bytes[at + 2]) / alpha
        }
        let count = Double(max(points.count, 1))
        return (red / count, green / count, blue / count)
    }
}

@MainActor private func rgba(_ element: Element) -> RGBA? {
    let renderer = ImageRenderer(content: ElementView(element: element))
    renderer.proposedSize = ProposedViewSize(width: 400, height: nil)
    renderer.scale = 2
    guard let image = renderer.cgImage, let space = CGColorSpace(name: CGColorSpace.sRGB) else { return nil }
    let width = image.width, height = image.height
    var bytes = [UInt8](repeating: 0, count: width * height * 4)
    let drawn = bytes.withUnsafeMutableBytes { buffer -> Bool in
        guard let context = CGContext(data: buffer.baseAddress, width: width, height: height, bitsPerComponent: 8,
                                      bytesPerRow: width * 4, space: space,
                                      bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return false }
        context.draw(image, in: CGRect(x: 0, y: 0, width: width, height: height))
        return true
    }
    return drawn ? RGBA(width: width, height: height, scale: 2, bytes: bytes) : nil
}
