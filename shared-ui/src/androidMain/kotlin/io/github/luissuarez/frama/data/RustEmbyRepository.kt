package io.github.luissuarez.frama.data

import io.github.luissuarez.frama.domain.AppPreferences
import io.github.luissuarez.frama.domain.AppUpdateInfo
import io.github.luissuarez.frama.domain.BackendCapabilities
import io.github.luissuarez.frama.domain.ConfigImportReport
import io.github.luissuarez.frama.domain.DeviceMetadata
import io.github.luissuarez.frama.domain.EmbyRepository
import io.github.luissuarez.frama.domain.EndpointProbeResult
import io.github.luissuarez.frama.domain.EpisodeItem
import io.github.luissuarez.frama.domain.EpisodePlaybackContext
import io.github.luissuarez.frama.domain.FlushOfflineResult
import io.github.luissuarez.frama.domain.FramaError
import io.github.luissuarez.frama.domain.HomeData
import io.github.luissuarez.frama.domain.HomeSection
import io.github.luissuarez.frama.domain.ImportedServerHint
import io.github.luissuarez.frama.domain.ItemDetail
import io.github.luissuarez.frama.domain.LibraryQuery
import io.github.luissuarez.frama.domain.MediaCard
import io.github.luissuarez.frama.domain.MediaLibraryView
import io.github.luissuarez.frama.domain.MediaSourceSummary
import io.github.luissuarez.frama.domain.MobileConfigImportReport
import io.github.luissuarez.frama.domain.PagedItems
import io.github.luissuarez.frama.domain.PairingSession
import io.github.luissuarez.frama.domain.PersonCredit
import io.github.luissuarez.frama.domain.PlaybackDiagnosticsSummary
import io.github.luissuarez.frama.domain.PlaybackEventInput
import io.github.luissuarez.frama.domain.PlaybackEventKind
import io.github.luissuarez.frama.domain.PlaybackFailureBucket
import io.github.luissuarez.frama.domain.PlaybackFailureCategory
import io.github.luissuarez.frama.domain.PlaybackFailureSampleInput
import io.github.luissuarez.frama.domain.PlaybackFailureSummaryItem
import io.github.luissuarez.frama.domain.PlaybackReportResult
import io.github.luissuarez.frama.domain.PlaybackSelectionMemoryInput
import io.github.luissuarez.frama.domain.PlexDiscoveredServer
import io.github.luissuarez.frama.domain.PlexPinInfo
import io.github.luissuarez.frama.domain.RememberedTrackSelection
import io.github.luissuarez.frama.domain.RemoteSubtitleCandidate
import io.github.luissuarez.frama.domain.SeasonInfo
import io.github.luissuarez.frama.domain.ServerAuthContext
import io.github.luissuarez.frama.domain.ServerEndpoint
import io.github.luissuarez.frama.domain.ServerKind
import io.github.luissuarez.frama.domain.ServerLoginRequest
import io.github.luissuarez.frama.domain.ServerProfile
import io.github.luissuarez.frama.domain.ServerPublicInfo
import io.github.luissuarez.frama.domain.StreamTrackMetadata
import io.github.luissuarez.frama.domain.UserProfile
import io.github.luissuarez.frama.player.BufferPreset
import io.github.luissuarez.frama.player.ExternalSubtitle
import io.github.luissuarez.frama.player.PlaybackPlan
import io.github.luissuarez.frama.player.SubtitleAppearance
import io.github.luissuarez.frama.player.SubtitleStylePreset
import java.io.File
import uniffi.emby_core.AppPreferences as FfiAppPreferences
import uniffi.emby_core.AppUpdateInfo as FfiAppUpdateInfo
import uniffi.emby_core.AppleConfigImportReport as FfiAppleConfigImportReport
import uniffi.emby_core.BackendCapabilities as FfiBackendCapabilities
import uniffi.emby_core.ConfigImportReport as FfiConfigImportReport
import uniffi.emby_core.CoreException
import uniffi.emby_core.DeviceInfo as FfiDeviceInfo
import uniffi.emby_core.EmbyCore
import uniffi.emby_core.EndpointProbeResult as FfiEndpointProbeResult
import uniffi.emby_core.EpisodeItem as FfiEpisodeItem
import uniffi.emby_core.EpisodePlaybackContext as FfiEpisodePlaybackContext
import uniffi.emby_core.ExternalSubtitleTrack as FfiExternalSubtitleTrack
import uniffi.emby_core.FlushOfflineResult as FfiFlushOfflineResult
import uniffi.emby_core.HomeData as FfiHomeData
import uniffi.emby_core.HomeSection as FfiHomeSection
import uniffi.emby_core.ImportedServerHint as FfiImportedServerHint
import uniffi.emby_core.ItemDetail as FfiItemDetail
import uniffi.emby_core.LibraryQuery as FfiLibraryQuery
import uniffi.emby_core.MediaCard as FfiMediaCard
import uniffi.emby_core.MediaLibraryView as FfiMediaLibraryView
import uniffi.emby_core.MediaSourceSummary as FfiMediaSourceSummary
import uniffi.emby_core.PagedItems as FfiPagedItems
import uniffi.emby_core.PairingSessionInfo as FfiPairingSessionInfo
import uniffi.emby_core.PersonCredit as FfiPersonCredit
import uniffi.emby_core.PlaybackDiagnosticsSummary as FfiPlaybackDiagnosticsSummary
import uniffi.emby_core.PlaybackEventInput as FfiPlaybackEventInput
import uniffi.emby_core.PlaybackEventKind as FfiPlaybackEventKind
import uniffi.emby_core.PlaybackFailureBucket as FfiPlaybackFailureBucket
import uniffi.emby_core.PlaybackFailureCategory as FfiPlaybackFailureCategory
import uniffi.emby_core.PlaybackFailureSampleInput as FfiPlaybackFailureSampleInput
import uniffi.emby_core.PlaybackFailureSummaryItem as FfiPlaybackFailureSummaryItem
import uniffi.emby_core.PlaybackPlan as FfiPlaybackPlan
import uniffi.emby_core.PlaybackReportResult as FfiPlaybackReportResult
import uniffi.emby_core.PlaybackSelectionMemoryInput as FfiPlaybackSelectionMemoryInput
import uniffi.emby_core.PlexDiscoveredServer as FfiPlexDiscoveredServer
import uniffi.emby_core.PlexPinInfo as FfiPlexPinInfo
import uniffi.emby_core.RememberedTrackSelection as FfiRememberedTrackSelection
import uniffi.emby_core.RemoteSubtitleCandidate as FfiRemoteSubtitleCandidate
import uniffi.emby_core.SeasonInfo as FfiSeasonInfo
import uniffi.emby_core.ServerAuthContext as FfiServerAuthContext
import uniffi.emby_core.ServerEndpoint as FfiServerEndpoint
import uniffi.emby_core.ServerKind as FfiServerKind
import uniffi.emby_core.ServerLoginInput as FfiServerLoginInput
import uniffi.emby_core.ServerProfile as FfiServerProfile
import uniffi.emby_core.ServerPublicInfo as FfiServerPublicInfo
import uniffi.emby_core.StreamTrackMetadata as FfiStreamTrackMetadata
import uniffi.emby_core.UserProfile as FfiUserProfile
import uniffi.emby_core.coreVersion as ffiCoreVersion
import uniffi.emby_core.getBackendCapabilities as ffiGetBackendCapabilities
import uniffi.emby_core.validateTvProxyUrl as ffiValidateTvProxyUrl

