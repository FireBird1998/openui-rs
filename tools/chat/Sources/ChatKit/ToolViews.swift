import AppKit
import SwiftUI

/// Calls `onClose` when the window holding it closes. A chat window's
/// answer stops then: a tool waiting for approval in a closed window would
/// otherwise wait for good. Hiding, minimising or covering the window does
/// not close it, so the prompt is still there when it shows again.
struct WindowCloseObserver: NSViewRepresentable {
    let onClose: @MainActor () -> Void

    func makeNSView(context: Context) -> Observer { Observer() }

    func updateNSView(_ observer: Observer, context: Context) { observer.onClose = onClose }

    final class Observer: NSView {
        var onClose: (@MainActor () -> Void)?

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            let center = NotificationCenter.default
            center.removeObserver(self)
            guard let window else { return }
            center.addObserver(self, selector: #selector(close), name: NSWindow.willCloseNotification, object: window)
        }

        @objc private func close(_ notification: Notification) { onClose?() }
    }
}

/// An answer's tool calls, as react-ui's `ToolCallTimeline` shows them:
/// collapsed until opened, headed "Working" while the answer is being made
/// and "Behind the scenes" once it is complete, with how many calls failed.
/// Opened, it lists a row per call; one row is open at a time, showing the
/// arguments and then the result.
struct BehindTheScenes: View {
    let steps: [ToolStep]
    /// The answer is still being made.
    let isWorking: Bool
    @State private var isExpanded = false
    @State private var openStep: Int?

    var header: String {
        isWorking ? Template.working
            : Template.behindTheScenes(failed: steps.filter { $0.status == .failed }.count)
    }

    var body: some View {
        DisclosureGroup(isExpanded: $isExpanded) {
            VStack(alignment: .leading, spacing: 6) {
                // By position: a model may reuse a call ID across replies.
                ForEach(Array(steps.enumerated()), id: \.offset) { index, step in
                    ToolStepRow(step: step, isOpen: Binding(
                        get: { openStep == index },
                        set: { openStep = $0 ? index : nil }
                    ))
                }
            }
            .padding(.top, 4)
        } label: {
            Text(header).font(.callout.weight(.medium))
        }
    }
}

struct ToolStepRow: View {
    let step: ToolStep
    @Binding var isOpen: Bool

    var body: some View {
        DisclosureGroup(isExpanded: $isOpen) {
            // The request and the response in one block, as react-ui's
            // timeline card shows them.
            VStack(alignment: .leading, spacing: 8) {
                Text(step.arguments).textSelection(.enabled)
                if let result = step.result {
                    Text(result)
                        .foregroundStyle(step.status == .failed ? .red : .primary)
                        .textSelection(.enabled)
                }
            }
            .font(.caption.monospaced())
            .padding(8)
            .frame(maxWidth: .infinity, alignment: .leading)
            .background(.quaternary.opacity(0.5), in: .rect(cornerRadius: 6))
        } label: {
            HStack(alignment: .firstTextBaseline, spacing: 8) {
                icon.frame(width: 16)
                VStack(alignment: .leading, spacing: 2) {
                    Text(step.label)
                    if let escaped = step.escapedName {
                        Text(escaped).font(.caption.monospaced()).foregroundStyle(.secondary)
                    }
                    if let host = step.server?.host() {
                        Text(host).font(.caption).foregroundStyle(.secondary)
                    }
                }
            }
            .accessibilityElement(children: .combine)
        }
    }

    @ViewBuilder private var icon: some View {
        switch step.status {
        case .waiting: Image(systemName: "hand.raised").foregroundStyle(.orange)
        case .running: ProgressView().controlSize(.mini)
        case .finished: Image(systemName: "checkmark.circle").foregroundStyle(.green)
        case .failed: Image(systemName: "exclamationmark.triangle").foregroundStyle(.red)
        case .declined: Image(systemName: "nosign").foregroundStyle(.secondary)
        case .stopped: Image(systemName: "stop.circle").foregroundStyle(.secondary)
        }
    }
}

/// A changing tool waiting for the person: which tool, on which server, with
/// which arguments, and the three answers. No answer is the default button,
/// so Return cannot allow a call, and a second press cannot allow the next
/// prompt: Apple's alert guidance, "If you want to encourage people to read
/// an alert and not just automatically press Return to dismiss it, avoid
/// making any button the default button." Escape declines. Each press names
/// the prompt it answers, so one meant for this prompt never answers the next.
struct ToolApprovalPrompt: View {
    let approval: ToolApproval
    let thread: ChatThread

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            Text("Allow \(approval.shownName)?").font(.headline).textSelection(.enabled)
            if let escaped = approval.escapedName {
                Text(escaped).font(.caption.monospaced()).foregroundStyle(.secondary).textSelection(.enabled)
            }
            if let server = approval.server {
                Text("From \(server.absoluteString). The server does not mark this tool read-only, so it may change data.")
                    .font(.callout).foregroundStyle(.secondary).textSelection(.enabled)
            }
            // In full, so what is allowed is what is sent.
            ScrollView {
                Text(approval.arguments)
                    .font(.caption.monospaced())
                    .textSelection(.enabled)
                    .frame(maxWidth: .infinity, alignment: .leading)
            }
            .frame(maxHeight: 120)
            HStack {
                Button(Template.allowTool) { thread.allow(approval) }
                Button(Template.alwaysAllowTool) { thread.allowAlways(approval) }
                Button(Template.declineTool, role: .cancel) { thread.decline(approval) }
                    .keyboardShortcut(.cancelAction)
            }
        }
        .padding(12)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(.orange.opacity(0.1), in: .rect(cornerRadius: 10))
    }
}
