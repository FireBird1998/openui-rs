import AppKit
import Foundation
import Observation
import OpenUI

/// What the template shows and sends, copied from upstream's openui-cloud
/// template and react-ui (#129, amendment 12).
public enum Template {
    /// The default model (#129); the template's own default is
    /// `google/gemini-3.6-flash-free`, which takes over if the Gateway refuses
    /// this one.
    public static let defaultModel = "anthropic/claude-sonnet-5.5"
    public static let welcomeTitle = "What's on your mind today?"
    public static let placeholder = "Ask anything..."
    public static let errorTitle = "Something went wrong"
    /// react-ui's description when an error has no message.
    public static let errorFallback = "An unexpected error occurred. Please try again."
    public static let starters: [(displayText: String, prompt: String)] = [
        ("Compare breakfast nutrition",
         "Compare the nutrition of common breakfast foods: oatmeal, eggs, Greek yogurt, avocado toast, and a banana."),
        ("See how compound interest grows",
         "Explain how compound interest works using $10,000 invested at 7% for 30 years."),
        ("Help me pick a car",
         "Help me pick the right type of car for my lifestyle. Ask me a few questions first."),
    ]

    // Tool calls (#155). The timeline's wording is react-ui's
    // `ToolCallTimeline` and `toolLabels`, which the template draws with.
    /// The timeline's header while the answer is still being made.
    public static let working = "Working"
    /// The timeline's header once the answer is complete.
    public static let behindTheScenes = "Behind the scenes"
    /// The settled header when calls failed, so errors are not hidden.
    public static func behindTheScenes(failed: Int) -> String {
        failed > 0 ? "\(behindTheScenes) · \(failed) failed" : behindTheScenes
    }

    // Asking first is the app's addition to the template (#129, amendment
    // 4), and so is this wording.
    /// The result the model gets when the person declines a tool.
    public static let toolDeclined = "The person declined to run this tool."
    /// The result the model gets for a tool call the person stopped.
    public static let toolStopped = "The person stopped this turn before the tool finished."
    /// What the person is told when an answer reaches its model calls.
    public static let modelCallLimit = "The model wanted to keep going after \(ChatThread.maxModelCalls) model calls, "
        + "the most one answer may make, so it was stopped there. Send a message to continue."
    /// What the person is told when a reply asks for more tool calls than
    /// one reply may make.
    public static func toolCallLimit(asked: Int) -> String {
        "The model asked for \(asked) tool calls in one reply, more than the \(ChatThread.maxToolCallsPerReply) "
            + "one reply may make, so none of them ran and it was stopped there. Send a message to continue."
    }
    public static let allowTool = "Allow"
    public static let alwaysAllowTool = "Always allow this tool"
    public static let declineTool = "Decline"
}

/// One conversation with the Gateway, as upstream's chat store runs one:
/// sending appends the person's message and asks for an answer with the
/// whole thread; the answer is drawn as it streams; stopping ends the
/// request and keeps the partial answer. A failed request restores the prior
/// history and shows its error. Stored turns remain provisional until the
/// save is confirmed.
@MainActor @Observable
public final class ChatThread {
    public enum Turn: Identifiable {
        case user(UserTurn)
        case assistant(AssistantTurn)

        /// The turn as the model and storage see it: the person's message, or
        /// the answer's tool rounds and its final text.
        @MainActor var messages: [ChatMessage] {
            switch self {
            case let .user(turn): [ChatMessage(.user, turn.rawText)]
            case let .assistant(turn): turn.messages
            }
        }

        public var id: UUID {
            switch self {
            case let .user(turn): turn.id
            case let .assistant(turn): turn.id
            }
        }
    }

    public private(set) var turns: [Turn] = []
    /// The composer's text. It stays editable while an answer runs.
    public var draft = ""
    /// An answer is being asked for; the send button is a stop button.
    public private(set) var isRunning = false
    /// The message under "Something went wrong", or nil when there is none.
    public private(set) var error: String?
    /// A tool call waiting for the person's answer, or nil.
    public private(set) var pendingApproval: ToolApproval?
    /// The most model calls one answer makes (#155, #129 amendment 5): a
    /// reply that asks for tools at the last one gets its tools run, but no
    /// further call.
    public nonisolated static let maxModelCalls = 10
    /// The most tool calls one reply may ask for (the product manager's
    /// ruling on #155's review, 2026-12-06; upstream's template has no
    /// cap). A reply that asks for more runs none of them: the answer ends
    /// at that reply's text and the person is told.
    public nonisolated static let maxToolCallsPerReply = 64
    /// The model for a thread created without the app's preferences.
    public let model: String