/**
 * Android-only UniFFI JNA adapter implementing commonMain's EmbyRepository.
 * Strictly isolated to androidMain so commonMain stays 100% pure Kotlin.
 *
 * When [followSystemProxy] is `true` (Android Mobile / Tablet), Rust Core follows the host OS
 * network stack & split-tunnel rules without app-level per-account proxy UI.
 */
class RustEmbyRepository(
    dataDir: String,
    device: DeviceMetadata,
    followSystemProxy: Boolean = false,
) : EmbyRepository {

    private val core: EmbyCore = wrapErrorsSync {
        val keyProvider = AndroidCredentialKeyProvider(File(dataDir))
        val managedKey = keyProvider.getOrCreateManagedKey()
        val deviceInfo = FfiDeviceInfo(
            clientName = device.clientName,
            deviceName = device.deviceName,
            deviceId = device.deviceId,
            appVersion = device.appVersion,
        )
        val instance = if (followSystemProxy) {
            EmbyCore.newAppleWithManagedCredentialKey(
                dataDir = dataDir,
                deviceInfo = deviceInfo,
                credentialKeyHex = managedKey.keyHex,
                keyRotated = managedKey.keyRotated,
                expectSealed = managedKey.expectSealed,
            )
        } else {
            EmbyCore.newWithManagedCredentialKey(
                dataDir = dataDir,
                deviceInfo = deviceInfo,
                credentialKeyHex = managedKey.keyHex,
                keyRotated = managedKey.keyRotated,
                expectSealed = managedKey.expectSealed,
            )
        }
        instance.also {
            // Confirm DB open ONLY after Rust commits migration/recovery so an earlier crash
            // keeps rotation pending & idempotent across restarts (P1-A / P1-B).
            keyProvider.confirmDatabaseOpened(managedKey)
        }
    }

    override fun coreVersion(): String = ffiCoreVersion()

    override fun getBackendCapabilities(serverKind: ServerKind): BackendCapabilities =
        ffiGetBackendCapabilities(serverKind.toFfi()).toDomain()

    override suspend fun verifyServer(
        serverUrl: String,
        serverKind: ServerKind,
        proxyUrl: String?,
    ): ServerPublicInfo = wrapErrors {
        core.verifyServer(serverUrl, serverKind.toFfi(), proxyUrl).toDomain()
    }

    override suspend fun startPlexPinAuth(proxyUrl: String?): PlexPinInfo = wrapErrors {
        core.startPlexPinAuth(proxyUrl).toDomain()
    }

    override suspend fun pollPlexPinAuth(pinId: Long, proxyUrl: String?): String? = wrapErrors {
        core.pollPlexPinAuth(pinId.coerceAtLeast(0L).toULong(), proxyUrl)
    }

    override suspend fun listProfiles(): List<UserProfile> = wrapErrors {
        core.listProfiles().map { it.toDomain() }
    }

    override suspend fun createProfile(name: String): UserProfile = wrapErrors {
        core.createProfile(name).toDomain()
    }

    override suspend fun switchProfile(profileId: String): UserProfile = wrapErrors {
        core.switchProfile(profileId).toDomain()
    }

    override suspend fun deleteProfile(profileId: String) = wrapErrors {
        core.deleteProfile(profileId)
    }

    override suspend fun exportEncryptedConfig(passphrase: String): String = wrapErrors {
        core.exportEncryptedConfig(passphrase)
    }

    override suspend fun importEncryptedConfig(
        payload: String,
        passphrase: String,
    ): ConfigImportReport = wrapErrors {
        core.importEncryptedConfig(payload, passphrase).toDomain()
    }

    override suspend fun listServers(): List<ServerProfile> = wrapErrors {
        core.listServers().map { it.toDomain() }
    }

    override suspend fun getActiveServerAuthContext(): ServerAuthContext = wrapErrors {
        core.getActiveServerAuthContext().toDomain()
    }

    override suspend fun addAndLoginServer(request: ServerLoginRequest): ServerProfile = wrapErrors {
        core.addAndLoginServer(
            FfiServerLoginInput(
                serverKind = request.serverKind.toFfi(),
                serverUrl = request.serverUrl,
                username = request.username,
                password = request.password,
                displayName = request.displayName,
                proxyUrl = request.proxyUrl,
            ),
        ).toDomain()
    }

    override suspend fun switchActiveServer(serverId: String) = wrapErrors {
        core.switchActiveServer(serverId)
    }

    override suspend fun removeServer(serverId: String) = wrapErrors {
        core.removeServer(serverId)
    }

    override suspend fun getLibraryViews(): List<MediaLibraryView> = wrapErrors {
        core.getLibraryViews().map { it.toDomain() }
    }

    override suspend fun getHomeData(): HomeData = wrapErrors {
        core.getHomeData().toDomain()
    }

    override suspend fun getLibraryItems(query: LibraryQuery): PagedItems = wrapErrors {
        core.getLibraryItems(
            FfiLibraryQuery(
                parentId = query.parentId,
                startIndex = query.startIndex.coerceAtLeast(0).toUInt(),
                limit = query.limit.coerceIn(1, 60).toUInt(),
                sortBy = query.sortBy,
                sortOrder = query.sortOrder,
                includeItemTypes = query.includeItemTypes,
                filters = query.filters,
                minYear = query.minYear?.takeIf { it > 0 }?.toUInt(),
                maxYear = query.maxYear?.takeIf { it > 0 }?.toUInt(),
                genre = query.genre,
            ),
        ).toDomain()
    }

    override suspend fun getItemDetail(itemId: String): ItemDetail = wrapErrors {
        core.getItemDetail(itemId).toDomain()
    }

    override suspend fun getSeasons(seriesId: String): List<SeasonInfo> = wrapErrors {
        core.getSeasons(seriesId).map { it.toDomain() }
    }

    override suspend fun getEpisodes(seriesId: String, seasonId: String): List<EpisodeItem> = wrapErrors {
        core.getEpisodes(seriesId, seasonId).map { it.toDomain() }
    }

    override suspend fun searchItems(
        keyword: String,
        limit: Int,
        includeItemTypes: String?,
    ): List<MediaCard> = wrapErrors {
        core.searchItems(keyword, limit.coerceIn(1, 40).toUInt(), includeItemTypes).map { it.toDomain() }
    }

    override suspend fun getAppPreferences(): AppPreferences = wrapErrors {
        core.getAppPreferences().toDomain()
    }

    override suspend fun saveAppPreferences(preferences: AppPreferences): AppPreferences = wrapErrors {
        core.saveAppPreferences(
            FfiAppPreferences(
                defaultBufferPreset = preferences.defaultBufferPreset.storageKey,
                autoPlayNextEpisode = preferences.autoPlayNextEpisode,
                autoSkipIntro = preferences.autoSkipIntro,
                subtitleScale = preferences.subtitleAppearance.scale,
                subtitleBottomPadding = preferences.subtitleAppearance.bottomPaddingFraction,
                subtitleStylePreset = preferences.subtitleAppearance.stylePreset.storageKey,
                enableAssLibass = preferences.enableAssLibass,
                enableLocalMediaRelay = preferences.enableLocalMediaRelay,
                enableAutoFrameRate = preferences.enableAutoFrameRate,
                updateSourceUrl = preferences.updateSourceUrl,
                autoCheckUpdate = preferences.autoCheckUpdate,
            ),
        ).toDomain()
    }

    override suspend fun getOfflineQueueCount(): Int = wrapErrors {
        core.getOfflineQueueCount().toInt()
    }

    override suspend fun getEpisodePlaybackContext(itemId: String): EpisodePlaybackContext = wrapErrors {
        core.getEpisodePlaybackContext(itemId).toDomain()
    }

    override suspend fun setItemPlayed(itemId: String, played: Boolean) = wrapErrors {
        core.setItemPlayed(itemId, played)
    }

    override suspend fun setItemFavorite(itemId: String, favorite: Boolean) = wrapErrors {
        core.setItemFavorite(itemId, favorite)
    }

    override suspend fun getPersonItems(
        personId: String,
        personName: String?,
        limit: Int,
    ): List<MediaCard> = wrapErrors {
        core.getPersonItems(personId, personName, limit.coerceIn(1, 40).toUInt()).map { it.toDomain() }
    }

    override suspend fun listServerEndpoints(serverId: String): List<ServerEndpoint> = wrapErrors {
        core.listServerEndpoints(serverId).map { it.toDomain() }
    }

    override suspend fun addServerEndpoint(
        serverId: String,
        label: String,
        rawUrl: String,
    ): List<ServerEndpoint> = wrapErrors {
        core.addServerEndpoint(serverId, label, rawUrl).map { it.toDomain() }
    }

    override suspend fun removeServerEndpoint(
        serverId: String,
        endpointId: Long,
    ): List<ServerEndpoint> = wrapErrors {
        core.removeServerEndpoint(serverId, endpointId).map { it.toDomain() }
    }

    override suspend fun probeServerEndpoints(serverId: String): List<EndpointProbeResult> = wrapErrors {
        core.probeServerEndpoints(serverId).map { it.toDomain() }
    }

    override suspend fun selectServerEndpoint(serverId: String, rawUrl: String): ServerProfile = wrapErrors {
        core.selectServerEndpoint(serverId, rawUrl).toDomain()
    }

    override suspend fun updateServerProxy(serverId: String, proxyUrl: String?): ServerProfile = wrapErrors {
        core.updateServerProxy(serverId, proxyUrl).toDomain()
    }

    override suspend fun testServerProxy(serverId: String, proxyUrl: String?): EndpointProbeResult = wrapErrors {
        core.testServerProxy(serverId, proxyUrl).toDomain()
    }

    override suspend fun checkAppUpdate(
        currentVersion: String,
        preferredAbi: String,
        customSourceUrl: String?,
    ): AppUpdateInfo = wrapErrors {
        core.checkAppUpdate(currentVersion, preferredAbi, customSourceUrl).toDomain()
    }

    override suspend fun checkAppUpdateAuto(
        currentVersion: String,
        preferredAbi: String,
    ): AppUpdateInfo? = wrapErrors {
        core.checkAppUpdateAuto(currentVersion, preferredAbi)?.toDomain()
    }

    override suspend fun dismissAppUpdate(version: String) = wrapErrors {
        core.dismissAppUpdate(version)
    }

    override suspend fun resolvePlayback(itemId: String, mediaSourceId: String?): PlaybackPlan = wrapErrors {
        // Auth context, serverId, and clientSessionId are atomically bound inside Rust Core
        // during resolve_playback so background server/profile switches can never mix credentials (P1-03).
        core.resolvePlayback(itemId, mediaSourceId).toDomain()
    }

    override suspend fun revokePlaybackRelay(clientSessionId: String) = wrapErrors {
        core.revokePlaybackRelay(clientSessionId)
    }

    override suspend fun savePlaybackSelection(input: PlaybackSelectionMemoryInput) = wrapErrors {
        core.savePlaybackSelection(
            FfiPlaybackSelectionMemoryInput(
                itemId = input.itemId,
                seriesId = input.seriesId,
                updateMediaSource = input.updateMediaSource,
                mediaSourceId = input.mediaSourceId,
                mediaSourceName = input.mediaSourceName,
                mediaSourceBadge = input.mediaSourceBadge,
                updateAudio = input.updateAudio,
                audioLanguage = input.audioLanguage,
                audioLabel = input.audioLabel,
                audioCodec = input.audioCodec,
                audioTrackIndex = input.audioTrackIndex?.takeIf { it >= 0 }?.toUInt(),
                updateSubtitle = input.updateSubtitle,
                subtitleMode = input.subtitleMode,
                subtitleLanguage = input.subtitleLanguage,
                subtitleLabel = input.subtitleLabel,
                subtitleCodec = input.subtitleCodec,
                subtitleTrackIndex = input.subtitleTrackIndex?.takeIf { it >= 0 }?.toUInt(),
                subtitleExternalId = input.subtitleExternalId,
            ),
        )
    }

    override suspend fun saveSeriesSkipPreference(
        seriesId: String,
        introEndMs: Long?,
        outroDurationMs: Long?,
    ) = wrapErrors {
        core.saveSeriesSkipPreference(
            seriesId = seriesId,
            introEndMs = introEndMs?.coerceAtLeast(0L)?.toULong(),
            outroDurationMs = outroDurationMs?.coerceAtLeast(0L)?.toULong(),
        )
    }

    override suspend fun searchRemoteSubtitles(
        itemId: String,
        language: String,
    ): List<RemoteSubtitleCandidate> = wrapErrors {
        core.searchRemoteSubtitles(itemId, language).map { it.toDomain() }
    }

    override suspend fun downloadRemoteSubtitle(
        itemId: String,
        subtitleId: String,
    ) = wrapErrors {
        core.downloadRemoteSubtitle(itemId, subtitleId)
    }

    override suspend fun reportPlaybackEvent(event: PlaybackEventInput): PlaybackReportResult = wrapErrors {
        core.reportPlaybackEvent(
            FfiPlaybackEventInput(
                clientSessionId = event.clientSessionId,
                serverId = event.serverId,
                itemId = event.itemId,
                mediaSourceId = event.mediaSourceId,
                playSessionId = event.playSessionId,
                kind = event.kind.toFfi(),
                positionMs = event.positionMs.coerceAtLeast(0L).toULong(),
                isPaused = event.isPaused,
            ),
        ).toDomain()
    }

    override suspend fun flushOfflinePlaybackEvents(): FlushOfflineResult = wrapErrors {
        core.flushOfflinePlaybackEvents().toDomain()
    }

    override suspend fun startLanPairing(lanIp: String): PairingSession = wrapErrors {
        core.startLanPairing(lanIp).toDomain()
    }

    override suspend fun pollLanPairingResult(token: String): ServerLoginRequest? = wrapErrors {
        core.pollLanPairingResult(token)?.let {
            ServerLoginRequest(
                serverKind = it.serverKind.toDomain(),
                serverUrl = it.serverUrl,
                username = it.username,
                password = it.password,
                displayName = it.displayName,
                proxyUrl = it.proxyUrl,
            )
        }
    }

    override suspend fun stopLanPairing() = wrapErrors {
        core.stopLanPairing()
    }

    override suspend fun recordPlaybackFailureSample(
        input: PlaybackFailureSampleInput,
    ): PlaybackDiagnosticsSummary = wrapErrors {
        core.recordPlaybackFailureSample(
            FfiPlaybackFailureSampleInput(
                category = input.category.toFfi(),
                errorCode = input.errorCode,
                videoCodec = input.videoCodec,
                audioCodec = input.audioCodec,
                container = input.container,
                hdrFormat = input.hdrFormat,
                deviceAbi = input.deviceAbi,
                memoryTier = input.memoryTier,
                androidSdk = input.androidSdk.coerceAtLeast(0).toUInt(),
                usedLocalRelay = input.usedLocalRelay,
                assLibassEnabled = input.assLibassEnabled,
                autoFrameRateEnabled = input.autoFrameRateEnabled,
            ),
        ).toDomain()
    }

    override suspend fun getPlaybackDiagnosticsSummary(): PlaybackDiagnosticsSummary = wrapErrors {
        core.getPlaybackDiagnosticsSummary().toDomain()
    }

    override suspend fun clearPlaybackFailureSamples(): Int = wrapErrors {
        core.clearPlaybackFailureSamples().toInt()
    }

    override fun validateTvProxyUrl(rawProxyUrl: String): String = wrapErrorsSync {
        ffiValidateTvProxyUrl(rawProxyUrl)
    }

    override suspend fun pushServerToLanTv(pairUrl: String, request: ServerLoginRequest) = wrapErrors {
        core.pushServerToLanTv(
            pairUrl = pairUrl,
            input = FfiServerLoginInput(
                serverKind = request.serverKind.toFfi(),
                serverUrl = request.serverUrl,
                username = request.username,
                password = request.password,
                displayName = request.displayName,
                proxyUrl = request.proxyUrl,
            ),
        )
    }

    override suspend fun importEncryptedConfigStripProxies(
        payload: String,
        passphrase: String,
    ): MobileConfigImportReport = wrapErrors {
        core.importEncryptedConfigForApple(payload, passphrase).toDomain()
    }

    override suspend fun discoverPlexServers(plexToken: String): List<PlexDiscoveredServer> = wrapErrors {
        core.discoverPlexServers(plexToken).map { it.toDomain() }
    }

    override suspend fun resolvePlaybackWithOptions(
        itemId: String,
        mediaSourceId: String?,
        maxBitrateBps: Long?,
    ): PlaybackPlan = wrapErrors {
        if (maxBitrateBps == null || maxBitrateBps <= 0L) {
            core.resolvePlayback(itemId, mediaSourceId).toDomain()
        } else {
            core.resolveApplePlayback(
                itemId = itemId,
                mediaSourceId = mediaSourceId,
                maxBitrateBps = maxBitrateBps.toULong(),
                requireAvplayerCompatible = false,
            ).toDomain()
        }
    }

    override suspend fun resolveOfflineDownload(
        itemId: String,
        mediaSourceId: String?,
        expectedServerId: String?,
    ): PlaybackPlan = wrapErrors {
        core.resolveAppleOfflineDownload(
            itemId = itemId,
            mediaSourceId = mediaSourceId,
            requireAvplayerCompatible = false,
            expectedServerId = expectedServerId,
        ).toDomain()
    }

    override suspend fun recordOfflineCachedPlaybackProgress(
        serverId: String,
        itemId: String,
        mediaSourceId: String,
        positionMs: Long,
        durationMs: Long?,
        isStopped: Boolean,
        clientSeq: Long?,
    ): Boolean = wrapErrors {
        core.recordOfflineCachedPlaybackProgress(
            serverId = serverId,
            itemId = itemId,
            mediaSourceId = mediaSourceId,
            positionMs = positionMs.coerceAtLeast(0L).toULong(),
            durationMs = durationMs?.takeIf { it > 0L }?.toULong(),
            isStopped = isStopped,
            clientSeq = clientSeq?.takeIf { it > 0L }?.toULong(),
        )
    }

    override fun allocateClientPlaybackSeq(): Long =
        core.allocateClientPlaybackSeq().toLong()

    override fun setKidsReadonlyBorrowMode(enabled: Boolean) {
        core.setKidsReadonlyBorrowMode(enabled)
    }

    override suspend fun enterKidsReadonlyBorrow(
        personalProfileId: String,
        authorizedServerId: String,
        fallbackKidsProfileId: String,
    ): List<ServerProfile> = wrapErrors {
        core.enterKidsReadonlyBorrow(
            personalProfileId = personalProfileId,
            authorizedServerId = authorizedServerId,
            fallbackKidsProfileId = fallbackKidsProfileId,
        ).map { it.toDomain() }
    }

    override suspend fun exitKidsReadonlyBorrow(targetProfileId: String): UserProfile = wrapErrors {
        core.exitKidsReadonlyBorrow(targetProfileId).toDomain()
    }

    override suspend fun listProfileHomeLibraries(
        profileId: String,
    ): Pair<String, List<MediaLibraryView>>? = wrapErrors {
        core.listProfileHomeLibraries(profileId)?.let { snap ->
            snap.serverId to snap.libraries.map { it.toDomain() }
        }
    }

    override suspend fun searchItemsInLibrary(
        keyword: String,
        parentId: String,
        limit: Int,
        includeItemTypes: String?,
    ): List<MediaCard> = wrapErrors {
        core.searchItemsInLibrary(
            keyword = keyword,
            parentId = parentId,
            limit = limit.coerceIn(1, 40).toUInt(),
            includeItemTypes = includeItemTypes,
        ).map { it.toDomain() }
    }

    fun close() {
        core.close()
    }
}

