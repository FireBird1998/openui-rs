import CryptoKit
import Foundation

/// A tool's identity: the server that lists it and its exact name there.
/// Names compare by their UTF-8 bytes, as the model's alias hashes them, not
/// by Swift's canonical equivalence: `é` and `e\u{0301}` are two tools.
public struct ToolKey: Hashable, Sendable {
    public let server: URL
    public let name: String

    public static func == (lhs: ToolKey, rhs: ToolKey) -> Bool {
        lhs.server == rhs.server && ToolName.same(lhs.name, rhs.name)
    }

    public func hash(into hasher: inout Hasher) {
        hasher.combine(server)
        hasher.combine(ExactName(name))
    }
}

/// A tool name keyed by its exact UTF-8 bytes, for sets and dictionaries.
struct ExactName: Hashable, Sendable {
    let bytes: [UInt8]
    init(_ name: String) { bytes = Array(name.utf8) }
}

/// An enabled tool of a connected server, as the model is offered it.
///
/// MCP accepts any tool name a server sends (`spa ce`, `../x`, `a/b`,
/// full-width letters, emoji), and two servers may list look-alike names.
/// Chat Completions function names must match `^[a-zA-Z0-9_-]{1,64}$`. So
/// the model sees `alias`: the name with every other character made `_`,
/// cut to 40 characters, then `_` and 12 hexadecimal digits of the SHA-256
/// of the server address and the exact name. The alias is the same for the
/// same tool every time, so stored calls keep their meaning, and it maps
/// back to exactly one server's tool.
public struct OfferedTool: Sendable, Equatable {
    public let server: URL
    /// The exact name the server listed; the call uses it.
    public let name: String
    public let description: String?
    public let inputSchema: JSONValue
    /// The server marked the tool read-only (`annotations.readOnlyHint`).
    public let readOnly: Bool
    public let alias: String

    public init(server: URL, name: String, description: String?, inputSchema: JSONValue, readOnly: Bool) {
        self.server = server
        self.name = name
        self.description = description
        self.inputSchema = inputSchema
        self.readOnly = readOnly
        alias = Self.alias(server: server, name: name)
    }

    public var key: ToolKey { ToolKey(server: server, name: name) }

    var function: FunctionTool { FunctionTool(name: alias, description: description, parameters: inputSchema) }

    static func alias(server: URL, name: String) -> String {
        var readable = ""
        for scalar in name.unicodeScalars.prefix(40) {
            let kept = scalar.isASCII && (CharacterSet.alphanumerics.contains(scalar) || scalar == "_" || scalar == "-")
            readable.unicodeScalars.append(kept ? scalar : "_")
        }
        let digest = SHA256.hash(data: Data((server.absoluteString + "\n" + name).utf8))
        let hex = digest.prefix(6).map { String(format: "%02x", $0) }.joined()
        return (readable.isEmpty ? "tool" : readable) + "_" + hex
    }

    /// The tools to offer: none whose alias another offered tool shares, so
    /// a call always names one tool (upstream's helper refuses duplicate
    /// names too).
    static func unambiguous(_ tools: [OfferedTool]) -> [OfferedTool] {
        var counts: [String: Int] = [:]
        for tool in tools { counts[tool.alias, default: 0] += 1 }
        return tools.filter { counts[$0.alias] == 1 }
    }
}

/// How a tool's name is shown to the person, so that what they approve is
/// what runs: invisible, spacing and format characters (including direction
/// overrides) are written as `\u{…}`, and a name that is not plain ASCII is
/// also shown fully escaped, which tells look-alikes apart.
public enum ToolName {
    /// Whether two names are the same tool name: byte for byte, never by
    /// canonical equivalence.
    public static func same(_ lhs: String, _ rhs: String) -> Bool {
        lhs.utf8.elementsEqual(rhs.utf8)
    }

    public static func shown(_ name: String) -> String {
        var out = ""
        for scalar in name.unicodeScalars {
            let visible = scalar == " " || !(scalar.properties.isWhitespace || scalar.properties.generalCategory == .format
                || scalar.properties.generalCategory == .control || scalar.properties.isDefaultIgnorableCodePoint
                || scalar.properties.generalCategory == .lineSeparator
                || scalar.properties.generalCategory == .paragraphSeparator
                || scalar.properties.generalCategory == .unassigned
                || scalar.properties.generalCategory == .privateUse
                || scalar.properties.generalCategory == .surrogate)
            if visible { out.unicodeScalars.append(scalar) } else { out += escape(scalar) }
        }
        return out
    }

