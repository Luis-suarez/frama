import Foundation
import FramaCoreKit
import FramaPlayerKit
import LocalAuthentication
import SwiftUI
#if os(macOS)
import AppKit
#endif

/// Production `@MainActor` coordinator uniting macOS, iOS, and iPadOS native shells.
@MainActor
public final class FramaAppCoordinator: ObservableObject {
    // MARK: - Core Services

    public private(set) var coreClient: FramaCoreClient?
    public let parentalPinVault: ParentalPinVaultProviding
    public let preferencesStore: UserDefaults
    public let playerEngine: MpvMetalPlayerEngine
    public let pipController: NativePictureInPictureController
    public let nowPlaying: SystemNowPlayingController
    public let bonjourDiscovery: BonjourServerDiscovery
    public let offlineManager: OfflineDownloadManager
    private let playbackEventQueue = PlaybackEventSerialQueue()
    private var isHydratingPreferences = true

    // MARK: - Navigation & Modal State

    @Published public var selectedSection: FramaNavigationSection = .home {
        didSet {
            if [.movies, .series, .favorites].contains(selectedSection) {
                lastLibrarySubSection = selectedSection
            }
            if oldValue != selectedSection && selectedSection != .movies && selectedPersonFilter != nil {
                selectedPersonFilter = nil
                livePersonCatalogItems = nil
            }
        }
    }
    @Published public var lastLibrarySubSection: FramaNavigationSection = .movies
    @Published public var isMacSidebarExpanded: Bool = true
    /// Multi-level detail navigation stack (`[R12-A-P2-01]`): opening Movie B from Cast Filmography pushes onto stack
    /// so tapping Back pops cleanly back to Series A instead of dropping straight to the root tab!
    @Published public private(set) var detailNavigationStack: [String] = []
    @Published public var activeDetailItemID: String? {
        didSet {
            if activeDetailItemID == nil {
                detailNavigationStack.removeAll()
            } else if let id = activeDetailItemID, detailNavigationStack.last != id {
                detailNavigationStack.append(id)
                if detailNavigationStack.count > 12 {
                    detailNavigationStack.removeFirst(detailNavigationStack.count - 12)
                }
            }
        }
    }

    public func popDetailNavigation() {
        if detailNavigationStack.count > 1 {
            detailNavigationStack.removeLast()
            activeDetailItemID = detailNavigationStack.last
        } else {
            detailNavigationStack.removeAll()
            activeDetailItemID = nil
        }
    }
    @Published public var isLoadingDetail: Bool = false
    @Published public private(set) var loadingSeasonNumber: Int?
    @Published public private(set) var seasonLoadErrorBySeason: [Int: String] = [:]
    @Published public var selectedDetailSeason: Int = 1
    @Published public var selectedDetailSourceID: String?
    @Published public var selectedPersonFilter: CinemaCastMember?
    @Published public private(set) var livePersonCatalogItems: [CinemaCatalogItem]?
    @Published public private(set) var isLoadingPersonFilmography: Bool = false

    @Published public var isPresentingAddServer = false
    @Published public var isPresentingRouteProbe = false
    @Published public var isPresentingTvPushWizard = false
    @Published public var isPresentingTvQRScanner = false
    @Published public var isPresentingCommandPalette = false
    @Published public var isPresentingPreferences = false
    @Published public var isPresentingKidsExitPinPrompt = false
    @Published public var isPresentingInitialParentalPinSetup = false
    @Published public var parentalPinSetupEntersKidsMode = true
    @Published public var isPresentingChangeParentalPinSheet = false
    @Published public var isPresentingCellularOriginalAlert = false
    @Published public private(set) var cellularAlertAllowsPowerSaving1080p = true
    @Published public var searchFocusRequestCounter: UInt64 = 0
    @Published public var pendingFocusSearchField: Bool = false

    public func requestFocusSearchField() {
        guard !isPresentingPlayer, !hasAnyModalPresented else { return }
        activeDetailItemID = nil
        selectedSection = .search
        pendingFocusSearchField = true
        searchFocusRequestCounter &+= 1
    }

    /// True while a focusable SwiftUI interactive control (e.g. `ObsidianSettingsSlider` in Inspector)
    /// Scoped Interactive Control Focus Token Bag (`[B-P1-04, B7-P1-03]`):
    /// tracks when ANY SwiftUI Slider/Button/Toggle/Menu in the player owns macOS keyboard focus
    /// so `Space`, arrow keys, and `Tab` NEVER hijack focused controls!
    @Published public private(set) var activeInteractiveControlFocusTokens: Set<UUID> = []
    private static let legacyInteractiveControlFocusToken = UUID()
    public var isInteractiveControlFocused: Bool {
        get { !activeInteractiveControlFocusTokens.isEmpty }
        set { setInteractiveControlFocus(newValue, token: Self.legacyInteractiveControlFocusToken) }
    }
    public func setInteractiveControlFocus(_ focused: Bool, token: UUID) {
        if focused {
            activeInteractiveControlFocusTokens.insert(token)
        } else {
            activeInteractiveControlFocusTokens.remove(token)
        }
    }

    public func clearAllInteractiveControlFocus() {
        activeInteractiveControlFocusTokens.removeAll()
        activeSliderFocusTokens.removeAll()
    }

    /// Distinguishes slider-only focus (arrow Left/Right adjust value while `Space`/`↑`/`↓` still control playback `[B-P1-03]`)
    @Published public private(set) var activeSliderFocusTokens: Set<UUID> = []
    public var isSliderControlFocused: Bool { !activeSliderFocusTokens.isEmpty }
    public var isNonSliderInteractiveControlFocused: Bool {
        !activeInteractiveControlFocusTokens.subtracting(activeSliderFocusTokens).isEmpty
    }
    public func setSliderControlFocus(_ focused: Bool, token: UUID) {
        setInteractiveControlFocus(focused, token: token)
        if focused {
            activeSliderFocusTokens.insert(token)
        } else {
            activeSliderFocusTokens.remove(token)
        }
    }

    /// Queued auto-retry flag set when user switches server route while playback failed (`[CD-P3-03]`).
    private var shouldAutoRetryPlaybackAfterRouteSwitch: Bool = false

    /// Scoped Focus Token Bag (`[C9-P1-02]`): eliminates dangling `true` when `CinemaSearchView` unmounts
    /// and prevents Sheet-A delayed `.onDisappear` from clearing newly presented Sheet-B's focus lock!
    @Published public private(set) var activeTextFocusTokens: Set<UUID> = []
    private static let legacyExplicitFocusToken = UUID()
    public var isTextInputFocused: Bool {
        get { !activeTextFocusTokens.isEmpty }
        set { setTextFocus(newValue, token: Self.legacyExplicitFocusToken) }
    }
    public func setTextFocus(_ focused: Bool, token: UUID) {
        if focused {
            activeTextFocusTokens.insert(token)
        } else {
            activeTextFocusTokens.remove(token)
        }
    }
    /// Tracks local system `.fileImporter` dialogs (subtitle picker, `.frama` picker) so iPad/macOS
    /// single-key player shortcuts NEVER steal keystrokes while a file sheet is open (`[R11-CD-P2-02]`).
    @Published public var isLocalFilePickerPresented: Bool = false

    /// Native Cast/Crew Filmography modal sheet that preserves the underlying detail screen & back-stack (`[R11-A-P1-05]`).
    @Published public var activePersonFilmographyMember: CinemaCastMember?

    public var hasAnyModalPresented: Bool {
        isPresentingAddServer
            || isPresentingRouteProbe
            || isPresentingTvPushWizard
            || isPresentingTvQRScanner
            || isPresentingCommandPalette
            || isPresentingPreferences
            || isPresentingKidsExitPinPrompt
            || isPresentingInitialParentalPinSetup
            || isPresentingChangeParentalPinSheet
            || isPresentingCellularOriginalAlert
            || isLocalFilePickerPresented
            || activePersonFilmographyMember != nil
    }
    @Published public var previousSectionBeforeDownloads: FramaNavigationSection = .home

    /// Explicit target server IDs so context-menu actions on non-active servers operate on the clicked server!
    @Published public var routeManagementTargetServerID: String?
    @Published public var tvPushTargetServerID: String?
    /// When `true`, `TvPushAndConfigSyncView` elevates the encrypted `.frama` backup/restore card to the top
    /// (used when opening from empty-state "导入配置备份" or `.frama` file drop `[A-P2-08]`)!
    @Published public var tvPushWizardPrefersBackupSection: Bool = false

    /// Pending servers decoded from `.frama` backup waiting for one-step password / OAuth re-activation
    @Published public var pendingImportedServers: [ImportedServerHint] = []

    /// Pre-filled pairing URL passed from iOS Camera QR Scanner or `.frama` file drop payload
    @Published public var pendingScannedTvPairURL: String = ""
    @Published public var pendingDroppedConfigPayload: String = ""

    // MARK: - Space / Profile State & Salted Keychain Parental Gate (Zero Default "0000")

    @Published public private(set) var profiles: [UserProfile] = []
    @Published public private(set) var activeProfileID: String = "default"
    @Published public private(set) var isKidsModeActive: Bool = false
    @Published public private(set) var isReusingParentServerInKidsMode: Bool = false
    @Published public private(set) var isSwitchingProfile: Bool = false
    @Published public private(set) var hasConfiguredParentalPin: Bool = false

    public var canMutateActiveRemoteServer: Bool {
        !isReusingParentServerInKidsMode
    }

    // MARK: - Server & Catalog State

    /// Strictly `false` in production builds so real users NEVER see fake showcase servers or test items.
    /// Enabled exclusively via `enableShowcaseForTesting: true` inside automated test suites.
    @Published public var includeBuiltinShowcase: Bool = false {
        didSet {
            if !isHydratingPreferences {
                rebuildVisibleServerList()
            }
        }
    }
    @Published public private(set) var liveServerProfiles: [ServerProfile] = []
    @Published public private(set) var liveLibraryViews: [MediaLibraryView] = []
    @Published public private(set) var selectedLibraryViewIDBySection: [FramaNavigationSection: String] = [:]
    public var selectedLibraryViewID: String? {
        get { selectedLibraryViewIDBySection[selectedSection] }
        set { setSelectedLibraryViewID(newValue, for: selectedSection) }
    }
    @Published public private(set) var isLoadingMoreLibraryPage = false
    @Published public private(set) var servers: [CinemaServerDescriptor] = []
    @Published public private(set) var activeServerID: String = ""
    @Published public private(set) var activeAuthContext: ServerAuthContext?
    @Published public private(set) var allItems: [CinemaCatalogItem] = []
    @Published public private(set) var liveLibraryPageItems: [CinemaCatalogItem]?
    @Published public private(set) var liveFavoritePageItems: [CinemaCatalogItem]?
    @Published public var libraryFilter: LibraryQuickFilter = .all {
        didSet {
            if oldValue != libraryFilter, activeServer?.isLiveCoreAccount == true {
                Task { await loadNextLibraryPageIfNeeded(for: selectedSection, reset: true) }
            }
        }
    }
    @Published public var librarySort: LibrarySortOption = .latestAdded {
        didSet {
            if oldValue != librarySort, activeServer?.isLiveCoreAccount == true {
                Task { await loadNextLibraryPageIfNeeded(for: selectedSection, reset: true) }
            }
        }
    }
    @Published public var libraryGenreFilter: String? = nil {
        didSet {
            if oldValue != libraryGenreFilter, activeServer?.isLiveCoreAccount == true {
                Task { await loadNextLibraryPageIfNeeded(for: selectedSection, reset: true) }
            }
        }
    }
    @Published public var libraryDecadeFilter: LibraryYearDecadeFilter = .all {
        didSet {
            if oldValue != libraryDecadeFilter, activeServer?.isLiveCoreAccount == true {
                Task { await loadNextLibraryPageIfNeeded(for: selectedSection, reset: true) }
            }
        }
    }
    @Published public var posterColumnDensity: Double = 1.0 {
        didSet {
            guard !isHydratingPreferences else { return }
            let clamped = min(1.20, max(0.85, posterColumnDensity))
            preferencesStore.set(clamped, forKey: "frama.posterColumnDensity")
        }
    }
    @Published public private(set) var isLoadingCatalog = false
    @Published public private(set) var statusErrorMessage: String?
    /// Set when the active server returns HTTP 401 (`CoreError.AuthFailed`), enabling 1-click in-place re-authentication
    /// while preserving all configured backup routes and playback preferences (`[A11-P1-02, C11-P1-04]`)!
    @Published public private(set) var requiresReauthenticationServerID: String?
    @Published public var reauthenticatingServerID: String?

    // MARK: - Search & Per-Profile History

    @Published public var searchQuery: String = "" {
        didSet {
            searchDebounceTask?.cancel()
            let trimmed = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.isEmpty {
                _ = generationTracker.issue(for: .searchQuery)
                isSearchingRemote = false
                remoteSearchResults = []
            } else if Self.shouldTriggerRemoteSearch(trimmed), activeServer?.isLiveCoreAccount == true {
                _ = generationTracker.issue(for: .searchQuery)
                remoteSearchResults = []
                isSearchingRemote = true
                searchDebounceTask = Task { @MainActor [weak self] in
                    try? await Task.sleep(nanoseconds: 280_000_000)
                    guard !Task.isCancelled, let self else { return }
                    await self.performLiveRemoteSearch(keyword: trimmed)
                }
            } else {
                _ = generationTracker.issue(for: .searchQuery)
                isSearchingRemote = false
                remoteSearchResults = []
            }
        }
    }
    @Published public private(set) var isSearchingRemote: Bool = false
    @Published public private(set) var remoteSearchResults: [CinemaCatalogItem] = []
    @Published public private(set) var commandPaletteRemoteResults: [CinemaCatalogItem] = []
    @Published public var selectedExplorationGenre: String? = nil
    @Published public private(set) var isExploringGenreRemote: Bool = false
    @Published public private(set) var exploredGenreItems: [CinemaCatalogItem] = []
    @Published private var searchHistoryByProfile: [String: [String]] = [:] {
        didSet {
            guard !isHydratingPreferences else { return }
            if let encoded = try? JSONEncoder().encode(searchHistoryByProfile) {
                preferencesStore.set(encoded, forKey: "frama.search.historyByProfile")
            }
        }
    }

    // MARK: - Active Cinema Playback Session State

    @Published public var isPresentingPlayer = false
    @Published public var isMinimizedForActivePiP = false
    /// Authoritative playback lifecycle predicate (`[C9-P1-01]`): true across both full-screen presentation
    /// AND minimized active system PiP so Kids Mode isolation, progress milestones, cellular guard, server switch,
    /// and termination flushing NEVER drop an active PiP session!
    public var hasActivePlaybackSession: Bool {
        isPresentingPlayer || isMinimizedForActivePiP || nowPlayingItem != nil
    }
    @Published public var isExternalAudioRouteActive = false
    @Published public var isMacHeroScrolledPastHeader = false
    @Published public var isPlayerInspectorVisible = false
    @Published public var activePlayerInspectorTab: PlayerInspectorTab = .tracks
    @Published public var isPlayerPureCleanMode = false
    @Published public var isPlayerTouchLocked = false
    private var cachedNowPlayingArtwork: (itemID: String, data: Data)?
    private var nowPlayingArtworkTask: Task<Void, Never>?
    /// Decoupled macOS window states (`[LOCK-FLOAT-VS-MINI-DECOUPLED]`, `[A9-P1-01]`):
    /// `isFloatOnTopEnabled` (`⌘⇧T`) pins current window size on top; `isMiniPlayerModeEnabled` (`⌘⇧M`) shrinks to `480×270` floating mini window.
    @Published public var isFloatOnTopEnabled = false
    @Published public var isMiniPlayerModeEnabled = false
    /// Reflects manually resized macOS compact player windows (`< 660x380`) so `⌘I`, context menu,
    /// `Esc`, and `⌘⇧M` never diverge into ghost-inspector state (`[R12-B-P1-04]`)!
    @Published public var isCompactMacPlayerWindow = false
    @Published public private(set) var macWindowRestoreStandardCounter: UInt64 = 0
    public var suppressNextMiniWindowRestoreAnimation = false
    @Published public private(set) var screenshotFlashCounter: UInt64 = 0
    /// Translucent dark ink box behind subtitles for extreme whiteout snow scenes;
    /// defaults to `false` so standard & mini stages stay airy with crisp dual-shadow legibility (`[B8-P1-02]`).
    @Published public var isSubtitleBackdropBoxEnabled: Bool = false {
        didSet {
            if !isHydratingPreferences {
                preferencesStore.set(isSubtitleBackdropBoxEnabled, forKey: "frama.pref.subtitleBackdropBox")
            }
            playerEngine.setSubtitleBackdropBoxEnabled(isSubtitleBackdropBoxEnabled)
        }
    }
    /// Optional user preference to show only the primary subtitle line on compact 16:9 / 480×270 mini stages;
    /// defaults to `false` so bilingual cues preserve both lines cleanly (`[LOCK-COMPACT-BILINGUAL-SUBTITLE]`, `[A11-P1-08]`)!
    @Published public var compactStageMainSubtitleOnly: Bool = false {
        didSet {
            if !isHydratingPreferences {
                preferencesStore.set(compactStageMainSubtitleOnly, forKey: "frama.pref.compactStageMainSubtitleOnly")
            }
        }
    }
    @Published public var preferredAudioLanguageCode: String = "chi" {
        didSet {
            guard !isHydratingPreferences else { return }
            preferencesStore.set(preferredAudioLanguageCode, forKey: "frama.pref.audioLanguage")
        }
    }
    @Published public var preferredSubtitleLanguageCode: String = "chi" {
        didSet {
            guard !isHydratingPreferences else { return }
            preferencesStore.set(preferredSubtitleLanguageCode, forKey: "frama.pref.subtitleLanguage")
        }
    }
    @Published public var autoSkipIntroEnabled = true {
        didSet {
            guard !isHydratingPreferences else { return }
            preferencesStore.set(autoSkipIntroEnabled, forKey: "frama.pref.autoSkipIntro")
            persistPlaybackTogglesToCoreIfPermitted()
        }
    }
    @Published public var autoPlayNextEpisodeEnabled = true {
        didSet {
            guard !isHydratingPreferences else { return }
            preferencesStore.set(autoPlayNextEpisodeEnabled, forKey: "frama.pref.autoPlayNextEpisode")
            persistPlaybackTogglesToCoreIfPermitted()
        }
    }
    @Published public var sleepTimerPreset: SleepTimerPreset = .off {
        didSet {
            if sleepTimerPreset == .endOfEpisode {
                cancelAutoNextCountdown(markDismissedForSession: false)
            }
            rescheduleSleepTimer()
        }
    }
    @Published public private(set) var sleepTimerRemainingSec: Int?
    @Published public private(set) var hasSkippedIntroForCurrentSession = false
    @Published public private(set) var autoSkipUndoneForCurrentSession = false
    @Published public private(set) var autoNextCountdownRemainingSec: Int?
    @Published public private(set) var liveCurrentEpisodeHasNext: Bool? = nil
    private var hasDismissedOutroCountdownForCurrentSession = false
    private var outroCountdownTask: Task<Void, Never>?
    private var resumingForegroundDownloadIDs: Set<String> = []

    @Published public private(set) var nowPlayingItem: CinemaCatalogItem?
    @Published public private(set) var nowPlayingEpisode: CinemaEpisodeDescriptor?
    @Published public private(set) var nowPlayingSource: CinemaMediaSourceOption?
    @Published public private(set) var remoteSubtitleCandidates: [RemoteSubtitleCandidate] = []
    @Published public private(set) var isSearchingRemoteSubtitles = false

    @Published public private(set) var scopedSubtitles: [SubtitleAttachmentScopeKey: [URL]] = [:]

    // MARK: - Undo & Toast Banners

    @Published public private(set) var toastBanner: UndoToastBanner?
    @Published public private(set) var transientPlayerHUD: TransientPlayerFeedbackHUD?
    private var undoActionClosure: (@MainActor () -> Void)?
    private var transientHUDDismissTask: Task<Void, Never>?
    public private(set) var activeLocalSecurityScopedURL: URL?
    public private(set) var activeSecurityScopedLeaseCount: Int = 0
    /// Optional deterministic test hook for verifying 1:1 App Sandbox security-scoped resource pairing outside sandboxed `.app` bundles.
    public var securityScopedResourceHooks: (start: (URL) -> Bool, stop: (URL) -> Void)?

    private func acquireLocalSecurityScopedResource(_ url: URL) {
        releaseActiveLocalSecurityScopedResource()
        let acquired = securityScopedResourceHooks?.start(url) ?? url.startAccessingSecurityScopedResource()
        if acquired {
            activeLocalSecurityScopedURL = url
            activeSecurityScopedLeaseCount += 1
        }
    }

    public func releaseActiveLocalSecurityScopedResource() {
        if let prev = activeLocalSecurityScopedURL {
            if let hooks = securityScopedResourceHooks {
                hooks.stop(prev)
            } else {
                prev.stopAccessingSecurityScopedResource()
            }
            Self.removeTemporaryInboxCopyIfApplicable(prev)
            activeLocalSecurityScopedURL = nil
            activeSecurityScopedLeaseCount = max(0, activeSecurityScopedLeaseCount - 1)
        }
    }

    /// App Store Guideline 2.5.1 hygiene (`[C8-P1-3, R13-CD-P1-2]`): mark `Documents/Inbox/` excluded from iCloud backup
    /// and sweep ONLY stale system-copied Inbox files older than `minAgeSeconds` (default 120s) so cold-start
    /// AirDrop / WeChat / Mail `.onOpenURL` deliveries are NEVER deleted before the app opens them!
    public static func sanitizeDocumentsInboxIfNeeded(
        inDocumentsDirectory documentsDir: URL? = nil,
        excludingActiveURL: URL? = nil,
        excludingURLs: [URL] = [],
        minAgeSeconds: TimeInterval = 120
    ) {
        let fm = FileManager.default
        guard let docs = documentsDir ?? fm.urls(for: .documentDirectory, in: .userDomainMask).first else {
            return
        }
        let inboxDir = docs.appendingPathComponent("Inbox", isDirectory: true)
        guard fm.fileExists(atPath: inboxDir.path) else { return }
        var mutableInbox = inboxDir
        var rv = URLResourceValues()
        rv.isExcludedFromBackup = true
        try? mutableInbox.setResourceValues(rv)

        var excludedPaths = Set(excludingURLs.map { $0.standardizedFileURL.path })
        if let activePath = excludingActiveURL?.standardizedFileURL.path {
            excludedPaths.insert(activePath)
        }
        let cutoffDate = Date().addingTimeInterval(-max(0, minAgeSeconds))
        if let children = try? fm.contentsOfDirectory(
            at: inboxDir,
            includingPropertiesForKeys: [.contentModificationDateKey, .creationDateKey]
        ) {
            for child in children {
                let childPath = child.standardizedFileURL.path
                if excludedPaths.contains(childPath) {
                    continue
                }
                if minAgeSeconds > 0 {
                    let values = try? child.resourceValues(forKeys: [.contentModificationDateKey, .creationDateKey])
                    let fileDate = values?.contentModificationDate ?? values?.creationDate ?? Date()
                    if fileDate > cutoffDate {
                        // Preserve fresh incoming cold-start `.onOpenURL` deliveries within the grace window!
                        continue
                    }
                }
                try? fm.removeItem(at: child)
            }
        }
    }

    /// Immediately removes a one-off copy inside `Documents/Inbox/` once imported or finished playing (`[C8-P1-3]`).
    public static func removeTemporaryInboxCopyIfApplicable(_ fileURL: URL, inDocumentsDirectory documentsDir: URL? = nil) {
        guard fileURL.isFileURL else { return }
        let fm = FileManager.default
        guard let docs = documentsDir ?? fm.urls(for: .documentDirectory, in: .userDomainMask).first else {
            return
        }
        let inboxPrefix = docs.appendingPathComponent("Inbox", isDirectory: true).standardizedFileURL.path
        let targetPath = fileURL.standardizedFileURL.path
        if targetPath.hasPrefix(inboxPrefix + "/") {
            try? fm.removeItem(atPath: targetPath)
        }
    }

    /// Dynamic library genres derived from real active server catalog metadata (`[A8-P1-01]`):
    /// supports Simplified/Traditional Chinese, English, or custom NAS tags instead of hardcoded demo keywords.
    public func dynamicLibraryGenres(
        for section: FramaNavigationSection,
        forceFavoritesOnly: Bool = false,
        itemsOverride: [CinemaCatalogItem]? = nil
    ) -> [String] {
        let kindFilter: CinemaMediaKind? = {
            switch section {
            case .movies: return .movie
            case .series: return .series
            default: return nil
            }
        }()
        var counts: [String: Int] = [:]
        var canonicalDisplay: [String: String] = [:]
        let pool = itemsOverride ?? (visibleItems.isEmpty ? allItems : visibleItems)
        for item in pool {
            if let kindFilter, item.kind != kindFilter { continue }
            if forceFavoritesOnly && !item.isFavorite { continue }
            for rawGenre in item.genres {
                let trimmed = rawGenre.trimmingCharacters(in: .whitespacesAndNewlines)
                guard !trimmed.isEmpty, trimmed != "本机影片" else { continue }
                let key = trimmed.lowercased()
                counts[key, default: 0] += 1
                if canonicalDisplay[key] == nil {
                    canonicalDisplay[key] = trimmed
                }
            }
        }
        if let activeSelected = libraryGenreFilter?.trimmingCharacters(in: .whitespacesAndNewlines),
           !activeSelected.isEmpty
        {
            let key = activeSelected.lowercased()
            if canonicalDisplay[key] == nil {
                canonicalDisplay[key] = activeSelected
                counts[key] = max(1, counts[key, default: 0])
            }
        }
        let sorted = counts
            .sorted { lhs, rhs in
                if lhs.value != rhs.value { return lhs.value > rhs.value }
                return (canonicalDisplay[lhs.key] ?? lhs.key) < (canonicalDisplay[rhs.key] ?? rhs.key)
            }
            .compactMap { canonicalDisplay[$0.key] }
        if !sorted.isEmpty {
            return Array(sorted.prefix(18))
        }
        return ["动作", "科幻", "剧情", "喜剧", "悬疑", "犯罪", "冒险", "动画", "纪录", "家庭", "爱情", "战争"]
    }

    private var floatOnTopBeforeMiniMode: Bool = false

    public func toggleFloatOnTopWithHUD() {
        guard isPresentingPlayer else { return }
        isFloatOnTopEnabled.toggle()
        emitTransientPlayerHUD(
            systemImage: isFloatOnTopEnabled ? "pin.fill" : "pin.slash",
            text: isFloatOnTopEnabled ? "已开启窗口置顶" : "已取消窗口置顶"
        )
    }

    public func toggleMiniPlayerMode() {
        guard isPresentingPlayer else { return }
        // If user manually dragged the window into compact mini size (`< 660x380`), `⌘⇧M` restores standard window (`[R12-B-P1-04]`)!
        if !isMiniPlayerModeEnabled && isCompactMacPlayerWindow {
            requestRestoreStandardMacPlayerWindow()
            return
        }
        #if os(macOS)
        // Unified fullscreen-safe handoff for menu bar `⌘⇧M`, top-bar button, and video context menu (`[B-P1-02]`)!
        if !isMiniPlayerModeEnabled,
           let app = NSApp,
           let mainWin = app.windows.first(where: { $0.identifier?.rawValue == "frama-main-workbench" }) ?? app.mainWindow,
           mainWin.styleMask.contains(.fullScreen)
        {
            floatOnTopBeforeMiniMode = isFloatOnTopEnabled
            isMiniPlayerModeEnabled = true
            isFloatOnTopEnabled = true
            isPlayerInspectorVisible = false
            mainWin.toggleFullScreen(nil)
            emitTransientPlayerHUD(systemImage: "rectangle.inset.bottomright.filled", text: "正在退出全屏并切换至迷你小窗")
            return
        }
        #endif
        isMiniPlayerModeEnabled.toggle()
        if isMiniPlayerModeEnabled {
            floatOnTopBeforeMiniMode = isFloatOnTopEnabled
            isFloatOnTopEnabled = true
            isPlayerInspectorVisible = false
            emitTransientPlayerHUD(systemImage: "rectangle.inset.bottomright.filled", text: "已切换至迷你小窗")
        } else {
            // Restore prior float-on-top preference so exiting mini mode NEVER traps full window above all apps (`[MAC-B2-P1-05]`)!
            isFloatOnTopEnabled = floatOnTopBeforeMiniMode
            emitTransientPlayerHUD(systemImage: "macwindow", text: "已还原标准播放窗口")
        }
    }

    public func requestRestoreStandardMacPlayerWindow() {
        guard isPresentingPlayer else { return }
        if isMiniPlayerModeEnabled {
            isMiniPlayerModeEnabled = false
            isFloatOnTopEnabled = floatOnTopBeforeMiniMode
        }
        macWindowRestoreStandardCounter &+= 1
        emitTransientPlayerHUD(systemImage: "macwindow", text: "已还原标准播放窗口")
    }

    public func prepareEnterFullscreenFromMiniWindow() {
        if isMiniPlayerModeEnabled {
            suppressNextMiniWindowRestoreAnimation = true
            isMiniPlayerModeEnabled = false
            isFloatOnTopEnabled = floatOnTopBeforeMiniMode
        }
    }

    public func captureCurrentFrameWithFeedback() async {
        guard isPresentingPlayer else { return }
        let title = nowPlayingItem?.title ?? "Frama"
        do {
            let saved = try await playerEngine.captureLosslessFrameAsync(titlePrefix: title)
            screenshotFlashCounter &+= 1
            #if os(macOS)
            // Single clean Finder-linked Toast on macOS — avoids dual HUD + Toast overlap on mini windows (`[R11-B-P1-3]`).
            presentToast("已保存无损截帧 \(saved.lastPathComponent)", actionTitle: "在访达中显示") {
                NSWorkspace.shared.activateFileViewerSelecting([saved])
            }
            #else
            emitTransientPlayerHUD(systemImage: "camera.shutter.button.fill", text: "已保存截帧 \(saved.lastPathComponent)")
            #endif
        } catch {
            presentToast("截帧失败：\(FramaRedactor.userFacingMessage(for: error))")
        }
    }

    // MARK: - Internal Concurrency & Session Tracking

    public private(set) var generationTracker = GenerationTracker()
    private var catalogIndexByKey: [String: CinemaCatalogItem] = [:]
    private var activeLivePlaybackPlan: PlaybackPlan?
    private var activeOfflinePlayingEntryID: String?
    private var committedPlaybackSessionToken: UInt64 = 0
    private var networkPolicyGeneration: UInt64 = 0
    private var activePlaybackLaunchTask: Task<Void, Never>?
    private var activeEpisodeAdvanceTask: Task<Void, Never>?
    private var searchDebounceTask: Task<Void, Never>?
    private var commandPaletteSearchTask: Task<Void, Never>?
    private var sleepTimerCountdownTask: Task<Void, Never>?
    private var pendingImmediatePersistenceTasks: [UUID: Task<Void, Never>] = [:]
    private var pendingCellularPlaybackAction: (@MainActor () async -> Void)?
    private var cachedSyntheticHDRSampleURL: URL?
    private var lastRouteProbeTimestampByServer: [String: Date] = [:]
    private var libraryNextStartIndexByViewID: [String: UInt32] = [:]
    private var libraryTotalCountByViewID: [String: UInt32] = [:]
    private var favoriteNextStartIndex: UInt32 = 0
    private var favoriteTotalCount: UInt32 = 0
    private var activeLibraryViewKey: String?

    private static var requiresAVPlayerContainerCompatibility: Bool {
        #if os(macOS) || os(iOS)
        return false
        #else
        return true
        #endif
    }

    // MARK: - Initialization

