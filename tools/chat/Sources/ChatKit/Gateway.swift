import Foundation

/// One message of a Chat Completions request.
public struct ChatMessage: Sendable, Equatable {
    public enum Role: String, Sendable {
        case system, user, assistant, tool
    }

    public var role: Role
    public var content: String
    /// The tools an assistant message asked for, in order.
    public var toolCalls: [ToolCall] = []
    /// The call a tool message answers.
    public var toolCallID: String?

    public init(_ role: Role, _ content: String) {
        self.role = role
        self.content = content
    }

    /// An assistant message that asked for tools.
    public init(assistant content: String, toolCalls: [ToolCall]) {
        self.init(.assistant, content)
        self.toolCalls = toolCalls
    }

    /// A tool's result, sent back to the model for its call.
    public init(toolResult content: String, for callID: String) {
        self.init(.tool, content)
        toolCallID = callID
    }
}

/// One function call the model asked for: its call ID, the function's name
/// as the model saw it, and the arguments as the JSON text the model wrote.
public struct ToolCall: Sendable, Equatable {
    public var id: String
    public var name: String
    public var arguments: String

    public init(id: String, name: String, arguments: String) {
        self.id = id
        self.name = name
        self.arguments = arguments
    }
}

/// A function tool offered to the model: a name, a description and the JSON
/// Schema of its arguments, as an MCP tool's name, description and input
/// schema map onto OpenAI's function tools.
public struct FunctionTool: Sendable, Equatable {
    public var name: String
    public var description: String?
    public var parameters: JSONValue

    public init(name: String, description: String?, parameters: JSONValue) {
        self.name = name
        self.description = description
        self.parameters = parameters
    }
}

/// What the app asks the Gateway for: a model and the whole thread, the
/// system prompt first, and the tools the model may call.
public struct ChatRequest: Sendable, Equatable {
    public var model: String
    public var messages: [ChatMessage]
    public var tools: [FunctionTool]

    public init(model: String, messages: [ChatMessage], tools: [FunctionTool] = []) {
        self.model = model
        self.messages = messages
        self.tools = tools
    }
}

/// One piece of a reply: text as it streams, and at its end, once, the tool
/// calls it asked for, each put together from its streamed pieces.
public enum GatewayEvent: Sendable, Equatable {
    case text(String)
    case toolCalls([ToolCall])
}

/// Why an answer failed, with the message the person sees under "Something
/// went wrong".
public struct GatewayError: Error, Sendable, Equatable, CustomStringConvertible {
    public let message: String
    /// The HTTP status when the Gateway refused the request; nil for an
    /// error that arrived inside the stream or never reached the Gateway.
    public let status: Int?

    let modelRefused: Bool

    public init(_ message: String, status: Int? = nil) {
        self.init(message, status: status, modelRefused: false)
    }

    init(_ message: String, status: Int?, modelRefused: Bool) {
        self.message = message
        self.status = status
        self.modelRefused = modelRefused
    }

    public var description: String { message }
}

/// The app's one way to the Gateway. `answer` gives the text of the
/// assistant's reply, delta by delta, each read from the network only when
/// it is asked for; it ends when the reply is complete and throws a
/// `GatewayError` when it fails. Cancelling the reading task, or letting the
/// iterator go, stops the request.
public protocol GatewayClient: Sendable {
    func answer(_ request: ChatRequest) -> any AsyncSequence<String, any Error>
    /// The reply as events: its text deltas, then any tool calls.
    func events(_ request: ChatRequest) -> any AsyncSequence<GatewayEvent, any Error>
}

/// What carries one HTTP exchange: the status and the body as it arrives.
/// The app's is `URLSessionTransport`; tests replay recorded exchanges.
public protocol HTTPTransport: Sendable {
    func send(_ request: URLRequest) async throws -> HTTPResponse
}

public struct HTTPResponse {
    public var status: Int
    /// The body's bytes in order, read as they are asked for, so nothing
    /// arrives faster than it is read. Once its iterator is let go the
    /// exchange is cancelled.
    public var body: any AsyncSequence<UInt8, any Error>