    /// Every character outside printable ASCII written as `\u{…}`, and a
    /// trailing space too; nil when that changes nothing.
    public static func escaped(_ name: String) -> String? {
        var out = ""
        var changed = false
        let scalars = Array(name.unicodeScalars)
        for (index, scalar) in scalars.enumerated() {
            let trailingSpace = scalar == " " && (index == scalars.count - 1 || index == 0)
            if (0x21...0x7E).contains(scalar.value) || (scalar == " " && !trailingSpace) {
                out.unicodeScalars.append(scalar)
            } else {
                out += escape(scalar)
                changed = true
            }
        }
        return changed ? out : nil
    }

    /// A tool name in words, as react-ui's `humanizeToolName` makes them:
    /// a `thesys_` or `openui_` prefix dropped, camel case split, `_`, `-`
    /// and `.` made spaces, and lower case. `getWeather` → "get weather".
    public static func humanized(_ name: String) -> String {
        var text = name.trimmingCharacters(in: .whitespacesAndNewlines)
        text = text.replacingOccurrences(of: "^(thesys|openui)[_-]", with: "",
                                         options: [.regularExpression, .caseInsensitive])
        text = text.replacingOccurrences(of: "([a-z0-9])([A-Z])", with: "$1 $2", options: .regularExpression)
        text = text.replacingOccurrences(of: "[_\\-.]+", with: " ", options: .regularExpression)
        text = text.replacingOccurrences(of: "\\s+", with: " ", options: .regularExpression)
        return text.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
    }

    /// A name the model made up, cut to the length a listed name may have
    /// (`MCPService.maxToolNameBytes`), before it is shown or sent back.
    static func cut(_ name: String) -> String {
        var kept = ""
        var bytes = 0
        for scalar in name.unicodeScalars {
            bytes += String(scalar).utf8.count
            guard bytes <= MCPService.maxToolNameBytes else { return kept + "…" }
            kept.unicodeScalars.append(scalar)
        }
        return kept
    }

    private static func escape(_ scalar: Unicode.Scalar) -> String {
        "\\u{" + String(format: "%04X", scalar.value) + "}"
    }
}

/// One row of an answer's "Behind the scenes" timeline: a tool call and how
/// it went.
public struct ToolStep: Identifiable, Sendable, Equatable {
    public enum Status: Sendable, Equatable {
        case waiting, running, finished, failed, declined, stopped

        /// A stored result's status: the app writes a refusal, a stop and an
        /// error in known forms; anything else finished.
        init(storedResult content: String) {
            switch content {
            case Template.toolDeclined: self = .declined
            case Template.toolStopped: self = .stopped
            case _ where content.hasPrefix("Error: "): self = .failed
            default: self = .finished
            }
        }
    }

    /// The call's ID.
    public let id: String
    /// The name the model called, which is the alias of a tool it was offered.
    public let calledName: String
    /// The tool's server; nil when the model called a name it was not offered.
    public let server: URL?
    /// The tool's exact name with invisible characters made visible.
    public let shownName: String
    /// The name fully escaped when it is not plain ASCII.
    public let escapedName: String?
    /// The arguments as the model wrote them.
    public let arguments: String
    public var status: Status
    /// What the model got back for the call, once it has a result.
    public var result: String?

    init(call: ToolCall, tool: OfferedTool?, status: Status) {
        id = call.id
        calledName = ToolName.cut(call.name)
        server = tool?.server
        shownName = ToolName.shown(tool?.name ?? calledName)
        escapedName = ToolName.escaped(tool?.name ?? calledName)
        arguments = call.arguments
        self.status = status
    }

