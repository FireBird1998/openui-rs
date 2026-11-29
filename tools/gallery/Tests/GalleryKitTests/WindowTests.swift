// The real GalleryView in a real NSWindow on this Mac's display, captured
// from the window's own content view (`cacheDisplay`), never from the
// screen. Each capture is checked for what it should show. With
// OPENUI_GALLERY_SHOTS set to a folder, each capture is also written there
// as a PNG; nothing sets it in CI, so CI writes no files.
//
// The gate lists these tests by name (FRAME_TESTS and MINIMISE_TESTS in
// scripts/check-swift-tests.py and its self-test), so it requires them to
// skip without a display, or where AppKit refuses to minimise, and to run
// everywhere else.
import AppKit
import Foundation
import GalleryKit
import OpenUINative
import SwiftTestSupport
import SwiftUI
import Testing

/// A capture of the window's content, redrawn into an sRGB RGBA bitmap so
/// pixels read the same way on any display. The content view's cache leaves
/// out the window's own backdrop, so what has no background of its own (the
/// header, the program text) comes out transparent; the redraw lays it on
/// the window's background colour, as the window server would.
@MainActor struct WindowCapture {
    let width: Int
    let height: Int
    private let pixels: [UInt8]
    let png: Data?

    init(_ window: NSWindow, name: String) throws {
        let view = try #require(window.contentView, "the window has no content view")
        let bounds = view.bounds
        let rep = try #require(bounds.isEmpty ? nil : view.bitmapImageRepForCachingDisplay(in: bounds),
                               "no bitmap for \(name) at \(bounds)")
        view.cacheDisplay(in: bounds, to: rep)
        let image = try #require(rep.cgImage, "no image for \(name)")
        var backdrop = CGColor(srgbRed: 1, green: 1, blue: 1, alpha: 1)
        window.effectiveAppearance.performAsCurrentDrawingAppearance {
            if let colour = window.backgroundColor.usingColorSpace(.sRGB) { backdrop = colour.cgColor }
        }
        let width = Int(bounds.width), height = Int(bounds.height)
        self.width = width
        self.height = height
        var pixels = [UInt8](repeating: 0, count: width * height * 4)
        let drawn = pixels.withUnsafeMutableBytes { buffer -> Bool in
            guard let space = CGColorSpace(name: CGColorSpace.sRGB),
                  let context = CGContext(data: buffer.baseAddress, width: width, height: height, bitsPerComponent: 8,
                                          bytesPerRow: width * 4, space: space,
                                          bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
            else { return false }
            context.setFillColor(backdrop)
            context.fill(CGRect(x: 0, y: 0, width: width, height: height))
            context.draw(image, in: CGRect(x: 0, y: 0, width: width, height: height))
            return true
        }
        try #require(drawn, "couldn't redraw \(name)")
        self.pixels = pixels
        // The PNG is the same composite at the capture's full resolution.
        let full = CGContext(data: nil, width: rep.pixelsWide, height: rep.pixelsHigh, bitsPerComponent: 8,
                             bytesPerRow: 0, space: CGColorSpace(name: CGColorSpace.sRGB) ?? CGColorSpaceCreateDeviceRGB(),
                             bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
        full?.setFillColor(backdrop)
        full?.fill(CGRect(x: 0, y: 0, width: rep.pixelsWide, height: rep.pixelsHigh))
        full?.draw(image, in: CGRect(x: 0, y: 0, width: rep.pixelsWide, height: rep.pixelsHigh))
        png = full?.makeImage().flatMap { NSBitmapImageRep(cgImage: $0).representation(using: .png, properties: [:]) }
        if let folder = ProcessInfo.processInfo.environment["OPENUI_GALLERY_SHOTS"], !folder.isEmpty, let png {
            let url = URL(fileURLWithPath: folder, isDirectory: true)
            try FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
            try png.write(to: url.appending(path: name + ".png"))
        }
    }

    /// A region as fractions of the content, top-left origin.
    struct Region {
        let x0, y0, x1, y1: Double
        /// The detail pane's drawing, right of the sidebar and below the header.
        static let drawing = Region(x0: 0.36, y0: 0.2, x1: 0.96, y1: 0.68)
        /// The canvas strip in the drawing's right padding.
        static let canvas = Region(x0: 0.975, y0: 0.3, x1: 0.99, y1: 0.6)
        /// Where the program text shows, above the status bar.
        static let program = Region(x0: 0.36, y0: 0.78, x1: 0.96, y1: 0.95)
    }

    private func each(_ region: Region, _ body: (UInt8, UInt8, UInt8) -> Void) {
        let xs = Int(region.x0 * Double(width))..<max(Int(region.x0 * Double(width)) + 1, Int(region.x1 * Double(width)))
        let ys = Int(region.y0 * Double(height))..<max(Int(region.y0 * Double(height)) + 1, Int(region.y1 * Double(height)))
        for y in ys where y >= 0 && y < height {
            for x in xs where x >= 0 && x < width {
                let i = (y * width + x) * 4
                body(pixels[i], pixels[i + 1], pixels[i + 2])
            }
        }
    }

    /// The median luminance, 0 to 1.
    func medianLuminance(_ region: Region) -> Double {
        var values: [Double] = []
        each(region) { r, g, b in values.append((0.2126 * Double(r) + 0.7152 * Double(g) + 0.0722 * Double(b)) / 255) }
        guard !values.isEmpty else { return 0 }
        return values.sorted()[values.count / 2]
    }

    /// The share of pixels that differ clearly from the region's commonest colour.
    func ink(_ region: Region) -> Double {
        var counts: [UInt32: Int] = [:]
        var all: [(UInt8, UInt8, UInt8)] = []
        each(region) { r, g, b in
            all.append((r, g, b))
            counts[UInt32(r >> 3) << 10 | UInt32(g >> 3) << 5 | UInt32(b >> 3), default: 0] += 1
        }
        guard let common = counts.max(by: { $0.value < $1.value })?.key, !all.isEmpty else { return 0 }
        let br = Int((common >> 10) & 31) << 3 + 4, bg = Int((common >> 5) & 31) << 3 + 4, bb = Int(common & 31) << 3 + 4
        let differing = all.filter { max(abs(Int($0.0) - br), abs(Int($0.1) - bg), abs(Int($0.2) - bb)) > 24 }.count
        return Double(differing) / Double(all.count)
    }

    /// The share of the loopback landscape's greens: its hills and grass.
    func green(_ region: Region) -> Double {
        var total = 0, green = 0
        each(region) { r, g, b in
            total += 1
            if Int(g) > Int(r) + 25, Int(g) > Int(b) + 15, g > 60 { green += 1 }
        }
        return total == 0 ? 0 : Double(green) / Double(total)
    }

    /// How many colours (4 bits a channel) cover at least 20 pixels.
    func colours(_ region: Region) -> Int {
        var counts: [UInt16: Int] = [:]
        each(region) { r, g, b in counts[UInt16(r >> 4) << 8 | UInt16(g >> 4) << 4 | UInt16(b >> 4), default: 0] += 1 }
        return counts.values.filter { $0 >= 20 }.count
    }
}

/// The real gallery view, hosted the way the app's Window scene hosts it.
@MainActor final class GalleryWindow {
    let model: GalleryModel
    let window: NSWindow

