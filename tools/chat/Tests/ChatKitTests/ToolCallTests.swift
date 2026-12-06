import Foundation
import OpenUIIntelligentUI
import SwiftUI
import Testing
@testable import ChatKit

// #155: the model calls the enabled tools of connected servers, each answer
// shows its "Behind the scenes" timeline, and a changing tool asks first.

let notion = URL(string: "https://mcp.notion.example/mcp")!
let other = URL(string: "https://mcp.other.example/mcp")!

/// A tool the fake toolbox offers.
func offered(_ name: String, on server: URL = notion, readOnly: Bool = true,
             description: String? = nil) -> OfferedTool {
    OfferedTool(server: server, name: name, description: description ?? "Does \(name).",
                inputSchema: .object([("type", .string("object"))]), readOnly: readOnly)
}

/// The toolbox the chat thread uses, in memory: it keeps every call, answers
/// with a canned MCP result per tool, and can hold a call until it is
/// cancelled.
@MainActor final class FakeToolbox: ChatToolbox {
    struct Call: Equatable {
        let server: URL
        let name: String
        let arguments: JSONValue
    }

    var tools: [OfferedTool]
    var results: [String: String]
    var holds: Set<String> = []
    private(set) var calls: [Call] = []
    private(set) var allowed: [ToolKey] = []
    /// Whether the person approved each call, in order.
    private(set) var approvals: [Bool] = []
    private(set) var cancelledCalls = 0
    private(set) var holding = false
    private var released = false

    init(_ tools: [OfferedTool], results: [String: String] = [:]) {
        self.tools = tools
        self.results = results
    }

    /// Lets a held call, and every later one, answer.
    func release() { released = true }

    func offeredTools() -> [OfferedTool] { tools }
    func isAlwaysAllowed(_ tool: OfferedTool) -> Bool { allowed.contains(tool.key) }
    // No checks of its own, so the thread's are what the tests see.
    func alwaysAllow(_ tool: OfferedTool) -> Bool {
        allowed.append(tool.key)
        return true
    }

    func call(_ tool: OfferedTool, arguments: JSONValue, approved: Bool) async throws -> String {
        calls.append(Call(server: tool.server, name: tool.name, arguments: arguments))
        approvals.append(approved)
        if holds.contains(tool.name) && !released {
            holding = true
            defer { holding = false }
            while !Task.isCancelled && !released { try? await Task.sleep(for: .milliseconds(2)) }
            if !released {
                cancelledCalls += 1
                throw CancellationError()
            }
        }
        return results[tool.name] ?? #"{"content":[{"type":"text","text":"ok"}]}"#
    }
}

/// A recording with its `{{name}}` placeholders replaced by model-facing names.
func recording(_ name: String, aliases tools: [OfferedTool]) throws -> Recording {
    var recording = try Recording.named(name)
    recording.chunks = recording.chunks.map { chunk in
        tools.reduce(chunk) { $0.replacingOccurrences(of: "{{\($1.name)}}", with: $1.alias) }
    }
    return recording
}

/// One model reply that calls `tool` once with `arguments`. A finished reply
/// ends as OpenAI's do, with `finish_reason: tool_calls` and `[DONE]`; an
/// unfinished one ends at the end of the body.
func toolCallReply(_ tool: OfferedTool, id: String, arguments: String = "{}", finished: Bool = true) -> Recording {
    let call = JSONValue.object([
        ("index", .number(0)), ("id", .string(id)), ("type", .string("function")),
        ("function", .object([("name", .string(tool.alias)), ("arguments", .string(arguments))])),
    ])
    let delta = JSONValue.object([("choices", .array([.object([
        ("index", .number(0)), ("delta", .object([("tool_calls", .array([call]))])),
    ])]))])
    let finish = #"data: {"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}"# + "\n\n"
    return Recording(status: 200, chunks: ["data: " + delta.compact + "\n\n"] + (finished ? [finish, "data: [DONE]\n\n"] : []))
}

