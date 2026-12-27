import Foundation
import FramaCoreKit
import Network

#if os(macOS)
import AppKit
#elseif canImport(UIKit)
import UIKit
#endif

// MARK: - Monotonic Generation Token Tracker (Eliminates Async Race Overrides)

public enum AsyncOperationDomain: String, Hashable, Sendable, CaseIterable {
    case serverSwitch
    case profileSwitch
    case catalogLoad
    case libraryBrowse
    case personFilmography
    case genreExploration
    case detailLoad
    case seasonSwitch
    case searchQuery
    case subtitleSearch
    case playbackLaunch
    case routeProbe
}

public struct GenerationTracker: Sendable {
    private var counters: [AsyncOperationDomain: UInt64] = [:]

    public init() {}

    public mutating func issue(for domain: AsyncOperationDomain) -> UInt64 {
        let next = (counters[domain] ?? 0) &+ 1
        counters[domain] = next
        return next
    }

    public func current(for domain: AsyncOperationDomain) -> UInt64 {
        counters[domain] ?? 0
    }

    public func isCurrent(_ token: UInt64, for domain: AsyncOperationDomain) -> Bool {
        (counters[domain] ?? 0) == token
    }

    public mutating func invalidateAll() {
        for domain in AsyncOperationDomain.allCases {
            counters[domain] = (counters[domain] ?? 0) &+ 1
        }
    }
}

// MARK: - Keyboard Shortcut vs. Text Input / IME Focus Guard

public enum TextInputFocusGuard {
    @MainActor
    public static func isEditingText(explicitFocusFlag: Bool = false) -> Bool {
        if explicitFocusFlag {
            return true
        }
        #if os(macOS)
        if let window = NSApp?.keyWindow, let responder = window.firstResponder {
            if let textView = responder as? NSTextView {
                if textView.isEditable || textView.hasMarkedText() {
                    return true
                }
            }
            if responder is NSText {
                return true
            }
            let className = NSStringFromClass(type(of: responder))
            if className.contains("TextField") || className.contains("SearchField") || className.contains("TextInput") {
                return true
            }
        }
        #elseif canImport(UIKit)
        for scene in UIApplication.shared.connectedScenes {
            guard let windowScene = scene as? UIWindowScene,
                  windowScene.activationState == .foregroundActive || windowScene.activationState == .foregroundInactive
            else {
                continue
            }
            for window in windowScene.windows where window.isKeyWindow {
                if let responder = findFirstResponder(in: window) {
                    if responder is UITextInput || responder is UITextField || responder is UITextView || responder is UISearchBar {
                        return true
                    }
                    let cls = NSStringFromClass(type(of: responder))
                    if cls.contains("TextField") || cls.contains("TextView") || cls.contains("SearchField") {
                        return true
                    }
                }
            }
        }
        #endif
        return false
    }

    #if canImport(UIKit) && !os(macOS)
    @MainActor
    private static func findFirstResponder(in view: UIView) -> UIResponder? {
        if view.isFirstResponder {
            return view
        }
        for subview in view.subviews {
            if let found = findFirstResponder(in: subview) {
                return found
            }
        }
        return nil
    }
    #endif
}

// MARK: - Deterministic Serial FIFO Queue for Playback Session Lifecycle Reports

/// `@MainActor`-synchronized serial FIFO task chain: `enqueue` links onto `tailTask` synchronously
/// without an intermediate `Task` hop, eliminating any window where `flushAndWait()` could return
/// before a just-triggered `.stopped` report is linked into the chain.
@MainActor
public final class PlaybackEventSerialQueue {
    private var tailTask: Task<Void, Never>?
    private var tailSequence: UInt64 = 0

    public init() {}

    public func enqueue(_ operation: @escaping @Sendable () async -> Void) {
        let previous = tailTask
        tailSequence &+= 1
        let next = Task {
            if let previous {
                await previous.value
            }
            await operation()
        }
        tailTask = next
    }

    public func flushAndWait() async {
        while let current = tailTask {
            let capturedSeq = tailSequence
            await current.value
            if tailSequence == capturedSeq {
                tailTask = nil
                break
            }
        }
    }
}

// MARK: - Real Streaming Offline Cache & NWPathMonitor 5G Cellular Guard

public enum OfflineDownloadState: String, Codable, Equatable, Sendable {
    case queued
    case downloading
    case pausedCellularGuard
    case completed
    case failed
}

public struct OfflineSubtitleDescriptor: Codable, Equatable, Sendable {
    public let fileName: String
    public let label: String
    public let language: String?

    public init(fileName: String, label: String, language: String? = nil) {
        self.fileName = fileName
        self.label = label
        self.language = language
    }
}

public struct OfflineDownloadEntry: Identifiable, Codable, Equatable, Sendable {
    public let id: String
    public let profileId: String
    public let serverId: String
    public let itemId: String
    public let episodeId: String?
    public let title: String
    public let subtitle: String
    public let isKidsFriendly: Bool
    public let posterArtwork: String?
    public let backdropArtwork: String?
    public let qualityBadge: String
    public let mediaKind: CinemaMediaKind
    public var durationSec: Double
    public var watchedSec: Double
    public let episodeCodeLabel: String?
    public var state: OfflineDownloadState
    public var progress: Double
    public var downloadedBytes: Int64
    public var totalBytes: Int64
    public var localFileName: String?
    public var mediaSourceId: String?
    public var localSubtitleFiles: [String]
    public var localSubtitleMetadata: [OfflineSubtitleDescriptor]
    public var errorHint: String?
    public let createdAt: Date

    public init(
        id: String,
        profileId: String,
        serverId: String,
        itemId: String,
        episodeId: String?,
        title: String,
        subtitle: String,
        isKidsFriendly: Bool,
        posterArtwork: String?,
        backdropArtwork: String? = nil,
        qualityBadge: String,
        mediaKind: CinemaMediaKind = .movie,
        durationSec: Double = 0,
        watchedSec: Double = 0,
        episodeCodeLabel: String? = nil,
        state: OfflineDownloadState,
        progress: Double,
        downloadedBytes: Int64,
        totalBytes: Int64,
        localFileName: String? = nil,
        mediaSourceId: String? = nil,
        localSubtitleFiles: [String] = [],
        localSubtitleMetadata: [OfflineSubtitleDescriptor] = [],
        errorHint: String? = nil,
        createdAt: Date = Date()
    ) {
        self.id = id
        self.profileId = profileId
        self.serverId = serverId
        self.itemId = itemId
        self.episodeId = episodeId
        self.title = title
        self.subtitle = subtitle
        self.isKidsFriendly = isKidsFriendly
        self.posterArtwork = posterArtwork
        self.backdropArtwork = backdropArtwork
        self.qualityBadge = qualityBadge
        self.mediaKind = mediaKind
        self.durationSec = durationSec
        self.watchedSec = watchedSec
        self.episodeCodeLabel = episodeCodeLabel
        self.state = state
        self.progress = progress
        self.downloadedBytes = downloadedBytes
        self.totalBytes = totalBytes
        self.localFileName = localFileName
        self.mediaSourceId = mediaSourceId
        self.localSubtitleFiles = localSubtitleFiles
        self.localSubtitleMetadata = localSubtitleMetadata
        self.errorHint = errorHint
        self.createdAt = createdAt
    }

    enum CodingKeys: String, CodingKey {
        case id, profileId, serverId, itemId, episodeId, title, subtitle, isKidsFriendly
        case posterArtwork, backdropArtwork, qualityBadge, mediaKind, durationSec, watchedSec
        case episodeCodeLabel, state, progress, downloadedBytes, totalBytes, localFileName
        case mediaSourceId, localSubtitleFiles, localSubtitleMetadata, errorHint, createdAt
    }