    init(model: GalleryModel = GalleryModel(), select: GalleryExample.ID? = nil) async throws {
        _ = NSApplication.shared
        model.selection = select
        self.model = model
        let controller = NSHostingController(rootView: GalleryView(model: model))
        window = NSWindow(contentViewController: controller)
        window.styleMask = [.titled, .closable, .miniaturizable, .resizable]
        window.isReleasedWhenClosed = false
        window.colorSpace = .sRGB
        // The window's chrome in light, whatever the system's setting: a
        // capture of the content view doesn't include the window's backdrop,
        // so in dark the detail's header would read as light text on the
        // capture's blank. The drawing's own light and dark come from the
        // gallery's switch, which these tests drive.
        window.appearance = NSAppearance(named: .aqua)
        window.setContentSize(CGSize(width: 1100, height: 760))
        window.setFrameOrigin(CGPoint(x: 40, y: 40))
        window.makeKeyAndOrderFront(nil)
        window.orderFrontRegardless()
        NativeTestWatchdog.waitingFor("the gallery window to start and show its first example")
        try await until("the gallery to show an example") { model.live?.root != nil && model.loopbackBase != nil }
    }

    func capture(_ name: String) throws -> WindowCapture { try WindowCapture(window, name: name) }

    /// Waits for a capture that passes `check`, then returns it.
    func capture(_ name: String, within seconds: Int = 15, until check: (WindowCapture) -> Bool) async throws
        -> WindowCapture {
        let deadline = ContinuousClock.now + .seconds(seconds)
        while true {
            let shot = try capture(name)
            if check(shot) { return shot }
            if ContinuousClock.now > deadline { return shot }
            try await Task.sleep(for: .milliseconds(100))
        }
    }