private inline fun <T> wrapErrorsSync(block: () -> T): T =
    try {
        block()
    } catch (e: CoreException) {
        throw e.toDomain()
    }

private suspend inline fun <T> wrapErrors(crossinline block: suspend () -> T): T =
    try {
        block()
    } catch (e: CoreException) {
        throw e.toDomain()
    }

private fun CoreException.toDomain(): FramaError = when (this) {
    is CoreException.InvalidInput -> FramaError.InvalidInput(detail)
    is CoreException.Network -> FramaError.Network(detail)
    is CoreException.AuthFailed -> FramaError.AuthFailed(detail)
    is CoreException.NoActiveServer -> FramaError.NoActiveServer
    is CoreException.Storage -> FramaError.Storage(detail)
    is CoreException.Pairing -> FramaError.Pairing(detail)
    is CoreException.UnsupportedMedia -> FramaError.UnsupportedMedia(detail)
}

private fun ServerKind.toFfi(): FfiServerKind = when (this) {
    ServerKind.EMBY -> FfiServerKind.EMBY
    ServerKind.JELLYFIN -> FfiServerKind.JELLYFIN
    ServerKind.PLEX -> FfiServerKind.PLEX
    ServerKind.FNOS -> FfiServerKind.FN_OS
}

private fun FfiServerKind.toDomain(): ServerKind = when (this) {
    FfiServerKind.EMBY -> ServerKind.EMBY
    FfiServerKind.JELLYFIN -> ServerKind.JELLYFIN
    FfiServerKind.PLEX -> ServerKind.PLEX
    FfiServerKind.FN_OS -> ServerKind.FNOS
}

