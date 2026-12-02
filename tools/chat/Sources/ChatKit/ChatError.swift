import Foundation

/// How many bytes of JSON the app reads from one network response (the
/// Conversations API, an MCP server) or one saved preference: 8 MiB, the
/// core's `RuntimeLimits.maxJsonBytes`, which the app used while it drew
/// with OpenUINative.
let defaultHostByteLimit = 8 * 1024 * 1024

/// A refusal of the app's own: a limit it applies, or a resource it lacks.
public struct ChatError: Error, Sendable, Equatable, CustomStringConvertible, LocalizedError {
    public enum Kind: Sendable, Hashable {
        /// A response, an answer or a message went past one of the app's limits.
        case limitExceeded
        /// A file the app ships is missing or unreadable.
        case missingResource
    }

    /// A response went past `defaultHostByteLimit`.
    public static let hostInputByteLimitExceeded = Self(.limitExceeded, "host input byte limit")

    public let kind: Kind
    public let message: String

    public init(_ kind: Kind, _ message: String) {
        self.kind = kind
        self.message = message
    }

    public var description: String { message }
    public var errorDescription: String? { message }
}
