import AppKit
import Foundation
@testable import OpenUINative
import SwiftUI
import Testing

// #282: the layout containers drawn as deep as the core admits them.

private func read(_ file: String) throws -> String {
    var repository = URL(fileURLWithPath: #filePath)
    for _ in 0..<5 { repository.deleteLastPathComponent() }
    return try String(contentsOf: repository.appendingPathComponent(file), encoding: .utf8)
}

/// The deepest element tree the core admits at its default depth limit
/// (256 levels): each element is a call and its children list, two levels,
/// so 128 elements. 128 containers with nothing in the innermost, or 127
/// around a TextContent.
private let deepest = 128

/// `levels` containers, each holding the next in its children; the innermost
/// holds a TextContent when `leaf`, or nothing.
private func chain(_ levels: Int, _ kind: String, leaf: Bool) -> String {
    var open = "", close = ""
    for i in 0..<levels {
        let (o, c) = container(kind, i)
        open += o
        close = c + close
    }
    return "root = " + open + (leaf ? #"TextContent("leaf")"# : "") + close
}

/// Level `i` of a chain of `kind`: "Card", "Stack", or "mixed", which cycles
/// through every Card variant and Stack shape, the row stacks wrapping or not
/// and justified so each spacer branch is drawn.
private func container(_ kind: String, _ i: Int) -> (open: String, close: String) {
    switch (kind, i % 6) {
    case ("Card", _): ("Card([", "])")
    case ("Stack", _): ("Stack([", "])")
    case (_, 0): ("Card([", "])")
    case (_, 1): ("Stack([", #"], "row", "s", "center", "between")"#)
    case (_, 2): ("Card([", #"], "sunk")"#)
    case (_, 3): ("Stack([", #"], "row", "xs", "start", "start", true)"#)
    case (_, 4): ("Card([", #"], "clear", "row", "none", "baseline", "evenly")"#)
    default: ("Stack([", #"], "column", "l", "stretch")"#)
    }
}

@MainActor private func parsed(_ program: String) async throws -> ParseResult {
    let core = Core()
    let library = try await core.library(schema: read("conformance/imported/schemas/react-ui.json"))
    return try await core.parseOneShot(program, library: library).result
}

private let kinds = ["Card", "Stack", "mixed"]

@Suite @MainActor struct NestingDrawingTests {
    /// 128 elements is what the core admits; one more and the innermost is cut.
    @Test(arguments: kinds, [false, true])
    func theCoreAdmitsExactly128NestedElements(_ kind: String, _ leaf: Bool) async throws {
        let containers = leaf ? deepest - 1 : deepest
        #expect(!(try await parsed(chain(containers, kind, leaf: leaf))).depthLimited)
        #expect(try await parsed(chain(containers + 1, kind, leaf: leaf)).depthLimited)
    }

    /// Each chain drawn at the deepest nesting, with every level drawn and
    /// none falling back. Unscrolled, it is drawn as wide as it needs (a card
    /// takes 32 points of width a level, and a lazy stack with no width left
    /// draws nothing). Scrolled, it is a 640 by 480 scroll view in a hosting
    /// view in an off-screen window (ImageRenderer leaves a scroll view's
    /// content out), scrolled to the centre of the content, where the
    /// innermost element is.
    ///
    /// Where the innermost element draws something (the TextContent, or an
    /// empty Card's box), the picture changes when only that element is
    /// hidden: it was painted, not only built. ImageRenderer paints no
    /// TextContent straight inside a plain Stack at any depth, even one
    /// (Stack's lazy column), so for a leaf in a plain Stack that check is
    /// made on the scrolled hosting view, which paints it.
    // Opens a borderless window far off screen for the scrolled case, so it
    // needs a display (#440).
    @Test(.requiresDisplay, arguments: kinds, [(false, false), (true, false), (false, true), (true, true)])
    func layoutContainersDrawAtTheDeepestNesting(_ kind: String, _ shape: (leaf: Bool, scrolled: Bool)) async throws {
        let containers = shape.leaf ? deepest - 1 : deepest
        let result = try await parsed(chain(containers, kind, leaf: shape.leaf))
        #expect(!result.depthLimited)
        let root = try #require(result.root)
        let innermost = String(repeating: "/children/0", count: deepest - 1)
        /// The tree's pixels, with the innermost element hidden (laid out but
        /// not painted) when `hidingInnermost`.
        func draw(_ asked: Asked, hidingInnermost: Bool) async throws -> Data {
            let drawing = ElementDrawing(chrome: { view, element, path in
                asked.chromed.append(element.typeName)
                asked.components.append(path)
                return hidingInnermost && path == innermost ? AnyView(view.hidden()) : view
            }, fallback: { element, _ in
                asked.fallbacks.append(element.typeName)
                return AnyView(EmptyView())
            })
            // The padding gives the empty Stack chain, which has no size, a picture.
            let tree = ElementView(element: root).environment(\.elementDrawing, drawing).padding(1)
            if shape.scrolled {
                // In a window, far off screen, as LargeDataTests does: with
                // no window the scroll view lays none of its content out.
                _ = NSApplication.shared
                let host = NSHostingView(rootView: ScrollView([.vertical, .horizontal]) { tree }
                    .defaultScrollAnchor(.center))
                let window = NSWindow(contentRect: NSRect(x: -20000, y: -20000, width: 640, height: 480),
                                      styleMask: [.borderless], backing: .buffered, defer: false)
                window.isReleasedWhenClosed = false
                window.contentView = host
                window.orderFrontRegardless()
                defer { window.close() }
                await layoutOnMainQueue(host)
                // Scrolled to the centre by hand, so the picture does not
                // rest on when the anchor is applied.
                let scroll = try #require(scrollView(in: host))
                let document = try #require(scroll.documentView).frame
                #expect(document.width > 0 && document.height > 0, "the content laid out: \(document)")
                scroll.contentView.scroll(to: NSPoint(x: max(0, document.midX - 320), y: max(0, document.midY - 240)))
                scroll.reflectScrolledClipView(scroll.contentView)
                await layoutOnMainQueue(host)
                await layoutOnMainQueue(host)
                return try capture(host)
            } else {
                let renderer = ImageRenderer(content: tree)
                renderer.proposedSize = ProposedViewSize(width: CGFloat(deepest * 32 + 200), height: nil)
                let image = try #require(renderer.cgImage)
                #expect(image.width > 0 && image.height > 0)
                return try #require(image.dataProvider?.data) as Data
            }
        }
        let asked = Asked()
        let drawn = try await draw(asked, hidingInnermost: false)
        #expect(asked.fallbacks.isEmpty)
        // Every level was drawn, down to the innermost.
        let levels = (0..<deepest).map { $0 == 0 ? ElementPath.root : String(repeating: "/children/0", count: $0) }
        #expect(Set(asked.components) == Set(levels))
        #expect(asked.chromed.last == (shape.leaf ? "TextContent" : String(container(kind, deepest - 1).open.dropLast(2))))
        // An empty innermost Stack has nothing to paint.
        let innermostContainerIsCard = container(kind, containers - 1).open.hasPrefix("Card")
        if shape.leaf ? shape.scrolled || innermostContainerIsCard : innermostContainerIsCard {
            let hidden = Asked()
            let hiddenDrawn = try await draw(hidden, hidingInnermost: true)
            #expect(drawn != hiddenDrawn, "the innermost \(asked.chromed.last ?? "") was not painted")
            #expect(hidden.fallbacks.isEmpty)
        }
    }
}

/// The hosting view's pixels.
@MainActor private func capture(_ host: NSView) throws -> Data {
    let bitmap = try #require(host.bitmapImageRepForCachingDisplay(in: host.bounds))
    host.cacheDisplay(in: host.bounds, to: bitmap)
    #expect(bitmap.pixelsWide > 0 && bitmap.pixelsHigh > 0)
    let bytes = try #require(bitmap.bitmapData)
    return Data(bytes: bytes, count: bitmap.bytesPerRow * bitmap.pixelsHigh)
}

/// The AppKit scroll view SwiftUI's ScrollView is drawn with.
@MainActor private func scrollView(in view: NSView) -> NSScrollView? {
    if let scroll = view as? NSScrollView { return scroll }
    for subview in view.subviews {
        if let scroll = scrollView(in: subview) { return scroll }
    }
    return nil
}
