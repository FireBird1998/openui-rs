import Foundation
import Observation
import OpenUIIntelligentUI
import OpenUINative

/// The light or dark switch: the system's setting, or one forced.
public enum GalleryAppearance: String, CaseIterable, Identifiable, Sendable {
    case system = "System"
    case light = "Light"
    case dark = "Dark"

    public var id: String { rawValue }

    /// The mode the gallery forces on the library's views; nil follows the system.
    public var mode: IntelligentUIMode? {
        switch self {
        case .system: nil
        case .light: .light
        case .dark: .dark
        }
    }
}

/// A program's text in the pieces a stream replay shows it in.
public enum GalleryReplay {
    /// Pieces of about `count / pieces` characters, at least `minimum`, never
    /// splitting a character; joined, they are `text` again.
    public static func chunks(of text: String, pieces: Int = 160, minimum: Int = 4) -> [String] {
        let size = max(minimum, text.count / max(1, pieces))
        var chunks: [String] = []
        var rest = Substring(text)
        while !rest.isEmpty {
            chunks.append(String(rest.prefix(size)))
            rest = rest.dropFirst(size)
        }
        return chunks
    }

    /// The wait between pieces.
    public static let interval: Duration = .milliseconds(25)
}

/// The gallery window's state: the examples, the one shown, its live
/// program, the light or dark switch and a stream replay.
@MainActor @Observable
public final class GalleryModel {
    public private(set) var selectedLibrary: GalleryLibrary = .intelligentUI
    public var examples: [GalleryExample] { pages[selectedLibrary]?.examples ?? [] }
    public var selection: GalleryExample.ID? {
        get { selectedID }
        set {
            guard selectedID != newValue else { return }
            selectedID = newValue
            showSelected()
        }
    }
    public var appearance: GalleryAppearance = .system
    /// The live program drawn for the selected example.
    public private(set) var live: LiveProgram?
    /// Why the gallery can't show anything, when it can't.
    public private(set) var failure: String?
    /// The last thing the drawn program asked of the app, or a link it opened.
    public var status: String?
    public private(set) var isReplaying = false
    /// How much of the program a replay has shown, 0 to 1.
    public private(set) var replayProgress: Double = 0
    /// Whether the window shows the example's program text.
    public var showsProgram = false
    /// Network examples the person agreed to show in this run.
    public var allowedNetwork: Set<GalleryExample.ID> { networkConsent[selectedLibrary] ?? [] }

    private var pages: [GalleryLibrary: (library: Library, examples: [GalleryExample])] = [:]
    private var selectedID: GalleryExample.ID?
    private var networkConsent: [GalleryLibrary: Set<GalleryExample.ID>] = [:]
    private var loopback: GalleryLoopback?
    private var showing: Task<Void, Never>?
    private var startRequest: UUID?

    public init() {}

    public var selected: GalleryExample? {
        examples.first { $0.id == selection }
    }

    /// The loopback server's address, once it runs.
    public var loopbackBase: URL? { loopback?.base }

    /// Whether the selected example waits for the person to agree to the network.
    public var needsNetworkConsent: Bool {
        guard let example = selected, example.network != nil else { return false }
        return !allowedNetwork.contains(example.id)
    }

    /// Loads the examples and libraries once, starts the loopback server
    /// if it isn't running, then shows the selected example, the first one
    /// to begin with. The window calls it when it appears.
    public func start() async {
        guard startRequest == nil, loopback == nil else { return }
        let request = UUID()
        startRequest = request
        defer { if startRequest == request { startRequest = nil } }
        do {
            if pages.isEmpty {
                let core = Core()
                var loaded: [GalleryLibrary: (library: Library, examples: [GalleryExample])] = [:]
                for page in GalleryLibrary.allCases {
                    let examples = try GalleryExample.bundled(for: page)
                    let library = try await page.makeLibrary(using: core)
                    guard startRequest == request, !Task.isCancelled else { return }
                    loaded[page] = (library, page == .intelligentUI ? Self.intelligentUIOrder(examples) : examples)
                }
                pages = loaded
            }
            let server = try await GalleryLoopback.start()
            guard startRequest == request, !Task.isCancelled else {
                server.stop()
                return
            }
            loopback = server
        } catch {
            guard startRequest == request, !Task.isCancelled else { return }
            failure = "The gallery couldn't start: \(error)"
            return
        }
        if selectedID == nil { selectedID = examples.first?.id }
        showSelected()
    }

    private static func intelligentUIOrder(_ examples: [GalleryExample]) -> [GalleryExample] {
        var order: [String: Int] = [:]
        for (index, component) in IntelligentUI.components.enumerated() where order[component.name] == nil {
            order[component.name] = index
        }
        return examples.sorted {
            (order[$0.component] ?? Int.max, $0.component, $0.number)
                < (order[$1.component] ?? Int.max, $1.component, $1.number)
        }
    }

    /// Switches the list and shows the first example from the selected library.
    public func selectLibrary(_ page: GalleryLibrary) {
        guard selectedLibrary != page else { return }
        selectedLibrary = page
        selectedID = examples.first?.id
        showSelected()
    }

    /// Stops the example being shown and the loopback server. The window
    /// calls it when it goes away; `start()` brings both back.
    public func stop() {
        startRequest = nil
        showing?.cancel()
        showing = nil
        isReplaying = false
        live = nil
        loopback?.stop()
        loopback = nil
    }

    /// Lets the selected network example show, for this run.
    public func allowNetwork() {
        guard let example = selected else { return }
        networkConsent[selectedLibrary, default: []].insert(example.id)
        showSelected()
    }

    /// Shows the selected example whole, in a fresh live program.
    public func showSelected() {
        play(streamed: false)
    }

    /// Shows the selected example again from nothing, as a stream.
    public func replay() {
        play(streamed: true)
    }

    private func play(streamed: Bool) {
        showing?.cancel()
        isReplaying = false
        replayProgress = 0
        status = nil
        live = nil
        guard let example = selected, let library = pages[selectedLibrary]?.library, let loopback,
              !needsNetworkConsent else { return }
        let text = example.program(loopback: loopback.base)
        let program: LiveProgram
        do {
            program = try LiveProgram(library: library)
        } catch {
            failure = "Couldn't make a live program: \(error)"
            return
        }
        program.onHostEvent = { [weak self, weak program] event in
            guard let program, self?.live === program else { return }
            self?.status = "Asked of the app: \(event.type), \(event.humanFriendlyMessage)"
        }
        failure = nil
        live = program
        isReplaying = streamed
        showing = Task { [weak self] in
            do {
                if streamed {
                    var shown = ""
                    let chunks = GalleryReplay.chunks(of: text)
                    for (index, chunk) in chunks.enumerated() {
                        try await Task.sleep(for: GalleryReplay.interval)
                        shown += chunk
                        try await program.show(response: shown, streaming: true)
                        guard self?.live === program else { return }
                        self?.replayProgress = Double(index + 1) / Double(chunks.count)
                    }
                }
                try Task.checkCancellation()
                try await program.show(response: text, streaming: false)
            } catch is CancellationError {
                return
            } catch {
                guard self?.live === program else { return }
                self?.failure = "\(example.id): \(error)"
            }
            if self?.live === program { self?.isReplaying = false }
        }
    }
}