    public init(
        coreClient: FramaCoreClient? = nil,
        parentalPinVault: ParentalPinVaultProviding = AppleKeychainParentalPinVault(),
        headlessPlayer: Bool = false,
        offlineDirectory: URL? = nil,
        preferencesStore: UserDefaults = .standard,
        enableShowcaseForTesting: Bool = false
    ) {
        let initialHasPin = parentalPinVault.hasConfiguredPin()
        self.coreClient = coreClient
        self.parentalPinVault = parentalPinVault
        self.preferencesStore = preferencesStore
        self.hasConfiguredParentalPin = initialHasPin
        self.playerEngine = MpvMetalPlayerEngine(headless: headlessPlayer)
        self.pipController = NativePictureInPictureController()
        self.nowPlaying = SystemNowPlayingController()
        self.bonjourDiscovery = BonjourServerDiscovery()
        self.offlineManager = OfflineDownloadManager(
            baseDirectory: offlineDirectory,
            preferencesStore: preferencesStore
        )

        let hadConnectedLiveServer = preferencesStore.bool(forKey: "frama.pref.hasConnectedLiveServer")
        self.includeBuiltinShowcase = enableShowcaseForTesting

        if self.includeBuiltinShowcase {
            let demoServers = BuiltinShowcaseCatalog.defaultServers()
            self.servers = demoServers
            self.activeServerID = demoServers.first?.id ?? ""
            let initialItems = BuiltinShowcaseCatalog.defaultItems()
            self.allItems = initialItems
            for item in initialItems {
                self.catalogIndexByKey[Self.catalogKey(serverID: item.serverId, itemID: item.id)] = item
            }
        } else {
            self.servers = []
            self.activeServerID = ""
            self.allItems = []
            if hadConnectedLiveServer {
                self.isLoadingCatalog = true
            }
        }

        let savedDensity = preferencesStore.double(forKey: "frama.posterColumnDensity")
        if savedDensity >= 0.85 && savedDensity <= 1.20 {
            self.posterColumnDensity = savedDensity
        }
        if let histData = preferencesStore.data(forKey: "frama.search.historyByProfile"),
           let decodedHist = try? JSONDecoder().decode([String: [String]].self, from: histData)
        {
            self.searchHistoryByProfile = decodedHist
        }
        if preferencesStore.object(forKey: "frama.pref.subtitleBackdropBox") != nil {
            self.isSubtitleBackdropBoxEnabled = preferencesStore.bool(forKey: "frama.pref.subtitleBackdropBox")
        }
        if preferencesStore.object(forKey: "frama.pref.compactStageMainSubtitleOnly") != nil {
            self.compactStageMainSubtitleOnly = preferencesStore.bool(forKey: "frama.pref.compactStageMainSubtitleOnly")
        }
        if let savedAudio = preferencesStore.string(forKey: "frama.pref.audioLanguage"), !savedAudio.isEmpty {
            self.preferredAudioLanguageCode = savedAudio
        }
        if let savedSubLang = preferencesStore.string(forKey: "frama.pref.subtitleLanguage"), !savedSubLang.isEmpty {
            self.preferredSubtitleLanguageCode = savedSubLang
        }
        if preferencesStore.object(forKey: "frama.pref.autoSkipIntro") != nil {
            self.autoSkipIntroEnabled = preferencesStore.bool(forKey: "frama.pref.autoSkipIntro")
        }
        if preferencesStore.object(forKey: "frama.pref.autoPlayNextEpisode") != nil {
            self.autoPlayNextEpisodeEnabled = preferencesStore.bool(forKey: "frama.pref.autoPlayNextEpisode")
        }

        let persistedKidsLock = initialHasPin && parentalPinVault.isKidsModeLocked()
        self.isKidsModeActive = persistedKidsLock
        self.activeProfileID = persistedKidsLock ? "kids-space" : "default"
        self.profiles = [
            UserProfile(id: "default", name: "个人空间", isActive: !persistedKidsLock),
            UserProfile(id: "kids-space", name: "儿童模式", isActive: persistedKidsLock),
        ]

        // Restore persisted playback & subtitle rendering preferences across restarts (`[A7-P1-05]`)
        // Mark `Documents/Inbox` backup-excluded without deleting fresh cold-start `.onOpenURL` payloads (`[R13-CD-P1-2]`).
        Self.sanitizeDocumentsInboxIfNeeded(minAgeSeconds: 120)
        self.playerEngine.setSubtitleBackdropBoxEnabled(self.isSubtitleBackdropBoxEnabled)
        let savedSubScale = preferencesStore.double(forKey: "frama.pref.subtitleScale")
        if savedSubScale >= 0.6 && savedSubScale <= 2.0 {
            self.playerEngine.setSubtitleScale(savedSubScale)
        }
        if let rawTone = preferencesStore.string(forKey: "frama.pref.toneMappingMode"),
           let savedTone = FramaToneMappingMode(rawValue: rawTone)
        {
            self.playerEngine.setToneMappingMode(savedTone)
        }
        if let rawAspect = preferencesStore.string(forKey: "frama.pref.aspectMode"),
           let savedAspect = FramaAspectMode(rawValue: rawAspect)
        {
            self.playerEngine.setAspectMode(savedAspect)
        }
        self.isHydratingPreferences = false
        rebuildVisibleServerList()

        bindPlayerCallbacks()
        bindCoreArtworkFetcher()
    }

    private func bindCoreArtworkFetcher() {
        Task {
            await bindCoreArtworkFetcherAsync()
        }
    }

    private func bindCoreArtworkFetcherAsync() async {
        guard let client = coreClient else { return }
        await OriginSafeImageLoader.shared.setCoreArtworkFetcher { [weak client] rawURL, maxW, expectedServerID in
            guard let client else {
                throw CancellationError()
            }
            return try await client.fetchArtworkBytes(
                rawURL: rawURL,
                maxWidth: maxW,
                expectedServerId: expectedServerID
            )
        }
    }

    public func openMacSettingsWindow() {
        #if os(macOS)
        if Bundle.main.bundleURL.pathExtension == "app", let app = NSApp {
            let opened = app.sendAction(Selector(("showSettingsWindow:")), to: nil, from: nil)
                || app.sendAction(Selector(("showPreferencesWindow:")), to: nil, from: nil)
            if opened {
                return
            }
        }
        #endif
        isPresentingPreferences = true
    }