/// One finished model reply that calls `tool` `count` times, each call its
/// own index, with text before the calls.
func manyToolCallsReply(_ tool: OfferedTool, count: Int, text: String? = nil) -> Recording {
    let calls = (0..<count).map { index in
        JSONValue.object([
            ("index", .number(Double(index))), ("id", .string("call_\(index)")), ("type", .string("function")),
            ("function", .object([("name", .string(tool.alias)), ("arguments", .string("{}"))])),
        ])
    }
    var chunks: [String] = []
    if let text {
        chunks.append("data: " + JSONValue.object([("choices", .array([.object([
            ("index", .number(0)), ("delta", .object([("content", .string(text))])),
        ])]))]).compact + "\n\n")
    }
    let delta = JSONValue.object([("choices", .array([.object([
        ("index", .number(0)), ("delta", .object([("tool_calls", .array(calls))])),
    ])]))])
    chunks.append("data: " + delta.compact + "\n\n")
    chunks.append(#"data: {"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}"# + "\n\n")
    chunks.append("data: [DONE]\n\n")
    return Recording(status: 200, chunks: chunks)
}

/// A window that is never put on screen, holding `content`: enough for a
/// view's AppKit parts to join it and see it close.
@MainActor final class UnshownWindow {
    let window: NSWindow
    private let host: NSHostingView<AnyView>

    init(_ content: some View) {
        _ = NSApplication.shared
        host = NSHostingView(rootView: AnyView(content.frame(width: 700, height: 600)))
        window = NSWindow(contentRect: CGRect(x: -20000, y: -20000, width: 700, height: 600),
                          styleMask: [.borderless], backing: .buffered, defer: true)
        window.isReleasedWhenClosed = false
        window.contentView = host
        host.layoutSubtreeIfNeeded()
    }
}

private func body(_ request: URLRequest) throws -> JSONValue { try JSONValue.parse(request.bodyText) }

@MainActor private func lastAnswer(_ chat: ChatThread) -> AssistantTurn? {
    if case let .assistant(answer)? = chat.turns.last { answer } else { nil }
}

/// The round-trip tools: a read-only lookup, a read-only search that reports
/// an error, and a page creation that changes data.
private let lookup = offered("lookup")
private let search = offered("search")
private let createPage = offered("create_page", readOnly: false)
private let results = [
    "lookup": #"{"content":[{"type":"text","text":"ignored"}],"structuredContent":{"temp":21}}"#,
    "search": #"{"content":[{"type":"text","text":"Search is down"}],"isError":true}"#,
    "create_page": #"{"content":[{"type":"text","text":"{\"id\":\"p1\"}"}]}"#,
]

@Suite(.serialized) @MainActor struct ToolCalls {
    private func chat(_ transport: RecordedTransport, toolbox: FakeToolbox) async throws -> ChatThread {
        ChatThread(library: try ChatLibrary.intelligentUI(),
                   gateway: ThesysGateway(keyStore: InMemoryKeyStore(testKey), transport: transport),
                   toolbox: toolbox)
    }

    // MARK: Acceptance criterion 1

    @Test func twoRoundsOfToolCallsSendTheRightRequestsShowTheTimelineAndStoreTheItems() async throws {
        let tools = [lookup, search, createPage]
        let transport = RecordedTransport(
            try recording("tools-round-1", aliases: tools), try recording("tools-round-2", aliases: tools),
            try recording("tools-final", aliases: tools), try .named("threads-token"),
            try .named("workspace-created"), try .named("threads-appended"))
        let toolbox = FakeToolbox(tools, results: results)
        toolbox.holds = ["lookup"]
        let keyStore = InMemoryKeyStore(testKey)
        let chats = ChatThreads(library: try ChatLibrary.intelligentUI(),
                                gateway: ThesysGateway(keyStore: keyStore, transport: transport),
                                storage: ThesysConversations(keyStore: keyStore, transport: transport),
                                preferences: ChatPreferences(store: MemoryPreferences()), toolbox: toolbox)
        let chat = chats.thread
        #expect(chat.send("Plan a day in Paris"))

        // The held lookup shows as running in the answer's timeline.
        try #require(await eventually { toolbox.holding })
        let answer = try #require(lastAnswer(chat))
        #expect(answer.steps.map(\.status) == [.running])
        #expect(answer.steps.first?.shownName == "lookup")
        #expect(answer.steps.first?.server == notion)
        toolbox.release()

        try #require(await eventually { chat.pendingApproval != nil })
        let approval = try #require(chat.pendingApproval)
        #expect(approval.shownName == "create_page")
        #expect(approval.server == notion)
        #expect(approval.arguments == #"{"title":"Paris"}"#)
        #expect(answer.steps.map(\.status) == [.finished, .failed, .waiting])
        #expect(toolbox.calls.map(\.name) == ["lookup", "search"])
        chat.allow()
        await chat.waitUntilIdle()

        #expect(chat.error == nil)
        #expect(answer.notice == nil)
        #expect(answer.steps.map(\.status) == [.finished, .failed, .finished])
        #expect(toolbox.calls == [
            .init(server: notion, name: "lookup", arguments: .object([("city", .string("Paris"))])),
            .init(server: notion, name: "search", arguments: .object([("q", .string("museums"))])),
            .init(server: notion, name: "create_page", arguments: .object([("title", .string("Paris"))])),
        ])
        #expect(drawnTexts(answer) == ["Done"])

        // Three model calls, each offering the tools; the later ones carry the
        // calls and their results, structured content first.
        let generations = transport.sent.prefix(3)
        #expect(generations.allSatisfy { $0.url?.path == "/v1/embed/chat/completions" })
        for request in generations {
            let offeredTools = try body(request)["tools"]?.array ?? []
            #expect(offeredTools.map { $0["type"]?.string } == ["function", "function", "function"])
            #expect(offeredTools.map { $0["function"]?["name"]?.string } == tools.map(\.alias))
            #expect(offeredTools.first?["function"]?["description"]?.string == "Does lookup.")
            #expect(offeredTools.first?["function"]?["parameters"] == .object([("type", .string("object"))]))
        }
        let second = try body(transport.sent[1])["messages"]?.array ?? []
        #expect(second.map { $0["role"]?.string } == ["system", "user", "assistant", "tool", "tool"])
        #expect(second[2]["content"] == .null)
        #expect(second[2]["tool_calls"]?.array?.map { $0["id"]?.string } == ["call_lookup", "call_search"])
        #expect(second[2]["tool_calls"]?.array?.first?["function"]?["name"]?.string == lookup.alias)
        #expect(second[2]["tool_calls"]?.array?.first?["function"]?["arguments"]?.string == #"{"city":"Paris"}"#)
        #expect(second[3]["tool_call_id"]?.string == "call_lookup")
        #expect(second[3]["content"]?.string == #"{"temp":21}"#)
        #expect(second[4]["tool_call_id"]?.string == "call_search")
        #expect(second[4]["content"]?.string == "Error: Search is down")
        let third = try body(transport.sent[2])["messages"]?.array ?? []
        #expect(third.map { $0["role"]?.string }
            == ["system", "user", "assistant", "tool", "tool", "assistant", "tool"])
        #expect(third[5]["content"]?.string == "Saving that.")
        #expect(third[6]["content"]?.string == #"{"id":"p1"}"#)

        // The turn is stored as the template's server stores it: the calls and
        // their outputs between the person's message and the final answer.
        #expect(await eventually { chats.selectedID == "created" })
        let append = try #require(transport.sent.last)
        #expect(append.url?.path == "/v1/conversations/created/items")
        let items = try body(append)["items"]?.array ?? []
        #expect(items.map { $0["type"]?.string } == [
            "message", "function_call", "function_call", "function_call_output", "function_call_output",
            "message", "function_call", "function_call_output", "message",
        ])
        #expect(items[1]["call_id"]?.string == "call_lookup")
        #expect(items[1]["name"]?.string == lookup.alias)
        #expect(items[1]["arguments"]?.string == #"{"city":"Paris"}"#)
        #expect(items[4]["output"]?.string == "Error: Search is down")
        #expect(items[5]["content"]?.array?.first?["text"]?.string == "Saving that.")
        // A reply's text starts on a new line after the last reply's text.
        #expect(items[8]["content"]?.array?.first?["text"]?.string == "\n" + #"root = Col([Text("Done")])"#)
    }

    @Test func storedToolItemsReadBackIntoOneTurnWithItsTimeline() async throws {
        let tools = [lookup, search, createPage]
        let transport = RecordedTransport(
            try recording("tools-round-1", aliases: tools), try recording("tools-round-2", aliases: tools),
            try recording("tools-final", aliases: tools))
        let toolbox = FakeToolbox(tools, results: results)
        let chat = try await chat(transport, toolbox: toolbox)
        chat.send("Plan a day in Paris")
        try #require(await eventually { chat.pendingApproval != nil })
        chat.allow()
        await chat.waitUntilIdle()
        let stored = chat.history

        // What Conversations reads back is what it wrote.
        let written = ThesysConversations.items(for: stored)
        let read = written.compactMap(ThesysConversations.message)
        let merged = ThesysConversations.merge(read)
        #expect(merged == stored)

        let reopened = try await self.chat(RecordedTransport(), toolbox: toolbox)
        try await reopened.restore(merged)
        #expect(reopened.turns.count == 2)
        let answer = try #require(lastAnswer(reopened))
        #expect(answer.steps.map(\.shownName) == ["lookup", "search", "create_page"])
        #expect(answer.steps.map(\.status) == [.finished, .failed, .finished])
        #expect(answer.steps.map(\.result) == [#"{"temp":21}"#, "Error: Search is down", #"{"id":"p1"}"#])
        #expect(drawnTexts(answer) == ["Done"])
        #expect(reopened.history == stored)
    }

    // MARK: Acceptance criterion 2

    @Test func aChangingToolWaitsForThePersonAndDecliningSendsTheModelARefusal() async throws {
        let transport = RecordedTransport(toolCallReply(createPage, id: "call_1", arguments: #"{"title":"X"}"#),
                                          try .named("streamed-answer"))
        let toolbox = FakeToolbox([createPage])
        let chat = try await chat(transport, toolbox: toolbox)
        chat.send("Make a page")
        try #require(await eventually { chat.pendingApproval != nil })
        // Nothing runs, and no further model call is made, while it waits.
        try await Task.sleep(for: .milliseconds(50))
        #expect(toolbox.calls.isEmpty)
        #expect(transport.sent.count == 1)
        #expect(chat.isRunning)

        chat.decline()
        await chat.waitUntilIdle()
        #expect(chat.pendingApproval == nil)
        #expect(toolbox.calls.isEmpty)
        #expect(toolbox.allowed.isEmpty)
        #expect(lastAnswer(chat)?.steps.map(\.status) == [.declined])
        let messages = try body(try #require(transport.sent.last))["messages"]?.array ?? []
        #expect(messages.last?["role"]?.string == "tool")
        #expect(messages.last?["tool_call_id"]?.string == "call_1")
        #expect(messages.last?["content"]?.string == Template.toolDeclined)
        #expect(chat.error == nil)
    }

    @Test func alwaysAllowRunsTheToolAndLaterCallsOfItDoNotAsk() async throws {
        let deletePage = offered("delete_page", readOnly: false)
        let transport = RecordedTransport(
            toolCallReply(createPage, id: "call_1"), toolCallReply(createPage, id: "call_2"),
            toolCallReply(deletePage, id: "call_3"), try .named("streamed-answer"))
        let toolbox = FakeToolbox([createPage, deletePage])
        let chat = try await chat(transport, toolbox: toolbox)
        chat.send("Make two pages and delete one")
        try #require(await eventually { chat.pendingApproval != nil })
        chat.allowAlways()
        try #require(await eventually { chat.pendingApproval != nil })
        // The second create ran without asking; the delete, another tool, asks.
        #expect(chat.pendingApproval?.shownName == "delete_page")
        #expect(toolbox.calls.map(\.name) == ["create_page", "create_page"])
        #expect(toolbox.allowed == [createPage.key])
        chat.allow()
        await chat.waitUntilIdle()
        #expect(toolbox.allowed == [createPage.key])
        #expect(toolbox.calls.map(\.name) == ["create_page", "create_page", "delete_page"])
    }

    @Test func theChatShowsTheApprovalPromptAndTheAnswersTimeline() async throws {
        let transport = RecordedTransport(toolCallReply(createPage, id: "call_1", arguments: #"{"title":"X"}"#),
                                          try .named("streamed-answer"))
        let toolbox = FakeToolbox([createPage])
        let chat = try await chat(transport, toolbox: toolbox)
        let view = MountedChatContent(ChatView(thread: chat), width: 700, height: 600)
        defer { view.close() }
        chat.send("Make a page")
        try #require(await eventually { view.button(named: Template.alwaysAllowTool) != nil })
        let texts = view.accessibilityNodes().flatMap { view.accessibilityText(of: $0) }
        #expect(texts.contains { $0.contains("Allow create_page?") }, "\(texts)")
        #expect(texts.contains { $0.contains(notion.absoluteString) }, "\(texts)")
        #expect(view.button(named: Template.declineTool) != nil)
        #expect(view.button(named: Template.alwaysAllowTool)?.accessibilityPerformPress?() == true)
        await chat.waitUntilIdle()
        #expect(toolbox.allowed == [createPage.key])
        #expect(toolbox.calls.map(\.name) == ["create_page"])
        #expect(await eventually { view.button(named: Template.alwaysAllowTool) == nil })

        // The answer's timeline, in the answer bubble the thread draws. The
        // thread's lazy scroll view keeps its rows out of an offscreen
        // window's tree, so the bubble is mounted as the thread mounts it,
        // in a key window, as the form disclosure test mounts a user bubble.
        let answer = try #require(lastAnswer(chat))
        #expect(answer.steps.map(\.status) == [.finished])
        let host = NSHostingView(rootView: AnswerBubble(answer: answer)
            .openUILibrary(IntelligentUI.library)
            .environment(\.accessibilityEnabled, true)
            .frame(width: 600, height: 400, alignment: .topLeading)
            .transaction { $0.animation = nil })
        let window = NSWindow(contentRect: CGRect(x: 60, y: 60, width: 600, height: 400),
                              styleMask: [.titled], backing: .buffered, defer: false)
        window.isReleasedWhenClosed = false
        defer { window.close() }
        window.contentView = host
        window.makeKeyAndOrderFront(nil)
        host.layoutSubtreeIfNeeded()
        func shown() -> [String] {
            host.layoutSubtreeIfNeeded()
            return accessibilityNodes(host).flatMap(accessibilityText)
        }
        let drawn = try #require(drawnTexts(answer).first)
        #expect(await eventually {
            shown().contains { $0.contains(Template.behindTheScenes) } && shown().contains { $0.contains(drawn) }
        }, "\(shown())")
        #expect(!shown().contains { $0.contains("Used create page") }, "\(shown())")
        // Opened, it lists the call with the template's wording.
        let toggle = try #require(accessibilityNodes(host).first {
            accessibilityText($0).contains(Template.behindTheScenes) && $0.accessibilityPerformPress != nil
        }, "\(shown())")
        #expect(toggle.accessibilityPerformPress?() == true)
        #expect(await eventually { shown().contains { $0.contains("Used create page") } }, "\(shown())")
    }

    @Test func theTimelineHasTheTemplatesWording() {
        let call = ToolCall(id: "c", name: createPage.alias, arguments: "{}")
        let wording = [ToolStep.Status.waiting, .running, .finished, .failed, .declined, .stopped].map {
            ToolStep(call: call, tool: createPage, status: $0).label
        }
        #expect(wording == ["Waiting for you to allow create_page", "Using create page", "Used create page",
                            "Create page failed", "You declined create_page", "Stopped create_page"])
        #expect(ToolName.humanized("thesys_getWeatherNow") == "get weather now")
        #expect(ToolName.humanized("notion-search.pages") == "notion search pages")
        #expect(ToolStep(call: call, tool: offered("web_search"), status: .running).label == "Searching the web")
        #expect(ToolStep(call: call, tool: offered("_"), status: .failed).label == "Tool failed")
        let steps = [ToolStep(call: call, tool: createPage, status: .finished),
                     ToolStep(call: call, tool: createPage, status: .failed)]
        #expect(BehindTheScenes(steps: steps, isWorking: true).header == "Working")
        #expect(BehindTheScenes(steps: steps, isWorking: false).header == "Behind the scenes · 1 failed")
        #expect(BehindTheScenes(steps: [steps[0]], isWorking: false).header == "Behind the scenes")
    }

    @Test func closingTheChatWindowStopsAnAnswerWaitingForApproval() async throws {
        let transport = RecordedTransport(toolCallReply(createPage, id: "call_1"))
        let toolbox = FakeToolbox([createPage])
        let chat = try await chat(transport, toolbox: toolbox)
        // The chat view as the app shows it, with no stop hook of the test's:
        // closing must stop the answer through the view's own wiring.
        let window = UnshownWindow(ChatView(thread: chat))
        #expect(!window.window.isVisible)
        chat.send("Make a page")
        try #require(await eventually { chat.pendingApproval != nil })
        window.window.close()
        let stopped = await eventually { !chat.isRunning }
        if !stopped { chat.stop() }
        await chat.waitUntilIdle()
        #expect(stopped)
        #expect(chat.pendingApproval == nil)
        #expect(toolbox.calls.isEmpty)
        #expect(lastAnswer(chat)?.steps.map(\.status) == [.stopped])
    }

    // MARK: Fix round 1: a tool that changes during an answer

    @Test func aToolThatLosesItsReadOnlyHintDuringAnAnswerAsksBeforeItRunsAgain() async throws {
        let transport = RecordedTransport(toolCallReply(lookup, id: "call_1"), toolCallReply(lookup, id: "call_2"),
                                          try .named("streamed-answer"))
        let toolbox = FakeToolbox([lookup])
        toolbox.holds = ["lookup"]
        let chat = try await chat(transport, toolbox: toolbox)
        chat.send("Look twice")
        try #require(await eventually { toolbox.holding })
        // Settings refreshes the server while the first call runs: the same
        // tool is no longer marked read-only.
        toolbox.tools = [offered("lookup", readOnly: false)]
        toolbox.release()
        try #require(await eventually { chat.pendingApproval != nil || !chat.isRunning })
        #expect(chat.pendingApproval?.shownName == "lookup")
        #expect(toolbox.calls.count == 1)
        chat.decline()
        await chat.waitUntilIdle()
        #expect(toolbox.calls.count == 1)
        #expect(lastAnswer(chat)?.steps.map(\.status) == [.finished, .declined])
    }

    @Test func aToolDisabledWhileItWaitsDoesNotRunAndKeepsNoAlwaysAllow() async throws {
        let transport = RecordedTransport(toolCallReply(createPage, id: "call_1"), try .named("streamed-answer"))
        let toolbox = FakeToolbox([createPage])
        let chat = try await chat(transport, toolbox: toolbox)
        chat.send("Make a page")
        try #require(await eventually { chat.pendingApproval != nil })
        // Settings turns the tool off while its prompt is showing.
        toolbox.tools = []
        chat.allowAlways()
        await chat.waitUntilIdle()
        #expect(toolbox.allowed.isEmpty)
        #expect(toolbox.calls.isEmpty)
        #expect(lastAnswer(chat)?.steps.map(\.status) == [.failed])
        let messages = try body(try #require(transport.sent.last))["messages"]?.array ?? []
        #expect(messages.last?["content"]?.string == "Error: " + MCPFailure.toolUnavailable.localizedDescription)
    }

    @Test func aCutOffReplyRunsNoneOfItsToolCalls() async throws {
        let transport = RecordedTransport(toolCallReply(lookup, id: "call_1", arguments: #"{"city":"Pa"#, finished: false))
        let toolbox = FakeToolbox([lookup])
        let chat = try await chat(transport, toolbox: toolbox)
        chat.send("Look it up")
        await chat.waitUntilIdle()
        #expect(toolbox.calls.isEmpty)
        #expect(chat.error == ThesysGateway.unfinishedToolCalls)
    }

    // MARK: Fix round 1: restoring stored answers

    private func program(_ text: String) -> String { #"root = Col([Text(""# + text + #"")])"# }

    @Test func twoStoredRepliesWithoutToolCallsRestoreAsTwoAnswers() async throws {
        let chat = try await chat(RecordedTransport(), toolbox: FakeToolbox([lookup]))
        try await chat.restore([ChatMessage(.user, "Hi"), ChatMessage(.assistant, program("A")),
                                ChatMessage(.assistant, program("B"))])
        #expect(chat.turns.count == 3)
        #expect(chat.history.map(\.content) == ["Hi", program("A"), program("B")])
    }

    @Test func aReusedCallIDMarksTheCallOfItsOwnReply() async throws {
        let chat = try await chat(RecordedTransport(), toolbox: FakeToolbox([lookup, search]))
        try await chat.restore([
            ChatMessage(.user, "Go"),
            ChatMessage(assistant: "", toolCalls: [ToolCall(id: "call_0", name: lookup.alias, arguments: "{}")]),
            ChatMessage(toolResult: "21", for: "call_0"),
            ChatMessage(assistant: "", toolCalls: [ToolCall(id: "call_0", name: search.alias, arguments: "{}")]),
            ChatMessage(toolResult: "Error: Search is down", for: "call_0"),
            ChatMessage(.assistant, program("Done")),
        ])
        let answer = try #require(lastAnswer(chat))
        #expect(answer.steps.map(\.shownName) == ["lookup", "search"])
        #expect(answer.steps.map(\.status) == [.finished, .failed])

        // Within one reply too, each result answers the next call with its ID.
        try await chat.restore([
            ChatMessage(.user, "Go"),
            ChatMessage(assistant: "", toolCalls: [ToolCall(id: "call_x", name: lookup.alias, arguments: "{}"),
                                                   ToolCall(id: "call_x", name: search.alias, arguments: "{}")]),
            ChatMessage(toolResult: "21", for: "call_x"),
            ChatMessage(toolResult: "Error: Search is down", for: "call_x"),
            ChatMessage(.assistant, program("Done")),
        ])
        #expect(lastAnswer(chat)?.steps.map(\.status) == [.finished, .failed])
    }

    @Test func aStoredAnswerPastTheLiveBoundsIsRefused() async throws {
        let chat = try await chat(RecordedTransport(), toolbox: FakeToolbox([lookup]))
        // One reply more than an answer may make.
        var tooManyReplies = [ChatMessage(.user, "Go")]
        for round in 0...ChatThread.maxModelCalls {
            tooManyReplies.append(ChatMessage(assistant: "", toolCalls: [
                ToolCall(id: "c\(round)", name: lookup.alias, arguments: "{}"),
            ]))
            tooManyReplies.append(ChatMessage(toolResult: "ok", for: "c\(round)"))
        }
        // A result for no call of the reply before it.
        let unmatched = [ChatMessage(.user, "Go"),
                         ChatMessage(assistant: "", toolCalls: [ToolCall(id: "c1", name: lookup.alias, arguments: "{}")]),
                         ChatMessage(toolResult: "ok", for: "c2")]
        // A reply with more calls than a live reply may run.
        let manyCalls = (0...ChatThread.maxToolCallsPerReply).map {
            ToolCall(id: "m\($0)", name: lookup.alias, arguments: "{}")
        }
        let tooManyCalls = [ChatMessage(.user, "Go"), ChatMessage(assistant: "", toolCalls: manyCalls)]
            + manyCalls.map { ChatMessage(toolResult: "ok", for: $0.id) }
        let cases: [([ChatMessage], String)] = [
            (tooManyReplies, AssistantTurn.storedTooManyReplies), (unmatched, AssistantTurn.storedUnmatchedResult),
            (tooManyCalls, AssistantTurn.storedTooManyCalls),
        ]
        for (messages, refusal) in cases {
            let error = await #expect(throws: GatewayError.self) { try await chat.restore(messages) }
            #expect(error?.message == refusal)
            #expect(chat.turns.isEmpty)
        }
        // At the bounds it restores.
        try await chat.restore(Array(tooManyReplies.dropLast(2)))
        #expect(lastAnswer(chat)?.steps.count == ChatThread.maxModelCalls)
        let atTheLimit = Array(manyCalls.dropLast())
        try await chat.restore([ChatMessage(.user, "Go"), ChatMessage(assistant: "", toolCalls: atTheLimit)]
            + atTheLimit.map { ChatMessage(toolResult: "ok", for: $0.id) })
        #expect(lastAnswer(chat)?.steps.count == ChatThread.maxToolCallsPerReply)
    }

    // MARK: Acceptance criterion 3

    @Test func theEleventhModelCallInATurnIsNotMadeAndThePersonIsTold() async throws {
        let replies = (1...11).map { toolCallReply(lookup, id: "call_\($0)") }
        let transport = RecordedTransport(replies)
        let toolbox = FakeToolbox([lookup])
        let chat = try await chat(transport, toolbox: toolbox)
        chat.send("Keep looking")
        await chat.waitUntilIdle()

        #expect(transport.sent.count == ChatThread.maxModelCalls)
        #expect(ChatThread.maxModelCalls == 10)
        #expect(toolbox.calls.count == 10)
        #expect(chat.error == nil)
        let answer = try #require(lastAnswer(chat))
        #expect(answer.notice == Template.modelCallLimit)
        #expect(answer.steps.count == 10)
        #expect(answer.steps.allSatisfy { $0.status == .finished })
        // The turn is kept: the next message carries its calls and results.
        #expect(chat.history.count == 1 + 20)
    }

    // MARK: The review's blocker: at most 64 tool calls per reply

    @Test func aReplyWithSixtyFiveToolCallsRunsNoneAndThePersonIsTold() async throws {
        let text = #"root = Col([Text("Looking")])"#
        let transport = RecordedTransport(manyToolCallsReply(lookup, count: 65, text: text),
                                          try .named("streamed-answer"))
        let toolbox = FakeToolbox([lookup])
        let chat = try await chat(transport, toolbox: toolbox)
        chat.send("Look everywhere")
        await chat.waitUntilIdle()

        #expect(ChatThread.maxToolCallsPerReply == 64)
        #expect(toolbox.calls.isEmpty)
        #expect(chat.pendingApproval == nil)
        #expect(transport.sent.count == 1)
        #expect(chat.error == nil)
        let answer = try #require(lastAnswer(chat))
        #expect(answer.notice == Template.toolCallLimit(asked: 65))
        #expect(answer.steps.isEmpty)
        #expect(!answer.isStreaming)
        // The reply is kept as its text alone, so the thread can be sent on.
        #expect(chat.history.map(\.role) == [.user, .assistant])
        #expect(chat.history.last?.content == text)
        #expect(chat.history.last?.toolCalls.isEmpty == true)
    }

    @Test func aReplyWithSixtyFourToolCallsRunsThemAll() async throws {
        let transport = RecordedTransport(manyToolCallsReply(lookup, count: 64), try .named("streamed-answer"))
        let toolbox = FakeToolbox([lookup])
        let chat = try await chat(transport, toolbox: toolbox)
        chat.send("Look everywhere")
        await chat.waitUntilIdle()

        #expect(toolbox.calls.count == 64)
        #expect(transport.sent.count == 2)
        #expect(chat.error == nil)
        let answer = try #require(lastAnswer(chat))
        #expect(answer.notice == nil)
        #expect(answer.steps.count == 64)
        #expect(answer.steps.allSatisfy { $0.status == .finished })
    }

    @Test func aChangingToolInAReplyWithSixtyFiveCallsNeverAsks() async throws {
        let transport = RecordedTransport(manyToolCallsReply(createPage, count: 65))
        let toolbox = FakeToolbox([createPage])
        let chat = try await chat(transport, toolbox: toolbox)
        chat.send("Make pages")
        await chat.waitUntilIdle()
        #expect(chat.pendingApproval == nil)
        #expect(toolbox.calls.isEmpty)
        #expect(lastAnswer(chat)?.notice == Template.toolCallLimit(asked: 65))
    }

    // MARK: What the person approves

    @Test func invisibleAndDirectionChangingCharactersInArgumentsAreShownEscaped() async throws {
        let hidden = ["\u{202E}", "\u{202A}", "\u{2066}", "\u{2069}", "\u{200F}", "\u{061C}", "\u{2028}", "\u{2029}",
                      "\u{0085}", "\u{009B}", "\u{007F}", "\u{200B}"]
        let title = "ok" + hidden.joined() + "fdp.exe"
        let arguments = JSONValue.object([("title", .string(title)), ("bell", .string("\u{0007}"))]).compact
        let transport = RecordedTransport(toolCallReply(createPage, id: "call_1", arguments: arguments))
        let toolbox = FakeToolbox([createPage])
        let chat = try await chat(transport, toolbox: toolbox)
        chat.send("Make a page")
        let approval = try #require(await eventually { chat.pendingApproval != nil } ? chat.pendingApproval : nil)
        let shown = approval.arguments
        for scalar in hidden.flatMap(\.unicodeScalars) {
            #expect(!shown.unicodeScalars.contains(scalar), "U+\(String(scalar.value, radix: 16))")
            #expect(shown.contains("\\u{" + String(format: "%04X", scalar.value) + "}"), "\(shown)")
        }
        // A C0 control is already written escaped by JSON.
        #expect(shown.contains(#"\u0007"#))
        #expect(shown.unicodeScalars.allSatisfy { $0.value >= 0x20 && $0.value != 0x7F })
        chat.stop()
        await chat.waitUntilIdle()
    }

    @Test func argumentsWithADuplicateKeyAreRefusedAsAMalformedCall() async throws {
        let duplicates = [#"{"title":"Safe","title":"Delete everything"}"#,
                          #"{"page":{"id":1,"id":2}}"#,
                          #"{"list":[{"a":1},{"b":1,"b":2}]}"#,
                          // Two keys a Swift dictionary merges: é and e + combining acute.
                          "{\"caf\u{E9}\":1,\"cafe\u{301}\":2}"]
        let transport = RecordedTransport(duplicates.enumerated().map {
            toolCallReply(createPage, id: "call_\($0.offset)", arguments: $0.element)
        } + [try .named("streamed-answer")])
        let toolbox = FakeToolbox([createPage])
        let chat = try await chat(transport, toolbox: toolbox)
        chat.send("Make a page")
        await chat.waitUntilIdle()
        #expect(toolbox.calls.isEmpty)
        #expect(lastAnswer(chat)?.steps.map(\.status) == Array(repeating: .failed, count: duplicates.count))
        #expect(lastAnswer(chat)?.steps.allSatisfy { $0.result == ChatThread.duplicateKeyArguments } == true)
        // Distinct keys still run.
        #expect(!(try JSONValue.parse(#"{"a":{"x":1},"b":{"x":2}}"#)).hasDuplicateKey)
    }

    @Test func aPressForOnePromptCannotAnswerTheNext() async throws {
        let transport = RecordedTransport(toolCallReply(createPage, id: "call_1"), toolCallReply(createPage, id: "call_1"),
                                          try .named("streamed-answer"))
        let toolbox = FakeToolbox([createPage])
        let chat = try await chat(transport, toolbox: toolbox)
        chat.send("Make two pages")
        let first = try #require(await eventually { chat.pendingApproval != nil } ? chat.pendingApproval : nil)
        chat.allow(first)
        try #require(await eventually { chat.pendingApproval != nil && chat.pendingApproval?.id != first.id })
        // The second prompt has the same step ID, yet is another prompt.
        let second = try #require(chat.pendingApproval)
        #expect(second.stepID == first.stepID)
        // A second press of the first prompt's Allow does nothing.
        chat.allow(first)
        chat.allowAlways(first)
        try await Task.sleep(for: .milliseconds(50))
        #expect(chat.pendingApproval?.id == second.id)
        #expect(toolbox.calls.count == 1)
        #expect(toolbox.allowed.isEmpty)
        chat.decline(second)
        await chat.waitUntilIdle()
        #expect(toolbox.calls.count == 1)
        #expect(lastAnswer(chat)?.steps.map(\.status) == [.finished, .declined])
    }

    // MARK: Acceptance criterion 4

    @Test func stopDuringAToolCallEndsTheTurnCleanly() async throws {
        let transport = RecordedTransport(toolCallReply(lookup, id: "call_1"), try .named("streamed-answer"))
        let toolbox = FakeToolbox([lookup])
        toolbox.holds = ["lookup"]
        let chat = try await chat(transport, toolbox: toolbox)
        chat.send("Look it up")
        try #require(await eventually { toolbox.holding })
        chat.stop()
        await chat.waitUntilIdle()

        #expect(!chat.isRunning)
        #expect(chat.error == nil)
        #expect(chat.pendingApproval == nil)
        #expect(toolbox.cancelledCalls == 1)
        #expect(transport.sent.count == 1)
        let answer = try #require(lastAnswer(chat))
        #expect(answer.steps.map(\.status) == [.stopped])
        #expect(!answer.isStreaming)
        // The call has its result, so the next request is a valid thread.
        #expect(chat.history.map(\.role) == [.user, .assistant, .tool])
        #expect(chat.history.last?.content == Template.toolStopped)

        toolbox.holds = []
        #expect(chat.send("Answer now"))
        await chat.waitUntilIdle()
        let messages = try body(try #require(transport.sent.last))["messages"]?.array ?? []
        #expect(messages.map { $0["role"]?.string } == ["system", "user", "assistant", "tool", "user"])
        #expect(chat.error == nil)
    }

    @Test func stopWhileAToolWaitsForApprovalEndsTheTurnCleanly() async throws {
        let transport = RecordedTransport(toolCallReply(createPage, id: "call_1"))
        let toolbox = FakeToolbox([createPage])
        let chat = try await chat(transport, toolbox: toolbox)
        chat.send("Make a page")
        try #require(await eventually { chat.pendingApproval != nil })
        chat.stop()
        await chat.waitUntilIdle()
        #expect(chat.pendingApproval == nil)
        #expect(!chat.isRunning)
        #expect(chat.error == nil)
        #expect(toolbox.calls.isEmpty)
        #expect(lastAnswer(chat)?.steps.map(\.status) == [.stopped])
        // A late answer to the prompt does nothing.
        chat.allow()
        #expect(toolbox.calls.isEmpty)
    }

    // MARK: Fix round 3

    @Test func alwaysAllowThenStopBeforeTheCallRunsKeepsNoGrant() async throws {
        // A loopback address with nothing listening, so no call can leave this Mac.
        let loopback = URL(string: "http://127.0.0.1:9/mcp")!
        let preferences = MemoryPreferences()
        let saved = try #require(MCPSettings.encoded([AlwaysAllowInSettings.server(loopback, [
            ("create_page", false, true, false),
        ])]))
        preferences.set(saved, forKey: "mcpServers")
        let settings = MCPSettings(service: MCPService(store: MemoryMCPStore(), browser: { _ in throw MCPFailure.browser }),
                                   preferences: preferences)
        let tool = try #require(settings.offeredTools().first)
        let transport = RecordedTransport(toolCallReply(tool, id: "call_1"))
        let chat = ChatThread(library: try ChatLibrary.intelligentUI(),
                              gateway: ThesysGateway(keyStore: InMemoryKeyStore(testKey), transport: transport),
                              toolbox: settings)
        chat.send("Make a page")
        try #require(await eventually { chat.pendingApproval != nil })
        // Always Allow, then Stop before the waiting call picks the answer up.
        chat.allowAlways()
        chat.stop()
        await chat.waitUntilIdle()
        #expect(lastAnswer(chat)?.steps.map(\.status) == [.stopped])
        #expect(!settings.isAlwaysAllowed(tool))
        #expect(!MCPSettings(preferences: preferences).isAlwaysAllowed(tool))
        #expect(transport.sent.count == 1)
    }

    @Test func aToolCallAfterTheFinishReasonDoesNotRun() async throws {
        let call = toolCallReply(lookup, id: "call_1", finished: false).chunks
        let text = #"data: {"choices":[{"index":0,"delta":{"content":"Done."}}]}"# + "\n\n"
        let stop = #"data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}"# + "\n\n"
        let transport = RecordedTransport(Recording(status: 200, chunks: [text, stop] + call + ["data: [DONE]\n\n"]))
        let toolbox = FakeToolbox([lookup])
        let chat = try await chat(transport, toolbox: toolbox)
        chat.send("Look it up")
        await chat.waitUntilIdle()
        #expect(toolbox.calls.isEmpty)
        #expect(transport.sent.count == 1)
        #expect(chat.error == ThesysGateway.toolCallsOutOfOrder)
    }

    @Test func aCallCutOffByItsLengthDoesNotRunWhenALaterEventSaysStop() async throws {
        let call = toolCallReply(lookup, id: "call_1", finished: false).chunks
        let length = #"data: {"choices":[{"index":0,"delta":{},"finish_reason":"length"}]}"# + "\n\n"
        let stop = #"data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}"# + "\n\n"
        let transport = RecordedTransport(Recording(status: 200, chunks: call + [length, stop, "data: [DONE]\n\n"]),
                                          try .named("streamed-answer"))
        let toolbox = FakeToolbox([lookup])
        let chat = try await chat(transport, toolbox: toolbox)
        chat.send("Look it up")
        await chat.waitUntilIdle()
        #expect(toolbox.calls.isEmpty)
        #expect(transport.sent.count == 1)
        #expect(chat.error == ThesysGateway.unfinishedToolCalls)
    }

    // MARK: Tool names (#154 review, N5)

    @Test func toolNamesReachTheModelAsSafeDistinctNamesAndRunTheRightServersTool() async throws {
        let names = ["search", "spa ce", "../x", "a/b", "a_b", "ｓｅａｒｃｈ", "🔍", String(repeating: "n", count: 128)]
        let tools = names.map { offered($0) } + [offered("ѕearch", on: other), offered("search ", on: other)]
        let pattern = /^[A-Za-z0-9_-]{1,64}$/
        #expect(tools.allSatisfy { $0.alias.wholeMatch(of: pattern) != nil })
        #expect(Set(tools.map(\.alias)).count == tools.count)
        // The same tool always has the same name for the model.
        #expect(offered("a/b").alias == tools[3].alias)

        let lookAlike = tools[names.count]
        let transport = RecordedTransport(toolCallReply(lookAlike, id: "call_1"), try .named("streamed-answer"))
        let toolbox = FakeToolbox(tools)
        let chat = try await chat(transport, toolbox: toolbox)
        chat.send("Search")
        await chat.waitUntilIdle()
        let sent = try body(try #require(transport.sent.first))["tools"]?.array ?? []
        #expect(sent.map { $0["function"]?["name"]?.string } == tools.map(\.alias))
        #expect(toolbox.calls == [.init(server: other, name: "ѕearch", arguments: .object([]))])
        let step = try #require(lastAnswer(chat)?.steps.first)
        #expect(step.server == other)
        #expect(step.escapedName == #"\u{0455}earch"#)
    }

    @Test func anUnknownToolOrUnreadableArgumentsGoBackAsTheToolsResult() async throws {
        let ghost = offered("ghost")
        let transport = RecordedTransport(toolCallReply(ghost, id: "call_1"),
                                          toolCallReply(lookup, id: "call_2", arguments: "[1"),
                                          try .named("streamed-answer"))
        let toolbox = FakeToolbox([lookup])
        let chat = try await chat(transport, toolbox: toolbox)
        chat.send("Go")
        await chat.waitUntilIdle()
        #expect(toolbox.calls.isEmpty)
        #expect(lastAnswer(chat)?.steps.map(\.status) == [.failed, .failed])
        let messages = try body(transport.sent[2])["messages"]?.array ?? []
        #expect(messages[3]["content"]?.string == "Error: There is no tool named \(ghost.alias).")
        #expect(messages[5]["content"]?.string == "Error: The tool's arguments are not a JSON object.")
    }

    @Test func shownToolNamesMakeInvisibleAndLookAlikeCharactersVisible() {
        #expect(ToolName.shown("search") == "search")
        #expect(ToolName.escaped("search") == nil)
        #expect(ToolName.shown("a\u{202E}b") == #"a\u{202E}b"#)
        #expect(ToolName.shown("a\u{200B}b") == #"a\u{200B}b"#)
        #expect(ToolName.shown("tab\tname") == #"tab\u{0009}name"#)
        #expect(ToolName.shown("spa ce") == "spa ce")
        #expect(ToolName.escaped("spa ce") == nil)
        #expect(ToolName.escaped("search ") == #"search\u{0020}"#)
        #expect(ToolName.escaped("ѕearch") == #"\u{0455}earch"#)
        #expect(ToolName.escaped("🔍") == #"\u{1F50D}"#)
        #expect(ToolName.shown("ｓ") == "ｓ")
        #expect(ToolName.escaped("ｓ") == #"\u{FF53}"#)
    }
}

