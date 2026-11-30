// The gallery against the library it shows: every component the library
// draws has an example, and every example parses, draws without the
// fallback box or the placeholder, and replays as a stream. All headless.
import AppKit
import Foundation
import GalleryKit
import OpenUIIntelligentUI
import OpenUINative
import SwiftTestSupport
import SwiftUI
import Testing

@Suite(NativeTestWatchdog()) @MainActor struct ComponentCoverage {
    /// What the library draws each of its components with, from a bare
    /// element of each drawn off-screen through the library's own definition.
    private func drawnViews() async throws -> [(component: String, view: String?)] {
        NativeTestWatchdog.waitingFor("Core to load the Intelligent UI library")
        let library = try await Core().intelligentUILibrary()
        let live = try LiveProgram(library: library)
        var views: [(component: String, view: String?)] = []
        for component in IntelligentUI.components {
            let record = DrawingRecord()
            let element = try bareElement(component.name)
            let view = ElementView(element: element).environment(\.liveProgram, live)
            NativeTestWatchdog.waitingFor("SwiftUI to draw a bare \(component.name) off-screen")
            _ = record.render(view)
            let own = record.drawn.first { $0.component == component.name }
            #expect(own != nil, "\(component.name) was not drawn through the library's definition")
            #expect(record.fallback == [], "\(component.name) fell back to the not-drawn box")
            views.append((component.name, own?.view))
        }
        return views
    }

    @Test func theDrawnViewOfEveryComponentCanBeRead() async throws {
        for (component, view) in try await drawnViews() {
            #expect(view != nil, "Couldn't read which view \(component) is drawn with")
        }
    }

    @Test func everyComponentTheLibraryDrawsHasAnExample() async throws {
        let drawn = try await drawnViews().filter { !DrawnView.isPlaceholder($0.view) }.map(\.component)
        #expect(!drawn.isEmpty)
        let covered = Set(try GalleryExample.bundled().map(\.component))
        let missing = drawn.filter { !covered.contains($0) }
        #expect(missing == [], "Add Examples/<Component>-1.oui for each of these")
    }

    @Test func everyExampleIsForAComponentOfTheLibrary() throws {
        let components = Set(IntelligentUI.components.map(\.name))
        let examples = try GalleryExample.bundled()
        #expect(!examples.isEmpty)
        for example in examples {
            #expect(components.contains(example.component), "\(example.id).oui names no component of the library")
        }
        // Numbers run 1, 2, … for each component.
        for (component, numbers) in Dictionary(grouping: examples, by: \.component).mapValues({ $0.map(\.number) }) {
            #expect(numbers.sorted() == Array(1...numbers.count), "\(component)'s examples are not numbered from 1")
        }
    }
}

@Suite(NativeTestWatchdog()) @MainActor struct ExampleDrawing {
    private static let library = Task { try await Core().intelligentUILibrary() }

    @Test(arguments: try GalleryExample.bundled())
    func parsesAndDrawsWithoutTheFallbackBox(_ example: GalleryExample) async throws {
        NativeTestWatchdog.waitingFor("the gallery's loopback server to start")
        let server = try await GalleryLoopback.start()
        defer { server.stop() }
        NativeTestWatchdog.waitingFor("Core to load the Intelligent UI library")
        let library = try await Self.library.value
        let live = try LiveProgram(library: library)
        NativeTestWatchdog.waitingFor("Core to show \(example.id)")
        let step = try await live.show(response: example.program(loopback: server.base), streaming: false)
        #expect(step.result.meta.errors.map(\.message) == [])
        #expect(step.result.meta.unresolved == [])
        #expect(step.result.meta.incomplete == false)
        #expect(live.errors.map(\.message) == [])
        #expect(componentTypes(in: live.root).contains(example.component),
                "\(example.id) has no \(example.component) in its tree")

        let clipboard = NSPasteboard.general.changeCount
        let record = DrawingRecord()
        NativeTestWatchdog.waitingFor("SwiftUI to draw \(example.id) off-screen")
        for mode in [IntelligentUIMode.light, .dark] {
            let image = record.render(ElementView(live: live).intelligentUIMode(mode))
            #expect((image?.size.width ?? 0) > 0 && (image?.size.height ?? 0) > 0)
        }
        #expect(!record.drawn.isEmpty)
        #expect(record.fallback == [], "drawn as the fallback box")
        #expect(record.placeholders == [], "drawn as the library's placeholder")
        #expect(NSPasteboard.general.changeCount == clipboard, "drawing wrote to the clipboard")
    }

    @Test(arguments: try GalleryExample.bundled())
    func replaysAsAStream(_ example: GalleryExample) async throws {
        let library = try await Self.library.value
        let live = try LiveProgram(library: library)
        let text = example.program(loopback: nil)
        let chunks = GalleryReplay.chunks(of: text)
        #expect(chunks.joined() == text)
        var shown = ""
        NativeTestWatchdog.waitingFor("Core to stream \(example.id)")
        for chunk in chunks {
            shown += chunk
            try await live.show(response: shown, streaming: true)
        }
        try await live.show(response: text, streaming: false)
        #expect(live.root != nil)
        #expect(live.errors.map(\.message) == [])
    }

    @Test(arguments: try GalleryExample.bundled() + GalleryExample.bundled(for: .core))
    func reachesTheNetworkOnlyWhenItSaysSo(_ example: GalleryExample) throws {
        guard example.network == nil else { return }
        let addresses = try Regex(#"(?i)[a-z][a-z0-9+.-]*://[^\s"'<>)]*"#)
        for match in example.program.matches(of: addresses) {
            let address = String(example.program[match.range])
            #expect(address.hasPrefix(GalleryExample.loopbackPlaceholder + "/"),
                    "\(address) is not the gallery's own server; label the example with // network:")
        }
        let lowered = example.program.lowercased()
        for attribute in ["src=", "href=", "url(", "@import"] {
            #expect(!lowered.contains(attribute), "\(attribute) in a page could load from the network")
        }
    }
}

