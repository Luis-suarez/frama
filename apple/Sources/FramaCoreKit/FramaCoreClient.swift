import Foundation

/// Thread-safe Swift Concurrency `actor` façade around UniFFI `EmbyCore`.
///
/// Responsibilities:
/// - Manages Keychain-sealed SQLite credential initialization (`newAppleWithManagedCredentialKey`).
/// - Enforces strict profile isolation (Personal Space vs. Kids Mode) across servers, browsing,
///   playback sessions, offline progress queues, and optional credential vault handoff to Android TV.
/// - Guarantees zero main-thread blocking and exposes structured `async throws` APIs to `FramaSharedUI`.
public actor FramaCoreClient {
    private let core: EmbyCore
    private let dataDirectory: URL
    private let secretVault: ServerSecretVaultProviding
    public nonisolated let keyRotatedOnBoot: Bool

    public init(
        dataDirectory: URL? = nil,
        deviceInfo: DeviceInfo? = nil,
        keyProvider: CredentialMasterKeyProviding = AppleKeychainMasterKeyProvider(),
        secretVault: ServerSecretVaultProviding = AppleKeychainServerSecretVault()
    ) throws {
        let baseDir: URL
        if let dataDirectory {
            baseDir = dataDirectory
        } else {
            let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first
                ?? FileManager.default.temporaryDirectory
            baseDir = appSupport.appendingPathComponent("Frama", isDirectory: true)
        }
        try FileManager.default.createDirectory(at: baseDir, withIntermediateDirectories: true)
        self.dataDirectory = baseDir
        self.secretVault = secretVault

        let keyMaterial = try keyProvider.loadOrCreateMasterKey(dataDirectory: baseDir)
        self.keyRotatedOnBoot = keyMaterial.keyRotated

        let resolvedDevice = deviceInfo ?? Self.defaultDeviceInfo(in: baseDir)
        self.core = try EmbyCore.newAppleWithManagedCredentialKey(
            dataDir: baseDir.path,
            deviceInfo: resolvedDevice,
            credentialKeyHex: keyMaterial.hexKey,
            keyRotated: keyMaterial.keyRotated,
            expectSealed: keyMaterial.expectSealed
        )
        keyProvider.confirmDatabaseSealed(dataDirectory: baseDir)
    }

    public nonisolated static func defaultDeviceInfo(in dataDirectory: URL) -> DeviceInfo {
        let idFile = dataDirectory.appendingPathComponent(".device_id")
        let deviceID: String
        if let existing = try? String(contentsOf: idFile, encoding: .utf8)
            .trimmingCharacters(in: .whitespacesAndNewlines),
           !existing.isEmpty
        {
            deviceID = existing
        } else {
            let created = UUID().uuidString.lowercased()
            try? Data(created.utf8).write(to: idFile, options: .atomic)
            deviceID = created
        }

        #if os(macOS)
        let clientName = "Frama macOS"
        var hostBuf = [CChar](repeating: 0, count: 256)
        let rawProcessHost: String
        if Darwin.gethostname(&hostBuf, hostBuf.count - 1) == 0 {
            let rawStr = hostBuf.withUnsafeBufferPointer { ptr -> String in
                guard let base = ptr.baseAddress else { return "" }
                return String(cString: base)
            }
            rawProcessHost = rawStr
                .split(separator: ".")
                .first
                .map(String.init)?
                .trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
        } else {
            rawProcessHost = ""
        }
        let hostName = rawProcessHost.isEmpty ? "Mac" : rawProcessHost
        #elseif os(iOS)
        let clientName = "Frama iOS"
        let hostName = "Apple Mobile"
        #elseif os(tvOS)
        let clientName = "Frama tvOS"
        let hostName = "Apple TV"
        #else
        let clientName = "Frama Apple"
        let hostName = "Apple Device"
        #endif

        let appVersion = (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String)?
            .trimmingCharacters(in: .whitespacesAndNewlines)
        return DeviceInfo(
            clientName: clientName,
            deviceName: hostName,
            deviceId: deviceID,
            appVersion: (appVersion?.isEmpty == false ? appVersion! : "0.2.0")
        )
    }

    // MARK: - Version & Backend Capabilities

    public nonisolated var version: String {
        coreVersion()
    }

    public nonisolated func capabilities(for kind: ServerKind) -> BackendCapabilities {
        getBackendCapabilities(serverKind: kind)
    }

    public nonisolated func validateTvProxy(_ rawProxyURL: String) throws -> String {
        try validateTvProxyUrl(rawProxyUrl: rawProxyURL)
    }

    // MARK: - Profiles (Personal Space & Kids Mode Isolation)

    public func listProfiles() async throws -> [UserProfile] {
        try await core.listProfiles()
    }

    public func createProfile(name: String) async throws -> UserProfile {
        try await core.createProfile(name: name)
    }

    public func switchProfile(profileId: String) async throws -> UserProfile {
        try await core.switchProfile(profileId: profileId)
    }

    public func deleteProfile(profileId: String) async throws {
        try await core.deleteProfile(profileId: profileId)
    }

    public func setKidsReadonlyBorrowMode(_ enabled: Bool) {
        core.setKidsReadonlyBorrowMode(enabled: enabled)
    }

    // MARK: - Server Connection, OAuth & Multi-Endpoint Failover (System Network Only)

    public func verifyServer(serverURL: String, kind: ServerKind) async throws -> ServerPublicInfo {
        // Apple clients strictly follow OS network stack (proxyUrl = nil)
        try await core.verifyServer(serverUrl: serverURL, serverKind: kind, proxyUrl: nil)
    }

    public func startPlexOAuthSession() async throws -> PlexPinInfo {
        try await core.startPlexPinAuth(proxyUrl: nil)
    }

    public func pollPlexOAuthToken(pinId: UInt64) async throws -> String? {
        try await core.pollPlexPinAuth(pinId: pinId, proxyUrl: nil)
    }

    public func discoverPlexServers(plexToken: String) async throws -> [PlexDiscoveredServer] {
        try await core.discoverPlexServers(plexToken: plexToken)
    }

    public func listServers() async throws -> [ServerProfile] {
        try await core.listServers()
    }

    public func activeServerAuthContext() async throws -> ServerAuthContext {
        try await core.getActiveServerAuthContext()
    }

    public func addAndLoginServer(
        kind: ServerKind,
        serverURL: String,
        username: String,
        passwordOrToken: String,
        displayName: String?,
        rememberSecretForTvPairing: Bool = false
    ) async throws -> ServerProfile {
        let input = ServerLoginInput(
            serverKind: kind,
            serverUrl: serverURL,
            username: username,
            password: passwordOrToken,
            displayName: displayName,
            proxyUrl: nil // Apple clients never bind per-account HTTP proxies
        )
        let profile = try await core.addAndLoginServer(input: input)
        if rememberSecretForTvPairing {
            secretVault.storeSecret(passwordOrToken, forServerID: profile.id)
        }
        return profile
    }

    public func switchActiveServer(serverId: String) async throws {
        try await core.switchActiveServer(serverId: serverId)
    }

    public func removeServer(serverId: String) async throws {
        try await core.removeServer(serverId: serverId)
        secretVault.removeSecret(forServerID: serverId)
    }

    public func listServerEndpoints(serverId: String) async throws -> [ServerEndpoint] {
        try await core.listServerEndpoints(serverId: serverId)
    }

    public func addServerEndpoint(serverId: String, label: String, rawURL: String) async throws -> [ServerEndpoint] {
        try await core.addServerEndpoint(serverId: serverId, label: label, rawUrl: rawURL)
    }

    public func removeServerEndpoint(serverId: String, endpointId: Int64) async throws -> [ServerEndpoint] {
        try await core.removeServerEndpoint(serverId: serverId, endpointId: endpointId)
    }

    public func probeServerEndpoints(serverId: String) async throws -> [EndpointProbeResult] {
        try await core.probeServerEndpoints(serverId: serverId)
    }

    public func selectServerEndpoint(serverId: String, rawURL: String) async throws -> ServerProfile {
        try await core.selectServerEndpoint(serverId: serverId, rawUrl: rawURL)
    }

    // MARK: - Media Browsing, Search & Mutations

    public func libraryViews() async throws -> [MediaLibraryView] {
        try await core.getLibraryViews()
    }

    public func homeData() async throws -> HomeData {
        try await core.getHomeData()
    }

    public func libraryItems(query: LibraryQuery) async throws -> PagedItems {
        try await core.getLibraryItems(query: query)
    }

    public func itemDetail(itemId: String) async throws -> ItemDetail {
        try await core.getItemDetail(itemId: itemId)
    }

    public func seasons(seriesId: String) async throws -> [SeasonInfo] {
        try await core.getSeasons(seriesId: seriesId)
    }

    public func episodes(seriesId: String, seasonId: String) async throws -> [EpisodeItem] {
        try await core.getEpisodes(seriesId: seriesId, seasonId: seasonId)
    }

    public func personItems(personId: String, personName: String?, limit: UInt32 = 36) async throws -> [MediaCard] {
        try await core.getPersonItems(personId: personId, personName: personName, limit: limit)
    }

    public func searchItems(keyword: String, limit: UInt32 = 36, includeItemTypes: String? = nil) async throws -> [MediaCard] {
        try await core.searchItems(keyword: keyword, limit: limit, includeItemTypes: includeItemTypes)
    }

    public func setItemPlayed(itemId: String, played: Bool) async throws {
        try await core.setItemPlayed(itemId: itemId, played: played)
    }

    public func setItemFavorite(itemId: String, favorite: Bool) async throws {
        try await core.setItemFavorite(itemId: itemId, favorite: favorite)
    }

    // MARK: - Playback Resolution, Track Memory, Subtitles & Throttled/Offline Sync

    public func episodePlaybackContext(itemId: String) async throws -> EpisodePlaybackContext {
        try await core.getEpisodePlaybackContext(itemId: itemId)
    }

    public func resolvePlayback(itemId: String, mediaSourceId: String? = nil) async throws -> PlaybackPlan {
        try await core.resolvePlayback(itemId: itemId, mediaSourceId: mediaSourceId)
    }

    public func resolveApplePlayback(
        itemId: String,
        mediaSourceId: String? = nil,
        maxBitrateBps: UInt64? = nil,
        requireAvplayerCompatible: Bool = false
    ) async throws -> PlaybackPlan {
        try await core.resolveApplePlayback(
            itemId: itemId,
            mediaSourceId: mediaSourceId,
            maxBitrateBps: maxBitrateBps,
            requireAvplayerCompatible: requireAvplayerCompatible
        )
    }

    public func resolveAppleOfflineDownload(
        itemId: String,
        mediaSourceId: String? = nil,
        requireAvplayerCompatible: Bool = false,
        expectedServerId: String? = nil
    ) async throws -> PlaybackPlan {
        try await core.resolveAppleOfflineDownload(
            itemId: itemId,
            mediaSourceId: mediaSourceId,
            requireAvplayerCompatible: requireAvplayerCompatible,
            expectedServerId: expectedServerId
        )
    }

    public func fetchArtworkBytes(
        rawURL: String,
        maxWidth: UInt32,
        expectedServerId: String? = nil
    ) async throws -> Data {
        try await core.fetchArtworkBytes(
            rawUrl: rawURL,
            maxWidth: maxWidth,
            expectedServerId: expectedServerId
        )
    }

    public nonisolated func allocateClientPlaybackSeq() -> UInt64 {
        core.allocateClientPlaybackSeq()
    }

    public func recordOfflineCachedPlaybackProgress(
        serverId: String,
        itemId: String,
        mediaSourceId: String,
        positionMs: UInt64,
        durationMs: UInt64?,
        isStopped: Bool,
        clientSeq: UInt64? = nil
    ) async throws -> Bool {
        try await core.recordOfflineCachedPlaybackProgress(
            serverId: serverId,
            itemId: itemId,
            mediaSourceId: mediaSourceId,
            positionMs: positionMs,
            durationMs: durationMs,
            isStopped: isStopped,
            clientSeq: clientSeq
        )
    }

    public func revokePlaybackRelay(clientSessionId: String) async {
        await core.revokePlaybackRelay(clientSessionId: clientSessionId)
    }

    public func savePlaybackSelection(_ input: PlaybackSelectionMemoryInput) async throws {
        try await core.savePlaybackSelection(input: input)
    }

    public func saveSeriesSkipPreference(
        seriesId: String,
        introEndMs: UInt64?,
        outroDurationMs: UInt64?
    ) async throws {
        try await core.saveSeriesSkipPreference(
            seriesId: seriesId,
            introEndMs: introEndMs,
            outroDurationMs: outroDurationMs
        )
    }

    public func searchRemoteSubtitles(itemId: String, language: String) async throws -> [RemoteSubtitleCandidate] {
        try await core.searchRemoteSubtitles(itemId: itemId, language: language)
    }

    public func downloadRemoteSubtitle(itemId: String, subtitleId: String) async throws {
        try await core.downloadRemoteSubtitle(itemId: itemId, subtitleId: subtitleId)
    }

    public func reportPlaybackEvent(_ event: PlaybackEventInput) async throws -> PlaybackReportResult {
        try await core.reportPlaybackEvent(event: event)
    }

    public func persistStoppedPlaybackImmediately(_ event: PlaybackEventInput) async throws -> Bool {
        try await core.persistStoppedPlaybackImmediately(event: event)
    }

    public func flushOfflinePlaybackEvents() async throws -> FlushOfflineResult {
        try await core.flushOfflinePlaybackEvents()
    }

    public func offlineQueueCount() async throws -> UInt32 {
        try await core.getOfflineQueueCount()
    }

    // MARK: - Preferences, Encrypted Config Transfer (Auto-Stripping TV Proxy) & Push to Android TV

    public func appPreferences() async throws -> AppPreferences {
        try await core.getAppPreferences()
    }

    public func saveAppPreferences(_ prefs: AppPreferences) async throws -> AppPreferences {
        try await core.saveAppPreferences(prefs: prefs)
    }

    public func exportEncryptedConfig(passphrase: String) async throws -> String {
        try await core.exportEncryptedConfig(passphrase: passphrase)
    }

    public func importEncryptedConfigForApple(
        payload: String,
        passphrase: String
    ) async throws -> AppleConfigImportReport {
        try await core.importEncryptedConfigForApple(payload: payload, passphrase: passphrase)
    }

    public func hasVaultSecret(forServerID serverID: String) -> Bool {
        guard let secret = secretVault.retrieveSecret(forServerID: serverID) else { return false }
        return !secret.isEmpty
    }

    public func pushServerToLivingRoomTV(
        pairURL: String,
        server: ServerProfile,
        explicitPasswordOrToken: String? = nil,
        optionalTvProxyURL: String? = nil
    ) async throws {
        let resolvedSecret = explicitPasswordOrToken?.trimmingCharacters(in: .whitespacesAndNewlines)
        let allowsPasswordlessLanAccount = (server.serverKind == .emby || server.serverKind == .jellyfin)
        let secret: String
        if let resolvedSecret, !resolvedSecret.isEmpty {
            secret = resolvedSecret
        } else if let vaulted = secretVault.retrieveSecret(forServerID: server.id), !vaulted.isEmpty {
            secret = vaulted
        } else if allowsPasswordlessLanAccount {
            // Home LAN Emby / Jellyfin accounts may legitimately use passwordless login (`[A-P1-2]`)
            secret = ""
        } else {
            throw CoreError.InvalidInput(
                detail: "本机钥匙串未缓存「\(server.name)」的登录密码/令牌，请补充密码后再推送至客厅电视"
            )
        }
        let input = ServerLoginInput(
            serverKind: server.serverKind,
            serverUrl: server.baseUrl,
            username: server.username,
            password: secret,
            displayName: server.name,
            proxyUrl: optionalTvProxyURL
        )
        try await core.pushServerToLanTv(pairUrl: pairURL, input: input)
    }

    // MARK: - Diagnostics & Update Checks

    public func recordPlaybackFailure(_ sample: PlaybackFailureSampleInput) async throws -> PlaybackDiagnosticsSummary {
        try await core.recordPlaybackFailureSample(input: sample)
    }

    public func playbackDiagnosticsSummary() async throws -> PlaybackDiagnosticsSummary {
        try await core.getPlaybackDiagnosticsSummary()
    }

    public func clearPlaybackFailureSamples() async throws -> UInt32 {
        try await core.clearPlaybackFailureSamples()
    }

    #if os(macOS)
    public func checkAppUpdate(
        currentVersion: String,
        preferredArtifactTag: String = "universal",
        customSourceURL: String? = nil
    ) async throws -> AppUpdateInfo {
        try await core.checkAppUpdate(
            currentVersion: currentVersion,
            preferredAbi: preferredArtifactTag,
            customSourceUrl: customSourceURL
        )
    }
    #endif
}

