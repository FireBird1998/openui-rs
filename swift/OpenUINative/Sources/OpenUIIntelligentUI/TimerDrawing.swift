// Upstream's Timer (components/Timer and lib/Timer): a countdown with start,
// pause and reset that writes `seconds - 1` into its bound value once a
// second and stops at 0, so other statements can react to it.
import OpenUINative
import SwiftUI

extension EnvironmentValues {
    /// The clock the countdown's one-second ticks sleep on. Tests use a
    /// controlled clock here, as Code's copy feedback does.
    @Entry var timerClock: any Clock<Duration> = ContinuousClock()
}

/// The value a Timer counts: its binding, or else its own field, as
/// upstream's `useStateField(useFieldName(label, statementId), seconds)`.
@MainActor
struct TimerField {
    let element: Element
    let name: String
    let label: String?

    init(_ element: Element, path: String) {
        self.element = element
        let label = element.prop("label")?.ruleScalar?.string
        self.label = label.flatMap { $0.isEmpty ? nil : $0 }
        name = element.statementId ?? self.label ?? path
    }

    private func value(in live: LiveProgram?, form: String?) -> JSONValue? {
        if case let .binding(marker)? = element.prop("seconds") { return live?.value(of: marker.target) }
        if let stored = live?.field(form: form, name: name), stored != .null { return stored }
        return element.prop("seconds")?.json
    }

    /// Upstream's `left`: the value as a number, floored, never below 0, and 0
    /// when it isn't finite.
    func seconds(in live: LiveProgram?, form: String?) -> Double {
        Self.seconds(value(in: live, form: form))
    }

    static func seconds(_ value: JSONValue?) -> Double {
        let number: Double
        switch value {
        case nil: number = .nan
        case let .array(items)?:
            // Number([x]) is Number(String(x)); any other array is NaN or 0.
            if items.isEmpty { number = 0 } else if items.count == 1, let text = try? ListFunctions.text(items[0]) {
                number = ChartRows.number(.string(text))
            } else { number = .nan }
        case .object?: number = .nan
        case let value?: number = ChartRows.number(value)
        }
        return number.isFinite ? max(0, number.rounded(.down)) : 0
    }

    /// Writes the count through the binding, or into the field. False, with
    /// nothing changed, when the program refuses it.
    func write(_ seconds: Double, in live: LiveProgram?, form: String?) -> Bool {
        guard let live else { return false }
        do {
            if case let .binding(marker)? = element.prop("seconds") {
                try live.write(marker, .number(seconds))
            } else {
                guard live.acceptsInteractions, live.current(element, form: form) != nil else { return false }
                try live.setField(form: form, name: name, to: .number(seconds))
            }
            return true
        } catch {
            return false
        }
    }

    /// Upstream's `clock`: `h:mm:ss` from an hour up, else `m:ss`.
    static func clock(_ seconds: Double) -> String {
        let hours = (seconds / 3600).rounded(.down)
        let minutes = (seconds.truncatingRemainder(dividingBy: 3600) / 60).rounded(.down)
        let rest = seconds.truncatingRemainder(dividingBy: 60)
        func padded(_ n: Double) -> String {
            let text = JavaScript.numberString(n)
            return text.count < 2 ? "0" + text : text
        }
        let mm = hours != 0 ? padded(minutes) : JavaScript.numberString(minutes)
        return (hours != 0 ? JavaScript.numberString(hours) + ":" : "") + mm + ":" + padded(rest)
    }
}

/// What the countdown is doing, apart from the value it counts. Upstream's
/// `running` and `startedAt` state with its `setInterval`.
@MainActor @Observable
final class TimerCountdown {
    private(set) var running = false
    /// What Reset goes back to: the value when the countdown first started.
    private(set) var startedAt: Double?
    @ObservationIgnored private var ticking: Task<Void, Never>?

    enum Phase: Equatable { case idle, running, done }

    func phase(left: Double) -> Phase {
        left == 0 && startedAt != nil ? .done : running ? .running : .idle
    }

    /// The first button's label: Start, Pause or Resume.
    func toggleTitle(left: Double) -> String {
        running ? "Pause" : startedAt == nil || left == 0 ? "Start" : "Resume"
    }

    static func isEnabled(in live: LiveProgram?) -> Bool { live?.acceptsInteractions == true }

    func canToggle(left: Double, live: LiveProgram?) -> Bool { Self.isEnabled(in: live) && left != 0 }

    func canReset(live: LiveProgram?) -> Bool { Self.isEnabled(in: live) && startedAt != nil }

    /// Start, pause or resume. Refused, changing nothing, where the button is disabled.
    func toggle(_ field: TimerField, live: LiveProgram?, form: String?, clock: any Clock<Duration>) {
        let left = field.seconds(in: live, form: form)
        guard canToggle(left: left, live: live) else { return }
        if !running && startedAt == nil { startedAt = left }
        running.toggle()
        ticking?.cancel()
        ticking = nil
        guard running else { return }
        ticking = Task { [weak self] in
            await Self.tick(every: clock) { [weak self] in
                self?.tick(field, live: live, form: form) ?? false
            }
        }
    }

