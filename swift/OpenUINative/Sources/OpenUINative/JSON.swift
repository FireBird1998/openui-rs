import Foundation

/// A JSON value that keeps object keys in the order they were written, which
/// Foundation's decoders don't. Props are drawn in the core's order.
///
/// Swift frees a recursive enum recursively, so a value an app builds deeper
/// than its thread's stack allows is the app's to release; the library
/// refuses and safely releases what it is handed above the depth limit.
public enum JSONValue: Sendable, Equatable {
    case null
    case bool(Bool)
    case number(Double)
    case string(String)
    case array([JSONValue])
    case object([(key: String, value: JSONValue)])

    /// Compares on an explicit stack, so no depth of nesting adds a call
    /// frame: an app can build values far deeper than `parse` accepts.
    public static func == (a: JSONValue, b: JSONValue) -> Bool {
        var pairs: [(JSONValue, JSONValue)] = [(a, b)]
        while let (x, y) = pairs.popLast() {
            switch (x, y) {
            case (.null, .null): continue
            case let (.bool(p), .bool(q)): if p != q { return false }
            case let (.number(p), .number(q)): if p != q { return false }
            case let (.string(p), .string(q)): if p != q { return false }
            case let (.array(p), .array(q)):
                guard p.count == q.count else { return false }
                // As `Array ==` does, which the recursive comparison used:
                // two arrays sharing one buffer are equal without comparing
                // elements (so an array holding NaN equals itself). Objects
                // had no such shortcut and have none here.
                if p.isEmpty || JSONValue.sharesBuffer(p, q) { continue }
                pairs.append(contentsOf: zip(p, q))
            case let (.object(p), .object(q)):
                guard p.count == q.count else { return false }
                for (l, r) in zip(p, q) {
                    guard l.key == r.key else { return false }
                    pairs.append((l.value, r.value))
                }
            default: return false
            }
        }
        return true
    }

    /// The value at `key`, if this is an object that has it.
    public subscript(key: String) -> JSONValue? {
        guard case let .object(entries) = self else { return nil }
        return entries.first { $0.key == key }?.value
    }

    public var string: String? {
        if case let .string(s) = self { s } else { nil }
    }

    public var bool: Bool? {
        if case let .bool(b) = self { b } else { nil }
    }

    public var number: Double? {
        if case let .number(n) = self { n } else { nil }
    }

    public var array: [JSONValue]? {
        if case let .array(a) = self { a } else { nil }
    }

    /// Compact JSON text, for showing values that have no better form and
    /// for handing values to the core. A NaN or infinite number is written
    /// `null`, as `JSON.stringify` writes it. Written from an explicit stack, as
    /// `parse` reads, so no depth of nesting adds a call frame: the async
    /// calls that send an app's values to the core run on threads with small
    /// stacks.
    public var compact: String {
        var out = ""
        _ = writeCompact(to: &out, byteLimit: .max)
        return out
    }

    /// A host callback can return a short chain of shared arrays whose expanded
    /// text is enormous. Charge the JSON bytes as they are written.
    package func compact(byteLimit: Int) -> String? {
        var out = ""
        return writeCompact(to: &out, byteLimit: byteLimit) ? out : nil
    }

    private func writeCompact(to out: inout String, byteLimit: Int) -> Bool {
        var work: [CompactStep] = [.value(self)]
        while let step = work.popLast() {
            guard out.utf8.count < byteLimit else { return false }
            switch step {
            case let .value(value):
                switch value {
                case .null: out += "null"
                case let .bool(b): out += b ? "true" : "false"
                // JSON has no NaN or infinity: `JSON.stringify` writes them
                // null, the boundary rule ruled for #259 (#281).
                case let .number(n): out += n.isFinite ? JSONValue.format(n) : "null"
                case let .string(s):
                    guard Self.appendQuoted(s, to: &out, byteLimit: byteLimit) else { return false }
                case let .array(items):
                    out += "["
                    work.append(.array(items[...]))
                case let .object(entries):
                    out += "{"
                    work.append(.object(entries[...]))
                }
            case let .array(items):
                guard let first = items.first else { out += "]"; continue }
                if items.startIndex > 0 { out += "," }
                work.append(.array(items.dropFirst()))
                work.append(.value(first))
            case let .object(entries):
                guard let first = entries.first else { out += "}"; continue }
                if entries.startIndex > 0 { out += "," }
                guard Self.appendQuoted(first.key, to: &out, byteLimit: byteLimit) else { return false }
                out += ":"
                work.append(.object(entries.dropFirst()))
                work.append(.value(first.value))
            }
        }
        return out.utf8.count <= byteLimit
    }

    /// Whether two arrays are one buffer, as `Array ==` checks first.
    private static func sharesBuffer(_ a: [JSONValue], _ b: [JSONValue]) -> Bool {
        a.withUnsafeBufferPointer { x in b.withUnsafeBufferPointer { y in x.baseAddress == y.baseAddress } }
    }