private fun FfiPlexPinInfo.toDomain() = PlexPinInfo(
    pinId = pinId.toLong(),
    code = code,
    authUrl = authUrl,
    expiresInSecs = expiresInSecs.toLong(),
)

private fun FfiServerPublicInfo.toDomain() = ServerPublicInfo(
    serverKind = serverKind.toDomain(),
    serverId = serverId,
    serverName = serverName,
    version = version,
    normalizedUrl = normalizedUrl,
)

private fun FfiServerProfile.toDomain() = ServerProfile(
    id = id,
    serverKind = serverKind.toDomain(),
    name = name,
    baseUrl = baseUrl,
    userId = userId,
    username = username,
    proxyUrl = proxyUrl,
    isActive = isActive,
)

private fun FfiServerAuthContext.toDomain() = ServerAuthContext(
    serverId = serverId,
    originScheme = originScheme,
    originHost = originHost,
    originPort = originPort.toInt(),
    authHeaderName = authHeaderName,
    authorizationHeader = authorizationHeader,
    secondaryHeaderName = secondaryHeaderName,
    secondaryHeaderValue = secondaryHeaderValue,
    fnosSigningSecret = fnosSigningSecret,
    proxyUrl = proxyUrl,
)

private fun FfiPairingSessionInfo.toDomain() = PairingSession(
    pairUrl = pairUrl,
    token = token,
    port = port.toInt(),
    expiresInSecs = expiresInSecs.toLong(),
)

