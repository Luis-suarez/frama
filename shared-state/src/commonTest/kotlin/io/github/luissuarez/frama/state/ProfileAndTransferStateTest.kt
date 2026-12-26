package io.github.luissuarez.frama.state

import io.github.luissuarez.frama.domain.AppPreferences
import io.github.luissuarez.frama.domain.AppUpdateInfo
import io.github.luissuarez.frama.domain.ConfigImportReport
import io.github.luissuarez.frama.domain.EmbyRepository
import io.github.luissuarez.frama.domain.EndpointProbeResult
import io.github.luissuarez.frama.domain.EpisodeItem
import io.github.luissuarez.frama.domain.EpisodePlaybackContext
import io.github.luissuarez.frama.domain.FlushOfflineResult
import io.github.luissuarez.frama.domain.FramaError
import io.github.luissuarez.frama.domain.HomeData
import io.github.luissuarez.frama.domain.ImportedServerHint
import io.github.luissuarez.frama.domain.ItemDetail
import io.github.luissuarez.frama.domain.LibraryQuery
import io.github.luissuarez.frama.domain.MediaCard
import io.github.luissuarez.frama.domain.MediaLibraryView
import io.github.luissuarez.frama.domain.PagedItems
import io.github.luissuarez.frama.domain.PairingSession
import io.github.luissuarez.frama.domain.PlaybackEventInput
import io.github.luissuarez.frama.domain.PlaybackReportResult
import io.github.luissuarez.frama.domain.SeasonInfo
import io.github.luissuarez.frama.domain.ServerAuthContext
import io.github.luissuarez.frama.domain.ServerEndpoint
import io.github.luissuarez.frama.domain.ServerKind
import io.github.luissuarez.frama.domain.ServerLoginRequest
import io.github.luissuarez.frama.domain.ServerProfile
import io.github.luissuarez.frama.domain.ServerPublicInfo
import io.github.luissuarez.frama.domain.UserProfile
import io.github.luissuarez.frama.player.BufferPreset
import io.github.luissuarez.frama.player.PlaybackPlan
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakeProfileRepository : EmbyRepository {
    private val profiles = mutableListOf(
        UserProfile(id = "default", name = "默认成员", isActive = true),
    )
    private val serversByProfile = mutableMapOf<String, MutableList<ServerProfile>>(
        "default" to mutableListOf(
            ServerProfile(
                id = "srv-1:u1",
                serverKind = ServerKind.EMBY,
                name = "客厅主服",
                baseUrl = "http://192.168.1.10:8096/",
                userId = "u1",
                username = "demo-user",
                isActive = true,
            ),
        ),
    )
    private val prefsByProfile = mutableMapOf(
        "default" to AppPreferences(defaultBufferPreset = BufferPreset.HIGH_BITRATE, autoSkipIntro = true),
    )
    private var activeProfileId = "default"
    var lastExportPassphrase: String? = null
    var lastImportedPayload: String? = null

    override fun coreVersion(): String = "0.2.2"
    override suspend fun listProfiles(): List<UserProfile> = profiles.toList()
    override suspend fun createProfile(name: String): UserProfile {
        val created = UserProfile(id = "prof-${profiles.size + 1}", name = name, isActive = false)
        profiles += created
        serversByProfile[created.id] = mutableListOf()
        prefsByProfile[created.id] = AppPreferences()
        return created
    }

    override suspend fun switchProfile(profileId: String): UserProfile {
        val target = profiles.firstOrNull { it.id == profileId }
            ?: throw FramaError.InvalidInput("profile not found")
        activeProfileId = target.id
        for (i in profiles.indices) {
            profiles[i] = profiles[i].copy(isActive = profiles[i].id == profileId)
        }
        return profiles.first { it.id == profileId }
    }

    override suspend fun listServers(): List<ServerProfile> =
        serversByProfile[activeProfileId].orEmpty().toList()

    override suspend fun getAppPreferences(): AppPreferences =
        prefsByProfile[activeProfileId] ?: AppPreferences()

    override suspend fun exportEncryptedConfig(passphrase: String): String {
        lastExportPassphrase = passphrase
        return "${CONFIG_TRANSFER_PREFIX}demoEncryptedPayload"
    }

    override suspend fun importEncryptedConfig(payload: String, passphrase: String): ConfigImportReport {
        lastImportedPayload = payload
        return ConfigImportReport(
            sourceProfileName = "默认成员",
            preferencesApplied = true,
            mergedRouteCount = 1,
            pendingServers = listOf(
                ImportedServerHint(
                    serverKind = ServerKind.EMBY,
                    name = "客厅主服",
                    baseUrl = "http://192.168.1.10:8096/",
                    username = "demo-user",
                    endpointUrls = listOf("http://192.168.1.10:8096/"),
                ),
            ),
        )
    }

    override suspend fun verifyServer(
        serverUrl: String,
        serverKind: ServerKind,
        proxyUrl: String?,
    ): ServerPublicInfo = error("unused")
    override suspend fun getActiveServerAuthContext(): ServerAuthContext = error("unused")
    override suspend fun addAndLoginServer(request: ServerLoginRequest): ServerProfile = error("unused")
    override suspend fun switchActiveServer(serverId: String) = Unit
    override suspend fun removeServer(serverId: String) = Unit
    override suspend fun getLibraryViews(): List<MediaLibraryView> = emptyList()
    override suspend fun getHomeData(): HomeData = error("unused")
    override suspend fun getLibraryItems(query: LibraryQuery): PagedItems = error("unused")
    override suspend fun getItemDetail(itemId: String): ItemDetail = error("unused")
    override suspend fun getSeasons(seriesId: String): List<SeasonInfo> = emptyList()
    override suspend fun getEpisodes(seriesId: String, seasonId: String): List<EpisodeItem> = emptyList()
    override suspend fun searchItems(keyword: String, limit: Int, includeItemTypes: String?): List<MediaCard> = emptyList()
    override suspend fun saveAppPreferences(preferences: AppPreferences): AppPreferences = preferences
    override suspend fun getOfflineQueueCount(): Int = 0
    override suspend fun getEpisodePlaybackContext(itemId: String): EpisodePlaybackContext = error("unused")
    override suspend fun setItemPlayed(itemId: String, played: Boolean) = Unit
    override suspend fun setItemFavorite(itemId: String, favorite: Boolean) = Unit
    override suspend fun getPersonItems(personId: String, personName: String?, limit: Int): List<MediaCard> = emptyList()
    override suspend fun listServerEndpoints(serverId: String): List<ServerEndpoint> = emptyList()
    override suspend fun addServerEndpoint(serverId: String, label: String, rawUrl: String): List<ServerEndpoint> = emptyList()
    override suspend fun removeServerEndpoint(serverId: String, endpointId: Long): List<ServerEndpoint> = emptyList()
    override suspend fun probeServerEndpoints(serverId: String): List<EndpointProbeResult> = emptyList()
    override suspend fun selectServerEndpoint(serverId: String, rawUrl: String): ServerProfile = error("unused")
    override suspend fun checkAppUpdate(currentVersion: String, preferredAbi: String, customSourceUrl: String?): AppUpdateInfo = error("unused")
    override suspend fun resolvePlayback(itemId: String, mediaSourceId: String?): PlaybackPlan = error("unused")
    override suspend fun reportPlaybackEvent(event: PlaybackEventInput): PlaybackReportResult = PlaybackReportResult.SENT
    override suspend fun flushOfflinePlaybackEvents(): FlushOfflineResult = FlushOfflineResult(0, 0, 0, false)
    override suspend fun startLanPairing(lanIp: String): PairingSession = error("unused")
    override suspend fun pollLanPairingResult(token: String): ServerLoginRequest? = null
    override suspend fun stopLanPairing() = Unit
}