    public func handleIncomingEncryptedBackupPayload(_ rawPayload: String) {
        guard !isKidsModeActive && !isSwitchingProfile else {
            presentToast("儿童模式下已锁定备份恢复与服务器设置")
            return
        }
        let trimmed = rawPayload.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            presentToast("备份文件内容为空")
            return
        }
        pendingDroppedConfigPayload = trimmed
        isPresentingTvPushWizard = true
    }

    public func requestTvQRScanner() {
        guard !isKidsModeActive && !isSwitchingProfile else {
            presentToast("儿童模式下已锁定扫码推送设置")
            return
        }
        isPresentingTvQRScanner = true
    }

    private func clearAllSensitiveModalsAndPendingPayloads() {
        isPresentingAddServer = false
        isPresentingRouteProbe = false
        isPresentingTvPushWizard = false
        isPresentingTvQRScanner = false
        isPresentingPreferences = false
        isPresentingChangeParentalPinSheet = false
        isPresentingCellularOriginalAlert = false
        pendingFollowUpModal = nil
        shouldAutoRetryPlaybackAfterRouteSwitch = false
        pendingCellularPlaybackAction = nil
        pendingCellularPowerSavingAction = nil
        pendingImportedServers.removeAll()
        pendingDroppedConfigPayload = ""
        pendingScannedTvPairURL = ""
        routeManagementTargetServerID = nil
        tvPushTargetServerID = nil
        tvPushWizardPrefersBackupSection = false
    }

    public func openDownloadsSection() {
        if selectedSection != .downloads {
            previousSectionBeforeDownloads = selectedSection
        }
        activeDetailItemID = nil
        selectedSection = .downloads
    }

    public func selectedLibraryViewID(for section: FramaNavigationSection) -> String? {
        selectedLibraryViewIDBySection[section]
    }

    public func setSelectedLibraryViewID(_ viewID: String?, for section: FramaNavigationSection) {
        let old = selectedLibraryViewIDBySection[section]
        if let viewID, !viewID.isEmpty {
            selectedLibraryViewIDBySection[section] = viewID
        } else {
            selectedLibraryViewIDBySection.removeValue(forKey: section)
        }
        if old != viewID {
            Task { await loadNextLibraryPageIfNeeded(for: section, reset: true) }
        }
    }

    public var canLoadMoreLibraryPage: Bool {
        guard activeServer?.isLiveCoreAccount == true,
              let key = activeLibraryViewKey,
              let next = libraryNextStartIndexByViewID[key],
              let total = libraryTotalCountByViewID[key]
        else {
            return false
        }
        return total > 0 && next < total
    }

    public var canLoadMoreFavoritesPage: Bool {
        guard activeServer?.isLiveCoreAccount == true else { return false }
        return favoriteTotalCount > 0 && favoriteNextStartIndex < favoriteTotalCount
    }

    private static func shouldTriggerRemoteSearch(_ trimmed: String) -> Bool {
        guard !trimmed.isEmpty else { return false }
        if trimmed.count >= 2 { return true }
        return trimmed.unicodeScalars.contains { scalar in
            (0x4E00...0x9FFF).contains(scalar.value)
                || (0x3400...0x4DBF).contains(scalar.value)
                || (0x3040...0x30FF).contains(scalar.value)
                || (0xAC00...0xD7AF).contains(scalar.value)
        }
    }

    private static func catalogKey(serverID: String, itemID: String) -> String {
        "\(serverID)::\(itemID)"
    }

    private func registerCatalogItems(_ items: [CinemaCatalogItem]) {
        for item in items {
            let key = Self.catalogKey(serverID: item.serverId, itemID: item.id)
            if let existing = catalogIndexByKey[key] {
                var merged = item
                if merged.sources.isEmpty && !existing.sources.isEmpty {
                    merged.sources = existing.sources
                    if merged.hdrBadge == nil { merged.hdrBadge = existing.hdrBadge }
                }
                if merged.seasons.isEmpty && !existing.seasons.isEmpty {
                    merged.seasons = existing.seasons
                }
                if merged.seasonDescriptors.isEmpty && !existing.seasonDescriptors.isEmpty {
                    merged.seasonDescriptors = existing.seasonDescriptors
                }
                if merged.cast.isEmpty && !existing.cast.isEmpty {
                    merged.cast = existing.cast
                }
                if merged.overview.isEmpty && !existing.overview.isEmpty {
                    merged.overview = existing.overview
                }
                catalogIndexByKey[key] = merged
            } else {
                catalogIndexByKey[key] = item
            }
        }
    }

    private func mutateCatalogItemEverywhere(
        itemID: String,
        serverID: String,
        _ body: (inout CinemaCatalogItem) -> Void
    ) {
        let key = Self.catalogKey(serverID: serverID, itemID: itemID)
        if var indexed = catalogIndexByKey[key] {
            body(&indexed)
            catalogIndexByKey[key] = indexed
        }
        if let idx = allItems.firstIndex(where: { $0.id == itemID && $0.serverId == serverID }) {
            body(&allItems[idx])
            catalogIndexByKey[key] = allItems[idx]
        }
        if var pageItems = liveLibraryPageItems,
           let pIdx = pageItems.firstIndex(where: { $0.id == itemID && $0.serverId == serverID })
        {
            body(&pageItems[pIdx])
            liveLibraryPageItems = pageItems
        }
        if var favPage = liveFavoritePageItems,
           let fIdx = favPage.firstIndex(where: { $0.id == itemID && $0.serverId == serverID })
        {
            body(&favPage[fIdx])
            liveFavoritePageItems = favPage.filter(\.isFavorite)
        }
        if let rIdx = remoteSearchResults.firstIndex(where: { $0.id == itemID && $0.serverId == serverID }) {
            body(&remoteSearchResults[rIdx])
        }
        if let cIdx = commandPaletteRemoteResults.firstIndex(where: { $0.id == itemID && $0.serverId == serverID }) {
            body(&commandPaletteRemoteResults[cIdx])
        }
        if var personItems = livePersonCatalogItems,
           let lIdx = personItems.firstIndex(where: { $0.id == itemID && $0.serverId == serverID })
        {
            body(&personItems[lIdx])
            livePersonCatalogItems = personItems
        }
        if var currentPlaying = nowPlayingItem,
           currentPlaying.id == itemID && currentPlaying.serverId == serverID
        {
            body(&currentPlaying)
            nowPlayingItem = currentPlaying
        }
    }

    public func bootstrap() async {
        if coreClient == nil {
            do {
                let initialized = try await Task.detached(priority: .userInitiated) {
                    try FramaCoreClient()
                }.value
                self.coreClient = initialized
            } catch {
                self.statusErrorMessage = "本地加密数据库初始化异常：\(FramaRedactor.userFacingMessage(for: error))"
                return
            }
        }
        await bindCoreArtworkFetcherAsync()
        guard let coreClient else { return }
        let token = generationTracker.issue(for: .catalogLoad)
        do {
            if let prefs = try? await coreClient.appPreferences() {
                isHydratingPreferences = true
                if preferencesStore.object(forKey: "frama.pref.autoSkipIntro") == nil {
                    self.autoSkipIntroEnabled = prefs.autoSkipIntro
                }
                if preferencesStore.object(forKey: "frama.pref.autoPlayNextEpisode") == nil {
                    self.autoPlayNextEpisodeEnabled = prefs.autoPlayNextEpisode
                }
                if preferencesStore.object(forKey: "frama.pref.subtitleScale") == nil,
                   prefs.subtitleScale >= 0.6 && prefs.subtitleScale <= 2.0
                {
                    self.playerEngine.setSubtitleScale(Double(prefs.subtitleScale))
                }
                isHydratingPreferences = false
            }
            let dbProfiles = try await coreClient.listProfiles()
            guard generationTracker.isCurrent(token, for: .catalogLoad) else { return }
            let persistedKidsLock = parentalPinVault.hasConfiguredPin() && parentalPinVault.isKidsModeLocked()
            if !dbProfiles.isEmpty {
                var merged = dbProfiles
                if !merged.contains(where: { Self.isKidsProfileName($0.name) }) {
                    if let createdKids = try? await coreClient.createProfile(name: "儿童模式") {
                        merged.append(createdKids)
                    }
                }
                if persistedKidsLock, let kids = merged.first(where: { Self.isKidsProfileName($0.name) }) {
                    // Enforce Keychain-persisted Kids Mode lock across app restarts (zero restart escape!)
                    var reusingParent = false
                    let currentServers = (try? await coreClient.listServers()) ?? []
                    if merged.first(where: \.isActive)?.id != kids.id {
                        _ = try? await coreClient.switchProfile(profileId: kids.id)
                    }
                    let kidsOwnServers = (try? await coreClient.listServers()) ?? []
                    if kidsOwnServers.isEmpty,
                       !currentServers.isEmpty,
                       let personal = merged.first(where: { !Self.isKidsProfileName($0.name) })
                    {
                        _ = try? await coreClient.switchProfile(profileId: personal.id)
                        reusingParent = true
                    }
                    self.activeProfileID = kids.id
                    self.isKidsModeActive = true
                    self.isReusingParentServerInKidsMode = reusingParent
                    self.profiles = merged.map {
                        UserProfile(id: $0.id, name: $0.name, isActive: $0.id == kids.id)
                    }
                } else if let active = merged.first(where: \.isActive) {
                    if Self.isKidsProfileName(active.name) {
                        if parentalPinVault.hasConfiguredPin(), parentalPinVault.setKidsModeLocked(true) {
                            self.activeProfileID = active.id
                            self.isKidsModeActive = true
                            self.isReusingParentServerInKidsMode = false
                            self.profiles = merged
                        } else if let personal = merged.first(where: { !Self.isKidsProfileName($0.name) }),
                                  let switched = try? await coreClient.switchProfile(profileId: personal.id)
                        {
                            self.activeProfileID = switched.id
                            self.isKidsModeActive = false
                            self.isReusingParentServerInKidsMode = false
                            self.profiles = merged.map {
                                UserProfile(id: $0.id, name: $0.name, isActive: $0.id == switched.id)
                            }
                        }
                    } else {
                        self.activeProfileID = active.id
                        self.isKidsModeActive = false
                        self.isReusingParentServerInKidsMode = false
                        self.profiles = merged
                    }
                }
            } else if persistedKidsLock {
                self.isKidsModeActive = true
                self.activeProfileID = "kids-space"
            }
            await coreClient.setKidsReadonlyBorrowMode(self.isReusingParentServerInKidsMode)
            if !self.isReusingParentServerInKidsMode {
                _ = try? await coreClient.flushOfflinePlaybackEvents()
            }
            await reloadLiveServersAndHome()
        } catch {
            statusErrorMessage = FramaRedactor.userFacingMessage(for: error)
        }
    }

    // MARK: - Kids Mode 4-Layer Hard Isolation & Parental Exit Gate

    public static func isKidsProfileName(_ name: String) -> Bool {
        let lower = name.lowercased()
        return lower.contains("儿童") || lower.contains("kid") || lower.contains("child")
    }

    public static func inferKidsFriendly(
        contentRating: String?,
        genres: [String],
        title: String,
        isLiveServerItem: Bool = false
    ) -> Bool {
        let rating = (contentRating ?? "").uppercased().trimmingCharacters(in: .whitespacesAndNewlines)
        let unratedPlaceholders: Set<String> = ["", "NR", "UNRATED", "NOT RATED", "N/A", "NONE", "未分级"]
        if !unratedPlaceholders.contains(rating) {
            // Strict Fail-Closed allowlist for ANY non-empty official rating (handles US-R, GB-18, FSK 16, etc.)
            let safeRatings: Set<String> = [
                "G", "PG", "TV-Y", "TV-Y7", "TV-Y7-FV", "TV-G", "ALL", "U", "0+", "6+", "7+",
                "US-G", "US-PG", "US-TV-Y", "US-TV-Y7", "US-TV-G",
                "GB-U", "GB-PG", "UK-U", "UK-PG",
                "DE-0", "DE-6", "FSK 0", "FSK 6", "FSK-0", "FSK-6",
                "JP-G", "CERO-A", "KR-ALL", "TW-0+", "HK-I",
            ]
            return safeRatings.contains(rating)
        }
        let lowerGenres = genres.map { $0.lowercased() }
        if isLiveServerItem {
            // Strict Fail-Closed policy for unrated live media server items:
            // ONLY allow when explicitly tagged for Kids / Family (`Animation` alone may be adult anime!).
            return lowerGenres.contains(where: {
                $0.contains("儿童") || $0.contains("少儿") || $0.contains("家庭") || $0.contains("亲子")
                    || $0.contains("kids") || $0.contains("children") || $0.contains("family")
            })
        }
        if lowerGenres.contains(where: {
            $0.contains("儿童") || $0.contains("家庭") || $0.contains("动画") || $0.contains("kids") || $0.contains("family")
        }) {
            return true
        }
        return false
    }

    /// Visible items strictly filtered by `activeServerID` AND Kids Mode gate.
    public var visibleItems: [CinemaCatalogItem] {
        allItems.filter { item in
            if !includeBuiltinShowcase && !item.isLiveCoreItem {
                return false
            }
            if !activeServerID.isEmpty && item.serverId != activeServerID {
                return false
            }
            if isKidsModeActive && !item.isKidsFriendly {
                return false
            }
            return true
        }
    }

    public var heroItems: [CinemaCatalogItem] {
        let nonEpisodeVisible = visibleItems.filter { !$0.isEpisodeResumeCard }
        let basePool = nonEpisodeVisible.isEmpty ? visibleItems : nonEpisodeVisible
        let candidates = basePool.filter { $0.backdropArtwork != nil }
        let pool = candidates.isEmpty ? basePool : candidates
        // Avoid duplicating the first Continue Watching card directly beneath Hero slide #0 when alternatives exist (`[R12-A-P3-01]`)!
        if let firstResumeID = continueWatchingItems.first?.id, pool.count > 1, pool.first?.id == firstResumeID {
            let reordered = Array(pool.dropFirst()) + [pool[0]]
            return Array(reordered.prefix(4))
        }
        return Array(pool.prefix(4))
    }

    public var continueWatchingItems: [CinemaCatalogItem] {
        visibleItems.filter { $0.resumePositionSec > 30 && !$0.isWatched }
    }

    public var movieItems: [CinemaCatalogItem] {
        visibleItems.filter { $0.kind == .movie && !$0.isEpisodeResumeCard }
    }

    public var seriesItems: [CinemaCatalogItem] {
        visibleItems.filter { $0.kind == .series && !$0.isEpisodeResumeCard }
    }

    public var favoriteItems: [CinemaCatalogItem] {
        visibleItems.filter { $0.isFavorite && !$0.isEpisodeResumeCard }
    }

    public var visibleDownloads: [OfflineDownloadEntry] {
        offlineManager.visibleEntries(for: activeProfileID, isKidsMode: isKidsModeActive)
    }

    public var recentSearchTerms: [String] {
        searchHistoryByProfile[activeProfileID] ?? []
    }

    public var activeServer: CinemaServerDescriptor? {
        servers.first(where: { $0.id == activeServerID }) ?? servers.first
    }

    public var routeManagementServer: CinemaServerDescriptor? {
        if let target = routeManagementTargetServerID,
           let matched = servers.first(where: { $0.id == target })
        {
            return matched
        }
        return activeServer
    }

    public func openRouteManagement(for serverID: String? = nil) {
        guard !isKidsModeActive && !isSwitchingProfile else {
            presentToast("儿童模式下已锁定服务器线路设置")
            return
        }
        routeManagementTargetServerID = serverID ?? activeServer?.id
        isPresentingRouteProbe = true
    }

    public func openTvPushWizard(for serverID: String? = nil, focusBackupImport: Bool = false) {
        guard !isKidsModeActive && !isSwitchingProfile else {
            presentToast("儿童模式下已锁定客厅电视推送与备份设置")
            return
        }
        tvPushTargetServerID = serverID ?? activeServer?.id
        tvPushWizardPrefersBackupSection = focusBackupImport
        isPresentingTvPushWizard = true
    }

    public func openBackupImportWizard() {
        openTvPushWizard(for: nil, focusBackupImport: true)
    }

    public var activeDetailItem: CinemaCatalogItem? {
        guard let id = activeDetailItemID else { return nil }
        if let visible = visibleItems.first(where: { $0.id == id }) {
            return visible
        }
        let key = Self.catalogKey(serverID: activeServerID, itemID: id)
        if let indexed = catalogIndexByKey[key] {
            if isKidsModeActive && !indexed.isKidsFriendly {
                return nil
            }
            return indexed
        }
        return nil
    }

    public func availableLibraryViews(for kindFilter: CinemaMediaKind?) -> [MediaLibraryView] {
        guard activeServer?.isLiveCoreAccount == true else { return [] }
        guard let kindFilter else { return liveLibraryViews }
        let matched = liveLibraryViews.filter { view in
            guard let ct = view.collectionType?.lowercased(), !ct.isEmpty else { return true }
            if kindFilter == .movie {
                return ct.contains("movie") || ct.contains("boxset") || ct.contains("mixed")
            } else {
                return ct.contains("tv") || ct.contains("show") || ct.contains("mixed")
            }
        }
        return matched.isEmpty ? liveLibraryViews : matched
    }

    public var activeLibraryServerTotalCount: Int? {
        guard let key = activeLibraryViewKey,
              let total = libraryTotalCountByViewID[key],
              total > 0
        else {
            return nil
        }
        return Int(total)
    }

    public func filteredLibraryItems(
        kindFilter: CinemaMediaKind? = nil,
        forceFavoritesOnly: Bool = false
    ) -> [CinemaCatalogItem] {
        var base: [CinemaCatalogItem]
        if forceFavoritesOnly {
            // Never truncate Favorites shelf by the 36-item Movie/Series page cache!
            var combined = favoriteItems
            if let pagedFavs = liveFavoritePageItems {
                for item in pagedFavs where item.serverId == activeServerID && (!isKidsModeActive || item.isKidsFriendly) && !item.isEpisodeResumeCard {
                    if !combined.contains(where: { $0.id == item.id }) {
                        combined.append(item)
                    }
                }
            }
            base = combined.filter(\.isFavorite)
        } else if let selectedPersonFilter {
            if let livePerson = livePersonCatalogItems {
                base = livePerson.filter { (!isKidsModeActive || $0.isKidsFriendly) && !$0.isEpisodeResumeCard }
            } else {
                base = visibleItems.filter { item in
                    !item.isEpisodeResumeCard && item.cast.contains(where: { $0.name == selectedPersonFilter.name })
                }
            }
        } else if activeServer?.isLiveCoreAccount == true,
                  let paged = liveLibraryPageItems
        {
            // Preserve legitimate empty `[]` page results (NEVER fall back to unfiltered `visibleItems`!)
            base = paged.filter { (!isKidsModeActive || $0.isKidsFriendly) && !$0.isEpisodeResumeCard }
        } else {
            base = visibleItems.filter { !$0.isEpisodeResumeCard }
            if let kindFilter {
                base = base.filter { $0.kind == kindFilter }
            }
        }

        if !forceFavoritesOnly {
            switch libraryFilter {
            case .all:
                break
            case .unwatched:
                base = base.filter { !$0.isWatched }
            case .hdr4K:
                base = base.filter {
                    let badge = ($0.hdrBadge ?? "").uppercased()
                    return badge.contains("4K") || badge.contains("HDR") || badge.contains("DV") || badge.contains("DOVI")
                }
            case .favorites:
                base = base.filter(\.isFavorite)
            case .downloaded:
                let completedEntries = visibleDownloads.filter { $0.state == .completed && $0.serverId == activeServerID }
                let downloadedIDs = Set(completedEntries.map(\.itemId))
                base = base.filter { downloadedIDs.contains($0.id) }
                for entry in completedEntries where !base.contains(where: { $0.id == entry.itemId }) {
                    let key = Self.catalogKey(serverID: entry.serverId, itemID: entry.itemId)
                    if let cached = catalogIndexByKey[key], (!isKidsModeActive || cached.isKidsFriendly) {
                        if kindFilter == nil || cached.kind == kindFilter {
                            base.append(cached)
                        }
                    } else if kindFilter == nil || entry.mediaKind == kindFilter {
                        let synthesized = CinemaCatalogItem(
                            id: entry.itemId,
                            serverId: entry.serverId,
                            isLiveCoreItem: liveServerProfiles.contains(where: { $0.id == entry.serverId }),
                            kind: entry.mediaKind,
                            title: entry.title,
                            overview: entry.subtitle,
                            year: Calendar.current.component(.year, from: entry.createdAt),
                            communityRating: 9.0,
                            contentRating: entry.isKidsFriendly ? "G" : "PG-13",
                            isKidsFriendly: entry.isKidsFriendly,
                            genres: ["离线缓存"],
                            durationSec: max(1800, entry.durationSec),
                            resumePositionSec: entry.watchedSec,
                            posterArtwork: entry.posterArtwork,
                            backdropArtwork: entry.backdropArtwork ?? entry.posterArtwork,
                            hdrBadge: entry.qualityBadge,
                            sources: []
                        )
                        base.append(synthesized)
                    }
                }
            }
            if let g = libraryGenreFilter?.trimmingCharacters(in: .whitespacesAndNewlines), !g.isEmpty {
                if activeServer?.isLiveCoreAccount != true || liveLibraryPageItems == nil {
                    base = base.filter { item in
                        item.genres.contains { $0.localizedCaseInsensitiveContains(g) }
                    }
                }
            }
            if libraryDecadeFilter != .all {
                base = base.filter { libraryDecadeFilter.matches(year: $0.year) }
            }
        }

        switch librarySort {
        case .latestAdded:
            return base
        case .ratingDesc:
            return base.sorted { $0.communityRating > $1.communityRating }
        case .yearDesc:
            return base.sorted { $0.year > $1.year }
        case .titleAsc:
            return base.sorted { $0.title.localizedStandardCompare($1.title) == .orderedAscending }
        }
    }

    public var computedSearchResults: [CinemaCatalogItem] {
        let trimmed = searchQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return [] }
        let lower = trimmed.lowercased()
        let localMatches = visibleItems.filter { item in
            item.title.lowercased().contains(lower)
                || (item.originalTitle?.lowercased().contains(lower) ?? false)
                || item.genres.contains(where: { $0.lowercased().contains(lower) })
                || item.cast.contains(where: { $0.name.lowercased().contains(lower) })
        }
        var combined = localMatches
        for remote in remoteSearchResults where remote.serverId == activeServerID && !combined.contains(where: { $0.id == remote.id }) {
            if !isKidsModeActive || remote.isKidsFriendly {
                combined.append(remote)
            }
        }
        return combined
    }

    /// UI entry point for entering Kids Mode: enforces initial custom 4~8 digit PIN setup in Keychain
    /// before activating Kids Mode for the first time (zero hardcoded "0000" default!).
    public func requestEnterKidsMode() async {
        guard !isKidsModeActive else { return }
        hasConfiguredParentalPin = parentalPinVault.hasConfiguredPin()
        guard hasConfiguredParentalPin else {
            presentParentalPinSetup(enterKidsModeAfterSetup: true)
            return
        }
        await toggleKidsMode(bypassParentalPin: true)
    }

    public func presentParentalPinSetup(enterKidsModeAfterSetup: Bool) {
        parentalPinSetupEntersKidsMode = enterKidsModeAfterSetup
        isPresentingInitialParentalPinSetup = true
    }

    public func configureInitialParentalPin(_ newPin: String, enterKidsMode: Bool) async -> Bool {
        guard parentalPinVault.configureInitialPin(newPin) else {
            return false
        }
        hasConfiguredParentalPin = true
        isPresentingInitialParentalPinSetup = false
        if enterKidsMode {
            await toggleKidsMode(bypassParentalPin: true)
        } else {
            presentToast("已设置家长保护密码（已加密存入系统钥匙串）")
        }
        return true
    }

    public func configureInitialParentalPinAndEnterKidsMode(_ newPin: String) async -> Bool {
        await configureInitialParentalPin(newPin, enterKidsMode: true)
    }

    public func changeParentalPin(currentPin: String, newPin: String) -> Bool {
        guard !isKidsModeActive else { return false }
        let updated = parentalPinVault.updatePin(currentPin: currentPin, newPin: newPin)
        if updated {
            hasConfiguredParentalPin = true
            isPresentingChangeParentalPinSheet = false
            presentToast("已更新家长保护密码（已加密保存至系统钥匙串）")
        }
        return updated
    }

    /// UI entry point for exiting Kids Mode: requires custom Keychain Parental PIN (or Biometrics when PIN is set)!
    public func requestExitKidsModeWithParentalGate() {
        guard isKidsModeActive else { return }
        let ctx = LAContext()
        var authError: NSError?
        if hasConfiguredParentalPin && ctx.canEvaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, error: &authError) {
            ctx.evaluatePolicy(.deviceOwnerAuthenticationWithBiometrics, localizedReason: "验证家长身份以退出儿童模式") { success, _ in
                Task { @MainActor in
                    if success {
                        await self.toggleKidsMode(bypassParentalPin: true)
                    } else {
                        self.isPresentingKidsExitPinPrompt = true
                    }
                }
            }
        } else {
            isPresentingKidsExitPinPrompt = true
        }
    }

    public func verifyKidsExitPinAndLeave(_ enteredPin: String) async -> Bool {
        let ok = await parentalPinVault.verifyPinAsync(enteredPin)
        guard ok else {
            return false
        }
        isPresentingKidsExitPinPrompt = false
        await toggleKidsMode(bypassParentalPin: true)
        return true
    }

    public func resetParentalPinWithDeviceOwnerAuth(_ newPin: String) async -> Bool {
        guard ParentalPinHasher.isValidPinFormat(newPin) else { return false }
        let ctx = LAContext()
        var err: NSError?
        guard ctx.canEvaluatePolicy(.deviceOwnerAuthentication, error: &err) else {
            return false
        }
        let authorized = await withCheckedContinuation { (cont: CheckedContinuation<Bool, Never>) in
            ctx.evaluatePolicy(.deviceOwnerAuthentication, localizedReason: "验证本机系统登录身份以重置 Frama 家长保护密码") { ok, _ in
                cont.resume(returning: ok)
            }
        }
        guard authorized, parentalPinVault.resetPinAfterDeviceOwnerAuth(newPin) else {
            return false
        }
        hasConfiguredParentalPin = true
        if isKidsModeActive {
            isPresentingKidsExitPinPrompt = false
            await toggleKidsMode(bypassParentalPin: true)
        }
        presentToast("已通过本机身份验证重置家长保护密码")
        return true
    }

    /// Toggle between Personal Space and Kids Mode.
    /// Defaults to `bypassParentalPin = false` so unauthenticated callers can NEVER bypass the exit gate!
    public func toggleKidsMode(bypassParentalPin: Bool = false) async {
        // Ensure profiles list is hydrated from live SQLite DB if `bootstrap()` was not explicitly called yet
        if let coreClient {
            if let dbList = try? await coreClient.listProfiles(), !dbList.isEmpty {
                var hydrated = dbList
                if !hydrated.contains(where: { Self.isKidsProfileName($0.name) }),
                   let createdKids = try? await coreClient.createProfile(name: "儿童模式")
                {
                    hydrated.append(createdKids)
                }
                self.profiles = hydrated
            }
        }

        if isKidsModeActive {
            guard bypassParentalPin else {
                isPresentingKidsExitPinPrompt = true
                return
            }
            if let personal = profiles.first(where: { !Self.isKidsProfileName($0.name) }) {
                await switchActiveProfile(to: personal.id, parentalVerified: true)
            } else {
                await switchActiveProfile(to: "default", forceKidsFlag: false, parentalVerified: true)
            }
        } else {
            hasConfiguredParentalPin = parentalPinVault.hasConfiguredPin()
            if !hasConfiguredParentalPin {
                presentParentalPinSetup(enterKidsModeAfterSetup: true)
                return
            }
            if let kids = profiles.first(where: { Self.isKidsProfileName($0.name) }) {
                await switchActiveProfile(to: kids.id, parentalVerified: true)
            } else {
                await switchActiveProfile(to: "kids-space", forceKidsFlag: true, parentalVerified: true)
            }
        }
    }

    public func switchActiveProfile(
        to profileID: String,
        forceKidsFlag: Bool? = nil,
        parentalVerified: Bool = false
    ) async {
        guard !isSwitchingProfile else { return }
        let targetName = profiles.first(where: { $0.id == profileID })?.name ?? ""
        let enteringKids = forceKidsFlag ?? Self.isKidsProfileName(targetName)

        // Hard Parental Exit Gate: NEVER allow direct `switchActiveProfile` calls to leave Kids Mode unverified!
        if isKidsModeActive && !enteringKids && !parentalVerified {
            isPresentingKidsExitPinPrompt = true
            return
        }
        if enteringKids && !parentalPinVault.hasConfiguredPin() {
            presentParentalPinSetup(enterKidsModeAfterSetup: true)
            return
        }
        // Fail-closed Keychain lock verification BEFORE switching into Kids Mode (`[C-P1-01]`)!
        if enteringKids && !parentalPinVault.setKidsModeLocked(true) {
            presentToast("无法写入系统钥匙串家长保护锁，已中止进入儿童模式")
            return
        }
        if !enteringKids && !parentalPinVault.setKidsModeLocked(false) {
            presentToast("系统钥匙串暂时不可写，请稍后重试退出儿童模式")
            return
        }

        isSwitchingProfile = true
        defer { isSwitchingProfile = false }

        generationTracker.invalidateAll()
        let token = generationTracker.issue(for: .profileSwitch)

        searchQuery = ""
        isSearchingRemote = false
        remoteSearchResults = []
        commandPaletteRemoteResults = []
        selectedPersonFilter = nil
        livePersonCatalogItems = nil
        activeDetailItemID = nil
        clearAllSensitiveModalsAndPendingPayloads()

        if hasActivePlaybackSession {
            await stopAndClosePlayer()
        } else if enteringKids {
            nowPlaying.clearNowPlayingMetadataOnly()
        }

        guard generationTracker.isCurrent(token, for: .profileSwitch) else { return }

        let previousProfileID = activeProfileID
        let hadConnectedLiveServers = !liveServerProfiles.isEmpty
        var shouldReloadLiveCatalog = (coreClient != nil)
        var nextReusingParent = false

        if let coreClient, profiles.contains(where: { $0.id == profileID }) {
            do {
                let switched = try await coreClient.switchProfile(profileId: profileID)
                guard generationTracker.isCurrent(token, for: .profileSwitch) else { return }
                let switchedIsKids = Self.isKidsProfileName(switched.name)

                if switchedIsKids && hadConnectedLiveServers {
                    let dedicatedKidsServers = (try? await coreClient.listServers()) ?? []
                    if dedicatedKidsServers.isEmpty {
                        // Reuse parent's authenticated read-only transport under Kids Fail-Closed OfficialRating
                        // filter while blocking ALL remote write-backs (favorites/watched/progress) to parent account!
                        _ = try? await coreClient.switchProfile(profileId: previousProfileID)
                        guard generationTracker.isCurrent(token, for: .profileSwitch) else { return }
                        activeProfileID = switched.id
                        isKidsModeActive = true
                        nextReusingParent = true
                        shouldReloadLiveCatalog = false
                    } else {
                        activeProfileID = switched.id
                        isKidsModeActive = true
                        nextReusingParent = false
                    }
                } else {
                    activeProfileID = switched.id
                    isKidsModeActive = switchedIsKids
                    nextReusingParent = false
                }
            } catch {
                _ = parentalPinVault.setKidsModeLocked(isKidsModeActive)
                await coreClient.setKidsReadonlyBorrowMode(isReusingParentServerInKidsMode)
                presentToast("切换空间失败：\(FramaRedactor.userFacingMessage(for: error))")
                return
            }
        } else {
            activeProfileID = profileID
            isKidsModeActive = enteringKids
        }

        isReusingParentServerInKidsMode = nextReusingParent
        await coreClient?.setKidsReadonlyBorrowMode(nextReusingParent)
        _ = parentalPinVault.setKidsModeLocked(isKidsModeActive)
        profiles = profiles.map {
            UserProfile(id: $0.id, name: $0.name, isActive: $0.id == activeProfileID)
        }
        // Second post-transition sweep guarantees zero modal/playback race could slip through await suspension (`[C6-P1-01]`)!
        clearAllSensitiveModalsAndPendingPayloads()
        if isKidsModeActive && selectedSection == .profileAndSettings {
            // Never leave iPad/iPhone stranded on the Settings surface after Settings sidebar entry is hidden (`[A-P1-06]`)!
            selectedSection = .home
        }
        if isKidsModeActive && hasActivePlaybackSession && nowPlayingItem?.isKidsFriendly != true {
            await stopAndClosePlayer()
        }
        if shouldReloadLiveCatalog {
            await reloadLiveServersAndHome()
        }
        presentToast(isKidsModeActive ? "已进入儿童模式 · 家长保护已生效" : "已返回个人空间")
    }

    // MARK: - Live Server Lifecycle, Multi-Route Management & Full Library Sync

    private func rebuildVisibleServerList() {
        var mapped: [CinemaServerDescriptor] = liveServerProfiles.map { srv in
            let host = URL(string: srv.baseUrl)?.host ?? FramaRedactor.redactURL(srv.baseUrl)
            let existingRoutes = servers.first(where: { $0.id == srv.id })?.routes
            return CinemaServerDescriptor(
                id: srv.id,
                name: srv.name,
                serverKind: srv.serverKind,
                hostSummary: host,
                username: srv.username,
                isLiveCoreAccount: true,
                latencyMs: servers.first(where: { $0.id == srv.id })?.latencyMs,
                routes: existingRoutes ?? [
                    CinemaServerRoute(id: "\(srv.id)-primary", label: "主线路", url: srv.baseUrl, latencyMs: nil, isSelected: true),
                ]
            )
        }
        if includeBuiltinShowcase {
            mapped.append(contentsOf: BuiltinShowcaseCatalog.defaultServers())
        }
        servers = mapped
        if !servers.contains(where: { $0.id == activeServerID }) {
            activeServerID = servers.first?.id ?? ""
        }
    }

    public func reloadLiveServersAndHome() async {
        guard let coreClient else {
            rebuildVisibleServerList()
            return
        }
        let expectedProfile = activeProfileID
        let token = generationTracker.issue(for: .catalogLoad)
        isLoadingCatalog = true
        defer {
            if generationTracker.isCurrent(token, for: .catalogLoad) {
                isLoadingCatalog = false
            }
        }

        do {
            let liveProfiles = try await coreClient.listServers()
            guard generationTracker.isCurrent(token, for: .catalogLoad),
                  activeProfileID == expectedProfile
            else { return }

            self.liveServerProfiles = liveProfiles
            preferencesStore.set(!liveProfiles.isEmpty, forKey: "frama.pref.hasConnectedLiveServer")
            if !liveProfiles.isEmpty && includeBuiltinShowcase {
                includeBuiltinShowcase = false
            }
            rebuildVisibleServerList()

            if let activeLive = liveProfiles.first(where: \.isActive) {
                self.activeServerID = activeLive.id
                self.libraryNextStartIndexByViewID.removeAll()
                self.libraryTotalCountByViewID.removeAll()
                self.favoriteNextStartIndex = 0
                self.favoriteTotalCount = 0
                self.liveLibraryPageItems = nil
                self.liveFavoritePageItems = nil
                let authCtx = try? await coreClient.activeServerAuthContext()
                let endpoints = (try? await coreClient.listServerEndpoints(serverId: activeLive.id)) ?? []
                let home = try await coreClient.homeData()

                guard generationTracker.isCurrent(token, for: .catalogLoad),
                      activeProfileID == expectedProfile
                else { return }

                self.activeAuthContext = authCtx
                self.liveLibraryViews = home.libraries
                for (sec, viewID) in selectedLibraryViewIDBySection where !home.libraries.contains(where: { $0.id == viewID }) {
                    selectedLibraryViewIDBySection.removeValue(forKey: sec)
                }
                if !endpoints.isEmpty, let sIdx = servers.firstIndex(where: { $0.id == activeLive.id }) {
                    servers[sIdx].routes = endpoints.map { ep in
                        CinemaServerRoute(
                            id: "ep-\(ep.id)",
                            endpointDatabaseID: ep.id,
                            label: ep.label,
                            url: ep.baseUrl,
                            latencyMs: ep.lastLatencyMs.map(Int.init),
                            isSelected: ep.isActiveUrl
                        )
                    }
                    servers[sIdx].latencyMs = servers[sIdx].routes.first(where: \.isSelected)?.latencyMs
                }
                mergeLiveCatalogData(home: home, extraCards: [], serverID: activeLive.id)
                if !self.isReusingParentServerInKidsMode {
                    _ = try? await coreClient.flushOfflinePlaybackEvents()
                }
                if selectedSection == .movies || selectedSection == .series || selectedSection == .favorites {
                    await loadNextLibraryPageIfNeeded(for: selectedSection, reset: true)
                }
            } else {
                self.activeAuthContext = nil
                self.liveLibraryViews = []
                self.liveLibraryPageItems = nil
                self.liveFavoritePageItems = nil
                if !includeBuiltinShowcase {
                    allItems = []
                }
            }
            statusErrorMessage = nil
            requiresReauthenticationServerID = nil
        } catch {
            guard generationTracker.isCurrent(token, for: .catalogLoad) else { return }
            let msg = FramaRedactor.userFacingMessage(for: error)
            statusErrorMessage = msg
            if Self.isAuthExpiredError(error) {
                requiresReauthenticationServerID = activeServerID
            }
        }
    }

    public nonisolated static func isAuthExpiredError(_ error: Error) -> Bool {
        if case CoreError.AuthFailed = error {
            return true
        }
        let lower = error.localizedDescription.lowercased()
        return lower.contains("401") || lower.contains("unauthorized") || lower.contains("authfailed")
    }

    /// Queued follow-up modal presented deterministically from the outgoing sheet's `onDismiss` callback,
    /// eliminating fragile 180ms/220ms sleep races and same-frame UIKit sheet collisions (`[A-P1-03, CD-P1-01]`)!
    public enum PendingFollowUpModal: Equatable {
        case tvQRScanner
        case tvPushWizard(scannedPairURL: String?)
        case addServer
        case reauthentication(serverID: String?)
        case kidsExitPinPrompt
        case enterKidsMode
    }

    public var pendingFollowUpModal: PendingFollowUpModal?

    public func flushPendingFollowUpModalIfNeeded() {
        if shouldAutoRetryPlaybackAfterRouteSwitch && !isPresentingRouteProbe {
            shouldAutoRetryPlaybackAfterRouteSwitch = false
            if isPresentingPlayer, case .failed = playerEngine.state {
                Task { [weak self] in
                    await self?.retryCurrentPlayback()
                }
            }
        }
        guard let next = pendingFollowUpModal else { return }
        pendingFollowUpModal = nil
        guard !isSwitchingProfile else { return }
        switch next {
        case .kidsExitPinPrompt:
            requestExitKidsModeWithParentalGate()
        case .enterKidsMode:
            Task { [weak self] in
                await self?.requestEnterKidsMode()
            }
        case .tvQRScanner:
            guard !isKidsModeActive else { return }
            isPresentingTvQRScanner = true
        case .tvPushWizard(let scannedPairURL):
            guard !isKidsModeActive else { return }
            if let scannedPairURL, !scannedPairURL.isEmpty {
                pendingScannedTvPairURL = scannedPairURL
            }
            isPresentingTvPushWizard = true
        case .addServer:
            guard !isKidsModeActive else { return }
            isPresentingAddServer = true
        case .reauthentication(let serverID):
            guard !isKidsModeActive else { return }
            reauthenticatingServerID = serverID ?? requiresReauthenticationServerID ?? activeServerID
            isPresentingAddServer = true
        }
    }

    public func requestTvPushWizardAfterQRScan(scannedPairURL: String) {
        guard !isKidsModeActive && !isSwitchingProfile else { return }
        pendingScannedTvPairURL = scannedPairURL
        if isPresentingTvQRScanner {
            pendingFollowUpModal = .tvPushWizard(scannedPairURL: scannedPairURL)
            isPresentingTvQRScanner = false
        } else {
            isPresentingTvPushWizard = true
        }
    }

    public func requestFollowUpModalAfterClosingCommandPalette(_ modal: PendingFollowUpModal) {
        if isPresentingCommandPalette {
            pendingFollowUpModal = modal
            isPresentingCommandPalette = false
        } else {
            pendingFollowUpModal = modal
            flushPendingFollowUpModalIfNeeded()
        }
    }

    public func requestBackupImportAfterClosingAddServer() {
        guard !isKidsModeActive && !isSwitchingProfile else { return }
        tvPushWizardPrefersBackupSection = true
        if isPresentingAddServer {
            pendingFollowUpModal = .tvPushWizard(scannedPairURL: nil)
            isPresentingAddServer = false
        } else {
            isPresentingTvPushWizard = true
        }
    }

    public func requestTvQRScannerAfterCurrentSheetDismisses() {
        guard !isKidsModeActive && !isSwitchingProfile else { return }
        if isPresentingTvPushWizard {
            pendingFollowUpModal = .tvQRScanner
            isPresentingTvPushWizard = false
        } else {
            isPresentingTvQRScanner = true
        }
    }

    public func openReauthenticationSheet(for serverID: String? = nil) {
        guard !isKidsModeActive && !isSwitchingProfile else {
            presentToast("儿童模式下请先由家长验证后再更新服务器账号")
            return
        }
        let targetID = serverID ?? requiresReauthenticationServerID ?? activeServerID
        reauthenticatingServerID = targetID
        let hadSiblingSheetOpen = isPresentingRouteProbe || isPresentingPreferences || isPresentingTvPushWizard
        if hadSiblingSheetOpen {
            pendingFollowUpModal = .reauthentication(serverID: targetID)
            isPresentingRouteProbe = false
            isPresentingPreferences = false
            isPresentingTvPushWizard = false
        } else {
            isPresentingAddServer = true
        }
    }

    /// Emby anti-ban compliant on-demand pagination (`Limit = 36`, server-side sort & per-section library isolation).
    public func loadNextLibraryPageIfNeeded(for section: FramaNavigationSection, reset: Bool = false) async {
        guard let srv = activeServer, srv.isLiveCoreAccount, let coreClient else { return }
        if section == .favorites {
            // Dedicated full-server Favorites pagination so Favorites tab is never truncated at 36/72 items!
            if isLoadingMoreLibraryPage && !reset { return }
            let startIdx: UInt32 = reset ? 0 : favoriteNextStartIndex
            if !reset && favoriteTotalCount > 0 && startIdx >= favoriteTotalCount {
                return
            }
            let expectedProfile = activeProfileID
            let expectedServer = srv.id
            let token = generationTracker.issue(for: .libraryBrowse)
            isLoadingMoreLibraryPage = true
            defer {
                if generationTracker.isCurrent(token, for: .libraryBrowse) {
                    isLoadingMoreLibraryPage = false
                }
            }
            do {
                let paged = try await coreClient.libraryItems(
                    query: LibraryQuery(
                        parentId: "",
                        startIndex: startIdx,
                        limit: 72,
                        sortBy: "SortName",
                        sortOrder: "Ascending",
                        includeItemTypes: "Movie,Series",
                        filters: "IsFavorite",
                        minYear: nil,
                        maxYear: nil,
                        genre: nil
                    )
                )
                guard generationTracker.isCurrent(token, for: .libraryBrowse),
                      activeProfileID == expectedProfile,
                      activeServerID == expectedServer
                else { return }
                favoriteTotalCount = paged.totalCount
                favoriteNextStartIndex = startIdx + UInt32(paged.items.count)
                let mapped = paged.items.map { item -> CinemaCatalogItem in
                    var card = mapLiveCard(item, serverID: expectedServer)
                    card.isFavorite = true
                    return card
                }
                registerCatalogItems(mapped)
                if reset || liveFavoritePageItems == nil {
                    liveFavoritePageItems = mapped
                } else {
                    var combined = liveFavoritePageItems ?? []
                    let seen = Set(combined.map(\.id))
                    for item in mapped where !seen.contains(item.id) {
                        combined.append(item)
                    }
                    liveFavoritePageItems = combined
                }
            } catch {
                if Self.isAuthExpiredError(error) {
                    requiresReauthenticationServerID = expectedServer
                    statusErrorMessage = FramaRedactor.userFacingMessage(for: error)
                }
            }
            return
        }
        guard section == .movies || section == .series else { return }
        if isLoadingMoreLibraryPage && !reset { return }

        let kindFilter: CinemaMediaKind = (section == .movies) ? .movie : .series
        let includeTypes = (section == .movies) ? "Movie" : "Series"
        let candidateViews = availableLibraryViews(for: kindFilter)
        let targetView: MediaLibraryView?
        if let explicitID = selectedLibraryViewIDBySection[section],
           let matched = candidateViews.first(where: { $0.id == explicitID })
        {
            targetView = matched
        } else {
            targetView = candidateViews.first
        }

        let (serverSortBy, serverSortOrder): (String, String) = {
            switch librarySort {
            case .latestAdded: return ("DateCreated,SortName", "Descending")
            case .ratingDesc: return ("CommunityRating,SortName", "Descending")
            case .yearDesc: return ("ProductionYear,PremiereDate,SortName", "Descending")
            case .titleAsc: return ("SortName", "Ascending")
            }
        }()
        let serverFilters: String? = {
            switch libraryFilter {
            case .unwatched: return "IsUnplayed"
            case .favorites: return "IsFavorite"
            case .all, .hdr4K, .downloaded: return nil
            }
        }()

        let viewKey = "\(srv.id)::\(section.rawValue)::\(targetView?.id ?? "root")::\(librarySort.rawValue)::\(libraryFilter.rawValue)::\(libraryGenreFilter ?? "all")::\(libraryDecadeFilter.rawValue)"
        activeLibraryViewKey = viewKey

        let startIndex: UInt32
        if reset {
            startIndex = 0
        } else {
            let next = libraryNextStartIndexByViewID[viewKey] ?? 0
            if let total = libraryTotalCountByViewID[viewKey], next >= total && total > 0 {
                return
            }
            startIndex = next
        }

        let expectedProfile = activeProfileID
        let expectedServer = srv.id
        let token = generationTracker.issue(for: .libraryBrowse)
        isLoadingMoreLibraryPage = true
        defer {
            if generationTracker.isCurrent(token, for: .libraryBrowse) {
                isLoadingMoreLibraryPage = false
            }
        }

        do {
            let paged = try await coreClient.libraryItems(
                query: LibraryQuery(
                    parentId: targetView?.id ?? "",
                    startIndex: startIndex,
                    limit: 36,
                    sortBy: serverSortBy,
                    sortOrder: serverSortOrder,
                    includeItemTypes: includeTypes,
                    filters: serverFilters,
                    minYear: libraryDecadeFilter.minYear,
                    maxYear: libraryDecadeFilter.maxYear,
                    genre: libraryGenreFilter
                )
            )
            guard generationTracker.isCurrent(token, for: .libraryBrowse),
                  activeProfileID == expectedProfile,
                  activeServerID == expectedServer
            else { return }

            libraryTotalCountByViewID[viewKey] = paged.totalCount
            libraryNextStartIndexByViewID[viewKey] = startIndex + UInt32(paged.items.count)

            let mappedBatch = paged.items.map { mapLiveCard($0, serverID: expectedServer) }
            registerCatalogItems(mappedBatch)

            if reset || liveLibraryPageItems == nil {
                liveLibraryPageItems = mappedBatch
            } else {
                var currentPage = liveLibraryPageItems ?? []
                let existingPageIDs = Set(currentPage.map(\.id))
                for item in mappedBatch where !existingPageIDs.contains(item.id) {
                    currentPage.append(item)
                }
                liveLibraryPageItems = currentPage
            }

            var existingIDs = Set(allItems.filter { $0.serverId == expectedServer }.map(\.id))
            var appended: [CinemaCatalogItem] = []
            for mapped in mappedBatch where !existingIDs.contains(mapped.id) {
                existingIDs.insert(mapped.id)
                appended.append(mapped)
            }
            if !appended.isEmpty {
                let showcaseStart = allItems.firstIndex(where: { !$0.isLiveCoreItem }) ?? allItems.endIndex
                allItems.insert(contentsOf: appended, at: showcaseStart)
            }
        } catch {
            if Self.isAuthExpiredError(error) {
                requiresReauthenticationServerID = expectedServer
                statusErrorMessage = FramaRedactor.userFacingMessage(for: error)
            }
            FramaLog.warning(FramaLog.ui, "Paginated library load failed: \(FramaRedactor.userFacingMessage(for: error))")
        }
    }

    public func switchServer(to serverID: String) async {
        if isKidsModeActive || isSwitchingProfile {
            presentToast("儿童模式下已锁定媒体源，请先由家长验证退出儿童模式")
            return
        }
        // Issue `.serverSwitch` token BEFORE first `await` so rapid A->B switches NEVER invert order (`[C-P2-2]`)!
        let token = generationTracker.issue(for: .serverSwitch)
        _ = generationTracker.issue(for: .catalogLoad)
        _ = generationTracker.issue(for: .libraryBrowse)
        _ = generationTracker.issue(for: .personFilmography)
        _ = generationTracker.issue(for: .genreExploration)
        _ = generationTracker.issue(for: .searchQuery)
        _ = generationTracker.issue(for: .detailLoad)
        _ = generationTracker.issue(for: .seasonSwitch)
        _ = generationTracker.issue(for: .routeProbe)
        isPresentingCellularOriginalAlert = false
        pendingCellularPlaybackAction = nil
        pendingCellularPowerSavingAction = nil
        // Cleanly stop any active online stream (including minimized PiP) before Rust revokes its loopback relay (`[C9-P1-01, C9-P1-04]`)!
        if hasActivePlaybackSession,
           activeOfflinePlayingEntryID == nil,
           let playingServer = nowPlayingItem?.serverId,
           playingServer != serverID,
           playingServer != "local-files"
        {
            await stopAndClosePlayer()
            guard generationTracker.isCurrent(token, for: .serverSwitch) else { return }
        }

        activeServerID = serverID
        activeAuthContext = nil
        liveLibraryViews = []
        activeDetailItemID = nil
        loadingSeasonNumber = nil
        seasonLoadErrorBySeason.removeAll()
        selectedLibraryViewIDBySection.removeAll()
        liveLibraryPageItems = nil
        liveFavoritePageItems = nil
        favoriteNextStartIndex = 0
        favoriteTotalCount = 0
        isSearchingRemote = false
        remoteSearchResults = []
        commandPaletteRemoteResults = []
        selectedPersonFilter = nil
        livePersonCatalogItems = nil
        isLoadingPersonFilmography = false
        selectedExplorationGenre = nil
        isExploringGenreRemote = false
        exploredGenreItems = []
        libraryGenreFilter = nil
        libraryDecadeFilter = .all
        statusErrorMessage = nil
        requiresReauthenticationServerID = nil

        guard let descriptor = servers.first(where: { $0.id == serverID }) else { return }

        if descriptor.isLiveCoreAccount, let coreClient {
            // Remove stale live items belonging to previous live server before loading new one
            allItems.removeAll { $0.isLiveCoreItem && $0.serverId != serverID }
            do {
                try await coreClient.switchActiveServer(serverId: serverID)
                guard generationTracker.isCurrent(token, for: .serverSwitch) else { return }
                await reloadLiveServersAndHome()
                guard generationTracker.isCurrent(token, for: .serverSwitch) else { return }
                presentToast("已切换至「\(descriptor.name)」")
            } catch {
                guard generationTracker.isCurrent(token, for: .serverSwitch) else { return }
                statusErrorMessage = FramaRedactor.userFacingMessage(for: error)
                presentToast("连接服务器异常：\(FramaRedactor.userFacingMessage(for: error))")
            }
        } else {
            activeAuthContext = nil
            presentToast("已切换至「\(descriptor.name)」")
        }
    }

    @discardableResult
    public func connectLiveServer(
        kind: ServerKind,
        rawURL: String,
        username: String,
        secret: String,
        displayName: String?,
        rememberSecretForTvPairing: Bool = false
    ) async throws -> ServerProfile {
        if isKidsModeActive || isSwitchingProfile {
            throw CoreError.InvalidInput(detail: "儿童模式下禁止添加新服务器，请先退出儿童模式")
        }
        let normalizedURL = try ServerAddressExtractor.validateEndpoint(rawURL).get()
        guard let coreClient else {
            throw CoreError.InvalidInput(detail: "本地核心存储未就绪")
        }
        let created = try await coreClient.addAndLoginServer(
            kind: kind,
            serverURL: normalizedURL,
            username: username,
            passwordOrToken: secret,
            displayName: displayName?.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty == false ? displayName : nil,
            rememberSecretForTvPairing: rememberSecretForTvPairing
        )
        activeServerID = created.id
        preferencesStore.set(true, forKey: "frama.pref.hasConnectedLiveServer")
        if requiresReauthenticationServerID == created.id || reauthenticatingServerID != nil {
            requiresReauthenticationServerID = nil
            reauthenticatingServerID = nil
            statusErrorMessage = nil
        }
        await reloadLiveServersAndHome()
        presentToast("已连接「\(created.name)」")
        return created
    }

    public func removeConnectedServer(serverID: String) async {
        if isKidsModeActive || isSwitchingProfile {
            presentToast("儿童模式下已锁定服务器设置")
            return
        }
        guard let srv = servers.first(where: { $0.id == serverID }) else { return }
        if hasActivePlaybackSession && nowPlayingItem?.serverId == serverID {
            await stopAndClosePlayer()
        }
        if srv.isLiveCoreAccount, let coreClient {
            do {
                try await coreClient.removeServer(serverId: serverID)
                allItems.removeAll { $0.serverId == serverID }
                let prefix = "\(serverID)::"
                catalogIndexByKey = catalogIndexByKey.filter { !$0.key.hasPrefix(prefix) }
                if activeDetailItem?.serverId == serverID {
                    activeDetailItemID = nil
                }
                await reloadLiveServersAndHome()
                presentToast("已移除服务器「\(srv.name)」")
            } catch {
                presentToast(FramaRedactor.userFacingMessage(for: error))
            }
        } else {
            includeBuiltinShowcase = false
        }
    }

    public func addBackupRoute(serverID: String, label: String, rawURL: String) async throws {
        if isKidsModeActive || isSwitchingProfile {
            throw CoreError.InvalidInput(detail: "儿童模式下禁止修改服务器线路")
        }
        let cleanURL = try ServerAddressExtractor.validateEndpoint(rawURL).get()
        let trimmedLabel = label.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty ? "备用线路" : label
        lastRouteProbeTimestampByServer.removeValue(forKey: serverID)
        if let srv = servers.first(where: { $0.id == serverID }), srv.isLiveCoreAccount, let coreClient {
            let updated = try await coreClient.addServerEndpoint(serverId: serverID, label: trimmedLabel, rawURL: cleanURL)
            if let sIdx = servers.firstIndex(where: { $0.id == serverID }) {
                servers[sIdx].routes = updated.map { ep in
                    CinemaServerRoute(
                        id: "ep-\(ep.id)",
                        endpointDatabaseID: ep.id,
                        label: ep.label,
                        url: ep.baseUrl,
                        latencyMs: ep.lastLatencyMs.map(Int.init),
                        isSelected: ep.isActiveUrl
                    )
                }
            }
        } else if let sIdx = servers.firstIndex(where: { $0.id == serverID }) {
            servers[sIdx].routes.append(
                CinemaServerRoute(id: UUID().uuidString, label: trimmedLabel, url: cleanURL, latencyMs: 36, isSelected: false)
            )
        }
        presentToast("已添加备用线路「\(trimmedLabel)」")
    }

    public func removeBackupRoute(_ route: CinemaServerRoute, on serverID: String) async {
        guard !isKidsModeActive && !isSwitchingProfile else {
            presentToast("儿童模式下已锁定服务器线路设置")
            return
        }
        lastRouteProbeTimestampByServer.removeValue(forKey: serverID)
        if let dbID = route.endpointDatabaseID,
           let srv = servers.first(where: { $0.id == serverID }),
           srv.isLiveCoreAccount,
           let coreClient
        {
            if let updated = try? await coreClient.removeServerEndpoint(serverId: serverID, endpointId: dbID),
               let sIdx = servers.firstIndex(where: { $0.id == serverID })
            {
                servers[sIdx].routes = updated.map { ep in
                    CinemaServerRoute(
                        id: "ep-\(ep.id)",
                        endpointDatabaseID: ep.id,
                        label: ep.label,
                        url: ep.baseUrl,
                        latencyMs: ep.lastLatencyMs.map(Int.init),
                        isSelected: ep.isActiveUrl
                    )
                }
            }
            return
        }
        if let sIdx = servers.firstIndex(where: { $0.id == serverID }), servers[sIdx].routes.count > 1 {
            servers[sIdx].routes.removeAll { $0.id == route.id }
        }
    }

    public func probeActiveServerRoutes() async {
        await probeServerRoutes(for: routeManagementTargetServerID ?? activeServer?.id)
    }

    public func probeServerRoutes(for explicitServerID: String?) async {
        guard !isKidsModeActive && !isSwitchingProfile else {
            presentToast("儿童模式下已锁定服务器线路测速")
            return
        }
        guard let targetServerID = explicitServerID ?? activeServer?.id,
              let srv = servers.first(where: { $0.id == targetServerID })
        else { return }
        let expectedProfile = activeProfileID
        if let last = lastRouteProbeTimestampByServer[targetServerID], Date().timeIntervalSince(last) < 60 {
            let waitSec = max(1, 60 - Int(Date().timeIntervalSince(last)))
            presentToast("为避免触发服务器测速限流，请 \(waitSec) 秒后再试")
            return
        }
        let token = generationTracker.issue(for: .routeProbe)
        lastRouteProbeTimestampByServer[targetServerID] = Date()

        if srv.isLiveCoreAccount, let coreClient {
            do {
                let results = try await coreClient.probeServerEndpoints(serverId: targetServerID)
                let persistedEndpoints = (try? await coreClient.listServerEndpoints(serverId: targetServerID)) ?? []
                guard generationTracker.isCurrent(token, for: .routeProbe),
                      activeProfileID == expectedProfile
                else { return }
                if let idx = servers.firstIndex(where: { $0.id == targetServerID }) {
                    let previousRoutes = servers[idx].routes
                    let currentSelectedURL = previousRoutes.first(where: \.isSelected)?.url
                    servers[idx].routes = results.enumerated().map { offset, res in
                        let normalizedRes = res.baseUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/")).lowercased()
                        let matchedDBID = persistedEndpoints.first(where: {
                            $0.baseUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/")).lowercased() == normalizedRes
                        })?.id ?? previousRoutes.first(where: {
                            $0.url.trimmingCharacters(in: CharacterSet(charactersIn: "/")).lowercased() == normalizedRes
                        })?.endpointDatabaseID
                        return CinemaServerRoute(
                            id: matchedDBID.map { "ep-\($0)" } ?? "probe-\(offset)",
                            endpointDatabaseID: matchedDBID,
                            label: res.label.isEmpty ? "线路 \(offset + 1)" : res.label,
                            url: res.baseUrl,
                            latencyMs: res.latencyMs.map(Int.init),
                            isSelected: res.baseUrl == currentSelectedURL || (currentSelectedURL == nil && offset == 0)
                        )
                    }
                    servers[idx].latencyMs = servers[idx].routes.first(where: \.isSelected)?.latencyMs
                    servers[idx].lastProbeAt = Date()
                }
                presentToast("已完成全部候选线路测速")
            } catch {
                guard generationTracker.isCurrent(token, for: .routeProbe),
                      activeProfileID == expectedProfile
                else { return }
                presentToast(FramaRedactor.userFacingMessage(for: error))
            }
        } else {
            if let idx = servers.firstIndex(where: { $0.id == targetServerID }) {
                servers[idx].lastProbeAt = Date()
            }
            presentToast("内置体验片库就绪")
        }
    }

    public func selectRoute(_ route: CinemaServerRoute, on serverID: String) async {
        guard !isKidsModeActive && !isSwitchingProfile else {
            presentToast("儿童模式下已锁定服务器线路切换")
            return
        }
        guard servers.contains(where: { $0.id == serverID }) else { return }
        if servers.first(where: { $0.id == serverID })?.isLiveCoreAccount == true, let coreClient {
            do {
                _ = try await coreClient.selectServerEndpoint(serverId: serverID, rawURL: route.url)
            } catch {
                presentToast("切换线路失败：\(FramaRedactor.userFacingMessage(for: error))")
                return
            }
        }
        // Re-lookup index by stable `serverID` AFTER await to prevent out-of-bounds crash!
        guard let refreshedIndex = servers.firstIndex(where: { $0.id == serverID }) else { return }
        for rIdx in servers[refreshedIndex].routes.indices {
            servers[refreshedIndex].routes[rIdx].isSelected = (servers[refreshedIndex].routes[rIdx].id == route.id)
        }
        servers[refreshedIndex].latencyMs = route.latencyMs
        if isPresentingPlayer, case .failed = playerEngine.state, nowPlayingItem?.serverId == serverID {
            shouldAutoRetryPlaybackAfterRouteSwitch = true
        }
        presentToast("已切换至「\(route.label)」")
    }

    // MARK: - Live Detail, Multi-Season, Cast Filmography & User Mutations

    public func openDetail(for rawItem: CinemaCatalogItem) {
        if isKidsModeActive && !rawItem.isKidsFriendly {
            presentToast("儿童模式已过滤该内容")
            return
        }
        // If user clicked an Episode resume card's "选集/详情" caption, navigate cleanly to its parent Series!
        var item = rawItem
        if rawItem.isEpisodeResumeCard, let parentSeriesID = rawItem.seriesId, !parentSeriesID.isEmpty {
            let parentKey = Self.catalogKey(serverID: rawItem.serverId, itemID: parentSeriesID)
            if let existingSeries = catalogIndexByKey[parentKey] ?? allItems.first(where: { $0.id == parentSeriesID && $0.serverId == rawItem.serverId }) {
                item = existingSeries
            } else {
                var synthesizedSeries = rawItem
                synthesizedSeries = CinemaCatalogItem(
                    id: parentSeriesID,
                    serverId: rawItem.serverId,
                    isLiveCoreItem: rawItem.isLiveCoreItem,
                    kind: .series,
                    seriesId: parentSeriesID,
                    isEpisodeResumeCard: false,
                    title: rawItem.title,
                    overview: rawItem.overview,
                    year: rawItem.year,
                    communityRating: rawItem.communityRating,
                    contentRating: rawItem.contentRating,
                    isKidsFriendly: rawItem.isKidsFriendly,
                    genres: rawItem.genres,
                    durationSec: rawItem.durationSec,
                    resumePositionSec: rawItem.resumePositionSec,
                    resumeEpisodeLabel: rawItem.resumeEpisodeLabel,
                    isWatched: rawItem.isWatched,
                    isFavorite: rawItem.isFavorite,
                    posterArtwork: rawItem.posterArtwork,
                    backdropArtwork: rawItem.backdropArtwork,
                    hdrBadge: rawItem.hdrBadge,
                    sources: rawItem.sources
                )
                item = synthesizedSeries
            }
        }

        registerCatalogItems([item])
        activeDetailItemID = item.id
        loadingSeasonNumber = nil
        seasonLoadErrorBySeason.removeAll()
        let preferredEp = preferredResumeEpisode(for: item)
        selectedDetailSeason = preferredEp?.seasonNumber ?? item.sortedSeasonNumbers.first ?? 1
        selectedDetailSourceID = item.sources.first?.id
        let initialSeasonGen = generationTracker.current(for: .seasonSwitch)

        // If invoked from ⌘K while fullscreen player is presented, clear outgoing playing state SYNCHRONOUSLY
        // so rapid re-entry into playback NEVER gets wiped by a delayed async `stopAndClosePlayer()` (`[C-P1-04]`)!
        if isPresentingPlayer {
            let closingGen = resetPresentingPlayerStateSynchronously()
            Task { @MainActor [weak self] in
                guard let self, self.generationTracker.isCurrent(closingGen, for: .playbackLaunch) else { return }
                await self.playerEngine.shutdownAsync()
                await self.playbackEventQueue.flushAndWait()
            }
        }

        guard item.isLiveCoreItem, let coreClient else { return }
        let expectedProfile = activeProfileID
        let expectedServer = item.serverId
        let targetItemID = item.id
        let token = generationTracker.issue(for: .detailLoad)
        isLoadingDetail = true

        Task {
            defer {
                if self.generationTracker.isCurrent(token, for: .detailLoad) {
                    self.isLoadingDetail = false
                }
            }
            do {
                let detail = try await coreClient.itemDetail(itemId: targetItemID)
                guard self.generationTracker.isCurrent(token, for: .detailLoad),
                      self.activeProfileID == expectedProfile,
                      self.activeServerID == expectedServer,
                      self.activeDetailItemID == targetItemID
                else { return }

                var fetchedSeasonDescs: [CinemaSeasonDescriptor] = []
                var fetchedSeasonsMap: [Int: [CinemaEpisodeDescriptor]] = [:]
                var resolvedFirstSeasonNumber: Int?
                let isSeries = detail.itemType.lowercased().contains("series")
                if isSeries {
                    let rawSeasons = (try? await coreClient.seasons(seriesId: targetItemID)) ?? []
                    fetchedSeasonDescs = rawSeasons.enumerated().map { offset, s in
                        let num = Int(s.seasonNumber ?? UInt32(offset + 1))
                        return CinemaSeasonDescriptor(id: s.id, seasonNumber: num, title: s.title)
                    }
                    let desiredSeasonNum = Self.parseExplicitSeasonAndEpisodeCode(item.resumeEpisodeLabel)?.season
                    let preferredSeason = desiredSeasonNum.flatMap { num in
                        fetchedSeasonDescs.first(where: { $0.seasonNumber == num })
                    } ?? fetchedSeasonDescs.first(where: { $0.seasonNumber > 0 }) ?? fetchedSeasonDescs.first
                    if let targetSeason = preferredSeason {
                        let rawEps = (try? await coreClient.episodes(seriesId: targetItemID, seasonId: targetSeason.id)) ?? []
                        fetchedSeasonsMap[targetSeason.seasonNumber] = Self.mapLiveEpisodes(rawEps, seriesID: targetItemID, fallbackSeason: targetSeason.seasonNumber)
                        resolvedFirstSeasonNumber = targetSeason.seasonNumber
                    }
                }

                guard self.generationTracker.isCurrent(token, for: .detailLoad),
                      self.activeProfileID == expectedProfile,
                      self.activeServerID == expectedServer,
                      self.activeDetailItemID == targetItemID
                else { return }

                if let firstNum = resolvedFirstSeasonNumber,
                   self.generationTracker.current(for: .seasonSwitch) == initialSeasonGen
                {
                    self.selectedDetailSeason = firstNum
                }

                var updatedSnapshot: CinemaCatalogItem?
                self.mutateCatalogItemEverywhere(itemID: targetItemID, serverID: expectedServer) { target in
                    self.applyLiveItemDetail(
                        detail,
                        seasonDescs: fetchedSeasonDescs,
                        seasonsMap: fetchedSeasonsMap,
                        into: &target
                    )
                    updatedSnapshot = target
                }
                if self.isKidsModeActive, let snap = updatedSnapshot, !snap.isKidsFriendly {
                    self.activeDetailItemID = nil
                    self.presentToast("儿童模式已过滤该内容")
                    return
                }
                self.selectedDetailSourceID = detail.preferredMediaSourceId ?? updatedSnapshot?.sources.first?.id
            } catch {
                guard self.generationTracker.isCurrent(token, for: .detailLoad) else { return }
                if Self.isAuthExpiredError(error) {
                    self.requiresReauthenticationServerID = expectedServer
                    self.statusErrorMessage = FramaRedactor.userFacingMessage(for: error)
                }
                self.presentToast("读取详情失败：\(FramaRedactor.userFacingMessage(for: error))")
            }
        }
    }

    public func selectSeason(_ seasonNumber: Int, forceReload: Bool = false) {
        let token = generationTracker.issue(for: .seasonSwitch)
        selectedDetailSeason = seasonNumber
        seasonLoadErrorBySeason.removeValue(forKey: seasonNumber)

        let targetItem = isPresentingPlayer ? (nowPlayingItem ?? activeDetailItem) : (activeDetailItem ?? nowPlayingItem)
        guard let item = targetItem,
              item.isLiveCoreItem,
              (forceReload || item.seasons[seasonNumber] == nil),
              let seasonDesc = item.seasonDescriptors.first(where: { $0.seasonNumber == seasonNumber }),
              let coreClient
        else {
            loadingSeasonNumber = nil
            return
        }

        let expectedProfile = activeProfileID
        let expectedServer = item.serverId
        let seriesID = item.id
        loadingSeasonNumber = seasonNumber
        Task {
            defer {
                if self.generationTracker.isCurrent(token, for: .seasonSwitch) {
                    self.loadingSeasonNumber = nil
                }
            }
            do {
                let rawEps = try await coreClient.episodes(seriesId: seriesID, seasonId: seasonDesc.id)
                guard self.generationTracker.isCurrent(token, for: .seasonSwitch),
                      self.activeProfileID == expectedProfile,
                      self.activeServerID == expectedServer
                else { return }
                let mappedEps = Self.mapLiveEpisodes(rawEps, seriesID: seriesID, fallbackSeason: seasonNumber)
                self.mutateCatalogItemEverywhere(itemID: seriesID, serverID: expectedServer) { target in
                    target.seasons[seasonNumber] = mappedEps
                }
            } catch {
                guard self.generationTracker.isCurrent(token, for: .seasonSwitch) else { return }
                let userMsg = FramaRedactor.userFacingMessage(for: error)
                if Self.isAuthExpiredError(error) {
                    self.requiresReauthenticationServerID = expectedServer
                    self.statusErrorMessage = userMsg
                }
                self.seasonLoadErrorBySeason[seasonNumber] = userMsg
                FramaLog.warning(FramaLog.ui, "Load season episodes failed: \(error.localizedDescription)")
            }
        }
    }

    /// Opens a native Person Filmography sheet preserving the current detail screen and navigation stack (`[R11-A-P1-05]`).
    public func openPersonFilmography(_ member: CinemaCastMember) {
        activePersonFilmographyMember = member
        selectedPersonFilter = member
        livePersonCatalogItems = nil

        guard let srv = activeServer, srv.isLiveCoreAccount, let coreClient else {
            isLoadingPersonFilmography = false
            return
        }
        let token = generationTracker.issue(for: .personFilmography)
        let expectedProfile = activeProfileID
        let expectedServer = srv.id
        isLoadingPersonFilmography = true
        Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                if self.generationTracker.isCurrent(token, for: .personFilmography) {
                    self.isLoadingPersonFilmography = false
                }
            }
            do {
                let cards = try await coreClient.personItems(personId: member.id, personName: member.name)
                guard self.generationTracker.isCurrent(token, for: .personFilmography),
                      self.activeProfileID == expectedProfile,
                      self.activeServerID == expectedServer
                else { return }
                let mapped = cards.map { self.mapLiveCard($0, serverID: expectedServer) }
                self.registerCatalogItems(mapped)
                self.livePersonCatalogItems = self.isKidsModeActive ? mapped.filter(\.isKidsFriendly) : mapped
            } catch {
                guard self.generationTracker.isCurrent(token, for: .personFilmography) else { return }
                FramaLog.warning(FramaLog.ui, "Load person filmography failed: \(error.localizedDescription)")
            }
        }
    }

    public func dismissPersonFilmography() {
        activePersonFilmographyMember = nil
        selectedPersonFilter = nil
        livePersonCatalogItems = nil
        isLoadingPersonFilmography = false
    }

    public func personFilmographyItems(for member: CinemaCastMember) -> [CinemaCatalogItem] {
        if let live = livePersonCatalogItems {
            return isKidsModeActive ? live.filter(\.isKidsFriendly) : live
        }
        return visibleItems.filter { item in
            item.cast.contains { $0.id == member.id || $0.name == member.name }
        }
    }

    public func filterByCastMember(_ member: CinemaCastMember) {
        libraryFilter = .all
        libraryGenreFilter = nil
        libraryDecadeFilter = .all
        selectedPersonFilter = member
        livePersonCatalogItems = nil
        activeDetailItemID = nil
        selectedSection = .movies

        guard let srv = activeServer, srv.isLiveCoreAccount, let coreClient else {
            isLoadingPersonFilmography = false
            return
        }
        // Dedicated `.personFilmography` domain (`[A12-P1-02]`): NEVER shares generation counter with `CinemaLibraryView.task` `.libraryBrowse`!
        let token = generationTracker.issue(for: .personFilmography)
        let expectedProfile = activeProfileID
        let expectedServer = srv.id
        isLoadingPersonFilmography = true
        Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                if self.generationTracker.isCurrent(token, for: .personFilmography) {
                    self.isLoadingPersonFilmography = false
                }
            }
            do {
                let cards = try await coreClient.personItems(personId: member.id, personName: member.name)
                guard self.generationTracker.isCurrent(token, for: .personFilmography),
                      self.activeProfileID == expectedProfile,
                      self.activeServerID == expectedServer,
                      self.selectedPersonFilter?.id == member.id
                else { return }
                let mapped = cards.map { self.mapLiveCard($0, serverID: expectedServer) }
                self.registerCatalogItems(mapped)
                self.livePersonCatalogItems = mapped
            } catch {
                guard self.generationTracker.isCurrent(token, for: .personFilmography) else { return }
                if Self.isAuthExpiredError(error) {
                    self.requiresReauthenticationServerID = expectedServer
                    self.statusErrorMessage = FramaRedactor.userFacingMessage(for: error)
                }
                self.livePersonCatalogItems = []
            }
        }
    }

    public func clearCastFilter() {
        _ = generationTracker.issue(for: .personFilmography)
        isLoadingPersonFilmography = false
        selectedPersonFilter = nil
        livePersonCatalogItems = nil
    }

    public var computedExplorationGenreItems: [CinemaCatalogItem] {
        guard let chosen = selectedExplorationGenre?.trimmingCharacters(in: .whitespacesAndNewlines),
              !chosen.isEmpty
        else { return [] }
        var combined = visibleItems.filter { item in
            !item.isEpisodeResumeCard && item.genres.contains { $0.localizedCaseInsensitiveContains(chosen) }
        }
        for remote in exploredGenreItems where remote.serverId == activeServerID && !combined.contains(where: { $0.id == remote.id }) {
            if !isKidsModeActive || remote.isKidsFriendly {
                combined.append(remote)
            }
        }
        return combined
    }

    public func selectExplorationGenre(_ genre: String?) {
        let trimmed = genre?.trimmingCharacters(in: .whitespacesAndNewlines)
        if trimmed == nil || trimmed?.isEmpty == true || selectedExplorationGenre == trimmed {
            _ = generationTracker.issue(for: .genreExploration)
            selectedExplorationGenre = nil
            isExploringGenreRemote = false
            exploredGenreItems = []
            return
        }
        let chosen = trimmed!
        selectedExplorationGenre = chosen
        exploredGenreItems = []
        searchQuery = ""

        guard let srv = activeServer, srv.isLiveCoreAccount, let coreClient else {
            isExploringGenreRemote = false
            return
        }
        let token = generationTracker.issue(for: .genreExploration)
        let expectedProfile = activeProfileID
        let expectedServer = srv.id
        isExploringGenreRemote = true
        Task { @MainActor [weak self] in
            guard let self else { return }
            defer {
                if self.generationTracker.isCurrent(token, for: .genreExploration) {
                    self.isExploringGenreRemote = false
                }
            }
            do {
                let paged = try await coreClient.libraryItems(
                    query: LibraryQuery(
                        parentId: "",
                        startIndex: 0,
                        limit: 48,
                        sortBy: "CommunityRating,SortName",
                        sortOrder: "Descending",
                        includeItemTypes: "Movie,Series",
                        filters: nil,
                        minYear: nil,
                        maxYear: nil,
                        genre: chosen
                    )
                )
                guard self.generationTracker.isCurrent(token, for: .genreExploration),
                      self.activeProfileID == expectedProfile,
                      self.activeServerID == expectedServer,
                      self.selectedExplorationGenre == chosen
                else { return }
                let mapped = paged.items.map { self.mapLiveCard($0, serverID: expectedServer) }
                self.registerCatalogItems(mapped)
                self.exploredGenreItems = mapped.filter { !self.isKidsModeActive || $0.isKidsFriendly }
            } catch {
                guard self.generationTracker.isCurrent(token, for: .genreExploration) else { return }
                if Self.isAuthExpiredError(error) {
                    self.requiresReauthenticationServerID = expectedServer
                    self.statusErrorMessage = FramaRedactor.userFacingMessage(for: error)
                }
            }
        }
    }

    public func recordSearchCommit(_ rawQuery: String) {
        let trimmed = rawQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        searchDebounceTask?.cancel()
        var list = searchHistoryByProfile[activeProfileID] ?? []
        list.removeAll { $0.caseInsensitiveCompare(trimmed) == .orderedSame }
        list.insert(trimmed, at: 0)
        searchHistoryByProfile[activeProfileID] = Array(list.prefix(8))

        Task {
            await performLiveRemoteSearch(keyword: trimmed)
        }
    }

    private func performLiveRemoteSearch(keyword: String) async {
        let trimmed = keyword.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, let srv = activeServer, srv.isLiveCoreAccount, let coreClient else {
            isSearchingRemote = false
            return
        }
        let expectedProfile = activeProfileID
        let expectedServer = srv.id
        let token = generationTracker.issue(for: .searchQuery)
        isSearchingRemote = true
        defer {
            if generationTracker.isCurrent(token, for: .searchQuery) {
                isSearchingRemote = false
            }
        }
        do {
            let cards = try await coreClient.searchItems(keyword: trimmed)
            guard generationTracker.isCurrent(token, for: .searchQuery),
                  activeProfileID == expectedProfile,
                  activeServerID == expectedServer,
                  searchQuery.trimmingCharacters(in: .whitespacesAndNewlines) == trimmed
            else { return }
            let mapped = cards.map { mapLiveCard($0, serverID: expectedServer) }
            registerCatalogItems(mapped)
            remoteSearchResults = mapped.filter { !self.isKidsModeActive || $0.isKidsFriendly }
        } catch {
            guard generationTracker.isCurrent(token, for: .searchQuery) else { return }
            let userMsg = FramaRedactor.userFacingMessage(for: error)
            if Self.isAuthExpiredError(error) {
                requiresReauthenticationServerID = expectedServer
                statusErrorMessage = userMsg
            }
            presentToast("搜索失败：\(userMsg)")
        }
    }

    /// Dedicated `⌘K` Spotlight remote search that never mutates the main Search page's `searchQuery`!
    public func searchForCommandPalette(_ rawQuery: String) {
        commandPaletteSearchTask?.cancel()
        let trimmed = rawQuery.trimmingCharacters(in: .whitespacesAndNewlines)
        guard Self.shouldTriggerRemoteSearch(trimmed), let srv = activeServer, srv.isLiveCoreAccount, let coreClient else {
            commandPaletteRemoteResults = []
            return
        }
        let expectedProfile = activeProfileID
        let expectedServer = srv.id
        commandPaletteSearchTask = Task { @MainActor [weak self] in
            guard let self else { return }
            if let cards = try? await coreClient.searchItems(keyword: trimmed, limit: 18),
               !Task.isCancelled,
               self.activeProfileID == expectedProfile,
               self.activeServerID == expectedServer
            {
                let mapped = cards.map { self.mapLiveCard($0, serverID: expectedServer) }
                self.registerCatalogItems(mapped)
                self.commandPaletteRemoteResults = mapped.filter { !self.isKidsModeActive || $0.isKidsFriendly }
            }
        }
    }

    public func clearSearchHistoryForActiveProfile() {
        searchHistoryByProfile[activeProfileID] = []
    }

    public func toggleFavorite(itemID: String) {
        let key = Self.catalogKey(serverID: activeServerID, itemID: itemID)
        guard let item = catalogIndexByKey[key]
            ?? allItems.first(where: { $0.id == itemID && $0.serverId == activeServerID })
            ?? allItems.first(where: { $0.id == itemID })
        else { return }
        if item.isLiveCoreItem && isReusingParentServerInKidsMode {
            presentToast("儿童模式下不可修改家庭媒体库收藏列表")
            return
        }
        let expectedServer = item.serverId
        let newState = !item.isFavorite
        mutateCatalogItemEverywhere(itemID: itemID, serverID: expectedServer) { target in
            target.isFavorite = newState
        }

        let shouldWriteBackToServer = item.isLiveCoreItem && expectedServer == activeServerID && !isReusingParentServerInKidsMode
        if shouldWriteBackToServer, let coreClient {
            Task { try? await coreClient.setItemFavorite(itemId: itemID, favorite: newState) }
        }
        presentToast(newState ? "已加入我的收藏" : "已移出收藏")
    }

    public func toggleWatched(itemID: String) {
        let key = Self.catalogKey(serverID: activeServerID, itemID: itemID)
        guard let item = catalogIndexByKey[key]
            ?? allItems.first(where: { $0.id == itemID && $0.serverId == activeServerID })
            ?? allItems.first(where: { $0.id == itemID })
        else { return }
        if item.isLiveCoreItem && isReusingParentServerInKidsMode {
            presentToast("儿童模式下不可修改家庭媒体库观看标记")
            return
        }
        let expectedServer = item.serverId
        let previousWatched = item.isWatched
        let previousResume = item.resumePositionSec
        let nextWatched = !previousWatched

        mutateCatalogItemEverywhere(itemID: itemID, serverID: expectedServer) { target in
            target.isWatched = nextWatched
            target.resumePositionSec = nextWatched ? target.durationSec : 0
        }
        let shouldWriteBack = item.isLiveCoreItem && expectedServer == activeServerID && !isReusingParentServerInKidsMode
        if shouldWriteBack, let coreClient {
            Task { try? await coreClient.setItemPlayed(itemId: itemID, played: nextWatched) }
        }

        presentToast(
            nextWatched ? "已标记为已看" : "已标记为未看",
            actionTitle: "撤销"
        ) { [weak self] in
            guard let self else { return }
            self.mutateCatalogItemEverywhere(itemID: itemID, serverID: expectedServer) { target in
                target.isWatched = previousWatched
                target.resumePositionSec = previousResume
            }
            if shouldWriteBack, self.activeServerID == expectedServer, let coreClient = self.coreClient {
                Task { try? await coreClient.setItemPlayed(itemId: itemID, played: previousWatched) }
            }
        }
    }

    public func toggleEpisodeWatched(seriesID: String, seasonNumber: Int, episodeID: String) {
        let key = Self.catalogKey(serverID: activeServerID, itemID: seriesID)
        guard let item = catalogIndexByKey[key] ?? allItems.first(where: { $0.id == seriesID }),
              let eps = item.seasons[seasonNumber],
              let eIdx = eps.firstIndex(where: { $0.id == episodeID })
        else { return }
        if item.isLiveCoreItem && isReusingParentServerInKidsMode {
            presentToast("儿童模式下不可修改家庭媒体库观看标记")
            return
        }
        let next = !eps[eIdx].isPlayed
        mutateCatalogItemEverywhere(itemID: seriesID, serverID: item.serverId) { target in
            if var list = target.seasons[seasonNumber],
               let idx = list.firstIndex(where: { $0.id == episodeID })
            {
                list[idx].isPlayed = next
                list[idx].watchedSec = next ? list[idx].durationSec : 0
                target.seasons[seasonNumber] = list
            }
        }
        if item.isLiveCoreItem, item.serverId == activeServerID, !isReusingParentServerInKidsMode, let coreClient {
            Task { try? await coreClient.setItemPlayed(itemId: episodeID, played: next) }
        }
        presentToast(next ? "已将该集标为已看" : "已将该集标为未看")
    }

    public func downloadWholeSeasonToOfflineCache(item: CinemaCatalogItem, seasonNumber: Int) {
        if isKidsModeActive && !item.isKidsFriendly {
            presentToast("儿童模式无法缓存该剧集")
            return
        }
        let episodes = item.seasons[seasonNumber] ?? []
        guard !episodes.isEmpty else {
            presentToast("当前季暂无可缓存分集")
            return
        }
        let uncachedEpisodes = episodes.filter { ep in
            !offlineManager.isDownloaded(
                serverId: item.serverId,
                itemId: item.id,
                episodeId: ep.id,
                profileId: activeProfileID,
                isKidsMode: isKidsModeActive
            )
        }
        guard !uncachedEpisodes.isEmpty else {
            presentToast("第 \(seasonNumber) 季全部剧集均已离线缓存")
            return
        }
        // Probe & enqueue first episode before fanning out so an unsupported server container NEVER spams N error toasts (`[A8-P1-07]`)!
        if !(item.isLiveCoreItem && coreClient != nil) {
            let firstOK = enqueueBuiltinShowcaseDownloadSynchronously(
                item: item,
                episode: uncachedEpisodes[0],
                silentSuccessToast: uncachedEpisodes.count > 1
            )
            guard firstOK else { return }
            if uncachedEpisodes.count > 1 {
                for ep in uncachedEpisodes.dropFirst() {
                    _ = enqueueBuiltinShowcaseDownloadSynchronously(item: item, episode: ep, silentSuccessToast: true)
                }
                presentToast("已将第 \(seasonNumber) 季共 \(uncachedEpisodes.count) 集离线缓存到本地")
            }
            return
        }
        Task { @MainActor in
            let firstOK = await enqueueSingleOfflineDownload(item: item, episode: uncachedEpisodes[0], silentSuccessToast: uncachedEpisodes.count > 1)
            guard firstOK else { return }
            if uncachedEpisodes.count > 1 {
                presentToast("已将第 \(seasonNumber) 季共 \(uncachedEpisodes.count) 集加入离线缓存队列")
                for ep in uncachedEpisodes.dropFirst() {
                    _ = await enqueueSingleOfflineDownload(item: item, episode: ep, silentSuccessToast: true)
                }
            }
        }
    }

    public func downloadToOfflineCache(
        item: CinemaCatalogItem,
        episode: CinemaEpisodeDescriptor? = nil,
        bypassWifiOnlyGuard: Bool = false
    ) {
        if isKidsModeActive && !item.isKidsFriendly {
            presentToast("儿童模式无法缓存该影片")
            return
        }
        if !(item.isLiveCoreItem && coreClient != nil) {
            _ = enqueueBuiltinShowcaseDownloadSynchronously(item: item, episode: episode, silentSuccessToast: false)
            return
        }
        Task { @MainActor in
            _ = await enqueueSingleOfflineDownload(
                item: item,
                episode: episode,
                silentSuccessToast: false,
                bypassWifiOnlyGuard: bypassWifiOnlyGuard
            )
        }
    }

    @discardableResult
    private func enqueueBuiltinShowcaseDownloadSynchronously(
        item: CinemaCatalogItem,
        episode: CinemaEpisodeDescriptor?,
        silentSuccessToast: Bool
    ) -> Bool {
        if isKidsModeActive && !item.isKidsFriendly {
            presentToast("儿童模式无法缓存该影片")
            return false
        }
        let showcaseEpisode: CinemaEpisodeDescriptor? = episode ?? {
            guard item.kind == .series else { return nil }
            let list = item.seasons[selectedDetailSeason] ?? item.seasons[item.sortedSeasonNumbers.first ?? 1] ?? []
            return list.first(where: { !$0.isPlayed }) ?? list.first
        }()
        guard let sampleURL = try? ensurePlayableShowcaseHDRSample(),
              offlineManager.enqueueDownload(
                  item: item,
                  episode: showcaseEpisode,
                  profileId: activeProfileID,
                  isKidsMode: isKidsModeActive,
                  resolvedStreamURL: sampleURL
              ) != nil
        else {
            presentToast("当前空间无法缓存该影片")
            return false
        }
        if !silentSuccessToast {
            presentToast("已离线缓存「\(item.title)」到本地")
        }
        return true
    }

    @discardableResult
    private func enqueueSingleOfflineDownload(
        item: CinemaCatalogItem,
        episode: CinemaEpisodeDescriptor?,
        silentSuccessToast: Bool,
        bypassWifiOnlyGuard: Bool = false
    ) async -> Bool {
        if isKidsModeActive && !item.isKidsFriendly {
            presentToast("儿童模式无法缓存该影片")
            return false
        }
        if item.isLiveCoreItem, let coreClient {
            let expectedProfile = activeProfileID
            let expectedServer = item.serverId
            let explicitSourceID = (item.kind == .movie || episode != nil) ? selectedDetailSourceID : nil
            do {
                var resolvedEp = episode
                let seriesContainerID = item.isEpisodeResumeCard ? (item.seriesId ?? item.id) : item.id
                if item.isEpisodeResumeCard && resolvedEp == nil {
                    let parsed = Self.parseSeasonAndEpisodeCode(item.resumeEpisodeLabel)
                    resolvedEp = CinemaEpisodeDescriptor(
                        id: item.id,
                        seriesId: seriesContainerID,
                        seasonNumber: parsed.season,
                        episodeNumber: parsed.episode,
                        title: item.resumeEpisodeLabel ?? item.title,
                        overview: item.overview,
                        durationSec: item.durationSec,
                        watchedSec: item.resumePositionSec,
                        isPlayed: item.isWatched,
                        stillArtwork: item.backdropArtwork
                    )
                } else if item.kind == .series && resolvedEp == nil {
                    let cachedSeason = item.seasons[selectedDetailSeason]
                        ?? item.seasons[item.sortedSeasonNumbers.first ?? 1]
                        ?? []
                    if let foundEp = cachedSeason.first(where: { !$0.isPlayed }) ?? cachedSeason.first {
                        resolvedEp = foundEp
                    } else {
                        let rawSeasons = try await coreClient.seasons(seriesId: seriesContainerID)
                        if let firstSeason = rawSeasons.first {
                            let sNum = Int(firstSeason.seasonNumber ?? 1)
                            let rawEps = try await coreClient.episodes(seriesId: seriesContainerID, seasonId: firstSeason.id)
                            let mappedEps = Self.mapLiveEpisodes(rawEps, seriesID: seriesContainerID, fallbackSeason: sNum)
                            self.mutateCatalogItemEverywhere(itemID: seriesContainerID, serverID: expectedServer) { target in
                                target.seasons[sNum] = mappedEps
                            }
                            resolvedEp = mappedEps.first(where: { !$0.isPlayed }) ?? mappedEps.first
                        }
                    }
                    guard resolvedEp != nil else {
                        self.presentToast("未在该剧集中找到可缓存的分集")
                        return false
                    }
                }

                let targetID = resolvedEp?.id ?? item.id
                let validSource: String?
                if item.kind == .series {
                    if let curEp = self.nowPlayingEpisode, curEp.id == resolvedEp?.id {
                        validSource = self.nowPlayingSource?.id
                    } else {
                        validSource = nil
                    }
                } else {
                    validSource = item.sources.contains(where: { $0.id == explicitSourceID }) ? explicitSourceID : nil
                }
                let plan = try await coreClient.resolveAppleOfflineDownload(
                    itemId: targetID,
                    mediaSourceId: validSource,
                    requireAvplayerCompatible: Self.requiresAVPlayerContainerCompatibility,
                    expectedServerId: expectedServer
                )
                guard self.activeProfileID == expectedProfile, plan.serverId == expectedServer else {
                    await coreClient.revokePlaybackRelay(clientSessionId: plan.clientSessionId)
                    return false
                }
                guard let relayStr = plan.relayStreamUrl, let relayURL = URL(string: relayStr) else {
                    await coreClient.revokePlaybackRelay(clientSessionId: plan.clientSessionId)
                    self.presentToast("离线缓存已中止：本地安全回环中继不可用")
                    return false
                }
                let extSubSpecs: [(label: String, language: String?, url: URL)] = plan.externalSubtitles.compactMap { sub in
                    guard let uStr = sub.relayUrl, let u = URL(string: uStr) else { return nil }
                    return (label: sub.label, language: sub.language, url: u)
                }
                let matchedContainer = plan.mediaSources.first(where: { $0.id == plan.mediaSourceId })?.container
                let sessionToRevoke = plan.clientSessionId
                var canonicalItem = item
                if item.isEpisodeResumeCard {
                    canonicalItem = CinemaCatalogItem(
                        id: seriesContainerID,
                        serverId: expectedServer,
                        isLiveCoreItem: true,
                        kind: .series,
                        seriesId: seriesContainerID,
                        isEpisodeResumeCard: false,
                        title: item.title,
                        overview: item.overview,
                        year: item.year,
                        communityRating: item.communityRating,
                        contentRating: item.contentRating,
                        isKidsFriendly: item.isKidsFriendly,
                        genres: item.genres,
                        durationSec: item.durationSec,
                        posterArtwork: item.posterArtwork,
                        backdropArtwork: item.backdropArtwork,
                        hdrBadge: item.hdrBadge,
                        sources: item.sources
                    )
                }
                let outcome = self.offlineManager.enqueueDownloadWithOutcome(
                    item: canonicalItem,
                    episode: resolvedEp,
                    profileId: expectedProfile,
                    isKidsMode: self.isKidsModeActive,
                    resolvedStreamURL: relayURL,
                    preferredContainerExt: matchedContainer,
                    mediaSourceId: plan.mediaSourceId,
                    externalSubtitles: extSubSpecs,
                    httpHeaders: [:],
                    bypassWifiOnlyGuard: bypassWifiOnlyGuard
                ) {
                    await coreClient.revokePlaybackRelay(clientSessionId: sessionToRevoke)
                }
                switch outcome {
                case .started:
                    if !silentSuccessToast {
                        let label = resolvedEp.map { "\(item.title) · \($0.codeLabel)" } ?? item.title
                        self.presentToast("已开始后台离线缓存「\(label)」")
                    }
                    return true
                case .pausedOnCellular:
                    self.presentToast("当前处于蜂窝网络，已按仅 Wi-Fi 策略挂起缓存任务")
                    return false
                case .rejectedHLSStream:
                    self.presentToast("当前版本为实时 HLS 分片流，请切换 MP4/MKV 直连版本后再离线缓存")
                    return false
                case .rejectedUnsupportedContainerOnIOS(let container):
                    self.presentToast("当前片源为 \(container) 封装且服务器未开启转封装，如需离线缓存请在服务端开启转封装或提供 MP4 版本")
                    return false
                case .rejectedByKidsGate:
                    self.presentToast("儿童模式无法缓存该影片")
                    return false
                case .failedLocalCopy:
                    self.presentToast("离线缓存文件写入失败")
                    return false
                }
            } catch {
                self.presentToast("离线缓存启动失败：\(FramaRedactor.userFacingMessage(for: error))")
                return false
            }
        }

        return enqueueBuiltinShowcaseDownloadSynchronously(
            item: item,
            episode: episode,
            silentSuccessToast: silentSuccessToast
        )
    }

    public func retryOfflineDownload(_ entry: OfflineDownloadEntry, bypassWifiOnlyGuard: Bool = false) {
        let key = Self.catalogKey(serverID: entry.serverId, itemID: entry.itemId)
        let baseItem: CinemaCatalogItem
        if let indexed = catalogIndexByKey[key] ?? visibleItems.first(where: { $0.id == entry.itemId && $0.serverId == entry.serverId }) {
            baseItem = indexed
        } else {
            let isLive = liveServerProfiles.contains(where: { $0.id == entry.serverId })
            baseItem = CinemaCatalogItem(
                id: entry.itemId,
                serverId: entry.serverId,
                isLiveCoreItem: isLive,
                kind: entry.mediaKind,
                title: entry.title,
                overview: entry.subtitle,
                year: Calendar.current.component(.year, from: entry.createdAt),
                communityRating: 9.0,
                contentRating: entry.isKidsFriendly ? "G" : "PG-13",
                isKidsFriendly: entry.isKidsFriendly,
                genres: [],
                durationSec: max(1800, entry.durationSec),
                resumePositionSec: entry.watchedSec,
                posterArtwork: entry.posterArtwork,
                backdropArtwork: entry.backdropArtwork,
                hdrBadge: entry.qualityBadge,
                sources: []
            )
        }
        let targetEp: CinemaEpisodeDescriptor? = entry.episodeId.map { epID in
            if let loaded = baseItem.seasons.values.flatMap({ $0 }).first(where: { $0.id == epID }) {
                return loaded
            }
            let parsedCodes = Self.parseSeasonAndEpisodeCode(entry.episodeCodeLabel)
            return CinemaEpisodeDescriptor(
                id: epID,
                seriesId: entry.itemId,
                seasonNumber: parsedCodes.season,
                episodeNumber: parsedCodes.episode,
                title: entry.subtitle,
                overview: "",
                durationSec: max(1800, entry.durationSec),
                watchedSec: entry.watchedSec,
                isPlayed: false,
                stillArtwork: entry.backdropArtwork ?? entry.posterArtwork,
                introStartSec: nil,
                introEndSec: nil,
                creditsStartSec: nil
            )
        }
        downloadToOfflineCache(item: baseItem, episode: targetEp, bypassWifiOnlyGuard: bypassWifiOnlyGuard)
    }

    static func parseSeasonAndEpisodeCode(_ code: String?) -> (season: Int, episode: Int) {
        let parsed = parseExplicitSeasonAndEpisodeCode(code)
        return (parsed?.season ?? 1, parsed?.episode ?? 1)
    }

    private static func parseExplicitSeasonAndEpisodeCode(_ code: String?) -> (season: Int, episode: Int)? {
        guard let upper = code?.uppercased(),
              let range = upper.range(of: #"S(\d+)E(\d+)"#, options: .regularExpression)
        else {
            return nil
        }
        let matched = String(upper[range])
        guard let eIdx = matched.firstIndex(of: "E") else { return nil }
        let sVal = Int(matched[matched.index(after: matched.startIndex)..<eIdx]) ?? 1
        let eVal = Int(matched[matched.index(after: eIdx)...]) ?? 1
        return (max(1, sVal), max(1, eVal))
    }

    /// Resolves the canonical resume / next-up episode across ALL loaded seasons (never hijacked by browsing another season tab!).
    public func preferredResumeEpisode(for item: CinemaCatalogItem) -> CinemaEpisodeDescriptor? {
        guard item.kind == .series else { return nil }
        if item.resumePositionSec > 30,
           !item.isWatched,
           let explicit = Self.parseExplicitSeasonAndEpisodeCode(item.resumeEpisodeLabel),
           let seasonList = item.seasons[explicit.season],
           let exactEp = seasonList.first(where: { $0.episodeNumber == explicit.episode })
        {
            return exactEp
        }
        let orderedSeasons = item.sortedSeasonNumbers
        for sNum in orderedSeasons {
            if let inProgress = item.seasons[sNum]?.first(where: { $0.watchedSec > 30 && !$0.isPlayed }) {
                return inProgress
            }
        }
        for sNum in orderedSeasons {
            if let unplayed = item.seasons[sNum]?.first(where: { !$0.isPlayed }) {
                return unplayed
            }
        }
        if let firstSeason = orderedSeasons.first {
            return item.seasons[firstSeason]?.first
        }
        return nil
    }

    /// Play a downloaded offline entry directly from disk even when completely disconnected (`visibleItems == []`)
    /// or when the downloaded episode belongs to an unloaded season (e.g. Season 2)!
    public func playOfflineEntry(_ entry: OfflineDownloadEntry) async {
        if isKidsModeActive && !entry.isKidsFriendly {
            presentToast("儿童模式已阻止播放该影片")
            return
        }
        guard offlineManager.resolvedLocalURL(for: entry) != nil else {
            presentToast("离线缓存文件不存在或未下载完成")
            return
        }
        let syntheticDuration = entry.durationSec > 0 ? entry.durationSec : 5400
        // Aggregate ALL completed offline episodes for this `(serverId, itemId)` series so offline flight-mode
        // playback supports full season/episode drawer switching and cross-season autoplay (`[A11-P1-03]`)!
        let siblingCompletedEntries = offlineManager.visibleEntries(for: activeProfileID, isKidsMode: isKidsModeActive)
            .filter { $0.serverId == entry.serverId && $0.itemId == entry.itemId && $0.state == .completed && $0.episodeId != nil && offlineManager.resolvedLocalURL(for: $0) != nil }
        let existingCatalog = catalogIndexByKey[Self.catalogKey(serverID: entry.serverId, itemID: entry.itemId)]
            ?? visibleItems.first(where: { $0.id == entry.itemId && $0.serverId == entry.serverId })

        func buildOfflineEpisode(from itemEntry: OfflineDownloadEntry) -> CinemaEpisodeDescriptor? {
            guard let epID = itemEntry.episodeId else { return nil }
            let codes = Self.parseSeasonAndEpisodeCode(itemEntry.episodeCodeLabel)
            let dur = itemEntry.durationSec > 0 ? itemEntry.durationSec : 2700
            if var loadedEp = existingCatalog?.seasons.values.flatMap({ $0 }).first(where: { $0.id == epID }) {
                if itemEntry.watchedSec > 0 { loadedEp.watchedSec = itemEntry.watchedSec }
                return loadedEp
            }
            return CinemaEpisodeDescriptor(
                id: epID,
                seriesId: itemEntry.itemId,
                seasonNumber: codes.season,
                episodeNumber: codes.episode,
                title: itemEntry.subtitle,
                overview: "本地离线缓存剧集，无网络环境下可直接原画连播。",
                durationSec: dur,
                watchedSec: itemEntry.watchedSec,
                isPlayed: false,
                stillArtwork: itemEntry.backdropArtwork ?? itemEntry.posterArtwork
            )
        }

        var aggregatedOfflineSeasons: [Int: [CinemaEpisodeDescriptor]] = [:]
        for sib in siblingCompletedEntries {
            if let desc = buildOfflineEpisode(from: sib) {
                var arr = aggregatedOfflineSeasons[desc.seasonNumber] ?? []
                if !arr.contains(where: { $0.id == desc.id }) {
                    arr.append(desc)
                }
                aggregatedOfflineSeasons[desc.seasonNumber] = arr
            }
        }
        for sKey in aggregatedOfflineSeasons.keys {
            aggregatedOfflineSeasons[sKey]?.sort { $0.episodeNumber < $1.episodeNumber }
        }
        let explicitOfflineEpisode: CinemaEpisodeDescriptor? = buildOfflineEpisode(from: entry)

        if var existing = existingCatalog {
            if !offlineManager.isNetworkReachable && !aggregatedOfflineSeasons.isEmpty {
                // Flight-mode offline playback (`[C12-P2-03]`): build a session-only catalog exposing strictly
                // downloaded `.completed` episodes so autoplay & drawer never stall or fail on uncached episodes!
                var offlineOnlySessionItem = existing
                offlineOnlySessionItem.seasons = aggregatedOfflineSeasons
                if let ep = explicitOfflineEpisode {
                    selectedDetailSeason = ep.seasonNumber
                }
                await startPlayback(item: offlineOnlySessionItem, episode: explicitOfflineEpisode, bypassCellularConfirm: true)
                return
            }
            for (sNum, eps) in aggregatedOfflineSeasons {
                var merged = existing.seasons[sNum] ?? []
                for ep in eps where !merged.contains(where: { $0.id == ep.id }) {
                    merged.append(ep)
                }
                merged.sort { $0.episodeNumber < $1.episodeNumber }
                existing.seasons[sNum] = merged
            }
            if let ep = explicitOfflineEpisode {
                selectedDetailSeason = ep.seasonNumber
            }
            registerCatalogItems([existing])
            await startPlayback(item: existing, episode: explicitOfflineEpisode, bypassCellularConfirm: true)
            return
        }

        let offlineSeasonDescs = aggregatedOfflineSeasons.keys.sorted().map { sNum in
            CinemaSeasonDescriptor(id: "offline-s\(sNum)", seasonNumber: sNum, title: sNum == 0 ? "特别篇" : "第 \(sNum) 季")
        }
        let offlineItem = CinemaCatalogItem(
            id: entry.itemId,
            serverId: entry.serverId,
            isLiveCoreItem: false,
            kind: entry.mediaKind,
            title: entry.title,
            tagline: "已离线缓存至本机",
            overview: entry.subtitle,
            year: Calendar.current.component(.year, from: entry.createdAt),
            communityRating: 9.0,
            contentRating: entry.isKidsFriendly ? "G" : "PG-13",
            isKidsFriendly: entry.isKidsFriendly,
            genres: ["离线缓存"],
            durationSec: syntheticDuration,
            resumePositionSec: entry.watchedSec,
            posterArtwork: entry.posterArtwork,
            backdropArtwork: entry.backdropArtwork ?? entry.posterArtwork,
            hdrBadge: entry.qualityBadge,
            sources: [
                CinemaMediaSourceOption(
                    id: "offline-\(entry.id)",
                    label: entry.qualityBadge,
                    container: "本地离线缓存",
                    resolutionBadge: entry.qualityBadge,
                    dynamicRangeBadge: nil,
                    videoCodec: "本地硬解",
                    audioSummary: "离线音轨",
                    bitrateMbps: 20.0,
                    fileSizeText: entry.formattedSize
                ),
            ],
            seasonDescriptors: offlineSeasonDescs,
            seasons: aggregatedOfflineSeasons.isEmpty
                ? (explicitOfflineEpisode.map { [$0.seasonNumber: [$0]] } ?? [:])
                : aggregatedOfflineSeasons
        )
        registerCatalogItems([offlineItem])
        if let ep = explicitOfflineEpisode {
            selectedDetailSeason = ep.seasonNumber
        }
        await startPlayback(item: offlineItem, episode: explicitOfflineEpisode, bypassCellularConfirm: true)
    }

    // MARK: - Cinema Playback Lifecycle (Fail-Closed Auth, Serialized Finalization, Real PiP & Cellular Guard)

    private var pendingCellularPowerSavingAction: (@MainActor () async -> Void)?

    public func confirmCellularOriginalPlayback() async {
        isPresentingCellularOriginalAlert = false
        let action = pendingCellularPlaybackAction
        pendingCellularPlaybackAction = nil
        pendingCellularPowerSavingAction = nil
        await action?()
    }

    public func confirmCellularPowerSaving1080pPlayback() async {
        isPresentingCellularOriginalAlert = false
        let savingAction = pendingCellularPowerSavingAction
        pendingCellularPlaybackAction = nil
        pendingCellularPowerSavingAction = nil
        // NEVER fall back to `pendingCellularPlaybackAction` (uncapped original bitrate!) when transcoding was rejected (`[C6-P1-02]`)!
        guard let savingAction else {
            cancelPendingCellularPlayback()
            presentToast("当前服务器未开启转码，已为您暂停蜂窝高流量播放")
            return
        }
        offlineManager.cellularPolicy = .balanced1080p8M
        await savingAction()
    }

    public func cancelPendingCellularPlayback() {
        isPresentingCellularOriginalAlert = false
        pendingCellularPlaybackAction = nil
        pendingCellularPowerSavingAction = nil
        if committedPlaybackSessionToken == 0 && isPresentingPlayer {
            _ = generationTracker.issue(for: .playbackLaunch)
            isPresentingPlayer = false
            nowPlayingItem = nil
            nowPlayingEpisode = nil
            nowPlayingSource = nil
        }
    }

    public func togglePictureInPicture() {
        Task { @MainActor in
            if pipController.isActive {
                isMinimizedForActivePiP = false
                _ = pipController.toggle()
                playerEngine.endOnDemandPiPHandoffIfNeeded()
            } else {
                // Entering PiP requires active video output: exit audio-only drama mode cleanly (`[C8-P2-05]`)
                if playerEngine.isAudioOnlyBackground {
                    playerEngine.setAudioOnlyBackgroundMode(false)
                }
                pipController.setAutomaticInlinePiPEnabled(true)
                let ready = await playerEngine.beginOnDemandPiPHandoffIfNeeded()
                if ready {
                    if !pipController.toggle() {
                        playerEngine.endOnDemandPiPHandoffIfNeeded()
                    } else if (playerEngine.selectedSubtitleTrackID ?? 0) != 0 || !playerEngine.currentSubtitleText.isEmpty {
                        // Clear non-blocking user expectation notice for system PiP overlay limitations (`[R13-A-P2-01]`)
                        emitTransientPlayerHUD(systemImage: "pip.enter", text: "已开启系统画中画（悬浮窗暂不叠加外挂字幕）")
                    }
                }
            }
        }
    }

    /// Back-button action inside the player (`[A8-P1-02, UX-10]`):
    /// while system PiP OR Audio-Only Background Drama mode is active, minimize the full-screen player stage
    /// into the floating resume capsule so users can browse the library without killing audio or PiP!
    public func minimizeOrClosePlayer() {
        if pipController.isActive || playerEngine.isAudioOnlyBackground {
            isMinimizedForActivePiP = true
            isPlayerInspectorVisible = false
            isPresentingPlayer = false
            presentToast(
                pipController.isActive
                    ? "画中画仍在悬浮播放，轻点底部提示条或系统窗口可随时返回"
                    : "后台听剧继续播放中，轻点底部悬浮条可随时返回画面"
            )
        } else {
            Task { await stopAndClosePlayer() }
        }
    }

    /// Restores full-screen player UI when the user taps the system PiP expand button or the in-app PiP banner (`[A8-P1-02]`).
    /// Enforces Kids Mode isolation so adult content can NEVER re-open inside Kids Mode (`[C9-P1-01]`)!
    public func restorePlayerFromPictureInPicture() {
        isMinimizedForActivePiP = false
        guard let item = nowPlayingItem else { return }
        if isKidsModeActive && !item.isKidsFriendly {
            Task { await stopAndClosePlayer() }
            return
        }
        isPresentingPlayer = true
        if pipController.isActive {
            _ = pipController.toggle()
        }
    }

    public nonisolated static let supportedLocalVideoExtensions: Set<String> = [
        "mkv", "mp4", "m4v", "mov", "ts", "m2ts", "avi", "webm", "flv", "mpg", "mpeg",
    ]

    /// Native desktop local video file playback (`⌘O` / Finder drag-and-drop, `[A8-P2-05]`):
    /// blocks unrated external files in Kids Mode and plays directly via hardware engine with zero server setup.
    public func openLocalVideoFile(_ fileURL: URL) async {
        guard !isKidsModeActive && !isSwitchingProfile else {
            presentToast("儿童模式下已锁定外部本地视频打开")
            return
        }
        let ext = fileURL.pathExtension.lowercased()
        guard Self.supportedLocalVideoExtensions.contains(ext) else {
            presentToast("不支持该文件格式（支持 MKV / MP4 / MOV / TS 等视频文件）")
            return
        }
        // Strictly paired 1:1 security-scoped resource lease (`[D10-P1-01]`):
        // always release any prior lease (even when re-opening the exact same path) before acquiring!
        acquireLocalSecurityScopedResource(fileURL)
        let baseTitle = fileURL.deletingPathExtension().lastPathComponent
        let fileSizeBytes = ((try? FileManager.default.attributesOfItem(atPath: fileURL.path))?[.size] as? NSNumber)?.int64Value ?? 0
        let sizeLabel = ByteCountFormatter.string(fromByteCount: max(0, fileSizeBytes), countStyle: .file)
        let localSource = CinemaMediaSourceOption(
            id: "local-src-\(fileURL.lastPathComponent)",
            label: "\(ext.uppercased()) · 本机直读",
            container: ext.uppercased(),
            resolutionBadge: "本机原画",
            dynamicRangeBadge: "Metal EDR",
            videoCodec: "VideoToolbox",
            audioSummary: "多音轨直通",
            bitrateMbps: 0,
            isBitrateKnown: false,
            fileSizeText: sizeLabel
        )
        let localItem = CinemaCatalogItem(
            id: "local-file-\(fileURL.path.hashValue)",
            serverId: "local-files",
            isLiveCoreItem: false,
            kind: .movie,
            title: baseTitle.isEmpty ? fileURL.lastPathComponent : baseTitle,
            overview: fileURL.path,
            year: Calendar.current.component(.year, from: Date()),
            communityRating: 0,
            contentRating: "本机文件",
            isKidsFriendly: false,
            genres: ["本机影片"],
            durationSec: 0,
            posterArtwork: nil,
            backdropArtwork: nil,
            hdrBadge: ext.uppercased(),
            sources: [localSource],
            localMediaFileURL: fileURL
        )
        registerCatalogItems([localItem])
        await startPlayback(item: localItem, bypassCellularConfirm: true)
    }

    public func startPlayback(
        item rawItem: CinemaCatalogItem,
        episode: CinemaEpisodeDescriptor? = nil,
        sourceID: String? = nil,
        restartFromZero: Bool = false,
        bypassCellularConfirm: Bool = false,
        allowUncappedCellularBitrate: Bool = false,
        explicitStartPositionSec: Double? = nil
    ) async {
        if isKidsModeActive && !rawItem.isKidsFriendly {
            presentToast("儿童模式已阻止播放该影片")
            return
        }

        // Normalize `Episode` resume cards (`isEpisodeResumeCard == true`) into Series + explicit Episode descriptor!
        var item = rawItem
        var initialEpisode = episode
        if rawItem.isEpisodeResumeCard {
            let parentSeriesID = rawItem.seriesId ?? rawItem.id
            let parsedCodes = Self.parseSeasonAndEpisodeCode(rawItem.resumeEpisodeLabel)
            if initialEpisode == nil {
                initialEpisode = CinemaEpisodeDescriptor(
                    id: rawItem.id,
                    seriesId: parentSeriesID,
                    seasonNumber: parsedCodes.season,
                    episodeNumber: parsedCodes.episode,
                    title: rawItem.resumeEpisodeLabel ?? rawItem.title,
                    overview: rawItem.overview,
                    durationSec: rawItem.durationSec,
                    watchedSec: rawItem.resumePositionSec,
                    isPlayed: rawItem.isWatched,
                    stillArtwork: rawItem.backdropArtwork ?? rawItem.posterArtwork
                )
            }
            let parentKey = Self.catalogKey(serverID: rawItem.serverId, itemID: parentSeriesID)
            if let existingSeries = catalogIndexByKey[parentKey] ?? allItems.first(where: { $0.id == parentSeriesID && $0.serverId == rawItem.serverId && !$0.isEpisodeResumeCard }) {
                item = existingSeries
            } else {
                item = CinemaCatalogItem(
                    id: parentSeriesID,
                    serverId: rawItem.serverId,
                    isLiveCoreItem: rawItem.isLiveCoreItem,
                    kind: .series,
                    seriesId: parentSeriesID,
                    isEpisodeResumeCard: false,
                    title: rawItem.title,
                    overview: rawItem.overview,
                    year: rawItem.year,
                    communityRating: rawItem.communityRating,
                    contentRating: rawItem.contentRating,
                    isKidsFriendly: rawItem.isKidsFriendly,
                    genres: rawItem.genres,
                    durationSec: rawItem.durationSec,
                    resumePositionSec: rawItem.resumePositionSec,
                    resumeEpisodeLabel: rawItem.resumeEpisodeLabel,
                    isWatched: rawItem.isWatched,
                    isFavorite: rawItem.isFavorite,
                    posterArtwork: rawItem.posterArtwork,
                    backdropArtwork: rawItem.backdropArtwork,
                    hdrBadge: rawItem.hdrBadge,
                    sources: rawItem.sources,
                    seasons: initialEpisode.map { [$0.seasonNumber: [$0]] } ?? [:]
                )
                registerCatalogItems([item])
            }
        }

        // Check offline local file FIRST (works completely offline even on 5G without data usage!)
        var resolvedEpisode: CinemaEpisodeDescriptor? = initialEpisode ?? preferredResumeEpisode(for: item)
        var offlineEntryID = OfflineDownloadManager.makeEntryID(
            profileId: activeProfileID,
            serverId: item.serverId,
            itemId: item.id,
            episodeId: resolvedEpisode?.id
        )
        var matchedOfflineEntry = visibleDownloads
            .first(where: { $0.id == offlineEntryID && $0.state == .completed })
        if matchedOfflineEntry == nil && item.kind == .series && resolvedEpisode == nil {
            matchedOfflineEntry = visibleDownloads.first(where: {
                $0.serverId == item.serverId && $0.itemId == item.id && $0.state == .completed
            })
            if let offlineEpID = matchedOfflineEntry?.episodeId {
                let parsed = Self.parseSeasonAndEpisodeCode(matchedOfflineEntry?.episodeCodeLabel)
                resolvedEpisode = CinemaEpisodeDescriptor(
                    id: offlineEpID,
                    seriesId: item.id,
                    seasonNumber: parsed.season,
                    episodeNumber: parsed.episode,
                    title: matchedOfflineEntry?.subtitle ?? item.title,
                    overview: "",
                    durationSec: max(1800, matchedOfflineEntry?.durationSec ?? item.durationSec),
                    watchedSec: matchedOfflineEntry?.watchedSec ?? 0
                )
                offlineEntryID = matchedOfflineEntry!.id
            }
        }
        let localOfflineURL = matchedOfflineEntry
            .flatMap { offlineManager.resolvedLocalURL(for: $0) }

        if localOfflineURL == nil
            && offlineManager.isOnCellular
            && offlineManager.cellularPolicy == .originalWithConfirmation
            && !bypassCellularConfirm
        {
            cellularAlertAllowsPowerSaving1080p = true
            pendingCellularPlaybackAction = { [weak self] in
                await self?.startPlayback(
                    item: rawItem,
                    episode: episode,
                    sourceID: sourceID,
                    restartFromZero: restartFromZero,
                    bypassCellularConfirm: true,
                    allowUncappedCellularBitrate: true,
                    explicitStartPositionSec: explicitStartPositionSec
                )
            }
            pendingCellularPowerSavingAction = { [weak self] in
                await self?.startPlayback(
                    item: rawItem,
                    episode: episode,
                    sourceID: sourceID,
                    restartFromZero: restartFromZero,
                    bypassCellularConfirm: true,
                    allowUncappedCellularBitrate: false,
                    explicitStartPositionSec: explicitStartPositionSec
                )
            }
            isPresentingCellularOriginalAlert = true
            return
        }

        // Freeze previous engine callbacks & persist outgoing offline/live session BEFORE overwriting active IDs!
        let launchToken = generationTracker.issue(for: .playbackLaunch)
        committedPlaybackSessionToken = 0
        let previousPos = playerEngine.currentTimeSec
        let previousDur = playerEngine.durationSec
        playerEngine.pause()
        activePlaybackLaunchTask?.cancel()
        activePlaybackLaunchTask = nil
        activeEpisodeAdvanceTask?.cancel()
        activeEpisodeAdvanceTask = nil
        if activeOfflinePlayingEntryID != nil || activeLivePlaybackPlan != nil {
            persistLocalProgress(positionSec: previousPos, isStopping: true, explicitDurationSec: previousDur)
        }
        enqueueFinalizationForActiveLiveSession(positionSec: previousPos)
        // Release prior local video sandbox lease when transitioning away to an online/offline stream (`[D10-P1-01]`)!
        if rawItem.localMediaFileURL != activeLocalSecurityScopedURL {
            releaseActiveLocalSecurityScopedResource()
        }
        // Reset automatic inline PiP policy whenever a new session launches (`[C8-P2-05]`)
        pipController.setAutomaticInlinePiPEnabled(true)

        let expectedProfile = activeProfileID
        let expectedServer = item.serverId
        let capturedNetworkGen = networkPolicyGeneration
        let startedOnCellular = offlineManager.isOnCellular
        let effectiveCellularBitrateCap: UInt64? = (localOfflineURL == nil && startedOnCellular && !allowUncappedCellularBitrate)
            ? offlineManager.cellularPolicy.maxBitrateBps
            : nil

        let validSourceOption: CinemaMediaSourceOption?
        let requestedLiveMediaSourceID: String?
        if item.isLiveCoreItem && item.kind == .series {
            if let explicitEpSource = sourceID,
               let matched = item.sources.first(where: { $0.id == explicitEpSource })
            {
                validSourceOption = matched
                requestedLiveMediaSourceID = matched.id
            } else if episode == nil,
                      let detailSelected = selectedDetailSourceID,
                      activeDetailItemID == item.id,
                      let matched = item.sources.first(where: { $0.id == detailSelected })
            {
                validSourceOption = matched
                requestedLiveMediaSourceID = matched.id
            } else {
                validSourceOption = nil
                requestedLiveMediaSourceID = nil
            }
        } else {
            let explicitSourceID = sourceID ?? selectedDetailSourceID
            let matched = item.sources.first(where: { $0.id == explicitSourceID }) ?? item.sources.first
            validSourceOption = matched
            requestedLiveMediaSourceID = matched?.id
        }

        activeOfflinePlayingEntryID = (localOfflineURL != nil) ? offlineEntryID : nil
        nowPlayingItem = item
        nowPlayingEpisode = resolvedEpisode
        if let epSeason = resolvedEpisode?.seasonNumber, selectedDetailSeason != epSeason {
            selectedDetailSeason = epSeason
        }
        nowPlayingSource = validSourceOption
        hasSkippedIntroForCurrentSession = false
        autoSkipUndoneForCurrentSession = false
        liveCurrentEpisodeHasNext = nil
        cancelAutoNextCountdown(markDismissedForSession: false)
        hasDismissedOutroCountdownForCurrentSession = false
        isPlayerPureCleanMode = false
        remoteSubtitleCandidates = []
        // Clear any prior minimized PiP session before launching a new item so old PiP teardown cannot kill the new launch (`[C9-P1-01]`)!
        isMinimizedForActivePiP = false
        if pipController.isActive {
            pipController.stopIfActive()
        }
        isPresentingPlayer = true
        playerEngine.setSubtitleBackdropBoxEnabled(isSubtitleBackdropBoxEnabled)
        activateNowPlayingSession()

        // Serialize against any in-flight `mpv_terminate_destroy` so reused `renderMetalLayer` (`wid`) never races (`[C11-P1-03]`)!
        await playerEngine.awaitPendingShutdownIfNeeded()
        guard generationTracker.isCurrent(launchToken, for: .playbackLaunch), isPresentingPlayer else { return }

        do {
            // Auto-hydrate episodes when launching an unvisited live Series from Home Hero / Poster quick-play (`[A-P0-1]`)!
            if localOfflineURL == nil,
               item.isLiveCoreItem,
               item.kind == .series,
               resolvedEpisode == nil,
               let coreClient
            {
                let rawSeasons = try await coreClient.seasons(seriesId: item.id)
                guard generationTracker.isCurrent(launchToken, for: .playbackLaunch),
                      isPresentingPlayer,
                      activeProfileID == expectedProfile,
                      activeServerID == expectedServer
                else { return }
                let seasonDescs = rawSeasons.enumerated().map { offset, s in
                    CinemaSeasonDescriptor(id: s.id, seasonNumber: Int(s.seasonNumber ?? UInt32(offset + 1)), title: s.title)
                }
                if let targetSeason = seasonDescs.first(where: { $0.seasonNumber > 0 }) ?? seasonDescs.first {
                    let rawEps = try await coreClient.episodes(seriesId: item.id, seasonId: targetSeason.id)
                    guard generationTracker.isCurrent(launchToken, for: .playbackLaunch),
                          isPresentingPlayer,
                          activeProfileID == expectedProfile,
                          activeServerID == expectedServer
                    else { return }
                    let mappedEps = Self.mapLiveEpisodes(rawEps, seriesID: item.id, fallbackSeason: targetSeason.seasonNumber)
                    mutateCatalogItemEverywhere(itemID: item.id, serverID: expectedServer) { target in
                        target.seasonDescriptors = seasonDescs
                        target.seasons[targetSeason.seasonNumber] = mappedEps
                    }
                    if let refreshed = catalogIndexByKey[Self.catalogKey(serverID: expectedServer, itemID: item.id)] {
                        item = refreshed
                        nowPlayingItem = refreshed
                    }
                    selectedDetailSeason = targetSeason.seasonNumber
                    resolvedEpisode = mappedEps.first(where: { $0.watchedSec > 15 && !$0.isPlayed })
                        ?? mappedEps.first(where: { !$0.isPlayed })
                        ?? mappedEps.first
                    nowPlayingEpisode = resolvedEpisode
                }
                guard resolvedEpisode != nil else {
                    throw CoreError.UnsupportedMedia(detail: "该剧集下暂无可播放的分集")
                }
            }

            // If launched from an `Episode` resume card whose parent Series seasons are not hydrated yet,
            // hydrate the full season episode list asynchronously so "选集" & auto-next work immediately (`[A-P0-2]`)!
            if item.isLiveCoreItem,
               item.kind == .series,
               let activeEp = resolvedEpisode,
               (item.seasons[activeEp.seasonNumber]?.count ?? 0) <= 1,
               let coreClient
            {
                let seriesID = item.id
                let capturedSeasonTok = generationTracker.current(for: .seasonSwitch)
                Task { @MainActor [weak self] in
                    guard let self else { return }
                    let rawSeasons = (try? await coreClient.seasons(seriesId: seriesID)) ?? []
                    let sDescs = rawSeasons.enumerated().map { offset, s in
                        CinemaSeasonDescriptor(id: s.id, seasonNumber: Int(s.seasonNumber ?? UInt32(offset + 1)), title: s.title)
                    }
                    let matchedSeason = sDescs.first(where: { $0.seasonNumber == activeEp.seasonNumber }) ?? sDescs.first
                    if let ms = matchedSeason,
                       let rawEps = try? await coreClient.episodes(seriesId: seriesID, seasonId: ms.id),
                       self.activeProfileID == expectedProfile,
                       self.activeServerID == expectedServer
                    {
                        let mapped = Self.mapLiveEpisodes(rawEps, seriesID: seriesID, fallbackSeason: ms.seasonNumber)
                        self.mutateCatalogItemEverywhere(itemID: seriesID, serverID: expectedServer) { target in
                            if !sDescs.isEmpty { target.seasonDescriptors = sDescs }
                            target.seasons[ms.seasonNumber] = mapped
                        }
                        if self.generationTracker.isCurrent(launchToken, for: .playbackLaunch),
                           self.nowPlayingEpisode?.id == activeEp.id,
                           let fullEp = mapped.first(where: { $0.id == activeEp.id })
                        {
                            self.nowPlayingEpisode = fullEp
                            if self.generationTracker.isCurrent(capturedSeasonTok, for: .seasonSwitch) {
                                self.selectedDetailSeason = ms.seasonNumber
                            }
                        }
                    }
                }
            }

            let requestedStartSec: Double
            if restartFromZero {
                requestedStartSec = 0
            } else if let explicitPos = explicitStartPositionSec, explicitPos > 0 {
                requestedStartSec = explicitPos
            } else if let offlineWatched = matchedOfflineEntry?.watchedSec, offlineWatched > 0, localOfflineURL != nil {
                let dur = matchedOfflineEntry?.durationSec ?? item.durationSec
                requestedStartSec = (dur > 0 && offlineWatched >= dur * 0.96) ? 0 : offlineWatched
            } else if let ep = resolvedEpisode {
                requestedStartSec = (ep.durationSec > 0 && ep.watchedSec >= ep.durationSec * 0.96) ? 0 : ep.watchedSec
            } else {
                requestedStartSec = (item.durationSec > 0 && item.resumePositionSec >= item.durationSec * 0.96) ? 0 : item.resumePositionSec
            }

            if let localOfflineURL {
                let isShowcaseOffline = !item.isLiveCoreItem && (matchedOfflineEntry?.totalBytes ?? 0) < 2_000_000
                let safeOfflineStart = isShowcaseOffline ? min(requestedStartSec, 4.0) : requestedStartSec
                let offlineExtSubs = matchedOfflineEntry.map { offlineManager.resolvedLocalSubtitleURLs(for: $0) } ?? []
                try playerEngine.load(
                    FramaMediaLoadRequest(
                        streamURL: localOfflineURL,
                        startPositionSec: safeOfflineStart,
                        externalSubtitles: offlineExtSubs,
                        containerHint: localOfflineURL.pathExtension,
                        toneMappingMode: playerEngine.toneMappingMode,
                        aspectMode: playerEngine.aspectMode,
                        subtitleScale: playerEngine.subtitleScale
                    )
                )
                playerEngine.setPendingRememberedTrackSelection(buildFallbackPreferredTrackSelection())
                committedPlaybackSessionToken = launchToken
            } else if item.isLiveCoreItem, let coreClient {
                let targetItemID = resolvedEpisode?.id ?? item.id
                let plan = try await coreClient.resolveApplePlayback(
                    itemId: targetItemID,
                    mediaSourceId: requestedLiveMediaSourceID,
                    maxBitrateBps: effectiveCellularBitrateCap,
                    requireAvplayerCompatible: Self.requiresAVPlayerContainerCompatibility
                )

                guard generationTracker.isCurrent(launchToken, for: .playbackLaunch),
                      isPresentingPlayer,
                      activeProfileID == expectedProfile,
                      activeServerID == expectedServer
                else {
                    await coreClient.revokePlaybackRelay(clientSessionId: plan.clientSessionId)
                    return
                }

                // Re-verify network transition guard (`[C-P1-04, C8-P1-06]`): if Wi-Fi dropped to cellular while
                // un-capped resolution (including source switch / subtitle reload with `bypassCellularConfirm`)
                // was in flight, revoke and re-negotiate with cellular bitrate cap or prompt user before loading!
                if !startedOnCellular
                    && (networkPolicyGeneration != capturedNetworkGen || offlineManager.isOnCellular)
                    && !allowUncappedCellularBitrate
                {
                    await coreClient.revokePlaybackRelay(clientSessionId: plan.clientSessionId)
                    if offlineManager.cellularPolicy == .originalWithConfirmation {
                        cellularAlertAllowsPowerSaving1080p = true
                        pendingCellularPlaybackAction = { [weak self] in
                            await self?.startPlayback(
                                item: item,
                                episode: resolvedEpisode,
                                sourceID: sourceID,
                                restartFromZero: restartFromZero,
                                bypassCellularConfirm: true,
                                allowUncappedCellularBitrate: true,
                                explicitStartPositionSec: explicitStartPositionSec
                            )
                        }
                        pendingCellularPowerSavingAction = { [weak self] in
                            await self?.startPlayback(
                                item: item,
                                episode: resolvedEpisode,
                                sourceID: sourceID,
                                restartFromZero: restartFromZero,
                                bypassCellularConfirm: true,
                                allowUncappedCellularBitrate: false,
                                explicitStartPositionSec: explicitStartPositionSec
                            )
                        }
                        isPresentingCellularOriginalAlert = true
                    } else {
                        await startPlayback(
                            item: item,
                            episode: resolvedEpisode,
                            sourceID: sourceID,
                            restartFromZero: restartFromZero,
                            bypassCellularConfirm: false,
                            explicitStartPositionSec: explicitStartPositionSec
                        )
                    }
                    return
                }

                guard let relayString = plan.relayStreamUrl, let streamURL = URL(string: relayString) else {
                    await coreClient.revokePlaybackRelay(clientSessionId: plan.clientSessionId)
                    throw CoreError.Network(
                        detail: "安全护栏已阻止无本地回环中继保护的媒体流（防止跨源 302 泄露凭据），请重试"
                    )
                }

                activeLivePlaybackPlan = plan

                let realSources = Self.mapMediaSourceSummaries(plan.mediaSources)
                let resolvedIntroStart = plan.introStartMs.map { Double($0) / 1000.0 }
                let resolvedIntroEnd = plan.introEndMs.map { Double($0) / 1000.0 }
                let resolvedOutroStart = plan.outroStartMs.map { Double($0) / 1000.0 }
                mutateCatalogItemEverywhere(itemID: item.id, serverID: expectedServer) { target in
                    if !realSources.isEmpty {
                        target.sources = realSources
                    }
                    target.introStartSec = resolvedIntroStart
                    target.introEndSec = resolvedIntroEnd
                    target.creditsStartSec = resolvedOutroStart
                    if let curEp = resolvedEpisode,
                       var seasonArr = target.seasons[curEp.seasonNumber],
                       let eIdx = seasonArr.firstIndex(where: { $0.id == curEp.id })
                    {
                        seasonArr[eIdx].introStartSec = resolvedIntroStart
                        seasonArr[eIdx].introEndSec = resolvedIntroEnd
                        seasonArr[eIdx].creditsStartSec = resolvedOutroStart
                        target.seasons[curEp.seasonNumber] = seasonArr
                    }
                }
                nowPlayingItem?.introStartSec = resolvedIntroStart
                nowPlayingItem?.introEndSec = resolvedIntroEnd
                nowPlayingItem?.creditsStartSec = resolvedOutroStart
                if var activeEp = nowPlayingEpisode {
                    activeEp.introStartSec = resolvedIntroStart
                    activeEp.introEndSec = resolvedIntroEnd
                    activeEp.creditsStartSec = resolvedOutroStart
                    nowPlayingEpisode = activeEp
                }
                nowPlayingSource = realSources.first(where: { $0.id == plan.mediaSourceId }) ?? validSourceOption

                if item.kind == .series, let curEpID = resolvedEpisode?.id {
                    Task { @MainActor [weak self] in
                        guard let self else { return }
                        if let ctx = try? await coreClient.episodePlaybackContext(itemId: curEpID),
                           self.generationTracker.isCurrent(launchToken, for: .playbackLaunch),
                           self.nowPlayingEpisode?.id == curEpID
                        {
                            self.liveCurrentEpisodeHasNext = (ctx.nextEpisode != nil)
                        }
                    }
                }

                let effectiveStartSec: Double
                if restartFromZero {
                    effectiveStartSec = 0
                } else if requestedStartSec > 0 {
                    effectiveStartSec = requestedStartSec
                } else {
                    effectiveStartSec = Double(plan.resumePositionMs) / 1000.0
                }

                let extSubs: [(label: String, language: String?, url: URL)] = plan.externalSubtitles.compactMap { sub -> (label: String, language: String?, url: URL)? in
                    guard let rawSub = sub.relayUrl, let u = URL(string: rawSub) else { return nil }
                    return (label: sub.label, language: sub.language, url: u)
                }
                let matchedRawContainer = plan.mediaSources.first(where: { $0.id == plan.mediaSourceId })?.container

                try playerEngine.load(
                    FramaMediaLoadRequest(
                        streamURL: streamURL,
                        httpHeaders: [:],
                        startPositionSec: effectiveStartSec,
                        externalSubtitles: extSubs,
                        containerHint: matchedRawContainer,
                        toneMappingMode: playerEngine.toneMappingMode,
                        aspectMode: playerEngine.aspectMode,
                        subtitleScale: playerEngine.subtitleScale
                    )
                )
                let fallbackRemembered = plan.rememberedSelection ?? buildFallbackPreferredTrackSelection()
                playerEngine.setPendingRememberedTrackSelection(fallbackRemembered)
                committedPlaybackSessionToken = launchToken

                if !isReusingParentServerInKidsMode {
                    let startInput = PlaybackEventInput(
                        clientSessionId: plan.clientSessionId,
                        serverId: plan.serverId,
                        itemId: plan.itemId,
                        mediaSourceId: plan.mediaSourceId,
                        playSessionId: plan.playSessionId,
                        kind: .start,
                        positionMs: UInt64(max(0, effectiveStartSec) * 1000),
                        isPaused: false
                    )
                    playbackEventQueue.enqueue {
                        _ = try? await coreClient.reportPlaybackEvent(startInput)
                    }
                }
                guard generationTracker.isCurrent(launchToken, for: .playbackLaunch), isPresentingPlayer else {
                    return
                }
            } else {
                let localStreamURL: URL
                let safeStartSec: Double
                if let directLocal = item.localMediaFileURL {
                    localStreamURL = directLocal
                    safeStartSec = requestedStartSec
                } else {
                    localStreamURL = try ensurePlayableShowcaseHDRSample()
                    safeStartSec = min(requestedStartSec, 4.0)
                }
                guard generationTracker.isCurrent(launchToken, for: .playbackLaunch), isPresentingPlayer else { return }
                try playerEngine.load(
                    FramaMediaLoadRequest(
                        streamURL: localStreamURL,
                        startPositionSec: safeStartSec,
                        containerHint: localStreamURL.pathExtension,
                        toneMappingMode: playerEngine.toneMappingMode,
                        aspectMode: playerEngine.aspectMode,
                        subtitleScale: playerEngine.subtitleScale
                    )
                )
                playerEngine.setPendingRememberedTrackSelection(buildFallbackPreferredTrackSelection())
                committedPlaybackSessionToken = launchToken
            }

            if let key = currentSubtitleScopeKey(), let urls = scopedSubtitles[key] {
                for url in urls {
                    _ = try? playerEngine.mountLocalSubtitle(fileURL: url)
                }
            }
            syncSystemNowPlayingMetadata()
        } catch {
            guard generationTracker.isCurrent(launchToken, for: .playbackLaunch) else { return }
            let userMsg = FramaRedactor.userFacingMessage(for: error)
            // If cellular bitrate cap rejected an un-transcoded / unknown-bitrate source (`[C-P2-10]`),
            // offer the user a clear confirmation dialog to stream original quality or cancel!
            if offlineManager.isOnCellular,
               !allowUncappedCellularBitrate,
               case CoreError.UnsupportedMedia = error,
               userMsg.contains("蜂窝")
            {
                // Server refused bitrate-capped transcoding (`[C6-P1-02]`): ONLY offer explicit Original confirmation or Cancel!
                cellularAlertAllowsPowerSaving1080p = false
                pendingCellularPlaybackAction = { [weak self] in
                    await self?.startPlayback(
                        item: item,
                        episode: resolvedEpisode,
                        sourceID: sourceID,
                        restartFromZero: restartFromZero,
                        bypassCellularConfirm: true,
                        allowUncappedCellularBitrate: true,
                        explicitStartPositionSec: explicitStartPositionSec
                    )
                }
                pendingCellularPowerSavingAction = nil
                isPresentingCellularOriginalAlert = true
                return
            }
            if Self.isAuthExpiredError(error) {
                requiresReauthenticationServerID = expectedServer
                statusErrorMessage = userMsg
            }
            playerEngine.failWithMessage(userMsg)
            postAccessibilityAnnouncement("播放失败：\(userMsg)")
            presentToast("起播失败：\(userMsg)", severity: .error)
        }
    }

    public func retryCurrentPlayback() async {
        guard let item = nowPlayingItem else { return }
        await startPlayback(
            item: item,
            episode: nowPlayingEpisode,
            sourceID: nowPlayingSource?.id,
            restartFromZero: false,
            bypassCellularConfirm: true
        )
    }

    public func switchMediaSourceDuringPlayback(_ source: CinemaMediaSourceOption) async {
        guard let item = nowPlayingItem else { return }
        let targetItemID = item.id
        let targetEpisodeID = nowPlayingEpisode?.id
        let currentPos = playerEngine.currentTimeSec
        selectedDetailSourceID = source.id
        await startPlayback(
            item: item,
            episode: nowPlayingEpisode,
            sourceID: source.id,
            restartFromZero: false,
            bypassCellularConfirm: true,
            explicitStartPositionSec: currentPos > 0.5 ? currentPos : nil
        )
        let activeLaunchGen = generationTracker.current(for: .playbackLaunch)
        guard isPresentingPlayer,
              committedPlaybackSessionToken == activeLaunchGen,
              nowPlayingItem?.id == targetItemID,
              nowPlayingEpisode?.id == targetEpisodeID,
              nowPlayingSource?.id == source.id
        else { return }
        if case .failed = playerEngine.state { return }
        presentToast("已切换至「\(source.label)」")
    }

    public func playNextEpisodeIfAvailable() async {
        guard let item = nowPlayingItem,
              item.kind == .series,
              let currentEp = nowPlayingEpisode,
              hasActivePlaybackSession
        else {
            return
        }
        let expectedLaunchGen = generationTracker.current(for: .playbackLaunch)
        let expectedProfile = activeProfileID
        let expectedServer = item.serverId
        let expectedEpID = currentEp.id

        // Flight-mode / offline fast path (`[A12-P2, C12-P2-03]`): skip remote `episodePlaybackContext` timeout
        // when disconnected or playing offline without network, and step strictly across cached episodes!
        let isStrictlyOffline = !offlineManager.isNetworkReachable
        if !isStrictlyOffline, item.isLiveCoreItem, let coreClient {
            if let ctx = try? await coreClient.episodePlaybackContext(itemId: currentEp.id) {
                guard hasActivePlaybackSession,
                      generationTracker.current(for: .playbackLaunch) == expectedLaunchGen,
                      activeProfileID == expectedProfile,
                      activeServerID == expectedServer,
                      nowPlayingEpisode?.id == expectedEpID
                else {
                    return
                }
                if let nextEpItem = ctx.nextEpisode {
                    let nextDesc = CinemaEpisodeDescriptor(
                        id: nextEpItem.id,
                        seriesId: item.id,
                        seasonNumber: Int(nextEpItem.seasonNumber ?? UInt32(currentEp.seasonNumber)),
                        episodeNumber: Int(nextEpItem.episodeNumber ?? UInt32(currentEp.episodeNumber + 1)),
                        title: nextEpItem.title,
                        overview: nextEpItem.overview ?? "",
                        durationSec: Double(nextEpItem.durationMs ?? 2_700_000) / 1000.0,
                        watchedSec: 0,
                        isPlayed: false,
                        stillArtwork: nextEpItem.posterUrl
                    )
                    selectedDetailSeason = nextDesc.seasonNumber
                    // Always pass `sourceID: nil` across episode boundaries because each episode has its own
                    // distinct `MediaSource.Id` (Rust Core automatically matches preferred codec/resolution memory)!
                    await startPlayback(item: item, episode: nextDesc, sourceID: nil, restartFromZero: true)
                    if hasActivePlaybackSession, nowPlayingEpisode?.id == nextDesc.id, !playerEngine.state.isFailed {
                        emitTransientPlayerHUD(systemImage: "forward.end.fill", text: "正在连播 \(nextDesc.codeLabel) · \(nextDesc.title)")
                    }
                    return
                } else {
                    liveCurrentEpisodeHasNext = false
                    emitTransientPlayerHUD(systemImage: "checkmark.circle", text: "已是最后一集")
                    return
                }
            }
            guard hasActivePlaybackSession,
                  generationTracker.current(for: .playbackLaunch) == expectedLaunchGen,
                  nowPlayingEpisode?.id == expectedEpID
            else {
                return
            }
        }

        let candidateSeasons: [Int: [CinemaEpisodeDescriptor]]
        if isStrictlyOffline {
            let downloadedIDs = Set(
                offlineManager.visibleEntries(for: activeProfileID, isKidsMode: isKidsModeActive)
                    .filter { $0.serverId == item.serverId && $0.itemId == item.id && $0.state == .completed && offlineManager.resolvedLocalURL(for: $0) != nil }
                    .compactMap(\.episodeId)
            )
            var filtered: [Int: [CinemaEpisodeDescriptor]] = [:]
            for (sNum, eps) in item.seasons {
                let kept = eps.filter { downloadedIDs.contains($0.id) }
                if !kept.isEmpty { filtered[sNum] = kept }
            }
            candidateSeasons = filtered
        } else {
            candidateSeasons = item.seasons
        }

        let seasonEps = candidateSeasons[currentEp.seasonNumber] ?? []
        if let idx = seasonEps.firstIndex(where: { $0.id == currentEp.id }), idx + 1 < seasonEps.count {
            let nextEp = seasonEps[idx + 1]
            await startPlayback(item: item, episode: nextEp, sourceID: nil, restartFromZero: true)
            if isPresentingPlayer, nowPlayingEpisode?.id == nextEp.id, !playerEngine.state.isFailed {
                emitTransientPlayerHUD(systemImage: "forward.end.fill", text: "正在连播 \(nextEp.codeLabel) · \(nextEp.title)")
            }
            return
        }
        let sortedFutureSeasons = candidateSeasons.keys.sorted().filter { $0 > currentEp.seasonNumber }
        if let nextSeasonNum = sortedFutureSeasons.first,
           let firstOfNextSeason = candidateSeasons[nextSeasonNum]?.first
        {
            selectedDetailSeason = nextSeasonNum
            await startPlayback(item: item, episode: firstOfNextSeason, sourceID: nil, restartFromZero: true)
            if isPresentingPlayer, nowPlayingEpisode?.id == firstOfNextSeason.id, !playerEngine.state.isFailed {
                emitTransientPlayerHUD(systemImage: "forward.end.fill", text: "已跨季连播第 \(nextSeasonNum) 季 · \(firstOfNextSeason.codeLabel)")
            }
            return
        }
        emitTransientPlayerHUD(
            systemImage: "checkmark.circle",
            text: isStrictlyOffline ? "已是最后一集已缓存剧集" : "已是最后一集"
        )
    }

    public var canPlayPreviousEpisode: Bool {
        guard let item = nowPlayingItem, item.kind == .series, let currentEp = nowPlayingEpisode else { return false }
        if item.isLiveCoreItem {
            if currentEp.seasonNumber > 1 || currentEp.episodeNumber > 1 { return true }
        }
        let seasonEps = item.seasons[currentEp.seasonNumber] ?? []
        if let idx = seasonEps.firstIndex(where: { $0.id == currentEp.id }), idx > 0 { return true }
        let prevSeason = currentEp.seasonNumber - 1
        if prevSeason >= 1, !(item.seasons[prevSeason] ?? []).isEmpty { return true }
        return false
    }

    public var canPlayNextEpisode: Bool {
        guard let item = nowPlayingItem, item.kind == .series, let currentEp = nowPlayingEpisode else { return false }
        if !offlineManager.isNetworkReachable {
            let downloadedIDs = Set(
                offlineManager.visibleEntries(for: activeProfileID, isKidsMode: isKidsModeActive)
                    .filter { $0.serverId == item.serverId && $0.itemId == item.id && $0.state == .completed && offlineManager.resolvedLocalURL(for: $0) != nil }
                    .compactMap(\.episodeId)
            )
            let seasonEps = (item.seasons[currentEp.seasonNumber] ?? []).filter { downloadedIDs.contains($0.id) }
            if let idx = seasonEps.firstIndex(where: { $0.id == currentEp.id }), idx + 1 < seasonEps.count { return true }
            return item.seasons.keys.sorted().filter { $0 > currentEp.seasonNumber }.contains { sNum in
                (item.seasons[sNum] ?? []).contains { downloadedIDs.contains($0.id) }
            }
        }
        if item.isLiveCoreItem {
            if let exactHasNext = liveCurrentEpisodeHasNext {
                return exactHasNext
            }
            return true
        }
        let seasonEps = item.seasons[currentEp.seasonNumber] ?? []
        if let idx = seasonEps.firstIndex(where: { $0.id == currentEp.id }), idx + 1 < seasonEps.count { return true }
        return item.seasons.keys.sorted().filter { $0 > currentEp.seasonNumber }.contains { !(item.seasons[$0] ?? []).isEmpty }
    }

    public func triggerPreviousEpisode() {
        activeEpisodeAdvanceTask?.cancel()
        activeEpisodeAdvanceTask = Task { @MainActor [weak self] in
            await self?.playPreviousEpisodeIfAvailable()
        }
    }

    public func triggerNextEpisode() {
        activeEpisodeAdvanceTask?.cancel()
        activeEpisodeAdvanceTask = Task { @MainActor [weak self] in
            await self?.playNextEpisodeIfAvailable()
        }
    }

    public func playPreviousEpisodeIfAvailable() async {
        guard let item = nowPlayingItem,
              item.kind == .series,
              let currentEp = nowPlayingEpisode,
              isPresentingPlayer
        else {
            return
        }
        let expectedLaunchGen = generationTracker.current(for: .playbackLaunch)
        let expectedProfile = activeProfileID
        let expectedServer = item.serverId
        let expectedEpID = currentEp.id

        let seasonEps = item.seasons[currentEp.seasonNumber] ?? []
        if let idx = seasonEps.firstIndex(where: { $0.id == currentEp.id }), idx > 0 {
            let prevEp = seasonEps[idx - 1]
            await startPlayback(item: item, episode: prevEp, sourceID: nil, restartFromZero: true)
            if isPresentingPlayer, nowPlayingEpisode?.id == prevEp.id, !playerEngine.state.isFailed {
                emitTransientPlayerHUD(systemImage: "backward.end.fill", text: "已切换至上一集 \(prevEp.codeLabel)")
            }
            return
        }
        let prevSeasonNum = currentEp.seasonNumber - 1
        if prevSeasonNum >= 1, let prevSeasonEps = item.seasons[prevSeasonNum], let lastOfPrev = prevSeasonEps.last {
            selectedDetailSeason = prevSeasonNum
            await startPlayback(item: item, episode: lastOfPrev, sourceID: nil, restartFromZero: true)
            if isPresentingPlayer, nowPlayingEpisode?.id == lastOfPrev.id, !playerEngine.state.isFailed {
                emitTransientPlayerHUD(systemImage: "backward.end.fill", text: "已切换至上一季 \(lastOfPrev.codeLabel)")
            }
            return
        }

        // Live server fallback: hydrate current season or previous season on demand (`[C6-P2-04]`)!
        if item.isLiveCoreItem, let coreClient {
            if let ctx = try? await coreClient.episodePlaybackContext(itemId: currentEp.id) {
                guard isPresentingPlayer,
                      generationTracker.current(for: .playbackLaunch) == expectedLaunchGen,
                      activeProfileID == expectedProfile,
                      activeServerID == expectedServer,
                      nowPlayingEpisode?.id == expectedEpID
                else { return }
                let mappedCurrent = Self.mapLiveEpisodes(ctx.seasonEpisodes, seriesID: item.id, fallbackSeason: currentEp.seasonNumber)
                if !mappedCurrent.isEmpty {
                    mutateCatalogItemEverywhere(itemID: item.id, serverID: expectedServer) { target in
                        target.seasons[currentEp.seasonNumber] = mappedCurrent
                    }
                    if let curIdx = mappedCurrent.firstIndex(where: { $0.id == currentEp.id }), curIdx > 0 {
                        let prevEp = mappedCurrent[curIdx - 1]
                        await startPlayback(item: item, episode: prevEp, sourceID: nil, restartFromZero: true)
                        if isPresentingPlayer, nowPlayingEpisode?.id == prevEp.id, !playerEngine.state.isFailed {
                            emitTransientPlayerHUD(systemImage: "backward.end.fill", text: "已切换至上一集 \(prevEp.codeLabel)")
                        }
                        return
                    }
                }
            }
            if prevSeasonNum >= 1,
               let rawSeasons = try? await coreClient.seasons(seriesId: item.id),
               let prevSeasonInfo = rawSeasons.first(where: { Int($0.seasonNumber ?? 0) == prevSeasonNum }),
               let rawPrevEps = try? await coreClient.episodes(seriesId: item.id, seasonId: prevSeasonInfo.id)
            {
                guard isPresentingPlayer,
                      generationTracker.current(for: .playbackLaunch) == expectedLaunchGen,
                      activeProfileID == expectedProfile,
                      activeServerID == expectedServer,
                      nowPlayingEpisode?.id == expectedEpID
                else { return }
                let mappedPrev = Self.mapLiveEpisodes(rawPrevEps, seriesID: item.id, fallbackSeason: prevSeasonNum)
                mutateCatalogItemEverywhere(itemID: item.id, serverID: expectedServer) { target in
                    target.seasons[prevSeasonNum] = mappedPrev
                }
                if let lastOfPrev = mappedPrev.last {
                    selectedDetailSeason = prevSeasonNum
                    await startPlayback(item: item, episode: lastOfPrev, sourceID: nil, restartFromZero: true)
                    if isPresentingPlayer, nowPlayingEpisode?.id == lastOfPrev.id, !playerEngine.state.isFailed {
                        emitTransientPlayerHUD(systemImage: "backward.end.fill", text: "已切换至上一季 \(lastOfPrev.codeLabel)")
                    }
                    return
                }
            }
        }
        emitTransientPlayerHUD(systemImage: "backward.end", text: "已是第一集")
    }

    public func skipIntroWithUndo() {
        let introStart = nowPlayingEpisode?.introStartSec ?? nowPlayingItem?.introStartSec ?? 0
        guard let introEnd = nowPlayingEpisode?.introEndSec ?? nowPlayingItem?.introEndSec,
              introEnd > introStart
        else {
            return
        }
        let previousPosition = playerEngine.currentTimeSec
        hasSkippedIntroForCurrentSession = true
        autoSkipUndoneForCurrentSession = false
        playerEngine.seek(to: introEnd, userInitiated: true)
        presentToast("已跳过片头", actionTitle: "撤销") { [weak self] in
            guard let self else { return }
            // Keep `hasSkippedIntroForCurrentSession = true` so `onFrequentTimeUpdate` NEVER re-triggers
            // an infinite auto-skip loop 0.4s later, while `autoSkipUndoneForCurrentSession = true` keeps
            // the manual "跳过片头" pill available if the user decides to skip manually (`[A-P1-1]`)!
            self.hasSkippedIntroForCurrentSession = true
            self.autoSkipUndoneForCurrentSession = true
            self.playerEngine.seek(to: max(0, previousPosition), userInitiated: true)
        }
    }

    public func mountScopedLocalSubtitle(fileURL: URL) {
        guard !isKidsModeActive && !isSwitchingProfile else {
            presentToast("儿童模式下已锁定外部字幕导入")
            return
        }
        guard isPresentingPlayer, nowPlayingItem != nil else {
            presentToast("请先开始播放影片后再挂载外挂字幕")
            return
        }
        do {
            let track = try playerEngine.mountLocalSubtitle(fileURL: fileURL)
            if let key = currentSubtitleScopeKey() {
                var list = scopedSubtitles[key] ?? []
                if !list.contains(fileURL) {
                    list.append(fileURL)
                    scopedSubtitles[key] = list
                }
            }
            emitTransientPlayerHUD(systemImage: "captions.bubble.fill", text: "已挂载字幕「\(track.title)」")
        } catch {
            presentToast(FramaRedactor.userFacingMessage(for: error))
        }
    }

    private func buildFallbackPreferredTrackSelection() -> RememberedTrackSelection? {
        let prefAudio = preferredAudioLanguageCode.trimmingCharacters(in: .whitespacesAndNewlines)
        let prefSub = preferredSubtitleLanguageCode.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !prefAudio.isEmpty || !prefSub.isEmpty else { return nil }
        return RememberedTrackSelection(
            exactSourceMatch: false,
            audioLanguage: prefAudio.isEmpty ? nil : prefAudio,
            audioLabel: nil,
            audioCodec: nil,
            audioTrackIndex: nil,
            subtitleMode: prefSub == "off" ? "off" : "track",
            subtitleLanguage: (prefSub.isEmpty || prefSub == "off") ? nil : prefSub,
            subtitleLabel: nil,
            subtitleCodec: nil,
            subtitleTrackIndex: nil,
            subtitleExternalId: nil
        )
    }

    /// Online subtitle search is strictly scoped to live remote Emby / Jellyfin items per `DESIGN_SYSTEM.md` §2.4
    /// (NEVER exposed for local video files opened via `⌘O`/drag-drop, offline/showcase items, nor Plex / fnOS servers `[B-P1-02]`)!
    public var supportsOnlineSubtitleSearch: Bool {
        guard let item = nowPlayingItem,
              item.isLiveCoreItem,
              item.localMediaFileURL == nil
        else { return false }
        let kind = servers.first(where: { $0.id == item.serverId })?.serverKind ?? activeServer?.serverKind
        return kind == .emby || kind == .jellyfin
    }

    public func searchOnlineSubtitles(language: String? = nil) async {
        guard let item = nowPlayingItem else { return }
        guard supportsOnlineSubtitleSearch, let coreClient else {
            remoteSubtitleCandidates = []
            presentToast("当前片源或协议不支持服务器在线字幕搜索，可直接载入本地 .ass / .srt 字幕")
            return
        }
        let effectiveLanguage: String = {
            if let explicit = language?.trimmingCharacters(in: .whitespacesAndNewlines), !explicit.isEmpty {
                return explicit
            }
            let pref = preferredSubtitleLanguageCode.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
            if pref.isEmpty || pref == "off" { return "chi" }
            if pref == "zht" { return "chi" }
            return pref
        }()
        let token = generationTracker.issue(for: .subtitleSearch)
        let expectedItemID = item.id
        let expectedEpisodeID = nowPlayingEpisode?.id
        isSearchingRemoteSubtitles = true
        defer {
            if generationTracker.isCurrent(token, for: .subtitleSearch) {
                isSearchingRemoteSubtitles = false
            }
        }

        let targetID = expectedEpisodeID ?? expectedItemID
        do {
            let list = try await coreClient.searchRemoteSubtitles(itemId: targetID, language: effectiveLanguage)
            guard generationTracker.isCurrent(token, for: .subtitleSearch),
                  nowPlayingItem?.id == expectedItemID,
                  nowPlayingEpisode?.id == expectedEpisodeID
            else { return }
            remoteSubtitleCandidates = list
            if list.isEmpty {
                presentToast("服务器未找到匹配的在线字幕")
            }
        } catch {
            guard generationTracker.isCurrent(token, for: .subtitleSearch) else { return }
            presentToast("在线字幕检索失败：\(FramaRedactor.userFacingMessage(for: error))")
        }
    }

    public func downloadAndMountRemoteSubtitle(_ candidate: RemoteSubtitleCandidate) async {
        guard let item = nowPlayingItem, supportsOnlineSubtitleSearch, let coreClient else { return }
        guard canMutateActiveRemoteServer else {
            presentToast("儿童模式下不可修改家庭媒体库在线字幕")
            return
        }
        let expectedProfile = activeProfileID
        let expectedServer = item.serverId
        let expectedLaunchTok = generationTracker.current(for: .playbackLaunch)
        let expectedItemID = item.id
        let expectedEpisodeID = nowPlayingEpisode?.id
        let expectedSourceID = nowPlayingSource?.id
        let wasPlayingBeforeDownload = playerEngine.state.isActivePlaying
        let targetID = expectedEpisodeID ?? expectedItemID
        do {
            try await coreClient.downloadRemoteSubtitle(itemId: targetID, subtitleId: candidate.id)
            guard isPresentingPlayer,
                  activeProfileID == expectedProfile,
                  activeServerID == expectedServer,
                  generationTracker.isCurrent(expectedLaunchTok, for: .playbackLaunch),
                  nowPlayingItem?.id == expectedItemID,
                  nowPlayingEpisode?.id == expectedEpisodeID,
                  nowPlayingSource?.id == expectedSourceID
            else { return }
            let exactSec = playerEngine.currentTimeSec
            presentToast("已下载在线字幕至媒体服，正在无缝加载新轨道…")
            await startPlayback(
                item: item,
                episode: nowPlayingEpisode,
                sourceID: expectedSourceID,
                restartFromZero: false,
                bypassCellularConfirm: true,
                explicitStartPositionSec: exactSec > 0.5 ? exactSec : nil
            )
            if !wasPlayingBeforeDownload {
                playerEngine.pause()
            }
        } catch {
            presentToast("下载在线字幕失败：\(FramaRedactor.userFacingMessage(for: error))")
        }
    }

    public func setAudioOnlyBackgroundDramaMode(_ enabled: Bool) {
        if enabled && pipController.isActive {
            pipController.stopIfActive()
            playerEngine.endOnDemandPiPHandoffIfNeeded()
        }
        pipController.setAutomaticInlinePiPEnabled(!enabled)
        playerEngine.setAudioOnlyBackgroundMode(enabled)
        presentToast(enabled ? "已开启后台省电听剧" : "已恢复视频画面")
    }

    private func persistPlaybackTogglesToCoreIfPermitted() {
        guard let coreClient, !isReusingParentServerInKidsMode else { return }
        let skipIntro = autoSkipIntroEnabled
        let nextEp = autoPlayNextEpisodeEnabled
        Task {
            if var prefs = try? await coreClient.appPreferences() {
                prefs.autoSkipIntro = skipIntro
                prefs.autoPlayNextEpisode = nextEp
                _ = try? await coreClient.saveAppPreferences(prefs)
            }
        }
    }

    public func updateSubtitleScalePreference(_ scale: Double) {
        let clamped = max(0.6, min(2.0, scale))
        playerEngine.setSubtitleScale(clamped)
        preferencesStore.set(clamped, forKey: "frama.pref.subtitleScale")
        guard let coreClient, !isReusingParentServerInKidsMode else { return }
        Task {
            if var prefs = try? await coreClient.appPreferences() {
                prefs.subtitleScale = Float(clamped)
                _ = try? await coreClient.saveAppPreferences(prefs)
            }
        }
    }

    public func updateToneMappingPreference(_ mode: FramaToneMappingMode) {
        playerEngine.setToneMappingMode(mode)
        preferencesStore.set(mode.rawValue, forKey: "frama.pref.toneMappingMode")
    }

    public func updateAspectModePreference(_ mode: FramaAspectMode) {
        playerEngine.setAspectMode(mode)
        preferencesStore.set(mode.rawValue, forKey: "frama.pref.aspectMode")
    }

    public func updateCustomSkipDurations(introEndSec: Double?, outroDurationSec: Double?) async {
        guard let item = nowPlayingItem else { return }
        if item.isLiveCoreItem && isReusingParentServerInKidsMode {
            presentToast("儿童模式下不可修改家庭剧集跳过偏好")
            return
        }
        let cleanIntro = introEndSec.flatMap { $0 > 0 ? $0 : nil }
        let cleanOutro = outroDurationSec.flatMap { $0 > 0 ? $0 : nil }
        let effDur = max(playerEngine.durationSec, nowPlayingEpisode?.durationSec ?? item.durationSec)
        let newCreditsStart = cleanOutro.flatMap { dur in effDur > dur ? (effDur - dur) : nil }

        mutateCatalogItemEverywhere(itemID: item.id, serverID: item.serverId) { target in
            if let cleanIntro {
                target.introStartSec = 0
                target.introEndSec = cleanIntro
            } else if introEndSec == 0 {
                target.introStartSec = nil
                target.introEndSec = nil
            }
            if let newCreditsStart {
                target.creditsStartSec = newCreditsStart
            } else if outroDurationSec == 0 {
                target.creditsStartSec = nil
            }
            // Propagate custom skip calibration across all already-loaded episodes of this series (`[A11-P1-05]`)!
            for sKey in target.seasons.keys {
                guard var epList = target.seasons[sKey] else { continue }
                for eIdx in epList.indices {
                    let existingEp = epList[eIdx]
                    let epDur = existingEp.durationSec > 0 ? existingEp.durationSec : effDur
                    let epCredits = cleanOutro.flatMap { dur in epDur > dur ? (epDur - dur) : nil }
                    epList[eIdx] = CinemaEpisodeDescriptor(
                        id: existingEp.id,
                        seriesId: existingEp.seriesId,
                        seasonNumber: existingEp.seasonNumber,
                        episodeNumber: existingEp.episodeNumber,
                        title: existingEp.title,
                        overview: existingEp.overview,
                        durationSec: existingEp.durationSec,
                        watchedSec: existingEp.watchedSec,
                        isPlayed: existingEp.isPlayed,
                        stillArtwork: existingEp.stillArtwork,
                        introStartSec: cleanIntro != nil ? 0 : (introEndSec == 0 ? nil : existingEp.introStartSec),
                        introEndSec: cleanIntro ?? (introEndSec == 0 ? nil : existingEp.introEndSec),
                        creditsStartSec: epCredits ?? (outroDurationSec == 0 ? nil : existingEp.creditsStartSec)
                    )
                }
                target.seasons[sKey] = epList
            }
        }
        if let refreshedSeries = catalogIndexByKey[Self.catalogKey(serverID: item.serverId, itemID: item.id)] {
            nowPlayingItem = refreshedSeries
        }
        if var ep = nowPlayingEpisode {
            let updatedEp = CinemaEpisodeDescriptor(
                id: ep.id,
                seriesId: ep.seriesId,
                seasonNumber: ep.seasonNumber,
                episodeNumber: ep.episodeNumber,
                title: ep.title,
                overview: ep.overview,
                durationSec: ep.durationSec,
                watchedSec: ep.watchedSec,
                isPlayed: ep.isPlayed,
                stillArtwork: ep.stillArtwork,
                introStartSec: cleanIntro != nil ? 0 : (introEndSec == 0 ? nil : ep.introStartSec),
                introEndSec: cleanIntro ?? (introEndSec == 0 ? nil : ep.introEndSec),
                creditsStartSec: newCreditsStart ?? (outroDurationSec == 0 ? nil : ep.creditsStartSec)
            )
            ep = updatedEp
            nowPlayingEpisode = ep
        }

        if item.isLiveCoreItem, let coreClient {
            let scopeID = item.seriesId ?? item.id
            let introMs = cleanIntro.map { UInt64(($0 * 1000.0).rounded()) }
            let outroMs = cleanOutro.map { UInt64(($0 * 1000.0).rounded()) }
            try? await coreClient.saveSeriesSkipPreference(
                seriesId: scopeID,
                introEndMs: introMs,
                outroDurationMs: outroMs
            )
        }
        if cleanIntro == nil && cleanOutro == nil {
            presentToast("已恢复本剧章节默认片头片尾标记")
        } else {
            let introPart = cleanIntro.map { "片头 \(Int($0))s" } ?? "默认片头"
            let outroPart = cleanOutro.map { "片尾 \(Int($0))s" } ?? "默认片尾"
            presentToast("已保存跳过偏好（\(introPart) · \(outroPart)）")
        }
    }

    public func capturePlayerScreenshot() {
        Task { await captureCurrentFrameWithFeedback() }
    }

    public func persistAutoSkipIntroPreference(_ enabled: Bool) {
        autoSkipIntroEnabled = enabled
        guard let coreClient, !isReusingParentServerInKidsMode else { return }
        Task {
            if var prefs = try? await coreClient.appPreferences() {
                prefs.autoSkipIntro = enabled
                _ = try? await coreClient.saveAppPreferences(prefs)
            }
        }
    }

    public func persistAutoPlayNextEpisodePreference(_ enabled: Bool) {
        autoPlayNextEpisodeEnabled = enabled
        guard let coreClient, !isReusingParentServerInKidsMode else { return }
        Task {
            if var prefs = try? await coreClient.appPreferences() {
                prefs.autoPlayNextEpisode = enabled
                _ = try? await coreClient.saveAppPreferences(prefs)
            }
        }
    }

    /// Synchronous player UI/session state teardown shared by `stopAndClosePlayer()` and `openDetail(for:)`
    /// so closing a player IMMEDIATELY dismisses playback-scoped toasts, undo closures, and cellular alerts (`[A-01, C-P1-04]`).
    @discardableResult
    private func resetPresentingPlayerStateSynchronously() -> UInt64 {
        let closingGen = generationTracker.issue(for: .playbackLaunch)
        _ = generationTracker.issue(for: .subtitleSearch)
        committedPlaybackSessionToken = 0
        activePlaybackLaunchTask?.cancel()
        activePlaybackLaunchTask = nil
        activeEpisodeAdvanceTask?.cancel()
        activeEpisodeAdvanceTask = nil

        let finalPos = playerEngine.currentTimeSec
        let finalDur = playerEngine.durationSec
        persistLocalProgress(positionSec: finalPos, isStopping: true, explicitDurationSec: finalDur)

        pipController.stopIfActive()
        pipController.setAutomaticInlinePiPEnabled(true)
        playerEngine.setSuppressNativeTextSubtitles(false)
        nowPlaying.deactivate()
        releaseActiveLocalSecurityScopedResource()
        cancelAutoNextCountdown(markDismissedForSession: false)
        hasDismissedOutroCountdownForCurrentSession = false
        transientHUDDismissTask?.cancel()
        transientHUDDismissTask = nil
        transientPlayerHUD = nil
        // Dismiss any active player toast & undo closure (e.g. "正在连播..." / "已跳过片头[撤销]") + cellular closures
        dismissToast()
        isPresentingCellularOriginalAlert = false
        pendingCellularPlaybackAction = nil
        pendingCellularPowerSavingAction = nil
        activeOfflinePlayingEntryID = nil
        nowPlayingItem = nil
        nowPlayingEpisode = nil
        nowPlayingSource = nil
        isPresentingPlayer = false
        isMinimizedForActivePiP = false
        isPlayerInspectorVisible = false
        isPlayerTouchLocked = false
        isFloatOnTopEnabled = false
        isMiniPlayerModeEnabled = false
        isCompactMacPlayerWindow = false
        sleepTimerPreset = .off

        enqueueFinalizationForActiveLiveSession(positionSec: finalPos)
        return closingGen
    }

    /// Idempotent serialized session teardown: cancels in-flight launch, shuts down player,
    /// reports `.stopped` through FIFO `PlaybackEventSerialQueue`, and revokes loopback relay.
    public func stopAndClosePlayer() async {
        _ = resetPresentingPlayerStateSynchronously()
        await playerEngine.shutdownAsync()
        await playbackEventQueue.flushAndWait()
    }

    public func flushPendingPlaybackEventsBeforeTermination() async {
        releaseActiveLocalSecurityScopedResource()
        if hasActivePlaybackSession {
            let finalPos = playerEngine.currentTimeSec
            persistLocalProgress(positionSec: finalPos, isStopping: true, explicitDurationSec: playerEngine.durationSec)
            if let plan = activeLivePlaybackPlan {
                activeLivePlaybackPlan = nil
                if let coreClient {
                    if !isReusingParentServerInKidsMode {
                        let stopInput = PlaybackEventInput(
                            clientSessionId: plan.clientSessionId,
                            serverId: plan.serverId,
                            itemId: plan.itemId,
                            mediaSourceId: plan.mediaSourceId,
                            playSessionId: plan.playSessionId,
                            kind: .stopped,
                            positionMs: UInt64(max(0, finalPos) * 1000),
                            isPaused: true
                        )
                        // Direct synchronous SQLite offline-queue persistence (<5ms, zero network wait!)
                        _ = try? await coreClient.persistStoppedPlaybackImmediately(stopInput)
                    }
                    await coreClient.revokePlaybackRelay(clientSessionId: plan.clientSessionId)
                }
            }
        }
        // Deterministically await all immediate local SQLite progress writes (including a window-close just <100ms before ⌘Q)!
        let snapshotImmediate = Array(pendingImmediatePersistenceTasks.values)
        for task in snapshotImmediate {
            await task.value
        }
        // Best-effort bounded drain (<= 250ms) so slow/unreachable remote servers never block ⌘Q termination!
        let flushTask = Task { await playbackEventQueue.flushAndWait() }
        try? await Task.sleep(nanoseconds: 250_000_000)
        flushTask.cancel()
    }

    private func enqueueFinalizationForActiveLiveSession(positionSec: Double) {
        guard let plan = activeLivePlaybackPlan else { return }
        activeLivePlaybackPlan = nil
        guard let coreClient else { return }
        let skipServerWrite = isReusingParentServerInKidsMode
        let stopInput = PlaybackEventInput(
            clientSessionId: plan.clientSessionId,
            serverId: plan.serverId,
            itemId: plan.itemId,
            mediaSourceId: plan.mediaSourceId,
            playSessionId: plan.playSessionId,
            kind: .stopped,
            positionMs: UInt64(max(0, positionSec) * 1000),
            isPaused: true
        )
        let sessionID = plan.clientSessionId
        // 1. Immediate SQLite-only Stopped journal write (<1ms) bypassing any stalled prior HTTP task in playbackEventQueue (`[C6-P1-03]`)!
        let immediateTask = Task {
            if !skipServerWrite {
                _ = try? await coreClient.persistStoppedPlaybackImmediately(stopInput)
            }
        }
        let trackID = UUID()
        pendingImmediatePersistenceTasks[trackID] = immediateTask
        Task { [weak self] in
            await immediateTask.value
            await MainActor.run {
                _ = self?.pendingImmediatePersistenceTasks.removeValue(forKey: trackID)
            }
        }
        // 2. Replay queued Stopped event to remote server via Compare-And-Guard & revoke loopback relay in serial order!
        playbackEventQueue.enqueue {
            await immediateTask.value
            if !skipServerWrite {
                _ = try? await coreClient.flushOfflinePlaybackEvents()
            }
            await coreClient.revokePlaybackRelay(clientSessionId: sessionID)
        }
    }

    // MARK: - Real Sleep Timer Countdown Task

    private func rescheduleSleepTimer() {
        sleepTimerCountdownTask?.cancel()
        sleepTimerCountdownTask = nil

        guard sleepTimerPreset.rawValue > 0 else {
            sleepTimerRemainingSec = nil
            return
        }
        let totalSeconds = sleepTimerPreset.rawValue * 60
        sleepTimerRemainingSec = totalSeconds

        sleepTimerCountdownTask = Task { @MainActor [weak self] in
            var remain = totalSeconds
            while remain > 0 && !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                if Task.isCancelled { return }
                guard let self else { return }
                if self.playerEngine.state.isActivePlaying {
                    remain -= 1
                    self.sleepTimerRemainingSec = remain
                }
            }
            guard !Task.isCancelled, let self else { return }
            self.playerEngine.pause()
            self.sleepTimerPreset = .off
            self.sleepTimerRemainingSec = nil
            self.presentToast("睡眠定时已到，已自动为您暂停播放")
        }
    }

    public func emitTransientPlayerHUD(systemImage: String, text: String) {
        transientHUDDismissTask?.cancel()
        let next = TransientPlayerFeedbackHUD(systemImage: systemImage, text: text)
        transientPlayerHUD = next
        let expectedID = next.id
        transientHUDDismissTask = Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: 1_150_000_000)
            guard !Task.isCancelled, let self, self.transientPlayerHUD?.id == expectedID else { return }
            self.transientPlayerHUD = nil
        }
    }

    public func handleAppEnteredBackground() {
        resumingForegroundDownloadIDs.removeAll()
        offlineManager.checkpointInFlightForBackgroundSuspension()
        // Immediately persist active playback progress locally + into SQLite offline queue so an iOS Jetsam
        // kill in background NEVER drops the last <=12s of online or offline watch progress (`[CD-03]`)!
        if hasActivePlaybackSession {
            let currentPos = playerEngine.currentTimeSec
            persistLocalProgress(positionSec: currentPos, isStopping: false, explicitDurationSec: playerEngine.durationSec)
            if let plan = activeLivePlaybackPlan, !isReusingParentServerInKidsMode, let coreClient {
                let snapshotInput = PlaybackEventInput(
                    clientSessionId: plan.clientSessionId,
                    serverId: plan.serverId,
                    itemId: plan.itemId,
                    mediaSourceId: plan.mediaSourceId,
                    playSessionId: plan.playSessionId,
                    kind: .progress,
                    positionMs: UInt64(max(0, currentPos) * 1000),
                    isPaused: !playerEngine.state.isActivePlaying
                )
                let taskKey = UUID()
                let bgTask = Task { @MainActor [weak self] in
                    _ = try? await coreClient.persistStoppedPlaybackImmediately(snapshotInput)
                    self?.pendingImmediatePersistenceTasks.removeValue(forKey: taskKey)
                }
                pendingImmediatePersistenceTasks[taskKey] = bgTask
            }
        }
    }

    /// Deterministically awaits all in-flight immediate SQLite snapshot tasks before iOS releases `beginBackgroundTask` (`[R11-CD-P2-05]`).
    public func flushPendingImmediatePersistence() async {
        let tasks = Array(pendingImmediatePersistenceTasks.values)
        for task in tasks {
            await task.value
        }
    }

    public func handleAppBecameActive() {
        for entry in offlineManager.queuedEntriesReadyForForegroundResume() where entry.profileId == activeProfileID {
            guard !resumingForegroundDownloadIDs.contains(entry.id) else { continue }
            resumingForegroundDownloadIDs.insert(entry.id)
            retryOfflineDownload(entry)
            let id = entry.id
            Task { @MainActor [weak self] in
                try? await Task.sleep(nanoseconds: 1_500_000_000)
                self?.resumingForegroundDownloadIDs.remove(id)
            }
        }
    }

    public func dismissTransientPlayerHUD() {
        transientHUDDismissTask?.cancel()
        transientHUDDismissTask = nil
        transientPlayerHUD = nil
    }

    // MARK: - Keyboard Shortcut Dispatcher (Protected by TextInputFocusGuard)

    @discardableResult
    public func handleSingleKeyShortcut(_ key: String) -> Bool {
        guard !TextInputFocusGuard.isEditingText(explicitFocusFlag: isTextInputFocused) else {
            return false
        }
        guard !hasAnyModalPresented else {
            return false
        }
        guard isPresentingPlayer else { return false }
        if isPlayerTouchLocked {
            emitTransientPlayerHUD(systemImage: "lock.fill", text: "屏幕已锁定，点击右上角锁头解锁")
            return true
        }

        switch key.lowercased() {
        case " ", "space":
            playerEngine.togglePlayPause()
            if !playerEngine.state.isActivePlaying {
                nowPlaying.notifyManualPause()
            }
            emitTransientPlayerHUD(
                systemImage: playerEngine.state.isActivePlaying ? "play.fill" : "pause.fill",
                text: playerEngine.state.isActivePlaying ? "继续播放" : "已暂停"
            )
            syncSystemNowPlayingMetadata()
            return true
        case "left":
            playerEngine.seekRelative(by: -10)
            emitTransientPlayerHUD(systemImage: "gobackward.10", text: "快退 10 秒")
            return true
        case "right":
            playerEngine.seekRelative(by: 10)
            emitTransientPlayerHUD(systemImage: "goforward.10", text: "快进 10 秒")
            return true
        case "up":
            playerEngine.setVolume(playerEngine.volumePercent + 5)
            emitTransientPlayerHUD(
                systemImage: "speaker.wave.2.fill",
                text: "音量 \(Int(playerEngine.volumePercent.rounded()))%"
            )
            return true
        case "down":
            playerEngine.setVolume(playerEngine.volumePercent - 5)
            emitTransientPlayerHUD(
                systemImage: playerEngine.volumePercent <= 0.5 ? "speaker.slash.fill" : "speaker.wave.2.fill",
                text: "音量 \(Int(playerEngine.volumePercent.rounded()))%"
            )
            return true
        case "m":
            playerEngine.setMuted(!playerEngine.isMuted)
            emitTransientPlayerHUD(
                systemImage: playerEngine.isMuted ? "speaker.slash.fill" : "speaker.wave.2.fill",
                text: playerEngine.isMuted ? "已静音" : "已取消静音（\(Int(playerEngine.volumePercent.rounded()))%）"
            )
            return true
        case "h":
            isPlayerPureCleanMode.toggle()
            if !isPlayerPureCleanMode {
                emitTransientPlayerHUD(systemImage: "slider.horizontal.3", text: "已显示播控栏")
            }
            return true
        case "[":
            playerEngine.setSpeed(max(0.5, playerEngine.playbackSpeed - 0.25))
            emitTransientPlayerHUD(
                systemImage: "gauge.with.needle",
                text: String(format: "倍速 %.2g×", playerEngine.playbackSpeed)
            )
            return true
        case "]":
            playerEngine.setSpeed(min(3.0, playerEngine.playbackSpeed + 0.25))
            emitTransientPlayerHUD(
                systemImage: "gauge.with.needle",
                text: String(format: "倍速 %.2g×", playerEngine.playbackSpeed)
            )
            return true
        case "0", "=":
            playerEngine.setSpeed(1.0)
            emitTransientPlayerHUD(systemImage: "gauge.with.needle", text: "倍速 1.0×")
            return true
        case ".":
            playerEngine.stepFrame(forward: true)
            emitTransientPlayerHUD(systemImage: "forward.frame.fill", text: "下一帧")
            return true
        case ",":
            playerEngine.stepFrame(forward: false)
            emitTransientPlayerHUD(systemImage: "backward.frame.fill", text: "上一帧")
            return true
        case "tab":
            let introStart = nowPlayingEpisode?.introStartSec ?? nowPlayingItem?.introStartSec ?? 0
            let introEnd = nowPlayingEpisode?.introEndSec ?? nowPlayingItem?.introEndSec ?? 0
            if introEnd > introStart && playerEngine.currentTimeSec >= introStart && playerEngine.currentTimeSec < introEnd {
                skipIntroWithUndo()
                return true
            }
            return false
        case "a":
            cycleAudioTrackWithToast()
            return true
        case "s":
            cycleSubtitleTrackWithToast()
            return true
        case "z":
            playerEngine.setSubtitleDelay(seconds: playerEngine.subtitleDelaySec - 0.1)
            emitTransientPlayerHUD(
                systemImage: "captions.bubble",
                text: String(format: "字幕时间轴 %+.1f 秒", playerEngine.subtitleDelaySec)
            )
            return true
        case "x":
            playerEngine.setSubtitleDelay(seconds: playerEngine.subtitleDelaySec + 0.1)
            emitTransientPlayerHUD(
                systemImage: "captions.bubble",
                text: String(format: "字幕时间轴 %+.1f 秒", playerEngine.subtitleDelaySec)
            )
            return true
        case "n":
            triggerNextEpisode()
            return true
        case "p":
            triggerPreviousEpisode()
            return true
        default:
            return false
        }
    }

    public func cycleAudioTrackWithToast() {
        let tracks = playerEngine.audioTracks
        guard !tracks.isEmpty else {
            emitTransientPlayerHUD(systemImage: "speaker.wave.2", text: "当前片源仅含默认音轨")
            return
        }
        let currentIdx = tracks.firstIndex(where: { $0.mpvTrackID == playerEngine.selectedAudioTrackID }) ?? 0
        let next = tracks[(currentIdx + 1) % tracks.count]
        playerEngine.selectAudioTrack(next.mpvTrackID)
        emitTransientPlayerHUD(systemImage: "speaker.wave.2.fill", text: "音轨：\(next.title)")
    }

    public func cycleSubtitleTrackWithToast() {
        let tracks = playerEngine.subtitleTracks
        guard !tracks.isEmpty else {
            emitTransientPlayerHUD(systemImage: "captions.bubble", text: "当前未挂载可切换的字幕轨道")
            return
        }
        let curID = playerEngine.selectedSubtitleTrackID ?? 0
        if curID == 0 {
            playerEngine.selectSubtitleTrack(tracks[0].mpvTrackID)
            emitTransientPlayerHUD(systemImage: "captions.bubble.fill", text: "字幕：\(tracks[0].title)")
        } else if let idx = tracks.firstIndex(where: { $0.mpvTrackID == curID }), idx + 1 < tracks.count {
            let next = tracks[idx + 1]
            playerEngine.selectSubtitleTrack(next.mpvTrackID)
            emitTransientPlayerHUD(systemImage: "captions.bubble.fill", text: "字幕：\(next.title)")
        } else {
            playerEngine.selectSubtitleTrack(nil)
            emitTransientPlayerHUD(systemImage: "captions.bubble", text: "已关闭字幕")
        }
    }

    // MARK: - Toast Presentation

    public func cancelAutoNextCountdown(markDismissedForSession: Bool = true) {
        outroCountdownTask?.cancel()
        outroCountdownTask = nil
        autoNextCountdownRemainingSec = nil
        if markDismissedForSession {
            hasDismissedOutroCountdownForCurrentSession = true
        }
    }

    public func confirmImmediateNextFromCountdown() {
        cancelAutoNextCountdown(markDismissedForSession: true)
        triggerNextEpisode()
    }

    private func startAutoNextOutroCountdownIfNeeded() {
        guard outroCountdownTask == nil,
              autoNextCountdownRemainingSec == nil,
              !hasDismissedOutroCountdownForCurrentSession,
              autoPlayNextEpisodeEnabled,
              sleepTimerPreset != .endOfEpisode,
              nowPlayingItem?.kind == .series,
              canPlayNextEpisode
        else {
            return
        }
        autoNextCountdownRemainingSec = 5
        postAccessibilityAnnouncement("已进入片尾，5 秒后将自动播放下一集")
        outroCountdownTask = Task { @MainActor [weak self] in
            var remain = 5
            while remain > 0 && !Task.isCancelled {
                try? await Task.sleep(nanoseconds: 1_000_000_000)
                if Task.isCancelled { return }
                guard let self, self.hasActivePlaybackSession, self.sleepTimerPreset != .endOfEpisode else { return }
                if self.playerEngine.state.isActivePlaying {
                    remain -= 1
                    self.autoNextCountdownRemainingSec = remain
                }
            }
            guard !Task.isCancelled, let self, self.hasActivePlaybackSession, self.sleepTimerPreset != .endOfEpisode else { return }
            self.outroCountdownTask = nil
            self.autoNextCountdownRemainingSec = nil
            self.hasDismissedOutroCountdownForCurrentSession = true
            self.triggerNextEpisode()
        }
    }

    public func postAccessibilityAnnouncement(_ text: String) {
        #if os(macOS)
        if NSWorkspace.shared.isVoiceOverEnabled, let app = NSApp {
            NSAccessibility.post(
                element: app,
                notification: .announcementRequested,
                userInfo: [
                    .announcement: text,
                    .priority: NSAccessibilityPriorityLevel.high.rawValue,
                ]
            )
        }
        #elseif canImport(UIKit)
        if UIAccessibility.isVoiceOverRunning {
            UIAccessibility.post(notification: .announcement, argument: text)
        }
        #endif
    }

    public func presentToast(
        _ message: String,
        actionTitle: String? = nil,
        severity: ToastSeverity? = nil,
        action: (@MainActor () -> Void)? = nil
    ) {
        let banner = UndoToastBanner(message: message, actionTitle: actionTitle, severity: severity)
        toastBanner = banner
        undoActionClosure = action
        if actionTitle != nil || banner.severity == .error {
            postAccessibilityAnnouncement(message)
        }
        let bannerID = banner.id
        Task { @MainActor [weak self] in
            try? await Task.sleep(nanoseconds: 3_600_000_000)
            if self?.toastBanner?.id == bannerID {
                self?.toastBanner = nil
                self?.undoActionClosure = nil
            }
        }
    }

    public func triggerToastUndoAction() {
        let action = undoActionClosure
        toastBanner = nil
        undoActionClosure = nil
        action?()
    }

    public func dismissToast() {
        toastBanner = nil
        undoActionClosure = nil
    }

    // MARK: - Private Mapping & Callbacks

    private func currentSubtitleScopeKey() -> SubtitleAttachmentScopeKey? {
        guard let item = nowPlayingItem else { return nil }
        return SubtitleAttachmentScopeKey(
            profileId: activeProfileID,
            serverId: item.serverId,
            itemId: item.id,
            episodeId: nowPlayingEpisode?.id ?? "movie",
            mediaSourceId: nowPlayingSource?.id ?? "default"
        )
    }

    private func activateNowPlayingSession() {
        nowPlaying.activate(
            callbacks: SystemNowPlayingController.Callbacks(
                isCurrentlyPlaying: { [weak self] in
                    self?.playerEngine.state.isActivePlaying ?? false
                },
                onPlay: { [weak self] in
                    self?.playerEngine.play()
                    self?.syncSystemNowPlayingMetadata()
                },
                onPause: { [weak self] in
                    self?.playerEngine.pause()
                    self?.syncSystemNowPlayingMetadata()
                },
                onTogglePlayPause: { [weak self] in
                    self?.playerEngine.togglePlayPause()
                    self?.syncSystemNowPlayingMetadata()
                },
                onSeekTo: { [weak self] (pos: Double) in
                    self?.playerEngine.seek(to: pos, userInitiated: true)
                    self?.syncSystemNowPlayingMetadata()
                },
                onSkipRelative: { [weak self] (delta: Double) in
                    self?.playerEngine.seekRelative(by: delta)
                    self?.syncSystemNowPlayingMetadata()
                },
                // Omit `onNextTrack` on Lock Screen / Control Center so iOS ALWAYS keeps `±10s` skip controls
                // in the primary slots and never presents a dead next-track button for movies (`[A7-P1-4]`)!
                onNextTrack: nil
            )
        )
    }

    private func bindPlayerCallbacks() {
        pipController.onRestoreUserInterface = { [weak self] in
            self?.restorePlayerFromPictureInPicture()
        }

        pipController.onDidStopPictureInPicture = { [weak self] in
            guard let self else { return }
            if self.isMinimizedForActivePiP {
                // User dismissed the system PiP floating window while browsing the library -> tear down cleanly (`[A8-P1-02]`)!
                Task { await self.stopAndClosePlayer() }
                return
            }
            #if os(macOS)
            let mainWindowVisible = (NSApp?.windows ?? []).contains { win in
                win.identifier?.rawValue == "frama-main-workbench" && win.isVisible
            }
            if !mainWindowVisible {
                // Prevent windowless ghost audio playback when macOS main window was closed during PiP (`[C8-P2-4]`)!
                Task { await self.stopAndClosePlayer() }
                return
            }
            #endif
            self.playerEngine.endOnDemandPiPHandoffIfNeeded()
        }

        pipController.onFailedToStartPictureInPicture = { [weak self] _ in
            guard let self else { return }
            self.playerEngine.endOnDemandPiPHandoffIfNeeded()
            self.presentToast("当前片源暂无法开启系统画中画，已保持主窗口播放")
        }

        offlineManager.onNetworkBecameReachable = { [weak self] in
            guard let self else { return }
            if let coreClient = self.coreClient, !self.isReusingParentServerInKidsMode {
                Task { _ = try? await coreClient.flushOfflinePlaybackEvents() }
            }
            if self.statusErrorMessage != nil || (self.activeServer?.isLiveCoreAccount == true && self.visibleItems.isEmpty) {
                Task { await self.reloadLiveServersAndHome() }
            }
        }

        offlineManager.onReturnedToWiFiWithPausedDownloads = { [weak self] pausedEntries in
            guard let self else { return }
            if let coreClient = self.coreClient, !self.isReusingParentServerInKidsMode {
                Task { _ = try? await coreClient.flushOfflinePlaybackEvents() }
            }
            for entry in pausedEntries where entry.profileId == self.activeProfileID {
                self.retryOfflineDownload(entry)
            }
        }

        offlineManager.onEnteredCellularNetwork = { [weak self] in
            guard let self else { return }
            self.networkPolicyGeneration &+= 1
            guard self.hasActivePlaybackSession,
                  self.activeOfflinePlayingEntryID == nil,
                  let item = self.nowPlayingItem
            else {
                return
            }
            let policy = self.offlineManager.cellularPolicy
            let isUnknownBitrate = (self.nowPlayingSource?.isBitrateKnown == false) || (self.nowPlayingSource == nil)
            let currentSourceBps = UInt64((self.nowPlayingSource?.bitrateMbps ?? 25.0) * 1_000_000.0)
            let exceedsCap = isUnknownBitrate || (policy.maxBitrateBps.map { currentSourceBps > $0 } ?? true)
            guard policy == .originalWithConfirmation || exceedsCap else { return }

            let exactPausedSec = self.playerEngine.currentTimeSec > 0.5 ? self.playerEngine.currentTimeSec : nil
            self.playerEngine.pause()
            let resumeEp = self.nowPlayingEpisode
            let resumeSourceID = self.nowPlayingSource?.id
            self.cellularAlertAllowsPowerSaving1080p = true
            self.pendingCellularPlaybackAction = { [weak self] in
                guard let self else { return }
                // The original stream is already loaded and simply paused on cellular transition (`[A11-P2-05]`):
                // resume instantaneously without tearing down and black-screening the active player session!
                self.playerEngine.play()
            }
            self.pendingCellularPowerSavingAction = { [weak self] in
                guard let self else { return }
                await self.startPlayback(
                    item: item,
                    episode: resumeEp,
                    sourceID: resumeSourceID,
                    restartFromZero: false,
                    bypassCellularConfirm: true,
                    allowUncappedCellularBitrate: false,
                    explicitStartPositionSec: exactPausedSec
                )
            }
            self.isPresentingCellularOriginalAlert = true
        }

        playerEngine.onFrequentTimeUpdate = { [weak self] posSec in
            guard let self,
                  self.hasActivePlaybackSession,
                  self.committedPlaybackSessionToken != 0,
                  self.committedPlaybackSessionToken == self.generationTracker.current(for: .playbackLaunch)
            else { return }
            if self.autoSkipIntroEnabled && !self.hasSkippedIntroForCurrentSession {
                let introStart = self.nowPlayingEpisode?.introStartSec ?? self.nowPlayingItem?.introStartSec ?? -1
                let introEnd = self.nowPlayingEpisode?.introEndSec ?? self.nowPlayingItem?.introEndSec ?? -1
                if introStart >= 0 && introEnd > introStart && posSec >= introStart && posSec < introEnd - 1.5 {
                    self.skipIntroWithUndo()
                }
            }
            if self.autoPlayNextEpisodeEnabled,
               self.sleepTimerPreset != .endOfEpisode,
               !self.hasDismissedOutroCountdownForCurrentSession,
               self.autoNextCountdownRemainingSec == nil,
               self.nowPlayingItem?.kind == .series
            {
                let effectiveDur = max(self.playerEngine.durationSec, self.nowPlayingEpisode?.durationSec ?? self.nowPlayingItem?.durationSec ?? 0)
                let fallbackCredits: Double? = effectiveDur >= 180
                    ? max(12.0, effectiveDur - min(45.0, max(15.0, effectiveDur * 0.06)))
                    : nil
                if let creditsStart = self.nowPlayingEpisode?.creditsStartSec ?? self.nowPlayingItem?.creditsStartSec ?? fallbackCredits,
                   creditsStart > 5,
                   posSec >= creditsStart
                {
                    self.startAutoNextOutroCountdownIfNeeded()
                }
            }
        }

        playerEngine.onPositionMilestone = { [weak self] posSec, isPaused in
            guard let self,
                  self.hasActivePlaybackSession,
                  self.committedPlaybackSessionToken != 0,
                  self.committedPlaybackSessionToken == self.generationTracker.current(for: .playbackLaunch)
            else { return }
            self.persistLocalProgress(positionSec: posSec)
            self.syncSystemNowPlayingMetadata()

            if self.autoSkipIntroEnabled && !self.hasSkippedIntroForCurrentSession {
                let introStart = self.nowPlayingEpisode?.introStartSec ?? self.nowPlayingItem?.introStartSec ?? -1
                let introEnd = self.nowPlayingEpisode?.introEndSec ?? self.nowPlayingItem?.introEndSec ?? -1
                if introStart >= 0 && introEnd > introStart && posSec >= introStart && posSec < introEnd - 1.5 {
                    self.skipIntroWithUndo()
                }
            }

            if !self.isReusingParentServerInKidsMode,
               let plan = self.activeLivePlaybackPlan,
               let coreClient = self.coreClient
            {
                let eventKind: PlaybackEventKind = isPaused ? .paused : .progress
                let ev = PlaybackEventInput(
                    clientSessionId: plan.clientSessionId,
                    serverId: plan.serverId,
                    itemId: plan.itemId,
                    mediaSourceId: plan.mediaSourceId,
                    playSessionId: plan.playSessionId,
                    kind: eventKind,
                    positionMs: UInt64(max(0, posSec) * 1000),
                    isPaused: isPaused
                )
                let onAuthExpired: @MainActor @Sendable () -> Void = { [weak self] in
                    self?.requiresReauthenticationServerID = plan.serverId
                }
                self.playbackEventQueue.enqueue {
                    do {
                        _ = try await coreClient.reportPlaybackEvent(ev)
                    } catch {
                        if FramaAppCoordinator.isAuthExpiredError(error) {
                            await onAuthExpired()
                        }
                    }
                }
            }
        }

        playerEngine.onUserSeeked = { [weak self] posSec in
            guard let self,
                  self.committedPlaybackSessionToken != 0,
                  self.committedPlaybackSessionToken == self.generationTracker.current(for: .playbackLaunch),
                  !self.isReusingParentServerInKidsMode,
                  let plan = self.activeLivePlaybackPlan,
                  let coreClient = self.coreClient
            else { return }
            let paused = !self.playerEngine.state.isActivePlaying
            let seekEv = PlaybackEventInput(
                clientSessionId: plan.clientSessionId,
                serverId: plan.serverId,
                itemId: plan.itemId,
                mediaSourceId: plan.mediaSourceId,
                playSessionId: plan.playSessionId,
                kind: .seeked,
                positionMs: UInt64(max(0, posSec) * 1000),
                isPaused: paused
            )
            self.playbackEventQueue.enqueue {
                _ = try? await coreClient.reportPlaybackEvent(seekEv)
            }
        }

        playerEngine.onTrackSelectionChanged = { [weak self] aid, sid in
            guard let self,
                  self.committedPlaybackSessionToken != 0,
                  self.committedPlaybackSessionToken == self.generationTracker.current(for: .playbackLaunch),
                  !self.isReusingParentServerInKidsMode,
                  let plan = self.activeLivePlaybackPlan,
                  let coreClient = self.coreClient
            else { return }
            let matchedAudio = aid.flatMap { id in self.playerEngine.audioTracks.first(where: { $0.mpvTrackID == id }) }
            let matchedSub = sid.flatMap { id in self.playerEngine.subtitleTracks.first(where: { $0.mpvTrackID == id }) }
            let audioIdx = aid.flatMap { $0 > 0 ? UInt32($0) : nil }
            let subIdx = sid.flatMap { $0 > 0 ? UInt32($0) : nil }
            let subMode: String? = (sid == nil) ? nil : ((sid == 0) ? "off" : "track")
            let activeSource = self.nowPlayingSource
            Task {
                try? await coreClient.savePlaybackSelection(
                    PlaybackSelectionMemoryInput(
                        itemId: plan.itemId,
                        seriesId: plan.seriesId,
                        updateMediaSource: true,
                        mediaSourceId: plan.mediaSourceId,
                        mediaSourceName: activeSource?.label,
                        mediaSourceBadge: activeSource?.resolutionBadge,
                        updateAudio: aid != nil,
                        audioLanguage: matchedAudio?.language,
                        audioLabel: matchedAudio?.title,
                        audioCodec: matchedAudio?.codec,
                        audioTrackIndex: audioIdx,
                        updateSubtitle: sid != nil,
                        subtitleMode: subMode,
                        subtitleLanguage: matchedSub?.language,
                        subtitleLabel: matchedSub?.title,
                        subtitleCodec: matchedSub?.codec,
                        subtitleTrackIndex: subIdx,
                        subtitleExternalId: nil
                    )
                )
            }
        }

        playerEngine.onPlaybackEnded = { [weak self] in
            guard let self,
                  self.hasActivePlaybackSession,
                  self.committedPlaybackSessionToken != 0,
                  self.committedPlaybackSessionToken == self.generationTracker.current(for: .playbackLaunch),
                  self.nowPlayingItem != nil
            else { return }
            if self.sleepTimerPreset == .endOfEpisode {
                self.sleepTimerPreset = .off
                self.presentToast("已按睡眠定时在本集结束后停止播放")
                return
            }
            guard self.autoPlayNextEpisodeEnabled else { return }
            self.activeEpisodeAdvanceTask?.cancel()
            self.activeEpisodeAdvanceTask = Task { await self.playNextEpisodeIfAvailable() }
        }
    }

    private func persistLocalProgress(
        positionSec: Double,
        isStopping: Bool = false,
        explicitDurationSec: Double? = nil
    ) {
        guard positionSec > 1 else { return }
        let durSec = (explicitDurationSec ?? playerEngine.durationSec)
        if let offlineID = activeOfflinePlayingEntryID {
            offlineManager.updateOfflineWatchProgress(
                entryID: offlineID,
                positionSec: positionSec,
                durationSec: durSec > 0 ? durSec : nil
            )
            // Persist offline cached file watch progress into Rust SQLite offline queue so it syncs
            // back to Emby/Jellyfin/Plex/fnOS with Compare-And-Guard once network returns (`[A-P1-4, C-P2-08]`)!
            if !isReusingParentServerInKidsMode,
               let coreClient,
               let entry = offlineManager.allEntries.first(where: { $0.id == offlineID }),
               liveServerProfiles.contains(where: { $0.id == entry.serverId })
            {
                let targetMediaID = entry.episodeId ?? entry.itemId
                let targetSourceID = entry.mediaSourceId ?? targetMediaID
                let posMs = UInt64(max(0, positionSec) * 1000)
                let durMs: UInt64? = durSec > 0 ? UInt64(durSec * 1000) : (entry.durationSec > 0 ? UInt64(entry.durationSec * 1000) : nil)
                let serverID = entry.serverId
                // Allocate monotonic sequence synchronously AT EVENT GENERATION TIME on `@MainActor` (`[C7-P1-05]`)!
                let generationSeq = coreClient.allocateClientPlaybackSeq()
                if isStopping {
                    let immediateOfflineTask = Task {
                        _ = try? await coreClient.recordOfflineCachedPlaybackProgress(
                            serverId: serverID,
                            itemId: targetMediaID,
                            mediaSourceId: targetSourceID,
                            positionMs: posMs,
                            durationMs: durMs,
                            isStopped: true,
                            clientSeq: generationSeq
                        )
                    }
                    let trackID = UUID()
                    pendingImmediatePersistenceTasks[trackID] = immediateOfflineTask
                    Task { [weak self] in
                        await immediateOfflineTask.value
                        await MainActor.run {
                            _ = self?.pendingImmediatePersistenceTasks.removeValue(forKey: trackID)
                        }
                    }
                    playbackEventQueue.enqueue {
                        await immediateOfflineTask.value
                        _ = try? await coreClient.flushOfflinePlaybackEvents()
                    }
                } else {
                    playbackEventQueue.enqueue {
                        _ = try? await coreClient.recordOfflineCachedPlaybackProgress(
                            serverId: serverID,
                            itemId: targetMediaID,
                            mediaSourceId: targetSourceID,
                            positionMs: posMs,
                            durationMs: durMs,
                            isStopped: false,
                            clientSeq: generationSeq
                        )
                    }
                }
            }
        }
        guard let item = nowPlayingItem else { return }
        let currentEp = nowPlayingEpisode
        mutateCatalogItemEverywhere(itemID: item.id, serverID: item.serverId) { target in
            target.resumePositionSec = positionSec
            if let ep = currentEp,
               var seasonList = target.seasons[ep.seasonNumber],
               let epIdx = seasonList.firstIndex(where: { $0.id == ep.id })
            {
                seasonList[epIdx].watchedSec = positionSec
                if ep.durationSec > 0 && positionSec >= ep.durationSec * 0.94 {
                    seasonList[epIdx].isPlayed = true
                }
                target.seasons[ep.seasonNumber] = seasonList
                target.resumeEpisodeLabel = "\(ep.codeLabel) · \(ep.title)"
            }
        }
    }

    private func syncSystemNowPlayingMetadata() {
        guard let item = nowPlayingItem else {
            nowPlayingArtworkTask?.cancel()
            nowPlayingArtworkTask = nil
            cachedNowPlayingArtwork = nil
            nowPlaying.clearNowPlayingMetadataOnly()
            return
        }
        if isKidsModeActive && !item.isKidsFriendly {
            nowPlayingArtworkTask?.cancel()
            nowPlayingArtworkTask = nil
            cachedNowPlayingArtwork = nil
            nowPlaying.clearNowPlayingMetadataOnly()
            return
        }
        let subtitle = nowPlayingEpisode.map { "\($0.codeLabel) · \($0.title)" }
            ?? "\(ObsidianPalette.serverKindDisplayName(activeServer?.serverKind ?? .emby)) · \(String(item.year))"
        let artData: Data? = (cachedNowPlayingArtwork?.itemID == item.id) ? cachedNowPlayingArtwork?.data : nil
        if artData == nil {
            hydrateNowPlayingArtworkIfNeeded(for: item)
        }
        nowPlaying.updateNowPlaying(
            title: item.title,
            subtitle: subtitle,
            currentSec: playerEngine.currentTimeSec,
            durationSec: max(playerEngine.durationSec, item.durationSec),
            playbackRate: playerEngine.playbackSpeed,
            isPlaying: playerEngine.state.isActivePlaying,
            artworkData: artData
        )
    }

    private func hydrateNowPlayingArtworkIfNeeded(for item: CinemaCatalogItem) {
        let itemID = item.id
        guard cachedNowPlayingArtwork?.itemID != itemID else { return }
        guard let rawSource = item.posterArtwork ?? item.backdropArtwork, !rawSource.isEmpty else { return }
        if rawSource.hasPrefix("bundle://") {
            let fileName = String(rawSource.dropFirst("bundle://".count))
            let ns = fileName as NSString
            if let url = FramaSharedResources.bundle.url(
                forResource: ns.deletingPathExtension,
                withExtension: ns.pathExtension
            ), let bytes = try? Data(contentsOf: url) {
                cachedNowPlayingArtwork = (itemID: itemID, data: bytes)
                return
            }
        }
        guard rawSource.hasPrefix("http://") || rawSource.hasPrefix("https://") else { return }
        let auth = activeAuthContext
        let serverID = item.serverId
        nowPlayingArtworkTask?.cancel()
        nowPlayingArtworkTask = Task { @MainActor [weak self] in
            let bytes = await OriginSafeImageLoader.shared.loadImageData(
                rawURL: rawSource,
                role: .poster,
                authContext: auth,
                expectedServerID: serverID
            )
            guard !Task.isCancelled, let self, let bytes, self.nowPlayingItem?.id == itemID else { return }
            self.cachedNowPlayingArtwork = (itemID: itemID, data: bytes)
            self.syncSystemNowPlayingMetadata()
        }
    }

    private func mergeLiveCatalogData(home: HomeData, extraCards: [MediaCard], serverID: String) {
        let favoriteIDs = Set(home.favoriteItems.map(\.id))
        var liveMapped: [CinemaCatalogItem] = []
        let allCards = home.resumeItems + home.favoriteItems + home.latestSections.flatMap(\.items) + extraCards
        var seen = Set<String>()
        for card in allCards where !seen.contains(card.id) {
            seen.insert(card.id)
            var mapped = mapLiveCard(card, serverID: serverID)
            if favoriteIDs.contains(card.id) {
                mapped.isFavorite = true
            }
            liveMapped.append(mapped)
        }
        let otherLive = allItems.filter { $0.isLiveCoreItem && $0.serverId != serverID }
        let showcase = includeBuiltinShowcase ? BuiltinShowcaseCatalog.defaultItems() : []
        registerCatalogItems(liveMapped)
        registerCatalogItems(showcase)
        allItems = otherLive + liveMapped + showcase
    }

    private func mapLiveCard(_ card: MediaCard, serverID: String) -> CinemaCatalogItem {
        let typeLower = card.itemType.lowercased()
        let isEpisode = typeLower == "episode"
        let isSeries = isEpisode || typeLower.contains("series") || typeLower.contains("show") || typeLower.contains("tv")
        let durSec = Double(card.durationMs ?? (isEpisode ? 2_700_000 : 5_400_000)) / 1000.0
        let resumeSec = Double(card.resumePositionMs) / 1000.0
        let realGenres = card.genres.isEmpty ? [isSeries ? "剧集" : "电影"] : card.genres
        let rawRating = card.officialRating?.trimmingCharacters(in: .whitespacesAndNewlines)
        let displayContentRating = (rawRating?.isEmpty == false) ? rawRating! : "未分级"

        let displayTitle: String
        let resumeEpLabel: String?
        if isEpisode {
            let seriesTitle = card.subtitle?.trimmingCharacters(in: .whitespacesAndNewlines)
            displayTitle = (seriesTitle?.isEmpty == false) ? seriesTitle! : card.title
            if let s = card.seasonNumber, let e = card.episodeNumber {
                resumeEpLabel = String(format: "S%02dE%02d · %@", s, e, card.title)
            } else {
                resumeEpLabel = card.title
            }
        } else {
            displayTitle = card.title
            resumeEpLabel = nil
        }

        return CinemaCatalogItem(
            id: card.id,
            serverId: serverID,
            isLiveCoreItem: true,
            kind: isSeries ? .series : .movie,
            seriesId: card.seriesId,
            isEpisodeResumeCard: isEpisode,
            title: displayTitle,
            originalTitle: isEpisode ? nil : card.subtitle,
            tagline: "",
            overview: card.subtitle ?? "",
            year: Int(card.year ?? 2025),
            communityRating: Double(card.rating ?? 0.0),
            contentRating: displayContentRating,
            isKidsFriendly: Self.inferKidsFriendly(
                contentRating: rawRating,
                genres: card.genres,
                title: displayTitle,
                isLiveServerItem: true
            ),
            genres: realGenres,
            durationSec: durSec,
            resumePositionSec: resumeSec,
            resumeEpisodeLabel: resumeEpLabel,
            isWatched: (card.playedPercentage ?? 0) >= 95.0,
            posterArtwork: card.posterUrl,
            backdropArtwork: card.backdropUrl ?? card.posterUrl,
            hdrBadge: card.videoBadge,
            sources: [] // NEVER fabricate fake mediaSourceId; nil lets Rust Core select & remember real sources!
        )
    }

    private func applyLiveItemDetail(
        _ detail: ItemDetail,
        seasonDescs: [CinemaSeasonDescriptor],
        seasonsMap: [Int: [CinemaEpisodeDescriptor]],
        into target: inout CinemaCatalogItem
    ) {
        if let ov = detail.overview, !ov.isEmpty {
            target.overview = ov
        }
        if let yr = detail.year {
            target.year = Int(yr)
        }
        if let rt = detail.rating {
            target.communityRating = Double(rt)
        }
        if let official = detail.officialRating?.trimmingCharacters(in: .whitespacesAndNewlines), !official.isEmpty {
            target.contentRating = official
        }
        if !detail.genres.isEmpty {
            target.genres = detail.genres
        }
        if let dur = detail.durationMs, dur > 0 {
            target.durationSec = Double(dur) / 1000.0
        }
        target.resumePositionSec = Double(detail.resumePositionMs) / 1000.0
        target.isWatched = detail.isPlayed
        target.isFavorite = detail.isFavorite
        if let p = detail.posterUrl { target.posterArtwork = p }
        if let b = detail.backdropUrl { target.backdropArtwork = b }
        let rawOfficial = (target.contentRating == "未分级") ? detail.officialRating : target.contentRating
        target.isKidsFriendly = Self.inferKidsFriendly(
            contentRating: rawOfficial,
            genres: detail.genres,
            title: detail.title,
            isLiveServerItem: true
        )
        let mappedSources = Self.mapMediaSourceSummaries(detail.mediaSources)
        if !mappedSources.isEmpty {
            target.sources = mappedSources
            target.hdrBadge = detail.mediaSources.first?.videoBadge
        }
        if !seasonDescs.isEmpty {
            target.seasonDescriptors = seasonDescs
        }
        for (k, v) in seasonsMap {
            target.seasons[k] = v
        }
        target.cast = detail.people.prefix(16).map { p in
            CinemaCastMember(
                id: p.id,
                name: p.name,
                roleName: p.role ?? p.personType ?? "主创",
                imageUrl: p.imageUrl
            )
        }
    }

    private static func mapMediaSourceSummaries(_ summaries: [MediaSourceSummary]) -> [CinemaMediaSourceOption] {
        summaries.map { s in
            let knownBitrate = (s.bitrate ?? 0) > 0
            let mbps = Double(s.bitrate ?? 0) / 1_000_000.0
            let sizeStr: String
            if let bytes = s.sizeBytes, bytes > 0 {
                let gb = Double(bytes) / (1024.0 * 1024.0 * 1024.0)
                sizeStr = gb >= 1.0 ? String(format: "%.1f GB", gb) : String(format: "%.0f MB", Double(bytes) / (1024.0 * 1024.0))
            } else {
                sizeStr = s.supportsDirectPlay ? "原画直出" : "自适应流"
            }
            let cont = (s.container ?? "VIDEO").uppercased()
            let modeText = s.supportsDirectPlay ? "原画直出" : "智能兼容流"
            let realVideoCodec = s.videoCodec?.trimmingCharacters(in: .whitespacesAndNewlines)
            let realAudioSummary = s.audioSummary?.trimmingCharacters(in: .whitespacesAndNewlines)
            let (resOnly, hdrOnly) = splitResolutionAndDynamicRange(s.videoBadge, fallbackContainer: cont)
            return CinemaMediaSourceOption(
                id: s.id,
                label: s.name,
                container: "\(cont) · \(modeText)",
                resolutionBadge: resOnly,
                dynamicRangeBadge: hdrOnly,
                videoCodec: (realVideoCodec?.isEmpty == false) ? realVideoCodec! : cont,
                audioSummary: (realAudioSummary?.isEmpty == false) ? realAudioSummary! : modeText,
                bitrateMbps: knownBitrate ? mbps : 0.0,
                isBitrateKnown: knownBitrate,
                fileSizeText: sizeStr
            )
        }
    }

    private static func splitResolutionAndDynamicRange(_ rawBadge: String?, fallbackContainer: String) -> (String, String?) {
        guard let badge = rawBadge?.trimmingCharacters(in: .whitespacesAndNewlines), !badge.isEmpty else {
            return (fallbackContainer, nil)
        }
        let upper = badge.uppercased()
        let hdrText: String?
        if upper.contains("DOLBY") || upper.contains("DV") || upper.contains("DOVI") {
            hdrText = "Dolby Vision"
        } else if upper.contains("HDR10+") {
            hdrText = "HDR10+"
        } else if upper.contains("HDR10") {
            hdrText = "HDR10"
        } else if upper.contains("HLG") {
            hdrText = "HLG"
        } else if upper.contains("HDR") {
            hdrText = "HDR"
        } else {
            hdrText = nil
        }

        let resText: String
        if upper.contains("4K") || upper.contains("2160") {
            resText = "4K UHD"
        } else if upper.contains("1080") {
            resText = "1080p"
        } else if upper.contains("720") {
            resText = "720p"
        } else if hdrText != nil {
            resText = "原画"
        } else {
            resText = badge
        }
        return (resText, hdrText)
    }

    private static func mapLiveEpisodes(_ raw: [EpisodeItem], seriesID: String, fallbackSeason: Int) -> [CinemaEpisodeDescriptor] {
        raw.enumerated().map { offset, ep in
            let dur = Double(ep.durationMs ?? 2_700_000) / 1000.0
            let watched = Double(ep.resumePositionMs) / 1000.0
            return CinemaEpisodeDescriptor(
                id: ep.id,
                seriesId: seriesID,
                seasonNumber: Int(ep.seasonNumber ?? UInt32(fallbackSeason)),
                episodeNumber: Int(ep.episodeNumber ?? UInt32(offset + 1)),
                title: ep.title,
                overview: ep.overview ?? "",
                durationSec: dur,
                watchedSec: watched,
                isPlayed: (ep.playedPercentage ?? 0) >= 95.0,
                stillArtwork: ep.posterUrl,
                introStartSec: nil,
                introEndSec: nil,
                creditsStartSec: nil
            )
        }
    }

    public func activatePendingImportedServer(
        _ pending: ImportedServerHint,
        secret: String,
        rememberSecretForTvPairing: Bool = false
    ) async throws {
        if isKidsModeActive || isSwitchingProfile {
            throw CoreError.InvalidInput(detail: "儿童模式下禁止激活导入的服务器")
        }
        let effectiveUser = (pending.username.isEmpty && pending.serverKind == ServerKind.plex)
            ? "plex_oauth"
            : pending.username
        let created = try await connectLiveServer(
            kind: pending.serverKind,
            rawURL: pending.baseUrl,
            username: effectiveUser,
            secret: secret,
            displayName: pending.name,
            rememberSecretForTvPairing: rememberSecretForTvPairing
        )
        let targetNorm = pending.baseUrl.trimmingCharacters(in: CharacterSet(charactersIn: "/")).lowercased()
        if let coreClient {
            var addedExtra = false
            for (offset, extraURL) in pending.endpointUrls.enumerated() {
                let extraNorm = extraURL.trimmingCharacters(in: CharacterSet(charactersIn: "/")).lowercased()
                if extraNorm != targetNorm, !extraNorm.isEmpty {
                    if (try? await coreClient.addServerEndpoint(
                        serverId: created.id,
                        label: "导入线路 \(offset + 1)",
                        rawURL: extraURL
                    )) != nil {
                        addedExtra = true
                    }
                }
            }
            if addedExtra {
                await reloadLiveServersAndHome()
            }
        }
        pendingImportedServers.removeAll { item in
            let sameURL = item.baseUrl == pending.baseUrl
            let sameUser = item.username == pending.username
            let sameKind = item.serverKind == pending.serverKind
            return sameURL && sameUser && sameKind
        }
    }

    public func ensurePlayableShowcaseHDRSample() throws -> URL {
        if let existing = cachedSyntheticHDRSampleURL,
           FileManager.default.fileExists(atPath: existing.path)
        {
            return existing
        }
        #if os(macOS) || os(iOS)
        // Both macOS (FramaMpvDynamic) and iOS/iPadOS (FramaFFmpegDynamic LGPL-2.1) play MKV/MP4/TS directly!
        let wantsMP4 = (nowPlayingSource?.container.uppercased().contains("MP4") == true)
        let preferredExt = wantsMP4 ? "mp4" : "mkv"
        if let bundledURL = FramaSharedResources.bundle.url(forResource: "showcase-hdr10-probe", withExtension: preferredExt)
            ?? FramaSharedResources.bundle.url(forResource: "showcase-hdr10-probe", withExtension: "mkv")
            ?? FramaSharedResources.bundle.url(forResource: "showcase-hdr10-probe", withExtension: "mp4")
        {
            if !wantsMP4 {
                cachedSyntheticHDRSampleURL = bundledURL
            }
            return bundledURL
        }
        #else
        // tvOS stub uses native `hvc1` PQ HDR10 `.mp4`
        if let bundledMP4 = FramaSharedResources.bundle.url(forResource: "showcase-hdr10-probe", withExtension: "mp4") {
            cachedSyntheticHDRSampleURL = bundledMP4
            return bundledMP4
        }
        #endif
        throw CoreError.UnsupportedMedia(
            detail: "内置 4K HDR10 体验样片资源缺失，请重新安装应用或连接您的私人媒体服务器"
        )
    }

    private static func sampleBilingualASS(title: String) -> String {
        """
        [Script Info]
        Title: \(title)
        ScriptType: v4.00+
        PlayResX: 1920
        PlayResY: 1080

        [V4+ Styles]
        Format: Name, Fontname, Fontsize, PrimaryColour, SecondaryColour, OutlineColour, BackColour, Bold, Italic, Underline, StrikeOut, ScaleX, ScaleY, Spacing, Angle, BorderStyle, Outline, Shadow, Alignment, MarginL, MarginR, MarginV, Encoding
        Style: Default,PingFang SC,54,&H00F8F8FC,&H0042C5F5,&H0008080C,&H88000000,-1,0,0,0,100,100,0.5,0,1,3.2,2.0,2,48,48,60,1

        [Events]
        Format: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text
        Dialogue: 0,0:00:00.00,0:00:18.00,Default,,0,0,0,,在北纬七十八度的极昼雪原上，古航标灯塔穿透百年海雾再次亮起\\N{\\fs36\\c&HD8E2F0&}Across the 78th Parallel Whiteout, the Seventh Beacon Pierces the Arctic Mist
        """
    }
}