    /// Keep only the current path and the remaining siblings at each level.
    private enum CompactStep {
        case value(JSONValue)
        case array(ArraySlice<JSONValue>)
        case object(ArraySlice<(key: String, value: JSONValue)>)
    }

    /// A number the way JavaScript prints it: no ".0" on whole numbers.
    public static func format(_ n: Double) -> String {
        if n == n.rounded(), abs(n) < 1e15 { String(Int64(n)) } else { String(n) }
    }

    static func quote(_ s: String) -> String {
        var out = ""
        _ = appendQuoted(s, to: &out, byteLimit: .max)
        return out
    }

    private static func appendQuoted(_ s: String, to out: inout String, byteLimit: Int) -> Bool {
        guard s.utf8.count <= byteLimit - out.utf8.count else { return false }
        out += "\""
        for scalar in s.unicodeScalars {
            guard out.utf8.count < byteLimit else { return false }
            switch scalar {
            case "\"": out += "\\\""
            case "\\": out += "\\\\"
            case "\n": out += "\\n"
            case "\r": out += "\\r"
            case "\t": out += "\\t"
            case _ where scalar.value < 0x20: out += String(format: "\\u%04x", scalar.value)
            default: out.unicodeScalars.append(scalar)
            }
        }
        out += "\""
        return out.utf8.count <= byteLimit
    }
}

public struct JSONError: Error, CustomStringConvertible {
    public let offset: Int
    public let reason: String
    public var description: String { "JSON error at byte \(offset): \(reason)" }
}

extension JSONValue {
    /// Parses JSON text. Escaped lone surrogates, which JavaScript strings may
    /// hold but Swift strings can't, become U+FFFD. Parsing is iterative; values
    /// at depth 512 are refused with JSONError (root is depth zero).
    public static func parse(_ text: String) throws(JSONError) -> JSONValue {
        var reader = Reader(bytes: Array(text.utf8))
        reader.skipSpace()
        let value = try reader.value()
        reader.skipSpace()
        guard reader.at == reader.bytes.count else { throw reader.fail("trailing text") }
        return value
    }

    /// Whether `parse` would refuse this value's text as nested too deeply:
    /// something in it sits at depth `Reader.maxDepth` or more (root is depth
    /// zero; an empty array or object adds no level below it). Measured on an
    /// explicit stack, so any depth is measured without overflowing.
    var nestsTooDeeply: Bool { nestsTooDeeply(at: 0) }

    /// The same, for this value placed at `depth` inside other JSON: the
    /// store, say, keeps a state variable's value one level under its name.
    func nestsTooDeeply(at depth: Int) -> Bool {
        var pending: [(value: JSONValue, depth: Int)] = [(self, depth)]
        while let (value, depth) = pending.popLast() {
            switch value {
            case let .array(items):
                guard !items.isEmpty else { continue }
                guard depth + 1 < Reader.maxDepth else { return true }
                pending.append(contentsOf: items.lazy.map { ($0, depth + 1) })
            case let .object(entries):
                guard !entries.isEmpty else { continue }
                guard depth + 1 < Reader.maxDepth else { return true }
                pending.append(contentsOf: entries.lazy.map { ($0.value, depth + 1) })
            case .null, .bool, .number, .string:
                continue
            }
        }
        return false
    }

    /// The depth `parse` refuses at, for the library's refusals of app values.
    static var depthLimit: Int { Reader.maxDepth }

    /// The reason given where an app's value nests deeper than `parse` reads,
    /// in the core's wording for host JSON past its own limit.
    static var nestsTooDeeplyReason: String { "JSON nests deeper than \(depthLimit) levels" }

    /// Releases `value`, when this holds its last reference, without a call
    /// frame per level: each array or object hands its children to a
    /// worklist before it is freed, so each child is freed from the worklist
    /// rather than from inside its parent. Parts the app still holds are left
    /// to it.
    static func release(_ value: consuming JSONValue?) {
        guard let value = consume value else { return }
        var pending: [JSONValue] = [consume value]
        while var next = pending.popLast() {
            switch next {
            case let .array(items):
                next = .null
                pending.append(contentsOf: items)
            case let .object(entries):
                next = .null
                pending.append(contentsOf: entries.lazy.map(\.value))
            case .null, .bool, .number, .string:
                continue
            }
        }
    }
}

private struct Reader {
    /// Bounds retained nesting, including ARC destruction, on a 512 KB stack.
    static let maxDepth = 512

    let bytes: [UInt8]
    var at = 0

    func fail(_ reason: String) -> JSONError { JSONError(offset: at, reason: reason) }

    mutating func skipSpace() {
        while at < bytes.count, [0x20, 0x09, 0x0A, 0x0D].contains(bytes[at]) { at += 1 }
    }

    mutating func expect(_ word: String) throws(JSONError) {
        for b in word.utf8 {
            guard at < bytes.count, bytes[at] == b else { throw fail("expected \(word)") }
            at += 1
        }
    }

    private struct Frame {
        var items: [JSONValue] = []
        var entries: [(key: String, value: JSONValue)] = []
        var key: String?
        var object: Bool
    }

