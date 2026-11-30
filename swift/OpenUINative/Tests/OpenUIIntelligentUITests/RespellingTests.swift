import AppKit
@testable import OpenUIIntelligentUI
import OpenUINative
import SwiftUI
import SwiftTestSupport
import Testing

/// Text that changes to a canonically equivalent spelling must change on
/// screen (#287, after #185). Swift's `String` equality treats "xéy" with a
/// composed "é" and "xéy" with "e" and a combining accent as equal, and SwiftUI
/// compares a view's stored text with it, so a view that keeps only the string
/// goes on drawing, selecting and announcing the old bytes.
private let composed = "x\u{e9}y"
private let decomposed = "xe\u{301}y"

/// Every accessible string below a host: the values, labels and titles of the
/// accessibility tree and of the native views.
@MainActor func accessibleStrings(below host: NSView) -> [String] {
    NativeTestWatchdog.beginWaiting("AppKit to list the accessible strings")
    defer { NativeTestWatchdog.finishedWaiting() }
    var strings: [String] = []
    var seen = Set<ObjectIdentifier>()
    var pending: [AnyObject] = [host]
    while let node = pending.popLast() {
        guard seen.insert(ObjectIdentifier(node)).inserted else { continue }
        if let value = (node as? NSAccessibilityProtocol)?.accessibilityValue() as? String { strings.append(value) }
        if let label = node.accessibilityLabel?() { strings.append(label) }
        if let title = node.accessibilityTitle?() { strings.append(title) }
        pending.append(contentsOf: (node.accessibilityChildren?() ?? []).map { $0 as AnyObject })
        if let view = node as? NSView { pending.append(contentsOf: view.subviews) }
    }
    return strings
}

/// The accessible strings below a host that contain these exact UTF-8 bytes,
/// such as a label in "Hide xéy". Swift's `String` search would match either spelling.
@MainActor func strings(holding text: String, below host: NSView) -> [String] {
    let wanted = Array(text.utf8)
    return accessibleStrings(below: host).filter { string in
        let bytes = Array(string.utf8)
        guard bytes.count >= wanted.count else { return false }
        return (0...(bytes.count - wanted.count)).contains { bytes[$0..<($0 + wanted.count)].elementsEqual(wanted) }
    }
}

extension TextWindow {
    /// SwiftUI builds the accessibility tree of non-selectable text only when
    /// accessibility is on, as CollectionWindow sets it.
    func enableAccessibility() async {
        host.rootView = AnyView(host.rootView.environment(\.accessibilityEnabled, true))
        await settle()
    }

    /// Text selection as a host may turn it on around the library. Text the
    /// library does not make selectable itself then has a native view whose
    /// accessible value and selection are its bytes.
    func hostSelectsText() async {
        host.rootView = AnyView(host.rootView.textSelection(.enabled))
        await settle()
    }

    /// Replaces the window's content with a view as a host would mount it,
    /// with accessibility and text selection on.
    func mount(_ view: some View) async {
        host.rootView = AnyView(view.textSelection(.enabled).environment(\.accessibilityEnabled, true))
        await settle()
    }

    /// Every accessible string below the host.
    func accessibleStrings() -> [String] { OpenUIIntelligentUITests.accessibleStrings(below: host) }

    /// The accessible strings that hold these exact UTF-8 bytes.
    func strings(holding text: String) -> [String] { OpenUIIntelligentUITests.strings(holding: text, below: host) }

    /// Shows `program(composed)`, then `program(decomposed)`, and returns the
    /// accessible strings that held the composed bytes before and the
    /// decomposed and composed bytes after.
    func respell(_ program: (String) -> String) async throws -> (before: [String], after: [String], stale: [String]) {
        let before = strings(holding: composed)
        try await live.show(response: program(decomposed), streaming: false)
        #expect(live.errors.map(\.message).isEmpty)
        await settle()
        return (before, strings(holding: decomposed), strings(holding: composed))
    }
}

extension TextDrawingTests {
    @Test func respellingSetupHasTwoDistinctSpellings() throws {
        try #require(composed == decomposed && !composed.utf8.elementsEqual(decomposed.utf8))
    }