@Suite struct ExampleFiles {
    @Test func headersAndProgramAreRead() throws {
        let text = "// title: A title\n// note: A note\n// network: Loads a video\nroot = Col([])\n"
        let example = try GalleryExample(fileName: "Col-2.oui", text: text)
        #expect(example.id == "Col-2")
        #expect(example.component == "Col")
        #expect(example.number == 2)
        #expect(example.title == "A title")
        #expect(example.note == "A note")
        #expect(example.network == "Loads a video")
        #expect(example.program == "root = Col([])")
    }

    @Test func theLoopbackPlaceholderPointsAtTheServer() throws {
        let example = try GalleryExample(fileName: "Image-1.oui",
                                         text: "// title: T\nroot = Image(\"http://gallery.invalid/picture.png\", \"A\")")
        let base = try #require(URL(string: "http://127.0.0.1:4321/"))
        #expect(example.program(loopback: base) == "root = Image(\"http://127.0.0.1:4321/picture.png\", \"A\")")
        #expect(example.program(loopback: nil) == example.program)
    }

    @Test(arguments: [
        ("Col.oui", "// title: T\nroot = Col([])"), ("Col-0.oui", "// title: T\nroot = Col([])"),
        ("-1.oui", "// title: T\nroot = Col([])"), ("Col-1.txt", "// title: T\nroot = Col([])"),
        ("Col-1.oui", "root = Col([])"), ("Col-1.oui", "// title: T\n"),
        ("Col-1.oui", "// title: T\n// title: U\nroot = Col([])"), ("Col-1.oui", "// colour: red\nroot = Col([])"),
    ])
    func aBadFileIsRefused(_ name: String, _ text: String) {
        #expect(throws: GalleryExampleError.self) { try GalleryExample(fileName: name, text: text) }
    }

    @Test func replayChunksKeepEveryCharacterWhole() {
        let text = String(repeating: "👩‍👩‍👧 é a", count: 90)
        let chunks = GalleryReplay.chunks(of: text)
        #expect(chunks.joined() == text)
        #expect(chunks.count > 1)
        #expect(chunks.allSatisfy { !$0.isEmpty })
        #expect(GalleryReplay.chunks(of: "") == [])
    }
}

