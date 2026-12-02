// swift-tools-version: 6.0
// The chat app: a sandboxed Mac app that asks the Thesys Gateway for answers
// in OpenUI Lang and draws them natively with upstream's Swift OpenUI runtime
// (`swift-lang`) and its Intelligent UI library (`intelligent-ui-swift`),
// both from a local checkout of thesysdev/openui: ~/thesys/openui, or the
// folder named by OPENUI_CHECKOUT (absolute, or relative to this package).
// The app does not link the core's Rust binding. Build it with scripts/chat.sh.
import PackageDescription

let openui = Context.environment["OPENUI_CHECKOUT"] ?? "../../../../thesys/openui"

let package = Package(
    name: "Chat",
    platforms: [.macOS("27.0")],
    products: [
        .executable(name: "Chat", targets: ["Chat"]),
    ],
    dependencies: [
        .package(path: "\(openui)/packages/swift-lang"),
        .package(path: "\(openui)/packages/libraries/intelligent-ui-swift"),
        // Test support only, for the test target below.
        .package(path: "../../swift/SwiftTestSupport"),
        .package(url: "https://github.com/modelcontextprotocol/swift-sdk.git", exact: "0.12.1"),
    ],
    targets: [
        // Everything but the app's entry point, so tests can reach it.
        .target(
            name: "ChatKit",
            dependencies: [
                .product(name: "OpenUI", package: "swift-lang"),
                .product(name: "OpenUIIntelligentUI", package: "intelligent-ui-swift"),
                .product(name: "MCP", package: "swift-sdk"),
            ],
            resources: [.copy("Library")]
        ),
        .executableTarget(name: "Chat", dependencies: ["ChatKit"]),
        .testTarget(name: "ChatKitTests", dependencies: [
            "ChatKit", .product(name: "SwiftTestSupport", package: "SwiftTestSupport"),
            .product(name: "OpenUI", package: "swift-lang"),
        ], resources: [.copy("Recordings")]),
    ]
)