    public init(status: Int, body: any AsyncSequence<UInt8, any Error>) {
        self.status = status
        self.body = body
    }
}

/// The Thesys Gateway's Chat Completions endpoint, called directly with the
/// person's key (a recorded departure from Thesys's advice to keep the key on
/// a server; see ADR 0018). The request and the stream follow OpenAI's Chat
/// Completions format, which Thesys's docs say the Gateway implements.
public struct ThesysGateway: GatewayClient {
    public static let endpoint = URL(string: "https://api.thesys.dev/v1/embed/chat/completions")!
    /// A longer line from the Gateway is refused rather than buffered.
    /// This bounds the only bytes the app holds before the session sees them
    /// (one server-sent-event line). It equals the core's 1 MiB program-size
    /// limit (`MAX_PROGRAM_SIZE`), so no single event can carry more than the
    /// session would accept anyway. A safety bound, not a spend guard; the
    /// maintainer may change the number.
    public static let maxLineBytes = 1 << 20
    /// How much of an error response's body is read for its message.
    /// The rest is not read, so an endless error body cannot grow memory;
    /// 64 KiB holds any error message the app shows. A safety bound, not a
    /// spend guard; the maintainer may change the number.
    public static let maxErrorBodyBytes = 64 << 10
    static let missingKey = "Add your Thesys API key in Settings."
    /// What a shown message says in place of the key, should the Gateway
    /// ever echo it back.
    static let keyPlaceholder = "[your API key]"

    private let keyStore: any APIKeyStore
    private let transport: any HTTPTransport

    public init(keyStore: any APIKeyStore = KeychainKeyStore(), transport: any HTTPTransport = URLSessionTransport()) {
        self.keyStore = keyStore
        self.transport = transport
    }

    public func answer(_ request: ChatRequest) -> any AsyncSequence<String, any Error> {
        TextOnly(answer: reply(request))
    }

    public func events(_ request: ChatRequest) -> any AsyncSequence<GatewayEvent, any Error> {
        reply(request)
    }

    private func reply(_ request: ChatRequest) -> Answer {
        Answer(request: request, credential: { [keyStore] in try Self.key(from: keyStore) }, transport: transport)
    }

    func answer(_ request: ChatRequest, credential: ConversationCredential) -> Answer {
        Answer(request: request, credential: { credential.key }, transport: transport)
    }

    /// The most bytes of call IDs, names and arguments one reply's tool calls
    /// may hold together: the 1 MiB of `maxLineBytes` and of an answer's
    /// text, so a reply's calls hold no more than its text may. Every piece,
    /// and every event of no pieces, is charged, so the work a reply's tool
    /// calls cause is bounded (#155 review).
    public static let maxToolCallBytes = 1 << 20
    /// The bytes of the smallest tool call piece, `{"index":0}`: what each
    /// piece costs toward `maxToolCallBytes` besides its ID, name and
    /// arguments.
    static let minToolCallPieceBytes = #"{"index":0}"#.utf8.count
    /// The `finish_reason`s of a reply whose tool calls are complete: OpenAI
    /// sends `tool_calls`; some providers behind OpenAI-compatible APIs
    /// send `stop` with tool calls.
    static let toolCallFinishReasons: Set<String> = ["tool_calls", "stop"]
    static let unfinishedToolCalls = "The model's reply ended before its tool calls were complete, so none of them ran."
    static let toolCallsOutOfOrder = "The Gateway sent a tool call out of order."
    static let toolCallsTooLong = "The model's tool calls were longer than \(maxToolCallBytes >> 20) MiB."

    /// An answer's text deltas without its tool calls.
    struct TextOnly: AsyncSequence, Sendable {
        let answer: Answer

        func makeAsyncIterator() -> Iterator { Iterator(events: answer.makeAsyncIterator()) }

        struct Iterator: AsyncIteratorProtocol {
            var events: Answer.Iterator

            mutating func next() async throws -> String? {
                while let event = try await events.next() {
                    if case let .text(text) = event { return text }
                }
                return nil
            }
        }
    }