@Suite(NativeTestWatchdog()) struct LoopbackServer {
    private func fetch(_ url: URL) async throws -> (Data, HTTPURLResponse) {
        let session = URLSession(configuration: .ephemeral)
        defer { session.invalidateAndCancel() }
        let (data, response) = try await session.data(from: url)
        return (data, try #require(response as? HTTPURLResponse))
    }

    @Test func servesItsPicturesAndPageOnLoopbackOnly() async throws {
        let server = try await GalleryLoopback.start()
        defer { server.stop() }
        #expect(server.base.host == "127.0.0.1")
        #expect(server.base.scheme == "http")
        // The socket the kernel holds for it listens on 127.0.0.1 alone, not
        // on every interface.
        let port = try #require(server.base.port.flatMap { UInt16(exactly: $0) })
        #expect(listeningAddresses(port: port) == ["127.0.0.1"])

        let (png, pngResponse) = try await fetch(server.base.appending(path: "picture.png"))
        #expect(pngResponse.statusCode == 200)
        #expect(pngResponse.value(forHTTPHeaderField: "Content-Type") == "image/png")
        #expect(png.starts(with: [0x89, 0x50, 0x4E, 0x47]))
        let image = try #require(NSImage(data: png))
        #expect(image.size.width > 0)

        let (svg, svgResponse) = try await fetch(server.base.appending(path: "drawing.svg"))
        #expect(svgResponse.statusCode == 200)
        #expect(svgResponse.value(forHTTPHeaderField: "Content-Type") == "image/svg+xml")
        #expect(String(decoding: svg, as: UTF8.self).hasPrefix("<svg"))

        let (_, pageResponse) = try await fetch(server.base.appending(path: "page.html"))
        #expect(pageResponse.statusCode == 200)

        let (_, missing) = try await fetch(server.base.appending(path: "missing.png"))
        #expect(missing.statusCode == 404)
    }

    @Test func theSlowPictureArrivesAfterItsDelay() async throws {
        let server = try await GalleryLoopback.start()
        defer { server.stop() }
        let start = ContinuousClock.now
        let (data, response) = try await fetch(server.base.appending(path: "slow.png"))
        #expect(response.statusCode == 200)
        #expect(!data.isEmpty)
        #expect(ContinuousClock.now - start >= .milliseconds(1900))
    }
}

@Suite(NativeTestWatchdog()) @MainActor struct Window {
    @Test func theModelShowsTheFirstExampleAndReplaysIt() async throws {
        let model = GalleryModel()
        NativeTestWatchdog.waitingFor("the gallery to start")
        await model.start()
        #expect(model.failure == nil)
        #expect(model.selection == model.examples.first?.id)
        #expect(model.examples.first?.component == IntelligentUI.components.first?.name)
        try await until { model.live?.root != nil }
        model.replay()
        #expect(model.isReplaying)
        try await until { !model.isReplaying }
        #expect(model.live?.root != nil)
        #expect(model.live?.errors.map(\.message) == [])
        #expect(model.failure == nil)
    }

    @Test func theSwitchForcesLightOrDarkOrFollowsTheSystem() {
        #expect(GalleryAppearance.system.mode == nil)
        #expect(GalleryAppearance.light.mode == .light)
        #expect(GalleryAppearance.dark.mode == .dark)
    }

    @Test func theLibraryPickerSwitchesExamplesAndTheirLiveProgram() async throws {
        let model = GalleryModel()
        defer { model.stop() }
        await model.start()
        #expect(model.selectedLibrary == .intelligentUI)
        model.selection = "Card-1"
        try await until { model.live?.root != nil }
        model.appearance = .dark
        model.showsProgram = true
        model.replay()
        #expect(model.isReplaying)
        let previous = try #require(model.live)

        model.selectLibrary(.core)
        #expect(!model.isReplaying)
        #expect(model.live !== previous)
        #expect(model.selection == model.examples.first?.id)
        #expect(model.appearance == .dark)
        #expect(model.showsProgram)
        #expect(Set(model.examples.map(\.component)) == NativeComponents.names)
        model.selection = "Card-1"
        try await until { model.live?.root?.typeName == "Card" }
        model.selection = "PieChart-1"
        try await until { model.live?.root?.typeName == "PieChart" }
        #expect(model.live?.root?.props.contains { $0.name == "labels" } == true)
        #expect(model.failure == nil)

        model.stop()
        #expect(model.live == nil)
        #expect(model.loopbackBase == nil)
        await model.start()
        #expect(model.selectedLibrary == .core)
        #expect(model.selection == "PieChart-1")
        try await until { model.live?.root?.typeName == "PieChart" }

        model.selectLibrary(.intelligentUI)
        #expect(model.selection == model.examples.first?.id)
        try await until { model.live?.root?.typeName == "Col" }
        #expect(model.examples.contains { $0.id == "Image-1" })
        #expect(model.failure == nil)
    }

    private func until(_ condition: () -> Bool) async throws {
        let deadline = ContinuousClock.now + .seconds(30)
        while !condition() {
            try #require(ContinuousClock.now < deadline, "timed out")
            try await Task.sleep(for: .milliseconds(20))
        }
    }
}
