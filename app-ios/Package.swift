// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "OmniMeshIOS",
    platforms: [
        .iOS(.v16),
        .macOS(.v13),
    ],
    products: [
        .library(
            name: "OmniMeshIOSCore",
            targets: ["OmniMeshIOSCore"]
        ),
    ],
    targets: [
        .target(
            name: "OmniMeshIOSCore",
            path: "Sources/OmniMeshIOSCore"
        ),
        .testTarget(
            name: "OmniMeshIOSCoreTests",
            dependencies: ["OmniMeshIOSCore"],
            path: "Tests/OmniMeshIOSCoreTests"
        ),
    ]
)