    @ObservationIgnored private var preferences: ChatPreferences?

    @ObservationIgnored private let library: ChatLibrary
    @ObservationIgnored private let gateway: any GatewayClient
    @ObservationIgnored private let openBrowser: @MainActor (URL) -> Void
    @ObservationIgnored private let toolbox: (any ChatToolbox)?
    @ObservationIgnored private var approvalContinuation: CheckedContinuation<ApprovalDecision, Never>?
    @ObservationIgnored private var run: Task<Void, Never>?
    @ObservationIgnored private var stopRequested = false
    @ObservationIgnored var conversation: ConversationLink?
    /// The prefix of `turns` eligible for replay. The visible suffix belongs
    /// to the running request and is discarded unless it commits.
    @ObservationIgnored private var committedCount = 0

    /// `toolbox` holds the tools each answer may offer the model; with none,
    /// no tools are offered.
    public init(library: ChatLibrary, gateway: any GatewayClient, model: String = Template.defaultModel,
                toolbox: (any ChatToolbox)? = nil,
                openBrowser: @escaping @MainActor (URL) -> Void = { NSWorkspace.shared.open($0) }) {
        self.library = library
        self.gateway = gateway
        self.model = model
        self.toolbox = toolbox
        self.openBrowser = openBrowser
    }

    public convenience init(library: ChatLibrary, gateway: any GatewayClient, preferences: ChatPreferences,
                            toolbox: (any ChatToolbox)? = nil) {
        self.init(library: library, gateway: gateway, toolbox: toolbox)
        self.preferences = preferences
    }

    /// Sends the composer's text, as upstream's composer does: nothing
    /// happens while an answer runs or when the text is blank.
    public func sendDraft() {
        guard send(draft) else { return }
        draft = ""
    }