    public init(from decoder: Decoder) throws {
        let c = try decoder.container(keyedBy: CodingKeys.self)
        self.id = try c.decode(String.self, forKey: .id)
        self.profileId = try c.decode(String.self, forKey: .profileId)
        self.serverId = try c.decode(String.self, forKey: .serverId)
        self.itemId = try c.decode(String.self, forKey: .itemId)
        self.episodeId = try c.decodeIfPresent(String.self, forKey: .episodeId)
        self.title = try c.decode(String.self, forKey: .title)
        self.subtitle = try c.decode(String.self, forKey: .subtitle)
        self.isKidsFriendly = try c.decode(Bool.self, forKey: .isKidsFriendly)
        self.posterArtwork = try c.decodeIfPresent(String.self, forKey: .posterArtwork)
        self.backdropArtwork = try c.decodeIfPresent(String.self, forKey: .backdropArtwork)
        self.qualityBadge = try c.decode(String.self, forKey: .qualityBadge)
        self.mediaKind = try c.decodeIfPresent(CinemaMediaKind.self, forKey: .mediaKind) ?? (episodeId != nil ? .series : .movie)
        self.durationSec = try c.decodeIfPresent(Double.self, forKey: .durationSec) ?? 0
        self.watchedSec = try c.decodeIfPresent(Double.self, forKey: .watchedSec) ?? 0
        self.episodeCodeLabel = try c.decodeIfPresent(String.self, forKey: .episodeCodeLabel)
        self.state = try c.decode(OfflineDownloadState.self, forKey: .state)
        self.progress = try c.decode(Double.self, forKey: .progress)
        self.downloadedBytes = try c.decode(Int64.self, forKey: .downloadedBytes)
        self.totalBytes = try c.decode(Int64.self, forKey: .totalBytes)
        self.localFileName = try c.decodeIfPresent(String.self, forKey: .localFileName)
        self.mediaSourceId = try c.decodeIfPresent(String.self, forKey: .mediaSourceId)
        self.localSubtitleFiles = try c.decodeIfPresent([String].self, forKey: .localSubtitleFiles) ?? []
        self.localSubtitleMetadata = try c.decodeIfPresent([OfflineSubtitleDescriptor].self, forKey: .localSubtitleMetadata) ?? []
        self.errorHint = try c.decodeIfPresent(String.self, forKey: .errorHint)
        self.createdAt = try c.decodeIfPresent(Date.self, forKey: .createdAt) ?? Date()
    }

    public var formattedSize: String {
        let bytes = max(downloadedBytes, totalBytes)
        if bytes <= 0 { return "准备中" }
        let mb = Double(bytes) / (1024.0 * 1024.0)
        if mb >= 1024.0 {
            return String(format: "%.2f GB", mb / 1024.0)
        }
        if mb >= 1.0 {
            return String(format: "%.1f MB", mb)
        }
        return String(format: "%.0f KB", Double(bytes) / 1024.0)
    }
}

public enum OfflineEnqueueOutcome: Equatable, Sendable {
    case started(OfflineDownloadEntry)
    case pausedOnCellular(OfflineDownloadEntry)
    case rejectedHLSStream
    case rejectedUnsupportedContainerOnIOS(String)
    case rejectedByKidsGate
    case failedLocalCopy
}

/// Real streaming offline download & `NWPathMonitor` network policy manager:
/// - Monitors Wi-Fi vs. Cellular (`isOnCellular` / `isNetworkReachable`) via `Network.NWPathMonitor`
///   and automatically suspends in-flight remote downloads when transitioning onto cellular with `wifiOnlyDownloads`.
/// - Streams real single-file media strictly via `frama-proxy` loopback relay (guaranteeing deterministic grant
///   revocation on completion, failure, or cancellation) and persists self-contained offline playback metadata.
@MainActor
public final class OfflineDownloadManager: ObservableObject {
    private static let wifiOnlyDefaultsKey = "frama.offline.wifiOnlyDownloads"
    private static let cellularPolicyDefaultsKey = "frama.offline.cellularPolicy"

    private let preferencesStore: UserDefaults
    private var isHydratingPreferences = true

    @Published public private(set) var allEntries: [OfflineDownloadEntry] = []
    @Published public var wifiOnlyDownloads: Bool = true {
        didSet {
            if !isHydratingPreferences {
                preferencesStore.set(wifiOnlyDownloads, forKey: Self.wifiOnlyDefaultsKey)
            }
            if wifiOnlyDownloads && isOnCellular {
                suspendInFlightDownloadsForCellularGuard()
            }
        }
    }
    @Published public var cellularPolicy: CellularStreamingPolicy = .balanced1080p8M {
        didSet {
            if !isHydratingPreferences {
                preferencesStore.set(cellularPolicy.rawValue, forKey: Self.cellularPolicyDefaultsKey)
            }
        }
    }
    @Published public private(set) var isNetworkReachable: Bool = true
    @Published public private(set) var isOnCellular: Bool = false
    public var onEnteredCellularNetwork: (@MainActor () -> Void)?
    public var onReturnedToWiFiWithPausedDownloads: (@MainActor ([OfflineDownloadEntry]) -> Void)?
    public var onNetworkBecameReachable: (@MainActor () -> Void)?

    public static let maxConcurrentDownloads: Int = 2

    private let baseCacheDirectory: URL
    private let manifestURL: URL
    private let pathMonitor = NWPathMonitor()
    private let monitorQueue = DispatchQueue(label: "io.github.luissuarez.frama.netpath", qos: .utility)
    private let downloadSession: URLSession
    private var activeTasks: [String: Task<Void, Never>] = [:]
    private var cancellingTasks: [String: Task<Void, Never>] = [:]
    private var taskGenerations: [String: UInt64] = [:]
    private var activeDownloadSlotCount: Int = 0
    private var downloadSlotWaiters: [(id: UUID, continuation: CheckedContinuation<Bool, Never>)] = []

    /// Strictly parses RFC 9110 `Content-Range: bytes <start>-<end>/<total|*>` (`[C8-P1-01]`).
    public nonisolated static func parseHTTPContentRange(_ rawHeader: String) -> (start: Int64, end: Int64, total: Int64?)? {
        let trimmed = rawHeader.trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
        guard trimmed.hasPrefix("bytes ") else { return nil }
        let body = trimmed.dropFirst("bytes ".count).trimmingCharacters(in: .whitespaces)
        let slashParts = body.split(separator: "/", maxSplits: 1).map(String.init)
        guard slashParts.count == 2 else { return nil }
        let rangePart = slashParts[0]
        let totalPart = slashParts[1]
        guard rangePart != "*" else { return nil }
        let dashParts = rangePart.split(separator: "-", maxSplits: 1).map(String.init)
        guard dashParts.count == 2,
              let start = Int64(dashParts[0]),
              let end = Int64(dashParts[1]),
              start >= 0,
              end >= start
        else {
            return nil
        }
        let total: Int64?
        if totalPart == "*" {
            total = nil
        } else if let parsedTotal = Int64(totalPart), parsedTotal > end {
            total = parsedTotal
        } else {
            return nil
        }
        return (start: start, end: end, total: total)
    }

    public nonisolated static func markExcludedFromBackup(_ url: URL) {
        var mutableURL = url
        var rv = URLResourceValues()
        rv.isExcludedFromBackup = true
        try? mutableURL.setResourceValues(rv)
    }

    public init(baseDirectory: URL? = nil, preferencesStore: UserDefaults = .standard) {
        self.preferencesStore = preferencesStore
        let root: URL
        if let baseDirectory {
            root = baseDirectory
        } else {
            let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
                ?? FileManager.default.temporaryDirectory
            root = appSupport.appendingPathComponent("Frama/OfflineCache", isDirectory: true)
        }
        self.baseCacheDirectory = root
        self.manifestURL = root.appendingPathComponent("manifest_v2.json")
        try? FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        Self.markExcludedFromBackup(root)

        let cfg = URLSessionConfiguration.ephemeral
        cfg.timeoutIntervalForRequest = 30
        cfg.httpCookieAcceptPolicy = .never
        cfg.httpShouldSetCookies = false
        self.downloadSession = URLSession(configuration: cfg, delegate: OriginSafeRedirectDelegate(), delegateQueue: nil)

        if preferencesStore.object(forKey: Self.wifiOnlyDefaultsKey) != nil {
            self.wifiOnlyDownloads = preferencesStore.bool(forKey: Self.wifiOnlyDefaultsKey)
        }
        if let raw = preferencesStore.string(forKey: Self.cellularPolicyDefaultsKey),
           let saved = CellularStreamingPolicy(rawValue: raw)
        {
            self.cellularPolicy = saved
        }
        self.isHydratingPreferences = false

        loadManifest()
        startNetworkMonitor()
    }

