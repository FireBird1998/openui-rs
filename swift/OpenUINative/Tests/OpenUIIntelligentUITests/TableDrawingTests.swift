// Table drawn in an off-screen window: what each cell shows, where its text
// sits, which rows are drawn, and what a click outside the table reaches.
import AppKit
import WebKit
@testable import OpenUIIntelligentUI
import OpenUINative
import SwiftUI
import SwiftTestSupport
import Testing

@Suite(.serialized, NativeTestWatchdog()) @MainActor struct TableDrawingTests {
    private func frame(of label: String, in window: TextWindow) throws -> CGRect {
        let view = try window.textView(label)
        return window.host.convert(view.bounds, from: view)
    }

    @Test func textNumberAndComponentCellsEachDraw() async throws {
        let window = try await TextWindow(#"""
        root = Col([Table(["Name", "Score", "Tag"], [["**Ada**", 1234.5678, Badge("lead")], ["Grace", 7, Badge("new")]])], 0, "start")
        """#, width: 420)
        defer { window.window.closeForTest() }
        let bold = try window.attributed("Ada")
        let font = try #require(bold.attribute(.font, at: 0, effectiveRange: nil) as? NSFont)
        let weight = (CTFontCopyVariation(font) as? [UInt32: NSNumber])?[0x77676874]?.intValue ?? 400
        #expect(weight > 400, "Markdown in a text cell is drawn: **Ada** is strong")
        #expect(font.pointSize == 14)
        _ = try window.textView("Grace")
        _ = try window.textView("1,234.57")
        _ = try window.textView("7")
        #expect(throws: (any Error).self) { try window.textView("1234.5678") }
        // Each component is at its own path, inside its row.
        let table = try #require(window.frames["/children/0"])
        let lead = try #require(window.frames["/children/0/rows/0/2"])
        let new = try #require(window.frames["/children/0/rows/1/2"])
        #expect(table.contains(lead) && table.contains(new))
        #expect(new.minY > lead.maxY)
        #expect(abs(lead.minX - new.minX) <= 1)
        let tag = try frame(of: "Tag", in: window)
        #expect(abs(lead.minX - tag.minX) <= 1, "A column of components aligns left")
        let ada = try frame(of: "Ada", in: window)
        #expect(abs(lead.midY - ada.midY) <= 1, "Cells share their row's middle")
    }

    @Test func columnsAlignByUpstreamsRuleIgnoringEmptyMarkers() async throws {
        let window = try await TextWindow(#"""
        root = Col([Table(["Count", "Price", "Word", "Blank", "Mixed"], [[1, "$1.2k", "alpha", "n/a", 5], ["—", "45%", "beta", "-", "x"], [null, "", "gamma", "", 6], ["N/A", " – ", "delta", null, 7]])], 0, "start")
        """#, width: 620)
        defer { window.window.closeForTest() }
        func edges(_ header: String, _ cell: String) throws -> (CGRect, CGRect) {
            (try frame(of: header, in: window), try frame(of: cell, in: window))
        }
        for (header, cell) in [("Count", "1"), ("Price", "$1.2k"), ("Price", "45%")] {
            let (head, body) = try edges(header, cell)
            #expect(abs(head.maxX - body.maxX) <= 1, "\(header) aligns right, header too")
        }
        let (count, one) = try edges("Count", "1")
        #expect(one.minX > count.minX + 4, "A short number sits at the right edge")
        for (header, cell) in [("Word", "alpha"), ("Blank", "n/a"), ("Mixed", "x"), ("Mixed", "5")] {
            let (head, body) = try edges(header, cell)
            #expect(abs(head.minX - body.minX) <= 1, "\(header) aligns left")
        }
        let marker = try frame(of: "—", in: window)
        #expect(abs(marker.maxX - count.maxX) <= 1, "An ignored marker still draws, aligned with its column")
    }

    @Test func rowsThatAreNotListsAreDroppedAndExtraCellsAreNotDrawn() async throws {
        let window = try await TextWindow(#"""
        root = Col([Table(["A", "B"], rows)], 0, "start")
        rows = [["a1", "b1", "extra"], "loose", 42, ["a2"], ["a3", "b3"]]
        """#, width: 320)
        defer { window.window.closeForTest() }
        #expect(throws: (any Error).self) { try window.textView("extra") }
        #expect(throws: (any Error).self) { try window.textView("loose") }
        #expect(throws: (any Error).self) { try window.textView("42") }
        let a1 = try frame(of: "a1", in: window)
        let a2 = try frame(of: "a2", in: window)
        let a3 = try frame(of: "a3", in: window)
        // The dropped rows take no space: a2 follows a1 as a3 follows a2.
        #expect(abs((a2.midY - a1.midY) - (a3.midY - a2.midY)) <= 1)
        let b1 = try frame(of: "b1", in: window)
        let b3 = try frame(of: "b3", in: window)
        #expect(abs(b1.minX - b3.minX) <= 1)
        let table = try #require(window.frames["/children/0"])
        #expect(table.maxY - a3.maxY < a3.minY - a2.minY, "Nothing is drawn below the last row")
    }

    @Test func anOverflowingComponentCellCannotBeClickedOutsideTheTable() async throws {
        // The Badge reports 20 points and draws a 100-point button.
        let window = try await TextWindow("""
        root = Col([Grid([Table(["A"], [[Badge("x")]]), tall], 2, null, 0)], 0, "start")
        tall = Box([], null, null, null, "red", null, null, 5, 100)
        """, overflow: "Badge", width: 160)
        defer { window.window.closeForTest() }
        let table = try #require(window.frames["/children/0/children/0"])
        let cell = try #require(window.frames["/children/0/children/0/rows/0/0"])
        // Click empty space beside the table, past the painted 5-point sibling,
        // where only the overflowing button could take the click.
        let outside = CGPoint(x: table.maxX + 20, y: cell.midY)
        let sibling = try #require(window.frames["/children/0/children/1"])
        try #require(!sibling.contains(outside) && !table.contains(outside))
        try #require(cell.minX + 100 > outside.x + 4, "The button must cover the outside point")
        try await window.click(outside)
        #expect(window.hits == 0)
        try await window.click(CGPoint(x: cell.minX + 4, y: cell.midY))
        #expect(window.hits == 1)
    }

    @Test func aWideTableScrollsSidewaysInsideItsFrame() async throws {
        let columns = (0..<8).map { "\"Column \($0)\"" }.joined(separator: ", ")
        let cells = (0..<8).map { "\"cell \($0) wide text\"" }.joined(separator: ", ")
        let window = try await TextWindow("root = Col([Table([\(columns)], [[\(cells)]])], 0, \"start\")", width: 300)
        defer { window.window.closeForTest() }
        let first = try window.textView("cell 0 wide text")
        let scroll = try #require(first.enclosingScrollView)
        let document = try #require(scroll.documentView)
        let table = try #require(window.frames["/children/0"])
        #expect(abs(table.width - 300) <= 1, "The table keeps to the width it is given")
        let farRight = document.bounds.maxX - scroll.contentSize.width
        try #require(farRight > 0, "Eight columns are wider than 300 points")
        let last = try frame(of: "cell 7 wide text", in: window)
        #expect(last.minX > table.maxX)
        scroll.contentView.scroll(to: CGPoint(x: farRight, y: scroll.contentView.bounds.minY))
        scroll.reflectScrolledClipView(scroll.contentView)
        await window.settle()
        let scrolled = try frame(of: "cell 7 wide text", in: window)
        #expect(scrolled.maxX <= table.maxX && scrolled.minX >= table.minX)
    }

    @Test func onlyRowsInTheViewportAreMounted() async throws {
        let rows = (0..<200).map { "[\"Row \($0)\", \($0)]" }.joined(separator: ", ")
        let window = try await TextWindow("root = Col([Table([\"Key\", \"Value\"], [\(rows)])], 0, \"start\")",
                                          height: 210, scrollable: true)
        defer { window.window.closeForTest() }
        let first = try window.textView("Row 0")
        #expect(throws: (any Error).self) { try window.textView("Row 199") }
        let horizontal = try #require(first.enclosingScrollView)
        let vertical = try #require(horizontal.enclosingScrollView)
        let clip = vertical.contentView
        let document = try #require(vertical.documentView)
        clip.scroll(to: CGPoint(x: clip.bounds.minX, y: document.bounds.maxY - clip.bounds.height))
        vertical.reflectScrolledClipView(clip)
        await window.settle()
        #expect(throws: (any Error).self) { try window.textView("Row 0") }
        let last = try frame(of: "Row 199", in: window)
        #expect(window.host.convert(clip.bounds, from: clip).contains(CGPoint(x: last.midX, y: last.midY)))
        let value = try frame(of: "199", in: window)
        #expect(abs(value.midY - last.midY) <= 1)
    }

    @Test func aMarkdownHeaderShowsItsTextAsItIs() async throws {
        let window = try await TextWindow(#"root = Col([Table(["**x**"], [["**y**"]])], 0, "start")"#)
        defer { window.window.closeForTest() }
        _ = try window.textView("**x**")
        _ = try window.textView("y")
        #expect(throws: (any Error).self) { try window.textView("**y**") }
    }

    /// Between two component cells of adjacent rows: the padding below one,
    /// the divider, and the padding above the next. A 300-point window is compact.
    private static let componentGap = 2 * DataTableStyle(compact: true).padding(header: false) + 1

    private func settledFrames(_ paths: [String], in window: CollectionWindow) async throws -> [CGRect] {
        let frames = try paths.map { try window.rect($0) }
        for _ in 0..<3 { await window.settle() }
        let again = try paths.map { try window.rect($0) }
        #expect(again == frames, "Rows keep changing after they settle")
        return again
    }

    @Test func componentRowsTakeTheirComponentsSizeOnceMounted() async throws {
        let window = try await CollectionWindow("""
        root = Col([Table(["Name", "Swatch"], [["first", tall], ["second", tall]])], 0, "start")
        tall = Box([], null, null, null, "red", null, null, 30, 60)
        """, width: 300, height: 260)
        defer { window.window.closeForTest() }
        let paths = ["/children/0", "/children/0/rows/0/1", "/children/0/rows/1/1"]
        _ = try await window.waitForLayout("the component rows to take their height", for: .seconds(2)) {
            let first = try window.rect(paths[1]), second = try window.rect(paths[2])
            return abs(second.minY - first.maxY - Self.componentGap) <= 1
        }
        let frames = try await settledFrames(paths, in: window)
        let (table, first, second) = (frames[0], frames[1], frames[2])
        #expect(first.size == CGSize(width: 30, height: 60))
        #expect(table.contains(first) && table.contains(second))
        #expect(abs(second.minY - first.maxY - Self.componentGap) <= 1, "\(second.minY - first.maxY)")
    }

    @Test func aComponentRowFirstMountedByScrollingTakesItsSize() async throws {
        let text = (0..<60).map { "[\"Row \($0)\", \"-\"]" }.joined(separator: ", ")
        let window = try await CollectionWindow("""
        root = Col([Table(["Name", "Swatch"], [\(text), ["first", tall], ["second", tall]])], 0, "start")
        tall = Box([], null, null, null, "red", null, null, 30, 60)
        """, width: 300, height: 200, scrollable: true)
        defer { window.window.closeForTest() }
        let paths = ["/children/0/rows/60/1", "/children/0/rows/61/1"]
        #expect(window.frame(at: paths[0]) == nil, "The component rows start out of view")
        var pending = [window.host as NSView]
        var vertical: NSScrollView?
        while let view = pending.popLast() {
            // The window's own scroll view, not the table's sideways one.
            if let scroll = view as? NSScrollView, scroll.enclosingScrollView == nil { vertical = scroll }
            pending.append(contentsOf: view.subviews)
        }
        let outer = try #require(vertical)
        let clip = outer.contentView
        let document = try #require(outer.documentView)
        clip.scroll(to: CGPoint(x: clip.bounds.minX, y: document.bounds.maxY - clip.bounds.height))
        outer.reflectScrolledClipView(clip)
        _ = try await window.waitForLayout("the scrolled-in component rows to take their height", for: .seconds(2)) {
            guard let first = window.frame(at: paths[0]), let second = window.frame(at: paths[1]) else { return false }
            return abs(second.minY - first.maxY - Self.componentGap) <= 1
        }
        let frames = try await settledFrames(paths, in: window)
        #expect(frames[0].size == CGSize(width: 30, height: 60))
        #expect(abs(frames[1].minY - frames[0].maxY - Self.componentGap) <= 1, "\(frames[1].minY - frames[0].maxY)")
    }

    @MainActor private final class Appearances {
        var count: [String: Int] = [:]
        var live: Set<String> = []
    }

    private func countingCaptions(_ appearances: Appearances) -> @MainActor @Sendable (Element, String) -> AnyView? {
        { element, path in
            guard element.typeName == "Caption" else { return nil }
            return AnyView(Text("caption").onAppear {
                appearances.count[path, default: 0] += 1
                appearances.live.insert(path)
            }.onDisappear { appearances.live.remove(path) })
        }
    }

    @Test func aHostComponentAppearsOncePerCell() async throws {
        let appearances = Appearances()
        let window = try await CollectionWindow("""
        root = Col([Table(["A", "B"], [[Caption("one"), 1], [Caption("two"), 2], ["three", Caption("three")]])], 0, "start")
        """, width: 300, height: 300, component: countingCaptions(appearances))
        defer { window.window.closeForTest() }
        for _ in 0..<3 { await window.settle() }
        #expect(appearances.count == ["/children/0/rows/0/0": 1, "/children/0/rows/1/0": 1, "/children/0/rows/2/1": 1])
    }

    @Test func aLargeTableMountsOnlyTheComponentsInView() async throws {
        let rows = (0..<2_000).map { "[\"Row \($0)\", Caption(\"c\")]" }.joined(separator: ", ")
        let appearances = Appearances()
        let window = try await CollectionWindow("root = Col([Table([\"Key\", \"Tag\"], [\(rows)])], 0, \"start\")",
                                                width: 300, height: 200, scrollable: true,
                                                component: countingCaptions(appearances))
        defer { window.window.closeForTest() }
        for _ in 0..<3 { await window.settle() }
        #expect(appearances.live.count <= 12, "\(appearances.live.count) mounted")
        #expect(appearances.count.count <= 12, "\(appearances.count.count) ever mounted")
        var pending = [window.host as NSView]
        var vertical: NSScrollView?
        while let view = pending.popLast() {
            if let scroll = view as? NSScrollView, (scroll.documentView?.bounds.height ?? 0) > 10_000 { vertical = scroll }
            pending.append(contentsOf: view.subviews)
        }
        let outer = try #require(vertical)
        let clip = outer.contentView
        let document = try #require(outer.documentView)
        clip.scroll(to: CGPoint(x: clip.bounds.minX, y: document.bounds.midY))
        outer.reflectScrolledClipView(clip)
        for _ in 0..<3 { await window.settle() }
        #expect(appearances.live.count <= 12, "\(appearances.live.count) mounted after scrolling")
        #expect(!appearances.live.contains("/children/0/rows/0/1"))
        #expect(appearances.count.values.allSatisfy { $0 == 1 })
    }

    private func webViews(in host: NSView) -> [WKWebView] {
        var views: [WKWebView] = []
        var pending = [host]
        while let view = pending.popLast() {
            if let web = view as? WKWebView { views.append(web) } else { pending.append(contentsOf: view.subviews) }
        }
        return views
    }

    @Test func anHtmlViewCellMountsOneWebView() async throws {
        let window = try await CollectionWindow(#"""
        root = Col([Table(["Page"], [[HtmlView("<p>inside</p>", 120, "Page")]])], 0, "start")
        """#, width: 300, height: 300)
        defer { window.window.closeForTest() }
        try await window.waitForLayout("the cell's web view to mount", for: .seconds(5)) { !webViews(in: window.host).isEmpty }
        for _ in 0..<3 { await window.settle() }
        #expect(webViews(in: window.host).count == 1)
    }

    @Test func anImageCellRequestsItsPhotoOnce() async throws {
        let server = try await PhotoLoopback.start()
        defer { server.stop() }
        let window = try await CollectionWindow("""
        root = Col([Table(["Photo"], [[Image("\(server.url("picture.png"))", "Photo", 1)]])], 0, "start")
        """, width: 300, height: 300, observeProgramDrawing: true)
        defer { window.window.closeForTest() }
        try await window.waitForLayout("the cell's photo request", for: .seconds(5)) {
            server.requests.contains("/picture.png")
        }
        for _ in 0..<3 { await window.settle() }
        #expect(server.requests == ["/picture.png"])
    }
}