    /// Sends `text` as the person's next message. Returns whether it was sent.
    @discardableResult
    public func send(_ text: String) -> Bool {
        guard !isRunning, !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return false }
        startAnswer(isAction: false) { UserTurn(rawText: text, text: text) }
        return true
    }

    /// Does what a press in an answer asks: opens an absolute HTTP or HTTPS
    /// link in the browser, or sends the press as the next user turn, as
    /// react-ui's chat does (`runChatAction`).
    func perform(_ action: ChatAction) {
        switch action {
        case let .openURL(address):
            if let url = URL(string: address),
               let scheme = url.scheme?.lowercased(), scheme == "https" || scheme == "http",
               let host = url.host(), !host.isEmpty {
                openBrowser(url)
            }
        case let .continueConversation(label, formState, context):
            guard !isRunning else { return }
            startAnswer(isAction: true) {
                let raw = OpenUIMessage.actionUserMessage(label: label, formState: formState, context: context)
                return UserTurn(rawText: raw, text: label, parsed: OpenUIMessage.parse(raw))
            }
        }
    }

    /// Reserve the request before an action message's asynchronous encoding,
    /// so another action or composer send cannot start a competing turn.
    private func startAnswer(isAction: Bool, preparing prepare: @escaping @MainActor () async throws -> UserTurn) {
        error = nil
        isRunning = true
        stopRequested = false
        let selection = preferences?.modelSelection
        let systemPrompt = library.systemPrompt
        run = Task {
            await answer(isAction: isAction, selection: selection, systemPrompt: systemPrompt, preparing: prepare)
        }
    }

    private func answer(isAction: Bool, selection: ChatPreferences.ModelSelection?, systemPrompt: String,
                        preparing prepare: @MainActor () async throws -> UserTurn) async {
        let conversation = self.conversation
        let requiresCompleteReply = isAction || conversation != nil
        var requestFailure: String?
        var credential: ConversationCredential?
        var user: UserTurn?
        // The tools this answer offers, fixed for the answer.
        let offered = toolbox.map { OfferedTool.unambiguous($0.offeredTools()) } ?? []
        defer {
            if turns.count > committedCount { turns.removeLast(turns.count - committedCount) }
            resolveApproval(.stopped)
            current = nil
            isRunning = false
            run = nil
        }
        do {
            if let conversation {
                let validated = try await conversation.credential()
                credential = validated
                try await conversation.reconcile(credential: validated, apply: confirmStored)
            }
            try Task.checkCancellation()
            let next = try await prepare()
            try Task.checkCancellation()
            user = next
            turns.append(.user(next))
            let thread = [ChatMessage(.system, systemPrompt)] + history + [ChatMessage(.user, next.rawText)]
            let receive: @MainActor @Sendable (String) async throws -> Void = { delta in
                try await self.receive(delta)
            }
            // The cookbook's tool loop: each reply's tool calls run and go
            // back to the model, until a reply asks for none, for at most
            // `maxModelCalls` model calls.
            for call in 1...Self.maxModelCalls {
                let request = ChatRequest(model: selection?.modelID ?? model, messages: thread + (current?.rounds ?? []),
                                          tools: offered.map(\.function))
                let calls: [ToolCall]
                if let conversation, let credential {
                    // A key replaced during the answer ends it: nothing more
                    // is asked for under the old one (#299).
                    guard await conversation.holds(credential) else {
                        throw GatewayError(ThesysConversations.keyChanged)
                    }
                    calls = try await Self.read(conversation.answer(request, credential: credential), into: receive)
                } else {
                    calls = try await Self.read(gateway.events(request), into: receive)
                }
                guard !calls.isEmpty else { break }
                let turn = current ?? beginAnswer()
                // Too many calls: none runs, and the reply ends the answer as
                // its text alone, so the thread stays one the model can be sent.
                guard calls.count <= Self.maxToolCallsPerReply else {
                    turn.notice = Template.toolCallLimit(asked: calls.count)
                    break
                }
                turn.endRound(asking: calls)
                try await runTools(calls, offered: offered, in: turn)
                if call == Self.maxModelCalls { turn.notice = Template.modelCallLimit }
            }
        } catch where !stopRequested {
            if let selection, (error as? GatewayError)?.modelRefused == true {
                preferences?.defaultWasRefused(selection)
            }
            if requiresCompleteReply {
                requestFailure = current?.drawFailure ?? Self.message(for: error)
            } else if !(error is ChatError) || current?.drawFailure == nil {
                requestFailure = Self.message(for: error)
            }
        } catch {}

        // A stopped answer is drawn as complete too.
        current?.finish()
        let failure = requestFailure ?? (requiresCompleteReply ? current?.drawFailure : nil)
        if let failure, conversation != nil || !stopRequested {
            error = failure
            return
        }
        guard let conversation else {
            committedCount = turns.count
            return
        }
        guard let credential, let user else { return }
        // A stop before the first accepted delta or tool call leaves no turn to save.
        guard !stopRequested || current?.isEmpty == false else { return }
        // An empty answer is not saved, unless it tells the person something.
        if current?.isEmpty == true && current?.notice == nil { turns.removeLast() }
        let messages = turns.dropFirst(committedCount).flatMap(\.messages)
        // Nor is the answer saved under a key the person has replaced, even
        // one stopped because of it (#299).
        guard await conversation.holds(credential) else {
            error = ThesysConversations.keyChanged
            return
        }
        do {
            if try await conversation.save(messages, title: user.text, credential: credential,
                                           applyStored: confirmStored) {
                committedCount = turns.count
            }
        } catch {
            self.error = "Could not save this turn. \(Self.message(for: error))"
        }
    }

    /// Ends the running request. What arrived stays on screen, and no error
    /// is shown.
    public func stop() {
        stopRequested = true
        run?.cancel()
        resolveApproval(.stopped)
    }

    // MARK: Tools (#155)

    /// Runs the calls of one reply in order, each answered with a result the
    /// model gets back: the tool's, or why it did not run (the cookbook
    /// returns a tool's error as its result). A stop gives the call that was
    /// running and every later one a "stopped" result, so the thread stays
    /// one the model can be sent, then ends the answer.
    private func runTools(_ calls: [ToolCall], offered: [OfferedTool], in turn: AssistantTurn) async throws {
        let unavailable = "Error: \(MCPFailure.toolUnavailable.localizedDescription)"
        for call in calls {
            let tool = offered.first { ToolName.same($0.alias, call.name) }
            let step = turn.addStep(for: call, tool: tool)
            if stopRequested || Task.isCancelled {
                turn.finishStep(step, .stopped, result: Template.toolStopped)
                continue
            }
            guard let offeredTool = tool, let toolbox else {
                turn.finishStep(step, .failed, result: "Error: There is no tool named \(turn.steps[step].calledName).")
                continue
            }
            guard let arguments = Self.arguments(call.arguments) else {
                turn.finishStep(step, .failed, result: "Error: The tool's arguments are not a JSON object.")
                continue
            }
            // A key written twice is a malformed call: the person would see
            // both values and the tool get only one.
            guard !arguments.hasDuplicateKey else {
                turn.finishStep(step, .failed, result: Self.duplicateKeyArguments)
                continue
            }
            // Settings may have refreshed or disabled the tool since the
            // answer began: whether it asks is decided by the tool as it is
            // now, not by the read-only hint the answer started with.
            guard var tool = toolbox.current(offeredTool) else {
                turn.finishStep(step, .failed, result: unavailable)
                continue
            }
            var approved = false
            if !tool.readOnly && !toolbox.isAlwaysAllowed(tool) {
                turn.setStatus(.waiting, of: step)
                let decision = await ask(ToolApproval(step: turn.steps[step], arguments: arguments))
                switch decision {
                case .decline:
                    turn.finishStep(step, .declined, result: Template.toolDeclined)
                    continue
                case .stopped:
                    turn.finishStep(step, .stopped, result: Template.toolStopped)
                    continue
                case .allow, .allowAlways:
                    approved = true
                }
                // The tool may have been disabled or removed while it waited.
                // Then it does not run, and no "always allow" is kept for it.
                guard let still = toolbox.current(tool) else {
                    turn.finishStep(step, .failed, result: unavailable)
                    continue
                }
                tool = still
                // A stop that came before the waiting call took the answer
                // up: the call is not wanted, so nothing is kept for it.
                if stopRequested || Task.isCancelled {
                    turn.finishStep(step, .stopped, result: Template.toolStopped)
                    continue
                }
                if decision == .allowAlways { toolbox.alwaysAllow(tool) }
            }
            turn.setStatus(.running, of: step)
            do {
                let response = try await toolbox.call(tool, arguments: arguments, approved: approved)
                try Task.checkCancellation()
                let result = Self.toolResult(response)
                turn.finishStep(step, result.failed ? .failed : .finished, result: result.content)
            } catch {
                if stopRequested || error is CancellationError || Task.isCancelled {
                    turn.finishStep(step, .stopped, result: Template.toolStopped)
                } else {
                    turn.finishStep(step, .failed, result: "Error: \(Self.message(for: error))")
                }
            }
        }
        if stopRequested || Task.isCancelled { throw CancellationError() }
    }

    static let duplicateKeyArguments = "Error: The tool's arguments name the same key twice."

    /// A call's arguments: a JSON object, or no text at all for none.
    private static func arguments(_ text: String) -> JSONValue? {
        if text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty { return .object([]) }
        guard let value = try? JSONValue.parse(text), case .object = value else { return nil }
        return value
    }

    struct ToolResult: Equatable {
        let content: String
        let failed: Bool
    }

    /// What the model gets back for a tool's MCP `tools/call` result, read
    /// as lang-core's `extractToolResult` reads it: a result marked
    /// `isError` is its text parts joined by newlines ("Unknown error" when
    /// there are none); otherwise its structured content when it has some,
    /// else its text parts joined, as JSON when they parse and as text when
    /// they do not, else null. A value that is a string goes back as that
    /// string, any other as compact JSON.
    static func toolResult(_ response: String) -> ToolResult {
        guard let result = try? JSONValue.parse(response), case .object = result else {
            return ToolResult(content: "Error: The MCP server's result is not a JSON object.", failed: true)
        }
        let texts = (result["content"]?.array ?? []).filter { $0["type"]?.string == "text" }
            .map { $0["text"]?.string ?? "" }
        if result["isError"]?.bool == true {
            let text = texts.joined(separator: "\n")
            return ToolResult(content: "Error: \(text.isEmpty ? "Unknown error" : text)", failed: true)
        }
        let value: JSONValue
        if let structured = result["structuredContent"], structured != .null {
            value = structured
        } else if !texts.isEmpty {
            let text = texts.joined()
            value = (try? JSONValue.parse(text)) ?? .string(text)
        } else {
            value = .null
        }
        return ToolResult(content: value.string ?? value.compact, failed: false)
    }

    enum ApprovalDecision: Equatable {
        case allow, allowAlways, decline, stopped
    }

    /// Runs the waiting tool once. Given the prompt it answers, it does
    /// nothing unless that prompt is still the one waiting, so a press meant
    /// for one prompt never answers the next.
    public func allow(_ approval: ToolApproval? = nil) { answer(.allow, to: approval) }
    /// Runs the waiting tool, and from now on this server's tool runs without asking.
    public func allowAlways(_ approval: ToolApproval? = nil) { answer(.allowAlways, to: approval) }
    /// Sends the model a refusal as the waiting tool's result.
    public func decline(_ approval: ToolApproval? = nil) { answer(.decline, to: approval) }

    private func answer(_ decision: ApprovalDecision, to approval: ToolApproval?) {
        guard approval == nil || approval?.id == pendingApproval?.id else { return }
        resolveApproval(decision)
    }

    private func ask(_ approval: ToolApproval) async -> ApprovalDecision {
        await withTaskCancellationHandler {
            await withCheckedContinuation { continuation in
                guard !Task.isCancelled, !stopRequested else {
                    continuation.resume(returning: .stopped)
                    return
                }
                approvalContinuation = continuation
                pendingApproval = approval
            }
        } onCancel: {
            Task { @MainActor [weak self] in self?.resolveApproval(.stopped) }
        }
    }

    private func resolveApproval(_ decision: ApprovalDecision) {
        guard let continuation = approvalContinuation else { return }
        approvalContinuation = nil
        pendingApproval = nil
        continuation.resume(returning: decision)
    }

    /// Waits for the running answer, if any, to end and be drawn.
    public func waitUntilIdle() async {
        await run?.value
    }

    /// Committed raw message text, including any action markers, with each
    /// answer's tool calls and results.
    var history: [ChatMessage] { turns.prefix(committedCount).flatMap(\.messages) }

    /// Stage admission of every stored answer before replacing the transcript.
    /// An answer is its tool rounds (a reply that asked for tools, then their
    /// results), then the reply with no tool calls that ends it. So two
    /// stored replies without tool calls are two answers, as they always
    /// were.
    func restore(_ messages: [ChatMessage]) async throws {
        var restored: [Turn] = []
        var answer: [ChatMessage] = []
        let tools = toolbox?.offeredTools() ?? []
        func flush() throws {
            guard !answer.isEmpty else { return }
            let turn = makeAssistant()
            try turn.restore(answer, tools: tools)
            restored.append(.assistant(turn))
            answer = []
        }
        for message in messages {
            try Task.checkCancellation()
            switch message.role {
            case .user:
                try flush()
                let parsed = OpenUIMessage.parse(message.content)
                restored.append(.user(UserTurn(rawText: message.content, text: message.content, parsed: parsed)))
            case .assistant:
                answer.append(message)
                if message.toolCalls.isEmpty { try flush() }
            case .tool:
                answer.append(message)
            case .system:
                continue
            }
        }
        try flush()
        turns = restored
        committedCount = turns.count
    }

    private func confirmStored(_ messages: [ChatMessage]) async throws -> Bool {
        let proposed = turns.flatMap(\.messages)
        if Self.sameMessages(messages, proposed) {
            committedCount = turns.count
            return true
        }
        if Self.sameMessages(messages, history) {
            turns.removeLast(turns.count - committedCount)
        } else {
            try await restore(messages)
        }
        return false
    }

    private static func sameMessages(_ lhs: [ChatMessage], _ rhs: [ChatMessage]) -> Bool {
        lhs.count == rhs.count && zip(lhs, rhs).allSatisfy {
            $0.role == $1.role && $0.content.utf8.elementsEqual($1.content.utf8)
                && $0.toolCalls == $1.toolCalls && $0.toolCallID == $1.toolCallID
        }
    }

    /// The answer being received, while a request runs.
    @ObservationIgnored private var current: AssistantTurn?

    /// Reads the answer off the main actor and hands each delta on, waiting
    /// for it to be taken before reading the next, so nothing is read ahead
    /// of what the session has accepted. When a delta is refused, reading
    /// stops, which cancels the request. Returns the tool calls the reply
    /// asked for, if any.
    private nonisolated static func read(
        _ answer: sending any AsyncSequence<GatewayEvent, any Error>,
        into receive: @escaping @MainActor @Sendable (String) async throws -> Void
    ) async throws -> [ToolCall] {
        var calls: [ToolCall] = []
        for try await event in answer {
            try Task.checkCancellation()
            switch event {
            case let .text(delta): try await receive(delta)
            case let .toolCalls(asked): calls = asked
            }
        }
        return calls
    }

    private func receive(_ delta: String) async throws {
        try (current ?? beginAnswer()).receive(delta)
    }

    /// The answer being received, shown once its first text or tool call arrives.
    private func beginAnswer() -> AssistantTurn {
        let turn = makeAssistant()
        turns.append(.assistant(turn))
        current = turn
        return turn
    }

    private func makeAssistant() -> AssistantTurn {
        AssistantTurn { [weak self] action in self?.perform(action) }
    }

    static func message(for error: any Error) -> String {
        let message = (error as? GatewayError)?.message ?? (error as? ChatError)?.message ?? error.localizedDescription
        return message.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? Template.errorFallback : message
    }
}