class ProfileAndTransferStateTest {

    @Test
    fun validatorsEnforceProfileNameAndPassphraseBounds() {
        assertNotNull(validateProfileName("   "))
        assertNotNull(validateProfileName("a".repeat(25)))
        assertNull(validateProfileName("儿童空间"))

        assertNotNull(validateTransferPassphrase("12345"))
        assertNull(validateTransferPassphrase("Frama2026"))
    }

    @Test
    fun creatingAndSwitchingProfileIsolatesServersAndSignalsSetupNeeded() = runTest {
        val repo = FakeProfileRepository()
        val coordinator = ProfileSessionCoordinator(repo)

        val created = coordinator.createAndSwitchProfile("  儿童空间  ")
        assertEquals("儿童空间", created.activeProfile.name)
        assertTrue(created.activeProfile.isActive)
        assertTrue(created.requiresServerSetup)
        assertTrue(created.servers.isEmpty())
        assertEquals(BufferPreset.STANDARD_LOW_RAM, created.preferences.defaultBufferPreset)

        val backToDefault = coordinator.switchAndLoadProfile("default")
        assertEquals("default", backToDefault.activeProfile.id)
        assertFalse(backToDefault.requiresServerSetup)
        assertEquals(1, backToDefault.servers.size)
        assertEquals(BufferPreset.HIGH_BITRATE, backToDefault.preferences.defaultBufferPreset)
        assertTrue(backToDefault.preferences.autoSkipIntro)
    }

    @Test
    fun configTransferCoordinatorValidatesPrefixAndPassphraseBeforeRepositoryCall() = runTest {
        val repo = FakeProfileRepository()
        val coordinator = ProfileSessionCoordinator(repo)

        assertFailsWith<FramaError.InvalidInput> {
            coordinator.exportEncryptedBundle("123")
        }
        assertFailsWith<FramaError.InvalidInput> {
            coordinator.importEncryptedBundle("INVALID:abc", "Frama2026")
        }

        val bundle = coordinator.exportEncryptedBundle("  Frama2026  ")
        assertEquals("Frama2026", repo.lastExportPassphrase)
        assertTrue(bundle.startsWith(CONFIG_TRANSFER_PREFIX))

        val report = coordinator.importEncryptedBundle("  $bundle  ", "Frama2026")
        assertTrue(report.preferencesApplied)
        assertEquals(1, report.mergedRouteCount)
        assertEquals(1, report.pendingServers.size)
        assertEquals(bundle, repo.lastImportedPayload)
    }
}
