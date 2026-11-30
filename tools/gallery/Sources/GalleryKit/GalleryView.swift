import AppKit
import OpenUIIntelligentUI
import OpenUINative
import SwiftUI

/// The gallery's one window: the examples by component group on the left,
/// the selected one drawn on the right as a host app draws it.
public struct GalleryView: View {
    @State private var model: GalleryModel

    /// A window for `model`, or for a model of its own. The loopback server
    /// lives while the window shows: it starts when the window appears and
    /// stops when the window goes away.
    public init(model: GalleryModel? = nil) {
        _model = State(initialValue: model ?? GalleryModel())
    }

    public var body: some View {
        NavigationSplitView {
            VStack(spacing: 0) {
                Picker("Library", selection: Binding(get: { model.selectedLibrary }, set: { model.selectLibrary($0) })) {
                    ForEach(GalleryLibrary.allCases) { Text($0.rawValue).tag($0) }
                }
                .pickerStyle(.segmented)
                .labelsHidden()
                .padding(10)
                ExampleList(model: model).id(model.selectedLibrary)
            }
            .navigationSplitViewColumnWidth(min: 220, ideal: 260)
        } detail: {
            ExampleDetail(model: model)
        }
        .toolbar {
            ToolbarItemGroup {
                Picker("Appearance", selection: $model.appearance) {
                    ForEach(GalleryAppearance.allCases) { Text($0.rawValue).tag($0) }
                }
                .pickerStyle(.segmented)
                .help("Draw the example in the system's appearance, or force light or dark")
                Button("Replay as Stream", systemImage: "play.circle") { model.replay() }
                    .disabled(model.selected == nil || model.needsNetworkConsent)
                    .help("Show the example again from nothing, a few characters at a time, as a model's answer arrives")
                Toggle("Program", systemImage: "doc.plaintext", isOn: $model.showsProgram)
                    .help("Show the example's program text")
            }
        }
        .frame(minWidth: 900, minHeight: 600)
        .task { await model.start() }
        .onDisappear { model.stop() }
        .background(WindowCloseObserver { [model] in model.stop() })
    }
}

/// Calls `closed` when the window holding this view closes, so the window's
/// loopback server stops with it even while AppKit keeps the closed window's
/// views alive.
private struct WindowCloseObserver: NSViewRepresentable {
    let closed: @MainActor () -> Void

    func makeNSView(context: Context) -> Watcher { Watcher(closed: closed) }
    func updateNSView(_ view: Watcher, context: Context) { view.closed = closed }

    final class Watcher: NSView {
        var closed: @MainActor () -> Void
        private var observer: (any NSObjectProtocol)?

        init(closed: @escaping @MainActor () -> Void) {
            self.closed = closed
            super.init(frame: .zero)
        }

        @available(*, unavailable)
        required init?(coder: NSCoder) { nil }

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            if let observer { NotificationCenter.default.removeObserver(observer) }
            observer = nil
            guard let window else { return }
            observer = NotificationCenter.default.addObserver(
                forName: NSWindow.willCloseNotification, object: window, queue: .main
            ) { [weak self] _ in
                MainActor.assumeIsolated { self?.closed() }
            }
        }

        isolated deinit {
            if let observer { NotificationCenter.default.removeObserver(observer) }
        }
    }
}

/// The examples under their components, in the library's component order.
private struct ExampleList: View {
    @Bindable var model: GalleryModel

    private var sections: [(name: String, examples: [GalleryExample])] {
        // The model keeps the examples in the library's component order.
        var sections: [(name: String, examples: [GalleryExample])] = []
        for example in model.examples {
            if sections.last?.name == example.component {
                sections[sections.count - 1].examples.append(example)
            } else {
                sections.append((example.component, [example]))
            }
        }
        return sections
    }

    var body: some View {
        List(selection: $model.selection) {
            ForEach(sections, id: \.name) { section in
                Section(section.name) {
                    ForEach(section.examples) { example in
                        HStack(spacing: 4) {
                            Text(example.title)
                            if example.network != nil {
                                Image(systemName: "network").foregroundStyle(.orange).help("Reaches the network")
                            }
                        }
                        .tag(example.id)
                    }
                }
            }
        }
    }
}

private struct ExampleDetail: View {
    let model: GalleryModel