/// What a press in a drawn answer asks the app to do.
public enum ChatAction: Equatable, Sendable {
    /// Send the press as the next user turn: `@ToAssistant`, or a button
    /// without an action. `formState` is the press's form (or the answer's
    /// state outside a form), `context` the action's context value.
    case continueConversation(label: String, formState: JSONValue?, context: JSONValue?)
    /// Open a link, as the model wrote it.
    case openURL(String)

    /// The runtime's event as the app's action; nil for a library action,
    /// which the app does not handle. Links (`@OpenUrl`, tapped markdown
    /// links) arrive as `.openURL`; the runtime opens nothing itself.
    init?(_ event: OpenUIActionEvent) {
        switch event {
        case .continueConversation:
            let formState = event.formState.flatMap { try? JSONValue.parse($0.json) }
            let context = event.params[key: "context"].flatMap { try? JSONValue.parse($0.jsonString) }
            self = .continueConversation(label: event.humanFriendlyMessage, formState: formState, context: context)
        case let .openURL(url, _):
            self = .openURL(url.absoluteString)
        case .custom:
            return nil
        }
    }
}

/// One answer: the raw text it streamed, the program it draws (the content
/// section of the text, `OpenUIMessage.parse`), whether it is still
/// streaming, and the state of its controls. `AnswerView` draws it with
/// `OpenUIView(program, isStreaming:, state:)`, whose session the runtime
/// owns; presses come back through `onAction`.
@MainActor @Observable
public final class AssistantTurn: Identifiable {
    public let id = UUID()
    /// The answer as the app accepted it.
    public private(set) var rawText = ""
    /// The model is still writing: controls are disabled and errors held back.
    public private(set) var isStreaming = true
    /// What the user entered or set in the answer (form values,
    /// `$variables`), kept here so it survives the row being redrawn.
    public var state = OpenUIState([:])
    /// Why the answer ended before its end, if it did: it grew past
    /// `maxBytes`.
    public private(set) var drawFailure: String?
    /// Where a press in the answer goes (the thread's `perform`).
    @ObservationIgnored let onAction: @MainActor (ChatAction) -> Void

