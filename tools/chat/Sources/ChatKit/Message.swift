import Foundation

// The OpenUI message protocol, ported from upstream's lang-core
// `src/message.ts` (parseMessage, buildMessage) and react-ui's
// `OpenUIChat/utils/actionMessage.ts` (buildActionUserMessage). Marker lines
// such as `]]>openui:content?library=x`, `]]>openui:context` and
// `]]>openui:end` frame a stored message. The Swift runtime the app draws
// with has no port of these, and the core's binding is no longer linked.

/// A stored message split into its parts (lang-core `ParsedMessage`).
struct ParsedMessage: Equatable {
    /// Body of the last `content` section, or the whole text when there is none.
    let content: String
    /// Body of the `context` section: parsed JSON, else its raw text. `.null` when absent.
    let context: JSONValue
    /// String attributes of the winning `content` marker, in written order.
    let attributes: [(key: String, value: String)]
    /// An `end` line follows the winning `content` section.
    let end: Bool

    static func == (a: ParsedMessage, b: ParsedMessage) -> Bool {
        a.content == b.content && a.context == b.context && a.end == b.end
            && a.attributes.map(\.key) == b.attributes.map(\.key) && a.attributes.map(\.value) == b.attributes.map(\.value)
    }
}

enum OpenUIMessage {
    static let prefix = "]]>openui:"

