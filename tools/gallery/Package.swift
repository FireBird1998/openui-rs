// swift-tools-version: 6.0
// The component gallery: a Mac app that shows each component the Intelligent
// UI library draws, one example program at a time, drawn through the
// library's public interface as a host app draws it. Build and open it with
// scripts/gallery.sh, which builds the core's binding first.
import PackageDescription

let package = Package(
    name: "Gallery",
    platforms: [.macOS("27.0")],
    products: [
        .executable(name: "Gallery", targets: ["Gallery"]),
    ],
    dependencies: [
        .package(path: "../../swift/OpenUINative"),
        // Test support only, for the test target below.
        .package(path: "../../swift/SwiftTestSupport"),
    ],
    targets: [
        // Everything but the app's entry point, so tests can reach it. The
        // examples are program files, one or more per component.
        .target(
            name: "GalleryKit",
            dependencies: [
                .product(name: "OpenUINative", package: "OpenUINative"),
                .product(name: "OpenUIIntelligentUI", package: "OpenUINative"),
            ],
            resources: [.copy("Examples")]
        ),
        .executableTarget(name: "Gallery", dependencies: ["GalleryKit"]),
        .testTarget(name: "GalleryKitTests", dependencies: [
            "GalleryKit",
            .product(name: "OpenUINative", package: "OpenUINative"),
            .product(name: "OpenUIIntelligentUI", package: "OpenUINative"),
            .product(name: "SwiftTestSupport", package: "SwiftTestSupport"),
        ]),
    ]
)