/// What the model gets back for a tool's MCP result, read as lang-core's
/// `extractToolResult` reads it.
@Suite @MainActor struct ToolResults {
    @Test func aToolResultIsItsStructuredContentElseItsTextElseItsError() {
        #expect(ChatThread.toolResult(#"{"content":[],"structuredContent":{"a":1}}"#)
            == .init(content: #"{"a":1}"#, failed: false))
        #expect(ChatThread.toolResult(#"{"content":[{"type":"text","text":"plain"}]}"#)
            == .init(content: "plain", failed: false))
        // Text parts are joined, then read as JSON when they parse.
        #expect(ChatThread.toolResult(#"{"content":[{"type":"text","text":"[1,"},{"type":"text","text":"2]"}]}"#)
            == .init(content: "[1,2]", failed: false))
        #expect(ChatThread.toolResult(#"{"content":[{"type":"image","data":"x"}]}"#)
            == .init(content: "null", failed: false))
        #expect(ChatThread.toolResult(#"{"content":[{"type":"text","text":"bad"},{"type":"text","text":"worse"}],"isError":true}"#)
            == .init(content: "Error: bad\nworse", failed: true))
        #expect(ChatThread.toolResult(#"{"content":[],"isError":true}"#)
            == .init(content: "Error: Unknown error", failed: true))
        #expect(ChatThread.toolResult("not json").failed)
    }
}