    func show(_ id: GalleryExample.ID) async throws {
        model.selection = id
        try await until("\(id) to show") {
            model.selected?.id == id && model.live?.root != nil && model.live?.isStreaming == false
        }
        try await Task.sleep(for: .milliseconds(400))
    }
}

@MainActor func until(_ what: String, within seconds: Int = 20, _ condition: () -> Bool) async throws {
    let deadline = ContinuousClock.now + .seconds(seconds)
    while !condition() {
        try #require(ContinuousClock.now < deadline, "timed out waiting for \(what)")
        try await Task.sleep(for: .milliseconds(25))
    }
}

/// Whether the server at `base` answers.
func answers(_ base: URL) async -> Bool {
    let session = URLSession(configuration: .ephemeral)
    defer { session.invalidateAndCancel() }
    var request = URLRequest(url: base.appending(path: "picture.png"))
    request.timeoutInterval = 3
    return (try? await session.data(for: request)) != nil
}

@Suite(.serialized, NativeTestWatchdog()) @MainActor struct GalleryWindowTests {
    @Test(.requiresDisplay)
    func theGalleryWindowShowsAChartAPictureBothModesAStreamAndTheProgram() async throws {
        let gallery = try await GalleryWindow()
        defer { gallery.window.close() }
        let model = gallery.model
        model.appearance = .light

        // A chart: many colours in the drawing, its series among them.
        try await gallery.show("Chart-1")
        let chart = try await gallery.capture("chart-bar") { $0.ink(.drawing) > 0.05 && $0.colours(.drawing) >= 4 }
        #expect(chart.ink(.drawing) > 0.05, "the bar chart drew almost nothing")
        #expect(chart.colours(.drawing) >= 4, "the bar chart has too few colours for two series")

        // A picture from the loopback server, once it has loaded: its greens show.
        try await gallery.show("Image-1")
        let light = try await gallery.capture("image-light") { $0.green(.drawing) > 0.1 }
        #expect(light.green(.drawing) > 0.1, "the loopback picture did not draw")

        // The same example in dark, through the switch.
        model.appearance = .dark
        let dark = try await gallery.capture("image-dark") { $0.medianLuminance(.canvas) < 0.3 }
        #expect(light.medianLuminance(.canvas) > 0.8, "the light canvas is not light")
        #expect(dark.medianLuminance(.canvas) < 0.3, "the dark canvas is not dark")
        #expect(light.medianLuminance(.canvas) - dark.medianLuminance(.canvas) > 0.5)
        #expect(dark.green(.drawing) > 0.1, "the picture went away in dark")
        model.appearance = .light

        // Replay as Stream: part way through it shows less than at the end.
        try await gallery.show("Grid-1")
        model.replay()
        #expect(model.isReplaying)
        try await until("the replay to pass 40%") { model.replayProgress >= 0.4 }
        let middle = try gallery.capture("stream-middle")
        let midProgress = model.replayProgress
        try await until("the replay to finish") { !model.isReplaying }
        try await Task.sleep(for: .milliseconds(400))
        let end = try gallery.capture("stream-finished")
        #expect(midProgress < 1, "the middle capture came after the replay ended")
        #expect(end.ink(.drawing) > 0.01, "the finished replay drew almost nothing")
        #expect(middle.ink(.drawing) < end.ink(.drawing) * 0.9,
                "mid-stream showed \(middle.ink(.drawing)), the finished stream \(end.ink(.drawing))")
        #expect(model.live?.errors.map(\.message) == [])

        // The Program view: text appears in the band above the status bar.
        let before = end.ink(.program)
        model.showsProgram = true
        let program = try await gallery.capture("program") { $0.ink(.program) > before + 0.01 }
        #expect(program.ink(.program) > before + 0.01,
                "the program text did not show: \(before) before, \(program.ink(.program)) after")
        #expect(program.ink(.drawing) > 0.01, "the drawing went away with the program shown")
    }

    @Test(.requiresDisplay)
    func theGalleryWindowStillDrawsAfterHidingClosingAndReopening() async throws {
        let gallery = try await GalleryWindow(select: "Image-1")
        let model = gallery.model
        model.appearance = .light
        _ = try await gallery.capture("lifecycle-shown") { $0.green(.drawing) > 0.1 }

        // Hidden and shown again.
        gallery.window.orderOut(nil)
        try await Task.sleep(for: .milliseconds(400))
        #expect(!gallery.window.isVisible)
        gallery.window.makeKeyAndOrderFront(nil)
        gallery.window.orderFrontRegardless()
        try await until("the server after showing") { model.loopbackBase != nil && model.live?.root != nil }
        let shown = try await gallery.capture("lifecycle-after-hide") { $0.green(.drawing) > 0.1 }
        #expect(shown.green(.drawing) > 0.1, "the picture did not draw after hiding and showing")
        #expect(model.selection == "Image-1")

        // Closed: the server stops with the window.
        let base = try #require(model.loopbackBase)
        #expect(await answers(base))
        gallery.window.close()
        try await until("the server to stop when the window closes") { model.loopbackBase == nil }
        #expect(await !answers(base), "the closed window's server still answers")

        // A fresh window, as the app makes one, draws the example again.
        let fresh = try await GalleryWindow(select: "Image-1")
        fresh.model.appearance = .light
        let again = try await fresh.capture("lifecycle-reopened") { $0.green(.drawing) > 0.1 }
        #expect(again.green(.drawing) > 0.1, "the reopened window did not draw the picture")
        let freshBase = try #require(fresh.model.loopbackBase)
        fresh.window.close()
        try await until("the reopened window's server to stop") { fresh.model.loopbackBase == nil }
        #expect(await !answers(freshBase))
    }

    @Test(.requiresWindowMinimise)
    func theGalleryWindowStillDrawsAfterMinimising() async throws {
        let gallery = try await GalleryWindow(select: "Image-1")
        defer { gallery.window.close() }
        let model = gallery.model
        model.appearance = .light
        _ = try await gallery.capture("minimise-before") { $0.green(.drawing) > 0.1 }
        gallery.window.miniaturize(nil)
        try await until("the window to minimise", within: 5) { gallery.window.isMiniaturized }
        try await Task.sleep(for: .milliseconds(300))
        gallery.window.deminiaturize(nil)
        try await until("the window to come back", within: 5) { !gallery.window.isMiniaturized }
        try await until("the server after deminiaturising") { model.loopbackBase != nil && model.live?.root != nil }
        let after = try await gallery.capture("minimise-after") { $0.green(.drawing) > 0.1 }
        #expect(after.green(.drawing) > 0.1, "the picture did not draw after minimising")
        let base = try #require(model.loopbackBase)
        #expect(await answers(base))
    }
}
