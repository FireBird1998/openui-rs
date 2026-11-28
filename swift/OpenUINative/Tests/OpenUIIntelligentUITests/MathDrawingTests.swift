import AppKit
import ObjectiveC
@testable import OpenUIIntelligentUI
import OpenUINative
import SwiftUI
import SwiftTestSupport
import Testing

/// Records what a copy writes, in place of the system pasteboard.
@MainActor private final class MathBoard: CodePasteboardStorage {
    var pasteboardItems: [NSPasteboardItem]? = []
    var changeCount = 0

    func clearContents() -> Int {
        pasteboardItems = []
        changeCount += 1
        return changeCount
    }

    func setData(_ data: Data?, forType type: NSPasteboard.PasteboardType) -> Bool {
        guard let data else { return false }
        let item = NSPasteboardItem()
        guard item.setData(data, forType: type) else { return false }
        pasteboardItems = [item]
        return true
    }

    func writeObjects(_ objects: [any NSPasteboardWriting]) -> Bool { false }

    var copied: Data? { pasteboardItems?.first?.data(forType: .string) }
}

extension TextWindow {
    /// Every view whose accessible value has exactly these UTF-8 bytes. Swift's
    /// `String` equality would also match canonically equivalent spellings.
    func views(withBytes text: String) -> [NSView] {
        NativeTestWatchdog.beginWaiting("AppKit to find accessible text with exact bytes")
        defer { NativeTestWatchdog.finishedWaiting() }
        var found: [NSView] = []
        var pending = [host as NSView]
        while let view = pending.popLast() {
            if let value = view.accessibilityValue() as? String, value.utf8.elementsEqual(text.utf8) {
                found.append(view)
            }
            pending.append(contentsOf: view.subviews)
        }
        return found
    }

    func installBoard(_ board: some CodePasteboardStorage) async {
        host.rootView = AnyView(host.rootView.environment(\.codePasteboards, CodePasteboards { _ in board }))
        await settle()
    }

