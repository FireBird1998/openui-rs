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

        @MainActor var message: ChatMessage {
            switch self {
            case let .user(turn): ChatMessage(.user, turn.rawText)
            case let .assistant(turn): ChatMessage(.assistant, turn.rawText)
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
    /// The model for a thread created without the app's preferences.
    public let model: String

    @ObservationIgnored private var preferences: ChatPreferences?

    @ObservationIgnored private let library: ChatLibrary
    @ObservationIgnored private let gateway: any GatewayClient
    @ObservationIgnored private let openBrowser: @MainActor (URL) -> Void
    @ObservationIgnored private var run: Task<Void, Never>?
    @ObservationIgnored private var stopRequested = false
    @ObservationIgnored var conversation: ConversationLink?
    /// The prefix of `turns` eligible for replay. The visible suffix belongs
    /// to the running request and is discarded unless it commits.
    @ObservationIgnored private var committedCount = 0

    public init(library: ChatLibrary, gateway: any GatewayClient, model: String = Template.defaultModel,
                openBrowser: @escaping @MainActor (URL) -> Void = { NSWorkspace.shared.open($0) }) {
        self.library = library
        self.gateway = gateway
        self.model = model
        self.openBrowser = openBrowser
    }

    public convenience init(library: ChatLibrary, gateway: any GatewayClient, preferences: ChatPreferences) {
        self.init(library: library, gateway: gateway)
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
        defer {
            if turns.count > committedCount { turns.removeLast(turns.count - committedCount) }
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
            let request = ChatRequest(model: selection?.modelID ?? model, messages: [ChatMessage(.system, systemPrompt)]
                                      + history + [ChatMessage(.user, next.rawText)])
            let receive: @MainActor @Sendable (String) async throws -> Void = { delta in
                try await self.receive(delta, requiresCompleteReply: requiresCompleteReply)
            }
            if let conversation, let credential {
                try await Self.read(conversation.answer(request, credential: credential), into: receive)
            } else {
                try await Self.read(gateway.answer(request), into: receive)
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
        // A stop before the first accepted delta leaves no turn to save.
        guard !stopRequested || current?.rawText.isEmpty == false else { return }
        if current?.rawText.isEmpty == true { turns.removeLast() }
        let messages = turns.dropFirst(committedCount).map(\.message)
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
    }

    /// Waits for the running answer, if any, to end and be drawn.
    public func waitUntilIdle() async {
        await run?.value
    }

    /// Committed raw message text, including any action markers.
    var history: [ChatMessage] { turns.prefix(committedCount).map(\.message) }

    /// Stage admission of every stored answer before replacing the transcript.
    func restore(_ messages: [ChatMessage]) async throws {
        var restored: [Turn] = []
        for message in messages {
            try Task.checkCancellation()
            switch message.role {
            case .user:
                let parsed = OpenUIMessage.parse(message.content)
                restored.append(.user(UserTurn(rawText: message.content, text: message.content, parsed: parsed)))
            case .assistant:
                let answer = makeAssistant()
                try answer.restore(message.content)
                restored.append(.assistant(answer))
            case .system:
                continue
            }
        }
        turns = restored
        committedCount = turns.count
    }

    private func confirmStored(_ messages: [ChatMessage]) async throws -> Bool {
        let proposed = turns.map(\.message)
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
        }
    }

    /// The answer being received, while a request runs.
    @ObservationIgnored private var current: AssistantTurn?

    /// Reads the answer off the main actor and hands each delta on, waiting
    /// for it to be taken before reading the next, so nothing is read ahead
    /// of what the session has accepted. When a delta is refused, reading
    /// stops, which cancels the request.
    private nonisolated static func read(
        _ answer: sending any AsyncSequence<String, any Error>,
        into receive: @escaping @MainActor @Sendable (String) async throws -> Void
    ) async throws {
        for try await delta in answer {
            try Task.checkCancellation()
            try await receive(delta)
        }
    }

    private func receive(_ delta: String, requiresCompleteReply: Bool) async throws {
        if let current {
            try current.receive(delta)
            return
        }
        let turn = makeAssistant()
        turns.append(.assistant(turn))
        current = turn
        try turn.receive(delta)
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

    init(onAction: @escaping @MainActor (ChatAction) -> Void) {
        self.onAction = onAction
    }

    /// The OpenUI Lang the answer draws.
    public var program: String {
        framedProgram ?? String(decoding: rawText.utf8.prefix(programBytes), as: UTF8.self)
    }

    /// Shows a stored answer, complete. One longer than `maxBytes` is
    /// refused, as a streamed one would have been.
    func restore(_ text: String) throws(ChatError) {
        guard text.utf8.count <= Self.maxBytes else { throw Self.tooLong }
        rawText = text
        framedProgram = OpenUIMessage.parse(text).content
        isStreaming = false
    }

    /// Takes `delta` and moves the program on. A delta that would take the
    /// answer past `maxBytes` is refused: the answer ends at the text before it.
    func receive(_ delta: String) throws(ChatError) {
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
