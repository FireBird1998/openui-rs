import Foundation

/// One example: an OpenUI Lang program in `Examples` or `Examples/Core`,
/// named `<Component>-<n>.oui`.
///
/// A file starts with header comments, then the program:
///
///     // title: Grouped bar chart
///     // note: Hover a bar to see its value.
///     // network: Loads a video from youtube-nocookie.com.
///     root = Col([...])
///
/// `title` is required; `note` and `network` are optional. An example with a
/// `network` line reaches the network and says why; the gallery shows it only
/// after the person agrees. Every other example stays on this Mac: a picture
/// or page it shows comes from the gallery's own server, written in the file
/// as `http://gallery.invalid` (a name that never resolves) and swapped for
/// the server's address when the example is shown.
public struct GalleryExample: Sendable, Identifiable, Hashable {
    /// The file name without `.oui`, such as `Chart-3`.
    public let id: String
    /// The component the example is for: the file name before the last `-`.
    public let component: String
    /// Its place among the component's examples: the number after the last `-`.
    public let number: Int
    public let title: String
    public let note: String?
    /// Why it reaches the network, for an example that does.
    public let network: String?
    /// The program as written, with the loopback placeholder.
    public let program: String

    /// The address examples use for the gallery's own server.
    public static let loopbackPlaceholder = "http://gallery.invalid"

    /// The program to show, with the loopback placeholder pointed at `base`.
    public func program(loopback base: URL?) -> String {
        guard let base else { return program }
        var address = base.absoluteString
        while address.hasSuffix("/") { address.removeLast() }
        return program.replacingOccurrences(of: Self.loopbackPlaceholder, with: address)
    }

    /// Reads an example from its file name and text.
    public init(fileName: String, text: String) throws(GalleryExampleError) {
        guard fileName.hasSuffix(".oui") else { throw .badName(fileName) }
        let id = String(fileName.dropLast(4))
        guard let dash = id.lastIndex(of: "-"),
              let number = Int(id[id.index(after: dash)...]), number > 0,
              !id[..<dash].isEmpty,
              id[..<dash].allSatisfy({ $0.isASCII && ($0.isLetter || $0.isNumber) })
        else { throw .badName(fileName) }
        self.id = id
        self.component = String(id[..<dash])
        self.number = number

        var headers: [String: String] = [:]
        var lines = text.split(separator: "\n", omittingEmptySubsequences: false)[...]
        while let line = lines.first, line.hasPrefix("// ") {
            let field = line.dropFirst(3)
            guard let colon = field.firstIndex(of: ":") else { break }
            let key = String(field[..<colon])
            let value = field[field.index(after: colon)...].trimmingCharacters(in: .whitespaces)
            guard ["title", "note", "network"].contains(key), headers[key] == nil, !value.isEmpty else {
                throw .badHeader(fileName, String(line))
            }
            headers[key] = value
            lines = lines.dropFirst()
        }
        guard let title = headers["title"] else { throw .noTitle(fileName) }
        self.title = title
        self.note = headers["note"]
        self.network = headers["network"]
        let program = lines.joined(separator: "\n").trimmingCharacters(in: .whitespacesAndNewlines)
        guard !program.isEmpty else { throw .noProgram(fileName) }
        self.program = program
    }

    /// Every example for the given library, by component then number.
    public static func bundled(for library: GalleryLibrary = .intelligentUI) throws -> [GalleryExample] {
        guard let folder = Bundle.module.url(forResource: "Examples", withExtension: nil) else {
            throw GalleryExampleError.noFolder
        }
        return try load(from: library == .core ? folder.appending(path: "Core") : folder)
    }

    /// Every `.oui` file in `folder`, by component then number.
    public static func load(from folder: URL) throws -> [GalleryExample] {
        let files = try FileManager.default.contentsOfDirectory(at: folder, includingPropertiesForKeys: nil)
        var examples: [GalleryExample] = []
        for file in files where file.pathExtension == "oui" {
            let text = try String(contentsOf: file, encoding: .utf8)
            examples.append(try GalleryExample(fileName: file.lastPathComponent, text: text))
        }
        return examples.sorted { ($0.component, $0.number) < ($1.component, $1.number) }
    }
}

public enum GalleryExampleError: Error, Equatable, CustomStringConvertible {
    case noFolder
    case badName(String)
    case badHeader(String, String)
    case noTitle(String)
    case noProgram(String)

    public var description: String {
        switch self {
        case .noFolder: "The gallery's Examples folder is missing from its bundle"
        case let .badName(name): "\(name): an example is named <Component>-<n>.oui, n from 1"
        case let .badHeader(name, line): "\(name): \(line) is not a title, note or network line, or repeats one"
        case let .noTitle(name): "\(name): no // title: line"
        case let .noProgram(name): "\(name): no program after the header"
        }
    }
}