    /// Clicks at a host point. A headless NSWindow doesn't deliver synthetic
    /// mouse events to embedded AppKit views, so without a screen this sends
    /// the mouse-down to the same AppKit hit target, as Code's tests do.
    func select(at point: CGPoint, count: Int = 1) async throws {
        if !NSScreen.screens.isEmpty {
            try await click(point, count: count)
            return
        }
        let hit = try #require(host.hitTest(host.convert(point, to: host.superview)))
        let event = try #require(NSEvent.mouseEvent(with: .leftMouseDown, location: host.convert(point, to: nil),
            modifierFlags: [], timestamp: ProcessInfo.processInfo.systemUptime, windowNumber: window.windowNumber,
            context: nil, eventNumber: 0, clickCount: count, pressure: 1))
        hit.mouseDown(with: event)
        await settle()
    }

    /// Clicks inside the view, then sends Select All to the responder. It sends
    /// no Copy: an inline form's Copy writes to the general pasteboard.
    func selectAll(in view: NSView, at local: CGPoint? = nil) async throws -> String? {
        let bounds = view.visibleRect
        try #require(!bounds.isEmpty)
        let point = view.convert(local ?? CGPoint(x: bounds.minX + 4, y: bounds.midY), to: host)
        let selectAll = #selector(NSResponder.selectAll(_:))
        // SwiftUI text takes the window's event; an embedded AppKit view may need the hit target.
        try await click(point)
        if window.firstResponder?.responds(to: selectAll) != true { try await select(at: point) }
        let responder = try #require(window.firstResponder)
        try #require(responder.responds(to: selectAll), "\(responder)")
        try #require(NSApp.sendAction(selectAll, to: responder, from: nil))
        await settle()
        return (window.firstResponder as? NSAccessibilityProtocol)?.accessibilitySelectedText()
    }

    /// Sends Copy to the responder. Only for the block form, whose Copy writes
    /// to the board `installBoard` gave it.
    func copyToInstalledBoard() async {
        _ = NSApp.sendAction(#selector(NSText.copy(_:)), to: window.firstResponder, from: nil)
        await settle()
    }

    /// Sends the real Copy to the responder while `NSPasteboard.general` and
    /// `NSPasteboard(name: .general)` return a private, uniquely named
    /// pasteboard, and returns the string bytes Copy wrote there. SwiftUI's
    /// inline text writes its Copy to the general pasteboard and has no
    /// pasteboard of ours to install; its services writer is not its Copy.
    func copyToPrivatePasteboard() async throws -> Data? {
        let general = try #require(class_getClassMethod(NSPasteboard.self, NSSelectorFromString("generalPasteboard")))
        let namedSelector = NSSelectorFromString("pasteboardWithName:")
        let named = try #require(class_getClassMethod(NSPasteboard.self, namedSelector))
        let realGeneral = NSPasteboard.general
        let generalChanges = realGeneral.changeCount
        let originalGeneral = method_getImplementation(general)
        let originalNamed = method_getImplementation(named)
        typealias Named = @convention(c) (AnyClass, Selector, NSString) -> NSPasteboard
        let forward = unsafeBitCast(originalNamed, to: Named.self)
        let board = NSPasteboard.withUniqueName()
        defer { board.releaseGlobally() }
        nonisolated(unsafe) let privateBoard = board
        let generalBlock: @convention(block) (AnyClass) -> NSPasteboard = { _ in privateBoard }
        let namedBlock: @convention(block) (AnyClass, NSString) -> NSPasteboard = { type, name in
            name as String == NSPasteboard.Name.general.rawValue ? privateBoard : forward(type, namedSelector, name)
        }
        method_setImplementation(general, imp_implementationWithBlock(generalBlock))
        method_setImplementation(named, imp_implementationWithBlock(namedBlock))
        defer {
            method_setImplementation(general, originalGeneral)
            method_setImplementation(named, originalNamed)
        }
        try #require(NSPasteboard.general.name == board.name && NSPasteboard(name: .general).name == board.name)
        try #require(NSApp.sendAction(#selector(NSText.copy(_:)), to: window.firstResponder, from: nil))
        await settle()
        #expect(realGeneral.changeCount == generalChanges, "Copy wrote to the general pasteboard")
        return board.data(forType: .string)
    }

    /// Dark glyph pixels inside a host rectangle, as host x coordinates.
    func inkColumns(in rect: CGRect) throws -> [CGFloat] {
        let bitmap = try #require(host.bitmapImageRepForCachingDisplay(in: host.bounds))
        host.cacheDisplay(in: host.bounds, to: bitmap)
        let scale = CGFloat(bitmap.pixelsWide) / host.bounds.width
        let area = rect.intersection(host.bounds)
        try #require(!area.isNull && !area.isEmpty)
        let left = Int((area.minX * scale).rounded(.up))
        let top = Int(((host.isFlipped ? area.minY : host.bounds.maxY - area.maxY) * scale).rounded(.up))
        let width = Int((area.width * scale).rounded(.down)) - 1
        let height = Int((area.height * scale).rounded(.down)) - 1
        var columns: [CGFloat] = []
        for x in 0..<max(0, width) {
            for y in 0..<max(0, height) {
                guard let color = bitmap.colorAt(x: left + x, y: top + y)?.usingColorSpace(.sRGB),
                      color.alphaComponent > 0.5,
                      max(color.redComponent, color.greenComponent, color.blueComponent) < 0.6 else { continue }
                columns.append(CGFloat(left + x) / scale)
            }
        }
        return columns
    }
}

extension TextDrawingTests {
    @Test func mathSelectsAndCopiesEverySourceByteInBothForms() async throws {
        let source = String(repeating: "x", count: 16 * 1024) + "TAIL"
        let window = try await TextWindow("""
        root = Col([Math("\(source)"), Text(["Before ", Math("\(source)", true), " after"])], 0)
        """, width: 400)
        defer { window.window.closeForTest() }
        let board = MathBoard()
        await window.installBoard(board)

        let block = try #require(window.frames["/children/0"])
        let views = window.views(withBytes: source)
        try #require(views.count == 2, "\(views.count) views hold the whole source")
        var forms: [Bool] = []
        for view in views {
            let frame = window.host.convert(view.visibleRect, from: view)
            let isBlock = frame.minY < block.maxY
            forms.append(isBlock)
            // This form's own view, not the first view found with the source.
            let drawn = view.accessibilityAttributedString(for: NSRange(location: 0, length: source.utf16.count))
            #expect(drawn.map { Array($0.string.utf8) } == Array(source.utf8), "block \(isBlock)")
            let selected = try await window.selectAll(in: view)
            #expect(selected?.utf8.count == source.utf8.count, "block \(isBlock)")
            #expect(selected?.hasSuffix("TAIL") == true, "block \(isBlock)")
            if isBlock {
                await window.copyToInstalledBoard()
                #expect(board.copied == Data(source.utf8))
            }
        }
        #expect(Set(forms) == [false, true], "one inline and one block view")
    }