    /// The longest answer the app takes: 1 MiB, the runtime's message limit
    /// (its internal `OpenUILimits.messageBytes`, which the public API no
    /// longer exposes). The runtime would cut a longer one; the app ends the
    /// answer there instead, so reading stops and the request is cancelled.
    static let maxBytes = 1_048_576
    static let tooLong = ChatError(.limitExceeded, "The answer is longer than the 1 MiB the app draws.")

    /// While no marker line has been seen the program is a prefix of the
    /// text: its length in UTF-8 bytes. Then each delta costs no parse.
    private var programBytes = 0
    /// After a `]]>`, the program read with the message protocol.
    private var framedProgram: String?

    /// The tool calls of this answer, in order: its "Behind the scenes" timeline.
    public private(set) var steps: [ToolStep] = []
    /// Something the person is told under the answer, such as that it
    /// reached its model calls.
    public internal(set) var notice: String?
    /// The answer's tool rounds as the model sees them: each reply that asked
    /// for tools, with its text, then each call's result.
    private(set) var rounds: [ChatMessage] = []
    /// Where in `rawText` the reply being received began.
    @ObservationIgnored private var roundStart = 0
    /// The next reply's text starts on a new line, so one reply's text does
    /// not run into the next's program.
    @ObservationIgnored private var separatesNextText = false

