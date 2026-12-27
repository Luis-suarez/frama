// swift-tools-version: 5.10
import PackageDescription

let package = Package(
    name: "FramaApple",
    defaultLocalization: "zh-Hans",
    platforms: [
        .macOS(.v14),
        .iOS(.v17),
        .tvOS(.v17),
    ],
    products: [
        .library(name: "FramaCoreKit", targets: ["FramaCoreKit"]),
        .library(name: "FramaPlayerKit", targets: ["FramaPlayerKit"]),
        .library(name: "FramaSharedUI", targets: ["FramaSharedUI"]),
        .executable(name: "FramaMac", targets: ["FramaMac"]),
    ],
    dependencies: [
        // FramaMpvDynamic.xcframework (true MH_DYLIB built from LGPL MPVKit 1.1.1 slices via scripts/build-mpv-dynamic-xcframework.sh)
        // is consumed directly as a binaryTarget below so SwiftPM emits ZERO unused-package warnings and links 0 static LGPL bytes.
        .package(url: "https://github.com/sparkle-project/Sparkle.git", exact: "2.11.1"),
    ],
    targets: [
        .binaryTarget(
            name: "EmbyCoreFFI",
            path: "Artifacts/EmbyCoreFFI.xcframework"
        ),
        .binaryTarget(
            name: "FramaMpvDynamic",
            path: "Artifacts/FramaMpvDynamic.xcframework"
        ),
        .binaryTarget(
            name: "FramaFFmpegDynamic",
            path: "Artifacts/FramaFFmpegDynamic.xcframework"
        ),
        .target(
            name: "FramaCoreKit",
            dependencies: [
                "EmbyCoreFFI",
            ],
            linkerSettings: [
                .linkedLibrary("sqlite3"),
                .linkedFramework("Security"),
                .linkedFramework("Network"),
                .linkedFramework("LocalAuthentication"),
                .linkedFramework("CFNetwork", .when(platforms: [.iOS])),
                .linkedFramework("CoreFoundation", .when(platforms: [.iOS])),
                .linkedFramework("SystemConfiguration", .when(platforms: [.macOS])),
            ]
        ),
        .target(
            name: "FramaPlayerKit",
            dependencies: [
                "FramaCoreKit",
                .target(name: "FramaMpvDynamic", condition: .when(platforms: [.macOS])),
                .target(name: "FramaFFmpegDynamic", condition: .when(platforms: [.iOS])),
            ],
            linkerSettings: [
                .linkedFramework("AVFoundation"),
                .linkedFramework("AVKit"),
                .linkedFramework("AudioToolbox"),
                .linkedFramework("CoreMedia"),
                .linkedFramework("CoreVideo"),
                .linkedFramework("Metal"),
                .linkedFramework("QuartzCore"),
                .linkedFramework("VideoToolbox"),
                .linkedFramework("IOKit", .when(platforms: [.macOS])),
            ]
        ),
        .target(
            name: "FramaSharedUI",
            dependencies: [
                "FramaCoreKit",
                "FramaPlayerKit",
            ],
            resources: [
                .process("Resources"),
            ]
        ),
        .executableTarget(
            name: "FramaMac",
            dependencies: [
                "FramaCoreKit",
                "FramaPlayerKit",
                "FramaSharedUI",
                .product(name: "Sparkle", package: "Sparkle", condition: .when(platforms: [.macOS])),
            ],
            linkerSettings: [
                .linkedFramework("AppKit", .when(platforms: [.macOS])),
                .linkedFramework("AuthenticationServices"),
                .linkedFramework("MediaPlayer"),
            ]
        ),
        .executableTarget(
            name: "FramaTestRunner",
            dependencies: [
                "FramaCoreKit",
                "FramaPlayerKit",
                "FramaSharedUI",
            ],
            linkerSettings: [
                .linkedFramework("AppKit", .when(platforms: [.macOS])),
            ]
        ),
        .testTarget(
            name: "FramaCoreKitTests",
            dependencies: ["FramaCoreKit"]
        ),
        .testTarget(
            name: "FramaPlayerKitTests",
            dependencies: ["FramaPlayerKit", "FramaCoreKit"],
            exclude: ["Fixtures"]
        ),
        .testTarget(
            name: "FramaSharedUITests",
            dependencies: ["FramaSharedUI", "FramaPlayerKit", "FramaCoreKit"]
        ),
    ]
)