    deinit {
        pathMonitor.cancel()
        for (_, t) in activeTasks {
            t.cancel()
        }
        downloadSession.invalidateAndCancel()
    }

    /// Gracefully checkpoint in-flight downloads before iOS suspends the process so `.part` progress is preserved
    /// without marking entries as failed, and auto-resumes on foreground return (`[A11-P1-04, C12-P2-03]`)!
    public func checkpointInFlightForBackgroundSuspension() {
        var didChange = false
        for idx in allEntries.indices where allEntries[idx].state == .downloading || (allEntries[idx].state == .queued && activeTasks[allEntries[idx].id] != nil) {
            let entryID = allEntries[idx].id
            taskGenerations[entryID] = (taskGenerations[entryID] ?? 0) &+ 1
            if let running = activeTasks.removeValue(forKey: entryID) {
                running.cancel()
                cancellingTasks[entryID] = running
            }
            allEntries[idx].state = .queued
            allEntries[idx].errorHint = "切入后台已安全保存进度，返回应用自动断点续传"
            didChange = true
        }
        if didChange {
            persistManifest()
        }
    }

    private func acquireDownloadSlot() async -> Bool {
        if Task.isCancelled { return false }
        if activeDownloadSlotCount < Self.maxConcurrentDownloads {
            activeDownloadSlotCount += 1
            return true
        }
        let waiterID = UUID()
        return await withTaskCancellationHandler {
            await withCheckedContinuation { (cont: CheckedContinuation<Bool, Never>) in
                if Task.isCancelled {
                    cont.resume(returning: false)
                    return
                }
                downloadSlotWaiters.append((id: waiterID, continuation: cont))
            }
        } onCancel: {
            Task { @MainActor [weak self] in
                self?.cancelDownloadSlotWaiter(waiterID)
            }
        }
    }

    private func cancelDownloadSlotWaiter(_ waiterID: UUID) {
        guard let idx = downloadSlotWaiters.firstIndex(where: { $0.id == waiterID }) else { return }
        let removed = downloadSlotWaiters.remove(at: idx)
        removed.continuation.resume(returning: false)
    }

    private func releaseDownloadSlot() {
        if !downloadSlotWaiters.isEmpty {
            let next = downloadSlotWaiters.removeFirst()
            next.continuation.resume(returning: true)
        } else {
            activeDownloadSlotCount = max(0, activeDownloadSlotCount - 1)
        }
    }

    public func queuedEntriesReadyForForegroundResume() -> [OfflineDownloadEntry] {
        guard isNetworkReachable, !(wifiOnlyDownloads && isOnCellular) else {
            return []
        }
        return allEntries.filter { $0.state == .queued && activeTasks[$0.id] == nil }
    }

    public nonisolated static func verifySufficientDiskCapacity(at directory: URL, requiredBytes: Int64) throws {
        let safetyHeadroom: Int64 = 384 * 1024 * 1024
        let needed = max(512 * 1024 * 1024, max(0, requiredBytes) + safetyHeadroom)
        if let vals = try? directory.resourceValues(forKeys: [.volumeAvailableCapacityForImportantUsageKey, .volumeAvailableCapacityKey]) {
            let available = vals.volumeAvailableCapacityForImportantUsage
                ?? vals.volumeAvailableCapacity.map(Int64.init)
            if let available, available > 0 && available < needed {
                let availText = ByteCountFormatter.string(fromByteCount: available, countStyle: .file)
                throw NSError(domain: "FramaOffline", code: -28, userInfo: [
                    NSLocalizedDescriptionKey: "设备可用存储空间不足（剩余 \(availText)），请清理空间后再缓存",
                ])
            }
        }
    }

    private func startNetworkMonitor() {
        pathMonitor.pathUpdateHandler = { [weak self] path in
            let reachable = (path.status == .satisfied)
            let cellular = path.usesInterfaceType(.cellular) || path.isExpensive
            Task { @MainActor [weak self] in
                self?.handleNetworkTransition(reachable: reachable, onCellular: cellular)
            }
        }
        pathMonitor.start(queue: monitorQueue)
    }

    public func handleNetworkTransition(reachable: Bool, onCellular: Bool) {
        let wasOffline = !isNetworkReachable
        let wasCellularOrOffline = isOnCellular || !isNetworkReachable
        isNetworkReachable = reachable
        let enteredCellular = (!isOnCellular && onCellular)
        isOnCellular = onCellular
        if (enteredCellular || onCellular) && wifiOnlyDownloads {
            suspendInFlightDownloadsForCellularGuard()
        }
        if enteredCellular {
            onEnteredCellularNetwork?()
        }
        if reachable && wasOffline {
            onNetworkBecameReachable?()
        }
        if reachable && !onCellular && wasCellularOrOffline {
            let paused = allEntries.filter { $0.state == .pausedCellularGuard }
            if !paused.isEmpty {
                onReturnedToWiFiWithPausedDownloads?(paused)
            }
        }
    }

    private func suspendInFlightDownloadsForCellularGuard() {
        var didChange = false
        for idx in allEntries.indices where allEntries[idx].state == .downloading || (allEntries[idx].state == .queued && activeTasks[allEntries[idx].id] != nil) {
            let entryID = allEntries[idx].id
            taskGenerations[entryID] = (taskGenerations[entryID] ?? 0) &+ 1
            if let running = activeTasks.removeValue(forKey: entryID) {
                running.cancel()
                cancellingTasks[entryID] = running
            }
            allEntries[idx].state = .pausedCellularGuard
            allEntries[idx].errorHint = "已切换至蜂窝网络，按“仅 Wi-Fi 缓存”策略自动暂停"
            didChange = true
        }
        if didChange {
            persistManifest()
        }
    }

    public func updateOfflineWatchProgress(entryID: String, positionSec: Double, durationSec: Double? = nil) {
        guard positionSec >= 0, let idx = allEntries.firstIndex(where: { $0.id == entryID }) else { return }
        allEntries[idx].watchedSec = positionSec
        if let durationSec, durationSec > 0 {
            allEntries[idx].durationSec = durationSec
        }
        persistManifest()
    }