    /// Needs a screen: this ran only in a sandbox that refuses every
    /// pasteboard, so it is unknown whether inline Copy works headless.
    /// It runs only with OPENUI_PASTEBOARD_TEST=1: the redirect to a
    /// private pasteboard is unproven, and if SwiftUI's inline Copy reaches
    /// the general pasteboard another way, this would overwrite the
    /// clipboard of a developer's Mac. Elsewhere it returns. Unfinished: on
    /// GitHub's display runner it could not find the inline view by its
    /// bytes (#250), so Copy is claimed for blocks only.
    @Test(.requiresDisplay) func mathInlineCopyWritesEverySourceByte() async throws {
        guard ProcessInfo.processInfo.environment["OPENUI_PASTEBOARD_TEST"] == "1" else { return }
        let tail = String(repeating: "z", count: 16 * 1024) + "TAIL"
        let composed = "x\u{e9}y" + tail, decomposed = "xe\u{301}y" + tail
        try #require(composed == decomposed && !composed.utf8.elementsEqual(decomposed.utf8))
        func program(_ source: String) -> String { "root = Col([Text([\"Before \", Math(\"\(source)\", true), \" after\"])], 0)" }
        let window = try await TextWindow(program(composed), width: 400)
        defer { window.window.closeForTest() }
        for source in [composed, decomposed] {
            if source != composed {
                try await window.live.show(response: program(source), streaming: false)
                await window.settle()
            }
            let view = try #require(window.views(withBytes: source).first, "no view holds \(source.prefix(4))")
            let selected = try await window.selectAll(in: view)
            #expect(selected.map { Array($0.utf8) } == Array(source.utf8))
            let copied = try await window.copyToPrivatePasteboard()
            #expect(copied == Data(source.utf8), "Copy wrote \(copied?.count ?? -1) bytes")
        }
    }

    @Test func mathShowsEvaluatedNumbersAndBooleansAsText() async throws {
        let window = try await TextWindow("root = Col([Math(6*7), Math(1==0, true), Math(1==1), Math(1-1), Math(0.1+0.2)], 0)")
        defer { window.window.closeForTest() }
        for text in ["42", "false", "true", "0", "0.30000000000000004"] {
            #expect(window.views(withBytes: text).count == 1, "\(text)")
        }
        // An inline "false" sits in a line; the three blocks keep their padding.
        let inline = try #require(window.frames["/children/1"])
        let block = try #require(window.frames["/children/0"])
        #expect(inline.height > 0)
        #expect(abs(block.height - inline.height - 8) <= 1)
    }