private fun FfiMediaLibraryView.toDomain() = MediaLibraryView(
    id = id,
    name = name,
    collectionType = collectionType,
    posterUrl = posterUrl,
)

private fun FfiMediaCard.toDomain() = MediaCard(
    id = id,
    title = title,
    subtitle = subtitle,
    itemType = itemType,
    year = year?.toInt(),
    rating = rating,
    posterUrl = posterUrl,
    backdropUrl = backdropUrl,
    playedPercentage = playedPercentage,
    resumePositionMs = resumePositionMs.toLong(),
    durationMs = durationMs?.toLong(),
    genres = genres,
)

private fun FfiHomeSection.toDomain() = HomeSection(
    id = id,
    title = title,
    items = items.map { it.toDomain() },
)

private fun FfiHomeData.toDomain() = HomeData(
    activeServer = activeServer.toDomain(),
    libraries = libraries.map { it.toDomain() },
    resumeItems = resumeItems.map { it.toDomain() },
    favoriteItems = favoriteItems.map { it.toDomain() },
    latestSections = latestSections.map { it.toDomain() },
)

private fun FfiPagedItems.toDomain() = PagedItems(
    items = items.map { it.toDomain() },
    totalCount = totalCount.toInt(),
    startIndex = startIndex.toInt(),
)