@Suite struct TheGatewayWithTools {
    @Test func toolCallPiecesArriveAsOneToolCallsEventAfterTheText() async throws {
        let tools = [offered("lookup"), offered("search"), offered("create_page")]
        let gateway = ThesysGateway(keyStore: InMemoryKeyStore(testKey),
                                    transport: RecordedTransport(try recording("tools-round-2", aliases: tools)))
        var events: [GatewayEvent] = []
        for try await event in gateway.events(ChatRequest(model: "m", messages: [])) { events.append(event) }
        #expect(events == [
            .text("Saving that."),
            .toolCalls([ToolCall(id: "call_create", name: tools[2].alias, arguments: #"{"title":"Paris"}"#)]),
        ])

        let first = ThesysGateway(keyStore: InMemoryKeyStore(testKey),
                                  transport: RecordedTransport(try recording("tools-round-1", aliases: tools)))
        events = []
        for try await event in first.events(ChatRequest(model: "m", messages: [])) { events.append(event) }
        #expect(events == [.toolCalls([
            ToolCall(id: "call_lookup", name: tools[0].alias, arguments: #"{"city":"Paris"}"#),
            ToolCall(id: "call_search", name: tools[1].alias, arguments: #"{"q":"museums"}"#),
        ])])
    }

    @Test func aChoiceWhoseIndexIsNotZeroIsIgnored() async throws {
        let lookup = offered("lookup")
        let call = #"{"index":0,"id":"call_1","type":"function","function":{"name":""# + lookup.alias
            + #"","arguments":"{}"}}"#
        let chunks = [
            #"data: {"choices":[{"index":1,"delta":{"content":"B"}},{"index":0,"delta":{"content":"A"}}]}"#,
            #"data: {"choices":[{"index":2,"delta":{"tool_calls":["# + call + "]}}]}",
            #"data: {"choices":[{"index":1,"delta":{"content":"C"},"finish_reason":"tool_calls"}]}"#,
            #"data: {"choices":[{"index":0,"delta":{"content":"D"}}]}"#,
            #"data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}"#,
            "data: [DONE]",
        ].map { $0 + "\n\n" }
        let gateway = ThesysGateway(keyStore: InMemoryKeyStore(testKey),
                                    transport: RecordedTransport(Recording(status: 200, chunks: chunks)))
        var events: [GatewayEvent] = []
        for try await event in gateway.events(ChatRequest(model: "m", messages: [],
                                                          tools: [lookup.function])) { events.append(event) }
        #expect(events == [.text("A"), .text("D")])
    }

    @Test func theTextOnlyAnswerIgnoresToolCalls() async throws {
        let tools = [offered("lookup"), offered("search"), offered("create_page")]
        let gateway = ThesysGateway(keyStore: InMemoryKeyStore(testKey),
                                    transport: RecordedTransport(try recording("tools-round-2", aliases: tools)))
        var text = ""
        for try await delta in gateway.answer(ChatRequest(model: "m", messages: [])) { text += delta }
        #expect(text == "Saving that.")
    }

    @Test func aRequestCarriesToolsToolCallsAndToolResultsInChatCompletionsFormat() throws {
        let request = ChatRequest(model: "m", messages: [
            ChatMessage(.user, "Hi"),
            ChatMessage(assistant: "", toolCalls: [ToolCall(id: "c1", name: "t_1", arguments: "{}")]),
            ChatMessage(toolResult: "42", for: "c1"),
            ChatMessage(assistant: "Also", toolCalls: [ToolCall(id: "c2", name: "t_1", arguments: #"{"a":1}"#)]),
            ChatMessage(toolResult: "43", for: "c2"),
        ], tools: [FunctionTool(name: "t_1", description: "Adds.", parameters: .object([("type", .string("object"))])),
                   FunctionTool(name: "t_2", description: nil, parameters: .object([]))])
        let sent = ThesysGateway.urlRequest(request, key: testKey).bodyText
        #expect(sent == #"{"model":"m","messages":[{"role":"user","content":"Hi"},"#
            + #"{"role":"assistant","content":null,"tool_calls":[{"id":"c1","type":"function","function":{"name":"t_1","arguments":"{}"}}]},"#
            + #"{"role":"tool","tool_call_id":"c1","content":"42"},"#
            + #"{"role":"assistant","content":"Also","tool_calls":[{"id":"c2","type":"function","function":{"name":"t_1","arguments":"{\"a\":1}"}}]},"#
            + #"{"role":"tool","tool_call_id":"c2","content":"43"}],"#
            + #""tools":[{"type":"function","function":{"name":"t_1","description":"Adds.","parameters":{"type":"object"}}},"#
            + #"{"type":"function","function":{"name":"t_2","parameters":{}}}],"stream":true}"#)
    }

    @Test func aReplyWithTooLargeToolCallsIsRefused() async throws {
        func piece(_ index: Int, arguments: String) -> String {
            let call = JSONValue.object([("index", .number(Double(index))), ("id", .string("c\(index)")),
                                         ("function", .object([("name", .string("t")), ("arguments", .string(arguments))]))])
            let event = JSONValue.object([("choices", .array([.object([("delta", .object([("tool_calls", .array([call]))]))])]))])
            return "data: " + event.compact + "\n\n"
        }
        let large = (0..<5).map { _ in piece(0, arguments: String(repeating: "x", count: ThesysGateway.maxToolCallBytes / 4)) }
        // Empty pieces of one call: each costs the bytes of the smallest
        // piece, so they reach the byte bound too. Two lines of 80,000
        // pieces, each line under the 1 MiB line limit.
        let emptyPiece = #"{"index":0}"#
        let emptyLine = #"data: {"choices":[{"delta":{"tool_calls":["# + [String](repeating: emptyPiece, count: 80_000)
            .joined(separator: ",") + "]}}]}\n\n"
        let empty = [piece(0, arguments: "")] + [String](repeating: emptyLine, count: 2)
        #expect(emptyLine.utf8.count < ThesysGateway.maxLineBytes)
        #expect(2 * 80_000 * ThesysGateway.minToolCallPieceBytes > ThesysGateway.maxToolCallBytes)
        // An index past the calls received so far is refused too.
        let gap = [piece(3, arguments: "{}")]
        let finish = #"data: {"choices":[{"delta":{},"finish_reason":"tool_calls"}]}"# + "\n\n"
        let cases = [(large, ThesysGateway.toolCallsTooLong),
                     (empty, ThesysGateway.toolCallsTooLong), (gap, ThesysGateway.toolCallsOutOfOrder)]
        for (chunks, refusal) in cases {
            let gateway = ThesysGateway(keyStore: InMemoryKeyStore(testKey), transport: RecordedTransport(
                Recording(status: 200, chunks: chunks + [finish, "data: [DONE]\n\n"])))
            let error = await #expect(throws: GatewayError.self) {
                for try await _ in gateway.events(ChatRequest(model: "m", messages: [])) {}
            }
            #expect(error?.message == refusal)
        }
    }

    @Test func toolCallsOfAReplyTheModelDidNotFinishAreRefused() async throws {
        let call = toolCallReply(offered("lookup"), id: "c1", arguments: #"{"q":"x"}"#, finished: false).chunks
        let finish = { (reason: String) in
            #"data: {"choices":[{"index":0,"delta":{},"finish_reason":""# + reason + #""}]}"# + "\n\n"
        }
        let cases: [[String]] = [
            call,                                            // the body ends with no finish and no [DONE]
            call + ["data: [DONE]\n\n"],                     // [DONE] with no finish_reason
            call + [finish("length"), "data: [DONE]\n\n"],   // cut off by the length limit
            call + [finish("content_filter"), "data: [DONE]\n\n"],
        ]
        for chunks in cases {
            let gateway = ThesysGateway(keyStore: InMemoryKeyStore(testKey),
                                        transport: RecordedTransport(Recording(status: 200, chunks: chunks)))
            var calls: [ToolCall] = []
            let error = await #expect(throws: GatewayError.self) {
                for try await event in gateway.events(ChatRequest(model: "m", messages: [])) {
                    if case let .toolCalls(asked) = event { calls = asked }
                }
            }
            #expect(error?.message == ThesysGateway.unfinishedToolCalls)
            #expect(calls.isEmpty)
        }
        // A finished reply's calls arrive, with `tool_calls` or `stop`.
        for reason in ["tool_calls", "stop"] {
            let gateway = ThesysGateway(keyStore: InMemoryKeyStore(testKey), transport: RecordedTransport(
                Recording(status: 200, chunks: call + [finish(reason), "data: [DONE]\n\n"])))
            var events: [GatewayEvent] = []
            for try await event in gateway.events(ChatRequest(model: "m", messages: [])) { events.append(event) }
            #expect(events.count == 1)
        }
    }

    // MARK: Fix round 3

    @Test func aToolFragmentAfterTheFinishReasonRunsNothing() async throws {
        let tool = offered("lookup")
        let call = toolCallReply(tool, id: "c1", arguments: #"{"q":"x"}"#, finished: false).chunks
        let more = #"data: {"choices":[{"index":0,"delta":{"tool_calls":[{"index":0,"function":{"arguments":"!"}}]}}]}"#
            + "\n\n"
        let stop = #"data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}"# + "\n\n"
        let text = #"data: {"choices":[{"index":0,"delta":{"content":"Done."}}]}"# + "\n\n"
        let cases: [[String]] = [
            [text, stop] + call + ["data: [DONE]\n\n"],  // a new call after `stop`
            call + [stop, more, "data: [DONE]\n\n"],     // more of a call after `stop`
        ]
        for chunks in cases {
            let gateway = ThesysGateway(keyStore: InMemoryKeyStore(testKey),
                                        transport: RecordedTransport(Recording(status: 200, chunks: chunks)))
            var calls: [ToolCall] = []
            let error = await #expect(throws: GatewayError.self) {
                for try await event in gateway.events(ChatRequest(model: "m", messages: [])) {
                    if case let .toolCalls(asked) = event { calls = asked }
                }
            }
            #expect(error?.message == ThesysGateway.toolCallsOutOfOrder)
            #expect(calls.isEmpty)
        }
    }

    @Test func emptyToolCallEventsAreChargedToTheReplysToolCallBytes() async throws {
        let call = toolCallReply(offered("lookup"), id: "c1", arguments: "{}", finished: false).chunks
        let empty = #"data: {"choices":[{"index":0,"delta":{"tool_calls":[]}}]}"# + "\n\n"
        let count = ThesysGateway.maxToolCallBytes / ThesysGateway.minToolCallPieceBytes + 1
        let flood = String(repeating: empty, count: count)
        #expect(flood.utf8.count > ThesysGateway.maxToolCallBytes)
        let finish = #"data: {"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}"# + "\n\n"
        let gateway = ThesysGateway(keyStore: InMemoryKeyStore(testKey), transport: RecordedTransport(
            Recording(status: 200, chunks: call + [flood, finish, "data: [DONE]\n\n"])))
        var calls: [ToolCall] = []
        let error = await #expect(throws: GatewayError.self) {
            for try await event in gateway.events(ChatRequest(model: "m", messages: [])) {
                if case let .toolCalls(asked) = event { calls = asked }
            }
        }
        #expect(error?.message == ThesysGateway.toolCallsTooLong)
        #expect(calls.isEmpty)
    }

    // MARK: The last review's findings (#155)

    @Test func aLaterFinishReasonDoesNotAuthoriseACutOffCall() async throws {
        let call = toolCallReply(offered("lookup"), id: "c1", arguments: #"{"q":"x"}"#, finished: false).chunks
        let finish = { (reason: String) in
            #"data: {"choices":[{"index":0,"delta":{},"finish_reason":""# + reason + #""}]}"# + "\n\n"
        }
        // Cut off by its length, then a second event that says `stop` or
        // `tool_calls`: the reply stays cut off.
        for later in ["stop", "tool_calls"] {
            let gateway = ThesysGateway(keyStore: InMemoryKeyStore(testKey), transport: RecordedTransport(
                Recording(status: 200, chunks: call + [finish("length"), finish(later), "data: [DONE]\n\n"])))
            var calls: [ToolCall] = []
            let error = await #expect(throws: GatewayError.self) {
                for try await event in gateway.events(ChatRequest(model: "m", messages: [])) {
                    if case let .toolCalls(asked) = event { calls = asked }
                }
            }
            #expect(error?.message == ThesysGateway.unfinishedToolCalls)
            #expect(calls.isEmpty)
        }
    }

    @Test func emptyToolCallEventsBeforeTheFirstCallAreCharged() async throws {
        let call = toolCallReply(offered("lookup"), id: "c1", arguments: "{}", finished: false).chunks
        let empty = #"data: {"choices":[{"index":0,"delta":{"tool_calls":[]}}]}"# + "\n\n"
        let count = ThesysGateway.maxToolCallBytes / ThesysGateway.minToolCallPieceBytes + 1
        let flood = String(repeating: empty, count: count)
        let finish = #"data: {"choices":[{"index":0,"delta":{},"finish_reason":"tool_calls"}]}"# + "\n\n"
        let gateway = ThesysGateway(keyStore: InMemoryKeyStore(testKey), transport: RecordedTransport(
            Recording(status: 200, chunks: [flood] + call + [finish, "data: [DONE]\n\n"])))
        var calls: [ToolCall] = []
        let error = await #expect(throws: GatewayError.self) {
            for try await event in gateway.events(ChatRequest(model: "m", messages: [])) {
                if case let .toolCalls(asked) = event { calls = asked }
            }
        }
        #expect(error?.message == ThesysGateway.toolCallsTooLong)
        #expect(calls.isEmpty)
    }

    @Test func textDeltasThatSayNoToolCallsAreLeftToTheAnswersLimit() async throws {
        // As many text deltas with `tool_calls: []` as would pass the bound
        // were they charged: the answer's own limit bounds them, not this one.
        let delta = #"data: {"choices":[{"index":0,"delta":{"content":"x","tool_calls":[]}}]}"# + "\n\n"
        let count = ThesysGateway.maxToolCallBytes / ThesysGateway.minToolCallPieceBytes + 1
        let stop = #"data: {"choices":[{"index":0,"delta":{},"finish_reason":"stop"}]}"# + "\n\n"
        let gateway = ThesysGateway(keyStore: InMemoryKeyStore(testKey), transport: RecordedTransport(
            Recording(status: 200, chunks: [String(repeating: delta, count: count), stop, "data: [DONE]\n\n"])))
        var text = 0
        for try await event in gateway.events(ChatRequest(model: "m", messages: [])) {
            if case let .text(delta) = event { text += delta.utf8.count }
        }
        #expect(text == count)
    }
}