    public func profileDirectory(for profileId: String) -> URL {
        let safeProfile = profileId.replacingOccurrences(of: "/", with: "_")
        let dir = baseCacheDirectory.appendingPathComponent(safeProfile, isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        Self.markExcludedFromBackup(dir)
        return dir
    }

    public static func makeEntryID(profileId: String, serverId: String, itemId: String, episodeId: String?) -> String {
        "\(profileId)::\(serverId)::\(itemId)::\(episodeId ?? "feature")"
    }

    public func visibleEntries(for profileId: String, isKidsMode: Bool) -> [OfflineDownloadEntry] {
        allEntries.filter { entry in
            guard entry.profileId == profileId else { return false }
            if isKidsMode && !entry.isKidsFriendly {
                return false
            }
            return true
        }
    }

    public func activeEntry(
        serverId: String? = nil,
        itemId: String,
        episodeId: String? = nil,
        profileId: String,
        isKidsMode: Bool
    ) -> OfflineDownloadEntry? {
        visibleEntries(for: profileId, isKidsMode: isKidsMode).first { entry in
            let serverMatches = serverId == nil || entry.serverId == serverId
            let episodeMatches = (episodeId == nil) ? true : (entry.episodeId == episodeId)
            return serverMatches && entry.itemId == itemId && episodeMatches
        }
    }

    public func isDownloaded(
        serverId: String? = nil,
        itemId: String,
        episodeId: String? = nil,
        profileId: String,
        isKidsMode: Bool
    ) -> Bool {
        visibleEntries(for: profileId, isKidsMode: isKidsMode).contains { entry in
            let serverMatches = serverId == nil || entry.serverId == serverId
            let episodeMatches = (episodeId == nil) ? true : (entry.episodeId == episodeId)
            return serverMatches
                && entry.itemId == itemId
                && episodeMatches
                && entry.state == .completed
                && resolvedLocalURL(for: entry) != nil
        }
    }

    public func totalDiskBytes(for profileId: String, isKidsMode: Bool) -> Int64 {
        visibleEntries(for: profileId, isKidsMode: isKidsMode).reduce(0) { acc, entry in
            guard let url = resolvedLocalURL(for: entry),
                  let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
                  let realSize = attrs[.size] as? NSNumber
            else {
                return acc
            }
            return acc + realSize.int64Value
        }
    }

    /// Enqueues and executes a real single-file media download (with companion external subtitles & HTTP Range resume!).
    @discardableResult
    public func enqueueDownloadWithOutcome(
        item: CinemaCatalogItem,
        episode: CinemaEpisodeDescriptor? = nil,
        profileId: String,
        isKidsMode: Bool,
        resolvedStreamURL: URL,
        preferredContainerExt: String? = nil,
        mediaSourceId: String? = nil,
        externalSubtitles: [(label: String, language: String?, url: URL)] = [],
        httpHeaders: [String: String] = [:],
        bypassWifiOnlyGuard: Bool = false,
        onRemoteStreamFinished: (@Sendable () async -> Void)? = nil
    ) -> OfflineEnqueueOutcome {
        if isKidsMode && !item.isKidsFriendly {
            if let onRemoteStreamFinished { Task { await onRemoteStreamFinished() } }
            return .rejectedByKidsGate
        }

        // Reject HLS `.m3u8` segmented playlists from single-file download so text playlists are never saved as `.mkv`
        let lowerPath = resolvedStreamURL.path.lowercased()
        if !resolvedStreamURL.isFileURL && (lowerPath.hasSuffix(".m3u8") || resolvedStreamURL.absoluteString.lowercased().contains(".m3u8")) {
            if let onRemoteStreamFinished { Task { await onRemoteStreamFinished() } }
            return .rejectedHLSStream
        }

        let entryId = Self.makeEntryID(
            profileId: profileId,
            serverId: item.serverId,
            itemId: item.id,
            episodeId: episode?.id
        )
        if let existingIndex = allEntries.firstIndex(where: { $0.id == entryId }) {
            let existing = allEntries[existingIndex]
            if existing.state == .completed, resolvedLocalURL(for: existing) != nil {
                if let onRemoteStreamFinished { Task { await onRemoteStreamFinished() } }
                return .started(existing)
            }
            if (existing.state == .downloading || existing.state == .queued), activeTasks[entryId] != nil {
                if let onRemoteStreamFinished { Task { await onRemoteStreamFinished() } }
                return .started(existing)
            }
        }

        let extCandidate = (preferredContainerExt ?? resolvedStreamURL.pathExtension)
            .trimmingCharacters(in: .whitespacesAndNewlines)
            .lowercased()
        let allowedExts: Set<String> = ["mp4", "m4v", "mov", "mkv", "ts"]
        let finalExt = allowedExts.contains(extCandidate) ? extCandidate : "mkv"
        #if os(tvOS)
        if finalExt == "mkv" {
            if let onRemoteStreamFinished { Task { await onRemoteStreamFinished() } }
            return .rejectedUnsupportedContainerOnIOS("MKV")
        }
        #endif

        let safeBaseStem = "\(item.serverId)_\(item.id)_\(episode?.id ?? "feature")"
            .replacingOccurrences(of: #"[^A-Za-z0-9._-]+"#, with: "_", options: .regularExpression)
        let safeFileName = "\(safeBaseStem).\(finalExt)"
        let profileDir = profileDirectory(for: profileId)
        let destURL = profileDir.appendingPathComponent(safeFileName)
        let partURL = destURL.appendingPathExtension("part")
        let existingPartBytes = ((try? FileManager.default.attributesOfItem(atPath: partURL.path))?[.size] as? NSNumber)?.int64Value ?? 0
        let previousTotal = allEntries.first(where: { $0.id == entryId })?.totalBytes ?? 0

        let quality = cellularPolicy == .saver720p3M ? "720p 离线版" : (item.hdrBadge ?? "原画离线版")
        let effectiveDuration = episode?.durationSec ?? item.durationSec
        let initialWatched = episode?.watchedSec ?? item.resumePositionSec

        // Respect Wi-Fi-only cellular guard on remote HTTP downloads unless user explicitly confirmed 1-time cellular bypass (`[A12-P1-05]`)
        if !bypassWifiOnlyGuard && !resolvedStreamURL.isFileURL && wifiOnlyDownloads && isOnCellular {
            if let onRemoteStreamFinished { Task { await onRemoteStreamFinished() } }
            let pct = (previousTotal > 0 && existingPartBytes > 0) ? min(0.99, Double(existingPartBytes) / Double(previousTotal)) : 0
            let pausedEntry = OfflineDownloadEntry(
                id: entryId,
                profileId: profileId,
                serverId: item.serverId,
                itemId: item.id,
                episodeId: episode?.id,
                title: item.title,
                subtitle: episode.map { "\($0.codeLabel) · \($0.title)" } ?? "\(String(item.year)) · \(item.runtimeText)",
                isKidsFriendly: item.isKidsFriendly,
                posterArtwork: item.posterArtwork,
                backdropArtwork: item.backdropArtwork,
                qualityBadge: quality,
                mediaKind: item.kind,
                durationSec: effectiveDuration,
                watchedSec: initialWatched,
                episodeCodeLabel: episode?.codeLabel,
                state: .pausedCellularGuard,
                progress: pct,
                downloadedBytes: existingPartBytes,
                totalBytes: previousTotal,
                localFileName: safeFileName,
                mediaSourceId: mediaSourceId,
                errorHint: "当前处于蜂窝网络，已按“仅 Wi-Fi 缓存”策略自动挂起"
            )
            upsert(pausedEntry)
            return .pausedOnCellular(pausedEntry)
        }

        // Fast synchronous path for local file source (e.g. bundled 4K HDR10 probe MKV)
        if resolvedStreamURL.isFileURL {
            defer {
                if let onRemoteStreamFinished { Task { await onRemoteStreamFinished() } }
            }
            do {
                try? FileManager.default.removeItem(at: destURL)
                try FileManager.default.copyItem(at: resolvedStreamURL, to: destURL)
                Self.markExcludedFromBackup(destURL)
                let attrs = try FileManager.default.attributesOfItem(atPath: destURL.path)
                let realBytes = (attrs[.size] as? NSNumber)?.int64Value ?? 0
                guard realBytes > 0 else { return .failedLocalCopy }
                let completed = OfflineDownloadEntry(
                    id: entryId,
                    profileId: profileId,
                    serverId: item.serverId,
                    itemId: item.id,
                    episodeId: episode?.id,
                    title: item.title,
                    subtitle: episode.map { "\($0.codeLabel) · \($0.title)" } ?? "\(String(item.year)) · \(item.runtimeText)",
                    isKidsFriendly: item.isKidsFriendly,
                    posterArtwork: item.posterArtwork,
                    backdropArtwork: item.backdropArtwork,
                    qualityBadge: quality,
                    mediaKind: item.kind,
                    durationSec: effectiveDuration,
                    watchedSec: initialWatched,
                    episodeCodeLabel: episode?.codeLabel,
                    state: .completed,
                    progress: 1.0,
                    downloadedBytes: realBytes,
                    totalBytes: realBytes,
                    localFileName: safeFileName,
                    mediaSourceId: mediaSourceId
                )
                upsert(completed)
                return .started(completed)
            } catch {
                return .failedLocalCopy
            }
        }

        // Real asynchronous HTTP streaming download with bounded concurrency (`maxConcurrentDownloads = 2`), live chunk progress & Range resume!
        let resumePct = (previousTotal > 0 && existingPartBytes > 0)
            ? min(0.99, max(0.01, Double(existingPartBytes) / Double(previousTotal)))
            : 0.01
        let initialState: OfflineDownloadState = activeDownloadSlotCount < Self.maxConcurrentDownloads ? .downloading : .queued
        let initial = OfflineDownloadEntry(
            id: entryId,
            profileId: profileId,
            serverId: item.serverId,
            itemId: item.id,
            episodeId: episode?.id,
            title: item.title,
            subtitle: episode.map { "\($0.codeLabel) · \($0.title)" } ?? "\(String(item.year)) · \(item.runtimeText)",
            isKidsFriendly: item.isKidsFriendly,
            posterArtwork: item.posterArtwork,
            backdropArtwork: item.backdropArtwork,
            qualityBadge: quality,
            mediaKind: item.kind,
            durationSec: effectiveDuration,
            watchedSec: initialWatched,
            episodeCodeLabel: episode?.codeLabel,
            state: initialState,
            progress: resumePct,
            downloadedBytes: existingPartBytes,
            totalBytes: previousTotal,
            localFileName: safeFileName,
            mediaSourceId: mediaSourceId,
            errorHint: initialState == .queued ? "排队等待缓存槽位…" : nil
        )
        upsert(initial)

        let priorCancellingTask = cancellingTasks.removeValue(forKey: entryId)
        let previousTask = activeTasks[entryId]
        previousTask?.cancel()
        let thisTaskGen = (taskGenerations[entryId] ?? 0) &+ 1
        taskGenerations[entryId] = thisTaskGen
        let session = self.downloadSession
        let capturedSubs = externalSubtitles
        activeTasks[entryId] = Task { [weak self] in
            defer {
                if let onRemoteStreamFinished {
                    Task { await onRemoteStreamFinished() }
                }
            }
            // Deterministically await both cancelled & replaced tasks before touching `.part` (`[C8-P1-02]`, `[C9-P1-04]`)!
            await priorCancellingTask?.value
            await previousTask?.value
            guard !Task.isCancelled else { return }
            guard let self else { return }
            let acquiredSlot = await self.acquireDownloadSlot()
            guard acquiredSlot else { return }
            defer {
                Task { @MainActor [weak self] in
                    self?.releaseDownloadSlot()
                }
            }
            guard !Task.isCancelled else { return }
            let isStillCurrentGen: Bool = await MainActor.run { [weak self] in
                guard let self, self.taskGenerations[entryId] == thisTaskGen else { return false }
                if let idx = self.allEntries.firstIndex(where: { $0.id == entryId }), self.allEntries[idx].state == .queued {
                    self.allEntries[idx].state = .downloading
                    self.allEntries[idx].errorHint = nil
                }
                return true
            }
            guard isStillCurrentGen else { return }

            let concurrentRemainingBytes: Int64 = await MainActor.run { [weak self] in
                guard let self else { return 0 }
                return self.allEntries.reduce(Int64(0)) { acc, item in
                    guard item.id != entryId, item.state == .downloading else { return acc }
                    return acc + max(0, item.totalBytes - item.downloadedBytes)
                }
            }

            do {
                try Self.verifySufficientDiskCapacity(
                    at: profileDir,
                    requiredBytes: max(0, previousTotal - existingPartBytes) + concurrentRemainingBytes
                )
                let savedSubs = await Self.cacheCompanionExternalSubtitles(
                    session: session,
                    subtitles: capturedSubs,
                    baseStem: safeBaseStem,
                    in: profileDir
                )
                // Immediately register downloaded sidecar subtitles on the in-flight entry BEFORE streaming video
                // so a concurrent `clearProfileCache` drain never mistakes them for orphaned leftovers (`[C7-P1-03]`)!
                if !savedSubs.isEmpty {
                    await MainActor.run { [weak self] in
                        guard let self,
                              self.taskGenerations[entryId] == thisTaskGen,
                              let idx = self.allEntries.firstIndex(where: { $0.id == entryId })
                        else { return }
                        self.allEntries[idx].localSubtitleFiles = savedSubs.map(\.fileName)
                        self.allEntries[idx].localSubtitleMetadata = savedSubs
                        self.persistManifest()
                    }
                }
                let finalBytes = try await Self.streamRemoteFileToDisk(
                    session: session,
                    url: resolvedStreamURL,
                    httpHeaders: httpHeaders,
                    partURL: partURL,
                    destURL: destURL
                ) { [weak self] written, expected, pct in
                    await MainActor.run { [weak self] in
                        self?.applyDownloadProgress(
                            entryId: entryId,
                            generation: thisTaskGen,
                            written: written,
                            expected: expected,
                            progress: pct
                        )
                    }
                }
                guard !Task.isCancelled else { return }
                self.applyDownloadCompleted(
                    entryId: entryId,
                    generation: thisTaskGen,
                    finalBytes: finalBytes,
                    subtitleDescriptors: savedSubs
                )
            } catch {
                if Task.isCancelled || error is CancellationError { return }
                self.applyDownloadFailed(
                    entryId: entryId,
                    generation: thisTaskGen,
                    errorDescription: error.localizedDescription
                )
            }
        }
        return .started(initial)
    }

    private func applyDownloadProgress(
        entryId: String,
        generation: UInt64,
        written: Int64,
        expected: Int64,
        progress: Double
    ) {
        guard taskGenerations[entryId] == generation,
              let idx = allEntries.firstIndex(where: { $0.id == entryId }),
              allEntries[idx].state == .downloading
        else { return }
        allEntries[idx].downloadedBytes = written
        if expected > 0 {
            allEntries[idx].totalBytes = expected
        }
        allEntries[idx].progress = progress
    }

    private func applyDownloadCompleted(
        entryId: String,
        generation: UInt64,
        finalBytes: Int64,
        subtitleDescriptors: [OfflineSubtitleDescriptor] = []
    ) {
        guard taskGenerations[entryId] == generation,
              let idx = allEntries.firstIndex(where: { $0.id == entryId })
        else { return }
        allEntries[idx].state = .completed
        allEntries[idx].progress = 1.0
        allEntries[idx].downloadedBytes = finalBytes
        allEntries[idx].totalBytes = finalBytes
        if !subtitleDescriptors.isEmpty {
            allEntries[idx].localSubtitleFiles = subtitleDescriptors.map(\.fileName)
            allEntries[idx].localSubtitleMetadata = subtitleDescriptors
        }
        allEntries[idx].errorHint = nil
        activeTasks.removeValue(forKey: entryId)
        persistManifest()
    }

    private func applyDownloadFailed(
        entryId: String,
        generation: UInt64,
        errorDescription: String
    ) {
        guard taskGenerations[entryId] == generation,
              let idx = allEntries.firstIndex(where: { $0.id == entryId })
        else { return }
        if allEntries[idx].state != .pausedCellularGuard {
            allEntries[idx].state = .failed
            allEntries[idx].errorHint = FramaRedactor.redactText(errorDescription)
        }
        activeTasks.removeValue(forKey: entryId)
        persistManifest()
    }

    private nonisolated static func cacheCompanionExternalSubtitles(
        session: URLSession,
        subtitles: [(label: String, language: String?, url: URL)],
        baseStem: String,
        in directory: URL
    ) async -> [OfflineSubtitleDescriptor] {
        var saved: [OfflineSubtitleDescriptor] = []
        let maxSubBytes = 8 * 1024 * 1024
        for (offset, spec) in subtitles.prefix(12).enumerated() {
            if Task.isCancelled { break }
            do {
                let data: Data
                var responseMime = ""
                if spec.url.isFileURL {
                    let attrs = try FileManager.default.attributesOfItem(atPath: spec.url.path)
                    let fileSize = (attrs[.size] as? NSNumber)?.intValue ?? 0
                    guard fileSize > 0 && fileSize <= maxSubBytes else { continue }
                    data = try Data(contentsOf: spec.url)
                } else {
                    let (asyncBytes, resp) = try await session.bytes(from: spec.url)
                    guard (resp as? HTTPURLResponse).map({ (200...299).contains($0.statusCode) }) ?? true else {
                        continue
                    }
                    guard resp.expectedContentLength <= Int64(maxSubBytes) else { continue }
                    responseMime = (resp as? HTTPURLResponse)?.value(forHTTPHeaderField: "Content-Type")?.lowercased() ?? ""
                    var buf = Data()
                    buf.reserveCapacity(min(maxSubBytes, max(4096, Int(max(0, resp.expectedContentLength)))))
                    for try await b in asyncBytes {
                        buf.append(b)
                        if buf.count > maxSubBytes {
                            throw URLError(.dataLengthExceedsMaximum)
                        }
                    }
                    data = buf
                }
                guard !data.isEmpty, data.count <= maxSubBytes else { continue }

                let rawExt = spec.url.pathExtension.lowercased()
                let labelLower = spec.label.lowercased()
                let headPreview = String(decoding: data.prefix(512), as: UTF8.self)
                let ext: String
                if ["ass", "ssa", "srt", "vtt"].contains(rawExt) {
                    ext = rawExt
                } else if headPreview.contains("[Script Info]") || labelLower.contains("ass") || responseMime.contains("x-ssa") {
                    ext = "ass"
                } else if headPreview.contains("WEBVTT") || labelLower.contains("vtt") || responseMime.contains("vtt") {
                    ext = "vtt"
                } else {
                    ext = "srt"
                }

                let safeLabel = spec.label
                    .replacingOccurrences(of: #"[^\p{Han}A-Za-z0-9_-]+"#, with: "_", options: .regularExpression)
                    .prefix(24)
                let subFileName = "\(baseStem)_sub\(offset + 1)_\(safeLabel).\(ext)"
                let outURL = directory.appendingPathComponent(subFileName)
                try data.write(to: outURL, options: .atomic)
                markExcludedFromBackup(outURL)
                let cleanLabel = spec.label.trimmingCharacters(in: .whitespacesAndNewlines)
                saved.append(
                    OfflineSubtitleDescriptor(
                        fileName: subFileName,
                        label: cleanLabel.isEmpty ? "离线外挂字幕 #\(offset + 1)" : cleanLabel,
                        language: spec.language
                    )
                )
            } catch {
                continue
            }
        }
        return saved
    }

    /// High-throughput chunked streaming writer using `URLSessionDataDelegate` (`[A7-P0-02]`):
    /// writes kernel-delivered `Data` chunks (16 KiB ~ 128 KiB) directly to `FileHandle` in O(chunks)
    /// syscalls with zero byte-by-byte iteration, HTTP `206` Range resume, and iOS background task protection.
    private nonisolated static func streamRemoteFileToDisk(
        session _: URLSession,
        url: URL,
        httpHeaders: [String: String],
        partURL: URL,
        destURL: URL,
        onProgress: @escaping @Sendable (Int64, Int64, Double) async -> Void
    ) async throws -> Int64 {
        try Task.checkCancellation()

        #if os(iOS)
        let bgTaskBox = BackgroundTaskBox()
        await MainActor.run {
            bgTaskBox.begin()
        }
        defer {
            Task { @MainActor in
                bgTaskBox.end()
            }
        }
        #endif

        var allowResumeAttempt = true
        while true {
            try Task.checkCancellation()
            let existingPartSize: Int64 = allowResumeAttempt
                ? (((try? FileManager.default.attributesOfItem(atPath: partURL.path))?[.size] as? NSNumber)?.int64Value ?? 0)
                : 0
            if !allowResumeAttempt {
                try? FileManager.default.removeItem(at: partURL)
            }

            var req = URLRequest(url: url)
            for (k, v) in httpHeaders {
                req.setValue(v, forHTTPHeaderField: k)
            }
            if existingPartSize > 0 {
                req.setValue("bytes=\(existingPartSize)-", forHTTPHeaderField: "Range")
            }

            let delegate = ChunkedFileStreamDelegate(
                existingPartSize: existingPartSize,
                partURL: partURL,
                onProgress: onProgress
            )
            let cfg = URLSessionConfiguration.ephemeral
            cfg.timeoutIntervalForRequest = 30
            cfg.httpCookieAcceptPolicy = .never
            cfg.httpShouldSetCookies = false
            let dedicatedSession = URLSession(configuration: cfg, delegate: delegate, delegateQueue: nil)

            do {
                let writtenBytes: Int64 = try await withTaskCancellationHandler {
                    try await withCheckedThrowingContinuation { (cont: CheckedContinuation<Int64, Error>) in
                        delegate.attachContinuation(cont, session: dedicatedSession)
                        let task = dedicatedSession.dataTask(with: req)
                        delegate.attachTask(task)
                        task.resume()
                    }
                } onCancel: {
                    delegate.cancelStreaming()
                }

                try Task.checkCancellation()
                guard writtenBytes > 0 else {
                    try? FileManager.default.removeItem(at: partURL)
                    throw NSError(domain: "FramaOffline", code: -1, userInfo: [
                        NSLocalizedDescriptionKey: "下载文件为空",
                    ])
                }
                try? FileManager.default.removeItem(at: destURL)
                try FileManager.default.moveItem(at: partURL, to: destURL)
                Self.markExcludedFromBackup(destURL)
                return writtenBytes
            } catch let nsErr as NSError where nsErr.domain == "FramaOfflineRangeContinueSlice" {
                // Server delivered a valid intermediate 206 slice (`range.end + 1 < total`, `[C11-P2-01]`):
                // keep `.part` and immediately loop to request `Range: bytes=<nextOffset>-`!
                allowResumeAttempt = true
                continue
            } catch let nsErr as NSError where allowResumeAttempt && nsErr.domain == "FramaOfflineRangeRestart" {
                // Server returned 416 or mismatched 206 Content-Range offset (`[C8-P1-01]`):
                // discard stale `.part` and cleanly restart a full HTTP 200 download once!
                allowResumeAttempt = false
                continue
            }
        }
    }

    @discardableResult
    public func enqueueDownload(
        item: CinemaCatalogItem,
        episode: CinemaEpisodeDescriptor? = nil,
        profileId: String,
        isKidsMode: Bool,
        resolvedStreamURL: URL,
        httpHeaders: [String: String] = [:]
    ) -> OfflineDownloadEntry? {
        switch enqueueDownloadWithOutcome(
            item: item,
            episode: episode,
            profileId: profileId,
            isKidsMode: isKidsMode,
            resolvedStreamURL: resolvedStreamURL,
            httpHeaders: httpHeaders
        ) {
        case .started(let entry), .pausedOnCellular(let entry):
            return entry
        case .rejectedHLSStream, .rejectedUnsupportedContainerOnIOS, .rejectedByKidsGate, .failedLocalCopy:
            return nil
        }
    }

    public func cancelDownload(id: String, profileId: String) {
        removeEntry(id: id, profileId: profileId)
    }

    public func removeEntry(id: String, profileId: String) {
        let cancelGen = (taskGenerations[id] ?? 0) &+ 1
        taskGenerations[id] = cancelGen
        let inFlight = activeTasks.removeValue(forKey: id)
        inFlight?.cancel()
        if let inFlight {
            cancellingTasks[id] = inFlight
        }
        guard let idx = allEntries.firstIndex(where: { $0.id == id && $0.profileId == profileId }) else {
            return
        }
        let entry = allEntries.remove(at: idx)
        let dir = profileDirectory(for: profileId)
        let localName = entry.localFileName
        if let localName {
            let fileURL = dir.appendingPathComponent(localName)
            try? FileManager.default.removeItem(at: fileURL)
            if inFlight == nil {
                try? FileManager.default.removeItem(at: fileURL.appendingPathExtension("part"))
            }
        }
        for subName in entry.localSubtitleFiles {
            try? FileManager.default.removeItem(at: dir.appendingPathComponent(subName))
        }
        persistManifest()
        if let inFlight, let localName {
            let partToSweep = dir.appendingPathComponent(localName).appendingPathExtension("part")
            Task { @MainActor [weak self] in
                await inFlight.value
                guard let self else { return }
                if self.taskGenerations[id] == cancelGen {
                    try? FileManager.default.removeItem(at: partToSweep)
                    self.cancellingTasks.removeValue(forKey: id)
                }
            }
        }
    }

    public func clearProfileCache(profileId: String) {
        var inFlightDrainList: [(id: String, cancelGen: UInt64, task: Task<Void, Never>)] = []
        for entry in allEntries where entry.profileId == profileId {
            let cancelGen = (taskGenerations[entry.id] ?? 0) &+ 1
            taskGenerations[entry.id] = cancelGen
            if let inFlight = activeTasks.removeValue(forKey: entry.id) {
                inFlight.cancel()
                cancellingTasks[entry.id] = inFlight
                inFlightDrainList.append((id: entry.id, cancelGen: cancelGen, task: inFlight))
            }
        }
        let dir = profileDirectory(for: profileId)
        allEntries.removeAll { $0.profileId == profileId }
        persistManifest()

        if inFlightDrainList.isEmpty {
            try? FileManager.default.removeItem(at: dir)
            try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
            Self.markExcludedFromBackup(dir)
        } else {
            // Immediately delete completed non-in-flight files, then wait for all cancelled `URLSession`
            // handles to close before sweeping remaining `.part` files & releasing `cancellingTasks` (`[CD-P1-04]`)!
            let activeIDs = Set(inFlightDrainList.map(\.id))
            if let children = try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil) {
                for child in children where child.pathExtension != "part" {
                    try? FileManager.default.removeItem(at: child)
                }
            }
            Task { @MainActor [weak self] in
                for item in inFlightDrainList {
                    await item.task.value
                }
                guard let self else { return }
                let stillRequeuedIDs = Set(
                    inFlightDrainList
                        .filter { self.taskGenerations[$0.id] != $0.cancelGen }
                        .map(\.id)
                )
                for item in inFlightDrainList where self.taskGenerations[item.id] == item.cancelGen {
                    self.cancellingTasks.removeValue(forKey: item.id)
                }
                if stillRequeuedIDs.isEmpty && !self.allEntries.contains(where: { $0.profileId == profileId && !activeIDs.contains($0.id) }) {
                    try? FileManager.default.removeItem(at: dir)
                    try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
                    Self.markExcludedFromBackup(dir)
                } else if let leftovers = try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: nil) {
                    // Protect BOTH registered files/subtitles AND any in-flight `*_sub*` sidecar prefix belonging
                    // to new tasks enqueued while draining prior handles (`[CD-P2-01, C7-P1-03]`)!
                    let liveProfileEntries = self.allEntries.filter { $0.profileId == profileId }
                    let activeNames = Set(
                        liveProfileEntries.flatMap { entry -> [String] in
                            var names = entry.localSubtitleFiles
                            names.append(contentsOf: entry.localSubtitleMetadata.map(\.fileName))
                            if let main = entry.localFileName {
                                names.append(main)
                                names.append("\(main).part")
                            }
                            return names
                        }
                    )
                    let activeSubPrefixes: [String] = liveProfileEntries.compactMap { entry in
                        guard let main = entry.localFileName else { return nil }
                        let stem = URL(fileURLWithPath: main).deletingPathExtension().lastPathComponent
                        return stem.isEmpty ? nil : "\(stem)_sub"
                    }
                    for child in leftovers {
                        let name = child.lastPathComponent
                        if activeNames.contains(name) || activeSubPrefixes.contains(where: { name.hasPrefix($0) }) {
                            continue
                        }
                        try? FileManager.default.removeItem(at: child)
                    }
                }
            }
        }
    }

    public func resolvedLocalSubtitleURLs(for entry: OfflineDownloadEntry) -> [(label: String, language: String?, url: URL)] {
        let dir = profileDirectory(for: entry.profileId)
        if !entry.localSubtitleMetadata.isEmpty {
            let resolved = entry.localSubtitleMetadata.compactMap { meta -> (label: String, language: String?, url: URL)? in
                let url = dir.appendingPathComponent(meta.fileName)
                guard FileManager.default.fileExists(atPath: url.path) else { return nil }
                return (label: meta.label, language: meta.language ?? "chi", url: url)
            }
            if !resolved.isEmpty {
                return resolved
            }
        }
        return entry.localSubtitleFiles.enumerated().compactMap { idx, name in
            let url = dir.appendingPathComponent(name)
            guard FileManager.default.fileExists(atPath: url.path) else { return nil }
            return (label: "离线外挂字幕 #\(idx + 1)", language: "chi", url: url)
        }
    }

    public func resolvedLocalURL(for entry: OfflineDownloadEntry) -> URL? {
        guard entry.state == .completed, let name = entry.localFileName else { return nil }
        let url = profileDirectory(for: entry.profileId).appendingPathComponent(name)
        guard let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
              let size = (attrs[.size] as? NSNumber)?.int64Value,
              size > 64
        else {
            return nil
        }
        return url
    }

    private func upsert(_ entry: OfflineDownloadEntry) {
        if let idx = allEntries.firstIndex(where: { $0.id == entry.id }) {
            allEntries[idx] = entry
        } else {
            allEntries.insert(entry, at: 0)
        }
        persistManifest()
    }

    private func loadManifest() {
        guard let data = try? Data(contentsOf: manifestURL),
              var decoded = try? JSONDecoder().decode([OfflineDownloadEntry].self, from: data)
        else {
            return
        }
        var healedOrphanedInFlight = false
        for idx in decoded.indices {
            if decoded[idx].state == .downloading || decoded[idx].state == .queued {
                var existingPartBytes: Int64 = 0
                if let localName = decoded[idx].localFileName {
                    let partURL = profileDirectory(for: decoded[idx].profileId)
                        .appendingPathComponent(localName)
                        .appendingPathExtension("part")
                    existingPartBytes = ((try? FileManager.default.attributesOfItem(atPath: partURL.path))?[.size] as? NSNumber)?.int64Value ?? 0
                }
                decoded[idx].state = .failed
                decoded[idx].downloadedBytes = existingPartBytes
                let total = decoded[idx].totalBytes
                decoded[idx].progress = (total > 0 && existingPartBytes > 0) ? min(0.99, Double(existingPartBytes) / Double(total)) : 0
                decoded[idx].errorHint = existingPartBytes > 0 ? "上次缓存未完成，轻点继续断点续传" : "上次缓存未完成，轻点重试"
                healedOrphanedInFlight = true
            }
        }
        allEntries = decoded
        if healedOrphanedInFlight {
            persistManifest()
        }
    }

    private func persistManifest() {
        guard let encoded = try? JSONEncoder().encode(allEntries) else { return }
        try? encoded.write(to: manifestURL, options: .atomic)
        Self.markExcludedFromBackup(manifestURL)
    }
}

#if os(iOS)
private final class BackgroundTaskBox: @unchecked Sendable {
    private var identifier: UIBackgroundTaskIdentifier = .invalid