private fun FfiMediaSourceSummary.toDomain() = MediaSourceSummary(
    id = id,
    name = name,
    container = container,
    sizeBytes = sizeBytes?.toLong(),
    bitrate = bitrate?.toLong(),
    videoBadge = videoBadge,
    supportsDirectPlay = supportsDirectPlay,
    supportsDirectStream = supportsDirectStream,
)

private fun FfiPersonCredit.toDomain() = PersonCredit(
    id = id,
    name = name,
    role = role,
    personType = personType,
    imageUrl = imageUrl,
)

private fun FfiItemDetail.toDomain() = ItemDetail(
    id = id,
    title = title,
    itemType = itemType,
    overview = overview,
    year = year?.toInt(),
    rating = rating,
    genres = genres,
    posterUrl = posterUrl,
    backdropUrl = backdropUrl,
    durationMs = durationMs?.toLong(),
    resumePositionMs = resumePositionMs.toLong(),
    playedPercentage = playedPercentage,
    isPlayed = isPlayed,
    isFavorite = isFavorite,
    seriesId = seriesId,
    seasonId = seasonId,
    mediaSources = mediaSources.map { it.toDomain() },
    preferredMediaSourceId = preferredMediaSourceId,
    people = people.map { it.toDomain() },
)

private fun FfiSeasonInfo.toDomain() = SeasonInfo(
    id = id,
    title = title,
    seasonNumber = seasonNumber?.toInt(),
    posterUrl = posterUrl,
)

private fun FfiEpisodeItem.toDomain() = EpisodeItem(
    id = id,
    title = title,
    seasonNumber = seasonNumber?.toInt(),
    episodeNumber = episodeNumber?.toInt(),
    overview = overview,
    posterUrl = posterUrl,
    durationMs = durationMs?.toLong(),
    resumePositionMs = resumePositionMs.toLong(),
    playedPercentage = playedPercentage,
)

private fun FfiStreamTrackMetadata.toDomain() = StreamTrackMetadata(
    embyIndex = embyIndex.toInt(),
    streamType = streamType,
    label = label,
    language = language,
    codec = codec,
    channels = channels?.toInt(),
    isDefault = isDefault,
    isForced = isForced,
    isExternal = isExternal,
)

private fun FfiExternalSubtitleTrack.toDomain() = ExternalSubtitle(
    id = "ext-$embyIndex",
    label = label,
    language = language,
    format = format,
    mimeType = mimeType,
    url = url,
    relayUrl = relayUrl,
)