    /// Stops and restores the value from the first start. Refused, changing
    /// nothing, where the button is disabled.
    func reset(_ field: TimerField, live: LiveProgram?, form: String?) {
        guard canReset(live: live), let startedAt else { return }
        stop()
        _ = field.write(startedAt, in: live, form: form)
        self.startedAt = nil
    }

    /// Stops ticking, as when the Timer leaves the screen.
    func stop() {
        running = false
        ticking?.cancel()
        ticking = nil
    }

    /// One interval tick. Reads the latest value, not the one from the start,
    /// as upstream's `live` ref does. Returns whether to keep ticking. A
    /// refused write leaves the count where it is until the next tick.
    private func tick(_ field: TimerField, live: LiveProgram?, form: String?) -> Bool {
        guard running else { return false }
        let next = max(0, field.seconds(in: live, form: form) - 1)
        guard field.write(next, in: live, form: form) else { return running }
        if next == 0 {
            running = false
            ticking = nil
        }
        return running
    }

    /// setInterval at 1000 ms: each tick is due a whole second after the
    /// start, however late the one before it ran.
    private static func tick<C: Clock>(every clock: C, _ body: @MainActor () -> Bool) async where C.Duration == Duration {
        var deadline = clock.now.advanced(by: .seconds(1))
        while !Task.isCancelled {
            do { try await clock.sleep(until: deadline, tolerance: nil) } catch { return }
            guard !Task.isCancelled, body() else { return }
            deadline = deadline.advanced(by: .seconds(1))
        }
    }
}

struct TimerDrawing: View {
    let field: TimerField
    @Environment(\.liveProgram) private var live
    @Environment(\.formName) private var form
    @Environment(\.intelligentTheme) private var theme
    @Environment(\.timerClock) private var clock
    @State private var countdown = TimerCountdown()

    init(element: Element, path: String) {
        field = TimerField(element, path: path)
    }

    var body: some View {
        let left = field.seconds(in: live, form: form)
        let phase = countdown.phase(left: left)
        let time: ThemeColor = phase == .done ? theme.success : theme.ink
        let read = VStack(alignment: .leading, spacing: 2) {
            if let label = field.label {
                Text(verbatim: label)
                    .font(layoutFont(size: 14, weight: 560))
                    .lineHeight(.exact(points: 14 * 1.4))
                    .foregroundStyle(theme.ink.color)
            }
            Text(verbatim: TimerField.clock(left))
                .font(layoutFont(size: 32, weight: 640).monospacedDigit())
                .tracking(-0.32)
                .lineHeight(.exact(points: 32 * 1.1))
                .foregroundStyle(time.color)
                .lineLimit(1)
        }
        let actions = HStack(spacing: 8) {
            TimerButton(title: countdown.toggleTitle(left: left), icon: countdown.running ? "pause" : "play",
                        solid: true, enabled: countdown.canToggle(left: left, live: live)) {
                countdown.toggle(field, live: live, form: form, clock: clock)
            }
            TimerButton(title: "Reset", icon: "rotate-ccw", solid: false, enabled: countdown.canReset(live: live)) {
                countdown.reset(field, live: live, form: form)
            }
        }
        // flex-wrap with space-between: the buttons sit at the end of the
        // line, or wrap under the time when the line is too narrow.
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 12) {
                read
                Spacer(minLength: 0)
                actions
            }
            VStack(alignment: .leading, spacing: 12) {
                read
                actions
            }
        }
        .padding(.vertical, 12)
        .padding(.horizontal, 16)
        .frame(minWidth: 0, maxWidth: .infinity, alignment: .leading)
        .overlay {
            RoundedRectangle(cornerRadius: theme.radiusLg, style: .circular)
                .strokeBorder(theme.border.color, lineWidth: 1)
                .allowsHitTesting(false)
        }
        .accessibilityElement(children: .contain)
        .accessibilityLabel(Text(verbatim: field.label ?? "Timer"))
        .accessibilityAddTraits(.updatesFrequently)
        .onDisappear { countdown.stop() }
    }
}

/// Upstream's small Button in its solid and ghost looks, as Timer uses it: a
/// pill at least 32 points high, a 560-weight 13-point label after a
/// 14-point icon, 40% opacity when disabled.
private struct TimerButton: View {
    let title: String
    let icon: String
    let solid: Bool
    let enabled: Bool
    let action: () -> Void
    @Environment(\.intelligentTheme) private var theme
    @State private var hovering = false

    var body: some View {
        let ink = solid ? theme.onInk : theme.ink
        let fill: Color = solid ? (hovering && enabled ? theme.inkHover : theme.ink).color
            : hovering && enabled ? theme.hover.color : .clear
        Button(action: action) {
            HStack(spacing: 7) {
                if let glyph = LucideDrawing(name: icon, tint: ink.color) {
                    glyph.frame(width: 14, height: 14)
                }
                Text(verbatim: title)
                    .font(layoutFont(size: 13, weight: 560))
                    .foregroundStyle(ink.color)
                    .lineLimit(1)
            }
            .padding(.horizontal, solid ? 12 : 10)
            .frame(minHeight: 32)
            .background(fill, in: Capsule())
            .contentShape(Capsule())
        }
        .buttonStyle(.plain)
        .fixedSize()
        .opacity(enabled ? 1 : 0.4)
        .disabled(!enabled)
        .onHover { hovering = $0 }
        .accessibilityLabel(Text(verbatim: title))
    }
}