/// Bounded `.frama` backup file reader (`<= 2 MiB`) preventing oversized file drops / imports from exhausting memory (`[D-P2-01]`).
public enum FramaBackupFileReader {
    public static let maxBackupBytes: Int = 2 * 1024 * 1024

    public enum ReadError: LocalizedError, Equatable, Sendable {
        case fileTooLarge(Int64)
        case unreadableOrInvalidUTF8
        case emptyPayload

        public var errorDescription: String? {
            switch self {
            case .fileTooLarge:
                return "备份文件超过 2 MB 安全上限，已拒绝读取"
            case .unreadableOrInvalidUTF8:
                return "无法读取该 .frama 备份文件，请确认文件格式有效"
            case .emptyPayload:
                return "备份文件内容为空"
            }
        }
    }

    public static func readValidatedBackupText(from fileURL: URL, maxBytes: Int = maxBackupBytes) throws -> String {
        let values = try? fileURL.resourceValues(forKeys: [.fileSizeKey, .isRegularFileKey])
        if let sz = values?.fileSize, sz > maxBytes {
            throw ReadError.fileTooLarge(Int64(sz))
        }
        if let attrs = try? FileManager.default.attributesOfItem(atPath: fileURL.path),
           let num = attrs[.size] as? NSNumber,
           num.int64Value > Int64(maxBytes)
        {
            throw ReadError.fileTooLarge(num.int64Value)
        }
        guard let handle = try? FileHandle(forReadingFrom: fileURL) else {
            throw ReadError.unreadableOrInvalidUTF8
        }
        defer { try? handle.close() }
        guard let data = try? handle.read(upToCount: maxBytes + 1) else {
            throw ReadError.unreadableOrInvalidUTF8
        }
        if data.count > maxBytes {
            throw ReadError.fileTooLarge(Int64(data.count))
        }
        guard let decoded = String(data: data, encoding: .utf8) else {
            throw ReadError.unreadableOrInvalidUTF8
        }
        let trimmed = decoded.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else {
            throw ReadError.emptyPayload
        }
        return trimmed
    }
}
