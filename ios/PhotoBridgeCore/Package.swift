// swift-tools-version: 6.2
import PackageDescription

let package = Package(
    name: "PhotoBridgeCore",
    platforms: [.iOS(.v26)],
    products: [.library(name: "PhotoBridgeCore", targets: ["PhotoBridgeCore"])],
    targets: [
        .target(name: "PhotoBridgeCore"),
        .testTarget(name: "PhotoBridgeCoreTests", dependencies: ["PhotoBridgeCore"], resources: [.copy("240fps.mov")]),
    ]
)