    /// The library does not make a bare string selectable; a host can. As
    /// #185 decided, a byte change replaces the native text, so a selection
    /// in the old bytes does not survive into the new ones.
    @Test func aBareLayoutStringUpdatesToACanonicallyEquivalentSpelling() async throws {
        func program(_ text: String) -> String { "root = Col([\"\(text)\", Row([\"\(text)\"])], 0)" }
        let window = try await TextWindow(program(composed))
        defer { window.window.closeForTest() }
        await window.enableAccessibility()
        await window.hostSelectsText()
        let old = try #require(window.views(withBytes: composed).first)
        let oldSelection = try await window.selectAll(in: old)
        #expect(oldSelection.map { Array($0.utf8) } == Array(composed.utf8))
        let counts = try await window.respell(program)
        let kept = (window.window.firstResponder as? NSAccessibilityProtocol)?.accessibilitySelectedText()
        #expect(kept?.isEmpty ?? true, "\(kept.map { Array($0.utf8) } ?? [])")
        #expect(counts.before.count == 2)
        #expect(counts.after.count == 2, "\(counts.after)")
        #expect(counts.stale.isEmpty, "\(counts.stale)")
        let views = window.views(withBytes: decomposed)
        #expect(views.count == 2)
        for view in views {
            let selected = try await window.selectAll(in: view)
            #expect(selected.map { Array($0.utf8) } == Array(decomposed.utf8))
        }
    }

    @Test func aListMarkerUpdatesToACanonicallyEquivalentSpelling() async throws {
        func program(_ text: String) -> String {
            "root = Col([List([ListItem(\"t\", null, \"\(text)\"), ListItem(\"u\", null, \"\(text)\")], null, true)], 0)"
        }
        let window = try await TextWindow(program(composed))
        defer { window.window.closeForTest() }
        await window.enableAccessibility()
        let counts = try await window.respell(program)
        #expect(counts.before.count == 2, "\(counts.before)")
        #expect(counts.after.count == 2, "\(counts.after)")
        #expect(counts.stale.isEmpty, "\(counts.stale)")
        // Both markers are selectable native text with the new bytes.
        #expect(window.views(withBytes: decomposed).count == 2)
    }

    @Test func codeLanguageLabelUpdatesToACanonicallyEquivalentSpelling() async throws {
        func program(_ text: String) -> String { "root = Col([Code(\"let a = 1\", \"\(text)\")], 0)" }
        let window = try await TextWindow(program(composed))
        defer { window.window.closeForTest() }
        await window.enableAccessibility()
        let counts = try await window.respell(program)
        #expect(counts.before.count == 1, "\(counts.before)")
        #expect(counts.after.count == 1, "\(counts.after)")
        #expect(counts.stale.isEmpty, "\(counts.stale)")
        // The label is selectable native text with the new bytes.
        #expect(window.views(withBytes: decomposed).count == 1)
    }

    /// The empty placeholder and a photo loaded from the loopback fixture,
    /// which listens only on 127.0.0.1, so no request leaves the machine. The
    /// photo is drawn from its one request before and after the respelling,
    /// so the label observed is the loaded photo's, not the placeholder's that
    /// a failed load falls back to.
    @Test func aPhotoAltUpdatesToACanonicallyEquivalentSpelling() async throws {
        let server = try await PhotoLoopback.start()
        defer { server.stop() }
        let source = server.url("picture")
        try #require(URL(string: source)?.host() == "127.0.0.1")
        func program(_ text: String) -> String {
            "root = Col([Image(\"\", \"  \(text)  \"), Image(\"\(source)\", \"\(text)\", 2)], 0)"
        }
        let window = try await CollectionWindow(program(composed), width: 120, height: 220, observeProgramDrawing: true)
        defer { window.window.closeForTest() }
        let budget = PhotoBudget.inWindow(window.window)
        // A loaded raster is charged to the window's budget only while the photo view holds it.
        func drawsThePhoto() -> Bool { server.requests == ["/picture"] && budget.active == 0 && budget.charged > 0 }
        try await waitForCollectionEvent("the loopback photo to load and draw", untilObserved: drawsThePhoto)
        let before = strings(holding: composed, below: window.host)
        try await window.live.show(response: program(decomposed), streaming: false)
        #expect(window.live.errors.map(\.message).isEmpty)
        try await window.waitForProgramDrawing()
        try await waitForCollectionEvent("the respelled labels") {
            strings(holding: decomposed, below: window.host).count == 2
        }
        #expect(before.count == 2, "\(before)")
        #expect(strings(holding: decomposed, below: window.host).count == 2)
        #expect(strings(holding: composed, below: window.host).isEmpty)
        // The same photo is still drawn, from the one request.
        #expect(drawsThePhoto(), "\(server.requests), active \(budget.active), charged \(budget.charged)")
    }

    /// Swift Charts' axis labels have no accessible text, and the system font
    /// draws both spellings with the same glyph, so only the legend is observed.
    @Test func cartesianChartLegendUpdatesToACanonicallyEquivalentSpelling() async throws {
        func program(_ text: String) -> String {
            "root = Col([Chart(\"bar\", [{x: \"\(text)\", a: 1, \"\(text)\": 2}], \"x\")], 0)"
        }
        let window = try await TextWindow(program(composed), width: 500)
        defer { window.window.closeForTest() }
        await window.enableAccessibility()
        let counts = try await window.respell(program)
        #expect(counts.before.map { Array($0.utf8) } == [Array("Hide \(composed)".utf8)])
        #expect(counts.after.map { Array($0.utf8) } == [Array("Hide \(decomposed)".utf8)])
        #expect(counts.stale.isEmpty, "\(counts.stale)")
    }

