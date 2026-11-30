import Foundation
import OpenUIIntelligentUI
import OpenUINative

/// The two component libraries shown by the gallery.
public enum GalleryLibrary: String, CaseIterable, Identifiable, Sendable {
    case intelligentUI = "Intelligent UI"
    case core = "Core"

    public var id: Self { self }

    func makeLibrary(using core: Core) async throws -> Library {
        switch self {
        case .intelligentUI: try await core.intelligentUILibrary()
        case .core: try await core.library(schema: Self.coreSchema())
        }
    }

    static func coreSchema() throws -> String {
        guard let url = Bundle.module.url(forResource: "react-ui-schema", withExtension: "json",
                                          subdirectory: "Library") else {
            throw OpenUIError(.invalidSchema, "The gallery has no react-ui-schema.json")
        }
        return try String(contentsOf: url, encoding: .utf8)
    }
}