    /// One answer, read as it is asked for: nothing is read ahead of the
    /// reader, so how fast the app takes the text is how fast the network is
    /// read, and an answer the app stops taking holds nothing more.
    struct Answer: AsyncSequence, Sendable {
        let request: ChatRequest
        let credential: @Sendable () throws -> String
        let transport: any HTTPTransport

        func makeAsyncIterator() -> Iterator {
            Iterator(answer: self)
        }

        struct Iterator: AsyncIteratorProtocol {
            let answer: Answer
            /// The key lives only here, for the length of one request.
            private var key = ""
            private var body: (any AsyncIteratorProtocol<UInt8, any Error>)?
            private var lines = LineSplitter(limit: ThesysGateway.maxLineBytes)
            private var ended = false
            private var calls = ToolCallAssembly()
            /// The reply's `finish_reason`, once the model sent one.
            private var finishReason: String?

            init(answer: Answer) { self.answer = answer }

            mutating func next() async throws -> GatewayEvent? {
                guard !ended else { return nil }
                do {
                    if let delta = try await read() { return .text(delta) }
                    ended = true
                    body = nil
                    try Task.checkCancellation()
                    guard !calls.isEmpty else { return nil }
                    // Tool calls run only from a reply the model finished:
                    // one cut off at the end of the body, by its length
                    // limit or by a filter may hold half its arguments.
                    guard let finishReason, ThesysGateway.toolCallFinishReasons.contains(finishReason) else {
                        throw GatewayError(ThesysGateway.unfinishedToolCalls)
                    }
                    return .toolCalls(calls.finished())
                } catch {
                    ended = true
                    body = nil
                    throw ThesysGateway.shown(error, hiding: key)
                }
            }

            /// The next delta, or nil at the terminal marker or end of the body.
            private mutating func read() async throws -> String? {
                if body == nil {
                    key = try answer.credential()
                    let response = try await answer.transport.send(ThesysGateway.urlRequest(answer.request, key: key))
                    guard (200..<300).contains(response.status) else {
                        throw await ThesysGateway.refusal(status: response.status, body: response.body,
                                                          model: answer.request.model)
                    }
                    body = response.body.makeAsyncIterator()
                }
                while let line = try await nextLine() {
                    switch try ThesysGateway.event(fromLine: line, model: answer.request.model) {
                    case let .delta(text, pieces, finish):
                        if let pieces {
                            // The finish reason ends the reply's tool calls:
                            // a piece after it is refused, so it never runs.
                            guard finishReason == nil || pieces.isEmpty else {
                                throw GatewayError(ThesysGateway.toolCallsOutOfOrder)
                            }
                            try calls.add(pieces, carriesText: text != nil)
                        }
                        // The first finish reason is the reply's: a later one
                        // cannot turn a reply cut off by its length into one
                        // whose tool calls run.
                        if let finish, finishReason == nil { finishReason = finish }
                        if let text { return text }
                    case .done: return nil
                    case .ignored: continue
                    }
                }
                return nil
            }

            private mutating func nextLine() async throws -> String? {
                while let byte = try await body?.next() {
                    if let line = try lines.push(byte) { return line }
                }
                return lines.finish()
            }
        }
    }

    static func key(from store: any APIKeyStore) throws -> String {
        let key: String?
        do { key = try store.read() } catch { throw GatewayError(error.description) }
        guard let key, !key.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else {
            throw GatewayError(missingKey)
        }
        return key
    }

    /// The HTTP request: `POST`, the key as a bearer token, and a JSON body of
    /// the model, the messages in order and `stream: true`.
    static func urlRequest(_ request: ChatRequest, key: String) -> URLRequest {
        var urlRequest = URLRequest(url: endpoint)
        urlRequest.httpMethod = "POST"
        // The OpenAI SDK's default, which the template's server uses: a model
        // may think for a long while before its first token.
        urlRequest.timeoutInterval = 600
        urlRequest.setValue("application/json", forHTTPHeaderField: "Content-Type")
        urlRequest.setValue("Bearer \(key)", forHTTPHeaderField: "Authorization")
        let messages = request.messages.map(message)
        var fields: [(key: String, value: JSONValue)] = [
            ("model", .string(request.model)),
            ("messages", .array(messages)),
        ]
        if !request.tools.isEmpty {
            fields.append(("tools", .array(request.tools.map { tool in
                var function: [(key: String, value: JSONValue)] = [("name", .string(tool.name))]
                if let description = tool.description { function.append(("description", .string(description))) }
                function.append(("parameters", tool.parameters))
                return .object([("type", .string("function")), ("function", .object(function))])
            })))
        }
        fields.append(("stream", .bool(true)))
        urlRequest.httpBody = Data(JSONValue.object(fields).compact.utf8)
        return urlRequest
    }

