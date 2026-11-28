// Upstream's Celebration (components/Celebration and lib/Celebration):
// confetti over the whole window when its condition turns true after
// something the person did. Upstream portals 70 pieces to the page body,
// fixed above everything and ignoring the pointer; here they fall in a
// borderless child window over the window's content that ignores the mouse.
// Under Reduce Motion nothing shows, as upstream's `display: none`.
import AppKit
import OpenUINative
import SwiftUI

extension EnvironmentValues {
    /// The clock the 2.2 s burst sleeps on before the confetti goes. Tests
    /// use a controlled clock here, as Code's copy feedback does.
    @Entry var celebrationClock: any Clock<Duration> = ContinuousClock()
}

/// When to burst: on a `false → true` change of `when`, and only after a
/// pointer press or key press since the Celebration appeared, so a chat
/// restored with its condition already true does not replay it. While
/// paused (the answer is still streaming) changes are ignored, and the last
/// value seen is kept, so the change shows once the answer settles.
struct CelebrationTrigger: Equatable {
    private(set) var was: Bool?

    mutating func update(when: Bool, paused: Bool, acted: Bool) -> Bool {
        guard !paused else { return false }
        defer { was = when }
        return was == false && when && acted
    }
}

/// One piece of confetti, from upstream's inline styles for piece `i`.
struct ConfettiPiece: Equatable, Identifiable {
    let id: Int
    /// `left: (i * 37) % 100 %`, as a fraction of the width.
    var left: Double { Double((id * 37) % 100) / 100 }
    /// Chart colours 1 to 6 in turn: an index into them.
    var color: Int { id % 6 }
    var delay: Duration { .milliseconds((id % 10) * 40) }
    var duration: Duration { .milliseconds(1200 + (id * 53) % 900) }
    /// Sideways drift in points, -100 to 99.
    var drift: Double { Double((id * 71) % 200 - 100) }
    /// Turn in degrees, 0 to 719.
    var spin: Double { Double((id * 97) % 720) }
}

enum Confetti {
    static let pieces = (0..<70).map(ConfettiPiece.init(id:))
    /// How long a burst stays before it is removed.
    static let lifetime: Duration = .milliseconds(2200)
}

/// Whether the person pressed a pointer button or a key in this app since
/// `start`, as upstream's capture-phase document listeners do.
@MainActor final class UserActivity {
    private(set) var acted = false
    private var monitor: Any?

    func start() {
        guard monitor == nil else { return }
        monitor = NSEvent.addLocalMonitorForEvents(matching: [.leftMouseDown, .rightMouseDown, .otherMouseDown, .keyDown]) { [weak self] event in
            MainActor.assumeIsolated { self?.acted = true }
            return event
        }
    }

    func stop() {
        if let monitor { NSEvent.removeMonitor(monitor) }
        monitor = nil
    }

    isolated deinit { stop() }
}

struct CelebrationDrawing: View {
    let element: Element
    @Environment(\.liveProgram) private var live
    @Environment(\.reducesMotion) private var reducesMotion
    @Environment(\.intelligentTheme) private var theme
    @Environment(\.celebrationClock) private var clock
    @State private var trigger = CelebrationTrigger()
    @State private var activity = UserActivity()
    @State private var burst = 0

    private struct Input: Equatable {
        let when: Bool
        let paused: Bool
    }

    var body: some View {
        // Upstream's `props.when === true`; streaming is `useIsStreaming()`.
        let input = Input(when: element.prop("when")?.ruleScalar == .bool(true), paused: live?.isBlocked ?? false)
        let colors = [theme.chart1, theme.chart2, theme.chart3, theme.chart4, theme.chart5, theme.chart6].map(\.color)
        ConfettiPortal(burst: reducesMotion ? 0 : burst, colors: colors)
            .frame(width: 0, height: 0)
            .accessibilityHidden(true)
            .onAppear { activity.start() }
            .onDisappear {
                activity.stop()
                burst = 0
            }
            .onChange(of: input, initial: true) { _, input in
                if trigger.update(when: input.when, paused: input.paused, acted: activity.acted) { burst += 1 }
            }
            .task(id: burst) {
                guard burst > 0 else { return }
                do { try await clock.sleep(for: Confetti.lifetime) } catch { return }
                burst = 0
            }
    }
}