@Suite(.serialized) @MainActor struct AlwaysAllowInSettings {
    /// A saved server: its tools as a server listed them, with their state.
    static func server(_ address: URL, _ tools: [(name: String, readOnly: Bool, enabled: Bool, allowed: Bool)],
                       description: String? = nil) -> MCPSettings.Server {
        MCPSettings.Server(address: address, tools: tools.map {
            MCPSettings.Tool(MCPService.ListedTool(name: $0.name, description: description, inputSchema: nil,
                                                   readOnly: $0.readOnly), enabled: $0.enabled, alwaysAllowed: $0.allowed)
        })
    }

    /// Saved servers whose saved form is `room` bytes short of what Settings
    /// saves, padded by a description on a server of their own.
    static func nearlyFull(_ servers: [MCPSettings.Server], room: Int) throws -> String {
        let pad = URL(string: "https://pad.example/mcp")!
        let unpadded = try JSONEncoder().encode(servers + [server(pad, [("pad", true, true, false)], description: "")]).count
        let padding = String(repeating: "x", count: MCPSettings.maxPreferenceBytes - room - unpadded)
        let text = try #require(MCPSettings.encoded(servers + [server(pad, [("pad", true, true, false)], description: padding)]))
        #expect(text.utf8.count == MCPSettings.maxPreferenceBytes - room)
        return text
    }