    /// A message in Chat Completions form: an assistant message that asked
    /// for tools has null content when it said nothing, and a tool message
    /// names the call it answers.
    private static func message(_ message: ChatMessage) -> JSONValue {
        switch message.role {
        case .tool:
            return .object([("role", .string("tool")), ("tool_call_id", .string(message.toolCallID ?? "")),
                            ("content", .string(message.content))])
        case .assistant where !message.toolCalls.isEmpty:
            let calls = message.toolCalls.map { call in
                JSONValue.object([
                    ("id", .string(call.id)), ("type", .string("function")),
                    ("function", .object([("name", .string(call.name)), ("arguments", .string(call.arguments))])),
                ])
            }
            return .object([("role", .string("assistant")),
                            ("content", message.content.isEmpty ? .null : .string(message.content)),
                            ("tool_calls", .array(calls))])
        default:
            return .object([("role", .string(message.role.rawValue)), ("content", .string(message.content))])
        }
    }

    private enum Event {
        /// The pieces are nil when the delta has no `tool_calls`, and empty
        /// for `tool_calls: []`.
        case delta(String?, [JSONValue]?, finish: String?)
        case done
        case ignored
    }

    /// `[DONE]` ends the reply even when the transport remains open. For
    /// deltas, the upstream adapter reads the first choice's `delta.content`
    /// from JSON on `data: ` lines, and OpenAI streams a tool call as pieces
    /// of `delta.tool_calls` keyed by `index`. The OpenAI SDK reports JSON
    /// errors in-band.
    private static func event(fromLine line: String, model: String) throws(GatewayError) -> Event {
        guard line.hasPrefix("data:") else { return .ignored }
        let payload = line.dropFirst(5).trimmingCharacters(in: .whitespaces)
        if payload == "[DONE]" { return .done }
        guard line.hasPrefix("data: "), let json = try? JSONValue.parse(payload) else { return .ignored }
        if let error = json["error"], error != .null {
            throw gatewayError(in: json, fallback: "The Gateway reported an error.", model: model)
        }
        // Only the first choice is the answer: a choice whose `index` is not
        // 0 (from a request for several) is ignored. One without an index
        // is read as the first, as upstream's adapter reads `choices[0]`.
        let choice = json["choices"]?.array?.first { $0["index"] == nil || $0["index"]?.number == 0 }
        let delta = choice?["delta"]
        let text = delta?["content"]?.string.flatMap { $0.isEmpty ? nil : $0 }
        let pieces = delta?["tool_calls"]?.array
        let finish = choice?["finish_reason"]?.string
        guard text != nil || pieces != nil || finish != nil else { return .ignored }
        return .delta(text, pieces, finish: finish)
    }

    /// The error for a refused request, with the Gateway's message read as
    /// upstream's `getResponseErrorMessage` reads it.
    static func refusal(status: Int, body: any AsyncSequence<UInt8, any Error>, model: String? = nil) async -> GatewayError {
        var bytes: [UInt8] = []
        do {
            var reader = body.makeAsyncIterator()
            while bytes.count < maxErrorBodyBytes, let byte = try await reader.next() {
                bytes.append(byte)
            }
        } catch {}
        let text = String(decoding: bytes, as: UTF8.self)
        return gatewayError(in: try? JSONValue.parse(text), fallback: "Request failed: \(status)", model: model, status: status)
    }

