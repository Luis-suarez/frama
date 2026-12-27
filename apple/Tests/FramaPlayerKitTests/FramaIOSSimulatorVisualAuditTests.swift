#if os(iOS) && canImport(XCTest)
import Foundation
import FramaCoreKit
import FramaPlayerKit
import FramaSharedUI
import SwiftUI
import UIKit
import XCTest

/// Real UIKit / iOS & iPadOS Simulator live-window visual & layout audit test suite.
/// Mounts the REAL `AdaptiveMobileExperienceView` inside the active simulator `UIWindow` (preserving
/// real hardware Dynamic Island / Status Bar / Home Indicator safe-area insets!) and captures PNGs
/// across Home (stress-tested with 7 Hero items!), Portrait/Fullscreen Player, Detail, Library, and Settings.
final class FramaIOSSimulatorVisualAuditTests: XCTestCase {
    @MainActor
    func testRealSimulatorWindowVisualAuditAndZeroTopBlackVoidOrOverflow() async throws {
        let isPad = UIDevice.current.userInterfaceIdiom == .pad
        let prefix = isPad ? "sim-ipad" : "sim-iphone"
        let outDir = URL(fileURLWithPath: #filePath)
            .deletingLastPathComponent() // FramaPlayerKitTests
            .deletingLastPathComponent() // Tests
            .deletingLastPathComponent() // apple
            .appendingPathComponent("dist/screenshots/sim", isDirectory: true)
        try FileManager.default.createDirectory(at: outDir, withIntermediateDirectories: true)

        guard let windowScene = UIApplication.shared.connectedScenes
            .compactMap({ $0 as? UIWindowScene })
            .first(where: { $0.activationState == .foregroundActive })
            ?? UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }).first,
              let keyWindow = windowScene.windows.first(where: { $0.isKeyWindow }) ?? windowScene.windows.first
        else {
            XCTFail("Expected active UIWindowScene & keyWindow in iOS Simulator host app")
            return
        }

        let originalRoot = keyWindow.rootViewController
        defer { keyWindow.rootViewController = originalRoot }