    init(onAction: @escaping @MainActor (ChatAction) -> Void) {
        self.onAction = onAction
    }

    /// The OpenUI Lang the answer draws.
    public var program: String {
        framedProgram ?? String(decoding: rawText.utf8.prefix(programBytes), as: UTF8.self)
    }

    /// Nothing arrived: no text and no tool call.
    var isEmpty: Bool { rawText.isEmpty && rounds.isEmpty }

    /// The answer as the model and storage see it: its tool rounds, then the
    /// last reply's text. An answer without tools is its text, as before.
    var messages: [ChatMessage] {
        guard !rounds.isEmpty else { return [ChatMessage(.assistant, rawText)] }
        let last = String(decoding: rawText.utf8.dropFirst(roundStart), as: UTF8.self)
        return rounds + (last.isEmpty ? [] : [ChatMessage(.assistant, last)])
    }

    /// The reply being received asked for `calls`: its text so far is that
    /// round's, and the next reply's text is the next round's.
    func endRound(asking calls: [ToolCall]) {
        let text = String(decoding: rawText.utf8.dropFirst(roundStart), as: UTF8.self)
        rounds.append(ChatMessage(assistant: text, toolCalls: calls))
        roundStart = rawText.utf8.count
        separatesNextText = true
    }

    /// Adds a row for `call` to the timeline; returns its index.
    func addStep(for call: ToolCall, tool: OfferedTool?) -> Int {
        steps.append(ToolStep(call: call, tool: tool, status: .running))
        return steps.count - 1
    }