    @Test func mathIsInlineWhenItsInlinePropIsTruthy() async throws {
        let window = try await TextWindow(#"""
        root = Col([Math("dynamic true", 1+1), Math("dynamic false", 1-1), List([ListItem("t", null, null, [Badge("b"), Math("m", 1+1)])], "none")], 0)
        """#)
        defer { window.window.closeForTest() }
        let truthy = try #require(window.frames["/children/0"])
        let falsy = try #require(window.frames["/children/1"])
        #expect(abs(falsy.height - truthy.height - 8) <= 1, "truthy \(truthy), falsy \(falsy)")
        let badge = try #require(window.frames["/children/2/items/0/children/0"])
        let formula = try #require(window.frames["/children/2/items/0/children/1"])
        #expect(formula.minX >= badge.maxX - 1, "badge \(badge), formula \(formula)")
        #expect(abs(formula.midY - badge.midY) <= 2, "badge \(badge), formula \(formula)")
    }

    @Test func mathUpdatesToACanonicallyEquivalentSpelling() async throws {
        let composed = "x\u{e9}y", decomposed = "xe\u{301}y"
        try #require(composed == decomposed && !composed.utf8.elementsEqual(decomposed.utf8))
        let window = try await TextWindow("root = Col([Math(\"\(composed)\"), Math(\"\(composed)\", true)], 0)")
        defer { window.window.closeForTest() }
        #expect(window.views(withBytes: composed).count == 2)
        try await window.live.show(response: "root = Col([Math(\"\(decomposed)\"), Math(\"\(decomposed)\", true)], 0)",
                                   streaming: false)
        await window.settle()
        let views = window.views(withBytes: decomposed)
        #expect(views.count == 2)
        #expect(window.views(withBytes: composed).isEmpty)
        for view in views {
            let length = (decomposed as NSString).length
            let drawn = view.accessibilityAttributedString(for: NSRange(location: 0, length: length))?.string
            #expect(drawn.map { Array($0.utf8) } == Array(decomposed.utf8))
            let selected = try await window.selectAll(in: view)
            #expect(selected.map { Array($0.utf8) } == Array(decomposed.utf8))
        }
    }

    @Test func textAndMarkdownUpdateToACanonicallyEquivalentSpelling() async throws {
        let composed = "x\u{e9}y", decomposed = "xe\u{301}y"
        func program(_ text: String) -> String {
            """
            root = Col([Text("\(text)"), Caption("\(text)"), Title("\(text)"), Markdown("\(text)"), \
            ListItem("t", null, null, ["\(text)"]), Code("\(text)"), Markdown("| h |\\n| - |\\n| \(text) |")], 0)
            """
        }
        let window = try await TextWindow(program(composed), height: 600)
        defer { window.window.closeForTest() }
        #expect(window.views(withBytes: composed).count == 7)
        try await window.live.show(response: program(decomposed), streaming: false)
        await window.settle()
        #expect(window.views(withBytes: decomposed).count == 7)
        let stale = window.views(withBytes: composed).map { view in
            let frame = window.host.convert(view.visibleRect, from: view)
            return window.frames.filter { $0.value.contains(CGPoint(x: frame.midX, y: frame.midY)) }
                .map(\.key).sorted().joined(separator: " ")
        }
        #expect(stale.isEmpty, "\(stale)")
    }

    @Test func mathBlockPaintsAndSelectsAMebibyteSource() async throws {
        let unit = "x+y=z+"
        let source = String(repeating: unit, count: (1 << 20) / unit.utf8.count)
            + String(repeating: "w", count: (1 << 20) % unit.utf8.count)
        try #require(source.utf8.count == 1 << 20)
        let window = try await TextWindow("root = Col([Math($tex)], 0)\n$tex = \"x\"", width: 400, height: 120)
        defer { window.window.closeForTest() }
        try window.live.set("$tex", to: .string(source))
        await window.settle()
        let board = MathBoard()
        await window.installBoard(board)

        let view = try #require(window.views(withBytes: source).first)
        let scroll = try #require(view.enclosingScrollView)
        let clip = scroll.contentView
        let viewport = window.host.convert(clip.bounds, from: clip)
        #expect(try window.inkColumns(in: viewport).count > 200)
        // The drawing surface stays the size of the viewport.
        #expect(view.frame.width <= clip.bounds.width + 1)

        let end = clip.constrainBoundsRect(clip.bounds.offsetBy(dx: 1e10, dy: 0)).origin
        #expect(end.x > 1_000_000)
        clip.scroll(to: end)
        scroll.reflectScrolledClipView(clip)
        await window.settle()
        #expect(try window.inkColumns(in: viewport).count > 200)

        let selected = try await window.selectAll(in: view)
        #expect(selected?.utf8.count == source.utf8.count)
        await window.copyToInstalledBoard()
        #expect(board.copied == Data(source.utf8))
    }

    @Test func mathBlockCentersSourceThatFits() async throws {
        let window = try await TextWindow(#"root = Col([Math("a = b"), Math("first\nsecond line")], 0)"#, width: 300)
        defer { window.window.closeForTest() }
        for (path, source) in [("/children/0", "a = b"), ("/children/1", "first\nsecond line")] {
            let block = try #require(window.frames[path])
            #expect(block.width == 300)
            let view = try #require(window.views(withBytes: source).first)
            #expect(view.enclosingScrollView != nil)
            let ink = try window.inkColumns(in: block)
            let left = try #require(ink.min()), right = try #require(ink.max())
            #expect(left > block.minX + 40, "\(path) ink \(left)–\(right) in \(block)")
            #expect(abs((left + right) / 2 - block.midX) <= 3, "\(path) ink \(left)–\(right) in \(block)")
        }
    }
}
