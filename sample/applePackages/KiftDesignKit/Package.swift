// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "KiftDesignKit",
    platforms: [
        .iOS(.v16),
        .macOS(.v13)
    ],
    products: [
        .library(
            name: "KiftDesignKit",
            targets: ["KiftDesignKit"]
        )
    ],
    targets: [
        .target(
            name: "KiftDesignKit"
        ),
        .testTarget(
            name: "KiftDesignKitTests",
            dependencies: ["KiftDesignKit"]
        )
    ]
)