    @MainActor
    func begin() {
        guard identifier == .invalid else { return }
        identifier = UIApplication.shared.beginBackgroundTask(withName: "FramaOfflineMediaCache") { [weak self] in
            Task { @MainActor in
                self?.end()
            }
        }
    }

    @MainActor
    func end() {
        guard identifier != .invalid else { return }
        let current = identifier
        identifier = .invalid
        UIApplication.shared.endBackgroundTask(current)
    }
}
#endif

private final class ChunkedFileStreamDelegate: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private let lock = NSLock()
    private let redirectGuard = OriginSafeRedirectDelegate()
    private let existingPartSize: Int64
    private let partURL: URL
    private let onProgress: @Sendable (Int64, Int64, Double) async -> Void

    private var continuation: CheckedContinuation<Int64, Error>?
    private weak var session: URLSession?
    private var task: URLSessionDataTask?
    private var fileHandle: FileHandle?
    private var writtenBytes: Int64 = 0
    private var expectedTotal: Int64 = 0
    private var exactRequiredFinalBytes: Int64 = 0
    private var isWindowedIntermediateSlice = false
    private var lastReportedBytes: Int64 = 0
    private var lastReportTime: CFAbsoluteTime = CFAbsoluteTimeGetCurrent()
    private var finished = false
    private var cancelled = false