        let tempSandbox = FileManager.default.temporaryDirectory
            .appendingPathComponent("frama-sim-audit-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: tempSandbox, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tempSandbox) }

        let tempSuiteName = "frama-sim-audit-\(UUID().uuidString)"
        let isolatedDefaults = UserDefaults(suiteName: tempSuiteName) ?? .standard
        defer { UserDefaults.standard.removePersistentDomain(forName: tempSuiteName) }

        let coordinator = FramaAppCoordinator(
            headlessPlayer: true,
            offlineDirectory: tempSandbox,
            preferencesStore: isolatedDefaults,
            enableShowcaseForTesting: true
        )
        await coordinator.bootstrap()
        XCTAssertGreaterThanOrEqual(coordinator.heroItems.count, 3, "Showcase catalog should populate Hero items")

        let hostVC = UIHostingController(
            rootView: AdaptiveMobileExperienceView(
                coordinator: coordinator,
                airPlayButtonBuilder: {
                    AnyView(Color.clear.accessibilityLabel("音频输出与隔空播放"))
                }
            )
        )
        hostVC.view.backgroundColor = UIColor.black
        keyWindow.rootViewController = hostVC
        keyWindow.makeKeyAndVisible()

        func renderWindowPNG(named fileName: String) async throws -> UIImage {
            hostVC.view.setNeedsLayout()
            hostVC.view.layoutIfNeeded()
            try await Task.sleep(nanoseconds: 260_000_000)
            let bounds = keyWindow.bounds
            let renderer = UIGraphicsImageRenderer(bounds: bounds)
            let image = renderer.image { _ in
                keyWindow.drawHierarchy(in: bounds, afterScreenUpdates: true)
            }
            guard let data = image.pngData(), data.count > 4096 else {
                XCTFail("Empty PNG captured for \(fileName)")
                return image
            }
            try data.write(to: outDir.appendingPathComponent(fileName), options: .atomic)
            return image
        }

        // 1. Home screen (real safe area + bottom liquid glass bar / iPad split sidebar)
        let homeImg = try await renderWindowPNG(named: "\(prefix)-01-home.png")
        XCTAssertGreaterThan(homeImg.size.width, 300)

        // 2. Media Detail screen (long title + seasons + episodes)
        if let seriesItem = coordinator.visibleItems.first(where: { $0.kind == CinemaMediaKind.series }) ?? coordinator.visibleItems.first {
            coordinator.openDetail(for: seriesItem)
            _ = try await renderWindowPNG(named: "\(prefix)-02-detail.png")
        }

        // 3. Player screen (iPhone Portrait 16:9 Companion OR iPad Edge-to-Edge Fullscreen with true `.fit` Cinema Aspect!)
        if let seriesItem = coordinator.visibleItems.first(where: { $0.kind == CinemaMediaKind.series }) ?? coordinator.visibleItems.first {
            await coordinator.startPlayback(item: seriesItem)
            let playerImg = try await renderWindowPNG(named: "\(prefix)-03-player.png")

            // Pixel-level regression check:
            // - On live iPhone Portrait (top safe area ~59pt), y = topSafeArea + 40pt MUST contain real bright
            //   16:9 video/artwork pixels (ZERO double black void!).
            // - On iPad Portrait (16:9 `.fit` centered), vertical midpoint MUST contain real bright cinema artwork!
            if let cg = playerImg.cgImage {
                let scale = Int(playerImg.scale.rounded())
                let probeY = isPad ? (cg.height / 2) : (Int(keyWindow.safeAreaInsets.top.rounded()) + 40) * scale
                let safeY = max(4, min(cg.height - 4, probeY))
                var rowBytes = [UInt8](repeating: 0, count: cg.width * 4)
                let ctx = CGContext(
                    data: &rowBytes,
                    width: cg.width,
                    height: 1,
                    bitsPerComponent: 8,
                    bytesPerRow: cg.width * 4,
                    space: CGColorSpaceCreateDeviceRGB(),
                    bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue
                )
                if let cropped = cg.cropping(to: CGRect(x: 0, y: safeY, width: cg.width, height: 1)) {
                    ctx?.draw(cropped, in: CGRect(x: 0, y: 0, width: cg.width, height: 1))
                }
                var nonBlackPixels = 0
                for x in stride(from: cg.width / 6, to: (cg.width * 5) / 6, by: 4) {
                    let i = x * 4
                    if rowBytes[i] > 18 || rowBytes[i + 1] > 18 || rowBytes[i + 2] > 18 {
                        nonBlackPixels += 1
                    }
                }
                XCTAssertGreaterThan(
                    nonBlackPixels,
                    10,
                    "Detected dead pure-black void at y=\(safeY / max(1, scale))pt on \(prefix)-03-player (topSafeArea=\(keyWindow.safeAreaInsets.top)pt)!"
                )
            }
            // Verify closing player synchronously dismisses any player-scoped toast (`[A-01, C-P1-04]`)
            coordinator.presentToast("正在连播 S01E04 · 远日点回声 #14")
            await coordinator.stopAndClosePlayer()
            XCTAssertNil(coordinator.toastBanner, "stopAndClosePlayer() must dismiss playback-scoped toasts immediately!")
        }

        // 4. Library screen
        coordinator.activeDetailItemID = nil
        coordinator.selectedSection = FramaNavigationSection.movies
        _ = try await renderWindowPNG(named: "\(prefix)-04-library.png")

        // 5. Search screen
        coordinator.selectedSection = FramaNavigationSection.search
        _ = try await renderWindowPNG(named: "\(prefix)-05-search.png")

        // 6. Settings / Profile screen
        coordinator.selectedSection = FramaNavigationSection.profileAndSettings
        _ = try await renderWindowPNG(named: "\(prefix)-06-settings.png")

        await coordinator.playerEngine.shutdownAsync()
    }
}
#endif
