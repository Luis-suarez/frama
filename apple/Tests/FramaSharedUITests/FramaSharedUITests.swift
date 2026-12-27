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

    @MainActor
    func testPendingFollowUpModalQueueAndOnlineSubtitleSearchGate() async throws {
        let tempCoreDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("frama-sharedui-core3-\(UUID().uuidString)", isDirectory: true)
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
            preferencesStore: UserDefaults(suiteName: "io.github.luissuarez.frama.xctest3.\(UUID().uuidString)") ?? .standard,
            enableShowcaseForTesting: true
        )

        // 1. Offline / showcase local playback must NOT expose fake online subtitle search or fabricate entries
        let firstItem = try XCTUnwrap(coordinator.allItems.first)
        await coordinator.startPlayback(item: firstItem)
        XCTAssertFalse(coordinator.supportsOnlineSubtitleSearch, "Showcase/offline media must not claim online subtitle search")
        await coordinator.searchOnlineSubtitles()
        XCTAssertTrue(coordinator.remoteSubtitleCandidates.isEmpty, "Must never fabricate mock subtitle candidates")

        // 2. Chained modal handoff via onDismiss queue (zero 220ms magic sleep)
        coordinator.isPresentingRouteProbe = true
        coordinator.openReauthenticationSheet(for: "srv-emby-home")
        XCTAssertFalse(coordinator.isPresentingRouteProbe)
        XCTAssertFalse(coordinator.isPresentingAddServer, "Must wait until current sheet finishes dismissing before presenting follow-up")
        coordinator.flushPendingFollowUpModalIfNeeded()
        XCTAssertTrue(coordinator.isPresentingAddServer, "onDismiss flush must deterministically present queued AddServer sheet")

        coordinator.isPresentingAddServer = false
        coordinator.isPresentingTvPushWizard = true
        coordinator.requestTvQRScannerAfterCurrentSheetDismisses()
        XCTAssertFalse(coordinator.isPresentingTvPushWizard)
        XCTAssertFalse(coordinator.isPresentingTvQRScanner)
        coordinator.flushPendingFollowUpModalIfNeeded()
        XCTAssertTrue(coordinator.isPresentingTvQRScanner, "onDismiss flush must deterministically present queued QR scanner")

        // 3. Reverse QR scan -> TvPushWizard handoff via onDismiss (`[CD-P1-01]`)
        coordinator.requestTvPushWizardAfterQRScan(scannedPairURL: "http://192.168.1.88:18920/pair/abc")
        XCTAssertFalse(coordinator.isPresentingTvQRScanner)
        XCTAssertFalse(coordinator.isPresentingTvPushWizard, "Must wait for QR scanner dismissal before presenting TvPushWizard")
        coordinator.flushPendingFollowUpModalIfNeeded()
        XCTAssertTrue(coordinator.isPresentingTvPushWizard)
        XCTAssertEqual(coordinator.pendingScannedTvPairURL, "http://192.168.1.88:18920/pair/abc")

        // 4. Command palette -> sibling sheet handoff via onDismiss (`[CD-P1-01]`)
        coordinator.isPresentingTvPushWizard = false
        coordinator.isPresentingCommandPalette = true
        coordinator.requestFollowUpModalAfterClosingCommandPalette(.addServer)
        XCTAssertFalse(coordinator.isPresentingCommandPalette)
        XCTAssertFalse(coordinator.isPresentingAddServer)
        coordinator.flushPendingFollowUpModalIfNeeded()
        XCTAssertTrue(coordinator.isPresentingAddServer)
        coordinator.isPresentingAddServer = false

        // 4b. AddServer -> `.frama` encrypted backup handoff via onDismiss (`[A7-P2-2]`)
        coordinator.isPresentingAddServer = true
        coordinator.requestBackupImportAfterClosingAddServer()
        XCTAssertFalse(coordinator.isPresentingAddServer)
        XCTAssertTrue(coordinator.tvPushWizardPrefersBackupSection)
        coordinator.flushPendingFollowUpModalIfNeeded()
        XCTAssertTrue(coordinator.isPresentingTvPushWizard)
        coordinator.isPresentingTvPushWizard = false

        // 5. Entering Kids Mode while on Settings redirects to Home & clears pendingFollowUpModal (`[A-P1-06, C7-P2-03]`)
        XCTAssertTrue(coordinator.parentalPinVault.configureInitialPin("2580"))
        coordinator.pendingFollowUpModal = .addServer
        coordinator.selectedSection = .profileAndSettings
        await coordinator.requestEnterKidsMode()
        XCTAssertTrue(coordinator.isKidsModeActive)
        XCTAssertEqual(coordinator.selectedSection, .home, "Entering Kids Mode from Settings must redirect to Home")
        XCTAssertNil(coordinator.pendingFollowUpModal, "Entering Kids Mode must clear any stale queued modal")
    }

    @MainActor
    func testClearProfileCachePreservesConcurrentNewTaskSubtitles() async throws {
        let sandboxDir = FileManager.default.temporaryDirectory
            .appendingPathComponent("frama-offline-sub-guard-\(UUID().uuidString)", isDirectory: true)
        try FileManager.default.createDirectory(at: sandboxDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: sandboxDir) }

        let defaults = UserDefaults(suiteName: "io.github.luissuarez.frama.offlinesub.\(UUID().uuidString)") ?? .standard
        let profileDir = sandboxDir.appendingPathComponent("default", isDirectory: true)
        try FileManager.default.createDirectory(at: profileDir, withIntermediateDirectories: true)

        // Pre-populate an active entry whose sidecar subtitle file follows the `<stem>_sub1_chi.srt` naming pattern
        // while still downloading, plus an orphaned leftover file that MUST be swept.
        let orphanFile = profileDir.appendingPathComponent("old_orphan_sub1_chi.srt")
        let protectedSub = profileDir.appendingPathComponent("srv_itemB_ep_src_sub1_chi.srt")
        try Data("orphan".utf8).write(to: orphanFile)
        try Data("protected".utf8).write(to: protectedSub)

        let entryB = OfflineDownloadEntry(
            id: "default::srv::itemB::ep::src",
            profileId: "default",
            serverId: "srv",
            itemId: "itemB",
            episodeId: "ep",
            title: "Concurrent New Movie",
            subtitle: "4K HDR",
            isKidsFriendly: false,
            posterArtwork: nil,
            qualityBadge: "4K HDR",
            state: .downloading,
            progress: 0.1,
            downloadedBytes: 1024,
            totalBytes: 10240,
            localFileName: "srv_itemB_ep_src.mkv",
            mediaSourceId: "src",
            localSubtitleFiles: [],
            localSubtitleMetadata: []
        )
        let encoder = JSONEncoder()
        try encoder.encode([entryB]).write(to: sandboxDir.appendingPathComponent("manifest_v2.json"))

        // Re-hydrate manager and verify clearing another profile NEVER touches `default` sidecar subtitles
        let reloaded = OfflineDownloadManager(baseDirectory: sandboxDir, preferencesStore: defaults)
        XCTAssertEqual(reloaded.allEntries.count, 1, "OfflineDownloadManager must hydrate entryB from manifest_v2.json")
        reloaded.clearProfileCache(profileId: "other-profile")
        XCTAssertTrue(FileManager.default.fileExists(atPath: protectedSub.path))
        XCTAssertTrue(FileManager.default.fileExists(atPath: orphanFile.path))
        // Clearing `default` with no in-flight tasks removes all files cleanly
        reloaded.clearProfileCache(profileId: "default")
        XCTAssertFalse(FileManager.default.fileExists(atPath: orphanFile.path))
        XCTAssertFalse(FileManager.default.fileExists(atPath: protectedSub.path))
    }

    @MainActor
    func testDocumentsInboxSanitizerMarksBackupExclusionAndCleansStaleCopies() throws {
        let fakeDocs = FileManager.default.temporaryDirectory.appendingPathComponent("frama-docs-\(UUID().uuidString)", isDirectory: true)
        let inboxDir = fakeDocs.appendingPathComponent("Inbox", isDirectory: true)
        try FileManager.default.createDirectory(at: inboxDir, withIntermediateDirectories: true)
        defer { try? FileManager.default.removeItem(at: fakeDocs) }

        let staleVideo = inboxDir.appendingPathComponent("stale-movie.mkv")
        let freshBackup = inboxDir.appendingPathComponent("fresh-airdrop.frama")
        let activeVideo = inboxDir.appendingPathComponent("active-movie.mkv")
        try Data("stale".utf8).write(to: staleVideo)
        try Data("fresh".utf8).write(to: freshBackup)
        try Data("active".utf8).write(to: activeVideo)

        // Backdate `staleVideo` past the 120s cold-start grace window (`[R13-CD-P1-2]`) while keeping `freshBackup` brand-new
        let oldDate = Date().addingTimeInterval(-300)
        try FileManager.default.setAttributes([.modificationDate: oldDate], ofItemAtPath: staleVideo.path)
        try FileManager.default.setAttributes([.modificationDate: oldDate], ofItemAtPath: activeVideo.path)

        FramaAppCoordinator.sanitizeDocumentsInboxIfNeeded(
            inDocumentsDirectory: fakeDocs,
            excludingActiveURL: activeVideo,
            minAgeSeconds: 120
        )

        let rv = try inboxDir.resourceValues(forKeys: [.isExcludedFromBackupKey])
        XCTAssertEqual(rv.isExcludedFromBackup, true, "Documents/Inbox must be excluded from iCloud backup (`[C8-P1-3]`)")
        XCTAssertFalse(FileManager.default.fileExists(atPath: staleVideo.path), "Stale Inbox media copy (>120s) must be swept")
        XCTAssertTrue(FileManager.default.fileExists(atPath: freshBackup.path), "Fresh cold-start AirDrop/WeChat Inbox file (<120s) MUST NOT be deleted before .onOpenURL (`[R13-CD-P1-2]`)")
        XCTAssertTrue(FileManager.default.fileExists(atPath: activeVideo.path), "Actively playing Inbox file must be preserved even if older than 120s")

        FramaAppCoordinator.removeTemporaryInboxCopyIfApplicable(activeVideo, inDocumentsDirectory: fakeDocs)
        XCTAssertFalse(FileManager.default.fileExists(atPath: activeVideo.path), "Single-file Inbox copy must be removed upon release")
    }

    @MainActor
    func testDynamicLibraryGenresReflectRealCatalogMetadata() {
        let suiteName = "io.github.luissuarez.frama.genres.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName) ?? .standard
        defer { UserDefaults.standard.removePersistentDomain(forName: suiteName) }
        let coord = FramaAppCoordinator(
            coreClient: nil,
            parentalPinVault: InMemoryParentalPinVault(),
            headlessPlayer: true,
            preferencesStore: defaults,
            enableShowcaseForTesting: false
        )
        let enMovie = CinemaCatalogItem(
            id: "en-1",
            serverId: "srv-en",
            kind: .movie,
            title: "Blade Runner 2049",
            overview: "Neo-noir sci-fi",
            year: 2017,
            communityRating: 8.5,
            contentRating: "R",
            isKidsFriendly: false,
            genres: ["Sci-Fi", "Thriller", "Neo-Noir"],
            durationSec: 9800,
            posterArtwork: nil,
            backdropArtwork: nil,
            hdrBadge: "4K HDR",
            sources: []
        )
        let genres = coord.dynamicLibraryGenres(for: .movies, itemsOverride: [enMovie])
        XCTAssertTrue(genres.contains("Sci-Fi"), "Dynamic genres must surface real English/Traditional/Custom NAS tags (`[A8-P1-01]`)")
        XCTAssertTrue(genres.contains("Thriller"))
        XCTAssertFalse(genres.contains("纪录"), "Must not return unrelated hardcoded demo Chinese genres when catalog has real metadata")
    }

    @MainActor
    func testMinimizedAdultPiPIsTerminatedWhenEnteringKidsModeAndRestoresGuarded() async throws {
        // Regression test locking `[C9-P1-01]`: entering Kids Mode while an adult title is minimized in
        // Picture-in-Picture (`isPresentingPlayer == false`, `isMinimizedForActivePiP == true`) MUST
        // immediately halt playback, clear `nowPlayingItem`, and block `restorePlayerFromPictureInPicture()`.
        let suiteName = "io.github.luissuarez.frama.pipkids.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName) ?? .standard
        defer { UserDefaults.standard.removePersistentDomain(forName: suiteName) }

        let coord = FramaAppCoordinator(
            coreClient: nil,
            parentalPinVault: InMemoryParentalPinVault(),
            headlessPlayer: true,
            preferencesStore: defaults,
            enableShowcaseForTesting: true
        )
        XCTAssertTrue(coord.parentalPinVault.configureInitialPin("2580"))

        let adultItem = try XCTUnwrap(coord.allItems.first(where: { !$0.isKidsFriendly }))
        await coord.startPlayback(item: adultItem)
        XCTAssertTrue(coord.isPresentingPlayer)
        XCTAssertEqual(coord.nowPlayingItem?.id, adultItem.id)

        // Simulate user minimizing player UI while system PiP remains active
        coord.isPresentingPlayer = false
        coord.isMinimizedForActivePiP = true
        XCTAssertTrue(coord.hasActivePlaybackSession, "Minimized active PiP must still count as active playback session")

        // Enter Kids Mode -> MUST stop adult playback and tear down PiP session completely!
        await coord.requestEnterKidsMode()
        XCTAssertTrue(coord.isKidsModeActive)
        XCTAssertFalse(coord.isPresentingPlayer)
        XCTAssertFalse(coord.isMinimizedForActivePiP, "Entering Kids Mode must clear minimized PiP flag")
        XCTAssertNil(coord.nowPlayingItem, "Entering Kids Mode must clear adult nowPlayingItem")
        XCTAssertFalse(coord.hasActivePlaybackSession)

        // Even if a stale PiP delegate callback fires restorePlayerFromPictureInPicture() or adult playback is attempted
        // in Kids Mode, the Kids Mode gate MUST block it and never re-open the player!
        coord.isMinimizedForActivePiP = true
        coord.restorePlayerFromPictureInPicture()
        XCTAssertFalse(coord.isPresentingPlayer, "Kids Mode guard must block restoring cleared/adult PiP into full player")
        XCTAssertFalse(coord.isMinimizedForActivePiP)

        await coord.startPlayback(item: adultItem)
        XCTAssertFalse(coord.isPresentingPlayer, "Adult item playback must stay blocked while Kids Mode is active")
        XCTAssertNil(coord.nowPlayingItem)
    }

    @MainActor
    func testAudioOnlyBackgroundMinimizePreservesPlaybackAndSliderFocusPreservesSpaceShortcut() async throws {
        let suiteName = "io.github.luissuarez.frama.audiofocus.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName) ?? .standard
        defer { UserDefaults.standard.removePersistentDomain(forName: suiteName) }

        let coord = FramaAppCoordinator(
            coreClient: nil,
            parentalPinVault: InMemoryParentalPinVault(),
            headlessPlayer: true,
            preferencesStore: defaults,
            enableShowcaseForTesting: true
        )
        let item = try XCTUnwrap(coord.allItems.first)
        await coord.startPlayback(item: item)
        XCTAssertTrue(coord.isPresentingPlayer)

        // 1. Slider focus (`[B-P1-03]`): marks slider-only focus without blocking Space/Up/Down playback shortcuts!
        let sliderTok = UUID()
        coord.setSliderControlFocus(true, token: sliderTok)
        XCTAssertTrue(coord.isSliderControlFocused)
        XCTAssertFalse(coord.isNonSliderInteractiveControlFocused, "Slider focus must NOT mark non-slider focus that swallows Space/Volume")
        coord.clearAllInteractiveControlFocus()
        XCTAssertFalse(coord.isInteractiveControlFocused)
        XCTAssertFalse(coord.isSliderControlFocused, "clearAllInteractiveControlFocus must also purge slider focus tokens (`[R11-B-P2-4]`)")

        // 2. Audio-only background drama minimize (`[UX-10]`): back button keeps audio playing in floating bar!
        coord.setAudioOnlyBackgroundDramaMode(true)
        coord.minimizeOrClosePlayer()
        XCTAssertFalse(coord.isPresentingPlayer)
        XCTAssertTrue(coord.isMinimizedForActivePiP, "Audio-only background mode must minimize into resume bar instead of killing playback")
        XCTAssertTrue(coord.hasActivePlaybackSession)
        XCTAssertEqual(coord.nowPlayingItem?.id, item.id)

        // Restore restores full player cleanly
        coord.restorePlayerFromPictureInPicture()
        XCTAssertTrue(coord.isPresentingPlayer)
        XCTAssertFalse(coord.isMinimizedForActivePiP)

        // 3. Local file picker gates single-key playback shortcuts (`[R11-CD-P2-02]`)
        coord.isLocalFilePickerPresented = true
        XCTAssertTrue(coord.hasAnyModalPresented)
        XCTAssertFalse(coord.handleSingleKeyShortcut("space"), "Single-key Space must be blocked while local file picker sheet is open")
        coord.isLocalFilePickerPresented = false

        await coord.stopAndClosePlayer()

        // 4. Native Person Filmography sheet preserves active detail screen & navigation section (`[R11-A-P1-05]`)
        coord.selectedSection = .series
        coord.openDetail(for: item)
        XCTAssertEqual(coord.activeDetailItemID, item.id)
        let castMember = try XCTUnwrap(item.cast.first)
        coord.openPersonFilmography(castMember)
        XCTAssertEqual(coord.activePersonFilmographyMember?.id, castMember.id)
        XCTAssertEqual(coord.activeDetailItemID, item.id, "Opening Person Filmography sheet must NEVER destroy the underlying detail screen")
        XCTAssertEqual(coord.selectedSection, .series, "Opening Person Filmography sheet must NEVER forcibly switch tabs")
        XCTAssertFalse(coord.personFilmographyItems(for: castMember).isEmpty)
        coord.dismissPersonFilmography()
        XCTAssertNil(coord.activePersonFilmographyMember)
        XCTAssertEqual(coord.activeDetailItemID, item.id)
    }

    @MainActor
    func testRound12DetailNavigationStackCompactMiniToggleAndHeroDedup() async throws {
        let suiteName = "io.github.luissuarez.frama.r12.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName) ?? .standard
        defer { UserDefaults.standard.removePersistentDomain(forName: suiteName) }

        let coord = FramaAppCoordinator(
            coreClient: nil,
            parentalPinVault: InMemoryParentalPinVault(),
            headlessPlayer: true,
            preferencesStore: defaults,
            enableShowcaseForTesting: true
        )

        // 1. Multi-level detail navigation stack (`[A12-P2-01]`): A -> B -> pop -> A -> pop -> nil
        let items = coord.allItems
        XCTAssertGreaterThanOrEqual(items.count, 2)
        let firstItem = items[0]
        let secondItem = items[1]
        coord.openDetail(for: firstItem)
        XCTAssertEqual(coord.activeDetailItemID, firstItem.id)
        coord.openDetail(for: secondItem)
        XCTAssertEqual(coord.activeDetailItemID, secondItem.id)
        coord.popDetailNavigation()
        XCTAssertEqual(coord.activeDetailItemID, firstItem.id, "Popping detail stack must return to previous item A")
        coord.popDetailNavigation()
        XCTAssertNil(coord.activeDetailItemID, "Popping last item must return to library root")

        // 2. Manual compact macOS window toggleMiniPlayerMode restores standard window (`[B12-P1-04]`)
        await coord.startPlayback(item: firstItem)
        XCTAssertTrue(coord.isPresentingPlayer)
        let restoreBefore = coord.macWindowRestoreStandardCounter
        coord.isMiniPlayerModeEnabled = false
        coord.isCompactMacPlayerWindow = true
        coord.toggleMiniPlayerMode()
        XCTAssertFalse(coord.isMiniPlayerModeEnabled)
        XCTAssertEqual(coord.macWindowRestoreStandardCounter, restoreBefore + 1, "toggleMiniPlayerMode in manual compact window must restore standard window")
        await coord.stopAndClosePlayer()

        // 3. Hero first card avoids duplicating Continue Watching first card when pool > 1 (`[A12-P3-01]`)
        if coord.heroItems.count > 1, let cwFirst = coord.continueWatchingItems.first {
            XCTAssertNotEqual(coord.heroItems.first?.id, cwFirst.id, "Hero first slide should not duplicate Continue Watching first card when alternatives exist")
        }
    }

    @MainActor
    func testRound13AudioOnlyResumeBarAndUnpinMiniWindowSemantics() async throws {
        let suiteName = "io.github.luissuarez.frama.r13.\(UUID().uuidString)"
        let defaults = UserDefaults(suiteName: suiteName) ?? .standard
        defer { UserDefaults.standard.removePersistentDomain(forName: suiteName) }

        let coord = FramaAppCoordinator(
            coreClient: nil,
            parentalPinVault: InMemoryParentalPinVault(),
            headlessPlayer: true,
            preferencesStore: defaults,
            enableShowcaseForTesting: true
        )
        let item = try XCTUnwrap(coord.allItems.first)
        await coord.startPlayback(item: item)

        // 1. Entering mini mode enables Float-on-Top; explicitly unpinning MUST set `isFloatOnTopEnabled == false`
        //    while remaining in mini mode (`[R13-B-P1-01]`)
        coord.toggleMiniPlayerMode()
        XCTAssertTrue(coord.isMiniPlayerModeEnabled)
        XCTAssertTrue(coord.isFloatOnTopEnabled)
        coord.toggleFloatOnTopWithHUD()
        XCTAssertFalse(coord.isFloatOnTopEnabled, "Unpinning inside mini float must drop isFloatOnTopEnabled so NSWindow.level becomes .normal")
        XCTAssertTrue(coord.isMiniPlayerModeEnabled)

        // 2. Enabling Audio-Only Background Drama mode + minimizing satisfies cross-platform resume bar condition (`[R13-A-P1-01]`)
        coord.setAudioOnlyBackgroundDramaMode(true)
        coord.minimizeOrClosePlayer()
        XCTAssertFalse(coord.isPresentingPlayer)
        XCTAssertTrue(coord.isMinimizedForActivePiP)
        XCTAssertTrue(coord.playerEngine.isAudioOnlyBackground)
        XCTAssertTrue(
            coord.isMinimizedForActivePiP && (coord.pipController.isActive || coord.playerEngine.isAudioOnlyBackground) && !coord.isPresentingPlayer,
            "Cross-platform iPhone/iPad/macOS floating resume bar predicate must be true for background audio drama"
        )
        await coord.stopAndClosePlayer()
    }
}
#endif