private fun FfiRememberedTrackSelection.toDomain() = RememberedTrackSelection(
    exactSourceMatch = exactSourceMatch,
    audioLanguage = audioLanguage,
    audioLabel = audioLabel,
    audioCodec = audioCodec,
    audioTrackIndex = audioTrackIndex?.toInt(),
    subtitleMode = subtitleMode,
    subtitleLanguage = subtitleLanguage,
    subtitleLabel = subtitleLabel,
    subtitleCodec = subtitleCodec,
    subtitleTrackIndex = subtitleTrackIndex?.toInt(),
    subtitleExternalId = subtitleExternalId,
)

private fun FfiPlaybackPlan.toDomain() = PlaybackPlan(
    itemId = itemId,
    seriesId = seriesId,
    serverId = serverId,
    clientSessionId = clientSessionId,
    authContext = authContext.toDomain(),
    title = title,
    streamUrl = streamUrl,
    relayStreamUrl = relayStreamUrl,
    playSessionId = playSessionId,
    mediaSourceId = mediaSourceId,
    resumePositionMs = resumePositionMs.toLong(),
    durationMs = durationMs?.toLong(),
    videoBadge = videoBadge,
    audioTracks = audioTracks.map { it.toDomain() },
    subtitleTracks = subtitleTracks.map { it.toDomain() },
    externalSubtitles = externalSubtitles.map { it.toDomain() },
    preferredAudioLanguage = preferredAudioLanguage,
    preferredSubtitleLanguage = preferredSubtitleLanguage,
    rememberedSelection = rememberedSelection?.toDomain(),
    mediaSources = mediaSources.map { it.toDomain() },
    introStartMs = introStartMs?.toLong(),
    introEndMs = introEndMs?.toLong(),
    outroStartMs = outroStartMs?.toLong(),
    chapterIntroStartMs = chapterIntroStartMs?.toLong(),
    chapterIntroEndMs = chapterIntroEndMs?.toLong(),
    chapterOutroStartMs = chapterOutroStartMs?.toLong(),
    customIntroEndMs = customIntroEndMs?.toLong(),
    customOutroDurationMs = customOutroDurationMs?.toLong(),
)

private fun PlaybackEventKind.toFfi(): FfiPlaybackEventKind = when (this) {
    PlaybackEventKind.START -> FfiPlaybackEventKind.START
    PlaybackEventKind.PROGRESS -> FfiPlaybackEventKind.PROGRESS
    PlaybackEventKind.PAUSED -> FfiPlaybackEventKind.PAUSED
    PlaybackEventKind.SEEKED -> FfiPlaybackEventKind.SEEKED
    PlaybackEventKind.STOPPED -> FfiPlaybackEventKind.STOPPED
}

private fun FfiPlaybackReportResult.toDomain(): PlaybackReportResult = when (this) {
    FfiPlaybackReportResult.SENT -> PlaybackReportResult.SENT
    FfiPlaybackReportResult.THROTTLED -> PlaybackReportResult.THROTTLED
    FfiPlaybackReportResult.QUEUED_OFFLINE -> PlaybackReportResult.QUEUED_OFFLINE
    FfiPlaybackReportResult.IGNORED_DUPLICATE -> PlaybackReportResult.IGNORED_DUPLICATE
}

private fun FfiFlushOfflineResult.toDomain() = FlushOfflineResult(
    sentCount = sentCount.toInt(),
    droppedCount = droppedCount.toInt(),
    remainingCount = remainingCount.toInt(),
    authFailed = authFailed,
)

private fun FfiAppPreferences.toDomain() = AppPreferences(
    defaultBufferPreset = BufferPreset.fromStorageKey(defaultBufferPreset),
    autoPlayNextEpisode = autoPlayNextEpisode,
    autoSkipIntro = autoSkipIntro,
    subtitleAppearance = SubtitleAppearance(
        scale = subtitleScale,
        bottomPaddingFraction = subtitleBottomPadding,
        stylePreset = SubtitleStylePreset.fromStorageKey(subtitleStylePreset),
    ),
    enableAssLibass = enableAssLibass,
    enableLocalMediaRelay = enableLocalMediaRelay,
    enableAutoFrameRate = enableAutoFrameRate,
    updateSourceUrl = updateSourceUrl,
    autoCheckUpdate = autoCheckUpdate,
)

private fun FfiEpisodePlaybackContext.toDomain() = EpisodePlaybackContext(
    seriesId = seriesId,
    seasonId = seasonId,
    seasonEpisodes = seasonEpisodes.map { it.toDomain() },
    nextEpisode = nextEpisode?.toDomain(),
)

private fun FfiServerEndpoint.toDomain() = ServerEndpoint(
    id = id,
    serverId = serverId,
    label = label,
    baseUrl = baseUrl,
    lastLatencyMs = lastLatencyMs?.toLong(),
    isActiveUrl = isActiveUrl,
)

private fun FfiEndpointProbeResult.toDomain() = EndpointProbeResult(
    label = label,
    baseUrl = baseUrl,
    reachable = reachable,
    latencyMs = latencyMs?.toLong(),
    serverIdMatched = serverIdMatched,
    errorDetail = errorDetail,
)

private fun FfiAppUpdateInfo.toDomain() = AppUpdateInfo(
    currentVersion = currentVersion,
    latestVersion = latestVersion,
    hasUpdate = hasUpdate,
    releaseUrl = releaseUrl,
    apkDownloadUrl = apkDownloadUrl,
    apkSha256 = apkSha256,
    apkSizeBytes = apkSizeBytes?.toLong(),
    notesPreview = notesPreview,
    sourceLabel = sourceLabel,
    isDismissed = isDismissed,
)

