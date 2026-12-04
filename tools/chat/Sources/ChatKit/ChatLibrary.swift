import Foundation
import OpenUI
import OpenUIIntelligentUI

/// The component library answers are drawn with and the system message that
/// asks for it: upstream's Intelligent UI library drawn by its Swift port
/// (`intelligent-ui-swift`), in full prompt mode. The Gateway's cloud prompt
/// mode names react-ui's library, which this one is not, so the app sends
/// the whole prompt.
///
/// The Swift runtime writes no prompt: upstream builds it on a backend with
/// lang-core's `generateSystemPrompt` from the exported spec
/// (`IntelligentUI.library.specJSON`) and the TypeScript library's
/// `promptOptions` without the HtmlView clause. The app has no backend, so
/// it ships lang-core's prompt for this library as
/// `Library/intelligent-ui-prompt.txt`, the last copy upstream kept
/// (intelligent-ui-swift's `expected-prompt.txt` fixture, removed in
/// thesysdev/openui 30cd0bb62). A test checks it lists every component in
/// the library's spec.
public struct ChatLibrary: Sendable {
    /// The library each answer's session draws with.
    public let library: OpenUILibrary
    /// The system message sent with every request.
    public let systemPrompt: String

    /// The Intelligent UI library and its lang-core system prompt.
    public static func intelligentUI() throws -> ChatLibrary {
        ChatLibrary(library: IntelligentUI.library, systemPrompt: try resource("intelligent-ui-prompt", extension: "txt"))
    }

    static func resource(_ name: String, extension ext: String) throws -> String {
        guard let url = Bundle.module.url(forResource: name, withExtension: ext, subdirectory: "Library") else {
            throw ChatError(.missingResource, "the app has no \(name).\(ext)")
        }
        return try String(contentsOf: url, encoding: .utf8)
    }
}