    init(
        existingPartSize: Int64,
        partURL: URL,
        onProgress: @escaping @Sendable (Int64, Int64, Double) async -> Void
    ) {
        self.existingPartSize = existingPartSize
        self.partURL = partURL
        self.onProgress = onProgress
        super.init()
    }

    func attachContinuation(_ cont: CheckedContinuation<Int64, Error>, session: URLSession) {
        lock.lock()
        let alreadyCancelled = cancelled
        if !alreadyCancelled {
            self.continuation = cont
            self.session = session
        }
        lock.unlock()
        if alreadyCancelled {
            session.invalidateAndCancel()
            cont.resume(throwing: CancellationError())
        }
    }

    func attachTask(_ dataTask: URLSessionDataTask) {
        lock.lock()
        let alreadyCancelled = cancelled
        self.task = dataTask
        lock.unlock()
        if alreadyCancelled {
            dataTask.cancel()
        }
    }

    func cancelStreaming() {
        lock.lock()
        cancelled = true
        let activeTask = task
        lock.unlock()
        activeTask?.cancel()
        completeOnce(with: .failure(CancellationError()))
    }

    private func completeOnce(with result: Result<Int64, Error>) {
        lock.lock()
        guard !finished else {
            lock.unlock()
            return
        }
        finished = true
        let cont = continuation
        continuation = nil
        let handle = fileHandle
        fileHandle = nil
        let sess = session
        session = nil
        lock.unlock()

        try? handle?.close()
        sess?.finishTasksAndInvalidate()
        switch result {
        case .success(let total):
            cont?.resume(returning: total)
        case .failure(let err):
            cont?.resume(throwing: err)
        }
    }

    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        redirectGuard.urlSession(
            session,
            task: task,
            willPerformHTTPRedirection: response,
            newRequest: request,
            completionHandler: completionHandler
        )
    }

    func urlSession(
        _ session: URLSession,
        dataTask: URLSessionDataTask,
        didReceive response: URLResponse,
        completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
    ) {
        let httpResp = response as? HTTPURLResponse
        let statusCode = httpResp?.statusCode ?? 200
        if !(200...299).contains(statusCode) {
            if statusCode == 416 && existingPartSize > 0 {
                try? FileManager.default.removeItem(at: partURL)
                completionHandler(.cancel)
                completeOnce(with: .failure(NSError(domain: "FramaOfflineRangeRestart", code: 416)))
                return
            }
            completionHandler(.cancel)
            completeOnce(with: .failure(NSError(domain: "FramaOffline", code: statusCode, userInfo: [
                NSLocalizedDescriptionKey: "下载返回 HTTP \(statusCode)",
            ])))
            return
        }
        let mimeLower = httpResp?.value(forHTTPHeaderField: "Content-Type")?.lowercased() ?? ""
        if mimeLower.contains("mpegurl") {
            try? FileManager.default.removeItem(at: partURL)
            completionHandler(.cancel)
            completeOnce(with: .failure(NSError(domain: "FramaOffline", code: -2, userInfo: [
                NSLocalizedDescriptionKey: "当前版本为在线自适应流，请切换原画文件版本后再离线缓存",
            ])))
            return
        }

        // Strict HTTP 206 `Content-Range: bytes start-end/total` verification (`[C8-P1-01]`):
        // NEVER silently write a partial 206 slice with a mismatched offset as a brand-new full file!
        let rawContentRange = httpResp?.value(forHTTPHeaderField: "Content-Range") ?? ""
        let parsedRange = OfflineDownloadManager.parseHTTPContentRange(rawContentRange)
        let responseExpected = max(0, response.expectedContentLength)

        let isResumingPartial: Bool
        let total: Int64
        let requiredFinalSize: Int64

        if statusCode == 206 {
            guard let range = parsedRange else {
                try? FileManager.default.removeItem(at: partURL)
                completionHandler(.cancel)
                if existingPartSize > 0 {
                    completeOnce(with: .failure(NSError(domain: "FramaOfflineRangeRestart", code: -206)))
                } else {
                    completeOnce(with: .failure(NSError(domain: "FramaOffline", code: -206, userInfo: [
                        NSLocalizedDescriptionKey: "服务器返回了缺失范围头的分片响应，请重试",
                    ])))
                }
                return
            }
            let expectedStart = existingPartSize
            if range.start != expectedStart {
                try? FileManager.default.removeItem(at: partURL)
                completionHandler(.cancel)
                if existingPartSize > 0 {
                    completeOnce(with: .failure(NSError(domain: "FramaOfflineRangeRestart", code: -207)))
                } else {
                    completeOnce(with: .failure(NSError(domain: "FramaOffline", code: -207, userInfo: [
                        NSLocalizedDescriptionKey: "服务器分片起始偏移不匹配，请重试",
                    ])))
                }
                return
            }
            // Support windowed 206 sub-slices (`end + 1 < total`, `[C11-P2-01]`): write this slice up to `range.end + 1`,
            // then signal outer loop via `FramaOfflineRangeContinueSlice` to fetch the next range window automatically!
            isResumingPartial = existingPartSize > 0
            let fullTotal = range.total ?? (range.end + 1)
            let sliceFinalOffset = range.end + 1
            total = fullTotal
            requiredFinalSize = sliceFinalOffset
            if let fullResourceTotal = range.total, sliceFinalOffset < fullResourceTotal {
                self.isWindowedIntermediateSlice = true
            } else {
                self.isWindowedIntermediateSlice = false
            }
        } else {
            // HTTP 200 OK full payload from byte 0
            isResumingPartial = false
            self.isWindowedIntermediateSlice = false
            total = responseExpected
            requiredFinalSize = responseExpected > 0 ? responseExpected : 0
        }

        do {
            try OfflineDownloadManager.verifySufficientDiskCapacity(
                at: partURL.deletingLastPathComponent(),
                requiredBytes: max(0, total - (isResumingPartial ? existingPartSize : 0))
            )
            lock.lock()
            if finished || cancelled {
                lock.unlock()
                completionHandler(.cancel)
                return
            }
            lock.unlock()

            let openedHandle: FileHandle
            let initialBytes: Int64
            if isResumingPartial, let updater = try? FileHandle(forUpdating: partURL) {
                _ = try updater.seekToEnd()
                openedHandle = updater
                initialBytes = existingPartSize
            } else {
                try? FileManager.default.removeItem(at: partURL)
                FileManager.default.createFile(atPath: partURL.path, contents: nil)
                OfflineDownloadManager.markExcludedFromBackup(partURL)
                openedHandle = try FileHandle(forWritingTo: partURL)
                initialBytes = 0
            }
            lock.lock()
            if finished || cancelled {
                lock.unlock()
                try? openedHandle.close()
                completionHandler(.cancel)
                return
            }
            self.fileHandle = openedHandle
            self.writtenBytes = initialBytes
            self.expectedTotal = total
            self.exactRequiredFinalBytes = requiredFinalSize
            self.lastReportedBytes = initialBytes
            self.lastReportTime = CFAbsoluteTimeGetCurrent()
            lock.unlock()
            completionHandler(.allow)
        } catch {
            completionHandler(.cancel)
            completeOnce(with: .failure(error))
        }
    }

    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        guard !data.isEmpty else { return }
        var progressSnapshot: (Int64, Int64, Double)?
        var writeError: Error?

        lock.lock()
        if finished || cancelled {
            lock.unlock()
            return
        }
        if let handle = fileHandle {
            do {
                try handle.write(contentsOf: data)
                writtenBytes += Int64(data.count)
                let now = CFAbsoluteTimeGetCurrent()
                if writtenBytes - lastReportedBytes >= 131_072 || (now - lastReportTime) >= 0.12 {
                    lastReportedBytes = writtenBytes
                    lastReportTime = now
                    let pct: Double
                    if expectedTotal > 0 {
                        pct = min(0.99, max(0.01, Double(writtenBytes) / Double(expectedTotal)))
                    } else {
                        let mb = Double(writtenBytes) / (1024.0 * 1024.0)
                        pct = min(0.95, 1.0 - (1.0 / (1.0 + mb * 0.15)))
                    }
                    progressSnapshot = (writtenBytes, expectedTotal, pct)
                }
            } catch {
                writeError = error
            }
        }
        lock.unlock()

        if let writeError {
            dataTask.cancel()
            completeOnce(with: .failure(writeError))
            return
        }
        if let (w, total, pct) = progressSnapshot {
            let cb = onProgress
            Task {
                await cb(w, total, pct)
            }
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        if let error {
            let nsErr = error as NSError
            if nsErr.domain == NSURLErrorDomain && nsErr.code == NSURLErrorCancelled {
                completeOnce(with: .failure(CancellationError()))
            } else {
                completeOnce(with: .failure(error))
            }
            return
        }
        lock.lock()
        let finalTotal = writtenBytes
        let requiredTotal = exactRequiredFinalBytes
        let shouldContinueNextSlice = isWindowedIntermediateSlice
        lock.unlock()
        // Never mark a truncated EOF stream as completed when `Content-Length` / `Content-Range` declared more bytes (`[C8-P1-01]`)!
        if requiredTotal > 0 && finalTotal != requiredTotal {
            completeOnce(with: .failure(NSError(domain: "FramaOffline", code: -209, userInfo: [
                NSLocalizedDescriptionKey: "媒体流传输未完整结束（已接收 \(finalTotal) / \(requiredTotal) 字节），请点击重试继续断点续传",
            ])))
            return
        }
        if shouldContinueNextSlice {
            completeOnce(with: .failure(NSError(domain: "FramaOfflineRangeContinueSlice", code: 206)))
            return
        }
        completeOnce(with: .success(finalTotal))
    }
}