/// Shows each burst in a child window over the hosting window's content.
private struct ConfettiPortal: NSViewRepresentable {
    let burst: Int
    let colors: [Color]

    func makeNSView(context: Context) -> NSView { NSView(frame: .zero) }

    func updateNSView(_ view: NSView, context: Context) {
        context.coordinator.show(burst, colors: colors, over: view.window)
    }

    static func dismantleNSView(_ view: NSView, coordinator: ConfettiOverlay) {
        coordinator.close()
    }

    func makeCoordinator() -> ConfettiOverlay { ConfettiOverlay() }
}

@MainActor final class ConfettiOverlay {
    private(set) var panel: NSPanel?
    private var shown = 0
    private var closing: (any NSObjectProtocol)?

    func show(_ burst: Int, colors: [Color], over window: NSWindow?) {
        guard burst != shown else { return }
        close()
        guard burst > 0, let window, window.isVisible, let content = window.contentView else { return }
        shown = burst
        let frame = window.convertToScreen(content.convert(content.bounds, to: nil))
        let panel = NSPanel(contentRect: frame, styleMask: [.borderless, .nonactivatingPanel],
                            backing: .buffered, defer: false)
        panel.isReleasedWhenClosed = false
        panel.isOpaque = false
        panel.backgroundColor = .clear
        panel.hasShadow = false
        panel.ignoresMouseEvents = true
        panel.contentView = NSHostingView(rootView: ConfettiView(pieces: Confetti.pieces, colors: colors))
        window.addChildWindow(panel, ordered: .above)
        self.panel = panel
        // The confetti goes with the window it covers.
        closing = NotificationCenter.default.addObserver(forName: NSWindow.willCloseNotification, object: window,
                                                         queue: .main) { [weak self] _ in
            MainActor.assumeIsolated { self?.close() }
        }
    }

    func close() {
        shown = 0
        if let closing { NotificationCenter.default.removeObserver(closing) }
        closing = nil
        guard let panel else { return }
        panel.parent?.removeChildWindow(panel)
        panel.close()
        self.panel = nil
    }
}

/// The pieces, each falling from just above the top to 105% of the height.
struct ConfettiView: View {
    let pieces: [ConfettiPiece]
    let colors: [Color]

    var body: some View {
        GeometryReader { proxy in
            ForEach(pieces) { piece in
                FallingPiece(piece: piece, color: colors.isEmpty ? .clear : colors[piece.color % colors.count],
                             size: proxy.size)
            }
        }
        .allowsHitTesting(false)
        .accessibilityHidden(true)
    }
}

private struct FallingPiece: View {
    let piece: ConfettiPiece
    let color: Color
    let size: CGSize
    @State private var fallen = false

    private static func seconds(_ duration: Duration) -> Double {
        Double(duration.components.seconds) + Double(duration.components.attoseconds) / 1e18
    }

    var body: some View {
        RoundedRectangle(cornerRadius: 2, style: .circular)
            .fill(color)
            .frame(width: 8, height: 12)
            .rotationEffect(.degrees(fallen ? piece.spin : 0))
            .offset(x: fallen ? piece.drift : 0, y: fallen ? size.height * 1.05 : 0)
            .opacity(fallen ? 0.7 : 1)
            .position(x: piece.left * size.width + 4, y: -6)
            .onAppear {
                withAnimation(.timingCurve(0.2, 0.6, 0.4, 1, duration: Self.seconds(piece.duration))
                    .delay(Self.seconds(piece.delay))) {
                    fallen = true
                }
            }
    }
}
