#if canImport(XCTest)
import Foundation
import FramaCoreKit
import XCTest
@testable import FramaSharedUI

final class FramaSharedUITests: XCTestCase {
    @MainActor
    func testKidsModeFourLayerIsolationAndPlaybackSanitation() async throws {
        let tempDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("frama-sharedui-test-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: tempDir) }

        let tempCoreDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("frama-sharedui-core-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: tempCoreDir) }
        let isolatedCore = try FramaCoreClient(
            dataDirectory: tempCoreDir,
            keyProvider: InMemoryMasterKeyProvider(),
            secretVault: InMemoryServerSecretVault()
        )
        let pinVault = InMemoryParentalPinVault()
        let isolatedPrefs = UserDefaults(suiteName: "io.github.luissuarez.frama.xctest1.\(UUID().uuidString)") ?? .standard
        let coordinator = FramaAppCoordinator(
            coreClient: isolatedCore,
            parentalPinVault: pinVault,
            headlessPlayer: true,
            offlineDirectory: tempDir,
            preferencesStore: isolatedPrefs,
            enableShowcaseForTesting: true
        )

        // Personal space sees adult + kids items
        XCTAssertFalse(coordinator.isKidsModeActive)
        XCTAssertTrue(coordinator.visibleItems.contains(where: { $0.id == "item-desert-eclipse" }))

        let adultItem = try XCTUnwrap(coordinator.visibleItems.first(where: { !$0.isKidsFriendly }))
        coordinator.downloadToOfflineCache(item: adultItem)
        XCTAssertEqual(coordinator.visibleDownloads.count, 1)

        await coordinator.startPlayback(item: adultItem)
        XCTAssertTrue(coordinator.isPresentingPlayer)

        // Entering Kids Mode without a configured PIN prompts initial setup (zero "0000" default!)
        await coordinator.requestEnterKidsMode()
        XCTAssertFalse(coordinator.isKidsModeActive)
        XCTAssertTrue(coordinator.isPresentingInitialParentalPinSetup)

        // Configure PIN without entering Kids Mode -> stays in Personal Space!
        let pinOnlyOK = await coordinator.configureInitialParentalPin("2580", enterKidsMode: false)
        XCTAssertTrue(pinOnlyOK)
        XCTAssertTrue(coordinator.hasConfiguredParentalPin)
        XCTAssertFalse(coordinator.isKidsModeActive)

        // Enter Kids Mode -> 4-layer isolation immediately kicks in & persists across reboot
        await coordinator.requestEnterKidsMode()
        XCTAssertTrue(coordinator.isKidsModeActive)
        XCTAssertTrue(pinVault.isKidsModeLocked())
        XCTAssertFalse(coordinator.isPresentingPlayer, "Adult playback must be stopped immediately upon entering Kids Mode")
        XCTAssertTrue(coordinator.visibleItems.allSatisfy(\.isKidsFriendly))
        XCTAssertEqual(coordinator.visibleDownloads.count, 0, "Personal Space downloads must be invisible in Kids Mode")

        // Simulate App Restart with the same SQLite DB & ParentalPinVault -> Kids Mode MUST stay locked!
        let rebootedCoordinator = FramaAppCoordinator(
            coreClient: isolatedCore,
            parentalPinVault: pinVault,
            headlessPlayer: true,
            offlineDirectory: tempDir,
            preferencesStore: isolatedPrefs,
            enableShowcaseForTesting: true
        )
        XCTAssertTrue(rebootedCoordinator.isKidsModeActive)
        await rebootedCoordinator.bootstrap()
        XCTAssertTrue(rebootedCoordinator.isKidsModeActive, "Rebooting app MUST NOT escape Kids Mode!")
        await rebootedCoordinator.switchActiveProfile(to: "default")
        XCTAssertTrue(rebootedCoordinator.isKidsModeActive, "Direct switchActiveProfile without parentalVerified MUST be blocked!")

        coordinator.searchQuery = "赤沙"
        XCTAssertTrue(coordinator.computedSearchResults.isEmpty, "Adult items must never leak through search in Kids Mode")

        // Unauthenticated exit & "0000" default PIN MUST fail!
        await coordinator.toggleKidsMode()
        XCTAssertTrue(coordinator.isKidsModeActive)
        let zeroAccepted = await coordinator.verifyKidsExitPinAndLeave("0000")
        XCTAssertFalse(zeroAccepted)
        XCTAssertTrue(coordinator.isKidsModeActive)

        let validAccepted = await coordinator.verifyKidsExitPinAndLeave("2580")
        XCTAssertTrue(validAccepted)
        XCTAssertFalse(coordinator.isKidsModeActive)
    }

    @MainActor
    func testKeyboardShortcutInputFocusGuardAndWatchedProgressUndo() throws {
        let tempCoreDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("frama-sharedui-core2-\(UUID().uuidString)", isDirectory: true)
        defer { try? FileManager.default.removeItem(at: tempCoreDir) }
        let isolatedCore = try FramaCoreClient(
            dataDirectory: tempCoreDir,
            keyProvider: InMemoryMasterKeyProvider(),
            secretVault: InMemoryServerSecretVault()
        )
        let coordinator = FramaAppCoordinator(
            coreClient: isolatedCore,
            parentalPinVault: InMemoryParentalPinVault(),
            headlessPlayer: true,
            preferencesStore: UserDefaults(suiteName: "io.github.luissuarez.frama.xctest2.\(UUID().uuidString)") ?? .standard,
            enableShowcaseForTesting: true
        )
        coordinator.isPresentingPlayer = true
        coordinator.isTextInputFocused = true
        XCTAssertFalse(coordinator.handleSingleKeyShortcut("space"), "Typing space in search/form must NEVER toggle player")

        coordinator.isTextInputFocused = false
        XCTAssertTrue(coordinator.handleSingleKeyShortcut("h"))
        XCTAssertTrue(coordinator.isPlayerPureCleanMode)
        XCTAssertTrue(coordinator.handleSingleKeyShortcut("z"))
        XCTAssertTrue(coordinator.handleSingleKeyShortcut("x"))
        XCTAssertTrue(coordinator.handleSingleKeyShortcut("]"))
        XCTAssertTrue(coordinator.handleSingleKeyShortcut("0"))
        XCTAssertEqual(coordinator.playerEngine.playbackSpeed, 1.0)

        // Strict live-server unrated Fail-Closed check
        XCTAssertFalse(
            FramaAppCoordinator.inferKidsFriendly(
                contentRating: nil,
                genres: ["科幻", "动作"],
                title: "未分级科幻片",
                isLiveServerItem: true
            )
        )
        XCTAssertFalse(
            FramaAppCoordinator.inferKidsFriendly(
                contentRating: "R",
                genres: ["家庭"],
                title: "R级影片",
                isLiveServerItem: true
            )
        )
        XCTAssertFalse(
            FramaAppCoordinator.inferKidsFriendly(
                contentRating: "US-R",
                genres: ["Family", "Kids"],
                title: "国际成人分级陷阱",
                isLiveServerItem: true
            )
        )
        XCTAssertFalse(
            FramaAppCoordinator.inferKidsFriendly(
                contentRating: "GB-18",
                genres: ["家庭"],
                title: "英国18禁分级",
                isLiveServerItem: true
            )
        )
        XCTAssertTrue(
            FramaAppCoordinator.inferKidsFriendly(
                contentRating: "G",
                genres: ["纪录"],
                title: "合家欢纪录片",
                isLiveServerItem: true
            )
        )

        // Toggle watched and Undo restores exact 2640s resume progress
        coordinator.toggleWatched(itemID: "item-desert-eclipse")
        XCTAssertEqual(coordinator.allItems.first(where: { $0.id == "item-desert-eclipse" })?.isWatched, true)
        coordinator.triggerToastUndoAction()
        XCTAssertEqual(coordinator.allItems.first(where: { $0.id == "item-desert-eclipse" })?.isWatched, false)
        XCTAssertEqual(coordinator.allItems.first(where: { $0.id == "item-desert-eclipse" })?.resumePositionSec, 2640)
    }

    func testSharedResourceBundleResolvesSandboxedContentsResourcesLayout() throws {
        // 1. Live resolved bundle must find bundled artwork and showcase HDR10 probe without calling SwiftPM Bundle.module
        XCTAssertNotNil(
            FramaSharedResources.bundle.url(forResource: "poster-desert", withExtension: "jpg"),
            "FramaSharedResources.bundle must resolve bundled poster artwork"
        )
        XCTAssertNotNil(
            FramaSharedResources.bundle.url(forResource: "showcase-hdr10-probe", withExtension: "mkv"),
            "FramaSharedResources.bundle must resolve bundled HDR10 probe asset"
        )

        // 2. Simulate a sandboxed macOS .app where FramaApple_FramaSharedUI.bundle lives strictly in Contents/Resources/
        let tmpAppRoot = FileManager.default.temporaryDirectory
            .appendingPathComponent("FramaSandboxBundleTest-\(UUID().uuidString).app", isDirectory: true)
        let contentsResDir = tmpAppRoot.appendingPathComponent("Contents/Resources", isDirectory: true)
        let mockResourceBundle = contentsResDir.appendingPathComponent(FramaSharedResources.bundleName, isDirectory: true)
        try FileManager.default.createDirectory(at: mockResourceBundle, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: tmpAppRoot) }
        try Data("ok".utf8).write(to: mockResourceBundle.appendingPathComponent("marker.txt"))

        let resolved = FramaSharedResources.resolveResourceBundle(searchRoots: [contentsResDir, tmpAppRoot])
        XCTAssertNotNil(resolved, "Must resolve resource bundle under Contents/Resources/ when absent at .app root")
        XCTAssertNotNil(resolved?.url(forResource: "marker", withExtension: "txt"))
    }
}
#endif
