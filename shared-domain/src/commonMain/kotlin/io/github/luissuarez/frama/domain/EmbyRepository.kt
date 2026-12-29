package io.github.luissuarez.frama.domain

import io.github.luissuarez.frama.player.PlaybackPlan

/**
 * Pure Kotlin repository contract in commonMain.
 * Concrete Rust/UniFFI JNA binding adapter lives strictly in androidMain (and future desktopMain).
 */
interface EmbyRepository {
    fun coreVersion(): String

    fun getBackendCapabilities(serverKind: ServerKind): BackendCapabilities =
        serverKind.defaultCapabilities()

    suspend fun verifyServer(
        serverUrl: String,
        serverKind: ServerKind = ServerKind.EMBY,
        proxyUrl: String? = null,
    ): ServerPublicInfo

    suspend fun startPlexPinAuth(proxyUrl: String? = null): PlexPinInfo =
        throw FramaError.InvalidInput("当前环境不支持 Plex PIN 授权")

    suspend fun pollPlexPinAuth(pinId: Long, proxyUrl: String? = null): String? = null

    suspend fun listProfiles(): List<UserProfile> =
        listOf(UserProfile(id = "default", name = "默认成员", isActive = true))

    suspend fun createProfile(name: String): UserProfile =
        throw FramaError.InvalidInput("当前环境不支持创建成员空间")

    suspend fun switchProfile(profileId: String): UserProfile =
        throw FramaError.InvalidInput("当前环境不支持切换成员空间")

    suspend fun deleteProfile(profileId: String): Unit =
        throw FramaError.InvalidInput("当前环境不支持删除成员空间")

    suspend fun exportEncryptedConfig(passphrase: String): String =
        throw FramaError.InvalidInput("当前环境不支持导出加密配置")

    suspend fun importEncryptedConfig(payload: String, passphrase: String): ConfigImportReport =
        throw FramaError.InvalidInput("当前环境不支持导入加密配置")

    suspend fun listServers(): List<ServerProfile>

    suspend fun getActiveServerAuthContext(): ServerAuthContext

    suspend fun addAndLoginServer(request: ServerLoginRequest): ServerProfile

    suspend fun switchActiveServer(serverId: String)

    suspend fun removeServer(serverId: String)

    suspend fun getLibraryViews(): List<MediaLibraryView>

    suspend fun getHomeData(): HomeData

    suspend fun getLibraryItems(query: LibraryQuery): PagedItems

    suspend fun getItemDetail(itemId: String): ItemDetail

    suspend fun getSeasons(seriesId: String): List<SeasonInfo>

    suspend fun getEpisodes(seriesId: String, seasonId: String): List<EpisodeItem>

    suspend fun searchItems(
        keyword: String,
        limit: Int = 36,
        includeItemTypes: String? = null,
    ): List<MediaCard>

    suspend fun getAppPreferences(): AppPreferences

    suspend fun saveAppPreferences(preferences: AppPreferences): AppPreferences

    suspend fun getOfflineQueueCount(): Int

    suspend fun getEpisodePlaybackContext(itemId: String): EpisodePlaybackContext

    suspend fun setItemPlayed(itemId: String, played: Boolean)

    suspend fun setItemFavorite(itemId: String, favorite: Boolean)

    suspend fun getPersonItems(
        personId: String,
        personName: String? = null,
        limit: Int = 36,
    ): List<MediaCard>

    suspend fun listServerEndpoints(serverId: String): List<ServerEndpoint>

    suspend fun addServerEndpoint(serverId: String, label: String, rawUrl: String): List<ServerEndpoint>

    suspend fun removeServerEndpoint(serverId: String, endpointId: Long): List<ServerEndpoint>

    suspend fun probeServerEndpoints(serverId: String): List<EndpointProbeResult>

    suspend fun selectServerEndpoint(serverId: String, rawUrl: String): ServerProfile

    suspend fun updateServerProxy(serverId: String, proxyUrl: String?): ServerProfile =
        throw FramaError.InvalidInput("当前环境不支持配置服务器代理")

    suspend fun testServerProxy(serverId: String, proxyUrl: String?): EndpointProbeResult =
        throw FramaError.InvalidInput("当前环境不支持测试服务器代理")

    suspend fun checkAppUpdate(
        currentVersion: String,
        preferredAbi: String,
        customSourceUrl: String? = null,
    ): AppUpdateInfo

    suspend fun checkAppUpdateAuto(
        currentVersion: String,
        preferredAbi: String,
    ): AppUpdateInfo? = null

    suspend fun dismissAppUpdate(version: String) {}

    suspend fun resolvePlayback(itemId: String, mediaSourceId: String? = null): PlaybackPlan

    suspend fun revokePlaybackRelay(clientSessionId: String) {}

