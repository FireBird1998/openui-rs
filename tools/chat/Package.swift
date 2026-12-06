// swift-tools-version: 6.0
// The chat app: a sandboxed Mac app that asks the Thesys Gateway for answers
// in OpenUI Lang and draws them natively with upstream's Swift OpenUI runtime
// (`swift-lang`) and its Intelligent UI library (`intelligent-ui-swift`).
// Both come by URL from thesysdev/openui, whose root manifest exposes their
// products (`OpenUI`, `OpenUILang`, `OpenUIIntelligentUI`). Upstream has no
// SwiftPM release tag yet (its 1.3.0 is not tagged), so the dependency is
// pinned to the commit that merged both packages. OPENUI_CHECKOUT, when set,
// names a local checkout of thesysdev/openui (absolute, or relative to this
// package) to build against instead, through the same root manifest.
// The app does not link the core's Rust binding. Build it with scripts/chat.sh.
import Foundation
import PackageDescription

let checkout = Context.environment["OPENUI_CHECKOUT"].flatMap { $0.isEmpty ? nil : $0 }
let openui: Package.Dependency = checkout.map { .package(path: $0) }
    ?? .package(url: "https://github.com/thesysdev/openui.git",
                revision: "73b7d49938b38d1df25f61ec31e1497953254399")
// A local package is named by its folder, a remote one by its URL.
let openuiPackage = checkout.map { URL(fileURLWithPath: $0).standardizedFileURL.lastPathComponent.lowercased() }
    ?? "openui"

let package = Package(
    name: "Chat",
    platforms: [.macOS("27.0")],
    products: [
        .executable(name: "Chat", targets: ["Chat"]),
    ],
    dependencies: [
        openui,
        // Test support only, for the test target below.
        .package(path: "../../swift/SwiftTestSupport"),
        .package(url: "https://github.com/modelcontextprotocol/swift-sdk.git", exact: "0.12.1"),
    ],
    targets: [
        // Everything but the app's entry point, so tests can reach it.
        .target(
            name: "ChatKit",
            dependencies: [
                .product(name: "OpenUI", package: openuiPackage),
                .product(name: "OpenUIIntelligentUI", package: openuiPackage),
                .product(name: "MCP", package: "swift-sdk"),
            ],
            resources: [.copy("Library")]
        ),
        .executableTarget(name: "Chat", dependencies: ["ChatKit"]),
        .testTarget(name: "ChatKitTests", dependencies: [
            "ChatKit", .product(name: "SwiftTestSupport", package: "SwiftTestSupport"),
            .product(name: "OpenUI", package: openuiPackage),
        ], resources: [.copy("Recordings")]),
    ]
)