    private static func gatewayError(in json: JSONValue?, fallback: String, model: String?, status: Int? = nil) -> GatewayError {
        let message = json.flatMap(message(in:)) ?? fallback
        let nestedCode = json?["error"]?["code"]
        let code = nestedCode == .null ? json?["code"] : nestedCode ?? json?["code"]
        let possibleRefusal = status == nil || status == 400 || status == 403 || status == 404 || status == 422
        let modelRefused = possibleRefusal && refusesModel(model, code: code, message: message)
        return GatewayError(message, status: status, modelRefused: modelRefused)
    }

    private static func refusesModel(_ model: String?, code: JSONValue?, message: String) -> Bool {
        guard let model, !model.isEmpty else { return false }
        if let code, code != .null {
            guard code.string == "model_not_found" || code.string == "unsupported_model" else { return false }
            // A structured refusal can omit the ID, but a named provider/model
            // must be the requested one. Ignore sentence punctuation around it.
            let words = message.split { character in
                !character.isASCII || !(character.isLetter || character.isNumber || "._-/:".contains(character))
            }
            return words.allSatisfy { word in
                let parts = word.split(separator: "/", omittingEmptySubsequences: false)
                guard parts.count == 2, let provider = parts.first?.split(separator: ":").last,
                      provider.first?.isLetter == true || provider.first?.isNumber == true,
                      let name = parts.last, name.first?.isLetter == true || name.first?.isNumber == true
                else { return true }
                return "\(provider)/\(name.trimmingCharacters(in: CharacterSet(charactersIn: ".:")))" == model
            }
        }

        let message = message.trimmingCharacters(in: .whitespacesAndNewlines)
        let text = message.hasSuffix(".") ? message.dropLast() : message[...]
        let folded = text.lowercased()
        if folded == "unknown model" { return true }

        let namedModel: Substring
        if folded.hasPrefix("the model "), folded.hasSuffix(" does not exist") {
            namedModel = text.dropFirst("the model ".count).dropLast(" does not exist".count)
        } else if let prefix = ["unknown model:", "model not found:", "unsupported model:"]
            .first(where: { folded.hasPrefix($0) }) {
            namedModel = text.dropFirst(prefix.count)
        } else {
            return false
        }
        return [model, "\"\(model)\"", "'\(model)'", "`\(model)`"]
            .contains(namedModel.trimmingCharacters(in: .whitespaces))
    }

    /// `error` when it is text, else `error.message`, else `message`; nil when
    /// that is missing or blank.
    static func message(in json: JSONValue) -> String? {
        let message = json["error"]?.string ?? json["error"]?["message"]?.string ?? json["message"]?.string
        guard let message, !message.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { return nil }
        return message
    }

    /// What the person is shown for a failure: a cancellation stays one, and
    /// every message has the key taken out.
    static func shown(_ error: any Error, hiding key: String) -> any Error {
        if error is CancellationError || (error as? URLError)?.code == .cancelled || Task.isCancelled {
            return CancellationError()
        }
        let gatewayError = error as? GatewayError ?? GatewayError(error.localizedDescription)
        guard !key.isEmpty, gatewayError.message.contains(key) else { return gatewayError }
        return GatewayError(gatewayError.message.replacingOccurrences(of: key, with: keyPlaceholder),
                            status: gatewayError.status, modelRefused: gatewayError.modelRefused)
    }
}

/// A reply's tool calls, put together from their streamed pieces: the first
/// piece of a call brings its index (the next one), ID and name; later
/// pieces add to its name and arguments.
struct ToolCallAssembly {
    private var calls: [ToolCall] = []
    private var bytes = 0

    var isEmpty: Bool { calls.isEmpty }