    @Test func polarChartLegendUpdatesToACanonicallyEquivalentSpelling() async throws {
        func program(_ text: String) -> String {
            "root = Col([Chart(\"pie\", [{label: \"\(text)\", value: 1}, {label: \"b\", value: 2}])], 0)"
        }
        let window = try await TextWindow(program(composed), width: 500, height: 500)
        defer { window.window.closeForTest() }
        await window.enableAccessibility()
        let counts = try await window.respell(program)
        #expect(counts.before.map { Array($0.utf8) } == [Array("Hide \(composed), 33.3%".utf8)])
        #expect(counts.after.map { Array($0.utf8) } == [Array("Hide \(decomposed), 33.3%".utf8)])
        #expect(counts.stale.isEmpty, "\(counts.stale)")
    }

    /// A tooltip shows while the pointer hovers, so it is mounted as a host
    /// would draw it rather than hovered.
    @Test func aChartTooltipUpdatesToACanonicallyEquivalentSpelling() async throws {
        let window = try await TextWindow("root = Col([], 0)")
        defer { window.window.closeForTest() }
        await window.mount(ChartTooltip(text: "\(composed): 1"))
        #expect(window.views(withBytes: "\(composed): 1").count == 1)
        await window.mount(ChartTooltip(text: "\(decomposed): 1"))
        #expect(window.views(withBytes: "\(decomposed): 1").count == 1)
        #expect(window.views(withBytes: "\(composed): 1").isEmpty)
    }

    @Test func popoverTriggerUpdatesToACanonicallyEquivalentSpelling() async throws {
        func program(_ text: String) -> String {
            "root = Col([Popover(\"\(text)\", \"c\"), Popover([Text(\"\(text)\")], \"d\")], 0, \"start\")"
        }
        let window = try await TextWindow(program(composed))
        defer { window.window.closeForTest() }
        await window.enableAccessibility()
        let counts = try await window.respell(program)
        // Each trigger is a button labelled with its text.
        #expect(counts.before.count == 2, "\(counts.before)")
        #expect(counts.after.count == 2, "\(counts.after)")
        #expect(counts.stale.isEmpty, "\(counts.stale)")
    }

    /// The panel is mounted as the popover presents it, so no click opens it.
    @Test func popoverPanelUpdatesToACanonicallyEquivalentSpelling() async throws {
        let window = try await TextWindow("root = Col([], 0)")
        defer { window.window.closeForTest() }
        func panel(_ text: String) -> some View {
            PopoverPanel(content: .scalar(.string("\(text) **b**")), path: "/", label: text, limit: 280, close: {})
        }
        await window.mount(panel(composed))
        let before = window.strings(holding: composed)
        await window.mount(panel(decomposed))
        let after = window.strings(holding: decomposed)
        // The panel's label and its first inline text.
        #expect(before.count == 2, "\(before)")
        #expect(after.count == 2, "\(after)")
        #expect(window.strings(holding: composed).isEmpty)
    }

    /// SwiftUI compares a slot's stored items on every update. One item here
    /// has over two thousand formatting runs; were each run to carry the whole
    /// item's bytes for that comparison, comparing two slots would cost the
    /// runs times the bytes. Each byte is carried for comparison once.
    @Test func aPopoverSlotCarriesEachByteForComparisonOnce() throws {
        func slot(_ text: String) -> PopoverSlot {
            let spans = Array(repeating: "\(text) *i*", count: 1024).joined(separator: " ")
            return PopoverSlot(value: .scalar(.string("__\(spans)__")), name: "content", path: "/")
        }
        let composedSlot = slot(composed)
        let items = try #require(composedSlot.inlineItems)
        try #require(items.count == 1)
        let item = try #require(items.first)
        #expect(item.runs.count > 2000)
        let itemBytes = Array(String(item.characters).utf8)
        var carried: [UInt8] = []
        for run in item.runs {
            carried += try #require(run[ExactBytesAttribute.self]).text.utf8
        }
        #expect(carried.count == itemBytes.count, "\(carried.count) bytes carried for an item of \(itemBytes.count)")
        #expect(carried == itemBytes)
        // The comparison still tells the spellings apart.
        #expect(composedSlot.inlineItems != slot(decomposed).inlineItems)
        #expect(composedSlot.inlineItems == slot(composed).inlineItems)
    }
}