    func setStatus(_ status: ToolStep.Status, of step: Int) {
        guard steps.indices.contains(step) else { return }
        steps[step].status = status
    }

    /// Ends a row and gives its call `result` for the model.
    func finishStep(_ step: Int, _ status: ToolStep.Status, result: String) {
        guard steps.indices.contains(step) else { return }
        steps[step].status = status
        steps[step].result = result
        rounds.append(ChatMessage(toolResult: result, for: steps[step].id))
    }

    static let storedTooManyReplies = "A stored answer has more model replies than one answer can make."
    static let storedTooManyCalls = "A stored answer has a reply with more tool calls than one reply can make."
    static let storedUnmatchedResult = "A stored answer has a tool result for no call of the reply before it."

    /// Shows a stored answer, complete. One longer than `maxBytes` is
    /// refused, as a streamed one would have been.
    func restore(_ text: String) throws(ChatError) {
        guard text.utf8.count <= Self.maxBytes else { throw Self.tooLong }
        rawText = text
        framedProgram = OpenUIMessage.parse(text).content
        isStreaming = false
    }

    /// A stored answer: its tool rounds rebuild the timeline, and its texts
    /// together are what is drawn, as they were when it streamed. It holds
    /// no more than a live answer may: `ChatThread.maxModelCalls` replies
    /// with tool calls, each with at most `ChatThread.maxToolCallsPerReply`
    /// calls, and each result answers a call of the reply just
    /// before it.
    func restore(_ messages: [ChatMessage], tools: [OfferedTool]) throws {
        var text = ""
        var stored: [ChatMessage] = []
        var restoredSteps: [ToolStep] = []
        var start = 0
        var replies = 0
        // The calls of the last reply still waiting for a result, by ID, in
        // order: a reused ID is matched to its next unanswered call.
        var waiting: [String: [Int]] = [:]
        var aliases: [ExactName: OfferedTool] = [:]
        for tool in tools { aliases[ExactName(tool.alias)] = tool }
        for (index, message) in messages.enumerated() {
            if message.role == .assistant {
                // A reply's text keeps the newline that separated it from the last.
                text += message.content
                if index < messages.count - 1 || !message.toolCalls.isEmpty {
                    stored.append(message)
                    start = text.utf8.count
                }
                guard !message.toolCalls.isEmpty else { continue }
                replies += 1
                guard replies <= ChatThread.maxModelCalls else { throw GatewayError(Self.storedTooManyReplies) }
                guard message.toolCalls.count <= ChatThread.maxToolCallsPerReply else {
                    throw GatewayError(Self.storedTooManyCalls)
                }
                waiting = [:]
                for call in message.toolCalls {
                    waiting[call.id, default: []].append(restoredSteps.count)
                    restoredSteps.append(ToolStep(call: call, tool: aliases[ExactName(call.name)], status: .finished))
                }
            } else {
                guard let id = message.toolCallID, let step = waiting[id]?.first else {
                    throw GatewayError(Self.storedUnmatchedResult)
                }
                waiting[id]?.removeFirst()
                stored.append(message)
                restoredSteps[step].status = ToolStep.Status(storedResult: message.content)
                restoredSteps[step].result = message.content
            }
        }
        try restore(text)
        rounds = stored
        roundStart = start
        steps = restoredSteps
    }