    /// `carriesText` says the event also has text, which the answer's own
    /// limit charges.
    mutating func add(_ pieces: [JSONValue], carriesText: Bool) throws(GatewayError) {
        // An event of no pieces, `tool_calls: []`, costs the bytes of the
        // smallest piece, before the first call as after it, so a stream of
        // them reaches the bound too. Before the first call, one that also
        // carries text is left to the answer's limit, so a long answer whose
        // every delta says `tool_calls: []` is not cut off.
        if pieces.isEmpty && (!calls.isEmpty || !carriesText) {
            bytes += ThesysGateway.minToolCallPieceBytes
            guard bytes <= ThesysGateway.maxToolCallBytes else {
                throw GatewayError(ThesysGateway.toolCallsTooLong)
            }
        }
        for piece in pieces {
            guard let number = piece["index"]?.number, number >= 0, number <= Double(calls.count),
                  number == number.rounded() else {
                throw GatewayError(ThesysGateway.toolCallsOutOfOrder)
            }
            let index = Int(number)
            if index == calls.count { calls.append(ToolCall(id: "", name: "", arguments: "")) }
            let id = piece["id"]?.string ?? ""
            let name = piece["function"]?["name"]?.string ?? ""
            let arguments = piece["function"]?["arguments"]?.string ?? ""
            // Every piece also costs the bytes of the smallest piece on the
            // wire, so a stream of empty pieces reaches the bound too.
            bytes += ThesysGateway.minToolCallPieceBytes + id.utf8.count + name.utf8.count + arguments.utf8.count
            guard bytes <= ThesysGateway.maxToolCallBytes else {
                throw GatewayError(ThesysGateway.toolCallsTooLong)
            }
            if !id.isEmpty && calls[index].id.isEmpty { calls[index].id = id }
            calls[index].name += name
            calls[index].arguments += arguments
        }
    }

    /// The calls, each with an ID: one the model left out is made from its index.
    func finished() -> [ToolCall] {
        calls.enumerated().map { index, call in
            var call = call
            if call.id.isEmpty { call.id = "call_\(index)" }
            return call
        }
    }
}

/// Splits a byte stream into lines at `\n`, dropping a `\r` before it, and
/// refuses a line longer than its limit.
struct LineSplitter {
    let limit: Int
    private var line: [UInt8] = []

    init(limit: Int) { self.limit = limit }

    mutating func push(_ byte: UInt8) throws(GatewayError) -> String? {
        if byte == UInt8(ascii: "\n") { return take() }
        guard line.count < limit else {
            throw GatewayError("The Gateway sent a line longer than \(limit >> 20) MiB.")
        }
        line.append(byte)
        return nil
    }

    /// The last line, when the stream ends without a newline.
    mutating func finish() -> String? {
        line.isEmpty ? nil : take()
    }

    private mutating func take() -> String {
        if line.last == UInt8(ascii: "\r") { line.removeLast() }
        defer { line.removeAll(keepingCapacity: true) }
        return String(decoding: line, as: UTF8.self)
    }
}

/// HTTP over an ephemeral `URLSession`: no cache, cookies or credentials
/// are written to disk.
public struct URLSessionTransport: HTTPTransport {
    private let session: URLSession

    public init(session: URLSession = URLSession(configuration: .ephemeral)) {
        self.session = session
    }

    public func send(_ request: URLRequest) async throws -> HTTPResponse {
        let (bytes, response) = try await session.bytes(for: request)
        let status = (response as? HTTPURLResponse)?.statusCode ?? 0
        return HTTPResponse(status: status, body: CancellingBytes(bytes: bytes))
    }
}

/// URLSession's bytes, read straight through, so its own flow control holds
/// back the network while reading is slow; the data task is cancelled once
/// the iterator is let go, whether the body was read to its end or not.
struct CancellingBytes: AsyncSequence {
    typealias Element = UInt8
    let bytes: URLSession.AsyncBytes

    struct AsyncIterator: AsyncIteratorProtocol {
        var bytes: URLSession.AsyncBytes.AsyncIterator
        let cancel: TaskCanceller

        mutating func next() async throws -> UInt8? {
            try await bytes.next()
        }
    }

    func makeAsyncIterator() -> AsyncIterator {
        AsyncIterator(bytes: bytes.makeAsyncIterator(), cancel: TaskCanceller(bytes.task))
    }
}

/// Cancels a data task when it is let go; cancelling a finished task does
/// nothing.
final class TaskCanceller {
    private let task: URLSessionTask
    init(_ task: URLSessionTask) { self.task = task }
    deinit { task.cancel() }
}