private fun FfiBackendCapabilities.toDomain() = BackendCapabilities(
    supportsPasswordLogin = supportsPasswordLogin,
    supportsPinAuth = supportsPinAuth,
    supportsMultiEndpointProbe = supportsMultiEndpointProbe,
    supportsFavoritesShelf = supportsFavoritesShelf,
    supportsFavoriteFilter = supportsFavoriteFilter,
    supportsBoxsetFilter = supportsBoxsetFilter,
    supportsPersonCredits = supportsPersonCredits,
    supportsYearFilter = supportsYearFilter,
    supportsUnplayedFilter = supportsUnplayedFilter,
    supportsChaptersSkip = supportsChaptersSkip,
    supportsExternalSubtitles = supportsExternalSubtitles,
    supportsMultiVersionSources = supportsMultiVersionSources,
    supportsFavoriteToggle = supportsFavoriteToggle,
    supportsPlayedToggle = supportsPlayedToggle,
    supportsRemoteSubtitleSearch = supportsRemoteSubtitleSearch,
)

private fun FfiRemoteSubtitleCandidate.toDomain() = RemoteSubtitleCandidate(
    id = id,
    name = name,
    providerName = providerName,
    format = format,
    language = language,
    downloadCount = downloadCount?.toLong(),
    communityRating = communityRating,
    isHashMatch = isHashMatch,
)

private fun FfiUserProfile.toDomain() = UserProfile(
    id = id,
    name = name,
    isActive = isActive,
)

private fun FfiImportedServerHint.toDomain() = ImportedServerHint(
    serverKind = serverKind.toDomain(),
    name = name,
    baseUrl = baseUrl,
    username = username,
    proxyUrl = proxyUrl,
    endpointUrls = endpointUrls,
)

private fun FfiConfigImportReport.toDomain() = ConfigImportReport(
    sourceProfileName = sourceProfileName,
    preferencesApplied = preferencesApplied,
    mergedRouteCount = mergedRouteCount.toInt(),
    pendingServers = pendingServers.map { it.toDomain() },
)

private fun FfiAppleConfigImportReport.toDomain() = MobileConfigImportReport(
    sourceProfileName = sourceProfileName,
    preferencesApplied = preferencesApplied,
    mergedRouteCount = mergedRouteCount.toInt(),
    strippedTvProxyCount = strippedTvProxyCount.toInt(),
    pendingServers = pendingServers.map { it.toDomain() },
)

private fun FfiPlexDiscoveredServer.toDomain() = PlexDiscoveredServer(
    name = name,
    machineIdentifier = machineIdentifier,
    preferredUri = preferredUri,
    isLocal = isLocal,
)

private fun PlaybackFailureCategory.toFfi(): FfiPlaybackFailureCategory = when (this) {
    PlaybackFailureCategory.DECODER_UNSUPPORTED -> FfiPlaybackFailureCategory.DECODER_UNSUPPORTED
    PlaybackFailureCategory.AUDIO_SINK -> FfiPlaybackFailureCategory.AUDIO_SINK
    PlaybackFailureCategory.SUBTITLE_RENDER -> FfiPlaybackFailureCategory.SUBTITLE_RENDER
    PlaybackFailureCategory.CONTAINER_DEMUX -> FfiPlaybackFailureCategory.CONTAINER_DEMUX
    PlaybackFailureCategory.NETWORK_HTTP -> FfiPlaybackFailureCategory.NETWORK_HTTP
    PlaybackFailureCategory.LINK_EXPIRED -> FfiPlaybackFailureCategory.LINK_EXPIRED
    PlaybackFailureCategory.UNKNOWN -> FfiPlaybackFailureCategory.UNKNOWN
}

private fun FfiPlaybackFailureCategory.toDomain(): PlaybackFailureCategory = when (this) {
    FfiPlaybackFailureCategory.DECODER_UNSUPPORTED -> PlaybackFailureCategory.DECODER_UNSUPPORTED
    FfiPlaybackFailureCategory.AUDIO_SINK -> PlaybackFailureCategory.AUDIO_SINK
    FfiPlaybackFailureCategory.SUBTITLE_RENDER -> PlaybackFailureCategory.SUBTITLE_RENDER
    FfiPlaybackFailureCategory.CONTAINER_DEMUX -> PlaybackFailureCategory.CONTAINER_DEMUX
    FfiPlaybackFailureCategory.NETWORK_HTTP -> PlaybackFailureCategory.NETWORK_HTTP
    FfiPlaybackFailureCategory.LINK_EXPIRED -> PlaybackFailureCategory.LINK_EXPIRED
    FfiPlaybackFailureCategory.UNKNOWN -> PlaybackFailureCategory.UNKNOWN
}

private fun FfiPlaybackFailureBucket.toDomain() = PlaybackFailureBucket(
    category = category.toDomain(),
    count = count.toInt(),
)

private fun FfiPlaybackFailureSummaryItem.toDomain() = PlaybackFailureSummaryItem(
    id = id,
    category = category.toDomain(),
    errorCode = errorCode,
    videoCodec = videoCodec,
    audioCodec = audioCodec,
    container = container,
    hdrFormat = hdrFormat,
    deviceAbi = deviceAbi,
    memoryTier = memoryTier,
    androidSdk = androidSdk.toInt(),
    usedLocalRelay = usedLocalRelay,
    assLibassEnabled = assLibassEnabled,
    autoFrameRateEnabled = autoFrameRateEnabled,
    recordedAt = recordedAt,
)

private fun FfiPlaybackDiagnosticsSummary.toDomain() = PlaybackDiagnosticsSummary(
    totalSamples = totalSamples.toInt(),
    libmpvThreshold = libmpvThreshold.toInt(),
    thresholdReached = thresholdReached,
    buckets = buckets.map { it.toDomain() },
    recentSamples = recentSamples.map { it.toDomain() },
)
