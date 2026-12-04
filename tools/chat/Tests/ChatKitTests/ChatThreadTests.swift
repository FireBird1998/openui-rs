import AppKit
import Foundation
@testable import OpenUI
import OpenUIIntelligentUI
import SwiftUI
import Testing
@testable import ChatKit

private let repository = URL(fileURLWithPath: #filePath)
    .deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()
    .deletingLastPathComponent().deletingLastPathComponent()

func conformance(_ path: String) throws -> String {
    try String(contentsOf: repository.appendingPathComponent("conformance/\(path)"), encoding: .utf8)
}

@MainActor private func thread(_ transport: RecordedTransport, key: String? = testKey) throws -> ChatThread {
    ChatThread(library: try ChatLibrary.intelligentUI(),
               gateway: ThesysGateway(keyStore: InMemoryKeyStore(key), transport: transport))
}

private func messages(of request: URLRequest) throws -> [JSONValue] {
    try JSONValue.parse(request.bodyText)["messages"]?.array ?? []
}

private func deltaEvent(_ text: String) -> String {
    let event = JSONValue.object([("choices", .array([.object([("delta", .object([("content", .string(text))]))])]))])
    return "data: " + event.compact + "\n\n"
}

@MainActor private func assistant(_ turn: ChatThread.Turn?) -> AssistantTurn? {
    if case let .assistant(answer)? = turn { answer } else { nil }
}

/// The booking form's state as the runtime reports a press inside it.
private let bookingState = JSONValue.object([("booking", .object([
    ("seat", .object([("value", .string("3A"))])),
    ("note", .object([("value", .string(""))])),
]))])

private let continuePress = ChatAction.continueConversation(label: "Continue", formState: .object([]), context: nil)
private let savePress = ChatAction.continueConversation(label: "Save", formState: bookingState,
                                                        context: .object([("page", .string("seat"))]))

@Suite(.serialized) @MainActor struct AChatThread {
    /// Upstream keeps no prompt for this library any more (its backend builds
    /// one from the exported spec), so the bundled prompt is checked against
    /// the library itself: one signature line for each component in the spec.
    @Test func theSystemPromptListsEveryComponentOfTheLibrary() throws {
        let library = try ChatLibrary.intelligentUI()
        let components = try #require(try JSONValue.parse(library.library.specJSON)["components"])
        guard case let .object(entries) = components else { Issue.record("no components in the spec"); return }
        let signatures = library.systemPrompt.split(separator: "\n").compactMap { line in
            line.firstMatch(of: /^([A-Z][A-Za-z0-9]*)\(/).map { String($0.1) }
        }
        #expect(Set(signatures) == Set(entries.map(\.key)))
        #expect(signatures.count == entries.count)
    }

    @Test func aMessageStreamsAnAnswerThatIsDrawnNatively() async throws {
        let transport = RecordedTransport(try .named("streamed-answer"))
        let chat = try thread(transport)
        chat.draft = "What is the capital of France?"
        chat.sendDraft()
        #expect(chat.draft.isEmpty)
        #expect(chat.isRunning)
        await chat.waitUntilIdle()

        #expect(!chat.isRunning)
        #expect(chat.error == nil)
        #expect(chat.turns.count == 2)
        guard case let .user(turn)? = chat.turns.first else { Issue.record("no user turn"); return }
        #expect(turn.text == "What is the capital of France?")
        let answer = try #require(assistant(chat.turns.last))
        #expect(answer.rawText.hasSuffix("Paris is the capital of France.\")])"))
        #expect(rootNode(drawnSession(answer))?.typeName == "Col")
        #expect(drawnTexts(answer) == ["Paris", "Paris is the capital of France."])
        #expect(!answer.isStreaming)
        #expect(drawnSession(answer).errors.isEmpty, "\(drawnSession(answer).errors)")
        #expect(answer.drawFailure == nil)

        let sent = try messages(of: try #require(transport.sent.first))
        #expect(sent.map { $0["role"]?.string } == ["system", "user"])
        #expect(sent[0]["content"]?.string == (try ChatLibrary.intelligentUI().systemPrompt))
        #expect(sent[1]["content"]?.string == "What is the capital of France?")
        #expect(try JSONValue.parse(transport.sent[0].bodyText)["model"]?.string == "anthropic/claude-sonnet-5.5")
    }

    @Test func theNextMessageSendsTheWholeThreadWithTheAnswerAsItsRawText() async throws {
        let transport = RecordedTransport(try .named("streamed-answer"), try .named("streamed-answer"))
        let chat = try thread(transport)
        chat.send("First")
        await chat.waitUntilIdle()
        let raw = try #require(assistant(chat.turns.last)).rawText
        chat.send("Second")
        await chat.waitUntilIdle()
        let sent = try messages(of: transport.sent[1])
        #expect(sent.map { $0["role"]?.string } == ["system", "user", "assistant", "user"])
        #expect(sent.map { $0["content"]?.string }.dropFirst() == ["First", raw, "Second"])
    }

    @Test func anAnswerFramedByMarkersDrawsOnlyItsContentSection() async throws {
        let chat = try thread(RecordedTransport(try .named("action-controls")))
        chat.send("Show booking controls")
        await chat.waitUntilIdle()
        let answer = try #require(assistant(chat.turns.last))
        #expect(answer.rawText.hasPrefix("Here are the booking controls.\n]]>openui:content?library=intelligent-ui\n"))
        #expect(childTypes(answer) == ["Button", "Form", "Button"])
        #expect(drawnSession(answer).errors.isEmpty, "\(drawnSession(answer).errors)")
    }

    @Test func aPressSendsTheActionAndDrawsTheReply() async throws {
        let transport = RecordedTransport(try .named("action-controls"), try .named("streamed-answer"))
        let library = try ChatLibrary.intelligentUI()
        let preferences = ChatPreferences(store: MemoryPreferences())
        let chat = ChatThread(library: library,
                              gateway: ThesysGateway(keyStore: InMemoryKeyStore(testKey), transport: transport),
                              preferences: preferences)
        chat.send("Show booking controls")
        await chat.waitUntilIdle()

        preferences.selectModel("openai/gpt-5.4-mini")
        chat.perform(continuePress)
        await chat.waitUntilIdle()

        #expect(chat.error == nil)
        #expect(chat.turns.count == 4)
        let second = try #require(transport.sent.dropFirst().first)
        #expect(try JSONValue.parse(second.bodyText)["model"]?.string == "openai/gpt-5.4-mini")
        let sent = try messages(of: second)
        #expect(sent.first?["content"]?.string == library.systemPrompt)
        let action = try #require(sent.last?["content"]?.string)
        let expected = "]]>openui:content\nContinue\n]]>openui:context\n[\"User clicked: Continue\",{}]"
        #expect(action.utf8.elementsEqual(expected.utf8))
        guard case let .user(turn)? = chat.turns.dropLast().last else { Issue.record("no action user turn"); return }
        #expect(turn.text == "Continue")
        #expect(turn.formData == nil)
        let reply = try #require(assistant(chat.turns.last))
        #expect(drawnTexts(reply) == ["Paris", "Paris is the capital of France."])
    }

    @Test(arguments: [
        ("http-error", "Invalid API key provided."),
        ("error-mid-stream", "The model is overloaded. Try again later."),
    ])
    func aFailedActionLeavesTheThreadAndNextRequestUnchanged(recording: String, message: String) async throws {
        try await assertActionRollback(try .named(recording), showing: message)
    }

    @Test func anAnswerPastTheSizeLimitLeavesNoActionOrAssistantTurn() async throws {
        let largeDelta = deltaEvent(String(repeating: " ", count: AssistantTurn.maxBytes / 2 + 1))
        try await assertActionRollback(Recording(status: 200, chunks: [largeDelta, largeDelta, "data: [DONE]\n\n"]),
                                       showing: AssistantTurn.tooLong.message)
    }

    private func assertActionRollback(_ refusal: Recording, showing message: String) async throws {
        let transport = RecordedTransport(try .named("action-controls"), refusal, try .named("streamed-answer"))
        let chat = try thread(transport)
        chat.send("Show booking controls")
        await chat.waitUntilIdle()
        let originalIDs = chat.turns.map(\.id)
        let originalHistory = chat.history.map { ($0.role, Data($0.content.utf8)) }

        chat.perform(savePress)
        let settled = await eventually { !chat.isRunning }
        #expect(settled)
        if !settled { chat.stop() }
        await chat.waitUntilIdle()

        #expect(chat.error == message)
        #expect(chat.turns.map(\.id) == originalIDs)
        #expect(chat.history.map(\.role) == originalHistory.map(\.0))
        #expect(chat.history.map { Data($0.content.utf8) } == originalHistory.map(\.1))

        let firstAttempt = try #require(transport.sent.last?.httpBody)
        chat.perform(savePress)
        await chat.waitUntilIdle()
        #expect(chat.error == nil)
        #expect(transport.sent.count == 3)
        let nextRequest = try #require(transport.sent.last?.httpBody)
        #expect(nextRequest == firstAttempt)
    }

    @Test func actionAnswerFinishesAtDoneEvenIfTransportDoesNotClose() async throws {
        var parked = try Recording.named("streamed-answer")
        parked.hold = true
        let transport = RecordedTransport(try .named("action-controls"), parked, try .named("streamed-answer"))
        let chat = try thread(transport)
        chat.send("Show booking controls")
        await chat.waitUntilIdle()
        chat.perform(continuePress)

        let settled = await eventually { !chat.isRunning }
        #expect(settled)
        if !settled { chat.stop() }
        await chat.waitUntilIdle()
        #expect(transport.holding.isSet)
        #expect(transport.cancelled.isSet)
        #expect(chat.error == nil)
        #expect(chat.turns.count == 4)
        let reply = try #require(assistant(chat.turns.last))
        #expect(drawnTexts(reply) == ["Paris", "Paris is the capital of France."])

        chat.perform(continuePress)
        await chat.waitUntilIdle()
        #expect(transport.sent.count == 3)
        #expect(chat.turns.count == 6)
        #expect(chat.error == nil)
    }

    @Test func terminalMarkerEndsTheRequestWithoutWaitingForEOF() async throws {
        let text = "root = Text(\"Complete reply\")"
        let prefix = deltaEvent(text) + "data: [DONE]\n"
        let (remaining, release) = AsyncStream<UInt8>.makeStream()
        defer { release.finish() }
        // A complete event, then extra bytes and a transport that stays open.
        let transport = ProbedTransport(status: 200, body: prefix + "\n" + deltaEvent("ignored"), remaining: remaining)
        let chat = ChatThread(library: try ChatLibrary.intelligentUI(),
                              gateway: ThesysGateway(keyStore: InMemoryKeyStore(testKey), transport: transport))
        chat.send("Hello")

        let settled = await eventually { !chat.isRunning }
        #expect(settled)
        if !settled { chat.stop() }
        await chat.waitUntilIdle()
        #expect(transport.released.isSet)
        #expect(transport.pulls.count == prefix.utf8.count)
        #expect(chat.error == nil)
        let reply = try #require(assistant(chat.turns.last))
        #expect(reply.rawText == text)
        #expect(drawnTexts(reply) == ["Complete reply"])
        #expect(!reply.isStreaming)
    }

    @Test func stoppingAnActionKeepsItsPartialReply() async throws {
        let transport = RecordedTransport(try .named("action-controls"), try .named("stopped-mid-answer"))
        let chat = try thread(transport)
        chat.send("Show booking controls")
        await chat.waitUntilIdle()
        chat.perform(continuePress)
        #expect(await eventually { transport.holding.isSet && assistant(chat.turns.last)?.rawText.contains("Paris") == true })
        chat.stop()
        await chat.waitUntilIdle()

        #expect(transport.cancelled.isSet)
        #expect(chat.error == nil)
        #expect(chat.turns.count == 4)
        let reply = try #require(assistant(chat.turns.last))
        #expect(drawnTexts(reply) == ["Paris"])
        #expect(!reply.isStreaming)
    }

    @Test func submittingAnEarlierAnswersFormSendsTheWholeRecordedThreadAndDrawsTheReply() async throws {
        let transport = RecordedTransport(try .named("action-controls"), try .named("streamed-answer"),
                                          try .named("streamed-answer"))
        let chat = try thread(transport)
        chat.send("Show booking controls")
        await chat.waitUntilIdle()
        let first = try #require(assistant(chat.turns.last))
        chat.perform(.continueConversation(label: "Continue", formState: bookingState, context: nil))
        await chat.waitUntilIdle()
        chat.perform(savePress)
        await chat.waitUntilIdle()

        #expect(chat.error == nil)
        #expect(chat.turns.count == 6)
        #expect(transport.sent.count == 3)
        let request = try #require(transport.sent.dropFirst(2).first)
        let actual = try messages(of: request)
        let expectedURL = try #require(Bundle.module.url(forResource: "action-thread-request", withExtension: "json",
                                                           subdirectory: "Recordings"))
        let expected = try #require(JSONValue.parse(String(contentsOf: expectedURL, encoding: .utf8))["messages"]?.array)
        #expect(actual.first?["role"]?.string == "system")
        #expect(actual.first?["content"]?.string == (try ChatLibrary.intelligentUI().systemPrompt))
        #expect(actual.dropFirst().map { $0["role"]?.string } == expected.map { $0["role"]?.string })
        #expect(actual.dropFirst().map { $0["content"]?.string.map { Array($0.utf8) } } ==
                expected.map { $0["content"]?.string.map { Array($0.utf8) } })
        let reply = try #require(assistant(chat.turns.last))
        #expect(reply.id != first.id)
        #expect(drawnTexts(reply) == ["Paris", "Paris is the capital of France."])
    }

    @Test func browserOpensOnlyAbsoluteHTTPAndHTTPS() throws {
        let expected = ["http://example.com/guide", "https://example.com/guide?q=1#forms"]
        let destinations = expected + [
            "/guide", "//example.com/guide", "https:///guide", "http:guide",
            "ftp://example.com/guide", "file:///guide", "javascript:void(0)",
        ]
        let transport = RecordedTransport()
        var opened: [URL] = []
        let chat = ChatThread(library: try ChatLibrary.intelligentUI(),
                              gateway: ThesysGateway(keyStore: InMemoryKeyStore(testKey), transport: transport),
                              openBrowser: { opened.append($0) })
        for destination in destinations { chat.perform(.openURL(destination)) }

        #expect(opened.map(\.absoluteString) == expected)
        #expect(chat.turns.isEmpty)
        #expect(transport.sent.isEmpty)
    }

    @Test func aClickMadeBubbleShowsItsLabelAndOnlyTheNonemptyFormFields() async throws {
        let chat = try thread(RecordedTransport(try .named("action-controls"), try .named("streamed-answer")))
        chat.send("Show booking controls")
        await chat.waitUntilIdle()
        chat.perform(savePress)
        await chat.waitUntilIdle()

        guard case let .user(turn)? = chat.turns.dropLast().last else { Issue.record("no action user turn"); return }
        #expect(turn.text == "Save")
        let formData = try #require(turn.formData)
        #expect(formData.title == "Form data (1 field)")
        #expect(formData.fields.map(\.label) == ["seat"])
        #expect(formData.fields.map(\.value) == ["3A"])
    }

    @Test func aFormDisclosureShowsItsTitleAndRevealsFieldsWhenOpened() async throws {
        let raw = OpenUIMessage.actionUserMessage(label: "Save", formState: .object([
            ("seat", .object([("value", .string("3A"))])),
            ("note", .object([("value", .string("Window seat"))])),
        ]), context: nil)
        let turn = UserTurn(rawText: raw, text: "Save", parsed: OpenUIMessage.parse(raw))
        _ = NSApplication.shared
        let host = NSHostingView(rootView: UserBubble(turn: turn)
            .environment(\.accessibilityEnabled, true)
            .frame(width: 350)
            .transaction { $0.animation = nil })
        let window = NSWindow(contentRect: CGRect(x: 60, y: 60, width: 350, height: 200),
                              styleMask: [.titled], backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        defer { window.close() }
        window.contentView = host
        window.makeKeyAndOrderFront(nil)
        host.layoutSubtreeIfNeeded()

        let title = "Form data (2 fields)"
        let fields = ["seat:", "3A", "note:", "Window seat"]
        #expect(await eventually { accessibilityNodes(host).contains { accessibilityText($0).contains(title) } })
        let collapsed = accessibilityNodes(host).flatMap(accessibilityText)
        #expect(collapsed.contains("Save"), "\(collapsed)")
        #expect(fields.allSatisfy { !collapsed.contains($0) }, "\(collapsed)")
        let toggle = try #require(accessibilityNodes(host).first { accessibilityText($0).contains(title) }, "\(collapsed)")
        #expect(toggle.accessibilityPerformPress?() == true)
        let revealed = await eventually {
            host.layoutSubtreeIfNeeded()
            let expanded = accessibilityNodes(host).flatMap(accessibilityText)
            return fields.allSatisfy { expanded.contains($0) }
        }
        #expect(revealed, "\(accessibilityNodes(host).flatMap(accessibilityText))")
    }

    @Test func aFlatFormUsesTheTemplatesFieldValueText() throws {
        let raw = OpenUIMessage.actionUserMessage(label: "Save", formState: .object([
            ("choice", .object([("value", .array([.string("A"), .null, .string("B")]))])),
            ("checked", .object([("value", .bool(false))])),
            ("numbers", .object([("value", .array([.number(1e20), .number(1e-6), .number(1e-7)]))])),
            ("unset", .object([("value", .null)])),
        ]), context: nil)
        let turn = UserTurn(rawText: raw, text: "Save", parsed: OpenUIMessage.parse(raw))
        let formData = try #require(turn.formData)
        #expect(formData.title == "Form data (3 fields)")
        #expect(formData.fields.map(\.label) == ["choice", "checked", "numbers"])
        #expect(formData.fields.map(\.value) == ["A,,B", "false", "100000000000000000000,0.000001,1e-7"])
    }

    @Test func stopEndsTheRequestAndLeavesThePartialAnswer() async throws {
        let transport = RecordedTransport(try .named("stopped-mid-answer"))
        let chat = try thread(transport)
        chat.send("What is the capital of France?")
        #expect(await eventually { transport.holding.isSet && assistant(chat.turns.last)?.rawText.contains("Paris") == true })
        #expect(chat.isRunning)
        // While it runs, a second send does nothing.
        #expect(!chat.send("Another"))

        chat.stop()
        await chat.waitUntilIdle()
        #expect(transport.cancelled.isSet)
        #expect(!chat.isRunning)
        #expect(chat.error == nil)
        #expect(chat.turns.count == 2)
        let answer = try #require(assistant(chat.turns.last))
        #expect(answer.rawText == "root = Col([title, card])\ntitle = Title(\"Paris\", \"lg\")\n")
        #expect(drawnTexts(answer) == ["Paris"])
        #expect(answer.drawFailure == nil, "\(answer.drawFailure ?? "")")
        #expect(!answer.isStreaming)
    }

    @Test func anHTTPErrorShowsTheCalloutWithTheGatewaysMessageAndRestoresTheEmptyThread() async throws {
        let chat = try thread(RecordedTransport(try .named("http-error")))
        chat.draft = "Hello"
        chat.sendDraft()
        await chat.waitUntilIdle()
        #expect(chat.error == "Invalid API key provided.")
        #expect(chat.turns.isEmpty)
        #expect(!chat.isRunning)
    }

    @Test(arguments: [
        ("http-error", "Invalid API key provided.", "anthropic/claude-sonnet-5.5"),
        ("error-mid-stream", "The model is overloaded. Try again later.", "anthropic/claude-sonnet-5.5"),
        ("default-model-refused-http", "The model anthropic/claude-sonnet-5.5 does not exist.", "google/gemini-3.6-flash-free"),
        ("default-model-refused-sse", "Unknown model: anthropic/claude-sonnet-5.5", "google/gemini-3.6-flash-free"),
    ])
    func aGatewayFailureLeavesExistingHistoryAndTheNextRequestUnchanged(
        recording: String, message: String, nextModel: String
    ) async throws {
        let success = try Recording.named("streamed-answer")
        let transport = RecordedTransport(success, try .named(recording), success)
        let chat = ChatThread(library: try ChatLibrary.intelligentUI(),
                              gateway: ThesysGateway(keyStore: InMemoryKeyStore(testKey), transport: transport),
                              preferences: ChatPreferences(store: MemoryPreferences()))
        chat.send("A committed message")
        await chat.waitUntilIdle()
        let originalIDs = chat.turns.map(\.id)
        let originalHistory = chat.history
        let originalRequest = try #require(transport.sent.first)
        let systemMessage = try #require(try messages(of: originalRequest).first)
        let rawReply = try #require(assistant(chat.turns.last)).rawText

        chat.send("A failed message")
        await chat.waitUntilIdle()
        #expect(chat.error == message)
        #expect(chat.turns.map(\.id) == originalIDs)
        #expect(chat.history == originalHistory)
        #expect(transport.sent.count == 2)

        chat.send("A fresh message")
        #expect(chat.error == nil)
        await chat.waitUntilIdle()
        #expect(chat.error == nil)
        #expect(transport.sent.count == 3)
        let next = try #require(transport.sent.last)
        #expect(try JSONValue.parse(next.bodyText)["model"]?.string == nextModel)
        let sentMessages = try messages(of: next)
        #expect(sentMessages.map { $0["role"]?.string } == ["system", "user", "assistant", "user"])
        #expect(sentMessages.first == systemMessage)
        #expect(sentMessages.dropFirst().map { $0["content"]?.string } == ["A committed message", rawReply, "A fresh message"])
    }

    @Test func withoutAKeyTheCalloutAsksForOne() async throws {
        let transport = RecordedTransport(try .named("streamed-answer"))
        let chat = try thread(transport, key: nil)
        chat.send("Hello")
        await chat.waitUntilIdle()
        #expect(chat.error == "Add your Thesys API key in Settings.")
        #expect(chat.turns.isEmpty)
        #expect(transport.sent.isEmpty)
    }

    @Test func aBlankMessageIsNotSent() throws {
        let transport = RecordedTransport(try .named("streamed-answer"))
        let chat = try thread(transport)
        chat.draft = "  \n "
        chat.sendDraft()
        #expect(chat.turns.isEmpty)
        #expect(chat.draft == "  \n ")
        #expect(!chat.isRunning)
    }

    @Test func anAnswerWithNoProgramDrawsNothing() async throws {
        let prose = "data: {\"choices\":[{\"delta\":{\"content\":\"Just words, no program.\"}}]}\n\ndata: [DONE]\n\n"
        let chat = try thread(RecordedTransport(Recording(status: 200, chunks: [prose])))
        chat.send("Hello")
        await chat.waitUntilIdle()
        let answer = try #require(assistant(chat.turns.last))
        #expect(answer.rawText == "Just words, no program.")
        #expect(chat.error == nil)
        #expect(drawnTexts(answer).isEmpty)
        #expect(answer.drawFailure == nil)
    }

    @Test(arguments: [16 << 10, 200])
    func anEndlessAnswerEndsAtTheSizeLimit(filler: Int) async throws {
        // 16 KiB statements reach the limit in about 64 deltas, 200-byte
        // ones in about 5,000.
        let transport = EndlessTransport(filler: filler)
        let chat = ChatThread(library: try ChatLibrary.intelligentUI(),
                              gateway: ThesysGateway(keyStore: InMemoryKeyStore(testKey), transport: transport))
        chat.send("Never stop")
        await chat.waitUntilIdle()
        #expect(!chat.isRunning)
        #expect(chat.error == nil)
        #expect(chat.turns.count == 2)
        let answer = try #require(assistant(chat.turns.last))
        #expect(answer.drawFailure == AssistantTurn.tooLong.message)
        // The app's copy is within the limit, and one more event would have passed it.
        #expect(answer.rawText.utf8.count <= AssistantTurn.maxBytes)
        #expect(answer.rawText.utf8.count + filler > AssistantTurn.maxBytes)
        // Read no further than the refused event: its text plus each event's JSON around it.
        #expect(transport.bytesRead.count < AssistantTurn.maxBytes * 3 / 2)
        #expect(await eventually { transport.released.isSet })
        #expect(drawnTexts(answer) == ["Endless"])
        #expect(!answer.isStreaming)
    }

    @Test func aLongAnswerInSmallDeltasDrawsAsItsWholeTextDoes() async throws {
        let cards = (1...60).map { k in
            "c\(k) = Card([h\(k), t\(k)])\nh\(k) = Title(\"Section \(k)\", \"md\")\n"
                + "t\(k) = Text(\"\(k): \(String(repeating: "lorem ipsum ", count: 8))\")\n"
        }
        let text = "root = Col([" + (1...60).map { "c\($0)" }.joined(separator: ", ") + "])\n" + cards.joined()
        var deltas: [String] = []
        var rest = Substring(text)
        while !rest.isEmpty {
            deltas.append(String(rest.prefix(50)))
            rest = rest.dropFirst(50)
        }
        let events = deltas.map(deltaEvent)
        let chat = try thread(RecordedTransport(Recording(status: 200, chunks: [events.joined() + "data: [DONE]\n\n"])))
        chat.send("Sixty cards")
        await chat.waitUntilIdle()
        #expect(chat.error == nil)
        let answer = try #require(assistant(chat.turns.last))
        #expect(answer.rawText == text)
        #expect(answer.drawFailure == nil)
        #expect(answer.program == text)
        #expect(drawnTexts(answer) == drawnTexts(drawnSession(text)))
        #expect(drawnTexts(answer).count == 120)
    }

    /// A drawn answer's controls reach the thread as actions: a real press
    /// in a window, through the runtime's event, becomes the next user turn.
    @Test func pressingADrawnButtonInAWindowSendsTheAction() async throws {
        let transport = RecordedTransport(try .named("action-controls"), try .named("streamed-answer"))
        var opened: [URL] = []
        let chat = ChatThread(library: try ChatLibrary.intelligentUI(),
                              gateway: ThesysGateway(keyStore: InMemoryKeyStore(testKey), transport: transport),
                              openBrowser: { opened.append($0) })
        chat.send("Show booking controls")
        await chat.waitUntilIdle()
        let answer = try #require(assistant(chat.turns.last))

        _ = NSApplication.shared
        let host = NSHostingView(rootView: AnswerView(answer: answer)
            .openUILibrary(IntelligentUI.library)
            .environment(\.accessibilityEnabled, true)
            .frame(width: 480, height: 400, alignment: .topLeading))
        let window = NSWindow(contentRect: CGRect(x: 60, y: 60, width: 480, height: 400),
                              styleMask: [.titled], backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        defer { window.close() }
        window.contentView = host
        window.makeKeyAndOrderFront(nil)
        host.layoutSubtreeIfNeeded()

        let found = await eventually {
            host.layoutSubtreeIfNeeded()
            return accessibilityNodes(host).contains { accessibilityText($0).contains("Continue") }
        }
        try #require(found, "\(accessibilityNodes(host).flatMap(accessibilityText))")
        let button = try #require(accessibilityNodes(host).first {
            accessibilityText($0).contains("Continue") && $0.accessibilityPerformPress != nil
        })
        // A link button reaches the thread through `.onOpenUIAction` as `.openURL`.
        let docs = try #require(accessibilityNodes(host).first {
            accessibilityText($0).contains("Docs") && $0.accessibilityPerformPress != nil
        })
        #expect(docs.accessibilityPerformPress?() == true)
        #expect(await eventually { opened.map(\.absoluteString) == ["https://example.com/guide?q=1#forms"] },
                "\(opened)")
        #expect(button.accessibilityPerformPress?() == true)
        #expect(await eventually { transport.sent.count == 2 })
        await chat.waitUntilIdle()

        #expect(chat.error == nil)
        guard case let .user(turn)? = chat.turns.dropLast().last else { Issue.record("no action user turn"); return }
        #expect(turn.text == "Continue")
        let sent = try messages(of: try #require(transport.sent.last))
        let action = try #require(sent.last?["content"]?.string)
        #expect(action.hasPrefix("]]>openui:content\nContinue\n]]>openui:context\n[\"User clicked: Continue\","), "\(action)")
    }
}

@MainActor func accessibilityNodes(_ root: NSView) -> [AnyObject] {
    var pending: [AnyObject] = [root]
    var result: [AnyObject] = []
    while let node = pending.popLast() {
        result.append(node)
        pending.append(contentsOf: (node.accessibilityChildren?() ?? []).map { $0 as AnyObject })
    }
    return result
}

@MainActor func accessibilityText(_ node: AnyObject) -> [String] {
    let value: (() -> Any?)? = node.accessibilityValue
    return [node.accessibilityLabel?(), node.accessibilityTitle?(), value?() as? String].compactMap { $0 }
}