    var body: some View {
        if let failure = model.failure, model.live == nil {
            ContentUnavailableView("Nothing to show", systemImage: "exclamationmark.triangle", description: Text(failure))
        } else if let example = model.selected {
            VStack(alignment: .leading, spacing: 0) {
                Header(example: example, replaying: model.isReplaying)
                Divider()
                if model.needsNetworkConsent {
                    NetworkConsent(example: example) { model.allowNetwork() }
                } else if let live = model.live {
                    Drawing(live: live, library: model.selectedLibrary, appearance: model.appearance,
                            loopback: model.loopbackBase) { model.status = $0 }
                }
                if model.showsProgram {
                    Divider()
                    ScrollView {
                        Text(example.program(loopback: model.loopbackBase))
                            .font(.callout.monospaced())
                            .textSelection(.enabled)
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(12)
                    }
                    .frame(height: 180)
                }
                StatusBar(live: model.live, failure: model.failure, status: model.status)
            }
        } else {
            ContentUnavailableView("Pick an example", systemImage: "square.grid.2x2")
        }
    }
}

private struct Header: View {
    let example: GalleryExample
    let replaying: Bool

    var body: some View {
        VStack(alignment: .leading, spacing: 4) {
            HStack {
                Text(example.title).font(.title2.weight(.semibold))
                if replaying {
                    Label("Streaming", systemImage: "dot.radiowaves.left.and.right").font(.caption).foregroundStyle(.secondary)
                }
            }
            Text("\(example.component) · Examples/\(example.id).oui").font(.caption.monospaced()).foregroundStyle(.secondary)
            if let note = example.note {
                Text(note).font(.callout).foregroundStyle(.secondary)
            }
            if let network = example.network {
                Label("Reaches the network: \(network)", systemImage: "network").font(.callout).foregroundStyle(.orange)
            }
        }
        .padding(16)
    }
}

private struct NetworkConsent: View {
    let example: GalleryExample
    let allow: () -> Void

    var body: some View {
        ContentUnavailableView {
            Label("This example reaches the network", systemImage: "network")
        } description: {
            Text(example.network ?? "")
        } actions: {
            Button("Show It", action: allow)
        }
    }
}

/// The program drawn as a host app draws it: `ElementView(live:)` in the
/// mode the switch forces, on the library's canvas colour. Links open only
/// on the gallery's own server; any other address is named, not opened.
private struct Drawing: View {
    let live: LiveProgram
    let library: GalleryLibrary
    let appearance: GalleryAppearance
    let loopback: URL?
    let report: (String) -> Void
    @Environment(\.colorScheme) private var systemScheme

    var body: some View {
        if library == .core {
            canvas.background(.background)
                .environment(\.colorScheme, coreScheme)
        } else {
            canvas.modifier(Canvas())
                .intelligentUIMode(appearance.mode)
        }
    }

    private var coreScheme: ColorScheme {
        switch appearance {
        case .system: systemScheme
        case .light: .light
        case .dark: .dark
        }
    }

    private var canvas: some View {
        ScrollView {
            ElementView(live: live)
                .padding(24)
                .frame(maxWidth: .infinity, alignment: .topLeading)
        }
        .environment(\.openURL, OpenURLAction { url in
            if let loopback, url.scheme == loopback.scheme, url.host == loopback.host, url.port == loopback.port {
                report("Opened \(url.absoluteString)")
                return .systemAction
            }
            report("Not opened, it isn't the gallery's own server: \(url.absoluteString)")
            return .handled
        })
    }
}

/// The library's canvas colour behind the drawing, in the forced mode.
private struct Canvas: ViewModifier {
    @Environment(\.intelligentTheme) private var theme

    func body(content: Content) -> some View {
        content.background(theme.canvas.color)
    }
}

private struct StatusBar: View {
    let live: LiveProgram?
    let failure: String?
    let status: String?

    var body: some View {
        let issues = live?.errors.map(\.message) ?? []
        if failure != nil || status != nil || !issues.isEmpty {
            VStack(alignment: .leading, spacing: 2) {
                if let failure { Text(failure).foregroundStyle(.red) }
                ForEach(Array(issues.enumerated()), id: \.offset) { Text($0.element).foregroundStyle(.orange) }
                if let status { Text(status).foregroundStyle(.secondary) }
            }
            .font(.caption)
            .textSelection(.enabled)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 16)
            .padding(.vertical, 6)
            .background(.bar)
        }
    }
}
