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
}