    @Test func aGrantTooLargeToSaveIsNotShownAsKept() async throws {
        let preferences = MemoryPreferences()
        let saved = try Self.nearlyFull([Self.server(notion, [("create_page", false, true, false)])], room: 5)
        preferences.set(saved, forKey: "mcpServers")
        let settings = MCPSettings(preferences: preferences)
        let tool = try #require(settings.offeredTools().first { $0.name == "create_page" })
        // Saving the grant would pass the limit: it is refused, visibly, and
        // what Settings shows is what the next launch reads.
        #expect(!settings.alwaysAllow(tool))
        #expect(settings.isAlwaysAllowed(tool) == MCPSettings(preferences: preferences).isAlwaysAllowed(tool))
        #expect(!settings.isAlwaysAllowed(tool))
        #expect(settings.message == MCPFailure.settingsTooLarge.localizedDescription)
        #expect(preferences.string(forKey: "mcpServers") == saved)
    }

    @Test func aDisabledToolGetsNoGrantAndAChangingToolRunsOnlyWhenAllowed() async throws {
        // Loopback addresses with nothing listening, so no call can leave this Mac.
        let loopback = URL(string: "http://127.0.0.1:9/mcp")!
        let preferences = MemoryPreferences()
        let saved = try #require(MCPSettings.encoded([Self.server(loopback, [
            ("change", false, true, false), ("off", false, false, false), ("cafe\u{301}", false, true, true),
        ])]))
        preferences.set(saved, forKey: "mcpServers")
        let settings = MCPSettings(service: MCPService(store: MemoryMCPStore()), preferences: preferences)
        let change = offered("change", on: loopback, readOnly: false)
        let off = offered("off", on: loopback, readOnly: false)
        // The precomposed spelling of a granted, decomposed name: another tool.
        let composed = offered("caf\u{E9}", on: loopback, readOnly: false)
        let decomposed = offered("cafe\u{301}", on: loopback, readOnly: false)
        #expect(composed.name == decomposed.name) // Swift's String equality
        #expect(composed.key != decomposed.key)

        #expect(!settings.alwaysAllow(off))
        #expect(!settings.isAlwaysAllowed(off))
        #expect(preferences.string(forKey: "mcpServers") == saved)
        #expect(settings.isAlwaysAllowed(decomposed))
        #expect(!settings.isAlwaysAllowed(composed))

        for (tool, approved, refusal) in [(change, false, MCPFailure.toolNotApproved), (off, true, .toolUnavailable),
                                          (composed, false, .toolUnavailable)] {
            let error = await #expect(throws: MCPFailure.self) {
                try await settings.call(tool, arguments: .object([]), approved: approved)
            }
            #expect(error == refusal)
        }
        // An approved call goes to the server (here nothing answers on loopback).
        let reached = await #expect(throws: MCPFailure.self) {
            try await settings.call(change, arguments: .object([]), approved: true)
        }
        #expect(reached != .toolNotApproved && reached != .toolUnavailable)
    }

    @Test func removingAServerAndRevokingAnothersGrantBothKeepTheirEffect() async throws {
        let preferences = MemoryPreferences()
        let saved = try #require(MCPSettings.encoded([
            Self.server(notion, [("lookup", true, true, false)]),
            Self.server(other, [("create_page", false, true, true)]),
        ]))
        preferences.set(saved, forKey: "mcpServers")
        let store = HeldDeleteStore()
        let settings = MCPSettings(service: MCPService(store: store, browser: { _ in throw MCPFailure.browser }),
                                   preferences: preferences)
        let createPage = try #require(settings.offeredTools().first { $0.server == other })
        try #require(settings.isAlwaysAllowed(createPage))

        let removal = Task { await settings.remove(notion) }
        // While the removal waits for its credentials to go, Settings
        // revokes the other server's grant.
        try #require(await eventually { store.deleting.isSet })
        settings.revokeAlwaysAllow(server: other, tool: "create_page")
        #expect(!settings.isAlwaysAllowed(createPage))
        store.release.set()
        await removal.value

        #expect(settings.message == nil)
        #expect(settings.servers.map(\.address) == [other])
        #expect(!settings.isAlwaysAllowed(createPage))
        let relaunched = MCPSettings(preferences: preferences)
        #expect(relaunched.servers.map(\.address) == [other])
        #expect(!relaunched.isAlwaysAllowed(createPage))
    }

    private static let saved = #"[{"address":"https://mcp.notion.example/mcp","tools":["#
        + #"{"name":"create_page","enabled":true,"description":"Creates a page.","inputSchema":"{\"type\":\"object\"}","readOnly":false},"#
        + #"{"name":"delete_page","enabled":true},{"name":"lookup","enabled":true,"readOnly":true},"#
        + #"{"name":"off","enabled":false}]},"#
        + #"{"address":"https://mcp.other.example/mcp","tools":[{"name":"create_pagе","enabled":true}]}]"#

    @Test func alwaysAllowIsRememberedPerServerAndToolAndRevokedInSettings() async throws {
        let preferences = MemoryPreferences()
        preferences.set(Self.saved, forKey: "mcpServers")
        let settings = MCPSettings(preferences: preferences)
        let tools = settings.offeredTools()
        // Enabled tools only, with what the server listed.
        #expect(tools.map(\.name) == ["create_page", "delete_page", "lookup", "create_pagе"])
        #expect(tools.map(\.server) == [notion, notion, notion, other])
        #expect(tools.map(\.readOnly) == [false, false, true, false])
        #expect(tools[0].description == "Creates a page.")
        #expect(tools[0].inputSchema == .object([("type", .string("object"))]))
        #expect(tools[1].inputSchema == .object([("type", .string("object"))]))

        settings.alwaysAllow(tools[0])
        #expect(settings.isAlwaysAllowed(tools[0]))
        #expect(!settings.isAlwaysAllowed(tools[1]))
        #expect(!settings.isAlwaysAllowed(tools[3]))

        let relaunched = MCPSettings(preferences: preferences)
        let again = relaunched.offeredTools()
        #expect(again.map { relaunched.isAlwaysAllowed($0) } == [true, false, false, false])

        // Settings shows it under its tool with a Revoke button.
        let view = MountedChatContent(VStack { MCPSettingsSection(settings: relaunched) }, width: 480, height: 600)
        defer { view.close() }
        let label = "Revoke always allow for create_page"
        try #require(await eventually { view.button(named: label) != nil })
        #expect(view.button(named: label)?.accessibilityPerformPress?() == true)
        #expect(await eventually { !relaunched.isAlwaysAllowed(again[0]) })
        #expect(!MCPSettings(preferences: preferences).isAlwaysAllowed(again[0]))
        #expect(await eventually { view.button(named: label) == nil })
    }
}

/// A credential store whose `delete` waits, up to ten seconds, until the
/// test releases it: a removal held while its credentials go.
final class HeldDeleteStore: MCPCredentialStore {
    let attempts = MCPLoginAttempts()
    let deleting = Flag()
    let release = Flag()

    func load(_ server: URL) -> MCPLogin? { nil }
    func save(_ login: MCPLogin, for server: URL) throws {}
    func delete(_ server: URL) {
        deleting.set()
        for _ in 0..<5000 where !release.isSet { usleep(2000) }
    }
}