    // lang-core's regular expressions. JavaScript's `$` without the m flag is
    // the end of input; ICU's would also match before a final `\r`, so `\z`.
    private static let marker = try! NSRegularExpression(pattern: #"^\]\]>openui:([a-z]+)(?:\?(.*))?\z"#)
    private static let retry = try! NSRegularExpression(pattern: #"([^\n])(?=\]\]>openui:content(?:\?|\r?\n|\z))"#)
    private static let retryCut = try! NSRegularExpression(pattern: #"[^\n](\]\]>[a-z:]*)\z"#)

    /// Splits a stored message into its content, context, attributes and end
    /// flag. While `streaming`, a last line that may still become a marker is
    /// held back.
    static func parse(_ raw: String, streaming: Bool = false) -> ParsedMessage {
        // Lines split on U+000A alone: a Swift Character joins "\r\n".
        guard raw.contains("]]>") else {
            let scalars = raw.unicodeScalars
            let newline = scalars.lastIndex(of: "\n")
            let lastLine = String(newline.map { scalars[scalars.index(after: $0)...] } ?? scalars[...])
            let held = streaming && !lastLine.isEmpty && prefix.hasPrefix(lastLine)
            var content = raw
            if held {
                var kept = newline.map { scalars[..<$0] } ?? scalars[scalars.startIndex..<scalars.startIndex]
                if kept.last == "\r" { kept = kept.dropLast() }
                content = String(kept)
            }
            return ParsedMessage(content: content, context: .null, attributes: [], end: false)
        }
        var text = retry.stringByReplacingMatches(in: raw, range: NSRange(raw.startIndex..., in: raw), withTemplate: "$1\n")
        if streaming, let cut = retryCut.firstMatch(in: text, range: NSRange(text.startIndex..., in: text)),
           let group = Range(cut.range(at: 1), in: text), "\(prefix)content".hasPrefix(text[group]),
           let whole = Range(cut.range, in: text) {
            text = String(text[..<text.index(after: whole.lowerBound)])
        }
        var lines = text.unicodeScalars.split(separator: "\n", omittingEmptySubsequences: false).map(String.init)
        let last = lines.last ?? ""
        let held = streaming && !last.isEmpty && (last.hasPrefix(prefix) || prefix.hasPrefix(last))
        if held { lines.removeLast() }

        struct Section {
            var kind: String?
            var attributes: [(key: String, value: String)]
            var lines: [String]
        }
        var sections = [Section(kind: nil, attributes: [], lines: [])]
        // The newline (and its `\r`) before a marker is not part of the body.
        func close() {
            guard var body = sections[sections.count - 1].lines.last else { return }
            if body.unicodeScalars.last == "\r" { body.unicodeScalars.removeLast() }
            sections[sections.count - 1].lines[sections[sections.count - 1].lines.count - 1] = body
        }
        var endAt = -1
        for (i, line) in lines.enumerated() {
            var bare = line
            if bare.unicodeScalars.last == "\r" { bare.unicodeScalars.removeLast() }
            guard let match = marker.firstMatch(in: bare, range: NSRange(bare.startIndex..., in: bare)),
                  let kindRange = Range(match.range(at: 1), in: bare) else {
                sections[sections.count - 1].lines.append(line)
                continue
            }
            close()
            let kind = String(bare[kindRange])
            if kind == "end" {
                endAt = sections.count - 1
                if i == lines.count - 2 && lines[i + 1].isEmpty { break }
                continue
            }
            let query = Range(match.range(at: 2), in: bare).map { String(bare[$0]) } ?? ""
            sections.append(Section(kind: kind, attributes: readAttributes(query), lines: []))
        }
        if held { close() }

        // Last content wins; text before the first marker is content only when there is none.
        let kinds = sections.map(\.kind)
        let win = max(0, kinds.lastIndex(of: "content") ?? -1)
        let ctx = kinds.lastIndex(of: "context") ?? -1
        var context: JSONValue = .null
        if ctx > win {
            let body = sections[ctx].lines.joined(separator: "\n")
            context = (try? JSONValue.parse(body)) ?? .string(body)
        }
        let winner = sections[win]
        return ParsedMessage(content: winner.lines.joined(separator: "\n"), context: context,
                             attributes: winner.attributes, end: endAt >= win)
    }

    /// Writes a stored message with its marker lines. A string context is
    /// written as is, any other as JSON; `nil` and `.null` are left out.
    static func build(content: String, context: JSONValue? = nil,
                      attributes: [(key: String, value: String)] = [], end: Bool = false) -> String {
        let query = attributes.map { "\(encode($0.key))=\(encode($0.value))" }.joined(separator: "&")
        var out = "\(prefix)content\(query.isEmpty ? "" : "?\(query)")\n\(content)"
        if let context, context != .null {
            out += "\n\(prefix)context\n\(context.string ?? context.compact)"
        }
        return end ? "\(out)\n\(prefix)end" : out
    }

    /// The stored user turn for a press that continues the conversation
    /// (react-ui `buildActionUserMessage`): the label as content and
    /// `["User clicked: label", formState, context?]` as context.
    static func actionUserMessage(label: String, formState: JSONValue?, context: JSONValue?) -> String {
        var parts: [JSONValue] = [.string("User clicked: \(label)")]
        if formState != nil || context != nil {
            parts.append(formState ?? .object([]))
        }
        if let context { parts.append(context) }
        let built = build(content: label, context: .array(parts))
        // No label: stored without the content line.
        guard label.isEmpty else { return built }
        return built.firstIndex(of: "\n").map { String(built[built.index(after: $0)...]) } ?? built
    }

    /// The same bytes as URLSearchParams: encodeURIComponent, then `!'()~`
    /// escaped and spaces as `+`.
    private static func encode(_ s: String) -> String {
        var allowed = CharacterSet.alphanumerics.intersection(CharacterSet(charactersIn: Unicode.Scalar(0)...Unicode.Scalar(127)))
        allowed.insert(charactersIn: "-_.*")
        allowed.insert(" ")
        return (s.addingPercentEncoding(withAllowedCharacters: allowed) ?? s).replacingOccurrences(of: " ", with: "+")
    }

    private static func decode(_ s: String) -> String {
        let spaced = s.replacingOccurrences(of: "+", with: " ")
        return spaced.removingPercentEncoding ?? s
    }

    private static func readAttributes(_ query: String) -> [(key: String, value: String)] {
        var out: [(key: String, value: String)] = []
        for pair in query.split(separator: "&", omittingEmptySubsequences: false) {
            let eq = pair.firstIndex(of: "=")
            let key = decode(String(eq.map { pair[..<$0] } ?? pair[...]))
            guard !key.isEmpty else { continue }
            let value = eq.map { decode(String(pair[pair.index(after: $0)...])) } ?? ""
            if let existing = out.firstIndex(where: { $0.key == key }) {
                out[existing].value = value
            } else {
                out.append((key, value))
            }
        }
        return out
    }
}