    /// Containers are assembled on an explicit stack; no input depth adds a
    /// Swift call frame. The cap also bounds destruction of partially read data.
    mutating func value() throws(JSONError) -> JSONValue {
        var stack: [Frame] = []
        var ready: JSONValue?
        while true {
            if ready == nil {
                skipSpace()
                guard stack.count < Self.maxDepth else { throw fail("nested too deeply") }
                guard at < bytes.count else { throw fail("unexpected end") }
                switch bytes[at] {
                case UInt8(ascii: "{"), UInt8(ascii: "["):
                    let object = bytes[at] == UInt8(ascii: "{")
                    at += 1
                    skipSpace()
                    let end = object ? UInt8(ascii: "}") : UInt8(ascii: "]")
                    if at < bytes.count, bytes[at] == end {
                        at += 1
                        ready = object ? .object([]) : .array([])
                    } else {
                        var frame = Frame(object: object)
                        if object { frame.key = try key() }
                        stack.append(frame)
                        continue
                    }
                case UInt8(ascii: "\""): ready = .string(try string())
                case UInt8(ascii: "t"): try expect("true"); ready = .bool(true)
                case UInt8(ascii: "f"): try expect("false"); ready = .bool(false)
                case UInt8(ascii: "n"): try expect("null"); ready = .null
                default: ready = .number(try number())
                }
            }
            guard let value = ready else { throw fail("expected a value") }
            guard var frame = stack.popLast() else { return value }
            if frame.object {
                guard let key = frame.key else { throw fail("expected a key") }
                frame.entries.append((key, value))
            } else { frame.items.append(value) }
            ready = nil
            skipSpace()
            guard at < bytes.count else { throw fail("unexpected end") }
            if bytes[at] == UInt8(ascii: ",") {
                at += 1
                if frame.object { frame.key = try key() }
                stack.append(frame)
            } else if bytes[at] == (frame.object ? UInt8(ascii: "}") : UInt8(ascii: "]")) {
                at += 1
                ready = frame.object ? .object(frame.entries) : .array(frame.items)
            } else { throw fail(frame.object ? "expected , or }" : "expected , or ]") }
        }
    }

    mutating func key() throws(JSONError) -> String {
        skipSpace()
        guard at < bytes.count, bytes[at] == UInt8(ascii: "\"") else { throw fail("expected a key") }
        let key = try string()
        skipSpace()
        try expect(":")
        return key
    }

    mutating func number() throws(JSONError) -> Double {
        let start = at
        while at < bytes.count, "+-0123456789.eE".utf8.contains(bytes[at]) { at += 1 }
        guard at > start, let n = Double(String(decoding: bytes[start..<at], as: UTF8.self)) else {
            throw fail("expected a value")
        }
        return n
    }

    mutating func hex4() throws(JSONError) -> UInt32 {
        guard at + 4 <= bytes.count,
              let v = UInt32(String(decoding: bytes[at..<at + 4], as: UTF8.self), radix: 16)
        else { throw fail("bad \\u escape") }
        at += 4
        return v
    }

    mutating func string() throws(JSONError) -> String {
        at += 1 // the opening quote
        var out: [UInt8] = []
        func append(_ scalar: Unicode.Scalar) { out.append(contentsOf: Array(String(scalar).utf8)) }
        while true {
            guard at < bytes.count else { throw fail("unterminated string") }
            let b = bytes[at]
            at += 1
            if b == UInt8(ascii: "\"") { return String(decoding: out, as: UTF8.self) }
            guard b == UInt8(ascii: "\\") else { out.append(b); continue }
            guard at < bytes.count else { throw fail("unterminated string") }
            let e = bytes[at]
            at += 1
            switch e {
            case UInt8(ascii: "\""): out.append(0x22)
            case UInt8(ascii: "\\"): out.append(0x5C)
            case UInt8(ascii: "/"): out.append(0x2F)
            case UInt8(ascii: "b"): out.append(0x08)
            case UInt8(ascii: "f"): out.append(0x0C)
            case UInt8(ascii: "n"): out.append(0x0A)
            case UInt8(ascii: "r"): out.append(0x0D)
            case UInt8(ascii: "t"): out.append(0x09)
            case UInt8(ascii: "u"):
                let unit = try hex4()
                if (0xD800..<0xDC00).contains(unit),
                   at + 6 <= bytes.count, bytes[at] == UInt8(ascii: "\\"), bytes[at + 1] == UInt8(ascii: "u") {
                    let save = at
                    at += 2
                    let low = try hex4()
                    if (0xDC00..<0xE000).contains(low) {
                        append(Unicode.Scalar(0x10000 + ((unit - 0xD800) << 10) + (low - 0xDC00)) ?? "\u{FFFD}")
                        continue
                    }
                    at = save
                }
                append(Unicode.Scalar(unit) ?? "\u{FFFD}")
            default:
                throw fail("bad escape")
            }
        }
    }
}