    suspend fun savePlaybackSelection(input: PlaybackSelectionMemoryInput) {}

    suspend fun saveSeriesSkipPreference(
        seriesId: String,
        introEndMs: Long?,
        outroDurationMs: Long?,
    ) {}

    suspend fun searchRemoteSubtitles(
        itemId: String,
        language: String = "chi",
    ): List<RemoteSubtitleCandidate> = emptyList()

    suspend fun downloadRemoteSubtitle(
        itemId: String,
        subtitleId: String,
    ) {}

    suspend fun reportPlaybackEvent(event: PlaybackEventInput): PlaybackReportResult

    suspend fun flushOfflinePlaybackEvents(): FlushOfflineResult

    suspend fun startLanPairing(lanIp: String): PairingSession

    suspend fun pollLanPairingResult(token: String): ServerLoginRequest?

    suspend fun stopLanPairing()

    suspend fun recordPlaybackFailureSample(
        input: PlaybackFailureSampleInput,
    ): PlaybackDiagnosticsSummary = PlaybackDiagnosticsSummary()

    suspend fun getPlaybackDiagnosticsSummary(): PlaybackDiagnosticsSummary =
        PlaybackDiagnosticsSummary()

    suspend fun clearPlaybackFailureSamples(): Int = 0

    // --- Mobile / Cross-device incremental capabilities (all have safe defaults for TV zero-regression) ---

    fun validateTvProxyUrl(rawProxyUrl: String): String =
        normalizePasswordlessHttpProxyUrl(rawProxyUrl)
            ?: throw FramaError.InvalidInput("代理地址格式无效，请使用 http://地址:端口")

    suspend fun pushServerToLanTv(pairUrl: String, request: ServerLoginRequest): Unit =
        throw FramaError.InvalidInput("当前环境不支持推送配置给客厅电视")

    suspend fun importEncryptedConfigStripProxies(
        payload: String,
        passphrase: String,
    ): MobileConfigImportReport {
        val report = importEncryptedConfig(payload, passphrase)
        return MobileConfigImportReport(
            sourceProfileName = report.sourceProfileName,
            preferencesApplied = report.preferencesApplied,
            mergedRouteCount = report.mergedRouteCount,
            strippedTvProxyCount = 0,
            pendingServers = report.pendingServers.map { it.copy(proxyUrl = null) },
        )
    }

    suspend fun discoverPlexServers(plexToken: String): List<PlexDiscoveredServer> = emptyList()

    suspend fun resolvePlaybackWithOptions(
        itemId: String,
        mediaSourceId: String? = null,
        maxBitrateBps: Long? = null,
    ): PlaybackPlan = resolvePlayback(itemId, mediaSourceId)

    suspend fun resolveOfflineDownload(
        itemId: String,
        mediaSourceId: String? = null,
        expectedServerId: String? = null,
    ): PlaybackPlan = resolvePlayback(itemId, mediaSourceId)

    suspend fun recordOfflineCachedPlaybackProgress(
        serverId: String,
        itemId: String,
        mediaSourceId: String,
        positionMs: Long,
        durationMs: Long?,
        isStopped: Boolean,
        clientSeq: Long? = null,
    ): Boolean = false

    fun allocateClientPlaybackSeq(): Long = 0L

    fun setKidsReadonlyBorrowMode(enabled: Boolean) {}

    /**
     * Atomically lock read-only Kids borrow mode, switch to the personal profile, and activate
     * ONLY `authorizedServerId` (rolling back to `fallbackKidsProfileId` on any failure).
     */
    suspend fun enterKidsReadonlyBorrow(
        personalProfileId: String,
        authorizedServerId: String,
        fallbackKidsProfileId: String,
    ): List<ServerProfile> = throw FramaError.InvalidInput("当前环境不支持儿童只读借用")

    /**
     * Atomically switch out of read-only Kids borrow mode to `targetProfileId` and clear the lock
     * only after the profile switch commits.
     */
    suspend fun exitKidsReadonlyBorrow(targetProfileId: String): UserProfile {
        setKidsReadonlyBorrowMode(false)
        return switchProfile(targetProfileId)
    }

    /**
     * Read-only fetch of library views for a specific profile's active server WITHOUT mutating
     * SQLite active profile state (zero concurrent profile-switch race).
     */
    suspend fun listProfileHomeLibraries(profileId: String): Pair<String, List<MediaLibraryView>>? = null

    /**
     * Server-side library-scoped search (Emby/Jellyfin `ParentId`; bounded fallback on Plex/fnOS).
     */
    suspend fun searchItemsInLibrary(
        keyword: String,
        parentId: String,
        limit: Int = 30,
        includeItemTypes: String? = null,
    ): List<MediaCard> = emptyList()
}