    /// The row's label, as react-ui's `toolLabel` words it: "Using …" while
    /// it runs, "Used …" once it has a result and "… failed" when it
    /// failed. Waiting, declined and stopped are the app's own, as asking
    /// first is.
    public var label: String {
        let words = ToolName.humanized(shownName)
        let label = ToolLabel(name: shownName, words: words)
        return switch status {
        case .running: label.running
        case .finished: label.done
        case .failed: label.failed
        case .waiting: "Waiting for you to allow \(shownName)"
        case .declined: "You declined \(shownName)"
        case .stopped: "Stopped \(shownName)"
        }
    }
}

/// What a tool call reads as, per stage, copied from react-ui's
/// `toolLabels.tsx`: its built-in families matched on the name, else the
/// name in words.
struct ToolLabel: Equatable {
    let running: String
    let done: String
    let failed: String

    init(running: String, done: String, failed: String) {
        self.running = running
        self.done = done
        self.failed = failed
    }

    init(name: String, words: String) {
        let builtIn: [(pattern: String, label: ToolLabel)] = [
            ("image[_-]?search", ToolLabel(running: "Finding images", done: "Found images", failed: "Image search failed")),
            ("web[_-]?search", ToolLabel(running: "Searching the web", done: "Searched the web",
                                         failed: "Web search failed")),
            ("weather", ToolLabel(running: "Checking the weather", done: "Checked the weather",
                                  failed: "Weather check failed")),
            ("artifact|generate[_-]?report", ToolLabel(running: "Building the artifact", done: "Built the artifact",
                                                       failed: "Couldn't build the artifact")),
            ("^mcp[_-]?list[_-]?tools$", ToolLabel(running: "Connecting to tools", done: "Connected to tools",
                                                   failed: "Couldn't connect to tools")),
        ]
        if let match = builtIn.first(where: {
            name.range(of: $0.pattern, options: [.regularExpression, .caseInsensitive]) != nil
        }) {
            self = match.label
        } else if words.isEmpty {
            self.init(running: "Using a tool", done: "Used a tool", failed: "Tool failed")
        } else {
            self.init(running: "Using \(words)", done: "Used \(words)",
                      failed: words.prefix(1).uppercased() + words.dropFirst() + " failed")
        }
    }
}

/// A changing tool call waiting for the person: what it is, where it runs,
/// and with which arguments.
public struct ToolApproval: Sendable, Equatable, Identifiable {
    /// This prompt, never another's: an answer pressed for one prompt cannot
    /// answer the next, and each prompt is drawn as a fresh view.
    public let id = UUID()
    public let stepID: String
    public let shownName: String
    public let escapedName: String?
    public let server: URL?
    /// The arguments as compact JSON, in full: what the person approves is
    /// what is sent. Invisible and direction-changing characters (bidi
    /// controls such as U+202E, U+2028, U+2029, C0 and C1 controls) are
    /// written as `\u{…}`, as tool names are, so the text cannot hide or
    /// reorder what it shows.
    public let arguments: String

    init(step: ToolStep, arguments: JSONValue) {
        stepID = step.id
        shownName = step.shownName
        escapedName = step.escapedName
        server = step.server
        self.arguments = ToolName.shown(arguments.compact)
    }
}

/// The tools a chat thread may offer the model, and the person's standing
/// permissions for them. The app's is `MCPSettings`.
@MainActor public protocol ChatToolbox: AnyObject {
    /// The enabled tools of connected servers, in Settings order.
    func offeredTools() -> [OfferedTool]
    func isAlwaysAllowed(_ tool: OfferedTool) -> Bool
    /// Remembers "always allow this tool" for this server's tool, if it is
    /// still enabled; returns whether it was remembered. A refusal changes
    /// nothing.
    @discardableResult func alwaysAllow(_ tool: OfferedTool) -> Bool
    /// Calls the tool on its server and returns the MCP `tools/call` result
    /// as JSON text. `approved` says the person allowed this call; without
    /// it, only a tool that is read-only or always allowed now runs.
    func call(_ tool: OfferedTool, arguments: JSONValue, approved: Bool) async throws -> String
}

extension ChatToolbox {
    /// The tool as the toolbox offers it now, or nil when it is no longer
    /// offered: Settings may have refreshed, changed or disabled it since
    /// the answer began.
    func current(_ tool: OfferedTool) -> OfferedTool? {
        offeredTools().first { $0.alias == tool.alias && $0.key == tool.key }
    }
}