    /// Takes `delta` and moves the program on. A delta that would take the
    /// answer past `maxBytes` is refused: the answer ends at the text before it.
    func receive(_ delta: String) throws(ChatError) {
        var delta = delta
        if separatesNextText {
            separatesNextText = false
            if !rawText.isEmpty && !rawText.hasSuffix("\n") { delta = "\n" + delta }
        }
        if drawFailure != nil { throw Self.tooLong }
        guard rawText.utf8.count + delta.utf8.count <= Self.maxBytes else {
            drawFailure = Self.tooLong.message
            throw Self.tooLong
        }
        let tail = rawText.utf8.suffix(2)
        rawText += delta
        if framedProgram == nil, (String(decoding: tail, as: UTF8.self) + delta).contains("]]>") {
            framedProgram = ""
        }
        if framedProgram != nil {
            framedProgram = OpenUIMessage.parse(rawText, streaming: true).content
            return
        }
        // Without a marker the program is the text, less a last line that
        // may still become a marker (and the `\r` before it).
        let bytes = rawText.utf8
        var programEnd = bytes.endIndex
        var lineStart = bytes.endIndex
        var lineLength = 0
        while lineStart > bytes.startIndex, lineLength <= OpenUIMessage.prefix.utf8.count {
            let before = bytes.index(before: lineStart)
            if bytes[before] == UInt8(ascii: "\n") { break }
            lineStart = before
            lineLength += 1
        }
        if lineLength > 0, lineLength <= OpenUIMessage.prefix.utf8.count,
           OpenUIMessage.prefix.utf8.starts(with: bytes[lineStart...]) {
            programEnd = lineStart == bytes.startIndex ? lineStart : bytes.index(before: lineStart)
            if programEnd > bytes.startIndex, bytes[bytes.index(before: programEnd)] == UInt8(ascii: "\r") {
                programEnd = bytes.index(before: programEnd)
            }
        }
        let end = bytes.distance(from: bytes.startIndex, to: programEnd)
        if end != programBytes { programBytes = end }
    }

    /// The answer is complete: after it streamed to the end, stopped,
    /// failed or was refused.
    func finish() {
        framedProgram = OpenUIMessage.parse(rawText).content
        isStreaming = false
    }
}
